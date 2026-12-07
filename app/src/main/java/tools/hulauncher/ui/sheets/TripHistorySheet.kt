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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.automotive.ParkedPin
import tools.hulauncher.automotive.TripHistoryEntry
import tools.hulauncher.automotive.TripHistoryLedger
import tools.hulauncher.automotive.TripHistorySnapshot
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.ScrollEdgeOverlay
import tools.hulauncher.ui.components.destructiveHoldClickable
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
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
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrollState = rememberScrollState()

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
                    LacettiText("Автоматическая метка парковки при остановке после поездки", color = palette.textSecondary, fontSize = 11.sp)
                }
                Spacer(Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (snapshot.trips.isNotEmpty() && !driveLockActive) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                                .background(palette.cardElevated, TripPillShape)
                                .border(1.dp, palette.cardBorder, TripPillShape)
                                .destructiveHoldClickable(
                                    shape = TripPillShape,
                                    holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                                    role = Role.Button,
                                    contentDescription = "Очистить журнал поездок, удерживайте 1 секунду",
                                    onShortTap = {},
                                    onHoldConfirmed = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onClearTrips()
                                    }
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            LacettiText("Очистить (удерж.)", color = palette.textPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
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
                onSaveNow = onSaveParkedPinNow,
                onRouteMinimap = onRouteToParkedPin,
                onOpenYandex = onOpenParkedInYandex,
                onClear = onClearParkedPin
            )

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
                        modifier = Modifier.fillMaxSize().verticalScroll(scrollState).padding(end = 6.dp),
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
private fun ParkedPinCard(
    pin: ParkedPin?,
    telemetry: TelemetryState,
    nowEpochMs: Long,
    onSaveNow: () -> Unit,
    onRouteMinimap: (ParkedPin) -> Unit,
    onOpenYandex: (ParkedPin) -> Unit,
    onClear: () -> Unit
) {
    val palette = LocalLacettiPalette.current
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
                TripActionPill("Я.Карты", highlighted = false) { onOpenYandex(pin) }
                TripActionPill("Сброс", highlighted = false, onClick = onClear)
            } else {
                TripActionPill("Запомнить здесь", highlighted = telemetry.hasFix, enabled = telemetry.hasFix, onClick = onSaveNow)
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
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (highlighted && enabled) palette.accentSoft else palette.cardBg, TripPillShape)
            .border(1.dp, if (highlighted && enabled) palette.accent else palette.cardBorder, TripPillShape)
            .shapeClickable(TripPillShape, enabled = enabled, role = Role.Button, contentDescription = label) { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (!enabled) palette.textMuted else if (highlighted) palette.accentText else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}
