package tools.hulauncher.ui.map

import android.graphics.Camera
import android.graphics.Canvas as AndroidCanvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileCoordMath
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

@Immutable
internal class MapPaletteColors(
    val bg: Color,
    val gridArgb: Int,
    val beamArgb: Int,
    val haloArgb: Int,
    val chevronArgb: Int,
    val horizonTopArgb: Int,
    val horizonColors: IntArray
)

/**
 * Stateful camera, pan, pinch-zoom, and optimistic +/- button coordinator for [NativeMapView].
 */
@Stable
internal class MapInteractionState(initialLat: Double, initialLon: Double, initialZoom: Int) {
    var is3D by mutableStateOf(true)
        private set
    var isUserPanning by mutableStateOf(false)
        private set
    private val pinchZoomActiveState = mutableStateOf(false)
    val isPinchZoomActive: Boolean get() = pinchZoomActiveState.value
    private val panCenterLatState = mutableDoubleStateOf(initialLat)
    private val panCenterLonState = mutableDoubleStateOf(initialLon)
    private val lastInteractionMsRef = AtomicLong(0L)
    private val lastPinchMsRef = AtomicLong(0L)
    private val lastReportedZoomRef = AtomicInteger(initialZoom.coerceIn(6, 18))
    private val zoomAnim = Animatable(initialZoom.toFloat().coerceIn(6f, 18f))
    private val pinchZoomState = mutableFloatStateOf(initialZoom.toFloat().coerceIn(6f, 18f))
    private val displayZoomState = mutableIntStateOf(initialZoom.coerceIn(6, 18))
    var pendingPinchHandoff by mutableStateOf(false)
        private set
    var pendingZoomTarget by mutableIntStateOf(-1)
        private set
    var pendingZoomNonce by mutableIntStateOf(0)
        private set
    private val pendingZoomDeadlineMs = AtomicLong(0L)

    val displayZoom: State<Int> get() = displayZoomState
    val displayZoomInt: Int get() = displayZoomState.intValue

    val hasPinchZoomPriority: Boolean
        get() = isPinchZoomActive || pendingPinchHandoff

    fun currentAnimatedZoom(): Float = zoomAnim.value

