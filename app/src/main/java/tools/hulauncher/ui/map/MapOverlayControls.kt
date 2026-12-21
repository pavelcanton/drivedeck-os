package tools.hulauncher.ui.map

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.CompactTouchHitbox
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NavHudBanner
import tools.hulauncher.ui.components.readInitialSlice
import tools.hulauncher.ui.components.readInitialState
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh

private val SHAPE_PILL_12 = RoundedCornerShape(12.dp)
private val SHAPE_BADGE_14 = RoundedCornerShape(14.dp)
private val SHAPE_TAG_6 = RoundedCornerShape(6.dp)

@Immutable
internal data class MapViewportTier(
    val veryCompactHeight: Boolean = false,
    val compactControls: Boolean = false,
    val horizontalControls: Boolean = false,
    val pillSizeDp: Int = 48,
    val showSpeedBadge: Boolean = true
)

internal fun resolveMapViewportTier(wDp: Float, hDp: Float, compactMode: Boolean): MapViewportTier {
    val safeW = if (wDp.isFinite() && wDp > 0f) wDp else 0f
    val safeH = if (hDp.isFinite() && hDp > 0f) hDp else 0f
    val veryCompactH = safeH < 265f
    val compactCtrl = safeH < 345f
    val horizCtrl = safeH < 292f
    val nextPill = when {
        safeH < 180f -> 36
        veryCompactH || compactMode || safeH < 285f -> 42
        else -> 48
    }
    val showBadge = !compactMode && safeH >= 185f && safeW >= 370f
    return MapViewportTier(veryCompactH, compactCtrl, horizCtrl, nextPill, showBadge)
}

internal fun resolveZoomDeltaBase(
    isPinchZoomActive: Boolean,
    isUserPanning: Boolean,
    pinchZoomFloat: Float,
    displayZoom: Int,
    lastReportedZoom: Int
): Int = when {
    isPinchZoomActive -> if (pinchZoomFloat.isFinite()) pinchZoomFloat.roundToInt() else displayZoom
    isUserPanning -> displayZoom
    else -> lastReportedZoom
}

internal fun shouldEnterPanOnTransform(
    panDistSq: Float,
    didZoom: Boolean,
    isUserPanning: Boolean,
    isPinchZoomActive: Boolean
): Boolean =
    panDistSq.isFinite() &&
        panDistSq > 4f &&
        (!didZoom || isUserPanning) &&
        (!isPinchZoomActive || isUserPanning || panDistSq > 144f)

internal const val OSM_ATTRIBUTION_FULL = "© OpenStreetMap contributors (ODbL)"
internal const val OSM_ATTRIBUTION_COMPACT = "© OpenStreetMap contributors (ODbL)"
internal const val OSM_COPYRIGHT_URL = "https://www.openstreetmap.org/copyright"

internal fun resolveMapAttributionLabel(compactMode: Boolean, showSpeedBadge: Boolean): String =
    if (compactMode || !showSpeedBadge) OSM_ATTRIBUTION_COMPACT else OSM_ATTRIBUTION_FULL

internal fun resolveMapControlPillHitboxDp(sizeDp: Float, horizontal: Boolean): Pair<Float, Float> {
    val safe = if (sizeDp.isFinite() && sizeDp > 0f) sizeDp else 48f
    return minOf(48f, safe + 6f) to minOf(48f, safe + if (horizontal) 6f else 5f)
}

internal fun shouldLiftBottomStartAttribution(
    viewportWidthDp: Float, horizontalControls: Boolean, isUserPanning: Boolean, pillSizeDp: Int, fontScale: Float
): Boolean {
    val safeW = if (viewportWidthDp.isFinite() && viewportWidthDp > 0f) viewportWidthDp else 360f
    val safeScale = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    val safePill = pillSizeDp.coerceIn(36, 48).toFloat()
    val attrW = 12f + 186f * safeScale
    val controlsW = if (horizontalControls) {
        val count = if (isUserPanning) 4 else 3
        18f + count * safePill + (count - 1) * 6f
    } else 18f + safePill
    return 10f + attrW + 8f + controlsW > safeW
}

