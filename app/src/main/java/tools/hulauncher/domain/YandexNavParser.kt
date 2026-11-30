package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

@Immutable
data class NavInstruction(
    val icon: String,
    val distance: String,
    val streetOrAction: String,
    val eta: String = "",
    val sourcePackage: String = "",
    val remainingDistance: String = "",
    val remainingTime: String = "",
    val arrivalTime: String = ""
)

@Immutable
data class ParsedRouteTarget(
    val destLat: Double,
    val destLon: Double,
    val originLat: Double? = null,
    val originLon: Double? = null,
    val label: String = "",
    val shortLinkUrl: String? = null
)

sealed class NavParseResult {
    data class Maneuver(val instruction: NavInstruction) : NavParseResult()
    data object RouteFinished : NavParseResult()
    data object Ignored : NavParseResult()
}

/**
 * Pure parser for Yandex Maps / Yandex Navigator Turn-by-Turn notifications.
 * Uses pre-compiled Regex constants and Locale.ROOT for zero GC churn and locale safety.
 */
object YandexNavParser {
    val NAV_PACKAGES: Set<String> = setOf(
        "ru.yandex.yandexmaps",
        "ru.yandex.yandexnavi",
        "ru.dublgis.dgismobile",
        "com.google.android.apps.maps"
    )

    private const val MAX_INPUT_LEN = 512
    private const val MAX_EXTRA_LINES = 8
    private const val WS = """[\s\u00A0\u2009\u202F]*+"""
    private const val UB = """(?![а-яёa-z0-9])"""
    private const val CLOCK_BODY = """(?<!\d:)(?:[01]?\d|2[0-3]):[0-5]\d(?!\d)(?!:\d)"""
    private const val DURATION_BODY =
        """\d++${WS}(?:д${UB}(?:${WS}\d++${WS}ч${UB}(?:${WS}\d++${WS}мин${UB})?+)?+|d${UB}(?:${WS}\d++${WS}h${UB}(?:${WS}\d++${WS}min${UB})?+)?+|ч${UB}(?:${WS}\d++${WS}мин${UB})?+|h${UB}(?:${WS}\d++${WS}min${UB})?+|мин${UB}|min${UB})"""

    private val DISTANCE_REGEX = Regex(
        """(?u)(?<!\d)((?:\d{1,3}+(?: \d{3}){1,2}+(?:[.,]\d++)?+[\s\u00A0\u2009\u202F]*+(?:км|km)|\d++(?:[.,]\d++)?+[\s\u00A0\u2009\u202F]*+(?:км|м|km|m))(?![а-яёa-z0-9/]))""",
        RegexOption.IGNORE_CASE
    )
    private val ETA_REGEX = Regex("""(?u)(?<!\d)($CLOCK_BODY|$DURATION_BODY)""", RegexOption.IGNORE_CASE)
    private val ARRIVAL_CLOCK_REGEX = Regex("""(?<!\d)($CLOCK_BODY)""")
    private val DURATION_REGEX = Regex("""(?u)(?<!\d)($DURATION_BODY)""", RegexOption.IGNORE_CASE)

    private val FINISH_KEYWORDS = listOf(
        "вы приехали", "вы прибыли", "маршрут заверш", "точка назначения", "arrived", "destination reached"
    )

    private val SPAM_KEYWORDS = listOf(
        "работают в фоне", "работает в фоне", "запустите навигац",
        "яндекс карты актив", "яндекс навигатор актив", "поиск спутников",
        "загрузка карт", "обновление карт", "оцените", "скидк", "акция",
        "скидка на заправк", "кэшбэк на заправк", "яндекс заправк",
        "оплата заправк", "парковк рядом", "погода"
    )

