package tools.hulauncher.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AngleUnwrapper
import tools.hulauncher.domain.BearingEmaFilter
import tools.hulauncher.domain.MapFrustumCuller
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TileKey
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan
import kotlin.random.Random

class GeoMathTest {
    companion object {
        private const val MEAN_EARTH_RADIUS_M = 6_371_000.0
        private const val WGS84_A_M = 6_378_137.0
        private const val WGS84_F = 1.0 / 298.257223563
        private const val WGS84_B_M = WGS84_A_M * (1.0 - WGS84_F)
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
        private const val NSK_LAT = 55.008353
        private const val NSK_LON = 82.935733
        private const val TOMSK_LAT = 56.484640
        private const val TOMSK_LON = 84.947649
    }

    /** Independent EPSG:3857 Web Mercator forward projection: (lat, lon, zoom) -> (tx, ty). */
    private fun oracleMercatorForward(latDeg: Double, lonDeg: Double, zoom: Double): Pair<Double, Double> {
        val phi = Math.toRadians(latDeg)
        val worldTiles = 2.0.pow(zoom)
        val x = ((lonDeg + 180.0) / 360.0) * worldTiles
        val mercY = ln(tan(PI / 4.0 + phi / 2.0))
        val y = (1.0 - mercY / PI) * 0.5 * worldTiles
        return x to y
    }

    /** Independent EPSG:3857 Web Mercator inverse projection: (tx, ty, zoom) -> (latDeg, lonDeg). */
    private fun oracleMercatorInverse(tx: Double, ty: Double, zoom: Double): Pair<Double, Double> {
        val worldTiles = 2.0.pow(zoom)
        val lonDeg = (tx / worldTiles) * 360.0 - 180.0
        val mercY = PI * (1.0 - 2.0 * ty / worldTiles)
        val latDeg = Math.toDegrees(atan(sinh(mercY)))
        return latDeg to lonDeg
    }

