package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Rect
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileKey
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Runtime orchestrator & multi-threaded concurrency tests for [TileRepository],
 * [TilePaletteGate], [TileMissGuard], [TileDiskCache], and [MbtilesStorage].
 */
class TileRepositoryRuntimeTest {

    private class FakeTileContext(private val rootDir: File) : ContextWrapper(null) {
        private val filesSubDir = File(rootDir, "files").apply { mkdirs() }
        private val cacheSubDir = File(rootDir, "cache").apply { mkdirs() }
        private val noBackupSubDir = File(rootDir, "no_backup").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesSubDir
        override fun getCacheDir(): File = cacheSubDir
        override fun getNoBackupFilesDir(): File = noBackupSubDir
        override fun getSystemService(name: String): Any? = null
    }

    private fun newStubBitmap(): Bitmap =
        Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun buildPng256(fillByte: Byte = 0x11): ByteArray {
        val out = java.io.ByteArrayOutputStream(600)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun writeChunk(type: String, data: ByteArray) {
            val len = data.size
            out.write((len ushr 24) and 0xFF); out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF); out.write(len and 0xFF)
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            out.write(typeBytes); out.write(data)
            val crc = java.util.zip.CRC32().apply { update(typeBytes); update(data) }.value
            out.write(((crc ushr 24) and 0xFF).toInt()); out.write(((crc ushr 16) and 0xFF).toInt())
            out.write(((crc ushr 8) and 0xFF).toInt()); out.write((crc and 0xFF).toInt())
        }
        writeChunk("IHDR", byteArrayOf(0, 0, 1, 0, 0, 0, 1, 0, 8, 2, 0, 0, 0))
        writeChunk("IDAT", ByteArray(512) { fillByte }.apply { this[0] = 0x78; this[1] = 0x9C.toByte() })
        writeChunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun buildVp8Webp256(): ByteArray {
        val out = ByteArray(64)
        "RIFF".forEachIndexed { i, c -> out[i] = c.code.toByte() }
        out[4] = 56; "WEBP".forEachIndexed { i, c -> out[8 + i] = c.code.toByte() }
        "VP8 ".forEachIndexed { i, c -> out[12 + i] = c.code.toByte() }
        out[16] = 44; out[20] = 0x00; out[23] = 0x9D.toByte(); out[24] = 0x01; out[25] = 0x2A
        out[26] = 0x00; out[27] = 0x01; out[28] = 0x00; out[29] = 0x01
        return out
    }

    @Test
    fun fiveTierPrecedence_andAncestorCropMathAcrossZoom6To18() {
        // Verify exact enum tier ordering: External -> DiskCache -> Embedded -> Online -> Ancestor
        assertEquals(
            listOf(
                TileSourceTier.EXTERNAL_MBTILES,
                TileSourceTier.DISK_CACHE,
                TileSourceTier.EMBEDDED_SIBERIA,
                TileSourceTier.ONLINE_OSM,
                TileSourceTier.ANCESTOR_FALLBACK
            ),
            TileSourceTier.entries
        )

        // Verify real Tier-1 external MBTiles staging + Tier-2 disk cache read/write + key packing round-trip
        val rootDir = Files.createTempDirectory("lacetti-tile-5tier").toFile()
        try {
            val ctx = FakeTileContext(rootDir)
            val extDb = File(rootDir, "ext.mbtiles")
            val pngTile = buildPng256(0x42)
            DriverManager.getConnection("jdbc:sqlite:${extDb.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode = DELETE")
                    st.execute("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)")
                    st.execute("CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row))")
                }
                conn.prepareStatement("INSERT INTO tiles VALUES (12, 3028, 1280, ?)").use { ps ->
                    ps.setBytes(1, pngTile); ps.executeUpdate()
                }
            }

            // Tier 1: MbtilesStorage stages valid external DB into noBackupFilesDir
            val storage = MbtilesStorage(
                appContext = ctx,
                externalCandidatesProvider = { listOf(extDb) },
                freeSpaceProvider = { 1024L * 1024L * 1024L }
            )
            val staged = storage.prepareExternalMbtiles()
            assertTrue("Tier 1 external DB must stage cleanly", staged != null && staged.isFile)
            storage.close()

