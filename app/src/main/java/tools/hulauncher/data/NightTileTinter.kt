package tools.hulauncher.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.runtime.Immutable
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import java.nio.ShortBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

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
 * Pre-computes separable RGB_565 per-channel lookup tables (32 + 64 + 32 ints = 512 B,
 * 8 cache lines, 100% L1D-resident) implementing the exact automotive night-map palette
 * transform (invert bright OSM -> deep cool slate-navy) on `Dispatchers.IO` during tile decode.
 *
 * Eliminates per-tile `ColorMatrixColorFilter` fragment shader passes on PowerVR GE8320
 * during 60 FPS 2.5D/3D map pans and rotations.
 */
internal object NightTileTinter {
    // Exact composition of NativeMapView's invert + cool slate-navy tint matrices:
    //   R' = 0.82 * (-0.84 * R + 224) + 6  = -0.6888 * R + 189.68
    //   G' = 0.90 * (-0.82 * G + 228) + 12 = -0.7380 * G + 217.20
    //   B' = 1.08 * (-0.74 * B + 236) + 24 = -0.7992 * B + 278.88
    private const val R_SCALE = -0.6888f
    private const val R_BIAS = 189.68f
    private const val G_SCALE = -0.7380f
    private const val G_BIAS = 217.20f
    private const val B_SCALE = -0.7992f
    private const val B_BIAS = 278.88f

    private const val SCRATCH_POOL_MAX = 3
    private const val MAX_POOLED_PIXELS = 256 * 256
    private const val MAX_TINT_PIXELS = 1024L * 1024L

    internal enum class TintResult {
        TINTED,
        OOM,
        FAILED
    }

    // Separable RGB_565 LUTs (512 B total): bit-exact with tintRgb565Pixel for all 65,536 values.
    private val r5Lut: IntArray by lazy {
        IntArray(32) { r5 ->
            val r8 = (r5 shl 3) or (r5 ushr 2)
            val nr = (R_SCALE * r8 + R_BIAS).roundToInt().coerceIn(0, 255)
            (nr and 0xF8) shl 8
        }
    }
    private val g6Lut: IntArray by lazy {
        IntArray(64) { g6 ->
            val g8 = (g6 shl 2) or (g6 ushr 4)
            val ng = (G_SCALE * g8 + G_BIAS).roundToInt().coerceIn(0, 255)
            (ng and 0xFC) shl 3
        }
    }
    private val b5Lut: IntArray by lazy {
        IntArray(32) { b5 ->
            val b8 = (b5 shl 3) or (b5 ushr 2)
            val nb = (B_SCALE * b8 + B_BIAS).roundToInt().coerceIn(0, 255)
            nb ushr 3
        }
    }

    private val rLut: ByteArray by lazy {
        ByteArray(256) { v -> (R_SCALE * v + R_BIAS).roundToInt().coerceIn(0, 255).toByte() }
    }
    private val gLut: ByteArray by lazy {
        ByteArray(256) { v -> (G_SCALE * v + G_BIAS).roundToInt().coerceIn(0, 255).toByte() }
    }
    private val bLut: ByteArray by lazy {
        ByteArray(256) { v -> (B_SCALE * v + B_BIAS).roundToInt().coerceIn(0, 255).toByte() }
    }

    private val shortPoolLock = Any()
    private val shortPool = ArrayDeque<ShortArray>(SCRATCH_POOL_MAX)
    private val intPoolLock = Any()
    private val intPool = ArrayDeque<IntArray>(SCRATCH_POOL_MAX)

    internal fun tintRgb565Pixel(pixel: Int): Short {
        val p = pixel and 0xFFFF
        val r5 = (p ushr 11) and 0x1F
        val g6 = (p ushr 5) and 0x3F
        val b5 = p and 0x1F
        val r8 = (r5 shl 3) or (r5 ushr 2)
        val g8 = (g6 shl 2) or (g6 ushr 4)
        val b8 = (b5 shl 3) or (b5 ushr 2)

        val nr = (R_SCALE * r8 + R_BIAS).roundToInt().coerceIn(0, 255)
        val ng = (G_SCALE * g8 + G_BIAS).roundToInt().coerceIn(0, 255)
        val nb = (B_SCALE * b8 + B_BIAS).roundToInt().coerceIn(0, 255)
        return (((nr and 0xF8) shl 8) or ((ng and 0xFC) shl 3) or (nb ushr 3)).toShort()
    }

