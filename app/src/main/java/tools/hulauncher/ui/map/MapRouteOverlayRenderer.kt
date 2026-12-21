package tools.hulauncher.ui.map

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.domain.TileCoordMath
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Zero-FBO, zero-GC route polyline & destination pin renderer drawn directly inside
 * [NativeMapView]'s `native.concat(matrix)` map-plane space (after map tiles, before car chevron)
 * so routes project seamlessly in both 2D top-down and 44° 3D perspective.
 */
internal class MapRouteOverlayRenderer(density: Float) {
    private val d: Float = if (density.isFinite()) density.coerceIn(1f, 2f) else 1f
    internal val strokeDensity: Float get() = d

    private val traveledPath = Path()
    private val remainingPath = Path()
    private val offRoutePath = Path()
    private val scratchTileXy = DoubleArray(2)
    private val scratchPtA = FloatArray(2)
    private val scratchPtB = FloatArray(2)
    private val fallbackQuad = FloatArray(8)
    private val scratchQuadPlanes = DoubleArray(16)
    private val scratchQuadAabb = DoubleArray(4)
    private val scratchClipped = FloatArray(4)
    private val scratchLastEmitted = FloatArray(2)
    private var cachedCoordsRef: DoubleArray? = null
    private var cachedZoom0Xy: DoubleArray = DoubleArray(0)
    private var cachedBlockAabbs: DoubleArray = DoubleArray(0)
    private var lastCulledBlockCount: Int = 0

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

    fun clearCache() {
        if (cachedCoordsRef != null || cachedZoom0Xy.isNotEmpty() || cachedBlockAabbs.isNotEmpty()) {
            cachedCoordsRef = null
            cachedZoom0Xy = DoubleArray(0)
            cachedBlockAabbs = DoubleArray(0)
            lastCulledBlockCount = 0
        }
    }

    internal fun lastCulledBlockCountForTest(): Int = lastCulledBlockCount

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
        val blockCount = if (pointCount <= 1) 0 else ((pointCount - 2) / BLOCK_VERTICES) + 1
        val aabbs = if (cachedBlockAabbs.size == blockCount * 4) cachedBlockAabbs else DoubleArray(blockCount * 4)
        for (b in 0 until blockCount) {
            val bStart = b * BLOCK_VERTICES
            val bEnd = minOf(bStart + BLOCK_VERTICES, pointCount - 1)
            var minX = Double.POSITIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            var prevFiniteX = Double.NaN
            var wrapsAntimeridian = false
            for (i in bStart..bEnd) {
                val x = buf[i * 2]
                val y = buf[i * 2 + 1]
                if (!x.isFinite() || !y.isFinite()) {
                    prevFiniteX = Double.NaN
                    continue
                }
                if (prevFiniteX.isFinite() && abs(x - prevFiniteX) >= 0.5 - 1e-9) wrapsAntimeridian = true
                prevFiniteX = x
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            val base = b * 4
            if (minX <= maxX) {
                aabbs[base] = if (wrapsAntimeridian) 0.0 else minX
                aabbs[base + 1] = minY
                aabbs[base + 2] = if (wrapsAntimeridian) 1.0 else maxX
                aabbs[base + 3] = maxY
            } else {
                aabbs[base] = Double.NaN
                aabbs[base + 1] = Double.NaN
                aabbs[base + 2] = Double.NaN
                aabbs[base + 3] = Double.NaN
            }
        }
        cachedCoordsRef = coords
        cachedZoom0Xy = buf
        cachedBlockAabbs = aabbs
        return buf
    }

