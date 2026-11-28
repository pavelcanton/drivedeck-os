package tools.hulauncher.ui.map

import android.graphics.Bitmap
import android.graphics.Camera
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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.MapFrustumCuller
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private val SHAPE_MAP_22 = RoundedCornerShape(22.dp)
private val EMPTY_ROUTE_FLOW: StateFlow<ActiveRouteState> = MutableStateFlow(ActiveRouteState.Idle)
private val EMPTY_MANEUVER_BITMAP_FLOW: StateFlow<Bitmap?> = MutableStateFlow(null)

@Immutable
private data class MapViewportTier(
    val veryCompactHeight: Boolean = false,
    val compactControls: Boolean = false,
    val pillSizeDp: Int = 46,
    val showSpeedBadge: Boolean = true
)

@Immutable
private data class MapCoord(
    val lat: Double,
    val lon: Double
)

/**
 * Pure Native Kotlin 2.5D/3D Tile Map Engine (Zero WebView / Zero Leaflet).
 *
 * Performance architecture for PowerVR GE8320 + Cortex-A53:
 * - Zero `Modifier.clip(RoundedCornerShape)` offscreen FBO passes: uses hardware scissor
 *   `clipToBounds()` + pre-built `Canvas.clipPath` rounded rect.
 * - Zero per-tile `ColorMatrixColorFilter` fragment shaders: night tiles are pre-tinted on IO via
 *   `TileRepository` 64K RGB_565 LUT.
 * - Zero 1 Hz idle recompositions: `telemetryFlow` is sliced into narrow `distinctUntilChanged` flows
 *   for zoom/bearing/status/speed leaves; live coordinates are read strictly inside `Canvas.onDraw`.
 * - Zero per-frame heap allocations in `Canvas.onDraw` (`DoubleArray(2)`, `IntArray(4)`, cached paints/colors).
 * - Zero `BoxWithConstraints` `SubcomposeLayout` passes: uses single-pass `Box` + `onSizeChanged`.
 */
