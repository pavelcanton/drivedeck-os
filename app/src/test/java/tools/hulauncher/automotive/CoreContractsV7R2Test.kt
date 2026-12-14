package tools.hulauncher.automotive

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.TileValidation
import tools.hulauncher.service.ChimePattern
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SafetyCoPilotRuntime
import tools.hulauncher.service.TelemetryState
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32

/**
 * Law-3 Red->Green regression suite for C2-r2 blocking findings:
 * BUG-100, SEC-001, SEC-009, PROTO-012, and BUG-096.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoreContractsV7R2Test {

    // =========================================================================
    // BUG-100: No fabricated SHA-256 stub hashes; exact supplied digest rejection
    // =========================================================================

    @Test
    fun bug100_knownStubHashesEmptyAndSuppliedExactSha256RejectedWithoutReflection() {
        // Default stub set MUST be empty (no fabricated placeholder hex strings)
        assertTrue(
            "KNOWN_HTTP_STUB_SHA256 must not contain fabricated digests",
            TileValidation.KNOWN_HTTP_STUB_SHA256.isEmpty()
        )

        // Legitimate 2049/6725/6987-byte PNG tiles MUST pass online validation
        for (size in listOf(2049, 6725, 6987)) {
            val legitPng = buildPng(256, 256, totalBytes = size)
            assertTrue(
                "Legitimate $size-byte PNG must pass isValidPngTile",
                TileValidation.isValidPngTile(legitPng)
            )
        }

        // Exact SHA-256 stub rejection works cleanly without reflection when digests are supplied
        val stubPng = buildPng(256, 256, totalBytes = 2049)
        val realSha256 = sha256Hex(stubPng)
        val nonMatchingSha256 = "0".repeat(64)

        assertTrue(
            "Matching SHA-256 digest must be classified as HTTP throttle stub",
            TileValidation.isKnownHttpThrottleStub(stubPng, setOf(realSha256))
        )
        assertFalse(
            "Non-matching SHA-256 digest must NOT reject legitimate tile",
            TileValidation.isKnownHttpThrottleStub(stubPng, setOf(nonMatchingSha256))
        )
        assertFalse(
            "Empty stub digest set must NOT reject legitimate tile",
            TileValidation.isKnownHttpThrottleStub(stubPng, emptySet())
        )
        assertEquals(
            "parseValidPngTileDimensions must reject exact supplied stub SHA-256",
            -1L,
            TileValidation.parseValidPngTileDimensions(
                bytes = stubPng,
                rejectHttpStubs = true,
                stubSha256Digests = setOf(realSha256)
            )
        )
        assertTrue(
            "parseValidPngTileDimensions must accept tile when supplied SHA-256 differs",
            TileValidation.parseValidPngTileDimensions(
                bytes = stubPng,
                rejectHttpStubs = true,
                stubSha256Digests = setOf(nonMatchingSha256)
            ) >= 0L
        )
    }

    // =========================================================================
    // SEC-001 (P0): titleRu & assembled-report PII redaction + JSON-quoted coords
    // =========================================================================

    @Test
    fun sec001_redactsTitleRuCrossFieldAssemblyAndJsonQuotedCoordinates() {
        val leakedItems = listOf(
            SubsystemHealthItem(
                id = "custom1",
                titleRu = "OBD AA:BB:CC:11:22:33 driver@secret.example +7 (999) 123-45-67 token=titleSecret99 55.354968, 86.087314",
                status = HealthStatus.WARN,
                detailRu = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.detailPayload.sig",
                actionHintRu = "Проверьте адаптер"
            ),
            SubsystemHealthItem(
                id = "custom2",
                titleRu = "token",
                status = HealthStatus.OK,
                detailRu = "crossFieldSecret42"
            )
        )

        val report = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 28,
            deviceModel = "YT5760B",
            items = leakedItems,
            extraNotes = """{"lat": 55.354968, "lon": 86.087314, "token": "jsonNoteSecret77"}"""
        )

        assertFalse("MAC in titleRu leaked: $report", report.contains("AA:BB:CC:11:22:33"))
        assertFalse("Email in titleRu leaked: $report", report.contains("driver@secret.example"))
        assertFalse("Phone in titleRu leaked: $report", report.contains("123-45-67"))
        assertFalse("Token in titleRu leaked: $report", report.contains("titleSecret99"))
        assertFalse("Coords in titleRu leaked: $report", report.contains("55.354968"))
        assertFalse("Coords in titleRu leaked: $report", report.contains("86.087314"))
        assertFalse("Cross-field assembled secret leaked: $report", report.contains("crossFieldSecret42"))
        assertFalse("JSON note secret leaked: $report", report.contains("jsonNoteSecret77"))
        assertTrue("Expected [MAC_REDACTED] in report", report.contains("[MAC_REDACTED]"))
        assertTrue("Expected [EMAIL_REDACTED] in report", report.contains("[EMAIL_REDACTED]"))
        assertTrue("Expected [PHONE_REDACTED] in report", report.contains("[PHONE_REDACTED]"))
        assertTrue("Expected [COORD_APPROX_55.4,86.1] in report", report.contains("[COORD_APPROX_55.4,86.1]"))

        // JSON double-quoted, single-quoted, lon-first, string-valued, and multiline keyed coords
        val jsonInputs = listOf(
            """{"lat": 55.354968, "lon": 86.087314}""",
            """{'latitude': 55.354968, 'longitude': 86.087314}""",
            """{"lon": 86.087314, "lat": 55.354968}""",
            """{'lng': 86.087314, 'lat': 55.354968}""",
            """{"lat": "55.354968", "lon": "86.087314"}""",
            "{\n  \"lat\": 55.354968,\n  \"lon\": 86.087314\n}"
        )
        for (input in jsonInputs) {
            val redacted = SubsystemHealthDiagnostics.redactPii(input)
            assertFalse("Exact lat leaked for [$input]: $redacted", redacted.contains("55.354968"))
            assertFalse("Exact lon leaked for [$input]: $redacted", redacted.contains("86.087314"))
            assertTrue("Expected [COORD_APPROX_55.4,86.1] for [$input]: $redacted", redacted.contains("[COORD_APPROX_55.4,86.1]"))
        }

        // Out-of-range JSON coords remain uncorrupted
        val outOfRange = SubsystemHealthDiagnostics.redactPii("""{"lat": 95.1234, "lon": 86.1234}""")
        assertTrue("Out-of-range JSON lat must be preserved: $outOfRange", outOfRange.contains("95.1234"))
    }

    // =========================================================================
    // SEC-009: Reject scheme-less external domain URLs smuggling geo:/coords=
    // =========================================================================

    @Test
    fun sec009_rejectsSchemelessExternalDomainUrlsSmugglingGeoOrCoords() {
        val maliciousSchemeless = listOf(
            "evil.example/redir?next=geo:55.3549,86.0873",
            "evil.example/redir?coords=55.3549,86.0873",
            "sub.evil.example:8080/redir?coords=55.3549,86.0873",
            "//evil.example/redir?next=geo:55.3549,86.0873",
            "2gis.ru@evil.example/redir?coords=55.3549,86.0873",
            "user@2gis.ru/redir?coords=55.3549,86.0873",
            "evil.example?coords=55.3549,86.0873",
            "(evil.example/redir?next=geo:55.3549,86.0873)",
            "Смотри evil.example/redir?coords=55.3549,86.0873"
        )
        for (payload in maliciousSchemeless) {
            assertNull(
                "Untrusted scheme-less URL must be rejected: $payload",
                TwoGisAndDeepLinkParser.parseSharedLink(payload)
            )
        }

        // Legitimate plain coordinates and allowlisted scheme-less host context remain accepted
        val plain = TwoGisAndDeepLinkParser.parseSharedLink("Парковка 55.3549, 86.0873")
        assertNotNull("Plain coordinates must still parse", plain)
        assertEquals(55.3549, plain!!.target.destLat, 1e-6)
        assertEquals(86.0873, plain.target.destLon, 1e-6)

        val allowlistedSchemeless = TwoGisAndDeepLinkParser.parseSharedLink("2gis.ru/kemerovo geo:55.3549,86.0873")
        assertNotNull("Allowlisted scheme-less 2gis.ru host must not block valid geo: URI", allowlistedSchemeless)
        assertEquals(NavDeepLinkProvider.GEO_URI, allowlistedSchemeless!!.provider)
    }

    // =========================================================================
    // PROTO-012: RFC 5870 geo: URI with spaces inside parenthesized labels
    // =========================================================================

    @Test
    fun proto012_geoUriWithSpacedParenthesizedLabelResolvesToGeoUriProvider() {
        val spacedGeo = TwoGisAndDeepLinkParser.parseSharedLink("geo:0,0?q=55.3550,86.0873(Мой Дом)")
        assertNotNull("Valid RFC 5870 geo: URI with spaced label must parse", spacedGeo)
        assertEquals(
            "geo: URI with spaces inside parenthesized label must resolve to GEO_URI",
            NavDeepLinkProvider.GEO_URI,
            spacedGeo!!.provider
        )
        assertEquals(55.3550, spacedGeo.target.destLat, 1e-6)
        assertEquals(86.0873, spacedGeo.target.destLon, 1e-6)
        assertEquals("Мой Дом", spacedGeo.target.label)

        val wrappedGeo = TwoGisAndDeepLinkParser.parseSharedLink(
            "Точка встречи:\n(geo:0,0?q=55.3550,86.0873(ТЦ Лапландия Кемерово))."
        )
        assertNotNull(wrappedGeo)
        assertEquals(NavDeepLinkProvider.GEO_URI, wrappedGeo!!.provider)
        assertEquals("ТЦ Лапландия Кемерово", wrappedGeo.target.label)

        val secondGeoWins = TwoGisAndDeepLinkParser.parseSharedLink(
            "geo:0,0 geo:0,0?q=55.3550,86.0873(Второй Пин)"
        )
        assertNotNull(secondGeoWins)
        assertEquals(NavDeepLinkProvider.GEO_URI, secondGeoWins!!.provider)
        assertEquals("Второй Пин", secondGeoWins.target.label)

        // Yandex standalone URL still takes precedence when both appear together
        val both = TwoGisAndDeepLinkParser.parseSharedLink(
            "geo:0,0?q=55.3550,86.0873(Мой Дом) https://yandex.ru/maps/?pt=86.12,55.38"
        )
        assertNotNull(both)
        assertEquals(NavDeepLinkProvider.YANDEX, both!!.provider)
        assertEquals(55.38, both.target.destLat, 1e-6)
    }

    // =========================================================================
    // BUG-096: sameSafetyObd propagates enabled/status changes to reset warmup
    // =========================================================================

    @Test
    fun bug096_dedupSafetyObdPropagatesPauseAndDisableFromNullReadingsToResetWarmupTracker() = runTest {
        // Direct comparator contract checks
        val connectedNull = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
        val pausedNull = ObdLiveState(enabled = true, status = ObdConnectionStatus.PAUSED_FOR_APP)
        val disabledNull = ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED)
        val connectedDisabledFlag = ObdLiveState(enabled = false, status = ObdConnectionStatus.CONNECTED)
        val connectedLiveLoadOnly = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, engineLoadPct = 30)

        assertFalse(
            "CONNECTED(null) -> PAUSED_FOR_APP(null) must NOT be deduplicated",
            SafetyCoPilotRuntime.sameSafetyObd(connectedNull, pausedNull)
        )
        assertFalse(
            "CONNECTED(null) -> DISABLED(null) must NOT be deduplicated",
            SafetyCoPilotRuntime.sameSafetyObd(connectedNull, disabledNull)
        )
        assertFalse(
            "enabled true -> false with same status must NOT be deduplicated",
            SafetyCoPilotRuntime.sameSafetyObd(connectedNull, connectedDisabledFlag)
        )
        assertFalse(
            "hasLiveReadings true -> false with identical enabled/status/core fields must NOT be deduplicated",
            SafetyCoPilotRuntime.sameSafetyObd(connectedLiveLoadOnly, connectedNull)
        )

        val prefsFlow = MutableStateFlow(
            LauncherPrefs(
                warmupChimeEnabled = true,
                safetyAlerts = SafetyAlertsConfig(fatigueIntervalMinutes = 0)
            )
        )
        val telemetryFlow = MutableStateFlow(TelemetryState(speedKmh = 0.0, hasFix = false))

        // Scenario A: CONNECTED(25C) -> CONNECTED(null) -> PAUSED_FOR_APP(null) -> CONNECTED(82C)
        run {
            val chimes = mutableListOf<ChimePattern>()
            var nowMs = 1_000L
            val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes += it }, clock = { nowMs })
            val obdFlow = MutableStateFlow(
                ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 25)
            )
            val job = runtime.startCollecting(this, telemetryFlow, obdFlow, prefsFlow)
            runCurrent()

            nowMs += 1_000L
            obdFlow.value = connectedNull
            runCurrent()

            nowMs += 1_000L
            obdFlow.value = pausedNull
            runCurrent()

            nowMs += 1_000L
            obdFlow.value = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 82)
            runCurrent()

            assertFalse(
                "Warm reconnect after CONNECTED(null)->PAUSED_FOR_APP must NOT emit false warmup toast",
                runtime.state.value.warmupToastVisible
            )
            assertTrue(
                "Warm reconnect after CONNECTED(null)->PAUSED_FOR_APP must NOT emit false warmup chime",
                chimes.isEmpty()
            )
            job.cancel()
        }

        // Scenario B: CONNECTED(25C) -> CONNECTED(null) -> DISABLED(null) -> CONNECTED(82C)
        run {
            val chimes = mutableListOf<ChimePattern>()
            var nowMs = 10_000L
            val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes += it }, clock = { nowMs })
            val obdFlow = MutableStateFlow(
                ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 25)
            )
            val job = runtime.startCollecting(this, telemetryFlow, obdFlow, prefsFlow)
            runCurrent()

            nowMs += 1_000L
            obdFlow.value = connectedNull
            runCurrent()

            nowMs += 1_000L
            obdFlow.value = disabledNull
            runCurrent()

            nowMs += 1_000L
            obdFlow.value = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 82)
            runCurrent()

            assertFalse(
                "Warm reconnect after CONNECTED(null)->DISABLED must NOT emit false warmup toast",
                runtime.state.value.warmupToastVisible
            )
            assertTrue(
                "Warm reconnect after CONNECTED(null)->DISABLED must NOT emit false warmup chime",
                chimes.isEmpty()
            )
            job.cancel()
        }

        // Positive control: transient null while remaining CONNECTED still fires genuine warmup at 82C
        run {
            val chimes = mutableListOf<ChimePattern>()
            var nowMs = 20_000L
            val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes += it }, clock = { nowMs })
            val obdFlow = MutableStateFlow(
                ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 25)
            )
            val job = runtime.startCollecting(this, telemetryFlow, obdFlow, prefsFlow)
            runCurrent()

            nowMs += 1_000L
            obdFlow.value = connectedNull
            runCurrent()

            nowMs += 1_000L
            obdFlow.value = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 82)
            runCurrent()

            assertTrue(
                "Continuous CONNECTED session warming 25C->null->82C must still show warmup toast",
                runtime.state.value.warmupToastVisible
            )
            assertEquals(listOf(ChimePattern.WARMUP), chimes)
            job.cancel()
        }
    }

    // =========================================================================
    // Local PNG / SHA-256 helpers
    // =========================================================================

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun writeBe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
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
        val baos = ByteArrayOutputStream()
        baos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            writeBe32(this, w)
            writeBe32(this, h)
            write(8)
            write(6)
            write(0)
            write(0)
            write(0)
        }.toByteArray()
        writeChunk(baos, "IHDR", ihdr)
        writeChunk(baos, "IDAT", ByteArray(idatLen))
        writeChunk(baos, "IEND", ByteArray(0))
        return baos.toByteArray()
    }
}
