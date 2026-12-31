package tools.hulauncher.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.delay
import tools.hulauncher.automotive.DtcEntry
import tools.hulauncher.automotive.DtcSeverity
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.FuelEconomyEstimator
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.ScrollEdgeOverlay
import tools.hulauncher.ui.components.destructiveHoldClickable
import tools.hulauncher.ui.components.isValidScrollMaxValue
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import java.util.Locale
import kotlin.math.abs

private val ObdSheetShape = RoundedCornerShape(22.dp)
private val ObdCardShape = RoundedCornerShape(14.dp)
private val ObdPillShape = RoundedCornerShape(11.dp)
private val ObdBadgeShape = RoundedCornerShape(7.dp)
private val DISPLACEMENT_PRESETS_L = listOf(1.4, 1.6, 1.8, 2.0)
private val QUICK_FILLUP_LITERS = listOf(20.0, 30.0, 40.0, 50.0)
private const val MAX_SHOWN_FILLUPS = 8

@androidx.compose.runtime.Immutable
internal data class FuelInstantMemoKey(
    val rpm: Int?,
    val intakeMapKpa: Int?,
    val intakeTempC: Int?,
    val obdSpeedKmh: Int?,
    val hasLiveReadings: Boolean,
    val currentSpeedKmhBits: Long,
    val fuelCalibration: FuelCalibration
)

internal fun buildFuelInstantMemoKey(
    obd: ObdLiveState,
    currentSpeedKmh: Double,
    fuelCalibration: FuelCalibration
): FuelInstantMemoKey = FuelInstantMemoKey(
    rpm = obd.rpm,
    intakeMapKpa = obd.intakeMapKpa,
    intakeTempC = obd.intakeTempC,
    obdSpeedKmh = obd.speedKmh,
    hasLiveReadings = obd.hasLiveReadings,
    currentSpeedKmhBits = java.lang.Double.doubleToRawLongBits(currentSpeedKmh),
    fuelCalibration = fuelCalibration
)

internal fun formatFillupHistoryHeaderRu(totalCount: Int, maxShown: Int = MAX_SHOWN_FILLUPS): String =
    if (totalCount > maxShown) "История заправок (показано $maxShown из $totalCount)"
    else "История заправок ($totalCount)"

/**
 * Strictly read-only OBD-II Mode 03 DTC viewer (NEVER Mode 04 clear) + Speed-Density / manual
 * fill-up fuel economy estimator sheet.
 */
