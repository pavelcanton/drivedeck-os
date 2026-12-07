package tools.hulauncher.domain

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/** Immutable XYZ Slippy Map tile coordinate (OSM convention: y=0 at north). */
data class TileKey(val z: Int, val x: Int, val y: Int)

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
    private val EXACT_MERCATOR_MAX_LAT = Math.toDegrees(atan(sinh(PI)))
    private const val EARTH_RADIUS_M = 6_371_000.0
    private const val WGS84_A_M = 6_378_137.0
    private const val WGS84_F = 1.0 / 298.257223563
    private val COMPASS_LABELS_RU = arrayOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")

    fun clampLat(lat: Double): Double = if (lat.isNaN()) 0.0 else lat.coerceIn(MIN_LAT, MAX_LAT)

    fun wrapLon(lon: Double): Double {
        if (!lon.isFinite()) return 0.0
        var v = (lon + 180.0) % 360.0
        if (v < 0.0) v += 360.0
        if (v >= 360.0) v = 0.0
        return v - 180.0
    }

    /** Zero-allocation WGS84 lat/lon -> fractional Slippy Map tile coords written into [outXy] (`x, y < 2^z`). */
    fun latLonToTileInto(lat: Double, lon: Double, zoom: Double, outXy: DoubleArray) {
        if (outXy.size < 2) return
        val safeZoom = if (zoom.isFinite()) zoom.coerceIn(0.0, 30.0) else 0.0
        val clampedLat = clampLat(lat).coerceIn(-EXACT_MERCATOR_MAX_LAT, EXACT_MERCATOR_MAX_LAT)
        val wrappedLon = wrapLon(lon)
        val n = 2.0.pow(safeZoom)
        val maxCoord = Math.nextDown(n).coerceAtLeast(0.0)
        val x = ((wrappedLon + 180.0) / 360.0 * n).coerceIn(0.0, maxCoord)
        val latRad = Math.toRadians(clampedLat)
        val y = ((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n).coerceIn(0.0, maxCoord)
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
     * Spherical Haversine distance (`R = 6,371,000 m`, overflow-safe for finite extreme deltas).
     * Accuracy budget vs WGS-84 Vincenty at 55°N (Siberia): -0.33% E-W (~674 m on Kemerovo->Novosibirsk).
     * Use [geodesicMetersWgs84] when ellipsoidal accuracy (<0.01%) is required.
     */
    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        if (!lat1.isFinite() || !lon1.isFinite() || !lat2.isFinite() || !lon2.isFinite()) return Double.NaN
        val rawDLat = lat2 - lat1
        val dLat = Math.toRadians(if (rawDLat.isFinite()) rawDLat else (lat2 % 360.0) - (lat1 % 360.0))
        val rawDLon = lon2 - lon1
        val dLon = Math.toRadians(if (rawDLon.isFinite()) rawDLon else AngleUnwrapper.shortestSignedDelta(lon1, lon2))
        val a = sin(dLat / 2.0).pow(2.0) +
            cos(Math.toRadians(lat1 % 360.0)) * cos(Math.toRadians(lat2 % 360.0)) * sin(dLon / 2.0).pow(2.0)
        val clampedA = if (a.isFinite()) a.coerceIn(0.0, 1.0) else 0.0
        return EARTH_RADIUS_M * 2.0 * atan2(sqrt(clampedA), sqrt((1.0 - clampedA).coerceAtLeast(0.0)))
    }

    /** Allocation-free WGS-84 ellipsoidal geodesic distance via Lambert's formula (<0.005% vs Vincenty). */
    fun geodesicMetersWgs84(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        if (!lat1.isFinite() || !lon1.isFinite() || !lat2.isFinite() || !lon2.isFinite()) return Double.NaN
        val b1 = atan((1.0 - WGS84_F) * tan(Math.toRadians(lat1.coerceIn(-90.0, 90.0))))
        val b2 = atan((1.0 - WGS84_F) * tan(Math.toRadians(lat2.coerceIn(-90.0, 90.0))))
        val dLon = Math.toRadians(AngleUnwrapper.shortestSignedDelta(lon1, lon2))
        val hav = (sin((b2 - b1) * 0.5).pow(2.0) + cos(b1) * cos(b2) * sin(dLon * 0.5).pow(2.0)).coerceIn(0.0, 1.0)
        val sigma = 2.0 * atan2(sqrt(hav), sqrt((1.0 - hav).coerceAtLeast(0.0)))
        if (sigma < 1e-12) return 0.0
        val sinHalf = sin(sigma * 0.5); val cosHalf = cos(sigma * 0.5)
        if (cosHalf < 1e-12) return WGS84_A_M * PI * (1.0 - WGS84_F * 0.5)
        val p = (b1 + b2) * 0.5; val q = (b2 - b1) * 0.5
        val x = (sigma - sin(sigma)) * sin(p).pow(2.0) * cos(q).pow(2.0) / (cosHalf * cosHalf)
        val y = (sigma + sin(sigma)) * cos(p).pow(2.0) * sin(q).pow(2.0) / (sinHalf * sinHalf)
        return (WGS84_A_M * (sigma - 0.5 * WGS84_F * (x + y))).coerceAtLeast(0.0)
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

data class VisibleTileBounds(val minTx: Int, val maxTx: Int, val minTy: Int, val maxTy: Int)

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
        invQuadPx: FloatArray, anchorX: Float, anchorY: Float, centerTileX: Double,
        centerTileY: Double, tilePx: Float, zoom: Int, maxHalfSpanTiles: Int = DEFAULT_MAX_HALF_SPAN
    ): VisibleTileBounds {
        val out = IntArray(4)
        computeVisibleBoundsInto(invQuadPx, anchorX, anchorY, centerTileX, centerTileY, tilePx, zoom, out, maxHalfSpanTiles)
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

        // 2. Convexity check: split non-convex / self-intersecting bowtie quads into exact triangles
        val l = minL.toDouble(); val t = minT.toDouble(); val r = maxR.toDouble(); val b = maxB.toDouble()
        var posCross = 0; var negCross = 0; var lastPosIdx = 0; var lastNegIdx = 0
        for (i in 0..3) {
            val prev = (i + 3) and 3; val next = (i + 1) and 3
            val ax = quad[i * 2].toDouble() - quad[prev * 2].toDouble()
            val ay = quad[i * 2 + 1].toDouble() - quad[prev * 2 + 1].toDouble()
            val bx = quad[next * 2].toDouble() - quad[i * 2].toDouble()
            val by = quad[next * 2 + 1].toDouble() - quad[i * 2 + 1].toDouble()
            val c = ax * by - ay * bx
            if (c > 0.0) { posCross++; lastPosIdx = i } else if (c < 0.0) { negCross++; lastNegIdx = i }
        }
        if (posCross > 0 && negCross > 0) {
            return tileIntersectsNonConvexQuad(l, t, r, b, quad, posCross, negCross, lastPosIdx, lastNegIdx)
        }
        // 3. Convex quad: project onto each of the 4 edge normals (origin-shifted Double)
        for (i in 0..3) {
            val next = (i + 1) and 3
            val ox = quad[i * 2].toDouble(); val oy = quad[i * 2 + 1].toDouble()
            val nx = -(quad[next * 2 + 1].toDouble() - oy); val ny = quad[next * 2].toDouble() - ox
            if (nx == 0.0 && ny == 0.0) continue
            var qMin = Double.POSITIVE_INFINITY; var qMax = Double.NEGATIVE_INFINITY
            for (j in 0..3) {
                val p = (quad[j * 2].toDouble() - ox) * nx + (quad[j * 2 + 1].toDouble() - oy) * ny
                if (!p.isFinite()) return true
                if (p < qMin) qMin = p; if (p > qMax) qMax = p
            }
            val r0 = (l - ox) * nx + (t - oy) * ny; val r1 = (r - ox) * nx + (t - oy) * ny
            val r2 = (r - ox) * nx + (b - oy) * ny; val r3 = (l - ox) * nx + (b - oy) * ny
            if (!r0.isFinite() || !r1.isFinite() || !r2.isFinite() || !r3.isFinite()) return true
            if (maxOf(maxOf(r0, r1), maxOf(r2, r3)) < qMin || qMax < minOf(minOf(r0, r1), minOf(r2, r3))) return false
        }
        return true
    }

    private fun tileIntersectsNonConvexQuad(
        l: Double, t: Double, r: Double, b: Double, q: FloatArray,
        posCross: Int, negCross: Int, lastPosIdx: Int, lastNegIdx: Int
    ): Boolean {
        if (posCross == 1 || negCross == 1) {
            val k = if (posCross == 1) lastPosIdx else lastNegIdx
            val k1 = (k + 1) and 3; val k2 = (k + 2) and 3; val k3 = (k + 3) and 3
            return rectIntersectsTri(l, t, r, b, q[k * 2].toDouble(), q[k * 2 + 1].toDouble(), q[k1 * 2].toDouble(), q[k1 * 2 + 1].toDouble(), q[k2 * 2].toDouble(), q[k2 * 2 + 1].toDouble()) ||
                rectIntersectsTri(l, t, r, b, q[k * 2].toDouble(), q[k * 2 + 1].toDouble(), q[k2 * 2].toDouble(), q[k2 * 2 + 1].toDouble(), q[k3 * 2].toDouble(), q[k3 * 2 + 1].toDouble())
        }
        val x0 = q[0].toDouble(); val y0 = q[1].toDouble(); val x1 = q[2].toDouble(); val y1 = q[3].toDouble()
        val x2 = q[4].toDouble(); val y2 = q[5].toDouble(); val x3 = q[6].toDouble(); val y3 = q[7].toDouble()
        val s0 = segIntersectParam(x0, y0, x1, y1, x2, y2, x3, y3)
        if (!s0.isNaN()) {
            val px = x0 + s0 * (x1 - x0); val py = y0 + s0 * (y1 - y0)
            return rectIntersectsTri(l, t, r, b, x0, y0, px, py, x3, y3) || rectIntersectsTri(l, t, r, b, x1, y1, x2, y2, px, py)
        }
        val s1 = segIntersectParam(x1, y1, x2, y2, x3, y3, x0, y0)
        if (!s1.isNaN()) {
            val px = x1 + s1 * (x2 - x1); val py = y1 + s1 * (y2 - y1)
            return rectIntersectsTri(l, t, r, b, x0, y0, x1, y1, px, py) || rectIntersectsTri(l, t, r, b, x2, y2, x3, y3, px, py)
        }
        return true
    }

    private fun segIntersectParam(
        ax: Double, ay: Double, bx: Double, by: Double,
        cx: Double, cy: Double, dx: Double, dy: Double
    ): Double {
        val det = (bx - ax) * (dy - cy) - (by - ay) * (dx - cx)
        if (abs(det) <= 1e-12) return Double.NaN
        val s = ((cx - ax) * (dy - cy) - (cy - ay) * (dx - cx)) / det
        val u = ((cx - ax) * (by - ay) - (cy - ay) * (bx - ax)) / det
        return if (s in 0.0..1.0 && u in 0.0..1.0) s else Double.NaN
    }

    private fun rectIntersectsTri(
        l: Double, t: Double, r: Double, b: Double,
        ax: Double, ay: Double, bx: Double, by: Double, cx: Double, cy: Double
    ): Boolean {
        if (r < minOf(ax, bx, cx) || l > maxOf(ax, bx, cx) || b < minOf(ay, by, cy) || t > maxOf(ay, by, cy)) return false
        for (e in 0..2) {
            val ox = if (e == 0) ax else if (e == 1) bx else cx
            val oy = if (e == 0) ay else if (e == 1) by else cy
            val ex = (if (e == 0) bx else if (e == 1) cx else ax) - ox
            val ey = (if (e == 0) by else if (e == 1) cy else ay) - oy
            val nx = -ey; val ny = ex
            if (nx == 0.0 && ny == 0.0) continue
            val p0 = (ax - ox) * nx + (ay - oy) * ny
            val p1 = (bx - ox) * nx + (by - oy) * ny
            val p2 = (cx - ox) * nx + (cy - oy) * ny
            val r0 = (l - ox) * nx + (t - oy) * ny; val r1 = (r - ox) * nx + (t - oy) * ny
            val r2 = (r - ox) * nx + (b - oy) * ny; val r3 = (l - ox) * nx + (b - oy) * ny
            if (maxOf(maxOf(r0, r1), maxOf(r2, r3)) < minOf(p0, p1, p2) ||
                maxOf(p0, p1, p2) < minOf(minOf(r0, r1), minOf(r2, r3))
            ) return false
        }
        return true
    }

    /**
     * Pure JVM equivalent of inverting Android Camera(rotateX(tiltDeg), z=cameraLocationZ) +
     * preRotate(-bearingDeg) for the 4 screen corners (0,0), (w,0), (w,h), (0,h).
     */
    fun projectScreenCornersToMapPlane(
        widthPx: Float, heightPx: Float, anchorX: Float, anchorY: Float,
        tiltDeg: Float, bearingDeg: Float, cameraLocationZ: Float = -18f
    ): FloatArray {
        val safeW = if (widthPx.isFinite() && widthPx >= 0f) widthPx else 0f
        val safeH = if (heightPx.isFinite() && heightPx >= 0f) heightPx else 0f
        val safeAx = if (anchorX.isFinite()) anchorX else safeW * 0.5f
        val safeAy = if (anchorY.isFinite()) anchorY else safeH * 0.5f
        val safeTilt = if (tiltDeg.isFinite()) tiltDeg.coerceIn(0f, 89f) else 0f
        val safeBear = if (bearingDeg.isFinite()) bearingDeg else 0f
        val safeCamZ = if (cameraLocationZ.isFinite()) cameraLocationZ else 0f
        val focal = abs(safeCamZ.toDouble()) * 72.0
        val tiltRad = Math.toRadians(safeTilt.toDouble())
        val cosT = cos(tiltRad); val sinT = sin(tiltRad)
        val bearRad = Math.toRadians(safeBear.toDouble())
        val cosB = cos(bearRad); val sinB = sin(bearRad)
        val sx = floatArrayOf(0f, safeW, safeW, 0f)
        val sy = floatArrayOf(0f, 0f, safeH, safeH)
        val out = FloatArray(8)
        val hasPerspective = focal > 1.0
        val minDenom = if (hasPerspective) maxOf(1.0, focal * 0.05) else 1.0
        for (i in 0..3) {
            val dx = (sx[i] - safeAx).toDouble()
            val dy = (sy[i] - safeAy).toDouble()
            val yPlane = if (hasPerspective) {
                (dy * focal) / (focal * cosT + dy * sinT).coerceAtLeast(minDenom)
            } else {
                dy / cosT.coerceAtLeast(0.05)
            }
            val zPrime = -yPlane * sinT
            val scale = if (hasPerspective) focal / (focal + zPrime).coerceAtLeast(minDenom) else 1.0
            val xPlane = dx / scale
            out[i * 2] = (safeAx + (xPlane * cosB - yPlane * sinB)).toFloat()
            out[i * 2 + 1] = (safeAy + (xPlane * sinB + yPlane * cosB)).toFloat()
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

data class AncestorCropSpec(val ancestorKey: TileKey, val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Pure zoom-ancestor math supporting fallback walks down to z = 6 (up to 12 steps from z18). */
object TileAncestorMath {
    const val MIN_ANCESTOR_ZOOM = 6
    const val MAX_ANCESTOR_STEPS = 12

    fun ancestorKeyForStep(key: TileKey, step: Int): TileKey? {
        if (step !in 1..30 || key.z !in MIN_ANCESTOR_ZOOM..30 ||
            key.z - MIN_ANCESTOR_ZOOM < step || key.x < 0 || key.y < 0
        ) return null
        return TileKey(z = key.z - step, x = key.x shr step, y = key.y shr step)
    }

    /** Zero-allocation crop rectangle `[left, top, right, bottom]` in pixels of the ancestor tile. */
    fun populateCropBounds(x: Int, y: Int, step: Int, tileW: Int, tileH: Int, outLtrb: IntArray) {
        if (outLtrb.size < 4) return
        val safeStep = step.coerceIn(0, 30)
        val safeW = tileW.coerceAtLeast(0); val safeH = tileH.coerceAtLeast(0)
        val scale = 1L shl safeStep; val mask = scale - 1L
        val subX = x.toLong() and mask; val subY = y.toLong() and mask
        val left = ((subX * safeW) / scale).toInt().coerceIn(0, (safeW - 1).coerceAtLeast(0))
        val top = ((subY * safeH) / scale).toInt().coerceIn(0, (safeH - 1).coerceAtLeast(0))
        outLtrb[0] = left; outLtrb[1] = top
        outLtrb[2] = (((subX + 1L) * safeW) / scale).toInt().coerceAtLeast(left + 1).coerceAtMost(safeW)
        outLtrb[3] = (((subY + 1L) * safeH) / scale).toInt().coerceAtLeast(top + 1).coerceAtMost(safeH)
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
        var outLen = 0; var latE5 = 0L; var lonE5 = 0L

        val cursor = IntArray(1)
        while (cursor[0] < len) {
            if ((outLen / 2) >= capPoints) return DoubleArray(0)
            val dLat = decodeSignedVarint(encoded, cursor) ?: return DoubleArray(0)
            val dLon = decodeSignedVarint(encoded, cursor) ?: return DoubleArray(0)
            latE5 += dLat; lonE5 += dLon
            if (latE5 !in -9_000_000L..9_000_000L || lonE5 !in -18_000_000L..18_000_000L) return DoubleArray(0)
            if (outLen + 2 > out.size) out = out.copyOf(minOf(capPoints * 2, out.size * 2))
            out[outLen++] = latE5 / 1e5; out[outLen++] = lonE5 / 1e5
        }
        return if (outLen == out.size) out else out.copyOf(outLen)
    }

    private fun decodeSignedVarint(encoded: String, cursor: IntArray): Long? {
        var idx = cursor[0]; val len = encoded.length; var shift = 0; var result = 0L
        while (true) {
            if (idx >= len) return null
            val raw = encoded[idx++].code
            if (raw < 63 || raw > 126 || shift >= 35) return null
            val b = raw - 63
            result = result or ((b and 0x1F).toLong() shl shift)
            shift += 5
            if (b < 0x20) break
        }
        cursor[0] = idx
        return if ((result and 1L) != 0L) (result ushr 1).inv() else (result ushr 1)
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
    ): RouteSnapResult? = snapToRoute(coordsLatLon, cumDistMeters, lat, lon, -1)

    fun snapToRoute(
        coordsLatLon: DoubleArray,
        cumDistMeters: FloatArray,
        lat: Double,
        lon: Double,
        hintSegmentIndex: Int
    ): RouteSnapResult? {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        val n = coordsLatLon.size / 2
        if (n < 2 || (coordsLatLon.size and 1) != 0 || cumDistMeters.size < n) return null

        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.0)
        val metersPerDegLon = METERS_PER_DEG_LAT * cosLat
        val segCount = n - 1
        var bestSeg = 0; var bestT = 0.0; var bestLat = coordsLatLon[0]; var bestLon = coordsLatLon[1]
        var bestDistSq = Double.POSITIVE_INFINITY
        var latLo = -90.0; var latHi = 90.0
        var lonLo = -180.0; var lonHi = 180.0
        var canRejectLat = false; var canRejectLon = false

        val useLocalFirst = hintSegmentIndex in 0 until segCount && segCount > 96
        val winLo = if (useLocalFirst) (hintSegmentIndex - 16).coerceAtLeast(0) else 0
        val winHi = if (useLocalFirst) (hintSegmentIndex + 49).coerceAtMost(segCount) else segCount
        val passCount = if (useLocalFirst) 3 else 1

        for (pass in 0 until passCount) {
            val fromSeg = when (pass) {
                0 -> winLo
                1 -> 0
                else -> winHi
            }
            val toSeg = when (pass) {
                0 -> winHi
                1 -> winLo
                else -> segCount
            }
            val prune = pass > 0 && canRejectLat
            for (i in fromSeg until toSeg) {
                val latA = coordsLatLon[i * 2]; val latB = coordsLatLon[(i + 1) * 2]
                if (prune && ((latA > latHi && latB > latHi) || (latA < latLo && latB < latLo))) continue
                val lonA = coordsLatLon[i * 2 + 1]; val lonB = coordsLatLon[(i + 1) * 2 + 1]
                if (prune && canRejectLon && abs(lonB - lonA) < 180.0 &&
                    ((lonA > lonHi && lonB > lonHi) || (lonA < lonLo && lonB < lonLo))
                ) continue
                if (!latA.isFinite() || !lonA.isFinite() || !latB.isFinite() || !lonB.isFinite() ||
                    latA !in -90.0..90.0 || lonA !in -180.0..180.0 ||
                    latB !in -90.0..90.0 || lonB !in -180.0..180.0
                ) continue
                val dLonAB = AngleUnwrapper.shortestSignedDelta(lonA, lonB)
                val dLonMid = AngleUnwrapper.shortestSignedDelta(lon, TileCoordMath.wrapLon(lonA + 0.5 * dLonAB))
                val ax = (dLonMid - 0.5 * dLonAB) * metersPerDegLon
                val ay = (latA - lat) * METERS_PER_DEG_LAT
                val dx = dLonAB * metersPerDegLon; val dy = (latB - latA) * METERS_PER_DEG_LAT
                val lenSq = dx * dx + dy * dy
                val t = if (lenSq > 1e-12) (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0) else 0.0
                val px = ax + t * dx; val py = ay + t * dy
                val distSq = px * px + py * py
                if (distSq < bestDistSq || (distSq == bestDistSq && i < bestSeg)) {
                    bestDistSq = distSq; bestSeg = i; bestT = t
                    bestLat = latA + t * (latB - latA); bestLon = TileCoordMath.wrapLon(lonA + t * dLonAB)
                    val dMeters = sqrt(distSq)
                    val latMargin = dMeters / METERS_PER_DEG_LAT + 1e-9
                    latLo = lat - latMargin; latHi = lat + latMargin
                    canRejectLat = latMargin.isFinite()
                    if (metersPerDegLon > 1.0) {
                        val lonMargin = dMeters / metersPerDegLon + 1e-9
                        canRejectLon = lonMargin < 90.0 && lon > -180.0 + lonMargin && lon < 180.0 - lonMargin
                        lonLo = lon - lonMargin; lonHi = lon + lonMargin
                    } else canRejectLon = false
                }
            }
        }
        if (!bestDistSq.isFinite()) return null

        val distMeters = TileCoordMath.haversineMeters(lat, lon, bestLat, bestLon)
        val totalMeters = cumDistMeters[n - 1].toDouble()
        val segStart = cumDistMeters[bestSeg].toDouble(); val segEnd = cumDistMeters[bestSeg + 1].toDouble()
        val remaining = if (totalMeters.isFinite() && segStart.isFinite() && segEnd.isFinite()) {
            val along = segStart + bestT * (segEnd - segStart)
            if (along.isFinite()) (totalMeters - along).coerceAtLeast(0.0) else 0.0
        } else 0.0
        return RouteSnapResult(bestSeg, bestLat, bestLon, distMeters, remaining, distMeters > OFF_ROUTE_THRESHOLD_METERS)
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