    suspend fun animateZoomToward(targetZoom: Float) {
        if (abs(zoomAnim.value - targetZoom) >= 0.005f) {
            zoomAnim.animateTo(
                targetValue = targetZoom,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 0.01f)
            )
        }
    }

    fun toggle3D() {
        is3D = !is3D
    }

    fun expirePinchZoom() {
        pinchZoomActiveState.value = false
    }

    fun panCenterLat(): Double = panCenterLatState.doubleValue
    fun panCenterLon(): Double = panCenterLonState.doubleValue
    fun lastInteractionMs(): Long = lastInteractionMsRef.get()
    fun lastPinchMs(): Long = lastPinchMsRef.get()
    fun remainingPendingZoomMs(nowMonoMs: Long): Long = pendingZoomDeadlineMs.get() - nowMonoMs

    fun effectiveTargetZoom(autoZoom: Int): Float {
        val effectiveAuto = if (pendingZoomTarget in 6..18) pendingZoomTarget else autoZoom
        return (if (isUserPanning) displayZoomState.intValue else effectiveAuto).toFloat().coerceIn(6f, 18f)
    }

    fun activeZoom(): Float {
        val raw = if (hasPinchZoomPriority) pinchZoomState.floatValue else zoomAnim.value
        return if (raw.isFinite()) raw.coerceIn(6f, 18f) else 16f
    }

    suspend fun completePendingPinchHandoff() {
        if (!pendingPinchHandoff) return
        val pinchVal = pinchZoomState.floatValue
        if (pinchVal.isFinite()) zoomAnim.snapTo(pinchVal.coerceIn(6f, 18f))
        pendingPinchHandoff = false
    }

    fun recenter() {
        isUserPanning = false
        pinchZoomActiveState.value = false
    }

    fun clearPendingZoom() {
        pendingZoomTarget = -1
        pendingZoomDeadlineMs.set(0L)
    }

    fun syncPendingOrAutoZoom(autoZoom: Int, forceExpire: Boolean) {
        val expired = forceExpire ||
            (pendingZoomTarget >= 0 && SystemClock.elapsedRealtime() >= pendingZoomDeadlineMs.get())
        val resolved = resolvePendingZoomTarget(pendingZoomTarget, autoZoom, expired)
        pendingZoomTarget = resolved
        if (resolved >= 0) return
        pendingZoomDeadlineMs.set(0L)
        val clamped = autoZoom.coerceIn(6, 18)
        if (!hasPinchZoomPriority) pinchZoomState.floatValue = clamped.toFloat()
        lastReportedZoomRef.set(clamped)
        displayZoomState.intValue = clamped
    }

    fun onZoomButtonDelta(delta: Int, latestAutoZoom: Int, onManualZoom: (Int) -> Unit) {
        val nowMono = SystemClock.elapsedRealtime()
        if (isUserPanning) lastInteractionMsRef.set(nowMono)
        val baseZoom = resolveZoomDeltaBase(
            isPinchZoomActive = hasPinchZoomPriority,
            isUserPanning = isUserPanning,
            pinchZoomFloat = pinchZoomState.floatValue,
            displayZoom = displayZoomState.intValue,
            lastReportedZoom = lastReportedZoomRef.get()
        )
        val next = (baseZoom + delta).coerceIn(6, 18)
        pinchZoomState.floatValue = next.toFloat()
        pinchZoomActiveState.value = false
        lastReportedZoomRef.set(next)
        displayZoomState.intValue = next
        if (!isUserPanning && next != latestAutoZoom) {
            pendingZoomDeadlineMs.set(nowMono + 2_500L)
            pendingZoomTarget = next
            pendingZoomNonce++
        } else {
            clearPendingZoom()
        }
        onManualZoom(next)
    }

    fun applyTransformGesture(
        panX: Float,
        panY: Float,
        zoomChange: Float,
        carLat: Double,
        carLon: Double,
        bearingDeg: Double,
        tiltDeg: Double,
        density: Float,
        manualZoomLockedRef: AtomicBoolean,
        onManualZoom: (Int) -> Unit
    ) {
        val panFinite = panX.isFinite() && panY.isFinite()
        val panDistSq = if (panFinite) panX * panX + panY * panY else 0f
        val didZoom = zoomChange.isFinite() && zoomChange != 1f &&
            zoomChange > 0.2f && abs(zoomChange - 1f) > 0.008f
        val didPan = panFinite && shouldEnterPanOnTransform(panDistSq, didZoom, isUserPanning, isPinchZoomActive)
        if (!didPan && !didZoom) return

        val nowMono = SystemClock.elapsedRealtime()
        lastInteractionMsRef.set(nowMono)
        if (didPan && !didZoom && isPinchZoomActive) {
            pinchZoomActiveState.value = false
        }
        if (didPan && !isUserPanning) {
            panCenterLatState.doubleValue = carLat
            panCenterLonState.doubleValue = carLon
            isUserPanning = true
        }
        if (didZoom) applyPinchZoomStep(zoomChange, nowMono, manualZoomLockedRef, onManualZoom)
        if (didPan) applyPanDelta(panX, panY, bearingDeg, tiltDeg, density)
    }

    private fun applyPinchZoomStep(
        zoomChange: Float,
        nowMono: Long,
        manualZoomLockedRef: AtomicBoolean,
        onManualZoom: (Int) -> Unit
    ) {
        if (!isPinchZoomActive) {
            pinchZoomState.floatValue = activeZoom()
            pendingPinchHandoff = true
            pinchZoomActiveState.value = true
        }
        lastPinchMsRef.set(nowMono)
        pendingZoomTarget = -1
        val deltaZ = (ln(zoomChange.toDouble()) / ln(2.0)).toFloat()
        if (!deltaZ.isFinite()) return
        val nextZ = (pinchZoomState.floatValue + deltaZ).coerceIn(6f, 18f)
        pinchZoomState.floatValue = nextZ
        val rounded = nextZ.roundToInt()
        if (displayZoomState.intValue != rounded) displayZoomState.intValue = rounded
        val prev = lastReportedZoomRef.getAndSet(rounded)
        if (rounded != prev || !manualZoomLockedRef.get()) onManualZoom(rounded)
    }

    private fun applyPanDelta(panX: Float, panY: Float, bearingDeg: Double, tiltDeg: Double, density: Float) {
        val activeZoom = activeZoom()
        val (nextLat, nextLon) = computePannedLatLon(
            lat = panCenterLatState.doubleValue,
            lon = panCenterLonState.doubleValue,
            panX = panX,
            panY = panY,
            bearingDeg = bearingDeg,
            tiltDeg = tiltDeg,
            zoom = activeZoom.toDouble(),
            density = density
        )
        panCenterLatState.doubleValue = nextLat
        panCenterLonState.doubleValue = nextLon
    }
}

