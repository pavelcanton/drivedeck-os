package tools.hulauncher.data

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.YandexLinkParser
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.Objects
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Immutable
sealed interface ActiveRouteState {
    data object Idle : ActiveRouteState
    data class Loading(val label: String) : ActiveRouteState
    data class Active(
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
    ) : ActiveRouteState {
        override fun equals(other: Any?): Boolean = this === other || (
            other is Active && label == other.label && destLat == other.destLat && destLon == other.destLon &&
                coordsLatLon.contentEquals(other.coordsLatLon) && cumDistMeters.contentEquals(other.cumDistMeters) &&
                totalDistMeters == other.totalDistMeters && remainingDistMeters == other.remainingDistMeters &&
                etaSeconds == other.etaSeconds && remainingEtaSeconds == other.remainingEtaSeconds &&
                progressSegmentIndex == other.progressSegmentIndex && isOfflineFallback == other.isOfflineFallback &&
                isOffRoute == other.isOffRoute && updatedAtMs == other.updatedAtMs
            )

        override fun hashCode(): Int = Objects.hash(
            label, destLat, destLon, coordsLatLon.contentHashCode(), cumDistMeters.contentHashCode(),
            totalDistMeters, remainingDistMeters, etaSeconds, remainingEtaSeconds,
            progressSegmentIndex, isOfflineFallback, isOffRoute, updatedAtMs
        )
    }
}

internal data class OsrmRouteParsed(
    val coordsLatLon: DoubleArray,
    val distanceMeters: Double,
    val durationSeconds: Int
) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is OsrmRouteParsed && coordsLatLon.contentEquals(other.coordsLatLon) &&
            distanceMeters == other.distanceMeters && durationSeconds == other.durationSeconds
        )

    override fun hashCode(): Int = Objects.hash(coordsLatLon.contentHashCode(), distanceMeters, durationSeconds)
}

/**
 * Owns shared-target route ingestion, bounded HTTPS short-link redirect resolution, OSRM car routing
 * with offline great-circle fallback, live GPS snapping/rerouting, and atomic JSON persistence.
 */
