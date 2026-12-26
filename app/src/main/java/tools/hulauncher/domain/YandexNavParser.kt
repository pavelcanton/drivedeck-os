package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale

@Immutable
data class NavInstruction(
    val icon: String, val distance: String, val streetOrAction: String,
    val eta: String = "", val sourcePackage: String = "",
    val remainingDistance: String = "", val remainingTime: String = "", val arrivalTime: String = ""
)

@Immutable
data class ParsedRouteTarget(
    val destLat: Double, val destLon: Double,
    val originLat: Double? = null, val originLon: Double? = null,
    val label: String = "", val shortLinkUrl: String? = null
)

sealed class NavParseResult {
    data class Maneuver(val instruction: NavInstruction) : NavParseResult()
    data object RouteFinished : NavParseResult()
    data object Ignored : NavParseResult()
}

/** Pure parser for Yandex Maps / Yandex Navigator Turn-by-Turn notifications (linear-time regexes, Locale.ROOT). */
object YandexNavParser {
    val NAV_PACKAGES: Set<String> = setOf(
        "ru.yandex.yandexmaps",
        "ru.yandex.yandexnavi",
        "ru.dublgis.dgismobile",
        "com.google.android.apps.maps",
        "net.osmand.plus",
        "net.osmand",
        "app.organicmaps",
        "app.comaps",
        "com.generalmagic.magicearth"
    )
    private const val MAX_INPUT_LEN = 512; private const val MAX_EXTRA_LINES = 8
    private const val MAX_RAW_EXTRA_LINES = 64; private const val MAX_EXTRA_SPLIT_PARTS = 64
    private const val WS = """[ \t\n\r\u00A0\u2009\u202F]*+"""
    private const val UB = """(?![а-яА-ЯёЁa-zA-Z0-9])"""
    private const val CLOCK_BODY = """(?<!\d:)(?:[01]?\d|2[0-3]):[0-5]\d(?!\d)(?!:\d)"""
    private const val D_RU = "[дД]"; private const val H_RU = """[чЧ](?:[аА][сС](?:[аА]|[оО][вВ])?)?"""; private const val M_RU = "[мМ][иИ][нН]"
    private const val D_EN = "[dD]"; private const val H_EN = """[hH](?:[rR][sS]?)?"""; private const val M_EN = "[mM][iI][nN][sS]?"
    private const val DURATION_BODY =
        """\d++${WS}(?:${D_RU}${UB}(?:${WS}\d++${WS}${H_RU}${UB})?+(?:${WS}\d++${WS}${M_RU}${UB})?+|${D_EN}${UB}(?:${WS}\d++${WS}${H_EN}${UB})?+(?:${WS}\d++${WS}${M_EN}${UB})?+|${H_RU}${UB}(?:${WS}\d++${WS}${M_RU}${UB})?+|${H_EN}${UB}(?:${WS}\d++${WS}${M_EN}${UB})?+|${M_RU}${UB}|${M_EN}${UB})"""
    private const val STRICT_DURATION_BODY =
        """\d++${WS}(?:${D_RU}${UB}(?:${WS}\d++${WS}${H_RU}${UB}(?:${WS}\d++${WS}${M_RU}${UB})?+|${WS}\d++${WS}${M_RU}${UB})|${D_EN}${UB}(?:${WS}\d++${WS}${H_EN}${UB}(?:${WS}\d++${WS}${M_EN}${UB})?+|${WS}\d++${WS}${M_EN}${UB})|${H_RU}${UB}(?:${WS}\d++${WS}${M_RU}${UB})?+|${H_EN}${UB}(?:${WS}\d++${WS}${M_EN}${UB})?+|${M_RU}${UB}|${M_EN}${UB})"""
    private const val DUR_LB = """(?<![\dA-Za-zА-Яа-яЁё])(?<!\d[:.,])"""
    private val DISTANCE_REGEX = Regex(
        """(?<![\dA-Za-zА-Яа-яЁё\-])(?<!\d[:.,])(\d{1,3}+(?:(?: \d{3}){1,2}+(?:[.,]\d++)?+${WS}(?:[кК][мМ]|[kK][mM])|\d*+(?:[.,]\d++)?+${WS}(?:[кК][мМ]|[мМ]|[kK][mM]|[mM]))(?![а-яА-ЯёЁa-zA-Z0-9/]))"""
    )
    private val ETA_SUB_REGEX = Regex("""${DUR_LB}($CLOCK_BODY|$DURATION_BODY)""")
    private val ETA_STRICT_REGEX = Regex("""${DUR_LB}($CLOCK_BODY|$STRICT_DURATION_BODY)""")
    private val ARRIVAL_CLOCK_REGEX = Regex("""(?<!\d)($CLOCK_BODY)""")
    private val DURATION_SUB_REGEX = Regex("""${DUR_LB}($DURATION_BODY)""")
    private val DURATION_STRICT_REGEX = Regex("""${DUR_LB}($STRICT_DURATION_BODY)""")

    // Pair(keyword, requireTrailingBoundary) — stem "маршрут заверш" allows Russian inflections
    private val FINISH_KEYWORDS = listOf(
        "вы приехали" to true, "вы прибыли" to true, "маршрут заверш" to false,
        "точка назначения" to true, "arrived" to true, "destination reached" to true
    )

    private val SPAM_KEYWORDS = listOf(
        "работают в фоне" to true, "работает в фоне" to true, "запустите навигац" to false,
        "яндекс карты актив" to false, "яндекс навигатор актив" to false, "поиск спутников" to true,
        "загрузка карт" to false, "обновление карт" to false, "оцените" to true, "скидк" to false,
        "акция" to true, "скидка на заправк" to false, "кэшбэк на заправк" to false,
        "яндекс заправк" to false, "оплата заправк" to false, "парковк рядом" to false, "погода" to true
    )

