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
    ORGANIC_MAPS("Organic Maps"),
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
    private val ALLOWED_TWO_GIS_SHORT_HOSTS: Set<String> = setOf("go.2gis.com")
    private val ALLOWED_ORGANIC_MAPS_HOSTS: Set<String> = setOf(
        "omaps.app", "www.omaps.app", "comaps.at", "www.comaps.at"
    )
    private val ALLOWED_YANDEX_HOSTS: Set<String> = setOf(
        "yandex.ru", "maps.yandex.ru", "m.maps.yandex.ru", "www.yandex.ru",
        "yandex.com", "maps.yandex.com", "m.maps.yandex.com", "www.yandex.com",
        "ya.cc"
    )
    private val ALLOWED_STANDALONE_SCHEMES: Set<String> = setOf("http", "https", "dgis", "yandexmaps", "yandexnavi", "om")
    private val SMUGGLED_TAIL_SCHEME_RE = Regex(
        """(?:://|%3a%2f%2f|(?:^|[^a-zA-Z0-9+.-])(?:geo|intent|javascript|data|file|content|tel|mailto|sms|market|about|blob|vbscript|dgis|yandexmaps|yandexnavi|maps|comgooglemaps|om|organicmaps)(?::|%3a))""",
        RegexOption.IGNORE_CASE
    )
    private val HOUSE_FRACTION_OR_DATE_RE = Regex("""^\d{1,5}[A-Za-zА-Яа-яЁё]?/\d{1,5}(?:/\d{1,5})?[A-Za-zА-Яа-яЁё]?$""")
    private val CLOCK_TIME_OR_RANGE_RE = Regex("""^\d{1,2}:\d{2}(?::\d{2})?(?:[-–—]\d{1,2}:\d{2}(?::\d{2})?)?$""")
    private val ASCII_SCHEME_PREFIX_RE = Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")
    private val ASCII_HOST_PREFIX_RE = Regex("""^(?:localhost|(?:[A-Za-z0-9-]+\.)+[A-Za-z0-9-]*)(?::\d+)?$""", RegexOption.IGNORE_CASE)
    private val ASCII_SLASH_SLUG_RE = Regex("""^[A-Za-z][A-Za-z0-9._-]*/[A-Za-z0-9._~/%+-]+$""")
    private val COORD_PAIR = """([+-]?\d+(?:\.\d+)?)(?:%2C|,)([+-]?\d+(?:\.\d+)?)"""
    private val OPT_OBJ_ID = """(?:(?:%3B|;)[^/\s|?&#]+)?"""
    private val ROUTE_SEARCH_FROM_TO_PATH_RE = Regex(
        """^/(?:[^/\s]+/)?routeSearch(?:/rsType/\w+)?/from/$COORD_PAIR/to/$COORD_PAIR(?:/.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val ROUTE_SEARCH_TO_PATH_RE = Regex(
        """^/(?:[^/\s]+/)?routeSearch(?:/rsType/\w+)?/to/$COORD_PAIR(?:/.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private const val MAX_TWO_GIS_WAYPOINTS = 16
    private const val MAX_TWO_GIS_DIRECTIONS_LEN = 1_024
    private val TWO_GIS_DIRECTIONS_PREFIX_RE = Regex(
        """^/(?:[^/\s]+/)?directions/points/([^/\s?#]*)(?:/.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val TWO_GIS_PIPE_SEP_RE = Regex("""%7C|\|""", RegexOption.IGNORE_CASE)
    private val TWO_GIS_WAYPOINT_RE = Regex("""^$COORD_PAIR$OPT_OBJ_ID$""", RegexOption.IGNORE_CASE)
    private val TWO_GIS_GEO_OR_FIRM_PATH_RE = Regex(
        """^/(?:[^/\s]+/)?(?:geo|firm|building|branch|station|object)(?:/[^/\s]+)?/$COORD_PAIR(?:/.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val TWO_GIS_QUERY_M_RE = Regex(
        """(?:^|&)m=$COORD_PAIR(?:(?:/|%2F)\d+(?:\.\d+)?)?(?=&|$)""",
        RegexOption.IGNORE_CASE
    )
    private val CLEAR_DEC_COORD_RE = Regex("""^-?\d+\.\d+$""")
    private val SHORT_SEG_RE = Regex("""^[A-Za-z0-9._~-]+$""")
    private const val GE0_BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun isAllowedTwoGisRedirectHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        return h in ALLOWED_TWO_GIS_SHORT_HOSTS || h in ALLOWED_TWO_GIS_HOSTS
    }

    /**
     * Parses any shared text/URL across host-allowlisted 2GIS (`dgis://2gis.*`, `https://2gis.*`)
     * and standard [YandexLinkParser] targets (including `yandexnavi://build_route_on_map` with
     * strict whitelist token isolation, fragment-before-query enforcement, and exact provider tracking).
     */
    fun parseSharedLink(rawText: String?): ParsedDeepLinkResult? {
        if (rawText.isNullOrEmpty()) return null
        val text = rawText.take(2_048).trim()
        if (text.isEmpty()) return null

        var sawUrlOrUriToken = false
        var twoGisTarget: ParsedRouteTarget? = null
        var organicMapsTarget: ParsedRouteTarget? = null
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
                        "om" -> {
                            val parsed = parseOrganicMapsToken(token) ?: return null
                            if (organicMapsTarget == null) organicMapsTarget = parsed
                        }
                        "http", "https" -> {
                            val host = extractStrictHttpHost(token) ?: return null
                            when {
                                host in ALLOWED_TWO_GIS_HOSTS -> {
                                    if (twoGisTarget == null) twoGisTarget = parseStrictTwoGisToken(token)
                                }
                                host in ALLOWED_TWO_GIS_SHORT_HOSTS -> {
                                    if (twoGisTarget == null) twoGisTarget = parseTwoGisShortLink(token)
                                }
                                host in ALLOWED_ORGANIC_MAPS_HOSTS -> {
                                    if (organicMapsTarget == null) organicMapsTarget = parseOrganicMapsToken(token)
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
                        host in ALLOWED_TWO_GIS_SHORT_HOSTS -> {
                            if (twoGisTarget == null) twoGisTarget = parseTwoGisShortLink(promoted)
                        }
                        host in ALLOWED_ORGANIC_MAPS_HOSTS -> {
                            if (organicMapsTarget == null) organicMapsTarget = parseOrganicMapsToken(promoted)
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
            twoGisTarget != null -> ParsedDeepLinkResult(applyProseFallbackLabel(twoGisTarget, text), NavDeepLinkProvider.TWO_GIS)
            organicMapsTarget != null -> ParsedDeepLinkResult(applyProseFallbackLabel(organicMapsTarget, text), NavDeepLinkProvider.ORGANIC_MAPS)
            yandexTarget != null -> ParsedDeepLinkResult(applyProseFallbackLabel(yandexTarget, text), NavDeepLinkProvider.YANDEX)
            geoTarget != null -> ParsedDeepLinkResult(applyProseFallbackLabel(geoTarget, text), NavDeepLinkProvider.GEO_URI)
            !sawUrlOrUriToken -> YandexLinkParser.parseSharedText(text)?.let { ParsedDeepLinkResult(it, NavDeepLinkProvider.YANDEX) }
            else -> null
        }
    }

    private fun hasSmuggledSchemeInTail(tail: String): Boolean =
        SMUGGLED_TAIL_SCHEME_RE.containsMatchIn(tail)

    private fun isUrlLikeToken(token: String): Boolean {
        if (token.indexOfAny(charArrayOf('?', '=', '@', '\\')) >= 0) return true
        if (token.contains("%3a", ignoreCase = true) || token.contains("%2f", ignoreCase = true)) return true
        if (token.startsWith("//") || hasSmuggledSchemeInTail(token)) return true
        if ('#' in token && isAsciiHostPrefix(token.substringBefore('#'))) return true
        if ('/' in token && !HOUSE_FRACTION_OR_DATE_RE.matches(token) &&
            (isAsciiHostPrefix(token.substringBefore('/')) || ASCII_SLASH_SLUG_RE.matches(token))
        ) return true
        if (':' in token && !CLOCK_TIME_OR_RANGE_RE.matches(token)) {
            return ASCII_SCHEME_PREFIX_RE.containsMatchIn(token) || isAsciiHostPrefix(token.substringBefore(':'))
        }
        return false
    }

    private fun isAsciiHostPrefix(prefix: String): Boolean =
        prefix.isNotEmpty() && ASCII_HOST_PREFIX_RE.matches(prefix)

    private fun extractStrictHttpHost(token: String): String? {
        val head = token.substringBefore('#').substringBefore('?').replace("|", "%7C")
        val uri = try { URI(head) } catch (_: Exception) { return null }
        val auth = uri.rawAuthority ?: return null
        val allowedPort = uri.port == -1 || (uri.scheme.equals("https", ignoreCase = true) && uri.port == 443)
        if (uri.rawUserInfo != null || '@' in auth || !allowedPort) return null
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
            while (i < n && isTokenSpace(text[i])) i++
            if (i >= n) break
            val start = i
            var probe = i
            while (probe < n && text[probe] in "(<\"'") probe++
            if (text.regionMatches(probe, "geo:", 0, 4, ignoreCase = true)) {
                i = probe + 4
                var innerParenDepth = 0
                while (i < n) {
                    val ch = text[i]
                    if (ch == '\r' || ch == '\n' || ch == '<' || ch == '>') break
                    if (innerParenDepth == 0) {
                        if (ch == '"' || ch == '\'' || isTokenSpace(ch)) break
                        if (ch == '(') innerParenDepth = 1
                    } else {
                        if (ch == '(') innerParenDepth++
                        else if (ch == ')') innerParenDepth--
                    }
                    i++
                }
                while (i < n && !isTokenSpace(text[i])) i++
            } else {
                while (i < n && !isTokenSpace(text[i])) i++
            }
            tokens.add(text.substring(start, i))
        }
        return tokens
    }

    private fun isTokenSpace(ch: Char): Boolean =
        ch.isWhitespace() || Character.getType(ch) == Character.SPACE_SEPARATOR.toInt()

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
        val allowedPort = uri.port == -1 || (scheme == "https" && uri.port == 443)
        if (uri.rawUserInfo != null || '@' in auth || !allowedPort) return null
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
        TWO_GIS_DIRECTIONS_PREFIX_RE.matchEntire(rawPath)?.let { m ->
            return parseTwoGisDirectionsPoints(m.groupValues[1])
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

    private fun parseTwoGisDirectionsPoints(rawPointsSeg: String): ParsedRouteTarget? {
        if (rawPointsSeg.isEmpty() || rawPointsSeg.length > MAX_TWO_GIS_DIRECTIONS_LEN) return null
        val segs = rawPointsSeg.split(TWO_GIS_PIPE_SEP_RE, limit = MAX_TWO_GIS_WAYPOINTS + 2)
        if (segs.size < 2 || segs.size > MAX_TWO_GIS_WAYPOINTS) return null
        val destIdx = segs.indexOfLast { it.isNotEmpty() }
        if (destIdx < 1) return null
        for (seg in segs) {
            if (seg.isNotEmpty() && !TWO_GIS_WAYPOINT_RE.matches(seg)) return null
        }
        val destMatch = TWO_GIS_WAYPOINT_RE.matchEntire(segs[destIdx]) ?: return null
        val dest = parseValidCoord(destMatch.groupValues[2], destMatch.groupValues[1]) ?: return null
        val origin = if (segs[0].isNotEmpty()) {
            TWO_GIS_WAYPOINT_RE.matchEntire(segs[0])?.let { parseValidCoord(it.groupValues[2], it.groupValues[1]) }
        } else null
        return ParsedRouteTarget(
            destLat = dest.first,
            destLon = dest.second,
            label = "Маршрут 2ГИС",
            originLat = origin?.first,
            originLon = origin?.second
        )
    }

    private fun parseTwoGisShortLink(token: String): ParsedRouteTarget? {
        val uri = try { URI(token) } catch (_: Exception) { return null }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null || (uri.port != -1 && uri.port != 443)) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host !in ALLOWED_TWO_GIS_SHORT_HOSTS) return null
        val rawPath = uri.rawPath.orEmpty()
        val rawQuery = uri.rawQuery.orEmpty()
        if (!rawPath.startsWith("/") || rawPath.length !in 2..256 ||
            rawPath.contains("//") || rawPath.contains("..") || rawPath.contains('\\') ||
            rawPath.contains("%2e", ignoreCase = true) || rawPath.contains("%2f", ignoreCase = true) ||
            rawPath.any { it < ' ' } || rawQuery.any { it < ' ' }
        ) return null
        val segs = rawPath.substring(1).split('/')
        if (segs.any { it == "." || it == ".." || !SHORT_SEG_RE.matches(it) }) return null
        return ParsedRouteTarget(Double.NaN, Double.NaN, label = "", shortLinkUrl = token)
    }

    private fun parseOrganicMapsToken(token: String): ParsedRouteTarget? {
        val beforeFrag = token.substringBefore('#')
        val qIdx = beforeFrag.indexOf('?')
        val head = if (qIdx >= 0) beforeFrag.substring(0, qIdx) else beforeFrag
        val rawQuery = if (qIdx >= 0 && qIdx + 1 < beforeFrag.length) beforeFrag.substring(qIdx + 1) else ""
        val schemeSep = head.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = head.substring(0, schemeSep).lowercase(Locale.ROOT)
        val afterScheme = head.substring(schemeSep + 3)
        val pathBody: String
        val action: String
        if (scheme == "om") {
            if (afterScheme.contains('@')) return null
            val slashIdx = afterScheme.indexOf('/')
            val firstSeg = if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme
            action = firstSeg.lowercase(Locale.ROOT)
            pathBody = afterScheme
        } else {
            val uri = try { URI(head) } catch (_: Exception) { return null }
            val allowedPort = uri.port == -1 || (scheme == "https" && uri.port == 443)
            if (uri.rawUserInfo != null || uri.userInfo != null || !allowedPort) return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            if (host !in ALLOWED_ORGANIC_MAPS_HOSTS) return null
            pathBody = uri.rawPath.orEmpty().trimStart('/')
            action = pathBody.substringBefore('/').lowercase(Locale.ROOT)
        }
        if ((action == "route" || action == "map") && rawQuery.isNotEmpty()) {
            parseOrganicMapsQuery(action, rawQuery)?.let { return it }
        }
        parseClearOrganicMapsPath(pathBody)?.let { return it }
        parseGe0Path(pathBody)?.let { return it }
        return null
    }

    private fun parseOrganicMapsQuery(action: String, rawQuery: String): ParsedRouteTarget? {
        val params = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = YandexLinkParser.decodeUrl(if (eq >= 0) pair.substring(0, eq) else pair).lowercase(Locale.ROOT)
            if (key.isNotEmpty() && key !in params) {
                params[key] = YandexLinkParser.decodeUrl(if (eq >= 0) pair.substring(eq + 1) else "")
            }
        }
        if (action == "route") {
            val dll = params["dll"]?.split(',')?.takeIf { it.size == 2 } ?: return null
            val dest = parseValidCoord(dll[0].trim(), dll[1].trim()) ?: return null
            val sll = params["sll"]?.split(',')?.takeIf { it.size == 2 }
            val orig = if (sll != null) parseValidCoord(sll[0].trim(), sll[1].trim()) else null
            val label = StrictJsonGuard.sanitizeDisplayText((params["daddr"] ?: params["n"]).orEmpty(), 64)
            return ParsedRouteTarget(dest.first, dest.second, orig?.first, orig?.second, label)
        }
        val llRaw = params["ll"] ?: params["v1"] ?: return null
        val ll = llRaw.split(',').takeIf { it.size == 2 } ?: return null
        val dest = parseValidCoord(ll[0].trim(), ll[1].trim()) ?: return null
        val label = StrictJsonGuard.sanitizeDisplayText((params["n"] ?: params["name"]).orEmpty(), 64)
        return ParsedRouteTarget(dest.first, dest.second, label = label)
    }

    private fun parseClearOrganicMapsPath(pathBody: String): ParsedRouteTarget? {
        val comma = pathBody.indexOf(',')
        if (comma <= 0) return null
        val slash = pathBody.indexOf('/', comma + 1)
        val latStr = pathBody.substring(0, comma)
        val lonStr = if (slash < 0) pathBody.substring(comma + 1) else pathBody.substring(comma + 1, slash)
        if (!CLEAR_DEC_COORD_RE.matches(latStr) || !CLEAR_DEC_COORD_RE.matches(lonStr)) return null
        val dest = parseValidCoord(latStr, lonStr) ?: return null
        val rawName = if (slash >= 0 && slash + 1 < pathBody.length) decodeGe0Name(pathBody.substring(slash + 1)) else ""
        return ParsedRouteTarget(dest.first, dest.second, label = rawName)
    }

    private fun parseGe0Path(pathBody: String): ParsedRouteTarget? {
        if (pathBody.length < 10) return null
        if (pathBody.length > 10 && pathBody[10] != '/') return null
        if (decodeGe0Base64Char(pathBody[0]) < 0) return null
        var latInt = 0
        var lonInt = 0
        var shift = 27
        for (i in 1..9) {
            val a = decodeGe0Base64Char(pathBody[i])
            if (a < 0) return null
            val lat1 = (((a ushr 5) and 1) shl 2) or (((a ushr 3) and 1) shl 1) or ((a ushr 1) and 1)
            val lon1 = (((a ushr 4) and 1) shl 2) or (((a ushr 2) and 1) shl 1) or (a and 1)
            latInt = latInt or (lat1 shl shift)
            lonInt = lonInt or (lon1 shl shift)
            shift -= 3
        }
        latInt += 4 // middleOfSquare = 1 << (3 * (10 - 9) - 1)
        lonInt += 4
        val maxValue = (1 shl 30) - 1
        val lat = latInt.toDouble() / maxValue.toDouble() * 180.0 - 90.0
        val lon = lonInt.toDouble() / (maxValue.toDouble() + 1.0) * 360.0 - 180.0
        if (!GeoCoordBounds.isValidMercatorCoord(lat, lon)) return null
        val label = if (pathBody.length > 11) decodeGe0Name(pathBody.substring(11)) else ""
        return ParsedRouteTarget(lat, lon, label = label)
    }

    private fun decodeGe0Base64Char(c: Char): Int = GE0_BASE64_ALPHABET.indexOf(c)

    private fun decodeGe0Name(raw: String): String {
        val decoded = YandexLinkParser.decodeUrl(raw.take(256))
        val sb = StringBuilder(decoded.length)
        for (ch in decoded) sb.append(if (ch == '_') ' ' else ch)
        return StrictJsonGuard.sanitizeDisplayText(sb.toString(), 64)
    }
}