    private fun projectCachedPointInto(
        zoom0Xy: DoubleArray, index: Int, safeZoom: Int, worldTiles: Double,
        centerTileX: Double, centerTileY: Double, anchorX: Float, anchorY: Float, tilePx: Float, outPx: FloatArray
    ): Boolean {
        val z0x = zoom0Xy[index * 2]; val z0y = zoom0Xy[index * 2 + 1]
        if (!z0x.isFinite() || !z0y.isFinite()) return false
        val dxTiles = wrapTileDeltaX(z0x * worldTiles - centerTileX, safeZoom)
        val px = anchorX + (dxTiles * tilePx).toFloat()
        val py = anchorY + ((z0y * worldTiles - centerTileY) * tilePx).toFloat()
        if (!px.isFinite() || !py.isFinite()) return false
        outPx[0] = px; outPx[1] = py
        return true
    }

    private fun projectUnwrappedNextInto(
        zoom0Xy: DoubleArray, prevIndex: Int, nextIndex: Int, prevX: Float, safeZoom: Int,
        worldTiles: Double, centerTileY: Double, anchorY: Float, tilePx: Float, outPx: FloatArray
    ): Boolean {
        val prevZ0x = zoom0Xy[prevIndex * 2]; val nextZ0x = zoom0Xy[nextIndex * 2]; val nextZ0y = zoom0Xy[nextIndex * 2 + 1]
        if (!prevZ0x.isFinite() || !nextZ0x.isFinite() || !nextZ0y.isFinite()) return false
        val stepDxTiles = wrapTileDeltaX((nextZ0x - prevZ0x) * worldTiles, safeZoom)
        val px = prevX + (stepDxTiles * tilePx).toFloat()
        val py = anchorY + ((nextZ0y * worldTiles - centerTileY) * tilePx).toFloat()
        if (!px.isFinite() || !py.isFinite()) return false
        outPx[0] = px; outPx[1] = py
        return true
    }

    private fun appendClippedSegment(
        path: Path, x0: Float, y0: Float, x1: Float, y1: Float,
        quadPlanes: DoubleArray, quadAabb: DoubleArray, safePad: Double, hasLast: Boolean
    ): Boolean {
        if (!clipSegmentToPreparedQuad(x0, y0, x1, y1, quadPlanes, quadAabb, safePad, scratchClipped)) return false
        val cx0 = scratchClipped[0]; val cy0 = scratchClipped[1]
        val cx1 = scratchClipped[2]; val cy1 = scratchClipped[3]
        if (abs(cx1 - cx0) + abs(cy1 - cy0) < 0.5f) return false
        if (!hasLast || abs(cx0 - scratchLastEmitted[0]) + abs(cy0 - scratchLastEmitted[1]) > 0.5f) path.moveTo(cx0, cy0)
        path.lineTo(cx1, cy1)
        scratchLastEmitted[0] = cx1; scratchLastEmitted[1] = cy1
        return true
    }

