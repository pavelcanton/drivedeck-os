package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import tools.hulauncher.domain.GeoCoordBounds
import tools.hulauncher.domain.ParsedRouteTarget
import tools.hulauncher.domain.YandexLinkParser
import java.net.URI
import java.util.Locale

enum class NavDeepLinkProvider(val labelRu: String) {
    TWO_GIS("2ГИС"),
    YANDEX("Яндекс"),
    GEO_URI("GEO")
}

@Immutable
data class ParsedDeepLinkResult(
    val target: ParsedRouteTarget,
    val provider: NavDeepLinkProvider
)

/**
 * Pure-JVM parser & outbound URI builder for 2GIS (`2gis.ru`, `dgis://`), delegated Yandex
 * `yandexnavi://build_route_on_map`, and universal fallback to [YandexLinkParser].
 * Enforces SEC-007 standalone URL-span isolation, `java.net.URI` authority/host allowlisting,
 * and userinfo rejection while preserving 2GIS `lon,lat` vs Yandex/GEO `lat,lon` order.
 */
object TwoGisAndDeepLinkParser {
    private val ALLOWED_TWO_GIS_HOSTS: Set<String> = setOf(
        "2gis.ru", "www.2gis.ru", "m.2gis.ru",
        "2gis.kz", "www.2gis.kz", "m.2gis.kz",
        "2gis.kg", "www.2gis.kg", "m.2gis.kg",
        "2gis.uz", "www.2gis.uz", "m.2gis.uz",
        "2gis.ae", "www.2gis.ae", "m.2gis.ae"
    )
    private val ALLOWED_YANDEX_HOSTS: Set<String> = setOf(
        "yandex.ru", "maps.yandex.ru", "m.maps.yandex.ru", "www.yandex.ru",
        "yandex.com", "maps.yandex.com", "m.maps.yandex.com", "www.yandex.com",
        "ya.cc"
    )
    private val ALLOWED_STANDALONE_SCHEMES: Set<String> = setOf("http", "https", "dgis", "yandexmaps", "yandexnavi")
    private val SMUGGLED_TAIL_SCHEME_RE = Regex(
        """(?:://|%3a%2f%2f|(?:^|[^a-zA-Z0-9+.-])(?:geo|intent|javascript|data|file|content|tel|mailto|sms|market|about|blob|vbscript|dgis|yandexmaps|yandexnavi|maps|comgooglemaps|om|organicmaps)(?::|%3a))""",
        RegexOption.IGNORE_CASE
    )
    private val HOUSE_FRACTION_OR_DATE_RE = Regex("""^\d{1,5}[A-Za-zА-Яа-яЁё]?/\d{1,5}(?:/\d{1,5})?[A-Za-zА-Яа-яЁё]?$""")
    private val CLOCK_TIME_RE = Regex("""^\d{1,2}:\d{2}(?::\d{2})?$""")
    private val COORD_PAIR = """([+-]?\d+(?:\.\d+)?)(?:%2C|,)([+-]?\d+(?:\.\d+)?)"""
    private val ROUTE_SEARCH_FROM_TO_PATH_RE = Regex(
        """^/(?:[^/\s]+/)?routeSearch(?:/rsType/\w+)?/from/$COORD_PAIR/to/$COORD_PAIR(?:/.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val ROUTE_SEARCH_TO_PATH_RE = Regex(
        """^/(?:[^/\s]+/)?routeSearch(?:/rsType/\w+)?/to/$COORD_PAIR(?:/.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val TWO_GIS_DIRECTIONS_PATH_RE = Regex(
        """^/(?:[^/\s]+/)?directions/points/(?:$COORD_PAIR)?(?:%7C|\|)$COORD_PAIR(?:/.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val TWO_GIS_GEO_OR_FIRM_PATH_RE = Regex(
        """^/(?:[^/\s]+/)?(?:geo|firm|building|branch|station|object)(?:/[^/\s]+)?/$COORD_PAIR(?:/.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val TWO_GIS_QUERY_M_RE = Regex(
        """(?:^|&)m=$COORD_PAIR(?:(?:/|%2F)\d+(?:\.\d+)?)?(?=&|$)""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Parses any shared text/URL across host-allowlisted 2GIS (`dgis://2gis.*`, `https://2gis.*`)
     * and standard [YandexLinkParser] targets (including `yandexnavi://build_route_on_map` with
     * strict whitelist token isolation, fragment-before-query enforcement, and exact provider tracking).
     */
    fun parseSharedLink(rawText: String?): ParsedDeepLinkResult? {
        if (rawText.isNullOrBlank()) return null
        val text = rawText.trim().take(2_048)

        var sawUrlOrUriToken = false
        var twoGisTarget: ParsedRouteTarget? = null
        var yandexTarget: ParsedRouteTarget? = null
        var geoTarget: ParsedRouteTarget? = null

        for (rawWord in tokenizeSpans(text)) {
            val token = stripOuterUrlWrappers(rawWord)
            if (token.isEmpty()) continue
            val schemeSep = token.indexOf("://")
            when {
                schemeSep >= 0 -> {
                    sawUrlOrUriToken = true
                    val schemePrefix = token.substring(0, schemeSep).lowercase(Locale.ROOT)
                    val afterAuthority = token.substring(schemeSep + 3)
                    val tailIdx = afterAuthority.indexOfAny(charArrayOf('?', '#'))
                    val hasNestedScheme = token.indexOf("://", schemeSep + 3) >= 0 ||
                        token.contains("%3a%2f%2f", ignoreCase = true) ||
                        (tailIdx >= 0 && hasSmuggledSchemeInTail(afterAuthority.substring(tailIdx)))
                    if (schemePrefix !in ALLOWED_STANDALONE_SCHEMES || hasNestedScheme) return null
                    when (schemePrefix) {
                        "dgis" -> {
                            val parsed = parseStrictTwoGisToken(token) ?: return null
                            if (twoGisTarget == null) twoGisTarget = parsed
                        }
                        "http", "https" -> {
                            val host = extractStrictHttpHost(token) ?: return null
                            when {
                                host in ALLOWED_TWO_GIS_HOSTS -> {
                                    if (twoGisTarget == null) twoGisTarget = parseStrictTwoGisToken(token)
                                }
                                host in ALLOWED_YANDEX_HOSTS -> {
                                    if (yandexTarget == null) yandexTarget = YandexLinkParser.parseSharedText(token)
                                }
                            }
                        }
                        else -> {
                            if (yandexTarget == null) yandexTarget = YandexLinkParser.parseSharedText(token)
                        }
                    }
                }
                token.startsWith("geo:", ignoreCase = true) -> {
                    sawUrlOrUriToken = true
                    if (hasSmuggledSchemeInTail(token.substring(4))) return null
                    if (geoTarget == null) geoTarget = YandexLinkParser.parseSharedText(token)
                }
                isUrlLikeToken(token) -> {
                    sawUrlOrUriToken = true
                    val delimIdx = token.indexOfAny(charArrayOf('/', '?', '#'))
                    if (delimIdx <= 0) return null
                    val hostRaw = token.substring(0, delimIdx)
                    if (hostRaw.indexOfAny(charArrayOf('@', ':', '=', '\\', '[')) >= 0) return null
                    val host = hostRaw.lowercase(Locale.ROOT)
                    val rest = token.substring(delimIdx)
                    if (hasSmuggledSchemeInTail(rest)) return null
                    val promoted = "https://$token"
                    when {
                        host in ALLOWED_TWO_GIS_HOSTS -> {
                            if (twoGisTarget == null) twoGisTarget = parseStrictTwoGisToken(promoted)
                        }
                        host in ALLOWED_YANDEX_HOSTS -> {
                            if (yandexTarget == null) yandexTarget = YandexLinkParser.parseSharedText(promoted)
                        }
                        else -> return null
                    }
                }
            }
        }

        return when {
            twoGisTarget != null -> ParsedDeepLinkResult(twoGisTarget, NavDeepLinkProvider.TWO_GIS)
            yandexTarget != null -> ParsedDeepLinkResult(applyProseFallbackLabel(yandexTarget, text), NavDeepLinkProvider.YANDEX)
            geoTarget != null -> ParsedDeepLinkResult(applyProseFallbackLabel(geoTarget, text), NavDeepLinkProvider.GEO_URI)
            !sawUrlOrUriToken -> YandexLinkParser.parseSharedText(text)?.let { ParsedDeepLinkResult(it, NavDeepLinkProvider.YANDEX) }
            else -> null
        }
    }

    private fun hasSmuggledSchemeInTail(tail: String): Boolean =
        SMUGGLED_TAIL_SCHEME_RE.containsMatchIn(tail)

    private fun isUrlLikeToken(token: String): Boolean {
        if (token.indexOfAny(charArrayOf('?', '#', '=', '@', '\\')) >= 0) return true
        if (token.contains("%3a", ignoreCase = true) || token.contains("%2f", ignoreCase = true)) return true
        if ('/' in token && !HOUSE_FRACTION_OR_DATE_RE.matches(token)) return true
        if (':' in token && !CLOCK_TIME_RE.matches(token)) return true
        return false
    }

    private fun extractStrictHttpHost(token: String): String? {
        val head = token.substringBefore('#').substringBefore('?').replace("|", "%7C")
        val uri = try { URI(head) } catch (_: Exception) { return null }
        val auth = uri.rawAuthority ?: return null
        if (uri.rawUserInfo != null || '@' in auth || uri.port != -1) return null
        return uri.host?.lowercase(Locale.ROOT)
    }

    private fun applyProseFallbackLabel(target: ParsedRouteTarget, text: String): ParsedRouteTarget {
        if (target.label.isNotEmpty()) return target
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val hasUrlToken = tokenizeSpans(trimmed).any { raw ->
                val clean = stripOuterUrlWrappers(raw)
                clean.contains("://") || clean.startsWith("geo:", ignoreCase = true) || isUrlLikeToken(clean)
            }
            if (hasUrlToken) continue
            val cleaned = StrictJsonGuard.sanitizeDisplayText(trimmed, 64)
            if (cleaned.isNotEmpty()) return target.copy(label = cleaned)
        }
        return target
    }

    private fun tokenizeSpans(text: String): List<String> {
        val tokens = ArrayList<String>(4)
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && text[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            var probe = i
            while (probe < n && text[probe] in "(<\"'") probe++
            if (text.regionMatches(probe, "geo:", 0, 4, ignoreCase = true)) {
                i = probe + 4
                var innerParenDepth = 0
                while (i < n) {
                    val ch = text[i]
                    if (ch == '\r' || ch == '\n' || ch == '<' || ch == '>' || ch == '"' || ch == '\'') break
                    if (ch.isWhitespace() && innerParenDepth == 0) break
                    if (ch == '(') innerParenDepth++
                    else if (ch == ')' && innerParenDepth > 0) innerParenDepth--
                    i++
                }
                while (i < n && !text[i].isWhitespace()) i++
            } else {
                while (i < n && !text[i].isWhitespace()) i++
            }
            tokens.add(text.substring(start, i))
        }
        return tokens
    }

    private fun stripOuterUrlWrappers(raw: String): String {
        var start = 0
        var end = raw.length
        while (start < end && raw[start] in "(<\"'") start++
        while (end > start && raw[end - 1] in ".,;:!?>\"'") end--
        if (start < end && raw[start] == '[' && raw[end - 1] == ']') {
            val inner = raw.substring(start + 1, end - 1)
            if (!inner.contains("::")) {
                start++
                end--
            }
        }
        var openParens = 0
        var closeParens = 0
        for (idx in start until end) {
            val ch = raw[idx]
            if (ch == '(') openParens++ else if (ch == ')') closeParens++
        }
        while (end > start && raw[end - 1] == ')' && closeParens > openParens) {
            closeParens--
            end--
            while (end > start && raw[end - 1] in ".,;:!?>\"'") end--
        }
        return if (start == 0 && end == raw.length) raw else raw.substring(start, end)
    }

    /** Builds compliant outbound 2GIS car routing URI (`dgis://` uses `lon,lat` order). */
    fun buildTwoGisCarRouteUri(
        destLat: Double,
        destLon: Double,
        fromLat: Double? = null,
        fromLon: Double? = null
    ): String {
        if (!GeoCoordBounds.isValidMercatorCoord(destLat, destLon)) return ""
        val toPart = String.format(Locale.ROOT, "%.6f,%.6f", destLon, destLat)
        return if (fromLat != null && fromLon != null && GeoCoordBounds.isValidMercatorCoord(fromLat, fromLon)) {
            val fromPart = String.format(Locale.ROOT, "%.6f,%.6f", fromLon, fromLat)
            "dgis://2gis.ru/routeSearch/rsType/car/from/$fromPart/to/$toPart"
        } else {
            "dgis://2gis.ru/routeSearch/rsType/car/to/$toPart"
        }
    }

    /** Builds fixed outbound `yandexnavi://build_route_on_map` URI with validated coordinates. */
    fun buildYandexNaviRouteUri(
        destLat: Double,
        destLon: Double,
        fromLat: Double? = null,
        fromLon: Double? = null
    ): String {
        if (!GeoCoordBounds.isValidMercatorCoord(destLat, destLon)) return ""
        val sb = StringBuilder("yandexnavi://build_route_on_map?")
        if (fromLat != null && fromLon != null && GeoCoordBounds.isValidMercatorCoord(fromLat, fromLon)) {
            sb.append(String.format(Locale.ROOT, "lat_from=%.6f&lon_from=%.6f&", fromLat, fromLon))
        }
        sb.append(String.format(Locale.ROOT, "lat_to=%.6f&lon_to=%.6f", destLat, destLon))
        return sb.toString()
    }

    private fun parseValidCoord(latRaw: String, lonRaw: String): Pair<Double, Double>? {
        val lat = latRaw.toDoubleOrNull() ?: return null
        val lon = lonRaw.toDoubleOrNull() ?: return null
        return if (GeoCoordBounds.isValidMercatorCoord(lat, lon)) lat to lon else null
    }

    private fun parseStrictTwoGisToken(token: String): ParsedRouteTarget? {
        val beforeFragment = token.substringBefore('#')
        val headPart = beforeFragment.substringBefore('?').replace("|", "%7C")
        val uri = try { URI(headPart) } catch (_: Exception) { return null }
        val scheme = (uri.scheme ?: return null).lowercase(Locale.ROOT)
        if (scheme != "dgis" && scheme != "https" && scheme != "http") return null
        val auth = uri.rawAuthority ?: return null
        if (uri.rawUserInfo != null || '@' in auth || uri.port != -1) return null
        val host = (uri.host ?: return null).lowercase(Locale.ROOT)
        if (host !in ALLOWED_TWO_GIS_HOSTS) return null

        val rawPath = uri.rawPath ?: ""
        ROUTE_SEARCH_FROM_TO_PATH_RE.matchEntire(rawPath)?.let { m ->
            val dest = parseValidCoord(m.groupValues[4], m.groupValues[3]) ?: return null
            val origin = parseValidCoord(m.groupValues[2], m.groupValues[1])
            return ParsedRouteTarget(
                destLat = dest.first,
                destLon = dest.second,
                label = "Маршрут 2ГИС",
                originLat = origin?.first,
                originLon = origin?.second
            )
        }
        ROUTE_SEARCH_TO_PATH_RE.matchEntire(rawPath)?.let { m ->
            val dest = parseValidCoord(m.groupValues[2], m.groupValues[1]) ?: return null
            return ParsedRouteTarget(destLat = dest.first, destLon = dest.second, label = "Точка 2ГИС")
        }
        TWO_GIS_DIRECTIONS_PATH_RE.matchEntire(rawPath)?.let { m ->
            val dest = parseValidCoord(m.groupValues[4], m.groupValues[3]) ?: return null
            val origin = if (m.groupValues[1].isNotEmpty() && m.groupValues[2].isNotEmpty()) {
                parseValidCoord(m.groupValues[2], m.groupValues[1])
            } else null
            return ParsedRouteTarget(
                destLat = dest.first,
                destLon = dest.second,
                label = "Маршрут 2ГИС",
                originLat = origin?.first,
                originLon = origin?.second
            )
        }
        TWO_GIS_GEO_OR_FIRM_PATH_RE.matchEntire(rawPath)?.let { m ->
            val dest = parseValidCoord(m.groupValues[2], m.groupValues[1])
            if (dest != null) {
                return ParsedRouteTarget(destLat = dest.first, destLon = dest.second, label = "Точка 2ГИС")
            }
        }
        if (scheme == "dgis") return null

        val queryIdx = beforeFragment.indexOf('?')
        if (queryIdx >= 0) {
            val rawQuery = beforeFragment.substring(queryIdx + 1)
            TWO_GIS_QUERY_M_RE.find(rawQuery)?.let { m ->
                val dest = parseValidCoord(m.groupValues[2], m.groupValues[1])
                if (dest != null) {
                    return ParsedRouteTarget(destLat = dest.first, destLon = dest.second, label = "Точка 2ГИС")
                }
            }
        }
        return null
    }
}
