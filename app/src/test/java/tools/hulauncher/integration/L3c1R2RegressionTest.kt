package tools.hulauncher.integration

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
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
import tools.hulauncher.CockpitPrefCommand
import tools.hulauncher.CockpitSessionFacade
import tools.hulauncher.CockpitTier2Command
import tools.hulauncher.LacettiApp
import tools.hulauncher.MainActivity
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.PrefsCommitCoordinator
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.persistence.AudioVolumeBackend
import tools.hulauncher.persistence.AudioVolumeController
import tools.hulauncher.persistence.BackupRotationManager
import tools.hulauncher.persistence.DriveDeckTier2Runtime
import tools.hulauncher.persistence.SupportReportExporter
import tools.hulauncher.persistence.TripHistoryStore
import java.io.File
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Remediation regression & concurrency TDD suite for Lane L3c1-r2:
 * - BUG-004: sticky OBD_DTC_FUEL demand preserved across onResume / BT permission grant / enable / backup sync.
 * - PERF-014: real PrefsStore zero-redundant-commit proof, MainActivity bounded flush helper, and blocked-worker concurrency test.
 * - L3c1-r1 nits: direct CockpitSessionFacade runtime coverage, CommitAppWidget(0) guard, C1 ISO control rejection, appCatalog.unregister() symmetry.
 */
class L3c1R2RegressionTest {