    internal fun tintArgb8888Pixel(argb: Int): Int {
        val a = argb and 0xFF000000.toInt()
        val nr = rLut[(argb ushr 16) and 0xFF].toInt() and 0xFF
        val ng = gLut[(argb ushr 8) and 0xFF].toInt() and 0xFF
        val nb = bLut[argb and 0xFF].toInt() and 0xFF
        return a or (nr shl 16) or (ng shl 8) or nb
    }

    internal fun acquireShortScratch(pixelCount: Int): ShortArray {
        if (pixelCount <= 0) return ShortArray(0)
        if (pixelCount > MAX_POOLED_PIXELS) return ShortArray(pixelCount)
        val pooled = synchronized(shortPoolLock) {
            if (shortPool.isEmpty()) null else shortPool.removeLast()
        }
        return if (pooled != null && pooled.size >= pixelCount) pooled else ShortArray(pixelCount)
    }

    internal fun releaseShortScratch(buf: ShortArray) {
        if (buf.size > MAX_POOLED_PIXELS) return
        synchronized(shortPoolLock) {
            if (shortPool.size < SCRATCH_POOL_MAX) {
                shortPool.addLast(buf)
            }
        }
    }

    internal fun acquireIntScratch(pixelCount: Int): IntArray {
        if (pixelCount <= 0) return IntArray(0)
        if (pixelCount > MAX_POOLED_PIXELS) return IntArray(pixelCount)
        val pooled = synchronized(intPoolLock) {
            if (intPool.isEmpty()) null else intPool.removeLast()
        }
        return if (pooled != null && pooled.size >= pixelCount) pooled else IntArray(pixelCount)
    }

    internal fun releaseIntScratch(buf: IntArray) {
        if (buf.size > MAX_POOLED_PIXELS) return
        synchronized(intPoolLock) {
            if (intPool.size < SCRATCH_POOL_MAX) {
                intPool.addLast(buf)
            }
        }
    }

    internal fun clearScratchPools() {
        synchronized(shortPoolLock) { shortPool.clear() }
        synchronized(intPoolLock) { intPool.clear() }
    }

    internal fun scratchPoolSizes(): Pair<Int, Int> {
        val s = synchronized(shortPoolLock) { shortPool.size }
        val i = synchronized(intPoolLock) { intPool.size }
        return s to i
    }

    internal fun tintRgb565BufferWithStride(pixels: ShortArray, width: Int, height: Int, rowShorts: Int) {
        if (width <= 0 || height <= 0 || rowShorts < width) return
        val neededLong = height.toLong() * rowShorts.toLong()
        if (neededLong !in 1L..pixels.size.toLong()) return
        val rl = r5Lut
        val gl = g6Lut
        val bl = b5Lut
        if (rowShorts == width) {
            val count = neededLong.toInt()
            for (i in 0 until count) {
                val p = pixels[i].toInt()
                pixels[i] = (rl[(p ushr 11) and 0x1F] or gl[(p ushr 5) and 0x3F] or bl[p and 0x1F]).toShort()
            }
            return
        }
        var rowStart = 0
        for (y in 0 until height) {
            val rowEnd = rowStart + width
            for (i in rowStart until rowEnd) {
                val p = pixels[i].toInt()
                pixels[i] = (rl[(p ushr 11) and 0x1F] or gl[(p ushr 5) and 0x3F] or bl[p and 0x1F]).toShort()
            }
            rowStart += rowShorts
        }
    }

    internal enum class TintBufferPlan {
        SKIP,
        RGB565_PACKED,
        RGB565_STRIDED,
        ARGB8888_FALLBACK
    }

    internal fun selectTintPlan(
        isRecycled: Boolean,
        isMutable: Boolean,
        width: Int,
        height: Int,
        isRgb565: Boolean,
        isArgb8888: Boolean,
        rowBytes: Int,
        byteCount: Int
    ): TintBufferPlan {
        if (isRecycled || !isMutable || width <= 0 || height <= 0) return TintBufferPlan.SKIP
        val pixelCountLong = width.toLong() * height.toLong()
        if (pixelCountLong !in 1L..MAX_TINT_PIXELS) return TintBufferPlan.SKIP
        return when {
            isRgb565 -> {
                val minRowBytesLong = width.toLong() * 2L
                val expectedPackedBytesLong = pixelCountLong * 2L
                when {
                    rowBytes.toLong() == minRowBytesLong && byteCount.toLong() == expectedPackedBytesLong ->
                        TintBufferPlan.RGB565_PACKED
                    rowBytes.toLong() >= minRowBytesLong &&
                        (rowBytes and 1) == 0 &&
                        byteCount.toLong() == rowBytes.toLong() * height.toLong() &&
                        (byteCount / 2).toLong() <= MAX_TINT_PIXELS ->
                        TintBufferPlan.RGB565_STRIDED
                    else -> TintBufferPlan.ARGB8888_FALLBACK
                }
            }
            isArgb8888 -> TintBufferPlan.ARGB8888_FALLBACK
            else -> TintBufferPlan.SKIP
        }
    }

