package tools.hulauncher

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import tools.hulauncher.automotive.FuelEconomyEstimator
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.*
import tools.hulauncher.ui.components.*
import tools.hulauncher.ui.map.NativeMapView
import tools.hulauncher.ui.screens.*
import tools.hulauncher.ui.sheets.CockpitNoticePillLeaf
import tools.hulauncher.ui.sheets.DriveLockNoticePill
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.sheets.resolveBottomNoticePaddingDp
import tools.hulauncher.ui.theme.*
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs

private data class DayNightInput(val canHeadlightsOn: Boolean?, val coarseLat: Double, val coarseLon: Double)

internal fun applyRadioCustomLabelEdit(current: Map<Int, String>, freqTenths: Int, rawLabel: String?): Map<Int, String> =
    CockpitSessionFacade.sanitizeAndApplyRadioLabel(current, freqTenths, rawLabel)

internal fun resolveMusicLaunchFallback(launched: Boolean): Tier2SheetKind? =
    if (launched) null else Tier2SheetKind.AUDIO_AND_APPS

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

private fun resolveDayNightAt(overrideMode: ThemeOverrideMode, input: DayNightInput, nowMs: Long = System.currentTimeMillis()): DayNightDecision {
    val instant = Instant.ofEpochMilli(nowMs)
    val utc = instant.atZone(ZoneOffset.UTC)
    val local = instant.atZone(ZoneId.systemDefault())
    return DayNightController.resolve(
        overrideMode, input.canHeadlightsOn, input.coarseLat, input.coarseLon,
        utc.dayOfYear, utc.hour + utc.minute / 60.0, local.hour
    )
}