internal class MapRouteUndoState {
    var visible: Boolean = false
        private set
    var token: Int = 0
        private set

    fun onClearRequested(currentRoute: ActiveRouteState, hasUndoCallback: Boolean): Boolean {
        if (!hasUndoCallback || currentRoute !is ActiveRouteState.Active) return false
        visible = true; token++
        return true
    }

    fun onRouteStateChanged(route: ActiveRouteState) {
        if (route !is ActiveRouteState.Idle) visible = false
    }

    fun onTimerExpired(firedToken: Int) { if (firedToken == token) visible = false }
    fun onUndoConsumed() { visible = false }
}

internal fun computePannedLatLon(
    lat: Double, lon: Double, panX: Float, panY: Float,
    bearingDeg: Double, tiltDeg: Double, zoom: Double, density: Float
): Pair<Double, Double> {
    val safeLat = if (lat.isFinite()) TileCoordMath.clampLat(lat) else 0.0
    val safeLon = if (lon.isFinite()) TileCoordMath.wrapLon(lon) else 0.0
    if (!panX.isFinite() || !panY.isFinite() || !zoom.isFinite()) return safeLat to safeLon
    val safeBearing = if (bearingDeg.isFinite()) bearingDeg else 0.0
    val safeTilt = if (tiltDeg.isFinite()) tiltDeg.coerceIn(0.0, 70.0) else 0.0
    val safeDensity = if (density.isFinite()) density.coerceIn(1f, 1.5f).toDouble() else 1.0
    val safeZoom = zoom.coerceIn(0.0, 30.0)
    val xy = DoubleArray(2)
    TileCoordMath.latLonToTileInto(safeLat, safeLon, safeZoom, xy)
    val rad = Math.toRadians(safeBearing); val cosA = cos(rad); val sinA = sin(rad)
    val tilePx = 256.0 * safeDensity; val worldTiles = 2.0.pow(safeZoom)
    val dxScreen = panX.toDouble()
    val dyScreen = panY.toDouble() / cos(Math.toRadians(safeTilt)).coerceAtLeast(0.35)
    val worldDx = dxScreen * cosA - dyScreen * sinA
    val worldDy = dxScreen * sinA + dyScreen * cosA
    val nextTx = ((xy[0] - worldDx / tilePx) % worldTiles + worldTiles) % worldTiles
    val nextTy = (xy[1] - worldDy / tilePx).coerceIn(0.0, worldTiles)
    val nextLon = TileCoordMath.wrapLon((nextTx / worldTiles) * 360.0 - 180.0)
    val mercN = Math.PI * (1.0 - 2.0 * nextTy / worldTiles)
    return TileCoordMath.clampLat(Math.toDegrees(atan(sinh(mercN)))) to nextLon
}

internal fun resolvePendingZoomTarget(pendingTarget: Int, autoZoom: Int, isExpired: Boolean): Int =
    if (pendingTarget < 0 || pendingTarget == autoZoom || isExpired) -1 else pendingTarget

internal fun allScreenCornersPositiveW(invVals: FloatArray, w: Float, h: Float): Boolean {
    if (invVals.size < 9 || !w.isFinite() || !h.isFinite()) return false
    val m6 = invVals[6]; val m7 = invVals[7]; val m8 = invVals[8]
    if (!m6.isFinite() || !m7.isFinite() || !m8.isFinite()) return false
    return m8 > 1e-3f && (m6 * w + m8) > 1e-3f && (m6 * w + m7 * h + m8) > 1e-3f && (m7 * h + m8) > 1e-3f
}

private fun Modifier.consumeOverlayTaps(): Modifier = pointerInput(Unit) {
    detectTapGestures {}
}

@Immutable
private data class MapStatusDisplay(
    val hasFix: Boolean,
    val satellitesVisible: Int,
    val satellitesUsed: Int,
    val compass: String
)

private fun TelemetryState.toMapStatusDisplay(): MapStatusDisplay = MapStatusDisplay(
    hasFix = hasFix,
    satellitesVisible = satellitesVisible,
    satellitesUsed = satellitesUsed,
    compass = TileCoordMath.headingToRussianCompass(bearingDeg)
)

