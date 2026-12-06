package tools.hulauncher

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.*
import tools.hulauncher.ui.components.AuroraBackdrop
import tools.hulauncher.ui.components.EngineAlertBannerLeaf
import tools.hulauncher.ui.components.readInitialSlice
import tools.hulauncher.ui.components.readInitialState
import tools.hulauncher.ui.screens.*
import tools.hulauncher.ui.theme.*
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs

private data class DayNightInput(val canHeadlightsOn: Boolean?, val coarseLat: Double, val coarseLon: Double)

internal fun applyRadioCustomLabelEdit(current: Map<Int, String>, freqTenths: Int, rawLabel: String?): Map<Int, String> {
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
            updated.remove(updated.keys.firstOrNull() ?: break)
        }
        updated[freqTenths] = clean
    }
    return updated
}

internal fun isRightEdgeDrawerStart(startX: Float, containerWidthPx: Float, edgeZonePx: Float): Boolean {
    if (!startX.isFinite() || !containerWidthPx.isFinite() || !edgeZonePx.isFinite()) return false
    if (containerWidthPx <= 0f || edgeZonePx <= 0f || edgeZonePx > containerWidthPx) return false
    return startX >= (containerWidthPx - edgeZonePx)
}

internal fun shouldInterceptRightEdgeDrawerDrag(
    startX: Float, containerWidthPx: Float, totalDx: Float, totalDy: Float,
    edgeZonePx: Float, edgeInterceptSlopPx: Float
): Boolean = isRightEdgeDrawerStart(startX, containerWidthPx, edgeZonePx) &&
    DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
        startX, containerWidthPx, totalDx, totalDy, edgeZonePx, edgeInterceptSlopPx, Float.MAX_VALUE, childConsumed = true
    )

internal fun sanitizeTouchSlopPx(rawTouchSlop: Float): Float =
    if (rawTouchSlop.isFinite()) rawTouchSlop.coerceAtLeast(1f) else 8f

internal fun computeEdgeInterceptSlopPx(rawTouchSlop: Float): Float =
    (sanitizeTouchSlopPx(rawTouchSlop) * 0.6f).coerceAtLeast(1f)

/**
 * Pure gesture state machine for right-edge App Drawer opening: guards non-positive touchSlop and
 * continues draining/consuming post-trigger Move/Up events so no stray Up reaches overlays or cards.
 */
internal class RightEdgeDrawerGestureMachine(
    private val startX: Float,
    private val startY: Float,
    private val containerWidthPx: Float,
    private val edgeZonePx: Float,
    private val edgeThresholdPx: Float,
    private val bodyThresholdPx: Float,
    rawTouchSlopPx: Float
) {
    data class StepResult(val shouldConsume: Boolean, val triggeredDrawer: Boolean, val shouldBreak: Boolean)

    private val safeTouchSlop = sanitizeTouchSlopPx(rawTouchSlopPx)
    private val edgeInterceptSlop = computeEdgeInterceptSlopPx(rawTouchSlopPx)
    val isRightEdge: Boolean = isRightEdgeDrawerStart(startX, containerWidthPx, edgeZonePx)
    private var childConsumed = false
    private var edgeIntercepted = false
    var drainingAfterTrigger: Boolean = false
        private set

    fun onPointerEvent(x: Float, y: Float, pressed: Boolean, activePointerCount: Int, childConsumedNow: Boolean): StepResult {
        if (drainingAfterTrigger) return StepResult(shouldConsume = true, triggeredDrawer = false, shouldBreak = !pressed)
        if (activePointerCount > 1 || !pressed) return StepResult(false, false, true)
        val dx = x - startX
        val dy = y - startY
        var consume = false
        if (isRightEdge) {
            if (!edgeIntercepted && abs(dy) >= safeTouchSlop && abs(dy) >= abs(dx)) return StepResult(false, false, true)
            if (!edgeIntercepted && shouldInterceptRightEdgeDrawerDrag(startX, containerWidthPx, dx, dy, edgeZonePx, edgeInterceptSlop)) {
                edgeIntercepted = true
            }
            if (edgeIntercepted) consume = true
        } else if (childConsumedNow) {
            childConsumed = true
        }
        if (DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX, containerWidthPx, dx, dy, edgeZonePx, edgeThresholdPx, bodyThresholdPx, childConsumed
            )
        ) {
            drainingAfterTrigger = true
            return StepResult(shouldConsume = true, triggeredDrawer = true, shouldBreak = false)
        }
        return StepResult(shouldConsume = consume, triggeredDrawer = false, shouldBreak = false)
    }
}

