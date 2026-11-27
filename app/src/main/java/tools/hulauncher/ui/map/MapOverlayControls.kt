package tools.hulauncher.ui.map

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NavHudBanner
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.roundToInt

private val SHAPE_PILL_12 = RoundedCornerShape(12.dp)
private val SHAPE_BADGE_14 = RoundedCornerShape(14.dp)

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
            modifier = modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp, top = 46.dp),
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
    tileStatusFlow: StateFlow<TileEngineStatus>,
    onOpenYandexMaps: () -> Unit,
    modifier: Modifier = Modifier
) {
    val navInstruction by navFlow.collectAsStateWithLifecycle()
    val activeNav = navInstruction
    if (activeNav != null) {
        NavHudBanner(
            instruction = activeNav,
            onClick = onOpenYandexMaps,
            modifier = modifier
        )
    } else {
        val palette = LocalLacettiPalette.current
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            MapStatusPillLeaf(
                telemetryFlow = telemetryFlow,
                tileStatusFlow = tileStatusFlow,
                modifier = Modifier.weight(1f, fill = false)
            )

            Spacer(Modifier.width(6.dp))

            Box(
                modifier = Modifier
                    .background(palette.accent, SHAPE_PILL_12)
                    .shapeClickable(SHAPE_PILL_12) { onOpenYandexMaps() }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                LacettiText(
                    text = "Я.Карты ↗",
                    color = palette.onAccent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun MapStatusPillLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    tileStatusFlow: StateFlow<TileEngineStatus>,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val statusFlow = remember(telemetryFlow) {
        telemetryFlow.map { t ->
            MapStatusDisplay(
                hasFix = t.hasFix,
                satellitesVisible = t.satellitesVisible,
                satellitesUsed = t.satellitesUsed,
                compass = TileCoordMath.headingToRussianCompass(t.bearingDeg)
            )
        }.distinctUntilChanged()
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
    val tileStatus by tileStatusFlow.collectAsStateWithLifecycle()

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
            text = "$satText • ${mapStatus.compass} • ${tileStatus.lastTier.labelRu}",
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
    val speedFlow = remember(telemetryFlow) {
        telemetryFlow.map { it.speedKmh.roundToInt().coerceIn(0, 240) }.distinctUntilChanged()
    }
    val initialSpeed = remember(telemetryFlow) {
        telemetryFlow.value.speedKmh.roundToInt().coerceIn(0, 240)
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
