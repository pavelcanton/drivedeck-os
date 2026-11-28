package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.util.Locale

@Immutable
data class NavInstruction(
    val icon: String,
    val distance: String,
    val streetOrAction: String,
    val eta: String = "",
    val sourcePackage: String = ""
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

    private val DISTANCE_REGEX = Regex(
        """(?<!\d)(\d++(?:[.,]\d++)?+[\s\u00A0\u2009\u202F]*+(?:км|м|km|m)(?![а-яёa-z0-9]))""",
        RegexOption.IGNORE_CASE
    )
    private val ETA_REGEX = Regex(
        """(?<!\d)(\d{1,2}:\d{2}(?!\d)|\d++[\s\u00A0\u2009\u202F]*+(?:ч[\s\u00A0\u2009\u202F]*+\d++[\s\u00A0\u2009\u202F]*+мин|мин|ч|min|h)(?![а-яёa-z0-9]))""",
        RegexOption.IGNORE_CASE
    )

    private val FINISH_KEYWORDS = listOf(
        "вы приехали",
        "вы прибыли",
        "маршрут заверш",
        "точка назначения",
        "arrived",
        "destination reached"
    )

    private val SPAM_KEYWORDS = listOf(
        "работают в фоне",
        "работает в фоне",
        "запустите навигац",
        "яндекс карты актив",
        "яндекс навигатор актив",
        "поиск спутников",
        "загрузка карт",
        "обновление карт",
        "оцените",
        "скидк",
        "акция",
        "скидка на заправк",
        "кэшбэк на заправк",
        "яндекс заправк",
        "оплата заправк",
        "парковк рядом",
        "погода"
    )

    fun parse(
        packageName: String,
        title: String?,
        text: String?,
        subText: String? = null
    ): NavParseResult {
        if (packageName !in NAV_PACKAGES) return NavParseResult.Ignored

        val cleanTitle = normalizeField(title)
        val cleanText = normalizeField(text)
        val cleanSub = normalizeField(subText)
        if (cleanTitle.isEmpty() && cleanText.isEmpty()) return NavParseResult.Ignored

        val lowerTitle = cleanTitle.lowercase(Locale.ROOT)
        val lowerText = cleanText.lowercase(Locale.ROOT)
        val lowerSub = cleanSub.lowercase(Locale.ROOT)

        if (containsAnyKeyword(lowerTitle, lowerText, lowerSub, FINISH_KEYWORDS)) {
            return NavParseResult.RouteFinished
        }
        // Strip street names before checking promo keywords so e.g. "ул. Погодаева" is never dropped
        val strippedTitle = stripStreetNames(lowerTitle)
        val strippedText = stripStreetNames(lowerText)
        val strippedSub = stripStreetNames(lowerSub)
        if (containsAnyKeyword(strippedTitle, strippedText, strippedSub, SPAM_KEYWORDS)) {
            return NavParseResult.Ignored
        }

        val distanceMatch = DISTANCE_REGEX.find(cleanTitle) ?: DISTANCE_REGEX.find(cleanText)
        val distance = distanceMatch?.groupValues?.get(1)?.trim().orEmpty()

        val textNoDist = if (distance.isNotEmpty()) cleanText.replace(distance, "") else cleanText
        val titleNoDist = if (distance.isNotEmpty()) cleanTitle.replace(distance, "") else cleanTitle
        val etaMatch = ETA_REGEX.find(cleanSub)
            ?: ETA_REGEX.find(textNoDist)
            ?: ETA_REGEX.find(titleNoDist)
        val eta = etaMatch?.groupValues?.get(1)?.trim().orEmpty()

        // Inspect title first so street names in text (e.g. "ул. Кольцевая") never hijack the maneuver icon
        val titleIcon = resolveManeuverIcon(lowerTitle)
        val icon = if (titleIcon != "➤") {
            titleIcon
        } else {
            val textIcon = resolveManeuverIcon(lowerText)
            if (textIcon != "➤") textIcon else resolveManeuverIcon(lowerSub)
        }

        // Require at least a distance or recognizable maneuver cue
        val hasManeuverCue = icon != "➤" || distance.isNotEmpty()
        if (!hasManeuverCue) return NavParseResult.Ignored

        val primaryText = when {
            cleanText.isNotEmpty() && cleanText != distance -> cleanText
            cleanTitle.isNotEmpty() && cleanTitle != distance -> titleNoDist.trim(' ', '·', '•', '-', ',')
            else -> "Двигайтесь по маршруту"
        }.ifEmpty { "Двигайтесь по маршруту" }

        return NavParseResult.Maneuver(
            NavInstruction(
                icon = icon,
                distance = distance.ifEmpty { "Скоро" },
                streetOrAction = primaryText,
                eta = eta,
                sourcePackage = packageName
            )
        )
    }

    /**
     * Only clear active navigation HUD when the exact tracked navigation notification key is removed,
     * never when an unrelated auxiliary Yandex Maps notification disappears.
     */
    fun shouldClearOnNotificationRemoved(activeNavKey: String?, removedKey: String?): Boolean =
        activeNavKey != null && removedKey != null && activeNavKey == removedKey

    private val STREET_PREFIX_REGEX = Regex(
        """(?:^|[\s,•·\-])(?:ул\.?|улиц[аеуой]?|пр-?т\.?|пр\.?|проспект[аеу]?|пер\.?|переул[а-яё]++|бул\.?|бульвар[аеу]?|пл\.?|площад[ьие]|ш\.?|шоссе|наб\.?|набережная)(?:\s++(?!(?:поверн|держит|возьмит|съезд|разворот|кругов|направо|налево|правее|левее|прямо|затем|далее|через))[а-яёa-z0-9\-\.]++){1,3}""",
        RegexOption.IGNORE_CASE
    )
    private val STREET_SUFFIX_REGEX = Regex(
        """(?<![а-яёa-z0-9\-])(?:(?!(?:поверн|держит|возьмит|съезд|разворот|кругов|направо|налево|правее|левее|прямо|затем|далее|через|на\s|по\s|в\s|к\s))[а-яёa-z0-9\-]++\s++){1,3}(?:улиц[аеуой]?|проспект[аеу]?|переул[а-яё]++|шоссе|бульвар[аеу]?|площад[ьие])(?=$|[\s,•·\-])""",
        RegexOption.IGNORE_CASE
    )
    private val WORD_RIGHT_REGEX = Regex("""\bright\b""", RegexOption.IGNORE_CASE)
    private val WORD_LEFT_REGEX = Regex("""\bleft\b""", RegexOption.IGNORE_CASE)

    private fun normalizeField(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val bounded = if (raw.length > MAX_INPUT_LEN) raw.substring(0, MAX_INPUT_LEN) else raw
        var needsRewrite = false
        for (i in 0 until bounded.length) {
            val ch = bounded[i]
            if (isUnicodeHorizontalSpace(ch) || isZeroWidthChar(ch)) {
                needsRewrite = true
                break
            }
        }
        if (!needsRewrite) return bounded.trim()
        val sb = StringBuilder(bounded.length)
        for (i in 0 until bounded.length) {
            val ch = bounded[i]
            when {
                isZeroWidthChar(ch) -> Unit
                isUnicodeHorizontalSpace(ch) -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    private fun isUnicodeHorizontalSpace(ch: Char): Boolean =
        ch == '\u00A0' || ch == '\u2009' || ch == '\u202F' ||
            ch == '\u2007' || ch == '\u2008' || ch == '\u200A' ||
            (ch in '\u2002'..'\u2006')

    private fun isZeroWidthChar(ch: Char): Boolean =
        ch == '\u200B' || ch == '\u200C' || ch == '\u200D' || ch == '\uFEFF' || ch == '\u2060'

    private fun containsAnyKeyword(a: String, b: String, c: String, keywords: List<String>): Boolean {
        for (kw in keywords) {
            if ((a.isNotEmpty() && a.contains(kw)) ||
                (b.isNotEmpty() && b.contains(kw)) ||
                (c.isNotEmpty() && c.contains(kw))
            ) {
                return true
            }
        }
        return false
    }

    private fun stripStreetNames(lower: String): String {
        if (lower.isEmpty()) return lower
        val safe = normalizeField(lower)
        if (safe.isEmpty()) return safe
        return safe
            .replace(STREET_PREFIX_REGEX, " ")
            .replace(STREET_SUFFIX_REGEX, " ")
    }

    fun resolveManeuverIcon(lowerText: String): String {
        val cleaned = stripStreetNames(lowerText)
        return when {
            cleaned.contains("разворот") || cleaned.contains("u-turn") -> "↶"
            cleaned.contains("кругов") || cleaned.contains("кольц") || cleaned.contains("roundabout") -> "⟲"
            cleaned.contains("правее") || cleaned.contains("keep right") || cleaned.contains("slight right") -> "↗"
            cleaned.contains("левее") || cleaned.contains("keep left") || cleaned.contains("slight left") -> "↖"
            cleaned.contains("направо") || cleaned.contains("справа") || cleaned.contains("turn right") || WORD_RIGHT_REGEX.containsMatchIn(cleaned) -> "↱"
            cleaned.contains("налево") || cleaned.contains("слева") || cleaned.contains("turn left") || WORD_LEFT_REGEX.containsMatchIn(cleaned) -> "↰"
            cleaned.contains("прямо") || cleaned.contains("straight") || cleaned.contains("continue") -> "↑"
            cleaned.contains("финиш") || cleaned.contains("finish") -> "🏁"
            else -> "➤"
        }
    }
}
