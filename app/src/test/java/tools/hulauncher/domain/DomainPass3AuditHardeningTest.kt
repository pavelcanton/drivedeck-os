package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.ui.map.MapFrustumCuller
import tools.hulauncher.ui.map.VisibleTileBounds
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Pass-3 adversarial domain hardening regression suite covering DOM-1 through DOM-12.
 */
class DomainPass3AuditHardeningTest {

    // --- DOM-1: FmRadioPresets.clampMhz NaN/Inf safety + internal encode ---
    @Test
    fun dom1_fmRadioPresetsClampMhzHandlesNanAndInfinities() {
        assertEquals(FmRadioPresets.MIN_MHZ, FmRadioPresets.clampMhz(Double.NaN), 0.0)
        assertEquals(FmRadioPresets.MIN_MHZ, FmRadioPresets.clampMhz(Double.NEGATIVE_INFINITY), 0.0)
        assertEquals(FmRadioPresets.MAX_MHZ, FmRadioPresets.clampMhz(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(101.8, FmRadioPresets.clampMhz(101.8), 0.0)
        assertEquals("1018,1023,1043,1058", FmRadioPresets.encode(FmRadioPresets.DEFAULTS))
    }

    // --- DOM-2: YandexNavParser DISTANCE_REGEX speed-unit rejection + Pass-2 lane-meter contract ---
    @Test
    fun dom2_yandexNavParserDistanceRegexSpeedUnitsAndLaneSafety() {
        // Grouped km still parsed; lane-prefixed meters ("Полоса 2 300 м") must NOT merge into "2 300 м"
        val km = YandexNavParser.parse(
            "ru.yandex.yandexnavi", "1 200 км", "Прямо по трассе"
        ) as NavParseResult.Maneuver
        assertEquals("1 200 км", km.instruction.distance)

        val lane = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "Полоса 2 300 м • Направо", "ул. Ленина"
        ) as NavParseResult.Maneuver
        assertEquals("300 м", lane.instruction.distance)

        // Speed units (км/ч, м/с, km/h) must NOT parse as maneuver distances
        val ignoredSpeedRu = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "Ограничение 60 км/ч", "Камера контроля"
        )
        assertEquals(NavParseResult.Ignored, ignoredSpeedRu)

        val ignoredSpeedMs = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "Ветер 50 м/с", "Шторм"
        )
        assertEquals(NavParseResult.Ignored, ignoredSpeedMs)