            // Tier 2: TileDiskCache atomic write & readback
            val diskCache = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
            val cacheDir = File(rootDir, "tile_cache").apply { mkdirs() }
            diskCache.initForTesting(cacheDir, isExternal = false)
            assertTrue(diskCache.writeAtomic(12, 3028, 1280, pngTile))
            assertArrayEquals(pngTile, diskCache.read(12, 3028, 1280))

            // Tier 5: Ancestor crop bounds walk cleanly from z18 down to z6 (12 steps) with valid sub-rects
            val ltrb = IntArray(4)
            for (step in 1..TileAncestorMath.MAX_ANCESTOR_STEPS) {
                val spec = TileAncestorMath.computeCropSpec(TileKey(18, 193_792 + step, 81_920 + step), step, 256, 256)
                assertTrue("Step $step must resolve ancestor >= z6", spec != null && spec.ancestorKey.z == 18 - step)
                TileAncestorMath.populateCropBounds(193_792 + step, 81_920 + step, step, 256, 256, ltrb)
                assertTrue(ltrb[0] in 0..255 && ltrb[1] in 0..255 && ltrb[2] in (ltrb[0] + 1)..256 && ltrb[3] in (ltrb[1] + 1)..256)
            }
            assertNull(TileAncestorMath.computeCropSpec(TileKey(18, 100, 100), step = 13))

            // Packed key round-trip & in-flight slot generation preemption
            val packed = TileRepository.packTileKey(18, 262_143, 131_071)
            assertEquals(18, TileRepository.unpackZ(packed))
            assertEquals(262_143, TileRepository.unpackX(packed))
            assertEquals(131_071, TileRepository.unpackY(packed))
            val inFlight = ConcurrentHashMap<Long, Int>()
            assertTrue(TileRepository.acquireInFlightSlot(inFlight, packed, genToken = 1))
            assertFalse("Same gen must dedupe", TileRepository.acquireInFlightSlot(inFlight, packed, genToken = 1))
            assertFalse("Older gen must be rejected", TileRepository.acquireInFlightSlot(inFlight, packed, genToken = 0))
            assertTrue("Newer Day/Night gen must preempt stale slot", TileRepository.acquireInFlightSlot(inFlight, packed, genToken = 2))
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun reusePool_pieWebpGatingQuarantineCapacityAndLiveDayNightFlush() {
        // Exact quarantine & depth readiness boundaries (MIN_POOL_BEFORE_REUSE=4, POOL_REUSE_QUARANTINE_MS=250)
        assertFalse(TileRepository.isPoolEntryReady(poolSize = 3, evictedMonoMs = 1_000L, nowMonoMs = 2_000L))
        assertFalse(TileRepository.isPoolEntryReady(poolSize = 4, evictedMonoMs = 1_000L, nowMonoMs = 1_249L))
        assertTrue(TileRepository.isPoolEntryReady(poolSize = 4, evictedMonoMs = 1_000L, nowMonoMs = 1_250L))

        val rootDir = Files.createTempDirectory("lacetti-tile-pool-rt").toFile()
        val repo = TileRepository(FakeTileContext(rootDir), initialNight = true)
        try {
            val webp = buildVp8Webp256()
            val png = buildPng256()
            val bmp = newStubBitmap()

            // Offline Pie (SDK 28 & spoofed 29): WebP decode leaves reusePool strictly at 0
            for (sdk in listOf(28, 29)) {
                assertFalse(repo.recordDecodedPayloadForPoolDemand(webp, 256, 256, sdkInt = sdk))
                assertFalse(repo.offerToReusePoolIfAllowed(bmp, evictedMonoMs = 1_000L, sdkInt = sdk))
            }
            assertEquals(0, repo.reusePoolSizeForTest())

            // API 30+ accepts WebP into pool up to FIFO cap = 10
            repeat(14) { i ->
                assertTrue(repo.offerToReusePoolIfAllowed(bmp, evictedMonoMs = 1_000L + i * 10L, sdkInt = 30))
            }
            assertEquals("reusePool must cap strictly at 10 bitmaps", 10, repo.reusePoolSizeForTest())

            // Live Day/Night flip flushes reusePool, advances generation & bumps revisionFlow; idempotent no-op when unchanged
            val rev0 = repo.revisionFlow.value
            val gen0 = repo.currentPaletteGenerationForTest()
            repo.setNightMode(true) // unchanged -> idempotent
            assertEquals(gen0, repo.currentPaletteGenerationForTest())
            assertEquals(10, repo.reusePoolSizeForTest())

            repo.setNightMode(false) // Night -> Day
            assertFalse(repo.isNightModeForTest())
            assertEquals(gen0 + 1, repo.currentPaletteGenerationForTest())
            assertEquals(0, repo.reusePoolSizeForTest())
            assertTrue("setNightMode flip must bump revisionFlow", repo.revisionFlow.value > rev0)

            // PNG decode on SDK 29 activates reusePool dynamically
            assertTrue(repo.recordDecodedPayloadForPoolDemand(png, 256, 256, sdkInt = 29))
            assertTrue(repo.offerToReusePoolIfAllowed(bmp, evictedMonoMs = 5_000L, sdkInt = 29))
            assertEquals(1, repo.reusePoolSizeForTest())

            // Invalid tile coordinates fail closed without touching cache
            assertNull(repo.getTileOrSchedule(-1, 0, 0))
            assertNull(repo.getTileOrSchedule(23, 0, 0))
            assertNull(repo.findAncestorTile(-1, 0, 0, Rect()))
        } finally {
            repo.close()
            rootDir.deleteRecursively()
        }
        // Post-close refuses pooling & night-mode flips
        assertFalse(repo.offerToReusePoolIfAllowed(newStubBitmap(), evictedMonoMs = 9_000L, sdkInt = 34))
        val genAfterClose = repo.currentPaletteGenerationForTest()
        repo.setNightMode(true)
        assertEquals(genAfterClose, repo.currentPaletteGenerationForTest())
        assertEquals(0, repo.reusePoolSizeForTest())
    }

