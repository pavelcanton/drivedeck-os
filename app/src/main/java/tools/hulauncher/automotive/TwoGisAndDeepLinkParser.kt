package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import tools.hulauncher.domain.GeoCoordBounds
import tools.hulauncher.domain.ParsedRouteTarget
import tools.hulauncher.domain.YandexLinkParser
import java.net.URLDecoder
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
 * Pure-JVM parser & outbound URI builder for 2GIS (`2gis.ru`, `dgis://`), fixed Yandex
 * `yandexnavi://build_route_on_map`, and universal fallback to [YandexLinkParser].
 * Correctly handles 2GIS `lon,lat` order vs Yandex/GEO `lat,lon` order.
 */
object TwoGisAndDeepLinkParser {
    private val DGIS_TO_RE = Regex(
        """dgis://[^/\s]*/routeSearch/rsType/\w+/to/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val DGIS_FROM_TO_RE = Regex(
        """dgis://[^/\s]*/routeSearch/rsType/\w+/from/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)/to/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val TWO_GIS_DIRECTIONS_RE = Regex(
        """https?://(?:www\.|m\.)?2gis\.(?:ru|kz|kg|uz|ae)/[^/\s]+/directions/points/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)(?:%7C|\|)(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val TWO_GIS_GEO_OR_FIRM_RE = Regex(
        """https?://(?:www\.|m\.)?2gis\.(?:ru|kz|kg|uz|ae)/[^\s?]*?/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)(?:[/?#\s]|$)""",
        RegexOption.IGNORE_CASE
    )
    private val TWO_GIS_QUERY_M_RE = Regex(
        """[?&]m=(-?\d+(?:\.\d+)?)(?:%2C|,)(-?\d+(?:\.\d+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val YANDEX_BUILD_ROUTE_RE = Regex(
        """yandexnavi://build_route_on_map\?([^\s]+)""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Parses any shared text/URL across 2GIS (`dgis://`, `2gis.ru`), fixed `yandexnavi://build_route_on_map`,
     * and standard [YandexLinkParser] targets.
     */
    fun parseSharedLink(rawText: String?): ParsedDeepLinkResult? {
        if (rawText.isNullOrBlank()) return null
        val text = rawText.trim().take(2_048)

        parseYandexBuildRoute(text)?.let { return ParsedDeepLinkResult(it, NavDeepLinkProvider.YANDEX) }
        parseTwoGis(text)?.let { return ParsedDeepLinkResult(it, NavDeepLinkProvider.TWO_GIS) }
        YandexLinkParser.parseSharedText(text)?.let { target ->
            val provider = if (text.startsWith("geo:", ignoreCase = true)) {
                NavDeepLinkProvider.GEO_URI
            } else {
                NavDeepLinkProvider.YANDEX
            }
            return ParsedDeepLinkResult(target, provider)
        }
        return null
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

    private fun parseValidCoord(latRaw: String?, lonRaw: String?): Pair<Double, Double>? {
        val lat = latRaw?.toDoubleOrNull() ?: return null
        val lon = lonRaw?.toDoubleOrNull() ?: return null
        return if (GeoCoordBounds.isValidMercatorCoord(lat, lon)) lat to lon else null
    }

    private fun parseYandexBuildRoute(text: String): ParsedRouteTarget? {
        val m = YANDEX_BUILD_ROUTE_RE.find(text) ?: return null
        val params = parseQueryParams(m.groupValues[1])
        val (destLat, destLon) = parseValidCoord(params["lat_to"], params["lon_to"]) ?: return null
        val origin = parseValidCoord(params["lat_from"], params["lon_from"])
        val rawLabel = params["label"]?.trim().orEmpty()
        val label = if (rawLabel.isNotEmpty()) rawLabel.take(48) else "Маршрут Яндекс"
        return ParsedRouteTarget(
            destLat = destLat,
            destLon = destLon,
            label = label,
            originLat = origin?.first,
            originLon = origin?.second
        )
    }

    private fun parseTwoGis(text: String): ParsedRouteTarget? {
        DGIS_FROM_TO_RE.find(text)?.let { m ->
            val dest = parseValidCoord(m.groupValues[4], m.groupValues[3])
            if (dest != null) {
                val origin = parseValidCoord(m.groupValues[2], m.groupValues[1])
                return ParsedRouteTarget(
                    destLat = dest.first,
                    destLon = dest.second,
                    label = "Маршрут 2ГИС",
                    originLat = origin?.first,
                    originLon = origin?.second
                )
            }
        }
        DGIS_TO_RE.find(text)?.let { m ->
            val dest = parseValidCoord(m.groupValues[2], m.groupValues[1])
            if (dest != null) {
                return ParsedRouteTarget(destLat = dest.first, destLon = dest.second, label = "Точка 2ГИС")
            }
        }
        TWO_GIS_DIRECTIONS_RE.find(text)?.let { m ->
            val dest = parseValidCoord(m.groupValues[4], m.groupValues[3])
            if (dest != null) {
                val origin = parseValidCoord(m.groupValues[2], m.groupValues[1])
                return ParsedRouteTarget(
                    destLat = dest.first,
                    destLon = dest.second,
                    label = "Маршрут 2ГИС",
                    originLat = origin?.first,
                    originLon = origin?.second
                )
            }
        }
        if (text.contains("2gis.", ignoreCase = true)) {
            TWO_GIS_GEO_OR_FIRM_RE.find(text)?.let { m ->
                val dest = parseValidCoord(m.groupValues[2], m.groupValues[1])
                if (dest != null) {
                    return ParsedRouteTarget(destLat = dest.first, destLon = dest.second, label = "Точка 2ГИС")
                }
            }
            TWO_GIS_QUERY_M_RE.find(text)?.let { m ->
                val dest = parseValidCoord(m.groupValues[2], m.groupValues[1])
                if (dest != null) {
                    return ParsedRouteTarget(destLat = dest.first, destLon = dest.second, label = "Точка 2ГИС")
                }
            }
        }
        return null
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq).trim().lowercase()
            val rawV = pair.substring(eq + 1).trim()
            val v = runCatching { URLDecoder.decode(rawV, "UTF-8") }.getOrDefault(rawV)
            out[k] = v
        }
        return out
    }
}