    fun parse(
        packageName: String, title: String?, text: String?,
        subText: String? = null, extraLines: List<String> = emptyList()
    ): NavParseResult {
        if (packageName !in NAV_PACKAGES) return NavParseResult.Ignored
        val cleanTitle = normalizeField(title)
        val cleanText = if (text === title) cleanTitle else normalizeField(text)
        val cleanSub = if (subText === title) cleanTitle else normalizeField(subText)
        val cleanExtras = normalizeExtraLines(extraLines)
        if (cleanTitle.isEmpty() && cleanText.isEmpty() && cleanExtras.isEmpty()) return NavParseResult.Ignored
        val lowerTitle = letterLowerOrEmpty(cleanTitle)
        val lowerText = if (cleanText == cleanTitle) lowerTitle else letterLowerOrEmpty(cleanText)
        val lowerSub = if (cleanSub == cleanTitle) lowerTitle else letterLowerOrEmpty(cleanSub)
        var anyLetterExtra = false
        val lowerExtras = if (cleanExtras.isEmpty()) emptyList() else cleanExtras.map {
            letterLowerOrEmpty(it).also { l -> if (l.isNotEmpty()) anyLetterExtra = true }
        }
        val activeLowerExtras = if (anyLetterExtra) lowerExtras else emptyList()
        if (containsAnyTaggedKeyword(lowerTitle, if (lowerText === lowerTitle) "" else lowerText, if (lowerSub === lowerTitle) "" else lowerSub, activeLowerExtras, FINISH_KEYWORDS)) return NavParseResult.RouteFinished
        val strippedTitle = stripStreetNamesCleanLower(lowerTitle)
        val strippedText = if (lowerText == lowerTitle) strippedTitle else stripStreetNamesCleanLower(lowerText)
        val strippedSub = if (lowerSub == lowerTitle) strippedTitle else stripStreetNamesCleanLower(lowerSub)
        val strippedExtras = if (!anyLetterExtra) emptyList() else lowerExtras.map(::stripStreetNamesCleanLower)
        if (containsAnyTaggedKeyword(strippedTitle, if (strippedText === strippedTitle) "" else strippedText, if (strippedSub === strippedTitle) "" else strippedSub, strippedExtras, SPAM_KEYWORDS)) return NavParseResult.Ignored

        var distanceFromExtraIdx = -1
        val titleDistMatch = if (lowerTitle.isEmpty()) null else findDistanceMatch(cleanTitle)
        val textDistMatch = if (titleDistMatch == null && lowerText.isNotEmpty() && cleanText != cleanTitle) findDistanceMatch(cleanText) else null
        var extraDistMatch: MatchResult? = null
        if (titleDistMatch == null && textDistMatch == null && activeLowerExtras.isNotEmpty()) {
            for (i in cleanExtras.indices) {
                if (activeLowerExtras[i].isEmpty()) continue
                val found = findDistanceMatch(cleanExtras[i])
                if (found != null) { extraDistMatch = found; distanceFromExtraIdx = i; break }
            }
        }
        val distance = (titleDistMatch ?: textDistMatch ?: extraDistMatch)?.groupValues?.get(1)?.trim().orEmpty()

        var icon = resolveManeuverIconFromStripped(strippedTitle)
        if (icon == "➤" && strippedText !== strippedTitle) icon = resolveManeuverIconFromStripped(strippedText)
        if (icon == "➤" && strippedSub !== strippedTitle) icon = resolveManeuverIconFromStripped(strippedSub)
        if (icon == "➤") {
            for (s in strippedExtras) {
                val c = resolveManeuverIconFromStripped(s); if (c != "➤") { icon = c; break }
            }
        }
        if (icon == "➤" && distance.isEmpty()) return NavParseResult.Ignored

        val titleNoDist = if (titleDistMatch != null) removeMatchRange(cleanTitle, titleDistMatch.range) else cleanTitle
        val textNoDist = when {
            textDistMatch != null -> removeMatchRange(cleanText, textDistMatch.range)
            titleDistMatch != null && cleanText == cleanTitle -> titleNoDist
            titleDistMatch != null -> stripMirroredManeuverDistance(cleanText, cleanTitle, strippedText, distance)
            else -> cleanText
        }
        val subEta = findEta(cleanSub, allowBareDay = true)
        val eta = (subEta ?: findEta(textNoDist, false) ?: findEta(titleNoDist, false) ?: firstMatch(cleanExtras) { findEta(it, false) }).orEmpty()
        val arrivalTime = (findArrivalClock(cleanSub) ?: firstMatch(cleanExtras, ::findArrivalClock) ?: findArrivalClock(textNoDist) ?: findArrivalClock(titleNoDist)).orEmpty()
        val remainingTime = ((if (subEta != null && ':' !in subEta) subEta else findDuration(cleanSub, allowBareDay = true))
            ?: firstMatch(cleanExtras) { findDuration(it, false) } ?: findDuration(textNoDist, false) ?: findDuration(titleNoDist, false)).orEmpty()
        val remainingDistance = if (cleanSub == cleanTitle && titleDistMatch != null) distance else extractRemainingDistance(
            distance, cleanTitle, cleanText, cleanSub, cleanExtras, strippedExtras, titleNoDist, textNoDist, distanceFromExtraIdx
        )

        val primaryText = when {
            cleanText.isNotEmpty() && cleanText != distance -> cleanText
            cleanTitle.isNotEmpty() && cleanTitle != distance -> titleNoDist.trim(' ', '·', '•', '-', ',')
            cleanExtras.isNotEmpty() -> cleanExtras.firstOrNull { it != distance } ?: cleanExtras[0]
            else -> "Двигайтесь по маршруту"
        }.ifEmpty { "Двигайтесь по маршруту" }

        return NavParseResult.Maneuver(NavInstruction(icon, distance.ifEmpty { "Скоро" }, primaryText, eta, packageName, remainingDistance, remainingTime, arrivalTime))
    }
    fun shouldClearOnNotificationRemoved(activeNavKey: String?, removedKey: String?): Boolean =
        activeNavKey != null && removedKey != null && activeNavKey == removedKey

