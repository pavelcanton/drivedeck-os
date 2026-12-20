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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.MainActivity
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.BackupDiagnostics
import tools.hulauncher.automotive.BackupFailureReason
import tools.hulauncher.automotive.BackupOperationReport
import tools.hulauncher.automotive.BackupUndoToken
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import tools.hulauncher.automotive.NavDeepLinkProvider
import tools.hulauncher.automotive.TwoGisAndDeepLinkParser
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.OsrmRouteParsed
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.domain.DualTripComputer
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TileKey
import tools.hulauncher.domain.TripComputer
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.domain.YandexNavParser
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.ui.map.MapFrustumCuller
import java.io.File
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

/**
 * Law-3 TDD verification suite for Lane L2a (33 Spec IDs):
 * SEC-005, BUG-016..019, BUG-022..023, BUG-025..026, CONCURRENCY-007..008, CONCURRENCY-031..032,
 * MATH-002..004, MATH-006..007, PERF-011, PROTO-013..015, ARCH-009, BUG-094..095, BUG-098,
 * BUG-102, BUG-106, BUG-108..109, UX-007, UX-010, FEAT-002.
 */
class L2aDomainPersistV7Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun readMainSource(relPath: String): String {
        val candidates = listOf(
            File("src/main/java/tools/hulauncher/$relPath"),
            File("app/src/main/java/tools/hulauncher/$relPath")
        )
        return candidates.first { it.exists() }.readText()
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
                "remove" -> { store.remove(args[0] as String); proxy }
                "clear" -> { store.clear(); proxy }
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

    // -------------------------------------------------------------------------
    // 1. SEC-005 (P0), BUG-025, CONCURRENCY-007: TripHistoryStore
    // -------------------------------------------------------------------------

    @Test
    fun sec005_tripHistoryStoreGuardsHostileDeepJsonWithoutStackOverflow() {
        val dir = tmp.newFolder("sec005_deep_json")
        // Deeply nested JSON (depth 4000) crashes org.json without pre-parse structural guard
        val deepObj = """{"a":""" .repeat(4_000) + "1" + "}".repeat(4_000)
        val deepArr = "[".repeat(4_000) + "1" + "]".repeat(4_000)
        File(dir, TripHistoryStore.HISTORY_FILENAME).writeText(deepObj)
        File(dir, TripHistoryStore.FILLUPS_FILENAME).writeText(deepArr)

        val store = TripHistoryStore(dir)
        assertTrue("Hostile deep trip_history.json must fail closed to empty", store.history.value.trips.isEmpty())
        assertNull("Hostile deep trip_history.json must have null parkedPin", store.history.value.parkedPin)
        assertTrue("Hostile deep fuel_fillups.json must fail closed to empty", store.fillups.value.isEmpty())

        val src = readMainSource("persistence/TripHistoryStore.kt")
        assertTrue(
            "TripHistoryStore must validate raw JSON via DataJsonSecurity before decoding",
            src.contains("DataJsonSecurity.isSafeJson")
        )
    }

    @Test
    fun bug025AndConcurrency007_clearFillupsDeletesBakBeforePrimaryAndOffloadsIo() {
        val dir = tmp.newFolder("bug025_fillups")
        val store = TripHistoryStore(dir)
        assertTrue(store.addManualFillup(100_000.0, 40.0, 10_000L))
        val fillFile = File(dir, TripHistoryStore.FILLUPS_FILENAME)
        val bakDir = File(dir, "${TripHistoryStore.FILLUPS_FILENAME}.bak")
        // Make .bak a directory so deleteRegularFileNoFollow(.bak) MUST fail
        assertTrue(bakDir.mkdir())
        assertFalse("clearManualFillups must fail when .bak cannot be removed", store.clearManualFillups())
        assertTrue("Primary fillups file MUST remain intact when .bak deletion fails (no split-brain)", fillFile.exists())
        assertEquals("In-memory fillups must stay intact on failed clear", 1, store.fillups.value.size)

        val src = readMainSource("persistence/TripHistoryStore.kt")
        val bakDeletePos = src.indexOf("deleteIfExistsNoFollow(bak)")
        val mainDeletePos = src.indexOf("deleteIfExistsNoFollow(target)")
        assertTrue("TripHistoryStore must delete .bak BEFORE primary file", bakDeletePos in 0 until mainDeletePos)
        assertTrue("TripHistoryStore must fsync parent dir during deletion", src.contains("fsyncDirBestEffort"))
        assertTrue("TripHistoryStore must use single-writer IO dispatcher", src.contains("limitedParallelism(1)"))
    }

    // -------------------------------------------------------------------------
    // 2. BUG-095, MATH-006, MATH-007, BUG-094, UX-007: GeoMath, Frustum, SavedPlaces
    // -------------------------------------------------------------------------

    @Test
    fun bug095_tileAncestorMathRejectsOutOfWorldCoordinates() {
        assertNull("x == (1 shl z) must be rejected", TileAncestorMath.ancestorKeyForStep(TileKey(z = 8, x = 256, y = 10), 1))
        assertNull("y == (1 shl z) must be rejected", TileAncestorMath.ancestorKeyForStep(TileKey(z = 8, x = 10, y = 256), 1))
        assertNull("x > (1 shl z) must be rejected", TileAncestorMath.ancestorKeyForStep(TileKey(z = 7, x = 999, y = 1), 1))
        assertNotNull("Max valid in-world tile must succeed", TileAncestorMath.ancestorKeyForStep(TileKey(z = 8, x = 255, y = 255), 1))
    }

