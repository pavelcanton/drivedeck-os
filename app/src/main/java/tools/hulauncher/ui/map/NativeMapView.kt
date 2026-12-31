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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import tools.hulauncher.R
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.AngleUnwrapper
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.readInitialSlice
import tools.hulauncher.ui.components.readInitialState
import tools.hulauncher.ui.components.rememberGatedStateSlice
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
    onRouteToHomePlace: () -> Unit = {},
    onUndoClearRoute: (() -> Unit)? = null,
    preferredNavLabel: String = "Я.Карты",
    hasHomePlace: Boolean = false,
    onOpenHealthDiagnostics: (() -> Unit)? = null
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
    val initialLat = if (initialCoord.lat.isFinite() && initialCoord.lat in -90.0..90.0) initialCoord.lat else 55.354968
    val initialLon = if (initialCoord.lon.isFinite() && initialCoord.lon in -180.0..180.0) initialCoord.lon else 86.087314
    val coordLatState = remember(telemetryFlow) { mutableDoubleStateOf(initialLat) }
    val coordLonState = remember(telemetryFlow) { mutableDoubleStateOf(initialLon) }
    val autoZoomState = remember(telemetryFlow) { mutableIntStateOf(initialAutoZoom) }
    val manualZoomLockedRef = remember(telemetryFlow) { AtomicBoolean(initialManualLocked) }
    val bearingAnim = remember(telemetryFlow) {
        val normF = AngleUnwrapper.normalizeAngle360(initialBearing).toFloat()
        Animatable(initialValue = if (normF.isFinite()) normF else 0f, visibilityThreshold = 0.25f)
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
    val interaction = remember(telemetryFlow) { MapInteractionState(initialLat, initialLon, initialAutoZoom) }
    var lastSizePx by remember { mutableStateOf(IntSize.Zero) }
    val viewportTier = remember(lastSizePx, densityLocal.density, compactMode) {
        resolveEffectiveMapViewportTier(lastSizePx.width, lastSizePx.height, densityLocal.density, compactMode)
    }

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
                if (sz.width > 0 && sz.height > 0 && sz != lastSizePx) {
                    lastSizePx = sz
                }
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

        val routeUndo = remember(routeFlow) { MapRouteUndoState() }
        var showUndoRoute by remember(routeFlow) { mutableStateOf(false) }
        var undoRouteToken by remember(routeFlow) { mutableIntStateOf(0) }
        LaunchedEffect(routeState.value) {
            routeUndo.onRouteStateChanged(routeState.value)
            showUndoRoute = routeUndo.visible
        }
        LaunchedEffect(undoRouteToken) {
            if (undoRouteToken > 0 && showUndoRoute) {
                val fired = undoRouteToken
                delay(5_000L)
                routeUndo.onTimerExpired(fired)
                showUndoRoute = routeUndo.visible
            }
        }

        val viewportWidthDp = if (lastSizePx.width > 0) lastSizePx.width / densityLocal.density else if (compactMode) 360f else 640f
        val viewportHeightDp = if (lastSizePx.height > 0) lastSizePx.height / densityLocal.density else if (compactMode) 200f else 360f
        val hasActiveNav = rememberGatedStateSlice(navFlow, dashboardActive) { it != null }
        val hasActiveNavOrRoute = hasActiveNav || routeState.value !is ActiveRouteState.Idle

        MapTopOverlayLeaf(
            telemetryFlow = telemetryFlow,
            navFlow = navFlow,
            navManeuverBitmapFlow = navManeuverBitmapFlow,
            routeFlow = routeFlow,
            tileStatusFlow = tileRepository.status,
            onOpenYandexRoute = onOpenYandexRoute,
            onClearRoute = {
                val activeRoute = routeState.value
                if (activeRoute is ActiveRouteState.Active && routeUndo.onClearRequested(activeRoute, onUndoClearRoute != null)) {
                    showUndoRoute = routeUndo.visible
                    undoRouteToken = routeUndo.token
                }
                onClearRoute()
            },
            onOpenSavedPlaces = onOpenSavedPlaces,
            onRouteToHomePlace = onRouteToHomePlace,
            onUndoClearRoute = if (showUndoRoute && onUndoClearRoute != null) {
                {
                    routeUndo.onUndoConsumed()
                    showUndoRoute = false
                    onUndoClearRoute()
                }
            } else {
                null
            },
            compactMode = compactMode || viewportTier.veryCompactHeight,
            compactNavStack = viewportHeightDp < 190f,
            preferredNavLabel = preferredNavLabel,
            hasHomePlace = hasHomePlace,
            onOpenHealthDiagnostics = onOpenHealthDiagnostics,
            modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().padding(8.dp)
        )

        val horizontalControls = resolveEffectiveHorizontalControls(
            viewportTier = viewportTier,
            viewportWidthDp = viewportWidthDp,
            isUserPanning = interaction.isUserPanning,
            fontScale = densityLocal.fontScale
        )
        val bottomAttrPadDp = resolveBottomStartAttributionPaddingDp(
            viewportWidthDp = viewportWidthDp,
            effectiveHorizontalControls = horizontalControls,
            isUserPanning = interaction.isUserPanning,
            pillSizeDp = viewportTier.pillSizeDp,
            fontScale = densityLocal.fontScale
        )
        val showSpeedBadge = shouldShowMapSpeedBadge(
            viewportTierShowSpeedBadge = viewportTier.showSpeedBadge,
            viewportHeightDp = viewportHeightDp,
            bottomAttrPadDp = bottomAttrPadDp,
            hasActiveNavOrRoute = hasActiveNavOrRoute,
            fontScale = densityLocal.fontScale
        )
        val osmResLabel = stringResource(R.string.osm_map_attribution)
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 10.dp, top = 10.dp, end = 10.dp, bottom = bottomAttrPadDp.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.Start
        ) {
            if (showSpeedBadge) {
                MapSpeedBadgeLeaf(
                    telemetryFlow = telemetryFlow,
                    displayZoomState = interaction.displayZoom
                )
            }
            val attrLabel = osmResLabel.ifBlank {
                resolveMapAttributionLabel(
                    compactMode = compactMode || viewportTier.veryCompactHeight,
                    showSpeedBadge = showSpeedBadge
                )
            }
            MapOsmAttributionChip(label = attrLabel)
        }

        val onZoomIn: () -> Unit = remember(interaction) {
            { interaction.onZoomButtonDelta(+1, latestAutoZoom, latestOnManualZoom) }
        }
        val onZoomOut: () -> Unit = remember(interaction) {
            { interaction.onZoomButtonDelta(-1, latestAutoZoom, latestOnManualZoom) }
        }
        val onRecenter: () -> Unit = remember(interaction) { { interaction.recenter() } }
        val onToggle3D: () -> Unit = remember(interaction) { { interaction.toggle3D() } }

        MapControlCluster(
            horizontal = horizontalControls,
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

internal fun shouldShowMapSpeedBadge(
    viewportTierShowSpeedBadge: Boolean,
    viewportHeightDp: Float,
    bottomAttrPadDp: Float,
    hasActiveNavOrRoute: Boolean,
    fontScale: Float
): Boolean {
    if (!viewportTierShowSpeedBadge) return false
    val safeH = if (viewportHeightDp.isFinite() && viewportHeightDp > 0f) viewportHeightDp else 300f
    val safeBottom = if (bottomAttrPadDp.isFinite() && bottomAttrPadDp >= 0f) bottomAttrPadDp else 10f
    val safeFs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 1.5f) else 1f
    val topReserveDp = (if (hasActiveNavOrRoute) 118f else 58f) * safeFs.coerceAtMost(1.35f)
    val bottomWithBadgeDp = safeBottom + 54f * safeFs.coerceAtMost(1.35f)
    return safeH >= topReserveDp + bottomWithBadgeDp + 8f
}

