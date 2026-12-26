package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.TileValidation
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.FileTime
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.withLock

/**
 * Pass-2 Wave 2 security, concurrency, boundary, and resilience test suite (`T-1`..`T-15`)
 * verifying all 15 consolidated findings (`DAT2-1`..`DAT2-15`) in `tools.hulauncher.data`.
 */
class DataPass2HardeningTest {

    // -------------------------------------------------------------------------
    // Pure-JVM Test Harnesses
    // -------------------------------------------------------------------------

    private class FakeImageBitmap : ImageBitmap {
        override val width: Int = 64
        override val height: Int = 64
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = true
        override fun readPixels(
            buffer: IntArray, startX: Int, startY: Int, width: Int, height: Int, bufferOffset: Int, stride: Int
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    private class InMemoryPrefs(private val onFlush: (() -> Unit)? = null) : SharedPreferences {
        private val lock = ReentrantLock()
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(data) }
        override fun getString(k: String?, d: String?): String? =
            lock.withLock { if (k == null || !data.containsKey(k)) d else (data[k] as? String ?: d) }
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? =
            lock.withLock { if (k == null || !data.containsKey(k)) d else (data[k] as? Set<String>)?.toMutableSet() ?: d }
        override fun getInt(k: String?, d: Int): Int =
            lock.withLock { if (k == null || !data.containsKey(k)) d else (data[k] as? Int ?: d) }
        override fun getLong(k: String?, d: Long): Long =
            lock.withLock { if (k == null || !data.containsKey(k)) d else (data[k] as? Long ?: d) }
        override fun getFloat(k: String?, d: Float): Float =
            lock.withLock { if (k == null || !data.containsKey(k)) d else (data[k] as? Float ?: d) }
        override fun getBoolean(k: String?, d: Boolean): Boolean =
            lock.withLock { if (k == null || !data.containsKey(k)) d else (data[k] as? Boolean ?: d) }
        override fun contains(k: String?): Boolean = lock.withLock { k != null && data.containsKey(k) }
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val writes = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) { if (v == null) removals += k else { writes[k] = v; removals -= k } } }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) { if (v == null) removals += k else { writes[k] = v.toSet(); removals -= k } } }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) { writes[k] = v; removals -= k } }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) { writes[k] = v; removals -= k } }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) { writes[k] = v; removals -= k } }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) { writes[k] = v; removals -= k } }
            override fun remove(k: String?) = apply { if (k != null) { removals += k; writes.remove(k) } }
            override fun clear() = apply { clearAll = true; writes.clear(); removals.clear() }
            override fun commit(): Boolean { flush(); return true }
            override fun apply() { flush() }
            private fun flush() {
                lock.withLock {
                    if (clearAll) data.clear()
                    for (r in removals) data.remove(r)
                    for ((k, v) in writes) data[k] = v
                }
                onFlush?.invoke()
            }
        }
    }

    private class FakeAppContext(
        private val filesRoot: File,
        private val prefs: SharedPreferences = InMemoryPrefs(),
        private val cacheRoot: File = File(filesRoot, "cache")
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesRoot
        override fun getCacheDir(): File = cacheRoot
        override fun getPackageName(): String = "tools.hulauncher"
        override fun getPackageManager(): PackageManager? = null
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private class FakePeerSocket(private val peer: InetAddress?) : Socket() {
        val closedFlag = AtomicBoolean(false)
        override fun getInetAddress(): InetAddress? = peer
        override fun close() { closedFlag.set(true) }
    }

    private class MockDelegateSslFactory(
        private val wrapResult: (Socket?, String?, Int) -> Socket
    ) : SSLSocketFactory() {
        val calls = CopyOnWriteArrayList<String>()
        override fun getDefaultCipherSuites(): Array<String> = arrayOf("TLS_AES_128_GCM_SHA256")
        override fun getSupportedCipherSuites(): Array<String> = defaultCipherSuites
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            calls.add("wrap:$host:$port:$autoClose")
            return wrapResult(s, host, port)
        }
        override fun createSocket(host: String, port: Int): Socket {
            calls.add("host:$host:$port")
            return wrapResult(null, host, port)
        }
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
            calls.add("hostLocal:$host:$port")
            return wrapResult(null, host, port)
        }
        override fun createSocket(host: InetAddress, port: Int): Socket {
            calls.add("addr:${host.hostAddress}:$port")
            return wrapResult(null, host.hostAddress, port)
        }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
            calls.add("addrLocal:${address.hostAddress}:$port")
            return wrapResult(null, address.hostAddress, port)
        }
    }

    private fun awaitScopeIdle(rootJob: Job, timeoutMs: Long = 5_000L) = runBlocking {
        withTimeout(timeoutMs) {
            if (rootJob.isCancelled) {
                rootJob.join()
            } else {
                while (true) {
                    val pending = rootJob.children.toList()
                    if (pending.isEmpty()) break
                    pending.forEach { it.join() }
                }
            }
        }
    }

    private fun awaitAppCatalogIdle(repo: AppCatalogRepository, timeoutMs: Long = 5_000L) {
        val scope = AppCatalogRepository::class.java.getDeclaredField("scope")
            .apply { isAccessible = true }
            .get(repo) as CoroutineScope
        awaitScopeIdle(requireNotNull(scope.coroutineContext[Job]), timeoutMs)
    }

    private fun assertThrowsIo(label: String, block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("Expected IOException for $label", threw)
    }

    private fun validOpenMeteoJson(tempC: Double = -5.0, wmo: Int = 71): String = """
        {
          "current": {
            "temperature_2m": $tempC,
            "apparent_temperature": ${tempC - 3.0},
            "weather_code": $wmo,
            "wind_speed_10m": 12.0,
            "relative_humidity_2m": 78,
            "surface_pressure": 1013.2
          },
          "daily": {
            "temperature_2m_min": [${tempC - 4.0}],
            "temperature_2m_max": [${tempC + 2.0}]
          }
        }
    """.trimIndent()

    private fun buildSqliteHeader(
        magic: ByteArray = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII),
        pageSize: Int = 4096,
        writeVer: Int = 1,
        readVer: Int = 1,
        totalSize: Int = 100
    ): ByteArray {
        val buf = ByteArray(totalSize)
        magic.copyInto(buf, 0, 0, minOf(magic.size, totalSize))
        if (totalSize >= 20) {
            buf[16] = ((pageSize ushr 8) and 0xFF).toByte()
            buf[17] = (pageSize and 0xFF).toByte()
            buf[18] = (writeVer and 0xFF).toByte()
            buf[19] = (readVer and 0xFF).toByte()
        }
        return buf
    }

    // -------------------------------------------------------------------------
    // T-1 (DAT2-1): SSRF, Scoped IPv6, RFC 7526, URL CRLF/Zone-ID, Proxy.NO_PROXY, Pinning SSL Factory
    // -------------------------------------------------------------------------

    @Test
    fun t1_dataNetSecurity_blocksScopedIpv6Rfc7526UrlControlBypassAndEnforcesPinnedSslFactory() {
        // RFC 7526 192.88.99.0/24 blocked; adjacent ranges allowed
        assertFalse(DataNetSecurity.isPublicIpv4(byteArrayOf(192.toByte(), 88, 99, 1)))
        assertFalse(DataNetSecurity.isPublicIpv4(byteArrayOf(192.toByte(), 88, 99, 254.toByte())))
        assertFalse(DataNetSecurity.isPublicInternetAddress(InetAddress.getByAddress(byteArrayOf(192.toByte(), 88, 99, 1))))
        assertThrowsIo("RFC 7526 host") { DataNetSecurity.resolvePublicAddresses("192.88.99.1") }
        assertTrue(DataNetSecurity.isPublicIpv4(byteArrayOf(192.toByte(), 88, 98, 1)))
        assertTrue(DataNetSecurity.isPublicIpv4(byteArrayOf(192.toByte(), 88, 100, 1)))

        // Scoped IPv6 with public bytes MUST be rejected; unscoped accepted
        val cfRawV6 = byteArrayOf(0x26, 0x06, 0x47, 0x00, 0x47, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0x11, 0x11)
        val scopedV6 = Inet6Address.getByAddress("2606:4700:4700::1111", cfRawV6, 1)
        val unscopedV6 = Inet6Address.getByAddress("2606:4700:4700::1111", cfRawV6, 0)
        assertFalse("Scoped IPv6 must be rejected", DataNetSecurity.isPublicInternetAddress(scopedV6))
        assertTrue("Unscoped public IPv6 must be allowed", DataNetSecurity.isPublicInternetAddress(unscopedV6))

        // Control chars, CRLF, NUL, Unicode line separators, spaces, and IPv6 zone-IDs rejected
        val hostileUrls = listOf(
            "https://8.8.8.8/tile\r\nX-Injected: 1",
            "https://8.8.8.8/a\u0000b",
            "https://8.8.8.8/a\u2028b",
            "https://8.8.8.8/a\u2029b",
            "https://8.8.8.8/tile with space",
            "https://[2606:4700:4700::1111%1]/",
            "https://[2606:4700:4700::1111%251]/",
            "https://8.8.8.8:8443/tile",
            "https://user@8.8.8.8/tile"
        )
        for (u in hostileUrls) {
            assertThrowsIo("hostile URL $u") {
                DataNetSecurity.openVerifiedHttpsConnection(u, 1_000, 1_000, "UA", "*/*")
            }
        }
        assertThrowsIo("zone-id host") { DataNetSecurity.resolvePublicAddresses("2606:4700:4700::1111%1") }
        assertThrowsIo("control host") { DataNetSecurity.resolvePublicAddresses("8.8.8.8\r\n") }

        // Proxy.NO_PROXY verified under a throwing ProxySelector + Accept-Encoding header
        val prevSelector = ProxySelector.getDefault()
        try {
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI?): MutableList<Proxy> =
                    throw AssertionError("System ProxySelector must never be consulted")
                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
            })
            val conn = DataNetSecurity.openVerifiedHttpsConnection(
                urlStr = "https://8.8.8.8/tile",
                connectTimeoutMs = 1_500,
                readTimeoutMs = 2_000,
                userAgent = "DriveDeckOS/3.0",
                accept = "image/png",
                acceptEncoding = "identity"
            )
            assertEquals("identity", conn.getRequestProperty("Accept-Encoding"))
            assertTrue(conn.sslSocketFactory is DataNetSecurity.PublicOnlySslSocketFactory)
            conn.disconnect()
        } finally {
            ProxySelector.setDefault(prevSelector)
        }

        // PublicOnlySslSocketFactory overloads via mock delegate & mock rawSocketConnector
        val pubIp1 = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val pubIp2 = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
        val privIp = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val connectedTargets = CopyOnWriteArrayList<String>()
        val delegate = MockDelegateSslFactory { s, _, _ -> FakePeerSocket(s?.inetAddress ?: pubIp1) }
        val factory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = delegate,
            expectedHost = "tile.openstreetmap.org",
            pinnedAddresses = listOf(pubIp1, pubIp2),
            connectTimeoutMs = 2_500,
            rawSocketConnector = { addr, port, localAddr, localPort, timeout ->
                connectedTargets.add("${addr.hostAddress}:$port:${localAddr?.hostAddress}:$localPort:$timeout")
                FakePeerSocket(addr)
            }
        )

        // 0-arg createSocket() fails closed immediately (never returns a plain non-SSLSocket)
        assertThrowsIo("0-arg createSocket disabled") { factory.createSocket() }
        val emptyPinnedFactory = DataNetSecurity.PublicOnlySslSocketFactory(delegate, "tile.openstreetmap.org", listOf(privIp))
        assertThrowsIo("0-arg createSocket disabled on empty pinned") { emptyPinnedFactory.createSocket() }

        // createSocket(s, host, port, autoClose) enforces port 443, host match, public peer (closing s on failure)
        val badPortSock = FakePeerSocket(pubIp1)
        assertThrowsIo("wrap non-443") { factory.createSocket(badPortSock, "tile.openstreetmap.org", 8443, true) }
        assertTrue(badPortSock.closedFlag.get())

        val badHostSock = FakePeerSocket(pubIp1)
        assertThrowsIo("wrap host mismatch") { factory.createSocket(badHostSock, "evil.org", 443, true) }
        assertTrue(badHostSock.closedFlag.get())

        val privPeerSock = FakePeerSocket(privIp)
        assertThrowsIo("wrap private peer") { factory.createSocket(privPeerSock, "tile.openstreetmap.org", 443, true) }
        assertTrue(privPeerSock.closedFlag.get())

        // Valid other public CDN IP allowed for Android 9 OkHttp compat + case-insensitive host match
        val cdnSock = FakePeerSocket(pubIp2)
        val wrapped = factory.createSocket(cdnSock, "TILE.OPENSTREETMAP.ORG", 443, true)
        assertEquals(pubIp2, wrapped.inetAddress)

        // createSocket(host, port) & 4-arg connect strictly to pinned IP without 2nd DNS lookup
        assertThrowsIo("host non-443") { factory.createSocket("tile.openstreetmap.org", 80) }
        assertThrowsIo("host mismatch") { factory.createSocket("other.org", 443) }
        val s1 = factory.createSocket("TILE.OPENSTREETMAP.ORG", 443)
        assertEquals(pubIp1, s1.inetAddress)
        // PROTO-022: 2500ms budget split across 2 pinned IPs -> 1250ms per attempt
        assertEquals("8.8.8.8:443:null:0:1250", connectedTargets.last())

        val localBind = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        val s2 = factory.createSocket("tile.openstreetmap.org", 443, localBind, 12345)
        assertEquals(pubIp1, s2.inetAddress)
        assertEquals("8.8.8.8:443:0.0.0.0:12345:1250", connectedTargets.last())

        // Raw socket closed if delegate returns private peer
        val evilDelegate = MockDelegateSslFactory { _, _, _ -> FakePeerSocket(privIp) }
        val createdRaw = CopyOnWriteArrayList<FakePeerSocket>()
        val evilFactory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = evilDelegate,
            expectedHost = "tile.openstreetmap.org",
            pinnedAddresses = listOf(pubIp1),
            rawSocketConnector = { addr, _, _, _, _ -> FakePeerSocket(addr).also { createdRaw.add(it) } }
        )
        assertThrowsIo("delegate returns private peer") { evilFactory.createSocket("tile.openstreetmap.org", 443) }
        assertTrue(createdRaw.single().closedFlag.get())

        // InetAddress overloads enforce port 443 & public IP
        assertThrowsIo("addr non-443") { factory.createSocket(pubIp1, 8443) }
        assertThrowsIo("addr private") { factory.createSocket(privIp, 443) }
        assertThrowsIo("addr4 non-443") { factory.createSocket(pubIp1, 8443, localBind, 0) }
        assertThrowsIo("addr4 private") { factory.createSocket(privIp, 443, localBind, 0) }
        assertEquals(pubIp1, factory.createSocket(pubIp1, 443).inetAddress)

        // IPv6 compressed vs JDK-expanded hostString canonical matching
        val v6Factory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = MockDelegateSslFactory { s, _, _ -> FakePeerSocket(s?.inetAddress ?: unscopedV6) },
            expectedHost = "[2606:4700:4700::1111]",
            pinnedAddresses = listOf(unscopedV6),
            connectTimeoutMs = 1_500,
            rawSocketConnector = { addr, _, _, _, _ -> FakePeerSocket(addr) }
        )
        val expandedV6Host = "2606:4700:4700:0:0:0:0:1111"
        assertEquals(unscopedV6, v6Factory.createSocket(expandedV6Host, 443).inetAddress)
        assertEquals(unscopedV6, v6Factory.createSocket(FakePeerSocket(unscopedV6), expandedV6Host, 443, true).inetAddress)
        assertThrowsIo("expanded IPv6 zone-ID rejected") {
            v6Factory.createSocket("2606:4700:4700:0:0:0:0:1111%1", 443)
        }
    }

    // -------------------------------------------------------------------------
    // T-2 (DAT2-2): Non-Recursive JSON Depth (33..64) & Duplicate-Key Guard Across All 4 Decoders
    // -------------------------------------------------------------------------

    @Test
    fun t2_dataJsonSecurity_rejectsDeepNestingBelow512AndDuplicateEscapedKeysAcrossAllFourDecoders() {
        fun nestedObject(depth: Int): String = "{\"a\":".repeat(depth - 1) + "{}" + "}".repeat(depth - 1)

        // Exact depth boundary: 32 accepted, 33 and 64 rejected (both well below org.json's 512 limit!)
        assertTrue(DataJsonSecurity.isSafeJsonObject(nestedObject(32)))
        assertFalse(DataJsonSecurity.isSafeJsonObject(nestedObject(33)))
        assertFalse(DataJsonSecurity.isSafeJsonObject(nestedObject(64)))
        assertFalse(DataJsonSecurity.isSafeJsonObject("[1,2,3]"))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{}{}"))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{} trailing"))

        // Duplicate keys: top-level, nested, and \uXXXX-escaped duplicates rejected; sibling objects allowed
        assertFalse(DataJsonSecurity.isSafeJsonObject("""{"a":1,"a":2}"""))
        assertFalse(DataJsonSecurity.isSafeJsonObject("""{"x":{"k":1,"k":2}}"""))
        assertFalse(DataJsonSecurity.isSafeJsonObject("""{"a":1,"\u0061":2}"""))
        assertTrue(DataJsonSecurity.isSafeJsonObject("""{"x":{"k":1},"y":{"k":2},"arr":[{"k":1},{"k":2}]}"""))

        val deepNest = nestedObject(35)
        // 1. SettingsBackupCodec.decode
        assertNull(SettingsBackupCodec.decode("""{"schemaVersion":3,"extra":$deepNest}"""))
        assertNull(SettingsBackupCodec.decode("""{"schemaVersion":3,"skin":"NIGHT_COCKPIT","skin":"AMBIENT_HORIZON"}"""))
        assertNull(SettingsBackupCodec.decode("""{"schemaVersion":3,"\u0073chemaVersion":1}"""))

        // 2. WeatherRepository.parseOpenMeteoJson
        val validWeather = validOpenMeteoJson()
        assertNotNull(WeatherRepository.parseOpenMeteoJson(validWeather, 1_000L))
        assertNull(WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":10},"extra":$deepNest}""", 1_000L))
        assertNull(WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":10,"\u0074emperature_2m":20}}""", 1_000L))

        // 3. RouteRepository.parseOsrmRouteJson
        val samplePoly = "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
        val validOsrm = """{"code":"Ok","routes":[{"geometry":"$samplePoly","distance":1000,"duration":60}]}"""
        assertNotNull(RouteRepository.parseOsrmRouteJson(validOsrm))
        assertNull(RouteRepository.parseOsrmRouteJson("""{"code":"Ok","routes":[{"geometry":"$samplePoly","distance":1000,"duration":60}],"x":$deepNest}"""))
        assertNull(RouteRepository.parseOsrmRouteJson("""{"code":"Ok","\u0063ode":"Ok","routes":[{"geometry":"$samplePoly","distance":1000,"duration":60}]}"""))

        // 4. RouteRepository.decodeRouteJson
        val validRoute = """{"schemaVersion":1,"label":"Test","destLat":55.35,"destLon":86.08,"polyline":"$samplePoly","totalDistMeters":1000,"remainingDistMeters":1000,"etaSeconds":60,"remainingEtaSeconds":60}"""
        assertNotNull(RouteRepository.decodeRouteJson(validRoute))
        assertNull(RouteRepository.decodeRouteJson(validRoute.dropLast(1) + ""","x":$deepNest}"""))
        assertNull(RouteRepository.decodeRouteJson(validRoute.dropLast(1) + ""","\u006cabel":"Evil"}"""))
    }

    // -------------------------------------------------------------------------
    // T-3 (DAT2-3): 100-Byte SQLite3 Header Validator & Sidecar Symlink Guard
    // -------------------------------------------------------------------------

    @Test
    fun t3_mbtilesReader_headerValidatorAcceptsBundledSiberiaAndRejectsWalCorruptTruncatedAndSymlinkSidecars() {
        val tempDir = Files.createTempDirectory("lacetti-sqlite-hdr").toFile()
        try {
            // Real bundled siberia_base.mbtiles must pass both rejectWal=true and rejectWal=false
            val bundled = File("src/main/assets/map/siberia_base.mbtiles").takeIf { it.isFile }
                ?: File("app/src/main/assets/map/siberia_base.mbtiles")
            assertTrue("Bundled siberia_base.mbtiles must exist", bundled.isFile)
            assertTrue(MbtilesReader.hasValidSafeSqliteHeader(bundled, rejectWal = true))
            assertTrue(MbtilesReader.hasValidSafeSqliteHeader(bundled, rejectWal = false))

            // Valid synthetic legacy headers across allowed page sizes (512, 4096, 32768, 1=65536)
            for (ps in listOf(512, 4096, 32768, 1)) {
                val f = File(tempDir, "valid_$ps.mbtiles").apply { writeBytes(buildSqliteHeader(pageSize = ps)) }
                assertTrue("Valid pageSize=$ps", MbtilesReader.hasValidSafeSqliteHeader(f, rejectWal = true))
            }

            // WAL headers rejected when rejectWal=true, accepted when rejectWal=false
            for ((w, r) in listOf(2 to 1, 1 to 2, 2 to 2)) {
                val f = File(tempDir, "wal_${w}_${r}.mbtiles").apply {
                    writeBytes(buildSqliteHeader(writeVer = w, readVer = r))
                }
                assertFalse("WAL ($w,$r) must be rejected externally", MbtilesReader.hasValidSafeSqliteHeader(f, rejectWal = true))
                assertTrue("WAL ($w,$r) allowed internally", MbtilesReader.hasValidSafeSqliteHeader(f, rejectWal = false))
            }

            // Invalid format versions, magic, page sizes, truncated <100B, directory
            val badVer = File(tempDir, "badver.mbtiles").apply { writeBytes(buildSqliteHeader(writeVer = 3, readVer = 1)) }
            assertFalse(MbtilesReader.hasValidSafeSqliteHeader(badVer, rejectWal = false))
            val badMagic = File(tempDir, "badmagic.mbtiles").apply {
                writeBytes(buildSqliteHeader(magic = "NOT_SQLITE_3____".toByteArray(Charsets.US_ASCII)))
            }
            assertFalse(MbtilesReader.hasValidSafeSqliteHeader(badMagic, rejectWal = true))
            for (badPs in listOf(0, 256, 1000, 4097, 65535)) {
                val f = File(tempDir, "badps_$badPs.mbtiles").apply { writeBytes(buildSqliteHeader(pageSize = badPs)) }
                assertFalse("Bad pageSize=$badPs", MbtilesReader.hasValidSafeSqliteHeader(f, rejectWal = true))
            }
            val trunc99 = File(tempDir, "trunc99.mbtiles").apply { writeBytes(buildSqliteHeader(totalSize = 99)) }
            assertFalse(MbtilesReader.hasValidSafeSqliteHeader(trunc99, rejectWal = true))
            assertFalse(MbtilesReader.hasValidSafeSqliteHeader(tempDir, rejectWal = true))

            // Symlinked -wal/-shm/-journal sidecars rejected when rejectWal=true
            val targetOutside = File(tempDir, "outside.bin").apply { writeText("secret") }
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                val db = File(tempDir, "sidecar_$suffix.mbtiles").apply { writeBytes(buildSqliteHeader()) }
                val sidecar = File(tempDir, "${db.name}$suffix")
                val linked = runCatching { Files.createSymbolicLink(sidecar.toPath(), targetOutside.toPath()); true }.getOrDefault(false)
                if (linked) {
                    assertFalse("Symlinked $suffix must fail", MbtilesReader.hasValidSafeSqliteHeader(db, rejectWal = true))
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // T-4 (DAT2-4): AppCatalogRepository Epoch Preemption, Trim Retry, close(), CancellationException, Cap
    // -------------------------------------------------------------------------

    @Test
    fun t4_appCatalog_epochPreemptionTrimRecoveryCloseBarrierCancellationAndMissingCap() {
        val tempDir = Files.createTempDirectory("lacetti-appcat-p2").toFile()
        try {
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val preemptCalls = AtomicInteger(0)
            val trimStarted = CountDownLatch(1)
            val releaseTrim = CountDownLatch(1)

            AppCatalogRepository(
                context = FakeAppContext(tempDir),
                appListLoader = { listOf(AppCatalogEntryRaw("com.ok.app") { "OK" }) },
                iconLoader = { pkg ->
                    when (pkg) {
                        "com.race.preempt" -> {
                            val n = preemptCalls.incrementAndGet()
                            if (n == 1) {
                                firstStarted.countDown()
                                releaseFirst.await(5, TimeUnit.SECONDS)
                            }
                            LoadedIconResult(FakeImageBitmap(), 16_384)
                        }
                        "com.trim.retry" -> {
                            trimStarted.countDown()
                            releaseTrim.await(5, TimeUnit.SECONDS)
                            LoadedIconResult(FakeImageBitmap(), 16_384)
                        }
                        "com.cancel.me" -> throw CancellationException("cancelled-icon")
                        else -> if (pkg.startsWith("com.missing.")) {
                            throw PackageManager.NameNotFoundException(pkg)
                        } else {
                            LoadedIconResult(FakeImageBitmap(), 16_384)
                        }
                    }
                }
            ).use { repo ->
                // 1. Epoch-preemption: getIcon starts at epoch 0, preloadIcons preempts at epoch 1
                assertNull(repo.getIcon("com.race.preempt"))
                assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
                val revBeforePreempt = repo.iconRevision.value
                repo.preloadIcons(listOf("com.race.preempt"))
                runBlocking { withTimeout(5_000L) { repo.iconRevision.first { it > revBeforePreempt } } }
                assertTrue("Preempting preloadIcons must cache pinned icon", repo.isPinnedIconCached("com.race.preempt"))
                releaseFirst.countDown()
                awaitAppCatalogIdle(repo)
                assertTrue(repo.isPinnedIconCached("com.race.preempt"))

                // 2. Idempotent updatePinnedSet(same) does NOT advance epoch or break cache
                repo.updatePinnedSet(listOf("com.race.preempt"))
                assertTrue(repo.isPinnedIconCached("com.race.preempt"))

                // 3. Foreground onTrimMemory mid-getIcon refuses stale cache insert AND bumps iconRevision
                assertNull(repo.getIcon("com.trim.retry"))
                assertTrue(trimStarted.await(5, TimeUnit.SECONDS))
                val revBeforeTrim = repo.iconRevision.value
                repo.onTrimMemory()
                releaseTrim.countDown()
                awaitAppCatalogIdle(repo)
                assertTrue("Stale epoch after onTrimMemory must bump iconRevision for UI retry", repo.iconRevision.value > revBeforeTrim)
                assertFalse("Stale decode must not insert into LRU", repo.isLruIconCached("com.trim.retry"))

                // 4. CancellationException propagates out of decodeAndCacheIconSync
                var caughtCancel = false
                try {
                    repo.decodeAndCacheIconSync("com.cancel.me")
                } catch (_: CancellationException) {
                    caughtCancel = true
                }
                assertTrue("CancellationException must propagate", caughtCancel)

                // 5. iconMissing bounded at MAX_ICON_MISSING_ENTRIES (256)
                for (i in 0 until 320) {
                    repo.decodeAndCacheIconSync("com.missing.app$i")
                }
                assertTrue(
                    "iconMissing must stay <= ${AppCatalogRepository.MAX_ICON_MISSING_ENTRIES}",
                    repo.iconMissingCount() <= AppCatalogRepository.MAX_ICON_MISSING_ENTRIES
                )
            }

            // 6. close() evicts caches and blocks racing reloadApps/getIcon commits
            val reloadEntered = CountDownLatch(1)
            val releaseReload = CountDownLatch(1)
            val iconEntered = CountDownLatch(1)
            val releaseIcon = CountDownLatch(1)
            val closingRepo = AppCatalogRepository(
                context = FakeAppContext(tempDir),
                appListLoader = {
                    reloadEntered.countDown()
                    releaseReload.await(5, TimeUnit.SECONDS)
                    listOf(AppCatalogEntryRaw("com.late.app") { "Late" })
                },
                iconLoader = { pkg ->
                    if (pkg == "com.late.icon") {
                        iconEntered.countDown()
                        releaseIcon.await(5, TimeUnit.SECONDS)
                    }
                    LoadedIconResult(FakeImageBitmap(), 16_384)
                }
            )
            closingRepo.preloadIcons(listOf("com.warm.pinned"))
            awaitAppCatalogIdle(closingRepo)
            assertTrue(closingRepo.isPinnedIconCached("com.warm.pinned"))
            closingRepo.reloadApps()
            closingRepo.getIcon("com.late.icon")
            assertTrue(reloadEntered.await(5, TimeUnit.SECONDS))
            assertTrue(iconEntered.await(5, TimeUnit.SECONDS))

            closingRepo.close()
            assertFalse("close() must evict pinned cache", closingRepo.isPinnedIconCached("com.warm.pinned"))
            releaseReload.countDown()
            releaseIcon.countDown()
            awaitAppCatalogIdle(closingRepo)
            assertTrue("Closed repo must not commit racing reloadApps", closingRepo.apps.value.isEmpty())
            assertFalse(closingRepo.loadedOnce.value)
            assertFalse("Closed repo must not cache racing getIcon", closingRepo.isLruIconCached("com.late.icon"))
            assertNull(closingRepo.getIcon("com.after.close"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // T-5 (DAT2-5): MbtilesStorage.close() Non-Resurrection & TilePaletteGate 6-Thread Stress
    // -------------------------------------------------------------------------

    @Test
    fun t5_mbtilesStorageCloseNonResurrectionAndTilePaletteGateSixThreadContention() {
        val tempDir = Files.createTempDirectory("lacetti-mbtiles-close").toFile()
        try {
            val mapDir = File(tempDir, "map").apply { mkdirs() }
            File(mapDir, "siberia_base_v3.mbtiles").writeBytes(ByteArray(120_000))
            File(mapDir, "siberia_base_v3.stamp").writeText("v3:-1")

            val storage = MbtilesStorage(FakeAppContext(tempDir))
            storage.close()
            storage.mountEmbedded(forceReprobe = true)
            storage.probeExternal(forceReprobe = true)
            assertFalse("Closed MbtilesStorage must never resurrect embeddedReader", storage.isEmbeddedAvailable)
            assertFalse("Closed MbtilesStorage must never resurrect externalReader", storage.isExternalAvailable)
            assertEquals(0, storage.getEmbeddedTileCount())
            assertNull(storage.getEmbeddedTile(10, 1, 1))
            assertNull(storage.getExternalTile(10, 1, 1))
        } finally {
            tempDir.deleteRecursively()
        }

        // TilePaletteGate.closeAndRun under 6-thread contention
        val gate = TilePaletteGate(initialNight = true)
        val closeExecCount = AtomicInteger(0)
        val closedObserved = AtomicBoolean(false)
        val postCloseMutation = AtomicBoolean(false)
        val startLatch = CountDownLatch(1)
        val midLoopLatch = CountDownLatch(6)
        val doneLatch = CountDownLatch(6)
        val pool = Executors.newFixedThreadPool(6)
        try {
            for (t in 0 until 6) {
                pool.submit {
                    try {
                        startLatch.await(5, TimeUnit.SECONDS)
                        for (i in 0 until 200) {
                            if (i == 10) midLoopLatch.countDown()
                            val token = gate.snapshotPacked()
                            val gen = TilePaletteGate.unpackGeneration(token)
                            if (t % 2 == 0) {
                                gate.flipIfChanged(i % 2 == 0) {
                                    if (closedObserved.get()) postCloseMutation.set(true)
                                }
                            } else {
                                gate.commitIfCurrent(gen) {
                                    if (closedObserved.get()) postCloseMutation.set(true)
                                }
                            }
                        }
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            assertTrue(midLoopLatch.await(5, TimeUnit.SECONDS))
            gate.closeAndRun {
                closeExecCount.incrementAndGet()
                closedObserved.set(true)
            }
            gate.closeAndRun { closeExecCount.incrementAndGet() } // idempotent
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
            assertEquals(1, closeExecCount.get())
            assertFalse("No flip/commit may run after closeAndRun", postCloseMutation.get())
            assertFalse(gate.flipIfChanged(false) { postCloseMutation.set(true) })
            assertFalse(gate.commitIfCurrent(gate.generation()) { postCloseMutation.set(true) })
            assertFalse(gate.isCurrent(gate.generation()))
        } finally {
            pool.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // T-6 (DAT2-6): TileMissGuard Storage-Rescan vs In-Flight Network Cooldown Race + 5-Thread Stress
    // -------------------------------------------------------------------------

    @Test
    fun t6_tileMissGuard_blocksPreRescanCooldownPoisoningUnderFiveThreadStress() {
        val guard = TileMissGuard()
        val key = TileRepository.packTileKey(12, 3000, 1250)
        val gen0 = guard.currentStorageGeneration()
        val ep0 = guard.currentReconnectEpoch()

        // Rescan advances storageGeneration (reconnectEpoch unchanged!)
        guard.onStorageEpochAdvanced()
        assertFalse(
            "Pre-rescan network worker must not poison post-rescan cooldown",
            guard.recordCooldownIfCurrent(key, 50_000L, ep0, 5_000L, storageGenAtStart = gen0)
        )
        assertFalse(guard.isInCooldown(key, 5_000L))

        // Current storageGeneration succeeds
        val gen1 = guard.currentStorageGeneration()
        assertTrue(guard.recordCooldownIfCurrent(key, 50_000L, ep0, 5_000L, storageGenAtStart = gen1))
        assertTrue(guard.isInCooldown(key, 5_000L))

        // 5-thread stress: 4 workers vs 1 rescan thread; final rescan wipes all earlier generations
        val stressGuard = TileMissGuard()
        val start = CountDownLatch(1)
        val workersDone = CountDownLatch(4)
        val rescanDone = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(5)
        try {
            for (w in 0 until 4) {
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        for (i in 0 until 250) {
                            val g = stressGuard.currentStorageGeneration()
                            val e = stressGuard.currentReconnectEpoch()
                            val k = TileRepository.packTileKey(10, w, i)
                            stressGuard.recordCooldownIfCurrent(k, 1_000_000L, e, 1_000L, storageGenAtStart = g)
                        }
                    } finally {
                        workersDone.countDown()
                    }
                }
            }
            pool.submit {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(25) {
                        stressGuard.onStorageEpochAdvanced()
                        Thread.yield()
                    }
                } finally {
                    rescanDone.countDown()
                }
            }
            start.countDown()
            assertTrue(workersDone.await(10, TimeUnit.SECONDS))
            assertTrue(rescanDone.await(10, TimeUnit.SECONDS))

            // After a final rescan, stale workers with old gen can never poison any key
            val staleGen = stressGuard.currentStorageGeneration()
            stressGuard.onStorageEpochAdvanced()
            for (i in 0 until 50) {
                val k = TileRepository.packTileKey(11, 1, i)
                assertFalse(stressGuard.recordCooldownIfCurrent(k, 1_000_000L, 0L, 1_000L, storageGenAtStart = staleGen))
                assertFalse(stressGuard.isInCooldown(k, 1_000L))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // T-7 (DAT2-7): OsmTileBackoffGate Stale Pre-Reconnect Client Error vs Fresh Escalation
    // -------------------------------------------------------------------------

    @Test
    fun t7_osmTileBackoffGate_ignoresStalePreReconnectClientErrorsAndEscalatesFreshErrors() {
        val gate = OsmTileBackoffGate()
        gate.setInitialOnline(true)
        val connEp0 = gate.currentConnectivityEpoch()

        // Car loses signal in tunnel, then reconnects on exit
        gate.onNetworkLost(stillOnline = false)
        assertTrue(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 10_000L))
        val connEp1 = gate.currentConnectivityEpoch()
        assertTrue(connEp1 > connEp0)

        // Stale pre-reconnect socket timeout must be ignored (no 15s blackout!)
        assertEquals(0L, gate.recordClientError(10_500L, startConnectivityEpoch = connEp0))
        assertFalse(gate.isBackedOff(10_500L))

        // Fresh errors on connEp1 escalate 15s -> 30s -> 60s
        assertEquals(15_000L, gate.recordClientError(20_000L, startConnectivityEpoch = connEp1))
        assertTrue(gate.isBackedOff(34_999L))
        assertEquals(30_000L, gate.recordClientError(35_000L, startConnectivityEpoch = connEp1))
        assertEquals(60_000L, gate.recordClientError(65_000L, startConnectivityEpoch = connEp1))

        // clearAllBackoffs advances connectivityEpoch so connEp1 becomes stale too
        gate.clearAllBackoffs()
        assertEquals(0L, gate.recordClientError(70_000L, startConnectivityEpoch = connEp1))
        assertFalse(gate.isBackedOff(70_000L))
    }

    // -------------------------------------------------------------------------
    // T-8 (DAT2-8): Slowloris Trickle InputStream Aborts readBounded & drainQuietly on Deadline
    // -------------------------------------------------------------------------

    @Test
    fun t8_dataNetSecurity_slowlorisTrickleAbortsReadBoundedAndDrainQuietlyOnMonotonicDeadline() {
        val clock = AtomicLong(1_000L)
        val readCalls = AtomicInteger(0)
        val closedFlag = AtomicBoolean(false)
        val trickleRead = object : InputStream() {
            override fun read(): Int = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                readCalls.incrementAndGet()
                clock.addAndGet(1_200L)
                b[off] = 0x41
                return 1
            }
            override fun close() { closedFlag.set(true) }
        }
        val res = DataNetSecurity.readBounded(
            input = trickleRead,
            maxBytes = 65_536,
            maxDurationMs = 5_000L,
            nowMonoMs = { clock.get() }
        )
        assertNull("Slowloris trickle must abort with null before maxBytes", res)
        assertTrue("Stream must be closed on deadline abort", closedFlag.get())
        assertTrue("Must stop near deadline (<= 6 reads), got ${readCalls.get()}", readCalls.get() <= 6)

        // drainQuietly also aborts on deadline
        val drainClock = AtomicLong(10_000L)
        val drainCalls = AtomicInteger(0)
        val drainClosed = AtomicBoolean(false)
        val trickleDrain = object : InputStream() {
            override fun read(): Int = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                drainCalls.incrementAndGet()
                drainClock.addAndGet(800L)
                b[off] = 0x42
                return 1
            }
            override fun close() { drainClosed.set(true) }
        }
        DataNetSecurity.drainQuietly(
            stream = trickleDrain,
            maxBytes = 8_192,
            maxDurationMs = 1_500L,
            nowMonoMs = { drainClock.get() }
        )
        assertTrue(drainClosed.get())
        assertTrue("drainQuietly must abort on deadline (<= 3 reads), got ${drainCalls.get()}", drainCalls.get() <= 3)

        // Normal fast stream succeeds cleanly
        val fastBytes = "hello-drivedeck".toByteArray()
        assertArrayEquals(
            fastBytes,
            DataNetSecurity.readBounded(ByteArrayInputStream(fastBytes), 1024, 5_000L) { 0L }
        )
    }

    // -------------------------------------------------------------------------
    // T-9 (DAT2-9): 32/64-Bit Modulo-Wrap Overflow, Float/String schemaVersion, -0.0 & Hue Canonicalization
    // -------------------------------------------------------------------------

    @Test
    fun t9_jsonSaturatingNumericBoundsExactSchemaVersionAndNegativeZeroCanonicalization() {
        // Modulo-wrap attacks in SettingsBackupCodec.decode
        val wrapJson = """
            {
              "schemaVersion": 3,
              "radioPresetsTenths": [4294968319],
              "autoBrightness": { "enabled": true, "dayPercent": 4294967346, "nightPercent": -4294967246 },
              "maintenance": {
                "odometerBaseKm": -0.0,
                "serviceIntervalKm": 4294972296,
                "serviceStartOdoKm": -0.0,
                "osagoExpiryEpochDay": 18446744073709572116,
                "totalGpsDistanceKm": -0.0,
                "totalEngineSeconds": 18446744073709552616
              }
            }
        """.trimIndent()
        val snap = SettingsBackupCodec.decode(wrapJson)!!
        assertEquals("2^32+5000 must saturate to MAX_INTERVAL_KM", MaintenanceConfig.MAX_INTERVAL_KM, snap.maintenanceConfig.serviceIntervalKm)
        assertEquals("2^32+1023 preset must NOT wrap to 1023", FmRadioPresets.DEFAULTS, snap.radioPresetsTenths)
        assertEquals("2^64+20500 OSAGO must NOT wrap to valid epoch day", 0L, snap.maintenanceConfig.osagoExpiryEpochDay)
        assertEquals("2^64+1000 engine sec must saturate to MAX", MaintenanceConfig.MAX_ENGINE_SECONDS, snap.totalEngineSeconds)
        assertEquals(100, snap.autoBrightness.dayPercent)
        assertEquals(10, snap.autoBrightness.nightPercent)
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(snap.totalGpsDistanceKm))
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(snap.maintenanceConfig.odometerBaseKm))
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(snap.maintenanceConfig.serviceStartOdoKm))

        // Float / string / overflow schemaVersion rejected in SettingsBackupCodec & RouteRepository
        for (badVer in listOf("3.99", "3.0", "\"3\"", "1.5", "4294967299", "18446744073709551619")) {
            assertNull("Backup schemaVersion=$badVer must be rejected", SettingsBackupCodec.decode("""{"schemaVersion":$badVer}"""))
        }
        val poly = "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
        for (badVer in listOf("1.0", "1.9", "\"1\"", "4294967297")) {
            assertNull(
                "Route schemaVersion=$badVer must be rejected",
                RouteRepository.decodeRouteJson("""{"schemaVersion":$badVer,"destLat":55.35,"destLon":86.08,"polyline":"$poly"}""")
            )
        }

        // RouteRepository.decodeRouteJson: -0.0 canonicalized & Int/Long wrap saturated
        val routeJson = """
            {
              "schemaVersion": 1,
              "label": "Zero",
              "destLat": 55.35,
              "destLon": 86.08,
              "polyline": "$poly",
              "totalDistMeters": 1000.0,
              "remainingDistMeters": -0.0,
              "etaSeconds": 120,
              "remainingEtaSeconds": 0,
              "progressSegmentIndex": 4294967296,
              "updatedAtMs": 18446744073709551617
            }
        """.trimIndent()
        val decodedRoute = RouteRepository.decodeRouteJson(routeJson)!!
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(decodedRoute.remainingDistMeters))
        assertEquals(1, decodedRoute.progressSegmentIndex) // saturated to maxSeg (3 pts - 2 = 1), NOT wrapped to 0
        assertEquals(Long.MAX_VALUE, decodedRoute.updatedAtMs) // saturated, NOT wrapped to 1

        // PrefsStore: -0.0 telemetry canonicalized & -0.0f / 360f hue normalized to +0.0f
        val tempDir = Files.createTempDirectory("lacetti-negzero").toFile()
        try {
            val prefs = InMemoryPrefs()
            prefs.edit()
                .putFloat("accent_hue", 360f)
                .putFloat("text_hue", -0.0f)
                .putLong("total_gps_km", java.lang.Double.doubleToRawLongBits(-0.0))
                .commit()
            val store = PrefsStore(FakeAppContext(tempDir, prefs))
            assertEquals(0, java.lang.Float.floatToRawIntBits(store.state.value.accentHue))
            assertEquals(0, java.lang.Float.floatToRawIntBits(store.state.value.textHue))
            assertEquals(0L, java.lang.Double.doubleToRawLongBits(store.background.totalGpsDistanceKm))

            store.updatePrefs { it.copy(accentHue = 360f, textHue = -0.0f) }
            assertEquals(0, java.lang.Float.floatToRawIntBits(store.state.value.accentHue))
            assertEquals(0, java.lang.Float.floatToRawIntBits(store.state.value.textHue))

            store.recordTelemetrySnapshot(lat = -0.0, lon = -0.0, gpsDistanceKm = -0.0)
            assertEquals(0L, java.lang.Double.doubleToRawLongBits(store.background.lastLat))
            assertEquals(0L, java.lang.Double.doubleToRawLongBits(store.background.lastLon))
            assertEquals(0L, java.lang.Double.doubleToRawLongBits(store.background.totalGpsDistanceKm))

            // SettingsBackupCodec.encode also canonicalizes -0.0
            val encodedNegZero = SettingsBackupCodec.encode(
                SettingsBackupCodec.decode("""{"schemaVersion":3}""")!!.copy(totalGpsDistanceKm = -0.0)
            )
            val redecoded = SettingsBackupCodec.decode(encodedNegZero)!!
            assertEquals(0L, java.lang.Double.doubleToRawLongBits(redecoded.totalGpsDistanceKm))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // T-10 (DAT2-10): .tmp Dir Survival, 4-Thread PrefsStore.runBackup Stress, Dangling Symlink Fail-Closed
    // -------------------------------------------------------------------------

    @Test
    fun t10_tmpDirSurvivalConcurrentBackupStressAndDanglingSymlinkImportFailClosed() {
        val tempDir = Files.createTempDirectory("lacetti-backup-p2").toFile()
        try {
            // 1. Pre-existing backup.json.tmp dir, squatted backup.json.1.tmp, AND backup.json.bak dir survive writeAtomic
            val backupFile = File(tempDir, "backup.json")
            val backupTmpDir = File(tempDir, "backup.json.tmp").apply { mkdirs() }
            val squattedTmp = File(tempDir, "backup.json.1.tmp").apply { writeText("squat") }
            val backupBakDir = File(tempDir, "backup.json.bak").apply { mkdirs() }
            val snap = SettingsBackupCodec.decode("""{"schemaVersion":3,"vehicleName":"Lacetti"}""")!!
            assertTrue(SettingsBackupCodec.writeAtomic(backupFile, snap))
            assertTrue("Directory at backup.json.tmp must survive", backupTmpDir.isDirectory)
            assertTrue("Squatted backup.json.1.tmp must remain untouched", squattedTmp.isFile && squattedTmp.readText() == "squat")
            assertTrue("Directory at backup.json.bak must survive atomic rename", backupBakDir.isDirectory)
            assertEquals("Lacetti", SettingsBackupCodec.readBounded(backupFile)?.vehicleName)

            // 2. Pre-existing active_route.json.tmp dir & active_route.json.1.tmp survive RouteRepository persistence
            val routeDir = Files.createTempDirectory("lacetti-route-tmpdir").toFile()
            val routeRootJob = SupervisorJob()
            val scope = CoroutineScope(routeRootJob + Dispatchers.IO)
            try {
                val routeTmpDir = File(routeDir, "active_route.json.tmp").apply { mkdirs() }
                val routeSquatTmp = File(routeDir, "active_route.json.1.tmp").apply { writeText("stale") }
                val coords = doubleArrayOf(55.355, 86.080, 55.355, 86.096)
                val repo = RouteRepository(
                    filesDir = routeDir,
                    scope = scope,
                    nowMonoMs = { 10_000L },
                    nowEpochMs = { 1_700_000_000_000L },
                    osrmFetcher = { _, _, _, _ -> OsrmRouteParsed(coords, 1_000.0, 90) }
                )
                assertTrue(repo.ingestSharedTarget("https://yandex.ru/maps/?pt=86.096,55.355", 55.355, 86.080))
                awaitScopeIdle(routeRootJob)
                assertTrue(repo.activeRoute.value is ActiveRouteState.Active && File(routeDir, "active_route.json").isFile)
                assertTrue("Directory at active_route.json.tmp must survive", routeTmpDir.isDirectory)
                assertTrue("Pre-existing active_route.json.1.tmp must survive", routeSquatTmp.isFile && routeSquatTmp.readText() == "stale")
                repo.close()
            } finally {
                scope.cancel()
                routeDir.deleteRecursively()
            }

            // 3. 4-thread concurrent PrefsStore.runBackup(EXPORT/IMPORT) + updatePrefs + recordTelemetrySnapshot stress
            val stressDir = File(tempDir, "stress").apply { mkdirs() }
            val store = PrefsStore(FakeAppContext(stressDir))
            assertTrue(store.runBackup(BackupOp.EXPORT) is BackupOutcome.Exported)

            val failures = CopyOnWriteArrayList<String>()
            val start = CountDownLatch(1)
            val done = CountDownLatch(4)
            val pool = Executors.newFixedThreadPool(4)
            try {
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(60) {
                            val res = store.runBackup(BackupOp.EXPORT)
                            if (res !is BackupOutcome.Exported) failures.add("EXPORT:$res")
                        }
                    } finally { done.countDown() }
                }
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(60) {
                            val res = store.runBackup(BackupOp.IMPORT)
                            if (res !is BackupOutcome.Imported) failures.add("IMPORT:$res")
                        }
                    } finally { done.countDown() }
                }
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(60) { i -> store.updatePrefs { it.copy(vehicleName = "Car $i") } }
                    } finally { done.countDown() }
                }
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(60) { i -> store.recordTelemetrySnapshot(gpsDistanceKm = i.toDouble(), engineSeconds = i * 10L) }
                    } finally { done.countDown() }
                }
                start.countDown()
                assertTrue(done.await(15, TimeUnit.SECONDS))
                assertTrue("Zero backup failures expected under contention, got $failures", failures.isEmpty())
            } finally {
                pool.shutdownNow()
            }

            // 4. Dangling symlink at backup.json fails closed as corrupt (never skipped as missing)
            val symDir = File(tempDir, "dangling").apply { mkdirs() }
            val danglingLink = File(symDir, "backup.json")
            val missingTarget = File(tempDir, "does_not_exist_target.json")
            val linked = runCatching { Files.createSymbolicLink(danglingLink.toPath(), missingTarget.toPath()); true }.getOrDefault(false)
            if (linked) {
                assertTrue(Files.exists(danglingLink.toPath(), LinkOption.NOFOLLOW_LINKS))
                val symStore = PrefsStore(FakeAppContext(symDir))
                val res = symStore.runBackup(BackupOp.IMPORT)
                assertTrue("Dangling symlink must fail closed, got $res", res is BackupOutcome.Failed && "Повреждён" in res.reasonRu)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // T-11 (DAT2-11): Instance-Level WeatherRepository Concurrency, Backoff, Displacement & close() Barrier
    // -------------------------------------------------------------------------

    @Test
    fun t11_weatherRepository_singleFlightBackoffOfflineDisplacementRollbackCancelAndCloseBarrier() {
        val tempDir = Files.createTempDirectory("lacetti-weather-p2").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val store = PrefsStore(FakeAppContext(tempDir))
            val wall = AtomicLong(1_700_000_000_000L)
            val mono = AtomicLong(10_000L)
            val online = AtomicBoolean(true)
            val fetchCount = AtomicInteger(0)
            val fetchEntered = CountDownLatch(1)
            val releaseFetch = CountDownLatch(1)
            var nextResponse: () -> String? = {
                fetchEntered.countDown()
                releaseFetch.await(5, TimeUnit.SECONDS)
                validOpenMeteoJson(tempC = -8.0, wmo = 71)
            }

            val repo = WeatherRepository(
                context = null,
                prefsStore = store,
                scope = scope,
                nowWallMs = { wall.get() },
                nowMonoMs = { mono.get() },
                isOnlineOverride = { online.get() },
                bodyFetcher = { _ ->
                    fetchCount.incrementAndGet()
                    nextResponse()
                }
            )

            // 1. Single-flight dedup across 4 concurrent refreshIfStale calls
            repeat(4) { repo.refreshIfStale(55.35, 86.08, force = true) }
            assertTrue(fetchEntered.await(5, TimeUnit.SECONDS))
            releaseFetch.countDown()
            awaitScopeIdle(rootJob)
            assertEquals(-8, repo.weather.value?.tempC)
            assertEquals("Single-flight must invoke fetcher once", 1, fetchCount.get())
            assertEquals(-8, store.background.cachedWeather?.tempC)

            // 2. 5 km displacement triggers refresh once min 1m interval elapsed
            mono.addAndGet(61_000L)
            nextResponse = { validOpenMeteoJson(tempC = -2.0, wmo = 0) }
            repo.refreshIfStale(55.45, 86.08, force = false) // ~11 km north
            awaitScopeIdle(rootJob)
            assertEquals(-2, repo.weather.value?.tempC)
            assertEquals(2, fetchCount.get())

            // 3. Wall-clock rollback triggers staleness refresh
            wall.addAndGet(-5_000L)
            mono.addAndGet(61_000L)
            nextResponse = { validOpenMeteoJson(tempC = 1.0, wmo = 1) }
            repo.refreshIfStale(55.45, 86.08, force = false)
            awaitScopeIdle(rootJob)
            assertEquals(1, repo.weather.value?.tempC)
            assertEquals(3, fetchCount.get())

            // 4. Offline cooldown (15s) blocks non-forced retries; force=true bypasses cooldown
            wall.addAndGet(31 * 60 * 1000L)
            mono.addAndGet(61_000L)
            online.set(false)
            repo.refreshIfStale(55.45, 86.08, force = false)
            awaitScopeIdle(rootJob)
            assertEquals(true, repo.weather.value?.isOfflineCache)
            assertEquals(3, fetchCount.get())

            online.set(true)
            mono.addAndGet(5_000L) // within 15s offline cooldown
            repo.refreshIfStale(55.45, 86.08, force = false)
            awaitScopeIdle(rootJob)
            assertEquals("Within 15s offline cooldown, non-forced refresh skipped", 3, fetchCount.get())

            nextResponse = { validOpenMeteoJson(tempC = 4.0, wmo = 2) }
            repo.refreshIfStale(55.45, 86.08, force = true)
            awaitScopeIdle(rootJob)
            assertTrue(repo.weather.value?.tempC == 4 && repo.weather.value?.isOfflineCache == false)
            assertEquals(4, fetchCount.get())

            // 5. Exponential backoff 1m -> 2m -> 5m -> 15m + reset on success
            nextResponse = { null }
            val expectedSteps = longArrayOf(60_000L, 120_000L, 300_000L, 900_000L)
            wall.addAndGet(31 * 60 * 1000L)
            mono.addAndGet(61_000L)
            for ((idx, stepMs) in expectedSteps.withIndex()) {
                val before = fetchCount.get()
                repo.refreshIfStale(55.45, 86.08, force = false)
                awaitScopeIdle(rootJob)
                assertEquals("Failure #$idx should execute", before + 1, fetchCount.get())
                mono.addAndGet(stepMs - 1_000L)
                repo.refreshIfStale(55.45, 86.08, force = false)
                awaitScopeIdle(rootJob)
                assertEquals("Should still be backed off before ${stepMs}ms", before + 1, fetchCount.get())
                mono.addAndGet(2_000L)
            }
            // Success resets failure streak back to 1m
            nextResponse = { validOpenMeteoJson(tempC = 9.0, wmo = 0) }
            repo.refreshIfStale(55.45, 86.08, force = false)
            awaitScopeIdle(rootJob)
            assertEquals(9, repo.weather.value?.tempC)

            // 6. CancellationException propagates without triggering failure backoff
            val beforeCancel = fetchCount.get()
            wall.addAndGet(31 * 60 * 1000L)
            mono.addAndGet(61_000L)
            nextResponse = { throw CancellationException("test-cancel") }
            repo.refreshIfStale(55.45, 86.08, force = false)
            awaitScopeIdle(rootJob)
            assertEquals(beforeCancel + 1, fetchCount.get())
            // No failure backoff recorded -> immediate next call runs without waiting 60s
            nextResponse = { validOpenMeteoJson(tempC = 11.0, wmo = 0) }
            repo.refreshIfStale(55.45, 86.08, force = false)
            awaitScopeIdle(rootJob)
            assertEquals(11, repo.weather.value?.tempC)

            // 7. close() mid-fetch barrier: zero post-close _weather or prefsStore writes
            val closeFetchEntered = CountDownLatch(1)
            val releaseCloseFetch = CountDownLatch(1)
            nextResponse = {
                closeFetchEntered.countDown()
                releaseCloseFetch.await(5, TimeUnit.SECONDS)
                validOpenMeteoJson(tempC = 33.0, wmo = 0)
            }
            repo.refreshIfStale(55.45, 86.08, force = true)
            assertTrue(closeFetchEntered.await(5, TimeUnit.SECONDS))
            repo.close()
            releaseCloseFetch.countDown()
            awaitScopeIdle(rootJob)
            assertEquals("Closed WeatherRepository must not overwrite _weather", 11, repo.weather.value?.tempC)
            assertEquals("Closed WeatherRepository must not write prefsStore", 11, store.background.cachedWeather?.tempC)
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // T-12 (DAT2-12): RouteRepository Stale Arrival Fix, clearRoute()+close(), Failed Ingest Disk Cleanup
    // -------------------------------------------------------------------------

    @Test
    fun t12_routeRepository_staleArrivalRaceClearVsCloseAndFailedIngestCleanup() {
        val tempDir = Files.createTempDirectory("lacetti-route-p2").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val coords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.0880, 55.3550, 86.0960)
            val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
            val total = cum.last().toDouble()
            val persisted = ActiveRouteState.Active(
                label = "Кемерово",
                destLat = 55.3550,
                destLon = 86.0960,
                coordsLatLon = coords,
                cumDistMeters = cum,
                totalDistMeters = total,
                remainingDistMeters = total,
                etaSeconds = 120,
                remainingEtaSeconds = 120,
                progressSegmentIndex = 0,
                isOfflineFallback = false,
                isOffRoute = false,
                updatedAtMs = 1_700_000_000_000L
            )
            val routeFile = File(tempDir, "active_route.json").apply {
                writeText(RouteRepository.encodeRouteJson(persisted))
            }

            // 1. Delayed arrival fix (monoMs=10_000) after newer off-dest fix (monoMs=20_000) must NOT clear route
            val repo1 = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 20_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ -> OsrmRouteParsed(coords, total, 120) }
            )
            runBlocking { withTimeout(5_000L) { repo1.awaitInitialRestoreForTest() } }
            assertTrue(repo1.activeRoute.value is ActiveRouteState.Active)
            repo1.onLocationFix(55.3550, 86.0840, monoMs = 20_000L) // mid-route newer fix
            repo1.onLocationFix(55.3550, 86.0960, monoMs = 10_000L) // stale delayed arrival fix
            assertTrue("Stale arrival fix must not clear active route", repo1.activeRoute.value is ActiveRouteState.Active)
            assertTrue(routeFile.exists())

            // 2. clearRoute() racing concurrently with close() still deletes active_route.json
            repeat(15) {
                routeFile.writeText(RouteRepository.encodeRouteJson(persisted))
                val raceRepo = RouteRepository(
                    filesDir = tempDir,
                    scope = scope,
                    nowMonoMs = { 25_000L },
                    nowEpochMs = { 1_700_000_000_000L },
                    osrmFetcher = { _, _, _, _ -> OsrmRouteParsed(coords, total, 120) }
                )
                val go = CountDownLatch(1)
                val t1 = Thread { go.await(5, TimeUnit.SECONDS); raceRepo.clearRoute() }
                val t2 = Thread { go.await(5, TimeUnit.SECONDS); raceRepo.close() }
                t1.start(); t2.start()
                go.countDown()
                t1.join(5_000); t2.join(5_000)
                assertEquals(ActiveRouteState.Idle, raceRepo.activeRoute.value)
                assertFalse("clearRoute() racing with close() must delete persisted file", routeFile.exists())
            }
            repo1.clearRoute()
            repo1.close()

            // 3. Failed ingestSharedTarget (origin == dest) restores prior Active route & preserves active_route.json (FEAT-002)
            routeFile.writeText(RouteRepository.encodeRouteJson(persisted))
            val repo2 = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 30_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ -> OsrmRouteParsed(coords, total, 120) }
            )
            runBlocking { withTimeout(5_000L) { repo2.awaitInitialRestoreForTest() } }
            val priorActive = repo2.activeRoute.value as ActiveRouteState.Active
            assertTrue(repo2.ingestSharedTarget("https://yandex.ru/maps/?pt=86.0960,55.3550", 55.3550, 86.0960))
            awaitScopeIdle(rootJob)
            assertEquals("origin==dest must restore prior Active route", priorActive, repo2.activeRoute.value)
            assertTrue("Failed ingest must preserve active_route.json", routeFile.exists())
            repo2.close()

            // 4. Throwing osrmFetcher inside ingestSharedTarget from Idle recovers Loading -> Idle without deleting persisted file
            routeFile.delete()
            val repo3 = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 40_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ -> throw IllegalStateException("osrm boom") }
            )
            runBlocking { withTimeout(5_000L) { repo3.awaitInitialRestoreForTest() } }
            assertEquals(ActiveRouteState.Idle, repo3.activeRoute.value)
            routeFile.writeText(RouteRepository.encodeRouteJson(persisted))
            assertTrue(repo3.ingestSharedTarget("https://yandex.ru/maps/?pt=86.0960,55.3550", 55.3550, 86.0800))
            awaitScopeIdle(rootJob)
            assertEquals("Throwing osrmFetcher must recover Loading -> Idle", ActiveRouteState.Idle, repo3.activeRoute.value)
            assertTrue("FEAT-002: failed incoming share must never delete persisted active_route.json", routeFile.exists())
            repo3.close()
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // T-13 (DAT2-13): Unicode BiDi/C1/Nonchar/Surrogates/Mark-Only & Turkish Locale QuickApp
    // -------------------------------------------------------------------------

    @Test
    fun t13_displayTextSanitizersStripBidiC1NoncharsUnpairedAndSplitSurrogatesAndTurkishQuickApp() {
        val hostile = "\u202E\u2066\u200E\u0085\u200B\uFEFF\uFDD0\uFFFF\u034F\uD83DЛачетти\uDE00\u2069"
        assertEquals("Лачетти", LauncherPrefs.sanitizeVehicleName(hostile))
        assertEquals("Лачетти", AppCatalogRepository.sanitizeAppLabel(hostile, "com.fb"))
        assertEquals("Лачетти", RouteRepository.sanitizeRouteLabel(hostile))

        // Mark-only + zero-width falls back cleanly
        val markOnly = "\u0301\u0308\u200B\u202E"
        assertEquals("", LauncherPrefs.sanitizeVehicleName(markOnly))
        assertEquals("com.fallback.pkg", AppCatalogRepository.sanitizeAppLabel(markOnly, "com.fallback.pkg"))
        assertEquals("Маршрут", RouteRepository.sanitizeRouteLabel(markOnly))

        // Boundary-split surrogate pairs at 24 and 64 chars NEVER emit dangling high surrogates
        val carEmoji = "\uD83D\uDE97"
        val split24 = LauncherPrefs.sanitizeVehicleName("A".repeat(23) + carEmoji)
        assertEquals(23, split24.length)
        assertFalse(split24.last().isHighSurrogate())
        val fit24 = LauncherPrefs.sanitizeVehicleName("A".repeat(22) + carEmoji)
        assertEquals(24, fit24.length)
        assertTrue(fit24.endsWith(carEmoji))

        val split64App = AppCatalogRepository.sanitizeAppLabel("B".repeat(63) + carEmoji, "com.fb")
        assertEquals(63, split64App.length)
        assertFalse(split64App.last().isHighSurrogate())
        val split64Route = RouteRepository.sanitizeRouteLabel("C".repeat(63) + carEmoji)
        assertEquals(63, split64Route.length)
        assertFalse(split64Route.last().isHighSurrogate())

        // Turkish locale QuickApp.friendlyFallbackLabel uses Locale.ROOT
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("Info", QuickApp.friendlyFallbackLabel("com.example.info"))
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    // -------------------------------------------------------------------------
    // T-14 (DAT2-14): TileDiskCache Exact 1MiB+1 Growth, Saturating Quota Sum, Future .tmp, External Parent Symlink
    // -------------------------------------------------------------------------

    @Test
    fun t14_tileDiskCache_exactCapGrowthSaturatingQuotaFutureTmpAndExternalParentSymlink() {
        val tempDir = Files.createTempDirectory("lacetti-disk-p2").toFile()
        try {
            val cache = TileDiskCache(FakeAppContext(tempDir)).apply { init() }

            // 1. readExactOrBounded: exact MAX_PNG_BYTES succeeds; MAX_PNG_BYTES + 1 with expectedLen=MAX returns null
            val exactFile = File(tempDir, "exact.png").apply { writeBytes(ByteArray(TileValidation.MAX_PNG_BYTES) { 1 }) }
            val exactBytes = cache.readExactOrBounded(exactFile, TileValidation.MAX_PNG_BYTES)
            assertNotNull(exactBytes)
            assertEquals(TileValidation.MAX_PNG_BYTES, exactBytes!!.size)

            val grewFile = File(tempDir, "grew.png").apply { writeBytes(ByteArray(TileValidation.MAX_PNG_BYTES + 1) { 1 }) }
            assertNull(
                "1-byte growth beyond MAX_PNG_BYTES must return null",
                cache.readExactOrBounded(grewFile, TileValidation.MAX_PNG_BYTES)
            )

            // 2. Saturating Long sum & integer-exact 85% target & negative maxBytes rejection
            assertEquals(Long.MAX_VALUE, TileDiskCache.saturatingAddBytes(5_000_000_000_000_000_000L, 5_000_000_000_000_000_000L))
            assertEquals(7_839_866_231_326_559_435L, TileDiskCache.computePruneTargetBytes(Long.MAX_VALUE))
            assertEquals(850L, TileDiskCache.computePruneTargetBytes(1_000L))

            val pruneRoot = File(tempDir, "prune_root").apply { mkdirs() }
            val validTile = File(pruneRoot, "10/1/1.png").apply { parentFile?.mkdirs(); writeBytes(ByteArray(256)) }
            assertEquals(0, TileDiskCache.pruneDirectory(pruneRoot, maxBytes = -1L, maxScanFiles = 100))
            assertTrue("Negative maxBytes must not delete tiles", validTile.exists())

            // 3. Future-skewed .tmp (> now + 300s) is reaped; recent .tmp within skew window preserved
            val nowMs = 1_700_000_500_000L
            val futureTmp = File(pruneRoot, "10/1/future.png.1.tmp").apply { writeBytes(ByteArray(64)) }
            Files.setLastModifiedTime(futureTmp.toPath(), FileTime.fromMillis(nowMs + 600_000L))
            val nearFutureTmp = File(pruneRoot, "10/1/near.png.2.tmp").apply { writeBytes(ByteArray(64)) }
            Files.setLastModifiedTime(nearFutureTmp.toPath(), FileTime.fromMillis(nowMs + 60_000L))
            val deleted = TileDiskCache.pruneDirectory(pruneRoot, maxBytes = 1024 * 1024L, maxScanFiles = 100, nowEpochMs = nowMs)
            assertEquals(1, deleted)
            assertFalse("Future-skewed .tmp must be reaped", futureTmp.exists())
            assertTrue("Near-future .tmp within 5m tolerance must survive", nearFutureTmp.exists())

            // 4. External cache rejects symlinked root.parentFile on both read() and writeAtomic()
            val realParent = File(tempDir, "real_parent").apply { mkdirs() }
            val realCacheDir = File(realParent, "cache").apply { mkdirs() }
            val symParent = File(tempDir, "sym_parent")
            val linked = runCatching { Files.createSymbolicLink(symParent.toPath(), realParent.toPath()); true }.getOrDefault(false)
            if (linked) {
                val extCache = TileDiskCache(FakeAppContext(tempDir)).apply {
                    initForTesting(File(symParent, "cache"), isExternal = true)
                }
                val tileFile = File(realCacheDir, "10/2/3.png").apply { parentFile?.mkdirs(); writeBytes(ByteArray(128) { 7 }) }
                assertTrue(tileFile.exists())
                assertNull("External read through symlinked parent must return null", extCache.read(10, 2, 3))
                assertFalse("External write through symlinked parent must fail", extCache.writeAtomic(10, 2, 4, ByteArray(128) { 9 }))
                assertFalse(File(realCacheDir, "10/2/4.png").exists())
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // T-15 (DAT2-15): PrefsStore Corrupted Cached Weather Clamping, Ordering & Sanitization
    // -------------------------------------------------------------------------

    @Test
    fun t15_prefsStore_sanitizesCorruptedCachedWeatherOnSaveAndLoad() {
        val tempDir = Files.createTempDirectory("lacetti-weather-prefs").toFile()
        try {
            val weatherPersisted = CountDownLatch(1)
            lateinit var prefs: InMemoryPrefs
            prefs = InMemoryPrefs {
                if (prefs.getInt("weather_temp", Int.MIN_VALUE) == WeatherRepository.MAX_TEMP_C) {
                    weatherPersisted.countDown()
                }
            }
            val store = PrefsStore(FakeAppContext(tempDir, prefs))
            store.saveWeather(
                WeatherInfo(
                    tempC = 999,
                    feelsLikeC = -250,
                    minC = 50,
                    maxC = -50,
                    windKmh = -99,
                    wmoCode = 3,
                    conditionRu = "\u202EПасмурно\u0007\u200B",
                    iconSymbol = "\u0301\u200B",
                    updatedAtMs = 1_700_000_000_000L,
                    isOfflineCache = false,
                    humidityPercent = 150,
                    pressureMmHg = 200
                )
            )
            val saved = store.background.cachedWeather!!
            assertEquals(WeatherRepository.MAX_TEMP_C, saved.tempC)
            assertEquals(WeatherRepository.MIN_TEMP_C, saved.feelsLikeC)
            assertEquals(-50, saved.minC)
            assertEquals(50, saved.maxC)
            assertEquals(0, saved.windKmh)
            assertEquals("Пасмурно", saved.conditionRu)
            assertEquals(WeatherRepository.DEFAULT_ICON_SYMBOL, saved.iconSymbol)
            assertEquals(100, saved.humidityPercent)
            assertEquals(WeatherRepository.MIN_PRESSURE_MMHG, saved.pressureMmHg)
            assertTrue(weatherPersisted.await(5, TimeUnit.SECONDS))
            assertEquals(WeatherRepository.MAX_TEMP_C, prefs.getInt("weather_temp", Int.MIN_VALUE))
            assertEquals("Пасмурно", prefs.getString("weather_cond", null))
            assertEquals(WeatherRepository.DEFAULT_ICON_SYMBOL, prefs.getString("weather_icon", null))

            // Corrupt a fresh SharedPreferences directly and verify PrefsStore.loadCachedWeather clamps/orders/sanitizes
            val corruptPrefs = InMemoryPrefs()
            corruptPrefs.edit()
                .putInt("weather_temp", -999)
                .putInt("weather_feels", 500)
                .putInt("weather_min", 120)
                .putInt("weather_max", -120)
                .putInt("weather_wind", 9999)
                .putString("weather_cond", "\u0301\u200B\u202E")
                .putString("weather_icon", "\u202E☀\u0007")
                .putInt("weather_humidity", -50)
                .putInt("weather_pressure_mmhg", 9999)
                .putLong("weather_updated", 1_700_000_000_000L)
                .commit()

            val reloaded = PrefsStore(FakeAppContext(tempDir, corruptPrefs)).background.cachedWeather!!
            assertEquals(WeatherRepository.MIN_TEMP_C, reloaded.tempC)
            assertEquals(WeatherRepository.MAX_TEMP_C, reloaded.feelsLikeC)
            assertEquals(WeatherRepository.MIN_TEMP_C, reloaded.minC)
            assertEquals(WeatherRepository.MAX_TEMP_C, reloaded.maxC)
            assertEquals(WeatherRepository.MAX_WIND_KMH, reloaded.windKmh)
            assertEquals(WeatherRepository.DEFAULT_CONDITION_RU, reloaded.conditionRu)
            assertEquals("☀", reloaded.iconSymbol)
            assertEquals(0, reloaded.humidityPercent)
            assertEquals(WeatherRepository.MAX_PRESSURE_MMHG, reloaded.pressureMmHg)
            assertTrue(reloaded.isOfflineCache)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