    private val STREET_PREFIX_MARKERS = arrayOf("ул", "пр", "пер", "бул", "пл", "шоссе", "наб", "ш.", "ш ")
    private val STREET_SUFFIX_MARKERS = arrayOf("улиц", "проспект", "переул", "шоссе", "бульвар", "площад", "набережн")
    private val SUFFIX_STOPWORD_PREFIXES = arrayOf(
        "поверн", "держит", "возьмит", "съезд", "разворот", "кругов",
        "направо", "налево", "справа", "слева", "правее", "левее", "прямо", "затем", "далее", "через"
    )
    private val STREET_PREFIX_REGEX = Regex(
        """(?:^|[\s,•·\-])(?:ул\.?+|улиц(?:ей|[аеуыой])?+|пр-?+т\.?+|пр\.?+|проспект[аеу]?+|пер\.?+|переул[а-яё]++|бул\.?+|бульвар[аеу]?+|пл\.?+|площад[ьие]|ш\.?+|шоссе|наб\.?+|набережн(?:ая|ой|ую|ые)?+)(?:\s++(?!(?:поверн|держит|возьмит|съезд|разворот|кругов|направо|налево|справа|слева|правее|левее|прямо|затем|далее|через))[а-яёa-z0-9\-\.]++){1,3}+"""
    )
    private val STREET_SUFFIX_WORD_REGEX = Regex(
        """(?<![а-яёa-z0-9\-])(?:улиц(?:ей|[аеуыой])?|проспект[аеу]?|переул[а-яё]++|шоссе|бульвар[аеу]?|площад[ьие]|набережн(?:ая|ой|ую|ые)?)(?=$|[\s,•·\-])"""
    )
    private val WORD_RIGHT_REGEX = Regex("""\bright\b""")
    private val WORD_LEFT_REGEX = Regex("""\bleft\b""")

