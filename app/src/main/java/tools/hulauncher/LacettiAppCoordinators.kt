package tools.hulauncher

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.GeoCoordBounds
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.service.TelemetryState
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Pure JVM-testable cold-boot synchronization gate coordinating [MainActivity]'s deferred
 * `decorView.post` work with `onResume()`/`onStop()` so stopping before Frame 1 never drops
 * `TelemetryService.start()`, EasyRemind, OBD resume, or abandoned pendingAppWidgetId cleanup.
 */
internal class ColdBootSyncGate {
    private var skipNextFirstResume: Boolean = true
    private var initialPostFrameDone: Boolean = false
    private var pendingWidgetCleanupDone: Boolean = false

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

    fun consumePendingWidgetCleanup(): Boolean {
        if (pendingWidgetCleanupDone) return false
        pendingWidgetCleanupDone = true
        return true
    }
}

internal sealed interface ColdBootLaunchRequest {
    data class Package(val packageName: String) : ColdBootLaunchRequest
    data class App(val quickApp: QuickApp) : ColdBootLaunchRequest
}

internal class ColdBootAutoLaunchCoordinator {
    private val pending = AtomicBoolean(true)
    fun isPending(): Boolean = pending.get()
    fun disarm() { pending.set(false) }
    fun peekTarget(target: AutoLaunchTarget): QuickApp? = if (pending.get()) mapTarget(target) else null

    fun peekRequest(target: AutoLaunchTarget, autostartPackage: String?): ColdBootLaunchRequest? =
        if (pending.get()) resolveRequest(target, autostartPackage) else null

    fun consumeIfReady(target: AutoLaunchTarget, isForeground: Boolean, hasBlockingUi: Boolean): QuickApp? {
        if (!isForeground || hasBlockingUi) { pending.set(false); return null }
        if (!pending.compareAndSet(true, false)) return null
        return mapTarget(target)
    }

    fun consumeRequestIfReady(
        target: AutoLaunchTarget,
        autostartPackage: String?,
        isForeground: Boolean,
        hasBlockingUi: Boolean
    ): ColdBootLaunchRequest? {
        if (!isForeground || hasBlockingUi) { pending.set(false); return null }
        if (!pending.compareAndSet(true, false)) return null
        return resolveRequest(target, autostartPackage)
    }

    private fun resolveRequest(target: AutoLaunchTarget, autostartPackage: String?): ColdBootLaunchRequest? {
        val customPkg = PreferredAppsConfig.sanitizePackage(autostartPackage)
        if (customPkg != null) return ColdBootLaunchRequest.Package(customPkg)
        return mapTarget(target)?.let { ColdBootLaunchRequest.App(it) }
    }

    private fun mapTarget(target: AutoLaunchTarget): QuickApp? = when (target) {
        AutoLaunchTarget.YANDEX_MAPS -> QuickApp.YANDEX_MAPS
        AutoLaunchTarget.YANDEX_MUSIC -> QuickApp.YANDEX_MUSIC
        AutoLaunchTarget.ZLINK -> QuickApp.ZLINK
        AutoLaunchTarget.NONE -> null
    }
}

internal class CanLightEpochCoordinator(private val onApply: (Boolean?) -> Unit) {
    private val lock = Any()
    private var liveEpoch = 0L
    fun currentEpoch(): Long = synchronized(lock) { liveEpoch }

    fun applyLiveEvent(event: CanLightEvent): Boolean {
        if (event == CanLightEvent.Ignore) return false
        val target = if (event is CanLightEvent.SetNight) event.isNight else null
        synchronized(lock) { liveEpoch++; onApply(target) }
        return true
    }

    fun applyInitialReadIfCurrent(capturedEpoch: Long, event: CanLightEvent): Boolean {
        if (event == CanLightEvent.Ignore) return false
        val target = if (event is CanLightEvent.SetNight) event.isNight else null
        synchronized(lock) {
            if (liveEpoch != capturedEpoch) return false
            onApply(target)
        }
        return true
    }
}

