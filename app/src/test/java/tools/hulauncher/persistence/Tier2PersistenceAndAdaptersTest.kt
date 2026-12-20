package tools.hulauncher.persistence

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.MainActivity
import tools.hulauncher.automotive.BackupFailureReason
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.OsrmRouteParsed
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.WeatherRepository
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.ObdActorRuntime
import tools.hulauncher.service.ObdBleManager
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdGattCallbacks
import tools.hulauncher.service.ObdGattHandle
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.NotifyEnableResult
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class Tier2PersistenceAndAdaptersTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeVolumeBackend(var vol: Int, val maxVol: Int = 15) : AudioVolumeBackend {
        val setHistory = mutableListOf<Pair<Int, Boolean>>()
        override fun getCurrentMusicVolume(): Int = vol
        override fun getMaxMusicVolume(): Int = maxVol
        override fun setMusicVolume(index: Int, showUi: Boolean) {
            vol = index
            setHistory.add(index to showUi)
        }
    }

    private fun createInMemorySharedPrefs(): SharedPreferences {
        val store = ConcurrentHashMap<String, Any?>()
        val editorProxy: SharedPreferences.Editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean" -> {
                    val k = args[0] as String
                    val v = args[1]
                    if (v == null) store.remove(k) else store[k] = v
                    proxy
                }
                "remove" -> {
                    store.remove(args[0] as String)
                    proxy
                }
                "clear" -> {
                    store.clear()
                    proxy
                }
                "commit" -> true
                "apply" -> Unit
                else -> proxy
            }
        } as SharedPreferences.Editor

        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getString" -> (store[args[0] as String] as? String) ?: args[1]
                "getInt" -> (store[args[0] as String] as? Int) ?: args[1]
                "getLong" -> (store[args[0] as String] as? Long) ?: args[1]
                "getFloat" -> (store[args[0] as String] as? Float) ?: args[1]
                "getBoolean" -> (store[args[0] as String] as? Boolean) ?: args[1]
                "contains" -> store.containsKey(args[0] as String)
                "getAll" -> HashMap(store)
                "edit" -> editorProxy
                else -> null
            }
        } as SharedPreferences
    }

    private fun createFakeContext(filesDir: File, sp: SharedPreferences): Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
            override fun getSystemService(name: String): Any? = null
        }

    @Test
    fun audioVolumeController_muteStepAndDownwardOnlyColdBootCap() {
        val backend = FakeVolumeBackend(vol = 12, maxVol = 15)
        val ctrl = AudioVolumeController(backend, initialColdBootCapPct = 40)
        assertEquals(12, ctrl.state.value.currentIndex)
        assertEquals(80, ctrl.state.value.volumePct)

        // Cold-boot cap 40% of 15 -> 6 (downward only, applied strictly once)
        assertTrue(ctrl.applyColdBootCapOnce(40))
        assertEquals(6, backend.vol)
        assertEquals(6, ctrl.state.value.currentIndex)
        // Second call is a no-op even if volume later raised
        backend.vol = 14
        assertFalse(ctrl.applyColdBootCapOnce(40))
        assertEquals(14, backend.vol)

        // Mute + FM callback -> 0, unmute -> restores 14
        val fmToggles = AtomicInteger(0)
        val muted = ctrl.toggleMute { fmToggles.incrementAndGet() }
        assertTrue(muted.isMuted)
        assertEquals(0, backend.vol)
        assertEquals(1, fmToggles.get())

        val unmuted = ctrl.toggleMute { fmToggles.incrementAndGet() }
        assertFalse(unmuted.isMuted)
        assertEquals(14, backend.vol)
        assertEquals(2, fmToggles.get())

        // Step down & up
        ctrl.stepVolume(-2)
        assertEquals(12, backend.vol)
        ctrl.stepVolume(+10)
        assertEquals(15, backend.vol)
    }

    @Test
    fun tripHistoryStore_persistsTripsParkedPinAndFillupsAcrossReloads() {
        val dir = tmp.newFolder("trips")
        val store1 = TripHistoryStore(dir)
        assertFalse(store1.recordCompletedTrip(0L, 5_000L, 0.05, 5L, 20.0))
        assertTrue(store1.recordCompletedTrip(1_000L, 601_000L, 12.4, 600L, 84.0, avgFuelLPer100Km = 8.2, endLabel = "Кемерово"))
        assertFalse(store1.recordParkedPin(0.0, 0.0, 2_000L))
        assertTrue(store1.recordParkedPin(55.3549, 86.0873, 2_000L, "Парковка ТЦ"))
        assertTrue(store1.addManualFillup(100_000.0, 42.0, 10_000L))
        assertTrue(store1.addManualFillup(100_500.0, 40.0, 20_000L))

        val store2 = TripHistoryStore(dir)
        assertEquals(1, store2.history.value.trips.size)
        assertEquals("Кемерово", store2.history.value.trips.first().endLabel)
        assertEquals("Парковка ТЦ", store2.history.value.parkedPin?.label)
        assertEquals(2, store2.fillups.value.size)
        assertEquals(8.0, store2.fillups.value.last().computedLPer100Km!!, 1e-6)

        assertTrue(store2.clearParkedPin())
        assertFalse(store2.clearParkedPin())
        assertTrue(store2.clearTripEntries())
        assertFalse(store2.clearTripEntries())

        // W5-2 P1 #2 regression: sibling fuel_fillups.json.bak MUST be deleted by clearManualFillups()
        val fillupsBak = File(dir, "${TripHistoryStore.FILLUPS_FILENAME}.bak")
        fillupsBak.writeText(File(dir, TripHistoryStore.FILLUPS_FILENAME).readText())
        assertTrue(fillupsBak.exists())
        assertTrue(store2.clearManualFillups())
        assertFalse(store2.clearManualFillups())
        assertFalse("fuel_fillups.json must be deleted", File(dir, TripHistoryStore.FILLUPS_FILENAME).exists())
        assertFalse("fuel_fillups.json.bak must be deleted to prevent resurrection", fillupsBak.exists())
        val reloaded = TripHistoryStore(dir)
        assertTrue(reloaded.history.value.trips.isEmpty())
        assertTrue("Cleared fill-ups must not resurrect from .bak", reloaded.fillups.value.isEmpty())

        // W5-2 P1 #3 regression: disk persistence failure returns false & preserves in-memory StateFlow
        assertTrue(reloaded.recordCompletedTrip(1_000L, 601_000L, 10.0, 600L, 70.0, endLabel = "До блокировки"))
        assertTrue(reloaded.recordParkedPin(55.35, 86.08, 3_000L, "Дом"))
        assertTrue(reloaded.addManualFillup(50_000.0, 35.0, 4_000L))
        val histFile = File(dir, TripHistoryStore.HISTORY_FILENAME)
        val fillFile = File(dir, TripHistoryStore.FILLUPS_FILENAME)
        assertTrue(histFile.delete() && histFile.mkdir())
        assertTrue(fillFile.delete() && fillFile.mkdir())
        assertFalse(reloaded.recordCompletedTrip(700_000L, 1_300_000L, 15.0, 600L, 80.0, endLabel = "Не запишется"))
        assertEquals(1, reloaded.history.value.trips.size)
        assertFalse(reloaded.recordParkedPin(55.40, 86.10, 5_000L, "Новая"))
        assertEquals("Дом", reloaded.history.value.parkedPin?.label)
        assertFalse(reloaded.clearParkedPin())
        assertNotNull(reloaded.history.value.parkedPin)
        assertFalse(reloaded.clearTripEntries())
        assertEquals(1, reloaded.history.value.trips.size)
        assertFalse(reloaded.addManualFillup(50_400.0, 32.0, 6_000L))
        assertEquals(1, reloaded.fillups.value.size)
        assertFalse(reloaded.clearManualFillups())
        assertEquals(1, reloaded.fillups.value.size)
    }

    @Test
    fun backupRotationManager_rotatesPrevBackupDiagnosesErrorsAndSupports60sUndo() {
        val filesDir = tmp.newFolder("prefs")
        val sdDir = tmp.newFolder("sd_hulauncher")
        val backupFile = File(sdDir, "backup.json")
        val prevFile = File(sdDir, "backup.prev.json")
        val candidates = listOf(backupFile to true)

        val sp = createInMemorySharedPrefs()
        val prefsStore = PrefsStore(createFakeContext(filesDir, sp)) { candidates }
        var nowMono = 100_000L
        val mgr = BackupRotationManager { nowMono }

        assertFalse(mgr.hasExistingBackup(candidates))
        // 1st export -> no rotation yet
        prefsStore.updatePrefs {
            it.copy(
                skin = LauncherSkin.NIGHT_DRIVE,
                preferredApps = PreferredAppsConfig("ru.dublgis.dgismobile", "com.zvooq.openplay", null),
                coldBootVolumeCapPct = 50,
                fuelCalibration = FuelCalibration(1.8, 85.0, 14.7, 745.0)
            )
        }
        val exp1 = mgr.exportWithRotation(prefsStore, candidates)
        assertTrue(exp1.isSuccess)
        assertFalse(exp1.rotatedPreviousBackup)
        assertTrue(backupFile.exists())
        assertFalse(prevFile.exists())

        // 2nd export -> rotates previous backup.json into backup.prev.json
        prefsStore.updatePrefs { it.copy(skin = LauncherSkin.TEYES_COCKPIT, coldBootVolumeCapPct = 30) }
        val exp2 = mgr.exportWithRotation(prefsStore, candidates)
        assertTrue(exp2.isSuccess)
        assertTrue(exp2.rotatedPreviousBackup)
        assertTrue(prevFile.exists())
        assertTrue(mgr.hasPreviousBackup(candidates))
        assertEquals(LauncherSkin.NIGHT_DRIVE, SettingsBackupCodec.readBounded(prevFile)?.skin)

        // Mutate locally, then import backup (TEYES_COCKPIT) and Undo back to AMBIENT_HORIZON
        prefsStore.updatePrefs { it.copy(skin = LauncherSkin.AMBIENT_HORIZON) }
        val imp = mgr.importWithDiagnosticsAndUndo(prefsStore, candidates)
        assertTrue(imp.isSuccess)
        assertTrue(imp.canUndoRestore)
        assertEquals(LauncherSkin.TEYES_COCKPIT, prefsStore.state.value.skin)
        assertEquals("ru.dublgis.dgismobile", prefsStore.state.value.preferredApps.navigationPackage)
        assertEquals(30, prefsStore.state.value.coldBootVolumeCapPct)
        assertEquals(1.8, prefsStore.state.value.fuelCalibration.displacementLiters, 1e-6)

        nowMono += 20_000L
        assertTrue(mgr.canUndoRestore())
        val undoOk = mgr.undoLastRestore(prefsStore)
        assertTrue(undoOk.isSuccess)
        assertEquals(LauncherSkin.AMBIENT_HORIZON, prefsStore.state.value.skin)
        assertFalse(mgr.canUndoRestore())

        // Typed import error diagnostics: unsupported schema, deeply nested DoS, duplicate keys, corrupt JSON, oversize, missing
        backupFile.writeText("""{"schemaVersion":99}""")
        assertEquals(BackupFailureReason.UNSUPPORTED_SCHEMA_VERSION, mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason)
        val deepPayload = """{"a":""" .repeat(1_500) + "1" + "}".repeat(1_500)
        backupFile.writeText(deepPayload)
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason)
        backupFile.writeText("""{"schemaVersion":4,"schemaVersion":99}""")
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason)
        backupFile.writeText("{corrupt")
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason)
        backupFile.writeText("x".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES + 10))
        assertEquals(BackupFailureReason.OVERSIZE_REJECTED, mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason)
        backupFile.delete()
        assertEquals(BackupFailureReason.FILE_NOT_FOUND, mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason)
    }

    @Test
    fun mainActivity_routeShareAliasAcceptsValidatedDgisAndGeoRejectsUnsafeSchemes() {
        val validDgis = "dgis://2gis.ru/routeSearch/rsType/car/to/86.087314,55.354968"
        assertEquals(
            validDgis,
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "dgis", dataUriString = validDgis,
                textProvider = { null }, subjectProvider = { null }
            )
        )
        assertNull(
            "Malformed/spoofed dgis URI must be rejected fail-closed",
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "dgis", dataUriString = "dgis://evil.example/phish?x=1",
                textProvider = { null }, subjectProvider = { null }
            )
        )
        assertNull(
            "Crafted dgis URI smuggling an embedded Yandex shortlink must NOT fall through to YANDEX provider",
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "dgis", dataUriString = "dgis://x/?q=https://ya.cc/m/abc123",
                textProvider = { null }, subjectProvider = { null }
            )
        )
        assertNull(
            "W6-SEC-002 V2: BROWSABLE dgis://evil.example/?ref=2gis.ru&m=... must be rejected",
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "dgis", dataUriString = "dgis://evil.example/?ref=2gis.ru&m=86.0873,55.3549",
                textProvider = { null }, subjectProvider = { null }
            )
        )
        assertNull(
            "W6-SEC-002 V3: BROWSABLE dgis://evil.example/routeSearch/... must be rejected",
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "dgis", dataUriString = "dgis://evil.example/routeSearch/rsType/car/to/86.0873,55.3549",
                textProvider = { null }, subjectProvider = { null }
            )
        )
        assertNull(
            "Control characters in dgis URI must be rejected",
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "dgis", dataUriString = "$validDgis\r\n",
                textProvider = { null }, subjectProvider = { null }
            )
        )
        assertEquals(
            "geo:55.3550,86.0873",
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "geo", dataUriString = "geo:55.3550,86.0873",
                textProvider = { null }, subjectProvider = { null }
            )
        )
        assertNull(
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "geo", dataUriString = "geo://55.3550,86.0873",
                textProvider = { null }, subjectProvider = { null }
            )
        )
        assertNull(
            "HTTPS must never be accepted by ACTION_VIEW",
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
                dataScheme = "https", dataUriString = "https://2gis.ru/kemerovo",
                textProvider = { null }, subjectProvider = { null }
            )
        )
    }

    @Test
    fun supportReportExporter_writesPiiRedactedReportAtomically() {
        val diagDir = tmp.newFolder("diag")
        val target = File(diagDir, SupportReportExporter.REPORT_FILENAME)
        val exporter = SupportReportExporter { listOf(target to true) }
        val res = exporter.exportRedactedReport(
            appVersion = "3.0.4",
            sdkInt = 28,
            deviceModel = "YT5760B",
            input = HealthDiagnosticsInput(
                hasGpsFix = true, satellitesUsed = 11, hasLocationPermission = true,
                obdEnabled = true, obdConnected = true, obdPermissionDenied = false,
                mbtilesCode = MbtilesDiagnosticCode.OK, externalMbtilesTileCount = 1072,
                notifListenerBound = false, isLowRamDevice = true,
                fmRadioAvailable = true, audioMuted = false, canLightActive = true,
                prefsHealthy = true, backupExists = true
            ),
            extraNotes = "MAC 11:22:33:44:55:66 at 55.354968, 86.087314 token=supersecret"
        )
        assertTrue(res.success)
        assertEquals(6, res.items.size)
        assertTrue(target.exists())
        val text = target.readText()
        assertFalse(text.contains("11:22:33:44:55:66"))
        assertFalse(text.contains("supersecret"))
        assertTrue(text.contains("[MAC_REDACTED]"))
        assertTrue(text.contains("[COORD_APPROX_55.4,86.1]"))
    }

    @Test
    fun weather5DayRoute2GisUndoMediaProgressAndObdMode03DtcAllWork() = runBlocking {
        // 1. WeatherRepository 5-day URL & dailyForecast persistence
        val url = WeatherRepository.buildForecastUrl(55.3549, 86.0873)!!
        assertTrue(url.contains("forecast_days=5"))
        assertTrue(url.contains("precipitation_probability_max"))
        val wFiles = tmp.newFolder("w_files")
        val prefsStore = PrefsStore(createFakeContext(wFiles, createInMemorySharedPrefs()))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val body = JSONObject()
            .put("current", JSONObject().put("temperature_2m", -4.0).put("apparent_temperature", -8.0).put("weather_code", 71).put("wind_speed_10m", 14.0))
            .put(
                "daily",
                JSONObject()
                    .put("time", JSONArray(listOf("2026-12-07", "2026-12-08", "2026-12-09", "2026-12-10", "2026-12-11")))
                    .put("temperature_2m_min", JSONArray(listOf(-8.0, -3.0, -10.0, -5.0, 1.0)))
                    .put("temperature_2m_max", JSONArray(listOf(-2.0, 2.0, -4.0, 0.0, 4.0)))
                    .put("weather_code", JSONArray(listOf(71, 61, 3, 2, 0)))
                    .put("precipitation_probability_max", JSONArray(listOf(40, 80, 10, 20, 5)))
                    .put("wind_speed_10m_max", JSONArray(listOf(14.0, 22.0, 10.0, 12.0, 8.0)))
            ).toString()
        val wRepo = WeatherRepository(
            context = createFakeContext(wFiles, createInMemorySharedPrefs()),
            prefsStore = prefsStore,
            scope = scope,
            nowWallMs = { 1_700_000_000_000L },
            nowMonoMs = { 50_000L },
            isOnlineOverride = { true },
            bodyFetcher = { body }
        )
        wRepo.refreshIfStale(55.3549, 86.0873, force = true)
        var tries = 0
        while ((wRepo.dailyForecast.value.isEmpty() || wRepo.isRefreshing.value) && tries++ < 100) delay(15L)
        assertEquals(5, wRepo.dailyForecast.value.size)
        assertFalse(wRepo.isRefreshing.value)
        wRepo.close()

        // Reload 5-day forecast offline from persisted cache
        val wRepo2 = WeatherRepository(
            context = createFakeContext(wFiles, createInMemorySharedPrefs()),
            prefsStore = prefsStore,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            nowWallMs = { 1_700_000_000_000L },
            nowMonoMs = { 50_000L },
            isOnlineOverride = { false },
            bodyFetcher = null
        )
        assertEquals(5, wRepo2.dailyForecast.value.size)
        wRepo2.close()

        // 2. RouteRepository 2GIS ingestion + buildTwoGisUri + clear/undo within 5s
        val rDir = tmp.newFolder("route_dir")
        var rMono = 10_000L
        val rScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rRepo = RouteRepository(
            filesDir = rDir,
            scope = rScope,
            nowMonoMs = { rMono },
            nowEpochMs = { 1_700_000_000_000L },
            osrmFetcher = { fLat, fLon, dLat, dLon ->
                OsrmRouteParsed(doubleArrayOf(fLat, fLon, dLat, dLon), 5_200.0, 420)
            }
        )
        assertTrue(rRepo.ingestSharedTarget("dgis://2gis.ru/routeSearch/rsType/car/to/86.12,55.38", 55.35, 86.08))
        tries = 0
        while (rRepo.activeRoute.value !is ActiveRouteState.Active && tries++ < 50) delay(20L)
        val active = rRepo.activeRoute.value as ActiveRouteState.Active
        assertEquals(55.38, active.destLat, 1e-5)
        assertTrue(rRepo.buildTwoGisUri(55.35, 86.08)!!.startsWith("dgis://2gis.ru/routeSearch/rsType/car/from/"))
        rRepo.clearRoute()
        assertEquals(ActiveRouteState.Idle, rRepo.activeRoute.value)
        rMono += 2_000L
        assertTrue(rRepo.undoClearedRoute())
        assertTrue(rRepo.activeRoute.value is ActiveRouteState.Active)
        rRepo.clearRoute()
        rMono += 6_000L
        assertFalse("Undo after 5s window must fail", rRepo.undoClearedRoute())
        rRepo.close()
        rScope.cancel()

        // 3. NavMediaHub playback progress + verified Russian audio labels + QuickApp
        assertTrue("com.zvooq.openplay" in QuickApp.YANDEX_MUSIC.candidates)
        assertTrue("com.aimp.player" in QuickApp.YANDEX_MUSIC.candidates)
        assertEquals("Звук", NavMediaHub.resolveSourceLabel("com.zvooq.openplay"))
        assertEquals("AIMP", NavMediaHub.resolveSourceLabel("com.aimp.player"))
        val hub = NavMediaHub(clockMs = { 5_000L })
        hub.updateMediaSessionInternal(null, hasSession = true, title = "Track", artist = "Artist", sourcePackage = "ru.yandex.music", isPlaying = true, artwork = null)
        hub.updateMediaPlaybackProgress(positionMs = 45_000L, durationMs = 180_000L, monoMs = 5_000L, playbackSpeed = 1f)
        assertEquals(45_000L, hub.media.value.positionMs)
        assertEquals(180_000L, hub.media.value.durationMs)

        // 4. ObdLiveState.estimateFuelReading + ObdBleManager strictly read-only Mode 03 scan
        val liveObd = ObdLiveState(
            enabled = true, status = ObdConnectionStatus.CONNECTED,
            rpm = 2400, intakeMapKpa = 46, intakeTempC = 20, speedKmh = 80
        )
        val fuel = liveObd.estimateFuelReading(gpsOrObdSpeedKmh = 80.0)
        assertNotNull(fuel)
        assertTrue(fuel!!.litersPer100Km!! in 3.0..12.0)

        val writtenCommands = mutableListOf<String>()
        lateinit var capturedCallbacks: ObdGattCallbacks
        val delayedQueue = ArrayDeque<() -> Unit>()
        val fakeHandle = object : ObdGattHandle {
            override fun discoverServices(): Boolean = true
            override fun resolveUart(): Boolean = true
            override fun enableNotifications(): NotifyEnableResult = NotifyEnableResult.NO_CCCD
            override fun writeCommand(bytes: ByteArray): Boolean {
                writtenCommands.add(String(bytes, Charsets.US_ASCII))
                return true
            }
            override fun close() = Unit
        }
        val fakeRuntime = object : ObdActorRuntime {
            override fun postControl(block: () -> Unit) = block()
            override fun postIfStarted(block: () -> Unit) = block()
            override fun postWorkDelayed(delayMs: Long, block: () -> Unit) { delayedQueue.addLast(block) }
            override fun cancelPendingWork() { delayedQueue.clear() }
            override fun shutdown(onWorkerCleanup: () -> Unit) = onWorkerCleanup()
            override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String> {
                capturedCallbacks = callbacks
                return fakeHandle to "OBD-TEST"
            }
            override fun logWarn(message: String) = Unit
        }
        val obdMgr = ObdBleManager(initialEnabled = true, runtime = fakeRuntime)
        // Drain connect + handshake
        delayedQueue.removeFirst().invoke()
        capturedCallbacks.onConnectionStateChange(fakeHandle, 0, 2)
        capturedCallbacks.onServicesDiscovered(fakeHandle, 0)
        // Drive init commands until initialized & CONNECTED
        var guard = 0
        while (obdMgr.state.value.status != ObdConnectionStatus.CONNECTED && guard++ < 15) {
            if (delayedQueue.isNotEmpty()) delayedQueue.removeFirst().invoke()
            capturedCallbacks.onCharacteristicWrite(fakeHandle, 0)
            val lastCmd = writtenCommands.lastOrNull().orEmpty()
            val resp = if (lastCmd.startsWith("0105")) "41 05 7A\r>" else "OK\r>"
            capturedCallbacks.onCharacteristicChanged(fakeHandle, resp.toByteArray(Charsets.US_ASCII))
        }
        assertEquals(ObdConnectionStatus.CONNECTED, obdMgr.state.value.status)

        // Trigger read-only Mode 03 DTC scan
        obdMgr.requestReadOnlyDtcScan()
        assertTrue(obdMgr.state.value.dtcScanInProgress)
        delayedQueue.removeFirst().invoke()
        assertEquals("03\r", writtenCommands.last())
        assertFalse("NEVER emit Mode 04 clear", writtenCommands.any { it.startsWith("04") })
        capturedCallbacks.onCharacteristicWrite(fakeHandle, 0)
        capturedCallbacks.onCharacteristicChanged(fakeHandle, "43 02 03 00 04 20\r>".toByteArray(Charsets.US_ASCII))
        assertFalse(obdMgr.state.value.dtcScanInProgress)
        assertEquals(listOf("P0300", "P0420"), obdMgr.state.value.dtcEntries.map { it.code })
        obdMgr.close()

        // 5. DriveDeckTier2Runtime: auto Last-Parked pin on driving->stop + CockpitNotice auto-expiry
        val rtScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rt = DriveDeckTier2Runtime(
            audioVolume = AudioVolumeController(FakeVolumeBackend(10), 0),
            tripHistory = TripHistoryStore(tmp.newFolder("rt_trips")),
            backupManager = BackupRotationManager(),
            supportExporter = SupportReportExporter { emptyList() },
            scope = rtScope
        )
        assertFalse(rt.onTelemetrySample(55.35, 86.08, speedKmh = 0.0, hasFix = true, epochMs = 1_000L))
        assertFalse(rt.onTelemetrySample(55.35, 86.08, speedKmh = 35.0, hasFix = true, epochMs = 2_000L))
        assertTrue(rt.onTelemetrySample(55.36, 86.09, speedKmh = 0.5, hasFix = true, epochMs = 3_000L))
        assertEquals(55.36, rt.tripHistoryState.value.parkedPin!!.lat, 1e-5)
        rt.postNotice("Тестовое уведомление", isError = false, durationMs = 1_000L)
        assertEquals("Тестовое уведомление", rt.notice.value?.messageRu)
        rt.clearNotice()
        assertNull(rt.notice.value)

        rtScope.cancel()
        scope.cancel()
    }
}
