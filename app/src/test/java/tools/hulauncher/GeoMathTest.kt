package tools.hulauncher

import org.junit.Assert.assertEquals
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
}