    private fun isDistTail(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in 'а'..'я' || c in 'А'..'Я' || c == 'ё' || c == 'Ё' || c in '0'..'9' || c == '/'
    private fun hasDigitAndDurationUnit(s: String): Boolean {
        var hasDigit = false; var hasUnit = false
        for (i in 0 until s.length) {
            val ch = s[i]
            if (!hasDigit && ch in '0'..'9') hasDigit = true
            if (!hasUnit && (ch == 'м' || ch == 'М' || ch == 'm' || ch == 'M' || ch == 'ч' || ch == 'Ч' || ch == 'h' || ch == 'H' || ch == 'д' || ch == 'Д' || ch == 'd' || ch == 'D')) hasUnit = true
            if (hasDigit && hasUnit) return true
        }
        return false
    }

    private fun findDistanceMatch(s: String): MatchResult? {
        val n = s.length
        for (i in 0 until n) {
            val ch = s[i]
            if ((ch == 'м' || ch == 'М' || ch == 'm' || ch == 'M') && (i + 1 >= n || !isDistTail(s[i + 1]))) {
                var j = i - 1
                if (j >= 0 && (s[j] == 'к' || s[j] == 'К' || s[j] == 'k' || s[j] == 'K')) j--
                while (j >= 0 && (s[j] == ' ' || s[j] == '\t' || s[j] == '\n' || s[j] == '\r' || isUnicodeHorizontalSpace(s[j]))) j--
                if (j >= 0 && s[j] in '0'..'9') {
                    while (j > 0 && (s[j - 1] in '0'..'9' || s[j - 1] == '.' || s[j - 1] == ',' || s[j - 1] == ' ')) j--
                    val m = DISTANCE_REGEX.find(s, j)
                    if (m != null && m.range.last == i && m.groupValues[1].trim().isNotEmpty()) return m
                }
            }
        }
        return null
    }
    private fun findDistance(s: String): String? = findDistanceMatch(s)?.groupValues?.get(1)?.trim()
    private fun removeMatchRange(s: String, range: IntRange): String = buildString(s.length) {
        append(s, 0, range.first); append(' ')
        if (range.last + 1 < s.length) append(s, range.last + 1, s.length)
    }
    private fun stripFirstDistanceToken(s: String, targetDistance: String): String {
        val m = findDistanceMatch(s) ?: return s
        return if (m.groupValues[1].trim() == targetDistance) removeMatchRange(s, m.range) else s
    }

    private fun stripMirroredManeuverDistance(
        text: String, cleanTitle: String, strippedText: String, distance: String
    ): String {
        if (text.isEmpty() || distance.isEmpty()) return text
        if (text == cleanTitle || text == distance) return stripFirstDistanceToken(text, distance)
        val m = findDistanceMatch(text) ?: return text
        return if (m.groupValues[1].trim() == distance && resolveManeuverIconFromStripped(strippedText) != "➤") {
            removeMatchRange(text, m.range)
        } else text
    }

    private fun Regex.findTrimmedGroup1(s: String): String? {
        val m = find(s) ?: return null
        val t = m.groupValues[1].trim()
        return t.ifEmpty { null }
    }
    private fun findArrivalClock(s: String): String? =
        if (s.length < 4 || s.indexOf(':') < 0) null else ARRIVAL_CLOCK_REGEX.findTrimmedGroup1(s)
    private fun findDuration(s: String, allowBareDay: Boolean): String? =
        if (s.isEmpty() || !hasDigitAndDurationUnit(s)) null
        else (if (allowBareDay) DURATION_SUB_REGEX else DURATION_STRICT_REGEX).findTrimmedGroup1(s)
    private fun findEta(s: String, allowBareDay: Boolean): String? =
        if (s.isEmpty() || (s.indexOf(':') < 0 && !hasDigitAndDurationUnit(s))) null
        else (if (allowBareDay) ETA_SUB_REGEX else ETA_STRICT_REGEX).findTrimmedGroup1(s)

    private fun firstMatch(lines: List<String>, finder: (String) -> String?): String? {
        for (line in lines) finder(line)?.let { return it }; return null
    }

    private fun extractRemainingDistance(
        distance: String, cleanTitle: String, cleanText: String, cleanSub: String,
        cleanExtras: List<String>, strippedExtras: List<String>,
        titleNoDist: String, textNoDist: String, distanceFromExtraIdx: Int
    ): String {
        findDistance(cleanSub)?.let { return it }
        if (distance.isEmpty()) return ""
        for (i in cleanExtras.indices) {
            val rawLine = cleanExtras[i]
            val candidateLine = when {
                i == distanceFromExtraIdx || rawLine == cleanTitle || rawLine == cleanText ->
                    stripFirstDistanceToken(rawLine, distance)
                else -> {
                    val m = findDistanceMatch(rawLine)
                    if (m != null && m.groupValues[1].trim() == distance &&
                        resolveManeuverIconFromStripped(strippedExtras.getOrElse(i) { "" }) != "➤"
                    ) removeMatchRange(rawLine, m.range) else rawLine
                }
            }
            findDistance(candidateLine)?.let { return it }
        }
        findDistance(textNoDist)?.let { return it }
        findDistance(titleNoDist)?.let { return it }
        return ""
    }

    private fun normalizeExtraLines(extraLines: List<String>): List<String> {
        if (extraLines.isEmpty()) return emptyList()
        val out = ArrayList<String>(minOf(extraLines.size, MAX_EXTRA_LINES))
        val rawLimit = minOf(extraLines.size, MAX_RAW_EXTRA_LINES)
        var splitParts = 0
        for (idx in 0 until rawLimit) {
            if (out.size >= MAX_EXTRA_LINES || splitParts >= MAX_EXTRA_SPLIT_PARTS) break
            val bounded = truncateUtf16(extraLines[idx], MAX_INPUT_LEN)
            var start = 0; val len = bounded.length
            while (start <= len && out.size < MAX_EXTRA_LINES && splitParts < MAX_EXTRA_SPLIT_PARTS) {
                var end = start
                while (end < len && bounded[end] != '\n' && bounded[end] != '\r') end++
                splitParts++
                if (end > start) {
                    val clean = normalizeField(if (start == 0 && end == len) bounded else bounded.substring(start, end))
                    if (clean.isNotEmpty()) out.add(clean)
                }
                start = end + 1
            }
        }
        return out
    }

    private fun normalizeField(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val bounded = truncateUtf16(raw, MAX_INPUT_LEN)
        if (bounded.all { it in ' '..'~' || it in '\u0400'..'\u04FF' }) {
            val t = bounded.trim(); return if (t.isEmpty() || !hasVisibleCodePoint(t)) "" else t
        }
        val sb = StringBuilder(bounded.length)
        var i = 0
        while (i < bounded.length) {
            val ch = bounded[i]
            when {
                ch in ' '..'~' || ch in '\u0400'..'\u04FF' -> { sb.append(ch); i++ }
                ch.isHighSurrogate() -> {
                    if (i + 1 < bounded.length && bounded[i + 1].isLowSurrogate()) {
                        val cp = Character.toCodePoint(ch, bounded[i + 1])
                        if (!isStrippedCodePoint(cp)) sb.append(ch).append(bounded[i + 1])
                        i += 2
                    } else i++
                }
                ch.isLowSurrogate() || (ch != '\n' && ch != '\t' && Character.isISOControl(ch)) || isStrippedCodePoint(ch.code) -> i++
                ch >= '\u00A0' && isUnicodeHorizontalSpace(ch) -> { sb.append(' '); i++ }
                else -> { sb.append(ch); i++ }
            }
        }
        val trimmed = sb.toString().trim()
        return if (trimmed.isEmpty() || !hasVisibleCodePoint(trimmed)) "" else trimmed
    }

    private fun isWordBoundaryChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'а'..'я' || ch == 'ё' || ch in '0'..'9'

    private fun containsWithBoundaries(text: String, kw: String, requireTrailing: Boolean): Boolean {
        if (text.isEmpty()) return false
        var pos = 0
        while (true) {
            val idx = text.indexOf(kw, pos)
            if (idx < 0) return false
            val leadOk = idx == 0 || !isWordBoundaryChar(text[idx - 1])
            val end = idx + kw.length
            val trailOk = !requireTrailing || end >= text.length || !isWordBoundaryChar(text[end])
            if (leadOk && trailOk) return true
            pos = idx + 1
        }
    }

    private fun containsAnyTaggedKeyword(
        a: String, b: String, c: String, extras: List<String>, keywords: List<Pair<String, Boolean>>
    ): Boolean {
        for ((kw, trail) in keywords) {
            if (containsWithBoundaries(a, kw, trail) || containsWithBoundaries(b, kw, trail) ||
                containsWithBoundaries(c, kw, trail) || extras.any { containsWithBoundaries(it, kw, trail) }
            ) return true
        }
        return false
    }

    private fun containsMarker(text: String, markers: Array<String>): Boolean {
        for (m in markers) if (text.contains(m)) return true
        return false
    }

    private fun isStreetWordChar(ch: Char): Boolean =
        ch in 'а'..'я' || ch == 'ё' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-'

    private fun isSuffixStopword(word: String): Boolean {
        if (word == "на" || word == "по" || word == "в" || word == "к") return true
        for (prefix in SUFFIX_STOPWORD_PREFIXES) if (word.startsWith(prefix)) return true
        return false
    }

    private fun stripStreetSuffixesCleanLower(text: String): String {
        if (!containsMarker(text, STREET_SUFFIX_MARKERS)) return text
        var matches = STREET_SUFFIX_WORD_REGEX.find(text) ?: return text
        val sb = StringBuilder(text.length)
        var cursor = 0
        while (true) {
            val mStart = matches.range.first
            val mEnd = matches.range.last + 1
            var cutStart = mStart; var scan = mStart; var wordsTaken = 0
            while (wordsTaken < 3 && scan > cursor) {
                var wsEnd = scan
                while (wsEnd > cursor && text[wsEnd - 1].isWhitespace()) wsEnd--
                if (wsEnd == scan) break
                var wStart = wsEnd
                while (wStart > cursor && isStreetWordChar(text[wStart - 1])) wStart--
                if (wStart == wsEnd || (wStart > 0 && isStreetWordChar(text[wStart - 1]))) break
                if (isSuffixStopword(text.substring(wStart, wsEnd))) break
                cutStart = wStart; scan = wStart; wordsTaken++
            }
            if (wordsTaken > 0 && cutStart >= cursor) {
                sb.append(text, cursor, cutStart).append(' ')
                cursor = mEnd
            }
            matches = matches.next() ?: break
        }
        return if (cursor == 0) text else sb.append(text, cursor, text.length).toString()
    }

    private fun stripStreetNamesCleanLower(cleanLower: String): String {
        if (cleanLower.isEmpty()) return cleanLower
        val afterPrefix = if (containsMarker(cleanLower, STREET_PREFIX_MARKERS)) {
            cleanLower.replace(STREET_PREFIX_REGEX, " ")
        } else cleanLower
        return stripStreetSuffixesCleanLower(afterPrefix)
    }

    private fun resolveManeuverIconFromStripped(cleaned: String): String {
        if (cleaned.isEmpty()) return "➤"
        return when {
            cleaned.contains("разворот") || cleaned.contains("u-turn") -> "↶"
            cleaned.contains("кругов") || cleaned.contains("кольц") || cleaned.contains("roundabout") -> "⟲"
            cleaned.contains("правее") || cleaned.contains("keep right") || cleaned.contains("slight right") -> "↗"
            cleaned.contains("левее") || cleaned.contains("keep left") || cleaned.contains("slight left") -> "↖"
            cleaned.contains("направо") || cleaned.contains("справа") || cleaned.contains("turn right") || (cleaned.contains("right") && WORD_RIGHT_REGEX.containsMatchIn(cleaned)) -> "↱"
            cleaned.contains("налево") || cleaned.contains("слева") || cleaned.contains("turn left") || (cleaned.contains("left") && WORD_LEFT_REGEX.containsMatchIn(cleaned)) -> "↰"
            cleaned.contains("прямо") || cleaned.contains("straight") || cleaned.contains("continue") -> "↑"
            cleaned.contains("финиш") || cleaned.contains("finish") -> "🏁"
            else -> "➤"
        }
    }

    internal fun letterLowerOrEmpty(s: String): String {
        if (s.isEmpty()) return ""
        var hasLetter = false; var hasUpper = false
        for (i in 0 until s.length) {
            val ch = s[i]
            if (ch < 'A') continue
            if (ch in 'a'..'z' || ch in 'а'..'я' || ch == 'ё') hasLetter = true
            else if (ch in 'A'..'Z' || ch in 'А'..'Я' || ch == 'Ё') { hasLetter = true; hasUpper = true; break }
            else if (ch >= '\u0080' && Character.isLetter(ch)) {
                hasLetter = true
                if (Character.isUpperCase(ch) || Character.isTitleCase(ch)) { hasUpper = true; break }
            }
        }
        return if (!hasLetter) "" else if (!hasUpper) s else s.lowercase(Locale.ROOT)
    }

    fun resolveManeuverIcon(lowerText: String): String {
        val lowered = letterLowerOrEmpty(normalizeField(lowerText))
        return if (lowered.isEmpty()) "➤" else resolveManeuverIconFromStripped(stripStreetNamesCleanLower(lowered))
    }
}

private fun truncateUtf16(s: String, maxLen: Int): String {
    if (s.length <= maxLen) return s
    val end = if (maxLen > 0 && s[maxLen - 1].isHighSurrogate()) maxLen - 1 else maxLen
    return s.substring(0, end)
}

private fun isUnicodeHorizontalSpace(ch: Char): Boolean =
    ch == '\u00A0' || ch == '\u2009' || ch == '\u202F' ||
        ch == '\u2007' || ch == '\u2008' || ch == '\u200A' || (ch in '\u2002'..'\u2006')

private fun isStrippedCodePoint(cp: Int): Boolean {
    if (cp in 0x20..0x7E || cp in 0x0410..0x044F) return false
    val t = Character.getType(cp)
    return t == Character.FORMAT.toInt() || t == Character.LINE_SEPARATOR.toInt() ||
        t == Character.PARAGRAPH_SEPARATOR.toInt() || cp == 0x034F || cp in 0xFDD0..0xFDEF || (cp and 0xFFFF) >= 0xFFFE
}

private fun isInvisibleFiller(cp: Int): Boolean =
    cp == 0x2800 || cp == 0x3164 || cp == 0xFFA0 || cp == 0x115F || cp == 0x1160

private fun hasVisibleCodePoint(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch in '!'..'~' || ch in '\u0410'..'\u044F' || ch == 'ё' || ch == 'Ё') return true
        val cp = Character.codePointAt(text, i); val t = Character.getType(cp)
        if (!isInvisibleFiller(cp) && !isStrippedCodePoint(cp) && !Character.isISOControl(cp) &&
            t != Character.SPACE_SEPARATOR.toInt() && t != Character.NON_SPACING_MARK.toInt() &&
            t != Character.ENCLOSING_MARK.toInt() && t != Character.COMBINING_SPACING_MARK.toInt()
        ) return true
        i += Character.charCount(cp)
    }
    return false
}

