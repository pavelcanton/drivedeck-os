package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.SpeedAlertState
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val SHAPE_CARD_22 = RoundedCornerShape(22.dp)
private val SHAPE_CHIP_7 = RoundedCornerShape(7.dp)
private const val DIAL_TICK_COUNT = 17 // 9 major (every 20 km/h) + 8 minor (every 10 km/h)

@Immutable
internal data class SpeedoTier(
    val veryCompact: Boolean = false,
    val compact: Boolean = false,
    val showCornerLimitChip: Boolean = false,
    val showCornerGear: Boolean = false
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): SpeedoTier {
            val minDp = minOf(wDp, hDp)
            return SpeedoTier(
                veryCompact = minDp < 105f,
                compact = minDp < 142f,
                showCornerLimitChip = wDp >= 145f && hDp >= 112f,
                showCornerGear = wDp >= 185f && hDp >= 112f
            )
        }

        fun seedForSize(size: WidgetSize?): SpeedoTier = when (size) {
            WidgetSize.S -> SpeedoTier(compact = true, showCornerLimitChip = true)
            WidgetSize.M -> SpeedoTier(showCornerLimitChip = true, showCornerGear = true)
            WidgetSize.L, null -> SpeedoTier(showCornerLimitChip = true, showCornerGear = true)
        }
    }
}

@Immutable
internal data class WeatherCardTier(
    val compact: Boolean = false,
    val tight: Boolean = false,
    val veryCompact: Boolean = false,
    val wide: Boolean = false,
    val wideTwoZone: Boolean = false,
    val wideSplitBottom: Boolean = false,
    val narrow: Boolean = false,
    val ultraNarrow: Boolean = false
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): WeatherCardTier = WeatherCardTier(
            compact = hDp < 120f,
            tight = hDp < 105f,
            veryCompact = hDp < 90f,
            wide = wDp >= 210f,
            wideTwoZone = wDp >= 280f,
            wideSplitBottom = wDp in 210f..279.9f && hDp >= 115f,
            narrow = wDp < 190f,
            ultraNarrow = wDp < 140f
        )

        fun seedForSize(size: WidgetSize?): WeatherCardTier = when (size) {
            WidgetSize.S -> WeatherCardTier(compact = true, narrow = true)
            WidgetSize.M -> WeatherCardTier(wide = true)
            WidgetSize.L, null -> WeatherCardTier(wide = true, wideTwoZone = true)
        }
    }
}

/**
 * Precision digital-cluster GPS / OBD Speedometer widget with precomputed radial dial ticks,
 * speed-limit threshold notch, two-stop gradient sweep arc + glowing active tip dot (all cached in
 * `drawWithCache` — zero per-frame allocations, zero FBOs), and strict OBD/GNSS slice isolation.
 */
