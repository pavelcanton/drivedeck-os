package tools.hulauncher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.ui.map.MapRouteOverlayRenderer

class MapRouteOverlayHelpersInteractionsTest {

    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
    }

    // =========================================================================
    // Group 1: MapRouteOverlayRenderer.projectLatLonToMapPlaneInto (5 tests)
    // =========================================================================

    @Test
    fun projectLatLonToMapPlaneIntoExactCenterProjectsToAnchor() {
        val scratch = DoubleArray(2)
        val outPx = FloatArray(2)
        val centers = listOf(
            KEM_LAT to KEM_LON,
            0.0 to 0.0,
            -33.8688 to 151.2093,
            55.7558 to 37.6173
        )
        for ((lat, lon) in centers) {
            for (zoom in listOf(10, 14, 15, 16, 18)) {
                val (cx, cy) = TileCoordMath.latLonToTileDouble(lat, lon, zoom.toDouble())
                val anchorX = 320.5f
                val anchorY = 180.25f
                MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                    lat = lat,
                    lon = lon,
                    intZoom = zoom,
                    centerTileX = cx,
                    centerTileY = cy,
                    anchorX = anchorX,
                    anchorY = anchorY,
                    tilePx = 256f,
                    scratchTileXy = scratch,
                    outPx = outPx
                )
                assertEquals("Center X mismatch at z$zoom ($lat,$lon)", anchorX, outPx[0], 1e-3f)
                assertEquals("Center Y mismatch at z$zoom ($lat,$lon)", anchorY, outPx[1], 1e-3f)
            }
        }
    }

    @Test
    fun projectLatLonToMapPlaneIntoEastSouthOffsetsMatchTileCoordMathAcrossZooms() {
        val scratch = DoubleArray(2)
        val outPx = FloatArray(2)
        val anchorX = 400f
        val anchorY = 240f
        val tilePx = 256f
        val eastLat = KEM_LAT
        val eastLon = KEM_LON + 0.015
        val southLat = KEM_LAT - 0.010
        val southLon = KEM_LON

        var prevEastDx = 0f
        var prevSouthDy = 0f
        for (zoom in listOf(14, 15, 16)) {
            val (cx, cy) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, zoom.toDouble())

            // East offset -> px > anchorX, py == anchorY
            val (ex, ey) = TileCoordMath.latLonToTileDouble(eastLat, eastLon, zoom.toDouble())
            MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                eastLat, eastLon, zoom, cx, cy, anchorX, anchorY, tilePx, scratch, outPx
            )
            val expectedEastX = anchorX + ((ex - cx) * tilePx).toFloat()
            val expectedEastY = anchorY + ((ey - cy) * tilePx).toFloat()
            assertEquals("East X at z$zoom", expectedEastX, outPx[0], 1e-2f)
            assertEquals("East Y at z$zoom", expectedEastY, outPx[1], 1e-2f)
            assertTrue("East offset must be positive at z$zoom", outPx[0] > anchorX)
            val eastDx = outPx[0] - anchorX
            if (prevEastDx > 0f) {
                assertEquals("Zoom +1 must double east pixel delta", prevEastDx * 2f, eastDx, 0.05f)
            }
            prevEastDx = eastDx

            // South offset -> px == anchorX, py > anchorY
            val (sx, sy) = TileCoordMath.latLonToTileDouble(southLat, southLon, zoom.toDouble())
            MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                southLat, southLon, zoom, cx, cy, anchorX, anchorY, tilePx, scratch, outPx
            )
            assertEquals("South X at z$zoom", anchorX + ((sx - cx) * tilePx).toFloat(), outPx[0], 1e-2f)
            assertEquals("South Y at z$zoom", anchorY + ((sy - cy) * tilePx).toFloat(), outPx[1], 1e-2f)
            assertTrue("South offset must be positive at z$zoom", outPx[1] > anchorY)
            val southDy = outPx[1] - anchorY
            if (prevSouthDy > 0f) {
                assertEquals("Zoom +1 must double south pixel delta", prevSouthDy * 2f, southDy, 0.05f)
            }
            prevSouthDy = southDy
        }
    }

    @Test
    fun projectLatLonToMapPlaneIntoAntimeridianWrapAndPoleClamping() {
        val scratch = DoubleArray(2)
        val outPx = FloatArray(2)
        val zoom = 10
        val tilePx = 256f
        val anchorX = 500f
        val anchorY = 300f

        // 1. Eastward crossing across +180° / -180° antimeridian wraps shortest-path (+0.2° east)
        val (cxPos, cyPos) = TileCoordMath.latLonToTileDouble(0.0, 179.9, zoom.toDouble())
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
            0.0, -179.9, zoom, cxPos, cyPos, anchorX, anchorY, tilePx, scratch, outPx
        )
        val expectedWrapDx = (0.2 / 360.0 * (1 shl zoom) * tilePx).toFloat()
        assertEquals("Eastward antimeridian wrap", anchorX + expectedWrapDx, outPx[0], 0.1f)
        assertEquals(anchorY, outPx[1], 0.1f)

        // 2. Symmetric westward crossing (-179.9° -> +179.9°) wraps shortest-path (-0.2° west)
        val (cxNeg, cyNeg) = TileCoordMath.latLonToTileDouble(0.0, -179.9, zoom.toDouble())
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
            0.0, 179.9, zoom, cxNeg, cyNeg, anchorX, anchorY, tilePx, scratch, outPx
        )
        assertEquals("Westward antimeridian wrap", anchorX - expectedWrapDx, outPx[0], 0.1f)

        // 3. Extreme pole latitudes clamp cleanly to Web Mercator ±85.05112878° with finite pixels
        val northClampedPx = FloatArray(2)
        val northPolePx = FloatArray(2)
        val (cEqX, cEqY) = TileCoordMath.latLonToTileDouble(0.0, 0.0, 4.0)
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(85.05112878, 0.0, 4, cEqX, cEqY, anchorX, anchorY, tilePx, scratch, northClampedPx)
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(120.0, 0.0, 4, cEqX, cEqY, anchorX, anchorY, tilePx, scratch, northPolePx)
        assertTrue(northPolePx[0].isFinite() && northPolePx[1].isFinite())
        assertEquals(northClampedPx[0], northPolePx[0], 1e-3f)
        assertEquals(northClampedPx[1], northPolePx[1], 1e-3f)

        val southClampedPx = FloatArray(2)
        val southPolePx = FloatArray(2)
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(-85.05112878, 0.0, 4, cEqX, cEqY, anchorX, anchorY, tilePx, scratch, southClampedPx)
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(-120.0, 0.0, 4, cEqX, cEqY, anchorX, anchorY, tilePx, scratch, southPolePx)
        assertTrue(southPolePx[0].isFinite() && southPolePx[1].isFinite())
        assertEquals(southClampedPx[0], southPolePx[0], 1e-3f)
        assertEquals(southClampedPx[1], southPolePx[1], 1e-3f)
    }

    @Test
    fun projectLatLonToMapPlaneIntoNonFiniteInputsDoNotThrowAndBufferRecovers() {
        val scratch = DoubleArray(2)
        val outPx = FloatArray(2)
        val (cx, cy) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, 15.0)

        val hostileInputs = listOf(
            Double.NaN to KEM_LON,
            KEM_LAT to Double.NaN,
            Double.POSITIVE_INFINITY to KEM_LON,
            KEM_LAT to Double.NEGATIVE_INFINITY,
            Double.NaN to Double.POSITIVE_INFINITY
        )
        for ((badLat, badLon) in hostileInputs) {
            MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                badLat, badLon, 15, cx, cy, 400f, 200f, 256f, scratch, outPx
            )
        }
        // Non-finite center / anchor / tilePx also never throw
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
            KEM_LAT, KEM_LON, 15, Double.NaN, Double.POSITIVE_INFINITY, Float.NaN, 200f, Float.POSITIVE_INFINITY, scratch, outPx
        )

        // Subsequent valid projection into the exact same scratch/outPx buffers produces clean exact center
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
            KEM_LAT, KEM_LON, 15, cx, cy, 400f, 200f, 256f, scratch, outPx
        )
        assertEquals(400f, outPx[0], 1e-3f)
        assertEquals(200f, outPx[1], 1e-3f)
    }

    @Test
    fun projectLatLonToMapPlaneIntoReusableBuffersZeroAliasingAcross100Points() {
        val sharedScratch = DoubleArray(2)
        val sharedOut = FloatArray(2)
        val zoom = 15
        val tilePx = 256f
        val anchorX = 480f
        val anchorY = 240f
        val (cx, cy) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, zoom.toDouble())

        for (i in 0 until 100) {
            val lat = KEM_LAT + (i - 50) * 0.00035
            val lon = KEM_LON + (i - 50) * 0.00055

            MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                lat, lon, zoom, cx, cy, anchorX, anchorY, tilePx, sharedScratch, sharedOut
            )
            val freshScratch = DoubleArray(2)
            val freshOut = FloatArray(2)
            MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                lat, lon, zoom, cx, cy, anchorX, anchorY, tilePx, freshScratch, freshOut
            )

            assertEquals("Point $i X aliasing mismatch", freshOut[0], sharedOut[0], 0f)
            assertEquals("Point $i Y aliasing mismatch", freshOut[1], sharedOut[1], 0f)
            assertEquals("Point $i scratchX mismatch", freshScratch[0], sharedScratch[0], 0.0)
            assertEquals("Point $i scratchY mismatch", freshScratch[1], sharedScratch[1], 0.0)
        }
    }

    // =========================================================================
    // Group 2: MapRouteOverlayRenderer.formatRouteDistanceRu (5 tests)
    // =========================================================================

    @Test
    fun formatRouteDistanceRuSubKilometerMetersAnd10MeterRounding() {
        assertEquals("0 м", MapRouteOverlayRenderer.formatRouteDistanceRu(0.0))
        assertEquals("12 м", MapRouteOverlayRenderer.formatRouteDistanceRu(12.3))
        assertEquals("49 м", MapRouteOverlayRenderer.formatRouteDistanceRu(49.4))
        assertEquals("50 м", MapRouteOverlayRenderer.formatRouteDistanceRu(50.0))
        assertEquals("130 м", MapRouteOverlayRenderer.formatRouteDistanceRu(134.0))
        assertEquals("270 м", MapRouteOverlayRenderer.formatRouteDistanceRu(267.0))
        assertEquals("800 м", MapRouteOverlayRenderer.formatRouteDistanceRu(800.0))
    }

    @Test
    fun formatRouteDistanceRuExactTransitionBoundaries50m950m1000mAnd10km() {
        assertEquals("49 м", MapRouteOverlayRenderer.formatRouteDistanceRu(49.4))
        assertEquals("50 м", MapRouteOverlayRenderer.formatRouteDistanceRu(49.6))
        assertEquals("50 м", MapRouteOverlayRenderer.formatRouteDistanceRu(54.9))
        assertEquals("60 м", MapRouteOverlayRenderer.formatRouteDistanceRu(55.0))
        assertEquals("940 м", MapRouteOverlayRenderer.formatRouteDistanceRu(944.9))
        assertEquals("950 м", MapRouteOverlayRenderer.formatRouteDistanceRu(949.9))
        assertEquals("1.0 км", MapRouteOverlayRenderer.formatRouteDistanceRu(950.0))
        assertEquals("1.0 км", MapRouteOverlayRenderer.formatRouteDistanceRu(999.0))
        assertEquals("1.0 км", MapRouteOverlayRenderer.formatRouteDistanceRu(1_000.0))
        assertEquals("9.9 км", MapRouteOverlayRenderer.formatRouteDistanceRu(9_949.0))
        assertEquals("10.0 км", MapRouteOverlayRenderer.formatRouteDistanceRu(9_950.0))
        assertEquals("10 км", MapRouteOverlayRenderer.formatRouteDistanceRu(10_000.0))
    }

    @Test
    fun formatRouteDistanceRuFractionalUnder10KmAndWholeOver10Km() {
        val approachSequence = listOf(
            125_600.0 to "126 км",
            10_500.0 to "11 км",
            10_499.0 to "10 км",
            9_420.0 to "9.4 км",
            2_340.0 to "2.3 км",
            1_250.0 to "1.3 км",
            320.0 to "320 м",
            15.0 to "15 м",
            0.0 to "0 м"
        )
        for ((meters, expected) in approachSequence) {
            assertEquals("Distance format mismatch for ${meters}m", expected, MapRouteOverlayRenderer.formatRouteDistanceRu(meters))
        }
    }

    @Test
    fun formatRouteDistanceRuRejectsNegativeAndNonFiniteInputsSafely() {
        val invalid = listOf(-0.001, -1.0, -50_000.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        for (meters in invalid) {
            assertEquals("Invalid meters=$meters must return empty string", "", MapRouteOverlayRenderer.formatRouteDistanceRu(meters))
        }
        // Negative zero (-0.0) is finite and not < 0.0 -> safely formats "0 м"
        assertEquals("0 м", MapRouteOverlayRenderer.formatRouteDistanceRu(-0.0))
    }

    @Test
    fun formatRouteDistanceRuDeterminismAndConsistentUnitSuffix() {
        val samples = listOf(0.0, 25.0, 480.0, 950.0, 4_750.0, 18_300.0, 250_000.0)
        for (m in samples) {
            val first = MapRouteOverlayRenderer.formatRouteDistanceRu(m)
            val second = MapRouteOverlayRenderer.formatRouteDistanceRu(m)
            assertEquals(first, second)
            if (m < 950.0) {
                assertTrue("Expected meters suffix for $m: '$first'", first.endsWith(" м"))
            } else {
                assertTrue("Expected km suffix for $m: '$first'", first.endsWith(" км"))
            }
        }
    }

    // =========================================================================
    // Group 3: MapRouteOverlayRenderer.formatRouteEtaRu (5 tests)
    // =========================================================================

    @Test
    fun formatRouteEtaRuSubMinuteAndMinutesOnlyNominalValues() {
        assertEquals("1 мин", MapRouteOverlayRenderer.formatRouteEtaRu(1))
        assertEquals("1 мин", MapRouteOverlayRenderer.formatRouteEtaRu(29))
        assertEquals("1 мин", MapRouteOverlayRenderer.formatRouteEtaRu(59))
        assertEquals("1 мин", MapRouteOverlayRenderer.formatRouteEtaRu(60))
        assertEquals("2 мин", MapRouteOverlayRenderer.formatRouteEtaRu(90))
        assertEquals("12 мин", MapRouteOverlayRenderer.formatRouteEtaRu(720))
        assertEquals("45 мин", MapRouteOverlayRenderer.formatRouteEtaRu(2_700))
    }

    @Test
    fun formatRouteEtaRuExact30SecondRoundingAndHour3600SecondBoundaries() {
        assertEquals("1 мин", MapRouteOverlayRenderer.formatRouteEtaRu(89))
        assertEquals("2 мин", MapRouteOverlayRenderer.formatRouteEtaRu(90))
        assertEquals("59 мин", MapRouteOverlayRenderer.formatRouteEtaRu(3_569))
        assertEquals("1 ч", MapRouteOverlayRenderer.formatRouteEtaRu(3_570))
        assertEquals("1 ч", MapRouteOverlayRenderer.formatRouteEtaRu(3_600))
        assertEquals("1 ч", MapRouteOverlayRenderer.formatRouteEtaRu(3_629))
        assertEquals("1 ч 1 мин", MapRouteOverlayRenderer.formatRouteEtaRu(3_630))
        assertEquals("2 ч", MapRouteOverlayRenderer.formatRouteEtaRu(7_200))
        assertEquals("2 ч 1 мин", MapRouteOverlayRenderer.formatRouteEtaRu(7_260))
    }

    @Test
    fun formatRouteEtaRuNegativeZeroAndHugeSecondsHandling() {
        assertEquals("", MapRouteOverlayRenderer.formatRouteEtaRu(0))
        assertEquals("", MapRouteOverlayRenderer.formatRouteEtaRu(-1))
        assertEquals("", MapRouteOverlayRenderer.formatRouteEtaRu(-3_600))
        assertEquals("", MapRouteOverlayRenderer.formatRouteEtaRu(Int.MIN_VALUE))

        assertEquals("24 ч", MapRouteOverlayRenderer.formatRouteEtaRu(86_400))
        assertEquals("25 ч 1 мин", MapRouteOverlayRenderer.formatRouteEtaRu(90_060))
        assertEquals("100 ч", MapRouteOverlayRenderer.formatRouteEtaRu(360_000))
    }

    @Test
    fun formatRouteEtaRuCountdownSequenceFromMultiHourTripToArrival() {
        val countdown = listOf(
            9_000 to "2 ч 30 мин",
            5_400 to "1 ч 30 мин",
            3_600 to "1 ч",
            1_800 to "30 мин",
            60 to "1 мин",
            15 to "1 мин",
            0 to ""
        )
        for ((secs, expected) in countdown) {
            assertEquals("Countdown mismatch at ${secs}s", expected, MapRouteOverlayRenderer.formatRouteEtaRu(secs))
        }
    }

    @Test
    fun formatRouteEtaRuDeterminismAndExactMinuteStepConsistency() {
        for (m in 1..600) {
            val expected = when {
                m < 60 -> "$m мин"
                m % 60 == 0 -> "${m / 60} ч"
                else -> "${m / 60} ч ${m % 60} мин"
            }
            val actual1 = MapRouteOverlayRenderer.formatRouteEtaRu(m * 60)
            val actual2 = MapRouteOverlayRenderer.formatRouteEtaRu(m * 60)
            assertEquals("Minute $m formatting mismatch", expected, actual1)
            assertEquals(actual1, actual2)
        }
    }

    @Test
    fun adversarialEtaIntMaxOverflowDistanceSaturationExtremeZoomAndWrapTileDeltaX() {
        // 1. formatRouteEtaRu across (Int.MAX_VALUE - 29)..Int.MAX_VALUE must never overflow to "1 мин"
        for (offset in 0..29) {
            val sec = Int.MAX_VALUE - offset
            assertEquals("Overflow at seconds=$sec", "596523 ч 14 мин", MapRouteOverlayRenderer.formatRouteEtaRu(sec))
        }
        assertEquals("596523 ч 13 мин", MapRouteOverlayRenderer.formatRouteEtaRu(Int.MAX_VALUE - 48))

        // 2. formatRouteDistanceRu(1e15) must not saturate at Int.MAX_VALUE
        assertEquals("1000000000000 км", MapRouteOverlayRenderer.formatRouteDistanceRu(1e15))

        // 3. projectLatLonToMapPlaneInto clamps extreme intZoom (-1, 31, 32) cleanly into 0..30
        val scratch = DoubleArray(2)
        val outPx = FloatArray(2)
        for (badZoom in intArrayOf(-1, 31, 32)) {
            val safeZoom = badZoom.coerceIn(0, 30)
            val (cx, cy) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, safeZoom.toDouble())
            MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                KEM_LAT, KEM_LON, badZoom, cx, cy, 320f, 200f, 256f, scratch, outPx
            )
            assertTrue("Expected finite projection at zoom=$badZoom", outPx[0].isFinite() && outPx[1].isFinite())
            assertEquals("Center X at clamped zoom=$badZoom", 320f, outPx[0], 1e-2f)
            assertEquals("Center Y at clamped zoom=$badZoom", 200f, outPx[1], 1e-2f)
        }

        // 4. wrapTileDeltaX antimeridian car-offset parity matches projectLatLonToMapPlaneInto
        val zoom = 16
        val tilePx = 256f
        val anchorX = 400f
        val anchorY = 240f
        val (panEastX, panEastY) = TileCoordMath.latLonToTileDouble(0.0, -179.99, zoom.toDouble())
        val (carWestX, _) = TileCoordMath.latLonToTileDouble(0.0, 179.99, zoom.toDouble())
        val wrappedCarDx = MapRouteOverlayRenderer.wrapTileDeltaX(carWestX - panEastX, zoom)
        val carScreenX = anchorX + (wrappedCarDx * tilePx).toFloat()
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
            0.0, 179.99, zoom, panEastX, panEastY, anchorX, anchorY, tilePx, scratch, outPx
        )
        assertEquals("Car antimeridian wrap must match route projection", outPx[0], carScreenX, 1e-2f)
        val expectedTilesWest = -0.02 / 360.0 * (1 shl zoom)
        assertEquals(expectedTilesWest, wrappedCarDx, 1e-6)

        val (panWestX, _) = TileCoordMath.latLonToTileDouble(0.0, 179.99, zoom.toDouble())
        val (carEastX, _) = TileCoordMath.latLonToTileDouble(0.0, -179.99, zoom.toDouble())
        assertEquals(-expectedTilesWest, MapRouteOverlayRenderer.wrapTileDeltaX(carEastX - panWestX, zoom), 1e-6)
        assertTrue(MapRouteOverlayRenderer.wrapTileDeltaX(100.0, -1).isFinite())
        assertTrue(MapRouteOverlayRenderer.wrapTileDeltaX(100.0, 32).isFinite())
    }
}
