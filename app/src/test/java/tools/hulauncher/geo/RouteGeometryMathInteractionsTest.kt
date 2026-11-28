package tools.hulauncher.geo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.TileCoordMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong

class RouteGeometryMathInteractionsTest {

    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
        private const val NSK_LAT = 55.008353
        private const val NSK_LON = 82.935733
        private const val METERS_PER_DEG_LAT = 111_194.9266
    }

    /** Independent reference Google Polyline5 encoder for round-trip verification. */
    private fun referenceEncodePolyline5(coordsLatLon: DoubleArray): String {
        val sb = StringBuilder()
        var prevLatE5 = 0L
        var prevLonE5 = 0L
        var i = 0
        while (i + 1 < coordsLatLon.size) {
            val latE5 = (coordsLatLon[i] * 1e5).roundToLong()
            val lonE5 = (coordsLatLon[i + 1] * 1e5).roundToLong()
            encodeSignedChunk(latE5 - prevLatE5, sb)
            encodeSignedChunk(lonE5 - prevLonE5, sb)
            prevLatE5 = latE5
            prevLonE5 = lonE5
            i += 2
        }
        return sb.toString()
    }

    private fun encodeSignedChunk(delta: Long, sb: StringBuilder) {
        var v = if (delta < 0L) (delta shl 1).inv() else (delta shl 1)
        while (v >= 0x20L) {
            sb.append(((0x20L or (v and 0x1FL)) + 63L).toInt().toChar())
            v = v ushr 5
        }
        sb.append((v + 63L).toInt().toChar())
    }

    // -------------------------------------------------------------------------
    // Group 1: RouteGeometryMath.decodePolyline5 (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun decodePolyline5_nominalGoogleCanonicalVectorAndReferenceEncoderRoundTrip() {
        // Canonical Google Encoded Polyline Algorithm reference example
        val canonical = RouteGeometryMath.decodePolyline5("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        assertEquals(6, canonical.size)
        assertEquals(38.5, canonical[0], 1e-5)
        assertEquals(-120.2, canonical[1], 1e-5)
        assertEquals(40.7, canonical[2], 1e-5)
        assertEquals(-120.95, canonical[3], 1e-5)
        assertEquals(43.252, canonical[4], 1e-5)
        assertEquals(-126.453, canonical[5], 1e-5)

        // Independent round-trip on Kemerovo -> Tomsk -> Novosibirsk polyline
        val siberianRoute = doubleArrayOf(
            55.35497, 86.08731,
            55.82114, 85.41205,
            56.48464, 84.94765,
            55.00835, 82.93573
        )
        val encoded = referenceEncodePolyline5(siberianRoute)
        val decoded = RouteGeometryMath.decodePolyline5(encoded)
        assertEquals(siberianRoute.size, decoded.size)
        for (i in siberianRoute.indices) {
            assertEquals("Mismatch at index $i", siberianRoute[i], decoded[i], 1e-5)
        }
    }

    @Test
    fun decodePolyline5_exactMaxPointsCapAndNegativeDeltaPrecision() {
        // Alternating positive/negative micro-deltas across equator & prime meridian
        val zigzag = doubleArrayOf(
            0.00001, -0.00001,
            -0.00002, 0.00003,
            -33.86882, 151.20929,
            -54.80191, -68.30300,
            89.99999, -179.99999
        )
        val encoded = referenceEncodePolyline5(zigzag)
        val full = RouteGeometryMath.decodePolyline5(encoded)
        assertEquals(zigzag.size, full.size)
        for (i in zigzag.indices) {
            assertEquals(zigzag[i], full[i], 1e-5)
        }

        // Exact maxPoints truncation caps output cleanly without failing
        val capped3 = RouteGeometryMath.decodePolyline5(encoded, maxPoints = 3)
        assertEquals(6, capped3.size)
        for (i in 0 until 6) {
            assertEquals(zigzag[i], capped3[i], 1e-5)
        }
        val capped1 = RouteGeometryMath.decodePolyline5(encoded, maxPoints = 1)
        assertEquals(2, capped1.size)
        assertEquals(0.00001, capped1[0], 1e-5)
        assertEquals(-0.00001, capped1[1], 1e-5)
    }

    @Test
    fun decodePolyline5_emptyZeroCapTruncatedCorruptOverflowAndOutOfRangeRejected() {
        assertEquals(0, RouteGeometryMath.decodePolyline5("").size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("_p~iF~ps|U", maxPoints = 0).size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("_p~iF~ps|U", maxPoints = -5).size)

        // Truncated mid-latitude and missing longitude
        assertEquals(0, RouteGeometryMath.decodePolyline5("_p~i").size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("_p~iF").size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("_p~iF~ps|").size)

        // Out-of-ASCII range bytes (< 63 or > 126)
        assertEquals(0, RouteGeometryMath.decodePolyline5(" _p~iF~ps|U").size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("_p~iF\u007F~ps|U").size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("Привет").size)

        // Shift overflow (>= 35 bits -> 8 continuation chars '_' = 95 = 0x20 + 63)
        assertEquals(0, RouteGeometryMath.decodePolyline5("________A").size)

        // Out-of-range coordinates (lat = 95.0, lon = 10.0) and (lat = 10.0, lon = 185.0)
        assertEquals(0, RouteGeometryMath.decodePolyline5(referenceEncodePolyline5(doubleArrayOf(95.0, 10.0))).size)
        assertEquals(0, RouteGeometryMath.decodePolyline5(referenceEncodePolyline5(doubleArrayOf(10.0, 185.0))).size)
    }

    @Test
    fun decodePolyline5_denseMultiLegRouteTriggersBufferGrowthCleanly() {
        val pointCount = 120
        val coords = DoubleArray(pointCount * 2)
        for (i in 0 until pointCount) {
            coords[i * 2] = KEM_LAT + i * 0.00123
            coords[i * 2 + 1] = KEM_LON - i * 0.00087
        }
        val encoded = referenceEncodePolyline5(coords)
        val decoded = RouteGeometryMath.decodePolyline5(encoded)
        assertEquals(coords.size, decoded.size)
        for (i in coords.indices) {
            assertEquals("Dense point mismatch at $i", coords[i], decoded[i], 1e-5)
        }
    }

    @Test
    fun decodePolyline5_deterministicAcrossRepeatedCalls() {
        val encoded = "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
        val first = RouteGeometryMath.decodePolyline5(encoded)
        repeat(10) {
            assertArrayEquals(first, RouteGeometryMath.decodePolyline5(encoded), 0.0)
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: RouteGeometryMath.buildCumulativeDistancesMeters (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun buildCumulativeDistancesMeters_nominalKemerovoMultiLegMatchesIndependentHaversine() {
        val route = doubleArrayOf(
            55.354968, 86.087314,
            55.360000, 86.095000,
            55.370000, 86.110000,
            55.350000, 86.130000
        )
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(route)
        assertEquals(4, cum.size)
        assertEquals(0f, cum[0], 0f)

        var expected = 0.0
        for (i in 1 until 4) {
            expected += TileCoordMath.haversineMeters(
                route[(i - 1) * 2], route[(i - 1) * 2 + 1],
                route[i * 2], route[i * 2 + 1]
            )
            assertEquals("Cumulative leg $i mismatch", expected.toFloat(), cum[i], 0.5f)
        }
    }

    @Test
    fun buildCumulativeDistancesMeters_singlePointEmptyAndOddArrayBoundaries() {
        assertEquals(0, RouteGeometryMath.buildCumulativeDistancesMeters(DoubleArray(0)).size)
        assertEquals(0, RouteGeometryMath.buildCumulativeDistancesMeters(doubleArrayOf(55.35)).size)
        assertEquals(0, RouteGeometryMath.buildCumulativeDistancesMeters(doubleArrayOf(55.35, 86.08, 55.36)).size)

        val single = RouteGeometryMath.buildCumulativeDistancesMeters(doubleArrayOf(KEM_LAT, KEM_LON))
        assertEquals(1, single.size)
        assertEquals(0f, single[0], 0f)

        // Repeated identical vertices yield flat 0m legs
        val dup = RouteGeometryMath.buildCumulativeDistancesMeters(doubleArrayOf(KEM_LAT, KEM_LON, KEM_LAT, KEM_LON))
        assertEquals(2, dup.size)
        assertEquals(0f, dup[0], 0f)
        assertEquals(0f, dup[1], 0f)
    }

    @Test
    fun buildCumulativeDistancesMeters_nonFiniteVertexSkippedPreservingMonotonicity() {
        val route = doubleArrayOf(
            55.350, 86.080,
            55.360, 86.080,
            Double.NaN, 86.080,
            55.370, 86.080,
            55.380, 86.080
        )
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(route)
        assertEquals(5, cum.size)
        assertEquals(0f, cum[0], 0f)
        assertTrue(cum[1] > 1_000f)
        // Legs touching NaN contribute 0 rather than NaN
        assertEquals(cum[1], cum[2], 0f)
        assertEquals(cum[1], cum[3], 0f)
        assertTrue(cum[4] > cum[3] + 1_000f)
        for (i in 1 until cum.size) {
            assertTrue(cum[i].isFinite() && cum[i] >= cum[i - 1])
        }
    }

    @Test
    fun buildCumulativeDistancesMeters_closedLoopRouteAccumulatesFullPerimeter() {
        val dLat = 0.01
        val dLon = 0.015
        val loop = doubleArrayOf(
            KEM_LAT, KEM_LON,
            KEM_LAT + dLat, KEM_LON,
            KEM_LAT + dLat, KEM_LON + dLon,
            KEM_LAT, KEM_LON + dLon,
            KEM_LAT, KEM_LON
        )
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(loop)
        assertEquals(5, cum.size)
        for (i in 1 until cum.size) {
            assertTrue("Loop leg $i must strictly grow", cum[i] > cum[i - 1])
        }
        assertTrue("Closed loop total distance must be > 3.5 km", cum.last() > 3_500f)
    }

    @Test
    fun buildCumulativeDistancesMeters_deterministicAndNonDecreasing() {
        val route = RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON, segments = 24)
        val c1 = RouteGeometryMath.buildCumulativeDistancesMeters(route)
        val c2 = RouteGeometryMath.buildCumulativeDistancesMeters(route)
        assertArrayEquals(c1, c2, 0f)
        for (i in 1 until c1.size) {
            assertTrue(c1[i] >= c1[i - 1])
        }
    }

    // -------------------------------------------------------------------------
    // Group 3: RouteGeometryMath.snapToRoute (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun snapToRoute_nominalOnRouteProjectionAndPerpendicularFootAccuracy() {
        // Straight northbound 1 km segment along KEM_LON
        val endLat = KEM_LAT + 1_000.0 / METERS_PER_DEG_LAT
        val route = doubleArrayOf(KEM_LAT, KEM_LON, endLat, KEM_LON)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(route)

        // Point 20 m east of exact midpoint
        val midLat = (KEM_LAT + endLat) / 2.0
        val offsetLon = KEM_LON + 20.0 / (METERS_PER_DEG_LAT * cos(Math.toRadians(midLat)))
        val snap = RouteGeometryMath.snapToRoute(route, cum, midLat, offsetLon)
        assertNotNull(snap)
        assertEquals(0, snap!!.segmentIndex)
        assertEquals(midLat, snap.snappedLat, 1e-5)
        assertEquals(KEM_LON, snap.snappedLon, 1e-6)
        assertEquals(20.0, snap.distanceToRouteMeters, 0.5)
        assertEquals(500.0, snap.remainingMeters, 2.0)
        assertFalse(snap.isOffRoute)
    }

    @Test
    fun snapToRoute_exact60mOffRouteAnd45mArrivalBoundaries() {
        val endLat = KEM_LAT + 1_000.0 / METERS_PER_DEG_LAT
        val route = doubleArrayOf(KEM_LAT, KEM_LON, endLat, KEM_LON)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(route)
        val midLat = (KEM_LAT + endLat) / 2.0
        val mPerDegLon = METERS_PER_DEG_LAT * cos(Math.toRadians(midLat))

        // 59 m perpendicular -> on route (<= 60 m)
        val at59m = RouteGeometryMath.snapToRoute(route, cum, midLat, KEM_LON + 59.0 / mPerDegLon)
        assertNotNull(at59m)
        assertTrue(at59m!!.distanceToRouteMeters < RouteGeometryMath.OFF_ROUTE_THRESHOLD_METERS)
        assertFalse(at59m.isOffRoute)

        // 61 m perpendicular -> off route (> 60 m)
        val at61m = RouteGeometryMath.snapToRoute(route, cum, midLat, KEM_LON + 61.0 / mPerDegLon)
        assertNotNull(at61m)
        assertTrue(at61m!!.distanceToRouteMeters > RouteGeometryMath.OFF_ROUTE_THRESHOLD_METERS)
        assertTrue(at61m.isOffRoute)

        // Arrival radius boundary (45 m): 46 m remaining vs 44 m remaining
        val at46mRem = RouteGeometryMath.snapToRoute(route, cum, endLat - 46.0 / METERS_PER_DEG_LAT, KEM_LON)
        val at44mRem = RouteGeometryMath.snapToRoute(route, cum, endLat - 44.0 / METERS_PER_DEG_LAT, KEM_LON)
        assertNotNull(at46mRem)
        assertNotNull(at44mRem)
        assertTrue(at46mRem!!.remainingMeters > RouteGeometryMath.ARRIVAL_RADIUS_METERS)
        assertTrue(at44mRem!!.remainingMeters < RouteGeometryMath.ARRIVAL_RADIUS_METERS)
    }

    @Test
    fun snapToRoute_invalidQueryEmptyShortCumAndDegenerateSegmentImmunity() {
        val validRoute = doubleArrayOf(KEM_LAT, KEM_LON, KEM_LAT + 0.01, KEM_LON)
        val validCum = RouteGeometryMath.buildCumulativeDistancesMeters(validRoute)

        assertNull(RouteGeometryMath.snapToRoute(validRoute, validCum, Double.NaN, KEM_LON))
        assertNull(RouteGeometryMath.snapToRoute(validRoute, validCum, KEM_LAT, Double.POSITIVE_INFINITY))
        assertNull(RouteGeometryMath.snapToRoute(validRoute, validCum, 91.0, KEM_LON))
        assertNull(RouteGeometryMath.snapToRoute(validRoute, validCum, KEM_LAT, -181.0))

        assertNull(RouteGeometryMath.snapToRoute(DoubleArray(0), FloatArray(0), KEM_LAT, KEM_LON))
        assertNull(RouteGeometryMath.snapToRoute(doubleArrayOf(KEM_LAT, KEM_LON), floatArrayOf(0f), KEM_LAT, KEM_LON))
        assertNull(RouteGeometryMath.snapToRoute(doubleArrayOf(KEM_LAT, KEM_LON, KEM_LAT + 0.01), floatArrayOf(0f, 100f), KEM_LAT, KEM_LON))
        assertNull(RouteGeometryMath.snapToRoute(validRoute, floatArrayOf(0f), KEM_LAT, KEM_LON))

        // All segments non-finite -> null
        val nanRoute = doubleArrayOf(Double.NaN, KEM_LON, KEM_LAT + 0.01, KEM_LON)
        assertNull(RouteGeometryMath.snapToRoute(nanRoute, floatArrayOf(0f, 0f), KEM_LAT, KEM_LON))

        // Degenerate zero-length segment (A == B) snaps safely to A without NaN
        val degen = doubleArrayOf(KEM_LAT, KEM_LON, KEM_LAT, KEM_LON)
        val degenCum = RouteGeometryMath.buildCumulativeDistancesMeters(degen)
        val snapped = RouteGeometryMath.snapToRoute(degen, degenCum, KEM_LAT + 0.0001, KEM_LON)
        assertNotNull(snapped)
        assertEquals(KEM_LAT, snapped!!.snappedLat, 1e-9)
        assertEquals(KEM_LON, snapped.snappedLon, 1e-9)
        assertEquals(0.0, snapped.remainingMeters, 1e-6)
    }

    @Test
    fun snapToRoute_progressiveDrivingAlong10LegTurnRouteDecreasesRemainingMonotonically() {
        // 10-leg staircase route alternating north (200m) and east (200m)
        val coords = DoubleArray(11 * 2)
        var lat = KEM_LAT
        var lon = KEM_LON
        coords[0] = lat
        coords[1] = lon
        for (leg in 0 until 10) {
            if (leg % 2 == 0) {
                lat += 200.0 / METERS_PER_DEG_LAT
            } else {
                lon += 200.0 / (METERS_PER_DEG_LAT * cos(Math.toRadians(lat)))
            }
            coords[(leg + 1) * 2] = lat
            coords[(leg + 1) * 2 + 1] = lon
        }
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)

        var prevRemaining = Double.POSITIVE_INFINITY
        var prevSeg = -1
        for (leg in 0 until 10) {
            val midLat = (coords[leg * 2] + coords[(leg + 1) * 2]) / 2.0
            val midLon = (coords[leg * 2 + 1] + coords[(leg + 1) * 2 + 1]) / 2.0
            val snap = RouteGeometryMath.snapToRoute(coords, cum, midLat, midLon)
            assertNotNull("Expected snap on leg $leg", snap)
            assertEquals("Expected segmentIndex=$leg", leg, snap!!.segmentIndex)
            assertTrue("Segment must advance", snap.segmentIndex > prevSeg)
            assertTrue("Remaining distance must decrease on leg $leg", snap.remainingMeters < prevRemaining)
            assertFalse(snap.isOffRoute)
            assertTrue(snap.distanceToRouteMeters < 1.0)
            prevRemaining = snap.remainingMeters
            prevSeg = snap.segmentIndex
        }
        // Final destination has ~0 m remaining
        val destSnap = RouteGeometryMath.snapToRoute(coords, cum, coords[20], coords[21])
        assertNotNull(destSnap)
        assertEquals(0.0, destSnap!!.remainingMeters, 0.5)
    }

    @Test
    fun snapToRoute_offRouteExcursionThenReturnToRouteAndDeterminism() {
        val endLat = KEM_LAT + 2_000.0 / METERS_PER_DEG_LAT
        val route = doubleArrayOf(KEM_LAT, KEM_LON, endLat, KEM_LON)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(route)
        val mPerDegLon = METERS_PER_DEG_LAT * cos(Math.toRadians(KEM_LAT))

        val on1 = RouteGeometryMath.snapToRoute(route, cum, KEM_LAT + 400.0 / METERS_PER_DEG_LAT, KEM_LON)!!
        assertFalse(on1.isOffRoute)

        // Detour 150 m east -> off route
        val off = RouteGeometryMath.snapToRoute(route, cum, KEM_LAT + 800.0 / METERS_PER_DEG_LAT, KEM_LON + 150.0 / mPerDegLon)!!
        assertTrue(off.isOffRoute)
        assertEquals(150.0, off.distanceToRouteMeters, 2.0)

        // Return to route at 1_200 m -> back on route cleanly
        val back = RouteGeometryMath.snapToRoute(route, cum, KEM_LAT + 1_200.0 / METERS_PER_DEG_LAT, KEM_LON + 5.0 / mPerDegLon)!!
        assertFalse(back.isOffRoute)
        assertTrue(back.remainingMeters < on1.remainingMeters)

        // Deterministic repeat
        val repeatBack = RouteGeometryMath.snapToRoute(route, cum, KEM_LAT + 1_200.0 / METERS_PER_DEG_LAT, KEM_LON + 5.0 / mPerDegLon)!!
        assertEquals(back, repeatBack)
    }

    // -------------------------------------------------------------------------
    // Group 4: RouteGeometryMath.buildGreatCircleFallback (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun buildGreatCircleFallback_24SegmentKemerovoToNovosibirskArcAccuracy() {
        val arc = RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON, segments = 24)
        assertEquals(25 * 2, arc.size)

        val directMeters = TileCoordMath.haversineMeters(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(arc)
        assertEquals(25, cum.size)
        // Great-circle piecewise arc must match direct geodesic within 0.05%
        assertEquals(directMeters, cum.last().toDouble(), directMeters * 0.0005)

        // Each segment should have nearly uniform length (~directMeters / 24)
        val expectedLeg = directMeters / 24.0
        for (i in 1 until cum.size) {
            val leg = (cum[i] - cum[i - 1]).toDouble()
            assertEquals("Leg $i length deviation", expectedLeg, leg, expectedLeg * 0.02)
        }
    }

    @Test
    fun buildGreatCircleFallback_segmentsOneZeroNegativeAndIdenticalEndpoints() {
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON, segments = 0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON, segments = -4).size)

        val singleSeg = RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON, segments = 1)
        assertEquals(4, singleSeg.size)
        assertEquals(KEM_LAT, singleSeg[0], 0.0)
        assertEquals(KEM_LON, singleSeg[1], 0.0)
        assertEquals(NSK_LAT, singleSeg[2], 0.0)
        assertEquals(NSK_LON, singleSeg[3], 0.0)

        // Identical endpoints take sinOmega <= 1e-9 linear fallback safely
        val identical = RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, KEM_LAT, KEM_LON, segments = 6)
        assertEquals(14, identical.size)
        for (i in 0..6) {
            assertEquals(KEM_LAT, identical[i * 2], 1e-12)
            assertEquals(KEM_LON, identical[i * 2 + 1], 1e-12)
        }
    }

    @Test
    fun buildGreatCircleFallback_invalidNonFiniteAndOutOfRangeCoordinatesRejected() {
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(Double.NaN, KEM_LON, NSK_LAT, NSK_LON).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, Double.POSITIVE_INFINITY, NSK_LAT, NSK_LON).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, Double.NEGATIVE_INFINITY, NSK_LON).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(90.1, KEM_LON, NSK_LAT, NSK_LON).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, -180.1, NSK_LAT, NSK_LON).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, -90.1, NSK_LON).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, 180.1).size)
    }

    @Test
    fun buildGreatCircleFallback_antimeridianCrossingAndLongSpanSmoothness() {
        // Crossing 180° longitude takes short ~127 km path instead of wrapping the globe
        val cross = RouteGeometryMath.buildGreatCircleFallback(55.0, 179.0, 55.0, -179.0, segments = 24)
        assertEquals(50, cross.size)
        val direct = TileCoordMath.haversineMeters(55.0, 179.0, 55.0, -179.0)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(cross)
        assertEquals(direct, cum.last().toDouble(), direct * 0.005)
        for (i in 0 until 25) {
            val lat = cross[i * 2]
            val lon = cross[i * 2 + 1]
            assertTrue(lat in -90.0..90.0 && lon in -180.0..180.0)
            assertTrue("Expected longitude near ±180°, got $lon", abs(lon) >= 178.9)
        }

        // Long transcontinental arc (Moscow -> Vladivostok) stays smooth & bows northward (great circle)
        val longArc = RouteGeometryMath.buildGreatCircleFallback(55.7558, 37.6173, 43.1155, 131.8855, segments = 32)
        val midLat = longArc[16 * 2]
        assertTrue("Great circle must bow north of linear midpoint (49.4°), got $midLat", midLat > 55.0)
    }

    @Test
    fun buildGreatCircleFallback_exactEndpointPreservationAndDeterminism() {
        val a1 = RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON, segments = 16)
        val a2 = RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON, segments = 16)
        assertArrayEquals(a1, a2, 0.0)
        assertEquals(KEM_LAT, a1[0], 0.0)
        assertEquals(KEM_LON, a1[1], 0.0)
        assertEquals(NSK_LAT, a1[a1.size - 2], 0.0)
        assertEquals(NSK_LON, a1[a1.size - 1], 0.0)
    }

    @Test
    fun adversarialPolylineExactPolesAntimeridianSnapNanCumDistAndAntipodalFallback() {
        // 1. Polyline5 exact ±90.0° and ±180.0° round-trip (immune to * 1e-5 overshoot)
        val extremes = doubleArrayOf(
            90.0, 180.0,
            -90.0, -180.0,
            90.0, -180.0,
            -90.0, 180.0
        )
        val decoded = RouteGeometryMath.decodePolyline5(referenceEncodePolyline5(extremes))
        assertEquals(extremes.size, decoded.size)
        for (i in extremes.indices) {
            assertEquals("Exact pole/antimeridian mismatch at $i", extremes[i], decoded[i], 0.0)
        }

        // 2. Antimeridian snapToRoute on buildGreatCircleFallback(55.0, 179.0, 55.0, -179.0)
        val crossArc = RouteGeometryMath.buildGreatCircleFallback(55.0, 179.0, 55.0, -179.0, segments = 24)
        val crossCum = RouteGeometryMath.buildCumulativeDistancesMeters(crossArc)
        var prevRemaining = Double.POSITIVE_INFINITY
        for (i in 0 until 24) {
            val midLat = (crossArc[i * 2] + crossArc[(i + 1) * 2]) * 0.5
            val lonA = crossArc[i * 2 + 1]
            val lonB = crossArc[(i + 1) * 2 + 1]
            val midLon = TileCoordMath.wrapLon(lonA + 0.5 * TileCoordMath.wrapLon(lonB - lonA))
            val snap = RouteGeometryMath.snapToRoute(crossArc, crossCum, midLat, midLon)
            assertNotNull("Expected snap across antimeridian seg $i", snap)
            assertTrue("Expected < 20m snap error at seg $i, got ${snap!!.distanceToRouteMeters}", snap.distanceToRouteMeters < 20.0)
            assertFalse("Must stay on-route at seg $i", snap.isOffRoute)
            assertTrue("remainingMeters must decrease monotonically at seg $i", snap.remainingMeters < prevRemaining)
            prevRemaining = snap.remainingMeters
        }

        // Single antimeridian segment: on-route (55, 180) vs antipodal (55, 0)
        val antiSeg = doubleArrayOf(55.0, 179.9, 55.0, -179.9)
        val antiCum = RouteGeometryMath.buildCumulativeDistancesMeters(antiSeg)
        val onSeam = RouteGeometryMath.snapToRoute(antiSeg, antiCum, 55.0, 180.0)
        assertNotNull(onSeam)
        assertTrue("On-route (55, 180) dist must be < 5m, got ${onSeam!!.distanceToRouteMeters}", onSeam.distanceToRouteMeters < 5.0)
        assertFalse(onSeam.isOffRoute)
        val oppositeEarth = RouteGeometryMath.snapToRoute(antiSeg, antiCum, 55.0, 0.0)
        assertNotNull(oppositeEarth)
        assertTrue("Antipodal (55, 0) dist must be > 7000 km, got ${oppositeEarth!!.distanceToRouteMeters}", oppositeEarth.distanceToRouteMeters > 7_000_000.0)
        assertTrue(oppositeEarth.isOffRoute)

        // 3. snapToRoute with NaN / Infinity cumDistMeters always yields finite >= 0 remainingMeters
        val simpleRoute = doubleArrayOf(KEM_LAT, KEM_LON, KEM_LAT + 0.01, KEM_LON)
        val nanSnap = RouteGeometryMath.snapToRoute(simpleRoute, floatArrayOf(0f, Float.NaN), KEM_LAT + 0.005, KEM_LON)
        assertNotNull(nanSnap)
        assertTrue(nanSnap!!.remainingMeters.isFinite() && nanSnap.remainingMeters >= 0.0)
        val infSnap = RouteGeometryMath.snapToRoute(simpleRoute, floatArrayOf(0f, Float.POSITIVE_INFINITY), KEM_LAT + 0.005, KEM_LON)
        assertNotNull(infSnap)
        assertTrue(infSnap!!.remainingMeters.isFinite() && infSnap.remainingMeters >= 0.0)

        // 4. buildGreatCircleFallback at (0, 180) -> (0, -180) is 0m (not 40,030 km circumnavigation)
        val samePointSeam = RouteGeometryMath.buildGreatCircleFallback(0.0, 180.0, 0.0, -180.0, segments = 24)
        assertEquals(50, samePointSeam.size)
        val sameCum = RouteGeometryMath.buildCumulativeDistancesMeters(samePointSeam)
        assertTrue("Expected ~0m for (0,180)->(0,-180), got ${sameCum.last()}", sameCum.last() < 1.0f)

        // 5. buildGreatCircleFallback for exact antipodes (55, 86) -> (-55, -94) follows true PI*R great circle
        val antipodalArc = RouteGeometryMath.buildGreatCircleFallback(55.0, 86.0, -55.0, -94.0, segments = 64)
        assertEquals(65 * 2, antipodalArc.size)
        for (i in 0 until 65) {
            val lat = antipodalArc[i * 2]
            val lon = antipodalArc[i * 2 + 1]
            assertTrue("Antipodal vertex $i must be valid WGS84", lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0)
        }
        val antipodalCum = RouteGeometryMath.buildCumulativeDistancesMeters(antipodalArc)
        val expectedHalfCircumference = PI * 6_371_000.0
        assertEquals(
            "Antipodal great-circle arc must equal PI * R",
            expectedHalfCircumference,
            antipodalCum.last().toDouble(),
            expectedHalfCircumference * 0.005
        )
    }
}
