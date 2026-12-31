package tools.hulauncher.automotive

import org.json.JSONObject
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.YandexLinkParser
import java.net.URI
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class DecodedOsrmRoute(
    val coordsLatLon: DoubleArray,
    val distanceMeters: Double,
    val durationSeconds: Int
)

internal data class RoutePersistenceRecord(
    val label: String,
    val destLat: Double,
    val destLon: Double,
    val coordsLatLon: DoubleArray,
    val cumDistMeters: FloatArray,
    val totalDistMeters: Double,
    val remainingDistMeters: Double,
    val etaSeconds: Int,
    val remainingEtaSeconds: Int,
    val progressSegmentIndex: Int,
    val isOfflineFallback: Boolean,
    val isOffRoute: Boolean,
    val updatedAtMs: Long
)

/**
 * Pure-JVM stateless codec for OSRM route responses, persisted `active_route.json` snapshots,
 * Polyline5 encoding, and allowlisted HTTPS redirect resolution.
 */
internal object RoutePayloadCodec {
    private const val ROUTE_SCHEMA_VERSION = 1
    private const val MAX_HTTP_BODY_BYTES = 128 * 1024
    private const val MAX_URL_LEN = 2_048
    private const val MAX_ROUTE_DISTANCE_METERS = 50_000_000.0
    private const val MAX_ROUTE_DURATION_SECONDS = 2_592_000

    fun hasControlChars(s: String): Boolean =
        s.any { it < ' ' || it == '\u007F' || it.isISOControl() }

    fun parseOsrmJson(json: String): DecodedOsrmRoute? {
        if (json.isBlank() || json.length > MAX_HTTP_BODY_BYTES) return null
        if (!StrictJsonGuard.hasSafeJsonStructure(json, rootKind = JsonRootKind.OBJECT, maxUtf8Bytes = MAX_HTTP_BODY_BYTES)) return null
        return runCatching {
            val root = JSONObject(json)
            val code = StrictJsonGuard.optStringOrNull(root, "code") ?: return null
            if (!code.equals("Ok", ignoreCase = true)) return null
            val first = root.optJSONArray("routes")?.takeIf { it.length() > 0 }?.optJSONObject(0) ?: return null
            val geom = StrictJsonGuard.optStringOrNull(first, "geometry") ?: return null
            val coords = RouteGeometryMath.decodePolyline5(geom)
            if (coords.size < 4) return null
            val dist = StrictJsonGuard.optFiniteDouble(first, "distance") ?: return null
            val dur = StrictJsonGuard.optFiniteDouble(first, "duration") ?: return null
            if (!(dist > 0.0 && dist <= MAX_ROUTE_DISTANCE_METERS) ||
                !(dur >= 0.0 && dur <= MAX_ROUTE_DURATION_SECONDS.toDouble())
            ) return null
            DecodedOsrmRoute(coords, dist, dur.roundToInt().coerceIn(0, MAX_ROUTE_DURATION_SECONDS))
        }.getOrNull()
    }

    fun encodeRouteJson(record: RoutePersistenceRecord, sanitizeLabel: (String?) -> String): String =
        JSONObject().apply {
            put("schemaVersion", ROUTE_SCHEMA_VERSION)
            put("label", sanitizeLabel(record.label))
            put("destLat", StrictJsonGuard.canonicalizeZero(record.destLat))
            put("destLon", StrictJsonGuard.canonicalizeZero(record.destLon))
            put("polyline", encodePolyline5(record.coordsLatLon))
            put("totalDistMeters", StrictJsonGuard.canonicalizeZero(record.totalDistMeters))
            put("remainingDistMeters", StrictJsonGuard.canonicalizeZero(record.remainingDistMeters))
            put("etaSeconds", record.etaSeconds)
            put("remainingEtaSeconds", record.remainingEtaSeconds)
            put("progressSegmentIndex", record.progressSegmentIndex)
            put("isOfflineFallback", record.isOfflineFallback)
            put("isOffRoute", record.isOffRoute)
            put("updatedAtMs", record.updatedAtMs)
        }.toString()