        // Combined notification: real maneuver distance picked, speed limit ignored
        val mixed = YandexNavParser.parse(
            "ru.yandex.yandexnavi", "Ограничение 60 км/ч · 300 м", "Поверните налево"
        ) as NavParseResult.Maneuver
        assertEquals("300 м", mixed.instruction.distance)
    }

    // --- DOM-3: YandexLinkParser.parseGeoUri strips #fragment ---
    @Test
    fun dom3_yandexLinkParserGeoUriWithFragment() {
        val t1 = YandexLinkParser.parseSharedText("geo:55.354968,86.087314#section")
        assertNotNull(t1)
        assertEquals(55.354968, t1!!.destLat, 1e-6)
        assertEquals(86.087314, t1.destLon, 1e-6)

        val t2 = YandexLinkParser.parseSharedText("geo:55.35,86.08?q=Home#frag")
        assertNotNull(t2)
        assertEquals(55.35, t2!!.destLat, 1e-6)
        assertEquals(86.08, t2.destLon, 1e-6)
        assertEquals("Home", t2.label)

        val t3 = YandexLinkParser.parseSharedText("geo:0,0?q=55.35,86.08(Cafe)#anchor")
        assertNotNull(t3)
        assertEquals(55.35, t3!!.destLat, 1e-6)
        assertEquals(86.08, t3.destLon, 1e-6)
        assertEquals("Cafe", t3.label)
    }

    // --- DOM-4: YandexNavParser UTF-16 surrogate safety + non-Russian Unicode letters ---
    @Test
    fun dom4_yandexNavParserSurrogateSafetyAndUnicodeLetters() {
        // Surrogate pair straddling MAX_INPUT_LEN=512 in text must NOT leave unpaired high surrogate
        val paddedText = "Поверните направо " + "a".repeat(493) + "\uD83D\uDE97"
        assertEquals(513, paddedText.length)
        val res = YandexNavParser.parse("ru.yandex.yandexnavi", "200 м", paddedText) as NavParseResult.Maneuver
        assertEquals(511, res.instruction.streetOrAction.length)
        assertTrue(hasValidPair(res.instruction.streetOrAction))

        // Surrogate pair straddling MAX_SHARED_TEXT_LEN=2048 in parseSharedText must NOT split pair
        val geoHeader = "geo:55.35,86.08\n"
        val fits2048 = geoHeader + "\u200B".repeat(2048 - geoHeader.length - 2) + "\uD83D\uDE97"
        val parsedFits = YandexLinkParser.parseSharedText(fits2048)
        assertNotNull(parsedFits)
        assertEquals("\uD83D\uDE97", parsedFits!!.label)
        assertTrue(hasValidPair(parsedFits.label))

        val straddles2048 = geoHeader + "\u200B".repeat(2048 - geoHeader.length - 1) + "\uD83D\uDE97"
        val parsedStraddle = YandexLinkParser.parseSharedText(straddles2048)
        assertNotNull(parsedStraddle)
        assertEquals("", parsedStraddle!!.label)
        assertTrue(hasValidPair(parsedStraddle.label))
        assertNull(YandexLinkParser.parseSharedText("a".repeat(2047) + "\uD83D\uDE97"))

        // Surrogate pair straddling MAX_LABEL_LEN=64 in sanitizeLabel must NOT leave unpaired high surrogate
        val labelWithBoundaryEmoji = "a".repeat(63) + "\uD83D\uDE97"
        val parsed = YandexLinkParser.parseSharedText("$labelWithBoundaryEmoji\ngeo:55.35,86.08")
        assertNotNull(parsed)
        assertTrue(hasValidPair(parsed!!.label))
        assertEquals(63, parsed.label.length)

        // Direct non-Russian/non-ASCII Unicode letter detection & lowercasing in letterLowerOrEmpty
        assertEquals("қазақстан", YandexNavParser.letterLowerOrEmpty("ҚАЗАҚСТАН"))
        assertEquals("қазақстан", YandexNavParser.letterLowerOrEmpty("қазақстан"))
        assertEquals("ü", YandexNavParser.letterLowerOrEmpty("Ü"))
        assertEquals("ü", YandexNavParser.letterLowerOrEmpty("ü"))
        assertEquals("", YandexNavParser.letterLowerOrEmpty("12345 !@#"))
    }

    private fun hasValidPair(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return false
                i += 2
            } else if (ch.isLowSurrogate()) {
                return false
            } else {
                i++
            }
        }
        return true
    }

    // --- DOM-5: GeoMath bounds checks, haversine clamp, quad AABB, non-finite projection, ancestor bounds ---
    @Test
    fun dom5_geoMathHardening() {
        // Bug A: Short output arrays return safely without AIOOBE
        val short3 = IntArray(3) { -1 }
        MapFrustumCuller.computeVisibleBoundsInto(
            FloatArray(8), 100f, 100f, 10.0, 10.0, 256f, 14, short3
        )
        assertTrue(short3.all { it == -1 })
        TileAncestorMath.populateCropBounds(10, 10, 1, 256, 256, short3)
        assertTrue(short3.all { it == -1 })

        // Bug B: haversineMeters never returns NaN on finite out-of-range latitudes, preserves NaN for non-finite
        val finiteWeird = TileCoordMath.haversineMeters(100.0, 0.0, 80.0, 180.0)
        assertTrue(finiteWeird.isFinite() && finiteWeird >= 0.0)
        assertTrue(TileCoordMath.haversineMeters(Double.NaN, 0.0, 55.0, 86.0).isNaN())
        assertTrue(TileCoordMath.haversineMeters(Double.POSITIVE_INFINITY, 0.0, 55.0, 86.0).isNaN())

        // Bug C: tileIntersectsQuad handles inverted (right < left, bottom < top) tile coords
        val quad = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(80f, 80f, 20f, 20f, quad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(250f, 250f, 150f, 150f, quad))

        // Bug D contract (MATH-006): projectScreenCornersToMapPlane sanitizes non-finite inputs to finite output;
        // computeVisibleBounds still triggers its 5x5 fail-safe fallback when given an explicit NaN quad.
        val nanProj = MapFrustumCuller.projectScreenCornersToMapPlane(Float.NaN, 600f, 512f, 300f, 45f, 0f)
        assertEquals(8, nanProj.size)
        assertTrue(nanProj.all { it.isFinite() })
        val fallbackBounds = MapFrustumCuller.computeVisibleBounds(FloatArray(8) { Float.NaN }, 512f, 300f, 100.5, 100.5, 256f, 12)
        assertEquals(VisibleTileBounds(98, 102, 98, 102), fallbackBounds)
        val infCamProj = MapFrustumCuller.projectScreenCornersToMapPlane(1024f, 600f, 512f, 300f, 45f, 30f, Float.POSITIVE_INFINITY)
        assertTrue(infCamProj.all { it.isFinite() })

        // Bug E: ancestorKeyForStep rejects z > 30 and negative x/y
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(31, 10, 10), 1))
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(14, -1, 10), 1))
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(14, 10, -5), 1))
        assertEquals(TileKey(13, 5, 6), TileAncestorMath.ancestorKeyForStep(TileKey(14, 10, 12), 1))
    }

    // --- DOM-6: DriverAssistRules Double slope overflow immunity + car-HU bezel overscan preserved ---
    @Test
    fun dom6_driverAssistRulesBezelOverscanAndFloatOverflow() {
        // Capacitive head-unit bezel overscan remains supported
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 1045f, containerWidthPx = 1024f, totalDx = -60f, totalDy = 5f,
                edgeZonePx = 64f, edgeThresholdPx = 40f, bodyThresholdPx = 80f, childConsumed = true
            )
        )
        // Extreme finite Float values where absDy * 1.55f would overflow Float to +Infinity
        val hugeDx = Float.MAX_VALUE
        val hugeDy = Float.MAX_VALUE / 2f
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 500f, containerWidthPx = 1024f, totalDx = -hugeDx, totalDy = hugeDy,
                edgeZonePx = 64f, edgeThresholdPx = 40f, bodyThresholdPx = 80f, childConsumed = false
            )
        )
        assertTrue(
            DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                totalDx = hugeDx, totalDy = hugeDy, thresholdPx = 80f, childConsumed = false
            )
        )
    }

    // --- DOM-7: SpeedAdaptiveZoom zoom clamping 0..30 + emergencyDeltaKmh == 0 fallback ---
    @Test
    fun dom7_speedAdaptiveZoomClampsZoomBoundsAndRejectsZeroEmergencyDelta() {
        val zLow = SpeedAdaptiveZoom(initialZoom = -5, minZoom = -10, maxZoom = -2)
        assertEquals(0, zLow.currentZoom)
        val zHigh = SpeedAdaptiveZoom(initialZoom = 50, minZoom = 35, maxZoom = 40)
        assertEquals(30, zHigh.currentZoom)

        // emergencyDeltaKmh == 0.0 must fall back to 30.0 so manual override is NOT unlocked immediately
        val z = SpeedAdaptiveZoom(initialZoom = 16, emergencyDeltaKmh = 0.0, manualCooldownMs = 20_000L)
        z.onManualZoom(14, currentSpeedKmh = 60.0, nowMs = 1_000L)
        assertTrue(z.isManualOverrideActive(1_500L))
        // Small delta (5 km/h < 30 km/h fallback) keeps manual override locked
        assertEquals(14, z.update(speedKmh = 65.0, nowMs = 2_000L))
        assertTrue(z.isManualOverrideActive(2_000L))
        // Abrupt braking (>= 30 km/h) unlocks override
        z.update(speedKmh = 25.0, nowMs = 3_000L)
        assertFalse(z.isManualOverrideActive(3_000L))
    }

    // --- DOM-8 (MATH-005): TripComputer rejects accuracyMeters == 0f without latching started=true ---
    @Test
    fun dom8_tripComputerRejectsZeroAccuracyWithoutBreakingStartedTimer() {
        val tc = TripComputer()
        val s0 = tc.onLocationFix(55.35, 86.08, speedKmh = 0.0, accuracyMeters = 0f, nowMs = 1_000L)
        assertFalse(tc.hasStarted)
        assertEquals(0.0, s0.distanceKm, 0.0)
        // Second fix with 0f accuracy must also be ignored (no stationary wander or premature elapsed timer)
        val s1 = tc.onLocationFix(55.3501, 86.0801, speedKmh = 0.0, accuracyMeters = 0f, nowMs = 2_000L)
        assertFalse(tc.hasStarted)
        assertEquals(0.0, s1.distanceKm, 0.0)
        assertEquals(0L, s1.elapsedMs)
        // Valid positive accuracy starts timer and accumulates distance normally
        tc.onLocationFix(55.35, 86.08, speedKmh = 40.0, accuracyMeters = 8f, nowMs = 3_000L)
        assertTrue(tc.hasStarted)
        val s3 = tc.onLocationFix(55.351, 86.08, speedKmh = 40.0, accuracyMeters = 8f, nowMs = 13_000L)
        assertEquals(10_000L, s3.elapsedMs)
        assertTrue(s3.distanceKm > 0.05)
    }

    // --- DOM-9: Elm327Protocol truncated CAN/KWP frames, case-insensitive SIG, BiDi/surrogates, cached unsupportedPids ---
    @Test
    fun dom9_elm327ProtocolHardeningAndCachedUnsupportedPids() {
        // Bug A: Truncated CAN/KWP declared-length frames rejected; valid padded/checksummed accepted
        assertNull(Elm327Protocol.parseCoolantTempC("7E8 07 41 05 82"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E807410582"))
        assertNull(Elm327Protocol.parseCoolantTempC("84 F1 11 41 05 82"))
        assertNull(Elm327Protocol.parseCoolantTempC("84F111410582"))
        assertNull(Elm327Protocol.parseCoolantTempC("80 F1 11 04 41 05 82"))
        assertNull(Elm327Protocol.parseCoolantTempC("80F11104410582"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("7E8 03 41 05 82 00 00 00 00"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("7E80341058200000000"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("83 F1 11 41 05 82 55"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("80 F1 11 03 41 05 82 55"))

        // Bug B: Uppercase/mixed-case standard Bluetooth SIG UUID recognized
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("0000180A-0000-1000-8000-00805F9B34FB"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("0000180F-0000-1000-8000-00805f9b34fb"))
        assertFalse(Elm327Protocol.isStandardBluetoothSigService("0000FFF0-0000-1000-8000-00805F9B34FB"))

        // Bug C: BiDi FORMAT chars stripped and surrogate pairs never split at 32/64 caps
        assertEquals("OBDII", Elm327Protocol.matchObdDeviceName("OBD\u202EII\u200B"))
        val emojiBoundary = "OBD" + "x".repeat(28) + "\uD83D\uDE97"
        val sanitized = Elm327Protocol.matchObdDeviceName(emojiBoundary)
        assertNotNull(sanitized)
        assertEquals(31, sanitized!!.length)
        assertTrue(hasValidPair(sanitized))

        // Perf D: Elm327SessionMachine caches unsupportedPids identically across reset / disable / setDemandedPids
        val sm = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        repeat(Elm327Protocol.INIT_COMMANDS.size) {
            sm.nextRequest()
            sm.onIncomingAscii("OK\r>")
        }
        // Acquire KWP on first cycle (ATRV + 0105)
        sm.nextRequest(); sm.onIncomingAscii("14.1V\r>")
        sm.nextRequest(); sm.onIncomingAscii("41 05 82\r>")
        // 3 consecutive NO DATA misses on 010C disable ENGINE_RPM
        var lastUnsupported: Set<ObdPid> = emptySet()
        repeat(3) {
            sm.nextRequest(); sm.onIncomingAscii("14.1V\r>")
            sm.nextRequest(); sm.onIncomingAscii("41 05 82\r>")
            val req = sm.nextRequest()
            assertEquals("010C", req.command)
            val ev = sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed
            lastUnsupported = ev.outcome.unsupportedPids
        }
        assertEquals(setOf(ObdPid.ENGINE_RPM), lastUnsupported)
        // Re-evaluating setDemandedPids removes unsupported cache entry
        sm.setDemandedPids(emptySet())
        sm.nextRequest()
        val ev2 = sm.onIncomingAscii("14.1V\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertTrue(ev2.outcome.unsupportedPids.isEmpty())
    }

    // --- DOM-10: TileValidation ANMF RFC 9649 strictness (exactly 1 image chunk, no trailing junk) ---
    @Test
    fun dom10_tileValidationAnmfStrictness() {
        val vp8lChunk = buildVp8lChunk(256, 256)
        // 1 valid VP8L inner chunk (with mandatory RIFF 0x00 odd-chunk pad) -> accepted
        val validAnmf = buildVp8xWithAnmf(256, 256, vp8lChunk + byteArrayOf(0))
        assertTrue(TileValidation.parseValidTileDimensions(validAnmf) >= 0L)
        // 0 inner image chunks (empty ANMF) -> rejected
        val emptyAnmf = buildVp8xWithAnmf(256, 256, ByteArray(0))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(emptyAnmf))
        // 2 inner VP8L chunks (padded) -> rejected
        val twoChunks = vp8lChunk + byteArrayOf(0) + vp8lChunk + byteArrayOf(0)
        val multiAnmf = buildVp8xWithAnmf(256, 256, twoChunks)
        assertEquals(-1L, TileValidation.parseValidTileDimensions(multiAnmf))
        // Trailing 4 unparsed junk bytes inside ANMF (pad + 4 junk bytes) -> rejected
        val trailingJunk = vp8lChunk + byteArrayOf(0, 1, 2, 3, 4)
        val junkAnmf = buildVp8xWithAnmf(256, 256, trailingJunk)
        assertEquals(-1L, TileValidation.parseValidTileDimensions(junkAnmf))
    }

    // --- DOM-11: KemerovoFmDirectory leading whitespace (O(1) + NBSP), space collapse, invisible blank fillers ---
    @Test
    fun dom11_kemerovoFmDirectorySanitizationHardening() {
        assertEquals("DFM", KemerovoFmDirectory.sanitizeCustomLabel(" ".repeat(80) + "DFM"))
        assertEquals("DFM", KemerovoFmDirectory.sanitizeCustomLabel("\u00A0".repeat(80) + "DFM"))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel(" ".repeat(500_000) + "DFM"))
        assertEquals("Hit FM", KemerovoFmDirectory.sanitizeCustomLabel("Hit    FM"))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel("\u2800\u2800"))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel("\u3164\uFFA0"))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel("\u115F\u1160"))
    }

    // --- DOM-12: WidgetConfig & WidgetMetricsConfig decodeList / normalizeSlots ---
    @Test
    fun dom12_widgetConfigAndMetricsHardening() {
        // WidgetLayoutEngine.setVisible remains accessible internally and preserves round-trip
        val defaults = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        val updated = WidgetLayoutEngine.setVisible(defaults, WidgetType.RADIO, true)
        assertTrue(updated.first { it.type == WidgetType.RADIO }.visible)
        assertEquals(updated, WidgetLayoutEngine.decode(WidgetLayoutEngine.encode(updated), LauncherSkin.AMBIENT_HORIZON))

        // WidgetMetricsEngine.decodeList handles whitespace, blanks, duplicates, and unknown tokens cleanly
        val decoded = WidgetMetricsEngine.decodeList(
            raw = " , OBD_SPEED , UNKNOWN , ENGINE_RPM , OBD_SPEED ",
            size = 4,
            defaults = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            allEntries = ObdMetricKind.entries
        )
        assertEquals(4, decoded.size)
        assertEquals(ObdMetricKind.OBD_SPEED, decoded[0])
        assertEquals(ObdMetricKind.ENGINE_RPM, decoded[1])
        assertEquals(4, decoded.distinct().size)
    }

    private fun buildVp8lChunk(w: Int, h: Int): ByteArray {
        val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14)
        return byteArrayOf(
            'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), 'L'.code.toByte(),
            7, 0, 0, 0,
            0x2F,
            (bits and 0xFF).toByte(), ((bits ushr 8) and 0xFF).toByte(),
            ((bits ushr 16) and 0xFF).toByte(), ((bits ushr 24) and 0xFF).toByte(),
            0x00, 0x00
        )
    }

    private fun buildVp8xWithAnmf(w: Int, h: Int, innerChunks: ByteArray): ByteArray {
        val anmfPayloadLen = 16 + innerChunks.size
        val anmfPad = anmfPayloadLen and 1
        val animChunkLen = 14 // "ANIM" (4) + size=6 (4) + payload (6)
        val riffSize = 4 + 18 + animChunkLen + 8 + anmfPayloadLen + anmfPad
        val out = ByteArray(8 + riffSize)
        fun put4(off: Int, s: String) { for (i in 0..3) out[off + i] = s[i].code.toByte() }
        fun putLe32(off: Int, v: Int) {
            out[off] = (v and 0xFF).toByte(); out[off + 1] = ((v ushr 8) and 0xFF).toByte()
            out[off + 2] = ((v ushr 16) and 0xFF).toByte(); out[off + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        fun putLe24(off: Int, v: Int) {
            out[off] = (v and 0xFF).toByte(); out[off + 1] = ((v ushr 8) and 0xFF).toByte()
            out[off + 2] = ((v ushr 16) and 0xFF).toByte()
        }
        put4(0, "RIFF"); putLe32(4, riffSize); put4(8, "WEBP")
        put4(12, "VP8X"); putLe32(16, 10); out[20] = 0x02 // animation flag
        putLe24(24, w - 1); putLe24(27, h - 1)
        put4(30, "ANIM"); putLe32(34, 6)
        put4(44, "ANMF"); putLe32(48, anmfPayloadLen)
        putLe24(52 + 6, w - 1); putLe24(52 + 9, h - 1)
        System.arraycopy(innerChunks, 0, out, 68, innerChunks.size)
        return out
    }
}

/**
 * Pure-JVM JaCoCo branch-coverage supplement for Phase 4.2A domain classes (kept separate from
 * Phase42DomainTest.kt so Phase42DomainTest.kt SHA-256 remains identical to all 34 red.log proofs).
 */
class Phase42DomainCoverageTest {

    private fun putBe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: ByteArray, data: ByteArray, crcOverride: Long? = null) {
        putBe32(out, data.size)
        out.write(type)
        out.write(data)
        val crcVal = crcOverride ?: CRC32().apply { update(type); update(data) }.value
        putBe32(out, crcVal.toInt())
    }

    private fun pngHeader(w: Int = 256, h: Int = 256, bitDepth: Int = 8, colorType: Int = 2): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            putBe32(this, w); putBe32(this, h)
            write(bitDepth); write(colorType); write(0); write(0); write(0)
        }.toByteArray()
        writeChunk(baos, "IHDR".toByteArray(), ihdr)
        return baos.toByteArray()
    }

    private fun validPng(
        w: Int = 16,
        h: Int = 16,
        colorType: Int = 2,
        bitDepth: Int = 8,
        includePlte: Boolean = colorType == 3,
        plteBytes: ByteArray = byteArrayOf(1, 2, 3, 4, 5, 6),
        extraChunkAfterIdat: Pair<String, ByteArray>? = null,
        secondIdatAfterExtra: Boolean = false
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(pngHeader(w, h, bitDepth, colorType))
        if (includePlte) writeChunk(baos, "PLTE".toByteArray(), plteBytes)
        val raw = ByteArray(16)
        val def = Deflater().apply { setInput(raw); finish() }
        val tmp = ByteArray(64)
        val n = def.deflate(tmp)
        def.end()
        val idat = tmp.copyOf(maxOf(n, 16))
        writeChunk(baos, "IDAT".toByteArray(), idat)
        if (extraChunkAfterIdat != null) {
            writeChunk(baos, extraChunkAfterIdat.first.toByteArray(), extraChunkAfterIdat.second)
        }
        if (secondIdatAfterExtra) {
            writeChunk(baos, "IDAT".toByteArray(), idat)
        }
        writeChunk(baos, "IEND".toByteArray(), ByteArray(0))
        return baos.toByteArray()
    }

    private fun putLe16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putLe24(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v ushr 8) and 0xFF).toByte(); b[off + 2] = ((v ushr 16) and 0xFF).toByte()
    }

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte(); b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun riffChunk(fourCc: String, payload: ByteArray, padByte: Byte? = 0): ByteArray {
        val needPad = (payload.size and 1) == 1 && padByte != null
        val out = ByteArray(8 + payload.size + if (needPad) 1 else 0)
        fourCc.toByteArray().copyInto(out, 0)
        putLe32(out, 4, payload.size)
        payload.copyInto(out, 8)
        if (needPad) out[8 + payload.size] = padByte!!
        return out
    }

    private fun riffWebp(vararg chunks: ByteArray, trailing: ByteArray = ByteArray(0)): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write("WEBP".toByteArray())
            chunks.forEach { write(it) }
            write(trailing)
        }.toByteArray()
        return ByteArray(8 + body.size).also { out ->
            "RIFF".toByteArray().copyInto(out, 0)
            putLe32(out, 4, body.size)
            body.copyInto(out, 8)
        }
    }

    private fun vp8Payload(w: Int, h: Int, size: Int = 12, show: Boolean = true, badCodeIdx: Int = -1): ByteArray =
        ByteArray(size).also { p ->
            p[0] = if (show) 0x30 else 0x20
            p[3] = 0x9D.toByte(); p[4] = 0x01; p[5] = 0x2A
            if (badCodeIdx in 3..5) p[badCodeIdx] = 0x00
            putLe16(p, 6, w); putLe16(p, 8, h)
        }

    private fun vp8lPayload(w: Int, h: Int, size: Int = 7): ByteArray =
        ByteArray(size).also { p ->
            p[0] = 0x2F
            val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14)
            putLe32(p, 1, bits)
        }

    private fun vp8xChunk(w: Int, h: Int, flags: Int = 0): ByteArray =
        riffChunk("VP8X", ByteArray(10).also { p ->
            p[0] = flags.toByte(); putLe24(p, 4, w - 1); putLe24(p, 7, h - 1)
        })

    private fun anmfChunk(w: Int, h: Int, vararg inner: ByteArray, xHalf: Int = 0, yHalf: Int = 0): ByteArray {
        val body = ByteArrayOutputStream().apply {
            val hdr = ByteArray(16)
            putLe24(hdr, 0, xHalf); putLe24(hdr, 3, yHalf); putLe24(hdr, 6, w - 1); putLe24(hdr, 9, h - 1)
            write(hdr)
            inner.forEach { write(it) }
        }.toByteArray()
        return riffChunk("ANMF", body)
    }

    @Test
    fun tripComputerDualAndPersistedStateFullBranchCoverage() {
        // DualTripSnapshot activeSnapshot for both legs
        val snapA = TripSnapshot(distanceKm = 1.5)
        val snapB = TripSnapshot(distanceKm = 42.0)
        assertEquals(snapA, DualTripSnapshot(snapA, snapB, TripLegId.TRIP_A).activeSnapshot)
        assertEquals(snapB, DualTripSnapshot(snapA, snapB, TripLegId.TRIP_B).activeSnapshot)

        // PersistedTripState.isEmpty across every single field
        assertTrue(PersistedTripState().isEmpty)
        assertFalse(PersistedTripState(distanceKm = 0.1).isEmpty)
        assertFalse(PersistedTripState(elapsedMs = 1L).isEmpty)
        assertFalse(PersistedTripState(movingMs = 1L).isEmpty)
        assertFalse(PersistedTripState(maxSpeedKmh = 1.0).isEmpty)
        assertTrue(PersistedTripState(-1.0, -2L, -3L, -4.0, -5L).isEmpty)

        // PersistedTripState.sanitize boundary clamping & non-finite fallback
        val dirty = PersistedTripState(Double.NaN, 100L, 500L, Double.POSITIVE_INFINITY, -99L)
        val clean = PersistedTripState.sanitize(dirty)
        assertEquals(0.0, clean.distanceKm, 0.0)
        assertEquals(500L, clean.movingMs)
        assertEquals(500L, clean.elapsedMs)
        assertEquals(0.0, clean.maxSpeedKmh, 0.0)
        assertEquals(0L, clean.lastUpdateEpochMs)

        val negAndHuge = PersistedTripState(-5.0, 200L, -10L, -3.0, 1000L)
        assertEquals(0.0, PersistedTripState.sanitize(negAndHuge).distanceKm, 0.0)
        assertEquals(0.0, PersistedTripState.sanitize(negAndHuge).maxSpeedKmh, 0.0)
        val capped = PersistedTripState.sanitize(PersistedTripState(9_999_999.0, 100L, 50L, 999.0, 500L))
        assertEquals(1_000_000.0, capped.distanceKm, 0.0)
        assertEquals(320.0, capped.maxSpeedKmh, 0.0)

        // PersistedTripState.decode rejection branches
        assertEquals(PersistedTripState(), PersistedTripState.decode(null))
        assertEquals(PersistedTripState(), PersistedTripState.decode("   "))
        assertEquals(PersistedTripState(), PersistedTripState.decode("1".repeat(129)))
        assertEquals(PersistedTripState(), PersistedTripState.decode("1.0,2,3,4.0"))
        assertEquals(PersistedTripState(), PersistedTripState.decode("bad,2,3,4.0,5"))
        assertEquals(PersistedTripState(), PersistedTripState.decode("1.0,bad,3,4.0,5"))
        assertEquals(PersistedTripState(), PersistedTripState.decode("1.0,2,bad,4.0,5"))
        assertEquals(PersistedTripState(), PersistedTripState.decode("1.0,2,3,bad,5"))
        assertEquals(PersistedTripState(), PersistedTripState.decode("1.0,2,3,4.0,bad"))
        val rt = PersistedTripState.decode(PersistedTripState.encode(PersistedTripState(12.3456, 60000L, 45000L, 88.5, 123456L)))
        assertEquals(12.3456, rt.distanceKm, 1e-4)

        // DualTripComputer selectLeg / toggleActiveLeg / restore edge cases / mid-session 4h auto-reset / resetLeg
        val dual = DualTripComputer(autoResetGapMs = 100L) // clamped to 60_000L
        dual.selectLeg(TripLegId.TRIP_B)
        assertEquals(TripLegId.TRIP_A, dual.toggleActiveLeg())
        assertEquals(TripLegId.TRIP_B, dual.toggleActiveLeg())

        // Restore with empty state & lastUpdateEpochMs=0 & nowEpochMs <= lastUpdateEpochMs
        val emptySnap = dual.restore(PersistedTripState(), PersistedTripState(), 1000L, 0L)
        assertEquals(0.0, emptySnap.tripA.distanceKm, 0.0)
        val noEpochSnap = dual.restore(
            PersistedTripState(2.0, 1000L, 1000L, 50.0, lastUpdateEpochMs = 0L),
            PersistedTripState(5.0, 2000L, 2000L, 60.0, lastUpdateEpochMs = 5000L),
            nowMonoMs = 1000L,
            nowEpochMs = 4000L
        )
        assertEquals(2.0, noEpochSnap.tripA.distanceKm, 1e-6)
        assertEquals(5.0, noEpochSnap.tripB.distanceKm, 1e-6)

        // Restore with backward/equal epoch and huge Long overflow diff
        val sameEpoch = dual.restore(
            PersistedTripState(1.0, 1000L, 0L, 20.0, lastUpdateEpochMs = 10_000L),
            PersistedTripState(3.0, 1000L, 0L, 20.0, lastUpdateEpochMs = 10_000L),
            nowMonoMs = 2000L,
            nowEpochMs = 10_000L
        )
        assertEquals(1.0, sameEpoch.tripA.distanceKm, 1e-6)

        // Mid-session 4h gap auto-resets Trip A while preserving Trip B; also coarse fix before start keeps epoch unchanged
        val fresh = DualTripComputer()
        fresh.onLocationFix(55.35, 86.08, 40.0, 99f, 1_000L, nowEpochMs = 1_000_000L) // rejected coarse
        fresh.onLocationFix(55.35, 86.08, 40.0, 5f, 2_000L, nowEpochMs = 0L) // zero epoch
        fresh.onLocationFix(55.351, 86.08, 40.0, 5f, 12_000L, nowEpochMs = 10_000_000L)
        val afterMidGap = fresh.onLocationFix(
            55.352, 86.08, 40.0, 5f, 20_000_000L,
            nowEpochMs = 10_000_000L + DualTripComputer.TRIP_A_AUTO_RESET_GAP_MS
        )
        assertEquals(0.0, afterMidGap.tripA.distanceKm, 1e-9)
        assertTrue(afterMidGap.tripB.distanceKm > 0.1)
        fresh.resetLeg(TripLegId.TRIP_A, 20_001_000L)
        fresh.resetLeg(TripLegId.TRIP_B, 20_002_000L)
        val (ea, eb) = fresh.exportPersisted(20_002_000L, -5L)
        assertEquals(0.0, ea.distanceKm, 0.0)
        assertEquals(0.0, eb.distanceKm, 0.0)

        // TripComputer restore empty + saturatingAdd overflow + long moveDtMs > 15s + negative accuracy
        val tc = TripComputer()
        assertEquals(0L, tc.restoreFromPersisted(PersistedTripState(), 100L).elapsedMs)
        tc.restoreFromPersisted(PersistedTripState(1.0, Long.MAX_VALUE - 10L, Long.MAX_VALUE - 5L, 50.0, 1L), 100L)
        assertEquals(Long.MAX_VALUE, tc.snapshot(200L).elapsedMs)
        tc.reset(0L)
        tc.onLocationFix(55.35, 86.08, 50.0, 5f, 1_000L)
        tc.onLocationFix(55.35, 86.08, 50.0, Float.NaN, 2_000L)
        val sLong = tc.onLocationFix(55.351, 86.08, 50.0, 5f, 25_000L) // moveDtMs=24s > 15s
        assertEquals(0L, sLong.movingMs)
        // Stationary outlier chain with out-of-order timestamp <= outlierMs
        tc.onLocationFix(55.40, 86.08, 0.0, 5f, 26_000L)
        tc.onLocationFix(55.40, 86.08, 0.0, 5f, 26_000L)
        // Move past 15s window since outlier
        tc.onLocationFix(55.352, 86.08, 0.0, 5f, 45_000L)
    }

    @Test
    fun geoMathHaversineGeodesicAndFrustumNonConvexFullBranchCoverage() {
        // haversineMeters non-finite for each of 4 args + finite latitude/longitude overflow
        assertTrue(TileCoordMath.haversineMeters(Double.NaN, 0.0, 0.0, 0.0).isNaN())
        assertTrue(TileCoordMath.haversineMeters(0.0, Double.NaN, 0.0, 0.0).isNaN())
        assertTrue(TileCoordMath.haversineMeters(0.0, 0.0, Double.POSITIVE_INFINITY, 0.0).isNaN())
        assertTrue(TileCoordMath.haversineMeters(0.0, 0.0, 0.0, Double.NEGATIVE_INFINITY).isNaN())
        assertTrue(TileCoordMath.haversineMeters(-1e308, 0.0, 1e308, 0.0).isFinite())
        assertTrue(TileCoordMath.haversineMeters(0.0, -1e308, 0.0, 1e308).isFinite())

        // geodesicMetersWgs84 non-finite for each of 4 args, identical points, antipodal points, normal & polar
        assertTrue(TileCoordMath.geodesicMetersWgs84(Double.NaN, 0.0, 0.0, 0.0).isNaN())
        assertTrue(TileCoordMath.geodesicMetersWgs84(0.0, Double.POSITIVE_INFINITY, 0.0, 0.0).isNaN())
        assertTrue(TileCoordMath.geodesicMetersWgs84(0.0, 0.0, Double.NEGATIVE_INFINITY, 0.0).isNaN())
        assertTrue(TileCoordMath.geodesicMetersWgs84(0.0, 0.0, 0.0, Double.NaN).isNaN())
        assertEquals(0.0, TileCoordMath.geodesicMetersWgs84(55.35, 86.08, 55.35, 86.08), 1e-9)
        val antipodal = TileCoordMath.geodesicMetersWgs84(0.0, 0.0, 0.0, 180.0)
        assertTrue("Antipodal distance expected ~20,004 km, got $antipodal", antipodal in 19_900_000.0..20_100_000.0)
        // Two-sided WGS84 Vincenty meridian bounds (pole-to-pole & equator-to-pole catch flattening sign flip)
        val poleToPole = TileCoordMath.geodesicMetersWgs84(90.0, 0.0, -90.0, 0.0)
        assertEquals("WGS84 pole-to-pole meridian must match Vincenty 20,003,931.46m ± 50m", 20_003_931.46, poleToPole, 50.0)
        val eqToPole = TileCoordMath.geodesicMetersWgs84(0.0, 0.0, 90.0, 0.0)
        assertEquals("WGS84 equator-to-pole meridian must match Vincenty 10,001,965.73m ± 25m", 10_001_965.73, eqToPole, 25.0)
        assertTrue(TileCoordMath.geodesicMetersWgs84(55.0, 179.5, 55.0, -179.5) in 50_000.0..80_000.0)

        // projectScreenCornersToMapPlane non-finite and negative input combinations
        val badInputs = listOf(
            MapFrustumCuller.projectScreenCornersToMapPlane(-10f, 100f, 50f, 50f, 0f, 0f),
            MapFrustumCuller.projectScreenCornersToMapPlane(Float.NaN, Float.NaN, Float.NaN, Float.NaN, Float.NaN, Float.NaN, Float.NaN),
            MapFrustumCuller.projectScreenCornersToMapPlane(100f, -5f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -10f, Float.POSITIVE_INFINITY, 0f),
            MapFrustumCuller.projectScreenCornersToMapPlane(100f, 100f, 50f, 50f, 95f, 30f, -18f)
        )
        badInputs.forEach { q -> assertTrue(q.all { it.isFinite() }) }

        // Concave dart quads (posCross == 1 and reversed negCross == 1)
        val dartCw = floatArrayOf(0f, 0f, 100f, 0f, 50f, 30f, 50f, 100f)
        val dartCcw = floatArrayOf(50f, 100f, 50f, 30f, 100f, 0f, 0f, 0f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(15f, 5f, 25f, 15f, dartCw))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(40f, 40f, 48f, 50f, dartCw))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(80f, 70f, 95f, 90f, dartCw))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(15f, 5f, 25f, 15f, dartCcw))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(80f, 70f, 95f, 90f, dartCcw))

        // Self-intersecting bowtie: crossing on edges 01 x 23 AND crossing on edges 12 x 30
        val bowtie0123 = floatArrayOf(0f, 0f, 100f, 100f, 100f, 0f, 0f, 100f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(5f, 45f, 15f, 55f, bowtie0123))   // left wing (tri 1)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(85f, 45f, 95f, 55f, bowtie0123))  // right wing (tri 2)
        assertFalse(MapFrustumCuller.tileIntersectsQuad(45f, 85f, 55f, 98f, bowtie0123)) // bottom empty notch
        assertFalse(MapFrustumCuller.tileIntersectsQuad(45f, 2f, 55f, 15f, bowtie0123))  // top empty notch

        val bowtie1230 = floatArrayOf(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 5f, 55f, 15f, bowtie1230))   // top wing (tri 1)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 85f, 55f, 95f, bowtie1230))  // bottom wing (tri 2)
        assertFalse(MapFrustumCuller.tileIntersectsQuad(2f, 45f, 12f, 55f, bowtie1230))  // left empty notch
        assertFalse(MapFrustumCuller.tileIntersectsQuad(88f, 45f, 98f, 55f, bowtie1230)) // right empty notch

        // Degenerate zero-length convex edge + triangle zero-length edge
        val degQuad = floatArrayOf(0f, 0f, 0f, 0f, 100f, 0f, 100f, 100f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(50f, 10f, 60f, 20f, degQuad))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(10f, 80f, 20f, 90f, degQuad))

        // RouteGeometryMath buffer growth & degenerate fallback
        val pts = DoubleArray(40) { i -> if (i % 2 == 0) 55.0 + i * 0.001 else 86.0 + i * 0.001 }
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(pts)
        assertEquals(20, cum.size)
        val sameGc = RouteGeometryMath.buildGreatCircleFallback(55.0, 86.0, 55.0, 86.0, segments = 2)
        assertEquals(6, sameGc.size)
    }

    @Test
    fun tileValidationPngAndWebpExhaustiveBranchCoverage() {
        // Every legal W3C PNG (colorType, bitDepth) combination + illegal pairs
        for (bd in intArrayOf(1, 2, 4, 8, 16)) {
            assertTrue("ct=0 bd=$bd", TileValidation.isValidOfflinePngTile(validPng(colorType = 0, bitDepth = bd)))
        }
        assertFalse(TileValidation.isValidOfflinePngTile(validPng(colorType = 0, bitDepth = 3)))
        for (ct in intArrayOf(2, 4, 6)) {
            for (bd in intArrayOf(8, 16)) {
                assertTrue("ct=$ct bd=$bd", TileValidation.isValidOfflinePngTile(validPng(colorType = ct, bitDepth = bd)))
            }
            assertFalse(TileValidation.isValidOfflinePngTile(validPng(colorType = ct, bitDepth = 4)))
        }
        for (bd in intArrayOf(1, 2, 4, 8)) {
            assertTrue("ct=3 bd=$bd", TileValidation.isValidOfflinePngTile(validPng(colorType = 3, bitDepth = bd)))
        }
        assertFalse(TileValidation.isValidOfflinePngTile(validPng(colorType = 3, bitDepth = 16)))
        assertFalse(TileValidation.isValidOfflinePngTile(validPng(colorType = 3, bitDepth = 8, includePlte = false)))

        // Ancillary chunk after IDAT allowed; non-contiguous IDAT rejected
        assertTrue(TileValidation.isValidOfflinePngTile(validPng(extraChunkAfterIdat = "tEXt" to "a\u0000b".toByteArray())))
        assertFalse(TileValidation.isValidOfflinePngTile(validPng(extraChunkAfterIdat = "tEXt" to "a\u0000b".toByteArray(), secondIdatAfterExtra = true)))

        // Bad PLTE: empty, non-multiple of 3, >768, duplicate, after IDAT
        assertFalse(TileValidation.isValidOfflinePngTile(validPng(colorType = 3, bitDepth = 8, plteBytes = ByteArray(0))))
        assertFalse(TileValidation.isValidOfflinePngTile(validPng(colorType = 3, bitDepth = 8, plteBytes = byteArrayOf(1, 2))))
        assertFalse(TileValidation.isValidOfflinePngTile(validPng(colorType = 3, bitDepth = 8, plteBytes = ByteArray(771))))
        val dupPlte = ByteArrayOutputStream().apply {
            write(pngHeader(16, 16, 8, 3))
            writeChunk(this, "PLTE".toByteArray(), byteArrayOf(1, 2, 3))
            writeChunk(this, "PLTE".toByteArray(), byteArrayOf(1, 2, 3))
            writeChunk(this, "IDAT".toByteArray(), ByteArray(16))
            writeChunk(this, "IEND".toByteArray(), ByteArray(0))
        }.toByteArray()
        assertFalse(TileValidation.isValidOfflinePngTile(dupPlte))
        val plteAfterIdat = validPng(colorType = 2, bitDepth = 8, extraChunkAfterIdat = "PLTE" to byteArrayOf(1, 2, 3))
        assertFalse(TileValidation.isValidOfflinePngTile(plteAfterIdat))

        // Duplicate IHDR, non-ASCII chunk type, chunkLen > 0x7FFFFFFF, truncated chunk, 0 IDAT, bad IEND len/CRC/trailing
        val dupIhdr = ByteArrayOutputStream().apply {
            write(pngHeader(16, 16, 8, 2))
            writeChunk(this, "IHDR".toByteArray(), ByteArray(13))
            writeChunk(this, "IDAT".toByteArray(), ByteArray(16))
            writeChunk(this, "IEND".toByteArray(), ByteArray(0))
        }.toByteArray()
        assertFalse(TileValidation.isValidOfflinePngTile(dupIhdr))
        for (badType in listOf("1234", "[BCD", "a{cd", "abc@")) {
            val bad = validPng(extraChunkAfterIdat = badType to ByteArray(4))
            assertFalse(TileValidation.isValidOfflinePngTile(bad))
        }
        val hugeChunk = ByteArrayOutputStream().apply {
            write(pngHeader(16, 16, 8, 2))
            putBe32(this, Int.MIN_VALUE) // 0x80000000
            write("IDAT".toByteArray()); write(ByteArray(32))
        }.toByteArray()
        assertFalse(TileValidation.isValidOfflinePngTile(hugeChunk))
        val truncChunk = ByteArrayOutputStream().apply {
            write(pngHeader(16, 16, 8, 2))
            putBe32(this, 500)
            write("IDAT".toByteArray()); write(ByteArray(32))
        }.toByteArray()
        assertFalse(TileValidation.isValidOfflinePngTile(truncChunk))
        val noIdat = ByteArrayOutputStream().apply {
            write(pngHeader(16, 16, 8, 2))
            writeChunk(this, "tEXt".toByteArray(), ByteArray(24))
            writeChunk(this, "IEND".toByteArray(), ByteArray(0))
        }.toByteArray()
        assertFalse(TileValidation.isValidOfflinePngTile(noIdat))
        val badIendLen = ByteArrayOutputStream().apply {
            write(pngHeader(16, 16, 8, 2))
            writeChunk(this, "IDAT".toByteArray(), ByteArray(20))
            writeChunk(this, "IEND".toByteArray(), byteArrayOf(1))
        }.toByteArray()
        assertFalse(TileValidation.isValidOfflinePngTile(badIendLen))
        val badIendCrc = ByteArrayOutputStream().apply {
            write(pngHeader(16, 16, 8, 2))
            writeChunk(this, "IDAT".toByteArray(), ByteArray(20))
            writeChunk(this, "IEND".toByteArray(), ByteArray(0), crcOverride = 0x12345678L)
        }.toByteArray()
        assertFalse(TileValidation.isValidOfflinePngTile(badIendCrc))
        val trailingAfterIend = validPng() + byteArrayOf(0, 0, 0, 0, 't'.code.toByte(), 'E'.code.toByte(), 'X'.code.toByte(), 't'.code.toByte(), 0, 0, 0, 0)
        assertFalse(TileValidation.isValidOfflinePngTile(trailingAfterIend))

        // Size & null checks for unified / PNG / WebP validators
        assertFalse(TileValidation.isValidOfflinePngTile(null))
        assertFalse(TileValidation.isValidOfflinePngTile(ByteArray(TileValidation.MAX_PNG_BYTES + 1)))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(null))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(ByteArray(10)))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(ByteArray(TileValidation.MAX_TILE_BYTES + 1)))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(ByteArray(64) { 0xFF.toByte() }))
        assertEquals(-1L, TileValidation.parseValidWebpTileDimensions(null))
        assertEquals(-1L, TileValidation.parseValidWebpTileDimensions(ByteArray(10)))
        assertEquals(-1L, TileValidation.parseValidWebpTileDimensions(ByteArray(TileValidation.MAX_TILE_BYTES + 1)))
        assertTrue(TileValidation.isValidTile(validPng()))

        // WebP odd-chunk padding, start-code corruption, animated/static VP8X mismatch, ANMF inner padding
        val oddVp8Ok = riffWebp(riffChunk("VP8 ", vp8Payload(16, 16, size = 11), padByte = 0))
        assertTrue(TileValidation.isValidTile(oddVp8Ok))
        assertTrue(TileValidation.hasValidWebpDimensions(oddVp8Ok))
        assertFalse(TileValidation.isValidTile(riffWebp(riffChunk("VP8 ", vp8Payload(16, 16, size = 11), padByte = 1))))
        assertFalse(TileValidation.isValidTile(riffWebp(riffChunk("VP8 ", vp8Payload(16, 16, size = 11), padByte = null))))
        assertFalse(TileValidation.isValidTile(riffWebp(riffChunk("VP8 ", vp8Payload(16, 16, size = 10)), trailing = byteArrayOf(0, 0))))
        assertFalse(TileValidation.isValidTile(riffWebp(riffChunk("VP8L", vp8lPayload(16, 16, size = 6)), trailing = byteArrayOf(0, 0))))
        for (badIdx in 3..5) {
            assertFalse(TileValidation.isValidTile(riffWebp(riffChunk("VP8 ", vp8Payload(16, 16, badCodeIdx = badIdx)))))
        }
        assertFalse(TileValidation.isValidTile(riffWebp(riffChunk("VP8 ", vp8Payload(0, 16)))))
        assertFalse(TileValidation.isValidTile(riffWebp(riffChunk("VP8 ", vp8Payload(16, 0)))))
        assertFalse(TileValidation.isValidTile(riffWebp(riffChunk("VP8X", ByteArray(9)))))
        // Animated VP8X edge cases: wrong ANIM size, duplicate ANIM, missing ANIM, 0 ANMF, static VP8 in anim, ANIM in static
        val anim6 = riffChunk("ANIM", ByteArray(6))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), riffChunk("ANIM", ByteArray(4)), anmfChunk(16, 16, riffChunk("VP8L", vp8lPayload(16, 16))))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), anim6, anim6, anmfChunk(16, 16, riffChunk("VP8L", vp8lPayload(16, 16))))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), anim6)))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), anmfChunk(16, 16, riffChunk("VP8L", vp8lPayload(16, 16))))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), anim6, riffChunk("VP8 ", vp8Payload(16, 16)))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x00), anim6, riffChunk("VP8L", vp8lPayload(16, 16)))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x00), riffChunk("VP8 ", vp8Payload(16, 16)), riffChunk("VP8 ", vp8Payload(16, 16)))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x00), riffChunk("VP8 ", vp8Payload(32, 16)))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x00), riffChunk("VP8L", vp8lPayload(16, 16), padByte = 0x7F))))
        // ANMF non-zero inner pad & truncated inner chunk
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), anim6, anmfChunk(16, 16, riffChunk("VP8L", vp8lPayload(16, 16), padByte = 0x02)))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), anim6, anmfChunk(16, 16, riffChunk("VP8 ", vp8Payload(32, 16))))))
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), anim6, anmfChunk(16, 16, riffChunk("VP8L", vp8lPayload(16, 32))))))
        val truncInner = ByteArray(10).also { "VP8L".toByteArray().copyInto(it, 0); putLe32(it, 4, 99) }
        assertFalse(TileValidation.isValidTile(riffWebp(vp8xChunk(16, 16, 0x02), anim6, anmfChunk(16, 16, truncInner))))
        // Non-matching riffSize + 8 != bytes.size
        val extraOutsideRiff = oddVp8Ok + byteArrayOf(0)
        assertFalse(TileValidation.isValidTile(extraOutsideRiff))
    }

    @Test
    fun elm327ProtocolDiagnosticsJ1850NrcAndSessionBranches() {
        // classifyObdDiagReason: all 8 branches + ObdDiagReason enum metadata
        assertEquals(ObdDiagReason.DISABLED, Elm327Protocol.classifyObdDiagReason(false, true, true, false, 1, 0))
        assertEquals(ObdDiagReason.YIELDED_TO_SCANNER, Elm327Protocol.classifyObdDiagReason(true, true, true, true, 1, 0))
        assertEquals(ObdDiagReason.NO_PERMISSION, Elm327Protocol.classifyObdDiagReason(true, false, true, false, 1, 0))
        assertEquals(ObdDiagReason.BT_OFF, Elm327Protocol.classifyObdDiagReason(true, true, false, false, 1, 0))
        assertEquals(ObdDiagReason.CLASSIC_ONLY_ADAPTER, Elm327Protocol.classifyObdDiagReason(true, true, true, false, 0, 1))
        assertEquals(ObdDiagReason.NO_BONDED_ADAPTER, Elm327Protocol.classifyObdDiagReason(true, true, true, false, 0, 0))
        assertEquals(ObdDiagReason.GATT_CONNECT_FAILED, Elm327Protocol.classifyObdDiagReason(true, true, true, false, 1, 1, lastGattStatus = 133))
        assertEquals(ObdDiagReason.NONE, Elm327Protocol.classifyObdDiagReason(true, true, true, false, 1, 0, lastGattStatus = 0))
        for (r in ObdDiagReason.entries) {
            assertNotNull(r.causeRu)
            if (r == ObdDiagReason.NONE) assertFalse(r.showBluetoothSettings)
        }

        // matchObdDeviceName underscores, supplementary Cf U+E0001, lone surrogates
        assertEquals("V_LINK\uD800\uDC00", Elm327Protocol.matchObdDeviceName("V_LINK\uDB40\uDC01\uD800\uDC00"))
        assertEquals("OBD II", Elm327Protocol.matchObdDeviceName("OBD\t\nII"))
        assertFalse(Elm327Protocol.isAdapterResetBanner("   "))
        assertFalse(Elm327Protocol.isAdapterResetBanner("ELM327 v1.5", includeElmvBanner = false))
        assertTrue(Elm327Protocol.isAdapterResetBanner("ELM327 v1.5", includeElmvBanner = true))
        assertTrue(Elm327Protocol.isAdapterResetBanner("LV RESET", includeElmvBanner = false))

        // SAE J1850 PWM ATH1 41 6B <ECU> spaced & compact for Mode 41 & Mode 7F 01 NRC
        assertTrue(Elm327Protocol.isTransientOptionalError("41 6B 10 7F 01 21"))
        assertTrue(Elm327Protocol.isTransientOptionalError("41 6B 10 7F 01 22"))
        assertTrue(Elm327Protocol.isTransientOptionalError("41 6B 10 7F 01 78"))
        assertFalse(Elm327Protocol.isTransientOptionalError("41 6B 10 7F 01 11"))
        assertFalse(Elm327Protocol.isTransientOptionalError("41 6B ZZ 7F 01 21"))
        assertFalse(Elm327Protocol.isTransientOptionalError("41 6B 10 7F 02 21"))
        assertFalse(Elm327Protocol.isTransientOptionalError("41 6B 10 41 05 7B"))
        assertFalse(Elm327Protocol.isTransientOptionalError("41 6B 10 7F 01"))
        assertTrue(Elm327Protocol.isTransientOptionalError("416B107F0121"))
        assertFalse(Elm327Protocol.isTransientOptionalError("416B107F0111"))
        assertFalse(Elm327Protocol.isTransientOptionalError("416B107F0221"))
        assertFalse(Elm327Protocol.isTransientOptionalError("416B107F01"))
        assertFalse(Elm327Protocol.isTransientOptionalError("416B107F012"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 6B ZZ 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 6B 10 42 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 6B 10 41 0C 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("416B10410C7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("416B1041057"))
        assertNull(Elm327Protocol.parseCoolantTempC("416B1042057B"))

        // Mode 01 scalar parser boundary values
        assertEquals(0, Elm327Protocol.parseVehicleSpeedKmh("41 0D 00"))
        assertEquals(255, Elm327Protocol.parseVehicleSpeedKmh("41 0D FF"))
        assertEquals(0, Elm327Protocol.parseIntakeMapKpa("41 0B 00"))
        assertEquals(255, Elm327Protocol.parseIntakeMapKpa("41 0B FF"))
        assertEquals(0.0, Elm327Protocol.parseTimingAdvanceDeg("41 0E 80")!!, 0.0)
        assertEquals(-64.0, Elm327Protocol.parseTimingAdvanceDeg("41 0E 00")!!, 0.0)
        assertEquals(63.5, Elm327Protocol.parseTimingAdvanceDeg("41 0E FF")!!, 0.0)
        assertEquals(0.0, Elm327Protocol.parseShortFuelTrimPct("41 06 80")!!, 0.0)
        assertEquals(-100.0, Elm327Protocol.parseShortFuelTrimPct("41 06 00")!!, 0.0)
        assertEquals(99.2, Elm327Protocol.parseShortFuelTrimPct("41 06 FF")!!, 0.0)
        assertEquals(65_535, Elm327Protocol.parseDistSinceDtcKm("41 31 FF FF"))
        assertEquals(16_383, Elm327Protocol.parseEngineRpm("41 0C FF FF"))
        assertEquals(-40, Elm327Protocol.parseCoolantTempC("41 05 00"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 FF")) // 215C > 150C
        assertNull(Elm327Protocol.parseIntakeTempC("41 0F FF"))
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("14,2V")!!, 1e-6)
        assertNull(Elm327Protocol.parseBatteryVoltage("5.9V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("18.6V"))

        // Session machine: LV RESET co-occurring on ATRV & optional PID + ATZ with ELM327 banner + repeated reset backoff
        val m = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        assertEquals("ATZ", m.nextRequest().command)
        assertTrue(m.onIncomingAscii("ELM327 v1.5\r>") is Elm327SessionMachine.IncomingEvent.Completed)
        for (cmd in Elm327Protocol.INIT_COMMANDS.drop(1)) {
            assertEquals(cmd, m.nextRequest().command)
            m.onIncomingAscii("OK\r>")
        }
        assertEquals("ATRV", m.nextRequest().command)
        val lvBat = m.onIncomingAscii("LV RESET\r\n14.1V\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertNull(lvBat.outcome.batteryVolts)
        for (cmd in Elm327Protocol.BROWNOUT_REINIT_COMMANDS.drop(1)) {
            assertEquals(cmd, m.nextRequest().command); m.onIncomingAscii("OK\r>")
        }
        assertEquals("ATRV", m.nextRequest().command); m.onIncomingAscii("14.1V\r>")
        assertEquals("0105", m.nextRequest().command); m.onIncomingAscii("41 05 7B\r>")
        assertEquals("ATRV", m.nextRequest().command); m.onIncomingAscii("14.1V\r>")
        assertEquals("0105", m.nextRequest().command); m.onIncomingAscii("41 05 7B\r>")
        assertEquals("010C", m.nextRequest().command)
        val lvOpt = m.onIncomingAscii("LV RESET\r\n41 0C 0B B8\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertNull(lvOpt.outcome.rpm)
        assertTrue(ObdPid.ENGINE_RPM in lvOpt.outcome.clearedPids)
        // Drive repeated LV RESET past MAX_CONSECUTIVE_TIMEOUTS to hit ATZ restart (initStepIndex=0) & POLL_CYCLE_INTERVAL_MS
        repeat(4) {
            m.nextRequest()
            m.onIncomingAscii("LV RESET\r>")
        }
        assertEquals("ATZ", m.nextRequest().command)
    }

    @Test
    fun yandexNavLinkSavedPlacesSolarAndDriverAssistBranches() {
        // YandexNavParser finish word-boundary loop (first is substring, second is standalone word)
        assertEquals(
            NavParseResult.RouteFinished,
            YandexNavParser.parse("com.google.android.apps.maps", "Arrivederci then arrived", "Main St")
        )
        assertEquals(
            NavParseResult.RouteFinished,
            YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "Маршрут завершён")
        )
        // English & Russian durations (subText bare day vs strict text house suffix)
        val enDur = YandexNavParser.parse("com.google.android.apps.maps", "200 m • Turn right", "5 d street", "2 d 3 h 10 min") as NavParseResult.Maneuver
        assertEquals("2 d 3 h 10 min", enDur.instruction.remainingTime)
        val ruBareDay = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "Р-255", "2 д") as NavParseResult.Maneuver
        assertEquals("2 д", ruBareDay.instruction.remainingTime)
        // Unicode horizontal space U+2003, nonchar U+FDD0, combining mark only, lone surrogates
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "\u0301\uFDD0\uD800\uDC00\u2003", null))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "\uDBFF\uDFFF", "\u034F"))

        // YandexLinkParser deep-link & geo: parameter error branches
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://user@build_route_on_map?lat_to=55.35&lon_to=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=99.0&lon_to=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=bad&lon_to=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.35"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://show_point_on_map?lat=99.0&lon=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://show_point_on_map?lat=55.35"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://evil_auth?lat=55.35&lon=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://user@maps.yandex.ru/?ll=86.08,55.35"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map"))
        val badOrig = YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?lat_from=99&lon_from=86&lat_to=55.35&lon_to=86.08&q=Dest")
        assertNotNull(badOrig)
        assertNull(badOrig!!.originLat)
        assertEquals("Dest", badOrig.label)
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps:///?ll=86.08,55.35"))
        // geo: trailing sentence ';' trimmed cleanly; inner empty semicolon param rejected
        assertNotNull(YandexLinkParser.parseSharedText("geo:55.35,86.08;"))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,86.08;;u=5"))
        assertNotNull(YandexLinkParser.parseSharedText("geo:55.35,86.08;customflag"))
        val qParenText = YandexLinkParser.parseSharedText("geo:55.35,86.08?q=Cafe(Center)")
        assertEquals("Cafe(Center)", qParenText!!.label)
        val qPlainText = YandexLinkParser.parseSharedText("geo:55.35,86.08?q=My%20Spot")
        assertEquals("My Spot", qPlainText!!.label)
        val qCoordNoParen = YandexLinkParser.parseSharedText("geo:0,0?q=55.35,86.08")
        assertEquals(55.35, qCoordNoParen!!.destLat, 1e-6)
        // Label 64-char cap with emoji surrogate pair at position 63 + lone surrogate + U+2005 space
        val longEmoji = "A".repeat(63) + "\uD83D\uDE97"
        val parsedLong = YandexLinkParser.parseSharedText("$longEmoji\ngeo:55.35,86.08")
        assertEquals(63, parsedLong!!.label.length)

        // SavedPlacesCatalog -0.0 normalization, %.6f / %.8f / toString() formatCoord, surrogate cap at 18
        val negZeroLat = SavedPlace("nz1", "A".repeat(17) + "\uD83D\uDE97", -0.0, 1e-10, SavedPlaceIcon.FUEL)
        val negZeroLon = SavedPlace("nz2", "Точка", 55.123456789123, -0.0, SavedPlaceIcon.WORK)
        val enc = SavedPlacesCatalog.encode(listOf(negZeroLat, negZeroLon))
        val dec = SavedPlacesCatalog.decode(enc)
        assertEquals(2, dec.size)
        assertEquals(17, dec[0].label.length)
        assertEquals(1e-10, dec[0].lon, 1e-15)
        assertEquals(55.123456789123, dec[1].lat, 1e-12)
        assertEquals("", SavedPlacesCatalog.formatDistanceAndBearingRu(Double.NaN, 0.0, 55.0, 86.0))

        // DriveLockGuard non-finite engage / release, FatigueRestTracker, OverspeedAudioGuard
        val dlg = DriveLockGuard(Float.NaN, Float.POSITIVE_INFINITY)
        assertTrue(dlg.onSpeedSample(10f, hasFix = true, enabled = true))
        assertFalse(dlg.onSpeedSample(4.9f, hasFix = true, enabled = true))
        dlg.reset()
        assertFalse(OverspeedAudioGuard().onSpeedSample(80, SpeedLimitPreset.OFF, 1000L))
        val frt = FatigueRestTracker()
        assertEquals(0L, frt.onDrivingSample(0, false, 1000L, 120).continuousDrivingMs)

        // DayNightController resolve utcHours boundaries & CAN extra length/string branches
        assertEquals(ThemeSource.SOLAR, DayNightController.resolve(ThemeOverrideMode.AUTO, false, 55.35, 86.08, 172, 0.0, 12).source)
        assertEquals(ThemeSource.SOLAR, DayNightController.resolve(ThemeOverrideMode.AUTO, false, 55.35, 86.08, 172, 24.0, 12).source)
        assertEquals(ThemeSource.CLOCK, DayNightController.resolve(ThemeOverrideMode.AUTO, false, 55.35, 86.08, 172, Double.NaN, 12).source)
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "x".repeat(33)))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "on"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "off"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "true"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "false"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "2"))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "xyz"))
        for ((tok, exp) in listOf("true" to true, "on" to true, "1" to true, "night" to true, "false" to false, "off" to false, "0" to false, "day" to false, "5" to true)) {
            assertEquals(CanLightEvent.SetNight(exp), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = tok))
        }
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "-1"))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "nope"))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "x".repeat(33)))
        assertTrue(NoaaSolarCalculator.solarZenithDegrees(55.35, 86.08, -10000, 12.0).isFinite())

        // YandexNavParser word-boundary char classes (ё, digit, Cyrillic, Latin), street suffix stopwords, marks
        for (nonFinish in listOf("2arrived", "arrived2", "xarrived", "вы приехалиё", "ёвы приехали", "вы приехалиа", "авы приехали")) {
            assertTrue(nonFinish, YandexNavParser.parse("ru.yandex.yandexmaps", "100 м • Направо", nonFinish) is NavParseResult.Maneuver)
        }
        for (phrase in listOf("на советском проспекте", "по главной улице", "в тихий переулок", "к красной площади")) {
            assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "150 м", "Поверните направо $phrase") is NavParseResult.Maneuver)
        }
        assertEquals(0.0, PersistedTripState.sanitize(PersistedTripState(Double.POSITIVE_INFINITY, 0L, 0L, Double.NaN, 0L)).distanceKm, 0.0)
        // Stationary 2-spike chain spanning >15s from lastFixMs while <=15s from outlierMs
        val tcSpan = TripComputer()
        tcSpan.onLocationFix(55.35, 86.08, 0.0, 5f, 1_000L)
        tcSpan.onLocationFix(55.40, 86.08, 0.0, 5f, 10_000L)
        tcSpan.onLocationFix(55.352, 86.08, 0.0, 5f, 17_000L)
        // DualTripComputer backward epoch on onLocationFix
        val dtBack = DualTripComputer()
        dtBack.onLocationFix(55.35, 86.08, 40.0, 5f, 1_000L, nowEpochMs = 50_000L)
        dtBack.onLocationFix(55.351, 86.08, 40.0, 5f, 5_000L, nowEpochMs = 40_000L)
        // TileValidation VP8L width/height > maxDim + NoaaSolar full-year sweep
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(riffChunk("VP8L", vp8lPayload(20, 10))), maxDim = 16))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(riffChunk("VP8L", vp8lPayload(10, 20))), maxDim = 16))
        for (d in intArrayOf(1, 45, 90, 135, 180, 225, 270, 315, 365)) {
            assertTrue(NoaaSolarCalculator.solarZenithDegrees(55.35, 86.08, d, 6.0).isFinite())
        }
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "\u20DD\u0903\u2800\u0007", "\u2002\u200A"))
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "250\tм • Прямо", "100\u00A0м", "15 мин") is NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "100\nм • Налево", "") is NavParseResult.Maneuver)

        // YandexLinkParser invalid lat_from/lon_from, show_point_on_map missing/bad lat/lon, invisible q fallback
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?lat_from=bad&lon_from=bad&lat_to=55.35&lon_to=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://show_point_on_map?lat=bad&lon=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://show_point_on_map?lon=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://show_point_on_map?lat=55.35&lon=bad"))
        val invQ = YandexLinkParser.parseSharedText("Метка\ngeo:55.35,86.08?q=\u2800(\u2800)")
        assertEquals("()", invQ!!.label)
        assertEquals("Метка", YandexLinkParser.parseSharedText("Метка\ngeo:55.35,86.08?q=55.35,86.08(\u2800)")!!.label)
        assertEquals("Метка", YandexLinkParser.parseSharedText("Метка\ngeo:55.35,86.08?q=\u2800")!!.label)
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a%ZZb"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a%2Zb"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a/./b"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a//b"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a/.."))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a/bad!seg"))
        assertNotNull(YandexLinkParser.parseSharedText("http://maps.yandex.ru/?ll=86.08,55.35"))
        assertNotNull(YandexLinkParser.parseSharedText("https://yandex.ru/maps/?rtext=55.0,86.0~55.35,86.08&whatshere%5Bname%5D=Pin"))
        // YandexNavParser icon-only (no distance) & extraLines mirrored distance with/without icon
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "Поверните направо", "ул. Ленина") is NavParseResult.Maneuver)
        val extMan = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "300 м", "пр. Советский", null,
            listOf("300 м направо к 5 км", "2 км")
        ) as NavParseResult.Maneuver
        assertEquals("5 км", extMan.instruction.remainingDistance)
        // TileValidation inner truncated VP8/VP8L inside VP8X + KemerovoFmDirectory supplementary code points
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 16), riffChunk("VP8 ", ByteArray(9)))))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 16), riffChunk("VP8L", ByteArray(4)))))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 16), riffChunk("ALPH", ByteArray(4)))))
        assertEquals("FM", KemerovoFmDirectory.sanitizeCustomLabel("FM\uDB80\uDC00\uD83F\uDFFE\uDB40\uDD00\uDB40\uDC01"))
        // Elm327SessionMachine fast-driving interval, secondary fast cursor rotation, and removed in-flight PID
        val smFast = Elm327SessionMachine(
            setOf(ObdPid.THROTTLE_POS, ObdPid.ENGINE_LOAD, ObdPid.INTAKE_MAP, ObdPid.TIMING_ADVANCE)
        )
        for (cmd in Elm327Protocol.INIT_COMMANDS) { smFast.nextRequest(); smFast.onIncomingAscii("OK\r>") }
        smFast.nextRequest(); smFast.onIncomingAscii("14.1V\r>")
        smFast.nextRequest(); smFast.onIncomingAscii("41 05 7B\r>")
        smFast.nextRequest(); smFast.onIncomingAscii("14.1V\r>")
        smFast.nextRequest(); smFast.onIncomingAscii("41 05 7B\r>")
        val firstFast = smFast.nextRequest().command
        smFast.setDemandedPids(setOf(ObdPid.VEHICLE_SPEED))
        val droppedEv = smFast.onIncomingAscii("41 11 40\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS, droppedEv.outcome.nextDelayMs)
        assertTrue(firstFast.startsWith("01"))

        // TileCoordMath NaN + Inf on every parameter & zero-length cumulative distance segment
        for (bad in doubleArrayOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertTrue(TileCoordMath.haversineMeters(bad, 0.0, 0.0, 0.0).isNaN())
            assertTrue(TileCoordMath.haversineMeters(0.0, bad, 0.0, 0.0).isNaN())
            assertTrue(TileCoordMath.haversineMeters(0.0, 0.0, bad, 0.0).isNaN())
            assertTrue(TileCoordMath.haversineMeters(0.0, 0.0, 0.0, bad).isNaN())
            assertTrue(TileCoordMath.geodesicMetersWgs84(bad, 0.0, 0.0, 0.0).isNaN())
            assertTrue(TileCoordMath.geodesicMetersWgs84(0.0, bad, 0.0, 0.0).isNaN())
            assertTrue(TileCoordMath.geodesicMetersWgs84(0.0, 0.0, bad, 0.0).isNaN())
            assertTrue(TileCoordMath.geodesicMetersWgs84(0.0, 0.0, 0.0, bad).isNaN())
        }
        assertEquals(0f, RouteGeometryMath.buildCumulativeDistancesMeters(doubleArrayOf(55.0, 86.0, 55.0, 86.0))[1], 0f)

        // TileValidation maxDim height/width rejection across VP8/VP8L/VP8X + KemerovoFmDirectory whitespace branches
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(riffChunk("VP8 ", vp8Payload(20, 10))), maxDim = 16))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(riffChunk("VP8 ", vp8Payload(10, 20))), maxDim = 16))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(20, 10), riffChunk("VP8L", vp8lPayload(20, 10))), maxDim = 16))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(10, 20), riffChunk("VP8L", vp8lPayload(10, 20))), maxDim = 16))
        assertEquals("A B", tools.hulauncher.domain.KemerovoFmDirectory.sanitizeCustomLabel("  A   B  "))
        assertEquals("X Y", tools.hulauncher.domain.KemerovoFmDirectory.sanitizeCustomLabel("X\t\u00A0Y\n"))
        assertNull(tools.hulauncher.domain.KemerovoFmDirectory.sanitizeCustomLabel("   \t\u00A0  "))

        // MapFrustumCuller triangle AABB rejection on all 4 sides (left, right, top, bottom)
        val bowtie = floatArrayOf(0f, 0f, 100f, 100f, 100f, 0f, 0f, 100f)
        assertFalse(MapFrustumCuller.tileIntersectsQuad(48f, 0f, 52f, 1f, bowtie))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(48f, 99f, 52f, 100f, bowtie))
        val dart = floatArrayOf(10f, 10f, 90f, 10f, 50f, 40f, 50f, 90f)
        assertFalse(MapFrustumCuller.tileIntersectsQuad(10f, 80f, 20f, 90f, dart))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(80f, 80f, 90f, 90f, dart))
    }

    @Test
    fun extraGeoMathNonConvexAndDayNightSignalBranches() {
        val dart = floatArrayOf(0f, 0f, 100f, 0f, 50f, 30f, 50f, 100f)
        val dartRev = floatArrayOf(50f, 100f, 50f, 30f, 100f, 0f, 0f, 0f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 5f, 55f, 15f, dart))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 5f, 55f, 15f, dartRev))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(80f, 80f, 95f, 95f, dart))
        assertFalse(MapFrustumCuller.tileIntersectsQuad(80f, 80f, 95f, 95f, dartRev))
        // Bowtie crossing on edge pair (1-2 vs 3-0) exercising d1230 branch
        val bowtieAlt = floatArrayOf(0f, 0f, 0f, 100f, 100f, 0f, 100f, 100f)
        assertFalse(MapFrustumCuller.tileIntersectsQuad(40f, 0f, 60f, 10f, bowtieAlt))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(5f, 45f, 15f, 55f, bowtieAlt))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(85f, 45f, 95f, 55f, bowtieAlt))
        // DayNightController parseCanLightSignal extra string tokens
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "true"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "false"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "true"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "false"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "on"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "off"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "1"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "0"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "2"))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "-1"))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "bogus"))
        // Double finite & geodesic edge cases
        val hugeConvex = floatArrayOf(0f, 0f, 1e20f, 0f, 1e20f, 1e20f, 0f, 1e20f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, 10f, hugeConvex))
        assertTrue(TileCoordMath.geodesicMetersWgs84(Double.NaN, 0.0, 55.0, 86.0).isNaN())
        assertTrue(TileCoordMath.geodesicMetersWgs84(55.0, Double.POSITIVE_INFINITY, 55.0, 86.0).isNaN())
        assertTrue(TileCoordMath.geodesicMetersWgs84(55.0, 86.0, Double.NaN, 86.0).isNaN())
        assertTrue(TileCoordMath.geodesicMetersWgs84(55.0, 86.0, 55.0, Double.NEGATIVE_INFINITY).isNaN())
        assertEquals(0.0, TileCoordMath.geodesicMetersWgs84(55.0, 86.0, 55.0, 86.0), 1e-9)
        assertTrue(TileCoordMath.geodesicMetersWgs84(0.0, 0.0, 0.0, 180.0) > 19_900_000.0)
        assertTrue(TileCoordMath.haversineMeters(1e308, 0.0, -1e308, 0.0).isFinite())
        assertTrue(TileCoordMath.haversineMeters(0.0, 1e308, 0.0, -1e308).isFinite())
    }

    @Test
    fun boostDomainBranchCoverageAbove95() {
        // KemerovoFmDirectory SPACE_SEPARATOR (leading after control char, single, repeated), Zl, Zp, Cc, lone surrogate
        assertEquals("A B", KemerovoFmDirectory.sanitizeCustomLabel("\u0007\u2003A\u2028\u2029\u2003\u2003B"))
        assertEquals("AB", KemerovoFmDirectory.sanitizeCustomLabel("A\uD800B"))
        // EngineThermalMonitor finite value whose *10.0 overflows Double
        assertFalse(EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, null, 1e308).contains("V"))
        // WidgetMetricsEngine size <= 0
        assertTrue(WidgetMetricsEngine.decodeList("ENGINE_RPM", 0, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries).isEmpty())
        // DriveLockGuard negative & zero engageSpeedKmh fallback
        val negDlg = DriveLockGuard(-5f, 2f)
        assertTrue(negDlg.onSpeedSample(10f, hasFix = true, enabled = true))
        assertFalse(DriveLockGuard(0f, 0f).onSpeedSample(9f, hasFix = true, enabled = true))
        // SavedPlacesCatalog surrogate at id truncation boundary
        val surrId = "a".repeat(23) + "\uD83D\uDE97"
        val cleaned = SavedPlacesCatalog.sanitizeList(listOf(SavedPlace(surrId, "Дом", 55.35, 86.08)))
        assertEquals(1, cleaned.size)
        // PersistedTripState negative & non-finite sanitize branches
        val badPersist = PersistedTripState.sanitize(PersistedTripState(-5.0, -10L, -2L, -1.0, -99L))
        assertTrue(badPersist.isEmpty)
        val nanPersist = PersistedTripState.sanitize(PersistedTripState(Double.NaN, 5L, 10L, Double.POSITIVE_INFINITY, 0L))
        assertEquals(0.0, nanPersist.distanceKm, 0.0)
        assertEquals(10L, nanPersist.elapsedMs)
        assertEquals(0.0, nanPersist.maxSpeedKmh, 0.0)
        // Elm327Protocol J1850 PWM short/mismatch/KWP C-header + timeout on removed optional PID
        assertNull(Elm327Protocol.parseCoolantTempC("41 6B"))
        assertFalse(Elm327Protocol.isTransientOptionalError("42 6B 10 7F 01 21"))
        assertFalse(Elm327Protocol.isTransientOptionalError("41 6C 10 7F 01 21"))
        assertFalse(Elm327Protocol.isTransientOptionalError("416C107F0121"))
        assertNull(Elm327Protocol.parseCoolantTempC("416B104105"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("C3 F1 11 41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("C3F11141057B"))
        assertNull(Elm327Protocol.parseCoolantTempC("C4 F1 11 41 05 7B"))
        val smTo = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        for (cmd in Elm327Protocol.INIT_COMMANDS) { smTo.nextRequest(); smTo.onIncomingAscii("OK\r>") }
        smTo.nextRequest(); smTo.onIncomingAscii("14.1V\r>")
        smTo.nextRequest(); smTo.onIncomingAscii("41 05 7B\r>")
        smTo.nextRequest(); smTo.onIncomingAscii("14.1V\r>")
        smTo.nextRequest(); smTo.onIncomingAscii("41 05 7B\r>")
        assertEquals("010C", smTo.nextRequest().command)
        smTo.setDemandedPids(emptySet())
        val toOut = smTo.onCommandTimeout("010C")
        assertNotNull(toOut)
        assertTrue(toOut!!.clearedPids.isEmpty())
        // TileValidation VP8L maxDim width/height + VP8X animated/static chunk combinations
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(riffChunk("VP8L", vp8lPayload(20, 10))), maxDim = 16))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(riffChunk("VP8L", vp8lPayload(10, 20))), maxDim = 16))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 16, flags = 0x00), riffChunk("VP8L", vp8lPayload(16, 16)), riffChunk("VP8L", vp8lPayload(16, 16)))))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 16, flags = 0x00), riffChunk("ANIM", ByteArray(6)))))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 16, flags = 0x02), riffChunk("ANIM", ByteArray(6)))))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 16, flags = 0x02), riffChunk("ANIM", ByteArray(6)), riffChunk("ANIM", ByteArray(6)))))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 16, flags = 0x02), riffChunk("ANIM", ByteArray(5)))))
        // YandexNavParser uppercase units, mixed script distance miss, extraLines without icon
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "100 км/ч", ""))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "15 kм", ""))
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "1.5 КМ • Прямо", "") is NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("com.google.android.apps.maps", "2.5 KM • Turn right", "") is NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "500 М • Налево", "", "14:30 • 20 МИН") is NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("com.google.android.apps.maps", "500 M • Straight", "", "1 H 5 MIN") is NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "200 м • Прямо", "1 Ч 5 МИН", "") is NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "200 м • Прямо", "1 Д 2 Ч", "") is NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("com.google.android.apps.maps", "200 m • Straight", "1 D 2 H", "") is NavParseResult.Maneuver)
        val extNoIcon = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Направо", "пр. Советский", null, listOf("300 м улица")) as NavParseResult.Maneuver
        assertEquals("300 м", extNoIcon.instruction.remainingDistance)
        // YandexLinkParser short-link percent-encoding / port / tail variants
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a%2"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a%20b"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a%7Fb"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a%5Cb"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a?q=%0A"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a/."))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a%2eb"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/a%2fb"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc:8443/abc"))
        assertNotNull(YandexLinkParser.parseSharedText("https://ya.cc:443/abc_1.2~-"))
        assertNotNull(YandexLinkParser.parseSharedText("https://yandex.ru/-/CC123"))
        assertNull(YandexLinkParser.parseSharedText("https://yandex.ru/-/"))
        assertNull(YandexLinkParser.parseSharedText("https://yandex.ru/maps/-/"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://maps.yandex.ru/?ll=86.08,55.35"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://show_point_on_map?lat=55.35&lon=86.08&desc=Spot"))
        // MapFrustumCuller rotated bowties + non-crossing s/u outside [0,1] on d0123 and d1230
        val bowRot1 = floatArrayOf(0f, 100f, 100f, 0f, 100f, 100f, 0f, 0f)
        val bowRot2 = floatArrayOf(100f, 0f, 100f, 100f, 0f, 0f, 0f, 100f)
        val bowRot3 = floatArrayOf(100f, 100f, 0f, 0f, 0f, 100f, 100f, 0f)
        for (q in listOf(bowRot1, bowRot2, bowRot3)) {
            assertFalse(MapFrustumCuller.tileIntersectsQuad(45f, 0f, 55f, 5f, q))
            assertTrue(MapFrustumCuller.tileIntersectsQuad(5f, 45f, 15f, 55f, q))
        }
        // Skewed bowties where line extensions intersect with s < 0 or u > 1 before second pair succeeds
        val skew1 = floatArrayOf(0f, 0f, 20f, 100f, 100f, 10f, 80f, 90f)
        val skew2 = floatArrayOf(80f, 90f, 100f, 10f, 20f, 100f, 0f, 0f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 45f, 55f, 55f, skew1))
        assertTrue(MapFrustumCuller.tileIntersectsQuad(45f, 45f, 55f, 55f, skew2))
    }
}
