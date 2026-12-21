package tools.hulauncher.ui.screens

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.*
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.DestructiveUndoChip
import tools.hulauncher.ui.components.KeypadInputMode
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.destructiveHoldClickable
import tools.hulauncher.ui.components.readInitialSlice
import tools.hulauncher.ui.components.readInitialState
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.theme.DESTRUCTIVE_UNDO_TIMEOUT_MS
import tools.hulauncher.ui.theme.DestructiveUndoController
import tools.hulauncher.ui.theme.DestructiveUndoKind
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.MaintenanceUndoSnapshot
import tools.hulauncher.ui.theme.restoreMaintenanceFromUndo
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

private val MaintCardShape = RoundedCornerShape(14.dp)
private val MaintPillShape = RoundedCornerShape(10.dp)

@Immutable
sealed interface MaintenanceCardAction {
    data class AdjustOdometerKm(val deltaKm: Double) : MaintenanceCardAction
    data class SetExactOdometerKm(val km: Double) : MaintenanceCardAction
    data class MarkDone(val kind: MaintenanceItemKind) : MaintenanceCardAction
    data class RestoreConfig(val previousConfig: MaintenanceConfig) : MaintenanceCardAction
    data class SetIntervalKm(val kind: MaintenanceItemKind, val km: Int) : MaintenanceCardAction
    data class SetDoneKm(val kind: MaintenanceItemKind, val km: Double) : MaintenanceCardAction
    data class AdjustOilDoneKm(val deltaKm: Double) : MaintenanceCardAction
    data class SetOilIntervalHours(val hours: Int) : MaintenanceCardAction
    data class SetOsagoExpiryEpochDay(val epochDay: Long) : MaintenanceCardAction
}

@Immutable
private data class MaintLifetimeSlice(val tenthsKm: Int, val wholeMins: Int)

