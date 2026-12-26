package tools.hulauncher.data

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileValidation
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 5-Tier Offline-First + Online Auto-Caching Tile Repository for Siberia & R-255.
 *
 * Tier 1: External `/sdcard/Maps/siberia_auto.mbtiles` (or `/sdcard/hulauncher/siberia_auto.mbtiles`)
 * Tier 2: Persistent disk cache (`/sdcard/hulauncher/cache/{z}/{x}/{y}.png` -> app cache fallback, 256 MB LRU cap)
 * Tier 3: Embedded `assets/map/siberia_base.mbtiles` (z6..z16) mounted FIRST via zero-copy FileChannel
 * Tier 4: Online OSM (`tile.openstreetmap.org`) bounded to 2 concurrent fetches, 512 KB cap, 429/503 backoff, paused if disk cache unwritable
 * Tier 5: Instant zero-allocation GPU crop from nearest in-RAM ancestor tile (down to z6 / up to 12 zoom steps)
 *
 * Night tiles are pre-tinted in-place on `Dispatchers.IO` via [NightTileTinter] separable 512 B RGB_565 LUT,
 * removing per-tile `ColorMatrixColorFilter` fragment shader overhead on PowerVR GE8320.
 */
class TileRepository internal constructor(
    context: Context,
    userAgent: String = APP_USER_AGENT,
    initialNight: Boolean = true,
    mbtilesStorageOverride: MbtilesStorage? = null,
    diskCacheOverride: TileDiskCache? = null,
    private val bitmapDecoderOverride: ((ByteArray, Int, Int) -> Pair<Bitmap?, Boolean>)? = null,
    private val nightTinterOverride: ((Bitmap) -> NightTileTinter.TintResult)? = null,
    private val tileHttpFetcherOverride: ((Int, Int, Int) -> ByteArray?)? = null,
    private val isOnlineOverride: (() -> Boolean)? = null
) : Closeable {
    constructor(
        context: Context,
        userAgent: String = APP_USER_AGENT,
        initialNight: Boolean = true
    ) : this(context, userAgent, initialNight, null, null, null, null, null, null)

    private val appContext = context.applicationContext
    private val tileWorkerDispatcher = Dispatchers.IO.limitedParallelism(MAX_TILE_WORKERS)
    private val storageInitDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val diskWriteDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val networkFetchDispatcher by lazy { Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_HTTP_FETCHES) }
    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        DataNetSecurity.warn(TAG, "TileRepository coroutine error: ${t.javaClass.simpleName}")
    }
    private val scope = CoroutineScope(SupervisorJob() + tileWorkerDispatcher + exceptionHandler)

    private val storageLock = Any()
    private val externalProbeLock = Any()
    private val paletteGate = TilePaletteGate(initialNight = initialNight)
    private val missGuard = TileMissGuard(MAX_OFFLINE_MISS_ENTRIES, MAX_COOLDOWN_ENTRIES)
    private val networkSemaphore = Semaphore(MAX_CONCURRENT_HTTP_FETCHES)
    private val storageReady = CompletableDeferred<Unit>()
    private val externalStorageReady = CompletableDeferred<Unit>()
    private val tileCountRequested = AtomicBoolean(false)
    private val revisionFlushScheduled = AtomicBoolean(false)
    private val rescanRunning = AtomicBoolean(false)
    private val rescanPending = AtomicBoolean(false)
    private val rescanForceExternal = AtomicBoolean(false)
    private val initialPruneScheduled = AtomicBoolean(false)
    private val pendingDiskWrites = AtomicInteger(0)
    @Volatile
    private var closed = false

    private val mbtilesStorage = mbtilesStorageOverride ?: MbtilesStorage(appContext)
    private val diskCache = diskCacheOverride ?: TileDiskCache(appContext)
    private val scratchPools = TileScratchPools(SCRATCH_POOL_CAPACITY)
    private val reusePool = TileBitmapReusePool(REUSE_POOL_CAPACITY, MIN_POOL_BEFORE_REUSE, POOL_REUSE_QUARANTINE_MS, MIN_REUSE_FRAME_FENCE_DELTA)

    // Cap RAM bitmap cache to 8 MiB on low_ram=true head units (64 RGB_565 tiles = 2x max 32-tile viewport)
    private val memoryCacheBytes: Int = run {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true
        val maxMem = Runtime.getRuntime().maxMemory().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (isLowRam) (maxMem / 12).coerceIn(6 * 1024 * 1024, 8 * 1024 * 1024)
        else (maxMem / 7).coerceIn(8 * 1024 * 1024, 18 * 1024 * 1024)
    }

    private class ActiveTileRequest(val genToken: Int, val seq: Long, @Volatile var job: Job? = null)

    private val bitmapCache = PrimitiveLongBitmapLruCache(memoryCacheBytes) { _, oldValue, newValue ->
        if (newValue == null && reusePool.isEligible(oldValue)) {
            offerToReusePoolIfAllowed(oldValue, monotonicNowMs(), Build.VERSION.SDK_INT)
        }
    }

    internal enum class DecodeOutcome { STORED, INVALID_OR_EMPTY, STALE_GENERATION, TRANSIENT_ERROR }

    private val inFlightEvictLock = Any()
    private val inFlightSeq = AtomicLong(0L)
    private val inFlight = ConcurrentHashMap<Long, Int>()
    private val inFlightRequests = ConcurrentHashMap<Long, ActiveTileRequest>()
    private val ancestorWarmInFlight = ConcurrentHashMap<Long, Int>()

    private val _revisionFlow = MutableStateFlow(0L)
    val revisionFlow: StateFlow<Long> = _revisionFlow.asStateFlow()

    private val _status = MutableStateFlow(TileEngineStatus())
    val status: StateFlow<TileEngineStatus> = _status.asStateFlow()

    private val httpClient = OsmTileHttpClient(
        context = appContext,
        userAgent = userAgent,
        onInternetAvailable = ::onNetworkReconnected
    )

    init {
        enqueueStorageInit(forceReprobeExternal = false)
    }

    /** Signals a committed map canvas draw pass so evicted bitmaps advance past RenderThread quarantine. */
    fun onMapFrameDrawn() = reusePool.onFrameDrawn()

    /** Switches cached tile palette between Day and Night; flushes RAM cache cleanly on transition. */
    fun setNightMode(isNight: Boolean) {
        if (closed) return
        paletteGate.flipIfChanged(isNight) {
            withPoolingSuppressed { bitmapCache.evictAll(); clearReusePool() }
            clearInFlightRequests(); ancestorWarmInFlight.clear()
            bumpRevisionImmediate()
        }
    }

    /** Re-scans external SD storage & disk cache (coalesced single-flight off tile workers). */
    fun rescanStorage() {
        enqueueStorageInit(forceReprobeExternal = true)
    }

    private fun enqueueStorageInit(forceReprobeExternal: Boolean) {
        if (closed) return
        if (forceReprobeExternal) rescanForceExternal.set(true)
        rescanPending.set(true)
        if (!rescanRunning.compareAndSet(false, true)) return
        scope.launch(storageInitDispatcher) {
            try {
                while (!closed && rescanPending.getAndSet(false)) {
                    initStorage(forceReprobeExternal = rescanForceExternal.getAndSet(false))
                }
            } finally {
                rescanRunning.set(false)
                if (!closed && rescanPending.get()) enqueueStorageInit(false)
            }
        }
    }

    /** Lazily queries embedded MBTiles tile count only when Customizer's System & Maps tab opens. */
    fun ensureEmbeddedTileCountLoaded() {
        if (closed || !tileCountRequested.compareAndSet(false, true)) return
        scope.launch {
            storageReady.await()
            if (closed) return@launch
            val count = mbtilesStorage.getEmbeddedTileCount()
            if (closed) return@launch
            if (count > 0) _status.update { it.copy(embeddedTileCount = count) } else tileCountRequested.set(false)
        }
    }

    private fun initStorage(forceReprobeExternal: Boolean = false) {
        // Phase 1 runs OUTSIDE storageLock (serialized via storageInitDispatcher + MbtilesStorage.embeddedMountLock)
        // so close() never blocks on 12.34 MiB embedded extraction/fsync and can interrupt copy immediately.
        try {
            if (!closed) {
                mbtilesStorage.mountEmbedded(forceReprobeExternal)
                if (!closed) {
                    _status.update { it.copy(embeddedReady = mbtilesStorage.isEmbeddedAvailable) }
                    bumpRevisionImmediate()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            DataNetSecurity.warn(TAG, "Embedded storage init failed: ${t.javaClass.simpleName}")
            if (!closed) {
                _status.update { it.copy(embeddedReady = mbtilesStorage.isEmbeddedAvailable) }
                bumpRevisionImmediate()
            }
        } finally {
            storageReady.complete(Unit)
        }
        // Phase 2 runs OUTSIDE storageLock so external SD MBTiles staging never blocks close() or cache ops
        synchronized(externalProbeLock) {
            try {
                if (!closed) {
                    if (tileHttpFetcherOverride == null && isOnlineOverride == null) httpClient.start()
                    val externalChanged = mbtilesStorage.probeExternal(forceReprobeExternal)
                    if (!closed) finishExternalStorageInit(externalChanged)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                DataNetSecurity.warn(TAG, "External storage init failed: ${t.javaClass.simpleName}")
                if (!closed) {
                    runCatching { diskCache.init() }
                    val fallbackDiag = mbtilesStorage.runtimeExternalDiagnostic().takeIf {
                        it != MbtilesDiagnosticCode.UNVALIDATED && it != MbtilesDiagnosticCode.OK
                    } ?: MbtilesDiagnosticCode.CORRUPT_SQLITE
                    _status.update {
                        it.copy(
                            hasExternalMbtiles = false,
                            embeddedReady = mbtilesStorage.isEmbeddedAvailable,
                            externalDiagnostic = fallbackDiag,
                            externalTileCount = 0
                        )
                    }
                    bumpRevisionImmediate()
                }
            } finally {
                externalStorageReady.complete(Unit)
            }
        }
        if (closed || !initialPruneScheduled.compareAndSet(false, true)) return
        scope.launch(diskWriteDispatcher) {
            delay(INITIAL_DISK_PRUNE_DELAY_MS)
            if (!closed) diskCache.pruneIfNeeded(force = false)
        }
    }

    private fun finishExternalStorageInit(externalChanged: Boolean) {
        val hasExternalNow = mbtilesStorage.isExternalAvailable
        diskCache.init()
        if (externalChanged) {
            paletteGate.invalidateGeneration {
                withPoolingSuppressed { bitmapCache.evictAll(); clearReusePool() }
                clearInFlightRequests(); ancestorWarmInFlight.clear()
            }
        }
        missGuard.onStorageEpochAdvanced()
        _status.update {
            it.copy(
                hasExternalMbtiles = hasExternalNow,
                embeddedReady = mbtilesStorage.isEmbeddedAvailable,
                externalDiagnostic = mbtilesStorage.externalDiagnosticCode,
                externalTileCount = mbtilesStorage.externalTileCount
            )
        }
        bumpRevisionImmediate()
    }

    private fun syncStorageAvailabilityStatus() {
        val extAvail = mbtilesStorage.isExternalAvailable
        val embAvail = mbtilesStorage.isEmbeddedAvailable
        val cur = _status.value
        if (cur.hasExternalMbtiles != extAvail || cur.embeddedReady != embAvail) {
            val extDiag = if (extAvail) mbtilesStorage.externalDiagnosticCode else mbtilesStorage.runtimeExternalDiagnostic()
            val extCount = if (extAvail) mbtilesStorage.externalTileCount else 0
            _status.update {
                it.copy(
                    hasExternalMbtiles = extAvail,
                    embeddedReady = embAvail,
                    externalDiagnostic = extDiag,
                    externalTileCount = extCount
                )
            }
        }
    }

    private fun onNetworkReconnected() {
        if (!closed && missGuard.onNetworkReconnected()) bumpRevisionImmediate()
    }

    /**
     * Zero-allocation synchronous RAM lookup for the Compose Canvas draw pass.
     * Validates tile coordinate bounds, never blocks UI thread, and schedules async 5-tier load on miss.
     */
    fun getTileOrSchedule(z: Int, x: Int, y: Int): Bitmap? {
        if (closed || !isValidTileCoord(z, x, y)) return null
        val packed = packTileKey(z, x, y)
        val hit = bitmapCache.get(packed)
        if (hit != null && !hit.isRecycled) return hit

        val nowMono = SystemClock.elapsedRealtime()
        if (missGuard.isInCooldown(packed, nowMono)) {
            return null
        }

        val genToken = paletteGate.generation()
        val req = admitInFlightViewportRequest(packed, genToken) ?: return null
        val job = scope.launch {
            var retryAfterRelease = false
            try {
                retryAfterRelease = loadTileAsync(packed, z, x, y, genToken)
            } finally {
                inFlight.remove(packed, genToken)
                inFlightRequests.remove(packed, req)
            }
            if (retryAfterRelease && !closed && paletteGate.isCurrent(genToken)) bumpRevisionCoalesced()
        }
        req.job = job
        if (closed || inFlightRequests[packed] !== req) job.cancel()
        return null
    }

    private fun admitInFlightViewportRequest(packed: Long, genToken: Int): ActiveTileRequest? {
        var evictedJobs: ArrayList<Job>? = null
        val req = synchronized(inFlightEvictLock) {
            if (closed) return null
            val existing = inFlight[packed]
            if (existing != null && existing >= genToken) return null
            if (existing != null) inFlightRequests.remove(packed)?.job?.let { (evictedJobs ?: ArrayList<Job>(2).also { l -> evictedJobs = l }).add(it) }
            while (inFlight.size >= MAX_IN_FLIGHT_TILES) {
                var oldestKey = INVALID_PACKED_KEY; var oldestSeq = Long.MAX_VALUE
                for ((k, v) in inFlightRequests) if (k != packed && v.seq < oldestSeq) { oldestSeq = v.seq; oldestKey = k }
                if (oldestKey == INVALID_PACKED_KEY) oldestKey = inFlight.keys.firstOrNull { it != packed } ?: break
                inFlight.remove(oldestKey)
                inFlightRequests.remove(oldestKey)?.job?.let { (evictedJobs ?: ArrayList<Job>(2).also { l -> evictedJobs = l }).add(it) }
            }
            val next = ActiveTileRequest(genToken, inFlightSeq.incrementAndGet())
            inFlight[packed] = genToken
            inFlightRequests[packed] = next
            next
        }
        evictedJobs?.forEach { it.cancel() }
        return req
    }

    private fun clearInFlightRequests() {
        val jobs = synchronized(inFlightEvictLock) {
            val list = inFlightRequests.values.mapNotNull { it.job }
            inFlight.clear(); inFlightRequests.clear()
            list
        }
        jobs.forEach { it.cancel() }
    }

    /**
     * Zero-allocation synchronous Tier-5 fallback: walks ancestors down to z = 6 (up to 12 zoom steps)
     * in RAM and populates [outSrcRect] in place via [TileAncestorMath.populateCropBounds].
     */
    fun findAncestorTile(
        z: Int,
        x: Int,
        y: Int,
        outSrcRect: Rect,
        maxSteps: Int = TileAncestorMath.MAX_ANCESTOR_STEPS
    ): Bitmap? {
        if (closed || !isValidTileCoord(z, x, y)) return null
        var step = 1
        var firstWarmPacked = INVALID_PACKED_KEY
        while (step <= maxSteps && z - step >= TileAncestorMath.MIN_ANCESTOR_ZOOM) {
            val az = z - step
            val ax = x shr step
            val ay = y shr step
            val ancestorPacked = packTileKey(az, ax, ay)
            val bmp = bitmapCache.get(ancestorPacked)
            if (bmp != null && !bmp.isRecycled) {
                val ltrb = acquireCropBounds()
                try {
                    TileAncestorMath.populateCropBounds(x, y, step, bmp.width, bmp.height, ltrb)
                    outSrcRect.set(ltrb[0], ltrb[1], ltrb[2], ltrb[3])
                } finally {
                    releaseCropBounds(ltrb)
                }
                return bmp
            }
            if (firstWarmPacked == INVALID_PACKED_KEY && !missGuard.isOfflineMiss(ancestorPacked)) {
                firstWarmPacked = ancestorPacked
            }
            step++
        }

        if (firstWarmPacked != INVALID_PACKED_KEY) {
            scheduleOfflineAncestorChain(firstWarmPacked)
        }
        return null
    }

    private fun scheduleOfflineAncestorChain(startPacked: Long) {
        if (closed || bitmapCache.get(startPacked) != null) return
        val genToken = paletteGate.generation()
        if (!acquireInFlightSlot(ancestorWarmInFlight, startPacked, genToken, MAX_ANCESTOR_WARM_IN_FLIGHT)) return
        scope.launch {
            val acquired = LongArray(MAX_ANCESTOR_CHAIN_KEYS)
            var acquiredCount = 0
            acquired[acquiredCount++] = startPacked
            try {
                storageReady.await()
                var cz = unpackZ(startPacked); var cx = unpackX(startPacked); var cy = unpackY(startPacked)
                while (cz >= TileAncestorMath.MIN_ANCESTOR_ZOOM) {
                    ensureActive()
                    if (closed || !paletteGate.isCurrent(genToken)) break
                    val packed = packTileKey(cz, cx, cy)
                    if (bitmapCache.get(packed) != null) break
                    if (packed != startPacked) {
                        if (acquiredCount >= acquired.size || !acquireInFlightSlot(ancestorWarmInFlight, packed, genToken, MAX_ANCESTOR_WARM_IN_FLIGHT)) break
                        acquired[acquiredCount++] = packed
                    }
                    if (!missGuard.isOfflineMiss(packed)) {
                        val externalReadyAtStart = externalStorageReady.isCompleted
                        val storageGenAtStart = missGuard.currentStorageGeneration()
                        when (loadOfflineOnly(packed, cz, cx, cy)) {
                            DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> break
                            DecodeOutcome.INVALID_OR_EMPTY -> missGuard.recordOfflineMissIfCurrent(packed, externalReadyAtStart, storageGenAtStart)
                        }
                    }
                    cz -= 1; cx = cx shr 1; cy = cy shr 1
                }
            } finally {
                for (i in 0 until acquiredCount) ancestorWarmInFlight.remove(acquired[i], genToken)
            }
        }
    }

    private fun loadOfflineOnly(
        packed: Long,
        z: Int,
        x: Int,
        y: Int,
        tryEmbedded: Boolean = true
    ): DecodeOutcome {
        val extBytes = mbtilesStorage.getExternalTile(z, x, y)
        if (extBytes == null) {
            syncStorageAvailabilityStatus()
        } else {
            when (val res = decodeAndStore(packed, extBytes, TileSourceTier.EXTERNAL_MBTILES)) {
                DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return res
                DecodeOutcome.INVALID_OR_EMPTY -> Unit
            }
        }

        val diskBytes = diskCache.read(z, x, y)
        if (diskBytes != null) {
            when (val res = decodeAndStore(packed, diskBytes, TileSourceTier.DISK_CACHE)) {
                DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return res
                DecodeOutcome.INVALID_OR_EMPTY -> diskCache.deleteCorrupt(z, x, y)
            }
        }

        if (tryEmbedded) {
            val embBytes = mbtilesStorage.getEmbeddedTile(z, x, y)
            if (embBytes == null) {
                syncStorageAvailabilityStatus()
            } else {
                return decodeAndStore(packed, embBytes, TileSourceTier.EMBEDDED_SIBERIA)
            }
        }

        return DecodeOutcome.INVALID_OR_EMPTY
    }

    private suspend fun loadTileAsync(packed: Long, z: Int, x: Int, y: Int, genToken: Int): Boolean {
        storageReady.await()
        if (closed || !paletteGate.isCurrent(genToken)) return false

        var storageGenAtStart = missGuard.currentStorageGeneration()
        if (!missGuard.isOfflineMiss(packed)) {
            if (!externalStorageReady.isCompleted) {
                val embBytes = mbtilesStorage.getEmbeddedTile(z, x, y)
                if (embBytes == null) {
                    syncStorageAvailabilityStatus()
                } else {
                    when (decodeAndStore(packed, embBytes, TileSourceTier.EMBEDDED_SIBERIA)) {
                        DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return false
                        DecodeOutcome.INVALID_OR_EMPTY -> Unit
                    }
                }
                externalStorageReady.await()
                if (closed || !paletteGate.isCurrent(genToken)) return false
                storageGenAtStart = missGuard.currentStorageGeneration()
                when (loadOfflineOnly(packed, z, x, y, tryEmbedded = false)) {
                    DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return false
                    DecodeOutcome.INVALID_OR_EMPTY -> {
                        missGuard.recordOfflineMissIfCurrent(packed, true, storageGenAtStart)
                    }
                }
            } else {
                storageGenAtStart = missGuard.currentStorageGeneration()
                when (loadOfflineOnly(packed, z, x, y)) {
                    DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return false
                    DecodeOutcome.INVALID_OR_EMPTY -> {
                        missGuard.recordOfflineMissIfCurrent(packed, true, storageGenAtStart)
                    }
                }
            }
        }

        if (closed || !paletteGate.isCurrent(genToken)) return false
        val reconnectEpochAtStart = missGuard.currentReconnectEpoch()
        val nowMono = SystemClock.elapsedRealtime()
        val isOnline = isOnlineOverride?.invoke() ?: httpClient.isNetworkConnected()
        val canCacheOnline = tileHttpFetcherOverride != null || diskCache.isWritableForOnlineCaching()
        if (isOnline && canCacheOnline && !httpClient.isBackedOff(nowMono)) {
            val netBytes = networkSemaphore.withPermit {
                kotlin.coroutines.coroutineContext.ensureActive()
                if (closed || !paletteGate.isCurrent(genToken) || httpClient.isBackedOff()) {
                    null
                } else {
                    withContext(networkFetchDispatcher) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        if (closed || !paletteGate.isCurrent(genToken) || httpClient.isBackedOff()) null
                        else tileHttpFetcherOverride?.invoke(z, x, y) ?: httpClient.fetchTile(z, x, y, coroutineContext[Job])
                    }
                }
            }
            if (closed) return false
            if (netBytes != null) {
                when (decodeAndStore(packed, netBytes, TileSourceTier.ONLINE_OSM)) {
                    DecodeOutcome.STORED -> {
                        _status.update { it.copy(downloadedSessionTiles = it.downloadedSessionTiles + 1) }
                        persistOnlineTileToDisk(packed, z, x, y, netBytes)
                        return false
                    }
                    DecodeOutcome.STALE_GENERATION -> {
                        persistOnlineTileToDisk(packed, z, x, y, netBytes)
                        return false
                    }
                    DecodeOutcome.TRANSIENT_ERROR -> return false
                    DecodeOutcome.INVALID_OR_EMPTY -> Unit
                }
            }
            if (!closed && paletteGate.isCurrent(genToken)) {
                val nowAfter = SystemClock.elapsedRealtime()
                val recorded = missGuard.recordCooldownIfCurrent(
                    packed, nowAfter + NETWORK_MISS_COOLDOWN_MS, reconnectEpochAtStart, nowAfter, storageGenAtStart
                )
                if (!recorded && (
                        missGuard.currentReconnectEpoch() != reconnectEpochAtStart ||
                            missGuard.currentStorageGeneration() != storageGenAtStart
                        )
                ) {
                    return true
                }
            }
        } else if (!closed && paletteGate.isCurrent(genToken)) {
            val recorded = missGuard.recordCooldownIfCurrent(
                packed, nowMono + OFFLINE_MISS_COOLDOWN_MS, reconnectEpochAtStart, nowMono, storageGenAtStart
            )
            if (!recorded && (
                    missGuard.currentReconnectEpoch() != reconnectEpochAtStart ||
                        missGuard.currentStorageGeneration() != storageGenAtStart
                    )
            ) {
                return true
            }
        }
        return false
    }

    private fun persistOnlineTileToDisk(packed: Long, z: Int, x: Int, y: Int, netBytes: ByteArray) {
        if (closed) return
        if (pendingDiskWrites.incrementAndGet() > MAX_PENDING_DISK_WRITES) {
            pendingDiskWrites.decrementAndGet()
            return
        }
        try {
            scope.launch(diskWriteDispatcher) {
                try {
                    externalStorageReady.await()
                    if (closed) return@launch
                    if (diskCache.writeAtomic(z, x, y, netBytes)) {
                        missGuard.clearKey(packed)
                        if (!closed && bitmapCache.get(packed) == null) bumpRevisionCoalesced()
                    }
                } finally {
                    pendingDiskWrites.decrementAndGet()
                }
            }
        } catch (t: Throwable) {
            pendingDiskWrites.decrementAndGet()
            throw t
        }
    }

    private fun handleDecodeOom() {
        withPoolingSuppressed { bitmapCache.trimToSize(memoryCacheBytes / 2); clearReusePool() }
        NightTileTinter.clearScratchPools()
    }

    internal fun mapNightTintResult(result: NightTileTinter.TintResult): DecodeOutcome = when (result) {
        NightTileTinter.TintResult.TINTED -> DecodeOutcome.STORED
        NightTileTinter.TintResult.OOM -> { handleDecodeOom(); DecodeOutcome.TRANSIENT_ERROR }
        NightTileTinter.TintResult.FAILED -> DecodeOutcome.INVALID_OR_EMPTY
    }

    internal fun applyNightTintAndVerify(bmp: Bitmap): Boolean =
        mapNightTintResult(nightTinterOverride?.invoke(bmp) ?: NightTileTinter.tintInPlace(bmp)) == DecodeOutcome.STORED

    private fun decodeAndStore(packed: Long, bytes: ByteArray?, tier: TileSourceTier): DecodeOutcome {
        val packedDims = TileValidation.parseValidTileDimensions(bytes)
        if (packedDims < 0L || bytes == null) return DecodeOutcome.INVALID_OR_EMPTY
        val paletteToken = paletteGate.snapshotPacked()
        val genAtStart = TilePaletteGate.unpackGeneration(paletteToken)
        val applyNight = TilePaletteGate.unpackIsNight(paletteToken)

        val outW = TileValidation.unpackWidth(packedDims)
        val outH = TileValidation.unpackHeight(packedDims)
        val (bmp, transientOom) = bitmapDecoderOverride?.invoke(bytes, outW, outH) ?: decodeTileBitmap(bytes, outW, outH)
        if (bmp == null) return if (transientOom) DecodeOutcome.TRANSIENT_ERROR else DecodeOutcome.INVALID_OR_EMPTY
        if (bmp.width !in 1..TileValidation.MAX_PNG_DIMENSION || bmp.height !in 1..TileValidation.MAX_PNG_DIMENSION) {
            return DecodeOutcome.INVALID_OR_EMPTY
        }
        if (!paletteGate.isCurrent(genAtStart)) return DecodeOutcome.STALE_GENERATION
        if (applyNight) {
            val tintOutcome = mapNightTintResult(nightTinterOverride?.invoke(bmp) ?: NightTileTinter.tintInPlace(bmp))
            if (tintOutcome != DecodeOutcome.STORED) return tintOutcome
        }
        // Atomically verify paletteGeneration and insert under paletteLock so Day↔Night flips cannot pollute cache.
        val stored = paletteGate.commitIfCurrent(genAtStart) { bitmapCache.put(packed, bmp) }
        if (!stored) return DecodeOutcome.STALE_GENERATION
        missGuard.clearKey(packed)
        if (_status.value.lastTier != tier) _status.update { if (it.lastTier == tier) it else it.copy(lastTier = tier) }
        bumpRevisionCoalesced()
        return DecodeOutcome.STORED
    }

    private fun decodeTileBitmap(bytes: ByteArray, outW: Int, outH: Int): Pair<Bitmap?, Boolean> {
        val decodeOpts = acquireDecodeOptions().apply {
            inJustDecodeBounds = false; inPreferredConfig = Bitmap.Config.RGB_565
            inMutable = true; inSampleSize = 1
            inBitmap = if (recordDecodedPayloadForPoolDemand(bytes, outW, outH, Build.VERSION.SDK_INT)) {
                acquireReusableBitmap()
            } else null
        }
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) to false
        } catch (_: IllegalArgumentException) {
            decodeOpts.inBitmap = null
            decodeWithoutInBitmap(bytes, decodeOpts)
        } catch (_: OutOfMemoryError) {
            handleDecodeOom(); null to true
        } catch (_: Exception) {
            null to false
        } finally {
            releaseDecodeOptions(decodeOpts)
        }
    }

    private fun decodeWithoutInBitmap(bytes: ByteArray, decodeOpts: BitmapFactory.Options): Pair<Bitmap?, Boolean> =
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) to false
        } catch (_: OutOfMemoryError) {
            handleDecodeOom(); null to true
        } catch (_: Exception) {
            null to false
        }

    private fun monotonicNowMs(): Long {
        val mono = SystemClock.elapsedRealtime()
        return if (mono > 0L) mono else System.currentTimeMillis()
    }

    private fun acquireReusableBitmap(): Bitmap? = reusePool.acquire(monotonicNowMs())

    internal fun recordDecodedPayloadForPoolDemand(
        bytes: ByteArray, width: Int, height: Int, sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean = reusePool.recordPayloadDemand(bytes, width, height, sdkInt)

    internal fun offerToReusePoolIfAllowed(
        bmp: Bitmap, evictedMonoMs: Long, sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean = reusePool.offerIfAllowed(bmp, evictedMonoMs, sdkInt, closed)

    internal fun reusePoolSizeForTest(): Int = reusePool.size()
    internal fun currentPaletteGenerationForTest(): Int = paletteGate.generation()
    internal fun isNightModeForTest(): Boolean = TilePaletteGate.unpackIsNight(paletteGate.snapshotPacked())

    private fun clearReusePool() = reusePool.clear()

    internal fun acquireDecodeOptions(): BitmapFactory.Options = scratchPools.acquireOptions()
    internal fun releaseDecodeOptions(opts: BitmapFactory.Options) = scratchPools.releaseOptions(opts, closed)
    internal fun acquireCropBounds(): IntArray = scratchPools.acquireCropBounds()
    internal fun releaseCropBounds(buf: IntArray) = scratchPools.releaseCropBounds(buf, closed)
    internal fun scratchPoolSizes(): Pair<Int, Int> = scratchPools.sizes()
    private fun clearScratchPools() = scratchPools.clear()

    private fun bumpRevisionImmediate() { _revisionFlow.update { it + 1L } }

    private fun bumpRevisionCoalesced() {
        if (closed) return
        if (revisionFlushScheduled.compareAndSet(false, true)) {
            scope.launch(Dispatchers.Default) {
                try { delay(REVISION_COALESCE_MS) } finally { revisionFlushScheduled.set(false) }
                if (!closed) _revisionFlow.update { it + 1L }
            }
        }
    }

    private inline fun withPoolingSuppressed(block: () -> Unit) = reusePool.withSuppressed(block)

    fun onTrimMemory(keepFraction: Float = 0.33f) {
        val target = (memoryCacheBytes * keepFraction.coerceIn(0f, 1f)).toInt()
        withPoolingSuppressed { bitmapCache.trimToSize(target); clearReusePool() }
        clearScratchPools()
        NightTileTinter.clearScratchPools()
    }

    override fun close() {
        closed = true
        mbtilesStorage.close()
        httpClient.close()
        diskCache.close()
        scope.cancel()
        synchronized(storageLock) {
            paletteGate.closeAndRun {
                withPoolingSuppressed { bitmapCache.evictAll(); clearReusePool() }
                clearInFlightRequests(); ancestorWarmInFlight.clear()
            }
        }
        clearScratchPools()
        NightTileTinter.clearScratchPools()
    }

    companion object {
        private const val TAG = "TileRepository"
        const val APP_USER_AGENT = DataNetSecurity.DEFAULT_USER_AGENT
        private const val MAX_TILE_WORKERS = 3
        private const val SCRATCH_POOL_CAPACITY = 3
        private const val STANDARD_TILE_PX = 256
        private const val REUSE_POOL_CAPACITY = 10
        internal const val MIN_POOL_BEFORE_REUSE = 4
        internal const val POOL_REUSE_QUARANTINE_MS = 250L
        private const val MIN_REUSE_FRAME_FENCE_DELTA = 2L
        private const val MAX_IN_FLIGHT_TILES = 48
        private const val MAX_ANCESTOR_WARM_IN_FLIGHT = 24
        private const val MAX_ANCESTOR_CHAIN_KEYS = 24
        private const val MAX_PENDING_DISK_WRITES = 24
        private const val INVALID_PACKED_KEY = -1L
        private const val MAX_CONCURRENT_HTTP_FETCHES = 2
        private const val MAX_COOLDOWN_ENTRIES = 2048
        private const val MAX_OFFLINE_MISS_ENTRIES = 2048
        private const val NETWORK_MISS_COOLDOWN_MS = 45_000L
        private const val OFFLINE_MISS_COOLDOWN_MS = 15_000L
        private const val INITIAL_DISK_PRUNE_DELAY_MS = 15_000L
        private const val REVISION_COALESCE_MS = 16L

        internal fun shouldUseInBitmapForPayload(bytes: ByteArray, width: Int, height: Int, sdkInt: Int): Boolean =
            TileBitmapReusePool.shouldUseInBitmapForPayload(bytes, width, height, sdkInt)

        internal fun shouldOfferToReusePool(sdkInt: Int, hasNonWebpDemand: Boolean): Boolean =
            TileBitmapReusePool.shouldOffer(sdkInt, hasNonWebpDemand)

        internal fun isValidTileCoord(z: Int, x: Int, y: Int): Boolean = DataTileGuards.isValidTileCoord(z, x, y)

        internal fun isPoolEntryReady(poolSize: Int, evictedMonoMs: Long, nowMonoMs: Long): Boolean =
            poolSize >= MIN_POOL_BEFORE_REUSE && (nowMonoMs - evictedMonoMs) >= POOL_REUSE_QUARANTINE_MS

        internal fun shouldRecordOfflineMiss(
            externalReadyAtStart: Boolean, storageGenAtStart: Int, currentStorageGen: Int
        ): Boolean = DataTileGuards.shouldRecordOfflineMiss(externalReadyAtStart, storageGenAtStart, currentStorageGen)

        internal fun acquireInFlightSlot(
            map: ConcurrentHashMap<Long, Int>, packed: Long, genToken: Int, maxEntries: Int = Int.MAX_VALUE
        ): Boolean {
            while (true) {
                val existing = map[packed]
                if (existing != null) {
                    if (existing >= genToken) return false
                    if (map.replace(packed, existing, genToken)) return true
                    continue
                }
                if (map.size >= maxEntries) return false
                if (map.putIfAbsent(packed, genToken) == null) return true
            }
        }

        fun packTileKey(z: Int, x: Int, y: Int): Long = DataTileGuards.packTileKey(z, x, y)
        fun unpackZ(packed: Long): Int = DataTileGuards.unpackZ(packed)
        fun unpackX(packed: Long): Int = DataTileGuards.unpackX(packed)
        fun unpackY(packed: Long): Int = DataTileGuards.unpackY(packed)
    }
}
