package tools.hulauncher.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import tools.hulauncher.domain.TileValidation
import java.io.Closeable
import java.net.HttpURLConnection
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * Atomic epoch-guarded tracker for tile offline misses and network-miss cooldowns.
 * Advances [storageGeneration] / [reconnectEpoch] BEFORE clearing sets under a single [missLock]
 * so in-flight workers cannot re-poison post-rescan or post-reconnect state.
 */
internal class TileMissGuard(
    private val maxOfflineEntries: Int = 2048,
    private val maxCooldownEntries: Int = 2048
) {
    private val missLock = Any()
    private var storageGeneration = 0
    private var reconnectEpoch = 0L
    private val offlineMissKeys = HashSet<Long>()
    private val missCooldownUntilMono = HashMap<Long, Long>()

    fun currentStorageGeneration(): Int = synchronized(missLock) { storageGeneration }

    fun currentReconnectEpoch(): Long = synchronized(missLock) { reconnectEpoch }

    fun onStorageEpochAdvanced() {
        synchronized(missLock) {
            storageGeneration++
            offlineMissKeys.clear()
            missCooldownUntilMono.clear()
        }
    }

    fun onNetworkReconnected(): Boolean = synchronized(missLock) {
        reconnectEpoch++
        val hadEntries = missCooldownUntilMono.isNotEmpty()
        missCooldownUntilMono.clear()
        hadEntries
    }

    fun recordOfflineMissIfCurrent(
        packed: Long,
        externalReadyAtStart: Boolean,
        storageGenAtStart: Int
    ): Boolean {
        synchronized(missLock) {
            if (!DataTileGuards.shouldRecordOfflineMiss(externalReadyAtStart, storageGenAtStart, storageGeneration)) {
                return false
            }
            if (offlineMissKeys.size >= maxOfflineEntries) {
                offlineMissKeys.clear()
            }
            offlineMissKeys.add(packed)
            return true
        }
    }

    fun recordCooldownIfCurrent(
        packed: Long,
        untilMonoMs: Long,
        reconnectEpochAtStart: Long,
        nowMonoMs: Long,
        storageGenAtStart: Int = -1
    ): Boolean {
        synchronized(missLock) {
            if (reconnectEpoch != reconnectEpochAtStart) return false
            if (storageGenAtStart >= 0 && storageGeneration != storageGenAtStart) return false
            if (missCooldownUntilMono.size >= maxCooldownEntries) {
                val it = missCooldownUntilMono.entries.iterator()
                while (it.hasNext()) {
                    if (it.next().value <= nowMonoMs) it.remove()
                }
                if (missCooldownUntilMono.size >= maxCooldownEntries) {
                    missCooldownUntilMono.clear()
                }
            }
            missCooldownUntilMono[packed] = untilMonoMs
            return true
        }
    }

    fun isOfflineMiss(packed: Long): Boolean = synchronized(missLock) { packed in offlineMissKeys }

    fun isInCooldown(packed: Long, nowMonoMs: Long): Boolean = synchronized(missLock) {
        val until = missCooldownUntilMono[packed]
        until != null && nowMonoMs < until
    }

    fun clearKey(packed: Long) {
        synchronized(missLock) {
            offlineMissKeys.remove(packed)
            missCooldownUntilMono.remove(packed)
        }
    }
}

/**
 * Bounded HTTPS OSM tile fetcher with 429/503 exponential backoff, cached [ConnectivityManager],
 * and [ConnectivityManager.NetworkCallback] so a parked map recovers immediately when 4G connects.
 */
