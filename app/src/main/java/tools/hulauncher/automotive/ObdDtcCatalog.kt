package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable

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
    private val SYSTEM_PREFIXES = charArrayOf('P', 'C', 'B', 'U')
    private val HEX_CHARS = "0123456789ABCDEF"
    private val ERROR_TOKENS = listOf(
        "NO DATA", "UNABLE TO CONNECT", "BUS INIT", "CAN ERROR", "STOPPED", "ERROR", "SEARCHING"
    )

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
        val code = rawCode.trim().uppercase()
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
     * Parses raw ELM327 Mode 03 response (single-frame, KWP2000, or ISO-TP multi-frame `0:` / `1:`)
     * into deduplicated [DtcEntry] items sorted by severity (CRITICAL -> WARN -> INFO), then code.
     * Returns `null` on adapter/bus error (e.g. NO DATA, negative response `7F 03 xx`), or empty list
     * when ECU confirms zero stored DTCs (`43 00` / `43 00 00`).
     */
    fun parseMode03Response(rawResponse: String?): List<DtcEntry>? {
        if (rawResponse.isNullOrBlank()) return null
        val upper = rawResponse.uppercase()
        for (err in ERROR_TOKENS) {
            if (upper.contains(err)) return null
        }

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

    private fun extractMode03PayloadBytes(upper: String): IntArray? {
        val lines = upper.replace('>', '\n').replace('\r', '\n').split('\n')
        val out = ArrayList<Int>(16)
        var sawPositive43 = false
        var inIsoTpSequence = false
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val isIsoTpSeqLine = line.length >= 2 && line[0] in '0'..'F' && line[1] == ':'
            val stripped = if (isIsoTpSeqLine) line.substring(2).trim() else line
            val bytes = parseHexBytes(stripped) ?: continue
            if (bytes.isEmpty()) continue
            // Reject negative response 7F 03 xx
            if (bytes.size >= 2 && bytes[0] == 0x7F && bytes[1] == 0x03) return null
            // ISO-TP length header line (e.g. "00A" or single non-0x43 byte) — skip cleanly
            if (!isIsoTpSeqLine && bytes.size == 1 && bytes[0] != 0x43 && !sawPositive43) continue
            if (isIsoTpSeqLine && inIsoTpSequence) {
                for (b in bytes) out.add(b)
                continue
            }
            val idx43 = findMode03Start(bytes)
            if (idx43 < 0) continue
            sawPositive43 = true
            inIsoTpSequence = isIsoTpSeqLine
            // CAN ISO 15765-4 encodes DTC count byte right after 0x43 when remaining length is odd
            // (e.g., `43 02 01 33 03 00` = 1 count byte + 2*2 DTC bytes) or single zero byte `43 00`.
            val after43 = bytes.size - (idx43 + 1)
            val startOffset = when {
                after43 == 0 -> bytes.size
                after43 == 1 && bytes[idx43 + 1] == 0x00 -> bytes.size
                isIsoTpSeqLine && after43 >= 1 -> idx43 + 2
                (after43 % 2 == 1) && bytes[idx43 + 1] in 0..32 -> idx43 + 2
                else -> idx43 + 1
            }
            for (k in startOffset until bytes.size) out.add(bytes[k])
        }
        return if (sawPositive43) out.toIntArray() else null
    }

    private fun findMode03Start(bytes: IntArray): Int {
        // Check direct 0x43, 1-byte CAN PCI (0x02..0x07), or 3-byte KWP/ISO header (48 6B xx / 8x F1 xx)
        if (bytes[0] == 0x43) return 0
        if (bytes.size >= 2 && bytes[0] in 0x01..0x07 && bytes[1] == 0x43) return 1
        if (bytes.size >= 4 && bytes[3] == 0x43) return 3
        return -1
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
