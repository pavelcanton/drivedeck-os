package tools.hulauncher.ui.components

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import tools.hulauncher.domain.EmergencyAudioGuard
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.EngineWarmupTracker
import tools.hulauncher.domain.FatigueReminderState
import tools.hulauncher.domain.FatigueRestTracker
import tools.hulauncher.domain.OverspeedAudioGuard
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.WarmupEvent
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.service.ChimePattern
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import kotlin.math.roundToInt

private val BANNER_CARD_SHAPE = RoundedCornerShape(16.dp)
private val BANNER_DISMISS_SHAPE = RoundedCornerShape(12.dp)
private const val WARMUP_TOAST_DURATION_MS = 8_000L
private const val FATIGUE_TICK_INTERVAL_MS = 30_000L

@Immutable
private data class EngineAlertObdSlice(
    val hasLiveReadings: Boolean,
    val coolantTempC: Int?,
    val obdSpeedKmh: Int?,
    val activeAlert: EngineEmergencyAlert?,
    val alertMessage: String?
)

@Immutable
private data class SafetyTelemetrySlice(
    val gpsSpeedKmh: Int,
    val hasFix: Boolean
)

private fun ObdLiveState.toEngineAlertSlice(): EngineAlertObdSlice {
    val alert = EngineThermalMonitor.evaluateEmergencyAlert(
        hasLiveReadings = hasLiveReadings,
        coolantTempC = coolantTempC,
        batteryVolts = batteryVolts,
        engineRunning = isEngineRunning
    )
    return EngineAlertObdSlice(
        hasLiveReadings = hasLiveReadings,
        coolantTempC = coolantTempC,
        obdSpeedKmh = speedKmh,
        activeAlert = alert,
        alertMessage = alert?.let { EngineThermalMonitor.formatAlertMessage(it, coolantTempC, batteryVolts) }
    )
}

private fun TelemetryState.toSafetyTelemetrySlice(): SafetyTelemetrySlice {
    val safeSpeed = if (speedKmh.isFinite() && speedKmh >= 0.0) {
        speedKmh.roundToInt().coerceIn(0, 300)
    } else {
        0
    }
    return SafetyTelemetrySlice(gpsSpeedKmh = safeSpeed, hasFix = hasFix)
}

private fun formatFatigueDurationRu(minutes: Int): String {
    val safeMin = minutes.coerceAtLeast(60)
    val h = safeMin / 60
    val rem = safeMin % 60
    return if (rem >= 15) "$h ч $rem м" else "$h ч"
}

/**
 * Isolated top-center leaf collecting [obdFlow] & narrow speed slice from [telemetryFlow] above all
 * skins and overlays (zero `.clip()`, zero FBO). Drives Acoustic Safety Co-Pilot chimes and renders
 * emergency, warmup, and non-blocking fatigue rest banners with 48dp automotive touch targets.
 */
