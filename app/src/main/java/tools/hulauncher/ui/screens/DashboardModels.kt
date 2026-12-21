package tools.hulauncher.ui.screens

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileRepository
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.CoolantThermalZone
import tools.hulauncher.domain.DayNightDecision
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.SafetyUiState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.AndroidAppWidgetSlot
import tools.hulauncher.ui.components.BigMediaCard
import tools.hulauncher.ui.components.BigRadioCard
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.EditableWidgetFrame
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.MediaCardStyle
import tools.hulauncher.ui.components.NavHudBanner
import tools.hulauncher.ui.components.ObdGaugesWidget
import tools.hulauncher.ui.components.PinnedAppsWidget
import tools.hulauncher.ui.components.QuickActionsWidget
import tools.hulauncher.ui.components.RadioActions
import tools.hulauncher.ui.components.SpeedometerWidget
import tools.hulauncher.ui.components.TripComputerWidget
import tools.hulauncher.ui.components.WeatherWidget
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.rememberGatedStateSlice
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.rememberSpecularBorderBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.map.NativeMapView
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

private val RU_LOCALE: Locale = Locale.Builder().setLanguage("ru").setRegion("RU").build()
private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("EE, d MMMM", RU_LOCALE)
private val DockShape = RoundedCornerShape(16.dp)
private val DockBtnShape = RoundedCornerShape(12.dp)
private val ObdMilBadgeShape = RoundedCornerShape(6.dp)
private val EMPTY_DASH_ROUTE_FLOW: StateFlow<ActiveRouteState> = MutableStateFlow(ActiveRouteState.Idle)
private val EMPTY_DASH_MANEUVER_BMP_FLOW: StateFlow<Bitmap?> = MutableStateFlow(null)
private val EMPTY_DASH_SAFETY_FLOW: StateFlow<SafetyUiState> = MutableStateFlow(SafetyUiState())
private val EMPTY_DASH_BOOL_FLOW: StateFlow<Boolean> = MutableStateFlow(false)
private val EMPTY_DASH_AUDIO_FLOW: StateFlow<AudioVolumeState> = MutableStateFlow(AudioVolumeState(8, 15, false, 8, 50))

internal fun WidgetType.toWidgetPickerTarget(): WidgetPickerTarget? = when (this) {
    WidgetType.OBD_GAUGES -> WidgetPickerTarget.ObdGauges()
    WidgetType.TRIP_COMPUTER -> WidgetPickerTarget.TripComputer()
    WidgetType.SPEEDOMETER -> WidgetPickerTarget.Speedometer
    WidgetType.QUICK_ACTIONS -> WidgetPickerTarget.QuickActions()
    WidgetType.WEATHER -> WidgetPickerTarget.Weather
    else -> null
}

@Immutable
internal data class HeaderObdSlice(
    val hasLiveReadings: Boolean,
    val isAlerting: Boolean,
    val coolantTempC: Int?,
    val batteryTenths: Int?,
    val rpmText: String?,
    val milOn: Boolean?,
    val dtcCount: Int?
) {
    val hasMil: Boolean get() = milOn == true || (dtcCount ?: 0) > 0
    val coolantText: String? get() = coolantTempC?.let { "${it}°C" }
    val batteryText: String?
        get() = batteryTenths?.let { tenths ->
            val sign = if (tenths < 0) "-" else ""
            "$sign${abs(tenths / 10)}.${abs(tenths % 10)}V"
        }
}

internal fun ObdLiveState.toHeaderObdSlice(): HeaderObdSlice {
    val voltsTenths = ObdMetricFormatter.safeScaledTenths(batteryVolts)
    return HeaderObdSlice(
        hasLiveReadings = hasLiveReadings,
        isAlerting = isAlerting,
        coolantTempC = coolantTempC,
        batteryTenths = voltsTenths,
        rpmText = if (coolantTempC == null && voltsTenths == null) rpmText else null,
        milOn = milOn,
        dtcCount = dtcCount
    )
}

internal fun resolveAlertingBadgeBg(palette: LacettiPalette): Color =
    if (palette.onDanger == Color.White) Color.Black.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.24f)

internal fun resolveSharedHeaderObdFallback(obd: HeaderObdSlice): String? {
    if (!obd.hasLiveReadings) return null
    if (obd.coolantText != null || obd.batteryText != null || obd.rpmText != null || obd.hasMil) return null
    return if (obd.isAlerting) "OBD !" else "OBD OK"
}

