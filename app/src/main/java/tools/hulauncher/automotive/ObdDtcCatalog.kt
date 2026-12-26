package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import java.util.Locale

enum class DtcSeverity(val labelRu: String) {
    INFO("Инфо"),
    WARN("Внимание"),
    CRITICAL("Критично")
}

@Immutable
data class DtcEntry(
    val code: String,
    val titleRu: String,
    val adviceRu: String,
    val severity: DtcSeverity,
    val isKnownCatalogCode: Boolean
)

/**
 * Pure-JVM read-only OBD-II Mode 03 DTC parser (SAE J2012 / ISO 15031-6) with offline Russian
 * trouble-code catalog covering generic powertrain, chassis, body, network, and Sirius D42/MR-140 codes.
 * Strictly read-only: NEVER emits Mode 04 clear commands.
 */
object ObdDtcCatalog {
    const val MAX_RESPONSE_CHARS = 8 * 1024
    private val SYSTEM_PREFIXES = charArrayOf('P', 'C', 'B', 'U')
    private val HEX_CHARS = "0123456789ABCDEF"
    private val FATAL_ERROR_TOKENS = listOf(
        "NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "DATA ERROR",
        "FB ERROR", "STOPPED", "LV RESET", "BUFFER FULL", "BUS BUSY", "ERROR"
    )
    private val WS_RE = Regex("""\s+""")

    private data class CatalogMeta(val titleRu: String, val adviceRu: String, val severity: DtcSeverity)

