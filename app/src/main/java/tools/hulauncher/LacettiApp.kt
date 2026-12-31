package tools.hulauncher

import android.Manifest
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.profileinstaller.ProfileInstaller
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.math.round
import tools.hulauncher.automotive.*
import tools.hulauncher.data.*
import tools.hulauncher.domain.*
import tools.hulauncher.persistence.*
import tools.hulauncher.service.*

class LacettiApp : Application(), ServiceHost {
    private lateinit var prefsStore: PrefsStore
    internal lateinit var tileRepository: TileRepository private set
    private lateinit var weatherRepository: WeatherRepository
    internal lateinit var appCatalog: AppCatalogRepository private set
    override lateinit var telemetryHub: TelemetryHub private set
    override lateinit var navMediaHub: NavMediaHub private set
    private lateinit var radioController: RadioController
    private lateinit var obdBleManager: ObdBleManager
    private lateinit var softChimePlayer: SoftChimePlayer
    private lateinit var safetyCoPilot: SafetyCoPilotRuntime
    private lateinit var routeRepository: RouteRepository
    private lateinit var tier2Runtime: DriveDeckTier2Runtime
    internal lateinit var cockpit: CockpitSessionFacade private set

    val radioStateFlow: StateFlow<RadioState> get() = radioController.state
    val weatherFlow: StateFlow<WeatherInfo?> get() = weatherRepository.weather
    val dailyForecastFlow: StateFlow<List<DailyWeatherForecast>> get() = weatherRepository.dailyForecast
    val weatherRefreshingFlow: StateFlow<Boolean> get() = weatherRepository.isRefreshing
    val activeRouteFlow: StateFlow<ActiveRouteState> get() = routeRepository.activeRoute
    val safetyStateFlow: StateFlow<SafetyUiState> get() = safetyCoPilot.state
    val obdStateFlow: StateFlow<ObdLiveState> get() = obdBleManager.state

    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _clockTick = MutableStateFlow(currentClockTick())
    val clockTickFlow: StateFlow<ClockTick> = _clockTick.asStateFlow()

    private val obdPromptCoordinator = ObdPermissionPromptCoordinator()
    val obdPermissionPromptToken: StateFlow<Int> get() = obdPromptCoordinator.tokenFlow

    private val _obdPermissionDenied = MutableStateFlow(false)
    val obdPermissionDenied: StateFlow<Boolean> = _obdPermissionDenied.asStateFlow()

    fun consumeObdPermissionPrompt(token: Int): Boolean = obdPromptCoordinator.tryConsume(token)
    fun markObdPermissionPromptHandled() { obdPromptCoordinator.markHandledUpToCurrent() }
    fun requestObdBluetoothPermission() { obdPromptCoordinator.requestPrompt() }