internal class WeatherRefreshPolicyGate(
    private val coldBootReadyMonoMs: Long,
    private val triggerIntervalMs: Long = 60_000L,
    private val triggerDisplacementM: Double = 5_000.0
) {
    private val lock = Any()
    private var lastMonoMs = Long.MIN_VALUE
    private var lastLat = Double.NaN
    private var lastLon = Double.NaN

    private fun isValidWgs84(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

    fun tryAcquireForLocationFix(lat: Double, lon: Double, nowMonoMs: Long): Boolean {
        if (nowMonoMs < coldBootReadyMonoMs || !isValidWgs84(lat, lon)) return false
        return synchronized(lock) {
            val timeElapsed = lastMonoMs == Long.MIN_VALUE || (nowMonoMs - lastMonoMs) >= triggerIntervalMs
            val movedFar = !timeElapsed &&
                TileCoordMath.haversineMeters(lastLat, lastLon, lat, lon) >= triggerDisplacementM
            if (timeElapsed || movedFar) { lastMonoMs = nowMonoMs; lastLat = lat; lastLon = lon; true } else false
        }
    }

    fun tryAcquireForExplicitRefresh(lat: Double, lon: Double, nowMonoMs: Long): Boolean {
        if (nowMonoMs < coldBootReadyMonoMs || !isValidWgs84(lat, lon)) return false
        synchronized(lock) { lastMonoMs = nowMonoMs; lastLat = lat; lastLon = lon }
        return true
    }

    fun lastTrackedSnapshot(): Triple<Long, Double, Double> = synchronized(lock) { Triple(lastMonoMs, lastLat, lastLon) }
}

internal class ProcessAutoBrightnessRunner(
    private val canWriteSettings: () -> Boolean,
    private val writeSystemBrightness: (Int) -> Boolean
) {
    private val lock = Any()
    private var lastAppliedValue = -1
    private var writeGen = 0L
    private val invalidationEpoch = MutableStateFlow(0L)

    fun invalidateCache() {
        synchronized(lock) {
            lastAppliedValue = -1
            writeGen++
        }
        invalidationEpoch.update { it + 1L }
    }

    fun start(
        scope: CoroutineScope,
        prefsFlow: StateFlow<LauncherPrefs>,
        telemetryFlow: StateFlow<TelemetryState>,
        clockTickFlow: StateFlow<ClockTick>
    ): Job = scope.launch {
        combine(
            prefsFlow.map { it.themeOverride to it.autoBrightness }.distinctUntilChanged(),
            telemetryFlow.map { t ->
                Triple(
                    t.canHeadlightsOn,
                    if (t.lat.isFinite()) round(t.lat * 10.0) / 10.0 else LauncherPrefs.DEFAULT_LAT_KEMEROVO,
                    if (t.lon.isFinite()) round(t.lon * 10.0) / 10.0 else LauncherPrefs.DEFAULT_LON_KEMEROVO
                )
            }.distinctUntilChanged(),
            clockTickFlow,
            invalidationEpoch
        ) { (overrideMode, cfg), (canHeadlights, lat, lon), tick, _ ->
            val safe = DriverAssistRules.sanitizeAutoBrightness(cfg)
            if (!safe.enabled) {
                synchronized(lock) { lastAppliedValue = -1; writeGen++ }
                return@combine -1
            }
            val instant = Instant.ofEpochMilli(tick.minuteEpoch * 60_000L)
            val utc = instant.atZone(ZoneOffset.UTC)
            val zone = runCatching { ZoneId.of(tick.zoneId) }.getOrElse { ZoneId.systemDefault() }
            val isNight = DayNightController.resolve(
                overrideMode, canHeadlights, lat, lon,
                utc.dayOfYear, utc.hour + utc.minute / 60.0, instant.atZone(zone).hour
            ).isNight
            ((DriverAssistRules.targetBrightnessPercent(safe, isNight) / 100f) * 255f).roundToInt().coerceIn(25, 255)
        }.collect { sysVal ->
            if (sysVal < 0) return@collect
            val genBeforeWrite = synchronized(lock) {
                if (lastAppliedValue == sysVal) return@collect
                writeGen
            }
            if (!canWriteSettings()) return@collect
            if (writeSystemBrightness(sysVal)) {
                synchronized(lock) {
                    if (writeGen == genBeforeWrite) lastAppliedValue = sysVal
                }
            }
        }
    }
}

/**
 * Atomic, non-sticky OBD Bluetooth permission prompt token coordinator (BUG-030 / BUG-086).
 * Thread-safe increments lose zero requests under contention, rejects forged future tokens
 * exceeding the issued ceiling, and consumes each token at most once.
 */
internal class ObdPermissionPromptCoordinator {
    private val lastConsumed = AtomicInteger(0)
    private val _token = MutableStateFlow(0)
    val tokenFlow: StateFlow<Int> = _token.asStateFlow()

    fun requestPrompt(): Int = _token.updateAndGet { it + 1 }

    fun tryConsume(token: Int): Boolean {
        if (token <= 0 || token > _token.value) return false
        while (true) {
            val prev = lastConsumed.get()
            if (token <= prev) return false
            if (lastConsumed.compareAndSet(prev, token)) return true
        }
    }

    fun markHandledUpToCurrent() {
        while (true) {
            val cur = _token.value
            val prev = lastConsumed.get()
            if (cur <= prev || lastConsumed.compareAndSet(prev, cur)) return
        }
    }
}

/**
 * Serializes settings backup export, import, restore-previous, and undo together with
 * TelemetryHub/PrefsStore flushes and post-import runtime sync so concurrent operations cannot clobber state.
 */
internal class SettingsBackupOperationCoordinator {
    private val lock = Any()

    fun <T> runExport(
        flushTelemetry: () -> Unit,
        flushPrefs: () -> Unit,
        doExport: () -> T
    ): T = synchronized(lock) {
        flushTelemetry()
        flushPrefs()
        doExport()
    }

    fun <T> runRestoreAndSync(
        doRestore: () -> T,
        syncPostImport: () -> Unit,
        flushPrefs: () -> Unit
    ): T = synchronized(lock) {
        val result = doRestore()
        syncPostImport()
        flushPrefs()
        result
    }
}

/** Enforces deterministic post-frame registration BEFORE headlamp state reconciliation (CONCURRENCY-001). */
internal fun executePostFrameInitSequence(
    registerReceivers: () -> Unit,
    reconcileHeadlights: () -> Unit,
    postInitWork: () -> Unit
) {
    registerReceivers()
    reconcileHeadlights()
    postInitWork()
}

/** Enforces deterministic teardown: unregister receivers & cancel scope BEFORE flushing and closing repos. */
internal fun executeTerminateSequence(
    unregisterReceivers: () -> Unit,
    cancelScope: () -> Unit,
    flushState: () -> Unit,
    closeSubsystems: () -> Unit
) {
    unregisterReceivers()
    cancelScope()
    flushState()
    closeSubsystems()
}

/**
 * Retains active overlay OBD demand flags (Night Highway & Fuel Economy sheet) across Activity
 * onResume, API 31+ BLUETOOTH_CONNECT grants, opt-in toggles, and backup restores so lifecycle
 * reconciliation never drops INTAKE_MAP (010B) or INTAKE_TEMP (010F) while OBD_DTC_FUEL is open.
 */
internal class ObdPollingDemandCoordinator {
    private val lock = Any()
    private var nightHighwayActive: Boolean = false
    private var fuelEconomySheetActive: Boolean = false

    fun setFuelEconomySheetActive(active: Boolean): Boolean = synchronized(lock) {
        val changed = fuelEconomySheetActive != active
        fuelEconomySheetActive = active
        changed
    }

    fun resolveRequestedPids(
        prefs: LauncherPrefs,
        overrideNightHighway: Boolean? = null,
        overrideFuelEconomy: Boolean? = null
    ): Set<ObdPid> {
        val (night, fuel) = synchronized(lock) {
            if (overrideNightHighway != null) nightHighwayActive = overrideNightHighway
            if (overrideFuelEconomy != null) fuelEconomySheetActive = overrideFuelEconomy
            nightHighwayActive to fuelEconomySheetActive
        }
        return computeRequestedPidsStatic(prefs, night, fuel)
    }

    companion object {
        fun computeRequestedPidsStatic(
            prefs: LauncherPrefs,
            includeNightHighway: Boolean = false,
            includeFuelEconomy: Boolean = false
        ): Set<ObdPid> {
            val visibleWidgets = prefs.slotsForCurrentSkin().asSequence().filter { it.visible }.mapTo(HashSet()) { it.type }
            val safety = prefs.safetyAlerts
            val coPilotNeedsSpeed = safety.overspeedChimeEnabled || safety.fatigueIntervalMinutes > 0 || safety.hideEditControlsWhileDriving
            return WidgetMetricsEngine.computeRequestedObdPids(visibleWidgets, prefs.widgetPrefs, coPilotNeedsSpeed || includeNightHighway, includeFuelEconomy)
        }
    }
}

internal object LacettiAppPolicies {
    private const val MAX_OUTBOUND_URI_LEN = 2_048
    private const val YANDEX_MAPS_PACKAGE = "ru.yandex.yandexmaps"
    private const val YANDEX_NAVI_PACKAGE = "ru.yandex.yandexnavi"

    fun isValidGeoCoord(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && lat in -85.05..85.05 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

    fun resolveInitialHeadlightEvent(headlamp: Int?, lampletState: Int?, themeMode: Int?): CanLightEvent {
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

    fun resolveBestWeatherCoords(telemetry: TelemetryState, bgLat: Double, bgLon: Double): Pair<Double, Double> = when {
        isValidGeoCoord(telemetry.lat, telemetry.lon) && (telemetry.hasFix || telemetry.lastFixEpochMs > 0L) -> telemetry.lat to telemetry.lon
        isValidGeoCoord(bgLat, bgLon) -> bgLat to bgLon
        isValidGeoCoord(telemetry.lat, telemetry.lon) -> telemetry.lat to telemetry.lon
        else -> LauncherPrefs.DEFAULT_LAT_KEMEROVO to LauncherPrefs.DEFAULT_LON_KEMEROVO
    }

    fun computeCalibratedKm(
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

    fun resolveCanLightBroadcast(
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

    private val STRICT_GEO_URI_REGEX = Regex(
        "^geo:(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)(?:\\?[A-Za-z0-9._~%!$&'()*+,;=:@/?-]*)?$",
        RegexOption.IGNORE_CASE
    )

    @JvmOverloads
    fun resolveYandexViewTarget(uriString: String?, explicitPackage: String? = null): Pair<String, String>? {
        if (uriString.isNullOrBlank() || uriString.length > MAX_OUTBOUND_URI_LEN) return null
        if (uriString.any { it < ' ' || it == '\u007F' || Character.isISOControl(it) }) return null
        return when {
            uriString.startsWith("yandexmaps://", ignoreCase = true) -> uriString to YANDEX_MAPS_PACKAGE
            uriString.startsWith("yandexnavi://", ignoreCase = true) -> uriString to YANDEX_NAVI_PACKAGE
            uriString.startsWith("dgis://", ignoreCase = true) -> uriString to "ru.dublgis.dgismobile"
            uriString.startsWith("geo:", ignoreCase = true) -> {
                if (uriString.any { it.isWhitespace() } || uriString.contains("://")) return null
                val safePkg = PreferredAppsConfig.sanitizePackage(explicitPackage)
                if (safePkg == null || safePkg !in PreferredAppBindings.GEO_URI_NAV_PACKAGES) return null
                val match = STRICT_GEO_URI_REGEX.matchEntire(uriString) ?: return null
                val lat = match.groupValues[1].toDoubleOrNull() ?: return null
                val lon = match.groupValues[2].toDoubleOrNull() ?: return null
                if (GeoCoordBounds.isValidMercatorCoord(lat, lon)) uriString to safePkg else null
            }
            else -> null
        }
    }

    fun routeToHomePlaceWith(
        savedPlaces: List<SavedPlace>, curLat: Double, curLon: Double, ingest: (String, Double, Double) -> Boolean
    ): Boolean {
        val home = savedPlaces.firstOrNull { it.icon == SavedPlaceIcon.HOME && SavedPlacesCatalog.isValidMercatorCoord(it.lat, it.lon) }
            ?: savedPlaces.firstOrNull { it.label.equals("Дом", ignoreCase = true) && SavedPlacesCatalog.isValidMercatorCoord(it.lat, it.lon) }
            ?: return false
        val geoUri = SavedPlacesCatalog.toGeoUri(home).takeIf { it.isNotEmpty() } ?: return false
        return ingest(geoUri, curLat, curLon)
    }

    private fun isExternalAudioQuickApp(app: QuickApp?): Boolean =
        app == QuickApp.YANDEX_MUSIC || app == QuickApp.BLUETOOTH_AUDIO || app == QuickApp.ZLINK

    fun executeQuickAppLaunch(
        target: QuickApp, launchQuick: (QuickApp) -> Boolean, launchPkg: (String) -> Boolean,
        onRadioOpened: () -> Unit, onExternalAudioFocus: () -> Unit, onYieldScanner: () -> Unit, onResumeObd: () -> Unit
    ): Boolean {
        if (target == QuickApp.CAR_SCANNER) onYieldScanner()
        val launched = if (target == QuickApp.ZLINK) launchQuick(QuickApp.ZLINK) || QuickApp.ZLINK.candidates.any(launchPkg) else launchQuick(target)
        when {
            target == QuickApp.RADIO && launched -> onRadioOpened()
            isExternalAudioQuickApp(target) && launched -> onExternalAudioFocus()
            target == QuickApp.CAR_SCANNER && !launched -> onResumeObd()
        }
        return launched
    }

    fun executePackageLaunch(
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
            isExternalAudioQuickApp(launchedKind) -> onExternalAudioFocus()
            isScanner && launchedKind == null -> onResumeObd()
        }
        return launchedKind
    }

    fun executeColdBootPackageLaunch(
        packageName: String,
        preferredMusicPackage: String?,
        launchQuickPackage: (String) -> QuickApp?,
        launchDirectPackage: (String) -> Boolean,
        onExternalAudioFocus: () -> Unit
    ): Boolean {
        if (QuickApp.forPackage(packageName) != null) {
            return launchQuickPackage(packageName) != null
        }
        val launched = launchDirectPackage(packageName)
        if (launched && preferredMusicPackage != null && packageName.equals(preferredMusicPackage, ignoreCase = true)) {
            onExternalAudioFocus()
        }
        return launched
    }

    fun executeOpenBluetoothSettings(
        openBtSettings: () -> Boolean,
        openFallbackSettings: () -> Boolean,
        onNotice: (String) -> Unit
    ): Boolean {
        if (openBtSettings()) return true
        if (openFallbackSettings()) return true
        onNotice("Откройте Настройки Bluetooth вручную на ГУ")
        return false
    }
}
