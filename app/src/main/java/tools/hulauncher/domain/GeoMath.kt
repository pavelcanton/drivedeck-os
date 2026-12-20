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

    /**
     * Allocation-free WGS-84 ellipsoidal geodesic distance via Vincenty's inverse formula with a
     * continuous golden-section antipodal fallback (<0.001% error everywhere, including antipodes).
     */
    fun geodesicMetersWgs84(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        if (!lat1.isFinite() || !lon1.isFinite() || !lat2.isFinite() || !lon2.isFinite()) return Double.NaN
        val p1 = Math.toRadians(lat1.coerceIn(-90.0, 90.0))
        val p2 = Math.toRadians(lat2.coerceIn(-90.0, 90.0))
        val dLon = Math.toRadians(AngleUnwrapper.shortestSignedDelta(lon1, lon2))
        val direct = vincentyCoreMeters(p1, p2, dLon)
        if (!direct.isNaN()) return direct
        val north = goldenSectionAntipodalWgs84(p1, p2, dLon, 0.0, PI * 0.5)
        val south = goldenSectionAntipodalWgs84(p1, p2, dLon, -PI * 0.5, 0.0)
        return minOf(north, south).coerceAtLeast(0.0)
    }

    private fun vincentyCoreMeters(p1: Double, p2: Double, dLon: Double): Double {
        val f = WGS84_F
        val b = WGS84_A_M * (1.0 - f)
        val u1 = atan((1.0 - f) * tan(p1))
        val u2 = atan((1.0 - f) * tan(p2))
        val sinU1 = sin(u1); val cosU1 = cos(u1)
        val sinU2 = sin(u2); val cosU2 = cos(u2)
        var lambda = dLon
        var sinSigma = 0.0; var cosSigma = 0.0; var sigma = 0.0
        var cos2Alpha = 0.0; var cos2SigmaM = 0.0
        var converged = false
        for (iter in 0 until 100) {
            val sinL = sin(lambda); val cosL = cos(lambda)
            val t1 = cosU2 * sinL
            val t2 = cosU1 * sinU2 - sinU1 * cosU2 * cosL
            sinSigma = sqrt(t1 * t1 + t2 * t2)
            cosSigma = sinU1 * sinU2 + cosU1 * cosU2 * cosL
            if (sinSigma == 0.0) return if (cosSigma >= 0.0) 0.0 else Double.NaN
            sigma = atan2(sinSigma, cosSigma)
            val sinAlpha = cosU1 * cosU2 * sinL / sinSigma
            cos2Alpha = (1.0 - sinAlpha * sinAlpha).coerceAtLeast(0.0)
            cos2SigmaM = if (cos2Alpha > 1e-18) cosSigma - 2.0 * sinU1 * sinU2 / cos2Alpha else 0.0
            val c = (f / 16.0) * cos2Alpha * (4.0 + f * (4.0 - 3.0 * cos2Alpha))
            val nextLambda = dLon + (1.0 - c) * f * sinAlpha *
                (sigma + c * sinSigma * (cos2SigmaM + c * cosSigma * (-1.0 + 2.0 * cos2SigmaM * cos2SigmaM)))
            if (abs(nextLambda - lambda) < 1e-12) {
                converged = true
                break
            }
            if (abs(nextLambda) > PI) return Double.NaN
            lambda = nextLambda
        }
        if (!converged) return Double.NaN
        val uSq = cos2Alpha * (WGS84_A_M * WGS84_A_M - b * b) / (b * b)
        val bigA = 1.0 + uSq / 16384.0 * (4096.0 + uSq * (-768.0 + uSq * (320.0 - 175.0 * uSq)))
        val bigB = uSq / 1024.0 * (256.0 + uSq * (-128.0 + uSq * (74.0 - 47.0 * uSq)))
        val dSigma = bigB * sinSigma * (cos2SigmaM + bigB / 4.0 * (
            cosSigma * (-1.0 + 2.0 * cos2SigmaM * cos2SigmaM) -
                bigB / 6.0 * cos2SigmaM * (-3.0 + 4.0 * sinSigma * sinSigma) * (-3.0 + 4.0 * cos2SigmaM * cos2SigmaM)
            ))
        return (b * bigA * (sigma - dSigma)).coerceAtLeast(0.0)
    }

    private fun goldenSectionAntipodalWgs84(p1: Double, p2: Double, dLon: Double, loInit: Double, hiInit: Double): Double {
        val phi = 0.6180339887498949
        val halfLon = dLon * 0.5
        val remLon = dLon - halfLon
        var lo = loInit; var hi = hiInit
        var c = hi - phi * (hi - lo); var d = lo + phi * (hi - lo)
        var fc = vincentyCoreMeters(p1, c, halfLon) + vincentyCoreMeters(c, p2, remLon)
        var fd = vincentyCoreMeters(p1, d, halfLon) + vincentyCoreMeters(d, p2, remLon)
        for (i in 0 until 45) {
            if (fc < fd) {
                hi = d; d = c; fd = fc; c = hi - phi * (hi - lo)
                fc = vincentyCoreMeters(p1, c, halfLon) + vincentyCoreMeters(c, p2, remLon)
            } else {
                lo = c; c = d; fc = fd; d = lo + phi * (hi - lo)
                fd = vincentyCoreMeters(p1, d, halfLon) + vincentyCoreMeters(d, p2, remLon)
            }
        }
        val fLo = vincentyCoreMeters(p1, lo, halfLon) + vincentyCoreMeters(lo, p2, remLon)
        val fHi = vincentyCoreMeters(p1, hi, halfLon) + vincentyCoreMeters(hi, p2, remLon)
        return minOf(minOf(fc, fd), minOf(fLo, fHi))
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

/**
 * Canonical coordinate bounds shared across domain/, automotive/, and data/ (eliminates latitude bound
 * drift between -85.05, -85.05112878, and -90.0 and centralizes Null-Island rejection).
 */
object GeoCoordBounds {
    const val MAX_MERCATOR_LAT = 85.05112878
    const val MIN_WGS84_LAT = -90.0
    const val MAX_WGS84_LAT = 90.0
    const val MIN_LON = -180.0
    const val MAX_LON = 180.0
    private const val NULL_ISLAND_EPS = 1e-4

    fun isNullIsland(lat: Double, lon: Double): Boolean =
        abs(lat) < NULL_ISLAND_EPS && abs(lon) < NULL_ISLAND_EPS

    fun isValidWgs84Coord(lat: Double, lon: Double, allowNullIsland: Boolean = false): Boolean =
        lat.isFinite() && lon.isFinite() &&
            lat in MIN_WGS84_LAT..MAX_WGS84_LAT &&
            lon in MIN_LON..MAX_LON &&
            (allowNullIsland || !isNullIsland(lat, lon))

    fun isValidMercatorCoord(lat: Double, lon: Double, allowNullIsland: Boolean = false): Boolean =
        lat.isFinite() && lon.isFinite() &&
            lat in -MAX_MERCATOR_LAT..MAX_MERCATOR_LAT &&
            lon in MIN_LON..MAX_LON &&
            (allowNullIsland || !isNullIsland(lat, lon))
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
        val limit = 1L shl key.z
        if (key.x.toLong() >= limit || key.y.toLong() >= limit) return null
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
