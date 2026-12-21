package tools.hulauncher.ui.components

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SafetyUiState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.theme.DESTRUCTIVE_UNDO_TIMEOUT_MS
import tools.hulauncher.ui.theme.DestructiveUndoController
import tools.hulauncher.ui.theme.DestructiveUndoKind
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.resolveUltraNarrowResetHintRu
import tools.hulauncher.ui.theme.MaintenanceUndoSnapshot
import tools.hulauncher.ui.theme.TripResetUndoSnapshot
import tools.hulauncher.ui.theme.restoreMaintenanceFromUndo
import tools.hulauncher.ui.theme.restoreTripFromUndo

private val TRIP_CARD_SHAPE = RoundedCornerShape(22.dp)
private val TRIP_OBD_STRIP_SHAPE = RoundedCornerShape(11.dp)

internal typealias TripObdStripSlice = ObdMetricsSlice

internal fun shouldRenderTripObdStrip(obdSlice: TripObdStripSlice): Boolean =
    obdSlice.hasLiveReadings || obdSlice.isAlerting

@Immutable
internal data class TripResetHintState(
    val mode: TripCardMode,
    val hint: String? = null,
    val token: Int = 0
) {
    fun onModeChanged(nextMode: TripCardMode): TripResetHintState =
        if (nextMode != mode) TripResetHintState(mode = nextMode, hint = null, token = token) else this

    fun onShortTap(): TripResetHintState =
        copy(hint = "Удерж. 1с", token = token + 1)

    fun onResetCompleted(): TripResetHintState =
        copy(hint = if (mode == TripCardMode.SERVICE) "DONE_OIL" else "DONE_TRIP", token = token + 1)

    fun onTimerExpired(firedToken: Int): TripResetHintState =
        if (firedToken == token) copy(hint = null) else this
}

@Immutable
internal data class TripResetChipDisplay(
    val label: String,
    val showCheckIcon: Boolean,
    val showRefreshIcon: Boolean,
    val isSuccess: Boolean,
    val isPrompting: Boolean
)

internal fun resolveTripResetChipDisplay(
    hint: String?,
    mode: TripCardMode,
    ultraNarrow: Boolean
): TripResetChipDisplay {
    val isService = mode == TripCardMode.SERVICE
    val isDone = hint == "DONE_OIL" || hint == "DONE_TRIP"
    val isPrompt = hint != null && !isDone
    if (ultraNarrow) {
        return TripResetChipDisplay(
            label = "",
            showCheckIcon = isDone,
            showRefreshIcon = !isDone,
            isSuccess = isDone,
            isPrompting = isPrompt
        )
    }
    val label = when (hint) {
        "DONE_OIL" -> "ТО"; "DONE_TRIP" -> "Сброс"; null -> if (isService) "ТО" else "Сброс"; else -> hint
    }
    return TripResetChipDisplay(label, isDone, hint == null && isService, isDone, isPrompt)
}

@Immutable
internal data class TripHeaderChipLayout(
    val chipGapDp: Float, val chipMinHeightDp: Float,
    val tripLegVisualWidthDp: Float, val tripLegHitWidthDp: Float,
    val resetVisualWidthDp: Float, val resetHitWidthDp: Float,
    val gearVisualWidthDp: Float, val gearHitWidthDp: Float,
    val obdVisualWidthDp: Float, val obdHitWidthDp: Float,
    val hitMinHeightDp: Float, val showGearResolved: Boolean,
    val hasHorizontalOverlap: Boolean, val hasVerticalOverlap: Boolean
)

