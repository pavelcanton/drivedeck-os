package tools.hulauncher.ui.map

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.domain.TileCoordMath
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Zero-FBO, zero-GC route polyline & destination pin renderer drawn directly inside
 * [NativeMapView]'s `native.concat(matrix)` map-plane space (after map tiles, before car chevron)
 * so routes project seamlessly in both 2D top-down and 44° 3D perspective.
 */
internal class MapRouteOverlayRenderer(density: Float) {
    private val d: Float = density.coerceIn(1f, 2f)

    private val traveledPath = Path()
    private val remainingPath = Path()
    private val offRoutePath = Path()
    private val scratchTileXy = DoubleArray(2)
    private val scratchPtA = FloatArray(2)
    private val scratchPtB = FloatArray(2)
    private var cachedCoordsRef: DoubleArray? = null
    private var cachedZoom0Xy: DoubleArray = DoubleArray(0)

    private val casingPaint = strokePaint(10f * d)
    private val corePaint = strokePaint(5.5f * d)
    private val traveledPaint = strokePaint(5.5f * d)
    private val dashedCorePaint = strokePaint(5.5f * d, DashPathEffect(floatArrayOf(14f * d, 10f * d), 0f))
    private val offRoutePaint = strokePaint(3.5f * d, DashPathEffect(floatArrayOf(8f * d, 7f * d), 0f))

