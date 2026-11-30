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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.AngleUnwrapper
import tools.hulauncher.domain.MapFrustumCuller
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.readInitialSlice
import tools.hulauncher.ui.components.readInitialState
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private val SHAPE_MAP_22 = RoundedCornerShape(22.dp)
private val EMPTY_ROUTE_FLOW: StateFlow<ActiveRouteState> = MutableStateFlow(ActiveRouteState.Idle)
private val EMPTY_MANEUVER_BITMAP_FLOW: StateFlow<Bitmap?> = MutableStateFlow(null)

@Immutable
private data class MapCoord(val lat: Double, val lon: Double)

/**
 * Pure Native Kotlin 2.5D/3D Tile Map Engine (Zero WebView / Zero Leaflet).
 *
 * Performance architecture for PowerVR GE8320 + Cortex-A53:
 * - Zero `Modifier.clip(RoundedCornerShape)` offscreen FBO passes: uses hardware scissor
 *   `clipToBounds()` + pre-built `Canvas.clipPath` rounded rect.
 * - Zero per-tile `ColorMatrixColorFilter` fragment shaders: night tiles are pre-tinted on IO via
 *   `TileRepository` separable 512 B RGB_565 LUT.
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
    onOpenYandexRoute: () -> Unit = onOpenYandexMaps,
    onOpenSavedPlaces: () -> Unit = {}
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
        readInitialState(tileRepository.revisionFlow)
    }
    val tileRevisionState = tileRevisionFlow.collectAsStateWithLifecycle(
        initialValue = initialTileRevision
    )

    // Single consolidated lifecycle-aware collector isolates NativeMapView from 1 Hz stationary GPS
    // timestamp/accuracy/trip ticks and pauses behind opaque overlays (!dashboardActive).
    val initialCoord = remember(telemetryFlow) { readInitialSlice(telemetryFlow) { MapCoord(it.lat, it.lon) } }
    val initialAutoZoom = remember(telemetryFlow) { readInitialSlice(telemetryFlow) { it.autoZoom } }
    val initialManualZoomLocked = remember(telemetryFlow) { readInitialSlice(telemetryFlow) { it.manualZoomLocked } }
    val initialContinuousBearing = remember(telemetryFlow) {
        readInitialSlice(telemetryFlow) { it.continuousBearingDeg }
    }
    val coordLatState = remember(telemetryFlow) { mutableDoubleStateOf(initialCoord.lat) }
    val coordLonState = remember(telemetryFlow) { mutableDoubleStateOf(initialCoord.lon) }
    val autoZoomState = remember(telemetryFlow) { mutableIntStateOf(initialAutoZoom) }
    val manualZoomLockedRef = remember(telemetryFlow) { AtomicBoolean(initialManualZoomLocked) }
    val autoZoom = autoZoomState.intValue
    val lifecycleOwner = LocalLifecycleOwner.current
    val bearingAnim = remember {
        val initBearing = initialContinuousBearing.toFloat()
        Animatable(
            initialValue = if (initBearing.isFinite()) initBearing else 0f,
            visibilityThreshold = 0.25f
        )
    }
    LaunchedEffect(telemetryFlow, dashboardActive, lifecycleOwner) {
        if (!dashboardActive) return@LaunchedEffect
        val springSpec = spring<Float>(stiffness = Spring.StiffnessLow, visibilityThreshold = 0.25f)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var bearingJob: Job? = null
            var lastBearing = Double.NaN
            telemetryFlow.collect { t ->
                if (t.lat != coordLatState.doubleValue) coordLatState.doubleValue = t.lat
                if (t.lon != coordLonState.doubleValue) coordLonState.doubleValue = t.lon
                if (t.autoZoom != autoZoomState.intValue) autoZoomState.intValue = t.autoZoom
                manualZoomLockedRef.set(t.manualZoomLocked)
                val rawTarget = t.continuousBearingDeg
                if (rawTarget != lastBearing) {
                    lastBearing = rawTarget
                    val rawTargetF = rawTarget.toFloat()
                    if (rawTarget.isFinite() && rawTargetF.isFinite()) {
                        bearingJob?.cancel()
                        bearingJob = launch {
                            val current = bearingAnim.value
                            if (!current.isFinite()) {
                                bearingAnim.snapTo(rawTargetF)
                                return@launch
                            }
                            val shortestDelta = AngleUnwrapper.shortestSignedDelta(current.toDouble(), rawTarget).toFloat()
                            if (!shortestDelta.isFinite()) return@launch
                            val target = current + shortestDelta
                            if (!target.isFinite()) return@launch
                            if (abs(shortestDelta) >= 0.25f) {
                                bearingAnim.animateTo(targetValue = target, animationSpec = springSpec)
                            } else if (bearingAnim.isRunning) {
                                bearingAnim.snapTo(target)
                            }
                        }
                    }
                }
            }
        }
    }

    val gatedRouteFlow = remember(routeFlow, dashboardActive) {
        if (dashboardActive) routeFlow else emptyFlow()
    }
    val initialRoute = remember(routeFlow) { readInitialState(routeFlow) }
    val routeState = gatedRouteFlow.collectAsStateWithLifecycle(initialValue = initialRoute)

    val latestOnManualZoom by rememberUpdatedState(onManualZoom)
    val latestAutoZoom by rememberUpdatedState(autoZoom)

    var is3D by remember { mutableStateOf(true) }
    var isUserPanning by remember { mutableStateOf(false) }
    var isPinchZoomActive by remember { mutableStateOf(false) }
    val panCenterLatState = remember { mutableDoubleStateOf(initialCoord.lat) }
    val panCenterLonState = remember { mutableDoubleStateOf(initialCoord.lon) }
    val lastInteractionMsRef = remember { AtomicLong(0L) }
    val lastReportedZoomRef = remember { AtomicInteger(initialAutoZoom.coerceIn(6, 18)) }
    val zoomAnim = remember { Animatable(initialAutoZoom.toFloat().coerceIn(6f, 18f)) }
    val pinchZoomState = remember { mutableFloatStateOf(initialAutoZoom.toFloat().coerceIn(6f, 18f)) }
    val displayZoomState = remember { mutableIntStateOf(initialAutoZoom.coerceIn(6, 18)) }
    val lastWasPinchingRef = remember { booleanArrayOf(false) }
    var pendingZoomTarget by remember { mutableIntStateOf(-1) }
    val pendingZoomDeadlineMs = remember { AtomicLong(0L) }
    var viewportTier by remember(compactMode) {
        mutableStateOf(
            MapViewportTier(
                veryCompactHeight = compactMode,
                compactControls = compactMode,
                horizontalControls = compactMode,
                pillSizeDp = if (compactMode) 42 else 48,
                showSpeedBadge = !compactMode
            )
        )
    }

    // Sync zoom state with live telemetry auto-zoom whenever autoZoom changes OR gesture ends
    LaunchedEffect(autoZoom, isUserPanning, isPinchZoomActive, dashboardActive) {
        if (!dashboardActive || isUserPanning || isPinchZoomActive) return@LaunchedEffect
        val expired = pendingZoomTarget >= 0 && SystemClock.elapsedRealtime() >= pendingZoomDeadlineMs.get()
        val resolved = resolvePendingZoomTarget(pendingZoomTarget, autoZoom, expired)
        pendingZoomTarget = resolved
        if (resolved < 0) {
            pendingZoomDeadlineMs.set(0L)
            val clamped = autoZoom.coerceIn(6, 18)
            if (!lastWasPinchingRef[0]) pinchZoomState.floatValue = clamped.toFloat()
            lastReportedZoomRef.set(clamped)
            displayZoomState.intValue = clamped
        }
    }

    // Bounded 2.5s safety expiry if upstream clamps/rejects an optimistic +/- button zoom tap
    LaunchedEffect(pendingZoomTarget, autoZoom) {
        if (pendingZoomTarget < 0) return@LaunchedEffect
        if (pendingZoomTarget == autoZoom) {
            pendingZoomTarget = -1
            pendingZoomDeadlineMs.set(0L)
            return@LaunchedEffect
        }
        val remaining = pendingZoomDeadlineMs.get() - SystemClock.elapsedRealtime()
        if (remaining > 0L) delay(remaining)
        if (pendingZoomTarget >= 0 && !isUserPanning && !isPinchZoomActive) {
            pendingZoomTarget = resolvePendingZoomTarget(pendingZoomTarget, autoZoom, isExpired = true)
            if (pendingZoomTarget < 0) {
                pendingZoomDeadlineMs.set(0L)
                val clamped = autoZoom.coerceIn(6, 18)
                if (!lastWasPinchingRef[0]) pinchZoomState.floatValue = clamped.toFloat()
                lastReportedZoomRef.set(clamped)
                displayZoomState.intValue = clamped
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
    val targetZoom = (if (isUserPanning) displayZoomState.intValue else effectiveAutoZoom).toFloat().coerceIn(6f, 18f)
    LaunchedEffect(targetZoom, isPinchZoomActive, dashboardActive) {
        if (!dashboardActive) return@LaunchedEffect
        if (isPinchZoomActive) return@LaunchedEffect
        if (lastWasPinchingRef[0]) {
            val pinchVal = pinchZoomState.floatValue
            if (pinchVal.isFinite()) zoomAnim.snapTo(pinchVal.coerceIn(6f, 18f))
            lastWasPinchingRef[0] = false
        }
        if (abs(zoomAnim.value - targetZoom) >= 0.005f) {
            zoomAnim.animateTo(
                targetValue = targetZoom,
                animationSpec = spring(stiffness = Spring.StiffnessLow)
            )
        }
    }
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
    val invMatrixVals = remember { FloatArray(9) }
    val screenCorners = remember { FloatArray(8) }
    val emptyQuad = remember { FloatArray(0) }
    val carTileXy = remember { DoubleArray(2) }
    val panTileXy = remember { DoubleArray(2) }
    val visibleBounds = remember { IntArray(4) }
    val dstRect = remember { RectF() }
    val ancestorSrcRect = remember { Rect() }
    val tilePaint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val gridPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f } }
    val chevronPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val chevronStrokePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3.5f; color = 0xFFFFFFFF.toInt() }
    }
    val beamPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val horizonPaint = remember { Paint(Paint.DITHER_FLAG) }
    val chevronPath = remember {
        Path().apply { moveTo(0f, -21f); lineTo(15f, 14f); lineTo(0f, 7f); lineTo(-15f, 14f); close() }
    }
    val beamPath = remember {
        Path().apply { moveTo(0f, -6f); lineTo(-42f, -110f); lineTo(42f, -110f); close() }
    }
    val clipPath = remember { Path() }
    val clipRectF = remember { RectF() }
    val clipCache = remember { FloatArray(2) } // [lastW, lastH]
    val horizonCache = remember { IntArray(2) } // [lastHazePx, lastColorArgb]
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
                if (sz.width <= 0 || sz.height <= 0) return@onSizeChanged
                val wDp = sz.width / densityLocal.density
                val hDp = sz.height / densityLocal.density
                val nextTier = resolveMapViewportTier(wDp, hDp, compactMode)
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
                        val panFinite = pan.x.isFinite() && pan.y.isFinite()
                        val panDistSq = if (panFinite) pan.x * pan.x + pan.y * pan.y else 0f
                        val didZoom = zoomChange.isFinite() && zoomChange != 1f &&
                            zoomChange > 0.2f && abs(zoomChange - 1f) > 0.008f
                        val didPan = panFinite && shouldEnterPanOnTransform(
                            panDistSq = panDistSq,
                            didZoom = didZoom,
                            isUserPanning = isUserPanning,
                            isPinchZoomActive = isPinchZoomActive
                        )
                        if (!didPan && !didZoom) return@detectTransformGestures

                        val nowMono = SystemClock.elapsedRealtime()
                        lastInteractionMsRef.set(nowMono)

                        // Pure pinch zooms centered on the car without triggering 10s pan follow-lock
                        if (didPan && !isUserPanning) {
                            panCenterLatState.doubleValue = coordLatState.doubleValue
                            panCenterLonState.doubleValue = coordLonState.doubleValue
                            isUserPanning = true
                        }

                        if (didZoom) {
                            if (!isPinchZoomActive) {
                                val seed = zoomAnim.value
                                pinchZoomState.floatValue = if (seed.isFinite()) seed.coerceIn(6f, 18f) else 16f
                                lastWasPinchingRef[0] = true
                                isPinchZoomActive = true
                            }
                            pendingZoomTarget = -1
                            val deltaZ = (ln(zoomChange.toDouble()) / ln(2.0)).toFloat()
                            if (deltaZ.isFinite()) {
                                val nextZ = (pinchZoomState.floatValue + deltaZ).coerceIn(6f, 18f)
                                pinchZoomState.floatValue = nextZ
                                val rounded = nextZ.roundToInt()
                                if (displayZoomState.intValue != rounded) displayZoomState.intValue = rounded
                                val prev = lastReportedZoomRef.getAndSet(rounded)
                                if (rounded != prev || !manualZoomLockedRef.get()) {
                                    latestOnManualZoom(rounded)
                                }
                            }
                        }

                        if (didPan) {
                            val activeZoom = if (isPinchZoomActive) pinchZoomState.floatValue else zoomAnim.value
                            val (nextLat, nextLon) = computePannedLatLon(
                                lat = panCenterLatState.doubleValue,
                                lon = panCenterLonState.doubleValue,
                                panX = pan.x,
                                panY = pan.y,
                                bearingDeg = bearingAnim.value.toDouble(),
                                tiltDeg = animatedTiltState.value.toDouble(),
                                zoom = activeZoom.toDouble(),
                                density = density
                            )
                            panCenterLatState.doubleValue = nextLat
                            panCenterLonState.doubleValue = nextLon
                        }
                    }
                }
        ) {
            // Skip Canvas tile draws & schedules while fully occluded by NightHighway / Drawer / Customizer
            if (!dashboardActive) return@Canvas
            // Read animated, coordinate, route & revision states strictly inside draw phase (0 recompositions!)
            @Suppress("UNUSED_VARIABLE")
            val rev = tileRevisionState.value
            val carLat = coordLatState.doubleValue
            val carLon = coordLonState.doubleValue
            val activeRoute = routeState.value
            if (activeRoute !is ActiveRouteState.Active) {
                routeRenderer.clearCache()
            }

            val w = size.width
            val h = size.height
            if (!w.isFinite() || !h.isFinite() || w <= 1f || h <= 1f) return@Canvas

            val rawZoom = if (isPinchZoomActive) pinchZoomState.floatValue else zoomAnim.value
            val animatedZoom = if (rawZoom.isFinite()) rawZoom.coerceIn(6f, 18f) else 16f
            val rawBearing = bearingAnim.value
            val animatedBearing = if (rawBearing.isFinite()) rawBearing else 0f
            val rawTilt = animatedTiltState.value
            val animatedTilt = if (rawTilt.isFinite()) rawTilt.coerceIn(0f, 60f) else 0f
            val rawAnchorY = animatedAnchorYState.value
            val animatedAnchorYFraction = if (rawAnchorY.isFinite()) rawAnchorY.coerceIn(0.2f, 0.85f) else 0.52f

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

            TileCoordMath.latLonToTileInto(carLat, carLon, intZoom.toDouble(), carTileXy)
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
            screenCorners[0] = 0f; screenCorners[1] = 0f
            screenCorners[2] = w; screenCorners[3] = 0f
            screenCorners[4] = w; screenCorners[5] = h
            screenCorners[6] = 0f; screenCorners[7] = h
            val invQuadValid = matrix.invert(invMatrix) && run {
                invMatrix.getValues(invMatrixVals)
                if (allScreenCornersPositiveW(invMatrixVals, w, h)) {
                    invMatrix.mapPoints(screenCorners)
                    true
                } else false
            }

            MapFrustumCuller.computeVisibleBoundsInto(
                invQuadPx = if (invQuadValid) screenCorners else emptyQuad,
                anchorX = anchorX, anchorY = anchorY,
                centerTileX = centerTileX, centerTileY = centerTileY,
                tilePx = tilePx, zoom = intZoom, outBounds = visibleBounds,
                maxHalfSpanTiles = if (tilePx < 300f) 6 else MapFrustumCuller.DEFAULT_MAX_HALF_SPAN
            )
            val minTx = visibleBounds[0]; val maxTx = visibleBounds[1]
            val minTy = visibleBounds[2]; val maxTy = visibleBounds[3]

            gridPaint.color = gridColorArgb

            for (ty in minTy..maxTy) {
                val top = anchorY + ((ty - centerTileY) * tilePx).toFloat()

                for (txRaw in minTx..maxTx) {
                    val left = anchorX + ((txRaw - centerTileX) * tilePx).toFloat()
                    if (invQuadValid && !MapFrustumCuller.tileIntersectsQuad(left, top, left + tilePx, top + tilePx, screenCorners)) {
                        continue
                    }

                    val txWrapped = TileCoordMath.wrapTileX(intZoom, txRaw)
                    // 0.8px overlap prevents any sub-pixel perspective seams
                    dstRect.set(left - 0.8f, top - 0.8f, left + tilePx + 0.8f, top + tilePx + 0.8f)

                    val bmp = tileRepository.getTileOrSchedule(intZoom, txWrapped, ty)
                    if (bmp != null && !bmp.isRecycled) {
                        native.drawBitmap(bmp, null, dstRect, tilePaint)
                    } else {
                        val ancestorBmp = tileRepository.findAncestorTile(
                            intZoom, txWrapped, ty, ancestorSrcRect, TileAncestorMath.MAX_ANCESTOR_STEPS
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
                    isNight = palette.isNight,
                    invQuad = if (invQuadValid) screenCorners else emptyQuad,
                    viewportHalfBoundPx = maxOf(w, h) * 1.5f
                )
            }

            if (carScreenX.isFinite() && carScreenY.isFinite() &&
                (!invQuadValid || MapFrustumCuller.tileIntersectsQuad(
                    left = carScreenX - 120f,
                    top = carScreenY - 120f,
                    right = carScreenX + 120f,
                    bottom = carScreenY + 120f,
                    quad = screenCorners
                ))
            ) {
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
            }
            native.restore()

            // Atmospheric 3D horizon haze drawn directly inside the clipped Canvas (zero extra overlay layer)
            if (animatedTilt > 0.5f) {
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
            onOpenSavedPlaces = onOpenSavedPlaces,
            compactMode = compactMode || viewportTier.veryCompactHeight,
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(8.dp)
        )

        // Bottom-left compact speed badge leaf collecting integer km/h only (reads zoom state inside leaf)
        if (viewportTier.showSpeedBadge) {
            MapSpeedBadgeLeaf(
                telemetryFlow = telemetryFlow,
                displayZoomState = displayZoomState,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(10.dp)
            )
        }

        // Adaptive thumb-friendly map controls (single deduplicated helper for Row vs Column)
        val onZoomDelta: (Int) -> Unit = remember {
            { delta ->
                val nowMono = SystemClock.elapsedRealtime()
                if (isUserPanning) lastInteractionMsRef.set(nowMono)
                val baseZoom = resolveZoomDeltaBase(
                    isPinchZoomActive = isPinchZoomActive,
                    isUserPanning = isUserPanning,
                    pinchZoomFloat = pinchZoomState.floatValue,
                    displayZoom = displayZoomState.intValue,
                    lastReportedZoom = lastReportedZoomRef.get()
                )
                val next = (baseZoom + delta).coerceIn(6, 18)
                if (!isPinchZoomActive && !lastWasPinchingRef[0]) {
                    pinchZoomState.floatValue = next.toFloat()
                }
                isPinchZoomActive = false
                lastReportedZoomRef.set(next)
                displayZoomState.intValue = next
                if (!isUserPanning && next != latestAutoZoom) {
                    pendingZoomDeadlineMs.set(nowMono + 2_500L)
                    pendingZoomTarget = next
                } else {
                    pendingZoomDeadlineMs.set(0L)
                    pendingZoomTarget = -1
                }
                latestOnManualZoom(next)
            }
        }
        val onRecenter: () -> Unit = remember {
            {
                isUserPanning = false
                isPinchZoomActive = false
            }
        }
        val onToggle3D: () -> Unit = remember { { is3D = !is3D } }
        val onZoomIn: () -> Unit = remember(onZoomDelta) { { onZoomDelta(+1) } }
        val onZoomOut: () -> Unit = remember(onZoomDelta) { { onZoomDelta(-1) } }
        MapControlCluster(
            horizontal = viewportTier.horizontalControls || (isUserPanning && viewportTier.compactControls),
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