    private fun refreshObdPermissionDenied(enabled: Boolean, granted: Boolean) {
        _obdPermissionDenied.value = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(Build.VERSION.SDK_INT, enabled, granted)).isDenied
    }

    fun onBluetoothConnectPermissionResult(granted: Boolean, includeNightHighway: Boolean = false): String? {
        if (!::prefsStore.isInitialized) return null
        val enabled = prefsStore.state.value.obdLiveEnabled
        val decision = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(Build.VERSION.SDK_INT, enabled, granted))
        _obdPermissionDenied.value = decision.isDenied
        val action = decision.permissionResult
        if (::obdBleManager.isInitialized) {
            if (action.shouldSyncDemand) syncObdPollingDemand(includeNightHighway = includeNightHighway)
            obdBleManager.setEnabled(action.shouldEnableObd)
            if (action.shouldResumeObd) obdBleManager.onLauncherResumed()
        }
        return action.deniedNoticeRu
    }

    fun refreshClockTick() {
        val next = currentClockTick()
        if (_clockTick.value != next) _clockTick.value = next
    }

    private val coldBootCoordinator = ColdBootAutoLaunchCoordinator()
    private val canLightCoordinator = CanLightEpochCoordinator { isNight ->
        if (::telemetryHub.isInitialized) telemetryHub.onCanHeadlightsChanged(isNight)
    }
    @Volatile
    private var weatherPolicyGate = WeatherRefreshPolicyGate(0L, WEATHER_TRIGGER_INTERVAL_MS, WEATHER_TRIGGER_DISPLACEMENT_M)
    private val processBrightnessRunner = ProcessAutoBrightnessRunner(
        canWriteSettings = { ScreenBrightnessController.canWriteSystemSettings(this) },
        writeSystemBrightness = { v -> ScreenBrightnessController.writeSystemBrightnessSerialized(this, v) }
    )
    private val backupOpCoordinator = SettingsBackupOperationCoordinator()
    private val obdDemandCoordinator = ObdPollingDemandCoordinator()

    override val notifAppName: String get() = getString(R.string.app_name)
    override val notifChannelName: String get() = getString(R.string.gps_channel_name)
    override val notifGpsText: String get() = getString(R.string.gps_notif_text)
    override val notifSmallIconRes: Int get() = R.drawable.ic_stat_drivedeck_gps

    fun peekColdBootAutoLaunch(): QuickApp? = coldBootCoordinator.peekTarget(prefsStore.state.value.autoLaunchTarget)
    internal fun peekColdBootAutoLaunchRequest(): ColdBootLaunchRequest? = prefsStore.state.value.let {
        coldBootCoordinator.peekRequest(it.autoLaunchTarget, it.preferredApps.autostartPackage)
    }
    fun disarmColdBootAutoLaunch() { coldBootCoordinator.disarm() }
    fun consumeColdBootAutoLaunch(isForeground: Boolean = true, hasBlockingUi: Boolean = false): QuickApp? =
        coldBootCoordinator.consumeIfReady(prefsStore.state.value.autoLaunchTarget, isForeground, hasBlockingUi)
    internal fun consumeColdBootAutoLaunchRequest(isForeground: Boolean = true, hasBlockingUi: Boolean = false): ColdBootLaunchRequest? =
        prefsStore.state.value.let {
            coldBootCoordinator.consumeRequestIfReady(it.autoLaunchTarget, it.preferredApps.autostartPackage, isForeground, hasBlockingUi)
        }
    internal fun launchColdBootRequest(request: ColdBootLaunchRequest): Boolean = when (request) {
        is ColdBootLaunchRequest.Package -> LacettiAppPolicies.executeColdBootPackageLaunch(
            packageName = request.packageName,
            preferredMusicPackage = if (::prefsStore.isInitialized) prefsStore.state.value.preferredApps.musicPackage else null,
            launchQuickPackage = ::launchPackage,
            launchDirectPackage = appCatalog::launchPackage,
            onExternalAudioFocus = { if (::radioController.isInitialized) radioController.onExternalAudioTookFocus() }
        )
        is ColdBootLaunchRequest.App -> launchQuickApp(request.quickApp)
    }

    fun refreshWeatherIfReady() {
        if (!::weatherRepository.isInitialized || !::prefsStore.isInitialized || !::telemetryHub.isInitialized) return
        val bg = prefsStore.background
        val (lat, lon) = resolveBestWeatherCoords(telemetryHub.state.value, bg.lastLat, bg.lastLon)
        if (weatherPolicyGate.tryAcquireForExplicitRefresh(lat, lon, SystemClock.elapsedRealtime())) {
            weatherRepository.refreshIfStale(lat, lon)
        }
    }

    fun forceRefreshWeather() {
        if (!::weatherRepository.isInitialized || !::prefsStore.isInitialized || !::telemetryHub.isInitialized) return
        val bg = prefsStore.background
        val (lat, lon) = resolveBestWeatherCoords(telemetryHub.state.value, bg.lastLat, bg.lastLon)
        weatherPolicyGate.tryAcquireForExplicitRefresh(lat, lon, SystemClock.elapsedRealtime())
        weatherRepository.refreshIfStale(lat, lon, force = true)
    }

    fun launchQuickApp(target: QuickApp): Boolean {
        val preferredOverride = if (::prefsStore.isInitialized) {
            when (target) {
                QuickApp.YANDEX_MAPS -> prefsStore.state.value.preferredApps.navigationPackage
                QuickApp.YANDEX_MUSIC -> prefsStore.state.value.preferredApps.musicPackage
                else -> null
            }
        } else null
        if (preferredOverride != null && appCatalog.launchPackage(preferredOverride)) {
            if (target == QuickApp.YANDEX_MUSIC && ::radioController.isInitialized) radioController.onExternalAudioTookFocus()
            return true
        }
        val launched = executeQuickAppLaunch(
            target = target, launchQuick = appCatalog::launch, launchPkg = appCatalog::launchPackage,
            onRadioOpened = { if (::radioController.isInitialized) radioController.onRadioAppOpened() },
            onExternalAudioFocus = { if (::radioController.isInitialized) radioController.onExternalAudioTookFocus() },
            onYieldScanner = { if (::obdBleManager.isInitialized) obdBleManager.yieldForExternalScanner() },
            onResumeObd = { if (::obdBleManager.isInitialized) obdBleManager.onLauncherResumed() }
        )
        if (!launched && ::tier2Runtime.isInitialized) tier2Runtime.postNotice("Приложение не установлено", isError = true)
        return launched
    }

    fun launchPackage(packageName: String): QuickApp? {
        val preferredMusic = if (::prefsStore.isInitialized) prefsStore.state.value.preferredApps.musicPackage else null
        if (preferredMusic != null && packageName.equals(preferredMusic, ignoreCase = true) && QuickApp.forPackage(packageName) == null) {
            return if (appCatalog.launchPackage(packageName)) {
                if (::radioController.isInitialized) radioController.onExternalAudioTookFocus()
                QuickApp.YANDEX_MUSIC
            } else null
        }
        return executePackageLaunch(
            packageName = packageName,
            launchForPkg = appCatalog::launchForPackage,
            launchPkg = appCatalog::launchPackage,
            launchQuick = appCatalog::launch,
            onRadioOpened = { if (::radioController.isInitialized) radioController.onRadioAppOpened() },
            onExternalAudioFocus = { if (::radioController.isInitialized) radioController.onExternalAudioTookFocus() },
            onYieldScanner = { if (::obdBleManager.isInitialized) obdBleManager.yieldForExternalScanner() },
            onResumeObd = { if (::obdBleManager.isInitialized) obdBleManager.onLauncherResumed() }
        )
    }

    fun pruneDeadPinnedPackages(deadPackages: List<String>) {
        if (deadPackages.isNotEmpty() && ::prefsStore.isInitialized) prefsStore.removePinnedPackages(deadPackages)
    }

    fun clearActiveRoute() { routeRepository.clearRoute() }
    fun undoClearedRoute(): Boolean = routeRepository.undoClearedRoute()
    fun requestReadOnlyDtcScan() { if (::obdBleManager.isInitialized) obdBleManager.requestReadOnlyDtcScan() }
    fun postCockpitNotice(messageRu: String, isError: Boolean = false) {
        if (::tier2Runtime.isInitialized) tier2Runtime.postNotice(messageRu, isError = isError)
    }
    fun openBluetoothSettings(): Boolean = LacettiAppPolicies.executeOpenBluetoothSettings(
        openBtSettings = { runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false) },
        openFallbackSettings = { launchQuickApp(QuickApp.SETTINGS) },
        onNotice = { msg -> postCockpitNotice(msg, isError = true) }
    )

    fun ingestSharedRouteTarget(rawText: String): Boolean {
        val t = telemetryHub.state.value
        val curLat = if (t.lat.isFinite() && t.lat in -85.05..85.05) t.lat else LauncherPrefs.DEFAULT_LAT_KEMEROVO
        val curLon = if (t.lon.isFinite() && t.lon in -180.0..180.0) t.lon else LauncherPrefs.DEFAULT_LON_KEMEROVO
        return routeRepository.ingestSharedTarget(rawText, curLat, curLon)
    }

    fun routeToSavedPlace(place: SavedPlace): Boolean =
        telemetryHub.state.value.let { routeRepository.ingestSharedTarget(SavedPlacesCatalog.toGeoUri(place), it.lat, it.lon) }

    fun routeToHomePlace(): Boolean {
        val t = telemetryHub.state.value
        return routeToHomePlaceWith(prefsStore.state.value.savedPlaces, t.lat, t.lon, routeRepository::ingestSharedTarget)
    }

    fun saveSavedPlace(label: String, lat: Double, lon: Double, icon: SavedPlaceIcon) {
        val place = SavedPlace("p_${SystemClock.elapsedRealtimeNanos().toString(36)}", label, lat, lon, icon)
        prefsStore.updatePrefs { it.copy(savedPlaces = SavedPlacesCatalog.upsert(it.savedPlaces, place)) }
    }

    fun removeSavedPlace(id: String) { prefsStore.updatePrefs { it.copy(savedPlaces = SavedPlacesCatalog.remove(it.savedPlaces, id)) } }
    fun restoreSavedPlaces(restored: List<SavedPlace>) { prefsStore.updatePrefs { it.copy(savedPlaces = restored) } }

    fun controlRadio(stepDelta: Int = 0, seekDir: Int = 0, presetTenths: Int? = null, saveSlot: Int? = null, togglePlay: Boolean = false) {
        if (stepDelta != 0) radioController.stepFrequency(stepDelta)
        if (seekDir > 0) radioController.seekUp() else if (seekDir < 0) radioController.seekDown()
        if (presetTenths != null) radioController.setFrequencyTenths(presetTenths)
        if (saveSlot != null) radioController.saveCurrentFreqToPreset(saveSlot)
        if (togglePlay) radioController.togglePlayMute()
    }

    fun controlSafetyAlert(dismissCritical: Boolean = false, dismissWarmup: Boolean = false, snoozeFatigue: Boolean = false, dismissFatigue: Boolean = false) {
        if (dismissCritical) safetyCoPilot.dismissCriticalAlert()
        if (dismissWarmup) safetyCoPilot.dismissWarmupToast()
        if (snoozeFatigue) safetyCoPilot.snoozeFatigueReminder()
        if (dismissFatigue) safetyCoPilot.dismissFatigueReminder()
    }

    fun openActiveRouteInYandex(
        preferExplicitUri: Boolean = false,
        destLat: Double? = null,
        destLon: Double? = null,
        destLabel: String = ""
    ): Boolean {
        val contentIntent = if (shouldUseNavContentIntent(preferExplicitUri, destLat, destLon)) navMediaHub.currentNavContentIntent() else null
        if (contentIntent != null &&
            isTrustedNavCreatorPackage(runCatching { contentIntent.creatorPackage }.getOrNull()) &&
            runCatching { contentIntent.send(); true }.getOrDefault(false)
        ) return true
        val t = telemetryHub.state.value
        val curLat = t.lat.takeIf { t.hasFix && it.isFinite() }
        val curLon = t.lon.takeIf { t.hasFix && it.isFinite() }
        val active = routeRepository.activeRoute.value as? ActiveRouteState.Active
        val hasDest = destLat != null && destLon != null
        val mapsUri = if (hasDest) YandexLinkParser.buildYandexMapsRouteUri(curLat, curLon, destLat, destLon).ifEmpty { null }
            else routeRepository.buildYandexMapsUri(curLat, curLon)
        val naviUri = if (hasDest) TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(destLat, destLon, curLat, curLon).ifEmpty { null }
            else routeRepository.buildYandexNaviUri(curLat, curLon)
        val dgisUri = if (hasDest) TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(destLat, destLon, curLat, curLon).ifEmpty { null }
            else routeRepository.buildTwoGisUri(curLat, curLon)
        val geoUri = when {
            hasDest -> PreferredAppBindings.buildGeoRouteUri(destLat, destLon, destLabel).ifEmpty { null }
            active != null -> PreferredAppBindings.buildGeoRouteUri(active.destLat, active.destLon, active.label).ifEmpty { null }
            else -> null
        }
        val preferredNavPkg = if (::prefsStore.isInitialized) prefsStore.state.value.preferredApps.navigationPackage else null
        for (target in PreferredAppBindings.orderRouteLaunchTargets(preferredNavPkg, mapsUri, naviUri, dgisUri, geoUri)) {
            if (launchViewUri(target.uri, target.explicitPackage)) return true
        }
        return launchQuickApp(QuickApp.YANDEX_MAPS)
    }

    private fun launchViewUri(uriString: String, explicitPackage: String? = null): Boolean {
        val (safeUri, targetPkg) = resolveYandexViewTarget(uriString, explicitPackage) ?: return false
        return runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safeUri)).setPackage(targetPkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    fun hasBluetoothConnectPermission(): Boolean = ObdBluetoothPermissionPolicy.evaluate(
        ObdBluetoothPermissionState(
            sdkInt = Build.VERSION.SDK_INT,
            obdLiveEnabled = true,
            bluetoothConnectGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        )
    ).hasPermission

    fun setObdLiveEnabled(enabled: Boolean) {
        prefsStore.updatePrefs { it.copy(obdLiveEnabled = enabled) }
        val granted = hasBluetoothConnectPermission()
        val decision = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(Build.VERSION.SDK_INT, enabled, granted))
        _obdPermissionDenied.value = decision.isDenied
        syncObdPollingDemand()
        obdBleManager.setEnabled(decision.runtimeReconcile.shouldEnableObd)
        if (decision.shouldRequest) obdPromptCoordinator.requestPrompt()
    }

    fun reconcileObdRuntime(includeNightHighway: Boolean = false) {
        if (!::prefsStore.isInitialized || !::obdBleManager.isInitialized) return
        val enabled = prefsStore.state.value.obdLiveEnabled
        val granted = hasBluetoothConnectPermission()
        val decision = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(Build.VERSION.SDK_INT, enabled, granted))
        _obdPermissionDenied.value = decision.isDenied
        val action = decision.runtimeReconcile
        if (action.shouldSyncDemand) syncObdPollingDemand(includeNightHighway = includeNightHighway)
        obdBleManager.setEnabled(action.shouldEnableObd)
        if (action.shouldResumeObd) obdBleManager.onLauncherResumed()
    }

    fun setFuelEconomySheetOpen(open: Boolean) {
        val changed = obdDemandCoordinator.setFuelEconomySheetActive(open)
        if (changed && ::prefsStore.isInitialized && ::obdBleManager.isInitialized && prefsStore.state.value.obdLiveEnabled) {
            syncObdPollingDemand()
        }
    }

    fun syncObdPollingDemand(includeNightHighway: Boolean? = null, includeFuelEconomy: Boolean? = null) {
        obdBleManager.setRequestedPids(obdDemandCoordinator.resolveRequestedPids(prefsStore.state.value, includeNightHighway, includeFuelEconomy))
    }

    fun markMaintenanceDone(kind: MaintenanceItemKind = MaintenanceItemKind.OIL) {
        telemetryHub.syncLifetimeCounters()
        val t = telemetryHub.state.value
        prefsStore.updatePrefs { cur ->
            cur.copy(maintenanceConfig = ServiceSchedule.markItemDone(cur.maintenanceConfig, kind, t.lifetimeGpsKm, t.lifetimeEngineSec))
        }
    }

    fun restoreMaintenanceConfig(previous: MaintenanceConfig) {
        if (!::prefsStore.isInitialized) return
        prefsStore.updatePrefs { it.copy(maintenanceConfig = previous) }
    }

    fun calibrateOdometerKm(valueKm: Double, isDelta: Boolean) {
        if (!valueKm.isFinite()) return
        telemetryHub.syncLifetimeCounters()
        val t = telemetryHub.state.value
        prefsStore.updatePrefs { cur ->
            val currentOdo = MaintenanceTracker.computeStatus(cur.maintenanceConfig, t.lifetimeGpsKm, t.lifetimeEngineSec).totalOdometerKm
            val desired = computeCalibratedKm(currentOdo, valueKm, isDelta) ?: return@updatePrefs cur
            cur.copy(maintenanceConfig = MaintenanceTracker.withDisplayedOdometerKm(cur.maintenanceConfig, t.lifetimeGpsKm, desired))
        }
    }

    fun calibrateServiceDoneKm(valueKm: Double, isDelta: Boolean, kind: MaintenanceItemKind = MaintenanceItemKind.OIL) {
        if (!valueKm.isFinite()) return
        telemetryHub.syncLifetimeCounters()
        val t = telemetryHub.state.value
        prefsStore.updatePrefs { cur ->
            val currentDone = ServiceSchedule.computeItems(cur.maintenanceConfig, t.lifetimeGpsKm, t.lifetimeEngineSec)
                .firstOrNull { it.kind == kind }?.doneKm ?: 0.0
            val targetDone = computeCalibratedKm(currentDone, valueKm, isDelta) ?: return@updatePrefs cur
            cur.copy(maintenanceConfig = ServiceSchedule.withItemDoneKm(cur.maintenanceConfig, kind, t.lifetimeGpsKm, targetDone))
        }
    }

    fun hasExistingBackup(): Boolean = ::tier2Runtime.isInitialized && ::prefsStore.isInitialized && tier2Runtime.hasExistingBackup(prefsStore)
    fun hasPreviousBackup(): Boolean = ::tier2Runtime.isInitialized && ::prefsStore.isInitialized && tier2Runtime.hasPreviousBackup(prefsStore)

    suspend fun runSettingsBackup(op: BackupOp): String = withContext(Dispatchers.IO + NonCancellable) {
        val report = if (op == BackupOp.EXPORT) {
            backupOpCoordinator.runExport(
                flushTelemetry = { telemetryHub.syncLifetimeCounters() },
                flushPrefs = { prefsStore.flush(BACKUP_FLUSH_TIMEOUT_MS) },
                doExport = { tier2Runtime.exportSettingsBackup(prefsStore) }
            )
        } else {
            runSerializedRestore { tier2Runtime.importSettingsBackup(prefsStore) }
        }
        report.detailRu
    }

    suspend fun restorePreviousSettingsBackup(): String = withContext(Dispatchers.IO + NonCancellable) {
        runSerializedRestore { tier2Runtime.restorePreviousSettingsBackup(prefsStore) }.detailRu
    }

    suspend fun undoLastBackupRestore(): String = withContext(Dispatchers.IO + NonCancellable) {
        runSerializedRestore { tier2Runtime.undoLastBackupRestore(prefsStore) }.detailRu
    }

    private fun runSerializedRestore(restoreBlock: () -> BackupOperationReport): BackupOperationReport {
        var succeeded = false
        return backupOpCoordinator.runRestoreAndSync(
            doRestore = {
                telemetryHub.syncLifetimeCounters()
                restoreBlock().also { succeeded = it.isSuccess }
            },
            syncPostImport = { if (succeeded) applyPostImportRuntimeSync(prefsStore.buildBackupSnapshot()) },
            flushPrefs = { prefsStore.flush(BACKUP_FLUSH_TIMEOUT_MS) }
        )
    }

    private fun applyPostImportRuntimeSync(snap: SettingsBackupSnapshot) {
        telemetryHub.syncLifetimeCounters(snap.totalGpsDistanceKm, snap.totalEngineSeconds, snap.tripAState, snap.tripBState, snap.activeTripLeg)
        radioController.reloadPresets(snap.radioPresetsTenths)
        tier2Runtime.setColdBootVolumeCapPct(snap.coldBootVolumeCapPct)
        appCatalog.preloadIcons(snap.pinnedPackages)
        val decision = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(Build.VERSION.SDK_INT, snap.obdLiveEnabled, hasBluetoothConnectPermission()))
        _obdPermissionDenied.value = decision.isDenied
        syncObdPollingDemand()
        obdBleManager.setEnabled(decision.runtimeReconcile.shouldEnableObd)
        if (decision.shouldRequest) obdPromptCoordinator.requestPrompt()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var terminated = false
    @Volatile private var activityForeground = false
    internal fun setActivityForeground(active: Boolean) { activityForeground = active }
    private var postFrameInitDone = false
    private var pendingPinnedPreload = false
    private var canLightReceiverRegistered = false
    private var timeChangeReceiverRegistered = false
    private var headlampObserverRegistered = false
    private var themeModeObserverRegistered = false
    private var lampletStateObserverRegistered = false

    private val timeChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action
            if (action == ACTION_VOLUME_CHANGED) {
                if (!terminated && ::tier2Runtime.isInitialized) tier2Runtime.syncAudioVolumeFromSystem()
                return
            }
            if (action == Intent.ACTION_SCREEN_ON && !terminated) {
                processBrightnessRunner.invalidateCache()
                refreshClockTick()
                val wakeEpoch = canLightCoordinator.currentEpoch()
                appScope.launch { readInitialHeadlightStateWithEpoch(wakeEpoch) }
                if (::obdBleManager.isInitialized) obdBleManager.onSystemWake()
                TelemetryService.rebindOnWake(this@LacettiApp, isAppInForeground = activityForeground)
            } else {
                refreshClockTick()
            }
        }
    }

    private val postFrameInitFallback = Runnable { runPostFrameSystemInit() }

    private val deferredCatalogReload = Runnable {
        if (terminated) return@Runnable
        if (pendingPinnedPreload) {
            pendingPinnedPreload = false
            runCatching { appCatalog.preloadIcons(prefsStore.state.value.pinnedPackages) }
        }
        if (!appCatalog.loadedOnce.value) runCatching { appCatalog.reloadApps() }
    }

    private val deferredWeatherRefresh = Runnable {
        if (terminated) return@Runnable
        runCatching { refreshWeatherIfReady() }
    }

    override fun onLocationFixedForPolicies(lat: Double, lon: Double, monotonicMs: Long) =
        onLocationFixedForPolicies(lat, lon, monotonicMs, isGpsProvider = false, isCached = true, hasSpeed = false, accuracyMeters = Float.NaN)

    override fun onLocationFixedForPolicies(
        lat: Double, lon: Double, monotonicMs: Long,
        isGpsProvider: Boolean, isCached: Boolean, hasSpeed: Boolean, accuracyMeters: Float
    ) {
        if (!isValidGeoCoord(lat, lon)) return
        routeRepository.onLocationFix(lat, lon, monotonicMs)
        if (::tier2Runtime.isInitialized && ServiceHost.isEligibleForAutoParkedPin(isGpsProvider, isCached, hasSpeed, accuracyMeters)) {
            val t = telemetryHub.state.value
            tier2Runtime.onTelemetrySample(lat, lon, t.speedKmh, t.hasFix, System.currentTimeMillis())
        }
        if (weatherPolicyGate.tryAcquireForLocationFix(lat, lon, monotonicMs)) {
            weatherRepository.refreshIfStale(lat, lon)
        }
    }

    private val headlampObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            runCatching { applyCanLightEvent(DayNightController.parseHeadlampSetting(readSystemIntSetting("Headlamp"))) }
        }
    }
    private val themeModeObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            runCatching { applyCanLightEvent(DayNightController.parseThemeModeSetting(readSecureIntSetting("theme_mode"))) }
        }
    }
    private val lampletStateObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            runCatching { applyCanLightEvent(DayNightController.parseLampletStateSetting(readSystemIntSetting("Lamplet_state"))) }
        }
    }

    private val canLightReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                val action = intent?.action ?: return
                var extrasLoaded = false
                var cachedExtras: Bundle? = null
                val event = resolveCanLightBroadcast(
                    action = action,
                    extraProvider = { key ->
                        if (!extrasLoaded) { extrasLoaded = true; cachedExtras = intent.extras }
                        cachedExtras?.get(key)
                    },
                    readHeadlamp = { readSystemIntSetting("Headlamp") },
                    readThemeMode = { readSecureIntSetting("theme_mode") }
                )
                applyCanLightEvent(event)
            } catch (e: Exception) { Log.w(TAG, "canLightReceiver failed: ${e.javaClass.simpleName}") }
        }
    }

    private fun applyCanLightEvent(event: CanLightEvent) { canLightCoordinator.applyLiveEvent(event) }
    private fun readSystemIntSetting(key: String): Int? = runCatching { Settings.System.getInt(contentResolver, key) }.getOrNull()
    private fun readSecureIntSetting(key: String): Int? = runCatching { Settings.Secure.getInt(contentResolver, key) }.getOrNull()

    override fun onCreate() {
        super.onCreate()
        val readyMono = SystemClock.elapsedRealtime() + COLD_BOOT_WEATHER_DELAY_MS
        weatherPolicyGate = WeatherRefreshPolicyGate(readyMono, WEATHER_TRIGGER_INTERVAL_MS, WEATHER_TRIGGER_DISPLACEMENT_M)
        prefsStore = PrefsStore(this)
        val initialPrefs = prefsStore.state.value
        tier2Runtime = DriveDeckTier2Runtime(this, appScope, initialPrefs.coldBootVolumeCapPct)
        cockpit = CockpitSessionFacade(prefsStore, tier2Runtime)
        tier2Runtime.applyColdBootVolumeCapOnce(initialPrefs.coldBootVolumeCapPct)
        routeRepository = RouteRepository(filesDir, appScope, onRouteError = { msg -> postCockpitNotice(msg, isError = true) })
        weatherRepository = WeatherRepository(this, prefsStore)
        appCatalog = AppCatalogRepository(this)
        val initialBtGranted = hasBluetoothConnectPermission()
        refreshObdPermissionDenied(initialPrefs.obdLiveEnabled, initialBtGranted)
        obdBleManager = ObdBleManager(this, initialPrefs.obdLiveEnabled && initialBtGranted)
        if (initialPrefs.obdLiveEnabled) syncObdPollingDemand()
        softChimePlayer = SoftChimePlayer(this)
        telemetryHub = TelemetryHub(prefsStore, engineRunningProvider = { obdBleManager.state.value.engineRunningForMotoHours }, onTripAAutoReset = ::archiveAutoResetTripA)
        safetyCoPilot = SafetyCoPilotRuntime(softChimePlayer, SystemClock::elapsedRealtime)
        safetyCoPilot.startCollecting(appScope, telemetryHub.state, obdBleManager.state, prefsStore.state)
        processBrightnessRunner.start(appScope, prefsStore.state, telemetryHub.state, clockTickFlow)
        navMediaHub = NavMediaHub(
            context = this,
            onLaunchPreferredMusic = { launchQuickApp(QuickApp.YANDEX_MUSIC) },
            onBtStartedPlaying = { if (::radioController.isInitialized) radioController.onExternalAudioTookFocus() }
        )
        radioController = RadioController(this, prefsStore) {
            if (::navMediaHub.isInitialized) navMediaHub.onExternalAudioTookFocus()
        }
        initMapAndColdBootSchedule(initialPrefs)
    }

    private fun initMapAndColdBootSchedule(initialPrefs: LauncherPrefs) {
        if (initialPrefs.themeOverride == ThemeOverrideMode.AUTO) readInitialHeadlightState()
        tileRepository = TileRepository(this, DataNetSecurity.buildUserAgent(BuildConfig.VERSION_NAME), resolveInitialIsNight(initialPrefs.themeOverride))
        if (initialPrefs.slotsForCurrentSkin().any { it.visible && it.type == WidgetType.PINNED_APPS }) {
            appCatalog.preloadIcons(initialPrefs.pinnedPackages)
        } else {
            appCatalog.updatePinnedSet(initialPrefs.pinnedPackages)
            pendingPinnedPreload = true
        }
        mainHandler.postDelayed(deferredCatalogReload, COLD_BOOT_CATALOG_DELAY_MS)
        schedulePostFrameSystemInit()
        mainHandler.postDelayed(deferredWeatherRefresh, COLD_BOOT_WEATHER_DELAY_MS)
    }

    private fun resolveInitialIsNight(overrideMode: ThemeOverrideMode): Boolean {
        val bg = prefsStore.background
        val instant = Instant.ofEpochMilli(_clockTick.value.minuteEpoch * 60_000L)
        val utc = instant.atZone(ZoneOffset.UTC)
        val local = instant.atZone(ZoneId.systemDefault())
        return DayNightController.resolve(
            overrideMode, telemetryHub.state.value.canHeadlightsOn,
            round(bg.lastLat * 10.0) / 10.0, round(bg.lastLon * 10.0) / 10.0,
            utc.dayOfYear, utc.hour + utc.minute / 60.0, local.hour
        ).isNight
    }

    private fun schedulePostFrameSystemInit() {
        mainHandler.postDelayed(postFrameInitFallback, POST_FRAME_INIT_FALLBACK_MS)
    }

    /** Idempotent post-Frame-1 hook invoked from Activity decorView.post (with 500ms fallback for headless starts). */
    fun triggerPostFrameSystemInit() {
        runPostFrameSystemInit()
    }

    private fun runPostFrameSystemInit() {
        if (terminated || postFrameInitDone) return
        postFrameInitDone = true
        mainHandler.removeCallbacks(postFrameInitFallback)
        executePostFrameInitSequence(
            registerReceivers = {
                appCatalog.registerPackageReceiver()
                radioController.register()
                navMediaHub.registerLegacyMediaReceiver()
                registerCanLightReceiver()
                registerTimeChangeReceiver()
                registerDayNightSettingsObserver()
            },
            reconcileHeadlights = {
                readInitialHeadlightStateWithEpoch(canLightCoordinator.currentEpoch())
            },
            postInitWork = {
                appScope.launch(Dispatchers.IO) { runCatching { ProfileInstaller.writeProfile(this@LacettiApp) } }
            }
        )
    }

    private fun registerCanLightReceiver() {
        if (canLightReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction("xy.auto.canbus.light"); addAction("xy.xygala.lamplet")
            addAction("xy.android.headlamp.on"); addAction("xy.android.headlamp.off")
            addAction("xy.android.action.update_theme")
        }
        try {
            ContextCompat.registerReceiver(this, canLightReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            canLightReceiverRegistered = true
        } catch (e: Exception) { Log.w(TAG, "registerCanLightReceiver failed: ${e.javaClass.simpleName}") }
    }

    private fun unregisterCanLightReceiver() {
        if (!canLightReceiverRegistered) return
        runCatching { unregisterReceiver(canLightReceiver) }; canLightReceiverRegistered = false
    }

    private fun registerTimeChangeReceiver() {
        if (timeChangeReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK); addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED); addAction(Intent.ACTION_SCREEN_ON)
            addAction(ACTION_VOLUME_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(this, timeChangeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            timeChangeReceiverRegistered = true
        } catch (e: Exception) { Log.w(TAG, "registerTimeChangeReceiver failed: ${e.javaClass.simpleName}") }
    }

    private fun unregisterTimeChangeReceiver() {
        if (!timeChangeReceiverRegistered) return
        runCatching { unregisterReceiver(timeChangeReceiver) }; timeChangeReceiverRegistered = false
    }

    private fun registerObserverSafe(uri: Uri?, obs: ContentObserver, label: String): Boolean {
        if (uri == null) return false
        return try { contentResolver.registerContentObserver(uri, false, obs); true }
        catch (e: Exception) { Log.w(TAG, "register $label failed: ${e.javaClass.simpleName}"); false }
    }

    private fun registerDayNightSettingsObserver() {
        if (!headlampObserverRegistered) headlampObserverRegistered = registerObserverSafe(Settings.System.getUriFor("Headlamp"), headlampObserver, "headlampObserver")
        if (!lampletStateObserverRegistered) lampletStateObserverRegistered = registerObserverSafe(Settings.System.getUriFor("Lamplet_state"), lampletStateObserver, "lampletStateObserver")
        if (!themeModeObserverRegistered) themeModeObserverRegistered = registerObserverSafe(Settings.Secure.getUriFor("theme_mode"), themeModeObserver, "themeModeObserver")
    }

    private fun unregisterDayNightSettingsObserver() {
        if (headlampObserverRegistered) { runCatching { contentResolver.unregisterContentObserver(headlampObserver) }; headlampObserverRegistered = false }
        if (lampletStateObserverRegistered) { runCatching { contentResolver.unregisterContentObserver(lampletStateObserver) }; lampletStateObserverRegistered = false }
        if (themeModeObserverRegistered) { runCatching { contentResolver.unregisterContentObserver(themeModeObserver) }; themeModeObserverRegistered = false }
    }

    private fun readInitialHeadlightState() {
        readInitialHeadlightStateWithEpoch(canLightCoordinator.currentEpoch())
    }

    private fun readInitialHeadlightStateWithEpoch(capturedEpoch: Long) {
        try {
            val event = resolveInitialHeadlightEvent(
                headlamp = readSystemIntSetting("Headlamp"),
                lampletState = readSystemIntSetting("Lamplet_state"),
                themeMode = readSecureIntSetting("theme_mode")
            )
            canLightCoordinator.applyInitialReadIfCurrent(capturedEpoch, event)
        } catch (e: Exception) { Log.w(TAG, "readInitialHeadlightState failed: ${e.javaClass.simpleName}") }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                if (::tileRepository.isInitialized) tileRepository.onTrimMemory(0f)
                if (::appCatalog.isInitialized) appCatalog.onTrimMemory()
                if (::navMediaHub.isInitialized) navMediaHub.trimBitmaps()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                if (::tileRepository.isInitialized) tileRepository.onTrimMemory(0.33f)
                if (::appCatalog.isInitialized) appCatalog.onTrimMemory()
                if (::navMediaHub.isInitialized) navMediaHub.trimBitmaps()
            }
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                if (::tileRepository.isInitialized) tileRepository.onTrimMemory(0.50f)
        }
    }

    private fun archiveAutoResetTripA(expired: PersistedTripState) {
        if (!::cockpit.isInitialized || expired.isEmpty) return
        val endedAt = if (expired.lastUpdateEpochMs > 0L) expired.lastUpdateEpochMs else System.currentTimeMillis()
        val startedAt = TripHistoryLedger.computeSafeStartedAtEpochMs(endedAt, expired.elapsedMs)
        val fillupsFile = File(filesDir, TripHistoryStore.FILLUPS_FILENAME)
        appScope.launch(Dispatchers.IO) {
            val avgFuel = LacettiRootBridge.resolveFillupsAvgFuelForAutoArchive(cockpit.fillupsState.value, fillupsFile)
            cockpit.applyTier2Command(
                CockpitTier2Command.RecordTrip(startedAt, endedAt, expired.distanceKm, expired.elapsedMs / 1_000L, expired.maxSpeedKmh, avgFuel, "Авто (4ч)", deduplicateByEndEpoch = true)
            )
        }
    }

    override fun onLowMemory() { super.onLowMemory(); onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE) }
    override fun flushPersistedState(timeoutMs: Long) { if (::prefsStore.isInitialized) prefsStore.flush(timeoutMs) }
    override fun obdDumpSummary(): String = if (::obdBleManager.isInitialized) obdBleManager.state.value.let { "enabled=${it.enabled} status=${it.status} reason=${it.diagReason} gatt=${it.lastGattStatus} live=${it.hasLiveReadings}" } else "uninitialized"

    override fun onTerminate() {
        terminated = true
        executeTerminateSequence(
            unregisterReceivers = {
                runCatching { mainHandler.removeCallbacksAndMessages(null) }
                unregisterDayNightSettingsObserver(); unregisterTimeChangeReceiver(); unregisterCanLightReceiver()
                if (::radioController.isInitialized) radioController.unregister()
                if (::navMediaHub.isInitialized) navMediaHub.unregisterLegacyMediaReceiver()
                if (::appCatalog.isInitialized) appCatalog.unregister()
            },
            cancelScope = { appScope.cancel() },
            flushState = {
                if (::telemetryHub.isInitialized) telemetryHub.syncLifetimeCounters()
                if (::prefsStore.isInitialized) prefsStore.flush(1_500L)
            },
            closeSubsystems = {
                if (::tier2Runtime.isInitialized) tier2Runtime.close()
                if (::obdBleManager.isInitialized) obdBleManager.close()
                if (::softChimePlayer.isInitialized) softChimePlayer.release()
                if (::routeRepository.isInitialized) routeRepository.close()
                if (::tileRepository.isInitialized) tileRepository.close()
                if (::weatherRepository.isInitialized) weatherRepository.close()
                if (::appCatalog.isInitialized) appCatalog.close()
            }
        )
        super.onTerminate()
    }

    companion object {
        private const val TAG = "LacettiApp"
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val POST_FRAME_INIT_FALLBACK_MS = 500L; private const val COLD_BOOT_CATALOG_DELAY_MS = 2_000L
        private const val COLD_BOOT_WEATHER_DELAY_MS = 3_000L; private const val WEATHER_TRIGGER_INTERVAL_MS = 60_000L
        private const val WEATHER_TRIGGER_DISPLACEMENT_M = 5_000.0; private const val BACKUP_FLUSH_TIMEOUT_MS = 1_500L

        internal fun shouldUseNavContentIntent(preferExplicitUri: Boolean, destLat: Double?, destLon: Double?): Boolean =
            !preferExplicitUri && destLat == null && destLon == null
        internal fun routeToHomePlaceWith(savedPlaces: List<SavedPlace>, curLat: Double, curLon: Double, ingest: (String, Double, Double) -> Boolean): Boolean =
            LacettiAppPolicies.routeToHomePlaceWith(savedPlaces, curLat, curLon, ingest)
        internal fun isZLinkPackage(packageName: String): Boolean = QuickApp.forPackage(packageName) == QuickApp.ZLINK
        internal fun resolveZLinkLabel(packageName: String): String? = QuickApp.friendlyLabelOverride(packageName)
        internal fun isObdBluetoothPermissionDenied(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): Boolean =
            ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).isDenied
        internal fun shouldPromptObdBluetoothConnect(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): Boolean =
            ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).shouldRequest
        internal fun resolveInitialHeadlightEvent(headlamp: Int?, lampletState: Int?, themeMode: Int?): CanLightEvent =
            LacettiAppPolicies.resolveInitialHeadlightEvent(headlamp, lampletState, themeMode)
        private fun isValidGeoCoord(lat: Double, lon: Double): Boolean = LacettiAppPolicies.isValidGeoCoord(lat, lon)
        internal fun resolveBestWeatherCoords(telemetry: TelemetryState, bgLat: Double, bgLon: Double): Pair<Double, Double> =
            LacettiAppPolicies.resolveBestWeatherCoords(telemetry, bgLat, bgLon)
        internal fun computeCalibratedKm(currentKm: Double, valueKm: Double, isDelta: Boolean, maxKm: Double = MaintenanceConfig.MAX_ODOMETER_KM): Double? =
            LacettiAppPolicies.computeCalibratedKm(currentKm, valueKm, isDelta, maxKm)
        @JvmOverloads
        internal fun computeAppRequestedObdPids(prefs: LauncherPrefs, includeNightHighway: Boolean = false, includeFuelEconomy: Boolean = false): Set<ObdPid> =
            ObdPollingDemandCoordinator.computeRequestedPidsStatic(prefs, includeNightHighway, includeFuelEconomy)
        internal fun executeQuickAppLaunch(
            target: QuickApp, launchQuick: (QuickApp) -> Boolean, launchPkg: (String) -> Boolean,
            onRadioOpened: () -> Unit, onExternalAudioFocus: () -> Unit, onYieldScanner: () -> Unit, onResumeObd: () -> Unit
        ): Boolean = LacettiAppPolicies.executeQuickAppLaunch(target, launchQuick, launchPkg, onRadioOpened, onExternalAudioFocus, onYieldScanner, onResumeObd)
        internal fun executePackageLaunch(
            packageName: String, launchForPkg: (String) -> QuickApp?, launchPkg: (String) -> Boolean, launchQuick: (QuickApp) -> Boolean,
            onRadioOpened: () -> Unit, onExternalAudioFocus: () -> Unit, onYieldScanner: () -> Unit, onResumeObd: () -> Unit
        ): QuickApp? = LacettiAppPolicies.executePackageLaunch(packageName, launchForPkg, launchPkg, launchQuick, onRadioOpened, onExternalAudioFocus, onYieldScanner, onResumeObd)
        internal fun resolveCanLightBroadcast(action: String?, extraProvider: (String) -> Any?, readHeadlamp: () -> Int?, readThemeMode: () -> Int?): CanLightEvent =
            LacettiAppPolicies.resolveCanLightBroadcast(action, extraProvider, readHeadlamp, readThemeMode)
        internal fun isTrustedNavCreatorPackage(creatorPackage: String?): Boolean =
            creatorPackage != null && creatorPackage in YandexNavParser.NAV_PACKAGES
        @JvmOverloads
        internal fun resolveYandexViewTarget(uriString: String?, explicitPackage: String? = null): Pair<String, String>? =
            LacettiAppPolicies.resolveYandexViewTarget(uriString, explicitPackage)
        private fun currentClockTick(): ClockTick = ClockTick(System.currentTimeMillis() / 60_000L, TimeZone.getDefault().id)
        fun from(context: Context): LacettiApp = context.applicationContext as LacettiApp
    }
}