@Composable
fun EngineAlertBannerLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    telemetryFlow: StateFlow<TelemetryState>,
    speedSource: SpeedSource,
    speedLimitPreset: SpeedLimitPreset,
    warmupChimeEnabled: Boolean,
    safetyAlerts: SafetyAlertsConfig,
    onPlayChime: (ChimePattern) -> Unit,
    onOpenCarScanner: () -> Unit,
    modifier: Modifier = Modifier,
    preferBottomWarmupToast: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    val sliceFlow = remember(obdFlow) {
        obdFlow.map(ObdLiveState::toEngineAlertSlice).distinctUntilChanged()
    }
    val initialSlice = remember(obdFlow) { readInitialSlice(obdFlow, ObdLiveState::toEngineAlertSlice) }
    val slice by sliceFlow.collectAsStateWithLifecycle(initialValue = initialSlice)

    val teleSliceFlow = remember(telemetryFlow) {
        telemetryFlow.map(TelemetryState::toSafetyTelemetrySlice).distinctUntilChanged()
    }
    val initialTeleSlice = remember(telemetryFlow) { readInitialSlice(telemetryFlow, TelemetryState::toSafetyTelemetrySlice) }
    val teleSlice by teleSliceFlow.collectAsStateWithLifecycle(initialValue = initialTeleSlice)

    val warmupTracker = remember { EngineWarmupTracker() }
    val emergencyAudioGuard = remember { EmergencyAudioGuard() }
    val overspeedAudioGuard = remember { OverspeedAudioGuard() }
    val fatigueTracker = remember { FatigueRestTracker() }

    val currentWarmupChimeEnabled by rememberUpdatedState(warmupChimeEnabled)
    val currentSafetyAlerts by rememberUpdatedState(safetyAlerts)
    val currentOnPlayChime by rememberUpdatedState(onPlayChime)

    var dismissedAlert by remember { mutableStateOf<EngineEmergencyAlert?>(null) }
    var warmupToastTempC by remember { mutableStateOf<Int?>(null) }
    var fatigueReminder by remember { mutableStateOf(FatigueReminderState()) }
    var fatigueChimed by remember { mutableStateOf(false) }

    val (effectiveSpeedKmh, isFromObd) = WidgetMetricsEngine.resolveDisplaySpeed(
        gpsSpeedKmh = teleSlice.gpsSpeedKmh.toDouble(),
        obdSpeedKmh = slice.obdSpeedKmh,
        obdHasLive = slice.hasLiveReadings,
        source = speedSource
    )
    val hasSpeedFix = teleSlice.hasFix || isFromObd
    val currentSpeedKmh by rememberUpdatedState(effectiveSpeedKmh)
    val currentHasFix by rememberUpdatedState(hasSpeedFix)
    val activeAlert = slice.activeAlert

    LaunchedEffect(activeAlert, dismissedAlert) {
        val prevDismissed = dismissedAlert
        val effectiveDismissed = if (activeAlert == null ||
            (prevDismissed != null && activeAlert.priority > prevDismissed.priority)
        ) {
            if (prevDismissed != null) dismissedAlert = null
            null
        } else {
            prevDismissed
        }
        val toChime = emergencyAudioGuard.onAlertState(activeAlert, effectiveDismissed)
        if (toChime != null && currentSafetyAlerts.emergencyChimeEnabled) {
            currentOnPlayChime(ChimePattern.EMERGENCY)
        }
    }

    LaunchedEffect(slice.hasLiveReadings, slice.coolantTempC) {
        val event = warmupTracker.onReading(slice.hasLiveReadings, slice.coolantTempC)
        if (event is WarmupEvent.WarmedUp) {
            warmupToastTempC = event.tempC
            if (currentWarmupChimeEnabled) currentOnPlayChime(ChimePattern.WARMUP)
        }
    }

    LaunchedEffect(warmupToastTempC) {
        if (warmupToastTempC != null) {
            delay(WARMUP_TOAST_DURATION_MS)
            warmupToastTempC = null
        }
    }

    LaunchedEffect(effectiveSpeedKmh, speedLimitPreset, safetyAlerts.overspeedChimeEnabled) {
        if (!safetyAlerts.overspeedChimeEnabled) {
            overspeedAudioGuard.reset()
        } else if (overspeedAudioGuard.onSpeedSample(effectiveSpeedKmh, speedLimitPreset, SystemClock.elapsedRealtime())) {
            currentOnPlayChime(ChimePattern.OVERSPEED)
        }
    }

    LaunchedEffect(effectiveSpeedKmh, hasSpeedFix, safetyAlerts.fatigueIntervalMinutes) {
        val next = fatigueTracker.onDrivingSample(
            speedKmh = effectiveSpeedKmh,
            hasFix = hasSpeedFix,
            nowMonoMs = SystemClock.elapsedRealtime(),
            thresholdMinutes = safetyAlerts.fatigueIntervalMinutes
        )
        fatigueReminder = next
        if (next.shouldRemind && !fatigueChimed) {
            fatigueChimed = true
            currentOnPlayChime(ChimePattern.FATIGUE)
        } else if (!next.shouldRemind) {
            fatigueChimed = false
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val isMovingForFatigue = hasSpeedFix && effectiveSpeedKmh >= FatigueRestTracker.DEFAULT_MOVING_SPEED_KMH
    val keepFatigueTick = safetyAlerts.fatigueIntervalMinutes > 0 &&
        (isMovingForFatigue || fatigueReminder.shouldRemind || fatigueReminder.continuousDrivingMs > 0L)
    LaunchedEffect(lifecycleOwner, keepFatigueTick, safetyAlerts.fatigueIntervalMinutes) {
        if (!keepFatigueTick) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(FATIGUE_TICK_INTERVAL_MS)
                val next = fatigueTracker.onDrivingSample(
                    speedKmh = currentSpeedKmh,
                    hasFix = currentHasFix,
                    nowMonoMs = SystemClock.elapsedRealtime(),
                    thresholdMinutes = currentSafetyAlerts.fatigueIntervalMinutes
                )
                fatigueReminder = next
                if (next.shouldRemind && !fatigueChimed) {
                    fatigueChimed = true
                    currentOnPlayChime(ChimePattern.FATIGUE)
                } else if (!next.shouldRemind) {
                    fatigueChimed = false
                }
                if (!next.shouldRemind && next.continuousDrivingMs == 0L &&
                    (!currentHasFix || currentSpeedKmh < FatigueRestTracker.DEFAULT_MOVING_SPEED_KMH)
                ) {
                    break
                }
            }
        }
    }

    val showEmergency = EngineThermalMonitor.shouldShowAlert(activeAlert, dismissedAlert)
    when {
        showEmergency && activeAlert != null -> {
            val message = slice.alertMessage ?: activeAlert.titleRu
            Box(
                modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                contentAlignment = Alignment.TopCenter
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(min = 320.dp, max = 640.dp)
                        .background(palette.danger, BANNER_CARD_SHAPE)
                        .border(1.5.dp, palette.onDanger.copy(alpha = 0.35f), BANNER_CARD_SHAPE)
                        .shapeClickable(
                            shape = BANNER_CARD_SHAPE,
                            role = Role.Button,
                            contentDescription = "Предупреждение двигателя: $message. Открыть Car Scanner"
                        ) { onOpenCarScanner() }
                        .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CockpitVectorIcon(icon = CockpitIcon.WARNING_TRIANGLE, tint = palette.onDanger, size = 16.dp, strokeWidth = 2.dp)
                            LacettiText(
                                text = message,
                                color = palette.onDanger,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Black,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                tabularNums = true
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            LacettiText(
                                text = "${activeAlert.hintRu} • Car Scanner",
                                color = palette.onDanger,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            CockpitVectorIcon(icon = CockpitIcon.EXTERNAL_ARROW, tint = palette.onDanger, size = 11.dp, strokeWidth = 1.8.dp)
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    val dismissBg = if (palette.onDanger == Color.White) {
                        Color.Black.copy(alpha = 0.22f)
                    } else {
                        Color.White.copy(alpha = 0.24f)
                    }
                    Box(
                        modifier = Modifier
                            .size(CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(dismissBg, BANNER_DISMISS_SHAPE)
                            .shapeClickable(
                                shape = BANNER_DISMISS_SHAPE,
                                role = Role.Button,
                                contentDescription = "Скрыть предупреждение"
                            ) { dismissedAlert = activeAlert },
                        contentAlignment = Alignment.Center
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = palette.onDanger, size = 16.dp, strokeWidth = 2.2.dp)
                    }
                }
            }
        }
        warmupToastTempC != null -> {
            val toastBg = if (palette.isNight) Color(0xFF0E231B) else Color(0xFFECFDF5)
            val toastMod = if (preferBottomWarmupToast) {
                modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 34.dp)
            } else {
                modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            }
            Box(
                modifier = toastMod,
                contentAlignment = if (preferBottomWarmupToast) Alignment.BottomCenter else Alignment.TopCenter
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(min = 280.dp, max = 480.dp)
                        .background(toastBg, BANNER_CARD_SHAPE)
                        .border(1.5.dp, palette.success, BANNER_CARD_SHAPE)
                        .shapeClickable(
                            shape = BANNER_CARD_SHAPE,
                            role = Role.Button,
                            contentDescription = "Двигатель прогрет до ${warmupToastTempC}°C"
                        ) { warmupToastTempC = null }
                        .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.success, size = 15.dp, strokeWidth = 2.dp)
                            LacettiText(
                                text = "Двигатель прогрет (${warmupToastTempC}°C)",
                                color = palette.success,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                tabularNums = true
                            )
                        }
                        LacettiText(
                            text = "Рабочая зона охлаждающей жидкости",
                            color = palette.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(palette.success.copy(alpha = 0.16f), BANNER_DISMISS_SHAPE)
                            .shapeClickable(
                                shape = BANNER_DISMISS_SHAPE,
                                role = Role.Button,
                                contentDescription = "Закрыть уведомление о прогреве"
                            ) { warmupToastTempC = null },
                        contentAlignment = Alignment.Center
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = palette.success, size = 15.dp, strokeWidth = 2.dp)
                    }
                }
            }
        }
        fatigueReminder.shouldRemind -> {
            val restBg = if (palette.isNight) Color(0xFF231B0E) else Color(0xFFFFFBEB)
            val restMod = if (preferBottomWarmupToast) {
                modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 34.dp)
            } else {
                modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            }
            val durationLabel = formatFatigueDurationRu(fatigueReminder.continuousMinutes)
            Box(
                modifier = restMod,
                contentAlignment = if (preferBottomWarmupToast) Alignment.BottomCenter else Alignment.TopCenter
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(min = 320.dp, max = 600.dp)
                        .background(restBg, BANNER_CARD_SHAPE)
                        .border(1.5.dp, palette.warning, BANNER_CARD_SHAPE)
                        .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        LacettiText(
                            text = "☕ В пути $durationLabel — сделайте перерыв",
                            color = palette.warning,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            tabularNums = true
                        )
                        LacettiText(
                            text = "Сброс автоматически после 15 мин стоянки",
                            color = palette.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(palette.warning.copy(alpha = 0.18f), BANNER_DISMISS_SHAPE)
                            .border(1.dp, palette.warning.copy(alpha = 0.55f), BANNER_DISMISS_SHAPE)
                            .shapeClickable(
                                shape = BANNER_DISMISS_SHAPE,
                                role = Role.Button,
                                contentDescription = "Отложить напоминание об отдыхе на 30 минут"
                            ) {
                                fatigueTracker.snooze(SystemClock.elapsedRealtime())
                                fatigueReminder = fatigueReminder.copy(shouldRemind = false)
                                fatigueChimed = false
                            }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText(
                            text = "+30 мин",
                            color = palette.warning,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(palette.warning.copy(alpha = 0.16f), BANNER_DISMISS_SHAPE)
                            .shapeClickable(
                                shape = BANNER_DISMISS_SHAPE,
                                role = Role.Button,
                                contentDescription = "Закрыть напоминание об отдыхе"
                            ) {
                                fatigueTracker.reset()
                                fatigueReminder = FatigueReminderState()
                                fatigueChimed = false
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = palette.warning, size = 15.dp, strokeWidth = 2.dp)
                    }
                }
            }
        }
    }
}
