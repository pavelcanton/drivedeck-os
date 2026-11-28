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
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * Shared outbound HTTPS SSRF / DNS-rebinding protection and HTTP header sanitization for `data/`.
 * Blocks loopback, unspecified, RFC1918, CGNAT, link-local, ULA, multicast, reserved, documentation,
 * Teredo, 6to4, and private IPv4-mapped/NAT64 addresses both at DNS resolution and pre-TLS-handshake.
 */
internal object DataNetSecurity {
    fun sanitizeHeaderValue(raw: String?, fallback: String, maxLen: Int = 128): String {
        if (raw == null || maxLen <= 0) return fallback
        val sb = StringBuilder(minOf(raw.length, maxLen))
        for (i in 0 until raw.length) {
            val ch = raw[i]
            if (ch !in ' '..'~') continue
            if (sb.length >= maxLen) break
            sb.append(ch)
        }
        val clean = sb.toString().trim()
        return if (clean.isEmpty()) fallback else clean
    }

    internal fun isPublicIpv4(b: ByteArray): Boolean {
        if (b.size != 4) return false
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        return when {
            b0 == 0 -> false                                    // 0.0.0.0/8
            b0 == 10 -> false                                   // 10.0.0.0/8
            b0 == 100 && (b1 and 0xC0) == 64 -> false           // 100.64.0.0/10 (CGNAT)
            b0 == 127 -> false                                  // 127.0.0.0/8 (loopback)
            b0 == 169 && b1 == 254 -> false                     // 169.254.0.0/16 (link-local)
            b0 == 172 && b1 in 16..31 -> false                  // 172.16.0.0/12
            b0 == 192 && b1 == 0 && b2 == 0 -> false            // 192.0.0.0/24
            b0 == 192 && b1 == 0 && b2 == 2 -> false            // 192.0.2.0/24 (TEST-NET-1)
            b0 == 192 && b1 == 168 -> false                     // 192.168.0.0/16
            b0 == 198 && (b1 == 18 || b1 == 19) -> false        // 198.18.0.0/15
            b0 == 198 && b1 == 51 && b2 == 100 -> false         // 198.51.100.0/24 (TEST-NET-2)
            b0 == 203 && b1 == 0 && b2 == 113 -> false          // 203.0.113.0/24 (TEST-NET-3)
            b0 >= 224 -> false                                  // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved/broadcast
            else -> true
        }
    }

    internal fun isPublicIpv6(b: ByteArray): Boolean {
        if (b.size != 16) return false
        fun u8(idx: Int): Int = b[idx].toInt() and 0xFF
        var first10Zero = true
        for (i in 0 until 10) {
            if (b[i].toInt() != 0) {
                first10Zero = false
                break
            }
        }
        if (first10Zero) {
            // ::, ::1, and deprecated ::0:0/96 IPv4-compatible addresses
            if (b[10].toInt() == 0 && b[11].toInt() == 0) return false
            // ::ffff:0:0/96 IPv4-mapped IPv6 -> validate embedded IPv4
            if (u8(10) == 0xFF && u8(11) == 0xFF) {
                return isPublicIpv4(byteArrayOf(b[12], b[13], b[14], b[15]))
            }
        }
        // Well-known NAT64 prefix 64:ff9b::/96 (allow ONLY when middle 8 bytes are zero & embedded IPv4 is public)
        if (u8(0) == 0x00 && u8(1) == 0x64 && u8(2) == 0xFF && u8(3) == 0x9B) {
            for (i in 4 until 12) {
                if (b[i].toInt() != 0) return false
            }
            return isPublicIpv4(byteArrayOf(b[12], b[13], b[14], b[15]))
        }
        val b0 = u8(0)
        if ((b0 and 0xE0) != 0x20) return false // Require 2000::/3 Global Unicast
        val b1 = u8(1)
        val b2 = u8(2)
        val b3 = u8(3)
        return when {
            b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00 -> false               // 2001:0000::/32 (Teredo)
            b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 &&
                u8(4) == 0x00 && u8(5) == 0x00 -> false                                 // 2001:0002::/48 (Benchmarking)
            b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && (b3 and 0xF0) == 0x10 -> false    // 2001:0010::/28 (ORCHID)
            b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && (b3 and 0xF0) == 0x20 -> false    // 2001:0020::/28 (ORCHIDv2)
            b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8 -> false               // 2001:0db8::/32 (Documentation)
            b0 == 0x20 && b1 == 0x02 -> false                                           // 2002::/16 (6to4)
            b0 == 0x3F && b1 == 0xFF && (b2 and 0xF0) == 0x00 -> false                  // 3fff::/20 (RFC 9637 Documentation)
            else -> true
        }
    }