@OptIn(ExperimentalComposeUiApi::class)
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
    val prefs by app.cockpit.prefsState.collectAsStateWithLifecycle()
    val overlayHandle = remember(app) { LacettiRootBridge.createOverlayHandle(app) }
    val tripResetCoordinator = remember(app) { RootTripResetCoordinator() }
    val pinnedPackagesFlow = remember(app) { app.cockpit.prefsState.map { it.pinnedPackages }.distinctUntilChanged() }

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
        prefs.appWidgetId > 0 || prefs.slotsForCurrentSkin().any { it.type == WidgetType.THIRD_PARTY_WIDGET && it.visible }
    }
    LaunchedEffect(needsAppWidgetHost) { if (needsAppWidgetHost) onEnsureAppWidgetHost() }

    val dayNightInputFlow = remember(app) {
        app.telemetryHub.state.map { t ->
            DayNightInput(t.canHeadlightsOn, kotlin.math.round(t.lat * 10.0) / 10.0, kotlin.math.round(t.lon * 10.0) / 10.0)
        }.distinctUntilChanged()
    }
    val initialDayNightInput = remember(app) {
        val bg = app.cockpit.backgroundSnapshot()
        DayNightInput(
            canHeadlightsOn = readInitialSlice(app.telemetryHub.state) { it.canHeadlightsOn },
            coarseLat = kotlin.math.round(bg.lastLat * 10.0) / 10.0,
            coarseLon = kotlin.math.round(bg.lastLon * 10.0) / 10.0
        )
    }
    val dayNightInput by dayNightInputFlow.collectAsStateWithLifecycle(initialValue = initialDayNightInput)

    val driveLockFlow = remember(app) { app.safetyStateFlow.map { it.driveLockActive }.distinctUntilChanged() }
    val initialDriveLock = remember(app) { readInitialSlice(app.safetyStateFlow) { it.driveLockActive } }
    val driveLockActive by driveLockFlow.collectAsStateWithLifecycle(initialValue = initialDriveLock)

    var drawerOpen by remember { mutableStateOf(false) }
    var customizerOpen by remember { mutableStateOf(false) }
    var customizerInitialTab by remember { mutableIntStateOf(0) }
    var pinPickerOpen by remember { mutableStateOf(false) }
    var nightHighwayOpen by remember { mutableStateOf(false) }
    var savedPlacesOpen by remember { mutableStateOf(false) }
    var widgetPickerTarget by remember { mutableStateOf<WidgetPickerTarget?>(null) }
    var activeTier2Sheet by remember { mutableStateOf<Tier2SheetKind?>(null) }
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
            if (DriveLockPolicy.isTier2SheetBlockedWhileDriving(activeTier2Sheet, true)) {
                activeTier2Sheet = null
            }
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
    if (editMode) {
        DriveLockAutoExitLeaf(safetyFlow = app.safetyStateFlow) { editMode = false }
    }

    LaunchedEffect(nightHighwayOpen) { latestOnNightHighwayChanged(nightHighwayOpen) }
    LaunchedEffect(activeTier2Sheet) { app.setFuelEconomySheetOpen(activeTier2Sheet == Tier2SheetKind.OBD_DTC_FUEL) }
    DisposableEffect(Unit) {
        onDispose {
            latestOnNightHighwayChanged(false)
            app.setFuelEconomySheetOpen(false)
        }
    }

    val obdPromptToken by app.obdPermissionPromptToken.collectAsStateWithLifecycle()
    LaunchedEffect(obdPromptToken, driveLockActive) {
        if (!driveLockActive && app.consumeObdPermissionPrompt(obdPromptToken)) latestOnRequestBt()
    }

    LaunchedEffect(prefs.skin, prefs.slotsBySkin, prefs.widgetPrefs, prefs.obdLiveEnabled, prefs.safetyAlerts, nightHighwayOpen, activeTier2Sheet, resumeToken) {
        if (prefs.obdLiveEnabled) {
            app.syncObdPollingDemand(
                includeNightHighway = nightHighwayOpen,
                includeFuelEconomy = activeTier2Sheet == Tier2SheetKind.OBD_DTC_FUEL
            )
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(Unit) {
        app.peekColdBootAutoLaunchRequest() ?: return@LaunchedEffect
        delay(2_500L)
        val isForeground = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val hasBlockingUi = drawerOpen || customizerOpen || pinPickerOpen ||
            nightHighwayOpen || savedPlacesOpen || widgetPickerTarget != null || activeTier2Sheet != null || editMode
        app.consumeColdBootAutoLaunchRequest(isForeground = isForeground, hasBlockingUi = hasBlockingUi)?.let {
            app.launchColdBootRequest(it)
        }
    }

    LaunchedEffect(homePressToken) {
        if (homePressToken > 0) {
            app.disarmColdBootAutoLaunch()
            activeTier2Sheet = null; widgetPickerTarget = null; savedPlacesOpen = false
            nightHighwayOpen = false; pinPickerOpen = false; customizerOpen = false; drawerOpen = false; editMode = false
        }
    }

    BackHandler(enabled = true) {
        when {
            activeTier2Sheet != null -> activeTier2Sheet = null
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
        readInitialSlice(app.cockpit.prefsState) { it.pinnedPackages }.map { pkg ->
            byPkg[pkg] ?: InstalledApp(pkg, QuickApp.friendlyFallbackLabel(pkg))
        }
    }
    val pinnedApps by pinnedAppsFlow.collectAsStateWithLifecycle(initialValue = initialPinnedApps)
    val currentIsNight by rememberUpdatedState(dayNight.isNight)

    val routeToHomeOrOpen: () -> Unit = remember(app) {
        { LacettiRootBridge.executeRouteToHomeOrOpen(app::routeToHomePlace, { savedPlacesOpen = true }, { app.postCockpitNotice(it) }) }
    }
    val launchQuickOrFallback: (QuickApp) -> Unit = remember(app) {
        { target ->
            val ok = app.launchQuickApp(target)
            when (target) {
                QuickApp.CAR_SCANNER -> LacettiRootBridge.resolveCarScannerLaunchFallback(ok, currentDriveLock)?.let { activeTier2Sheet = it }
                QuickApp.YANDEX_MUSIC -> resolveMusicLaunchFallback(ok)?.let { activeTier2Sheet = it }
                else -> Unit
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
                is DashboardAction.OpenQuickApp -> launchQuickOrFallback(action.app)
                is DashboardAction.LaunchPackage -> app.launchPackage(action.packageName)
                is DashboardAction.RadioStep -> app.controlRadio(stepDelta = action.delta)
                is DashboardAction.RadioSeek -> app.controlRadio(seekDir = if (action.forward) 1 else -1)
                is DashboardAction.RadioPresetSelect -> app.controlRadio(presetTenths = action.freqTenths)
                is DashboardAction.RadioPresetSave -> app.controlRadio(saveSlot = action.slotIndex)
                DashboardAction.RadioTogglePlay -> app.controlRadio(togglePlay = true)
                is DashboardAction.ManualZoom -> app.telemetryHub.onManualZoom(action.zoom, SystemClock.elapsedRealtime())
                DashboardAction.ClearRoute -> app.clearActiveRoute()
                DashboardAction.UndoClearRoute -> { app.undoClearedRoute() }
                DashboardAction.OpenActiveRouteInYandex -> { app.openActiveRouteInYandex() }
                DashboardAction.RefreshWeather -> app.forceRefreshWeather()
                DashboardAction.ResetTrip -> {
                    val curTelemetry = readInitialState(app.telemetryHub.state)
                    val curPrefs = readInitialState(app.cockpit.prefsState)
                    val avgFuel = FuelEconomyEstimator.averageManualLPer100Km(readInitialState(app.cockpit.fillupsState))
                        ?: readInitialState(app.obdStateFlow).estimateFuelReading(curTelemetry.speedKmh, curPrefs.fuelCalibration)?.litersPer100Km
                    tripResetCoordinator.resetActiveTripAndRecord(
                        telemetryHub = app.telemetryHub,
                        recordReturningId = { startMs, endMs, distKm, durSec, maxSpd, fuel ->
                            app.cockpit.recordCompletedTripReturningId(startMs, endMs, distKm, durSec, maxSpd, fuel)
                        },
                        nowMonoMs = SystemClock.elapsedRealtime(),
                        nowEpochMs = System.currentTimeMillis(),
                        avgFuelLPer100Km = avgFuel
                    )
                }
                DashboardAction.ToggleTripLeg -> { app.telemetryHub.toggleTripLeg() }
                DashboardAction.UndoResetTrip -> {
                    tripResetCoordinator.undoResetAndRollback(
                        telemetryHub = app.telemetryHub,
                        nowMonoMs = SystemClock.elapsedRealtime(),
                        removeRecordedTrip = app.cockpit::removeTripEntry
                    )
                }
                DashboardAction.CycleTripMode -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.CycleTripMode) }
                is DashboardAction.SelectTripMode -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SelectTripMode(action.mode)) }
                DashboardAction.MarkOilChanged -> app.markMaintenanceDone(MaintenanceItemKind.OIL)
                is DashboardAction.UndoMarkOilChanged -> app.restoreMaintenanceConfig(action.previousConfig)
                DashboardAction.EnableObdLive -> app.setObdLiveEnabled(true)
                DashboardAction.ToggleDayNight -> {
                    val nextMode = if (currentIsNight) ThemeOverrideMode.DAY else ThemeOverrideMode.NIGHT
                    app.cockpit.applyPrefCommand(CockpitPrefCommand.SetThemeOverride(nextMode))
                }
                DashboardAction.ResetDayNightAuto -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetThemeOverride(ThemeOverrideMode.AUTO)) }
                DashboardAction.CycleSpeedLimit -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.CycleSpeedLimit) }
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
                is DashboardAction.EditLayout -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.EditLayout(action.command)) }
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
                DashboardAction.RouteToHomePlace -> routeToHomeOrOpen()
                is DashboardAction.OpenTier2Sheet -> activeTier2Sheet = action.sheet
                DashboardAction.ToggleAudioMute -> {
                    LacettiRootBridge.executeUniversalMute(
                        readInitialState(app.radioStateFlow), readInitialState(app.cockpit.audioVolumeState).isMuted,
                        { fmCb -> app.cockpit.applyTier2Command(CockpitTier2Command.ToggleAudioMute(fmCb)) }
                    ) { app.controlRadio(togglePlay = true) }
                }
                DashboardAction.OpenBluetoothSettings -> { app.openBluetoothSettings() }
                is DashboardAction.ShowCockpitNotice -> app.postCockpitNotice(action.messageRu)
                is DashboardAction.TriggerQuickAction -> when (action.kind) {
                    QuickActionKind.ZLINK -> app.launchQuickApp(QuickApp.ZLINK)
                    QuickActionKind.YANDEX_MAPS -> app.launchQuickApp(QuickApp.YANDEX_MAPS)
                    QuickActionKind.YANDEX_MUSIC -> launchQuickOrFallback(QuickApp.YANDEX_MUSIC)
                    QuickActionKind.BT_AUDIO -> app.launchQuickApp(QuickApp.BLUETOOTH_AUDIO)
                    QuickActionKind.RADIO_FM -> app.launchQuickApp(QuickApp.RADIO)
                    QuickActionKind.CAR_SCANNER -> launchQuickOrFallback(QuickApp.CAR_SCANNER)
                    QuickActionKind.DSP -> app.launchQuickApp(QuickApp.DSP)
                    QuickActionKind.SETTINGS -> { customizerInitialTab = 0; customizerOpen = true }
                    QuickActionKind.NIGHT_HIGHWAY -> nightHighwayOpen = true
                    QuickActionKind.TOGGLE_DAY_NIGHT -> {
                        val nextMode = if (currentIsNight) ThemeOverrideMode.DAY else ThemeOverrideMode.NIGHT
                        app.cockpit.applyPrefCommand(CockpitPrefCommand.SetThemeOverride(nextMode))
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
        { pkg -> if (DriveLockPolicy.isPinToggleBlocked(currentDriveLock)) notifyDriveLockBlocked() else app.cockpit.applyPrefCommand(CockpitPrefCommand.TogglePinned(pkg)) }
    }
    val dashboardActive = !drawerOpen && !customizerOpen && !pinPickerOpen &&
        !nightHighwayOpen && !savedPlacesOpen && widgetPickerTarget == null && activeTier2Sheet == null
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
                val overlayVis = RootOverlayVisibility(
                    drawerOpen = drawerOpen, pinPickerOpen = pinPickerOpen, customizerOpen = customizerOpen,
                    nightHighwayOpen = nightHighwayOpen, savedPlacesOpen = savedPlacesOpen,
                    widgetPickerOpen = widgetPickerTarget != null, tier2SheetOpen = activeTier2Sheet != null
                )
                val modalOcclusionMod = Modifier
                    .focusProperties { canFocus = false; enter = { FocusRequester.Cancel } }
                    .semantics { invisibleToUser() }
                val dashOccluded = LacettiRootBridge.isLayerOccluded(RootOverlayLayer.DASHBOARD, overlayVis)
                Box(modifier = Modifier.fillMaxSize().then(if (dashOccluded) modalOcclusionMod else Modifier).then(swipeOpenModifier)) {
                    CompositionLocalProvider(LocalDashboardActive provides dashboardActive) {
                        DashboardSkinHost(app, prefs, dayNight, pinnedApps, editMode, onDashboardAction, appWidgetHost, appWidgetManager)
                    }
                }
                if (drawerOpen) {
                    val occ = LacettiRootBridge.isLayerOccluded(RootOverlayLayer.APP_DRAWER, overlayVis)
                    Box(modifier = Modifier.fillMaxSize().then(if (occ) modalOcclusionMod else Modifier)) {
                        AppDrawerHost(app, prefs.pinnedPackages, onTogglePin) { drawerOpen = false }
                    }
                }
                if (pinPickerOpen) {
                    val occ = LacettiRootBridge.isLayerOccluded(RootOverlayLayer.PIN_PICKER, overlayVis)
                    Box(modifier = Modifier.fillMaxSize().then(if (occ) modalOcclusionMod else Modifier)) {
                        PinAppPickerHost(app, prefs.pinnedPackages, onTogglePin) { pinPickerOpen = false }
                    }
                }
                if (customizerOpen) {
                    val occ = LacettiRootBridge.isLayerOccluded(RootOverlayLayer.CUSTOMIZER, overlayVis)
                    Box(modifier = Modifier.fillMaxSize().then(if (occ) modalOcclusionMod else Modifier)) {
                        CustomizerHost(
                            app = app, overlayHandle = overlayHandle, prefs = prefs, dayNight = dayNight, editMode = editMode,
                            driveLockActive = driveLockActive, canWriteSystemBrightness = canWriteSystemBrightness,
                            initialTab = customizerInitialTab, onToggleEditMode = { editMode = !editMode },
                            onPickAppWidget = onPickAppWidget, onClearAppWidget = onClearAppWidget,
                            onOpenNotifAccess = onOpenNotifAccess, onOpenWriteSettings = onOpenWriteSettings,
                            onOpenWidgetPicker = { target ->
                                if (currentDriveLock) notifyDriveLockBlocked() else widgetPickerTarget = target
                            },
                            onOpenTier2Sheet = { sheet -> customizerOpen = false; activeTier2Sheet = sheet },
                            onOpenSavedPlaces = { customizerOpen = false; savedPlacesOpen = true },
                            onDriveLockBlocked = notifyDriveLockBlocked,
                            onClose = { customizerOpen = false }
                        )
                    }
                }
                if (nightHighwayOpen) {
                    val occ = LacettiRootBridge.isLayerOccluded(RootOverlayLayer.NIGHT_HIGHWAY, overlayVis)
                    Box(modifier = Modifier.fillMaxSize().then(if (occ) modalOcclusionMod else Modifier)) {
                        NightHighwayOverlay(
                            telemetryFlow = app.telemetryHub.state, navFlow = app.navMediaHub.nav,
                            obdFlow = app.obdStateFlow, weatherFlow = app.weatherFlow,
                            speedLimitPreset = prefs.speedLimitPreset, speedSource = prefs.widgetPrefs.speedSource,
                            navManeuverBitmapFlow = app.navMediaHub.navManeuverBitmap,
                            onOpenYandexMaps = { nightHighwayOpen = false; app.openActiveRouteInYandex() },
                            onOpenCarScanner = { nightHighwayOpen = false; app.launchQuickApp(QuickApp.CAR_SCANNER) },
                            onExit = { nightHighwayOpen = false }
                        )
                    }
                }
                if (savedPlacesOpen) {
                    val occ = LacettiRootBridge.isLayerOccluded(RootOverlayLayer.SAVED_PLACES, overlayVis)
                    Box(modifier = Modifier.fillMaxSize().then(if (occ) modalOcclusionMod else Modifier)) {
                        SavedPlacesOverlay(
                            places = prefs.savedPlaces, telemetryFlow = app.telemetryHub.state, routeFlow = app.activeRouteFlow,
                            driveLockActive = driveLockActive, onDriveLockBlocked = notifyDriveLockBlocked,
                            preferredNavLabel = PreferredAppBindings.resolveNavChipShortLabelRu(prefs.preferredApps.navigationPackage),
                            onRestorePlaces = { restored -> if (DriveLockPolicy.isSavedPlacesMutationBlocked(currentDriveLock)) notifyDriveLockBlocked() else app.restoreSavedPlaces(restored) },
                            onSavePlace = { label, lat, lon, icon -> if (DriveLockPolicy.isSavedPlacesMutationBlocked(currentDriveLock)) notifyDriveLockBlocked() else app.saveSavedPlace(label, lat, lon, icon) },
                            onRemovePlace = { id -> if (DriveLockPolicy.isSavedPlacesMutationBlocked(currentDriveLock)) notifyDriveLockBlocked() else app.removeSavedPlace(id) },
                            onRouteOnMinimap = { place ->
                                app.routeToSavedPlace(place)
                                savedPlacesOpen = false
                            },
                            onOpenInYandex = { place ->
                                savedPlacesOpen = false
                                app.openActiveRouteInYandex(preferExplicitUri = true, destLat = place.lat, destLon = place.lon, destLabel = place.label)
                            },
                            onOpenTripHistory = { savedPlacesOpen = false; activeTier2Sheet = Tier2SheetKind.TRIP_HISTORY },
                            onPostNotice = { msg, isErr -> app.postCockpitNotice(msg, isError = isErr) },
                            onClose = { savedPlacesOpen = false }
                        )
                    }
                }
                widgetPickerTarget?.let { activePicker ->
                    val occ = LacettiRootBridge.isLayerOccluded(RootOverlayLayer.WIDGET_PICKER, overlayVis)
                    Box(modifier = Modifier.fillMaxSize().then(if (occ) modalOcclusionMod else Modifier)) {
                        WidgetSlotPickerOverlay(
                            target = activePicker, widgetPrefs = prefs.widgetPrefs,
                            onUpdateWidgetPrefs = { transform ->
                                if (DriveLockPolicy.isWidgetPrefsMutationBlocked(currentDriveLock)) {
                                    notifyDriveLockBlocked()
                                } else {
                                    app.cockpit.applyPrefCommand(CockpitPrefCommand.UpdateWidgetPrefs(transform))
                                }
                            },
                            onClose = { widgetPickerTarget = null }
                        )
                    }
                }
                activeTier2Sheet?.let { sheet ->
                    Tier2SheetBindingHost(overlayHandle, sheet, prefs, driveLockActive, notifyDriveLockBlocked) { activeTier2Sheet = null }
                }
                EngineAlertBannerLeaf(
                    safetyFlow = app.safetyStateFlow,
                    onOpenCarScanner = { nightHighwayOpen = false; app.launchQuickApp(QuickApp.CAR_SCANNER) },
                    onDismissCriticalAlert = { app.controlSafetyAlert(dismissCritical = true) },
                    onDismissWarmupToast = { app.controlSafetyAlert(dismissWarmup = true) },
                    onSnoozeFatigue = { app.controlSafetyAlert(snoozeFatigue = true) },
                    onDismissFatigue = { app.controlSafetyAlert(dismissFatigue = true) },
                    modifier = Modifier.matchParentSize(), preferBottomWarmupToast = nightHighwayOpen, renderBottomToasts = false
                )
                Column(
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .padding(bottom = resolveBottomNoticePaddingDp(prefs.skin, dashboardActive), start = 16.dp, end = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (nightHighwayOpen) {
                        EngineBottomAlertToastsLeaf(
                            app.safetyStateFlow,
                            { app.controlSafetyAlert(dismissWarmup = true) },
                            { app.controlSafetyAlert(snoozeFatigue = true) },
                            { app.controlSafetyAlert(dismissFatigue = true) }
                        )
                    }
                    CockpitNoticePillLeaf(
                        app.cockpit.notice, { app.cockpit.applyTier2Command(CockpitTier2Command.ClearNotice) },
                        forceDarkSurface = nightHighwayOpen, useOuterBottomPadding = false
                    )
                    if (showDriveLockNotice) DriveLockNoticePill(text = DriveLockPolicy.NOTICE_RU, forceDarkSurface = nightHighwayOpen)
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
            radioFlow = app.radioStateFlow, weatherFlow = app.weatherFlow,
            navFlow = app.navMediaHub.nav, obdFlow = app.obdStateFlow, appCatalog = app.appCatalog,
            dayNight = dayNight, pinnedApps = pinnedApps, editMode = editMode, routeFlow = app.activeRouteFlow,
            navManeuverBitmapFlow = app.navMediaHub.navManeuverBitmap, safetyFlow = app.safetyStateFlow,
            weatherRefreshingFlow = app.weatherRefreshingFlow, audioVolumeFlow = app.cockpit.audioVolumeState
        )
    }
    val latestDash by rememberUpdatedState(dashState)
    val latestAction by rememberUpdatedState(onAction)
    val movableMapContent = remember(app) {
        movableContentOf<Boolean, Modifier> { compactMap, mod ->
            val d = latestDash
            val act = latestAction
            NativeMapView(
                telemetryFlow = d.telemetryFlow, tileRepository = app.tileRepository, navFlow = d.navFlow,
                onManualZoom = { act(DashboardAction.ManualZoom(it)) },
                onOpenYandexMaps = { act(DashboardAction.OpenActiveRouteInYandex) },
                compactMode = compactMap, routeFlow = d.routeFlow, navManeuverBitmapFlow = d.navManeuverBitmapFlow,
                onClearRoute = { act(DashboardAction.ClearRoute) }, onUndoClearRoute = { act(DashboardAction.UndoClearRoute) },
                onOpenYandexRoute = { act(DashboardAction.OpenActiveRouteInYandex) },
                onOpenSavedPlaces = { act(DashboardAction.OpenSavedPlaces) }, onRouteToHomePlace = { act(DashboardAction.RouteToHomePlace) },
                preferredNavLabel = PreferredAppBindings.resolveNavChipShortLabelRu(d.prefs.preferredApps.navigationPackage),
                hasHomePlace = d.prefs.savedPlaces.any { it.icon == SavedPlaceIcon.HOME || it.label.equals("Дом", ignoreCase = true) },
                onOpenHealthDiagnostics = { act(DashboardAction.OpenTier2Sheet(Tier2SheetKind.HEALTH_DIAGNOSTICS)) },
                modifier = mod
            )
        }
    }
    CompositionLocalProvider(LocalMovableMapContent provides movableMapContent) {
        when (prefs.skin) {
            LauncherSkin.AMBIENT_HORIZON -> AmbientHorizonScreen(dashState, onAction, app.tileRepository, appWidgetHost, appWidgetManager)
            LauncherSkin.TEYES_COCKPIT -> TeyesCockpitScreen(dashState, onAction, app.tileRepository, appWidgetHost, appWidgetManager)
            LauncherSkin.NIGHT_DRIVE -> NightDriveScreen(dashState, onAction, app.tileRepository, appWidgetHost, appWidgetManager)
        }
    }
}