private fun TelemetryState.toMaintLifetimeSlice(): MaintLifetimeSlice = MaintLifetimeSlice(
    tenthsKm = (lifetimeGpsKm * 10.0).safeNonNegRoundToInt(),
    wholeMins = (lifetimeEngineSec / 60L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
)

/**
 * Extended vehicle maintenance & ОСАГО card extracted from [SystemAndMapsTab].
 * Features 1dp × 26dp group dividers between Odometer↔Done and Km↔Мч controls, `"Мч:"` micro-label,
 * tabular numerals, zero `StateFlow.value` reads in `@Composable`, and Role/a11y semantics.
 */
@Composable
internal fun CustomizerMaintenanceCard(
    config: MaintenanceConfig,
    telemetryFlow: StateFlow<TelemetryState>,
    onAction: (MaintenanceCardAction) -> Unit,
    onOpenKeypad: (NumericKeypadSpec, (Int) -> Unit) -> Unit,
    onOpenDateKeypad: (NumericKeypadSpec, (Long) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    vehicleName: String = "",
    driveLockActive: Boolean = false,
    onDriveLockBlocked: () -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    var selectedKind by remember { mutableStateOf(MaintenanceItemKind.OIL) }
    var resetHint by remember { mutableStateOf<String?>(null) }
    val undoCtrl = remember { DestructiveUndoController<MaintenanceUndoSnapshot>(DESTRUCTIVE_UNDO_TIMEOUT_MS) }
    var undoActive by remember { mutableStateOf(false) }
    var undoToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(resetHint) {
        if (resetHint != null) {
            delay(1_800L)
            resetHint = null
        }
    }
    LaunchedEffect(undoToken) {
        if (undoActive) {
            delay(DESTRUCTIVE_UNDO_TIMEOUT_MS)
            undoCtrl.expireIfDue(SystemClock.elapsedRealtime())
            undoActive = false
        }
    }

    val lifetimeFlow = remember(telemetryFlow) {
        telemetryFlow.map(TelemetryState::toMaintLifetimeSlice).distinctUntilChanged()
    }
    val initialLifetime = remember(telemetryFlow) {
        readInitialSlice(telemetryFlow, TelemetryState::toMaintLifetimeSlice)
    }
    val lifetime by lifetimeFlow.collectAsStateWithLifecycle(initialValue = initialLifetime)

    val clockTickFlow = LocalClockTickFlow.current
    val epochDayFlow = remember(clockTickFlow) {
        if (clockTickFlow != null) {
            clockTickFlow.map { tick ->
                val zone = runCatching { ZoneId.of(tick.zoneId) }.getOrElse { ZoneId.systemDefault() }
                Instant.ofEpochSecond(tick.minuteEpoch * 60L).atZone(zone).toLocalDate().toEpochDay()
            }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialEpochDay = remember(clockTickFlow) {
        val tick = clockTickFlow?.let(::readInitialState)
        if (tick != null) {
            val zone = runCatching { ZoneId.of(tick.zoneId) }.getOrElse { ZoneId.systemDefault() }
            Instant.ofEpochSecond(tick.minuteEpoch * 60L).atZone(zone).toLocalDate().toEpochDay()
        } else {
            LocalDate.now().toEpochDay()
        }
    }
    val todayEpochDay by epochDayFlow.collectAsStateWithLifecycle(initialValue = initialEpochDay)

    val gpsKm = lifetime.tenthsKm / 10.0
    val engineSec = lifetime.wholeMins * 60L
    val oilStatus = MaintenanceTracker.computeStatus(config, gpsKm, engineSec)
    val items = ServiceSchedule.computeItems(config, gpsKm, engineSec)
    val activeItem = items.firstOrNull { it.kind == selectedKind } ?: items.first()
    val osago = ServiceSchedule.evaluateOsago(config.osagoExpiryEpochDay, todayEpochDay)

    val odoWhole = oilStatus.totalOdometerKm.safeNonNegRoundToInt()
    val odoStr = MaintenanceTracker.formatKmInteger(oilStatus.totalOdometerKm)
    val doneWhole = activeItem.doneKm.safeNonNegRoundToInt()
    val doneKmStr = MaintenanceTracker.formatKmInteger(activeItem.doneKm)
    val intKmStr = MaintenanceTracker.formatKmInteger(activeItem.intervalKm.toDouble())
    val maxIntervalDigits = if (activeItem.kind == MaintenanceItemKind.OIL) 5 else 6

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.cardElevated, MaintCardShape)
            .border(1.dp, palette.cardBorder, MaintCardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                val cleanVehicle = LauncherPrefs.sanitizeVehicleName(vehicleName)
                val headerTitle = if (cleanVehicle.isNotEmpty()) {
                    "ТО $cleanVehicle, Моточасы, Одометр и ОСАГО"
                } else {
                    "ТО авто, Моточасы, Одометр и ОСАГО"
                }
                LacettiText(headerTitle, color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                LacettiText(buildSummaryLine(odoStr, activeItem, doneKmStr, intKmStr), color = palette.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
            }
            Spacer(Modifier.width(8.dp))
            if (undoActive && !driveLockActive) {
                val undoLabel = remember(undoToken) {
                    undoCtrl.activeEntry(SystemClock.elapsedRealtime())?.labelRu ?: tabLabelFor(selectedKind)
                }
                DestructiveUndoChip(
                    onUndo = {
                        restoreMaintenanceFromUndo(undoCtrl, SystemClock.elapsedRealtime()) { prior ->
                            onAction(MaintenanceCardAction.RestoreConfig(prior))
                        }
                        undoActive = false
                        resetHint = null
                    },
                    label = resolveMaintenanceUndoChipLabel(undoLabel),
                    minHeight = CockpitMetrics.HEADER_CHIP_MIN_DP,
                    hitMinHeight = CockpitMetrics.HEADER_CHIP_MIN_DP
                )
            } else {
                Row(
                    modifier = Modifier
                        .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                        .background(if (driveLockActive) palette.cardBg else palette.accentSoft, MaintPillShape)
                        .border(if (driveLockActive) 1.dp else 1.5.dp, if (driveLockActive) palette.cardBorder else palette.accent, MaintPillShape)
                        .destructiveHoldClickable(
                            shape = MaintPillShape,
                            holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                            enabled = !driveLockActive,
                            role = Role.Button,
                            contentDescription = "Отметить ТО выполненным, удерживайте 1 секунду",
                            onShortTap = { if (driveLockActive) onDriveLockBlocked() else resetHint = "Удерживайте 1 сек" },
                            onHoldConfirmed = {
                                if (driveLockActive) {
                                    onDriveLockBlocked()
                                } else {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    undoCtrl.record(
                                        DestructiveUndoKind.OIL_MAINTENANCE,
                                        MaintenanceUndoSnapshot(config, selectedKind),
                                        tabLabelFor(selectedKind),
                                        SystemClock.elapsedRealtime()
                                    )
                                    undoActive = true
                                    undoToken++
                                    onAction(MaintenanceCardAction.MarkDone(selectedKind))
                                    resetHint = "Сброшено"
                                }
                            }
                        )
                        .padding(horizontal = 11.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val markFg = if (driveLockActive) palette.textMuted else palette.accentText
                    CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = markFg, size = 13.dp, strokeWidth = 1.8.dp)
                    LacettiText(resolveMaintenanceResetChipLabel(selectedKind, resetHint), color = markFg, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                for (item in items) {
                    MaintKindTab(tabLabelFor(item.kind), item.kind == selectedKind, item.alertLevel) {
                        selectedKind = item.kind
                        resetHint = null
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            OsagoControlsRow(
                osago = osago,
                enabled = !driveLockActive,
                onDriveLockBlocked = onDriveLockBlocked,
                onOpenDateKeypad = onOpenDateKeypad,
                onClearOsago = {
                    if (driveLockActive) {
                        onDriveLockBlocked()
                    } else {
                        undoCtrl.record(
                            DestructiveUndoKind.OIL_MAINTENANCE,
                            MaintenanceUndoSnapshot(config, selectedKind),
                            "ОСАГО",
                            SystemClock.elapsedRealtime()
                        )
                        undoActive = true
                        undoToken++
                        onAction(MaintenanceCardAction.SetOsagoExpiryEpochDay(0L))
                    }
                }
            ) { epochDay ->
                if (driveLockActive) onDriveLockBlocked() else onAction(MaintenanceCardAction.SetOsagoExpiryEpochDay(epochDay))
            }
        }

        // Row 3: Exact Odometer | 1dp × 26dp divider | Selected Item Done Km (horizontalScroll safe at fontScale 1.35)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText("Одометр:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            MaintPill("$odoStr км", selected = false, emphasized = true, enabled = !driveLockActive, trailingIcon = CockpitIcon.EDIT_PENCIL) {
                if (driveLockActive) onDriveLockBlocked() else {
                    onOpenKeypad(NumericKeypadSpec("Точный пробег (Одометр)", "км", odoWhole, 0, MaintenanceConfig.MAX_ODOMETER_KM.toInt(), 7)) { km ->
                        onAction(MaintenanceCardAction.SetExactOdometerKm(km.toDouble()))
                    }
                }
            }
            MaintPill("−1к", enabled = !driveLockActive) { onAction(MaintenanceCardAction.AdjustOdometerKm(-1_000.0)) }
            MaintPill("−100", enabled = !driveLockActive) { onAction(MaintenanceCardAction.AdjustOdometerKm(-100.0)) }
            MaintPill("+100", enabled = !driveLockActive) { onAction(MaintenanceCardAction.AdjustOdometerKm(+100.0)) }
            MaintPill("+1к", enabled = !driveLockActive) { onAction(MaintenanceCardAction.AdjustOdometerKm(+1_000.0)) }
            Box(Modifier.padding(horizontal = 2.dp).width(1.dp).height(26.dp).background(palette.cardBorder))
            LacettiText("Пройдено:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            MaintPill("$doneKmStr км", selected = false, emphasized = true, enabled = !driveLockActive, trailingIcon = CockpitIcon.EDIT_PENCIL) {
                if (driveLockActive) onDriveLockBlocked() else {
                    onOpenKeypad(NumericKeypadSpec("Пробег: ${activeItem.kind.titleRu}", "км", doneWhole.coerceAtMost(activeItem.kind.maxIntervalKm), 0, activeItem.kind.maxIntervalKm, maxIntervalDigits)) { km ->
                        onAction(MaintenanceCardAction.SetDoneKm(selectedKind, km.toDouble()))
                    }
                }
            }
            if (selectedKind == MaintenanceItemKind.OIL) {
                MaintPill("−500", enabled = !driveLockActive) { onAction(MaintenanceCardAction.AdjustOilDoneKm(-500.0)) }
                MaintPill("+500", enabled = !driveLockActive) { onAction(MaintenanceCardAction.AdjustOilDoneKm(+500.0)) }
            } else {
                MaintRemainingBadge(activeItem)
            }
        }

        // Row 4: Interval Presets | 1dp × 26dp divider | Moto-hours for Oil
        val presets = selectedKind.presetIntervalsKm
        val isCustom = activeItem.intervalKm !in presets
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText("Интервал:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (km in presets) {
                MaintPill(formatPresetKmLabel(km), selected = activeItem.intervalKm == km, enabled = !driveLockActive) {
                    onAction(MaintenanceCardAction.SetIntervalKm(selectedKind, km))
                }
            }
            MaintPill(
                label = if (isCustom) MaintenanceTracker.formatKmInteger(activeItem.intervalKm.toDouble()) else "Свой",
                selected = isCustom,
                enabled = !driveLockActive,
                leadingIcon = if (!isCustom) CockpitIcon.EDIT_PENCIL else null,
                trailingIcon = if (isCustom) CockpitIcon.EDIT_PENCIL else null
            ) {
                if (driveLockActive) onDriveLockBlocked() else {
                    onOpenKeypad(NumericKeypadSpec("Интервал: ${activeItem.kind.titleRu}", "км", activeItem.intervalKm, activeItem.kind.minIntervalKm, activeItem.kind.maxIntervalKm, maxIntervalDigits)) { km ->
                        onAction(MaintenanceCardAction.SetIntervalKm(selectedKind, km))
                    }
                }
            }
            if (selectedKind == MaintenanceItemKind.OIL) {
                Box(Modifier.padding(horizontal = 2.dp).width(1.dp).height(26.dp).background(palette.cardBorder))
                LacettiText("Мч:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                for (h in MaintenanceConfig.INTERVAL_HOURS_OPTIONS) {
                    MaintPill("$h мч", selected = config.serviceIntervalHours == h, enabled = !driveLockActive) {
                        onAction(MaintenanceCardAction.SetOilIntervalHours(h))
                    }
                }
            }
        }
    }
}

@Composable
private fun MaintKindTab(label: String, selected: Boolean, alertLevel: ServiceAlertLevel, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    val dotColor: Color? = when (alertLevel) {
        ServiceAlertLevel.OVERDUE -> palette.danger
        ServiceAlertLevel.WARNING -> palette.warning
        ServiceAlertLevel.OK -> null
    }
    val borderColor = if (selected) palette.accent else dotColor ?: palette.interactiveControlBorder
    val fg = if (selected) palette.accentText else palette.textPrimary
    Row(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .background(if (selected) palette.accentSoft else palette.cardBg, MaintPillShape)
            .border(if (selected) 1.5.dp else 1.dp, borderColor, MaintPillShape)
            .shapeClickable(MaintPillShape, role = Role.Tab, contentDescription = label, selected = selected) { onClick() }
            .padding(horizontal = 11.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(dotColor, CircleShape)
            )
        }
        LacettiText(label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

internal fun buildOsagoDateKeypadSpec(osago: OsagoStatus?): NumericKeypadSpec {
    val validEpochDay = osago?.expiryEpochDay
        ?.takeIf { it in MaintenanceConfig.MIN_OSAGO_EPOCH_DAY..MaintenanceConfig.MAX_OSAGO_EPOCH_DAY }
    val initialDigits = validEpochDay
        ?.let { ServiceSchedule.formatEpochDayRu(it).replace(".", "") }
        ?.takeIf { it.length == 8 && ServiceSchedule.parseDateDigitsToEpochDay(it) != null }
        ?: ""
    return NumericKeypadSpec(
        titleRu = "Дата окончания ОСАГО",
        unitRu = "ДД.ММ.ГГГГ",
        initialValue = validEpochDay?.toInt() ?: 0,
        minValue = 0,
        maxValue = 99_999_999,
        maxDigits = 8,
        inputMode = KeypadInputMode.DATE_DDMMYYYY,
        initialDateDigits = initialDigits
    )
}

@Composable
private fun OsagoControlsRow(
    osago: OsagoStatus?,
    enabled: Boolean,
    onDriveLockBlocked: () -> Unit,
    onOpenDateKeypad: (NumericKeypadSpec, (Long) -> Unit) -> Unit,
    onClearOsago: () -> Unit,
    onSetOsagoEpochDay: (Long) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    var osagoClearHint by remember { mutableStateOf(false) }
    LaunchedEffect(osagoClearHint, enabled) {
        if (!enabled) osagoClearHint = false
        else if (osagoClearHint) { delay(1_800L); osagoClearHint = false }
    }
    val overdue = osago?.alertLevel == ServiceAlertLevel.OVERDUE
    val warning = osago?.alertLevel == ServiceAlertLevel.WARNING
    val label = if (osago != null) {
        val dateStr = ServiceSchedule.formatEpochDayRu(osago.expiryEpochDay)
        val suffix = if (osago.daysRemaining <= 0L) "просроч." else "${osago.daysRemaining}д"
        "ОСАГО: $dateStr ($suffix)"
    } else {
        "ОСАГО: задать"
    }
    val bg = if (!enabled) palette.cardBg else if (overdue) palette.danger else if (osago != null) palette.accentSoft else palette.cardBg
    val fg = if (!enabled) palette.textMuted else if (overdue) palette.onDanger else if (osago != null) palette.textHero else palette.textPrimary
    val border = if (!enabled) palette.cardBorder else if (overdue) palette.danger else if (warning) palette.warning else if (osago != null) palette.accent else palette.interactiveControlBorder

    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier
                .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                .background(bg, MaintPillShape)
                .border(1.5.dp, border, MaintPillShape)
                .shapeClickable(MaintPillShape, enabled = enabled, role = Role.Button, contentDescription = "Указать дату окончания ОСАГО") {
                    onOpenDateKeypad(buildOsagoDateKeypadSpec(osago)) { newEpochDay -> onSetOsagoEpochDay(newEpochDay) }
                }
                .padding(horizontal = 10.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText(label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
            CockpitVectorIcon(icon = CockpitIcon.EDIT_PENCIL, tint = fg, size = 12.dp, strokeWidth = 1.6.dp)
        }
        if (osago != null) {
            Box(
                modifier = Modifier
                    .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                    .widthIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                    .background(if (osagoClearHint && enabled) palette.danger else palette.cardBg, MaintPillShape)
                    .border(
                        1.dp,
                        when {
                            !enabled -> palette.cardBorder
                            osagoClearHint -> palette.danger
                            else -> palette.interactiveControlBorder
                        },
                        MaintPillShape
                    )
                    .destructiveHoldClickable(
                        shape = MaintPillShape,
                        holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                        enabled = true,
                        role = Role.Button,
                        contentDescription = "Очистить дату ОСАГО, удерживайте 1 секунду",
                        onShortTap = { if (!enabled) onDriveLockBlocked() else osagoClearHint = true },
                        onHoldConfirmed = {
                            if (!enabled) {
                                onDriveLockBlocked()
                            } else {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                osagoClearHint = false
                                onClearOsago()
                            }
                        }
                    )
                    .padding(horizontal = if (osagoClearHint && enabled) 10.dp else 12.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                if (osagoClearHint && enabled) {
                    LacettiText("Удерж. 1с", color = palette.onDanger, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                } else {
                    CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = if (!enabled) palette.textMuted else palette.textPrimary, size = 12.dp, strokeWidth = 1.8.dp)
                }
            }
        }
    }
}

@Composable
private fun MaintRemainingBadge(item: MaintenanceItemStatus) {
    val palette = LocalLacettiPalette.current
    val overdue = item.alertLevel == ServiceAlertLevel.OVERDUE
    val warning = item.alertLevel == ServiceAlertLevel.WARNING
    val text = if (item.remainingKm > 0.0) {
        "Ост: ${MaintenanceTracker.formatKmInteger(item.remainingKm)} км"
    } else {
        "Просроч: +${MaintenanceTracker.formatKmInteger(abs(item.remainingKm))} км"
    }
    Box(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .background(if (overdue) palette.danger else palette.cardBg, MaintPillShape)
            .border(1.dp, if (overdue) palette.danger else if (warning) palette.warning else palette.cardBorder, MaintPillShape)
            .padding(horizontal = 9.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = text,
            color = if (overdue) palette.onDanger else if (warning) palette.textHero else palette.textSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
        )
    }
}

@Composable
private fun MaintPill(
    label: String,
    selected: Boolean = false,
    emphasized: Boolean = false,
    enabled: Boolean = true,
    leadingIcon: CockpitIcon? = null,
    trailingIcon: CockpitIcon? = null,
    contentDesc: String? = null,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val border = if (!enabled) palette.cardBorder else if (selected) palette.accent else if (emphasized) palette.accent else palette.interactiveControlBorder
    val fg = if (!enabled) palette.textMuted else if (selected) palette.accentText else if (emphasized) palette.textHero else palette.textPrimary
    val bgColor = if (enabled && (selected || emphasized)) palette.accentSoft else palette.cardBg
    Row(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .widthIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .background(bgColor, MaintPillShape)
            .border(if (enabled && (selected || emphasized)) 1.5.dp else 1.dp, border, MaintPillShape)
            .shapeClickable(MaintPillShape, enabled = enabled, role = Role.Button, contentDescription = contentDesc ?: label, selected = selected) { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            CockpitVectorIcon(icon = leadingIcon, tint = fg, size = 12.dp, strokeWidth = 1.6.dp)
        }
        if (label.isNotEmpty()) {
            LacettiText(
                text = label,
                color = fg,
                fontSize = if (emphasized) 12.sp else 11.sp,
                fontWeight = if (emphasized) FontWeight.ExtraBold else FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                tabularNums = true
            )
        }
        if (trailingIcon != null) {
            CockpitVectorIcon(icon = trailingIcon, tint = fg, size = 12.dp, strokeWidth = 1.6.dp)
        }
    }
}

private fun tabLabelFor(kind: MaintenanceItemKind): String = when (kind) {
    MaintenanceItemKind.OIL -> "Масло"
    MaintenanceItemKind.GRM -> "ГРМ"
    MaintenanceItemKind.PLUGS_FILTERS -> "Свечи"
    MaintenanceItemKind.BRAKE_FLUID -> "Торм.ж"
}

internal fun resolveMaintenanceResetChipLabel(kind: MaintenanceItemKind, resetHint: String?): String =
    resetHint ?: "Сброс: ${tabLabelFor(kind)} (удерж.)"

internal fun resolveMaintenanceUndoChipLabel(itemLabelRu: String): String =
    "Отменить: $itemLabelRu"

internal fun formatPresetKmLabel(km: Int): String =
    if (km % 1000 == 0) "${km / 1000}к" else "${km / 1000}.${(km % 1000) / 100}к"

private fun Double.safeNonNegRoundToInt(): Int =
    if (isFinite()) roundToInt().coerceAtLeast(0) else 0

internal fun buildSummaryLine(odoStr: String, item: MaintenanceItemStatus, doneKmStr: String, intKmStr: String): String {
    val base = "Одометр: $odoStr км • ${tabLabelFor(item.kind)}: $doneKmStr / $intKmStr км"
    return when {
        item.doneHours != null && item.intervalHours != null ->
            "$base • ${item.doneHours.safeNonNegRoundToInt()} / ${item.intervalHours} мч"
        item.remainingKm > 0.0 ->
            "$base • ост. ${MaintenanceTracker.formatKmInteger(item.remainingKm)} км"
        else ->
            "$base • просрочено (+${MaintenanceTracker.formatKmInteger(abs(item.remainingKm))} км)"
    }
}
