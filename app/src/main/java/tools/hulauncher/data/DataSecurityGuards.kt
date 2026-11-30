package tools.hulauncher.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * Shared outbound HTTPS SSRF / DNS-rebinding protection, bounded slowloris-safe stream helpers,
 * and HTTP header sanitization for `data/`. Enforces `Proxy.NO_PROXY`, port 443, expected-host
 * matching, scoped-IPv6/RFC-7526 blocking, and pinned-IP TCP sockets eliminating 2nd DNS lookups.
 */
internal object DataNetSecurity {
    internal const val DEFAULT_USER_AGENT = "DriveDeckOS/3.0"
    private const val HTTPS_PORT = 443
    internal const val DEFAULT_READ_DEADLINE_MS = 12_000L
    internal const val DEFAULT_DRAIN_DEADLINE_MS = 1_500L

    fun sanitizeHeaderValue(raw: String?, fallback: String, maxLen: Int = 128): String {
        if (raw == null || maxLen <= 0) return fallback
        val sb = StringBuilder(minOf(raw.length, maxLen))
        for (i in 0 until raw.length) {
            val ch = raw[i]
            if (ch !in ' '..'~') continue
            if (sb.length >= maxLen) break
            sb.append(ch)
        }
        return sb.toString().trim().ifEmpty { fallback }
    }

