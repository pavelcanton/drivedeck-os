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
    private val ALLOWED_SCHEMELESS_HOSTS: Set<String> = ALLOWED_TWO_GIS_HOSTS + setOf(
        "yandex.ru", "maps.yandex.ru", "m.maps.yandex.ru", "www.yandex.ru",
        "yandex.com", "maps.yandex.com", "m.maps.yandex.com", "www.yandex.com",
        "ya.cc"
    )
    private val ALLOWED_STANDALONE_SCHEMES: Set<String> = setOf("http", "https", "dgis", "yandexmaps", "yandexnavi")
    private val WS_SPLIT_RE = Regex("""\s+""")
    private val COLON_SCHEME_RE = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*):.+$""")
    private val SCHEMELESS_URL_RE = Regex(
        """^(?://)?(?:([^\s/@?#]++)@)?(localhost\.?|\d{1,3}(?:\.\d{1,3}){3}|[a-z0-9-]++(?:\.[a-z0-9-]++)*\.[a-z][a-z0-9-]++\.?)(?::(\d++))?([/?#].*)$""",
        RegexOption.IGNORE_CASE
    )
    private val SMUGGLED_TAIL_SCHEME_RE = Regex(
        """(?:(?<![a-zA-Z0-9+.-])geo(?::|%3a)|://|%3a%2f%2f|[?&#=,][a-zA-Z][a-zA-Z0-9+.-]*(?::|%3a))""",
        RegexOption.IGNORE_CASE
    )
    private val GEO_URI_SPAN_RE = Regex(
        """(?<![\dA-Za-z._/:-])geo:([^\s<>"'(]++(?:\([^()<>"'\r\n]*+\)|[^\s<>"']++)*+)""",
        RegexOption.IGNORE_CASE
    )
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
     * standalone URL-span isolation, fragment-before-query enforcement, and exact provider tracking).
     */
    fun parseSharedLink(rawText: String?): ParsedDeepLinkResult? {
        if (rawText.isNullOrBlank()) return null
        val text = rawText.trim().take(2_048)

        val standaloneUrls = ArrayList<String>(2)
        var sawDgisToken = false
        for (rawWord in text.split(WS_SPLIT_RE)) {
            val token = stripOuterUrlWrappers(rawWord)
            if (token.isEmpty()) continue
            val schemeSep = token.indexOf("://")
            if (schemeSep >= 0) {
                val schemePrefix = token.substring(0, schemeSep).lowercase(Locale.ROOT)
                val afterAuthority = token.substring(schemeSep + 3)
                val tailIdx = afterAuthority.indexOfAny(charArrayOf('?', '#'))
                val hasNestedScheme = token.indexOf("://", schemeSep + 3) >= 0 ||
                    token.contains("%3a%2f%2f", ignoreCase = true) ||
                    (tailIdx >= 0 && hasSmuggledSchemeInTail(afterAuthority.substring(tailIdx)))
                if (schemePrefix !in ALLOWED_STANDALONE_SCHEMES || hasNestedScheme) {
                    return null
                }
                if (schemePrefix == "dgis") sawDgisToken = true
                parseStrictTwoGisToken(token)?.let {
                    return ParsedDeepLinkResult(it, NavDeepLinkProvider.TWO_GIS)
                }
                standaloneUrls.add(token)
            } else if (isUntrustedSchemelessUrl(token)) {
                return null
            }
        }
        if (sawDgisToken) return null

        val target = YandexLinkParser.parseSharedText(text) ?: return null
        val provider = resolveYandexOrGeoProvider(standaloneUrls, text)
        return ParsedDeepLinkResult(target, provider)
    }

    private fun hasSmuggledSchemeInTail(tail: String): Boolean =
        SMUGGLED_TAIL_SCHEME_RE.containsMatchIn(tail)

    private fun isUntrustedSchemelessUrl(token: String): Boolean {
        val colonMatch = COLON_SCHEME_RE.matchEntire(token)
        if (colonMatch != null) {
            if (!colonMatch.groupValues[1].equals("geo", ignoreCase = true)) return true
            val qIdx = token.indexOfAny(charArrayOf('?', '#'))
            return qIdx >= 0 && hasSmuggledSchemeInTail(token.substring(qIdx))
        }
        val match = SCHEMELESS_URL_RE.matchEntire(token) ?: return token.startsWith("//")
        if (match.groupValues[1].isNotEmpty() || match.groupValues[3].isNotEmpty()) return true
        val host = match.groupValues[2].lowercase(Locale.ROOT)
        if (host !in ALLOWED_SCHEMELESS_HOSTS) return true
        return hasSmuggledSchemeInTail(match.groupValues[4])
    }

    private fun resolveYandexOrGeoProvider(standaloneUrls: List<String>, text: String): NavDeepLinkProvider {
        for (url in standaloneUrls) {
            if (YandexLinkParser.parseSharedText(url) != null) return NavDeepLinkProvider.YANDEX
        }
        for (geoMatch in GEO_URI_SPAN_RE.findAll(text)) {
            if (YandexLinkParser.parseSharedText(geoMatch.value) != null) {
                return NavDeepLinkProvider.GEO_URI
            }
        }
        return NavDeepLinkProvider.YANDEX
    }

    private fun stripOuterUrlWrappers(raw: String): String {
        var start = 0
        var end = raw.length
        while (start < end && raw[start] in "([<\"'") start++
        while (end > start && raw[end - 1] in ".,;:!?)>]\"'") end--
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
