package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.domain.*
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.ui.theme.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal val TRIP_CHIP_SHAPE = RoundedCornerShape(8.dp)
internal val NIGHT_SERVICE_WARN_BG = Color(0xFF2B1B05)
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

internal enum class ObdChipVisualTone { ALERT_DANGER, LIVE_ACCENT, TONAL_IDLE }

@Immutable
internal data class ObdActionChipPresentation(
    val label: String,
    val tone: ObdChipVisualTone
)

internal fun resolveObdActionChipPresentation(
    obd: ObdLiveState,
    ultraNarrow: Boolean
): ObdActionChipPresentation {
    if (obd.hasLiveReadings) {
        return ObdActionChipPresentation(
            label = ObdMetricFormatter.formatCompact(obd, ultraNarrow),
            tone = if (obd.isAlerting) ObdChipVisualTone.ALERT_DANGER else ObdChipVisualTone.LIVE_ACCENT
        )
    }
    val idleLabel = when (obd.status) {
        ObdConnectionStatus.SEARCHING, ObdConnectionStatus.CONNECTING -> "OBD…"
        ObdConnectionStatus.UNAVAILABLE -> "OBD !"
        ObdConnectionStatus.DISABLED, ObdConnectionStatus.PAUSED_FOR_APP, ObdConnectionStatus.CONNECTED ->
            if (ultraNarrow) "OBD" else "OBD ↗"
    }
    return ObdActionChipPresentation(label = idleLabel, tone = ObdChipVisualTone.TONAL_IDLE)
}

@Immutable
private data class ObdActionChipSlice(
    val hasLiveReadings: Boolean,
    val status: ObdConnectionStatus,
    val presentation: ObdActionChipPresentation
)

private fun ObdLiveState.toActionChipSlice(ultraNarrow: Boolean): ObdActionChipSlice = ObdActionChipSlice(
    hasLiveReadings = hasLiveReadings,
    status = status,
    presentation = resolveObdActionChipPresentation(this, ultraNarrow)
)

@Immutable
internal data class TripCellsObdSlice(
    val hasLiveReadings: Boolean = false,
    val coolantTempC: Int? = null,
    val batteryTenths: Int? = null,
    val isBatteryAlerting: Boolean = false,
    val isEngineRunning: Boolean = false,
    val rpm: Int? = null,
    val speedKmh: Int? = null,
    val distSinceDtcKm: Int? = null,
    val unsupportedPids: Set<ObdPid> = emptySet()
) {
    internal fun toProjectedObdState(): ObdLiveState? {
        if (!hasLiveReadings) return null
        return ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = coolantTempC,
            batteryVolts = batteryTenths?.let { it / 10.0 },
            rpm = rpm,
            speedKmh = speedKmh,
            distSinceDtcKm = distSinceDtcKm,
            milOn = if (coolantTempC == null && batteryTenths == null && rpm == null && speedKmh == null && distSinceDtcKm == null) false else null,
            unsupportedPids = unsupportedPids
        )
    }
}

