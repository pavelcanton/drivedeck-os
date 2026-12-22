package tools.hulauncher.automotive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.EngineWarmupTracker
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.ObdBluetoothPermissionPolicy
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.TileValidation
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ChimePattern
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioProtocol
import tools.hulauncher.service.SafetyCoPilotRuntime
import tools.hulauncher.service.TelemetryState
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Locale
import java.util.zip.CRC32

/**
 * Law-3 Red->Green regression contract suite covering all 31 C2_KT_CORE_CONTRACTS Spec IDs
 * (plus Kotlin PROTO-008/009/010 parity with Node MBTiles validators).
 */
class CoreContractsV7Test {

    // =========================================================================
    // SEC-001 (P0) & BUG-009 (P1) & MATH-016 (P2): SubsystemHealthDiagnostics
    // =========================================================================

    @Test
    fun sec001_redactsAuthorizationMultiTokenPreTruncationPhonesMacsAndKeyedCoords() {
        val rawAuth = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secretPayload.sig123\n" +
            "Authorization: Basic dXNlcjpzZWNyZXRwYXNz\n" +
            "Authorization: Token tokA tokB\n" +
            "MAC aa-bb-cc-dd-ee-ff\n" +
            "phone +1-555-234-5678 and 8\n1234567890\n" +
            "lat=55.354968 lon=86.087314 and latitude: -0.004, longitude: -0.004"

        val redacted = SubsystemHealthDiagnostics.redactPii(rawAuth)
        assertFalse("Bearer JWT leaked: $redacted", redacted.contains("eyJhbGci"))
        assertFalse("Bearer sig leaked: $redacted", redacted.contains("sig123"))
        assertFalse("Basic credential leaked: $redacted", redacted.contains("dXNlcjpzZWNyZXRwYXNz"))
        assertFalse("Multi-token Authorization leaked: $redacted", redacted.contains("tokB"))
        assertFalse("Hyphenated MAC leaked: $redacted", redacted.contains("aa-bb-cc-dd-ee-ff"))
        assertTrue("Expected [MAC_REDACTED]", redacted.contains("[MAC_REDACTED]"))
        assertFalse("E.164 phone leaked: $redacted", redacted.contains("555-234-5678"))
        assertTrue("PHONE_RE must NOT swallow newline across '8\\n1234567890'", redacted.contains("8\n1234567890"))
        assertFalse("Keyed lat/lon leaked: $redacted", redacted.contains("55.354968"))
        assertTrue("Keyed lat/lon must approximate to 55.4,86.1", redacted.contains("[COORD_APPROX_55.4,86.1]"))
        assertFalse("Post-rounding -0.0 must canonicalize to 0.0: $redacted", redacted.contains("-0.0"))
        assertTrue("Expected [COORD_APPROX_0.0,0.0]", redacted.contains("[COORD_APPROX_0.0,0.0]"))

        // Boundary truncation: secret straddling offset 1024 must be redacted BEFORE truncation
        val boundaryNotes = "a".repeat(1_016) + "alice@secret.example"
        val report = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4", sdkInt = 28, deviceModel = "YT5760B", items = emptyList(),
            extraNotes = boundaryNotes
        )
        assertFalse("Boundary-straddling email prefix leaked: $report", report.contains("alice@"))
    }

    @Test
    fun bug009_prefsUnhealthyEmitsDegradedWarningAndActionableHint() {
        val base = HealthDiagnosticsInput(
            hasGpsFix = true, satellitesUsed = 8, hasLocationPermission = true,
            obdEnabled = true, obdConnected = true, obdPermissionDenied = false,
            mbtilesCode = MbtilesDiagnosticCode.OK, externalMbtilesTileCount = 100,
            notifListenerBound = true, isLowRamDevice = false,
            fmRadioAvailable = true, audioMuted = false, canLightActive = false,
            prefsHealthy = false, backupExists = true
        )
        val storageWithBackup = SubsystemHealthDiagnostics.evaluate(base).first { it.id == "storage" }
        assertEquals(HealthStatus.WARN, storageWithBackup.status)
        assertFalse(
            "prefsHealthy=false must NOT claim 'Настройки в норме': ${storageWithBackup.detailRu}",
            storageWithBackup.detailRu.contains("Настройки в норме")
        )
        assertFalse("prefsHealthy=false must provide actionable actionHintRu", storageWithBackup.actionHintRu.isNullOrBlank())

        val storageNoBackup = SubsystemHealthDiagnostics.evaluate(base.copy(backupExists = false)).first { it.id == "storage" }
        assertEquals(HealthStatus.WARN, storageNoBackup.status)
        assertFalse(storageNoBackup.detailRu.contains("Настройки в норме"))
        assertFalse(storageNoBackup.actionHintRu.isNullOrBlank())
    }

    // =========================================================================
    // SEC-002 (P0) & BUG-010 (P1): BackupDiagnostics & StrictJsonGuard
    // =========================================================================

    @Test
    fun sec002AndBug010_backupDiagnosticsRejectsSingleQuotesCommentsUtf8OversizeAndStringSchema() {
        // StrictJsonGuard must exist in automotive/ (zero cycle with data/)
        assertNotNull(
            "StrictJsonGuard must exist in tools.hulauncher.automotive",
            runCatching { Class.forName("tools.hulauncher.automotive.StrictJsonGuard") }.getOrNull()
        )
        // Reusable unified validator for SettingsBackupCodec parity (BUG-010)
        assertTrue(
            "BackupDiagnostics must expose validateBackupPayloadStructure",
            BackupDiagnostics::class.java.methods.any { it.name == "validateBackupPayloadStructure" }
        )

        // Single-quoted strings, comments, unquoted keys, trailing commas must be rejected
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("{'schemaVersion':4}"))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""/* comment */{"schemaVersion":4}"""))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""// line\n{"schemaVersion":4}"""))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""{schemaVersion:4}"""))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":4,}"""))
        // Strict integer schemaVersion: String/Boolean/Double must be rejected
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":"4"}"""))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":true}"""))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":4.5}"""))
        // 0-byte empty payload -> CORRUPT_OR_INVALID_JSON
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload(""))
        // UTF-8 byte cap: 40,000 Cyrillic chars = 40,000 UTF-16 chars (<= 65536) but 80,000 UTF-8 bytes (> 65536)!
        val utf8Oversize = """{"schemaVersion":4,"note":"${"Б".repeat(40_000)}"}"""
        assertTrue(utf8Oversize.length < 65_536)
        assertEquals(BackupFailureReason.OVERSIZE_REJECTED, BackupDiagnostics.classifyJsonPayload(utf8Oversize))
    }

    // =========================================================================
    // SEC-003 (P0) & MATH-016 (P2): FuelEconomyEstimator & PersistedTripState
    // =========================================================================

    @Test
    fun sec003AndMath016_fuelDecoderDepthGuardUpperBoundsNanEncodeAndNegativeZeroCanonicalization() {
        // Depth > 32 must be rejected before JSONArray construction
        val deepPayload = """[{"odo":1000.0,"liters":30.0,"nest":""" + "[".repeat(40) + "1" + "]".repeat(40) + "}]"
        assertTrue(
            "Deeply nested fillups JSON (>32) must be rejected",
            FuelEconomyEstimator.decodeFillupsJson(deepPayload).isEmpty()
        )
        // Upper bounds enforced on decode: odo <= 9_999_999.0, liters <= 250.0
        val absurdFillups = """[{"ts":1,"odo":1000.0,"liters":30.0},{"ts":2,"odo":1500.0,"liters":1e308},{"ts":3,"odo":1e9,"liters":20.0}]"""
        val decoded = FuelEconomyEstimator.decodeFillupsJson(absurdFillups)
        assertEquals("Out-of-range odo/liters entries must be rejected on decode", 1, decoded.size)

        // encodeFillupsJson must sanitize NaN / Infinity without throwing JSONException
        val nanRecords = listOf(
            FuelFillupRecord(1L, Double.NaN, 30.0, Double.POSITIVE_INFINITY),
            FuelFillupRecord(2L, 1000.0, 30.0, Double.NaN),
            FuelFillupRecord(3L, 1500.0, 40.0, 8.0)
        )
        val encoded = FuelEconomyEstimator.encodeFillupsJson(nanRecords)
        val roundTripped = FuelEconomyEstimator.decodeFillupsJson(encoded)
        assertEquals(2, roundTripped.size)
        assertNull(roundTripped[0].computedLPer100Km)

        // MATH-016: -0.0 canonicalized across fromMaf, PersistedTripState.encode, and redactPii
        val negZeroMaf = FuelEconomyEstimator.fromMaf(-0.0, 60.0)!!
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(negZeroMaf.litersPerHour))
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(negZeroMaf.litersPer100Km!!))
        assertFalse("fromMaf(-0.0) must never format '-0.0'", negZeroMaf.formatPrimaryRu().contains("-0.0"))

        val tripEncoded = PersistedTripState.encode(PersistedTripState(distanceKm = -0.0, maxSpeedKmh = -0.0))
        assertFalse("PersistedTripState.encode must never emit '-0.0': $tripEncoded", tripEncoded.contains("-0.0"))
        assertEquals("0.0000,0,0,0.0,0", tripEncoded)
    }

    // =========================================================================
    // SEC-004 (P0), BUG-011..014 (P1), MATH-001 (P1), BUG-092 (P2), BUG-093 (P2)
    // =========================================================================

    @Test
    fun sec004AndBug013_m05DecodersEnforceDepthBidiSanitizationAndExplicitIsNullGuards() {
        val deepTrip = """{"schemaVersion":1,"trips":[{"distKm":5.0,"durSec":300,"x":""" + "[".repeat(40) + "1" + "]".repeat(40) + "}]}"
        assertTrue("TripHistoryLedger must reject depth > 32", TripHistoryLedger.decodeJson(deepTrip).trips.isEmpty())

        val deepWeather = """[{"date":"2026-12-07","min":0,"max":2,"wmo":0,"x":""" + "[".repeat(40) + "1" + "]".repeat(40) + "}]"
        assertTrue("WeatherForecastModel must reject depth > 32", WeatherForecastModel.decodeForecastJson(deepWeather).isEmpty())

        val deepPrefs = """{"nav":"ru.dublgis.dgismobile","x":""" + "[".repeat(40) + "1" + "]".repeat(40) + "}"
        assertNull("PreferredAppsConfig must reject depth > 32", PreferredAppsConfig.decodeJson(deepPrefs).navigationPackage)

        // BiDi override & control char stripping (SEC-004)
        val bidiTripJson = """{"schemaVersion":1,"trips":[{"id":1,"startMs":1000,"endMs":2000,"distKm":5.0,"durSec":300,"avgKmh":60.0,"maxKmh":80.0,"endLabel":"Дом\u202E\u2066\u0007"}],"parkedPin":{"lat":55.355,"lon":86.087,"ts":1000,"label":"ТЦ\u202E\u0000Я"}}"""
        val bidiSnap = TripHistoryLedger.decodeJson(bidiTripJson)
        assertEquals("Дом", bidiSnap.trips.first().endLabel)
        assertEquals("ТЦЯ", bidiSnap.parkedPin?.label)

        // BUG-013: Explicit JSON null / non-string type never coerces to "null" or "123",
        // AND M05 decoders contain ZERO unchecked .optString( calls!
        val nullTrip = """{"schemaVersion":1,"trips":[{"id":1,"startMs":1000,"endMs":2000,"distKm":5.0,"durSec":300,"endLabel":123}],"parkedPin":{"lat":55.355,"lon":86.087,"ts":1000,"label":null}}"""
        val decodedNullTrip = TripHistoryLedger.decodeJson(nullTrip)
        assertEquals("", decodedNullTrip.trips.first().endLabel)
        assertEquals("Парковка", decodedNullTrip.parkedPin?.label)

        val srcRoot = resolveMainSrcRoot()
        for (rel in listOf(
            "automotive/WeatherForecastModel.kt",
            "automotive/TripHistoryLedger.kt",
            "automotive/PreferredAppBindings.kt"
        )) {
            val content = File(srcRoot, rel).readText(StandardCharsets.UTF_8)
            assertFalse(
                "$rel must NOT call unchecked .optString( directly (BUG-013 AOSP 'null' coercion)",
                content.contains(".optString(")
            )
        }
    }

    @Test
    fun bug014AndBug092_tripHistoryFutureSchemaReadOnlyIdOverflowParkedPinAndRoundingSeam() {
        // BUG-014: Future schemaVersion > CURRENT distinguished as read-only via decodeJsonResult
        val decodeResMethod = TripHistoryLedger::class.java.methods.firstOrNull { it.name == "decodeJsonResult" }
        assertNotNull("TripHistoryLedger must expose decodeJsonResult for forward-compat preservation", decodeResMethod)
        val futureRes = decodeResMethod!!.invoke(TripHistoryLedger, """{"schemaVersion":2,"trips":[]}""")
        assertEquals("FutureSchemaReadOnly", futureRes?.javaClass?.simpleName)

        // BUG-092: Long.MAX_VALUE ID does NOT overflow to Long.MIN_VALUE
        val maxIdSnap = TripHistorySnapshot(
            trips = listOf(TripHistoryEntry(Long.MAX_VALUE, 1000L, 2000L, 5.0, 300L, 60.0, 80.0))
        )
        val afterMax = TripHistoryLedger.recordTrip(maxIdSnap, 3000L, 4000L, 5.0, 300L, 80.0)
        assertTrue("Next trip ID must stay positive without wrapping to Long.MIN_VALUE", afterMax.trips.first().id > 0L)
        assertTrue("Next trip ID must not collide with existing IDs", afterMax.trips.first().id != Long.MAX_VALUE)

        // BUG-092: Invalid ParkedPin coords return null (never format "NaN км")
        assertNull(TripHistoryLedger.formatDistanceAndBearingToPinRu(ParkedPin(Double.NaN, 86.08, 1000L), 55.35, 86.08))
        assertNull(TripHistoryLedger.formatDistanceAndBearingToPinRu(ParkedPin(95.0, 86.08, 1000L), 55.35, 86.08))

        // BUG-092: 999.5..999.9 m rounding seam -> "1.0 км", NEVER "1000 м"
        // Delta lat ~ 999.7 m north of (55.0, 86.0): 999.7 / 111194.9266 = 0.0089905 deg
        val pin9997 = ParkedPin(55.0 + 0.0089905, 86.0, 1000L)
        val formattedSeam = TripHistoryLedger.formatDistanceAndBearingToPinRu(pin9997, 55.0, 86.0)!!
        assertFalse("Must never format '1000 м', got: $formattedSeam", formattedSeam.startsWith("1000 м"))
        assertTrue("Expected '1.0 км', got: $formattedSeam", formattedSeam.startsWith("1.0 км"))

        // BUG-092: encodeJson sanitizes NaN/Infinity without throwing; decode enforces endMs >= startMs
        val nanSnap = TripHistorySnapshot(
            trips = listOf(TripHistoryEntry(1L, 5000L, 1000L, Double.NaN, 300L, Double.NaN, Double.POSITIVE_INFINITY, Double.NaN)),
            parkedPin = ParkedPin(Double.NaN, Double.POSITIVE_INFINITY, 1000L)
        )
        val safeEncoded = TripHistoryLedger.encodeJson(nanSnap)
        assertNotNull(safeEncoded)
        val badEndJson = """{"schemaVersion":1,"trips":[{"id":1,"startMs":5000,"endMs":1000,"distKm":5.0,"durSec":300}]}"""
        val decodedTrip = TripHistoryLedger.decodeJson(badEndJson).trips.first()
        assertTrue("Decoded endMs must be >= startMs", decodedTrip.endedAtEpochMs >= decodedTrip.startedAtEpochMs)
    }

    @Test
    fun bug014AndBug093_preferredAppsBoundedCheckBtSegmentMatchingTrailingDotAndVolumeOverflow() {
        // BUG-014: Oversized >4 KiB preferredApps write validation helper
        assertTrue(
            "PreferredAppsConfig.Companion must expose isValidEncodedPayload or encodeJsonChecked",
            PreferredAppsConfig.Companion::class.java.methods.any { it.name == "isValidEncodedPayload" || it.name == "encodeJsonChecked" }
        )
        val utf8Over4k = """{"nav":"ru.dublgis.dgismobile","pad":"${"Б".repeat(2_200)}"}"""
        assertTrue(utf8Over4k.length < 4 * 1024)
        assertNull("UTF-8 > 4KiB payload must be rejected", PreferredAppsConfig.decodeJson(utf8Over4k).navigationPackage)

        // BUG-093: Do NOT falsely label unrelated packages containing substring 'bt' as 'BT Аудио'
        assertFalse(
            "subtitleplayer must NOT be labeled BT Аудио",
            PreferredAppBindings.resolveDisplayLabelRu("com.example.subtitleplayer") == "BT Аудио"
        )
        assertFalse(
            "com.debt.tracker must NOT be labeled BT Аудио",
            PreferredAppBindings.resolveDisplayLabelRu("com.debt.tracker") == "BT Аудио"
        )
        assertEquals("BT Аудио", PreferredAppBindings.resolveDisplayLabelRu("com.autochips.bluetooth"))
        assertEquals("BT Аудио", PreferredAppBindings.resolveDisplayLabelRu("com.vendor.bt.audio"))
        // Trailing dot must NOT return blank ""
        val trailingDot = PreferredAppBindings.resolveDisplayLabelRu("com.example.")
        assertTrue("Trailing-dot package must produce non-blank label, got '$trailingDot'", trailingDot.isNotBlank())

        // BUG-093: AudioVolumePolicy.applyColdBootCap must NOT overflow 32-bit Int
        val capped = AudioVolumePolicy.applyColdBootCap(
            currentIndex = 2_000_000_000,
            maxIndex = 2_000_000_000,
            capPct = 50
        )
        assertEquals(1_000_000_000, capped)
    }

    @Test
    fun bug011Bug012Math001_weatherCalendarDateResolutionIntervalBlackIceClockSkewAndDecodeInvariants() {
        // BUG-011: Backward clock skew -> STALE (never FRESH)
        assertEquals(
            WeatherCacheAgeBucket.STALE,
            WeatherForecastModel.resolveCacheAgeBucket(updatedAtEpochMs = 200_000L, nowEpochMs = 100_000L, isRefreshing = false)
        )

        // MATH-001 & BUG-012: Continuous [tMin, tMax] interval black-ice risk
        val swingJson = JSONObject().put(
            "daily",
            JSONObject()
                .put("time", JSONArray(listOf("2026-12-07", "2026-12-08", "2026-12-09", "2026-12-10")))
                .put("temperature_2m_min", JSONArray(listOf(-7.0, -7.0, -7.0, -10.0)))
                .put("temperature_2m_max", JSONArray(listOf(5.0, 5.0, 5.0, -6.0)))
                .put("weather_code", JSONArray(listOf(66, 61, 3, 66)))
                .put("precipitation_probability_max", JSONArray(listOf(0, 10, 10, 20)))
        )
        val swingDays = WeatherForecastModel.parseOpenMeteoDaily(swingJson)
        assertEquals("[-7,+5] wmo=66 prob=0 must be HIGH", BlackIceRisk.HIGH, swingDays[0].blackIceRisk)
        assertEquals("[-7,+5] wmo=61 prob=10 must be HIGH", BlackIceRisk.HIGH, swingDays[1].blackIceRisk)
        assertEquals("[-7,+5] wmo=3 prob=10 must be CAUTION", BlackIceRisk.CAUTION, swingDays[2].blackIceRisk)
        assertEquals("[-10,-6] wmo=66 freezing rain must be HIGH", BlackIceRisk.HIGH, swingDays[3].blackIceRisk)

        // BUG-011: Calendar-date resolution (midnight drift & skipped row 0)
        val parseWithDate = WeatherForecastModel::class.java.methods.firstOrNull {
            it.name == "parseOpenMeteoDaily" && it.parameterTypes.size == 2 && it.parameterTypes[1] == LocalDate::class.java
        }
        assertNotNull("parseOpenMeteoDaily must accept LocalDate today parameter", parseWithDate)
        @Suppress("UNCHECKED_CAST")
        val afterMidnightDays = parseWithDate!!.invoke(
            WeatherForecastModel, swingJson, LocalDate.of(2026, 12, 8)
        ) as List<DailyWeatherForecast>
        assertEquals("Пн", afterMidnightDays[0].dayLabelRu)
        assertEquals("Сегодня", afterMidnightDays[1].dayLabelRu)
        assertEquals("Завтра", afterMidnightDays[2].dayLabelRu)

        val outlookWithDate = WeatherForecastModel::class.java.methods.firstOrNull {
            it.name == "computeNextDayIceOutlook" && it.parameterTypes.size == 2 && it.parameterTypes[1] == LocalDate::class.java
        }
        assertNotNull("computeNextDayIceOutlook must accept LocalDate today parameter", outlookWithDate)
        val outlookDec9 = outlookWithDate!!.invoke(
            WeatherForecastModel, afterMidnightDays, LocalDate.of(2026, 12, 8)
        ) as NextDayIceOutlook
        assertEquals("Tomorrow (2026-12-09) has CAUTION risk, not index-1 HIGH", BlackIceRisk.CAUTION, outlookDec9.risk)

        // BUG-011: decodeForecastJson enforces schemaVersion & min <= max
        val encodedV1 = WeatherForecastModel.encodeForecastJson(swingDays)
        assertTrue("encodeForecastJson must include schemaVersion", encodedV1.contains("\"schemaVersion\""))
        assertTrue(
            "Future schemaVersion in forecast cache must be rejected",
            WeatherForecastModel.decodeForecastJson("""{"schemaVersion":99,"days":[]}""").isEmpty()
        )
        val invertedMinMax = """{"schemaVersion":1,"days":[{"date":"2026-12-07","min":10,"max":-5,"wmo":0,"ice":"NONE"}]}"""
        assertTrue("Rows with min > max must be rejected", WeatherForecastModel.decodeForecastJson(invertedMinMax).isEmpty())
    }

    // =========================================================================
    // SEC-009 (P1) & PROTO-012 (P1): TwoGisAndDeepLinkParser
    // =========================================================================

    @Test
    fun sec009AndProto012_twoGisIsolationFragmentOrderRouteSearchPercent2cAndProviderBranch() {
        // SEC-009: Reject embedded URLs inside non-HTTP / scheme-less wrappers, fragment-before-query, malformed m=
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("ftp://evil.example/?next=https://2gis.ru/kemerovo/geo/86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("evil.example/redir?url=https://2gis.ru/kemerovo/geo/86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo#foo?m=86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo?m=86.0873,55.3549%ZZgarbage"))

        // PROTO-012 (1): https://2gis.ru/routeSearch/rsType/car/from/.../to/... routes to DESTINATION (55.39, 86.14), not origin!
        val webRoute = TwoGisAndDeepLinkParser.parseSharedLink(
            "https://2gis.ru/routeSearch/rsType/car/from/86.08,55.35/to/86.14,55.39"
        )!!
        assertEquals(NavDeepLinkProvider.TWO_GIS, webRoute.provider)
        assertEquals(55.39, webRoute.target.destLat, 1e-6)
        assertEquals(86.14, webRoute.target.destLon, 1e-6)
        assertEquals(55.35, webRoute.target.originLat!!, 1e-6)
        assertEquals(86.08, webRoute.target.originLon!!, 1e-6)

        // PROTO-012 (2 & 3): dgis://2gis.ru/geo/..., dgis://2gis.ru/routeSearch/to/..., %2C, leading '+', cityless & empty-origin directions
        val dgisGeo = TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/geo/+86.0873%2C+55.3549")!!
        assertEquals(55.3549, dgisGeo.target.destLat, 1e-6)
        assertEquals(86.0873, dgisGeo.target.destLon, 1e-6)

        val dgisShortTo = TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/to/86.14%2C55.39")!!
        assertEquals(55.39, dgisShortTo.target.destLat, 1e-6)

        val emptyOriginDir = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/directions/points/%7C86.14%2C55.39")!!
        assertEquals(55.39, emptyOriginDir.target.destLat, 1e-6)
        assertNull(emptyOriginDir.target.originLat)

        // PROTO-012 (4): Non-coordinate filter segment must NOT shadow ?m=
        val filteredUrl = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/filters/10,50?m=86.0912,55.3567/16")!!
        assertEquals(55.3567, filteredUrl.target.destLat, 1e-6)
        assertEquals(86.0912, filteredUrl.target.destLon, 1e-6)

        // PROTO-012 (5): Provider determined from exact winning branch
        val prefixedGeo = TwoGisAndDeepLinkParser.parseSharedLink("Парковка\ngeo:55.3550,86.0873")!!
        assertEquals(NavDeepLinkProvider.GEO_URI, prefixedGeo.provider)
        val geoPlusYandex = TwoGisAndDeepLinkParser.parseSharedLink("geo:55.3550,86.0873 https://yandex.ru/maps/?pt=86.12,55.38")!!
        assertEquals(NavDeepLinkProvider.YANDEX, geoPlusYandex.provider)
    }

    // =========================================================================
    // PROTO-002 (P1) & BUG-091 (P2): ObdDtcCatalog
    // =========================================================================

    @Test
    fun proto002AndBug091_obdDtcWireFramingHeadersPaddingNegativeResponsesNulAndLocale() {
        // 1. SEARCHING... & BUS INIT: OK allowed; BUS INIT: ERROR rejected
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("SEARCHING...\r\n43 01 03 00\r>")!!.map { it.code })
        assertEquals(listOf("P0133"), ObdDtcCatalog.parseMode03Response("BUS INIT: OK\r\n43 01 33 00 00 00 00\r>")!!.map { it.code })
        assertNull(ObdDtcCatalog.parseMode03Response("BUS INIT: ...ERROR\r>"))

        // 2. Stale Mode 01 & headered negative responses containing 0x43 rejected
        assertNull(ObdDtcCatalog.parseMode03Response("41 0C 0B 43\r>"))
        assertNull(ObdDtcCatalog.parseMode03Response("41 00 BE 43 A8 13\r>"))
        assertNull(ObdDtcCatalog.parseMode03Response("03 7F 03 43\r>"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 03 7F 03 11\r>"))
        assertNull(ObdDtcCatalog.parseMode03Response("83 F1 10 7F 03 12 99\r>"))

        // 3. KWP2000 3-byte & 4-byte ATH1 headers strip 1-byte checksum without CAN count skip
        assertEquals(listOf("P0133"), ObdDtcCatalog.parseMode03Response("48 6B 10 43 01 33 AB\r>")!!.map { it.code })
        assertEquals(listOf("P0300", "P0133"), ObdDtcCatalog.parseMode03Response("87 F1 10 43 01 33 03 00 00 00 AB\r>")!!.map { it.code })
        assertEquals(listOf("P0300", "P0133"), ObdDtcCatalog.parseMode03Response("80 F1 10 05 43 01 33 03 00 AB\r>")!!.map { it.code })

        // 4. CAN SF PCI slicing & 11-bit/29-bit CAN ATH1 SF/MF ignoring 0xAA/0x55/0xCC padding
        assertEquals(listOf("P0301"), ObdDtcCatalog.parseMode03Response("04 43 01 03 01 00 00 00\r>")!!.map { it.code })
        assertEquals(listOf("P0301"), ObdDtcCatalog.parseMode03Response("7E8 04 43 01 03 01 AA AA AA\r>")!!.map { it.code })
        assertEquals(listOf("P0301"), ObdDtcCatalog.parseMode03Response("18DAF110 04 43 01 03 01 55 55 55\r>")!!.map { it.code })
        assertEquals(
            listOf("P0300", "P0171", "P0420"),
            ObdDtcCatalog.parseMode03Response("7E8 10 08 43 03 01 71 03 00\r\n7E8 21 04 20 AA AA AA AA AA\r>")!!.map { it.code }
        )

        // 5. Multi-ECU ATH0 ISO-TP buffer reset + 0xAA/0xCC padding excluded
        val multiEcu = "008\r\n0: 43 03 01 71 03 00\r\n1: 04 20 AA AA AA AA\r\n006\r\n0: 43 02 07 00 C1 01\r\n1: CC CC CC CC CC CC\r>"
        assertEquals(listOf("P0300", "P0171", "P0700", "U0101", "P0420"), ObdDtcCatalog.parseMode03Response(multiEcu)!!.map { it.code })

        // 6. NRC 7F 03 78 ResponsePending skipped; NUL padding stripped; BUG-091 ':'..'@' rejected as ISO-TP prefix
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("7F 03 78\r\n43 01 03 00\r>")!!.map { it.code })
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("\u000043 01 03 00\u0000\r>")!!.map { it.code })
        for (badPrefix in listOf(':', ';', '<', '=', '>', '?', '@')) {
            assertNull("Non-hex prefix '$badPrefix:' must be rejected", ObdDtcCatalog.parseMode03Response("$badPrefix: 43 01 03 00\r>"))
        }

        // 7. Turkish locale safety (Locale.ROOT)
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("bus init: ok\r\n43 01 03 00\r>")!!.map { it.code })
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    // =========================================================================
    // BUG-015, PROTO-003, PROTO-004, BUG-097, PROTO-005: Elm327Protocol
    // =========================================================================

    @Test
    fun bug015Proto003Proto004Bug097Proto005_elm327BrownoutCoalescedKwpResetAtFeAndTimeoutUnsupported() {
        fun initAndAcquire(m: Elm327SessionMachine) {
            for (cmd in Elm327Protocol.INIT_COMMANDS) {
                assertEquals(cmd, m.nextRequest().command)
                m.onIncomingAscii("OK\r>")
            }
            assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, m.nextRequest().command)
            m.onIncomingAscii("14.1V\r>")
            assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, m.nextRequest().command)
            m.onIncomingAscii("41 05 7B\r>")
        }

        // BUG-015 & PROTO-003: Repeated LV RESET clears stale telemetry at >=2 and sets needsReconnect at >=3
        val mBrownout = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        initAndAcquire(mBrownout)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, mBrownout.nextRequest().command)
        val r1 = (mBrownout.onIncomingAscii("LV RESET\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertFalse("1st transient reset preserves UX without flicker", r1.clearBatteryVolts)
        assertTrue("1st transient reset preserves ECU readings", r1.clearedPids.isEmpty())

        // Reset #2 during re-init -> clears stale ECU + battery telemetry
        mBrownout.nextRequest()
        val r2 = (mBrownout.onIncomingAscii("LV RESET\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertTrue("2nd consecutive reset must clear batteryVolts", r2.clearBatteryVolts)
        assertEquals("2nd consecutive reset must clear ALL ECU PIDs", ObdPid.entries.toSet(), r2.clearedPids)

        // Reset #3 -> exposes FrameOutcome.needsReconnect == true
        mBrownout.nextRequest()
        val r3 = (mBrownout.onIncomingAscii("LV RESET\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        val needsReconnectGetter = Elm327SessionMachine.FrameOutcome::class.java.methods
            .firstOrNull { it.name == "getNeedsReconnect" }
        assertNotNull("FrameOutcome must expose needsReconnect", needsReconnectGetter)
        assertTrue("3rd consecutive reset must set needsReconnect=true", needsReconnectGetter!!.invoke(r3) as Boolean)

        // PROTO-003 part 2: Coalesced multi-frame chunk ("LV RESET\r\n>NO DATA\r\n>") triggers re-init without penalizing optional PID
        val mCoal = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        initAndAcquire(mCoal)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, mCoal.nextRequest().command); mCoal.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, mCoal.nextRequest().command); mCoal.onIncomingAscii("41 05 7B\r>")
        assertEquals(ObdPid.ENGINE_RPM.command, mCoal.nextRequest().command)
        val coalEv = (mCoal.onIncomingAscii("LV RESET\r\n>NO DATA\r\n>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertFalse("Earlier LV RESET in coalesced chunk must arm post-brownout re-init", mCoal.isInitialized)
        assertTrue("Coalesced LV RESET must NOT penalize optional PID", coalEv.unsupportedPids.isEmpty())

        // PROTO-005: Post-brownout re-init emits 'AT FE' before 'ATSP0' and tolerates '?' clone reply
        val reinitSeq = mutableListOf<String>()
        while (!mCoal.isInitialized) {
            val cmd = mCoal.nextRequest().command
            reinitSeq += cmd
            mCoal.onIncomingAscii(if (cmd == "AT FE") "?\r>" else "OK\r>")
        }
        assertTrue("Post-brownout re-init must emit AT FE before ATSP0: $reinitSeq", reinitSeq.indexOf("AT FE") in 0 until reinitSeq.indexOf("ATSP0"))

        // PROTO-004: handleCoolantFrame checks isProtocolResetFrame on failed 0105 -> 10s KWP timeout & pre-lock gating
        val mKwp = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        initAndAcquire(mKwp)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, mKwp.nextRequest().command); mKwp.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, mKwp.nextRequest().command)
        mKwp.onIncomingAscii("BUS INIT: ...ERROR\r>")
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, mKwp.nextRequest().command); mKwp.onIncomingAscii("14.1V\r>")
        val reacquire = mKwp.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, reacquire.command)
        assertEquals("Failed 0105 with BUS INIT ERROR must arm 10s KWP timeout", Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, reacquire.timeoutMs)
        val validSearching = (mKwp.onIncomingAscii("SEARCHING...\r\n41 05 7B\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(83, validSearching.coolantTempC)

        // BUG-097: onCommandTimeout during post-brownout re-init preserves currentUnsupportedPids()
        val mUnsup = Elm327SessionMachine(setOf(ObdPid.INTAKE_MAP))
        initAndAcquire(mUnsup)
        repeat(3) {
            assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, mUnsup.nextRequest().command); mUnsup.onIncomingAscii("14.1V\r>")
            assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, mUnsup.nextRequest().command); mUnsup.onIncomingAscii("41 05 7B\r>")
            assertEquals(ObdPid.INTAKE_MAP.command, mUnsup.nextRequest().command); mUnsup.onIncomingAscii("NO DATA\r>")
        }
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, mUnsup.nextRequest().command)
        mUnsup.onIncomingAscii("LV RESET\r>")
        val reinitCmd = mUnsup.nextRequest().command
        val timeoutOut = mUnsup.onCommandTimeout(reinitCmd)!!
        assertEquals("Re-init timeout must preserve unsupportedPids monotonically", setOf(ObdPid.INTAKE_MAP), timeoutOut.unsupportedPids)
    }

    // =========================================================================
    // BUG-096 (P2): EngineWarmupTracker reset wired on OBD disconnect/disable/yield
    // =========================================================================

    @Test
    fun bug096_warmupTrackerResetsOnDisconnectDisableAndCarScannerYield() {
        val tracker = EngineWarmupTracker()
        tracker.onReading(true, 25)
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)
        tracker.reset()
        assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)

        val chimes = mutableListOf<ChimePattern>()
        val rt = SafetyCoPilotRuntime(onPlayChime = { chimes += it }, clock = { 10_000L })
        val prefs = LauncherPrefs(warmupChimeEnabled = true)
        val tel = TelemetryState()

        // Cold start -> armed
        rt.onSample(tel, ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 25), prefs, 10_000L)
        // Yield to Car Scanner -> must reset warmupTracker so returning to warm 82C emits ZERO false chime/toast
        rt.onSample(tel, ObdLiveState(enabled = true, status = ObdConnectionStatus.PAUSED_FOR_APP, coolantTempC = null), prefs, 11_000L)
        rt.onSample(tel, ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 82), prefs, 12_000L)
        assertFalse("Reconnect at 82C after Car Scanner yield must NOT show false warmup toast", rt.state.value.warmupToastVisible)
        assertTrue("Reconnect at 82C after Car Scanner yield must NOT chime", chimes.isEmpty())
    }

    // =========================================================================
    // ARCH-004 (P2): ObdBluetoothPermissionPolicy structured evaluate() API
    // =========================================================================

    @Test
    fun arch004_obdBluetoothPermissionPolicyExposesStructuredEvaluateApi() {
        val stateCls = runCatching { Class.forName("tools.hulauncher.domain.ObdBluetoothPermissionState") }.getOrNull()
        assertNotNull("ObdBluetoothPermissionState data class must exist in domain/", stateCls)
        val evalMethod = ObdBluetoothPermissionPolicy::class.java.methods
            .firstOrNull { it.name == "evaluate" && it.parameterTypes.size == 1 && it.parameterTypes[0] == stateCls }
        assertNotNull("ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState) must exist", evalMethod)
        val state = stateCls!!.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .newInstance(31, true, false)
        val decision = evalMethod!!.invoke(ObdBluetoothPermissionPolicy, state)!!
        assertFalse(decision.javaClass.getMethod("getHasPermission").invoke(decision) as Boolean)
        assertTrue(decision.javaClass.getMethod("getShouldRequest").invoke(decision) as Boolean)
        assertTrue(decision.javaClass.getMethod("getIsDenied").invoke(decision) as Boolean)
    }

    // =========================================================================
    // BUG-100 (P1), PROTO-008/009/010, ARCH-007 (P2), BUG-099 (P2): TileValidation & MapFrustumCuller
    // =========================================================================

    @Test
    fun bug100Proto009Proto010Arch007Bug099_tileValidationParityStubSha256AndFrustumModule() {
        // BUG-100: Legitimate 2049/6725/6987-byte PNGs must NOT be falsely rejected online by byte length alone
        for (size in listOf(2049, 6725, 6987)) {
            val validPng = buildPng(256, 256, totalBytes = size)
            assertTrue(
                "Legitimate $size-byte PNG must pass online isValidPngTile (no size-only rejection)",
                TileValidation.isValidPngTile(validPng)
            )
        }
        // Exact SHA-256 stub matching via public API (no fabricated digests, no reflection)
        assertTrue("KNOWN_HTTP_STUB_SHA256 default must be empty", TileValidation.KNOWN_HTTP_STUB_SHA256.isEmpty())
        val stubCandidate = buildPng(256, 256, totalBytes = 2049)
        val stubDigest = sha256Hex(stubCandidate)
        assertFalse(
            "Exact SHA-256 stub must be rejected online via public API",
            TileValidation.isValidPngTile(stubCandidate, blockedStubSha256 = setOf(stubDigest))
        )
        assertTrue(
            "Legitimate 2049-byte PNG must pass when supplied stub digest differs",
            TileValidation.isValidPngTile(stubCandidate, blockedStubSha256 = setOf("0".repeat(64)))
        )

        // PROTO-009: PNG CRC-32 on IDAT, non-empty IDAT (>= 6 bytes), PLTE rejected on colorType=0, unknown critical chunk rejected
        val badIdatCrc = buildPng(256, 256, totalBytes = 128).apply { this[this.size - 13] = (this[this.size - 13].toInt() xor 0xFF).toByte() }
        assertFalse("Corrupt IDAT CRC-32 must be rejected", TileValidation.isValidOfflinePngTile(badIdatCrc))
        val tinyIdat = buildPngWithCustomChunks(256, 256, colorType = 2, bitDepth = 8, listOf("IDAT" to ByteArray(2)))
        assertFalse("IDAT < 6 bytes must be rejected", TileValidation.isValidOfflinePngTile(tinyIdat))
        // W5-8-F02 / MUT-KT-03: ensure PNG >= MIN_VALID_PNG_BYTES (67B) reaches validatePngChunks totalIdatBytes >= MIN_IDAT_ZLIB_BYTES (6B)
        val paddedText = ByteArray(24) { 'a'.code.toByte() }
        val paddedShortIdat = buildPngWithCustomChunks(
            256, 256, colorType = 2, bitDepth = 8,
            listOf("tEXt" to paddedText, "IDAT" to ByteArray(5))
        )
        assertTrue("Padded short-IDAT PNG must be >= 67 bytes to bypass length pre-check", paddedShortIdat.size >= 67)
        assertFalse("PNG >=67B with 5-byte IDAT (< MIN_IDAT_ZLIB_BYTES=6) must be rejected offline", TileValidation.isValidOfflinePngTile(paddedShortIdat))
        assertFalse("PNG >=67B with 5-byte IDAT (< MIN_IDAT_ZLIB_BYTES=6) must be rejected online", TileValidation.isValidPngTile(paddedShortIdat))
        val paddedZeroIdat = buildPngWithCustomChunks(
            256, 256, colorType = 2, bitDepth = 8,
            listOf("tEXt" to paddedText, "IDAT" to ByteArray(0))
        )
        assertTrue("Padded zero-IDAT PNG must be >= 67 bytes to bypass length pre-check", paddedZeroIdat.size >= 67)
        assertFalse("PNG >=67B with 0-byte IDAT must be rejected offline", TileValidation.isValidOfflinePngTile(paddedZeroIdat))
        val paddedExactMinIdat = buildPngWithCustomChunks(
            256, 256, colorType = 2, bitDepth = 8,
            listOf("tEXt" to paddedText, "IDAT" to ByteArray(6))
        )
        assertTrue("PNG >=67B with exact 6-byte IDAT (MIN_IDAT_ZLIB_BYTES) must pass offline", TileValidation.isValidOfflinePngTile(paddedExactMinIdat))
        val plteOnGray = buildPngWithCustomChunks(256, 256, colorType = 0, bitDepth = 8, listOf("PLTE" to ByteArray(3), "IDAT" to ByteArray(16)))
        assertFalse("PLTE on colorType=0 must be rejected", TileValidation.isValidOfflinePngTile(plteOnGray))
        val unknownCritical = buildPngWithCustomChunks(256, 256, colorType = 2, bitDepth = 8, listOf("CgBI" to ByteArray(4), "IDAT" to ByteArray(16)))
        assertFalse("Unknown critical chunk CgBI must be rejected", TileValidation.isValidOfflinePngTile(unknownCritical))
        val badReserved3rd = buildPngWithCustomChunks(256, 256, colorType = 2, bitDepth = 8, listOf("tExt" to ByteArray(4), "IDAT" to ByteArray(16)))
        assertFalse("Chunk with lowercase 3rd byte must be rejected", TileValidation.isValidOfflinePngTile(badReserved3rd))

        // PROTO-010: WebP RFC 9649 VP8 first_part_size > 0, VP8L chunkSize > 5, ALPH rules, ANIM before ANMF
        val zeroFirstPartVp8 = buildVp8(256, 256, chunkSize = 16, firstPartSize = 0)
        assertFalse("VP8 with first_part_size == 0 must be rejected", TileValidation.isValidWebpTile(zeroFirstPartVp8))
        val headerOnlyVp8l = buildVp8l(256, 256, chunkSize = 5)
        assertFalse("Header-only VP8L (chunkSize == 5) must be rejected", TileValidation.isValidWebpTile(headerOnlyVp8l))

        // ARCH-007: MapFrustumCuller & PreparedFrustumQuad moved to tools.hulauncher.ui.map; TileHeaderConstants in domain
        val cullerCls = runCatching { Class.forName("tools.hulauncher.ui.map.MapFrustumCuller") }.getOrNull()
        val pfqCls = runCatching { Class.forName("tools.hulauncher.ui.map.PreparedFrustumQuad") }.getOrNull()
        val hdrConstCls = runCatching { Class.forName("tools.hulauncher.domain.TileHeaderConstants") }.getOrNull()
        assertNotNull("MapFrustumCuller must live in tools.hulauncher.ui.map", cullerCls)
        assertNotNull("PreparedFrustumQuad must live in tools.hulauncher.ui.map", pfqCls)
        assertNotNull("TileHeaderConstants must exist in tools.hulauncher.domain", hdrConstCls)
        assertNull("PreparedFrustumQuad must be removed from domain/", runCatching { Class.forName("tools.hulauncher.domain.PreparedFrustumQuad") }.getOrNull())

        // BUG-099: Unprepared PreparedFrustumQuad AND MapFrustumCuller both return false on NaN/Infinity rect bounds
        val pfqInst = pfqCls!!.getConstructor().newInstance()
        val intersectsRect = pfqCls.getMethod("intersectsRect", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
        assertFalse(
            "Unprepared PreparedFrustumQuad.intersectsRect must return false on NaN rect",
            intersectsRect.invoke(pfqInst, Float.NaN, 0f, 10f, 10f) as Boolean
        )
        assertFalse(
            "Unprepared PreparedFrustumQuad.intersectsRect must return false on Infinity rect",
            intersectsRect.invoke(pfqInst, 0f, Float.POSITIVE_INFINITY, 10f, 10f) as Boolean
        )
        val cullerInst = cullerCls!!.getDeclaredField("INSTANCE").get(null)!!
        val tileIntersects = cullerCls.getMethod("tileIntersectsQuad", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, FloatArray::class.java)
        val validQuad = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
        assertFalse(
            "MapFrustumCuller.tileIntersectsQuad must return false on NaN rect",
            tileIntersects.invoke(cullerInst, Float.NaN, 0f, 10f, 10f, validQuad) as Boolean
        )
    }

    // =========================================================================
    // BUG-101 (P2): WidgetLayoutEngine strict visibility token parsing
    // =========================================================================

    @Test
    fun bug101_widgetLayoutDecodeRejectsMalformedVisibilityToSkinDefaultAndSupportsTrueFalse() {
        val decodedCorrupt = WidgetLayoutEngine.decode("MAP_3D:corrupt:L;MEDIA:false:M;WEATHER:true:S", LauncherSkin.AMBIENT_HORIZON)
        val mapSlot = decodedCorrupt.first { it.type == WidgetType.MAP_3D }
        assertTrue("Malformed visibility token must fall back to skin default (MAP_3D visible=true)", mapSlot.visible)
        assertFalse("Exact 'false' visibility token must parse as false", decodedCorrupt.first { it.type == WidgetType.MEDIA }.visible)
        assertTrue("Exact 'true' visibility token must parse as true", decodedCorrupt.first { it.type == WidgetType.WEATHER }.visible)
    }

    // =========================================================================
    // BUG-124 (P2) & PROTO-019 (P2): RadioProtocol
    // =========================================================================

    @Test
    fun bug124AndProto019_radioProtocolUnicodeMhzSpacelessMhzAndStrictExtraLenRejection() {
        // BUG-124 & PROTO-019: Cyrillic 'МГц'/'мгц' and space-less '1023MHz' match FM band token
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, "1023 мгц", null, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, "1023 МГц", null, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, "1023MHz", null, null))

        // PROTO-019: > 32 char extras must return null instead of silently truncating & bypassing AM/kHz guards
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(" ".repeat(32) + "AM", "102.3", null, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("FM1", "102.3" + " ".repeat(27) + "kHz", null, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("FM1", null, "102.3" + " ".repeat(28) + "AM", null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("FM1", null, null, "102.3" + " ".repeat(28) + "kHz"))
    }

    // =========================================================================
    // Local PNG / WebP / SHA-256 helpers
    // =========================================================================

    private fun resolveMainSrcRoot(): File {
        val candidates = listOf(
            File("src/main/java/tools/hulauncher"),
            File("app/src/main/java/tools/hulauncher")
        )
        return candidates.first { it.isDirectory }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun writeBe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF); out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF); out.write(v and 0xFF)
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val t = type.toByteArray(StandardCharsets.US_ASCII)
        writeBe32(out, data.size)
        out.write(t)
        out.write(data)
        val crc = CRC32().apply { update(t); update(data) }.value.toInt()
        writeBe32(out, crc)
    }

    private fun buildPng(w: Int, h: Int, totalBytes: Int): ByteArray {
        val idatLen = (totalBytes - 57).coerceAtLeast(10)
        return buildPngWithCustomChunks(w, h, colorType = 6, bitDepth = 8, listOf("IDAT" to ByteArray(idatLen)))
    }

    private fun buildPngWithCustomChunks(w: Int, h: Int, colorType: Int, bitDepth: Int, chunks: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            writeBe32(this, w); writeBe32(this, h)
            write(bitDepth); write(colorType); write(0); write(0); write(0)
        }.toByteArray()
        writeChunk(baos, "IHDR", ihdr)
        for ((type, data) in chunks) writeChunk(baos, type, data)
        writeChunk(baos, "IEND", ByteArray(0))
        return baos.toByteArray()
    }

    private fun buildVp8(w: Int, h: Int, chunkSize: Int, firstPartSize: Int): ByteArray {
        val pad = chunkSize and 1
        val total = 20 + chunkSize + pad
        val out = ByteArray(total)
        "RIFF".toByteArray().copyInto(out, 0)
        putLe32(out, 4, total - 8)
        "WEBP".toByteArray().copyInto(out, 8)
        "VP8 ".toByteArray().copyInto(out, 12)
        putLe32(out, 16, chunkSize)
        val frameTag = (1 shl 4) or (firstPartSize shl 5)
        out[20] = (frameTag and 0xFF).toByte()
        out[21] = ((frameTag ushr 8) and 0xFF).toByte()
        out[22] = ((frameTag ushr 16) and 0xFF).toByte()
        out[23] = 0x9D.toByte(); out[24] = 0x01; out[25] = 0x2A
        out[26] = (w and 0xFF).toByte(); out[27] = ((w ushr 8) and 0x3F).toByte()
        out[28] = (h and 0xFF).toByte(); out[29] = ((h ushr 8) and 0x3F).toByte()
        return out
    }

    private fun buildVp8l(w: Int, h: Int, chunkSize: Int): ByteArray {
        val pad = chunkSize and 1
        val total = 20 + chunkSize + pad
        val out = ByteArray(total)
        "RIFF".toByteArray().copyInto(out, 0)
        putLe32(out, 4, total - 8)
        "WEBP".toByteArray().copyInto(out, 8)
        "VP8L".toByteArray().copyInto(out, 12)
        putLe32(out, 16, chunkSize)
        out[20] = 0x2F
        val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14)
        putLe32(out, 21, bits)
        return out
    }

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