/**
 * Pure-JVM parser & builder for Yandex Maps / Navigator share texts, RFC 5870 `geo:` URIs,
 * short-link redirect allowlisting, and outbound route deep links.
 */
object YandexLinkParser {
    private const val MAX_SHARED_TEXT_LEN = 2_048
    private const val MAX_LABEL_LEN = 64

    private val ALLOWED_REDIRECT_HOSTS: Set<String> = setOf(
        "yandex.ru", "maps.yandex.ru", "yandex.com", "maps.yandex.com", "ya.cc"
    )
    private val ALLOWED_MAPS_LINK_HOSTS: Set<String> = setOf(
        "yandex.ru", "maps.yandex.ru", "m.maps.yandex.ru", "www.yandex.ru",
        "yandex.com", "maps.yandex.com", "m.maps.yandex.com", "www.yandex.com"
    )
    private val ALLOWED_NAVI_ACTIONS: Set<String> = setOf("build_route_on_map", "show_point_on_map")
    private val LON_LAT_PARAM_KEYS = listOf("whatshere[point]", "pt", "ll")

    private val URL_TOKEN_REGEX = Regex("""(?:https?|yandexmaps|yandexnavi)://[^\s\p{Z}<>"']+""", RegexOption.IGNORE_CASE)
    private val GEO_NUM_RE = Regex("""^[+-]?\d+(?:\.\d+)?$""")
    private val GEO_PNUM_RE = Regex("""^\d+(?:\.\d+)?$""")
    private val GEO_PNAME_RE = Regex("""^[A-Za-z0-9-]+$""")
    private val PLAIN_COORDS_REGEX = Regex(
        """(?<![\dA-Za-z._/:+-])([+-]?\d{1,2}\.\d++)(?:[ \t\u00A0\u202F]*+,[ \t\u00A0\u202F]*+|[ \t\u00A0\u202F]++)([+-]?\d{1,3}\.\d++)(?![\dA-Za-z_/:+-]|\.\d)"""
    )

    fun isAllowedRedirectHost(host: String?): Boolean =
        !host.isNullOrBlank() && host.trim().lowercase(Locale.ROOT) in ALLOWED_REDIRECT_HOSTS

