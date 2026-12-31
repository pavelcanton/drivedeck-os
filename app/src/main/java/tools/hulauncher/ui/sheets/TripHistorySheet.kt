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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tools.hulauncher.automotive.FuelEconomyEstimator
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.ParkedPin
import tools.hulauncher.automotive.TripHistoryEntry
import tools.hulauncher.automotive.TripHistoryLedger
import tools.hulauncher.automotive.TripHistoryPeriodSummary
import tools.hulauncher.automotive.TripHistorySnapshot
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.ScrollEdgeOverlay
import tools.hulauncher.ui.components.isValidScrollMaxValue
import tools.hulauncher.ui.components.destructiveHoldClickable
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TripSheetShape = RoundedCornerShape(22.dp)
private val TripCardShape = RoundedCornerShape(14.dp)
private val TripPillShape = RoundedCornerShape(11.dp)
private val TRIP_DATE_FMT = DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.ROOT)

internal fun formatTripDurationRu(durationSec: Long): String {
    val safeMin = (durationSec.coerceAtLeast(0L) / 60L)
    val h = safeMin / 60L
    val m = safeMin % 60L
    return if (h > 0L) "$h ч $m м" else "$m мин"
}

internal fun formatTripTimestampRu(epochMs: Long): String = runCatching {
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(TRIP_DATE_FMT)
}.getOrDefault("—")

/**
 * Offline 30-trip history ledger + automatic Last-Parked GPS pin modal with distance/compass
 * bearing and 1-tap route-back.
 */