/**
 * Resolves genuinely uninstalled pinned packages in one deduplicated pass while preserving QuickApp
 * fallback aliases (including extended ZLink/CarLink packages) without redundant PM IPCs.
 */
internal fun findDeadPinnedPackages(
    pinned: List<String>,
    installedPackages: Set<String>,
    isInstalledEnabled: (String) -> Boolean
): List<String> {
    if (pinned.isEmpty()) return emptyList()
    val probeCache = HashMap<String, Boolean>()
    val seen = HashSet<String>(pinned.size)
    val dead = ArrayList<String>()
    for (pkg in pinned) {
        if (!seen.add(pkg) || pkg in installedPackages) continue
        val candidates = QuickApp.forPackage(pkg)?.candidates
        if (candidates != null) {
            if (candidates.any { it in installedPackages } ||
                candidates.any { c -> probeCache.getOrPut(c) { isInstalledEnabled(c) } }
            ) continue
            dead.add(pkg)
        } else if (!probeCache.getOrPut(pkg) { isInstalledEnabled(pkg) }) {
            dead.add(pkg)
        }
    }
    return dead
}

/**
 * Central Drive-Lock policy (HW-001) blocking edit mode, widget/pin pickers, layout mutations, and
 * text/keypad entry while moving, while keeping map, media, radio, day/night, and navigation responsive.
 */
internal object DriveLockPolicy {
    const val NOTICE_RU: String = "Только на стоянке • Редактирование недоступно в движении"

    fun isDashboardActionBlocked(action: DashboardAction, driveLockActive: Boolean, isCurrentlyEditing: Boolean = false): Boolean {
        if (!driveLockActive) return false
        return when (action) {
            DashboardAction.ToggleEditMode -> !isCurrentlyEditing
            is DashboardAction.EditLayout, DashboardAction.OpenPinPicker, is DashboardAction.OpenWidgetPicker,
            DashboardAction.PickAppWidget, DashboardAction.ReplaceAppWidget, DashboardAction.ClearAppWidget -> true
            else -> false
        }
    }

    fun isCustomizerActionBlocked(action: CustomizerAction, driveLockActive: Boolean, isCurrentlyEditing: Boolean = false): Boolean {
        if (!driveLockActive) return false
        return when (action) {
            CustomizerAction.ToggleEditMode -> !isCurrentlyEditing
            is CustomizerAction.EditLayout, CustomizerAction.PickAppWidget, CustomizerAction.ClearAppWidget -> true
            is CustomizerAction.System -> when (action.action) {
                is SystemTabAction.SetVehicleName, is SystemTabAction.SetExactOdometerKm,
                is SystemTabAction.AdjustOdometerKm, is SystemTabAction.SetMaintenanceDoneKm,
                is SystemTabAction.AdjustServiceDoneKm, is SystemTabAction.SetMaintenanceIntervalKm,
                is SystemTabAction.SetServiceIntervalHours, is SystemTabAction.SetOsagoExpiryEpochDay,
                is SystemTabAction.SetRadioCustomLabel -> true
                else -> false
            }
            else -> false
        }
    }

    fun isSavedPlacesMutationBlocked(driveLockActive: Boolean): Boolean = driveLockActive
    fun isPinToggleBlocked(driveLockActive: Boolean): Boolean = driveLockActive
    fun isTextOrKeypadInputAllowed(driveLockActive: Boolean): Boolean = !driveLockActive
    fun shouldCloseCustomizerOnEditModeToggle(driveLockActive: Boolean, isCurrentlyEditing: Boolean): Boolean =
        !isCustomizerActionBlocked(CustomizerAction.ToggleEditMode, driveLockActive, isCurrentlyEditing)

    fun resolveCustomizerInitialTab(requestedTab: Int, driveLockActive: Boolean): Int =
        if (driveLockActive && requestedTab == 1) 0 else requestedTab.coerceIn(0, 2)
}