internal fun resolveEffectiveHorizontalControls(
    viewportTier: MapViewportTier,
    viewportWidthDp: Float,
    isUserPanning: Boolean,
    fontScale: Float
): Boolean {
    val baseHoriz = viewportTier.horizontalControls || (isUserPanning && viewportTier.compactControls)
    if (baseHoriz) return true
    val safeW = if (viewportWidthDp.isFinite() && viewportWidthDp > 0f) viewportWidthDp else 360f
    val pill = viewportTier.pillSizeDp.coerceIn(36, 48).toFloat()
    val count = if (isUserPanning) 4 else 3
    val horizClusterW = 18f + count * pill + (count - 1) * 6f
    val collidesWithVert = shouldLiftBottomStartAttribution(
        viewportWidthDp = safeW,
        horizontalControls = false,
        isUserPanning = isUserPanning,
        pillSizeDp = viewportTier.pillSizeDp,
        fontScale = fontScale
    )
    return collidesWithVert && safeW >= horizClusterW + 8f
}

internal fun resolveBottomStartAttributionPaddingDp(
    viewportWidthDp: Float,
    effectiveHorizontalControls: Boolean,
    isUserPanning: Boolean,
    pillSizeDp: Int,
    fontScale: Float
): Float {
    val lift = shouldLiftBottomStartAttribution(
        viewportWidthDp = viewportWidthDp,
        horizontalControls = effectiveHorizontalControls,
        isUserPanning = isUserPanning,
        pillSizeDp = pillSizeDp,
        fontScale = fontScale
    )
    if (!lift) return 10f
    val safePill = pillSizeDp.coerceIn(36, 48).toFloat()
    return if (effectiveHorizontalControls) {
        safePill + 16f
    } else {
        val count = if (isUserPanning) 4 else 3
        10f + count * safePill + (count - 1) * 5f + 6f
    }
}

