package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal val TRIP_CHIP_SHAPE = RoundedCornerShape(8.dp)
private val TRIP_BAR_SHAPE = RoundedCornerShape(4.dp)
private val MODES_FULL: List<Pair<TripCardMode, String>> = listOf(
    TripCardMode.TRIP to "Поездка",
    TripCardMode.SERVICE to "ТО",
    TripCardMode.ODOMETER to "Одометр"
)
private val MODES_NARROW: List<Pair<TripCardMode, String>> = listOf(
    TripCardMode.TRIP to "Поездка",
    TripCardMode.SERVICE to "ТО",
    TripCardMode.ODOMETER to "Одо"
)

@Immutable
private data class ObdActionChipSlice(
    val hasLiveReadings: Boolean,
    val isAlerting: Boolean,
    val label: String
)

private fun ObdLiveState.toActionChipSlice(ultraNarrow: Boolean): ObdActionChipSlice = ObdActionChipSlice(
    hasLiveReadings = hasLiveReadings,
    isAlerting = isAlerting,
    label = when {
        hasLiveReadings -> formatCompact(ultraNarrow)
        ultraNarrow -> "OBD"
        else -> "OBD ↗"
    }
)

@Immutable
internal data class TripCardTier(
    val compact: Boolean = false,
    val veryCompact: Boolean = false,
    val canShowObdStrip: Boolean = false,
    val largeObdStrip: Boolean = false,
    val showModePills: Boolean = false,
    val narrowTitle: Boolean = false,
    val narrowOdo: Boolean = false,
    val ultraNarrow: Boolean = false,
    val narrowAlertStrip: Boolean = false,
    val narrowHeaderWithLiveObd: Boolean = false,
    val obdWidthBucket: Int = 3
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): TripCardTier = TripCardTier(
            compact = hDp < 115f || wDp < 250f,
            veryCompact = hDp < 95f,
            canShowObdStrip = hDp >= 118f,
            largeObdStrip = hDp >= 136f && wDp >= 250f,
            showModePills = hDp >= 118f && wDp >= 205f,
            narrowTitle = wDp < 230f,
            narrowOdo = wDp < 245f,
            ultraNarrow = wDp < 215f,
            narrowAlertStrip = wDp < 250f,
            narrowHeaderWithLiveObd = wDp < 260f,
            obdWidthBucket = when {
                wDp < 155f -> 0
                wDp < 215f -> 1
                wDp < 265f -> 2
                else -> 3
            }
        )
    }
}

