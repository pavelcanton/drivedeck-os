package tools.hulauncher.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AngleUnwrapper
import tools.hulauncher.domain.MapFrustumCuller
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TripComputer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

class GeoMathPropertyFuzzTest {

    @Test
    fun projectScreenCornersToMapPlane_matchesExactForwardProjectionInverseOver300SeededCameras() {
        val rng = Random(0x6E01_1001L)
        var checked = 0
        while (checked < 300) {
            val w = 320f + rng.nextFloat() * 1280f
            val h = 240f + rng.nextFloat() * 640f
            val anchorOffsetX = (rng.nextFloat() * 0.35f + 0.05f) * if (rng.nextBoolean()) 1f else -1f
            val anchorX = w * (0.5f + anchorOffsetX)
            val anchorY = h * (0.30f + rng.nextFloat() * 0.45f)
            val tiltDeg = rng.nextFloat() * 55f
            val bearingDeg = rng.nextFloat() * 360f
            val cameraZ = -(8f + rng.nextFloat() * 32f)

            val focal = abs(cameraZ).toDouble() * 72.0
            val tiltRad = Math.toRadians(tiltDeg.toDouble())
            val cosT = cos(tiltRad)
            val sinT = sin(tiltRad)
            if (focal * cosT + (0.0 - anchorY) * sinT <= 40.0) continue

            val quad = MapFrustumCuller.projectScreenCornersToMapPlane(
                widthPx = w,
                heightPx = h,
                anchorX = anchorX,
                anchorY = anchorY,
                tiltDeg = tiltDeg,
                bearingDeg = bearingDeg,
                cameraLocationZ = cameraZ
            )
            assertEquals(8, quad.size)

            val bearRad = Math.toRadians(-bearingDeg.toDouble())
            val cosNegB = cos(bearRad)
            val sinNegB = sin(bearRad)
            val expectedSx = floatArrayOf(0f, w, w, 0f)
            val expectedSy = floatArrayOf(0f, 0f, h, h)

            for (i in 0..3) {
                val rx = quad[i * 2].toDouble() - anchorX.toDouble()
                val ry = quad[i * 2 + 1].toDouble() - anchorY.toDouble()
                val xPlane = rx * cosNegB - ry * sinNegB
                val yPlane = rx * sinNegB + ry * cosNegB
                val yTilt = yPlane * cosT
                val zPrime = -yPlane * sinT
                val perspDenom = focal + zPrime
                assertTrue("Perspective denom must stay positive (case $checked corner $i)", perspDenom > 1.0)
                val sxFwd = anchorX + xPlane * (focal / perspDenom)
                val syFwd = anchorY + yTilt * (focal / perspDenom)
                assertEquals("Corner $i X mismatch (case $checked)", expectedSx[i], sxFwd.toFloat(), 1e-2f)
                assertEquals("Corner $i Y mismatch (case $checked)", expectedSy[i], syFwd.toFloat(), 1e-2f)
            }
            checked++
        }
        assertEquals(300, checked)
    }

    @Test
    fun tileIntersectsQuad_matchesIndependentPolygonOracleOver600SeededQuadsAndSingleCornerGraze() {
        // Explicit single-corner (l, b) graze where only bottom-left corner of AABB touches the quad
        val diamond = floatArrayOf(0f, 10f, 10f, 20f, 20f, 10f, 10f, 0f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(14f, -10f, 30f, 7f, diamond))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(16f, -10f, 30f, 3f, diamond))

