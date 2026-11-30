package tools.hulauncher

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.DayNightDecision
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.ui.components.AuroraBackdrop
import tools.hulauncher.ui.components.EngineAlertBannerLeaf
import tools.hulauncher.ui.components.readInitialSlice
import tools.hulauncher.ui.components.readInitialState
import tools.hulauncher.ui.screens.AmbientHorizonScreen
import tools.hulauncher.ui.screens.AppDrawerOverlay
import tools.hulauncher.ui.screens.CustomizerAction
import tools.hulauncher.ui.screens.CustomizerOverlay
import tools.hulauncher.ui.screens.DashboardAction
import tools.hulauncher.ui.screens.DashboardState
import tools.hulauncher.ui.screens.DriveLockAutoExitLeaf
import tools.hulauncher.ui.screens.NightDriveScreen
import tools.hulauncher.ui.screens.NightHighwayOverlay
import tools.hulauncher.ui.screens.PinAppPickerOverlay
import tools.hulauncher.ui.screens.SavedPlacesOverlay
import tools.hulauncher.ui.screens.SystemTabAction
import tools.hulauncher.ui.screens.TeyesCockpitScreen
import tools.hulauncher.ui.screens.WidgetPickerTarget
import tools.hulauncher.ui.screens.WidgetSlotPickerOverlay
import tools.hulauncher.ui.theme.LacettiTheme
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.LocalDashboardActive
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs

private data class DayNightInput(
    val canHeadlightsOn: Boolean?,
    val coarseLat: Double,
    val coarseLon: Double
)

/**
 * Pure LRU radio custom-label editor capped at [KemerovoFmDirectory.MAX_CUSTOM_LABELS] (16).
 * Validates FM band BEFORE any mutation so out-of-band frequencies never evict valid entries,
 * refreshes recency on update, and evicts the oldest entry when inserting a 17th frequency.
 */
internal fun applyRadioCustomLabelEdit(
    current: Map<Int, String>,
    freqTenths: Int,
    rawLabel: String?
): Map<Int, String> {
    if (freqTenths !in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS) {
        return KemerovoFmDirectory.sanitizeCustomLabelsMap(current)
    }
    val updated = LinkedHashMap(KemerovoFmDirectory.sanitizeCustomLabelsMap(current))
    val clean = KemerovoFmDirectory.sanitizeCustomLabel(rawLabel)
    if (clean == null) {
        updated.remove(freqTenths)
    } else {
        updated.remove(freqTenths)
        while (updated.size >= KemerovoFmDirectory.MAX_CUSTOM_LABELS) {
            val oldest = updated.keys.firstOrNull() ?: break
            updated.remove(oldest)
        }
        updated[freqTenths] = clean
    }
    return updated
}

/**
 * Pure right-edge gesture origin guard matching [DriverAssistRules.shouldTriggerRightToLeftDrawerOpen]:
 * rejects non-finite, non-positive, or narrow containers (`edgeZonePx > containerWidthPx`).
 */
internal fun isRightEdgeDrawerStart(
    startX: Float,
    containerWidthPx: Float,
    edgeZonePx: Float
): Boolean {
    if (!startX.isFinite() || !containerWidthPx.isFinite() || !edgeZonePx.isFinite()) return false
    if (containerWidthPx <= 0f || edgeZonePx <= 0f || edgeZonePx > containerWidthPx) return false
    return startX >= (containerWidthPx - edgeZonePx)
}

/**
 * Pure right-edge intercept classifier delegating directly to [DriverAssistRules] so the horizontal
 * slope (`1.35f`) and container guards remain single-source-of-truth with zero domain duplication.
 */
internal fun shouldInterceptRightEdgeDrawerDrag(
    startX: Float, containerWidthPx: Float, totalDx: Float, totalDy: Float,
    edgeZonePx: Float, edgeInterceptSlopPx: Float
): Boolean = isRightEdgeDrawerStart(startX, containerWidthPx, edgeZonePx) &&
    DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
        startX, containerWidthPx, totalDx, totalDy, edgeZonePx, edgeInterceptSlopPx, Float.MAX_VALUE, childConsumed = true
    )

private fun resolveDayNightAt(
    overrideMode: ThemeOverrideMode,
    input: DayNightInput,
    nowMs: Long = System.currentTimeMillis()
): DayNightDecision {
    val instant = Instant.ofEpochMilli(nowMs)
    val utc = instant.atZone(ZoneOffset.UTC)
    val local = instant.atZone(ZoneId.systemDefault())
    return DayNightController.resolve(
        overrideMode, input.canHeadlightsOn, input.coarseLat, input.coarseLon,
        utc.dayOfYear, utc.hour + utc.minute / 60.0, local.hour
    )
}