@Composable
internal fun ObdActionChipLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    veryCompact: Boolean,
    ultraNarrow: Boolean,
    compact: Boolean,
    onOpenCarScanner: () -> Unit,
    onConfigureObdStrip: () -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val sliceFlow = remember(obdFlow, ultraNarrow, dashboardActive) {
        if (dashboardActive) {
            obdFlow.map { it.toActionChipSlice(ultraNarrow) }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialSlice = remember(obdFlow, ultraNarrow, dashboardActive) {
        obdFlow.value.toActionChipSlice(ultraNarrow)
    }
    val slice by sliceFlow.collectAsStateWithLifecycle(initialValue = initialSlice)
    val hasData = slice.hasLiveReadings
    val abnormal = slice.isAlerting
    val label = slice.label
    val hPad = when {
        ultraNarrow || veryCompact -> 7.dp
        compact -> 8.dp
        else -> 9.dp
    }
    val vPad = when {
        veryCompact -> 3.dp
        compact -> 4.dp
        else -> 5.dp
    }
    val minH = when {
        veryCompact -> 24.dp
        compact -> 28.dp
        else -> 34.dp
    }
    Box(
        modifier = Modifier
            .heightIn(min = minH)
            .background(if (abnormal) palette.danger else palette.accent, TRIP_CHIP_SHAPE)
            .shapeClickable(
                shape = TRIP_CHIP_SHAPE,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigureObdStrip()
                },
                onClick = onOpenCarScanner
            )
            .padding(horizontal = hPad, vertical = vPad),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (abnormal) palette.onDanger else palette.onAccent,
            fontSize = when {
                hasData && (ultraNarrow || veryCompact) -> 11.sp
                hasData -> 12.5.sp
                else -> 10.sp
            },
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun TripCurrentMetricsBody(
    display: TripDisplay,
    maintenanceConfig: MaintenanceConfig,
    tripCells: List<TripCellKind>,
    obdFlow: StateFlow<ObdLiveState>,
    tier: TripCardTier,
    valueSp: TextUnit,
    labelSp: TextUnit,
    onCycleMode: () -> Unit,
    onConfigureCell: (Int) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val safeCells = remember(tripCells) {
        if (tripCells.size == WidgetPrefs.TRIP_CELL_COUNT) tripCells else WidgetPrefs.DEFAULT_TRIP_CELLS
    }
    // Subscribe to obdFlow inside Trip cells ONLY when at least one cell demands an OBD metric
    val needsObd = remember(safeCells) { safeCells.any { it.requiresObd } }
    val gatedObdFlow = remember(obdFlow, needsObd, dashboardActive) {
        if (needsObd && dashboardActive) obdFlow else emptyFlow()
    }
    val initialObd = remember(obdFlow, needsObd, dashboardActive) {
        if (needsObd) obdFlow.value else null
    }
    val obd by gatedObdFlow.collectAsStateWithLifecycle(initialValue = initialObd)

    val cell0 = formatTripCell(safeCells[0], display, maintenanceConfig, obd, palette, tier.ultraNarrow)
    val cell1 = formatTripCell(safeCells[1], display, maintenanceConfig, obd, palette, tier.ultraNarrow)
    val cell2 = formatTripCell(safeCells[2], display, maintenanceConfig, obd, palette, tier.ultraNarrow)
    fun cellClickMod(index: Int, base: Modifier): Modifier = base.shapeClickable(
        shape = TRIP_CHIP_SHAPE,
        onLongClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onConfigureCell(index)
        },
        onClick = onCycleMode
    )

    if (tier.ultraNarrow) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (idx in 0..1) {
                    val cell = if (idx == 0) cell0 else cell1
                    val txt = if (cell.value.length > 7) cell.compactValue else cell.value
                    TripMetricCell(cell.label, txt, valueSp, labelSp, cellClickMod(idx, Modifier.weight(1f)), cell.valueColor)
                }
            }
            Row(
                modifier = cellClickMod(2, Modifier.fillMaxWidth()),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText(
                    text = cell2.label,
                    color = palette.textSecondary,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).padding(end = 4.dp)
                )
                LacettiText(
                    text = cell2.value,
                    color = cell2.valueColor,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    } else {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (idx in 0..2) {
                val cell = when (idx) {
                    0 -> cell0
                    1 -> cell1
                    else -> cell2
                }
                val useCompact = tier.narrowTitle && cell.value.length > 7
                val displayVal = if (useCompact) cell.compactValue else cell.value
                val cellSp = if (useCompact && valueSp.value > 15f) 14.5.sp else valueSp
                val cellWeight = if (safeCells[idx] == TripCellKind.ODOMETER && tier.narrowTitle) 1.2f else 1f
                TripMetricCell(cell.label, displayVal, cellSp, labelSp, cellClickMod(idx, Modifier.weight(cellWeight)), cell.valueColor)
            }
        }
    }
}

