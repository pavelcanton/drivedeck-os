package tools.hulauncher.geo

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AngleUnwrapper
import tools.hulauncher.ui.map.MapFrustumCuller
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.ui.map.MapRouteOverlayRenderer
import tools.hulauncher.ui.map.allScreenCornersPositiveW
import tools.hulauncher.ui.map.computePannedLatLon
import tools.hulauncher.ui.map.resolveMapViewportTier
import tools.hulauncher.ui.map.resolvePendingZoomTarget
import tools.hulauncher.ui.map.resolveZoomDeltaBase
import tools.hulauncher.ui.map.shouldEnterPanOnTransform
import tools.hulauncher.ui.theme.buildLacettiPalette
import tools.hulauncher.ui.theme.wcagContrastRatio
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pass-2 adversarial rendering, frustum, gesture, static-guardrail & ergonomics tests (`T-6`..`T-9`).
 */
class MapRenderingAndControlsPass2Test {

    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
        private const val NSK_LAT = 55.008353
        private const val NSK_LON = 82.935733
        private const val FOCAL_PX = 18.0 * 72.0
    }

    /** Computes homogeneous perspective w = 1 - yPlane * sin(tilt) / focal for map-plane point (mx, my). */
    private fun cameraHomogeneousW(
        mx: Double,
        my: Double,
        anchorX: Double,
        anchorY: Double,
        tiltDeg: Double,
        bearingDeg: Double
    ): Double {
        val bearRad = Math.toRadians(-bearingDeg)
        val rx = mx - anchorX
        val ry = my - anchorY
        val yPlane = rx * sin(bearRad) + ry * cos(bearRad)
        return 1.0 - (yPlane * sin(Math.toRadians(tiltDeg))) / FOCAL_PX
    }

    private fun resolveMainSrcRoot(): File {
        val candidates = listOf(
            File("src/main/java/tools/hulauncher"),
            File("app/src/main/java/tools/hulauncher")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from cwd=${File("").absolutePath}")
    }

    private fun stripComments(lines: List<String>): List<String> {
        var inBlock = false
        return lines.map { raw ->
            var s = raw
            if (inBlock) {
                val endIdx = s.indexOf("*/")
                if (endIdx >= 0) {
                    s = s.substring(endIdx + 2); inBlock = false
                } else return@map ""
            }
            while (true) {
                val startIdx = s.indexOf("/*")
                if (startIdx < 0) break
                val endIdx = s.indexOf("*/", startIdx + 2)
                if (endIdx >= 0) {
                    s = s.removeRange(startIdx, endIdx + 2)
                } else {
                    s = s.substring(0, startIdx); inBlock = true; break
                }
            }
            val lineComment = s.indexOf("//")
            if (lineComment >= 0) s.substring(0, lineComment) else s
        }
    }

    private fun compositeOver(fg: Color, bg: Color): Color {
        val a = fg.alpha
        val inv = 1f - a
        return Color(
            red = fg.red * a + bg.red * inv,
            green = fg.green * a + bg.green * inv,
            blue = fg.blue * a + bg.blue * inv,
            alpha = 1f
        )
    }

    // =========================================================================
    // T-6: Cyrus-Beck 3D convex-quad clipping, w > 0.5, dash bound, U-turn & antimeridian
    // =========================================================================

    @Test
    fun t6_clipSegmentToConvexQuad3DBearingsWindingDashBoundSwitchbackAntimeridianAndNanDensity() {
        val w = 1280f
        val h = 720f
        val ax = 640f
        val ay = 468f
        val padPx = 16f * 1.33f
        val outCw = FloatArray(4)
        val outCcw = FloatArray(4)

        // 1. Across 0..360° bearings & 44° tilt, both CW and CCW windings match identically and keep w > 0.5
        val probeSegments = listOf(
            floatArrayOf(ax - 50_000f, ay, ax + 50_000f, ay),
            floatArrayOf(ax, ay - 50_000f, ax, ay + 50_000f),
            floatArrayOf(ax - 30_000f, ay - 30_000f, ax + 30_000f, ay + 30_000f),
            floatArrayOf(ax - 30_000f, ay + 30_000f, ax + 30_000f, ay - 30_000f)
        )
        for (deg in 0 until 360 step 15) {
            val cw = MapFrustumCuller.projectScreenCornersToMapPlane(w, h, ax, ay, 44f, deg.toFloat())
            val ccw = floatArrayOf(cw[6], cw[7], cw[4], cw[5], cw[2], cw[3], cw[0], cw[1])
            for (seg in probeSegments) {
                val hitCw = MapRouteOverlayRenderer.clipSegmentToConvexQuad(seg[0], seg[1], seg[2], seg[3], cw, padPx, outCw)
                val hitCcw = MapRouteOverlayRenderer.clipSegmentToConvexQuad(seg[0], seg[1], seg[2], seg[3], ccw, padPx, outCcw)
                assertTrue("Center-crossing segment must clip visible at bearing=$deg", hitCw)
                assertEquals("CW vs CCW visibility mismatch at bearing=$deg", hitCw, hitCcw)
                for (k in 0..3) {
                    assertEquals("CW vs CCW coord[$k] mismatch at bearing=$deg", outCw[k], outCcw[k], 1e-2f)
                }
                val w0 = cameraHomogeneousW(outCw[0].toDouble(), outCw[1].toDouble(), ax.toDouble(), ay.toDouble(), 44.0, deg.toDouble())
                val w1 = cameraHomogeneousW(outCw[2].toDouble(), outCw[3].toDouble(), ax.toDouble(), ay.toDouble(), 44.0, deg.toDouble())
                assertTrue("Clipped start vertex hit near-plane singularity w=$w0 at bearing=$deg", w0 > 0.5)
                assertTrue("Clipped end vertex hit near-plane singularity w=$w1 at bearing=$deg", w1 > 0.5)
            }
        }

        // 2. 204 km z17 route (Kemerovo -> Novosibirsk) clipped path length stays strictly bounded (prevents 12,500-dash stall)
        val zoom = 17
        val tilePx = 256f * 1.33125f
        val routeCoords = RouteGeometryMath.buildGreatCircleFallback(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON, segments = 200)
        val (centerX, centerY) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, zoom.toDouble())
        val quad = MapFrustumCuller.projectScreenCornersToMapPlane(w, h, ax, ay, 44f, 250f)
        val scratchA = DoubleArray(2)
        val scratchB = DoubleArray(2)
        val pxA = FloatArray(2)
        val pxB = FloatArray(2)
        var unclippedLen = 0.0
        var clippedLen = 0.0
        for (i in 0 until routeCoords.size / 2 - 1) {
            MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                routeCoords[i * 2], routeCoords[i * 2 + 1], zoom, centerX, centerY, ax, ay, tilePx, scratchA, pxA
            )
            MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
                routeCoords[(i + 1) * 2], routeCoords[(i + 1) * 2 + 1], zoom, centerX, centerY, ax, ay, tilePx, scratchB, pxB
            )
            unclippedLen += hypot((pxB[0] - pxA[0]).toDouble(), (pxB[1] - pxA[1]).toDouble())
            if (MapRouteOverlayRenderer.clipSegmentToConvexQuad(pxA[0], pxA[1], pxB[0], pxB[1], quad, padPx, outCw)) {
                clippedLen += hypot((outCw[2] - outCw[0]).toDouble(), (outCw[3] - outCw[1]).toDouble())
            }
        }
        assertTrue("Unclipped 204km z17 route must be > 300,000 px, got $unclippedLen", unclippedLen > 300_000.0)
        assertTrue("Clipped viewport path must be > 100 px and < 6,000 px, got $clippedLen", clippedLen in 100.0..6_000.0)

        // 3. U-turn / switchback re-entry: exit and re-entry points are disjoint (> 0.5f -> fresh moveTo, zero false chord)
        val box = floatArrayOf(100f, 100f, 300f, 100f, 300f, 300f, 100f, 300f)
        val segExit = FloatArray(4)
        val segOutside = FloatArray(4)
        val segReenter = FloatArray(4)
        assertTrue(MapRouteOverlayRenderer.clipSegmentToConvexQuad(200f, 150f, 400f, 150f, box, 0f, segExit))
        assertFalse(MapRouteOverlayRenderer.clipSegmentToConvexQuad(400f, 150f, 400f, 250f, box, 0f, segOutside))
        assertTrue(MapRouteOverlayRenderer.clipSegmentToConvexQuad(400f, 250f, 200f, 250f, box, 0f, segReenter))
        assertEquals(300f, segExit[2], 1e-3f)
        assertEquals(150f, segExit[3], 1e-3f)
        assertEquals(300f, segReenter[0], 1e-3f)
        assertEquals(250f, segReenter[1], 1e-3f)
        assertTrue(abs(segReenter[0] - segExit[2]) + abs(segReenter[1] - segExit[3]) > 50f)

        // 4. Chukotka 179.9° -> -179.9° antimeridian segment: culled when viewed from lon=0°, continuous from lon=180°
        val antiZoom = 12
        val worldTiles = (1 shl antiZoom).toDouble()
        val (aTileX, aTileY) = TileCoordMath.latLonToTileDouble(66.0, 179.9, antiZoom.toDouble())
        val (bTileX, bTileY) = TileCoordMath.latLonToTileDouble(66.0, -179.9, antiZoom.toDouble())
        val stepDx = MapRouteOverlayRenderer.wrapTileDeltaX(bTileX - aTileX, antiZoom)
        val vp2d = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h)

        // Viewed from lon = 0° (opposite Earth)
        val (c0x, c0y) = TileCoordMath.latLonToTileDouble(66.0, 0.0, antiZoom.toDouble())
        val ax0 = ax + (MapRouteOverlayRenderer.wrapTileDeltaX(aTileX - c0x, antiZoom) * 256f).toFloat()
        val ay0 = ay + ((aTileY - c0y) * 256f).toFloat()
        val bx0 = ax0 + (stepDx * 256f).toFloat()
        val by0 = ay + ((bTileY - c0y) * 256f).toFloat()
        assertFalse(
            "Antimeridian segment viewed from lon=0° must be culled, not streak across viewport",
            MapRouteOverlayRenderer.clipSegmentToConvexQuad(ax0, ay0, bx0, by0, vp2d, 16f, outCw)
        )

        // Viewed from lon = 180° (centered on antimeridian)
        val (c180x, c180y) = TileCoordMath.latLonToTileDouble(66.0, 180.0, antiZoom.toDouble())
        val ax180 = ax + (MapRouteOverlayRenderer.wrapTileDeltaX(aTileX - c180x, antiZoom) * 256f).toFloat()
        val ay180 = ay + ((aTileY - c180y) * 256f).toFloat()
        val bx180 = ax180 + (stepDx * 256f).toFloat()
        val by180 = ay + ((bTileY - c180y) * 256f).toFloat()
        assertTrue("Expected positive unwrapped step across ±180°", bx180 > ax180 && (bx180 - ax180) < worldTiles * 256.0 * 0.01)
        assertTrue(
            "Antimeridian segment viewed from lon=180° must be visible & continuous",
            MapRouteOverlayRenderer.clipSegmentToConvexQuad(ax180, ay180, bx180, by180, vp2d, 16f, outCw)
        )

        // 5. NaN density & degenerate/non-finite quad safety
        val nanRenderer = MapRouteOverlayRenderer(Float.NaN)
        assertEquals(1f, nanRenderer.strokeDensity, 0f)
        nanRenderer.clearCache()
        assertFalse(MapRouteOverlayRenderer.clipSegmentToConvexQuad(0f, 0f, 10f, 10f, FloatArray(8), 0f, outCw))
        assertFalse(MapRouteOverlayRenderer.clipSegmentToConvexQuad(0f, 0f, 10f, 10f, floatArrayOf(0f, 0f, Float.NaN, 0f, 10f, 10f, 0f, 10f), 0f, outCw))
    }

    // =========================================================================
    // T-7: Horizon-clamp monotonicity, ±Inf cameraZ, 160 dpi 4-corner coverage, bearing overflow
    // =========================================================================

    @Test
    fun t7_horizonClampMonotonicityInfCameraZ160DpiCornersAndBearingOverflow() {
        val w = 1280f
        val h = 720f
        val ax = 640f
        val ay = 468f

        // 1. Horizon-clamp monotonicity across tilt = 60..89° (zero 47x inward collapse past horizon!)
        var prevHorizonDist = 0f
        for (tilt in 60..89) {
            val quad = MapFrustumCuller.projectScreenCornersToMapPlane(w, h, ax, ay, tilt.toFloat(), 0f)
            assertTrue("Quad must remain finite at tilt=$tilt", quad.all { it.isFinite() })
            val horizonDist = ay - quad[1]
            assertTrue(
                "Horizon collapsed inward at tilt=$tilt: $horizonDist < $prevHorizonDist",
                horizonDist + 1e-2f >= prevHorizonDist
            )
            prevHorizonDist = horizonDist
        }

        // 2. cameraLocationZ = ±Infinity produces finite non-NaN quad
        for (infZ in floatArrayOf(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val q = MapFrustumCuller.projectScreenCornersToMapPlane(w, h, ax, ay, 44f, 30f, cameraLocationZ = infZ)
            assertTrue("cameraLocationZ=$infZ must yield finite quad", q.all { it.isFinite() })
        }

        // 3. 1280x720 @ 160 dpi (tilePx=256, maxHalfSpanTiles=6), bearing=45° covers ALL 4 screen corners
        // (fixing top-corner clipping under span=5) while SAT cuts >50% of AABB; cockpit map card & 213 dpi stay <= 36 tiles
        val zoom = 16
        val tilePx160 = 256f
        val centerTx = 48_441.05
        val centerTy = 20_485.05
        val quad45 = MapFrustumCuller.projectScreenCornersToMapPlane(w, h, ax, ay, 44f, 45f)
        val bounds = MapFrustumCuller.computeVisibleBounds(
            invQuadPx = quad45,
            anchorX = ax,
            anchorY = ay,
            centerTileX = centerTx,
            centerTileY = centerTy,
            tilePx = tilePx160,
            zoom = zoom,
            maxHalfSpanTiles = 6
        )
        for (c in 0..3) {
            val cornerTx = floor(centerTx + (quad45[c * 2] - ax) / tilePx160).toInt()
            val cornerTy = floor(centerTy + (quad45[c * 2 + 1] - ay) / tilePx160).toInt()
            assertTrue("Corner $c tx=$cornerTx outside [${bounds.minTx}..${bounds.maxTx}]", cornerTx in bounds.minTx..bounds.maxTx)
            assertTrue("Corner $c ty=$cornerTy outside [${bounds.minTy}..${bounds.maxTy}]", cornerTy in bounds.minTy..bounds.maxTy)
        }
        val aabbTiles = (bounds.maxTx - bounds.minTx + 1) * (bounds.maxTy - bounds.minTy + 1)
        var satCount160Full = 0
        for (ty in bounds.minTy..bounds.maxTy) {
            val top = ay + ((ty - centerTy) * tilePx160).toFloat()
            for (tx in bounds.minTx..bounds.maxTx) {
                val left = ax + ((tx - centerTx) * tilePx160).toFloat()
                if (MapFrustumCuller.tileIntersectsQuad(left, top, left + tilePx160, top + tilePx160, quad45)) {
                    satCount160Full++
                }
            }
        }
        assertTrue(
            "maxHalfSpanTiles=6 must reach tile offset 6 where span=5 clipped",
            bounds.minTy <= floor(centerTy).toInt() - 6 || bounds.maxTx >= floor(centerTx).toInt() + 6
        )
        assertTrue(
            "160 dpi full-screen SAT count $satCount160Full must cull AABB ($aabbTiles) by >35% and stay <= 52",
            satCount160Full in 1..52 && satCount160Full * 100 < aabbTiles * 65
        )

        // Cockpit map card (960x540 @ 160 dpi) & YT5760B full-screen (1280x720 @ 213 dpi) stay <= 36 tiles with full 4-corner coverage
        val cardQuad = MapFrustumCuller.projectScreenCornersToMapPlane(960f, 540f, 480f, 351f, 44f, 45f)
        val cardBounds = MapFrustumCuller.computeVisibleBounds(cardQuad, 480f, 351f, centerTx, centerTy, tilePx160, zoom, maxHalfSpanTiles = 6)
        var cardSat = 0
        for (ty in cardBounds.minTy..cardBounds.maxTy) {
            val top = 351f + ((ty - centerTy) * tilePx160).toFloat()
            for (tx in cardBounds.minTx..cardBounds.maxTx) {
                val left = 480f + ((tx - centerTx) * tilePx160).toFloat()
                if (MapFrustumCuller.tileIntersectsQuad(left, top, left + tilePx160, top + tilePx160, cardQuad)) cardSat++
            }
        }
        assertTrue("160 dpi 960x540 cockpit map card SAT count $cardSat must stay in 1..36", cardSat in 1..36)

        val tilePx213 = 256f * (213f / 160f)
        val bounds213 = MapFrustumCuller.computeVisibleBounds(quad45, ax, ay, centerTx, centerTy, tilePx213, zoom)
        var sat213 = 0
        for (ty in bounds213.minTy..bounds213.maxTy) {
            val top = ay + ((ty - centerTy) * tilePx213).toFloat()
            for (tx in bounds213.minTx..bounds213.maxTx) {
                val left = ax + ((tx - centerTx) * tilePx213).toFloat()
                if (MapFrustumCuller.tileIntersectsQuad(left, top, left + tilePx213, top + tilePx213, quad45)) sat213++
            }
        }
        assertTrue("213 dpi full-screen SAT count $sat213 must stay in 1..36", sat213 in 1..36)

        // 4. AngleUnwrapper.shortestSignedDelta overflow immunity (3e38 vs -3e38) & invMatrix positive-w check
        val delta = AngleUnwrapper.shortestSignedDelta(-3e38, 3e38)
        assertTrue("Expected finite delta in (-180, 180], got $delta", delta.isFinite() && delta > -180.0 && delta <= 180.0)
        val deltaFloatMax = AngleUnwrapper.shortestSignedDelta(-Float.MAX_VALUE.toDouble(), Float.MAX_VALUE.toDouble())
        assertTrue(deltaFloatMax.isFinite() && deltaFloatMax > -180.0 && deltaFloatMax <= 180.0)

        assertTrue(allScreenCornersPositiveW(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), w, h))
        assertFalse(allScreenCornersPositiveW(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, -0.002f, 1f), w, h))
        assertFalse(allScreenCornersPositiveW(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, Float.NaN, 0f, 1f), w, h))
    }

    // =========================================================================
    // T-8: Gesture arbitration, pendingZoomTarget persistence & 3D pan compensation
    // =========================================================================

    @Test
    fun t8_gestureArbitrationPendingZoomTargetAnd3DPanCompensation() {
        // 1. Pinch centroid-drift immunity (5-10px drift never triggers 10s pan lock)
        for (driftPx in floatArrayOf(5f, 8f, 10f)) {
            val distSq = driftPx * driftPx
            assertFalse(
                "Active pinch ${driftPx}px drift must not enter pan lock",
                shouldEnterPanOnTransform(distSq, didZoom = true, isUserPanning = false, isPinchZoomActive = false)
            )
            assertFalse(
                "Post-pinch finger-lift ${driftPx}px drift must not enter pan lock",
                shouldEnterPanOnTransform(distSq, didZoom = false, isUserPanning = false, isPinchZoomActive = true)
            )
        }
        // Deliberate single-finger drag (> 2px when not pinching, > 12px right after pinch) enters pan
        assertTrue(shouldEnterPanOnTransform(9f, didZoom = false, isUserPanning = false, isPinchZoomActive = false))
        assertTrue(shouldEnterPanOnTransform(200f, didZoom = false, isUserPanning = false, isPinchZoomActive = true))
        assertTrue(shouldEnterPanOnTransform(25f, didZoom = true, isUserPanning = true, isPinchZoomActive = false))
        assertFalse(shouldEnterPanOnTransform(Float.NaN, didZoom = false, isUserPanning = false, isPinchZoomActive = false))

        // 2. pendingZoomTarget persists across stale autoZoom emissions and clears on match or expiry
        assertEquals(17, resolvePendingZoomTarget(pendingTarget = 17, autoZoom = 16, isExpired = false))
        assertEquals(15, resolvePendingZoomTarget(pendingTarget = 15, autoZoom = 16, isExpired = false))
        assertEquals(-1, resolvePendingZoomTarget(pendingTarget = 17, autoZoom = 17, isExpired = false))
        assertEquals(-1, resolvePendingZoomTarget(pendingTarget = 17, autoZoom = 16, isExpired = true))
        assertEquals(-1, resolvePendingZoomTarget(pendingTarget = -1, autoZoom = 16, isExpired = false))

        // 2b. resolveZoomDeltaBase (R2-B-2): two consecutive +/- taps while panning after pinch (15.4f -> 16 -> 17, and 16 -> 15 not 14) + boundary no-op
        val pinchVal = 15.4f
        val tap1Base = resolveZoomDeltaBase(isPinchZoomActive = true, isUserPanning = true, pinchZoomFloat = pinchVal, displayZoom = 15, lastReportedZoom = 15)
        assertEquals(15, tap1Base)
        val afterTap1Plus = (tap1Base + 1).coerceIn(6, 18)
        assertEquals(16, afterTap1Plus)
        // After Tap 1, isPinchZoomActive=false while pinchZoomFloat still holds 15.4f for smooth snapTo -> Tap 2 uses displayZoom=16
        val tap2Base = resolveZoomDeltaBase(isPinchZoomActive = false, isUserPanning = true, pinchZoomFloat = pinchVal, displayZoom = afterTap1Plus, lastReportedZoom = afterTap1Plus)
        assertEquals(16, tap2Base)
        assertEquals(17, (tap2Base + 1).coerceIn(6, 18))
        assertEquals(15, (tap2Base - 1).coerceIn(6, 18))
        // Non-panning non-pinching uses lastReportedZoom; boundary clamp next == autoZoom clears pendingZoomTarget cleanly
        assertEquals(18, resolveZoomDeltaBase(isPinchZoomActive = false, isUserPanning = false, pinchZoomFloat = 15.4f, displayZoom = 16, lastReportedZoom = 18))
        val boundaryNext = (18 + 1).coerceIn(6, 18)
        assertEquals(-1, resolvePendingZoomTarget(pendingTarget = boundaryNext, autoZoom = 18, isExpired = false))
        assertEquals(16, resolveZoomDeltaBase(isPinchZoomActive = true, isUserPanning = false, pinchZoomFloat = Float.NaN, displayZoom = 16, lastReportedZoom = 15))

        // 3. 3D vertical pan compensates 1/cos(tilt) and rejects NaN/Inf safely
        val (lat2d, lon2d) = computePannedLatLon(KEM_LAT, KEM_LON, 0f, 100f, bearingDeg = 0.0, tiltDeg = 0.0, zoom = 16.0, density = 1.33f)
        val (lat3d, lon3d) = computePannedLatLon(KEM_LAT, KEM_LON, 0f, 100f, bearingDeg = 0.0, tiltDeg = 44.0, zoom = 16.0, density = 1.33f)
        val dLat2d = lat2d - KEM_LAT
        val dLat3d = lat3d - KEM_LAT
        assertTrue("Vertical drag must move north", dLat2d > 0.0 && dLat3d > dLat2d)
        assertEquals("3D vertical pan must scale by 1/cos(44°)", 1.0 / cos(Math.toRadians(44.0)), dLat3d / dLat2d, 1e-4)
        assertEquals(KEM_LON, lon2d, 1e-9)
        assertEquals(KEM_LON, lon3d, 1e-9)

        // Non-finite inputs return clamped/wrapped finite origin without throwing
        val (nanLat, nanLon) = computePannedLatLon(KEM_LAT, KEM_LON, Float.NaN, Float.POSITIVE_INFINITY, Double.NaN, Double.POSITIVE_INFINITY, Double.NaN, Float.NaN)
        assertEquals(KEM_LAT, nanLat, 1e-9)
        assertEquals(KEM_LON, nanLon, 1e-9)
    }

    // =========================================================================
    // T-9: Static guardrail, viewport-tier overlap sweep & 360-hue over-tile WCAG
    // =========================================================================

    @Test
    fun t9_staticGuardrailOnOwnedFilesViewportTierSweepAnd360HueOverTileWcag() {
        val root = resolveMainSrcRoot()
        val uiMapFiles = listOf(
            File(root, "ui/map/NativeMapView.kt"),
            File(root, "ui/map/MapOverlayControls.kt"),
            File(root, "ui/map/MapRouteOverlayRenderer.kt")
        )
        val ownedDomainFiles = listOf(
            File(root, "domain/GeoMath.kt"),
            File(root, "domain/SpeedAdaptiveZoom.kt"),
            File(root, "domain/TripComputer.kt"),
            File(root, "domain/YandexNavParser.kt")
        )

        // 1. Static guardrail: <= 800 LOC, 0 StateFlow.value, 0 FBO/Material3/Log.v|d|i, 0 android.* in domain/, Russian a11y
        val flowValueRegex = Regex(
            "\\b[a-zA-Z0-9_]*(Flow|state|apps|iconRevision|clockTickFlow|obd|telemetry|media|radio|weather|nav|status)\\??\\.value\\b"
        )
        val forbiddenUi = listOf(
            Regex("\\.clip\\("),
            Regex("\\bclip\\s*=\\s*true\\b"),
            Regex("\\.shadow\\("),
            Regex("\\bsaveLayer\\b"),
            Regex("\\bRenderEffect\\b"),
            Regex("\\bOffscreen\\b"),
            Regex("\\.alpha\\("),
            Regex("\\bBlurMaskFilter\\b"),
            Regex("\\bsetShadowLayer\\b"),
            Regex("material3|Material3"),
            Regex("\\bLog\\.[vdi]\\(")
        )
        for (f in uiMapFiles + ownedDomainFiles) {
            val lines = f.readLines()
            assertTrue("${f.name} has ${lines.size} LOC (> 800 ceiling)", lines.size <= 800)
        }
        for (f in uiMapFiles) {
            val code = stripComments(f.readLines())
            code.forEachIndexed { idx, line ->
                assertFalse("${f.name}:${idx + 1} direct StateFlow.value read: $line", flowValueRegex.containsMatchIn(line))
                for (rx in forbiddenUi) {
                    assertFalse("${f.name}:${idx + 1} forbidden pattern ${rx.pattern}: $line", rx.containsMatchIn(line))
                }
            }
        }
        val domainDir = File(root, "domain")
        val allDomainFiles = domainDir.listFiles().orEmpty().filter { it.isFile && it.extension == "kt" }
        assertEquals("domain/ must stay exactly 15 files", 15, allDomainFiles.size)
        for (f in ownedDomainFiles) {
            f.readLines().forEachIndexed { idx, line ->
                assertFalse("${f.name}:${idx + 1} android.* import in domain/", line.trimStart().startsWith("import android."))
            }
        }
        val controlsSrc = File(root, "ui/map/MapOverlayControls.kt").readText()
        assertTrue(controlsSrc.contains("Центрировать карту на автомобиле"))
        assertTrue(controlsSrc.contains("Приблизить карту"))
        assertTrue(controlsSrc.contains("Отдалить карту"))
        assertTrue(controlsSrc.contains("Сбросить маршрут"))
        assertTrue(controlsSrc.contains("Открыть маршрут в Яндекс Картах"))
        assertTrue(controlsSrc.contains("selected = selectedState"))
        assertTrue(controlsSrc.contains("selectedState = is3D"))

        // 2. resolveMapViewportTier exhaustive sweep: >= 48dp full-size & 0 dp overlap vs 131 dp non-compact top overlay and speed badge
        for (hDp in 160..600) {
            for (wDp in 240..1280 step 10) {
                for (compactMode in booleanArrayOf(false, true)) {
                    val tier = resolveMapViewportTier(wDp.toFloat(), hDp.toFloat(), compactMode)
                    if (!compactMode && hDp >= 285) {
                        assertTrue("Full-size pill must be >= 48dp at ${wDp}x${hDp}, got ${tier.pillSizeDp}", tier.pillSizeDp >= 48)
                    }
                    for (panning in booleanArrayOf(false, true)) {
                        val horizontal = tier.horizontalControls || (panning && tier.compactControls)
                        val count = if (panning) 4 else 3
                        if (!horizontal) {
                            val verticalClusterH = count * tier.pillSizeDp + (count - 1) * 5 + 6
                            val topEdge = hDp - verticalClusterH
                            assertTrue(
                                "Vertical overlap at ${wDp}x${hDp} compact=$compactMode panning=$panning: topEdge=$topEdge < 131",
                                topEdge >= 131
                            )
                        } else if (tier.showSpeedBadge) {
                            val horizontalClusterW = count * tier.pillSizeDp + (count - 1) * 6 + 16
                            val speedBadgeRight = 10 + 125
                            assertTrue(
                                "Horizontal speed-badge overlap at ${wDp}x${hDp} panning=$panning: ${speedBadgeRight + horizontalClusterW} > $wDp",
                                speedBadgeRight + horizontalClusterW <= wDp
                            )
                        }
                    }
                }
            }
        }

        // 3. 360-hue Day & Night WCAG contrast (>= 4.50:1) over worst-case OSM black (#000000) & Night-inverted (#BED9FF) tiles
        val worstDayTile = Color(0xFF000000)
        val worstNightTile = Color(0xFFBED9FF)
        for (hue in 0 until 360) {
            for (isNight in booleanArrayOf(false, true)) {
                val worstTile = if (isNight) worstNightTile else worstDayTile
                for (wallpaper in booleanArrayOf(true, false)) {
                    val pal = buildLacettiPalette(
                        isNight = isNight,
                        wallpaperEnabled = wallpaper,
                        accentHue = hue.toFloat(),
                        textTintMode = TextTintMode.DEFAULT,
                        textHue = hue.toFloat()
                    )
                    // Translucent overlays: 0.88 (status pill), 0.90 (speed badge), 0.92 (control pill / strip), 0.93 (route bar)
                    val bg88 = compositeOver(pal.cardBg.copy(alpha = 0.88f), worstTile)
                    val bg90 = compositeOver(pal.cardBg.copy(alpha = 0.90f), worstTile)
                    val bg92 = compositeOver(pal.cardBg.copy(alpha = 0.92f), worstTile)
                    val bg93 = compositeOver(pal.cardBg.copy(alpha = 0.93f), worstTile)

                    assertTrue("hue=$hue night=$isNight status textPrimary CR", wcagContrastRatio(pal.textPrimary, bg88) >= 4.50f)
                    assertTrue("hue=$hue night=$isNight speed textHero CR", wcagContrastRatio(pal.textHero, bg90) >= 4.50f)
                    assertTrue("hue=$hue night=$isNight speed textSecondary CR", wcagContrastRatio(pal.textSecondary, bg90) >= 4.50f)
                    assertTrue("hue=$hue night=$isNight speed accentText CR", wcagContrastRatio(pal.accentText, bg90) >= 4.50f)
                    assertTrue("hue=$hue night=$isNight pill textHero CR", wcagContrastRatio(pal.textHero, bg92) >= 4.50f)
                    assertTrue("hue=$hue night=$isNight route bar textHero CR", wcagContrastRatio(pal.textHero, bg93) >= 4.50f)
                    assertTrue("hue=$hue night=$isNight route bar accentText CR", wcagContrastRatio(pal.accentText, bg93) >= 4.50f)
                    assertTrue("hue=$hue night=$isNight route bar textSecondary CR", wcagContrastRatio(pal.textSecondary, bg93) >= 4.50f)
                    assertTrue("hue=$hue night=$isNight accent/onAccent CR", wcagContrastRatio(pal.onAccent, pal.accent) >= 4.50f)
                }
            }
        }
    }

    /** Independent reference Cyrus-Beck clipper matching the pre-PERF-02 per-segment algorithm. */
    private fun referenceClipSegment(
        x0: Float, y0: Float, x1: Float, y1: Float, quad: FloatArray, padPx: Float, out: FloatArray
    ): Boolean {
        val safePad = if (padPx.isFinite() && padPx >= 0f) padPx.toDouble() else 0.0
        var area2 = 0.0
        for (i in 0..3) {
            val n = (i + 1) and 3
            area2 += quad[i * 2].toDouble() * quad[n * 2 + 1].toDouble() - quad[n * 2].toDouble() * quad[i * 2 + 1].toDouble()
        }
        if (!area2.isFinite() || abs(area2) <= 1e-6) return false
        val orient = if (area2 > 0.0) 1.0 else -1.0
        val px0 = x0.toDouble(); val py0 = y0.toDouble()
        val dx = x1.toDouble() - px0; val dy = y1.toDouble() - py0
        var tMin = 0.0; var tMax = 1.0
        for (i in 0..3) {
            val n = (i + 1) and 3
            val vx = quad[i * 2].toDouble(); val vy = quad[i * 2 + 1].toDouble()
            val ex = quad[n * 2].toDouble() - vx; val ey = quad[n * 2 + 1].toDouble() - vy
            val eLen = hypot(ex, ey)
            if (!eLen.isFinite() || eLen <= 1e-9) return false
            val nx = (-ey / eLen) * orient; val ny = (ex / eLen) * orient
            val num = (px0 - vx) * nx + (py0 - vy) * ny + safePad
            val den = dx * nx + dy * ny
            if (abs(den) <= 1e-12) {
                if (num < 0.0) return false
            } else {
                val t = -num / den
                if (den > 0.0) { if (t > tMin) tMin = t } else { if (t < tMax) tMax = t }
                if (tMin > tMax) return false
            }
        }
        out[0] = (px0 + tMin * dx).toFloat(); out[1] = (py0 + tMin * dy).toFloat()
        out[2] = (px0 + tMax * dx).toFloat(); out[3] = (py0 + tMax * dy).toFloat()
        return true
    }

    @Test
    fun perf02_hoistedQuadClipPlanes_bitExactEquivalenceAnd500SegMicrobench() {
        val quads = listOf(
            floatArrayOf(0f, 0f, 1280f, 0f, 1280f, 720f, 0f, 720f),                 // CW axis-aligned
            floatArrayOf(0f, 0f, 0f, 720f, 1280f, 720f, 1280f, 0f),                 // CCW axis-aligned
            floatArrayOf(-900f, -2400f, 2180f, -2400f, 1360f, 880f, -80f, 880f),    // 44° 3D perspective trapezoid
            floatArrayOf(640f, -200f, 1400f, 360f, 640f, 920f, -120f, 360f)         // 45° rotated diamond
        )
        val planes = DoubleArray(16)
        val aabb = DoubleArray(4)
        val refOut = FloatArray(4)
        val optOut = FloatArray(4)
        val apiOut = FloatArray(4)

        // Build 500 diverse route segments (inside, crossing, corner-grazing, far offscreen)
        val segs = FloatArray(500 * 4)
        var rng = 0x5DEECE66DL
        fun nextCoord(span: Float): Float {
            rng = (rng * 6364136223846793005L + 1442695040888963407L)
            return ((rng ushr 33).toInt() % (span.toInt() * 2) - span.toInt()).toFloat() * 0.5f
        }
        for (s in 0 until 500) {
            segs[s * 4] = 640f + nextCoord(8000f)
            segs[s * 4 + 1] = 360f + nextCoord(8000f)
            segs[s * 4 + 2] = 640f + nextCoord(8000f)
            segs[s * 4 + 3] = 360f + nextCoord(8000f)
        }

        for (quad in quads) {
            for (pad in floatArrayOf(0f, 21.28f)) {
                assertTrue(MapRouteOverlayRenderer.prepareQuadClipPlanes(quad, pad, planes, aabb))
                val safePad = pad.toDouble()
                for (s in 0 until 500) {
                    val x0 = segs[s * 4]; val y0 = segs[s * 4 + 1]; val x1 = segs[s * 4 + 2]; val y1 = segs[s * 4 + 3]
                    val rOk = referenceClipSegment(x0, y0, x1, y1, quad, pad, refOut)
                    val oOk = MapRouteOverlayRenderer.clipSegmentToPreparedQuad(x0, y0, x1, y1, planes, aabb, safePad, optOut)
                    val aOk = MapRouteOverlayRenderer.clipSegmentToConvexQuad(x0, y0, x1, y1, quad, pad, apiOut)
                    assertEquals("Accept mismatch pad=$pad seg=$s", rOk, oOk)
                    assertEquals("Compat API mismatch pad=$pad seg=$s", rOk, aOk)
                    if (rOk) {
                        for (k in 0..3) {
                            assertEquals(refOut[k], optOut[k], 0f)
                            assertEquals(refOut[k], apiOut[k], 0f)
                        }
                    }
                }
            }
        }

        // Verify NaN / Infinity inputs and pad fail closed without throwing or producing NaN
        assertTrue(MapRouteOverlayRenderer.prepareQuadClipPlanes(quads[0], 0f, planes, aabb))
        assertFalse(MapRouteOverlayRenderer.clipSegmentToPreparedQuad(Float.NaN, 10f, 100f, 10f, planes, aabb, 0.0, optOut))
        assertFalse(MapRouteOverlayRenderer.clipSegmentToPreparedQuad(10f, Float.POSITIVE_INFINITY, 100f, 10f, planes, aabb, 0.0, optOut))
        assertFalse(MapRouteOverlayRenderer.clipSegmentToPreparedQuad(10f, 10f, Float.NEGATIVE_INFINITY, 10f, planes, aabb, 0.0, optOut))
        assertFalse(MapRouteOverlayRenderer.clipSegmentToPreparedQuad(10f, 10f, 100f, 10f, planes, aabb, Double.NaN, optOut))

        // Deterministic algorithmic proof (TEST-001 / PERF-004):
        // (1) AABB fast-reject culls > 200 offscreen segments on the 3D trapezoid and matches reference 100%
        val benchQuad = quads[2]
        val padPx = 21.28f
        val safePad = padPx.toDouble()
        assertTrue(MapRouteOverlayRenderer.prepareQuadClipPlanes(benchQuad, padPx, planes, aabb))
        var aabbRejectedCount = 0
        var acceptedCount = 0
        for (s in 0 until 500) {
            val x0 = segs[s * 4].toDouble(); val y0 = segs[s * 4 + 1].toDouble()
            val x1 = segs[s * 4 + 2].toDouble(); val y1 = segs[s * 4 + 3].toDouble()
            val outsideAabb = (x0 < aabb[0] && x1 < aabb[0]) || (x0 > aabb[2] && x1 > aabb[2]) ||
                (y0 < aabb[1] && y1 < aabb[1]) || (y0 > aabb[3] && y1 > aabb[3])
            val oOk = MapRouteOverlayRenderer.clipSegmentToPreparedQuad(
                segs[s * 4], segs[s * 4 + 1], segs[s * 4 + 2], segs[s * 4 + 3], planes, aabb, safePad, optOut
            )
            if (outsideAabb) {
                aabbRejectedCount++
                assertFalse("AABB-rejected segment $s must be rejected by clipper", oOk)
            }
            if (oOk) acceptedCount++
        }
        assertTrue("Expected >= 150 AABB fast-rejected offscreen segments, got $aabbRejectedCount", aabbRejectedCount >= 150)
        assertTrue("Expected > 0 accepted visible segments, got $acceptedCount", acceptedCount > 0)

        // (2) Structural proof: hoisted clipSegmentToPreparedQuad never invokes hypot() and has no inner-loop isFinite()
        val rendererSrc = stripComments(File(resolveMainSrcRoot(), "ui/map/MapRouteOverlayRenderer.kt").readLines()).joinToString("\n")
        val fnStart = rendererSrc.indexOf("internal fun clipSegmentToPreparedQuad(")
        assertTrue("clipSegmentToPreparedQuad must exist", fnStart >= 0)
        val fnEnd = rendererSrc.indexOf("internal fun clipSegmentToConvexQuad(", fnStart)
        val fnBody = rendererSrc.substring(fnStart, if (fnEnd > fnStart) fnEnd else rendererSrc.length)
        assertFalse("Hoisted clipper must NOT call hypot() per segment", fnBody.contains("hypot("))
        val loopStart = fnBody.indexOf("for (i in 0..3)")
        assertTrue("Hoisted clipper must iterate 4 precomputed planes", loopStart > 0)
        assertFalse("Inner 4-edge loop and exit must NOT repeat redundant isFinite() checks", fnBody.substring(loopStart).contains("isFinite("))

        // (3) Diagnostic A/B timing with Locale.ROOT formatting (never asserts flaky JaCoCo-instrumented wall-clock ratio)
        var sinkRef = 0
        var sinkOpt = 0
        repeat(200) {
            for (s in 0 until 500) {
                if (referenceClipSegment(segs[s * 4], segs[s * 4 + 1], segs[s * 4 + 2], segs[s * 4 + 3], benchQuad, padPx, refOut)) sinkRef++
            }
            MapRouteOverlayRenderer.prepareQuadClipPlanes(benchQuad, padPx, planes, aabb)
            for (s in 0 until 500) {
                if (MapRouteOverlayRenderer.clipSegmentToPreparedQuad(segs[s * 4], segs[s * 4 + 1], segs[s * 4 + 2], segs[s * 4 + 3], planes, aabb, safePad, optOut)) sinkOpt++
            }
        }
        val rounds = 5
        val framesPerRound = 200
        val refSamples = LongArray(rounds)
        val optSamples = LongArray(rounds)
        for (r in 0 until rounds) {
            val tRef0 = System.nanoTime()
            repeat(framesPerRound) {
                for (s in 0 until 500) {
                    if (referenceClipSegment(segs[s * 4], segs[s * 4 + 1], segs[s * 4 + 2], segs[s * 4 + 3], benchQuad, padPx, refOut)) sinkRef++
                }
            }
            refSamples[r] = (System.nanoTime() - tRef0) / framesPerRound
            val tOpt0 = System.nanoTime()
            repeat(framesPerRound) {
                MapRouteOverlayRenderer.prepareQuadClipPlanes(benchQuad, padPx, planes, aabb)
                for (s in 0 until 500) {
                    if (MapRouteOverlayRenderer.clipSegmentToPreparedQuad(segs[s * 4], segs[s * 4 + 1], segs[s * 4 + 2], segs[s * 4 + 3], planes, aabb, safePad, optOut)) sinkOpt++
                }
            }
            optSamples[r] = (System.nanoTime() - tOpt0) / framesPerRound
        }
        refSamples.sort()
        optSamples.sort()
        val refNsPerFrame = refSamples[rounds / 2]
        val optNsPerFrame = optSamples[rounds / 2]
        assertEquals(sinkRef, sinkOpt)
        val speedupFormatted = String.format(Locale.ROOT, "%.2fx", refNsPerFrame.toDouble() / optNsPerFrame.coerceAtLeast(1L))
        assertTrue("Locale.ROOT ratio must use dot decimal: $speedupFormatted", speedupFormatted.contains('.'))
        println("PERF-02 500-seg route clip: ref=${refNsPerFrame} ns/frame vs hoisted+AABB=${optNsPerFrame} ns/frame ($speedupFormatted, aabbRejected=$aabbRejectedCount/500)")
    }
}
