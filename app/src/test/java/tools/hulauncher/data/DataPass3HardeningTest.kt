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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.MaintenanceConfig
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Pass-3 adversarial regression suite covering FIX-1..FIX-10 across `tools.hulauncher.data`. */
class DataPass3HardeningTest {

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

    private class HookedPrefs(private val onEdit: (() -> Unit)? = null) : SharedPreferences {
        private val lock = ReentrantLock()
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(data) }
        override fun getString(key: String?, defValue: String?): String? = lock.withLock { data[key] as? String ?: defValue }
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = lock.withLock { data[key] as? Int ?: defValue }
        override fun getLong(key: String?, defValue: Long): Long = lock.withLock { data[key] as? Long ?: defValue }
        override fun getFloat(key: String?, defValue: Float): Float = lock.withLock { data[key] as? Float ?: defValue }
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = lock.withLock { data[key] as? Boolean ?: defValue }
        override fun contains(key: String?): Boolean = lock.withLock { data.containsKey(key) }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor {
            onEdit?.invoke()
            return object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private val removed = HashSet<String>()
                private var clearAll = false
                override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
                override fun putStringSet(k: String?, v: MutableSet<String>?) = this
                override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
                override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
                override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
                override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
                override fun remove(k: String?) = apply { if (k != null) removed.add(k) }
                override fun clear() = apply { clearAll = true }
                override fun commit(): Boolean {
                    lock.withLock {
                        if (clearAll) data.clear()
                        removed.forEach { data.remove(it) }
                        pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                    }
                    return true
                }
                override fun apply() { commit() }
            }
        }
    }

    private class FakeContext(
        private val rootDir: File,
        private val prefs: SharedPreferences = HookedPrefs()
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(rootDir, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(rootDir, "cache").apply { mkdirs() }
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getPackageManager(): PackageManager? = null
        override fun getPackageName(): String = "tools.hulauncher.test"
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

    private fun buildSqliteHeaderBytes(size: Int, walMode: Boolean = false): ByteArray {
        val bytes = ByteArray(size.coerceAtLeast(100))
        "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        bytes[16] = 0x10; bytes[17] = 0x00 // pageSize = 4096
        bytes[18] = if (walMode) 2 else 1
        bytes[19] = if (walMode) 2 else 1
        return bytes
    }

    // --- FIX-1: BigDecimal extreme negative/positive exponent O(1) clamping ---

    @Test
    fun fix1_bigDecimalExtremeExponentsDoNotOomOrHangAcrossJsonParsers() {
        val startNs = System.nanoTime()
        assertEquals(0L, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("1e-100000000")))
        assertEquals(0L, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("-1e-999999999")))
        assertEquals(0L, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("0e-100000000")))
        assertEquals(Long.MAX_VALUE, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("1e+100000000")))
        assertEquals(Long.MIN_VALUE, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("-1e+100000000")))
        assertEquals(Long.MAX_VALUE, DataJsonSecurity.clampBigDecimalToLong(BigDecimal.valueOf(Long.MAX_VALUE)))
        assertEquals(Long.MIN_VALUE, DataJsonSecurity.clampBigDecimalToLong(BigDecimal.valueOf(Long.MIN_VALUE)))
        assertEquals(42L, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("42.999")))
        assertEquals(-42L, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("-42.999")))

        val obj = JSONObject().apply {
            put("tiny", BigDecimal("1e-100000000"))
            put("negTiny", "-1e-999999999")
            put("huge", BigDecimal("1e+100000000"))
            put("negHuge", "-1e+100000000")
        }
        assertEquals(0L, DataJsonSecurity.optSaturatedLong(obj, "tiny", -1L))
        assertEquals(0L, DataJsonSecurity.optSaturatedLong(obj, "negTiny", -1L))
        assertEquals(Long.MAX_VALUE, DataJsonSecurity.optSaturatedLong(obj, "huge", -1L))
        assertEquals(Long.MIN_VALUE, DataJsonSecurity.optSaturatedLong(obj, "negHuge", -1L))
        assertEquals(0, DataJsonSecurity.optSaturatedInt(obj, "tiny", -1))
        assertEquals(Int.MAX_VALUE, DataJsonSecurity.optSaturatedInt(obj, "huge", -1))
        val arr = JSONArray().put(BigDecimal("1e-100000000")).put(BigDecimal("1e+100000000"))
        assertEquals(0, DataJsonSecurity.optSaturatedIntAt(arr, 0, -1))
        assertEquals(Int.MAX_VALUE, DataJsonSecurity.optSaturatedIntAt(arr, 1, -1))

        val backup = SettingsBackupCodec.decode(
            """{"schemaVersion":3,"radioPresetsTenths":["1e-100000000"],"autoBrightness":{"enabled":true,"dayPercent":"1e-100000000","nightPercent":"-1e-100000000"},"maintenance":{"serviceIntervalKm":"1e+100000000","totalEngineSeconds":"1e-100000000"}}"""
        )
        assertNotNull(backup)
        assertEquals(FmRadioPresets.DEFAULTS, backup!!.radioPresetsTenths)
        assertEquals(AutoBrightnessConfig.MIN_PERCENT, backup.autoBrightness.dayPercent)
        assertEquals(AutoBrightnessConfig.MIN_PERCENT, backup.autoBrightness.nightPercent)
        assertEquals(MaintenanceConfig.MAX_INTERVAL_KM, backup.maintenanceConfig.serviceIntervalKm)
        assertEquals(0L, backup.totalEngineSeconds)
        val weather = WeatherRepository.parseOpenMeteoJson(
            """{"current":{"temperature_2m":-5.0,"apparent_temperature":-8.0,"wind_speed_10m":12.0,"weather_code":"1e-100000000"},"daily":{"temperature_2m_min":[-10.0],"temperature_2m_max":[-2.0]}}""",
            updatedAtMs = 1_700_000_000_000L
        )
        assertNotNull(weather)
        assertEquals(0, weather?.wmoCode)

        val routeJson = JSONObject().apply {
            put("schemaVersion", 1)
            put("label", "Test")
            put("destLat", 55.355); put("destLon", 86.096)
            put("polyline", "_p~iF~ps|U_ulLnnqC_mqNvxq`@")
            put("totalDistMeters", 1000.0)
            put("etaSeconds", 120)
            put("progressSegmentIndex", "1e-100000000")
            put("updatedAtMs", "1e+100000000")
        }
        val decodedRoute = RouteRepository.decodeRouteJson(routeJson.toString())
        assertNotNull(decodedRoute)
        assertEquals(0, decodedRoute?.progressSegmentIndex)
        assertEquals(Long.MAX_VALUE, decodedRoute?.updatedAtMs)

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue("Extreme exponent clamping must complete in O(1), took ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    // --- FIX-2: NightTileTinter RGB_565 stride-padded tinting ---

    @Test
    fun fix2_nightTileTinter_stridePaddedRgb565TintsPixelsOnlyAndLeavesPaddingUntouched() {
        val width = 5
        val height = 4
        val rowShorts = 8
        val sentinel = 0x5A5A.toShort()
        val buf = ShortArray(height * rowShorts) { sentinel }
        for (y in 0 until height) {
            for (x in 0 until width) {
                buf[y * rowShorts + x] = ((y * 37 + x * 13 + 0x1234) and 0xFFFF).toShort()
            }
        }
        val orig = buf.copyOf()

        NightTileTinter.tintRgb565BufferWithStride(buf, width, height, rowShorts)

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * rowShorts + x
                assertEquals(
                    "Pixel ($x,$y) must match LUT",
                    NightTileTinter.tintRgb565Pixel(orig[idx].toInt() and 0xFFFF),
                    buf[idx]
                )
            }
            for (pad in width until rowShorts) {
                assertEquals(
                    "Padding ($pad,$y) must remain untouched",
                    sentinel,
                    buf[y * rowShorts + pad]
                )
            }
        }

        // Degenerate / invalid args no-op cleanly
        val small = shortArrayOf(0x1111, 0x2222)
        NightTileTinter.tintRgb565BufferWithStride(small, 2, 2, 2)
        assertEquals(0x1111.toShort(), small[0])
        NightTileTinter.tintRgb565BufferWithStride(small, 0, 1, 1)
        NightTileTinter.tintRgb565BufferWithStride(small, 2, 1, 1)
    }

    // --- FIX-3: TileDiskCache emergency prune, scan-cap 15% evict, UUID tmp, NOFOLLOW deleteCorrupt ---

    @Test
    fun fix3_tileDiskCache_emergencyPruneScanCapEvictionUuidTmpAndDeleteCorruptSafety() {
        val root = Files.createTempDirectory("lacetti-fix3-cache").toFile()
        val outside = Files.createTempDirectory("lacetti-fix3-outside").toFile()
        try {
            // 1. Scan-cap bypass fix: entries.size >= maxScanFiles with totalBytes <= maxBytes evicts oldest 15%
            val scanRoot = File(root, "scan").apply { mkdirs() }
            val tileDir = File(scanRoot, "10/1").apply { mkdirs() }
            val baseTime = 1_700_000_000_000L
            for (i in 0 until 20) {
                val f = File(tileDir, "$i.png").apply { writeBytes(ByteArray(128)) }
                Files.setLastModifiedTime(f.toPath(), FileTime.fromMillis(baseTime + i * 1_000L))
            }
            // Under cap & under maxBytes -> 0 deleted
            assertEquals(0, TileDiskCache.pruneDirectory(scanRoot, maxBytes = 10_000_000L, maxScanFiles = 25))
            // At/over cap (20 >= 20) even though totalBytes (2560) <= maxBytes (10M) -> evicts oldest 15% (3 files)
            val evicted = TileDiskCache.pruneDirectory(scanRoot, maxBytes = 10_000_000L, maxScanFiles = 20)
            assertEquals(3, evicted)
            assertFalse("Oldest tile 0 must be evicted", File(tileDir, "0.png").exists())
            assertFalse("Oldest tile 1 must be evicted", File(tileDir, "1.png").exists())
            assertFalse("Oldest tile 2 must be evicted", File(tileDir, "2.png").exists())
            assertTrue("Newest tile 19 must remain", File(tileDir, "19.png").exists())

            // 2. Emergency prune when usableSpace < minFreeDiskBytes + 30s cooldown
            val emergencyRoot = File(root, "emerg").apply { mkdirs() }
            val clock = AtomicLong(100_000L)
            val cache = TileDiskCache(
                appContext = FakeContext(emergencyRoot),
                nowMonoMs = { clock.get() },
                usableSpaceProvider = { 100_000L },
                minFreeDiskBytes = 50_000L,
                maxPruneScanFiles = 100
            )
            cache.init()
            val payload = ByteArray(1_024) { 0x2A }
            val tilesDir = File(emergencyRoot, "cache/map_tiles/8/10")
            for (y in 0 until 5) {
                assertTrue(cache.writeAtomic(8, 10, y, payload))
                Files.setLastModifiedTime(File(tilesDir, "$y.png").toPath(), FileTime.fromMillis(baseTime + y * 1_000L))
            }
            assertTrue("TileDiskCache must write under cache/map_tiles/8/10", tilesDir.isDirectory)
            assertEquals(5, tilesDir.listFiles { f -> f.name.endsWith(".png") }?.size ?: 0)

            // Simulate low free space (48_000 < 50_000 -> deficit 2_000): emergency prune deletes 2 oldest tiles (0.png, 1.png)
            val lowThresholdCount = AtomicInteger(3)
            val dynamicCache = TileDiskCache(
                appContext = FakeContext(emergencyRoot),
                nowMonoMs = { clock.get() },
                usableSpaceProvider = {
                    val count = tilesDir.listFiles { f -> f.name.endsWith(".png") }?.size ?: 0
                    if (count <= lowThresholdCount.get()) 60_000L else 48_000L
                },
                minFreeDiskBytes = 50_000L,
                maxPruneScanFiles = 100
            )
            dynamicCache.init()
            assertTrue("Write must succeed after emergency prune reclaims deficit", dynamicCache.writeAtomic(8, 10, 99, payload))
            assertFalse("Emergency prune must delete oldest tile 0.png", File(tilesDir, "0.png").exists())
            assertFalse("Emergency prune must delete 2nd oldest tile 1.png", File(tilesDir, "1.png").exists())
            assertTrue("New tile 99.png must exist", File(tilesDir, "99.png").isFile)
            assertEquals(4, tilesDir.listFiles { f -> f.name.endsWith(".png") }?.size ?: 0)

            // 30s cooldown: 5s later (still 4 tiles > threshold 3 -> 48_000 < 50_000) emergency prune is skipped and write fails closed
            clock.addAndGet(5_000L)
            assertFalse("Within 30s cooldown emergency prune must not re-run", dynamicCache.writeAtomic(8, 10, 100, payload))
            assertEquals(4, tilesDir.listFiles { f -> f.name.endsWith(".png") }?.size ?: 0)

            // After >= 30s cooldown: emergency prune runs again, deletes oldest tiles (2.png, 3.png), and write succeeds
            clock.addAndGet(TileDiskCache.EMERGENCY_PRUNE_COOLDOWN_MS)
            lowThresholdCount.set(2)
            assertTrue("After 30s cooldown emergency prune must reclaim space and allow write", dynamicCache.writeAtomic(8, 10, 100, payload))
            assertFalse("2nd emergency prune must evict oldest remaining tile 2.png", File(tilesDir, "2.png").exists())
            assertTrue("Tile 100.png must exist after post-cooldown prune", File(tilesDir, "100.png").isFile)

            // 3. UUID temp naming never collides with pre-existing .1.tmp
            val tmpA = DataFileSecurity.uniqueTempFile(tilesDir, "5.png")
            val tmpB = DataFileSecurity.uniqueTempFile(tilesDir, "5.png")
            assertNotEquals(tmpA.name, tmpB.name)

            // 4. deleteCorrupt removes real existing file and refuses symlinks (NOFOLLOW)
            assertTrue(dynamicCache.deleteCorrupt(8, 10, 100))
            assertFalse(File(tilesDir, "100.png").exists())
            assertFalse(dynamicCache.deleteCorrupt(-1, 0, 0))
            val victim = File(outside, "victim.png").apply { writeBytes(payload) }
            val symTile = File(tilesDir, "77.png")
            assertTrue("Parent dir cache/map_tiles/8/10 must exist before symlink check", tilesDir.isDirectory)
            if (runCatching { Files.createSymbolicLink(symTile.toPath(), victim.toPath()); true }.getOrDefault(false)) {
                assertFalse("deleteCorrupt must refuse symlink tile", dynamicCache.deleteCorrupt(8, 10, 77))
                assertTrue("Symlink target must remain intact", victim.exists())
            }
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    // --- FIX-4: OsmTileBackoffGate Wi-Fi->4G token handoff & captive portal classification ---

    @Test
    fun fix4_osmTileBackoffGate_networkTokenHandoffAndHttpStatusClassification() {
        val gate = OsmTileBackoffGate()
        gate.setInitialOnline(true, networkToken = 100L)
        val connEpoch0 = gate.currentConnectivityEpoch()

        // Client-error backoff on Wi-Fi (token 100)
        gate.recordClientError(nowMonoMs = 1_000L, startConnectivityEpoch = connEpoch0)
        assertTrue(gate.isBackedOff(2_000L))

        // Same token snapshot does NOT clear backoff
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 2_500L, networkToken = 100L))
        assertTrue(gate.isBackedOff(2_600L))

        // Wi-Fi (100) -> 4G (200) handoff clears client-error backoff & bumps epoch
        assertTrue(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 3_000L, networkToken = 200L))
        assertFalse(gate.isBackedOff(3_001L))
        assertTrue(gate.currentConnectivityEpoch() > connEpoch0)

        // Rate-limit (429) backoff is PRESERVED across 4G (200) -> Wi-Fi (300) handoff
        gate.recordRateLimit(retryAfterHeader = "60", nowMonoMs = 4_000L)
        assertTrue(gate.isBackedOff(5_000L))
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 5_000L, networkToken = 300L))
        assertTrue("429 Retry-After window must survive network handoff", gate.isBackedOff(5_001L))

        // Captive portal / proxy / 5xx status classification (404 excluded!)
        assertTrue(OsmTileHttpClient.isBackoffableHttpStatus(302))
        assertTrue(OsmTileHttpClient.isBackoffableHttpStatus(307))
        assertTrue(OsmTileHttpClient.isBackoffableHttpStatus(403))
        assertTrue(OsmTileHttpClient.isBackoffableHttpStatus(500))
        assertTrue(OsmTileHttpClient.isBackoffableHttpStatus(502))
        assertFalse(OsmTileHttpClient.isBackoffableHttpStatus(404))
        assertFalse(OsmTileHttpClient.isBackoffableHttpStatus(429))
        assertFalse(OsmTileHttpClient.isBackoffableHttpStatus(503))
        assertTrue(OsmTileHttpClient.shouldTriggerClientBackoff(sawBackoffableFailure = true, sawNotFound = false))
        assertFalse(OsmTileHttpClient.shouldTriggerClientBackoff(sawBackoffableFailure = true, sawNotFound = true))
        assertFalse(OsmTileHttpClient.shouldTriggerClientBackoff(sawBackoffableFailure = false, sawNotFound = false))
    }

    // --- FIX-5: MbtilesReader isCorrupt & MbtilesStorage corrupt recovery + external header validation ---

    @Test
    fun fix5_mbtilesReaderAndStorage_corruptReextractFailedExtractGuardAndWalReject() {
        val root = Files.createTempDirectory("lacetti-fix5-mbtiles").toFile()
        try {
            // 1. MbtilesReader latches isCorrupt on invalid header & clears on resetFailure
            val badFile = File(root, "bad.mbtiles").apply { writeBytes(ByteArray(256) { 0x7F }) }
            val reader = MbtilesReader(badFile, isExternal = false)
            assertNull(reader.getTile(10, 1, 1))
            assertTrue("Corrupt header must latch isCorrupt", reader.isCorrupt)
            assertFalse(reader.isAvailable)
            reader.resetFailure()
            assertFalse("resetFailure must clear isCorrupt", reader.isCorrupt)
            reader.close()

            // 2. MbtilesStorage.mountEmbedded triggers re-extract on corrupt header even if stamp & size match
            val ctx = FakeContext(root)
            val mapDir = File(ctx.filesDir, "map").apply { mkdirs() }
            val targetDb = File(mapDir, "siberia_base_v3.mbtiles")
            val stampFile = File(mapDir, "siberia_base_v3.stamp")
            val validBytes = buildSqliteHeaderBytes(110_000, walMode = false)
            targetDb.writeBytes(ByteArray(110_000) { 0x11 }) // corrupt bytes, matching size!
            stampFile.writeText("v3:110000")

            val extractCalls = AtomicInteger(0)
            val failStorage = MbtilesStorage(
                appContext = ctx,
                assetSizeProvider = { 110_000L },
                assetCopier = { tmp, markCreated ->
                    extractCalls.incrementAndGet()
                    tmp.writeBytes(ByteArray(110_000) { 0x22 }) // still corrupt -> fails header check!
                    markCreated()
                }
            )
            failStorage.mountEmbedded(forceReprobe = false)
            assertEquals(1, extractCalls.get())
            assertFalse("Failed extract must NOT mount corrupt DB", failStorage.isEmbeddedAvailable)
            failStorage.close()

            val okStorage = MbtilesStorage(
                appContext = ctx,
                assetSizeProvider = { 110_000L },
                assetCopier = { tmp, markCreated ->
                    extractCalls.incrementAndGet()
                    tmp.writeBytes(validBytes)
                    markCreated()
                }
            )
            okStorage.mountEmbedded(forceReprobe = false)
            assertEquals(2, extractCalls.get())
            assertTrue("Valid re-extract must mount embedded DB", okStorage.isEmbeddedAvailable)
            okStorage.close()

            // 3. probeExternal rejects corrupt & WAL-mode archives and accepts valid rollback-journal MBTiles archive
            val extCorrupt = File(root, "ext_corrupt.mbtiles").apply { writeBytes(ByteArray(256)) }
            val extWal = File(root, "ext_wal.mbtiles").apply { writeBytes(buildSqliteHeaderBytes(4096, walMode = true)) }
            val extOk = File(root, "ext_ok.mbtiles")
            java.sql.DriverManager.getConnection("jdbc:sqlite:${extOk.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode = DELETE")
                    st.execute("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)")
                    st.execute("CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)")
                    st.execute("CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)")
                }
            }
            val schemaValidator: (File) -> Boolean = { dbFile ->
                runCatching {
                    java.sql.DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
                        val rows = ArrayList<MbtilesReader.MasterRow>()
                        c.createStatement().use { st ->
                            st.executeQuery("SELECT type, name, tbl_name, sql FROM sqlite_master").use { rs ->
                                while (rs.next()) {
                                    rows.add(MbtilesReader.MasterRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                                }
                            }
                        }
                        MbtilesReader.validateExternalMasterRows(rows)
                    }
                }.getOrDefault(false)
            }

            val extBadStorage = MbtilesStorage(
                ctx,
                externalCandidatesProvider = { listOf(extCorrupt, extWal) },
                externalArchiveValidator = schemaValidator
            )
            extBadStorage.probeExternal(forceReprobe = true)
            assertFalse("Corrupt and WAL external archives must be rejected", extBadStorage.isExternalAvailable)
            extBadStorage.close()

            val extOkStorage = MbtilesStorage(
                ctx,
                externalCandidatesProvider = { listOf(extCorrupt, extWal, extOk) },
                externalArchiveValidator = schemaValidator
            )
            extOkStorage.probeExternal(forceReprobe = true)
            assertTrue("Valid rollback-journal external archive must mount", extOkStorage.isExternalAvailable)
            extOkStorage.close()
        } finally {
            root.deleteRecursively()
        }
    }

    // --- FIX-6: RouteRepository lock-free fsync, orphan .tmp reaping, OSRM exponential backoff ---

    @Test
    fun fix6_routeRepository_clearRouteDoesNotBlockOnFsyncAndStaleTmpIsReaped() {
        val dir = Files.createTempDirectory("lacetti-fix6-sync").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val staleTmp = File(dir, "active_route.json.deadbeef12345678.tmp").apply { writeText("old") }
            val futureTmp = File(dir, "active_route.json.feedface12345678.tmp").apply { writeText("skew") }
            val freshTmp = File(dir, "active_route.json.fresh1234567890a.tmp").apply { writeText("fresh") }
            val nowMs = System.currentTimeMillis()
            Files.setLastModifiedTime(staleTmp.toPath(), FileTime.fromMillis(nowMs - 120_000L))
            Files.setLastModifiedTime(futureTmp.toPath(), FileTime.fromMillis(nowMs + 600_000L))

            val enteredBeforeSync = CountDownLatch(1)
            val allowSyncToProceed = CountDownLatch(1)
            val coords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.0960)
            val repo = RouteRepository(
                filesDir = dir,
                scope = scope,
                nowMonoMs = { 10_000L },
                nowEpochMs = { nowMs },
                osrmFetcher = { _, _, _, _ -> OsrmRouteParsed(coords, 1_000.0, 90) },
                onBeforeTempSync = {
                    enteredBeforeSync.countDown()
                    allowSyncToProceed.await(5, TimeUnit.SECONDS)
                }
            )
            try {
                assertTrue(repo.ingestSharedTarget("https://yandex.ru/maps/?pt=86.096,55.355", 55.355, 86.080))
                assertTrue("Worker must reach pre-fsync hook", enteredBeforeSync.await(3, TimeUnit.SECONDS))

                // clearRoute() acquires fileIoLock — MUST finish immediately while fsync is blocked!
                val clearFinished = CountDownLatch(1)
                Thread {
                    repo.clearRoute()
                    clearFinished.countDown()
                }.start()
                assertTrue("clearRoute must NOT stall behind temp fsync", clearFinished.await(1, TimeUnit.SECONDS))

                allowSyncToProceed.countDown()
                awaitScopeIdle(rootJob)
                assertTrue(repo.awaitPendingDeleteForTest())
                assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
                assertFalse("Cancelled generation must not resurrect active_route.json", File(dir, "active_route.json").exists())
                assertFalse("Stale orphan .tmp (>60s) must be reaped", staleTmp.exists())
                assertFalse("Future-skewed .tmp (>5m) must be reaped", futureTmp.exists())
                assertTrue("Fresh .tmp must remain untouched", freshTmp.exists())
            } finally {
                allowSyncToProceed.countDown()
                repo.close()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun fix6_routeRepository_sameGenUpgradeNeverOverwrittenBySlowFallbackFsync() {
        val dir = Files.createTempDirectory("lacetti-fix6-samegen").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val clock = AtomicLong(10_000L)
            val allowOsrm = AtomicBoolean(false)
            val syncCalls = AtomicInteger(0)
            val fallbackSyncEntered = CountDownLatch(1)
            val allowFallbackSync = CountDownLatch(1)
            val fallbackSyncExited = CountDownLatch(1)
            val upgradedCoords = doubleArrayOf(55.3550, 86.0810, 55.3560, 86.0880, 55.3550, 86.0960)
            val repo = RouteRepository(
                filesDir = dir,
                scope = scope,
                nowMonoMs = { clock.get() },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ ->
                    if (allowOsrm.get()) OsrmRouteParsed(upgradedCoords, 1_450.0, 95) else null
                },
                onBeforeTempSync = {
                    if (syncCalls.incrementAndGet() == 1) {
                        fallbackSyncEntered.countDown()
                        allowFallbackSync.await(5, TimeUnit.SECONDS)
                        fallbackSyncExited.countDown()
                    }
                }
            )
            try {
                runBlocking { withTimeout(5_000L) { repo.awaitInitialRestoreForTest() } }
                // 1. Offline fallback S1 commits in gen=1, pauses inside writePersistedRoute BEFORE fsync
                assertTrue(repo.ingestSharedTarget("https://yandex.ru/maps/?pt=86.096,55.355", 55.355, 86.080))
                assertTrue("Fallback write S1 must pause before fsync", fallbackSyncEntered.await(3, TimeUnit.SECONDS))
                val s1Job = rootJob.children.single()

                // 2. Same-generation OSRM upgrade S2 (via onLocationFix) commits & persists while S1 is paused!
                allowOsrm.set(true)
                clock.set(45_000L)
                repo.onLocationFix(55.3550, 86.0810, 45_000L)
                runBlocking {
                    withTimeout(5_000L) {
                        repo.activeRoute.first { it is ActiveRouteState.Active && !it.isOfflineFallback && it.etaSeconds == 95 }
                        rootJob.children.filter { it !== s1Job }.forEach { it.join() }
                    }
                }
                val routeFile = File(dir, "active_route.json")
                val decodedS2 = if (routeFile.isFile) RouteRepository.decodeRouteJson(routeFile.readText()) else null
                assertTrue(
                    "Upgraded OSRM route S2 must persist while S1 is stalled",
                    decodedS2 != null && !decodedS2.isOfflineFallback && decodedS2.etaSeconds == 95
                )

                // 3. Unblock slow S1 fsync; persistVersion check under fileIoLock MUST drop stale S1!
                allowFallbackSync.countDown()
                assertTrue(fallbackSyncExited.await(3, TimeUnit.SECONDS))
                awaitScopeIdle(rootJob)
                val persisted = RouteRepository.decodeRouteJson(routeFile.readText())
                assertNotNull(persisted)
                assertFalse("Stale offline fallback S1 must NOT overwrite upgraded OSRM route S2", persisted!!.isOfflineFallback)
                assertEquals(95, persisted.etaSeconds)
            } finally {
                allowFallbackSync.countDown()
                repo.close()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun fix6_routeRepository_osrmExponentialBackoffAndResetOnSuccess() {
        val dir = Files.createTempDirectory("lacetti-fix6-backoff").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val clock = AtomicLong(10_000L)
            val calls = AtomicInteger(0)
            val shouldSucceed = AtomicBoolean(false)
            val coords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.0960)
            val repo = RouteRepository(
                filesDir = dir,
                scope = scope,
                nowMonoMs = { clock.get() },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ ->
                    calls.incrementAndGet()
                    if (shouldSucceed.get()) OsrmRouteParsed(coords, 1_000.0, 90) else null
                }
            )
            try {
                // Attempt 1 at t=10_000 fails -> offline fallback, backoff = 30s (until 40_000)
                assertTrue(repo.ingestSharedTarget("https://yandex.ru/maps/?pt=86.096,55.355", 55.355, 86.080))
                awaitScopeIdle(rootJob)
                val s1 = repo.activeRoute.value
                assertTrue(s1 is ActiveRouteState.Active && s1.isOfflineFallback && calls.get() == 1)

                // t=39_000 (< 40_000): still backed off
                clock.set(39_000L); repo.onLocationFix(55.3550, 86.0810, 39_000L)
                awaitScopeIdle(rootJob); assertEquals(1, calls.get())

                // t=40_000: Attempt 2 fails -> backoff = 60s (until 100_000)
                clock.set(40_000L); repo.onLocationFix(55.3550, 86.0812, 40_000L)
                awaitScopeIdle(rootJob); assertEquals(2, calls.get())

                // t=75_000 (35s later, past 30s cooldown but inside 60s backoff): skipped!
                clock.set(75_000L); repo.onLocationFix(55.3550, 86.0814, 75_000L)
                awaitScopeIdle(rootJob); assertEquals(2, calls.get())

                // t=100_000: Attempt 3 fails -> backoff = 120s (until 220_000)
                clock.set(100_000L); repo.onLocationFix(55.3550, 86.0816, 100_000L)
                awaitScopeIdle(rootJob); assertEquals(3, calls.get())

                // t=219_000: inside 120s backoff -> skipped
                clock.set(219_000L); repo.onLocationFix(55.3550, 86.0818, 219_000L)
                awaitScopeIdle(rootJob); assertEquals(3, calls.get())

                // t=220_000: Attempt 4 fails -> backoff capped at 300s (until 520_000)
                clock.set(220_000L); repo.onLocationFix(55.3550, 86.0820, 220_000L)
                awaitScopeIdle(rootJob); assertEquals(4, calls.get())

                // t=519_000: inside 300s backoff -> skipped
                clock.set(519_000L); repo.onLocationFix(55.3550, 86.0822, 519_000L)
                awaitScopeIdle(rootJob); assertEquals(4, calls.get())

                // t=520_000: OSRM succeeds -> upgrades route & resets backoff!
                shouldSucceed.set(true)
                clock.set(520_000L); repo.onLocationFix(55.3550, 86.0824, 520_000L)
                awaitScopeIdle(rootJob)
                val sFinal = repo.activeRoute.value
                assertTrue(sFinal is ActiveRouteState.Active && !sFinal.isOfflineFallback && calls.get() == 5)
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    // --- FIX-7: AppCatalogRepository reload retry, pinnedSet cap, onTrimMemory bump, safe catch ---

    @Test
    fun fix7_appCatalog_reloadRetryPinnedCapTrimRevisionAndErrorRethrow() {
        val root = Files.createTempDirectory("lacetti-fix7-apps").toFile()
        try {
            val attempts = AtomicInteger(0)
            val fakeBitmap = FakeImageBitmap()
            val repo = AppCatalogRepository(
                context = FakeContext(root),
                appListLoader = {
                    val n = attempts.incrementAndGet()
                    if (n <= 2) throw RuntimeException("Transient PM IPC failure #$n")
                    listOf(AppCatalogEntryRaw("ru.yandex.yandexnavi") { "Yandex Navi" })
                },
                iconLoader = { LoadedIconResult(fakeBitmap, byteSize = 16_384) },
                reloadRetryDelayMs = 5L
            )
            try {
                repo.reloadApps()
                awaitAppCatalogIdle(repo)
                assertTrue(
                    "reloadApps must recover after transient PM exceptions",
                    repo.loadedOnce.value && repo.apps.value.size == 1 && attempts.get() == 3
                )
                assertEquals("ru.yandex.yandexnavi", repo.apps.value.first().packageName)

                // pinnedSet capped at MAX_PINNED_ICONS (32)
                val manyPkgs = (1..50).map { "com.example.app$it" }
                repo.updatePinnedSet(manyPkgs)
                assertEquals(AppCatalogRepository.MAX_PINNED_ICONS, repo.pinnedSetSize())

                // Pre-load a pinned icon + unpinned icon, then trigger onTrimMemory + foreground resume
                repo.getIcon("com.example.app1")
                repo.getIcon("com.example.unpinned")
                awaitAppCatalogIdle(repo)
                assertTrue(repo.isPinnedIconCached("com.example.app1") && repo.isLruIconCached("com.example.unpinned"))
                val revBefore = repo.iconRevision.value
                repo.onTrimMemory()
                assertTrue("Pinned icon must survive onTrimMemory", repo.isPinnedIconCached("com.example.app1"))
                assertFalse("Unpinned LRU icon must be evicted on onTrimMemory", repo.isLruIconCached("com.example.unpinned"))
                repo.onForegroundResume()
                assertTrue(
                    "onForegroundResume after onTrimMemory must bump iconRevision for foreground refresh",
                    repo.iconRevision.value > revBefore
                )

                // isPackageInstalledEnabled catches Exception, returns false on NameNotFound, rethrows Error & Cancellation
                assertFalse(repo.evaluatePackageInstalledEnabled("missing.pkg") {
                    throw PackageManager.NameNotFoundException("missing")
                })
                assertTrue(repo.evaluatePackageInstalledEnabled("transient.pkg") {
                    throw RuntimeException("binder timeout")
                })
                var caughtError = false
                try {
                    repo.evaluatePackageInstalledEnabled("fatal.pkg") { throw AssertionError("fatal jvm error") }
                } catch (_: AssertionError) {
                    caughtError = true
                }
                assertTrue("Error must NOT be swallowed by isPackageInstalledEnabled", caughtError)

                var caughtCancel = false
                try {
                    repo.evaluatePackageInstalledEnabled("cancel.pkg") { throw CancellationException("cancelled") }
                } catch (_: CancellationException) {
                    caughtCancel = true
                }
                assertTrue("CancellationException must be rethrown", caughtCancel)
            } finally {
                repo.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // --- FIX-8: WeatherRepository saveWeather outside lifecycleLock & SettingsBackupCodec stale .tmp reap ---

    @Test
    fun fix8_weatherRepository_saveWeatherRunsOutsideLifecycleLock() {
        val root = Files.createTempDirectory("lacetti-fix8-weather").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val enteredSave = CountDownLatch(1)
            val allowSave = CountDownLatch(1)
            val hookEnabled = AtomicBoolean(false)
            val prefs = HookedPrefs(onEdit = {
                if (hookEnabled.compareAndSet(true, false)) {
                    enteredSave.countDown()
                    allowSave.await(5, TimeUnit.SECONDS)
                }
            })
            val store = PrefsStore(FakeContext(root, prefs))
            val validBody = """{"current":{"temperature_2m":-4.0,"apparent_temperature":-7.0,"wind_speed_10m":10.0,"weather_code":1,"relative_humidity_2m":65,"surface_pressure":1013.0},"daily":{"temperature_2m_min":[-9.0],"temperature_2m_max":[-1.0]}}"""
            val repo = WeatherRepository(
                context = null,
                prefsStore = store,
                scope = scope,
                nowWallMs = { 1_700_000_000_000L },
                nowMonoMs = { 50_000L },
                isOnlineOverride = { true },
                bodyFetcher = { validBody }
            )
            try {
                hookEnabled.set(true)
                repo.refreshIfStale(55.354968, 86.087314, force = true)
                assertTrue("Weather fetch must enter prefsStore.saveWeather", enteredSave.await(3, TimeUnit.SECONDS))

                // If saveWeather held lifecycleLock, close() on another thread would deadlock until allowSave!
                val closeDone = CountDownLatch(1)
                Thread {
                    repo.close()
                    closeDone.countDown()
                }.start()
                assertTrue("close() must NOT deadlock while saveWeather holds PrefsStore lock", closeDone.await(1, TimeUnit.SECONDS))
                allowSave.countDown()
            } finally {
                allowSave.countDown()
                repo.close()
            }
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun fix8_settingsBackupCodec_reapsStaleTempFilesAndPreservesSymlinkGuard() {
        val dir = Files.createTempDirectory("lacetti-fix8-backup").toFile()
        val outside = Files.createTempDirectory("lacetti-fix8-outside").toFile()
        try {
            val backupFile = File(dir, "backup.json")
            val staleTmp = File(dir, "backup.json.1122334455667788.tmp").apply { writeText("stale") }
            val futureTmp = File(dir, "backup.json.aabbccddeeff0011.tmp").apply { writeText("future") }
            val freshTmp = File(dir, "backup.json.fresh00112233445.tmp").apply { writeText("fresh") }
            val now = System.currentTimeMillis()
            Files.setLastModifiedTime(staleTmp.toPath(), FileTime.fromMillis(now - 120_000L))
            Files.setLastModifiedTime(futureTmp.toPath(), FileTime.fromMillis(now + 600_000L))

            val snap = SettingsBackupCodec.decode("""{"schemaVersion":3,"vehicleName":"Lacetti"}""")
            assertNotNull(snap)
            assertTrue(SettingsBackupCodec.writeAtomic(backupFile, snap!!))
            assertFalse("Stale backup.json.*.tmp must be reaped", staleTmp.exists())
            assertFalse("Future-skewed backup.json.*.tmp must be reaped", futureTmp.exists())
            assertTrue("Fresh backup.json.*.tmp must remain intact", freshTmp.exists())

            // Legacy backup.json.tmp symlink guard remains strictly fail-closed
            val targetOutside = File(outside, "secret.txt").apply { writeText("keep") }
            val symLegacyTmp = File(dir, "backup.json.tmp")
            if (runCatching { Files.createSymbolicLink(symLegacyTmp.toPath(), targetOutside.toPath()); true }.getOrDefault(false)) {
                assertFalse("Symlink at backup.json.tmp must fail closed", SettingsBackupCodec.writeAtomic(backupFile, snap))
                assertEquals("keep", targetOutside.readText())
            }
        } finally {
            dir.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    // --- FIX-10: Acyclic alias & shared guard invariants ---

    @Test
    fun fix10_deslopSharedGuardsAndAliasesRemainConsistent() {
        assertEquals(DataNetSecurity.DEFAULT_USER_AGENT, TileRepository.APP_USER_AGENT)
        assertEquals(DataNetSecurity.DEFAULT_USER_AGENT, WeatherRepository.APP_USER_AGENT)
        assertEquals(DataTileGuards.isValidTileCoord(10, 512, 512), TileRepository.isValidTileCoord(10, 512, 512))
        assertEquals(DataTileGuards.isValidTileCoord(10, 1024, 0), TileRepository.isValidTileCoord(10, 1024, 0))
        assertEquals(
            DataTileGuards.shouldRecordOfflineMiss(true, 2, 2),
            TileRepository.shouldRecordOfflineMiss(true, 2, 2)
        )
        val raw = WeatherInfo(
            tempC = 200, feelsLikeC = -200, minC = 30, maxC = -10, windKmh = 999,
            wmoCode = 1, conditionRu = "\u202EЯсно", iconSymbol = "☀", updatedAtMs = 100L,
            humidityPercent = 150, pressureMmHg = 500
        )
        assertEquals(WeatherInfo.sanitizeWeatherInfo(raw), WeatherRepository.sanitizeWeatherInfo(raw))
    }
}
