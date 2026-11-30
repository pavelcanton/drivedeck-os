package tools.hulauncher.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import tools.hulauncher.domain.TileValidation
import java.io.Closeable
import java.net.HttpURLConnection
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
    private var networkCallbackRegistered = false
    @Volatile
    private var closed = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (closed) return
            checkAndNotifyInternet()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (closed) return
            checkAndNotifyInternet()
        }

        override fun onLost(network: Network) {
            if (closed) return
            val remaining = activeInternetNetwork(excluding = network)
            if (remaining == null) {
                backoffGate.onNetworkLost(stillOnline = false, activeNetworkToken = null)
            } else {
                val shouldNotify = backoffGate.onConnectivitySnapshot(
                    nowOnline = true,
                    nowMonoMs = SystemClock.elapsedRealtime(),
                    networkToken = networkTokenOf(remaining)
                )
                if (shouldNotify && !closed) {
                    onInternetAvailable()
                }
            }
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
            backoffGate.setInitialOnline(active != null, networkTokenOf(active))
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

    fun isNetworkConnected(excluding: Network? = null): Boolean = activeInternetNetwork(excluding) != null

    private fun networkTokenOf(network: Network?): Long? =
        network?.let { runCatching { it.networkHandle }.getOrElse { System.identityHashCode(network).toLong() } }

    fun isBackedOff(nowMonoMs: Long = SystemClock.elapsedRealtime()): Boolean =
        backoffGate.isBackedOff(nowMonoMs)

    fun fetchTile(z: Int, x: Int, y: Int): ByteArray? {
        if (closed || !DataTileGuards.isValidTileCoord(z, x, y)) return null
        val startEpoch = backoffGate.currentRateLimitEpoch()
        val startConnEpoch = backoffGate.currentConnectivityEpoch()
        val urls = listOf(
            "https://tile.openstreetmap.org/$z/$x/$y.png",
            "https://tile.openstreetmap.de/$z/$x/$y.png"
        )
        var lastFailureReason: String? = null
        var sawBackoffableFailure = false
        var sawNotFound = false
        for (urlStr in urls) {
            if (closed) return null
            var conn: HttpsURLConnection? = null
            var keepAliveReusable = false
            try {
                conn = DataNetSecurity.openVerifiedHttpsConnection(
                    urlStr = urlStr,
                    connectTimeoutMs = 3_000,
                    readTimeoutMs = 4_000,
                    userAgent = sanitizedUserAgent,
                    accept = "image/png,image/*;q=0.9,*/*;q=0.5",
                    acceptEncoding = "identity"
                )
                val code = conn.responseCode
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
                    if (closed) return null
                    if (bytes != null && TileValidation.isValidPngTile(bytes)) {
                        keepAliveReusable = true
                        backoffGate.recordSuccess(startEpoch, SystemClock.elapsedRealtime())
                        return bytes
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
                        return null
                    }
                    if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                        sawNotFound = true
                    } else if (isBackoffableHttpStatus(code)) {
                        sawBackoffableFailure = true
                        lastFailureReason = "HTTP_$code"
                    }
                    Log.w(TAG, "Tile HTTP error status=$code")
                }
            } catch (e: Exception) {
                sawBackoffableFailure = true
                lastFailureReason = e.javaClass.simpleName
            } finally {
                if (!keepAliveReusable || closed) conn?.disconnect()
            }
        }
        if (shouldTriggerClientBackoff(sawBackoffableFailure, sawNotFound) && !closed) {
            applyClientErrorBackoff(lastFailureReason ?: "Exception", startConnEpoch)
        }
        return null
    }

    override fun close() {
        synchronized(callbackLock) {
            closed = true
            if (networkCallbackRegistered) {
                runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
                networkCallbackRegistered = false
            }
        }
    }

    private fun registerNetworkCallbackLocked() {
        val cm = connectivityManager ?: return
        try {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, networkCallback)
            networkCallbackRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "registerNetworkCallback failed: ${t.javaClass.simpleName}")
        }
    }

    private fun checkAndNotifyInternet() {
        if (closed) return
        val active = activeInternetNetwork()
        val shouldNotify = backoffGate.onConnectivitySnapshot(
            nowOnline = active != null,
            nowMonoMs = SystemClock.elapsedRealtime(),
            networkToken = networkTokenOf(active)
        )
        if (shouldNotify && !closed) {
            onInternetAvailable()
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
        internal const val MIN_RATE_LIMIT_BACKOFF_SEC = 30L
        internal const val MAX_RATE_LIMIT_BACKOFF_SEC = 300L
        private const val BASE_RATE_LIMIT_BACKOFF_MS = MIN_RATE_LIMIT_BACKOFF_SEC * 1_000L
        private const val MAX_RATE_LIMIT_BACKOFF_MS = MAX_RATE_LIMIT_BACKOFF_SEC * 1_000L
        internal const val BASE_CLIENT_ERROR_BACKOFF_MS = 15_000L
        internal const val MAX_CLIENT_ERROR_BACKOFF_MS = 60_000L

        /**
         * Parses `Retry-After` seconds clamping BEFORE multiplying by `1_000L` so values above
         * `Long.MAX_VALUE / 1_000` (and >`Long.MAX_VALUE` positive decimals) never overflow or drop to min backoff.
         */
        internal fun computeRateLimitBackoffMs(retryAfterHeader: String?, streak: Int): Long {
            val trimmed = retryAfterHeader?.trim()
            if (!trimmed.isNullOrEmpty()) {
                val headerSeconds = trimmed.toLongOrNull()
                if (headerSeconds != null) {
                    if (headerSeconds > 0L) {
                        return headerSeconds.coerceIn(MIN_RATE_LIMIT_BACKOFF_SEC, MAX_RATE_LIMIT_BACKOFF_SEC) * 1_000L
                    }
                } else if (isPositiveOverflowDecimal(trimmed)) {
                    return MAX_RATE_LIMIT_BACKOFF_MS
                }
            }
            val safeStreak = streak.coerceIn(0, 4)
            return (BASE_RATE_LIMIT_BACKOFF_MS shl safeStreak).coerceAtMost(MAX_RATE_LIMIT_BACKOFF_MS)
        }

        private fun isPositiveOverflowDecimal(value: String): Boolean {
            var hasNonZero = false
            for (i in 0 until value.length) {
                val ch = value[i]
                if (ch !in '0'..'9') return false
                if (ch != '0') hasNonZero = true
            }
            return hasNonZero
        }

        /** Short client-side exponential backoff (`15s -> 30s -> 60s`) for consecutive DNS/TLS/socket failures. */
        internal fun computeClientErrorBackoffMs(streak: Int): Long {
            val safeStreak = streak.coerceIn(0, 2)
            return (BASE_CLIENT_ERROR_BACKOFF_MS shl safeStreak).coerceAtMost(MAX_CLIENT_ERROR_BACKOFF_MS)
        }

        /** Classifies HTTP statuses indicating captive portals, proxy blocks, or server outages (excludes 404/429/503). */
        internal fun isBackoffableHttpStatus(statusCode: Int): Boolean =
            statusCode in 300..399 ||
                statusCode == HttpURLConnection.HTTP_FORBIDDEN ||
                (statusCode in 500..599 && statusCode != HttpURLConnection.HTTP_UNAVAILABLE)

        internal fun shouldTriggerClientBackoff(sawBackoffableFailure: Boolean, sawNotFound: Boolean): Boolean =
            sawBackoffableFailure && !sawNotFound
    }
}

/**
 * Pure thread-safe connectivity and dual-backoff gate for [OsmTileHttpClient].
 * Synchronizes all deadline/streak/epoch state under [stateLock] so concurrent 429s never shrink
 * active deadlines and stale HTTP 200 responses never wipe newer server rate-limit windows.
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
        val backoffMs = OsmTileHttpClient.computeRateLimitBackoffMs(retryAfterHeader, streak)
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
        val backoffMs = OsmTileHttpClient.computeClientErrorBackoffMs(streak)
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
}