    internal fun tintArgb8888Buffer(pixels: IntArray, count: Int) {
        if (count <= 0 || count > pixels.size) return
        val rl = rLut
        val gl = gLut
        val bl = bLut
        for (i in 0 until count) {
            val argb = pixels[i]
            val a = argb and 0xFF000000.toInt()
            val nr = rl[(argb ushr 16) and 0xFF].toInt() and 0xFF
            val ng = gl[(argb ushr 8) and 0xFF].toInt() and 0xFF
            val nb = bl[argb and 0xFF].toInt() and 0xFF
            pixels[i] = a or (nr shl 16) or (ng shl 8) or nb
        }
    }

    internal fun executeTintPlan(
        plan: TintBufferPlan,
        runPacked: () -> Unit,
        runStrided: () -> Unit,
        runArgb: () -> Unit
    ): TintResult = try {
        when (plan) {
            TintBufferPlan.SKIP -> TintResult.FAILED
            TintBufferPlan.RGB565_PACKED -> { runPacked(); TintResult.TINTED }
            TintBufferPlan.RGB565_STRIDED -> { runStrided(); TintResult.TINTED }
            TintBufferPlan.ARGB8888_FALLBACK -> { runArgb(); TintResult.TINTED }
        }
    } catch (_: OutOfMemoryError) {
        clearScratchPools()
        TintResult.OOM
    } catch (_: Exception) {
        TintResult.FAILED
    }

    private fun tintViaArgb8888Fallback(bitmap: Bitmap, w: Int, h: Int, pixelCount: Int) {
        val pixels = acquireIntScratch(pixelCount)
        try {
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            tintArgb8888Buffer(pixels, pixelCount)
            bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        } finally {
            releaseIntScratch(pixels)
        }
    }

    private fun tintRgb565ViaBuffer(bitmap: Bitmap, w: Int, h: Int, shortCount: Int, rowShorts: Int) {
        val pixels = acquireShortScratch(shortCount)
        try {
            val buf = ShortBuffer.wrap(pixels, 0, shortCount)
            bitmap.copyPixelsToBuffer(buf)
            tintRgb565BufferWithStride(pixels, w, h, rowShorts)
            buf.rewind()
            bitmap.copyPixelsFromBuffer(buf)
        } finally {
            releaseShortScratch(pixels)
        }
    }

