package tools.hulauncher.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.MilStatus
import tools.hulauncher.domain.ObdPid
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.random.Random

class Elm327ProtocolPropertyFuzzTest {

    @Test
    fun illegalIsoTpSingleFramePciAndTruncatedFramesAreRejectedInSpacedAndCompactForms() {
        // ISO-TP Single Frame PCI must be 0x01..0x07; 0x08..0x0F are illegal even with 12+ trailing bytes
        for (pci in 0x08..0x0F) {
            val pciHex = "%02X".format(pci)
            val tail = "00 00 00 00 00 00 00 00 00 00"
            val tailCompact = tail.replace(" ", "")

            // 11-bit CAN
            assertNull("11-bit CAN spaced PCI $pciHex", Elm327Protocol.parseCoolantTempC("7E8 $pciHex 41 05 7B $tail"))
            assertNull("11-bit CAN compact PCI $pciHex", Elm327Protocol.parseCoolantTempC("7E8${pciHex}41057B$tailCompact"))

            // 29-bit CAN (both 8-char and 4-byte spaced)
            assertNull("29-bit CAN 8-char PCI $pciHex", Elm327Protocol.parseCoolantTempC("18DAF110 $pciHex 41 05 7B $tail"))
            assertNull("29-bit CAN 4-byte PCI $pciHex", Elm327Protocol.parseCoolantTempC("18 DA F1 10 $pciHex 41 05 7B $tail"))
            assertNull("29-bit CAN compact PCI $pciHex", Elm327Protocol.parseCoolantTempC("18DAF110${pciHex}41057B$tailCompact"))
        }

        // Truncated declaredLen > availBytes across 11-bit CAN, 29-bit CAN, and KWP4
        // 41 05 7B = 3 bytes, declaring 4 must fail
        assertNull(Elm327Protocol.parseCoolantTempC("7E8 04 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E80441057B"))
        assertNull(Elm327Protocol.parseCoolantTempC("18DAF110 04 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("18 DA F1 10 04 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("18DAF1100441057B"))
        assertNull(Elm327Protocol.parseCoolantTempC("80 F1 11 04 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("80F1110441057B"))
        assertNull(Elm327Protocol.parseCoolantTempC("C0 F1 11 04 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("C0F1110441057B"))

        // Valid exact-length 3-byte frames still parse (0x7B - 40 = 83C)
        assertEquals(83, Elm327Protocol.parseCoolantTempC("7E8 03 41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("18 DA F1 10 03 41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("80 F1 11 03 41 05 7B"))
    }

    @Test
    fun kwp3ByteHeaderExhaustive256SweepRejectsMode03AndLengthOverruns() {
        // Explicit Mode 03 DTC false-positive & KWP length overrun checks
        assertNull("Mode 03 DTC must not parse as KWP3", Elm327Protocol.parseCoolantTempC("43 F1 11 41 05 BE 00"))
        assertNull("Mode 03 compact must not parse", Elm327Protocol.parseCoolantTempC("43F1114105BE00"))
        // C4 => len=4, but only 3 data bytes (41 05 7B) -> overrun rejected
        assertNull("KWP3 C4 overrun spaced", Elm327Protocol.parseCoolantTempC("C4 F1 11 41 05 7B"))
        assertNull("KWP3 C4 overrun compact", Elm327Protocol.parseCoolantTempC("C4F11141057B"))

        // Exhaustive b0 in 0x00..0xFF with availBytes = 4 (41 05 7B AA => 3 data + 1 checksum)
        for (b0 in 0x00..0xFF) {
            val hex = "%02X".format(b0)
            val spaced = "$hex F1 11 41 05 7B AA"
            val compact = "${hex}F11141057BAA"
            // Note: b0 == 0x41 matches bare service 41 only if next byte is 05 (here F1 != 05), so bare won't match.
            // b0 == 0x80 / 0xC0 could only match KWP4 if byte3 ('41'=65) <= availBytes-1 (3), which is false.
            val lenField = b0 and 0x3F
            val expectedValid =
                (b0 == 0x48 || b0 == 0x68) ||
                    ((b0 in 0x81..0xBF || b0 in 0xC1..0xFF) && lenField in 3..4)

            val resSpaced = Elm327Protocol.parseCoolantTempC(spaced)
            val resCompact = Elm327Protocol.parseCoolantTempC(compact)
            assertEquals("KWP3 spaced vs compact mismatch for b0=0x$hex", resSpaced, resCompact)
            if (expectedValid) {
                assertEquals("Expected valid KWP3 for b0=0x$hex", 83, resSpaced)
            } else {
                assertNull("Expected rejected KWP3 for b0=0x$hex", resSpaced)
            }
        }
    }

    @Test
    fun differentialAll11Mode01PidsAcross7WireHeadersMatchIndependentFormulas() {
        fun buildHeaders(pid: String, dataTokens: List<String>): List<Pair<String, String>> {
            val dataSpaced = dataTokens.joinToString(" ")
            val dataCompact = dataTokens.joinToString("")
            val len = 2 + dataTokens.size
            val lenHex = "%02X".format(len)
            val kwp3B0 = "%02X".format(0x80 or len)
            return listOf(
                "41 $pid $dataSpaced" to "41$pid$dataCompact",
                "01$pid 41 $pid $dataSpaced" to "01${pid}41$pid$dataCompact",
                "7E8 $lenHex 41 $pid $dataSpaced" to "7E8${lenHex}41$pid$dataCompact",
                "18DAF110 $lenHex 41 $pid $dataSpaced" to "18DAF110${lenHex}41$pid$dataCompact",
                "18 DA F1 10 $lenHex 41 $pid $dataSpaced" to "18DAF110${lenHex}41$pid$dataCompact",
                "$kwp3B0 F1 11 41 $pid $dataSpaced 55" to "${kwp3B0}F11141$pid${dataCompact}55",
                "80 F1 11 $lenHex 41 $pid $dataSpaced 55" to "80F111${lenHex}41$pid${dataCompact}55"
            )
        }

        // All 256 single-byte payloads across all 8 single-byte Mode 01 PIDs x 7 headers
        for (a in 0..255) {
            val aHex = "%02X".format(a)
            val expTemp = (a - 40).takeIf { it in -40..150 }
            val expPct = (a * 100.0 / 255.0).roundToInt().coerceIn(0, 100)
            val expTiming = (a / 2.0) - 64.0
            val expStft = round(((a - 128) * 100.0 / 128.0) * 10.0) / 10.0

            for ((sp, cp) in buildHeaders("05", listOf(aHex))) {
                assertEquals(expTemp, Elm327Protocol.parseCoolantTempC(sp))
                assertEquals(expTemp, Elm327Protocol.parseCoolantTempC(cp))
            }
            for ((sp, cp) in buildHeaders("0F", listOf(aHex))) {
                assertEquals(expTemp, Elm327Protocol.parseIntakeTempC(sp))
                assertEquals(expTemp, Elm327Protocol.parseIntakeTempC(cp))
            }
            for ((sp, cp) in buildHeaders("0D", listOf(aHex))) {
                assertEquals(a, Elm327Protocol.parseVehicleSpeedKmh(sp))
                assertEquals(a, Elm327Protocol.parseVehicleSpeedKmh(cp))
            }
            for ((sp, cp) in buildHeaders("04", listOf(aHex))) {
                assertEquals(expPct, Elm327Protocol.parseEngineLoadPct(sp))
                assertEquals(expPct, Elm327Protocol.parseEngineLoadPct(cp))
            }
            for ((sp, cp) in buildHeaders("11", listOf(aHex))) {
                assertEquals(expPct, Elm327Protocol.parseThrottlePosPct(sp))
                assertEquals(expPct, Elm327Protocol.parseThrottlePosPct(cp))
            }
            for ((sp, cp) in buildHeaders("0B", listOf(aHex))) {
                assertEquals(a, Elm327Protocol.parseIntakeMapKpa(sp))
                assertEquals(a, Elm327Protocol.parseIntakeMapKpa(cp))
            }
            for ((sp, cp) in buildHeaders("0E", listOf(aHex))) {
                assertEquals(expTiming, Elm327Protocol.parseTimingAdvanceDeg(sp)!!, 0.0)
                assertEquals(expTiming, Elm327Protocol.parseTimingAdvanceDeg(cp)!!, 0.0)
            }
            for ((sp, cp) in buildHeaders("06", listOf(aHex))) {
                assertEquals(expStft, Elm327Protocol.parseShortFuelTrimPct(sp)!!, 0.0)
                assertEquals(expStft, Elm327Protocol.parseShortFuelTrimPct(cp)!!, 0.0)
            }
        }

        // Sampled 16-bit (RPM 0C, DistSinceDtc 31) and 4-byte MIL (01) payloads across all 7 headers
        val rng = Random(0xE132_0001L)
        for (i in 0 until 64) {
            val a = rng.nextInt(256)
            val b = rng.nextInt(256)
            val c = rng.nextInt(256)
            val d = rng.nextInt(256)
            val aH = "%02X".format(a); val bH = "%02X".format(b)
            val cH = "%02X".format(c); val dH = "%02X".format(d)
            val word = (a shl 8) or b

            for ((sp, cp) in buildHeaders("0C", listOf(aH, bH))) {
                assertEquals(word / 4, Elm327Protocol.parseEngineRpm(sp))
                assertEquals(word / 4, Elm327Protocol.parseEngineRpm(cp))
            }
            for ((sp, cp) in buildHeaders("31", listOf(aH, bH))) {
                assertEquals(word, Elm327Protocol.parseDistSinceDtcKm(sp))
                assertEquals(word, Elm327Protocol.parseDistSinceDtcKm(cp))
            }
            val expMil = MilStatus(milOn = (a and 0x80) != 0, dtcCount = a and 0x7F)
            for ((sp, cp) in buildHeaders("01", listOf(aH, bH, cH, dH))) {
                assertEquals(expMil, Elm327Protocol.parseMilStatus(sp))
                assertEquals(expMil, Elm327Protocol.parseMilStatus(cp))
            }
        }
    }

    @Test
    fun bleChunkSplitting1To17BytesMatchesWholeFrameOutcomeAcross100SeededFrames() {
        val rng = Random(0xE132_0002L)
        val pidResponses = listOf(
            "ATRV" to "14.2V\r\r>",
            "0105" to "83 F1 11 41 05 82 5A\r\r>",
            "010C" to "7E8 04 41 0C 0C 80\r\r>",
            "010D" to "18 DA F1 10 03 41 0D 42\r\r>",
            "0104" to "41 04 80\r\r>",
            "0111" to "41 11 33\r\r>",
            "010B" to "41 0B 65\r\r>",
            "010E" to "41 0E A0\r\r>",
            "0106" to "41 06 88\r\r>",
            "010F" to "41 0F 3C\r\r>",
            "0101" to "41 01 82 07 65 00\r\r>",
            "0131" to "41 31 01 F4\r\r>"
        )

        fun initReadyMachine(): Elm327SessionMachine {
            val m = Elm327SessionMachine(ObdPid.entries.toSet())
            repeat(Elm327Protocol.INIT_COMMANDS.size) {
                m.nextRequest()
                val ev = m.onIncomingBytes("OK\r>".toByteArray(Charsets.US_ASCII))
                assertTrue(ev is Elm327SessionMachine.IncomingEvent.Completed)
            }
            return m
        }

        val wholeMachine = initReadyMachine()
        val chunkedMachine = initReadyMachine()
        val seenCommands = HashSet<String>()

        for (trial in 0 until 100) {
            val reqW = wholeMachine.nextRequest()
            val reqC = chunkedMachine.nextRequest()
            assertEquals(reqW, reqC)
            seenCommands.add(reqW.command)

            val respStr = pidResponses.firstOrNull { it.first == reqW.command }?.second ?: "NO DATA\r>"
            val bytes = respStr.toByteArray(Charsets.US_ASCII)

            val wholeEv = wholeMachine.onIncomingBytes(bytes)
            assertTrue("Trial $trial whole frame must complete", wholeEv is Elm327SessionMachine.IncomingEvent.Completed)

            var pos = 0
            var chunkedEv: Elm327SessionMachine.IncomingEvent? = null
            while (pos < bytes.size) {
                val sz = 1 + rng.nextInt(17)
                val end = minOf(bytes.size, pos + sz)
                val ev = chunkedMachine.onIncomingBytes(bytes.copyOfRange(pos, end))
                if (ev is Elm327SessionMachine.IncomingEvent.Completed) {
                    chunkedEv = ev
                }
                pos = end
            }
            assertNotNull("Trial $trial chunked frame must complete", chunkedEv)
            assertEquals(
                "Trial $trial whole vs chunked FrameOutcome mismatch for ${reqW.command}",
                (wholeEv as Elm327SessionMachine.IncomingEvent.Completed).outcome,
                (chunkedEv as Elm327SessionMachine.IncomingEvent.Completed).outcome
            )
        }
        val expectedCmds = pidResponses.map { it.first }.toSet()
        assertTrue(
            "BLE chunk fuzz must traverse all 12 ATRV + Mode-01 commands (missing: ${expectedCmds - seenCommands})",
            seenCommands.containsAll(expectedCmds)
        )
    }

    @Test
    fun sessionMachine_1000StepAdversarialFuzzMaintainsAllSafetyInvariants() {
        val rng = Random(0xE132_0003L)
        val machine = Elm327SessionMachine(ObdPid.DEFAULT_DEMANDED)
        val allPids = ObdPid.entries

        var completedCount = 0
        var cmdsSinceAtrv = 0
        var seenFirstAtrv = false
        for (step in 0 until 1_000) {
            if (step % 19 == 0) {
                val nextSet = allPids.filter { rng.nextBoolean() }.toSet()
                val forceReset = allPids.filter { rng.nextInt(5) == 0 }.toSet()
                val removed = machine.setDemandedPids(nextSet, forceReset)
                assertFalse("COOLANT_TEMP must never be removed", ObdPid.COOLANT_TEMP in removed)
            }
            if (step % 173 == 0) {
                machine.reset()
                cmdsSinceAtrv = 0
                seenFirstAtrv = false
            }

            val req = machine.nextRequest()
            assertTrue("Step $step timeout must be positive", req.timeoutMs > 0L)
            if (machine.isInitialized) {
                if (req.command == "ATRV") {
                    if (seenFirstAtrv) {
                        assertTrue("Cycle size must stay <= 6 (was $cmdsSinceAtrv)", cmdsSinceAtrv <= 6)
                    }
                    seenFirstAtrv = true
                    cmdsSinceAtrv = 1
                } else if (seenFirstAtrv) {
                    cmdsSinceAtrv++
                    assertTrue("In-flight cycle size must stay <= 6 (was $cmdsSinceAtrv)", cmdsSinceAtrv <= 6)
                }
            }

            when (rng.nextInt(10)) {
                0 -> {
                    val tOut = machine.onCommandTimeout(req.command)
                    assertNotNull("Step $step timeout outcome should be non-null for active cmd", tOut)
                    tOut!!
                    assertTrue("Step $step timeout delay > 0", tOut.nextDelayMs > 0L)
                    assertFalse("COOLANT_TEMP must never be unsupported", ObdPid.COOLANT_TEMP in tOut.unsupportedPids)
                }
                1 -> {
                    val ev = machine.onIncomingBytes("SEARCHING...".toByteArray(Charsets.US_ASCII))
                    if (ev is Elm327SessionMachine.IncomingEvent.ExtendTimeout) {
                        assertTrue(ev.timeoutMs >= req.timeoutMs)
                    }
                    val fin = machine.onIncomingBytes("\rNO DATA\r>".toByteArray(Charsets.US_ASCII))
                    if (fin is Elm327SessionMachine.IncomingEvent.Completed) {
                        assertOutcomeInvariants(step, fin.outcome)
                        completedCount++
                    }
                }
                2 -> {
                    val err = listOf("BUS BUSY\r>", "7F 01 21\r>", "7F 01 12\r>", "UNABLE TO CONNECT\r>", "?\r>")[rng.nextInt(5)]
                    val ev = machine.onIncomingBytes(err.toByteArray(Charsets.US_ASCII))
                    if (ev is Elm327SessionMachine.IncomingEvent.Completed) {
                        assertOutcomeInvariants(step, ev.outcome)
                        completedCount++
                    }
                }
                else -> {
                    val reply = when (req.command) {
                        "ATZ" -> "ELM327 v1.5\r>"
                        "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0" -> "OK\r>"
                        "ATRV" -> "${11 + rng.nextInt(5)}.${rng.nextInt(10)}V\r>"
                        "0105" -> "41 05 %02X\r>".format(40 + rng.nextInt(80))
                        "010C" -> "41 0C %02X %02X\r>".format(rng.nextInt(60), rng.nextInt(256))
                        "0101" -> "41 01 %02X 07 65 00\r>".format(rng.nextInt(256))
                        "0131" -> "41 31 %02X %02X\r>".format(rng.nextInt(20), rng.nextInt(256))
                        else -> if (req.command.startsWith("01") && req.command.length == 4) {
                            "41 ${req.command.substring(2)} %02X\r>".format(rng.nextInt(256))
                        } else {
                            "OK\r>"
                        }
                    }
                    val ev = machine.onIncomingBytes(reply.toByteArray(Charsets.US_ASCII))
                    assertTrue("Step $step expected Completed for ${req.command}", ev is Elm327SessionMachine.IncomingEvent.Completed)
                    assertOutcomeInvariants(step, (ev as Elm327SessionMachine.IncomingEvent.Completed).outcome)
                    completedCount++
                }
            }
        }
        assertTrue("Expected substantial completions ($completedCount)", completedCount > 500)
    }

    private fun assertOutcomeInvariants(step: Int, o: Elm327SessionMachine.FrameOutcome) {
        assertTrue("Step $step nextDelayMs > 0", o.nextDelayMs > 0L)
        assertFalse("Step $step COOLANT_TEMP never unsupported", ObdPid.COOLANT_TEMP in o.unsupportedPids)
        o.batteryVolts?.let { assertTrue("Step $step finite batteryVolts", it.isFinite()) }
        o.timingAdvanceDeg?.let { assertTrue("Step $step finite timingAdvanceDeg", it.isFinite()) }
        o.shortFuelTrimPct?.let { assertTrue("Step $step finite shortFuelTrimPct", it.isFinite()) }
    }
}