internal fun resolveTripHeaderChipLayout(
    cardWidthDp: Float, cardHeightDp: Float, compact: Boolean, veryCompact: Boolean, ultraNarrow: Boolean,
    showTripLegChip: Boolean, showResetChip: Boolean, showGearChip: Boolean, showObdChip: Boolean
): TripHeaderChipLayout {
    val chipGapDp = if (ultraNarrow) 8f else 10f
    val chipMinHeightDp = if (veryCompact) 26f else if (compact) 30f else CockpitMetrics.WIDGET_CHIP_MIN_DP.value
    val showGearResolved = showGearChip && !compact && !ultraNarrow
    val legVisW = if (ultraNarrow) 30f else 36f
    val resetVisW = if (ultraNarrow) 34f else if (compact) 48f else 56f
    val gearVisW = if (compact) 32f else CockpitMetrics.WIDGET_CHIP_MIN_DP.value
    val obdVisW = if (ultraNarrow) 34f else 46f
    val target = CockpitMetrics.COMPACT_TOUCH_MIN_DP.value
    fun clampW(visW: Float): Float = maxOf(visW, minOf(target, visW + chipGapDp))
    val legHitW = clampW(legVisW); val resetHitW = clampW(resetVisW); val gearHitW = clampW(gearVisW); val obdHitW = clampW(obdVisW)
    val padDp = if (ultraNarrow || veryCompact) 7f else if (compact) 8f else 13f
    val bodyH = if (veryCompact) 36f else if (compact) 40f else 52f
    val verticalGap = (cardHeightDp - padDp * 2f - chipMinHeightDp - bodyH).coerceAtLeast(0f)
    val hitMinHeightDp = maxOf(chipMinHeightDp, minOf(target, chipMinHeightDp + verticalGap * 2f))
    var hOverlap = false
    var prevOver = -1f
    fun checkChip(visW: Float, hitW: Float) {
        val over = ((hitW - visW) * 0.5f).coerceAtLeast(0f)
        if (prevOver >= 0f && prevOver + over > chipGapDp + 0.01f) hOverlap = true
        prevOver = over
    }
    if (showTripLegChip) checkChip(legVisW, legHitW)
    if (showResetChip) checkChip(resetVisW, resetHitW)
    if (showGearResolved) checkChip(gearVisW, gearHitW)
    if (showObdChip) checkChip(obdVisW, obdHitW)
    val vOverlap = ((hitMinHeightDp - chipMinHeightDp) * 0.5f).coerceAtLeast(0f) > verticalGap + 0.01f
    return TripHeaderChipLayout(
        chipGapDp, chipMinHeightDp, legVisW, legHitW, resetVisW, resetHitW,
        gearVisW, gearHitW, obdVisW, obdHitW, hitMinHeightDp, showGearResolved, hOverlap, vOverlap
    )
}