    internal fun isPublicIpv4(b: ByteArray): Boolean {
        if (b.size != 4) return false
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        return when {
            b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224 -> false              // 0/8, 10/8, 127/8, 224+/3
            b0 == 100 && (b1 and 0xC0) == 64 -> false                           // 100.64.0.0/10 (CGNAT)
            b0 == 169 && b1 == 254 -> false                                     // 169.254.0.0/16 (link-local)
            b0 == 172 && b1 in 16..31 -> false                                  // 172.16.0.0/12
            b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2) -> false               // 192.0.0.0/24, 192.0.2.0/24
            b0 == 192 && b1 == 88 && b2 == 99 -> false                          // 192.88.99.0/24 (RFC 7526)
            b0 == 192 && b1 == 168 -> false                                     // 192.168.0.0/16
            b0 == 198 && (b1 == 18 || b1 == 19) -> false                        // 198.18.0.0/15
            b0 == 198 && b1 == 51 && b2 == 100 -> false                         // 198.51.100.0/24
            b0 == 203 && b1 == 0 && b2 == 113 -> false                          // 203.0.113.0/24
            else -> true
        }
    }

    internal fun isPublicIpv6(b: ByteArray): Boolean {
        if (b.size != 16) return false
        fun u8(idx: Int): Int = b[idx].toInt() and 0xFF
        var first10Zero = true
        for (i in 0 until 10) {
            if (b[i].toInt() != 0) { first10Zero = false; break }
        }
        if (first10Zero) {
            if (b[10].toInt() == 0 && b[11].toInt() == 0) return false          // ::, ::1, ::0:0/96
            if (u8(10) == 0xFF && u8(11) == 0xFF) {                             // ::ffff:0:0/96 IPv4-mapped
                return isPublicIpv4(byteArrayOf(b[12], b[13], b[14], b[15]))
            }
        }
        if (u8(0) == 0x00 && u8(1) == 0x64 && u8(2) == 0xFF && u8(3) == 0x9B) { // 64:ff9b::/96 NAT64
            for (i in 4 until 12) if (b[i].toInt() != 0) return false
            return isPublicIpv4(byteArrayOf(b[12], b[13], b[14], b[15]))
        }
        val b0 = u8(0)
        if ((b0 and 0xE0) != 0x20) return false                                 // Require 2000::/3 Global Unicast
        val b1 = u8(1); val b2 = u8(2); val b3 = u8(3)
        return when {
            b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00 -> false               // Teredo
            b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 &&
                u8(4) == 0x00 && u8(5) == 0x00 -> false                                 // Benchmarking
            b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && (b3 and 0xF0) == 0x10 -> false    // ORCHID
            b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && (b3 and 0xF0) == 0x20 -> false    // ORCHIDv2
            b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8 -> false               // 2001:db8::/32
            b0 == 0x20 && b1 == 0x02 -> false                                           // 2002::/16 6to4
            b0 == 0x3F && b1 == 0xFF && (b2 and 0xF0) == 0x00 -> false                  // 3fff::/20 doc
            else -> true
        }
    }

    fun isPublicInternetAddress(addr: InetAddress?): Boolean {
        if (addr == null) return false
        if (addr is Inet6Address && (addr.scopeId != 0 || addr.scopedInterface != null)) return false
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress ||
            addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress
        ) return false
        val raw = addr.address ?: return false
        return when (raw.size) {
            4 -> isPublicIpv4(raw)
            16 -> isPublicIpv6(raw)
            else -> false
        }
    }

    internal fun normalizeHost(host: String): String {
        val t = host.trim()
        return if (t.length >= 2 && t.startsWith('[') && t.endsWith(']')) t.substring(1, t.length - 1) else t
    }

    private fun hasForbiddenUrlChar(s: String): Boolean {
        for (i in 0 until s.length) {
            val ch = s[i]
            if (ch < ' ' || ch == '\u007F' || ch.isISOControl() || ch.isWhitespace() || ch == '\u2028' || ch == '\u2029') {
                return true
            }
        }
        return false
    }

    fun resolvePublicAddresses(host: String): List<InetAddress> {
        if (host.isBlank() || hasForbiddenUrlChar(host) || '%' in host) throw IOException("Invalid host")
        val cleanHost = normalizeHost(host)
        if (cleanHost.isBlank() || '%' in cleanHost) throw IOException("Blank host")
        val addrs = InetAddress.getAllByName(cleanHost)
        if (addrs.isEmpty()) throw IOException("Unresolvable host")
        for (addr in addrs) {
            if (!isPublicInternetAddress(addr)) throw IOException("Blocked non-public address")
        }
        return addrs.toList()
    }

    fun verifyHostResolvesPublic(host: String) {
        resolvePublicAddresses(host)
    }

    fun openVerifiedHttpsConnection(
        urlStr: String, connectTimeoutMs: Int, readTimeoutMs: Int,
        userAgent: String, accept: String, acceptEncoding: String? = null
    ): HttpsURLConnection {
        if (urlStr.isEmpty() || hasForbiddenUrlChar(urlStr)) throw IOException("Invalid HTTPS URL")
        val uri = try { URI(urlStr) } catch (e: Exception) { throw IOException("Malformed HTTPS URI", e) }
        val url = try { URL(urlStr) } catch (e: Exception) { throw IOException("Malformed HTTPS URL", e) }
        if (!uri.scheme.equals("https", true) || !url.protocol.equals("https", true)) throw IOException("Only HTTPS URLs are allowed")
        if (uri.rawUserInfo != null || uri.userInfo != null || url.userInfo != null) throw IOException("HTTPS userinfo is not allowed")
        if ((uri.port != -1 && uri.port != HTTPS_PORT) || (url.port != -1 && url.port != HTTPS_PORT)) {
            throw IOException("Non-standard HTTPS port is not allowed")
        }
        val uriHost = uri.host; val host = url.host
        if (uriHost.isNullOrBlank() || host.isNullOrBlank() || '%' in uriHost || '%' in host ||
            !normalizeHost(host).equals(normalizeHost(uriHost), ignoreCase = true)
        ) throw IOException("Missing or invalid HTTPS host")
        val pinnedAddresses = resolvePublicAddresses(host)
        val conn = url.openConnection(Proxy.NO_PROXY) as? HttpsURLConnection ?: throw IOException("Expected HttpsURLConnection")
        val baseFactory = conn.sslSocketFactory ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
        conn.sslSocketFactory = PublicOnlySslSocketFactory(baseFactory, host, pinnedAddresses, connectTimeoutMs)
        conn.connectTimeout = connectTimeoutMs; conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false; conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", sanitizeHeaderValue(userAgent, DEFAULT_USER_AGENT))
        conn.setRequestProperty("Accept", sanitizeHeaderValue(accept, "*/*"))
        if (acceptEncoding != null) conn.setRequestProperty("Accept-Encoding", sanitizeHeaderValue(acceptEncoding, "identity"))
        return conn
    }

    /** Reads [input] bounded by [maxBytes] and monotonic [maxDurationMs] against slowloris trickles. */
    fun readBounded(
        input: InputStream, maxBytes: Int, maxDurationMs: Long = DEFAULT_READ_DEADLINE_MS,
        initialBufferSize: Int = 4_096, expectedContentLength: Long = -1L,
        nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ): ByteArray? {
        if (maxBytes < 0 || maxDurationMs <= 0L) return null
        val startMs = nowMonoMs()
        return input.use { stream ->
            if (expectedContentLength in 1L..maxBytes.toLong()) {
                val exactLen = expectedContentLength.toInt()
                val exact = ByteArray(exactLen)
                var offset = 0
                while (offset < exactLen) {
                    if (nowMonoMs() - startMs >= maxDurationMs) return null
                    val r = stream.read(exact, offset, exactLen - offset)
                    if (r <= 0) return exact.copyOf(offset)
                    if (nowMonoMs() - startMs >= maxDurationMs) return null
                    offset += r
                }
                if (nowMonoMs() - startMs >= maxDurationMs) return null
                val extra = stream.read()
                if (nowMonoMs() - startMs >= maxDurationMs) return null
                if (extra < 0) return exact
                if (exactLen >= maxBytes) return null
                val out = ByteArrayOutputStream(minOf(maxBytes, exactLen + 4_096))
                out.write(exact); out.write(extra)
                return readRemainingBounded(stream, out, exactLen + 1, maxBytes, startMs, maxDurationMs, nowMonoMs)
            }
            val out = ByteArrayOutputStream(initialBufferSize.coerceIn(256, maxBytes.coerceAtLeast(256)))
            readRemainingBounded(stream, out, 0, maxBytes, startMs, maxDurationMs, nowMonoMs)
        }
    }

    private fun readRemainingBounded(
        stream: InputStream, out: ByteArrayOutputStream, initialTotal: Int,
        maxBytes: Int, startMs: Long, maxDurationMs: Long, nowMonoMs: () -> Long
    ): ByteArray? {
        val buf = ByteArray(minOf(8_192, maxBytes.coerceAtLeast(1)))
        var total = initialTotal
        while (true) {
            if (nowMonoMs() - startMs >= maxDurationMs) return null
            val read = stream.read(buf)
            if (read <= 0) break
            if (nowMonoMs() - startMs >= maxDurationMs) return null
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    /** Drains up to [maxBytes] within [maxDurationMs] so slow error/oversize bodies cannot pin workers. */
    fun drainQuietly(
        stream: InputStream?, maxBytes: Int = 4_096, maxDurationMs: Long = DEFAULT_DRAIN_DEADLINE_MS,
        nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ) {
        if (stream == null || maxBytes <= 0 || maxDurationMs <= 0L) return
        val startMs = nowMonoMs()
        runCatching {
            stream.use { s ->
                val buf = ByteArray(1_024); var drained = 0
                while (drained < maxBytes) {
                    if (nowMonoMs() - startMs >= maxDurationMs) break
                    val r = s.read(buf)
                    if (r <= 0) break
                    drained += r
                    if (nowMonoMs() - startMs >= maxDurationMs) break
                }
            }
        }
    }

    /**
     * Pinning [SSLSocketFactory] enforcing port 443, case-insensitive expected host matching,
     * `Proxy.NO_PROXY` direct TCP connect to pre-verified public [pinnedAddresses], and peer checks.
     */
    internal class PublicOnlySslSocketFactory(
        private val delegate: SSLSocketFactory,
        expectedHost: String,
        pinnedAddresses: List<InetAddress>,
        private val connectTimeoutMs: Int = 4_000,
        private val rawSocketConnector: ((InetAddress, Int, InetAddress?, Int, Int) -> Socket)? = null
    ) : SSLSocketFactory() {
        private val normalizedExpectedHost: String = normalizeHost(expectedHost)
        private val canonicalExpectedHost: String = normalizedExpectedHost.lowercase(Locale.ROOT)
        private val safePinned: List<InetAddress> = pinnedAddresses.filter { isPublicInternetAddress(it) }
        private val pinnedSet: Set<InetAddress> = safePinned.toSet()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PublicOnlySslSocketFactory || rawSocketConnector != null || other.rawSocketConnector != null) {
                return false
            }
            return delegate == other.delegate &&
                canonicalExpectedHost == other.canonicalExpectedHost &&
                connectTimeoutMs == other.connectTimeoutMs &&
                pinnedSet == other.pinnedSet
        }

        override fun hashCode(): Int {
            if (rawSocketConnector != null) return System.identityHashCode(this)
            var h = delegate.hashCode()
            h = 31 * h + canonicalExpectedHost.hashCode()
            h = 31 * h + connectTimeoutMs
            return 31 * h + pinnedSet.hashCode()
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(): Socket = PinningSocket()

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            if (port != HTTPS_PORT || !hostMatches(host) || !isPublicInternetAddress(s.inetAddress)) {
                runCatching { s.close() }
                throw IOException("Blocked non-public or mismatched socket peer")
            }
            return verifyConnected(delegate.createSocket(s, host, port, autoClose))
        }

        override fun createSocket(host: String, port: Int): Socket = connectPinnedAndWrap(host, port, null, 0)
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            connectPinnedAndWrap(host, port, localHost, localPort)
        override fun createSocket(host: InetAddress, port: Int): Socket {
            if (port != HTTPS_PORT || !isPublicInternetAddress(host)) throw IOException("Blocked address or port")
            return verifyConnected(delegate.createSocket(host, port))
        }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
            if (port != HTTPS_PORT || !isPublicInternetAddress(address)) throw IOException("Blocked address or port")
            return verifyConnected(delegate.createSocket(address, port, localAddress, localPort))
        }

        private fun connectPinnedAndWrap(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket {
            if (port != HTTPS_PORT) throw IOException("Non-standard HTTPS port is not allowed")
            if (!hostMatches(host)) throw IOException("Host mismatch")
            if (safePinned.isEmpty()) throw IOException("No verified public addresses")
            val effectiveTimeout = connectTimeoutMs.coerceAtLeast(1)
            var lastFailure: IOException? = null
            for (addr in safePinned) {
                if (!isPublicInternetAddress(addr)) continue
                var raw: Socket? = null
                try {
                    raw = openPinnedRawSocket(addr, localHost, localPort, effectiveTimeout)
                    if (!isPublicInternetAddress(raw.inetAddress)) throw IOException("Blocked non-public peer")
                    return verifyConnected(delegate.createSocket(raw, host, port, true))
                } catch (e: IOException) {
                    runCatching { raw?.close() }
                    lastFailure = e
                } catch (t: Throwable) {
                    runCatching { raw?.close() }
                    throw t
                }
            }
            throw lastFailure ?: IOException("Unable to connect to pinned public address")
        }

        private fun openPinnedRawSocket(
            addr: InetAddress, localHost: InetAddress?, localPort: Int, timeoutMs: Int
        ): Socket {
            rawSocketConnector?.let { return it.invoke(addr, HTTPS_PORT, localHost, localPort, timeoutMs) }
            val sock = Socket(Proxy.NO_PROXY)
            try {
                if (localHost != null) sock.bind(InetSocketAddress(localHost, localPort))
                sock.connect(InetSocketAddress(addr, HTTPS_PORT), timeoutMs)
                return sock
            } catch (t: Throwable) {
                runCatching { sock.close() }
                throw t
            }
        }

        private fun hostMatches(host: String?): Boolean {
            if (host.isNullOrBlank() || normalizedExpectedHost.isEmpty()) return false
            val candidate = normalizeHost(host)
            if (candidate.equals(normalizedExpectedHost, ignoreCase = true)) return true
            if (':' in normalizedExpectedHost && ':' in candidate &&
                '%' !in normalizedExpectedHost && '%' !in candidate
            ) {
                return runCatching {
                    InetAddress.getByName(normalizedExpectedHost).address
                        .contentEquals(InetAddress.getByName(candidate).address)
                }.getOrDefault(false)
            }
            return false
        }

        private fun verifyConnected(sock: Socket): Socket {
            if (!isPublicInternetAddress(sock.inetAddress)) {
                runCatching { sock.close() }
                throw IOException("Blocked non-public peer address")
            }
            return sock
        }

        private inner class PinningSocket : Socket(Proxy.NO_PROXY) {
            override fun connect(endpoint: SocketAddress?) = connect(endpoint, connectTimeoutMs)

            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                val isa = endpoint as? InetSocketAddress ?: throw IOException("Unsupported socket endpoint")
                if (isa.port != HTTPS_PORT) throw IOException("Non-standard HTTPS port is not allowed")
                if (!hostMatches(isa.hostString)) throw IOException("Host mismatch on pinned socket")
                val target = safePinned.firstOrNull { isPublicInternetAddress(it) }
                    ?: throw IOException("No verified public addresses")
                val effectiveTimeout = if (timeout > 0) timeout else connectTimeoutMs.coerceAtLeast(1)
                super.connect(InetSocketAddress(target, HTTPS_PORT), effectiveTimeout)
                if (!isPublicInternetAddress(this.inetAddress)) {
                    runCatching { close() }
                    throw IOException("Blocked non-public peer address")
                }
            }
        }
    }
}

