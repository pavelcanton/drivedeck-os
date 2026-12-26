package tools.hulauncher

import android.Manifest
import android.app.ActivityManager
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import tools.hulauncher.automotive.NavDeepLinkProvider
import tools.hulauncher.automotive.TwoGisAndDeepLinkParser
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.ObdBluetoothPermissionPolicy
import tools.hulauncher.domain.ObdBluetoothPermissionState
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ScreenBrightnessController
import tools.hulauncher.service.TelemetryService

/**
 * Thin, lifecycle-safe Compose host Activity for Lacetti Drive OS 3.0.
 * Zero duplicate GPS listeners, zero WebView overhead, lazy crash-safe AppWidgetHost.
 */
class MainActivity : ComponentActivity() {
    private val app: LacettiApp get() = LacettiApp.from(this)

    private var appWidgetManagerState by mutableStateOf<AppWidgetManager?>(null)
    private var appWidgetHostState by mutableStateOf<AppWidgetHost?>(null)
    private var canWriteSystemBrightness by mutableStateOf(false)
    private var appWidgetHostListening = false
    private var activityStarted = false
    private val coldBootSyncGate = ColdBootSyncGate()
    private var pendingAppWidgetId: Int = -1
    private var awaitingWidgetResult: Boolean = false
    private var orphansReapedThisSession: Boolean = false
    private var hadStoragePermission: Boolean = false
    private var nightHighwayActive: Boolean = false
    private var lastEasyRemindStartMonoMs: Long = 0L
    private val homePressToken = mutableIntStateOf(0)
    private val resumeToken = mutableIntStateOf(0)

