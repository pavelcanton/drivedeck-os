package tools.hulauncher.integration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.ColdBootAutoLaunchCoordinator
import tools.hulauncher.DriveLockPolicy
import tools.hulauncher.LacettiApp
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.automotive.TripHistoryEntry
import tools.hulauncher.automotive.TripHistoryLedger
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.YandexNavParser
import tools.hulauncher.persistence.AudioVolumeBackend
import tools.hulauncher.persistence.AudioVolumeController
import tools.hulauncher.persistence.TripHistoryStore
import tools.hulauncher.service.MediaNotificationListener
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.screens.CustomizerAction
import tools.hulauncher.ui.screens.DashboardAction
import tools.hulauncher.ui.screens.SystemTabAction
import tools.hulauncher.ui.sheets.Tier2SheetKind
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral JVM test suite for Crystal Clean v7 Lane L3c2:
 * BUG-006, BUG-007, BUG-008, BUG-090, HW-001, ARCH-003, UX-006, FEAT-001, FEAT-003.
 */
class L3c2RootDriveLockFeaturesV7Test {

    private fun resolveMainRoot(): File =
        listOf(File("src/main/java/tools/hulauncher"), File("app/src/main/java/tools/hulauncher"))
            .firstOrNull { it.isDirectory }
            ?: error("Could not locate main Kotlin root from ${File(".").absolutePath}")

    private fun readMainFile(relPath: String): String =
        File(resolveMainRoot(), relPath).readText(StandardCharsets.UTF_8)