@Composable
internal fun rememberGatedHeaderObdSlice(obdFlow: StateFlow<ObdLiveState>): HeaderObdSlice =
    rememberGatedStateSlice(obdFlow, LocalDashboardActive.current, transform = ObdLiveState::toHeaderObdSlice)

@Composable
internal fun SharedObdHeaderChipLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    shape: Shape,
    valueSp: TextUnit,
    showWhenIdle: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadLive: Dp = 12.dp,
    horizontalPadIdle: Dp = 11.dp,
    onLongClick: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val obd = rememberGatedHeaderObdSlice(obdFlow)
    val hasData = obd.hasLiveReadings
    if (!hasData && !showWhenIdle) return
    val abnormal = hasData && obd.isAlerting
    val hasMil = hasData && obd.hasMil
    val zone = if (hasData) EngineThermalMonitor.classifyCoolant(obd.coolantTempC) else null
    val coolantColor = when {
        abnormal -> palette.onDanger
        zone == CoolantThermalZone.COLD -> palette.cold
        zone == CoolantThermalZone.WARM -> palette.warning
        zone == CoolantThermalZone.OVERHEAT -> palette.danger
        else -> palette.textHero
    }
    val valueColor = if (abnormal) palette.onDanger else palette.textHero
    // 100% opaque onDanger on alerting state guarantees >= 5.62:1 Day / >= 7.0:1 Night WCAG AA+
    val sepColor = if (abnormal) palette.onDanger else palette.textSecondary
    val borderColor = when {
        abnormal || hasMil -> palette.danger
        zone == CoolantThermalZone.COLD -> palette.cold
        zone == CoolantThermalZone.WARM -> palette.warning
        hasData -> palette.accent
        else -> palette.interactiveControlBorder
    }

    val chipBorderMod = if (hasData) {
        Modifier.border(width = 1.5.dp, color = borderColor, shape = shape)
    } else {
        Modifier.border(width = 1.dp, color = palette.interactiveControlBorder, shape = shape)
    }

    Row(
        modifier = modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .background(if (abnormal) palette.danger else palette.cardBg, shape)
            .then(chipBorderMod)
            .shapeClickable(
                shape = shape,
                role = Role.Button,
                contentDescription = "OBD диагностика, открыть Car Scanner",
                onLongClick = onLongClick?.let { cb ->
                    { haptic.performHapticFeedback(HapticFeedbackType.LongPress); cb() }
                }
            ) { onClick() }
            .padding(horizontal = if (hasData) horizontalPadLive else horizontalPadIdle, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!hasData) {
            CockpitVectorIcon(icon = CockpitIcon.CAR_OBD, tint = palette.accentText, size = 15.dp)
            LacettiText("OBD / Сканер", color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        } else {
            val coolant = obd.coolantText
            val volts = obd.batteryText
            val fallback = resolveSharedHeaderObdFallback(obd)
            if (coolant != null) {
                LacettiText("ОЖ $coolant", color = coolantColor, fontSize = valueSp, fontWeight = FontWeight.ExtraBold, maxLines = 1, tabularNums = true)
            }
            if (coolant != null && volts != null) {
                LacettiText("•", color = sepColor, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            if (volts != null) {
                LacettiText("АКБ $volts", color = valueColor, fontSize = valueSp, fontWeight = FontWeight.ExtraBold, maxLines = 1, tabularNums = true)
            }
            if (coolant == null && volts == null && obd.rpmText != null) {
                LacettiText(obd.rpmText, color = valueColor, fontSize = valueSp, fontWeight = FontWeight.ExtraBold, maxLines = 1, tabularNums = true)
            }
            if (fallback != null) {
                LacettiText(fallback, color = valueColor, fontSize = valueSp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            }
            if (hasMil) {
                val milLabel = (obd.dtcCount ?: 0).let { if (it > 0) "CHECK:$it" else "CHECK" }
                val milBg = if (abnormal) resolveAlertingBadgeBg(palette) else palette.danger
                Box(
                    modifier = Modifier
                        .background(milBg, ObdMilBadgeShape)
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                ) {
                    LacettiText(milLabel, color = palette.onDanger, fontSize = 9.5.sp, fontWeight = FontWeight.Black, maxLines = 1, tabularNums = true)
                }
            }
        }
    }
}

@Stable
data class DashboardState(
    val prefs: LauncherPrefs,
    val telemetryFlow: StateFlow<TelemetryState>,
    val mediaFlow: StateFlow<MediaState>,
    val radioFlow: StateFlow<RadioState>,
    val weatherFlow: StateFlow<WeatherInfo?>,
    val navFlow: StateFlow<NavInstruction?>,
    val obdFlow: StateFlow<ObdLiveState>,
    val appCatalog: AppCatalogRepository,
    val dayNight: DayNightDecision,
    val pinnedApps: List<InstalledApp>,
    val editMode: Boolean,
    val routeFlow: StateFlow<ActiveRouteState> = EMPTY_DASH_ROUTE_FLOW,
    val navManeuverBitmapFlow: StateFlow<Bitmap?> = EMPTY_DASH_MANEUVER_BMP_FLOW,
    val safetyFlow: StateFlow<SafetyUiState> = EMPTY_DASH_SAFETY_FLOW,
    val weatherRefreshingFlow: StateFlow<Boolean> = EMPTY_DASH_BOOL_FLOW,
    val audioVolumeFlow: StateFlow<AudioVolumeState> = EMPTY_DASH_AUDIO_FLOW
)

@Immutable
sealed interface DashboardAction {
    data object PrevTrack : DashboardAction
    data object PlayPause : DashboardAction
    data object NextTrack : DashboardAction
    data class OpenQuickApp(val app: QuickApp) : DashboardAction
    data class LaunchPackage(val packageName: String) : DashboardAction
    data class RadioStep(val delta: Int) : DashboardAction
    data class RadioSeek(val forward: Boolean) : DashboardAction
    data class RadioPresetSelect(val freqTenths: Int) : DashboardAction
    data class RadioPresetSave(val slotIndex: Int) : DashboardAction
    data object RadioTogglePlay : DashboardAction
    data class ManualZoom(val zoom: Int) : DashboardAction
    data object ClearRoute : DashboardAction
    data object UndoClearRoute : DashboardAction
    data object OpenActiveRouteInYandex : DashboardAction
    data object RefreshWeather : DashboardAction
    data object ResetTrip : DashboardAction
    data object ToggleTripLeg : DashboardAction
    data object UndoResetTrip : DashboardAction
    data object CycleTripMode : DashboardAction
    data class SelectTripMode(val mode: TripCardMode) : DashboardAction
    data object MarkOilChanged : DashboardAction
    data class UndoMarkOilChanged(val previousConfig: MaintenanceConfig) : DashboardAction
    data object EnableObdLive : DashboardAction
    data object ToggleDayNight : DashboardAction
    data object ResetDayNightAuto : DashboardAction
    data object CycleSpeedLimit : DashboardAction
    data object EnterNightHighway : DashboardAction
    data object OpenDrawer : DashboardAction
    data class OpenCustomizer(val initialTab: Int = 0) : DashboardAction
    data object ToggleEditMode : DashboardAction
    data class EditLayout(val command: LayoutCommand) : DashboardAction
    data object OpenPinPicker : DashboardAction
    data object PickAppWidget : DashboardAction
    data object ReplaceAppWidget : DashboardAction
    data object ClearAppWidget : DashboardAction
    data class OrphanedAppWidget(val appWidgetId: Int) : DashboardAction
    data class OpenWidgetPicker(val target: WidgetPickerTarget) : DashboardAction
    data class TriggerQuickAction(val kind: QuickActionKind) : DashboardAction
    data object OpenSavedPlaces : DashboardAction
    data object RouteToHomePlace : DashboardAction
    data class OpenTier2Sheet(val sheet: Tier2SheetKind) : DashboardAction
    data object ToggleAudioMute : DashboardAction
    data object OpenBluetoothSettings : DashboardAction
    data class ShowCockpitNotice(val messageRu: String) : DashboardAction
}

@Immutable
data class ClockSnapshot(
    val timeText: String,
    val dateText: String,
    val greetingRu: String
)

internal fun resolveRussianGreeting(
    hour: Int,
    isNight: Boolean,
    vehicleName: String = ""
): String {
    val clean = LauncherPrefs.sanitizeVehicleName(vehicleName)
    return when {
        hour in 5..11 -> if (clean.isNotEmpty()) "Доброе утро • $clean" else "Доброе утро • Хорошей дороги"
        hour in 17..22 || (hour == 16 && isNight) ->
            if (clean.isNotEmpty()) "Добрый вечер • $clean" else "Добрый вечер • Хорошей дороги"
        hour in 12..16 -> if (clean.isNotEmpty()) "Добрый день • $clean" else "Добрый день • Хорошей дороги"
        else -> if (clean.isNotEmpty()) "Ночной режим • $clean" else "Ночной режим • Будьте внимательны"
    }
}

internal fun resolveClockTickCollectionActive(
    gateOnDashboardActive: Boolean,
    dashboardActive: Boolean
): Boolean = !gateOnDashboardActive || dashboardActive

@Composable
private fun collectClockTick(
    tickFlow: StateFlow<ClockTick>,
    gateOnDashboardActive: Boolean
): ClockTick = rememberGatedStateSlice(
    flow = tickFlow,
    active = resolveClockTickCollectionActive(gateOnDashboardActive, LocalDashboardActive.current)
) { it }

@Composable
fun rememberClockSnapshot(
    isNight: Boolean = false,
    vehicleName: String = "",
    gateOnDashboardActive: Boolean = true
): ClockSnapshot {
    val tickFlow = LocalClockTickFlow.current
    val tick = if (tickFlow != null) {
        collectClockTick(tickFlow, gateOnDashboardActive)
    } else {
        remember {
            ClockTick(
                minuteEpoch = System.currentTimeMillis() / 60_000L,
                zoneId = TimeZone.getDefault().id
            )
        }
    }

    return remember(tick, isNight, vehicleName) {
        val zone = runCatching { ZoneId.of(tick.zoneId) }.getOrElse { ZoneId.systemDefault() }
        val zoned = Instant.ofEpochMilli(tick.minuteEpoch * 60_000L).atZone(zone)
        ClockSnapshot(
            timeText = TIME_FORMATTER.format(zoned),
            dateText = DATE_FORMATTER.format(zoned).replaceFirstChar { it.uppercase(RU_LOCALE) },
            greetingRu = resolveRussianGreeting(zoned.hour, isNight, vehicleName)
        )
    }
}

@Immutable
internal data class HeaderNavLayoutDecision(
    val showNavBanner: Boolean,
    val showFallbackChips: Boolean,
    val showPinnedObdChip: Boolean,
    val navBannerMaxWidthDp: Float
)

internal fun resolveHeaderNavLayout(
    showNavWhenPresent: Boolean,
    hasActiveNav: Boolean,
    obd: HeaderObdSlice,
    showObdWhenIdle: Boolean,
    baseNavMaxWidthDp: Float = 380f
): HeaderNavLayoutDecision {
    if (!showNavWhenPresent || !hasActiveNav) {
        return HeaderNavLayoutDecision(false, true, false, baseNavMaxWidthDp)
    }
    val pinObd = showObdWhenIdle || obd.hasLiveReadings || obd.isAlerting || obd.hasMil
    val navMax = if (pinObd) minOf(baseNavMaxWidthDp, 340f) else baseNavMaxWidthDp
    return HeaderNavLayoutDecision(true, false, pinObd, navMax)
}

@Composable
fun HeaderNavOrFallback(
    showNavWhenPresent: Boolean,
    navFlow: StateFlow<NavInstruction?>,
    onOpenYandexMaps: () -> Unit,
    modifier: Modifier = Modifier,
    navManeuverBitmapFlow: StateFlow<Bitmap?> = EMPTY_DASH_MANEUVER_BMP_FLOW,
    pinnedStatus: (@Composable () -> Unit)? = null,
    obdFlow: StateFlow<ObdLiveState>? = null,
    showObdWhenIdle: Boolean = true,
    baseNavMaxWidthDp: Float = 380f,
    navMinWidthDp: Float = 260f,
    fallback: @Composable () -> Unit
) {
    if (showNavWhenPresent) {
        val dashboardActive = LocalDashboardActive.current
        val activeNav = rememberGatedStateSlice(navFlow, dashboardActive) { it }
        if (activeNav != null) {
            val maneuverBmp = rememberGatedStateSlice(navManeuverBitmapFlow, dashboardActive) { it }
            val obdSlice = if (obdFlow != null) rememberGatedHeaderObdSlice(obdFlow)
                else HeaderObdSlice(false, false, null, null, null, null, null)
            val layout = resolveHeaderNavLayout(showNavWhenPresent, true, obdSlice, showObdWhenIdle, baseNavMaxWidthDp)
            val navMod = if (obdFlow != null) modifier.widthIn(min = navMinWidthDp.dp, max = layout.navBannerMaxWidthDp.dp) else modifier
            if (pinnedStatus != null && (obdFlow == null || layout.showPinnedObdChip)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    pinnedStatus()
                    NavHudBanner(activeNav, onOpenYandexMaps, modifier = navMod, maneuverBitmap = maneuverBmp)
                }
            } else {
                NavHudBanner(activeNav, onOpenYandexMaps, modifier = navMod, maneuverBitmap = maneuverBmp)
            }
            return
        }
    }
    fallback()
}

@Composable
fun ModularWidgetSlot(
    slot: WidgetSlotConfig,
    state: DashboardState,
    onAction: (DashboardAction) -> Unit,
    tileRepository: TileRepository,
    appWidgetHost: AppWidgetHost?,
    appWidgetManager: AppWidgetManager?,
    modifier: Modifier = Modifier,
    mediaStyle: MediaCardStyle = MediaCardStyle.GLASS,
    compactMap: Boolean = false,
    isVertical: Boolean = false,
    reorderGroup: List<WidgetType> = emptyList()
) {
    val hasBoundAppWidget = slot.type == WidgetType.THIRD_PARTY_WIDGET && state.prefs.appWidgetId != -1
    val pickerTarget = slot.type.toWidgetPickerTarget()
    val wp = state.prefs.widgetPrefs
    EditableWidgetFrame(
        editMode = state.editMode,
        size = slot.size,
        onCycleSize = { onAction(DashboardAction.EditLayout(LayoutCommand.CycleSize(slot.type))) },
        onMovePrev = {
            val cmd = if (reorderGroup.isNotEmpty()) LayoutCommand.MoveInGroup(slot.type, reorderGroup, -1) else LayoutCommand.Move(slot.type, -1)
            onAction(DashboardAction.EditLayout(cmd))
        },
        onMoveNext = {
            val cmd = if (reorderGroup.isNotEmpty()) LayoutCommand.MoveInGroup(slot.type, reorderGroup, +1) else LayoutCommand.Move(slot.type, +1)
            onAction(DashboardAction.EditLayout(cmd))
        },
        onHide = { onAction(DashboardAction.EditLayout(LayoutCommand.Toggle(slot.type))) },
        modifier = modifier,
        title = slot.type.shortRu,
        isVertical = isVertical,
        extraActionLabel = when {
            hasBoundAppWidget -> "Сменить"
            pickerTarget != null -> "Слоты"
            else -> null
        },
        extraActionIcon = if (!hasBoundAppWidget && pickerTarget != null) CockpitIcon.GEAR else null,
        onExtraAction = when {
            hasBoundAppWidget -> ({ onAction(DashboardAction.ReplaceAppWidget) })
            pickerTarget != null -> ({ onAction(DashboardAction.OpenWidgetPicker(pickerTarget)) })
            else -> null
        },
        extraDangerLabel = if (hasBoundAppWidget) "Удалить" else null,
        onExtraDanger = if (hasBoundAppWidget) ({ onAction(DashboardAction.ClearAppWidget) }) else null
    ) {
        when (slot.type) {
            WidgetType.MAP_3D -> NativeMapView(
                telemetryFlow = state.telemetryFlow, tileRepository = tileRepository, navFlow = state.navFlow,
                onManualZoom = { zoom -> onAction(DashboardAction.ManualZoom(zoom)) },
                onOpenYandexMaps = { onAction(DashboardAction.OpenActiveRouteInYandex) },
                compactMode = compactMap, routeFlow = state.routeFlow, navManeuverBitmapFlow = state.navManeuverBitmapFlow,
                onClearRoute = { onAction(DashboardAction.ClearRoute) },
                onUndoClearRoute = { onAction(DashboardAction.UndoClearRoute) },
                onOpenYandexRoute = { onAction(DashboardAction.OpenActiveRouteInYandex) },
                onOpenSavedPlaces = { onAction(DashboardAction.OpenSavedPlaces) },
                onRouteToHomePlace = { onAction(DashboardAction.RouteToHomePlace) },
                preferredNavLabel = PreferredAppBindings.resolveNavChipShortLabelRu(state.prefs.preferredApps.navigationPackage),
                hasHomePlace = state.prefs.savedPlaces.any { it.icon == SavedPlaceIcon.HOME || it.label.equals("Дом", ignoreCase = true) },
                onOpenHealthDiagnostics = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.HEALTH_DIAGNOSTICS)) },
                modifier = Modifier.fillMaxSize()
            )
            WidgetType.MEDIA -> MediaWidgetLeaf(
                mediaFlow = state.mediaFlow, radioFlow = state.radioFlow, onAction = onAction, style = mediaStyle, initialSize = slot.size,
                preferredMusicPackage = state.prefs.preferredApps.musicPackage,
                showFmToggle = !state.prefs.slotsForCurrentSkin().any { it.type == WidgetType.RADIO && it.visible }
            )
            WidgetType.RADIO -> RadioWidgetLeaf(
                radioFlow = state.radioFlow,
                customLabels = state.prefs.radioCustomLabels,
                onAction = onAction,
                initialSize = slot.size
            )
            WidgetType.SPEEDOMETER -> SpeedometerWidget(
                telemetryFlow = state.telemetryFlow,
                modifier = Modifier.fillMaxSize(),
                speedLimitPreset = state.prefs.speedLimitPreset,
                onCycleSpeedLimit = { onAction(DashboardAction.CycleSpeedLimit) },
                speedSource = wp.speedSource,
                subMetric = wp.speedoSubMetric,
                obdFlow = state.obdFlow,
                maintenanceConfig = state.prefs.maintenanceConfig,
                onConfigure = { onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.Speedometer)) },
                initialSize = slot.size,
                safetyFlow = state.safetyFlow
            )
            WidgetType.WEATHER -> WeatherWidgetLeaf(
                weatherFlow = state.weatherFlow,
                weatherRefreshingFlow = state.weatherRefreshingFlow,
                detailMode = wp.weatherDetailMode,
                onRefresh = { onAction(DashboardAction.RefreshWeather) },
                onOpenForecast = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.WEATHER_FORECAST)) },
                onConfigure = { onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.Weather)) },
                initialSize = slot.size
            )
            WidgetType.TRIP_COMPUTER -> TripComputerWidget(
                telemetryFlow = state.telemetryFlow,
                obdFlow = state.obdFlow,
                mode = state.prefs.tripCardMode,
                maintenanceConfig = state.prefs.maintenanceConfig,
                onCycleMode = { onAction(DashboardAction.CycleTripMode) },
                onResetTrip = { onAction(DashboardAction.ResetTrip) },
                onMarkOilChanged = { onAction(DashboardAction.MarkOilChanged) },
                onOpenCarScanner = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                modifier = Modifier.fillMaxSize(),
                onSelectMode = { selected -> onAction(DashboardAction.SelectTripMode(selected)) },
                tripCells = wp.tripCells,
                obdStripSlots = wp.tripObdStripSlots,
                onConfigureTrip = { slotIdx ->
                    onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.TripComputer(initialSection = 0, initialSlot = slotIdx)))
                },
                onConfigureObdStrip = { slotIdx ->
                    onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.TripComputer(initialSection = 1, initialSlot = slotIdx)))
                },
                initialSize = slot.size,
                safetyFlow = state.safetyFlow,
                onToggleTripLeg = { onAction(DashboardAction.ToggleTripLeg) },
                onUndoResetTrip = { _ -> onAction(DashboardAction.UndoResetTrip) },
                onUndoMarkOilChanged = { prior -> onAction(DashboardAction.UndoMarkOilChanged(prior)) },
                onOpenTripHistory = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.TRIP_HISTORY)) },
                onShortTapHint = { msg -> onAction(DashboardAction.ShowCockpitNotice(msg)) }
            )
            WidgetType.PINNED_APPS -> PinnedAppsWidget(
                pinnedApps = state.pinnedApps,
                appCatalog = state.appCatalog,
                onLaunchApp = { pkg -> onAction(DashboardAction.LaunchPackage(pkg)) },
                onOpenPinPicker = { onAction(DashboardAction.OpenPinPicker) },
                modifier = Modifier.fillMaxSize(),
                initialSize = slot.size
            )
            WidgetType.QUICK_ACTIONS -> QuickActionsWidget(
                slots = wp.quickActionSlots,
                onTriggerAction = { kind -> onAction(DashboardAction.TriggerQuickAction(kind)) },
                modifier = Modifier.fillMaxSize(),
                onConfigureSlot = { slotIdx ->
                    onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.QuickActions(initialSlot = slotIdx)))
                },
                initialSize = slot.size
            )
            WidgetType.THIRD_PARTY_WIDGET -> AndroidAppWidgetSlot(
                appWidgetId = state.prefs.appWidgetId,
                appWidgetHost = appWidgetHost,
                appWidgetManager = appWidgetManager,
                onPickWidget = { onAction(DashboardAction.PickAppWidget) },
                modifier = Modifier.fillMaxSize(),
                onOrphanedWidget = { id -> onAction(DashboardAction.OrphanedAppWidget(id)) }
            )
            WidgetType.OBD_GAUGES -> ObdGaugesWidget(
                obdFlow = state.obdFlow,
                onOpenCarScanner = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                modifier = Modifier.fillMaxSize(),
                onEnableObd = { onAction(DashboardAction.EnableObdLive) },
                slots = wp.obdGaugeSlots,
                telemetryFlow = state.telemetryFlow,
                maintenanceConfig = state.prefs.maintenanceConfig,
                onConfigureSlot = { slotIdx ->
                    onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.ObdGauges(initialSlot = slotIdx)))
                },
                initialSize = slot.size,
                safetyFlow = state.safetyFlow,
                onOpenDtcSheet = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL)) },
                onOpenBluetoothSettings = { onAction(DashboardAction.OpenBluetoothSettings) }
            )
        }
    }
}

