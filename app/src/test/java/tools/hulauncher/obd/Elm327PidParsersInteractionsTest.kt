package tools.hulauncher.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.MilStatus

/**
 * Pure JVM interaction suite covering [Elm327Protocol] BLE discovery, ASCII frame assembly,
 * core OBD-II PIDs (ATRV, 0105, 010C, 010D, 0101), and extended SAE J1979 Mode 01 PIDs.
 */
class Elm327PidParsersInteractionsTest {

    // -------------------------------------------------------------------------
    // 1. Discovery & Framing (10 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun matchObdDeviceName_acceptsAllKnownTokensAndSanitizesControlCharsAndLength() {
        val tokens = listOf("OBD", "ELM327", "Vgate", "vLink", "Viecar", "Konnwei", "Carista", "Veepeak")
        for (token in tokens) {
            val matched = Elm327Protocol.matchObdDeviceName("  \t$token\r\nPro-BLE  ")
            assertNotNull("Expected token $token to match", matched)
            assertFalse("Control chars must be stripped for $token", matched!!.any { it.isISOControl() })
            assertTrue("Expected sanitized space-collapsed label for $token", matched.contains(token))
        }

        val longName = "OBDII_" + "A".repeat(50)
        val truncated = Elm327Protocol.matchObdDeviceName(longName)
        assertEquals(32, truncated?.length)
        assertEquals("OBDII_" + "A".repeat(26), truncated)
    }

    @Test
    fun matchObdDeviceName_rejectsNullBlankUnrelatedAndTokenBeyond64Chars() {
        assertNull(Elm327Protocol.matchObdDeviceName(null))
        assertNull(Elm327Protocol.matchObdDeviceName(""))
        assertNull(Elm327Protocol.matchObdDeviceName("   \r\n\t  "))
        assertNull(Elm327Protocol.matchObdDeviceName("Samsung Galaxy Buds"))
        assertNull(Elm327Protocol.matchObdDeviceName("YT5760B Car Audio"))

        // Token starts at index 64, strictly outside raw.take(64) scan window
        val shiftedOut = "X".repeat(64) + "ELM327"
        assertNull(Elm327Protocol.matchObdDeviceName(shiftedOut))

        // Token finishes at index 64 (inside first 64 chars) -> accepted
        val rightAtCap = "X".repeat(58) + "ELM327"
        assertNotNull(Elm327Protocol.matchObdDeviceName(rightAtCap))
    }

    @Test
    fun isStandardBluetoothSigService_identifiesCoreSigPrefixesAndExcludesObdProfiles() {
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("00001800-0000-1000-8000-00805f9b34fb"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("00001801-0000-1000-8000-00805f9b34fb"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("0000180a-0000-1000-8000-00805f9b34fb"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("0000180f-0000-1000-8000-00805f9b34fb"))

        assertFalse(Elm327Protocol.isStandardBluetoothSigService(""))
        assertFalse(Elm327Protocol.isStandardBluetoothSigService("000018f0-0000-1000-8000-00805f9b34fb"))
        assertFalse(Elm327Protocol.isStandardBluetoothSigService("0000fff0-0000-1000-8000-00805f9b34fb"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("0000180A-0000-1000-8000-00805f9b34fb"))

        for (profile in Elm327Protocol.KNOWN_BLE_PROFILES) {
            assertFalse(
                "Known BLE profile ${profile.serviceUuid} must not be filtered as standard SIG",
                Elm327Protocol.isStandardBluetoothSigService(profile.serviceUuid)
            )
        }
    }

    @Test
    fun isAbnormalReading_enforcesExactThermalAndBatteryThresholdsAccVsRunning() {
        // Coolant exact cutoff: 102 normal, 103 overheat
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 102, batteryVolts = 14.0, engineRunning = true))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 103, batteryVolts = 14.0, engineRunning = true))

        // Overcharge exact cutoff: 15.2 normal, 15.21 abnormal
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 15.2, engineRunning = true))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 15.21, engineRunning = true))

        // Low ACC exact cutoff: 11.8 normal, 11.79 abnormal
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 50, batteryVolts = 11.8, engineRunning = false))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 50, batteryVolts = 11.79, engineRunning = false))

        // Alternator low cutoff when running: 12.2 normal, 12.19 abnormal when running (normal in ACC)
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 85, batteryVolts = 12.19, engineRunning = false))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 85, batteryVolts = 12.19, engineRunning = true))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 85, batteryVolts = 12.2, engineRunning = true))
    }

    @Test
    fun isAbnormalReading_handlesNullNonFiniteVoltsAndRepeatedCallsIdempotently() {
        assertFalse(Elm327Protocol.isAbnormalReading(null, null, engineRunning = false))
        assertFalse(Elm327Protocol.isAbnormalReading(null, Double.NaN, engineRunning = true))
        assertFalse(Elm327Protocol.isAbnormalReading(90, Double.POSITIVE_INFINITY, engineRunning = true))
        assertFalse(Elm327Protocol.isAbnormalReading(90, Double.NEGATIVE_INFINITY, engineRunning = false))

        // Overheat still fires even when battery voltage is missing or non-finite
        assertTrue(Elm327Protocol.isAbnormalReading(103, Double.NaN, engineRunning = false))
        assertTrue(Elm327Protocol.isAbnormalReading(115, null, engineRunning = false))
        repeat(3) {
            assertEquals(true, Elm327Protocol.isAbnormalReading(105, 14.1, engineRunning = true))
            assertEquals(false, Elm327Protocol.isAbnormalReading(92, 14.1, engineRunning = true))
        }
    }

    @Test
    fun isSearchingChunk_detectsSearchingAndBusInitCaseInsensitivelyWithin512CharCap() {
        assertTrue(Elm327Protocol.isSearchingChunk("SEARCHING..."))
        assertTrue(Elm327Protocol.isSearchingChunk("searching"))
        assertTrue(Elm327Protocol.isSearchingChunk("BUS INIT: ...OK"))
        assertTrue(Elm327Protocol.isSearchingChunk("bus init: error"))

        assertFalse(Elm327Protocol.isSearchingChunk(""))
        assertFalse(Elm327Protocol.isSearchingChunk("   \r\n"))
        assertFalse(Elm327Protocol.isSearchingChunk("41 05 7B\r>"))

        val beyondCap = "0".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS) + "SEARCHING..."
        assertFalse(Elm327Protocol.isSearchingChunk(beyondCap))
    }

    @Test
    fun decodeBoundedAsciiChunk_preservesUpTo512BytesAndKeepsTailOnOversize() {
        assertEquals("", Elm327Protocol.decodeBoundedAsciiChunk(ByteArray(0)))

        val exact512 = "A".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS)
        assertEquals(exact512, Elm327Protocol.decodeBoundedAsciiChunk(exact512.toByteArray(Charsets.US_ASCII)))

        val oversized = ("X".repeat(120) + "41057B>").toByteArray(Charsets.US_ASCII)
        val longFlood = ByteArray(Elm327Protocol.MAX_RX_BUFFER_CHARS + 100) { 'Z'.code.toByte() }
        System.arraycopy(oversized, oversized.size - 7, longFlood, longFlood.size - 7, 7)
        val decoded = Elm327Protocol.decodeBoundedAsciiChunk(longFlood)
        assertEquals(Elm327Protocol.MAX_RX_BUFFER_CHARS, decoded.length)
        assertTrue(decoded.endsWith("41057B>"))

        // Non-ASCII bytes never throw and produce same-length string
        val binary = byteArrayOf(0x34, 0x31, 0xFF.toByte(), 0x80.toByte(), 0x3E)
        val decodedBin = Elm327Protocol.decodeBoundedAsciiChunk(binary)
        assertEquals(5, decodedBin.length)
        assertTrue(decodedBin.startsWith("41"))
        assertTrue(decodedBin.endsWith(">"))
    }

    @Test
    fun appendAndExtractFrame_reassemblesSingleByteChunksAndDrainsMultiFrameChunks() {
        val buf = StringBuilder()
        val wire = "41057B\r>"
        var extracted: String? = null
        for (ch in wire) {
            extracted = Elm327Protocol.appendAndExtractFrame(buf, ch.toString())
        }
        assertEquals("41057B\r", extracted)
        assertEquals(0, buf.length)

        // Multi-frame burst in one BLE notification
        val first = Elm327Protocol.appendAndExtractFrame(buf, "OK\r>41057B\r>14.2V\r>")
        val second = Elm327Protocol.appendAndExtractFrame(buf, "")
        val third = Elm327Protocol.appendAndExtractFrame(buf, "")
        val fourth = Elm327Protocol.appendAndExtractFrame(buf, "")
        assertEquals("OK\r", first)
        assertEquals("41057B\r", second)
        assertEquals("14.2V\r", third)
        assertNull(fourth)
        assertEquals(0, buf.length)
    }

    @Test
    fun appendAndExtractFrame_skipsBlankPromptFramesAndBoundsBufferTo512Chars() {
        val buf = StringBuilder()
        val frame = Elm327Protocol.appendAndExtractFrame(buf, ">>>  \r\n >41 05 7B>")
        assertEquals("41 05 7B", frame)
        assertEquals(0, buf.length)

        // Flood > 512 chars keeps trailing 512 chars and still yields the valid tail frame
        val flood = "N".repeat(900) + ">410582>"
        val f1 = Elm327Protocol.appendAndExtractFrame(buf, flood)
        val f2 = Elm327Protocol.appendAndExtractFrame(buf, "")
        assertNotNull(f1)
        assertTrue(f1!!.length <= Elm327Protocol.MAX_RX_BUFFER_CHARS)
        assertEquals("410582", f2)

        // Pre-filled buffer at exact cap slides tail to remain bounded at MAX_RX_BUFFER_CHARS (BUG-058)
        buf.setLength(0)
        buf.append("Q".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS))
        val slid = Elm327Protocol.appendAndExtractFrame(buf, "14.1V>")!!
        assertTrue(slid.length <= Elm327Protocol.MAX_RX_BUFFER_CHARS)
        assertTrue(slid.endsWith("14.1V"))
    }

    @Test
    fun appendAndExtractFrame_preservesPartialFrameAcrossIdleDrainsUntilPromptArrives() {
        val buf = StringBuilder()
        assertNull(Elm327Protocol.appendAndExtractFrame(buf, "SEARCHING..."))
        assertNull(Elm327Protocol.appendAndExtractFrame(buf, ""))
        assertNull(Elm327Protocol.appendAndExtractFrame(buf, "\r\n41 05 "))
        assertEquals("SEARCHING...\r\n41 05 7B\r", Elm327Protocol.appendAndExtractFrame(buf, "7B\r>"))
        assertNull(Elm327Protocol.appendAndExtractFrame(buf, ""))
    }

    // -------------------------------------------------------------------------
    // 2. Core PIDs: ATRV, 0105, 010C, 010D, 0101 (10 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun parseBatteryVoltage_parsesDotCommaUnitAndPrefersSuffixedReading() {
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("14.2V")!!, 1e-6)
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("14,2 V")!!, 1e-6)
        assertEquals(12.6, Elm327Protocol.parseBatteryVoltage("ATRV\r12.6\r")!!, 1e-6)
        assertEquals(14.1, Elm327Protocol.parseBatteryVoltage("ELM327 v1.5\r\n14.1v")!!, 1e-6)
        // Explicit V suffix takes priority over plain decimal appearing later
        assertEquals(13.9, Elm327Protocol.parseBatteryVoltage("13.9V 12.1")!!, 1e-6)
        // Multiple suffixed voltages -> latest suffixed reading wins
        assertEquals(14.4, Elm327Protocol.parseBatteryVoltage("12.0V\r\n14.4V")!!, 1e-6)
    }

    @Test
    fun parseBatteryVoltage_enforcesExactRangeAndRejectsCorruptOrThreeDigitTokens() {
        assertEquals(6.0, Elm327Protocol.parseBatteryVoltage("6.0V")!!, 1e-6)
        assertEquals(18.5, Elm327Protocol.parseBatteryVoltage("18.5V")!!, 1e-6)

        assertNull(Elm327Protocol.parseBatteryVoltage("5.9V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("18.6V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("-12.4V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("+12.4V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("124.5V"))
        assertEquals(12.45, Elm327Protocol.parseBatteryVoltage("12.45V")!!, 1e-6)
        assertNull(Elm327Protocol.parseBatteryVoltage("12.456V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("NO DATA"))
        assertNull(Elm327Protocol.parseBatteryVoltage("   "))
        assertNull(Elm327Protocol.parseBatteryVoltage(" ".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS) + "14.2V"))
    }

    @Test
    fun parseCoolantTempC_parsesSpacedCompactCanHeaderAndPromptPrefixFormats() {
        assertEquals(83, Elm327Protocol.parseCoolantTempC("41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("41057B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("7E8 03 41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("7E80341057B"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("0105\r\n>41 05 82\r\n"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("410582>"))
    }

    @Test
    fun parseCoolantTempC_enforcesExactBoundsAndRejectsErrorsAndCanId741() {
        assertEquals(-40, Elm327Protocol.parseCoolantTempC("41 05 00"))
        assertEquals(150, Elm327Protocol.parseCoolantTempC("41 05 BE"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 BF")) // 151°C out of ceiling
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 FF"))

        assertNull(Elm327Protocol.parseCoolantTempC("NO DATA"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 ZZ"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 0F 7B")) // wrong PID
        assertNull(Elm327Protocol.parseCoolantTempC("741 05 7B")) // hex prefix glued to 41

        // SEARCHING line skipped while valid subsequent line parses
        assertEquals(83, Elm327Protocol.parseCoolantTempC("SEARCHING...\r\n41 05 7B"))
    }

    @Test
    fun parseEngineRpm_parsesSpacedCompactAndExactWordBoundaries() {
        assertEquals(0, Elm327Protocol.parseEngineRpm("41 0C 00 00"))
        assertEquals(750, Elm327Protocol.parseEngineRpm("41 0C 0B B8"))
        assertEquals(1726, Elm327Protocol.parseEngineRpm("410C1AF8"))
        assertEquals(3000, Elm327Protocol.parseEngineRpm("7E804410C2EE0"))
        assertEquals(16383, Elm327Protocol.parseEngineRpm("41 0C FF FF"))
    }

    @Test
    fun parseEngineRpm_rejectsTruncatedCorruptHexAndErrorFrames() {
        assertNull(Elm327Protocol.parseEngineRpm("41 0C 0B"))
        assertNull(Elm327Protocol.parseEngineRpm("410C0B"))
        assertNull(Elm327Protocol.parseEngineRpm("41 0C 0B GG"))
        assertNull(Elm327Protocol.parseEngineRpm("741 0C 0B B8"))
        assertNull(Elm327Protocol.parseEngineRpm("UNABLE TO CONNECT"))
        assertNull(Elm327Protocol.parseEngineRpm("F410C0BB8")) // odd-aligned compact without 7E prefix

        repeat(3) {
            assertEquals(850, Elm327Protocol.parseEngineRpm("41 0C 0D 48"))
        }
    }

    @Test
    fun parseVehicleSpeedKmh_parsesFullByteRangeAndCompactCanFrames() {
        assertEquals(0, Elm327Protocol.parseVehicleSpeedKmh("41 0D 00"))
        assertEquals(60, Elm327Protocol.parseVehicleSpeedKmh("41 0D 3C"))
        assertEquals(90, Elm327Protocol.parseVehicleSpeedKmh("7E803410D5A"))
        assertEquals(255, Elm327Protocol.parseVehicleSpeedKmh("410DFF"))
    }

    @Test
    fun parseVehicleSpeedKmh_rejectsErrorsMisalignedHexAndWrongPid() {
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("F410D3C"))
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("41 0D ??"))
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("STOPPED"))
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("BUS INIT: ERROR"))
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("41 05 3C"))
    }

    @Test
    fun parseMilStatus_decodesBit7FlagAndLower7BitDtcCountAcrossBoundaries() {
        assertEquals(MilStatus(milOn = false, dtcCount = 0), Elm327Protocol.parseMilStatus("41 01 00 07 65 04"))
        assertEquals(MilStatus(milOn = false, dtcCount = 1), Elm327Protocol.parseMilStatus("41 01 01 00 00 00"))
        assertEquals(MilStatus(milOn = false, dtcCount = 127), Elm327Protocol.parseMilStatus("41017F000000"))
        assertEquals(MilStatus(milOn = true, dtcCount = 0), Elm327Protocol.parseMilStatus("41 01 80 07 65 04"))
        assertEquals(MilStatus(milOn = true, dtcCount = 3), Elm327Protocol.parseMilStatus("410183076504"))
        assertEquals(MilStatus(milOn = true, dtcCount = 127), Elm327Protocol.parseMilStatus("7E8064101FF076504"))
    }

    @Test
    fun parseMilStatus_handlesSearchPrefixAndRejectsCorruptOrFloodTruncatedFrames() {
        assertEquals(
            MilStatus(milOn = true, dtcCount = 2),
            Elm327Protocol.parseMilStatus("SEARCHING...\r\n7E8 06 41 01 82 07 65 00")
        )
        assertNull(Elm327Protocol.parseMilStatus("41 01\r\n?"))
        assertNull(Elm327Protocol.parseMilStatus("41 01 G0 00 00 00"))
        val pushedPastCap = "A".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS) + "\r\n41 01 81"
        assertNull(Elm327Protocol.parseMilStatus(pushedPastCap))
        repeat(3) {
            assertEquals(MilStatus(milOn = false, dtcCount = 4), Elm327Protocol.parseMilStatus("41 01 04 00 00 00"))
        }
    }

    // -------------------------------------------------------------------------
    // 3. Extended PIDs: 010F, 0104, 0111, 010B, 010E, 0106, 0131 (10 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun parseIntakeTempC_parsesNominalAndExactBoundsAndRejectsAbove150C() {
        assertEquals(-40, Elm327Protocol.parseIntakeTempC("41 0F 00"))
        assertEquals(0, Elm327Protocol.parseIntakeTempC("41 0F 28"))
        assertEquals(25, Elm327Protocol.parseIntakeTempC("7E803410F41"))
        assertEquals(150, Elm327Protocol.parseIntakeTempC("410FBE"))
        assertNull(Elm327Protocol.parseIntakeTempC("410FBF"))
        assertNull(Elm327Protocol.parseIntakeTempC("41 0F FF"))
        assertNull(Elm327Protocol.parseIntakeTempC("41 05 41"))
    }

    @Test
    fun parseEngineLoadPct_parsesNominalRoundingAndExact0To100Bounds() {
        assertEquals(0, Elm327Protocol.parseEngineLoadPct("41 04 00"))
        assertEquals(0, Elm327Protocol.parseEngineLoadPct("41 04 01")) // 0.39 -> 0
        assertEquals(1, Elm327Protocol.parseEngineLoadPct("41 04 02")) // 0.78 -> 1
        assertEquals(50, Elm327Protocol.parseEngineLoadPct("41047F")) // 49.80 -> 50
        assertEquals(50, Elm327Protocol.parseEngineLoadPct("410480")) // 50.20 -> 50
        assertEquals(100, Elm327Protocol.parseEngineLoadPct("41 04 FF"))
        assertNull(Elm327Protocol.parseEngineLoadPct("41 04"))
    }

    @Test
    fun parseThrottlePosPct_parsesNominalRoundingAndRejectsCorruptFrames() {
        assertEquals(0, Elm327Protocol.parseThrottlePosPct("41 11 00"))
        assertEquals(20, Elm327Protocol.parseThrottlePosPct("41 11 33"))
        assertEquals(50, Elm327Protocol.parseThrottlePosPct("7E803411180"))
        assertEquals(100, Elm327Protocol.parseThrottlePosPct("4111FF"))

        assertNull(Elm327Protocol.parseThrottlePosPct("NO DATA"))
        assertNull(Elm327Protocol.parseThrottlePosPct("41 11"))
        assertNull(Elm327Protocol.parseThrottlePosPct("41 11 G0"))
    }

    @Test
    fun parseIntakeMapKpa_parsesFullByteRangeWithEchoLinesAndRejectsMisaligned() {
        assertEquals(0, Elm327Protocol.parseIntakeMapKpa("41 0B 00"))
        assertEquals(33, Elm327Protocol.parseIntakeMapKpa("010B\r\n410B21\r\n"))
        assertEquals(100, Elm327Protocol.parseIntakeMapKpa("41 0B 64"))
        assertEquals(255, Elm327Protocol.parseIntakeMapKpa("7E803410BFF"))

        assertNull(Elm327Protocol.parseIntakeMapKpa("A410B21"))
        assertNull(Elm327Protocol.parseIntakeMapKpa("41 0B"))
    }

    @Test
    fun parseTimingAdvanceDeg_parsesSignedHalfDegreeStepsAndNormalizesZero() {
        assertEquals(-64.0, Elm327Protocol.parseTimingAdvanceDeg("41 0E 00")!!, 1e-6)
        assertEquals(-0.5, Elm327Protocol.parseTimingAdvanceDeg("41 0E 7F")!!, 1e-6)
        val zero = Elm327Protocol.parseTimingAdvanceDeg("41 0E 80")!!
        assertEquals(0.0, zero, 1e-6)
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(zero))
        assertEquals(0.5, Elm327Protocol.parseTimingAdvanceDeg("410E81")!!, 1e-6)
        assertEquals(15.0, Elm327Protocol.parseTimingAdvanceDeg("7E803410E9E")!!, 1e-6)
        assertEquals(63.5, Elm327Protocol.parseTimingAdvanceDeg("41 0E FF")!!, 1e-6)
    }

    @Test
    fun parseTimingAdvanceDeg_rejectsWrongPidTruncatedAndErrorFrames() {
        assertNull(Elm327Protocol.parseTimingAdvanceDeg("41 06 80"))
        assertNull(Elm327Protocol.parseTimingAdvanceDeg("41 0E"))
        assertNull(Elm327Protocol.parseTimingAdvanceDeg("41 0E X1"))
        assertNull(Elm327Protocol.parseTimingAdvanceDeg("ERROR"))
        assertNull(Elm327Protocol.parseTimingAdvanceDeg(""))
    }

    @Test
    fun parseShortFuelTrimPct_parsesNominalSignedRoundingAndExactBounds() {
        assertEquals(-100.0, Elm327Protocol.parseShortFuelTrimPct("41 06 00")!!, 1e-6)
        assertEquals(-0.8, Elm327Protocol.parseShortFuelTrimPct("41 06 7F")!!, 1e-6)
        val zero = Elm327Protocol.parseShortFuelTrimPct("41 06 80")!!
        assertEquals(0.0, zero, 1e-6)
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(zero))
        assertEquals(0.8, Elm327Protocol.parseShortFuelTrimPct("410681")!!, 1e-6)
        assertEquals(99.2, Elm327Protocol.parseShortFuelTrimPct("41 06 FF")!!, 1e-6)
    }

    @Test
    fun parseShortFuelTrimPct_handlesCanPrefixSearchLinesAndCorruptFrames() {
        // 0x88 = 136 -> (8 * 100 / 128) = 6.25 -> kotlin.math.round(62.5) banker's rounding = 62.0 -> 6.2
        assertEquals(6.2, Elm327Protocol.parseShortFuelTrimPct("SEARCHING...\r\n7E803410688")!!, 1e-6)
        assertNull(Elm327Protocol.parseShortFuelTrimPct("41 06"))
        assertNull(Elm327Protocol.parseShortFuelTrimPct("741 06 80"))
        assertNull(Elm327Protocol.parseShortFuelTrimPct("?"))
    }

    @Test
    fun parseDistSinceDtcKm_parsesFull16BitWordAndRejectsTruncatedOrInvalidHex() {
        assertEquals(0, Elm327Protocol.parseDistSinceDtcKm("41 31 00 00"))
        assertEquals(256, Elm327Protocol.parseDistSinceDtcKm("7E80441310100"))
        assertEquals(1234, Elm327Protocol.parseDistSinceDtcKm("41 31 04 D2"))
        assertEquals(65535, Elm327Protocol.parseDistSinceDtcKm("4131FFFF"))

        assertNull(Elm327Protocol.parseDistSinceDtcKm("41 31 04"))
        assertNull(Elm327Protocol.parseDistSinceDtcKm("413104"))
        assertNull(Elm327Protocol.parseDistSinceDtcKm("41 31 04 ZZ"))
        assertNull(Elm327Protocol.parseDistSinceDtcKm("NO DATA"))
    }

    @Test
    fun extendedPidParsers_arePureAndIsolatedOnMultiLineDiagnosticDump() {
        val multiLineFrame = listOf(
            "41 0F 3C",
            "41 04 40",
            "41 11 20",
            "41 0B 23",
            "41 0E 94",
            "41 06 78",
            "41 31 01 F4"
        ).joinToString("\r\n")

        repeat(3) {
            assertEquals(20, Elm327Protocol.parseIntakeTempC(multiLineFrame))
            assertEquals(25, Elm327Protocol.parseEngineLoadPct(multiLineFrame))
            assertEquals(13, Elm327Protocol.parseThrottlePosPct(multiLineFrame))
            assertEquals(35, Elm327Protocol.parseIntakeMapKpa(multiLineFrame))
            assertEquals(10.0, Elm327Protocol.parseTimingAdvanceDeg(multiLineFrame)!!, 1e-6)
            assertEquals(-6.2, Elm327Protocol.parseShortFuelTrimPct(multiLineFrame)!!, 1e-6)
            assertEquals(500, Elm327Protocol.parseDistSinceDtcKm(multiLineFrame))
        }
    }

    // -------------------------------------------------------------------------
    // 4. Adversarial Structural Framing, 4-Byte 0101 & Strict ATRV Guards
    // -------------------------------------------------------------------------

    @Test
    fun extractMode01_rejectsCrossPidSpoofingMode03NegativeTesterCanOddNibbleAndInlineErrors() {
        // Delayed 0101 / 010C payload bytes containing "41 05 BE" must NEVER spoof 150°C overheat
        assertNull(Elm327Protocol.parseCoolantTempC("41 01 00 41 05 BE"))
        assertNull(Elm327Protocol.parseCoolantTempC("4101004105BE"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E8 06 41 01 00 41 05 BE"))
        assertNull(Elm327Protocol.parseCoolantTempC("86 F1 11 41 01 00 07 41 05 BE"))
        assertNull(Elm327Protocol.parseCoolantTempC("84 F1 11 41 0C 41 05 9B"))
        assertNull(Elm327Protocol.parseCoolantTempC("84F111410C41059B"))
        // Legitimate RPM parse on the same KWP2000 010C frame still works (0x4105 / 4 = 4161)
        assertEquals(4161, Elm327Protocol.parseEngineRpm("84 F1 11 41 0C 41 05 9B"))
        assertEquals(4161, Elm327Protocol.parseEngineRpm("84F111410C41059B"))

        // Cross-PID spoofing for RPM and Vehicle Speed
        assertNull(Elm327Protocol.parseEngineRpm("41 01 41 0C 0B B8"))
        assertNull(Elm327Protocol.parseEngineRpm("4101410C0BB8"))
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("41 01 41 0D 78 00"))
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("410100410D78"))

        // Mode 03 DTC & 7F negative response frames containing "41 05" bytes
        assertNull(Elm327Protocol.parseCoolantTempC("43 41 05 9B"))
        assertNull(Elm327Protocol.parseCoolantTempC("4341059B"))
        assertNull(Elm327Protocol.parseCoolantTempC("7F 41 05 9B"))
        assertNull(Elm327Protocol.parseCoolantTempC("7F41059B"))

        // Tester request CAN IDs (7E0..7E7) and non-hex ASCII nibbles (':'..'/'/'@')
        assertNull(Elm327Protocol.parseCoolantTempC("7E0 03 41 05 82"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E7 03 41 05 82"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E003410582"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E703410582"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E@ 03 41 05 82"))

        // Odd-nibble corrupt compact frames
        assertNull(Elm327Protocol.parseCoolantTempC("410582F"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E803410582F"))

        // Inline ELM327 brownout / buffer / alert status lines
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 7B BUFFER FULL"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 7B LV RESET"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 7B ACT ALERT"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 7B LP ALERT"))
    }

    @Test
    fun extractMode01_acceptsSpacedTrailingPromptCanPaddedKwp4ByteAnd29BitCanFrames() {
        // Spaced trailing '>' parity with compact
        assertEquals(90, Elm327Protocol.parseCoolantTempC("41 05 82>"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC(">41 05 7B>"))

        // CAN-padded & upper ECU CAN ID 7EF
        assertEquals(90, Elm327Protocol.parseCoolantTempC("7E80341058255555555"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("7EF 03 41 05 82 55 55 55"))

        // ISO 9141-2 & KWP2000 3-byte and 4-byte headers (spaced + compact)
        assertEquals(83, Elm327Protocol.parseCoolantTempC("48 6B 10 41 05 7B 11"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("686AF141057B11"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("83F11141057B0F"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("80 F1 11 03 41 05 7B 0F"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("80F1110341057B0F"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("C0 F1 11 03 41 05 82 10"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("C0F1110341058210"))

        // 29-bit ECU CAN headers (8-hex, spaced bytes, compact) & same-line echo
        assertEquals(83, Elm327Protocol.parseCoolantTempC("18DAF110 03 41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("18 DA F1 10 03 41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("18DAF1100341057B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("0105 41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("010541057B"))
    }

    @Test
    fun parseMilStatus_requiresAllFourMandatorySaeJ1979Bytes() {
        assertNull(Elm327Protocol.parseMilStatus("41 01 81"))
        assertNull(Elm327Protocol.parseMilStatus("410183"))
        assertNull(Elm327Protocol.parseMilStatus("41 01 82 07 65"))
        assertNull(Elm327Protocol.parseMilStatus("4101820765"))
        assertNull(Elm327Protocol.parseMilStatus("41 01 82 07 ZZ 00"))

        assertEquals(MilStatus(milOn = true, dtcCount = 2), Elm327Protocol.parseMilStatus("41 01 82 07 65 00>"))
        assertEquals(
            MilStatus(milOn = true, dtcCount = 3),
            Elm327Protocol.parseMilStatus("86 F1 11 41 01 83 07 65 04 11")
        )
    }

    @Test
    fun parseBatteryVoltage_rejectsDottedVersionsIpsNonVoltUnitsAndErrorLines() {
        assertNull(Elm327Protocol.parseBatteryVoltage("12.3.4"))
        assertNull(Elm327Protocol.parseBatteryVoltage("12.4.5"))
        assertNull(Elm327Protocol.parseBatteryVoltage("10.0.0.1"))
        assertNull(Elm327Protocol.parseBatteryVoltage("OBD v12.4.1"))
        assertNull(Elm327Protocol.parseBatteryVoltage("14,2,5V"))

        assertNull(Elm327Protocol.parseBatteryVoltage("12.4mV"))
        assertNull(Elm327Protocol.parseBatteryVoltage("12.4%"))
        assertNull(Elm327Protocol.parseBatteryVoltage("12.4C"))
        assertNull(Elm327Protocol.parseBatteryVoltage("12.4°C"))
        assertNull(Elm327Protocol.parseBatteryVoltage("12.4A"))
        assertNull(Elm327Protocol.parseBatteryVoltage("12.4Volt"))

        assertNull(Elm327Protocol.parseBatteryVoltage("ERROR 12.0"))
        assertNull(Elm327Protocol.parseBatteryVoltage("NO DATA 12.6V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("LV RESET 12.5V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("BUFFER FULL 12.8V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("? 14.1V"))

        // Multi-line frames still recover valid subsequent voltage lines
        assertEquals(14.1, Elm327Protocol.parseBatteryVoltage("12.3.4\r\n14.1V")!!, 1e-6)
        assertEquals(12.8, Elm327Protocol.parseBatteryVoltage("ATRV\rERR 2.0\r12.8V")!!, 1e-6)
        assertEquals(13.4, Elm327Protocol.parseBatteryVoltage("ERROR 12.0\r\n13.4V")!!, 1e-6)
    }

    // -------------------------------------------------------------------------
    // 5. Pass-2 Hardening: CAN PCI/29-bit, KWP Lengths, Strict 41, Multi-ECU MIL, ATRV & NUL
    // -------------------------------------------------------------------------

    @Test
    fun canIsoTpPciAnd29BitTesterId_rejectsFirstConsecutiveTruncatedSfPaddingAndTesterRequests() {
        // ISO-TP Consecutive Frame (PCI=21), First Frame (PCI=10), Flow Control (PCI=30)
        for (bad in listOf(
            "7E8 21 41 05 BE 00 00 00",
            "7E8214105BE000000",
            "18DAF110 21 41 05 BE 00 00 00",
            "18 DA F1 10 21 41 05 BE",
            "18DAF110214105BE",
            "7E8 10 41 05 BE 01 02 03",
            "7E8104105BE010203",
            "7E8 30 41 05 BE 00 00 00",
            "18DAF110 10 41 05 BE 00 00 00",
            "18DAF110304105BE"
        )) {
            assertNull("Must reject non-SF ISO-TP frame '$bad'", Elm327Protocol.parseCoolantTempC(bad))
        }

        // Truncated Single Frame + CAN AA/55 padding across 1-byte, 2-byte, and 4-byte PIDs
        for (badCoolant in listOf(
            "7E8 02 41 05 AA 55 55 55 55",
            "7E8024105AA55555555",
            "18DAF110 02 41 05 AA 55 55 55",
            "18 DA F1 10 02 41 05 AA 55",
            "18DAF110024105AA"
        )) {
            assertNull("Must reject truncated SF coolant '$badCoolant'", Elm327Protocol.parseCoolantTempC(badCoolant))
        }
        for (badRpm in listOf(
            "7E8 03 41 0C 0B AA 55 55 55",
            "7E803410C0BAA555555",
            "18DAF110 03 41 0C 0B AA 55 55",
            "18DAF11003410C0BAA"
        )) {
            assertNull("Must reject truncated SF RPM '$badRpm'", Elm327Protocol.parseEngineRpm(badRpm))
        }
        for (badMil in listOf(
            "7E8 03 41 01 82 AA AA AA AA",
            "7E8 05 41 01 82 07 65 AA AA",
            "7E8054101820765AA",
            "18DAF110054101820765AA"
        )) {
            assertNull("Must reject truncated SF MIL '$badMil'", Elm327Protocol.parseMilStatus(badMil))
        }

        // 29-bit Tester -> ECU requests (18DA10F1) must be rejected
        assertNull(Elm327Protocol.parseCoolantTempC("18DA10F1 03 41 05 82"))
        assertNull(Elm327Protocol.parseCoolantTempC("18 DA 10 F1 03 41 05 82"))
        assertNull(Elm327Protocol.parseCoolantTempC("18DA10F103410582"))

        // Valid SF PCI (03..07) and 29-bit ECU target F1 remain accepted
        assertEquals(90, Elm327Protocol.parseCoolantTempC("7E8 07 41 05 82 55 55 55 55"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("18DAF110 03 41 05 82"))
        assertEquals(750, Elm327Protocol.parseEngineRpm("18 DA F1 10 04 41 0C 0B B8"))
        assertEquals(MilStatus(milOn = true, dtcCount = 2), Elm327Protocol.parseMilStatus("18DAF11006410182076500"))
    }

    @Test
    fun kwp2000HeaderLengthValidation_rejectsTruncatedChecksumAsPayloadWhilePreservingIso9141AndValidKwp() {
        // KWP2000 3-byte truncated lengths (checksum byte must never be read as payload)
        for (bad in listOf("82 F1 11 41 05 BE", "82F1114105BE", "C2 F1 11 41 05 BE", "C2F1114105BE")) {
            assertNull("Must reject KWP3 truncated coolant '$bad'", Elm327Protocol.parseCoolantTempC(bad))
        }
        assertNull(Elm327Protocol.parseEngineRpm("83 F1 11 41 0C 0B 9C"))
        assertNull(Elm327Protocol.parseEngineRpm("83F111410C0B9C"))
        assertNull(Elm327Protocol.parseDistSinceDtcKm("83 F1 11 41 31 04 9C"))
        assertNull(Elm327Protocol.parseDistSinceDtcKm("83F1114131049C"))
        assertNull(Elm327Protocol.parseMilStatus("85 F1 11 41 01 82 07 65 99"))
        assertNull(Elm327Protocol.parseMilStatus("85F111410182076599"))

        // KWP2000 4-byte truncated lengths (80/C0 len byte < minDataBytes)
        for (bad in listOf("80 F1 11 02 41 05 BE", "80F111024105BE", "C0 F1 11 02 41 05 BE", "C0F111024105BE")) {
            assertNull("Must reject KWP4 truncated coolant '$bad'", Elm327Protocol.parseCoolantTempC(bad))
        }
        assertNull(Elm327Protocol.parseEngineRpm("80 F1 11 03 41 0C 0B 9C"))
        assertNull(Elm327Protocol.parseEngineRpm("80F11103410C0B9C"))
        assertNull(Elm327Protocol.parseMilStatus("80 F1 11 05 41 01 82 07 65 99"))
        assertNull(Elm327Protocol.parseMilStatus("80F11105410182076599"))

        // Valid ISO 9141-2 (48/68) and full-length KWP2000 3-byte & 4-byte remain accepted
        assertEquals(83, Elm327Protocol.parseCoolantTempC("48 6B 10 41 05 7B 11"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("686AF141057B11"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("C3 F1 11 41 05 7B 0F"))
        assertEquals(750, Elm327Protocol.parseEngineRpm("80 F1 11 04 41 0C 0B B8 22"))
        assertEquals(MilStatus(milOn = true, dtcCount = 2), Elm327Protocol.parseMilStatus("80F1110641018207650011"))
    }

    @Test
    fun strictSpacedMode01HeaderAndTrailingCorruptTokenParity_rejectsSpoofedPrefixesAndTrailingGarbage() {
        // Non-hex-prefixed "41" tokens must never be accepted
        for (spoofed in listOf("1:41 05 BE", "KWP41 05 BE", "BUS41 05 BE", "V41 05 BE", "ERR:41 05 BE", "TAG41 05 BE")) {
            assertNull("Must reject spoofed header '$spoofed'", Elm327Protocol.parseCoolantTempC(spoofed))
        }

        // Trailing corrupt/busy/odd-nibble tokens must be rejected in spaced mode just like compact
        for (corrupt in listOf(
            "41 05 BE BUS BUSY",
            "41 05 BE ZZ",
            "41 05 BE F",
            "7E8 03 41 05 BE ZZ",
            "83 F1 11 41 05 BE F",
            "BUS BUSY"
        )) {
            assertNull("Must reject trailing corrupt '$corrupt'", Elm327Protocol.parseCoolantTempC(corrupt))
        }
        assertNull(Elm327Protocol.parseEngineRpm("41 0C 0B B8 ZZ"))
        assertNull(Elm327Protocol.parseMilStatus("41 01 82 07 65 00 BUS BUSY"))
        assertNull(Elm327Protocol.parseBatteryVoltage("BUS BUSY 12.6V"))

        // Valid trailing CAN padding hex bytes, KWP checksum, and '>' prompt remain accepted
        assertEquals(90, Elm327Protocol.parseCoolantTempC("41 05 82>"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC(">41 05 7B"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("7E8 03 41 05 82 55 55 55"))
    }

    @Test
    fun parseMilStatus_aggregatesMultiEcuResponsesInArbitraryOrderSpacedAndCompact() {
        // TCM clean (7E9) first, ECM MIL ON + 2 DTCs (7E8) second -> MIL must NOT be hidden
        assertEquals(
            MilStatus(milOn = true, dtcCount = 2),
            Elm327Protocol.parseMilStatus("7E9 06 41 01 00 00 00 00\r\n7E8 06 41 01 82 07 65 00")
        )
        assertEquals(
            MilStatus(milOn = true, dtcCount = 2),
            Elm327Protocol.parseMilStatus("41 01 00 00 00 00\r\n41 01 82 07 65 00")
        )
        assertEquals(
            MilStatus(milOn = true, dtcCount = 2),
            Elm327Protocol.parseMilStatus("7E906410100000000\r\n7E806410182076500")
        )

        // ECM + TCM both report DTCs -> DTC counts summed and MIL ORed
        assertEquals(
            MilStatus(milOn = true, dtcCount = 3),
            Elm327Protocol.parseMilStatus("7E8 06 41 01 81 07 65 00\r\n7E9 06 41 01 82 00 00 00")
        )
        assertEquals(
            MilStatus(milOn = false, dtcCount = 5),
            Elm327Protocol.parseMilStatus("18DAF11806410102000000\r\n18DAF11006410103000000")
        )

        // Corrupt/truncated line ignored while valid second ECU line still aggregates
        assertEquals(
            MilStatus(milOn = false, dtcCount = 1),
            Elm327Protocol.parseMilStatus("7E9 03 41 01 82 AA AA AA AA\r\n7E8 06 41 01 01 00 00 00")
        )

        // DTC sum capped at 999 across many responding ECUs
        val manyEcus = List(10) { "41 01 FF 00 00 00" }.joinToString("\r\n")
        assertEquals(MilStatus(milOn = true, dtcCount = 999), Elm327Protocol.parseMilStatus(manyEcus))
    }

    @Test
    fun parseBatteryVoltage_rejectsLetterAndColonPrefixedFirmwareAndClockTokens() {
        for (spoofed in listOf(
            "VGATE v11.2\r\nNO DATA",
            "OBD v16.0\r\n?",
            "ELM327 v12.4",
            "HW11.2",
            "FW12.4",
            "V15.6",
            "12:14.2",
            "TIME:13.8V"
        )) {
            assertNull("Must reject spoofed voltage '$spoofed'", Elm327Protocol.parseBatteryVoltage(spoofed))
        }
        assertEquals(14.1, Elm327Protocol.parseBatteryVoltage("VGATE v11.2\r\n14.1V")!!, 1e-6)
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("V=14.2V")!!, 1e-6)
        assertEquals(13.8, Elm327Protocol.parseBatteryVoltage(">13.8V")!!, 1e-6)
    }

    @Test
    fun uartNulBytes_ignoredByFrameExtractorAndTrimmedByMode01AndAtrvParsers() {
        val buf = StringBuilder()
        assertNull(Elm327Protocol.appendAndExtractFrame(buf, "\u0000>"))
        assertNull(Elm327Protocol.appendAndExtractFrame(buf, "\u0000\u0000 \r\n>"))
        assertEquals(0, buf.length)
        assertEquals("41 05 7B", Elm327Protocol.appendAndExtractFrame(buf, "\u0000>41 05 7B>"))

        assertEquals(83, Elm327Protocol.parseCoolantTempC("\u000041057B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("41 05 7B\u0000"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("\u0000>41 05 82\u0000>"))
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("\u000014.2V\u0000")!!, 1e-6)

        assertNull(Elm327Protocol.parseBatteryVoltage("\u0000\u0000"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 \u0000 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("41\u0000057B"))
    }

    @Test
    fun branchCoverage_deviceNameSurrogatesVoltageTempBoundsAndTransientNrcVariants() {
        // Surrogate pair at 64-char cutoff, format surrogate U+E0001, emoji overflow at 32-char boundary, lone surrogates
        val cut64 = "OBD " + "a".repeat(59) + "\uD83D\uDE97tail"
        assertEquals(32, Elm327Protocol.matchObdDeviceName(cut64)?.length)
        val tagFmt = "OBD\uDB40\uDC01\uD83D\uDE97\uD83D\uDE97\uDE97\uD83D"
        assertEquals("OBD\uD83D\uDE97\uD83D\uDE97", Elm327Protocol.matchObdDeviceName(tagFmt))
        val emojiBoundary = "OBD" + "x".repeat(28) + "\uD83D\uDE97"
        assertEquals(31, Elm327Protocol.matchObdDeviceName(emojiBoundary)?.length)

        // Voltage & temperature out-of-range bounds + zero-canonicalized timing/STFT
        assertNull(Elm327Protocol.parseBatteryVoltage("5.9V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("18.6V"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 FF"))
        assertNull(Elm327Protocol.parseIntakeTempC("41 0F FF"))
        assertEquals(0L, Elm327Protocol.parseTimingAdvanceDeg("41 0E 80")!!.toRawBits())
        assertEquals(0L, Elm327Protocol.parseShortFuelTrimPct("41 06 80")!!.toRawBits())

        // Transient optional errors: blank, spaced 4-char echo NRC, bad tail, compact echo NRC, non-transient NRC
        assertFalse(Elm327Protocol.isTransientOptionalError(""))
        assertFalse(Elm327Protocol.isTransientOptionalError("   "))
        assertTrue(Elm327Protocol.isTransientOptionalError("010C 7F 01 21"))
        assertTrue(Elm327Protocol.isTransientOptionalError("010C 7F 01 22"))
        assertTrue(Elm327Protocol.isTransientOptionalError("010C 7F 01 78 00"))
        assertFalse(Elm327Protocol.isTransientOptionalError("010C 7F 01 12"))
        assertFalse(Elm327Protocol.isTransientOptionalError("010C 7F 02 21"))
        assertFalse(Elm327Protocol.isTransientOptionalError("010C 7F 01 21 ZZ"))
        assertFalse(Elm327Protocol.isTransientOptionalError("7F 01"))
        assertFalse(Elm327Protocol.isTransientOptionalError("020C 7F 01 21"))
        assertFalse(Elm327Protocol.isTransientOptionalError("01ZZ 7F 01 21"))
        assertTrue(Elm327Protocol.isTransientOptionalError("010C7F0121"))
        assertTrue(Elm327Protocol.isTransientOptionalError("7F0178"))
        assertFalse(Elm327Protocol.isTransientOptionalError("7F0121A"))
        assertFalse(Elm327Protocol.isTransientOptionalError("7F0112"))
        assertFalse(Elm327Protocol.isTransientOptionalError("010C7F0221"))
    }

    @Test
    fun branchCoverage_canKwpHeaderBoundariesAndSessionMachineEdgeStates() {
        // CAN nibble '9', KWP3 invalid/short tokens, KWP4 invalid len, 29-bit bad hex, compact KWP3/4 invalid
        assertEquals(83, Elm327Protocol.parseCoolantTempC("7E9 03 41 05 7B"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("7E90341057B"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E8 08 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("18DAF1ZZ 03 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("18 DA F1 ZZ 03 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("48 ZZ 10 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("48 6B ZZ 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("80 ZZ 10 03 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("80 F1 ZZ 03 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("80 F1 10 99 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("80 F1 10 ZZ 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("010C 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("010C41057B"))
        assertNull(Elm327Protocol.parseCoolantTempC("486B10"))
        assertNull(Elm327Protocol.parseCoolantTempC("80F1109941057B"))

        // Elm327SessionMachine: SEARCHING when idle, removed in-flight PID timeout, THROTTLE_POS fast interval, 3-timeout reconnect
        val sm = tools.hulauncher.domain.Elm327SessionMachine(
            setOf(tools.hulauncher.domain.ObdPid.THROTTLE_POS, tools.hulauncher.domain.ObdPid.ENGINE_RPM)
        )
        assertEquals(tools.hulauncher.domain.Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("SEARCHING..."))
        for (cmd in Elm327Protocol.INIT_COMMANDS) {
            assertEquals(cmd, sm.nextRequest().command)
            sm.onIncomingAscii("OK>")
        }
        assertEquals("ATRV", sm.nextRequest().command); sm.onIncomingAscii("14.1V>")
        assertEquals("0105", sm.nextRequest().command); sm.onIncomingAscii("41 05 7B>")
        // Cycle with THROTTLE_POS + ENGINE_RPM: remove ENGINE_RPM while ATRV awaits -> prunes cycleQueue; THROTTLE_POS keeps 1s fast interval
        assertEquals("ATRV", sm.nextRequest().command)
        val removed = sm.setDemandedPids(setOf(tools.hulauncher.domain.ObdPid.THROTTLE_POS))
        assertEquals(setOf(tools.hulauncher.domain.ObdPid.ENGINE_RPM), removed)
        sm.onIncomingAscii("14.1V>")
        assertEquals("0105", sm.nextRequest().command); sm.onIncomingAscii("41 05 7B>")
        assertEquals("0111", sm.nextRequest().command)
        val tpRes = sm.onIncomingAscii("41 11 40>") as tools.hulauncher.domain.Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(tools.hulauncher.domain.Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS, tpRes.outcome.nextDelayMs)
        // Timeout on optional PID after it was removed mid-flight -> clearedPids empty; 3 consecutive timeouts -> needsReconnect
        assertEquals("ATRV", sm.nextRequest().command); sm.onCommandTimeout("ATRV")
        assertEquals("0105", sm.nextRequest().command); sm.onCommandTimeout("0105")
        assertEquals("ATRV", sm.nextRequest().command)
        val thirdTo = sm.onCommandTimeout("ATRV")!!
        assertTrue(thirdTo.needsReconnect)
    }

    @Test
    fun branchCoverage_elm327HeaderEdgeCasesAndInFlightRemovedPidTimeout() {
        // Lone high surrogate at exact end of string; battery voltage without V out of range; coolant/intake at 151C
        assertEquals("OBD", Elm327Protocol.matchObdDeviceName("OBD\uD83D"))
        assertNull(Elm327Protocol.parseBatteryVoltage("5.9"))
        assertNull(Elm327Protocol.parseBatteryVoltage("18.6"))
        assertEquals(-40, Elm327Protocol.parseCoolantTempC("41 05 00"))
        assertEquals(150, Elm327Protocol.parseCoolantTempC("41 05 BE"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 BF"))
        assertNull(Elm327Protocol.parseIntakeTempC("41 0F BF"))

        // Spaced/compact framing edge cases (1-token 41, bad echo service, bad CAN PCI/nibble, KWP3 short/overlong)
        assertNull(Elm327Protocol.parseCoolantTempC("41"))
        assertNull(Elm327Protocol.parseCoolantTempC("0105 42 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("010542057B"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E8 ZZ 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("7E8 05 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("7EG 03 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("48 6B 10 41"))
        assertNull(Elm327Protocol.parseCoolantTempC("81 F1 10 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("C7 F1 10 41 05 7B"))
        assertFalse(Elm327Protocol.isTransientOptionalError("0105 41 05 7B"))
        assertFalse(Elm327Protocol.isTransientOptionalError("01057F01"))
        assertFalse(Elm327Protocol.isTransientOptionalError("7F0221"))

        // SessionMachine: setDemandedPids when idle, in-flight removed PID timeout, unsupported VEHICLE_SPEED skips priority slot
        val sm = tools.hulauncher.domain.Elm327SessionMachine(setOf(tools.hulauncher.domain.ObdPid.VEHICLE_SPEED, tools.hulauncher.domain.ObdPid.ENGINE_RPM))
        for (cmd in Elm327Protocol.INIT_COMMANDS) { sm.nextRequest(); sm.onIncomingAscii("OK>") }
        sm.nextRequest(); sm.onIncomingAscii("14.1V>")
        sm.nextRequest(); sm.onIncomingAscii("41 05 7B>")
        // Soft-disable VEHICLE_SPEED with 3 NO DATA replies so isPollable(VEHICLE_SPEED)==false in PRIORITY_FAST_PIDS
        repeat(3) {
            sm.nextRequest(); sm.onIncomingAscii("14.1V>")
            sm.nextRequest(); sm.onIncomingAscii("41 05 7B>")
            assertEquals("010D", sm.nextRequest().command); sm.onIncomingAscii("NO DATA>")
            assertEquals("010C", sm.nextRequest().command); sm.onIncomingAscii("41 0C 0B B8>")
        }
        // Now VEHICLE_SPEED is unsupported; next cycle polls only ATRV, 0105, 010C (slow 3s interval); remove 010C mid-flight & timeout
        sm.nextRequest(); sm.onIncomingAscii("14.1V>")
        sm.nextRequest(); sm.onIncomingAscii("41 05 7B>")
        assertEquals("010C", sm.nextRequest().command)
        sm.setDemandedPids(emptySet())
        val removedTo = sm.onCommandTimeout("010C")!!
        assertTrue(removedTo.clearedPids.isEmpty())
    }

    @Test
    fun branchCoverage_elm327Kwp3ShortNrcShortAndAllTenOptionalPidsInSessionMachine() {
        assertFalse(Elm327Protocol.isTransientOptionalError("7F01"))
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 7Z"))
        assertNull(Elm327Protocol.parseCoolantTempC("68 6A F1 41"))
        assertNull(Elm327Protocol.parseCoolantTempC("48 6B 10 41 05"))
        assertNull(Elm327Protocol.parseCoolantTempC("83 F1 10 41 05"))
        assertNull(Elm327Protocol.parseCoolantTempC("C0 6A F1 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("80 6A F1 41 05 7B"))
        assertNull(Elm327Protocol.parseCoolantTempC("70 6A F1 41 05 7B"))
        assertEquals("OBDx", Elm327Protocol.matchObdDeviceName("OBD\uD83Dx"))

        // Exercise ALL 10 optional PIDs through Elm327SessionMachine + pre-lock slow interval
        val allPids = tools.hulauncher.domain.ObdPid.entries.toSet()
        val sm = tools.hulauncher.domain.Elm327SessionMachine(allPids)
        for (cmd in Elm327Protocol.INIT_COMMANDS) { sm.nextRequest(); sm.onIncomingAscii("OK>") }
        // Pre-lock ATRV -> 0105 miss keeps kwpProtocolAcquired=false
        sm.nextRequest(); sm.onIncomingAscii("14.1V>")
        sm.nextRequest(); sm.onIncomingAscii("NO DATA>")
        // Acquire KWP and run 12 cycles so every fast (priority + secondary round-robin) & slow PID is decoded
        val seen = HashSet<String>()
        val replyFor = mapOf(
            "ATRV" to "14.1V>", "0105" to "41 05 7B>", "010C" to "41 0C 0B B8>",
            "010D" to "41 0D 3C>", "0104" to "41 04 80>", "0111" to "41 11 40>",
            "010B" to "41 0B 32>", "010E" to "41 0E 90>", "0106" to "41 06 84>",
            "010F" to "41 0F 46>", "0131" to "41 31 01 00>", "0101" to "41 01 00 07 65 00>"
        )
        repeat(80) {
            val cmd = sm.nextRequest().command
            seen.add(cmd)
            sm.onIncomingAscii(replyFor[cmd] ?: "OK>")
        }
        assertTrue("Expected all 11 PID commands polled, got $seen", seen.containsAll(replyFor.keys))
    }
}