    fun isPublicInternetAddress(addr: InetAddress?): Boolean {
        if (addr == null) return false
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress ||
            addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return false
        }
        val raw = addr.address ?: return false
        return when (raw.size) {
            4 -> isPublicIpv4(raw)
            16 -> isPublicIpv6(raw)
            else -> false
        }
    }

    fun verifyHostResolvesPublic(host: String) {
        if (host.isBlank()) throw IOException("Blank host")
        val addrs = InetAddress.getAllByName(host)
        if (addrs.isEmpty()) throw IOException("Unresolvable host")
        for (addr in addrs) {
            if (!isPublicInternetAddress(addr)) {
                throw IOException("Blocked non-public address")
            }
        }
    }

    fun openVerifiedHttpsConnection(
        urlStr: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        userAgent: String,
        accept: String
    ): HttpsURLConnection {
        val url = URL(urlStr)
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw IOException("Only HTTPS URLs are allowed")
        }
        if (url.userInfo != null) {
            throw IOException("HTTPS userinfo is not allowed")
        }
        if (url.port != -1 && url.port != 443) {
            throw IOException("Non-standard HTTPS port is not allowed")
        }
        val host = url.host
        if (host.isNullOrBlank()) {
            throw IOException("Missing HTTPS host")
        }
        verifyHostResolvesPublic(host)
        val conn = url.openConnection() as? HttpsURLConnection
            ?: throw IOException("Expected HttpsURLConnection")
        val baseFactory: SSLSocketFactory = conn.sslSocketFactory
            ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
        conn.sslSocketFactory = PublicOnlySslSocketFactory(baseFactory)
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", sanitizeHeaderValue(userAgent, TileRepository.APP_USER_AGENT))
        conn.setRequestProperty("Accept", sanitizeHeaderValue(accept, "*/*"))
        return conn
    }

    private class PublicOnlySslSocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            if (!isPublicInternetAddress(s.inetAddress)) {
                runCatching { s.close() }
                throw IOException("Blocked non-public socket peer")
            }
            return verifyConnected(delegate.createSocket(s, host, port, autoClose))
        }

        override fun createSocket(host: String, port: Int): Socket {
            verifyHostResolvesPublic(host)
            return verifyConnected(delegate.createSocket(host, port))
        }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
            verifyHostResolvesPublic(host)
            return verifyConnected(delegate.createSocket(host, port, localHost, localPort))
        }

        override fun createSocket(host: InetAddress, port: Int): Socket {
            if (!isPublicInternetAddress(host)) throw IOException("Blocked non-public address")
            return verifyConnected(delegate.createSocket(host, port))
        }

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int
        ): Socket {
            if (!isPublicInternetAddress(address)) throw IOException("Blocked non-public address")
            return verifyConnected(delegate.createSocket(address, port, localAddress, localPort))
        }

        private fun verifyConnected(sock: Socket): Socket {
            if (!isPublicInternetAddress(sock.inetAddress)) {
                runCatching { sock.close() }
                throw IOException("Blocked non-public peer address")
            }
            return sock
        }
    }
}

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
        if (!externalReadyAtStart) return false
        synchronized(missLock) {
            if (storageGeneration != storageGenAtStart) return false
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
        nowMonoMs: Long
    ): Boolean {
        synchronized(missLock) {
            if (reconnectEpoch != reconnectEpochAtStart) return false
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
        DataNetSecurity.sanitizeHeaderValue(userAgent, TileRepository.APP_USER_AGENT)
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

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
            backoffGate.onNetworkLost(isNetworkConnected())
        }
    }

    /**
     * Registers [ConnectivityManager.NetworkCallback] explicitly after the owner finishes
     * initializing all fields, preventing cold-boot `this`-escape races from ConnectivityThread.
     */
    fun start() {
        synchronized(callbackLock) {
            if (closed || networkCallbackRegistered) return
            backoffGate.setInitialOnline(isNetworkConnected())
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
        backoffGate.isBackedOff(nowMonoMs)

    fun clearBackoff() {
        backoffGate.clearAllBackoffs()
    }

    fun fetchTile(z: Int, x: Int, y: Int): ByteArray? {
        if (!TileRepository.isValidTileCoord(z, x, y)) return null
        val startEpoch = backoffGate.currentRateLimitEpoch()
        val urls = listOf(
            "https://tile.openstreetmap.org/$z/$x/$y.png",
            "https://tile.openstreetmap.de/$z/$x/$y.png"
        )
        var lastExceptionName: String? = null
        var sawNetworkException = false
        var sawValidHttpResponse = false
        for (urlStr in urls) {
            var conn: HttpsURLConnection? = null
            try {
                conn = DataNetSecurity.openVerifiedHttpsConnection(
                    urlStr = urlStr,
                    connectTimeoutMs = 3_000,
                    readTimeoutMs = 4_000,
                    userAgent = sanitizedUserAgent,
                    accept = "image/png,image/*;q=0.9,*/*;q=0.5"
                )
                val code = conn.responseCode
                sawValidHttpResponse = true
                if (code == HttpURLConnection.HTTP_OK) {
                    val contentLength = conn.contentLengthLong
                    if (contentLength > MAX_TILE_HTTP_BYTES) {
                        Log.w(TAG, "Tile HTTP body too large ($contentLength B)")
                        drainQuietly(conn.inputStream)
                        continue
                    }
                    val bytes = readBounded(conn.inputStream, MAX_TILE_HTTP_BYTES)
                    if (bytes != null && TileValidation.isValidPngTile(bytes)) {
                        backoffGate.recordSuccess(startEpoch, SystemClock.elapsedRealtime())
                        return bytes
                    }
                    Log.w(TAG, "Tile HTTP 200 payload failed PNG validation")
                } else {
                    drainQuietly(conn.errorStream)
                    if (code == 429 || code == HttpURLConnection.HTTP_UNAVAILABLE) {
                        applyRateLimitBackoff(conn.getHeaderField("Retry-After"))
                        return null
                    }
                    Log.w(TAG, "Tile HTTP error status=$code")
                }
            } catch (e: Exception) {
                sawNetworkException = true
                lastExceptionName = e.javaClass.simpleName
            } finally {
                conn?.disconnect()
            }
        }
        if (sawNetworkException) {
            val errorName = lastExceptionName ?: "Exception"
            if (!sawValidHttpResponse) {
                applyClientErrorBackoff(errorName)
            } else {
                Log.w(TAG, "Tile mirror exception: $errorName")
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
        } catch (t: Throwable) {
            Log.w(TAG, "registerNetworkCallback failed: ${t.javaClass.simpleName}")
        }
    }

    private fun checkAndNotifyInternet() {
        val shouldNotify = backoffGate.onConnectivitySnapshot(
            nowOnline = isNetworkConnected(),
            nowMonoMs = SystemClock.elapsedRealtime()
        )
        if (shouldNotify) {
            onInternetAvailable()
        }
    }

    private fun applyRateLimitBackoff(retryAfterHeader: String?) {
        val backoffMs = backoffGate.recordRateLimit(retryAfterHeader, SystemClock.elapsedRealtime())
        Log.w(TAG, "Tile server rate-limited (429/503); backing off ${backoffMs / 1000}s")
    }

    private fun applyClientErrorBackoff(errorName: String) {
        val backoffMs = backoffGate.recordClientError(SystemClock.elapsedRealtime())
        Log.w(TAG, "Tile fetch failed ($errorName); backing off ${backoffMs / 1000}s")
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

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        return input.use { stream ->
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
    }

    companion object {
        private const val TAG = "OsmTileHttpClient"
        private const val MAX_TILE_HTTP_BYTES = 512 * 1024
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
    private var consecutiveRateLimits = 0
    private var consecutiveNetworkErrors = 0
    private var rateLimitEpoch = 0L

    fun setInitialOnline(online: Boolean) {
        synchronized(stateLock) {
            hadInternet = online
        }
    }

    fun currentRateLimitEpoch(): Long = synchronized(stateLock) { rateLimitEpoch }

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

    fun recordClientError(nowMonoMs: Long): Long = synchronized(stateLock) {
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
    fun onConnectivitySnapshot(nowOnline: Boolean, nowMonoMs: Long): Boolean {
        synchronized(stateLock) {
            val transitioned = nowOnline && !hadInternet
            hadInternet = nowOnline
            if (!transitioned) return false
            clientErrorBackoffUntilMonoMs = 0L
            consecutiveNetworkErrors = 0
            return nowMonoMs >= rateLimitBackoffUntilMonoMs
        }
    }

    fun onNetworkLost(stillOnline: Boolean) {
        synchronized(stateLock) {
            hadInternet = stillOnline
        }
    }

    private fun saturatedAdd(a: Long, b: Long): Long {
        if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
        if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
        return a + b
    }
}