@Immutable
private sealed interface RouteHeaderSlice {
    data object Idle : RouteHeaderSlice
    data class Loading(val label: String) : RouteHeaderSlice
    data class Active(
        val label: String,
        val distText: String,
        val etaText: String,
        val isOffRoute: Boolean,
        val isOfflineFallback: Boolean
    ) : RouteHeaderSlice
}

private fun ActiveRouteState.toHeaderSlice(): RouteHeaderSlice = when (this) {
    ActiveRouteState.Idle -> RouteHeaderSlice.Idle
    is ActiveRouteState.Loading -> RouteHeaderSlice.Loading(label)
    is ActiveRouteState.Active -> RouteHeaderSlice.Active(
        label = label,
        distText = MapRouteOverlayRenderer.formatRouteDistanceRu(remainingDistMeters),
        etaText = MapRouteOverlayRenderer.formatRouteEtaRu(remainingEtaSeconds),
        isOffRoute = isOffRoute,
        isOfflineFallback = isOfflineFallback
    )
}

@Composable
internal fun MapControlCluster(
    horizontal: Boolean,
    isUserPanning: Boolean,
    is3D: Boolean,
    pillSize: Dp,
    onRecenter: () -> Unit,
    onToggle3D: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    modifier: Modifier = Modifier
) {
    val modeDesc = if (is3D) "Переключить карту в режим 2D" else "Переключить карту в режим 3D"
    if (horizontal) {
        Row(
            modifier = modifier.padding(start = 8.dp, end = 10.dp, top = 8.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isUserPanning) {
                MapControlPill("", "Центрировать карту на автомобиле", highlighted = true, icon = CockpitIcon.RECENTER, sizeDp = pillSize, horizontal = true, onClick = onRecenter)
            }
            MapControlPill(if (is3D) "3D" else "2D", modeDesc, highlighted = is3D, sizeDp = pillSize, horizontal = true, onClick = onToggle3D)
            MapControlPill("−", "Отдалить карту", highlighted = false, sizeDp = pillSize, horizontal = true, onClick = onZoomOut)
            MapControlPill("+", "Приблизить карту", highlighted = false, sizeDp = pillSize, horizontal = true, onClick = onZoomIn)
        }
    } else {
        Column(
            modifier = modifier.padding(start = 8.dp, end = 10.dp, bottom = 10.dp, top = 54.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
            horizontalAlignment = Alignment.End
        ) {
            if (isUserPanning) {
                MapControlPill("", "Центрировать карту на автомобиле", highlighted = true, icon = CockpitIcon.RECENTER, sizeDp = pillSize, horizontal = false, onClick = onRecenter)
            }
            MapControlPill(if (is3D) "3D" else "2D", modeDesc, highlighted = is3D, sizeDp = pillSize, horizontal = false, onClick = onToggle3D)
            MapControlPill("+", "Приблизить карту", highlighted = false, sizeDp = pillSize, horizontal = false, onClick = onZoomIn)
            MapControlPill("−", "Отдалить карту", highlighted = false, sizeDp = pillSize, horizontal = false, onClick = onZoomOut)
        }
    }
}

@Composable
internal fun MapTopOverlayLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    navFlow: StateFlow<NavInstruction?>,
    navManeuverBitmapFlow: StateFlow<Bitmap?>,
    routeFlow: StateFlow<ActiveRouteState>,
    tileStatusFlow: StateFlow<TileEngineStatus>,
    onOpenYandexRoute: () -> Unit,
    onClearRoute: () -> Unit,
    onOpenSavedPlaces: () -> Unit,
    compactMode: Boolean,
    modifier: Modifier = Modifier,
    onRouteToHomePlace: () -> Unit = {},
    onUndoClearRoute: (() -> Unit)? = null,
    preferredNavLabel: String = "Я.Карты"
) {
    val dashboardActive = LocalDashboardActive.current
    val gatedNavFlow = remember(navFlow, dashboardActive) { if (dashboardActive) navFlow else emptyFlow() }
    val initialNav = remember(navFlow) { readInitialState(navFlow) }
    val navInstruction by gatedNavFlow.collectAsStateWithLifecycle(initialValue = initialNav)

    val gatedRouteFlow = remember(routeFlow, dashboardActive) {
        if (dashboardActive) routeFlow.map { it.toHeaderSlice() }.distinctUntilChanged() else emptyFlow()
    }
    val initialRoute = remember(routeFlow) { readInitialSlice(routeFlow) { it.toHeaderSlice() } }
    val activeRoute by gatedRouteFlow.collectAsStateWithLifecycle(initialValue = initialRoute)

    val activeNav = navInstruction
    if (activeNav != null) {
        val gatedBmpFlow = remember(navManeuverBitmapFlow, dashboardActive) {
            if (dashboardActive) navManeuverBitmapFlow else emptyFlow()
        }
        val initialBmp = remember(navManeuverBitmapFlow) { readInitialState(navManeuverBitmapFlow) }
        val maneuverBmp by gatedBmpFlow.collectAsStateWithLifecycle(initialValue = initialBmp)

        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            NavHudBanner(
                instruction = activeNav,
                onClick = onOpenYandexRoute,
                maneuverBitmap = maneuverBmp,
                modifier = Modifier.fillMaxWidth()
            )
            when (val r = activeRoute) {
                is RouteHeaderSlice.Loading -> MapRouteLoadingPill(r.label, compact = compactMode, onClearRoute = onClearRoute)
                is RouteHeaderSlice.Active -> MapRouteCompactStrip(r, compact = compactMode, onClearRoute = onClearRoute)
                RouteHeaderSlice.Idle -> if (onUndoClearRoute != null) RouteUndoPill(compact = compactMode, onClick = onUndoClearRoute)
            }
        }
    } else when (val r = activeRoute) {
        RouteHeaderSlice.Idle -> Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            MapStatusPillLeaf(telemetryFlow, tileStatusFlow, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onUndoClearRoute != null) {
                    RouteUndoPill(compact = compactMode, onClick = onUndoClearRoute)
                }
                SavedPlacesActionPill(compact = compactMode, onClick = onOpenSavedPlaces, onLongClick = onRouteToHomePlace)
                YandexMapsActionPill(compact = compactMode, label = preferredNavLabel, onClick = onOpenYandexRoute)
            }
        }
        is RouteHeaderSlice.Loading -> Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            MapRouteLoadingPill(r.label, compact = compactMode, onClearRoute = onClearRoute, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                SavedPlacesActionPill(compact = compactMode, onClick = onOpenSavedPlaces, onLongClick = onRouteToHomePlace)
                YandexMapsActionPill(compact = compactMode, label = preferredNavLabel, onClick = onOpenYandexRoute)
            }
        }
        is RouteHeaderSlice.Active -> MapActiveRouteBar(
            route = r, compact = compactMode, preferredNavLabel = preferredNavLabel,
            onOpenYandexRoute = onOpenYandexRoute, onOpenSavedPlaces = onOpenSavedPlaces,
            onRouteToHomePlace = onRouteToHomePlace, onClearRoute = onClearRoute, modifier = modifier
        )
    }
}