    fun parse(
        packageName: String,
        title: String?,
        text: String?,
        subText: String? = null,
        extraLines: List<String> = emptyList()
    ): NavParseResult {
        if (packageName !in NAV_PACKAGES) return NavParseResult.Ignored

        val cleanTitle = normalizeField(title)
        val cleanText = normalizeField(text)
        val cleanSub = normalizeField(subText)
        val cleanExtras = normalizeExtraLines(extraLines)
        if (cleanTitle.isEmpty() && cleanText.isEmpty() && cleanExtras.isEmpty()) return NavParseResult.Ignored

        val lowerTitle = letterLowerOrEmpty(cleanTitle)
        val lowerText = letterLowerOrEmpty(cleanText)
        val lowerSub = letterLowerOrEmpty(cleanSub)
        var anyLetterExtra = false
        val lowerExtras = if (cleanExtras.isEmpty()) emptyList() else ArrayList<String>(cleanExtras.size).apply {
            for (line in cleanExtras) {
                val lowered = letterLowerOrEmpty(line)
                if (lowered.isNotEmpty()) anyLetterExtra = true
                add(lowered)
            }
        }
        val activeLowerExtras = if (anyLetterExtra) lowerExtras else emptyList()
        if (containsAnyKeyword(lowerTitle, lowerText, lowerSub, activeLowerExtras, FINISH_KEYWORDS)) {
            return NavParseResult.RouteFinished
        }
        // Strip street names ONCE and reuse for both spam filtering and maneuver icon resolution
        val strippedTitle = stripStreetNamesCleanLower(lowerTitle)
        val strippedText = stripStreetNamesCleanLower(lowerText)
        val strippedSub = stripStreetNamesCleanLower(lowerSub)
        val strippedExtras = if (!anyLetterExtra) emptyList() else lowerExtras.map { stripStreetNamesCleanLower(it) }
        if (containsAnyKeyword(strippedTitle, strippedText, strippedSub, strippedExtras, SPAM_KEYWORDS)) {
            return NavParseResult.Ignored
        }

        var distanceFromExtraIdx = -1
        val titleDistMatch = if (lowerTitle.isEmpty()) null else findDistanceMatch(cleanTitle)
        val textDistMatch = if (titleDistMatch == null && lowerText.isNotEmpty()) findDistanceMatch(cleanText) else null
        var extraDistMatch: MatchResult? = null
        if (titleDistMatch == null && textDistMatch == null && activeLowerExtras.isNotEmpty()) {
            for (i in cleanExtras.indices) {
                if (activeLowerExtras[i].isEmpty()) continue
                val found = findDistanceMatch(cleanExtras[i])
                if (found != null) { extraDistMatch = found; distanceFromExtraIdx = i; break }
            }
        }
        val distance = (titleDistMatch ?: textDistMatch ?: extraDistMatch)?.groupValues?.get(1)?.trim().orEmpty()

        // Inspect title first so street names in text (e.g. "ул. Кольцевая") never hijack the maneuver icon
        var icon = resolveManeuverIconFromStripped(strippedTitle)
        if (icon == "➤") icon = resolveManeuverIconFromStripped(strippedText)
        if (icon == "➤") icon = resolveManeuverIconFromStripped(strippedSub)
        if (icon == "➤") {
            for (s in strippedExtras) {
                val c = resolveManeuverIconFromStripped(s); if (c != "➤") { icon = c; break }
            }
        }
        if (icon == "➤" && distance.isEmpty()) return NavParseResult.Ignored

        val titleNoDist = if (titleDistMatch != null) removeMatchRange(cleanTitle, titleDistMatch.range) else cleanTitle
        val textNoDist = when {
            textDistMatch != null -> removeMatchRange(cleanText, textDistMatch.range)
            titleDistMatch != null -> stripMirroredManeuverDistance(cleanText, cleanTitle, strippedText, distance)
            else -> cleanText
        }
        val eta = (findEta(cleanSub) ?: findEta(textNoDist) ?: findEta(titleNoDist) ?: firstMatch(cleanExtras, ::findEta)).orEmpty()
        val arrivalTime = (findArrivalClock(cleanSub) ?: firstMatch(cleanExtras, ::findArrivalClock)
            ?: findArrivalClock(textNoDist) ?: findArrivalClock(titleNoDist)).orEmpty()
        val remainingTime = (findDuration(cleanSub) ?: firstMatch(cleanExtras, ::findDuration)
            ?: findDuration(textNoDist) ?: findDuration(titleNoDist)).orEmpty()
        val remainingDistance = extractRemainingDistance(
            distance, cleanTitle, cleanText, cleanSub, cleanExtras, strippedExtras,
            titleNoDist, textNoDist, distanceFromExtraIdx
        )

        val primaryText = when {
            cleanText.isNotEmpty() && cleanText != distance -> cleanText
            cleanTitle.isNotEmpty() && cleanTitle != distance -> titleNoDist.trim(' ', '·', '•', '-', ',')
            cleanExtras.isNotEmpty() -> cleanExtras.firstOrNull { it != distance } ?: cleanExtras[0]
            else -> "Двигайтесь по маршруту"
        }.ifEmpty { "Двигайтесь по маршруту" }

        return NavParseResult.Maneuver(
            NavInstruction(
                icon = icon,
                distance = distance.ifEmpty { "Скоро" },
                streetOrAction = primaryText,
                eta = eta,
                sourcePackage = packageName,
                remainingDistance = remainingDistance,
                remainingTime = remainingTime,
                arrivalTime = arrivalTime
            )
        )
    }

