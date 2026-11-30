package tools.hulauncher.domain

import androidx.compose.runtime.Immutable

@Immutable
data class FmStationInfo(
    val freqTenths: Int,
    val fullName: String,
    val shortLabel: String
)

/**
 * Verified offline directory of active Kemerovo city FM broadcast transmitters (87.5–108.0 MHz),
 * plus sanitized per-frequency custom station labels. Zero Android dependencies.
 */
object KemerovoFmDirectory {
    const val MAX_CUSTOM_LABEL_LEN = 12
    const val MAX_CUSTOM_LABELS = 16

    val KEMEROVO_STATIONS: List<FmStationInfo> = listOf(
        FmStationInfo(876, "Радио Мир", "Мир"),
        FmStationInfo(880, "Европа Плюс", "Европа+"),
        FmStationInfo(884, "Love Radio", "Love FM"),
        FmStationInfo(888, "Дорожное радио", "Дорожное"),
        FmStationInfo(892, "Радио Дача", "Дача"),
        FmStationInfo(898, "Комсомольская правда", "Радио КП"),
        FmStationInfo(902, "Новое Радио", "Новое"),
        FmStationInfo(906, "Вести FM", "Вести FM"),
        FmStationInfo(910, "Кузбасс FM", "Кузбасс"),
        FmStationInfo(915, "Серебряный Дождь", "Сер.Дождь"),
        FmStationInfo(921, "Радио Рекорд", "Рекорд"),
        FmStationInfo(927, "Like FM", "Like FM"),
        FmStationInfo(938, "Детское радио", "Детское"),
        FmStationInfo(1006, "Радио Energy (NRJ)", "NRJ"),
        FmStationInfo(1010, "Апекс-Радио", "Апекс"),
        FmStationInfo(1018, "DFM", "DFM"),
        FmStationInfo(1023, "Радио Маяк", "Маяк"),
        FmStationInfo(1028, "Радио Ваня", "Ваня"),
        FmStationInfo(1033, "Радио Шансон", "Шансон"),
        FmStationInfo(1037, "Радио России / Кузбасс", "Р.России"),
        FmStationInfo(1043, "Радио ВЕРА", "Вера"),
        FmStationInfo(1048, "Русское Радио", "Русское"),
        FmStationInfo(1053, "Авторадио", "Авторадио"),
        FmStationInfo(1058, "Пи FM", "Пи FM"),
        FmStationInfo(1062, "Радио Гордость", "Гордость"),
        FmStationInfo(1067, "НАШЕ Радио", "Наше"),
        FmStationInfo(1073, "Хит FM", "Хит FM"),
        FmStationInfo(1079, "Ретро FM", "Ретро FM")
    )

    private val stationByTenths: Map<Int, FmStationInfo> = buildMap(KEMEROVO_STATIONS.size + 1) {
        for (station in KEMEROVO_STATIONS) {
            put(station.freqTenths, station)
        }
        // Adjacent 103.8 MHz step alias for Радио России / Кузбасс (103.7 MHz)
        put(1038, FmStationInfo(1038, "Радио России / Кузбасс", "Р.России"))
    }

    fun lookupStation(freqTenths: Int): FmStationInfo? = stationByTenths[freqTenths]

    fun resolveChipLabel(freqTenths: Int, customLabels: Map<Int, String> = emptyMap()): String? {
        if (freqTenths !in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS) return null
        return sanitizeCustomLabel(customLabels[freqTenths]) ?: stationByTenths[freqTenths]?.shortLabel
    }

    fun resolveHeaderLabel(freqTenths: Int, customLabels: Map<Int, String> = emptyMap()): String? {
        if (freqTenths !in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS) return null
        return sanitizeCustomLabel(customLabels[freqTenths]) ?: stationByTenths[freqTenths]?.fullName
    }

