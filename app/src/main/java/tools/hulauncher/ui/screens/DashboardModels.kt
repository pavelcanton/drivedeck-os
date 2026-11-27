package tools.hulauncher.ui.screens

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileRepository
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.DayNightDecision
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.AndroidAppWidgetSlot
import tools.hulauncher.ui.components.BigMediaCard
import tools.hulauncher.ui.components.BigRadioCard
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
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.map.NativeMapView
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.LocalLacettiPalette
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone

private val RU_LOCALE: Locale = Locale.Builder().setLanguage("ru").setRegion("RU").build()
private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("EE, d MMMM", RU_LOCALE)
private val DockShape = RoundedCornerShape(16.dp)
private val DockBtnShape = RoundedCornerShape(11.dp)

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
    val installedApps: List<InstalledApp>,
    val pinnedApps: List<InstalledApp>,
    val editMode: Boolean
)

/** Narrow sealed intent contract replacing the 31-field callback bag across all 3 skins and widget slots. */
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
    data object RefreshWeather : DashboardAction
    data object ResetTrip : DashboardAction
    data object CycleTripMode : DashboardAction
    data class SelectTripMode(val mode: TripCardMode) : DashboardAction
    data object MarkOilChanged : DashboardAction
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
}

@Immutable
data class ClockSnapshot(
    val timeText: String,
    val dateText: String,
    val greetingRu: String
)

/**
 * Pure Russian time-of-day greeting synchronized with astronomical/CAN night mode.
 * Renders a neutral DriveDeck OS greeting when [vehicleName] is blank, or appends the sanitized
 * custom vehicle name (`• $clean`) when configured by the user.
 */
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

/**
 * System-broadcast-driven clock snapshot using immutable [DateTimeFormatter] instances.
 * Driven by [LocalClockTickFlow] (`ACTION_TIME_TICK`, `ACTION_TIME_CHANGED`, `ACTION_TIMEZONE_CHANGED`,
 * `ACTION_SCREEN_ON`, and `MainActivity.onResume()`) so YT5760B Suspend-to-RAM ACC wake and NTP clock
 * jumps update instantaneously with zero background coroutine polling loops.
 */
@Composable
fun rememberClockSnapshot(
    isNight: Boolean = false,
    vehicleName: String = ""
): ClockSnapshot {
    val tickFlow = LocalClockTickFlow.current
    val tick = if (tickFlow != null) {
        tickFlow.collectAsStateWithLifecycle().value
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

/**
 * Isolated header leaf for Turn-by-Turn banner when MAP_3D is hidden, so navigation updates
 * never recompose the entire skin layout.
 */
@Composable
fun HeaderNavOrFallback(
    showNavWhenPresent: Boolean,
    navFlow: StateFlow<NavInstruction?>,
    onOpenYandexMaps: () -> Unit,
    modifier: Modifier = Modifier,
    fallback: @Composable () -> Unit
) {
    if (showNavWhenPresent) {
        val nav by navFlow.collectAsStateWithLifecycle()
        val activeNav = nav
        if (activeNav != null) {
            NavHudBanner(
                instruction = activeNav,
                onClick = onOpenYandexMaps,
                modifier = modifier
            )
            return
        }
    }
    fallback()
}

/**
 * Unified modular widget renderer supporting Edit Mode (S/M/L resize, reorder, hide)
 * consistently across Ambient Horizon, Teyes Cockpit, and Night Drive.
 * Each widget collects ONLY its own narrow [StateFlow] slice so 1 Hz GPS ticks never recompose
 * Media, Radio, Weather, PinnedApps, QuickActions, or unchanged telemetry leaves.
 */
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
    val pickerTarget = when (slot.type) {
        WidgetType.OBD_GAUGES -> WidgetPickerTarget.ObdGauges()
        WidgetType.TRIP_COMPUTER -> WidgetPickerTarget.TripComputer()
        WidgetType.SPEEDOMETER -> WidgetPickerTarget.Speedometer
        WidgetType.QUICK_ACTIONS -> WidgetPickerTarget.QuickActions()
        WidgetType.WEATHER -> WidgetPickerTarget.Weather
        else -> null
    }
    val wp = state.prefs.widgetPrefs
    EditableWidgetFrame(
        editMode = state.editMode,
        size = slot.size,
        onCycleSize = { onAction(DashboardAction.EditLayout(LayoutCommand.CycleSize(slot.type))) },
        onMovePrev = {
            val cmd = if (reorderGroup.isNotEmpty()) {
                LayoutCommand.MoveInGroup(slot.type, reorderGroup, -1)
            } else {
                LayoutCommand.Move(slot.type, -1)
            }
            onAction(DashboardAction.EditLayout(cmd))
        },
        onMoveNext = {
            val cmd = if (reorderGroup.isNotEmpty()) {
                LayoutCommand.MoveInGroup(slot.type, reorderGroup, +1)
            } else {
                LayoutCommand.Move(slot.type, +1)
            }
            onAction(DashboardAction.EditLayout(cmd))
        },
        onHide = { onAction(DashboardAction.EditLayout(LayoutCommand.Toggle(slot.type))) },
        modifier = modifier,
        title = slot.type.shortRu,
        isVertical = isVertical,
        extraActionLabel = when {
            hasBoundAppWidget -> "Сменить"
            pickerTarget != null -> "⚙ Слоты"
            else -> null
        },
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
                telemetryFlow = state.telemetryFlow,
                tileRepository = tileRepository,
                navFlow = state.navFlow,
                onManualZoom = { zoom -> onAction(DashboardAction.ManualZoom(zoom)) },
                onOpenYandexMaps = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MAPS)) },
                compactMode = compactMap,
                modifier = Modifier.fillMaxSize()
            )
            WidgetType.MEDIA -> MediaWidgetLeaf(
                mediaFlow = state.mediaFlow,
                onAction = onAction,
                style = mediaStyle
            )
            WidgetType.RADIO -> RadioWidgetLeaf(
                radioFlow = state.radioFlow,
                customLabels = state.prefs.radioCustomLabels,
                onAction = onAction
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
                onConfigure = { onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.Speedometer)) }
            )
            WidgetType.WEATHER -> WeatherWidgetLeaf(
                weatherFlow = state.weatherFlow,
                detailMode = wp.weatherDetailMode,
                onRefresh = { onAction(DashboardAction.RefreshWeather) },
                onConfigure = { onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.Weather)) }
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
                }
            )
            WidgetType.PINNED_APPS -> PinnedAppsWidget(
                pinnedApps = state.pinnedApps,
                appCatalog = state.appCatalog,
                onLaunchApp = { pkg -> onAction(DashboardAction.LaunchPackage(pkg)) },
                onOpenPinPicker = { onAction(DashboardAction.OpenPinPicker) },
                modifier = Modifier.fillMaxSize()
            )
            WidgetType.QUICK_ACTIONS -> QuickActionsWidget(
                slots = wp.quickActionSlots,
                onTriggerAction = { kind -> onAction(DashboardAction.TriggerQuickAction(kind)) },
                modifier = Modifier.fillMaxSize(),
                onConfigureSlot = { slotIdx ->
                    onAction(DashboardAction.OpenWidgetPicker(WidgetPickerTarget.QuickActions(initialSlot = slotIdx)))
                }
            )
            WidgetType.THIRD_PARTY_WIDGET -> AndroidAppWidgetSlot(
                appWidgetId = state.prefs.appWidgetId,
                appWidgetHost = appWidgetHost,
                appWidgetManager = appWidgetManager,
                onPickWidget = { onAction(DashboardAction.PickAppWidget) },
                onReplaceWidget = { onAction(DashboardAction.ReplaceAppWidget) },
                onClearWidget = { onAction(DashboardAction.ClearAppWidget) },
                modifier = Modifier.fillMaxSize(),
                editMode = state.editMode,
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
                }
            )
        }
    }
}

