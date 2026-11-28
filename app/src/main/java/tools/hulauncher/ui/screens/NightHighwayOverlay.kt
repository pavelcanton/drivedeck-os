package tools.hulauncher.ui.screens

import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.SpeedAlertState
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NavHudBanner
import tools.hulauncher.ui.components.isOfflineIceCacheFresh
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import kotlin.math.roundToInt

private val NIGHT_PILL_SHAPE = RoundedCornerShape(12.dp)
private val DIM_CLOCK_COLOR = Color(0xFFB6C6DC)
private val DIM_SPEED_COLOR = Color(0xFFDCE7F7)
internal val DIM_SUBTLE_COLOR = Color(0xFF72839B)
internal val DIM_HINT_COLOR = Color(0xFF6B7C93)
private val DIM_WARN_COLOR = Color(0xFFFFB74D)
private val DIM_DANGER_COLOR = Color(0xFFEF5350)
internal val DIM_PILL_BG = Color(0xFF0B1018)
private val DIM_PILL_BORDER = Color(0xFF1B2534)
private val EMPTY_HIGHWAY_MANEUVER_BMP_FLOW: StateFlow<Bitmap?> = MutableStateFlow(null)

@Immutable
private data class HighwaySpeedSlice(
    val speedInt: Int,
    val compass: String,
    val hasFix: Boolean
)

@Immutable
private data class NightHighwayObdSlice(
    val hasLiveReadings: Boolean,
    val isAlerting: Boolean,
    val detailedText: String
)

private fun ObdLiveState.toNightHighwayObdSlice(): NightHighwayObdSlice = NightHighwayObdSlice(
    hasLiveReadings = hasLiveReadings,
    isAlerting = isAlerting,
    detailedText = if (hasLiveReadings) formatDetailed() else ""
)

/**
 * Ultra-dimmed pure-OLED highway blackout screen (zero offscreen FBO masks, 100% opaque `#000000`
 * background for PowerVR TBDR HSR) displaying large low-glare clock, GPS/OBD speed with limit alert,
 * live Yandex Navigator turn-by-turn HUD, and optional OBD-II coolant/battery readout.
 */