    private inline fun forEachClippedPolylineSegment(
        zoom0Xy: DoubleArray,
        blockAabbs: DoubleArray,
        startIdx: Int,
        endIdx: Int,
        worldTiles: Double,
        centerTileX: Double,
        centerTileY: Double,
        anchorX: Float,
        anchorY: Float,
        tilePx: Float,
        quadPlanes: DoubleArray,
        quadAabb: DoubleArray,
        safePad: Double,
        useBlockCulling: Boolean,
        onSegment: (Float, Float, Float, Float) -> Unit
    ) {
        if (startIdx >= endIdx) return
        val tilePxD = tilePx.toDouble()
        val tileScale = worldTiles * tilePxD
        val worldPx = tileScale.toFloat()
        val halfWorldPx = worldPx * 0.5f
        val rawCenterZ0x = centerTileX / worldTiles
        val centerZ0x = rawCenterZ0x - floor(rawCenterZ0x)

        val qMinX = quadAabb[0]; val qMinY = quadAabb[1]
        val qMaxX = quadAabb[2]; val qMaxY = quadAabb[3]
        val blockPadPx = MIN_VERTEX_STEP_PX.toDouble() + 4.0
        val viewMinZ0y = (centerTileY + (qMinY - blockPadPx - anchorY.toDouble()) / tilePxD) / worldTiles
        val viewMaxZ0y = (centerTileY + (qMaxY + blockPadPx - anchorY.toDouble()) / tilePxD) / worldTiles
        val viewMinZ0x = (centerTileX + (qMinX - blockPadPx - anchorX.toDouble()) / tilePxD) / worldTiles
        val viewMaxZ0x = (centerTileX + (qMaxX + blockPadPx - anchorX.toDouble()) / tilePxD) / worldTiles
        val spanZ0x = viewMaxZ0x - viewMinZ0x
        val fullWorldX = !spanZ0x.isFinite() || spanZ0x >= 1.0
        val vMinX = if (fullWorldX) 0.0 else viewMinZ0x - floor(viewMinZ0x)
        val vMaxX = if (fullWorldX) 1.0 else vMinX + spanZ0x
        val viewWrapsX = !fullWorldX && vMaxX > 1.0
        val vWrapHi = vMaxX - 1.0

        val totalBlocks = blockAabbs.size / 4
        val firstBlock = if (useBlockCulling && totalBlocks > 0) (startIdx / BLOCK_VERTICES).coerceAtMost(totalBlocks - 1) else 0
        val lastBlock = if (useBlockCulling && totalBlocks > 0) ((endIdx - 1) / BLOCK_VERTICES).coerceAtMost(totalBlocks - 1) else 0
        var culledBlocks = 0

        var prevValid = false
        var prevX = 0f
        var prevY = 0f
        var prevZ0x = 0.0
        var prevInAabb = false
        var lastProcessedIdx = -1

        var block = firstBlock
        while (block <= lastBlock) {
            if (useBlockCulling && totalBlocks > 0) {
                val base = block * 4
                val bMinX = blockAabbs[base]
                val hit = bMinX.isFinite() &&
                    blockAabbs[base + 3] >= viewMinZ0y && blockAabbs[base + 1] <= viewMaxZ0y &&
                    (fullWorldX || if (viewWrapsX) (blockAabbs[base + 2] >= vMinX || bMinX <= vWrapHi) else (blockAabbs[base + 2] >= vMinX && bMinX <= vMaxX))
                if (!hit) {
                    culledBlocks++
                    prevValid = false
                    block++
                    continue
                }
            }
            val segStart = if (useBlockCulling && totalBlocks > 0) maxOf(startIdx, block * BLOCK_VERTICES) else startIdx
            val segEnd = if (useBlockCulling && totalBlocks > 0) minOf(endIdx, (block + 1) * BLOCK_VERTICES) else endIdx
            val iterStart = if (prevValid && lastProcessedIdx == segStart) segStart + 1 else segStart
            for (i in iterStart..segEnd) {
                val z0x = zoom0Xy[i * 2]
                val z0y = zoom0Xy[i * 2 + 1]
                if (!z0x.isFinite() || !z0y.isFinite()) {
                    prevValid = false
                    lastProcessedIdx = i
                    continue
                }
                var dx0 = z0x - centerZ0x
                if (dx0 > 0.5) dx0 -= 1.0 else if (dx0 < -0.5) dx0 += 1.0
                val curX = anchorX + (dx0 * tileScale).toFloat()
                val curY = anchorY + ((z0y * worldTiles - centerTileY) * tilePxD).toFloat()
                if (!curX.isFinite() || !curY.isFinite()) {
                    prevValid = false
                    lastProcessedIdx = i
                    continue
                }
                val curInAabb = curX.toDouble() in qMinX..qMaxX && curY.toDouble() in qMinY..qMaxY
                if (!prevValid) {
                    prevValid = true; prevX = curX; prevY = curY; prevZ0x = z0x; prevInAabb = curInAabb
                    lastProcessedIdx = i
                    continue
                }
                var stepDx0 = z0x - prevZ0x
                if (stepDx0 > 0.5) stepDx0 -= 1.0 else if (stepDx0 < -0.5) stepDx0 += 1.0
                val segEndX = prevX + (stepDx0 * tileScale).toFloat()
                val segEndInAabb = segEndX.toDouble() in qMinX..qMaxX && curY.toDouble() in qMinY..qMaxY
                val segOffAabb = !prevInAabb && !segEndInAabb &&
                    ((prevX.toDouble() < qMinX && segEndX.toDouble() < qMinX) ||
                        (prevX.toDouble() > qMaxX && segEndX.toDouble() > qMaxX) ||
                        (prevY.toDouble() < qMinY && curY.toDouble() < qMinY) ||
                        (prevY.toDouble() > qMaxY && curY.toDouble() > qMaxY))
                if (segOffAabb) {
                    prevX = curX; prevY = curY; prevZ0x = z0x; prevInAabb = curInAabb
                    lastProcessedIdx = i
                    continue
                }
                if (i == endIdx || !prevInAabb || abs(segEndX - prevX) + abs(curY - prevY) >= MIN_VERTEX_STEP_PX) {
                    if (clipSegmentToPreparedQuad(prevX, prevY, segEndX, curY, quadPlanes, quadAabb, safePad, scratchClipped)) {
                        val cx0 = scratchClipped[0]; val cy0 = scratchClipped[1]
                        val cx1 = scratchClipped[2]; val cy1 = scratchClipped[3]
                        if (abs(cx1 - cx0) + abs(cy1 - cy0) >= 0.5f) onSegment(cx0, cy0, cx1, cy1)
                    }
                    prevX = curX; prevY = curY; prevZ0x = z0x; prevInAabb = curInAabb
                }
                lastProcessedIdx = i
            }
            block++
        }
        lastCulledBlockCount = culledBlocks
    }