    private val CATALOG: Map<String, CatalogMeta> = mapOf(
        "P0100" to CatalogMeta("Неисправность цепи ДМРВ (MAF)", "Проверьте разъём и чистоту датчика расхода воздуха.", DtcSeverity.WARN),
        "P0105" to CatalogMeta("Неисправность датчика ДАД (MAP)", "Проверьте вакуумный шланг и проводку датчика давления во впуске.", DtcSeverity.WARN),
        "P0106" to CatalogMeta("Диапазон/характеристики ДАД (MAP)", "Возможен подсос воздуха во впускном коллекторе.", DtcSeverity.WARN),
        "P0110" to CatalogMeta("Цепь датчика температуры воздуха (IAT)", "Проверьте разъём датчика на патрубке воздушного фильтра.", DtcSeverity.INFO),
        "P0115" to CatalogMeta("Цепь датчика температуры ОЖ (ECT)", "Проверьте ДТОЖ и проводку; возможен трудный пуск в мороз.", DtcSeverity.CRITICAL),
        "P0117" to CatalogMeta("Низкий сигнал ДТОЖ (КЗ на массу)", "Возможна ложная индикация перегрева, проверьте проводку ДТОЖ.", DtcSeverity.CRITICAL),
        "P0118" to CatalogMeta("Высокий сигнал ДТОЖ (обрыв цепи)", "Проверьте разъём ДТОЖ; вентиляторы могут работать постоянно.", DtcSeverity.CRITICAL),
        "P0120" to CatalogMeta("Цепь датчика положения дросселя (TPS)", "Проверьте разъём дроссельной заслонки и чистку узла.", DtcSeverity.WARN),
        "P0128" to CatalogMeta("Термостат: ОЖ ниже рабочей температуры", "Вероятно заклинивание термостата в открытом положении.", DtcSeverity.WARN),
        "P0130" to CatalogMeta("Цепь датчика кислорода 1 (Банк 1)", "Проверьте разъём лямбда-зонда до катализатора.", DtcSeverity.WARN),
        "P0134" to CatalogMeta("Нет активности лямбда-зонда 1", "Проверьте нагрев и проводку первого датчика кислорода.", DtcSeverity.WARN),
        "P0135" to CatalogMeta("Неисправность подогрева лямбда-зонда 1", "Проверьте предохранитель и сопротивление нагревателя ДК1.", DtcSeverity.WARN),
        "P0141" to CatalogMeta("Неисправность подогрева лямбда-зонда 2", "Проверьте цепь подогрева датчика после катализатора.", DtcSeverity.INFO),
        "P0171" to CatalogMeta("Слишком бедная смесь (Банк 1)", "Проверьте подсос воздуха, давление топлива и форсунки.", DtcSeverity.WARN),
        "P0172" to CatalogMeta("Слишком богатая смесь (Банк 1)", "Проверьте ДК1, давление топлива и состояние свечей.", DtcSeverity.WARN),
        "P0201" to CatalogMeta("Обрыв/неисправность форсунки 1", "Проверьте разъём и сопротивление форсунки 1-го цилиндра.", DtcSeverity.CRITICAL),
        "P0202" to CatalogMeta("Обрыв/неисправность форсунки 2", "Проверьте разъём и сопротивление форсунки 2-го цилиндра.", DtcSeverity.CRITICAL),
        "P0203" to CatalogMeta("Обрыв/неисправность форсунки 3", "Проверьте разъём и сопротивление форсунки 3-го цилиндра.", DtcSeverity.CRITICAL),
        "P0204" to CatalogMeta("Обрыв/неисправность форсунки 4", "Проверьте разъём и сопротивление форсунки 4-го цилиндра.", DtcSeverity.CRITICAL),
        "P0217" to CatalogMeta("Перегрев двигателя", "НЕМЕДЛЕННО остановитесь, заглушите двигатель, проверьте ОЖ.", DtcSeverity.CRITICAL),
        "P0300" to CatalogMeta("Множественные пропуски зажигания", "Проверьте свечи, ВВ-провода, катушку и компрессию.", DtcSeverity.CRITICAL),
        "P0301" to CatalogMeta("Пропуски зажигания в цилиндре 1", "Проверьте свечу, провод, катушку и форсунку 1-го цилиндра.", DtcSeverity.CRITICAL),
        "P0302" to CatalogMeta("Пропуски зажигания в цилиндре 2", "Проверьте свечу, провод, катушку и форсунку 2-го цилиндра.", DtcSeverity.CRITICAL),
        "P0303" to CatalogMeta("Пропуски зажигания в цилиндре 3", "Проверьте свечу, провод, катушку и форсунку 3-го цилиндра.", DtcSeverity.CRITICAL),
        "P0304" to CatalogMeta("Пропуски зажигания в цилиндре 4", "Проверьте свечу, провод, катушку и форсунку 4-го цилиндра.", DtcSeverity.CRITICAL),
        "P0325" to CatalogMeta("Цепь датчика детонации", "Проверьте затяжку и проводку датчика детонации.", DtcSeverity.WARN),
        "P0335" to CatalogMeta("Неисправность датчика коленвала (ДПКВ)", "Риск внезапной остановки двигателя; проверьте ДПКВ и проводку.", DtcSeverity.CRITICAL),
        "P0340" to CatalogMeta("Неисправность датчика распредвала (ДПРВ)", "Проверьте разъём ДПРВ и метки ГРМ.", DtcSeverity.WARN),
        "P0341" to CatalogMeta("Сигнал ДПРВ вне диапазона", "Проверьте датчик фаз и состояние ремня ГРМ.", DtcSeverity.WARN),
        "P0400" to CatalogMeta("Неисправность системы EGR", "Проверьте клапан рециркуляции ОГ и каналы на нагар.", DtcSeverity.INFO),
        "P0404" to CatalogMeta("Заклинивание клапана EGR", "Очистите или замените клапан EGR.", DtcSeverity.WARN),
        "P0420" to CatalogMeta("Низкая эффективность катализатора", "Проверьте выпуск на подсос, состояние ДК2 и катализатора.", DtcSeverity.INFO),
        "P0443" to CatalogMeta("Цепь клапана продувки адсорбера", "Проверьте клапан EVAP и его разъём.", DtcSeverity.INFO),
        "P0500" to CatalogMeta("Нет сигнала датчика скорости (VSS)", "Проверьте датчик скорости на КПП и разъём.", DtcSeverity.WARN),
        "P0505" to CatalogMeta("Неисправность регулятора холостого хода", "Промойте дроссель и проверьте РХХ на подсос.", DtcSeverity.WARN),
        "P0560" to CatalogMeta("Нестабильное напряжение бортсети", "Проверьте клеммы АКБ, массу и генератор.", DtcSeverity.CRITICAL),
        "P0562" to CatalogMeta("Низкое напряжение бортсети (<11.5 В)", "Проверьте зарядку генератора, ремень и АКБ.", DtcSeverity.CRITICAL),
        "P0563" to CatalogMeta("Высокое напряжение бортсети (>15.5 В)", "Неисправен регулятор напряжения генератора — риск для ЭБУ.", DtcSeverity.CRITICAL),
        "P0601" to CatalogMeta("Ошибка контрольной суммы памяти ЭБУ", "Требуется диагностика ЭБУ на СТО.", DtcSeverity.CRITICAL),
        "P0700" to CatalogMeta("Запрос MIL от блока АКПП (TCM)", "Считайте ошибки контроллера трансмиссии на СТО.", DtcSeverity.WARN),
        "C0035" to CatalogMeta("Датчик скорости переднего левого колеса (ABS)", "Проверьте проводку и ступичное кольцо ABS.", DtcSeverity.WARN),
        "B0001" to CatalogMeta("Цепь фронтальной подушки водителя (SRS)", "Проверьте часовую пружину и разъёмы SRS на СТО.", DtcSeverity.CRITICAL),
        "U0100" to CatalogMeta("Потеря связи с ЭБУ двигателя (CAN)", "Проверьте шину CAN, питание и массу ЭБУ.", DtcSeverity.CRITICAL),
        "U0101" to CatalogMeta("Потеря связи с блоком КПП (TCM)", "Проверьте CAN-шину и разъём блока трансмиссии.", DtcSeverity.WARN)
    )