    /**
     * Only clear active navigation HUD when the exact tracked navigation notification key is removed,
     * never when an unrelated auxiliary Yandex Maps notification disappears.
     */
    fun shouldClearOnNotificationRemoved(activeNavKey: String?, removedKey: String?): Boolean =
        activeNavKey != null && removedKey != null && activeNavKey == removedKey

    private val STREET_PREFIX_MARKERS = arrayOf("ул", "пр", "пер", "бул", "пл", "шоссе", "наб", "ш.", "ш ")
    private val STREET_SUFFIX_MARKERS = arrayOf("улиц", "проспект", "переул", "шоссе", "бульвар", "площад", "набережн")
    private val SUFFIX_STOPWORD_PREFIXES = arrayOf(
        "поверн", "держит", "возьмит", "съезд", "разворот", "кругов",
        "направо", "налево", "правее", "левее", "прямо", "затем", "далее", "через"
    )
    private val STREET_PREFIX_REGEX = Regex(
        """(?:^|[\s,•·\-])(?:ул\.?|улиц(?:ей|[аеуыой])?|пр-?т\.?|пр\.?|проспект[аеу]?|пер\.?|переул[а-яё]++|бул\.?|бульвар[аеу]?|пл\.?|площад[ьие]|ш\.?|шоссе|наб\.?|набережн(?:ая|ой|ую|ые)?)(?:\s++(?!(?:поверн|держит|возьмит|съезд|разворот|кругов|направо|налево|правее|левее|прямо|затем|далее|через))[а-яёa-z0-9\-\.]++){1,3}"""
    )
    private val STREET_SUFFIX_WORD_REGEX = Regex(
        """(?<![а-яёa-z0-9\-])(?:улиц(?:ей|[аеуыой])?|проспект[аеу]?|переул[а-яё]++|шоссе|бульвар[аеу]?|площад[ьие]|набережн(?:ая|ой|ую|ые)?)(?=$|[\s,•·\-])"""
    )
    private val WORD_RIGHT_REGEX = Regex("""\bright\b""")
    private val WORD_LEFT_REGEX = Regex("""\bleft\b""")

    private fun hasDigitAndAnyUnit(s: String, includeHour: Boolean): Boolean {
        var hasDigit = false; var hasUnit = false
        for (i in 0 until s.length) {
            val ch = s[i]
            if (!hasDigit && ch in '0'..'9') hasDigit = true
            if (!hasUnit && (ch == 'м' || ch == 'М' || ch == 'm' || ch == 'M' ||
                    (includeHour && (ch == 'ч' || ch == 'Ч' || ch == 'h' || ch == 'H' ||
                        ch == 'д' || ch == 'Д' || ch == 'd' || ch == 'D')))
            ) hasUnit = true
            if (hasDigit && hasUnit) return true
        }
        return false
    }

    private fun findDistanceMatch(s: String): MatchResult? =
        if (s.isEmpty() || !hasDigitAndAnyUnit(s, false)) null
        else DISTANCE_REGEX.find(s)?.takeIf { it.groupValues[1].trim().isNotEmpty() }