    @Test
    fun concurrentDayNightFlipsPoolOpsAndClose_remainThreadSafe() {
        val rootDir = Files.createTempDirectory("lacetti-tile-stress").toFile()
        val repo = TileRepository(FakeTileContext(rootDir), initialNight = true)
        val pool = Executors.newFixedThreadPool(6)
        val start = CountDownLatch(1)
        val done = CountDownLatch(6)
        val failure = AtomicReference<Throwable?>(null)
        val png = buildPng256()
        val bmp = newStubBitmap()
        try {
            repeat(5) { tid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(120) { i ->
                            when ((tid + i) % 5) {
                                0 -> repo.setNightMode(i % 2 == 0)
                                1 -> {
                                    repo.recordDecodedPayloadForPoolDemand(png, 256, 256, sdkInt = 29)
                                    repo.offerToReusePoolIfAllowed(bmp, 1_000L + i, sdkInt = 29)
                                }
                                2 -> {
                                    val opt = repo.acquireDecodeOptions()
                                    repo.releaseDecodeOptions(opt)
                                }
                                3 -> {
                                    val crop = repo.acquireCropBounds()
                                    repo.releaseCropBounds(crop)
                                }
                                else -> repo.onTrimMemory(0.33f)
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    Thread.yield()
                    repo.close()
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertNull("Concurrent TileRepository stress threw: ${failure.get()}", failure.get())
            assertEquals(0, repo.reusePoolSizeForTest())
            assertEquals(0 to 0, repo.scratchPoolSizes())
        } finally {
            repo.close()
            pool.shutdownNow()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun bug076_inPlaceExternalMbtilesReplaceEvictsPaletteWhileNoOpRescanPreservesCache() {
        val rootDir = Files.createTempDirectory("lacetti-tile-bug076").toFile()
        try {
            val ctx = FakeTileContext(rootDir)
            val extDb = File(rootDir, "siberia_auto.mbtiles")
            DriverManager.getConnection("jdbc:sqlite:${extDb.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode = DELETE")
                    st.execute("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)")
                    st.execute("CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row))")
                }
            }
            val validator: (File) -> Boolean = { dbFile ->
                DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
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
            }
            var candidates = emptyList<File>()
            val storage = MbtilesStorage(
                appContext = ctx,
                externalCandidatesProvider = { candidates },
                freeSpaceProvider = { 1024L * 1024L * 1024L },
                externalArchiveValidator = validator
            )
            val repo = TileRepository(
                context = ctx,
                initialNight = true,
                mbtilesStorageOverride = storage,
                isOnlineOverride = { false }
            )
            val finish = TileRepository::class.java.getDeclaredMethod("finishExternalStorageInit", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady")
                .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.CompletableDeferred<*>
            try {
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(5_000L) { extReady.await() } }
                val g0 = repo.currentPaletteGenerationForTest()

                candidates = listOf(extDb)
                assertTrue(storage.probeExternal(forceReprobe = true))
                finish.invoke(repo, true)
                val g1 = repo.currentPaletteGenerationForTest()
                assertTrue("Add must bump palette generation", g1 > g0)

                assertFalse("Unchanged stamp rescan must return false", storage.probeExternal(forceReprobe = true))
                finish.invoke(repo, false)
                assertEquals("No-op rescan must preserve cached tiles / palette generation", g1, repo.currentPaletteGenerationForTest())

                Files.setLastModifiedTime(extDb.toPath(), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 15_000L))
                assertTrue("In-place replace must return true", storage.probeExternal(forceReprobe = true))
                finish.invoke(repo, true)
                val g2 = repo.currentPaletteGenerationForTest()
                assertTrue("In-place replace must invalidate palette generation", g2 > g1)

                candidates = emptyList()
                assertTrue("Removal must return true", storage.probeExternal(forceReprobe = true))
                finish.invoke(repo, true)
                assertTrue("Removal must invalidate palette generation", repo.currentPaletteGenerationForTest() > g2)
            } finally {
                repo.close()
                storage.close()
            }
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun perf010_boundedInFlightAndDeduplicatedIntermediateAncestorDecodes() {
        val rootDir = Files.createTempDirectory("lacetti-tile-perf010").toFile()
        val releaseNet = CountDownLatch(1)
        val ancestorDecodes = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            val ctx = FakeTileContext(rootDir)
            val cache = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
            val cacheDir = File(rootDir, "cache").apply { mkdirs() }
            cache.initForTesting(cacheDir, isExternal = false)
            assertTrue(cache.writeAtomic(10, 50, 50, buildPng256(0x52)))

            val repo = TileRepository(
                context = ctx,
                initialNight = false,
                mbtilesStorageOverride = MbtilesStorage(ctx, externalCandidatesProvider = { emptyList() }),
                diskCacheOverride = cache,
                bitmapDecoderOverride = { _, _, _ ->
                    ancestorDecodes.incrementAndGet()
                    Thread.sleep(50L)
                    newStubBitmap() to false
                },
                tileHttpFetcherOverride = { _, _, _ ->
                    releaseNet.await(3, TimeUnit.SECONDS)
                    null
                },
                isOnlineOverride = { true }
            )
            try {
                val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady")
                    .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.CompletableDeferred<*>
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(3_000L) { extReady.await() } }

                for (i in 0 until 100) repo.getTileOrSchedule(16, 2000 + i, 3000 + i)
                val inFlight = TileRepository::class.java.getDeclaredField("inFlight")
                    .apply { isAccessible = true }.get(repo) as Map<*, *>
                assertTrue("inFlight must stay bounded (<= 64, got ${inFlight.size})", inFlight.size <= 64)

                val rect = Rect()
                for (dx in 0 until 4) repo.findAncestorTile(12, 200 + dx, 200, rect)
                Thread.sleep(250L)
                assertEquals("Shared z=10 ancestor must decode once across sibling misses", 1, ancestorDecodes.get())
            } finally {
                releaseNet.countDown()
                repo.close()
            }
        } finally {
            rootDir.deleteRecursively()
        }
    }
}
