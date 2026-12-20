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
import android.os.MessageQueue
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.profileinstaller.ProfileInstaller
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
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
    internal lateinit var prefsStore: PrefsStore private set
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
    internal lateinit var tier2Runtime: DriveDeckTier2Runtime private set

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
            if (action.shouldSyncDemand) syncObdPollingDemand(includeNightHighway)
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
        writeSystemBrightness = ::writeSystemBrightnessBlocking
    )

    override val notifAppName: String get() = getString(R.string.app_name)
    override val notifChannelName: String get() = getString(R.string.gps_channel_name)
    override val notifGpsText: String get() = getString(R.string.gps_notif_text)
    override val notifSmallIconRes: Int get() = R.mipmap.ic_launcher

    fun peekColdBootAutoLaunch(): QuickApp? = coldBootCoordinator.peekTarget(prefsStore.state.value.autoLaunchTarget)
    fun disarmColdBootAutoLaunch() { coldBootCoordinator.disarm() }
    fun consumeColdBootAutoLaunch(isForeground: Boolean = true, hasBlockingUi: Boolean = false): QuickApp? =
        coldBootCoordinator.consumeIfReady(prefsStore.state.value.autoLaunchTarget, isForeground, hasBlockingUi)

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

    fun launchPackage(packageName: String): QuickApp? = executePackageLaunch(
        packageName = packageName,
        launchForPkg = appCatalog::launchForPackage,
        launchPkg = appCatalog::launchPackage,
        launchQuick = appCatalog::launch,
        onRadioOpened = { if (::radioController.isInitialized) radioController.onRadioAppOpened() },
        onExternalAudioFocus = { if (::radioController.isInitialized) radioController.onExternalAudioTookFocus() },
        onYieldScanner = { if (::obdBleManager.isInitialized) obdBleManager.yieldForExternalScanner() },
        onResumeObd = { if (::obdBleManager.isInitialized) obdBleManager.onLauncherResumed() }
    )

    fun pruneDeadPinnedPackages(deadPackages: List<String>) {
        if (deadPackages.isNotEmpty() && ::prefsStore.isInitialized) prefsStore.removePinnedPackages(deadPackages)
    }

    fun clearActiveRoute() { routeRepository.clearRoute() }
    fun undoClearedRoute(): Boolean = routeRepository.undoClearedRoute()
    fun requestReadOnlyDtcScan() { if (::obdBleManager.isInitialized) obdBleManager.requestReadOnlyDtcScan() }
    fun postCockpitNotice(messageRu: String, isError: Boolean = false) {
        if (::tier2Runtime.isInitialized) tier2Runtime.postNotice(messageRu, isError = isError)
    }

    fun ingestSharedRouteTarget(rawText: String): Boolean {
        val t = telemetryHub.state.value
        val curLat = if (t.lat.isFinite() && t.lat in -85.05..85.05) t.lat else LauncherPrefs.DEFAULT_LAT_KEMEROVO
        val curLon = if (t.lon.isFinite() && t.lon in -180.0..180.0) t.lon else LauncherPrefs.DEFAULT_LON_KEMEROVO
        return routeRepository.ingestSharedTarget(rawText, curLat, curLon)
    }

    fun routeToSavedPlace(place: SavedPlace): Boolean =
        telemetryHub.state.value.let { routeRepository.ingestSharedTarget(SavedPlacesCatalog.toGeoUri(place), it.lat, it.lon) }

    fun routeToHomePlace(): Boolean {
        val saved = prefsStore.state.value.savedPlaces
        val home = saved.firstOrNull { it.icon == SavedPlaceIcon.HOME && SavedPlacesCatalog.isValidMercatorCoord(it.lat, it.lon) }
            ?: saved.firstOrNull { it.label.equals("Дом", ignoreCase = true) && SavedPlacesCatalog.isValidMercatorCoord(it.lat, it.lon) }
            ?: return false
        val geoUri = SavedPlacesCatalog.toGeoUri(home).takeIf { it.isNotEmpty() } ?: return false
        val t = telemetryHub.state.value
        routeRepository.ingestSharedTarget(geoUri, t.lat, t.lon); return true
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

    fun openActiveRouteInYandex(preferExplicitUri: Boolean = false, destLat: Double? = null, destLon: Double? = null): Boolean {
        val contentIntent = if (preferExplicitUri) null else navMediaHub.currentNavContentIntent()
        if (contentIntent != null &&
            isTrustedNavCreatorPackage(runCatching { contentIntent.creatorPackage }.getOrNull()) &&
            runCatching { contentIntent.send(); true }.getOrDefault(false)
        ) return true
        val t = telemetryHub.state.value
        val curLat = t.lat.takeIf { t.hasFix && it.isFinite() }
        val curLon = t.lon.takeIf { t.hasFix && it.isFinite() }
        val hasDest = destLat != null && destLon != null
        val mapsUri = if (hasDest) YandexLinkParser.buildYandexMapsRouteUri(curLat, curLon, destLat, destLon).ifEmpty { null }
            else routeRepository.buildYandexMapsUri(curLat, curLon)
        if (mapsUri != null) {
            if (launchViewUri(mapsUri)) return true
            val naviUri = if (hasDest) TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(destLat, destLon, curLat, curLon).ifEmpty { null }
                else routeRepository.buildYandexNaviUri(curLat, curLon)
            if (naviUri != null && launchViewUri(naviUri)) return true
            val dgisUri = if (hasDest) TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(destLat, destLon, curLat, curLon).ifEmpty { null }
                else routeRepository.buildTwoGisUri(curLat, curLon)
            if (dgisUri != null && launchViewUri(dgisUri)) return true
        }
        return launchQuickApp(QuickApp.YANDEX_MAPS)
    }

    private fun launchViewUri(uriString: String): Boolean {
        val (safeUri, targetPkg) = resolveYandexViewTarget(uriString) ?: return false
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
        if (action.shouldSyncDemand) syncObdPollingDemand(includeNightHighway)
        obdBleManager.setEnabled(action.shouldEnableObd)
        if (action.shouldResumeObd) obdBleManager.onLauncherResumed()
    }

    fun syncObdPollingDemand(includeNightHighway: Boolean = false) {
        obdBleManager.setRequestedPids(computeAppRequestedObdPids(prefsStore.state.value, includeNightHighway))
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
        if (op == BackupOp.EXPORT) telemetryHub.syncLifetimeCounters()
        val report = if (op == BackupOp.EXPORT) {
            tier2Runtime.exportSettingsBackup(prefsStore)
        } else {
            tier2Runtime.importSettingsBackup(prefsStore).also { rep ->
                if (rep.isSuccess) applyPostImportRuntimeSync(prefsStore.buildBackupSnapshot())
            }
        }
        report.detailRu
    }

    suspend fun restorePreviousSettingsBackup(): String = withContext(Dispatchers.IO + NonCancellable) {
        tier2Runtime.restorePreviousSettingsBackup(prefsStore).also { rep ->
            if (rep.isSuccess) applyPostImportRuntimeSync(prefsStore.buildBackupSnapshot())
        }.detailRu
    }

    suspend fun undoLastBackupRestore(): String = withContext(Dispatchers.IO + NonCancellable) {
        tier2Runtime.undoLastBackupRestore(prefsStore).also { rep ->
            if (rep.isSuccess) applyPostImportRuntimeSync(prefsStore.buildBackupSnapshot())
        }.detailRu
    }

    private fun applyPostImportRuntimeSync(snap: SettingsBackupSnapshot) {
        telemetryHub.syncLifetimeCounters(snap.totalGpsDistanceKm, snap.totalEngineSeconds, snap.tripAState, snap.tripBState, snap.activeTripLeg)
        radioController.reloadPresets(snap.radioPresetsTenths)
        appCatalog.preloadIcons(snap.pinnedPackages)
        val decision = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(Build.VERSION.SDK_INT, snap.obdLiveEnabled, hasBluetoothConnectPermission()))
        _obdPermissionDenied.value = decision.isDenied
        syncObdPollingDemand()
        obdBleManager.setEnabled(decision.runtimeReconcile.shouldEnableObd)
        if (decision.shouldRequest) obdPromptCoordinator.requestPrompt()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var terminated = false
    private var postFrameInitDone = false
    private var initialHeadlightChecked = false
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
            refreshClockTick()
            if (action == Intent.ACTION_SCREEN_ON && !terminated) {
                processBrightnessRunner.invalidateCache()
                val wakeEpoch = canLightCoordinator.currentEpoch()
                appScope.launch { readInitialHeadlightStateWithEpoch(wakeEpoch) }
                if (::obdBleManager.isInitialized) obdBleManager.onSystemWake()
                TelemetryService.rebindOnWake(this@LacettiApp)
            }
        }
    }

    private val postFrameInitFallback = Runnable { runPostFrameSystemInit() }
    private val postFrameIdleHandler = MessageQueue.IdleHandler { runPostFrameSystemInit(); false }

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

    override fun onLocationFixedForPolicies(lat: Double, lon: Double, monotonicMs: Long) {
        if (!isValidGeoCoord(lat, lon)) return
        routeRepository.onLocationFix(lat, lon, monotonicMs)
        val t = telemetryHub.state.value
        if (::tier2Runtime.isInitialized) tier2Runtime.onTelemetrySample(lat, lon, t.speedKmh, t.hasFix, System.currentTimeMillis())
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
            } catch (_: Throwable) { }
        }
    }

    private fun applyCanLightEvent(event: CanLightEvent) { canLightCoordinator.applyLiveEvent(event) }
    private fun readSystemIntSetting(key: String): Int? = runCatching { Settings.System.getInt(contentResolver, key) }.getOrNull()
    private fun readSecureIntSetting(key: String): Int? = runCatching { Settings.Secure.getInt(contentResolver, key) }.getOrNull()

    private fun writeSystemBrightnessBlocking(systemValue: Int): Boolean = runCatching {
        val resolver = contentResolver
        val modeOk = readSystemIntSetting(Settings.System.SCREEN_BRIGHTNESS_MODE) == Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL ||
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        val valOk = readSystemIntSetting(Settings.System.SCREEN_BRIGHTNESS) == systemValue ||
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, systemValue)
        modeOk && valOk
    }.getOrDefault(false)

    override fun onCreate() {
        super.onCreate()
        val readyMono = SystemClock.elapsedRealtime() + COLD_BOOT_WEATHER_DELAY_MS
        weatherPolicyGate = WeatherRefreshPolicyGate(readyMono, WEATHER_TRIGGER_INTERVAL_MS, WEATHER_TRIGGER_DISPLACEMENT_M)
        prefsStore = PrefsStore(this)
        val initialPrefs = prefsStore.state.value
        tier2Runtime = DriveDeckTier2Runtime(this, appScope, initialPrefs.coldBootVolumeCapPct)
        tier2Runtime.applyColdBootVolumeCapOnce(initialPrefs.coldBootVolumeCapPct)
        routeRepository = RouteRepository(filesDir, appScope, onRouteError = { msg -> postCockpitNotice(msg, isError = true) })
        weatherRepository = WeatherRepository(this, prefsStore)
        appCatalog = AppCatalogRepository(this)
        val initialBtGranted = hasBluetoothConnectPermission()
        refreshObdPermissionDenied(initialPrefs.obdLiveEnabled, initialBtGranted)
        obdBleManager = ObdBleManager(this, initialPrefs.obdLiveEnabled && initialBtGranted)
        if (initialPrefs.obdLiveEnabled) syncObdPollingDemand()
        softChimePlayer = SoftChimePlayer(this)
        telemetryHub = TelemetryHub(prefsStore) { obdBleManager.state.value.engineRunningForMotoHours }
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
        if (initialPrefs.themeOverride == ThemeOverrideMode.AUTO) {
            initialHeadlightChecked = true
            readInitialHeadlightState()
        }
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
        runCatching { Looper.myQueue().addIdleHandler(postFrameIdleHandler) }
        mainHandler.postDelayed(postFrameInitFallback, POST_FRAME_INIT_FALLBACK_MS)
    }

    private fun runPostFrameSystemInit() {
        if (terminated || postFrameInitDone) return
        postFrameInitDone = true
        runCatching { Looper.myQueue().removeIdleHandler(postFrameIdleHandler) }
        mainHandler.removeCallbacks(postFrameInitFallback)
        if (!initialHeadlightChecked && telemetryHub.state.value.canHeadlightsOn == null) {
            initialHeadlightChecked = true
            readInitialHeadlightState()
        }
        appCatalog.registerPackageReceiver()
        radioController.register()
        navMediaHub.registerLegacyMediaReceiver()
        registerCanLightReceiver()
        registerTimeChangeReceiver()
        registerDayNightSettingsObserver()
        appScope.launch(Dispatchers.IO) { runCatching { ProfileInstaller.writeProfile(this@LacettiApp) } }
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
        } catch (t: Throwable) { Log.w(TAG, "registerCanLightReceiver failed: ${t.javaClass.simpleName}") }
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
        } catch (t: Throwable) { Log.w(TAG, "registerTimeChangeReceiver failed: ${t.javaClass.simpleName}") }
    }

    private fun unregisterTimeChangeReceiver() {
        if (!timeChangeReceiverRegistered) return
        runCatching { unregisterReceiver(timeChangeReceiver) }; timeChangeReceiverRegistered = false
    }

    private fun registerObserverSafe(uri: Uri?, obs: ContentObserver, label: String): Boolean {
        if (uri == null) return false
        return try { contentResolver.registerContentObserver(uri, false, obs); true }
        catch (t: Throwable) { Log.w(TAG, "register $label failed: ${t.javaClass.simpleName}"); false }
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
        } catch (_: Throwable) { }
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

    override fun onLowMemory() { super.onLowMemory(); onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE) }
    override fun flushPersistedState(timeoutMs: Long) { if (::prefsStore.isInitialized) prefsStore.flush(timeoutMs) }

    override fun onTerminate() {
        terminated = true
        runCatching { Looper.myQueue().removeIdleHandler(postFrameIdleHandler) }
        runCatching { mainHandler.removeCallbacksAndMessages(null) }
        if (::telemetryHub.isInitialized) telemetryHub.syncLifetimeCounters()
        if (::prefsStore.isInitialized) prefsStore.flush(1_500L)
        if (::tier2Runtime.isInitialized) tier2Runtime.close()
        if (::obdBleManager.isInitialized) obdBleManager.close()
        if (::softChimePlayer.isInitialized) softChimePlayer.release()
        if (::routeRepository.isInitialized) routeRepository.close()
        if (::tileRepository.isInitialized) tileRepository.close()
        if (::weatherRepository.isInitialized) weatherRepository.close()
        unregisterDayNightSettingsObserver(); unregisterTimeChangeReceiver(); unregisterCanLightReceiver()
        if (::radioController.isInitialized) radioController.unregister()
        if (::navMediaHub.isInitialized) navMediaHub.unregisterLegacyMediaReceiver()
        if (::appCatalog.isInitialized) appCatalog.close()
        appScope.cancel(); super.onTerminate()
    }

    companion object {
        private const val TAG = "LacettiApp"
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val POST_FRAME_INIT_FALLBACK_MS = 500L; private const val COLD_BOOT_CATALOG_DELAY_MS = 2_000L
        private const val COLD_BOOT_WEATHER_DELAY_MS = 3_000L; private const val WEATHER_TRIGGER_INTERVAL_MS = 60_000L
        private const val WEATHER_TRIGGER_DISPLACEMENT_M = 5_000.0; private const val MAX_OUTBOUND_URI_LEN = 2_048
        private const val YANDEX_MAPS_PACKAGE = "ru.yandex.yandexmaps"; private const val YANDEX_NAVI_PACKAGE = "ru.yandex.yandexnavi"

        internal fun isZLinkPackage(packageName: String): Boolean = QuickApp.forPackage(packageName) == QuickApp.ZLINK
        internal fun resolveZLinkLabel(packageName: String): String? = QuickApp.friendlyLabelOverride(packageName)
        internal fun isObdBluetoothPermissionDenied(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): Boolean =
            ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).isDenied
        internal fun shouldPromptObdBluetoothConnect(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): Boolean =
            ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).shouldRequest

        internal fun resolveInitialHeadlightEvent(headlamp: Int?, lampletState: Int?, themeMode: Int?): CanLightEvent {
            val h = DayNightController.parseHeadlampSetting(headlamp)
            val l = DayNightController.parseLampletStateSetting(lampletState)
            return when {
                h == CanLightEvent.SetNight(true) || l == CanLightEvent.SetNight(true) -> CanLightEvent.SetNight(true)
                h == CanLightEvent.SetNight(false) || l == CanLightEvent.SetNight(false) -> CanLightEvent.SetNight(false)
                themeMode == null || themeMode < 0 -> CanLightEvent.Ignore
                themeMode == 0 -> CanLightEvent.ReleaseOverride
                else -> DayNightController.parseThemeModeSetting(themeMode)
            }
        }

        private fun isValidGeoCoord(lat: Double, lon: Double): Boolean =
            lat.isFinite() && lon.isFinite() && lat in -85.05..85.05 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

        internal fun resolveBestWeatherCoords(telemetry: TelemetryState, bgLat: Double, bgLon: Double): Pair<Double, Double> = when {
            isValidGeoCoord(telemetry.lat, telemetry.lon) && (telemetry.hasFix || telemetry.lastFixEpochMs > 0L) -> telemetry.lat to telemetry.lon
            isValidGeoCoord(bgLat, bgLon) -> bgLat to bgLon
            isValidGeoCoord(telemetry.lat, telemetry.lon) -> telemetry.lat to telemetry.lon
            else -> LauncherPrefs.DEFAULT_LAT_KEMEROVO to LauncherPrefs.DEFAULT_LON_KEMEROVO
        }

        internal fun computeCalibratedKm(
            currentKm: Double, valueKm: Double, isDelta: Boolean, maxKm: Double = MaintenanceConfig.MAX_ODOMETER_KM
        ): Double? {
            if (!valueKm.isFinite()) return null
            val safeMax = if (maxKm.isFinite() && maxKm > 0.0) maxKm else MaintenanceConfig.MAX_ODOMETER_KM
            if (!isDelta) return valueKm.coerceIn(0.0, safeMax)
            val base = if (currentKm.isFinite()) currentKm.coerceIn(0.0, safeMax) else 0.0
            return when {
                valueKm >= safeMax - base -> safeMax
                valueKm <= -base -> 0.0
                else -> (base + valueKm).coerceIn(0.0, safeMax)
            }
        }

        internal fun computeAppRequestedObdPids(prefs: LauncherPrefs, includeNightHighway: Boolean = false): Set<ObdPid> {
            val visibleWidgets = prefs.slotsForCurrentSkin().asSequence().filter { it.visible }.mapTo(HashSet()) { it.type }
            val safety = prefs.safetyAlerts
            val coPilotNeedsSpeed = safety.overspeedChimeEnabled || safety.fatigueIntervalMinutes > 0 || safety.hideEditControlsWhileDriving
            return WidgetMetricsEngine.computeRequestedObdPids(visibleWidgets, prefs.widgetPrefs, coPilotNeedsSpeed || includeNightHighway)
        }

        internal fun executeQuickAppLaunch(
            target: QuickApp, launchQuick: (QuickApp) -> Boolean, launchPkg: (String) -> Boolean,
            onRadioOpened: () -> Unit, onExternalAudioFocus: () -> Unit, onYieldScanner: () -> Unit, onResumeObd: () -> Unit
        ): Boolean {
            if (target == QuickApp.CAR_SCANNER) onYieldScanner()
            val launched = if (target == QuickApp.ZLINK) launchQuick(QuickApp.ZLINK) || QuickApp.ZLINK.candidates.any(launchPkg) else launchQuick(target)
            when {
                target == QuickApp.RADIO && launched -> onRadioOpened()
                target == QuickApp.ZLINK && launched -> onExternalAudioFocus()
                target == QuickApp.CAR_SCANNER && !launched -> onResumeObd()
            }
            return launched
        }

        internal fun executePackageLaunch(
            packageName: String, launchForPkg: (String) -> QuickApp?, launchPkg: (String) -> Boolean, launchQuick: (QuickApp) -> Boolean,
            onRadioOpened: () -> Unit, onExternalAudioFocus: () -> Unit, onYieldScanner: () -> Unit, onResumeObd: () -> Unit
        ): QuickApp? {
            val isScanner = QuickApp.forPackage(packageName) == QuickApp.CAR_SCANNER
            if (isScanner) onYieldScanner()
            val launchedKind = if (QuickApp.forPackage(packageName) == QuickApp.ZLINK) {
                val direct = launchForPkg(packageName)
                when {
                    direct != null -> direct
                    launchPkg(packageName) || launchQuick(QuickApp.ZLINK) ||
                        QuickApp.ZLINK.candidates.any { it != packageName && launchPkg(it) } -> QuickApp.ZLINK
                    else -> null
                }
            } else {
                launchForPkg(packageName)
            }
            when {
                launchedKind == QuickApp.RADIO -> onRadioOpened()
                launchedKind == QuickApp.ZLINK -> onExternalAudioFocus()
                isScanner && launchedKind == null -> onResumeObd()
            }
            return launchedKind
        }

        internal fun resolveCanLightBroadcast(
            action: String?, extraProvider: (String) -> Any?, readHeadlamp: () -> Int?, readThemeMode: () -> Int?
        ): CanLightEvent = when (action) {
            "xy.android.headlamp.on" -> CanLightEvent.SetNight(true)
            "xy.android.headlamp.off" -> CanLightEvent.SetNight(false)
            "xy.auto.canbus.light" -> DayNightController.parseCanLightSignal(action = action, lightExtra = extraProvider("light"), stateExtra = extraProvider("state"))
            "xy.xygala.lamplet" -> {
                val primary = DayNightController.parseCanLightSignal(action = action, lampletStateExtra = extraProvider("lamplet_state"))
                if (primary != CanLightEvent.Ignore) primary else {
                    val secondary = DayNightController.parseCanLightSignal(action = action, lampletStateExtra = extraProvider("Lamplet_state"))
                    if (secondary != CanLightEvent.Ignore) secondary else DayNightController.parseHeadlampSetting(readHeadlamp())
                }
            }
            "xy.android.action.update_theme" -> {
                val snake = extraProvider("is_night"); val camel = extraProvider("isNight"); val theme = extraProvider("theme")
                val p1 = DayNightController.parseCanLightSignal(action = action, isNightSnakeExtra = snake, isNightCamelExtra = camel, themeIntExtra = theme, settingsThemeMode = 1)
                val p2 = DayNightController.parseCanLightSignal(action = action, isNightSnakeExtra = snake, isNightCamelExtra = camel, themeIntExtra = theme, settingsThemeMode = 2)
                if (p1 == p2) p1 else DayNightController.parseThemeModeSetting(readThemeMode())
            }
            else -> CanLightEvent.Ignore
        }

        internal fun isTrustedNavCreatorPackage(creatorPackage: String?): Boolean =
            creatorPackage != null && creatorPackage in YandexNavParser.NAV_PACKAGES

        internal fun resolveYandexViewTarget(uriString: String?): Pair<String, String>? {
            if (uriString.isNullOrBlank() || uriString.length > MAX_OUTBOUND_URI_LEN) return null
            if (uriString.any { it < ' ' || it == '\u007F' }) return null
            return when {
                uriString.startsWith("yandexmaps://", ignoreCase = true) -> uriString to YANDEX_MAPS_PACKAGE
                uriString.startsWith("yandexnavi://", ignoreCase = true) -> uriString to YANDEX_NAVI_PACKAGE
                uriString.startsWith("dgis://", ignoreCase = true) -> uriString to "ru.dublgis.dgismobile"
                else -> null
            }
        }

        private fun currentClockTick(): ClockTick = ClockTick(System.currentTimeMillis() / 60_000L, TimeZone.getDefault().id)
        fun from(context: Context): LacettiApp = context.applicationContext as LacettiApp
    }
}