@Composable
private fun MediaWidgetLeaf(
    mediaFlow: StateFlow<MediaState>, radioFlow: StateFlow<RadioState>, onAction: (DashboardAction) -> Unit,
    style: MediaCardStyle, initialSize: WidgetSize, preferredMusicPackage: String?, showFmToggle: Boolean
) {
    val active = LocalDashboardActive.current
    val media = rememberGatedStateSlice(mediaFlow, active) { it }
    val fmPlaying = rememberGatedStateSlice(radioFlow, active) { it.isPlaying }
    BigMediaCard(
        media = media, onPrev = { onAction(DashboardAction.PrevTrack) }, onPlayPause = { onAction(DashboardAction.PlayPause) },
        onNext = { onAction(DashboardAction.NextTrack) }, onOpenYandexMusic = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MUSIC)) },
        onOpenBluetoothAudio = { onAction(DashboardAction.OpenQuickApp(QuickApp.BLUETOOTH_AUDIO)) },
        onOpenSourceApp = { pkg -> onAction(DashboardAction.LaunchPackage(pkg)) }, style = style, initialSize = initialSize,
        preferredMusicPackage = preferredMusicPackage, showFmToggle = showFmToggle, fmPlaying = fmPlaying,
        onToggleFm = { onAction(DashboardAction.RadioTogglePlay) }, modifier = Modifier.fillMaxSize()
    )
}