/**
 * Zero-allocation native Android Canvas renderer for 2.5D/3D tile projection, frustum culling,
 * route polyline overlay, car chevron, and horizon atmospheric haze (zero FBO passes).
 */
internal class MapDrawScratch {
    private val camera = Camera()
    private val matrix = Matrix()
    private val invMatrix = Matrix()
    private val invMatrixVals = FloatArray(9)
    private val screenCorners = FloatArray(8)
    private val preparedQuad = PreparedFrustumQuad()
    private val emptyQuad = FloatArray(0)
    private val carTileXy = DoubleArray(2)
    private val panTileXy = DoubleArray(2)
    private val visibleBounds = IntArray(4)
    private val dstRect = RectF()
    private val ancestorSrcRect = Rect()
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f }
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chevronStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3.5f; color = 0xFFFFFFFF.toInt()
    }
    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val horizonPaint = Paint(Paint.DITHER_FLAG)
    private val chevronPath = Path().apply { moveTo(0f, -21f); lineTo(15f, 14f); lineTo(0f, 7f); lineTo(-15f, 14f); close() }
    private val beamPath = Path().apply { moveTo(0f, -6f); lineTo(-42f, -110f); lineTo(42f, -110f); close() }
    private val clipPath = Path()
    private val clipRectF = RectF()
    private val clipCache = FloatArray(3)
    private val horizonCache = IntArray(2)
    private val horizonStops = floatArrayOf(0f, 0.55f, 1f)

    internal fun sanitizeDensity(density: Float): Float =
        if (density.isFinite()) density.coerceIn(1f, 1.5f) else 1f

    fun drawMapFrame(
        native: AndroidCanvas,
        w: Float,
        h: Float,
        density: Float,
        cornerRadiusPx: Float,
        hazeHeightPx: Float,
        carLat: Double,
        carLon: Double,
        interaction: MapInteractionState,
        rawBearing: Float,
        rawTilt: Float,
        rawAnchorY: Float,
        tileRepository: TileRepository,
        routeRenderer: MapRouteOverlayRenderer,
        activeRoute: ActiveRouteState,
        isNight: Boolean,
        colors: MapPaletteColors
    ) {
        if (!w.isFinite() || !h.isFinite() || w <= 1f || h <= 1f) return
        val animatedZoom = interaction.activeZoom()
        val animatedBearing = if (rawBearing.isFinite()) rawBearing else 0f
        val animatedTilt = if (rawTilt.isFinite()) rawTilt.coerceIn(0f, 60f) else 0f
        val anchorX = w * 0.50f
        val anchorY = h * (if (rawAnchorY.isFinite()) rawAnchorY.coerceIn(0.2f, 0.85f) else 0.52f)
        val safeDensity = sanitizeDensity(density)

        prepareClipPath(w, h, cornerRadiusPx)
        native.save()
        try {
            native.clipPath(clipPath)

            val intZoom = floor(animatedZoom.toDouble()).toInt().coerceIn(6, 18)
            val tilePx = 256f * safeDensity * 2.0.pow((animatedZoom - intZoom).toDouble()).toFloat()
            TileCoordMath.latLonToTileInto(carLat, carLon, intZoom.toDouble(), carTileXy)
            val centerTileX: Double
            val centerTileY: Double
            if (interaction.isUserPanning) {
                TileCoordMath.latLonToTileInto(interaction.panCenterLat(), interaction.panCenterLon(), intZoom.toDouble(), panTileXy)
                centerTileX = panTileXy[0]; centerTileY = panTileXy[1]
            } else {
                centerTileX = carTileXy[0]; centerTileY = carTileXy[1]
            }

            native.save()
            try {
                val invQuadValid = applyCameraAndCull(native, w, h, anchorX, anchorY, animatedTilt, animatedBearing, centerTileX, centerTileY, tilePx, intZoom)
                drawVisibleTiles(native, tileRepository, intZoom, anchorX, anchorY, centerTileX, centerTileY, tilePx, invQuadValid, colors.gridArgb)

                val carDxTiles = MapRouteOverlayRenderer.wrapTileDeltaX(carTileXy[0] - centerTileX, intZoom)
                val carScreenX = anchorX + (carDxTiles * tilePx).toFloat()
                val carScreenY = anchorY + ((carTileXy[1] - centerTileY) * tilePx).toFloat()
                if (activeRoute is ActiveRouteState.Active) {
                    routeRenderer.draw(
                        canvas = native, route = activeRoute, intZoom = intZoom,
                        centerTileX = centerTileX, centerTileY = centerTileY, anchorX = anchorX, anchorY = anchorY,
                        tilePx = tilePx, carScreenX = carScreenX, carScreenY = carScreenY,
                        accentArgb = colors.chevronArgb, isNight = isNight,
                        invQuad = if (invQuadValid) screenCorners else emptyQuad,
                        viewportHalfBoundPx = maxOf(w, h) * 1.5f
                    )
                }
                drawCarChevron(native, carScreenX, carScreenY, animatedBearing, invQuadValid, colors)
            } finally {
                native.restore()
            }

            if (animatedTilt > 0.5f) {
                drawHorizonHaze(native, w, hazeHeightPx, animatedTilt, colors.horizonTopArgb, colors.horizonColors)
            }
            tileRepository.onMapFrameDrawn()
        } catch (t: Throwable) {
            clipCache[0] = Float.NaN
            throw t
        } finally {
            native.restore()
        }
    }

    internal fun prepareClipPath(w: Float, h: Float, cornerRadiusPx: Float): Boolean {
        val safeCorner = if (cornerRadiusPx.isFinite()) cornerRadiusPx.coerceAtLeast(0f) else 0f
        if (clipCache[0] == w && clipCache[1] == h && clipCache[2] == safeCorner) return false
        clipCache[0] = w
        clipCache[1] = h
        clipCache[2] = safeCorner
        clipRectF.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(clipRectF, safeCorner, safeCorner, Path.Direction.CW)
        return true
    }

    private fun applyCameraAndCull(
        native: AndroidCanvas,
        w: Float,
        h: Float,
        anchorX: Float,
        anchorY: Float,
        animatedTilt: Float,
        animatedBearing: Float,
        centerTileX: Double,
        centerTileY: Double,
        tilePx: Float,
        intZoom: Int
    ): Boolean {
        matrix.reset()
        if (animatedTilt > 0.5f) {
            camera.save()
            camera.setLocation(0f, 0f, -18f)
            camera.rotateX(animatedTilt)
            camera.getMatrix(matrix)
            camera.restore()
            matrix.preTranslate(-anchorX, -anchorY)
            matrix.postTranslate(anchorX, anchorY)
        }
        matrix.preRotate(-animatedBearing, anchorX, anchorY)
        native.concat(matrix)

        screenCorners[0] = 0f; screenCorners[1] = 0f
        screenCorners[2] = w; screenCorners[3] = 0f
        screenCorners[4] = w; screenCorners[5] = h
        screenCorners[6] = 0f; screenCorners[7] = h
        val invQuadValid = matrix.invert(invMatrix) && run {
            invMatrix.getValues(invMatrixVals)
            if (allScreenCornersPositiveW(invMatrixVals, w, h)) {
                invMatrix.mapPoints(screenCorners)
                preparedQuad.prepare(screenCorners)
            } else false
        }
        MapFrustumCuller.computeVisibleBoundsInto(
            invQuadPx = if (invQuadValid) screenCorners else emptyQuad,
            anchorX = anchorX, anchorY = anchorY,
            centerTileX = centerTileX, centerTileY = centerTileY,
            tilePx = tilePx, zoom = intZoom, outBounds = visibleBounds,
            maxHalfSpanTiles = if (tilePx < 300f) 6 else MapFrustumCuller.DEFAULT_MAX_HALF_SPAN
        )
        return invQuadValid
    }

    private fun drawVisibleTiles(
        native: AndroidCanvas,
        tileRepository: TileRepository,
        intZoom: Int,
        anchorX: Float,
        anchorY: Float,
        centerTileX: Double,
        centerTileY: Double,
        tilePx: Float,
        invQuadValid: Boolean,
        gridColorArgb: Int
    ) {
        gridPaint.color = gridColorArgb
        val minTx = visibleBounds[0]; val maxTx = visibleBounds[1]
        val minTy = visibleBounds[2]; val maxTy = visibleBounds[3]
        for (ty in minTy..maxTy) {
            val top = anchorY + ((ty - centerTileY) * tilePx).toFloat()
            for (txRaw in minTx..maxTx) {
                val left = anchorX + ((txRaw - centerTileX) * tilePx).toFloat()
                if (invQuadValid && !preparedQuad.intersectsRect(left, top, left + tilePx, top + tilePx)) {
                    continue
                }
                val txWrapped = TileCoordMath.wrapTileX(intZoom, txRaw)
                dstRect.set(left - 0.8f, top - 0.8f, left + tilePx + 0.8f, top + tilePx + 0.8f)
                drawSingleTileOrFallback(native, tileRepository, intZoom, txWrapped, ty)
            }
        }
    }

    private fun drawSingleTileOrFallback(
        native: AndroidCanvas,
        tileRepository: TileRepository,
        intZoom: Int,
        txWrapped: Int,
        ty: Int
    ) {
        val bmp = tileRepository.getTileOrSchedule(intZoom, txWrapped, ty)
        if (bmp != null && !bmp.isRecycled) {
            native.drawBitmap(bmp, null, dstRect, tilePaint)
            return
        }
        val ancestorBmp = tileRepository.findAncestorTile(
            intZoom, txWrapped, ty, ancestorSrcRect, TileAncestorMath.MAX_ANCESTOR_STEPS
        )
        if (ancestorBmp != null && !ancestorBmp.isRecycled) {
            native.drawBitmap(ancestorBmp, ancestorSrcRect, dstRect, tilePaint)
        } else {
            native.drawRect(dstRect, gridPaint)
        }
    }

    private fun drawCarChevron(
        native: AndroidCanvas,
        carScreenX: Float,
        carScreenY: Float,
        animatedBearing: Float,
        invQuadValid: Boolean,
        colors: MapPaletteColors
    ) {
        if (!carScreenX.isFinite() || !carScreenY.isFinite()) return
        if (invQuadValid && !preparedQuad.intersectsRect(
                carScreenX - 120f, carScreenY - 120f, carScreenX + 120f, carScreenY + 120f
            )
        ) return
        native.save()
        try {
            native.translate(carScreenX, carScreenY)
            native.rotate(animatedBearing)
            beamPaint.color = colors.beamArgb
            native.drawPath(beamPath, beamPaint)
            beamPaint.color = colors.haloArgb
            native.drawCircle(0f, 0f, 24f, beamPaint)
            chevronPaint.color = colors.chevronArgb
            native.drawPath(chevronPath, chevronPaint)
            native.drawPath(chevronPath, chevronStrokePaint)
        } finally {
            native.restore()
        }
    }

    private fun drawHorizonHaze(
        native: AndroidCanvas,
        w: Float,
        hazeHeightPx: Float,
        animatedTilt: Float,
        horizonTopArgb: Int,
        horizonColors: IntArray
    ) {
        if (!hazeHeightPx.isFinite() || hazeHeightPx <= 0f) return
        val hazePxInt = hazeHeightPx.roundToInt().coerceAtLeast(1)
        if (horizonCache[0] != hazePxInt || horizonCache[1] != horizonTopArgb) {
            horizonCache[0] = hazePxInt
            horizonCache[1] = horizonTopArgb
            horizonPaint.shader = LinearGradient(
                0f, 0f, 0f, hazeHeightPx,
                horizonColors, horizonStops, Shader.TileMode.CLAMP
            )
        }
        horizonPaint.alpha = ((animatedTilt / 44f).coerceIn(0f, 1f) * 255f).roundToInt()
        native.drawRect(0f, 0f, w, hazeHeightPx, horizonPaint)
    }
}