@Composable
internal fun ServiceOilMetricsBody(
    display: TripDisplay,
    config: MaintenanceConfig,
    tier: TripCardTier,
    valueSp: TextUnit,
    labelSp: TextUnit
) {
    val palette = LocalLacettiPalette.current
    val gpsKm = display.lifetimeGpsTenthsKm / 10.0
    val engineSec = display.lifetimeEngineMins * 60L
    val status = MaintenanceTracker.computeStatus(
        config = config,
        gpsAccumulatedKm = gpsKm,
        totalEngineSeconds = engineSec
    )
    val dashboardActive = LocalDashboardActive.current
    val clockTickFlow = LocalClockTickFlow.current
    val epochDayFlow = remember(clockTickFlow, dashboardActive) {
        if (dashboardActive && clockTickFlow != null) {
            clockTickFlow.map { tick ->
                val zone = runCatching { ZoneId.of(tick.zoneId) }.getOrElse { ZoneId.systemDefault() }
                Instant.ofEpochSecond(tick.minuteEpoch * 60L).atZone(zone).toLocalDate().toEpochDay()
            }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialEpochDay = remember(clockTickFlow, dashboardActive) {
        val tick = clockTickFlow?.value
        if (tick != null) {
            val zone = runCatching { ZoneId.of(tick.zoneId) }.getOrElse { ZoneId.systemDefault() }
            Instant.ofEpochSecond(tick.minuteEpoch * 60L).atZone(zone).toLocalDate().toEpochDay()
        } else {
            LocalDate.now().toEpochDay()
        }
    }
    val todayEpochDay by epochDayFlow.collectAsStateWithLifecycle(initialValue = initialEpochDay)
    val secondaryAlert = remember(config, display.lifetimeGpsTenthsKm, display.lifetimeEngineMins, todayEpochDay) {
        val items = ServiceSchedule.computeItems(config, gpsKm, engineSec)
        val worstSecondary = items
            .asSequence()
            .filter { it.kind != MaintenanceItemKind.OIL && it.alertLevel != ServiceAlertLevel.OK }
            .maxByOrNull { if (it.alertLevel == ServiceAlertLevel.OVERDUE) 2 else 1 }
        val osago = ServiceSchedule.evaluateOsago(config.osagoExpiryEpochDay, todayEpochDay)
            ?.takeIf { it.alertLevel != ServiceAlertLevel.OK }
        when {
            worstSecondary?.alertLevel == ServiceAlertLevel.OVERDUE ->
                "⚠ ${worstSecondary.kind.shortRu}" to ServiceAlertLevel.OVERDUE
            osago?.alertLevel == ServiceAlertLevel.OVERDUE ->
                "⚠ ОСАГО" to ServiceAlertLevel.OVERDUE
            worstSecondary != null ->
                "⚠ ${worstSecondary.kind.shortRu}" to ServiceAlertLevel.WARNING
            osago != null ->
                "⚠ ОСАГО ${osago.daysRemaining}д" to ServiceAlertLevel.WARNING
            else -> null
        }
    }
    val barColor = when (status.alertLevel) {
        ServiceAlertLevel.OVERDUE -> palette.danger
        ServiceAlertLevel.WARNING -> palette.warning
        ServiceAlertLevel.OK -> palette.accent
    }
    val doneKm = MaintenanceTracker.formatKmInteger(status.serviceDoneKm)
    val intKm = MaintenanceTracker.formatKmInteger(status.serviceIntervalKm.toDouble())
    val doneHours = status.serviceDoneHours.roundToInt()

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (tier.veryCompact) 3.dp else 5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TripMetricCell(
                label = if (tier.narrowTitle) "Масло ($intKm)" else "Масло (из $intKm)",
                value = "$doneKm км",
                valueSp = valueSp,
                labelSp = labelSp,
                modifier = Modifier.weight(1.2f),
                valueColor = if (status.alertLevel == ServiceAlertLevel.OVERDUE) palette.danger else palette.textHero
            )
            TripMetricCell(
                label = if (tier.narrowTitle) "Моточасы" else "Моточасы (${status.serviceIntervalHours}ч)",
                value = "$doneHours ч",
                valueSp = valueSp,
                labelSp = labelSp,
                modifier = Modifier.weight(0.8f)
            )
        }
        // Zero-FBO rounded progress bar + optional compact secondary/ОСАГО warning chip inline
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(6.dp)
                    .background(palette.cardBorder, TRIP_BAR_SHAPE)
            ) {
                val fillFrac = status.progressFraction.coerceIn(0.03f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fillFrac)
                        .height(6.dp)
                        .background(barColor, TRIP_BAR_SHAPE)
                )
            }
            if (secondaryAlert != null && !tier.veryCompact) {
                val (badgeText, badgeLevel) = secondaryAlert
                val badgeBg = when {
                    badgeLevel == ServiceAlertLevel.OVERDUE -> palette.danger
                    palette.isNight -> palette.warning.copy(alpha = 0.22f)
                    else -> Color(0xFF92400E)
                }
                val badgeFg = when {
                    badgeLevel == ServiceAlertLevel.OVERDUE -> palette.onDanger
                    palette.isNight -> palette.warning
                    else -> Color.White
                }
                Box(
                    modifier = Modifier
                        .background(badgeBg, TRIP_CHIP_SHAPE)
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                ) {
                    LacettiText(
                        text = badgeText,
                        color = badgeFg,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
internal fun OdometerMetricsBody(
    display: TripDisplay,
    config: MaintenanceConfig,
    tier: TripCardTier,
    valueSp: TextUnit,
    labelSp: TextUnit
) {
    val palette = LocalLacettiPalette.current
    val status = MaintenanceTracker.computeStatus(
        config = config,
        gpsAccumulatedKm = display.lifetimeGpsTenthsKm / 10.0,
        totalEngineSeconds = display.lifetimeEngineMins * 60L
    )
    val odoStr = MaintenanceTracker.formatKmInteger(status.totalOdometerKm)
    val odoValue = if (tier.ultraNarrow) odoStr else "$odoStr км"
    val remStr = when {
        status.serviceRemainingKm <= 0.0 -> "ТО!"
        tier.ultraNarrow -> MaintenanceTracker.formatKmInteger(status.serviceRemainingKm)
        else -> "${MaintenanceTracker.formatKmInteger(status.serviceRemainingKm)} км"
    }
    val totalHours = display.lifetimeEngineMins / 60

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        TripMetricCell("Одометр", odoValue, valueSp, labelSp, modifier = Modifier.weight(1.15f))
        TripMetricCell(
            label = "До ТО",
            value = remStr,
            valueSp = valueSp,
            labelSp = labelSp,
            modifier = Modifier.weight(1f),
            valueColor = when (status.alertLevel) {
                ServiceAlertLevel.OVERDUE -> palette.danger
                ServiceAlertLevel.WARNING -> palette.warning
                ServiceAlertLevel.OK -> palette.textHero
            }
        )
        if (!tier.narrowOdo) {
            TripMetricCell("Всего мч", "$totalHours ч", valueSp, labelSp, modifier = Modifier.weight(0.85f))
        }
    }
}

@Composable
internal fun TripModeSelectorRow(
    activeMode: TripCardMode,
    narrow: Boolean,
    onSelectMode: (TripCardMode) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val modes = if (narrow) MODES_NARROW else MODES_FULL
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        for ((tabMode, label) in modes) {
            val active = activeMode == tabMode
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 32.dp)
                    .background(if (active) palette.accent else palette.cardElevated, TRIP_CHIP_SHAPE)
                    .border(1.dp, if (active) palette.accent else palette.cardBorder, TRIP_CHIP_SHAPE)
                    .shapeClickable(TRIP_CHIP_SHAPE) { onSelectMode(tabMode) }
                    .padding(vertical = 5.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(
                    text = label,
                    color = if (active) palette.onAccent else palette.textSecondary,
                    fontSize = 10.sp,
                    fontWeight = if (active) FontWeight.ExtraBold else FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun TripMetricCell(
    label: String,
    value: String,
    valueSp: TextUnit,
    labelSp: TextUnit,
    modifier: Modifier = Modifier,
    valueColor: Color = LocalLacettiPalette.current.textHero
) {
    val palette = LocalLacettiPalette.current
    Column(modifier = modifier) {
        LacettiText(
            text = value,
            color = valueColor,
            fontSize = valueSp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        LacettiText(
            text = label,
            color = palette.textSecondary,
            fontSize = labelSp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
