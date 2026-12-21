package tools.hulauncher.persistence

import android.content.Context
import android.os.Environment
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.BackupOperationReport
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.TripHistorySnapshot
import tools.hulauncher.data.DataTextSanitizer
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.GeoCoordBounds
import java.io.Closeable
import java.io.File

@Immutable
data class CockpitNotice(
    val id: Long,
    val messageRu: String,
    val isError: Boolean = false
)

/**
 * Cohesive runtime facade owning Tier-2 persistence & cockpit subsystems behind a narrow domain API:
 * audio volume, trip/fuel/parked-pin ledger, backup rotation/recovery, PII-redacted support reports,
 * auto-expiring [CockpitNotice] feedback pill, and automatic Last-Parked GPS pin capture.
 */
class DriveDeckTier2Runtime internal constructor(
    private val audioVolume: AudioVolumeController,
    private val tripHistory: TripHistoryStore,
    private val backupManager: BackupRotationManager,
    private val supportExporter: SupportReportExporter,
    private val scope: CoroutineScope,
    private val csvExporter: TripCsvExporter = TripCsvExporter { emptyList() }
) : Closeable {
    constructor(
        context: Context,
        scope: CoroutineScope,
        initialColdBootCapPct: Int = 0
    ) : this(
        audioVolume = AudioVolumeController(context.applicationContext, initialColdBootCapPct),
        tripHistory = TripHistoryStore(context.applicationContext.filesDir, scope),
        backupManager = BackupRotationManager(),
        supportExporter = createSupportExporter(context.applicationContext),
        scope = scope,
        csvExporter = createCsvExporter(context.applicationContext)
    )

    val audioVolumeState: StateFlow<AudioVolumeState> get() = audioVolume.state
    val tripHistoryState: StateFlow<TripHistorySnapshot> get() = tripHistory.history
    val fillupsState: StateFlow<List<FuelFillupRecord>> get() = tripHistory.fillups
    val backupUndoExpiresAtMonoMs: StateFlow<Long> get() = backupManager.undoExpiresAtMonoMs

    private val noticeLock = Any()
    private var noticeSeq = 0L
    private var noticeClearJob: Job? = null
    private val _notice = MutableStateFlow<CockpitNotice?>(null)
    val notice: StateFlow<CockpitNotice?> = _notice.asStateFlow()

    private val parkedLock = Any()
    private var wasDriving = false

    fun syncAudioVolumeFromSystem(): AudioVolumeState = audioVolume.syncFromSystem()
    fun toggleAudioMute(onToggleFmMute: (() -> Unit)? = null): AudioVolumeState = audioVolume.toggleMute(onToggleFmMute)
    fun stepAudioVolume(deltaSteps: Int): AudioVolumeState = audioVolume.stepVolume(deltaSteps)
    fun setColdBootVolumeCapPct(capPct: Int) = audioVolume.setColdBootCapPct(capPct)
    fun applyColdBootVolumeCapOnce(capPct: Int): Boolean = audioVolume.applyColdBootCapOnce(capPct)

    fun recordCompletedTrip(
        startedAtEpochMs: Long, endedAtEpochMs: Long, distanceKm: Double,
        durationSec: Long, maxSpeedKmh: Double, avgFuelLPer100Km: Double? = null, endLabel: String = "",
        deduplicateByEndEpoch: Boolean = false
    ): Boolean = tripHistory.recordCompletedTrip(
        startedAtEpochMs, endedAtEpochMs, distanceKm, durationSec, maxSpeedKmh, avgFuelLPer100Km, endLabel, deduplicateByEndEpoch
    )
    fun recordCompletedTripReturningId(
        startedAtEpochMs: Long, endedAtEpochMs: Long, distanceKm: Double,
        durationSec: Long, maxSpeedKmh: Double, avgFuelLPer100Km: Double? = null, endLabel: String = "",
        deduplicateByEndEpoch: Boolean = false
    ): Long? = tripHistory.recordCompletedTripReturningId(
        startedAtEpochMs, endedAtEpochMs, distanceKm, durationSec, maxSpeedKmh, avgFuelLPer100Km, endLabel, deduplicateByEndEpoch
    )
    fun removeTripEntry(tripId: Long, endedAtEpochMs: Long = -1L): Boolean = tripHistory.removeTripEntry(tripId, endedAtEpochMs)
    fun recordParkedPin(
        lat: Double, lon: Double, parkedAtEpochMs: Long, label: String = "Парковка",
        onPersistFailed: (() -> Unit)? = null
    ): Boolean = synchronized(parkedLock) { tripHistory.recordParkedPin(lat, lon, parkedAtEpochMs, label, onPersistFailed) }
    fun clearParkedPin(): Boolean = tripHistory.clearParkedPin()
    fun clearTripEntries(): Boolean = tripHistory.clearTripEntries()
    fun addManualFillup(odometerKm: Double, liters: Double, timestampEpochMs: Long): Boolean =
        tripHistory.addManualFillup(odometerKm, liters, timestampEpochMs)
    fun clearManualFillups(): Boolean = tripHistory.clearManualFillups()

    fun hasExistingBackup(prefsStore: PrefsStore): Boolean =
        backupManager.hasExistingBackup(prefsStore.backupCandidateFiles())
    fun hasPreviousBackup(prefsStore: PrefsStore): Boolean =
        backupManager.hasPreviousBackup(prefsStore.backupCandidateFiles())
    fun exportSettingsBackup(prefsStore: PrefsStore): BackupOperationReport =
        backupManager.exportWithRotation(prefsStore)
    fun importSettingsBackup(prefsStore: PrefsStore): BackupOperationReport =
        backupManager.importWithDiagnosticsAndUndo(prefsStore)
    fun restorePreviousSettingsBackup(prefsStore: PrefsStore): BackupOperationReport =
        backupManager.restorePreviousBackup(prefsStore)
    fun undoLastBackupRestore(prefsStore: PrefsStore): BackupOperationReport =
        backupManager.undoLastRestore(prefsStore)
    fun remainingBackupUndoMs(): Long = backupManager.remainingUndoMs()

    fun exportSupportReport(
        appVersion: String, sdkInt: Int, deviceModel: String,
        input: HealthDiagnosticsInput, extraNotes: String = ""
    ): SupportReportExportResult = supportExporter.exportRedactedReport(appVersion, sdkInt, deviceModel, input, extraNotes)

    fun exportTripsCsv(): TripCsvExportResult =
        csvExporter.exportCsv(tripHistory.history.value.trips, tripHistory.fillups.value)

    fun postNotice(messageRu: String, isError: Boolean = false, durationMs: Long = DEFAULT_NOTICE_DURATION_MS) {
        val clean = DataTextSanitizer.sanitizeDisplayText(messageRu, maxLen = 120, maxScanChars = 256)
        if (clean.isEmpty()) return
        synchronized(noticeLock) {
            noticeClearJob?.cancel()
            noticeClearJob = null
            if (!scope.isActive) {
                _notice.value = null
                return
            }
            val id = ++noticeSeq
            _notice.value = CockpitNotice(id = id, messageRu = clean, isError = isError)
            val job = scope.launch {
                try {
                    delay(durationMs.coerceIn(1_000L, 10_000L))
                } finally {
                    synchronized(noticeLock) {
                        if (_notice.value?.id == id) _notice.value = null
                    }
                }
            }
            if (job.isCancelled) {
                if (_notice.value?.id == id) _notice.value = null
            } else {
                noticeClearJob = job
            }
        }
    }

    fun clearNotice() {
        synchronized(noticeLock) {
            noticeClearJob?.cancel()
            noticeClearJob = null
            _notice.value = null
        }
    }

    /**
     * Automatically drops a Last-Parked GPS pin when the vehicle comes to a stop (`0..1.5 km/h`)
     * after driving (`>= 15 km/h`) with a valid Mercator coordinate. Retains `wasDriving` on transient
     * persistence failure so the next parked sample retries cleanly.
     */
    fun onTelemetrySample(lat: Double, lon: Double, speedKmh: Double, hasFix: Boolean, epochMs: Long): Boolean {
        if (!hasFix || !speedKmh.isFinite() || speedKmh < 0.0 || !GeoCoordBounds.isValidMercatorCoord(lat, lon)) return false
        return synchronized(parkedLock) {
            when {
                speedKmh >= DRIVING_THRESHOLD_KMH -> {
                    wasDriving = true
                    false
                }
                wasDriving && speedKmh <= PARKED_THRESHOLD_KMH -> {
                    val persisted = tripHistory.recordParkedPin(
                        lat = lat,
                        lon = lon,
                        parkedAtEpochMs = epochMs,
                        onPersistFailed = { synchronized(parkedLock) { wasDriving = true } }
                    )
                    if (persisted) wasDriving = false
                    persisted
                }
                else -> false
            }
        }
    }

    override fun close() {
        clearNotice()
        tripHistory.close()
    }

    companion object {
        const val DEFAULT_NOTICE_DURATION_MS = 3_500L
        private const val DRIVING_THRESHOLD_KMH = 15.0
        private const val PARKED_THRESHOLD_KMH = 1.5

        private fun createSupportExporter(appContext: Context): SupportReportExporter {
            val filesDir = appContext.filesDir
            return SupportReportExporter { buildDiagFileCandidates(filesDir, SupportReportExporter.REPORT_FILENAME) }
        }

        private fun createCsvExporter(appContext: Context): TripCsvExporter {
            val filesDir = appContext.filesDir
            return TripCsvExporter { buildDiagFileCandidates(filesDir, TripCsvExporter.CSV_FILENAME) }
        }

        @Suppress("DEPRECATION")
        private fun buildDiagFileCandidates(filesDir: File, filename: String): List<Pair<File, Boolean>> = buildList {
            try {
                Environment.getExternalStorageDirectory()
            } catch (_: Exception) {
                null
            }?.let { sd ->
                add(File(File(File(sd, "hulauncher"), "diag"), filename) to true)
            }
            add(File(File(filesDir, "diag"), filename) to false)
        }
    }
}
