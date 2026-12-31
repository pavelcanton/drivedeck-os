package tools.hulauncher.domain

import java.util.EnumMap
import java.util.EnumSet
import java.util.Locale
import kotlin.math.round
import kotlin.math.roundToInt

data class BleUartProfile(val serviceUuid: String, val notifyCharUuid: String?, val writeCharUuid: String?)

internal data class MilStatus(val milOn: Boolean, val dtcCount: Int)

/** Typed diagnostic cause for OBD-II BLE discovery/connection status surfaced in Russian UI. */
enum class ObdDiagReason(val causeRu: String, val showBluetoothSettings: Boolean) {
    NONE("", false),
    DISABLED("OBD выключен", false),
    NO_PERMISSION("Нет разрешения Bluetooth", true),
    BT_OFF("Bluetooth выключен", true),
    NO_BONDED_ADAPTER("Нет сопряжённого OBD BLE", true),
    CLASSIC_ONLY_ADAPTER("Адаптер Classic SPP (нужен BLE)", true),
    GATT_CONNECT_FAILED("Ошибка подключения GATT", false),
    NO_UART_SERVICE("Нет BLE UART сервиса", false),
    INIT_TIMEOUT("Нет ответа ELM327 (ATZ)", false),
    ECU_SLEEPING("ЭБУ не отвечает (зажигание?)", false),
    YIELDED_TO_SCANNER("Пауза: активен OBD-сканер", false)
}

/**
 * Deep ELM327 BLE UART domain module for Chevrolet Lacetti (J200: Sirius D42 / MR-140).
 * Encapsulates adapter matching (including V-LINK / ELM 327 / KW90 normalization), typed BLE diagnostics,
 * ASCII frame assembly, KWP2000 5-baud search detection, `ATRV` battery voltage, and all 11 Mode 01 PIDs.
 */
object Elm327Protocol {
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    internal const val MAX_RX_BUFFER_CHARS = 512
    private const val MIN_BATTERY_VOLTS = 6.0
    private const val MAX_BATTERY_VOLTS = 18.5
    private const val MIN_TEMP_C = -40
    private const val MAX_TEMP_C = 150
    private const val MIN_RPM = 0
    private const val MAX_RPM = 16_383
    private const val MIN_TIMING_DEG = -64.0
    private const val MAX_TIMING_DEG = 63.5
    private const val MIN_STFT_PCT = -100.0
    private const val MAX_STFT_PCT = 99.2

    val KNOWN_BLE_PROFILES: List<BleUartProfile> = listOf(
        BleUartProfile("0000fff0-0000-1000-8000-00805f9b34fb", "0000fff1-0000-1000-8000-00805f9b34fb", "0000fff2-0000-1000-8000-00805f9b34fb"),
        BleUartProfile("0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe1-0000-1000-8000-00805f9b34fb", "0000ffe1-0000-1000-8000-00805f9b34fb"),
        BleUartProfile("e7810a71-73ae-499d-8c15-faa9aef0c3f2", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f"),
        BleUartProfile("000018f0-0000-1000-8000-00805f9b34fb", "00002af0-0000-1000-8000-00805f9b34fb", "00002af1-0000-1000-8000-00805f9b34fb"),
        BleUartProfile("49535343-fe7d-4ae5-8fa9-9fafd205e455", "49535343-1e4d-4bd9-ba61-23c647249616", "49535343-8841-43f4-a8d4-ecbe34729bb3")
    )

    /** Play-verified third-party OBD-II scanner packages that take priority over background polling. */
    val VERIFIED_SCANNER_YIELD_PACKAGES: Set<String> = setOf(
        "com.ovz.carscanner", "org.prowl.torque", "org.prowl.torquefree",
        "com.pnn.obdcardoctor", "com.innova.rs2", "mureung.obdproject"
    )

    internal val INIT_COMMANDS: List<String> = listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")
    internal val BROWNOUT_REINIT_COMMANDS: List<String> = listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "AT FE", "ATSP0")
    internal const val CMD_BATTERY_VOLTS = "ATRV"
    internal const val CMD_COOLANT_TEMP = "0105"