@Composable
fun SpeedometerWidget(
    telemetryFlow: StateFlow<TelemetryState>,
    modifier: Modifier = Modifier,
    speedLimitPreset: SpeedLimitPreset = SpeedLimitPreset.HIGHWAY_108,
    onCycleSpeedLimit: () -> Unit = {},
    speedSource: SpeedSource = SpeedSource.GPS,
    subMetric: SpeedoSubMetric = SpeedoSubMetric.GNSS_STATUS,
    obdFlow: StateFlow<ObdLiveState>? = null,
    maintenanceConfig: MaintenanceConfig = MaintenanceConfig(),
    onConfigure: () -> Unit = {},
    initialSize: WidgetSize? = null
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    var tier by remember { mutableStateOf(SpeedoTier.seedForSize(initialSize)) }

    val displayFlow = remember(telemetryFlow, subMetric, dashboardActive) {
        if (dashboardActive) {
            telemetryFlow.map { it.toSpeedoDisplay(subMetric) }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialDisplay = remember(telemetryFlow, subMetric, dashboardActive) {
        readInitialSlice(telemetryFlow) { it.toSpeedoDisplay(subMetric) }
    }
    val display by displayFlow.collectAsStateWithLifecycle(initialValue = initialDisplay)

    val obdSource = if (speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK || subMetric.requiresObd) obdFlow else null
    val activeObdFlow = remember(obdSource, speedSource, subMetric, dashboardActive) {
        when {
            !dashboardActive -> emptyFlow()
            obdSource != null -> obdSource.map { it.toSpeedoObdSlice(speedSource, subMetric) }.distinctUntilChanged()
            else -> flowOf(SpeedoObdSlice())
        }
    }
    val initialObd = remember(obdSource, speedSource, subMetric, dashboardActive) {
        if (obdSource != null) {
            readInitialSlice(obdSource) { it.toSpeedoObdSlice(speedSource, subMetric) }
        } else {
            SpeedoObdSlice()
        }
    }
    val rawObdSlice by activeObdFlow.collectAsStateWithLifecycle(initialValue = initialObd)
    val obdSlice = if (obdSource != null) rawObdSlice else SpeedoObdSlice()

    val (speedInt, isFromObd) = WidgetMetricsEngine.resolveDisplaySpeed(
        gpsSpeedKmh = display.gpsSpeedInt.toDouble(),
        obdSpeedKmh = obdSlice.speedKmh,
        obdHasLive = obdSlice.hasLive,
        source = speedSource
    )

    val sweepFraction = (speedInt / 160f).coerceIn(0f, 1f)
    val strokeDp = if (tier.veryCompact) 7.dp else if (tier.compact) 9.dp else 10.dp
    val speedSp = if (tier.veryCompact) 28.sp else if (tier.compact) 38.sp else 44.sp
    val unitSp = if (tier.veryCompact) 9.5.sp else if (tier.compact) 11.5.sp else 13.sp
    val subSp = if (tier.veryCompact) 9.sp else if (tier.compact) 10.5.sp else 11.5.sp
    val speedAlert = DriverAssistRules.evaluateSpeedAlert(speedInt, speedLimitPreset)
    val alertColor = when (speedAlert) {
        SpeedAlertState.EXCEEDING -> palette.danger
        SpeedAlertState.APPROACHING -> palette.warning
        SpeedAlertState.NORMAL -> palette.accent
    }
    val trackColor = if (palette.isNight) Color(0xFFFFFFFF).copy(alpha = 0.22f) else Color(0xFF0E1B33).copy(alpha = 0.20f)
    val tickMajorColor = if (palette.isNight) Color(0xFFFFFFFF).copy(alpha = 0.34f) else Color(0xFF0E1B33).copy(alpha = 0.30f)
    val tickMinorColor = if (palette.isNight) Color(0xFFFFFFFF).copy(alpha = 0.18f) else Color(0xFF0E1B33).copy(alpha = 0.16f)
    val limitNotchColor = if (speedAlert == SpeedAlertState.EXCEEDING) palette.danger else palette.warning
    val limitFraction = if (speedLimitPreset != SpeedLimitPreset.OFF) {
        (speedLimitPreset.limitKmh / 160f).coerceIn(0f, 1f)
    } else {
        -1f
    }

    val activeSweepState = rememberUpdatedState(260f * sweepFraction)
    val activeSpeedPositiveState = rememberUpdatedState(speedInt > 0)
    val activeColorState = rememberUpdatedState(alertColor)
    val limitColorState = rememberUpdatedState(limitNotchColor)

    GlassCard(
        modifier = modifier
            .shapeClickable(
                shape = SHAPE_CARD_22,
                role = Role.Button,
                contentDescription = "Спидометр $speedInt км/ч, нажать для смены порога скорости",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigure()
                },
                onClick = onCycleSpeedLimit
            )
            .onSizeChanged { sz ->
                val next = SpeedoTier.fromDp(sz.width / density, sz.height / density)
                if (next != tier) tier = next
            }
    ) {
        Box(modifier = Modifier.fillMaxSize().padding(8.dp), contentAlignment = Alignment.Center) {
            Spacer(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(3.dp)
                    .drawWithCache {
                        val strokeW = strokeDp.toPx()
                        val diameter = (minOf(size.width, size.height) - strokeW - 6f).coerceAtLeast(16f)
                        val radius = diameter * 0.5f
                        val cx = size.width * 0.5f
                        val cy = size.height * 0.5f
                        val topLeft = Offset(cx - radius, cy - radius)
                        val arcSize = Size(diameter, diameter)
                        val arcStroke = Stroke(width = strokeW, cap = StrokeCap.Round)
                        val majorTickW = 2.dp.toPx().coerceAtLeast(1.4f)
                        val minorTickW = 1.2.dp.toPx().coerceAtLeast(1f)
                        val notchW = 2.6.dp.toPx().coerceAtLeast(2f)
                        val majorInR = (radius - strokeW * 0.5f - 6.dp.toPx()).coerceAtLeast(4f)
                        val minorInR = (radius - strokeW * 0.5f - 3.5.dp.toPx()).coerceAtLeast(4f)
                        val tickOutR = (radius - strokeW * 0.5f - 1.dp.toPx()).coerceAtLeast(5f)
                        val tickPts = FloatArray(DIAL_TICK_COUNT * 4)
                        for (i in 0 until DIAL_TICK_COUNT) {
                            val angleRad = (140.0 + (260.0 * i / (DIAL_TICK_COUNT - 1))) * (PI / 180.0)
                            val cosA = cos(angleRad).toFloat()
                            val sinA = sin(angleRad).toFloat()
                            val inR = if (i % 2 == 0) majorInR else minorInR
                            val base = i * 4
                            tickPts[base] = cx + cosA * inR
                            tickPts[base + 1] = cy + sinA * inR
                            tickPts[base + 2] = cx + cosA * tickOutR
                            tickPts[base + 3] = cy + sinA * tickOutR
                        }
                        val hasLimitNotch = limitFraction >= 0f
                        val limitRad = (140.0 + 260.0 * limitFraction.coerceIn(0f, 1f)) * (PI / 180.0)
                        val limCos = cos(limitRad).toFloat()
                        val limSin = sin(limitRad).toFloat()
                        val limStart = Offset(cx + limCos * (radius - strokeW * 0.72f), cy + limSin * (radius - strokeW * 0.72f))
                        val limEnd = Offset(cx + limCos * (radius + strokeW * 0.62f), cy + limSin * (radius + strokeW * 0.62f))
                        val activeBrush = Brush.linearGradient(
                            colors = listOf(palette.accentSecondary, alertColor),
                            start = Offset(topLeft.x, topLeft.y + diameter),
                            end = Offset(topLeft.x + diameter, topLeft.y)
                        )
                        val tipGlowR = strokeW * 0.74f
                        val tipCoreR = strokeW * 0.38f

                        onDrawBehind {
                            drawArc(trackColor, 140f, 260f, false, topLeft, arcSize, style = arcStroke)
                            for (i in 0 until DIAL_TICK_COUNT) {
                                val base = i * 4
                                val isMajor = i % 2 == 0
                                drawLine(
                                    color = if (isMajor) tickMajorColor else tickMinorColor,
                                    start = Offset(tickPts[base], tickPts[base + 1]),
                                    end = Offset(tickPts[base + 2], tickPts[base + 3]),
                                    strokeWidth = if (isMajor) majorTickW else minorTickW,
                                    cap = StrokeCap.Round
                                )
                            }
                            val sweep = activeSweepState.value
                            if (activeSpeedPositiveState.value && sweep > 0.5f) {
                                drawArc(activeBrush, 140f, sweep, false, topLeft, arcSize, style = arcStroke)
                                val tipRad = (140.0 + sweep) * (PI / 180.0)
                                val tipCenter = Offset(
                                    cx + (radius * cos(tipRad)).toFloat(),
                                    cy + (radius * sin(tipRad)).toFloat()
                                )
                                drawCircle(activeColorState.value.copy(alpha = 0.28f), tipGlowR, tipCenter)
                                drawCircle(Color.White, tipCoreR, tipCenter)
                            }
                            if (hasLimitNotch) {
                                drawLine(limitColorState.value, limStart, limEnd, strokeWidth = notchW, cap = StrokeCap.Round)
                            }
                        }
                    }
            )

            if (tier.showCornerGear) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .size(36.dp)
                        .shapeClickable(
                            shape = SHAPE_CHIP_7,
                            role = Role.Button,
                            contentDescription = "Настроить спидометр"
                        ) { onConfigure() }
                        .padding(2.dp),
                    contentAlignment = Alignment.TopStart
                ) {
                    Box(
                        modifier = Modifier
                            .background(palette.cardElevated, SHAPE_CHIP_7)
                            .border(1.dp, palette.cardBorder, SHAPE_CHIP_7)
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.GEAR, tint = palette.textSecondary, size = 12.dp)
                    }
                }
            }

            if (tier.showCornerLimitChip && speedLimitPreset != SpeedLimitPreset.OFF) {
                val chipBg = when (speedAlert) {
                    SpeedAlertState.EXCEEDING -> palette.danger
                    SpeedAlertState.APPROACHING -> palette.warning.copy(alpha = if (palette.isNight) 0.24f else 0.16f)
                    SpeedAlertState.NORMAL -> palette.cardElevated
                }
                val chipFg = when (speedAlert) {
                    SpeedAlertState.EXCEEDING -> palette.onDanger
                    SpeedAlertState.APPROACHING -> palette.warning
                    SpeedAlertState.NORMAL -> palette.accentText
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(2.dp)
                        .background(chipBg, SHAPE_CHIP_7)
                        .border(1.dp, if (speedAlert == SpeedAlertState.NORMAL) palette.cardBorder else chipFg.copy(alpha = 0.6f), SHAPE_CHIP_7)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    LacettiText(
                        text = speedLimitPreset.badgeRu,
                        color = chipFg,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        tabularNums = true
                    )
                }
            }

            Column(
                modifier = Modifier.padding(horizontal = if (tier.veryCompact) 12.dp else 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LacettiText(
                    text = speedInt.toString(),
                    color = when (speedAlert) {
                        SpeedAlertState.EXCEEDING -> palette.danger
                        SpeedAlertState.APPROACHING -> palette.warning
                        SpeedAlertState.NORMAL -> palette.textHero
                    },
                    fontSize = speedSp,
                    fontWeight = FontWeight.Black,
                    maxLines = 1,
                    tabularNums = true
                )
                val unitText = when {
                    isFromObd && tier.veryCompact -> "OBD • ${display.compass}"
                    isFromObd -> "км/ч • OBD"
                    else -> "км/ч • ${display.compass}"
                }
                LacettiText(
                    text = unitText,
                    color = if (isFromObd) palette.accentText else palette.textSecondary,
                    fontSize = unitSp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!tier.veryCompact) Spacer(Modifier.height(2.dp))
                val (subText, baseSubColor) = resolveSpeedoSubMetric(
                    subMetric, display, obdSlice, maintenanceConfig, tier.veryCompact, palette
                )
                val limitSuffix = if (!tier.showCornerLimitChip && speedLimitPreset != SpeedLimitPreset.OFF) {
                    " • ${speedLimitPreset.badgeRu}"
                } else ""
                LacettiText(
                    text = "$subText$limitSuffix",
                    color = when (speedAlert) {
                        SpeedAlertState.EXCEEDING -> palette.danger
                        SpeedAlertState.APPROACHING -> palette.warning
                        SpeedAlertState.NORMAL -> baseSubColor
                    },
                    fontSize = subSp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    tabularNums = true
                )
            }
        }
    }
}

