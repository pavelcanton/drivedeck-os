package tools.hulauncher.data

import android.graphics.Bitmap
import java.nio.ShortBuffer
import kotlin.math.roundToInt

/**
 * Pre-computes a 65,536-entry RGB_565 lookup table (128 KiB) implementing the exact
 * automotive night-map palette transform (invert bright OSM -> deep cool slate-navy)
 * on `Dispatchers.IO` during tile decode.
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

    private val rgb565Lut: ShortArray by lazy {
        ShortArray(65_536) { idx -> tintRgb565Pixel(idx) }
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

    fun tintInPlace(bitmap: Bitmap) {
        if (bitmap.isRecycled || !bitmap.isMutable) return
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return
        val pixelCountLong = w.toLong() * h.toLong()
        if (pixelCountLong !in 1L..MAX_TINT_PIXELS) return
        val pixelCount = pixelCountLong.toInt()

        when (bitmap.config) {
            Bitmap.Config.RGB_565 -> {
                val lut = rgb565Lut
                val pixels = acquireShortScratch(pixelCount)
                try {
                    val buf = ShortBuffer.wrap(pixels, 0, pixelCount)
                    bitmap.copyPixelsToBuffer(buf)
                    for (i in 0 until pixelCount) {
                        pixels[i] = lut[pixels[i].toInt() and 0xFFFF]
                    }
                    buf.rewind()
                    bitmap.copyPixelsFromBuffer(buf)
                } finally {
                    releaseShortScratch(pixels)
                }
            }
            Bitmap.Config.ARGB_8888 -> {
                val rl = rLut
                val gl = gLut
                val bl = bLut
                val pixels = acquireIntScratch(pixelCount)
                try {
                    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                    for (i in 0 until pixelCount) {
                        val argb = pixels[i]
                        val a = argb and 0xFF000000.toInt()
                        val nr = rl[(argb ushr 16) and 0xFF].toInt() and 0xFF
                        val ng = gl[(argb ushr 8) and 0xFF].toInt() and 0xFF
                        val nb = bl[argb and 0xFF].toInt() and 0xFF
                        pixels[i] = a or (nr shl 16) or (ng shl 8) or nb
                    }
                    bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
                } finally {
                    releaseIntScratch(pixels)
                }
            }
            else -> Unit
        }
    }
}
