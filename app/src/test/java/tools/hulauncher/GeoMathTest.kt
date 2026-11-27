package tools.hulauncher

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

class GeoMathTest {
    @Test
    fun angleUnwrapperTakesShortestPathAcrossNorth() {
        val u = AngleUnwrapper()
        assertEquals(355.0, u.update(355.0), 1e-6)
        assertEquals(365.0, u.update(5.0), 1e-6)
        assertEquals(350.0, u.update(350.0), 1e-6)
        assertEquals(350.0, u.continuousDegrees, 1e-6)

        // Non-finite inputs must NEVER poison continuousDegrees with NaN/Infinity
        assertEquals(350.0, u.update(Double.NaN), 1e-6)
        assertEquals(350.0, u.update(Double.POSITIVE_INFINITY), 1e-6)
        assertEquals(350.0, u.continuousDegrees, 1e-6)
        assertEquals(360.0, u.update(0.0), 1e-6)
    }

    @Test
    fun bearingEmaFilterRespectsDeadbandAndWrapsSmoothly() {
        val filter = BearingEmaFilter(alpha = 0.25, minSpeedKmh = 3.0)
        assertEquals(355.0, filter.update(355.0, 20.0), 1e-6)

        // Below 3.0 km/h deadband must freeze heading to avoid stoplight jitter
        assertEquals(355.0, filter.update(120.0, 1.5), 1e-6)
        assertEquals(355.0, filter.update(90.0, 2.99), 1e-6)

        // Crossing 0° from 355° toward 15° (delta = +20°, 0.25 * 20 = +5° -> 0°)
        assertEquals(0.0, filter.update(15.0, 40.0), 1e-6)

        // Invalid inputs keep current value
        assertEquals(0.0, filter.update(Double.NaN, 40.0), 1e-6)
        assertEquals(0.0, filter.update(90.0, 40.0, hasBearing = false), 1e-6)
    }

    @Test
    fun tileCoordMathMatchesKemerovoSlippyAndTmsSymmetry() {
        val kemLat = 55.354968
        val kemLon = 86.087314
        val tile11 = TileCoordMath.latLonToTile(kemLat, kemLon, 11)
        assertEquals(11, tile11.z)
        assertEquals(1513, tile11.x)
        assertEquals(644, tile11.y)

        // TMS flip must be an exact involution
        val tms = TileCoordMath.osmYToTmsY(11, tile11.y)
        assertEquals(tile11.y, TileCoordMath.osmYToTmsY(11, tms))
        assertEquals((1 shl 11) - 1 - 644, tms)
    }

    @Test
    fun haversineMatchesSiberiaIntercityDistances() {
        // Kemerovo -> Novosibirsk ~ 203 km straight line
        val kemToNskKm = TileCoordMath.haversineMeters(55.354968, 86.087314, 55.008353, 82.935733) / 1000.0
        assertTrue("Expected ~203 km, got $kemToNskKm", kemToNskKm in 195.0..215.0)

        // Kemerovo -> Tomsk ~ 148 km straight line
        val kemToTomskKm = TileCoordMath.haversineMeters(55.354968, 86.087314, 56.484640, 84.947649) / 1000.0
        assertTrue("Expected ~148 km, got $kemToTomskKm", kemToTomskKm in 138.0..158.0)
    }

    @Test
    fun russianCompassLabelsCoverAll8Directions() {
        assertEquals("С", TileCoordMath.headingToRussianCompass(0.0))
        assertEquals("СВ", TileCoordMath.headingToRussianCompass(45.0))
        assertEquals("В", TileCoordMath.headingToRussianCompass(90.0))
        assertEquals("ЮВ", TileCoordMath.headingToRussianCompass(135.0))
        assertEquals("Ю", TileCoordMath.headingToRussianCompass(180.0))
        assertEquals("ЮЗ", TileCoordMath.headingToRussianCompass(225.0))
        assertEquals("З", TileCoordMath.headingToRussianCompass(270.0))
        assertEquals("СЗ", TileCoordMath.headingToRussianCompass(315.0))
    }

