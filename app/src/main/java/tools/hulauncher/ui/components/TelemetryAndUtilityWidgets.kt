package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.automotive.WeatherCacheAgeBucket
import tools.hulauncher.automotive.WeatherForecastModel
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
import tools.hulauncher.service.SafetyUiState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.resolveWeatherCacheNowEpochMs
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
            wideSplitBottom = wDp >= 210f && wDp < 280f && hDp >= 115f,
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

internal fun resolveSpeedoSubTextColor(
    speedAlert: SpeedAlertState,
    baseSubColor: Color,
    palette: LacettiPalette
): Color = when (speedAlert) {
    SpeedAlertState.EXCEEDING -> palette.danger
    SpeedAlertState.APPROACHING -> if (baseSubColor == palette.danger) palette.danger else palette.warning
    SpeedAlertState.NORMAL -> baseSubColor
}

internal fun resolveWeatherIcon(wmoCode: Int, isNight: Boolean): CockpitIcon = when (wmoCode) {
    0 -> if (isNight) CockpitIcon.MOON else CockpitIcon.SUN
    1, 2 -> if (isNight) CockpitIcon.CLOUD else CockpitIcon.PARTLY_CLOUDY
    3 -> CockpitIcon.CLOUD
    45, 48 -> CockpitIcon.FOG
    51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82 -> CockpitIcon.RAIN
    71, 73, 75, 77, 85, 86 -> CockpitIcon.SNOWFLAKE
    95, 96, 99 -> CockpitIcon.STORM
    else -> CockpitIcon.CLOUD
}

internal fun resolveWeatherIconTint(icon: CockpitIcon, palette: LacettiPalette): Color = when (icon) {
    CockpitIcon.SUN, CockpitIcon.PARTLY_CLOUDY, CockpitIcon.STORM -> palette.warning
    CockpitIcon.MOON -> palette.accentText
    CockpitIcon.RAIN, CockpitIcon.SNOWFLAKE -> palette.cold
    else -> palette.textPrimary
}

internal fun resolveSpeedoFontSizesSp(tier: SpeedoTier, fontScale: Float): Triple<Float, Float, Float> {
    val fs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    val s = if (fs > 1.05f) (1.05f / fs).coerceIn(0.62f, 1f) else 1f
    val baseSpd = if (tier.veryCompact) 28f else if (tier.compact) 38f else 44f
    val baseUnit = if (tier.veryCompact) 10.5f else if (tier.compact) 11.5f else 13f
    val baseSub = if (tier.veryCompact || tier.compact) 10.5f else 11.5f
    return Triple((baseSpd * s).coerceAtLeast(if (tier.veryCompact) 19f else 24f), (baseUnit * s).coerceAtLeast(7.8f), (baseSub * s).coerceAtLeast(7.5f))
}

@Immutable
internal data class WeatherTextSpec(
    val padDp: Float, val tempSp: Float, val iconDp: Float, val headerSp: Float,
    val condSp: Float, val detailSp: Float, val attrSp: Float, val compactIceLabel: Boolean
)

