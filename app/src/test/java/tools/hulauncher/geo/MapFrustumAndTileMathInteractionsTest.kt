package tools.hulauncher.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.ui.map.MapFrustumCuller
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileKey
import kotlin.math.abs

class MapFrustumAndTileMathInteractionsTest {

    // -------------------------------------------------------------------------
    // Group 1: MapFrustumCuller.computeVisibleBoundsInto / computeVisibleBounds (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun computeVisibleBounds_nominalTopDownAndTilted3DViewportCoversExpectedTiles() {
        val topDownQuad = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 512f,
            heightPx = 512f,
            anchorX = 256f,
            anchorY = 256f,
            tiltDeg = 0f,
            bearingDeg = 0f
        )
        val topDown = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = topDownQuad,
            anchorX = 256f,
            anchorY = 256f,
            centerTileX = 100.5,
            centerTileY = 200.5,
            tilePx = 256f,
            zoom = 12
        )
        // [-256, +256] around center 100.5 / 200.5 with tilePx=256 => [99.5, 101.5] => tiles 99..101
        assertEquals(99, topDown.minTx)
        assertEquals(101, topDown.maxTx)
        assertEquals(199, topDown.minTy)
        assertEquals(201, topDown.maxTy)

        val tiltedQuad = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 640f,
            heightPx = 480f,
            anchorX = 320f,
            anchorY = 320f,
            tiltDeg = 44f,
            bearingDeg = 0f
        )
        val tilted = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = tiltedQuad,
            anchorX = 320f,
            anchorY = 320f,
            centerTileX = 500.5,
            centerTileY = 500.5,
            tilePx = 256f,
            zoom = 12
        )
        assertTrue(tilted.minTx <= 500 && tilted.maxTx >= 500)
        assertTrue("3D tilt must see farther north (smaller minTy)", tilted.minTy < 500)
        assertTrue(tilted.maxTy >= 500)
    }

    @Test
    fun computeVisibleBounds_poleClampingZoomZeroAndMaxHalfSpanBoundaries() {
        val hugeQuad = floatArrayOf(-50_000f, -50_000f, 50_000f, -50_000f, 50_000f, 50_000f, -50_000f, 50_000f)

        // North pole boundary (centerTileY = 0.2, zoom = 8, maxIdx = 255)
        val northPole = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = hugeQuad,
            anchorX = 0f,
            anchorY = 0f,
            centerTileX = 10.5,
            centerTileY = 0.2,
            tilePx = 256f,
            zoom = 8,
            maxHalfSpanTiles = 4
        )
        assertEquals(6, northPole.minTx)
        assertEquals(14, northPole.maxTx)
        assertEquals(0, northPole.minTy)
        assertEquals(4, northPole.maxTy)

        // South pole boundary (centerTileY = 255.8, zoom = 8, maxIdx = 255)
        val southPole = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = hugeQuad,
            anchorX = 0f,
            anchorY = 0f,
            centerTileX = 10.5,
            centerTileY = 255.8,
            tilePx = 256f,
            zoom = 8,
            maxHalfSpanTiles = 4
        )
        assertEquals(251, southPole.minTy)
        assertEquals(255, southPole.maxTy)

        // Zoom 0 forces Y to [0, 0] while X respects maxHalfSpanTiles
        val z0 = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = hugeQuad,
            anchorX = 0f,
            anchorY = 0f,
            centerTileX = 0.5,
            centerTileY = 0.5,
            tilePx = 256f,
            zoom = 0,
            maxHalfSpanTiles = 0
        )
        assertEquals(0, z0.minTx)
        assertEquals(0, z0.maxTx)
        assertEquals(0, z0.minTy)
        assertEquals(0, z0.maxTy)
    }

    @Test
    fun computeVisibleBounds_shortArrayNonFiniteQuadTinyTilePxAndNegativeSpanFallback() {
        val shortQuad = floatArrayOf(0f, 0f, 100f, 100f)
        val fromShort = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = shortQuad,
            anchorX = 100f,
            anchorY = 100f,
            centerTileX = 50.5,
            centerTileY = 50.5,
            tilePx = 256f,
            zoom = 10,
            maxHalfSpanTiles = 5
        )
        // Fallback span is min(2, span) = 2
        assertEquals(48, fromShort.minTx)
        assertEquals(52, fromShort.maxTx)
        assertEquals(48, fromShort.minTy)
        assertEquals(52, fromShort.maxTy)

        val nanQuad = floatArrayOf(0f, 0f, Float.NaN, 0f, 100f, 100f, 0f, 100f)
        val fromNan = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = nanQuad,
            anchorX = 50f,
            anchorY = 50f,
            centerTileX = 50.5,
            centerTileY = 50.5,
            tilePx = 256f,
            zoom = 10,
            maxHalfSpanTiles = 1
        )
        assertEquals(49, fromNan.minTx)
        assertEquals(51, fromNan.maxTx)

        // tilePx <= 1f triggers fallback
        val tinyTile = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f),
            anchorX = 50f,
            anchorY = 50f,
            centerTileX = 20.5,
            centerTileY = 20.5,
            tilePx = 1f,
            zoom = 10,
            maxHalfSpanTiles = -3
        )
        // Negative maxHalfSpanTiles coerces to 0 -> single center tile
        assertEquals(20, tinyTile.minTx)
        assertEquals(20, tinyTile.maxTx)
        assertEquals(20, tinyTile.minTy)
        assertEquals(20, tinyTile.maxTy)
    }

    @Test
    fun computeVisibleBoundsInto_reusedIntArrayAcrossPanAndZoomSequence() {
        val out = IntArray(4) { -999 }
        val quad = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 600f,
            heightPx = 400f,
            anchorX = 300f,
            anchorY = 260f,
            tiltDeg = 44f,
            bearingDeg = 35f
        )

        for (step in 0 until 8) {
            val zoom = 8 + step
            val center = (1 shl (zoom - 1)) + 0.35 * step
            MapFrustumCuller.computeVisibleBoundsInto(
                invQuadPx = quad,
                anchorX = 300f,
                anchorY = 260f,
                centerTileX = center,
                centerTileY = center,
                tilePx = 256f,
                zoom = zoom,
                outBounds = out
            )
            val maxIdx = (1 shl zoom) - 1
            assertTrue("minTx <= maxTx at step $step", out[0] <= out[1])
            assertTrue("minTy <= maxTy at step $step", out[2] <= out[3])
            assertTrue("minTy in [0, maxIdx]", out[2] in 0..maxIdx)
            assertTrue("maxTy in [0, maxIdx]", out[3] in 0..maxIdx)
        }
    }

    @Test
    fun computeVisibleBoundsInto_matchesAllocatingVariantBitForBit() {
        val out = IntArray(4)
        val bearings = floatArrayOf(0f, 45f, 123f, 270f, 359f)
        val tilts = floatArrayOf(0f, 25f, 44f, 58f)
        for (tilt in tilts) {
            for (bearing in bearings) {
                val quad = MapFrustumCuller.projectScreenCornersToMapPlane(
                    widthPx = 800f,
                    heightPx = 480f,
                    anchorX = 400f,
                    anchorY = 300f,
                    tiltDeg = tilt,
                    bearingDeg = bearing
                )
                MapFrustumCuller.computeVisibleBoundsInto(
                    invQuadPx = quad,
                    anchorX = 400f,
                    anchorY = 300f,
                    centerTileX = 1200.7,
                    centerTileY = 780.2,
                    tilePx = 256f,
                    zoom = 12,
                    outBounds = out,
                    maxHalfSpanTiles = 5
                )
                val allocated = MapFrustumCuller.computeVisibleBounds(
                    invQuadPx = quad,
                    anchorX = 400f,
                    anchorY = 300f,
                    centerTileX = 1200.7,
                    centerTileY = 780.2,
                    tilePx = 256f,
                    zoom = 12,
                    maxHalfSpanTiles = 5
                )
                assertEquals(allocated.minTx, out[0])
                assertEquals(allocated.maxTx, out[1])
                assertEquals(allocated.minTy, out[2])
                assertEquals(allocated.maxTy, out[3])
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: MapFrustumCuller.tileIntersectsQuad (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun tileIntersectsQuad_separatesInsideOutsideAndRotatedDiamondCornerRejection() {
        // Diamond centered at (100, 100) with radius 100: (100,0), (200,100), (100,200), (0,100)
        val diamond = floatArrayOf(100f, 0f, 200f, 100f, 100f, 200f, 0f, 100f)

        // Strictly inside diamond center
        assertTrue(MapFrustumCuller.tileIntersectsQuad(80f, 80f, 120f, 120f, diamond))
        // Strictly outside AABB
        assertFalse(MapFrustumCuller.tileIntersectsQuad(210f, 80f, 250f, 120f, diamond))
        // Inside AABB [0..200, 0..200] top-left corner, but strictly outside the rotated diamond edge!
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 40f, 40f, diamond))
        // Inside AABB bottom-right corner, outside diamond
        assertFalse(MapFrustumCuller.tileIntersectsQuad(160f, 160f, 200f, 200f, diamond))
        // Crosses the top-left diagonal edge x + y = 100 (contains (50, 50))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(40f, 40f, 60f, 60f, diamond))
    }

    @Test
    fun tileIntersectsQuad_exactEdgeAndVertexGrazingReturnsTrueWhileEpsilonOutsideFalse() {
        val square = floatArrayOf(100f, 100f, 200f, 100f, 200f, 200f, 100f, 200f)

        // Grazing right edge at x=100
        assertTrue(MapFrustumCuller.tileIntersectsQuad(50f, 120f, 100f, 180f, square))
        // Grazing single corner vertex (200, 200)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(200f, 200f, 250f, 250f, square))
        // 0.01 px clear of left edge -> false
        assertFalse(MapFrustumCuller.tileIntersectsQuad(50f, 120f, 99.99f, 180f, square))

        // Grazing diagonal diamond edge at exact midpoint (50, 50)
        val diamond = floatArrayOf(100f, 0f, 200f, 100f, 100f, 200f, 0f, 100f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 50f, 50f, diamond))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 49.9f, 49.9f, diamond))
    }

    @Test
    fun tileIntersectsQuad_shortNonFiniteAndDegenerateCollapsedQuadsSafe() {
        // Short array & non-finite coords fail-safe to true so tiles aren't erroneously culled
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, 10f, floatArrayOf(0f, 0f, 1f, 1f)))
        assertTrue(
            MapFrustumCuller.tileIntersectsQuad(
                0f, 0f, 10f, 10f,
                floatArrayOf(0f, 0f, Float.NaN, 0f, 10f, 10f, 0f, 10f)
            )
        )
        assertTrue(
            MapFrustumCuller.tileIntersectsQuad(
                0f, 0f, 10f, 10f,
                floatArrayOf(0f, 0f, Float.POSITIVE_INFINITY, 0f, 10f, 10f, 0f, 10f)
            )
        )

        // Degenerate single-point quad at (50, 50): intersects containing tile, misses distant tile
        val pointQuad = floatArrayOf(50f, 50f, 50f, 50f, 50f, 50f, 50f, 50f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(40f, 40f, 60f, 60f, pointQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(70f, 70f, 90f, 90f, pointQuad))
    }

    @Test
    fun tileIntersectsQuad_movingViewportPanEntersStaysAndExitsTile() {
        val tileLeft = 400f
        val tileTop = 100f
        val tileRight = 500f
        val tileBottom = 200f

        val states = mutableListOf<Boolean>()
        for (xOffset in 0..800 step 50) {
            val quad = floatArrayOf(
                xOffset.toFloat(), 110f,
                xOffset + 150f, 110f,
                xOffset + 150f, 190f,
                xOffset.toFloat(), 190f
            )
            states.add(MapFrustumCuller.tileIntersectsQuad(tileLeft, tileTop, tileRight, tileBottom, quad))
        }
        // Must start outside, enter for a contiguous block, then exit cleanly
        assertFalse(states.first())
        assertFalse(states.last())
        val firstHit = states.indexOfFirst { it }
        val lastHit = states.indexOfLast { it }
        assertTrue(firstHit > 0 && lastHit > firstHit)
        for (i in firstHit..lastHit) {
            assertTrue("Expected contiguous intersection at index $i", states[i])
        }
    }

    @Test
    fun tileIntersectsQuad_windingInvarianceCwVsCcwAndDeterminism() {
        val cw = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 640f,
            heightPx = 480f,
            anchorX = 320f,
            anchorY = 300f,
            tiltDeg = 44f,
            bearingDeg = 63f
        )
        // Reverse vertex order to opposite winding: (3, 2, 1, 0)
        val ccw = floatArrayOf(cw[6], cw[7], cw[4], cw[5], cw[2], cw[3], cw[0], cw[1])
        // Cyclic shift: (1, 2, 3, 0)
        val shifted = floatArrayOf(cw[2], cw[3], cw[4], cw[5], cw[6], cw[7], cw[0], cw[1])

        for (gx in -400..1000 step 100) {
            for (gy in -400..800 step 100) {
                val l = gx.toFloat()
                val t = gy.toFloat()
                val r = l + 100f
                val b = t + 100f
                val expected = MapFrustumCuller.tileIntersectsQuad(l, t, r, b, cw)
                assertEquals("CW vs CCW mismatch at ($gx,$gy)", expected, MapFrustumCuller.tileIntersectsQuad(l, t, r, b, ccw))
                assertEquals("CW vs shifted mismatch at ($gx,$gy)", expected, MapFrustumCuller.tileIntersectsQuad(l, t, r, b, shifted))
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 3: MapFrustumCuller.projectScreenCornersToMapPlane (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun projectScreenCornersToMapPlane_zeroTiltIsIdentityAndTilted45FormsWideningTrapezoid() {
        val flat = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 800f,
            heightPx = 480f,
            anchorX = 400f,
            anchorY = 240f,
            tiltDeg = 0f,
            bearingDeg = 0f
        )
        assertEquals(8, flat.size)
        assertEquals(0f, flat[0], 1e-3f)
        assertEquals(0f, flat[1], 1e-3f)
        assertEquals(800f, flat[2], 1e-3f)
        assertEquals(0f, flat[3], 1e-3f)
        assertEquals(800f, flat[4], 1e-3f)
        assertEquals(480f, flat[5], 1e-3f)
        assertEquals(0f, flat[6], 1e-3f)
        assertEquals(480f, flat[7], 1e-3f)

        val tilted = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 800f,
            heightPx = 480f,
            anchorX = 400f,
            anchorY = 300f,
            tiltDeg = 45f,
            bearingDeg = 0f
        )
        val topSpan = abs(tilted[2] - tilted[0])
        val bottomSpan = abs(tilted[4] - tilted[6])
        assertTrue("Horizon edge ($topSpan) must be wider than near edge ($bottomSpan)", topSpan > bottomSpan)
        assertTrue("Top Y must extend farther north than 0", tilted[1] < 0f)
        assertEquals(tilted[1], tilted[3], 1e-3f)
        assertEquals(tilted[5], tilted[7], 1e-3f)
    }

    @Test
    fun projectScreenCornersToMapPlane_horizonClampZeroViewportAndZeroCameraZBoundaries() {
        // Zero viewport collapses all 4 corners to anchor (0, 0)
        val zero = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 0f,
            heightPx = 0f,
            anchorX = 0f,
            anchorY = 0f,
            tiltDeg = 44f,
            bearingDeg = 90f
        )
        for (v in zero) {
            assertEquals(0f, v, 1e-4f)
        }

        // cameraLocationZ = 0f -> focal = 0 -> denom <= 1.0 fallback (no division by zero or Infinity)
        val zeroCam = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 400f,
            heightPx = 300f,
            anchorX = 200f,
            anchorY = 150f,
            tiltDeg = 45f,
            bearingDeg = 0f,
            cameraLocationZ = 0f
        )
        for (v in zeroCam) {
            assertTrue("Expected finite fallback coord, got $v", v.isFinite())
        }

        // Extreme tilt near 89° triggers denom <= 1.0 horizon clamp safely
        val nearHorizon = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 1024f,
            heightPx = 600f,
            anchorX = 512f,
            anchorY = 500f,
            tiltDeg = 89f,
            bearingDeg = 0f
        )
        for (v in nearHorizon) {
            assertTrue("Near-horizon projection must stay finite, got $v", v.isFinite())
        }
    }

    @Test
    fun projectScreenCornersToMapPlane_nonFiniteInputsSafeAndHandledByCullerFallback() {
        val nanTilt = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 640f,
            heightPx = 480f,
            anchorX = 320f,
            anchorY = 240f,
            tiltDeg = Float.NaN,
            bearingDeg = 0f
        )
        assertEquals(8, nanTilt.size)
        assertTrue(nanTilt.all { it.isFinite() })

        // Downstream frustum culler cleanly recovers via safe fallback bounds and fail-safe SAT
        val bounds = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = nanTilt,
            anchorX = 320f,
            anchorY = 240f,
            centerTileX = 100.5,
            centerTileY = 100.5,
            tilePx = 256f,
            zoom = 12
        )
        assertEquals(99, bounds.minTx)
        assertEquals(101, bounds.maxTx)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 256f, 256f, nanTilt))
    }

    @Test
    fun projectScreenCornersToMapPlane_full360HeadingSweepMaintainsFiniteQuadAroundAnchor() {
        val anchorX = 320f
        val anchorY = 280f
        for (deg in 0 until 360 step 15) {
            val quad = MapFrustumCuller.projectScreenCornersToMapPlane(
                widthPx = 640f,
                heightPx = 480f,
                anchorX = anchorX,
                anchorY = anchorY,
                tiltDeg = 44f,
                bearingDeg = deg.toFloat()
            )
            for (v in quad) {
                assertTrue("Non-finite value at bearing=$deg", v.isFinite())
            }
            // Anchor itself must always lie inside the projected quad
            assertTrue(
                "Anchor tile must intersect quad at bearing=$deg",
                MapFrustumCuller.tileIntersectsQuad(anchorX - 1f, anchorY - 1f, anchorX + 1f, anchorY + 1f, quad)
            )
        }
    }

    @Test
    fun projectScreenCornersToMapPlane_deterministicAndSymmetricUnderLeftRightFlip() {
        val q1 = MapFrustumCuller.projectScreenCornersToMapPlane(800f, 480f, 400f, 300f, 44f, 0f)
        val q2 = MapFrustumCuller.projectScreenCornersToMapPlane(800f, 480f, 400f, 300f, 44f, 0f)
        for (i in 0..7) {
            assertEquals(q1[i], q2[i], 0f)
        }
        // Centered anchor with bearing=0 must be mirror-symmetric around x = 400
        assertEquals(400f, (q1[0] + q1[2]) / 2f, 1e-3f)
        assertEquals(400f, (q1[6] + q1[4]) / 2f, 1e-3f)
        assertEquals(q1[1], q1[3], 1e-3f)
        assertEquals(q1[5], q1[7], 1e-3f)
    }

    // -------------------------------------------------------------------------
    // Group 4: TileAncestorMath (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun tileAncestorMath_nominalZ16ToZ14AncestorAndExactQuadrantCropRects() {
        // Child at z=16 with step=2 -> ancestor at z=14, sub-grid 4x4 of 64x64 px cells inside 256x256 (in-world coords: BUG-095)
        val baseX = 12_100
        val baseY = 5_100
        val child = TileKey(z = 16, x = (baseX shl 2) + 3, y = (baseY shl 2) + 1)

        val ancestor = TileAncestorMath.ancestorKeyForStep(child, 2)
        assertEquals(TileKey(14, baseX, baseY), ancestor)

        val spec = TileAncestorMath.computeCropSpec(child, step = 2, tileW = 256, tileH = 256)
        assertNotNull(spec)
        assertEquals(TileKey(14, baseX, baseY), spec!!.ancestorKey)
        assertEquals(192, spec.left)
        assertEquals(64, spec.top)
        assertEquals(256, spec.right)
        assertEquals(128, spec.bottom)
    }

    @Test
    fun tileAncestorMath_minZoom6StepZeroAndExactBoundaryClamping() {
        // Exact MIN_ANCESTOR_ZOOM = 6 boundary
        assertEquals(TileKey(6, 1, 2), TileAncestorMath.ancestorKeyForStep(TileKey(7, 2, 4), 1))
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(6, 1, 2), 1))
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(10, 100, 100), 5)) // 10 - 5 = 5 < 6
        assertEquals(TileKey(6, 6, 6), TileAncestorMath.ancestorKeyForStep(TileKey(10, 100, 100), 4))
        // Step = 0 rejected by ancestorKeyForStep & computeCropSpec
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(14, 100, 100), 0))
        assertNull(TileAncestorMath.computeCropSpec(TileKey(14, 100, 100), 0))
        // Z = 0 rejected
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(0, 0, 0), 1))
    }

    @Test
    fun tileAncestorMath_negativeStepTooDeepAndZeroTileDimensionsSafe() {
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(15, 100, 100), -1))
        assertNull(TileAncestorMath.computeCropSpec(TileKey(15, 100, 100), -5))
        assertNull(TileAncestorMath.computeCropSpec(TileKey(18, 100, 100), 13)) // 18 - 13 = 5 < 6

        // Zero tile dimensions handled safely by populateCropBounds without crash
        val out = IntArray(4) { -1 }
        TileAncestorMath.populateCropBounds(x = 15, y = 27, step = 2, tileW = 0, tileH = 0, outLtrb = out)
        assertEquals(0, out[0])
        assertEquals(0, out[1])
        assertEquals(0, out[2])
        assertEquals(0, out[3])

        // Deep step where scale (4096) > tileW (256) still yields valid 1px minimum crop rect
        val deepSpec = TileAncestorMath.computeCropSpec(TileKey(18, 193_700, 81_200), step = 12, tileW = 256, tileH = 256)
        assertNotNull(deepSpec)
        assertEquals(6, deepSpec!!.ancestorKey.z)
        assertTrue(deepSpec.left in 0..255 && deepSpec.right in (deepSpec.left + 1)..256)
        assertTrue(deepSpec.top in 0..255 && deepSpec.bottom in (deepSpec.top + 1)..256)
    }

    @Test
    fun tileAncestorMath_nestedZ18ToZ12MultiStepCropChainContainment() {
        val child = TileKey(z = 18, x = 193_755, y = 81_942)
        var prevArea = Int.MAX_VALUE
        for (step in 1..6) {
            val spec = TileAncestorMath.computeCropSpec(child, step = step, tileW = 256, tileH = 256)
            assertNotNull("Expected valid crop spec at step=$step", spec)
            val width = spec!!.right - spec.left
            val height = spec.bottom - spec.top
            val area = width * height
            assertEquals(18 - step, spec.ancestorKey.z)
            assertTrue("Width must be positive", width > 0)
            assertTrue("Height must be positive", height > 0)
            assertTrue("Higher ancestor step must crop smaller/equal region", area <= prevArea)
            prevArea = area
        }
    }

    @Test
    fun tileAncestorMath_populateCropBoundsBufferReuseMatchesComputeCropSpec() {
        val reused = IntArray(4) { Int.MIN_VALUE }
        val keys = listOf(
            TileKey(16, 48_441, 20_485),
            TileKey(15, 24_220, 10_243),
            TileKey(12, 3_027, 1_280),
            TileKey(10, 756, 320)
        )
        for (key in keys) {
            for (step in 1..4) {
                val spec = TileAncestorMath.computeCropSpec(key, step, tileW = 512, tileH = 512) ?: continue
                TileAncestorMath.populateCropBounds(key.x, key.y, step, tileW = 512, tileH = 512, outLtrb = reused)
                assertEquals(spec.left, reused[0])
                assertEquals(spec.top, reused[1])
                assertEquals(spec.right, reused[2])
                assertEquals(spec.bottom, reused[3])
            }
        }
    }

    @Test
    fun adversarialFrustumOverflowNonFiniteScalarsLargeConvexQuadAndAncestorBounds() {
        val quad = floatArrayOf(0f, 0f, 512f, 0f, 512f, 512f, 0f, 512f)
        val out = IntArray(4)

        // 1. centerTileX = +Infinity and maxHalfSpanTiles = Int.MAX_VALUE never throw IllegalArgumentException
        MapFrustumCuller.computeVisibleBoundsInto(
            invQuadPx = quad, anchorX = 256f, anchorY = 256f,
            centerTileX = Double.POSITIVE_INFINITY, centerTileY = 100.5,
            tilePx = 256f, zoom = 12, outBounds = out
        )
        assertTrue(out[0] <= out[1] && out[2] in 0..out[3] && out[3] < (1 shl 12))

        MapFrustumCuller.computeVisibleBoundsInto(
            invQuadPx = quad, anchorX = 256f, anchorY = 256f,
            centerTileX = 10.5, centerTileY = 10.5,
            tilePx = 256f, zoom = 12, outBounds = out, maxHalfSpanTiles = Int.MAX_VALUE
        )
        assertTrue(out[0] <= out[1] && out[2] in 0..out[3])

        // 2. tilePx = Float.NaN / +Inf and non-finite anchorX/Y trigger safe centered fallback
        for (badTilePx in floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            MapFrustumCuller.computeVisibleBoundsInto(
                invQuadPx = quad, anchorX = 256f, anchorY = 256f,
                centerTileX = 1000.5, centerTileY = 500.5,
                tilePx = badTilePx, zoom = 14, outBounds = out
            )
            assertEquals(998, out[0])
            assertEquals(1002, out[1])
            assertEquals(498, out[2])
            assertEquals(502, out[3])
        }
        MapFrustumCuller.computeVisibleBoundsInto(
            invQuadPx = quad, anchorX = Float.NaN, anchorY = Float.POSITIVE_INFINITY,
            centerTileX = 1000.5, centerTileY = 500.5,
            tilePx = 256f, zoom = 14, outBounds = out
        )
        assertEquals(998, out[0])
        assertEquals(1002, out[1])

        // 3. Out-of-range zooms (-1, 31) clamp safely into 0..30
        MapFrustumCuller.computeVisibleBoundsInto(quad, 256f, 256f, 0.5, 0.5, 256f, zoom = -1, outBounds = out)
        assertEquals(0, out[2])
        assertEquals(0, out[3])
        MapFrustumCuller.computeVisibleBoundsInto(quad, 256f, 256f, 100.5, 100.5, 256f, zoom = 31, outBounds = out)
        assertTrue(out[0] <= out[1] && out[2] >= 0 && out[2] <= out[3])

        // 4. Large-coord strictly convex quad must NOT false-cull an interior tile via Float32 overflow
        val hugeConvexQuad = floatArrayOf(0f, 0f, 2e19f, 2e19f, 4e19f, 4.1e19f, 2e19f, 4e19f)
        assertTrue(
            "Tile strictly inside large convex quad must intersect",
            MapFrustumCuller.tileIntersectsQuad(100f, 150f, 110f, 160f, hugeConvexQuad)
        )
        assertFalse(MapFrustumCuller.tileIntersectsQuad(-100f, -100f, -10f, -10f, hugeConvexQuad))

        // 5. TileAncestorMath overflow, shift-wrap, and negative tileW/H safety
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(Int.MIN_VALUE, 0, 0), 1))
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(30, 0, 0), 31))
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(30, 0, 0), 32))

        val cropOut = IntArray(4)
        for (step in 23..32) {
            val maxSub = if (step < 31) (1 shl step) - 1 else Int.MAX_VALUE
            TileAncestorMath.populateCropBounds(maxSub, maxSub, step = step, tileW = 256, tileH = 256, outLtrb = cropOut)
            assertTrue("step=$step left=${cropOut[0]} right=${cropOut[2]}", cropOut[0] in 0..255 && cropOut[2] in (cropOut[0] + 1)..256)
            assertTrue("step=$step top=${cropOut[1]} bottom=${cropOut[3]}", cropOut[1] in 0..255 && cropOut[3] in (cropOut[1] + 1)..256)
        }
        TileAncestorMath.populateCropBounds(15, 27, step = 2, tileW = -10, tileH = -10, outLtrb = cropOut)
        assertEquals(0, cropOut[0])
        assertEquals(0, cropOut[1])
        assertEquals(0, cropOut[2])
        assertEquals(0, cropOut[3])
    }
}