@Composable
private fun CustomizerHost(
    app: LacettiApp, overlayHandle: RootOverlayHandle, prefs: LauncherPrefs, dayNight: DayNightDecision, editMode: Boolean, driveLockActive: Boolean,
    canWriteSystemBrightness: Boolean, initialTab: Int, onToggleEditMode: () -> Unit, onPickAppWidget: () -> Unit,
    onClearAppWidget: () -> Unit, onOpenNotifAccess: () -> Unit, onOpenWriteSettings: () -> Unit,
    onOpenWidgetPicker: (WidgetPickerTarget) -> Unit, onOpenTier2Sheet: (Tier2SheetKind) -> Unit,
    onOpenSavedPlaces: () -> Unit, onDriveLockBlocked: () -> Unit, onClose: () -> Unit
) {
    val latestDriveLock by rememberUpdatedState(driveLockActive)
    val latestEditMode by rememberUpdatedState(editMode)
    val latestBlocked by rememberUpdatedState(onDriveLockBlocked)
    val onCustomizerAction: (CustomizerAction) -> Unit = remember(
        overlayHandle, onToggleEditMode, onPickAppWidget, onClearAppWidget, onOpenNotifAccess, onOpenWriteSettings, onOpenTier2Sheet, onOpenSavedPlaces
    ) {
        { action ->
            if (DriveLockPolicy.isCustomizerActionBlocked(action, latestDriveLock, latestEditMode)) {
                latestBlocked()
            } else {
                dispatchCustomizerAction(
                    overlayHandle, action, onToggleEditMode, onPickAppWidget, onClearAppWidget,
                    onOpenNotifAccess, onOpenWriteSettings, onOpenTier2Sheet, onOpenSavedPlaces
                )
            }
        }
    }
    CustomizerOverlay(
        prefs = prefs, dayNight = dayNight, editMode = editMode, telemetryFlow = overlayHandle.telemetryFlow,
        mediaFlow = overlayHandle.mediaFlow, radioFlow = overlayHandle.radioFlow, obdFlow = overlayHandle.obdFlow,
        tileStatusFlow = overlayHandle.tileStatusFlow, canWriteSystemBrightness = canWriteSystemBrightness,
        onAction = onCustomizerAction,
        onRunBackup = { op ->
            if (DriveLockPolicy.isBackupOperationBlocked(latestDriveLock)) {
                latestBlocked(); DriveLockPolicy.NOTICE_RU
            } else app.runSettingsBackup(op)
        },
        onClose = onClose, initialTab = initialTab, onOpenWidgetPicker = onOpenWidgetPicker,
        driveLockActive = driveLockActive, obdPermissionDeniedFlow = app.obdPermissionDenied,
        onDriveLockBlocked = latestBlocked,
        onUndoBackupRestore = {
            if (DriveLockPolicy.isBackupOperationBlocked(latestDriveLock)) {
                latestBlocked(); DriveLockPolicy.NOTICE_RU
            } else app.undoLastBackupRestore()
        },
        onHasPreviousBackup = { app.hasPreviousBackup() },
        onRestorePreviousBackup = {
            if (DriveLockPolicy.isBackupOperationBlocked(latestDriveLock)) {
                latestBlocked(); DriveLockPolicy.NOTICE_RU
            } else app.restorePreviousSettingsBackup()
        },
        backupUndoExpiresAtMonoFlow = overlayHandle.backupUndoExpiresAtMonoFlow,
        remainingBackupUndoMs = overlayHandle::remainingBackupUndoMs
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
