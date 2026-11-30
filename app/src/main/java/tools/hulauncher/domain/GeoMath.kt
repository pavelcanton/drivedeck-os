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
class AngleUnwrapper private constructor(
    initialDegrees: Double,
    private var initialized: Boolean
) {
    constructor() : this(0.0, false)

    constructor(initialDegrees: Double) : this(
        if (initialDegrees.isFinite()) initialDegrees else 0.0,
        initialDegrees.isFinite()
    )

    var continuousDegrees: Double = initialDegrees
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
            val rawDiff = toDeg - fromDeg
            val diff = if (rawDiff.isFinite()) rawDiff else (toDeg % 360.0) - (fromDeg % 360.0)
            var delta = diff % 360.0
            if (delta <= -180.0) delta += 360.0
            if (delta > 180.0) delta -= 360.0
            if (delta == 0.0) delta = 0.0
            return delta
        }
    }
}

/**
 * Circular Exponential Moving Average (EMA) filter for GPS bearing with a
 * low-speed deadband to eliminate jitter while stopped at traffic lights.
 */
class BearingEmaFilter(
    alpha: Double = 0.20,
    minSpeedKmh: Double = 3.0
) {
    private val alpha: Double = if (alpha.isFinite()) alpha.coerceIn(0.0, 1.0) else 0.20
    private val minSpeedKmh: Double = if (minSpeedKmh.isFinite()) minSpeedKmh.coerceAtLeast(0.0) else 3.0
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

    fun clampLat(lat: Double): Double = if (lat.isNaN()) 0.0 else lat.coerceIn(MIN_LAT, MAX_LAT)

    fun wrapLon(lon: Double): Double {
        if (!lon.isFinite()) return 0.0
        var v = (lon + 180.0) % 360.0
        if (v < 0.0) v += 360.0
        if (v >= 360.0) v = 0.0
        return v - 180.0
    }

    /**
     * Zero-allocation WGS84 lat/lon -> fractional Slippy Map tile coordinates written into [outXy] (`[0]=x, [1]=y`).
     */
    fun latLonToTileInto(lat: Double, lon: Double, zoom: Double, outXy: DoubleArray) {
        if (outXy.size < 2) return
        val safeZoom = if (zoom.isFinite()) zoom.coerceIn(0.0, 30.0) else 0.0
        val clampedLat = clampLat(lat)
        val wrappedLon = wrapLon(lon)
        val n = 2.0.pow(safeZoom)
        val x = ((wrappedLon + 180.0) / 360.0 * n).coerceIn(0.0, n)
        val latRad = Math.toRadians(clampedLat)
        val y = ((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n).coerceIn(0.0, n)
        outXy[0] = x
        outXy[1] = y
    }

    /**
     * Converts WGS84 lat/lon to fractional Slippy Map tile coordinates at zoom [zoom].
     */
    internal fun latLonToTileDouble(lat: Double, lon: Double, zoom: Double): Pair<Double, Double> {
        val out = DoubleArray(2)
        latLonToTileInto(lat, lon, zoom, out)
        return out[0] to out[1]
    }

    internal fun latLonToTile(lat: Double, lon: Double, zoom: Int): TileKey {
        val safeZoom = zoom.coerceIn(0, 30)
        val (tx, ty) = latLonToTileDouble(lat, lon, safeZoom.toDouble())
        val maxIdx = (1 shl safeZoom) - 1
        val x = floor(tx).toInt().coerceIn(0, maxIdx)
        val y = floor(ty).toInt().coerceIn(0, maxIdx)
        return TileKey(safeZoom, x, y)
    }

    /**
     * Converts OSM Slippy Y (0 at north) to MBTiles TMS Y (0 at south) and vice versa.
     */
    fun osmYToTmsY(zoom: Int, osmY: Int): Int {
        val safeZoom = zoom.coerceIn(0, 30)
        val maxIdx = (1 shl safeZoom) - 1
        val safeY = osmY.coerceIn(0, maxIdx)
        return maxIdx - safeY
    }

    fun wrapTileX(zoom: Int, x: Int): Int {
        val safeZoom = zoom.coerceIn(0, 30)
        val count = 1 shl safeZoom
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
        val clampedA = if (a.isFinite()) a.coerceIn(0.0, 1.0) else a
        val c = 2.0 * atan2(sqrt(clampedA), sqrt((1.0 - clampedA).coerceAtLeast(0.0)))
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
        if (outBounds.size < 4) return
        val safeZoom = zoom.coerceIn(0, 30)
        val maxIdx = ((1L shl safeZoom) - 1L).toInt()
        val span = maxHalfSpanTiles.coerceAtLeast(0).toLong()
        val centerFinite = centerTileX.isFinite() && centerTileY.isFinite()
        val baseX = if (centerFinite) floor(centerTileX).toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()) else 0L
        val baseY = if (centerFinite) floor(centerTileY).toLong().coerceIn(0L, maxIdx.toLong()) else 0L

        if (invQuadPx.size < 8 || !centerFinite || !tilePx.isFinite() || tilePx <= 1f ||
            !anchorX.isFinite() || !anchorY.isFinite() || !allFinite(invQuadPx)
        ) {
            val fallbackSpan = minOf(2L, span)
            val minX = (baseX - fallbackSpan).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
            val maxX = (baseX + fallbackSpan).coerceIn(minX.toLong(), Int.MAX_VALUE.toLong()).toInt()
            val minY = (baseY - fallbackSpan).coerceIn(0L, maxIdx.toLong()).toInt()
            val maxY = (baseY + fallbackSpan).coerceIn(minY.toLong(), maxIdx.toLong()).toInt()
            outBounds[0] = minX
            outBounds[1] = maxX
            outBounds[2] = minY
            outBounds[3] = maxY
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

        val tilePxD = tilePx.toDouble()
        val minAllowedX = (baseX - span).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
        val maxAllowedX = (baseX + span).coerceIn(minAllowedX, Int.MAX_VALUE.toLong())
        val minAllowedY = (baseY - span).coerceIn(0L, maxIdx.toLong())
        val maxAllowedY = (baseY + span).coerceIn(minAllowedY, maxIdx.toLong())

        val rawMinTx = floor(centerTileX + (minPxX.toDouble() - anchorX.toDouble()) / tilePxD)
        val rawMaxTx = floor(centerTileX + (maxPxX.toDouble() - anchorX.toDouble()) / tilePxD)
        val rawMinTy = floor(centerTileY + (minPxY.toDouble() - anchorY.toDouble()) / tilePxD)
        val rawMaxTy = floor(centerTileY + (maxPxY.toDouble() - anchorY.toDouble()) / tilePxD)

        outBounds[0] = clampDoubleToInt(rawMinTx, minAllowedX, maxAllowedX)
        outBounds[1] = clampDoubleToInt(rawMaxTx, minAllowedX, maxAllowedX)
        outBounds[2] = clampDoubleToInt(rawMinTy, minAllowedY, maxAllowedY)
        outBounds[3] = clampDoubleToInt(rawMaxTy, minAllowedY, maxAllowedY)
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
        if (quad.size < 8 || !allFinite(quad) ||
            !left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()
        ) return true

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
        val minL = minOf(left, right); val maxR = maxOf(left, right)
        val minT = minOf(top, bottom); val maxB = maxOf(top, bottom)
        if (maxR < qMinX || minL > qMaxX || maxB < qMinY || minT > qMaxY) return false

        // 2. Project onto each of the 4 edge normals (origin-shifted Double for overflow immunity)
        val l = minL.toDouble(); val t = minT.toDouble(); val r = maxR.toDouble(); val b = maxB.toDouble()
        for (i in 0..3) {
            val next = (i + 1) and 3
            val ox = quad[i * 2].toDouble()
            val oy = quad[i * 2 + 1].toDouble()
            val ex = quad[next * 2].toDouble() - ox
            val ey = quad[next * 2 + 1].toDouble() - oy
            val nx = -ey
            val ny = ex
            if (nx == 0.0 && ny == 0.0) continue

            var qMin = Double.POSITIVE_INFINITY
            var qMax = Double.NEGATIVE_INFINITY
            for (j in 0..3) {
                val p = (quad[j * 2].toDouble() - ox) * nx + (quad[j * 2 + 1].toDouble() - oy) * ny
                if (!p.isFinite()) return true
                if (p < qMin) qMin = p
                if (p > qMax) qMax = p
            }

            val r0 = (l - ox) * nx + (t - oy) * ny
            val r1 = (r - ox) * nx + (t - oy) * ny
            val r2 = (r - ox) * nx + (b - oy) * ny
            val r3 = (l - ox) * nx + (b - oy) * ny
            if (!r0.isFinite() || !r1.isFinite() || !r2.isFinite() || !r3.isFinite()) return true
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

        val hasPerspective = focal.isFinite() && focal > 1.0
        for (i in 0..3) {
            val dx = (sx[i] - anchorX).toDouble()
            val dy = (sy[i] - anchorY).toDouble()

            // Invert Android Camera perspective projection around anchor:
            // dy = (yPlane * cosT * focal) / (focal - yPlane * sinT)
            // => yPlane = (dy * focal) / (focal * cosT + dy * sinT)
            val denom = focal * cosT + dy * sinT
            val yPlane = if (hasPerspective) (dy * focal) / denom.coerceAtLeast(1.0) else dy
            val zPrime = -yPlane * sinT
            val scale = if (hasPerspective) focal / (focal + zPrime).coerceAtLeast(1.0) else 1.0
            val xPlane = dx / scale

            // Invert preRotate(-bearingDeg) => rotate by +bearingDeg
            val mx = anchorX + (xPlane * cosB - yPlane * sinB)
            val my = anchorY + (xPlane * sinB + yPlane * cosB)
            out[i * 2] = mx.toFloat()
            out[i * 2 + 1] = my.toFloat()
        }
        return out
    }

    private fun clampDoubleToInt(v: Double, lo: Long, hi: Long): Int = when {
        v.isNaN() || v <= lo.toDouble() -> lo.toInt()
        v >= hi.toDouble() -> hi.toInt()
        else -> v.toLong().coerceIn(lo, hi).toInt()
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
        if (step !in 1..30 || key.z !in MIN_ANCESTOR_ZOOM..30 ||
            key.z - MIN_ANCESTOR_ZOOM < step || key.x < 0 || key.y < 0
        ) return null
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
        if (outLtrb.size < 4) return
        val safeStep = step.coerceIn(0, 30)
        val safeW = tileW.coerceAtLeast(0)
        val safeH = tileH.coerceAtLeast(0)
        val scale = 1L shl safeStep
        val mask = scale - 1L
        val subX = x.toLong() and mask
        val subY = y.toLong() and mask
        val left = ((subX * safeW) / scale).toInt().coerceIn(0, (safeW - 1).coerceAtLeast(0))
        val top = ((subY * safeH) / scale).toInt().coerceIn(0, (safeH - 1).coerceAtLeast(0))
        val right = (((subX + 1L) * safeW) / scale).toInt().coerceAtLeast(left + 1).coerceAtMost(safeW)
        val bottom = (((subY + 1L) * safeH) / scale).toInt().coerceAtLeast(top + 1).coerceAtMost(safeH)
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

data class RouteSnapResult(
    val segmentIndex: Int,
    val snappedLat: Double,
    val snappedLon: Double,
    val distanceToRouteMeters: Double,
    val remainingMeters: Double,
    val isOffRoute: Boolean
)

/**
 * Pure-JVM route geometry utilities: Google Polyline5 decoding, cumulative geodesic distance tables,
 * local equirectangular point-to-polyline snapping, and offline great-circle fallback generation.
 */
object RouteGeometryMath {
    const val MAX_POLYLINE_POINTS = 8_000
    const val OFF_ROUTE_THRESHOLD_METERS = 60.0
    const val ARRIVAL_RADIUS_METERS = 45.0
    private const val METERS_PER_DEG_LAT = 111_320.0

    fun decodePolyline5(encoded: String, maxPoints: Int = MAX_POLYLINE_POINTS): DoubleArray {
        if (encoded.isEmpty() || maxPoints <= 0) return DoubleArray(0)
        val capPoints = maxPoints.coerceAtMost(MAX_POLYLINE_POINTS)
        val len = encoded.length
        var out = DoubleArray(minOf(capPoints, maxOf(16, len / 2)) * 2)
        var outLen = 0
        var idx = 0
        var latE5 = 0L
        var lonE5 = 0L

        while (idx < len && (outLen / 2) < capPoints) {
            // Decode latitude delta
            var shift = 0
            var result = 0L
            while (true) {
                if (idx >= len) return DoubleArray(0)
                val raw = encoded[idx++].code
                if (raw < 63 || raw > 126) return DoubleArray(0)
                val b = raw - 63
                if (shift >= 35) return DoubleArray(0)
                result = result or ((b and 0x1F).toLong() shl shift)
                shift += 5
                if (b < 0x20) break
            }
            val dLat = if ((result and 1L) != 0L) (result ushr 1).inv() else (result ushr 1)
            latE5 += dLat

            // Decode longitude delta
            if (idx >= len) return DoubleArray(0)
            shift = 0
            result = 0L
            while (true) {
                if (idx >= len) return DoubleArray(0)
                val raw = encoded[idx++].code
                if (raw < 63 || raw > 126) return DoubleArray(0)
                val b = raw - 63
                if (shift >= 35) return DoubleArray(0)
                result = result or ((b and 0x1F).toLong() shl shift)
                shift += 5
                if (b < 0x20) break
            }
            val dLon = if ((result and 1L) != 0L) (result ushr 1).inv() else (result ushr 1)
            lonE5 += dLon

            if (latE5 !in -9_000_000L..9_000_000L || lonE5 !in -18_000_000L..18_000_000L) {
                return DoubleArray(0)
            }
            val lat = latE5 / 1e5
            val lon = lonE5 / 1e5
            if (outLen + 2 > out.size) {
                val nextSize = minOf(capPoints * 2, out.size * 2)
                out = out.copyOf(nextSize)
            }
            out[outLen++] = lat
            out[outLen++] = lon
        }
        return if (outLen == out.size) out else out.copyOf(outLen)
    }

    fun buildCumulativeDistancesMeters(coordsLatLon: DoubleArray): FloatArray {
        if (coordsLatLon.size < 2 || (coordsLatLon.size and 1) != 0) return FloatArray(0)
        val n = coordsLatLon.size / 2
        val cum = FloatArray(n)
        cum[0] = 0f
        var acc = 0.0
        for (i in 1 until n) {
            val lat0 = coordsLatLon[(i - 1) * 2]
            val lon0 = coordsLatLon[(i - 1) * 2 + 1]
            val lat1 = coordsLatLon[i * 2]
            val lon1 = coordsLatLon[i * 2 + 1]
            if (lat0.isFinite() && lon0.isFinite() && lat1.isFinite() && lon1.isFinite() &&
                lat0 in -90.0..90.0 && lon0 in -180.0..180.0 &&
                lat1 in -90.0..90.0 && lon1 in -180.0..180.0
            ) {
                val seg = TileCoordMath.haversineMeters(lat0, lon0, lat1, lon1)
                if (seg.isFinite() && seg > 0.0) acc += seg
            }
            val next = acc.toFloat()
            cum[i] = if (next >= cum[i - 1]) next else cum[i - 1]
        }
        return cum
    }

    fun snapToRoute(
        coordsLatLon: DoubleArray,
        cumDistMeters: FloatArray,
        lat: Double,
        lon: Double
    ): RouteSnapResult? {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            return null
        }
        val n = coordsLatLon.size / 2
        if (n < 2 || (coordsLatLon.size and 1) != 0 || cumDistMeters.size < n) return null

        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.0)
        val metersPerDegLon = METERS_PER_DEG_LAT * cosLat

        var bestSeg = 0
        var bestT = 0.0
        var bestLat = coordsLatLon[0]
        var bestLon = coordsLatLon[1]
        var bestDistSq = Double.POSITIVE_INFINITY

        for (i in 0 until n - 1) {
            val latA = coordsLatLon[i * 2]
            val lonA = coordsLatLon[i * 2 + 1]
            val latB = coordsLatLon[(i + 1) * 2]
            val lonB = coordsLatLon[(i + 1) * 2 + 1]
            if (!latA.isFinite() || !lonA.isFinite() || !latB.isFinite() || !lonB.isFinite() ||
                latA !in -90.0..90.0 || lonA !in -180.0..180.0 ||
                latB !in -90.0..90.0 || lonB !in -180.0..180.0
            ) continue

            val dLonAB = AngleUnwrapper.shortestSignedDelta(lonA, lonB)
            val dLonMid = AngleUnwrapper.shortestSignedDelta(lon, TileCoordMath.wrapLon(lonA + 0.5 * dLonAB))
            val dLonA = dLonMid - 0.5 * dLonAB
            val ax = dLonA * metersPerDegLon
            val ay = (latA - lat) * METERS_PER_DEG_LAT
            val dx = dLonAB * metersPerDegLon
            val dy = (latB - latA) * METERS_PER_DEG_LAT
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq > 1e-12) (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0) else 0.0
            val px = ax + t * dx
            val py = ay + t * dy
            val distSq = px * px + py * py
            if (distSq < bestDistSq) {
                bestDistSq = distSq
                bestSeg = i
                bestT = t
                bestLat = latA + t * (latB - latA)
                bestLon = TileCoordMath.wrapLon(lonA + t * dLonAB)
            }
        }
        if (!bestDistSq.isFinite()) return null

        val distMeters = TileCoordMath.haversineMeters(lat, lon, bestLat, bestLon)
        val totalMeters = cumDistMeters[n - 1].toDouble()
        val segStart = cumDistMeters[bestSeg].toDouble()
        val segEnd = cumDistMeters[bestSeg + 1].toDouble()
        val remaining = if (totalMeters.isFinite() && segStart.isFinite() && segEnd.isFinite()) {
            val along = segStart + bestT * (segEnd - segStart)
            if (along.isFinite()) (totalMeters - along).coerceAtLeast(0.0) else 0.0
        } else 0.0
        return RouteSnapResult(
            segmentIndex = bestSeg,
            snappedLat = bestLat,
            snappedLon = bestLon,
            distanceToRouteMeters = distMeters,
            remainingMeters = remaining,
            isOffRoute = distMeters > OFF_ROUTE_THRESHOLD_METERS
        )
    }

    fun buildGreatCircleFallback(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double,
        segments: Int = 24
    ): DoubleArray {
        if (!fromLat.isFinite() || !fromLon.isFinite() || !toLat.isFinite() || !toLon.isFinite()) {
            return DoubleArray(0)
        }
        if (fromLat !in -90.0..90.0 || toLat !in -90.0..90.0 ||
            fromLon !in -180.0..180.0 || toLon !in -180.0..180.0 ||
            segments <= 0
        ) {
            return DoubleArray(0)
        }
        val safeSegs = segments.coerceIn(1, MAX_POLYLINE_POINTS - 1)
        val out = DoubleArray((safeSegs + 1) * 2)
        if (fromLat == toLat && fromLon == toLon) {
            for (i in 0..safeSegs) {
                out[i * 2] = fromLat
                out[i * 2 + 1] = fromLon
            }
            return out
        }
        val lat1 = Math.toRadians(fromLat)
        val lon1 = Math.toRadians(fromLon)
        val lat2 = Math.toRadians(toLat)
        val lon2 = Math.toRadians(toLon)

        val x1 = cos(lat1) * cos(lon1)
        val y1 = cos(lat1) * sin(lon1)
        val z1 = sin(lat1)
        val x2 = cos(lat2) * cos(lon2)
        val y2 = cos(lat2) * sin(lon2)
        val z2 = sin(lat2)

        val dot = (x1 * x2 + y1 * y2 + z1 * z2).coerceIn(-1.0, 1.0)
        val omega = kotlin.math.acos(dot)
        val sinOmega = sin(omega)

        var ux = 0.0; var uy = 0.0; var uz = 0.0
        if (sinOmega <= 1e-9 && dot < 0.0) {
            if (kotlin.math.abs(x1) < 0.9) { uy = z1; uz = -y1 } else { ux = -z1; uz = x1 }
            val uLen = sqrt(ux * ux + uy * uy + uz * uz)
            ux /= uLen; uy /= uLen; uz /= uLen
        }
        val dLonShort = AngleUnwrapper.shortestSignedDelta(fromLon, toLon)

        out[0] = fromLat
        out[1] = fromLon
        for (i in 1 until safeSegs) {
            val f = i.toDouble() / safeSegs.toDouble()
            if (sinOmega > 1e-9) {
                val a = sin((1.0 - f) * omega) / sinOmega
                val b = sin(f * omega) / sinOmega
                val x = a * x1 + b * x2; val y = a * y1 + b * y2; val z = a * z1 + b * z2
                out[i * 2] = Math.toDegrees(atan2(z, sqrt(x * x + y * y)))
                out[i * 2 + 1] = Math.toDegrees(atan2(y, x))
            } else if (dot >= 0.0) {
                out[i * 2] = fromLat + f * (toLat - fromLat)
                out[i * 2 + 1] = TileCoordMath.wrapLon(fromLon + f * dLonShort)
            } else {
                val c = cos(f * PI); val s = sin(f * PI)
                val x = c * x1 + s * ux; val y = c * y1 + s * uy; val z = c * z1 + s * uz
                out[i * 2] = Math.toDegrees(atan2(z, sqrt(x * x + y * y)))
                out[i * 2 + 1] = Math.toDegrees(atan2(y, x))
            }
        }
        out[safeSegs * 2] = toLat
        out[safeSegs * 2 + 1] = toLon
        return out
    }
}