internal fun ObdLiveState.toTripCellsObdSlice(cells: List<TripCellKind>): TripCellsObdSlice {
    val needCool = TripCellKind.COOLANT_TEMP in cells
    val needBatt = TripCellKind.BATTERY_VOLTS in cells
    val needRpm = TripCellKind.ENGINE_RPM in cells
    val needSpd = TripCellKind.OBD_SPEED in cells
    val needDist = TripCellKind.OBD_DIST_DTC in cells
    val demandedPids = buildSet {
        if (needRpm) add(ObdPid.ENGINE_RPM)
        if (needSpd) add(ObdPid.VEHICLE_SPEED)
        if (needDist) add(ObdPid.DIST_SINCE_DTC)
    }
    return TripCellsObdSlice(
        hasLiveReadings = hasLiveReadings,
        coolantTempC = if (needCool) coolantTempC else null,
        batteryTenths = if (needBatt) ObdMetricFormatter.safeScaledTenths(batteryVolts) else null,
        isBatteryAlerting = if (needBatt) isBatteryAlerting else false,
        isEngineRunning = if (needBatt) isEngineRunning else false,
        rpm = if (needRpm) rpm else null,
        speedKmh = if (needSpd) speedKmh else null,
        distSinceDtcKm = if (needDist) distSinceDtcKm else null,
        unsupportedPids = unsupportedPids.intersect(demandedPids)
    )
}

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

        fun seedForSize(size: WidgetSize?): TripCardTier = when (size) {
            WidgetSize.S -> TripCardTier(compact = true, narrowTitle = true, narrowOdo = true, narrowAlertStrip = true, narrowHeaderWithLiveObd = true, obdWidthBucket = 1)
            WidgetSize.M -> TripCardTier(canShowObdStrip = true, showModePills = true, obdWidthBucket = 2)
            WidgetSize.L, null -> TripCardTier()
        }
    }
}

@Immutable
internal data class TripCellLayoutSpec(
    val weights: List<Float>,
    val cellGapDp: Float,
    val cardPadDp: Float,
    val labelSp: Float,
    val allocatedWidthsDp: List<Float>
)

internal fun resolveTripCellLayoutSpec(
    cells: List<TripCellKind>,
    cardWidthDp: Float,
    compact: Boolean,
    veryCompact: Boolean,
    narrowTitle: Boolean,
    ultraNarrow: Boolean
): TripCellLayoutSpec {
    val safeCells = if (cells.size == WidgetPrefs.TRIP_CELL_COUNT) cells else WidgetPrefs.DEFAULT_TRIP_CELLS
    val cardPadDp = when {
        ultraNarrow || veryCompact -> 7f
        compact -> 8f
        else -> 13f
    }
    val cellGapDp = if (narrowTitle || compact || veryCompact) 4f else 6f
    val labelSp = if (ultraNarrow || veryCompact || narrowTitle) 10.5f else 11f
    val safeCardW = if (cardWidthDp.isFinite() && cardWidthDp > 0f) cardWidthDp else 240f
    val weights = safeCells.map { kind ->
        when {
            safeCardW >= 320f && !narrowTitle && !compact -> 1f
            kind == TripCellKind.AVG_MAX_SPEED -> 1.28f
            kind == TripCellKind.ODOMETER -> 1.18f
            kind == TripCellKind.TRIP_TIME -> 0.80f
            kind == TripCellKind.TRIP_DISTANCE -> 0.92f
            else -> 1f
        }
    }
    val sumW = weights.sum().coerceAtLeast(1f)
    val innerW = (safeCardW - cardPadDp * 2f).coerceAtLeast(0f)
    val netCellsW = (innerW - cellGapDp * 4f - 2f).coerceAtLeast(0f)
    val allocated = weights.map { w -> netCellsW * (w / sumW) }
    return TripCellLayoutSpec(weights, cellGapDp, cardPadDp, labelSp, allocated)
}

internal fun shouldUseCompactTripLabel(cardWidthDp: Float, tier: TripCardTier): Boolean {
    val safeW = if (cardWidthDp.isFinite() && cardWidthDp > 0f) cardWidthDp else 240f
    return safeW < 280f || tier.compact || tier.narrowTitle || tier.ultraNarrow
}

@Immutable
internal data class TripResponsiveMetrics(
    val compactHeader: Boolean, val hideCaret: Boolean, val compactResetIconOnly: Boolean,
    val compactUndoIconOnly: Boolean, val compactObdLabel: Boolean, val headerChipGapDp: Float,
    val headerChipMinHeightDp: Float, val padDp: Float, val valueSp: Float, val titleSp: Float,
    val showModeBarEffective: Boolean, val modePillMinHeightDp: Float
)

