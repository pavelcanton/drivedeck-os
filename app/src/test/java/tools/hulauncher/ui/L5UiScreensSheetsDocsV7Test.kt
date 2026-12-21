package tools.hulauncher.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.LacettiAppPolicies
import tools.hulauncher.LacettiRootBridge
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.HealthStatus
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import tools.hulauncher.automotive.SubsystemHealthDiagnostics
import tools.hulauncher.data.MbtilesStorage
import tools.hulauncher.data.PrefsCommitCoordinator
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.persistence.BackupRotationManager
import tools.hulauncher.persistence.SupportReportExporter
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.NotifyEnableResult
import tools.hulauncher.service.ObdActorRuntime
import tools.hulauncher.service.ObdBleManager
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdGattCallbacks
import tools.hulauncher.service.ObdGattHandle
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.ObdProbeDiagnostics
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.resolveTripResetChipDisplay
import tools.hulauncher.ui.screens.DIM_PILL_BG
import tools.hulauncher.ui.screens.DIM_SUBTLE_COLOR
import tools.hulauncher.ui.screens.resolveObdSettingsStatusPresentation
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.theme.DestructiveUndoController
import tools.hulauncher.ui.theme.DestructiveUndoKind
import tools.hulauncher.ui.theme.SavedPlaceUndoSnapshot
import tools.hulauncher.ui.theme.restoreSavedPlaceFromUndo
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow

/**
 * Lane L5 (`L5_KT_UI_SCREENS_SHEETS_DOCS`) mechanical Red->Green TDD test suite covering all 16
 * accepted SPEC IDs: BUG-001, BUG-058, BUG-059, CONCURRENCY-041, UX-005, UX-017, UX-015, UX-016,
 * UX-019, UX-020, PERF-008, PERF-020, UX-101, UX-103, UX-105, and UX-008.
 * Zero mocks, zero Thread.sleep, zero @Suppress.
 */
class L5UiScreensSheetsDocsV7Test {

