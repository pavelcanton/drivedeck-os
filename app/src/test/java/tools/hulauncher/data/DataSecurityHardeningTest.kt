package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import tools.hulauncher.domain.TileValidation
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import javax.net.ssl.SSLSocketFactory

/**
 * Pure JVM security hardening suite:
 * - AT1: Exhaustive SSRF IPv4/IPv6/CGNAT/ULA/IPv4-mapped/NAT64/6to4/Teredo matrix + redirect edge cases
 * - AT2: [TileDiskCache] symlink attacks, invalid coords, >1 MiB payload rejection, and stale `.tmp` reaping
 */
class DataSecurityHardeningTest {

    private class FakeCacheContext(private val cacheRoot: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = cacheRoot
    }

    private fun ipv4Bytes(a: Int, b: Int, c: Int, d: Int): ByteArray =
        byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())

    private fun ipv6Bytes(vararg words: Int): ByteArray {
        require(words.size == 8)
        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i * 2] = ((words[i] ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (words[i] and 0xFF).toByte()
        }
        return out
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

    // -------------------------------------------------------------------------
    // AT1: Exhaustive SSRF IP Matrix & Redirect Hardening
    // -------------------------------------------------------------------------

    @Test
    fun dataNetSecurity_blocksAllPrivateCgnatUlaMappedNat64Teredo6to4AndAllowsPublicAndPublicNat64() {
        assertFalse(DataNetSecurity.isPublicInternetAddress(null))
        assertFalse(DataNetSecurity.isPublicIpv4(ByteArray(3)))
        assertFalse(DataNetSecurity.isPublicIpv6(ByteArray(15)))

        val blockedIpv4 = listOf(
            ipv4Bytes(0, 0, 0, 0),
            ipv4Bytes(0, 255, 255, 255),
            ipv4Bytes(10, 0, 0, 1),
            ipv4Bytes(10, 255, 255, 254),
            ipv4Bytes(100, 64, 0, 0),
            ipv4Bytes(100, 64, 0, 1),
            ipv4Bytes(100, 100, 100, 100),
            ipv4Bytes(100, 127, 255, 255),
            ipv4Bytes(127, 0, 0, 1),
            ipv4Bytes(127, 255, 255, 254),
            ipv4Bytes(169, 254, 0, 1),
            ipv4Bytes(169, 254, 169, 254),
            ipv4Bytes(172, 16, 0, 1),
            ipv4Bytes(172, 31, 255, 254),
            ipv4Bytes(192, 0, 0, 1),
            ipv4Bytes(192, 0, 2, 1),
            ipv4Bytes(192, 168, 0, 1),
            ipv4Bytes(192, 168, 1, 44),
            ipv4Bytes(198, 18, 0, 1),
            ipv4Bytes(198, 19, 255, 254),
            ipv4Bytes(198, 51, 100, 1),
            ipv4Bytes(203, 0, 113, 1),
            ipv4Bytes(224, 0, 0, 1),
            ipv4Bytes(239, 255, 255, 255),
            ipv4Bytes(240, 0, 0, 1),
            ipv4Bytes(255, 255, 255, 255)
        )
        for (raw in blockedIpv4) {
            val addr = InetAddress.getByAddress(raw)
            assertFalse("IPv4 ${addr.hostAddress} must be blocked", DataNetSecurity.isPublicIpv4(raw))
            assertFalse("InetAddress ${addr.hostAddress} must be blocked", DataNetSecurity.isPublicInternetAddress(addr))
        }

        val publicIpv4 = listOf(
            ipv4Bytes(1, 1, 1, 1),
            ipv4Bytes(8, 8, 8, 8),
            ipv4Bytes(77, 88, 55, 242),
            ipv4Bytes(100, 63, 255, 255),
            ipv4Bytes(100, 128, 0, 0),
            ipv4Bytes(172, 15, 255, 255),
            ipv4Bytes(172, 32, 0, 1),
            ipv4Bytes(192, 167, 255, 255),
            ipv4Bytes(198, 17, 255, 255),
            ipv4Bytes(198, 20, 0, 1),
            ipv4Bytes(223, 255, 255, 255)
        )
        for (raw in publicIpv4) {
            val addr = InetAddress.getByAddress(raw)
            assertTrue("IPv4 ${addr.hostAddress} must be allowed", DataNetSecurity.isPublicIpv4(raw))
            assertTrue("InetAddress ${addr.hostAddress} must be allowed", DataNetSecurity.isPublicInternetAddress(addr))
        }

        val blockedIpv6 = listOf(
            ipv6Bytes(0, 0, 0, 0, 0, 0, 0, 0),                             // ::
            ipv6Bytes(0, 0, 0, 0, 0, 0, 0, 1),                             // ::1
            ipv6Bytes(0xFC00, 0, 0, 0, 0, 0, 0, 1),                        // fc00::/7 ULA
            ipv6Bytes(0xFD12, 0x3456, 0x789A, 0, 0, 0, 0, 1),              // fd00::/8 ULA
            ipv6Bytes(0xFE80, 0, 0, 0, 0, 0, 0, 1),                        // fe80::/10 link-local
            ipv6Bytes(0xFEBF, 0, 0, 0, 0, 0, 0, 1),                        // fe80::/10 upper edge
            ipv6Bytes(0xFEC0, 0, 0, 0, 0, 0, 0, 1),                        // fec0::/10 deprecated site-local
            ipv6Bytes(0xFF02, 0, 0, 0, 0, 0, 0, 1),                        // ff00::/8 multicast
            ipv6Bytes(0, 0, 0, 0, 0, 0xFFFF, 0x7F00, 0x0001),              // ::ffff:127.0.0.1
            ipv6Bytes(0, 0, 0, 0, 0, 0xFFFF, 0x6440, 0x0001),              // ::ffff:100.64.0.1 (CGNAT)
            ipv6Bytes(0, 0, 0, 0, 0, 0xFFFF, 0xC0A8, 0x0101),              // ::ffff:192.168.1.1
            ipv6Bytes(0, 0, 0, 0, 0, 0xFFFF, 0xA9FE, 0xA9FE),              // ::ffff:169.254.169.254
            ipv6Bytes(0, 0, 0, 0, 0, 0, 0x7F00, 0x0001),                   // ::127.0.0.1 (deprecated v4-compat)
            ipv6Bytes(0, 0, 0, 0, 0, 0, 0x0808, 0x0808),                   // ::8.8.8.8 (deprecated v4-compat)
            ipv6Bytes(0x0064, 0xFF9B, 0, 0, 0, 0, 0x7F00, 0x0001),         // 64:ff9b::127.0.0.1 (NAT64 loopback)
            ipv6Bytes(0x0064, 0xFF9B, 0, 0, 0, 0, 0x0A00, 0x0001),         // 64:ff9b::10.0.0.1 (NAT64 RFC1918)
            ipv6Bytes(0x0064, 0xFF9B, 0, 0, 0, 0, 0x6440, 0x0001),         // 64:ff9b::100.64.0.1 (NAT64 CGNAT)
            ipv6Bytes(0x0064, 0xFF9B, 0x0001, 0, 0, 0, 0x0808, 0x0808),    // 64:ff9b:1::/48 local NAT64
            ipv6Bytes(0x0064, 0xFF9B, 0x0002, 0, 0, 0, 0, 1),              // 64:ff9b:2::1 non-well-known NAT64
            ipv6Bytes(0x0064, 0xFF9B, 0, 0x0001, 0, 0, 0x7F00, 0x0001),    // 64:ff9b:0:1::127.0.0.1
            ipv6Bytes(0x0100, 0, 0, 0, 0, 0, 0, 1),                        // 100::/64 Discard-Only
            ipv6Bytes(0, 0, 0, 0, 0xFFFF, 0, 0x7F00, 0x0001),              // ::ffff:0:127.0.0.1 (RFC 2765 SIIT)
            ipv6Bytes(0x2001, 0x0002, 0, 0, 0, 0, 0, 1),                   // 2001:2::/48 Benchmarking
            ipv6Bytes(0x2001, 0x0010, 0, 0, 0, 0, 0, 1),                   // 2001:10::/28 ORCHID
            ipv6Bytes(0x2001, 0x0020, 0, 0, 0, 0, 0, 1),                   // 2001:20::/28 ORCHIDv2
            ipv6Bytes(0x2001, 0x0DB8, 0, 0, 0, 0, 0, 1),                   // 2001:db8::/32 doc
            ipv6Bytes(0x2001, 0x0000, 0x4136, 0xE378, 0x8000, 0x63BF, 0x3FFF, 0xFDD2), // Teredo
            ipv6Bytes(0x2002, 0x7F00, 0x0001, 0, 0, 0, 0, 1),              // 2002::/16 6to4
            ipv6Bytes(0x3FFF, 0, 0, 0, 0, 0, 0, 1),                        // 3fff::/20 RFC 9637 doc
            ipv6Bytes(0x4000, 0, 0, 0, 0, 0, 0, 1)                         // 4000::1 outside 2000::/3
        )
        for (raw in blockedIpv6) {
            val addr = InetAddress.getByAddress(raw)
            assertFalse("IPv6 ${addr.hostAddress} must be blocked", DataNetSecurity.isPublicIpv6(raw))
            assertFalse("InetAddress ${addr.hostAddress} must be blocked", DataNetSecurity.isPublicInternetAddress(addr))
        }

        val publicIpv6 = listOf(
            ipv6Bytes(0x2A02, 0x06B8, 0, 0, 0, 0, 0x0002, 0x0242),         // 2a02:6b8::2:242 (Yandex)
            ipv6Bytes(0x2606, 0x4700, 0x4700, 0, 0, 0, 0, 0x1111),         // Cloudflare DNS
            ipv6Bytes(0x2001, 0x4860, 0x4860, 0, 0, 0, 0, 0x8888),         // Google DNS
            ipv6Bytes(0x0064, 0xFF9B, 0, 0, 0, 0, 0x0808, 0x0808),         // 64:ff9b::8.8.8.8 (public NAT64)
            ipv6Bytes(0, 0, 0, 0, 0, 0xFFFF, 0x0808, 0x0808)               // ::ffff:8.8.8.8 (public v4-mapped)
        )
        for (raw in publicIpv6) {
            val addr = InetAddress.getByAddress(raw)
            assertTrue("IPv6 ${addr.hostAddress} must be allowed", DataNetSecurity.isPublicIpv6(raw))
            assertTrue("InetAddress ${addr.hostAddress} must be allowed", DataNetSecurity.isPublicInternetAddress(addr))
        }

        assertThrowsIo("blank host") { DataNetSecurity.resolvePublicAddresses("   ") }
        assertThrowsIo("loopback literal") { DataNetSecurity.resolvePublicAddresses("127.0.0.1") }
        assertThrowsIo("CGNAT literal") { DataNetSecurity.resolvePublicAddresses("100.64.0.1") }
        assertThrowsIo("IPv6 loopback") { DataNetSecurity.resolvePublicAddresses("::1") }
        assertThrowsIo("HTTP scheme") {
            DataNetSecurity.openVerifiedHttpsConnection("http://8.8.8.8/", 1_000, 1_000, "UA", "*/*")
        }
        assertThrowsIo("HTTPS loopback") {
            DataNetSecurity.openVerifiedHttpsConnection("https://127.0.0.1/admin", 1_000, 1_000, "UA", "*/*")
        }
        assertThrowsIo("HTTPS non-443 port") {
            DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8:8443/tile", 1_000, 1_000, "UA", "*/*")
        }
        assertThrowsIo("HTTPS userinfo") {
            DataNetSecurity.openVerifiedHttpsConnection("https://user@8.8.8.8/tile", 1_000, 1_000, "UA", "*/*")
        }
        assertThrowsIo("HTTPS empty userinfo") {
            DataNetSecurity.openVerifiedHttpsConnection("https://@8.8.8.8/tile", 1_000, 1_000, "UA", "*/*")
        }

        // sanitizeHeaderValue strips non-ASCII, Unicode line/paragraph separators, and control chars
        assertEquals(
            "DriveDeck/3.0",
            DataNetSecurity.sanitizeHeaderValue("Drive\u2028Deck\u2029/3.0\u00A0Кириллица\r\n\u007F", "Fallback")
        )
        assertEquals("Fallback", DataNetSecurity.sanitizeHeaderValue("\u2028\u2029Привет\u0085", "Fallback"))
    }

    @Test
    fun routeRedirect_rejectsLeadingTrailingControlCharsNon443BasePortEmptyEncodedUserinfoAndTrailingDot() {
        val validBase = "https://ya.cc/t/abc"
        val validTarget = "https://yandex.ru/maps/?ll=86.08,55.35"

        // Leading/trailing control chars MUST be rejected before trimming
        val ctrlLocations = listOf(
            "\r\n$validTarget",
            "$validTarget\r\n",
            "\n$validTarget",
            "$validTarget\u0000",
            "\u0000$validTarget",
            "$validTarget\u007F",
            "\t$validTarget"
        )
        for (loc in ctrlLocations) {
            assertNull("Control-char location must be rejected", RouteRepository.resolveAllowedRedirect(validBase, loc))
        }
        assertNull(RouteRepository.resolveAllowedRedirect("\r\n$validBase", validTarget))
        assertNull(RouteRepository.resolveAllowedRedirect("$validBase\u0000", validTarget))
        assertNull(RouteRepository.resolveAllowedRedirect("$validBase\u007F", validTarget))

        // Non-443 base port, empty/encoded userinfo, trailing dot host
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc:8443/t/abc", validTarget))
        assertNull(RouteRepository.resolveAllowedRedirect("https://yandex.ru:8080/maps/", "/maps/?ll=86.08,55.35"))
        assertNull(RouteRepository.resolveAllowedRedirect(validBase, "https://@yandex.ru/maps/"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://@ya.cc/t/abc", validTarget))
        assertNull(RouteRepository.resolveAllowedRedirect(validBase, "https://user%40evil@yandex.ru/maps/"))
        assertNull(RouteRepository.resolveAllowedRedirect(validBase, "https://%20@yandex.ru/maps/"))
        assertNull(RouteRepository.resolveAllowedRedirect(validBase, "https://yandex.ru./maps/"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc./t/abc", validTarget))

        // ASCII space padding around clean HTTPS URL still succeeds
        assertEquals(validTarget, RouteRepository.resolveAllowedRedirect("  $validBase  ", "  $validTarget  "))
    }

    // -------------------------------------------------------------------------
    // AT2: TileDiskCache Symlink Attacks, Invalid Coords, >1 MiB Cap & Stale .tmp Reap
    // -------------------------------------------------------------------------

    @Test
    fun tileDiskCache_rejectsInvalidCoordsOversizePayloadsAndSymlinkAttacks() {
        val tempDir = Files.createTempDirectory("lacetti-disk-sec").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-disk-outside").toFile()
        try {
            val cache = TileDiskCache(FakeCacheContext(tempDir)).apply { init() }
            val cacheRoot = File(tempDir, "map_tiles")
            val validPayload = ByteArray(128) { (it and 0xFF).toByte() }

            // Invalid coordinates & payload sizes strictly rejected
            val badCoords = listOf(
                Triple(-1, 0, 0),
                Triple(23, 0, 0),
                Triple(0, 1, 0),
                Triple(10, -1, 5),
                Triple(10, 5, -1),
                Triple(10, 1024, 5),
                Triple(10, 5, 1024),
                Triple(10, 0, Int.MIN_VALUE)
            )
            for ((z, x, y) in badCoords) {
                assertFalse("Invalid coord ($z,$x,$y) write must fail", cache.writeAtomic(z, x, y, validPayload))
                assertNull("Invalid coord ($z,$x,$y) read must be null", cache.read(z, x, y))
            }
            assertFalse(cache.writeAtomic(10, 1, 1, ByteArray(0)))
            assertFalse(cache.writeAtomic(10, 1, 1, ByteArray(TileValidation.MAX_PNG_BYTES + 1)))

            // Directory colliding with target tile file must be refused without deleting directory
            val dirAsTarget = File(cacheRoot, "10/1/2.png").apply { mkdirs() }
            val childInsideDir = File(dirAsTarget, "keep.txt").apply { writeText("keep") }
            assertFalse(cache.writeAtomic(10, 1, 2, validPayload))
            assertTrue(dirAsTarget.isDirectory && childInsideDir.isFile)
            assertNull(cache.read(10, 1, 2))

            // Symlink attacks (OS-guarded where symlink privileges are present)
            val victimContent = "DO_NOT_OVERWRITE".toByteArray()
            val victimFile = File(outsideDir, "victim.png").apply { writeBytes(victimContent) }

            // 1. Symlinked target .png
            val tileDir1 = File(cacheRoot, "12/10").apply { mkdirs() }
            val symTarget = File(tileDir1, "20.png")
            val symSupported = runCatching {
                Files.createSymbolicLink(symTarget.toPath(), victimFile.toPath())
                true
            }.getOrDefault(false)
            if (symSupported) {
                assertFalse(cache.writeAtomic(12, 10, 20, validPayload))
                assertNull(cache.read(12, 10, 20))
                assertArrayEquals("Outside target must remain untouched", victimContent, victimFile.readBytes())

                // 2. Symlinked $x directory
                val z13 = File(cacheRoot, "13").apply { mkdirs() }
                val symX = File(z13, "5")
                Files.createSymbolicLink(symX.toPath(), outsideDir.toPath())
                assertFalse(cache.writeAtomic(13, 5, 1, validPayload))
                assertNull(cache.read(13, 5, 1))
                assertFalse(File(outsideDir, "1.png").exists())

                // 3. Symlinked $z directory
                val symZ = File(cacheRoot, "14")
                Files.createSymbolicLink(symZ.toPath(), outsideDir.toPath())
                assertFalse(cache.writeAtomic(14, 1, 1, validPayload))
                assertNull(cache.read(14, 1, 1))

                // 4. Pre-planted symlinked .tmp traps (legacy fixed & predictable seq=1 names):
                // DataFileSecurity.uniqueTempFile uses random 16-hex UUIDs + CREATE_NEW + NOFOLLOW_LINKS,
                // so pre-planted .tmp symlinks cannot hijack writes or touch the victim file.
                val freshCacheDir = Files.createTempDirectory("lacetti-disk-tmp-sym").toFile()
                try {
                    val freshCache = TileDiskCache(FakeCacheContext(freshCacheDir)).apply { init() }
                    val tmpParent = File(freshCacheDir, "map_tiles/11/3").apply { mkdirs() }
                    val fixedTmpSym = File(tmpParent, "7.png.tmp")
                    val uniqueTmpSym = File(tmpParent, "7.png.1.tmp")
                    Files.createSymbolicLink(fixedTmpSym.toPath(), victimFile.toPath())
                    Files.createSymbolicLink(uniqueTmpSym.toPath(), victimFile.toPath())
                    assertTrue(
                        "Random-UUID temp write must bypass pre-planted .tmp symlinks cleanly",
                        freshCache.writeAtomic(11, 3, 7, validPayload)
                    )
                    assertArrayEquals("Written tile must be readable via non-symlink target", validPayload, freshCache.read(11, 3, 7))
                    assertArrayEquals("Symlinked .tmp victim must stay untouched", victimContent, victimFile.readBytes())
                    assertTrue(Files.isSymbolicLink(fixedTmpSym.toPath()))
                    assertTrue(Files.isSymbolicLink(uniqueTmpSym.toPath()))
                } finally {
                    freshCacheDir.deleteRecursively()
                }

                // 5. ensureNoMediaMarker on symlinked dir must refuse without escaping into outsideDir
                val cleanOutside = File(outsideDir, "dcim_sim").apply { mkdirs() }
                val symDirForNoMedia = File(tempDir, "sym_dcim")
                Files.createSymbolicLink(symDirForNoMedia.toPath(), cleanOutside.toPath())
                assertEquals(NoMediaEnsureResult.FAILED, TileDiskCache.ensureNoMediaMarker(symDirForNoMedia))
                assertFalse("No .nomedia may be written inside symlink target", File(cleanOutside, ".nomedia").exists())

                // 6. pruneDirectory on symlinked root must return 0 without deleting outside files
                val outsideTile = File(cleanOutside, "14/100/1.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(2_048))
                    setLastModified(1_000L)
                }
                assertEquals(0, TileDiskCache.pruneDirectory(symDirForNoMedia, maxBytes = 1L, maxScanFiles = 100))
                assertTrue(outsideTile.exists())
            }
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun tileDiskCache_pruneDirectory_reapsStaleTmpFilesCleansEmptyParentsAndPreservesFreshTmp() {
        val tempDir = Files.createTempDirectory("lacetti-disk-tmpreap").toFile()
        try {
            val root = File(tempDir, "cache").apply { mkdirs() }
            val nowMs = 1_700_000_200_000L
            val stale1 = File(root, "14/100/1.png.1.tmp").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(512))
            }
            Files.setLastModifiedTime(stale1.toPath(), FileTime.fromMillis(nowMs - 120_000L))

            val stale2 = File(root, "14/101/2.png.tmp").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(512))
            }
            Files.setLastModifiedTime(stale2.toPath(), FileTime.fromMillis(nowMs - 60_000L))

            val freshTmp = File(root, "14/102/3.png.2.tmp").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(512))
            }
            Files.setLastModifiedTime(freshTmp.toPath(), FileTime.fromMillis(nowMs - 10_000L))

            val livePng = File(root, "14/102/3.png").apply {
                writeBytes(ByteArray(1_024))
            }
            Files.setLastModifiedTime(livePng.toPath(), FileTime.fromMillis(nowMs - 120_000L))

            val deleted = TileDiskCache.pruneDirectory(
                root = root,
                maxBytes = 10_000_000L,
                maxScanFiles = 100,
                staleTmpAgeMs = 60_000L,
                nowEpochMs = nowMs
            )
            assertEquals("Only the 2 stale .tmp files must be reaped under quota", 2, deleted)
            assertFalse(stale1.exists())
            assertFalse(stale2.exists())
            assertFalse("Empty parent 14/100 must be cleaned", stale1.parentFile!!.exists())
            assertFalse("Empty parent 14/101 must be cleaned", stale2.parentFile!!.exists())
            assertTrue("Fresh .tmp must be preserved", freshTmp.exists())
            assertTrue("Live .png under quota must be preserved", livePng.exists())
            assertNotNull(root.listFiles())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun perf03_publicOnlySslSocketFactory_equalsHashCodeAndReadBoundedExpectedLength() {
        val defFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val otherFactory = object : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket = throw IOException()
            override fun createSocket(host: String?, port: Int): Socket = throw IOException()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = throw IOException()
            override fun createSocket(host: InetAddress?, port: Int): Socket = throw IOException()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = throw IOException()
        }
        val ipA = InetAddress.getByAddress(ipv4Bytes(151, 101, 1, 91))
        val ipB = InetAddress.getByAddress(ipv4Bytes(151, 101, 65, 91))
        val ipC = InetAddress.getByAddress(ipv4Bytes(1, 1, 1, 1))
        val priv = InetAddress.getByAddress(ipv4Bytes(192, 168, 1, 1))

        val f1 = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "Tile.OpenStreetMap.org", listOf(ipA, ipB, priv), 3_000)
        val f2 = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.org", listOf(ipB, ipA), 3_000)
        assertEquals("Case-insensitive host & reordered public IP set must be equal for keep-alive reuse", f1, f2)
        assertEquals(f1.hashCode(), f2.hashCode())

        val diffHost = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.de", listOf(ipA, ipB), 3_000)
        val diffIp = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.org", listOf(ipA, ipC), 3_000)
        val diffTimeout = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.org", listOf(ipA, ipB), 4_000)
        val diffDelegate = DataNetSecurity.PublicOnlySslSocketFactory(otherFactory, "tile.openstreetmap.org", listOf(ipA, ipB), 3_000)
        val custom1 = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.org", listOf(ipA, ipB), 3_000) { _, _, _, _, _ -> Socket() }
        val custom2 = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.org", listOf(ipA, ipB), 3_000) { _, _, _, _, _ -> Socket() }

        assertFalse(f1 == diffHost)
        assertTrue("Rotated public CDN IP set must stay equal for OkHttp keep-alive reuse", f1 == diffIp)
        assertEquals(f1.hashCode(), diffIp.hashCode())
        assertFalse(f1 == diffTimeout)
        assertFalse(f1 == diffDelegate)
        assertFalse(f1 == custom1)
        assertFalse(custom1 == custom2)
        assertTrue(custom1 == custom1)

        // readBounded(expectedContentLength) exact, shorter, lying-valid, lying-oversize, and deadline
        val payload = ByteArray(1_024) { (it and 0xFF).toByte() }
        assertArrayEquals(payload, DataNetSecurity.readBounded(ByteArrayInputStream(payload), 2_048, expectedContentLength = 1_024L))
        assertNull("Premature EOF shorter than expectedContentLength must fail closed", DataNetSecurity.readBounded(ByteArrayInputStream(payload.copyOf(500)), 2_048, expectedContentLength = 1_024L))
        assertArrayEquals(payload, DataNetSecurity.readBounded(ByteArrayInputStream(payload), 2_048, expectedContentLength = 512L))
        assertNull("Lying length exceeding maxBytes by 1 at exact==max must return null", DataNetSecurity.readBounded(ByteArrayInputStream(payload), 512, expectedContentLength = 512L))
        assertNull("Lying length exceeding maxBytes via fallback must return null", DataNetSecurity.readBounded(ByteArrayInputStream(payload), 600, expectedContentLength = 256L))
        assertArrayEquals(ByteArray(0), DataNetSecurity.readBounded(ByteArrayInputStream(ByteArray(0)), 512, expectedContentLength = 0L))
        assertNull("Oversize expectedContentLength > maxBytes must fast-reject (BUG-103)", DataNetSecurity.readBounded(ByteArrayInputStream(payload), 2_048, expectedContentLength = 9_999L))
        var mono = 0L
        assertNull(
            "Slowloris deadline must abort exact-length fast path",
            DataNetSecurity.readBounded(ByteArrayInputStream(payload), 2_048, maxDurationMs = 10L, expectedContentLength = 1_024L) { mono += 20L; mono }
        )
    }

    @Test
    fun perf06_tileDiskCache_zeroSyscallZoomFastPathWriteAtomicAndPruneInvalidation() {
        val tempDir = Files.createTempDirectory("lacetti-disk-zoommask").toFile()
        try {
            val root = File(tempDir, "cache").apply { mkdirs() }
            val cache = TileDiskCache(FakeCacheContext(tempDir), usableSpaceProvider = { 512L * 1024L * 1024L })
            cache.initForTesting(root, isExternal = false)
            assertEquals("Empty cache must have 0 zoom bitmask", 0, cache.presentZoomMaskForTest())
            assertNull(cache.read(14, 10, 20))

            // Out-of-band file creation without rescan proves 0-syscall bitmask fast-path skips disk
            val outOfBand = File(root, "15/1/2.png").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            assertNull("Unindexed z=15 must short-circuit with 0 syscalls", cache.read(15, 1, 2))
            cache.rescanZoomIndex()
            assertTrue((cache.presentZoomMaskForTest() and (1 shl 15)) != 0)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), cache.read(15, 1, 2))

            // writeAtomic marks zoom bit immediately without rescan
            val tileBytes = byteArrayOf(9, 8, 7, 6, 5)
            assertTrue(cache.writeAtomic(16, 3, 4, tileBytes))
            assertTrue((cache.presentZoomMaskForTest() and (1 shl 16)) != 0)
            assertArrayEquals(tileBytes, cache.read(16, 3, 4))

            // Deleting z=15 file & empty dir + pruneIfNeeded refreshes zoom mask
            outOfBand.delete()
            File(root, "15/1").delete()
            File(root, "15").delete()
            cache.pruneIfNeeded()
            assertEquals(0, cache.presentZoomMaskForTest() and (1 shl 15))
            assertTrue((cache.presentZoomMaskForTest() and (1 shl 16)) != 0)

            // Root switch from empty fallback dir to populated dir publishes pre-scanned zoom mask atomically
            val emptyRoot = File(tempDir, "empty_fallback").apply { mkdirs() }
            val populatedRoot = File(tempDir, "populated_sd").apply { mkdirs() }
            val preTile = byteArrayOf(7, 7, 7, 7)
            File(populatedRoot, "12/4/5.png").apply { parentFile?.mkdirs(); writeBytes(preTile) }
            cache.initForTesting(emptyRoot, isExternal = false)
            assertEquals(0, cache.presentZoomMaskForTest())
            assertNull(cache.read(12, 4, 5))
            cache.initForTesting(populatedRoot, isExternal = true)
            assertTrue((cache.presentZoomMaskForTest() and (1 shl 12)) != 0)
            assertArrayEquals("Populated root must read immediately after atomic root switch", preTile, cache.read(12, 4, 5))

            // Concurrent writeAtomic + rescanZoomIndex stress must never clobber newly written zoom bits
            val concurrentRoot = File(tempDir, "concurrent_root").apply { mkdirs() }
            cache.initForTesting(concurrentRoot, isExternal = false)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
            val start = java.util.concurrent.CountDownLatch(1)
            val done = java.util.concurrent.CountDownLatch(6)
            val failed = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                for (w in 0 until 4) {
                    val z = 10 + w
                    pool.execute {
                        try {
                            start.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            for (i in 0 until 25) {
                                val data = byteArrayOf(z.toByte(), i.toByte(), 42)
                                if (!cache.writeAtomic(z, i, i, data)) failed.set(true)
                                val got = cache.read(z, i, i)
                                if (got == null || !got.contentEquals(data)) failed.set(true)
                            }
                        } catch (_: Throwable) {
                            failed.set(true)
                        } finally {
                            done.countDown()
                        }
                    }
                }
                repeat(2) {
                    pool.execute {
                        try {
                            start.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            repeat(60) { cache.rescanZoomIndex() }
                        } catch (_: Throwable) {
                            failed.set(true)
                        } finally {
                            done.countDown()
                        }
                    }
                }
                start.countDown()
                assertTrue(done.await(15, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }
            assertFalse("Concurrent writeAtomic/rescanZoomIndex lost zoom bit or failed readback", failed.get())
            for (z in 10..13) {
                assertTrue("Zoom bit $z must remain set after concurrent rescan", (cache.presentZoomMaskForTest() and (1 shl z)) != 0)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pieOkHttpSslFactory_failsClosedOnZeroArgEnforcesPinnedOverloadsAndBlocksPrivateRebindingOnWrap() {
        val pinnedIp = InetAddress.getByAddress(ipv4Bytes(151, 101, 1, 91))
        val unpinnedPublicIp = InetAddress.getByAddress(ipv4Bytes(9, 9, 9, 9))
        val altCdnPublicIp = InetAddress.getByAddress(ipv4Bytes(151, 101, 65, 91))
        val localBind = InetAddress.getByAddress(ipv4Bytes(0, 0, 0, 0))

        class TrackedPeerSocket(private val peer: InetAddress?) : Socket() {
            var isClosedFlag = false
            override fun getInetAddress(): InetAddress? = peer
            override fun close() { isClosedFlag = true }
        }

        val delegate = object : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = arrayOf("TLS_AES_128_GCM_SHA256")
            override fun getSupportedCipherSuites(): Array<String> = defaultCipherSuites
            override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket = TrackedPeerSocket(s.inetAddress)
            override fun createSocket(host: String, port: Int): Socket = TrackedPeerSocket(pinnedIp)
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = TrackedPeerSocket(pinnedIp)
            override fun createSocket(host: InetAddress, port: Int): Socket = TrackedPeerSocket(host)
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = TrackedPeerSocket(address)
        }

        val factory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = delegate,
            expectedHost = "tile.openstreetmap.org",
            pinnedAddresses = listOf(pinnedIp),
            connectTimeoutMs = 2_000,
            rawSocketConnector = { addr, _, _, _, _ -> TrackedPeerSocket(addr) }
        )

        // 1. Zero-arg createSocket() MUST fail closed (never return plain non-SSLSocket)
        val zeroArgErr = runCatching { factory.createSocket() }.exceptionOrNull()
        assertTrue("Zero-arg createSocket must throw IOException", zeroArgErr is IOException)

        // 2. InetAddress overloads enforce strict pinnedSet membership (reject unpinned public IP!)
        assertThrowsIo("unpinned public InetAddress") { factory.createSocket(unpinnedPublicIp, 443) }
        assertThrowsIo("unpinned public InetAddress with local bind") { factory.createSocket(unpinnedPublicIp, 443, localBind, 0) }
        assertEquals(pinnedIp, factory.createSocket(pinnedIp, 443).inetAddress)
        assertEquals(pinnedIp, factory.createSocket(pinnedIp, 443, localBind, 0).inetAddress)

        // 3. Wrap overload allows alternate public CDN IP (Pie OkHttp GeoDNS compat)
        val cdnSock = TrackedPeerSocket(altCdnPublicIp)
        val wrappedCdn = factory.createSocket(cdnSock, "tile.openstreetmap.org", 443, true)
        assertEquals(altCdnPublicIp, wrappedCdn.inetAddress)
        assertFalse(cdnSock.isClosedFlag)

        // 4. Wrap overload blocks loopback, link-local metadata, and RFC1918 rebinding peers and closes socket
        for (rebound in listOf(ipv4Bytes(127, 0, 0, 1), ipv4Bytes(169, 254, 169, 254), ipv4Bytes(10, 0, 0, 1))) {
            val badSock = TrackedPeerSocket(InetAddress.getByAddress(rebound))
            assertThrowsIo("wrap rebound ${InetAddress.getByAddress(rebound).hostAddress}") {
                factory.createSocket(badSock, "tile.openstreetmap.org", 443, true)
            }
            assertTrue("Blocked socket must be closed immediately", badSock.isClosedFlag)
        }
    }

    @Test
    fun branchCoverage_dataJsonSecurityExactAndSaturatedNumberMatrixAndSanitizer() {
        // isSafeJsonObject edge cases & malformed numbers
        assertFalse(DataJsonSecurity.isSafeJsonObject(""))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{}", maxDepth = 0))
        assertFalse(DataJsonSecurity.isSafeJsonObject("   "))
        assertFalse(DataJsonSecurity.isSafeJsonObject("[]"))
        for (badNum in listOf("""{"a":-}""", """{"a":01}""", """{"a":1.}""", """{"a":1.a}""", """{"a":1e}""", """{"a":1E+}""", """{"a":1e-a}""")) {
            assertFalse("Must reject $badNum", DataJsonSecurity.isSafeJsonObject(badNum))
        }
        assertTrue(DataJsonSecurity.isSafeJsonObject("""{"a":-0.5e+2,"b":1E-3}"""))

        // optExactInt: NULL, Short, Byte, Long bounds, BigInteger bounds
        val obj = JSONObject()
            .put("n", JSONObject.NULL).put("s", 12.toShort()).put("b", 7.toByte())
            .put("lOk", 500L).put("lHi", 3_000_000_000L).put("lLo", -3_000_000_000L)
            .put("biOk", BigInteger.valueOf(88)).put("biHi", BigInteger.valueOf(4_000_000_000L)).put("biLo", BigInteger.valueOf(-4_000_000_000L))
        assertEquals(-1, DataJsonSecurity.optExactInt(obj, "n", -1))
        assertEquals(12, DataJsonSecurity.optExactInt(obj, "s", -1))
        assertEquals(7, DataJsonSecurity.optExactInt(obj, "b", -1))
        assertEquals(500, DataJsonSecurity.optExactInt(obj, "lOk", -1))
        assertEquals(-1, DataJsonSecurity.optExactInt(obj, "lHi", -1))
        assertEquals(-1, DataJsonSecurity.optExactInt(obj, "lLo", -1))
        assertEquals(88, DataJsonSecurity.optExactInt(obj, "biOk", -1))
        assertEquals(-1, DataJsonSecurity.optExactInt(obj, "biHi", -1))
        assertEquals(-1, DataJsonSecurity.optExactInt(obj, "biLo", -1))

        // optSaturatedLong: Short, Byte, BigInteger, Float, Double (finite/NaN/Inf/extreme), AtomicInteger, String, high-scale BigDecimal
        val rawMap = mapOf<String, Any?>(
            "s" to 3.toShort(), "b" to 4.toByte(),
            "biMin" to BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.TEN),
            "biMax" to BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TEN),
            "biOk" to BigInteger.valueOf(1234L),
            "dOk" to 42.9, "dNan" to Double.NaN, "dInf" to Double.POSITIVE_INFINITY, "dLo" to -1e30, "dHi" to 1e30,
            "fOk" to 19.5f, "fNan" to Float.NaN,
            "num" to java.util.concurrent.atomic.AtomicInteger(77),
            "strEmpty" to "   ", "strLong" to "1".repeat(129), "strBad" to "abc"
        )
        val sat = object : JSONObject() {
            override fun opt(name: String?): Any? = rawMap[name]
        }
        assertEquals(3L, DataJsonSecurity.optSaturatedLong(sat, "s", -1L))
        assertEquals(4L, DataJsonSecurity.optSaturatedLong(sat, "b", -1L))
        assertEquals(Long.MIN_VALUE, DataJsonSecurity.optSaturatedLong(sat, "biMin", -1L))
        assertEquals(Long.MAX_VALUE, DataJsonSecurity.optSaturatedLong(sat, "biMax", -1L))
        assertEquals(1234L, DataJsonSecurity.optSaturatedLong(sat, "biOk", -1L))
        assertEquals(42L, DataJsonSecurity.optSaturatedLong(sat, "dOk", -1L))
        assertEquals(-1L, DataJsonSecurity.optSaturatedLong(sat, "dNan", -1L))
        assertEquals(-1L, DataJsonSecurity.optSaturatedLong(sat, "dInf", -1L))
        assertEquals(Long.MIN_VALUE, DataJsonSecurity.optSaturatedLong(sat, "dLo", -1L))
        assertEquals(Long.MAX_VALUE, DataJsonSecurity.optSaturatedLong(sat, "dHi", -1L))
        assertEquals(19L, DataJsonSecurity.optSaturatedLong(sat, "fOk", -1L))
        assertEquals(-1L, DataJsonSecurity.optSaturatedLong(sat, "fNan", -1L))
        assertEquals(77L, DataJsonSecurity.optSaturatedLong(sat, "num", -1L))
        assertEquals(-1L, DataJsonSecurity.optSaturatedLong(sat, "strEmpty", -1L))
        assertEquals(-1L, DataJsonSecurity.optSaturatedLong(sat, "strLong", -1L))
        assertEquals(-1L, DataJsonSecurity.optSaturatedLong(sat, "strBad", -1L))
        assertEquals(42L, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("42." + "0".repeat(300))))
    }

    @Test
    fun branchCoverage_dataTextSanitizerSettingsBackupCodecAndOsmBackoffGate() {
        // DataTextSanitizer: empty/0 bounds, variation selector, PUA, format, separators, mark-only strings
        assertEquals("", DataTextSanitizer.sanitizeDisplayText(null, 16))
        assertEquals("", DataTextSanitizer.sanitizeDisplayText("abc", 0))
        assertEquals("", DataTextSanitizer.sanitizeDisplayText("abc", 16, maxScanChars = 0))
        assertEquals("A B", DataTextSanitizer.sanitizeDisplayText("A\u034F\uDB40\uDD00\uE000\u200B\uFDD0\uFFFF\u2028\u2029\u00A0\u007F\u0085B", 16))
        assertEquals("", DataTextSanitizer.sanitizeDisplayText(" \u0301\u20DD\u0903", 16))

        // SettingsBackupCodec: missing skin in encode, oversize slot string, null/NaN startOdo, non-object savedPlace, normalizeHue, writeAtomic dir failure
        val partialSnap = SettingsBackupSnapshot(
            skin = tools.hulauncher.domain.LauncherSkin.AMBIENT_HORIZON,
            accentHue = -0.0f, textTintMode = tools.hulauncher.domain.TextTintMode.DEFAULT, textHue = -1e-30f,
            themeOverride = tools.hulauncher.domain.ThemeOverrideMode.AUTO, wallpaperEnabled = true,
            slotsBySkin = emptyMap(), pinnedPackages = emptyList(), radioPresetsTenths = tools.hulauncher.domain.FmRadioPresets.DEFAULTS,
            speedLimitPreset = tools.hulauncher.domain.SpeedLimitPreset.CITY_78, autoLaunchTarget = tools.hulauncher.domain.AutoLaunchTarget.NONE,
            obdLiveEnabled = false, tripCardMode = tools.hulauncher.domain.TripCardMode.TRIP,
            maintenanceConfig = tools.hulauncher.domain.MaintenanceConfig(), totalGpsDistanceKm = 0.0, totalEngineSeconds = 0L
        )
        assertEquals(0L, SettingsBackupCodec.normalizeHue(-1e-30f).toRawBits().toLong())
        assertEquals(0L, SettingsBackupCodec.normalizeHue(-0.0f).toRawBits().toLong())
        val raw = JSONObject(SettingsBackupCodec.encode(partialSnap)).apply {
            put("slotsBySkin", JSONObject().put("AMBIENT_HORIZON", "x".repeat(tools.hulauncher.domain.WidgetLayoutEngine.MAX_ENCODED_LEN + 5)))
            getJSONObject("maintenance").put("grmStartOdoKm", JSONObject.NULL).put("plugsStartOdoKm", "NaN")
            put("savedPlaces", JSONArray().put(123).put(JSONObject.NULL))
        }.toString()
        val decodedFallback = requireNotNull(SettingsBackupCodec.decode(raw))
        assertEquals(
            tools.hulauncher.domain.WidgetLayoutEngine.defaultSlotsFor(tools.hulauncher.domain.LauncherSkin.AMBIENT_HORIZON),
            decodedFallback.slotsBySkin[tools.hulauncher.domain.LauncherSkin.AMBIENT_HORIZON]
        )
        assertEquals(0.0, decodedFallback.maintenanceConfig.grmStartOdoKm, 1e-9)
        assertEquals(0.0, decodedFallback.maintenanceConfig.plugsStartOdoKm, 1e-9)
        assertTrue("Non-object savedPlaces entries must be dropped", decodedFallback.savedPlaces.isEmpty())
        val dirTarget = Files.createTempDirectory("lacetti-backup-dir-fail").toFile()
        try {
            assertFalse("writeAtomic must return false and clean up tmp when target is a directory", SettingsBackupCodec.writeAtomic(dirTarget, partialSnap))
        } finally {
            dirTarget.deleteRecursively()
        }

        // OsmTileBackoffGate: recordSuccess before window elapsed, connectivity token transitions, Long overflow saturation
        val gate = OsmTileBackoffGate()
        val ep0 = gate.currentRateLimitEpoch()
        gate.recordRateLimit("60", nowMonoMs = 1_000L)
        gate.recordSuccess(startEpoch = gate.currentRateLimitEpoch(), nowMonoMs = 2_000L) // before 61_000L -> keeps backoff
        assertTrue(gate.isRateLimitBackedOff(2_000L))
        assertTrue(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 70_000L, networkToken = 1L))
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 71_000L, networkToken = 1L))
        assertTrue(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 72_000L, networkToken = 2L))
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 73_000L, networkToken = null))
        assertFalse(gate.onConnectivitySnapshot(nowOnline = false, nowMonoMs = 74_000L, networkToken = null))
        gate.onNetworkLost(stillOnline = true, activeNetworkToken = 3L)
        assertFalse("Same token 3 after stillOnline=true must not trigger reconnect", gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 75_000L, networkToken = 3L))
        assertTrue("Token switch 3->4 after stillOnline=true must trigger reconnect", gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 76_000L, networkToken = 4L))
        gate.onNetworkLost(stillOnline = false, activeNetworkToken = null)
        assertTrue("Online snapshot after onNetworkLost(stillOnline=false) must trigger reconnect", gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 77_000L, networkToken = 4L))
        gate.recordRateLimit("60", nowMonoMs = Long.MAX_VALUE - 10L)
        assertTrue(gate.isRateLimitBackedOff(Long.MAX_VALUE - 1L))
        assertTrue("Rate-limit epoch must advance above initial epoch", gate.currentRateLimitEpoch() > ep0)
    }

    @Test
    fun branchCoverage_jsonNumberTruncationsTextSanitizerSeparatorsAndBlankSlotCodec() {
        for (trunc in listOf("""{"a":0""", """{"a":1.""", """{"a":1e""", """{"a":1e+""", """{"a":1e5""", """{"a":-""")) {
            assertFalse("Truncated JSON number must fail: $trunc", DataJsonSecurity.isSafeJsonObject(trunc))
        }
        assertTrue(DataJsonSecurity.isSafeJsonObject("""{"a":0,"b":-1,"c":12}"""))
        assertEquals("A B", DataTextSanitizer.sanitizeDisplayText("A\u2000\u2028\u2029\t\u0009B", 16))
        assertEquals("A\uDB40\uDDF0", DataTextSanitizer.sanitizeDisplayText("A\uDB40\uDDF0", 16)) // U+E01F0 above variation selector range
        assertEquals("", DataTextSanitizer.sanitizeDisplayText("\u0301", 16))
        assertEquals("", DataTextSanitizer.sanitizeDisplayText("\u0301 \u0301", 16))
        val blankSlotJson = JSONObject().put("schemaVersion", 4)
            .put("slotsBySkin", JSONObject().put("AMBIENT_HORIZON", "   "))
            .toString()
        val decodedBlank = requireNotNull(SettingsBackupCodec.decode(blankSlotJson))
        assertEquals(
            tools.hulauncher.domain.WidgetLayoutEngine.defaultSlotsFor(tools.hulauncher.domain.LauncherSkin.AMBIENT_HORIZON),
            decodedBlank.slotsBySkin[tools.hulauncher.domain.LauncherSkin.AMBIENT_HORIZON]
        )
    }

    @Test
    fun securityHardening_dataNetFileAndAtomicStoreEdgeBranches() {
        // 1. DataNetSecurity header sanitization, IPv6 edge ranges, host normalization, URL validation
        assertEquals("FB", DataNetSecurity.sanitizeHeaderValue(null, "FB"))
        assertEquals("FB", DataNetSecurity.sanitizeHeaderValue("abc", "FB", maxLen = 0))
        assertEquals("ab", DataNetSecurity.sanitizeHeaderValue("abcde", "FB", maxLen = 2))
        assertEquals("FB", DataNetSecurity.sanitizeHeaderValue("\r\n\t", "FB"))

        // IPv6 2001::/23 (RFC 6890/8190 IETF Protocol Assignments) blocked vs 2001:0200::1 public, NAT64 non-zero middle bytes, ::0:0/96
        assertFalse(DataNetSecurity.isPublicIpv6(ipv6Bytes(0x2001, 0x0002, 0x0000, 0, 0, 0, 0, 1)))
        assertFalse(DataNetSecurity.isPublicIpv6(ipv6Bytes(0x2001, 0x0002, 0x0001, 0, 0, 0, 0, 1)))
        assertTrue(DataNetSecurity.isPublicIpv6(ipv6Bytes(0x2001, 0x0200, 0x0000, 0, 0, 0, 0, 1)))
        assertFalse(DataNetSecurity.isPublicIpv6(ipv6Bytes(0x0064, 0xFF9B, 0x0001, 0, 0, 0, 0x0808, 0x0808)))
        assertFalse(DataNetSecurity.isPublicIpv6(ipv6Bytes(0, 0, 0, 0, 0, 0x00FF, 0x0808, 0x0808)))
        assertFalse(DataNetSecurity.isPublicIpv6(ByteArray(8)))
        assertFalse(DataNetSecurity.isPublicInternetAddress(null))
        val scopedV6 = java.net.Inet6Address.getByAddress("scoped", ipv6Bytes(0x2001, 0x4860, 0x4860, 0, 0, 0, 0, 0x8888), 1)
        assertFalse("Scoped IPv6 with scopeId!=0 must be blocked", DataNetSecurity.isPublicInternetAddress(scopedV6))

        assertEquals("2001:4860::8888", DataNetSecurity.normalizeHost(" [2001:4860::8888] "))
        assertEquals("[", DataNetSecurity.normalizeHost("["))
        assertThrowsIo("empty URL") { DataNetSecurity.openVerifiedHttpsConnection("", 500, 500, "UA", "*/*") }
        assertThrowsIo("DEL char URL") { DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8/\u007F", 500, 500, "UA", "*/*") }
        assertThrowsIo("LS char URL") { DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8/\u2028", 500, 500, "UA", "*/*") }
        assertThrowsIo("PS char URL") { DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8/\u2029", 500, 500, "UA", "*/*") }
        assertThrowsIo("whitespace URL") { DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8/ a", 500, 500, "UA", "*/*") }
        assertThrowsIo("malformed URI") { DataNetSecurity.openVerifiedHttpsConnection("https://[bad", 500, 500, "UA", "*/*") }
        assertThrowsIo("missing host") { DataNetSecurity.openVerifiedHttpsConnection("https:///path", 500, 500, "UA", "*/*") }
        assertThrowsIo("percent in host") { DataNetSecurity.openVerifiedHttpsConnection("https://[2001:4860::8888%251]/", 500, 500, "UA", "*/*") }
        assertThrowsIo("blank host brackets") { DataNetSecurity.resolvePublicAddresses("[]") }
        assertThrowsIo("percent in resolve host") { DataNetSecurity.resolvePublicAddresses("8.8.8.8%1") }

        val validConn = DataNetSecurity.openVerifiedHttpsConnection(
            "https://8.8.8.8:443/ok",
            connectTimeoutMs = 1_000,
            readTimeoutMs = 1_000,
            userAgent = "DriveDeck/3.0",
            accept = "application/json",
            acceptEncoding = "gzip"
        )
        assertEquals("gzip", validConn.getRequestProperty("Accept-Encoding"))
        validConn.disconnect()

        // 2. readBounded & drainQuietly slowloris deadline and overflow branches
        assertNull(DataNetSecurity.readBounded(java.io.ByteArrayInputStream(ByteArray(4)), maxBytes = -1))
        assertNull(DataNetSecurity.readBounded(java.io.ByteArrayInputStream(ByteArray(4)), maxBytes = 4, maxDurationMs = 0L))
        // Exact-length premature EOF fails closed with null (PROTO-014)
        val shortExact = DataNetSecurity.readBounded(
            java.io.ByteArrayInputStream(byteArrayOf(1, 2)),
            maxBytes = 10,
            expectedContentLength = 5L
        )
        assertNull(shortExact)
        // Exact-length timeout right after read
        var tick1 = 0L
        assertNull(
            DataNetSecurity.readBounded(
                java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)),
                maxBytes = 10,
                maxDurationMs = 5L,
                expectedContentLength = 2L,
                nowMonoMs = { val v = tick1; tick1 += 3L; v }
            )
        )
        // Exact-length extra byte spills into readRemainingBounded and succeeds
        val spillOk = DataNetSecurity.readBounded(
            java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)),
            maxBytes = 10,
            expectedContentLength = 2L
        )
        assertEquals(4, spillOk?.size)
        // Exact-length extra byte when exactLen == maxBytes returns null
        assertNull(
            DataNetSecurity.readBounded(
                java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                maxBytes = 2,
                expectedContentLength = 2L
            )
        )
        // readRemainingBounded pre-read & post-read timeout
        var tick2 = 0L
        assertNull(
            DataNetSecurity.readBounded(
                java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                maxBytes = 10,
                maxDurationMs = 1L,
                nowMonoMs = { val v = tick2; tick2 += 2L; v }
            )
        )
        DataNetSecurity.drainQuietly(null)
        DataNetSecurity.drainQuietly(java.io.ByteArrayInputStream(byteArrayOf(1)), maxBytes = 0)
        DataNetSecurity.drainQuietly(java.io.ByteArrayInputStream(byteArrayOf(1)), maxDurationMs = 0L)
        var drainTick = 0L
        DataNetSecurity.drainQuietly(
            java.io.ByteArrayInputStream(ByteArray(4_096)),
            maxBytes = 4_096,
            maxDurationMs = 2L,
            nowMonoMs = { val v = drainTick; drainTick += 3L; v }
        )

        // 3. PublicOnlySslSocketFactory equals/hashCode, empty pinned, IPv6 host matching, non-IOException connector
        val baseSsl = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
        val pubAddr = InetAddress.getByAddress("8.8.8.8", byteArrayOf(8, 8, 8, 8))
        val pubV6 = InetAddress.getByAddress(ipv6Bytes(0x2001, 0x4860, 0x4860, 0, 0, 0, 0, 0x8888))
        val privAddr = InetAddress.getByAddress("10.0.0.1", byteArrayOf(10, 0, 0, 1))
        val f1 = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "api.example.com", listOf(pubAddr))
        val f2 = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "API.EXAMPLE.COM", listOf(pubAddr))
        val fWithConn = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "api.example.com", listOf(pubAddr)) { _, _, _, _, _ ->
            throw IllegalStateException("fatal connector failure")
        }
        assertTrue(f1 == f1)
        assertTrue(f1 == f2)
        assertEquals(f1.hashCode(), f2.hashCode())
        assertFalse(f1.equals("not-a-factory"))
        assertFalse(f1 == fWithConn)
        assertFalse(fWithConn == f1)
        assertEquals(System.identityHashCode(fWithConn), fWithConn.hashCode())
        assertTrue(f1.defaultCipherSuites.isNotEmpty())
        assertTrue(f1.supportedCipherSuites.isNotEmpty())

        val fEmpty = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "api.example.com", listOf(privAddr))
        assertThrowsIo("empty safePinned") { fEmpty.createSocket("api.example.com", 443) }
        val fEmptyHost = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "", listOf(pubAddr))
        assertThrowsIo("empty expected host") { fEmptyHost.createSocket("api.example.com", 443) }
        assertThrowsIo("blank candidate host") { f1.createSocket("   ", 443) }
        var threwIllegalState = false
        try {
            fWithConn.createSocket("api.example.com", 443)
        } catch (_: IllegalStateException) {
            threwIllegalState = true
        }
        assertTrue("Non-IOException Throwable from connector must propagate", threwIllegalState)

        val fBadPeer = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "2001:4860:4860::8888", listOf(pubV6)) { _, _, _, _, _ ->
            object : java.net.Socket() {
                override fun getInetAddress(): InetAddress = privAddr
            }
        }
        assertThrowsIo("expanded IPv6 host matches then rejects non-public raw peer") {
            fBadPeer.createSocket("[2001:4860:4860:0000:0000:0000:0000:8888]", 443)
        }
        assertThrowsIo("mismatched IPv6 literal rejected") {
            fBadPeer.createSocket("[2001:4860:4860::8844]", 443)
        }
        assertThrowsIo("scoped IPv6 literal rejected") {
            fBadPeer.createSocket("[2001:4860:4860::8888%1]", 443)
        }
        assertThrowsIo("unparseable colon host rejected") {
            fBadPeer.createSocket("bad:host:name", 443)
        }
        assertThrowsIo("unpinned InetAddress overload") {
            f1.createSocket(pubV6, 443)
        }
        assertThrowsIo("unpinned InetAddress+local overload") {
            f1.createSocket(pubV6, 443, pubAddr, 0)
        }
        assertThrowsIo("non-443 InetAddress+local overload") {
            f1.createSocket(pubAddr, 8443, pubAddr, 0)
        }

        // 4. DataFileSecurity & AtomicJsonFileStore edge branches (dir, null parent, .bak rollback, clock saturation)
        val tmpRoot = Files.createTempDirectory("phase41-sec-store").toFile()
        try {
            DataFileSecurity.fsyncDirBestEffort(null)
            DataFileSecurity.fsyncDirBestEffort(tmpRoot)

            val subTmpDir = File(tmpRoot, "cfg.dir.tmp").apply { mkdirs() }
            val unrelated = File(tmpRoot, "other.tmp").apply { writeText("x") }
            val shortTmp = File(tmpRoot, "cfg..tmp").apply { writeText("x") }
            val futureTmp = File(tmpRoot, "cfg.future.tmp").apply {
                writeText("x")
                setLastModified(2_000_000L)
            }
            val freshTmp = File(tmpRoot, "cfg.fresh.tmp").apply {
                writeText("x")
                setLastModified(1_000_000L)
            }
            val reaped = DataFileSecurity.reapStaleTempFiles(tmpRoot, "cfg", nowEpochMs = 1_000_000L, staleAgeMs = 60_000L, futureSkewMs = 300_000L)
            assertEquals(1, reaped)
            assertTrue(subTmpDir.isDirectory)
            assertTrue(unrelated.isFile)
            assertTrue(shortTmp.isFile)
            assertFalse(futureTmp.exists())
            assertTrue(freshTmp.isFile)
            assertEquals(0, DataFileSecurity.reapStaleTempFiles(File(tmpRoot, "missing"), "cfg", nowEpochMs = Long.MAX_VALUE))

            assertFalse(AtomicJsonFileStore.deleteRegularFileNoFollow(tmpRoot))
            assertFalse(AtomicJsonFileStore.deleteRegularFileNoFollow(File(tmpRoot, "nope.json")))
            assertNull(AtomicJsonFileStore.prepareSafeWriteParent(File("bare_no_parent.json")))
            val nestedTarget = File(tmpRoot, "sub1/sub2/data.json")
            assertEquals(nestedTarget.parentFile, AtomicJsonFileStore.prepareSafeWriteParent(nestedTarget))
            val dirAsTarget = File(tmpRoot, "as_dir").apply { mkdirs() }
            assertNull(AtomicJsonFileStore.prepareSafeWriteParent(dirAsTarget))
            assertFalse(AtomicJsonFileStore.commitTempFileToTarget(tmpRoot, File(tmpRoot, "missing.tmp"), dirAsTarget))
            assertFalse(AtomicJsonFileStore.commitTempFileToTarget(tmpRoot, File(tmpRoot, "missing.tmp"), File(tmpRoot, "nonexistent.json")))

            // Portable replaceTargetViaBackup tests (runs on both Linux POSIX and Windows FAT/NTFS):
            // pre-existing .bak dir -> fail; missing target -> fail; pre-existing .bak file + missing tmp -> rollback; valid tmp -> atomic backup replace
            val replaceViaBackup = AtomicJsonFileStore::class.java.getDeclaredMethod(
                "replaceTargetViaBackup",
                File::class.java,
                File::class.java,
                File::class.java,
                File::class.java
            ).apply { isAccessible = true }
            val liveTarget = File(tmpRoot, "live.json").apply { writeText("""{"v":1}""") }
            val bakFile = File(tmpRoot, "live.json.bak")
            val bakDir = File(tmpRoot, "live.json.bak").apply { mkdirs() }
            val goodTmp = File(tmpRoot, "live.json.good.tmp").apply { writeText("""{"v":2}""") }
            assertFalse(replaceViaBackup.invoke(AtomicJsonFileStore, tmpRoot, goodTmp, liveTarget, bakFile) as Boolean)
            bakDir.delete()

            // Missing targetFile fails targetFile.renameTo(bak) cleanly
            assertFalse(replaceViaBackup.invoke(AtomicJsonFileStore, tmpRoot, goodTmp, File(tmpRoot, "absent_target.json"), bakFile) as Boolean)

            // Existing regular .bak + missing tmp forces replaceTargetViaBackup to delete stale .bak, move target->bak, fail tmp->target, and roll back bak->target
            bakFile.writeText("stale-bak")
            assertFalse(replaceViaBackup.invoke(AtomicJsonFileStore, tmpRoot, File(tmpRoot, "does_not_exist.tmp"), liveTarget, bakFile) as Boolean)
            assertEquals("""{"v":1}""", liveTarget.readText())

            // Valid tmp replaces liveTarget via backup cleanly
            assertTrue(replaceViaBackup.invoke(AtomicJsonFileStore, tmpRoot, goodTmp, liveTarget, bakFile) as Boolean)
            assertEquals("""{"v":2}""", liveTarget.readText())

            // End-to-end commitTempFileToTarget replaces liveTarget cleanly on both POSIX and Windows
            val goodTmp2 = File(tmpRoot, "live.json.good2.tmp").apply { writeText("""{"v":3}""") }
            assertTrue(AtomicJsonFileStore.commitTempFileToTarget(tmpRoot, goodTmp2, liveTarget))
            assertEquals("""{"v":3}""", liveTarget.readText())

            // readBoundedRegularBytes edge cases: 0-byte file, oversized file, directory, null parent
            val emptyFile = File(tmpRoot, "empty.json").apply { writeBytes(ByteArray(0)) }
            val bigFile = File(tmpRoot, "big.json").apply { writeBytes(ByteArray(32) { 65 }) }
            assertNull(AtomicJsonFileStore.readBoundedRegularBytes(emptyFile, 16))
            assertNull(AtomicJsonFileStore.readBoundedRegularBytes(bigFile, 16))
            assertNull(AtomicJsonFileStore.readBoundedRegularBytes(tmpRoot, 16))
            assertNull(AtomicJsonFileStore.readBoundedRegularBytes(File("bare_missing.json"), 16))

            // Additional AtomicJsonFileStore + DataFileSecurity lock/parent/stale branches
            val blockerFile = File(tmpRoot, "not_a_dir").apply { writeText("x") }
            assertNull(AtomicJsonFileStore.prepareSafeWriteParent(File(blockerFile, "sub/child.json")))
            val staleFile = File(tmpRoot, "cfg.old.tmp").apply {
                writeText("stale")
                setLastModified(100_000L)
            }
            val lockedStale = File(tmpRoot, "cfg.locked.tmp").apply {
                writeText("locked")
                setLastModified(100_000L)
            }
            java.io.RandomAccessFile(lockedStale, "rw").use { raf ->
                val lock = raf.channel.lock()
                try {
                    // On Windows an open handle blocks delete() and renameTo() cleanly
                    val reapedStale = DataFileSecurity.reapStaleTempFiles(tmpRoot, "cfg", nowEpochMs = 1_000_000L)
                    assertTrue(reapedStale >= 1)
                    assertFalse(staleFile.exists())
                    AtomicJsonFileStore.deleteRegularFileNoFollow(lockedStale)
                    val tmpForLocked = File(tmpRoot, "cfg.locked.tmp.new").apply { writeText("new") }
                    AtomicJsonFileStore.commitTempFileToTarget(tmpRoot, tmpForLocked, lockedStale)
                    tmpForLocked.delete()
                } finally {
                    lock.release()
                }
            }
            lockedStale.delete()
        } finally {
            tmpRoot.deleteRecursively()
        }

        // 5. Additional DataNetSecurity / PublicOnlySslSocketFactory branches
        assertFalse(DataNetSecurity.isPublicIpv6(ipv6Bytes(0x0064, 0xFF9A, 0, 0, 0, 0, 0x0808, 0x0808)))
        // RFC 6890/8190: 2001::/23 (IETF Protocol Assignments) is non-globally-reachable; 2001:200::/23 is global unicast
        assertFalse(DataNetSecurity.isPublicIpv6(ipv6Bytes(0x2001, 0x0002, 0x0100, 0, 0, 0, 0, 1)))
        assertTrue(DataNetSecurity.isPublicIpv6(ipv6Bytes(0x2001, 0x0200, 0x0000, 0, 0, 0, 0, 1)))
        assertEquals("[abc", DataNetSecurity.normalizeHost("[abc"))
        assertThrowsIo("NUL/ctrl URL") { DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8/\u0001", 500, 500, "UA", "*/*") }
        assertThrowsIo("C1 ISO control URL") { DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8/\u0080", 500, 500, "UA", "*/*") }
        val connNoEnc = DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8/plain", 500, 500, "UA", "*/*", acceptEncoding = null)
        assertNull(connNoEnc.getRequestProperty("Accept-Encoding"))
        connNoEnc.disconnect()

        // readBounded exact-length post-loop timeout (L193) and post-extra timeout (L195)
        var t193 = 0L
        assertNull(
            DataNetSecurity.readBounded(
                java.io.ByteArrayInputStream(byteArrayOf(1, 2)),
                maxBytes = 10,
                maxDurationMs = 10L,
                expectedContentLength = 2L,
                nowMonoMs = {
                    t193 += 1L
                    when (t193) {
                        1L -> 0L  // startMs
                        2L -> 1L  // before read
                        3L -> 2L  // after read
                        else -> 20L // after loop -> L193 timeout
                    }
                }
            )
        )
        var t195 = 0L
        assertNull(
            DataNetSecurity.readBounded(
                java.io.ByteArrayInputStream(byteArrayOf(1, 2)),
                maxBytes = 10,
                maxDurationMs = 10L,
                expectedContentLength = 2L,
                nowMonoMs = {
                    t195 += 1L
                    when (t195) {
                        1L -> 0L
                        2L -> 1L
                        3L -> 2L
                        4L -> 3L // L193 ok
                        else -> 20L // after stream.read() extra -> L195 timeout
                    }
                }
            )
        )
        // drainQuietly hitting exact maxBytes cap AND clean EOF
        DataNetSecurity.drainQuietly(java.io.ByteArrayInputStream(ByteArray(2_048)), maxBytes = 1_024, maxDurationMs = 5_000L)
        DataNetSecurity.drainQuietly(java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)), maxBytes = 4_096, maxDurationMs = 5_000L)

        // PublicOnlySslSocketFactory: unpinned public peer, delegate throwing IOException & Throwable, hostMatches edge cases
        val otherPub = InetAddress.getByAddress("1.1.1.1", byteArrayOf(1, 1, 1, 1))
        val fUnpinnedRaw = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "api.example.com", listOf(pubAddr)) { _, _, _, _, _ ->
            object : java.net.Socket() {
                override fun getInetAddress(): InetAddress = otherPub
            }
        }
        assertThrowsIo("unpinned public raw peer") { fUnpinnedRaw.createSocket("api.example.com", 443) }
        val fIoFail = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "api.example.com", listOf(pubAddr)) { _, _, _, _, _ ->
            throw IOException("raw connect fail")
        }
        assertThrowsIo("raw IOException propagates") { fIoFail.createSocket("api.example.com", 443) }
        val fHostColonVsDomain = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "2001:4860:4860::8888", listOf(pubV6))
        assertThrowsIo("non-colon host vs IPv6 expected") { fHostColonVsDomain.createSocket("example.com", 443) }
        val fScopedExpected = DataNetSecurity.PublicOnlySslSocketFactory(baseSsl, "2001:4860:4860::8888%1", listOf(pubV6))
        assertThrowsIo("scoped expected host") { fScopedExpected.createSocket("2001:4860:4860::8888", 443) }
        val fakeDelegateFactory = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(s: java.net.Socket, host: String, port: Int, autoClose: Boolean): java.net.Socket =
                object : java.net.Socket() { override fun getInetAddress(): InetAddress = otherPub }
            override fun createSocket(host: String, port: Int): java.net.Socket = throw UnsupportedOperationException()
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): java.net.Socket = throw UnsupportedOperationException()
            override fun createSocket(host: InetAddress, port: Int): java.net.Socket = throw UnsupportedOperationException()
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): java.net.Socket = throw UnsupportedOperationException()
        }
        val fDelegateUnpinned = DataNetSecurity.PublicOnlySslSocketFactory(fakeDelegateFactory, "api.example.com", listOf(pubAddr)) { _, _, _, _, _ ->
            object : java.net.Socket() { override fun getInetAddress(): InetAddress = pubAddr }
        }
        assertThrowsIo("verifyConnected rejects unpinned delegate peer") {
            fDelegateUnpinned.createSocket("api.example.com", 443)
        }
        val throwingDelegateFactory = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(s: java.net.Socket, host: String, port: Int, autoClose: Boolean): java.net.Socket =
                throw IllegalStateException("delegate error")
            override fun createSocket(host: String, port: Int): java.net.Socket = throw UnsupportedOperationException()
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): java.net.Socket = throw UnsupportedOperationException()
            override fun createSocket(host: InetAddress, port: Int): java.net.Socket = throw UnsupportedOperationException()
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): java.net.Socket = throw UnsupportedOperationException()
        }
        val fDelegateThrows = DataNetSecurity.PublicOnlySslSocketFactory(throwingDelegateFactory, "api.example.com", listOf(pubAddr)) { _, _, _, _, _ ->
            object : java.net.Socket() { override fun getInetAddress(): InetAddress = pubAddr }
        }
        var caughtDel = false
        try {
            fDelegateThrows.createSocket("api.example.com", 443)
        } catch (_: IllegalStateException) {
            caughtDel = true
        }
        assertTrue("Delegate Throwable must close raw socket and propagate", caughtDel)

        // 6. DataTextSanitizer control/separator/mark & TelemetryHub freshness/out-of-order branches
        assertEquals("A B C D", DataTextSanitizer.sanitizeDisplayText("A\u007FB\u0080C\u00A0D", 16))
        assertEquals("", DataTextSanitizer.sanitizeDisplayText("\u20DF\u0903", 16))
        assertEquals("AB", DataTextSanitizer.sanitizeDisplayText("AB C", 2))
        assertThrowsIo("empty host with port") { DataNetSecurity.openVerifiedHttpsConnection("https://:443/", 500, 500, "UA", "*/*") }

        val hub = tools.hulauncher.service.TelemetryHub(
            initialLat = 55.35,
            initialLon = 86.08,
            initialLifetimeGpsKm = 0.0,
            initialLifetimeEngineSec = tools.hulauncher.domain.MaintenanceConfig.MAX_ENGINE_SECONDS,
            onPersistLocation = { _, _ -> },
            onPersistLifetimeCounters = { _, _ -> },
            engineRunningProvider = { true }
        )
        hub.checkSignalFreshness(0L) // monotonicMs <= 0L
        hub.onLocationUpdate(55.35, 86.08, Float.NaN, true, 0f, false, 10f, isGpsProvider = true, monotonicMs = 5_000L, epochMs = 5_000L)
        hub.onLocationUpdate(55.35, 86.08, 0f, true, 0f, false, 10f, isGpsProvider = true, monotonicMs = 4_000L, epochMs = 4_000L) // backward GPS ignored
        hub.onLocationUpdate(55.35, 86.08, 0f, false, 0f, false, 10f, isGpsProvider = false, monotonicMs = 3_000L, epochMs = 3_000L) // backward network ignored
        hub.onLocationUpdate(55.35, 86.08, 0f, false, 0f, false, 10f, isGpsProvider = false, monotonicMs = 6_000L, epochMs = 6_000L) // GPS precedence window blocks network
        hub.checkSignalFreshness(100_000L) // dt > MAX_RUNTIME_STEP_MS & stale
        hub.checkSignalFreshness(102_000L) // saturated engine seconds -> nextSec == lifetimeEngineSec
        hub.checkSignalFreshness(102_500L) // already stale + !hasFix + !changed -> skips redundant update
        assertEquals(tools.hulauncher.domain.MaintenanceConfig.MAX_ENGINE_SECONDS, hub.state.value.lifetimeEngineSec)

        val hubNan = tools.hulauncher.service.TelemetryHub(
            initialLat = 55.35,
            initialLon = 86.08,
            initialLifetimeGpsKm = Double.NaN,
            initialLifetimeEngineSec = 0L,
            onPersistLocation = { _, _ -> },
            onPersistLifetimeCounters = { _, _ -> },
            engineRunningProvider = { true }
        )
        assertEquals(0.0, hubNan.state.value.lifetimeGpsKm, 1e-9)
        hubNan.onLocationUpdate(55.35, 86.08, 0f, false, 0f, false, 10f, isGpsProvider = true, monotonicMs = Long.MIN_VALUE, epochMs = 1_000L)
        hubNan.onLocationUpdate(55.35, 86.08, 20f, true, 90f, true, 8f, isGpsProvider = true, monotonicMs = 10_000L, epochMs = 10_000L)
        hubNan.onLocationUpdate(55.35, 86.08, 0f, false, 0f, false, 20f, isGpsProvider = false, isCached = true, isCachedFresh = true, monotonicMs = 5_000L, epochMs = 5_000L)
        // Fresh network fix after GPS precedence expires keeps !stale while gpsSpeedStale clears GPS speed
        hubNan.onLocationUpdate(55.351, 86.081, 0f, false, 0f, false, 25f, isGpsProvider = false, monotonicMs = 30_000L, epochMs = 30_000L)
        hubNan.checkSignalFreshness(31_000L)
        assertTrue(hubNan.state.value.hasFix)
        assertEquals(0.0, hubNan.state.value.speedKmh, 1e-9)
    }

    @Test
    fun phase42_atomicStoreRetryAfterSslFactoryAndNightTinterEdgeBranches() {
        val dir = Files.createTempDirectory("lacetti-phase42-cov").toFile()
        try {
            // 1. AtomicJsonFileStore: existsOrRecoverable, .bak guards, exact/multi-chunk reads, non-regular targets
            assertFalse(AtomicJsonFileStore.existsOrRecoverable(File("no_parent_rel_missing.json")))
            val target = File(dir, "state.json")
            val bak = File(dir, "state.json.bak")
            assertFalse(AtomicJsonFileStore.existsOrRecoverable(target))
            bak.mkdirs()
            assertFalse(AtomicJsonFileStore.existsOrRecoverable(target))
            assertNull(AtomicJsonFileStore.readBoundedRegularBytes(target, 64))
            bak.delete()

            bak.writeBytes(ByteArray(0))
            assertTrue(AtomicJsonFileStore.existsOrRecoverable(target))
            assertNull("Empty .bak must be rejected", AtomicJsonFileStore.readBoundedRegularBytes(target, 64))
            bak.writeBytes(ByteArray(16) { 0x41 })
            assertNull("Oversize .bak must be rejected", AtomicJsonFileStore.readBoundedRegularBytes(target, 4))
            bak.delete()

            assertNull(AtomicJsonFileStore.readBoundedRegularBytes(target, 0))
            assertNull(AtomicJsonFileStore.readBoundedRegularBytes(File("no_parent_rel_missing.json"), 64))

            val exactFile = File(dir, "exact.json").apply { writeBytes("12345678".toByteArray()) }
            assertEquals(8, AtomicJsonFileStore.readBoundedRegularBytes(exactFile, 8)?.size)
            val bigPayload = ByteArray(9_000) { (it and 0x7F).toByte() }
            val bigFile = File(dir, "big.json").apply { writeBytes(bigPayload) }
            assertArrayEquals(bigPayload, AtomicJsonFileStore.readBoundedRegularBytes(bigFile, 10_000))
            assertNull(AtomicJsonFileStore.readBoundedRegularBytes(bigFile, 8_999))

            val regTmp = File(dir, "a.tmp").apply { writeText("{}") }
            val targetAsDir = File(dir, "target_dir").apply { mkdirs() }
            assertFalse(AtomicJsonFileStore.commitTempFileToTarget(dir, regTmp, targetAsDir))
            assertFalse(AtomicJsonFileStore.commitTempFileToTarget(dir, File(dir, "missing.tmp"), File(dir, "out.json")))
            assertFalse(AtomicJsonFileStore.commitTempFileToTarget(dir, regTmp, File(File(dir, "no_such_subdir"), "out.json")))
            regTmp.delete()

            // Verify readStreamExactBounded overflow detection & empty-stream branch via reflection
            val readExactFn = AtomicJsonFileStore::class.java.getDeclaredMethod(
                "readStreamExactBounded", java.io.InputStream::class.java, Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
            assertNull(readExactFn.invoke(AtomicJsonFileStore, ByteArrayInputStream(ByteArray(0)), 8))
            assertNull(readExactFn.invoke(AtomicJsonFileStore, ByteArrayInputStream(ByteArray(9)), 8))
            assertEquals(8, (readExactFn.invoke(AtomicJsonFileStore, ByteArrayInputStream(ByteArray(8)), 8) as ByteArray).size)

            // 2. DataNetSecurity.parseRetryAfterMs edge branches (null/blank/oversize/overflow/HTTP-date diff overflow)
            assertNull(DataNetSecurity.parseRetryAfterMs(null, 1_000L, 30_000L, 300_000L))
            assertNull(DataNetSecurity.parseRetryAfterMs("   ", 1_000L, 30_000L, 300_000L))
            assertNull(DataNetSecurity.parseRetryAfterMs("9".repeat(80), 1_000L, 30_000L, 300_000L))
            assertEquals(
                300_000L,
                DataNetSecurity.parseRetryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT", Long.MIN_VALUE + 1L, 30_000L, 300_000L)
            )
            assertEquals(300_000L, DataNetSecurity.parseRetryAfterMs("999999999999999999999999", 1_000L, 30_000L, 300_000L))

            // 3. PublicOnlySslSocketFactory custom clock equality, unpinned/non-public InetAddress peer, and immediate deadline
            val defFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val pub1 = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
            val pub2 = InetAddress.getByAddress(byteArrayOf(9, 9, 9, 9))
            val priv = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val clockF1 = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "example.com", listOf(pub1), 1_000, null) { 100L }
            val clockF2 = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "example.com", listOf(pub1), 1_000, null) { 100L }
            val plainF = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "example.com", listOf(pub1), 1_000)
            assertFalse(clockF1 == plainF)
            assertFalse(plainF == clockF1)
            assertFalse(clockF1 == clockF2)
            assertEquals(System.identityHashCode(clockF1), clockF1.hashCode())

            var closedBadRaw = false
            val badPeerSocket = object : Socket() {
                override fun getInetAddress(): InetAddress = priv
                override fun close() { closedBadRaw = true }
            }
            val badPeerFactory = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "example.com", listOf(pub1), 1_000) { _, _, _, _, _ ->
                badPeerSocket
            }
            assertThrowsIo("non-public raw peer on InetAddress overload") { badPeerFactory.createSocket(pub1, 443) }
            assertTrue("raw socket must be closed on peer rejection", closedBadRaw)

            val unpinnedPeerFactory = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "example.com", listOf(pub1), 1_000) { _, _, _, _, _ ->
                object : Socket() { override fun getInetAddress(): InetAddress = pub2 }
            }
            assertThrowsIo("unpinned raw peer on InetAddress overload") { unpinnedPeerFactory.createSocket(pub1, 443) }

            var tick = 0L
            val expiredFactory = DataNetSecurity.PublicOnlySslSocketFactory(
                defFactory, "example.com", listOf(pub1), 50, { _, _, _, _, _ -> Socket() }
            ) { tick += 100L; tick }
            assertThrowsIo("deadline exceeded before first IP") { expiredFactory.createSocket("example.com", 443) }

            // 4. NightTileTinter.executeTintPlan: strided, argb, exception -> FAILED, non-OOM Error propagates
            var ranStrided = false
            var ranArgb = false
            assertEquals(
                NightTileTinter.TintResult.TINTED,
                NightTileTinter.executeTintPlan(NightTileTinter.TintBufferPlan.RGB565_STRIDED, {}, { ranStrided = true }, {})
            )
            assertTrue(ranStrided)
            assertEquals(
                NightTileTinter.TintResult.TINTED,
                NightTileTinter.executeTintPlan(NightTileTinter.TintBufferPlan.ARGB8888_FALLBACK, {}, {}, { ranArgb = true })
            )
            assertTrue(ranArgb)
            assertEquals(
                NightTileTinter.TintResult.FAILED,
                NightTileTinter.executeTintPlan(NightTileTinter.TintBufferPlan.RGB565_PACKED, { throw IllegalStateException("bad") }, {}, {})
            )
            var propagated = false
            try {
                NightTileTinter.executeTintPlan(NightTileTinter.TintBufferPlan.RGB565_PACKED, { throw AssertionError("fatal") }, {}, {})
            } catch (_: AssertionError) {
                propagated = true
            }
            assertTrue("Non-OOM Error must propagate from executeTintPlan", propagated)

            // 5. DataNetSecurity.warn without hook and with recording hook + DataFileSecurity non-regular .tmp dir
            val seen = ArrayList<Pair<String, String>>()
            DataNetSecurity.setWarnHookForTest(null)
            DataNetSecurity.warn("TestTag", "benign msg")
            try {
                DataNetSecurity.setWarnHookForTest { tag, msg -> seen.add(tag to msg) }
                DataNetSecurity.warn("TestTag", "benign msg 2")
            } finally {
                DataNetSecurity.setWarnHookForTest(null)
            }
            assertEquals(listOf("TestTag" to "benign msg 2"), seen)

            val dirTmp = File(dir, "cfg.sub.tmp").apply { mkdirs() }
            assertEquals(0, DataFileSecurity.reapStaleTempFiles(dir, "cfg", nowEpochMs = Long.MAX_VALUE))
            assertTrue(dirTmp.isDirectory)
            dirTmp.delete()
            DataFileSecurity.fsyncDirBestEffort(null)

            // 6. DataNetSecurity scheme/userinfo/port rejection branches
            assertThrowsIo("http scheme") { DataNetSecurity.openVerifiedHttpsConnection("http://8.8.8.8/", 500, 500, "UA", "*/*") }
            assertThrowsIo("userinfo") { DataNetSecurity.openVerifiedHttpsConnection("https://user:pw@8.8.8.8/", 500, 500, "UA", "*/*") }
            assertThrowsIo("non-443 port") { DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8:8443/", 500, 500, "UA", "*/*") }
            assertThrowsIo("percent in host") { DataNetSecurity.openVerifiedHttpsConnection("https://bad%20host.example.com/", 500, 500, "UA", "*/*") }
            assertThrowsIo("InetAddress non-443") { plainF.createSocket(pub1, 8443) }
            assertThrowsIo("InetAddress unpinned") { plainF.createSocket(pub2, 443) }
            assertThrowsIo("InetAddress non-public") { plainF.createSocket(priv, 443) }
            assertThrowsIo("zero-arg createSocket") { plainF.createSocket() }
            assertFalse(plainF.equals("other"))

            // 7. AtomicJsonFileStore .bak promotion, replaceTargetViaBackup, and deleteRegularFileNoFollow
            val bakPayload = """{"ok":true}""".toByteArray()
            bak.writeBytes(bakPayload)
            assertTrue(AtomicJsonFileStore.existsOrRecoverable(target))
            assertArrayEquals(bakPayload, AtomicJsonFileStore.readBoundedRegularBytes(target, 128))
            assertTrue(target.isFile && AtomicJsonFileStore.existsOrRecoverable(target))
            val validTmp = File(dir, "valid.tmp").apply { writeBytes(bakPayload) }
            val replaceViaBak = AtomicJsonFileStore::class.java.getDeclaredMethod(
                "replaceTargetViaBackup", File::class.java, File::class.java, File::class.java, File::class.java
            ).apply { isAccessible = true }
            assertTrue(bak.mkdir())
            assertEquals(false, replaceViaBak.invoke(AtomicJsonFileStore, dir, validTmp, target, bak))
            assertTrue(bak.delete())
            bak.writeBytes(byteArrayOf(9))
            assertEquals(true, replaceViaBak.invoke(AtomicJsonFileStore, dir, validTmp, target, bak))
            assertFalse(bak.exists())
            assertArrayEquals(bakPayload, target.readBytes())
            assertFalse(AtomicJsonFileStore.deleteRegularFileNoFollow(File(dir, "nope")))
            assertFalse(AtomicJsonFileStore.deleteRegularFileNoFollow(targetAsDir))
            assertTrue(AtomicJsonFileStore.deleteRegularFileNoFollow(target))

            // 8. DataFileSecurity short/stale/future/fresh .tmp reaping + parseRetryAfterMs extra edges + DataTileGuards
            val shortTmp = File(dir, "state.json..tmp").apply { writeBytes(byteArrayOf(1)) }
            val staleTmp = File(dir, "state.json.old1.tmp").apply { writeBytes(byteArrayOf(1)) }
            val futureTmp = File(dir, "state.json.fut1.tmp").apply { writeBytes(byteArrayOf(1)) }
            val freshTmp = File(dir, "state.json.now1.tmp").apply { writeBytes(byteArrayOf(1)) }
            val nowMs = 1_700_000_000_000L
            Files.setLastModifiedTime(staleTmp.toPath(), FileTime.fromMillis(nowMs - 120_000L))
            Files.setLastModifiedTime(futureTmp.toPath(), FileTime.fromMillis(nowMs + 600_000L))
            Files.setLastModifiedTime(freshTmp.toPath(), FileTime.fromMillis(nowMs))
            assertEquals(2, DataFileSecurity.reapStaleTempFiles(dir, "state.json", nowEpochMs = nowMs))
            assertTrue(freshTmp.isFile)
            shortTmp.delete()

            assertNull(DataNetSecurity.parseRetryAfterMs("", nowMs, 1_000L, 60_000L))
            assertNull(DataNetSecurity.parseRetryAfterMs("0", nowMs, 1_000L, 60_000L))
            assertNull(DataNetSecurity.parseRetryAfterMs("not-a-date", nowMs, 1_000L, 60_000L))
            assertEquals(1_000L, DataNetSecurity.parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT", nowMs, 1_000L, 60_000L))
            assertEquals(60_000L, DataNetSecurity.parseRetryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT", Long.MIN_VALUE, 1_000L, 60_000L))
            assertFalse(DataNetSecurity.isPublicInternetAddress(InetAddress.getByName("64:ff9b::10.0.0.1")))
            assertTrue(DataNetSecurity.isPublicInternetAddress(InetAddress.getByName("64:ff9b::8.8.8.8")))

            assertFalse(DataTileGuards.isValidTileCoord(-1, 0, 0))
            assertFalse(DataTileGuards.isValidTileCoord(23, 0, 0))
            assertFalse(DataTileGuards.isValidTileCoord(2, -1, 0))
            assertFalse(DataTileGuards.isValidTileCoord(2, 4, 0))
            assertFalse(DataTileGuards.isValidTileCoord(2, 0, -1))
            assertFalse(DataTileGuards.isValidTileCoord(2, 0, 4))
            assertTrue(DataTileGuards.isValidTileCoord(2, 3, 3))
            assertFalse(DataTileGuards.shouldRecordOfflineMiss(false, 1, 1))
            assertFalse(DataTileGuards.shouldRecordOfflineMiss(true, 1, 2))
            assertTrue(DataTileGuards.shouldRecordOfflineMiss(true, 2, 2))

            // 9. RouteRepository.clearRoute cleans up both active_route.json and stale .bak
            val routeDir = File(dir, "route_bak").apply { mkdirs() }
            val routeFile = File(routeDir, "active_route.json")
            val routeBak = File(routeDir, "active_route.json.bak")
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
            val routeRepo = RouteRepository(
                filesDir = routeDir, scope = scope,
                nowMonoMs = { 10_000L }, nowEpochMs = { nowMs },
                osrmFetcher = { _, _, _, _ -> null }
            )
            try {
                kotlinx.coroutines.runBlocking {
                    routeRepo.awaitInitialRestoreForTest()
                    routeFile.writeText("{}")
                    routeBak.writeText("{}")
                    routeRepo.clearRoute()
                    kotlinx.coroutines.withTimeout(5_000L) {
                        scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
                    }
                }
                assertTrue(routeRepo.awaitPendingDeleteForTest(3_000L))
                assertFalse("active_route.json must be deleted on clearRoute", routeFile.exists())
                assertFalse("stale active_route.json.bak must also be deleted on clearRoute", routeBak.exists())
            } finally {
                routeRepo.close()
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
