package tools.hulauncher.data

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

enum class TileSourceTier(val labelRu: String) {
    EXTERNAL_MBTILES("MBTiles SD"),
    DISK_CACHE("Кэш SD"),
    EMBEDDED_SIBERIA("Офлайн Сибирь"),
    ONLINE_OSM("Онлайн + Кэш"),
    ANCESTOR_FALLBACK("Офлайн (масштаб)")
}

@Immutable
data class TileEngineStatus(
    val lastTier: TileSourceTier = TileSourceTier.EMBEDDED_SIBERIA,
    val hasExternalMbtiles: Boolean = false,
    val embeddedReady: Boolean = false,
    val embeddedTileCount: Int = 0,
    val downloadedSessionTiles: Int = 0,
    val externalDiagnostic: MbtilesDiagnosticCode = MbtilesDiagnosticCode.UNVALIDATED,
    val externalTileCount: Int = 0
)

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
    private val diskWriteDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val networkFetchDispatcher by lazy {
        Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_HTTP_FETCHES)
    }
    private val scope = CoroutineScope(SupervisorJob() + tileWorkerDispatcher)

    private val storageLock = Any()
    private val externalProbeLock = Any()
    private val poolLock = Any()
    private val paletteGate = TilePaletteGate(initialNight = initialNight)
    private val missGuard = TileMissGuard(MAX_OFFLINE_MISS_ENTRIES, MAX_COOLDOWN_ENTRIES)
    private val networkSemaphore = Semaphore(MAX_CONCURRENT_HTTP_FETCHES)
    private val storageReady = CompletableDeferred<Unit>()
    private val externalStorageReady = CompletableDeferred<Unit>()
    private val suppressPoolingDepth = AtomicInteger(0)
    private val hasNonWebpInBitmapDemand = AtomicBoolean(false)
    private val tileCountRequested = AtomicBoolean(false)
    private val revisionFlushScheduled = AtomicBoolean(false)
    @Volatile
    private var closed = false

    private val mbtilesStorage = mbtilesStorageOverride ?: MbtilesStorage(appContext)
    private val diskCache = diskCacheOverride ?: TileDiskCache(appContext)
    private val scratchLock = Any()
    private val decodeOptionsPool = ArrayDeque<BitmapFactory.Options>(SCRATCH_POOL_CAPACITY)
    private val cropBoundsPool = ArrayDeque<IntArray>(SCRATCH_POOL_CAPACITY)

    // Cap RAM bitmap cache to 8 MiB on low_ram=true head units (64 RGB_565 tiles = 2x max 32-tile viewport)
    private val memoryCacheBytes: Int = run {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true
        val maxMem = Runtime.getRuntime().maxMemory().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (isLowRam) (maxMem / 12).coerceIn(6 * 1024 * 1024, 8 * 1024 * 1024)
        else (maxMem / 7).coerceIn(8 * 1024 * 1024, 18 * 1024 * 1024)
    }

    private class PooledBitmap(
        val bitmap: Bitmap,
        val evictedMonoMs: Long
    )

    // FIFO reuse pool for evicted 256x256 RGB_565 mutable bitmaps. Enforces BOTH count depth
    // (>= MIN_POOL_BEFORE_REUSE) AND time quarantine (>= POOL_REUSE_QUARANTINE_MS) so RenderThread
    // never races with a freshly evicted tile still uploading to GPU textures.
    private val reusePool = ArrayDeque<PooledBitmap>(REUSE_POOL_CAPACITY)

    private val bitmapCache = object : LruCache<Long, Bitmap>(memoryCacheBytes) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)

        override fun entryRemoved(evicted: Boolean, key: Long, oldValue: Bitmap?, newValue: Bitmap?) {
            if (evicted && oldValue != null && oldValue !== newValue && isPoolEligible(oldValue)) {
                offerToReusePoolIfAllowed(oldValue, SystemClock.elapsedRealtime(), Build.VERSION.SDK_INT)
            }
        }
    }

    private enum class DecodeOutcome {
        STORED,
        INVALID_OR_EMPTY,
        STALE_GENERATION,
        TRANSIENT_ERROR
    }

    private val inFlight = ConcurrentHashMap<Long, Int>()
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
        scope.launch { initStorage(forceReprobeExternal = false) }
    }

    /**
     * Switches cached tile rendering palette between Day (raw OSM) and Night (pre-tinted slate-navy).
     * Idempotent no-op when unchanged; flushes RAM cache on transition so tiles re-decode cleanly.
     */
    fun setNightMode(isNight: Boolean) {
        if (closed) return
        paletteGate.flipIfChanged(isNight) {
            withPoolingSuppressed { bitmapCache.evictAll(); clearReusePool() }
            inFlight.clear(); ancestorWarmInFlight.clear()
            bumpRevisionImmediate()
        }
    }

    /** Re-scans external SD storage & disk cache (e.g. immediately after storage permission is granted). */
    fun rescanStorage() {
        if (!closed) scope.launch { initStorage(forceReprobeExternal = true) }
    }

    /**
     * Lazily queries embedded MBTiles tile count only when Customizer's System & Maps tab opens,
     * avoiding a full SQLite scan during cold boot.
     */
    fun ensureEmbeddedTileCountLoaded() {
        if (closed) return
        if (!tileCountRequested.compareAndSet(false, true)) return
        scope.launch {
            storageReady.await()
            if (closed) return@launch
            val count = mbtilesStorage.getEmbeddedTileCount()
            if (closed) return@launch
            if (count > 0) {
                _status.update { it.copy(embeddedTileCount = count) }
            } else {
                tileCountRequested.set(false)
            }
        }
    }

    private fun initStorage(forceReprobeExternal: Boolean = false) {
        synchronized(storageLock) {
            try {
                if (!closed) {
                    // Phase 1: Mount embedded Siberia MBTiles FIRST so offline tiles paint immediately on cold boot
                    mbtilesStorage.mountEmbedded(forceReprobeExternal)
                    if (!closed) {
                        _status.update { it.copy(embeddedReady = mbtilesStorage.isEmbeddedAvailable) }
                        bumpRevisionImmediate()
                    }
                }
            } finally {
                storageReady.complete(Unit)
            }
        }
        // Phase 2 runs OUTSIDE storageLock so external SD MBTiles staging never blocks close() or cache ops
        synchronized(externalProbeLock) {
            try {
                if (!closed) {
                    if (tileHttpFetcherOverride == null && isOnlineOverride == null) {
                        httpClient.start()
                    }
                    val externalChanged = mbtilesStorage.probeExternal(forceReprobeExternal)
                    if (!closed) finishExternalStorageInit(externalChanged)
                }
            } finally {
                externalStorageReady.complete(Unit)
            }
        }
        if (closed) return
        // Defer cold-boot disk-cache prune by 15s so initial map tile decodes don't contend on /sdcard FUSE IO
        scope.launch(diskWriteDispatcher) {
            delay(INITIAL_DISK_PRUNE_DELAY_MS)
            if (!closed) diskCache.pruneIfNeeded()
        }
    }

    private fun finishExternalStorageInit(externalChanged: Boolean) {
        val hasExternalNow = mbtilesStorage.isExternalAvailable
        diskCache.init()
        if (externalChanged) {
            paletteGate.invalidateGeneration {
                withPoolingSuppressed { bitmapCache.evictAll(); clearReusePool() }
                inFlight.clear(); ancestorWarmInFlight.clear()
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
            _status.update { it.copy(hasExternalMbtiles = extAvail, embeddedReady = embAvail) }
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
        if (acquireInFlightSlot(inFlight, packed, genToken)) {
            scope.launch {
                var retryAfterRelease = false
                try {
                    retryAfterRelease = loadTileAsync(packed, z, x, y, genToken)
                } finally {
                    inFlight.remove(packed, genToken)
                }
                if (retryAfterRelease && !closed && paletteGate.isCurrent(genToken)) {
                    bumpRevisionCoalesced()
                }
            }
        }
        return null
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
        if (acquireInFlightSlot(ancestorWarmInFlight, startPacked, genToken)) {
            scope.launch {
                try {
                    storageReady.await()
                    var cz = unpackZ(startPacked)
                    var cx = unpackX(startPacked)
                    var cy = unpackY(startPacked)
                    while (cz >= TileAncestorMath.MIN_ANCESTOR_ZOOM) {
                        ensureActive()
                        if (closed || !paletteGate.isCurrent(genToken)) break
                        val packed = packTileKey(cz, cx, cy)
                        if (bitmapCache.get(packed) != null) break
                        if (!missGuard.isOfflineMiss(packed)) {
                            val externalReadyAtStart = externalStorageReady.isCompleted
                            val storageGenAtStart = missGuard.currentStorageGeneration()
                            when (loadOfflineOnly(packed, cz, cx, cy)) {
                                DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> break
                                DecodeOutcome.INVALID_OR_EMPTY -> {
                                    missGuard.recordOfflineMissIfCurrent(packed, externalReadyAtStart, storageGenAtStart)
                                }
                            }
                        }
                        cz -= 1
                        cx = cx shr 1
                        cy = cy shr 1
                    }
                } finally {
                    ancestorWarmInFlight.remove(startPacked, genToken)
                }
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
                if (closed || !paletteGate.isCurrent(genToken) || httpClient.isBackedOff()) {
                    null
                } else {
                    withContext(networkFetchDispatcher) {
                        if (closed || !paletteGate.isCurrent(genToken) || httpClient.isBackedOff()) null
                        else tileHttpFetcherOverride?.invoke(z, x, y) ?: httpClient.fetchTile(z, x, y)
                    }
                }
            }
            if (closed) return false
            if (netBytes != null) {
                when (decodeAndStore(packed, netBytes, TileSourceTier.ONLINE_OSM)) {
                    DecodeOutcome.STORED -> {
                        _status.update {
                            it.copy(downloadedSessionTiles = it.downloadedSessionTiles + 1)
                        }
                        persistOnlineTileToDisk(packed, z, x, y, netBytes, triggerRedrawIfUncached = false)
                        return false
                    }
                    DecodeOutcome.STALE_GENERATION -> {
                        // Persist downloaded OSM bytes to disk cache even if palette flipped mid-decode,
                        // and clear offlineMissKeys once written so the new palette loads from disk cleanly.
                        persistOnlineTileToDisk(packed, z, x, y, netBytes, triggerRedrawIfUncached = true)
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

    private fun persistOnlineTileToDisk(
        packed: Long,
        z: Int,
        x: Int,
        y: Int,
        netBytes: ByteArray,
        triggerRedrawIfUncached: Boolean
    ) {
        if (closed) return
        scope.launch(diskWriteDispatcher) {
            externalStorageReady.await()
            if (closed) return@launch
            if (diskCache.writeAtomic(z, x, y, netBytes)) {
                missGuard.clearKey(packed)
                if (!closed && triggerRedrawIfUncached && bitmapCache.get(packed) == null) {
                    bumpRevisionCoalesced()
                }
            }
        }
    }

    private fun handleDecodeOom() {
        withPoolingSuppressed {
            bitmapCache.trimToSize(memoryCacheBytes / 2)
            clearReusePool()
        }
    }

    internal fun applyNightTintAndVerify(bmp: Bitmap): Boolean {
        val result = nightTinterOverride?.invoke(bmp) ?: NightTileTinter.tintInPlace(bmp)
        return when (result) {
            NightTileTinter.TintResult.TINTED -> true
            NightTileTinter.TintResult.OOM -> {
                handleDecodeOom()
                false
            }
            NightTileTinter.TintResult.FAILED -> false
        }
    }

    private fun decodeAndStore(packed: Long, bytes: ByteArray?, tier: TileSourceTier): DecodeOutcome {
        val packedDims = TileValidation.parseValidTileDimensions(bytes)
        if (packedDims < 0L || bytes == null) return DecodeOutcome.INVALID_OR_EMPTY
        val paletteToken = paletteGate.snapshotPacked()
        val genAtStart = TilePaletteGate.unpackGeneration(paletteToken)
        val applyNight = TilePaletteGate.unpackIsNight(paletteToken)

        val outW = TileValidation.unpackWidth(packedDims)
        val outH = TileValidation.unpackHeight(packedDims)
        val (bmp, transientOom) = bitmapDecoderOverride?.invoke(bytes, outW, outH)
            ?: decodeTileBitmap(bytes, outW, outH)
        if (bmp == null) return if (transientOom) DecodeOutcome.TRANSIENT_ERROR else DecodeOutcome.INVALID_OR_EMPTY
        if (bmp.width !in 1..TileValidation.MAX_PNG_DIMENSION || bmp.height !in 1..TileValidation.MAX_PNG_DIMENSION) {
            return DecodeOutcome.INVALID_OR_EMPTY
        }
        if (!paletteGate.isCurrent(genAtStart)) return DecodeOutcome.STALE_GENERATION
        if (applyNight && !applyNightTintAndVerify(bmp)) return DecodeOutcome.TRANSIENT_ERROR

        // Atomically verify paletteGeneration and insert under paletteLock so Day↔Night flips cannot pollute cache.
        val stored = paletteGate.commitIfCurrent(genAtStart) { bitmapCache.put(packed, bmp) }
        if (!stored) return DecodeOutcome.STALE_GENERATION
        missGuard.clearKey(packed)
        if (_status.value.lastTier != tier) {
            _status.update { if (it.lastTier == tier) it else it.copy(lastTier = tier) }
        }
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

    private fun isPoolEligible(bmp: Bitmap): Boolean =
        !bmp.isRecycled &&
            bmp.isMutable &&
            bmp.config == Bitmap.Config.RGB_565 &&
            bmp.width == STANDARD_TILE_PX &&
            bmp.height == STANDARD_TILE_PX

    private fun acquireReusableBitmap(): Bitmap? {
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(poolLock) {
            while (reusePool.isNotEmpty()) {
                val oldest = reusePool.first()
                if (!isPoolEntryReady(reusePool.size, oldest.evictedMonoMs, nowMono)) {
                    return null
                }
                reusePool.removeFirst()
                if (isPoolEligible(oldest.bitmap)) {
                    return oldest.bitmap
                }
            }
            return null
        }
    }

    internal fun recordDecodedPayloadForPoolDemand(
        bytes: ByteArray, width: Int, height: Int, sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        val eligible = shouldUseInBitmapForPayload(bytes, width, height, sdkInt)
        if (eligible && sdkInt < Build.VERSION_CODES.R) hasNonWebpInBitmapDemand.set(true)
        return eligible
    }

    internal fun offerToReusePoolIfAllowed(
        bmp: Bitmap, evictedMonoMs: Long, sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        if (!shouldOfferToReusePool(sdkInt, hasNonWebpInBitmapDemand.get())) return false
        synchronized(poolLock) {
            if (closed || suppressPoolingDepth.get() != 0) return false
            if (reusePool.size >= REUSE_POOL_CAPACITY) reusePool.removeFirst()
            reusePool.addLast(PooledBitmap(bmp, evictedMonoMs))
            return true
        }
    }

    internal fun reusePoolSizeForTest(): Int = synchronized(poolLock) { reusePool.size }
    internal fun currentPaletteGenerationForTest(): Int = paletteGate.generation()
    internal fun isNightModeForTest(): Boolean = TilePaletteGate.unpackIsNight(paletteGate.snapshotPacked())

    private fun clearReusePool() { synchronized(poolLock) { reusePool.clear() } }

    internal fun acquireDecodeOptions(): BitmapFactory.Options =
        synchronized(scratchLock) { decodeOptionsPool.removeLastOrNull() } ?: BitmapFactory.Options()

    internal fun releaseDecodeOptions(opts: BitmapFactory.Options) {
        opts.inBitmap = null
        synchronized(scratchLock) { if (!closed && decodeOptionsPool.size < SCRATCH_POOL_CAPACITY) decodeOptionsPool.addLast(opts) }
    }

    internal fun acquireCropBounds(): IntArray =
        synchronized(scratchLock) { cropBoundsPool.removeLastOrNull() } ?: IntArray(4)

    internal fun releaseCropBounds(buf: IntArray) {
        if (buf.size < 4) return
        synchronized(scratchLock) { if (!closed && cropBoundsPool.size < SCRATCH_POOL_CAPACITY) cropBoundsPool.addLast(buf) }
    }

    internal fun scratchPoolSizes(): Pair<Int, Int> = synchronized(scratchLock) { decodeOptionsPool.size to cropBoundsPool.size }

    private fun clearScratchPools() { synchronized(scratchLock) { decodeOptionsPool.clear(); cropBoundsPool.clear() } }

    private fun bumpRevisionImmediate() { _revisionFlow.update { it + 1L } }

    private fun bumpRevisionCoalesced() {
        if (closed) return
        if (revisionFlushScheduled.compareAndSet(false, true)) {
            scope.launch {
                try { delay(REVISION_COALESCE_MS) } finally { revisionFlushScheduled.set(false) }
                if (!closed) _revisionFlow.update { it + 1L }
            }
        }
    }

    private inline fun withPoolingSuppressed(block: () -> Unit) {
        suppressPoolingDepth.incrementAndGet()
        try { block() } finally { suppressPoolingDepth.decrementAndGet() }
    }

    fun onTrimMemory(keepFraction: Float = 0.33f) {
        val target = (memoryCacheBytes * keepFraction.coerceIn(0f, 1f)).toInt()
        withPoolingSuppressed { bitmapCache.trimToSize(target); clearReusePool() }
        clearScratchPools()
        NightTileTinter.clearScratchPools()
    }

    override fun close() {
        closed = true
        httpClient.close()
        diskCache.close()
        scope.cancel()
        synchronized(storageLock) {
            mbtilesStorage.close()
            paletteGate.closeAndRun {
                withPoolingSuppressed { bitmapCache.evictAll(); clearReusePool() }
                inFlight.clear(); ancestorWarmInFlight.clear()
            }
        }
        clearScratchPools()
        NightTileTinter.clearScratchPools()
    }

    companion object {
        const val APP_USER_AGENT = DataNetSecurity.DEFAULT_USER_AGENT
        private const val MAX_TILE_WORKERS = 3
        private const val SCRATCH_POOL_CAPACITY = 3
        private const val STANDARD_TILE_PX = 256
        private const val REUSE_POOL_CAPACITY = 10
        internal const val MIN_POOL_BEFORE_REUSE = 4
        internal const val POOL_REUSE_QUARANTINE_MS = 250L
        private const val INVALID_PACKED_KEY = -1L
        private const val MAX_CONCURRENT_HTTP_FETCHES = 2
        private const val MAX_COOLDOWN_ENTRIES = 2048
        private const val MAX_OFFLINE_MISS_ENTRIES = 2048
        private const val NETWORK_MISS_COOLDOWN_MS = 45_000L
        private const val OFFLINE_MISS_COOLDOWN_MS = 15_000L
        private const val INITIAL_DISK_PRUNE_DELAY_MS = 15_000L
        private const val REVISION_COALESCE_MS = 16L

        /**
         * Guards against Android 9 Pie (and YT5760B spoofed `SDK_INT=29`) `SkWebpCodec` + `RGB_565`
         * `inBitmap` `IllegalArgumentException` double-decodes and native `libhwui.so` faults.
         */
        internal fun shouldUseInBitmapForPayload(bytes: ByteArray, width: Int, height: Int, sdkInt: Int): Boolean {
            if (width != STANDARD_TILE_PX || height != STANDARD_TILE_PX) return false
            val isRiffWebp = bytes.size >= 4 &&
                bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
            return !(isRiffWebp && sdkInt <= Build.VERSION_CODES.Q)
        }

        internal fun shouldOfferToReusePool(sdkInt: Int, hasNonWebpDemand: Boolean): Boolean =
            sdkInt >= Build.VERSION_CODES.R || hasNonWebpDemand

        internal fun isValidTileCoord(z: Int, x: Int, y: Int): Boolean =
            DataTileGuards.isValidTileCoord(z, x, y)

        internal fun isPoolEntryReady(poolSize: Int, evictedMonoMs: Long, nowMonoMs: Long): Boolean =
            poolSize >= MIN_POOL_BEFORE_REUSE && (nowMonoMs - evictedMonoMs) >= POOL_REUSE_QUARANTINE_MS

        internal fun shouldRecordOfflineMiss(
            externalReadyAtStart: Boolean,
            storageGenAtStart: Int,
            currentStorageGen: Int
        ): Boolean = DataTileGuards.shouldRecordOfflineMiss(externalReadyAtStart, storageGenAtStart, currentStorageGen)

        internal fun acquireInFlightSlot(
            map: ConcurrentHashMap<Long, Int>,
            packed: Long,
            genToken: Int
        ): Boolean {
            while (true) {
                val existing = map.putIfAbsent(packed, genToken) ?: return true
                if (existing >= genToken) return false
                if (map.replace(packed, existing, genToken)) return true
            }
        }

        fun packTileKey(z: Int, x: Int, y: Int): Long =
            ((z.toLong() and 0x3FL) shl 48) or
                ((x.toLong() and 0xFFFFFFL) shl 24) or
                (y.toLong() and 0xFFFFFFL)

        fun unpackZ(packed: Long): Int = ((packed ushr 48) and 0x3FL).toInt()
        fun unpackX(packed: Long): Int = ((packed ushr 24) and 0xFFFFFFL).toInt()
        fun unpackY(packed: Long): Int = (packed and 0xFFFFFFL).toInt()
    }
}