internal class OsmTileHttpClient(
    context: Context,
    userAgent: String,
    private val onInternetAvailable: () -> Unit
) : Closeable {
    internal val sanitizedUserAgent: String =
        DataNetSecurity.sanitizeHeaderValue(userAgent, DataNetSecurity.DEFAULT_USER_AGENT)
    private val appContext: Context = context.applicationContext
    private val connectivityManager: ConnectivityManager? by lazy {
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    private val callbackLock = Any()
    private val backoffGate = OsmTileBackoffGate()
    private var currentDefaultNetworkToken: Long? = null
    private var defaultNetworkHasInternet = false
    private val activeConnections = HashSet<HttpsURLConnection>()
    private var networkCallbackRegistered = false
    @Volatile
    private var closed = false
    @Volatile
    internal var connectionOpenerForTest: ((String) -> HttpsURLConnection)? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (closed) return
            val caps = runCatching { connectivityManager?.getNetworkCapabilities(network) }.getOrNull()
            if (caps == null || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                onNetworkHandleAvailable(networkTokenOf(network) ?: return)
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (closed) return
            val token = networkTokenOf(network) ?: return
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                onNetworkHandleAvailable(token)
            } else {
                onNetworkHandleLost(token)
            }
        }

        override fun onLost(network: Network) {
            if (closed) return
            onNetworkHandleLost(networkTokenOf(network) ?: return)
        }
    }

    internal fun onNetworkHandleAvailable(token: Long) {
        val shouldNotify = synchronized(callbackLock) {
            if (closed) return
            currentDefaultNetworkToken = token
            defaultNetworkHasInternet = true
            backoffGate.onConnectivitySnapshot(
                nowOnline = true,
                nowMonoMs = SystemClock.elapsedRealtime(),
                networkToken = token
            )
        }
        if (shouldNotify && !closed) onInternetAvailable()
    }

    internal fun onNetworkHandleLost(token: Long) {
        synchronized(callbackLock) {
            if (closed) return
            // Under registerDefaultNetworkCallback, only the currently active default network's
            // onLost indicates full offline transition; late onLost for a superseded handle is ignored.
            if (currentDefaultNetworkToken != token) return
            currentDefaultNetworkToken = null
            defaultNetworkHasInternet = false
            backoffGate.onNetworkLost(stillOnline = false, activeNetworkToken = null)
        }
    }

    /**
     * Registers [ConnectivityManager.NetworkCallback] explicitly after the owner finishes
     * initializing all fields, preventing cold-boot `this`-escape races from ConnectivityThread.
     */
    fun start() {
        synchronized(callbackLock) {
            if (closed || networkCallbackRegistered) return
            val active = activeInternetNetwork()
            val token = networkTokenOf(active)
            currentDefaultNetworkToken = token
            defaultNetworkHasInternet = (active != null)
            backoffGate.setInitialOnline(active != null, token)
            registerNetworkCallbackLocked()
        }
    }

    private fun activeInternetNetwork(excluding: Network? = null): Network? {
        val cm = connectivityManager ?: return null
        return try {
            val active = cm.activeNetwork ?: return null
            if (excluding != null && active == excluding) return null
            val caps = cm.getNetworkCapabilities(active) ?: return null
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) active else null
        } catch (_: Exception) {
            null
        }
    }

    fun isNetworkConnected(): Boolean {
        val trackedOnline = synchronized(callbackLock) { defaultNetworkHasInternet }
        return trackedOnline || activeInternetNetwork() != null
    }

    private fun networkTokenOf(network: Network?): Long? =
        network?.let { runCatching { it.networkHandle }.getOrElse { System.identityHashCode(network).toLong() } }

    fun isBackedOff(nowMonoMs: Long = SystemClock.elapsedRealtime()): Boolean =
        backoffGate.isBackedOff(nowMonoMs)

    internal data class CachedTileValidators(
        val etag: String? = null,
        val lastModified: String? = null
    )

    internal data class TileFetchResult(
        val bytes: ByteArray?,
        val notModified: Boolean = false,
        val etag: String? = null,
        val lastModified: String? = null,
        val expiresAtEpochMs: Long = 0L
    )

    internal fun fetchTileConditional(
        z: Int,
        x: Int,
        y: Int,
        validators: CachedTileValidators? = null,
        connectionOpener: ((String) -> HttpsURLConnection)? = null,
        nowWallMs: () -> Long = { System.currentTimeMillis() }
    ): TileFetchResult = fetchTileConditionalWithCancel(z, x, y, validators, connectionOpener, nowWallMs, null)

    @JvmOverloads
    fun fetchTile(z: Int, x: Int, y: Int, cancelJob: Job? = null): ByteArray? =
        fetchTileConditionalWithCancel(
            z = z,
            x = x,
            y = y,
            validators = null,
            connectionOpener = connectionOpenerForTest,
            cancelJob = cancelJob
        ).bytes

    internal fun fetchTileConditionalWithCancel(
        z: Int,
        x: Int,
        y: Int,
        validators: CachedTileValidators? = null,
        connectionOpener: ((String) -> HttpsURLConnection)? = null,
        nowWallMs: () -> Long = { System.currentTimeMillis() },
        cancelJob: Job? = null
    ): TileFetchResult {
        if (closed || cancelJob?.isCancelled == true || !DataTileGuards.isValidTileCoord(z, x, y)) return TileFetchResult(null)
        val startEpoch = backoffGate.currentRateLimitEpoch()
        val startConnEpoch = backoffGate.currentConnectivityEpoch()
        val urls = buildTileUrls(z, x, y)
        var lastFailureReason: String? = null
        var sawBackoffableFailure = false
        var sawNotFound = false
        for (urlStr in urls) {
            if (closed || cancelJob?.isCancelled == true) return TileFetchResult(null)
            var conn: HttpsURLConnection? = null
            var cancelHandle: DisposableHandle? = null
            var keepAliveReusable = false
            try {
                val opened = connectionOpener?.invoke(urlStr) ?: DataNetSecurity.openVerifiedHttpsConnection(
                    urlStr = urlStr,
                    connectTimeoutMs = 3_000,
                    readTimeoutMs = 4_000,
                    userAgent = sanitizedUserAgent,
                    accept = "image/png,image/*;q=0.9,*/*;q=0.5",
                    acceptEncoding = "identity"
                )
                val registered = synchronized(callbackLock) {
                    if (closed || cancelJob?.isCancelled == true) false else { activeConnections.add(opened); true }
                }
                if (!registered) {
                    runCatching { opened.disconnect() }
                    return TileFetchResult(null)
                }
                conn = opened
                cancelHandle = cancelJob?.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { opened.disconnect() }
                }
                if (cancelJob?.isCancelled == true) throw CancellationException("Tile HTTP fetch cancelled")
                validators?.etag?.takeIf { it.isNotBlank() }?.let {
                    conn.setRequestProperty("If-None-Match", DataNetSecurity.sanitizeHeaderValue(it, ""))
                }
                validators?.lastModified?.takeIf { it.isNotBlank() }?.let {
                    conn.setRequestProperty("If-Modified-Since", DataNetSecurity.sanitizeHeaderValue(it, ""))
                }
                val code = conn.responseCode
                if (cancelJob?.isCancelled == true) throw CancellationException("Tile HTTP fetch cancelled")
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    keepAliveReusable = !closed
                    backoffGate.recordSuccess(startEpoch, SystemClock.elapsedRealtime())
                    return TileFetchResult(
                        bytes = null,
                        notModified = true,
                        etag = conn.getHeaderField("ETag") ?: validators?.etag,
                        lastModified = conn.getHeaderField("Last-Modified") ?: validators?.lastModified,
                        expiresAtEpochMs = computeEffectiveExpiryEpochMs(
                            conn.getHeaderField("Cache-Control"),
                            conn.getHeaderField("Expires"),
                            nowWallMs()
                        )
                    )
                }
                if (code == HttpURLConnection.HTTP_OK) {
                    val contentLength = conn.contentLengthLong
                    if (contentLength > MAX_TILE_HTTP_BYTES) {
                        Log.w(TAG, "Tile HTTP body too large ($contentLength B)")
                        DataNetSecurity.drainQuietly(conn.inputStream, maxBytes = 8_192)
                        sawBackoffableFailure = true
                        lastFailureReason = "HTTP200_OVERSIZE"
                        continue
                    }
                    val bytes = DataNetSecurity.readBounded(
                        input = conn.inputStream,
                        maxBytes = MAX_TILE_HTTP_BYTES,
                        maxDurationMs = TILE_READ_DEADLINE_MS,
                        initialBufferSize = 16_384,
                        expectedContentLength = contentLength
                    )
                    if (cancelJob?.isCancelled == true) throw CancellationException("Tile HTTP fetch cancelled")
                    if (closed) return TileFetchResult(null)
                    if (bytes != null && TileValidation.isValidPngTile(bytes)) {
                        keepAliveReusable = true
                        backoffGate.recordSuccess(startEpoch, SystemClock.elapsedRealtime())
                        return TileFetchResult(
                            bytes = bytes,
                            notModified = false,
                            etag = conn.getHeaderField("ETag"),
                            lastModified = conn.getHeaderField("Last-Modified"),
                            expiresAtEpochMs = computeEffectiveExpiryEpochMs(
                                conn.getHeaderField("Cache-Control"),
                                conn.getHeaderField("Expires"),
                                nowWallMs()
                            )
                        )
                    }
                    sawBackoffableFailure = true
                    lastFailureReason = "HTTP200_INVALID_PNG"
                    Log.w(TAG, "Tile HTTP 200 payload failed PNG validation")
                } else {
                    DataNetSecurity.drainQuietly(
                        conn.errorStream ?: runCatching { conn.inputStream }.getOrNull(),
                        maxBytes = 8_192
                    )
                    if (code == 429 || code == HttpURLConnection.HTTP_UNAVAILABLE) {
                        if (!closed) applyRateLimitBackoff(conn.getHeaderField("Retry-After"))
                        return TileFetchResult(null)
                    }
                    if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                        sawNotFound = true
                    } else if (isBackoffableHttpStatus(code)) {
                        sawBackoffableFailure = true
                        lastFailureReason = "HTTP_$code"
                    }
                    Log.w(TAG, "Tile HTTP error status=$code")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (cancelJob?.isCancelled == true) throw CancellationException("Tile HTTP fetch cancelled", e)
                sawBackoffableFailure = true
                lastFailureReason = e.javaClass.simpleName
            } finally {
                cancelHandle?.dispose()
                if (conn != null) {
                    synchronized(callbackLock) { activeConnections.remove(conn) }
                }
                if (!keepAliveReusable || closed || cancelJob?.isCancelled == true) runCatching { conn?.disconnect() }
            }
        }
        if (shouldTriggerClientBackoff(sawBackoffableFailure, sawNotFound) && !closed && cancelJob?.isCancelled != true) {
            applyClientErrorBackoff(lastFailureReason ?: "Exception", startConnEpoch)
        }
        return TileFetchResult(null)
    }

    override fun close() {
        val toDisconnect: List<HttpsURLConnection>
        synchronized(callbackLock) {
            closed = true
            currentDefaultNetworkToken = null
            defaultNetworkHasInternet = false
            toDisconnect = activeConnections.toList()
            activeConnections.clear()
            if (networkCallbackRegistered) {
                runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
                networkCallbackRegistered = false
            }
        }
        for (c in toDisconnect) runCatching { c.disconnect() }
    }

    private fun registerNetworkCallbackLocked() {
        val cm = connectivityManager ?: return
        try {
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "registerDefaultNetworkCallback failed: ${t.javaClass.simpleName}")
        }
    }

    private fun applyRateLimitBackoff(retryAfterHeader: String?) {
        val backoffMs = backoffGate.recordRateLimit(retryAfterHeader, SystemClock.elapsedRealtime())
        Log.w(TAG, "Tile server rate-limited (429/503); backing off ${backoffMs / 1000}s")
    }

    private fun applyClientErrorBackoff(errorName: String, startConnectivityEpoch: Long) {
        val backoffMs = backoffGate.recordClientError(SystemClock.elapsedRealtime(), startConnectivityEpoch)
        if (backoffMs > 0L) {
            Log.w(TAG, "Tile fetch failed ($errorName); backing off ${backoffMs / 1000}s")
        }
    }

    companion object {
        private const val TAG = "OsmTileHttpClient"
        private const val MAX_TILE_HTTP_BYTES = 512 * 1024
        private const val TILE_READ_DEADLINE_MS = 12_000L
        internal const val MIN_TILE_CACHE_RETENTION_MS = 7L * 24L * 60L * 60L * 1_000L
        private val MAX_AGE_REGEX = Regex("""(?i)(?:^|,)\s*max-age\s*=\s*(\d{1,12})\b""")
        private val HTTP_DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
                .withResolverStyle(ResolverStyle.STRICT)
                .withZone(ZoneOffset.UTC)

        /** Compliant OSMF primary tile endpoint only (FOSSGIS mirror removed per LEGAL-002). */
        internal fun buildTileUrls(z: Int, x: Int, y: Int): List<String> =
            listOf("https://tile.openstreetmap.org/$z/$x/$y.png")

        /** Honours Cache-Control max-age / Expires with a mandatory >=7-day OSMF Tile Usage Policy retention floor. */
        internal fun computeEffectiveExpiryEpochMs(
            cacheControlHeader: String?,
            expiresHeader: String?,
            nowWallMs: Long
        ): Long {
            val minFloor = nowWallMs + MIN_TILE_CACHE_RETENTION_MS
            var serverExpiry = 0L
            cacheControlHeader?.let { cc ->
                MAX_AGE_REGEX.find(cc)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { secs ->
                    serverExpiry = nowWallMs + secs.coerceAtMost(365L * 86_400L) * 1_000L
                }
            }
            if (serverExpiry == 0L && !expiresHeader.isNullOrBlank()) {
                runCatching {
                    ZonedDateTime.parse(expiresHeader.trim(), HTTP_DATE_FORMATTER).toInstant().toEpochMilli()
                }.getOrNull()?.let { serverExpiry = it }
            }
            return maxOf(minFloor, serverExpiry)
        }

        internal fun computeRateLimitBackoffMs(
            retryAfterHeader: String?,
            streak: Int,
            nowWallMs: Long = System.currentTimeMillis()
        ): Long = OsmTileBackoffGate.computeRateLimitBackoffMs(retryAfterHeader, streak, nowWallMs)

        internal fun computeClientErrorBackoffMs(streak: Int): Long =
            OsmTileBackoffGate.computeClientErrorBackoffMs(streak)

        /** Classifies unexpected non-200/304/404/429/503 HTTP statuses (incl. 204, 401, 407, 408, 451) as backoffable. */
        internal fun isBackoffableHttpStatus(statusCode: Int): Boolean =
            statusCode != HttpURLConnection.HTTP_OK &&
                statusCode != HttpURLConnection.HTTP_NOT_MODIFIED &&
                statusCode != HttpURLConnection.HTTP_NOT_FOUND &&
                statusCode != 429 &&
                statusCode != HttpURLConnection.HTTP_UNAVAILABLE

        internal fun shouldTriggerClientBackoff(sawBackoffableFailure: Boolean, sawNotFound: Boolean): Boolean =
            sawBackoffableFailure && !sawNotFound
    }
}

