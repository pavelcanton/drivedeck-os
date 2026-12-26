package tools.hulauncher.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role as semanticsRole
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NavHudBanner
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.WeatherMetricFormatter
import tools.hulauncher.ui.components.rememberGatedStateSlice
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val NIGHT_PILL_SHAPE = RoundedCornerShape(12.dp)
private val NIGHT_LIMIT_BADGE_SHAPE = RoundedCornerShape(7.dp)
private val NIGHT_BAR_SHAPE = RoundedCornerShape(2.dp)
private val OLED_SHIFT_OFFSETS = arrayOf(
    0 to 0, 3 to 0, 3 to 2, 0 to 3, -3 to 2, -3 to 0, -2 to -3, 2 to -3
)

internal fun computeOledPixelShiftDp(minuteEpoch: Long): Pair<Int, Int> {
    val idx = ((minuteEpoch % OLED_SHIFT_OFFSETS.size) + OLED_SHIFT_OFFSETS.size).toInt() % OLED_SHIFT_OFFSETS.size
    return OLED_SHIFT_OFFSETS[idx]
}
internal val DIM_CLOCK_COLOR = Color(0xFF9BB0CC)
internal val DIM_SPEED_COLOR = Color(0xFFC4D4EA)
internal val DIM_SUBTLE_COLOR = Color(0xFF72839B)
internal val DIM_HINT_COLOR = Color(0xFF6B7C93)
internal val DIM_WARN_COLOR = Color(0xFFFFB74D)
internal val DIM_DANGER_COLOR = Color(0xFFEF5350)
internal val DIM_PILL_BG = Color(0xFF0B1018)
internal val DIM_PILL_BORDER = Color(0xFF253348)
private val HIGHWAY_FOCUS_RING_OUTER = Color(0xFF030509)
private val HIGHWAY_FOCUS_RING_INNER = Color(0xFFDCE8F8)
private val EMPTY_HIGHWAY_MANEUVER_BMP_FLOW: StateFlow<Bitmap?> = MutableStateFlow(null)

@Immutable
internal data class HighwaySpeedSlice(
    val speedInt: Int,
    val compass: String,
    val hasFix: Boolean
)

@Immutable
internal data class NightHighwayObdSlice(
    val hasLiveReadings: Boolean,
    val isAlerting: Boolean,
    val detailedText: String
)

internal fun ObdLiveState.toNightHighwayObdSlice(): NightHighwayObdSlice = NightHighwayObdSlice(
    hasLiveReadings = hasLiveReadings,
    isAlerting = isAlerting,
    detailedText = ObdMetricFormatter.formatDetailed(this)
)

internal fun TelemetryState.toHighwaySpeedSlice(): HighwaySpeedSlice = HighwaySpeedSlice(
    speedInt = WidgetMetricsEngine.resolveDisplaySpeed(speedKmh, null, false, SpeedSource.GPS).first,
    compass = TileCoordMath.headingToRussianCompass(bearingDeg),
    hasFix = hasFix
)

internal fun evaluateNightHighwayBlackIceRisk(weather: WeatherInfo?, nowMinuteEpoch: Long): BlackIceRisk =
    if (WeatherMetricFormatter.isReadingFresh(weather, nowMinuteEpoch)) {
        DriverAssistRules.evaluateBlackIceRisk(weather!!.tempC, weather.wmoCode)
    } else {
        BlackIceRisk.NONE
    }

@Immutable
internal data class NightHighwayWeatherDisplay(
    val text: String,
    val isStale: Boolean,
    val iceRisk: BlackIceRisk
)