@Composable
internal fun LacettiRoot(
    app: LacettiApp,
    homePressToken: Int,
    resumeToken: Int,
    appWidgetHost: AppWidgetHost?,
    appWidgetManager: AppWidgetManager?,
    canWriteSystemBrightness: Boolean,
    onEnsureAppWidgetHost: () -> Unit,
    onApplyBrightness: (AutoBrightnessConfig, Boolean) -> Unit,
    onOpenWriteSettings: () -> Unit,
    onPickAppWidget: () -> Unit,
    onReplaceAppWidget: () -> Unit,
    onClearAppWidget: () -> Unit,
    onOrphanedAppWidget: (Int) -> Unit,
    onOpenNotifAccess: () -> Unit
) {
    val prefs by app.prefsStore.state.collectAsStateWithLifecycle()
    val pinnedPackagesFlow = remember(app) {
        app.prefsStore.state.map { it.pinnedPackages }.distinctUntilChanged()
    }

    LaunchedEffect(app, pinnedPackagesFlow) {
        combine(app.appCatalog.loadedOnce, app.appCatalog.apps, pinnedPackagesFlow) { loaded, apps, pinned ->
            Triple(loaded, apps, pinned)
        }.collect { (loaded, apps, pinned) ->
            if (!loaded || apps.isEmpty() || pinned.isEmpty()) return@collect
            val installedSet = apps.mapTo(HashSet(apps.size)) { it.packageName }
            val candidates = pinned.filter { it !in installedSet }
            if (candidates.isEmpty()) return@collect
            val deadPackages = withContext(Dispatchers.IO) {
                candidates.filter { pkg -> !app.appCatalog.isPackageInstalledEnabled(pkg) }
            }
            for (pkg in deadPackages) {
                app.prefsStore.editPinnedPackage(pkg, removeOnly = true)
            }
        }
    }

    LaunchedEffect(prefs.pinnedPackages) {
        app.appCatalog.updatePinnedSet(prefs.pinnedPackages)
    }

    val needsAppWidgetHost = remember(prefs.appWidgetId, prefs.skin, prefs.slotsBySkin) {
        prefs.appWidgetId != -1 ||
            prefs.slotsForCurrentSkin().any { it.type == WidgetType.THIRD_PARTY_WIDGET && it.visible }
    }
    LaunchedEffect(needsAppWidgetHost) {
        if (needsAppWidgetHost) {
            onEnsureAppWidgetHost()
        }
    }

    val dayNightInputFlow = remember(app) {
        app.telemetryHub.state
            .map { t ->
                DayNightInput(
                    canHeadlightsOn = t.canHeadlightsOn,
                    coarseLat = kotlin.math.round(t.lat * 10.0) / 10.0,
                    coarseLon = kotlin.math.round(t.lon * 10.0) / 10.0
                )
            }
            .distinctUntilChanged()
    }
    val initialDayNightInput = remember(app) {
        val bg = app.prefsStore.background
        DayNightInput(
            canHeadlightsOn = readInitialSlice(app.telemetryHub.state) { it.canHeadlightsOn },
            coarseLat = kotlin.math.round(bg.lastLat * 10.0) / 10.0,
            coarseLon = kotlin.math.round(bg.lastLon * 10.0) / 10.0
        )
    }
    val dayNightInput by dayNightInputFlow.collectAsStateWithLifecycle(initialValue = initialDayNightInput)

    var drawerOpen by remember { mutableStateOf(false) }
    var customizerOpen by remember { mutableStateOf(false) }
    var customizerInitialTab by remember { mutableIntStateOf(0) }
    var pinPickerOpen by remember { mutableStateOf(false) }
    var nightHighwayOpen by remember { mutableStateOf(false) }
    var savedPlacesOpen by remember { mutableStateOf(false) }
    var widgetPickerTarget by remember { mutableStateOf<WidgetPickerTarget?>(null) }
    var editMode by remember { mutableStateOf(false) }
    if (editMode) {
        DriveLockAutoExitLeaf(safetyFlow = app.safetyCoPilot.state) { editMode = false }
    }

    LaunchedEffect(prefs.skin, prefs.slotsBySkin, prefs.widgetPrefs, prefs.obdLiveEnabled, nightHighwayOpen) {
        if (prefs.obdLiveEnabled) app.syncObdPollingDemand(includeNightHighway = nightHighwayOpen)
    }

    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(Unit) {
        val quickApp = app.consumeColdBootAutoLaunch() ?: return@LaunchedEffect
        delay(2_500L)
        val isForeground = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if (isForeground && !drawerOpen && !customizerOpen && !pinPickerOpen &&
            !nightHighwayOpen && !savedPlacesOpen && widgetPickerTarget == null && !editMode
        ) {
            app.launchQuickApp(quickApp)
        }
    }

    LaunchedEffect(homePressToken) {
        if (homePressToken > 0) {
            widgetPickerTarget = null
            savedPlacesOpen = false
            nightHighwayOpen = false
            pinPickerOpen = false
            customizerOpen = false
            drawerOpen = false
            editMode = false
        }
    }

    BackHandler(enabled = true) {
        when {
            widgetPickerTarget != null -> widgetPickerTarget = null
            savedPlacesOpen -> savedPlacesOpen = false
            nightHighwayOpen -> nightHighwayOpen = false
            customizerOpen -> customizerOpen = false
            pinPickerOpen -> pinPickerOpen = false
            drawerOpen -> drawerOpen = false
            editMode -> editMode = false
        }
    }

    val dayNightFlow = remember(app, prefs.themeOverride, dayNightInput) {
        app.clockTickFlow
            .map { tick -> resolveDayNightAt(prefs.themeOverride, dayNightInput, tick.minuteEpoch * 60_000L) }
            .distinctUntilChanged()
    }
    val initialDayNight = remember(app, prefs.themeOverride, dayNightInput) {
        val minuteEpoch = readInitialSlice(app.clockTickFlow) { it.minuteEpoch }
        resolveDayNightAt(prefs.themeOverride, dayNightInput, minuteEpoch * 60_000L)
    }
    val dayNight by dayNightFlow.collectAsStateWithLifecycle(initialValue = initialDayNight)

    LaunchedEffect(prefs.autoBrightness, dayNight.isNight, canWriteSystemBrightness, resumeToken) {
        onApplyBrightness(prefs.autoBrightness, dayNight.isNight)
    }

    val pinnedAppsFlow = remember(app, pinnedPackagesFlow) {
        combine(pinnedPackagesFlow, app.appCatalog.apps) { pinnedPkgs, apps ->
            val byPkg = apps.associateBy { it.packageName }
            pinnedPkgs.map { pkg ->
                byPkg[pkg] ?: InstalledApp(packageName = pkg, label = QuickApp.friendlyFallbackLabel(pkg))
            }
        }.distinctUntilChanged()
    }
    val initialPinnedApps = remember(app) {
        val pinnedPkgs = readInitialSlice(app.prefsStore.state) { it.pinnedPackages }
        val apps = readInitialState(app.appCatalog.apps)
        val byPkg = apps.associateBy { it.packageName }
        pinnedPkgs.map { pkg ->
            byPkg[pkg] ?: InstalledApp(packageName = pkg, label = QuickApp.friendlyFallbackLabel(pkg))
        }
    }
    val pinnedApps by pinnedAppsFlow.collectAsStateWithLifecycle(initialValue = initialPinnedApps)

    val currentIsNight by rememberUpdatedState(dayNight.isNight)

    val routeToHomeOrOpen: () -> Unit = remember(app) {
        {
            val saved = readInitialSlice(app.prefsStore.state) { it.savedPlaces }
            val home = saved.firstOrNull { it.icon == SavedPlaceIcon.HOME }
                ?: saved.firstOrNull { it.label.equals("Дом", ignoreCase = true) }
            if (home != null) {
                val t = readInitialState(app.telemetryHub.state)
                app.routeRepository.ingestSharedTarget(SavedPlacesCatalog.toGeoUri(home), t.lat, t.lon)
            } else {
                savedPlacesOpen = true
            }
        }
    }

    val onDashboardAction: (DashboardAction) -> Unit = remember(
        app, onPickAppWidget, onReplaceAppWidget, onClearAppWidget, onOrphanedAppWidget
    ) {
        { action ->
            when (action) {
                DashboardAction.PrevTrack -> app.navMediaHub.previousTrack()
                DashboardAction.PlayPause -> app.navMediaHub.playPause()
                DashboardAction.NextTrack -> app.navMediaHub.nextTrack()
                is DashboardAction.OpenQuickApp -> app.launchQuickApp(action.app)
                is DashboardAction.LaunchPackage -> app.launchPackage(action.packageName)
                is DashboardAction.RadioStep -> app.radioController.stepFrequency(action.delta)
                is DashboardAction.RadioSeek ->
                    if (action.forward) app.radioController.seekUp() else app.radioController.seekDown()
                is DashboardAction.RadioPresetSelect -> app.radioController.setFrequencyTenths(action.freqTenths)
                is DashboardAction.RadioPresetSave -> app.radioController.saveCurrentFreqToPreset(action.slotIndex)
                DashboardAction.RadioTogglePlay -> app.radioController.togglePlayMute()
                is DashboardAction.ManualZoom ->
                    app.telemetryHub.onManualZoom(action.zoom, SystemClock.elapsedRealtime())
                DashboardAction.ClearRoute -> app.clearActiveRoute()
                DashboardAction.OpenActiveRouteInYandex -> { app.openActiveRouteInYandex() }
                DashboardAction.RefreshWeather -> {
                    val t = readInitialState(app.telemetryHub.state)
                    app.weatherRepository.refreshIfStale(t.lat, t.lon, force = true)
                }
                DashboardAction.ResetTrip -> app.telemetryHub.resetTrip(SystemClock.elapsedRealtime())
                DashboardAction.CycleTripMode -> app.prefsStore.updatePrefs { it.copy(tripCardMode = it.tripCardMode.next()) }
                is DashboardAction.SelectTripMode -> app.prefsStore.updatePrefs { it.copy(tripCardMode = action.mode) }
                DashboardAction.MarkOilChanged -> app.markMaintenanceDone(MaintenanceItemKind.OIL)
                DashboardAction.EnableObdLive -> app.setObdLiveEnabled(true)
                DashboardAction.ToggleDayNight -> {
                    val nextMode = if (currentIsNight) ThemeOverrideMode.DAY else ThemeOverrideMode.NIGHT
                    app.prefsStore.updatePrefs { it.copy(themeOverride = nextMode) }
                }
                DashboardAction.ResetDayNightAuto ->
                    app.prefsStore.updatePrefs { it.copy(themeOverride = ThemeOverrideMode.AUTO) }
                DashboardAction.CycleSpeedLimit ->
                    app.prefsStore.updatePrefs { it.copy(speedLimitPreset = it.speedLimitPreset.next()) }
                DashboardAction.EnterNightHighway -> nightHighwayOpen = true
                DashboardAction.OpenDrawer -> {
                    if (readInitialState(app.appCatalog.apps).isEmpty()) app.appCatalog.reloadApps()
                    drawerOpen = true
                }
                is DashboardAction.OpenCustomizer -> {
                    customizerInitialTab = action.initialTab
                    customizerOpen = true
                }
                DashboardAction.ToggleEditMode -> editMode = !editMode
                is DashboardAction.EditLayout -> app.prefsStore.editLayout(action.command)
                DashboardAction.OpenPinPicker -> {
                    if (readInitialState(app.appCatalog.apps).isEmpty()) app.appCatalog.reloadApps()
                    pinPickerOpen = true
                }
                DashboardAction.PickAppWidget -> onPickAppWidget()
                DashboardAction.ReplaceAppWidget -> onReplaceAppWidget()
                DashboardAction.ClearAppWidget -> onClearAppWidget()
                is DashboardAction.OrphanedAppWidget -> onOrphanedAppWidget(action.appWidgetId)
                is DashboardAction.OpenWidgetPicker -> widgetPickerTarget = action.target
                DashboardAction.OpenSavedPlaces -> savedPlacesOpen = true
                DashboardAction.RouteToHome, DashboardAction.RouteToHomePlace -> routeToHomeOrOpen()
                is DashboardAction.TriggerQuickAction -> when (action.kind) {
                    QuickActionKind.ZLINK -> app.launchQuickApp(QuickApp.ZLINK)
                    QuickActionKind.YANDEX_MAPS -> app.launchQuickApp(QuickApp.YANDEX_MAPS)
                    QuickActionKind.YANDEX_MUSIC -> app.launchQuickApp(QuickApp.YANDEX_MUSIC)
                    QuickActionKind.BT_AUDIO -> app.launchQuickApp(QuickApp.BLUETOOTH_AUDIO)
                    QuickActionKind.RADIO_FM -> app.launchQuickApp(QuickApp.RADIO)
                    QuickActionKind.CAR_SCANNER -> app.launchQuickApp(QuickApp.CAR_SCANNER)
                    QuickActionKind.DSP -> app.launchQuickApp(QuickApp.DSP)
                    QuickActionKind.SETTINGS -> { customizerInitialTab = 0; customizerOpen = true }
                    QuickActionKind.NIGHT_HIGHWAY -> nightHighwayOpen = true
                    QuickActionKind.TOGGLE_DAY_NIGHT -> {
                        val nextMode = if (currentIsNight) ThemeOverrideMode.DAY else ThemeOverrideMode.NIGHT
                        app.prefsStore.updatePrefs { it.copy(themeOverride = nextMode) }
                    }
                    QuickActionKind.APP_DRAWER -> {
                        if (readInitialState(app.appCatalog.apps).isEmpty()) app.appCatalog.reloadApps()
                        drawerOpen = true
                    }
                    QuickActionKind.REFRESH_WEATHER -> {
                        val t = readInitialState(app.telemetryHub.state)
                        app.weatherRepository.refreshIfStale(t.lat, t.lon, force = true)
                    }
                    QuickActionKind.SAVED_PLACES -> savedPlacesOpen = true
                    QuickActionKind.ROUTE_HOME -> routeToHomeOrOpen()
                }
            }
        }
    }

    val onTogglePin: (String) -> Unit = remember(app) {
        { pkg -> app.prefsStore.editPinnedPackage(pkg) }
    }

    val dashboardActive = !drawerOpen && !customizerOpen && !pinPickerOpen &&
        !nightHighwayOpen && !savedPlacesOpen && widgetPickerTarget == null
    val density = LocalDensity.current
    val currentHaptic by rememberUpdatedState(LocalHapticFeedback.current)
    val currentOnDashboardAction by rememberUpdatedState(onDashboardAction)
    val swipeOpenModifier = if (dashboardActive && !editMode) {
        val edgeZonePx = with(density) { 22.dp.toPx() }
        val edgeThresholdPx = with(density) { 52.dp.toPx() }
        val bodyThresholdPx = with(density) { 72.dp.toPx() }
        Modifier.pointerInput(edgeZonePx, edgeThresholdPx, bodyThresholdPx) {
            val touchSlop = viewConfiguration.touchSlop
            val edgeInterceptSlop = touchSlop * 0.6f
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val pointerId = down.id
                val startX = down.position.x
                val startY = down.position.y
                val containerWidthPx = size.width.toFloat()
                val isRightEdge = isRightEdgeDrawerStart(startX, containerWidthPx, edgeZonePx)
                var childConsumed = false
                var edgeIntercepted = false
                while (true) {
                    val pass = if (isRightEdge) PointerEventPass.Initial else PointerEventPass.Final
                    val event = awaitPointerEvent(pass)
                    if (event.changes.count { it.pressed } > 1) break
                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                    if (!change.pressed) break
                    val dx = change.position.x - startX
                    val dy = change.position.y - startY
                    if (isRightEdge) {
                        if (!edgeIntercepted && abs(dy) >= touchSlop && abs(dy) >= abs(dx)) break
                        if (!edgeIntercepted && shouldInterceptRightEdgeDrawerDrag(
                                startX, containerWidthPx, dx, dy, edgeZonePx, edgeInterceptSlop
                            )
                        ) edgeIntercepted = true
                        if (edgeIntercepted) change.consume()
                    } else if (change.isConsumed) {
                        childConsumed = true
                    }
                    if (DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                            startX, containerWidthPx, dx, dy, edgeZonePx, edgeThresholdPx, bodyThresholdPx, childConsumed
                        )
                    ) {
                        if (isRightEdge) change.consume()
                        currentHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        currentOnDashboardAction(DashboardAction.OpenDrawer)
                        break
                    }
                }
            }
        }
    } else {
        Modifier
    }

    CompositionLocalProvider(LocalClockTickFlow provides app.clockTickFlow) {
        LacettiTheme(
            isNight = dayNight.isNight,
            wallpaperEnabled = prefs.wallpaperEnabled,
            accentHue = prefs.accentHue,
            textTintMode = prefs.textTintMode,
            textHue = prefs.textHue
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                AuroraBackdrop()

                Box(modifier = Modifier.fillMaxSize().then(swipeOpenModifier)) {
                    CompositionLocalProvider(LocalDashboardActive provides dashboardActive) {
                        DashboardSkinHost(
                            app = app,
                            prefs = prefs,
                            dayNight = dayNight,
                            pinnedApps = pinnedApps,
                            editMode = editMode,
                            onAction = onDashboardAction,
                            appWidgetHost = appWidgetHost,
                            appWidgetManager = appWidgetManager
                        )
                    }
                }

                if (drawerOpen) {
                    AppDrawerHost(
                        app = app,
                        pinnedPackages = prefs.pinnedPackages,
                        onTogglePin = onTogglePin,
                        onClose = { drawerOpen = false }
                    )
                }

                if (pinPickerOpen) {
                    PinAppPickerHost(
                        app = app,
                        pinnedPackages = prefs.pinnedPackages,
                        onTogglePin = onTogglePin,
                        onClose = { pinPickerOpen = false }
                    )
                }

                if (customizerOpen) {
                    CustomizerHost(
                        app = app,
                        prefs = prefs,
                        dayNight = dayNight,
                        editMode = editMode,
                        canWriteSystemBrightness = canWriteSystemBrightness,
                        initialTab = customizerInitialTab,
                        onToggleEditMode = { editMode = !editMode },
                        onPickAppWidget = onPickAppWidget,
                        onClearAppWidget = onClearAppWidget,
                        onOpenNotifAccess = onOpenNotifAccess,
                        onOpenWriteSettings = onOpenWriteSettings,
                        onOpenWidgetPicker = { target -> widgetPickerTarget = target },
                        onClose = { customizerOpen = false }
                    )
                }

                if (nightHighwayOpen) {
                    NightHighwayOverlay(
                        telemetryFlow = app.telemetryHub.state,
                        navFlow = app.navMediaHub.nav,
                        obdFlow = app.obdBleManager.state,
                        weatherFlow = app.weatherRepository.weather,
                        speedLimitPreset = prefs.speedLimitPreset,
                        speedSource = prefs.widgetPrefs.speedSource,
                        navManeuverBitmapFlow = app.navMediaHub.navManeuverBitmap,
                        onOpenYandexMaps = {
                            nightHighwayOpen = false
                            app.openActiveRouteInYandex()
                        },
                        onOpenCarScanner = {
                            nightHighwayOpen = false
                            app.launchQuickApp(QuickApp.CAR_SCANNER)
                        },
                        onExit = { nightHighwayOpen = false }
                    )
                }

                if (savedPlacesOpen) {
                    SavedPlacesOverlay(
                        places = prefs.savedPlaces,
                        telemetryFlow = app.telemetryHub.state,
                        routeFlow = app.routeRepository.activeRoute,
                        onSavePlace = { label, lat, lon, icon ->
                            val place = SavedPlace("p_${SystemClock.elapsedRealtimeNanos().toString(36)}", label, lat, lon, icon)
                            app.prefsStore.updatePrefs { cur ->
                                cur.copy(savedPlaces = SavedPlacesCatalog.upsert(cur.savedPlaces, place))
                            }
                        },
                        onRemovePlace = { id ->
                            app.prefsStore.updatePrefs { cur ->
                                cur.copy(savedPlaces = SavedPlacesCatalog.remove(cur.savedPlaces, id))
                            }
                        },
                        onRouteOnMinimap = { place ->
                            val t = readInitialState(app.telemetryHub.state)
                            app.routeRepository.ingestSharedTarget(SavedPlacesCatalog.toGeoUri(place), t.lat, t.lon)
                            savedPlacesOpen = false
                        },
                        onOpenInYandex = { place ->
                            savedPlacesOpen = false
                            app.openActiveRouteInYandex(preferExplicitUri = true, destLat = place.lat, destLon = place.lon)
                        },
                        onClose = { savedPlacesOpen = false }
                    )
                }

                val activePicker = widgetPickerTarget
                if (activePicker != null) {
                    WidgetSlotPickerOverlay(
                        target = activePicker,
                        widgetPrefs = prefs.widgetPrefs,
                        onUpdateWidgetPrefs = { transform ->
                            app.prefsStore.updatePrefs { cur ->
                                cur.copy(widgetPrefs = WidgetMetricsEngine.sanitize(transform(cur.widgetPrefs)))
                            }
                        },
                        onClose = { widgetPickerTarget = null }
                    )
                }

                EngineAlertBannerLeaf(
                    safetyFlow = app.safetyCoPilot.state,
                    onOpenCarScanner = {
                        nightHighwayOpen = false
                        app.launchQuickApp(QuickApp.CAR_SCANNER)
                    },
                    onDismissCriticalAlert = { app.safetyCoPilot.dismissCriticalAlert() },
                    onDismissWarmupToast = { app.safetyCoPilot.dismissWarmupToast() },
                    onSnoozeFatigue = { app.safetyCoPilot.snoozeFatigueReminder() },
                    onDismissFatigue = { app.safetyCoPilot.dismissFatigueReminder() },
                    modifier = Modifier.matchParentSize(),
                    preferBottomWarmupToast = nightHighwayOpen
                )
            }
        }
    }
}