@Composable
fun NightHighwayOverlay(
    telemetryFlow: StateFlow<TelemetryState>,
    navFlow: StateFlow<NavInstruction?>,
    obdFlow: StateFlow<ObdLiveState>,
    weatherFlow: StateFlow<WeatherInfo?>,
    speedLimitPreset: SpeedLimitPreset,
    onOpenYandexMaps: () -> Unit,
    onOpenCarScanner: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    speedSource: SpeedSource = SpeedSource.GPS,
    navManeuverBitmapFlow: StateFlow<Bitmap?> = EMPTY_HIGHWAY_MANEUVER_BMP_FLOW
) {
    val clock = rememberClockSnapshot(isNight = true)
    val exitInteraction = remember { MutableInteractionSource() }

    val speedFlow = remember(telemetryFlow) {
        telemetryFlow.map { t ->
            HighwaySpeedSlice(
                speedInt = if (t.speedKmh.isFinite() && t.speedKmh >= 0.0) t.speedKmh.roundToInt().coerceIn(0, 300) else 0,
                compass = TileCoordMath.headingToRussianCompass(t.bearingDeg),
                hasFix = t.hasFix
            )
        }.distinctUntilChanged()
    }
    val initialSpeed = remember(telemetryFlow) {
        val t = telemetryFlow.value
        HighwaySpeedSlice(
            speedInt = if (t.speedKmh.isFinite() && t.speedKmh >= 0.0) t.speedKmh.roundToInt().coerceIn(0, 300) else 0,
            compass = TileCoordMath.headingToRussianCompass(t.bearingDeg),
            hasFix = t.hasFix
        )
    }
    val speed by speedFlow.collectAsStateWithLifecycle(initialValue = initialSpeed)

    val needsObdSpeed = speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK
    val obdSpeedFlow = remember(obdFlow, needsObdSpeed) {
        if (needsObdSpeed) obdFlow.map { it.speedKmh to it.hasLiveReadings }.distinctUntilChanged() else emptyFlow()
    }
    val initialObdSpeed = remember(obdFlow, needsObdSpeed) {
        if (needsObdSpeed) obdFlow.value.let { it.speedKmh to it.hasLiveReadings } else null to false
    }
    val obdSpeedState by obdSpeedFlow.collectAsStateWithLifecycle(initialValue = initialObdSpeed)
    val (displaySpeed, isObdSpeed) = WidgetMetricsEngine.resolveDisplaySpeed(
        gpsSpeedKmh = speed.speedInt.toDouble(),
        obdSpeedKmh = obdSpeedState.first,
        obdHasLive = obdSpeedState.second,
        source = speedSource
    )

    val nav by navFlow.collectAsStateWithLifecycle()

    val speedAlert = DriverAssistRules.evaluateSpeedAlert(displaySpeed, speedLimitPreset)
    val speedColor = when (speedAlert) {
        SpeedAlertState.EXCEEDING -> DIM_DANGER_COLOR
        SpeedAlertState.APPROACHING -> DIM_WARN_COLOR
        SpeedAlertState.NORMAL -> DIM_SPEED_COLOR
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(interactionSource = exitInteraction, indication = null) { onExit() }
            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 12.dp)
    ) {
        // Optional dimmed low-glare Yandex Navigator Turn-by-Turn banner at top
        val activeNav = nav
        if (activeNav != null) {
            val maneuverBmp by navManeuverBitmapFlow.collectAsStateWithLifecycle()
            NavHudBanner(
                instruction = activeNav,
                onClick = onOpenYandexMaps,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(min = 320.dp, max = 560.dp),
                dimmedNight = true,
                maneuverBitmap = maneuverBmp
            )
        }

        // Center low-glare Clock + GPS Speed readout (symmetrically aligned) + optional clickable OBD pill below
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    LacettiText(
                        text = clock.timeText,
                        color = DIM_CLOCK_COLOR,
                        fontSize = 84.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = (-2).sp,
                        maxLines = 1
                    )
                    LacettiText(
                        text = clock.dateText,
                        color = DIM_SUBTLE_COLOR,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    LacettiText(
                        text = displaySpeed.toString(),
                        color = speedColor,
                        fontSize = 88.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = (-2).sp,
                        maxLines = 1
                    )
                    val limitSuffix = if (speedLimitPreset != SpeedLimitPreset.OFF) {
                        " • ${speedLimitPreset.badgeRu}"
                    } else {
                        ""
                    }
                    val unitLine = when {
                        isObdSpeed && speed.hasFix -> "км/ч • OBD • ${speed.compass}$limitSuffix"
                        isObdSpeed -> "км/ч • OBD$limitSuffix"
                        speed.hasFix -> "км/ч • ${speed.compass}$limitSuffix"
                        else -> "км/ч • Поиск GPS$limitSuffix"
                    }
                    LacettiText(
                        text = unitLine,
                        color = if (speedAlert == SpeedAlertState.EXCEEDING) DIM_DANGER_COLOR else DIM_SUBTLE_COLOR,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
            }

            NightHighwayTelemetryPillsLeaf(
                obdFlow = obdFlow,
                weatherFlow = weatherFlow,
                onOpenCarScanner = onOpenCarScanner
            )
        }

        LacettiText(
            text = "Ночная трасса • Нажмите в любом месте для возврата",
            color = DIM_HINT_COLOR,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun NightHighwayTelemetryPillsLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    weatherFlow: StateFlow<WeatherInfo?>,
    onOpenCarScanner: () -> Unit
) {
    val obdSliceFlow = remember(obdFlow) {
        obdFlow.map(ObdLiveState::toNightHighwayObdSlice).distinctUntilChanged()
    }
    val initialObdSlice = remember(obdFlow) { obdFlow.value.toNightHighwayObdSlice() }
    val obd by obdSliceFlow.collectAsStateWithLifecycle(initialValue = initialObdSlice)
    val weather by weatherFlow.collectAsStateWithLifecycle()
    val clockTickFlow = LocalClockTickFlow.current
    val hasObd = obd.hasLiveReadings
    val w = weather
    val offlineUpdatedAtMs = w?.takeIf { it.isOfflineCache }?.updatedAtMs
    val offlineIceFreshFlow = remember(clockTickFlow, offlineUpdatedAtMs) {
        if (clockTickFlow != null && offlineUpdatedAtMs != null) {
            clockTickFlow
                .map { tick -> isOfflineIceCacheFresh(tick.minuteEpoch, offlineUpdatedAtMs) }
                .distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialOfflineIceFresh = remember(clockTickFlow, offlineUpdatedAtMs) {
        if (offlineUpdatedAtMs != null) {
            val nowMin = clockTickFlow?.value?.minuteEpoch ?: (System.currentTimeMillis() / 60_000L)
            isOfflineIceCacheFresh(nowMin, offlineUpdatedAtMs)
        } else {
            false
        }
    }
    val collectedOfflineIceFresh by offlineIceFreshFlow.collectAsStateWithLifecycle(
        initialValue = initialOfflineIceFresh
    )
    val freshIce = when {
        w == null -> false
        !w.isOfflineCache -> true
        clockTickFlow == null -> isOfflineIceCacheFresh(System.currentTimeMillis() / 60_000L, w.updatedAtMs)
        else -> collectedOfflineIceFresh
    }
    if (!hasObd && w == null) return

    Spacer(Modifier.height(18.dp))
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (hasObd) {
            val abnormal = obd.isAlerting
            Box(
                modifier = Modifier
                    .background(DIM_PILL_BG, NIGHT_PILL_SHAPE)
                    .border(1.5.dp, if (abnormal) DIM_DANGER_COLOR else DIM_PILL_BORDER, NIGHT_PILL_SHAPE)
                    .shapeClickable(NIGHT_PILL_SHAPE) { onOpenCarScanner() }
                    .padding(horizontal = 22.dp, vertical = 10.dp)
            ) {
                LacettiText(
                    text = "${obd.detailedText} ↗",
                    color = if (abnormal) DIM_DANGER_COLOR else DIM_CLOCK_COLOR,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1
                )
            }
        }
        if (w != null) {
            val iceRisk = if (freshIce) DriverAssistRules.evaluateBlackIceRisk(w.tempC, w.wmoCode) else BlackIceRisk.NONE
            val sign = if (w.tempC > 0) "+" else ""
            val iceText = if (iceRisk != BlackIceRisk.NONE) " • ${iceRisk.badgeRu}" else ""
            val fg = when (iceRisk) {
                BlackIceRisk.HIGH -> DIM_DANGER_COLOR
                BlackIceRisk.CAUTION -> DIM_WARN_COLOR
                BlackIceRisk.NONE -> DIM_SUBTLE_COLOR
            }
            Box(
                modifier = Modifier
                    .background(DIM_PILL_BG, NIGHT_PILL_SHAPE)
                    .border(1.dp, if (iceRisk != BlackIceRisk.NONE) fg.copy(alpha = 0.55f) else DIM_PILL_BORDER, NIGHT_PILL_SHAPE)
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            ) {
                LacettiText(
                    text = "$sign${w.tempC}° • ${w.conditionRu}$iceText",
                    color = fg,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }
}