@Composable
private fun MediaWidgetLeaf(
    mediaFlow: StateFlow<MediaState>,
    onAction: (DashboardAction) -> Unit,
    style: MediaCardStyle
) {
    val media by mediaFlow.collectAsStateWithLifecycle()
    BigMediaCard(
        media = media,
        onPrev = { onAction(DashboardAction.PrevTrack) },
        onPlayPause = { onAction(DashboardAction.PlayPause) },
        onNext = { onAction(DashboardAction.NextTrack) },
        onOpenYandexMusic = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MUSIC)) },
        onOpenBluetoothAudio = { onAction(DashboardAction.OpenQuickApp(QuickApp.BLUETOOTH_AUDIO)) },
        onOpenSourceApp = { pkg -> onAction(DashboardAction.LaunchPackage(pkg)) },
        style = style,
        modifier = Modifier.fillMaxSize()
    )
}

@Composable
private fun RadioWidgetLeaf(
    radioFlow: StateFlow<RadioState>,
    customLabels: Map<Int, String>,
    onAction: (DashboardAction) -> Unit
) {
    val radio by radioFlow.collectAsStateWithLifecycle()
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
        customLabels = customLabels
    )
}

@Composable
private fun WeatherWidgetLeaf(
    weatherFlow: StateFlow<WeatherInfo?>,
    detailMode: WeatherDetailMode,
    onRefresh: () -> Unit,
    onConfigure: () -> Unit
) {
    val weather by weatherFlow.collectAsStateWithLifecycle()
    WeatherWidget(
        weather = weather,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize(),
        detailMode = detailMode,
        onConfigure = onConfigure
    )
}

/**
 * Slim bottom automotive dock placed safely above the 52dp EasyRemind navbar zone.
 */
@Composable
fun BottomAutomotiveDock(
    editMode: Boolean,
    onAction: (DashboardAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(palette.cardBg, DockShape)
            .border(1.dp, palette.cardBorder, DockShape)
            .padding(horizontal = 6.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DockButton("⊞ Меню", highlighted = true, onClick = { onAction(DashboardAction.OpenDrawer) }, modifier = Modifier.weight(1f))
        DockButton("🗺 Карты", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MAPS)) }, modifier = Modifier.weight(1f))
        DockButton("♫ Музыка", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MUSIC)) }, modifier = Modifier.weight(1f))
        DockButton("BT Audio", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.BLUETOOTH_AUDIO)) }, modifier = Modifier.weight(1f))
        DockButton("ZLink", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.ZLINK)) }, modifier = Modifier.weight(0.95f))
        DockButton("📻 Радио", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.RADIO)) }, modifier = Modifier.weight(1f))
        DockButton(
            label = if (editMode) "✓ Готово" else "✎ Виджеты",
            highlighted = editMode,
            onClick = { onAction(DashboardAction.ToggleEditMode) },
            modifier = Modifier.weight(1.1f)
        )
        DockButton("⚙ Тема", onClick = { onAction(DashboardAction.OpenCustomizer()) }, modifier = Modifier.weight(0.95f))
    }
}

@Composable
private fun DockButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .fillMaxHeight()
            .background(if (highlighted) palette.accent else palette.cardElevated, DockBtnShape)
            .shapeClickable(DockBtnShape) { onClick() }
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (highlighted) palette.onAccent else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