@Composable
private fun DashboardSkinHost(
    app: LacettiApp,
    prefs: LauncherPrefs,
    dayNight: DayNightDecision,
    pinnedApps: List<InstalledApp>,
    editMode: Boolean,
    onAction: (DashboardAction) -> Unit,
    appWidgetHost: AppWidgetHost?,
    appWidgetManager: AppWidgetManager?
) {
    val dashState = remember(prefs, dayNight, pinnedApps, editMode, app) {
        DashboardState(
            prefs = prefs,
            telemetryFlow = app.telemetryHub.state,
            mediaFlow = app.navMediaHub.media,
            radioFlow = app.radioController.state,
            weatherFlow = app.weatherRepository.weather,
            navFlow = app.navMediaHub.nav,
            obdFlow = app.obdBleManager.state,
            appCatalog = app.appCatalog,
            dayNight = dayNight,
            pinnedApps = pinnedApps,
            editMode = editMode,
            routeFlow = app.routeRepository.activeRoute,
            navManeuverBitmapFlow = app.navMediaHub.navManeuverBitmap,
            safetyFlow = app.safetyCoPilot.state
        )
    }

    when (prefs.skin) {
        LauncherSkin.AMBIENT_HORIZON -> AmbientHorizonScreen(dashState, onAction, app.tileRepository, appWidgetHost, appWidgetManager)
        LauncherSkin.TEYES_COCKPIT -> TeyesCockpitScreen(dashState, onAction, app.tileRepository, appWidgetHost, appWidgetManager)
        LauncherSkin.NIGHT_DRIVE -> NightDriveScreen(dashState, onAction, app.tileRepository, appWidgetHost, appWidgetManager)
    }
}

