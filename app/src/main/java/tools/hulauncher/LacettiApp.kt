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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.math.round
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.BackupOutcome
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.TileRepository
import tools.hulauncher.data.WeatherRepository
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.domain.YandexNavParser
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.ObdBleManager
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.SafetyCoPilotRuntime
import tools.hulauncher.service.ServiceHost
import tools.hulauncher.service.SoftChimePlayer
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.service.TelemetryService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clean Application container owning all process-scoped singletons and ROM broadcast receivers
 * for Lacetti Drive OS 3.0.
 *
 * Implements [ServiceHost] so Android services in `tools.hulauncher.service` stay decoupled from
 * `LacettiApp` and `R`, and hosts app-level cross-cutting policies (weather refresh throttling,
 * Radio↔Media audio-focus coordination, deferred cold-boot catalog scan).
 */
class LacettiApp : Application(), ServiceHost {
    lateinit var prefsStore: PrefsStore
        private set
    lateinit var tileRepository: TileRepository
        private set
    lateinit var weatherRepository: WeatherRepository
        private set
    lateinit var appCatalog: AppCatalogRepository
        private set
    override lateinit var telemetryHub: TelemetryHub
        private set
    override lateinit var navMediaHub: NavMediaHub
        private set
    lateinit var radioController: RadioController
        private set
    lateinit var obdBleManager: ObdBleManager
        private set
    lateinit var softChimePlayer: SoftChimePlayer
        private set
    lateinit var safetyCoPilot: SafetyCoPilotRuntime
        private set
    lateinit var routeRepository: RouteRepository
        private set

    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _clockTick = MutableStateFlow(currentClockTick())
    val clockTickFlow: StateFlow<ClockTick> = _clockTick.asStateFlow()

    fun refreshClockTick() {
        val next = currentClockTick()
        if (_clockTick.value != next) {
            _clockTick.value = next
        }
    }

    private val coldBootAutoLaunchPending = AtomicBoolean(true)

    override val notifAppName: String get() = getString(R.string.app_name)
    override val notifChannelName: String get() = getString(R.string.gps_channel_name)
    override val notifGpsText: String get() = getString(R.string.gps_notif_text)
    override val notifSmallIconRes: Int get() = R.mipmap.ic_launcher

    @Volatile
    private var coldBootReadyMonoMs: Long = 0L

    /** Consumes the one-shot cold-boot auto-launch flag unconditionally so later Activity recreations never re-fire. */
    fun consumeColdBootAutoLaunch(): QuickApp? {
        if (!coldBootAutoLaunchPending.compareAndSet(true, false)) return null
        return when (prefsStore.state.value.autoLaunchTarget) {
            AutoLaunchTarget.YANDEX_MAPS -> QuickApp.YANDEX_MAPS
            AutoLaunchTarget.YANDEX_MUSIC -> QuickApp.YANDEX_MUSIC
            AutoLaunchTarget.ZLINK -> QuickApp.ZLINK
            AutoLaunchTarget.NONE -> null
        }
    }

    fun refreshWeatherIfReady() {
        if (SystemClock.elapsedRealtime() >= coldBootReadyMonoMs) {
            val bg = prefsStore.background
            weatherRepository.refreshIfStale(bg.lastLat, bg.lastLon)
        }
    }

    fun launchQuickApp(target: QuickApp): Boolean {
        if (target == QuickApp.CAR_SCANNER) {
            obdBleManager.yieldForExternalScanner()
        }
        val launched = appCatalog.launch(target)
        when {
            target == QuickApp.RADIO && launched -> radioController.onRadioAppOpened()
            target == QuickApp.CAR_SCANNER && !launched -> obdBleManager.onLauncherResumed()
        }
        return launched
    }