    /** Decodes a single 2-byte big-endian SAE J2012 DTC pair into canonical 5-char code, or null for 0x0000. */
    fun decodeDtcPair(b1: Int, b2: Int): String? {
        val hi = b1 and 0xFF
        val lo = b2 and 0xFF
        if (hi == 0 && lo == 0) return null
        val sysIdx = (hi ushr 6) and 0x03
        val d1 = (hi ushr 4) and 0x03
        val d2 = hi and 0x0F
        val d3 = (lo ushr 4) and 0x0F
        val d4 = lo and 0x0F
        return buildString(5) {
            append(SYSTEM_PREFIXES[sysIdx])
            append(HEX_CHARS[d1])
            append(HEX_CHARS[d2])
            append(HEX_CHARS[d3])
            append(HEX_CHARS[d4])
        }
    }

    /** Looks up an offline Russian description & severity for any valid SAE J2012 code. */
    fun lookup(rawCode: String): DtcEntry {
        val code = rawCode.trim().uppercase(Locale.ROOT)
        val meta = CATALOG[code]
        if (meta != null) {
            return DtcEntry(code, meta.titleRu, meta.adviceRu, meta.severity, isKnownCatalogCode = true)
        }
        val subsystem = when (code.firstOrNull()) {
            'P' -> "Силовой агрегат / двигатель"
            'C' -> "Шасси / тормозная система"
            'B' -> "Кузовная электроника / SRS"
            'U' -> "Сетевая шина CAN / связь"
            else -> "Неизвестная подсистема"
        }
        return DtcEntry(
            code = code,
            titleRu = "$subsystem ($code)",
            adviceRu = "Код отсутствует во встроенной базе; проверьте расшифровку по каталогу ЭБУ.",
            severity = if (code.startsWith("U")) DtcSeverity.WARN else DtcSeverity.INFO,
            isKnownCatalogCode = false
        )
    }

    /**
     * Parses raw ELM327 Mode 03 response (headerless, CAN SF/MF, 11-bit/29-bit CAN ATH1,
     * 3/4-byte KWP2000/ISO-9141 ATH1, or ATH0 ISO-TP `0:`/`1:`) into deduplicated [DtcEntry]
     * items sorted by severity (CRITICAL -> WARN -> INFO), then code.
     * Returns `null` on adapter/bus error or non-0x78 negative response `7F 03 xx`, or empty list
     * when ECU confirms zero stored DTCs (`43 00` / `43 00 00`).
     */
    fun parseMode03Response(rawResponse: String?): List<DtcEntry>? {
        if (rawResponse.isNullOrBlank() || rawResponse.length > MAX_RESPONSE_CHARS) return null
        val upper = rawResponse.uppercase(Locale.ROOT)
        val payloadBytes = extractMode03PayloadBytes(upper) ?: return null
        val codes = LinkedHashSet<String>()
        var i = 0
        while (i + 1 < payloadBytes.size) {
            val code = decodeDtcPair(payloadBytes[i], payloadBytes[i + 1])
            if (code != null) codes.add(code)
            i += 2
        }
        return codes.map { lookup(it) }
            .sortedWith(compareByDescending<DtcEntry> { it.severity.ordinal }.thenBy { it.code })
    }

