package tools.hulauncher.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.CoolantThermalZone
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.EngineWarmupTracker
import tools.hulauncher.domain.MilStatus
import tools.hulauncher.domain.WarmupEvent
import tools.hulauncher.service.SoftChimePlayer
import tools.hulauncher.service.TelemetryHub
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Independent hard-oracle test suite for SAE J1979 / ISO 15031-5 Mode 01 PID decoding,
 * ELM327 v1.5 / KWP2000 wire framing & session state machine, and Lacetti J200 thermal/voltage
 * alert & warmup hysteresis state machines.
 */
class ObdAndThermalMonitorTest {

    private fun hex2(v: Int): String = String.format(Locale.US, "%02X", v and 0xFF)

    private fun initSession(sm: Elm327SessionMachine) {
        for ((idx, cmd) in Elm327Protocol.INIT_COMMANDS.withIndex()) {
            val req = sm.nextRequest()
            assertEquals(cmd, req.command)
            val expectedTimeout = if (cmd == "ATZ") {
                Elm327SessionMachine.ATZ_TIMEOUT_MS
            } else {
                Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS
            }
            assertEquals(expectedTimeout, req.timeoutMs)
            val ev = sm.onIncomingAscii("OK\r>") as Elm327SessionMachine.IncomingEvent.Completed
            assertEquals(idx == Elm327Protocol.INIT_COMMANDS.lastIndex, ev.outcome.initializedNow)
        }
        assertTrue(sm.isInitialized)
    }