/**
 * Pure thread-safe connectivity and dual-backoff gate for HTTP tile fetching.
 * Owns all backoff timing constants, RFC 9110 Retry-After parsing, and deadline/streak/epoch state
 * under [stateLock] with zero back-reference to [OsmTileHttpClient].
 */
internal class OsmTileBackoffGate {
    private val stateLock = Any()
    private var rateLimitBackoffUntilMonoMs = 0L
    private var clientErrorBackoffUntilMonoMs = 0L
    private var hadInternet = false
    private var lastOnlineNetworkToken: Long? = null
    private var consecutiveRateLimits = 0
    private var consecutiveNetworkErrors = 0
    private var rateLimitEpoch = 0L
    private var connectivityEpoch = 0L

    fun setInitialOnline(online: Boolean, networkToken: Long? = null) {
        synchronized(stateLock) {
            hadInternet = online
            lastOnlineNetworkToken = if (online) networkToken else null
        }
    }

    fun currentRateLimitEpoch(): Long = synchronized(stateLock) { rateLimitEpoch }

    fun currentConnectivityEpoch(): Long = synchronized(stateLock) { connectivityEpoch }

    fun isBackedOff(nowMonoMs: Long): Boolean = synchronized(stateLock) {
        nowMonoMs < rateLimitBackoffUntilMonoMs || nowMonoMs < clientErrorBackoffUntilMonoMs
    }