    private class IsoTpBuffer(var expectedLen: Int, val data: ArrayList<Int> = ArrayList(16))

    private fun extractMode03PayloadBytes(upper: String): IntArray? {
        val lines = upper.replace('>', '\n').replace('\r', '\n').split('\n')
        val out = ArrayList<Int>(16)
        var sawPositive43 = false
        var ath0PendingLen = -1
        var ath0Buf: IsoTpBuffer? = null
        val canIsoTpBuffers = LinkedHashMap<String, IsoTpBuffer>()

        fun flushIsoTpBuffer(buf: IsoTpBuffer?): Boolean {
            if (buf == null || buf.data.isEmpty()) return true
            val limit = if (buf.expectedLen > 0) minOf(buf.data.size, buf.expectedLen) else buf.data.size
            if (limit >= 2 && buf.data[0] == 0x7F && buf.data[1] == 0x03) {
                return limit >= 3 && buf.data[2] == 0x78
            }
            if (buf.data[0] != 0x43) return true
            sawPositive43 = true
            appendCanMode03DtcBytes(buf.data, limit, out)
            return true
        }

        for (rawLine in lines) {
            val line = rawLine.trim { it == '\u0000' || it.isWhitespace() }.replace("\u0000", "")
            if (line.isEmpty()) continue
            if (isBenignStatusLine(line)) continue
            if (isFatalErrorLine(line)) return null

            // ATH0 ISO-TP sequence line (`0: ...`, `1: ...` .. `F: ...`)
            if (line.length >= 2 && line[1] == ':') {
                val seqNibble = hexNibble(line[0])
                if (seqNibble < 0) continue
                val bytes = parseHexBytes(line.substring(2).trim()) ?: continue
                if (seqNibble == 0) {
                    if (!flushIsoTpBuffer(ath0Buf)) return null
                    ath0Buf = IsoTpBuffer(expectedLen = ath0PendingLen)
                    ath0PendingLen = -1
                    for (b in bytes) ath0Buf.data.add(b)
                } else if (ath0Buf != null) {
                    for (b in bytes) ath0Buf.data.add(b)
                }
                continue
            }

            // ATH0 ISO-TP 3-hex-digit length header line (e.g. `00A`, `008`)
            if (line.length == 3 && isAllHex(line)) {
                if (!flushIsoTpBuffer(ath0Buf)) return null
                ath0Buf = null
                ath0PendingLen = line.toInt(16)
                continue
            }

            // Check CAN ATH1 header (11-bit `7E8..7EF` or 29-bit `18DAF1xx` / `18 DA F1 xx`)
            val canFrame = parseCanAth1Line(line)
            if (canFrame != null) {
                if (!flushIsoTpBuffer(ath0Buf)) return null
                ath0Buf = null; ath0PendingLen = -1
                val (ecuKey, frame) = canFrame
                val pci = frame[0]
                when {
                    pci in 0x01..0x07 -> {
                        if (1 + pci > frame.size) continue
                        val status = processCanSingleFramePayload(frame, 1, 1 + pci, out)
                        if (status < 0) return null
                        if (status > 0) sawPositive43 = true
                    }
                    (pci and 0xF0) == 0x10 && frame.size >= 3 -> {
                        if (!flushIsoTpBuffer(canIsoTpBuffers.remove(ecuKey))) return null
                        val totalLen = ((pci and 0x0F) shl 8) or frame[1]
                        val buf = IsoTpBuffer(expectedLen = totalLen)
                        for (k in 2 until frame.size) buf.data.add(frame[k])
                        canIsoTpBuffers[ecuKey] = buf
                    }
                    (pci and 0xF0) == 0x20 && frame.size >= 2 -> {
                        val buf = canIsoTpBuffers[ecuKey]
                        if (buf != null) {
                            for (k in 1 until frame.size) buf.data.add(frame[k])
                        }
                    }
                }
                continue
            }

            val bytes = parseHexBytes(line) ?: continue
            if (!flushIsoTpBuffer(ath0Buf)) return null
            ath0Buf = null

            // Single-byte ISO-TP length line (e.g. `0A`) or echoed `03`
            if (bytes.size == 1 && bytes[0] != 0x43) {
                if (!sawPositive43 && bytes[0] != 0x03) ath0PendingLen = bytes[0]
                continue
            }
            ath0PendingLen = -1

            // Headerless negative response `7F 03 <nrc>`
            if (bytes.size >= 2 && bytes[0] == 0x7F && bytes[1] == 0x03) {
                if (bytes.size >= 3 && bytes[2] == 0x78) continue
                return null
            }

            // Headerless CAN Single Frame PCI (`01..07` + `43` or `7F 03`)
            if (bytes[0] in 0x01..0x07 && 1 + bytes[0] <= bytes.size &&
                (bytes[1] == 0x43 || (bytes[0] >= 2 && bytes[1] == 0x7F && bytes.size >= 3 && bytes[2] == 0x03))
            ) {
                val status = processCanSingleFramePayload(bytes, 1, 1 + bytes[0], out)
                if (status < 0) return null
                if (status > 0) sawPositive43 = true
                continue
            }

            // KWP2000 / ISO 9141-2 / J1850 3-byte or 4-byte ATH1 header
            val kwpStatus = processKwpOrIso9141Frame(bytes, out)
            if (kwpStatus < 0) return null
            if (kwpStatus > 0) {
                sawPositive43 = true
                continue
            }

            // Direct headerless `43 ...` (truncate odd trailing byte per frame to preserve 2-byte DTC framing)
            if (bytes[0] == 0x43) {
                sawPositive43 = true
                val after43 = bytes.size - 1
                when {
                    after43 == 0 -> Unit
                    after43 == 1 && bytes[1] == 0x00 -> Unit
                    (after43 and 1) == 1 && bytes[1] in 0..32 -> {
                        val dtcBytes = minOf(after43 - 1, bytes[1] * 2) and 1.inv()
                        for (k in 0 until dtcBytes) out.add(bytes[2 + k])
                    }
                    else -> {
                        val dtcBytes = after43 and 1.inv()
                        for (k in 0 until dtcBytes) out.add(bytes[1 + k])
                    }
                }
            }
        }

        if (!flushIsoTpBuffer(ath0Buf)) return null
        for (buf in canIsoTpBuffers.values) {
            if (!flushIsoTpBuffer(buf)) return null
        }
        return if (sawPositive43) out.toIntArray() else null
    }