    internal fun collectClippedPolylineSegmentsForTest(
        coords: DoubleArray,
        startIdx: Int,
        endIdx: Int,
        intZoom: Int,
        centerTileX: Double,
        centerTileY: Double,
        anchorX: Float,
        anchorY: Float,
        tilePx: Float,
        invQuad: FloatArray,
        padPx: Float,
        useBlockCulling: Boolean
    ): FloatArray {
        val safeZoom = intZoom.coerceIn(0, 30)
        val worldTiles = (1L shl safeZoom).toDouble()
        if (!prepareQuadClipPlanes(invQuad, padPx, scratchQuadPlanes, scratchQuadAabb)) return FloatArray(0)
        val zoom0Xy = ensureZoom0Cache(coords)
        var out = FloatArray(64)
        var outLen = 0
        forEachClippedPolylineSegment(
            zoom0Xy, cachedBlockAabbs, startIdx, endIdx, worldTiles, centerTileX, centerTileY,
            anchorX, anchorY, tilePx, scratchQuadPlanes, scratchQuadAabb, padPx.toDouble(), useBlockCulling
        ) { cx0, cy0, cx1, cy1 ->
            if (outLen + 4 > out.size) out = out.copyOf(out.size * 2)
            out[outLen++] = cx0; out[outLen++] = cy0; out[outLen++] = cx1; out[outLen++] = cy1
        }
        return if (outLen == out.size) out else out.copyOf(outLen)
    }

