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

    private val rgb565Lut: ShortArray by lazy {
        ShortArray(65_536) { idx -> tintRgb565Pixel(idx) }
    }

    private val shortBufLocal = ThreadLocal<ShortArray>()
    private val intBufLocal = ThreadLocal<IntArray>()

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
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val nr = (R_SCALE * r + R_BIAS).roundToInt().coerceIn(0, 255)
        val ng = (G_SCALE * g + G_BIAS).roundToInt().coerceIn(0, 255)
        val nb = (B_SCALE * b + B_BIAS).roundToInt().coerceIn(0, 255)
        return a or (nr shl 16) or (ng shl 8) or nb
    }

    fun tintInPlace(bitmap: Bitmap) {
        if (bitmap.isRecycled || !bitmap.isMutable) return
        val pixelCount = bitmap.width * bitmap.height
        if (pixelCount <= 0) return

        when (bitmap.config) {
            Bitmap.Config.RGB_565 -> {
                val lut = rgb565Lut
                var pixels = shortBufLocal.get()
                if (pixels == null || pixels.size < pixelCount) {
                    pixels = ShortArray(pixelCount)
                    shortBufLocal.set(pixels)
                }
                val buf = ShortBuffer.wrap(pixels, 0, pixelCount)
                bitmap.copyPixelsToBuffer(buf)
                for (i in 0 until pixelCount) {
                    pixels[i] = lut[pixels[i].toInt() and 0xFFFF]
                }
                buf.rewind()
                bitmap.copyPixelsFromBuffer(buf)
            }
            Bitmap.Config.ARGB_8888 -> {
                var pixels = intBufLocal.get()
                if (pixels == null || pixels.size < pixelCount) {
                    pixels = IntArray(pixelCount)
                    intBufLocal.set(pixels)
                }
                val w = bitmap.width
                val h = bitmap.height
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                for (i in 0 until pixelCount) {
                    pixels[i] = tintArgb8888Pixel(pixels[i])
                }
                bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
            }
            else -> Unit
        }
    }
}