    fun decodeRouteJson(
        json: String,
        sanitizeLabel: (String?) -> String,
        optSaturatedInt: (JSONObject, String, Int) -> Int,
        optSaturatedLong: (JSONObject, String, Long) -> Long
    ): RoutePersistenceRecord? {
        if (json.isBlank() || json.length > MAX_HTTP_BODY_BYTES) return null
        if (!StrictJsonGuard.hasSafeJsonStructure(json, rootKind = JsonRootKind.OBJECT, maxUtf8Bytes = MAX_HTTP_BODY_BYTES)) return null
        return runCatching {
            val obj = JSONObject(json)
            if (StrictJsonGuard.optStrictInt(obj, "schemaVersion") != ROUTE_SCHEMA_VERSION) return null
            val destLat = StrictJsonGuard.optFiniteDouble(obj, "destLat") ?: return null
            val destLon = StrictJsonGuard.optFiniteDouble(obj, "destLon") ?: return null
            if (!YandexLinkParser.isValidCoord(destLat, destLon)) return null
            val polyline = StrictJsonGuard.optStringOrNull(obj, "polyline") ?: return null
            val coords = RouteGeometryMath.decodePolyline5(polyline)
            if (coords.size < 4) return null
            val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
            val fallbackTotal = cum.last().toDouble().coerceAtMost(MAX_ROUTE_DISTANCE_METERS)
            val rawTotal = StrictJsonGuard.optFiniteDouble(obj, "totalDistMeters") ?: fallbackTotal
            val parsedTotal = if (rawTotal > 0.0 && rawTotal <= MAX_ROUTE_DISTANCE_METERS) rawTotal else fallbackTotal
            val totalDist = StrictJsonGuard.canonicalizeZero(
                maxOf(parsedTotal, fallbackTotal).coerceAtMost(MAX_ROUTE_DISTANCE_METERS)
            )
            val rawRem = StrictJsonGuard.optFiniteDouble(obj, "remainingDistMeters") ?: totalDist
            val remDist = StrictJsonGuard.canonicalizeZero(
                if (rawRem >= 0.0 && rawRem <= totalDist) rawRem else totalDist
            )
            val rawEta = StrictJsonGuard.optFiniteDouble(obj, "etaSeconds") ?: 0.0
            val etaSec = if (rawEta >= 0.0 && rawEta <= MAX_ROUTE_DURATION_SECONDS.toDouble()) {
                rawEta.roundToInt()
            } else if (rawEta > MAX_ROUTE_DURATION_SECONDS.toDouble() && !rawEta.isInfinite()) {
                MAX_ROUTE_DURATION_SECONDS
            } else 0
            val rawRemEta = StrictJsonGuard.optFiniteDouble(obj, "remainingEtaSeconds") ?: etaSec.toDouble()
            val remEtaSec = if (rawRemEta >= 0.0 && rawRemEta <= etaSec.toDouble()) {
                rawRemEta.roundToInt()
            } else etaSec
            val maxSeg = (coords.size / 2 - 2).coerceAtLeast(0)
            val rawLabel = StrictJsonGuard.optStringOrNull(obj, "label")
            RoutePersistenceRecord(
                label = sanitizeLabel(rawLabel),
                destLat = destLat, destLon = destLon, coordsLatLon = coords, cumDistMeters = cum,
                totalDistMeters = totalDist, remainingDistMeters = remDist,
                etaSeconds = etaSec, remainingEtaSeconds = remEtaSec,
                progressSegmentIndex = optSaturatedInt(obj, "progressSegmentIndex", 0).coerceIn(0, maxSeg),
                isOfflineFallback = obj.optBoolean("isOfflineFallback", false),
                isOffRoute = obj.optBoolean("isOffRoute", false),
                updatedAtMs = optSaturatedLong(obj, "updatedAtMs", 0L).coerceAtLeast(0L)
            )
        }.getOrNull()
    }

    fun isAllowedRedirectSource(urlStr: String): Boolean {
        if (urlStr.isBlank() || urlStr.length > MAX_URL_LEN || hasControlChars(urlStr)) return false
        return runCatching {
            val uri = URI(urlStr)
            isStrictHttps443(uri) &&
                (YandexLinkParser.isAllowedRedirectHost(uri.host) || TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost(uri.host))
        }.getOrDefault(false)
    }

    fun resolveAllowedRedirect(baseUrl: String, locationHeader: String?): String? {
        if (baseUrl.isBlank() || locationHeader.isNullOrBlank()) return null
        if (hasControlChars(baseUrl) || hasControlChars(locationHeader)) return null
        val cleanBase = baseUrl.trim(' ').replace("|", "%7C")
        val cleanLoc = locationHeader.trim(' ').replace("|", "%7C")
        if (cleanBase.length > MAX_URL_LEN || cleanLoc.length > MAX_URL_LEN) return null
        return runCatching {
            val base = URI(cleanBase)
            if (!isStrictHttps443(base)) return null
            val isYandex = YandexLinkParser.isAllowedRedirectHost(base.host)
            val isTwoGis = !isYandex && TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost(base.host)
            if (!isYandex && !isTwoGis) return null
            val resolved = base.resolve(cleanLoc)
            if (!isStrictHttps443(resolved)) return null
            val targetAllowed = if (isYandex) {
                YandexLinkParser.isAllowedRedirectHost(resolved.host)
            } else {
                TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost(resolved.host)
            }
            if (!targetAllowed) return null
            val ascii = resolved.toASCIIString()
            if (ascii.length <= MAX_URL_LEN && !hasControlChars(ascii)) ascii else null
        }.getOrNull()
    }

    private fun isStrictHttps443(uri: URI): Boolean =
        uri.scheme.equals("https", ignoreCase = true) &&
            uri.rawUserInfo == null &&
            uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443)

    fun encodePolyline5(coordsLatLon: DoubleArray): String {
        if (coordsLatLon.size < 2 || (coordsLatLon.size and 1) != 0) return ""
        for (i in 0 until coordsLatLon.size / 2) {
            val lat = coordsLatLon[i * 2]
            val lon = coordsLatLon[i * 2 + 1]
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return ""
        }
        val sb = StringBuilder(coordsLatLon.size * 4)
        var prevLat = 0L; var prevLon = 0L
        fun appendSigned(delta: Long) {
            var v = if (delta < 0L) (delta shl 1).inv() else (delta shl 1)
            while (v >= 0x20L) { sb.append((((0x20L or (v and 0x1FL)) + 63L).toInt()).toChar()); v = v ushr 5 }
            sb.append(((v + 63L).toInt()).toChar())
        }
        for (i in 0 until coordsLatLon.size / 2) {
            val latE5 = (coordsLatLon[i * 2] * 1e5).roundToLong()
            val lonE5 = (coordsLatLon[i * 2 + 1] * 1e5).roundToLong()
            appendSigned(latE5 - prevLat); appendSigned(lonE5 - prevLon)
            prevLat = latE5; prevLon = lonE5
        }
        return sb.toString()
    }
}
