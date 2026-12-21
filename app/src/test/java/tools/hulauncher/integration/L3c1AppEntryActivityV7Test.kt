package tools.hulauncher.integration

import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.Intent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.ColdBootSyncGate
import tools.hulauncher.LacettiApp
import tools.hulauncher.MainActivity
import tools.hulauncher.ObdPermissionPromptCoordinator
import tools.hulauncher.ProcessAutoBrightnessRunner
import tools.hulauncher.WeatherRefreshPolicyGate
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ScreenBrightnessController
import tools.hulauncher.service.TelemetryState
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral, security, concurrency, architecture, and performance TDD suite for Lane L3c1 (18 SPEC IDs):
 * LacettiApp, LacettiAppCoordinators, CockpitSessionFacade, MainActivity, PrefsStore, WidgetMetricsConfig,
 * PreferredAppBindings, ScreenBrightnessController.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class L3c1AppEntryActivityV7Test {

    private fun readMainSource(relPath: String): String {
        val candidates = listOf(
            File("app/src/main/java/tools/hulauncher/$relPath"),
            File("src/main/java/tools/hulauncher/$relPath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate main source $relPath from ${File(".").absolutePath}")
        return file.readText(StandardCharsets.UTF_8)
    }

    private fun stripComments(src: String): String =
        src.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .lines()
            .joinToString("\n") { line ->
                val idx = line.indexOf("//")
                if (idx >= 0) line.substring(0, idx) else line
            }

    @Test
    fun bug002_preferredNavigationPackageOrderingAndExplicitDestBypassesContentIntent() {
        val orderMethod = PreferredAppBindings::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("orderRouteLaunchUris") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 4
        }
        assertNotNull("PreferredAppBindings must expose orderRouteLaunchUris(preferredNavPkg, mapsUri, naviUri, dgisUri)", orderMethod)
        orderMethod!!.isAccessible = true

        val mapsUri = "yandexmaps://maps.yandex.ru/?rtext=~55.35,86.08&rtt=auto"
        val naviUri = "yandexnavi://build_route_on_map?lat_to=55.35&lon_to=86.08"
        val dgisUri = "dgis://2gis.ru/routeSearch/rsType/car/to/86.08,55.35"

        @Suppress("UNCHECKED_CAST")
        val dgisFirst = orderMethod.invoke(PreferredAppBindings, "ru.dublgis.dgismobile", mapsUri, naviUri, dgisUri) as List<String>
        assertEquals("2GIS preferred navigator must try dgis:// first", dgisUri, dgisFirst.firstOrNull())
        assertEquals(3, dgisFirst.size)

        @Suppress("UNCHECKED_CAST")
        val naviFirst = orderMethod.invoke(PreferredAppBindings, "ru.yandex.yandexnavi", mapsUri, naviUri, dgisUri) as List<String>
        assertEquals("Yandex Navigator preferred must try yandexnavi:// first", naviUri, naviFirst.firstOrNull())

        @Suppress("UNCHECKED_CAST")
        val autoOrder = orderMethod.invoke(PreferredAppBindings, null, mapsUri, naviUri, dgisUri) as List<String>
        assertEquals(listOf(mapsUri, naviUri, dgisUri), autoOrder)

        val shouldUseContent = LacettiApp.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("shouldUseNavContentIntent") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 3
        }
        assertNotNull("LacettiApp.Companion must expose shouldUseNavContentIntent(preferExplicitUri, destLat, destLon)", shouldUseContent)
        shouldUseContent!!.isAccessible = true
        assertFalse(
            "Explicit destination coordinates MUST bypass stale notification contentIntent even when preferExplicitUri=false",
            shouldUseContent.invoke(LacettiApp.Companion, false, 55.35, 86.08) as Boolean
        )
        assertTrue(shouldUseContent.invoke(LacettiApp.Companion, false, null, null) as Boolean)
        assertFalse(shouldUseContent.invoke(LacettiApp.Companion, true, null, null) as Boolean)
    }

    @Test
    fun bug003_externalAudioFocusTeardownFiresForYandexMusicBtAudioZlinkAndDirectAudioPackages() {
        var externalFocusCalls = 0
        for (target in listOf(QuickApp.YANDEX_MUSIC, QuickApp.BLUETOOTH_AUDIO, QuickApp.ZLINK)) {
            val before = externalFocusCalls
            val ok = LacettiApp.executeQuickAppLaunch(
                target = target,
                launchQuick = { true },
                launchPkg = { true },
                onRadioOpened = {},
                onExternalAudioFocus = { externalFocusCalls++ },
                onYieldScanner = {},
                onResumeObd = {}
            )
            assertTrue(ok)
            assertEquals("executeQuickAppLaunch($target) must tear down FM radio audio focus", before + 1, externalFocusCalls)
        }
        // Failed launch must NOT tear down FM radio
        val beforeFail = externalFocusCalls
        assertFalse(
            LacettiApp.executeQuickAppLaunch(
                target = QuickApp.YANDEX_MUSIC, launchQuick = { false }, launchPkg = { false },
                onRadioOpened = {}, onExternalAudioFocus = { externalFocusCalls++ }, onYieldScanner = {}, onResumeObd = {}
            )
        )
        assertEquals(beforeFail, externalFocusCalls)

        // Direct package launches for audio apps must ALSO tear down FM radio
        for (pkg in listOf("ru.yandex.music", "com.autochips.bluetooth", "com.zvooq.openplay", "com.aimp.player")) {
            val before = externalFocusCalls
            val kind = LacettiApp.executePackageLaunch(
                packageName = pkg,
                launchForPkg = { p -> QuickApp.forPackage(p) },
                launchPkg = { true },
                launchQuick = { false },
                onRadioOpened = {},
                onExternalAudioFocus = { externalFocusCalls++ },
                onYieldScanner = {},
                onResumeObd = {}
            )
            assertNotNull(kind)
            assertEquals("executePackageLaunch($pkg) must tear down FM radio audio focus", before + 1, externalFocusCalls)
        }
    }

    @Test
    fun bug004_obdDtcFuelSheetDemandsIntakeMapIntakeTempRpmAndSpeedPids() {
        val compute3 = LacettiApp.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("computeAppRequestedObdPids") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 3
        }
        assertNotNull("LacettiApp.Companion must expose 3-arg computeAppRequestedObdPids(prefs, includeNightHighway, includeFuelEconomy)", compute3)
        compute3!!.isAccessible = true

        // Hide all OBD & Speedo widgets -> when OBD_DTC_FUEL sheet is open, fuel economy PIDs MUST still be demanded!
        val prefs = LauncherPrefs(
            slotsBySkin = mapOf(
                LauncherPrefs().skin to LauncherPrefs().slotsForCurrentSkin().map {
                    if (it.type == WidgetType.OBD_GAUGES || it.type == WidgetType.SPEEDOMETER || it.type == WidgetType.TRIP_COMPUTER) {
                        it.copy(visible = false)
                    } else it
                }
            )
        )
        @Suppress("UNCHECKED_CAST")
        val pids = compute3.invoke(LacettiApp.Companion, prefs, false, true) as Set<ObdPid>
        assertTrue("OBD_DTC_FUEL sheet must demand INTAKE_MAP (010B)", ObdPid.INTAKE_MAP in pids)
        assertTrue("OBD_DTC_FUEL sheet must demand INTAKE_TEMP (010F)", ObdPid.INTAKE_TEMP in pids)
        assertTrue("OBD_DTC_FUEL sheet must demand ENGINE_RPM (010C)", ObdPid.ENGINE_RPM in pids)
        assertTrue("OBD_DTC_FUEL sheet must demand VEHICLE_SPEED (010D)", ObdPid.VEHICLE_SPEED in pids)

        val rootSrc = stripComments(readMainSource("LacettiRoot.kt"))
        assertTrue("LacettiRoot must include OBD_DTC_FUEL in syncObdPollingDemand", rootSrc.contains("OBD_DTC_FUEL"))
    }

    @Test
    fun bug005_widgetPickerReentrancyGuardAndColdBootSyncGateEarlyOnStopCleanup() {
        // 1) ColdBootSyncGate runs pending widget cleanup even if Activity stops before Frame 1
        val cleanupMethod = ColdBootSyncGate::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("consumePendingWidgetCleanup") && !it.isSynthetic && it.parameterCount == 0
        }
        assertNotNull("ColdBootSyncGate must expose consumePendingWidgetCleanup() for deterministic orphan cleanup", cleanupMethod)
        cleanupMethod!!.isAccessible = true

        val gateEarlyStop = ColdBootSyncGate()
        gateEarlyStop.onStop()
        assertFalse("onPostFrame after early onStop returns false", gateEarlyStop.onPostFrame(isStarted = false))
        assertTrue("onResume after early onStop returns true", gateEarlyStop.onResume())
        assertTrue("Abandoned pendingAppWidgetId cleanup must still run once on resume after early onStop", cleanupMethod.invoke(gateEarlyStop) as Boolean)
        assertFalse("Cleanup must be idempotent (runs at most once)", cleanupMethod.invoke(gateEarlyStop) as Boolean)

        // 2) Re-entrancy guard in MainActivity.launchAppWidgetPicker
        val mainSrc = stripComments(readMainSource("MainActivity.kt"))
        val pickerIdx = mainSrc.indexOf("private fun launchAppWidgetPicker()")
        assertTrue(pickerIdx >= 0)
        val pickerBody = mainSrc.substring(pickerIdx, minOf(mainSrc.length, pickerIdx + 400))
        assertTrue(
            "launchAppWidgetPicker must guard against re-entrancy while awaitingWidgetResult is true",
            pickerBody.contains("if (awaitingWidgetResult) return")
        )
    }

    @Test
    fun concurrency001_postFrameSystemInitReconcilesHeadlampStateAfterRegisteringReceivers() {
        val coordKt = runCatching { Class.forName("tools.hulauncher.LacettiAppCoordinatorsKt") }.getOrNull()
        assertNotNull("LacettiAppCoordinators must expose executePostFrameInitSequence(registerReceivers, reconcileHeadlights, postInitWork)", coordKt)
        val initSeq = coordKt!!.declaredMethods.firstOrNull {
            it.name.startsWith("executePostFrameInitSequence") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 3
        }
        assertNotNull("LacettiAppCoordinators must expose executePostFrameInitSequence(registerReceivers, reconcileHeadlights, postInitWork)", initSeq)
        initSeq!!.isAccessible = true

        val order = mutableListOf<String>()
        initSeq.invoke(
            null,
            { order.add("register_receivers") },
            { order.add("reconcile_headlights") },
            { order.add("post_init_work") }
        )
        assertEquals(
            "Receivers/observers must be registered BEFORE post-registration headlamp reconcile so no cold-boot edge is lost",
            listOf("register_receivers", "reconcile_headlights", "post_init_work"),
            order
        )
    }

    @Test
    fun concurrency002_autoBrightnessWakeInvalidationEmitsAndSerializesWithSystemWrites() = runTest(StandardTestDispatcher()) {
        val written = mutableListOf<Int>()
        val runner = ProcessAutoBrightnessRunner(
            canWriteSettings = { true },
            writeSystemBrightness = { v -> written.add(v); true }
        )
        val prefsFlow = MutableStateFlow(
            LauncherPrefs(
                themeOverride = ThemeOverrideMode.DAY,
                autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 80, nightPercent = 25)
            )
        )
        val teleFlow = MutableStateFlow(TelemetryState(lat = 55.35, lon = 86.08, canHeadlightsOn = false))
        val clockFlow = MutableStateFlow(ClockTick(minuteEpoch = 29_000_000L, zoneId = "Asia/Krasnoyarsk"))
        val job = runner.start(this, prefsFlow, teleFlow, clockFlow)
        try {
            advanceUntilIdle()
            assertEquals(1, written.size)
            // ACTION_SCREEN_ON calls invalidateCache() with NO change in minute/prefs/telemetry -> MUST re-emit & re-apply!
            runner.invalidateCache()
            advanceUntilIdle()
            assertEquals("invalidateCache() must emit invalidation signal so screen-on immediately refreshes brightness", 2, written.size)
            assertEquals(written[0], written[1])
        } finally {
            job.cancel()
        }

        // ScreenBrightnessController must expose shared serialized write entry point so dual writers cannot race
        val serializedWrite = ScreenBrightnessController::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("writeSystemBrightnessSerialized") && !it.isSynthetic && it.parameterCount == 2
        }
        assertNotNull("ScreenBrightnessController must serialize Settings.System.SCREEN_BRIGHTNESS writes across process", serializedWrite)
    }

    @Test
    fun concurrency003_backupCoordinatorSerializesFlushesTelemetryAndPrefsAndSyncsColdBootVolumeCap() {
        val coordCls = runCatching { Class.forName("tools.hulauncher.SettingsBackupOperationCoordinator") }.getOrNull()
        assertNotNull("LacettiAppCoordinators must expose SettingsBackupOperationCoordinator", coordCls)
        val coord = coordCls!!.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

        val runExport = coordCls.declaredMethods.first { it.name == "runExport" && !it.isSynthetic && it.parameterCount == 3 }.apply { isAccessible = true }
        val runImport = coordCls.declaredMethods.first { it.name == "runRestoreAndSync" && !it.isSynthetic && it.parameterCount == 3 }.apply { isAccessible = true }

        // 1) Export flushes TelemetryHub and PrefsStore BEFORE snapshot export
        val exportOrder = mutableListOf<String>()
        runExport.invoke(
            coord,
            { exportOrder.add("flush_telemetry") },
            { exportOrder.add("flush_prefs") },
            { exportOrder.add("export"); "ok" }
        )
        assertEquals(listOf("flush_telemetry", "flush_prefs", "export"), exportOrder)

        // 2) Import/Undo serializes restore + post-import sync + prefs flush inside one lock
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()

        val t1 = Thread {
            runImport.invoke(
                coord,
                { events.add("op1_restore"); entered.countDown(); release.await(3, TimeUnit.SECONDS); "ok1" },
                { events.add("op1_sync") },
                { events.add("op1_flush_prefs") }
            )
        }.apply { isDaemon = true }
        t1.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))

        val t2 = Thread {
            runImport.invoke(
                coord,
                { events.add("op2_restore"); "ok2" },
                { events.add("op2_sync") },
                { events.add("op2_flush_prefs") }
            )
            secondDone.countDown()
        }.apply { isDaemon = true }
        t2.start()
        try {
            assertFalse("Second backup restore/undo must block until first restore+sync+flush finishes", secondDone.await(150, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            t1.join(2_000L)
            t2.join(2_000L)
        }
        assertEquals(listOf("op1_restore", "op1_sync", "op1_flush_prefs", "op2_restore", "op2_sync", "op2_flush_prefs"), events)

        // 3) LacettiApp.applyPostImportRuntimeSync must sync coldBootVolumeCapPct into tier2Runtime
        val appSrc = stripComments(readMainSource("LacettiApp.kt"))
        assertTrue("applyPostImportRuntimeSync must sync coldBootVolumeCapPct", appSrc.contains("setColdBootVolumeCapPct(snap.coldBootVolumeCapPct)"))
    }

    @Test
    fun sec008_dgisBrowsableIntentRejectsUnencodedWhitespaceControlCharsAndOverlongTruncation() {
        // 1) Unencoded ASCII space smuggling secondary token MUST be rejected
        val spaceSmuggle = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_VIEW, flags = 0, mimeType = null, dataScheme = "dgis",
            dataUriString = "dgis://2gis.ru/routeSearch/rsType/car/to/86.0873,55.3550 https://evil.example/x",
            textProvider = { null }, subjectProvider = { null }
        )
        assertNull("Unencoded space in dgis:// BROWSABLE URI must be rejected", spaceSmuggle)

        // 2) Unicode NBSP smuggling MUST be rejected
        val nbspSmuggle = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_VIEW, flags = 0, mimeType = null, dataScheme = "dgis",
            dataUriString = "dgis://2gis.ru/routeSearch/rsType/car/to/86.0873,55.3550\u00A0evil",
            textProvider = { null }, subjectProvider = { null }
        )
        assertNull("Unicode whitespace in dgis:// BROWSABLE URI must be rejected", nbspSmuggle)

        // 3) Overlong dgis:// URI (> 2048 chars) MUST be rejected cleanly rather than silently truncated
        val overlongDgis = "dgis://2gis.ru/routeSearch/rsType/car/to/86.0873,55.3550?q=" + "A".repeat(2_500)
        val overlongResult = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_VIEW, flags = 0, mimeType = null, dataScheme = "dgis",
            dataUriString = overlongDgis, textProvider = { null }, subjectProvider = { null }
        )
        assertNull("Overlong dgis:// URI must be rejected rather than silently truncated", overlongResult)

        // 4) Valid single dgis:// URI still accepted cleanly
        val validDgis = "dgis://2gis.ru/routeSearch/rsType/car/to/86.0873,55.3550"
        assertEquals(
            validDgis,
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null, dataScheme = "dgis",
                dataUriString = validDgis, textProvider = { null }, subjectProvider = { null }
            )
        )
    }

    @Test
    fun arch001_lacettiAppEncapsulatesPrefsStoreAndTier2RuntimeBehindCockpitFacade() {
        val facadeCls = runCatching { Class.forName("tools.hulauncher.CockpitSessionFacade") }.getOrNull()
        assertNotNull("ARCH-001: CockpitSessionFacade narrow command/query facade must exist", facadeCls)
        val appSrc = stripComments(readMainSource("LacettiApp.kt"))
        assertTrue(
            "ARCH-001: prefsStore must be private in LacettiApp.kt (no external direct mutator leaks)",
            Regex("""\bprivate\s+lateinit\s+var\s+prefsStore\b""").containsMatchIn(appSrc)
        )
        assertTrue(
            "ARCH-001: tier2Runtime must be private in LacettiApp.kt",
            Regex("""\bprivate\s+lateinit\s+var\s+tier2Runtime\b""").containsMatchIn(appSrc)
        )
    }

    @Test
    fun arch002_mainActivityCompanionRemovesTrivialObdForwardingWrappers() {
        val companionMethods = MainActivity.Companion::class.java.declaredMethods.map { it.name }.toSet()
        for (wrapper in listOf(
            "resolveObdRuntimeReconcileAction",
            "resolveObdPermissionResultAction",
            "buildBluetoothConnectRequestPermissions",
            "hasObdBluetoothConnectPermission",
            "shouldRequestBluetoothConnect"
        )) {
            assertFalse(
                "ARCH-002: Trivial OBD forwarding wrapper '$wrapper' must be removed from MainActivity.Companion",
                companionMethods.any { it.startsWith(wrapper) }
            )
        }
    }

    @Test
    fun bug085_routeToHomePlaceReturnsActualIngestSharedTargetResult() {
        val helper = LacettiApp.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("routeToHomePlaceWith") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 4
        }
        assertNotNull("LacettiApp.Companion must expose testable routeToHomePlaceWith(savedPlaces, lat, lon, ingest)", helper)
        helper!!.isAccessible = true

        val home = listOf(SavedPlace("h1", "Дом", 55.3550, 86.0873, SavedPlaceIcon.HOME))
        val rejected = helper.invoke(LacettiApp.Companion, home, 55.35, 86.08, { _: String, _: Double, _: Double -> false }) as Boolean
        assertFalse("routeToHomePlace must return false when ingestSharedTarget rejects target", rejected)
        val accepted = helper.invoke(LacettiApp.Companion, home, 55.35, 86.08, { _: String, _: Double, _: Double -> true }) as Boolean
        assertTrue("routeToHomePlace must return true when ingestSharedTarget accepts target", accepted)
    }

    @Test
    fun bug086_weatherRefreshGateSentinelAtMonoZeroFiniteBoundsAndObdPromptBoundary() {
        // 1) WeatherRefreshPolicyGate must use Long.MIN_VALUE sentinel so acquisition at mono t=0 still throttles t=1000
        val gate = WeatherRefreshPolicyGate(coldBootReadyMonoMs = 0L, triggerIntervalMs = 60_000L, triggerDisplacementM = 5_000.0)
        assertTrue(gate.tryAcquireForLocationFix(55.35, 86.08, nowMonoMs = 0L))
        assertFalse("0L sentinel bug: fix at t=1000ms after acquisition at t=0L must stay throttled", gate.tryAcquireForLocationFix(55.35, 86.08, nowMonoMs = 1_000L))

        // 2) tryAcquireForExplicitRefresh must validate finite WGS-84 coordinates
        assertFalse("Explicit refresh with NaN lat must be rejected", gate.tryAcquireForExplicitRefresh(Double.NaN, 86.08, 100_000L))
        assertFalse("Explicit refresh with out-of-range lat (>90) must be rejected", gate.tryAcquireForExplicitRefresh(95.0, 86.08, 100_000L))
        assertFalse("Explicit refresh with out-of-range lon (>180) must be rejected", gate.tryAcquireForExplicitRefresh(55.35, 181.0, 100_000L))

        // 3) ObdPermissionPromptCoordinator rejects forged future token > current issued token without poisoning lastConsumed
        val prompt = ObdPermissionPromptCoordinator()
        val t1 = prompt.requestPrompt()
        assertFalse("Forged future token > current issued token must be rejected", prompt.tryConsume(t1 + 50))
        assertTrue("Legitimate current token t1 must remain consumable after forged future probe", prompt.tryConsume(t1))
    }

    @Test
    fun bug087_lacettiAppContainsZeroEmptyCatchThrowableBlocks() {
        val appSrc = stripComments(readMainSource("LacettiApp.kt"))
        assertFalse(
            "LacettiApp.kt must catch specific Exception subclasses, NEVER Throwable (which swallows OOM/LinkageError)",
            Regex("""catch\s*\(\s*\w+\s*:\s*Throwable\s*\)""").containsMatchIn(appSrc)
        )
    }

    @Test
    fun bug088_invalidAppWidgetIdZeroRejectedAcrossAllocationPersistenceAndReaping() {
        val deleted = mutableListOf<Int>()
        val reaped = MainActivity.reapOrphanedAppWidgetIds(
            allocatedIds = intArrayOf(-1, AppWidgetManager.INVALID_APPWIDGET_ID, 10, 20),
            activeAppWidgetId = 10,
            pendingAppWidgetId = -1,
            deleteWidgetId = { deleted.add(it) }
        )
        assertEquals(
            "AppWidgetManager.INVALID_APPWIDGET_ID (0) must NEVER be treated as a valid bound/orphan widget ID",
            listOf(20),
            deleted
        )
        assertEquals(listOf(20), reaped)
    }

    @Test
    fun bug089_runtimePermissionLauncherCatchesActivityNotFoundAndSecurityException() {
        val helper = MainActivity.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("launchRuntimePermissionsSafely") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 3
        }
        assertNotNull("MainActivity.Companion must expose launchRuntimePermissionsSafely(perms, launcher, onUnavailable)", helper)
        helper!!.isAccessible = true

        val notices = AtomicInteger(0)
        val okAnf = helper.invoke(
            MainActivity.Companion,
            arrayOf("android.permission.ACCESS_FINE_LOCATION"),
            { _: Array<String> -> throw ActivityNotFoundException("No PermissionController on stripped HU ROM") },
            { notices.incrementAndGet(); Unit }
        ) as Boolean
        assertFalse(okAnf)
        assertEquals(1, notices.get())

        val okSec = helper.invoke(
            MainActivity.Companion,
            arrayOf("android.permission.BLUETOOTH_CONNECT"),
            { _: Array<String> -> throw SecurityException("Permission dialog blocked") },
            { notices.incrementAndGet(); Unit }
        ) as Boolean
        assertFalse(okSec)
        assertEquals(2, notices.get())
    }

    @Test
    fun concurrency030_onTerminateUnregistersReceiversAndCancelsScopeBeforeClosingRepos() {
        val coordKt = runCatching { Class.forName("tools.hulauncher.LacettiAppCoordinatorsKt") }.getOrNull()
        assertNotNull("LacettiAppCoordinators must expose executeTerminateSequence(unregisterReceivers, cancelScope, flushState, closeSubsystems)", coordKt)
        val termSeq = coordKt!!.declaredMethods.firstOrNull {
            it.name.startsWith("executeTerminateSequence") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 4
        }
        assertNotNull("LacettiAppCoordinators must expose executeTerminateSequence(unregisterReceivers, cancelScope, flushState, closeSubsystems)", termSeq)
        termSeq!!.isAccessible = true

        val steps = mutableListOf<String>()
        termSeq.invoke(
            null,
            { steps.add("unregister_receivers") },
            { steps.add("cancel_scope") },
            { steps.add("flush_state") },
            { steps.add("close_subsystems") }
        )
        assertEquals(
            "onTerminate must unregister receivers & cancel appScope BEFORE flushing and closing repositories",
            listOf("unregister_receivers", "cancel_scope", "flush_state", "close_subsystems"),
            steps
        )
    }

    @Test
    fun perf013_lacettiAppExposesIdempotentTriggerPostFrameSystemInitWithoutPreFrameIdleHandler() {
        val trigger = LacettiApp::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("triggerPostFrameSystemInit") && !it.isSynthetic && it.parameterCount == 0
        }
        assertNotNull("LacettiApp must expose idempotent triggerPostFrameSystemInit() called post-Frame-1 from MainActivity", trigger)

        val appSrc = stripComments(readMainSource("LacettiApp.kt"))
        assertFalse(
            "LacettiApp must NOT attach MessageQueue.IdleHandler in Application.onCreate() before Frame 1",
            appSrc.contains("addIdleHandler(")
        )
        val mainSrc = stripComments(readMainSource("MainActivity.kt"))
        assertTrue(
            "MainActivity window.decorView.post must invoke app.triggerPostFrameSystemInit()",
            mainSrc.contains("app.triggerPostFrameSystemInit()")
        )
    }

    @Test
    fun perf014_setPendingAppWidgetIdReturnsChangedFlagAndNeverBlocksUnbounded() {
        val setPending = PrefsStore::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("setPendingAppWidgetId") && !it.isSynthetic && it.parameterCount == 1
        }
        assertNotNull("PrefsStore must expose setPendingAppWidgetId(Int)", setPending)
        assertEquals(
            "PrefsStore.setPendingAppWidgetId must return Boolean so callers skip flushing when ID is unchanged",
            Boolean::class.javaPrimitiveType,
            setPending!!.returnType
        )
        val mainSrc = stripComments(readMainSource("MainActivity.kt"))
        assertFalse(
            "MainActivity must NEVER call unbounded flushPendingBackgroundCommits() on Main Thread",
            mainSrc.contains("flushPendingBackgroundCommits()")
        )
    }
}
