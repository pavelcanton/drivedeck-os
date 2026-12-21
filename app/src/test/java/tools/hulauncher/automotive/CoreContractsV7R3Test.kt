package tools.hulauncher.automotive

import android.content.Context
import android.content.ContextWrapper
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.LacettiApp
import tools.hulauncher.MainActivity
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.MbtilesReader
import tools.hulauncher.data.PrefsKeys
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.data.WeatherRepository
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.ObdBluetoothPermissionPolicy
import tools.hulauncher.domain.ObdBluetoothPermissionState
import tools.hulauncher.domain.TileHeaderConstants
import tools.hulauncher.persistence.BackupRotationManager
import tools.hulauncher.persistence.TripHistoryStore
import tools.hulauncher.service.NotifyEnableResult
import tools.hulauncher.service.ObdActorRuntime
import tools.hulauncher.service.ObdBleManager
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdGattCallbacks
import tools.hulauncher.service.ObdGattHandle
import tools.hulauncher.service.RadioController
import java.io.File
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * Law-3 Red->Green regression suite for C2-r3 closing all 7 blocking findings + 2 nits:
 * SEC-001, SEC-009, BUG-010, BUG-011, BUG-014, PROTO-003, PROTO-019, ARCH-004, ARCH-007.
 */
class CoreContractsV7R3Test {

    @get:Rule
    val tmp = TemporaryFolder()

    // =========================================================================
    // 1. SEC-001 (P0): Quoted JSON/key-value Bearer/Basic/Token & spaced passwords
    // =========================================================================