internal fun initialMapViewportTier(compactMode: Boolean): MapViewportTier = MapViewportTier(
    veryCompactHeight = compactMode,
    compactControls = compactMode,
    horizontalControls = compactMode,
    pillSizeDp = if (compactMode) 42 else 48,
    showSpeedBadge = !compactMode
)

internal fun resolveEffectiveMapViewportTier(
    widthPx: Int,
    heightPx: Int,
    density: Float,
    compactMode: Boolean
): MapViewportTier = if (widthPx > 0 && heightPx > 0 && density.isFinite() && density > 0f) {
    resolveMapViewportTier(widthPx / density, heightPx / density, compactMode)
} else {
    initialMapViewportTier(compactMode)
}

internal fun shouldRunPendingZoomTimeout(
    pendingTarget: Int,
    autoZoom: Int,
    dashboardActive: Boolean
): Boolean = dashboardActive && pendingTarget >= 0 && pendingTarget != autoZoom

internal enum class InteractionTimeoutAction {
    NONE,
    EXPIRE_PINCH_ONLY,
    RECENTER_ALL
}

private const val PAN_RECENTER_TIMEOUT_MS = 10_000L
private const val PINCH_COOLDOWN_MS = 1_500L

internal fun computeInteractionTimeoutAction(
    isUserPanning: Boolean,
    isPinchZoomActive: Boolean,
    nowMonoMs: Long,
    lastInteractionMs: Long,
    lastPinchMs: Long
): Pair<InteractionTimeoutAction, Long> {
    if (!isUserPanning && !isPinchZoomActive) return InteractionTimeoutAction.NONE to 0L
    val panRemaining = if (isUserPanning) PAN_RECENTER_TIMEOUT_MS - (nowMonoMs - lastInteractionMs) else Long.MAX_VALUE
    val pinchRemaining = if (isPinchZoomActive) PINCH_COOLDOWN_MS - (nowMonoMs - lastPinchMs) else Long.MAX_VALUE
    if (isUserPanning && panRemaining <= 0L) return InteractionTimeoutAction.RECENTER_ALL to 0L
    if (isPinchZoomActive && pinchRemaining <= 0L) return InteractionTimeoutAction.EXPIRE_PINCH_ONLY to 0L
    val nextDelay = minOf(panRemaining, pinchRemaining).coerceIn(200L, PAN_RECENTER_TIMEOUT_MS)
    return InteractionTimeoutAction.NONE to nextDelay
}

internal class BearingStepDispatcher(
    private val scope: CoroutineScope,
    private val bearingAnim: Animatable<Float, AnimationVector1D>,
    private val springSpec: SpringSpec<Float>
) {
    private var bearingJob: Job? = null
    private var lastBearing = Double.NaN

    fun submitTarget(rawTarget: Double): Job? {
        if (rawTarget == lastBearing) return null
        lastBearing = rawTarget
        val rawTargetF = rawTarget.toFloat()
        if (!rawTarget.isFinite() || !rawTargetF.isFinite()) return null
        val wasRunning = bearingAnim.isRunning || (bearingJob?.isActive == true)
        bearingJob?.cancel()
        val job = scope.launch {
            animateBearingStep(bearingAnim, rawTarget, rawTargetF, springSpec, wasRunning)
        }
        bearingJob = job
        return job
    }
}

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
            val dispatcher = BearingStepDispatcher(this, bearingAnim, springSpec)
            telemetryFlow.collect { t ->
                if (t.lat.isFinite() && t.lon.isFinite() && t.lat in -90.0..90.0 && t.lon in -180.0..180.0) {
                    if (t.lat != coordLatState.doubleValue) coordLatState.doubleValue = t.lat
                    if (t.lon != coordLonState.doubleValue) coordLonState.doubleValue = t.lon
                }
                if (t.autoZoom != autoZoomState.intValue) autoZoomState.intValue = t.autoZoom
                manualZoomLockedRef.set(t.manualZoomLocked)
                dispatcher.submitTarget(t.continuousBearingDeg)
            }
        }
    }
}