    @Test
    fun frustumCullerBoundsVisibleTilesToAtMost36OnTilted720pViewport() {
        val zoom = 16
        val (centerTx, centerTy) = TileCoordMath.latLonToTileDouble(55.354968, 86.087314, zoom.toDouble())
        val carTile = TileCoordMath.latLonToTile(55.354968, 86.087314, zoom)
        val testBearings = listOf(0f, 37f, 90f, 135f, 215f, 315f)

        // 1. Full 1280x720 @ 213 dpi YT5760B viewport (256dp tile = 340.8px) -> strictly <= 36 tiles at all headings
        val density213 = 213f / 160f
        val tilePx213 = 256f * density213
        for (bearing in testBearings) {
            val w = 1280f
            val h = 720f
            val anchorX = w * 0.50f
            val anchorY = h * 0.65f
            val quad = MapFrustumCuller.projectScreenCornersToMapPlane(
                widthPx = w,
                heightPx = h,
                anchorX = anchorX,
                anchorY = anchorY,
                tiltDeg = 44f,
                bearingDeg = bearing
            )
            val bounds = MapFrustumCuller.computeVisibleBounds(
                invQuadPx = quad,
                anchorX = anchorX,
                anchorY = anchorY,
                centerTileX = centerTx,
                centerTileY = centerTy,
                tilePx = tilePx213,
                zoom = zoom
            )
            var drawnCount = 0
            var containsCarTile = false
            for (ty in bounds.minTy..bounds.maxTy) {
                val top = anchorY + ((ty - centerTy) * tilePx213).toFloat()
                for (tx in bounds.minTx..bounds.maxTx) {
                    val left = anchorX + ((tx - centerTx) * tilePx213).toFloat()
                    if (MapFrustumCuller.tileIntersectsQuad(left, top, left + tilePx213, top + tilePx213, quad)) {
                        drawnCount++
                        if (tx == carTile.x && ty == carTile.y) containsCarTile = true
                    }
                }
            }
            assertTrue("Bearing $bearing must include car tile", containsCarTile)
            assertTrue(
                "Bearing $bearing drew $drawnCount tiles (expected 1..36 on tilted 1280x720@213dpi)",
                drawnCount in 1..36
            )
        }

        // 2. Dashboard map card (640x400 px) and full-content width (1240x460 px) even at unscaled 256px tiles -> <= 36
        for ((w, h) in listOf(640f to 400f, 1240f to 460f)) {
            val anchorX = w * 0.50f
            val anchorY = h * 0.65f
            for (bearing in testBearings) {
                val quad = MapFrustumCuller.projectScreenCornersToMapPlane(
                    widthPx = w,
                    heightPx = h,
                    anchorX = anchorX,
                    anchorY = anchorY,
                    tiltDeg = 44f,
                    bearingDeg = bearing
                )
                val bounds = MapFrustumCuller.computeVisibleBounds(
                    invQuadPx = quad,
                    anchorX = anchorX,
                    anchorY = anchorY,
                    centerTileX = centerTx,
                    centerTileY = centerTy,
                    tilePx = 256f,
                    zoom = zoom
                )
                var drawnCount = 0
                var containsCarTile = false
                for (ty in bounds.minTy..bounds.maxTy) {
                    val top = anchorY + ((ty - centerTy) * 256f).toFloat()
                    for (tx in bounds.minTx..bounds.maxTx) {
                        val left = anchorX + ((tx - centerTx) * 256f).toFloat()
                        if (MapFrustumCuller.tileIntersectsQuad(left, top, left + 256f, top + 256f, quad)) {
                            drawnCount++
                            if (tx == carTile.x && ty == carTile.y) containsCarTile = true
                        }
                    }
                }
                assertTrue("Card ${w}x${h} bearing $bearing must include car tile", containsCarTile)
                assertTrue(
                    "Card ${w}x${h} bearing $bearing drew $drawnCount tiles (expected 1..36)",
                    drawnCount in 1..36
                )
            }
        }

        // Degenerate / empty quad falls back cleanly to safe finite bounds
        val fallback = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = FloatArray(0),
            anchorX = 640f,
            anchorY = 468f,
            centerTileX = centerTx,
            centerTileY = centerTy,
            tilePx = 256f,
            zoom = zoom
        )
        assertTrue(fallback.maxTx - fallback.minTx == 4)
        assertTrue(fallback.maxTy - fallback.minTy == 4)
    }

    @Test
    fun ancestorWalkReachesZoom6FromZoom17AndZoom18WithValidCropSpecs() {
        val z18Tile = TileCoordMath.latLonToTile(55.354968, 86.087314, 18)
        val z6Expected = TileCoordMath.latLonToTile(55.354968, 86.087314, 6)

        val z6From18 = TileAncestorMath.computeCropSpec(z18Tile, step = 12, tileW = 256, tileH = 256)
        assertNotNull("z18 must walk 12 steps down to z6", z6From18)
        assertEquals(z6Expected, z6From18!!.ancestorKey)
        assertTrue(z6From18.left in 0 until z6From18.right && z6From18.right <= 256)
        assertTrue(z6From18.top in 0 until z6From18.bottom && z6From18.bottom <= 256)

        // Walking below z6 must stop cleanly
        assertNull(TileAncestorMath.ancestorKeyForStep(z18Tile, step = 13))

        val z17Tile = TileCoordMath.latLonToTile(55.354968, 86.087314, 17)
        val z6From17 = TileAncestorMath.computeCropSpec(z17Tile, step = 11, tileW = 256, tileH = 256)
        assertNotNull("z17 must walk 11 steps down to z6", z6From17)
        assertEquals(z6Expected, z6From17!!.ancestorKey)
        assertNull(TileAncestorMath.ancestorKeyForStep(z17Tile, step = 12))

        // Exact 1-step quadrant crop check
        val parentCrop = TileAncestorMath.computeCropSpec(TileKey(z = 10, x = 101, y = 203), step = 1)!!
        assertEquals(TileKey(9, 50, 101), parentCrop.ancestorKey)
        assertEquals(128, parentCrop.left)
        assertEquals(128, parentCrop.top)
        assertEquals(256, parentCrop.right)
        assertEquals(256, parentCrop.bottom)
    }

    @Test
    fun angleUnwrapperResetConstructorNanAndStaticHelpers() {
        assertEquals(0.0, AngleUnwrapper(Double.NaN).continuousDegrees, 1e-6)
        assertEquals(0.0, AngleUnwrapper(Double.POSITIVE_INFINITY).continuousDegrees, 1e-6)

        val u = AngleUnwrapper()
        u.reset(-30.0)
        assertEquals(330.0, u.continuousDegrees, 1e-6)
        u.reset(Double.NaN)
        u.reset(Double.NEGATIVE_INFINITY)
        assertEquals(330.0, u.continuousDegrees, 1e-6)
        assertEquals(370.0, u.update(10.0), 1e-6)

        // Exact ±180° wrap takes +180° consistently
        u.reset(0.0)
        assertEquals(180.0, u.update(180.0), 1e-6)
        assertEquals(360.0, u.update(0.0), 1e-6)

        assertEquals(359.0, AngleUnwrapper.normalizeAngle360(-1.0), 1e-6)
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(-360.0), 1e-6)
        assertEquals(355.0, AngleUnwrapper.normalizeAngle360(-725.0), 1e-6)
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(720.0), 1e-6)
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(Double.NaN), 1e-6)
        assertEquals(0.0, AngleUnwrapper.normalizeAngle360(Double.POSITIVE_INFINITY), 1e-6)

        assertEquals(180.0, AngleUnwrapper.shortestSignedDelta(0.0, 180.0), 1e-6)
        assertEquals(180.0, AngleUnwrapper.shortestSignedDelta(180.0, 0.0), 1e-6)
        assertEquals(-179.0, AngleUnwrapper.shortestSignedDelta(10.0, 191.0), 1e-6)
        assertEquals(0.0, AngleUnwrapper.shortestSignedDelta(Double.NaN, 10.0), 1e-6)
        assertEquals(0.0, AngleUnwrapper.shortestSignedDelta(10.0, Double.POSITIVE_INFINITY), 1e-6)
    }

    @Test
    fun bearingEmaFilterResetExactSpeedThresholdNonFiniteAndReverseWrap() {
        val filter = BearingEmaFilter(alpha = 0.25, minSpeedKmh = 3.0)
        filter.reset(-10.0)
        assertEquals(350.0, filter.currentBearingDeg, 1e-6)
        filter.reset(Double.NaN)
        assertEquals(350.0, filter.currentBearingDeg, 1e-6)

        // Exact minSpeedKmh (3.0) MUST update (not frozen)
        filter.reset(5.0)
        assertEquals(0.0, filter.update(345.0, 3.0), 1e-6)
        // Reverse wrap across 0°: 0° -> 340° (delta=-20°, 0.25*-20 = -5° -> 355°)
        assertEquals(355.0, filter.update(340.0, 20.0), 1e-6)

        // Non-finite speed keeps current bearing unchanged
        assertEquals(355.0, filter.update(90.0, Double.NaN), 1e-6)
        assertEquals(355.0, filter.update(90.0, Double.POSITIVE_INFINITY), 1e-6)
        assertEquals(355.0, filter.update(90.0, Double.NEGATIVE_INFINITY), 1e-6)
    }

    @Test
    fun tileCoordMathClampLatWrapLonZeroAllocIntoAndWrapTileX() {
        assertEquals(85.05112878, TileCoordMath.clampLat(90.0), 1e-8)
        assertEquals(-85.05112878, TileCoordMath.clampLat(-90.0), 1e-8)
        assertEquals(55.35, TileCoordMath.clampLat(55.35), 1e-8)

        assertEquals(-180.0, TileCoordMath.wrapLon(180.0), 1e-6)
        assertEquals(-180.0, TileCoordMath.wrapLon(-180.0), 1e-6)
        assertEquals(-180.0, TileCoordMath.wrapLon(540.0), 1e-6)
        assertEquals(-180.0, TileCoordMath.wrapLon(-540.0), 1e-6)
        assertEquals(-179.0, TileCoordMath.wrapLon(181.0), 1e-6)
        assertEquals(179.0, TileCoordMath.wrapLon(-181.0), 1e-6)

        val out = DoubleArray(2)
        TileCoordMath.latLonToTileInto(0.0, 0.0, 1.0, out)
        assertEquals(1.0, out[0], 1e-6)
        assertEquals(1.0, out[1], 1e-6)
        val pair = TileCoordMath.latLonToTileDouble(55.354968, 86.087314, 12.0)
        TileCoordMath.latLonToTileInto(55.354968, 86.087314, 12.0, out)
        assertEquals(pair.first, out[0], 1e-9)
        assertEquals(pair.second, out[1], 1e-9)

        assertEquals(3, TileCoordMath.wrapTileX(2, -1))
        assertEquals(3, TileCoordMath.wrapTileX(2, -5))
        assertEquals(0, TileCoordMath.wrapTileX(2, 4))
        assertEquals(0, TileCoordMath.wrapTileX(0, -3))
    }

    @Test
    fun haversineZeroDistanceAndAntipodalPoints() {
        assertEquals(0.0, TileCoordMath.haversineMeters(55.354968, 86.087314, 55.354968, 86.087314), 1e-6)
        val halfCircumference = Math.PI * 6_371_000.0
        assertEquals(halfCircumference, TileCoordMath.haversineMeters(0.0, 0.0, 0.0, 180.0), 10.0)
        assertEquals(halfCircumference, TileCoordMath.haversineMeters(90.0, 0.0, -90.0, 0.0), 10.0)
    }

    @Test
    fun headingToRussianCompassExactSectorEdgesNegativesAndNan() {
        assertEquals("С", TileCoordMath.headingToRussianCompass(22.49))
        assertEquals("СВ", TileCoordMath.headingToRussianCompass(22.5))
        assertEquals("СВ", TileCoordMath.headingToRussianCompass(67.49))
        assertEquals("В", TileCoordMath.headingToRussianCompass(67.5))
        assertEquals("ЮВ", TileCoordMath.headingToRussianCompass(112.5))
        assertEquals("Ю", TileCoordMath.headingToRussianCompass(157.5))
        assertEquals("ЮЗ", TileCoordMath.headingToRussianCompass(202.5))
        assertEquals("З", TileCoordMath.headingToRussianCompass(247.5))
        assertEquals("СЗ", TileCoordMath.headingToRussianCompass(292.5))
        assertEquals("СЗ", TileCoordMath.headingToRussianCompass(337.49))
        assertEquals("С", TileCoordMath.headingToRussianCompass(337.5))
        assertEquals("СЗ", TileCoordMath.headingToRussianCompass(-45.0))
        assertEquals("З", TileCoordMath.headingToRussianCompass(-90.0))
        assertEquals("С", TileCoordMath.headingToRussianCompass(Double.NaN))
    }

    @Test
    fun frustumCullerSatDiamondSeparationAndInvalidQuadFailOpen() {
        // Diamond centered at (100,100) with AABB [0..200, 0..200]
        val diamond = floatArrayOf(100f, 0f, 200f, 100f, 100f, 200f, 0f, 100f)
        // Corner rect overlaps AABB [0..200] but is strictly separated by diagonal edge (0,100)-(100,0)
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 40f, 40f, diamond))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(160f, 160f, 200f, 200f, diamond))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(90f, 90f, 110f, 110f, diamond))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 45f, 55f, 55f, diamond))

        // Invalid short or non-finite quads fail open (return true) so tiles never disappear
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, 10f, FloatArray(4)))
        val nanQuad = diamond.copyOf().apply { this[3] = Float.NaN }
        assertTrue(MapFrustumCuller.tileIntersectsQuad(999f, 999f, 1010f, 1010f, nanQuad))
        val infQuad = diamond.copyOf().apply { this[0] = Float.POSITIVE_INFINITY }
        assertTrue(MapFrustumCuller.tileIntersectsQuad(999f, 999f, 1010f, 1010f, infQuad))
    }

    @Test
    fun frustumCullerComputeVisibleBoundsClampsTilePxMaxHalfSpanAndTilts() {
        val validQuad = floatArrayOf(0f, 0f, 1280f, 0f, 1280f, 720f, 0f, 720f)
        val tinyTile = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = validQuad,
            anchorX = 640f,
            anchorY = 360f,
            centerTileX = 100.5,
            centerTileY = 100.5,
            tilePx = 1f,
            zoom = 10,
            maxHalfSpanTiles = 1
        )
        assertEquals(99, tinyTile.minTx)
        assertEquals(101, tinyTile.maxTx)
        assertEquals(99, tinyTile.minTy)
        assertEquals(101, tinyTile.maxTy)

        // Huge quad clamped strictly to maxHalfSpanTiles
        val hugeQuad = floatArrayOf(-50_000f, -50_000f, 50_000f, -50_000f, 50_000f, 50_000f, -50_000f, 50_000f)
        val clamped = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = hugeQuad,
            anchorX = 640f,
            anchorY = 360f,
            centerTileX = 50.5,
            centerTileY = 1.5,
            tilePx = 256f,
            zoom = 10,
            maxHalfSpanTiles = 3
        )
        assertEquals(47, clamped.minTx)
        assertEquals(53, clamped.maxTx)
        assertEquals(0, clamped.minTy)
        assertEquals(4, clamped.maxTy)

        // 2D tilt=0 bearing=0 reproduces screen corners identically
        val flat = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 1280f,
            heightPx = 720f,
            anchorX = 640f,
            anchorY = 360f,
            tiltDeg = 0f,
            bearingDeg = 0f
        )
        assertEquals(0f, flat[0], 1e-3f)
        assertEquals(0f, flat[1], 1e-3f)
        assertEquals(1280f, flat[4], 1e-3f)
        assertEquals(720f, flat[5], 1e-3f)

        // Extreme tilt forcing denom <= 1 stays strictly finite
        val extreme = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 1280f,
            heightPx = 720f,
            anchorX = 640f,
            anchorY = 680f,
            tiltDeg = 89f,
            bearingDeg = 45f,
            cameraLocationZ = -1f
        )
        assertTrue(extreme.all { it.isFinite() })
    }

    @Test
    fun tileAncestorMathStepZeroNegativeFourQuadrantsAndDeepStepNonDegenerate() {
        val sample = TileKey(z = 12, x = 100, y = 200)
        assertNull(TileAncestorMath.ancestorKeyForStep(sample, step = 0))
        assertNull(TileAncestorMath.ancestorKeyForStep(sample, step = -2))
        assertNull(TileAncestorMath.computeCropSpec(sample, step = 0))

        // All 4 sub-quadrants at step=1 on 256x256 ancestor
        val q00 = TileAncestorMath.computeCropSpec(TileKey(10, 20, 40), step = 1)!!
        assertEquals(listOf(0, 0, 128, 128), listOf(q00.left, q00.top, q00.right, q00.bottom))
        val q10 = TileAncestorMath.computeCropSpec(TileKey(10, 21, 40), step = 1)!!
        assertEquals(listOf(128, 0, 256, 128), listOf(q10.left, q10.top, q10.right, q10.bottom))
        val q01 = TileAncestorMath.computeCropSpec(TileKey(10, 20, 41), step = 1)!!
        assertEquals(listOf(0, 128, 128, 256), listOf(q01.left, q01.top, q01.right, q01.bottom))
        val q11 = TileAncestorMath.computeCropSpec(TileKey(10, 21, 41), step = 1)!!
        assertEquals(listOf(128, 128, 256, 256), listOf(q11.left, q11.top, q11.right, q11.bottom))

        // Deep step=12 at max sub-tile corner (4095, 4095) produces strictly non-degenerate >=1px crop inside 0..256
        val deepCorner = TileAncestorMath.computeCropSpec(TileKey(18, 4095, 4095), step = 12, tileW = 256, tileH = 256)!!
        assertEquals(TileKey(6, 0, 0), deepCorner.ancestorKey)
        assertTrue(deepCorner.left in 0 until deepCorner.right && deepCorner.right <= 256)
        assertTrue(deepCorner.top in 0 until deepCorner.bottom && deepCorner.bottom <= 256)
    }
}
