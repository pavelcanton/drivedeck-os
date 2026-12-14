package tools.hulauncher.persistence

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tools.hulauncher.automotive.FuelEconomyEstimator
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.TripHistoryDecodeResult
import tools.hulauncher.automotive.TripHistoryLedger
import tools.hulauncher.automotive.TripHistorySnapshot
import tools.hulauncher.data.AtomicJsonFileStore
import java.io.Closeable
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Thread-safe, NOFOLLOW atomic JSON persistence adapter for the 30-trip offline history ledger,
 * automatic Last-Parked GPS pin, and 20-entry manual fuel fill-up ledger (zero SQLite overhead).
 *
 * When constructed with an async [CoroutineScope], cold-start hydration and all mutations are
 * serialized off the caller thread onto a single-writer `Dispatchers.IO.limitedParallelism(1)` queue.
 * Mutations arriving before cold-start hydration finishes are queued and replayed on top of the
 * hydrated disk state so prior persisted trips and fill-ups are never lost.
 */
class TripHistoryStore @JvmOverloads constructor(
    private val filesDir: File,
    private val asyncScope: CoroutineScope? = null
) : Closeable {
    // Strict lock order: ioLock -> stateLock (never acquire ioLock while holding stateLock)
    private val ioLock = Any()
    private val stateLock = Any()
    private val ioDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val historyFile = File(filesDir, HISTORY_FILENAME)
    private val fillupsFile = File(filesDir, FILLUPS_FILENAME)
    private val pendingIoLatches = ArrayList<CountDownLatch>(4)
    private val pendingHistoryTransforms = ArrayList<(TripHistorySnapshot) -> TripHistorySnapshot>(2)
    private val pendingFillupOps = ArrayList<PendingFillupOp>(2)
    private var hydrateJob: Job? = null
    private var historyHydrated: Boolean = (asyncScope == null)
    private var fillupsHydrated: Boolean = (asyncScope == null)
    private var historyMutationGen = 0L
    private var fillupsMutationGen = 0L
    @Volatile
    private var closed: Boolean = false
    @Volatile
    private var futureSchemaReadOnly: Boolean = false

    private val _history = MutableStateFlow(if (asyncScope == null) loadHistoryFromDisk() else TripHistorySnapshot())
    val history: StateFlow<TripHistorySnapshot> = _history.asStateFlow()

    private val _fillups = MutableStateFlow(if (asyncScope == null) loadFillupsFromDisk() else emptyList())
    val fillups: StateFlow<List<FuelFillupRecord>> = _fillups.asStateFlow()

    private class PendingFillupOp(
        val transform: (List<FuelFillupRecord>) -> List<FuelFillupRecord>?,
        val persist: (List<FuelFillupRecord>) -> Boolean
    )

    private data class WritePlan<T>(
        val prev: T, val next: T, val gen: Long, val latch: CountDownLatch?
    )

    init {
        if (asyncScope != null && asyncScope.isActive) {
            val latch = CountDownLatch(1)
            synchronized(stateLock) { pendingIoLatches.add(latch) }
            val launched = launchAtomicHydrate(asyncScope, latch)
            if (!launched) {
                releaseLatch(latch)
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun launchAtomicHydrate(scope: CoroutineScope, latch: CountDownLatch): Boolean = runCatching {
        val job = scope.launch(ioDispatcher, start = CoroutineStart.ATOMIC) {
            try {
                hydrateAndReplayPendingLocked()
            } finally {
                releaseLatch(latch)
            }
        }
        job.invokeOnCompletion { releaseLatch(latch) }
        hydrateJob = job
        true
    }.getOrDefault(false)

    private fun hydrateAndReplayPendingLocked() = synchronized(ioLock) {
        val loadedHistory = loadHistoryFromDisk()
        val loadedFillups = loadFillupsFromDisk()
        val histToWrite: TripHistorySnapshot?
        val histGenAfter: Long
        val fillupsToPersist: Pair<List<FuelFillupRecord>, (List<FuelFillupRecord>) -> Boolean>?
        val fillupsGenAfter: Long
        synchronized(stateLock) {
            if (closed) return
            if (futureSchemaReadOnly) {
                pendingHistoryTransforms.clear()
                historyHydrated = true
                _history.value = TripHistorySnapshot()
                histToWrite = null
                histGenAfter = historyMutationGen
            } else {
                var merged = loadedHistory
                for (t in pendingHistoryTransforms) merged = t(merged)
                val hadPending = pendingHistoryTransforms.isNotEmpty()
                pendingHistoryTransforms.clear()
                historyHydrated = true
                _history.value = merged
                histGenAfter = ++historyMutationGen
                histToWrite = if (hadPending && merged != loadedHistory) merged else null
            }

            var mergedFillups = loadedFillups
            var lastPersist: ((List<FuelFillupRecord>) -> Boolean)? = null
            for (op in pendingFillupOps) {
                val updated = op.transform(mergedFillups)
                if (updated != null) {
                    mergedFillups = updated
                    lastPersist = op.persist
                }
            }
            pendingFillupOps.clear()
            fillupsHydrated = true
            _fillups.value = mergedFillups
            fillupsGenAfter = ++fillupsMutationGen
            fillupsToPersist = if (lastPersist != null && mergedFillups != loadedFillups) {
                mergedFillups to lastPersist
            } else null
        }

        if (histToWrite != null && !writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(histToWrite))) {
            synchronized(stateLock) { if (historyMutationGen == histGenAfter) _history.value = loadedHistory }
        }
        if (fillupsToPersist != null && !fillupsToPersist.second(fillupsToPersist.first)) {
            synchronized(stateLock) { if (fillupsMutationGen == fillupsGenAfter) _fillups.value = loadedFillups }
        }
    }

    private fun ensureHydratedForSyncFallbackLocked() {
        val needHist: Boolean
        val needFill: Boolean
        synchronized(stateLock) {
            needHist = !historyHydrated
            needFill = !fillupsHydrated
        }
        if (needHist || needFill) hydrateAndReplayPendingLocked()
    }

    fun recordCompletedTrip(
        startedAtEpochMs: Long,
        endedAtEpochMs: Long,
        distanceKm: Double,
        durationSec: Long,
        maxSpeedKmh: Double,
        avgFuelLPer100Km: Double? = null,
        endLabel: String = ""
    ): Boolean = mutateHistory(isClearAction = false) { prev ->
        TripHistoryLedger.recordTrip(
            snapshot = prev,
            startedAtEpochMs = startedAtEpochMs,
            endedAtEpochMs = endedAtEpochMs,
            distanceKm = distanceKm,
            durationSec = durationSec,
            maxSpeedKmh = maxSpeedKmh,
            avgFuelLPer100Km = avgFuelLPer100Km,
            endLabel = endLabel
        )
    }

    fun recordParkedPin(
        lat: Double,
        lon: Double,
        parkedAtEpochMs: Long,
        label: String = "Парковка"
    ): Boolean = mutateHistory(isClearAction = false) { prev ->
        TripHistoryLedger.recordParkedPin(prev, lat, lon, parkedAtEpochMs, label)
    }

    fun clearParkedPin(): Boolean = mutateHistory(isClearAction = true) { prev ->
        if (prev.parkedPin == null) prev else TripHistoryLedger.clearParkedPin(prev)
    }

    fun clearTripEntries(): Boolean = mutateHistory(isClearAction = true) { prev ->
        if (prev.trips.isEmpty()) prev else prev.copy(trips = emptyList())
    }

    fun addManualFillup(
        odometerKm: Double,
        liters: Double,
        timestampEpochMs: Long
    ): Boolean = mutateFillups(
        isClearAction = false,
        transform = { cur -> FuelEconomyEstimator.addFillup(cur, odometerKm, liters, timestampEpochMs) },
        persist = { next -> writeAtomicTextLocked(fillupsFile, FuelEconomyEstimator.encodeFillupsJson(next)) }
    )

    fun clearManualFillups(): Boolean = mutateFillups(
        isClearAction = true,
        transform = { cur -> if (cur.isEmpty()) null else emptyList() },
        persist = { deleteTargetAndBackupNoFollow(fillupsFile) }
    )

    private fun mutateFillups(
        isClearAction: Boolean,
        transform: (List<FuelFillupRecord>) -> List<FuelFillupRecord>?,
        persist: (List<FuelFillupRecord>) -> Boolean
    ): Boolean {
        val scope = asyncScope
        if (scope == null || !scope.isActive) {
            return synchronized(ioLock) {
                if (closed) return false
                ensureHydratedForSyncFallbackLocked()
                val next = transform(_fillups.value) ?: return false
                if (!persist(next)) return false
                _fillups.value = next
                true
            }
        }
        val plan = synchronized(stateLock) {
            if (closed) return false
            val cur = _fillups.value
            if (!fillupsHydrated) {
                val preview = transform(cur)
                if (preview == null && !isClearAction) return false
                if (preview != null) _fillups.value = preview
                pendingFillupOps.add(PendingFillupOp(transform, persist))
                return true
            }
            val updated = transform(cur) ?: return false
            val gen = ++fillupsMutationGen
            _fillups.value = updated
            val latch = CountDownLatch(1).also { pendingIoLatches.add(it) }
            WritePlan(cur, updated, gen, latch)
        }
        dispatchAsyncIo(scope, plan.latch!!) {
            synchronized(ioLock) {
                if (synchronized(stateLock) { fillupsMutationGen == plan.gen }) {
                    if (!persist(plan.next)) {
                        synchronized(stateLock) { if (fillupsMutationGen == plan.gen) _fillups.value = plan.prev }
                    }
                }
            }
        }
        return true
    }

    private fun mutateHistory(
        isClearAction: Boolean,
        transform: (TripHistorySnapshot) -> TripHistorySnapshot
    ): Boolean {
        val scope = asyncScope
        if (scope == null || !scope.isActive) {
            return synchronized(ioLock) {
                if (closed) return false
                ensureHydratedForSyncFallbackLocked()
                if (futureSchemaReadOnly) return false
                val prev = _history.value
                val next = transform(prev)
                if (next == prev) return false
                if (!writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(next))) return false
                _history.value = next
                true
            }
        }
        val plan = synchronized(stateLock) {
            if (closed || futureSchemaReadOnly) return false
            val cur = _history.value
            if (!historyHydrated) {
                val preview = transform(cur)
                if (preview == cur && !isClearAction) return false
                _history.value = preview
                pendingHistoryTransforms.add(transform)
                return true
            }
            val updated = transform(cur)
            if (updated == cur) return false
            val gen = ++historyMutationGen
            _history.value = updated
            val latch = CountDownLatch(1).also { pendingIoLatches.add(it) }
            WritePlan(cur, updated, gen, latch)
        }
        dispatchAsyncIo(scope, plan.latch!!) {
            synchronized(ioLock) {
                if (futureSchemaReadOnly) {
                    synchronized(stateLock) { _history.value = TripHistorySnapshot() }
                } else if (synchronized(stateLock) { historyMutationGen == plan.gen }) {
                    val ok = writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(plan.next))
                    if (!ok) synchronized(stateLock) { if (historyMutationGen == plan.gen) _history.value = plan.prev }
                }
            }
        }
        return true
    }

    private fun releaseLatch(latch: CountDownLatch) {
        synchronized(stateLock) { pendingIoLatches.remove(latch) }
        latch.countDown()
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun dispatchAsyncIo(scope: CoroutineScope, latch: CountDownLatch, action: () -> Unit) {
        val launched = runCatching {
            val job = scope.launch(ioDispatcher, start = CoroutineStart.ATOMIC) {
                try { action() } finally { releaseLatch(latch) }
            }
            job.invokeOnCompletion { releaseLatch(latch) }
            true
        }.getOrDefault(false)
        if (!launched) {
            try { action() } finally { releaseLatch(latch) }
        }
    }

    internal fun awaitPendingIoForTest(timeoutMs: Long = 3_000L): Boolean {
        val latches = synchronized(stateLock) { pendingIoLatches.toList() }
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        return latches.all {
            val remNs = (deadlineNs - System.nanoTime()).coerceAtLeast(1L)
            it.await(remNs, TimeUnit.NANOSECONDS)
        }
    }

    override fun close() {
        val latches = synchronized(stateLock) {
            closed = true
            pendingIoLatches.toList()
        }
        val deadlineNs = System.nanoTime() + 2_000_000_000L
        for (latch in latches) {
            val remNs = deadlineNs - System.nanoTime()
            if (remNs <= 0L) break
            runCatching { latch.await(remNs, TimeUnit.NANOSECONDS) }
        }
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
        val bytes = AtomicJsonFileStore.readAtomicBytes(historyFile, TripHistoryLedger.MAX_JSON_BYTES)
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
        val bytes = AtomicJsonFileStore.readAtomicBytes(fillupsFile, MAX_FILLUPS_BYTES)
            ?: return emptyList()
        FuelEconomyEstimator.decodeFillupsJson(String(bytes, StandardCharsets.UTF_8))
    }

    private fun writeAtomicTextLocked(target: File, payload: String): Boolean =
        AtomicJsonFileStore.writeAtomicBytes(target, payload.toByteArray(StandardCharsets.UTF_8))

    companion object {
        const val HISTORY_FILENAME = "trip_history.json"
        const val FILLUPS_FILENAME = "fuel_fillups.json"
        private const val MAX_FILLUPS_BYTES = 32 * 1024
    }
}
