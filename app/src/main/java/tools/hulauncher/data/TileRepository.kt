package tools.hulauncher.data

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileValidation
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    val downloadedSessionTiles: Int = 0
)

/**
 * 5-Tier Offline-First + Online Auto-Caching Tile Repository for Siberia & R-255.
 *
 * Tier 1: External `/sdcard/Maps/siberia_auto.mbtiles` (or `/sdcard/hulauncher/siberia_auto.mbtiles`)
 * Tier 2: Persistent disk cache (`/sdcard/hulauncher/cache/{z}/{x}/{y}.png` -> app cache fallback, 256 MB LRU cap)
 * Tier 3: Embedded `assets/map/siberia_base.mbtiles` (z6..z16) mounted FIRST via zero-copy FileChannel
 * Tier 4: Online OSM (`tile.openstreetmap.org` + `.de` mirror) bounded to 2 concurrent fetches, 512 KB cap, 429/503 backoff
 * Tier 5: Instant zero-allocation GPU crop from nearest in-RAM ancestor tile (down to z6 / up to 12 zoom steps)
 *
 * Night tiles are pre-tinted in-place on `Dispatchers.IO` via [NightTileTinter] 64K RGB_565 LUT,
 * removing per-tile `ColorMatrixColorFilter` fragment shader overhead on PowerVR GE8320.
 */