@Composable
private fun SavedPlacesActionPill(
    compact: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val minSize = if (compact) 44.dp else 48.dp
    Box(
        modifier = modifier
            .heightIn(min = minSize)
            .widthIn(min = minSize)
            .background(palette.cardElevated.copy(alpha = 0.94f), SHAPE_PILL_12)
            .border(1.dp, palette.accent.copy(alpha = 0.55f), SHAPE_PILL_12)
            .shapeClickable(
                shape = SHAPE_PILL_12,
                contentDescription = "Избранные места, удержание — маршрут домой",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                },
                onClick = onClick
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        CockpitVectorIcon(
            icon = CockpitIcon.STAR_FILLED,
            tint = palette.accentText,
            size = if (compact) 16.dp else 18.dp,
            strokeWidth = 1.8.dp
        )
    }
}

@Composable
private fun YandexMapsActionPill(compact: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, label: String = "Я.Карты") {
    val palette = LocalLacettiPalette.current
    val desc = if (label == "Я.Карты") "Открыть маршрут в Яндекс Картах" else "Открыть маршрут в $label"
    Row(
        modifier = modifier
            .heightIn(min = if (compact) 44.dp else 48.dp)
            .background(palette.accent, SHAPE_PILL_12)
            .shapeClickable(SHAPE_PILL_12, contentDescription = desc) { onClick() }
            .padding(horizontal = if (compact) 9.dp else 12.dp, vertical = if (compact) 6.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LacettiText(label, color = palette.onAccent, fontSize = if (compact) 11.sp else 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        CockpitVectorIcon(icon = CockpitIcon.EXTERNAL_ARROW, tint = palette.onAccent, size = 12.dp, strokeWidth = 1.9.dp)
    }
}

@Composable
private fun RouteClearPill(compact: Boolean, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    val minSize = if (compact) 44.dp else 48.dp
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(2_500L)
            armed = false
        }
    }
    Box(
        modifier = Modifier
            .heightIn(min = minSize)
            .widthIn(min = if (armed) 68.dp else minSize)
            .background(if (armed) palette.danger else palette.cardElevated, SHAPE_PILL_12)
            .border(1.dp, if (armed) palette.danger else palette.interactiveControlBorder, SHAPE_PILL_12)
            .shapeClickable(
                SHAPE_PILL_12,
                contentDescription = if (armed) "Подтвердить сброс маршрута" else "Сбросить маршрут"
            ) {
                if (armed) { armed = false; onClick() } else armed = true
            }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        if (armed) {
            LacettiText("Сброс?", color = palette.onDanger, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
        } else {
            CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = palette.textHero, size = 14.dp, strokeWidth = 2.dp)
        }
    }
}