    fun isRateLimitBackedOff(nowMonoMs: Long): Boolean = synchronized(stateLock) {
        nowMonoMs < rateLimitBackoffUntilMonoMs
    }

    fun clearAllBackoffs() {
        synchronized(stateLock) {
            rateLimitBackoffUntilMonoMs = 0L
            clientErrorBackoffUntilMonoMs = 0L
            consecutiveRateLimits = 0
            consecutiveNetworkErrors = 0
            connectivityEpoch++
        }
    }

    fun recordRateLimit(retryAfterHeader: String?, nowMonoMs: Long): Long = synchronized(stateLock) {
        val streak = consecutiveRateLimits.coerceAtMost(4)
        consecutiveRateLimits = (consecutiveRateLimits + 1).coerceAtMost(4)
        val backoffMs = computeRateLimitBackoffMs(retryAfterHeader, streak)
        rateLimitBackoffUntilMonoMs = maxOf(rateLimitBackoffUntilMonoMs, saturatedAdd(nowMonoMs, backoffMs))
        rateLimitEpoch++
        backoffMs
    }

    fun recordClientError(nowMonoMs: Long, startConnectivityEpoch: Long = -1L): Long = synchronized(stateLock) {
        if (startConnectivityEpoch >= 0L && connectivityEpoch != startConnectivityEpoch) {
            return@synchronized 0L
        }
        val streak = consecutiveNetworkErrors.coerceAtMost(2)
        consecutiveNetworkErrors = (consecutiveNetworkErrors + 1).coerceAtMost(2)
        val backoffMs = computeClientErrorBackoffMs(streak)
        clientErrorBackoffUntilMonoMs = maxOf(clientErrorBackoffUntilMonoMs, saturatedAdd(nowMonoMs, backoffMs))
        backoffMs
    }