    fun tintInPlace(bitmap: Bitmap): TintResult {
        if (bitmap.isRecycled || !bitmap.isMutable) return TintResult.FAILED
        return try {
            val w = bitmap.width
            val h = bitmap.height
            val cfg = bitmap.config
            val plan = selectTintPlan(
                isRecycled = false,
                isMutable = true,
                width = w,
                height = h,
                isRgb565 = cfg == Bitmap.Config.RGB_565,
                isArgb8888 = cfg == Bitmap.Config.ARGB_8888,
                rowBytes = bitmap.rowBytes,
                byteCount = bitmap.byteCount
            )
            executeTintPlan(
                plan = plan,
                runPacked = { tintRgb565ViaBuffer(bitmap, w, h, w * h, w) },
                runStrided = { tintRgb565ViaBuffer(bitmap, w, h, bitmap.byteCount / 2, bitmap.rowBytes / 2) },
                runArgb = { tintViaArgb8888Fallback(bitmap, w, h, w * h) }
            )
        } catch (_: OutOfMemoryError) {
            clearScratchPools()
            TintResult.OOM
        } catch (_: Exception) {
            TintResult.FAILED
        }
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
    private var nightModeEnabled: Boolean = initialNight
    private val paletteGeneration = AtomicInteger(0)
    @Volatile
    private var closed = false

    fun generation(): Int = paletteGeneration.get()

    fun isCurrent(genAtStart: Int): Boolean = !closed && paletteGeneration.get() == genAtStart

    fun snapshotPacked(): Long = synchronized(paletteLock) {
        (paletteGeneration.get().toLong() shl 1) or if (nightModeEnabled) 1L else 0L
    }

    fun flipIfChanged(isNight: Boolean, onFlipUnderLock: () -> Unit): Boolean {
        synchronized(paletteLock) {
            if (closed || nightModeEnabled == isNight) return false
            nightModeEnabled = isNight
            paletteGeneration.incrementAndGet()
            onFlipUnderLock()
            return true
        }
    }

    fun commitIfCurrent(genAtStart: Int, onCommitUnderLock: () -> Unit): Boolean {
        synchronized(paletteLock) {
            if (closed || paletteGeneration.get() != genAtStart) return false
            onCommitUnderLock()
            return true
        }
    }

    fun invalidateGeneration(onInvalidateUnderLock: () -> Unit) {
        synchronized(paletteLock) {
            if (closed) return
            paletteGeneration.incrementAndGet()
            onInvalidateUnderLock()
        }
    }

    fun closeAndRun(onCloseUnderLock: () -> Unit) {
        synchronized(paletteLock) {
            if (closed) return
            closed = true
            paletteGeneration.incrementAndGet()
            onCloseUnderLock()
        }
    }

    companion object {
        fun unpackGeneration(token: Long): Int = (token ushr 1).toInt()
        fun unpackIsNight(token: Long): Boolean = (token and 1L) != 0L
    }
}

/**
 * Zero-boxing primitive `Long`-keyed thread-safe LRU bitmap cache for 60 fps canvas draw passes.
 * Uses open-addressing primitive arrays + intrusive doubly-linked LRU indices (zero `Long` boxing on
 * hits/misses/ancestors), exact `allocationByteCount` byte accounting, and eviction callbacks.
 */
internal class PrimitiveLongBitmapLruCache(
    private val maxSizeBytes: Int,
    private val onEvicted: (key: Long, oldValue: Bitmap, newValue: Bitmap?) -> Unit = { _, _, _ -> }
) {
    private var capacity = INITIAL_SLOTS
    private var tableMask = INITIAL_TABLE_SIZE - 1
    private var keys = LongArray(capacity)
    private var values = arrayOfNulls<Bitmap>(capacity)
    private var sizes = IntArray(capacity)
    private var prev = IntArray(capacity) { NONE }
    private var next = IntArray(capacity) { NONE }
    private var active = BooleanArray(capacity)
    private var hashTable = IntArray(INITIAL_TABLE_SIZE) { NONE }
    private var freeList = IntArray(capacity) { it }
    private var freeTop = capacity
    private var head = NONE // MRU
    private var tail = NONE // LRU
    private var count = 0
    private var currentBytes = 0L

    @Synchronized
    fun get(key: Long): Bitmap? {
        val idx = findSlotLocked(key)
        if (idx == NONE) return null
        moveToHeadLocked(idx)
        return values[idx]
    }

    @Synchronized
    fun put(key: Long, value: Bitmap): Bitmap? {
        val entryBytes = value.allocationByteCount.coerceAtLeast(1)
        val existingIdx = findSlotLocked(key)
        if (existingIdx != NONE) {
            val oldVal = values[existingIdx]!!
            val oldSize = sizes[existingIdx]
            values[existingIdx] = value
            sizes[existingIdx] = entryBytes
            currentBytes += (entryBytes.toLong() - oldSize.toLong())
            moveToHeadLocked(existingIdx)
            if (oldVal !== value) onEvicted(key, oldVal, value)
            trimToSizeLocked(maxSizeBytes.toLong().coerceAtLeast(0L))
            return oldVal
        }
        if (freeTop == 0) growSlotsLocked()
        if ((count + 1) * 10 >= hashTable.size * 7) rehashLocked(hashTable.size shl 1)
        val slot = freeList[--freeTop]
        keys[slot] = key
        values[slot] = value
        sizes[slot] = entryBytes
        active[slot] = true
        count++
        currentBytes += entryBytes.toLong()
        insertHashLocked(key, slot)
        linkHeadLocked(slot)
        trimToSizeLocked(maxSizeBytes.toLong().coerceAtLeast(0L))
        return null
    }

    @Synchronized
    fun trimToSize(maxBytes: Int) {
        trimToSizeLocked(maxBytes.toLong().coerceAtLeast(0L))
    }

    @Synchronized
    fun evictAll() {
        trimToSizeLocked(-1L)
    }

    @Synchronized
    fun size(): Int = currentBytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    private fun trimToSizeLocked(limitBytes: Long) {
        while (tail != NONE && (currentBytes > limitBytes || limitBytes < 0L)) {
            val victim = tail
            val victimKey = keys[victim]
            val victimBmp = values[victim]
            val victimSize = sizes[victim]
            unlinkLocked(victim)
            removeHashLocked(victimKey)
            values[victim] = null
            sizes[victim] = 0
            active[victim] = false
            freeList[freeTop++] = victim
            count--
            currentBytes = (currentBytes - victimSize.toLong()).coerceAtLeast(0L)
            if (victimBmp != null) onEvicted(victimKey, victimBmp, null)
        }
    }

    private fun hash(key: Long): Int {
        var h = key xor (key ushr 33)
        h *= -49064778989728563L
        h = h xor (h ushr 33)
        return h.toInt() and tableMask
    }

    private fun findSlotLocked(key: Long): Int {
        var pos = hash(key)
        while (true) {
            val slot = hashTable[pos]
            if (slot == NONE) return NONE
            if (keys[slot] == key) return slot
            pos = (pos + 1) and tableMask
        }
    }

    private fun insertHashLocked(key: Long, slot: Int) {
        var pos = hash(key)
        while (hashTable[pos] != NONE) {
            pos = (pos + 1) and tableMask
        }
        hashTable[pos] = slot
    }

    private fun removeHashLocked(key: Long) {
        var pos = hash(key)
        while (true) {
            val slot = hashTable[pos]
            if (slot == NONE) return
            if (keys[slot] == key) break
            pos = (pos + 1) and tableMask
        }
        // Backward-shift deletion preserves linear-probing invariants with zero tombstones
        var hole = pos
        var cur = (hole + 1) and tableMask
        while (true) {
            val curSlot = hashTable[cur]
            if (curSlot == NONE) {
                hashTable[hole] = NONE
                return
            }
            val natural = hash(keys[curSlot])
            val distCur = (cur - natural) and tableMask
            val distHole = (hole - natural) and tableMask
            if (distHole < distCur) {
                hashTable[hole] = curSlot
                hole = cur
            }
            cur = (cur + 1) and tableMask
        }
    }

    private fun linkHeadLocked(slot: Int) {
        prev[slot] = NONE
        next[slot] = head
        if (head != NONE) prev[head] = slot else tail = slot
        head = slot
    }

    private fun unlinkLocked(slot: Int) {
        val p = prev[slot]
        val n = next[slot]
        if (p != NONE) next[p] = n else head = n
        if (n != NONE) prev[n] = p else tail = p
        prev[slot] = NONE
        next[slot] = NONE
    }

    private fun moveToHeadLocked(slot: Int) {
        if (slot == head) return
        unlinkLocked(slot)
        linkHeadLocked(slot)
    }

    private fun growSlotsLocked() {
        val oldCap = capacity
        val newCap = oldCap shl 1
        keys = keys.copyOf(newCap)
        values = values.copyOf(newCap)
        sizes = sizes.copyOf(newCap)
        prev = prev.copyOf(newCap).also { it.fill(NONE, oldCap, newCap) }
        next = next.copyOf(newCap).also { it.fill(NONE, oldCap, newCap) }
        active = active.copyOf(newCap)
        freeList = freeList.copyOf(newCap)
        for (i in oldCap until newCap) freeList[freeTop++] = i
        capacity = newCap
    }

    private fun rehashLocked(newTableSize: Int) {
        hashTable = IntArray(newTableSize) { NONE }
        tableMask = newTableSize - 1
        for (slot in 0 until capacity) {
            if (active[slot]) insertHashLocked(keys[slot], slot)
        }
    }

    companion object {
        private const val NONE = -1
        private const val INITIAL_SLOTS = 128
        private const val INITIAL_TABLE_SIZE = 256
    }
}

/** Bounded thread-safe scratch pools for `BitmapFactory.Options` and 4-int ancestor crop rects. */
internal class TileScratchPools(private val capacity: Int = 3) {
    private val lock = Any()
    private val decodeOptions = ArrayDeque<BitmapFactory.Options>(capacity)
    private val cropBounds = ArrayDeque<IntArray>(capacity)

