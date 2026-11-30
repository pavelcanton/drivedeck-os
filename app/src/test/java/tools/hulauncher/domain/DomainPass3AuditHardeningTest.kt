package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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

        // Bug D contract: non-finite geometry propagates NaN so MapFrustumCuller triggers its 5x5 fail-safe fallback
        val nanProj = MapFrustumCuller.projectScreenCornersToMapPlane(Float.NaN, 600f, 512f, 300f, 45f, 0f)
        assertEquals(8, nanProj.size)
        assertTrue(nanProj.any { it.isNaN() })
        val fallbackBounds = MapFrustumCuller.computeVisibleBounds(nanProj, 512f, 300f, 100.5, 100.5, 256f, 12)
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

    // --- DOM-8: TripComputer rejects accuracyMeters == 0f while preserving started=true ---
    @Test
    fun dom8_tripComputerRejectsZeroAccuracyWithoutBreakingStartedTimer() {
        val tc = TripComputer()
        val s0 = tc.onLocationFix(55.35, 86.08, speedKmh = 0.0, accuracyMeters = 0f, nowMs = 1_000L)
        assertTrue(tc.hasStarted)
        assertEquals(0.0, s0.distanceKm, 0.0)
        // Second fix with 0f accuracy must also be ignored (no stationary wander accumulation)
        val s1 = tc.onLocationFix(55.3501, 86.0801, speedKmh = 0.0, accuracyMeters = 0f, nowMs = 2_000L)
        assertEquals(0.0, s1.distanceKm, 0.0)
        assertEquals(1_000L, s1.elapsedMs)
        // Valid positive accuracy still works normally
        tc.onLocationFix(55.35, 86.08, speedKmh = 40.0, accuracyMeters = 8f, nowMs = 3_000L)
        val s3 = tc.onLocationFix(55.351, 86.08, speedKmh = 40.0, accuracyMeters = 8f, nowMs = 13_000L)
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
        // 1 valid VP8L inner chunk -> accepted
        val validAnmf = buildVp8xWithAnmf(256, 256, vp8lChunk)
        assertTrue(TileValidation.parseValidTileDimensions(validAnmf) >= 0L)
        // 0 inner image chunks (empty ANMF) -> rejected
        val emptyAnmf = buildVp8xWithAnmf(256, 256, ByteArray(0))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(emptyAnmf))
        // 2 inner VP8L chunks (with 1-byte pad after odd 13-byte chunk) -> rejected
        val twoChunks = vp8lChunk + byteArrayOf(0) + vp8lChunk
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
            5, 0, 0, 0,
            0x2F,
            (bits and 0xFF).toByte(), ((bits ushr 8) and 0xFF).toByte(),
            ((bits ushr 16) and 0xFF).toByte(), ((bits ushr 24) and 0xFF).toByte()
        )
    }

    private fun buildVp8xWithAnmf(w: Int, h: Int, innerChunks: ByteArray): ByteArray {
        val anmfPayloadLen = 16 + innerChunks.size
        val anmfPad = anmfPayloadLen and 1
        val riffSize = 4 + 18 + 8 + anmfPayloadLen + anmfPad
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
        put4(30, "ANMF"); putLe32(34, anmfPayloadLen)
        putLe24(38 + 6, w - 1); putLe24(38 + 9, h - 1)
        System.arraycopy(innerChunks, 0, out, 54, innerChunks.size)
        return out
    }
}