internal fun resolveNightHighwayWeatherDisplay(weather: WeatherInfo, nowMinuteEpoch: Long): NightHighwayWeatherDisplay {
    val fresh = WeatherMetricFormatter.isReadingFresh(weather, nowMinuteEpoch)
    val iceRisk = if (fresh) DriverAssistRules.evaluateBlackIceRisk(weather.tempC, weather.wmoCode) else BlackIceRisk.NONE
    val sign = if (weather.tempC > 0) "+" else ""
    val iceLabel = if (iceRisk != BlackIceRisk.NONE) WeatherMetricFormatter.stripLeadingSnowflake(iceRisk.badgeRu) else ""
    val base = if (iceLabel.isNotEmpty()) "$sign${weather.tempC}° • ${weather.conditionRu} • $iceLabel" else "$sign${weather.tempC}° • ${weather.conditionRu}"
    return NightHighwayWeatherDisplay(
        text = if (fresh) base else "$base • устарело",
        isStale = !fresh,
        iceRisk = iceRisk
    )
}

/**
 * Ultra-dimmed pure-OLED highway blackout screen (zero offscreen FBO masks, 100% opaque `#000000`
 * background for PowerVR TBDR HSR) split into isolated leaves (`Nav`, `Clock`, `Speed`, `Pills`)
 * with Speed-first hero hierarchy (102sp vs 66sp clock) anchored by a crisp vertical divider.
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
    val exitInteraction = remember { MutableInteractionSource() }
    val exitFocusedFlag = exitInteraction.collectIsFocusedAsState()
    val clockTickFlow = LocalClockTickFlow.current
    val (shiftX, shiftY) = if (clockTickFlow != null) {
        rememberGatedStateSlice(clockTickFlow, active = true) { computeOledPixelShiftDp(it.minuteEpoch) }
    } else {
        0 to 0
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(interactionSource = exitInteraction, indication = null, role = Role.Button) { onExit() }
            .semantics {
                semanticsRole = Role.Button
                contentDescription = "Режим Ночная трасса. Нажмите в любом месте для возврата"
            }
            .drawWithCache {
                val outerStroke = Stroke(width = 4.dp.toPx())
                val innerStroke = Stroke(width = 2.dp.toPx())
                val inset = 2.dp.toPx()
                val ringOffset = Offset(inset, inset)
                val ringSize = Size((size.width - inset * 2f).coerceAtLeast(1f), (size.height - inset * 2f).coerceAtLeast(1f))
                onDrawWithContent {
                    drawContent()
                    if (exitFocusedFlag.value) {
                        drawRect(color = HIGHWAY_FOCUS_RING_OUTER, topLeft = ringOffset, size = ringSize, style = outerStroke)
                        drawRect(color = HIGHWAY_FOCUS_RING_INNER, topLeft = ringOffset, size = ringSize, style = innerStroke)
                    }
                }
            }
            .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .offset(x = shiftX.dp, y = shiftY.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            NightHighwayNavLeaf(
                navFlow = navFlow,
                navManeuverBitmapFlow = navManeuverBitmapFlow,
                onOpenYandexMaps = onOpenYandexMaps,
                modifier = Modifier.widthIn(min = 320.dp, max = 560.dp)
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        NightHighwayClockLeaf()
                    }

                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(84.dp)
                            .background(DIM_PILL_BORDER)
                    )

                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        NightHighwaySpeedLeaf(
                            telemetryFlow = telemetryFlow,
                            obdFlow = obdFlow,
                            speedLimitPreset = speedLimitPreset,
                            speedSource = speedSource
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
                modifier = Modifier.clearAndSetSemantics {},
                color = DIM_HINT_COLOR,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun NightHighwayNavLeaf(
    navFlow: StateFlow<NavInstruction?>,
    navManeuverBitmapFlow: StateFlow<Bitmap?>,
    onOpenYandexMaps: () -> Unit,
    modifier: Modifier = Modifier
) {
    val nav by navFlow.collectAsStateWithLifecycle()
    val activeNav = nav ?: return
    val maneuverBmp by navManeuverBitmapFlow.collectAsStateWithLifecycle()
    NavHudBanner(
        instruction = activeNav,
        onClick = onOpenYandexMaps,
        modifier = modifier,
        dimmedNight = true,
        maneuverBitmap = maneuverBmp
    )
}

@Composable
private fun NightHighwayClockLeaf() {
    val clock = rememberClockSnapshot(isNight = true, gateOnDashboardActive = false)
    Column(
        modifier = Modifier.semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        LacettiText(
            text = clock.timeText,
            color = DIM_CLOCK_COLOR,
            fontSize = 66.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = (-1.5).sp,
            lineHeight = 72.sp,
            maxLines = 1,
            tabularNums = true
        )
        Spacer(Modifier.height(4.dp))
        LacettiText(
            text = clock.dateText,
            color = DIM_SUBTLE_COLOR,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun NightHighwaySpeedLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    obdFlow: StateFlow<ObdLiveState>,
    speedLimitPreset: SpeedLimitPreset,
    speedSource: SpeedSource
) {
    val speed = rememberGatedStateSlice(telemetryFlow, active = true, transform = TelemetryState::toHighwaySpeedSlice)
    val needsObdSpeed = speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK
    val obdSpeedState = if (needsObdSpeed) {
        rememberGatedStateSlice(obdFlow, active = true) { it.speedKmh to it.hasLiveReadings }
    } else {
        null to false
    }

    val (displaySpeed, isObdSpeed) = WidgetMetricsEngine.resolveDisplaySpeed(
        gpsSpeedKmh = speed.speedInt.toDouble(),
        obdSpeedKmh = obdSpeedState.first,
        obdHasLive = obdSpeedState.second,
        source = speedSource
    )
    val speedAlert = DriverAssistRules.evaluateSpeedAlert(displaySpeed, speedLimitPreset)
    val speedColor = when (speedAlert) {
        SpeedAlertState.EXCEEDING -> DIM_DANGER_COLOR
        SpeedAlertState.APPROACHING -> DIM_WARN_COLOR
        SpeedAlertState.NORMAL -> DIM_SPEED_COLOR
    }

    Column(
        modifier = Modifier.semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        LacettiText(
            text = displaySpeed.toString(),
            color = speedColor,
            fontSize = 102.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = (-2.5).sp,
            lineHeight = 100.sp,
            maxLines = 1,
            tabularNums = true
        )
        val unitLine = when {
            isObdSpeed && speed.hasFix -> "км/ч • OBD • ${speed.compass}"
            isObdSpeed -> "км/ч • OBD"
            speed.hasFix -> "км/ч • ${speed.compass}"
            else -> "км/ч • Поиск GPS"
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText(
                text = unitLine,
                color = if (speedAlert == SpeedAlertState.EXCEEDING) DIM_DANGER_COLOR else DIM_SUBTLE_COLOR,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                tabularNums = true
            )
            if (speedLimitPreset != SpeedLimitPreset.OFF) {
                val limitFg = when (speedAlert) {
                    SpeedAlertState.EXCEEDING -> DIM_DANGER_COLOR
                    SpeedAlertState.APPROACHING -> DIM_WARN_COLOR
                    SpeedAlertState.NORMAL -> DIM_CLOCK_COLOR
                }
                val limitBorder = when (speedAlert) {
                    SpeedAlertState.EXCEEDING -> DIM_DANGER_COLOR
                    SpeedAlertState.APPROACHING -> DIM_WARN_COLOR.copy(alpha = 0.70f)
                    SpeedAlertState.NORMAL -> DIM_PILL_BORDER
                }
                Box(
                    modifier = Modifier
                        .background(DIM_PILL_BG, NIGHT_LIMIT_BADGE_SHAPE)
                        .border(1.dp, limitBorder, NIGHT_LIMIT_BADGE_SHAPE)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    LacettiText(
                        text = speedLimitPreset.badgeRu,
                        color = limitFg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        tabularNums = true
                    )
                }
            }
        }
        val speedFraction = (displaySpeed / 160f).coerceIn(0f, 1f)
        val barColor = when (speedAlert) {
            SpeedAlertState.EXCEEDING -> DIM_DANGER_COLOR
            SpeedAlertState.APPROACHING -> DIM_WARN_COLOR
            SpeedAlertState.NORMAL -> DIM_SUBTLE_COLOR
        }
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .width(156.dp)
                .height(8.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(DIM_PILL_BORDER, NIGHT_BAR_SHAPE)
            )
            if (speedFraction > 0.01f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(speedFraction)
                        .height(2.dp)
                        .background(barColor, NIGHT_BAR_SHAPE)
                )
            }
            if (speedLimitPreset != SpeedLimitPreset.OFF) {
                val limitFrac = (speedLimitPreset.limitKmh / 160f).coerceIn(0.05f, 0.98f)
                val notchColor = if (speedAlert == SpeedAlertState.EXCEEDING) DIM_DANGER_COLOR else DIM_WARN_COLOR
                Box(
                    modifier = Modifier
                        .offset(x = (154f * limitFrac).dp)
                        .width(2.dp)
                        .height(8.dp)
                        .background(notchColor, NIGHT_BAR_SHAPE)
                )
            }
        }
    }
}

@Composable
private fun NightHighwayTelemetryPillsLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    weatherFlow: StateFlow<WeatherInfo?>,
    onOpenCarScanner: () -> Unit
) {
    val obd = rememberGatedStateSlice(obdFlow, active = true, transform = ObdLiveState::toNightHighwayObdSlice)
    val weather by weatherFlow.collectAsStateWithLifecycle()
    val clockTickFlow = LocalClockTickFlow.current
    val hasObd = obd.hasLiveReadings && obd.detailedText.isNotEmpty()
    val w = weather
    val weatherDisplay = when {
        w == null -> null
        clockTickFlow != null -> rememberGatedStateSlice(
            flow = clockTickFlow,
            active = true,
            key1 = w
        ) { tick -> resolveNightHighwayWeatherDisplay(w, tick.minuteEpoch) }
        else -> resolveNightHighwayWeatherDisplay(w, System.currentTimeMillis() / 60_000L)
    }
    if (!hasObd && weatherDisplay == null) return

    Spacer(Modifier.height(18.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (hasObd) {
            val abnormal = obd.isAlerting
            val obdFg = if (abnormal) DIM_DANGER_COLOR else DIM_CLOCK_COLOR
            Row(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .background(DIM_PILL_BG, NIGHT_PILL_SHAPE)
                    .border(1.5.dp, if (abnormal) DIM_DANGER_COLOR else DIM_PILL_BORDER, NIGHT_PILL_SHAPE)
                    .shapeClickable(
                        shape = NIGHT_PILL_SHAPE,
                        role = Role.Button,
                        contentDescription = "OBD: ${obd.detailedText}, открыть Car Scanner"
                    ) { onOpenCarScanner() }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText(
                    text = obd.detailedText,
                    color = obdFg,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    tabularNums = true
                )
                CockpitVectorIcon(icon = CockpitIcon.EXTERNAL_ARROW, tint = obdFg, size = 16.dp, strokeWidth = 2.dp)
            }
        }
        if (weatherDisplay != null) {
            val iceRisk = weatherDisplay.iceRisk
            val fg = when (iceRisk) {
                BlackIceRisk.HIGH -> DIM_DANGER_COLOR
                BlackIceRisk.CAUTION -> DIM_WARN_COLOR
                BlackIceRisk.NONE -> DIM_SUBTLE_COLOR
            }
            val weatherBorderMod = when {
                iceRisk != BlackIceRisk.NONE -> Modifier.border(1.dp, fg, NIGHT_PILL_SHAPE)
                weatherDisplay.isStale -> Modifier.border(1.dp, DIM_PILL_BORDER, NIGHT_PILL_SHAPE)
                else -> Modifier
            }
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .background(DIM_PILL_BG, NIGHT_PILL_SHAPE)
                    .then(weatherBorderMod)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (iceRisk != BlackIceRisk.NONE) {
                        CockpitVectorIcon(icon = CockpitIcon.SNOWFLAKE, tint = fg, size = 15.dp, strokeWidth = 1.5.dp)
                    }
                    LacettiText(
                        text = weatherDisplay.text,
                        color = fg,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        tabularNums = true
                    )
                }
                LacettiText(
                    text = "Open-Meteo (CC BY 4.0)",
                    color = DIM_SUBTLE_COLOR,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
