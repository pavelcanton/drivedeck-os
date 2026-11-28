package tools.hulauncher.domain

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Immutable XYZ Slippy Map tile coordinate (OSM convention: y=0 at north).
 */
data class TileKey(
    val z: Int,
    val x: Int,
    val y: Int
)

/**
 * Unwraps heading angles in [0, 360) into a continuous angle so map rotations
 * always animate along the shortest path across the 0°/360° boundary.
 */
class AngleUnwrapper(initialDegrees: Double = 0.0) {
    private var initialized = false
    var continuousDegrees: Double = if (initialDegrees.isFinite()) initialDegrees else 0.0
        private set

    fun reset(degrees: Double = 0.0) {
        if (!degrees.isFinite()) return
        continuousDegrees = normalizeAngle360(degrees)
        initialized = true
    }

    fun update(rawDegrees: Double): Double {
        if (!rawDegrees.isFinite()) return continuousDegrees
        val target = normalizeAngle360(rawDegrees)
        if (!initialized) {
            continuousDegrees = target
            initialized = true
            return continuousDegrees
        }
        val currentMod = normalizeAngle360(continuousDegrees)
        val delta = shortestSignedDelta(currentMod, target)
        continuousDegrees += delta
        return continuousDegrees
    }

    companion object {
        fun normalizeAngle360(deg: Double): Double {
            if (!deg.isFinite()) return 0.0
            var m = deg % 360.0
            if (m < 0.0) m += 360.0
            if (m >= 360.0 || m == 0.0) m = 0.0
            return m
        }

        /**
         * Returns shortest signed angular delta from [fromDeg] to [toDeg] in (-180, 180].
         */
        fun shortestSignedDelta(fromDeg: Double, toDeg: Double): Double {
            if (!fromDeg.isFinite() || !toDeg.isFinite()) return 0.0
            var delta = (toDeg - fromDeg) % 360.0
            if (delta <= -180.0) delta += 360.0
            if (delta > 180.0) delta -= 360.0
            return delta
        }
    }
}

/**
 * Circular Exponential Moving Average (EMA) filter for GPS bearing with a
 * low-speed deadband to eliminate jitter while stopped at traffic lights.
 */
class BearingEmaFilter(
    private val alpha: Double = 0.20,
    private val minSpeedKmh: Double = 3.0
) {
    private var hasValue = false
    var currentBearingDeg: Double = 0.0
        private set

    fun reset(bearingDeg: Double = 0.0) {
        if (!bearingDeg.isFinite()) return
        currentBearingDeg = AngleUnwrapper.normalizeAngle360(bearingDeg)
        hasValue = true
    }

    fun update(rawBearingDeg: Double, speedKmh: Double, hasBearing: Boolean = true): Double {
        if (!hasBearing || !rawBearingDeg.isFinite() || !speedKmh.isFinite()) {
            return currentBearingDeg
        }
        if (speedKmh < minSpeedKmh) {
            return currentBearingDeg
        }
        val normalized = AngleUnwrapper.normalizeAngle360(rawBearingDeg)
        if (!hasValue) {
            currentBearingDeg = normalized
            hasValue = true
            return currentBearingDeg
        }
        val delta = AngleUnwrapper.shortestSignedDelta(currentBearingDeg, normalized)
        currentBearingDeg = AngleUnwrapper.normalizeAngle360(currentBearingDeg + alpha * delta)
        return currentBearingDeg
    }
}

/**
 * Pure Web Mercator (EPSG:3857) Slippy Map & geodesic utilities.
 */
object TileCoordMath {
    private const val MIN_LAT = -85.05112878
    private const val MAX_LAT = 85.05112878
    private const val EARTH_RADIUS_M = 6_371_000.0
    private val COMPASS_LABELS_RU = arrayOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")

    fun clampLat(lat: Double): Double = lat.coerceIn(MIN_LAT, MAX_LAT)

    fun wrapLon(lon: Double): Double {
        var v = (lon + 180.0) % 360.0
        if (v < 0.0) v += 360.0
        return v - 180.0
    }