/**
 * Non-recursive O(n) pre-parse JSON structural guard (preventing Android 9 `libcore/json`
 * recursive `StackOverflowError` crashes and silent duplicate-key differentials) plus exact
 * integer and overflow-saturating JSON numeric extractors.
 */
internal object DataJsonSecurity {
    const val DEFAULT_MAX_DEPTH = 32
    private val BIG_INT_MIN = BigInteger.valueOf(Int.MIN_VALUE.toLong())
    private val BIG_INT_MAX = BigInteger.valueOf(Int.MAX_VALUE.toLong())
    private val BIG_LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE)
    private val BIG_LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE)
    private val BIG_DEC_LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE)
    private val BIG_DEC_LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE)

    private class ContainerFrame(val isObject: Boolean, val keys: HashSet<String>?)
    private enum class Expect { VALUE, FIRST_KEY_OR_OBJ_END, KEY, COLON, FIRST_VALUE_OR_ARR_END, AFTER_VALUE }
    private class ValueStep(val nextIdx: Int, val expect: Expect)
    private val INVALID_STEP = ValueStep(-1, Expect.AFTER_VALUE)

    /**
     * Validates that [raw] is a single well-formed JSON object `{ ... }` whose nesting depth never
     * exceeds [maxDepth] and contains zero duplicate keys (after `\uXXXX`/escape unescaping) in any object.
     */
    fun isSafeJsonObject(raw: String, maxDepth: Int = DEFAULT_MAX_DEPTH): Boolean {
        if (raw.isEmpty() || maxDepth < 1) return false
        val len = raw.length
        var i = skipWs(raw, 0, len)
        if (i >= len || raw[i] != '{') return false

        val stack = ArrayList<ContainerFrame>(minOf(maxDepth, 16))
        stack.add(ContainerFrame(isObject = true, keys = HashSet()))
        i++
        var state = Expect.FIRST_KEY_OR_OBJ_END

        while (stack.isNotEmpty()) {
            i = skipWs(raw, i, len)
            if (i >= len) return false
            val ch = raw[i]
            when (state) {
                Expect.FIRST_KEY_OR_OBJ_END -> if (ch == '}') {
                    stack.removeAt(stack.lastIndex); i++; state = Expect.AFTER_VALUE
                } else {
                    val keys = stack.last().keys ?: return false
                    i = readUniqueObjectKey(raw, i, len, keys)
                    if (i < 0) return false
                    state = Expect.COLON
                }
                Expect.KEY -> {
                    val keys = stack.last().keys ?: return false
                    i = readUniqueObjectKey(raw, i, len, keys)
                    if (i < 0) return false
                    state = Expect.COLON
                }
                Expect.COLON -> {
                    if (ch != ':') return false
                    i++; state = Expect.VALUE
                }
                Expect.FIRST_VALUE_OR_ARR_END -> if (ch == ']') {
                    stack.removeAt(stack.lastIndex); i++; state = Expect.AFTER_VALUE
                } else {
                    val step = consumeValueStart(raw, i, len, stack, maxDepth)
                    if (step.nextIdx < 0) return false
                    i = step.nextIdx; state = step.expect
                }
                Expect.VALUE -> {
                    val step = consumeValueStart(raw, i, len, stack, maxDepth)
                    if (step.nextIdx < 0) return false
                    i = step.nextIdx; state = step.expect
                }
                Expect.AFTER_VALUE -> if (stack.last().isObject) {
                    when (ch) {
                        ',' -> { i++; state = Expect.KEY }
                        '}' -> { stack.removeAt(stack.lastIndex); i++; state = Expect.AFTER_VALUE }
                        else -> return false
                    }
                } else {
                    when (ch) {
                        ',' -> { i++; state = Expect.VALUE }
                        ']' -> { stack.removeAt(stack.lastIndex); i++; state = Expect.AFTER_VALUE }
                        else -> return false
                    }
                }
            }
        }
        return skipWs(raw, i, len) == len
    }

    private fun readUniqueObjectKey(raw: String, start: Int, len: Int, keys: HashSet<String>): Int {
        if (raw[start] != '"') return -1
        val keyOut = StringBuilder(16)
        val nextIdx = readJsonString(raw, start, len, keyOut)
        if (nextIdx < 0 || !keys.add(keyOut.toString())) return -1
        return nextIdx
    }

    private fun consumeValueStart(
        raw: String, start: Int, len: Int, stack: ArrayList<ContainerFrame>, maxDepth: Int
    ): ValueStep = when (val ch = raw[start]) {
        '{' -> if (stack.size >= maxDepth) INVALID_STEP else {
            stack.add(ContainerFrame(isObject = true, keys = HashSet()))
            ValueStep(start + 1, Expect.FIRST_KEY_OR_OBJ_END)
        }
        '[' -> if (stack.size >= maxDepth) INVALID_STEP else {
            stack.add(ContainerFrame(isObject = false, keys = null))
            ValueStep(start + 1, Expect.FIRST_VALUE_OR_ARR_END)
        }
        '"' -> readJsonString(raw, start, len, out = null).let {
            if (it < 0) INVALID_STEP else ValueStep(it, Expect.AFTER_VALUE)
        }
        't' -> if (raw.regionMatches(start, "true", 0, 4)) ValueStep(start + 4, Expect.AFTER_VALUE) else INVALID_STEP
        'f' -> if (raw.regionMatches(start, "false", 0, 5)) ValueStep(start + 5, Expect.AFTER_VALUE) else INVALID_STEP
        'n' -> if (raw.regionMatches(start, "null", 0, 4)) ValueStep(start + 4, Expect.AFTER_VALUE) else INVALID_STEP
        else -> if (ch == '-' || ch in '0'..'9') {
            scanJsonNumber(raw, start, len).let { if (it < 0) INVALID_STEP else ValueStep(it, Expect.AFTER_VALUE) }
        } else {
            INVALID_STEP
        }
    }

    private fun skipWs(raw: String, start: Int, len: Int): Int {
        var i = start
        while (i < len) {
            when (raw[i]) {
                ' ', '\t', '\r', '\n' -> i++
                else -> return i
            }
        }
        return i
    }

    private fun readJsonString(raw: String, startQuote: Int, len: Int, out: StringBuilder?): Int {
        var i = startQuote + 1
        while (i < len) {
            val ch = raw[i]
            when {
                ch == '"' -> return i + 1
                ch == '\\' -> {
                    i++
                    if (i >= len) return -1
                    when (val esc = raw[i]) {
                        '"', '\\', '/' -> out?.append(esc)
                        'b' -> out?.append('\b')
                        'f' -> out?.append('\u000C')
                        'n' -> out?.append('\n')
                        'r' -> out?.append('\r')
                        't' -> out?.append('\t')
                        'u' -> {
                            if (i + 4 >= len) return -1
                            var code = 0
                            for (k in 1..4) {
                                val digit = hexDigit(raw[i + k])
                                if (digit < 0) return -1
                                code = (code shl 4) or digit
                            }
                            out?.append(code.toChar())
                            i += 4
                        }
                        else -> return -1
                    }
                    i++
                }
                ch == '\n' || ch == '\r' -> return -1
                else -> { out?.append(ch); i++ }
            }
        }
        return -1
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun scanJsonNumber(raw: String, start: Int, len: Int): Int {
        var i = start
        if (i < len && raw[i] == '-') i++
        if (i >= len) return -1
        when (raw[i]) {
            '0' -> { i++; if (i < len && raw[i] in '0'..'9') return -1 }
            in '1'..'9' -> { i++; while (i < len && raw[i] in '0'..'9') i++ }
            else -> return -1
        }
        if (i < len && raw[i] == '.') {
            i++
            if (i >= len || raw[i] !in '0'..'9') return -1
            while (i < len && raw[i] in '0'..'9') i++
        }
        if (i < len && (raw[i] == 'e' || raw[i] == 'E')) {
            i++
            if (i < len && (raw[i] == '+' || raw[i] == '-')) i++
            if (i >= len || raw[i] !in '0'..'9') return -1
            while (i < len && raw[i] in '0'..'9') i++
        }
        return i
    }

    /** Reads an exact integral `Int` (rejecting floats, strings, booleans, and out-of-range ints). */
    fun optExactInt(obj: JSONObject, key: String, defaultValue: Int): Int {
        val raw = obj.opt(key) ?: return defaultValue
        if (raw === JSONObject.NULL) return defaultValue
        return when (raw) {
            is Int -> raw
            is Short -> raw.toInt()
            is Byte -> raw.toInt()
            is Long -> if (raw in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) raw.toInt() else defaultValue
            is BigInteger -> if (raw >= BIG_INT_MIN && raw <= BIG_INT_MAX) raw.toInt() else defaultValue
            else -> defaultValue
        }
    }

    /** Reads an integer saturating to [Int.MIN_VALUE]..[Int.MAX_VALUE] instead of 32-bit modulo wrap. */
    fun optSaturatedInt(obj: JSONObject, key: String, defaultValue: Int): Int =
        parseSaturatedLongOrNull(obj.opt(key))?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()
            ?: defaultValue

    fun optSaturatedIntAt(arr: JSONArray, index: Int, defaultValue: Int): Int =
        parseSaturatedLongOrNull(arr.opt(index))?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()
            ?: defaultValue

    /** Reads a long saturating to [Long.MIN_VALUE]..[Long.MAX_VALUE] instead of 64-bit modulo wrap. */
    fun optSaturatedLong(obj: JSONObject, key: String, defaultValue: Long): Long =
        parseSaturatedLongOrNull(obj.opt(key)) ?: defaultValue

    fun canonicalizeZero(v: Double): Double = if (v == 0.0) 0.0 else v

    private fun parseSaturatedLongOrNull(raw: Any?): Long? {
        if (raw == null || raw === JSONObject.NULL) return null
        return when (raw) {
            is Long -> raw
            is Int -> raw.toLong()
            is Short -> raw.toLong()
            is Byte -> raw.toLong()
            is BigInteger -> when {
                raw < BIG_LONG_MIN -> Long.MIN_VALUE
                raw > BIG_LONG_MAX -> Long.MAX_VALUE
                else -> raw.toLong()
            }
            is BigDecimal -> clampBigDecimalToLong(raw)
            is Double -> doubleToSaturatedLongOrNull(raw)
            is Float -> doubleToSaturatedLongOrNull(raw.toDouble())
            is Number -> doubleToSaturatedLongOrNull(raw.toDouble())
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.length > 128) null
                else runCatching { clampBigDecimalToLong(BigDecimal(trimmed)) }.getOrNull()
            }
            else -> null
        }
    }

    internal fun clampBigDecimalToLong(dec: BigDecimal): Long {
        if (dec.signum() == 0) return 0L
        val adjExp = dec.precision().toLong() - 1L - dec.scale().toLong()
        if (adjExp < 0L) return 0L
        if (adjExp > 18L) return if (dec.signum() < 0) Long.MIN_VALUE else Long.MAX_VALUE
        if (dec.compareTo(BIG_DEC_LONG_MIN) <= 0) return Long.MIN_VALUE
        if (dec.compareTo(BIG_DEC_LONG_MAX) >= 0) return Long.MAX_VALUE
        return if (dec.scale() in -20..256) {
            dec.toLong()
        } else {
            doubleToSaturatedLongOrNull(dec.toDouble()) ?: 0L
        }
    }

    private fun doubleToSaturatedLongOrNull(v: Double): Long? = when {
        !v.isFinite() -> null
        v <= Long.MIN_VALUE.toDouble() -> Long.MIN_VALUE
        v >= Long.MAX_VALUE.toDouble() -> Long.MAX_VALUE
        else -> v.toLong()
    }
}