    private fun resolveRepoRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        return listOf(cwd, cwd.parentFile).filterNotNull().firstOrNull {
            File(it, "app/src/main/AndroidManifest.xml").isFile
        } ?: error("Cannot locate repo root from $cwd")
    }

    private fun readMainSource(relPathFromJava: String): String =
        File(resolveRepoRoot(), "app/src/main/java/$relPathFromJava").readText(StandardCharsets.UTF_8)

    private fun readRepoFile(relPath: String): String =
        File(resolveRepoRoot(), relPath).readText(StandardCharsets.UTF_8)

    private fun stripComments(src: String): String = src
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
        .lines()
        .joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0 && !line.substring(0, idx).contains("://")) line.substring(0, idx) else line
        }

    private fun srgbChannelToLinear(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun contrastRatio(fg: androidx.compose.ui.graphics.Color, bg: androidx.compose.ui.graphics.Color): Double {
        val l1 = 0.2126 * srgbChannelToLinear(fg.red) + 0.7152 * srgbChannelToLinear(fg.green) + 0.0722 * srgbChannelToLinear(fg.blue)
        val l2 = 0.2126 * srgbChannelToLinear(bg.red) + 0.7152 * srgbChannelToLinear(bg.green) + 0.0722 * srgbChannelToLinear(bg.blue)
        val hi = maxOf(l1, l2)
        val lo = minOf(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun createValidSqliteHeaderBytes(walMode: Boolean = false, totalBytes: Int = 4096): ByteArray {
        val out = ByteArray(totalBytes)
        val magic = "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(magic, 0, out, 0, magic.size)
        out[16] = 0x10
        out[17] = 0x00 // 4096 page size
        val ver: Byte = if (walMode) 2 else 1
        out[18] = ver
        out[19] = ver
        return out
    }

    private class ControllablePrefs(private val failCommits: AtomicBoolean) : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(k: String?, v: String?): SharedPreferences.Editor = apply { if (k != null) staged[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(k: String?, v: Int): SharedPreferences.Editor = apply { if (k != null) staged[k] = v }
            override fun putLong(k: String?, v: Long): SharedPreferences.Editor = apply { if (k != null) staged[k] = v }
            override fun putFloat(k: String?, v: Float): SharedPreferences.Editor = apply { if (k != null) staged[k] = v }
            override fun putBoolean(k: String?, v: Boolean): SharedPreferences.Editor = apply { if (k != null) staged[k] = v }
            override fun remove(k: String?): SharedPreferences.Editor = apply { if (k != null) staged[k] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                if (failCommits.get()) return false
                if (clearAll) map.clear()
                for ((k, v) in staged) {
                    if (v == null) map.remove(k) else map[k] = v
                }
                return true
            }
            override fun apply() { commit() }
        }
    }

    private class FakeFilesContext(
        private val dir: File,
        private val sp: SharedPreferences
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
        override fun getNoBackupFilesDir(): File = File(dir, "nobackup").apply { mkdirs() }
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
    }

    private class ManualObdRuntime(
        private val handleFactory: (ObdGattCallbacks) -> Pair<ObdGattHandle, String>?
    ) : ObdActorRuntime {
        val pendingDelayed = ArrayList<Pair<Long, () -> Unit>>()
        val warnings = ArrayList<String>()
        var probeDiag = ObdProbeDiagnostics(ObdDiagReason.NO_BONDED_ADAPTER, 0)
        override fun postControl(block: () -> Unit) { block() }
        override fun postIfStarted(block: () -> Unit) { block() }
        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) { pendingDelayed.add(delayMs to block) }
        override fun cancelPendingWork() { pendingDelayed.clear() }
        override fun shutdown(onWorkerCleanup: () -> Unit) { onWorkerCleanup() }
        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? = handleFactory(callbacks)
        override fun lastProbeDiagnostics(): ObdProbeDiagnostics = probeDiag
        override fun logWarn(message: String) { warnings.add(message) }
        fun fireNextDelayed(): Boolean {
            if (pendingDelayed.isEmpty()) return false
            val (_, task) = pendingDelayed.removeAt(0)
            task()
            return true
        }
    }

    private fun sampleDiagInput(prefsHealthy: Boolean = true): HealthDiagnosticsInput = HealthDiagnosticsInput(
        hasGpsFix = true,
        satellitesUsed = 9,
        hasLocationPermission = true,
        obdEnabled = true,
        obdConnected = false,
        obdPermissionDenied = false,
        mbtilesCode = MbtilesDiagnosticCode.OK,
        externalMbtilesTileCount = 100,
        notifListenerBound = true,
        isLowRamDevice = false,
        fmRadioAvailable = true,
        audioMuted = false,
        canLightActive = true,
        prefsHealthy = prefsHealthy,
        backupExists = true
    )

    // -------------------------------------------------------------------------
    // 1. BUG-001: SupportReportExporter & HealthDiagnosticsSheet exception + re-entrancy
    // -------------------------------------------------------------------------
    @Test
    fun bug001_supportExportCoordinatorGuardsReentrancyCatchesSecurityExceptionAndRethrowsCancellation() = runBlocking {
        // 1) SupportReportExporter catches SecurityException cleanly
        val secExporter = SupportReportExporter { throw SecurityException("scoped /sdcard denied") }
        val secResult = secExporter.exportRedactedReport("3.0.4", 28, "YT5760B", sampleDiagInput())
        assertFalse("SecurityException must return success=false without crashing", secResult.success)
        assertTrue("Failure must provide user-facing Russian summary", secResult.summaryRu.isNotBlank())

        // 2) SupportReportExporter MUST rethrow CancellationException (never swallow cooperative cancellation)
        val cancelExporter = SupportReportExporter { throw CancellationException("export cancelled") }
        var caughtCancel = false
        try {
            cancelExporter.exportRedactedReport("3.0.4", 28, "YT5760B", sampleDiagInput())
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("SupportReportExporter must rethrow CancellationException", caughtCancel)

        // 3) HealthDiagnosticsSheet exposes pure-JVM SupportExportCoordinator with synchronous CAS re-entrancy guard
        val coordCls = runCatching { Class.forName("tools.hulauncher.ui.sheets.SupportExportCoordinator") }.getOrNull()
        assertNotNull("tools.hulauncher.ui.sheets.SupportExportCoordinator must exist for synchronous export re-entrancy guard", coordCls)
        val coord = coordCls!!.getDeclaredConstructor().newInstance()
        val tryStart = coordCls.declaredMethods.firstOrNull { it.name.startsWith("tryAcquire") && it.parameterCount == 0 }
        val finish = coordCls.declaredMethods.firstOrNull { it.name.startsWith("release") && it.parameterCount == 0 }
        val executeSafe = coordCls.declaredMethods.firstOrNull { it.name.startsWith("executeExportSafely") }
        assertNotNull("SupportExportCoordinator.tryAcquire must exist", tryStart)
        assertNotNull("SupportExportCoordinator.release must exist", finish)
        assertNotNull("SupportExportCoordinator.executeExportSafely must exist", executeSafe)

        // Synchronous CAS guard blocks rapid double-tap before coroutine/recomposition settles
        assertTrue("First tryAcquire must succeed", tryStart!!.invoke(coord) as Boolean)
        assertFalse("Second concurrent tryAcquire must be rejected synchronously", tryStart.invoke(coord) as Boolean)
        finish!!.invoke(coord)
        assertTrue("After release, tryAcquire must succeed again", tryStart.invoke(coord) as Boolean)
        finish.invoke(coord)

        // Concurrent coroutine run + SecurityException catch + CancellationException rethrow via HealthDiagnosticsSheet
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val invocations = AtomicInteger(0)
        val firstRun = async(Dispatchers.Default) {
            if (!((tryStart.invoke(coord) as Boolean))) return@async null
            try {
                invocations.incrementAndGet()
                started.complete(Unit)
                gate.await()
                "Отчёт сохранён"
            } finally {
                finish.invoke(coord)
            }
        }
        withTimeout(3_000L) { started.await() }
        assertFalse("Concurrent tap while export in flight must be rejected", tryStart.invoke(coord) as Boolean)
        gate.complete(Unit)
        assertEquals("Отчёт сохранён", withTimeout(3_000L) { firstRun.await() })
        assertEquals(1, invocations.get())

        val sheetSrc = readMainSource("tools/hulauncher/ui/sheets/HealthDiagnosticsSheet.kt")
        assertTrue("HealthDiagnosticsSheet must wire SupportExportCoordinator", sheetSrc.contains("SupportExportCoordinator"))
    }

    // -------------------------------------------------------------------------
    // 2. BUG-058: SavedPlaces Delete-Undo capacity-full handling
    // -------------------------------------------------------------------------
    @Test
    fun bug058_savedPlaceDeleteUndoRejectsSilentDropWhenCapacityRefilledToMax() {
        val deleted = SavedPlace("p_del", "Гараж", 55.35, 86.08, SavedPlaceIcon.GARAGE)
        val ctrl = DestructiveUndoController<SavedPlaceUndoSnapshot>(6_000L)
        ctrl.record(DestructiveUndoKind.SAVED_PLACE_DELETE, SavedPlaceUndoSnapshot(deleted), "Удалено: Гараж", 1_000L)

        val fullEight = (1..SavedPlacesCatalog.MAX_PLACES).map { idx ->
            SavedPlace("p_$idx", "Место $idx", 55.35 + idx * 0.001, 86.08 + idx * 0.001, SavedPlaceIcon.PIN)
        }
        // Must NEVER silently return the unchanged 8-item list without the deleted place
        val restored = restoreSavedPlaceFromUndo(ctrl, 2_000L, fullEight)
        assertNull("restoreSavedPlaceFromUndo must return null instead of silently dropping deleted place at 8/8 capacity", restored)

        val helperCls = Class.forName("tools.hulauncher.ui.theme.DestructiveInteractionKt")
        val resolveFn = helperCls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveSavedPlaceUndoRestore") && it.parameterCount == 3
        }
        assertNotNull("DestructiveInteractionKt.resolveSavedPlaceUndoRestore must exist", resolveFn)

        val ctrlFull = DestructiveUndoController<SavedPlaceUndoSnapshot>(6_000L)
        ctrlFull.record(DestructiveUndoKind.SAVED_PLACE_DELETE, SavedPlaceUndoSnapshot(deleted), "Удалено: Гараж", 1_000L)
        val fullOutcome = resolveFn!!.invoke(null, ctrlFull, 2_000L, fullEight)!!
        assertTrue("Expected CapacityFull outcome at 8/8, got ${fullOutcome.javaClass.simpleName}", fullOutcome.javaClass.simpleName == "CapacityFull")
        val noticeText = fullOutcome.javaClass.getMethod("getNoticeRu").invoke(fullOutcome) as String
        assertTrue("CapacityFull notice must mention 8-place limit and place name, got: $noticeText", noticeText.contains("8") && noticeText.contains("Гараж"))

        val ctrlRoom = DestructiveUndoController<SavedPlaceUndoSnapshot>(6_000L)
        ctrlRoom.record(DestructiveUndoKind.SAVED_PLACE_DELETE, SavedPlaceUndoSnapshot(deleted), "Удалено: Гараж", 1_000L)
        val okOutcome = resolveFn.invoke(null, ctrlRoom, 2_000L, fullEight.take(7))!!
        assertTrue("Expected Restored outcome at 7/8, got ${okOutcome.javaClass.simpleName}", okOutcome.javaClass.simpleName == "Restored")

        val overlaySrc = readMainSource("tools/hulauncher/ui/screens/SavedPlacesOverlay.kt")
        assertTrue("SavedPlacesOverlay must clear delete-undo when capacity reaches MAX_PLACES", overlaySrc.contains("MAX_PLACES") && overlaySrc.contains("placeUndoCtrl.clear()"))
    }

    // -------------------------------------------------------------------------
    // 3. BUG-059: FuelEconomyTab remember() keys include obd.speedKmh & obd.hasLiveReadings
    // -------------------------------------------------------------------------
    @Test
    fun bug059_fuelEconomyTabMemoKeyIncludesObdSpeedAndHasLiveReadings() {
        val sheetCls = Class.forName("tools.hulauncher.ui.sheets.ObdDtcAndFuelSheetKt")
        val buildKey = sheetCls.declaredMethods.firstOrNull {
            it.name.startsWith("buildFuelInstantMemoKey") && it.parameterCount == 3
        }
        assertNotNull("ObdDtcAndFuelSheetKt.buildFuelInstantMemoKey must exist", buildKey)

        val cal = FuelCalibration(displacementLiters = 1.6)
        val idleLive = ObdLiveState(
            enabled = true, status = ObdConnectionStatus.CONNECTED,
            rpm = 2000, intakeMapKpa = 55, intakeTempC = 25, speedKmh = 0
        )
        val movingLive = idleLive.copy(speedKmh = 60)
        val disconnected = movingLive.copy(status = ObdConnectionStatus.SEARCHING)

        val keyIdle = buildKey!!.invoke(null, idleLive, 0.0, cal)!!
        val keyMoving = buildKey.invoke(null, movingLive, 0.0, cal)!!
        val keyDisconnected = buildKey.invoke(null, disconnected, 0.0, cal)!!

        assertNotEquals("Memo key MUST change when obd.speedKmh changes", keyIdle, keyMoving)
        assertNotEquals("Memo key MUST change when obd.hasLiveReadings transitions true->false", keyMoving, keyDisconnected)

        val idleFuel = idleLive.estimateFuelReading(0.0, cal)
        val movingFuel = movingLive.estimateFuelReading(0.0, cal)
        val discFuel = disconnected.estimateFuelReading(0.0, cal)
        assertNotNull(idleFuel); assertNull("Idle speed 0 should have null L/100km", idleFuel!!.litersPer100Km)
        assertNotNull(movingFuel); assertNotNull("OBD speed 60 km/h must immediately yield non-null L/100km", movingFuel!!.litersPer100Km)
        assertNull("Disconnected OBD must yield null instant fuel reading", discFuel)

        val sheetSrc = readMainSource("tools/hulauncher/ui/sheets/ObdDtcAndFuelSheet.kt")
        val fuelTabSrc = sheetSrc.substring(sheetSrc.indexOf("private fun FuelEconomyTab("))
        val rememberLine = fuelTabSrc.lines().firstOrNull { "remember(" in it && "intakeMapKpa" in it } ?: ""
        assertTrue(
            "FuelEconomyTab remember() must include obd.speedKmh and obd.hasLiveReadings (or buildFuelInstantMemoKey), got: $rememberLine",
            ("obd.speedKmh" in rememberLine && "obd.hasLiveReadings" in rememberLine) || "buildFuelInstantMemoKey(" in fuelTabSrc
        )
    }

    // -------------------------------------------------------------------------
    // 4. CONCURRENCY-041: Real PrefsStore health + NOFOLLOW regular-file backup probe
    // -------------------------------------------------------------------------
    @Test
    fun concurrency041_prefsHealthWiredIntoDiagnosticsAndBackupProbeRejectsSymlinkAndDir() {
        val tmpDir = Files.createTempDirectory("l5_conc041_").toFile()
        try {
            val failFlag = AtomicBoolean(true)
            val sp = ControllablePrefs(failFlag)
            val store = PrefsStore(FakeFilesContext(tmpDir, sp))

            val isHealthyFn = PrefsStore::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("isPrefsHealthy") && it.parameterCount == 0
            }
            assertNotNull("PrefsStore must expose isPrefsHealthy() tracking real commit failures", isHealthyFn)

            store.updatePrefs { it.copy(vehicleName = "Lacetti") }
            PrefsStore.flushPendingBackgroundCommits()
            assertFalse("PrefsStore.isPrefsHealthy() must report false after commit()==false", isHealthyFn!!.invoke(store) as Boolean)

            failFlag.set(false)
            store.updatePrefs { it.copy(vehicleName = "Lacetti SW") }
            PrefsStore.flushPendingBackgroundCommits()
            assertTrue("PrefsStore.isPrefsHealthy() must recover to true after successful commit", isHealthyFn.invoke(store) as Boolean)

            // Tier2SheetHost.buildHealthDiagnosticsInput must accept real prefsHealthy (no hardcoded true)
            val hostCls = Class.forName("tools.hulauncher.ui.sheets.Tier2SheetHostKt")
            val buildInput = hostCls.declaredMethods.firstOrNull {
                it.name.startsWith("buildHealthDiagnosticsInput") && it.parameterCount >= 11
            }
            assertNotNull("Tier2SheetHostKt.buildHealthDiagnosticsInput must accept prefsHealthy parameter", buildInput)
            val args = arrayOfNulls<Any?>(buildInput!!.parameterCount)
            args[0] = TelemetryState(hasFix = true, satellitesUsed = 8)
            args[1] = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
            args[2] = false
            args[3] = TileEngineStatus(externalDiagnostic = MbtilesDiagnosticCode.OK, externalTileCount = 10)
            args[4] = MediaState(listenerConnected = true)
            args[5] = true
            args[6] = AudioVolumeState(8, 15, false, 8, 50)
            args[7] = true
            args[8] = false
            args[9] = true
            args[10] = false // prefsHealthy = false
            val diagInput = buildInput.invoke(null, *args) as HealthDiagnosticsInput
            assertFalse("buildHealthDiagnosticsInput must propagate prefsHealthy=false", diagInput.prefsHealthy)
            val storageItem = SubsystemHealthDiagnostics.evaluate(diagInput).first { it.id == "storage" }
            assertEquals(HealthStatus.WARN, storageItem.status)
            assertFalse("Unhealthy prefs must NEVER print 'Настройки в норме'", storageItem.detailRu.contains("Настройки в норме"))

            // NOFOLLOW regular-file backup probe must reject directories and symlinks named backup.json
            val probeFn = hostCls.declaredMethods.firstOrNull {
                it.name.startsWith("probeRegularBackupFileNoFollow") && it.parameterCount == 1
            }
            assertNotNull("Tier2SheetHostKt.probeRegularBackupFileNoFollow(File) must exist", probeFn)

            val missingFile = File(tmpDir, "missing/backup.json")
            assertFalse("Missing backup must return false", probeFn!!.invoke(null, missingFile) as Boolean)

            val dirAsBackup = File(tmpDir, "dir_case/backup.json").apply { mkdirs() }
            assertFalse("Directory named backup.json MUST be rejected", probeFn.invoke(null, dirAsBackup) as Boolean)

            val regularBackup = File(tmpDir, "ok_case/backup.json").apply {
                parentFile!!.mkdirs()
                writeText("{\"schemaVersion\":4}", StandardCharsets.UTF_8)
            }
            assertTrue("Regular non-symlink backup.json must return true", probeFn.invoke(null, regularBackup) as Boolean)

            val symParent = File(tmpDir, "sym_case").apply { mkdirs() }
            val symBackup = File(symParent, "backup.json")
            val symCreated = runCatching {
                Files.createSymbolicLink(symBackup.toPath(), regularBackup.toPath())
                true
            }.getOrDefault(false)
            if (symCreated) {
                assertFalse("Symlinked backup.json MUST be rejected", probeFn.invoke(null, symBackup) as Boolean)
            }
        } finally {
            PrefsCommitCoordinator.flush()
            tmpDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 5. PERF-020: Zero Main-Thread filesystem syscalls in Tier2SheetHost composition
    // -------------------------------------------------------------------------
    @Test
    fun perf020_tier2SheetHostMovesBackupProbeOffComposeMainThreadOntoDispatchersIo() {
        val hostSrc = stripComments(readMainSource("tools/hulauncher/ui/sheets/Tier2SheetHost.kt"))
        val healthBranchStart = hostSrc.indexOf("Tier2SheetKind.HEALTH_DIAGNOSTICS ->")
        val nextBranchStart = hostSrc.indexOf("Tier2SheetKind.AUDIO_AND_APPS ->", healthBranchStart)
        assertTrue(healthBranchStart > 0 && nextBranchStart > healthBranchStart)
        val healthBranch = hostSrc.substring(healthBranchStart, nextBranchStart)

        assertFalse(
            "HEALTH_DIAGNOSTICS composition must NOT synchronously probe storage via readPlatformDiagFlags()",
            healthBranch.contains("readPlatformDiagFlags(")
        )
        assertTrue(
            "HEALTH_DIAGNOSTICS must probe backup availability asynchronously on Dispatchers.IO",
            healthBranch.contains("Dispatchers.IO") &&
                (healthBranch.contains("produceState") || healthBranch.contains("LaunchedEffect"))
        )
    }

    // -------------------------------------------------------------------------
    // 6. UX-005: Observable 60s Backup Restore Undo backed by BackupRotationManager
    // -------------------------------------------------------------------------
    @Test
    fun ux005_backupRestoreUndoStatePersistsAcrossTabSwitchAndCustomizerReopen() {
        val tmpDir = Files.createTempDirectory("l5_ux005_").toFile()
        try {
            val clock = AtomicLong(10_000L)
            val failFlag = AtomicBoolean(false)
            val sp = ControllablePrefs(failFlag)
            val backupFile = File(tmpDir, "backup.json")
            val ctor2 = PrefsStore::class.java.declaredConstructors.first { !it.isSynthetic && it.parameterCount == 2 }
            ctor2.isAccessible = true
            val store = ctor2.newInstance(
                FakeFilesContext(tmpDir, sp),
                { listOf(backupFile to false) }
            ) as PrefsStore

            val mgr = BackupRotationManager(nowMonoMs = { clock.get() })
            val flowGetter = BackupRotationManager::class.java.declaredMethods.firstOrNull {
                it.name == "getUndoExpiresAtMonoMs" && it.parameterCount == 0
            }
            val remFn = BackupRotationManager::class.java.declaredMethods.firstOrNull {
                it.name == "remainingUndoMs" && it.parameterCount == 0
            }
            assertNotNull("BackupRotationManager must expose observable undoExpiresAtMonoMs StateFlow", flowGetter)
            assertNotNull("BackupRotationManager must expose remainingUndoMs()", remFn)

            val expiresFlow = flowGetter!!.invoke(mgr)!!
            val getValueFn = expiresFlow.javaClass.getMethod("getValue")
            assertEquals(0L, getValueFn.invoke(expiresFlow) as Long)
            assertEquals(0L, remFn!!.invoke(mgr) as Long)

            store.updatePrefs { it.copy(vehicleName = "BeforeBackup") }
            PrefsStore.flushPendingBackgroundCommits()
            assertTrue(mgr.exportWithRotation(store, listOf(backupFile to false)).isSuccess)

            store.updatePrefs { it.copy(vehicleName = "AfterExport") }
            PrefsStore.flushPendingBackgroundCommits()
            val imported = mgr.importWithDiagnosticsAndUndo(store, listOf(backupFile to false))
            assertTrue(imported.isSuccess)
            assertEquals(70_000L, getValueFn.invoke(expiresFlow) as Long)
            assertEquals(60_000L, remFn.invoke(mgr) as Long)
            assertTrue(mgr.canUndoRestore())

            // Simulate tab switch / Customizer close and reopen 30s later
            clock.set(40_000L)
            assertEquals(30_000L, remFn.invoke(mgr) as Long)
            assertTrue("Undo must stay available across tab switch / reopen inside 60s window", mgr.canUndoRestore())

            // Past 60s monotonic window -> automatically expires
            clock.set(70_001L)
            assertEquals(0L, remFn.invoke(mgr) as Long)
            assertFalse("Undo must expire monotonically after 60s", mgr.canUndoRestore())
            assertEquals(0L, getValueFn.invoke(expiresFlow) as Long)

            val cardsSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/CustomizerSystemCards.kt"))
            val backupCard = cardsSrc.substring(cardsSrc.indexOf("fun BackupSettingsCard("))
            assertTrue(
                "BackupSettingsCard must observe BackupRotationManager undo state rather than purely local remember{false}",
                backupCard.contains("backupUndoExpiresAtMonoFlow") && backupCard.contains("remainingBackupUndoMs")
            )
        } finally {
            PrefsCommitCoordinator.flush()
            tmpDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 7. UX-017: SavedPlacesOverlay 48dp row, reachable Drive-Lock & monotonic undo
    // -------------------------------------------------------------------------
    @Test
    fun ux017_savedPlacesRowTarget48dpReachableDriveLockAndMonotonicUndo() {
        val src = stripComments(readMainSource("tools/hulauncher/ui/screens/SavedPlacesOverlay.kt"))
        assertFalse("SavedPlacesOverlay must NOT use wall-clock System.currentTimeMillis()", src.contains("currentTimeMillis"))

        val rowStart = src.indexOf("private fun SavedPlaceRow(")
        assertTrue(rowStart > 0)
        val rowBody = src.substring(rowStart)
        val primaryRowSection = rowBody.substring(0, rowBody.indexOf("На карту"))
        assertTrue(
            "SavedPlaceRow primary clickable Row must enforce heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)",
            primaryRowSection.contains("heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)")
        )

        val deleteSection = rowBody.substring(rowBody.indexOf("widthIn(min = 68.dp)"))
        assertFalse(
            "Delete button must remain reachable under driveLockActive so onDriveLockBlocked() fires instead of silent dead tap",
            deleteSection.contains("enabled = !driveLockActive")
        )
        assertTrue(
            "Delete button must style muted color under driveLockActive without Modifier.alpha()",
            deleteSection.contains("palette.textMuted") && !deleteSection.contains(".alpha(")
        )

        val captureBody = src.substring(src.indexOf("private fun SavedPlacesCaptureBar("), rowStart)
        assertTrue("BasicTextField must preserve enabled = !driveLockActive and readOnly = driveLockActive",
            captureBody.contains("enabled = !driveLockActive") && captureBody.contains("readOnly = driveLockActive"))
        assertTrue("SavedPlacesCaptureBar must render standstill strip when driveLockActive",
            captureBody.contains("if (driveLockActive)"))
    }

    // -------------------------------------------------------------------------
    // 8. UX-015: NightHighwayTelemetryPillsLeaf weather freshness & staleness
    // -------------------------------------------------------------------------
    @Test
    fun ux015_nightHighwayWeatherAppliesFreshnessGateAndStalenessIndicator() {
        val cls = Class.forName("tools.hulauncher.ui.screens.NightHighwayOverlayKt")
        val fn = cls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveNightHighwayWeatherDisplay") && it.parameterCount == 2
        }
        assertNotNull("NightHighwayOverlayKt.resolveNightHighwayWeatherDisplay must exist", fn)

        val nowMin = 30_000_000L
        val freshFreezing = WeatherInfo(
            tempC = -1, feelsLikeC = -4, minC = -5, maxC = 1, windKmh = 12,
            wmoCode = 71, conditionRu = "Снег", iconSymbol = "❄",
            updatedAtMs = (nowMin - 30L) * 60_000L, isOfflineCache = true
        )
        val staleFreezing = freshFreezing.copy(updatedAtMs = (nowMin - 400L) * 60_000L)

        val freshDisp = fn!!.invoke(null, freshFreezing, nowMin)!!
        assertFalse("30-min weather must be fresh", freshDisp.javaClass.getMethod("isStale").invoke(freshDisp) as Boolean)
        val freshText = freshDisp.javaClass.getMethod("getText").invoke(freshDisp) as String
        assertFalse("Fresh weather must not show 'устарело'", freshText.contains("устарело"))
        assertNotEquals(BlackIceRisk.NONE, freshDisp.javaClass.getMethod("getIceRisk").invoke(freshDisp))

        val staleDisp = fn.invoke(null, staleFreezing, nowMin)!!
        assertTrue("400-min weather must be marked stale", staleDisp.javaClass.getMethod("isStale").invoke(staleDisp) as Boolean)
        val staleText = staleDisp.javaClass.getMethod("getText").invoke(staleDisp) as String
        assertTrue("Stale weather must append 'устарело', got: $staleText", staleText.contains("устарело"))
        assertEquals(BlackIceRisk.NONE, staleDisp.javaClass.getMethod("getIceRisk").invoke(staleDisp))

        val cr = contrastRatio(DIM_SUBTLE_COLOR, DIM_PILL_BG)
        assertTrue("NightHighway subtle weather text must maintain >= 4.50:1 WCAG AA contrast (was $cr)", cr >= 4.50)
    }

    // -------------------------------------------------------------------------
    // 9. UX-016: AppDrawerOverlay MAX_PINNED (8) cap feedback
    // -------------------------------------------------------------------------
    @Test
    fun ux016_appDrawerPinStarEnforcesMaxPinnedCapFeedback() {
        val cls = Class.forName("tools.hulauncher.ui.screens.AppDrawerOverlayKt")
        val fn = cls.declaredMethods.firstOrNull {
            it.name.startsWith("isPinStarBlockedByCap") && it.parameterCount == 2
        }
        assertNotNull("AppDrawerOverlayKt.isPinStarBlockedByCap(isPinned, pinnedCount) must exist", fn)

        assertFalse("Unpinned app at 7/8 must be pinnable", fn!!.invoke(null, false, SettingsBackupCodec.MAX_PINNED - 1) as Boolean)
        assertTrue("Unpinned app at 8/8 must be blockedByCap", fn.invoke(null, false, SettingsBackupCodec.MAX_PINNED) as Boolean)
        assertFalse("Already pinned app at 8/8 must remain unpinnable", fn.invoke(null, true, SettingsBackupCodec.MAX_PINNED) as Boolean)

        val src = stripComments(readMainSource("tools/hulauncher/ui/screens/AppDrawerOverlay.kt"))
        assertTrue("AppDrawerOverlay must reference MAX_PINNED", src.contains("MAX_PINNED"))
        assertTrue("AppDrawerOverlay must show cap-reached notice text", src.contains("MAX_PINNED_REACHED_NOTICE_RU"))
        assertFalse("AppDrawerOverlay must not use Modifier.alpha()", src.contains(".alpha("))
    }

    // -------------------------------------------------------------------------
    // 10. UX-019: CustomizerSystemTab stale radio preset, OBD scroll & diagReason
    // -------------------------------------------------------------------------
    @Test
    fun ux019_customizerSystemTabRadioStaleCleanupObdScrollAndDiagReason() {
        val cls = Class.forName("tools.hulauncher.ui.screens.CustomizerSystemTabKt")
        val validPresetFn = cls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveValidEditingPreset") && it.parameterCount == 3
        }
        assertNotNull("CustomizerSystemTabKt.resolveValidEditingPreset must exist", validPresetFn)
        val presets = listOf(1005, 1018, 1043, 1058)
        assertNull("Stale editing preset absent from presets must clear to null", validPresetFn!!.invoke(null, 1023, presets, false))
        assertNull("Drive-Lock active must clear editing preset to null", validPresetFn.invoke(null, 1018, presets, true))
        assertEquals(1018, validPresetFn.invoke(null, 1018, presets, false))

        // Preserve existing 5-arg overload AND test new 7-arg ObdDiagReason-aware overload
        val legacyPres = resolveObdSettingsStatusPresentation(true, false, ObdConnectionStatus.SEARCHING, "", "")
        assertFalse(legacyPres.isPermissionDenied)

        val richPresFn = cls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveObdSettingsStatusPresentation") && it.parameterCount == 7
        }
        assertNotNull("CustomizerSystemTabKt 7-arg resolveObdSettingsStatusPresentation must exist", richPresFn)
        val classicPres = richPresFn!!.invoke(
            null, true, false, ObdConnectionStatus.UNAVAILABLE, "", "", ObdDiagReason.CLASSIC_ONLY_ADAPTER, 0
        )!!
        val classicDetail = classicPres.javaClass.getMethod("getDetailText").invoke(classicPres) as String
        assertTrue("Detail must surface CLASSIC_ONLY_ADAPTER causeRu, got: $classicDetail", classicDetail.contains(ObdDiagReason.CLASSIC_ONLY_ADAPTER.causeRu))
        assertTrue(
            "CLASSIC_ONLY_ADAPTER must enable Bluetooth Settings action",
            classicPres.javaClass.getMethod("getShowBluetoothSettingsAction").invoke(classicPres) as Boolean
        )

        val gattPres = richPresFn.invoke(
            null, true, false, ObdConnectionStatus.SEARCHING, "OBD BLE", "", ObdDiagReason.GATT_CONNECT_FAILED, 133
        )!!
        val gattDetail = gattPres.javaClass.getMethod("getDetailText").invoke(gattPres) as String
        assertTrue("GATT failure must surface causeRu and status 133, got: $gattDetail",
            gattDetail.contains(ObdDiagReason.GATT_CONNECT_FAILED.causeRu) && gattDetail.contains("133"))

        val tabSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/CustomizerSystemTab.kt"))
        val obdCard = tabSrc.substring(tabSrc.indexOf("private fun ObdLiveSettingsCard("), tabSrc.indexOf("private fun RadioPresetLabelsCard("))
        assertTrue("ObdLiveSettingsCard action pills must scroll/wrap cleanly in horizontalScroll", obdCard.contains("horizontalScroll("))
        assertTrue("ObdLiveSettingsCard must surface Bluetooth Settings CTA", obdCard.contains("Настройки BT"))
    }

    // -------------------------------------------------------------------------
    // 11. UX-020: TripHistorySheet parked-pin hold & ObdDtcAndFuelSheet fill-up header + 48dp Clear
    // -------------------------------------------------------------------------
    @Test
    fun ux020_tripHistoryParkedPinHoldAndObdFillupHeaderCountAnd48dpClear() {
        val sheetCls = Class.forName("tools.hulauncher.ui.sheets.ObdDtcAndFuelSheetKt")
        val headerFn = sheetCls.declaredMethods.firstOrNull {
            it.name.startsWith("formatFillupHistoryHeaderRu") && it.parameterCount == 2
        }
        assertNotNull("ObdDtcAndFuelSheetKt.formatFillupHistoryHeaderRu(totalCount, maxShown) must exist", headerFn)
        assertEquals("История заправок (5)", headerFn!!.invoke(null, 5, 8) as String)
        assertEquals("История заправок (показано 8 из 12)", headerFn.invoke(null, 12, 8) as String)

        val obdSheetSrc = stripComments(readMainSource("tools/hulauncher/ui/sheets/ObdDtcAndFuelSheet.kt"))
        val clearIdx = obdSheetSrc.indexOf("Очистить заправки, удерживайте 1 секунду")
        assertTrue(clearIdx > 0)
        val clearWindow = obdSheetSrc.substring(maxOf(0, clearIdx - 600), minOf(obdSheetSrc.length, clearIdx + 400))
        assertTrue("Clear fill-ups button must use PRIMARY_TOUCH_MIN_DP (48dp)", clearWindow.contains("PRIMARY_TOUCH_MIN_DP"))
        assertFalse("Clear fill-ups button must not stay at 44dp COMPACT_TOUCH_MIN_DP", clearWindow.contains("COMPACT_TOUCH_MIN_DP"))

        val tripSrc = stripComments(readMainSource("tools/hulauncher/ui/sheets/TripHistorySheet.kt"))
        val pinIdx = tripSrc.indexOf("Сбросить метку парковки, удерживайте 1 секунду")
        assertTrue(pinIdx > 0)
        val pinWindow = tripSrc.substring(maxOf(0, pinIdx - 500), minOf(tripSrc.length, pinIdx + 500))
        assertTrue("ParkedPinCard Clear must use destructiveHoldClickable + DESTRUCTIVE_HOLD_DURATION_MS",
            pinWindow.contains("destructiveHoldClickable(") && pinWindow.contains("DESTRUCTIVE_HOLD_DURATION_MS"))
        assertTrue("ParkedPinCard Clear must use PRIMARY_TOUCH_MIN_DP and guard driveLockActive",
            pinWindow.contains("PRIMARY_TOUCH_MIN_DP") && pinWindow.contains("driveLockActive"))
    }

    // -------------------------------------------------------------------------
    // 12. UX-101: Truthful OBD Diagnostics, MBTiles Codes & PII Redaction
    // -------------------------------------------------------------------------
    @Test
    fun ux101_truthfulObdDiagnosticsAllDiagReasonsMbtilesCodesAndPiiRedaction() {
        // Part A: All 5 remaining ObdBleManager failAndRetryOnWorker sites propagate typed ObdDiagReason
        fun runObdFailureScenario(
            discoverRet: Boolean = true,
            triggerDiscoveryTimeout: Boolean = false,
            notifyRet: NotifyEnableResult = NotifyEnableResult.NO_CCCD,
            writeRet: Boolean = true,
            writeThrows: Boolean = false
        ): ObdLiveState {
            var capturedCb: ObdGattCallbacks? = null
            var capturedHandle: ObdGattHandle? = null
            val rt = ManualObdRuntime { cb ->
                capturedCb = cb
                val h = object : ObdGattHandle {
                    override fun discoverServices(): Boolean = discoverRet
                    override fun resolveUart(): Boolean = true
                    override fun enableNotifications(): NotifyEnableResult = notifyRet
                    override fun writeCommand(bytes: ByteArray): Boolean {
                        if (writeThrows) throw RuntimeException("BLE write boom")
                        return writeRet
                    }
                    override fun close() {}
                }
                capturedHandle = h
                h to "OBD BLE"
            }
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            try {
                assertTrue(rt.fireNextDelayed()) // initial connect
                capturedCb!!.onConnectionStateChange(capturedHandle!!, ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
                if (discoverRet && triggerDiscoveryTimeout) {
                    assertTrue(rt.fireNextDelayed()) // service discovery timeout
                } else if (discoverRet) {
                    capturedCb!!.onServicesDiscovered(capturedHandle!!, ObdBleManager.GATT_SUCCESS)
                    if (notifyRet == NotifyEnableResult.NO_CCCD) {
                        assertTrue(rt.fireNextDelayed()) // triggers writeCommand
                    }
                }
                return mgr.state.value
            } finally {
                mgr.close()
            }
        }

        assertEquals(
            "discoverServices()==false must emit GATT_CONNECT_FAILED",
            ObdDiagReason.GATT_CONNECT_FAILED,
            runObdFailureScenario(discoverRet = false).diagReason
        )
        assertEquals(
            "service discovery timeout must emit INIT_TIMEOUT",
            ObdDiagReason.INIT_TIMEOUT,
            runObdFailureScenario(discoverRet = true, triggerDiscoveryTimeout = true).diagReason
        )
        assertEquals(
            "NotifyEnableResult.FAILED must emit GATT_CONNECT_FAILED",
            ObdDiagReason.GATT_CONNECT_FAILED,
            runObdFailureScenario(notifyRet = NotifyEnableResult.FAILED).diagReason
        )
        assertEquals(
            "writeCommand()==false must emit GATT_CONNECT_FAILED",
            ObdDiagReason.GATT_CONNECT_FAILED,
            runObdFailureScenario(writeRet = false).diagReason
        )
        assertEquals(
            "writeCommand() throw must emit GATT_CONNECT_FAILED",
            ObdDiagReason.GATT_CONNECT_FAILED,
            runObdFailureScenario(writeThrows = true).diagReason
        )

        // Part B: ObdMetricsSlice carries diagReason + ObdGaugesWidget hybrid header status
        val slice = ObdMetricFormatter.projectSlice(
            ObdLiveState(enabled = true, status = ObdConnectionStatus.UNAVAILABLE, diagReason = ObdDiagReason.NO_BONDED_ADAPTER),
            tools.hulauncher.domain.WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            includeHeader = true
        )
        val sliceDiagGetter = slice.javaClass.declaredMethods.firstOrNull { it.name == "getDiagReason" }
        assertNotNull("ObdMetricsSlice must propagate diagReason", sliceDiagGetter)
        assertEquals(ObdDiagReason.NO_BONDED_ADAPTER, sliceDiagGetter!!.invoke(slice))

        val gaugesCls = Class.forName("tools.hulauncher.ui.components.ObdGaugesWidgetKt")
        val hybridStatusFn = gaugesCls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveObdHybridHeaderStatus") && it.parameterCount == 1
        }
        assertNotNull("ObdGaugesWidgetKt.resolveObdHybridHeaderStatus must exist for hybrid disconnected badge", hybridStatusFn)
        val hybridBadge = hybridStatusFn!!.invoke(null, slice) as? String
        assertTrue("Hybrid header status must surface diagReason.causeRu, got: $hybridBadge",
            hybridBadge != null && hybridBadge.contains(ObdDiagReason.NO_BONDED_ADAPTER.causeRu))

        // Part C: Safe ACTION_BLUETOOTH_SETTINGS fallback policy
        val btFn = LacettiAppPolicies::class.java.declaredMethods.firstOrNull {
            it.name == "executeOpenBluetoothSettings" && it.parameterCount == 3
        }
        assertNotNull("LacettiAppPolicies.executeOpenBluetoothSettings must exist", btFn)
        var noticeMsg: String? = null
        val fallbackFalse = btFn!!.invoke(
            LacettiAppPolicies,
            { false },
            { false },
            { msg: String -> noticeMsg = msg }
        ) as Boolean
        assertFalse(fallbackFalse)
        assertTrue("Stripped ROM fallback must post Russian notice", !noticeMsg.isNullOrBlank())

        // Part D: Distinct MBTiles diagnostic codes (WAL_UNSUPPORTED, OVERSIZE_ARCHIVE, INSUFFICIENT_SPACE, EMPTY_TILES)
        val codeNames = MbtilesDiagnosticCode.entries.map { it.name }.toSet()
        for (req in listOf("EMPTY_TILES", "WAL_UNSUPPORTED", "OVERSIZE_ARCHIVE", "INSUFFICIENT_SPACE")) {
            assertTrue("MbtilesDiagnosticCode must include $req", req in codeNames)
        }
        val tmpDir = Files.createTempDirectory("l5_ux101_mbt_").toFile()
        try {
            val ctx = FakeFilesContext(tmpDir, ControllablePrefs(AtomicBoolean(false)))
            val walFile = File(tmpDir, "wal.mbtiles").apply { writeBytes(createValidSqliteHeaderBytes(walMode = true)) }
            val walStorage = MbtilesStorage(ctx, externalCandidatesProvider = { listOf(walFile) })
            try {
                walStorage.probeExternal(true)
                assertEquals("WAL_UNSUPPORTED", walStorage.externalDiagnosticCode.name)
            } finally {
                walStorage.close()
            }

            val bigFile = File(tmpDir, "big.mbtiles").apply { writeBytes(createValidSqliteHeaderBytes(walMode = false, totalBytes = 4096)) }
            val oversizeStorage = MbtilesStorage(
                ctx,
                externalCandidatesProvider = { listOf(bigFile) },
                maxExternalBytes = 1024L
            )
            try {
                oversizeStorage.probeExternal(true)
                assertEquals("OVERSIZE_ARCHIVE", oversizeStorage.externalDiagnosticCode.name)
            } finally {
                oversizeStorage.close()
            }

            val okFile = File(tmpDir, "lowspace.mbtiles").apply { writeBytes(createValidSqliteHeaderBytes(walMode = false, totalBytes = 4096)) }
            val lowSpaceStorage = MbtilesStorage(
                ctx,
                externalCandidatesProvider = { listOf(okFile) },
                freeSpaceProvider = { 0L }
            )
            try {
                lowSpaceStorage.probeExternal(true)
                assertEquals("INSUFFICIENT_SPACE", lowSpaceStorage.externalDiagnosticCode.name)
            } finally {
                lowSpaceStorage.close()
            }
        } finally {
            tmpDir.deleteRecursively()
        }

        // Part E: PII redaction (IPv4, IPv6, hyphen-MAC without mangling version or HH:MM:SS) & SupportReport metadata
        val sample = "v3.0.4 at 12:34:56 ipv4=192.168.43.10 ipv6=2001:db8::1 link=fe80::1ff:fe23:4567:890a mac=AA-BB-CC-DD-EE-FF"
        val redacted = SubsystemHealthDiagnostics.redactPii(sample)
        assertTrue("Version 3.0.4 must survive PII redaction: $redacted", "3.0.4" in redacted)
        assertTrue("Timestamp 12:34:56 must survive PII redaction: $redacted", "12:34:56" in redacted)
        assertFalse("IPv4 must be redacted: $redacted", "192.168.43.10" in redacted)
        assertFalse("IPv6 must be redacted: $redacted", "2001:db8::1" in redacted)
        assertFalse("Link-local IPv6 must be redacted: $redacted", "fe80::1ff" in redacted)
        assertFalse("Hyphen MAC must be redacted: $redacted", "AA-BB-CC-DD-EE-FF" in redacted)

        val tmpRepDir = Files.createTempDirectory("l5_ux101_rep_").toFile()
        try {
            val reportFile = File(tmpRepDir, SupportReportExporter.REPORT_FILENAME)
            val exporter = SupportReportExporter { listOf(reportFile to false) }
            val res = exporter.exportRedactedReport("3.0.4", 28, "YT5760B", sampleDiagInput())
            assertTrue(res.success)
            assertTrue("Support report must include UTC timestamp", res.redactedText.contains("UTC:") || res.redactedText.contains("Z"))
            assertTrue("Support report must include low_ram flag", res.redactedText.contains("low_ram"))
            assertTrue("Support report must include Map Tier", res.redactedText.contains("Map Tier"))
            assertTrue("Support report must include OBD Diag", res.redactedText.contains("OBD Diag"))
        } finally {
            tmpRepDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 13. UX-103: SavedFlashSource, GPS copy, Home-unset notice, OSAGO hold, Trip Undo
    // -------------------------------------------------------------------------
    @Test
    fun ux103_savedPlacesFlashGpsCopyHomeNoticeOsagoHoldAndTripUndoPreservation() {
        // SavedFlashSource & GPS-aware empty copy in ui/theme/CockpitUiHelpers.kt
        val helpersCls = runCatching { Class.forName("tools.hulauncher.ui.theme.CockpitUiHelpersKt") }.getOrNull()
        assertNotNull("tools.hulauncher.ui.theme.CockpitUiHelpersKt must exist", helpersCls)
        val flashCls = runCatching { Class.forName("tools.hulauncher.ui.theme.SavedFlashSource") }.getOrNull()
        assertNotNull("tools.hulauncher.ui.theme.SavedFlashSource enum must exist", flashCls)
        val flashNames = flashCls!!.enumConstants!!.map { (it as Enum<*>).name }.toSet()
        assertEquals(setOf("NONE", "HERE", "FINISH"), flashNames)

        val emptyCopyFn = helpersCls!!.declaredMethods.firstOrNull {
            it.name.startsWith("resolveSavedPlacesEmptyCopy") && it.parameterCount == 2
        }
        assertNotNull("resolveSavedPlacesEmptyCopy(hasValidFix, satellitesVisible) must exist", emptyCopyFn)
        val searchingCopy = emptyCopyFn!!.invoke(null, false, 5) as String
        val noGpsCopy = emptyCopyFn.invoke(null, false, 0) as String
        assertTrue("Searching state must say 'Поиск GPS' and explain Share->Сохранить финиш: $searchingCopy",
            searchingCopy.contains("Поиск GPS") && searchingCopy.contains("Сохранить финиш"))
        assertTrue("No-GPS state must say 'Нет GPS' and explain Share->Сохранить финиш: $noGpsCopy",
            noGpsCopy.contains("Нет GPS") && noGpsCopy.contains("Сохранить финиш"))

        // routeToHomeOrOpen emits CockpitNotice when Home is unset
        val homeRouteFn = LacettiRootBridge::class.java.declaredMethods.firstOrNull {
            it.name == "executeRouteToHomeOrOpen" && it.parameterCount == 3
        }
        assertNotNull("LacettiRootBridge.executeRouteToHomeOrOpen must exist", homeRouteFn)
        var openedPlaces = false
        var homeNotice: String? = null
        val routed = homeRouteFn!!.invoke(
            LacettiRootBridge,
            { false },
            { openedPlaces = true },
            { msg: String -> homeNotice = msg }
        ) as Boolean
        assertFalse(routed)
        assertTrue("Unset Home must open SavedPlaces", openedPlaces)
        assertTrue("Unset Home must post a Russian CockpitNotice", !homeNotice.isNullOrBlank() && homeNotice!!.contains("Дом"))

        // OSAGO clear protected by destructiveHoldClickable + item-named reset & undo chips
        val maintCls = Class.forName("tools.hulauncher.ui.screens.CustomizerMaintenanceCardKt")
        val resetLblFn = maintCls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveMaintenanceResetChipLabel") && it.parameterCount == 2
        }
        val undoLblFn = maintCls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveMaintenanceUndoChipLabel") && it.parameterCount == 1
        }
        assertNotNull("resolveMaintenanceResetChipLabel must exist", resetLblFn)
        assertNotNull("resolveMaintenanceUndoChipLabel must exist", undoLblFn)
        assertTrue((resetLblFn!!.invoke(null, MaintenanceItemKind.GRM, null) as String).contains("ГРМ"))
        assertTrue((undoLblFn!!.invoke(null, "ОСАГО") as String).contains("ОСАГО"))

        val maintSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/CustomizerMaintenanceCard.kt"))
        val osagoBody = maintSrc.substring(maintSrc.indexOf("private fun OsagoControlsRow("))
        assertTrue("OSAGO clear button must use destructiveHoldClickable", osagoBody.contains("destructiveHoldClickable("))

        // TripComputerWidget preserves unexpired Undo across CycleTripMode + distinct narrow 'Отм.' Undo cue
        val tripSrc = stripComments(readMainSource("tools/hulauncher/ui/components/TripComputerWidget.kt"))
        val modeEffectStart = tripSrc.indexOf("LaunchedEffect(mode)")
        val modeEffectEnd = tripSrc.indexOf("}", modeEffectStart)
        val modeEffectBody = tripSrc.substring(modeEffectStart, modeEffectEnd + 1)
        assertFalse("LaunchedEffect(mode) must NOT wipe oilUndoCtrl on accidental CycleTripMode tap", modeEffectBody.contains("oilUndoCtrl.clear()"))
        assertFalse("LaunchedEffect(mode) must NOT wipe tripUndoCtrl on accidental CycleTripMode tap", modeEffectBody.contains("tripUndoCtrl.clear()"))

        // Preserve Phase42UiComponentsTest contract: ultraNarrow label stays ""
        assertEquals("", resolveTripResetChipDisplay("Удерж. 1с", TripCardMode.TRIP, ultraNarrow = true).label)
        val navBannerCls = Class.forName("tools.hulauncher.ui.components.NavHudBannerKt")
        val undoTextFn = navBannerCls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveUndoChipDisplayText") && it.parameterCount == 2
        }
        assertNotNull("NavHudBannerKt.resolveUndoChipDisplayText must exist", undoTextFn)
        assertEquals("Отм.", undoTextFn!!.invoke(null, "Отменить", true) as String)
        assertEquals("Отменить", undoTextFn.invoke(null, "Отменить", false) as String)
    }

    // -------------------------------------------------------------------------
    // 14. UX-105: 1-tap Audio Mute, 2-row Tools Grid, Contextual Sheets & Always-Reachable Places
    // -------------------------------------------------------------------------
    @Test
    fun ux105_oneTapAudioMute2RowToolsGridContextualSheetsAndAlwaysReachablePlaces() {
        assertEquals("QuickActionKind ABI must remain strictly 14 entries", 14, QuickActionKind.entries.size)
        assertEquals("Tier2SheetKind ABI must remain strictly 5 entries", 5, Tier2SheetKind.entries.size)

        val noticeSrc = stripComments(readMainSource("tools/hulauncher/ui/sheets/CockpitNoticePill.kt"))
        assertTrue("AudioMuteHeaderChipLeaf must be defined in CockpitNoticePill.kt", noticeSrc.contains("fun AudioMuteHeaderChipLeaf("))
        val muteFnStart = noticeSrc.indexOf("fun AudioMuteHeaderChipLeaf(")
        val muteBody = noticeSrc.substring(muteFnStart)
        assertTrue("AudioMuteHeaderChipLeaf must enforce PRIMARY_TOUCH_MIN_DP (48dp)", muteBody.contains("PRIMARY_TOUCH_MIN_DP"))

        val ambientSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/AmbientHorizonScreen.kt"))
        val nightSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/NightDriveScreen.kt"))
        val teyesSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/TeyesCockpitScreen.kt"))
        assertTrue("AmbientHorizonScreen must render AudioMuteHeaderChipLeaf", ambientSrc.contains("AudioMuteHeaderChipLeaf("))
        assertTrue("NightDriveScreen must render AudioMuteHeaderChipLeaf", nightSrc.contains("AudioMuteHeaderChipLeaf("))
        assertTrue("AmbientHorizonScreen must wire long-press OBD_DTC_FUEL", ambientSrc.contains("Tier2SheetKind.OBD_DTC_FUEL"))
        assertTrue("NightDriveScreen must wire long-press OBD_DTC_FUEL", nightSrc.contains("Tier2SheetKind.OBD_DTC_FUEL"))
        assertTrue("TeyesCockpitScreen BT rail tile must wire long-press AUDIO_AND_APPS", teyesSrc.contains("Tier2SheetKind.AUDIO_AND_APPS"))
        assertTrue("TeyesCockpitScreen OBD rail tile must wire long-press OBD_DTC_FUEL", teyesSrc.contains("Tier2SheetKind.OBD_DTC_FUEL"))
        assertTrue("TeyesCockpitScreen 'Места' tile must wire long-press RouteToHomePlace", teyesSrc.contains("DashboardAction.RouteToHomePlace"))

        // CockpitToolsQuickCard fixed non-scrolling 2-row equal-weight grid (all 5 sheets + Избранные места)
        val sysTabSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/CustomizerSystemTab.kt"))
        val toolsStart = sysTabSrc.indexOf("private fun CockpitToolsQuickCard(")
        val toolsEnd = sysTabSrc.indexOf("private fun MapsInfoRowLeaf(", toolsStart)
        val toolsBody = sysTabSrc.substring(toolsStart, toolsEnd)
        assertFalse("CockpitToolsQuickCard must NOT use horizontalScroll", toolsBody.contains("horizontalScroll("))
        assertTrue("CockpitToolsQuickCard must use equal-weight grid with 'Избранные места'",
            toolsBody.contains("Modifier.weight(1f)") && toolsBody.contains("Избранные места"))

        // Car Scanner fallback when not installed opens OBD_DTC_FUEL (unless Drive-Lock active)
        val fallbackFn = LacettiRootBridge::class.java.declaredMethods.firstOrNull {
            it.name == "resolveCarScannerLaunchFallback" && it.parameterCount == 2
        }
        assertNotNull("LacettiRootBridge.resolveCarScannerLaunchFallback must exist", fallbackFn)
        assertEquals(Tier2SheetKind.OBD_DTC_FUEL, fallbackFn!!.invoke(LacettiRootBridge, false, false))
        assertNull("Installed Car Scanner launch must NOT open sheet fallback", fallbackFn.invoke(LacettiRootBridge, true, false))
        assertNull("Drive-Lock must block OBD_DTC_FUEL fallback", fallbackFn.invoke(LacettiRootBridge, false, true))

        // Always-reachable SavedPlacesActionPill under activeNav != null + explicit HOME pill + MapStatusPillLeaf -> HEALTH_DIAGNOSTICS
        val mapCtrlSrc = stripComments(readMainSource("tools/hulauncher/ui/map/MapOverlayControls.kt"))
        val activeNavSection = mapCtrlSrc.substring(
            mapCtrlSrc.indexOf("if (activeNav != null)"),
            mapCtrlSrc.indexOf("} else when (val r = activeRoute)")
        )
        assertTrue("SavedPlacesActionPill must remain visible when activeNav != null", activeNavSection.contains("SavedPlacesActionPill("))
        assertTrue("MapOverlayControls must render explicit HomeRouteActionPill on idle non-compact map",
            mapCtrlSrc.contains("HomeRouteActionPill(") && mapCtrlSrc.contains("hasHomePlace"))
        assertTrue("MapTopOverlayLeaf must wire onOpenHealthDiagnostics", mapCtrlSrc.contains("onOpenHealthDiagnostics"))

        val tripWidgetSrc = stripComments(readMainSource("tools/hulauncher/ui/components/TripComputerWidget.kt"))
        val savedPlacesSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/SavedPlacesOverlay.kt"))
        val obdGaugesSrc = stripComments(readMainSource("tools/hulauncher/ui/components/ObdGaugesWidget.kt"))
        assertTrue("TripComputerWidget must expose onOpenTripHistory header trigger", tripWidgetSrc.contains("onOpenTripHistory"))
        assertTrue("SavedPlacesOverlay header must expose onOpenTripHistory pill", savedPlacesSrc.contains("onOpenTripHistory"))
        assertTrue("ObdGaugesWidget MIL badge must wire onOpenDtcSheet", obdGaugesSrc.contains("onOpenDtcSheet"))
    }

    // -------------------------------------------------------------------------
    // 15. PERF-008: ART baseline-prof.txt covers Frame-1 persistence & startup coordinators
    // -------------------------------------------------------------------------
    @Test
    fun perf008_baselineProfCoversFrame1PersistenceAndStartupCoordinators() {
        val prof = readRepoFile("app/src/main/baseline-prof.txt")
        val requiredFragments = listOf(
            "Ltools/hulauncher/persistence/DriveDeckTier2Runtime;",
            "Ltools/hulauncher/persistence/TripHistoryStore;",
            "Ltools/hulauncher/persistence/AudioVolumeController;",
            "Ltools/hulauncher/persistence/CockpitNotice;",
            "Ltools/hulauncher/persistence/SupportReportExportResult;",
            "Ltools/hulauncher/WeatherRefreshPolicyGate;",
            "Ltools/hulauncher/ColdBootSyncGate;",
            "Ltools/hulauncher/RightEdgeDrawerGestureMachine;",
            "Ltools/hulauncher/LacettiRootOverlaysKt*;",
            "Ltools/hulauncher/automotive/TripHistoryLedger;",
            "Ltools/hulauncher/automotive/PreferredAppBindings;"
        )
        val missing = requiredFragments.filterNot { it in prof }
        assertTrue(
            "baseline-prof.txt missing Frame-1 startup class rules:\n${missing.joinToString("\n")}",
            missing.isEmpty()
        )
    }

    // -------------------------------------------------------------------------
    // 16. UX-008: README RU/EN, USER_GUIDE & ARCHITECTURE parity + screenshot capture note
    // -------------------------------------------------------------------------
    @Test
    fun ux008_readmeRuEnUserGuideAndArchitectureParityWithHardwareCaptureNote() {
        val readmeRu = readRepoFile("README.md")
        val readmeEn = readRepoFile("README.en.md")
        val guide = readRepoFile("docs/USER_GUIDE.md")
        val arch = readRepoFile("docs/ARCHITECTURE.md")

        assertTrue("README.md must keep Open-Meteo CC BY 4.0 credit", readmeRu.contains("Open-Meteo.com (CC BY 4.0)"))
        assertTrue("README.en.md must keep Open-Meteo CC BY 4.0 credit", readmeEn.contains("Open-Meteo.com (CC BY 4.0)"))

        assertTrue("README.md must include honest hardware screenshot capture note", readmeRu.contains("docs/images/") && readmeRu.contains("YT5760B") && readmeRu.contains("screencap"))
        assertTrue("README.en.md must include honest hardware screenshot capture note", readmeEn.contains("docs/images/") && readmeEn.contains("YT5760B") && readmeEn.contains("screencap"))

        assertTrue("README.md must document 1-tap Audio Mute chip & 2-row Tools grid",
            readmeRu.contains("Mute") && readmeRu.contains("ObdDiagReason"))
        assertTrue("README.en.md must document 1-tap Audio Mute chip & ObdDiagReason diagnostics",
            readmeEn.contains("Mute") && readmeEn.contains("ObdDiagReason"))
        assertTrue("docs/USER_GUIDE.md must document 1-tap Mute, 2-row Tools grid, and OSAGO 1s hold",
            guide.contains("ОСАГО") && guide.contains("Mute") && guide.contains("Настройки BT"))
        assertFalse("docs/ARCHITECTURE.md must NOT reference removed dead field initialHeadlightChecked",
            arch.contains("initialHeadlightChecked"))
    }
}