    private fun acquireKwp2000(
        sm: Elm327SessionMachine,
        volts: String = "14.1V",
        coolantHex: String = "82"
    ) {
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("$volts\r>")
        val req = sm.nextRequest()
        assertEquals("0105", req.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, req.timeoutMs)
        val out = (sm.onIncomingAscii("41 05 $coolantHex\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNotNull(out.coolantTempC)
    }

    @Test
    fun saeJ1979ExhaustiveSingleBytePidOraclesSweepAll256ValuesAcrossWireFormats() {
        val bd2 = BigDecimal.valueOf(2L)
        val bd64 = BigDecimal.valueOf(64L)
        val bd100 = BigDecimal.valueOf(100L)
        val bd128 = BigDecimal.valueOf(128L)
        val bd255 = BigDecimal.valueOf(255L)

        for (a in 0..255) {
            val hh = hex2(a)
            val hhLower = hh.lowercase(Locale.US)

            // 1) PID 0105 — Engine Coolant Temp: SAE J1979 = A - 40 (-40..215°C), automotive sanity cap <= 150°C
            val expectedCoolant = if (a - 40 <= 150) a - 40 else null
            for (wire in listOf("41 05 $hh", "4105$hh", "41 05 $hhLower", "7E8 03 41 05 $hh", "7E8034105$hh")) {
                assertEquals("0105 mismatch for A=0x$hh wire='$wire'", expectedCoolant, Elm327Protocol.parseCoolantTempC(wire))
            }

            // 2) PID 010F — Intake Air Temp: SAE J1979 = A - 40 (-40..215°C), automotive sanity cap <= 150°C
            val expectedIat = if (a - 40 <= 150) a - 40 else null
            for (wire in listOf("41 0F $hh", "410F$hh", "41 0f $hhLower", "7E8 03 41 0F $hh", "7e803410f$hhLower")) {
                assertEquals("010F mismatch for A=0x$hh wire='$wire'", expectedIat, Elm327Protocol.parseIntakeTempC(wire))
            }

            // 3) PID 010D — Vehicle Speed: SAE J1979 = A (0..255 km/h)
            for (wire in listOf("41 0D $hh", "410D$hh", "41 0d $hhLower", "7E8 03 41 0D $hh")) {
                assertEquals("010D mismatch for A=0x$hh wire='$wire'", a, Elm327Protocol.parseVehicleSpeedKmh(wire))
            }

            // 4) PID 010B — Intake Manifold Absolute Pressure: SAE J1979 = A (0..255 kPa)
            for (wire in listOf("41 0B $hh", "410B$hh", "41 0b $hhLower", "7E8 03 41 0B $hh")) {
                assertEquals("010B mismatch for A=0x$hh wire='$wire'", a, Elm327Protocol.parseIntakeMapKpa(wire))
            }

            // 5) PID 0104 — Calculated Engine Load: exact rational BigDecimal(A * 100 / 255) rounded to nearest Int
            val expectedPct = BigDecimal.valueOf(a.toLong())
                .multiply(bd100)
                .divide(bd255, 0, RoundingMode.HALF_UP)
                .toInt()
            for (wire in listOf("41 04 $hh", "4104$hh", "7E8 03 41 04 $hh")) {
                assertEquals("0104 mismatch for A=0x$hh wire='$wire'", expectedPct, Elm327Protocol.parseEngineLoadPct(wire))
            }

            // 6) PID 0111 — Throttle Position (TPS): exact rational BigDecimal(A * 100 / 255)
            for (wire in listOf("41 11 $hh", "4111$hh", "7E8 03 41 11 $hh")) {
                assertEquals("0111 mismatch for A=0x$hh wire='$wire'", expectedPct, Elm327Protocol.parseThrottlePosPct(wire))
            }

            // 7) PID 010E — Timing Advance: exact BigDecimal(A / 2 - 64), -64.0..+63.5 deg
            val expectedTiming = BigDecimal.valueOf(a.toLong())
                .divide(bd2, 1, RoundingMode.UNNECESSARY)
                .subtract(bd64)
                .toDouble()
            for (wire in listOf("41 0E $hh", "410E$hh", "41 0e $hhLower", "7E8 03 41 0E $hh")) {
                val actualTiming = Elm327Protocol.parseTimingAdvanceDeg(wire)
                assertNotNull("010E must parse for A=0x$hh", actualTiming)
                assertEquals("010E mismatch for A=0x$hh", expectedTiming, actualTiming!!, 1e-9)
                if (a == 0x80) {
                    assertEquals("010E at 0x80 must be canonical +0.0", 0, java.lang.Double.compare(0.0, actualTiming))
                }
            }

            // 8) PID 0106 — Short Term Fuel Trim Bank 1: exact BigDecimal((A - 128) * 100 / 128), HALF_EVEN to 0.1%
            val expectedStft = BigDecimal.valueOf((a - 128).toLong())
                .multiply(bd100)
                .divide(bd128, 1, RoundingMode.HALF_EVEN)
                .toDouble()
            for (wire in listOf("41 06 $hh", "4106$hh", "7E8 03 41 06 $hh")) {
                val actualStft = Elm327Protocol.parseShortFuelTrimPct(wire)
                assertNotNull("0106 must parse for A=0x$hh", actualStft)
                assertEquals("0106 mismatch for A=0x$hh", expectedStft, actualStft!!, 1e-9)
                if (a == 0x80) {
                    assertEquals("0106 at 0x80 must be canonical +0.0", 0, java.lang.Double.compare(0.0, actualStft))
                }
            }

            // 9) PID 0101 — MIL status + DTC count: independent bit-7 / mod-128 decomposition over all 256 A bytes
            val expectedMil = MilStatus(milOn = (a ushr 7) == 1, dtcCount = a % 128)
            val bHex = hex2((a * 37 + 7) and 0xFF)
            val cHex = hex2((a * 73 + 101) and 0xFF)
            val dHex = hex2((a * 19) and 0xFF)
            for (wire in listOf("41 01 $hh $bHex $cHex $dHex", "4101$hh$bHex$cHex$dHex", "7E8 06 41 01 $hh $bHex $cHex $dHex")) {
                assertEquals("0101 mismatch for A=0x$hh wire='$wire'", expectedMil, Elm327Protocol.parseMilStatus(wire))
            }
        }

        // Exact half-even midpoint spot-checks for STFT (0x88 = +6.25% -> 6.2, 0x98 = +18.75% -> 18.8, 0x78 = -6.25% -> -6.2)
        assertEquals(6.2, Elm327Protocol.parseShortFuelTrimPct("41 06 88")!!, 1e-9)
        assertEquals(18.8, Elm327Protocol.parseShortFuelTrimPct("41 06 98")!!, 1e-9)
        assertEquals(-6.2, Elm327Protocol.parseShortFuelTrimPct("41 06 78")!!, 1e-9)
    }

    @Test
    fun saeJ1979TwoBytePidOraclesVerifyBoundariesAnd1500SeededRandomPairs() {
        val rng = Random(20261128)
        val bd4 = BigDecimal.valueOf(4L)

        val criticalWords = listOf(
            0x0000, 0x0001, 0x0003, 0x0004, 0x00FF, 0x0100,
            0x0BB8, 0x1AF8, 0x7FFF, 0x8000, 0xFFFB, 0xFFFC, 0xFFFE, 0xFFFF
        )

        // PID 010C Engine RPM: boundaries + 1,000 seeded random (A, B) pairs against BigDecimal floor((256*A + B)/4)
        val rpmWords = criticalWords + List(1_000) { rng.nextInt(0, 65_536) }
        for ((idx, word) in rpmWords.withIndex()) {
            val a = (word ushr 8) and 0xFF
            val b = word and 0xFF
            val ha = hex2(a)
            val hb = hex2(b)
            val expectedRpm = BigDecimal.valueOf((a * 256 + b).toLong())
                .divideToIntegralValue(bd4)
                .toInt()
            val wire = when (idx % 4) {
                0 -> "41 0C $ha $hb"
                1 -> "410C$ha$hb"
                2 -> "7E8 04 41 0C $ha $hb"
                else -> "7e804410c${ha.lowercase(Locale.US)}${hb.lowercase(Locale.US)}"
            }
            assertEquals("010C mismatch for word=0x$ha$hb wire='$wire'", expectedRpm, Elm327Protocol.parseEngineRpm(wire))
        }

        // PID 0131 Distance since DTC cleared: boundaries + 500 seeded random (A, B) pairs against 256*A + B
        val distWords = criticalWords + List(500) { rng.nextInt(0, 65_536) }
        for ((idx, word) in distWords.withIndex()) {
            val a = (word ushr 8) and 0xFF
            val b = word and 0xFF
            val ha = hex2(a)
            val hb = hex2(b)
            val expectedKm = a * 256 + b
            val wire = when (idx % 4) {
                0 -> "41 31 $ha $hb"
                1 -> "4131$ha$hb"
                2 -> "7E8 04 41 31 $ha $hb"
                else -> "NO DATA\r\n41 31 $ha $hb"
            }
            assertEquals("0131 mismatch for word=0x$ha$hb wire='$wire'", expectedKm, Elm327Protocol.parseDistSinceDtcKm(wire))
        }

        // Truncated 1-byte payloads must ALWAYS return null for 2-byte PIDs
        for (a in 0..255) {
            val ha = hex2(a)
            assertNull("Truncated 010C byte 0x$ha must return null", Elm327Protocol.parseEngineRpm("41 0C $ha"))
            assertNull("Truncated compact 010C byte 0x$ha must return null", Elm327Protocol.parseEngineRpm("410C$ha"))
            assertNull("Truncated 0131 byte 0x$ha must return null", Elm327Protocol.parseDistSinceDtcKm("41 31 $ha"))
            assertNull("Truncated compact 0131 byte 0x$ha must return null", Elm327Protocol.parseDistSinceDtcKm("4131$ha"))
        }
    }

    @Test
    fun atrvBatteryVoltageOracleVerifiesSpecRangesLocalePrecedenceAndBoundaryRejection() {
        // Explicit spec fixtures
        assertEquals(14.6, Elm327Protocol.parseBatteryVoltage("14.6V")!!, 1e-9)
        assertEquals(12.0, Elm327Protocol.parseBatteryVoltage("12.0V")!!, 1e-9)
        assertEquals(14.6, Elm327Protocol.parseBatteryVoltage("14,6V")!!, 1e-9)
        assertEquals(9.8, Elm327Protocol.parseBatteryVoltage("9.8V")!!, 1e-9)
        assertNull("0.0V is below valid automotive 12V range (6.0..18.5V)", Elm327Protocol.parseBatteryVoltage("0.0V"))
        assertNull("24.5V is above valid 12V passenger-car range (6.0..18.5V)", Elm327Protocol.parseBatteryVoltage("24.5V"))

        // Exhaustive 0.0V..25.0V sweep in exact 0.1V steps (both dot and comma locales)
        for (tenths in 0..250) {
            val bd = BigDecimal.valueOf(tenths.toLong(), 1)
            val expected = if (tenths in 60..185) bd.toDouble() else null
            val dotStr = "${bd.toPlainString()}V"
            val commaStr = "ATRV\r${bd.toPlainString().replace('.', ',')} v\r"
            val parsedDot = Elm327Protocol.parseBatteryVoltage(dotStr)
            val parsedComma = Elm327Protocol.parseBatteryVoltage(commaStr)
            if (expected == null) {
                assertNull("ATRV dot must reject $dotStr", parsedDot)
                assertNull("ATRV comma must reject $commaStr", parsedComma)
            } else {
                assertNotNull("ATRV dot must parse $dotStr", parsedDot)
                assertNotNull("ATRV comma must parse $commaStr", parsedComma)
                assertEquals("ATRV dot mismatch for $dotStr", expected, parsedDot!!, 1e-9)
                assertEquals("ATRV comma mismatch for $commaStr", expected, parsedComma!!, 1e-9)
            }
        }

        // ELM327 brownout banners & unit precedence
        assertEquals(14.1, Elm327Protocol.parseBatteryVoltage("ELM327 v1.5\r\n14.1V")!!, 1e-9)
        assertEquals(12.8, Elm327Protocol.parseBatteryVoltage("ATRV\rERR 2.0\r12.8V")!!, 1e-9)
        assertEquals(14.1, Elm327Protocol.parseBatteryVoltage("14.1V\r12.0")!!, 1e-9)
        assertEquals(13.8, Elm327Protocol.parseBatteryVoltage("13.8")!!, 1e-9)

        // Length cap & corrupt strings
        assertNull(Elm327Protocol.parseBatteryVoltage(""))
        assertNull(Elm327Protocol.parseBatteryVoltage("   \r\n\t  "))
        assertNull(Elm327Protocol.parseBatteryVoltage("NO DATA"))
        assertNull(Elm327Protocol.parseBatteryVoltage("UNABLE TO CONNECT"))
        assertNull(Elm327Protocol.parseBatteryVoltage(" ".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS) + "14.2V"))
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("14.2V" + " ".repeat(600))!!, 1e-9)

        // Strict boundary rejection: 3-digit out-of-range and negative voltages must NEVER substring-match valid readings
        assertNull("3-digit out-of-range '114.2V' must NOT substring-match 14.2V", Elm327Protocol.parseBatteryVoltage("114.2V"))
        assertNull("3-digit out-of-range '212.5V' must NOT substring-match 12.5V", Elm327Protocol.parseBatteryVoltage("212.5V"))
        assertNull("Negative corrupt voltage '-12.5V' must return null", Elm327Protocol.parseBatteryVoltage("-12.5V"))
        assertNull("Negative corrupt voltage '-14.6V' must return null", Elm327Protocol.parseBatteryVoltage("-14.6V"))
    }

