package tools.hulauncher.ui.map

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.CompactTouchHitbox
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.readInitialSlice
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal val MAP_OVERLAY_PILL_12 = RoundedCornerShape(12.dp)
internal val MAP_OVERLAY_TAG_6 = RoundedCornerShape(6.dp)

internal fun Modifier.consumeOverlayTaps(): Modifier = pointerInput(Unit) {
    detectTapGestures {}
}

@Immutable
internal data class MapStatusDisplay(
    val hasFix: Boolean,
    val satellitesVisible: Int,
    val satellitesUsed: Int,
    val compass: String
)

internal fun TelemetryState.toMapStatusDisplay(): MapStatusDisplay = MapStatusDisplay(
    hasFix = hasFix,
    satellitesVisible = satellitesVisible,
    satellitesUsed = satellitesUsed,
    compass = TileCoordMath.headingToRussianCompass(bearingDeg)
)

@Immutable
internal sealed interface RouteHeaderSlice {
    data object Idle : RouteHeaderSlice
    data class Loading(val label: String) : RouteHeaderSlice
    data class Active(
        val label: String,
        val distText: String,
        val etaText: String,
        val isOffRoute: Boolean,
        val isOfflineFallback: Boolean,
        val remainingEtaSeconds: Int = 0
    ) : RouteHeaderSlice
}

internal fun ActiveRouteState.toHeaderSlice(): RouteHeaderSlice = when (this) {
    ActiveRouteState.Idle -> RouteHeaderSlice.Idle
    is ActiveRouteState.Loading -> RouteHeaderSlice.Loading(label)
    is ActiveRouteState.Active -> RouteHeaderSlice.Active(
        label = label,
        distText = MapRouteOverlayRenderer.formatRouteDistanceRu(remainingDistMeters),
        etaText = MapRouteOverlayRenderer.formatRouteEtaRu(remainingEtaSeconds),
        isOffRoute = isOffRoute,
        isOfflineFallback = isOfflineFallback,
        remainingEtaSeconds = remainingEtaSeconds
    )
}

/**
 * Pure-JVM wall-clock arrival time formatter (`→ HH:MM`, Locale.ROOT) handling midnight rollover,
 * >24h routes, and invalid/<=0 ETA safely (FEAT-QW-04).
 */
internal fun formatRouteArrivalClockRu(
    remainingEtaSeconds: Int,
    nowMinuteEpoch: Long,
    zoneId: ZoneId = ZoneId.systemDefault()
): String {
    if (remainingEtaSeconds <= 0) return ""
    val etaMin = ((remainingEtaSeconds.toLong() + 30L) / 60L).coerceIn(1L, 525_600L)
    return runCatching {
        val zoned = Instant.ofEpochSecond((nowMinuteEpoch + etaMin) * 60L).atZone(zoneId)
        String.format(Locale.ROOT, "→ %02d:%02d", zoned.hour, zoned.minute)
    }.getOrDefault("")
}

@Composable
internal fun HomeRouteActionPill(
    compact: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val minSize = if (compact) 44.dp else 48.dp
    Row(
        modifier = modifier
            .heightIn(min = minSize)
            .widthIn(min = minSize)
            .background(palette.cardElevated.copy(alpha = 0.94f), MAP_OVERLAY_PILL_12)
            .border(1.dp, palette.interactiveControlBorder, MAP_OVERLAY_PILL_12)
            .shapeClickable(MAP_OVERLAY_PILL_12, role = Role.Button, contentDescription = "Маршрут домой") { onClick() }
            .padding(horizontal = if (compact) 8.dp else 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CockpitVectorIcon(icon = CockpitIcon.HOME_HOUSE, tint = palette.accentText, size = 15.dp, strokeWidth = 1.8.dp)
        if (!compact) {
            LacettiText("Дом", color = palette.textHero, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
internal fun RouteUndoPill(compact: Boolean, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = Modifier
            .heightIn(min = if (compact) 44.dp else 48.dp)
            .background(palette.accentSoft, MAP_OVERLAY_PILL_12)
            .border(1.5.dp, palette.accent, MAP_OVERLAY_PILL_12)
            .shapeClickable(MAP_OVERLAY_PILL_12, contentDescription = "Вернуть сброшенный маршрут") { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText("Вернуть", color = palette.accentText, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

@Composable
internal fun MapRouteLoadingPill(label: String, compact: Boolean, onClearRoute: () -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = modifier
            .background(palette.cardBg.copy(alpha = 0.92f), MAP_OVERLAY_PILL_12)
            .border(1.dp, palette.accent.copy(alpha = 0.70f), MAP_OVERLAY_PILL_12)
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
internal fun MapRouteCompactStrip(route: RouteHeaderSlice.Active, compact: Boolean, onClearRoute: () -> Unit) {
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
            .background(palette.cardBg.copy(alpha = 0.92f), MAP_OVERLAY_PILL_12)
            .border(1.dp, if (route.isOffRoute) palette.warning else palette.cardBorder, MAP_OVERLAY_PILL_12)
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
internal fun RouteStatusTag(isOffRoute: Boolean, isOfflineFallback: Boolean) {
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
            .background(bg, MAP_OVERLAY_TAG_6)
            .border(1.dp, fg.copy(alpha = 0.45f), MAP_OVERLAY_TAG_6)
            .padding(horizontal = 5.dp, vertical = 1.dp)
    ) {
        LacettiText(tagText, color = fg, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

@Composable
internal fun MapStatusPillLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    tileStatusFlow: StateFlow<TileEngineStatus>,
    modifier: Modifier = Modifier,
    onOpenHealthDiagnostics: (() -> Unit)? = null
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

    val pillContent: @Composable (Modifier) -> Unit = { indMod ->
        Row(
            modifier = Modifier
                .background(palette.cardBg.copy(alpha = 0.88f), MAP_OVERLAY_PILL_12)
                .border(
                    1.dp,
                    if (onOpenHealthDiagnostics != null) palette.interactiveControlBorder else palette.cardBorder,
                    MAP_OVERLAY_PILL_12
                )
                .then(indMod)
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
    if (onOpenHealthDiagnostics != null) {
        CompactTouchHitbox(
            shape = MAP_OVERLAY_PILL_12,
            role = Role.Button,
            contentDescription = "Открыть диагностику 6 подсистем",
            modifier = modifier,
            onClick = onOpenHealthDiagnostics,
            content = pillContent
        )
    } else {
        Box(modifier = modifier) { pillContent(Modifier) }
    }
}