    private fun isBenignStatusLine(line: String): Boolean =
        line.startsWith("SEARCHING") ||
            (line.startsWith("BUS INIT") && line.endsWith("OK") && !line.contains("ERROR"))

    private fun isFatalErrorLine(line: String): Boolean {
        if (line == "?" || line.startsWith("BUS INIT")) return true
        for (err in FATAL_ERROR_TOKENS) {
            if (line.contains(err)) return true
        }
        return false
    }

    /** Returns -1 on fatal negative response, 0 on ignored/NRC-78, +1 on positive Mode 03 payload appended. */
    private fun processCanSingleFramePayload(bytes: IntArray, start: Int, end: Int, out: ArrayList<Int>): Int {
        val len = end - start
        if (len >= 2 && bytes[start] == 0x7F && bytes[start + 1] == 0x03) {
            return if (len >= 3 && bytes[start + 2] == 0x78) 0 else -1
        }
        if (bytes[start] != 0x43) return 0
        if (len >= 2) {
            val dtcCount = bytes[start + 1]
            val dtcBytes = minOf(len - 2, dtcCount * 2) and 1.inv()
            for (k in 0 until dtcBytes) out.add(bytes[start + 2 + k])
        }
        return 1
    }

    private fun appendCanMode03DtcBytes(data: List<Int>, limit: Int, out: ArrayList<Int>) {
        if (limit < 2) return
        val dtcCount = data[1]
        val dtcBytes = minOf(limit - 2, dtcCount * 2) and 1.inv()
        for (k in 0 until dtcBytes) out.add(data[2 + k])
    }

