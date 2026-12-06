package tools.hulauncher

import android.Manifest
import android.app.ActivityManager
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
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
import android.widget.Toast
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
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ScreenBrightnessController
import tools.hulauncher.service.TelemetryService

/**
 * Pure JVM-testable cold-boot synchronization gate coordinating [MainActivity]'s deferred
 * `decorView.post` work with `onResume()`/`onStop()` so stopping before Frame 1 never drops
 * `TelemetryService.start()`, EasyRemind, or OBD resume on the next foreground return.
 */
internal class ColdBootSyncGate {
    private var skipNextFirstResume: Boolean = true
    private var initialPostFrameDone: Boolean = false

    fun onPostFrame(isStarted: Boolean): Boolean {
        if (!isStarted || initialPostFrameDone) return false
        initialPostFrameDone = true
        return true
    }

    fun onStop() {
        if (!initialPostFrameDone) {
            skipNextFirstResume = false
        }
    }

    fun onResume(): Boolean {
        if (skipNextFirstResume) {
            skipNextFirstResume = false
            return false
        }
        initialPostFrameDone = true
        return true
    }
}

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
                app.onBluetoothConnectPermissionResult(btGranted)
                val action = resolveObdPermissionResultAction(
                    sdkInt = Build.VERSION.SDK_INT,
                    granted = btGranted,
                    obdLiveEnabled = app.prefsStore.state.value.obdLiveEnabled
                )
                if (action.shouldSyncDemand) app.syncObdPollingDemand(includeNightHighway = nightHighwayActive)
                app.obdBleManager.setEnabled(action.shouldEnableObd)
                if (action.shouldResumeObd) app.obdBleManager.onLauncherResumed()
                action.deniedNoticeRu?.let { notice ->
                    runCatching { Toast.makeText(this, notice, Toast.LENGTH_LONG).show() }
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
        val safeId = if (widgetId >= 0) widgetId else -1
        pendingAppWidgetId = safeId
        app.prefsStore.setPendingAppWidgetId(safeId)
        if (safeId != -1) {
            PrefsStore.flushPendingBackgroundCommits()
        }
    }

    @Suppress("DEPRECATION")
    private fun handleAppWidgetPickResult(resultCode: Int, data: Intent?) {
        val expectedId = pendingAppWidgetId
        val returnedId = extractAppWidgetId(data, expectedId)
        val info = if (resultCode == RESULT_OK && expectedId != -1 && returnedId == expectedId) {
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
            if (expectedId != -1) {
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
        } catch (_: Throwable) {
            -1
        }
    }

    private fun handleAppWidgetConfigureResult(resultCode: Int, data: Intent?) {
        val expectedId = pendingAppWidgetId
        val returnedId = extractAppWidgetId(data, expectedId)
        val info = if (resultCode == RESULT_OK && expectedId != -1 && returnedId == expectedId) {
            runCatching { appWidgetManagerState?.getAppWidgetInfo(returnedId) }.getOrNull()
        } else {
            null
        }
        if (info != null) {
            commitAppWidget(returnedId)
        } else if (expectedId != -1) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(expectedId) }
        }
        setPendingWidgetId(-1)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val savedPending = savedInstanceState?.getInt(KEY_PENDING_APP_WIDGET_ID, -1) ?: -1
        pendingAppWidgetId = if (savedPending != -1) savedPending else app.prefsStore.background.pendingAppWidgetId

        // Lazily initialize AppWidgetHost only when a widget is bound, slot is visible, or picker is pending
        val initialPrefs = app.prefsStore.state.value
        if (pendingAppWidgetId != -1 || initialPrefs.appWidgetId != -1 || isThirdPartyWidgetVisible(initialPrefs)) {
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
            if (isFinishing || isDestroyed || !coldBootSyncGate.onPostFrame(activityStarted)) return@post
            if (pendingAppWidgetId != -1 && !awaitingWidgetResult) {
                val abandonedId = pendingAppWidgetId
                if (abandonedId != app.prefsStore.state.value.appWidgetId) {
                    runCatching { appWidgetHostState?.deleteAppWidgetId(abandonedId) }
                }
                setPendingWidgetId(-1)
            }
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

        if (isRouteShareAction) {
            // Clear consumed/rejected share action & extras without unparceling (prevents BadParcelableException DoS)
            incoming.action = Intent.ACTION_MAIN
            incoming.data = null
            runCatching { incoming.replaceExtras(null as Bundle?) }
            setIntent(Intent(Intent.ACTION_MAIN))
        }
        if (rawText.isNullOrBlank()) return false

        val t = app.telemetryHub.state.value
        val curLat = if (t.lat.isFinite() && t.lat in -85.05..85.05) t.lat else LauncherPrefs.DEFAULT_LAT_KEMEROVO
        val curLon = if (t.lon.isFinite() && t.lon in -180.0..180.0) t.lon else LauncherPrefs.DEFAULT_LON_KEMEROVO
        return app.routeRepository.ingestSharedTarget(rawText, curLat, curLon)
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        startAppWidgetListeningIfReady()
    }

    override fun onResume() {
        super.onResume()
        if (!coldBootSyncGate.onResume()) return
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
        app.reconcileObdRuntime(includeNightHighway = nightHighwayActive)
        app.refreshWeatherIfReady()
    }

    override fun onStop() {
        activityStarted = false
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
        if (isFinishing && pendingAppWidgetId != -1) {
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
                    activeAppWidgetId = app.prefsStore.state.value.appWidgetId,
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

    private fun hasStoragePermission(): Boolean =
        Build.VERSION.SDK_INT > Build.VERSION_CODES.S_V2 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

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
        val perms = buildBluetoothConnectRequestPermissions(
            Build.VERSION.SDK_INT, app.prefsStore.state.value.obdLiveEnabled, app.hasBluetoothConnectPermission()
        )
        if (perms.isNotEmpty()) runtimePermissionLauncher.launch(perms.toTypedArray())
    }

    private fun requestMissingRuntimePermissions() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val missing = mutableListOf<String>()
        if (!hasFine) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) missing.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) missing.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val btPerms = buildBluetoothConnectRequestPermissions(
            Build.VERSION.SDK_INT, app.prefsStore.state.value.obdLiveEnabled, app.hasBluetoothConnectPermission()
        )
        if (btPerms.isNotEmpty()) {
            app.markObdPermissionPromptHandled()
            missing.addAll(btPerms)
        }
        if (missing.isNotEmpty()) {
            runtimePermissionLauncher.launch(missing.distinct().toTypedArray())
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
        val host = ensureAppWidgetHostInitialized() ?: return
        try {
            // Do NOT delete the previously working widget before the new selection succeeds
            if (pendingAppWidgetId != -1) {
                runCatching { host.deleteAppWidgetId(pendingAppWidgetId) }
                setPendingWidgetId(-1)
            }
            val newId = host.allocateAppWidgetId()
            setPendingWidgetId(newId)
            awaitingWidgetResult = true
            val pickIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_PICK).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, newId)
            }
            startActivityForResult(pickIntent, REQUEST_PICK_APPWIDGET)
        } catch (e: Exception) {
            awaitingWidgetResult = false
            Log.w(TAG, "AppWidget picker unavailable on ROM: ${e.javaClass.simpleName}")
            if (pendingAppWidgetId != -1) {
                runCatching { host.deleteAppWidgetId(pendingAppWidgetId) }
                setPendingWidgetId(-1)
            }
        }
    }

    private fun commitAppWidget(newWidgetId: Int) {
        val prevId = app.prefsStore.state.value.appWidgetId
        if (prevId != -1 && prevId != newWidgetId) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(prevId) }
        }
        app.prefsStore.updatePrefs { it.copy(appWidgetId = newWidgetId) }
        app.prefsStore.editLayout(LayoutCommand.EnsureVisible(WidgetType.THIRD_PARTY_WIDGET))
    }

    private fun replaceAppWidget() {
        launchAppWidgetPicker()
    }

    private fun clearAppWidget() {
        val currentId = app.prefsStore.state.value.appWidgetId
        if (currentId != -1) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(currentId) }
            app.prefsStore.updatePrefs { it.copy(appWidgetId = -1) }
        }
    }

    private fun releaseOrphanedAppWidget(orphanedId: Int) {
        if (orphanedId == -1) return
        if (app.prefsStore.state.value.appWidgetId == orphanedId) {
            runCatching { appWidgetHostState?.deleteAppWidgetId(orphanedId) }
            app.prefsStore.updatePrefs { it.copy(appWidgetId = -1) }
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
            runCatching { Toast.makeText(this, notice, Toast.LENGTH_LONG).show() }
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
        private const val MAX_GEO_URI_LEN = 512
        internal const val LOW_RAM_NOTIF_LISTENER_NOTICE_RU =
            "Android Go / low_ram ограничивает NotificationListener. Используйте встроенный BT/AVRCP приёмник."
        internal const val OBD_BT_PERMISSION_DENIED_NOTICE_RU =
            "Для OBD BLE требуется разрешение «Устройства поблизости» (Bluetooth) в настройках Android"

        internal data class SystemBarAppearance(
            val statusBarColor: Int, val navigationBarColor: Int, val lightStatusBars: Boolean, val dimSystemBars: Boolean
        )

        internal fun resolveSystemBarAppearance(nightHighwayOpen: Boolean): SystemBarAppearance =
            if (nightHighwayOpen) SystemBarAppearance(Color.BLACK, Color.BLACK, false, true)
            else SystemBarAppearance(0xFF080D16.toInt(), Color.TRANSPARENT, false, false)

        internal data class ObdPermissionReconcileAction(
            val shouldSyncDemand: Boolean, val shouldEnableObd: Boolean, val shouldResumeObd: Boolean
        )

        internal data class ObdPermissionResultAction(
            val shouldSyncDemand: Boolean, val shouldEnableObd: Boolean, val shouldResumeObd: Boolean, val deniedNoticeRu: String?
        )

        internal fun resolveObdRuntimeReconcileAction(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): ObdPermissionReconcileAction {
            val allowed = obdLiveEnabled && hasObdBluetoothConnectPermission(sdkInt, granted)
            return ObdPermissionReconcileAction(shouldSyncDemand = obdLiveEnabled, shouldEnableObd = allowed, shouldResumeObd = allowed)
        }

        internal fun resolveObdPermissionResultAction(sdkInt: Int, granted: Boolean, obdLiveEnabled: Boolean): ObdPermissionResultAction {
            val allowed = obdLiveEnabled && hasObdBluetoothConnectPermission(sdkInt, granted)
            val notice = if (sdkInt >= Build.VERSION_CODES.S && obdLiveEnabled && !granted) OBD_BT_PERMISSION_DENIED_NOTICE_RU else null
            return ObdPermissionResultAction(allowed, allowed, allowed, notice)
        }

        internal fun buildBluetoothConnectRequestPermissions(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): List<String> =
            if (shouldRequestBluetoothConnect(sdkInt, obdLiveEnabled, granted)) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()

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

        internal fun isSafeAppWidgetConfigureComponent(
            providerPkg: String?,
            configurePkg: String?
        ): Boolean = !providerPkg.isNullOrBlank() && providerPkg == configurePkg

        internal fun reapOrphanedAppWidgetIds(
            allocatedIds: IntArray,
            activeAppWidgetId: Int,
            pendingAppWidgetId: Int,
            deleteWidgetId: (Int) -> Unit
        ): List<Int> {
            val reaped = ArrayList<Int>()
            val seen = HashSet<Int>(allocatedIds.size)
            for (id in allocatedIds) {
                if (id < 0 || !seen.add(id)) continue
                if (id == activeAppWidgetId || id == pendingAppWidgetId) continue
                deleteWidgetId(id)
                reaped.add(id)
            }
            return reaped
        }

        internal fun hasObdBluetoothConnectPermission(sdkInt: Int, granted: Boolean): Boolean =
            sdkInt < Build.VERSION_CODES.S || granted

        internal fun shouldRequestBluetoothConnect(
            sdkInt: Int,
            obdLiveEnabled: Boolean,
            granted: Boolean
        ): Boolean = sdkInt >= Build.VERSION_CODES.S && obdLiveEnabled && !granted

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
                    if (!dataScheme.equals("geo", ignoreCase = true)) return null
                    val raw = dataUriString ?: return null
                    val bounded = if (raw.length > MAX_GEO_URI_LEN) raw.substring(0, MAX_GEO_URI_LEN) else raw
                    if (bounded.isBlank() || bounded.contains("://") || bounded.any { it < ' ' || it == '\u007F' }) {
                        return null
                    }
                    bounded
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