@Composable
private fun CustomizerHost(
    app: LacettiApp,
    prefs: LauncherPrefs,
    dayNight: DayNightDecision,
    editMode: Boolean,
    canWriteSystemBrightness: Boolean,
    initialTab: Int,
    onToggleEditMode: () -> Unit,
    onPickAppWidget: () -> Unit,
    onClearAppWidget: () -> Unit,
    onOpenNotifAccess: () -> Unit,
    onOpenWriteSettings: () -> Unit,
    onOpenWidgetPicker: (WidgetPickerTarget) -> Unit,
    onClose: () -> Unit
) {
    val onCustomizerAction: (CustomizerAction) -> Unit = remember(
        app,
        onToggleEditMode,
        onPickAppWidget,
        onClearAppWidget,
        onOpenNotifAccess,
        onOpenWriteSettings
    ) {
        { action ->
            when (action) {
                is CustomizerAction.SelectSkin -> app.prefsStore.updatePrefs { it.copy(skin = action.skin) }
                is CustomizerAction.SelectThemeOverride -> app.prefsStore.updatePrefs { it.copy(themeOverride = action.mode) }
                is CustomizerAction.ToggleWallpaper -> app.prefsStore.updatePrefs { it.copy(wallpaperEnabled = action.enabled) }
                is CustomizerAction.SelectAccentHue -> app.prefsStore.updatePrefs { it.copy(accentHue = action.hue) }
                is CustomizerAction.SelectTextTintMode -> app.prefsStore.updatePrefs { it.copy(textTintMode = action.mode) }
                is CustomizerAction.SelectTextHue -> app.prefsStore.updatePrefs { it.copy(textHue = action.hue) }
                is CustomizerAction.EditLayout -> app.prefsStore.editLayout(action.command)
                CustomizerAction.ToggleEditMode -> onToggleEditMode()
                CustomizerAction.PickAppWidget -> onPickAppWidget()
                CustomizerAction.ClearAppWidget -> onClearAppWidget()
                is CustomizerAction.System -> when (val sys = action.action) {
                    SystemTabAction.OpenNotifAccess -> onOpenNotifAccess()
                    SystemTabAction.OpenSettings -> app.launchQuickApp(QuickApp.SETTINGS)
                    SystemTabAction.OpenDsp -> app.launchQuickApp(QuickApp.DSP)
                    SystemTabAction.EnsureTileCountLoaded -> app.tileRepository.ensureEmbeddedTileCountLoaded()
                    is SystemTabAction.SetServiceIntervalHours -> app.prefsStore.updatePrefs { cur ->
                        cur.copy(maintenanceConfig = cur.maintenanceConfig.copy(serviceIntervalHours = sys.hours))
                    }
                    is SystemTabAction.AdjustOdometerKm -> app.calibrateOdometerKm(sys.deltaKm, isDelta = true)
                    is SystemTabAction.SetExactOdometerKm -> app.calibrateOdometerKm(sys.km, isDelta = false)
                    is SystemTabAction.AdjustServiceDoneKm ->
                        app.calibrateServiceDoneKm(sys.deltaKm, isDelta = true, kind = MaintenanceItemKind.OIL)
                    is SystemTabAction.MarkMaintenanceDone -> app.markMaintenanceDone(sys.kind)
                    is SystemTabAction.SetMaintenanceIntervalKm -> app.prefsStore.updatePrefs { cur ->
                        cur.copy(
                            maintenanceConfig = ServiceSchedule.withItemIntervalKm(
                                config = cur.maintenanceConfig,
                                kind = sys.kind,
                                intervalKm = sys.km
                            )
                        )
                    }
                    is SystemTabAction.SetMaintenanceDoneKm ->
                        app.calibrateServiceDoneKm(sys.km, isDelta = false, kind = sys.kind)
                    is SystemTabAction.SetOsagoExpiryEpochDay -> app.prefsStore.updatePrefs { cur ->
                        cur.copy(maintenanceConfig = cur.maintenanceConfig.copy(osagoExpiryEpochDay = sys.epochDay))
                    }
                    is SystemTabAction.SelectSpeedLimit -> app.prefsStore.updatePrefs { it.copy(speedLimitPreset = sys.preset) }
                    is SystemTabAction.SelectAutoLaunch -> app.prefsStore.updatePrefs { it.copy(autoLaunchTarget = sys.target) }
                    is SystemTabAction.ToggleObdLive -> app.setObdLiveEnabled(sys.enabled)
                    is SystemTabAction.ToggleWarmupChime -> app.prefsStore.updatePrefs { it.copy(warmupChimeEnabled = sys.enabled) }
                    is SystemTabAction.UpdateAutoBrightness -> app.prefsStore.updatePrefs {
                        it.copy(autoBrightness = DriverAssistRules.sanitizeAutoBrightness(sys.config))
                    }
                    SystemTabAction.OpenWriteSettingsPermission -> onOpenWriteSettings()
                    is SystemTabAction.SetRadioCustomLabel -> app.prefsStore.updatePrefs { cur ->
                        cur.copy(radioCustomLabels = applyRadioCustomLabelEdit(cur.radioCustomLabels, sys.freqTenths, sys.label))
                    }
                    is SystemTabAction.SetVehicleName -> app.prefsStore.updatePrefs {
                        it.copy(vehicleName = LauncherPrefs.sanitizeVehicleName(sys.name))
                    }
                    is SystemTabAction.UpdateSafetyAlerts -> app.prefsStore.updatePrefs {
                        it.copy(safetyAlerts = DriverAssistRules.sanitizeSafetyAlerts(sys.config))
                    }
                }
            }
        }
    }
    CustomizerOverlay(
        prefs = prefs,
        dayNight = dayNight,
        editMode = editMode,
        telemetryFlow = app.telemetryHub.state,
        mediaFlow = app.navMediaHub.media,
        radioFlow = app.radioController.state,
        obdFlow = app.obdBleManager.state,
        tileStatusFlow = app.tileRepository.status,
        canWriteSystemBrightness = canWriteSystemBrightness,
        onAction = onCustomizerAction,
        onRunBackup = { op -> app.runSettingsBackup(op) },
        onClose = onClose,
        initialTab = initialTab,
        onOpenWidgetPicker = onOpenWidgetPicker
    )
}

@Composable
private fun AppDrawerHost(
    app: LacettiApp,
    pinnedPackages: List<String>,
    onTogglePin: (String) -> Unit,
    onClose: () -> Unit
) {
    val installedApps by app.appCatalog.apps.collectAsStateWithLifecycle()
    val catalogLoadedOnce by app.appCatalog.loadedOnce.collectAsStateWithLifecycle()
    AppDrawerOverlay(
        apps = installedApps,
        pinnedPackages = pinnedPackages,
        appCatalog = app.appCatalog,
        onLaunchApp = { pkg -> app.launchPackage(pkg) },
        onTogglePin = onTogglePin,
        onClose = onClose,
        loadedOnce = catalogLoadedOnce
    )
}

@Composable
private fun PinAppPickerHost(
    app: LacettiApp,
    pinnedPackages: List<String>,
    onTogglePin: (String) -> Unit,
    onClose: () -> Unit
) {
    val installedApps by app.appCatalog.apps.collectAsStateWithLifecycle()
    PinAppPickerOverlay(
        apps = installedApps,
        pinnedPackages = pinnedPackages,
        onTogglePin = onTogglePin,
        onClose = onClose
    )
}
