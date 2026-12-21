package tools.hulauncher

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.ObdBluetoothPermissionPolicy
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.ui.components.ColorWheelInteractionState
import tools.hulauncher.ui.components.DestructiveHoldStateMachine
import tools.hulauncher.ui.components.DestructiveUndoController
import tools.hulauncher.ui.components.DestructiveUndoKind
import tools.hulauncher.ui.components.HoldTickOutcome
import tools.hulauncher.ui.components.SavedPlaceUndoSnapshot
import tools.hulauncher.ui.components.TripDisplay
import tools.hulauncher.ui.components.computeEditBarMetrics
import tools.hulauncher.ui.components.formatTripCell
import tools.hulauncher.ui.components.resolveGatedSliceDisplayValue
import tools.hulauncher.ui.components.resolveRadioMuteVisualSpec
import tools.hulauncher.ui.components.restoreSavedPlaceFromUndo
import tools.hulauncher.ui.map.MapInteractionState
import tools.hulauncher.ui.map.resolveMapAttributionLabel
import tools.hulauncher.ui.screens.DashboardAction
import tools.hulauncher.ui.screens.loadOpenSourceLicensesText
import tools.hulauncher.ui.screens.resolvePinPickerListState
import tools.hulauncher.ui.theme.buildLacettiPalette
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.withLock