@Composable
private fun RouteUndoPill(compact: Boolean, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = Modifier
            .heightIn(min = if (compact) 44.dp else 48.dp)
            .background(palette.accentSoft, SHAPE_PILL_12)
            .border(1.5.dp, palette.accent, SHAPE_PILL_12)
            .shapeClickable(SHAPE_PILL_12, contentDescription = "Вернуть сброшенный маршрут") { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText("Вернуть", color = palette.accentText, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

@Composable
private fun MapRouteLoadingPill(label: String, compact: Boolean, onClearRoute: () -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = modifier
            .background(palette.cardBg.copy(alpha = 0.92f), SHAPE_PILL_12)
            .border(1.dp, palette.accent.copy(alpha = 0.70f), SHAPE_PILL_12)
            .consumeOverlayTaps()
            .padding(start = 10.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LacettiText(
            text = if (label.isNotBlank()) "Маршрут… $label" else "Маршрут…",
            color = palette.textHero,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        RouteClearPill(compact = compact, onClick = onClearRoute)
    }
}

@Composable
private fun MapRouteCompactStrip(route: RouteHeaderSlice.Active, compact: Boolean, onClearRoute: () -> Unit) {
    val palette = LocalLacettiPalette.current
    val distText = route.distText
    val etaText = route.etaText
    val summary = when {
        distText.isNotEmpty() && etaText.isNotEmpty() -> "$distText • $etaText"
        distText.isNotEmpty() -> distText
        etaText.isNotEmpty() -> etaText
        else -> "Маршрут"
    }
    Row(
        modifier = Modifier
            .background(palette.cardBg.copy(alpha = 0.92f), SHAPE_PILL_12)
            .border(1.dp, if (route.isOffRoute) palette.warning else palette.cardBorder, SHAPE_PILL_12)
            .consumeOverlayTaps()
            .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LacettiText(
            summary,
            color = palette.textHero,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true,
            modifier = Modifier.weight(1f, fill = false)
        )
        RouteStatusTag(route.isOffRoute, route.isOfflineFallback)
        RouteClearPill(compact = compact, onClick = onClearRoute)
    }
}

@Composable
private fun MapActiveRouteBar(
    route: RouteHeaderSlice.Active, compact: Boolean, preferredNavLabel: String = "Я.Карты",
    onOpenYandexRoute: () -> Unit, onOpenSavedPlaces: () -> Unit, onRouteToHomePlace: () -> Unit,
    onClearRoute: () -> Unit, modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val distText = route.distText
    val etaText = route.etaText
    val borderColor = if (route.isOffRoute) palette.warning else palette.accent.copy(alpha = 0.72f)
    val hasPrimaryMetric = distText.isNotEmpty() || etaText.isNotEmpty()
    Row(
        modifier = modifier
            .background(palette.cardBg.copy(alpha = 0.93f), SHAPE_BADGE_14)
            .border(1.dp, borderColor, SHAPE_BADGE_14)
            .consumeOverlayTaps()
            .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (hasPrimaryMetric) {
                    if (distText.isNotEmpty()) {
                        LacettiText(
                            distText,
                            color = palette.textHero,
                            fontSize = if (compact) 12.5.sp else 13.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            softWrap = false,
                            tabularNums = true
                        )
                    }
                    if (etaText.isNotEmpty()) {
                        LacettiText(
                            text = if (distText.isNotEmpty()) "• $etaText" else etaText,
                            color = palette.accentText,
                            fontSize = if (compact) 11.5.sp else 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            tabularNums = true,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                } else {
                    LacettiText(
                        text = route.label.ifBlank { "Маршрут" },
                        color = palette.textHero,
                        fontSize = if (compact) 12.5.sp else 13.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
            }
            val showSubLabel = hasPrimaryMetric && !compact && route.label.isNotBlank()
            if (route.isOffRoute || route.isOfflineFallback || showSubLabel) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    RouteStatusTag(route.isOffRoute, route.isOfflineFallback)
                    if (showSubLabel) {
                        LacettiText(route.label, color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    }
                }
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SavedPlacesActionPill(compact = compact, onClick = onOpenSavedPlaces, onLongClick = onRouteToHomePlace)
            YandexMapsActionPill(compact = compact, label = preferredNavLabel, onClick = onOpenYandexRoute)
            RouteClearPill(compact = compact, onClick = onClearRoute)
        }
    }
}

@Composable
private fun RouteStatusTag(isOffRoute: Boolean, isOfflineFallback: Boolean) {
    val palette = LocalLacettiPalette.current
    val tagText = when {
        isOffRoute -> "Вне маршрута"
        isOfflineFallback -> "Офлайн"
        else -> return
    }
    val fg = if (isOffRoute) palette.warning else palette.textSecondary
    val bg = if (isOffRoute) palette.warning.copy(alpha = 0.16f) else palette.cardElevated
    Box(
        modifier = Modifier
            .background(bg, SHAPE_TAG_6)
            .border(1.dp, fg.copy(alpha = 0.45f), SHAPE_TAG_6)
            .padding(horizontal = 5.dp, vertical = 1.dp)
    ) {
        LacettiText(tagText, color = fg, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

@Composable
private fun MapStatusPillLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    tileStatusFlow: StateFlow<TileEngineStatus>,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val dashboardActive = LocalDashboardActive.current
    val statusFlow = remember(telemetryFlow, dashboardActive) {
        if (dashboardActive) telemetryFlow.map { it.toMapStatusDisplay() }.distinctUntilChanged() else emptyFlow()
    }
    val initialStatus = remember(telemetryFlow) { readInitialSlice(telemetryFlow) { it.toMapStatusDisplay() } }
    val mapStatus by statusFlow.collectAsStateWithLifecycle(initialValue = initialStatus)
    val gatedTileTierFlow = remember(tileStatusFlow, dashboardActive) {
        if (dashboardActive) tileStatusFlow.map { it.lastTier }.distinctUntilChanged() else emptyFlow()
    }
    val initialTileTier = remember(tileStatusFlow) { readInitialSlice(tileStatusFlow) { it.lastTier } }
    val lastTier by gatedTileTierFlow.collectAsStateWithLifecycle(initialValue = initialTileTier)

    Row(
        modifier = modifier
            .background(palette.cardBg.copy(alpha = 0.88f), SHAPE_PILL_12)
            .border(1.dp, palette.cardBorder, SHAPE_PILL_12)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(if (mapStatus.hasFix) palette.success else palette.warning, CircleShape)
        )
        Spacer(Modifier.width(6.dp))
        val satText = if (mapStatus.satellitesVisible > 0) {
            "${mapStatus.satellitesUsed}/${mapStatus.satellitesVisible}"
        } else if (mapStatus.hasFix) {
            "GPS"
        } else {
            "Поиск"
        }
        val pillText = if (mapStatus.hasFix) {
            "$satText • ${mapStatus.compass} • ${lastTier.labelRu}"
        } else {
            "$satText • ${lastTier.labelRu}"
        }
        LacettiText(
            text = pillText,
            color = palette.textPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
        )
    }
}

@Composable
internal fun MapSpeedBadgeLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    displayZoomState: State<Int>,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val dashboardActive = LocalDashboardActive.current
    val speedFlow = remember(telemetryFlow, dashboardActive) {
        if (dashboardActive) {
            telemetryFlow.map { t ->
                if (t.speedKmh.isFinite() && t.speedKmh >= 0.0) t.speedKmh.roundToInt().coerceIn(0, 320) else 0
            }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialSpeed = remember(telemetryFlow) {
        readInitialSlice(telemetryFlow) { t ->
            val s = t.speedKmh
            if (s.isFinite() && s >= 0.0) s.roundToInt().coerceIn(0, 320) else 0
        }
    }
    val speedInt by speedFlow.collectAsStateWithLifecycle(initialValue = initialSpeed)
    val displayZoom = displayZoomState.value
    Row(
        modifier = modifier
            .background(palette.cardBg.copy(alpha = 0.90f), SHAPE_BADGE_14)
            .border(1.dp, palette.cardBorder, SHAPE_BADGE_14)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        LacettiText(
            text = speedInt.toString(),
            color = palette.textHero,
            fontSize = 24.sp,
            fontWeight = FontWeight.ExtraBold,
            tabularNums = true
        )
        Spacer(Modifier.width(4.dp))
        LacettiText(
            text = "км/ч",
            color = palette.textSecondary,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 3.dp)
        )
        Spacer(Modifier.width(7.dp))
        LacettiText(
            text = "Z$displayZoom",
            color = palette.accentText,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            tabularNums = true,
            modifier = Modifier.padding(bottom = 3.dp)
        )
    }
}

@Composable
internal fun MapOsmAttributionChip(label: String, modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .background(palette.cardBg.copy(alpha = 0.86f), SHAPE_TAG_6)
            .border(0.5.dp, palette.cardBorder, SHAPE_TAG_6)
            .semantics { contentDescription = "$label ($OSM_COPYRIGHT_URL)" }
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        LacettiText(label, color = palette.textSecondary, fontSize = 9.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun MapControlPill(
    label: String, contentDescription: String, highlighted: Boolean,
    icon: CockpitIcon? = null, sizeDp: Dp = 48.dp, horizontal: Boolean = false, onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val fg = if (highlighted) palette.accentText else palette.textHero
    val (hitW, hitH) = resolveMapControlPillHitboxDp(sizeDp.value, horizontal)
    val bgMod = if (highlighted) {
        Modifier.background(palette.cardBg.copy(alpha = 0.94f), SHAPE_PILL_12).background(palette.accentSoft, SHAPE_PILL_12)
    } else Modifier.background(palette.cardBg.copy(alpha = 0.92f), SHAPE_PILL_12)
    CompactTouchHitbox(
        shape = SHAPE_PILL_12, minWidth = hitW.dp, minHeight = hitH.dp,
        contentDescription = contentDescription, selected = highlighted, onClick = onClick
    ) { indMod ->
        Box(
            modifier = Modifier.size(sizeDp).then(bgMod)
                .border(if (highlighted) 1.5.dp else 1.dp, if (highlighted) palette.accent else palette.interactiveControlBorder, SHAPE_PILL_12)
                .then(indMod),
            contentAlignment = Alignment.Center
        ) {
            if (icon != null) CockpitVectorIcon(icon = icon, tint = fg, size = 18.dp, strokeWidth = 1.9.dp)
            else LacettiText(label, color = fg, fontSize = if (label.codePointCount(0, label.length) > 1) 13.sp else 18.sp, fontWeight = FontWeight.Bold)
        }
    }
}