    fun parseSharedText(rawText: String?): ParsedRouteTarget? {
        if (rawText.isNullOrEmpty()) return null
        val bounded = truncateUtf16(rawText, MAX_SHARED_TEXT_LEN)
        if (bounded.isBlank()) return null
        val fallbackLabel = extractLabelFromSharedText(bounded)

        var candidateShortUrl: String? = null; var sawUrl = false
        val urlRanges = ArrayList<IntRange>(2)
        for (match in URL_TOKEN_REGEX.findAll(bounded)) {
            sawUrl = true; urlRanges.add(match.range)
            val urlStr = trimUnbalancedClosingParens(match.value, stripQuestionMark = true)
            if (urlStr.startsWith("yandexnavi://", ignoreCase = true)) {
                parseYandexNaviUri(urlStr, fallbackLabel)?.let { return it }
            } else {
                parseWebOrMapsUri(urlStr, fallbackLabel)?.let { return it }
                if (candidateShortUrl == null && isAllowedYandexShortLink(urlStr)) candidateShortUrl = urlStr
            }
        }
        if (candidateShortUrl != null) return ParsedRouteTarget(Double.NaN, Double.NaN, label = fallbackLabel, shortLinkUrl = candidateShortUrl)
        var sawGeo = false
        for (geoRange in findGeoUriRanges(bounded)) {
            if (urlRanges.any { geoRange.first in it }) continue
            sawGeo = true
            val rawGeo = bounded.substring(geoRange.first, geoRange.last + 1)
            parseGeoUri(trimUnbalancedClosingParens(rawGeo, stripQuestionMark = false), fallbackLabel)?.let { return it }
        }
        if (!sawUrl && !sawGeo) parsePlainCoordinates(bounded, fallbackLabel)?.let { return it }
        return null
    }

    private fun isGeoPreBoundary(ch: Char): Boolean = ch !in '0'..'9' && ch !in 'A'..'Z' && ch !in 'a'..'z' && ch != '.' && ch != '_' && ch != '/' && ch != ':' && ch != '-'
    private fun isGeoSpace(ch: Char): Boolean = ch.isWhitespace() || Character.getType(ch) == Character.SPACE_SEPARATOR.toInt()

    private fun findGeoUriRanges(text: String): List<IntRange> {
        val out = ArrayList<IntRange>(2); val n = text.length; var i = 0
        while (i + 4 < n) {
            if (text.regionMatches(i, "geo:", 0, 4, ignoreCase = true) && (i == 0 || isGeoPreBoundary(text[i - 1]))) {
                val start = i; var j = i + 4; var depth = 0
                while (j < n) {
                    val ch = text[j]
                    if (ch == '\r' || ch == '\n' || ch == '<' || ch == '>') break
                    if (depth == 0) { if (ch == '"' || ch == '\'' || isGeoSpace(ch)) break; if (ch == '(') depth = 1 }
                    else if (ch == '(') depth++ else if (ch == ')') depth--
                    j++
                }
                if (j > start + 4) out.add(start until j); i = j
            } else i++
        }
        return out
    }

    private fun buildRouteUri(fromLat: Double?, fromLon: Double?, toLat: Double, toLon: Double, withFrom: String, noFrom: String): String =
        if (!isValidCoord(toLat, toLon)) ""
        else if (fromLat != null && fromLon != null && isValidCoord(fromLat, fromLon)) String.format(Locale.US, withFrom, fromLat, fromLon, toLat, toLon)
        else String.format(Locale.US, noFrom, toLat, toLon)

    fun buildYandexMapsRouteUri(fromLat: Double?, fromLon: Double?, toLat: Double, toLon: Double): String =
        buildRouteUri(fromLat, fromLon, toLat, toLon, "yandexmaps://maps.yandex.ru/?rtext=%.6f,%.6f~%.6f,%.6f&rtt=auto", "yandexmaps://maps.yandex.ru/?rtext=~%.6f,%.6f&rtt=auto")
    fun buildYandexNaviRouteUri(fromLat: Double?, fromLon: Double?, toLat: Double, toLon: Double): String =
        buildRouteUri(fromLat, fromLon, toLat, toLon, "yandexnavi://build_route_on_map?lat_from=%.6f&lon_from=%.6f&lat_to=%.6f&lon_to=%.6f", "yandexnavi://build_route_on_map?lat_to=%.6f&lon_to=%.6f")

    private fun parseLatToOrPointParams(actionLower: String, params: Map<String, String>, fallbackLabel: String): ParsedRouteTarget? {
        return when (actionLower) {
            "build_route_on_map" -> {
                val destLat = params["lat_to"]?.trim()?.toDoubleOrNull() ?: return null; val destLon = params["lon_to"]?.trim()?.toDoubleOrNull() ?: return null
                if (!isValidCoord(destLat, destLon)) return null
                val origLat = params["lat_from"]?.trim()?.toDoubleOrNull(); val origLon = params["lon_from"]?.trim()?.toDoubleOrNull()
                val hasOrig = origLat != null && origLon != null && isValidCoord(origLat, origLon)
                ParsedRouteTarget(destLat, destLon, if (hasOrig) origLat else null, if (hasOrig) origLon else null, firstNonEmptyLabel(params["text"], params["label"], params["q"], fallbackLabel))
            }
            "show_point_on_map" -> {
                val lat = params["lat"]?.trim()?.toDoubleOrNull() ?: return null; val lon = params["lon"]?.trim()?.toDoubleOrNull() ?: return null
                if (!isValidCoord(lat, lon)) return null
                ParsedRouteTarget(destLat = lat, destLon = lon, label = firstNonEmptyLabel(params["desc"], params["text"], params["q"], fallbackLabel))
            }
            else -> null
        }
    }

    private fun firstNonEmptyLabel(vararg candidates: String?): String { for (c in candidates) { val s = sanitizeLabel(c); if (s.isNotEmpty()) return s }; return "" }