/**
 * Adaptive Trip (Dual Trip A/B), Oil/Service (km + moto-hours + secondary/ОСАГО alerts), and
 * Lifetime Odometer widget with true 1-second destructive hold, 6-second inline Undo chip,
 * non-colliding >=44dp header hitboxes, and Frame-1-fresh gated StateFlow slices.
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
    safetyFlow: StateFlow<SafetyUiState>? = null,
    onToggleTripLeg: (() -> Unit)? = null,
    onUndoResetTrip: ((TripResetUndoSnapshot) -> Unit)? = null,
    onUndoMarkOilChanged: ((MaintenanceConfig) -> Unit)? = null,
    onOpenTripHistory: (() -> Unit)? = null,
    onShortTapHint: ((String) -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val driveLockActive = rememberDriveLockActive(safetyFlow)
    var tier by remember { mutableStateOf(TripCardTier.seedForSize(initialSize)) }
    var cardWidthDp by remember { mutableFloatStateOf(240f) }
    var cardHeightDp by remember { mutableFloatStateOf(110f) }
    var resetState by remember { mutableStateOf(TripResetHintState(mode)) }
    var localLegOverride by remember { mutableStateOf<TripLegId?>(null) }
    val oilUndoCtrl = remember { DestructiveUndoController<MaintenanceUndoSnapshot>(DESTRUCTIVE_UNDO_TIMEOUT_MS) }
    val tripUndoCtrl = remember { DestructiveUndoController<TripResetUndoSnapshot>(DESTRUCTIVE_UNDO_TIMEOUT_MS) }
    var activeUndoKind by remember { mutableStateOf<DestructiveUndoKind?>(null) }
    var undoToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(mode) {
        resetState = resetState.onModeChanged(mode)
    }
    LaunchedEffect(driveLockActive) {
        if (driveLockActive && activeUndoKind == DestructiveUndoKind.OIL_MAINTENANCE) {
            oilUndoCtrl.clear(); activeUndoKind = null
        }
    }
    LaunchedEffect(resetState.token) {
        val tok = resetState.token
        if (resetState.hint != null) { delay(1_400L); resetState = resetState.onTimerExpired(tok) }
    }
    LaunchedEffect(undoToken) {
        if (activeUndoKind != null) {
            delay(DESTRUCTIVE_UNDO_TIMEOUT_MS)
            val nowMono = SystemClock.elapsedRealtime()
            oilUndoCtrl.expireIfDue(nowMono)
            tripUndoCtrl.expireIfDue(nowMono)
            activeUndoKind = null
        }
    }

    val effectiveLeg = if (onToggleTripLeg == null) localLegOverride else null
    val display = rememberGatedStateSlice(
        flow = telemetryFlow, active = dashboardActive, key1 = effectiveLeg
    ) { st -> if (effectiveLeg != null) TripMetricFormatter.projectDisplay(st, effectiveLeg) else TripMetricFormatter.projectDisplay(st) }

    val hasLiveObd = rememberGatedStateSlice(
        flow = obdFlow,
        active = dashboardActive
    ) { it.hasLiveReadings || it.isAlerting }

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
                    val wDp = sz.width / density
                    val hDp = sz.height / density
                    cardWidthDp = wDp
                    cardHeightDp = hDp
                    val next = TripCardTier.fromDp(wDp, hDp)
                    if (next != tier) tier = next
                }
            }
    ) {
        val showMidObdStrip = hasLiveObd && tier.canShowObdStrip
        val showModeBar = tier.showModePills && !showMidObdStrip
            val pad = when {
                tier.ultraNarrow || tier.veryCompact -> 7.dp
                showMidObdStrip && !tier.largeObdStrip -> 8.dp
                tier.compact -> 8.dp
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
            val labelSp = if (tier.ultraNarrow || tier.veryCompact || tier.narrowTitle) 10.5.sp else 11.sp
            val chipVPad = if (tier.veryCompact) 3.dp else if (tier.compact) 4.dp else 5.dp
            val chipHPad = if (tier.ultraNarrow) 6.dp else if (tier.compact) 7.dp else 9.dp
            val hideGearForLiveChip = !showMidObdStrip && hasLiveObd && tier.narrowHeaderWithLiveObd
            val showTripLegChip = mode == TripCardMode.TRIP
            val showResetChip = mode == TripCardMode.TRIP || mode == TripCardMode.SERVICE
            val showGearChip = !tier.ultraNarrow && !hideGearForLiveChip
            val showObdChip = !showMidObdStrip
            val headerLayout = remember(
                cardWidthDp, cardHeightDp, tier.compact, tier.veryCompact, tier.ultraNarrow,
                showTripLegChip, showResetChip, showGearChip, showObdChip
            ) {
                resolveTripHeaderChipLayout(
                    cardWidthDp, cardHeightDp, tier.compact, tier.veryCompact, tier.ultraNarrow,
                    showTripLegChip, showResetChip, showGearChip, showObdChip
                )
            }
        val headerChipMinH = headerLayout.chipMinHeightDp.dp
        val headerHitH = headerLayout.hitMinHeightDp.dp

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
                        fontSize = if (tier.ultraNarrow || tier.veryCompact || tier.narrowTitle) 10.5.sp else 11.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.4.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    CockpitVectorIcon(icon = CockpitIcon.CARET_DOWN, tint = palette.accentText, size = 10.dp, strokeWidth = 1.7.dp)
                    if (onOpenTripHistory != null && !tier.ultraNarrow && !tier.veryCompact) {
                        CompactTouchHitbox(
                            shape = TRIP_CHIP_SHAPE,
                            minWidth = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
                            minHeight = headerHitH,
                            role = Role.Button,
                            contentDescription = "Открыть журнал поездок",
                            onClick = onOpenTripHistory
                        ) { indMod ->
                            Box(
                                modifier = Modifier
                                    .heightIn(min = headerChipMinH)
                                    .background(palette.cardElevated, TRIP_CHIP_SHAPE)
                                    .border(1.dp, palette.interactiveControlBorder, TRIP_CHIP_SHAPE)
                                    .then(indMod)
                                    .padding(horizontal = 6.dp, vertical = chipVPad),
                                contentAlignment = Alignment.Center
                            ) {
                                LacettiText("Журн.", color = palette.textPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            }
                        }
                    }
                }
                Spacer(Modifier.width(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(headerLayout.chipGapDp.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (showTripLegChip) {
                        val legLabel = if (display.activeLeg == TripLegId.TRIP_B) "B" else "A"
                        CompactTouchHitbox(
                            shape = TRIP_CHIP_SHAPE,
                            minWidth = headerLayout.tripLegHitWidthDp.dp,
                            minHeight = headerHitH,
                            role = Role.Button,
                            contentDescription = "Поездка $legLabel, переключить Trip A/B",
                            selected = display.activeLeg == TripLegId.TRIP_B,
                            onClick = {
                                if (onToggleTripLeg != null) {
                                    onToggleTripLeg()
                                } else {
                                    localLegOverride = if (display.activeLeg == TripLegId.TRIP_A) TripLegId.TRIP_B else TripLegId.TRIP_A
                                }
                            }
                        ) { indMod ->
                            Box(
                                modifier = Modifier
                                    .heightIn(min = headerChipMinH)
                                    .widthIn(min = headerLayout.tripLegVisualWidthDp.dp)
                                    .background(if (display.activeLeg == TripLegId.TRIP_B) palette.accentSoft else palette.cardElevated, TRIP_CHIP_SHAPE)
                                    .border(1.dp, if (display.activeLeg == TripLegId.TRIP_B) palette.accent else palette.interactiveControlBorder, TRIP_CHIP_SHAPE)
                                    .then(indMod)
                                    .padding(horizontal = 6.dp, vertical = chipVPad),
                                contentAlignment = Alignment.Center
                            ) {
                                LacettiText(
                                    text = legLabel,
                                    color = if (display.activeLeg == TripLegId.TRIP_B) palette.accentText else palette.textPrimary,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    if (showResetChip) {
                        val isService = mode == TripCardMode.SERVICE
                        val serviceResetLocked = isService && driveLockActive
                        val showingUndo = !serviceResetLocked && (
                            (isService && activeUndoKind == DestructiveUndoKind.OIL_MAINTENANCE && onUndoMarkOilChanged != null) ||
                                (!isService && activeUndoKind == DestructiveUndoKind.TRIP_RESET && onUndoResetTrip != null)
                            )
                        if (showingUndo) {
                            DestructiveUndoChip(
                                onUndo = {
                                    val nowMono = SystemClock.elapsedRealtime()
                                    if (isService) {
                                        restoreMaintenanceFromUndo(oilUndoCtrl, nowMono) { prior -> onUndoMarkOilChanged?.invoke(prior) }
                                    } else {
                                        restoreTripFromUndo(tripUndoCtrl, nowMono) { prior -> onUndoResetTrip?.invoke(prior) }
                                    }
                                    activeUndoKind = null
                                    resetState = resetState.onModeChanged(mode).copy(hint = null)
                                },
                                minHeight = headerChipMinH,
                                hitMinWidth = headerLayout.resetHitWidthDp.dp,
                                hitMinHeight = headerHitH,
                                iconOnly = tier.ultraNarrow
                            )
                        } else {
                            val chipDisp = resolveTripResetChipDisplay(resetState.hint, mode, tier.ultraNarrow)
                            val resetFg = when {
                                serviceResetLocked -> palette.textMuted
                                chipDisp.isSuccess -> palette.success
                                chipDisp.isPrompting -> palette.warning
                                else -> palette.textSecondary
                            }
                            CompactTouchHitbox(
                                shape = TRIP_CHIP_SHAPE,
                                minWidth = headerLayout.resetHitWidthDp.dp,
                                minHeight = headerHitH,
                                enabled = !serviceResetLocked,
                                role = Role.Button,
                                contentDescription = if (isService) "Удерживайте 1 секунду для сброса ТО масла" else "Удерживайте 1 секунду для сброса поездки",
                                longClickHoldMs = DESTRUCTIVE_HOLD_DURATION_MS,
                                onLongClick = {
                                    if (serviceResetLocked) return@CompactTouchHitbox
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val nowMono = SystemClock.elapsedRealtime()
                                    if (isService) {
                                        if (onUndoMarkOilChanged != null) {
                                            oilUndoCtrl.record(DestructiveUndoKind.OIL_MAINTENANCE, MaintenanceUndoSnapshot(maintenanceConfig, MaintenanceItemKind.OIL), "Сброс ТО масла", nowMono)
                                            activeUndoKind = DestructiveUndoKind.OIL_MAINTENANCE; undoToken++
                                        }
                                        onMarkOilChanged()
                                    } else {
                                        if (onUndoResetTrip != null) {
                                            val snap = readInitialState(telemetryFlow)
                                            val curA = PersistedTripState(snap.trip.distanceKm, snap.trip.elapsedMs, snap.trip.movingMs, snap.trip.maxSpeedKmh, snap.lastFixEpochMs)
                                            val curB = PersistedTripState(snap.tripB.distanceKm, snap.tripB.elapsedMs, snap.tripB.movingMs, snap.tripB.maxSpeedKmh, snap.lastFixEpochMs)
                                            tripUndoCtrl.record(DestructiveUndoKind.TRIP_RESET, TripResetUndoSnapshot(display.activeLeg, curA, curB, snap.activeTripLeg, snap.activeTrip), "Сброс поездки", nowMono)
                                            activeUndoKind = DestructiveUndoKind.TRIP_RESET; undoToken++
                                        }
                                        onResetTrip()
                                    }
                                    resetState = resetState.onResetCompleted()
                                },
                                onClick = {
                                    if (!serviceResetLocked) {
                                        resetState = resetState.onShortTap()
                                        if (tier.ultraNarrow) onShortTapHint?.invoke(resolveUltraNarrowResetHintRu(isService))
                                    }
                                }
                            ) { indMod ->
                                Row(
                                    modifier = Modifier
                                        .heightIn(min = headerChipMinH)
                                        .widthIn(min = headerLayout.resetVisualWidthDp.dp)
                                        .background(palette.cardElevated, TRIP_CHIP_SHAPE)
                                        .border(1.dp, if (serviceResetLocked) palette.cardBorder else if (chipDisp.isPrompting) palette.warning else palette.interactiveControlBorder, TRIP_CHIP_SHAPE)
                                        .then(indMod)
                                        .padding(horizontal = chipHPad, vertical = chipVPad),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (chipDisp.showCheckIcon) {
                                        CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = resetFg, size = 11.dp, strokeWidth = 1.8.dp)
                                    } else if (chipDisp.showRefreshIcon) {
                                        CockpitVectorIcon(icon = CockpitIcon.REFRESH, tint = resetFg, size = 11.dp, strokeWidth = 1.7.dp)
                                    }
                                    if (chipDisp.label.isNotEmpty()) {
                                        LacettiText(
                                            text = chipDisp.label,
                                            color = resetFg,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (headerLayout.showGearResolved) {
                        TripGearChipLeaf(
                            safetyFlow = safetyFlow,
                            minH = headerChipMinH,
                            minW = headerLayout.gearVisualWidthDp.dp,
                            hitMinW = headerLayout.gearHitWidthDp.dp,
                            hitMinH = headerHitH,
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
                            onConfigureObdStrip = { onConfigureObdStrip(0) },
                            hitMinWidth = headerLayout.obdHitWidthDp.dp,
                            hitMinHeight = headerHitH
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
                        onConfigureCell = onConfigureTrip,
                        cardWidthDp = cardWidthDp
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
    minH: Dp,
    minW: Dp,
    hitMinW: Dp,
    hitMinH: Dp,
    chipVPad: Dp,
    onConfigure: () -> Unit
) {
    if (rememberDriveLockActive(safetyFlow)) return
    val palette = LocalLacettiPalette.current
    CompactTouchHitbox(
        shape = TRIP_CHIP_SHAPE,
        minWidth = hitMinW,
        minHeight = hitMinH,
        role = Role.Button,
        contentDescription = "Настроить бортовой компьютер",
        onClick = onConfigure
    ) { indMod ->
        Box(
            modifier = Modifier
                .heightIn(min = minH)
                .widthIn(min = minW)
                .background(palette.cardElevated, TRIP_CHIP_SHAPE)
                .border(1.dp, palette.interactiveControlBorder, TRIP_CHIP_SHAPE)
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
    val obdSlice = rememberGatedStateSlice(
        flow = obdFlow,
        active = dashboardActive,
        key1 = safeSlots
    ) { ObdMetricFormatter.projectSlice(it, safeSlots, includeHeader = false) }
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

    val left = ObdMetricFormatter.formatTile(
        safeSlots[0], obd, stripTelemetry, maintenanceConfig, palette,
        hasLiveOverride = obdSlice.hasLiveReadings,
        isBatteryAlertingOverride = obdSlice.isBatteryAlerting,
        isEngineRunningOverride = obdSlice.isEngineRunning
    )
    val right = ObdMetricFormatter.formatTile(
        safeSlots[1], obd, stripTelemetry, maintenanceConfig, palette,
        hasLiveOverride = obdSlice.hasLiveReadings,
        isBatteryAlertingOverride = obdSlice.isBatteryAlerting,
        isEngineRunningOverride = obdSlice.isEngineRunning
    )

    val abnormal = obdSlice.isAlerting || left.isAlerting || right.isAlerting
    val bgColor = if (abnormal) palette.danger else palette.cardElevated
    val borderColor = if (abnormal) palette.danger else palette.interactiveControlBorder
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
