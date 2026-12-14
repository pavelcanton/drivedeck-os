package tools.hulauncher.persistence

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tools.hulauncher.automotive.FuelEconomyEstimator
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.TripHistoryDecodeResult
import tools.hulauncher.automotive.TripHistoryLedger
import tools.hulauncher.automotive.TripHistorySnapshot
import tools.hulauncher.data.AtomicJsonFileStore
import tools.hulauncher.data.DataFileSecurity
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Thread-safe, NOFOLLOW atomic JSON persistence adapter for the 30-trip offline history ledger,
 * automatic Last-Parked GPS pin, and 20-entry manual fuel fill-up ledger (zero SQLite overhead).
 */
class TripHistoryStore(
    private val filesDir: File
) {
    private val ioLock = Any()
    private val historyFile = File(filesDir, HISTORY_FILENAME)
    private val fillupsFile = File(filesDir, FILLUPS_FILENAME)
    @Volatile
    private var futureSchemaReadOnly: Boolean = false

    private val _history = MutableStateFlow(loadHistoryFromDisk())
    val history: StateFlow<TripHistorySnapshot> = _history.asStateFlow()

    private val _fillups = MutableStateFlow(loadFillupsFromDisk())
    val fillups: StateFlow<List<FuelFillupRecord>> = _fillups.asStateFlow()

    fun recordCompletedTrip(
        startedAtEpochMs: Long,
        endedAtEpochMs: Long,
        distanceKm: Double,
        durationSec: Long,
        maxSpeedKmh: Double,
        avgFuelLPer100Km: Double? = null,
        endLabel: String = ""
    ): Boolean = synchronized(ioLock) {
        if (futureSchemaReadOnly) return false
        val prev = _history.value
        val next = TripHistoryLedger.recordTrip(
            snapshot = prev,
            startedAtEpochMs = startedAtEpochMs,
            endedAtEpochMs = endedAtEpochMs,
            distanceKm = distanceKm,
            durationSec = durationSec,
            maxSpeedKmh = maxSpeedKmh,
            avgFuelLPer100Km = avgFuelLPer100Km,
            endLabel = endLabel
        )
        if (next === prev || next == prev) return false
        if (!writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(next))) return false
        _history.value = next
        true
    }

    fun recordParkedPin(
        lat: Double,
        lon: Double,
        parkedAtEpochMs: Long,
        label: String = "Парковка"
    ): Boolean = synchronized(ioLock) {
        if (futureSchemaReadOnly) return false
        val prev = _history.value
        val next = TripHistoryLedger.recordParkedPin(prev, lat, lon, parkedAtEpochMs, label)
        if (next === prev || next == prev) return false
        if (!writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(next))) return false
        _history.value = next
        true
    }

    fun clearParkedPin(): Boolean = synchronized(ioLock) {
        if (futureSchemaReadOnly) return false
        val prev = _history.value
        if (prev.parkedPin == null) return false
        val next = TripHistoryLedger.clearParkedPin(prev)
        if (!writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(next))) return false
        _history.value = next
        true
    }

    fun clearTripEntries(): Boolean = synchronized(ioLock) {
        if (futureSchemaReadOnly) return false
        val prev = _history.value
        if (prev.trips.isEmpty()) return false
        val next = prev.copy(trips = emptyList())
        if (!writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(next))) return false
        _history.value = next
        true
    }

    fun addManualFillup(
        odometerKm: Double,
        liters: Double,
        timestampEpochMs: Long
    ): Boolean = synchronized(ioLock) {
        val prev = _fillups.value
        val next = FuelEconomyEstimator.addFillup(prev, odometerKm, liters, timestampEpochMs) ?: return false
        if (!writeAtomicTextLocked(fillupsFile, FuelEconomyEstimator.encodeFillupsJson(next))) return false
        _fillups.value = next
        true
    }

    fun clearManualFillups(): Boolean = synchronized(ioLock) {
        if (_fillups.value.isEmpty()) return false
        if (!deleteTargetAndBackupNoFollow(fillupsFile)) return false
        _fillups.value = emptyList()
        true
    }

    private fun deleteTargetAndBackupNoFollow(target: File): Boolean {
        val parent = target.parentFile ?: return false
        if (Files.isSymbolicLink(parent.toPath())) return false
        val bak = File(parent, "${target.name}.bak")
        val mainOk = deleteIfExistsNoFollow(target)
        val bakOk = deleteIfExistsNoFollow(bak)
        return mainOk && bakOk
    }

    private fun deleteIfExistsNoFollow(file: File): Boolean {
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        return AtomicJsonFileStore.deleteRegularFileNoFollow(file)
    }

    private fun loadHistoryFromDisk(): TripHistorySnapshot = synchronized(ioLock) {
        val bytes = AtomicJsonFileStore.readBoundedRegularBytes(historyFile, TripHistoryLedger.MAX_JSON_BYTES)
            ?: return TripHistorySnapshot()
        when (val result = TripHistoryLedger.decodeJsonResult(String(bytes, StandardCharsets.UTF_8))) {
            is TripHistoryDecodeResult.Loaded -> result.snapshot
            is TripHistoryDecodeResult.FutureSchemaReadOnly -> {
                futureSchemaReadOnly = true
                TripHistorySnapshot()
            }
            TripHistoryDecodeResult.CorruptOrInvalid -> TripHistorySnapshot()
        }
    }

    private fun loadFillupsFromDisk(): List<FuelFillupRecord> = synchronized(ioLock) {
        val bytes = AtomicJsonFileStore.readBoundedRegularBytes(fillupsFile, MAX_FILLUPS_BYTES)
            ?: return emptyList()
        FuelEconomyEstimator.decodeFillupsJson(String(bytes, StandardCharsets.UTF_8))
    }

    private fun writeAtomicTextLocked(target: File, payload: String): Boolean {
        val parent = AtomicJsonFileStore.prepareSafeWriteParent(target) ?: return false
        DataFileSecurity.reapStaleTempFiles(parent, target.name)
        val tmp = DataFileSecurity.uniqueTempFile(parent, target.name)
        var created = false
        return try {
            AtomicJsonFileStore.writeTempFileFsynced(
                tmp = tmp,
                bytes = payload.toByteArray(StandardCharsets.UTF_8),
                onCreated = { created = true }
            )
            val ok = AtomicJsonFileStore.commitTempFileToTarget(parent, tmp, target)
            if (ok) created = false
            ok
        } catch (_: Exception) {
            false
        } finally {
            if (created) AtomicJsonFileStore.deleteRegularFileNoFollow(tmp)
        }
    }

    companion object {
        const val HISTORY_FILENAME = "trip_history.json"
        const val FILLUPS_FILENAME = "fuel_fillups.json"
        private const val MAX_FILLUPS_BYTES = 32 * 1024
    }
}
