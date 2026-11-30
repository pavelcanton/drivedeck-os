package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SafetyUiState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette

private val TRIP_CARD_SHAPE = RoundedCornerShape(22.dp)
private val TRIP_OBD_STRIP_SHAPE = RoundedCornerShape(11.dp)

internal typealias TripObdStripSlice = ObdMetricsSlice

internal fun shouldRenderTripObdStrip(obdSlice: TripObdStripSlice): Boolean =
    obdSlice.hasLiveReadings || obdSlice.isAlerting

/**
 * Adaptive Trip, Oil/Service (km + moto-hours + secondary/ОСАГО alerts), and Lifetime Odometer
 * widget with customizable 3 Trip cells and a customizable 2-slot live OBD BLE strip.
 * Zero `StateFlow.value` in `@Composable`, fixed-width bordered `Сброс` chip preventing reflow,
 * and opaque `onDanger` contrast on alerting OBD strip.
 */
@Composable
fun TripComputerWidget(
    telemetryFlow: StateFlow<TelemetryState>,
    obdFlow: StateFlow<ObdLiveState>,
    mode: TripCardMode,
    maintenanceConfig: MaintenanceConfig,
    onCycleMode: () -> Unit,
    onResetTrip: () -> Unit,
    onMarkOilChanged: () -> Unit,
    onOpenCarScanner: () -> Unit,
    modifier: Modifier = Modifier,
    onSelectMode: (TripCardMode) -> Unit = { onCycleMode() },
    tripCells: List<TripCellKind> = WidgetPrefs.DEFAULT_TRIP_CELLS,
    obdStripSlots: List<ObdMetricKind> = WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS,
    onConfigureTrip: (Int) -> Unit = {},
    onConfigureObdStrip: (Int) -> Unit = {},
    initialSize: WidgetSize? = null,
    safetyFlow: StateFlow<SafetyUiState>? = null
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    var tier by remember { mutableStateOf(TripCardTier.seedForSize(initialSize)) }
    var resetHint by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(resetHint) {
        if (resetHint != null) {
            delay(1_400L)
            resetHint = null
        }
    }

    val displayFlow = remember(telemetryFlow, dashboardActive) {
        if (dashboardActive) telemetryFlow.map(TelemetryState::toTripDisplay).distinctUntilChanged() else emptyFlow()
    }
    val initialDisplay = remember(telemetryFlow, dashboardActive) {
        readInitialSlice(telemetryFlow, TelemetryState::toTripDisplay)
    }
    val display by displayFlow.collectAsStateWithLifecycle(initialValue = initialDisplay)

    val hasLiveObdFlow = remember(obdFlow, dashboardActive) {
        if (dashboardActive) obdFlow.map { it.hasLiveReadings || it.isAlerting }.distinctUntilChanged() else emptyFlow()
    }
    val initialHasLiveObd = remember(obdFlow, dashboardActive) {
        readInitialSlice(obdFlow) { it.hasLiveReadings || it.isAlerting }
    }
    val hasLiveObd by hasLiveObdFlow.collectAsStateWithLifecycle(initialValue = initialHasLiveObd)

    GlassCard(
        modifier = modifier
            .shapeClickable(
                shape = TRIP_CARD_SHAPE,
                role = Role.Button,
                contentDescription = "Бортовой компьютер: ${mode.shortRu}, нажать для смены режима",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigureTrip(0)
                },
                onClick = onCycleMode
            )
            .onSizeChanged { sz ->
                if (sz.width > 0 && sz.height > 0) {
                    val next = TripCardTier.fromDp(sz.width / density, sz.height / density)
                    if (next != tier) tier = next
                }
            }
    ) {
        val showMidObdStrip = hasLiveObd && tier.canShowObdStrip
        val showModeBar = tier.showModePills && !showMidObdStrip
        val pad = when {
            tier.ultraNarrow || tier.veryCompact -> 7.dp
            showMidObdStrip && !tier.largeObdStrip -> 8.dp
            tier.compact -> 9.dp
            showMidObdStrip -> 11.dp
            else -> 13.dp
        }
        val valueSp = when {
            tier.ultraNarrow -> 14.5.sp
            tier.veryCompact -> 16.sp
            showMidObdStrip && !tier.largeObdStrip -> 16.sp
            tier.compact -> 19.sp
            showMidObdStrip -> 19.5.sp
            else -> 22.sp
        }
        val labelSp = if (tier.ultraNarrow || tier.veryCompact) 10.5.sp else 11.sp
        val chipVPad = when {
            tier.veryCompact -> 3.dp
            tier.compact -> 4.dp
            else -> 5.dp
        }
        val chipHPad = when {
            tier.ultraNarrow -> 6.dp
            tier.compact -> 8.dp
            else -> 9.dp
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val title = when {
                    mode == TripCardMode.TRIP && !tier.narrowTitle -> "ПОЕЗДКА"
                    else -> mode.shortRu
                }
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(end = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LacettiText(
                        text = title,
                        color = palette.accentText,
                        fontSize = if (tier.ultraNarrow || tier.veryCompact) 10.5.sp else 11.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.4.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    CockpitVectorIcon(icon = CockpitIcon.CARET_DOWN, tint = palette.accentText, size = 10.dp, strokeWidth = 1.7.dp)
                }
                Spacer(Modifier.width(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val headerChipMinH = when {
                        tier.veryCompact -> 26.dp
                        tier.compact -> 32.dp
                        else -> CockpitMetrics.WIDGET_CHIP_MIN_DP
                    }
                    if (mode == TripCardMode.TRIP || mode == TripCardMode.SERVICE) {
                        val isService = mode == TripCardMode.SERVICE
                        val hint = resetHint
                        val isDoneHint = hint == "DONE_OIL" || hint == "DONE_TRIP"
                        val resetText = when (hint) {
                            "DONE_OIL" -> "ТО"
                            "DONE_TRIP" -> "Сброс"
                            null -> when {
                                tier.ultraNarrow -> ""
                                isService -> "ТО"
                                else -> "Сброс"
                            }
                            else -> hint
                        }
                        val resetFg = if (isDoneHint) palette.success else palette.textSecondary
                        CompactTouchHitbox(
                            shape = TRIP_CHIP_SHAPE,
                            role = Role.Button,
                            contentDescription = if (isService) "Удерживайте для сброса ТО масла" else "Удерживайте для сброса поездки",
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (isService) {
                                    onMarkOilChanged()
                                    resetHint = "DONE_OIL"
                                } else {
                                    onResetTrip()
                                    resetHint = "DONE_TRIP"
                                }
                            },
                            onClick = { resetHint = "Удерж." }
                        ) { indMod ->
                            Row(
                                modifier = Modifier
                                    .heightIn(min = headerChipMinH)
                                    .widthIn(min = if (tier.ultraNarrow) 34.dp else 56.dp)
                                    .background(palette.cardElevated, TRIP_CHIP_SHAPE)
                                    .border(1.dp, palette.cardBorder, TRIP_CHIP_SHAPE)
                                    .then(indMod)
                                    .padding(horizontal = chipHPad, vertical = chipVPad),
                                horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (isDoneHint) {
                                    CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = resetFg, size = 11.dp, strokeWidth = 1.8.dp)
                                } else if (hint == null && (tier.ultraNarrow || isService)) {
                                    CockpitVectorIcon(icon = CockpitIcon.REFRESH, tint = resetFg, size = 11.dp, strokeWidth = 1.7.dp)
                                }
                                if (resetText.isNotEmpty()) {
                                    LacettiText(
                                        text = resetText,
                                        color = resetFg,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                    val hideGearForLiveChip = !showMidObdStrip && hasLiveObd && tier.narrowHeaderWithLiveObd
                    if (!tier.ultraNarrow && !hideGearForLiveChip) {
                        TripGearChipLeaf(
                            safetyFlow = safetyFlow,
                            minH = headerChipMinH,
                            minW = if (tier.compact) 32.dp else CockpitMetrics.WIDGET_CHIP_MIN_DP,
                            chipVPad = chipVPad,
                            onConfigure = { onConfigureTrip(0) }
                        )
                    }
                    if (!showMidObdStrip) {
                        ObdActionChipLeaf(
                            obdFlow = obdFlow,
                            veryCompact = tier.veryCompact,
                            ultraNarrow = tier.ultraNarrow,
                            compact = tier.compact,
                            onOpenCarScanner = onOpenCarScanner,
                            onConfigureObdStrip = { onConfigureObdStrip(0) }
                        )
                    }
                }
            }

            if (showMidObdStrip) {
                ObdLiveStripLeaf(
                    obdFlow = obdFlow,
                    display = display,
                    maintenanceConfig = maintenanceConfig,
                    stripSlots = obdStripSlots,
                    tier = tier,
                    onOpenCarScanner = onOpenCarScanner,
                    onConfigureStrip = onConfigureObdStrip
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                when (mode) {
                    TripCardMode.TRIP -> TripCurrentMetricsBody(
                        display = display,
                        maintenanceConfig = maintenanceConfig,
                        tripCells = tripCells,
                        obdFlow = obdFlow,
                        tier = tier,
                        valueSp = valueSp,
                        labelSp = labelSp,
                        onCycleMode = onCycleMode,
                        onConfigureCell = onConfigureTrip
                    )
                    TripCardMode.SERVICE -> ServiceOilMetricsBody(display, maintenanceConfig, tier, valueSp, labelSp)
                    TripCardMode.ODOMETER -> OdometerMetricsBody(display, maintenanceConfig, tier, valueSp, labelSp)
                }
            }

            if (showModeBar) {
                TripModeSelectorRow(
                    activeMode = mode,
                    narrow = tier.narrowTitle,
                    onSelectMode = onSelectMode
                )
            }
        }
    }
}

@Composable
private fun TripGearChipLeaf(
    safetyFlow: StateFlow<SafetyUiState>?,
    minH: androidx.compose.ui.unit.Dp,
    minW: androidx.compose.ui.unit.Dp,
    chipVPad: androidx.compose.ui.unit.Dp,
    onConfigure: () -> Unit
) {
    if (rememberDriveLockActive(safetyFlow)) return
    val palette = LocalLacettiPalette.current
    CompactTouchHitbox(
        shape = TRIP_CHIP_SHAPE,
        role = Role.Button,
        contentDescription = "Настроить бортовой компьютер",
        onClick = onConfigure
    ) { indMod ->
        Box(
            modifier = Modifier
                .heightIn(min = minH)
                .widthIn(min = minW)
                .background(palette.cardElevated, TRIP_CHIP_SHAPE)
                .border(1.dp, palette.cardBorder, TRIP_CHIP_SHAPE)
                .then(indMod)
                .padding(horizontal = 7.dp, vertical = chipVPad),
            contentAlignment = Alignment.Center
        ) {
            CockpitVectorIcon(icon = CockpitIcon.GEAR, tint = palette.textSecondary, size = 13.dp)
        }
    }
}

@Composable
private fun ObdLiveStripLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    display: TripDisplay,
    maintenanceConfig: MaintenanceConfig,
    stripSlots: List<ObdMetricKind>,
    tier: TripCardTier,
    onOpenCarScanner: () -> Unit,
    onConfigureStrip: (Int) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val safeSlots = remember(stripSlots) {
        if (stripSlots.size == WidgetPrefs.TRIP_OBD_STRIP_SLOT_COUNT) stripSlots else WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS
    }
    val gatedObdFlow = remember(obdFlow, safeSlots, dashboardActive) {
        if (dashboardActive) {
            obdFlow.map { it.toMetricsSlice(safeSlots, includeHeader = false) }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialObdSlice = remember(obdFlow, safeSlots, dashboardActive) {
        readInitialSlice(obdFlow) { it.toMetricsSlice(safeSlots, includeHeader = false) }
    }
    val obdSlice by gatedObdFlow.collectAsStateWithLifecycle(initialValue = initialObdSlice)
    if (!shouldRenderTripObdStrip(obdSlice)) return
    val obd = remember(obdSlice) { obdSlice.toProjectedObdState() }

    val needsTelemetry = remember(safeSlots) { safeSlots.any { !it.requiresObd } }
    val stripTelemetry = remember(display, needsTelemetry) {
        if (needsTelemetry) {
            TelemetryState(
                trip = TripSnapshot(distanceKm = display.distTenths / 10.0),
                lifetimeGpsKm = display.lifetimeGpsTenthsKm / 10.0,
                lifetimeEngineSec = display.lifetimeEngineMins * 60L
            )
        } else {
            null
        }
    }

    val left = formatObdMetric(
        safeSlots[0], obd, stripTelemetry, maintenanceConfig, palette,
        hasLiveOverride = obdSlice.hasLiveReadings,
        isBatteryAlertingOverride = obdSlice.isBatteryAlerting,
        isEngineRunningOverride = obdSlice.isEngineRunning
    )
    val right = formatObdMetric(
        safeSlots[1], obd, stripTelemetry, maintenanceConfig, palette,
        hasLiveOverride = obdSlice.hasLiveReadings,
        isBatteryAlertingOverride = obdSlice.isBatteryAlerting,
        isEngineRunningOverride = obdSlice.isEngineRunning
    )

    val abnormal = obdSlice.isAlerting || left.isAlerting || right.isAlerting
    val bgColor = if (abnormal) palette.danger else palette.cardElevated
    val borderColor = if (abnormal) palette.danger else palette.accent.copy(alpha = 0.50f)
    // 100% opaque onDanger guarantees >= 5.62:1 Day / >= 7.0:1 Night WCAG AA+ on alerting strips
    val labelColor = if (abnormal) palette.onDanger else palette.textSecondary
    val leftValColor = if (abnormal) palette.onDanger else left.valueColor
    val rightValColor = if (abnormal) palette.onDanger else right.valueColor
    val dividerColor = if (abnormal) palette.onDanger else palette.cardBorder
    val metricSp = when (tier.obdWidthBucket) {
        0 -> 13.sp
        1 -> 15.sp
        2 -> 17.5.sp
        else -> 21.sp
    }
    val showPerHalfWarn = !tier.narrowAlertStrip

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor, TRIP_OBD_STRIP_SHAPE)
            .border(1.dp, borderColor, TRIP_OBD_STRIP_SHAPE)
            .shapeClickable(
                shape = TRIP_OBD_STRIP_SHAPE,
                role = Role.Button,
                contentDescription = "OBD полоса, открыть Car Scanner",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigureStrip(0)
                },
                onClick = onOpenCarScanner
            )
            .padding(
                horizontal = if (tier.ultraNarrow) 6.dp else 8.dp,
                vertical = if (tier.largeObdStrip) 6.dp else 4.dp
            ),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (tier.ultraNarrow) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                LacettiText(left.compactValue, color = leftValColor, fontSize = metricSp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
                LacettiText("•", color = dividerColor, fontSize = metricSp, fontWeight = FontWeight.Bold, maxLines = 1)
                LacettiText(right.compactValue, color = rightValColor, fontSize = metricSp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
            }
        } else {
            val labelSp = 10.5.sp
            val leftIsLong = left.value.length > 7
            val rightIsLong = right.value.length > 7
            ObdStripHalf(
                label = left.label,
                alertIcon = left.isAlerting && showPerHalfWarn,
                value = if (leftIsLong) left.compactValue else left.value,
                labelColor = labelColor,
                valueColor = leftValColor,
                labelSp = labelSp,
                metricSp = if (leftIsLong && tier.obdWidthBucket >= 2) 15.sp else metricSp,
                modifier = Modifier.weight(1f).shapeClickable(
                    shape = TRIP_CHIP_SHAPE,
                    role = Role.Button,
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onConfigureStrip(0)
                    },
                    onClick = onOpenCarScanner
                )
            )
            Box(
                modifier = Modifier
                    .padding(horizontal = 3.dp)
                    .width(1.dp)
                    .height(17.dp)
                    .background(if (abnormal) palette.onDanger.copy(alpha = 0.45f) else palette.cardBorder)
            )
            ObdStripHalf(
                label = right.label,
                alertIcon = right.isAlerting && showPerHalfWarn,
                value = if (rightIsLong) right.compactValue else right.value,
                labelColor = labelColor,
                valueColor = rightValColor,
                labelSp = labelSp,
                metricSp = if (rightIsLong && tier.obdWidthBucket >= 2) 15.sp else metricSp,
                modifier = Modifier.weight(1f).shapeClickable(
                    shape = TRIP_CHIP_SHAPE,
                    role = Role.Button,
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onConfigureStrip(1)
                    },
                    onClick = onOpenCarScanner
                )
            )
        }
    }
}

@Composable
private fun ObdStripHalf(
    label: String,
    alertIcon: Boolean,
    value: String,
    labelColor: Color,
    valueColor: Color,
    labelSp: TextUnit,
    metricSp: TextUnit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.Center
    ) {
        if (alertIcon) {
            CockpitVectorIcon(
                icon = CockpitIcon.WARNING_TRIANGLE,
                tint = labelColor,
                size = 11.dp,
                strokeWidth = 1.6.dp,
                modifier = Modifier.padding(end = 3.dp, bottom = 3.dp)
            )
        }
        LacettiText(
            text = label,
            color = labelColor,
            fontSize = labelSp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f, fill = false)
                .padding(end = 3.dp, bottom = 2.dp)
        )
        LacettiText(
            text = value,
            color = valueColor,
            fontSize = metricSp,
            fontWeight = FontWeight.Black,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
        )
    }
}
