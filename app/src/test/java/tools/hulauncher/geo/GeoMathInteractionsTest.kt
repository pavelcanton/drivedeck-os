package tools.hulauncher.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AngleUnwrapper
import tools.hulauncher.domain.BearingEmaFilter
import tools.hulauncher.ui.map.MapFrustumCuller
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TileKey
import tools.hulauncher.ui.map.VisibleTileBounds
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

class GeoMathInteractionsTest {

    // -------------------------------------------------------------------------
    // Group 1: AngleUnwrapper (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun angleUnwrapper_nominalCwAndCcwMultiTurnAccumulation() {
        val cw = AngleUnwrapper()
        assertEquals(350.0, cw.update(350.0), 1e-9)
        assertEquals(370.0, cw.update(10.0), 1e-9)
        assertEquals(450.0, cw.update(90.0), 1e-9)
        assertEquals(540.0, cw.update(180.0), 1e-9)

        val cw2 = AngleUnwrapper()
        var last = cw2.update(0.0)
        for (step in 1..8) {
            val next = cw2.update((step * 90.0) % 360.0)
            assertEquals(last + 90.0, next, 1e-9)
            last = next
        }
        assertEquals(720.0, cw2.continuousDegrees, 1e-9)

        val ccw = AngleUnwrapper()
        var ccwLast = ccw.update(10.0)
        for (step in 1..8) {
            val next = ccw.update(10.0 - step * 90.0)
            assertEquals(ccwLast - 90.0, next, 1e-9)
            ccwLast = next
        }
        assertEquals(-710.0, ccw.continuousDegrees, 1e-9)
    }

    @Test
    fun angleUnwrapper_boundarySeamsNegativeZeroAndMinValuePrecision() {
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(0.0), 0.0)
        assertEquals(0L, AngleUnwrapper.normalizeAngle360(-0.0).toRawBits())
        assertEquals(0L, AngleUnwrapper.normalizeAngle360(-Double.MIN_VALUE).toRawBits())
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(360.0), 0.0)
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(-360.0), 0.0)
        assertEquals(359.999, AngleUnwrapper.normalizeAngle360(-0.001), 1e-9)

        // Exact 180-degree boundary resolves into (-180, +180]
        assertEquals(180.0, AngleUnwrapper.shortestSignedDelta(0.0, 180.0), 1e-9)
        assertEquals(180.0, AngleUnwrapper.shortestSignedDelta(180.0, 0.0), 1e-9)
        assertEquals(-179.9, AngleUnwrapper.shortestSignedDelta(0.0, 180.1), 1e-9)
        assertEquals(179.9, AngleUnwrapper.shortestSignedDelta(0.0, 179.9), 1e-9)
        assertEquals(20.0, AngleUnwrapper.shortestSignedDelta(350.0, 10.0), 1e-9)
        assertEquals(-20.0, AngleUnwrapper.shortestSignedDelta(10.0, 350.0), 1e-9)
    }

    @Test
    fun angleUnwrapper_nonFiniteInputsRejectedAndPreserveState() {
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(Double.NaN), 0.0)
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(Double.NEGATIVE_INFINITY), 0.0)
        assertEquals(0.0, AngleUnwrapper.shortestSignedDelta(Double.NaN, 90.0), 0.0)
        assertEquals(0.0, AngleUnwrapper.shortestSignedDelta(90.0, Double.POSITIVE_INFINITY), 0.0)
        assertEquals(0.0, AngleUnwrapper.shortestSignedDelta(Double.NEGATIVE_INFINITY, 0.0), 0.0)

        val unwrapper = AngleUnwrapper(Double.NaN)
        assertEquals(0.0, unwrapper.continuousDegrees, 0.0)
        assertEquals(125.0, unwrapper.update(125.0), 1e-9)
        assertEquals(125.0, unwrapper.update(Double.NaN), 1e-9)
        assertEquals(125.0, unwrapper.update(Double.POSITIVE_INFINITY), 1e-9)
        assertEquals(125.0, unwrapper.update(Double.NEGATIVE_INFINITY), 1e-9)
        unwrapper.reset(Double.NaN)
        unwrapper.reset(Double.NEGATIVE_INFINITY)
        assertEquals(125.0, unwrapper.continuousDegrees, 1e-9)
    }

    @Test
    fun angleUnwrapper_roundaboutContinuousSequenceAndResetReanchor() {
        val unwrapper = AngleUnwrapper()
        val headings = doubleArrayOf(355.0, 15.0, 60.0, 120.0, 180.0, 240.0, 300.0, 355.0, 30.0)
        var prev = unwrapper.update(headings[0])
        for (i in 1 until headings.size) {
            val cur = unwrapper.update(headings[i])
            assertTrue("Expected positive CW step at index $i", cur > prev)
            assertTrue("Step must stay <= 180 deg", cur - prev <= 180.0)
            prev = cur
        }
        assertEquals(750.0, prev, 1e-6)

        // Reset collapses multi-turn angle back into [0, 360)
        unwrapper.reset(-45.0)
        assertEquals(315.0, unwrapper.continuousDegrees, 1e-9)
        assertEquals(330.0, unwrapper.update(330.0), 1e-9)
    }

    @Test
    fun angleUnwrapper_repeatedSameHeadingIdempotencyAndEquivalentAngles() {
        val unwrapper = AngleUnwrapper()
        val anchored = unwrapper.update(275.5)
        repeat(20) {
            assertEquals(anchored, unwrapper.update(275.5), 1e-9)
            assertEquals(anchored, unwrapper.update(275.5 + 360.0 * (it + 1)), 1e-9)
            assertEquals(anchored, unwrapper.update(275.5 - 360.0 * (it + 1)), 1e-9)
        }
        assertEquals(275.5, unwrapper.continuousDegrees, 1e-9)
    }

    // -------------------------------------------------------------------------
    // Group 2: BearingEmaFilter (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun bearingEmaFilter_nominalHighwayConvergenceMatchesExponentialDecay() {
        val filter = BearingEmaFilter(alpha = 0.25, minSpeedKmh = 3.0)
        assertEquals(90.0, filter.update(90.0, speedKmh = 60.0), 1e-9)

        var expected = 90.0
        for (step in 1..15) {
            expected += 0.25 * (180.0 - expected)
            val actual = filter.update(180.0, speedKmh = 75.0)
            assertEquals("Step $step EMA mismatch", expected, actual, 1e-9)
        }
        assertTrue(filter.currentBearingDeg > 178.0)
    }

    @Test
    fun bearingEmaFilter_speedDeadbandAndHasBearingExactBoundaries() {
        val filter = BearingEmaFilter(alpha = 0.5, minSpeedKmh = 3.0)
        // Below minSpeedKmh on uninitialized filter does not latch
        assertEquals(0.0, filter.update(135.0, speedKmh = 2.999, hasBearing = true), 1e-9)
        assertEquals(0.0, filter.update(135.0, speedKmh = 0.0, hasBearing = true), 1e-9)
        // hasBearing=false ignored even at highway speed
        assertEquals(0.0, filter.update(135.0, speedKmh = 110.0, hasBearing = false), 1e-9)
        // Exact boundary 3.0 km/h latches first heading
        assertEquals(135.0, filter.update(135.0, speedKmh = 3.0, hasBearing = true), 1e-9)
        // Traffic-light crawl below 3.0 holds bearing steady
        assertEquals(135.0, filter.update(225.0, speedKmh = 2.99, hasBearing = true), 1e-9)
        assertEquals(135.0, filter.update(225.0, speedKmh = 80.0, hasBearing = false), 1e-9)
        // Resuming at exact 3.0 km/h smooths toward 225°
        assertEquals(180.0, filter.update(225.0, speedKmh = 3.0, hasBearing = true), 1e-9)
    }

    @Test
    fun bearingEmaFilter_nonFiniteAndNegativeSpeedInputsPreserveState() {
        val filter = BearingEmaFilter(alpha = 0.20, minSpeedKmh = 3.0)
        filter.reset(210.0)
        assertEquals(210.0, filter.update(Double.NaN, speedKmh = 50.0), 1e-9)
        assertEquals(210.0, filter.update(Double.POSITIVE_INFINITY, speedKmh = 50.0), 1e-9)
        assertEquals(210.0, filter.update(Double.NEGATIVE_INFINITY, speedKmh = 50.0), 1e-9)
        assertEquals(210.0, filter.update(45.0, speedKmh = Double.NaN), 1e-9)
        assertEquals(210.0, filter.update(45.0, speedKmh = Double.POSITIVE_INFINITY), 1e-9)
        assertEquals(210.0, filter.update(45.0, speedKmh = -15.0), 1e-9)
        filter.reset(Double.NaN)
        filter.reset(Double.POSITIVE_INFINITY)
        assertEquals(210.0, filter.currentBearingDeg, 1e-9)
    }

    @Test
    fun bearingEmaFilter_northSeam350To10ShortestArcSmoothingSequence() {
        val filter = BearingEmaFilter(alpha = 0.20, minSpeedKmh = 3.0)
        assertEquals(350.0, filter.update(350.0, speedKmh = 45.0), 1e-9)

        // Shortest arc from 350° to 10° is +20° (crossing 0°), never through 180°
        val step1 = filter.update(10.0, speedKmh = 45.0)
        assertEquals(354.0, step1, 1e-9)

        var last = step1
        repeat(25) {
            last = filter.update(10.0, speedKmh = 45.0)
            assertTrue("Bearing $last strayed through south half!", last >= 350.0 || last <= 10.5)
        }
        assertEquals(10.0, last, 0.2)

        // Turn back CCW from ~10° toward 350°
        repeat(25) {
            last = filter.update(350.0, speedKmh = 45.0)
            assertTrue("CCW bearing $last strayed through south half!", last >= 349.5 || last <= 10.5)
        }
        assertEquals(350.0, last, 0.2)
    }

    @Test
    fun bearingEmaFilter_resetReanchorAndSteadyStateIdempotency() {
        val filter = BearingEmaFilter(alpha = 0.20, minSpeedKmh = 3.0)
        filter.reset(725.0) // normalizes to 5.0
        assertEquals(5.0, filter.currentBearingDeg, 1e-9)
        repeat(30) {
            assertEquals(5.0, filter.update(5.0, speedKmh = 65.0), 1e-9)
            assertEquals(5.0, filter.update(365.0, speedKmh = 65.0), 1e-9)
        }
        filter.reset(-90.0)
        assertEquals(270.0, filter.currentBearingDeg, 1e-9)
        assertEquals(270.0, filter.update(270.0, speedKmh = 40.0), 1e-9)
    }

    // -------------------------------------------------------------------------
    // Group 3: TileCoordMath projection / wrap / TMS (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun tileCoordMath_nominalKemerovoAndEquatorProjectionMatchesMercatorFormula() {
        val (eqX, eqY) = TileCoordMath.latLonToTileDouble(0.0, 0.0, 4.0)
        assertEquals(8.0, eqX, 1e-9)
        assertEquals(8.0, eqY, 1e-9)
        assertEquals(TileKey(4, 8, 8), TileCoordMath.latLonToTile(0.0, 0.0, 4))

        val kemLat = 55.354968
        val kemLon = 86.087314
        val zoom = 12
        val n = 2.0.pow(zoom.toDouble())
        val expectedX = (kemLon + 180.0) / 360.0 * n
        val latRad = Math.toRadians(kemLat)
        val expectedY = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        val (tx, ty) = TileCoordMath.latLonToTileDouble(kemLat, kemLon, zoom.toDouble())
        assertEquals(expectedX, tx, 1e-9)
        assertEquals(expectedY, ty, 1e-9)
        assertEquals(TileKey(zoom, expectedX.toInt(), expectedY.toInt()), TileCoordMath.latLonToTile(kemLat, kemLon, zoom))
    }

    @Test
    fun tileCoordMath_poleClampingAntimeridianWrapAndZoomZeroBoundaries() {
        assertEquals(85.05112878, TileCoordMath.clampLat(90.0), 1e-12)
        assertEquals(-85.05112878, TileCoordMath.clampLat(-90.0), 1e-12)
        assertEquals(55.35, TileCoordMath.clampLat(55.35), 1e-12)

        assertEquals(-180.0, TileCoordMath.wrapLon(180.0), 1e-9)
        assertEquals(-180.0, TileCoordMath.wrapLon(-180.0), 1e-9)
        assertEquals(179.0, TileCoordMath.wrapLon(-181.0), 1e-9)
        assertEquals(-179.0, TileCoordMath.wrapLon(181.0), 1e-9)
        assertEquals(-180.0, TileCoordMath.wrapLon(540.0), 1e-9)
        assertEquals(0.0, TileCoordMath.wrapLon(360.0), 1e-9)

        assertEquals(TileKey(0, 0, 0), TileCoordMath.latLonToTile(55.354968, 86.087314, 0))
        assertEquals(0, TileCoordMath.osmYToTmsY(0, 0))
        assertEquals(0, TileCoordMath.wrapTileX(0, -7))
        assertEquals(0, TileCoordMath.wrapTileX(0, 42))
    }

    @Test
    fun tileCoordMath_extremeInputsNegativeTileWrapAndNanTileKeyClamping() {
        assertEquals(85.05112878, TileCoordMath.clampLat(Double.POSITIVE_INFINITY), 1e-12)
        assertEquals(-85.05112878, TileCoordMath.clampLat(Double.NEGATIVE_INFINITY), 1e-12)

        // NaN lat/lon safely clamped to TileKey(z, 0, 0) without throwing
        val nanTile = TileCoordMath.latLonToTile(Double.NaN, Double.NaN, 14)
        assertEquals(14, nanTile.z)
        assertTrue(nanTile.x in 0 until (1 shl 14))
        assertTrue(nanTile.y in 0 until (1 shl 14))

        // wrapTileX handles negative multiples and large positive values cleanly
        for (z in 1..18) {
            val count = 1 shl z
            assertEquals(count - 1, TileCoordMath.wrapTileX(z, -1))
            assertEquals(0, TileCoordMath.wrapTileX(z, -count))
            assertEquals(0, TileCoordMath.wrapTileX(z, -3 * count))
            assertEquals(1, TileCoordMath.wrapTileX(z, count + 1))
            assertEquals(count - 1, TileCoordMath.wrapTileX(z, 2 * count - 1))
        }
    }

    @Test
    fun tileCoordMath_latLonToTileIntoBufferReuseAcrossZoomSequence() {
        val buf = DoubleArray(2)
        val lat = 55.354968
        val lon = 86.087314

        var prevX = -1.0
        var prevY = -1.0
        for (zoom in 1..16) {
            TileCoordMath.latLonToTileInto(lat, lon, zoom.toDouble(), buf)
            val (pairX, pairY) = TileCoordMath.latLonToTileDouble(lat, lon, zoom.toDouble())
            assertEquals(pairX, buf[0], 0.0)
            assertEquals(pairY, buf[1], 0.0)
            if (prevX >= 0.0) {
                assertEquals("Tile X must exactly double per zoom level", prevX * 2.0, buf[0], 1e-9)
                assertEquals("Tile Y must exactly double per zoom level", prevY * 2.0, buf[1], 1e-9)
            }
            prevX = buf[0]
            prevY = buf[1]
        }
    }

    @Test
    fun tileCoordMath_osmTmsInvolutionAndZoomRangeInvariants() {
        for (z in 0..20) {
            val maxIdx = (1 shl z) - 1
            val samples = listOf(0, maxIdx / 2, maxIdx).distinct()
            for (y in samples) {
                val tms = TileCoordMath.osmYToTmsY(z, y)
                assertTrue("TMS Y out of range for z=$z", tms in 0..maxIdx)
                assertEquals("osmYToTmsY must be an exact involution", y, TileCoordMath.osmYToTmsY(z, tms))
            }
            assertEquals(maxIdx, TileCoordMath.osmYToTmsY(z, 0))
            assertEquals(0, TileCoordMath.osmYToTmsY(z, maxIdx))
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: TileCoordMath.haversineMeters (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun haversineMeters_nominalSiberianCityPairsMatchGeodesicExpectations() {
        // Kemerovo to Novosibirsk (~203.9 km great-circle)
        val kemToNsk = TileCoordMath.haversineMeters(55.354968, 86.087314, 55.008353, 82.935733)
        assertEquals(203_900.0, kemToNsk, 2_000.0)

        // Kemerovo to Tomsk (~144.3 km great-circle)
        val kemToTomsk = TileCoordMath.haversineMeters(55.354968, 86.087314, 56.484640, 84.947649)
        assertEquals(144_300.0, kemToTomsk, 2_000.0)

        // Exact 1 degree along equator = R * pi / 180
        val oneDegEq = TileCoordMath.haversineMeters(0.0, 0.0, 0.0, 1.0)
        assertEquals(6_371_000.0 * PI / 180.0, oneDegEq, 1e-3)
    }

    @Test
    fun haversineMeters_zeroDistanceAntipodalAndAntimeridianSeamBoundaries() {
        assertEquals(0.0, TileCoordMath.haversineMeters(55.354968, 86.087314, 55.354968, 86.087314), 0.0)

        // Exact antipodal points = pi * R
        val antipodal = TileCoordMath.haversineMeters(0.0, 0.0, 0.0, 180.0)
        assertEquals(PI * 6_371_000.0, antipodal, 1e-2)

        // North pole to south pole = pi * R
        val poles = TileCoordMath.haversineMeters(90.0, 0.0, -90.0, 123.45)
        assertEquals(PI * 6_371_000.0, poles, 1e-2)

        // Antimeridian seam: 179.5°E to 179.5°W is 1° on equator, NOT 359°
        val across180 = TileCoordMath.haversineMeters(0.0, 179.5, 0.0, -179.5)
        val normal1Deg = TileCoordMath.haversineMeters(0.0, 0.0, 0.0, 1.0)
        assertEquals(normal1Deg, across180, 1e-4)
    }

    @Test
    fun haversineMeters_nonFiniteAndOutOfBoundsInputsDoNotThrow() {
        assertTrue(TileCoordMath.haversineMeters(Double.NaN, 86.0, 55.0, 86.0).isNaN())
        assertTrue(TileCoordMath.haversineMeters(55.0, Double.POSITIVE_INFINITY, 55.0, 86.0).isNaN())
        assertTrue(TileCoordMath.haversineMeters(55.0, 86.0, Double.NEGATIVE_INFINITY, 86.0).isNaN())

        // Out-of-bounds periodic angles still produce finite non-negative distances
        val periodic = TileCoordMath.haversineMeters(55.0, 86.0, 55.0, 86.0 + 360.0)
        assertEquals(0.0, periodic, 1e-6)
    }

    @Test
    fun haversineMeters_triangleInequalityAcrossMultiCityRoute() {
        val points = arrayOf(
            55.354968 to 86.087314, // Kemerovo
            56.484640 to 84.947649, // Tomsk
            55.008353 to 82.935733, // Novosibirsk
            53.757547 to 87.136044  // Novokuznetsk
        )
        for (a in points) {
            for (b in points) {
                for (c in points) {
                    val ab = TileCoordMath.haversineMeters(a.first, a.second, b.first, b.second)
                    val bc = TileCoordMath.haversineMeters(b.first, b.second, c.first, c.second)
                    val ac = TileCoordMath.haversineMeters(a.first, a.second, c.first, c.second)
                    assertTrue("Triangle inequality failed: $ac > $ab + $bc", ac <= ab + bc + 1e-6)
                }
            }
        }
    }

    @Test
    fun haversineMeters_commutativityAndDeterminismAcrossHemispheres() {
        val pairs = listOf(
            Pair(55.354968 to 86.087314, -33.8688 to 151.2093),
            Pair(37.7749 to -122.4194, 51.5074 to -0.1278),
            Pair(-54.8019 to -68.3030, 68.9707 to 33.0750)
        )
        for ((p1, p2) in pairs) {
            val d12 = TileCoordMath.haversineMeters(p1.first, p1.second, p2.first, p2.second)
            val d21 = TileCoordMath.haversineMeters(p2.first, p2.second, p1.first, p1.second)
            assertEquals(d12, d21, 1e-6)
            assertTrue(d12 > 0.0 && d12.isFinite())
            // Deterministic repeat
            assertEquals(d12, TileCoordMath.haversineMeters(p1.first, p1.second, p2.first, p2.second), 0.0)
        }
    }

    // -------------------------------------------------------------------------
    // Group 5: TileCoordMath.headingToRussianCompass (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun headingToRussianCompass_allEightOctantCentersReturnExpectedRussianLabels() {
        val expected = listOf(
            0.0 to "С",
            45.0 to "СВ",
            90.0 to "В",
            135.0 to "ЮВ",
            180.0 to "Ю",
            225.0 to "ЮЗ",
            270.0 to "З",
            315.0 to "СЗ"
        )
        for ((deg, label) in expected) {
            assertEquals("Center $deg°", label, TileCoordMath.headingToRussianCompass(deg))
        }
    }

    @Test
    fun headingToRussianCompass_exact22Point5DegreeBoundaryTransitions() {
        val transitions = listOf(
            Triple(22.5, "С", "СВ"),
            Triple(67.5, "СВ", "В"),
            Triple(112.5, "В", "ЮВ"),
            Triple(157.5, "ЮВ", "Ю"),
            Triple(202.5, "Ю", "ЮЗ"),
            Triple(247.5, "ЮЗ", "З"),
            Triple(292.5, "З", "СЗ"),
            Triple(337.5, "СЗ", "С")
        )
        for ((boundary, before, atBoundary) in transitions) {
            assertEquals("Just before $boundary°", before, TileCoordMath.headingToRussianCompass(boundary - 0.001))
            assertEquals("Exactly at $boundary°", atBoundary, TileCoordMath.headingToRussianCompass(boundary))
        }
    }

    @Test
    fun headingToRussianCompass_negativeOverflowAndNonFiniteHeadingsSafe() {
        assertEquals("СЗ", TileCoordMath.headingToRussianCompass(-45.0))
        assertEquals("З", TileCoordMath.headingToRussianCompass(-90.0))
        assertEquals("В", TileCoordMath.headingToRussianCompass(450.0))
        assertEquals("С", TileCoordMath.headingToRussianCompass(-0.0))
        assertEquals("С", TileCoordMath.headingToRussianCompass(Double.NaN))
        assertEquals("С", TileCoordMath.headingToRussianCompass(Double.POSITIVE_INFINITY))
        assertEquals("С", TileCoordMath.headingToRussianCompass(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun headingToRussianCompass_full360DegreeSweepVisitsAll8SectorsInOrder() {
        val expectedOrder = listOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")
        val seen = mutableListOf<String>()
        for (deg in 0 until 360) {
            val label = TileCoordMath.headingToRussianCompass(deg.toDouble())
            if (seen.lastOrNull() != label) {
                seen.add(label)
            }
        }
        // Starts in "С" (0..22), sweeps through all 8, wraps back to "С" (338..359)
        assertEquals(expectedOrder + "С", seen)
    }

    @Test
    fun headingToRussianCompass_multiTurnModuloInvarianceAndDeterminism() {
        val samples = doubleArrayOf(0.0, 17.3, 45.0, 88.8, 134.9, 180.0, 224.2, 271.5, 319.9, 359.5)
        for (deg in samples) {
            val base = TileCoordMath.headingToRussianCompass(deg)
            for (k in listOf(-5, -2, -1, 1, 2, 7)) {
                assertEquals(
                    "Modulo mismatch for deg=$deg k=$k",
                    base,
                    TileCoordMath.headingToRussianCompass(deg + 360.0 * k)
                )
            }
            assertTrue(abs(AngleUnwrapper.normalizeAngle360(deg) - deg) < 1e-9)
        }
    }

    @Test
    fun angleUnwrapper_explicitInitialBearingUnwrapsAcrossNorthSeamAndExtremeDeltas() {
        val cw = AngleUnwrapper(350.0)
        assertEquals(370.0, cw.update(10.0), 1e-9)

        val ccw = AngleUnwrapper(10.0)
        assertEquals(-10.0, ccw.update(350.0), 1e-9)

        val deltaRev = AngleUnwrapper.shortestSignedDelta(1e308, -1e308)
        assertTrue("Expected finite delta in (-180, 180], got $deltaRev", deltaRev.isFinite() && deltaRev > -180.0 && deltaRev <= 180.0)
        assertEquals(0L, AngleUnwrapper.shortestSignedDelta(0.0, -360.0).toRawBits())

        val wrapped = TileCoordMath.wrapLon(Math.nextDown(-180.0))
        assertTrue("wrapLon(nextDown(-180.0)) must be in [-180, 180), got $wrapped", wrapped >= -180.0 && wrapped < 180.0)

        val clampedFilter = BearingEmaFilter(alpha = 2.5, minSpeedKmh = -10.0)
        assertEquals(90.0, clampedFilter.update(90.0, speedKmh = 0.0), 1e-9)
        assertEquals(180.0, clampedFilter.update(180.0, speedKmh = 0.0), 1e-9)
    }

    @Test
    fun branchCoverage_geoMathNonFiniteOverflowFrustumAndZeroPerspective() {
        // shortestSignedDelta overflow fallback + BearingEmaFilter non-finite constructor args + haversine NaN
        val ovf = AngleUnwrapper.shortestSignedDelta(-Double.MAX_VALUE, Double.MAX_VALUE)
        assertTrue(ovf.isFinite() && ovf > -180.0 && ovf <= 180.0)
        val nanFilter = BearingEmaFilter(alpha = Double.NaN, minSpeedKmh = Double.POSITIVE_INFINITY)
        assertEquals(45.0, nanFilter.update(45.0, speedKmh = 10.0), 1e-9)
        assertTrue(TileCoordMath.haversineMeters(Double.NaN, 0.0, 0.0, 0.0).isNaN())

        // MapFrustumCuller.computeVisibleBoundsInto non-finite / bad quad / extreme clampDoubleToInt
        val validQuad = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
        val nanQuad = floatArrayOf(0f, 0f, Float.NaN, 0f, 100f, 100f, 0f, 100f)
        val hugeQuad = floatArrayOf(-1e30f, -1e30f, 1e30f, -1e30f, 1e30f, 1e30f, -1e30f, 1e30f)
        assertEquals(-2, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, 0f, Double.NaN, 5.0, 256f, 10).minTx)
        assertEquals(0, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, 0f, 5.0, Double.NaN, 256f, 10).minTy)
        val fallbackCenter5 = VisibleTileBounds(minTx = 3, maxTx = 7, minTy = 3, maxTy = 7)
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(floatArrayOf(0f, 0f), 0f, 0f, 5.0, 5.0, 256f, 10))
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(validQuad, Float.NaN, 0f, 5.0, 5.0, 256f, 10))
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, Float.POSITIVE_INFINITY, 5.0, 5.0, 256f, 10))
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, 0f, 5.0, 5.0, Float.NaN, 10))
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, 0f, 5.0, 5.0, 0.5f, 10))
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(nanQuad, 0f, 0f, 5.0, 5.0, 256f, 10))
        val clamped = MapFrustumCuller.computeVisibleBounds(hugeQuad, 50f, 50f, 500.0, 500.0, 256f, 10, maxHalfSpanTiles = 4)
        assertEquals(496, clamped.minTx)
        assertEquals(504, clamped.maxTx)

        // tileIntersectsQuad non-finite & short quad + projectScreenCornersToMapPlane zero/NaN cameraLocationZ
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, 10f, floatArrayOf(0f, 0f)))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, 10f, nanQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(Float.NaN, 0f, 10f, 10f, validQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, Float.NaN, 10f, 10f, validQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, Float.NaN, 10f, validQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, Float.NaN, validQuad))
        val flat0 = MapFrustumCuller.projectScreenCornersToMapPlane(100f, 100f, 50f, 50f, 20f, 0f, cameraLocationZ = 0f)
        val flatNan = MapFrustumCuller.projectScreenCornersToMapPlane(100f, 100f, 50f, 50f, 20f, 0f, cameraLocationZ = Float.NaN)
        assertEquals(0f, flat0[0], 1e-4f)
        assertEquals(0f, flatNan[0], 1e-4f)
    }

    @Test
    fun branchCoverage_routeGeometryPolylineCumulativeSnapAndAntipodalGreatCircle() {
        // decodePolyline5: lon corrupt char, lon shift>=35, lat/lon out of range
        assertEquals(0, RouteGeometryMath.decodePolyline5("? ").size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("?\u007F").size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("?~~~~~~~~").size)
        assertEquals(0, RouteGeometryMath.decodePolyline5("aaaaaB?").size) // lat > 90
        assertEquals(0, RouteGeometryMath.decodePolyline5("baaaaB?").size) // lat < -90
        assertEquals(0, RouteGeometryMath.decodePolyline5("?aaaaaB").size) // lon > 180
        assertEquals(0, RouteGeometryMath.decodePolyline5("?baaaaB").size) // lon < -180

        // buildCumulativeDistancesMeters: invalid coords across lat0/lon0/lat1/lon1 + zero-length duplicate point
        val badCum = RouteGeometryMath.buildCumulativeDistancesMeters(
            doubleArrayOf(Double.NaN, 0.0, 95.0, 0.0, 0.0, 185.0, 55.35, 86.08, 55.35, 86.08, 55.36, 86.08)
        )
        assertEquals(6, badCum.size)
        assertTrue(badCum.last() > 1_000f)

        // snapToRoute: invalid query coords, odd/short coords, short cum, invalid segments + all-invalid route, NaN cum
        val route = doubleArrayOf(55.35, 86.08, 55.36, 86.08)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(route)
        assertNull(RouteGeometryMath.snapToRoute(route, cum, Double.NaN, 86.08))
        assertNull(RouteGeometryMath.snapToRoute(route, cum, 55.35, Double.NaN))
        assertNull(RouteGeometryMath.snapToRoute(route, cum, 95.0, 86.08))
        assertNull(RouteGeometryMath.snapToRoute(route, cum, 55.35, 185.0))
        assertNull(RouteGeometryMath.snapToRoute(doubleArrayOf(55.35, 86.08, 55.36), cum, 55.35, 86.08))
        assertNull(RouteGeometryMath.snapToRoute(route, floatArrayOf(0f), 55.35, 86.08))
        val mixedRoute = doubleArrayOf(
            Double.NaN, 0.0, 0.0, Double.NaN, 95.0, 0.0, 0.0, 185.0,
            55.35, 86.08, 55.36, 86.08, 55.36, 95.0, 95.0, 86.08
        )
        val mixedCum = FloatArray(mixedRoute.size / 2) { it * 100f }
        assertTrue(RouteGeometryMath.snapToRoute(mixedRoute, mixedCum, 55.355, 86.08) != null)
        assertNull(RouteGeometryMath.snapToRoute(doubleArrayOf(Double.NaN, 0.0, 0.0, Double.NaN), floatArrayOf(0f, 100f), 55.35, 86.08))
        val nanCumSnap = RouteGeometryMath.snapToRoute(route, floatArrayOf(Float.NaN, 100f), 55.355, 86.08)!!
        assertEquals(0.0, nanCumSnap.remainingMeters, 1e-9)
        val infCumSnap = RouteGeometryMath.snapToRoute(route, floatArrayOf(0f, Float.POSITIVE_INFINITY), 55.355, 86.08)!!
        assertEquals(0.0, infCumSnap.remainingMeters, 1e-9)

        // buildGreatCircleFallback: non-finite & out-of-range each arg, same-lat diff-lon, both antipodal branches
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(Double.NaN, 0.0, 1.0, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, Double.NaN, 1.0, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, Double.NaN, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, 1.0, Double.NaN).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(95.0, 0.0, 1.0, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 185.0, 1.0, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, -95.0, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, 1.0, -185.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, 1.0, 1.0, segments = 0).size)
        assertEquals(6, RouteGeometryMath.buildGreatCircleFallback(10.0, 20.0, 10.0, 21.0, segments = 2).size)
        assertEquals(10, RouteGeometryMath.buildGreatCircleFallback(0.0, 90.0, 0.0, -90.0, segments = 4).size) // |x1|<0.9
        assertEquals(10, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, 0.0, 180.0, segments = 4).size) // |x1|>=0.9
    }

    @Test
    fun branchCoverage_geoMathInfinityAndNegativeBoundMatrices() {
        // Infinity paths for BearingEmaFilter, haversine, MapFrustumCuller, tileIntersectsQuad
        val infFilter = BearingEmaFilter(alpha = Double.POSITIVE_INFINITY, minSpeedKmh = Double.NaN)
        assertEquals(120.0, infFilter.update(120.0, speedKmh = 10.0), 1e-9)
        assertTrue(TileCoordMath.haversineMeters(Double.POSITIVE_INFINITY, 0.0, 0.0, 0.0).isNaN())
        val validQuad = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
        val fallbackOrigin = VisibleTileBounds(minTx = -2, maxTx = 2, minTy = 0, maxTy = 2)
        val fallbackCenter5 = VisibleTileBounds(minTx = 3, maxTx = 7, minTy = 3, maxTy = 7)
        assertEquals(fallbackOrigin, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, 0f, Double.POSITIVE_INFINITY, 5.0, 256f, 10))
        assertEquals(fallbackOrigin, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, 0f, 5.0, Double.POSITIVE_INFINITY, 256f, 10))
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(validQuad, Float.POSITIVE_INFINITY, 0f, 5.0, 5.0, 256f, 10))
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, Float.NaN, 5.0, 5.0, 256f, 10))
        assertEquals(fallbackCenter5, MapFrustumCuller.computeVisibleBounds(validQuad, 0f, 0f, 5.0, 5.0, Float.POSITIVE_INFINITY, 10))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(Float.POSITIVE_INFINITY, 0f, 10f, 10f, validQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, Float.POSITIVE_INFINITY, 10f, 10f, validQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, Float.POSITIVE_INFINITY, 10f, validQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, Float.POSITIVE_INFINITY, validQuad))

        // Infinity & negative-range matrices across buildCumulativeDistancesMeters, snapToRoute, buildGreatCircleFallback
        val infCum = RouteGeometryMath.buildCumulativeDistancesMeters(
            doubleArrayOf(
                Double.POSITIVE_INFINITY, 0.0, 0.0, Double.POSITIVE_INFINITY, 0.0, Double.NaN,
                -95.0, 0.0, 0.0, -185.0, 55.35, 86.08, 55.36, -185.0, -95.0, 86.08, 55.36, 86.08
            )
        )
        assertEquals(9, infCum.size)
        val r3 = doubleArrayOf(55.35, 86.08, 55.36, 86.08, 55.37, 86.08)
        val c3 = RouteGeometryMath.buildCumulativeDistancesMeters(r3)
        assertNull(RouteGeometryMath.snapToRoute(r3, c3, Double.POSITIVE_INFINITY, 86.08))
        assertNull(RouteGeometryMath.snapToRoute(r3, c3, 55.35, Double.POSITIVE_INFINITY))
        assertNull(RouteGeometryMath.snapToRoute(r3, c3, -95.0, 86.08))
        assertNull(RouteGeometryMath.snapToRoute(r3, c3, 55.35, -185.0))
        assertNull(RouteGeometryMath.snapToRoute(doubleArrayOf(55.35, 86.08), floatArrayOf(0f), 55.35, 86.08))
        val badSegs = doubleArrayOf(
            Double.POSITIVE_INFINITY, 0.0, 0.0, Double.POSITIVE_INFINITY, -95.0, 0.0, 0.0, -185.0,
            55.35, 86.08, 55.36, 86.08, 55.36, -185.0, -95.0, 86.08, Double.NaN, Double.NaN
        )
        assertTrue(RouteGeometryMath.snapToRoute(badSegs, FloatArray(badSegs.size / 2) { it * 100f }, 55.355, 86.08) != null)
        assertEquals(0.0, RouteGeometryMath.snapToRoute(r3, floatArrayOf(Float.POSITIVE_INFINITY, 100f, 200f), 55.355, 86.08)!!.remainingMeters, 1e-9)
        assertEquals(0.0, RouteGeometryMath.snapToRoute(r3, floatArrayOf(0f, Float.NaN, 200f), 55.355, 86.08)!!.remainingMeters, 1e-9)
        assertEquals(0.0, RouteGeometryMath.snapToRoute(r3, floatArrayOf(0f, 100f, Float.NaN), 55.355, 86.08)!!.remainingMeters, 1e-9)
        assertEquals(0.0, RouteGeometryMath.snapToRoute(r3, floatArrayOf(0f, 100f, Float.POSITIVE_INFINITY), 55.355, 86.08)!!.remainingMeters, 1e-9)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(Double.POSITIVE_INFINITY, 0.0, 1.0, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, Double.POSITIVE_INFINITY, 1.0, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, Double.POSITIVE_INFINITY, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, 1.0, Double.POSITIVE_INFINITY).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(-95.0, 0.0, 1.0, 1.0).size)
        assertEquals(0, RouteGeometryMath.buildGreatCircleFallback(0.0, 0.0, 95.0, 1.0).size)
    }

    @Test
    fun branchCoverage_isolatedInvalidCoordsInCumulativeAndSnapAndZeroDistanceGreatCircle() {
        val badPairs = listOf(
            doubleArrayOf(Double.NaN, 86.0, 55.35, 86.08),
            doubleArrayOf(Double.POSITIVE_INFINITY, 86.0, 55.35, 86.08),
            doubleArrayOf(55.35, Double.NaN, 55.35, 86.08),
            doubleArrayOf(55.35, Double.POSITIVE_INFINITY, 55.35, 86.08),
            doubleArrayOf(55.35, 86.08, Double.NaN, 86.08),
            doubleArrayOf(55.35, 86.08, Double.POSITIVE_INFINITY, 86.08),
            doubleArrayOf(55.35, 86.08, 55.35, Double.NaN),
            doubleArrayOf(55.35, 86.08, 55.35, Double.POSITIVE_INFINITY),
            doubleArrayOf(55.35, 86.08, 95.0, 86.08),
            doubleArrayOf(55.35, 86.08, -95.0, 86.08),
            doubleArrayOf(55.35, 86.08, 55.35, 185.0),
            doubleArrayOf(55.35, 86.08, 55.35, -185.0)
        )
        for (pair in badPairs) {
            val c = RouteGeometryMath.buildCumulativeDistancesMeters(pair)
            assertEquals(2, c.size)
            assertEquals(0f, c[1], 1e-6f)
            assertNull(RouteGeometryMath.snapToRoute(pair, floatArrayOf(0f, 100f), 55.35, 86.08))
        }
        val r3 = doubleArrayOf(55.35, 86.08, 55.36, 86.08, 55.37, 86.08)
        assertEquals(0.0, RouteGeometryMath.snapToRoute(r3, floatArrayOf(Float.NaN, 100f, 200f), 55.355, 86.08)!!.remainingMeters, 1e-9)
        assertEquals(0.0, RouteGeometryMath.snapToRoute(r3, floatArrayOf(0f, Float.POSITIVE_INFINITY, 200f), 55.355, 86.08)!!.remainingMeters, 1e-9)
        val samePt = RouteGeometryMath.buildGreatCircleFallback(55.35, 86.08, 55.35, 86.08, segments = 2)
        assertEquals(6, samePt.size)
        assertEquals(55.35, samePt[2], 1e-9)
        // Odd-length coords array with n >= 2 hits (coordsLatLon.size and 1) != 0 directly
        assertNull(RouteGeometryMath.snapToRoute(doubleArrayOf(55.35, 86.08, 55.36, 86.08, 55.37), floatArrayOf(0f, 100f), 55.35, 86.08))
    }
}