/**
 * Adaptive live 4G Open-Meteo weather card with offline cached fallback, monochrome vector
 * Siberian black-ice badge, balanced wide 2-zone layout (`>= 280dp`), and tabular temp numerals.
 */
@Composable
fun WeatherWidget(
    weather: WeatherInfo?,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    detailMode: WeatherDetailMode = WeatherDetailMode.RANGE_AND_WIND,
    onConfigure: () -> Unit = {},
    initialSize: WidgetSize? = null
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val clockTickFlow = LocalClockTickFlow.current
    var tier by remember { mutableStateOf(WeatherCardTier.seedForSize(initialSize)) }
    val offlineUpdatedAtMs = weather?.takeIf { it.isOfflineCache }?.updatedAtMs
    val offlineIceFreshFlow = remember(clockTickFlow, dashboardActive, offlineUpdatedAtMs) {
        if (dashboardActive && clockTickFlow != null && offlineUpdatedAtMs != null) {
            clockTickFlow
                .map { tick -> isOfflineIceCacheFresh(tick.minuteEpoch, offlineUpdatedAtMs) }
                .distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialOfflineIceFresh = remember(clockTickFlow, dashboardActive, offlineUpdatedAtMs) {
        if (offlineUpdatedAtMs != null) {
            val nowMin = clockTickFlow?.let { readInitialState(it).minuteEpoch } ?: (System.currentTimeMillis() / 60_000L)
            isOfflineIceCacheFresh(nowMin, offlineUpdatedAtMs)
        } else {
            false
        }
    }
    val collectedOfflineIceFresh by offlineIceFreshFlow.collectAsStateWithLifecycle(
        initialValue = initialOfflineIceFresh
    )
    val iceCacheFresh = when {
        weather == null -> false
        !weather.isOfflineCache -> true
        clockTickFlow == null -> isOfflineIceCacheFresh(System.currentTimeMillis() / 60_000L, weather.updatedAtMs)
        else -> collectedOfflineIceFresh
    }

    GlassCard(
        modifier = modifier
            .shapeClickable(
                shape = SHAPE_CARD_22,
                role = Role.Button,
                contentDescription = "Погода, нажать для обновления",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigure()
                },
                onClick = onRefresh
            )
            .onSizeChanged { sz ->
                val next = WeatherCardTier.fromDp(sz.width / density, sz.height / density)
                if (next != tier) tier = next
            }
    ) {
        val compact = tier.compact
        val tight = tier.tight
        val veryCompact = tier.veryCompact
        val pad = if (veryCompact) 7.dp else if (tight) 8.dp else if (compact) 10.dp else 13.dp
        val tempSp = when {
            veryCompact -> if (tier.wide) 26.sp else 22.sp
            tight -> if (tier.wide) 30.sp else 24.sp
            compact -> if (tier.wide) 34.sp else 28.sp
            else -> if (tier.wide) 38.sp else 32.sp
        }
        val iconSp = when {
            veryCompact -> if (tier.wide) 24.sp else 20.sp
            tight -> if (tier.wide) 28.sp else 22.sp
            compact -> if (tier.wide) 32.sp else 26.sp
            else -> if (tier.wide) 36.sp else 30.sp
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(pad),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText(
                    text = "ПОГОДА",
                    color = palette.accentText,
                    fontSize = if (veryCompact || tight) 10.sp else 11.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.7.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(4.dp))
                val iceRisk = if (weather != null && iceCacheFresh) {
                    DriverAssistRules.evaluateBlackIceRisk(weather.tempC, weather.wmoCode)
                } else BlackIceRisk.NONE
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (iceRisk != BlackIceRisk.NONE) {
                        val isHigh = iceRisk == BlackIceRisk.HIGH
                        val iceBg = when {
                            palette.isNight && isHigh -> Color(0xFF3A1219)
                            palette.isNight -> Color(0xFF33220B)
                            isHigh -> Color(0xFFB91C1C)
                            else -> Color(0xFF92400E)
                        }
                        val iceFg = when {
                            palette.isNight && isHigh -> palette.danger
                            palette.isNight -> palette.warning
                            else -> Color(0xFFFFFFFF)
                        }
                        val iceBorder = if (palette.isNight) iceFg.copy(alpha = 0.72f) else iceBg
                        val iceLabel = if (tier.ultraNarrow) "Лёд!" else stripLeadingSnowflake(iceRisk.badgeRu)
                        Row(
                            modifier = Modifier
                                .background(iceBg, SHAPE_CHIP_7)
                                .border(1.dp, iceBorder, SHAPE_CHIP_7)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CockpitVectorIcon(icon = CockpitIcon.SNOWFLAKE, tint = iceFg, size = 11.dp, strokeWidth = 1.4.dp)
                            LacettiText(
                                text = iceLabel,
                                color = iceFg,
                                fontSize = if (veryCompact) 9.5.sp else 10.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (!(iceRisk != BlackIceRisk.NONE && tier.narrow)) {
                        LacettiText(
                            text = if (weather == null) "4G" else if (weather.isOfflineCache) "Кэш" else "Онлайн",
                            color = palette.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }

            if (weather != null) {
                val sign = if (weather.tempC > 0) "+" else ""
                val fullDetail = formatWeatherDetailLine(weather, detailMode, compact = false)
                val compactDetail = formatWeatherDetailLine(weather, detailMode, compact = true)
                if (tier.wide) {
                    Row(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (tier.wideTwoZone) 12.dp else 10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            LacettiText(text = weather.iconSymbol, fontSize = iconSp)
                            LacettiText("$sign${weather.tempC}°", color = palette.textHero, fontSize = tempSp, fontWeight = FontWeight.Black, maxLines = 1, tabularNums = true)
                        }
                        if (tier.wideTwoZone) {
                            Box(Modifier.width(1.dp).height(if (veryCompact) 28.dp else 40.dp).background(palette.cardBorder))
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                            LacettiText(
                                text = weather.conditionRu,
                                color = palette.textPrimary,
                                fontSize = if (veryCompact) 12.5.sp else if (compact) 14.sp else 15.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = if (tier.wideSplitBottom) 2 else 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (!tier.wideSplitBottom) {
                                Spacer(Modifier.height(if (veryCompact) 1.dp else 3.dp))
                                LacettiText(
                                    text = if (tier.wideTwoZone) fullDetail else compactDetail,
                                    color = palette.textSecondary,
                                    fontSize = if (veryCompact) 10.5.sp else if (compact) 11.5.sp else 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    tabularNums = true
                                )
                            }
                        }
                    }
                    if (tier.wideSplitBottom) {
                        LacettiText(fullDetail, color = palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (tight) 6.dp else 8.dp)
                    ) {
                        LacettiText(text = weather.iconSymbol, fontSize = iconSp)
                        Column(modifier = Modifier.weight(1f)) {
                            LacettiText("$sign${weather.tempC}°", color = palette.textHero, fontSize = tempSp, fontWeight = FontWeight.ExtraBold, maxLines = 1, tabularNums = true)
                            LacettiText(
                                text = weather.conditionRu,
                                color = palette.textPrimary,
                                fontSize = if (veryCompact) 11.sp else if (tight) 12.sp else 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (!veryCompact) {
                        LacettiText(
                            text = if (tier.narrow) compactDetail else fullDetail,
                            color = palette.textSecondary,
                            fontSize = if (tight) 10.sp else 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            tabularNums = true
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LacettiText("—°", color = palette.textHero, fontSize = tempSp, fontWeight = FontWeight.Bold, tabularNums = true)
                    LacettiText("Обновить по 4G", color = palette.textSecondary, fontSize = if (veryCompact) 11.sp else 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