internal fun resolveWeatherTextSpec(tier: WeatherCardTier, cardWidthDp: Float, fontScale: Float): WeatherTextSpec {
    val fs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    val w = if (cardWidthDp.isFinite() && cardWidthDp > 0f) cardWidthDp else 220f
    val s = if (fs > 1.05f) (1.05f / fs).coerceIn(0.62f, 1f) else 1f
    val iScale = if (fs > 1.15f) (1.10f / fs).coerceIn(0.74f, 1f) else 1f
    val basePad = if (tier.veryCompact) 7f else if (tier.tight) 8f else if (tier.compact) 10f else 13f
    val padDp = if (fs >= 1.2f) (basePad - 2f).coerceAtLeast(5f) else basePad
    val baseTemp = when {
        tier.veryCompact -> if (tier.wide) 26f else 22f
        tier.tight -> if (tier.wide) 30f else 24f
        tier.compact -> if (tier.wide) 34f else 28f
        else -> if (tier.wide) 38f else 32f
    }
    val baseIcon = when {
        tier.veryCompact -> if (tier.wide) 24f else 20f
        tier.tight -> if (tier.wide) 28f else 22f
        tier.compact -> if (tier.wide) 32f else 26f
        else -> if (tier.wide) 36f else 30f
    }
    val baseCond = if (tier.wide) (if (tier.veryCompact) 12.5f else if (tier.compact) 14f else 15.5f)
    else (if (tier.veryCompact) 11f else if (tier.tight) 12f else 13f)
    val baseDetail = if (tier.wide) (if (tier.veryCompact) 10.5f else if (tier.compact) 11.5f else 12.5f)
    else (if (tier.tight) 10.5f else 11f)
    val baseHdr = if (tier.veryCompact || tier.tight) 10.5f else 11.5f
    val attrSp = if (fs >= 1.4f) 6.8f else if (tier.veryCompact || tier.tight || fs > 1.15f) 7.5f else 8.5f
    return WeatherTextSpec(
        padDp = padDp, tempSp = (baseTemp * s).coerceAtLeast(16.5f), iconDp = (baseIcon * iScale).coerceAtLeast(18f),
        headerSp = (baseHdr * s).coerceAtLeast(8f), condSp = (baseCond * s).coerceAtLeast(8.5f),
        detailSp = (baseDetail * s).coerceAtLeast(7.8f), attrSp = attrSp,
        compactIceLabel = tier.ultraNarrow || w < 230f * fs.coerceIn(1f, 1.6f)
    )
}

internal fun shouldShowWeatherStatusBadge(hasIceRisk: Boolean, narrow: Boolean, cardWidthDp: Float, fontScale: Float): Boolean {
    if (!hasIceRisk) return true
    val w = if (cardWidthDp.isFinite() && cardWidthDp > 0f) cardWidthDp else 220f
    val fs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    return !narrow && w >= 265f * fs.coerceIn(1f, 1.6f)
}

internal fun resolveWeatherAttributionVisibleText(tier: WeatherCardTier): String =
    if (tier.veryCompact || tier.tight || tier.narrow) "Open-Meteo (CC BY 4.0)" else WeatherInfo.ATTRIBUTION_TEXT

internal fun resolveWeatherAttributionVisibleText(
    tier: WeatherCardTier,
    cardWidthDp: Float,
    fontScale: Float
): String {
    val safeScale = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    val safeW = if (cardWidthDp.isFinite() && cardWidthDp > 0f) cardWidthDp else 220f
    return if (tier.veryCompact || tier.tight || tier.narrow || safeW < 260f * safeScale) {
        "Open-Meteo (CC BY 4.0)"
    } else {
        WeatherInfo.ATTRIBUTION_TEXT
    }
}