internal fun resolveTripResponsiveMetrics(
    cardWidthDp: Float, cardHeightDp: Float, fontScale: Float, tier: TripCardTier,
    showMidObdStrip: Boolean, baseHeaderGapDp: Float, baseHeaderMinHDp: Float
): TripResponsiveMetrics {
    val safeW = if (cardWidthDp.isFinite() && cardWidthDp > 0f) cardWidthDp else 240f
    val safeH = if (cardHeightDp.isFinite() && cardHeightDp > 0f) cardHeightDp else 110f
    val safeFs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    val compactHeader = safeW < 260f || safeW / safeFs < 248f
    val tightFontHeader = compactHeader && safeFs >= 1.18f
    val tightVertical = safeH < 146f || (safeH < 164f && safeFs >= 1.18f)
    val padDp = when {
        tier.ultraNarrow || tier.veryCompact || tightVertical -> 7f
        (showMidObdStrip && !tier.largeObdStrip) || tier.compact -> 8f
        showMidObdStrip -> 11f
        else -> 13f
    }
    val baseValSp = when {
        tier.ultraNarrow -> 14.5f
        tier.veryCompact || (showMidObdStrip && !tier.largeObdStrip) -> 16f
        tier.compact || safeW < 275f -> 17.5f
        showMidObdStrip -> 19.5f
        else -> 21.5f
    }
    val maxEffectiveValDp = if (safeW < 275f) 18.2f else if (safeW < 330f) 20.5f else 24.5f
    val valueSp = minOf(baseValSp, (maxEffectiveValDp / safeFs).coerceAtLeast(12.5f))
    val titleSp = if (tightFontHeader) 9.5f else if (compactHeader || tier.ultraNarrow || tier.veryCompact || tier.narrowTitle) 10.5f else 11.5f
    val headerChipMinH = if (tightVertical) minOf(baseHeaderMinHDp, 26f) else baseHeaderMinHDp
    val headerChipGap = if (tightFontHeader) 4f else if (compactHeader) minOf(baseHeaderGapDp, if (safeW >= 245f) 8f else 6f) else baseHeaderGapDp
    val modePillMinH = if (tightVertical) 26f else 34f
    val neededWithModeBar = padDp * 2f + headerChipMinH + (valueSp + 11f) * 1.35f * safeFs + modePillMinH + 6f
    return TripResponsiveMetrics(
        compactHeader = compactHeader, hideCaret = compactHeader || tier.ultraNarrow,
        compactResetIconOnly = tier.ultraNarrow || tightFontHeader,
        compactUndoIconOnly = tier.ultraNarrow || compactHeader,
        compactObdLabel = tier.ultraNarrow || compactHeader,
        headerChipGapDp = headerChipGap, headerChipMinHeightDp = headerChipMinH,
        padDp = padDp, valueSp = valueSp, titleSp = titleSp,
        showModeBarEffective = tier.showModePills && !showMidObdStrip && safeH >= neededWithModeBar,
        modePillMinHeightDp = modePillMinH
    )
}

@Immutable
internal data class TripEffectiveHeaderHitSpec(
    val journalHitWidthDp: Float, val legVisWidthDp: Float, val legHitWidthDp: Float,
    val resetHitWidthDp: Float, val gearHitWidthDp: Float, val obdHitWidthDp: Float,
    val leftRightSpacerDp: Float, val hasHorizontalOverlap: Boolean
)

internal fun hasTripHeaderHitboxOverlap(
    visWidths: FloatArray,
    hitWidths: FloatArray,
    gaps: FloatArray
): Boolean {
    for (i in 0 until visWidths.size - 1) {
        val overA = ((hitWidths[i] - visWidths[i]) * 0.5f).coerceAtLeast(0f)
        val overB = ((hitWidths[i + 1] - visWidths[i + 1]) * 0.5f).coerceAtLeast(0f)
        if (overA + overB > gaps[i] + 0.01f) return true
    }
    return false
}