    private val pinHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pinOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pinInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }

    private val pinHaloRadiusPx = 13f * d
    private val pinOuterRadiusPx = 8.8f * d
    private val pinInnerRadiusPx = 3.6f * d

    private fun ensureZoom0Cache(coords: DoubleArray): DoubleArray {
        if (cachedCoordsRef === coords) return cachedZoom0Xy
        val pointCount = coords.size / 2
        val buf = if (cachedZoom0Xy.size == pointCount * 2) cachedZoom0Xy else DoubleArray(pointCount * 2)
        for (i in 0 until pointCount) {
            val lat = coords[i * 2]
            val lon = coords[i * 2 + 1]
            if (lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) {
                TileCoordMath.latLonToTileInto(lat, lon, 0.0, scratchTileXy)
                buf[i * 2] = scratchTileXy[0]
                buf[i * 2 + 1] = scratchTileXy[1]
            } else {
                buf[i * 2] = Double.NaN
                buf[i * 2 + 1] = Double.NaN
            }
        }
        cachedCoordsRef = coords
        cachedZoom0Xy = buf
        return buf
    }

    private fun projectCachedPointInto(
        zoom0Xy: DoubleArray,
        index: Int,
        safeZoom: Int,
        worldTiles: Double,
        centerTileX: Double,
        centerTileY: Double,
        anchorX: Float,
        anchorY: Float,
        tilePx: Float,
        outPx: FloatArray
    ): Boolean {
        val z0x = zoom0Xy[index * 2]
        val z0y = zoom0Xy[index * 2 + 1]
        if (!z0x.isFinite() || !z0y.isFinite()) return false
        val dxTiles = wrapTileDeltaX(z0x * worldTiles - centerTileX, safeZoom)
        val px = anchorX + (dxTiles * tilePx).toFloat()
        val py = anchorY + ((z0y * worldTiles - centerTileY) * tilePx).toFloat()
        if (!px.isFinite() || !py.isFinite()) return false
        outPx[0] = px
        outPx[1] = py
        return true
    }

    fun draw(
        canvas: Canvas,
        route: ActiveRouteState.Active,
        intZoom: Int,
        centerTileX: Double,
        centerTileY: Double,
        anchorX: Float,
        anchorY: Float,
        tilePx: Float,
        carScreenX: Float,
        carScreenY: Float,
        accentArgb: Int,
        isNight: Boolean
    ) {
        if (!anchorX.isFinite() || !anchorY.isFinite() ||
            !centerTileX.isFinite() || !centerTileY.isFinite() ||
            !tilePx.isFinite() || tilePx <= 0f
        ) return
        val safeZoom = intZoom.coerceIn(0, 30)
        val worldTiles = (1L shl safeZoom).toDouble()
        val carFinite = carScreenX.isFinite() && carScreenY.isFinite()
        val coords = route.coordsLatLon
        val pointCount = coords.size / 2

        val casingArgb = if (isNight) 0xE6060B14.toInt() else 0xD90E1726.toInt()
        casingPaint.color = casingArgb
        corePaint.color = accentArgb
        traveledPaint.color = if (isNight) 0x885A6B82.toInt() else 0x8864748B.toInt()
        dashedCorePaint.color = accentArgb
        offRoutePaint.color = if (isNight) 0xEEFFB74D.toInt() else 0xEED97706.toInt()
        pinHaloPaint.color = casingArgb
        pinOuterPaint.color = accentArgb

        if (pointCount >= 2) {
            val zoom0Xy = ensureZoom0Cache(coords)
            val segIdx = route.progressSegmentIndex.coerceIn(0, pointCount - 2)
            val hasA = projectCachedPointInto(
                zoom0Xy, segIdx, safeZoom, worldTiles, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchPtA
            )
            val hasB = projectCachedPointInto(
                zoom0Xy, segIdx + 1, safeZoom, worldTiles, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchPtB
            )

            val t: Float
            val splitX: Float
            val splitY: Float
            val hasSplit: Boolean
            if (hasA && hasB && carFinite) {
                val ax = scratchPtA[0]
                val ay = scratchPtA[1]
                val dx = scratchPtB[0] - ax
                val dy = scratchPtB[1] - ay
                val lenSq = dx * dx + dy * dy
                t = if (lenSq.isFinite() && lenSq > 1e-4f) {
                    val rawT = ((carScreenX - ax) * dx + (carScreenY - ay) * dy) / lenSq
                    if (rawT.isFinite()) rawT.coerceIn(0f, 1f) else 0f
                } else 0f
                val sx = ax + t * dx
                val sy = ay + t * dy
                hasSplit = sx.isFinite() && sy.isFinite()
                splitX = sx
                splitY = sy
            } else if (hasA) {
                t = 0f; splitX = scratchPtA[0]; splitY = scratchPtA[1]; hasSplit = true
            } else if (hasB) {
                t = 1f; splitX = scratchPtB[0]; splitY = scratchPtB[1]; hasSplit = true
            } else {
                t = 0f; splitX = Float.NaN; splitY = Float.NaN; hasSplit = false
            }

            // 1. Traveled portion: 0..segIdx -> snapped split point
            traveledPath.rewind()
            var hasTraveled = false
            if (segIdx > 0 || (hasSplit && t > 0.01f)) {
                var hasStart = false
                var lastX = 0f
                var lastY = 0f
                for (i in 0..segIdx) {
                    if (!projectCachedPointInto(
                            zoom0Xy, i, safeZoom, worldTiles, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchPtA
                        )
                    ) continue
                    val px = scratchPtA[0]
                    val py = scratchPtA[1]
                    if (!hasStart) {
                        traveledPath.moveTo(px, py)
                        lastX = px
                        lastY = py
                        hasStart = true
                    } else if (i == segIdx || abs(px - lastX) + abs(py - lastY) >= MIN_VERTEX_STEP_PX) {
                        traveledPath.lineTo(px, py)
                        lastX = px
                        lastY = py
                        hasTraveled = true
                    }
                }
                if (hasStart && hasSplit && abs(splitX - lastX) + abs(splitY - lastY) >= 0.5f) {
                    traveledPath.lineTo(splitX, splitY)
                    hasTraveled = true
                }
            }
            if (hasTraveled) canvas.drawPath(traveledPath, traveledPaint)

            // 2. Remaining portion: split point -> (segIdx + 1)..last
            remainingPath.rewind()
            var hasRemStart = false
            var lastRemX = 0f
            var lastRemY = 0f
            if (hasSplit) {
                remainingPath.moveTo(splitX, splitY)
                lastRemX = splitX
                lastRemY = splitY
                hasRemStart = true
            }
            var hasRemaining = false
            val lastIdx = pointCount - 1
            for (i in (segIdx + 1)..lastIdx) {
                if (!projectCachedPointInto(
                        zoom0Xy, i, safeZoom, worldTiles, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchPtA
                    )
                ) continue
                val px = scratchPtA[0]
                val py = scratchPtA[1]
                if (!hasRemStart) {
                    remainingPath.moveTo(px, py)
                    lastRemX = px
                    lastRemY = py
                    hasRemStart = true
                } else if (i == lastIdx || abs(px - lastRemX) + abs(py - lastRemY) >= MIN_VERTEX_STEP_PX) {
                    remainingPath.lineTo(px, py)
                    lastRemX = px
                    lastRemY = py
                    hasRemaining = true
                }
            }
            if (hasRemaining) {
                canvas.drawPath(remainingPath, casingPaint)
                canvas.drawPath(remainingPath, if (route.isOfflineFallback) dashedCorePaint else corePaint)
            }

            // 3. Off-route dashed connector from car pixel to snapped route point
            if (route.isOffRoute && carFinite && hasSplit &&
                abs(carScreenX - splitX) + abs(carScreenY - splitY) >= 2f
            ) {
                offRoutePath.rewind()
                offRoutePath.moveTo(carScreenX, carScreenY)
                offRoutePath.lineTo(splitX, splitY)
                canvas.drawPath(offRoutePath, offRoutePaint)
            }
        }

        // 4. Destination pin at (destLat, destLon)
        if (route.destLat.isFinite() && route.destLon.isFinite()) {
            projectLatLonToMapPlaneInto(
                route.destLat, route.destLon,
                safeZoom, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchTileXy, scratchPtA
            )
            val destX = scratchPtA[0]
            val destY = scratchPtA[1]
            if (destX.isFinite() && destY.isFinite()) {
                canvas.drawCircle(destX, destY, pinHaloRadiusPx, pinHaloPaint)
                canvas.drawCircle(destX, destY, pinOuterRadiusPx, pinOuterPaint)
                canvas.drawCircle(destX, destY, pinInnerRadiusPx, pinInnerPaint)
            }
        }
    }

    companion object {
        private const val MIN_VERTEX_STEP_PX = 1.5f

        private fun strokePaint(widthPx: Float, effect: DashPathEffect? = null): Paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                strokeWidth = widthPx
                if (effect != null) pathEffect = effect
            }

        /**
         * Wraps a Slippy Map tile-X delta into `[-worldTiles/2, +worldTiles/2]` at zoom [intZoom]
         * so routes and the car chevron take the shortest path across the ±180° antimeridian.
         */
        internal fun wrapTileDeltaX(dxTiles: Double, intZoom: Int): Double {
            if (!dxTiles.isFinite()) return dxTiles
            val safeZoom = intZoom.coerceIn(0, 30)
            val worldTiles = (1L shl safeZoom).toDouble()
            val halfWorld = worldTiles * 0.5
            var d = dxTiles % worldTiles
            if (d > halfWorld) d -= worldTiles else if (d < -halfWorld) d += worldTiles
            return d
        }

        /**
         * Pure zero-allocation projection from WGS84 `(lat, lon)` to [NativeMapView]'s map-plane
         * pixel space `(px, py)` matching tile grid & car chevron coordinates to sub-pixel precision.
         */
        internal fun projectLatLonToMapPlaneInto(
            lat: Double,
            lon: Double,
            intZoom: Int,
            centerTileX: Double,
            centerTileY: Double,
            anchorX: Float,
            anchorY: Float,
            tilePx: Float,
            scratchTileXy: DoubleArray,
            outPx: FloatArray
        ) {
            val safeZoom = intZoom.coerceIn(0, 30)
            TileCoordMath.latLonToTileInto(lat, lon, safeZoom.toDouble(), scratchTileXy)
            val dxTiles = wrapTileDeltaX(scratchTileXy[0] - centerTileX, safeZoom)
            outPx[0] = anchorX + (dxTiles * tilePx).toFloat()
            outPx[1] = anchorY + ((scratchTileXy[1] - centerTileY) * tilePx).toFloat()
        }

        internal fun formatRouteDistanceRu(meters: Double): String {
            if (!meters.isFinite() || meters < 0.0) return ""
            return when {
                meters < 50.0 -> "${meters.roundToInt().coerceAtLeast(0)} м"
                meters < 950.0 -> "${(meters / 10.0).roundToInt() * 10} м"
                meters < 10_000.0 -> {
                    val tenths = (meters / 100.0).roundToInt()
                    "${tenths / 10}.${tenths % 10} км"
                }
                else -> "${(meters / 1000.0).roundToLong()} км"
            }
        }

        internal fun formatRouteEtaRu(seconds: Int): String {
            if (seconds <= 0) return ""
            val totalMin = ((seconds.toLong() + 30L) / 60L).coerceAtLeast(1L)
            return if (totalMin < 60L) {
                "$totalMin мин"
            } else {
                val h = totalMin / 60L
                val m = totalMin % 60L
                if (m == 0L) "$h ч" else "$h ч $m мин"
            }
        }
    }
}
