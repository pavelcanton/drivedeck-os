package tools.hulauncher.ui.map

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NavHudBanner
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.roundToInt

private val SHAPE_PILL_12 = RoundedCornerShape(12.dp)
private val SHAPE_BADGE_14 = RoundedCornerShape(14.dp)
private val SHAPE_TAG_6 = RoundedCornerShape(6.dp)

@Immutable
private data class MapStatusDisplay(
    val hasFix: Boolean,
    val satellitesVisible: Int,
    val satellitesUsed: Int,
    val compass: String
)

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
    if (horizontal) {
        Row(
            modifier = modifier.padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isUserPanning) {
                MapControlPill("🎯", highlighted = true, sizeDp = pillSize, onClick = onRecenter)
            }
            MapControlPill(if (is3D) "3D" else "2D", highlighted = is3D, sizeDp = pillSize, onClick = onToggle3D)
            MapControlPill("−", highlighted = false, sizeDp = pillSize, onClick = onZoomOut)
            MapControlPill("+", highlighted = false, sizeDp = pillSize, onClick = onZoomIn)
        }
    } else {
        Column(
            modifier = modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp, top = 54.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.End
        ) {
            if (isUserPanning) {
                MapControlPill("🎯", highlighted = true, sizeDp = pillSize, onClick = onRecenter)
            }
            MapControlPill(if (is3D) "3D" else "2D", highlighted = is3D, sizeDp = pillSize, onClick = onToggle3D)
            MapControlPill("+", highlighted = false, sizeDp = pillSize, onClick = onZoomIn)
            MapControlPill("−", highlighted = false, sizeDp = pillSize, onClick = onZoomOut)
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
    compactMode: Boolean,
    modifier: Modifier = Modifier
) {
    val dashboardActive = LocalDashboardActive.current
    val gatedNavFlow = remember(navFlow, dashboardActive) { if (dashboardActive) navFlow else emptyFlow() }
    val initialNav = remember(navFlow) { navFlow.value }
    val navInstruction by gatedNavFlow.collectAsStateWithLifecycle(initialValue = initialNav)

    val gatedRouteFlow = remember(routeFlow, dashboardActive) { if (dashboardActive) routeFlow else emptyFlow() }
    val initialRoute = remember(routeFlow) { routeFlow.value }
    val activeRoute by gatedRouteFlow.collectAsStateWithLifecycle(initialValue = initialRoute)

    val activeNav = navInstruction
    if (activeNav != null) {
        val gatedBmpFlow = remember(navManeuverBitmapFlow, dashboardActive) {
            if (dashboardActive) navManeuverBitmapFlow else emptyFlow()
        }
        val initialBmp = remember(navManeuverBitmapFlow) { navManeuverBitmapFlow.value }
        val maneuverBmp by gatedBmpFlow.collectAsStateWithLifecycle(initialValue = initialBmp)

        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            NavHudBanner(
                instruction = activeNav,
                onClick = onOpenYandexRoute,
                maneuverBitmap = maneuverBmp,
                modifier = Modifier.fillMaxWidth()
            )
            when (val r = activeRoute) {
                is ActiveRouteState.Loading -> MapRouteLoadingPill(r.label, onClearRoute)
                is ActiveRouteState.Active -> MapRouteCompactStrip(r, onClearRoute)
                ActiveRouteState.Idle -> Unit
            }
        }
    } else when (val r = activeRoute) {
        ActiveRouteState.Idle -> Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            MapStatusPillLeaf(telemetryFlow, tileStatusFlow, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(6.dp))
            YandexMapsActionPill(compact = compactMode, onClick = onOpenYandexRoute)
        }
        is ActiveRouteState.Loading -> Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            MapRouteLoadingPill(r.label, onClearRoute, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(6.dp))
            YandexMapsActionPill(compact = compactMode, onClick = onOpenYandexRoute)
        }
        is ActiveRouteState.Active -> MapActiveRouteBar(
            route = r,
            compact = compactMode,
            onOpenYandexRoute = onOpenYandexRoute,
            onClearRoute = onClearRoute,
            modifier = modifier
        )
    }
}