    /**
     * Zero-allocation WGS84 lat/lon -> fractional Slippy Map tile coordinates written into [outXy] (`[0]=x, [1]=y`).
     */
    fun latLonToTileInto(lat: Double, lon: Double, zoom: Double, outXy: DoubleArray) {
        val clampedLat = clampLat(lat)
        val wrappedLon = wrapLon(lon)
        val n = 2.0.pow(zoom)
        val x = (wrappedLon + 180.0) / 360.0 * n
        val latRad = Math.toRadians(clampedLat)
        val y = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        outXy[0] = x
        outXy[1] = y
    }

    /**
     * Converts WGS84 lat/lon to fractional Slippy Map tile coordinates at zoom [zoom].
     */
    fun latLonToTileDouble(lat: Double, lon: Double, zoom: Double): Pair<Double, Double> {
        val out = DoubleArray(2)
        latLonToTileInto(lat, lon, zoom, out)
        return out[0] to out[1]
    }

    fun latLonToTile(lat: Double, lon: Double, zoom: Int): TileKey {
        val (tx, ty) = latLonToTileDouble(lat, lon, zoom.toDouble())
        val maxIdx = (1 shl zoom) - 1
        val x = floor(tx).toInt().coerceIn(0, maxIdx)
        val y = floor(ty).toInt().coerceIn(0, maxIdx)
        return TileKey(zoom, x, y)
    }

    /**
     * Converts OSM Slippy Y (0 at north) to MBTiles TMS Y (0 at south) and vice versa.
     */
    fun osmYToTmsY(zoom: Int, osmY: Int): Int {
        val maxIdx = (1 shl zoom) - 1
        return maxIdx - osmY
    }

    fun wrapTileX(zoom: Int, x: Int): Int {
        val count = 1 shl zoom
        val m = x % count
        return if (m < 0) m + count else m
    }

    /**
     * Computes great-circle distance in meters using the Haversine formula.
     */
    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0).pow(2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2.0).pow(2.0)
        val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_M * c
    }

    /**
     * Cardinal compass label in Russian for heading degrees.
     */
    fun headingToRussianCompass(deg: Double): String {
        val norm = AngleUnwrapper.normalizeAngle360(deg)
        val idx = ((norm + 22.5) / 45.0).toInt() % 8
        return COMPASS_LABELS_RU[idx]
    }
}

data class VisibleTileBounds(
    val minTx: Int,
    val maxTx: Int,
    val minTy: Int,
    val maxTy: Int
)

/**
 * Zero-allocation frustum culling for 2D/2.5D/3D tilted & rotated Slippy Map viewports.
 * Projects the 4 screen corners back through the inverse Canvas matrix and tests each candidate
 * tile against the resulting convex trapezoid using the Separating Axis Theorem (SAT).
 */
object MapFrustumCuller {
    const val DEFAULT_MAX_HALF_SPAN = 5

    /**
     * Zero-allocation variant writing `[minTx, maxTx, minTy, maxTy]` into [outBounds].
     */
    fun computeVisibleBoundsInto(
        invQuadPx: FloatArray,
        anchorX: Float,
        anchorY: Float,
        centerTileX: Double,
        centerTileY: Double,
        tilePx: Float,
        zoom: Int,
        outBounds: IntArray,
        maxHalfSpanTiles: Int = DEFAULT_MAX_HALF_SPAN
    ) {
        val baseX = floor(centerTileX).toInt()
        val baseY = floor(centerTileY).toInt()
        val maxIdx = (1 shl zoom) - 1

        val span = maxHalfSpanTiles.coerceAtLeast(0)
        if (invQuadPx.size < 8 || tilePx <= 1f || !allFinite(invQuadPx)) {
            val fallbackSpan = 2.coerceAtMost(span)
            val minFallbackY = (baseY - fallbackSpan).coerceIn(0, maxIdx)
            val maxFallbackY = (baseY + fallbackSpan).coerceIn(minFallbackY, maxIdx)
            outBounds[0] = baseX - fallbackSpan
            outBounds[1] = baseX + fallbackSpan
            outBounds[2] = minFallbackY
            outBounds[3] = maxFallbackY
            return
        }

        var minPxX = invQuadPx[0]
        var maxPxX = invQuadPx[0]
        var minPxY = invQuadPx[1]
        var maxPxY = invQuadPx[1]
        for (i in 1..3) {
            val x = invQuadPx[i * 2]
            val y = invQuadPx[i * 2 + 1]
            if (x < minPxX) minPxX = x
            if (x > maxPxX) maxPxX = x
            if (y < minPxY) minPxY = y
            if (y > maxPxY) maxPxY = y
        }

        val rawMinTx = floor(centerTileX + (minPxX - anchorX) / tilePx.toDouble()).toInt()
        val rawMaxTx = floor(centerTileX + (maxPxX - anchorX) / tilePx.toDouble()).toInt()
        val rawMinTy = floor(centerTileY + (minPxY - anchorY) / tilePx.toDouble()).toInt()
        val rawMaxTy = floor(centerTileY + (maxPxY - anchorY) / tilePx.toDouble()).toInt()

        val minAllowedY = (baseY - span).coerceIn(0, maxIdx)
        val maxAllowedY = (baseY + span).coerceIn(minAllowedY, maxIdx)
        outBounds[0] = rawMinTx.coerceIn(baseX - span, baseX + span)
        outBounds[1] = rawMaxTx.coerceIn(baseX - span, baseX + span)
        outBounds[2] = rawMinTy.coerceIn(minAllowedY, maxAllowedY)
        outBounds[3] = rawMaxTy.coerceIn(minAllowedY, maxAllowedY)
    }