        val rng = Random(0x6E02_2002L)
        var trueCount = 0
        var falseCount = 0
        for (i in 0 until 600) {
            val w = 240f + rng.nextFloat() * 720f
            val h = 180f + rng.nextFloat() * 540f
            val anchorX = w * (0.3f + rng.nextFloat() * 0.4f)
            val anchorY = h * (0.35f + rng.nextFloat() * 0.4f)
            val tilt = rng.nextFloat() * 48f
            val bearing = rng.nextFloat() * 360f
            val quad = MapFrustumCuller.projectScreenCornersToMapPlane(w, h, anchorX, anchorY, tilt, bearing, -16f)

            val cx = (rng.nextFloat() - 0.5f) * w * 2.4f + anchorX
            val cy = (rng.nextFloat() - 0.5f) * h * 2.4f + anchorY
            val hw = 16f + rng.nextFloat() * 140f
            val hh = 16f + rng.nextFloat() * 140f
            val l = cx - hw
            val t = cy - hh
            val r = cx + hw
            val b = cy + hh

            // Skip razor-thin boundary epsilon (< 1e-3f) where Float vs Double tie-break is ambiguous
            if (nearBoundary(l, t, r, b, quad)) continue

            val actual = MapFrustumCuller.tileIntersectsQuad(l, t, r, b, quad)
            val oracle = oracleRectIntersectsConvexQuad(l.toDouble(), t.toDouble(), r.toDouble(), b.toDouble(), quad)
            assertEquals("SAT vs oracle mismatch on case $i", oracle, actual)
            if (actual) trueCount++ else falseCount++
        }
        assertTrue("Expected mixed hit/miss distribution ($trueCount / $falseCount)", trueCount > 50 && falseCount > 50)
    }

    @Test
    fun routePolyline5RoundtripAndDenseSamplingSnapOracleAcrossEquatorAntimeridianAndHighLat() {
        val rng = Random(0x6E03_3003L)
        for (rIdx in 0 until 200) {
            val n = 2 + rng.nextInt(38)
            val baseLat = when (rIdx % 4) {
                0 -> -0.05 + rng.nextDouble() * 0.10       // equator
                1 -> 55.2 + rng.nextDouble() * 0.4         // Kemerovo mid-lat
                2 -> -78.0 + rng.nextDouble() * 2.0        // polar/high-lat
                else -> 78.0 + rng.nextDouble() * 2.0      // arctic high-lat
            }
            val baseLon = when (rIdx % 3) {
                0 -> 179.92 + rng.nextDouble() * 0.06      // antimeridian wrap
                1 -> -179.98 + rng.nextDouble() * 0.06     // antimeridian negative side
                else -> -170.0 + rng.nextDouble() * 340.0
            }
            val coords = DoubleArray(n * 2)
            var curLat = baseLat
            var curLon = baseLon
            for (k in 0 until n) {
                val latE5 = (curLat * 1e5).roundToLong().coerceIn(-8_990_000L, 8_990_000L)
                val lonE5 = (TileCoordMath.wrapLon(curLon) * 1e5).roundToLong().coerceIn(-17_999_999L, 17_999_999L)
                coords[k * 2] = latE5 / 1e5
                coords[k * 2 + 1] = lonE5 / 1e5
                curLat = (curLat + (rng.nextDouble() - 0.5) * 0.01).coerceIn(-89.5, 89.5)
                curLon = TileCoordMath.wrapLon(curLon + (rng.nextDouble() - 0.5) * 0.015)
            }

            val encoded = encodePolyline5(coords)
            val decoded = RouteGeometryMath.decodePolyline5(encoded)
            assertEquals("Route $rIdx decoded length", coords.size, decoded.size)
            for (k in coords.indices) {
                assertEquals("Route $rIdx coord $k", coords[k], decoded[k], 1.5e-5)
            }

            val cum = RouteGeometryMath.buildCumulativeDistancesMeters(decoded)
            assertEquals(n, cum.size)
            assertEquals(0f, cum[0], 0f)
            for (k in 1 until n) {
                assertTrue("Route $rIdx cum monotonic at $k", cum[k] >= cum[k - 1])
            }

            val pickSeg = rng.nextInt(n - 1)
            val frac = rng.nextDouble()
            val latA = decoded[pickSeg * 2]
            val lonA = decoded[pickSeg * 2 + 1]
            val latB = decoded[(pickSeg + 1) * 2]
            val lonB = decoded[(pickSeg + 1) * 2 + 1]
            val dLonAB = AngleUnwrapper.shortestSignedDelta(lonA, lonB)
            val qLat = (latA + frac * (latB - latA) + (rng.nextDouble() - 0.5) * 0.002).coerceIn(-89.9, 89.9)
            val qLon = TileCoordMath.wrapLon(lonA + frac * dLonAB + (rng.nextDouble() - 0.5) * 0.002)

            val snap = RouteGeometryMath.snapToRoute(decoded, cum, qLat, qLon)
            assertNotNull("Route $rIdx snap null", snap)
            snap!!
            assertTrue(snap.segmentIndex in 0 until (n - 1))
            assertTrue(snap.remainingMeters in 0.0..(cum[n - 1].toDouble() + 1.0))

            // Independent dense-sampling brute-force oracle along every segment (25 samples/seg)
            var minOracleDist = Double.POSITIVE_INFINITY
            for (s in 0 until n - 1) {
                val sLatA = decoded[s * 2]
                val sLonA = decoded[s * 2 + 1]
                val sLatB = decoded[(s + 1) * 2]
                val sLonB = decoded[(s + 1) * 2 + 1]
                val sdLon = AngleUnwrapper.shortestSignedDelta(sLonA, sLonB)
                for (step in 0..24) {
                    val t = step / 24.0
                    val pLat = sLatA + t * (sLatB - sLatA)
                    val pLon = TileCoordMath.wrapLon(sLonA + t * sdLon)
                    val d = TileCoordMath.haversineMeters(qLat, qLon, pLat, pLon)
                    if (d < minOracleDist) minOracleDist = d
                }
            }
            // Local equirectangular snap must be at least as close as dense sampling (within small spherical tol)
            assertTrue(
                "Route $rIdx snap dist ${snap.distanceToRouteMeters} worse than oracle $minOracleDist",
                snap.distanceToRouteMeters <= minOracleDist + 15.0
            )
        }
    }

    @Test
    fun tripComputer_200StepStatefulFuzzPreservesMonotonicityAndBounds() {
        val rng = Random(0x6E04_4004L)
        val trip = TripComputer()
        var nowMs = 1_700_000_000_000L
        var lat = 55.3549
        var lon = 86.0873
        var prevDist = 0.0
        var prevMoving = 0L

        for (step in 0 until 200) {
            val mode = rng.nextInt(10)
            val dtMs = when (mode) {
                0 -> -500L                            // backward timestamp
                1 -> 0L                               // duplicate timestamp
                2 -> 25_000L                          // >15s gap (not counted in movingMs)
                else -> 500L + rng.nextLong(3_500L)
            }
            val callMs = nowMs + dtMs
            if (dtMs > 0L) nowMs = callMs

            val (fLat, fLon, spd, acc) = when (mode) {
                3 -> Quad(Double.NaN, lon, 40.0, 10f)                          // NaN coord
                4 -> Quad(lat, lon, 15.0, 120f)                                // poor accuracy
                5 -> Quad(lat + 2.5, lon + 2.5, 60.0, 8f)                      // GPS teleport spike
                6 -> Quad(lat + 0.00001, lon, 0.5, 12f)                        // parked drift
                else -> {
                    lat += (rng.nextDouble() - 0.3) * 0.0005
                    lon += (rng.nextDouble() - 0.3) * 0.0007
                    Quad(lat, lon, rng.nextDouble() * 140.0, 4f + rng.nextFloat() * 18f)
                }
            }

            val snap = trip.onLocationFix(fLat, fLon, spd, acc, callMs)
            assertTrue("Step $step distance monotonic", snap.distanceKm >= prevDist)
            assertTrue("Step $step moving monotonic", snap.movingMs >= prevMoving)
            assertTrue("Step $step 0 <= movingMs <= elapsedMs", snap.movingMs in 0L..snap.elapsedMs)
            assertTrue("Step $step avgSpeed finite in [0,320]", snap.avgSpeedKmh.isFinite() && snap.avgSpeedKmh in 0.0..320.0)
            assertTrue("Step $step maxSpeed finite in [0,320]", snap.maxSpeedKmh.isFinite() && snap.maxSpeedKmh in 0.0..320.0)
            prevDist = snap.distanceKm
            prevMoving = snap.movingMs
        }
        assertTrue("Expected non-trivial distance accumulated", prevDist > 0.1)
    }

    private data class Quad(val lat: Double, val lon: Double, val speed: Double, val acc: Float)

    private fun encodePolyline5(coords: DoubleArray): String {
        val sb = StringBuilder()
        var prevLat = 0L
        var prevLon = 0L
        var i = 0
        while (i < coords.size) {
            val latE5 = (coords[i] * 1e5).roundToLong()
            val lonE5 = (coords[i + 1] * 1e5).roundToLong()
            appendEncodedSigned(sb, latE5 - prevLat)
            appendEncodedSigned(sb, lonE5 - prevLon)
            prevLat = latE5
            prevLon = lonE5
            i += 2
        }
        return sb.toString()
    }

    private fun appendEncodedSigned(sb: StringBuilder, value: Long) {
        var v = if (value < 0) (value shl 1).inv() else (value shl 1)
        while (v >= 0x20) {
            sb.append((((0x20L or (v and 0x1FL)) + 63L)).toInt().toChar())
            v = v ushr 5
        }
        sb.append((v + 63L).toInt().toChar())
    }

    private fun nearBoundary(l: Float, t: Float, r: Float, b: Float, q: FloatArray): Boolean {
        val rx = doubleArrayOf(l.toDouble(), r.toDouble(), r.toDouble(), l.toDouble())
        val ry = doubleArrayOf(t.toDouble(), t.toDouble(), b.toDouble(), b.toDouble())
        val qx = DoubleArray(4) { q[it * 2].toDouble() }
        val qy = DoubleArray(4) { q[it * 2 + 1].toDouble() }
        for (i in 0..3) {
            for (j in 0..3) {
                if (pointToSegDist(rx[i], ry[i], qx[j], qy[j], qx[(j + 1) and 3], qy[(j + 1) and 3]) < 1e-2) return true
                if (pointToSegDist(qx[i], qy[i], rx[j], ry[j], rx[(j + 1) and 3], ry[(j + 1) and 3]) < 1e-2) return true
            }
        }
        return false
    }

    private fun pointToSegDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax; val dy = by - ay
        val lenSq = dx * dx + dy * dy
        val t = if (lenSq > 0.0) (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0) else 0.0
        val cx = ax + t * dx - px; val cy = ay + t * dy - py
        return kotlin.math.hypot(cx, cy)
    }

    private fun oracleRectIntersectsConvexQuad(l: Double, t: Double, r: Double, b: Double, q: FloatArray): Boolean {
        val rx = doubleArrayOf(l, r, r, l)
        val ry = doubleArrayOf(t, t, b, b)
        val qx = DoubleArray(4) { q[it * 2].toDouble() }
        val qy = DoubleArray(4) { q[it * 2 + 1].toDouble() }
        // 1. Any quad vertex inside rect
        for (i in 0..3) {
            if (qx[i] in l..r && qy[i] in t..b) return true
        }
        // 2. Any rect vertex inside convex quad (consistent half-plane signs)
        for (i in 0..3) {
            if (pointInConvexPoly(rx[i], ry[i], qx, qy)) return true
        }
        // 3. Any rect edge intersects any quad edge
        for (i in 0..3) {
            val ni = (i + 1) and 3
            for (j in 0..3) {
                val nj = (j + 1) and 3
                if (segmentsIntersect(rx[i], ry[i], rx[ni], ry[ni], qx[j], qy[j], qx[nj], qy[nj])) return true
            }
        }
        return false
    }

    private fun pointInConvexPoly(px: Double, py: Double, vx: DoubleArray, vy: DoubleArray): Boolean {
        var pos = 0; var neg = 0
        for (i in 0..3) {
            val ni = (i + 1) and 3
            val c = (vx[ni] - vx[i]) * (py - vy[i]) - (vy[ni] - vy[i]) * (px - vx[i])
            if (c > 0.0) pos++ else if (c < 0.0) neg++
        }
        return pos == 0 || neg == 0
    }

    private fun segmentsIntersect(
        ax: Double, ay: Double, bx: Double, by: Double,
        cx: Double, cy: Double, dx: Double, dy: Double
    ): Boolean {
        fun cross(ox: Double, oy: Double, ux: Double, uy: Double, vx: Double, vy: Double): Double =
            (ux - ox) * (vy - oy) - (uy - oy) * (vx - ox)
        val d1 = cross(cx, cy, dx, dy, ax, ay)
        val d2 = cross(cx, cy, dx, dy, bx, by)
        val d3 = cross(ax, ay, bx, by, cx, cy)
        val d4 = cross(ax, ay, bx, by, dx, dy)
        if (((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))) return true
        fun onSeg(px: Double, py: Double, qx: Double, qy: Double, rx: Double, ry: Double): Boolean =
            rx in minOf(px, qx)..maxOf(px, qx) && ry in minOf(py, qy)..maxOf(py, qy)
        return (d1 == 0.0 && onSeg(cx, cy, dx, dy, ax, ay)) ||
            (d2 == 0.0 && onSeg(cx, cy, dx, dy, bx, by)) ||
            (d3 == 0.0 && onSeg(ax, ay, bx, by, cx, cy)) ||
            (d4 == 0.0 && onSeg(ax, ay, bx, by, dx, dy))
    }
}