internal fun resolveEffectiveTripHeaderHitSpec(
    resp: TripResponsiveMetrics, baseLayout: TripHeaderChipLayout,
    showJournal: Boolean, showTripLeg: Boolean, showReset: Boolean, showGear: Boolean, showObd: Boolean
): TripEffectiveHeaderHitSpec {
    val target = CockpitMetrics.COMPACT_TOUCH_MIN_DP.value
    val rightGap = resp.headerChipGapDp.coerceAtLeast(0f)
    val leftSpacer = if (resp.compactResetIconOnly) 2f else if (resp.compactHeader) 5f else 4f
    val leftRightGap = 3f + leftSpacer
    val jVis = if (resp.compactHeader) 36f else 42f
    val legVis = if (resp.compactResetIconOnly) 26f else baseLayout.tripLegVisualWidthDp
    val resetVis = if (resp.compactResetIconOnly) 28f else baseLayout.resetVisualWidthDp
    val gearVis = baseLayout.gearVisualWidthDp
    val obdVis = if (resp.compactObdLabel) 36f else baseLayout.obdVisualWidthDp
    fun clamp(vis: Float, gap: Float): Float = maxOf(vis, minOf(target, vis + gap))
    val jHit = clamp(jVis, leftRightGap)
    val firstRightGap = if (showJournal) minOf(rightGap, leftRightGap) else rightGap
    val legHit = clamp(legVis, firstRightGap)
    val resetHit = clamp(resetVis, if (!showTripLeg) firstRightGap else rightGap)
    val gearHit = clamp(gearVis, if (!showTripLeg && !showReset) firstRightGap else rightGap)
    val obdHit = clamp(obdVis, if (!showTripLeg && !showReset && !showGear) firstRightGap else rightGap)
    val vis = FloatArray(5); val hit = FloatArray(5); val gaps = FloatArray(4); var n = 0
    fun add(v: Float, h: Float, gapBefore: Float) {
        if (n > 0) gaps[n - 1] = gapBefore
        vis[n] = v; hit[n] = h; n++
    }
    if (showJournal) add(jVis, jHit, leftRightGap)
    if (showTripLeg) add(legVis, legHit, leftRightGap)
    if (showReset) add(resetVis, resetHit, if (!showTripLeg) leftRightGap else rightGap)
    if (showGear) add(gearVis, gearHit, if (!showTripLeg && !showReset) leftRightGap else rightGap)
    if (showObd) add(obdVis, obdHit, if (!showTripLeg && !showReset && !showGear) leftRightGap else rightGap)
    val overlap = hasTripHeaderHitboxOverlap(vis.copyOf(n), hit.copyOf(n), gaps.copyOf((n - 1).coerceAtLeast(0)))
    return TripEffectiveHeaderHitSpec(jHit, legVis, legHit, resetHit, gearHit, obdHit, leftSpacer, overlap)
}

internal fun formatOdometerOilRemaining(status: MaintenanceStatus, ultraNarrow: Boolean): String = when {
    status.alertLevel == ServiceAlertLevel.OVERDUE -> "ТО!"
    ultraNarrow -> MaintenanceTracker.formatKmInteger(status.serviceRemainingKm)
    else -> "${MaintenanceTracker.formatKmInteger(status.serviceRemainingKm)} км"
}

internal fun resolveServiceOilMetricColors(
    status: MaintenanceStatus,
    palette: LacettiPalette
): Pair<Color, Color> {
    val kmColor = when {
        status.serviceRemainingKm <= 0.0 -> palette.danger
        status.serviceRemainingKm <= MaintenanceConfig.WARNING_REMAINING_KM -> palette.warning
        else -> palette.textHero
    }
    val hoursColor = when {
        status.serviceRemainingHours <= 0.0 -> palette.danger
        status.serviceRemainingHours <= MaintenanceConfig.WARNING_REMAINING_HOURS -> palette.warning
        else -> palette.textHero
    }
    return kmColor to hoursColor
}