    /** Independent Spherical Law-of-Cosines distance oracle (well-conditioned for medium/long arcs). */
    private fun oracleSphericalLawOfCosinesMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val cosSigma = (sin(p1) * sin(p2) + cos(p1) * cos(p2) * cos(dLambda)).coerceIn(-1.0, 1.0)
        return MEAN_EARTH_RADIUS_M * acos(cosSigma)
    }

    /** Independent spherical Vincenty (atan2) great-circle distance oracle (accurate at all ranges, 0m..antipodal). */
    private fun oracleSphericalVincentyMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val sinDL = sin(dLambda)
        val cosDL = cos(dLambda)
        val num = hypot(cos(p2) * sinDL, cos(p1) * sin(p2) - sin(p1) * cos(p2) * cosDL)
        val den = sin(p1) * sin(p2) + cos(p1) * cos(p2) * cosDL
        return MEAN_EARTH_RADIUS_M * atan2(num, den)
    }

    /** Independent WGS84 ellipsoidal Vincenty inverse geodesic distance oracle. */
    private fun oracleWgs84VincentyMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        val u1 = atan((1.0 - WGS84_F) * tan(Math.toRadians(lat1)))
        val u2 = atan((1.0 - WGS84_F) * tan(Math.toRadians(lat2)))
        val sinU1 = sin(u1)
        val cosU1 = cos(u1)
        val sinU2 = sin(u2)
        val cosU2 = cos(u2)
        val l = Math.toRadians(lon2 - lon1)
        var lambda = l
        var sinSigma = 0.0
        var cosSigma = 0.0
        var sigma = 0.0
        var cosSqAlpha = 0.0
        var cos2SigmaM = 0.0
        var iter = 0
        while (iter++ < 100) {
            val sinLambda = sin(lambda)
            val cosLambda = cos(lambda)
            sinSigma = hypot(cosU2 * sinLambda, cosU1 * sinU2 - sinU1 * cosU2 * cosLambda)
            if (sinSigma == 0.0) return 0.0
            cosSigma = sinU1 * sinU2 + cosU1 * cosU2 * cosLambda
            sigma = atan2(sinSigma, cosSigma)
            val sinAlpha = cosU1 * cosU2 * sinLambda / sinSigma
            cosSqAlpha = 1.0 - sinAlpha * sinAlpha
            cos2SigmaM = if (cosSqAlpha != 0.0) cosSigma - 2.0 * sinU1 * sinU2 / cosSqAlpha else 0.0
            val c = (WGS84_F / 16.0) * cosSqAlpha * (4.0 + WGS84_F * (4.0 - 3.0 * cosSqAlpha))
            val prevLambda = lambda
            lambda = l + (1.0 - c) * WGS84_F * sinAlpha * (
                sigma + c * sinSigma * (cos2SigmaM + c * cosSigma * (-1.0 + 2.0 * cos2SigmaM * cos2SigmaM))
                )
            if (abs(lambda - prevLambda) < 1e-12) break
        }
        val uSq = cosSqAlpha * (WGS84_A_M * WGS84_A_M - WGS84_B_M * WGS84_B_M) / (WGS84_B_M * WGS84_B_M)
        val bigA = 1.0 + uSq / 16384.0 * (4096.0 + uSq * (-768.0 + uSq * (320.0 - 175.0 * uSq)))
        val bigB = uSq / 1024.0 * (256.0 + uSq * (-128.0 + uSq * (74.0 - 47.0 * uSq)))
        val dSigma = bigB * sinSigma * (
            cos2SigmaM + bigB / 4.0 * (
                cosSigma * (-1.0 + 2.0 * cos2SigmaM * cos2SigmaM) -
                    bigB / 6.0 * cos2SigmaM * (-3.0 + 4.0 * sinSigma * sinSigma) * (-3.0 + 4.0 * cos2SigmaM * cos2SigmaM)
                )
            )
        return WGS84_B_M * bigA * (sigma - dSigma)
    }

    /** Independent initial great-circle forward azimuth in [0, 360) from (lat1, lon1) to (lat2, lon2). */
    private fun oracleInitialBearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = sin(dLambda) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dLambda)
        val deg = Math.toDegrees(atan2(y, x))
        val wrapped = ((deg % 360.0) + 360.0) % 360.0
        return if (wrapped >= 360.0) 0.0 else wrapped
    }

    /** Independent shortest signed angular delta via unit-circle complex argument atan2(sin, cos) in (-180, 180]. */
    private fun oracleShortestDeltaDeg(fromDeg: Double, toDeg: Double): Double {
        val diffRad = Math.toRadians(toDeg - fromDeg)
        val deg = Math.toDegrees(atan2(sin(diffRad), cos(diffRad)))
        return if (deg <= -180.0 + 1e-12) 180.0 else deg
    }

    /** Independent forward 3D Android-Camera transform: map-plane (mx, my) -> screen (sx, sy). */
    private fun oracleForwardCameraProject(
        mx: Double,
        my: Double,
        anchorX: Double,
        anchorY: Double,
        tiltDeg: Double,
        bearingDeg: Double,
        cameraLocationZ: Double = -18.0
    ): Pair<Double, Double> {
        val focal = abs(cameraLocationZ) * 72.0
        val bearRad = Math.toRadians(-bearingDeg)
        val cosB = cos(bearRad)
        val sinB = sin(bearRad)
        val rx = mx - anchorX
        val ry = my - anchorY
        val xPlane = rx * cosB - ry * sinB
        val yPlane = rx * sinB + ry * cosB

        val tiltRad = Math.toRadians(tiltDeg)
        val cosT = cos(tiltRad)
        val sinT = sin(tiltRad)
        val zPrime = -yPlane * sinT
        val scale = focal / (focal + zPrime)
        val sx = anchorX + xPlane * scale
        val sy = anchorY + (yPlane * cosT) * scale
        return sx to sy
    }

    @Test
    fun epsg3857ForwardAndInverseRoundTripHoldsAcross1000RandomSamples() {
        val rng = Random(20261128)
        val out = DoubleArray(2)

        for (i in 0 until 1_000) {
            val lat = rng.nextDouble(-85.051, 85.051)
            val lon = rng.nextDouble(-180.0, 180.0)
            val zoomInt = rng.nextInt(0, 19) // [0..18]
            val zoomFrac = zoomInt.toDouble() + if (i % 3 == 0) rng.nextDouble(0.0, 0.99) else 0.0

            val (actualTx, actualTy) = TileCoordMath.latLonToTileDouble(lat, lon, zoomFrac)
            TileCoordMath.latLonToTileInto(lat, lon, zoomFrac, out)
            assertEquals("Zero-alloc X mismatch at sample #$i", actualTx, out[0], 0.0)
            assertEquals("Zero-alloc Y mismatch at sample #$i", actualTy, out[1], 0.0)

            // 1. Cross-check against independent forward EPSG:3857 formula (using ln(tan(pi/4 + phi/2)))
            val (oracleTx, oracleTy) = oracleMercatorForward(lat, lon, zoomFrac)
            assertEquals("Forward X error at sample #$i (lat=$lat, lon=$lon, z=$zoomFrac)", oracleTx, actualTx, 1e-8)
            assertEquals("Forward Y error at sample #$i (lat=$lat, lon=$lon, z=$zoomFrac)", oracleTy, actualTy, 1e-8)

            // 2. Independently invert TileCoordMath output back to WGS84 and require < 1e-6 deg precision
            val (invLat, invLon) = oracleMercatorInverse(actualTx, actualTy, zoomFrac)
            assertEquals("Inverse round-trip lat error > 1e-6 deg at sample #$i", lat, invLat, 1e-6)
            val lonErr = abs(oracleShortestDeltaDeg(lon, invLon))
            assertTrue("Inverse round-trip lon error=$lonErr deg > 1e-6 deg at sample #$i", lonErr < 1e-6)

            // 3. Integer tile coordinate and TMS involution consistency
            val key = TileCoordMath.latLonToTile(lat, lon, zoomInt)
            val (intTx, intTy) = oracleMercatorForward(lat, lon, zoomInt.toDouble())
            val maxIdx = (1 shl zoomInt) - 1
            assertEquals(zoomInt, key.z)
            assertEquals(floor(intTx).toInt().coerceIn(0, maxIdx), key.x)
            assertEquals(floor(intTy).toInt().coerceIn(0, maxIdx), key.y)
            val tmsY = TileCoordMath.osmYToTmsY(zoomInt, key.y)
            assertEquals(maxIdx - key.y, tmsY)
            assertEquals(key.y, TileCoordMath.osmYToTmsY(zoomInt, tmsY))
        }
    }

    @Test
    fun epsg3857PoleClampingLonWrappingAndKemerovoAnchorMatchFirstPrinciples() {
        // Web Mercator maximum latitude is exact atan(sinh(pi)) = 85.0511287798066°
        val exactMercatorLimitDeg = Math.toDegrees(atan(sinh(PI)))
        assertEquals(exactMercatorLimitDeg, TileCoordMath.clampLat(90.0), 1e-7)
        assertEquals(-exactMercatorLimitDeg, TileCoordMath.clampLat(-90.0), 1e-7)
        assertEquals(55.354968, TileCoordMath.clampLat(55.354968), 1e-12)

        // Longitude wrapping into [-180, 180)
        assertEquals(-180.0, TileCoordMath.wrapLon(180.0), 1e-9)
        assertEquals(-180.0, TileCoordMath.wrapLon(-180.0), 1e-9)
        assertEquals(-180.0, TileCoordMath.wrapLon(540.0), 1e-9)
        assertEquals(-180.0, TileCoordMath.wrapLon(-540.0), 1e-9)
        assertEquals(-179.0, TileCoordMath.wrapLon(181.0), 1e-9)
        assertEquals(179.0, TileCoordMath.wrapLon(-181.0), 1e-9)
        assertEquals(0.0, TileCoordMath.wrapLon(720.0), 1e-9)

        // Independent check for Kemerovo at z=11 and origin (0,0) at z=1
        val (kemTx, kemTy) = oracleMercatorForward(KEM_LAT, KEM_LON, 11.0)
        val kemTile = TileCoordMath.latLonToTile(KEM_LAT, KEM_LON, 11)
        assertEquals(TileKey(11, floor(kemTx).toInt(), floor(kemTy).toInt()), kemTile)
        assertEquals(TileKey(11, 1513, 644), kemTile)

        val origin = TileCoordMath.latLonToTileDouble(0.0, 0.0, 1.0)
        assertEquals(1.0, origin.first, 1e-12)
        assertEquals(1.0, origin.second, 1e-12)

        // wrapTileX modulo invariants across zooms
        for (z in 0..16) {
            val count = 1 shl z
            assertEquals(count - 1, TileCoordMath.wrapTileX(z, -1))
            assertEquals(0, TileCoordMath.wrapTileX(z, count))
            assertEquals(0, TileCoordMath.wrapTileX(z, -count))
            assertEquals(count - 1, TileCoordMath.wrapTileX(z, -1 - 3 * count))
        }
    }

    @Test
    fun haversineMatchesIndependentLawOfCosinesVincentyAndWgs84Ellipsoid() {
        // 1. Siberian intercity routes cross-checked against 3 independent formulas
        val kemToNsk = TileCoordMath.haversineMeters(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        val kemToNskCos = oracleSphericalLawOfCosinesMeters(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        val kemToNskVinc = oracleSphericalVincentyMeters(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        val kemToNskWgs84 = oracleWgs84VincentyMeters(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        assertEquals("Haversine vs Law-of-Cosines (Kemerovo->Novosibirsk)", kemToNskCos, kemToNsk, 0.5)
        assertEquals("Haversine vs Spherical Vincenty (Kemerovo->Novosibirsk)", kemToNskVinc, kemToNsk, 0.01)
        assertTrue(
            "Expected Kemerovo->Novosibirsk ~204 km (WGS84=${kemToNskWgs84 / 1000.0} km), got ${kemToNsk / 1000.0} km",
            abs(kemToNsk - kemToNskWgs84) / kemToNskWgs84 < 0.005 && kemToNsk in 203_000.0..205_000.0
        )

        val kemToTomsk = TileCoordMath.haversineMeters(KEM_LAT, KEM_LON, TOMSK_LAT, TOMSK_LON)
        val kemToTomskCos = oracleSphericalLawOfCosinesMeters(KEM_LAT, KEM_LON, TOMSK_LAT, TOMSK_LON)
        val kemToTomskVinc = oracleSphericalVincentyMeters(KEM_LAT, KEM_LON, TOMSK_LAT, TOMSK_LON)
        val kemToTomskWgs84 = oracleWgs84VincentyMeters(KEM_LAT, KEM_LON, TOMSK_LAT, TOMSK_LON)
        assertEquals("Haversine vs Law-of-Cosines (Kemerovo->Tomsk)", kemToTomskCos, kemToTomsk, 0.5)
        assertEquals("Haversine vs Spherical Vincenty (Kemerovo->Tomsk)", kemToTomskVinc, kemToTomsk, 0.01)
        assertTrue(
            "Expected Kemerovo->Tomsk ~145 km (WGS84=${kemToTomskWgs84 / 1000.0} km), got ${kemToTomsk / 1000.0} km",
            abs(kemToTomsk - kemToTomskWgs84) / kemToTomskWgs84 < 0.005 && kemToTomsk in 143_500.0..146_000.0
        )

        // 2. Antipodal, quarter-equator, antimeridian, zero-distance, and 10m micro-displacements
        val halfCirc = PI * MEAN_EARTH_RADIUS_M
        assertEquals(0.0, TileCoordMath.haversineMeters(KEM_LAT, KEM_LON, KEM_LAT, KEM_LON), 1e-9)
        assertEquals(halfCirc, TileCoordMath.haversineMeters(0.0, 0.0, 0.0, 180.0), 1e-3)
        assertEquals(halfCirc, TileCoordMath.haversineMeters(90.0, 0.0, -90.0, 0.0), 1e-3)
        assertEquals(halfCirc, TileCoordMath.haversineMeters(KEM_LAT, KEM_LON, -KEM_LAT, KEM_LON - 180.0), 1e-2)
        assertEquals(halfCirc * 0.5, TileCoordMath.haversineMeters(0.0, 0.0, 0.0, 90.0), 1e-3)

        // Antimeridian 179.99° <-> -179.99° = 0.02° longitudinal arc
        val antiEqExpected = MEAN_EARTH_RADIUS_M * Math.toRadians(0.02)
        val antiEqActual = TileCoordMath.haversineMeters(0.0, 179.99, 0.0, -179.99)
        assertEquals("Equatorial antimeridian crossing", antiEqExpected, antiEqActual, 0.05)
        assertEquals(oracleSphericalVincentyMeters(0.0, 179.99, 0.0, -179.99), antiEqActual, 0.01)

        val antiHighActual = TileCoordMath.haversineMeters(65.0, 179.99, 65.0, -179.99)
        assertEquals(oracleSphericalVincentyMeters(65.0, 179.99, 65.0, -179.99), antiHighActual, 0.01)

        // Exact 10-meter short displacement (meridional & zonal at 55.35°N)
        val dLat10m = Math.toDegrees(10.0 / MEAN_EARTH_RADIUS_M)
        val dLon10m = Math.toDegrees(10.0 / (MEAN_EARTH_RADIUS_M * cos(Math.toRadians(KEM_LAT))))
        assertEquals(10.0, TileCoordMath.haversineMeters(KEM_LAT, KEM_LON, KEM_LAT + dLat10m, KEM_LON), 1e-3)
        assertEquals(10.0, TileCoordMath.haversineMeters(KEM_LAT, KEM_LON, KEM_LAT, KEM_LON + dLon10m), 1e-3)

        // 3. Random metric-space axioms (symmetry, non-negativity, triangle inequality, Vincenty/Law-of-Cosines agreement)
        val rng = Random(20261128)
        for (i in 0 until 500) {
            val latA = rng.nextDouble(-89.0, 89.0)
            val lonA = rng.nextDouble(-180.0, 180.0)
            val latB = rng.nextDouble(-89.0, 89.0)
            val lonB = rng.nextDouble(-180.0, 180.0)
            val latC = rng.nextDouble(-89.0, 89.0)
            val lonC = rng.nextDouble(-180.0, 180.0)

            val dAB = TileCoordMath.haversineMeters(latA, lonA, latB, lonB)
            val dBA = TileCoordMath.haversineMeters(latB, lonB, latA, lonA)
            val dBC = TileCoordMath.haversineMeters(latB, lonB, latC, lonC)
            val dAC = TileCoordMath.haversineMeters(latA, lonA, latC, lonC)
            val vincAB = oracleSphericalVincentyMeters(latA, lonA, latB, lonB)

            assertTrue("Distance must be finite and >= 0 at #$i", dAB.isFinite() && dAB >= 0.0)
            assertEquals("Symmetry violation at #$i", dAB, dBA, 1e-6)
            assertEquals("Haversine vs spherical Vincenty mismatch at #$i", vincAB, dAB, 0.05)
            if (dAB > 5_000.0 && dAB < halfCirc - 5_000.0) {
                val cosAB = oracleSphericalLawOfCosinesMeters(latA, lonA, latB, lonB)
                assertEquals("Haversine vs Law-of-Cosines mismatch at #$i", cosAB, dAB, 1.0)
            }
            assertTrue("Triangle inequality violated at #$i: $dAC > $dAB + $dBC", dAC <= dAB + dBC + 1e-3)
        }
    }

    @Test
    fun bearingAndShortestAngleDeltaOracleCoversAllQuadrantsSeamsAndMultiTurnUnwrapping() {
        // 1. Exact quadrant seams & wrap boundaries
        assertEquals(1.0, AngleUnwrapper.shortestSignedDelta(359.5, 0.5), 1e-9)
        assertEquals(-1.0, AngleUnwrapper.shortestSignedDelta(0.5, 359.5), 1e-9)
        assertEquals(180.0, AngleUnwrapper.shortestSignedDelta(0.0, 180.0), 1e-9)
        assertEquals(180.0, AngleUnwrapper.shortestSignedDelta(180.0, 0.0), 1e-9)
        assertEquals(180.0, AngleUnwrapper.shortestSignedDelta(0.0, -180.0), 1e-9)
        assertEquals(-179.0, AngleUnwrapper.shortestSignedDelta(10.0, 191.0), 1e-9)
        assertEquals(179.0, AngleUnwrapper.shortestSignedDelta(191.0, 10.0), 1e-9)

        // 2. All 4 quadrants verified via independent initial great-circle bearing & unit-circle delta oracle
        val quadrantOffsets = listOf(
            0.05 to 0.08,    // Q1 NE (0..90)
            -0.05 to 0.08,   // Q2 SE (90..180)
            -0.05 to -0.08,  // Q3 SW (180..270)
            0.05 to -0.08    // Q4 NW (270..360)
        )
        val bearings = quadrantOffsets.map { (dLat, dLon) ->
            oracleInitialBearingDeg(KEM_LAT, KEM_LON, KEM_LAT + dLat, KEM_LON + dLon)
        }
        assertTrue(bearings[0] in 0.0..90.0)
        assertTrue(bearings[1] in 90.0..180.0)
        assertTrue(bearings[2] in 180.0..270.0)
        assertTrue(bearings[3] in 270.0..360.0)

        for (from in bearings) {
            for (to in bearings) {
                val expected = oracleShortestDeltaDeg(from, to)
                assertEquals("Delta $from -> $to", expected, AngleUnwrapper.shortestSignedDelta(from, to), 1e-9)
            }
        }

        // 3. Multi-turn unwrapping: +1080° (3 full CW turns) and -1080° (3 full CCW turns) in 30° steps
        val u = AngleUnwrapper()
        u.reset(0.0)
        for (step in 1..36) {
            val raw = (step * 30.0) % 360.0
            assertEquals("CW step $step", step * 30.0, u.update(raw), 1e-9)
        }
        assertEquals(1080.0, u.continuousDegrees, 1e-9)
        for (step in 1..72) {
            val expected = 1080.0 - step * 30.0
            val raw = ((expected % 360.0) + 360.0) % 360.0
            assertEquals("CCW step $step", expected, u.update(raw), 1e-9)
        }
        assertEquals(-1080.0, u.continuousDegrees, 1e-9)

        // 4. Random 500-pair shortest-delta cross-check with multi-turn inputs [-1080, +1080]
        val rng = Random(20261128)
        for (i in 0 until 500) {
            val a = rng.nextDouble(-1080.0, 1080.0)
            val b = rng.nextDouble(-1080.0, 1080.0)
            val actual = AngleUnwrapper.shortestSignedDelta(a, b)
            val expected = oracleShortestDeltaDeg(a, b)
            assertTrue("Delta must lie in (-180, 180], got $actual", actual > -180.0 && actual <= 180.0)
            assertEquals("Random delta mismatch #$i ($a -> $b)", expected, actual, 1e-9)
        }
    }

    @Test
    fun angleUnwrapperAndBearingEmaFilterNanInfAndSubnormalFuzzing() {
        // Non-finite inputs must never poison state
        assertEquals(0.0, AngleUnwrapper(Double.NaN).continuousDegrees, 1e-12)
        assertEquals(0.0, AngleUnwrapper(Double.POSITIVE_INFINITY).continuousDegrees, 1e-12)
        assertEquals(0.0, AngleUnwrapper(Double.NEGATIVE_INFINITY).continuousDegrees, 1e-12)

        val u = AngleUnwrapper()
        u.reset(-30.0)
        assertEquals(330.0, u.continuousDegrees, 1e-9)
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            u.reset(bad)
            assertEquals(330.0, u.continuousDegrees, 1e-9)
            assertEquals(330.0, u.update(bad), 1e-9)
            assertEquals(0.0, AngleUnwrapper.normalizeAngle360(bad), 1e-12)
            assertEquals(0.0, AngleUnwrapper.shortestSignedDelta(bad, 45.0), 1e-12)
            assertEquals(0.0, AngleUnwrapper.shortestSignedDelta(45.0, bad), 1e-12)
        }

        // Strict [0.0, 360.0) postcondition under subnormals and tiny negatives (catches -Double.MIN_VALUE + 360.0 == 360.0!)
        val edgeAngles = listOf(
            0.0, -0.0, Double.MIN_VALUE, -Double.MIN_VALUE,
            1e-15, -1e-15, -1e-12, -1.0, -360.0, -720.0, -1080.0,
            359.999999, 360.0, 720.0, 1080.0
        )
        for (deg in edgeAngles) {
            val norm = AngleUnwrapper.normalizeAngle360(deg)
            assertTrue(
                "normalizeAngle360($deg) = $norm must be finite and strictly in [0.0, 360.0)",
                norm.isFinite() && norm >= 0.0 && norm < 360.0
            )
        }

        // BearingEmaFilter closed-form exponential convergence & deadband immunity
        val alpha = 0.25
        val filter = BearingEmaFilter(alpha = alpha, minSpeedKmh = 3.0)
        assertEquals(350.0, filter.update(350.0, 25.0), 1e-9)
        // Below deadband (< 3.0 km/h) or invalid bearing/speed freezes heading
        assertEquals(350.0, filter.update(120.0, 0.0), 1e-9)
        assertEquals(350.0, filter.update(120.0, 2.999), 1e-9)
        assertEquals(350.0, filter.update(Double.NaN, 50.0), 1e-9)
        assertEquals(350.0, filter.update(90.0, Double.NaN), 1e-9)
        assertEquals(350.0, filter.update(90.0, Double.POSITIVE_INFINITY), 1e-9)
        assertEquals(350.0, filter.update(90.0, Double.NEGATIVE_INFINITY), 1e-9)
        assertEquals(350.0, filter.update(90.0, 50.0, hasBearing = false), 1e-9)

        // Exact closed-form convergence across 0°/360° seam: 350° -> 30° (initial delta = +40°)
        // After k steps at constant target, remaining error = 40 * (1 - alpha)^k
        val target = 30.0
        for (k in 1..20) {
            val actual = filter.update(target, 3.0) // exact minSpeedKmh must update
            val expectedRemaining = 40.0 * (1.0 - alpha).pow(k)
            val actualRemaining = oracleShortestDeltaDeg(actual, target)
            assertEquals("EMA step $k closed-form convergence", expectedRemaining, actualRemaining, 1e-9)
        }

        // Reverse wrap across 0°: 0° -> 340° (delta=-20°, step=-5° -> 355°)
        filter.reset(0.0)
        assertEquals(355.0, filter.update(340.0, 40.0), 1e-9)
        filter.reset(Double.NaN)
        assertEquals(355.0, filter.currentBearingDeg, 1e-9)
    }

    @Test
    fun russianCompassMatchesIndependentOctantPartitionAcrossMultiTurnRange() {
        val labels = arrayOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")
        // Verify exact sector edges & interiors across -720°..+720°
        for (degInt in -720..720) {
            for (offset in doubleArrayOf(0.0, 0.49, 0.5, 0.51)) {
                val deg = degInt + offset
                val norm = ((deg % 360.0) + 360.0) % 360.0
                val expectedIdx = floor(((norm + 22.5) % 360.0) / 45.0).toInt()
                assertEquals("Heading $deg° mismatch", labels[expectedIdx], TileCoordMath.headingToRussianCompass(deg))
            }
        }
        assertEquals("С", TileCoordMath.headingToRussianCompass(Double.NaN))
        assertEquals("С", TileCoordMath.headingToRussianCompass(Double.POSITIVE_INFINITY))
    }

    @Test
    fun frustumCullerPerspectiveInverseBoundsMonotonicityAndTileBudgetOracle() {
        val zoom = 16
        val (centerTx, centerTy) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, zoom.toDouble())
        val carTile = TileCoordMath.latLonToTile(KEM_LAT, KEM_LON, zoom)

        // 1. Forward/Inverse 3D perspective camera consistency across tilt & bearing grid
        val tilts = listOf(0f, 15f, 30f, 44f, 60f)
        val bearings = listOf(0f, 37f, 90f, 135f, 180f, 215f, 270f, 315f)
        for (tilt in tilts) {
            for (bearing in bearings) {
                val w = 1280f
                val h = 720f
                val ax = w * 0.50f
                val ay = h * 0.65f
                val quad = MapFrustumCuller.projectScreenCornersToMapPlane(w, h, ax, ay, tilt, bearing)
                assertTrue("Projected quad must be finite for tilt=$tilt bearing=$bearing", quad.all { it.isFinite() })

                val expectedScreen = arrayOf(0.0 to 0.0, w.toDouble() to 0.0, w.toDouble() to h.toDouble(), 0.0 to h.toDouble())
                for (c in 0..3) {
                    val (reprojX, reprojY) = oracleForwardCameraProject(
                        mx = quad[c * 2].toDouble(),
                        my = quad[c * 2 + 1].toDouble(),
                        anchorX = ax.toDouble(),
                        anchorY = ay.toDouble(),
                        tiltDeg = tilt.toDouble(),
                        bearingDeg = bearing.toDouble()
                    )
                    assertEquals("Corner $c X forward/inverse mismatch (tilt=$tilt, bearing=$bearing)", expectedScreen[c].first, reprojX, 0.05)
                    assertEquals("Corner $c Y forward/inverse mismatch (tilt=$tilt, bearing=$bearing)", expectedScreen[c].second, reprojY, 0.05)
                }
            }
        }

        // 2. Tile budget (<= 36 tiles) & car-tile containment + monotone coverage on viewport expansion
        val tilePx213 = 256f * (213f / 160f)
        for (bearing in bearings) {
            val smallQuad = MapFrustumCuller.projectScreenCornersToMapPlane(640f, 400f, 320f, 260f, 44f, bearing)
            val fullQuad = MapFrustumCuller.projectScreenCornersToMapPlane(1280f, 720f, 640f, 468f, 44f, bearing)

            val smallBounds = MapFrustumCuller.computeVisibleBounds(smallQuad, 320f, 260f, centerTx, centerTy, tilePx213, zoom)
            val fullBounds = MapFrustumCuller.computeVisibleBounds(fullQuad, 640f, 468f, centerTx, centerTy, tilePx213, zoom)

            assertTrue("Larger viewport must cover >= smaller viewport minTx", fullBounds.minTx <= smallBounds.minTx)
            assertTrue("Larger viewport must cover >= smaller viewport maxTx", fullBounds.maxTx >= smallBounds.maxTx)
            assertTrue("Larger viewport must cover >= smaller viewport minTy", fullBounds.minTy <= smallBounds.minTy)
            assertTrue("Larger viewport must cover >= smaller viewport maxTy", fullBounds.maxTy >= smallBounds.maxTy)

            var drawnCount = 0
            var containsCar = false
            for (ty in fullBounds.minTy..fullBounds.maxTy) {
                val top = 468f + ((ty - centerTy) * tilePx213).toFloat()
                for (tx in fullBounds.minTx..fullBounds.maxTx) {
                    val left = 640f + ((tx - centerTx) * tilePx213).toFloat()
                    if (MapFrustumCuller.tileIntersectsQuad(left, top, left + tilePx213, top + tilePx213, fullQuad)) {
                        drawnCount++
                        if (tx == carTile.x && ty == carTile.y) containsCar = true
                    }
                }
            }
            assertTrue("Bearing $bearing must contain car tile", containsCar)
            assertTrue("Bearing $bearing drew $drawnCount tiles (expected 1..36)", drawnCount in 1..36)
        }

        // 3. SAT separation oracle on rotated diamond + fail-open on invalid quads + clamp/fallback bounds
        val diamond = floatArrayOf(100f, 0f, 200f, 100f, 100f, 200f, 0f, 100f)
        // AABB corners strictly outside |x-100| + |y-100| <= 100 must be separated by SAT
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 40f, 40f, diamond))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(160f, 160f, 200f, 200f, diamond))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(160f, 0f, 200f, 40f, diamond))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 160f, 40f, 200f, diamond))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(90f, 90f, 110f, 110f, diamond))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 45f, 55f, 55f, diamond))
        // Reversed winding order must give identical SAT result
        val reversedDiamond = floatArrayOf(0f, 100f, 100f, 200f, 200f, 100f, 100f, 0f)
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 40f, 40f, reversedDiamond))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 45f, 55f, 55f, reversedDiamond))

        // Invalid/non-finite quads fail open
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, 10f, FloatArray(4)))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(999f, 999f, 1010f, 1010f, diamond.copyOf().apply { this[3] = Float.NaN }))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(999f, 999f, 1010f, 1010f, diamond.copyOf().apply { this[0] = Float.POSITIVE_INFINITY }))

        // Fallback & maxHalfSpanTiles & zoom-Y clamping & extreme tilt finiteness
        val fallback = MapFrustumCuller.computeVisibleBounds(FloatArray(0), 640f, 468f, centerTx, centerTy, 256f, zoom)
        assertEquals(4, fallback.maxTx - fallback.minTx)
        assertEquals(4, fallback.maxTy - fallback.minTy)

        val hugeQuad = floatArrayOf(-50_000f, -50_000f, 50_000f, -50_000f, 50_000f, 50_000f, -50_000f, 50_000f)
        val clamped = MapFrustumCuller.computeVisibleBounds(hugeQuad, 640f, 360f, 50.5, 1.5, 256f, 10, maxHalfSpanTiles = 3)
        assertEquals(47, clamped.minTx)
        assertEquals(53, clamped.maxTx)
        assertEquals(0, clamped.minTy)
        assertEquals(4, clamped.maxTy)

        val extreme = MapFrustumCuller.projectScreenCornersToMapPlane(1280f, 720f, 640f, 680f, 89f, 45f, cameraLocationZ = -1f)
        assertTrue(extreme.all { it.isFinite() })
    }

    @Test
    fun tileAncestorMathSatisfiesExactQuadtreePartitionAndNestedContainment() {
        val z18Tile = TileCoordMath.latLonToTile(KEM_LAT, KEM_LON, 18)
        assertNull(TileAncestorMath.ancestorKeyForStep(z18Tile, step = 0))
        assertNull(TileAncestorMath.ancestorKeyForStep(z18Tile, step = -1))
        assertNull(TileAncestorMath.ancestorKeyForStep(z18Tile, step = 13)) // z5 < MIN_ANCESTOR_ZOOM (6)
        assertNull(TileAncestorMath.computeCropSpec(z18Tile, step = 0))

        // Every step 1..12 matches independent geographic projection at z = 18 - step and yields valid non-degenerate crops
        for (step in 1..12) {
            val spec = TileAncestorMath.computeCropSpec(z18Tile, step = step, tileW = 256, tileH = 256)
            assertNotNull("Expected valid crop spec at step=$step", spec)
            spec!!
            val expectedKey = TileCoordMath.latLonToTile(KEM_LAT, KEM_LON, 18 - step)
            assertEquals("Ancestor key mismatch at step=$step", expectedKey, spec.ancestorKey)
            assertTrue("Non-degenerate X crop at step=$step", spec.left in 0 until spec.right && spec.right <= 256)
            assertTrue("Non-degenerate Y crop at step=$step", spec.top in 0 until spec.bottom && spec.bottom <= 256)
        }

        // Complete exact 4^step pixel partition oracle for step = 1, 2, 3 on 256x256 tile
        val ancestor = TileKey(z = 8, x = 10, y = 20)
        for (step in 1..3) {
            val scale = 1 shl step
            val subPx = 256 / scale
            var coveredPixels = 0
            for (dx in 0 until scale) {
                for (dy in 0 until scale) {
                    val child = TileKey(8 + step, (ancestor.x shl step) + dx, (ancestor.y shl step) + dy)
                    val crop = TileAncestorMath.computeCropSpec(child, step = step, tileW = 256, tileH = 256)!!
                    assertEquals(ancestor, crop.ancestorKey)
                    assertEquals(dx * subPx, crop.left)
                    assertEquals(dy * subPx, crop.top)
                    assertEquals((dx + 1) * subPx, crop.right)
                    assertEquals((dy + 1) * subPx, crop.bottom)
                    coveredPixels += (crop.right - crop.left) * (crop.bottom - crop.top)
                }
            }
            assertEquals("4^$step sub-tiles must partition 256x256 exactly", 256 * 256, coveredPixels)
        }

        // Deep step=12 max sub-tile corner (4095, 4095) stays strictly inside [0, 256] and non-degenerate
        val deepCorner = TileAncestorMath.computeCropSpec(TileKey(18, 4095, 4095), step = 12, tileW = 256, tileH = 256)!!
        assertEquals(TileKey(6, 0, 0), deepCorner.ancestorKey)
        assertTrue(deepCorner.left in 0 until deepCorner.right && deepCorner.right <= 256)
        assertTrue(deepCorner.top in 0 until deepCorner.bottom && deepCorner.bottom <= 256)
    }

    @Test
    fun adversarialWrapLonSubUlpClampLatNanExtremeZoomAndAngleEdgeCases() {
        // wrapLon(Math.nextDown(-180.0)) must stay strictly inside [-180.0, 180.0)
        val wrappedNextDown = TileCoordMath.wrapLon(Math.nextDown(-180.0))
        assertTrue("wrapLon(nextDown(-180)) = $wrappedNextDown escaped [-180, 180)", wrappedNextDown >= -180.0 && wrappedNextDown < 180.0)
        assertEquals(-180.0, wrappedNextDown, 0.0)

        // clampLat(NaN) & wrapLon(NaN / ±Inf) return finite 0.0 while clampLat(±Inf) keeps ±MAX_LAT
        assertEquals(0.0, TileCoordMath.clampLat(Double.NaN), 0.0)
        assertEquals(85.05112878, TileCoordMath.clampLat(Double.POSITIVE_INFINITY), 1e-12)
        assertEquals(-85.05112878, TileCoordMath.clampLat(Double.NEGATIVE_INFINITY), 1e-12)
        assertEquals(0.0, TileCoordMath.wrapLon(Double.NaN), 0.0)
        assertEquals(0.0, TileCoordMath.wrapLon(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(0.0, TileCoordMath.wrapLon(Double.NEGATIVE_INFINITY), 0.0)

        // wrapTileX / latLonToTile / osmYToTmsY clamp out-of-range zooms to [0, 30]
        assertEquals((1 shl 30) - 1, TileCoordMath.wrapTileX(31, -1))
        assertEquals((1 shl 30) - 1, TileCoordMath.wrapTileX(32, -1))
        assertEquals(0, TileCoordMath.wrapTileX(-1, 5))
        assertEquals(0, TileCoordMath.latLonToTile(KEM_LAT, KEM_LON, -5).z)
        assertEquals(30, TileCoordMath.latLonToTile(KEM_LAT, KEM_LON, 35).z)
        assertEquals(0, TileCoordMath.osmYToTmsY(-1, 0))
        assertEquals((1 shl 30) - 1, TileCoordMath.osmYToTmsY(31, 0))

        // AngleUnwrapper.shortestSignedDelta huge-magnitude finiteness & +0.0 canonical bits
        val hugeDelta = AngleUnwrapper.shortestSignedDelta(-1e308, 1e308)
        assertTrue("Expected finite delta in (-180, 180], got $hugeDelta", hugeDelta.isFinite() && hugeDelta > -180.0 && hugeDelta <= 180.0)
        assertEquals(0L, AngleUnwrapper.shortestSignedDelta(0.0, -360.0).toRawBits())

        // BearingEmaFilter sanitizes non-finite alpha & minSpeedKmh to safe defaults (0.20, 3.0)
        val nanFilter = BearingEmaFilter(Double.NaN, Double.NaN)
        assertEquals(0.0, nanFilter.update(100.0, speedKmh = 2.0), 1e-9)
        assertEquals(100.0, nanFilter.update(100.0, speedKmh = 10.0), 1e-9)
        assertEquals(110.0, nanFilter.update(150.0, speedKmh = 10.0), 1e-9)
    }
}