    fun sanitizeCustomLabel(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        val maxSkip = minOf(raw.length, 256)
        var start = 0
        while (start < maxSkip && (raw[start].isWhitespace() || raw[start].category == CharCategory.SPACE_SEPARATOR)) start++
        if (start >= raw.length) return null
        val rawEnd = minOf(raw.length, start + 64)
        val endBound = if (rawEnd < raw.length && raw[rawEnd - 1].isHighSurrogate() && raw[rawEnd].isLowSurrogate()) {
            rawEnd + 1
        } else {
            rawEnd
        }
        val sb = StringBuilder(minOf(endBound - start, MAX_CUSTOM_LABEL_LEN))
        var i = start
        while (i < endBound) {
            val ch = raw[i]
            when {
                ch.isHighSurrogate() -> {
                    if (i + 1 < endBound && raw[i + 1].isLowSurrogate()) {
                        val next = raw[i + 1]
                        val cp = Character.toCodePoint(ch, next)
                        val type = Character.getType(cp)
                        when {
                            isUnicodeNoncharacter(cp) ||
                                cp in 0xE0100..0xE01EF ||
                                type == Character.FORMAT.toInt() ||
                                type == Character.CONTROL.toInt() ||
                                type == Character.LINE_SEPARATOR.toInt() ||
                                type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                                type == Character.PRIVATE_USE.toInt() ||
                                type == Character.SURROGATE.toInt() -> Unit
                            type == Character.SPACE_SEPARATOR.toInt() -> {
                                if (sb.isNotEmpty() && sb[sb.length - 1] != ' ') sb.append(' ')
                            }
                            else -> sb.append(ch).append(next)
                        }
                        i += 2
                    } else {
                        i++
                    }
                }
                ch.isLowSurrogate() -> i++
                ch.isISOControl() ||
                    ch == '|' ||
                    ch == '=' ||
                    ch == '\u034F' ||
                    isUnicodeNoncharacter(ch.code) ||
                    ch.category == CharCategory.FORMAT ||
                    ch.category == CharCategory.LINE_SEPARATOR ||
                    ch.category == CharCategory.PARAGRAPH_SEPARATOR ||
                    ch.category == CharCategory.PRIVATE_USE -> i++
                ch.category == CharCategory.SPACE_SEPARATOR -> {
                    if (sb.isNotEmpty() && sb[sb.length - 1] != ' ') sb.append(' ')
                    i++
                }
                else -> {
                    sb.append(ch)
                    i++
                }
            }
        }
        val trimmed = sb.toString().trim()
        var end = minOf(trimmed.length, MAX_CUSTOM_LABEL_LEN)
        if (end > 0 && end < trimmed.length && trimmed[end - 1].isHighSurrogate()) {
            end--
        }
        val candidate = trimmed.substring(0, end).trim()
        if (candidate.isEmpty() || !hasVisibleCodePoint(candidate)) return null
        return candidate
    }

    private fun isUnicodeNoncharacter(cp: Int): Boolean =
        cp in 0xFDD0..0xFDEF || (cp and 0xFFFF) >= 0xFFFE

    private fun hasVisibleCodePoint(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val type = Character.getType(cp)
            if (cp != 0x2800 &&
                cp != 0x3164 &&
                cp != 0xFFA0 &&
                cp != 0x115F &&
                cp != 0x1160 &&
                type != Character.SPACE_SEPARATOR.toInt() &&
                type != Character.NON_SPACING_MARK.toInt() &&
                type != Character.ENCLOSING_MARK.toInt() &&
                type != Character.COMBINING_SPACING_MARK.toInt()
            ) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    fun sanitizeCustomLabelsMap(raw: Map<Int, String>): Map<Int, String> {
        if (raw.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Int, String>(minOf(raw.size, MAX_CUSTOM_LABELS))
        for ((freqTenths, label) in raw) {
            if (result.size >= MAX_CUSTOM_LABELS) break
            if (freqTenths !in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS) continue
            val clean = sanitizeCustomLabel(label) ?: continue
            result[freqTenths] = clean
        }
        return result
    }
}
