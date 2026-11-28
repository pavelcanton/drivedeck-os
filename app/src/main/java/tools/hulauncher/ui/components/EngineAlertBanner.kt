package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.EngineWarmupTracker
import tools.hulauncher.domain.WarmupEvent
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val BANNER_CARD_SHAPE = RoundedCornerShape(16.dp)
private val BANNER_DISMISS_SHAPE = RoundedCornerShape(12.dp)
private const val WARMUP_TOAST_DURATION_MS = 8_000L

@Immutable
private data class EngineAlertObdSlice(
    val hasLiveReadings: Boolean,
    val coolantTempC: Int?,
    val activeAlert: EngineEmergencyAlert?,
    val alertMessage: String?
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
        activeAlert = alert,
        alertMessage = alert?.let { EngineThermalMonitor.formatAlertMessage(it, coolantTempC, batteryVolts) }
    )
}

/**
 * Isolated top-center leaf collecting [obdFlow] above all skins and overlays (zero `.clip()`).
 * Uses 100% opaque `onDanger` WCAG AA+ text and 48dp automotive dismiss buttons.
 */
@Composable
fun EngineAlertBannerLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    warmupChimeEnabled: Boolean,
    onWarmupChime: () -> Unit,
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
    val warmupTracker = remember { EngineWarmupTracker() }
    val currentChimeEnabled by rememberUpdatedState(warmupChimeEnabled)
    val currentOnWarmupChime by rememberUpdatedState(onWarmupChime)

    var dismissedAlert by remember { mutableStateOf<EngineEmergencyAlert?>(null) }
    var warmupToastTempC by remember { mutableStateOf<Int?>(null) }

    val activeAlert = slice.activeAlert

    LaunchedEffect(activeAlert) {
        val prevDismissed = dismissedAlert
        if (activeAlert == null || (prevDismissed != null && activeAlert.priority > prevDismissed.priority)) {
            dismissedAlert = null
        }
    }

    LaunchedEffect(slice.hasLiveReadings, slice.coolantTempC) {
        val event = warmupTracker.onReading(slice.hasLiveReadings, slice.coolantTempC)
        if (event is WarmupEvent.WarmedUp) {
            warmupToastTempC = event.tempC
            if (currentChimeEnabled) currentOnWarmupChime()
        }
    }

    LaunchedEffect(warmupToastTempC) {
        if (warmupToastTempC != null) {
            delay(WARMUP_TOAST_DURATION_MS)
            warmupToastTempC = null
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
                        LacettiText(
                            text = "⚠ $message",
                            color = palette.onDanger,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Black,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            tabularNums = true
                        )
                        LacettiText(
                            text = "${activeAlert.hintRu} • Car Scanner ↗",
                            color = palette.onDanger,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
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
                        LacettiText("✕", color = palette.onDanger, fontSize = 16.sp, fontWeight = FontWeight.Black)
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
                        LacettiText(
                            text = "✓ Двигатель прогрет (${warmupToastTempC}°C)",
                            color = palette.success,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            tabularNums = true
                        )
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
                        LacettiText("✕", color = palette.success, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
            }
        }
    }
}
