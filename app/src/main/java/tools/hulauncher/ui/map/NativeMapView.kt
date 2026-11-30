package tools.hulauncher.ui.map

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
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
import androidx.compose.runtime.MutableDoubleState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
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
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.readInitialSlice
import tools.hulauncher.ui.components.readInitialState
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

private val SHAPE_MAP_22 = RoundedCornerShape(22.dp)
private val EMPTY_ROUTE_FLOW: StateFlow<ActiveRouteState> = MutableStateFlow(ActiveRouteState.Idle)
private val EMPTY_MANEUVER_BITMAP_FLOW: StateFlow<Bitmap?> = MutableStateFlow(null)

@Immutable
private data class MapCoord(val lat: Double, val lon: Double)

/**
 * Pure Native Kotlin 2.5D/3D Tile Map Engine (Zero WebView / Zero Leaflet).
 * Zero `Modifier.clip(RoundedCornerShape)` offscreen FBO passes, zero per-frame Canvas heap
 * allocations, and narrow lifecycle-aware telemetry/route collectors.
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
    onOpenSavedPlaces: () -> Unit = {},
    onRouteToHomePlace: () -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val dashboardActive = LocalDashboardActive.current
    val densityLocal = LocalDensity.current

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
    val initialTileRevision = remember(tileRepository) { readInitialState(tileRepository.revisionFlow) }
    val tileRevisionState = tileRevisionFlow.collectAsStateWithLifecycle(initialValue = initialTileRevision)

    val initialCoord = remember(telemetryFlow) { readInitialSlice(telemetryFlow) { MapCoord(it.lat, it.lon) } }
    val initialAutoZoom = remember(telemetryFlow) { readInitialSlice(telemetryFlow) { it.autoZoom } }
    val initialManualLocked = remember(telemetryFlow) { readInitialSlice(telemetryFlow) { it.manualZoomLocked } }
    val initialBearing = remember(telemetryFlow) { readInitialSlice(telemetryFlow) { it.continuousBearingDeg } }
    val coordLatState = remember(telemetryFlow) { mutableDoubleStateOf(initialCoord.lat) }
    val coordLonState = remember(telemetryFlow) { mutableDoubleStateOf(initialCoord.lon) }
    val autoZoomState = remember(telemetryFlow) { mutableIntStateOf(initialAutoZoom) }
    val manualZoomLockedRef = remember(telemetryFlow) { AtomicBoolean(initialManualLocked) }
    val bearingAnim = remember {
        val initF = initialBearing.toFloat()
        Animatable(initialValue = if (initF.isFinite()) initF else 0f, visibilityThreshold = 0.25f)
    }

    MapTelemetryBearingEffect(
        telemetryFlow = telemetryFlow,
        dashboardActive = dashboardActive,
        coordLatState = coordLatState,
        coordLonState = coordLonState,
        autoZoomState = autoZoomState,
        manualZoomLockedRef = manualZoomLockedRef,
        bearingAnim = bearingAnim
    )

    val gatedRouteFlow = remember(routeFlow, dashboardActive) { if (dashboardActive) routeFlow else emptyFlow() }
    val initialRoute = remember(routeFlow) { readInitialState(routeFlow) }
    val routeState = gatedRouteFlow.collectAsStateWithLifecycle(initialValue = initialRoute)

    val latestOnManualZoom by rememberUpdatedState(onManualZoom)
    val autoZoom = autoZoomState.intValue
    val latestAutoZoom by rememberUpdatedState(autoZoom)
    val interaction = remember { MapInteractionState(initialCoord.lat, initialCoord.lon, initialAutoZoom) }
    var viewportTier by remember(compactMode) { mutableStateOf(initialMapViewportTier(compactMode)) }

    MapZoomEffects(interaction = interaction, autoZoom = autoZoom, dashboardActive = dashboardActive)

    val animatedTiltState = animateFloatAsState(
        targetValue = if (interaction.is3D) 44f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 0.25f),
        visibilityThreshold = 0.25f,
        label = "mapTilt"
    )
    val animatedAnchorYState = animateFloatAsState(
        targetValue = if (interaction.is3D) 0.65f else 0.52f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "mapAnchorY"
    )

    val scratch = remember { MapDrawScratch() }
    val routeRenderer = remember(densityLocal.density) { MapRouteOverlayRenderer(densityLocal.density) }
    val colors = rememberMapPaletteColors(palette.isNight, palette.accent)
    val cornerRadiusPx = with(densityLocal) { 22.dp.toPx() }
    val hazeHeightPx = with(densityLocal) {
        (if (viewportTier.veryCompactHeight || compactMode) 36.dp else 60.dp).toPx()
    }

    Box(
        modifier = modifier
            .clipToBounds()
            .background(colors.bg, SHAPE_MAP_22)
            .onSizeChanged { sz ->
                if (sz.width <= 0 || sz.height <= 0) return@onSizeChanged
                val nextTier = resolveMapViewportTier(sz.width / densityLocal.density, sz.height / densityLocal.density, compactMode)
                if (nextTier != viewportTier) viewportTier = nextTier
            }
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer()
                .pointerInput(telemetryFlow) {
                    detectTransformGestures { _, pan, zoomChange, _ ->
                        interaction.applyTransformGesture(
                            panX = pan.x,
                            panY = pan.y,
                            zoomChange = zoomChange,
                            carLat = coordLatState.doubleValue,
                            carLon = coordLonState.doubleValue,
                            bearingDeg = bearingAnim.value.toDouble(),
                            tiltDeg = animatedTiltState.value.toDouble(),
                            density = density,
                            manualZoomLockedRef = manualZoomLockedRef,
                            onManualZoom = latestOnManualZoom
                        )
                    }
                }
        ) {
            if (!dashboardActive) return@Canvas
            @Suppress("UNUSED_VARIABLE")
            val rev = tileRevisionState.value
            val activeRoute = routeState.value
            if (activeRoute !is ActiveRouteState.Active) routeRenderer.clearCache()

            scratch.drawMapFrame(
                native = drawContext.canvas.nativeCanvas,
                w = size.width,
                h = size.height,
                density = density,
                cornerRadiusPx = cornerRadiusPx,
                hazeHeightPx = hazeHeightPx,
                carLat = coordLatState.doubleValue,
                carLon = coordLonState.doubleValue,
                interaction = interaction,
                rawBearing = bearingAnim.value,
                rawTilt = animatedTiltState.value,
                rawAnchorY = animatedAnchorYState.value,
                tileRepository = tileRepository,
                routeRenderer = routeRenderer,
                activeRoute = activeRoute,
                isNight = palette.isNight,
                colors = colors
            )
        }

        Spacer(modifier = Modifier.matchParentSize().border(1.dp, palette.cardBorder, SHAPE_MAP_22))

        MapTopOverlayLeaf(
            telemetryFlow = telemetryFlow,
            navFlow = navFlow,
            navManeuverBitmapFlow = navManeuverBitmapFlow,
            routeFlow = routeFlow,
            tileStatusFlow = tileRepository.status,
            onOpenYandexRoute = onOpenYandexRoute,
            onClearRoute = onClearRoute,
            onOpenSavedPlaces = onOpenSavedPlaces,
            onRouteToHomePlace = onRouteToHomePlace,
            compactMode = compactMode || viewportTier.veryCompactHeight,
            modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().padding(8.dp)
        )

        if (viewportTier.showSpeedBadge) {
            MapSpeedBadgeLeaf(
                telemetryFlow = telemetryFlow,
                displayZoomState = interaction.displayZoomState,
                modifier = Modifier.align(Alignment.BottomStart).padding(10.dp)
            )
        }

        val onZoomIn: () -> Unit = remember {
            { interaction.onZoomButtonDelta(+1, latestAutoZoom, latestOnManualZoom) }
        }
        val onZoomOut: () -> Unit = remember {
            { interaction.onZoomButtonDelta(-1, latestAutoZoom, latestOnManualZoom) }
        }
        val onRecenter: () -> Unit = remember { { interaction.recenter() } }
        val onToggle3D: () -> Unit = remember { { interaction.is3D = !interaction.is3D } }

        MapControlCluster(
            horizontal = viewportTier.horizontalControls || (interaction.isUserPanning && viewportTier.compactControls),
            isUserPanning = interaction.isUserPanning,
            is3D = interaction.is3D,
            pillSize = viewportTier.pillSizeDp.dp,
            onRecenter = onRecenter,
            onToggle3D = onToggle3D,
            onZoomIn = onZoomIn,
            onZoomOut = onZoomOut,
            modifier = Modifier.align(Alignment.BottomEnd)
        )
    }
}

private fun initialMapViewportTier(compactMode: Boolean): MapViewportTier = MapViewportTier(
    veryCompactHeight = compactMode,
    compactControls = compactMode,
    horizontalControls = compactMode,
    pillSizeDp = if (compactMode) 44 else 48,
    showSpeedBadge = !compactMode
)

@Composable
private fun rememberMapPaletteColors(isNight: Boolean, accent: Color): MapPaletteColors =
    remember(isNight, accent) {
        val bg = if (isNight) Color(0xFF0A101C) else Color(0xFFDCE5EF)
        val horizonColor = if (isNight) Color(0xFF070C15) else Color(0xFFCDE0F4)
        val horizonTopArgb = horizonColor.copy(alpha = 0.88f).toArgb()
        val horizonMidArgb = horizonColor.copy(alpha = 0.26f).toArgb()
        MapPaletteColors(
            bg = bg,
            gridArgb = if (isNight) 0x223B5374 else 0x22627D98,
            beamArgb = accent.copy(alpha = if (isNight) 0.24f else 0.16f).toArgb(),
            haloArgb = accent.copy(alpha = 0.28f).toArgb(),
            chevronArgb = accent.toArgb(),
            horizonTopArgb = horizonTopArgb,
            horizonColors = intArrayOf(horizonTopArgb, horizonMidArgb, 0x00000000)
        )
    }

@Composable
private fun MapTelemetryBearingEffect(
    telemetryFlow: StateFlow<TelemetryState>,
    dashboardActive: Boolean,
    coordLatState: MutableDoubleState,
    coordLonState: MutableDoubleState,
    autoZoomState: MutableIntState,
    manualZoomLockedRef: AtomicBoolean,
    bearingAnim: Animatable<Float, AnimationVector1D>
) {
    val lifecycleOwner = LocalLifecycleOwner.current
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
                if (rawTarget == lastBearing) return@collect
                lastBearing = rawTarget
                val rawTargetF = rawTarget.toFloat()
                if (!rawTarget.isFinite() || !rawTargetF.isFinite()) return@collect
                bearingJob?.cancel()
                bearingJob = launch { animateBearingStep(bearingAnim, rawTarget, rawTargetF, springSpec) }
            }
        }
    }
}

private suspend fun animateBearingStep(
    bearingAnim: Animatable<Float, AnimationVector1D>,
    rawTarget: Double,
    rawTargetF: Float,
    springSpec: SpringSpec<Float>
) {
    val current = bearingAnim.value
    if (!current.isFinite()) {
        bearingAnim.snapTo(rawTargetF)
        return
    }
    val shortestDelta = AngleUnwrapper.shortestSignedDelta(current.toDouble(), rawTarget).toFloat()
    if (!shortestDelta.isFinite()) return
    val target = current + shortestDelta
    if (!target.isFinite()) return
    if (abs(shortestDelta) >= 0.25f) {
        bearingAnim.animateTo(targetValue = target, animationSpec = springSpec)
    } else if (bearingAnim.isRunning) {
        bearingAnim.snapTo(target)
    }
}

@Composable
private fun MapZoomEffects(
    interaction: MapInteractionState,
    autoZoom: Int,
    dashboardActive: Boolean
) {
    LaunchedEffect(autoZoom, interaction.isUserPanning, interaction.isPinchZoomActive, dashboardActive) {
        if (!dashboardActive || interaction.isUserPanning || interaction.isPinchZoomActive) return@LaunchedEffect
        interaction.syncPendingOrAutoZoom(autoZoom, forceExpire = false)
    }

    LaunchedEffect(interaction.pendingZoomTarget, autoZoom) {
        val pending = interaction.pendingZoomTarget
        if (pending < 0) return@LaunchedEffect
        if (pending == autoZoom) {
            interaction.clearPendingZoom()
            return@LaunchedEffect
        }
        val remaining = interaction.pendingZoomDeadlineMs.get() - SystemClock.elapsedRealtime()
        if (remaining > 0L) delay(remaining)
        if (interaction.pendingZoomTarget >= 0 && !interaction.isUserPanning && !interaction.isPinchZoomActive) {
            interaction.syncPendingOrAutoZoom(autoZoom, forceExpire = true)
        }
    }

    LaunchedEffect(interaction.isUserPanning, interaction.isPinchZoomActive) {
        while (interaction.isUserPanning || interaction.isPinchZoomActive) {
            val elapsed = SystemClock.elapsedRealtime() - interaction.lastInteractionMsRef.get()
            val timeoutMs = if (interaction.isUserPanning) 10_000L else 1_500L
            val remaining = timeoutMs - elapsed
            if (remaining <= 0L) {
                interaction.recenter()
                break
            }
            delay(remaining.coerceIn(200L, timeoutMs))
        }
    }

    val effectiveAutoZoom = if (interaction.pendingZoomTarget in 6..18) interaction.pendingZoomTarget else autoZoom
    val targetZoom = (if (interaction.isUserPanning) interaction.displayZoomState.intValue else effectiveAutoZoom)
        .toFloat().coerceIn(6f, 18f)
    LaunchedEffect(targetZoom, interaction.isPinchZoomActive, dashboardActive) {
        if (!dashboardActive || interaction.isPinchZoomActive) return@LaunchedEffect
        if (interaction.lastWasPinchingRef[0]) {
            val pinchVal = interaction.pinchZoomState.floatValue
            if (pinchVal.isFinite()) interaction.zoomAnim.snapTo(pinchVal.coerceIn(6f, 18f))
            interaction.lastWasPinchingRef[0] = false
        }
        if (abs(interaction.zoomAnim.value - targetZoom) >= 0.005f) {
            interaction.zoomAnim.animateTo(targetValue = targetZoom, animationSpec = spring(stiffness = Spring.StiffnessLow))
        }
    }
}