/**
 * Phase 4.2B-R1 (`phase42b_int`) mechanical Red->Green TDD regression & integration suite
 * covering all 13 court-blocking SPEC IDs + 3 high-value nits with real JVM execution,
 * zero mocks, and zero Thread.sleep.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Phase42BIntR1Test {

    private val nightPalette = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
    private val dayPalette = buildLacettiPalette(false, true, 205f, TextTintMode.DEFAULT, 195f)

    private fun resolveAppDir(): File {
        val candidates = listOf(File("."), File("app"))
        return candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("Could not locate app module dir from cwd=${File("").absolutePath}")
    }

    private fun readMainFile(relPath: String): String =
        File(resolveAppDir(), "src/main/$relPath").readText(StandardCharsets.UTF_8)

    private fun stripComments(src: String): String =
        src.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .lines()
            .joinToString("\n") { line ->
                val idx = line.indexOf("//")
                if (idx >= 0 && !line.substring(0, idx).contains("http")) line.substring(0, idx) else line
            }

    private fun findMethod(cls: Class<*>, baseName: String, paramCount: Int? = null): Method? =
        cls.declaredMethods.firstOrNull { m ->
            val match = m.name == baseName ||
                (m.name.startsWith("$baseName$") && !m.name.endsWith("\$default")) ||
                (m.name.startsWith("$baseName-") && !m.name.endsWith("\$default"))
            match && (paramCount == null || m.parameterCount == paramCount)
        }?.apply { isAccessible = true }

    private fun readProp(target: Any, getterName: String): Any? {
        val m = target.javaClass.methods.firstOrNull {
            (it.name == getterName || it.name.startsWith("$getterName-")) && it.parameterCount == 0
        } ?: target.javaClass.declaredMethods.firstOrNull {
            (it.name == getterName || it.name.startsWith("$getterName$")) && it.parameterCount == 0
        } ?: error("Missing getter '$getterName' on ${target.javaClass.name}")
        m.isAccessible = true
        return m.invoke(target)
    }

    private class CountingSharedPreferences : SharedPreferences {
        private val lock = ReentrantLock()
        private val data = LinkedHashMap<String, Any?>()
        val commitCalls = AtomicInteger(0)
        val applyCalls = AtomicInteger(0)

        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(data) }
        override fun getString(key: String?, defValue: String?): String? =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? String ?: defValue) }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            lock.withLock {
                if (key == null || !data.containsKey(key)) defValues
                else (data[key] as? Set<String>)?.toMutableSet() ?: defValues
            }

        override fun getInt(key: String?, defValue: Int): Int =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? Int ?: defValue) }

        override fun getLong(key: String?, defValue: Long): Long =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? Long ?: defValue) }

        override fun getFloat(key: String?, defValue: Float): Float =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? Float ?: defValue) }

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? Boolean ?: defValue) }

        override fun contains(key: String?): Boolean = lock.withLock { key != null && data.containsKey(key) }
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) { removals.remove(key); updates[key] = value }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) { removals.remove(key); updates[key] = values?.toSet() }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) { removals.remove(key); updates[key] = value }
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) { removals.remove(key); updates[key] = value }
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) { removals.remove(key); updates[key] = value }
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) { removals.remove(key); updates[key] = value }
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) { updates.remove(key); removals.add(key) }
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true; updates.clear(); removals.clear()
            }

            private fun flushToMap() {
                lock.withLock {
                    if (clearAll) data.clear()
                    for (k in removals) data.remove(k)
                    for ((k, v) in updates) {
                        if (v == null) data.remove(k) else data[k] = v
                    }
                }
            }

            override fun commit(): Boolean {
                flushToMap()
                commitCalls.incrementAndGet()
                return true
            }

            override fun apply() {
                flushToMap()
                applyCalls.incrementAndGet()
            }
        }
    }

    private class TestPrefsContext(
        private val dir: File,
        private val sharedPrefs: SharedPreferences
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sharedPrefs
    }

    // =========================================================================
    // 1. HW-001: Drive-Lock completeness across Customizer, Keypad, Text, Pins
    // =========================================================================

    @Test
    fun hw001_driveLockBlocksTextKeypadPinToggleAndCustomizerCloseWhileMoving() {
        val policyCls = Class.forName("tools.hulauncher.DriveLockPolicy")
        val policyInst = policyCls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)

        val isPinBlocked = findMethod(policyCls, "isPinToggleBlocked", 1)
        assertNotNull("DriveLockPolicy.isPinToggleBlocked(Boolean) must exist", isPinBlocked)
        assertEquals(true, isPinBlocked!!.invoke(policyInst, true))
        assertEquals(false, isPinBlocked.invoke(policyInst, false))

        val isTextAllowed = findMethod(policyCls, "isTextOrKeypadInputAllowed", 1)
        assertNotNull("DriveLockPolicy.isTextOrKeypadInputAllowed(Boolean) must exist", isTextAllowed)
        assertEquals(false, isTextAllowed!!.invoke(policyInst, true))
        assertEquals(true, isTextAllowed.invoke(policyInst, false))

        val shouldCloseOnToggle = findMethod(policyCls, "shouldCloseCustomizerOnEditModeToggle", 2)
        assertNotNull("DriveLockPolicy.shouldCloseCustomizerOnEditModeToggle(Boolean, Boolean) must exist", shouldCloseOnToggle)
        assertEquals(
            "Customizer must NOT close when ToggleEditMode is blocked by Drive-Lock",
            false,
            shouldCloseOnToggle!!.invoke(policyInst, true, false)
        )
        assertEquals(
            "Customizer may close when exiting active editMode under Drive-Lock",
            true,
            shouldCloseOnToggle.invoke(policyInst, true, true)
        )
        assertEquals(
            "Customizer closes normally when parked",
            true,
            shouldCloseOnToggle.invoke(policyInst, false, false)
        )

        // End-to-end UI wiring verification across all 5 Drive-Lock surfaces
        val rootSrc = stripComments(readMainFile("java/tools/hulauncher/LacettiRoot.kt"))
        val custHostIdx = rootSrc.indexOf("private fun CustomizerHost(")
        assertTrue(custHostIdx >= 0)
        val custHostBody = rootSrc.substring(custHostIdx, rootSrc.indexOf("private fun AppDrawerHost("))
        assertTrue(
            "CustomizerHost must forward driveLockActive into CustomizerOverlay",
            custHostBody.contains("driveLockActive = driveLockActive")
        )
        assertTrue(
            "LacettiRoot onTogglePin must be guarded by Drive-Lock",
            rootSrc.contains("DriveLockPolicy.isPinToggleBlocked")
        )
        assertTrue(
            "LacettiRoot must forward driveLockActive into SavedPlacesOverlay",
            Regex("""SavedPlacesOverlay\([\s\S]{0,600}driveLockActive\s*=""").containsMatchIn(rootSrc)
        )

        val sheetSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/CustomizerSheet.kt"))
        assertTrue("CustomizerOverlay must accept driveLockActive parameter", sheetSrc.contains("driveLockActive: Boolean"))
        assertTrue(
            "CustomizerOverlay must auto-dismiss open NumericKeypadOverlay when driveLockActive flips true",
            sheetSrc.contains("LaunchedEffect(driveLockActive)") && sheetSrc.contains("activeKeypad = null")
        )
        assertTrue(
            "CustomizerOverlay must gate NumericKeypadOverlay rendering on !driveLockActive",
            sheetSrc.contains("keypadState != null && !driveLockActive")
        )
        assertTrue(
            "CustomizerOverlay must not close Customizer when ToggleEditMode is blocked by Drive-Lock",
            sheetSrc.contains("if (!driveLockActive || editMode) onClose()")
        )

        val sysCardsSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/CustomizerSystemCards.kt"))
        assertTrue(
            "VehicleNameSettingsCard BasicTextField must disable/lock input while driveLockActive",
            sysCardsSrc.contains("driveLockActive: Boolean") &&
                sysCardsSrc.contains("enabled = !driveLockActive") &&
                sysCardsSrc.contains("readOnly = driveLockActive")
        )

        val placesSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/SavedPlacesOverlay.kt"))
        assertTrue(
            "SavedPlacesOverlay BasicTextField must disable/lock input while driveLockActive",
            placesSrc.contains("driveLockActive: Boolean") &&
                placesSrc.contains("enabled = !driveLockActive") &&
                placesSrc.contains("readOnly = driveLockActive")
        )
    }

    // =========================================================================
    // 2. BUG-030: OBD permission-denied cue + atomic non-sticky prompt token
    // =========================================================================

    @Test
    fun bug030_obdPermissionCueDeniedStateAndAtomicNonStickyPromptCoordinator() {
        // 1) Atomic non-sticky ObdPermissionPromptCoordinator
        val coordCls = runCatching { Class.forName("tools.hulauncher.ObdPermissionPromptCoordinator") }.getOrNull()
        assertNotNull("ObdPermissionPromptCoordinator must exist in LacettiApp.kt", coordCls)
        val coord = coordCls!!.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val reqFn = findMethod(coordCls, "requestPrompt", 0)!!
        val consumeFn = findMethod(coordCls, "tryConsume", 1)!!
        val markHandledFn = findMethod(coordCls, "markHandledUpToCurrent", 0)!!
        val tokenFlowGetter = findMethod(coordCls, "getTokenFlow", 0)!!

        // Unrequested initial token (0) must never consume
        assertEquals(false, consumeFn.invoke(coord, 0))

        // Request once -> consumes ONCE, Activity recreation replay returns false!
        val t1 = reqFn.invoke(coord) as Int
        assertEquals(1, t1)
        assertEquals(true, consumeFn.invoke(coord, t1))
        assertEquals("Activity recreation replay of token $t1 must NOT re-prompt", false, consumeFn.invoke(coord, t1))

        // Next request increments atomically; markHandledUpToCurrent() (from MainActivity.onCreate) prevents duplicate prompt
        val t2 = reqFn.invoke(coord) as Int
        assertEquals(2, t2)
        markHandledFn.invoke(coord)
        assertEquals("Token already handled by MainActivity.onCreate must not replay", false, consumeFn.invoke(coord, t2))

        // Concurrent requests across 8 threads must lose ZERO increments
        val pool = Executors.newFixedThreadPool(8)
        try {
            val startLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(8)
            repeat(8) {
                pool.execute {
                    startLatch.await(5, TimeUnit.SECONDS)
                    repeat(50) { reqFn.invoke(coord) }
                    doneLatch.countDown()
                }
            }
            startLatch.countDown()
            assertTrue("Concurrent prompt requests must complete", doneLatch.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        @Suppress("UNCHECKED_CAST")
        val flow = tokenFlowGetter.invoke(coord) as kotlinx.coroutines.flow.StateFlow<Int>
        assertEquals("8 threads x 50 atomic increments + 2 prior = 402", 402, flow.value)
        assertEquals(true, consumeFn.invoke(coord, 402))
        assertEquals(false, consumeFn.invoke(coord, 402))

        // 2) Pure permission-denied predicate on LacettiApp.Companion
        val deniedFn = findMethod(LacettiApp.Companion::class.java, "isObdBluetoothPermissionDenied", 3)
        assertNotNull("LacettiApp.Companion.isObdBluetoothPermissionDenied(Int, Boolean, Boolean) must exist", deniedFn)
        assertEquals(true, deniedFn!!.invoke(LacettiApp.Companion, Build.VERSION_CODES.S, true, false))
        assertEquals(false, deniedFn.invoke(LacettiApp.Companion, Build.VERSION_CODES.S, true, true))
        assertEquals(false, deniedFn.invoke(LacettiApp.Companion, Build.VERSION_CODES.S, false, false))
        assertEquals(false, deniedFn.invoke(LacettiApp.Companion, Build.VERSION_CODES.P, true, false))

        // 3) ObdLiveSettingsCard presentation surfaces clear rationale + re-request action when denied
        val sysTabCls = Class.forName("tools.hulauncher.ui.screens.CustomizerSystemTabKt")
        val resolvePres = findMethod(sysTabCls, "resolveObdSettingsStatusPresentation", 5)
        assertNotNull("CustomizerSystemTabKt.resolveObdSettingsStatusPresentation must exist", resolvePres)

        val deniedPres = resolvePres!!.invoke(null, true, true, ObdConnectionStatus.DISABLED, "", "")!!
        assertEquals(true, readProp(deniedPres, "isPermissionDenied"))
        assertEquals(true, readProp(deniedPres, "getShowPermissionAction"))
        val deniedDetail = readProp(deniedPres, "getDetailText") as String
        val deniedAction = readProp(deniedPres, "getActionLabelRu") as String?
        assertTrue(
            "Denied detail must explain Bluetooth permission instead of 'Статус: Выкл' (got '$deniedDetail')",
            deniedDetail.contains("Bluetooth", ignoreCase = true) && !deniedDetail.startsWith("Статус: Выкл")
        )
        assertTrue("Denied state must show concise re-request action label", !deniedAction.isNullOrBlank())

        val okPres = resolvePres.invoke(null, true, false, ObdConnectionStatus.CONNECTED, "Vgate", " • ОЖ 88°C")!!
        assertEquals(false, readProp(okPres, "isPermissionDenied"))
        assertEquals(false, readProp(okPres, "getShowPermissionAction"))
        assertNull(readProp(okPres, "getActionLabelRu"))
        assertTrue((readProp(okPres, "getDetailText") as String).contains("Подключён"))

        // 4) Wiring checks in LacettiApp, MainActivity, LacettiRoot, CustomizerSystemTab
        val appSrc = stripComments(readMainFile("java/tools/hulauncher/LacettiApp.kt"))
        assertTrue("LacettiApp must expose obdPermissionDenied StateFlow", appSrc.contains("val obdPermissionDenied:"))
        assertFalse("LacettiApp must NOT use non-atomic _obdPermissionPromptToken.value += 1", appSrc.contains("_obdPermissionPromptToken.value += 1"))

        val rootSrc = stripComments(readMainFile("java/tools/hulauncher/LacettiRoot.kt"))
        assertTrue("LacettiRoot must consume non-sticky prompt tokens", rootSrc.contains("consumeObdPermissionPrompt("))
        assertTrue("CustomizerHost must pass app.obdPermissionDenied to CustomizerOverlay", rootSrc.contains("app.obdPermissionDenied"))

        val mainSrc = stripComments(readMainFile("java/tools/hulauncher/MainActivity.kt"))
        assertTrue("MainActivity must mark prompt handled on onCreate request", mainSrc.contains("markObdPermissionPromptHandled"))
    }

    // =========================================================================
    // 3. LEGAL-005: AndroidManifest BLUETOOTH maxSdkVersion="30" + runtime rules
    // =========================================================================

    @Test
    fun legal005_androidManifestScopesLegacyBluetoothMaxSdk30AndRuntimeFlowPreservesApi28() {
        val manifestFile = File(resolveAppDir(), "src/main/AndroidManifest.xml")
        assertTrue("AndroidManifest.xml must exist", manifestFile.isFile)
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val nodes = doc.getElementsByTagName("uses-permission")
        var foundBluetooth = false
        var bluetoothMaxSdk: String? = null
        var foundBtConnect = false
        var foundBtScan = false
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as org.w3c.dom.Element
            when (el.getAttributeNS(androidNs, "name")) {
                "android.permission.BLUETOOTH" -> {
                    foundBluetooth = true
                    bluetoothMaxSdk = el.getAttributeNS(androidNs, "maxSdkVersion").ifEmpty { null }
                }
                "android.permission.BLUETOOTH_CONNECT" -> foundBtConnect = true
                "android.permission.BLUETOOTH_SCAN" -> foundBtScan = true
            }
        }
        assertTrue("AndroidManifest.xml must declare legacy android.permission.BLUETOOTH for API <= 30", foundBluetooth)
        assertEquals(
            "Legacy android.permission.BLUETOOTH MUST declare android:maxSdkVersion=\"30\"",
            "30",
            bluetoothMaxSdk
        )
        assertTrue("AndroidManifest.xml must declare android.permission.BLUETOOTH_CONNECT", foundBtConnect)
        assertFalse("AndroidManifest.xml must NEVER declare android.permission.BLUETOOTH_SCAN", foundBtScan)

        // Verify runtime gating preserves API 28 Pie and only requests BLUETOOTH_CONNECT on API 31+
        assertTrue(ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(Build.VERSION_CODES.P, granted = false))
        assertTrue(ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(Build.VERSION_CODES.R, granted = false))
        assertFalse(ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(Build.VERSION_CODES.S, granted = false))
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_CONNECT),
            ObdBluetoothPermissionPolicy.buildBluetoothConnectRequestPermissions(Build.VERSION_CODES.S, true, false)
        )
        assertTrue(
            ObdBluetoothPermissionPolicy.buildBluetoothConnectRequestPermissions(Build.VERSION_CODES.P, true, false).isEmpty()
        )
    }

    // =========================================================================
    // 4. BUG-047: Single-transaction atomic batch dead-pin pruning (1 commit, 1 emit)
    // =========================================================================

    @Test
    fun bug047_atomicBatchDeadPinPruningSingleCommitAndSingleStateEmission() = runTest {
        val removeBatchFn = findMethod(PrefsStore::class.java, "removePinnedPackages", 1)
        assertNotNull("PrefsStore.removePinnedPackages(Collection<String>) must exist", removeBatchFn)

        val tempDir = Files.createTempDirectory("carcu-bug047").toFile()
        try {
            val sp = CountingSharedPreferences()
            val ctx = TestPrefsContext(tempDir, sp)
            val store = PrefsStore(ctx)
            // Seed 5 pinned packages: 2 live + 3 dead
            for (pkg in store.state.value.pinnedPackages) {
                store.editPinnedPackage(pkg, removeOnly = true)
            }
            val initialPins = listOf(
                "ru.yandex.yandexmaps",
                "com.dead.one",
                "com.dead.two",
                "ru.yandex.music",
                "com.dead.three"
            )
            for (pkg in initialPins) {
                store.editPinnedPackage(pkg)
            }
            PrefsStore.flushPendingBackgroundCommits()
            assertEquals(initialPins, store.state.value.pinnedPackages)

            val emissions = mutableListOf<List<String>>()
            val job = launch(UnconfinedTestDispatcher(testScheduler)) {
                store.state.drop(1).collect { emissions.add(it.pinnedPackages) }
            }
            try {
                val commitsBefore = sp.commitCalls.get()
                @Suppress("UNCHECKED_CAST")
                val removed = removeBatchFn!!.invoke(
                    store,
                    listOf("com.dead.one", "com.dead.two", "com.dead.three", "com.dead.one", "com.not.pinned")
                ) as Set<String>
                PrefsStore.flushPendingBackgroundCommits()
                val commitsAfter = sp.commitCalls.get()

                assertEquals(setOf("com.dead.one", "com.dead.two", "com.dead.three"), removed)
                assertEquals(listOf("ru.yandex.yandexmaps", "ru.yandex.music"), store.state.value.pinnedPackages)
                assertEquals("Batch pruning 3 dead packages MUST perform exactly 1 commit()", 1, commitsAfter - commitsBefore)
                assertEquals("Batch pruning 3 dead packages MUST emit exactly 1 _state update", 1, emissions.size)

                // Second call with empty / absent targets performs 0 commits and 0 emissions
                @Suppress("UNCHECKED_CAST")
                val removedAgain = removeBatchFn.invoke(store, listOf("com.dead.one", "   ")) as Set<String>
                PrefsStore.flushPendingBackgroundCommits()
                assertTrue(removedAgain.isEmpty())
                assertEquals("No-op batch prune must trigger 0 commits", commitsAfter, sp.commitCalls.get())
                assertEquals("No-op batch prune must trigger 0 state emissions", 1, emissions.size)
            } finally {
                job.cancel()
            }
        } finally {
            tempDir.deleteRecursively()
        }

        val appSrc = stripComments(readMainFile("java/tools/hulauncher/LacettiApp.kt"))
        val pruneIdx = appSrc.indexOf("fun pruneDeadPinnedPackages(")
        assertTrue(pruneIdx >= 0)
        val pruneBody = appSrc.substring(pruneIdx, appSrc.indexOf("}", pruneIdx) + 1)
        assertTrue("LacettiApp.pruneDeadPinnedPackages must delegate to prefsStore.removePinnedPackages", pruneBody.contains("prefsStore.removePinnedPackages("))
        assertFalse("LacettiApp.pruneDeadPinnedPackages must NOT loop calling single-item editPinnedPackage", pruneBody.contains("editPinnedPackage"))
    }

    // =========================================================================
    // 5. FEAT-001: True 1000ms hold on all 6 controls + 6s Undo end-to-end
    // =========================================================================

    @Test
    fun feat001_true1000msHoldAcrossAll6ControlsNoLambdaRestartAndEndToEndUndo() {
        // 1) TelemetryHub.undoLastResetTrip() live JVM behavior (within 6s, single-shot, expiry)
        val undoTripFn = findMethod(TelemetryHub::class.java, "undoLastResetTrip", 2)
            ?: findMethod(TelemetryHub::class.java, "undoLastResetTrip", 1)
        assertNotNull("TelemetryHub.undoLastResetTrip(...) must exist", undoTripFn)

        val nowEpoch = 1_700_000_000_000L
        val hub = TelemetryHub(
            initialTripAState = PersistedTripState(42.5, 2_400_000L, 2_000_000L, 108.0, nowEpoch),
            initialTripBState = PersistedTripState(120.0, 5_000_000L, 4_500_000L, 115.0, nowEpoch),
            initialActiveTripLeg = TripLegId.TRIP_A,
            nowEpochMsProvider = { nowEpoch + 10_000L }
        )
        assertEquals(42.5, hub.state.value.trip.distanceKm, 1e-6)
        hub.resetTrip(10_000L, TripLegId.TRIP_A)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-9)
        assertEquals(120.0, hub.state.value.tripB.distanceKm, 1e-6)

        val restoredOk = if (undoTripFn!!.parameterCount == 2) {
            undoTripFn.invoke(hub, 15_999L, 6_000L) as Boolean
        } else {
            undoTripFn.invoke(hub, 15_999L) as Boolean
        }
        assertTrue("Undo within 6000ms must succeed", restoredOk)
        assertEquals("Restored Trip A distance must equal 42.5 km", 42.5, hub.state.value.trip.distanceKm, 0.01)
        assertEquals("Trip B must remain intact at 120.0 km", 120.0, hub.state.value.tripB.distanceKm, 0.01)

        // Single-shot: second undo returns false
        val secondTry = if (undoTripFn.parameterCount == 2) {
            undoTripFn.invoke(hub, 15_999L, 6_000L) as Boolean
        } else {
            undoTripFn.invoke(hub, 15_999L) as Boolean
        }
        assertFalse("Second undo must return false (single-shot)", secondTry)

        // Expiry at exact 6000ms
        hub.resetTrip(20_000L, TripLegId.TRIP_A)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-9)
        val expiredTry = if (undoTripFn.parameterCount == 2) {
            undoTripFn.invoke(hub, 26_000L, 6_000L) as Boolean
        } else {
            undoTripFn.invoke(hub, 26_000L) as Boolean
        }
        assertFalse("Undo at exact +6000ms must expire and return false", expiredTry)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-9)

        // 2) DashboardAction undo variants + LacettiApp maintenance restore/undo exist
        assertNotNull(
            "DashboardAction.UndoResetTrip must exist",
            runCatching { Class.forName("tools.hulauncher.ui.screens.DashboardAction\$UndoResetTrip") }.getOrNull()
        )
        assertNotNull(
            "DashboardAction.UndoMarkOilChanged must exist",
            runCatching { Class.forName("tools.hulauncher.ui.screens.DashboardAction\$UndoMarkOilChanged") }.getOrNull()
        )
        assertNotNull(
            "LacettiApp.restoreMaintenanceConfig(MaintenanceConfig) must exist",
            findMethod(LacettiApp::class.java, "restoreMaintenanceConfig", 1)
        )

        // SavedPlaces undo round-trip helper still works cleanly
        val placeCtrl = DestructiveUndoController<SavedPlaceUndoSnapshot>(6_000L)
        val home = SavedPlace("p1", "Дом", 55.355, 86.087, SavedPlaceIcon.HOME)
        placeCtrl.record(DestructiveUndoKind.SAVED_PLACE_DELETE, SavedPlaceUndoSnapshot(home), "Удалено", 1_000L)
        val restoredPlaces = restoreSavedPlaceFromUndo(placeCtrl, 4_000L, emptyList())
        assertEquals(listOf(home), restoredPlaces)

        // 3) CommonChrome.destructiveHoldClickable uses rememberUpdatedState & DestructiveHoldStateMachine
        //    and does NOT key pointerInput on volatile onShortTap/onHoldConfirmed lambdas
        val chromeSrc = stripComments(readMainFile("java/tools/hulauncher/ui/components/CommonChrome.kt"))
        val holdFnStart = chromeSrc.indexOf("fun Modifier.destructiveHoldClickable(")
        assertTrue(holdFnStart >= 0)
        val holdFnBody = chromeSrc.substring(holdFnStart, chromeSrc.indexOf("internal fun resolveHitMinPx("))
        assertTrue("destructiveHoldClickable must capture callbacks via rememberUpdatedState", holdFnBody.contains("rememberUpdatedState(onShortTap)") && holdFnBody.contains("rememberUpdatedState(onHoldConfirmed)"))
        assertFalse("pointerInput keys must NOT include volatile onShortTap/onHoldConfirmed lambdas", Regex("""pointerInput\([^)]*(onShortTap|onHoldConfirmed)""").containsMatchIn(holdFnBody))
        assertTrue("destructiveHoldClickable must drive DestructiveHoldStateMachine in production", holdFnBody.contains("DestructiveHoldStateMachine("))

        // 4) ALL 6 destructive controls wire true 1000ms destructiveHoldClickable + 6s inline DestructiveUndoChip
        val maintSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/CustomizerMaintenanceCard.kt"))
        assertTrue("CustomizerMaintenanceCard must use destructiveHoldClickable", maintSrc.contains("destructiveHoldClickable("))
        assertTrue("CustomizerMaintenanceCard must render 6s inline DestructiveUndoChip", maintSrc.contains("DestructiveUndoChip("))

        val placesSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/SavedPlacesOverlay.kt"))
        assertTrue("SavedPlacesOverlay must use destructiveHoldClickable for delete", placesSrc.contains("destructiveHoldClickable("))
        assertTrue("SavedPlacesOverlay must render 6s inline DestructiveUndoChip via restoreSavedPlaceFromUndo", placesSrc.contains("DestructiveUndoChip(") && placesSrc.contains("restoreSavedPlaceFromUndo("))

        val pickerSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/WidgetSlotPickerOverlay.kt"))
        assertTrue("WidgetSlotPickerOverlay reset must use destructiveHoldClickable", pickerSrc.contains("destructiveHoldClickable("))

        val sheetSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/CustomizerSheet.kt"))
        assertTrue("CustomizerSheet reset must enforce 1000ms DESTRUCTIVE_HOLD_DURATION_MS / destructiveHoldClickable", sheetSrc.contains("destructiveHoldClickable(") && sheetSrc.contains("DESTRUCTIVE_HOLD_DURATION_MS"))

        val sysCardsSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/CustomizerSystemCards.kt"))
        assertTrue("BackupSettingsCard restore must use destructiveHoldClickable", sysCardsSrc.contains("destructiveHoldClickable("))

        val dashSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/DashboardModels.kt"))
        assertTrue("DashboardModels must wire onUndoResetTrip into TripComputerWidget", dashSrc.contains("onUndoResetTrip ="))
        assertTrue("DashboardModels must wire onUndoMarkOilChanged into TripComputerWidget", dashSrc.contains("onUndoMarkOilChanged ="))
    }

    // =========================================================================
    // 6. BUG-013: NightHighwayOverlay 360-min freshness for BOTH online & offline
    // =========================================================================

    @Test
    fun bug013_nightHighwayEnforces360MinWeatherFreshnessForBothOnlineAndOffline() {
        val nhCls = Class.forName("tools.hulauncher.ui.screens.NightHighwayOverlayKt")
        val evalFn = findMethod(nhCls, "evaluateNightHighwayBlackIceRisk", 2)
        assertNotNull("NightHighwayOverlayKt.evaluateNightHighwayBlackIceRisk(WeatherInfo?, Long) must exist", evalFn)

        val baseMin = 30_000_000L
        val freezingRainOnline = WeatherInfo(
            tempC = -2, feelsLikeC = -6, minC = -5, maxC = 1, windKmh = 10, wmoCode = 66,
            conditionRu = "Ледяной дождь", iconSymbol = "", updatedAtMs = baseMin * 60_000L,
            isOfflineCache = false
        )
        val freezingRainOffline = freezingRainOnline.copy(isOfflineCache = true)

        // Within 360 min: BOTH online and offline surface BlackIceRisk promptly
        assertEquals(BlackIceRisk.HIGH, evalFn!!.invoke(null, freezingRainOnline, baseMin))
        assertEquals(BlackIceRisk.HIGH, evalFn.invoke(null, freezingRainOnline, baseMin + 360L))
        assertEquals(BlackIceRisk.HIGH, evalFn.invoke(null, freezingRainOffline, baseMin + 360L))

        // At 361 min (overnight ACC sleep): BOTH online AND offline MUST expire to NONE!
        assertEquals(
            "Online weather older than 360 min MUST expire black-ice warning in NightHighwayOverlay",
            BlackIceRisk.NONE,
            evalFn.invoke(null, freezingRainOnline, baseMin + 361L)
        )
        assertEquals(
            "Offline weather older than 360 min MUST expire black-ice warning in NightHighwayOverlay",
            BlackIceRisk.NONE,
            evalFn.invoke(null, freezingRainOffline, baseMin + 361L)
        )
        assertEquals(BlackIceRisk.NONE, evalFn.invoke(null, null, baseMin))
        assertEquals(BlackIceRisk.NONE, evalFn.invoke(null, freezingRainOnline, baseMin - 1L))

        val nhSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/NightHighwayOverlay.kt"))
        assertFalse("NightHighwayOverlay must NOT bypass freshness when !w.isOfflineCache", nhSrc.contains("!w.isOfflineCache -> true"))
        assertFalse("NightHighwayOverlay must NOT restrict freshness to isOfflineCache only", nhSrc.contains("w?.takeIf { it.isOfflineCache }"))
    }

    // =========================================================================
    // 7. BUG-018: Zero stale collectAsStateWithLifecycle(initialValue=...) in
    //    DashboardModels.kt and NightHighwayOverlay.kt
    // =========================================================================

    @Test
    fun bug018_dashboardModelsAndNightHighwayUseRememberGatedStateSliceZeroStaleInitialValue() {
        // Verify synchronous Frame-1 token transition semantics of rememberGatedStateSlice
        val tok1 = Any()
        val tok2 = Any()
        val staleEmission = tools.hulauncher.ui.components.GatedSliceEmission(tok1, false)
        assertEquals(
            "Token flip (dashboardActive/config transition) must expose synchronous Frame-1 snapshot immediately",
            true,
            resolveGatedSliceDisplayValue(tok2, syncSnapshot = true, lastEmission = staleEmission)
        )
        val freshEmission = tools.hulauncher.ui.components.GatedSliceEmission(tok2, false)
        assertEquals(false, resolveGatedSliceDisplayValue(tok2, syncSnapshot = true, lastEmission = freshEmission))

        val staleCollectorRegex = Regex("""collectAsStateWithLifecycle\s*\(\s*initialValue\s*=""")

        val dashSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/DashboardModels.kt"))
        val dashStaleCount = staleCollectorRegex.findAll(dashSrc).count()
        assertEquals(
            "DashboardModels.kt must migrate all 8 collectAsStateWithLifecycle(initialValue=...) to rememberGatedStateSlice (remaining: $dashStaleCount)",
            0,
            dashStaleCount
        )
        assertTrue("DashboardModels.kt must use rememberGatedStateSlice", dashSrc.contains("rememberGatedStateSlice("))

        val nhSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/NightHighwayOverlay.kt"))
        val nhStaleCount = staleCollectorRegex.findAll(nhSrc).count()
        assertEquals(
            "NightHighwayOverlay.kt must migrate all 5 collectAsStateWithLifecycle(initialValue=...) to rememberGatedStateSlice (remaining: $nhStaleCount)",
            0,
            nhStaleCount
        )
        assertTrue("NightHighwayOverlay.kt must use rememberGatedStateSlice", nhSrc.contains("rememberGatedStateSlice("))
    }

    // =========================================================================
    // 8. BUG-103: ColorWheelPicker live-preview drag-cancel reverts cleanly
    // =========================================================================

    @Test
    fun bug103_colorWheelLivePreviewRoundTripDragCancelRevertsToPreDragCommittedHue() {
        // 1) Exact live-preview round-trip scenario (CustomizerSheet onHueSelected = onDraftAccentHue):
        //    Each live preview echo back into LaunchedEffect(selectedHue) MUST NOT overwrite pre-drag committed hue!
        val s1 = ColorWheelInteractionState(205f)
        val startEmit = s1.onDragStart(120.2f, hasCommitCallback = true)
        assertEquals(120f, startEmit!!, 1e-4f)
        // Parent updates selectedHue = 120f -> LaunchedEffect calls onExternalHueChanged(120f)
        s1.onExternalHueChanged(startEmit)

        val moveEmit = s1.onDragMove(145.3f, hasCommitCallback = true)
        assertEquals(145f, moveEmit!!, 1e-4f)
        // Parent updates selectedHue = 145f -> LaunchedEffect calls onExternalHueChanged(145f)
        s1.onExternalHueChanged(moveEmit)

        // Gesture cancelled -> MUST revert to pre-drag committed 205f, NEVER stay stuck at 145f!
        val cancel1 = s1.onDragEnd(completed = false, disposed = false, hasCommitCallback = true)
        assertEquals("Cancelled drag must revert previewHue to pre-drag 205°", 205f, cancel1.previewHue, 1e-4f)
        assertEquals("Cancelled drag must sync parent draft back to 205°", 205f, cancel1.emitSelected!!, 1e-4f)
        assertNull("Cancelled drag must never commit", cancel1.emitCommitted)

        // 2) Conflated live-preview echo (Compose skips intermediate 120f/135f and delivers only 160f)
        val s2 = ColorWheelInteractionState(205f)
        s2.onDragStart(120f, hasCommitCallback = true)
        s2.onDragMove(135f, hasCommitCallback = true)
        val lastMove = s2.onDragMove(160f, hasCommitCallback = true)
        s2.onExternalHueChanged(lastMove!!)
        val cancel2 = s2.onDragEnd(completed = false, disposed = false, hasCommitCallback = true)
        assertEquals("Conflated live echo cancel must still revert to 205°", 205f, cancel2.previewHue, 1e-4f)
        assertEquals(205f, cancel2.emitSelected!!, 1e-4f)

        // 3) Genuine concurrent external/swatch update mid-drag (352f was NOT emitted by this drag) -> syncs to 352f!
        val s3 = ColorWheelInteractionState(205f)
        val e3a = s3.onDragStart(120f, hasCommitCallback = true)!!
        s3.onExternalHueChanged(e3a)
        s3.onExternalHueChanged(352f)
        val cancel3 = s3.onDragEnd(completed = false, disposed = false, hasCommitCallback = true)
        assertEquals("Genuine external hue 352° must survive drag cancel", 352f, cancel3.previewHue, 1e-4f)
        assertEquals(352f, cancel3.emitSelected!!, 1e-4f)
        assertNull(cancel3.emitCommitted)
    }

    // =========================================================================
    // 9. UX-003: Dual Trip A/B toggle wired end-to-end & resets active leg only
    // =========================================================================

    @Test
    fun ux003_dualTripABToggleWiredEndToEndAndResetsOnlyActiveLeg() {
        val toggleCls = runCatching { Class.forName("tools.hulauncher.ui.screens.DashboardAction\$ToggleTripLeg") }.getOrNull()
        assertNotNull("DashboardAction.ToggleTripLeg must exist", toggleCls)

        val nowEpoch = 1_700_000_000_000L
        val hub = TelemetryHub(
            initialTripAState = PersistedTripState(25.4, 1_800_000L, 1_500_000L, 92.0, nowEpoch),
            initialTripBState = PersistedTripState(180.7, 7_200_000L, 6_600_000L, 118.0, nowEpoch),
            initialActiveTripLeg = TripLegId.TRIP_A,
            nowEpochMsProvider = { nowEpoch + 5_000L }
        )

        // Toggle to Trip B
        assertEquals(TripLegId.TRIP_B, hub.toggleTripLeg())
        assertEquals(TripLegId.TRIP_B, hub.state.value.activeTripLeg)
        assertEquals(180.7, hub.state.value.activeTrip.distanceKm, 1e-6)

        // Firing 1-arg resetTrip(mono) (used by DashboardAction.ResetTrip) MUST reset ONLY active Trip B!
        hub.resetTrip(50_000L)
        assertEquals("Active Trip B must be reset to 0.0 km", 0.0, hub.state.value.tripB.distanceKm, 1e-9)
        assertEquals("Inactive Trip A MUST remain untouched at 25.4 km", 25.4, hub.state.value.trip.distanceKm, 1e-6)

        // Toggle back to Trip A -> Trip A intact
        assertEquals(TripLegId.TRIP_A, hub.toggleTripLeg())
        assertEquals(25.4, hub.state.value.activeTrip.distanceKm, 1e-6)

        // Verify end-to-end wiring in DashboardModels.kt and LacettiRoot.kt
        val dashSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/DashboardModels.kt"))
        assertTrue(
            "DashboardModels must wire onToggleTripLeg = { onAction(DashboardAction.ToggleTripLeg) } into TripComputerWidget",
            dashSrc.contains("onToggleTripLeg =") && dashSrc.contains("DashboardAction.ToggleTripLeg")
        )
        val rootSrc = stripComments(readMainFile("java/tools/hulauncher/LacettiRoot.kt"))
        assertTrue(
            "LacettiRoot must handle DashboardAction.ToggleTripLeg via telemetryHub.toggleTripLeg()",
            rootSrc.contains("DashboardAction.ToggleTripLeg") && rootSrc.contains("telemetryHub.toggleTripLeg()")
        )
    }

    // =========================================================================
    // 10. UX-009: EditableWidgetFrame unmasked vGap + zero overlap at 150x68dp
    // =========================================================================

    @Test
    fun ux009_editableWidgetFrameUnmaskedGeometryZeroOverlapAt150x68AndNoArtificial36dpFloor() {
        // Verify EditBarMetrics exposes unmasked verticalGapDp so negative overlaps can NEVER be hidden
        val m150x68 = computeEditBarMetrics(150f, 68f, hasExtras = true, hasTwoExtras = false)
        val vGapMethod = findMethod(m150x68.javaClass, "getVerticalGapDp", 0)
        assertNotNull("EditBarMetrics must expose unmasked verticalGapDp", vGapMethod)
        val vGap150x68 = vGapMethod!!.invoke(m150x68) as Float
        assertTrue("150x68dp with extras must have non-negative true vertical gap (got $vGap150x68 dp)", vGap150x68 >= 0f)
        assertFalse("150x68dp Hide must NOT overlap Extra", m150x68.hideOverlapsExtra)
        assertFalse("150x68dp Extra must NOT overlap Move", m150x68.extraOverlapsMove)
        assertFalse("150x68dp Hide must NOT overlap Move", m150x68.hideOverlapsMove)

        // Verify SPLIT_TOP_BOTTOM does NOT artificially floor extraAvailableWidthDp to 36f when free width < 36f
        val ultraNarrowSplit = computeEditBarMetrics(70f, 68f, hasExtras = true, hasTwoExtras = false)
        assertTrue(
            "70x68dp SPLIT_TOP_BOTTOM must report TRUE extraAvailableWidthDp < 36f (not artificial 36f floor; got ${ultraNarrowSplit.extraAvailableWidthDp})",
            ultraNarrowSplit.extraAvailableWidthDp < 36f
        )

        // Exhaustive realistic cockpit grid including 150x68dp, 130x96dp, 109x60dp, 109x68dp, 109x72dp, 218x68dp
        val widths = listOf(109f, 120f, 130f, 141.9f, 142f, 150f, 185f, 190f, 217.9f, 218f, 260f, 340f)
        val heights = listOf(60f, 67.9f, 68f, 70f, 72f, 76f, 96f, 108f, 160f, 200f)
        for (w in widths) {
            for (h in heights) {
                for (hasExtras in listOf(false, true)) {
                    val twoOpts = if (hasExtras) listOf(false, true) else listOf(false)
                    for (two in twoOpts) {
                        val m = computeEditBarMetrics(w, h, hasExtras, two)
                        val vGap = vGapMethod.invoke(m) as Float
                        val ctx = "${w}x${h} extras=$hasExtras two=$two layout=${m.layout} vGap=$vGap"
                        assertTrue("True vertical gap must be >= 0dp ($ctx)", vGap >= 0f)
                        assertFalse("Hide/Move overlap ($ctx)", m.hideOverlapsMove)
                        assertFalse("Hide/Extra overlap ($ctx)", m.hideOverlapsExtra)
                        assertFalse("Extra/Move overlap ($ctx)", m.extraOverlapsMove)
                        assertFalse("Move sibling overlap ($ctx)", m.moveChipsOverlap)
                    }
                }
            }
        }
    }

    // =========================================================================
    // 11. UX-013: Consolidate all 7 ZLink/CarLink packages in QuickApp.kt
    // =========================================================================

    @Test
    fun ux013_quickAppConsolidatesAll7ZLinkPackagesAndRemovesSplitBrainSideTable() {
        val expected = linkedMapOf(
            "com.zjinnova.zlink" to "ZLink",
            "com.zjinnova.zlink5" to "ZLink",
            "com.carlink.e" to "ZLink",
            "com.carletter.car" to "CarLink",
            "cn.manstep.phonemirrorBox" to "AutoKit",
            "com.suding.speedplay" to "SpeedPlay",
            "net.easyconn" to "CarbitLink"
        )
        assertEquals(7, QuickApp.ZLINK.candidates.size)
        for ((pkg, expectedLabel) in expected) {
            assertTrue("QuickApp.ZLINK.candidates must include $pkg", pkg in QuickApp.ZLINK.candidates)
            assertEquals("QuickApp.forPackage($pkg) must return QuickApp.ZLINK", QuickApp.ZLINK, QuickApp.forPackage(pkg))
            assertEquals("QuickApp.friendlyLabelOverride($pkg)", expectedLabel, QuickApp.friendlyLabelOverride(pkg))
            assertEquals("QuickApp.friendlyFallbackLabel($pkg)", expectedLabel, QuickApp.friendlyFallbackLabel(pkg))

            // Verify AppCatalogRepository.resolveAndLaunchPackage directly recognizes all 7 packages
            val launched = AppCatalogRepository.resolveAndLaunchPackage(
                packageName = pkg,
                launchDirect = { it == pkg },
                launchQuick = { false }
            )
            assertEquals("AppCatalogRepository.resolveAndLaunchPackage($pkg) must return QuickApp.ZLINK", QuickApp.ZLINK, launched)
        }

        // Duplicate split-brain EXTRA_ZLINK_PACKAGES side-table must be removed from LacettiApp.kt
        val appSrc = stripComments(readMainFile("java/tools/hulauncher/LacettiApp.kt"))
        assertFalse("LacettiApp.kt must remove split-brain EXTRA_ZLINK_PACKAGES side-table", appSrc.contains("EXTRA_ZLINK_PACKAGES"))
    }

    // =========================================================================
    // 12. BUG-024: PinAppPickerHost passes loadedOnce into PinAppPickerOverlay
    // =========================================================================

    @Test
    fun bug024_pinAppPickerHostWiresLoadedOnceIntoPinAppPickerOverlay() {
        // Runtime cold-boot guard logic
        val cold = resolvePinPickerListState(
            apps = emptyList(),
            pinnedPackages = listOf("ru.yandex.yandexmaps", "ru.yandex.music"),
            loadedOnce = false
        )
        assertTrue("Cold boot (!loadedOnce && apps.isEmpty()) must enter loading state", cold.isLoading)
        assertTrue("Cold boot must show 0 false-positive missingPinned delete rows", cold.missingPinned.isEmpty())

        val loaded = resolvePinPickerListState(
            apps = listOf(InstalledApp("ru.yandex.yandexmaps", "Яндекс Карты")),
            pinnedPackages = listOf("ru.yandex.yandexmaps", "com.deleted.pkg"),
            loadedOnce = true
        )
        assertFalse(loaded.isLoading)
        assertEquals(listOf("com.deleted.pkg"), loaded.missingPinned)

        // Verify PinAppPickerHost in LacettiRoot.kt actually collects loadedOnce and passes it
        val rootSrc = stripComments(readMainFile("java/tools/hulauncher/LacettiRoot.kt"))
        val hostIdx = rootSrc.indexOf("private fun PinAppPickerHost(")
        assertTrue("PinAppPickerHost must exist in LacettiRoot.kt", hostIdx >= 0)
        val hostBody = rootSrc.substring(hostIdx)
        assertTrue(
            "PinAppPickerHost MUST collect app.appCatalog.loadedOnce",
            hostBody.contains("app.appCatalog.loadedOnce")
        )
        assertTrue(
            "PinAppPickerHost MUST pass loadedOnce into PinAppPickerOverlay(...)",
            Regex("""PinAppPickerOverlay\([\s\S]*loadedOnce""").containsMatchIn(hostBody)
        )
    }

    // =========================================================================
    // 13. UX-010: All 5 cross-component acceptance criteria verified on JVM
    // =========================================================================

    @Test
    fun ux010_all5CrossComponentRequirementsQuickActionsPadAvgMaxNavLinesTonalObdAndMutedRadio() {
        // (1) UtilityWidgets ultraSlim vertical pad == 4dp (yielding >= 46dp tiles on NightDrive)
        val utilCls = Class.forName("tools.hulauncher.ui.components.UtilityWidgetsKt")
        val padFn = findMethod(utilCls, "resolveQuickActionsStripPadDp", 1)
        assertNotNull("UtilityWidgetsKt.resolveQuickActionsStripPadDp(Boolean) must exist", padFn)
        assertEquals(4f, padFn!!.invoke(null, true) as Float, 1e-4f)
        assertEquals(8f, padFn.invoke(null, false) as Float, 1e-4f)

        val nightCls = Class.forName("tools.hulauncher.ui.screens.NightDriveScreenKt")
        val nightLayoutFn = findMethod(nightCls, "resolveNightDriveLayout", 1)!!
        val defaultNight = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE).filter { it.visible }
        val nightLayout = nightLayoutFn.invoke(null, defaultNight)!!
        @Suppress("UNCHECKED_CAST")
        val rws = readProp(nightLayout, "getRightRowWeights") as List<Float>
        val qaCardH = (414.75f - 12f - 46f - 54f - 12f - 12f) * rws[1]
        val innerTileH = qaCardH - 2f * (padFn.invoke(null, true) as Float)
        assertTrue("NightDrive QuickActions inner tile height ($innerTileH dp) must be >= 44dp", innerTileH >= 44f)

        // (2) AVG_MAX_SPEED shortens to 'Ср/Макс' for compact/narrowTitle (wDp < 250f) & NavHudBanner maxLines=2 / 15sp
        val fmtCls = Class.forName("tools.hulauncher.ui.components.WidgetMetricFormattersKt")
        val fmtTrip9 = findMethod(fmtCls, "formatTripCell", 9)
        assertNotNull("formatTripCell must accept compactLabel parameter (9 params)", fmtTrip9)
        val disp = TripDisplay(120, 45, 52, 108, 1000, 60)
        val compactCell = fmtTrip9!!.invoke(
            null, TripCellKind.AVG_MAX_SPEED, disp, MaintenanceConfig(), null, nightPalette, false, null, null, true
        )!!
        assertEquals("Compact/narrowTitle (<250dp) AVG_MAX_SPEED must shorten to 'Ср/Макс'", "Ср/Макс", readProp(compactCell, "getLabel"))
        val wideCell = fmtTrip9.invoke(
            null, TripCellKind.AVG_MAX_SPEED, disp, MaintenanceConfig(), null, nightPalette, false, null, null, false
        )!!
        assertEquals("Wide AVG_MAX_SPEED preserves 'Ср/Макс км/ч'", "Ср/Макс км/ч", readProp(wideCell, "getLabel"))

        val navCls = Class.forName("tools.hulauncher.ui.components.NavHudBannerKt")
        val maxLinesField = navCls.declaredFields.firstOrNull { it.name == "NAV_BANNER_STREET_MAX_LINES" }
        val lineHeightField = navCls.declaredFields.firstOrNull { it.name == "NAV_BANNER_STREET_LINE_HEIGHT_SP" }
        assertNotNull("NavHudBannerKt.NAV_BANNER_STREET_MAX_LINES must exist", maxLinesField)
        assertNotNull("NavHudBannerKt.NAV_BANNER_STREET_LINE_HEIGHT_SP must exist", lineHeightField)
        assertEquals(2, maxLinesField!!.apply { isAccessible = true }.getInt(null))
        assertEquals(15f, lineHeightField!!.apply { isAccessible = true }.getFloat(null), 1e-4f)

        // (3) ObdActionChipPresentation: solid accent strictly for live, tonal for non-live with concise status
        val bodiesCls = Class.forName("tools.hulauncher.ui.components.TripComputerBodiesKt")
        val resolveObdChip = findMethod(bodiesCls, "resolveObdActionChipPresentation", 2)
        assertNotNull("TripComputerBodiesKt.resolveObdActionChipPresentation(ObdLiveState, Boolean) must exist", resolveObdChip)

        val disabledChip = resolveObdChip!!.invoke(null, ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED), false)!!
        assertEquals("OBD ↗", readProp(disabledChip, "getLabel"))
        assertEquals("TONAL_IDLE", (readProp(disabledChip, "getTone") as Enum<*>).name)

        val searchingChip = resolveObdChip.invoke(null, ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING), false)!!
        assertEquals("OBD…", readProp(searchingChip, "getLabel"))
        assertEquals("TONAL_IDLE", (readProp(searchingChip, "getTone") as Enum<*>).name)

        val connectingChip = resolveObdChip.invoke(null, ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTING), false)!!
        assertEquals("OBD…", readProp(connectingChip, "getLabel"))
        assertEquals("TONAL_IDLE", (readProp(connectingChip, "getTone") as Enum<*>).name)

        val unavailChip = resolveObdChip.invoke(null, ObdLiveState(enabled = true, status = ObdConnectionStatus.UNAVAILABLE), false)!!
        assertEquals("OBD !", readProp(unavailChip, "getLabel"))
        assertEquals("TONAL_IDLE", (readProp(unavailChip, "getTone") as Enum<*>).name)

        val liveNormalChip = resolveObdChip.invoke(null, ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 88), false)!!
        assertEquals("LIVE_ACCENT", (readProp(liveNormalChip, "getTone") as Enum<*>).name)

        val liveAlertChip = resolveObdChip.invoke(null, ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 112), false)!!
        assertEquals("ALERT_DANGER", (readProp(liveAlertChip, "getTone") as Enum<*>).name)

        // (4) RadioCardWidget muted resting bars (0.14..0.20 at 40% textMuted), 'ВЫКЛ', & veryCompact inline feedback
        val radioCls = Class.forName("tools.hulauncher.ui.components.RadioCardWidgetKt")
        val barFracsFn = findMethod(radioCls, "computeStaticRadioBarFractions", 1)
        assertNotNull("RadioCardWidgetKt.computeStaticRadioBarFractions(Int) must exist", barFracsFn)
        val fracs = barFracsFn!!.invoke(null, 11) as FloatArray
        assertEquals(11, fracs.size)
        for (f in fracs) {
            assertTrue("Muted StaticRadioBars fraction ($f) must stay in low resting 0.14..0.20 range", f in 0.14f..0.20f)
        }
        val mutedSpec = resolveRadioMuteVisualSpec(isPlaying = false, palette = nightPalette)
        assertEquals("ВЫКЛ", mutedSpec.statusTagRu)
        assertEquals(0.40f, mutedSpec.wavePrimaryAlpha, 1e-4f)
        assertEquals(nightPalette.textMuted, mutedSpec.wavePrimaryColor)

        val headerDispFn = findMethod(radioCls, "resolveRadioHeaderDisplay", 5)
        assertNotNull("RadioCardWidgetKt.resolveRadioHeaderDisplay must exist", headerDispFn)
        val vcSaved = headerDispFn!!.invoke(null, "Вера", 2, mutedSpec, true, false)!!
        assertEquals("Сохранено • P3", readProp(vcSaved, "getInlineTag"))
        assertEquals(true, readProp(vcSaved, "getInlineIsSavedFeedback"))

        val vcMuted = headerDispFn.invoke(null, "Вера", -1, mutedSpec, true, false)!!
        assertEquals("Вера • ВЫКЛ", readProp(vcMuted, "getInlineTag"))
        assertEquals(true, readProp(vcMuted, "getInlineIsMuted"))

        val vcMutedNoStation = headerDispFn.invoke(null, null, -1, mutedSpec, true, false)!!
        assertEquals("FM • ВЫКЛ", readProp(vcMutedNoStation, "getInlineTag"))
    }

    // =========================================================================
    // Bonus Nits: BUG-098 rapid zoom tap, LEGAL-001 OSM contributors & URL,
    //             BUG-022 live resolveHeaderNavLayout wiring
    // =========================================================================

    @Test
    fun bonusNits_bug098RapidZoomTapLegal001OsmContributorsAndBug022WiredHeaderNavLayout() {
        // BUG-098: Rapid '+' taps while pendingPinchHandoff == true must NOT drop the second tap
        val mapState = MapInteractionState(initialLat = 55.3549, initialLon = 86.0873, initialZoom = 16)
        val lockedRef = AtomicBoolean(false)
        val reported = mutableListOf<Int>()
        mapState.applyTransformGesture(
            panX = 0f, panY = 0f, zoomChange = 0.5f,
            carLat = 55.3549, carLon = 86.0873, bearingDeg = 0.0, tiltDeg = 0.0,
            density = 1.33f, manualZoomLockedRef = lockedRef, onManualZoom = { reported.add(it) }
        )
        mapState.isPinchZoomActive = false
        assertTrue("pendingPinchHandoff must still be true before LaunchedEffect runs", mapState.pendingPinchHandoff)

        mapState.onZoomButtonDelta(+1, latestAutoZoom = 16, onManualZoom = { reported.add(it) })
        mapState.onZoomButtonDelta(+1, latestAutoZoom = 16, onManualZoom = { reported.add(it) })
        assertEquals("Two rapid '+' taps from 15 must step 15 -> 16 -> 17", 17, mapState.displayZoomState.intValue)
        assertEquals("activeZoom must track updated zoom 17f", 17f, mapState.activeZoom(), 1e-3f)

        // LEGAL-001: OSM chip always credits '© OpenStreetMap contributors' & fallback licenses include copyright URL
        assertTrue(
            "Compact OSM attribution must include '© OpenStreetMap contributors'",
            resolveMapAttributionLabel(compactMode = true, showSpeedBadge = false).contains("© OpenStreetMap contributors")
        )
        assertTrue(
            "Full OSM attribution must include '© OpenStreetMap contributors'",
            resolveMapAttributionLabel(compactMode = false, showSpeedBadge = true).contains("© OpenStreetMap contributors")
        )
        val fallbackLicenses = loadOpenSourceLicensesText { ByteArrayInputStream(ByteArray(0)) }
        assertTrue(
            "FALLBACK_LICENSES_SUMMARY must include https://www.openstreetmap.org/copyright",
            fallbackLicenses.contains("https://www.openstreetmap.org/copyright")
        )

        // BUG-022: resolveHeaderNavLayout must be actively called inside HeaderNavOrFallback (zero dead code)
        val dashSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/DashboardModels.kt"))
        val headerFnIdx = dashSrc.indexOf("fun HeaderNavOrFallback(")
        assertTrue(headerFnIdx >= 0)
        val headerFnBody = dashSrc.substring(headerFnIdx, dashSrc.indexOf("fun ModularWidgetSlot("))
        assertTrue(
            "HeaderNavOrFallback must call resolveHeaderNavLayout in production",
            headerFnBody.contains("resolveHeaderNavLayout(")
        )
    }

    // =========================================================================
    // FEAT-001 R2 Regression: In-slop ACTION_MOVE at >=1000ms must trigger hold;
    // consumed/cancelled ACTION_UP or missing pointer must NEVER fire destructive!
    // =========================================================================

    @Test
    fun feat001_r2_inSlopMoveTriggersHoldAndConsumedUpNeverFiresDestructive() {
        val navBannerCls = Class.forName("tools.hulauncher.ui.components.NavHudBannerKt")
        val dispatchFn = findMethod(navBannerCls, "dispatchDestructiveHoldPointerStep", 9)
        assertNotNull(
            "NavHudBannerKt.dispatchDestructiveHoldPointerStep(9 args) must exist to handle pointer move/up/cancel cleanly",
            dispatchFn
        )

        // 1) 100/100 trials: in-slop ACTION_MOVE at t >= downTime + 1000ms MUST trigger holdConfirmed exactly once
        var confirmedCount = 0
        var shortTapCount = 0
        for (trial in 0 until 100) {
            val m = DestructiveHoldStateMachine(holdDurationMs = 1000L, touchSlopPx = 24f)
            val downT = 10_000L + trial * 5_000L
            m.onPointerDown(downT, 100f, 100f)

            var trialConfirmed = 0
            var trialShort = 0
            val onShort: () -> Unit = { trialShort++ }
            val onHold: () -> Unit = { trialConfirmed++ }

            // In-slop move at +500ms -> still holding
            val midAction = dispatchFn!!.invoke(null, m, true, true, false, downT + 500L, 101f, 101f, onShort, onHold)
            assertEquals("CONTINUE", midAction.toString())
            assertEquals(0, trialConfirmed)
            assertEquals(0, trialShort)

            // In-slop jitter move at +1000ms (Choreographer CALLBACK_INPUT arrives before delay coroutine!)
            val trigAction = dispatchFn.invoke(null, m, true, true, false, downT + 1000L, 102f, 101f, onShort, onHold)
            assertEquals("CONTINUE", trigAction.toString())
            assertEquals("In-slop ACTION_MOVE at +1000ms MUST fire onHoldConfirmed (trial $trial)", 1, trialConfirmed)
            assertEquals(0, trialShort)

            // Subsequent delayed timer tick and normal UP must NOT double-fire
            assertEquals(HoldTickOutcome.AlreadyTriggered, m.onTimerTick(downT + 1001L))
            val upAction = dispatchFn.invoke(null, m, true, false, false, downT + 1050L, 102f, 101f, onShort, onHold)
            assertEquals("END_NORMALLY", upAction.toString())
            assertEquals("Normal UP after move-trigger must not double-fire", 1, trialConfirmed)
            assertEquals(0, trialShort)

            confirmedCount += trialConfirmed
            shortTapCount += trialShort
        }
        assertEquals("All 100/100 in-slop >=1000ms holds MUST fire", 100, confirmedCount)
        assertEquals(0, shortTapCount)

        // 2) Consumed/cancelled ACTION_UP at >= 1000ms MUST NEVER fire destructive or short tap, and must disarm
        run {
            val m = DestructiveHoldStateMachine(holdDurationMs = 1000L, touchSlopPx = 24f)
            m.onPointerDown(1_000L, 50f, 50f)
            var firedHold = 0
            var firedShort = 0
            val onShort: () -> Unit = { firedShort++ }
            val onHold: () -> Unit = { firedHold++ }
            val action = dispatchFn!!.invoke(null, m, true, false, true, 2_500L, 50f, 50f, onShort, onHold)
            assertEquals("CANCELLED", action.toString())
            assertEquals("Consumed ACTION_UP at >=1000ms must NEVER fire destructive hold", 0, firedHold)
            assertEquals("Consumed ACTION_UP must NEVER fire short tap", 0, firedShort)
            assertEquals("State machine must be disarmed after consumed UP", HoldTickOutcome.Idle, m.onTimerTick(3_000L))
        }

        // 3) Missing pointer (ch == null) MUST cancel & disarm machine
        run {
            val m = DestructiveHoldStateMachine(holdDurationMs = 1000L, touchSlopPx = 24f)
            m.onPointerDown(1_000L, 50f, 50f)
            var firedHold = 0
            var firedShort = 0
            val onShort: () -> Unit = { firedShort++ }
            val onHold: () -> Unit = { firedHold++ }
            val action = dispatchFn!!.invoke(null, m, false, false, false, 2_500L, 0f, 0f, onShort, onHold)
            assertEquals("CANCELLED", action.toString())
            assertEquals(0, firedHold)
            assertEquals(0, firedShort)
            assertEquals("Missing pointer must disarm machine", HoldTickOutcome.Idle, m.onTimerTick(3_000L))
        }

        // 4) Consumed ACTION_MOVE & out-of-slop move cancel cleanly; unconsumed short UP fires ShortTap; unconsumed >=1s UP fires Hold
        run {
            val noop: () -> Unit = {}
            val mConsumed = DestructiveHoldStateMachine(1000L, 24f).apply { onPointerDown(1_000L, 50f, 50f) }
            var cHold = 0
            val onHold: () -> Unit = { cHold++ }
            assertEquals("CANCELLED", dispatchFn!!.invoke(null, mConsumed, true, true, true, 2_500L, 50f, 50f, noop, onHold).toString())
            assertEquals(0, cHold)
            assertEquals(HoldTickOutcome.Idle, mConsumed.onTimerTick(3_000L))

            val mSlop = DestructiveHoldStateMachine(1000L, 24f).apply { onPointerDown(1_000L, 50f, 50f) }
            assertEquals("CANCELLED", dispatchFn.invoke(null, mSlop, true, true, false, 1_500L, 120f, 50f, noop, onHold).toString())
            assertEquals(0, cHold)

            val mShort = DestructiveHoldStateMachine(1000L, 24f).apply { onPointerDown(1_000L, 50f, 50f) }
            var sTap = 0
            val onShort: () -> Unit = { sTap++ }
            assertEquals("END_NORMALLY", dispatchFn.invoke(null, mShort, true, false, false, 1_300L, 50f, 50f, onShort, onHold).toString())
            assertEquals(1, sTap)
            assertEquals(0, cHold)

            val mUpTrig = DestructiveHoldStateMachine(1000L, 24f).apply { onPointerDown(1_000L, 50f, 50f) }
            assertEquals("END_NORMALLY", dispatchFn.invoke(null, mUpTrig, true, false, false, 2_100L, 50f, 50f, noop, onHold).toString())
            assertEquals(1, cHold)
        }

        // 5) Production CommonChrome.destructiveHoldClickable delegates to dispatchDestructiveHoldPointerStep
        val chromeSrc = stripComments(readMainFile("java/tools/hulauncher/ui/components/CommonChrome.kt"))
        val holdFnStart = chromeSrc.indexOf("fun Modifier.destructiveHoldClickable(")
        assertTrue(holdFnStart >= 0)
        val holdFnBody = chromeSrc.substring(holdFnStart, chromeSrc.indexOf("internal fun resolveHitMinPx("))
        assertTrue(
            "CommonChrome.destructiveHoldClickable must delegate pointer loop to dispatchDestructiveHoldPointerStep",
            holdFnBody.contains("dispatchDestructiveHoldPointerStep(")
        )

        // 6) Bonus BUG-013 nit: NightHighwayOverlay keys rememberGatedStateSlice on full `w` (not only w.updatedAtMs)
        val nhSrc = stripComments(readMainFile("java/tools/hulauncher/ui/screens/NightHighwayOverlay.kt"))
        assertTrue(
            "NightHighwayOverlay rememberGatedStateSlice should key on `key1 = w` so temp/wmo updates at same updatedAtMs never go stale",
            nhSrc.contains("key1 = w\n") || nhSrc.contains("key1 = w\r\n") || nhSrc.contains("key1 = w,") || nhSrc.contains("key1 = w)")
        )
    }
}