private fun resolveDayNightAt(overrideMode: ThemeOverrideMode, input: DayNightInput, nowMs: Long = System.currentTimeMillis()): DayNightDecision {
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
    onOpenNotifAccess: () -> Unit,
    onNightHighwayActiveChanged: (Boolean) -> Unit = {},
    onRequestBluetoothConnect: () -> Unit = {}
) {
    val prefs by app.prefsStore.state.collectAsStateWithLifecycle()
    val pinnedPackagesFlow = remember(app) { app.prefsStore.state.map { it.pinnedPackages }.distinctUntilChanged() }

    LaunchedEffect(app, pinnedPackagesFlow) {
        combine(app.appCatalog.loadedOnce, app.appCatalog.apps, pinnedPackagesFlow) { loaded, apps, pinned ->
            Triple(loaded, apps, pinned)
        }.collectLatest { (loaded, apps, pinned) ->
            if (!loaded || apps.isEmpty() || pinned.isEmpty()) return@collectLatest
            val installedSet = apps.mapTo(HashSet(apps.size)) { it.packageName }
            val deadPackages = withContext(Dispatchers.IO) {
                findDeadPinnedPackages(pinned, installedSet, app.appCatalog::isPackageInstalledEnabled)
            }
            if (deadPackages.isNotEmpty()) app.pruneDeadPinnedPackages(deadPackages)
        }
    }

    LaunchedEffect(prefs.pinnedPackages) { app.appCatalog.updatePinnedSet(prefs.pinnedPackages) }

    val needsAppWidgetHost = remember(prefs.appWidgetId, prefs.skin, prefs.slotsBySkin) {
        prefs.appWidgetId != -1 || prefs.slotsForCurrentSkin().any { it.type == WidgetType.THIRD_PARTY_WIDGET && it.visible }
    }
    LaunchedEffect(needsAppWidgetHost) { if (needsAppWidgetHost) onEnsureAppWidgetHost() }

    val dayNightInputFlow = remember(app) {
        app.telemetryHub.state.map { t ->
            DayNightInput(t.canHeadlightsOn, kotlin.math.round(t.lat * 10.0) / 10.0, kotlin.math.round(t.lon * 10.0) / 10.0)
        }.distinctUntilChanged()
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

    val driveLockFlow = remember(app) { app.safetyCoPilot.state.map { it.driveLockActive }.distinctUntilChanged() }
    val initialDriveLock = remember(app) { readInitialSlice(app.safetyCoPilot.state) { it.driveLockActive } }
    val driveLockActive by driveLockFlow.collectAsStateWithLifecycle(initialValue = initialDriveLock)

    var drawerOpen by remember { mutableStateOf(false) }
    var customizerOpen by remember { mutableStateOf(false) }
    var customizerInitialTab by remember { mutableIntStateOf(0) }
    var pinPickerOpen by remember { mutableStateOf(false) }
    var nightHighwayOpen by remember { mutableStateOf(false) }
    var savedPlacesOpen by remember { mutableStateOf(false) }
    var widgetPickerTarget by remember { mutableStateOf<WidgetPickerTarget?>(null) }
    var editMode by remember { mutableStateOf(false) }
    var driveLockNoticeToken by remember { mutableIntStateOf(0) }
    var showDriveLockNotice by remember { mutableStateOf(false) }

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val currentDriveLock by rememberUpdatedState(driveLockActive)
    val currentEditMode by rememberUpdatedState(editMode)
    val latestOnNightHighwayChanged by rememberUpdatedState(onNightHighwayActiveChanged)
    val latestOnRequestBt by rememberUpdatedState(onRequestBluetoothConnect)

    val notifyDriveLockBlocked: () -> Unit = remember(focusManager, keyboardController) {
        {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            driveLockNoticeToken += 1
        }
    }

    LaunchedEffect(driveLockNoticeToken) {
        if (driveLockNoticeToken > 0) {
            showDriveLockNotice = true
            delay(2_400L)
            showDriveLockNotice = false
        }
    }

    LaunchedEffect(driveLockActive) {
        if (driveLockActive) {
            editMode = false
            widgetPickerTarget = null
            pinPickerOpen = false
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
    if (editMode) {
        DriveLockAutoExitLeaf(safetyFlow = app.safetyCoPilot.state) { editMode = false }
    }

    LaunchedEffect(nightHighwayOpen) { latestOnNightHighwayChanged(nightHighwayOpen) }
    DisposableEffect(Unit) { onDispose { latestOnNightHighwayChanged(false) } }

    val obdPromptToken by app.obdPermissionPromptToken.collectAsStateWithLifecycle()
    LaunchedEffect(obdPromptToken) { if (app.consumeObdPermissionPrompt(obdPromptToken)) latestOnRequestBt() }

    LaunchedEffect(prefs.skin, prefs.slotsBySkin, prefs.widgetPrefs, prefs.obdLiveEnabled, prefs.safetyAlerts, nightHighwayOpen) {
        if (prefs.obdLiveEnabled) app.syncObdPollingDemand(includeNightHighway = nightHighwayOpen)
    }

    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(Unit) {
        app.peekColdBootAutoLaunch() ?: return@LaunchedEffect
        delay(2_500L)
        val isForeground = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val hasBlockingUi = drawerOpen || customizerOpen || pinPickerOpen ||
            nightHighwayOpen || savedPlacesOpen || widgetPickerTarget != null || editMode
        app.consumeColdBootAutoLaunch(isForeground = isForeground, hasBlockingUi = hasBlockingUi)?.let {
            app.launchQuickApp(it)
        }
    }

    LaunchedEffect(homePressToken) {
        if (homePressToken > 0) {
            app.disarmColdBootAutoLaunch()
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
        app.clockTickFlow.map { tick -> resolveDayNightAt(prefs.themeOverride, dayNightInput, tick.minuteEpoch * 60_000L) }.distinctUntilChanged()
    }
    val initialDayNight = remember(app, prefs.themeOverride, dayNightInput) {
        resolveDayNightAt(prefs.themeOverride, dayNightInput, readInitialSlice(app.clockTickFlow) { it.minuteEpoch } * 60_000L)
    }
    val dayNight by dayNightFlow.collectAsStateWithLifecycle(initialValue = initialDayNight)

    LaunchedEffect(prefs.autoBrightness, dayNight.isNight, canWriteSystemBrightness, resumeToken) {
        onApplyBrightness(prefs.autoBrightness, dayNight.isNight)
    }

    val pinnedAppsFlow = remember(app, pinnedPackagesFlow) {
        combine(pinnedPackagesFlow, app.appCatalog.apps) { pinnedPkgs, apps ->
            val byPkg = apps.associateBy { it.packageName }
            pinnedPkgs.map { pkg ->
                byPkg[pkg] ?: InstalledApp(pkg, QuickApp.friendlyFallbackLabel(pkg))
            }
        }.distinctUntilChanged()
    }
    val initialPinnedApps = remember(app) {
        val byPkg = readInitialState(app.appCatalog.apps).associateBy { it.packageName }
        readInitialSlice(app.prefsStore.state) { it.pinnedPackages }.map { pkg ->
            byPkg[pkg] ?: InstalledApp(pkg, QuickApp.friendlyFallbackLabel(pkg))
        }
    }
    val pinnedApps by pinnedAppsFlow.collectAsStateWithLifecycle(initialValue = initialPinnedApps)
    val currentIsNight by rememberUpdatedState(dayNight.isNight)

    val routeToHomeOrOpen: () -> Unit = remember(app) {
        {
            val homeGeoUri = resolveHomePlaceGeoUri(readInitialSlice(app.prefsStore.state) { it.savedPlaces })
            if (homeGeoUri != null) {
                val t = readInitialState(app.telemetryHub.state)
                app.routeRepository.ingestSharedTarget(homeGeoUri, t.lat, t.lon)
            } else {
                savedPlacesOpen = true
            }
        }
    }

    val onDashboardAction: (DashboardAction) -> Unit = remember(
        app, onPickAppWidget, onReplaceAppWidget, onClearAppWidget, onOrphanedAppWidget, notifyDriveLockBlocked
    ) {
        { action ->
            app.disarmColdBootAutoLaunch()
            if (DriveLockPolicy.isDashboardActionBlocked(action, currentDriveLock, currentEditMode)) {
                notifyDriveLockBlocked()
            } else when (action) {
                DashboardAction.PrevTrack -> app.navMediaHub.previousTrack()
                DashboardAction.PlayPause -> app.navMediaHub.playPause()
                DashboardAction.NextTrack -> app.navMediaHub.nextTrack()
                is DashboardAction.OpenQuickApp -> app.launchQuickApp(action.app)
                is DashboardAction.LaunchPackage -> app.launchPackage(action.packageName)
                is DashboardAction.RadioStep -> app.radioController.stepFrequency(action.delta)
                is DashboardAction.RadioSeek -> if (action.forward) app.radioController.seekUp() else app.radioController.seekDown()
                is DashboardAction.RadioPresetSelect -> app.radioController.setFrequencyTenths(action.freqTenths)
                is DashboardAction.RadioPresetSave -> app.radioController.saveCurrentFreqToPreset(action.slotIndex)
                DashboardAction.RadioTogglePlay -> app.radioController.togglePlayMute()
                is DashboardAction.ManualZoom -> app.telemetryHub.onManualZoom(action.zoom, SystemClock.elapsedRealtime())
                DashboardAction.ClearRoute -> app.clearActiveRoute()
                DashboardAction.OpenActiveRouteInYandex -> { app.openActiveRouteInYandex() }
                DashboardAction.RefreshWeather -> app.forceRefreshWeather()
                DashboardAction.ResetTrip -> app.telemetryHub.resetTrip(SystemClock.elapsedRealtime())
                DashboardAction.ToggleTripLeg -> { app.telemetryHub.toggleTripLeg() }
                DashboardAction.UndoResetTrip -> { app.telemetryHub.undoLastResetTrip(SystemClock.elapsedRealtime()) }
                DashboardAction.CycleTripMode -> app.prefsStore.updatePrefs { it.copy(tripCardMode = it.tripCardMode.next()) }
                is DashboardAction.SelectTripMode -> app.prefsStore.updatePrefs { it.copy(tripCardMode = action.mode) }
                DashboardAction.MarkOilChanged -> app.markMaintenanceDone(MaintenanceItemKind.OIL)
                is DashboardAction.UndoMarkOilChanged -> app.restoreMaintenanceConfig(action.previousConfig)
                DashboardAction.EnableObdLive -> app.setObdLiveEnabled(true)
                DashboardAction.ToggleDayNight -> {
                    val nextMode = if (currentIsNight) ThemeOverrideMode.DAY else ThemeOverrideMode.NIGHT
                    app.prefsStore.updatePrefs { it.copy(themeOverride = nextMode) }
                }
                DashboardAction.ResetDayNightAuto -> app.prefsStore.updatePrefs { it.copy(themeOverride = ThemeOverrideMode.AUTO) }
                DashboardAction.CycleSpeedLimit -> app.prefsStore.updatePrefs { it.copy(speedLimitPreset = it.speedLimitPreset.next()) }
                DashboardAction.EnterNightHighway -> nightHighwayOpen = true
                DashboardAction.OpenDrawer -> {
                    if (readInitialState(app.appCatalog.apps).isEmpty()) app.appCatalog.reloadApps()
                    drawerOpen = true
                }
                is DashboardAction.OpenCustomizer -> {
                    customizerInitialTab = DriveLockPolicy.resolveCustomizerInitialTab(action.initialTab, currentDriveLock)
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
                    QuickActionKind.REFRESH_WEATHER -> app.forceRefreshWeather()
                    QuickActionKind.SAVED_PLACES -> savedPlacesOpen = true
                    QuickActionKind.ROUTE_HOME -> routeToHomeOrOpen()
                }
            }
        }
    }

    val onTogglePin: (String) -> Unit = remember(app, notifyDriveLockBlocked) {
        { pkg -> if (DriveLockPolicy.isPinToggleBlocked(currentDriveLock)) notifyDriveLockBlocked() else app.prefsStore.editPinnedPackage(pkg) }
    }
    val dashboardActive = !drawerOpen && !customizerOpen && !pinPickerOpen &&
        !nightHighwayOpen && !savedPlacesOpen && widgetPickerTarget == null
    val density = LocalDensity.current
    val currentHaptic by rememberUpdatedState(LocalHapticFeedback.current)
    val currentOnDashboardAction by rememberUpdatedState(onDashboardAction)
    val currentSwipeEnabled by rememberUpdatedState(dashboardActive && !editMode)
    val edgeZonePx = with(density) { 22.dp.toPx() }
    val edgeThresholdPx = with(density) { 52.dp.toPx() }
    val bodyThresholdPx = with(density) { 72.dp.toPx() }
    val swipeOpenModifier = Modifier.pointerInput(edgeZonePx, edgeThresholdPx, bodyThresholdPx) {
        val rawTouchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!currentSwipeEnabled) return@awaitEachGesture
            val pointerId = down.id
            val machine = RightEdgeDrawerGestureMachine(
                startX = down.position.x, startY = down.position.y,
                containerWidthPx = size.width.toFloat(), edgeZonePx = edgeZonePx,
                edgeThresholdPx = edgeThresholdPx, bodyThresholdPx = bodyThresholdPx,
                rawTouchSlopPx = rawTouchSlop
            )
            while (true) {
                val pass = if (machine.isRightEdge || machine.drainingAfterTrigger) PointerEventPass.Initial else PointerEventPass.Final
                val event = awaitPointerEvent(pass)
                val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                val step = machine.onPointerEvent(
                    x = change.position.x, y = change.position.y, pressed = change.pressed,
                    activePointerCount = event.changes.count { it.pressed }, childConsumedNow = change.isConsumed
                )
                if (step.shouldConsume) change.consume()
                if (step.triggeredDrawer) {
                    currentHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    currentOnDashboardAction(DashboardAction.OpenDrawer)
                }
                if (step.shouldBreak) break
            }
        }
    }

    CompositionLocalProvider(LocalClockTickFlow provides app.clockTickFlow) {
        LacettiTheme(
            isNight = dayNight.isNight, wallpaperEnabled = prefs.wallpaperEnabled,
            accentHue = prefs.accentHue, textTintMode = prefs.textTintMode, textHue = prefs.textHue
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                AuroraBackdrop()
                Box(modifier = Modifier.fillMaxSize().then(swipeOpenModifier)) {
                    CompositionLocalProvider(LocalDashboardActive provides dashboardActive) {
                        DashboardSkinHost(app, prefs, dayNight, pinnedApps, editMode, onDashboardAction, appWidgetHost, appWidgetManager)
                    }
                }
                if (drawerOpen) {
                    AppDrawerHost(app, prefs.pinnedPackages, onTogglePin) { drawerOpen = false }
                }
                if (pinPickerOpen) {
                    PinAppPickerHost(app, prefs.pinnedPackages, onTogglePin) { pinPickerOpen = false }
                }
                if (customizerOpen) {
                    CustomizerHost(
                        app = app, prefs = prefs, dayNight = dayNight, editMode = editMode,
                        driveLockActive = driveLockActive, canWriteSystemBrightness = canWriteSystemBrightness,
                        initialTab = customizerInitialTab, onToggleEditMode = { editMode = !editMode },
                        onPickAppWidget = onPickAppWidget, onClearAppWidget = onClearAppWidget,
                        onOpenNotifAccess = onOpenNotifAccess, onOpenWriteSettings = onOpenWriteSettings,
                        onOpenWidgetPicker = { target ->
                            if (currentDriveLock) notifyDriveLockBlocked() else widgetPickerTarget = target
                        },
                        onDriveLockBlocked = notifyDriveLockBlocked,
                        onClose = { customizerOpen = false }
                    )
                }
                if (nightHighwayOpen) {
                    NightHighwayOverlay(
                        telemetryFlow = app.telemetryHub.state, navFlow = app.navMediaHub.nav,
                        obdFlow = app.obdBleManager.state, weatherFlow = app.weatherRepository.weather,
                        speedLimitPreset = prefs.speedLimitPreset, speedSource = prefs.widgetPrefs.speedSource,
                        navManeuverBitmapFlow = app.navMediaHub.navManeuverBitmap,
                        onOpenYandexMaps = { nightHighwayOpen = false; app.openActiveRouteInYandex() },
                        onOpenCarScanner = { nightHighwayOpen = false; app.launchQuickApp(QuickApp.CAR_SCANNER) },
                        onExit = { nightHighwayOpen = false }
                    )
                }
                if (savedPlacesOpen) {
                    SavedPlacesOverlay(
                        places = prefs.savedPlaces, telemetryFlow = app.telemetryHub.state, routeFlow = app.routeRepository.activeRoute,
                        driveLockActive = driveLockActive, onDriveLockBlocked = notifyDriveLockBlocked,
                        onRestorePlaces = { restored -> app.prefsStore.updatePrefs { it.copy(savedPlaces = restored) } },
                        onSavePlace = { label, lat, lon, icon ->
                            if (DriveLockPolicy.isSavedPlacesMutationBlocked(currentDriveLock)) {
                                notifyDriveLockBlocked()
                            } else {
                                val place = SavedPlace("p_${SystemClock.elapsedRealtimeNanos().toString(36)}", label, lat, lon, icon)
                                app.prefsStore.updatePrefs { it.copy(savedPlaces = SavedPlacesCatalog.upsert(it.savedPlaces, place)) }
                            }
                        },
                        onRemovePlace = { id ->
                            if (DriveLockPolicy.isSavedPlacesMutationBlocked(currentDriveLock)) {
                                notifyDriveLockBlocked()
                            } else {
                                app.prefsStore.updatePrefs { it.copy(savedPlaces = SavedPlacesCatalog.remove(it.savedPlaces, id)) }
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
                widgetPickerTarget?.let { activePicker ->
                    WidgetSlotPickerOverlay(
                        target = activePicker, widgetPrefs = prefs.widgetPrefs,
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
                    onOpenCarScanner = { nightHighwayOpen = false; app.launchQuickApp(QuickApp.CAR_SCANNER) },
                    onDismissCriticalAlert = { app.safetyCoPilot.dismissCriticalAlert() },
                    onDismissWarmupToast = { app.safetyCoPilot.dismissWarmupToast() },
                    onSnoozeFatigue = { app.safetyCoPilot.snoozeFatigueReminder() },
                    onDismissFatigue = { app.safetyCoPilot.dismissFatigueReminder() },
                    modifier = Modifier.matchParentSize(),
                    preferBottomWarmupToast = nightHighwayOpen
                )
                if (showDriveLockNotice) {
                    val pal = LocalLacettiPalette.current
                    val pillShape = RoundedCornerShape(14.dp)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = NAVBAR_SAFE_BOTTOM_DP + 14.dp, start = 16.dp, end = 16.dp)
                            .background(pal.cardElevated, pillShape)
                            .border(1.5.dp, pal.warning, pillShape)
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        BasicText(
                            text = DriveLockPolicy.NOTICE_RU,
                            style = TextStyle(color = pal.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardSkinHost(
    app: LacettiApp, prefs: LauncherPrefs, dayNight: DayNightDecision, pinnedApps: List<InstalledApp>,
    editMode: Boolean, onAction: (DashboardAction) -> Unit, appWidgetHost: AppWidgetHost?, appWidgetManager: AppWidgetManager?
) {
    val dashState = remember(prefs, dayNight, pinnedApps, editMode, app) {
        DashboardState(
            prefs = prefs, telemetryFlow = app.telemetryHub.state, mediaFlow = app.navMediaHub.media,
            radioFlow = app.radioController.state, weatherFlow = app.weatherRepository.weather,
            navFlow = app.navMediaHub.nav, obdFlow = app.obdBleManager.state, appCatalog = app.appCatalog,
            dayNight = dayNight, pinnedApps = pinnedApps, editMode = editMode, routeFlow = app.routeRepository.activeRoute,
            navManeuverBitmapFlow = app.navMediaHub.navManeuverBitmap, safetyFlow = app.safetyCoPilot.state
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
    app: LacettiApp, prefs: LauncherPrefs, dayNight: DayNightDecision, editMode: Boolean, driveLockActive: Boolean,
    canWriteSystemBrightness: Boolean, initialTab: Int, onToggleEditMode: () -> Unit, onPickAppWidget: () -> Unit,
    onClearAppWidget: () -> Unit, onOpenNotifAccess: () -> Unit, onOpenWriteSettings: () -> Unit,
    onOpenWidgetPicker: (WidgetPickerTarget) -> Unit, onDriveLockBlocked: () -> Unit, onClose: () -> Unit
) {
    val latestDriveLock by rememberUpdatedState(driveLockActive)
    val latestEditMode by rememberUpdatedState(editMode)
    val latestBlocked by rememberUpdatedState(onDriveLockBlocked)
    val onCustomizerAction: (CustomizerAction) -> Unit = remember(
        app, onToggleEditMode, onPickAppWidget, onClearAppWidget, onOpenNotifAccess, onOpenWriteSettings
    ) {
        { action ->
            if (DriveLockPolicy.isCustomizerActionBlocked(action, latestDriveLock, latestEditMode)) {
                latestBlocked()
            } else when (action) {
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
                    is SystemTabAction.SetServiceIntervalHours -> app.prefsStore.updatePrefs {
                        it.copy(maintenanceConfig = it.maintenanceConfig.copy(serviceIntervalHours = sys.hours))
                    }
                    is SystemTabAction.AdjustOdometerKm -> app.calibrateOdometerKm(sys.deltaKm, isDelta = true)
                    is SystemTabAction.SetExactOdometerKm -> app.calibrateOdometerKm(sys.km, isDelta = false)
                    is SystemTabAction.AdjustServiceDoneKm -> app.calibrateServiceDoneKm(sys.deltaKm, isDelta = true, kind = MaintenanceItemKind.OIL)
                    is SystemTabAction.MarkMaintenanceDone -> app.markMaintenanceDone(sys.kind)
                    is SystemTabAction.RestoreMaintenanceConfig -> app.restoreMaintenanceConfig(sys.previousConfig)
                    is SystemTabAction.SetMaintenanceIntervalKm -> app.prefsStore.updatePrefs { cur ->
                        cur.copy(maintenanceConfig = ServiceSchedule.withItemIntervalKm(cur.maintenanceConfig, sys.kind, sys.km))
                    }
                    is SystemTabAction.SetMaintenanceDoneKm -> app.calibrateServiceDoneKm(sys.km, isDelta = false, kind = sys.kind)
                    is SystemTabAction.SetOsagoExpiryEpochDay -> app.prefsStore.updatePrefs {
                        it.copy(maintenanceConfig = it.maintenanceConfig.copy(osagoExpiryEpochDay = sys.epochDay))
                    }
                    is SystemTabAction.SelectSpeedLimit -> app.prefsStore.updatePrefs { it.copy(speedLimitPreset = sys.preset) }
                    is SystemTabAction.SelectAutoLaunch -> app.prefsStore.updatePrefs { it.copy(autoLaunchTarget = sys.target) }
                    is SystemTabAction.ToggleObdLive -> app.setObdLiveEnabled(sys.enabled)
                    SystemTabAction.RequestObdBluetoothPermission -> app.requestObdBluetoothPermission()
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
        prefs = prefs, dayNight = dayNight, editMode = editMode, telemetryFlow = app.telemetryHub.state,
        mediaFlow = app.navMediaHub.media, radioFlow = app.radioController.state, obdFlow = app.obdBleManager.state,
        tileStatusFlow = app.tileRepository.status, canWriteSystemBrightness = canWriteSystemBrightness,
        onAction = onCustomizerAction, onRunBackup = { op -> app.runSettingsBackup(op) },
        onClose = onClose, initialTab = initialTab, onOpenWidgetPicker = onOpenWidgetPicker,
        driveLockActive = driveLockActive, obdPermissionDeniedFlow = app.obdPermissionDenied, onDriveLockBlocked = latestBlocked
    )
}

@Composable
private fun AppDrawerHost(app: LacettiApp, pinnedPackages: List<String>, onTogglePin: (String) -> Unit, onClose: () -> Unit) {
    val installedApps by app.appCatalog.apps.collectAsStateWithLifecycle()
    val catalogLoadedOnce by app.appCatalog.loadedOnce.collectAsStateWithLifecycle()
    AppDrawerOverlay(installedApps, pinnedPackages, app.appCatalog, { pkg -> app.launchPackage(pkg) }, onTogglePin, onClose, catalogLoadedOnce)
}

@Composable
private fun PinAppPickerHost(app: LacettiApp, pinnedPackages: List<String>, onTogglePin: (String) -> Unit, onClose: () -> Unit) {
    val installedApps by app.appCatalog.apps.collectAsStateWithLifecycle()
    val catalogLoadedOnce by app.appCatalog.loadedOnce.collectAsStateWithLifecycle()
    PinAppPickerOverlay(installedApps, pinnedPackages, onTogglePin, onClose, loadedOnce = catalogLoadedOnce)
}