    private fun readMainSource(relPath: String): String {
        val candidates = listOf(
            File("app/src/main/java/tools/hulauncher/$relPath"),
            File("src/main/java/tools/hulauncher/$relPath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate main source $relPath from ${File(".").absolutePath}")
        return file.readText(StandardCharsets.UTF_8)
    }

    private fun createCountingSharedPrefs(commitCounter: AtomicInteger): Pair<SharedPreferences, ConcurrentHashMap<String, Any?>> {
        val store = ConcurrentHashMap<String, Any?>()
        lateinit var spProxy: SharedPreferences
        fun newEditor(): SharedPreferences.Editor {
            val pending = LinkedHashMap<String, Any?>()
            val removals = HashSet<String>()
            var clearAll = false
            return Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)
            ) { proxy, method, args ->
                when (method.name) {
                    "putString", "putInt", "putLong", "putFloat", "putBoolean" -> {
                        val k = args!![0] as String
                        pending[k] = args[1]
                        removals.remove(k)
                        proxy
                    }
                    "remove" -> {
                        val k = args!![0] as String
                        pending.remove(k)
                        removals.add(k)
                        proxy
                    }
                    "clear" -> {
                        clearAll = true
                        pending.clear()
                        removals.clear()
                        proxy
                    }
                    "commit", "apply" -> {
                        if (clearAll) store.clear()
                        for (r in removals) store.remove(r)
                        for ((k, v) in pending) {
                            if (v == null) store.remove(k) else store[k] = v
                        }
                        commitCounter.incrementAndGet()
                        if (method.name == "commit") true else Unit
                    }
                    else -> proxy
                }
            } as SharedPreferences.Editor
        }
        spProxy = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "contains" -> store.containsKey(args!![0] as String)
                "getString" -> (store[args!![0] as String] as? String) ?: (args[1] as? String)
                "getInt" -> (store[args!![0] as String] as? Int) ?: (args[1] as Int)
                "getLong" -> (store[args!![0] as String] as? Long) ?: (args[1] as Long)
                "getFloat" -> (store[args!![0] as String] as? Float) ?: (args[1] as Float)
                "getBoolean" -> (store[args!![0] as String] as? Boolean) ?: (args[1] as Boolean)
                "getAll" -> HashMap(store)
                "edit" -> newEditor()
                else -> null
            }
        } as SharedPreferences
        return spProxy to store
    }

    private fun createTestContext(sp: SharedPreferences, dir: File): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        override fun getFilesDir(): File = dir
    }

    @Test
    fun bug004_obdFuelEconomyDemandSurvivesResumePermissionGrantEnableAndBackupSync() {
        val coordCls = runCatching { Class.forName("tools.hulauncher.ObdPollingDemandCoordinator") }.getOrNull()
        assertNotNull("LacettiAppCoordinators must expose ObdPollingDemandCoordinator to retain OBD_DTC_FUEL demand across lifecycle syncs", coordCls)
        val coord = coordCls!!.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

        val setFuel = coordCls.declaredMethods.firstOrNull {
            it.name == "setFuelEconomySheetActive" && !it.isSynthetic && it.parameterCount == 1
        }
        val resolvePids = coordCls.declaredMethods.firstOrNull {
            it.name == "resolveRequestedPids" && !it.isSynthetic && it.parameterCount == 3
        }
        assertNotNull("ObdPollingDemandCoordinator.setFuelEconomySheetActive(Boolean) must exist", setFuel)
        assertNotNull("ObdPollingDemandCoordinator.resolveRequestedPids(prefs, nightHighway?, fuelEconomy?) must exist", resolvePids)
        setFuel!!.isAccessible = true
        resolvePids!!.isAccessible = true

        // Hide all OBD/Speedo/Trip widgets so ONLY OBD_DTC_FUEL sheet drives 010B/010F/010D demand
        val hiddenObdPrefs = LauncherPrefs(
            slotsBySkin = mapOf(
                LauncherPrefs().skin to LauncherPrefs().slotsForCurrentSkin().map {
                    if (it.type == WidgetType.OBD_GAUGES || it.type == WidgetType.SPEEDOMETER || it.type == WidgetType.TRIP_COMPUTER) {
                        it.copy(visible = false)
                    } else it
                }
            )
        )

        // Open OBD_DTC_FUEL sheet
        setFuel.invoke(coord, true)

        // 1) Simulate MainActivity.onResume() -> reconcileObdRuntime(includeNightHighway = false) with null fuel override
        @Suppress("UNCHECKED_CAST")
        val afterResume = resolvePids.invoke(coord, hiddenObdPrefs, false, null) as Set<ObdPid>
        assertTrue("onResume reconcile must preserve INTAKE_MAP (010B) while OBD_DTC_FUEL is open", ObdPid.INTAKE_MAP in afterResume)
        assertTrue("onResume reconcile must preserve INTAKE_TEMP (010F) while OBD_DTC_FUEL is open", ObdPid.INTAKE_TEMP in afterResume)
        assertTrue("onResume reconcile must preserve ENGINE_RPM (010C)", ObdPid.ENGINE_RPM in afterResume)
        assertTrue("onResume reconcile must preserve VEHICLE_SPEED (010D)", ObdPid.VEHICLE_SPEED in afterResume)

        // 2) Simulate API 31+ BLUETOOTH_CONNECT grant / setObdLiveEnabled(true) / backup import sync (null overrides)
        @Suppress("UNCHECKED_CAST")
        val afterBtGrant = resolvePids.invoke(coord, hiddenObdPrefs, true, null) as Set<ObdPid>
        assertTrue("BT permission grant must preserve INTAKE_MAP (010B)", ObdPid.INTAKE_MAP in afterBtGrant)
        assertTrue("BT permission grant must preserve INTAKE_TEMP (010F)", ObdPid.INTAKE_TEMP in afterBtGrant)

        @Suppress("UNCHECKED_CAST")
        val afterBackupSync = resolvePids.invoke(coord, hiddenObdPrefs, null, null) as Set<ObdPid>
        assertTrue("Backup sync must preserve INTAKE_MAP (010B)", ObdPid.INTAKE_MAP in afterBackupSync)
        assertTrue("Backup sync must preserve INTAKE_TEMP (010F)", ObdPid.INTAKE_TEMP in afterBackupSync)

        // 3) Closing OBD_DTC_FUEL sheet stops demanding 010B/010F
        setFuel.invoke(coord, false)
        @Suppress("UNCHECKED_CAST")
        val afterClose = resolvePids.invoke(coord, hiddenObdPrefs, false, null) as Set<ObdPid>
        assertFalse("Closing OBD_DTC_FUEL must release INTAKE_MAP (010B)", ObdPid.INTAKE_MAP in afterClose)
        assertFalse("Closing OBD_DTC_FUEL must release INTAKE_TEMP (010F)", ObdPid.INTAKE_TEMP in afterClose)

        // 4) Wiring check: LacettiApp exposes setFuelEconomySheetOpen & LacettiRoot includes resumeToken in OBD demand LaunchedEffect
        val setOpenMethod = LacettiApp::class.java.declaredMethods.firstOrNull {
            it.name == "setFuelEconomySheetOpen" && !it.isSynthetic && it.parameterCount == 1
        }
        assertNotNull("LacettiApp must expose setFuelEconomySheetOpen(Boolean)", setOpenMethod)
        val rootSrc = readMainSource("LacettiRoot.kt")
        assertTrue("LacettiRoot must call app.setFuelEconomySheetOpen(...)", rootSrc.contains("app.setFuelEconomySheetOpen("))
        assertTrue("LacettiRoot OBD demand LaunchedEffect must include resumeToken", rootSrc.contains("activeTier2Sheet, resumeToken"))
    }

    @Test
    fun perf014_pendingWidgetIdSkipsRedundantCommitsAndBoundsFlushUnderBlockedWorker() {
        val helper = MainActivity.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("persistPendingWidgetIdWithBoundedFlush") && !it.isSynthetic && it.parameterCount == 3
        }
        assertNotNull(
            "MainActivity.Companion must expose persistPendingWidgetIdWithBoundedFlush(widgetId, persistId, flushBounded)",
            helper
        )
        helper!!.isAccessible = true

        val dir = Files.createTempDirectory("l3c1_perf014_").toFile()
        try {
            val commitCount = AtomicInteger(0)
            val (sp, backingMap) = createCountingSharedPrefs(commitCount)
            val store = PrefsStore(createTestContext(sp, dir))
            assertTrue(store.flush(2_000L))
            val baselineCommits = commitCount.get()

            // 1) First valid widget ID (42): returns true and persists exactly 1 commit
            val flushTimeouts = mutableListOf<Long>()
            val res1 = helper.invoke(
                MainActivity.Companion,
                42,
                { id: Int -> store.setPendingAppWidgetId(id) },
                { ms: Long -> flushTimeouts.add(ms); store.flush(ms) }
            ) as Int
            assertEquals(42, res1)
            assertEquals("New valid pending widget ID must trigger exactly 1 bounded flush", 1, flushTimeouts.size)
            assertTrue(
                "Bounded flush timeout must be strictly short (1..500 ms), got ${flushTimeouts[0]}",
                flushTimeouts[0] in 1L..500L
            )
            assertEquals("Exactly 1 SharedPreferences commit expected for initial ID 42", baselineCommits + 1, commitCount.get())
            assertEquals(42, backingMap["pending_app_widget_id"])

            // 2) Re-setting unchanged widget ID (42): MUST return false and trigger ZERO commits & ZERO flushes!
            assertFalse("Unchanged widget ID 42 must return false", store.setPendingAppWidgetId(42))
            val res2 = helper.invoke(
                MainActivity.Companion,
                42,
                { id: Int -> store.setPendingAppWidgetId(id) },
                { ms: Long -> flushTimeouts.add(ms); store.flush(ms) }
            ) as Int
            assertEquals(42, res2)
            assertEquals("Unchanged widget ID must trigger ZERO redundant flushes", 1, flushTimeouts.size)
            assertEquals("Unchanged widget ID must trigger ZERO redundant commits", baselineCommits + 1, commitCount.get())

            // 3) Invalid ID (0 = INVALID_APPWIDGET_ID) and (-1): sanitize to -1 and NEVER trigger foreground flush!
            val res3 = helper.invoke(
                MainActivity.Companion,
                0,
                { id: Int -> store.setPendingAppWidgetId(id) },
                { ms: Long -> flushTimeouts.add(ms); store.flush(ms) }
            ) as Int
            assertEquals(-1, res3)
            assertEquals("Clearing pending widget ID to 0/-1 must NOT flush on Main Thread", 1, flushTimeouts.size)
            assertTrue(store.flush(2_000L))
            val commitsAfterClear = commitCount.get()
            // Repeating 0 / -1 when already -1 must be a strict no-op (returns false, 0 commits)
            assertFalse("Repeated INVALID_APPWIDGET_ID (0) when already -1 must return false", store.setPendingAppWidgetId(0))
            assertFalse("Repeated -1 when already -1 must return false", store.setPendingAppWidgetId(-1))
            assertTrue(store.flush(2_000L))
            assertEquals("Repeated invalid clears must trigger ZERO additional commits", commitsAfterClear, commitCount.get())

            // 4) Real JVM concurrency test: block PrefsCommitCoordinator worker thread and verify bounded return!
            val workerEntered = CountDownLatch(1)
            val releaseWorker = CountDownLatch(1)
            val flushResult = AtomicBoolean(true)
            val observedTimeout = AtomicLong(-1L)
            try {
                assertTrue(
                    PrefsCommitCoordinator.submit("PERF-014-test-blocker") {
                        workerEntered.countDown()
                        releaseWorker.await(5, TimeUnit.SECONDS)
                    }
                )
                assertTrue("Worker thread must enter blocking task", workerEntered.await(2, TimeUnit.SECONDS))

                val startNs = System.nanoTime()
                val resBlocked = helper.invoke(
                    MainActivity.Companion,
                    77,
                    { id: Int -> store.setPendingAppWidgetId(id) },
                    { ms: Long ->
                        observedTimeout.set(ms)
                        val ok = store.flush(ms)
                        flushResult.set(ok)
                        ok
                    }
                ) as Int
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

                assertEquals(77, resBlocked)
                assertFalse("Bounded flush must return false when commit worker is blocked", flushResult.get())
                assertTrue("Timeout must stay strictly bounded (1..500 ms), got ${observedTimeout.get()}", observedTimeout.get() in 1L..500L)
                assertTrue("Main-Thread wait must return bounded (< 1500 ms), took ${elapsedMs}ms", elapsedMs < 1_500L)
            } finally {
                releaseWorker.countDown()
            }
            // After worker unblocks, pending commit 77 drains cleanly
            assertTrue("Queued widget ID 77 must persist once worker unblocks", store.flush(2_000L))
            assertEquals(77, backingMap["pending_app_widget_id"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun l3c1Nits_cockpitFacadeCommandsWidgetZeroGuardC1ControlRejectionAndTerminateSymmetry() {
        // 1) SEC-008 C1 ISO control rejection (U+0080..U+009F) in dgis:// URI
        val c1Smuggle = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_VIEW,
            flags = 0,
            mimeType = null,
            dataScheme = "dgis",
            dataUriString = "dgis://2gis.ru/routeSearch/rsType/car/to/86.0873,55.3550?q=ok\u0080bad",
            textProvider = { null },
            subjectProvider = { null }
        )
        assertNull("C1 ISO control character U+0080 in dgis:// URI must be rejected", c1Smuggle)

        // 2) CONCURRENCY-030: appCatalog.unregister() runs inside unregisterReceivers before cancelScope/flushState
        val appSrc = readMainSource("LacettiApp.kt")
        val termIdx = appSrc.indexOf("executeTerminateSequence(")
        assertTrue(termIdx >= 0)
        val termBlock = appSrc.substring(termIdx, minOf(appSrc.length, termIdx + 700))
        val unregCatalogIdx = termBlock.indexOf("appCatalog.unregister()")
        val cancelScopeIdx = termBlock.indexOf("appScope.cancel()")
        assertTrue("onTerminate must call appCatalog.unregister() inside unregisterReceivers", unregCatalogIdx in 0 until cancelScopeIdx)

        // 3) Direct CockpitSessionFacade runtime coverage & BUG-088 CommitAppWidget(0) guard
        val dir = Files.createTempDirectory("l3c1_facade_").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val commits = AtomicInteger(0)
            val (sp, _) = createCountingSharedPrefs(commits)
            val store = PrefsStore(createTestContext(sp, dir))
            val volumeState = intArrayOf(8, 15)
            val audioCtrl = AudioVolumeController(
                backend = object : AudioVolumeBackend {
                    override fun getCurrentMusicVolume(): Int = volumeState[0]
                    override fun getMaxMusicVolume(): Int = volumeState[1]
                    override fun setMusicVolume(index: Int, showUi: Boolean) { volumeState[0] = index }
                },
                initialColdBootCapPct = 0
            )
            val tripStore = TripHistoryStore(dir, asyncScope = null)
            val tier2 = DriveDeckTier2Runtime(
                audioVolume = audioCtrl,
                tripHistory = tripStore,
                backupManager = BackupRotationManager(),
                supportExporter = SupportReportExporter { listOf(File(dir, "support.txt") to false) },
                scope = scope
            )
            val facade = CockpitSessionFacade(store, tier2)

            // Reject invalid widget ID 0 without mutating appWidgetId or forcing THIRD_PARTY_WIDGET visible
            assertEquals(-1, facade.applyPrefCommand(CockpitPrefCommand.CommitAppWidget(0)))
            assertEquals(-1, facade.prefsState.value.appWidgetId)
            assertFalse(facade.prefsState.value.slotsForCurrentSkin().any { it.type == WidgetType.THIRD_PARTY_WIDGET && it.visible })

            // Valid widget ID 55 commits cleanly and ClearAppWidget returns 55
            assertEquals(-1, facade.applyPrefCommand(CockpitPrefCommand.CommitAppWidget(55)))
            assertEquals(55, facade.prefsState.value.appWidgetId)
            assertEquals(55, facade.applyPrefCommand(CockpitPrefCommand.ClearAppWidget))
            assertEquals(-1, facade.prefsState.value.appWidgetId)

            // Skin & ColdBootVolumeCapPct syncs BOTH prefs and audioVolumeState atomically
            facade.applyPrefCommand(CockpitPrefCommand.SetSkin(LauncherSkin.NIGHT_DRIVE))
            assertEquals(LauncherSkin.NIGHT_DRIVE, facade.prefsState.value.skin)
            facade.applyPrefCommand(CockpitPrefCommand.SetColdBootVolumeCapPct(40))
            assertEquals(40, facade.prefsState.value.coldBootVolumeCapPct)
            assertEquals(40, facade.audioVolumeState.value.coldBootCapPct)

            // Tier-2 trip record & notice flow
            assertTrue(facade.applyTier2Command(CockpitTier2Command.RecordTrip(1_000L, 121_000L, 1.5, 120L, 60.0)))
            assertEquals(1, facade.tripHistoryState.value.trips.size)
            assertTrue(facade.applyTier2Command(CockpitTier2Command.PostNotice("Тест")))
            assertEquals("Тест", facade.notice.value?.messageRu)
            assertTrue(facade.applyTier2Command(CockpitTier2Command.ClearNotice))
            assertNull(facade.notice.value)

            tier2.close()
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