    private val runtimePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val locGranted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            if (locGranted) {
                TelemetryService.start(this, force = true)
            }
            val storageGranted = results[Manifest.permission.READ_EXTERNAL_STORAGE] == true ||
                results[Manifest.permission.WRITE_EXTERNAL_STORAGE] == true
            if (storageGranted) {
                hadStoragePermission = true
                app.tileRepository.rescanStorage()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Manifest.permission.BLUETOOTH_CONNECT in results) {
                val btGranted = results[Manifest.permission.BLUETOOTH_CONNECT] == true
                app.onBluetoothConnectPermissionResult(btGranted, includeNightHighway = nightHighwayActive)?.let { notice ->
                    app.cockpit.applyTier2Command(CockpitTier2Command.PostNotice(notice, isError = !btGranted))
                }
            }
        }

    @Deprecated("Required for AppWidget pick/configure survival across android:stateNotNeeded process death on API 26-29")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_PICK_APPWIDGET -> {
                awaitingWidgetResult = false
                handleAppWidgetPickResult(resultCode, data)
            }
            REQUEST_CONFIGURE_APPWIDGET -> {
                awaitingWidgetResult = false
                handleAppWidgetConfigureResult(resultCode, data)
            }
        }
    }

    private fun setPendingWidgetId(widgetId: Int) {
        pendingAppWidgetId = persistPendingWidgetIdWithBoundedFlush(
            widgetId = widgetId,
            persistId = app.cockpit::setPendingAppWidgetId,
            flushBounded = app.cockpit::flushPrefsBounded
        )
    }

    private fun cleanupAbandonedPendingWidgetIfNeeded() {
        if (awaitingWidgetResult || !coldBootSyncGate.consumePendingWidgetCleanup()) return
        if (isValidAppWidgetId(pendingAppWidgetId)) {
            val abandonedId = pendingAppWidgetId
            if (abandonedId != app.cockpit.prefsState.value.appWidgetId) {
                runCatching { appWidgetHostState?.deleteAppWidgetId(abandonedId) }
            }
            setPendingWidgetId(-1)
        }
    }

    @Suppress("DEPRECATION")
    private fun handleAppWidgetPickResult(resultCode: Int, data: Intent?) {
        val expectedId = pendingAppWidgetId
        val returnedId = extractAppWidgetId(data, expectedId)
        val info = if (resultCode == RESULT_OK && isValidAppWidgetId(expectedId) && returnedId == expectedId) {
            runCatching { appWidgetManagerState?.getAppWidgetInfo(returnedId) }.getOrNull()
        } else {
            null
        }
        if (info != null) {
            val configureComponent = info.configure
            if (configureComponent != null) {
                if (!isSafeAppWidgetConfigureComponent(info.provider?.packageName, configureComponent.packageName)) {
                    runCatching { appWidgetHostState?.deleteAppWidgetId(returnedId) }
                    setPendingWidgetId(-1)
                } else {
                    setPendingWidgetId(returnedId)
                    awaitingWidgetResult = true
                    val host = appWidgetHostState
                    val startedViaHost = if (host != null) {
                        runCatching {
                            host.startAppWidgetConfigureActivityForResult(
                                this,
                                returnedId,
                                0,
                                REQUEST_CONFIGURE_APPWIDGET,
                                null
                            )
                            true
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (!startedViaHost) {
                        val cfgIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
                            component = configureComponent
                            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, returnedId)
                        }
                        runCatching { startActivityForResult(cfgIntent, REQUEST_CONFIGURE_APPWIDGET) }
                            .onFailure {
                                awaitingWidgetResult = false
                                runCatching { appWidgetHostState?.deleteAppWidgetId(returnedId) }
                                setPendingWidgetId(-1)
                            }
                    }
                }
            } else {
                commitAppWidget(returnedId)
                setPendingWidgetId(-1)
            }
        } else {
            if (isValidAppWidgetId(expectedId)) {
                runCatching { appWidgetHostState?.deleteAppWidgetId(expectedId) }
            }
            setPendingWidgetId(-1)
        }
    }

    private fun extractAppWidgetId(data: Intent?, fallbackId: Int): Int {
        if (data == null) return fallbackId
        return try {
            if (data.hasExtra(AppWidgetManager.EXTRA_APPWIDGET_ID)) {
                data.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
            } else {
                fallbackId
            }
        } catch (_: Exception) {
            -1
        }
    }

    private fun handleAppWidgetConfigureResult(resultCode: Int, data: Intent?) {
        val expectedId = pendingAppWidgetId
        val returnedId = extractAppWidgetId(data, expectedId)
        val info = if (resultCode == RESULT_OK && isValidAppWidgetId(expectedId) && returnedId == expectedId) {
            runCatching { appWidgetManagerState?.getAppWidgetInfo(returnedId) }.getOrNull()
        } else {
            null
        }
        if (info != null) {
            commitAppWidget(returnedId)
        } else if (isValidAppWidgetId(expectedId)) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(expectedId) }
        }
        setPendingWidgetId(-1)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val savedPending = savedInstanceState?.getInt(KEY_PENDING_APP_WIDGET_ID, -1) ?: -1
        pendingAppWidgetId = if (isValidAppWidgetId(savedPending)) savedPending else app.cockpit.backgroundSnapshot().pendingAppWidgetId

        // Lazily initialize AppWidgetHost only when a widget is bound, slot is visible, or picker is pending
        val initialPrefs = app.cockpit.prefsState.value
        if (isValidAppWidgetId(pendingAppWidgetId) || isValidAppWidgetId(initialPrefs.appWidgetId) || isThirdPartyWidgetVisible(initialPrefs)) {
            ensureAppWidgetHostInitialized()
        }

        hadStoragePermission = hasStoragePermission()
        canWriteSystemBrightness = ScreenBrightnessController.canWriteSystemSettings(this)
        if (handleRouteShareIntent(intent)) app.disarmColdBootAutoLaunch()
        requestMissingRuntimePermissions()

        setContent {
            val onEnsureAppWidgetHost = remember { { ensureAppWidgetHostInitialized(); Unit } }
            val onApplyBrightness = remember {
                { cfg: AutoBrightnessConfig, isNight: Boolean ->
                    ScreenBrightnessController.apply(this@MainActivity, cfg, isNight)
                }
            }
            val onOpenWriteSettings: () -> Unit = remember {
                { ScreenBrightnessController.openWriteSettingsIntent(this@MainActivity); Unit }
            }
            val onPickAppWidget = remember { ::launchAppWidgetPicker }
            val onReplaceAppWidget = remember { ::replaceAppWidget }
            val onClearAppWidget = remember { ::clearAppWidget }
            val onOrphanedAppWidget = remember { ::releaseOrphanedAppWidget }
            val onOpenNotifAccess = remember { ::openNotificationListenerSettings }
            val onNightHighwayChanged = remember { ::onNightHighwayActiveChanged }
            val onRequestBtConnect = remember { ::requestBluetoothConnectIfNeeded }
            LacettiRoot(
                app = app,
                homePressToken = homePressToken.intValue,
                resumeToken = resumeToken.intValue,
                appWidgetHost = appWidgetHostState,
                appWidgetManager = appWidgetManagerState,
                canWriteSystemBrightness = canWriteSystemBrightness,
                onEnsureAppWidgetHost = onEnsureAppWidgetHost,
                onApplyBrightness = onApplyBrightness,
                onOpenWriteSettings = onOpenWriteSettings,
                onPickAppWidget = onPickAppWidget,
                onReplaceAppWidget = onReplaceAppWidget,
                onClearAppWidget = onClearAppWidget,
                onOrphanedAppWidget = onOrphanedAppWidget,
                onOpenNotifAccess = onOpenNotifAccess,
                onNightHighwayActiveChanged = onNightHighwayChanged,
                onRequestBluetoothConnect = onRequestBtConnect
            )
        }
        applyStatusBarAppearance()
        // AuroraBackdrop fills 100% opaque pixels; remove window background layer to eliminate full-screen overdraw
        window.setBackgroundDrawable(null)
        // Dispatch initial service/system-bar IPCs after Frame 1 to keep cold-start critical path clear
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            app.triggerPostFrameSystemInit()
            if (!coldBootSyncGate.onPostFrame(activityStarted)) return@post
            cleanupAbandonedPendingWidgetIfNeeded()
            ensureEasyRemindBottomBar()
            if (hasLocationPermission()) {
                TelemetryService.start(this)
            }
            app.refreshClockTick()
            app.appCatalog.onForegroundResume()
            app.reconcileObdRuntime(includeNightHighway = nightHighwayActive)
            app.refreshWeatherIfReady()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_PENDING_APP_WIDGET_ID, pendingAppWidgetId)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val originalAction = intent.action
        val acceptedRoute = handleRouteShareIntent(intent)
        if (acceptedRoute) app.disarmColdBootAutoLaunch()
        // Pressing physical/navbar Home or receiving an accepted shared route closes overlays & exits Edit Mode
        if (originalAction == Intent.ACTION_MAIN || acceptedRoute) {
            homePressToken.intValue += 1
        }
    }

    private fun handleRouteShareIntent(incoming: Intent?): Boolean {
        if (incoming == null) return false
        val action = incoming.action
        val isRouteShareAction = action == Intent.ACTION_SEND || action == Intent.ACTION_VIEW
        val uri = if (action == Intent.ACTION_VIEW) runCatching { incoming.data }.getOrNull() else null
        val rawText = extractSanitizedRouteShareText(
            action = action,
            flags = incoming.flags,
            mimeType = runCatching { incoming.type }.getOrNull(),
            dataScheme = uri?.scheme,
            dataUriString = uri?.toString(),
            textProvider = { incoming.getCharSequenceExtra(Intent.EXTRA_TEXT) },
            subjectProvider = { incoming.getCharSequenceExtra(Intent.EXTRA_SUBJECT) }
        )

        val launchedFromHistory = (incoming.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (isRouteShareAction) {
            // Clear consumed/rejected share action & extras without unparceling (prevents BadParcelableException DoS)
            incoming.action = Intent.ACTION_MAIN
            incoming.data = null
            runCatching { incoming.replaceExtras(null as Bundle?) }
            setIntent(Intent(Intent.ACTION_MAIN))
        }
        if (rawText.isNullOrBlank()) {
            if (isRouteShareAction && !launchedFromHistory) {
                app.postCockpitNotice("Не удалось распознать ссылку маршрута", isError = true)
            }
            return false
        }
        return app.ingestSharedRouteTarget(rawText)
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        app.setActivityForeground(true)
        startAppWidgetListeningIfReady()
    }

    override fun onResume() {
        super.onResume()
        if (!coldBootSyncGate.onResume()) return
        app.triggerPostFrameSystemInit()
        cleanupAbandonedPendingWidgetIfNeeded()
        app.refreshClockTick()
        canWriteSystemBrightness = ScreenBrightnessController.canWriteSystemSettings(this)
        resumeToken.intValue += 1
        applyStatusBarAppearance()
        ensureEasyRemindBottomBar()
        // If user granted Location or Storage later in Android Settings, start telemetry / rescan SD cleanly
        if (hasLocationPermission()) {
            TelemetryService.start(this)
        }
        val storageGrantedNow = hasStoragePermission()
        if (storageGrantedNow && !hadStoragePermission) {
            hadStoragePermission = true
            app.tileRepository.rescanStorage()
        } else if (!storageGrantedNow) {
            hadStoragePermission = false
        }
        app.appCatalog.onForegroundResume()
        app.navMediaHub.requestMediaResyncIfArtworkMissing()
        app.reconcileObdRuntime(includeNightHighway = nightHighwayActive)
        app.refreshWeatherIfReady()
    }

    override fun onStop() {
        activityStarted = false
        app.setActivityForeground(false)
        coldBootSyncGate.onStop()
        app.telemetryHub.syncLifetimeCounters()
        if (appWidgetHostListening) {
            runCatching { appWidgetHostState?.stopListening() }
            appWidgetHostListening = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (appWidgetHostListening) {
            runCatching { appWidgetHostState?.stopListening() }
            appWidgetHostListening = false
        }
        if (isFinishing && isValidAppWidgetId(pendingAppWidgetId)) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(pendingAppWidgetId) }
            setPendingWidgetId(-1)
        }
        appWidgetHostState = null
        appWidgetManagerState = null
        super.onDestroy()
    }

    private fun isThirdPartyWidgetVisible(prefs: LauncherPrefs): Boolean =
        prefs.slotsForCurrentSkin().any { it.type == WidgetType.THIRD_PARTY_WIDGET && it.visible }

    private fun ensureAppWidgetHostInitialized(): AppWidgetHost? {
        appWidgetHostState?.let { existing ->
            startAppWidgetListeningIfReady()
            return existing
        }
        return runCatching {
            val appCtx = applicationContext
            val mgr = AppWidgetManager.getInstance(appCtx)
            val host = AppWidgetHost(appCtx, APP_WIDGET_HOST_ID)
            appWidgetManagerState = mgr
            appWidgetHostState = host
            if (!orphansReapedThisSession) {
                orphansReapedThisSession = true
                val allocatedIds = runCatching { host.appWidgetIds }.getOrDefault(IntArray(0))
                reapOrphanedAppWidgetIds(
                    allocatedIds = allocatedIds,
                    activeAppWidgetId = app.cockpit.prefsState.value.appWidgetId,
                    pendingAppWidgetId = pendingAppWidgetId,
                    deleteWidgetId = { orphanId -> runCatching { host.deleteAppWidgetId(orphanId) } }
                )
            }
            startAppWidgetListeningIfReady()
            host
        }.getOrNull()
    }

    private fun startAppWidgetListeningIfReady() {
        val host = appWidgetHostState ?: return
        if (activityStarted && !appWidgetHostListening) {
            if (runCatching { host.startListening() }.isSuccess) {
                appWidgetHostListening = true
            }
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun appTargetSdkVersion(): Int =
        runCatching { applicationInfo?.targetSdkVersion ?: Build.VERSION_CODES.P }.getOrDefault(Build.VERSION_CODES.P)

    private fun hasStoragePermission(): Boolean = hasEffectiveStoragePermission(
        sdkInt = Build.VERSION.SDK_INT,
        targetSdkVersion = appTargetSdkVersion(),
        readGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED,
        writeGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    )

    private fun onNightHighwayActiveChanged(active: Boolean) {
        if (nightHighwayActive == active) return
        nightHighwayActive = active
        applyStatusBarAppearance(active)
    }

    private fun applyStatusBarAppearance(nightHighwayOpen: Boolean = nightHighwayActive) {
        runCatching {
            val appearance = resolveSystemBarAppearance(nightHighwayOpen)
            // YT5760B OEM SystemUI ignores isAppearanceLightStatusBars=true and always renders
            // white icons; Night Highway switches both status and nav bars to pure OLED #000000.
            window.statusBarColor = appearance.statusBarColor
            window.navigationBarColor = appearance.navigationBarColor
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = !appearance.dimSystemBars
            }
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = appearance.lightStatusBars
            controller.isAppearanceLightNavigationBars = false
        }
    }

    private fun requestBluetoothConnectIfNeeded() {
        val perms = ObdBluetoothPermissionPolicy.evaluate(
            ObdBluetoothPermissionState(Build.VERSION.SDK_INT, app.cockpit.prefsState.value.obdLiveEnabled, app.hasBluetoothConnectPermission())
        ).requestPermissions
        if (perms.isNotEmpty()) {
            launchRuntimePermissionsSafely(perms.toTypedArray(), runtimePermissionLauncher::launch) {
                app.postCockpitNotice(PERMISSION_CONTROLLER_UNAVAILABLE_RU, isError = true)
            }
        }
    }

    private fun requestMissingRuntimePermissions() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val missing = mutableListOf<String>()
        if (!hasFine) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        missing.addAll(
            collectMissingStoragePermissions(
                sdkInt = Build.VERSION.SDK_INT,
                targetSdkVersion = appTargetSdkVersion(),
                readGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED,
                writeGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            )
        )
        val btPerms = ObdBluetoothPermissionPolicy.evaluate(
            ObdBluetoothPermissionState(Build.VERSION.SDK_INT, app.cockpit.prefsState.value.obdLiveEnabled, app.hasBluetoothConnectPermission())
        ).requestPermissions
        if (btPerms.isNotEmpty()) {
            app.markObdPermissionPromptHandled()
            missing.addAll(btPerms)
        }
        if (missing.isNotEmpty()) {
            launchRuntimePermissionsSafely(missing.distinct().toTypedArray(), runtimePermissionLauncher::launch) {
                app.postCockpitNotice(PERMISSION_CONTROLLER_UNAVAILABLE_RU, isError = true)
            }
        }
    }

    private fun ensureEasyRemindBottomBar() {
        val now = SystemClock.elapsedRealtime()
        if (lastEasyRemindStartMonoMs > 0L && (now - lastEasyRemindStartMonoMs) < EASY_REMIND_COOLDOWN_MS) {
            return
        }
        lastEasyRemindStartMonoMs = now
        val appCtx = applicationContext
        // Keep XYAuto / EasyRemind system bottom bar service alive off Main thread (avoids 4 sync cross-app IPCs)
        app.appScope.launch(Dispatchers.IO) {
            val actions = listOf(
                "xy.navigationbar.service.start",
                "android.xy.floatbar.service.start"
            )
            for (action in actions) {
                val started = runCatching {
                    appCtx.startService(Intent(action).setPackage(EASY_REMIND_PACKAGE)) != null
                }.getOrDefault(false)
                if (!started) {
                    runCatching {
                        appCtx.sendBroadcast(Intent(action).setPackage(EASY_REMIND_PACKAGE))
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun launchAppWidgetPicker() {
        if (awaitingWidgetResult) return
        val host = ensureAppWidgetHostInitialized() ?: return
        try {
            // Do NOT delete the previously working widget before the new selection succeeds
            if (isValidAppWidgetId(pendingAppWidgetId)) {
                runCatching { host.deleteAppWidgetId(pendingAppWidgetId) }
                setPendingWidgetId(-1)
            }
            val newId = host.allocateAppWidgetId()
            if (!isValidAppWidgetId(newId)) {
                setPendingWidgetId(-1)
                return
            }
            setPendingWidgetId(newId)
            awaitingWidgetResult = true
            val pickIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_PICK).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, newId)
            }
            startActivityForResult(pickIntent, REQUEST_PICK_APPWIDGET)
        } catch (e: Exception) {
            awaitingWidgetResult = false
            Log.w(TAG, "AppWidget picker unavailable on ROM: ${e.javaClass.simpleName}")
            if (isValidAppWidgetId(pendingAppWidgetId)) {
                runCatching { host.deleteAppWidgetId(pendingAppWidgetId) }
                setPendingWidgetId(-1)
            }
        }
    }

    private fun commitAppWidget(newWidgetId: Int) {
        if (!isValidAppWidgetId(newWidgetId)) return
        val prevId = app.cockpit.applyPrefCommand(CockpitPrefCommand.CommitAppWidget(newWidgetId))
        if (isValidAppWidgetId(prevId) && prevId != newWidgetId) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(prevId) }
        }
    }

    private fun replaceAppWidget() {
        launchAppWidgetPicker()
    }

    private fun clearAppWidget() {
        val currentId = app.cockpit.applyPrefCommand(CockpitPrefCommand.ClearAppWidget)
        if (isValidAppWidgetId(currentId)) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(currentId) }
        }
    }

    private fun releaseOrphanedAppWidget(orphanedId: Int) {
        if (!isValidAppWidgetId(orphanedId)) return
        val releasedId = app.cockpit.applyPrefCommand(CockpitPrefCommand.ReleaseOrphanedAppWidget(orphanedId))
        if (isValidAppWidgetId(releasedId)) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(releasedId) }
        }
    }

    private fun openNotificationListenerSettings() {
        val isLowRam = runCatching {
            (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        }.getOrDefault(false)
        val result = resolveNotificationListenerSettingsAction(
            isLowRamDevice = isLowRam,
            openListenerSettings = {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    true
                }.getOrDefault(false)
            },
            openGeneralSettings = {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    true
                }.getOrDefault(false)
            }
        )
        result.userNoticeRu?.let { notice ->
            app.cockpit.applyTier2Command(CockpitTier2Command.PostNotice(notice, isError = false))
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val APP_WIDGET_HOST_ID = 3077
        private const val REQUEST_PICK_APPWIDGET = 3077
        private const val REQUEST_CONFIGURE_APPWIDGET = 3078
        private const val EASY_REMIND_PACKAGE = "com.bumblebee.remindeasy"
        private const val EASY_REMIND_COOLDOWN_MS = 30_000L
        private const val KEY_PENDING_APP_WIDGET_ID = "pending_app_widget_id"
        private const val MAX_SHARE_TEXT_LEN = 2_048
        private const val MAX_SHARE_SUBJECT_LEN = 256
        private const val MAX_GEO_URI_LEN = 2_048
        private const val PENDING_WIDGET_FLUSH_TIMEOUT_MS = 150L
        private const val PERMISSION_CONTROLLER_UNAVAILABLE_RU = "Системный запрос разрешений недоступен на этой прошивке"
        internal const val LOW_RAM_NOTIF_LISTENER_NOTICE_RU =
            "Android Go / low_ram ограничивает NotificationListener. Используйте встроенный BT/AVRCP приёмник."
        internal const val OBD_BT_PERMISSION_DENIED_NOTICE_RU =
            ObdBluetoothPermissionPolicy.OBD_BT_PERMISSION_DENIED_NOTICE_RU

        internal data class SystemBarAppearance(
            val statusBarColor: Int, val navigationBarColor: Int, val lightStatusBars: Boolean, val dimSystemBars: Boolean
        )

        internal fun requiresLegacyStorageRuntimePermissions(sdkInt: Int, targetSdkVersion: Int): Boolean =
            sdkInt >= Build.VERSION_CODES.M && (sdkInt <= Build.VERSION_CODES.S_V2 || targetSdkVersion < Build.VERSION_CODES.TIRAMISU)

        internal fun hasEffectiveStoragePermission(
            sdkInt: Int, targetSdkVersion: Int, readGranted: Boolean, writeGranted: Boolean
        ): Boolean = !requiresLegacyStorageRuntimePermissions(sdkInt, targetSdkVersion) || readGranted || writeGranted

        internal fun collectMissingStoragePermissions(
            sdkInt: Int, targetSdkVersion: Int, readGranted: Boolean, writeGranted: Boolean
        ): List<String> = if (!requiresLegacyStorageRuntimePermissions(sdkInt, targetSdkVersion)) emptyList() else buildList(2) {
            if (!readGranted) add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (!writeGranted) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        internal fun resolveSystemBarAppearance(nightHighwayOpen: Boolean): SystemBarAppearance =
            if (nightHighwayOpen) SystemBarAppearance(Color.BLACK, Color.BLACK, false, true)
            else SystemBarAppearance(0xFF080D16.toInt(), Color.TRANSPARENT, false, false)

        internal data class NotificationListenerLaunchResult(
            val launched: Boolean, val blockedLowRam: Boolean, val userNoticeRu: String?
        )

        internal fun resolveNotificationListenerSettingsAction(
            isLowRamDevice: Boolean, openListenerSettings: () -> Boolean, openGeneralSettings: () -> Boolean
        ): NotificationListenerLaunchResult {
            if (isLowRamDevice) {
                return NotificationListenerLaunchResult(false, true, LOW_RAM_NOTIF_LISTENER_NOTICE_RU)
            }
            return NotificationListenerLaunchResult(openListenerSettings() || openGeneralSettings(), false, null)
        }

        internal fun isValidAppWidgetId(widgetId: Int): Boolean =
            widgetId > AppWidgetManager.INVALID_APPWIDGET_ID

        internal fun persistPendingWidgetIdWithBoundedFlush(
            widgetId: Int,
            persistId: (Int) -> Boolean,
            flushBounded: (Long) -> Boolean
        ): Int {
            val safeId = if (isValidAppWidgetId(widgetId)) widgetId else -1
            if (persistId(safeId) && isValidAppWidgetId(safeId)) {
                flushBounded(PENDING_WIDGET_FLUSH_TIMEOUT_MS)
            }
            return safeId
        }

        internal fun isSafeAppWidgetConfigureComponent(
            providerPkg: String?,
            configurePkg: String?
        ): Boolean = !providerPkg.isNullOrBlank() && providerPkg == configurePkg

        internal fun launchRuntimePermissionsSafely(
            perms: Array<String>,
            launcher: (Array<String>) -> Unit,
            onUnavailable: () -> Unit
        ): Boolean {
            if (perms.isEmpty()) return false
            return try {
                launcher(perms)
                true
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "PermissionController missing on ROM: ${e.javaClass.simpleName}")
                onUnavailable()
                false
            } catch (e: SecurityException) {
                Log.w(TAG, "Permission request blocked by ROM: ${e.javaClass.simpleName}")
                onUnavailable()
                false
            }
        }

        internal fun reapOrphanedAppWidgetIds(
            allocatedIds: IntArray,
            activeAppWidgetId: Int,
            pendingAppWidgetId: Int,
            deleteWidgetId: (Int) -> Unit
        ): List<Int> {
            val reaped = ArrayList<Int>()
            val seen = HashSet<Int>(allocatedIds.size)
            for (id in allocatedIds) {
                if (!isValidAppWidgetId(id) || !seen.add(id)) continue
                if (id == activeAppWidgetId || id == pendingAppWidgetId) continue
                deleteWidgetId(id)
                reaped.add(id)
            }
            return reaped
        }

        internal fun extractSanitizedRouteShareText(
            action: String?,
            flags: Int,
            mimeType: String?,
            dataScheme: String?,
            dataUriString: String?,
            textProvider: () -> CharSequence?,
            subjectProvider: () -> CharSequence?
        ): String? {
            if ((flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
            return when (action) {
                Intent.ACTION_SEND -> {
                    val mimeAllowed = mimeType == null ||
                        mimeType.startsWith("text/", ignoreCase = true) ||
                        mimeType == "*/*"
                    if (!mimeAllowed) return null
                    val text = readBoundedCharSequence(textProvider, MAX_SHARE_TEXT_LEN)
                    val subject = readBoundedCharSequence(subjectProvider, MAX_SHARE_SUBJECT_LEN)
                    when {
                        !text.isNullOrBlank() && !subject.isNullOrBlank() && !text.contains(subject) ->
                            "$subject\n$text"
                        !text.isNullOrBlank() -> text
                        !subject.isNullOrBlank() -> subject
                        else -> null
                    }
                }
                Intent.ACTION_VIEW -> {
                    val raw = dataUriString ?: return null
                    when {
                        dataScheme.equals("geo", ignoreCase = true) -> {
                            val bounded = if (raw.length > MAX_GEO_URI_LEN) raw.substring(0, MAX_GEO_URI_LEN) else raw
                            if (bounded.isBlank() || bounded.any { it < ' ' || it == '\u007F' } || bounded.contains("://")) null
                            else bounded
                        }
                        dataScheme.equals("dgis", ignoreCase = true) -> {
                            if (raw.isEmpty() || raw.length > MAX_GEO_URI_LEN) return null
                            if (raw.any {
                                    it < ' ' || it == '\u007F' || Character.isISOControl(it) || it.isWhitespace() ||
                                        Character.getType(it) == Character.SPACE_SEPARATOR.toInt()
                                }
                            ) return null
                            if (raw.startsWith("dgis://", ignoreCase = true) &&
                                TwoGisAndDeepLinkParser.parseSharedLink(raw)?.provider == NavDeepLinkProvider.TWO_GIS
                            ) raw else null
                        }
                        else -> null
                    }
                }
                else -> null
            }
        }

        private fun readBoundedCharSequence(provider: () -> CharSequence?, maxLen: Int): String? {
            val raw = runCatching { provider() }.getOrNull() ?: return null
            val len = raw.length
            if (len <= 0) return null
            val capped = runCatching { raw.subSequence(0, minOf(len, maxLen)).toString() }.getOrNull()
                ?: return null
            return capped.takeIf { it.isNotBlank() }
        }
    }
}