@Composable
internal fun ObdActionChipLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    veryCompact: Boolean,
    ultraNarrow: Boolean,
    compact: Boolean,
    onOpenCarScanner: () -> Unit,
    onConfigureObdStrip: () -> Unit = {},
    hitMinWidth: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    hitMinHeight: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val slice = rememberGatedStateSlice(
        flow = obdFlow,
        active = dashboardActive,
        key1 = ultraNarrow
    ) { it.toActionChipSlice(ultraNarrow) }
    val hasData = slice.hasLiveReadings
    val tone = slice.presentation.tone
    val label = slice.presentation.label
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
        veryCompact -> 26.dp
        compact -> 30.dp
        else -> CockpitMetrics.WIDGET_CHIP_MIN_DP
    }
    val bgMod = when (tone) {
        ObdChipVisualTone.ALERT_DANGER -> Modifier.background(palette.danger, TRIP_CHIP_SHAPE)
        ObdChipVisualTone.LIVE_ACCENT -> Modifier.background(rememberAccentSheenBrush(palette), TRIP_CHIP_SHAPE)
        ObdChipVisualTone.TONAL_IDLE -> Modifier
            .background(palette.cardElevated, TRIP_CHIP_SHAPE)
            .border(1.dp, palette.interactiveControlBorder, TRIP_CHIP_SHAPE)
    }
    val fgColor = when (tone) {
        ObdChipVisualTone.ALERT_DANGER -> palette.onDanger
        ObdChipVisualTone.LIVE_ACCENT -> palette.onAccent
        ObdChipVisualTone.TONAL_IDLE -> if (slice.status == ObdConnectionStatus.UNAVAILABLE) palette.danger else palette.textPrimary
    }
    CompactTouchHitbox(
        shape = TRIP_CHIP_SHAPE,
        minWidth = hitMinWidth,
        minHeight = hitMinHeight,
        role = Role.Button,
        contentDescription = "OBD статус: $label, открыть Car Scanner",
        onLongClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onConfigureObdStrip()
        },
        onClick = onOpenCarScanner
    ) { indMod ->
        Box(
            modifier = Modifier
                .heightIn(min = minH)
                .then(bgMod)
                .then(indMod)
                .padding(horizontal = hPad, vertical = vPad),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(
                text = label,
                color = fgColor,
                fontSize = when {
                    hasData && (ultraNarrow || veryCompact) -> 11.sp
                    hasData -> 12.5.sp
                    else -> 10.5.sp
                },
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                tabularNums = true
            )
        }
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
    onConfigureCell: (Int) -> Unit,
    cardWidthDp: Float = 228f
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val safeCells = remember(tripCells) {
        if (tripCells.size == WidgetPrefs.TRIP_CELL_COUNT) tripCells else WidgetPrefs.DEFAULT_TRIP_CELLS
    }
    val needsObd = remember(safeCells) { safeCells.any { it.requiresObd } }
    val rawObdSlice = if (needsObd) {
        rememberGatedStateSlice(
            flow = obdFlow,
            active = dashboardActive,
            key1 = safeCells
        ) { it.toTripCellsObdSlice(safeCells) }
    } else {
        TripCellsObdSlice()
    }
    val obd = remember(rawObdSlice, needsObd) {
        if (needsObd) rawObdSlice.toProjectedObdState() else null
    }

    val cellLayout = remember(safeCells, tier, cardWidthDp) {
        resolveTripCellLayoutSpec(safeCells, cardWidthDp, tier.compact, tier.veryCompact, tier.narrowTitle, tier.ultraNarrow)
    }

    val battAlert = if (needsObd) rawObdSlice.isBatteryAlerting else null
    val engRun = if (needsObd) rawObdSlice.isEngineRunning else null
    val compactLabel = shouldUseCompactTripLabel(cardWidthDp, tier)
    val cell0 = TripMetricFormatter.formatCell(safeCells[0], display, maintenanceConfig, obd, palette, tier.ultraNarrow, battAlert, engRun, compactLabel)
    val cell1 = TripMetricFormatter.formatCell(safeCells[1], display, maintenanceConfig, obd, palette, tier.ultraNarrow, battAlert, engRun, compactLabel)
    val cell2 = TripMetricFormatter.formatCell(safeCells[2], display, maintenanceConfig, obd, palette, tier.ultraNarrow, battAlert, engRun, compactLabel)
    val cellMinH = if (tier.veryCompact) 36.dp else CockpitMetrics.COMPACT_TOUCH_MIN_DP
    fun cellClickMod(index: Int, base: Modifier): Modifier = base
        .heightIn(min = cellMinH)
        .shapeClickable(
            shape = TRIP_CHIP_SHAPE,
            role = Role.Button,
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
                    fontSize = 10.5.sp,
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
                    overflow = TextOverflow.Ellipsis,
                    tabularNums = true
                )
            }
        }
    } else {
        val cellDividerColor = if (palette.isNight) Color.White.copy(alpha = 0.26f) else Color(0xFF0E1B33).copy(alpha = 0.26f)
        val effectiveLabelSp = cellLayout.labelSp.sp
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(cellLayout.cellGapDp.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            for (idx in 0..2) {
                if (idx > 0) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(if (tier.veryCompact) 22.dp else 28.dp)
                            .background(cellDividerColor)
                    )
                }
                val cell = when (idx) {
                    0 -> cell0
                    1 -> cell1
                    else -> cell2
                }
                val useCompact = tier.narrowTitle && cell.value.length > 7
                val displayVal = if (useCompact) cell.compactValue else cell.value
                val cellSp = if (useCompact && valueSp.value > 15f) 14.5.sp else valueSp
                val cellWeight = cellLayout.weights[idx]
                TripMetricCell(cell.label, displayVal, cellSp, effectiveLabelSp, cellClickMod(idx, Modifier.weight(cellWeight)), cell.valueColor)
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
    val status = MaintenanceTracker.computeStatus(config = config, gpsAccumulatedKm = gpsKm, totalEngineSeconds = engineSec)
    val dashboardActive = LocalDashboardActive.current
    val clockTickFlow = LocalClockTickFlow.current
    val todayEpochDay = if (clockTickFlow != null) {
        rememberGatedStateSlice(flow = clockTickFlow, active = dashboardActive) { tick ->
            val zone = runCatching { ZoneId.of(tick.zoneId) }.getOrElse { ZoneId.systemDefault() }
            Instant.ofEpochSecond(tick.minuteEpoch * 60L).atZone(zone).toLocalDate().toEpochDay()
        }
    } else remember { LocalDate.now().toEpochDay() }
    val secondaryAlert = remember(config, display.lifetimeGpsTenthsKm, display.lifetimeEngineMins, todayEpochDay) {
        val items = ServiceSchedule.computeItems(config, gpsKm, engineSec)
        val worstSecondary = items.asSequence()
            .filter { it.kind != MaintenanceItemKind.OIL && it.alertLevel != ServiceAlertLevel.OK }
            .maxByOrNull { if (it.alertLevel == ServiceAlertLevel.OVERDUE) 2 else 1 }
        val osago = ServiceSchedule.evaluateOsago(config.osagoExpiryEpochDay, todayEpochDay)?.takeIf { it.alertLevel != ServiceAlertLevel.OK }
        when {
            worstSecondary?.alertLevel == ServiceAlertLevel.OVERDUE -> worstSecondary.kind.shortRu to ServiceAlertLevel.OVERDUE
            osago?.alertLevel == ServiceAlertLevel.OVERDUE -> "ОСАГО" to ServiceAlertLevel.OVERDUE
            worstSecondary != null -> worstSecondary.kind.shortRu to ServiceAlertLevel.WARNING
            osago != null -> "ОСАГО ${osago.daysRemaining}д" to ServiceAlertLevel.WARNING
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
    val (kmValueColor, hoursValueColor) = resolveServiceOilMetricColors(status, palette)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (tier.veryCompact) 3.dp else 5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TripMetricCell(
                label = if (tier.narrowTitle) "Масло ($intKm)" else "Масло (из $intKm)",
                value = "$doneKm км",
                valueSp = valueSp,
                labelSp = labelSp,
                modifier = Modifier.weight(1.2f),
                valueColor = kmValueColor
            )
            TripMetricCell(
                label = if (tier.narrowTitle) "Моточасы" else "Моточасы (${status.serviceIntervalHours}ч)",
                value = "$doneHours ч",
                valueSp = valueSp,
                labelSp = labelSp,
                modifier = Modifier.weight(0.8f),
                valueColor = hoursValueColor
            )
        }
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
                    palette.isNight -> NIGHT_SERVICE_WARN_BG
                    else -> Color(0xFF92400E)
                }
                val badgeFg = when {
                    badgeLevel == ServiceAlertLevel.OVERDUE -> palette.onDanger
                    palette.isNight -> palette.warning
                    else -> Color.White
                }
                Row(
                    modifier = Modifier
                        .background(badgeBg, TRIP_CHIP_SHAPE)
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.WARNING_TRIANGLE, tint = badgeFg, size = 10.dp, strokeWidth = 1.6.dp)
                    LacettiText(
                        text = badgeText,
                        color = badgeFg,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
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
    val remStr = formatOdometerOilRemaining(status, tier.ultraNarrow)
    val totalHours = display.lifetimeEngineMins / 60

    val odoDividerColor = if (palette.isNight) Color.White.copy(alpha = 0.26f) else Color(0xFF0E1B33).copy(alpha = 0.26f)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TripMetricCell("Одометр", odoValue, valueSp, labelSp, modifier = Modifier.weight(1.15f))
        Box(Modifier.width(1.dp).height(26.dp).background(odoDividerColor))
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
            Box(Modifier.width(1.dp).height(26.dp).background(odoDividerColor))
            TripMetricCell("Всего мч", "$totalHours ч", valueSp, labelSp, modifier = Modifier.weight(0.85f))
        }
    }
}