/**
 * Precision digital-cluster GPS / OBD Speedometer widget with precomputed radial dial ticks,
 * machined inner bezel hairline, `0` start-cap mark, speed-limit threshold notch, two-stop
 * gradient sweep arc + glowing tip dot (cached in `drawWithCache` inside an isolated
 * `.graphicsLayer()` RenderNode), static root semantics, and strict OBD/GNSS slice isolation.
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
    initialSize: WidgetSize? = null,
    safetyFlow: StateFlow<SafetyUiState>? = null
) {
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    var tier by remember { mutableStateOf(SpeedoTier.seedForSize(initialSize)) }

    GlassCard(
        modifier = modifier
            .shapeClickable(
                shape = SHAPE_CARD_22,
                role = Role.Button,
                contentDescription = "Спидометр, нажать для смены порога скорости",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigure()
                },
                onClick = onCycleSpeedLimit
            )
            .onSizeChanged { sz ->
                if (sz.width > 0 && sz.height > 0) {
                    val next = SpeedoTier.fromDp(sz.width / density, sz.height / density)
                    if (next != tier) tier = next
                }
            }
    ) {
        Box(modifier = Modifier.fillMaxSize().padding(8.dp), contentAlignment = Alignment.Center) {
            SpeedometerContentLeaf(
                telemetryFlow = telemetryFlow,
                obdFlow = obdFlow,
                speedLimitPreset = speedLimitPreset,
                speedSource = speedSource,
                subMetric = subMetric,
                maintenanceConfig = maintenanceConfig,
                tier = tier
            )

            if (tier.showCornerGear) {
                SpeedoCornerGearLeaf(safetyFlow, onConfigure, Modifier.align(Alignment.TopStart))
            }
        }
    }
}

@Composable
private fun SpeedoCornerGearLeaf(
    safetyFlow: StateFlow<SafetyUiState>?,
    onConfigure: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (rememberDriveLockActive(safetyFlow)) return
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .size(44.dp)
            .shapeClickable(SHAPE_CHIP_7, role = Role.Button, contentDescription = "Настроить спидометр") { onConfigure() }
            .padding(2.dp),
        contentAlignment = Alignment.TopStart
    ) {
        Box(
            modifier = Modifier
                .heightIn(min = 24.dp)
                .background(palette.cardElevated, SHAPE_CHIP_7)
                .border(1.dp, palette.interactiveControlBorder, SHAPE_CHIP_7)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            CockpitVectorIcon(icon = CockpitIcon.GEAR, tint = palette.textSecondary, size = 12.dp)
        }
    }
}

@Composable
private fun BoxScope.SpeedometerContentLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    obdFlow: StateFlow<ObdLiveState>?,
    speedLimitPreset: SpeedLimitPreset,
    speedSource: SpeedSource,
    subMetric: SpeedoSubMetric,
    maintenanceConfig: MaintenanceConfig,
    tier: SpeedoTier
) {
    val palette = LocalLacettiPalette.current
    val dashboardActive = LocalDashboardActive.current

    val display = rememberGatedStateSlice(
        flow = telemetryFlow,
        active = dashboardActive,
        key1 = subMetric
    ) { SpeedoMetricFormatter.projectDisplay(it, subMetric) }

    val obdSource = if (speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK || subMetric.requiresObd) obdFlow else null
    val obdSlice = if (obdSource != null) {
        rememberGatedStateSlice(
            flow = obdSource,
            active = dashboardActive,
            key1 = speedSource,
            key2 = subMetric
        ) { SpeedoMetricFormatter.projectObdSlice(it, speedSource, subMetric) }
    } else {
        SpeedoObdSlice()
    }

    val (speedInt, isFromObd) = WidgetMetricsEngine.resolveDisplaySpeed(
        gpsSpeedKmh = display.gpsSpeedInt.toDouble(),
        obdSpeedKmh = obdSlice.speedKmh,
        obdHasLive = obdSlice.hasLive,
        source = speedSource
    )

    val fontScale = LocalDensity.current.fontScale
    val sweepFraction = (speedInt / 160f).coerceIn(0f, 1f)
    val strokeDp = if (tier.veryCompact) 7.dp else if (tier.compact) 9.dp else 10.dp
    val (speedSpF, unitSpF, subSpF) = resolveSpeedoFontSizesSp(tier, fontScale)
    val speedSp = speedSpF.sp; val unitSp = unitSpF.sp; val subSp = subSpF.sp
    val speedAlert = DriverAssistRules.evaluateSpeedAlert(speedInt, speedLimitPreset)
    val limitFraction = if (speedLimitPreset != SpeedLimitPreset.OFF) (speedLimitPreset.limitKmh / 160f).coerceIn(0f, 1f) else -1f
    val activeSweepState = rememberUpdatedState(260f * sweepFraction)
    val activeSpeedPositiveState = rememberUpdatedState(speedInt > 0)
    val activeAlertState = rememberUpdatedState(speedAlert)
    val showLimitBadge = tier.showCornerLimitChip && speedLimitPreset != SpeedLimitPreset.OFF
    val dialTopInsetDp = if (showLimitBadge) (if (fontScale > 1.1f) 9.dp else 5.dp) else 3.dp

    SpeedometerDialCanvas(
        strokeDp = strokeDp,
        limitFraction = limitFraction,
        palette = palette,
        activeSweepState = activeSweepState,
        activeSpeedPositiveState = activeSpeedPositiveState,
        activeAlertState = activeAlertState,
        topInsetDp = dialTopInsetDp
    )

    if (showLimitBadge) {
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
        val badgeSp = if (fontScale > 1.15f) 9.sp else 10.5.sp
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(1.dp)
                .heightIn(min = 20.dp)
                .background(chipBg, SHAPE_CHIP_7)
                .border(1.dp, if (speedAlert == SpeedAlertState.NORMAL) palette.cardBorder else chipFg.copy(alpha = 0.6f), SHAPE_CHIP_7)
                .padding(horizontal = 5.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(
                text = speedLimitPreset.badgeRu,
                color = chipFg,
                fontSize = badgeSp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                tabularNums = true
            )
        }
    }

    Column(
        modifier = Modifier.padding(
            start = if (tier.veryCompact) 12.dp else 16.dp,
            end = if (tier.veryCompact) 12.dp else 16.dp,
            bottom = if (tier.veryCompact || fontScale > 1.15f) 3.dp else 7.dp
        ),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SpeedometerNumberLeaf(speedInt = speedInt, speedAlert = speedAlert, fontSize = speedSp, palette = palette)
        val showCompass = if (subMetric == SpeedoSubMetric.GNSS_STATUS) display.hasFix else display.gpsSpeedInt > 0
        val unitText = when {
            isFromObd && tier.veryCompact -> if (showCompass) "OBD • ${display.compass}" else "OBD"
            isFromObd -> "км/ч • OBD"
            showCompass -> "км/ч • ${display.compass}"
            else -> "км/ч"
        }
        LacettiText(unitText, color = if (isFromObd) palette.accentText else palette.textSecondary, fontSize = unitSp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!tier.veryCompact && fontScale <= 1.15f) Spacer(Modifier.height(2.dp))
        val (subText, baseSubColor) = SpeedoMetricFormatter.resolveSubMetric(
            subMetric, display, obdSlice, maintenanceConfig, tier.veryCompact, palette
        )
        val limitSuffix = if (!tier.showCornerLimitChip && speedLimitPreset != SpeedLimitPreset.OFF) {
            " • ${speedLimitPreset.badgeRu}"
        } else ""
        LacettiText(
            text = "$subText$limitSuffix",
            color = resolveSpeedoSubTextColor(speedAlert, baseSubColor, palette),
            fontSize = subSp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
        )
    }
}

@Composable
private fun SpeedometerNumberLeaf(
    speedInt: Int,
    speedAlert: SpeedAlertState,
    fontSize: androidx.compose.ui.unit.TextUnit,
    palette: LacettiPalette
) {
    LacettiText(
        text = speedInt.toString(),
        color = when (speedAlert) {
            SpeedAlertState.EXCEEDING -> palette.danger
            SpeedAlertState.APPROACHING -> palette.warning
            SpeedAlertState.NORMAL -> palette.textHero
        },
        fontSize = fontSize,
        fontWeight = FontWeight.Black,
        maxLines = 1,
        tabularNums = true
    )
}

@Composable
private fun SpeedometerDialCanvas(
    strokeDp: androidx.compose.ui.unit.Dp,
    limitFraction: Float,
    palette: LacettiPalette,
    activeSweepState: State<Float>,
    activeSpeedPositiveState: State<Boolean>,
    activeAlertState: State<SpeedAlertState>,
    topInsetDp: androidx.compose.ui.unit.Dp = 3.dp
) {
    val trackColor = if (palette.isNight) Color(0xFFFFFFFF).copy(alpha = 0.22f) else Color(0xFF0E1B33).copy(alpha = 0.20f)
    val innerRingColor = if (palette.isNight) Color(0xFFFFFFFF).copy(alpha = 0.08f) else Color(0xFF0E1B33).copy(alpha = 0.08f)
    val tickMajorColor = if (palette.isNight) Color(0xFFFFFFFF).copy(alpha = 0.34f) else Color(0xFF0E1B33).copy(alpha = 0.30f)
    val tickMinorColor = if (palette.isNight) Color(0xFFFFFFFF).copy(alpha = 0.18f) else Color(0xFF0E1B33).copy(alpha = 0.16f)
    val zeroCapColor = palette.accent.copy(alpha = 0.78f)
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 3.dp, end = 3.dp, top = topInsetDp, bottom = 3.dp)
            .graphicsLayer()
            .drawWithCache {
                val strokeW = strokeDp.toPx()
                val diameter = (minOf(size.width, size.height) - strokeW - 6f).coerceAtLeast(16f)
                val radius = diameter * 0.5f; val cx = size.width * 0.5f; val cy = size.height * 0.5f
                val topLeft = Offset(cx - radius, cy - radius); val arcSize = Size(diameter, diameter)
                val arcStroke = Stroke(width = strokeW, cap = StrokeCap.Round)
                val innerRingStroke = Stroke(width = 1.dp.toPx().coerceAtLeast(1f))
                val majorTickW = 2.dp.toPx().coerceAtLeast(1.4f); val minorTickW = 1.2.dp.toPx().coerceAtLeast(1f)
                val notchW = 2.6.dp.toPx().coerceAtLeast(2f)
                val majorInR = (radius - strokeW * 0.5f - 6.dp.toPx()).coerceAtLeast(4f)
                val minorInR = (radius - strokeW * 0.5f - 3.5.dp.toPx()).coerceAtLeast(4f)
                val tickOutR = (radius - strokeW * 0.5f - 1.dp.toPx()).coerceAtLeast(5f)
                val innerRingR = (majorInR - 3.dp.toPx()).coerceAtLeast(4f)
                val tickPts = FloatArray(DIAL_TICK_COUNT * 4)
                for (i in 0 until DIAL_TICK_COUNT) {
                    val angleRad = (140.0 + (260.0 * i / (DIAL_TICK_COUNT - 1))) * (PI / 180.0)
                    val cosA = cos(angleRad).toFloat(); val sinA = sin(angleRad).toFloat()
                    val inR = if (i % 2 == 0) majorInR else minorInR
                    val base = i * 4
                    tickPts[base] = cx + cosA * inR; tickPts[base + 1] = cy + sinA * inR
                    tickPts[base + 2] = cx + cosA * tickOutR; tickPts[base + 3] = cy + sinA * tickOutR
                }
                val zeroRad = 140.0 * (PI / 180.0); val zeroCos = cos(zeroRad).toFloat(); val zeroSin = sin(zeroRad).toFloat()
                val zeroStart = Offset(cx + zeroCos * majorInR, cy + zeroSin * majorInR)
                val zeroEnd = Offset(cx + zeroCos * (radius + strokeW * 0.32f), cy + zeroSin * (radius + strokeW * 0.32f))
                val hasLimitNotch = limitFraction >= 0f
                val limitRad = (140.0 + 260.0 * limitFraction.coerceIn(0f, 1f)) * (PI / 180.0)
                val limCos = cos(limitRad).toFloat(); val limSin = sin(limitRad).toFloat()
                val limStart = Offset(cx + limCos * (radius - strokeW * 0.72f), cy + limSin * (radius - strokeW * 0.72f))
                val limEnd = Offset(cx + limCos * (radius + strokeW * 0.62f), cy + limSin * (radius + strokeW * 0.62f))
                val gradStart = Offset(topLeft.x, topLeft.y + diameter); val gradEnd = Offset(topLeft.x + diameter, topLeft.y)
                val normalBrush = Brush.linearGradient(listOf(palette.accentSecondary, palette.accent), gradStart, gradEnd)
                val approachBrush = Brush.linearGradient(listOf(palette.accentSecondary, palette.warning), gradStart, gradEnd)
                val exceedBrush = Brush.linearGradient(listOf(palette.accentSecondary, palette.danger), gradStart, gradEnd)
                val normalTipGlow = palette.accent.copy(alpha = 0.28f)
                val approachTipGlow = palette.warning.copy(alpha = 0.28f)
                val exceedTipGlow = palette.danger.copy(alpha = 0.28f)
                val tipGlowR = strokeW * 0.74f; val tipCoreR = strokeW * 0.38f; val tipZero = Offset(cx + radius, cy)
                onDrawBehind {
                    drawCircle(innerRingColor, radius = innerRingR, center = Offset(cx, cy), style = innerRingStroke)
                    drawArc(trackColor, 140f, 260f, false, topLeft, arcSize, style = arcStroke)
                    for (i in 1 until DIAL_TICK_COUNT) {
                        val base = i * 4; val isMajor = i % 2 == 0
                        drawLine(
                            color = if (isMajor) tickMajorColor else tickMinorColor,
                            start = Offset(tickPts[base], tickPts[base + 1]),
                            end = Offset(tickPts[base + 2], tickPts[base + 3]),
                            strokeWidth = if (isMajor) majorTickW else minorTickW, cap = StrokeCap.Round
                        )
                    }
                    drawLine(zeroCapColor, zeroStart, zeroEnd, strokeWidth = majorTickW, cap = StrokeCap.Round)
                    val alert = activeAlertState.value
                    val sweep = activeSweepState.value
                    if (activeSpeedPositiveState.value && sweep > 0.5f) {
                        val brush = when (alert) {
                            SpeedAlertState.EXCEEDING -> exceedBrush
                            SpeedAlertState.APPROACHING -> approachBrush
                            SpeedAlertState.NORMAL -> normalBrush
                        }
                        val glow = when (alert) {
                            SpeedAlertState.EXCEEDING -> exceedTipGlow
                            SpeedAlertState.APPROACHING -> approachTipGlow
                            SpeedAlertState.NORMAL -> normalTipGlow
                        }
                        drawArc(brush, 140f, sweep, false, topLeft, arcSize, style = arcStroke)
                        rotate(degrees = 140f + sweep, pivot = Offset(cx, cy)) {
                            drawCircle(glow, tipGlowR, tipZero); drawCircle(Color.White, tipCoreR, tipZero)
                        }
                    }
                    if (hasLimitNotch) {
                        val notchColor = if (alert == SpeedAlertState.EXCEEDING) palette.danger else palette.warning
                        drawLine(notchColor, limStart, limEnd, strokeWidth = notchW, cap = StrokeCap.Round)
                    }
                }
            }
    )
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
    initialSize: WidgetSize? = null,
    isRefreshing: Boolean = false,
    onOpenForecast: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val densityLocal = LocalDensity.current
    val density = densityLocal.density
    val fontScale = densityLocal.fontScale
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val clockTickFlow = LocalClockTickFlow.current
    var tier by remember { mutableStateOf(WeatherCardTier.seedForSize(initialSize)) }
    var cardWidthDp by remember { mutableFloatStateOf(220f) }
    val nowMinuteEpoch = if (clockTickFlow != null) {
        rememberGatedStateSlice(
            flow = clockTickFlow,
            active = dashboardActive
        ) { tick -> tick.minuteEpoch }
    } else {
        System.currentTimeMillis() / 60_000L
    }
    val weatherFresh = weather != null && WeatherMetricFormatter.isReadingFresh(weather, nowMinuteEpoch)
    val nowEpochMs = resolveWeatherCacheNowEpochMs(nowMinuteEpoch, weather?.updatedAtMs ?: 0L)
    val ageBucket = WeatherForecastModel.resolveCacheAgeBucket(weather?.updatedAtMs ?: 0L, nowEpochMs, isRefreshing)
    val statusBadgeRu = WeatherForecastModel.formatWidgetStatusBadgeRu(weather?.updatedAtMs ?: 0L, nowEpochMs, isRefreshing)
    val cardTapAction = if (weather != null && onOpenForecast != null) onOpenForecast else onRefresh
    val cardDesc = if (weather != null && onOpenForecast != null) {
        "Погода, нажать для прогноза на 5 дней. ${WeatherInfo.ATTRIBUTION_FULL}"
    } else {
        "Погода, нажать для обновления. ${WeatherInfo.ATTRIBUTION_FULL}"
    }

    GlassCard(
        modifier = modifier
            .shapeClickable(
                shape = SHAPE_CARD_22,
                role = Role.Button,
                contentDescription = cardDesc,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigure()
                },
                onClick = cardTapAction
            )
            .onSizeChanged { sz ->
                if (sz.width > 0 && sz.height > 0) {
                    val wDp = sz.width / density
                    cardWidthDp = wDp
                    val next = WeatherCardTier.fromDp(wDp, sz.height / density)
                    if (next != tier) tier = next
                }
            }
    ) {
        val tight = tier.tight; val veryCompact = tier.veryCompact
        val wSpec = resolveWeatherTextSpec(tier, cardWidthDp, fontScale)
        val pad = wSpec.padDp.dp; val tempSp = wSpec.tempSp.sp; val iconDp = wSpec.iconDp.dp
        val iconStroke = if (veryCompact) 1.7.dp else 2.dp

        Column(modifier = Modifier.fillMaxSize().padding(pad), verticalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                LacettiText("ПОГОДА", color = palette.accentText, fontSize = wSpec.headerSp.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.7.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(4.dp))
                val iceRisk = if (weather != null && weatherFresh) DriverAssistRules.evaluateBlackIceRisk(weather.tempC, weather.wmoCode) else BlackIceRisk.NONE
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (iceRisk != BlackIceRisk.NONE) {
                        val isHigh = iceRisk == BlackIceRisk.HIGH
                        val iceBg = when { palette.isNight && isHigh -> Color(0xFF3A1219); palette.isNight -> Color(0xFF33220B); isHigh -> Color(0xFFB91C1C); else -> Color(0xFF92400E) }
                        val iceFg = when { palette.isNight && isHigh -> palette.danger; palette.isNight -> palette.warning; else -> Color(0xFFFFFFFF) }
                        val iceBorder = if (palette.isNight) iceFg.copy(alpha = 0.72f) else iceBg
                        val iceLabel = if (wSpec.compactIceLabel) "Лёд!" else WeatherMetricFormatter.stripLeadingSnowflake(iceRisk.badgeRu)
                        Row(
                            modifier = Modifier.background(iceBg, SHAPE_CHIP_7).border(1.dp, iceBorder, SHAPE_CHIP_7).padding(horizontal = 6.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically
                        ) {
                            CockpitVectorIcon(icon = CockpitIcon.SNOWFLAKE, tint = iceFg, size = 11.dp, strokeWidth = 1.4.dp)
                            LacettiText(iceLabel, color = iceFg, fontSize = (wSpec.headerSp).coerceAtMost(10.5f).sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (shouldShowWeatherStatusBadge(iceRisk != BlackIceRisk.NONE, tier.narrow, cardWidthDp, fontScale)) {
                        val badgeColor = when {
                            isRefreshing -> palette.accentText
                            ageBucket == WeatherCacheAgeBucket.STALE || ageBucket == WeatherCacheAgeBucket.EXPIRED -> palette.warning
                            else -> palette.textSecondary
                        }
                        LacettiText(statusBadgeRu, color = badgeColor, fontSize = wSpec.headerSp.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }

            if (weather != null) {
                val sign = if (weather.tempC > 0) "+" else ""
                val fullDetail = WeatherMetricFormatter.formatDetailLine(weather, detailMode, compact = false)
                val compactDetail = WeatherMetricFormatter.formatDetailLine(weather, detailMode, compact = true)
                val weatherIcon = resolveWeatherIcon(weather.wmoCode, palette.isNight)
                val weatherTint = resolveWeatherIconTint(weatherIcon, palette)
                if (tier.wide) {
                    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(if (tier.wideTwoZone) 12.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            CockpitVectorIcon(icon = weatherIcon, tint = weatherTint, size = iconDp, strokeWidth = iconStroke)
                            LacettiText("$sign${weather.tempC}°", color = palette.textHero, fontSize = tempSp, fontWeight = FontWeight.Black, maxLines = 1, tabularNums = true)
                        }
                        if (tier.wideTwoZone) Box(Modifier.width(1.dp).height(if (veryCompact) 28.dp else 40.dp).background(palette.cardBorder))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                            LacettiText(weather.conditionRu, color = palette.textPrimary, fontSize = wSpec.condSp.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (!tier.wideSplitBottom) {
                                Spacer(Modifier.height(if (veryCompact || fontScale > 1.15f) 1.dp else 3.dp))
                                LacettiText(if (tier.wideTwoZone) fullDetail else compactDetail, color = palette.textSecondary, fontSize = wSpec.detailSp.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
                            }
                        }
                    }
                    if (tier.wideSplitBottom) {
                        LacettiText(fullDetail, color = palette.textSecondary, fontSize = wSpec.detailSp.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
                    }
                } else {
                    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(if (tight) 6.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CockpitVectorIcon(icon = weatherIcon, tint = weatherTint, size = iconDp, strokeWidth = iconStroke)
                        Column(modifier = Modifier.weight(1f)) {
                            LacettiText("$sign${weather.tempC}°", color = palette.textHero, fontSize = tempSp, fontWeight = FontWeight.ExtraBold, maxLines = 1, tabularNums = true)
                            LacettiText(weather.conditionRu, color = palette.textPrimary, fontSize = wSpec.condSp.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (!veryCompact) {
                        LacettiText(if (tier.narrow) compactDetail else fullDetail, color = palette.textSecondary, fontSize = wSpec.detailSp.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
                    }
                }
                LacettiText(resolveWeatherAttributionVisibleText(tier, cardWidthDp, fontScale), color = palette.textMuted, fontSize = wSpec.attrSp.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                Row(Modifier.fillMaxWidth().weight(1f), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Row(Modifier.weight(1f, fill = false), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        CockpitVectorIcon(icon = CockpitIcon.CLOUD, tint = palette.textMuted, size = iconDp, strokeWidth = iconStroke)
                        LacettiText("Нет данных", color = palette.textSecondary, fontSize = if (veryCompact) 12.sp else 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.width(6.dp))
                    Row(
                        modifier = Modifier.heightIn(min = if (veryCompact) 34.dp else 46.dp).background(palette.accentSoft, SHAPE_CHIP_7).border(1.5.dp, palette.accent, SHAPE_CHIP_7).padding(horizontal = if (veryCompact) 8.dp else 12.dp, vertical = if (veryCompact) 4.dp else 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.REFRESH, tint = palette.accentText, size = 13.dp, strokeWidth = 1.8.dp)
                        if (!tier.ultraNarrow) LacettiText("Обновить", color = palette.accentText, fontSize = if (veryCompact) 10.5.sp else 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
