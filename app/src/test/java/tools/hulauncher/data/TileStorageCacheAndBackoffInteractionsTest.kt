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
import tools.hulauncher.domain.TileValidation
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure JVM interaction suite covering [MbtilesReader], [MbtilesStorage], [TileDiskCache],
 * [OsmTileHttpClient]/[OsmTileBackoffGate], and [TileRepository]/[TilePaletteGate].
 */
class TileStorageCacheAndBackoffInteractionsTest {

    private class FakeCacheContext(private val cacheRoot: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = cacheRoot
    }

    // -------------------------------------------------------------------------
    // 1. MbtilesReader & MbtilesStorage (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun mbtilesReader_isValidExternalTilesTableSql_acceptsRealTablesAndRejectsViewsOrVirtual() {
        assertTrue(MbtilesReader.isValidExternalTilesTableSql("CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)"))
        assertTrue(MbtilesReader.isValidExternalTilesTableSql("  create\t\ntable\n IF NOT EXISTS tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)"))

        assertFalse(MbtilesReader.isValidExternalTilesTableSql(null))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql(""))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("   "))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE VIRTUAL TABLE tiles USING fts5(x)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE   VIRTUAL   TABLE tiles USING rtree(id)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE VIEW tiles AS SELECT 1"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("DROP TABLE tiles; CREATE TABLE tiles (x)"))
    }

    @Test
    fun mbtilesReader_hasRequiredTilesColumns_enforcesAllFourColumnsCaseInsensitively() {
        assertTrue(
            MbtilesReader.hasRequiredTilesColumns(
                listOf("zoom_level", "tile_column", "tile_row", "tile_data")
            )
        )
        assertTrue(
            MbtilesReader.hasRequiredTilesColumns(
                listOf(" ZOOM_LEVEL ", "Tile_Column", "TILE_ROW", "tile_data", "extra_col")
            )
        )

        // Missing any one required column or fewer than 4 columns -> false
        assertFalse(MbtilesReader.hasRequiredTilesColumns(emptyList()))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "tile_column", "tile_row")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "tile_column", "tile_row", "other")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "zoom_level", "tile_row", "tile_data")))
    }

    @Test
    fun mbtilesStorage_isSafeExternalCandidate_acceptsRegularFileAndRejectsDirMissingAndSymlink() {
        val tempDir = Files.createTempDirectory("lacetti-mbtiles-cand").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-mbtiles-out").toFile()
        try {
            val regular = File(tempDir, "siberia_auto.mbtiles").apply { writeBytes(ByteArray(64)) }
            val missing = File(tempDir, "does_not_exist.mbtiles")
            val dirAsFile = File(tempDir, "subdir.mbtiles").apply { mkdirs() }

            assertTrue(MbtilesStorage.isSafeExternalCandidate(regular))
            assertFalse(MbtilesStorage.isSafeExternalCandidate(missing))
            assertFalse(MbtilesStorage.isSafeExternalCandidate(dirAsFile))

            val outsideTarget = File(outsideDir, "real.mbtiles").apply { writeBytes(ByteArray(64)) }
            val symFile = File(tempDir, "link.mbtiles")
            val symCreated = runCatching { Files.createSymbolicLink(symFile.toPath(), outsideTarget.toPath()); true }
                .getOrDefault(false)
            if (symCreated) {
                assertFalse(MbtilesStorage.isSafeExternalCandidate(symFile))
            }

            val symParent = File(tempDir, "symdir")
            val symDirCreated = runCatching { Files.createSymbolicLink(symParent.toPath(), outsideDir.toPath()); true }
                .getOrDefault(false)
            if (symDirCreated) {
                assertFalse(MbtilesStorage.isSafeExternalCandidate(File(symParent, "real.mbtiles")))
            }
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun mbtilesReader_latchesOpenFailureRecoversOnResetFailureAndStaysClosedAfterClose() {
        val tempDir = Files.createTempDirectory("lacetti-mbtiles-latch").toFile()
        try {
            val missing = File(tempDir, "missing.mbtiles")
            MbtilesReader(missing).use { r ->
                assertFalse(r.isAvailable)
                assertNull(r.getTile(10, 1, 1))
                assertEquals(0, r.getTileCount())
            }

            val corrupt = File(tempDir, "corrupt.mbtiles").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val reader = MbtilesReader(corrupt, isExternal = true)
            assertTrue(reader.isAvailable)
            // Under pure JVM without Android SQLite native lib, open fails and latches openFailed
            assertNull(reader.getTile(12, 100, 200))
            assertFalse(reader.isAvailable)
            assertEquals(0, reader.getTileCount())

            // resetFailure clears openFailed latch while reader is still open
            reader.resetFailure()
            assertTrue(reader.isAvailable)

            // close() permanently disables reader even after resetFailure()
            reader.close()
            assertFalse(reader.isAvailable)
            reader.resetFailure()
            assertFalse(reader.isAvailable)
            assertNull(reader.getTile(12, 100, 200))
            assertEquals(0, reader.getTileCount())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mbtilesReader_closeIsIdempotentAndConcurrentQueriesDuringCloseNeverThrow() {
        val tempDir = Files.createTempDirectory("lacetti-mbtiles-conc").toFile()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val dummy = File(tempDir, "dummy.mbtiles").apply { writeBytes(ByteArray(128)) }
            val reader = MbtilesReader(dummy)
            val failed = AtomicBoolean(false)
            val done = CountDownLatch(4)
            repeat(4) { idx ->
                pool.submit {
                    try {
                        repeat(50) { step ->
                            when ((idx + step) % 4) {
                                0 -> reader.getTile(10, step, step)
                                1 -> reader.getTileCount()
                                2 -> reader.resetFailure()
                                else -> reader.close()
                            }
                        }
                    } catch (_: Throwable) {
                        failed.set(true)
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse("Concurrent reader operations must never throw", failed.get())
            reader.close()
            reader.close()
            assertFalse(reader.isAvailable)
        } finally {
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. TileDiskCache (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun tileDiskCache_writeAtomicAndReadRoundTripOverwritesCleanlyAndRejectsOversized() {
        val tempDir = Files.createTempDirectory("lacetti-disk-rt").toFile()
        try {
            val cache = TileDiskCache(FakeCacheContext(tempDir))
            // Before init() -> safe no-op
            assertNull(cache.read(12, 10, 20))
            assertFalse(cache.writeAtomic(12, 10, 20, byteArrayOf(1, 2, 3)))

            cache.init()
            val payload1 = ByteArray(1024) { (it % 251).toByte() }
            assertTrue(cache.writeAtomic(12, 10, 20, payload1))
            assertArrayEquals(payload1, cache.read(12, 10, 20))

            // Overwrite with new payload and ensure no leftover .tmp
            val payload2 = ByteArray(2048) { ((it * 7) % 251).toByte() }
            assertTrue(cache.writeAtomic(12, 10, 20, payload2))
            assertArrayEquals(payload2, cache.read(12, 10, 20))
            assertFalse(File(tempDir, "map_tiles/12/10/20.png.tmp").exists())

            // Oversized > 1 MiB file on disk returns null safely
            val hugeFile = File(tempDir, "map_tiles/12/10/99.png").apply {
                writeBytes(ByteArray(TileValidation.MAX_PNG_BYTES + 1))
            }
            assertTrue(hugeFile.isFile)
            assertNull(cache.read(12, 10, 99))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tileDiskCache_pruneDirectory_evictsLruTo85PercentCleansEmptySubdirsAndBoundsDepth() {
        val tempDir = Files.createTempDirectory("lacetti-disk-prune").toFile()
        try {
            val root = File(tempDir, "cache").apply { mkdirs() }
            // Create 5 tiles of 1000B each = 5000B total, maxBytes = 3000 -> target 85% = 2550 -> must delete 3 oldest
            val tileFiles = (1..5).map { idx ->
                File(root, "14/${100 + idx}/$idx.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(1_000) { idx.toByte() })
                    setLastModified(idx * 10_000L)
                }
            }
            // Non-png file and depth-4 file must never be pruned
            val marker = File(root, ".nomedia").apply { writeText("") }
            val deepPng = File(root, "14/200/nested/deep.png").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(4_000))
                setLastModified(1_000L)
            }

            assertEquals(3, TileDiskCache.pruneDirectory(root, maxBytes = 3_000L, maxScanFiles = 100))
            assertFalse(tileFiles[0].exists())
            assertFalse(tileFiles[1].exists())
            assertFalse(tileFiles[2].exists())
            assertTrue(tileFiles[3].exists())
            assertTrue(tileFiles[4].exists())
            // Empty leaf subdirs for evicted tiles cleaned up while root and deep/non-png survive
            assertFalse(tileFiles[0].parentFile!!.exists())
            assertTrue(root.exists() && marker.exists() && deepPng.exists())

            // Under quota or invalid maxScanFiles -> 0 deletions
            assertEquals(0, TileDiskCache.pruneDirectory(root, maxBytes = 3_000L, maxScanFiles = 100))
            assertEquals(0, TileDiskCache.pruneDirectory(root, maxBytes = 100L, maxScanFiles = 0))
            assertEquals(0, TileDiskCache.pruneDirectory(File(tempDir, "missing"), maxBytes = 100L, maxScanFiles = 10))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tileDiskCache_ensureNoMediaMarker_handlesCreatedAlreadyPresentAndDirCollision() {
        val tempDir = Files.createTempDirectory("lacetti-nomedia").toFile()
        try {
            val freshDir = File(tempDir, "sub/cache")
            assertEquals(NoMediaEnsureResult.CREATED_NOW, TileDiskCache.ensureNoMediaMarker(freshDir))
            assertTrue(File(freshDir, ".nomedia").isFile)
            assertEquals(NoMediaEnsureResult.ALREADY_PRESENT, TileDiskCache.ensureNoMediaMarker(freshDir))

            val collidingDir = File(tempDir, "collide").apply { mkdirs() }
            File(collidingDir, ".nomedia").mkdirs()
            assertEquals(NoMediaEnsureResult.FAILED, TileDiskCache.ensureNoMediaMarker(collidingDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tileDiskCache_isSymbolicLinkSafeAndMediaStorePattern_escapeWildcardsAndRejectBlank() {
        val tempDir = Files.createTempDirectory("lacetti-like").toFile()
        try {
            val regular = File(tempDir, "a.png").apply { writeBytes(ByteArray(16)) }
            assertFalse(TileDiskCache.isSymbolicLinkSafe(regular))
            val sym = File(tempDir, "sym.png")
            if (runCatching { Files.createSymbolicLink(sym.toPath(), regular.toPath()); true }.getOrDefault(false)) {
                assertTrue(TileDiskCache.isSymbolicLinkSafe(sym))
            }

            assertEquals(
                "/storage/emulated/0/hulauncher/cache/%",
                TileDiskCache.buildMediaStoreDescendantLikePattern("/storage/emulated/0/hulauncher/cache/")
            )
            assertEquals(
                "/sd/100\\%\\_dir\\\\sub/%",
                TileDiskCache.buildMediaStoreDescendantLikePattern("/sd/100%_dir\\sub")
            )
            assertNull(TileDiskCache.buildMediaStoreDescendantLikePattern(""))
            assertNull(TileDiskCache.buildMediaStoreDescendantLikePattern("///\\\\"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tileDiskCache_concurrentAtomicWritesAndReadsPreservePayloadIntegrity() {
        val tempDir = Files.createTempDirectory("lacetti-disk-conc").toFile()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val cache = TileDiskCache(FakeCacheContext(tempDir)).apply { init() }
            val mismatch = AtomicBoolean(false)
            val done = CountDownLatch(4)
            repeat(4) { tid ->
                pool.submit {
                    try {
                        repeat(25) { step ->
                            val expected = ByteArray(256) { ((tid * 31 + step + it) and 0xFF).toByte() }
                            if (!cache.writeAtomic(13, tid, step, expected)) {
                                mismatch.set(true)
                            }
                            val got = cache.read(13, tid, step)
                            if (got == null || !got.contentEquals(expected)) {
                                mismatch.set(true)
                            }
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertFalse("Concurrent disk cache writes/reads corrupted data", mismatch.get())
        } finally {
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 3. OsmTileHttpClient & OsmTileBackoffGate (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun osmHttpClient_computeRateLimitBackoffMs_parsesRetryAfterAndExponentialStreak() {
        // Explicit Retry-After seconds clamped to [30s, 300s]
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("10", 3))
        assertEquals(45_000L, OsmTileHttpClient.computeRateLimitBackoffMs(" 45 ", 0))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs("300", 0))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs("900", 0))

        // Exponential fallback when Retry-After missing: 30s -> 60s -> 120s -> 240s -> 300s cap
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, 0))
        assertEquals(60_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, 1))
        assertEquals(120_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, 2))
        assertEquals(240_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, 3))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, 4))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, 99))
    }

    @Test
    fun osmHttpClient_backoffMath_handlesZeroNegativeOverflowHttpDateAndClientErrorStreak() {
        // Invalid / zero / negative / malformed HTTP-date fall back to streak; RFC 9110 IMF-fixdate parses & clamps; Long overflow clamps safely to 300s
        assertEquals(60_000L, OsmTileHttpClient.computeRateLimitBackoffMs("0", 1))
        assertEquals(60_000L, OsmTileHttpClient.computeRateLimitBackoffMs("-120", 1))
        assertEquals(60_000L, OsmTileHttpClient.computeRateLimitBackoffMs("+60", 1))
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("bad-date", -5))
        // Past IMF-fixdate clamps to min backoff (30s); future +120s returns 120s; malformed date falls back to streak (120s)
        val oct2026Ms = java.time.Instant.parse("2026-10-21T07:28:00Z").toEpochMilli()
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("Wed, 21 Oct 2026 07:28:00 GMT", 2, nowWallMs = oct2026Ms + 60_000L))
        assertEquals(120_000L, OsmTileHttpClient.computeRateLimitBackoffMs("Wed, 21 Oct 2026 07:28:00 GMT", 0, nowWallMs = oct2026Ms - 120_000L))
        assertEquals(120_000L, OsmTileHttpClient.computeRateLimitBackoffMs("Not, 99 Foo 2026 07:28:00 GMT", 2, nowWallMs = oct2026Ms))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs(Long.MAX_VALUE.toString(), 0))

        // Client error exponential backoff: 15s -> 30s -> 60s cap
        assertEquals(15_000L, OsmTileHttpClient.computeClientErrorBackoffMs(-1))
        assertEquals(15_000L, OsmTileHttpClient.computeClientErrorBackoffMs(0))
        assertEquals(30_000L, OsmTileHttpClient.computeClientErrorBackoffMs(1))
        assertEquals(60_000L, OsmTileHttpClient.computeClientErrorBackoffMs(2))
        assertEquals(60_000L, OsmTileHttpClient.computeClientErrorBackoffMs(10))
    }

    @Test
    fun osmBackoffGate_offlineToOnlineClearsClientErrorWhilePreservingRateLimitWindow() {
        val gate = OsmTileBackoffGate()
        gate.setInitialOnline(false)

        // Client error backoff cleared on offline -> online transition, returning true to wake retries
        assertEquals(15_000L, gate.recordClientError(nowMonoMs = 1_000L))
        assertTrue(gate.isBackedOff(10_000L))
        assertTrue(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 10_000L))
        assertFalse(gate.isBackedOff(10_000L))

        // Duplicate online snapshot does NOT re-trigger notification
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 11_000L))

        // Drop offline, apply server 429 rate-limit + client error, then reconnect:
        // client error clears, 429 rate-limit stays active, and callback returns false!
        gate.onNetworkLost(stillOnline = false)
        assertEquals(60_000L, gate.recordRateLimit("60", nowMonoMs = 20_000L))
        assertEquals(15_000L, gate.recordClientError(nowMonoMs = 20_000L))
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 25_000L))
        assertTrue(gate.isRateLimitBackedOff(25_000L))
        assertTrue(gate.isBackedOff(25_000L))
    }

    @Test
    fun osmBackoffGate_exactExpiryBoundariesAndClearAllBackoffsResetStreaks() {
        val gate = OsmTileBackoffGate()
        assertEquals(15_000L, gate.recordClientError(nowMonoMs = 1_000L))
        assertTrue(gate.isBackedOff(15_999L))
        assertFalse(gate.isBackedOff(16_000L))

        assertEquals(30_000L, gate.recordClientError(nowMonoMs = 16_000L))
        assertEquals(30_000L, gate.recordRateLimit(null, nowMonoMs = 16_000L))
        assertEquals(60_000L, gate.recordRateLimit(null, nowMonoMs = 16_000L))
        assertTrue(gate.isRateLimitBackedOff(75_999L))
        assertFalse(gate.isRateLimitBackedOff(76_000L))

        gate.clearAllBackoffs()
        assertFalse(gate.isBackedOff(0L))
        // Streaks must have reset to 0 (15s and 30s again)
        assertEquals(15_000L, gate.recordClientError(nowMonoMs = 100_000L))
        assertEquals(30_000L, gate.recordRateLimit(null, nowMonoMs = 100_000L))
    }

    @Test
    fun osmBackoffGate_concurrentConnectivityTransitionsEmitAtMostOneReconnectPerOfflineEdge() {
        val gate = OsmTileBackoffGate()
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(5) { cycle ->
                gate.setInitialOnline(false)
                gate.clearAllBackoffs()
                val ready = CountDownLatch(threads)
                val go = CountDownLatch(1)
                val done = CountDownLatch(threads)
                val notifies = AtomicInteger(0)
                repeat(threads) {
                    pool.submit {
                        ready.countDown()
                        go.await(5, TimeUnit.SECONDS)
                        if (gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 50_000L + cycle)) {
                            notifies.incrementAndGet()
                        }
                        done.countDown()
                    }
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                go.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertEquals("Cycle $cycle must emit strictly 1 reconnect notification", 1, notifies.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // 4. TileRepository helpers & TilePaletteGate (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun tileRepo_coordValidationAndKeyPacking_roundTripAcrossZoom0To22Boundaries() {
        assertTrue(TileRepository.isValidTileCoord(0, 0, 0))
        assertFalse(TileRepository.isValidTileCoord(0, 1, 0))
        assertFalse(TileRepository.isValidTileCoord(-1, 0, 0))
        assertFalse(TileRepository.isValidTileCoord(23, 0, 0))
        assertFalse(TileRepository.isValidTileCoord(10, -1, 5))
        assertFalse(TileRepository.isValidTileCoord(10, 5, 1024))
        assertTrue(TileRepository.isValidTileCoord(22, (1 shl 22) - 1, (1 shl 22) - 1))
        assertFalse(TileRepository.isValidTileCoord(22, 1 shl 22, 0))

        val coords = listOf(
            Triple(0, 0, 0),
            Triple(14, 12_111, 5_167),
            Triple(22, (1 shl 22) - 1, (1 shl 22) - 1)
        )
        for ((z, x, y) in coords) {
            val packed = TileRepository.packTileKey(z, x, y)
            assertEquals(z, TileRepository.unpackZ(packed))
            assertEquals(x, TileRepository.unpackX(packed))
            assertEquals(y, TileRepository.unpackY(packed))
        }
    }

    @Test
    fun tileRepo_isPoolEntryReadyAndShouldRecordOfflineMiss_enforceExactThresholds() {
        val minPool = TileRepository.MIN_POOL_BEFORE_REUSE
        val quarantine = TileRepository.POOL_REUSE_QUARANTINE_MS

        assertFalse(TileRepository.isPoolEntryReady(minPool - 1, evictedMonoMs = 1_000L, nowMonoMs = 1_000L + quarantine))
        assertFalse(TileRepository.isPoolEntryReady(minPool, evictedMonoMs = 1_000L, nowMonoMs = 1_000L + quarantine - 1L))
        assertTrue(TileRepository.isPoolEntryReady(minPool, evictedMonoMs = 1_000L, nowMonoMs = 1_000L + quarantine))
        // Clock rollback -> not ready
        assertFalse(TileRepository.isPoolEntryReady(minPool + 2, evictedMonoMs = 2_000L, nowMonoMs = 1_500L))

        assertFalse(TileRepository.shouldRecordOfflineMiss(externalReadyAtStart = false, storageGenAtStart = 1, currentStorageGen = 1))
        assertFalse(TileRepository.shouldRecordOfflineMiss(externalReadyAtStart = true, storageGenAtStart = 1, currentStorageGen = 2))
        assertTrue(TileRepository.shouldRecordOfflineMiss(externalReadyAtStart = true, storageGenAtStart = 2, currentStorageGen = 2))
    }

    @Test
    fun tileRepo_acquireInFlightSlot_preemptsOlderGenerationsAndRejectsSameOrNewer() {
        val map = ConcurrentHashMap<Long, Int>()
        val key = TileRepository.packTileKey(14, 100, 200)

        assertTrue(TileRepository.acquireInFlightSlot(map, key, genToken = 1))
        assertFalse(TileRepository.acquireInFlightSlot(map, key, genToken = 1))
        assertFalse(TileRepository.acquireInFlightSlot(map, key, genToken = 0))
        assertTrue(TileRepository.acquireInFlightSlot(map, key, genToken = 2))
        assertEquals(2, map[key])
        assertFalse(TileRepository.acquireInFlightSlot(map, key, genToken = 2))
    }

    @Test
    fun tilePaletteGate_snapshotFlipAndCommitIfCurrent_closeToctouAndRecoverFromThrow() {
        val gate = TilePaletteGate(initialNight = true)
        val snap0 = gate.snapshotPacked()
        assertEquals(0, TilePaletteGate.unpackGeneration(snap0))
        assertTrue(TilePaletteGate.unpackIsNight(snap0))

        // No-op flip when mode unchanged
        var flipRuns = 0
        assertFalse(gate.flipIfChanged(true) { flipRuns++ })
        assertEquals(0, flipRuns)
        assertEquals(0, gate.generation())

        // Valid flip increments generation and switches mode
        assertTrue(gate.flipIfChanged(false) { flipRuns++ })
        assertEquals(1, flipRuns)
        assertEquals(1, gate.generation())
        assertFalse(gate.isCurrent(0))
        assertTrue(gate.isCurrent(1))

        // Stale gen 0 commit rejected (TOCTOU closed); current gen 1 commit succeeds
        var committed = 0
        assertFalse(gate.commitIfCurrent(0) { committed++ })
        assertEquals(0, committed)
        assertTrue(gate.commitIfCurrent(1) { committed++ })
        assertEquals(1, committed)

        // Exception inside callback still updates nightModeEnabled via finally
        val thrown = runCatching {
            gate.flipIfChanged(true) { throw IllegalStateException("boom") }
        }.exceptionOrNull()
        assertNotNull(thrown)
        val snapAfter = gate.snapshotPacked()
        assertEquals(2, TilePaletteGate.unpackGeneration(snapAfter))
        assertTrue(TilePaletteGate.unpackIsNight(snapAfter))
    }

    @Test
    fun tilePaletteGate_concurrentFlipAndCommitStressNeverCommitsStalePalette() {
        val gate = TilePaletteGate(initialNight = true)
        val pool = Executors.newFixedThreadPool(6)
        val wrongPaletteCommitted = AtomicBoolean(false)
        val currentCommittedMode = AtomicBoolean(true)
        val stop = AtomicBoolean(false)
        val done = CountDownLatch(6)
        try {
            // 2 flipper threads toggle day/night continuously
            repeat(2) { idx ->
                pool.submit {
                    try {
                        var target = idx == 0
                        repeat(300) {
                            gate.flipIfChanged(target) {
                                currentCommittedMode.set(target)
                            }
                            target = !target
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            // 4 worker threads snapshot, simulate decode work, and commit under gate
            repeat(4) {
                pool.submit {
                    try {
                        repeat(400) {
                            if (!stop.get()) {
                                val snap = gate.snapshotPacked()
                                val gen = TilePaletteGate.unpackGeneration(snap)
                                val isNight = TilePaletteGate.unpackIsNight(snap)
                                Thread.yield()
                                gate.commitIfCurrent(gen) {
                                    if (currentCommittedMode.get() != isNight) {
                                        wrongPaletteCommitted.set(true)
                                        stop.set(true)
                                    }
                                }
                            }
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertFalse("Stale palette committed across Day/Night flip!", wrongPaletteCommitted.get())
        } finally {
            pool.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Stage-2 Hardening & Concurrency Regression Tests (AT3, BT1, BT3, BT5)
    // -------------------------------------------------------------------------

    @Test
    fun mbtilesReader_externalHardening_rejectsObfuscatedVirtualTableOversizeDdlMinValueAndSymlink() {
        // AT3: whitespace/comment-obfuscated VIRTUAL TABLE and >8 KiB DDL rejection
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE  VIRTUAL TABLE metadata USING fts5(k, v)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE\tVIRTUAL\nTABLE tiles USING rtree(id, x0, x1)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE /*c*/ VIRTUAL TABLE tiles USING fts5(x)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE -- bypass\nVIRTUAL TABLE metadata USING fts5(x)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE /* unclosed comment TABLE tiles (a int)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE TABLEX tiles (a int)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE TABLE"))

        val over8kDdl = "CREATE TABLE tiles (" + "a,".repeat(4_100) + "b int)"
        assertTrue(over8kDdl.length > MbtilesReader.MAX_EXTERNAL_DDL_CHARS)
        assertFalse(MbtilesReader.isValidExternalTilesTableSql(over8kDdl))

        assertTrue(MbtilesReader.isValidExternalTilesTableSql("CREATE /*comment*/ TABLE tiles (a int)"))
        assertTrue(MbtilesReader.isValidExternalTilesTableSql("CREATE -- line\nTABLE tiles(a int)"))
        val exact8kPrefix = "CREATE TABLE tiles (a int)"
        val exact8kDdl = exact8kPrefix + " ".repeat(MbtilesReader.MAX_EXTERNAL_DDL_CHARS - exact8kPrefix.length)
        assertEquals(MbtilesReader.MAX_EXTERNAL_DDL_CHARS, exact8kDdl.length)
        assertTrue(MbtilesReader.isValidExternalTilesTableSql(exact8kDdl))

        // Invalid coords including Int.MIN_VALUE rejected BEFORE opening DB (does not latch openFailed)
        val tempDir = Files.createTempDirectory("lacetti-mbtiles-at3").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-mbtiles-at3-out").toFile()
        try {
            val regular = File(tempDir, "valid.mbtiles").apply { writeBytes(ByteArray(128)) }
            MbtilesReader(regular, isExternal = true).use { reader ->
                assertTrue(reader.isAvailable)
                assertNull(reader.getTile(10, 0, Int.MIN_VALUE))
                assertNull(reader.getTile(10, Int.MIN_VALUE, 0))
                assertNull(reader.getTile(-1, 0, 0))
                assertNull(reader.getTile(23, 0, 0))
                assertNull(reader.getTile(10, 1024, 0))
                assertTrue("Coord validation must fail fast without latching openFailed", reader.isAvailable)
            }

            // External symlink must report isAvailable == false
            val realOutside = File(outsideDir, "real.mbtiles").apply { writeBytes(ByteArray(128)) }
            val symLink = File(tempDir, "sym.mbtiles")
            if (runCatching { Files.createSymbolicLink(symLink.toPath(), realOutside.toPath()); true }.getOrDefault(false)) {
                MbtilesReader(symLink, isExternal = true).use { symReader ->
                    assertFalse("External symlink reader must not be available", symReader.isAvailable)
                    assertNull(symReader.getTile(10, 1, 1))
                }
            }
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun tilePaletteGate_concurrentAtoBtoAFlipWithBarrierNeverDropsReturnFlip() {
        // BT1: Thread A flips true -> false and pauses inside onFlipUnderLock; Thread B flips back to true
        val gate = TilePaletteGate(initialNight = true)
        val enteredA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val startedB = CountDownLatch(1)
        val aReturned = AtomicBoolean(false)
        val bReturned = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(1)
        try {
            val futA = pool.submit {
                aReturned.set(
                    gate.flipIfChanged(false) {
                        enteredA.countDown()
                        assertTrue(releaseA.await(5, TimeUnit.SECONDS))
                    }
                )
            }
            assertTrue(enteredA.await(5, TimeUnit.SECONDS))
            val threadB = Thread {
                startedB.countDown()
                bReturned.set(gate.flipIfChanged(true) {})
            }
            threadB.start()
            assertTrue(startedB.await(5, TimeUnit.SECONDS))
            // Wait deterministically until Thread B is contending on paletteLock before releasing Thread A
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (threadB.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals("Thread B must contend on paletteLock", Thread.State.BLOCKED, threadB.state)
            releaseA.countDown()
            futA.get(5, TimeUnit.SECONDS)
            threadB.join(5_000)
            assertFalse("Thread B must finish cleanly", threadB.isAlive)

            assertTrue("Initial flip true -> false must execute", aReturned.get())
            assertTrue("Return flip false -> true must NOT be dropped", bReturned.get())
            val finalTok = gate.snapshotPacked()
            assertEquals(2, TilePaletteGate.unpackGeneration(finalTok))
            assertTrue("Final mode must be Night (true)", TilePaletteGate.unpackIsNight(finalTok))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun osmBackoffGate_stale200PreservesConcurrent429MonotonicDeadlineAndReconnectInterleaving() {
        // BT3 (a): HTTP 200 started before concurrent 429 must NOT wipe the 429 window
        val gate = OsmTileBackoffGate()
        val epochBefore429 = gate.currentRateLimitEpoch()
        assertEquals(15_000L, gate.recordClientError(nowMonoMs = 1_000L))
        assertEquals(180_000L, gate.recordRateLimit("180", nowMonoMs = 10_000L))
        gate.recordSuccess(startEpoch = epochBefore429, nowMonoMs = 12_000L)
        assertTrue("Stale 200 must preserve newer 429 backoff", gate.isRateLimitBackedOff(12_000L))
        assertTrue(gate.isRateLimitBackedOff(189_999L))
        assertFalse(gate.isRateLimitBackedOff(190_000L))
        // Stale pre-429 HTTP 200 arriving even AFTER the 190_000L deadline MUST NOT reset consecutiveRateLimits
        gate.recordSuccess(startEpoch = epochBefore429, nowMonoMs = 200_000L)
        assertEquals(
            "Stale pre-429 HTTP 200 after deadline must not reset rate-limit streak (next 429 must escalate to 60s)",
            60_000L,
            gate.recordRateLimit(null, nowMonoMs = 200_000L)
        )
        // After the escalated 60s window elapses, a current-epoch HTTP 200 resets rate-limit streak cleanly back to 30s
        val epochAfter429 = gate.currentRateLimitEpoch()
        gate.recordSuccess(startEpoch = epochAfter429, nowMonoMs = 270_000L)
        assertEquals(30_000L, gate.recordRateLimit(null, nowMonoMs = 270_000L))

        // BT3 (b): Monotonic max-deadline (shorter 30s must not shrink active 300s) + saturation near Long.MAX_VALUE
        gate.clearAllBackoffs()
        assertEquals(300_000L, gate.recordRateLimit("300", nowMonoMs = 1_000L))
        assertEquals(30_000L, gate.recordRateLimit("30", nowMonoMs = 1_000L))
        assertTrue("Shorter 429 must never shrink active 300s deadline", gate.isRateLimitBackedOff(300_999L))
        assertFalse(gate.isRateLimitBackedOff(301_000L))

        gate.clearAllBackoffs()
        gate.recordRateLimit("300", nowMonoMs = Long.MAX_VALUE - 1_000L)
        assertTrue("Near-Long.MAX_VALUE deadline must saturate without overflow", gate.isRateLimitBackedOff(Long.MAX_VALUE - 500L))

        // BT3 (c): Multi-thread recordClientError + reconnect interleaving never tears or throws
        gate.clearAllBackoffs()
        val pool = Executors.newFixedThreadPool(4)
        val done = CountDownLatch(4)
        val threw = AtomicBoolean(false)
        try {
            repeat(2) {
                pool.submit {
                    try {
                        repeat(300) { i -> gate.recordClientError(nowMonoMs = 10_000L + i) }
                    } catch (_: Throwable) {
                        threw.set(true)
                    } finally {
                        done.countDown()
                    }
                }
            }
            repeat(2) {
                pool.submit {
                    try {
                        repeat(300) { i ->
                            gate.onNetworkLost(stillOnline = false)
                            gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 10_000L + i)
                        }
                    } catch (_: Throwable) {
                        threw.set(true)
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertFalse(threw.get())
            gate.onNetworkLost(stillOnline = false)
            assertTrue(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 500_000L))
            assertFalse(gate.isBackedOff(500_000L))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun tileMissGuard_storageRescanAndReconnectEpochGuardsBlockStaleWorkers() {
        // BT5: deterministic storage-rescan & reconnect epoch checks + multi-thread race
        val guard = TileMissGuard(maxOfflineEntries = 64, maxCooldownEntries = 64)
        val k1 = TileRepository.packTileKey(14, 100, 200)
        val gen0 = guard.currentStorageGeneration()
        val ep0 = guard.currentReconnectEpoch()

        assertFalse(guard.recordOfflineMissIfCurrent(k1, externalReadyAtStart = false, storageGenAtStart = gen0))
        assertTrue(guard.recordOfflineMissIfCurrent(k1, externalReadyAtStart = true, storageGenAtStart = gen0))
        assertTrue(guard.isOfflineMiss(k1))

        guard.onStorageEpochAdvanced()
        assertFalse("Rescan must clear pre-rescan offline miss", guard.isOfflineMiss(k1))
        assertFalse(
            "Stale worker with pre-rescan storageGeneration must be rejected",
            guard.recordOfflineMissIfCurrent(k1, externalReadyAtStart = true, storageGenAtStart = gen0)
        )
        assertFalse(guard.isOfflineMiss(k1))

        assertTrue(guard.recordCooldownIfCurrent(k1, untilMonoMs = 50_000L, reconnectEpochAtStart = ep0, nowMonoMs = 10_000L))
        assertTrue(guard.isInCooldown(k1, nowMonoMs = 20_000L))
        assertTrue("First reconnect with non-empty cooldowns must return true", guard.onNetworkReconnected())
        assertFalse("Second reconnect with empty cooldowns must return false", guard.onNetworkReconnected())
        assertFalse(
            "Stale worker with pre-reconnect epoch must not re-insert cooldown",
            guard.recordCooldownIfCurrent(k1, untilMonoMs = 90_000L, reconnectEpochAtStart = ep0, nowMonoMs = 20_000L)
        )
        assertFalse(guard.isInCooldown(k1, nowMonoMs = 20_000L))

        // Multi-thread contention: workers recording misses vs rescan/reconnect
        val pool = Executors.newFixedThreadPool(5)
        val done = CountDownLatch(5)
        val staleError = AtomicBoolean(false)
        try {
            repeat(4) { tid ->
                pool.submit {
                    try {
                        repeat(250) { step ->
                            val g = guard.currentStorageGeneration()
                            val e = guard.currentReconnectEpoch()
                            val key = TileRepository.packTileKey(14, tid, step)
                            Thread.yield()
                            guard.recordOfflineMissIfCurrent(key, true, g)
                            guard.recordCooldownIfCurrent(key, 100_000L + step, e, 1_000L)
                        }
                    } catch (_: Throwable) {
                        staleError.set(true)
                    } finally {
                        done.countDown()
                    }
                }
            }
            pool.submit {
                try {
                    repeat(100) {
                        guard.onStorageEpochAdvanced()
                        guard.onNetworkReconnected()
                        Thread.yield()
                    }
                } catch (_: Throwable) {
                    staleError.set(true)
                } finally {
                    done.countDown()
                }
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertFalse(staleError.get())
            val oldGen = guard.currentStorageGeneration()
            val oldEp = guard.currentReconnectEpoch()
            guard.onStorageEpochAdvanced()
            guard.onNetworkReconnected()
            assertFalse(guard.recordOfflineMissIfCurrent(k1, true, oldGen))
            assertFalse(guard.recordCooldownIfCurrent(k1, 200_000L, oldEp, 1_000L))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun tileMissGuard_isInCooldownUsesStrictUpperBoundAtExactExpiry() {
        val guard = TileMissGuard(maxOfflineEntries = 16, maxCooldownEntries = 16)
        val key = TileRepository.packTileKey(15, 24220, 10305)
        val ep0 = guard.currentReconnectEpoch()
        assertTrue(guard.recordCooldownIfCurrent(key, untilMonoMs = 10_000L, reconnectEpochAtStart = ep0, nowMonoMs = 5_000L))
        assertTrue("1ms before deadline must still be in cooldown", guard.isInCooldown(key, 9_999L))
        assertFalse("Exact expiry timestamp (nowMonoMs == until) must NOT be in cooldown", guard.isInCooldown(key, 10_000L))
        assertFalse("After expiry timestamp must NOT be in cooldown", guard.isInCooldown(key, 10_001L))
    }
}