    fun computeVisibleBounds(
        invQuadPx: FloatArray,
        anchorX: Float,
        anchorY: Float,
        centerTileX: Double,
        centerTileY: Double,
        tilePx: Float,
        zoom: Int,
        maxHalfSpanTiles: Int = DEFAULT_MAX_HALF_SPAN
    ): VisibleTileBounds {
        val out = IntArray(4)
        computeVisibleBoundsInto(
            invQuadPx = invQuadPx,
            anchorX = anchorX,
            anchorY = anchorY,
            centerTileX = centerTileX,
            centerTileY = centerTileY,
            tilePx = tilePx,
            zoom = zoom,
            outBounds = out,
            maxHalfSpanTiles = maxHalfSpanTiles
        )
        return VisibleTileBounds(out[0], out[1], out[2], out[3])
    }

    /**
     * Exact, winding-independent, zero-allocation SAT intersection test between an axis-aligned
     * tile rectangle and the 4-corner inverse-projected viewport quad [quad] (x0,y0..x3,y3).
     */
    fun tileIntersectsQuad(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        quad: FloatArray
    ): Boolean {
        if (quad.size < 8 || !allFinite(quad)) return true

        // 1. Axis-aligned X/Y quick rejection
        var qMinX = quad[0]
        var qMaxX = quad[0]
        var qMinY = quad[1]
        var qMaxY = quad[1]
        for (i in 1..3) {
            val qx = quad[i * 2]
            val qy = quad[i * 2 + 1]
            if (qx < qMinX) qMinX = qx
            if (qx > qMaxX) qMaxX = qx
            if (qy < qMinY) qMinY = qy
            if (qy > qMaxY) qMaxY = qy
        }
        if (right < qMinX || left > qMaxX || bottom < qMinY || top > qMaxY) return false

        // 2. Project onto each of the 4 edge normals of the convex quad
        for (i in 0..3) {
            val next = (i + 1) and 3
            val ex = quad[next * 2] - quad[i * 2]
            val ey = quad[next * 2 + 1] - quad[i * 2 + 1]
            val nx = -ey
            val ny = ex
            if (nx == 0f && ny == 0f) continue

            var qMin = Float.POSITIVE_INFINITY
            var qMax = Float.NEGATIVE_INFINITY
            for (j in 0..3) {
                val p = quad[j * 2] * nx + quad[j * 2 + 1] * ny
                if (p < qMin) qMin = p
                if (p > qMax) qMax = p
            }

            val r0 = left * nx + top * ny
            val r1 = right * nx + top * ny
            val r2 = right * nx + bottom * ny
            val r3 = left * nx + bottom * ny
            val rMin = minOf(minOf(r0, r1), minOf(r2, r3))
            val rMax = maxOf(maxOf(r0, r1), maxOf(r2, r3))

            if (rMax < qMin || qMax < rMin) return false
        }
        return true
    }