@Composable
fun NativeMapView(
    telemetryFlow: StateFlow<TelemetryState>,
    tileRepository: TileRepository,
    navFlow: StateFlow<NavInstruction?>,
    onManualZoom: (Int) -> Unit,
    onOpenYandexMaps: () -> Unit,
    modifier: Modifier = Modifier,
    compactMode: Boolean = false,
    routeFlow: StateFlow<ActiveRouteState> = EMPTY_ROUTE_FLOW,
    navManeuverBitmapFlow: StateFlow<Bitmap?> = EMPTY_MANEUVER_BITMAP_FLOW,
    onClearRoute: () -> Unit = {},
    onOpenYandexRoute: () -> Unit = onOpenYandexMaps
) {
    val palette = LocalLacettiPalette.current
    val dashboardActive = LocalDashboardActive.current
    val densityLocal = LocalDensity.current

    // Synchronize TileRepository Day/Night palette synchronously before Frame-1 Canvas.onDraw;
    // guarded sentinel avoids touching TileRepository on matching recompositions (zero allocs).
    val lastSyncedNight = remember(tileRepository) { intArrayOf(-1) }
    SideEffect {
        val target = if (palette.isNight) 1 else 0
        if (lastSyncedNight[0] != target) {
            lastSyncedNight[0] = target
            tileRepository.setNightMode(palette.isNight)
        }
    }

    val tileRevisionFlow = remember(tileRepository, dashboardActive) {
        if (dashboardActive) tileRepository.revisionFlow else emptyFlow()
    }
    val initialTileRevision = remember(tileRepository) {
        tileRepository.revisionFlow.value
    }
    val tileRevisionState = tileRevisionFlow.collectAsStateWithLifecycle(
        initialValue = initialTileRevision
    )

    // Narrow distinct flows isolate NativeMapView from 1 Hz stationary GPS timestamp/accuracy/trip ticks
    // and pause collection behind opaque overlays (!dashboardActive) so 60 FPS spring coroutines stay idle.
    val coordFlow = remember(telemetryFlow, dashboardActive) {
        if (dashboardActive) telemetryFlow.map { MapCoord(it.lat, it.lon) }.distinctUntilChanged() else emptyFlow()
    }
    val initialCoord = remember(telemetryFlow) {
        val t = telemetryFlow.value
        MapCoord(t.lat, t.lon)
    }
    val coordState = coordFlow.collectAsStateWithLifecycle(initialValue = initialCoord)

    val autoZoomFlow = remember(telemetryFlow, dashboardActive) {
        if (dashboardActive) telemetryFlow.map { it.autoZoom }.distinctUntilChanged() else emptyFlow()
    }
    val initialAutoZoom = remember(telemetryFlow) { telemetryFlow.value.autoZoom }
    val continuousBearingFlow = remember(telemetryFlow, dashboardActive) {
        if (dashboardActive) telemetryFlow.map { it.continuousBearingDeg }.distinctUntilChanged() else emptyFlow()
    }
    val initialContinuousBearing = remember(telemetryFlow) {
        telemetryFlow.value.continuousBearingDeg
    }
    val autoZoom by autoZoomFlow.collectAsStateWithLifecycle(initialValue = initialAutoZoom)
    val lifecycleOwner = LocalLifecycleOwner.current
    val bearingAnim = remember {
        val initBearing = initialContinuousBearing.toFloat()
        Animatable(
            initialValue = if (initBearing.isFinite()) initBearing else 0f,
            visibilityThreshold = 0.25f
        )
    }
    LaunchedEffect(continuousBearingFlow, dashboardActive, lifecycleOwner) {
        if (!dashboardActive) return@LaunchedEffect
        val springSpec = spring<Float>(stiffness = Spring.StiffnessLow, visibilityThreshold = 0.25f)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            continuousBearingFlow.collectLatest { rawTarget ->
                val rawTargetF = rawTarget.toFloat()
                if (!rawTarget.isFinite() || !rawTargetF.isFinite()) return@collectLatest
                val current = bearingAnim.value
                if (!current.isFinite()) {
                    bearingAnim.snapTo(rawTargetF)
                    return@collectLatest
                }
                val diff = rawTargetF - current
                val shortestDelta = ((diff % 360f) + 540f) % 360f - 180f
                val target = current + shortestDelta
                if (abs(shortestDelta) >= 0.25f) {
                    bearingAnim.animateTo(targetValue = target, animationSpec = springSpec)
                } else if (bearingAnim.isRunning) {
                    bearingAnim.snapTo(target)
                }
            }
        }
    }

    val routeDrawTick = remember { mutableIntStateOf(0) }
    LaunchedEffect(routeFlow, dashboardActive, lifecycleOwner) {
        if (!dashboardActive) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            routeFlow.collect {
                routeDrawTick.intValue += 1
            }
        }
    }

    val latestOnManualZoom by rememberUpdatedState(onManualZoom)

    var is3D by remember { mutableStateOf(true) }
    var isUserPanning by remember { mutableStateOf(false) }
    var isPinchZoomActive by remember { mutableStateOf(false) }
    val panCenterLatState = remember { mutableDoubleStateOf(initialCoord.lat) }
    val panCenterLonState = remember { mutableDoubleStateOf(initialCoord.lon) }
    val lastInteractionMsRef = remember { AtomicLong(0L) }
    val lastReportedZoomRef = remember { AtomicInteger(autoZoom) }
    var manualZoomFloat by remember { mutableFloatStateOf(autoZoom.toFloat()) }
    var pendingZoomTarget by remember { mutableIntStateOf(-1) }
    var viewportTier by remember(compactMode) {
        mutableStateOf(
            MapViewportTier(
                veryCompactHeight = compactMode,
                compactControls = compactMode,
                pillSizeDp = if (compactMode) 42 else 46,
                showSpeedBadge = !compactMode
            )
        )
    }

    // Sync float zoom with live telemetry auto-zoom whenever autoZoom changes OR gesture ends
    LaunchedEffect(telemetryFlow, autoZoom, isUserPanning, isPinchZoomActive, pendingZoomTarget) {
        if (!isUserPanning && !isPinchZoomActive) {
            val liveAutoZoom = telemetryFlow.value.autoZoom
            manualZoomFloat = liveAutoZoom.toFloat()
            lastReportedZoomRef.set(liveAutoZoom)
            if (pendingZoomTarget >= 0 && (pendingZoomTarget == autoZoom || liveAutoZoom == autoZoom)) {
                pendingZoomTarget = -1
            }
        }
    }

    // Single idle-check loop while panning or pinch-zooming
    LaunchedEffect(isUserPanning, isPinchZoomActive) {
        while (isUserPanning || isPinchZoomActive) {
            val elapsed = SystemClock.elapsedRealtime() - lastInteractionMsRef.get()
            val timeoutMs = if (isUserPanning) 10_000L else 1_500L
            val remaining = timeoutMs - elapsed
            if (remaining <= 0L) {
                isUserPanning = false
                isPinchZoomActive = false
                break
            }
            delay(remaining.coerceIn(200L, timeoutMs))
        }
    }

    val effectiveAutoZoom = if (pendingZoomTarget in 6..18) pendingZoomTarget else autoZoom
    val liveTargetZoom = (if (isUserPanning || isPinchZoomActive) manualZoomFloat else effectiveAutoZoom.toFloat())
        .coerceIn(6f, 18f)
    val frozenTargetZoomRef = remember { floatArrayOf(liveTargetZoom) }
    if (dashboardActive) {
        frozenTargetZoomRef[0] = liveTargetZoom
    }
    val targetZoom = frozenTargetZoomRef[0]

    val animatedZoomState = animateFloatAsState(
        targetValue = targetZoom,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "mapZoom"
    )
    val animatedTiltState = animateFloatAsState(
        targetValue = if (is3D) 44f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 0.25f),
        visibilityThreshold = 0.25f,
        label = "mapTilt"
    )
    val animatedAnchorYState = animateFloatAsState(
        targetValue = if (is3D) 0.65f else 0.52f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "mapAnchorY"
    )

    // Pre-allocated native graphics objects & primitive scratch buffers (zero per-frame GC churn!)
    val camera = remember { Camera() }
    val matrix = remember { Matrix() }
    val invMatrix = remember { Matrix() }
    val screenCorners = remember { FloatArray(8) }
    val emptyQuad = remember { FloatArray(0) }
    val carTileXy = remember { DoubleArray(2) }
    val panTileXy = remember { DoubleArray(2) }
    val visibleBounds = remember { IntArray(4) }
    val dstRect = remember { RectF() }
    val ancestorSrcRect = remember { Rect() }
    val tilePaint = remember {
        Paint(Paint.FILTER_BITMAP_FLAG)
    }
    val gridPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
    }
    val chevronPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val chevronStrokePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            color = 0xFFFFFFFF.toInt()
        }
    }
    val beamPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val horizonPaint = remember { Paint(Paint.DITHER_FLAG) }
    val chevronPath = remember {
        Path().apply {
            moveTo(0f, -21f)
            lineTo(15f, 14f)
            lineTo(0f, 7f)
            lineTo(-15f, 14f)
            close()
        }
    }
    val beamPath = remember {
        Path().apply {
            moveTo(0f, -6f)
            lineTo(-42f, -110f)
            lineTo(42f, -110f)
            close()
        }
    }
    val clipPath = remember { Path() }
    val clipRectF = remember { RectF() }
    val clipCache = remember { FloatArray(2) } // [lastW, lastH]
    val horizonCache = remember { IntArray(3) } // [lastHazePx, lastColorArgb, lastWidth]
    val routeRenderer = remember(densityLocal.density) { MapRouteOverlayRenderer(densityLocal.density) }

    val mapBgColor = if (palette.isNight) Color(0xFF0A101C) else Color(0xFFDCE5EF)
    val horizonColor = if (palette.isNight) Color(0xFF070C15) else Color(0xFFCDE0F4)
    val gridColorArgb = if (palette.isNight) 0x223B5374 else 0x22627D98
    val beamColorArgb = remember(palette.accent, palette.isNight) {
        palette.accent.copy(alpha = if (palette.isNight) 0.24f else 0.16f).toArgb()
    }
    val haloColorArgb = remember(palette.accent) {
        palette.accent.copy(alpha = 0.28f).toArgb()
    }
    val chevronColorArgb = remember(palette.accent) {
        palette.accent.toArgb()
    }
    val horizonTopArgb = remember(horizonColor) { horizonColor.copy(alpha = 0.88f).toArgb() }
    val horizonMidArgb = remember(horizonColor) { horizonColor.copy(alpha = 0.26f).toArgb() }
    val horizonColors = remember(horizonTopArgb, horizonMidArgb) {
        intArrayOf(horizonTopArgb, horizonMidArgb, 0x00000000)
    }
    val horizonStops = remember { floatArrayOf(0f, 0.55f, 1f) }
    val cornerRadiusPx = with(densityLocal) { 22.dp.toPx() }
    val hazeHeightPx = with(densityLocal) {
        (if (viewportTier.veryCompactHeight || compactMode) 36.dp else 60.dp).toPx()
    }

    Box(
        modifier = modifier
            .clipToBounds()
            .background(mapBgColor, SHAPE_MAP_22)
            .onSizeChanged { sz ->
                val wDp = sz.width / densityLocal.density
                val hDp = sz.height / densityLocal.density
                val veryCompactH = hDp < 265f
                val compactCtrl = hDp < 315f
                val nextPill = when {
                    hDp < 180f -> 36
                    veryCompactH || compactMode || hDp < 285f -> 42
                    else -> 46
                }
                val showBadge = !compactMode && hDp >= 185f && wDp >= 340f
                val nextTier = MapViewportTier(veryCompactH, compactCtrl, nextPill, showBadge)
                if (nextTier != viewportTier) {
                    viewportTier = nextTier
                }
            }
    ) {
        // Hardware-accelerated native 2.5D/3D Tile Canvas with zero-FBO rounded clipPath
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer()
                .pointerInput(telemetryFlow) {
                    detectTransformGestures { _, pan, zoomChange, _ ->
                        val panDistSq = pan.x * pan.x + pan.y * pan.y
                        val didPan = panDistSq > 4f // > 2px drag
                        val didZoom = zoomChange != 1f && zoomChange > 0.2f && abs(zoomChange - 1f) > 0.008f
                        if (!didPan && !didZoom) return@detectTransformGestures

                        val nowMono = SystemClock.elapsedRealtime()
                        lastInteractionMsRef.set(nowMono)
                        val currentTelemetry = telemetryFlow.value

                        // Pure pinch zooms centered on the car without triggering 10s pan follow-lock
                        if (didPan) {
                            if (!isUserPanning) {
                                panCenterLatState.doubleValue = currentTelemetry.lat
                                panCenterLonState.doubleValue = currentTelemetry.lon
                                isUserPanning = true
                            }
                        }

                        if (didZoom) {
                            isPinchZoomActive = true
                            pendingZoomTarget = -1
                            val deltaZ = (ln(zoomChange.toDouble()) / ln(2.0)).toFloat()
                            val nextZ = (manualZoomFloat + deltaZ).coerceIn(6f, 18f)
                            manualZoomFloat = nextZ
                            val rounded = nextZ.roundToInt()
                            val prev = lastReportedZoomRef.getAndSet(rounded)
                            if (rounded != prev || !currentTelemetry.manualZoomLocked) {
                                latestOnManualZoom(rounded)
                            }
                        }

                        if (didPan) {
                            // Rotate screen drag into geographic lat/lon so panning matches Course-Up heading
                            val rad = Math.toRadians(bearingAnim.value.toDouble())
                            val cosA = cos(rad)
                            val sinA = sin(rad)
                            val baseTilePx = 256.0 * density.coerceIn(1f, 1.5f).toDouble()
                            val worldPx = baseTilePx * 2.0.pow(animatedZoomState.value.toDouble())
                            val dxScreen = pan.x.toDouble()
                            val dyScreen = pan.y.toDouble()
                            val worldDx = dxScreen * cosA - dyScreen * sinA
                            val worldDy = dxScreen * sinA + dyScreen * cosA

                            val degLonPerPx = 360.0 / worldPx
                            val cosLat = cos(Math.toRadians(panCenterLatState.doubleValue)).coerceAtLeast(0.15)
                            val degLatPerPx = degLonPerPx * cosLat

                            panCenterLonState.doubleValue =
                                TileCoordMath.wrapLon(panCenterLonState.doubleValue - worldDx * degLonPerPx)
                            panCenterLatState.doubleValue =
                                TileCoordMath.clampLat(panCenterLatState.doubleValue + worldDy * degLatPerPx)
                        }
                    }
                }
        ) {
            // Skip Canvas tile draws & schedules while fully occluded by NightHighway / Drawer / Customizer
            if (!dashboardActive) return@Canvas
            // Read animated, coordinate, route & revision states strictly inside draw phase (0 recompositions!)
            @Suppress("UNUSED_VARIABLE")
            val rev = tileRevisionState.value
            @Suppress("UNUSED_VARIABLE")
            val routeRev = routeDrawTick.intValue
            @Suppress("UNUSED_VARIABLE")
            val coordRev = coordState.value
            val activeRoute = routeFlow.value
            val liveTelemetry = telemetryFlow.value
            val animatedZoom = animatedZoomState.value
            val animatedBearing = bearingAnim.value
            val animatedTilt = animatedTiltState.value
            val animatedAnchorYFraction = animatedAnchorYState.value

            val w = size.width
            val h = size.height
            if (w <= 1f || h <= 1f) return@Canvas

            val native = drawContext.canvas.nativeCanvas
            if (clipCache[0] != w || clipCache[1] != h) {
                clipCache[0] = w
                clipCache[1] = h
                clipRectF.set(0f, 0f, w, h)
                clipPath.reset()
                clipPath.addRoundRect(clipRectF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
            }

            native.save()
            native.clipPath(clipPath)

            val anchorX = w * 0.50f
            val anchorY = h * animatedAnchorYFraction

            val intZoom = floor(animatedZoom.toDouble()).toInt().coerceIn(6, 18)
            val zoomScale = 2.0.pow((animatedZoom - intZoom).toDouble()).toFloat()
            val tilePx = 256f * density.coerceIn(1f, 1.5f) * zoomScale

            TileCoordMath.latLonToTileInto(liveTelemetry.lat, liveTelemetry.lon, intZoom.toDouble(), carTileXy)
            val carTileX = carTileXy[0]
            val carTileY = carTileXy[1]
            val centerTileX: Double
            val centerTileY: Double
            if (isUserPanning) {
                TileCoordMath.latLonToTileInto(
                    panCenterLatState.doubleValue,
                    panCenterLonState.doubleValue,
                    intZoom.toDouble(),
                    panTileXy
                )
                centerTileX = panTileXy[0]
                centerTileY = panTileXy[1]
            } else {
                centerTileX = carTileX
                centerTileY = carTileY
            }

            native.save()

            // Build smooth 2.5D/3D automotive perspective matrix around car anchor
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

            // Inverse-matrix frustum culling: map the 4 screen corners into map-plane pixel space
            screenCorners[0] = 0f
            screenCorners[1] = 0f
            screenCorners[2] = w
            screenCorners[3] = 0f
            screenCorners[4] = w
            screenCorners[5] = h
            screenCorners[6] = 0f
            screenCorners[7] = h
            val inverted = matrix.invert(invMatrix)
            if (inverted) {
                invMatrix.mapPoints(screenCorners)
            }

            MapFrustumCuller.computeVisibleBoundsInto(
                invQuadPx = if (inverted) screenCorners else emptyQuad,
                anchorX = anchorX,
                anchorY = anchorY,
                centerTileX = centerTileX,
                centerTileY = centerTileY,
                tilePx = tilePx,
                zoom = intZoom,
                outBounds = visibleBounds
            )
            val minTx = visibleBounds[0]
            val maxTx = visibleBounds[1]
            val minTy = visibleBounds[2]
            val maxTy = visibleBounds[3]

            gridPaint.color = gridColorArgb

            for (ty in minTy..maxTy) {
                val top = anchorY + ((ty - centerTileY) * tilePx).toFloat()

                for (txRaw in minTx..maxTx) {
                    val left = anchorX + ((txRaw - centerTileX) * tilePx).toFloat()
                    if (inverted && !MapFrustumCuller.tileIntersectsQuad(
                            left = left,
                            top = top,
                            right = left + tilePx,
                            bottom = top + tilePx,
                            quad = screenCorners
                        )
                    ) {
                        continue
                    }

                    val txWrapped = TileCoordMath.wrapTileX(intZoom, txRaw)
                    // 0.8px overlap prevents any sub-pixel perspective seams
                    dstRect.set(
                        left - 0.8f,
                        top - 0.8f,
                        left + tilePx + 0.8f,
                        top + tilePx + 0.8f
                    )

                    val bmp = tileRepository.getTileOrSchedule(intZoom, txWrapped, ty)
                    if (bmp != null && !bmp.isRecycled) {
                        native.drawBitmap(bmp, null, dstRect, tilePaint)
                    } else {
                        val ancestorBmp = tileRepository.findAncestorTile(
                            z = intZoom,
                            x = txWrapped,
                            y = ty,
                            outSrcRect = ancestorSrcRect,
                            maxSteps = TileAncestorMath.MAX_ANCESTOR_STEPS
                        )
                        if (ancestorBmp != null && !ancestorBmp.isRecycled) {
                            native.drawBitmap(ancestorBmp, ancestorSrcRect, dstRect, tilePaint)
                        } else {
                            native.drawRect(dstRect, gridPaint)
                        }
                    }
                }
            }

            // Compute car pixel in map space, draw route polyline underneath car chevron, then draw car
            val carDxTiles = MapRouteOverlayRenderer.wrapTileDeltaX(carTileX - centerTileX, intZoom)
            val carScreenX = anchorX + (carDxTiles * tilePx).toFloat()
            val carScreenY = anchorY + ((carTileY - centerTileY) * tilePx).toFloat()

            if (activeRoute is ActiveRouteState.Active) {
                routeRenderer.draw(
                    canvas = native,
                    route = activeRoute,
                    intZoom = intZoom,
                    centerTileX = centerTileX,
                    centerTileY = centerTileY,
                    anchorX = anchorX,
                    anchorY = anchorY,
                    tilePx = tilePx,
                    carScreenX = carScreenX,
                    carScreenY = carScreenY,
                    accentArgb = chevronColorArgb,
                    isNight = palette.isNight
                )
            }

            native.save()
            native.translate(carScreenX, carScreenY)
            native.rotate(animatedBearing)

            beamPaint.color = beamColorArgb
            native.drawPath(beamPath, beamPaint)

            beamPaint.color = haloColorArgb
            native.drawCircle(0f, 0f, 24f, beamPaint)

            chevronPaint.color = chevronColorArgb
            native.drawPath(chevronPath, chevronPaint)
            native.drawPath(chevronPath, chevronStrokePaint)

            native.restore()
            native.restore()

            // Atmospheric 3D horizon haze drawn directly inside the clipped Canvas (zero extra overlay layer)
            if (is3D) {
                val hazePxInt = hazeHeightPx.roundToInt().coerceAtLeast(1)
                val wInt = w.roundToInt()
                if (horizonCache[0] != hazePxInt || horizonCache[1] != horizonTopArgb || horizonCache[2] != wInt) {
                    horizonCache[0] = hazePxInt
                    horizonCache[1] = horizonTopArgb
                    horizonCache[2] = wInt
                    horizonPaint.shader = LinearGradient(
                        0f, 0f, 0f, hazeHeightPx,
                        horizonColors, horizonStops, Shader.TileMode.CLAMP
                    )
                }
                native.drawRect(0f, 0f, w, hazeHeightPx, horizonPaint)
            }

            native.restore()
        }

        // Draw 1dp rounded border OVER Canvas so map tiles never overpaint the card frame
        Spacer(
            modifier = Modifier
                .matchParentSize()
                .border(1.dp, palette.cardBorder, SHAPE_MAP_22)
        )

        // Top Overlay leaf: isolated narrow collection of navFlow, maneuver bitmap, routeFlow, status, and tileStatus
        MapTopOverlayLeaf(
            telemetryFlow = telemetryFlow,
            navFlow = navFlow,
            navManeuverBitmapFlow = navManeuverBitmapFlow,
            routeFlow = routeFlow,
            tileStatusFlow = tileRepository.status,
            onOpenYandexRoute = onOpenYandexRoute,
            onClearRoute = onClearRoute,
            compactMode = compactMode || viewportTier.veryCompactHeight,
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(8.dp)
        )

        // Bottom-left compact speed badge leaf collecting integer km/h only
        if (viewportTier.showSpeedBadge) {
            MapSpeedBadgeLeaf(
                telemetryFlow = telemetryFlow,
                displayZoom = targetZoom.roundToInt(),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(10.dp)
            )
        }

        // Adaptive thumb-friendly map controls (single deduplicated helper for Row vs Column)
        val onZoomDelta: (Int) -> Unit = remember {
            { delta ->
                if (isUserPanning) lastInteractionMsRef.set(SystemClock.elapsedRealtime())
                val baseZoom = if (isUserPanning || isPinchZoomActive) {
                    manualZoomFloat.roundToInt()
                } else {
                    lastReportedZoomRef.get()
                }
                isPinchZoomActive = false
                val next = (baseZoom + delta).coerceIn(6, 18)
                manualZoomFloat = next.toFloat()
                lastReportedZoomRef.set(next)
                pendingZoomTarget = if (!isUserPanning) next else -1
                latestOnManualZoom(next)
            }
        }
        val onRecenter: () -> Unit = remember { { isUserPanning = false } }
        val onToggle3D: () -> Unit = remember { { is3D = !is3D } }
        val onZoomIn: () -> Unit = remember(onZoomDelta) { { onZoomDelta(+1) } }
        val onZoomOut: () -> Unit = remember(onZoomDelta) { { onZoomDelta(-1) } }
        MapControlCluster(
            horizontal = viewportTier.veryCompactHeight || (isUserPanning && viewportTier.compactControls),
            isUserPanning = isUserPanning,
            is3D = is3D,
            pillSize = viewportTier.pillSizeDp.dp,
            onRecenter = onRecenter,
            onToggle3D = onToggle3D,
            onZoomIn = onZoomIn,
            onZoomOut = onZoomOut,
            modifier = Modifier.align(Alignment.BottomEnd)
        )
    }
}