    @Test
    fun sec001_redactsQuotedJsonBearerBasicTokenAndSpacedPasswords() {
        val secretSamples = listOf(
            """{"token": "Bearer eyJhbGciOiJIUzI1NiJ9.secretPayload.sig123"}""" to "eyJhbGciOiJIUzI1NiJ9",
            """{"access_token": "Bearer eyJhbGciOiJIUzI1NiJ9.secretPayload.sig123"}""" to "secretPayload",
            """{"api_key": "Basic dXNlcjpzZWNyZXRwYXNz"}""" to "dXNlcjpzZWNyZXRwYXNz",
            """token="Token mySuperSecret99"""" to "mySuperSecret99",
            """{"password": "my secret pass"}""" to "secret pass",
            """{'password': 'my single quoted secret'}""" to "single quoted secret",
            """{'access_token': 'Bearer singleJwt.body.sig99'}""" to "singleJwt",
            """{"password": "my \"escaped\" secret pass", "ok": true}""" to "escaped",
            """{"token": "Bearer unterminatedSecret77""" to "unterminatedSecret77",
            """token=Bearer unquotedJwt.payload.sig42""" to "unquotedJwt",
            """Bearer standaloneJwt.payload.sig88""" to "standaloneJwt"
        )
        for ((raw, forbidden) in secretSamples) {
            val redacted = SubsystemHealthDiagnostics.redactPii(raw)
            assertFalse("Secret [$forbidden] leaked from [$raw] -> [$redacted]", redacted.contains(forbidden))
            assertTrue("Expected [SECRET_REDACTED] in [$redacted]", redacted.contains("[SECRET_REDACTED]"))
        }

        // Preserve non-secret sibling keys and maintain strict 2nd-pass idempotency (no ']]' corruption)
        val jsonWithSibling = """{"token": "Bearer eyJhbGciOiJIUzI1NiJ9.secretPayload.sig123", "status": "ok"}"""
        val pass1 = SubsystemHealthDiagnostics.redactPii(jsonWithSibling)
        val pass2 = SubsystemHealthDiagnostics.redactPii(pass1)
        assertEquals("redactPii must be idempotent across multi-pass report assembly", pass1, pass2)
        assertTrue("Sibling non-secret JSON field must remain intact: $pass1", pass1.contains("\"status\": \"ok\""))
        assertFalse("Must not corrupt closing bracket into ']]': $pass2", pass2.contains("]]"))

        val report = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 28,
            deviceModel = "YT5760B",
            items = listOf(
                SubsystemHealthItem(
                    id = "auth",
                    titleRu = "Auth",
                    status = HealthStatus.WARN,
                    detailRu = """{"api_key": "Basic dXNlcjpzZWNyZXRwYXNz", "password": "my secret pass"}"""
                )
            ),
            extraNotes = """{"access_token": "Bearer eyJhbGciOiJIUzI1NiJ9.secretPayload.sig123"}"""
        )
        assertFalse("Basic credential leaked in report: $report", report.contains("dXNlcjpzZWNyZXRwYXNz"))
        assertFalse("Password leaked in report: $report", report.contains("secret pass"))
        assertFalse("JWT leaked in report: $report", report.contains("secretPayload"))
        assertFalse("Report must not contain ']]' artifact: $report", report.contains("]]"))
    }

    // =========================================================================
    // 2. SEC-009 (P1): Punycode, trailing-dot, IPv4, localhost, colon-schemes, smuggled geo:
    // =========================================================================

    @Test
    fun sec009_rejectsPunycodeTrailingDotIpv4LocalhostNonGeoSchemesAndSmuggledAllowlistedQueries() {
        val maliciousPayloads = listOf(
            "evil.xn--p1ai/redir?next=geo:55.3549,86.0873",
            "evil.example./redir?next=geo:55.3549,86.0873",
            "127.0.0.1/redir?coords=55.3549,86.0873",
            "192.168.1.1/redir?next=geo:55.3549,86.0873",
            "127.0.0.1:8080/redir?coords=55.3549,86.0873",
            "localhost/redir?coords=55.3549,86.0873",
            "localhost:8080/redir?coords=55.3549,86.0873",
            "//localhost/redir?next=geo:55.3549,86.0873",
            "intent:redir?next=geo:55.3549,86.0873",
            "data:text/plain,geo:55.3549,86.0873",
            "javascript:alert(1)?coords=55.3549,86.0873",
            "2gis.ru/kemerovo?next=geo:55.3549,86.0873",
            "2gis.ru/kemerovo#geo:55.3549,86.0873",
            "2gis.ru/kemerovo?next=geo%3A55.3549,86.0873",
            "2gis.ru:8080/kemerovo?coords=55.3549,86.0873",
            "https://2gis.ru/kemerovo?next=geo:55.3549,86.0873",
            "https://yandex.ru/maps/?next=geo:55.3549,86.0873",
            "geo:0,0?q=geo:55.3549,86.0873",
            "//evil/redir?coords=55.3549,86.0873"
        )
        for (payload in maliciousPayloads) {
            assertNull(
                "Malicious/smuggled deep-link payload MUST be rejected: $payload",
                TwoGisAndDeepLinkParser.parseSharedLink(payload)
            )
        }

        // Legitimate geo:, 2GIS, Yandex, and plain coordinates remain accepted
        val spacedGeo = TwoGisAndDeepLinkParser.parseSharedLink("geo:0,0?q=55.3550,86.0873(Мой Дом)")
        assertNotNull("Legitimate geo: URI with spaced label must parse", spacedGeo)
        assertEquals(NavDeepLinkProvider.GEO_URI, spacedGeo!!.provider)
        assertEquals("Мой Дом", spacedGeo.target.label)

        val allowlistedSiblingGeo = TwoGisAndDeepLinkParser.parseSharedLink("2gis.ru/kemerovo geo:55.3549,86.0873")
        assertNotNull("Allowlisted scheme-less host next to standalone geo: URI must parse", allowlistedSiblingGeo)
        assertEquals(NavDeepLinkProvider.GEO_URI, allowlistedSiblingGeo!!.provider)

        val valid2Gis = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo?m=86.0912,55.3567/16")
        assertNotNull("Legitimate 2GIS URL must parse", valid2Gis)
        assertEquals(NavDeepLinkProvider.TWO_GIS, valid2Gis!!.provider)

        val validYandexTimeText = TwoGisAndDeepLinkParser.parseSharedLink("https://yandex.ru/maps/?pt=86.12,55.38&text=12:30")
        assertNotNull("Legitimate Yandex URL with numeric time in text must parse", validYandexTimeText)
        assertEquals(NavDeepLinkProvider.YANDEX, validYandexTimeText!!.provider)

        val plainWithColonWord = TwoGisAndDeepLinkParser.parseSharedLink("Location: 55.3549, 86.0873")
        assertNotNull("Plain coordinates after 'Location:' label must parse", plainWithColonWord)
        assertEquals(55.3549, plainWithColonWord!!.target.destLat, 1e-6)
    }

    // =========================================================================
    // 3. BUG-010 (P1): SettingsBackupCodec UTF-8/FuelCal, .bak non-promotion, 0-byte diagnose
    // =========================================================================

    @Test
    fun bug010_backupCodecUtf8FuelCalibrationStrictJsonCorruptBakNonPromotionAndZeroByteDiagnose() {
        // 3a. SettingsBackupCodec.decode MUST enforce UTF-8 byte ceiling (40k Cyrillic = 80KB UTF-8 > 64KB)
        val utf8Oversize = """{"schemaVersion":4,"vehicleName":"${"Б".repeat(40_000)}"}"""
        assertTrue("UTF-16 char length must be < 65536 to prove UTF-8 check", utf8Oversize.length < SettingsBackupCodec.MAX_BACKUP_BYTES)
        assertNull("80KB UTF-8 Cyrillic backup MUST be rejected by SettingsBackupCodec.decode", SettingsBackupCodec.decode(utf8Oversize))
        assertNull("Single-quoted backup JSON MUST be rejected", SettingsBackupCodec.decode("{'schemaVersion':4}"))
        assertNull("String schemaVersion MUST be rejected", SettingsBackupCodec.decode("""{"schemaVersion":"4"}"""))

        // 3b. SettingsBackupCodec.decodeFuelCalibrationJson MUST reject single-quoted AOSP JSON & deep nesting
        val singleQuotedFuel = "{'displacementLiters': 2.0, 'volumetricEfficiencyPct': 91.0}"
        val decodedSingleQuoted = SettingsBackupCodec.decodeFuelCalibrationJson(singleQuotedFuel)
        assertEquals("Single-quoted fuel JSON must fall back to default 1.6L", 1.6, decodedSingleQuoted.displacementLiters, 1e-6)

        val deepFuel = """{"displacementLiters":2.0,"nest":""" + "[".repeat(40) + "1" + "]".repeat(40) + "}"
        val decodedDeepFuel = SettingsBackupCodec.decodeFuelCalibrationJson(deepFuel)
        assertEquals("Deeply nested fuel JSON must fall back to default 1.6L", 1.6, decodedDeepFuel.displacementLiters, 1e-6)

        val validFuel = SettingsBackupCodec.decodeFuelCalibrationJson(
            """{"displacementLiters":1.8,"volumetricEfficiencyPct":85.0,"stoichAfr":14.7,"fuelDensityGPerL":745.0}"""
        )
        assertEquals(1.8, validFuel.displacementLiters, 1e-6)
        assertEquals(85.0, validFuel.volumetricEfficiencyPct, 1e-6)

        // 3c & 3d. Corrupt .bak MUST NOT be blindly promoted; 0-byte & .bak failures accurately diagnosed
        val filesDir = tmp.newFolder("bug010_prefs")
        val sdDir = tmp.newFolder("bug010_sd")
        val backupFile = File(sdDir, "backup.json")
        val bakFile = File(sdDir, "backup.json.bak")
        val candidates = listOf(backupFile to true)
        val prefsStore = PrefsStore(createFakeContext(filesDir, createInMemorySharedPrefs())) { candidates }
        val mgr = BackupRotationManager { 50_000L }

        // Missing primary + corrupt .bak -> must NOT promote .bak to primary, and must report CORRUPT_OR_INVALID_JSON
        bakFile.writeText("{corrupt_bak", StandardCharsets.UTF_8)
        assertNull("Corrupt .bak must return null from readBounded", SettingsBackupCodec.readBounded(backupFile))
        assertFalse("Corrupt .bak MUST NOT be promoted to backup.json", backupFile.exists())
        assertTrue("Corrupt .bak must remain untouched as .bak", bakFile.exists())

        val corruptBakReport = mgr.importWithDiagnosticsAndUndo(prefsStore, candidates)
        assertEquals(
            "Missing primary + corrupt .bak must classify as CORRUPT_OR_INVALID_JSON (not FILE_NOT_FOUND)",
            BackupFailureReason.CORRUPT_OR_INVALID_JSON,
            corruptBakReport.reason
        )
        assertFalse("Diagnosing corrupt .bak must NOT promote it to backup.json", backupFile.exists())

        // Missing primary + oversize .bak -> OVERSIZE_REJECTED (not FILE_NOT_FOUND)
        bakFile.writeText("x".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES + 128), StandardCharsets.UTF_8)
        assertEquals(
            "Missing primary + oversize .bak must classify as OVERSIZE_REJECTED",
            BackupFailureReason.OVERSIZE_REJECTED,
            mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason
        )

        // Missing primary + 0-byte .bak -> CORRUPT_OR_INVALID_JSON
        bakFile.writeBytes(ByteArray(0))
        assertEquals(
            "Missing primary + 0-byte .bak must classify as CORRUPT_OR_INVALID_JSON",
            BackupFailureReason.CORRUPT_OR_INVALID_JSON,
            mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason
        )

        // Missing primary + future-schema .bak -> UNSUPPORTED_SCHEMA_VERSION
        bakFile.writeText("""{"schemaVersion":99}""", StandardCharsets.UTF_8)
        assertEquals(
            "Missing primary + future-schema .bak must classify as UNSUPPORTED_SCHEMA_VERSION",
            BackupFailureReason.UNSUPPORTED_SCHEMA_VERSION,
            mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason
        )
        assertTrue(bakFile.delete())

        // 0-byte primary backup.json -> CORRUPT_OR_INVALID_JSON (NOT SYMLINK_OR_IO_ERROR!)
        backupFile.writeBytes(ByteArray(0))
        assertEquals(
            "0-byte backup.json must classify as CORRUPT_OR_INVALID_JSON (not SYMLINK_OR_IO_ERROR)",
            BackupFailureReason.CORRUPT_OR_INVALID_JSON,
            mgr.importWithDiagnosticsAndUndo(prefsStore, candidates).reason
        )
        assertTrue(backupFile.delete())

        // Positive control: valid .bak IS recovered & promoted cleanly when primary is missing
        val validSnapshot = SettingsBackupCodec.encode(prefsStore.buildBackupSnapshot().copy(skin = LauncherSkin.NIGHT_DRIVE))
        bakFile.writeText(validSnapshot, StandardCharsets.UTF_8)
        val recovered = SettingsBackupCodec.readBounded(backupFile)
        assertNotNull("Valid .bak must recover cleanly", recovered)
        assertEquals(LauncherSkin.NIGHT_DRIVE, recovered!!.skin)
        assertTrue("Valid .bak should be promoted to primary backup.json", backupFile.exists())
    }

    // =========================================================================
    // 4. BUG-011 (P1): Weather calendar date anchor, strict tomorrow lookup, midnight relabel
    // =========================================================================

    @Test
    fun bug011_weatherNeverAnchorsToIndex0NeverFakesTomorrowAndRelabelsAcrossMidnight() = runBlocking {
        // 4a. Past-date forecast omitting `today` MUST NOT label index 0 as "Сегодня" or index 1 as "Завтра"
        val pastJson = JSONObject().put(
            "daily",
            JSONObject()
                .put("time", JSONArray(listOf("2020-01-01", "2020-01-02", "2020-01-03")))
                .put("temperature_2m_min", JSONArray(listOf(-2.0, -3.0, 1.0)))
                .put("temperature_2m_max", JSONArray(listOf(1.0, 2.0, 4.0)))
                .put("weather_code", JSONArray(listOf(61, 61, 0)))
                .put("precipitation_probability_max", JSONArray(listOf(80, 70, 10)))
                .put("wind_speed_10m_max", JSONArray(listOf(12.0, 15.0, 8.0)))
        )
        val pastDays = WeatherForecastModel.parseOpenMeteoDaily(pastJson)
        assertEquals(3, pastDays.size)
        assertNotEquals("parseOpenMeteoDaily must NOT anchor index 0 to 'Сегодня'", "Сегодня", pastDays[0].dayLabelRu)
        assertNotEquals("parseOpenMeteoDaily must NOT anchor index 1 to 'Завтра'", "Завтра", pastDays[1].dayLabelRu)
        assertEquals("Ср", pastDays[0].dayLabelRu)
        assertEquals("Чт", pastDays[1].dayLabelRu)

        // 4b. decodeForecastJson omitting `today` MUST NOT anchor index 0 to "Сегодня"
        val decodedPast = WeatherForecastModel.decodeForecastJson(WeatherForecastModel.encodeForecastJson(pastDays))
        assertEquals("Ср", decodedPast[0].dayLabelRu)
        assertEquals("Чт", decodedPast[1].dayLabelRu)

        // 4c. computeNextDayIceOutlook MUST strictly match today+1 (never 1-day fallback, never index 1 fallback)
        val today = LocalDate.now()
        val onlyTodayHigh = listOf(
            DailyWeatherForecast(today.toString(), "Сегодня", -3, 1, 61, 80, 15, BlackIceRisk.HIGH)
        )
        val oneDayOutlook = WeatherForecastModel.computeNextDayIceOutlook(onlyTodayHigh, today)
        assertEquals("1-day forecast for today must NOT masquerade as tomorrow", BlackIceRisk.NONE, oneDayOutlook.risk)
        assertEquals("Прогноз на завтра недоступен", oneDayOutlook.summaryRu)
        assertEquals(
            "Default-today computeNextDayIceOutlook on 1-day today forecast must be NONE",
            BlackIceRisk.NONE,
            WeatherForecastModel.computeNextDayIceOutlook(onlyTodayHigh).risk
        )

        val badDateDays = listOf(
            DailyWeatherForecast("bad0", "bad0", 0, 2, 0, 10, 5, BlackIceRisk.NONE),
            DailyWeatherForecast("bad1", "bad1", -2, 1, 61, 80, 10, BlackIceRisk.HIGH)
        )
        assertEquals(
            "Unparseable dates must NEVER fall back to days[1]",
            BlackIceRisk.NONE,
            WeatherForecastModel.computeNextDayIceOutlook(badDateDays).risk
        )

        val shiftedDays = listOf(
            DailyWeatherForecast(today.minusDays(1).toString(), "Вч", -2, 1, 61, 80, 10, BlackIceRisk.HIGH),
            DailyWeatherForecast(today.toString(), "Сегодня", -1, 2, 3, 10, 8, BlackIceRisk.CAUTION),
            DailyWeatherForecast(today.plusDays(1).toString(), "Завтра", 12, 18, 0, 0, 5, BlackIceRisk.NONE)
        )
        assertEquals(
            "Default-today computeNextDayIceOutlook must pick exact today+1 (index 2, NONE), not index 1 (CAUTION)",
            BlackIceRisk.NONE,
            WeatherForecastModel.computeNextDayIceOutlook(shiftedDays).risk
        )

        // 4d. WeatherRepository uses clock-derived LocalDate on fetch, midnight refresh, and offline disk reload
        val wFiles = tmp.newFolder("bug011_weather")
        val prefsStore = PrefsStore(createFakeContext(wFiles, createInMemorySharedPrefs()))
        val zone = ZoneId.systemDefault()
        var wallMs = LocalDateTime.of(2026, 12, 10, 23, 55).atZone(zone).toInstant().toEpochMilli()
        var monoMs = 10_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val body = JSONObject()
            .put("current", JSONObject().put("temperature_2m", -4.0).put("apparent_temperature", -8.0).put("weather_code", 71).put("wind_speed_10m", 14.0))
            .put(
                "daily",
                JSONObject()
                    .put("time", JSONArray(listOf("2026-12-10", "2026-12-11", "2026-12-12", "2026-12-13", "2026-12-14")))
                    .put("temperature_2m_min", JSONArray(listOf(-8.0, -3.0, -10.0, -5.0, 1.0)))
                    .put("temperature_2m_max", JSONArray(listOf(-2.0, 2.0, -4.0, 0.0, 4.0)))
                    .put("weather_code", JSONArray(listOf(71, 61, 3, 2, 0)))
                    .put("precipitation_probability_max", JSONArray(listOf(40, 80, 10, 20, 5)))
                    .put("wind_speed_10m_max", JSONArray(listOf(14.0, 22.0, 10.0, 12.0, 8.0)))
            ).toString()
        val repo1 = WeatherRepository(
            context = createFakeContext(wFiles, createInMemorySharedPrefs()),
            prefsStore = prefsStore,
            scope = scope,
            nowWallMs = { wallMs },
            nowMonoMs = { monoMs },
            isOnlineOverride = { true },
            bodyFetcher = { body }
        )
        repo1.refreshIfStale(55.3549, 86.0873, force = true)
        var tries = 0
        while ((repo1.dailyForecast.value.isEmpty() || repo1.isRefreshing.value) && tries++ < 100) delay(15L)
        assertEquals("Сегодня", repo1.dailyForecast.value[0].dayLabelRu)
        assertEquals("Завтра", repo1.dailyForecast.value[1].dayLabelRu)

        // Roll clock past midnight by 10 minutes (<30m fresh cache window) and call refreshIfStale
        wallMs = LocalDateTime.of(2026, 12, 11, 0, 5).atZone(zone).toInstant().toEpochMilli()
        monoMs += 600_000L
        repo1.refreshIfStale(55.3549, 86.0873, force = false)
        assertEquals("After midnight rollover, Dec 10 must become weekday 'Чт'", "Чт", repo1.dailyForecast.value[0].dayLabelRu)
        assertEquals("After midnight rollover, Dec 11 must become 'Сегодня'", "Сегодня", repo1.dailyForecast.value[1].dayLabelRu)
        assertEquals("After midnight rollover, Dec 12 must become 'Завтра'", "Завтра", repo1.dailyForecast.value[2].dayLabelRu)
        repo1.close()

        // Cold offline reload on Dec 11 must also relabel cached Dec 10..14 against clock-derived Dec 11
        val repo2 = WeatherRepository(
            context = createFakeContext(wFiles, createInMemorySharedPrefs()),
            prefsStore = prefsStore,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            nowWallMs = { wallMs },
            nowMonoMs = { monoMs },
            isOnlineOverride = { false },
            bodyFetcher = null
        )
        assertEquals("Чт", repo2.dailyForecast.value[0].dayLabelRu)
        assertEquals("Сегодня", repo2.dailyForecast.value[1].dayLabelRu)
        assertEquals("Завтра", repo2.dailyForecast.value[2].dayLabelRu)
        repo2.close()
        scope.cancel()

        // 4e. WeatherForecastSheet must derive today from nowEpochMs and pass to relabelForDate & computeNextDayIceOutlook
        val sheetSrc = File(resolveMainSrcRoot(), "ui/sheets/WeatherForecastSheet.kt").readText(StandardCharsets.UTF_8)
        assertTrue(
            "WeatherForecastSheet must compute today from nowEpochMs via Instant.ofEpochMilli",
            sheetSrc.contains("Instant.ofEpochMilli(nowEpochMs)")
        )
        assertTrue(
            "WeatherForecastSheet must relabel cached dailyForecast with relabelForDate",
            sheetSrc.contains("WeatherForecastModel.relabelForDate(")
        )
        assertTrue(
            "WeatherForecastSheet must pass today into computeNextDayIceOutlook",
            sheetSrc.contains("WeatherForecastModel.computeNextDayIceOutlook(") && sheetSrc.contains(", today)")
        )
    }

    // =========================================================================
    // 5. BUG-014 (P1): TripHistoryStore schemaVersion=2 non-clobber & PrefsStore >4KiB non-wipe
    // =========================================================================

    @Test
    fun bug014_tripHistoryFutureSchemaReadOnlyNonClobberAndPrefsStoreCheckedPreferredApps() {
        // 5a. TripHistoryStore with schemaVersion=2 MUST latch read-only and preserve file untouched on disk
        val futureDir = tmp.newFolder("bug014_future_trips")
        val futureFile = File(futureDir, TripHistoryStore.HISTORY_FILENAME)
        val futurePayload = """{"schemaVersion":2,"trips":[{"id":7,"startMs":1000,"endMs":2000,"distKm":15.0,"durSec":900}],"futureMeta":"preserve-me"}"""
        futureFile.writeText(futurePayload, StandardCharsets.UTF_8)

        val futureStore = TripHistoryStore(futureDir)
        assertTrue("Future schema store loads empty v1 view", futureStore.history.value.trips.isEmpty())
        assertFalse(
            "recordCompletedTrip MUST refuse destructive overwrite when schemaVersion > 1",
            futureStore.recordCompletedTrip(1_000L, 601_000L, 12.0, 600L, 80.0, endLabel = "New")
        )
        assertFalse(
            "recordParkedPin MUST refuse destructive overwrite when schemaVersion > 1",
            futureStore.recordParkedPin(55.3549, 86.0873, 5_000L, "Дом")
        )
        assertFalse("clearParkedPin must refuse when futureSchemaReadOnly", futureStore.clearParkedPin())
        assertFalse("clearTripEntries must refuse when futureSchemaReadOnly", futureStore.clearTripEntries())
        assertEquals(
            "Future schemaVersion=2 file on disk MUST remain byte-for-byte untouched",
            futurePayload,
            futureFile.readText(StandardCharsets.UTF_8)
        )

        // Corrupt v1 file is NOT read-only (can recover by writing new valid v1 trip)
        val corruptDir = tmp.newFolder("bug014_corrupt_trips")
        File(corruptDir, TripHistoryStore.HISTORY_FILENAME).writeText("{corrupt_json", StandardCharsets.UTF_8)
        val corruptStore = TripHistoryStore(corruptDir)
        assertTrue(corruptStore.history.value.trips.isEmpty())
        assertTrue(
            "Corrupt history file should allow writing a fresh valid trip",
            corruptStore.recordCompletedTrip(1_000L, 601_000L, 8.5, 600L, 70.0, endLabel = "Восстановлено")
        )
        assertEquals(1, corruptStore.history.value.trips.size)

        // 5b. PrefsStore MUST wire PreferredAppsConfig.encodeJsonChecked and preserve valid bindings on oversized write
        val prefsSrc = File(resolveMainSrcRoot(), "data/PrefsStore.kt").readText(StandardCharsets.UTF_8)
        assertTrue(
            "PrefsStore.kt must call PreferredAppsConfig.encodeJsonChecked(",
            prefsSrc.contains("PreferredAppsConfig.encodeJsonChecked(")
        )
        assertFalse(
            "PrefsStore.kt must NOT call unchecked PreferredAppsConfig.encodeJson(",
            prefsSrc.contains("PreferredAppsConfig.encodeJson(")
        )

        val sp = createInMemorySharedPrefs()
        val pFiles = tmp.newFolder("bug014_prefs")
        val prefsStore = PrefsStore(createFakeContext(pFiles, sp))
        val initialPreferred = PreferredAppsConfig(navigationPackage = "ru.yandex.yandexmaps", musicPackage = "ru.yandex.music")
        prefsStore.updatePrefs { it.copy(preferredApps = initialPreferred) }
        PrefsStore.flushPendingBackgroundCommits()
        val storedInitialJson = sp.getString(PrefsKeys.PREFERRED_APPS, null)
        assertNotNull("Valid preferredApps must be persisted", storedInitialJson)
        assertEquals("ru.yandex.yandexmaps", PreferredAppsConfig.decodeJson(storedInitialJson).navigationPackage)

        // Trigger the >maxBytes rejection path on live PrefsStore (reactive updatePrefs AND applyBackupSnapshot)
        val setter = PrefsStore::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("setMaxPreferredAppsBytes") && it.parameterTypes.size == 1
        }
        assertNotNull("PrefsStore must expose internal maxPreferredAppsBytes ceiling for deterministic verification", setter)
        setter!!.isAccessible = true
        setter.invoke(prefsStore, 8)

        val replacement = PreferredAppsConfig(navigationPackage = "ru.dublgis.dgismobile", musicPackage = "com.aimp.player")
        prefsStore.updatePrefs { it.copy(preferredApps = replacement) }
        PrefsStore.flushPendingBackgroundCommits()
        assertEquals(
            "Oversized preferredApps updatePrefs must preserve existing in-memory navigationPackage",
            "ru.yandex.yandexmaps",
            prefsStore.state.value.preferredApps.navigationPackage
        )
        assertEquals(
            "Oversized preferredApps updatePrefs must preserve existing persisted SharedPreferences binding",
            storedInitialJson,
            sp.getString(PrefsKeys.PREFERRED_APPS, null)
        )

        val backupWithReplacement: SettingsBackupSnapshot = prefsStore.buildBackupSnapshot().copy(preferredApps = replacement)
        prefsStore.applyBackupSnapshot(backupWithReplacement)
        PrefsStore.flushPendingBackgroundCommits()
        assertEquals(
            "Oversized preferredApps applyBackupSnapshot must preserve existing in-memory navigationPackage",
            "ru.yandex.yandexmaps",
            prefsStore.state.value.preferredApps.navigationPackage
        )
        assertEquals(
            "Oversized preferredApps applyBackupSnapshot must preserve existing persisted SharedPreferences binding",
            storedInitialJson,
            sp.getString(PrefsKeys.PREFERRED_APPS, null)
        )
    }

    // =========================================================================
    // 6. PROTO-003 (P1): ObdBleManager closes GATT and exits CONNECTED on >=3 LV RESET
    // =========================================================================

    @Test
    fun proto003_obdBleManagerClosesGattAndTransitionsFromConnectedOnRepeatedLvReset() {
        val runtime = DeterministicObdRuntime()
        val manager = ObdBleManager(initialEnabled = true, runtime = runtime)

        // Connect and finish full ELM327 initialization -> CONNECTED
        runtime.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        assertEquals(1, runtime.createdHandles.size)
        val handle = runtime.createdHandles[0]
        handle.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        runtime.drainImmediate()
        handle.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        runtime.drainImmediate()
        handle.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
        runtime.drainImmediate()
        runtime.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)

        for ((idx, expectedCmd) in Elm327Protocol.INIT_COMMANDS.withIndex()) {
            assertEquals("$expectedCmd\r", handle.writtenCommands.last())
            handle.emitNotifyAscii(if (expectedCmd == "ATZ") "ELM327 v1.5\r>" else "OK\r>")
            runtime.drainImmediate()
            if (idx < Elm327Protocol.INIT_COMMANDS.lastIndex) {
                runtime.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
            }
        }
        assertEquals(ObdConnectionStatus.CONNECTED, manager.state.value.status)

        // First live poll cycle: ATRV + 0105 -> populate live readings
        runtime.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        handle.emitNotifyAscii("14.2V\r>")
        runtime.drainImmediate()
        runtime.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        handle.emitNotifyAscii("41 05 7A\r>")
        runtime.drainImmediate()
        assertEquals(82, manager.state.value.coolantTempC)

        // Drive 4 consecutive LV RESET adapter brownout frames
        for (i in 1..4) {
            runtime.advanceBy(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS)
            handle.emitNotifyAscii("LV RESET\r>")
            runtime.drainImmediate()
        }

        assertTrue(
            "4 consecutive LV RESET frames MUST close GATT to break livelock (closeCount=${handle.closeCount})",
            handle.closeCount >= 1
        )
        assertNotEquals(
            "ObdBleManager MUST transition away from CONNECTED after repeated LV RESET so SafetyCoPilot resets",
            ObdConnectionStatus.CONNECTED,
            manager.state.value.status
        )
        assertNull("Stale coolantTempC must be cleared on LV RESET disconnect", manager.state.value.coolantTempC)
        manager.close()
    }

    // =========================================================================
    // 7. PROTO-019 (P2): RadioController.dispatchRadioIntent rejects >32-char AM/kHz extras
    // =========================================================================

    @Test
    fun proto019_radioControllerDispatchIntentRejectsOver32CharAmAndKhzExtras() {
        val controller = RadioController(
            initialFreqTenths = 985,
            onDispatchCommand = {},
            onSendBroadcast = {},
            clockMs = { 10_000L }
        )

        // Vector 1: >32-char fmoram ending in "AM" must NOT be truncated to 32 spaces and parsed as FM 102.3
        controller.dispatchRadioIntent(RadioController.ACTION_FREQ_VALUE) { key ->
            when (key) {
                "fmoram" -> " ".repeat(32) + "AM"
                "freqstr" -> "102.3"
                else -> null
            }
        }
        assertEquals(
            "Over-32-char fmoram ending in 'AM' MUST be rejected (must not tune to 1023)",
            985,
            controller.state.value.freqTenths
        )

        // Vector 2: >32-char freqstr ending in "kHz" must NOT be truncated to "102.3   ..." and parsed as FM 102.3
        controller.dispatchRadioIntent(RadioController.ACTION_FREQ_VALUE) { key ->
            when (key) {
                "fmoram" -> "FM1"
                "freqstr" -> "102.3" + " ".repeat(27) + "kHz"
                else -> null
            }
        }
        assertEquals(
            "Over-32-char freqstr ending in 'kHz' MUST be rejected (must not tune to 1023)",
            985,
            controller.state.value.freqTenths
        )

        // Vector 3: Combined >32-char AM + kHz extras
        controller.dispatchRadioIntent(RadioController.ACTION_FREQ_VALUE) { key ->
            when (key) {
                "fmoram" -> " ".repeat(32) + "AM"
                "freqstr" -> "102.3" + " ".repeat(27) + "kHz"
                else -> null
            }
        }
        assertEquals(985, controller.state.value.freqTenths)

        // Vector 4: Over-32-char String freq extra on ACTION_UPDATE_FREQ
        controller.dispatchRadioIntent(RadioController.ACTION_UPDATE_FREQ) { key ->
            when (key) {
                "freq" -> "102300" + " ".repeat(27) + "kHz"
                else -> null
            }
        }
        assertEquals(985, controller.state.value.freqTenths)

        // Positive control: legitimate <=32-char FM broadcast still tunes normally
        controller.dispatchRadioIntent(RadioController.ACTION_FREQ_VALUE) { key ->
            when (key) {
                "fmoram" -> "FM1"
                "freqstr" -> "104.3 MHz"
                else -> null
            }
        }
        assertEquals(1043, controller.state.value.freqTenths)
    }

    // =========================================================================
    // 8. ARCH-007 (Nit): MbtilesReader reuses TileHeaderConstants from domain/
    // =========================================================================

    @Test
    fun arch007_mbtilesReaderReusesTileHeaderConstantsFromDomain() {
        assertTrue(
            "MbtilesReader.TILE_LOOKUP_SQL must use TileHeaderConstants.MIN_VALID_WEBP_BYTES (${TileHeaderConstants.MIN_VALID_WEBP_BYTES})",
            MbtilesReader.TILE_LOOKUP_SQL.contains(
                "BETWEEN ${TileHeaderConstants.MIN_VALID_WEBP_BYTES} AND ${TileHeaderConstants.MAX_TILE_BYTES}"
            )
        )
        val src = File(resolveMainSrcRoot(), "data/MbtilesReader.kt").readText(StandardCharsets.UTF_8)
        assertTrue("MbtilesReader.kt must import TileHeaderConstants", src.contains("import tools.hulauncher.domain.TileHeaderConstants"))
        assertFalse("MbtilesReader.kt must not duplicate SQLITE_HEADER_BYTES", src.contains("SQLITE_HEADER_BYTES ="))
        assertFalse("MbtilesReader.kt must not duplicate SQLITE_HEADER_MAGIC", src.contains("SQLITE_HEADER_MAGIC ="))
        assertFalse("MbtilesReader.kt must not duplicate MIN_TILE_BLOB_BYTES", src.contains("MIN_TILE_BLOB_BYTES ="))

        // Live header validation check
        val validHdr = ByteArray(TileHeaderConstants.SQLITE_HEADER_BYTES).apply {
            System.arraycopy(TileHeaderConstants.SQLITE_HEADER_MAGIC_ASCII.toByteArray(StandardCharsets.US_ASCII), 0, this, 0, 16)
            this[16] = 0x10; this[17] = 0x00 // 4096-byte page size
            this[18] = 1; this[19] = 1       // legacy rollback journal (non-WAL)
        }
        val goodFile = File(tmp.root, "valid_hdr.mbtiles").apply { writeBytes(validHdr) }
        val badFile = File(tmp.root, "bad_hdr.mbtiles").apply { writeBytes(ByteArray(100)) }
        assertTrue(MbtilesReader.hasValidSafeSqliteHeader(goodFile, rejectWal = true))
        assertFalse(MbtilesReader.hasValidSafeSqliteHeader(badFile, rejectWal = true))
    }

    // =========================================================================
    // 9. ARCH-004 (Nit): LacettiApp & MainActivity route to ObdBluetoothPermissionPolicy.evaluate
    // =========================================================================

    @Test
    fun arch004_lacettiAppAndMainActivityRouteToObdPermissionPolicyEvaluate() {
        val root = resolveMainSrcRoot()
        val legacyCalls = listOf(
            "ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(",
            "ObdBluetoothPermissionPolicy.shouldRequestBluetoothConnect(",
            "ObdBluetoothPermissionPolicy.isBluetoothPermissionDenied(",
            "ObdBluetoothPermissionPolicy.buildBluetoothConnectRequestPermissions(",
            "ObdBluetoothPermissionPolicy.resolveRuntimeReconcileAction(",
            "ObdBluetoothPermissionPolicy.resolvePermissionResultAction("
        )
        for (fileName in listOf("LacettiApp.kt", "MainActivity.kt")) {
            val src = File(root, fileName).readText(StandardCharsets.UTF_8)
            assertTrue(
                "$fileName must route production calls to ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(...))",
                src.contains("ObdBluetoothPermissionPolicy.evaluate(") && src.contains("ObdBluetoothPermissionState(")
            )
            for (legacy in legacyCalls) {
                assertFalse("$fileName must not call legacy wrapper $legacy directly", src.contains(legacy))
            }
        }

        // Live parity between evaluate(state), LacettiApp companion helpers, and ObdBluetoothPermissionPolicy direct calls (ARCH-002)
        for (sdk in listOf(28, 31)) {
            for (enabled in listOf(false, true)) {
                for (granted in listOf(false, true)) {
                    val expected = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(sdk, enabled, granted))
                    assertEquals(expected.isDenied, LacettiApp.isObdBluetoothPermissionDenied(sdk, enabled, granted))
                    assertEquals(expected.shouldRequest, LacettiApp.shouldPromptObdBluetoothConnect(sdk, enabled, granted))
                    assertEquals(expected.runtimeReconcile, ObdBluetoothPermissionPolicy.resolveRuntimeReconcileAction(sdk, enabled, granted))
                    assertEquals(expected.permissionResult, ObdBluetoothPermissionPolicy.resolvePermissionResultAction(sdk, granted, enabled))
                    assertEquals(expected.requestPermissions, ObdBluetoothPermissionPolicy.buildBluetoothConnectRequestPermissions(sdk, enabled, granted))
                    assertEquals(expected.shouldRequest, ObdBluetoothPermissionPolicy.shouldRequestBluetoothConnect(sdk, enabled, granted))
                }
                assertEquals(
                    ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(sdk, true, enabled)).hasPermission,
                    ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(sdk, enabled)
                )
            }
        }
    }

    // =========================================================================
    // Test helpers
    // =========================================================================

    private fun resolveMainSrcRoot(): File {
        val candidates = listOf(
            File("src/main/java/tools/hulauncher"),
            File("app/src/main/java/tools/hulauncher")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from cwd=${File("").absolutePath}")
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

    private data class ScheduledTask(val runAtMs: Long, val order: Long, val block: () -> Unit)

    private class DeterministicObdHandle(
        private val runtime: DeterministicObdRuntime,
        private val callbacks: ObdGattCallbacks
    ) : ObdGattHandle {
        val writtenCommands = mutableListOf<String>()
        var closeCount = 0
            private set

        override fun discoverServices(): Boolean = true
        override fun resolveUart(): Boolean = true
        override fun enableNotifications(): NotifyEnableResult = NotifyEnableResult.WRITE_STARTED
        override fun writeCommand(bytes: ByteArray): Boolean {
            writtenCommands += String(bytes, Charsets.US_ASCII)
            runtime.postEvent { callbacks.onCharacteristicWrite(this, ObdBleManager.GATT_SUCCESS) }
            return true
        }
        override fun close() { closeCount++ }

        fun emitConnectionState(status: Int, newState: Int) {
            runtime.postEvent { callbacks.onConnectionStateChange(this, status, newState) }
        }
        fun emitServicesDiscovered(status: Int) {
            runtime.postEvent { callbacks.onServicesDiscovered(this, status) }
        }
        fun emitDescriptorWrite(status: Int) {
            runtime.postEvent { callbacks.onDescriptorWrite(this, status) }
        }
        fun emitNotifyAscii(text: String) {
            val bytes = text.toByteArray(Charsets.US_ASCII)
            runtime.postEvent { callbacks.onCharacteristicChanged(this, bytes) }
        }
    }

    private class DeterministicObdRuntime : ObdActorRuntime {
        var nowMs = 0L
            private set
        private var started = false
        private var shutDown = false
        val createdHandles = mutableListOf<DeterministicObdHandle>()
        private val immediateQueue = ArrayDeque<() -> Unit>()
        private val delayedWork = mutableListOf<ScheduledTask>()
        private var orderCounter = 0L

        override fun postControl(block: () -> Unit) {
            if (shutDown) return
            started = true
            immediateQueue.addLast(block)
        }
        override fun postIfStarted(block: () -> Unit) {
            if (shutDown || !started) return
            immediateQueue.addLast(block)
        }
        fun postEvent(block: () -> Unit) {
            if (shutDown || !started) return
            immediateQueue.addLast(block)
        }
        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
            if (shutDown || !started) return
            delayedWork.add(ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), ++orderCounter, block))
        }
        override fun cancelPendingWork() { delayedWork.clear() }
        override fun shutdown(onWorkerCleanup: () -> Unit) {
            if (shutDown) return
            shutDown = true
            immediateQueue.clear()
            delayedWork.clear()
            onWorkerCleanup()
        }
        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String> {
            val h = DeterministicObdHandle(this, callbacks)
            createdHandles += h
            return h to "OBDII BLE"
        }
        override fun logWarn(message: String) = Unit

        fun drainImmediate() {
            while (immediateQueue.isNotEmpty()) immediateQueue.removeFirst().invoke()
        }
        fun advanceBy(deltaMs: Long) {
            val target = nowMs + deltaMs
            while (true) {
                drainImmediate()
                val next = delayedWork.minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.order })
                if (next == null || next.runAtMs > target) break
                delayedWork.remove(next)
                nowMs = next.runAtMs
                next.block()
            }
            nowMs = target
            drainImmediate()
        }
    }
}
