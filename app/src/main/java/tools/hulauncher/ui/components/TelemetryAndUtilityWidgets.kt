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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.SpeedAlertState
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.abs
import kotlin.math.roundToInt

private val SHAPE_CARD_22 = RoundedCornerShape(22.dp)
private val SHAPE_CHIP_7 = RoundedCornerShape(7.dp)
private const val WEATHER_ICE_MAX_CACHE_AGE_MINUTES = 360L

internal fun isOfflineIceCacheFresh(minuteEpoch: Long, updatedAtMs: Long): Boolean =
    updatedAtMs > 0L && (minuteEpoch - (updatedAtMs / 60_000L)) in 0L..WEATHER_ICE_MAX_CACHE_AGE_MINUTES

@Immutable
internal data class SpeedoDisplay(
    val gpsSpeedInt: Int,
    val compass: String,
    val satellitesVisible: Int,
    val satellitesUsed: Int,
    val hasFix: Boolean,
    val tripDistTenths: Int = 0,
    val tripMins: Int = 0,
    val lifetimeGpsTenthsKm: Int = 0,
    val lifetimeEngineMins: Int = 0
)

@Immutable
internal data class SpeedoObdSlice(
    val hasLive: Boolean = false,
    val speedKmh: Int? = null,
    val coolantTempC: Int? = null,
    val batteryTenths: Int? = null,
    val rpm: Int? = null,
    val distSinceDtcKm: Int? = null,
    val isCoolantAlerting: Boolean = false,
    val isBatteryAlerting: Boolean = false,
    val distUnsupported: Boolean = false
)

@Immutable
private data class SpeedoTier(
    val veryCompact: Boolean = false,
    val compact: Boolean = false,
    val showCornerLimitChip: Boolean = false
)

@Immutable
private data class WeatherCardTier(
    val compact: Boolean = false,
    val tight: Boolean = false,
    val veryCompact: Boolean = false,
    val wide: Boolean = false,
    val wideSplitBottom: Boolean = false,
    val narrow: Boolean = false,
    val ultraNarrow: Boolean = false
)