/**
 * Shared surrogate-safe Unicode display text sanitizer for `data/` labels (vehicle name, app labels,
 * route labels, and cached weather text). Strips BiDi/format controls, noncharacters, C1 controls,
 * private-use/unpaired surrogates, collapses control/whitespace to single ASCII space, preserves
 * unassigned code points for Android 9 emoji forward-compat, and rejects mark-only invisible strings.
 */
internal object DataTextSanitizer {
    fun sanitizeDisplayText(raw: String?, maxLen: Int, maxScanChars: Int = 512): String {
        if (raw.isNullOrEmpty() || maxLen <= 0 || maxScanChars <= 0) return ""
        val scanLimit = minOf(raw.length, maxScanChars)
        val sb = StringBuilder(minOf(scanLimit, maxLen))
        var prevSpace = true
        var i = 0
        while (i < scanLimit) {
            val ch = raw[i]
            val cp: Int
            if (ch.isHighSurrogate()) {
                if (i + 1 < scanLimit && raw[i + 1].isLowSurrogate()) {
                    cp = Character.toCodePoint(ch, raw[i + 1])
                    i += 2
                } else {
                    i++; continue
                }
            } else if (ch.isLowSurrogate()) {
                i++; continue
            } else {
                cp = ch.code
                i++
            }
            val type = Character.getType(cp)
            if (isUnicodeNoncharacter(cp) || cp == 0x034F || cp in 0xE0100..0xE01EF ||
                type == Character.FORMAT.toInt() || type == Character.PRIVATE_USE.toInt() ||
                type == Character.SURROGATE.toInt()
            ) continue
            if (cp < 0x20 || cp == 0x7F || Character.isISOControl(cp) || type == Character.CONTROL.toInt() ||
                Character.isWhitespace(cp) || type == Character.SPACE_SEPARATOR.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
            ) {
                if (!prevSpace) {
                    if (sb.length < maxLen) { sb.append(' '); prevSpace = true } else break
                }
                continue
            }
            val charCount = Character.charCount(cp)
            if (sb.length + charCount > maxLen) break
            sb.appendCodePoint(cp)
            prevSpace = false
        }
        val candidate = sb.toString().trimEnd(' ')
        return if (candidate.isEmpty() || !hasVisibleCodePoint(candidate)) "" else candidate
    }

