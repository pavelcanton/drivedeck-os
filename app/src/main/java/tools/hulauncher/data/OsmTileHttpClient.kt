package tools.hulauncher.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import tools.hulauncher.domain.TileValidation
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded HTTPS OSM tile fetcher with 429/503 exponential backoff, cached [ConnectivityManager],
 * and [ConnectivityManager.NetworkCallback] so a parked map recovers immediately when 4G connects.
 */
internal class OsmTileHttpClient(
    context: Context,
    private val userAgent: String,
    private val onInternetAvailable: () -> Unit
) : Closeable {
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val callbackLock = Any()
    @Volatile
    private var networkBackoffUntilMonoMs = 0L
    private val consecutiveRateLimits = AtomicInteger(0)
    private var networkCallbackRegistered = false
    @Volatile
    private var closed = false
    @Volatile
    private var hadInternet = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (closed) return
            checkAndNotifyInternet()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (closed) return
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                if (!hadInternet) {
                    hadInternet = true
                    clearBackoff()
                    onInternetAvailable()
                }
            } else {
                hadInternet = false
            }
        }

        override fun onLost(network: Network) {
            if (closed) return
            hadInternet = isNetworkConnected()
        }
    }

    /**
     * Registers [ConnectivityManager.NetworkCallback] explicitly after the owner finishes
     * initializing all fields, preventing cold-boot `this`-escape races from ConnectivityThread.
     */
    fun start() {
        synchronized(callbackLock) {
            if (closed || networkCallbackRegistered) return
            hadInternet = isNetworkConnected()
            registerNetworkCallbackLocked()
        }
    }

    fun isNetworkConnected(): Boolean {
        val cm = connectivityManager ?: return false
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    fun isBackedOff(nowMonoMs: Long = SystemClock.elapsedRealtime()): Boolean =
        nowMonoMs < networkBackoffUntilMonoMs

    fun clearBackoff() {
        networkBackoffUntilMonoMs = 0L
        consecutiveRateLimits.set(0)
    }

    fun fetchTile(z: Int, x: Int, y: Int): ByteArray? {
        val urls = listOf(
            "https://tile.openstreetmap.org/$z/$x/$y.png",
            "https://tile.openstreetmap.de/$z/$x/$y.png"
        )
        for (urlStr in urls) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3_000
                    readTimeout = 4_000
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept", "image/png,image/*;q=0.9,*/*;q=0.5")
                }
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_OK) {
                    val contentLength = conn.contentLengthLong
                    if (contentLength > MAX_TILE_HTTP_BYTES) {
                        drainQuietly(conn.inputStream)
                        continue
                    }
                    val bytes = readBounded(conn.inputStream, MAX_TILE_HTTP_BYTES)
                    if (bytes != null && TileValidation.isValidPngTile(bytes)) {
                        clearBackoff()
                        return bytes
                    }
                } else {
                    drainQuietly(conn.errorStream)
                    if (code == 429 || code == HttpURLConnection.HTTP_UNAVAILABLE) {
                        applyRateLimitBackoff(conn.getHeaderField("Retry-After"))
                        return null
                    }
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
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
        } catch (_: Throwable) {
        }
    }

    private fun checkAndNotifyInternet() {
        val nowOnline = isNetworkConnected()
        if (nowOnline && !hadInternet) {
            hadInternet = true
            clearBackoff()
            onInternetAvailable()
        } else {
            hadInternet = nowOnline
        }
    }

    private fun applyRateLimitBackoff(retryAfterHeader: String?) {
        val streak = consecutiveRateLimits.getAndIncrement().coerceAtMost(4)
        val backoffMs = computeRateLimitBackoffMs(retryAfterHeader, streak)
        networkBackoffUntilMonoMs = SystemClock.elapsedRealtime() + backoffMs
        Log.w(TAG, "Tile server rate-limited (429/503); backing off ${backoffMs / 1000}s")
    }

    private fun drainQuietly(stream: InputStream?) {
        if (stream == null) return
        runCatching {
            stream.use { s ->
                val buf = ByteArray(1_024)
                var drained = 0
                while (drained < 8_192) {
                    val r = s.read(buf)
                    if (r <= 0) break
                    drained += r
                }
            }
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? =
        input.use { stream ->
            val out = ByteArrayOutputStream(16_384)
            val buf = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = stream.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }

    companion object {
        private const val TAG = "OsmTileHttpClient"
        private const val MAX_TILE_HTTP_BYTES = 512 * 1024
        internal const val MIN_RATE_LIMIT_BACKOFF_SEC = 30L
        internal const val MAX_RATE_LIMIT_BACKOFF_SEC = 300L
        private const val BASE_RATE_LIMIT_BACKOFF_MS = MIN_RATE_LIMIT_BACKOFF_SEC * 1_000L
        private const val MAX_RATE_LIMIT_BACKOFF_MS = MAX_RATE_LIMIT_BACKOFF_SEC * 1_000L

        /**
         * Parses `Retry-After` seconds clamping BEFORE multiplying by `1_000L` so values above
         * `Long.MAX_VALUE / 1_000` never overflow negative and wrap down to the minimum backoff.
         */
        internal fun computeRateLimitBackoffMs(retryAfterHeader: String?, streak: Int): Long {
            val headerSeconds = retryAfterHeader?.trim()?.toLongOrNull()
            if (headerSeconds != null && headerSeconds > 0L) {
                return headerSeconds.coerceIn(MIN_RATE_LIMIT_BACKOFF_SEC, MAX_RATE_LIMIT_BACKOFF_SEC) * 1_000L
            }
            val safeStreak = streak.coerceIn(0, 4)
            return (BASE_RATE_LIMIT_BACKOFF_MS shl safeStreak).coerceAtMost(MAX_RATE_LIMIT_BACKOFF_MS)
        }
    }
}