internal suspend fun animateBearingStep(
    bearingAnim: Animatable<Float, AnimationVector1D>,
    rawTarget: Double,
    rawTargetF: Float,
    springSpec: SpringSpec<Float>,
    wasRunning: Boolean = bearingAnim.isRunning
) {
    var current = bearingAnim.value
    if (!current.isFinite()) {
        val normTarget = AngleUnwrapper.normalizeAngle360(rawTarget).toFloat()
        bearingAnim.snapTo(if (normTarget.isFinite()) normTarget else 0f)
        return
    }
    if (abs(current) > 36_000f) {
        val rebased = AngleUnwrapper.normalizeAngle360(current.toDouble()).toFloat()
        val safeRebased = if (rebased.isFinite()) rebased else 0f
        bearingAnim.snapTo(safeRebased)
        current = safeRebased
    }
    val shortestDelta = AngleUnwrapper.shortestSignedDelta(current.toDouble(), rawTarget).toFloat()
    if (!shortestDelta.isFinite()) return
    val target = current + shortestDelta
    if (!target.isFinite()) return
    if (abs(shortestDelta) >= 0.25f) {
        bearingAnim.animateTo(targetValue = target, animationSpec = springSpec)
    } else if (wasRunning || bearingAnim.isRunning) {
        bearingAnim.snapTo(target)
    }
}

@Composable
private fun MapZoomEffects(
    interaction: MapInteractionState,
    autoZoom: Int,
    dashboardActive: Boolean
) {
    LaunchedEffect(interaction, autoZoom, interaction.isUserPanning, interaction.isPinchZoomActive, dashboardActive) {
        if (!dashboardActive || interaction.isUserPanning || interaction.isPinchZoomActive) return@LaunchedEffect
        interaction.syncPendingOrAutoZoom(autoZoom, forceExpire = false)
    }

    LaunchedEffect(interaction, interaction.pendingZoomTarget, interaction.pendingZoomNonce, autoZoom, dashboardActive) {
        if (!dashboardActive) return@LaunchedEffect
        val pending = interaction.pendingZoomTarget
        if (pending < 0) return@LaunchedEffect
        if (pending == autoZoom) {
            interaction.clearPendingZoom()
            return@LaunchedEffect
        }
        if (!shouldRunPendingZoomTimeout(pending, autoZoom, dashboardActive)) return@LaunchedEffect
        val remaining = interaction.remainingPendingZoomMs(SystemClock.elapsedRealtime())
        if (remaining > 0L) delay(remaining)
        if (interaction.pendingZoomTarget >= 0 && !interaction.isUserPanning && !interaction.isPinchZoomActive) {
            interaction.syncPendingOrAutoZoom(autoZoom, forceExpire = true)
        }
    }

    LaunchedEffect(interaction, interaction.isUserPanning, interaction.isPinchZoomActive) {
        while (interaction.isUserPanning || interaction.isPinchZoomActive) {
            val (action, nextDelay) = computeInteractionTimeoutAction(
                isUserPanning = interaction.isUserPanning,
                isPinchZoomActive = interaction.isPinchZoomActive,
                nowMonoMs = SystemClock.elapsedRealtime(),
                lastInteractionMs = interaction.lastInteractionMs(),
                lastPinchMs = interaction.lastPinchMs()
            )
            when (action) {
                InteractionTimeoutAction.RECENTER_ALL -> {
                    interaction.recenter()
                    break
                }
                InteractionTimeoutAction.EXPIRE_PINCH_ONLY -> {
                    interaction.expirePinchZoom()
                    if (!interaction.isUserPanning) break
                }
                InteractionTimeoutAction.NONE -> delay(nextDelay)
            }
        }
    }

    val targetZoom = interaction.effectiveTargetZoom(autoZoom)
    LaunchedEffect(interaction, targetZoom, interaction.isPinchZoomActive, interaction.pendingPinchHandoff, dashboardActive) {
        if (!dashboardActive || interaction.isPinchZoomActive) return@LaunchedEffect
        interaction.completePendingPinchHandoff()
        interaction.animateZoomToward(targetZoom)
    }
}