class TileRepository(
    context: Context,
    userAgent: String = APP_USER_AGENT,
    initialNight: Boolean = true
) : Closeable {
    private val appContext = context.applicationContext
    private val tileWorkerDispatcher = Dispatchers.IO.limitedParallelism(MAX_TILE_WORKERS)
    private val diskWriteDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val networkFetchDispatcher by lazy {
        Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_HTTP_FETCHES)
    }
    private val scope = CoroutineScope(SupervisorJob() + tileWorkerDispatcher)

    private val storageLock = Any()
    private val poolLock = Any()
    private val paletteGate = TilePaletteGate(initialNight = initialNight)
    private val storageGeneration = AtomicInteger(0)
    private val networkSemaphore = Semaphore(MAX_CONCURRENT_HTTP_FETCHES)
    private val storageReady = CompletableDeferred<Unit>()
    private val externalStorageReady = CompletableDeferred<Unit>()
    private val suppressPoolingDepth = AtomicInteger(0)
    private val tileCountRequested = AtomicBoolean(false)
    private val revisionFlushScheduled = AtomicBoolean(false)

    private val mbtilesStorage = MbtilesStorage(appContext)
    private val diskCache = TileDiskCache(appContext)

    private val decodeOptionsLocal = ThreadLocal.withInitial { BitmapFactory.Options() }
    private val cropBoundsLocal = ThreadLocal.withInitial { IntArray(4) }

    // Cap RAM bitmap cache to 8..10 MB on low_ram=true head units (~64..80 RGB_565 tiles)
    private val memoryCacheBytes: Int = run {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true
        val maxMem = Runtime.getRuntime().maxMemory().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (isLowRam) {
            (maxMem / 12).coerceIn(8 * 1024 * 1024, 10 * 1024 * 1024)
        } else {
            (maxMem / 7).coerceIn(8 * 1024 * 1024, 18 * 1024 * 1024)
        }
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
        override fun sizeOf(key: Long, value: Bitmap): Int = value.allocationByteCount

        override fun entryRemoved(evicted: Boolean, key: Long, oldValue: Bitmap?, newValue: Bitmap?) {
            if (suppressPoolingDepth.get() == 0 && evicted && oldValue != null && oldValue !== newValue && isPoolEligible(oldValue)) {
                val evictedAt = SystemClock.elapsedRealtime()
                synchronized(poolLock) {
                    if (reusePool.size >= REUSE_POOL_CAPACITY) {
                        reusePool.removeFirst()
                    }
                    reusePool.addLast(PooledBitmap(oldValue, evictedAt))
                }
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
    private val missCooldownUntilMono = ConcurrentHashMap<Long, Long>()
    private val offlineMissKeys = ConcurrentHashMap.newKeySet<Long>()
    private val tileRevision = AtomicLong(0L)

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
        scope.launch {
            initStorage(forceReprobeExternal = false)
        }
    }

    /**
     * Switches cached tile rendering palette between Day (raw OSM) and Night (pre-tinted slate-navy).
     * Idempotent no-op when unchanged; flushes RAM cache on transition so tiles re-decode cleanly.
     */
    fun setNightMode(isNight: Boolean) {
        paletteGate.flipIfChanged(isNight) {
            withPoolingSuppressed {
                bitmapCache.evictAll()
                clearReusePool()
            }
            inFlight.clear()
            ancestorWarmInFlight.clear()
            bumpRevisionImmediate()
        }
    }

    /**
     * Re-scans external SD storage & disk cache (e.g. immediately after storage permission is granted).
     */
    fun rescanStorage() {
        scope.launch {
            initStorage(forceReprobeExternal = true)
        }
    }

    /**
     * Lazily queries embedded MBTiles tile count only when Customizer's System & Maps tab opens,
     * avoiding a full SQLite scan during cold boot.
     */
    fun ensureEmbeddedTileCountLoaded() {
        if (!tileCountRequested.compareAndSet(false, true)) return
        scope.launch {
            storageReady.await()
            val count = mbtilesStorage.getEmbeddedTileCount()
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
                // Phase 1: Mount embedded Siberia MBTiles FIRST so offline tiles paint immediately on cold boot
                mbtilesStorage.mountEmbedded(forceReprobeExternal)
                _status.update {
                    it.copy(embeddedReady = mbtilesStorage.isEmbeddedAvailable)
                }
                bumpRevisionImmediate()
            } finally {
                storageReady.complete(Unit)
            }

            // Phase 2: Start network monitor & probe external MBTiles / SD disk cache AFTER embedded map is live
            try {
                httpClient.start()
                mbtilesStorage.probeExternal(forceReprobeExternal)
                diskCache.init()

                // Clear boot-time/pre-rescan miss cooldowns & advance epoch before publishing ready
                missCooldownUntilMono.clear()
                offlineMissKeys.clear()
                storageGeneration.incrementAndGet()

                _status.update {
                    it.copy(
                        hasExternalMbtiles = mbtilesStorage.isExternalAvailable,
                        embeddedReady = mbtilesStorage.isEmbeddedAvailable
                    )
                }
                bumpRevisionImmediate()
            } finally {
                externalStorageReady.complete(Unit)
            }
        }
        // Defer cold-boot disk-cache prune by 15s so initial map tile decodes don't contend on /sdcard FUSE IO
        scope.launch(diskWriteDispatcher) {
            delay(INITIAL_DISK_PRUNE_DELAY_MS)
            diskCache.pruneIfNeeded()
        }
    }

    private fun onNetworkReconnected() {
        if (missCooldownUntilMono.isNotEmpty()) {
            missCooldownUntilMono.clear()
            bumpRevisionImmediate()
        }
    }

    /**
     * Zero-allocation synchronous RAM lookup for the Compose Canvas draw pass.
     * Validates tile coordinate bounds, never blocks UI thread, and schedules async 5-tier load on miss.
     */
    fun getTileOrSchedule(z: Int, x: Int, y: Int): Bitmap? {
        if (!isValidTileCoord(z, x, y)) return null
        val packed = packTileKey(z, x, y)
        val hit = bitmapCache.get(packed)
        if (hit != null && !hit.isRecycled) return hit

        val nowMono = SystemClock.elapsedRealtime()
        val cooldown = missCooldownUntilMono[packed]
        if (cooldown != null && nowMono < cooldown) {
            return null
        }

        val genToken = paletteGate.generation()
        if (acquireInFlightSlot(inFlight, packed, genToken)) {
            scope.launch {
                try {
                    loadTileAsync(packed, z, x, y, genToken)
                } finally {
                    inFlight.remove(packed, genToken)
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
        if (!isValidTileCoord(z, x, y)) return null
        var step = 1
        var firstWarmPacked = INVALID_PACKED_KEY
        while (step <= maxSteps && z - step >= TileAncestorMath.MIN_ANCESTOR_ZOOM) {
            val az = z - step
            val ax = x shr step
            val ay = y shr step
            val ancestorPacked = packTileKey(az, ax, ay)
            val bmp = bitmapCache.get(ancestorPacked)
            if (bmp != null && !bmp.isRecycled) {
                val ltrb = cropBoundsLocal.get()!!
                TileAncestorMath.populateCropBounds(x, y, step, bmp.width, bmp.height, ltrb)
                outSrcRect.set(ltrb[0], ltrb[1], ltrb[2], ltrb[3])
                return bmp
            }
            if (firstWarmPacked == INVALID_PACKED_KEY && ancestorPacked !in offlineMissKeys) {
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
        if (bitmapCache.get(startPacked) != null) return
        val genToken = paletteGate.generation()
        if (acquireInFlightSlot(ancestorWarmInFlight, startPacked, genToken)) {
            scope.launch {
                try {
                    storageReady.await()
                    var cz = unpackZ(startPacked)
                    var cx = unpackX(startPacked)
                    var cy = unpackY(startPacked)
                    while (cz >= TileAncestorMath.MIN_ANCESTOR_ZOOM) {
                        if (!paletteGate.isCurrent(genToken)) break
                        val packed = packTileKey(cz, cx, cy)
                        if (bitmapCache.get(packed) != null) break
                        if (packed !in offlineMissKeys) {
                            val externalReadyAtStart = externalStorageReady.isCompleted
                            val storageGenAtStart = storageGeneration.get()
                            when (loadOfflineOnly(packed, cz, cx, cy)) {
                                DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> break
                                DecodeOutcome.INVALID_OR_EMPTY -> {
                                    if (shouldRecordOfflineMiss(externalReadyAtStart, storageGenAtStart, storageGeneration.get())) {
                                        recordOfflineMiss(packed)
                                    }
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
        when (val res = decodeAndStore(packed, extBytes, TileSourceTier.EXTERNAL_MBTILES)) {
            DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return res
            DecodeOutcome.INVALID_OR_EMPTY -> Unit
        }

        val diskBytes = diskCache.read(z, x, y)
        when (val res = decodeAndStore(packed, diskBytes, TileSourceTier.DISK_CACHE)) {
            DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return res
            DecodeOutcome.INVALID_OR_EMPTY -> Unit
        }

        if (tryEmbedded) {
            val embBytes = mbtilesStorage.getEmbeddedTile(z, x, y)
            return decodeAndStore(packed, embBytes, TileSourceTier.EMBEDDED_SIBERIA)
        }

        return DecodeOutcome.INVALID_OR_EMPTY
    }

    private suspend fun loadTileAsync(packed: Long, z: Int, x: Int, y: Int, genToken: Int) {
        storageReady.await()
        if (!paletteGate.isCurrent(genToken)) return

        if (packed !in offlineMissKeys) {
            if (!externalStorageReady.isCompleted) {
                val embBytes = mbtilesStorage.getEmbeddedTile(z, x, y)
                when (decodeAndStore(packed, embBytes, TileSourceTier.EMBEDDED_SIBERIA)) {
                    DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return
                    DecodeOutcome.INVALID_OR_EMPTY -> Unit
                }
                externalStorageReady.await()
                if (!paletteGate.isCurrent(genToken)) return
                val storageGenAtStart = storageGeneration.get()
                when (loadOfflineOnly(packed, z, x, y, tryEmbedded = false)) {
                    DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return
                    DecodeOutcome.INVALID_OR_EMPTY -> {
                        if (shouldRecordOfflineMiss(true, storageGenAtStart, storageGeneration.get())) {
                            recordOfflineMiss(packed)
                        }
                    }
                }
            } else {
                val storageGenAtStart = storageGeneration.get()
                when (loadOfflineOnly(packed, z, x, y)) {
                    DecodeOutcome.STORED, DecodeOutcome.STALE_GENERATION, DecodeOutcome.TRANSIENT_ERROR -> return
                    DecodeOutcome.INVALID_OR_EMPTY -> {
                        if (shouldRecordOfflineMiss(true, storageGenAtStart, storageGeneration.get())) {
                            recordOfflineMiss(packed)
                        }
                    }
                }
            }
        }

        if (!paletteGate.isCurrent(genToken)) return
        val nowMono = SystemClock.elapsedRealtime()
        if (httpClient.isNetworkConnected() && !httpClient.isBackedOff(nowMono)) {
            val netBytes = networkSemaphore.withPermit {
                if (!paletteGate.isCurrent(genToken) || httpClient.isBackedOff()) {
                    null
                } else {
                    withContext(networkFetchDispatcher) {
                        if (!paletteGate.isCurrent(genToken) || httpClient.isBackedOff()) null else httpClient.fetchTile(z, x, y)
                    }
                }
            }
            if (netBytes != null) {
                when (decodeAndStore(packed, netBytes, TileSourceTier.ONLINE_OSM)) {
                    DecodeOutcome.STORED -> {
                        _status.update {
                            it.copy(downloadedSessionTiles = it.downloadedSessionTiles + 1)
                        }
                        persistOnlineTileToDisk(packed, z, x, y, netBytes, triggerRedrawIfUncached = false)
                        return
                    }
                    DecodeOutcome.STALE_GENERATION -> {
                        // Persist downloaded OSM bytes to disk cache even if palette flipped mid-decode,
                        // and clear offlineMissKeys once written so the new palette loads from disk cleanly.
                        persistOnlineTileToDisk(packed, z, x, y, netBytes, triggerRedrawIfUncached = true)
                        return
                    }
                    DecodeOutcome.TRANSIENT_ERROR -> return
                    DecodeOutcome.INVALID_OR_EMPTY -> Unit
                }
            }
            if (paletteGate.isCurrent(genToken)) {
                recordMissCooldown(packed, SystemClock.elapsedRealtime() + NETWORK_MISS_COOLDOWN_MS)
            }
        } else if (paletteGate.isCurrent(genToken)) {
            recordMissCooldown(packed, nowMono + OFFLINE_MISS_COOLDOWN_MS)
        }
    }

    private fun persistOnlineTileToDisk(
        packed: Long,
        z: Int,
        x: Int,
        y: Int,
        netBytes: ByteArray,
        triggerRedrawIfUncached: Boolean
    ) {
        scope.launch(diskWriteDispatcher) {
            externalStorageReady.await()
            if (diskCache.writeAtomic(z, x, y, netBytes)) {
                offlineMissKeys.remove(packed)
                missCooldownUntilMono.remove(packed)
                if (triggerRedrawIfUncached && bitmapCache.get(packed) == null) {
                    bumpRevisionCoalesced()
                }
            }
        }
    }

    private fun decodeAndStore(packed: Long, bytes: ByteArray?, tier: TileSourceTier): DecodeOutcome {
        val packedDims = TileValidation.parseValidTileDimensions(bytes)
        if (packedDims < 0L || bytes == null) return DecodeOutcome.INVALID_OR_EMPTY
        val outW = TileValidation.unpackWidth(packedDims)
        val outH = TileValidation.unpackHeight(packedDims)

        val paletteToken = paletteGate.snapshotPacked()
        val genAtStart = TilePaletteGate.unpackGeneration(paletteToken)
        val applyNight = TilePaletteGate.unpackIsNight(paletteToken)

        val decodeOpts = decodeOptionsLocal.get()!!.apply {
            inJustDecodeBounds = false
            inPreferredConfig = Bitmap.Config.RGB_565
            inMutable = true
            inSampleSize = 1
            inBitmap = if (outW == STANDARD_TILE_PX && outH == STANDARD_TILE_PX) {
                acquireReusableBitmap()
            } else {
                null
            }
        }

        var transientOom = false
        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: IllegalArgumentException) {
            decodeOpts.inBitmap = null
            try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            } catch (_: OutOfMemoryError) {
                transientOom = true
                bitmapCache.trimToSize(memoryCacheBytes / 2)
                clearReusePool()
                null
            } catch (_: Throwable) {
                null
            }
        } catch (_: OutOfMemoryError) {
            transientOom = true
            bitmapCache.trimToSize(memoryCacheBytes / 2)
            clearReusePool()
            null
        } catch (_: Throwable) {
            null
        } finally {
            decodeOpts.inBitmap = null
        } ?: return if (transientOom) DecodeOutcome.TRANSIENT_ERROR else DecodeOutcome.INVALID_OR_EMPTY

        if (!paletteGate.isCurrent(genAtStart)) {
            if (!bmp.isRecycled) bmp.recycle()
            return DecodeOutcome.STALE_GENERATION
        }

        if (applyNight) {
            NightTileTinter.tintInPlace(bmp)
        }

        // Atomically verify paletteGeneration and insert under paletteLock so Day↔Night flips
        // can never suffer a TOCTOU race that caches a wrong-palette bitmap after evictAll().
        val stored = paletteGate.commitIfCurrent(genAtStart) {
            bitmapCache.put(packed, bmp)
        }
        if (!stored) {
            if (!bmp.isRecycled) bmp.recycle()
            return DecodeOutcome.STALE_GENERATION
        }
        missCooldownUntilMono.remove(packed)
        offlineMissKeys.remove(packed)
        if (_status.value.lastTier != tier) {
            _status.update { if (it.lastTier == tier) it else it.copy(lastTier = tier) }
        }
        bumpRevisionCoalesced()
        return DecodeOutcome.STORED
    }

    private fun recordMissCooldown(packed: Long, untilMonoMs: Long) {
        if (missCooldownUntilMono.size >= MAX_COOLDOWN_ENTRIES) {
            val now = SystemClock.elapsedRealtime()
            val it = missCooldownUntilMono.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value <= now) it.remove()
            }
            if (missCooldownUntilMono.size >= MAX_COOLDOWN_ENTRIES) {
                missCooldownUntilMono.clear()
            }
        }
        missCooldownUntilMono[packed] = untilMonoMs
    }

    private fun recordOfflineMiss(packed: Long) {
        if (offlineMissKeys.size >= MAX_OFFLINE_MISS_ENTRIES) {
            offlineMissKeys.clear()
        }
        offlineMissKeys.add(packed)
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

    private fun clearReusePool() {
        synchronized(poolLock) {
            reusePool.clear()
        }
    }

    private fun bumpRevisionImmediate() {
        _revisionFlow.value = tileRevision.incrementAndGet()
    }

    private fun bumpRevisionCoalesced() {
        if (revisionFlushScheduled.compareAndSet(false, true)) {
            scope.launch {
                delay(REVISION_COALESCE_MS)
                revisionFlushScheduled.set(false)
                _revisionFlow.value = tileRevision.incrementAndGet()
            }
        }
    }

    private inline fun withPoolingSuppressed(block: () -> Unit) {
        suppressPoolingDepth.incrementAndGet()
        try {
            block()
        } finally {
            suppressPoolingDepth.decrementAndGet()
        }
    }

    fun onTrimMemory(keepFraction: Float = 0.33f) {
        val target = (memoryCacheBytes * keepFraction.coerceIn(0f, 1f)).toInt()
        withPoolingSuppressed {
            bitmapCache.trimToSize(target)
            clearReusePool()
        }
        NightTileTinter.clearScratchPools()
    }

    override fun close() {
        httpClient.close()
        scope.cancel()
        synchronized(storageLock) {
            withPoolingSuppressed {
                mbtilesStorage.close()
                bitmapCache.evictAll()
                clearReusePool()
            }
        }
        NightTileTinter.clearScratchPools()
    }

    companion object {
        const val APP_USER_AGENT = "DriveDeckOS/3.0"
        private const val MAX_TILE_WORKERS = 3
        private const val STANDARD_TILE_PX = 256
        private const val REUSE_POOL_CAPACITY = 14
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

        internal fun isValidTileCoord(z: Int, x: Int, y: Int): Boolean {
            if (z !in 0..22) return false
            val limit = 1 shl z
            return x in 0 until limit && y in 0 until limit
        }

        internal fun isPoolEntryReady(poolSize: Int, evictedMonoMs: Long, nowMonoMs: Long): Boolean =
            poolSize >= MIN_POOL_BEFORE_REUSE && (nowMonoMs - evictedMonoMs) >= POOL_REUSE_QUARANTINE_MS

        internal fun shouldRecordOfflineMiss(
            externalReadyAtStart: Boolean,
            storageGenAtStart: Int,
            currentStorageGen: Int
        ): Boolean = externalReadyAtStart && storageGenAtStart == currentStorageGen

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

/**
 * Encapsulates the atomic Day↔Night palette generation protocol under [paletteLock]:
 * - [snapshotPacked] atomically captures `(generation, isNight)` without heap allocation so heavy
 *   PNG decode and `NightTileTinter.tintInPlace()` run lock-free outside [paletteLock].
 * - [flipIfChanged] atomically flips `nightModeEnabled`, increments `paletteGeneration`, and runs
 *   eviction/revision updates under [paletteLock].
 * - [commitIfCurrent] atomically verifies `generation == genAtStart` and writes into `bitmapCache`
 *   under [paletteLock], closing the Day↔Night TOCTOU cache-pollution window.
 */
internal class TilePaletteGate(initialNight: Boolean = true) {
    private val paletteLock = Any()
    @Volatile
    private var nightModeEnabled: Boolean = initialNight
    private val paletteGeneration = AtomicInteger(0)

    fun generation(): Int = paletteGeneration.get()

    fun isCurrent(genAtStart: Int): Boolean = paletteGeneration.get() == genAtStart

    fun snapshotPacked(): Long = synchronized(paletteLock) {
        (paletteGeneration.get().toLong() shl 1) or if (nightModeEnabled) 1L else 0L
    }

    fun flipIfChanged(isNight: Boolean, onFlipUnderLock: () -> Unit): Boolean {
        if (nightModeEnabled == isNight) return false
        return synchronized(paletteLock) {
            if (nightModeEnabled == isNight) return false
            paletteGeneration.incrementAndGet()
            try {
                onFlipUnderLock()
            } finally {
                nightModeEnabled = isNight
            }
            true
        }
    }

    fun commitIfCurrent(genAtStart: Int, onCommitUnderLock: () -> Unit): Boolean = synchronized(paletteLock) {
        if (paletteGeneration.get() != genAtStart) return false
        onCommitUnderLock()
        true
    }

    companion object {
        fun unpackGeneration(token: Long): Int = (token ushr 1).toInt()
        fun unpackIsNight(token: Long): Boolean = (token and 1L) != 0L
    }
}
