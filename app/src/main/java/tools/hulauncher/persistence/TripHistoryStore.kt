package tools.hulauncher.persistence

import kotlinx.coroutines.CoroutineDispatcher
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
import tools.hulauncher.data.DataFileSecurity
import tools.hulauncher.data.DataJsonSecurity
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
class TripHistoryStore internal constructor(
    private val filesDir: File,
    private val asyncScope: CoroutineScope?,
    private val ioDispatcher: CoroutineDispatcher
) : Closeable {
    @JvmOverloads
    constructor(
        filesDir: File,
        asyncScope: CoroutineScope? = null
    ) : this(filesDir, asyncScope, Dispatchers.IO.limitedParallelism(1))

    // Strict lock order: ioLock -> stateLock (never acquire ioLock while holding stateLock)
    private val ioLock = Any()
    private val stateLock = Any()
    private val historyFile = File(filesDir, HISTORY_FILENAME)
    private val fillupsFile = File(filesDir, FILLUPS_FILENAME)
    private val pendingIoLatches = ArrayList<CountDownLatch>(4)
    private val pendingHistoryTransforms = ArrayList<Pair<(TripHistorySnapshot) -> TripHistorySnapshot, (() -> Unit)?>>(2)
    private val pendingHistoryFailCallbacks = ArrayList<Pair<Long, () -> Unit>>(2)
    private val pendingFillupOps = ArrayList<PendingFillupOp>(2)
    private var hydrateJob: Job? = null
    private var historyHydrated: Boolean = (asyncScope == null)
    private var fillupsHydrated: Boolean = (asyncScope == null)
    private var historyMutationGen = 0L
    private var fillupsMutationGen = 0L
    private var preHydrationIdSeq = 0L
    @Volatile
    private var closed: Boolean = false
    @Volatile
    private var futureSchemaReadOnly: Boolean = false

    private val initialHistory = if (asyncScope == null) loadHistoryFromDisk() else TripHistorySnapshot()
    private var lastPersistedHistory: TripHistorySnapshot = initialHistory
    private val _history = MutableStateFlow(initialHistory)
    val history: StateFlow<TripHistorySnapshot> = _history.asStateFlow()

    private val initialFillups = if (asyncScope == null) loadFillupsFromDisk() else emptyList()
    private var lastPersistedFillups: List<FuelFillupRecord> = initialFillups
    private val _fillups = MutableStateFlow(initialFillups)
    val fillups: StateFlow<List<FuelFillupRecord>> = _fillups.asStateFlow()

    private class PendingFillupOp(
        val transform: (List<FuelFillupRecord>) -> List<FuelFillupRecord>?,
        val persist: (List<FuelFillupRecord>) -> Boolean
    )

    private data class WritePlan<T>(
        val next: T, val gen: Long, val latch: CountDownLatch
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
    private fun launchAtomicHydrate(scope: CoroutineScope, latch: CountDownLatch): Boolean = try {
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
    } catch (_: Exception) {
        false
    }

    private fun allocatePreHydrationTripIdLocked(): Long {
        val seq = ++preHydrationIdSeq
        val timeMix = ((System.nanoTime() and 0xFFFF_FFFFL) shl 12) or (seq and 0xFFFL)
        return (1L shl 48) or timeMix
    }

    private fun hydrateAndReplayPendingLocked() {
        val callbacksToRun: List<() -> Unit> = synchronized(ioLock) {
            val skipHydrate = synchronized(stateLock) {
                (historyHydrated && fillupsHydrated) ||
                    (closed && pendingHistoryTransforms.isEmpty() && pendingFillupOps.isEmpty())
            }
            if (skipHydrate) return
            val loadedHistory = loadHistoryFromDisk()
            val loadedFillups = loadFillupsFromDisk()
            val histToWrite: TripHistorySnapshot?
            val histGenAfter: Long
            val histFailCallbacks: List<() -> Unit>
            val fillupsToPersist: Pair<List<FuelFillupRecord>, (List<FuelFillupRecord>) -> Boolean>?
            val fillupsGenAfter: Long
            synchronized(stateLock) {
                if (closed && pendingHistoryTransforms.isEmpty() && pendingFillupOps.isEmpty()) return
                lastPersistedHistory = loadedHistory
                lastPersistedFillups = loadedFillups
                if (futureSchemaReadOnly) {
                    histFailCallbacks = pendingHistoryTransforms.mapNotNull { it.second } +
                        pendingHistoryFailCallbacks.map { it.second }
                    pendingHistoryTransforms.clear()
                    pendingHistoryFailCallbacks.clear()
                    historyHydrated = true
                    _history.value = TripHistorySnapshot()
                    histToWrite = null
                    histGenAfter = historyMutationGen
                } else {
                    var merged = loadedHistory
                    histFailCallbacks = pendingHistoryTransforms.mapNotNull { it.second }
                    for ((t, _) in pendingHistoryTransforms) merged = t(merged)
                    val hadPending = pendingHistoryTransforms.isNotEmpty()
                    pendingHistoryTransforms.clear()
                    historyHydrated = true
                    _history.value = merged
                    histGenAfter = ++historyMutationGen
                    histToWrite = if (hadPending && merged != loadedHistory) merged else null
                    if (histToWrite != null) {
                        for (cb in histFailCallbacks) pendingHistoryFailCallbacks.add(histGenAfter to cb)
                    }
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

            var failedCallbacks: List<() -> Unit> = emptyList()
            if (futureSchemaReadOnly) {
                failedCallbacks = histFailCallbacks
            } else if (histToWrite != null) {
                if (writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(histToWrite))) {
                    synchronized(stateLock) {
                        lastPersistedHistory = histToWrite
                        clearFailCallbacksUpToLocked(histGenAfter)
                    }
                } else {
                    synchronized(stateLock) {
                        if (historyMutationGen == histGenAfter) {
                            _history.value = lastPersistedHistory
                            failedCallbacks = drainFailCallbacksUpToLocked(histGenAfter)
                        }
                    }
                }
            }
            if (fillupsToPersist != null) {
                if (fillupsToPersist.second(fillupsToPersist.first)) {
                    synchronized(stateLock) { lastPersistedFillups = fillupsToPersist.first }
                } else {
                    synchronized(stateLock) { if (fillupsMutationGen == fillupsGenAfter) _fillups.value = lastPersistedFillups }
                }
            }
            failedCallbacks
        }
        // Invoke caller failure callbacks strictly AFTER releasing ioLock to prevent AB-BA lock inversion
        if (callbacksToRun.isNotEmpty()) callbacksToRun.forEach { it() }
    }

    private fun clearFailCallbacksUpToLocked(genInclusive: Long) {
        val it = pendingHistoryFailCallbacks.iterator()
        while (it.hasNext()) {
            if (it.next().first <= genInclusive) it.remove()
        }
    }

    private fun drainFailCallbacksUpToLocked(genInclusive: Long): List<() -> Unit> {
        if (pendingHistoryFailCallbacks.isEmpty()) return emptyList()
        val out = ArrayList<() -> Unit>(pendingHistoryFailCallbacks.size)
        val it = pendingHistoryFailCallbacks.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.first <= genInclusive) {
                out.add(item.second)
                it.remove()
            }
        }
        return out
    }

    private fun ensureHydratedForSyncFallback() {
        val needHist: Boolean
        val needFill: Boolean
        synchronized(stateLock) {
            needHist = !historyHydrated
            needFill = !fillupsHydrated
        }
        if (needHist || needFill) hydrateAndReplayPendingLocked()
    }

    @JvmOverloads
    fun recordCompletedTrip(
        startedAtEpochMs: Long,
        endedAtEpochMs: Long,
        distanceKm: Double,
        durationSec: Long,
        maxSpeedKmh: Double,
        avgFuelLPer100Km: Double? = null,
        endLabel: String = "",
        deduplicateByEndEpoch: Boolean = false
    ): Boolean = recordCompletedTripReturningId(
        startedAtEpochMs = startedAtEpochMs,
        endedAtEpochMs = endedAtEpochMs,
        distanceKm = distanceKm,
        durationSec = durationSec,
        maxSpeedKmh = maxSpeedKmh,
        avgFuelLPer100Km = avgFuelLPer100Km,
        endLabel = endLabel,
        deduplicateByEndEpoch = deduplicateByEndEpoch
    ) != null

    @JvmOverloads
    fun recordCompletedTripReturningId(
        startedAtEpochMs: Long,
        endedAtEpochMs: Long,
        distanceKm: Double,
        durationSec: Long,
        maxSpeedKmh: Double,
        avgFuelLPer100Km: Double? = null,
        endLabel: String = "",
        deduplicateByEndEpoch: Boolean = false
    ): Long? {
        fun buildTransform(explicitId: Long?): (TripHistorySnapshot) -> TripHistorySnapshot = { prev ->
            TripHistoryLedger.recordTrip(
                snapshot = prev,
                startedAtEpochMs = startedAtEpochMs,
                endedAtEpochMs = endedAtEpochMs,
                distanceKm = distanceKm,
                durationSec = durationSec,
                maxSpeedKmh = maxSpeedKmh,
                avgFuelLPer100Km = avgFuelLPer100Km,
                endLabel = endLabel,
                deduplicateByEndEpoch = deduplicateByEndEpoch,
                preferredId = explicitId
            )
        }
        val scope = asyncScope
        if (scope == null || !scope.isActive) {
            return mutateHistorySyncReturningId(buildTransform(null))
        }
        var assignedId: Long? = null
        val plan = synchronized(stateLock) {
            if (closed || futureSchemaReadOnly) return null
            val cur = _history.value
            if (!historyHydrated) {
                val stableId = allocatePreHydrationTripIdLocked()
                val transform = buildTransform(stableId)
                val preview = transform(cur)
                if (preview == cur) return null
                _history.value = preview
                pendingHistoryTransforms.add(transform to null)
                return stableId
            }
            val updated = buildTransform(null)(cur)
            if (updated == cur) return null
            assignedId = updated.trips.firstOrNull()?.id
            val gen = ++historyMutationGen
            _history.value = updated
            val latch = CountDownLatch(1).also { pendingIoLatches.add(it) }
            WritePlan(updated, gen, latch)
        }
        dispatchAsyncHistoryWrite(scope, plan)
        return assignedId
    }

    private fun mutateHistorySyncReturningId(
        transform: (TripHistorySnapshot) -> TripHistorySnapshot
    ): Long? {
        if (closed) return null
        ensureHydratedForSyncFallback()
        synchronized(ioLock) {
            while (true) {
                if (closed || futureSchemaReadOnly) return null
                val (prevGen, next) = synchronized(stateLock) {
                    val prev = _history.value
                    val updated = transform(prev)
                    if (updated == prev) return null
                    historyMutationGen to updated
                }
                if (!writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(next))) return null
                val committedId = synchronized(stateLock) {
                    if (historyMutationGen == prevGen) {
                        val nextGen = ++historyMutationGen
                        _history.value = next
                        lastPersistedHistory = next
                        clearFailCallbacksUpToLocked(nextGen)
                        next.trips.firstOrNull()?.id
                    } else null
                }
                if (committedId != null) return committedId
            }
        }
    }

    @JvmOverloads
    fun removeTripEntry(tripId: Long, endedAtEpochMs: Long = -1L): Boolean = mutateHistory(isClearAction = true) { prev ->
        TripHistoryLedger.removeTripByIdOrEndEpoch(prev, tripId, endedAtEpochMs)
    }

    @JvmOverloads
    fun recordParkedPin(
        lat: Double,
        lon: Double,
        parkedAtEpochMs: Long,
        label: String = "Парковка",
        onPersistFailed: (() -> Unit)? = null
    ): Boolean = mutateHistory(isClearAction = false, onPersistFailed = onPersistFailed) { prev ->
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
            if (closed) return false
            ensureHydratedForSyncFallback()
            synchronized(ioLock) {
                while (true) {
                    if (closed) return false
                    val (prevGen, next) = synchronized(stateLock) {
                        val updated = transform(_fillups.value) ?: return false
                        fillupsMutationGen to updated
                    }
                    if (!persist(next)) return false
                    val committed = synchronized(stateLock) {
                        if (fillupsMutationGen == prevGen) {
                            ++fillupsMutationGen
                            _fillups.value = next
                            lastPersistedFillups = next
                            true
                        } else false
                    }
                    if (committed) return true
                }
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
            WritePlan(updated, gen, latch)
        }
        dispatchAsyncIo(scope, plan.latch) {
            synchronized(ioLock) {
                if (synchronized(stateLock) { fillupsMutationGen == plan.gen }) {
                    if (persist(plan.next)) {
                        synchronized(stateLock) { lastPersistedFillups = plan.next }
                    } else {
                        synchronized(stateLock) {
                            if (fillupsMutationGen == plan.gen) _fillups.value = lastPersistedFillups
                        }
                    }
                }
            }
        }
        return true
    }

    private fun mutateHistory(
        isClearAction: Boolean,
        onPersistFailed: (() -> Unit)? = null,
        transform: (TripHistorySnapshot) -> TripHistorySnapshot
    ): Boolean {
        val scope = asyncScope
        if (scope == null || !scope.isActive) {
            if (closed) return false
            ensureHydratedForSyncFallback()
            synchronized(ioLock) {
                while (true) {
                    if (closed || futureSchemaReadOnly) return false
                    val (prevGen, next) = synchronized(stateLock) {
                        val prev = _history.value
                        val updated = transform(prev)
                        if (updated == prev) return false
                        historyMutationGen to updated
                    }
                    if (!writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(next))) return false
                    val committed = synchronized(stateLock) {
                        if (historyMutationGen == prevGen) {
                            val nextGen = ++historyMutationGen
                            _history.value = next
                            lastPersistedHistory = next
                            clearFailCallbacksUpToLocked(nextGen)
                            true
                        } else false
                    }
                    if (committed) return true
                }
            }
        }
        val plan = synchronized(stateLock) {
            if (closed || futureSchemaReadOnly) return false
            val cur = _history.value
            if (!historyHydrated) {
                val preview = transform(cur)
                if (preview == cur && !isClearAction) return false
                _history.value = preview
                pendingHistoryTransforms.add(transform to onPersistFailed)
                return true
            }
            val updated = transform(cur)
            if (updated == cur) return false
            val gen = ++historyMutationGen
            _history.value = updated
            if (onPersistFailed != null) pendingHistoryFailCallbacks.add(gen to onPersistFailed)
            val latch = CountDownLatch(1).also { pendingIoLatches.add(it) }
            WritePlan(updated, gen, latch)
        }
        dispatchAsyncHistoryWrite(scope, plan)
        return true
    }

    private fun dispatchAsyncHistoryWrite(scope: CoroutineScope, plan: WritePlan<TripHistorySnapshot>) {
        dispatchAsyncIo(scope, plan.latch) {
            val callbacksToRun: List<() -> Unit> = synchronized(ioLock) {
                if (futureSchemaReadOnly) {
                    synchronized(stateLock) {
                        _history.value = TripHistorySnapshot()
                        drainFailCallbacksUpToLocked(Long.MAX_VALUE)
                    }
                } else if (synchronized(stateLock) { historyMutationGen == plan.gen }) {
                    val ok = writeAtomicTextLocked(historyFile, TripHistoryLedger.encodeJson(plan.next))
                    synchronized(stateLock) {
                        if (ok) {
                            lastPersistedHistory = plan.next
                            clearFailCallbacksUpToLocked(plan.gen)
                            emptyList()
                        } else if (historyMutationGen == plan.gen) {
                            _history.value = lastPersistedHistory
                            drainFailCallbacksUpToLocked(plan.gen)
                        } else {
                            emptyList()
                        }
                    }
                } else emptyList()
            }
            // Invoke caller callbacks strictly AFTER releasing ioLock to prevent AB-BA lock inversion
            if (callbacksToRun.isNotEmpty()) callbacksToRun.forEach { it() }
        }
    }

    private fun releaseLatch(latch: CountDownLatch) {
        synchronized(stateLock) { pendingIoLatches.remove(latch) }
        latch.countDown()
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun dispatchAsyncIo(scope: CoroutineScope, latch: CountDownLatch, action: () -> Unit) {
        val launched = try {
            val job = scope.launch(ioDispatcher, start = CoroutineStart.ATOMIC) {
                try { action() } finally { releaseLatch(latch) }
            }
            job.invokeOnCompletion { releaseLatch(latch) }
            true
        } catch (_: Exception) {
            false
        }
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
            try {
                latch.await(remNs, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val hasPendingReplay = synchronized(stateLock) {
            pendingHistoryTransforms.isNotEmpty() || pendingFillupOps.isNotEmpty()
        }
        if (hasPendingReplay) {
            hydrateAndReplayPendingLocked()
        }
    }

    private fun deleteTargetAndBackupNoFollow(target: File): Boolean {
        val parent = target.parentFile ?: return false
        if (Files.isSymbolicLink(parent.toPath())) return false
        val bak = File(parent, "${target.name}.bak")
        // Delete .bak FIRST and fsync parent dir before deleting primary so partial failure can never resurrect stale data
        val bakOk = deleteIfExistsNoFollow(bak)
        if (!bakOk) return false
        DataFileSecurity.fsyncDirBestEffort(parent)
        val mainOk = deleteIfExistsNoFollow(target)
        if (mainOk) DataFileSecurity.fsyncDirBestEffort(parent)
        return mainOk
    }

    private fun deleteIfExistsNoFollow(file: File): Boolean {
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        return AtomicJsonFileStore.deleteRegularFileNoFollow(file)
    }

    private fun loadHistoryFromDisk(): TripHistorySnapshot = synchronized(ioLock) {
        val bytes = AtomicJsonFileStore.readAtomicBytes(
            sourceFile = historyFile,
            maxBytes = TripHistoryLedger.MAX_JSON_BYTES,
            validator = { isSafeUtf8JsonPayload(it, TripHistoryLedger.MAX_JSON_BYTES) }
        ) ?: return TripHistorySnapshot()
        val raw = decodeValidatedJsonOrNull(bytes, TripHistoryLedger.MAX_JSON_BYTES) ?: return TripHistorySnapshot()
        return try {
            when (val result = TripHistoryLedger.decodeJsonResult(raw)) {
                is TripHistoryDecodeResult.Loaded -> result.snapshot
                is TripHistoryDecodeResult.FutureSchemaReadOnly -> {
                    futureSchemaReadOnly = true
                    TripHistorySnapshot()
                }
                TripHistoryDecodeResult.CorruptOrInvalid -> TripHistorySnapshot()
            }
        } catch (_: Exception) {
            TripHistorySnapshot()
        }
    }

    private fun loadFillupsFromDisk(): List<FuelFillupRecord> = synchronized(ioLock) {
        val bytes = AtomicJsonFileStore.readAtomicBytes(
            sourceFile = fillupsFile,
            maxBytes = MAX_FILLUPS_BYTES,
            validator = { isSafeUtf8JsonPayload(it, MAX_FILLUPS_BYTES) }
        ) ?: return emptyList()
        val raw = decodeValidatedJsonOrNull(bytes, MAX_FILLUPS_BYTES) ?: return emptyList()
        return try {
            FuelEconomyEstimator.decodeFillupsJson(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun isSafeUtf8JsonPayload(bytes: ByteArray, maxBytes: Int): Boolean =
        decodeValidatedJsonOrNull(bytes, maxBytes) != null

    private fun decodeValidatedJsonOrNull(bytes: ByteArray, maxBytes: Int): String? {
        if (bytes.isEmpty() || bytes.size > maxBytes) return null
        val raw = String(bytes, StandardCharsets.UTF_8)
        return if (DataJsonSecurity.isSafeJsonPayload(raw, maxUtf8Bytes = maxBytes)) raw else null
    }

    private fun writeAtomicTextLocked(target: File, payload: String): Boolean =
        AtomicJsonFileStore.writeAtomicBytes(target, payload.toByteArray(StandardCharsets.UTF_8))

    companion object {
        const val HISTORY_FILENAME = "trip_history.json"
        const val FILLUPS_FILENAME = "fuel_fillups.json"
        private const val MAX_FILLUPS_BYTES = 32 * 1024
    }
}