@Composable
private fun RadioWidgetLeaf(
    radioFlow: StateFlow<RadioState>,
    customLabels: Map<Int, String>,
    onAction: (DashboardAction) -> Unit,
    initialSize: WidgetSize
) {
    val radio = rememberGatedStateSlice(radioFlow, LocalDashboardActive.current) { it }
    val radioActions = remember(onAction) {
        RadioActions(
            onStepDown = { onAction(DashboardAction.RadioStep(-1)) },
            onStepUp = { onAction(DashboardAction.RadioStep(+1)) },
            onSeekDown = { onAction(DashboardAction.RadioSeek(forward = false)) },
            onSeekUp = { onAction(DashboardAction.RadioSeek(forward = true)) },
            onPresetSelect = { tenths -> onAction(DashboardAction.RadioPresetSelect(tenths)) },
            onPresetSave = { idx -> onAction(DashboardAction.RadioPresetSave(idx)) },
            onTogglePlay = { onAction(DashboardAction.RadioTogglePlay) },
            onOpenRadioApp = { onAction(DashboardAction.OpenQuickApp(QuickApp.RADIO)) }
        )
    }
    BigRadioCard(
        radio = radio,
        actions = radioActions,
        modifier = Modifier.fillMaxSize(),
        customLabels = customLabels,
        initialSize = initialSize
    )
}