    /**
     * Pure JVM equivalent of inverting the Android Camera(rotateX(tiltDeg), z=cameraLocationZ) +
     * preRotate(-bearingDeg) transform for the 4 screen corners (0,0), (w,0), (w,h), (0,h).
     */
    fun projectScreenCornersToMapPlane(
        widthPx: Float,
        heightPx: Float,
        anchorX: Float,
        anchorY: Float,
        tiltDeg: Float,
        bearingDeg: Float,
        cameraLocationZ: Float = -18f
    ): FloatArray {
        val focal = kotlin.math.abs(cameraLocationZ) * 72.0
        val tiltRad = Math.toRadians(tiltDeg.toDouble())
        val cosT = cos(tiltRad)
        val sinT = sin(tiltRad)
        val bearRad = Math.toRadians(bearingDeg.toDouble())
        val cosB = cos(bearRad)
        val sinB = sin(bearRad)

        val sx = floatArrayOf(0f, widthPx, widthPx, 0f)
        val sy = floatArrayOf(0f, 0f, heightPx, heightPx)
        val out = FloatArray(8)

        for (i in 0..3) {
            val dx = (sx[i] - anchorX).toDouble()
            val dy = (sy[i] - anchorY).toDouble()

            // Invert Android Camera perspective projection around anchor:
            // dy = (yPlane * cosT * focal) / (focal - yPlane * sinT)
            // => yPlane = (dy * focal) / (focal * cosT + dy * sinT)
            val denom = focal * cosT + dy * sinT
            val yPlane = if (denom > 1.0) (dy * focal) / denom else dy
            val zPrime = -yPlane * sinT
            val scale = if (focal > 1.0) focal / (focal + zPrime).coerceAtLeast(1.0) else 1.0
            val xPlane = dx / scale

            // Invert preRotate(-bearingDeg) => rotate by +bearingDeg
            val mx = anchorX + (xPlane * cosB - yPlane * sinB)
            val my = anchorY + (xPlane * sinB + yPlane * cosB)
            out[i * 2] = mx.toFloat()
            out[i * 2 + 1] = my.toFloat()
        }
        return out
    }

    private fun allFinite(arr: FloatArray): Boolean {
        for (i in 0..7) {
            if (!arr[i].isFinite()) return false
        }
        return true
    }
}

data class AncestorCropSpec(
    val ancestorKey: TileKey,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

/**
 * Pure zoom-ancestor math supporting fallback walks down to z = 6 (up to 12 steps from z18).
 */
object TileAncestorMath {
    const val MIN_ANCESTOR_ZOOM = 6
    const val MAX_ANCESTOR_STEPS = 12

    fun ancestorKeyForStep(key: TileKey, step: Int): TileKey? {
        if (step <= 0 || key.z - step < MIN_ANCESTOR_ZOOM) return null
        return TileKey(
            z = key.z - step,
            x = key.x shr step,
            y = key.y shr step
        )
    }

    /**
     * Zero-allocation crop rectangle calculation shared between [computeCropSpec] and [tools.hulauncher.data.TileRepository].
     * Populates [outLtrb] with `[left, top, right, bottom]` in pixels of the ancestor tile.
     */
    fun populateCropBounds(
        x: Int,
        y: Int,
        step: Int,
        tileW: Int,
        tileH: Int,
        outLtrb: IntArray
    ) {
        val ax = x shr step
        val ay = y shr step
        val scale = 1 shl step
        val subX = x - (ax shl step)
        val subY = y - (ay shl step)
        val left = ((subX * tileW) / scale).coerceIn(0, (tileW - 1).coerceAtLeast(0))
        val top = ((subY * tileH) / scale).coerceIn(0, (tileH - 1).coerceAtLeast(0))
        val right = (((subX + 1) * tileW) / scale).coerceAtLeast(left + 1).coerceAtMost(tileW)
        val bottom = (((subY + 1) * tileH) / scale).coerceAtLeast(top + 1).coerceAtMost(tileH)
        outLtrb[0] = left
        outLtrb[1] = top
        outLtrb[2] = right
        outLtrb[3] = bottom
    }

    fun computeCropSpec(key: TileKey, step: Int, tileW: Int = 256, tileH: Int = 256): AncestorCropSpec? {
        val ancestor = ancestorKeyForStep(key, step) ?: return null
        val ltrb = IntArray(4)
        populateCropBounds(key.x, key.y, step, tileW, tileH, ltrb)
        return AncestorCropSpec(ancestor, ltrb[0], ltrb[1], ltrb[2], ltrb[3])
    }
}