    /**
     * Clears short client-error backoff unconditionally on valid HTTP 200; clears rate-limit
     * backoff/streak ONLY if no newer 429/503 occurred since [startEpoch] and the window elapsed.
     */
    fun recordSuccess(startEpoch: Long, nowMonoMs: Long) {
        synchronized(stateLock) {
            clientErrorBackoffUntilMonoMs = 0L
            consecutiveNetworkErrors = 0
            if (rateLimitEpoch == startEpoch && nowMonoMs >= rateLimitBackoffUntilMonoMs) {
                rateLimitBackoffUntilMonoMs = 0L
                consecutiveRateLimits = 0
            }
        }
    }

    /**
     * Updates connectivity strictly from the active default network state ([nowOnline]).
     * Clears short client network-error backoff on genuine offline -> online transitions while
     * preserving any active HTTP 429/503 `Retry-After` window.
     */
    fun onConnectivitySnapshot(nowOnline: Boolean, nowMonoMs: Long, networkToken: Long? = null): Boolean {
        synchronized(stateLock) {
            val networkChanged = nowOnline && networkToken != null &&
                lastOnlineNetworkToken != null && networkToken != lastOnlineNetworkToken
            val transitioned = nowOnline && (!hadInternet || networkChanged)
            hadInternet = nowOnline
            if (nowOnline) {
                if (networkToken != null) lastOnlineNetworkToken = networkToken
            } else {
                lastOnlineNetworkToken = null
            }
            if (!transitioned) return false
            connectivityEpoch++
            clientErrorBackoffUntilMonoMs = 0L
            consecutiveNetworkErrors = 0
            return nowMonoMs >= rateLimitBackoffUntilMonoMs
        }
    }