    fun launchPackage(packageName: String): QuickApp? {
        val isScanner = QuickApp.forPackage(packageName) == QuickApp.CAR_SCANNER
        if (isScanner) {
            obdBleManager.yieldForExternalScanner()
        }
        val launchedKind = appCatalog.launchForPackage(packageName)
        when {
            launchedKind == QuickApp.RADIO -> radioController.onRadioAppOpened()
            isScanner && launchedKind == null -> obdBleManager.onLauncherResumed()
        }
        return launchedKind
    }

    fun clearActiveRoute() {
        routeRepository.clearRoute()
    }

    fun openActiveRouteInYandex(preferExplicitUri: Boolean = false, destLat: Double? = null, destLon: Double? = null): Boolean {
        val contentIntent = if (preferExplicitUri) null else navMediaHub.currentNavContentIntent()
        if (contentIntent != null &&
            isTrustedNavCreatorPackage(runCatching { contentIntent.creatorPackage }.getOrNull()) &&
            runCatching { contentIntent.send(); true }.getOrDefault(false)
        ) {
            return true
        }
        val t = telemetryHub.state.value
        val curLat = t.lat.takeIf { t.hasFix && it.isFinite() }
        val curLon = t.lon.takeIf { t.hasFix && it.isFinite() }
        val hasDest = destLat != null && destLon != null
        val mapsUri = if (hasDest) YandexLinkParser.buildYandexMapsRouteUri(curLat, curLon, destLat, destLon).ifEmpty { null }
            else routeRepository.buildYandexMapsUri(curLat, curLon)
        if (mapsUri != null) {
            if (launchViewUri(mapsUri)) return true
            val naviUri = if (hasDest) YandexLinkParser.buildYandexNaviRouteUri(curLat, curLon, destLat, destLon).ifEmpty { null }
                else routeRepository.buildYandexNaviUri(curLat, curLon)
            if (naviUri != null && launchViewUri(naviUri)) return true
        }
        return launchQuickApp(QuickApp.YANDEX_MAPS)
    }