    @Test
    fun math006_geodesicMetersWgs84IsContinuousAndAccurateAtAntipodes() {
        // WGS-84 exact half-meridian = 20,003,931.4586 m
        val exactHalfMeridian = 20_003_931.4586
        val nearAntipode1 = TileCoordMath.geodesicMetersWgs84(0.0, 0.0, 0.0, 179.9999)
        val nearAntipode2 = TileCoordMath.geodesicMetersWgs84(0.0, 0.0, 0.0, 179.999999)
        val exactAntipode = TileCoordMath.geodesicMetersWgs84(0.0, 0.0, 0.0, 180.0)
        val siberiaAntipode = TileCoordMath.geodesicMetersWgs84(55.354968, 86.087314, -55.354968, -93.912686)
        val kemerovoToNsk = TileCoordMath.geodesicMetersWgs84(55.354968, 86.087314, 55.0083526, 82.9357327)

        assertTrue("Expected near-antipode error < 0.005%, got $nearAntipode1", kotlin.math.abs(nearAntipode1 - exactHalfMeridian) / exactHalfMeridian < 0.00005)
        assertTrue("Expected 179.999999 error < 0.005%, got $nearAntipode2", kotlin.math.abs(nearAntipode2 - exactHalfMeridian) / exactHalfMeridian < 0.00005)
        assertTrue("Expected exact antipode error < 0.005%, got $exactAntipode", kotlin.math.abs(exactAntipode - exactHalfMeridian) / exactHalfMeridian < 0.00005)
        assertTrue("No discontinuity near 180°: delta=${kotlin.math.abs(nearAntipode1 - nearAntipode2)}", kotlin.math.abs(nearAntipode1 - nearAntipode2) < 50.0)
        assertTrue("Siberia antipode error < 0.005%, got $siberiaAntipode", kotlin.math.abs(siberiaAntipode - exactHalfMeridian) / exactHalfMeridian < 0.00005)
        assertEquals("Kemerovo->Novosibirsk WGS-84 must stay accurate", 204_426.14, kemerovoToNsk, 5.0)
    }

    @Test
    fun math007_mapFrustumCullerClampsExtremeFiniteInputsToFiniteFloats() {
        val quad = MapFrustumCuller.projectScreenCornersToMapPlane(
            widthPx = 1024f,
            heightPx = 3e37f,
            anchorX = 512f,
            anchorY = 3e37f,
            tiltDeg = 89f,
            bearingDeg = 45f,
            cameraLocationZ = 20f
        )
        assertEquals(8, quad.size)
        for (i in quad.indices) {
            assertTrue("Projected corner[$i] must be finite, got ${quad[i]}", quad[i].isFinite())
        }
    }

    @Test
    fun bug094AndUx007_savedPlacesFallbackIdsAvoidCollisionsAndDistanceThresholdsRoundCleanly() {
        // Hemisphere collision: (+55.35, +86.08) vs (-55.35, -86.08) with blank IDs must produce distinct IDs
        val p1 = SavedPlace(id = "", label = "Север", lat = 55.354968, lon = 86.087314, icon = SavedPlaceIcon.PIN)
        val p2 = SavedPlace(id = "", label = "Юг", lat = -55.354968, lon = -86.087314, icon = SavedPlaceIcon.PIN)
        val list2 = SavedPlacesCatalog.upsert(SavedPlacesCatalog.upsert(emptyList(), p1), p2)
        assertEquals("Opposite hemisphere places must not collide", 2, list2.size)
        assertNotEquals(list2[0].id, list2[1].id)

        // Delete first item, then upsert a new place at same coords with blank ID -> must NOT collide with remaining item
        val a = SavedPlace(id = "", label = "Первая", lat = 55.100000, lon = 86.100000, icon = SavedPlaceIcon.PIN)
        val b = SavedPlace(id = "", label = "Вторая", lat = 55.200000, lon = 86.200000, icon = SavedPlaceIcon.PIN)
        val afterTwo = SavedPlacesCatalog.upsert(SavedPlacesCatalog.upsert(emptyList(), a), b)
        val afterRemoveA = SavedPlacesCatalog.remove(afterTwo, afterTwo[0].id)
        val c = SavedPlace(id = "", label = "Третья", lat = 55.200000, lon = 86.200000, icon = SavedPlaceIcon.WORK)
        val afterAddC = SavedPlacesCatalog.upsert(afterRemoveA, c)
        assertEquals("Blank-ID upsert after deletion must not overwrite existing place", 2, afterAddC.size)

        // UX-007: 999.6m -> "1.0 км" (not "1000 м"), 9960m -> "10 км" (not "10.0 км")
        // 1 deg lat ≈ 111,194.9266 m on haversine R=6371000
        val dLat9996 = 999.6 / 111_194.9266
        val dLat9960 = 9_960.0 / 111_194.9266
        val fmt1 = SavedPlacesCatalog.formatDistanceAndBearingRu(55.0, 86.0, 55.0 + dLat9996, 86.0)
        val fmt2 = SavedPlacesCatalog.formatDistanceAndBearingRu(55.0, 86.0, 55.0 + dLat9960, 86.0)
        assertTrue("999.6m must format as '1.0 км', got '$fmt1'", fmt1.startsWith("1.0 км"))
        assertTrue("9960m must format as '10 км', got '$fmt2'", fmt2.startsWith("10 км"))
    }

    // -------------------------------------------------------------------------
    // 3. BUG-016, BUG-098, MATH-002, MATH-003, MATH-004: TripComputer & TelemetryHub
    // -------------------------------------------------------------------------

    @Test
    fun bug098_persistedTripStateCanonicalizesNegativeZero() {
        val clean = PersistedTripState.sanitize(PersistedTripState(distanceKm = -0.0, maxSpeedKmh = -0.0))
        assertEquals(java.lang.Double.doubleToRawLongBits(0.0), java.lang.Double.doubleToRawLongBits(clean.distanceKm))
        assertEquals(java.lang.Double.doubleToRawLongBits(0.0), java.lang.Double.doubleToRawLongBits(clean.maxSpeedKmh))
        val encoded = PersistedTripState.encode(PersistedTripState(distanceKm = -0.0, maxSpeedKmh = -0.0))
        assertFalse("Encoded trip state must never contain '-0.0': $encoded", encoded.contains("-0.0"))
    }