class RouteRepository(
    private val filesDir: File,
    private val scope: CoroutineScope,
    private val nowMonoMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() }
) : Closeable {
    private val stateLock = Any()
    private val routeFile = File(filesDir, ROUTE_FILE_NAME)
    private val _activeRoute = MutableStateFlow<ActiveRouteState>(readPersistedRoute() ?: ActiveRouteState.Idle)
    val activeRoute: StateFlow<ActiveRouteState> = _activeRoute.asStateFlow()

    private var activeJob: Job? = null
    private var rerouteJob: Job? = null
    private var requestGeneration = 0L
    private var lastRerouteMonoMs = Long.MIN_VALUE
    @Volatile
    private var rateLimitBackoffUntilMonoMs = 0L
    @Volatile
    private var closed = false

    fun ingestSharedTarget(rawText: String?, currentLat: Double, currentLon: Double): Boolean {
        if (closed) return false
        val parsed = YandexLinkParser.parseSharedText(rawText) ?: return false
        val loadingLabel = parsed.label.ifBlank { DEFAULT_ROUTE_LABEL }
        val gen = synchronized(stateLock) {
            if (closed) return false
            cancelJobsLocked()
            _activeRoute.value = ActiveRouteState.Loading(loadingLabel)
            requestGeneration
        }

        val job = scope.launch(Dispatchers.IO) {
            val resolved = if (parsed.shortLinkUrl != null) resolveShortLink(parsed.shortLinkUrl, parsed.label) else parsed
            if (resolved == null || !isValidCoord(resolved.destLat, resolved.destLon)) {
                synchronized(stateLock) { if (!closed && gen == requestGeneration) _activeRoute.value = ActiveRouteState.Idle }
                return@launch
            }
            val hasOrig = resolved.originLat != null && resolved.originLon != null &&
                isValidCoord(resolved.originLat, resolved.originLon)
            val hasCur = isValidCoord(currentLat, currentLon)
            val fromLat = if (hasOrig) resolved.originLat!! else if (hasCur) currentLat else LauncherPrefs.DEFAULT_LAT_KEMEROVO
            val fromLon = if (hasOrig) resolved.originLon!! else if (hasCur) currentLon else LauncherPrefs.DEFAULT_LON_KEMEROVO
            val nextState = computeRouteState(resolved.label.ifBlank { loadingLabel }, fromLat, fromLon, resolved.destLat, resolved.destLon)
                ?: return@launch
            commitRouteIfCurrent(gen, nextState, resetRerouteStamp = true)
        }
        synchronized(stateLock) { if (gen == requestGeneration && !closed) activeJob = job else job.cancel() }
        return true
    }

    fun onLocationFix(lat: Double, lon: Double, monoMs: Long) {
        if (closed || !isValidCoord(lat, lon)) return
        val cur = _activeRoute.value as? ActiveRouteState.Active ?: return
        val distToDest = TileCoordMath.haversineMeters(lat, lon, cur.destLat, cur.destLon)
        if (distToDest.isFinite() && distToDest <= RouteGeometryMath.ARRIVAL_RADIUS_METERS) {
            clearRoute()
            return
        }
        val snap = RouteGeometryMath.snapToRoute(cur.coordsLatLon, cur.cumDistMeters, lat, lon) ?: return
        val remEta = if (cur.totalDistMeters > 1.0 && cur.etaSeconds > 0) {
            (cur.etaSeconds.toDouble() * (snap.remainingMeters / cur.totalDistMeters)).roundToInt().coerceAtLeast(0)
        } else 0

        var rerouteGen: Long? = null
        synchronized(stateLock) {
            if (closed) return
            val latest = _activeRoute.value as? ActiveRouteState.Active ?: return
            if (latest.destLat != cur.destLat || latest.destLon != cur.destLon) return
            _activeRoute.value = latest.copy(
                remainingDistMeters = snap.remainingMeters, remainingEtaSeconds = remEta,
                progressSegmentIndex = snap.segmentIndex, isOffRoute = snap.isOffRoute, updatedAtMs = nowEpochMs()
            )
            val cooldownMs = when {
                snap.isOffRoute && !latest.isOfflineFallback -> OFF_ROUTE_REROUTE_COOLDOWN_MS
                latest.isOfflineFallback -> OFFLINE_UPGRADE_COOLDOWN_MS
                else -> Long.MAX_VALUE
            }
            val elapsed = if (lastRerouteMonoMs == Long.MIN_VALUE) Long.MAX_VALUE else monoMs - lastRerouteMonoMs
            if (cooldownMs != Long.MAX_VALUE && elapsed >= cooldownMs &&
                monoMs >= rateLimitBackoffUntilMonoMs && rerouteJob?.isActive != true
            ) {
                lastRerouteMonoMs = monoMs
                rerouteGen = requestGeneration
            }
        }

        val targetGen = rerouteGen ?: return
        val job = scope.launch(Dispatchers.IO) {
            val osrm = fetchOsrmRoute(lat, lon, cur.destLat, cur.destLon) ?: return@launch
            val next = buildActiveState(cur.label, cur.destLat, cur.destLon, osrm.coordsLatLon, osrm.distanceMeters, osrm.durationSeconds, false)
                ?: return@launch
            commitRouteIfCurrent(targetGen, next, resetRerouteStamp = false)
        }
        synchronized(stateLock) { if (!closed && targetGen == requestGeneration) rerouteJob = job else job.cancel() }
    }

    fun clearRoute() {
        synchronized(stateLock) {
            cancelJobsLocked()
            lastRerouteMonoMs = Long.MIN_VALUE
            _activeRoute.value = ActiveRouteState.Idle
        }
        runCatching { if (routeFile.exists() && !Files.isSymbolicLink(routeFile.toPath())) routeFile.delete() }
    }

    fun buildYandexMapsUri(currentLat: Double?, currentLon: Double?): String? =
        (_activeRoute.value as? ActiveRouteState.Active)?.let {
            YandexLinkParser.buildYandexMapsRouteUri(currentLat, currentLon, it.destLat, it.destLon).ifEmpty { null }
        }

    fun buildYandexNaviUri(currentLat: Double?, currentLon: Double?): String? =
        (_activeRoute.value as? ActiveRouteState.Active)?.let {
            YandexLinkParser.buildYandexNaviRouteUri(currentLat, currentLon, it.destLat, it.destLon).ifEmpty { null }
        }

    override fun close() {
        synchronized(stateLock) { closed = true; cancelJobsLocked() }
    }

    private fun cancelJobsLocked() {
        requestGeneration++
        activeJob?.cancel(); rerouteJob?.cancel()
        activeJob = null; rerouteJob = null
    }

    private fun commitRouteIfCurrent(expectedGen: Long, next: ActiveRouteState.Active, resetRerouteStamp: Boolean) {
        val committed = synchronized(stateLock) {
            if (closed || expectedGen != requestGeneration) false else {
                _activeRoute.value = next
                if (resetRerouteStamp) lastRerouteMonoMs = nowMonoMs()
                true
            }
        }
        if (committed) writePersistedRoute(next)
    }

    private fun computeRouteState(
        label: String, fromLat: Double, fromLon: Double, destLat: Double, destLon: Double
    ): ActiveRouteState.Active? {
        fetchOsrmRoute(fromLat, fromLon, destLat, destLon)?.let { osrm ->
            buildActiveState(label, destLat, destLon, osrm.coordsLatLon, osrm.distanceMeters, osrm.durationSeconds, false)
                ?.let { return it }
        }
        val fallbackCoords = RouteGeometryMath.buildGreatCircleFallback(fromLat, fromLon, destLat, destLon)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(fallbackCoords)
        if (cum.size < 2) return null
        val totalDist = cum.last().toDouble()
        val estEta = (totalDist / OFFLINE_EST_SPEED_MPS).roundToInt().coerceAtLeast(60)
        return buildActiveState(label, destLat, destLon, fallbackCoords, totalDist, estEta, true)
    }

    private fun buildActiveState(
        label: String, destLat: Double, destLon: Double, coords: DoubleArray,
        distanceMeters: Double, durationSeconds: Int, isOffline: Boolean
    ): ActiveRouteState.Active? {
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
        if (cum.size < 2) return null
        val totalDist = maxOf(distanceMeters, cum.last().toDouble())
        return ActiveRouteState.Active(
            label, destLat, destLon, coords, cum, totalDist, totalDist, durationSeconds, durationSeconds,
            progressSegmentIndex = 0, isOfflineFallback = isOffline, isOffRoute = false, updatedAtMs = nowEpochMs()
        )
    }

    private fun resolveShortLink(initialUrl: String, fallbackLabel: String) = runCatching {
        var currentUrl = initialUrl
        for (hop in 0 until MAX_REDIRECT_HOPS) {
            val uri = URI(currentUrl)
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.userInfo != null ||
                !YandexLinkParser.isAllowedRedirectHost(uri.host)
            ) return@runCatching null
            var conn: HttpURLConnection? = null
            try {
                conn = openSecureConnection(currentUrl, "text/html,*/*;q=0.5")
                val code = conn.responseCode
                if (code in 300..399) {
                    val nextUrl = resolveAllowedRedirect(currentUrl, conn.getHeaderField("Location"))
                    drainQuietly(conn.inputStream)
                    if (nextUrl == null) return@runCatching null
                    extractResolvedTarget(nextUrl, fallbackLabel)?.let { return@runCatching it }
                    currentUrl = nextUrl
                } else {
                    drainQuietly(if (code < 400) conn.inputStream else conn.errorStream)
                    break
                }
            } finally {
                conn?.disconnect()
            }
        }
        extractResolvedTarget(currentUrl, fallbackLabel)
    }.getOrNull()

    private fun extractResolvedTarget(url: String, fallbackLabel: String) =
        YandexLinkParser.parseSharedText(url)
            ?.takeIf { it.shortLinkUrl == null && isValidCoord(it.destLat, it.destLon) }
            ?.let { if (it.label.isBlank() && fallbackLabel.isNotBlank()) it.copy(label = fallbackLabel) else it }

    private fun fetchOsrmRoute(fromLat: Double, fromLon: Double, destLat: Double, destLon: Double): OsrmRouteParsed? {
        if (nowMonoMs() < rateLimitBackoffUntilMonoMs) return null
        val path = String.format(Locale.US, "%.6f,%.6f;%.6f,%.6f", fromLon, fromLat, destLon, destLat)
        val urls = listOf(
            "https://routing.openstreetmap.de/routed-car/route/v1/driving/$path?overview=full&geometries=polyline&steps=false",
            "https://router.project-osrm.org/route/v1/driving/$path?overview=full&geometries=polyline&steps=false"
        )
        for (urlStr in urls) {
            var conn: HttpURLConnection? = null
            try {
                conn = openSecureConnection(urlStr, "application/json")
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_OK) {
                    if (conn.contentLengthLong > MAX_HTTP_BODY_BYTES) { drainQuietly(conn.inputStream); continue }
                    val bytes = readBounded(conn.inputStream, MAX_HTTP_BODY_BYTES) ?: continue
                    parseOsrmRouteJson(String(bytes, StandardCharsets.UTF_8))?.let { return it }
                } else {
                    drainQuietly(conn.errorStream)
                    if (code == 429 || code == HttpURLConnection.HTTP_UNAVAILABLE) {
                        rateLimitBackoffUntilMonoMs = nowMonoMs() + RATE_LIMIT_BACKOFF_MS
                        return null
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "OSRM request failed: ${e.javaClass.simpleName}")
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    private fun openSecureConnection(urlStr: String, accept: String): HttpURLConnection =
        (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            readTimeout = HTTP_READ_TIMEOUT_MS
            instanceFollowRedirects = false
            requestMethod = "GET"
            setRequestProperty("User-Agent", APP_USER_AGENT)
            setRequestProperty("Accept", accept)
        }

    private fun readPersistedRoute(): ActiveRouteState.Active? = runCatching {
        val parent = routeFile.parentFile
        if ((parent != null && Files.isSymbolicLink(parent.toPath())) ||
            !routeFile.isFile || Files.isSymbolicLink(routeFile.toPath())
        ) return null
        val bytes = Files.newInputStream(routeFile.toPath(), LinkOption.NOFOLLOW_LINKS).use { readBounded(it, MAX_HTTP_BODY_BYTES) }
            ?: return null
        decodeRouteJson(String(bytes, StandardCharsets.UTF_8))
    }.getOrNull()

    private fun writePersistedRoute(state: ActiveRouteState.Active) {
        runCatching {
            val parent = routeFile.parentFile ?: return
            if (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(routeFile.toPath())) return
            if ((!parent.exists() && !parent.mkdirs()) || Files.isSymbolicLink(parent.toPath())) return
            val encoded = encodeRouteJson(state).toByteArray(StandardCharsets.UTF_8)
            if (encoded.size > MAX_HTTP_BODY_BYTES) return
            val tmp = File(parent, "${routeFile.name}.tmp")
            val bak = File(parent, "${routeFile.name}.bak")
            if (Files.isSymbolicLink(tmp.toPath()) || Files.isSymbolicLink(bak.toPath())) return
            try {
                FileChannel.open(
                    tmp.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
                ).use { ch ->
                    val buf = ByteBuffer.wrap(encoded)
                    while (buf.hasRemaining()) ch.write(buf)
                    ch.force(true)
                }
                if (tmp.renameTo(routeFile)) return
                if (routeFile.exists() && !Files.isSymbolicLink(routeFile.toPath())) {
                    if (bak.exists()) runCatching { bak.delete() }
                    if (routeFile.renameTo(bak)) {
                        if (tmp.renameTo(routeFile)) { runCatching { bak.delete() }; return }
                        runCatching { bak.renameTo(routeFile) }
                    }
                }
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
        }
    }

    companion object {
        private const val TAG = "RouteRepository"
        private const val ROUTE_FILE_NAME = "active_route.json"
        private const val ROUTE_SCHEMA_VERSION = 1
        private const val DEFAULT_ROUTE_LABEL = "Маршрут"
        private const val APP_USER_AGENT = "DriveDeckOS/3.0"
        private const val HTTP_CONNECT_TIMEOUT_MS = 3_000
        private const val HTTP_READ_TIMEOUT_MS = 4_500
        private const val MAX_HTTP_BODY_BYTES = 128 * 1024
        private const val MAX_REDIRECT_HOPS = 3
        private const val MAX_URL_LEN = 2_048
        private const val OFF_ROUTE_REROUTE_COOLDOWN_MS = 15_000L
        private const val OFFLINE_UPGRADE_COOLDOWN_MS = 30_000L
        private const val RATE_LIMIT_BACKOFF_MS = 30_000L
        private const val OFFLINE_EST_SPEED_MPS = 13.89

        internal fun parseOsrmRouteJson(json: String): OsrmRouteParsed? {
            if (json.isBlank() || json.length > MAX_HTTP_BODY_BYTES) return null
            return runCatching {
                val root = JSONObject(json)
                if (!root.optString("code", "").equals("Ok", ignoreCase = true)) return null
                val first = root.optJSONArray("routes")?.takeIf { it.length() > 0 }?.optJSONObject(0) ?: return null
                val coords = RouteGeometryMath.decodePolyline5(first.optString("geometry", ""))
                if (coords.size < 4) return null
                val dist = first.optDouble("distance", Double.NaN)
                val dur = first.optDouble("duration", Double.NaN)
                if (!dist.isFinite() || dist <= 0.0 || !dur.isFinite() || dur < 0.0) return null
                OsrmRouteParsed(coords, dist, dur.roundToInt().coerceAtLeast(0))
            }.getOrNull()
        }

        internal fun encodeRouteJson(state: ActiveRouteState.Active): String = JSONObject().apply {
            put("schemaVersion", ROUTE_SCHEMA_VERSION); put("label", state.label.take(64))
            put("destLat", state.destLat); put("destLon", state.destLon)
            put("polyline", encodePolyline5(state.coordsLatLon))
            put("totalDistMeters", state.totalDistMeters); put("remainingDistMeters", state.remainingDistMeters)
            put("etaSeconds", state.etaSeconds); put("remainingEtaSeconds", state.remainingEtaSeconds)
            put("progressSegmentIndex", state.progressSegmentIndex)
            put("isOfflineFallback", state.isOfflineFallback); put("isOffRoute", state.isOffRoute)
            put("updatedAtMs", state.updatedAtMs)
        }.toString()

        internal fun decodeRouteJson(json: String): ActiveRouteState.Active? {
            if (json.isBlank() || json.length > MAX_HTTP_BODY_BYTES) return null
            return runCatching {
                val obj = JSONObject(json)
                if (obj.optInt("schemaVersion", -1) != ROUTE_SCHEMA_VERSION) return null
                val destLat = obj.optDouble("destLat", Double.NaN)
                val destLon = obj.optDouble("destLon", Double.NaN)
                if (!isValidCoord(destLat, destLon)) return null
                val coords = RouteGeometryMath.decodePolyline5(obj.optString("polyline", ""))
                val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
                if (coords.size < 4 || cum.size < 2) return null
                val fallbackTotal = cum.last().toDouble()
                val totalDist = obj.optDouble("totalDistMeters", fallbackTotal).takeIf { it.isFinite() && it > 0.0 } ?: fallbackTotal
                val remDist = obj.optDouble("remainingDistMeters", totalDist).takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(totalDist) ?: totalDist
                val etaSec = obj.optInt("etaSeconds", 0).coerceAtLeast(0)
                val maxSeg = (coords.size / 2 - 2).coerceAtLeast(0)
                ActiveRouteState.Active(
                    label = obj.optString("label", DEFAULT_ROUTE_LABEL).take(64).ifBlank { DEFAULT_ROUTE_LABEL },
                    destLat = destLat, destLon = destLon, coordsLatLon = coords, cumDistMeters = cum,
                    totalDistMeters = totalDist, remainingDistMeters = remDist,
                    etaSeconds = etaSec, remainingEtaSeconds = obj.optInt("remainingEtaSeconds", etaSec).coerceIn(0, etaSec),
                    progressSegmentIndex = obj.optInt("progressSegmentIndex", 0).coerceIn(0, maxSeg),
                    isOfflineFallback = obj.optBoolean("isOfflineFallback", false),
                    isOffRoute = obj.optBoolean("isOffRoute", false),
                    updatedAtMs = obj.optLong("updatedAtMs", 0L).coerceAtLeast(0L)
                )
            }.getOrNull()
        }

        internal fun resolveAllowedRedirect(baseUrl: String, locationHeader: String?): String? {
            if (baseUrl.isBlank() || locationHeader.isNullOrBlank()) return null
            val cleanLoc = locationHeader.trim()
            if (cleanLoc.length > MAX_URL_LEN || cleanLoc.any { it < ' ' }) return null
            return runCatching {
                val base = URI(baseUrl)
                if (!base.scheme.equals("https", ignoreCase = true) || base.userInfo != null ||
                    !YandexLinkParser.isAllowedRedirectHost(base.host)
                ) return null
                val resolved = base.resolve(cleanLoc)
                if (!resolved.scheme.equals("https", ignoreCase = true) || resolved.userInfo != null ||
                    (resolved.port != -1 && resolved.port != 443) || !YandexLinkParser.isAllowedRedirectHost(resolved.host)
                ) return null
                resolved.toASCIIString().takeIf { it.length <= MAX_URL_LEN }
            }.getOrNull()
        }

        private fun encodePolyline5(coordsLatLon: DoubleArray): String {
            if (coordsLatLon.size < 2 || (coordsLatLon.size and 1) != 0) return ""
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

        private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? = input.use { stream ->
            val out = ByteArrayOutputStream(4_096); val buf = ByteArray(4_096); var total = 0
            while (true) {
                val read = stream.read(buf); if (read <= 0) break
                total += read; if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }

        private fun drainQuietly(stream: InputStream?) {
            runCatching {
                stream?.use { s ->
                    val buf = ByteArray(1_024); var drained = 0
                    while (drained < 4_096) { val r = s.read(buf); if (r <= 0) break; drained += r }
                }
            }
        }

        private fun isValidCoord(lat: Double, lon: Double): Boolean = YandexLinkParser.isValidCoord(lat, lon)
    }
}