@Composable
private fun WeatherWidgetLeaf(
    weatherFlow: StateFlow<WeatherInfo?>,
    weatherRefreshingFlow: StateFlow<Boolean>,
    detailMode: WeatherDetailMode,
    onRefresh: () -> Unit,
    onOpenForecast: () -> Unit,
    onConfigure: () -> Unit,
    initialSize: WidgetSize
) {
    val active = LocalDashboardActive.current
    val weather = rememberGatedStateSlice(weatherFlow, active) { it }
    val isRefreshing = rememberGatedStateSlice(weatherRefreshingFlow, active) { it }
    WeatherWidget(
        weather = weather, onRefresh = onRefresh, modifier = Modifier.fillMaxSize(),
        detailMode = detailMode, onConfigure = onConfigure, initialSize = initialSize,
        isRefreshing = isRefreshing, onOpenForecast = onOpenForecast
    )
}

@Immutable
internal data class DockButtonSpec(
    val icon: CockpitIcon,
    val label: String,
    val action: DashboardAction,
    val weight: Float,
    val highlighted: Boolean = false,
    val primary: Boolean = false
)

internal fun resolveBottomDockItems(editMode: Boolean): List<DockButtonSpec> =
    if (editMode) {
        listOf(
            DockButtonSpec(CockpitIcon.CHECK, "Готово", DashboardAction.ToggleEditMode, weight = 2.0f, highlighted = true, primary = true),
            DockButtonSpec(CockpitIcon.LAYOUT_GRID, "Виджеты (S/M/L)", DashboardAction.OpenCustomizer(initialTab = 1), weight = 1.5f),
            DockButtonSpec(CockpitIcon.GEAR, "Тема", DashboardAction.OpenCustomizer(initialTab = 0), weight = 1.0f)
        )
    } else {
        listOf(
            DockButtonSpec(CockpitIcon.MENU_GRID, "Меню", DashboardAction.OpenDrawer, weight = 1.0f, highlighted = true),
            DockButtonSpec(CockpitIcon.MAP_PIN, "Карты", DashboardAction.OpenQuickApp(QuickApp.YANDEX_MAPS), weight = 1.0f),
            DockButtonSpec(CockpitIcon.MUSIC_NOTE, "Музыка", DashboardAction.OpenQuickApp(QuickApp.YANDEX_MUSIC), weight = 1.0f),
            DockButtonSpec(CockpitIcon.RADIO_WAVES, "Радио", DashboardAction.OpenQuickApp(QuickApp.RADIO), weight = 1.0f),
            DockButtonSpec(CockpitIcon.CAR_LINK, "ZLink", DashboardAction.OpenQuickApp(QuickApp.ZLINK), weight = 1.0f),
            DockButtonSpec(CockpitIcon.GEAR, "Тема", DashboardAction.OpenCustomizer(), weight = 1.0f)
        )
    }