    private fun launchViewUri(uriString: String): Boolean {
        val (safeUri, targetPkg) = resolveYandexViewTarget(uriString) ?: return false
        return runCatching {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(safeUri))
                    .setPackage(targetPkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
    }

    fun hasBluetoothConnectPermission(): Boolean =
        MainActivity.hasObdBluetoothConnectPermission(
            sdkInt = Build.VERSION.SDK_INT,
            granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        )

    fun setObdLiveEnabled(enabled: Boolean) {
        prefsStore.updatePrefs { it.copy(obdLiveEnabled = enabled) }
        syncObdPollingDemand()
        obdBleManager.setEnabled(enabled && hasBluetoothConnectPermission())
    }

    /**
     * Pushes optional Mode 01 PIDs demanded by visible widgets, Night Highway, and active Safety Co-Pilot
     * to [obdBleManager], always retaining `ENGINE_RPM` and `MIL_STATUS`.
     */
    fun syncObdPollingDemand(includeNightHighway: Boolean = false) {
        val prefs = prefsStore.state.value
        val visibleWidgets = prefs.slotsForCurrentSkin().asSequence().filter { it.visible }.mapTo(HashSet()) { it.type }
        if (includeNightHighway) visibleWidgets.add(WidgetType.SPEEDOMETER)
        val safety = prefs.safetyAlerts
        val coPilotNeedsSpeed = safety.overspeedChimeEnabled ||
            safety.fatigueIntervalMinutes > 0 ||
            safety.hideEditControlsWhileDriving
        obdBleManager.setRequestedPids(
            WidgetMetricsEngine.computeRequestedObdPids(visibleWidgets, prefs.widgetPrefs, coPilotNeedsSpeed)
        )
    }

    fun markMaintenanceDone(kind: MaintenanceItemKind = MaintenanceItemKind.OIL) {
        telemetryHub.syncLifetimeCounters()
        val t = telemetryHub.state.value
        prefsStore.updatePrefs { cur ->
            cur.copy(
                maintenanceConfig = ServiceSchedule.markItemDone(
                    config = cur.maintenanceConfig,
                    kind = kind,
                    gpsAccumulatedKm = t.lifetimeGpsKm,
                    totalEngineSeconds = t.lifetimeEngineSec
                )
            )
        }
    }

    fun calibrateOdometerKm(valueKm: Double, isDelta: Boolean) {
        if (!valueKm.isFinite()) return
        if (!isDelta) telemetryHub.syncLifetimeCounters()
        val t = telemetryHub.state.value
        prefsStore.updatePrefs { cur ->
            val desired = if (isDelta) {
                MaintenanceTracker.computeStatus(cur.maintenanceConfig, t.lifetimeGpsKm, t.lifetimeEngineSec).totalOdometerKm + valueKm
            } else {
                valueKm
            }
            cur.copy(
                maintenanceConfig = MaintenanceTracker.withDisplayedOdometerKm(
                    config = cur.maintenanceConfig,
                    gpsAccumulatedKm = t.lifetimeGpsKm,
                    desiredDisplayedOdoKm = desired.coerceAtLeast(0.0)
                )
            )
        }
    }

    fun calibrateServiceDoneKm(
        valueKm: Double,
        isDelta: Boolean,
        kind: MaintenanceItemKind = MaintenanceItemKind.OIL
    ) {
        if (!valueKm.isFinite()) return
        if (!isDelta) telemetryHub.syncLifetimeCounters()
        val t = telemetryHub.state.value
        prefsStore.updatePrefs { cur ->
            val targetDone = if (isDelta) {
                val currentDone = ServiceSchedule.computeItems(
                    cur.maintenanceConfig,
                    t.lifetimeGpsKm,
                    t.lifetimeEngineSec
                ).firstOrNull { it.kind == kind }?.doneKm ?: 0.0
                currentDone + valueKm
            } else {
                valueKm
            }
            cur.copy(
                maintenanceConfig = ServiceSchedule.withItemDoneKm(
                    config = cur.maintenanceConfig,
                    kind = kind,
                    gpsAccumulatedKm = t.lifetimeGpsKm,
                    alreadyDrivenKm = targetDone.coerceAtLeast(0.0)
                )
            )
        }
    }

    suspend fun runSettingsBackup(op: BackupOp): String = withContext(Dispatchers.IO + NonCancellable) {
        if (op == BackupOp.EXPORT) {
            telemetryHub.syncLifetimeCounters()
        }
        when (val outcome = prefsStore.runBackup(op)) {
            is BackupOutcome.Exported -> {
                val loc = if (outcome.isExternalSd) "SD" else "память"
                "Сохранено на $loc ✓ (${outcome.file.name})"
            }
            is BackupOutcome.Imported -> {
                val snapshot = outcome.snapshot
                telemetryHub.syncLifetimeCounters(
                    restoreGpsKm = snapshot.totalGpsDistanceKm,
                    restoreEngineSec = snapshot.totalEngineSeconds
                )
                radioController.reloadPresets(snapshot.radioPresetsTenths)
                appCatalog.preloadIcons(snapshot.pinnedPackages)
                syncObdPollingDemand()
                obdBleManager.setEnabled(snapshot.obdLiveEnabled && hasBluetoothConnectPermission())
                val loc = if (outcome.isExternalSd) "SD" else "памяти"
                "Восстановлено с $loc ✓"
            }
            is BackupOutcome.Failed -> outcome.reasonRu
        }
    }

    private val weatherPolicyLock = Any()
    private var lastWeatherTriggerMonoMs = 0L
    private var lastWeatherLat = Double.NaN
    private var lastWeatherLon = Double.NaN

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var terminated = false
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
            refreshClockTick()
            if (intent?.action == Intent.ACTION_SCREEN_ON && !terminated) {
                appScope.launch { readInitialHeadlightState() }
                if (::obdBleManager.isInitialized) obdBleManager.onSystemWake()
                TelemetryService.rebindOnWake(this@LacettiApp)
            }
        }
    }

    private val postFrameInitFallback = Runnable { runPostFrameSystemInit() }

    private val postFrameIdleHandler = MessageQueue.IdleHandler {
        runPostFrameSystemInit()
        false
    }

    private val deferredCatalogReload = Runnable {
        if (terminated) return@Runnable
        if (pendingPinnedPreload) {
            pendingPinnedPreload = false
            runCatching { appCatalog.preloadIcons(prefsStore.state.value.pinnedPackages) }
        }
        runCatching { appCatalog.reloadApps() }
    }

    private val deferredWeatherRefresh = Runnable {
        if (terminated) return@Runnable
        runCatching {
            val bg = prefsStore.background
            weatherRepository.refreshIfStale(bg.lastLat, bg.lastLon)
        }
    }

    override fun onLocationFixedForPolicies(lat: Double, lon: Double, monotonicMs: Long) {
        if (!lat.isFinite() || !lon.isFinite() ||
            lat !in -85.05..85.05 || lon !in -180.0..180.0 ||
            (lat == 0.0 && lon == 0.0)
        ) {
            return
        }
        routeRepository.onLocationFix(lat, lon, monotonicMs)
        if (monotonicMs < coldBootReadyMonoMs) return
        val shouldRefreshWeather = synchronized(weatherPolicyLock) {
            val timeElapsed = lastWeatherTriggerMonoMs == 0L ||
                (monotonicMs - lastWeatherTriggerMonoMs) >= WEATHER_TRIGGER_INTERVAL_MS
            val movedFar = lastWeatherLat.isFinite() && lastWeatherLon.isFinite() &&
                TileCoordMath.haversineMeters(lastWeatherLat, lastWeatherLon, lat, lon) >= WEATHER_TRIGGER_DISPLACEMENT_M
            if (timeElapsed || movedFar) {
                lastWeatherTriggerMonoMs = monotonicMs
                lastWeatherLat = lat
                lastWeatherLon = lon
                true
            } else {
                false
            }
        }
        if (shouldRefreshWeather) {
            weatherRepository.refreshIfStale(lat, lon)
        }
    }

    // Dedicated change-only ContentObservers (no startup read, immune to OEM Android 9 null/base URI callbacks)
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
    // Settings.System "Lamplet_state" uses +1 offset: 1=Day, 2=Night (broadcast "lamplet_state" uses 0/1)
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
                        if (!extrasLoaded) {
                            extrasLoaded = true
                            cachedExtras = intent.extras
                        }
                        cachedExtras?.get(key)
                    },
                    readHeadlamp = { readSystemIntSetting("Headlamp") },
                    readThemeMode = { readSecureIntSetting("theme_mode") }
                )
                applyCanLightEvent(event)
            } catch (_: Throwable) {
                // Guard against malformed / BadParcelableException intents
            }
        }
    }

    private fun applyCanLightEvent(event: CanLightEvent) {
        when (event) {
            is CanLightEvent.SetNight -> telemetryHub.onCanHeadlightsChanged(event.isNight)
            CanLightEvent.ReleaseOverride -> telemetryHub.onCanHeadlightsChanged(null)
            CanLightEvent.Ignore -> Unit
        }
    }

    private fun readSystemIntSetting(key: String): Int? =
        runCatching { Settings.System.getInt(contentResolver, key) }.getOrNull()

    private fun readSecureIntSetting(key: String): Int? =
        runCatching { Settings.Secure.getInt(contentResolver, key) }.getOrNull()

    override fun onCreate() {
        super.onCreate()
        coldBootReadyMonoMs = SystemClock.elapsedRealtime() + COLD_BOOT_WEATHER_DELAY_MS

        prefsStore = PrefsStore(this)
        val initialPrefs = prefsStore.state.value
        routeRepository = RouteRepository(filesDir, appScope)
        weatherRepository = WeatherRepository(this, prefsStore)
        appCatalog = AppCatalogRepository(this)
        obdBleManager = ObdBleManager(
            context = this,
            initialEnabled = initialPrefs.obdLiveEnabled && hasBluetoothConnectPermission()
        )
        if (initialPrefs.obdLiveEnabled) {
            syncObdPollingDemand()
        }
        softChimePlayer = SoftChimePlayer()
        telemetryHub = TelemetryHub(
            prefsStore = prefsStore,
            engineRunningProvider = { obdBleManager.state.value.engineRunningForMotoHours }
        )
        safetyCoPilot = SafetyCoPilotRuntime(softChimePlayer, SystemClock::elapsedRealtime)
        safetyCoPilot.startCollecting(appScope, telemetryHub.state, obdBleManager.state, prefsStore.state)
        navMediaHub = NavMediaHub(
            context = this,
            onLaunchPreferredMusic = { appCatalog.launch(QuickApp.YANDEX_MUSIC) },
            onBtStartedPlaying = { if (::radioController.isInitialized) radioController.onExternalAudioTookFocus() }
        )
        radioController = RadioController(
            context = this,
            prefsStore = prefsStore,
            onStartedPlaying = { if (::navMediaHub.isInitialized) navMediaHub.onExternalAudioTookFocus() }
        )

        // Read initial CAN headlight state synchronously only in AUTO mode so TileRepository starts on the right palette
        if (initialPrefs.themeOverride == ThemeOverrideMode.AUTO) {
            initialHeadlightChecked = true
            readInitialHeadlightState()
        }
        tileRepository = TileRepository(
            context = this,
            userAgent = "DriveDeckOS/${BuildConfig.VERSION_NAME}",
            initialNight = resolveInitialIsNight(initialPrefs.themeOverride)
        )

        // Preload pinned icons at T=0 only when PINNED_APPS is visible on the active skin; otherwise defer to T+2s
        val pinnedVisible = initialPrefs.slotsForCurrentSkin().any {
            it.visible && it.type == WidgetType.PINNED_APPS
        }
        if (pinnedVisible) {
            appCatalog.preloadIcons(initialPrefs.pinnedPackages)
        } else {
            appCatalog.updatePinnedSet(initialPrefs.pinnedPackages)
            pendingPinnedPreload = true
        }
        mainHandler.postDelayed(deferredCatalogReload, COLD_BOOT_CATALOG_DELAY_MS)
        schedulePostFrameSystemInit()

        // Defer initial weather network refresh by 3s so cold-boot CPU/IO prioritizes first frame & MBTiles mount
        mainHandler.postDelayed(deferredWeatherRefresh, COLD_BOOT_WEATHER_DELAY_MS)
    }

    private fun resolveInitialIsNight(overrideMode: ThemeOverrideMode): Boolean {
        val bg = prefsStore.background
        val instant = Instant.ofEpochMilli(_clockTick.value.minuteEpoch * 60_000L)
        val utc = instant.atZone(ZoneOffset.UTC)
        val local = instant.atZone(ZoneId.systemDefault())
        return DayNightController.resolve(
            overrideMode = overrideMode,
            canHeadlightsOn = telemetryHub.state.value.canHeadlightsOn,
            latDeg = round(bg.lastLat * 10.0) / 10.0,
            lonDeg = round(bg.lastLon * 10.0) / 10.0,
            utcDayOfYear = utc.dayOfYear,
            utcHours = utc.hour + utc.minute / 60.0,
            localHourOfDay = local.hour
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
        appScope.launch(Dispatchers.IO) {
            runCatching { ProfileInstaller.writeProfile(this@LacettiApp) }
        }
    }

    private fun registerCanLightReceiver() {
        if (canLightReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction("xy.auto.canbus.light")
            addAction("xy.xygala.lamplet")
            addAction("xy.android.headlamp.on")
            addAction("xy.android.headlamp.off")
            addAction("xy.android.action.update_theme")
        }
        try {
            ContextCompat.registerReceiver(this, canLightReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            canLightReceiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "registerCanLightReceiver failed: ${t.javaClass.simpleName}")
        }
    }

    private fun unregisterCanLightReceiver() {
        if (!canLightReceiverRegistered) return
        runCatching { unregisterReceiver(canLightReceiver) }
        canLightReceiverRegistered = false
    }

    private fun registerTimeChangeReceiver() {
        if (timeChangeReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        try {
            ContextCompat.registerReceiver(this, timeChangeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            timeChangeReceiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "registerTimeChangeReceiver failed: ${t.javaClass.simpleName}")
        }
    }

    private fun unregisterTimeChangeReceiver() {
        if (!timeChangeReceiverRegistered) return
        runCatching { unregisterReceiver(timeChangeReceiver) }
        timeChangeReceiverRegistered = false
    }

    private fun registerObserverSafe(uri: Uri?, obs: ContentObserver, label: String): Boolean {
        if (uri == null) return false
        return try {
            contentResolver.registerContentObserver(uri, false, obs)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "register $label failed: ${t.javaClass.simpleName}")
            false
        }
    }

    private fun registerDayNightSettingsObserver() {
        if (!headlampObserverRegistered) {
            headlampObserverRegistered = registerObserverSafe(Settings.System.getUriFor("Headlamp"), headlampObserver, "headlampObserver")
        }
        if (!lampletStateObserverRegistered) {
            lampletStateObserverRegistered = registerObserverSafe(Settings.System.getUriFor("Lamplet_state"), lampletStateObserver, "lampletStateObserver")
        }
        if (!themeModeObserverRegistered) {
            themeModeObserverRegistered = registerObserverSafe(Settings.Secure.getUriFor("theme_mode"), themeModeObserver, "themeModeObserver")
        }
    }

    private fun unregisterDayNightSettingsObserver() {
        if (headlampObserverRegistered) { runCatching { contentResolver.unregisterContentObserver(headlampObserver) }; headlampObserverRegistered = false }
        if (lampletStateObserverRegistered) { runCatching { contentResolver.unregisterContentObserver(lampletStateObserver) }; lampletStateObserverRegistered = false }
        if (themeModeObserverRegistered) { runCatching { contentResolver.unregisterContentObserver(themeModeObserver) }; themeModeObserverRegistered = false }
    }

    /**
     * Reads the initial headlight state at cold boot so the first DayNight resolution sees the
     * correct CAN tier instead of defaulting to null. Uses Night-first precedence across
     * Settings.System `Headlamp` and `Lamplet_state` (+1 offset: 1=Day, 2=Night), falling back
     * to Settings.Secure `theme_mode` when both System settings are absent.
     */
    private fun readInitialHeadlightState() {
        try {
            val headlampEvent = DayNightController.parseHeadlampSetting(readSystemIntSetting("Headlamp"))
            val lampletEvent = DayNightController.parseLampletStateSetting(readSystemIntSetting("Lamplet_state"))
            when {
                headlampEvent == CanLightEvent.SetNight(true) || lampletEvent == CanLightEvent.SetNight(true) ->
                    applyCanLightEvent(CanLightEvent.SetNight(true))
                headlampEvent == CanLightEvent.SetNight(false) || lampletEvent == CanLightEvent.SetNight(false) ->
                    applyCanLightEvent(CanLightEvent.SetNight(false))
                else -> {
                    val themeEvent = DayNightController.parseThemeModeSetting(readSecureIntSetting("theme_mode"))
                    if (themeEvent is CanLightEvent.SetNight) {
                        applyCanLightEvent(themeEvent)
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                tileRepository.onTrimMemory(0f)
                appCatalog.onTrimMemory()
                if (::navMediaHub.isInitialized) navMediaHub.trimBitmaps()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                tileRepository.onTrimMemory(0.33f)
                appCatalog.onTrimMemory()
                if (::navMediaHub.isInitialized) navMediaHub.trimBitmaps()
            }
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                // Switching apps (e.g. to Yandex Maps): trim tile RAM by ~50% but keep launcher icons hot
                tileRepository.onTrimMemory(0.50f)
            }
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                // Foreground low-RAM warning: never blank visible launcher icons
                tileRepository.onTrimMemory(0.50f)
            }
        }
    }

    override fun onTerminate() {
        terminated = true
        runCatching { Looper.myQueue().removeIdleHandler(postFrameIdleHandler) }
        mainHandler.removeCallbacksAndMessages(null)
        telemetryHub.syncLifetimeCounters()
        obdBleManager.close()
        softChimePlayer.release()
        routeRepository.close()
        tileRepository.close()
        weatherRepository.close()
        unregisterDayNightSettingsObserver()
        unregisterTimeChangeReceiver()
        unregisterCanLightReceiver()
        radioController.unregister()
        navMediaHub.unregisterLegacyMediaReceiver()
        appCatalog.close()
        appScope.cancel()
        super.onTerminate()
    }

    companion object {
        private const val TAG = "LacettiApp"
        private const val POST_FRAME_INIT_FALLBACK_MS = 500L
        private const val COLD_BOOT_CATALOG_DELAY_MS = 2_000L
        private const val COLD_BOOT_WEATHER_DELAY_MS = 3_000L
        private const val WEATHER_TRIGGER_INTERVAL_MS = 60_000L
        private const val WEATHER_TRIGGER_DISPLACEMENT_M = 5_000.0
        private const val MAX_OUTBOUND_URI_LEN = 2_048
        private const val YANDEX_MAPS_PACKAGE = "ru.yandex.yandexmaps"
        private const val YANDEX_NAVI_PACKAGE = "ru.yandex.yandexnavi"

        internal fun resolveCanLightBroadcast(
            action: String?,
            extraProvider: (String) -> Any?,
            readHeadlamp: () -> Int?,
            readThemeMode: () -> Int?
        ): CanLightEvent = when (action) {
            "xy.android.headlamp.on" -> CanLightEvent.SetNight(true)
            "xy.android.headlamp.off" -> CanLightEvent.SetNight(false)
            "xy.auto.canbus.light" -> DayNightController.parseCanLightSignal(
                action = action,
                lightExtra = extraProvider("light"),
                stateExtra = extraProvider("state")
            )
            "xy.xygala.lamplet" -> {
                val primary = DayNightController.parseCanLightSignal(
                    action = action,
                    lampletStateExtra = extraProvider("lamplet_state")
                )
                if (primary != CanLightEvent.Ignore) {
                    primary
                } else {
                    val secondary = DayNightController.parseCanLightSignal(
                        action = action,
                        lampletStateExtra = extraProvider("Lamplet_state")
                    )
                    if (secondary != CanLightEvent.Ignore) {
                        secondary
                    } else {
                        DayNightController.parseHeadlampSetting(readHeadlamp())
                    }
                }
            }
            "xy.android.action.update_theme" -> {
                val snake = extraProvider("is_night")
                val camel = extraProvider("isNight")
                val theme = extraProvider("theme")
                val p1 = DayNightController.parseCanLightSignal(
                    action = action,
                    isNightSnakeExtra = snake,
                    isNightCamelExtra = camel,
                    themeIntExtra = theme,
                    settingsThemeMode = 1
                )
                val p2 = DayNightController.parseCanLightSignal(
                    action = action,
                    isNightSnakeExtra = snake,
                    isNightCamelExtra = camel,
                    themeIntExtra = theme,
                    settingsThemeMode = 2
                )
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
                else -> null
            }
        }

        private fun currentClockTick(): ClockTick = ClockTick(
            minuteEpoch = System.currentTimeMillis() / 60_000L,
            zoneId = TimeZone.getDefault().id
        )

        fun from(context: Context): LacettiApp = context.applicationContext as LacettiApp
    }
}