    /**
     * Parses strict 3-byte KWP/ISO-9141 (`48 6B xx`, `68 6B xx`, `41 6B xx`, `8x F1 xx`, `Cx F1 xx`)
     * or 4-byte KWP (`80 F1 xx <len>`, `C0 F1 xx <len>`) ATH1 frames, stripping trailing 1-byte
     * checksum without applying CAN DTC count-byte skipping.
     * Returns -1 on fatal 7F 03 negative response, 0 if not a valid KWP/ISO header, +1 on positive Mode 03.
     */
    private fun processKwpOrIso9141Frame(bytes: IntArray, out: ArrayList<Int>): Int {
        if (bytes.size < 4) return 0
        val b0 = bytes[0]
        val b1 = bytes[1]
        val serviceStart: Int
        val payloadEnd: Int
        when {
            (b0 == 0x48 || b0 == 0x68 || b0 == 0x41) && b1 == 0x6B -> {
                serviceStart = 3
                val rawAfterService = bytes.size - 4
                // ISO 9141 / J1850 Mode 03 payload is always 2*k bytes; odd trailing length indicates 1-byte checksum
                payloadEnd = if (bytes[3] == 0x43 && (rawAfterService and 1) == 1) bytes.size - 1 else bytes.size
            }
            (b0 in 0x81..0xBF || b0 in 0xC1..0xFF) && b1 == 0xF1 -> {
                val dataLen = b0 and 0x3F
                if (3 + dataLen > bytes.size) return 0
                serviceStart = 3
                payloadEnd = 3 + dataLen
            }
            (b0 == 0x80 || b0 == 0xC0) && b1 == 0xF1 && bytes.size >= 5 -> {
                val dataLen = bytes[3]
                if (dataLen < 1 || 4 + dataLen > bytes.size) return 0
                serviceStart = 4
                payloadEnd = 4 + dataLen
            }
            else -> return 0
        }
        val payloadLen = payloadEnd - serviceStart
        if (payloadLen >= 2 && bytes[serviceStart] == 0x7F && bytes[serviceStart + 1] == 0x03) {
            return if (payloadLen >= 3 && bytes[serviceStart + 2] == 0x78) 0 else -1
        }
        if (bytes[serviceStart] != 0x43) return 0
        val dtcBytes = (payloadEnd - (serviceStart + 1)) and 1.inv()
        for (k in 0 until dtcBytes) out.add(bytes[serviceStart + 1 + k])
        return 1
    }

    private fun parseCanAth1Line(line: String): Pair<String, IntArray>? {
        val tokens = line.split(WS_RE)
        if (tokens.size >= 2) {
            val first = tokens[0]
            if (is11BitEcuCanId(first) || is29BitEcuCanId(first)) {
                val rest = parseHexBytes(tokens.drop(1).joinToString("")) ?: return null
                return first to rest
            }
            if (tokens.size >= 5 && tokens[0] == "18" && tokens[1] == "DA" && tokens[2] == "F1" &&
                tokens[3].length == 2 && isAllHex(tokens[3])
            ) {
                val ecuKey = "18DAF1${tokens[3]}"
                val rest = parseHexBytes(tokens.drop(4).joinToString("")) ?: return null
                return ecuKey to rest
            }
            return null
        }
        // Compact ATH1 CAN line (no spaces): 3-char 11-bit ID or 8-char 29-bit ID followed by even hex bytes
        if (line.length >= 5 && is11BitEcuCanId(line.substring(0, 3)) && ((line.length - 3) and 1) == 0) {
            val rest = parseHexBytes(line.substring(3)) ?: return null
            return line.substring(0, 3) to rest
        }
        if (line.length >= 10 && is29BitEcuCanId(line.substring(0, 8)) && ((line.length - 8) and 1) == 0) {
            val rest = parseHexBytes(line.substring(8)) ?: return null
            return line.substring(0, 8) to rest
        }
        return null
    }

    private fun is11BitEcuCanId(tok: String): Boolean =
        tok.length == 3 && tok[0] == '7' && tok[1] == 'E' && (tok[2] == '8' || tok[2] == '9' || tok[2] in 'A'..'F')

    private fun is29BitEcuCanId(tok: String): Boolean =
        tok.length == 8 && tok.startsWith("18DAF1") && isAllHex(tok)

    private fun isAllHex(s: String): Boolean {
        for (i in 0 until s.length) if (hexNibble(s[i]) < 0) return false
        return true
    }

    private fun parseHexBytes(line: String): IntArray? {
        val compact = line.replace(" ", "")
        if (compact.isEmpty() || (compact.length and 1) != 0) return null
        val out = IntArray(compact.length / 2)
        for (i in out.indices) {
            val hi = hexNibble(compact[i * 2])
            val lo = hexNibble(compact[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = (hi shl 4) or lo
        }
        return out
    }

    private fun hexNibble(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'A'..'F' -> 10 + (ch.code - 'A'.code)
        else -> -1
    }
}