    private fun appendClippedPolylineRange(
        path: Path, zoom0Xy: DoubleArray, startIdx: Int, endIdx: Int, worldTiles: Double,
        centerTileX: Double, centerTileY: Double, anchorX: Float, anchorY: Float, tilePx: Float,
        quadPlanes: DoubleArray, quadAabb: DoubleArray, safePad: Double, hasLastStart: Boolean
    ): Boolean {
        var hasLast = hasLastStart
        var emittedAny = false
        forEachClippedPolylineSegment(
            zoom0Xy, cachedBlockAabbs, startIdx, endIdx, worldTiles, centerTileX, centerTileY,
            anchorX, anchorY, tilePx, quadPlanes, quadAabb, safePad, useBlockCulling = true
        ) { cx0, cy0, cx1, cy1 ->
            if (!hasLast || abs(cx0 - scratchLastEmitted[0]) + abs(cy0 - scratchLastEmitted[1]) > 0.5f) path.moveTo(cx0, cy0)
            path.lineTo(cx1, cy1)
            scratchLastEmitted[0] = cx1; scratchLastEmitted[1] = cy1
            hasLast = true; emittedAny = true
        }
        return emittedAny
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
        isNight: Boolean,
        invQuad: FloatArray = EMPTY_QUAD,
        viewportHalfBoundPx: Float = 2048f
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
        val halfBound = if (viewportHalfBoundPx.isFinite() && viewportHalfBoundPx > 1f) viewportHalfBoundPx else 2048f
        val activeQuad = if (invQuad.size >= 8 && isQuadFinite(invQuad)) {
            invQuad
        } else {
            fallbackQuad[0] = anchorX - halfBound
            fallbackQuad[1] = anchorY - halfBound
            fallbackQuad[2] = anchorX + halfBound
            fallbackQuad[3] = anchorY - halfBound
            fallbackQuad[4] = anchorX + halfBound
            fallbackQuad[5] = anchorY + halfBound
            fallbackQuad[6] = anchorX - halfBound
            fallbackQuad[7] = anchorY + halfBound
            fallbackQuad
        }
        val clipPadPx = 16f * d
        val safePad = clipPadPx.toDouble()

        val casingArgb = if (isNight) 0xE6060B14.toInt() else 0xD90E1726.toInt()
        casingPaint.color = casingArgb
        corePaint.color = accentArgb
        traveledPaint.color = if (isNight) 0x885A6B82.toInt() else 0x8864748B.toInt()
        dashedCorePaint.color = accentArgb
        offRoutePaint.color = if (isNight) 0xEEFFB74D.toInt() else 0xEED97706.toInt()
        pinHaloPaint.color = casingArgb
        pinOuterPaint.color = accentArgb

        if (pointCount >= 2 && prepareQuadClipPlanes(activeQuad, clipPadPx, scratchQuadPlanes, scratchQuadAabb)) {
            val zoom0Xy = ensureZoom0Cache(coords)
            val segIdx = route.progressSegmentIndex.coerceIn(0, pointCount - 2)
            val hasA = projectCachedPointInto(
                zoom0Xy, segIdx, safeZoom, worldTiles, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchPtA
            )
            val ax = scratchPtA[0]
            val ay = scratchPtA[1]
            val hasB = if (hasA) {
                projectUnwrappedNextInto(
                    zoom0Xy, segIdx, segIdx + 1, ax, safeZoom, worldTiles, centerTileY, anchorY, tilePx, scratchPtB
                )
            } else {
                projectCachedPointInto(
                    zoom0Xy, segIdx + 1, safeZoom, worldTiles, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchPtB
                )
            }
            val bx = scratchPtB[0]
            val by = scratchPtB[1]

            val worldPx = (worldTiles * tilePx.toDouble()).toFloat()
            val t: Float
            val splitX: Float
            val splitY: Float
            val hasSplit: Boolean
            if (hasA && hasB && carFinite) {
                val segMidX = (ax + bx) * 0.5f
                val carForSplitX = unwrapPeriodicX(carScreenX, segMidX, worldPx)
                val dx = bx - ax
                val dy = by - ay
                val lenSq = dx * dx + dy * dy
                t = if (lenSq.isFinite() && lenSq > 1e-4f) {
                    val rawT = ((carForSplitX - ax) * dx + (carScreenY - ay) * dy) / lenSq
                    if (rawT.isFinite()) rawT.coerceIn(0f, 1f) else 0f
                } else 0f
                val sx = ax + t * dx
                val sy = ay + t * dy
                hasSplit = sx.isFinite() && sy.isFinite()
                splitX = sx
                splitY = sy
            } else if (hasA) {
                t = 0f; splitX = ax; splitY = ay; hasSplit = true
            } else if (hasB) {
                t = 1f; splitX = bx; splitY = by; hasSplit = true
            } else {
                t = 0f; splitX = Float.NaN; splitY = Float.NaN; hasSplit = false
            }

            // 1. Traveled portion: 0..segIdx -> snapped split point (clipped to activeQuad)
            traveledPath.rewind()
            var hasTraveled = false
            if (segIdx > 0) {
                hasTraveled = appendClippedPolylineRange(
                    traveledPath, zoom0Xy, 0, segIdx, worldTiles,
                    centerTileX, centerTileY, anchorX, anchorY, tilePx,
                    scratchQuadPlanes, scratchQuadAabb, safePad, hasLastStart = false
                )
            }
            if (hasA && hasSplit && hypot((splitX - ax).toDouble(), (splitY - ay).toDouble()) >= 1.0) {
                if (appendClippedSegment(
                        traveledPath, ax, ay, splitX, splitY,
                        scratchQuadPlanes, scratchQuadAabb, safePad, hasTraveled
                    )
                ) {
                    hasTraveled = true
                }
            }
            if (hasTraveled) canvas.drawPath(traveledPath, traveledPaint)

            // 2. Remaining portion: split point -> (segIdx + 1)..last (clipped to activeQuad)
            remainingPath.rewind()
            var hasRemaining = false
            if (hasSplit && hasB) {
                hasRemaining = appendClippedSegment(
                    remainingPath, splitX, splitY, bx, by,
                    scratchQuadPlanes, scratchQuadAabb, safePad, hasLast = false
                )
            }
            val lastIdx = pointCount - 1
            if (segIdx + 1 < lastIdx) {
                if (appendClippedPolylineRange(
                        remainingPath, zoom0Xy, segIdx + 1, lastIdx, worldTiles,
                        centerTileX, centerTileY, anchorX, anchorY, tilePx,
                        scratchQuadPlanes, scratchQuadAabb, safePad, hasLastStart = hasRemaining
                    )
                ) {
                    hasRemaining = true
                }
            }
            if (hasRemaining) {
                canvas.drawPath(remainingPath, casingPaint)
                canvas.drawPath(remainingPath, if (route.isOfflineFallback) dashedCorePaint else corePaint)
            }

            // 3. Off-route dashed connector from car pixel to snapped route point (clipped to activeQuad)
            if (route.isOffRoute && carFinite && hasSplit) {
                val carForOffRouteX = unwrapPeriodicX(carScreenX, splitX, worldPx)
                if (abs(carForOffRouteX - splitX) + abs(carScreenY - splitY) >= 2f) {
                    offRoutePath.rewind()
                    if (appendClippedSegment(
                            offRoutePath, carForOffRouteX, carScreenY, splitX, splitY,
                            scratchQuadPlanes, scratchQuadAabb, safePad, hasLast = false
                        )
                    ) {
                        canvas.drawPath(offRoutePath, offRoutePaint)
                    }
                }
            }
        }

        // 4. Destination pin at (destLat, destLon), frustum-culled against activeQuad
        if (route.destLat.isFinite() && route.destLon.isFinite() &&
            route.destLat in -90.0..90.0 && route.destLon in -180.0..180.0
        ) {
            projectLatLonToMapPlaneInto(
                route.destLat, route.destLon,
                safeZoom, centerTileX, centerTileY, anchorX, anchorY, tilePx, scratchTileXy, scratchPtA
            )
            val destX = scratchPtA[0]
            val destY = scratchPtA[1]
            if (destX.isFinite() && destY.isFinite() &&
                MapFrustumCuller.tileIntersectsQuad(
                    destX - pinHaloRadiusPx, destY - pinHaloRadiusPx,
                    destX + pinHaloRadiusPx, destY + pinHaloRadiusPx,
                    activeQuad
                )
            ) {
                canvas.drawCircle(destX, destY, pinHaloRadiusPx, pinHaloPaint)
                canvas.drawCircle(destX, destY, pinOuterRadiusPx, pinOuterPaint)
                canvas.drawCircle(destX, destY, pinInnerRadiusPx, pinInnerPaint)
            }
        }
    }