@Composable
internal fun DriveLockAutoExitLeaf(
    safetyFlow: StateFlow<SafetyUiState>,
    onExitEditMode: () -> Unit
) {
    val latestOnExit by rememberUpdatedState(onExitEditMode)
    val driveLockActive = rememberGatedStateSlice(safetyFlow, active = true) { it.driveLockActive }
    LaunchedEffect(driveLockActive) {
        if (driveLockActive) latestOnExit()
    }
}

/**
 * 54dp bottom automotive dock placed safely above the 52dp EasyRemind navbar zone:
 * 6 spacious `13.5sp` buttons in driving mode (`48dp` tall) and a 3-button edit bar in edit mode.
 */
@Composable
fun BottomAutomotiveDock(
    editMode: Boolean,
    onAction: (DashboardAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val items = remember(editMode) { resolveBottomDockItems(editMode) }
    Row(
        modifier = modifier.fillMaxWidth().height(CockpitMetrics.DOCK_HEIGHT_DP)
            .background(palette.cardBg, DockShape)
            .border(1.dp, rememberSpecularBorderBrush(palette), DockShape)
            .padding(horizontal = 6.dp, vertical = CockpitMetrics.DOCK_VERTICAL_PAD_DP),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (item in items) {
            DockButton(item.icon, item.label, { onAction(item.action) }, Modifier.weight(item.weight), item.highlighted, item.primary)
        }
    }
}

@Composable
private fun DockButton(
    icon: CockpitIcon,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    primary: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    val fg = when {
        primary -> palette.onAccent
        highlighted -> palette.accentText
        else -> palette.textPrimary
    }
    val bgMod = when {
        primary -> Modifier.background(rememberAccentSheenBrush(palette), DockBtnShape)
        highlighted -> Modifier.background(palette.accentSoft, DockBtnShape)
        else -> Modifier.background(palette.cardElevated, DockBtnShape)
    }
    val borderMod = when {
        primary -> Modifier.border(1.5.dp, palette.accent, DockBtnShape)
        highlighted -> Modifier.border(1.5.dp, palette.accentText, DockBtnShape)
        else -> Modifier.border(1.dp, palette.interactiveControlBorder, DockBtnShape)
    }
    Row(
        modifier = modifier.fillMaxHeight().then(bgMod).then(borderMod)
            .shapeClickable(DockBtnShape, role = Role.Button, contentDescription = label, selected = highlighted) { onClick() }
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        CockpitVectorIcon(icon = icon, tint = fg, size = 15.dp, strokeWidth = 1.7.dp)
        Spacer(Modifier.width(5.dp))
        LacettiText(label, color = fg, fontSize = 13.5.sp, fontWeight = if (primary) FontWeight.ExtraBold else FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal fun resolveHomePlaceGeoUri(saved: List<SavedPlace>): String? {
    val home = saved.firstOrNull { it.icon == SavedPlaceIcon.HOME && SavedPlacesCatalog.isValidMercatorCoord(it.lat, it.lon) }
        ?: saved.firstOrNull { it.label.equals("Дом", ignoreCase = true) && SavedPlacesCatalog.isValidMercatorCoord(it.lat, it.lon) }
        ?: return null
    return SavedPlacesCatalog.toGeoUri(home).takeIf { it.isNotEmpty() }
}