    private val OBD_NAME_TOKENS = listOf("OBD", "ELM327", "VGATE", "VLINK", "VIECAR", "KONNWEI", "KW90", "CARISTA", "VEEPEAK")
    private val STANDARD_SIG_UUID_PREFIXES = listOf("00001800-", "00001801-", "0000180a-", "0000180f-")
    private val VOLTAGE_REGEX = Regex("""(?<![A-Za-z\d.,\-+:])(\d{1,2}[.,]\d{1,2})(?![\d.,])(?:(\s*[vV])(?![A-Za-z0-9.,])|(?![A-Za-z0-9.,%°]))""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val TRANSIENT_ELM_ERRORS = listOf(
        "BUS BUSY", "STOPPED", "BUFFER FULL", "DATA ERROR", "FB ERROR",
        "CAN ERROR", "BUS ERROR", "LV RESET", "ACT ALERT", "LP ALERT"
    )
    private val TRANSIENT_MODE01_NRCS = setOf("21", "22", "78")

    /**
     * Validates a bonded Bluetooth device name against known ELM327 adapter tokens (normalizing
     * hyphens, underscores, and whitespace so "V-LINK", "ELM 327", and "KW902"/"KW903" match cleanly)
     * and returns its sanitized display label (`<= 32` chars), or `null` if unrelated.
     */
    fun matchObdDeviceName(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val end64 = if (raw.length > 64 && raw[63].isHighSurrogate()) 63 else minOf(raw.length, 64)
        val bounded = raw.substring(0, end64)
        val normalized = buildString(bounded.length) {
            for (ch in bounded) {
                if (ch != '-' && ch != '_' && !ch.isWhitespace()) append(ch)
            }
        }
        if (OBD_NAME_TOKENS.none { normalized.contains(it, ignoreCase = true) }) return null
        val sb = StringBuilder(minOf(bounded.length, 32))
        var i = 0
        while (i < bounded.length && sb.length < 32) {
            val ch = bounded[i++]
            if (ch.isHighSurrogate()) {
                if (i < bounded.length && bounded[i].isLowSurrogate()) {
                    val lo = bounded[i++]
                    if (Character.getType(Character.toCodePoint(ch, lo)) != Character.FORMAT.toInt()) {
                        if (sb.length + 2 > 32) break else sb.append(ch).append(lo)
                    }
                }
            } else if (!ch.isLowSurrogate() && ch.category != CharCategory.FORMAT) {
                if (ch.isISOControl() || ch.isWhitespace()) { if (sb.isNotEmpty() && sb[sb.length - 1] != ' ') sb.append(' ') }
                else sb.append(ch)
            }
        }
        return sb.toString().trim().ifBlank { "OBD BLE" }
    }

    /** Pure-JVM diagnostic classifier distinguishing BLE vs Classic-SPP-only adapters & permission states. */
    fun classifyObdDiagReason(
        enabled: Boolean, hasBluetoothPermission: Boolean, bluetoothEnabled: Boolean,
        yieldedToScanner: Boolean, bleCandidateCount: Int, classicOnlyMatchCount: Int, lastGattStatus: Int = 0
    ): ObdDiagReason = when {
        !enabled -> ObdDiagReason.DISABLED
        yieldedToScanner -> ObdDiagReason.YIELDED_TO_SCANNER
        !hasBluetoothPermission -> ObdDiagReason.NO_PERMISSION
        !bluetoothEnabled -> ObdDiagReason.BT_OFF
        bleCandidateCount <= 0 && classicOnlyMatchCount > 0 -> ObdDiagReason.CLASSIC_ONLY_ADAPTER
        bleCandidateCount <= 0 -> ObdDiagReason.NO_BONDED_ADAPTER
        lastGattStatus != 0 -> ObdDiagReason.GATT_CONNECT_FAILED
        else -> ObdDiagReason.NONE
    }

    fun isStandardBluetoothSigService(uuidLower: String): Boolean =
        STANDARD_SIG_UUID_PREFIXES.any { prefix -> uuidLower.startsWith(prefix, ignoreCase = true) }

    fun isAbnormalReading(coolantTempC: Int?, batteryVolts: Double?, engineRunning: Boolean = false): Boolean {
        if (coolantTempC != null && coolantTempC >= EngineThermalMonitor.OVERHEAT_COOLANT_C) return true
        val volts = batteryVolts?.takeIf { it.isFinite() } ?: return false
        return volts > EngineThermalMonitor.VOLTAGE_HIGH_V ||
            volts < EngineThermalMonitor.BATTERY_LOW_V ||
            (engineRunning && volts < EngineThermalMonitor.ALTERNATOR_LOW_V)
    }

    internal fun isSearchingChunk(chunk: String): Boolean {
        if (chunk.isBlank()) return false
        val upper = chunk.take(MAX_RX_BUFFER_CHARS).uppercase(Locale.ROOT)
        return upper.contains("SEARCHING") || upper.contains("BUS INIT")
    }

    internal fun isProtocolResetFrame(raw: String): Boolean {
        if (raw.isBlank()) return false
        val upper = raw.take(MAX_RX_BUFFER_CHARS).uppercase(Locale.ROOT)
        return upper.contains("LV RESET") || upper.contains("BUS INIT") || upper.contains("SEARCHING")
    }

    internal fun isAdapterResetBanner(raw: String, includeElmvBanner: Boolean = true): Boolean {
        if (raw.isBlank()) return false
        val upper = raw.take(MAX_RX_BUFFER_CHARS).uppercase(Locale.ROOT)
        return upper.contains("LV RESET") || (includeElmvBanner && upper.contains("ELM327 V"))
    }

    internal fun decodeBoundedAsciiChunk(bytes: ByteArray): String = when {
        bytes.isEmpty() -> ""
        bytes.size > MAX_RX_BUFFER_CHARS -> String(bytes, bytes.size - MAX_RX_BUFFER_CHARS, MAX_RX_BUFFER_CHARS, Charsets.US_ASCII)
        else -> String(bytes, Charsets.US_ASCII)
    }

    internal fun appendAndExtractFrame(buffer: StringBuilder, chunk: String): String? {
        if (chunk.isNotEmpty()) {
            val safeChunk = if (chunk.length > MAX_RX_BUFFER_CHARS) chunk.takeLast(MAX_RX_BUFFER_CHARS) else chunk
            if (buffer.length + safeChunk.length > MAX_RX_BUFFER_CHARS) {
                buffer.delete(0, buffer.length + safeChunk.length - MAX_RX_BUFFER_CHARS)
            }
            buffer.append(safeChunk)
        }
        while (true) {
            val promptIdx = buffer.indexOf('>')
            if (promptIdx < 0) return null
            val frame = buffer.substring(0, promptIdx)
            buffer.delete(0, promptIdx + 1)
            if (frame.any { it != '\u0000' && !it.isWhitespace() }) return frame
        }
    }

    internal fun parseBatteryVoltage(raw: String): Double? {
        if (raw.isBlank()) return null
        val bounded = raw.take(MAX_RX_BUFFER_CHARS)
        var bestWithUnit: Double? = null
        var bestPlain: Double? = null
        for (rawLine in bounded.split('\r', '\n')) {
            val line = trimFrameLine(rawLine)
            if (line.isEmpty() || isElmErrorLine(line.uppercase(Locale.ROOT))) continue
            for (match in VOLTAGE_REGEX.findAll(line)) {
                val value = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: continue
                if (value.isFinite() && value in MIN_BATTERY_VOLTS..MAX_BATTERY_VOLTS) {
                    if (match.groupValues[2].isNotEmpty()) bestWithUnit = value else bestPlain = value
                }
            }
        }
        return bestWithUnit ?: bestPlain
    }

    internal fun parseCoolantTempC(raw: String): Int? =
        parseMode01Byte(raw, "05")?.let { (it - 40).takeIf { t -> t in MIN_TEMP_C..MAX_TEMP_C } }

    internal fun parseEngineRpm(raw: String): Int? =
        parseMode01Word(raw, "0C")?.let { (it / 4).takeIf { rpm -> rpm in MIN_RPM..MAX_RPM } }

    internal fun parseIntakeTempC(raw: String): Int? =
        parseMode01Byte(raw, "0F")?.let { (it - 40).takeIf { t -> t in MIN_TEMP_C..MAX_TEMP_C } }

    internal fun parseMilStatus(raw: String): MilStatus? {
        var matched = false; var milOn = false; var dtcCount = 0
        forEachMode01PayloadHex(raw, pidHex = "01", minPayloadHexChars = 8) { payload ->
            val byteA = payload.substring(0, 2).toIntOrNull(16) ?: return@forEachMode01PayloadHex true
            matched = true
            if ((byteA and 0x80) != 0) milOn = true
            dtcCount = (dtcCount + (byteA and 0x7F)).coerceAtMost(999)
            true
        }
        return if (matched) MilStatus(milOn = milOn, dtcCount = dtcCount) else null
    }

    internal fun parseVehicleSpeedKmh(raw: String): Int? =
        parseMode01Byte(raw, "0D")?.takeIf { it in 0..255 }

    internal fun parseEngineLoadPct(raw: String): Int? =
        parseMode01Byte(raw, "04")?.let { (it * 100.0 / 255.0).roundToInt().coerceIn(0, 100) }

    internal fun parseThrottlePosPct(raw: String): Int? =
        parseMode01Byte(raw, "11")?.let { (it * 100.0 / 255.0).roundToInt().coerceIn(0, 100) }

    internal fun parseIntakeMapKpa(raw: String): Int? =
        parseMode01Byte(raw, "0B")?.takeIf { it in 0..255 }

    internal fun parseTimingAdvanceDeg(raw: String): Double? {
        val byteA = parseMode01Byte(raw, "0E") ?: return null
        val deg = (byteA / 2.0) - 64.0
        if (!deg.isFinite() || deg !in MIN_TIMING_DEG..MAX_TIMING_DEG) return null
        return if (deg == 0.0) 0.0 else deg
    }

    internal fun parseShortFuelTrimPct(raw: String): Double? {
        val byteA = parseMode01Byte(raw, "06") ?: return null
        val rawPct = (byteA - 128) * 100.0 / 128.0
        if (!rawPct.isFinite()) return null
        val rounded = round(rawPct * 10.0) / 10.0
        if (!rounded.isFinite() || rounded !in MIN_STFT_PCT..MAX_STFT_PCT) return null
        return if (rounded == 0.0) 0.0 else rounded
    }

    internal fun parseDistSinceDtcKm(raw: String): Int? =
        parseMode01Word(raw, "31")?.takeIf { it in 0..65_535 }

    private fun parseMode01Byte(raw: String, pidHex: String): Int? =
        extractMode01PayloadHex(raw, pidHex = pidHex, minPayloadHexChars = 2)?.substring(0, 2)?.toIntOrNull(16)

    private fun parseMode01Word(raw: String, pidHex: String): Int? {
        val payload = extractMode01PayloadHex(raw, pidHex = pidHex, minPayloadHexChars = 4) ?: return null
        val a = payload.substring(0, 2).toIntOrNull(16) ?: return null
        val b = payload.substring(2, 4).toIntOrNull(16) ?: return null
        return (a shl 8) or b
    }

    internal fun isTransientOptionalError(raw: String): Boolean {
        if (raw.isBlank()) return false
        val upper = raw.take(MAX_RX_BUFFER_CHARS).uppercase(Locale.ROOT)
        for (rawLine in upper.split('\r', '\n')) {
            val line = trimFrameLine(rawLine)
            if (line.isEmpty()) continue
            if (TRANSIENT_ELM_ERRORS.any { line.contains(it) } || isTransientMode01NrcLine(line)) return true
        }
        return false
    }

    private fun extractMode01PayloadHex(raw: String, pidHex: String, minPayloadHexChars: Int): String? {
        var found: String? = null
        forEachMode01PayloadHex(raw, pidHex, minPayloadHexChars) { payload -> found = payload; false }
        return found
    }

    private fun forEachMode01PayloadHex(
        raw: String, pidHex: String, minPayloadHexChars: Int, onMatch: (String) -> Boolean
    ) {
        if (raw.isBlank()) return
        val upper = raw.take(MAX_RX_BUFFER_CHARS).uppercase(Locale.ROOT)
        val echoCmd = "01$pidHex"
        val marker = "41$pidHex"
        val minDataBytes = 2 + (minPayloadHexChars / 2)
        for (rawLine in upper.split('\r', '\n')) {
            val line = trimFrameLine(rawLine)
            if (line.isEmpty() || isElmErrorLine(line) || line.contains("SEARCHING") || line.contains("BUS INIT")) continue
            if (line.any { it.isWhitespace() }) {
                val tokens = line.split(WHITESPACE_REGEX)
                val modeIdx = resolveSpacedServiceIndex(tokens, echoCmd, pidHex, minDataBytes)
                if (modeIdx < 0 || modeIdx + 1 >= tokens.size) continue
                if (tokens[modeIdx] != "41" || tokens[modeIdx + 1] != pidHex) continue
                val payload = StringBuilder(minPayloadHexChars)
                var validTail = true
                for (j in (modeIdx + 2) until tokens.size) {
                    val tok = tokens[j]
                    if (!isHexByteToken(tok)) { validTail = false; break }
                    if (payload.length < minPayloadHexChars) payload.append(tok)
                }
                if (validTail && payload.length >= minPayloadHexChars && !onMatch(payload.substring(0, minPayloadHexChars))) {
                    return
                }
            } else {
                if (!line.all(::isHexDigitUpper)) continue
                val modeIdx = resolveCompactServiceIndex(line, echoCmd, pidHex, minDataBytes)
                if (modeIdx >= 0 && (line.length - modeIdx) % 2 == 0 && line.regionMatches(modeIdx, marker, 0, marker.length)) {
                    val start = modeIdx + marker.length
                    if (start + minPayloadHexChars <= line.length && !onMatch(line.substring(start, start + minPayloadHexChars))) {
                        return
                    }
                }
            }
        }
    }

    private fun isTransientMode01NrcLine(line: String): Boolean {
        if (line.any { it.isWhitespace() }) {
            val tokens = line.split(WHITESPACE_REGEX)
            val idx = resolveSpacedServiceIndex(tokens, echoCmd = null, pidHex = null, minDataBytes = 3)
            if (idx < 0 || idx + 2 >= tokens.size) return false
            if (tokens[idx] != "7F" || tokens[idx + 1] != "01" || tokens[idx + 2] !in TRANSIENT_MODE01_NRCS) return false
            return ((idx + 3) until tokens.size).all { isHexByteToken(tokens[it]) }
        }
        if (!line.all(::isHexDigitUpper)) return false
        val idx = resolveCompactServiceIndex(line, echoCmd = null, pidHex = null, minDataBytes = 3)
        return idx >= 0 && (line.length - idx) % 2 == 0 && idx + 6 <= line.length &&
            line.regionMatches(idx, "7F01", 0, 4) && line.substring(idx + 4, idx + 6) in TRANSIENT_MODE01_NRCS
    }

    private fun trimFrameLine(rawLine: String): String =
        rawLine.trim { it == '>' || it == '\u0000' || it.isWhitespace() }

    private fun isElmErrorLine(upperLine: String): Boolean =
        upperLine.contains("NO DATA") || upperLine.contains("ERROR") || upperLine.contains("UNABLE") ||
            upperLine.contains("BUS BUSY") || upperLine.contains("STOPPED") || upperLine.contains("BUFFER FULL") ||
            upperLine.contains("LV RESET") || upperLine.contains("ACT ALERT") || upperLine.contains("LP ALERT") ||
            upperLine.contains('?')

    private fun resolveSpacedServiceIndex(tokens: List<String>, echoCmd: String?, pidHex: String?, minDataBytes: Int): Int = when {
        // Check 3-byte SAE J1850 PWM ATH1 header (41 6B <ECU>) before headerless Mode 41 index 0
        pidHex != null && pidHex != "6B" && tokens.size >= 3 + minDataBytes &&
            tokens[0] == "41" && tokens[1] == "6B" && isHexByteToken(tokens[2]) &&
            tokens[3] == "41" && tokens[4] == pidHex -> 3
        echoCmd == null && pidHex == null && tokens.size >= 6 &&
            tokens[0] == "41" && tokens[1] == "6B" && isHexByteToken(tokens[2]) &&
            tokens[3] == "7F" && tokens[4] == "01" -> 3
        tokens[0] == "41" || (echoCmd == null && tokens[0] == "7F") -> 0
        echoCmd != null && tokens.size >= 3 && tokens[0] == echoCmd && tokens[1] == "41" -> 1
        echoCmd == null && tokens.size >= 4 && tokens[0].length == 4 &&
            tokens[0].startsWith("01") && tokens[0].all(::isHexDigitUpper) && tokens[1] == "7F" -> 1
        tokens.size >= 4 && isEcuCanIdToken(tokens[0]) && isCanSfPciToken(tokens[1], minDataBytes, tokens.size - 2) -> 2
        tokens.size >= 5 && isKwp3ByteHeaderToken(tokens[0], minDataBytes, tokens.size - 3) &&
            isHexByteToken(tokens[1]) && isHexByteToken(tokens[2]) -> 3
        tokens.size >= 6 && isKwp4ByteHeaderToken(tokens[0]) && isHexByteToken(tokens[1]) &&
            isHexByteToken(tokens[2]) && isKwpLenToken(tokens[3], minDataBytes, tokens.size - 4) -> 4
        tokens.size >= 7 && tokens[0] == "18" && tokens[1] == "DA" && tokens[2] == "F1" &&
            isHexByteToken(tokens[3]) && isCanSfPciToken(tokens[4], minDataBytes, tokens.size - 5) -> 5
        else -> -1
    }

    private fun resolveCompactServiceIndex(compact: String, echoCmd: String?, pidHex: String?, minDataBytes: Int): Int = when {
        pidHex != null && pidHex != "6B" && compact.length >= 6 + minDataBytes * 2 && compact.length % 2 == 0 &&
            compact.startsWith("416B") && compact.regionMatches(6, "41", 0, 2) && compact.regionMatches(8, pidHex, 0, 2) -> 6
        echoCmd == null && pidHex == null && compact.length >= 12 && compact.length % 2 == 0 &&
            compact.startsWith("416B") && compact.regionMatches(6, "7F01", 0, 4) -> 6
        compact.startsWith("41") || (echoCmd == null && compact.startsWith("7F")) -> 0
        echoCmd != null && compact.length >= 6 && compact.startsWith(echoCmd) && compact.regionMatches(4, "41", 0, 2) -> 4
        echoCmd == null && compact.length >= 10 && compact.startsWith("01") && compact.regionMatches(4, "7F01", 0, 4) -> 4
        compact.length >= 7 && compact[0] == '7' && compact[1] == 'E' &&
            isEcuCanIdNibble(compact[2]) && isCanSfPciHex(compact, 3, minDataBytes, (compact.length - 5) / 2) -> 5
        compact.length >= 12 && compact.startsWith("18DAF1") &&
            isCanSfPciHex(compact, 8, minDataBytes, (compact.length - 10) / 2) -> 10
        compact.length >= 8 && compact.length % 2 == 0 -> {
            val b0 = compact.substring(0, 2).toInt(16)
            when {
                isKwp3ByteHeaderByte(b0, minDataBytes, (compact.length - 6) / 2) -> 6
                isKwp4ByteHeaderByte(b0) && compact.substring(6, 8).toInt(16) in minDataBytes..((compact.length - 8) / 2) -> 8
                else -> -1
            }
        }
        else -> -1
    }

    private fun isHexDigitUpper(c: Char): Boolean = (c in '0'..'9') || (c in 'A'..'F')
    private fun isEcuCanIdNibble(c: Char): Boolean = c == '8' || c == '9' || (c in 'A'..'F')
    private fun isHexByteToken(tok: String): Boolean = tok.length == 2 && isHexDigitUpper(tok[0]) && isHexDigitUpper(tok[1])
    private fun isCanSfPciToken(tok: String, minDataBytes: Int, availBytes: Int): Boolean = isHexByteToken(tok) && tok.toInt(16) in minDataBytes..minOf(7, availBytes)
    private fun isCanSfPciHex(compact: String, offset: Int, minDataBytes: Int, availBytes: Int): Boolean = compact.substring(offset, offset + 2).toInt(16) in minDataBytes..minOf(7, availBytes)
    private fun isKwpLenToken(tok: String, minDataBytes: Int, availBytes: Int): Boolean = isHexByteToken(tok) && tok.toInt(16) in minDataBytes..availBytes
    private fun isEcuCanIdToken(tok: String): Boolean =
        (tok.length == 3 && tok[0] == '7' && tok[1] == 'E' && isEcuCanIdNibble(tok[2])) ||
            (tok.length == 8 && tok.startsWith("18DAF1") && tok.all(::isHexDigitUpper))
    private fun isKwp3ByteHeaderByte(b0: Int, minDataBytes: Int, availBytes: Int): Boolean =
        ((b0 == 0x48 || b0 == 0x68) && availBytes >= minDataBytes) ||
            ((b0 in 0x81..0xBF || b0 in 0xC1..0xFF) && (b0 and 0x3F) in minDataBytes..availBytes)
    private fun isKwp4ByteHeaderByte(b0: Int): Boolean = b0 == 0x80 || b0 == 0xC0
    private fun isKwp3ByteHeaderToken(tok: String, minDataBytes: Int, availBytes: Int): Boolean = isHexByteToken(tok) && isKwp3ByteHeaderByte(tok.toInt(16), minDataBytes, availBytes)
    private fun isKwp4ByteHeaderToken(tok: String): Boolean = isHexByteToken(tok) && isKwp4ByteHeaderByte(tok.toInt(16))
}

/**
 * Demand-driven ELM327 state machine backing [tools.hulauncher.service.ObdBleManager]:
 * `reset()`, `setDemandedPids()`, `nextRequest()`, `onIncomingBytes()`, `onCommandTimeout()`.
 */
internal class Elm327SessionMachine(
    initialDemandedPids: Set<ObdPid> = ObdPid.DEFAULT_DEMANDED
) {
    data class CommandRequest(val command: String, val timeoutMs: Long)

    sealed interface IncomingEvent {
        data object Ignored : IncomingEvent
        data class ExtendTimeout(val command: String, val timeoutMs: Long) : IncomingEvent
        data class Completed(val outcome: FrameOutcome) : IncomingEvent
    }

    data class FrameOutcome(
        val initializedNow: Boolean = false, val batteryVolts: Double? = null, val coolantTempC: Int? = null,
        val rpm: Int? = null, val intakeTempC: Int? = null, val milStatus: MilStatus? = null,
        val speedKmh: Int? = null, val engineLoadPct: Int? = null, val throttlePct: Int? = null,
        val intakeMapKpa: Int? = null, val timingAdvanceDeg: Double? = null, val shortFuelTrimPct: Double? = null,
        val distSinceDtcKm: Int? = null, val clearBatteryVolts: Boolean = false,
        val clearedPids: Set<ObdPid> = emptySet(), val unsupportedPids: Set<ObdPid> = emptySet(),
        val nextDelayMs: Long, val needsReconnect: Boolean = false
    )

    data class TimeoutOutcome(
        val nextDelayMs: Long, val needsReconnect: Boolean = false, val clearBatteryVolts: Boolean = false,
        val clearedPids: Set<ObdPid> = emptySet(), val unsupportedPids: Set<ObdPid> = emptySet()
    )

    private data class PidProbeState(
        var misses: Int = 0, var unsupportedMisses: Int = 0,
        var supported: Boolean = true, var hasPolledOnce: Boolean = false
    )

    private var initStepIndex = 0
    private var initRestartCount = 0
    private var consecutiveAdapterResets = 0
    private var useBrownoutReinitCommands = false
    private val cycleQueue = ArrayList<String>(6)
    private var cycleIndex = 0
    private var acquiredCycleIndex = 0
    private var fastCursor = 0
    private var kwpProtocolAcquired = false
    private var kwpTimeoutExtended = false
    private var pendingKwpReacquireTimeout = false
    private var consecutiveTimeouts = 0
    private var consecutiveVoltMisses = 0
    private var consecutiveCoolantMisses = 0
    private var awaitingCommand: String? = null
    private val rxBuffer = StringBuilder(128)
    private val demandedPids: EnumSet<ObdPid> = EnumSet.noneOf(ObdPid::class.java)
    private val probeStates: EnumMap<ObdPid, PidProbeState> = EnumMap(ObdPid::class.java)
    private var cachedUnsupportedPids: Set<ObdPid> = emptySet()

    init {
        for (pid in ObdPid.entries) if (pid != ObdPid.COOLANT_TEMP) probeStates[pid] = PidProbeState()
        initialDemandedPids.filterTo(demandedPids) { it != ObdPid.COOLANT_TEMP }
    }

    private fun activeInitCommands(): List<String> =
        if (useBrownoutReinitCommands) Elm327Protocol.BROWNOUT_REINIT_COMMANDS else Elm327Protocol.INIT_COMMANDS

    internal val isInitialized: Boolean get() = initStepIndex >= activeInitCommands().size

    fun reset() {
        initStepIndex = 0; initRestartCount = 0; consecutiveAdapterResets = 0; useBrownoutReinitCommands = false
        cycleQueue.clear(); cycleIndex = 0; acquiredCycleIndex = 0; fastCursor = 0
        kwpProtocolAcquired = false; kwpTimeoutExtended = false; pendingKwpReacquireTimeout = false
        consecutiveTimeouts = 0; consecutiveVoltMisses = 0; consecutiveCoolantMisses = 0
        resetOptionalPidProbes()
        awaitingCommand = null; rxBuffer.setLength(0)
    }

    fun setDemandedPids(next: Set<ObdPid>, forceResetPids: Set<ObdPid> = emptySet()): Set<ObdPid> {
        val sanitized = next.filterTo(EnumSet.noneOf(ObdPid::class.java)) { it != ObdPid.COOLANT_TEMP }
        val removed = demandedPids.filterTo(EnumSet.noneOf(ObdPid::class.java)) { it !in sanitized }
        val added = sanitized.filterTo(EnumSet.noneOf(ObdPid::class.java)) { it !in demandedPids }
        val toForceReset = forceResetPids.filterTo(EnumSet.noneOf(ObdPid::class.java)) { it != ObdPid.COOLANT_TEMP && it in sanitized }
        if (removed.isEmpty() && added.isEmpty() && toForceReset.isEmpty()) return emptySet()

        demandedPids.clear(); demandedPids.addAll(sanitized)
        added.forEach(::resetProbe); removed.forEach(::resetProbe); toForceReset.forEach(::resetProbe)
        refreshUnsupportedPids()
        val pruneStart = if (awaitingCommand != null) cycleIndex + 1 else cycleIndex
        for (i in cycleQueue.lastIndex downTo pruneStart) {
            val pid = PID_BY_COMMAND[cycleQueue[i]]
            if (pid != null && pid in removed) cycleQueue.removeAt(i)
        }
        return removed.toSet()
    }

    fun nextRequest(): CommandRequest {
        val initCmds = activeInitCommands()
        val cmd = if (initStepIndex < initCmds.size) {
            initCmds[initStepIndex]
        } else {
            if (cycleIndex >= cycleQueue.size) buildNextPollCycle()
            cycleQueue[cycleIndex]
        }
        awaitingCommand = cmd
        kwpTimeoutExtended = false
        rxBuffer.setLength(0)
        return CommandRequest(cmd, timeoutFor(cmd))
    }

    fun onIncomingBytes(bytes: ByteArray): IncomingEvent =
        onIncomingAscii(Elm327Protocol.decodeBoundedAsciiChunk(bytes))

    internal fun onIncomingAscii(chunk: String): IncomingEvent {
        var frame = Elm327Protocol.appendAndExtractFrame(rxBuffer, chunk)
        if (frame == null) {
            val awaiting = awaitingCommand
            return if (awaiting != null && !kwpTimeoutExtended && Elm327Protocol.isSearchingChunk(rxBuffer.toString())) {
                kwpTimeoutExtended = true
                IncomingEvent.ExtendTimeout(awaiting, KWP_SEARCH_TIMEOUT_MS)
            } else IncomingEvent.Ignored
        }
        val cmd = awaitingCommand
        val includeElmv = cmd != "ATZ"
        var sawResetBanner = Elm327Protocol.isAdapterResetBanner(frame, includeElmvBanner = includeElmv)
        while (true) {
            val more = Elm327Protocol.appendAndExtractFrame(rxBuffer, "") ?: break
            if (Elm327Protocol.isAdapterResetBanner(more, includeElmvBanner = includeElmv)) sawResetBanner = true
            frame = more
        }
        if (cmd == null) {
            return if (sawResetBanner) IncomingEvent.Completed(applyRepeatedResetOutcome(armPostBrownoutReinit()))
            else IncomingEvent.Ignored
        }
        awaitingCommand = null; kwpTimeoutExtended = false; consecutiveTimeouts = 0

        val initCmds = activeInitCommands()
        if (initStepIndex < initCmds.size) {
            if (sawResetBanner) return IncomingEvent.Completed(applyRepeatedResetOutcome(armPostBrownoutReinit()))
            initStepIndex++
            val done = initStepIndex >= initCmds.size
            if (done) { initRestartCount = 0; consecutiveAdapterResets = 0; useBrownoutReinitCommands = false }
            val delay = if (done) INTER_PID_DELAY_MS else INIT_STEP_DELAY_MS
            return IncomingEvent.Completed(FrameOutcome(initializedNow = done, unsupportedPids = currentUnsupportedPids(), nextDelayMs = delay))
        }

        val resetDelayMs = if (sawResetBanner) armPostBrownoutReinit() else 0L
        if (!sawResetBanner) consecutiveAdapterResets = 0
        cycleIndex++
        val outcome = when (cmd) {
            Elm327Protocol.CMD_BATTERY_VOLTS -> handleBatteryFrame(frame, sawResetBanner)
            Elm327Protocol.CMD_COOLANT_TEMP -> handleCoolantFrame(frame, sawResetBanner)
            else -> {
                val pid = PID_BY_COMMAND[cmd]
                if (pid != null && pid != ObdPid.COOLANT_TEMP) handleOptionalPidFrame(pid, frame, sawResetBanner)
                else FrameOutcome(unsupportedPids = currentUnsupportedPids(), nextDelayMs = currentCycleIntervalMs())
            }
        }
        return IncomingEvent.Completed(if (sawResetBanner) applyRepeatedResetOutcome(resetDelayMs, outcome) else outcome)
    }

    internal val isKwpProtocolAcquired: Boolean
        get() = kwpProtocolAcquired

    internal fun onExternalAdapterResetBanner(): FrameOutcome =
        applyRepeatedResetOutcome(armPostBrownoutReinit())

    private fun armPostBrownoutReinit(): Long {
        kwpProtocolAcquired = false; pendingKwpReacquireTimeout = true; useBrownoutReinitCommands = true
        cycleIndex = cycleQueue.size
        consecutiveAdapterResets = (consecutiveAdapterResets + 1).coerceAtMost(MAX_CONSECUTIVE_TIMEOUTS + 1)
        initRestartCount = (initRestartCount + 1).coerceAtMost(MAX_CONSECUTIVE_TIMEOUTS + 1)
        initStepIndex = if (initRestartCount <= MAX_CONSECUTIVE_TIMEOUTS) 1 else 0
        return if (initRestartCount >= MAX_CONSECUTIVE_TIMEOUTS) POLL_CYCLE_INTERVAL_MS else INIT_RETRY_DELAY_MS
    }

    private fun applyRepeatedResetOutcome(delayMs: Long, base: FrameOutcome? = null): FrameOutcome {
        val clearStale = consecutiveAdapterResets >= STALE_MISS_THRESHOLD
        val reconnect = consecutiveAdapterResets >= MAX_CONSECUTIVE_TIMEOUTS
        if (clearStale) { kwpProtocolAcquired = false; acquiredCycleIndex = 0; fastCursor = 0 }
        return (base ?: FrameOutcome(nextDelayMs = delayMs)).copy(
            initializedNow = false, clearBatteryVolts = clearStale || (base?.clearBatteryVolts == true),
            clearedPids = if (clearStale) ALL_ECU_PIDS else (base?.clearedPids ?: emptySet()),
            unsupportedPids = currentUnsupportedPids(), nextDelayMs = delayMs, needsReconnect = reconnect
        )
    }

    fun onCommandTimeout(timedOutCmd: String): TimeoutOutcome? {
        if (awaitingCommand != timedOutCmd) return null
        awaitingCommand = null
        kwpTimeoutExtended = false
        val hadResetInBuffer = Elm327Protocol.isProtocolResetFrame(rxBuffer.toString())
        rxBuffer.setLength(0)
        consecutiveTimeouts++
        if (!isInitialized) {
            initRestartCount++; initStepIndex = 0
            val reconnect = consecutiveTimeouts >= MAX_CONSECUTIVE_TIMEOUTS || initRestartCount >= MAX_CONSECUTIVE_TIMEOUTS
            val clearStale = reconnect || consecutiveAdapterResets >= STALE_MISS_THRESHOLD
            return TimeoutOutcome(
                nextDelayMs = INIT_RETRY_DELAY_MS, needsReconnect = reconnect,
                clearBatteryVolts = clearStale, clearedPids = if (clearStale) ALL_ECU_PIDS else emptySet(),
                unsupportedPids = currentUnsupportedPids()
            )
        }
        val needsReconnect = consecutiveTimeouts >= MAX_CONSECUTIVE_TIMEOUTS
        cycleIndex++
        var clearVolts = false
        var clearedPids: Set<ObdPid> = emptySet()
        when (timedOutCmd) {
            Elm327Protocol.CMD_COOLANT_TEMP -> {
                cycleIndex = cycleQueue.size
                if (hadResetInBuffer) { kwpProtocolAcquired = false; pendingKwpReacquireTimeout = true }
                consecutiveCoolantMisses++
                if (consecutiveCoolantMisses >= STALE_MISS_THRESHOLD) { onEcuSlept(); clearedPids = ALL_ECU_PIDS }
            }
            Elm327Protocol.CMD_BATTERY_VOLTS -> {
                if (hadResetInBuffer) { kwpProtocolAcquired = false; pendingKwpReacquireTimeout = true; cycleIndex = cycleQueue.size }
                consecutiveVoltMisses++
                if (consecutiveVoltMisses >= STALE_MISS_THRESHOLD) clearVolts = true
            }
            else -> {
                val pid = PID_BY_COMMAND[timedOutCmd]
                if (pid != null && pid != ObdPid.COOLANT_TEMP && pid in demandedPids) {
                    clearedPids = if (hadResetInBuffer) restartFromCoolantAfterReset(pid) else recordOptionalPidMiss(pid, allowDisable = true)
                }
            }
        }
        return TimeoutOutcome(POLL_CYCLE_INTERVAL_MS, needsReconnect, clearVolts, clearedPids, currentUnsupportedPids())
    }

    private fun handleBatteryFrame(frame: String, forceAdapterReset: Boolean = false): FrameOutcome {
        val volts = if (forceAdapterReset || Elm327Protocol.isAdapterResetBanner(frame, includeElmvBanner = true)) null else Elm327Protocol.parseBatteryVoltage(frame)
        if (volts != null) consecutiveVoltMisses = 0 else consecutiveVoltMisses++
        return FrameOutcome(
            batteryVolts = volts, clearBatteryVolts = volts == null && consecutiveVoltMisses >= STALE_MISS_THRESHOLD,
            unsupportedPids = currentUnsupportedPids(), nextDelayMs = nextDelayAfterPollStep()
        )
    }

    private fun handleCoolantFrame(frame: String, forceAdapterReset: Boolean = false): FrameOutcome {
        val isReset = forceAdapterReset || Elm327Protocol.isAdapterResetBanner(frame, includeElmvBanner = true)
        val temp = if (isReset) null else Elm327Protocol.parseCoolantTempC(frame)
        if (temp != null) {
            if (!kwpProtocolAcquired) { kwpProtocolAcquired = true; acquiredCycleIndex = 0 }
            else acquiredCycleIndex = (acquiredCycleIndex + 1) and 0x7FFF_FFFF
            pendingKwpReacquireTimeout = false; consecutiveCoolantMisses = 0
            return FrameOutcome(coolantTempC = temp, unsupportedPids = currentUnsupportedPids(), nextDelayMs = nextDelayAfterPollStep())
        }
        consecutiveCoolantMisses++; cycleIndex = cycleQueue.size
        val ecuSlept = consecutiveCoolantMisses >= STALE_MISS_THRESHOLD
        if (ecuSlept) onEcuSlept()
        if (isReset || Elm327Protocol.isProtocolResetFrame(frame)) { kwpProtocolAcquired = false; pendingKwpReacquireTimeout = true }
        return FrameOutcome(
            clearedPids = if (ecuSlept) ALL_ECU_PIDS else emptySet(),
            unsupportedPids = currentUnsupportedPids(), nextDelayMs = POLL_CYCLE_INTERVAL_MS
        )
    }

    private fun handleOptionalPidFrame(pid: ObdPid, frame: String, forceAdapterReset: Boolean = false): FrameOutcome {
        if (pid !in demandedPids) {
            return FrameOutcome(unsupportedPids = currentUnsupportedPids(), nextDelayMs = nextDelayAfterPollStep())
        }
        val probe = probeFor(pid)
        val isResetBanner = forceAdapterReset || Elm327Protocol.isAdapterResetBanner(frame, includeElmvBanner = true)
        val decoded = if (isResetBanner) null else decodeOptionalPid(pid, frame)
        if (decoded != null) {
            probe.hasPolledOnce = true
            probe.misses = 0; probe.unsupportedMisses = 0
            return decoded.copy(unsupportedPids = currentUnsupportedPids(), nextDelayMs = nextDelayAfterPollStep())
        }
        if (isResetBanner || Elm327Protocol.isProtocolResetFrame(frame)) {
            return FrameOutcome(
                clearedPids = restartFromCoolantAfterReset(pid),
                unsupportedPids = currentUnsupportedPids(),
                nextDelayMs = POLL_CYCLE_INTERVAL_MS
            )
        }
        probe.hasPolledOnce = true
        val allowDisable = !Elm327Protocol.isTransientOptionalError(frame)
        return FrameOutcome(
            clearedPids = recordOptionalPidMiss(pid, allowDisable),
            unsupportedPids = currentUnsupportedPids(),
            nextDelayMs = nextDelayAfterPollStep()
        )
    }

    private fun restartFromCoolantAfterReset(inFlightPid: ObdPid): Set<ObdPid> {
        kwpProtocolAcquired = false
        pendingKwpReacquireTimeout = true
        cycleIndex = cycleQueue.size
        return setOf(inFlightPid)
    }

    private fun decodeOptionalPid(pid: ObdPid, frame: String): FrameOutcome? = when (pid) {
        ObdPid.ENGINE_RPM -> Elm327Protocol.parseEngineRpm(frame)?.let { FrameOutcome(rpm = it, nextDelayMs = 0L) }
        ObdPid.VEHICLE_SPEED -> Elm327Protocol.parseVehicleSpeedKmh(frame)?.let { FrameOutcome(speedKmh = it, nextDelayMs = 0L) }
        ObdPid.ENGINE_LOAD -> Elm327Protocol.parseEngineLoadPct(frame)?.let { FrameOutcome(engineLoadPct = it, nextDelayMs = 0L) }
        ObdPid.THROTTLE_POS -> Elm327Protocol.parseThrottlePosPct(frame)?.let { FrameOutcome(throttlePct = it, nextDelayMs = 0L) }
        ObdPid.INTAKE_MAP -> Elm327Protocol.parseIntakeMapKpa(frame)?.let { FrameOutcome(intakeMapKpa = it, nextDelayMs = 0L) }
        ObdPid.TIMING_ADVANCE -> Elm327Protocol.parseTimingAdvanceDeg(frame)?.let { FrameOutcome(timingAdvanceDeg = it, nextDelayMs = 0L) }
        ObdPid.SHORT_FUEL_TRIM -> Elm327Protocol.parseShortFuelTrimPct(frame)?.let { FrameOutcome(shortFuelTrimPct = it, nextDelayMs = 0L) }
        ObdPid.INTAKE_TEMP -> Elm327Protocol.parseIntakeTempC(frame)?.let { FrameOutcome(intakeTempC = it, nextDelayMs = 0L) }
        ObdPid.DIST_SINCE_DTC -> Elm327Protocol.parseDistSinceDtcKm(frame)?.let { FrameOutcome(distSinceDtcKm = it, nextDelayMs = 0L) }
        ObdPid.MIL_STATUS -> Elm327Protocol.parseMilStatus(frame)?.let { FrameOutcome(milStatus = it, nextDelayMs = 0L) }
        ObdPid.COOLANT_TEMP -> null
    }

    private fun recordOptionalPidMiss(pid: ObdPid, allowDisable: Boolean): Set<ObdPid> {
        val probe = probeFor(pid)
        probe.hasPolledOnce = true
        probe.misses++
        if (allowDisable) {
            probe.unsupportedMisses++
            if (probe.unsupportedMisses >= OPTIONAL_PID_DISABLE_THRESHOLD && probe.supported) {
                probe.supported = false; refreshUnsupportedPids()
            }
        }
        return if (probe.misses >= STALE_MISS_THRESHOLD) setOf(pid) else emptySet()
    }

    private fun buildNextPollCycle() {
        cycleQueue.clear(); cycleIndex = 0
        cycleQueue.add(Elm327Protocol.CMD_BATTERY_VOLTS)
        cycleQueue.add(Elm327Protocol.CMD_COOLANT_TEMP)
        if (!kwpProtocolAcquired) return

        var fastAdded = 0
        for (pid in PRIORITY_FAST_PIDS) {
            if (isPollable(pid) && fastAdded < MAX_FAST_PIDS_PER_CYCLE) { cycleQueue.add(pid.command); fastAdded++ }
        }
        val remainingFast = MAX_FAST_PIDS_PER_CYCLE - fastAdded
        if (remainingFast > 0) {
            val secondary = SECONDARY_FAST_PIDS.filter(::isPollable)
            if (secondary.size <= remainingFast) {
                secondary.forEach { cycleQueue.add(it.command) }
            } else {
                val start = fastCursor % secondary.size
                for (offset in 0 until remainingFast) cycleQueue.add(secondary[(start + offset) % secondary.size].command)
                fastCursor = (start + remainingFast) % secondary.size
            }
        }
        val scheduledSlow = when {
            acquiredCycleIndex % INTAKE_POLL_EVERY_N_CYCLES == 0 && isPollable(ObdPid.INTAKE_TEMP) -> ObdPid.INTAKE_TEMP
            acquiredCycleIndex % MIL_POLL_EVERY_N_CYCLES == MIL_POLL_CYCLE_OFFSET && isPollable(ObdPid.MIL_STATUS) -> ObdPid.MIL_STATUS
            acquiredCycleIndex % STFT_POLL_EVERY_N_CYCLES == STFT_POLL_CYCLE_OFFSET && isPollable(ObdPid.SHORT_FUEL_TRIM) -> ObdPid.SHORT_FUEL_TRIM
            acquiredCycleIndex % DIST_DTC_POLL_EVERY_N_CYCLES == DIST_DTC_POLL_CYCLE_OFFSET && isPollable(ObdPid.DIST_SINCE_DTC) -> ObdPid.DIST_SINCE_DTC
            else -> SLOW_PIDS.firstOrNull { isPollable(it) && !probeFor(it).hasPolledOnce }
        }
        if (scheduledSlow != null) cycleQueue.add(scheduledSlow.command)
    }

    private fun isPollable(pid: ObdPid): Boolean = pid in demandedPids && probeFor(pid).supported
    private fun probeFor(pid: ObdPid): PidProbeState = probeStates.getOrPut(pid) { PidProbeState() }
    private fun resetProbe(pid: ObdPid) { probeFor(pid).apply { misses = 0; unsupportedMisses = 0; supported = true; hasPolledOnce = false } }
    private fun currentUnsupportedPids(): Set<ObdPid> = cachedUnsupportedPids
    private fun refreshUnsupportedPids() {
        val result = demandedPids.filterTo(EnumSet.noneOf(ObdPid::class.java)) { !probeFor(it).supported }
        cachedUnsupportedPids = if (result.isEmpty()) emptySet() else result.toSet()
    }
    private fun currentCycleIntervalMs(): Long =
        if (kwpProtocolAcquired && (isPollable(ObdPid.VEHICLE_SPEED) || isPollable(ObdPid.THROTTLE_POS))) FAST_DRIVING_POLL_INTERVAL_MS else POLL_CYCLE_INTERVAL_MS
    private fun nextDelayAfterPollStep(): Long = if (cycleIndex < cycleQueue.size) INTER_PID_DELAY_MS else currentCycleIntervalMs()
    private fun onEcuSlept() {
        kwpProtocolAcquired = false; pendingKwpReacquireTimeout = false; acquiredCycleIndex = 0; fastCursor = 0
        resetOptionalPidProbes()
    }
    private fun resetOptionalPidProbes() { probeStates.keys.forEach(::resetProbe); cachedUnsupportedPids = emptySet() }
    private fun timeoutFor(cmd: String): Long = when {
        cmd == Elm327Protocol.CMD_COOLANT_TEMP && (!kwpProtocolAcquired || pendingKwpReacquireTimeout) -> KWP_SEARCH_TIMEOUT_MS
        cmd == "ATZ" -> ATZ_TIMEOUT_MS
        else -> STANDARD_COMMAND_TIMEOUT_MS
    }

    companion object {
        const val INIT_STEP_DELAY_MS = 220L
        const val INIT_RETRY_DELAY_MS = 1_500L
        const val INTER_PID_DELAY_MS = 350L
        const val FAST_DRIVING_POLL_INTERVAL_MS = 1_000L
        const val POLL_CYCLE_INTERVAL_MS = 3_000L
        const val STANDARD_COMMAND_TIMEOUT_MS = 2_500L
        const val ATZ_TIMEOUT_MS = 4_000L
        const val KWP_SEARCH_TIMEOUT_MS = 10_000L
        const val STALE_MISS_THRESHOLD = 2
        const val OPTIONAL_PID_DISABLE_THRESHOLD = 3
        const val MAX_CONSECUTIVE_TIMEOUTS = 3
        const val MAX_FAST_PIDS_PER_CYCLE = 3
        const val INTAKE_POLL_EVERY_N_CYCLES = 4
        const val MIL_POLL_EVERY_N_CYCLES = 8
        const val MIL_POLL_CYCLE_OFFSET = 1
        const val STFT_POLL_EVERY_N_CYCLES = 4
        const val STFT_POLL_CYCLE_OFFSET = 2
        const val DIST_DTC_POLL_EVERY_N_CYCLES = 8
        const val DIST_DTC_POLL_CYCLE_OFFSET = 3

        private val ALL_ECU_PIDS: Set<ObdPid> = ObdPid.entries.toSet()
        private val PID_BY_COMMAND: Map<String, ObdPid> = ObdPid.entries.associateBy { it.command }
        private val PRIORITY_FAST_PIDS = listOf(ObdPid.VEHICLE_SPEED, ObdPid.ENGINE_RPM)
        private val SECONDARY_FAST_PIDS = listOf(ObdPid.THROTTLE_POS, ObdPid.ENGINE_LOAD, ObdPid.INTAKE_MAP, ObdPid.TIMING_ADVANCE)
        private val SLOW_PIDS = listOf(ObdPid.INTAKE_TEMP, ObdPid.MIL_STATUS, ObdPid.SHORT_FUEL_TRIM, ObdPid.DIST_SINCE_DTC)
    }
}