    fun acquireOptions(): BitmapFactory.Options =
        synchronized(lock) { decodeOptions.removeLastOrNull() } ?: BitmapFactory.Options()

    fun releaseOptions(opts: BitmapFactory.Options, isClosed: Boolean) {
        opts.inBitmap = null
        synchronized(lock) { if (!isClosed && decodeOptions.size < capacity) decodeOptions.addLast(opts) }
    }

    fun acquireCropBounds(): IntArray =
        synchronized(lock) { cropBounds.removeLastOrNull() } ?: IntArray(4)

    fun releaseCropBounds(buf: IntArray, isClosed: Boolean) {
        if (buf.size < 4) return
        synchronized(lock) { if (!isClosed && cropBounds.size < capacity) cropBounds.addLast(buf) }
    }

    fun sizes(): Pair<Int, Int> = synchronized(lock) { decodeOptions.size to cropBounds.size }

    fun clear() = synchronized(lock) { decodeOptions.clear(); cropBounds.clear() }
}

/**
 * FIFO reuse pool for evicted 256x256 RGB_565 mutable bitmaps: enforces depth, time quarantine,
 * AND >= 2 committed Compose frames so HWUI RenderThread never races with a freshly evicted tile.
 */
internal class TileBitmapReusePool(
    private val capacity: Int = 10,
    private val minPoolBeforeReuse: Int = 4,
    private val quarantineMs: Long = 250L,
    private val minFrameFenceDelta: Long = 2L
) {
    private class PooledBitmap(val bitmap: Bitmap, val evictedMonoMs: Long, val evictedFrameFence: Long)

    private val lock = Any()
    private val queue = ArrayDeque<PooledBitmap>(capacity)
    private val suppressDepth = AtomicInteger(0)
    private val hasNonWebpDemand = AtomicBoolean(false)
    private val committedFrameFence = AtomicLong(0L)

    fun onFrameDrawn() { committedFrameFence.incrementAndGet() }

    fun isEligible(bmp: Bitmap): Boolean =
        !bmp.isRecycled && bmp.isMutable && bmp.config == Bitmap.Config.RGB_565 &&
            bmp.width == STANDARD_TILE_PX && bmp.height == STANDARD_TILE_PX

    fun isEntryReady(poolSize: Int, evictedMonoMs: Long, nowMonoMs: Long): Boolean =
        poolSize >= minPoolBeforeReuse && (nowMonoMs - evictedMonoMs) >= quarantineMs

    fun recordPayloadDemand(bytes: ByteArray, width: Int, height: Int, sdkInt: Int): Boolean {
        val eligible = shouldUseInBitmapForPayload(bytes, width, height, sdkInt)
        if (eligible && sdkInt < Build.VERSION_CODES.R) hasNonWebpDemand.set(true)
        return eligible
    }

    fun offerIfAllowed(bmp: Bitmap, evictedMonoMs: Long, sdkInt: Int, isClosed: Boolean): Boolean {
        if (!shouldOffer(sdkInt, hasNonWebpDemand.get())) return false
        val fence = committedFrameFence.get()
        synchronized(lock) {
            if (isClosed || suppressDepth.get() != 0) return false
            if (queue.size >= capacity) queue.removeFirst()
            queue.addLast(PooledBitmap(bmp, evictedMonoMs, fence))
            return true
        }
    }

    fun acquire(nowMonoMs: Long): Bitmap? {
        val curFrame = committedFrameFence.get()
        synchronized(lock) {
            while (queue.isNotEmpty()) {
                val oldest = queue.first()
                if ((curFrame - oldest.evictedFrameFence) < minFrameFenceDelta ||
                    !isEntryReady(queue.size, oldest.evictedMonoMs, nowMonoMs)
                ) return null
                queue.removeFirst()
                if (isEligible(oldest.bitmap)) return oldest.bitmap
            }
            return null
        }
    }

    inline fun withSuppressed(block: () -> Unit) {
        suppressDepth.incrementAndGet()
        try { block() } finally { suppressDepth.decrementAndGet() }
    }

    fun clear() = synchronized(lock) { queue.clear() }
    fun size(): Int = synchronized(lock) { queue.size }

    companion object {
        private const val STANDARD_TILE_PX = 256

        fun shouldUseInBitmapForPayload(bytes: ByteArray, width: Int, height: Int, sdkInt: Int): Boolean {
            if (width != STANDARD_TILE_PX || height != STANDARD_TILE_PX) return false
            val isRiffWebp = bytes.size >= 4 &&
                bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
            return !(isRiffWebp && sdkInt <= Build.VERSION_CODES.Q)
        }

        fun shouldOffer(sdkInt: Int, hasNonWebpDemand: Boolean): Boolean =
            sdkInt >= Build.VERSION_CODES.R || hasNonWebpDemand
    }
}