@Composable
internal fun TripModeSelectorRow(
    activeMode: TripCardMode,
    narrow: Boolean,
    onSelectMode: (TripCardMode) -> Unit,
    minHeightDp: Dp = 34.dp
) {
    val palette = LocalLacettiPalette.current
    val modes = if (narrow) MODES_NARROW else MODES_FULL
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        for ((tabMode, label) in modes) {
            val active = activeMode == tabMode
            CompactTouchHitbox(
                shape = TRIP_CHIP_SHAPE,
                role = Role.Tab,
                contentDescription = label,
                selected = active,
                onClick = { onSelectMode(tabMode) },
                modifier = Modifier.weight(1f)
            ) { indMod ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = minHeightDp)
                        .background(if (active) palette.accentSoft else palette.cardElevated, TRIP_CHIP_SHAPE)
                        .border(if (active) 1.5.dp else 1.dp, if (active) palette.accent else palette.interactiveControlBorder, TRIP_CHIP_SHAPE)
                        .then(indMod)
                        .padding(vertical = if (minHeightDp <= 28.dp) 2.dp else 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    LacettiText(
                        text = label,
                        color = if (active) palette.accentText else palette.textSecondary,
                        fontSize = 10.5.sp,
                        fontWeight = if (active) FontWeight.ExtraBold else FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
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
    Column(modifier = modifier, verticalArrangement = Arrangement.Center) {
        LacettiText(
            text = value,
            color = valueColor,
            fontSize = valueSp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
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