    companion object {
        private const val MIN_VERTEX_STEP_PX = 1.5f
        private const val BLOCK_VERTICES = 64
        private val EMPTY_QUAD = FloatArray(0)

        internal fun unwrapPeriodicX(x: Float, refX: Float, worldPx: Float): Float {
            if (!x.isFinite() || !refX.isFinite() || !worldPx.isFinite() || worldPx <= 0f) return x
            val k = ((x - refX).toDouble() / worldPx.toDouble()).roundToLong()
            return (x.toDouble() - k * worldPx.toDouble()).toFloat()
        }

        private fun isQuadFinite(quad: FloatArray): Boolean {
            for (i in 0..7) {
                if (!quad[i].isFinite()) return false
            }
            return true
        }

        /**
         * Precomputes the 4 inward-facing unit half-planes (`[vx, vy, nx, ny] x 4` in [outPlanes])
         * and tight padded bounding box (`[minX, minY, maxX, maxY]` in [outAabb]) once per frame,
         * eliminating per-segment `hypot()` and orientation scans.
         */
        internal fun prepareQuadClipPlanes(
            quad: FloatArray,
            padPx: Float,
            outPlanes: DoubleArray,
            outAabb: DoubleArray
        ): Boolean {
            if (quad.size < 8 || outPlanes.size < 16 || outAabb.size < 4 || !isQuadFinite(quad)) return false
            val safePad = if (padPx.isFinite() && padPx >= 0f) padPx.toDouble() else 0.0

            var area2 = 0.0
            for (i in 0..3) {
                val next = (i + 1) and 3
                area2 += quad[i * 2].toDouble() * quad[next * 2 + 1].toDouble() -
                    quad[next * 2].toDouble() * quad[i * 2 + 1].toDouble()
            }
            if (!area2.isFinite() || abs(area2) <= 1e-6) return false
            val orient = if (area2 > 0.0) 1.0 else -1.0

            for (i in 0..3) {
                val next = (i + 1) and 3
                val vx = quad[i * 2].toDouble()
                val vy = quad[i * 2 + 1].toDouble()
                val ex = quad[next * 2].toDouble() - vx
                val ey = quad[next * 2 + 1].toDouble() - vy
                val eLen = hypot(ex, ey)
                if (!eLen.isFinite() || eLen <= 1e-9) return false
                val base = i * 4
                outPlanes[base] = vx
                outPlanes[base + 1] = vy
                outPlanes[base + 2] = (-ey / eLen) * orient
                outPlanes[base + 3] = (ex / eLen) * orient
            }

            // Exact padded-quad AABB via intersections of consecutive shifted half-planes.
            var minX = Double.POSITIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            var aabbValid = true
            for (i in 0..3) {
                val b0 = i * 4
                val b1 = ((i + 1) and 3) * 4
                val n0x = outPlanes[b0 + 2]
                val n0y = outPlanes[b0 + 3]
                val n1x = outPlanes[b1 + 2]
                val n1y = outPlanes[b1 + 3]
                val det = n0x * n1y - n0y * n1x
                if (!det.isFinite() || det * orient <= 1e-9) {
                    aabbValid = false
                    break
                }
                val c0 = n0x * outPlanes[b0] + n0y * outPlanes[b0 + 1] - safePad
                val c1 = n1x * outPlanes[b1] + n1y * outPlanes[b1 + 1] - safePad
                val ix = (c0 * n1y - c1 * n0y) / det
                val iy = (n0x * c1 - n1x * c0) / det
                if (!ix.isFinite() || !iy.isFinite()) {
                    aabbValid = false
                    break
                }
                if (ix < minX) minX = ix
                if (ix > maxX) maxX = ix
                if (iy < minY) minY = iy
                if (iy > maxY) maxY = iy
            }
            if (aabbValid) {
                outAabb[0] = minX - 1e-3
                outAabb[1] = minY - 1e-3
                outAabb[2] = maxX + 1e-3
                outAabb[3] = maxY + 1e-3
            } else {
                outAabb[0] = Double.NEGATIVE_INFINITY
                outAabb[1] = Double.NEGATIVE_INFINITY
                outAabb[2] = Double.POSITIVE_INFINITY
                outAabb[3] = Double.POSITIVE_INFINITY
            }
            return true
        }

        internal fun clipSegmentToPreparedQuad(
            x0: Float,
            y0: Float,
            x1: Float,
            y1: Float,
            quadPlanes: DoubleArray,
            quadAabb: DoubleArray,
            safePad: Double,
            outSegment: FloatArray
        ): Boolean {
            if (quadPlanes.size < 16 || quadAabb.size < 4 || outSegment.size < 4 ||
                !x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite()
            ) return false

            val px0 = x0.toDouble()
            val py0 = y0.toDouble()
            val px1 = x1.toDouble()
            val py1 = y1.toDouble()
            val segMinX = if (px0 < px1) px0 else px1
            val segMaxX = if (px0 > px1) px0 else px1
            if (segMaxX < quadAabb[0] || segMinX > quadAabb[2]) return false
            val segMinY = if (py0 < py1) py0 else py1
            val segMaxY = if (py0 > py1) py0 else py1
            if (segMaxY < quadAabb[1] || segMinY > quadAabb[3]) return false

            val dx = px1 - px0
            val dy = py1 - py0
            var tMin = 0.0
            var tMax = 1.0

            for (i in 0..3) {
                val base = i * 4
                val vx = quadPlanes[base]
                val vy = quadPlanes[base + 1]
                val nx = quadPlanes[base + 2]
                val ny = quadPlanes[base + 3]
                val num = (px0 - vx) * nx + (py0 - vy) * ny + safePad
                val den = dx * nx + dy * ny
                if (!num.isFinite() || !den.isFinite()) return false

                if (abs(den) <= 1e-12) {
                    if (num < 0.0) return false
                } else {
                    val t = -num / den
                    if (den > 0.0) {
                        if (t > tMin) tMin = t
                    } else {
                        if (t < tMax) tMax = t
                    }
                    if (tMin > tMax) return false
                }
            }

            val cx0 = (px0 + tMin * dx).toFloat()
            val cy0 = (py0 + tMin * dy).toFloat()
            val cx1 = (px0 + tMax * dx).toFloat()
            val cy1 = (py0 + tMax * dy).toFloat()
            if (!cx0.isFinite() || !cy0.isFinite() || !cx1.isFinite() || !cy1.isFinite()) return false
            outSegment[0] = cx0
            outSegment[1] = cy0
            outSegment[2] = cx1
            outSegment[3] = cy1
            return true
        }

        /**
         * Winding-independent Cyrus-Beck 2D line clipper against convex 4-vertex
         * [quad] (`x0,y0..x3,y3`) expanded outward by [padPx]. Writes `[cx0, cy0, cx1, cy1]` into
         * [outSegment] and returns true when the clipped segment lies inside the padded quad.
         */
        internal fun clipSegmentToConvexQuad(
            x0: Float,
            y0: Float,
            x1: Float,
            y1: Float,
            quad: FloatArray,
            padPx: Float,
            outSegment: FloatArray
        ): Boolean {
            val planes = DoubleArray(16)
            val aabb = DoubleArray(4)
            if (!prepareQuadClipPlanes(quad, padPx, planes, aabb)) return false
            val safePad = if (padPx.isFinite() && padPx >= 0f) padPx.toDouble() else 0.0
            return clipSegmentToPreparedQuad(x0, y0, x1, y1, planes, aabb, safePad, outSegment)
        }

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