    @Test
    fun adversarialElm327AndKwp2000WireFormatFuzzer1200SeededCases() {
        val rng = Random(20261128)

        // 1) All ELM327 error banners & ISO 14230-4 / KWP2000 negative responses must yield null for every PID parser
        val negativeFrames = listOf(
            "NO DATA",
            "UNABLE TO CONNECT",
            "STOPPED",
            "ERROR",
            "?",
            "BUS ERROR",
            "CAN ERROR",
            "SEARCHING...",
            "BUS INIT: ...OK",
            "BUS INIT: ERROR",
            "7F 01 12",
            "7F 01 11",
            "7F 01 22",
            "7F0112",
            "83 F1 11 7F 01 12 00",
            "7E8 03 7F 01 12",
            "0105\rNO DATA",
            "010C\r7F 01 12",
            "7E8 04 10 5A",      // cross-byte false match for 41 05
            "7E8 04 10 D5",      // cross-byte false match for 41 0D
            "AB123410582",       // unaligned compact non-7E header
            "41 0C 0B ZZ",       // non-hex in spaced payload
            "41 0C 0B ZZ B8"     // non-hex mid-payload in spaced mode
        )
        for (frame in negativeFrames) {
            assertNull("0105 must reject '$frame'", Elm327Protocol.parseCoolantTempC(frame))
            assertNull("010C must reject '$frame'", Elm327Protocol.parseEngineRpm(frame))
            assertNull("010D must reject '$frame'", Elm327Protocol.parseVehicleSpeedKmh(frame))
            assertNull("010F must reject '$frame'", Elm327Protocol.parseIntakeTempC(frame))
            assertNull("0104 must reject '$frame'", Elm327Protocol.parseEngineLoadPct(frame))
            assertNull("0111 must reject '$frame'", Elm327Protocol.parseThrottlePosPct(frame))
            assertNull("010B must reject '$frame'", Elm327Protocol.parseIntakeMapKpa(frame))
            assertNull("010E must reject '$frame'", Elm327Protocol.parseTimingAdvanceDeg(frame))
            assertNull("0106 must reject '$frame'", Elm327Protocol.parseShortFuelTrimPct(frame))
            assertNull("0131 must reject '$frame'", Elm327Protocol.parseDistSinceDtcKm(frame))
            assertNull("0101 must reject '$frame'", Elm327Protocol.parseMilStatus(frame))
        }

        // Strict parity check: mid-payload non-hex corruption in compact ATS0 frames must be rejected just like spaced frames
        assertNull("Corrupt compact '4105ZZ82' must not splice ZZ out into 90°C", Elm327Protocol.parseCoolantTempC("4105ZZ82"))
        assertNull("Corrupt compact '410C0BZZB8' must not splice ZZ out into 750 RPM", Elm327Protocol.parseEngineRpm("410C0BZZB8"))
        assertNull("Corrupt compact '410D!!3C' must not splice !! out into 60 km/h", Elm327Protocol.parseVehicleSpeedKmh("410D!!3C"))
        assertNull("Corrupt compact '410B@@64' must not splice @@ out into 100 kPa", Elm327Protocol.parseIntakeMapKpa("410B@@64"))

        // 2) 600 seeded valid noisy frames (echoes, SEARCHING/BUS INIT/multi-ECU prefixes, mixed case, extra CR/LF/tabs)
        val prefixes = listOf(
            "",
            "0105\r",
            "SEARCHING...\r\n",
            "BUS INIT: ...OK\r\n",
            "NO DATA\r\n",
            "7E9 03 7F 01 12\r\n",
            "\r\n  \t \r\n"
        )
        repeat(600) { i ->
            val prefix = prefixes[rng.nextInt(prefixes.size)]
            val sep = when (rng.nextInt(3)) {
                0 -> " "
                1 -> "   "
                else -> "\t"
            }
            val trailer = if (rng.nextBoolean()) "\r\r" else "\r\n"
            val tempByte = rng.nextInt(0, 0xBF) // valid -40..150°C
            val hTemp = hex2(tempByte).let { if (rng.nextBoolean()) it.lowercase(Locale.US) else it }
            val line = when (i % 5) {
                0 -> "41${sep}05${sep}$hTemp"
                1 -> "4105$hTemp"
                2 -> "7E8${sep}03${sep}41${sep}05${sep}$hTemp"
                3 -> "83${sep}F1${sep}11${sep}41${sep}05${sep}$hTemp${sep}0F" // KWP2000 ISO 14230-4 header + checksum
                else -> "7E8034105$hTemp"
            }
            val parsed = Elm327Protocol.parseCoolantTempC("$prefix$line$trailer")
            assertEquals("Noisy valid 0105 #$i failed", tempByte - 40, parsed)
        }

        // 3) 400 seeded arbitrary garbage / non-ASCII / overflow byte payloads: never throw, strictly bounded
        repeat(400) {
            val len = rng.nextInt(0, 1_024)
            val bytes = ByteArray(len) { rng.nextInt(0, 256).toByte() }
            val decoded = Elm327Protocol.decodeBoundedAsciiChunk(bytes)
            assertTrue("Decoded chunk must stay <= MAX_RX_BUFFER_CHARS", decoded.length <= Elm327Protocol.MAX_RX_BUFFER_CHARS)
            Elm327Protocol.parseCoolantTempC(decoded)
            Elm327Protocol.parseEngineRpm(decoded)
            Elm327Protocol.parseBatteryVoltage(decoded)
            Elm327Protocol.parseMilStatus(decoded)
            Elm327Protocol.parseTimingAdvanceDeg(decoded)
            Elm327Protocol.parseShortFuelTrimPct(decoded)
            Elm327Protocol.parseDistSinceDtcKm(decoded)
        }

        // 4) 200 seeded 1-byte-at-a-time streaming BLE notification reassembly + multi-frame + overflow invariants
        val rx = StringBuilder()
        repeat(200) { idx ->
            val a = rng.nextInt(0, 0xBF)
            val expected = a - 40
            val rawWire = if (idx % 3 == 0) {
                ">>>0105\r41 05 ${hex2(a)}\r>"
            } else {
                "7E8 03 41 05 ${hex2(a)}\r\n>"
            }
            var extracted: String? = null
            for (ch in rawWire) {
                val res = Elm327Protocol.appendAndExtractFrame(rx, ch.toString())
                assertTrue("rxBuffer must remain <= MAX_RX_BUFFER_CHARS", rx.length <= Elm327Protocol.MAX_RX_BUFFER_CHARS)
                if (res != null) {
                    assertNull("Expected strictly one non-blank frame per wire message", extracted)
                    extracted = res
                }
            }
            assertNotNull("Streaming frame #$idx must complete at '>'", extracted)
            assertEquals(expected, Elm327Protocol.parseCoolantTempC(extracted!!))
        }

        // Multi-frame single BLE packet & 512+ byte overflow flood
        rx.setLength(0)
        assertEquals("OK\r", Elm327Protocol.appendAndExtractFrame(rx, "OK\r>41 05 82\r>"))
        assertEquals("41 05 82\r", Elm327Protocol.appendAndExtractFrame(rx, ""))
        assertNull(Elm327Protocol.appendAndExtractFrame(rx, ""))
        assertNull(Elm327Protocol.appendAndExtractFrame(rx, ">>>"))

        val flood = StringBuilder()
        repeat(25) {
            assertNull(Elm327Protocol.appendAndExtractFrame(flood, "X".repeat(250)))
            assertTrue("Flood buffer exceeded MAX_RX_BUFFER_CHARS", flood.length <= Elm327Protocol.MAX_RX_BUFFER_CHARS)
        }
        assertNull(Elm327Protocol.parseCoolantTempC("X".repeat(250) + "41 05 7B"))
        val recovered = Elm327Protocol.appendAndExtractFrame(flood, "\r\n41 05 7B>")
        assertEquals(83, Elm327Protocol.parseCoolantTempC(recovered!!))
    }