@Composable
private fun YandexMapsActionPill(compact: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .heightIn(min = if (compact) 38.dp else 42.dp)
            .background(palette.accent, SHAPE_PILL_12)
            .shapeClickable(SHAPE_PILL_12) { onClick() }
            .padding(horizontal = if (compact) 9.dp else 12.dp, vertical = if (compact) 6.dp else 8.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText("Я.Карты ↗", color = palette.onAccent, fontSize = if (compact) 11.sp else 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun RouteClearPill(compact: Boolean, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    val minSize = if (compact) 38.dp else 42.dp
    Box(
        modifier = Modifier
            .heightIn(min = minSize)
            .widthIn(min = minSize)
            .background(palette.cardElevated, SHAPE_PILL_12)
            .border(1.dp, palette.cardBorder, SHAPE_PILL_12)
            .shapeClickable(SHAPE_PILL_12) { onClick() }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText("✕", color = palette.textHero, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

@Composable
private fun MapRouteLoadingPill(label: String, onClearRoute: () -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = modifier
            .background(palette.cardBg.copy(alpha = 0.92f), SHAPE_PILL_12)
            .border(1.dp, palette.accent.copy(alpha = 0.70f), SHAPE_PILL_12)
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
        RouteClearPill(compact = true, onClick = onClearRoute)
    }
}

@Composable
private fun MapRouteCompactStrip(route: ActiveRouteState.Active, onClearRoute: () -> Unit) {
    val palette = LocalLacettiPalette.current
    val distText = MapRouteOverlayRenderer.formatRouteDistanceRu(route.remainingDistMeters)
    val etaText = MapRouteOverlayRenderer.formatRouteEtaRu(route.remainingEtaSeconds)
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
            .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LacettiText(summary, color = palette.textHero, fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        RouteStatusTag(route.isOffRoute, route.isOfflineFallback)
        RouteClearPill(compact = true, onClick = onClearRoute)
    }
}

@Composable
private fun MapActiveRouteBar(
    route: ActiveRouteState.Active,
    compact: Boolean,
    onOpenYandexRoute: () -> Unit,
    onClearRoute: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val distText = MapRouteOverlayRenderer.formatRouteDistanceRu(route.remainingDistMeters)
    val etaText = MapRouteOverlayRenderer.formatRouteEtaRu(route.remainingEtaSeconds)
    val borderColor = if (route.isOffRoute) palette.warning else palette.accent.copy(alpha = 0.72f)
    val hasPrimaryMetric = distText.isNotEmpty() || etaText.isNotEmpty()
    Row(
        modifier = modifier
            .background(palette.cardBg.copy(alpha = 0.93f), SHAPE_BADGE_14)
            .border(1.dp, borderColor, SHAPE_BADGE_14)
            .padding(start = 10.dp, end = 5.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (hasPrimaryMetric) {
                    if (distText.isNotEmpty()) {
                        LacettiText(distText, color = palette.textHero, fontSize = if (compact) 12.5.sp else 13.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    }
                    if (etaText.isNotEmpty()) {
                        LacettiText(
                            text = if (distText.isNotEmpty()) "• $etaText" else etaText,
                            color = palette.accentText,
                            fontSize = if (compact) 11.5.sp else 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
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
                        LacettiText(route.label, color = palette.textSecondary, fontSize = 10.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    }
                }
            }
        }
        YandexMapsActionPill(compact = compact, onClick = onOpenYandexRoute)
        RouteClearPill(compact = compact, onClick = onClearRoute)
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
        LacettiText(tagText, color = fg, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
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
        if (dashboardActive) {
            telemetryFlow.map { t ->
                MapStatusDisplay(
                    hasFix = t.hasFix,
                    satellitesVisible = t.satellitesVisible,
                    satellitesUsed = t.satellitesUsed,
                    compass = TileCoordMath.headingToRussianCompass(t.bearingDeg)
                )
            }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialStatus = remember(telemetryFlow) {
        val t = telemetryFlow.value
        MapStatusDisplay(
            hasFix = t.hasFix,
            satellitesVisible = t.satellitesVisible,
            satellitesUsed = t.satellitesUsed,
            compass = TileCoordMath.headingToRussianCompass(t.bearingDeg)
        )
    }
    val mapStatus by statusFlow.collectAsStateWithLifecycle(initialValue = initialStatus)
    val gatedTileTierFlow = remember(tileStatusFlow, dashboardActive) {
        if (dashboardActive) tileStatusFlow.map { it.lastTier }.distinctUntilChanged() else emptyFlow()
    }
    val initialTileTier = remember(tileStatusFlow) { tileStatusFlow.value.lastTier }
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
        LacettiText(
            text = "$satText • ${mapStatus.compass} • ${lastTier.labelRu}",
            color = palette.textPrimary,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun MapSpeedBadgeLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    displayZoom: Int,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val dashboardActive = LocalDashboardActive.current
    val speedFlow = remember(telemetryFlow, dashboardActive) {
        if (dashboardActive) {
            telemetryFlow.map { t ->
                if (t.speedKmh.isFinite() && t.speedKmh >= 0.0) t.speedKmh.roundToInt().coerceIn(0, 300) else 0
            }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialSpeed = remember(telemetryFlow) {
        val s = telemetryFlow.value.speedKmh
        if (s.isFinite() && s >= 0.0) s.roundToInt().coerceIn(0, 300) else 0
    }
    val speedInt by speedFlow.collectAsStateWithLifecycle(initialValue = initialSpeed)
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
            fontWeight = FontWeight.ExtraBold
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
            modifier = Modifier.padding(bottom = 3.dp)
        )
    }
}

@Composable
private fun MapControlPill(
    label: String,
    highlighted: Boolean,
    sizeDp: Dp = 44.dp,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = Modifier
            .size(sizeDp)
            .background(if (highlighted) palette.accent else palette.cardBg.copy(alpha = 0.92f), SHAPE_PILL_12)
            .border(
                1.dp,
                if (highlighted) palette.accent else palette.cardBorder,
                SHAPE_PILL_12
            )
            .shapeClickable(SHAPE_PILL_12) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (highlighted) palette.onAccent else palette.textHero,
            fontSize = if (label.codePointCount(0, label.length) > 1) 11.sp else 18.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