    private fun readManifest(): String =
        listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.isFile }
            .readText(StandardCharsets.UTF_8)

    private fun stripComments(src: String): String =
        src.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .lines()
            .joinToString("\n") { line ->
                val idx = line.indexOf("//")
                if (idx >= 0) line.substring(0, idx) else line
            }

    private fun findDeclaredMethod(cls: Class<*>, namePrefix: String, paramCount: Int) =
        cls.declaredMethods.firstOrNull {
            (it.name == namePrefix || it.name.startsWith("$namePrefix\$")) &&
                !it.isSynthetic && !it.name.contains("lambda") && it.parameterCount == paramCount
        }?.apply { isAccessible = true }

    private fun withTempDir(prefix: String, block: (File) -> Unit) {
        val dir = Files.createTempDirectory(prefix).toFile()
        try {
            block(dir)
        } finally {
            dir.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        }
    }

    // =========================================================================
    // 1. BUG-006: ActiveTrip (Trip B) reset recording, no start underflow, undo rollback
    // =========================================================================

    @Test
    fun bug006_resetTripRecordsActiveTripPreventsUnderflowAndRollsBackOnUndo() {
        // 1. Safe non-underflowing startedAtEpochMs calculation on early RTC epochs
        val startFn = findDeclaredMethod(TripHistoryLedger::class.java, "computeSafeStartedAtEpochMs", 2)
        assertNotNull("TripHistoryLedger.computeSafeStartedAtEpochMs(endedAt, elapsedMs) must exist", startFn)
        assertEquals(0L, startFn!!.invoke(TripHistoryLedger, 5_000L, 3_600_000L))
        assertEquals(0L, startFn.invoke(TripHistoryLedger, -100L, 60_000L))
        assertEquals(1_700_000_000_000L, startFn.invoke(TripHistoryLedger, 1_700_000_600_000L, 600_000L))

        // 2. Runtime Trip B reset recording + UndoResetTrip rollback via TripHistoryStore
        val resetCoordCls = runCatching { Class.forName("tools.hulauncher.RootTripResetCoordinator") }.getOrNull()
        assertNotNull("tools.hulauncher.RootTripResetCoordinator must exist", resetCoordCls)

        withTempDir("l3c2-bug006") { dir ->
            val store = TripHistoryStore(dir, asyncScope = null)
            val hub = TelemetryHub(
                initialTripAState = PersistedTripState(distanceKm = 3.2, elapsedMs = 300_000L, movingMs = 280_000L, maxSpeedKmh = 60.0, lastUpdateEpochMs = 1_700_000_000_000L),
                initialTripBState = PersistedTripState(distanceKm = 42.5, elapsedMs = 2_400_000L, movingMs = 2_100_000L, maxSpeedKmh = 108.0, lastUpdateEpochMs = 1_700_000_000_000L),
                initialActiveTripLeg = TripLegId.TRIP_B,
                nowEpochMsProvider = { 1_700_000_500_000L }
            )
            // Seed manual fillups so averageManualLPer100Km = 8.0 L/100km
            assertTrue(store.addManualFillup(10_000.0, 40.0, 1_699_000_000_000L))
            assertTrue(store.addManualFillup(10_500.0, 40.0, 1_699_500_000_000L))

            val coord = resetCoordCls!!.getDeclaredConstructor().newInstance()
            val recordFn = findDeclaredMethod(resetCoordCls, "resetActiveTripAndRecord", 6)
            val undoFn = findDeclaredMethod(resetCoordCls, "undoResetAndRollback", 3)
            assertNotNull("RootTripResetCoordinator.resetActiveTripAndRecord must exist", recordFn)
            assertNotNull("RootTripResetCoordinator.undoResetAndRollback must exist", undoFn)

            // Record active Trip B (42.5 km) while Trip A is 3.2 km
            val recorded = recordFn!!.invoke(
                coord,
                hub,
                { startMs: Long, endMs: Long, dist: Double, dur: Long, maxSpd: Double, fuel: Double? ->
                    val addReturningId = findDeclaredMethod(TripHistoryStore::class.java, "recordCompletedTripReturningId", 8)
                    assertNotNull("TripHistoryStore.recordCompletedTripReturningId must exist", addReturningId)
                    addReturningId!!.invoke(store, startMs, endMs, dist, dur, maxSpd, fuel, "", false) as Long?
                },
                10_000L,
                1_700_001_000_000L,
                8.0,
                null
            ) as Boolean
            assertTrue("Qualifying Trip B reset must be recorded", recorded)
            assertEquals("Exactly 1 trip entry must be persisted", 1, store.history.value.trips.size)
            val saved = store.history.value.trips.first()
            assertEquals("Recorded trip must come from activeTrip (Trip B = 42.5 km), NOT Trip A (3.2 km)", 42.5, saved.distanceKm, 0.05)
            assertEquals("Recorded trip must attach available avg fuel", 8.0, saved.avgFuelLPer100Km ?: -1.0, 0.05)
            assertEquals("Trip B must be reset to 0", 0.0, hub.state.value.tripB.distanceKm, 0.001)
            assertEquals("Trip A must remain untouched at 3.2 km", 3.2, hub.state.value.trip.distanceKm, 0.05)

            // Undo within 6s must restore Trip B AND remove the newly recorded trip entry from TripHistoryStore
            val removeFn = findDeclaredMethod(TripHistoryStore::class.java, "removeTripEntry", 2)
            assertNotNull("TripHistoryStore.removeTripEntry(id, endedAtEpochMs) must exist", removeFn)
            val undone = undoFn!!.invoke(
                coord,
                hub,
                12_000L,
                { tripId: Long, endedAt: Long -> removeFn!!.invoke(store, tripId, endedAt) as Boolean }
            ) as Boolean
            assertTrue("UndoResetTrip within 6s window must succeed", undone)
            assertEquals("Trip B must be restored after Undo", 42.5, hub.state.value.tripB.distanceKm, 0.05)
            assertTrue("UndoResetTrip must roll back the persisted TripHistory entry (0 orphans)", store.history.value.trips.isEmpty())

            // Re-record and verify Undo after expiry (>6s) does NOT delete persisted history
            assertTrue(
                recordFn.invoke(
                    coord,
                    hub,
                    { startMs: Long, endMs: Long, dist: Double, dur: Long, maxSpd: Double, fuel: Double? ->
                        findDeclaredMethod(TripHistoryStore::class.java, "recordCompletedTripReturningId", 8)!!
                            .invoke(store, startMs, endMs, dist, dur, maxSpd, fuel, "", false) as Long?
                    },
                    20_000L,
                    1_700_002_000_000L,
                    null,
                    null
                ) as Boolean
            )
            assertEquals(1, store.history.value.trips.size)
            val expiredUndo = undoFn.invoke(
                coord,
                hub,
                30_000L,
                { tripId: Long, endedAt: Long -> removeFn!!.invoke(store, tripId, endedAt) as Boolean }
            ) as Boolean
            assertFalse("Expired UndoResetTrip (>6s) must return false", expiredUndo)
            assertEquals("Expired undo must leave persisted trip intact", 1, store.history.value.trips.size)
            store.close()
        }

        // Verify LacettiRoot no longer hardcodes `.trip` on ResetTrip
        val rootSrc = stripComments(readMainFile("LacettiRoot.kt"))
        assertFalse("LacettiRoot must NOT read `.trip` on ResetTrip", rootSrc.contains("readInitialState(app.telemetryHub.state).trip"))
    }

    // =========================================================================
    // 2. BUG-007: Drive-Lock gates backup/undo, SavedPlaces restore, WidgetPrefs & Tier2 mutators
    // =========================================================================

    @Test
    fun bug007_driveLockGatesBackupRestorePlacesWidgetPrefsAndTier2Mutators() {
        val backupBlockedFn = findDeclaredMethod(DriveLockPolicy::class.java, "isBackupOperationBlocked", 1)
        val widgetPrefsBlockedFn = findDeclaredMethod(DriveLockPolicy::class.java, "isWidgetPrefsMutationBlocked", 1)
        assertNotNull("DriveLockPolicy.isBackupOperationBlocked(Boolean) must exist", backupBlockedFn)
        assertNotNull("DriveLockPolicy.isWidgetPrefsMutationBlocked(Boolean) must exist", widgetPrefsBlockedFn)

        assertEquals(true, backupBlockedFn!!.invoke(DriveLockPolicy, true))
        assertEquals(false, backupBlockedFn.invoke(DriveLockPolicy, false))
        assertEquals(true, widgetPrefsBlockedFn!!.invoke(DriveLockPolicy, true))
        assertEquals(false, widgetPrefsBlockedFn.invoke(DriveLockPolicy, false))

        // Verify host-side guards in LacettiRoot.kt and LacettiRootOverlays.kt
        val rootSrc = stripComments(readMainFile("LacettiRoot.kt"))
        assertTrue(
            "LacettiRoot SavedPlacesOverlay onRestorePlaces must enforce DriveLockPolicy",
            Regex("""onRestorePlaces\s*=\s*\{[^}]*DriveLockPolicy\.isSavedPlacesMutationBlocked""").containsMatchIn(rootSrc)
        )
        assertTrue(
            "LacettiRoot WidgetSlotPickerOverlay onUpdateWidgetPrefs must enforce DriveLockPolicy",
            Regex("""onUpdateWidgetPrefs\s*=\s*\{[^}]*DriveLockPolicy\.isWidgetPrefsMutationBlocked""").containsMatchIn(rootSrc)
        )
        assertTrue(
            "LacettiRoot CustomizerHost backup callbacks must enforce DriveLockPolicy.isBackupOperationBlocked",
            rootSrc.contains("DriveLockPolicy.isBackupOperationBlocked")
        )
        val overlaysSrc = stripComments(readMainFile("LacettiRootOverlays.kt"))
        assertTrue(
            "LacettiRootOverlays Tier2SheetBindingHost must enforce DriveLockPolicy",
            overlaysSrc.contains("DriveLockPolicy")
        )
    }

    // =========================================================================
    // 3. BUG-008: Universal mute signals FM Radio ONLY when FM is actually active/playing
    // =========================================================================

    @Test
    fun bug008_universalMuteSignalsFmRadioStrictlyWhenPlaying() {
        val bridgeCls = runCatching { Class.forName("tools.hulauncher.LacettiRootBridge") }.getOrNull()
        assertNotNull("tools.hulauncher.LacettiRootBridge must exist", bridgeCls)
        val helperFn = findDeclaredMethod(bridgeCls!!, "shouldSignalFmRadioOnUniversalMute", 1)
        assertNotNull("LacettiRootBridge.shouldSignalFmRadioOnUniversalMute(RadioState) must exist", helperFn)

        assertEquals(false, helperFn!!.invoke(bridgeCls.getDeclaredField("INSTANCE").get(null), RadioState(1023, isPlaying = false)))
        assertEquals(true, helperFn.invoke(bridgeCls.getDeclaredField("INSTANCE").get(null), RadioState(1023, isPlaying = true)))

        // Behavioral test with real AudioVolumeController + FM toggle counter
        var currentVol = 8
        val backend = object : AudioVolumeBackend {
            override fun getCurrentMusicVolume(): Int = currentVol
            override fun getMaxMusicVolume(): Int = 15
            override fun setMusicVolume(index: Int, showUi: Boolean) { currentVol = index }
        }
        val volCtrl = AudioVolumeController(backend, initialColdBootCapPct = 0)
        val fmToggles = AtomicInteger(0)
        val executeMuteFn = findDeclaredMethod(bridgeCls, "executeUniversalMute", 3)
        assertNotNull("LacettiRootBridge.executeUniversalMute must exist", executeMuteFn)

        // When FM radio is NOT playing (e.g., Yandex Music active), STREAM_MUSIC mutes but FM is NEVER toggled
        executeMuteFn!!.invoke(
            bridgeCls.getDeclaredField("INSTANCE").get(null),
            RadioState(1023, isPlaying = false),
            { cb: (() -> Unit)? -> volCtrl.toggleMute(cb); true },
            { fmToggles.incrementAndGet(); Unit }
        )
        assertEquals("STREAM_MUSIC must mute to 0", 0, currentVol)
        assertEquals("FM radio MUST NOT be signaled when isPlaying == false", 0, fmToggles.get())

        // Unmute while FM still inactive -> FM still never signaled
        executeMuteFn.invoke(
            bridgeCls.getDeclaredField("INSTANCE").get(null),
            RadioState(1023, isPlaying = false),
            { cb: (() -> Unit)? -> volCtrl.toggleMute(cb); true },
            { fmToggles.incrementAndGet(); Unit }
        )
        assertEquals("STREAM_MUSIC must restore to 8", 8, currentVol)
        assertEquals("FM radio MUST NOT be signaled on unmute when inactive", 0, fmToggles.get())

        // When FM radio IS playing -> FM toggle IS invoked once along with STREAM_MUSIC mute
        executeMuteFn.invoke(
            bridgeCls.getDeclaredField("INSTANCE").get(null),
            RadioState(1023, isPlaying = true),
            { cb: (() -> Unit)? -> volCtrl.toggleMute(cb); true },
            { fmToggles.incrementAndGet(); Unit }
        )
        assertEquals("STREAM_MUSIC must mute to 0", 0, currentVol)
        assertEquals("FM radio MUST be signaled when isPlaying == true", 1, fmToggles.get())
    }

    // =========================================================================
    // 4. BUG-090: onSaveParkedPinNow requires telemetry.hasFix & surfaces persistence failure
    // =========================================================================

    @Test
    fun bug090_saveParkedPinRequiresGpsFixAndSurfacesPersistenceFailures() {
        val bridgeCls = runCatching { Class.forName("tools.hulauncher.LacettiRootBridge") }.getOrNull()
        assertNotNull("tools.hulauncher.LacettiRootBridge must exist", bridgeCls)
        val saveFn = findDeclaredMethod(bridgeCls!!, "executeSaveParkedPinNow", 4)
        assertNotNull("LacettiRootBridge.executeSaveParkedPinNow must exist", saveFn)
        val inst = bridgeCls.getDeclaredField("INSTANCE").get(null)

        withTempDir("l3c2-bug090-ok") { dir ->
            val store = TripHistoryStore(dir, asyncScope = null)
            val notices = mutableListOf<Pair<String, Boolean>>()

            // 1. Default Kemerovo coordinates with hasFix=false MUST be rejected with error notice
            val noFixOk = saveFn!!.invoke(
                inst,
                TelemetryState(lat = 55.354968, lon = 86.087314, hasFix = false),
                1_700_000_000_000L,
                { lat: Double, lon: Double, ts: Long, onFail: () -> Unit ->
                    store.recordParkedPin(lat, lon, ts, onPersistFailed = onFail)
                },
                { msg: String, isErr: Boolean -> notices.add(msg to isErr); Unit }
            ) as Boolean
            assertFalse("Must refuse parked pin when telemetry.hasFix == false", noFixOk)
            assertNull("Must not persist fallback coords when hasFix == false", store.history.value.parkedPin)
            assertTrue("Must emit error notice when hasFix == false", notices.any { it.second })

            // 2. Valid fresh GPS fix succeeds and emits non-error confirmation
            notices.clear()
            val fixOk = saveFn.invoke(
                inst,
                TelemetryState(lat = 55.3612, lon = 86.0891, hasFix = true),
                1_700_000_050_000L,
                { lat: Double, lon: Double, ts: Long, onFail: () -> Unit ->
                    store.recordParkedPin(lat, lon, ts, onPersistFailed = onFail)
                },
                { msg: String, isErr: Boolean -> notices.add(msg to isErr); Unit }
            ) as Boolean
            assertTrue("Valid GPS fix must persist parked pin", fixOk)
            assertNotNull(store.history.value.parkedPin)
            assertTrue("Must post success notice", notices.any { !it.second && it.first.contains("сохранена", ignoreCase = true) })
            store.close()
        }

        // 3. Persistence failure (obstructed trip_history.json directory) must surface error notice
        withTempDir("l3c2-bug090-fail") { dir ->
            File(dir, TripHistoryStore.HISTORY_FILENAME).mkdirs()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val asyncStore = TripHistoryStore(dir, asyncScope = scope)
            try {
                assertTrue(asyncStore.awaitPendingIoForTest(3_000L))
                val notices = mutableListOf<Pair<String, Boolean>>()
                saveFn!!.invoke(
                    inst,
                    TelemetryState(lat = 55.3612, lon = 86.0891, hasFix = true),
                    1_700_000_090_000L,
                    { lat: Double, lon: Double, ts: Long, onFail: () -> Unit ->
                        asyncStore.recordParkedPin(lat, lon, ts, onPersistFailed = onFail)
                    },
                    { msg: String, isErr: Boolean -> notices.add(msg to isErr); Unit }
                )
                assertTrue(asyncStore.awaitPendingIoForTest(3_000L))
                assertTrue("Async persistence failure must surface error notice (got $notices)", notices.any { it.second })
            } finally {
                asyncStore.close()
                scope.cancel()
            }
        }
    }

    // =========================================================================
    // 5. HW-001: Exhaustive Drive-Lock matrix (blocked setup vs permitted driving controls)
    // =========================================================================

    @Test
    fun hw001_comprehensiveDriveLockMatrixBlocksSetupAndPreservesGlanceableControls() {
        val blockedSystemActions = listOf(
            SystemTabAction.MarkMaintenanceDone(MaintenanceItemKind.OIL),
            SystemTabAction.RestoreMaintenanceConfig(MaintenanceConfig()),
            SystemTabAction.OpenNotifAccess,
            SystemTabAction.OpenSettings,
            SystemTabAction.OpenWriteSettingsPermission,
            SystemTabAction.RequestObdBluetoothPermission,
            SystemTabAction.SelectAutoLaunch(AutoLaunchTarget.YANDEX_MAPS),
            SystemTabAction.RescanExternalMaps,
            SystemTabAction.SetVehicleName("Lacetti"),
            SystemTabAction.SetExactOdometerKm(120_000.0),
            SystemTabAction.AdjustOdometerKm(100.0),
            SystemTabAction.SetMaintenanceDoneKm(MaintenanceItemKind.OIL, 1_000.0),
            SystemTabAction.AdjustServiceDoneKm(500.0),
            SystemTabAction.SetMaintenanceIntervalKm(MaintenanceItemKind.OIL, 7_500),
            SystemTabAction.SetServiceIntervalHours(250),
            SystemTabAction.SetOsagoExpiryEpochDay(20_500L),
            SystemTabAction.SetRadioCustomLabel(1023, "Рок"),
            SystemTabAction.OpenTier2Sheet(Tier2SheetKind.HEALTH_DIAGNOSTICS),
            SystemTabAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL)
        )
        for (sysAct in blockedSystemActions) {
            assertTrue(
                "SystemTabAction.$sysAct MUST be blocked while driving",
                DriveLockPolicy.isCustomizerActionBlocked(CustomizerAction.System(sysAct), driveLockActive = true)
            )
            assertFalse(
                "SystemTabAction.$sysAct MUST be allowed when parked",
                DriveLockPolicy.isCustomizerActionBlocked(CustomizerAction.System(sysAct), driveLockActive = false)
            )
        }

        // Glanceable / driving-safe controls MUST stay permitted while driving
        val permittedSystemActions = listOf(
            SystemTabAction.UpdateSafetyAlerts(SafetyAlertsConfig(hideEditControlsWhileDriving = false)),
            SystemTabAction.OpenTier2Sheet(Tier2SheetKind.WEATHER_FORECAST),
            SystemTabAction.OpenTier2Sheet(Tier2SheetKind.AUDIO_AND_APPS),
            SystemTabAction.OpenTier2Sheet(Tier2SheetKind.TRIP_HISTORY)
        )
        for (sysAct in permittedSystemActions) {
            assertFalse(
                "Glanceable SystemTabAction.$sysAct MUST remain allowed while driving",
                DriveLockPolicy.isCustomizerActionBlocked(CustomizerAction.System(sysAct), driveLockActive = true)
            )
        }

        // Dashboard actions: MarkOilChanged, UndoMarkOilChanged, setup Tier-2 sheets blocked; weather/audio/trip allowed
        assertTrue(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.MarkOilChanged, driveLockActive = true))
        assertTrue(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.UndoMarkOilChanged(MaintenanceConfig()), driveLockActive = true))
        assertTrue(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.OpenTier2Sheet(Tier2SheetKind.HEALTH_DIAGNOSTICS), driveLockActive = true))
        assertTrue(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL), driveLockActive = true))
        assertFalse(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.OpenTier2Sheet(Tier2SheetKind.WEATHER_FORECAST), driveLockActive = true))
        assertFalse(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.OpenTier2Sheet(Tier2SheetKind.AUDIO_AND_APPS), driveLockActive = true))
        assertFalse(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.OpenTier2Sheet(Tier2SheetKind.TRIP_HISTORY), driveLockActive = true))
        assertFalse(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.ToggleDayNight, driveLockActive = true))

        // Tier-2 sheet auto-close & action policy
        val sheetBlockedFn = findDeclaredMethod(DriveLockPolicy::class.java, "isTier2SheetBlockedWhileDriving", 2)
        assertNotNull("DriveLockPolicy.isTier2SheetBlockedWhileDriving must exist", sheetBlockedFn)
        assertEquals(true, sheetBlockedFn!!.invoke(DriveLockPolicy, Tier2SheetKind.HEALTH_DIAGNOSTICS, true))
        assertEquals(true, sheetBlockedFn.invoke(DriveLockPolicy, Tier2SheetKind.OBD_DTC_FUEL, true))
        assertEquals(false, sheetBlockedFn.invoke(DriveLockPolicy, Tier2SheetKind.WEATHER_FORECAST, true))
        assertEquals(false, sheetBlockedFn.invoke(DriveLockPolicy, Tier2SheetKind.AUDIO_AND_APPS, true))
        assertEquals(false, sheetBlockedFn.invoke(DriveLockPolicy, Tier2SheetKind.TRIP_HISTORY, true))

        val actionEnumCls = runCatching { Class.forName("tools.hulauncher.Tier2DriveLockAction") }.getOrNull()
        assertNotNull("tools.hulauncher.Tier2DriveLockAction enum must exist", actionEnumCls)
        val tier2ActionFn = findDeclaredMethod(DriveLockPolicy::class.java, "isTier2ActionBlocked", 2)
        assertNotNull("DriveLockPolicy.isTier2ActionBlocked must exist", tier2ActionFn)

        val enumByName = actionEnumCls!!.enumConstants.associateBy { (it as Enum<*>).name }
        val expectedBlockedTier2 = listOf(
            "SET_COLD_BOOT_CAP", "UPDATE_PREFERRED_APPS", "RESCAN_EXTERNAL_MAPS", "EXPORT_SUPPORT_REPORT",
            "REQUEST_DTC_SCAN", "OPEN_CAR_SCANNER_FROM_SHEET", "UPDATE_FUEL_CALIBRATION",
            "ADD_FILLUP", "CLEAR_FILLUPS", "SAVE_PARKED_PIN", "CLEAR_PARKED_PIN", "CLEAR_TRIPS", "EXPORT_TRIPS_CSV"
        )
        for (name in expectedBlockedTier2) {
            val constant = enumByName[name]
            assertNotNull("Missing Tier2DriveLockAction.$name", constant)
            assertEquals("Tier2 $name must be blocked while driving", true, tier2ActionFn!!.invoke(DriveLockPolicy, constant, true))
            assertEquals("Tier2 $name must be allowed when parked", false, tier2ActionFn.invoke(DriveLockPolicy, constant, false))
        }
        for (safeName in listOf("TOGGLE_AUDIO_MUTE", "STEP_AUDIO_VOLUME", "REFRESH_WEATHER", "ROUTE_TO_PARKED_PIN", "OPEN_PARKED_IN_NAV")) {
            val constant = enumByName[safeName]
            assertNotNull("Missing safe Tier2DriveLockAction.$safeName", constant)
            assertEquals("Safe Tier2 $safeName must remain allowed while driving", false, tier2ActionFn!!.invoke(DriveLockPolicy, constant, true))
        }

        // UI sheets enforce matching Drive-Lock & hold-to-confirm on ParkedPin clear
        val tripSheetSrc = stripComments(readMainFile("ui/sheets/TripHistorySheet.kt"))
        assertTrue(
            "TripHistorySheet ParkedPinCard must guard Clear with destructiveHoldClickable & driveLockActive",
            tripSheetSrc.contains("destructiveHoldClickable") && tripSheetSrc.indexOf("ParkedPinCard(") > 0 &&
                tripSheetSrc.substring(tripSheetSrc.indexOf("private fun ParkedPinCard(")).contains("destructiveHoldClickable")
        )
        val audioSheetSrc = stripComments(readMainFile("ui/sheets/PreferredAppsAndAudioSheet.kt"))
        assertTrue("PreferredAppsAndAudioSheet must accept driveLockActive", audioSheetSrc.contains("driveLockActive: Boolean"))
        val diagSheetSrc = stripComments(readMainFile("ui/sheets/HealthDiagnosticsSheet.kt"))
        assertTrue("HealthDiagnosticsSheet must accept driveLockActive", diagSheetSrc.contains("driveLockActive: Boolean"))
    }

    // =========================================================================
    // 6. ARCH-003: Break LacettiRoot <-> LacettiRootOverlays coupling & field-leaks
    // =========================================================================

    @Test
    fun arch003_rootOverlaysDecoupledFromLacettiAppAndLacettiRootViaTypedBridge() {
        val overlaysSrc = stripComments(readMainFile("LacettiRootOverlays.kt"))
        assertFalse("LacettiRootOverlays must NOT depend directly on LacettiApp", Regex("\\bLacettiApp\\b").containsMatchIn(overlaysSrc))
        assertFalse("LacettiRootOverlays must NOT depend on LacettiRoot", Regex("\\bLacettiRoot\\b").containsMatchIn(overlaysSrc))
        for (leaked in listOf("app.telemetryHub", "app.navMediaHub", "app.tileRepository", "app.appCatalog", "app.cockpit")) {
            assertFalse("LacettiRootOverlays must not leak $leaked", overlaysSrc.contains(leaked))
        }

        // Behavioral check: RootOverlayHandle interface exists and can be implemented in pure JVM without Android Context
        val handleCls = runCatching { Class.forName("tools.hulauncher.RootOverlayHandle") }.getOrNull()
        assertNotNull("tools.hulauncher.RootOverlayHandle typed bridge interface must exist", handleCls)
        assertTrue("RootOverlayHandle must be an interface", handleCls!!.isInterface)
    }

    // =========================================================================
    // 7. UX-006: Modal occlusion applies to ALL lower overlay layers
    // =========================================================================

    @Test
    fun ux006_modalOcclusionCoversAllBackgroundOverlayLayers() {
        val layerCls = runCatching { Class.forName("tools.hulauncher.RootOverlayLayer") }.getOrNull()
        val visCls = runCatching { Class.forName("tools.hulauncher.RootOverlayVisibility") }.getOrNull()
        val bridgeCls = runCatching { Class.forName("tools.hulauncher.LacettiRootBridge") }.getOrNull()
        assertNotNull("RootOverlayLayer must exist", layerCls)
        assertNotNull("RootOverlayVisibility must exist", visCls)
        assertNotNull("LacettiRootBridge must exist", bridgeCls)

        val inst = bridgeCls!!.getDeclaredField("INSTANCE").get(null)
        val occludedFn = findDeclaredMethod(bridgeCls, "isLayerOccluded", 2)
        assertNotNull("LacettiRootBridge.isLayerOccluded(layer, visibility) must exist", occludedFn)

        val layers = layerCls!!.enumConstants.associateBy { (it as Enum<*>).name }
        val visCtor = visCls!!.getDeclaredConstructor(
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType
        )
        // Customizer + WidgetPicker open simultaneously -> Customizer MUST be occluded!
        val custPlusPicker = visCtor.newInstance(false, false, true, false, false, true, false)
        assertEquals(true, occludedFn!!.invoke(inst, layers["DASHBOARD"], custPlusPicker))
        assertEquals(true, occludedFn.invoke(inst, layers["CUSTOMIZER"], custPlusPicker))
        assertEquals(false, occludedFn.invoke(inst, layers["WIDGET_PICKER"], custPlusPicker))

        // Customizer + Tier2 sheet open -> Customizer occluded, Tier2 active
        val custPlusTier2 = visCtor.newInstance(false, false, true, false, false, false, true)
        assertEquals(true, occludedFn.invoke(inst, layers["CUSTOMIZER"], custPlusTier2))
        assertEquals(false, occludedFn.invoke(inst, layers["TIER2_SHEET"], custPlusTier2))

        // All closed -> Dashboard NOT occluded
        val allClosed = visCtor.newInstance(false, false, false, false, false, false, false)
        assertEquals(false, occludedFn.invoke(inst, layers["DASHBOARD"], allClosed))

        val rootSrc = stripComments(readMainFile("LacettiRoot.kt"))
        assertTrue("LacettiRoot must apply isLayerOccluded across modal overlay layers", rootSrc.contains("isLayerOccluded"))
    }

    // =========================================================================
    // 8. FEAT-001: Preferred Navigator & Media Ecosystem Parity
    // =========================================================================

    @Test
    fun feat001_preferredNavigatorAutostartMediaChipAndFallbackParity() {
        // 1. autostartPackage precedence over AutoLaunchTarget in ColdBootAutoLaunchCoordinator
        val peekReqFn = findDeclaredMethod(ColdBootAutoLaunchCoordinator::class.java, "peekRequest", 2)
        val consumeReqFn = findDeclaredMethod(ColdBootAutoLaunchCoordinator::class.java, "consumeRequestIfReady", 4)
        assertNotNull("ColdBootAutoLaunchCoordinator.peekRequest(legacyTarget, autostartPackage) must exist", peekReqFn)
        assertNotNull("ColdBootAutoLaunchCoordinator.consumeRequestIfReady must exist", consumeReqFn)

        val coord1 = ColdBootAutoLaunchCoordinator()
        val pkgReq = consumeReqFn!!.invoke(coord1, AutoLaunchTarget.NONE, "app.organicmaps", true, false)
        assertNotNull("autostartPackage must override AutoLaunchTarget.NONE", pkgReq)
        assertTrue(pkgReq!!.javaClass.simpleName == "Package")
        assertEquals("app.organicmaps", pkgReq.javaClass.getMethod("getPackageName").invoke(pkgReq))
        assertNull("ColdBootAutoLaunchCoordinator must consume at most once", consumeReqFn.invoke(coord1, AutoLaunchTarget.NONE, "app.organicmaps", true, false))

        // Invalid autostartPackage falls back cleanly to legacy AutoLaunchTarget
        val coord2 = ColdBootAutoLaunchCoordinator()
        val legacyReq = consumeReqFn.invoke(coord2, AutoLaunchTarget.YANDEX_MAPS, "bad pkg!!", true, false)
        assertNotNull("Legacy AutoLaunchTarget must remain 100% backward compatible", legacyReq)
        assertEquals(QuickApp.YANDEX_MAPS, legacyReq!!.javaClass.getMethod("getQuickApp").invoke(legacyReq))

        // 2. All 8 verified navigators in VERIFIED_NAV_APPS + NAV_PACKAGES + QuickApp.YANDEX_MAPS.candidates
        val expectedNavPkgs = listOf(
            "ru.yandex.yandexmaps", "ru.yandex.yandexnavi", "ru.dublgis.dgismobile",
            "net.osmand.plus", "net.osmand", "app.organicmaps", "app.comaps", "com.generalmagic.magicearth"
        )
        val navIds = PreferredAppBindings.VERIFIED_NAV_APPS.map { it.packageName }
        for (pkg in expectedNavPkgs) {
            assertTrue("VERIFIED_NAV_APPS missing $pkg", pkg in navIds)
            assertTrue("YandexNavParser.NAV_PACKAGES missing $pkg", pkg in YandexNavParser.NAV_PACKAGES)
            assertTrue("QuickApp.YANDEX_MAPS.candidates missing $pkg", pkg in QuickApp.YANDEX_MAPS.candidates)
            val parsed = YandexNavParser.parse(pkg, "300 m • Turn right", "Main St", "10 min")
            assertTrue("TBT HUD parser must accept maneuvers from $pkg", parsed is NavParseResult.Maneuver)
        }

        // 3. RFC 5870 geo: URI + explicit package pinning in orderRouteLaunchTargets & resolveYandexViewTarget
        val buildGeoFn = findDeclaredMethod(PreferredAppBindings::class.java, "buildGeoRouteUri", 3)
        val orderTargetsFn = findDeclaredMethod(PreferredAppBindings::class.java, "orderRouteLaunchTargets", 5)
        val resolveTarget2Fn = findDeclaredMethod(LacettiApp.Companion::class.java, "resolveYandexViewTarget", 2)
        assertNotNull("PreferredAppBindings.buildGeoRouteUri must exist", buildGeoFn)
        assertNotNull("PreferredAppBindings.orderRouteLaunchTargets must exist", orderTargetsFn)
        assertNotNull("LacettiApp.resolveYandexViewTarget(uri, explicitPkg) must exist", resolveTarget2Fn)

        val geoUri = buildGeoFn!!.invoke(PreferredAppBindings, 55.354968, 86.087314, "Дом") as String
        assertTrue("Must emit RFC 5870 geo: URI with q=lat,lon(label), got: $geoUri", geoUri.startsWith("geo:55.354968,86.087314?q=55.354968,86.087314("))

        @Suppress("UNCHECKED_CAST")
        val organicTargets = orderTargetsFn!!.invoke(
            PreferredAppBindings, "app.organicmaps",
            "yandexmaps://maps.yandex.ru/?rtext=~55.35,86.08&rtt=auto",
            "yandexnavi://build_route_on_map?lat_to=55.35&lon_to=86.08",
            "dgis://2gis.ru/routeSearch/rsType/car/to/86.08,55.35",
            geoUri
        ) as List<Any>
        assertEquals(4, organicTargets.size)
        val firstTarget = organicTargets.first()
        assertEquals(geoUri, firstTarget.javaClass.getMethod("getUri").invoke(firstTarget))
        assertEquals("app.organicmaps", firstTarget.javaClass.getMethod("getExplicitPackage").invoke(firstTarget))

        // resolveYandexViewTarget pins verified geo navigator when explicitPkg provided, rejects bare/untrusted geo:
        assertEquals(geoUri to "app.organicmaps", resolveTarget2Fn!!.invoke(LacettiApp.Companion, geoUri, "app.organicmaps"))
        assertEquals(geoUri to "net.osmand.plus", resolveTarget2Fn.invoke(LacettiApp.Companion, geoUri, "net.osmand.plus"))
        assertEquals(geoUri to "app.comaps", resolveTarget2Fn.invoke(LacettiApp.Companion, geoUri, "app.comaps"))
        assertEquals(geoUri to "com.generalmagic.magicearth", resolveTarget2Fn.invoke(LacettiApp.Companion, geoUri, "com.generalmagic.magicearth"))
        assertNull("Bare geo: without explicit package must remain rejected", LacettiApp.resolveYandexViewTarget(geoUri))
        assertNull("Untrusted explicit package for geo: must be rejected", resolveTarget2Fn.invoke(LacettiApp.Companion, geoUri, "com.evil.spoof"))

        // 4. Short nav chip label + MediaNotificationListener verified audio fallback + BigMediaCard dynamic chip
        val navShortFn = findDeclaredMethod(PreferredAppBindings::class.java, "resolveNavChipShortLabelRu", 1)
        assertNotNull("PreferredAppBindings.resolveNavChipShortLabelRu must exist", navShortFn)
        assertEquals("Я.Карты", navShortFn!!.invoke(PreferredAppBindings, null))
        assertEquals("2ГИС", navShortFn.invoke(PreferredAppBindings, "ru.dublgis.dgismobile"))
        assertEquals("OsmAnd+", navShortFn.invoke(PreferredAppBindings, "net.osmand.plus"))
        assertEquals("CoMaps", navShortFn.invoke(PreferredAppBindings, "app.comaps"))

        val fallbackAudioFn = findDeclaredMethod(MediaNotificationListener.Companion::class.java, "isFallbackAudioPackage", 1)
        assertNotNull("MediaNotificationListener.isFallbackAudioPackage must exist", fallbackAudioFn)
        for (audio in PreferredAppBindings.VERIFIED_AUDIO_APPS) {
            assertEquals("Fallback filter must accept ${audio.packageName}", true, fallbackAudioFn!!.invoke(MediaNotificationListener.Companion, audio.packageName))
        }
        assertEquals(false, fallbackAudioFn!!.invoke(MediaNotificationListener.Companion, "com.random.spam"))

        // BigMediaCard dynamic source chip & FM toggle wiring
        val mediaSrc = stripComments(readMainFile("ui/components/MediaAndRadioCards.kt"))
        assertTrue("BigMediaCard must bind PreferredAppBindings.resolveDisplayLabelRu", mediaSrc.contains("PreferredAppBindings"))
        assertTrue("BigMediaCard must expose FM toggle chip", mediaSrc.contains("\"FM\"") && mediaSrc.contains("onToggleFm"))
        val audioSheetSrc = stripComments(readMainFile("ui/sheets/PreferredAppsAndAudioSheet.kt"))
        assertTrue("PreferredAppsAndAudioSheet must expose Autostart selector", audioSheetSrc.contains("Автостарт при запуске ГУ"))

        // Negative criterion: ZERO https:// ACTION_VIEW intent-filters in AndroidManifest.xml
        val manifest = readManifest()
        assertFalse("Manifest must NEVER register https:// ACTION_VIEW intent-filter", manifest.contains("android:scheme=\"https\""))
    }

    // =========================================================================
    // 9. FEAT-003: 4h Trip A Auto-Archive + Dedupe + Period Summary + Formula-Safe Atomic CSV
    // =========================================================================

    @Test
    fun feat003_autoArchiveDedupePeriodSummaryAndFormulaSafeAtomicCsvExport() {
        withTempDir("l3c2-feat003") { dir ->
            val store = TripHistoryStore(dir, asyncScope = null)
            val archived = mutableListOf<PersistedTripState>()

            // 1. TelemetryHub constructor/callback fires on >=4h cold-boot restore auto-reset
            val hubCtor = TelemetryHub::class.java.declaredConstructors.firstOrNull { it.parameterCount == 13 }
            assertNotNull("TelemetryHub must accept onTripAAutoReset callback (13-arg primary constructor)", hubCtor)
            val oldEpoch = 1_700_000_000_000L
            val after5h = oldEpoch + 5L * 3_600_000L
            val coldTripA = PersistedTripState(distanceKm = 14.8, elapsedMs = 1_200_000L, movingMs = 1_000_000L, maxSpeedKmh = 82.0, lastUpdateEpochMs = oldEpoch)
            val hub = hubCtor!!.newInstance(
                55.354968, 86.087314, 0.0, 0L,
                { _: Double, _: Double -> Unit },
                { _: Double, _: Long -> Unit },
                { null },
                coldTripA,
                PersistedTripState(),
                TripLegId.TRIP_A,
                null,
                { after5h },
                { expired: PersistedTripState ->
                    archived.add(expired)
                    val recordIdem = findDeclaredMethod(TripHistoryStore::class.java, "recordCompletedTripReturningId", 8)!!
                    val startMs = findDeclaredMethod(TripHistoryLedger::class.java, "computeSafeStartedAtEpochMs", 2)!!
                        .invoke(TripHistoryLedger, expired.lastUpdateEpochMs, expired.elapsedMs) as Long
                    recordIdem.invoke(store, startMs, expired.lastUpdateEpochMs, expired.distanceKm, expired.elapsedMs / 1_000L, expired.maxSpeedKmh, 8.5, "Авто (4ч)", true)
                    Unit
                }
            ) as TelemetryHub

            assertEquals("Cold-boot >=4h Trip A auto-reset must invoke onTripAAutoReset once", 1, archived.size)
            assertEquals(1, store.history.value.trips.size)
            assertEquals(14.8, store.history.value.trips.first().distanceKm, 0.05)

            // Idempotent deduplication by endedAtEpochMs: replaying same endedAtEpochMs MUST NOT duplicate
            val recordIdem = findDeclaredMethod(TripHistoryStore::class.java, "recordCompletedTripReturningId", 8)!!
            val dupResult = recordIdem.invoke(store, oldEpoch - 1_200_000L, oldEpoch, 14.8, 1_200L, 82.0, 8.5, "Авто (4ч)", true)
            assertNull("Idempotent duplicate endedAtEpochMs must return null", dupResult)
            assertEquals("Idempotent dedupe must keep trip count at 1", 1, store.history.value.trips.size)

            // Sub-threshold noise leg (<0.2 km or <30 s) must NOT be archived
            val noiseResult = recordIdem.invoke(store, after5h - 10_000L, after5h, 0.05, 10L, 12.0, null, "Авто (4ч)", true)
            assertNull("Sub-threshold noise leg must not archive", noiseResult)
            assertEquals(1, store.history.value.trips.size)

            // Live >=4h gap in onLocationUpdate also triggers auto-archive
            hub.onLocationUpdate(55.3550, 86.0870, 15f, true, 90f, true, 5f, 10_000L, after5h)
            hub.onLocationUpdate(55.3650, 86.0870, 15f, true, 90f, true, 5f, 70_000L, after5h + 60_000L)
            hub.onLocationUpdate(55.3660, 86.0870, 10f, true, 90f, true, 5f, 70_000L + 4L * 3_600_000L + 10_000L, after5h + 4L * 3_600_000L + 70_000L)
            assertEquals("Live >=4h gap must archive completed Trip A leg", 2, archived.size)
            assertEquals("Both qualifying auto-reset Trip A legs must be archived", 2, store.history.value.trips.size)

            // 2. Pure-JVM 4-metric Period Summary
            val summaryFn = findDeclaredMethod(TripHistoryLedger::class.java, "computePeriodSummary", 2)
            assertNotNull("TripHistoryLedger.computePeriodSummary(trips, fallbackFuel) must exist", summaryFn)
            val entries = listOf(
                TripHistoryEntry(1L, 1_000L, 1_801_000L, 30.0, 1_800L, 60.0, 90.0, 8.0, "Работа"),
                TripHistoryEntry(2L, 2_000_000L, 5_600_000L, 90.0, 3_600L, 90.0, 110.0, 10.0, "Дача")
            )
            val summary = summaryFn!!.invoke(TripHistoryLedger, entries, null)!!
            assertEquals(120.0, summary.javaClass.getMethod("getTotalDistanceKm").invoke(summary) as Double, 0.01)
            assertEquals(5_400L, summary.javaClass.getMethod("getTotalDurationSec").invoke(summary) as Long)
            assertEquals(80.0, summary.javaClass.getMethod("getWeightedAvgSpeedKmh").invoke(summary) as Double, 0.01)
            // Est fuel: 30*8/100 + 90*10/100 = 2.4 + 9.0 = 11.4 L
            assertEquals(11.4, summary.javaClass.getMethod("getEstimatedFuelLiters").invoke(summary) as Double, 0.01)

            // 3. RFC-4180 UTF-8 (no BOM) formula-safe CSV export + <=64 KiB cap
            val csvFn = findDeclaredMethod(TripHistoryLedger::class.java, "encodeTripsAndFillupsCsv", 3)
            assertNotNull("TripHistoryLedger.encodeTripsAndFillupsCsv must exist", csvFn)
            val hostileTrips = listOf(
                TripHistoryEntry(1L, 1_000L, 61_000L, 10.0, 60L, 60.0, 70.0, 8.5, "=CMD|' /C calc'!A0"),
                TripHistoryEntry(2L, 2_000L, 62_000L, 12.0, 60L, 72.0, 80.0, null, "+1+1,quoted\"cell"),
                TripHistoryEntry(3L, 3_000L, 63_000L, 14.0, 60L, 84.0, 90.0, null, "-2+3"),
                TripHistoryEntry(4L, 4_000L, 64_000L, 16.0, 60L, 96.0, 100.0, null, "@SUM(A1:A5)"),
                TripHistoryEntry(5L, 5_000L, 65_000L, 18.0, 60L, 108.0, 110.0, null, "\t=HYPERLINK(\"x\")"),
                TripHistoryEntry(6L, 6_000L, 66_000L, 20.0, 60L, 120.0, 125.0, null, "\r=1+1")
            )
            val fillups = listOf(FuelFillupRecord(1_700_000_000_000L, 120_000.0, 42.5, 8.2))
            val csv = csvFn!!.invoke(TripHistoryLedger, hostileTrips, fillups, 64 * 1024) as String
            assertFalse("CSV MUST NOT start with UTF-8 BOM", csv.startsWith("\uFEFF"))
            assertTrue("CSV must include TRIP and FILLUP rows", csv.contains("TRIP,") && csv.contains("FILLUP,"))
            val dataLines = csv.lines().drop(1).filter { it.isNotBlank() }
            for (line in dataLines) {
                val lastField = line.substringAfterLast(',')
                val unquoted = lastField.removePrefix("\"").removeSuffix("\"")
                assertFalse("Formula injection must be neutralized in cell: $lastField", unquoted.startsWith("=") || unquoted.startsWith("+") || unquoted.startsWith("-") || unquoted.startsWith("@"))
            }
            assertTrue("Formula cells must be neutralized with leading single quote", csv.contains("'=CMD"))
            assertTrue("RFC-4180 quote doubling must be applied", csv.contains("\"\""))

            // Size cap enforcement (<= 64 KiB, and small cap test)
            val smallCapCsv = csvFn.invoke(TripHistoryLedger, hostileTrips, fillups, 256) as String
            assertTrue("CSV must respect byte cap", smallCapCsv.toByteArray(StandardCharsets.UTF_8).size <= 256)

            // 4. TripCsvExporter atomic NOFOLLOW write + internal fallback
            val exporterCls = runCatching { Class.forName("tools.hulauncher.persistence.TripCsvExporter") }.getOrNull()
            assertNotNull("tools.hulauncher.persistence.TripCsvExporter must exist", exporterCls)
            val primaryBlocked = File(dir, "blocked_primary").apply { mkdirs() }
            val primaryFile = File(primaryBlocked, "drivedeck-trips-fuel.csv").apply { mkdirs() } // obstruct with directory
            val fallbackFile = File(dir, "internal_diag/drivedeck-trips-fuel.csv")
            val exporter = exporterCls!!.getDeclaredConstructor(Function0::class.java).newInstance(
                { listOf(primaryFile to true, fallbackFile to false) }
            )
            val exportFn = findDeclaredMethod(exporterCls, "exportCsv", 2)!!
            val res = exportFn.invoke(exporter, hostileTrips, fillups)!!
            assertEquals(true, res.javaClass.getMethod("getSuccess").invoke(res))
            assertEquals(fallbackFile, res.javaClass.getMethod("getFile").invoke(res))
            assertTrue("Fallback CSV file must exist", fallbackFile.isFile)
            assertFalse("Written CSV must have no UTF-8 BOM", fallbackFile.readText(StandardCharsets.UTF_8).startsWith("\uFEFF"))
            store.close()
        }
    }
}