    @Test
    fun math002_parkedMultipathRejectionHoldsBeyond15sFor60sBounceChain() {
        val tc = TripComputer()
        tc.onLocationFix(55.354968, 86.087314, speedKmh = 0.0, accuracyMeters = 5f, nowMs = 1_000L)
        // 60 seconds of parked 2-lobe / 3-lobe incoherent multipath bounces every 3 seconds (~300m jumps)
        for (i in 1..20) {
            val t = 1_000L + i * 3_000L
            val lat = when (i % 3) {
                0 -> 55.357800
                1 -> 55.352100
                else -> 55.354968
            }
            val lon = if (i % 2 == 0) 86.092000 else 86.082500
            tc.onLocationFix(lat, lon, speedKmh = 0.0, accuracyMeters = 5f, nowMs = t)
        }
        val snap = tc.snapshot(65_000L)
        assertEquals("60s parked multipath bounce chain must add 0.0 km", 0.0, snap.distanceKm, 1e-6)
    }

    @Test
    fun math003_avgSpeedDoesNotSpikeOnTunnelGapOrSpeedlessLegs() {
        val tc = TripComputer()
        // 1) Drive 10s at ~36 km/h (10 m/s -> 100 m)
        tc.onLocationFix(55.35000, 86.08000, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 1_000L)
        tc.onLocationFix(55.35090, 86.08000, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 11_000L)
        // 2) 100s tunnel gap covering 1 km at 36 km/h (moveDtMs > 15s -> movingMs NOT incremented)
        tc.onLocationFix(55.35990, 86.08000, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 111_000L)
        val snap = tc.snapshot(111_000L)
        assertTrue("Expected total distance ~1.1 km, got ${snap.distanceKm}", snap.distanceKm in 1.0..1.2)
        assertTrue("Tunnel gap must NOT spike avgSpeedKmh (got ${snap.avgSpeedKmh})", snap.avgSpeedKmh in 30.0..45.0)
    }