    fun onNetworkLost(stillOnline: Boolean, activeNetworkToken: Long? = null) {
        synchronized(stateLock) {
            hadInternet = stillOnline
            lastOnlineNetworkToken = if (stillOnline) activeNetworkToken else null
        }
    }

    private fun saturatedAdd(a: Long, b: Long): Long {
        if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
        if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
        return a + b
    }

    companion object {
        internal const val MIN_RATE_LIMIT_BACKOFF_SEC = 30L
        internal const val MAX_RATE_LIMIT_BACKOFF_SEC = 300L
        private const val BASE_RATE_LIMIT_BACKOFF_MS = MIN_RATE_LIMIT_BACKOFF_SEC * 1_000L
        private const val MAX_RATE_LIMIT_BACKOFF_MS = MAX_RATE_LIMIT_BACKOFF_SEC * 1_000L
        internal const val BASE_CLIENT_ERROR_BACKOFF_MS = 15_000L
        internal const val MAX_CLIENT_ERROR_BACKOFF_MS = 60_000L

        /**
         * Parses RFC 9110 `Retry-After` (strict `1*DIGIT` delay-seconds rejecting leading `+` OR
         * IMF-fixdate HTTP-date), clamping valid values to `[30s, 300s]` without Long overflow.
         */
        internal fun computeRateLimitBackoffMs(
            retryAfterHeader: String?,
            streak: Int,
            nowWallMs: Long = System.currentTimeMillis()
        ): Long {
            DataNetSecurity.parseRetryAfterMs(
                header = retryAfterHeader,
                nowWallMs = nowWallMs,
                minMs = BASE_RATE_LIMIT_BACKOFF_MS,
                maxMs = MAX_RATE_LIMIT_BACKOFF_MS
            )?.let { return it }
            val safeStreak = streak.coerceIn(0, 4)
            return (BASE_RATE_LIMIT_BACKOFF_MS shl safeStreak).coerceAtMost(MAX_RATE_LIMIT_BACKOFF_MS)
        }

        /** Short client-side exponential backoff (`15s -> 30s -> 60s`) for consecutive DNS/TLS/socket failures. */
        internal fun computeClientErrorBackoffMs(streak: Int): Long {
            val safeStreak = streak.coerceIn(0, 2)
            return (BASE_CLIENT_ERROR_BACKOFF_MS shl safeStreak).coerceAtMost(MAX_CLIENT_ERROR_BACKOFF_MS)
        }
    }
}