@Composable
fun ObdDtcAndFuelSheet(
    obd: ObdLiveState,
    currentSpeedKmh: Double,
    currentOdometerKm: Double,
    fuelCalibration: FuelCalibration,
    fillups: List<FuelFillupRecord>,
    driveLockActive: Boolean,
    onRequestDtcScan: () -> Unit,
    onEnableObd: () -> Unit,
    onOpenCarScanner: () -> Unit,
    onUpdateFuelCalibration: (FuelCalibration) -> Unit,
    onAddFillup: (odometerKm: Double, liters: Double) -> Unit,
    onClearFillups: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onDriveLockBlocked: () -> Unit = {},
    onOpenBluetoothSettings: () -> Unit = {},
    obdPermissionDenied: Boolean = false,
    obdPrefEnabled: Boolean = obd.enabled || obdPermissionDenied
) {
    val palette = LocalLacettiPalette.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    var tabIndex by remember { mutableIntStateOf(0) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.modalScrim)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.modalCardBg, ObdSheetShape)
                .border(1.dp, palette.cardBorder, ObdSheetShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    ObdTabPill("Ошибки ЭБУ (Mode 03)", selected = tabIndex == 0) { tabIndex = 0 }
                    ObdTabPill("Расход топлива", selected = tabIndex == 1) { tabIndex = 1 }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(palette.cardElevated, ObdPillShape)
                            .border(1.dp, if (driveLockActive) palette.cardBorder else palette.interactiveControlBorder, ObdPillShape)
                            .shapeClickable(ObdPillShape, enabled = true, role = Role.Button, contentDescription = "Открыть Car Scanner") {
                                if (driveLockActive) onDriveLockBlocked() else onOpenCarScanner()
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LacettiText("Car Scanner", color = if (driveLockActive) palette.textMuted else palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        CockpitVectorIcon(icon = CockpitIcon.EXTERNAL_ARROW, tint = if (driveLockActive) palette.textMuted else palette.accentText, size = 12.dp)
                    }
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(rememberAccentSheenBrush(palette), ObdPillShape)
                            .border(1.dp, palette.accent, ObdPillShape)
                            .shapeClickable(ObdPillShape, role = Role.Button, contentDescription = "Закрыть диагностику OBD") { onClose() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                        LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    }
                }
            }

            if (tabIndex == 0) {
                DtcReadOnlyTab(
                    obd = obd,
                    obdPrefEnabled = obdPrefEnabled,
                    obdPermissionDenied = obdPermissionDenied,
                    driveLockActive = driveLockActive,
                    onRequestDtcScan = { if (driveLockActive) onDriveLockBlocked() else onRequestDtcScan() },
                    onEnableObd = { if (driveLockActive) onDriveLockBlocked() else onEnableObd() },
                    onOpenBluetoothSettings = { if (driveLockActive) onDriveLockBlocked() else onOpenBluetoothSettings() },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            } else {
                FuelEconomyTab(
                    obd = obd,
                    currentSpeedKmh = currentSpeedKmh,
                    currentOdometerKm = currentOdometerKm,
                    fuelCalibration = fuelCalibration,
                    fillups = fillups,
                    driveLockActive = driveLockActive,
                    onUpdateFuelCalibration = onUpdateFuelCalibration,
                    onAddFillup = onAddFillup,
                    onClearFillups = onClearFillups,
                    onDriveLockBlocked = onDriveLockBlocked,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun DtcReadOnlyTab(
    obd: ObdLiveState,
    obdPrefEnabled: Boolean,
    obdPermissionDenied: Boolean,
    driveLockActive: Boolean,
    onRequestDtcScan: () -> Unit,
    onEnableObd: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val scrollState = rememberScrollState()
    val permBlocked = obdPrefEnabled && obdPermissionDenied
    val diagSuffix = if (!permBlocked && obd.enabled && obd.status != ObdConnectionStatus.CONNECTED && obd.diagReason != ObdDiagReason.NONE) {
        val gatt = if (obd.lastGattStatus != 0) " (GATT ${obd.lastGattStatus})" else ""
        " • ${obd.diagReason.causeRu}$gatt"
    } else ""
    val statusLine = if (permBlocked) {
        "Статус ELM327: Нет разрешения Bluetooth (Устройства поблизости) • Найдено кодов: ${obd.dtcEntries.size}"
    } else {
        "Статус ELM327: ${obd.status.labelRu}$diagSuffix • Найдено кодов: ${obd.dtcEntries.size}"
    }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.cardElevated, ObdCardShape)
                .border(1.dp, if (permBlocked) palette.warning else palette.cardBorder, ObdCardShape)
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                LacettiText(
                    text = "Чтение ошибок ЭБУ (только чтение • без сброса Check)",
                    color = palette.textHero,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold
                )
                LacettiText(
                    text = statusLine,
                    color = if (permBlocked) palette.warning else palette.textSecondary,
                    fontSize = 11.5.sp,
                    tabularNums = true
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (permBlocked) {
                    ObdTabPill("Настройки BT", selected = false, enabled = true, visuallyDisabled = driveLockActive, onClick = onOpenBluetoothSettings)
                    ObdTabPill("Разрешить BT", selected = true, enabled = true, visuallyDisabled = driveLockActive, onClick = onEnableObd)
                } else {
                    if (obd.enabled && obd.status != ObdConnectionStatus.CONNECTED && obd.diagReason.showBluetoothSettings) {
                        ObdTabPill("Настройки BT", selected = false, enabled = true, visuallyDisabled = driveLockActive, onClick = onOpenBluetoothSettings)
                    }
                    if (!obdPrefEnabled && !obd.enabled) {
                        ObdTabPill("Вкл. OBD", selected = true, enabled = true, visuallyDisabled = driveLockActive, onClick = onEnableObd)
                    } else {
                        val canScan = obd.status == ObdConnectionStatus.CONNECTED && !obd.dtcScanInProgress
                        ObdTabPill(
                            label = if (obd.dtcScanInProgress) "Чтение…" else "Считать DTC",
                            selected = true,
                            enabled = driveLockActive || canScan,
                            visuallyDisabled = driveLockActive || !canScan,
                            onClick = onRequestDtcScan
                        )
                    }
                }
            }
        }

        val errorBanner = resolveDtcErrorBannerText(obd)
        if (errorBanner != null && obd.dtcEntries.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.cardElevated, ObdCardShape)
                    .border(1.5.dp, palette.danger, ObdCardShape)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                LacettiText(errorBanner, color = palette.danger, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (obd.dtcEntries.isEmpty()) {
                val borderColor = when {
                    permBlocked -> palette.warning
                    errorBanner != null -> palette.danger
                    obd.lastDtcScanEpochMs > 0L && obd.milOn == true -> palette.warning
                    else -> palette.cardBorder
                }
                val textColor = when {
                    permBlocked -> palette.warning
                    errorBanner != null -> palette.danger
                    obd.lastDtcScanEpochMs > 0L && obd.milOn == true -> palette.warning
                    else -> palette.textSecondary
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(palette.cardElevated, ObdCardShape)
                        .border(1.dp, borderColor, ObdCardShape)
                        .padding(18.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val emptyMsg = resolveDtcEmptyMessage(obd, obdPermissionDenied, obdPrefEnabled)
                    LacettiText(emptyMsg, color = textColor, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                        .then(if (isValidScrollMaxValue(scrollState.maxValue)) Modifier.padding(end = 6.dp) else Modifier),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (entry in obd.dtcEntries) {
                        DtcEntryRow(entry)
                    }
                }
                ScrollEdgeOverlay(scrollState, palette.modalCardBg, palette.accentText, Modifier.matchParentSize())
            }
        }
    }
}

internal fun resolveDtcErrorBannerText(obd: ObdLiveState): String? {
    val err = obd.dtcScanError?.trim()
    if (!obd.enabled || obd.dtcScanInProgress || err.isNullOrEmpty()) return null
    return "Ошибка чтения DTC (Mode 03): $err. Проверьте зажигание и повторите."
}

internal fun resolveDtcEmptyMessage(obd: ObdLiveState): String =
    resolveDtcEmptyMessage(obd, obdPermissionDenied = false, obdPrefEnabled = obd.enabled)

internal fun resolveDtcEmptyMessage(
    obd: ObdLiveState,
    obdPermissionDenied: Boolean,
    obdPrefEnabled: Boolean = obd.enabled || obdPermissionDenied
): String = when {
    obdPrefEnabled && obdPermissionDenied ->
        "Нет разрешения Bluetooth (Устройства поблизости). Нажмите «Разрешить BT» или откройте «Настройки BT» для подключения ELM327."
    !obdPrefEnabled && !obd.enabled -> "OBD-II отключён. Нажмите «Вкл. OBD», чтобы подключиться к ELM327."
    obd.dtcScanInProgress -> "Выполняется чтение кодов неисправностей (Mode 03)…"
    resolveDtcErrorBannerText(obd) != null -> resolveDtcErrorBannerText(obd)!!
    obd.status != ObdConnectionStatus.CONNECTED -> {
        val cause = if (obd.diagReason != ObdDiagReason.NONE) {
            val gatt = if (obd.lastGattStatus != 0) " (GATT ${obd.lastGattStatus})" else ""
            " — ${obd.diagReason.causeRu}$gatt"
        } else ""
        "ELM327: ${obd.status.labelRu}$cause. Подключите адаптер для чтения кодов ошибок (Mode 03)."
    }
    obd.lastDtcScanEpochMs > 0L && obd.milOn == true ->
        "Индикатор Check Engine активен, но коды Mode 03 не возвращены. Проверьте ЭБУ через Car Scanner."
    obd.lastDtcScanEpochMs > 0L -> "Ошибок ЭБУ (Mode 03) не обнаружено. Все системы в норме."
    else -> "Нажмите «Считать DTC» для безопасного чтения кодов ошибок из ЭБУ. Для сброса используйте Car Scanner."
}

@Composable
private fun DtcEntryRow(entry: DtcEntry) {
    val palette = LocalLacettiPalette.current
    val sevColor = when (entry.severity) {
        DtcSeverity.CRITICAL -> palette.danger
        DtcSeverity.WARN -> palette.warning
        DtcSeverity.INFO -> palette.accentText
    }
    val badgeBg = if (palette.isNight && entry.severity == DtcSeverity.CRITICAL) {
        Color(0xFF3A1219)
    } else {
        sevColor.copy(alpha = 0.16f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, ObdCardShape)
            .border(1.dp, sevColor.copy(alpha = 0.65f), ObdCardShape)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .background(badgeBg, ObdBadgeShape)
                .border(1.dp, sevColor, ObdBadgeShape)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(entry.code, color = sevColor, fontSize = 13.5.sp, fontWeight = FontWeight.Black, tabularNums = true)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            LacettiText(entry.titleRu, color = palette.textHero, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LacettiText(entry.adviceRu, color = palette.textSecondary, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun FuelEconomyTab(
    obd: ObdLiveState,
    currentSpeedKmh: Double,
    currentOdometerKm: Double,
    fuelCalibration: FuelCalibration,
    fillups: List<FuelFillupRecord>,
    driveLockActive: Boolean,
    onUpdateFuelCalibration: (FuelCalibration) -> Unit,
    onAddFillup: (odometerKm: Double, liters: Double) -> Unit,
    onClearFillups: () -> Unit,
    onDriveLockBlocked: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val scrollState = rememberScrollState()
    var clearFillupsHint by remember { mutableStateOf(false) }
    LaunchedEffect(clearFillupsHint, driveLockActive) {
        if (driveLockActive) clearFillupsHint = false
        else if (clearFillupsHint) { delay(1_800L); clearFillupsHint = false }
    }
    val instantKey = buildFuelInstantMemoKey(obd, currentSpeedKmh, fuelCalibration)
    val instant = remember(instantKey) {
        obd.estimateFuelReading(currentSpeedKmh, fuelCalibration)
    }
    val avgManual = remember(fillups) { FuelEconomyEstimator.averageManualLPer100Km(fillups) }
    val safeCal = fuelCalibration.normalized()

    Box(modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                .then(if (isValidScrollMaxValue(scrollState.maxValue)) Modifier.padding(end = 6.dp) else Modifier),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .background(palette.cardElevated, ObdCardShape)
                        .border(1.dp, palette.cardBorder, ObdCardShape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    LacettiText("Мгновенный (OBD Speed-Density)", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    LacettiText(
                        text = instant?.formatPrimaryRu() ?: "Нет данных MAP/RPM",
                        color = if (instant != null) palette.accentText else palette.textMuted,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Black,
                        tabularNums = true
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .background(palette.cardElevated, ObdCardShape)
                        .border(1.dp, palette.cardBorder, ObdCardShape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    LacettiText("Средний по заправкам (${fillups.size})", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    LacettiText(
                        text = avgManual?.let { String.format(Locale.ROOT, "%.1f л/100", it) } ?: "Нужно ≥ 2 заправки",
                        color = if (avgManual != null) palette.success else palette.textMuted,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Black,
                        tabularNums = true
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.cardElevated, ObdCardShape)
                    .border(1.dp, palette.cardBorder, ObdCardShape)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText("Объём двигателя (для MAP расчёта):", color = palette.textPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (disp in DISPLACEMENT_PRESETS_L) {
                        val active = abs(safeCal.displacementLiters - disp) < 0.05
                        ObdTabPill(String.format(Locale.ROOT, "%.1f л", disp), selected = active, enabled = true, visuallyDisabled = driveLockActive) {
                            if (driveLockActive) onDriveLockBlocked() else onUpdateFuelCalibration(safeCal.copy(displacementLiters = disp))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.cardElevated, ObdCardShape)
                    .border(1.dp, palette.cardBorder, ObdCardShape)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    LacettiText("Записать полную заправку (одометр ${currentOdometerKm.toInt()} км)", color = palette.textHero, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, tabularNums = true)
                    LacettiText(
                        text = if (driveLockActive) "Запись заправки доступна на стоянке" else "Нажмите объём залитого топлива для расчёта л/100 км",
                        color = palette.textSecondary,
                        fontSize = 11.sp
                    )
                }
                Spacer(Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (liters in QUICK_FILLUP_LITERS) {
                        ObdTabPill("+${liters.toInt()} л", selected = false, enabled = true, visuallyDisabled = driveLockActive) {
                            if (driveLockActive) onDriveLockBlocked() else onAddFillup(currentOdometerKm, liters)
                        }
                    }
                }
            }

            if (fillups.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LacettiText(formatFillupHistoryHeaderRu(fillups.size, MAX_SHOWN_FILLUPS), color = palette.textSecondary, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                    val clearBg = if (!driveLockActive && clearFillupsHint) palette.accentSoft else palette.cardBg
                    val clearBorder = when {
                        driveLockActive -> palette.cardBorder
                        clearFillupsHint -> palette.accent
                        else -> palette.interactiveControlBorder
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(clearBg, ObdPillShape)
                            .border(1.dp, clearBorder, ObdPillShape)
                            .destructiveHoldClickable(
                                shape = ObdPillShape,
                                holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                                enabled = true,
                                role = Role.Button,
                                contentDescription = "Очистить заправки, удерживайте 1 секунду",
                                onShortTap = { if (driveLockActive) onDriveLockBlocked() else clearFillupsHint = true },
                                onHoldConfirmed = {
                                    if (driveLockActive) {
                                        onDriveLockBlocked()
                                    } else {
                                        clearFillupsHint = false
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onClearFillups()
                                    }
                                }
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText(
                            text = if (!driveLockActive && clearFillupsHint) "Удерживайте 1 с" else "Очистить (удерж.)",
                            color = if (driveLockActive) palette.textMuted else if (clearFillupsHint) palette.accentText else palette.textPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                for (rec in fillups.asReversed().take(MAX_SHOWN_FILLUPS)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(palette.cardElevated, ObdCardShape)
                            .border(1.dp, palette.cardBorder, ObdCardShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LacettiText(
                            text = "${rec.odometerKm.toInt()} км • ${String.format(Locale.ROOT, "%.1f л", rec.liters)}",
                            color = palette.textHero,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            tabularNums = true
                        )
                        LacettiText(
                            text = rec.computedLPer100Km?.let { String.format(Locale.ROOT, "%.1f л/100 км", it) } ?: "Базовая точка",
                            color = if (rec.computedLPer100Km != null) palette.accentText else palette.textMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            tabularNums = true
                        )
                    }
                }
            }
        }
        ScrollEdgeOverlay(scrollState, palette.modalCardBg, palette.accentText, Modifier.matchParentSize())
    }
}

@Composable
private fun ObdTabPill(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    visuallyDisabled: Boolean = !enabled,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val muted = !enabled || visuallyDisabled
    Box(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (selected && !muted) palette.accentSoft else palette.cardElevated, ObdPillShape)
            .border(
                if (selected && !muted) 1.5.dp else 1.dp,
                when {
                    muted -> palette.cardBorder
                    selected -> palette.accent
                    else -> palette.interactiveControlBorder
                },
                ObdPillShape
            )
            .shapeClickable(ObdPillShape, enabled = enabled, role = Role.Button, contentDescription = label, selected = selected) { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (muted) palette.textMuted else if (selected) palette.accentText else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            tabularNums = true
        )
    }
}