    private fun findDistance(s: String): String? =
        findDistanceMatch(s)?.groupValues?.get(1)?.trim()

    private fun removeMatchRange(s: String, range: IntRange): String =
        buildString(s.length) {
            append(s, 0, range.first)
            append(' ')
            if (range.last + 1 < s.length) append(s, range.last + 1, s.length)
        }

    private fun stripFirstDistanceToken(s: String, targetDistance: String): String {
        val m = findDistanceMatch(s) ?: return s
        return if (m.groupValues[1].trim() == targetDistance) removeMatchRange(s, m.range) else s
    }

    private fun stripMirroredManeuverDistance(
        text: String,
        cleanTitle: String,
        strippedText: String,
        distance: String
    ): String {
        if (text.isEmpty() || distance.isEmpty()) return text
        if (text == cleanTitle || text == distance) return stripFirstDistanceToken(text, distance)
        val m = findDistanceMatch(text) ?: return text
        return if (m.range.first == 0 && m.groupValues[1].trim() == distance &&
            resolveManeuverIconFromStripped(strippedText) != "➤"
        ) {
            removeMatchRange(text, m.range)
        } else {
            text
        }
    }

    private fun findArrivalClock(s: String): String? =
        if (s.length < 4 || s.indexOf(':') < 0) null
        else ARRIVAL_CLOCK_REGEX.find(s)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun findDuration(s: String): String? =
        if (s.isEmpty() || !hasDigitAndAnyUnit(s, true)) null
        else DURATION_REGEX.find(s)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun findEta(s: String): String? =
        if (s.isEmpty() || (s.indexOf(':') < 0 && !hasDigitAndAnyUnit(s, true))) null
        else ETA_REGEX.find(s)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun firstMatch(lines: List<String>, finder: (String) -> String?): String? {
        for (line in lines) finder(line)?.let { return it }
        return null
    }