    private fun isUnicodeNoncharacter(cp: Int): Boolean =
        cp in 0xFDD0..0xFDEF || (cp and 0xFFFF) >= 0xFFFE

    private fun hasVisibleCodePoint(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val type = Character.getType(cp)
            if (cp != ' '.code && type != Character.SPACE_SEPARATOR.toInt() &&
                type != Character.NON_SPACING_MARK.toInt() && type != Character.ENCLOSING_MARK.toInt() &&
                type != Character.COMBINING_SPACING_MARK.toInt()
            ) return true
            i += Character.charCount(cp)
        }
        return false
    }
}

/** Shared crash-safe file helpers: unpredictable temp names, best-effort dir fsync, and stale-temp reaping. */
internal object DataFileSecurity {
    private const val DEFAULT_STALE_TMP_AGE_MS = 60_000L
    private const val DEFAULT_FUTURE_TMP_SKEW_MS = 300_000L

    fun uniqueTempFile(parent: File, baseName: String): File {
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        return File(parent, "$baseName.$token.tmp")
    }

    /** Best-effort directory fsync for atomic rename durability (no-op on platforms denying dir open). */
    fun fsyncDirBestEffort(dir: File?) {
        if (dir == null) return
        runCatching {
            val path = dir.toPath()
            if (Files.isSymbolicLink(path)) return@runCatching
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
                ch.force(true)
            }
        }
    }

    /** Reaps orphaned `<baseName>.*.tmp` regular non-symlink files older than [staleAgeMs] or skewed >[futureSkewMs] ahead. */
    fun reapStaleTempFiles(
        parent: File, baseName: String, nowEpochMs: Long = System.currentTimeMillis(),
        staleAgeMs: Long = DEFAULT_STALE_TMP_AGE_MS, futureSkewMs: Long = DEFAULT_FUTURE_TMP_SKEW_MS
    ): Int {
        val prefix = "$baseName."; val staleCutoff = nowEpochMs - staleAgeMs.coerceAtLeast(0L)
        val futureThreshold = if (nowEpochMs > Long.MAX_VALUE - futureSkewMs) Long.MAX_VALUE else nowEpochMs + futureSkewMs
        var reaped = 0
        runCatching {
            if (Files.isSymbolicLink(parent.toPath())) return@runCatching
            for (f in parent.listFiles() ?: return@runCatching) {
                val name = f.name
                if (!name.startsWith(prefix) || !name.endsWith(".tmp") || name.length <= prefix.length + 4) continue
                val attrs = runCatching {
                    Files.readAttributes(f.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }.getOrNull() ?: continue
                if (!attrs.isRegularFile || attrs.isSymbolicLink) continue
                val mtime = attrs.lastModifiedTime().toMillis()
                if ((mtime <= staleCutoff || mtime > futureThreshold) && runCatching { f.delete() }.getOrDefault(false)) reaped++
            }
        }
        return reaped
    }
}

/** Shared leaf tile coordinate & offline-miss epoch guards (keeps `data/` intra-package graph acyclic). */
internal object DataTileGuards {
    fun isValidTileCoord(z: Int, x: Int, y: Int): Boolean {
        if (z !in 0..22) return false
        val limit = 1 shl z
        return x in 0 until limit && y in 0 until limit
    }

    fun shouldRecordOfflineMiss(externalReadyAtStart: Boolean, storageGenAtStart: Int, currentStorageGen: Int): Boolean =
        externalReadyAtStart && storageGenAtStart == currentStorageGen
}