@Composable
fun TripHistorySheet(
    snapshot: TripHistorySnapshot,
    telemetry: TelemetryState,
    nowEpochMs: Long,
    driveLockActive: Boolean,
    onSaveParkedPinNow: () -> Unit,
    onRouteToParkedPin: (ParkedPin) -> Unit,
    onOpenParkedInYandex: (ParkedPin) -> Unit,
    onClearParkedPin: () -> Unit,
    onClearTrips: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    fillups: List<FuelFillupRecord> = emptyList(),
    preferredNavLabel: String = "Я.Карты",
    onDriveLockBlocked: () -> Unit = {},
    onExportTripsCsv: (suspend () -> String)? = null
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrollState = rememberScrollState()
    var exportingCsv by remember { mutableStateOf(false) }
    var exportCsvStatus by remember { mutableStateOf<String?>(null) }
    var clearTripsHint by remember { mutableStateOf(false) }
    LaunchedEffect(clearTripsHint) { if (clearTripsHint) { delay(1_800L); clearTripsHint = false } }
    val periodSummary = remember(snapshot.trips, fillups) {
        val fallbackFuel = FuelEconomyEstimator.averageManualLPer100Km(fillups)
        TripHistoryLedger.computePeriodSummary(snapshot.trips, fallbackFuel)
    }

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
                .background(palette.modalCardBg, TripSheetShape)
                .border(1.dp, palette.cardBorder, TripSheetShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    LacettiText("Журнал поездок (${snapshot.trips.size}/${TripHistoryLedger.MAX_TRIPS}) и Парковка", color = palette.textHero, fontSize = 15.5.sp, fontWeight = FontWeight.ExtraBold, tabularNums = true)
                    LacettiText(
                        text = exportCsvStatus ?: "Автоматическая метка парковки при остановке и автоархив поездок",
                        color = if (exportCsvStatus != null) palette.accentText else palette.textSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onExportTripsCsv != null && (snapshot.trips.isNotEmpty() || fillups.isNotEmpty())) {
                        TripActionPill(
                            label = if (exportingCsv) "Экспорт…" else "Экспорт CSV",
                            highlighted = true,
                            enabled = !exportingCsv,
                            visuallyDisabled = exportingCsv || driveLockActive
                        ) {
                            if (driveLockActive) {
                                onDriveLockBlocked()
                            } else if (!exportingCsv) {
                                exportingCsv = true
                                scope.launch {
                                    try {
                                        exportCsvStatus = onExportTripsCsv()
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (_: Exception) {
                                        exportCsvStatus = "Ошибка экспорта CSV"
                                    } finally {
                                        exportingCsv = false
                                    }
                                }
                            }
                        }
                    }
                    if (snapshot.trips.isNotEmpty()) {
                        val clearBorder = when {
                            driveLockActive -> palette.cardBorder
                            clearTripsHint -> palette.warning
                            else -> palette.interactiveControlBorder
                        }
                        Box(
                            modifier = Modifier
                                .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                                .background(palette.cardElevated, TripPillShape)
                                .border(1.dp, clearBorder, TripPillShape)
                                .destructiveHoldClickable(
                                    shape = TripPillShape,
                                    holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                                    enabled = true,
                                    role = Role.Button,
                                    contentDescription = "Очистить журнал поездок, удерживайте 1 секунду",
                                    onShortTap = { if (driveLockActive) onDriveLockBlocked() else clearTripsHint = true },
                                    onHoldConfirmed = {
                                        if (driveLockActive) {
                                            onDriveLockBlocked()
                                        } else {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            clearTripsHint = false
                                            onClearTrips()
                                        }
                                    }
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            LacettiText(
                                text = if (!driveLockActive && clearTripsHint) "Удерж. 1с" else "Очистить (удерж.)",
                                color = when {
                                    driveLockActive -> palette.textMuted
                                    clearTripsHint -> palette.warning
                                    else -> palette.textPrimary
                                },
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(rememberAccentSheenBrush(palette), TripPillShape)
                            .border(1.dp, palette.accent, TripPillShape)
                            .shapeClickable(TripPillShape, role = Role.Button, contentDescription = "Закрыть журнал поездок") { onClose() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                        LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
            }

            ParkedPinCard(
                pin = snapshot.parkedPin,
                telemetry = telemetry,
                nowEpochMs = nowEpochMs,
                driveLockActive = driveLockActive,
                preferredNavLabel = preferredNavLabel,
                onSaveNow = { if (driveLockActive) onDriveLockBlocked() else onSaveParkedPinNow() },
                onRouteMinimap = onRouteToParkedPin,
                onOpenYandex = onOpenParkedInYandex,
                onClear = { if (driveLockActive) onDriveLockBlocked() else onClearParkedPin() }
            )

            if (periodSummary.tripCount > 0) {
                TripPeriodSummaryStrip(periodSummary)
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (snapshot.trips.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(palette.cardElevated, TripCardShape)
                            .border(1.dp, palette.cardBorder, TripCardShape)
                            .padding(18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText(
                            text = "Журнал пуст. Завершённые поездки (≥ 0.2 км и ≥ 30 сек) сохраняются автоматически при сбросе счётчика.",
                            color = palette.textSecondary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                            .then(if (isValidScrollMaxValue(scrollState.maxValue)) Modifier.padding(end = 6.dp) else Modifier),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for (trip in snapshot.trips) {
                            TripEntryRow(trip)
                        }
                    }
                    ScrollEdgeOverlay(scrollState, palette.modalCardBg, palette.accentText, Modifier.matchParentSize())
                }
            }
        }
    }
}

@Composable
private fun TripPeriodSummaryStrip(summary: TripHistoryPeriodSummary) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, TripCardShape)
            .border(1.dp, palette.cardBorder, TripCardShape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TripSummaryMetric("Пробег (${summary.tripCount})", String.format(Locale.ROOT, "%.1f км", summary.totalDistanceKm), palette.accentText)
        TripSummaryMetric("Время", formatTripDurationRu(summary.totalDurationSec), palette.textHero)
        TripSummaryMetric("Ср. скорость", "${summary.weightedAvgSpeedKmh.toInt()} км/ч", palette.textHero)
        val fuelText = summary.estimatedFuelLiters?.let { String.format(Locale.ROOT, "%.1f л", it) } ?: "—"
        TripSummaryMetric("Топливо (оц.)", fuelText, palette.textHero)
    }
}

@Composable
private fun TripSummaryMetric(label: String, value: String, valueColor: androidx.compose.ui.graphics.Color) {
    val palette = LocalLacettiPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        LacettiText(label, color = palette.textSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        LacettiText(value, color = valueColor, fontSize = 13.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, tabularNums = true)
    }
}

@Composable
private fun ParkedPinCard(
    pin: ParkedPin?,
    telemetry: TelemetryState,
    nowEpochMs: Long,
    driveLockActive: Boolean,
    preferredNavLabel: String,
    onSaveNow: () -> Unit,
    onRouteMinimap: (ParkedPin) -> Unit,
    onOpenYandex: (ParkedPin) -> Unit,
    onClear: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    var clearPinHint by remember { mutableStateOf(false) }
    LaunchedEffect(clearPinHint, driveLockActive) {
        if (driveLockActive) {
            clearPinHint = false
        } else if (clearPinHint) {
            delay(1_800L)
            clearPinHint = false
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, TripCardShape)
            .border(1.dp, if (pin != null) palette.accent.copy(alpha = 0.65f) else palette.cardBorder, TripCardShape)
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            LacettiText(
                text = if (pin != null) "Последняя парковка: ${pin.label}" else "Метка парковки не задана",
                color = palette.textHero,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val detail = if (pin != null) {
                val age = TripHistoryLedger.formatParkedAgeRu(pin.parkedAtEpochMs, nowEpochMs)
                val dist = if (telemetry.hasFix) {
                    TripHistoryLedger.formatDistanceAndBearingToPinRu(pin, telemetry.lat, telemetry.lon)
                } else null
                if (dist != null) "$dist • $age" else String.format(Locale.US, "%.4f, %.4f • %s", pin.lat, pin.lon, age)
            } else {
                "Сохраняется автоматически при остановке или кнопкой «Запомнить здесь»"
            }
            LacettiText(detail, color = palette.textSecondary, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
        }
        Spacer(Modifier.width(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (pin != null) {
                TripActionPill("На карту", highlighted = true) { onRouteMinimap(pin) }
                TripActionPill(preferredNavLabel, highlighted = false) { onOpenYandex(pin) }
                val pinBorder = if (clearPinHint && !driveLockActive) palette.warning else if (driveLockActive) palette.cardBorder else palette.interactiveControlBorder
                Box(
                    modifier = Modifier
                        .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                        .background(palette.cardBg, TripPillShape)
                        .border(1.dp, pinBorder, TripPillShape)
                        .destructiveHoldClickable(
                            shape = TripPillShape,
                            holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                            enabled = true,
                            role = Role.Button,
                            contentDescription = "Сбросить метку парковки, удерживайте 1 секунду",
                            onShortTap = { if (driveLockActive) onClear() else clearPinHint = true },
                            onHoldConfirmed = {
                                if (driveLockActive) {
                                    onClear()
                                } else {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    clearPinHint = false
                                    onClear()
                                }
                            }
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    LacettiText(
                        text = if (clearPinHint && !driveLockActive) "Удерж. 1с" else "Сброс (удерж.)",
                        color = when {
                            driveLockActive -> palette.textMuted
                            clearPinHint -> palette.warning
                            else -> palette.textPrimary
                        },
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
            } else {
                val canSave = telemetry.hasFix && !driveLockActive
                TripActionPill("Запомнить здесь", highlighted = canSave, enabled = telemetry.hasFix || driveLockActive, visuallyDisabled = !canSave, onClick = onSaveNow)
            }
        }
    }
}

@Composable
private fun TripEntryRow(trip: TripHistoryEntry) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, TripCardShape)
            .border(1.dp, palette.cardBorder, TripCardShape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val labelSuffix = if (trip.endLabel.isNotBlank()) " • ${trip.endLabel}" else ""
            LacettiText(
                text = "${formatTripTimestampRu(trip.endedAtEpochMs)}$labelSuffix",
                color = palette.textHero,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                tabularNums = true
            )
            val fuelSuffix = trip.avgFuelLPer100Km?.let { String.format(Locale.ROOT, " • %.1f л/100", it) } ?: ""
            LacettiText(
                text = "Время ${formatTripDurationRu(trip.durationSec)} • Ср. ${trip.avgSpeedKmh.toInt()} / Макс. ${trip.maxSpeedKmh.toInt()} км/ч$fuelSuffix",
                color = palette.textSecondary,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                tabularNums = true
            )
        }
        Spacer(Modifier.width(8.dp))
        LacettiText(
            text = String.format(Locale.ROOT, "%.1f км", trip.distanceKm),
            color = palette.accentText,
            fontSize = 15.sp,
            fontWeight = FontWeight.Black,
            tabularNums = true
        )
    }
}

@Composable
private fun TripActionPill(
    label: String,
    highlighted: Boolean,
    enabled: Boolean = true,
    visuallyDisabled: Boolean = !enabled,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val muted = !enabled || visuallyDisabled
    Box(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (highlighted && !muted) palette.accentSoft else palette.cardBg, TripPillShape)
            .border(1.dp, if (muted) palette.cardBorder else if (highlighted) palette.accent else palette.interactiveControlBorder, TripPillShape)
            .shapeClickable(TripPillShape, enabled = enabled, role = Role.Button, contentDescription = label) { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (muted) palette.textMuted else if (highlighted) palette.accentText else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}