    @Test
    fun thermalMonitorExhaustiveCoolantAndVoltageSweepVerifiesZonesAndEmergencyPriority() {
        // 1) Exhaustive coolant classification sweep -40..140°C against independent spec oracle
        assertNull(EngineThermalMonitor.classifyCoolant(null))
        for (t in -40..140) {
            val expectedZone = when {
                t < 50 -> CoolantThermalZone.COLD
                t < 98 -> CoolantThermalZone.NORMAL
                t < 103 -> CoolantThermalZone.WARM
                else -> CoolantThermalZone.OVERHEAT
            }
            assertEquals("Zone mismatch at $t°C", expectedZone, EngineThermalMonitor.classifyCoolant(t))
        }

        // 2) Exhaustive 2D coolant × voltage × engineRunning × hasLiveReadings sweep (4,800+ points)
        val coolantSamples = listOf(null, -40, 0, 49, 50, 90, 97, 102, 103, 115, 140)
        val voltSamples: List<Double?> = listOf(null, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY) +
            (60..180).map { BigDecimal.valueOf(it.toLong(), 1).toDouble() }

        for (live in listOf(false, true)) {
            for (running in listOf(false, true)) {
                for (coolant in coolantSamples) {
                    for (volts in voltSamples) {
                        val expectedAlert: EngineEmergencyAlert? = if (!live) {
                            null
                        } else if (coolant != null && coolant >= 103) {
                            EngineEmergencyAlert.OVERHEAT
                        } else if (volts != null && volts.isFinite()) {
                            when {
                                volts > 15.2 -> EngineEmergencyAlert.VOLTAGE_HIGH
                                running && volts < 12.2 -> EngineEmergencyAlert.ALTERNATOR_LOW
                                volts < 11.8 -> EngineEmergencyAlert.BATTERY_LOW
                                else -> null
                            }
                        } else {
                            null
                        }
                        val actual = EngineThermalMonitor.evaluateEmergencyAlert(
                            hasLiveReadings = live,
                            coolantTempC = coolant,
                            batteryVolts = volts,
                            engineRunning = running
                        )
                        assertEquals(
                            "Alert mismatch live=$live run=$running T=$coolant V=$volts",
                            expectedAlert,
                            actual
                        )
                        if (live) {
                            assertEquals(
                                "isAbnormalReading must agree with emergency alert presence (run=$running T=$coolant V=$volts)",
                                expectedAlert != null,
                                Elm327Protocol.isAbnormalReading(coolant, volts, running)
                            )
                        }
                    }
                }
            }
        }

        // 3) Total priority ordering & dismissal dominance across all 25 (active, dismissed) combinations
        val orderedAlerts = listOf(
            EngineEmergencyAlert.BATTERY_LOW,
            EngineEmergencyAlert.ALTERNATOR_LOW,
            EngineEmergencyAlert.VOLTAGE_HIGH,
            EngineEmergencyAlert.OVERHEAT
        )
        for (i in 0 until orderedAlerts.lastIndex) {
            assertTrue(orderedAlerts[i].priority < orderedAlerts[i + 1].priority)
        }
        val nullableAlerts: List<EngineEmergencyAlert?> = listOf(null) + orderedAlerts
        for (active in nullableAlerts) {
            for (dismissed in nullableAlerts) {
                val expectedShow = active != null && (dismissed == null || active.priority > dismissed.priority)
                assertEquals(
                    "shouldShowAlert($active, $dismissed)",
                    expectedShow,
                    EngineThermalMonitor.shouldShowAlert(active, dismissed)
                )
            }
        }

        // 4) Message formatting for all 4 alerts with valid vs missing/non-finite readings
        assertEquals("${EngineEmergencyAlert.OVERHEAT.titleRu} • 108°C", EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.OVERHEAT, 108, 14.1))
        assertEquals(EngineEmergencyAlert.OVERHEAT.titleRu, EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.OVERHEAT, null, 14.1))
        assertEquals("${EngineEmergencyAlert.VOLTAGE_HIGH.titleRu} • 15.6V", EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, 90, 15.6))
        assertEquals(EngineEmergencyAlert.VOLTAGE_HIGH.titleRu, EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, 90, Double.NaN))
        assertEquals("${EngineEmergencyAlert.ALTERNATOR_LOW.titleRu} • 11.9V", EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.ALTERNATOR_LOW, 90, 11.9))
        assertEquals(EngineEmergencyAlert.ALTERNATOR_LOW.titleRu, EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.ALTERNATOR_LOW, 90, Double.POSITIVE_INFINITY))
        assertEquals("${EngineEmergencyAlert.BATTERY_LOW.titleRu} • 11.3V", EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 40, 11.3))
        assertEquals(EngineEmergencyAlert.BATTERY_LOW.titleRu, EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 40, null))
    }

    @Test
    fun warmupTrackerExhaustiveHysteresisNoOscillationRearmAndConcurrencyStress() {
        // 1) Exhaustive warm-start suppression (50..140°C) vs cold-start arming (-40..49°C)
        for (initialTemp in -40..140) {
            val tracker = EngineWarmupTracker()
            assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)
            assertNull("First reading at $initialTemp°C must never immediately fire", tracker.onReading(true, initialTemp))
            val expectedState = if (initialTemp < 50) {
                EngineWarmupTracker.State.ARMED_COLD
            } else {
                EngineWarmupTracker.State.NOTIFIED
            }
            assertEquals("Initial state mismatch for $initialTemp°C", expectedState, tracker.state)
        }

        // 2) Full cold -> warm -> deadband oscillation (1,000 steps in 42..55°C) -> cool <=41°C re-arm -> re-fire cycle
        val tracker = EngineWarmupTracker()
        assertNull(tracker.onReading(true, -25))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        // Disconnected or null readings preserve ARMED_COLD without firing
        assertNull(tracker.onReading(false, 65))
        assertNull(tracker.onReading(true, null))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        // Ramp -24..49 never fires
        for (t in -24..49) {
            assertNull("Must not fire below 50°C (at $t°C)", tracker.onReading(true, t))
            assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)
        }

        // Exact 50°C fires one-shot WarmedUp(50)
        assertEquals(WarmupEvent.WarmedUp(50), tracker.onReading(true, 50))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)

        // 1,000 seeded random oscillations across hysteresis deadband 42..55°C MUST NEVER re-arm or double-fire
        val rng = Random(20261128)
        repeat(1_000) {
            val t = rng.nextInt(42, 56)
            assertNull("Deadband oscillation at $t°C must never fire", tracker.onReading(true, t))
            assertEquals("Deadband temp $t°C (>= 42°C) must never re-arm", EngineWarmupTracker.State.NOTIFIED, tracker.state)
        }

        // Exact re-arm boundary: 42 stays NOTIFIED, 41 re-arms ARMED_COLD, then 53 fires once
        assertNull(tracker.onReading(true, 42))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
        assertNull(tracker.onReading(true, 41))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)
        assertEquals(WarmupEvent.WarmedUp(53), tracker.onReading(true, 53))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)

        // Reset restores UNKNOWN cleanly
        tracker.reset()
        assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)

        // 3) Multi-threaded synchronized race: strictly ONE WarmedUp emission across 4 threads × 500 readings
        val raceTracker = EngineWarmupTracker()
        raceTracker.onReading(true, 20)
        val pool = Executors.newFixedThreadPool(4)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(4)
        val firedCount = AtomicInteger(0)
        val hadError = AtomicBoolean(false)
        repeat(4) {
            pool.execute {
                try {
                    startLatch.await(5, TimeUnit.SECONDS)
                    repeat(500) {
                        if (raceTracker.onReading(true, 55) != null) {
                            firedCount.incrementAndGet()
                        }
                    }
                } catch (_: Throwable) {
                    hadError.set(true)
                } finally {
                    doneLatch.countDown()
                }
            }
        }
        startLatch.countDown()
        assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertFalse(hadError.get())
        assertEquals("Warmup tracker must fire strictly once under concurrent load", 1, firedCount.get())
    }

    @Test
    fun elm327SessionMachineInitSplitBannerTimeoutsResetAndDeviceDiscoveryOracles() {
        val sm = Elm327SessionMachine()
        assertFalse(sm.isInitialized)

        // Unsolicited frames & stale timeouts ignored before any command
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("OK\r>"))
        assertNull(sm.onCommandTimeout("ATZ"))

        // Leading stray '>' during ATZ must be ignored; wrong-cmd timeout ignored; 3 init timeouts trigger reconnect
        assertEquals("ATZ", sm.nextRequest().command)
        assertNull(sm.onCommandTimeout("ATE0"))
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii(">"))
        assertTrue(sm.onIncomingBytes("ELM327 v1.5\r>".toByteArray(Charsets.US_ASCII)) is Elm327SessionMachine.IncomingEvent.Completed)
        assertEquals("ATE0", sm.nextRequest().command)
        assertFalse(sm.onCommandTimeout("ATE0")!!.needsReconnect)
        assertEquals("ATZ", sm.nextRequest().command)
        assertFalse(sm.onCommandTimeout("ATZ")!!.needsReconnect)
        assertEquals("ATZ", sm.nextRequest().command)
        assertTrue(sm.onCommandTimeout("ATZ")!!.needsReconnect)
        assertFalse(sm.isInitialized)

        // Full init + KWP2000 acquire + split-chunk "BUS " + "INIT: " & "SEAR" + "CHING..." single-shot ExtendTimeout
        initSession(sm)
        acquireKwp2000(sm)
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        val steadyCool = sm.nextRequest()
        assertEquals("0105", steadyCool.command)
        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, steadyCool.timeoutMs)
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("BUS "))
        assertEquals(
            Elm327SessionMachine.IncomingEvent.ExtendTimeout("0105", Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS),
            sm.onIncomingAscii("INIT: ")
        )
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("...\r"))
        val coolDone = sm.onIncomingAscii("41 05 78\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(80, coolDone.outcome.coolantTempC)

        val rpmReq = sm.nextRequest()
        assertEquals("010C", rpmReq.command)
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("SEAR"))
        assertEquals(
            Elm327SessionMachine.IncomingEvent.ExtendTimeout("010C", Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS),
            sm.onIncomingAscii("CHING...\r")
        )
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("..."))

        // Mid-poll reset clears KWP lock & ignores late response, re-arming 10s KWP window
        sm.reset()
        assertFalse(sm.isInitialized)
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("41 0C 0C 80\r>"))
        initSession(sm)
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, sm.nextRequest().timeoutMs)

        // OBD adapter name matching (all 8 tokens), false-positive rejection, 64-char scan cap & 32-char output cap
        val validAdapters = listOf(
            "obd-ii adapter", "elm327 mini", "vgate iCar", "vLink MC+",
            "viecar 4.0", "konnwei kw902", "Carista BLE", "veepeak obdcheck"
        )
        for (name in validAdapters) {
            assertEquals(name, Elm327Protocol.matchObdDeviceName(name))
        }
        for (unrelated in listOf(null, "", "   \t\r\n ", "Wilhelm Headset", "Helmet BT", "POCO X6 Pro 5G", "CarBT", "A".repeat(65) + "OBD")) {
            assertNull("Must reject unrelated BT device '$unrelated'", Elm327Protocol.matchObdDeviceName(unrelated))
        }
        val truncated = Elm327Protocol.matchObdDeviceName("VEEPEAK\t\n" + "X".repeat(50))
        assertEquals(32, truncated!!.length)
        assertTrue(truncated.startsWith("VEEPEAK X"))

        // Standard SIG service filter
        for (sig in listOf("00001800-", "00001801-", "0000180a-", "0000180f-")) {
            assertTrue(Elm327Protocol.isStandardBluetoothSigService("${sig}0000-1000-8000-00805f9b34fb"))
        }
        assertFalse(Elm327Protocol.isStandardBluetoothSigService("0000fff0-0000-1000-8000-00805f9b34fb"))
        assertFalse(Elm327Protocol.isStandardBluetoothSigService("0000ffe0-0000-1000-8000-00805f9b34fb"))

        // SoftChimePlayer idempotent release + TelemetryHub smart moto-hours ACC pause without catch-up jump
        val player = SoftChimePlayer()
        player.release()
        player.release()
        player.playWarmupChime()

        var running: Boolean? = null
        val hub = TelemetryHub(initialLifetimeEngineSec = 100L, engineRunningProvider = { running })
        hub.checkSignalFreshness(10_000L)
        hub.checkSignalFreshness(20_000L) // null -> counts (+10 internal, quantized <60s broadcast)
        assertEquals(110L, hub.currentLifetimeEngineSec())
        running = true
        hub.checkSignalFreshness(30_000L) // true -> counts (+10 -> crosses 120s minute boundary)
        assertEquals(120L, hub.currentLifetimeEngineSec())
        assertEquals(120L, hub.state.value.lifetimeEngineSec)
        running = false
        hub.checkSignalFreshness(40_000L)
        hub.checkSignalFreshness(55_000L) // ACC-only -> paused
        assertEquals(120L, hub.currentLifetimeEngineSec())
        running = true
        hub.checkSignalFreshness(60_000L) // resume adds only +5s, zero catch-up jump
        assertEquals(125L, hub.currentLifetimeEngineSec())
    }

    @Test
    fun structuralWireMutationFuzzer_rejectsInvalidPciKwpLengthsTrailingGarbageNulsAndNrcsAcrossAll11Pids() {
        data class PidSpec(
            val pidHex: String,
            val payloadBytes: Int,
            val validPayloadHex: List<String>,
            val parse: (String) -> Any?
        )

        val specs = listOf(
            PidSpec("05", 1, listOf("7B"), Elm327Protocol::parseCoolantTempC),
            PidSpec("0C", 2, listOf("0B", "B8"), Elm327Protocol::parseEngineRpm),
            PidSpec("0F", 1, listOf("41"), Elm327Protocol::parseIntakeTempC),
            PidSpec("01", 4, listOf("82", "07", "65", "00"), Elm327Protocol::parseMilStatus),
            PidSpec("0D", 1, listOf("3C"), Elm327Protocol::parseVehicleSpeedKmh),
            PidSpec("04", 1, listOf("80"), Elm327Protocol::parseEngineLoadPct),
            PidSpec("11", 1, listOf("33"), Elm327Protocol::parseThrottlePosPct),
            PidSpec("0B", 1, listOf("24"), Elm327Protocol::parseIntakeMapKpa),
            PidSpec("0E", 1, listOf("90"), Elm327Protocol::parseTimingAdvanceDeg),
            PidSpec("06", 1, listOf("80"), Elm327Protocol::parseShortFuelTrimPct),
            PidSpec("31", 2, listOf("04", "D2"), Elm327Protocol::parseDistSinceDtcKm)
        )

        val rng = Random(20261129)
        val invalidPcis = listOf(0x00, 0x01, 0x08, 0x10, 0x11, 0x20, 0x21, 0x30, 0x40, 0xFF)
        val badPrefixes = listOf("1:", "KWP", "BUS", "V", "ERR:", "TAG")
        val badTrailers = listOf("ZZ", "F", "G0", "BUS BUSY", "?", "NO DATA")
        val nrcs = listOf("11" to false, "12" to false, "21" to true, "22" to true, "78" to true)

        for (spec in specs) {
            val minDataBytes = 2 + spec.payloadBytes
            val spacedPayload = spec.validPayloadHex.joinToString(" ")
            val compactPayload = spec.validPayloadHex.joinToString("")
            val pciHex = hex2(minDataBytes)
            val kwp3Hex = hex2(0x80 or minDataBytes)

            // 1) Baseline valid forms across all wire framings + NUL-padded must parse non-null
            val validWires = listOf(
                "41 ${spec.pidHex} $spacedPayload",
                "41${spec.pidHex}$compactPayload",
                "7E8 $pciHex 41 ${spec.pidHex} $spacedPayload 55 55",
                "7E8${pciHex}41${spec.pidHex}${compactPayload}5555",
                "18DAF110 $pciHex 41 ${spec.pidHex} $spacedPayload",
                "18 DA F1 10 $pciHex 41 ${spec.pidHex} $spacedPayload",
                "18DAF110${pciHex}41${spec.pidHex}$compactPayload",
                "$kwp3Hex F1 11 41 ${spec.pidHex} $spacedPayload 1A",
                "${kwp3Hex}F11141${spec.pidHex}${compactPayload}1A",
                "80 F1 11 $pciHex 41 ${spec.pidHex} $spacedPayload 1A",
                "80F111${pciHex}41${spec.pidHex}${compactPayload}1A",
                "48 6B 10 41 ${spec.pidHex} $spacedPayload 11",
                "686AF141${spec.pidHex}${compactPayload}11",
                "\u000041 ${spec.pidHex} $spacedPayload\u0000",
                "\u000041${spec.pidHex}$compactPayload\u0000"
            )
            for (wire in validWires) {
                assertNotNull("Valid PID ${spec.pidHex} wire '$wire' must parse", spec.parse(wire))
            }

            // 2) Mutated invalid CAN PCI (truncated SF + ISO-TP FF/CF/FC) + AA/55 padding -> null
            val truncPciHex = hex2(minDataBytes - 1)
            val mutatedPcis = listOf(truncPciHex) + invalidPcis.map(::hex2)
            for (badPci in mutatedPcis) {
                val paddedSpaced = "$spacedPayload AA 55"
                val paddedCompact = "${compactPayload}AA55"
                for (badWire in listOf(
                    "7E8 $badPci 41 ${spec.pidHex} $paddedSpaced",
                    "7E8${badPci}41${spec.pidHex}$paddedCompact",
                    "18DAF110 $badPci 41 ${spec.pidHex} $paddedSpaced",
                    "18 DA F1 10 $badPci 41 ${spec.pidHex} $paddedSpaced",
                    "18DAF110${badPci}41${spec.pidHex}$paddedCompact"
                )) {
                    assertNull("Invalid CAN PCI $badPci for PID ${spec.pidHex} '$badWire' must fail", spec.parse(badWire))
                }
            }

            // 3) Mutated 29-bit tester IDs (target != F1) -> null
            for (testerWire in listOf(
                "18DA10F1 $pciHex 41 ${spec.pidHex} $spacedPayload",
                "18 DA 10 F1 $pciHex 41 ${spec.pidHex} $spacedPayload",
                "18DA10F1${pciHex}41${spec.pidHex}$compactPayload",
                "18DA33F1${pciHex}41${spec.pidHex}$compactPayload"
            )) {
                assertNull("29-bit tester frame '$testerWire' must fail for PID ${spec.pidHex}", spec.parse(testerWire))
            }

            // 4) Mutated truncated KWP 3-byte (81.. & C1..) & 4-byte (80/C0 len < minDataBytes) -> null
            val badKwp3Phys = hex2(0x80 or (minDataBytes - 1))
            val badKwp3Func = hex2(0xC0 or (minDataBytes - 1))
            for (badKwp in listOf(
                "$badKwp3Phys F1 11 41 ${spec.pidHex} $spacedPayload",
                "${badKwp3Phys}F11141${spec.pidHex}$compactPayload",
                "$badKwp3Func F1 11 41 ${spec.pidHex} $spacedPayload",
                "${badKwp3Func}F11141${spec.pidHex}$compactPayload",
                "80 F1 11 $truncPciHex 41 ${spec.pidHex} $spacedPayload",
                "80F111${truncPciHex}41${spec.pidHex}$compactPayload",
                "C0 F1 11 $truncPciHex 41 ${spec.pidHex} $spacedPayload",
                "C0F111${truncPciHex}41${spec.pidHex}$compactPayload"
            )) {
                assertNull("Truncated KWP '$badKwp' must fail for PID ${spec.pidHex}", spec.parse(badKwp))
            }

            // 5) Mutated spoofed 41 prefixes, trailing garbage, embedded NULs & NRCs -> null
            for (prefix in badPrefixes) {
                assertNull("Spoofed prefix '$prefix' must fail for PID ${spec.pidHex}", spec.parse("${prefix}41 ${spec.pidHex} $spacedPayload"))
            }
            for (trailer in badTrailers) {
                assertNull("Trailing '$trailer' must fail for PID ${spec.pidHex}", spec.parse("41 ${spec.pidHex} $spacedPayload $trailer"))
            }
            assertNull(spec.parse("41 ${spec.pidHex} \u0000 $spacedPayload"))
            assertNull(spec.parse("41\u0000${spec.pidHex}$compactPayload"))
            for ((nrc, expectTransient) in nrcs) {
                val nrcFrames = listOf(
                    "7F 01 $nrc",
                    "7F01$nrc",
                    "7E8 03 7F 01 $nrc",
                    "7E8037F01$nrc",
                    "83 F1 11 7F 01 $nrc 00",
                    "83F1117F01${nrc}00"
                )
                for (nf in nrcFrames) {
                    assertNull("NRC '$nf' must not parse as PID ${spec.pidHex}", spec.parse(nf))
                    assertEquals("NRC '$nf' transient classification", expectTransient, Elm327Protocol.isTransientOptionalError(nf))
                }
            }

            // 6) 30 seeded random structural mutations per PID (330 total) must never throw or bypass framing
            repeat(30) {
                val badPci = hex2(if (rng.nextBoolean()) rng.nextInt(0, minDataBytes) else rng.nextInt(8, 256))
                val randWire = when (rng.nextInt(4)) {
                    0 -> "7E8 $badPci 41 ${spec.pidHex} $spacedPayload AA"
                    1 -> "${hex2(0x80 or rng.nextInt(1, minDataBytes))} F1 11 41 ${spec.pidHex} $spacedPayload"
                    2 -> "41 ${spec.pidHex} $spacedPayload ${badTrailers[rng.nextInt(badTrailers.size)]}"
                    else -> "${badPrefixes[rng.nextInt(badPrefixes.size)]}41 ${spec.pidHex} $spacedPayload"
                }
                assertNull("Seeded mutation '$randWire' must fail for PID ${spec.pidHex}", spec.parse(randWire))
            }
        }
    }
}