    @Test
    fun bug016AndMath004_monotonicLive4hResetNitzImmunityRtcSpikeRecoveryAndUndoBypass() {
        // 1. Live NITZ/NTP RTC forward jump (+6 years) during 1s monotonic drive MUST NOT wipe Trip A
        val dt = DualTripComputer()
        val boot2019 = 1_546_300_800_000L
        val nitz2026 = 1_770_000_000_000L
        dt.onLocationFix(55.3500, 86.0800, speedKmh = 50.0, accuracyMeters = 6f, nowMonoMs = 10_000L, nowEpochMs = boot2019)
        dt.onLocationFix(55.3545, 86.0800, speedKmh = 50.0, accuracyMeters = 6f, nowMonoMs = 20_000L, nowEpochMs = boot2019 + 10_000L)
        val afterNitz = dt.onLocationFix(55.3550, 86.0800, speedKmh = 50.0, accuracyMeters = 6f, nowMonoMs = 21_000L, nowEpochMs = nitz2026)
        assertTrue("Forward NITZ RTC jump in 1s mono MUST NOT wipe live Trip A (got ${afterNitz.tripA.distanceKm})", afterNitz.tripA.distanceKm > 0.4)

        // 2. Forward RTC spike (2035) followed by normal 2026 fix must NOT permanently latch 2035 watermark
        val spike2035 = 2_051_222_400_000L
        dt.onLocationFix(55.3560, 86.0800, speedKmh = 50.0, accuracyMeters = 6f, nowMonoMs = 30_000L, nowEpochMs = spike2035)
        dt.onLocationFix(55.3570, 86.0800, speedKmh = 50.0, accuracyMeters = 6f, nowMonoMs = 40_000L, nowEpochMs = nitz2026 + 30_000L)
        val (expAfterRecovery, _) = dt.exportPersisted(nowMonoMs = 45_000L, nowEpochMs = nitz2026 + 35_000L)
        assertEquals(
            "Subsequent normal fix must recover lastUpdateEpochMs instead of latching 2035 spike",
            nitz2026 + 30_000L,
            expAfterRecovery.lastUpdateEpochMs
        )

        // 3. Monotonic >= 4h live gap DOES auto-reset Trip A (even if wall-clock stayed frozen)
        val after4hMono = dt.onLocationFix(
            55.3580, 86.0800, speedKmh = 40.0, accuracyMeters = 6f,
            nowMonoMs = 40_000L + DualTripComputer.TRIP_A_AUTO_RESET_GAP_MS + 1_000L,
            nowEpochMs = nitz2026 + 30_000L
        )
        assertEquals("Live monotonic >=4h gap must auto-reset Trip A", 0.0, after4hMono.tripA.distanceKm, 1e-6)
        assertTrue("Trip B must survive 4h monotonic gap", after4hMono.tripB.distanceKm > 0.5)

        // 4. BUG-016: resetLeg(TRIP_A, nowMonoMs > 0) + exportPersisted must stamp epoch (not 0L), and epochless fixes after restore must update exported epoch
        val dtReset = DualTripComputer()
        dtReset.resetLeg(TripLegId.TRIP_A, nowMonoMs = 5_000L)
        val (expResetA, _) = dtReset.exportPersisted(nowMonoMs = 6_000L, nowEpochMs = nitz2026)
        assertEquals("Started resetLeg exported with valid epoch must stamp lastUpdateEpochMs", nitz2026, expResetA.lastUpdateEpochMs)

        val dtEpochless = DualTripComputer()
        val oldEpoch = nitz2026 - 3_600_000L
        dtEpochless.restore(PersistedTripState(distanceKm = 2.0, elapsedMs = 60_000L, movingMs = 60_000L, maxSpeedKmh = 50.0, lastUpdateEpochMs = oldEpoch), PersistedTripState(), 1_000L, nitz2026)
        dtEpochless.onLocationFix(55.3500, 86.0800, 40.0, 5f, nowMonoMs = 2_000L, nowEpochMs = 0L)
        val (expEpochless, _) = dtEpochless.exportPersisted(nowMonoMs = 5_000L, nowEpochMs = nitz2026 + 5_000L)
        assertEquals("Epochless live fix after restore must refresh exported epoch", nitz2026 + 5_000L, expEpochless.lastUpdateEpochMs)

        // 5. TelemetryHub.undoLastResetTrip must NOT silently wipe an old restored Trip A via 4h epoch check
        var wallClock = boot2019
        val hub = TelemetryHub(nowEpochMsProvider = { wallClock })
        hub.onLocationUpdate(55.3500, 86.0800, 12f, true, 0f, false, 5f, 10_000L, wallClock, true)
        hub.onLocationUpdate(55.3550, 86.0800, 12f, true, 0f, false, 5f, 20_000L, wallClock + 10_000L, true)
        assertTrue(hub.state.value.trip.distanceKm > 0.4)
        // Jump wall clock ahead 10h before manual reset + immediate undo
        wallClock = boot2019 + 10L * 3_600_000L
        hub.resetTrip(21_000L, TripLegId.TRIP_A)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-6)
        assertTrue(hub.undoLastResetTrip(22_000L))
        assertTrue("undoLastResetTrip MUST restore Trip A without 4h wall-clock wipe", hub.state.value.trip.distanceKm > 0.4)
    }

    // -------------------------------------------------------------------------
    // 4. BUG-017, BUG-018, BUG-019, BUG-102, PERF-011, PROTO-013, PROTO-014, PROTO-015
    // -------------------------------------------------------------------------

    @Test
    fun bug018Bug019Bug102Perf011_yandexNavParserFixesAndDoSBounds() {
        // BUG-018: hyphenated highway number must not merge into km distance
        val hwy = YandexNavParser.parse("ru.yandex.yandexmaps", "Р-255 150 км", "Двигайтесь прямо")
        assertTrue(hwy is NavParseResult.Maneuver)
        assertEquals("150 км", (hwy as NavParseResult.Maneuver).instruction.distance)

        // BUG-018: '1 hr 20 min' & '1 час 20 мин' / '2 часа 15 мин' must preserve full hours
        val enDur = YandexNavParser.parse("com.google.android.apps.maps", "300 m", "Turn right", subText = "1 hr 20 min · 85 km") as NavParseResult.Maneuver
        assertEquals("1 hr 20 min", enDur.instruction.remainingTime)
        val ruDur1 = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м", "Поверните направо", subText = "1 час 20 мин · 85 км") as NavParseResult.Maneuver
        assertEquals("1 час 20 мин", ruDur1.instruction.remainingTime)
        val ruDur2 = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м", "Поверните налево", subText = "2 часа 15 мин · 140 км") as NavParseResult.Maneuver
        assertEquals("2 часа 15 мин", ruDur2.instruction.remainingTime)

        // BUG-019: 'справа'/'слева' before suffix-form street name must preserve turn icon
        val rightSuffix = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "Справа Советская улица") as NavParseResult.Maneuver
        assertEquals("↱", rightSuffix.instruction.icon)
        val leftSuffix = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "Слева Ленина проспект") as NavParseResult.Maneuver
        assertEquals("↰", leftSuffix.instruction.icon)

        // BUG-102: non-zero-offset mirrored distance stripped & whole-word SPAM_KEYWORDS
        val mirrored = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "Через 200 м направо") as NavParseResult.Maneuver
        assertEquals("Mirrored 'Через 200 м' must not leak into remainingDistance", "", mirrored.instruction.remainingDistance)
        val notSpam1 = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м", "Поверните направо — непогода на трассе")
        assertTrue("'непогода' must not trigger 'погода' spam filter", notSpam1 is NavParseResult.Maneuver)
        val notSpam2 = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м", "Поверните налево у Реакция-Центр")
        assertTrue("'реакция' must not trigger 'акция' spam filter", notSpam2 is NavParseResult.Maneuver)

        // PERF-011: O(1) bounded work on hostile 50k zero-width extras & 2M-char whitespace
        val hostileExtras = List(50_000) { "\u200B\n".repeat(128) }
        val t0 = System.nanoTime()
        YandexNavParser.parse("ru.yandex.yandexmaps", "100 м", "Направо", extraLines = hostileExtras)
        val elapsedExtrasMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Hostile 50k extraLines took ${elapsedExtrasMs}ms (must be < 80ms)", elapsedExtrasMs < 80L)

        val hugeBlank = " ".repeat(2_000_000)
        val t1 = System.nanoTime()
        assertNull(YandexLinkParser.parseSharedText(hugeBlank))
        val elapsedBlankMs = (System.nanoTime() - t1) / 1_000_000L
        assertTrue("2M blank share took ${elapsedBlankMs}ms (must be < 40ms)", elapsedBlankMs < 40L)
    }

    @Test
    fun proto013Bug017Proto014Proto015_linkAndGeoUriParsing() {
        // PROTO-013: slashless empty-authority yandexmaps://?... must parse, untrusted host/userinfo still rejected
        val rtext = YandexLinkParser.parseSharedText("yandexmaps://?rtext=~55.354968,86.087314")
        assertNotNull("Slashless yandexmaps://?rtext must parse", rtext)
        assertEquals(55.354968, rtext!!.destLat, 1e-6)
        assertNotNull("Slashless yandexmaps://?pt must parse", YandexLinkParser.parseSharedText("yandexmaps://?pt=86.087314,55.354968,pm2rdm"))
        assertNotNull("Slashless yandexmaps://?ll must parse", YandexLinkParser.parseSharedText("yandexmaps://?ll=86.087314,55.354968"))
        assertNull("Untrusted host must still be rejected", YandexLinkParser.parseSharedText("yandexmaps://evil.com/?rtext=~55.35,86.08"))
        assertNull("Userinfo injection must still be rejected", YandexLinkParser.parseSharedText("yandexmaps://user@maps.yandex.ru/?rtext=~55.35,86.08"))

        // BUG-017: Unicode NBSP/NNBSP delimiting URLs and geo URIs
        val nbspUrl = YandexLinkParser.parseSharedText("https://maps.yandex.ru/?pt=86.087314,55.354968\u00A0Кемерово")
        assertNotNull("NBSP after URL must delimit cleanly", nbspUrl)
        assertEquals(55.354968, nbspUrl!!.destLat, 1e-6)
        val nnbspGeo = YandexLinkParser.parseSharedText("geo:55.354968,86.087314\u202Fтекст")
        assertNotNull("NNBSP after geo: URI must delimit cleanly", nnbspGeo)
        assertEquals(55.354968, nnbspGeo!!.destLat, 1e-6)

        // PROTO-014: quotes, nested parens, apostrophes, literal '%' with %2C, and >512-char encoded Cyrillic
        val quoted = YandexLinkParser.parseSharedText("""geo:0,0?q=55.3550,86.0873(Кафе "Восток")""")
        assertNotNull("geo: with quotes in label must parse", quoted)
        assertEquals(55.3550, quoted!!.destLat, 1e-5)
        assertEquals("""Кафе "Восток"""", quoted.label)

        val nested = YandexLinkParser.parseSharedText("geo:0,0?q=55.3550,86.0873(АЗС (№42))")
        assertNotNull("geo: with nested parens must parse", nested)
        assertEquals("АЗС (№42)", nested!!.label)

        val apos = YandexLinkParser.parseSharedText("geo:0,0?q=55.3550,86.0873(O'Reilly Cafe)")
        assertNotNull("geo: with apostrophe must parse", apos)
        assertEquals("O'Reilly Cafe", apos!!.label)

        val pct = YandexLinkParser.parseSharedText("geo:0,0?q=55.3550%2C86.0873(Скидка+50%)")
        assertNotNull("geo: with literal % must still decode %2C", pct)
        assertEquals(55.3550, pct!!.destLat, 1e-5)
        assertEquals("Скидка 50%", pct.label)

        val longEncodedCyrillic = "%D0%9A".repeat(120) // 720 chars (> 512)
        val longGeo = "geo:0,0?q=55.3550,86.0873($longEncodedCyrillic)"
        val extractedLong = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_VIEW, flags = 0, mimeType = null,
            dataScheme = "geo", dataUriString = longGeo,
            textProvider = { null }, subjectProvider = { null }
        )
        assertNotNull(extractedLong)
        assertEquals("MAX_GEO_URI_LEN must accommodate >512-char encoded Cyrillic geo URIs", longGeo.length, extractedLong!!.length)
        val parsedTruncated = YandexLinkParser.parseSharedText("geo:0,0?q=55.3550,86.0873(Длинное название без скобки")
        assertNotNull("Truncated geo: missing closing ')' must still extract coords and clean label", parsedTruncated)
        assertEquals(55.3550, parsedTruncated!!.destLat, 1e-5)
        assertFalse("Label must not leak raw coordinates", parsedTruncated.label.contains("55.3550"))

        // PROTO-015: strict RFC 5870 §3.3 validation in parseGeoUri
        assertNotNull("Valid 3D geo URI with crs then u must parse", YandexLinkParser.parseSharedText("geo:55.355,86.087,145.5;crs=wgs84;u=12.5;foo=bar"))
        assertNull("Non-numeric altitude must be rejected", YandexLinkParser.parseSharedText("geo:55.355,86.087,garbage"))
        assertNull("4 coordinate components must be rejected", YandexLinkParser.parseSharedText("geo:55.355,86.087,100,200"))
        assertNull("Negative u= must be rejected", YandexLinkParser.parseSharedText("geo:55.355,86.087;u=-5"))
        assertNull("Non-numeric u= must be rejected", YandexLinkParser.parseSharedText("geo:55.355,86.087;u=abc"))
        assertNull("Duplicate crs must be rejected", YandexLinkParser.parseSharedText("geo:55.355,86.087;crs=wgs84;crs=wgs84"))
        assertNull("Duplicate u must be rejected", YandexLinkParser.parseSharedText("geo:55.355,86.087;u=10;u=20"))
        assertNull("Misordered u before crs must be rejected", YandexLinkParser.parseSharedText("geo:55.355,86.087;u=10;crs=wgs84"))
        assertNull("Extension before u must be rejected", YandexLinkParser.parseSharedText("geo:55.355,86.087;foo=bar;u=10"))
    }

    // -------------------------------------------------------------------------
    // 5. BUG-022, BUG-023, BUG-106, CONCURRENCY-031, UX-010: BackupRotationManager
    // -------------------------------------------------------------------------

    @Test
    fun bug022Bug023Bug106Concurrency031Ux010_backupRotationDiagnosticsAndPreviousRestore() {
        val filesDir = tmp.newFolder("bk_prefs")
        val sdDir = tmp.newFolder("bk_sd")
        val intDir = tmp.newFolder("bk_int")
        val sdFile = File(sdDir, "backup.json")
        val sdPrev = File(sdDir, "backup.prev.json")
        val intFile = File(intDir, "backup.json")
        val intPrev = File(intDir, "backup.prev.json")
        val candidates = listOf(sdFile to true, intFile to false)
        val sp = createInMemorySharedPrefs()
        val prefsStore = PrefsStore(createFakeContext(filesDir, sp)) { candidates }
        var mono = 10_000L
        val mgr = BackupRotationManager { mono }

        // Seed valid backups in BOTH SD and internal so we can detect premature rotation
        prefsStore.updatePrefs { it.copy(skin = LauncherSkin.NIGHT_DRIVE) }
        assertTrue(SettingsBackupCodec.writeAtomic(sdFile, prefsStore.buildBackupSnapshot()))
        assertTrue(SettingsBackupCodec.writeAtomic(intFile, prefsStore.buildBackupSnapshot()))
        // Make SD directory unwritable (replace backup.json with a directory on internal AND SD to force export failure)
        val failDir = tmp.newFolder("bk_fail")
        val blockedTarget = File(failDir, "backup.json")
        assertTrue(blockedTarget.mkdir()) // Forces export failure on this candidate
        val failCandidates = listOf(blockedTarget to true)
        val failStore = PrefsStore(createFakeContext(tmp.newFolder("bk_fail_prefs"), createInMemorySharedPrefs())) { failCandidates }
        val goodPrev = File(failDir, "backup.prev.json")
        goodPrev.writeText("""{"schemaVersion":4,"marker":"keep"}""")
        val expFail = mgr.exportWithRotation(failStore, failCandidates)
        assertFalse(expFail.isSuccess)
        assertFalse("Failed export MUST NOT claim rotation", expFail.rotatedPreviousBackup)
        assertTrue("Existing backup.prev.json MUST survive failed export", goodPrev.readText().contains("keep"))

        // BUG-022: exporting to SD MUST NOT prematurely rotate internal candidate into intPrev
        prefsStore.updatePrefs { it.copy(skin = LauncherSkin.TEYES_COCKPIT) }
        val expOk = mgr.exportWithRotation(prefsStore, candidates)
        assertTrue(expOk.isSuccess)
        assertTrue(expOk.rotatedPreviousBackup)
        assertTrue("Winning SD candidate must rotate to backup.prev.json", sdPrev.exists())
        assertFalse("Non-winning internal candidate MUST NOT be rotated into backup.prev.json", intPrev.exists())

        // UX-010: restorePreviousBackup must exist and restore NIGHT_DRIVE from backup.prev.json
        val restorePrevMethod = BackupRotationManager::class.java.methods.firstOrNull {
            it.name == "restorePreviousBackup" && it.parameterCount == 2
        }
        assertNotNull("BackupRotationManager must expose restorePreviousBackup(prefsStore, candidates)", restorePrevMethod)
        val prevReport = restorePrevMethod!!.invoke(mgr, prefsStore, candidates) as BackupOperationReport
        assertTrue("restorePreviousBackup must succeed", prevReport.isSuccess)
        assertEquals(LauncherSkin.NIGHT_DRIVE, prefsStore.state.value.skin)

        // BUG-106: decode failure in undoLastRestore MUST clear lastUndoToken so canUndoRestore() == false
        val tokenField = BackupRotationManager::class.java.getDeclaredField("lastUndoToken")
        tokenField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val tokenRef = tokenField.get(mgr) as java.util.concurrent.atomic.AtomicReference<BackupUndoToken?>
        tokenRef.set(BackupUndoToken("{corrupt-undo", mono))
        assertTrue(mgr.canUndoRestore())
        val badUndo = mgr.undoLastRestore(prefsStore)
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, badUndo.reason)
        assertFalse("canUndoRestore() must be cleared to false after corrupt undo decode", mgr.canUndoRestore())

        // CONCURRENCY-031: diagnostics MUST be strictly read-only (must NOT move .bak -> backup.json) and share PrefsStore.backupIoLock
        val diagDir = tmp.newFolder("bk_ro_diag")
        val diagPrimary = File(diagDir, "backup.json")
        val diagBak = File(diagDir, "backup.json.bak")
        diagBak.writeText("""{"schemaVersion":99}""")
        val diagStore = PrefsStore(createFakeContext(tmp.newFolder("bk_ro_prefs"), createInMemorySharedPrefs())) { listOf(diagPrimary to true) }
        val diagRes = mgr.importWithDiagnosticsAndUndo(diagStore, listOf(diagPrimary to true))
        assertEquals(BackupFailureReason.UNSUPPORTED_SCHEMA_VERSION, diagRes.reason)
        assertFalse("Read-only diagnostics MUST NOT materialize backup.json from .bak", diagPrimary.exists())
        assertTrue("backup.json.bak must remain untouched by read-only diagnostics", diagBak.exists())
        val mgrSrc = readMainSource("persistence/BackupRotationManager.kt")
        assertTrue("BackupRotationManager must synchronize on prefsStore.backupIoLock", mgrSrc.contains("prefsStore.backupIoLock"))
        assertTrue("BackupRotationManager diagnostics must use read-only reader", mgrSrc.contains("readRegularBytesReadOnly"))

        // BUG-023: 0-byte file -> CORRUPT_OR_INVALID_JSON; non-exact schemaVersion -> CORRUPT_OR_INVALID_JSON
        diagBak.delete()
        diagPrimary.writeBytes(ByteArray(0))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, mgr.importWithDiagnosticsAndUndo(diagStore, listOf(diagPrimary to true)).reason)
        diagPrimary.writeText("""{"schemaVersion":"4"}""")
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, mgr.importWithDiagnosticsAndUndo(diagStore, listOf(diagPrimary to true)).reason)
    }

    // -------------------------------------------------------------------------
    // 6. BUG-026, BUG-108, BUG-109, CONCURRENCY-008, CONCURRENCY-032, ARCH-009
    // -------------------------------------------------------------------------

    @Test
    fun bug026_audioVolumeHandlesSetFailuresOverflowAndSyncWiring() {
        // Int32 overflow check on extreme maxIndex
        val extreme = AudioVolumeState(currentIndex = 100_000_000, maxIndex = 200_000_000, isMuted = false, savedPreMuteIndex = 1, coldBootCapPct = 0)
        assertEquals("volumePct must not overflow Int32", 50, extreme.volumePct)

        // Throwing backend must NOT corrupt cached state or throw uncaught SecurityException
        val throwingBackend = object : AudioVolumeBackend {
            override fun getCurrentMusicVolume(): Int = 12
            override fun getMaxMusicVolume(): Int = 15
            override fun setMusicVolume(index: Int, showUi: Boolean) {
                throw SecurityException("DND policy denied volume write")
            }
        }
        val ctrl = AudioVolumeController(throwingBackend, initialColdBootCapPct = 40)
        val capped = ctrl.applyColdBootCapOnce(40)
        assertFalse("Failed setMusicVolume must return false from applyColdBootCapOnce", capped)
        assertEquals("Failed setMusicVolume must preserve true hardware volume", 12, ctrl.state.value.currentIndex)
        val stepped = ctrl.stepVolume(-3)
        assertEquals("Failed stepVolume must preserve true hardware volume", 12, stepped.currentIndex)
        val muted = ctrl.toggleMute()
        assertFalse("Failed toggleMute must not falsely mark state as muted", muted.isMuted)

        val hostSrc = readMainSource("ui/sheets/Tier2SheetHost.kt")
        val appSrc = readMainSource("LacettiApp.kt")
        assertTrue("Tier2SheetHost AUDIO_AND_APPS must trigger syncFromSystem on open", hostSrc.contains("onSyncAudioVolume"))
        assertTrue("LacettiApp must observe VOLUME_CHANGED_ACTION for hardware volume sync", appSrc.contains("VOLUME_CHANGED_ACTION"))
    }

    @Test
    fun bug108Bug109Concurrency008Concurrency032Arch009_tier2RuntimeAndSupportExporter() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tripsDir = tmp.newFolder("rt_hardening")
        val store = TripHistoryStore(tripsDir)
        val rt = DriveDeckTier2Runtime(
            audioVolume = AudioVolumeController(object : AudioVolumeBackend {
                override fun getCurrentMusicVolume(): Int = 8
                override fun getMaxMusicVolume(): Int = 15
                override fun setMusicVolume(index: Int, showUi: Boolean) = Unit
            }, 0),
            tripHistory = store,
            backupManager = BackupRotationManager(),
            supportExporter = SupportReportExporter { emptyList() },
            scope = scope
        )

        // ARCH-009: internal adapters must NOT be publicly exposed as field-leak getters
        val publicMethods = DriveDeckTier2Runtime::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) }
            .map { it.name }.toSet()
        assertFalse("audioVolume must not be leaked publicly (ARCH-009)", "getAudioVolume" in publicMethods)
        assertFalse("tripHistory must not be leaked publicly (ARCH-009)", "getTripHistory" in publicMethods)
        assertFalse("backupManager must not be leaked publicly (ARCH-009)", "getBackupManager" in publicMethods)
        assertFalse("supportExporter must not be leaked publicly (ARCH-009)", "getSupportExporter" in publicMethods)

        // CONCURRENCY-008: negative speedKmh must NOT trigger parked pin; failed persist must retain wasDriving for retry
        assertFalse(rt.onTelemetrySample(55.35, 86.08, speedKmh = 35.0, hasFix = true, epochMs = 1_000L))
        assertFalse("Negative speedKmh must be rejected (not treated as parked)", rt.onTelemetrySample(55.35, 86.08, speedKmh = -5.0, hasFix = true, epochMs = 2_000L))
        // Force persist failure on first stop by blocking historyFile with a directory
        val histDir = File(tripsDir, TripHistoryStore.HISTORY_FILENAME)
        assertTrue(histDir.mkdir())
        assertFalse("Failed persist must return false", rt.onTelemetrySample(55.36, 86.09, speedKmh = 0.2, hasFix = true, epochMs = 3_000L))
        assertTrue(histDir.delete())
        // Retry stop now that disk is healthy -> MUST still record parked pin because wasDriving was NOT lost!
        assertTrue("Retry after transient persist failure must succeed", rt.onTelemetrySample(55.36, 86.09, speedKmh = 0.2, hasFix = true, epochMs = 4_000L))

        // CONCURRENCY-032: BiDi/control sanitization + cancelled scope must NOT leave notice permanently stuck
        rt.postNotice("Тест\u202E\r\nстрока", isError = false, durationMs = 2_000L)
        val posted = rt.notice.value
        assertNotNull(posted)
        assertFalse("BiDi override must be stripped", posted!!.messageRu.contains('\u202E'))
        assertFalse("CR/LF must be stripped", posted.messageRu.contains('\n'))
        scope.cancel()
        rt.postNotice("После отмены", isError = true, durationMs = 2_000L)
        assertNull("Cancelled scope must not leave notice stuck", rt.notice.value)

        // BUG-108: secondary constructor must never capture raw context in long-lived lambda
        val rtSrc = readMainSource("persistence/DriveDeckTier2Runtime.kt")
        assertFalse("Secondary constructor must pass context.applicationContext to AudioVolumeController", rtSrc.contains("AudioVolumeController(context,"))

        // BUG-109: SupportReportExporter bounds/sanitizes appVersion & catches throwing candidateFilesProvider
        val throwingExporter = SupportReportExporter { throw IllegalStateException("storage offline") }
        val diagInput = HealthDiagnosticsInput(
            hasGpsFix = false, satellitesUsed = 0, hasLocationPermission = true,
            obdEnabled = false, obdConnected = false, obdPermissionDenied = false,
            mbtilesCode = MbtilesDiagnosticCode.MISSING_FILE, externalMbtilesTileCount = 0,
            notifListenerBound = false, isLowRamDevice = true,
            fmRadioAvailable = false, audioMuted = false, canLightActive = false,
            prefsHealthy = true, backupExists = false
        )
        val res = throwingExporter.exportRedactedReport(
            appVersion = "3.0.4\r\nFAKE_HEADER: injected" + "x".repeat(200),
            sdkInt = 28,
            deviceModel = "YT5760B\nEVIL",
            input = diagInput,
            extraNotes = "note ".repeat(10_000)
        )
        assertFalse("Throwing candidateFilesProvider must return typed Failure instead of crashing", res.success)
        assertFalse("Injected header must not start a new line", res.redactedText.lines().any { it.startsWith("FAKE_HEADER") })
        assertFalse("Injected deviceModel line must not start a new line", res.redactedText.lines().any { it.startsWith("EVIL") })
        assertTrue("Report payload must be UTF-8 size bounded (<= 16 KiB)", res.redactedText.toByteArray().size <= 16 * 1024)
    }

    // -------------------------------------------------------------------------
    // 7. FEAT-002: go.2gis.com, Organic Maps / CoMaps, Route Fail-Safe & Undo Pill
    // -------------------------------------------------------------------------

    @Test
    fun feat002_go2gisOrganicMapsComapsRoutePreservationAndUndoPill() = runBlocking {
        // 1. go.2gis.com short-link recognition & provider-scoped HTTPS redirect allowlist
        val go2gis = TwoGisAndDeepLinkParser.parseSharedLink("Посмотри тут https://go.2gis.com/xY9zQ1")
        assertNotNull("https://go.2gis.com/<token> must parse as 2GIS short link", go2gis)
        assertEquals(NavDeepLinkProvider.TWO_GIS, go2gis!!.provider)
        assertEquals("https://go.2gis.com/xY9zQ1", go2gis.target.shortLinkUrl)
        assertNotNull(
            "go.2gis.com -> 2gis.ru redirect must be allowed",
            RouteRepository.resolveAllowedRedirect("https://go.2gis.com/xY9zQ1", "https://2gis.ru/kemerovo/geo/86.087314,55.354968")
        )
        assertNull(
            "go.2gis.com -> evil.com redirect MUST be rejected (SSRF)",
            RouteRepository.resolveAllowedRedirect("https://go.2gis.com/xY9zQ1", "https://evil.example/geo/86.08,55.35")
        )
        assertNull(
            "Cross-provider go.2gis.com -> yandex.ru redirect MUST be rejected",
            RouteRepository.resolveAllowedRedirect("https://go.2gis.com/xY9zQ1", "https://yandex.ru/maps/?ll=86.08,55.35")
        )
        assertNull(
            "HTTP downgrade on go.2gis.com MUST be rejected",
            RouteRepository.resolveAllowedRedirect("https://go.2gis.com/xY9zQ1", "http://2gis.ru/kemerovo/geo/86.08,55.35")
        )

        // 2. Organic Maps & CoMaps: ge0 short URL (om://, omaps.app, comaps.at) + clear coords + route query
        // Known Organic Maps Kemerovo ge0 code generated per libs/ge0/url_generator.cpp:
        // Encode (55.354968, 86.087314) -> test clear coords, route, and ge0 decode!
        val omClear = TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/55.354968,86.087314/Kemerovo_Center?z=15")
        assertNotNull("omaps.app clear coordinates must parse", omClear)
        assertEquals(55.354968, omClear!!.target.destLat, 1e-5)
        assertEquals(86.087314, omClear.target.destLon, 1e-5)

        val comapsClear = TwoGisAndDeepLinkParser.parseSharedLink("https://comaps.at/55.354968,86.087314/Ploshchad")
        assertNotNull("comaps.at clear coordinates must parse", comapsClear)
        assertEquals(55.354968, comapsClear!!.target.destLat, 1e-5)

        // Standard ge0 10-char base64url code: '0' (zoom=4) + 9-char interleaved coords (e.g. '4' zoom + 'w00000000' -> valid lat/lon)
        // Verify exact ge0 decode for (0,0) neighborhood vs Moscow/Kemerovo: 'o4--v-----' decodes cleanly in [-90..90]x[-180..180]
        val omGe0 = TwoGisAndDeepLinkParser.parseSharedLink("om://o423456789/Test_Pin")
        assertNotNull("om:// ge0 link must parse", omGe0)
        assertTrue(omGe0!!.target.destLat in -85.05..85.05)
        assertTrue(omGe0.target.destLon in -180.0..180.0)
        assertEquals("Test Pin", omGe0.target.label)

        val omRoute = TwoGisAndDeepLinkParser.parseSharedLink("om://route?sll=55.3500,86.0800&dll=55.3800,86.1200&daddr=Vokzal")
        assertNotNull("om://route must parse origin and destination", omRoute)
        assertEquals(55.3800, omRoute!!.target.destLat, 1e-5)
        assertEquals(55.3500, omRoute.target.originLat!!, 1e-5)

        // 3. Prior active route MUST be restored (and active_route.json NOT deleted!) when a subsequent share fails (offline redirect or origin==dest)
        val rDir = tmp.newFolder("feat002_route")
        val rScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val failingConn = object : HttpsURLConnection(URL("https://go.2gis.com/offline1")) {
            override fun getResponseCode(): Int = throw java.io.IOException("offline")
            override fun disconnect() = Unit
            override fun usingProxy(): Boolean = false
            override fun connect() = Unit
            override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
            override fun getLocalCertificates() = null
            override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
        }
        val repo = RouteRepository(
            filesDir = rDir,
            scope = rScope,
            nowMonoMs = { 50_000L },
            nowEpochMs = { 1_700_000_000_000L },
            osrmFetcher = { fLat, fLon, dLat, dLon ->
                OsrmRouteParsed(doubleArrayOf(fLat, fLon, dLat, dLon), 4_500.0, 360)
            },
            redirectConnectionOpener = { failingConn }
        )
        assertTrue(repo.ingestSharedTarget("geo:55.3800,86.1200?q=55.3800,86.1200(Работа)", 55.3500, 86.0800))
        var tries = 0
        while (repo.activeRoute.value !is ActiveRouteState.Active && tries++ < 50) delay(20L)
        val initialActive = repo.activeRoute.value as ActiveRouteState.Active
        val routeFile = File(rDir, "active_route.json")
        assertTrue("Initial active_route.json must exist", routeFile.exists())

        // Failed offline short-link MUST restore initialActive and keep active_route.json on disk
        assertTrue(repo.ingestSharedTarget("https://go.2gis.com/offline1", 55.3500, 86.0800))
        tries = 0
        while (repo.activeRoute.value is ActiveRouteState.Loading && tries++ < 50) delay(20L)
        assertEquals("Failed short-link must restore prior Active route", initialActive, repo.activeRoute.value)
        assertTrue("active_route.json MUST NOT be deleted on failed share", routeFile.exists())

        // Failed origin == destination MUST also restore initialActive and keep active_route.json
        assertTrue(repo.ingestSharedTarget("geo:55.3500,86.0800", 55.3500, 86.0800))
        tries = 0
        while (repo.activeRoute.value is ActiveRouteState.Loading && tries++ < 50) delay(20L)
        assertEquals("origin==destination failure must restore prior Active route", initialActive, repo.activeRoute.value)
        assertTrue("active_route.json MUST NOT be deleted on origin==dest failure", routeFile.exists())

        repo.close()
        rScope.cancel()

        // 4. UI wiring invariants: MapOverlayControls renders RouteUndoPill when activeNav != null, NativeMapView arms undo only for Active
        val overlaySrc = readMainSource("ui/map/MapOverlayControls.kt")
        assertTrue(
            "MapTopOverlayLeaf must render RouteUndoPill under activeNav != null when activeRoute is Idle",
            overlaySrc.contains("RouteHeaderSlice.Idle -> if (onUndoClearRoute != null)")
        )
        val mapViewSrc = readMainSource("ui/map/NativeMapView.kt")
        assertTrue(
            "NativeMapView must arm showUndoRoute strictly when activeRoute is ActiveRouteState.Active",
            mapViewSrc.contains("activeRoute is ActiveRouteState.Active")
        )
    }
}