private fun TelemetryState.toSpeedoDisplay(subMetric: SpeedoSubMetric): SpeedoDisplay = SpeedoDisplay(
    gpsSpeedInt = if (speedKmh.isFinite() && speedKmh >= 0.0) speedKmh.roundToInt().coerceIn(0, 300) else 0,
    compass = TileCoordMath.headingToRussianCompass(bearingDeg),
    satellitesVisible = satellitesVisible,
    satellitesUsed = satellitesUsed,
    hasFix = hasFix,
    tripDistTenths = if (subMetric == SpeedoSubMetric.TRIP_DISTANCE) {
        (trip.distanceKm * 10.0).let { if (it.isFinite()) it.roundToInt().coerceAtLeast(0) else 0 }
    } else 0,
    tripMins = if (subMetric == SpeedoSubMetric.TRIP_TIME) (trip.elapsedMs / 60_000L).toInt().coerceAtLeast(0) else 0,
    lifetimeGpsTenthsKm = if (subMetric == SpeedoSubMetric.OIL_REMAINING) {
        (lifetimeGpsKm * 10.0).let { if (it.isFinite()) it.roundToInt().coerceAtLeast(0) else 0 }
    } else 0,
    lifetimeEngineMins = if (subMetric == SpeedoSubMetric.OIL_REMAINING) {
        (lifetimeEngineSec / 60L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    } else 0
)

private fun ObdLiveState.toSpeedoObdSlice(): SpeedoObdSlice = SpeedoObdSlice(
    hasLive = hasLiveReadings,
    speedKmh = speedKmh,
    coolantTempC = coolantTempC,
    batteryTenths = batteryVolts?.takeIf { it.isFinite() }?.let { (it * 10.0).roundToInt() },
    rpm = rpm,
    distSinceDtcKm = distSinceDtcKm,
    isCoolantAlerting = isCoolantAlerting,
    isBatteryAlerting = isBatteryAlerting,
    distUnsupported = ObdPid.DIST_SINCE_DTC in unsupportedPids
)

/**
 * Adaptive GPS / OBD Speedometer widget with dynamic arc gauge, tap-to-cycle road speed threshold
 * (78 / 108 / 128 / Off), configurable secondary metric, and long-press / corner gear customization.
 * Collects narrow `distinctUntilChanged` slices and gates OBD collection via `emptyFlow()`.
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
    onConfigure: () -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    var tier by remember { mutableStateOf(SpeedoTier()) }

    val displayFlow = remember(telemetryFlow, subMetric, dashboardActive) {
        if (dashboardActive) {
            telemetryFlow.map { it.toSpeedoDisplay(subMetric) }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialDisplay = remember(telemetryFlow, subMetric, dashboardActive) {
        telemetryFlow.value.toSpeedoDisplay(subMetric)
    }
    val display by displayFlow.collectAsStateWithLifecycle(initialValue = initialDisplay)

    val obdSource = if (speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK || subMetric.requiresObd) obdFlow else null
    val activeObdFlow = remember(obdSource, dashboardActive) {
        if (dashboardActive && obdSource != null) {
            obdSource.map(ObdLiveState::toSpeedoObdSlice).distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val initialObd = remember(obdSource, dashboardActive) {
        obdSource?.value?.toSpeedoObdSlice() ?: SpeedoObdSlice()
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

    val trackColorState = rememberUpdatedState(palette.cardBorder)
    val activeColorState = rememberUpdatedState(alertColor)
    val activeSweepState = rememberUpdatedState(260f * sweepFraction)

    GlassCard(
        modifier = modifier
            .shapeClickable(
                shape = SHAPE_CARD_22,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigure()
                },
                onClick = onCycleSpeedLimit
            )
            .onSizeChanged { sz ->
                val wDp = sz.width / density
                val hDp = sz.height / density
                val minDp = minOf(wDp, hDp)
                val next = SpeedoTier(
                    veryCompact = minDp < 105f,
                    compact = minDp < 142f,
                    showCornerLimitChip = wDp >= 210f && wDp > hDp * 1.45f
                )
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
                        val diameter = (minOf(size.width, size.height) - strokeW).coerceAtLeast(12f)
                        val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
                        val arcSize = Size(diameter, diameter)
                        val arcStroke = Stroke(width = strokeW, cap = StrokeCap.Round)
                        onDrawBehind {
                            drawArc(trackColorState.value, 140f, 260f, false, topLeft, arcSize, style = arcStroke)
                            drawArc(activeColorState.value, 140f, activeSweepState.value, false, topLeft, arcSize, style = arcStroke)
                        }
                    }
            )

            if (tier.showCornerLimitChip) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .size(36.dp)
                        .shapeClickable(SHAPE_CHIP_7) { onConfigure() }
                        .padding(2.dp),
                    contentAlignment = Alignment.TopStart
                ) {
                    Box(
                        modifier = Modifier
                            .background(palette.cardElevated, SHAPE_CHIP_7)
                            .border(1.dp, palette.cardBorder, SHAPE_CHIP_7)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText("⚙", color = palette.textSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }

                val chipBg = when (speedAlert) {
                    SpeedAlertState.EXCEEDING -> palette.danger
                    SpeedAlertState.APPROACHING -> palette.warning.copy(alpha = if (palette.isNight) 0.24f else 0.18f)
                    SpeedAlertState.NORMAL -> palette.cardElevated
                }
                val chipFg = when (speedAlert) {
                    SpeedAlertState.EXCEEDING -> palette.onDanger
                    SpeedAlertState.APPROACHING -> if (palette.isNight) palette.warning else Color(0xFF92400E)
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
                        maxLines = 1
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
                    maxLines = 1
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
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

internal fun resolveSpeedoSubMetric(
    subMetric: SpeedoSubMetric,
    display: SpeedoDisplay,
    obd: SpeedoObdSlice,
    maintenanceConfig: MaintenanceConfig,
    veryCompact: Boolean,
    palette: LacettiPalette
): Pair<String, Color> = when (subMetric) {
    SpeedoSubMetric.GNSS_STATUS -> {
        val text = when {
            display.satellitesVisible > 0 -> "GNSS ${display.satellitesUsed}/${display.satellitesVisible}"
            display.hasFix -> "GPS OK"
            else -> "Поиск GPS"
        }
        text to if (display.hasFix) palette.success else palette.warning
    }
    SpeedoSubMetric.COOLANT_BATTERY -> {
        val voltsStr = obd.batteryTenths?.let { tenths ->
            val sign = if (tenths < 0) "-" else ""
            "$sign${abs(tenths / 10)}.${abs(tenths % 10)}V"
        }
        val text = when {
            !obd.hasLive -> "OBD —"
            obd.coolantTempC != null && voltsStr != null -> "${obd.coolantTempC}° • $voltsStr"
            obd.coolantTempC != null -> "ОЖ ${obd.coolantTempC}°C"
            voltsStr != null -> "АКБ $voltsStr"
            else -> "OBD —"
        }
        val color = if (obd.isCoolantAlerting || obd.isBatteryAlerting) palette.danger else if (obd.hasLive) palette.accentText else palette.textSecondary
        text to color
    }
    SpeedoSubMetric.ENGINE_RPM ->
        if (obd.hasLive && obd.rpm != null) "${obd.rpm} об" to palette.accentText else "OBD —" to palette.textSecondary
    SpeedoSubMetric.TRIP_DISTANCE -> {
        val dist = "${display.tripDistTenths / 10}.${display.tripDistTenths % 10}"
        (if (veryCompact) "$dist км" else "Путь $dist км") to palette.accentText
    }
    SpeedoSubMetric.OIL_REMAINING -> {
        val st = MaintenanceTracker.computeStatus(maintenanceConfig, display.lifetimeGpsTenthsKm / 10.0, display.lifetimeEngineMins * 60L)
        val text = when {
            st.serviceRemainingKm <= 0.0 -> "ТО!"
            veryCompact -> "ТО ${MaintenanceTracker.formatKmInteger(st.serviceRemainingKm)}"
            else -> "ТО ${MaintenanceTracker.formatKmInteger(st.serviceRemainingKm)} км"
        }
        val color = when (st.alertLevel) {
            ServiceAlertLevel.OVERDUE -> palette.danger
            ServiceAlertLevel.WARNING -> palette.warning
            ServiceAlertLevel.OK -> palette.success
        }
        text to color
    }
    SpeedoSubMetric.TRIP_TIME -> {
        val h = display.tripMins / 60
        val m = display.tripMins % 60
        val ts = "${if (h < 10) "0" else ""}$h:${if (m < 10) "0" else ""}$m"
        (if (veryCompact) ts else "В пути $ts") to palette.accentText
    }
    SpeedoSubMetric.OBD_DIST_DTC -> when {
        obd.distUnsupported -> "OBD Н/Д" to palette.textSecondary
        obd.hasLive && obd.distSinceDtcKm != null ->
            "OBD ${MaintenanceTracker.formatKmInteger(obd.distSinceDtcKm.toDouble())} км" to palette.accentText
        else -> "OBD —" to palette.textSecondary
    }
}

/**
 * Adaptive live 4G Open-Meteo weather card with offline cached fallback, Siberian black-ice badge,
 * selectable secondary detail line, and haptic long-press customization.
 */
@Composable
fun WeatherWidget(
    weather: WeatherInfo?,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    detailMode: WeatherDetailMode = WeatherDetailMode.RANGE_AND_WIND,
    onConfigure: () -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current
    val clockTickFlow = LocalClockTickFlow.current
    var tier by remember { mutableStateOf(WeatherCardTier()) }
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
            val nowMin = clockTickFlow?.value?.minuteEpoch ?: (System.currentTimeMillis() / 60_000L)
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
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigure()
                },
                onClick = onRefresh
            )
            .onSizeChanged { sz ->
                val wDp = sz.width / density
                val hDp = sz.height / density
                val next = WeatherCardTier(
                    compact = hDp < 120f,
                    tight = hDp < 105f,
                    veryCompact = hDp < 90f,
                    wide = wDp >= 210f,
                    wideSplitBottom = wDp in 210f..280f && hDp >= 115f,
                    narrow = wDp < 190f,
                    ultraNarrow = wDp < 140f
                )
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
                        Box(
                            modifier = Modifier
                                .background(iceBg, SHAPE_CHIP_7)
                                .border(1.dp, iceBorder, SHAPE_CHIP_7)
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            LacettiText(
                                text = if (tier.ultraNarrow) "❄ Лёд!" else iceRisk.badgeRu,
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
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            LacettiText(text = weather.iconSymbol, fontSize = iconSp)
                            LacettiText("$sign${weather.tempC}°", color = palette.textHero, fontSize = tempSp, fontWeight = FontWeight.Black, maxLines = 1)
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
                                    text = compactDetail,
                                    color = palette.textSecondary,
                                    fontSize = if (veryCompact) 10.5.sp else if (compact) 11.5.sp else 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    if (tier.wideSplitBottom) {
                        LacettiText(fullDetail, color = palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (tight) 6.dp else 8.dp)
                    ) {
                        LacettiText(text = weather.iconSymbol, fontSize = iconSp)
                        Column(modifier = Modifier.weight(1f)) {
                            LacettiText("$sign${weather.tempC}°", color = palette.textHero, fontSize = tempSp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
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
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LacettiText("—°", color = palette.textHero, fontSize = tempSp, fontWeight = FontWeight.Bold)
                    LacettiText("Обновить по 4G", color = palette.textSecondary, fontSize = if (veryCompact) 11.sp else 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

internal fun formatWeatherDetailLine(w: WeatherInfo, mode: WeatherDetailMode, compact: Boolean): String {
    val rangeWind = if (compact) "${w.minC}°..${w.maxC}° • ${w.windKmh} км/ч" else "${w.minC}°..${w.maxC}° • Ветер ${w.windKmh} км/ч"
    return when (mode) {
        WeatherDetailMode.RANGE_AND_WIND -> rangeWind
        WeatherDetailMode.FEELS_AND_HUMIDITY -> {
            val feels = "${if (w.feelsLikeC > 0) "+" else ""}${w.feelsLikeC}°"
            val hum = w.humidityPercent
            when {
                hum != null && compact -> "Ощущ. $feels • $hum%"
                hum != null -> "Ощущ. $feels • Влажн. $hum%"
                compact -> "Ощущ. $feels • ${w.windKmh} км/ч"
                else -> "Ощущ. $feels • Ветер ${w.windKmh} км/ч"
            }
        }
        WeatherDetailMode.PRESSURE_AND_WIND -> {
            val mmHg = w.pressureMmHg
            when {
                mmHg != null && compact -> "$mmHg мм • ${w.windKmh} км/ч"
                mmHg != null -> "$mmHg мм • Ветер ${w.windKmh} км/ч"
                else -> rangeWind
            }
        }
    }
}