    private fun extractRemainingDistance(
        distance: String,
        cleanTitle: String,
        cleanText: String,
        cleanSub: String,
        cleanExtras: List<String>,
        strippedExtras: List<String>,
        titleNoDist: String,
        textNoDist: String,
        distanceFromExtraIdx: Int
    ): String {
        findDistance(cleanSub)?.let { return it }
        // When primary distance was empty, cleanTitle/cleanText/cleanExtras already failed findDistance
        if (distance.isEmpty()) return ""
        for (i in cleanExtras.indices) {
            val rawLine = cleanExtras[i]
            val candidateLine = when {
                i == distanceFromExtraIdx || rawLine == cleanTitle || rawLine == cleanText ->
                    stripFirstDistanceToken(rawLine, distance)
                else -> {
                    val m = findDistanceMatch(rawLine)
                    if (m != null && m.range.first == 0 && m.groupValues[1].trim() == distance &&
                        resolveManeuverIconFromStripped(strippedExtras.getOrElse(i) { "" }) != "➤"
                    ) {
                        removeMatchRange(rawLine, m.range)
                    } else {
                        rawLine
                    }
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
        for (raw in extraLines) {
            if (out.size >= MAX_EXTRA_LINES) break
            val bounded = truncateUtf16(raw, MAX_INPUT_LEN)
            if (bounded.indexOf('\n') < 0 && bounded.indexOf('\r') < 0) {
                val clean = normalizeField(bounded)
                if (clean.isNotEmpty()) out.add(clean)
            } else {
                for (part in bounded.split('\n', '\r')) {
                    if (out.size >= MAX_EXTRA_LINES) break
                    val clean = normalizeField(part)
                    if (clean.isNotEmpty()) out.add(clean)
                }
            }
        }
        return out
    }

    private fun normalizeField(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val bounded = truncateUtf16(raw, MAX_INPUT_LEN)
        var needsRewrite = false
        var i = 0
        while (i < bounded.length) {
            val ch = bounded[i]
            val isBadSurrogate = (ch.isHighSurrogate() && (i + 1 >= bounded.length || !bounded[i + 1].isLowSurrogate())) || ch.isLowSurrogate()
            val isBadControl = ch != '\n' && ch != '\t' && Character.isISOControl(ch)
            if (isBadSurrogate || isBadControl || (ch >= '\u00A0' && (isUnicodeHorizontalSpace(ch) || isStrippedFormatChar(ch)))) {
                needsRewrite = true; break
            }
            i += if (ch.isHighSurrogate()) 2 else 1
        }
        if (!needsRewrite) return bounded.trim()
        val sb = StringBuilder(bounded.length)
        i = 0
        while (i < bounded.length) {
            val ch = bounded[i]
            when {
                ch.isHighSurrogate() -> if (i + 1 < bounded.length && bounded[i + 1].isLowSurrogate()) { sb.append(ch).append(bounded[i + 1]); i += 2 } else i++
                ch.isLowSurrogate() || (ch != '\n' && ch != '\t' && Character.isISOControl(ch)) || (ch >= '\u00A0' && isStrippedFormatChar(ch)) -> i++
                ch >= '\u00A0' && isUnicodeHorizontalSpace(ch) -> { sb.append(' '); i++ }
                else -> { sb.append(ch); i++ }
            }
        }
        return sb.toString().trim()
    }

    private fun containsAnyKeyword(
        a: String, b: String, c: String, extras: List<String>, keywords: List<String>
    ): Boolean {
        for (kw in keywords) {
            if ((a.isNotEmpty() && a.contains(kw)) ||
                (b.isNotEmpty() && b.contains(kw)) ||
                (c.isNotEmpty() && c.contains(kw)) ||
                extras.any { it.isNotEmpty() && it.contains(kw) }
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

    /** Reverse-anchored O(n) suffix street stripper: scans <= 3 preceding words per suffix match. */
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
        if (cursor == 0) return text
        return sb.append(text, cursor, text.length).toString()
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

private fun isStrippedFormatChar(ch: Char): Boolean =
    ch == '\u00AD' || ch == '\u061C' ||
        (ch in '\u200B'..'\u200F') || (ch in '\u202A'..'\u202E') ||
        ch == '\u2060' || (ch in '\u2066'..'\u2069') || ch == '\uFEFF'

/**
 * Pure-JVM parser & builder for Yandex Maps / Navigator share texts, `geo:` URIs,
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
    private val LON_LAT_PARAM_KEYS = listOf("whatshere[point]", "pt", "ll")

    private val URL_TOKEN_REGEX = Regex("""(?:https?|yandexmaps|yandexnavi)://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val GEO_URI_REGEX = Regex("""(?<![\dA-Za-z._/:-])geo:([^\s<>"']+)""", RegexOption.IGNORE_CASE)
    private val PLAIN_COORDS_REGEX = Regex(
        """(?<![\dA-Za-z._/:-])([+-]?\d{1,2}\.\d++)(?:[ \t\u00A0\u202F]*+,[ \t\u00A0\u202F]*+|[ \t\u00A0\u202F]++)([+-]?\d{1,3}\.\d++)(?![\dA-Za-z_/:+-]|\.\d)"""
    )

    fun isAllowedRedirectHost(host: String?): Boolean =
        !host.isNullOrBlank() && host.trim().lowercase(Locale.ROOT) in ALLOWED_REDIRECT_HOSTS

    fun parseSharedText(rawText: String?): ParsedRouteTarget? {
        if (rawText.isNullOrBlank()) return null
        val bounded = truncateUtf16(rawText, MAX_SHARED_TEXT_LEN)
        val fallbackLabel = extractLabelFromSharedText(bounded)

        var candidateShortUrl: String? = null
        var sawUrl = false
        for (match in URL_TOKEN_REGEX.findAll(bounded)) {
            sawUrl = true
            val urlStr = trimUnbalancedClosingParens(match.value, stripQuestionMark = true)
            if (urlStr.startsWith("yandexnavi://", ignoreCase = true)) {
                parseYandexNaviUri(urlStr, fallbackLabel)?.let { return it }
            } else {
                parseWebOrMapsUri(urlStr, fallbackLabel)?.let { return it }
                if (candidateShortUrl == null && isAllowedYandexShortLink(urlStr)) {
                    candidateShortUrl = urlStr
                }
            }
        }
        if (candidateShortUrl != null) {
            return ParsedRouteTarget(Double.NaN, Double.NaN, label = fallbackLabel, shortLinkUrl = candidateShortUrl)
        }
        for (geoMatch in GEO_URI_REGEX.findAll(bounded)) {
            parseGeoUri(trimUnbalancedClosingParens(geoMatch.value, stripQuestionMark = false), fallbackLabel)?.let { return it }
        }
        if (!sawUrl) {
            parsePlainCoordinates(bounded, fallbackLabel)?.let { return it }
        }
        return null
    }

    fun buildYandexMapsRouteUri(fromLat: Double?, fromLon: Double?, toLat: Double, toLon: Double): String {
        if (!isValidCoord(toLat, toLon)) return ""
        return if (fromLat != null && fromLon != null && isValidCoord(fromLat, fromLon)) {
            String.format(Locale.US, "yandexmaps://maps.yandex.ru/?rtext=%.6f,%.6f~%.6f,%.6f&rtt=auto", fromLat, fromLon, toLat, toLon)
        } else {
            String.format(Locale.US, "yandexmaps://maps.yandex.ru/?rtext=~%.6f,%.6f&rtt=auto", toLat, toLon)
        }
    }

    fun buildYandexNaviRouteUri(fromLat: Double?, fromLon: Double?, toLat: Double, toLon: Double): String {
        if (!isValidCoord(toLat, toLon)) return ""
        return if (fromLat != null && fromLon != null && isValidCoord(fromLat, fromLon)) {
            String.format(Locale.US, "yandexnavi://build_route_on_map?lat_from=%.6f&lon_from=%.6f&lat_to=%.6f&lon_to=%.6f", fromLat, fromLon, toLat, toLon)
        } else {
            String.format(Locale.US, "yandexnavi://build_route_on_map?lat_to=%.6f&lon_to=%.6f", toLat, toLon)
        }
    }

    private fun parseYandexNaviUri(uriStr: String, fallbackLabel: String): ParsedRouteTarget? {
        val uri = runCatching { URI(uriStr.substringBefore('?').substringBefore('#')) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.userInfo != null || uri.rawAuthority?.contains('@') == true) return null
        val params = parseQueryParams(extractRawQuery(uriStr))
        val destLat = params["lat_to"]?.trim()?.toDoubleOrNull() ?: return null
        val destLon = params["lon_to"]?.trim()?.toDoubleOrNull() ?: return null
        if (!isValidCoord(destLat, destLon)) return null
        val origLat = params["lat_from"]?.trim()?.toDoubleOrNull()
        val origLon = params["lon_from"]?.trim()?.toDoubleOrNull()
        val hasOrig = origLat != null && origLon != null && isValidCoord(origLat, origLon)
        val label = sanitizeLabel(params["text"]).ifEmpty {
            sanitizeLabel(params["q"]).ifEmpty { sanitizeLabel(fallbackLabel) }
        }
        return ParsedRouteTarget(
            destLat = destLat, destLon = destLon,
            originLat = if (hasOrig) origLat else null,
            originLon = if (hasOrig) origLon else null,
            label = label
        )
    }

    private fun parseWebOrMapsUri(urlStr: String, fallbackLabel: String): ParsedRouteTarget? {
        val uri = runCatching { URI(urlStr.substringBefore('?').substringBefore('#')) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.userInfo != null || uri.rawAuthority?.contains('@') == true) return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)
        val rawAuth = uri.rawAuthority
        when (scheme) {
            "http", "https" -> if (host == null || host !in ALLOWED_MAPS_LINK_HOSTS) return null
            "yandexmaps" -> {
                val allowedAuth = if (host != null) {
                    host.isEmpty() || host.equals("build_route_on_map", ignoreCase = true) || host in ALLOWED_MAPS_LINK_HOSTS
                } else {
                    rawAuth.isNullOrEmpty() || rawAuth.equals("build_route_on_map", ignoreCase = true)
                }
                if (!allowedAuth) return null
            }
            else -> return null
        }
        val params = parseQueryParams(extractRawQuery(urlStr))
        if (params.isEmpty()) return null
        val label = sanitizeLabel(params["text"]).ifEmpty {
            sanitizeLabel(params["whatshere[name]"]).ifEmpty { sanitizeLabel(fallbackLabel) }
        }

        // rtext=lat1,lon1~lat2,lon2 or rtext=~lat2,lon2 (LAT, LON order)
        params["rtext"]?.let { rtext ->
            val segments = rtext.split('~')
            val destIdx = segments.indexOfLast { it.isNotBlank() }
            val destPair = if (destIdx >= 0) parseCoordPair(segments[destIdx], lonFirst = false) else null
            if (destPair != null) {
                val origPair = if (destIdx > 0 && segments[0].isNotBlank()) {
                    parseCoordPair(segments[0], lonFirst = false)
                } else null
                return ParsedRouteTarget(destPair.first, destPair.second, origPair?.first, origPair?.second, label)
            }
        }
        // whatshere[point], pt, ll are strictly LON, LAT order
        for (key in LON_LAT_PARAM_KEYS) {
            val raw = params[key] ?: continue
            val lastPoint = raw.split('~').lastOrNull { it.isNotBlank() } ?: continue
            val pair = parseCoordPair(lastPoint, lonFirst = true)
            if (pair != null) return ParsedRouteTarget(pair.first, pair.second, label = label)
        }
        return null
    }

    private fun parseGeoUri(geoStr: String, fallbackLabel: String): ParsedRouteTarget? {
        val body = geoStr.substringAfter(':', "").substringBefore('#')
        val coordPart = body.substringBefore('?').substringBefore(';')
        val queryPart = body.substringAfter('?', "")
        val rawQ = if (queryPart.isNotEmpty()) parseQueryParams(queryPart)["q"].orEmpty() else ""

        var extractedLabel = fallbackLabel
        var qCoords: Pair<Double, Double>? = null
        if (rawQ.isNotBlank()) {
            val parenStart = rawQ.indexOf('(')
            val parenEnd = rawQ.lastIndexOf(')')
            if (parenStart >= 0 && parenEnd > parenStart) {
                qCoords = parseCoordPair(rawQ.substring(0, parenStart).trim(), lonFirst = false)
                extractedLabel = if (qCoords != null) {
                    sanitizeLabel(rawQ.substring(parenStart + 1, parenEnd)).ifEmpty { fallbackLabel }
                } else {
                    sanitizeLabel(rawQ).ifEmpty { fallbackLabel }
                }
            } else {
                qCoords = parseCoordPair(rawQ.trim(), lonFirst = false)
                if (qCoords == null) extractedLabel = sanitizeLabel(rawQ).ifEmpty { fallbackLabel }
            }
        }
        val chosen = parseCoordPair(coordPart, lonFirst = false) ?: qCoords ?: return null
        return ParsedRouteTarget(chosen.first, chosen.second, label = sanitizeLabel(extractedLabel))
    }

    private fun parsePlainCoordinates(text: String, fallbackLabel: String): ParsedRouteTarget? {
        for (m in PLAIN_COORDS_REGEX.findAll(text)) {
            val lat = m.groupValues[1].toDoubleOrNull() ?: continue
            val lon = m.groupValues[2].toDoubleOrNull() ?: continue
            if (isValidCoord(lat, lon)) return ParsedRouteTarget(lat, lon, label = sanitizeLabel(fallbackLabel))
        }
        return null
    }

    private fun isAllowedYandexShortLink(urlStr: String): Boolean {
        val uri = runCatching { URI(urlStr) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            uri.rawUserInfo != null || uri.userInfo != null ||
            (uri.port != -1 && uri.port != 443)
        ) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (!isAllowedRedirectHost(host)) return false
        val rawPath = uri.rawPath.orEmpty()
        val rawQuery = uri.rawQuery.orEmpty()
        if (rawPath.contains("//") || rawPath.contains("/./") || rawPath.endsWith("/.") ||
            rawPath.contains("..") || rawPath.contains('\\') ||
            rawPath.contains("%2e", ignoreCase = true) || rawPath.contains("%2f", ignoreCase = true) ||
            rawPath.any { it < ' ' } || rawQuery.any { it < ' ' } ||
            hasBlockedPercentEncoding(rawPath) || hasBlockedPercentEncoding(rawQuery)
        ) return false
        val tail = when {
            host == "ya.cc" && rawPath.startsWith("/") -> rawPath.substring(1)
            host != "ya.cc" && rawPath.startsWith("/maps/-/") -> rawPath.substring(8)
            host != "ya.cc" && rawPath.startsWith("/-/") -> rawPath.substring(3)
            else -> return false
        }
        if (tail.isEmpty()) return false
        for (seg in tail.split('/')) {
            if (seg.isEmpty() || seg == "." || seg == "..") return false
            for (ch in seg) {
                val ok = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                    ch == '.' || ch == '_' || ch == '~' || ch == '-'
                if (!ok) return false
            }
        }
        return true
    }

    private fun hasBlockedPercentEncoding(s: String): Boolean {
        var i = 0
        val len = s.length
        while (i < len) {
            if (s[i] == '%') {
                if (i + 2 >= len) return true
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi < 0 || lo < 0) return true
                val byteVal = (hi shl 4) or lo
                if (byteVal <= 0x20 || byteVal == 0x7F || byteVal == 0x5C) return true
                i += 3
                continue
            }
            i++
        }
        return false
    }

    private fun trimUnbalancedClosingParens(token: String, stripQuestionMark: Boolean): String {
        var openCount = 0
        var closeCount = 0
        for (ch in token) {
            if (ch == '(') openCount++ else if (ch == ')') closeCount++
        }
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
        val parts = raw.split(',')
        if (parts.size < 2) return null
        val a = parts[0].trim().toDoubleOrNull() ?: return null
        val b = parts[1].trim().toDoubleOrNull() ?: return null
        val lat = if (lonFirst) b else a
        val lon = if (lonFirst) a else b
        return if (isValidCoord(lat, lon)) lat to lon else null
    }

    private fun extractRawQuery(uriStr: String): String {
        val qIdx = uriStr.indexOf('?')
        if (qIdx < 0 || qIdx + 1 >= uriStr.length) return ""
        val fragIdx = uriStr.indexOf('#', qIdx + 1)
        return if (fragIdx > qIdx) uriStr.substring(qIdx + 1, fragIdx) else uriStr.substring(qIdx + 1)
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = decodeUrl(if (eq >= 0) pair.substring(0, eq) else pair).lowercase(Locale.ROOT)
            if (key.isNotEmpty() && key !in out) {
                out[key] = decodeUrl(if (eq >= 0) pair.substring(eq + 1) else "")
            }
        }
        return out
    }

    private fun decodeUrl(raw: String): String =
        runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }.getOrDefault(raw)

    private fun extractLabelFromSharedText(text: String): String {
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || URL_TOKEN_REGEX.containsMatchIn(trimmed) ||
                GEO_URI_REGEX.containsMatchIn(trimmed) || PLAIN_COORDS_REGEX.matches(trimmed)
            ) continue
            val cleaned = sanitizeLabel(trimmed)
            if (cleaned.isNotEmpty()) return cleaned
        }
        return ""
    }

    private fun sanitizeLabel(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder(minOf(raw.length, MAX_LABEL_LEN))
        var i = 0
        while (i < raw.length && sb.length < MAX_LABEL_LEN) {
            val ch = raw[i]
            when {
                ch.isHighSurrogate() -> {
                    if (i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                        if (sb.length + 2 > MAX_LABEL_LEN) break
                        sb.append(ch).append(raw[i + 1])
                        i += 2
                    } else i++
                }
                ch.isLowSurrogate() || Character.isISOControl(ch) || isStrippedFormatChar(ch) -> i++
                ch == ' ' || isUnicodeHorizontalSpace(ch) -> { if (sb.isNotEmpty()) sb.append(' '); i++ }
                else -> { sb.append(ch); i++ }
            }
        }
        return sb.toString().trim()
    }

    internal fun isValidCoord(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() &&
            lat in -90.0..90.0 && lon in -180.0..180.0 &&
            !(lat == 0.0 && lon == 0.0)
}
