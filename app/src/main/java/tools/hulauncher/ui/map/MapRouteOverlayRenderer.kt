package tools.hulauncher.ui.map

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.domain.TileCoordMath
import kotlin.math.abs
import kotlin.math.roundToInt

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
            val segIdx = route.progressSegmentIndex.coerceIn(0, pointCount - 2)
            projectLatLonToMapPlaneInto(
                coords[segIdx * 2], coords[segIdx * 2 + 1],
                intZoom, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchTileXy, scratchPtA
            )
            projectLatLonToMapPlaneInto(
                coords[(segIdx + 1) * 2], coords[(segIdx + 1) * 2 + 1],
                intZoom, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchTileXy, scratchPtB
            )

            val ax = scratchPtA[0]
            val ay = scratchPtA[1]
            val dx = scratchPtB[0] - ax
            val dy = scratchPtB[1] - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq > 1e-4f) {
                (((carScreenX - ax) * dx + (carScreenY - ay) * dy) / lenSq).coerceIn(0f, 1f)
            } else 0f
            val splitX = ax + t * dx
            val splitY = ay + t * dy

            // 1. Traveled portion: 0..segIdx -> snapped split point
            traveledPath.rewind()
            var hasTraveled = false
            if (segIdx > 0 || t > 0.01f) {
                var lastX = Float.NaN
                var lastY = Float.NaN
                for (i in 0..segIdx) {
                    projectLatLonToMapPlaneInto(
                        coords[i * 2], coords[i * 2 + 1],
                        intZoom, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchTileXy, scratchPtA
                    )
                    val px = scratchPtA[0]
                    val py = scratchPtA[1]
                    if (i == 0) {
                        traveledPath.moveTo(px, py)
                        lastX = px
                        lastY = py
                    } else if (i == segIdx || abs(px - lastX) + abs(py - lastY) >= MIN_VERTEX_STEP_PX) {
                        traveledPath.lineTo(px, py)
                        lastX = px
                        lastY = py
                        hasTraveled = true
                    }
                }
                if (abs(splitX - lastX) + abs(splitY - lastY) >= 0.5f) {
                    traveledPath.lineTo(splitX, splitY)
                    hasTraveled = true
                }
            }
            if (hasTraveled) canvas.drawPath(traveledPath, traveledPaint)

            // 2. Remaining portion: split point -> (segIdx + 1)..last
            remainingPath.rewind()
            remainingPath.moveTo(splitX, splitY)
            var lastRemX = splitX
            var lastRemY = splitY
            var hasRemaining = false
            val lastIdx = pointCount - 1
            for (i in (segIdx + 1)..lastIdx) {
                projectLatLonToMapPlaneInto(
                    coords[i * 2], coords[i * 2 + 1],
                    intZoom, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchTileXy, scratchPtA
                )
                val px = scratchPtA[0]
                val py = scratchPtA[1]
                if (i == lastIdx || abs(px - lastRemX) + abs(py - lastRemY) >= MIN_VERTEX_STEP_PX) {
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
            if (route.isOffRoute && abs(carScreenX - splitX) + abs(carScreenY - splitY) >= 2f) {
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
                intZoom, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchTileXy, scratchPtA
            )
            val destX = scratchPtA[0]
            val destY = scratchPtA[1]
            canvas.drawCircle(destX, destY, pinHaloRadiusPx, pinHaloPaint)
            canvas.drawCircle(destX, destY, pinOuterRadiusPx, pinOuterPaint)
            canvas.drawCircle(destX, destY, pinInnerRadiusPx, pinInnerPaint)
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
            TileCoordMath.latLonToTileInto(lat, lon, intZoom.toDouble(), scratchTileXy)
            var dxTiles = scratchTileXy[0] - centerTileX
            val worldTiles = (1 shl intZoom).toDouble()
            val halfWorld = worldTiles * 0.5
            if (dxTiles > halfWorld) dxTiles -= worldTiles else if (dxTiles < -halfWorld) dxTiles += worldTiles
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
                else -> "${(meters / 1000.0).roundToInt()} км"
            }
        }

        internal fun formatRouteEtaRu(seconds: Int): String {
            if (seconds <= 0) return ""
            val totalMin = ((seconds + 30) / 60).coerceAtLeast(1)
            return if (totalMin < 60) {
                "$totalMin мин"
            } else {
                val h = totalMin / 60
                val m = totalMin % 60
                if (m == 0) "$h ч" else "$h ч $m мин"
            }
        }
    }
}