    private fun parseYandexNaviUri(uriStr: String, fallbackLabel: String): ParsedRouteTarget? {
        val uri = runCatching { URI(uriStr.substringBefore('?').substringBefore('#')) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.userInfo != null || uri.rawAuthority?.contains('@') == true) return null
        val action = (uri.host ?: uri.rawAuthority)?.lowercase(Locale.ROOT) ?: return null
        if (action !in ALLOWED_NAVI_ACTIONS) return null
        return parseLatToOrPointParams(action, parseQueryParams(extractRawQuery(uriStr)), fallbackLabel)
    }

    private fun parseWebOrMapsUri(urlStr: String, fallbackLabel: String): ParsedRouteTarget? {
        val rawHead = urlStr.substringBefore('?').substringBefore('#')
        val uri = runCatching { URI(if (rawHead.equals("yandexmaps://", ignoreCase = true)) "yandexmaps:///" else rawHead) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.userInfo != null || uri.rawAuthority?.contains('@') == true) return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)
        val effectiveAction = host ?: uri.rawAuthority?.lowercase(Locale.ROOT).orEmpty()
        when (scheme) {
            "http", "https" -> if (host == null || host !in ALLOWED_MAPS_LINK_HOSTS) return null
            "yandexmaps" -> if (effectiveAction.isNotEmpty() && effectiveAction !in ALLOWED_NAVI_ACTIONS && (host == null || host !in ALLOWED_MAPS_LINK_HOSTS)) return null
            else -> return null
        }
        val params = parseQueryParams(extractRawQuery(urlStr))
        if (params.isEmpty()) return null
        if (scheme == "yandexmaps" && effectiveAction in ALLOWED_NAVI_ACTIONS) parseLatToOrPointParams(effectiveAction, params, fallbackLabel)?.let { return it }
        val label = firstNonEmptyLabel(params["text"], params["whatshere[name]"], fallbackLabel)
        params["rtext"]?.let { rtext ->
            val segs = rtext.split('~')
            val destIdx = segs.indexOfLast { it.isNotBlank() }
            val destPair = if (destIdx >= 0) parseCoordPair(segs[destIdx], lonFirst = false) else null
            if (destPair != null) {
                val origPair = if (destIdx > 0 && segs[0].isNotBlank()) parseCoordPair(segs[0], lonFirst = false) else null
                return ParsedRouteTarget(destPair.first, destPair.second, origPair?.first, origPair?.second, label)
            }
        }
        for (key in LON_LAT_PARAM_KEYS) {
            val lastPoint = params[key]?.split('~')?.lastOrNull { it.isNotBlank() } ?: continue
            parseCoordPair(lastPoint, lonFirst = true)?.let { return ParsedRouteTarget(it.first, it.second, label = label) }
        }
        return null
    }

    private fun parseGeoUri(geoStr: String, fallbackLabel: String): ParsedRouteTarget? {
        val body = geoStr.substringAfter(':', "").substringBefore('#')
        val pathPart = body.substringBefore('?'); val semiIdx = pathPart.indexOf(';')
        val pathCoords = parseStrictGeoCoords(if (semiIdx >= 0) pathPart.substring(0, semiIdx) else pathPart) ?: return null
        if (semiIdx >= 0) {
            var seenCrs = false; var seenU = false; var seenExt = false
            for (param in pathPart.substring(semiIdx + 1).split(';')) {
                if (param.isEmpty()) return null
                val eq = param.indexOf('=')
                val pName = (if (eq >= 0) param.substring(0, eq) else param).lowercase(Locale.ROOT)
                if (!GEO_PNAME_RE.matches(pName)) return null
                when (pName) {
                    "crs" -> { if (eq < 0 || seenCrs || seenU || seenExt || !param.substring(eq + 1).equals("wgs84", ignoreCase = true)) return null; seenCrs = true }
                    "u" -> {
                        val uStr = if (eq >= 0) param.substring(eq + 1) else ""
                        val uVal = if (GEO_PNUM_RE.matches(uStr)) uStr.toDoubleOrNull() else null
                        if (eq < 0 || seenU || seenExt || uVal == null || !uVal.isFinite() || uVal < 0.0) return null; seenU = true
                    }
                    else -> seenExt = true
                }
            }
        }
        val queryPart = body.substringAfter('?', "")
        val rawQ = if (queryPart.isNotEmpty()) parseQueryParams(queryPart)["q"].orEmpty() else ""
        var extractedLabel = fallbackLabel; var qCoords: Pair<Double, Double>? = null
        if (rawQ.isNotBlank()) {
            val parenStart = rawQ.indexOf('(')
            if (parenStart >= 0) {
                val lastClose = rawQ.lastIndexOf(')')
                val parenEnd = if (lastClose > parenStart) lastClose else rawQ.length
                qCoords = parseCoordPair(rawQ.substring(0, parenStart).trim(), lonFirst = false)
                extractedLabel = sanitizeLabel(if (qCoords != null) rawQ.substring(parenStart + 1, parenEnd) else rawQ).ifEmpty { fallbackLabel }
            } else {
                qCoords = parseCoordPair(rawQ.trim(), lonFirst = false)
                if (qCoords == null) extractedLabel = sanitizeLabel(rawQ).ifEmpty { fallbackLabel }
            }
        }
        val chosen = qCoords ?: pathCoords.takeIf { isValidCoord(it.first, it.second) } ?: return null
        return ParsedRouteTarget(chosen.first, chosen.second, label = sanitizeLabel(extractedLabel))
    }

    private fun parseStrictGeoCoords(raw: String): Pair<Double, Double>? {
        val p = raw.split(',')
        if (p.size !in 2..3 || !GEO_NUM_RE.matches(p[0]) || !GEO_NUM_RE.matches(p[1])) return null
        val lat = p[0].toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
        val lon = p[1].toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
        if (p.size == 3 && (!GEO_NUM_RE.matches(p[2]) || p[2].toDoubleOrNull()?.isFinite() != true)) return null
        return lat to lon
    }

    private fun parsePlainCoordinates(text: String, fallbackLabel: String): ParsedRouteTarget? {
        for (m in PLAIN_COORDS_REGEX.findAll(text)) {
            val lat = m.groupValues[1].toDoubleOrNull() ?: continue; val lon = m.groupValues[2].toDoubleOrNull() ?: continue
            if (isValidCoord(lat, lon)) return ParsedRouteTarget(lat, lon, label = sanitizeLabel(fallbackLabel))
        }
        return null
    }

    private fun isAllowedYandexShortLink(urlStr: String): Boolean {
        val uri = runCatching { URI(urlStr) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null || uri.userInfo != null || (uri.port != -1 && uri.port != 443)) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (!isAllowedRedirectHost(host)) return false
        val rawPath = uri.rawPath.orEmpty(); val rawQuery = uri.rawQuery.orEmpty()
        if (rawPath.contains("//") || rawPath.contains("/./") || rawPath.endsWith("/.") || rawPath.contains("..") || rawPath.contains('\\') ||
            rawPath.contains("%2e", ignoreCase = true) || rawPath.contains("%2f", ignoreCase = true) ||
            rawPath.any { it < ' ' } || rawQuery.any { it < ' ' } || hasBlockedPercentEncoding(rawPath) || hasBlockedPercentEncoding(rawQuery)
        ) return false
        val tail = when {
            host == "ya.cc" && rawPath.startsWith("/") -> rawPath.substring(1)
            host != "ya.cc" && rawPath.startsWith("/maps/-/") -> rawPath.substring(8)
            host != "ya.cc" && rawPath.startsWith("/-/") -> rawPath.substring(3)
            else -> return false
        }
        if (tail.isEmpty()) return false
        return tail.split('/').none { seg ->
            seg.isEmpty() || seg == "." || seg == ".." ||
                !seg.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '~' || it == '-' }
        }
    }

    private fun hasBlockedPercentEncoding(s: String): Boolean {
        var i = 0; val len = s.length
        while (i < len) {
            if (s[i] == '%') {
                if (i + 2 >= len) return true
                val hi = Character.digit(s[i + 1], 16); val lo = Character.digit(s[i + 2], 16)
                if (hi < 0 || lo < 0) return true
                val b = (hi shl 4) or lo
                if (b <= 0x20 || b == 0x7F || b == 0x5C) return true
                i += 3; continue
            }
            i++
        }
        return false
    }

    private fun trimUnbalancedClosingParens(token: String, stripQuestionMark: Boolean): String {
        var openCount = 0; var closeCount = 0
        for (ch in token) if (ch == '(') openCount++ else if (ch == ')') closeCount++
        var end = token.length
        while (end > 0) {
            val ch = token[end - 1]
            when {
                ch == '.' || ch == ',' || ch == ';' || ch == '!' || (stripQuestionMark && ch == '?') -> end--
                ch == ')' && closeCount > openCount -> { closeCount--; end-- }
                else -> break
            }
        }
        return if (end == token.length) token else token.substring(0, end)
    }

    private fun parseCoordPair(raw: String, lonFirst: Boolean): Pair<Double, Double>? {
        val p = raw.split(','); if (p.size < 2) return null
        val a = p[0].trim().toDoubleOrNull() ?: return null; val b = p[1].trim().toDoubleOrNull() ?: return null
        val lat = if (lonFirst) b else a; val lon = if (lonFirst) a else b
        return if (isValidCoord(lat, lon)) lat to lon else null
    }

    private fun extractRawQuery(uriStr: String): String {
        val fragIdx = uriStr.indexOf('#'); val qIdx = uriStr.indexOf('?')
        if (qIdx < 0 || (fragIdx in 0 until qIdx) || qIdx + 1 >= uriStr.length) return ""
        return if (fragIdx > qIdx) uriStr.substring(qIdx + 1, fragIdx) else uriStr.substring(qIdx + 1)
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = decodeUrl(if (eq >= 0) pair.substring(0, eq) else pair).lowercase(Locale.ROOT)
            if (key.isNotEmpty() && key !in out) out[key] = decodeUrl(if (eq >= 0) pair.substring(eq + 1) else "")
        }
        return out
    }

    internal fun decodeUrl(raw: String): String {
        if (raw.indexOf('%') < 0 && raw.indexOf('+') < 0) return raw
        val sb = StringBuilder(raw.length); var i = 0; val len = raw.length
        while (i < len) {
            val ch = raw[i]
            if (ch == '+') { sb.append(' '); i++ }
            else if (ch == '%' && i + 2 < len && Character.digit(raw[i + 1], 16) >= 0 && Character.digit(raw[i + 2], 16) >= 0) {
                val buf = java.io.ByteArrayOutputStream(16)
                while (i + 2 < len && raw[i] == '%') {
                    val hi = Character.digit(raw[i + 1], 16); val lo = Character.digit(raw[i + 2], 16)
                    if (hi < 0 || lo < 0) break
                    buf.write((hi shl 4) or lo); i += 3
                }
                sb.append(String(buf.toByteArray(), StandardCharsets.UTF_8))
            } else { sb.append(ch); i++ }
        }
        return sb.toString()
    }

    private fun extractLabelFromSharedText(text: String): String {
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || URL_TOKEN_REGEX.containsMatchIn(trimmed) || findGeoUriRanges(trimmed).isNotEmpty() || PLAIN_COORDS_REGEX.matches(trimmed)) continue
            val cleaned = sanitizeLabel(trimmed); if (cleaned.isNotEmpty()) return cleaned
        }
        return ""
    }

    private fun sanitizeLabel(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder(minOf(raw.length, MAX_LABEL_LEN)); var i = 0
        while (i < raw.length && sb.length < MAX_LABEL_LEN) {
            val ch = raw[i]
            when {
                ch.isHighSurrogate() -> if (i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                    val cp = Character.toCodePoint(ch, raw[i + 1])
                    if (!isStrippedCodePoint(cp) && !isInvisibleFiller(cp)) { if (sb.length + 2 > MAX_LABEL_LEN) break; sb.append(ch).append(raw[i + 1]) }
                    i += 2
                } else i++
                ch.isLowSurrogate() || Character.isISOControl(ch) || isStrippedCodePoint(ch.code) || isInvisibleFiller(ch.code) -> i++
                ch == ' ' || isUnicodeHorizontalSpace(ch) || ch.category == CharCategory.SPACE_SEPARATOR -> { if (sb.isNotEmpty() && sb[sb.length - 1] != ' ') sb.append(' '); i++ }
                else -> { sb.append(ch); i++ }
            }
        }
        val trimmed = sb.toString().trim()
        return if (trimmed.isEmpty() || !hasVisibleCodePoint(trimmed)) "" else trimmed
    }

    internal fun isValidCoord(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)
}
