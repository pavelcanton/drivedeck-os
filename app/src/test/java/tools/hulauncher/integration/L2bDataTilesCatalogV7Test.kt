package tools.hulauncher.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import tools.hulauncher.ui.components.resolveTripHeaderChipLayout
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive behavioral, concurrency, math, and performance TDD suite for Lane L2b (27 Spec IDs):
 * MbtilesStorage, TileDiskCache, TileRepository, NightTileTinter, AppCatalogRepository, QuickApp,
 * and TripComputerWidget header layout memoization.
 */
class L2bDataTilesCatalogV7Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeDataCtx(private val root: File) : ContextWrapper(null) {
        private val filesSub = File(root, "files").apply { mkdirs() }
        private val cacheSub = File(root, "cache").apply { mkdirs() }
        private val noBackupSub = File(root, "no_backup").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesSub
        override fun getCacheDir(): File = cacheSub
        override fun getNoBackupFilesDir(): File = noBackupSub
        override fun getPackageName(): String = "tools.hulauncher"
        override fun getSystemService(name: String): Any? = null

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? = null
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? = null
        override fun unregisterReceiver(receiver: BroadcastReceiver?) = Unit
    }

    private class FakeImageBitmap : ImageBitmap {
        override val width: Int = 64
        override val height: Int = 64
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = true
        override fun readPixels(b: IntArray, sx: Int, sy: Int, w: Int, h: Int, bo: Int, s: Int) = Unit
        override fun prepareToDraw() = Unit
    }

    private fun newStubBitmap(): Bitmap =
        Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun buildPng256(fill: Byte = 0x22): ByteArray {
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
        writeChunk("IDAT", ByteArray(512) { fill }.apply { this[0] = 0x78; this[1] = 0x9C.toByte() })
        writeChunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun createSqliteMbtiles(file: File, tileCount: Int): File {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA journal_mode = DELETE")
                st.execute("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)")
                st.execute("CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row))")
            }
            if (tileCount > 0) {
                val png = buildPng256(0x33)
                conn.prepareStatement("INSERT INTO tiles VALUES (12, ?, 1280, ?)").use { ps ->
                    for (i in 0 until tileCount) {
                        ps.setInt(1, 3000 + i)
                        ps.setBytes(2, png)
                        ps.executeUpdate()
                    }
                }
            }
        }
        return file
    }

    private fun jdbcSchemaValidator(dbFile: File): Boolean = runCatching {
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
    }.getOrDefault(false)

    private fun jdbcTileCount(dbFile: File): Int = runCatching {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM tiles").use { rs ->
                    if (rs.next()) rs.getInt(1) else 0
                }
            }
        }
    }.getOrDefault(0)

    private fun awaitCatalogIdle(repo: AppCatalogRepository) {
        val scope = AppCatalogRepository::class.java.getDeclaredField("scope")
            .apply { isAccessible = true }.get(repo) as CoroutineScope
        val job = requireNotNull(scope.coroutineContext[Job])
        runBlocking {
            withTimeout(5_000L) {
                while (true) {
                    val ch = job.children.toList()
                    if (ch.isEmpty()) break
                    ch.forEach { it.join() }
                }
            }
        }
    }

    private fun awaitRepoIdle(repo: TileRepository) {
        val scope = TileRepository::class.java.getDeclaredField("scope")
            .apply { isAccessible = true }.get(repo) as CoroutineScope
        val job = requireNotNull(scope.coroutineContext[Job])
        runBlocking {
            withTimeout(5_000L) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                while (System.nanoTime() < deadline) {
                    val inFlight = TileRepository::class.java.getDeclaredField("inFlight")
                        .apply { isAccessible = true }.get(repo) as Map<*, *>
                    val anc = TileRepository::class.java.getDeclaredField("ancestorWarmInFlight")
                        .apply { isAccessible = true }.get(repo) as Map<*, *>
                    val ready = TileRepository::class.java.getDeclaredField("externalStorageReady")
                        .apply { isAccessible = true }.get(repo) as CompletableDeferred<*>
                    if (ready.isCompleted && inFlight.isEmpty() && anc.isEmpty()) break
                    Thread.sleep(15L)
                }
            }
        }
    }

    private fun newMbtilesStorageReflective(
        ctx: Context,
        assetSizeProvider: (() -> Long)? = null,
        assetCopier: ((File, () -> Unit) -> Unit)? = null,
        externalCandidatesProvider: (() -> List<File>)? = null,
        freeSpaceProvider: ((File) -> Long)? = null,
        maxExternalBytes: Long = MbtilesStorage.MAX_EXTERNAL_MBTILES_BYTES,
        externalArchiveValidator: ((File) -> Boolean)? = null,
        externalTileCountProvider: ((File, MbtilesReader) -> Int)? = null,
        storagePermissionChecker: (() -> Boolean)? = null
    ): MbtilesStorage {
        val ctors = MbtilesStorage::class.java.declaredConstructors
        val extCtor = ctors.firstOrNull { c ->
            !c.isSynthetic &&
                c.parameterTypes.size == 9 &&
                c.parameterTypes.last().name != "kotlin.jvm.internal.DefaultConstructorMarker"
        }
        if (extCtor != null) {
            extCtor.isAccessible = true
            return extCtor.newInstance(
                ctx, assetSizeProvider, assetCopier, externalCandidatesProvider,
                freeSpaceProvider, maxExternalBytes, externalArchiveValidator,
                externalTileCountProvider, storagePermissionChecker
            ) as MbtilesStorage
        }
        return MbtilesStorage(
            appContext = ctx,
            assetSizeProvider = assetSizeProvider,
            assetCopier = assetCopier,
            externalCandidatesProvider = externalCandidatesProvider,
            freeSpaceProvider = freeSpaceProvider,
            maxExternalBytes = maxExternalBytes,
            externalArchiveValidator = externalArchiveValidator
        )
    }

    // =========================================================================
    // 1. MbtilesStorage: BUG-029, BUG-030, BUG-031, BUG-032, CONCURRENCY-009, CONCURRENCY-033
    // =========================================================================

    @Test
    fun bug029_emptyExternalMbtilesEmitsEmptyTilesAndFallsThroughToPopulatedCandidate() {
        val dir = tmp.newFolder("bug029")
        val ctx = FakeDataCtx(dir)
        val emptyDb = createSqliteMbtiles(File(dir, "empty.mbtiles"), tileCount = 0)
        val fullDb = createSqliteMbtiles(File(dir, "full.mbtiles"), tileCount = 3)

        // Single empty archive must NOT mount as OK; must report EMPTY_TILES
        val onlyEmpty = newMbtilesStorageReflective(
            ctx = ctx,
            externalCandidatesProvider = { listOf(emptyDb) },
            freeSpaceProvider = { 1024L * 1024L * 1024L },
            externalArchiveValidator = ::jdbcSchemaValidator,
            externalTileCountProvider = { f, _ -> jdbcTileCount(f) }
        )
        try {
            onlyEmpty.probeExternal(forceReprobe = true)
            assertFalse("0-tile archive must not mount as available", onlyEmpty.isExternalAvailable)
            assertEquals(MbtilesDiagnosticCode.EMPTY_TILES, onlyEmpty.externalDiagnosticCode)
            assertEquals(0, onlyEmpty.externalTileCount)
        } finally {
            onlyEmpty.close()
        }

        // Empty primary candidate must fall through to populated secondary candidate
        val fallbackStorage = newMbtilesStorageReflective(
            ctx = ctx,
            externalCandidatesProvider = { listOf(emptyDb, fullDb) },
            freeSpaceProvider = { 1024L * 1024L * 1024L },
            externalArchiveValidator = ::jdbcSchemaValidator,
            externalTileCountProvider = { f, _ -> jdbcTileCount(f) }
        )
        try {
            assertTrue("Fallback to populated archive must report changed=true", fallbackStorage.probeExternal(forceReprobe = true))
            assertTrue("Populated secondary archive must mount", fallbackStorage.isExternalAvailable)
            assertEquals(MbtilesDiagnosticCode.OK, fallbackStorage.externalDiagnosticCode)
            assertEquals(3, fallbackStorage.externalTileCount)
        } finally {
            fallbackStorage.close()
        }
    }

    @Test
    fun bug030_forceReprobeAndCorruptReaderRestageStagedCopyAndReportChangedOnRecovery() {
        val dir = tmp.newFolder("bug030")
        val ctx = FakeDataCtx(dir)
        val goodDb = createSqliteMbtiles(File(dir, "good.mbtiles"), tileCount = 2)
        val validatorCalls = AtomicInteger(0)
        val storage = newMbtilesStorageReflective(
            ctx = ctx,
            externalCandidatesProvider = { listOf(goodDb) },
            freeSpaceProvider = { 1024L * 1024L * 1024L },
            externalArchiveValidator = { f -> validatorCalls.incrementAndGet(); jdbcSchemaValidator(f) },
            externalTileCountProvider = { f, _ -> jdbcTileCount(f) }
        )
        try {
            assertTrue(storage.probeExternal(forceReprobe = true))
            assertTrue(storage.isExternalAvailable)

            // Simulate runtime corruption on staged file + active reader (same size & header intact, payload corrupted)
            val stageDir = File(ctx.noBackupFilesDir, MbtilesStorage.EXTERNAL_STAGE_DIR_NAME)
            val stagedFile = File(stageDir, MbtilesStorage.STAGED_EXTERNAL_FILENAME)
            val origBytes = stagedFile.readBytes()
            val corrupted = origBytes.copyOf()
            for (i in 120 until minOf(corrupted.size, 512)) corrupted[i] = 0x5A
            stagedFile.writeBytes(corrupted)
            assertFalse("Staged bytes were corrupted in place", stagedFile.readBytes().contentEquals(origBytes))

            val extReaderField = MbtilesStorage::class.java.getDeclaredField("externalReader").apply { isAccessible = true }
            val activeReader = extReaderField.get(storage) as MbtilesReader
            activeReader.isCorrupt = true
            val openFailedField = MbtilesReader::class.java.getDeclaredField("openFailed").apply { isAccessible = true }
            openFailedField.setBoolean(activeReader, true)
            assertFalse("Corrupt reader must report unavailable", storage.isExternalAvailable)

            // Re-probing must re-stage fresh bytes from SD AND return changed=true upon recovering to healthy
            val changed = storage.probeExternal(forceReprobe = false)
            assertTrue("Recovering from runtime-corrupt reader must return changed=true", changed)
            assertTrue("Recovered reader must be available", storage.isExternalAvailable)
            assertArrayEquals(
                "Corrupted staged copy must have been re-staged from original SD source",
                origBytes,
                stagedFile.readBytes()
            )
        } finally {
            storage.close()
        }
    }

    @Test
    fun bug031_diagnoseExternalCandidateReportsPermissionDeniedWhenStoragePermissionDenied() {
        val dir = tmp.newFolder("bug031")
        val ctx = FakeDataCtx(dir)
        val missingInDeniedSd = File(dir, "Maps/siberia_auto.mbtiles")
        val storage = newMbtilesStorageReflective(
            ctx = ctx,
            externalCandidatesProvider = { listOf(missingInDeniedSd) },
            freeSpaceProvider = { 1024L * 1024L * 1024L },
            storagePermissionChecker = { false }
        )
        try {
            storage.probeExternal(forceReprobe = true)
            assertEquals(
                "Denied external storage permission must report PERMISSION_DENIED rather than MISSING_FILE",
                MbtilesDiagnosticCode.PERMISSION_DENIED,
                storage.externalDiagnosticCode
            )
        } finally {
            storage.close()
        }
    }

    @Test
    fun bug032_orphanedTmpAndBakReapedBeforeFreeSpaceChecksInEmbeddedAndExternalStaging() {
        val dir = tmp.newFolder("bug032")
        val ctx = FakeDataCtx(dir)
        val extDb = createSqliteMbtiles(File(dir, "ext.mbtiles"), tileCount = 1)
        val stageDir = File(ctx.noBackupFilesDir, MbtilesStorage.EXTERNAL_STAGE_DIR_NAME).apply { mkdirs() }
        val orphanTmp = File(stageDir, "${MbtilesStorage.STAGED_EXTERNAL_FILENAME}.deadbeef12345678.tmp").apply {
            writeBytes(ByteArray(4096) { 0x11 })
        }
        val orphanBak = File(stageDir, "${MbtilesStorage.STAGED_EXTERNAL_FILENAME}.bak").apply {
            writeBytes(ByteArray(4096) { 0x22 })
        }
        val embeddedDir = File(ctx.filesDir, "map").apply { mkdirs() }
        val embOrphanTmp = File(embeddedDir, "siberia_base_v3.mbtiles.abcdef1234567890.tmp").apply {
            writeBytes(ByteArray(4096) { 0x33 })
        }
        val embOrphanBak = File(embeddedDir, "siberia_base_v3.mbtiles.bak").apply {
            writeBytes(ByteArray(4096) { 0x44 })
        }

        val tmpExistedDuringFreeCheck = AtomicBoolean(true)
        val bakExistedDuringFreeCheck = AtomicBoolean(true)
        val embOrphansExistedDuringCopy = AtomicBoolean(true)

        val storage = newMbtilesStorageReflective(
            ctx = ctx,
            assetSizeProvider = { extDb.length() },
            assetCopier = { dst, markCreated ->
                embOrphansExistedDuringCopy.set(embOrphanTmp.exists() || embOrphanBak.exists())
                dst.writeBytes(extDb.readBytes())
                markCreated()
            },
            externalCandidatesProvider = { listOf(extDb) },
            freeSpaceProvider = {
                tmpExistedDuringFreeCheck.set(orphanTmp.exists())
                bakExistedDuringFreeCheck.set(orphanBak.exists())
                // Simulate tight head-unit budget that only passes once orphans are reaped
                if (orphanTmp.exists() || orphanBak.exists()) 1024L else 1024L * 1024L * 1024L
            },
            externalArchiveValidator = ::jdbcSchemaValidator,
            externalTileCountProvider = { f, _ -> jdbcTileCount(f) }
        )
        try {
            storage.mountEmbedded(forceReprobe = true)
            assertFalse("Orphan embedded .tmp/.bak must be reaped BEFORE extraction", embOrphansExistedDuringCopy.get())

            assertTrue(storage.probeExternal(forceReprobe = true))
            assertFalse("Orphan external .tmp must be reaped BEFORE free-space check", tmpExistedDuringFreeCheck.get())
            assertFalse("Orphan external .bak must be reaped BEFORE free-space check", bakExistedDuringFreeCheck.get())
            assertTrue("External archive must stage once orphan bytes are reclaimed", storage.isExternalAvailable)
        } finally {
            storage.close()
        }
    }

    @Test
    fun concurrency009_probeExternalPublishesDiagnosticAndTileCountAtomicallyWithClose() {
        val dir = tmp.newFolder("conc009")
        val ctx = FakeDataCtx(dir)
        val extDb = createSqliteMbtiles(File(dir, "ext.mbtiles"), tileCount = 5)
        val tornObserved = AtomicBoolean(false)

        for (round in 0 until 10) {
            val enteredValidate = CountDownLatch(1)
            val allowValidateFinish = CountDownLatch(1)
            val storage = newMbtilesStorageReflective(
                ctx = ctx,
                externalCandidatesProvider = { listOf(extDb) },
                freeSpaceProvider = { 1024L * 1024L * 1024L },
                externalArchiveValidator = { f ->
                    enteredValidate.countDown()
                    allowValidateFinish.await(2, TimeUnit.SECONDS)
                    jdbcSchemaValidator(f)
                },
                externalTileCountProvider = { f, _ -> jdbcTileCount(f) }
            )
            val t = Thread {
                storage.probeExternal(forceReprobe = true)
            }.apply { isDaemon = true }
            t.start()
            assertTrue(enteredValidate.await(2, TimeUnit.SECONDS))
            storage.close()
            allowValidateFinish.countDown()
            t.join(2_000L)
            assertFalse(t.isAlive)
            // After close(), probeExternal must NEVER publish torn OK diagnostic or non-zero tile count
            if (storage.isExternalAvailable ||
                storage.externalTileCount != 0 ||
                storage.externalDiagnosticCode == MbtilesDiagnosticCode.OK
            ) {
                tornObserved.set(true)
            }
        }
        assertFalse(
            "probeExternal must not publish OK diagnostic or non-zero externalTileCount after close()",
            tornObserved.get()
        )
    }

    @Test
    fun concurrency033_mountEmbeddedCopiesOutsideStorageLockSoCloseNeverBlocks() {
        val dir = tmp.newFolder("conc033")
        val ctx = FakeDataCtx(dir)
        // Part A: Direct MbtilesStorage.close() does not block on embedded copy
        val copyStarted = CountDownLatch(1)
        val releaseCopy = CountDownLatch(1)
        val storage = MbtilesStorage(
            appContext = ctx,
            assetSizeProvider = { 200_000L },
            assetCopier = { dst, markCreated ->
                copyStarted.countDown()
                releaseCopy.await(5, TimeUnit.SECONDS)
                dst.writeBytes(ByteArray(200_000))
                markCreated()
            }
        )
        val mountThread = Thread { storage.mountEmbedded(forceReprobe = false) }.apply { isDaemon = true }
        mountThread.start()
        try {
            assertTrue("Embedded extraction must start", copyStarted.await(3, TimeUnit.SECONDS))
            val closeDone = CountDownLatch(1)
            val closeThread = Thread { storage.close(); closeDone.countDown() }.apply { isDaemon = true }
            closeThread.start()
            assertTrue("MbtilesStorage.close() must return immediately during embedded copy", closeDone.await(500, TimeUnit.MILLISECONDS))
            assertFalse(storage.isEmbeddedAvailable)
        } finally {
            releaseCopy.countDown()
            mountThread.join(2_000L)
            storage.close()
        }

        // Part B: End-to-end TileRepository.close() must NOT block on storageLock and must immediately close MbtilesStorage
        val repoDir = tmp.newFolder("conc033_repo")
        val repoCtx = FakeDataCtx(repoDir)
        val repoCopyStarted = CountDownLatch(1)
        val releaseRepoCopy = CountDownLatch(1)
        val repoStorage = MbtilesStorage(
            appContext = repoCtx,
            assetSizeProvider = { 200_000L },
            assetCopier = { dst, markCreated ->
                repoCopyStarted.countDown()
                releaseRepoCopy.await(5, TimeUnit.SECONDS)
                dst.writeBytes(ByteArray(200_000))
                markCreated()
            },
            externalCandidatesProvider = { emptyList() }
        )
        val repo = TileRepository(repoCtx, initialNight = true, mbtilesStorageOverride = repoStorage, isOnlineOverride = { false })
        try {
            assertTrue("TileRepository cold-boot mountEmbedded must start", repoCopyStarted.await(3, TimeUnit.SECONDS))
            val repoCloseDone = CountDownLatch(1)
            val closeThread = Thread { repo.close(); repoCloseDone.countDown() }.apply { isDaemon = true }
            closeThread.start()
            assertTrue("TileRepository.close() must return < 500ms without blocking on embedded extraction", repoCloseDone.await(500, TimeUnit.MILLISECONDS))
            val closedField = MbtilesStorage::class.java.getDeclaredField("closed").apply { isAccessible = true }
            assertTrue("TileRepository.close() must immediately signal MbtilesStorage.closed=true", closedField.getBoolean(repoStorage))
        } finally {
            releaseRepoCopy.countDown()
            repo.close()
        }
    }

    // =========================================================================
    // 2. TileDiskCache: BUG-033, CONCURRENCY-010, CONCURRENCY-011, PERF-003, BUG-110, ARCH-010
    // =========================================================================

    @Test
    fun arch010_tileDiskCacheBreaksCycleWithTileRepositoryViaDataTileGuards() {
        // Verify DataTileGuards owns packTileKey/unpackZ/unpackX/unpackY and data/ has zero file-level cycles
        val packMethod = DataTileGuards::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("packTileKey") && it.parameterCount == 3
        }
        assertNotNull("DataTileGuards must expose packTileKey(z, x, y)", packMethod)
        val packed = packMethod!!.invoke(DataTileGuards, 16, 48123, 21456) as Long
        assertEquals(TileRepository.packTileKey(16, 48123, 21456), packed)

        val dataDir = listOf(
            File("src/main/java/tools/hulauncher/data"),
            File("app/src/main/java/tools/hulauncher/data"),
            File("source/app/src/main/java/tools/hulauncher/data")
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expected tools/hulauncher/data source dir", dataDir)
        val ktFiles = dataDir!!.listFiles { f -> f.isFile && f.name.endsWith(".kt") }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected Kotlin source files in data/", ktFiles.isNotEmpty())
        val tileDiskCacheSrc = ktFiles.first { it.name == "TileDiskCache.kt" }.readText()
        assertFalse("TileDiskCache.kt must not reference TileRepository (ARCH-010)", tileDiskCacheSrc.contains("TileRepository."))

        // Verify zero bidirectional / multi-file cycles across ALL data/*.kt files (Tarjan SCC)
        val declRe = Regex("""(?m)^\s*(?:(?:public|internal|private|sealed|data|enum|open|abstract|value)\s+)*(?:class|object|interface)\s+([A-Z][A-Za-z0-9_]*)""")
        fun stripCommentsAndStrings(src: String): String {
            val out = StringBuilder(src.length)
            var i = 0; val n = src.length
            while (i < n) {
                val c = src[i]
                if (c == '/' && i + 1 < n && src[i + 1] == '/') {
                    while (i < n && src[i] != '\n') i++
                } else if (c == '/' && i + 1 < n && src[i + 1] == '*') {
                    i += 2; while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) i++; i = minOf(i + 2, n)
                } else if (c == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"') {
                    i += 3; while (i + 2 < n && !(src[i] == '"' && src[i + 1] == '"' && src[i + 2] == '"')) i++; i = minOf(i + 3, n)
                    out.append("\"\"")
                } else if (c == '"') {
                    i++; while (i < n && src[i] != '"') { if (src[i] == '\\') i += 2 else i++ }; if (i < n) i++
                    out.append("\"\"")
                } else {
                    out.append(c); i++
                }
            }
            return out.toString()
        }
        val symbolToFile = HashMap<String, String>()
        val fileTexts = LinkedHashMap<String, String>()
        for (f in ktFiles) {
            val stripped = stripCommentsAndStrings(f.readText())
            fileTexts[f.name] = stripped
            for (m in declRe.findAll(stripped)) symbolToFile[m.groupValues[1]] = f.name
        }
        val adj = fileTexts.keys.associateWith { LinkedHashSet<String>() }
        for ((fname, text) in fileTexts) {
            for ((sym, owner) in symbolToFile) {
                if (owner != fname && Regex("""\b${Regex.escape(sym)}\b""").containsMatchIn(text)) {
                    adj[fname]!!.add(owner)
                }
            }
        }
        val idxMap = HashMap<String, Int>(); val lowMap = HashMap<String, Int>()
        val stack = ArrayDeque<String>(); val onStack = HashSet<String>()
        val sccs = ArrayList<List<String>>(); var nextIdx = 0
        fun dfs(v: String) {
            idxMap[v] = nextIdx; lowMap[v] = nextIdx; nextIdx++
            stack.addLast(v); onStack.add(v)
            for (w in adj[v].orEmpty()) {
                if (w !in idxMap) { dfs(w); lowMap[v] = minOf(lowMap[v]!!, lowMap[w]!!) }
                else if (w in onStack) lowMap[v] = minOf(lowMap[v]!!, idxMap[w]!!)
            }
            if (lowMap[v] == idxMap[v]) {
                val comp = ArrayList<String>()
                while (true) {
                    val w = stack.removeLast(); onStack.remove(w); comp.add(w)
                    if (w == v) break
                }
                if (comp.size > 1) sccs.add(comp)
            }
        }
        for (v in fileTexts.keys) if (v !in idxMap) dfs(v)
        assertTrue("data/ must have ZERO intra-package file cycles, found SCCs=$sccs", sccs.isEmpty())
    }

    @Test
    fun bug033_pruneFailurePreservesIndexAndTruncatedScanKeepsConservativeQuotaTracking() {
        val dir = tmp.newFolder("bug033")
        val ctx = FakeDataCtx(dir)
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        val tile = buildPng256(0x55)

        // Part A: Truncated scan (maxScanFiles = 3 while 5 files exist on disk) must NOT drop quota below cap
        val cache = TileDiskCache(
            appContext = ctx,
            usableSpaceProvider = { 512L * 1024L * 1024L },
            maxPruneScanFiles = 3,
            maxCacheBytes = 2_000L
        )
        try {
            cache.initForTesting(cacheDir, isExternal = false)
            for (i in 0 until 5) {
                val f = File(cacheDir, "14/100/$i.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(1_000) { i.toByte() })
                    setLastModified(10_000L + i * 1_000L)
                }
                assertTrue(f.isFile)
            }
            cache.rescanZoomIndex()
            cache.pruneIfNeeded()
            val rootStateField = TileDiskCache::class.java.getDeclaredField("rootState").apply { isAccessible = true }
            val state = rootStateField.get(cache)!!
            val approxBytes = (state.javaClass.getDeclaredField("approxBytes").apply { isAccessible = true }.get(state) as AtomicLong).get()
            val approxCount = (state.javaClass.getDeclaredField("approxFileCount").apply { isAccessible = true }.get(state) as AtomicInteger).get()
            assertTrue(
                "Truncated prune scan must keep conservative quota tracking (approxBytes < 0 or approxCount >= maxScanFiles), got bytes=$approxBytes count=$approxCount",
                approxBytes < 0L || approxCount >= 3
            )

            // Part B: Aborted prune (maxBytes = -1) must NOT wipe existing in-memory cached keys
            val cache2 = TileDiskCache(
                appContext = ctx,
                usableSpaceProvider = { 512L * 1024L * 1024L },
                maxPruneScanFiles = 100,
                maxCacheBytes = 10_000_000L
            )
            val cacheDir2 = File(dir, "cache2").apply { mkdirs() }
            cache2.initForTesting(cacheDir2, isExternal = false)
            assertTrue(cache2.writeAtomic(12, 10, 20, tile))
            // Force invalid negative maxCacheBytes via reflection to trigger pruneDirectoryWithSummary guard abort
            TileDiskCache::class.java.getDeclaredField("maxCacheBytes").apply { isAccessible = true }.setLong(cache2, -1L)
            cache2.pruneIfNeeded()
            assertArrayEquals(
                "Aborted prune must NOT wipe in-memory index causing cache blackout",
                tile,
                cache2.read(12, 10, 20)
            )
            cache2.close()
        } finally {
            cache.close()
        }
    }

    @Test
    fun concurrency010_evictIndexedKeyAndPruneNeverDropConcurrentlyRewrittenTile() {
        val dir = tmp.newFolder("conc010")
        val ctx = FakeDataCtx(dir)
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        val cache = TileDiskCache(
            appContext = ctx,
            usableSpaceProvider = { 512L * 1024L * 1024L },
            maxPruneScanFiles = 500,
            maxCacheBytes = 50_000L
        )
        val pool = Executors.newFixedThreadPool(8)
        try {
            cache.initForTesting(cacheDir, isExternal = false)
            // Seed old tiles so prune runs and deletes entries while writers concurrently rewrite overlapping keys
            for (i in 0 until 40) {
                val f = File(cacheDir, "14/200/$i.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(2_000) { i.toByte() })
                    setLastModified(1_000L + i * 100L)
                }
                assertTrue(f.isFile)
            }
            cache.rescanZoomIndex()
            val payload = buildPng256(0x66)
            val start = CountDownLatch(1)
            val done = CountDownLatch(8)
            val failed = AtomicReference<Throwable?>(null)

            // 6 writer threads repeatedly rewrite tiles in zoom 14 and zoom 15
            repeat(6) { tid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(30) { step ->
                            val z = if (step % 2 == 0) 14 else 15
                            cache.writeAtomic(z, 200, tid, payload)
                            cache.read(z, 200, tid)
                        }
                    } catch (t: Throwable) {
                        failed.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            // 2 pruner threads trigger prune concurrently with writes
            repeat(2) {
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(10) { cache.pruneIfNeeded() }
                    } catch (t: Throwable) {
                        failed.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertNull("Concurrent write/read/prune threw: ${failed.get()}", failed.get())

            // Deterministic stale-generation TOCTOU check: an eviction carrying a pre-write generation MUST NOT erase a concurrently rewritten key!
            val rootStateField = TileDiskCache::class.java.getDeclaredField("rootState").apply { isAccessible = true }
            val st = rootStateField.get(cache)!!
            val writeSeq = st.javaClass.getDeclaredField("writeSeq").apply { isAccessible = true }.get(st) as AtomicLong
            val payloadV1 = buildPng256(0x12)
            val payloadV2 = buildPng256(0x34)
            assertTrue(cache.writeAtomic(14, 200, 99, payloadV1))
            val staleGen = writeSeq.get()
            assertTrue(cache.writeAtomic(14, 200, 99, payloadV2))
            val evictWithGen = TileDiskCache::class.java.declaredMethods.firstOrNull {
                it.name == "evictIndexedKey" && it.parameterTypes.size == 4
            }
            assertNotNull("TileDiskCache.evictIndexedKey must accept expectedWriteGen for TOCTOU protection", evictWithGen)
            evictWithGen!!.isAccessible = true
            evictWithGen.invoke(cache, st, TileRepository.packTileKey(14, 200, 99), -1L, staleGen)
            assertArrayEquals(
                "Stale-generation evictIndexedKey must NOT poison concurrently rewritten tile out of O(1) index",
                payloadV2,
                cache.read(14, 200, 99)
            )
            val keyGensField = st.javaClass.declaredFields.firstOrNull { it.name == "keyWriteGens" }
            assertNotNull("CacheRootState must track per-key keyWriteGens for prune/evict TOCTOU safety", keyGensField)

            // Every tile present on disk after the race MUST be readable through the O(1) index (never poisoned!)
            for (z in listOf(14, 15)) {
                for (tid in 0 until 6) {
                    val onDisk = File(cacheDir, "$z/200/$tid.png")
                    if (onDisk.isFile) {
                        assertNotNull(
                            "Tile $z/200/$tid.png exists on disk but was poisoned out of in-memory index!",
                            cache.read(z, 200, tid)
                        )
                    }
                }
            }
        } finally {
            cache.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun concurrency011_tileDiskCacheCloseGatesWritesAndPreventsPostCloseResurrection() {
        val dir = tmp.newFolder("conc011")
        val ctx = FakeDataCtx(dir)
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        val cache = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
        cache.initForTesting(cacheDir, isExternal = false)
        assertTrue(cache.writeAtomic(12, 1, 1, buildPng256(0x11)))

        cache.close()

        // Post-close writes MUST be rejected and MUST NOT create any file on disk
        assertFalse("writeAtomic must return false after close()", cache.writeAtomic(12, 1, 2, buildPng256(0x22)))
        assertFalse("Post-close write must not create tile on disk", File(cacheDir, "12/1/2.png").exists())

        // Post-close init() must NOT resurrect rootState
        cache.init()
        assertFalse("writeAtomic must stay closed even if init() is called after close()", cache.writeAtomic(12, 1, 3, buildPng256(0x33)))
        assertFalse(File(cacheDir, "12/1/3.png").exists())
    }

    @Test
    fun perf003_pruneGatingZoomIndexVisitedBudgetAndCachedStatfs() {
        val dir = tmp.newFolder("perf003")
        val ctx = FakeDataCtx(dir)
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        val clock = AtomicLong(10_000L)
        val statfsCalls = AtomicInteger(0)
        val cache = TileDiskCache(
            appContext = ctx,
            nowMonoMs = { clock.get() },
            usableSpaceProvider = { statfsCalls.incrementAndGet(); 512L * 1024L * 1024L },
            maxPruneScanFiles = 1_000,
            maxCacheBytes = 10_000_000L
        )
        try {
            cache.initForTesting(cacheDir, isExternal = false)
            val payload = buildPng256(0x77)
            // 1) StatFs caching across 16 consecutive writes under ample free space
            repeat(16) { i ->
                assertTrue(cache.writeAtomic(13, 10, i, payload))
            }
            assertTrue(
                "ensureFreeSpaceForWrite must cache statfs across writes (expected <= 4 calls for 16 writes, got ${statfsCalls.get()})",
                statfsCalls.get() <= 4
            )

            // 2) Non-forced background prune skips unnecessary walk when under watermark / within interval
            val staleTmp = File(cacheDir, "13/10/99.png.deadbeef12345678.tmp").apply {
                writeBytes(ByteArray(16))
                setLastModified(System.currentTimeMillis() - 120_000L)
            }
            val pruneWithFlag = TileDiskCache::class.java.declaredMethods.firstOrNull {
                it.name == "pruneIfNeeded" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }
            assertNotNull("TileDiskCache must expose pruneIfNeeded(force: Boolean) for watermark/interval gating", pruneWithFlag)
            pruneWithFlag!!.invoke(cache, false)
            assertTrue(
                "Non-forced pruneIfNeeded(false) under watermark must skip full 25k FUSE walk",
                staleTmp.exists()
            )
            cache.pruneIfNeeded() // forced explicit call still reaps stale .tmp & persists .prune_meta
            assertFalse("Explicit pruneIfNeeded() must still perform full walk", staleTmp.exists())

            // 2b) Cold-boot restart on populated cache MUST restore persisted watermark and skip pruneIfNeeded(false) walk!
            cache.close()
            val coldBootTmp = File(cacheDir, "13/10/98.png.cafebabe12345678.tmp").apply {
                writeBytes(ByteArray(16))
                setLastModified(System.currentTimeMillis() - 120_000L)
            }
            val coldBootCache = TileDiskCache(
                appContext = ctx,
                nowMonoMs = { clock.get() },
                usableSpaceProvider = { 512L * 1024L * 1024L },
                maxPruneScanFiles = 1_000,
                maxCacheBytes = 10_000_000L
            )
            try {
                coldBootCache.initForTesting(cacheDir, isExternal = false)
                pruneWithFlag.invoke(coldBootCache, false)
                assertTrue(
                    "Cold-boot pruneIfNeeded(false) on previously tracked under-watermark cache must skip 25k walk",
                    coldBootTmp.exists()
                )
            } finally {
                coldBootCache.close()
            }

            // 3) ensureZoomKeysIndexed visited-entry DoS budget trips indexOverflowed on many empty x dirs
            val dosDir = File(dir, "dos_cache").apply { mkdirs() }
            val zDir = File(dosDir, "14").apply { mkdirs() }
            // Create 300 empty numeric x directories and invoke with low maxZoomIndexVisited cap or verify budget exists
            for (x in 0 until 300) File(zDir, x.toString()).mkdir()
            val cacheDos = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
            try {
                val maxVisField = TileDiskCache::class.java.declaredFields.firstOrNull { it.name == "maxZoomIndexVisited" }
                assertNotNull("TileDiskCache must enforce bounded maxZoomIndexVisited budget in ensureZoomKeysIndexed", maxVisField)
                maxVisField!!.isAccessible = true
                maxVisField.setInt(cacheDos, 50)
                cacheDos.initForTesting(dosDir, isExternal = false)
                assertNull(cacheDos.read(14, 0, 0))
                val st = TileDiskCache::class.java.getDeclaredField("rootState").apply { isAccessible = true }.get(cacheDos)!!
                val overflowed = (st.javaClass.getDeclaredField("indexOverflowed").apply { isAccessible = true }.get(st) as AtomicBoolean).get()
                assertTrue("Exceeding visited-entry budget in ensureZoomKeysIndexed must set indexOverflowed=true", overflowed)
            } finally {
                cacheDos.close()
            }
        } finally {
            cache.close()
        }
    }

    @Test
    fun bug110_cleanupStopsAtRootOverwriteAtCapNoOverflowCanonicalSegmentsAndSaturatingMath() {
        val dir = tmp.newFolder("bug110")
        val ctx = FakeDataCtx(dir)
        // 1) cleanupTouchedParents must never delete root's parent when a depth-1 .tmp is reaped inside root
        val parentWrapper = File(dir, "wrapper").apply { mkdirs() }
        val cacheRoot = File(parentWrapper, "cache_root").apply { mkdirs() }
        val depth1Tmp = File(cacheRoot, "orphan.tmp").apply {
            writeBytes(ByteArray(8))
            setLastModified(1_000L)
        }
        assertEquals(1, TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 10_000L, maxScanFiles = 100))
        assertFalse(depth1Tmp.exists())
        assertTrue("cacheRoot must survive depth-1 deletion", cacheRoot.exists())
        assertTrue("cacheRoot.parentFile must never be touched/deleted by cleanupTouchedParents", parentWrapper.exists())

        // 2) Saturating staleTmpCutoff underflow (nowEpochMs = 1000L, staleTmpAgeMs = Long.MAX_VALUE)
        val recentTmp = File(cacheRoot, "recent.tmp").apply {
            writeBytes(ByteArray(8))
            setLastModified(500L)
        }
        assertEquals(
            "Underflowing staleTmpAgeMs must clamp cutoff to Long.MIN_VALUE and NOT reap valid recent .tmp",
            0,
            TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 10_000L, maxScanFiles = 100, staleTmpAgeMs = Long.MAX_VALUE, nowEpochMs = 1_000L)
        )
        assertTrue(recentTmp.exists())

        // 3) Non-canonical segment "01.png" must NOT collide with canonical "1.png" in index
        val nonCanonRoot = File(dir, "noncanon").apply { mkdirs() }
        File(nonCanonRoot, "12/01/01.png").apply {
            parentFile?.mkdirs()
            writeBytes(buildPng256(0x01))
        }
        val cacheCanon = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
        try {
            cacheCanon.initForTesting(nonCanonRoot, isExternal = false)
            assertNull("Non-canonical 12/01/01.png must not satisfy canonical read(12,1,1)", cacheCanon.read(12, 1, 1))
            val st = TileDiskCache::class.java.getDeclaredField("rootState").apply { isAccessible = true }.get(cacheCanon)!!
            val map = st.javaClass.getDeclaredField("cachedKeySizes").apply { isAccessible = true }.get(st) as Map<*, *>
            assertTrue("Non-canonical segments must not populate cachedKeySizes", map.isEmpty())

            // 4) Overwriting an existing key when cachedKeySizes.size == MAX_INDEXED_KEYS must NOT trip indexOverflowed
            val capCacheDir = File(dir, "cap_overwrite").apply { mkdirs() }
            cacheCanon.initForTesting(capCacheDir, isExternal = false)
            assertTrue(cacheCanon.writeAtomic(12, 1, 1, buildPng256(0x41)))
            val st2 = TileDiskCache::class.java.getDeclaredField("rootState").apply { isAccessible = true }.get(cacheCanon)!!
            @Suppress("UNCHECKED_CAST")
            val keysMap = st2.javaClass.getDeclaredField("cachedKeySizes").apply { isAccessible = true }.get(st2) as ConcurrentHashMap<Long, Int>
            // Fill to MAX_INDEXED_KEYS (65_536) synthetically
            for (k in 0 until 65_535) keysMap[1_000_000L + k] = 600
            assertEquals(65_536, keysMap.size)
            val countBefore = (st2.javaClass.getDeclaredField("approxFileCount").apply { isAccessible = true }.get(st2) as AtomicInteger).get()
            assertTrue(cacheCanon.writeAtomic(12, 1, 1, buildPng256(0x42)))
            val overflowAfter = (st2.javaClass.getDeclaredField("indexOverflowed").apply { isAccessible = true }.get(st2) as AtomicBoolean).get()
            val countAfter = (st2.javaClass.getDeclaredField("approxFileCount").apply { isAccessible = true }.get(st2) as AtomicInteger).get()
            assertFalse("Overwriting existing key at MAX_INDEXED_KEYS must NOT trip indexOverflowed", overflowAfter)
            assertEquals("Overwriting existing key must NOT increment approxFileCount", countBefore, countAfter)
        } finally {
            cacheCanon.close()
        }
    }

    // =========================================================================
    // 3. TileRepository & NightTileTinter & TripComputerWidget:
    //    BUG-034, BUG-035, CONCURRENCY-012, CONCURRENCY-013, PERF-010, BUG-111, CONCURRENCY-034, PERF-007, PERF-016
    // =========================================================================

    @Test
    fun bug034_permanentTintFailedFallsThroughAndRecordsCooldownDistinctFromTransientOom() {
        val dir = tmp.newFolder("bug034")
        val ctx = FakeDataCtx(dir)
        val cache = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        cache.initForTesting(cacheDir, isExternal = false)
        assertTrue(cache.writeAtomic(14, 12, 34, buildPng256(0x44)))
        val repo = TileRepository(
            context = ctx,
            initialNight = true,
            mbtilesStorageOverride = MbtilesStorage(ctx, externalCandidatesProvider = { emptyList() }),
            diskCacheOverride = cache,
            bitmapDecoderOverride = { _, _, _ -> newStubBitmap() to false },
            nightTinterOverride = { NightTileTinter.TintResult.FAILED },
            isOnlineOverride = { false }
        )
        try {
            val mapTint = TileRepository::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("mapNightTintResult") && it.parameterCount == 1
            }
            assertNotNull("TileRepository must expose mapNightTintResult distinguishing TintResult.FAILED from OOM", mapTint)
            mapTint!!.isAccessible = true
            val failedOutcome = mapTint.invoke(repo, NightTileTinter.TintResult.FAILED) as Enum<*>
            val oomOutcome = mapTint.invoke(repo, NightTileTinter.TintResult.OOM) as Enum<*>
            val okOutcome = mapTint.invoke(repo, NightTileTinter.TintResult.TINTED) as Enum<*>
            assertEquals("Permanent TintResult.FAILED must map to INVALID_OR_EMPTY for tier fallback & cooldown", "INVALID_OR_EMPTY", failedOutcome.name)
            assertEquals("Transient TintResult.OOM must map to TRANSIENT_ERROR", "TRANSIENT_ERROR", oomOutcome.name)
            assertEquals("TintResult.TINTED must map to STORED", "STORED", okOutcome.name)
        } finally {
            repo.close()
        }
    }

    @Test
    fun bug035_tileRepositoryScopeHasCoroutineExceptionHandlerAndInitSurvivesStorageThrow() {
        val dir = tmp.newFolder("bug035")
        val ctx = FakeDataCtx(dir)
        val shouldThrow = AtomicBoolean(true)
        val goodDb = createSqliteMbtiles(File(dir, "good.mbtiles"), tileCount = 3)
        val diskCache = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
        val storage = newMbtilesStorageReflective(
            ctx = ctx,
            externalCandidatesProvider = {
                if (shouldThrow.get()) throw IllegalStateException("simulated SD FUSE fault")
                else listOf(goodDb)
            },
            freeSpaceProvider = { 1024L * 1024L * 1024L },
            externalArchiveValidator = ::jdbcSchemaValidator,
            externalTileCountProvider = { f, _ -> jdbcTileCount(f) }
        )
        val repo = TileRepository(
            context = ctx,
            initialNight = true,
            mbtilesStorageOverride = storage,
            diskCacheOverride = diskCache,
            isOnlineOverride = { false }
        )
        try {
            val scope = TileRepository::class.java.getDeclaredField("scope")
                .apply { isAccessible = true }.get(repo) as CoroutineScope
            assertNotNull(
                "TileRepository.scope must attach a CoroutineExceptionHandler",
                scope.coroutineContext[CoroutineExceptionHandler]
            )
            val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady")
                .apply { isAccessible = true }.get(repo) as CompletableDeferred<*>
            runBlocking { withTimeout(3_000L) { extReady.await() } }
            assertTrue("externalStorageReady must complete even if storage probe throws", extReady.isCompleted)
            assertFalse("Cold-boot probe throw must report hasExternalMbtiles=false", repo.status.value.hasExternalMbtiles)
            assertTrue(
                "Cold-boot probe throw must update externalDiagnostic away from UNVALIDATED/OK, got ${repo.status.value.externalDiagnostic}",
                repo.status.value.externalDiagnostic != MbtilesDiagnosticCode.UNVALIDATED &&
                    repo.status.value.externalDiagnostic != MbtilesDiagnosticCode.OK
            )
            assertEquals(0, repo.status.value.externalTileCount)
            assertTrue("diskCache must still initialize even when external MBTiles probe throws", diskCache.isWritableForOnlineCaching())

            // Recover to healthy mount, then throw on rescanStorage() -> status must NOT stay stale OK!
            shouldThrow.set(false)
            repo.rescanStorage()
            val deadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline1 && !repo.status.value.hasExternalMbtiles) Thread.sleep(20L)
            assertTrue(repo.status.value.hasExternalMbtiles)
            assertEquals(MbtilesDiagnosticCode.OK, repo.status.value.externalDiagnostic)

            shouldThrow.set(true)
            repo.rescanStorage()
            val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline2 && repo.status.value.hasExternalMbtiles) Thread.sleep(20L)
            assertFalse("Throwing rescanStorage() must clear stale hasExternalMbtiles", repo.status.value.hasExternalMbtiles)
            assertTrue(
                "Throwing rescanStorage() must clear stale OK diagnostic",
                repo.status.value.externalDiagnostic != MbtilesDiagnosticCode.OK
            )
            assertEquals(0, repo.status.value.externalTileCount)
        } finally {
            repo.close()
        }
    }

    @Test
    fun concurrency012_rescanStorageRunsOffTileWorkerDispatcherAndCoalescesBursts() {
        val dir = tmp.newFolder("conc012")
        val ctx = FakeDataCtx(dir)
        val probeCalls = AtomicInteger(0)
        val firstProbeEntered = CountDownLatch(1)
        val releaseFirstProbe = CountDownLatch(1)
        val storage = MbtilesStorage(
            appContext = ctx,
            externalCandidatesProvider = {
                val n = probeCalls.incrementAndGet()
                if (n == 2) {
                    firstProbeEntered.countDown()
                    releaseFirstProbe.await(3, TimeUnit.SECONDS)
                }
                emptyList()
            }
        )
        val cache = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        cache.initForTesting(cacheDir, isExternal = false)
        assertTrue(cache.writeAtomic(12, 5, 5, buildPng256(0x21)))

        val decodedWhileRescanning = CountDownLatch(1)
        val repo = TileRepository(
            context = ctx,
            initialNight = false,
            mbtilesStorageOverride = storage,
            diskCacheOverride = cache,
            bitmapDecoderOverride = { _, _, _ -> decodedWhileRescanning.countDown(); newStubBitmap() to false },
            isOnlineOverride = { false }
        )
        try {
            val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady")
                .apply { isAccessible = true }.get(repo) as CompletableDeferred<*>
            runBlocking { withTimeout(3_000L) { extReady.await() } }

            // Fire 10 rapid rescanStorage() bursts; probe #2 blocks on barrier while tile decode MUST still run!
            repeat(10) { repo.rescanStorage() }
            assertTrue("First rescan probe must start", firstProbeEntered.await(3, TimeUnit.SECONDS))

            // Tile worker dispatcher must NOT be starved by blocked storage probe
            repo.getTileOrSchedule(12, 5, 5)
            assertTrue(
                "Tile decode must execute unstarved on tileWorkerDispatcher while rescanStorage blocks on storageInitDispatcher",
                decodedWhileRescanning.await(2, TimeUnit.SECONDS)
            )

            releaseFirstProbe.countDown()
            Thread.sleep(250L)
            // Initial probe (1) + active rescan (2) + at most 1 coalesced trailing rescan (3)
            assertTrue(
                "10 burst rescanStorage() calls must coalesce to <= 4 total probes (got ${probeCalls.get()})",
                probeCalls.get() <= 4
            )
        } finally {
            releaseFirstProbe.countDown()
            repo.close()
        }
    }

    @Test
    fun concurrency013_inBitmapReuseRequiresExplicitFrameFenceAdvancementNotWallTimeAlone() {
        val dir = tmp.newFolder("conc013")
        val ctx = FakeDataCtx(dir)
        val repo = TileRepository(ctx, initialNight = true, isOnlineOverride = { false })
        try {
            val onFrameMethod = TileRepository::class.java.declaredMethods.firstOrNull {
                it.name == "onMapFrameDrawn" && it.parameterCount == 0
            }
            assertNotNull("TileRepository must expose onMapFrameDrawn() frame fence signal", onFrameMethod)

            // Seed 5 pooled bitmaps evicted at monoMs = 1_000 (well past 250ms wall-time quarantine)
            repeat(5) { i ->
                assertTrue(repo.offerToReusePoolIfAllowed(newStubBitmap(), evictedMonoMs = 1_000L + i, sdkInt = 30))
            }
            assertEquals(5, repo.reusePoolSizeForTest())

            val acquireMethod = TileRepository::class.java.getDeclaredMethod("acquireReusableBitmap")
                .apply { isAccessible = true }
            // With 0 frames drawn after eviction (frozen RenderThread / backgrounded DisplayList), MUST NOT reuse!
            assertNull(
                "acquireReusableBitmap must return null when RenderThread frame fence has not advanced",
                acquireMethod.invoke(repo)
            )
            assertEquals("Pool entries must remain quarantined until frame fence advances", 5, repo.reusePoolSizeForTest())

            // Advancing only 1 frame is still insufficient (requires >= 2 committed frames)
            onFrameMethod!!.invoke(repo)
            assertNull("Single frame fence is not yet safe for DisplayList release", acquireMethod.invoke(repo))

            // After 2nd committed frame, bitmap leaves reuse pool cleanly (pool eligibility check runs on real/stub Bitmap)
            onFrameMethod.invoke(repo)
            acquireMethod.invoke(repo)
            assertTrue(
                "Once >= 2 frames have committed after eviction, oldest quarantined entry must be dequeued",
                repo.reusePoolSizeForTest() < 5
            )
        } finally {
            repo.close()
        }
    }

    @Test
    fun perf010_boundedInFlightAncestorAndDiskQueuesWithIntermediateAncestorDeduplication() {
        val dir = tmp.newFolder("perf010")
        val ctx = FakeDataCtx(dir)
        val cache = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        cache.initForTesting(cacheDir, isExternal = false)
        // Put a shared z=10 ancestor on disk; request 8 sibling misses at z=12 sharing (10, 100, 100)
        assertTrue(cache.writeAtomic(10, 100, 100, buildPng256(0x5A)))

        val blockFirstFetch = CountDownLatch(1)
        val ancestorDecodeCount = AtomicInteger(0)
        val repo = TileRepository(
            context = ctx,
            initialNight = false,
            mbtilesStorageOverride = MbtilesStorage(ctx, externalCandidatesProvider = { emptyList() }),
            diskCacheOverride = cache,
            bitmapDecoderOverride = { _, _, _ ->
                ancestorDecodeCount.incrementAndGet()
                Thread.sleep(60L)
                newStubBitmap() to false
            },
            tileHttpFetcherOverride = { _, _, _ ->
                blockFirstFetch.await(3, TimeUnit.SECONDS)
                null
            },
            isOnlineOverride = { true }
        )
        try {
            val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady")
                .apply { isAccessible = true }.get(repo) as CompletableDeferred<*>
            runBlocking { withTimeout(3_000L) { extReady.await() } }

            // 1) Burst 48 obsolete off-screen tiles, then 12 latest-viewport tiles -> bounded <= 48 AND all 12 latest admitted!
            for (i in 0 until 48) repo.getTileOrSchedule(16, 1000 + i, 2000 + i)
            val latestKeys = (0 until 12).map { j ->
                repo.getTileOrSchedule(16, 5000 + j, 6000 + j)
                TileRepository.packTileKey(16, 5000 + j, 6000 + j)
            }
            val inFlightMap = TileRepository::class.java.getDeclaredField("inFlight")
                .apply { isAccessible = true }.get(repo) as Map<*, *>
            assertTrue(
                "inFlight queue must be explicitly bounded under pan/zoom burst (got ${inFlightMap.size})",
                inFlightMap.size <= 48
            )
            val admittedLatest = latestKeys.count { it in inFlightMap }
            assertEquals(
                "All 12 latest-viewport tiles must be admitted by evicting oldest obsolete entries",
                12,
                admittedLatest
            )

            // 2) Sibling z=12 misses sharing z=10 ancestor (10, 100, 100) must deduplicate intermediate ancestor decode
            val rect = Rect()
            for (dx in 0 until 4) {
                for (dy in 0 until 2) {
                    repo.findAncestorTile(12, 400 + dx, 400 + dy, rect)
                }
            }
            val ancMap = TileRepository::class.java.getDeclaredField("ancestorWarmInFlight")
                .apply { isAccessible = true }.get(repo) as Map<*, *>
            assertTrue("ancestorWarmInFlight must be bounded (got ${ancMap.size})", ancMap.size <= 32)
            Thread.sleep(250L)
            assertEquals(
                "Intermediate ancestor (10,100,100) must be decoded strictly once across 8 sibling misses",
                1,
                ancestorDecodeCount.get()
            )

            // 3) Deep z=22 ancestor chain walk (16 zoom steps down to z=6) must leak ZERO ancestorWarmInFlight entries
            repo.findAncestorTile(22, 0, 0, rect)
            val z22Deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < z22Deadline && ancMap.isNotEmpty()) Thread.sleep(20L)
            assertEquals("z=22 ancestor walk must not leak ancestorWarmInFlight entries", 0, ancMap.size)
        } finally {
            blockFirstFetch.countDown()
            repo.close()
        }
    }

    @Test
    fun bug111_syncStorageAvailabilityUpdatesDiagnosticAndZeroesTileCountOnRuntimeFailure() {
        val dir = tmp.newFolder("bug111")
        val ctx = FakeDataCtx(dir)
        val extDb = createSqliteMbtiles(File(dir, "ext.mbtiles"), tileCount = 7)
        val storage = newMbtilesStorageReflective(
            ctx = ctx,
            externalCandidatesProvider = { listOf(extDb) },
            freeSpaceProvider = { 1024L * 1024L * 1024L },
            externalArchiveValidator = ::jdbcSchemaValidator,
            externalTileCountProvider = { f, _ -> jdbcTileCount(f) }
        )
        val repo = TileRepository(
            context = ctx,
            initialNight = true,
            mbtilesStorageOverride = storage,
            isOnlineOverride = { false }
        )
        try {
            val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady")
                .apply { isAccessible = true }.get(repo) as CompletableDeferred<*>
            runBlocking { withTimeout(3_000L) { extReady.await() } }
            val countBefore = repo.status.value.externalTileCount
            assertTrue(repo.status.value.hasExternalMbtiles)
            assertEquals(MbtilesDiagnosticCode.OK, repo.status.value.externalDiagnostic)

            // Simulate runtime corruption latching on external MbtilesReader
            val reader = MbtilesStorage::class.java.getDeclaredField("externalReader")
                .apply { isAccessible = true }.get(storage) as MbtilesReader
            reader.isCorrupt = true
            MbtilesReader::class.java.getDeclaredField("openFailed").apply { isAccessible = true }.setBoolean(reader, true)

            val syncMethod = TileRepository::class.java.getDeclaredMethod("syncStorageAvailabilityStatus")
                .apply { isAccessible = true }
            syncMethod.invoke(repo)

            assertFalse(repo.status.value.hasExternalMbtiles)
            assertEquals(
                "Runtime external MBTiles failure must update externalDiagnostic away from stale OK",
                MbtilesDiagnosticCode.CORRUPT_SQLITE,
                repo.status.value.externalDiagnostic
            )
            assertEquals(
                "Runtime external MBTiles failure must zero externalTileCount",
                0,
                repo.status.value.externalTileCount
            )
            assertEquals("Mounted external archive must have reported tile count 7 before corruption", 7, countBefore)
        } finally {
            repo.close()
        }
    }

    @Test
    fun concurrency034_persistOnlineTileBumpsRevisionIfEvictedFromRamBeforeDiskWriteCompletes() {
        val dir = tmp.newFolder("conc034")
        val ctx = FakeDataCtx(dir)
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        val cache = TileDiskCache(ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
        cache.initForTesting(cacheDir, isExternal = false)
        val repo = TileRepository(
            context = ctx,
            initialNight = false,
            mbtilesStorageOverride = MbtilesStorage(ctx, externalCandidatesProvider = { emptyList() }),
            diskCacheOverride = cache,
            isOnlineOverride = { false }
        )
        try {
            val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady")
                .apply { isAccessible = true }.get(repo) as CompletableDeferred<*>
            runBlocking { withTimeout(3_000L) { extReady.await() } }

            val revBefore = repo.revisionFlow.value
            val persistMethod = TileRepository::class.java.declaredMethods.first { it.name == "persistOnlineTileToDisk" }
                .apply { isAccessible = true }
            val packed = TileRepository.packTileKey(14, 55, 66)
            val png = buildPng256(0x61)
            // Tile is NOT in RAM bitmapCache (simulating RAM eviction before async disk write finishes)
            if (persistMethod.parameterCount == 6) {
                persistMethod.invoke(repo, packed, 14, 55, 66, png, false)
            } else {
                persistMethod.invoke(repo, packed, 14, 55, 66, png)
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && repo.revisionFlow.value == revBefore) {
                Thread.sleep(20L)
            }
            assertTrue(
                "persistOnlineTileToDisk must bump revisionFlow when persisted tile is no longer in RAM cache",
                repo.revisionFlow.value > revBefore
            )
        } finally {
            repo.close()
        }
    }

    @Test
    fun perf007_primitiveLongBitmapCacheAndTripHeaderLayoutParityZeroBoxing() {
        val dir = tmp.newFolder("perf007")
        val ctx = FakeDataCtx(dir)
        val repo = TileRepository(ctx, initialNight = true, isOnlineOverride = { false })
        try {
            val cacheField = TileRepository::class.java.getDeclaredField("bitmapCache").apply { isAccessible = true }
            val cacheObj = cacheField.get(repo)!!
            assertFalse(
                "TileRepository.bitmapCache must be backed by a primitive long-keyed cache, not boxed android.util.LruCache",
                cacheObj is android.util.LruCache<*, *>
            )
            // Verify basic put/get/evict/trim parity via reflection on PrimitiveLongBitmapLruCache
            val cls = cacheObj.javaClass
            val putM = cls.getMethod("put", Long::class.javaPrimitiveType, Bitmap::class.java)
            val getM = cls.getMethod("get", Long::class.javaPrimitiveType)
            val evictAllM = cls.getMethod("evictAll")
            val k1 = TileRepository.packTileKey(12, 10, 20)
            val k2 = TileRepository.packTileKey(12, 10, 21)
            val b1 = newStubBitmap()
            val b2 = newStubBitmap()
            putM.invoke(cacheObj, k1, b1)
            putM.invoke(cacheObj, k2, b2)
            assertTrue(getM.invoke(cacheObj, k1) === b1)
            assertTrue(getM.invoke(cacheObj, k2) === b2)
            evictAllM.invoke(cacheObj)
            assertNull(getM.invoke(cacheObj, k1))
        } finally {
            repo.close()
        }

        // Verify TripComputerWidget resolveTripHeaderChipLayout parity & primitive state + remember memoization
        val layout = resolveTripHeaderChipLayout(
            cardWidthDp = 280f, cardHeightDp = 120f, compact = false, veryCompact = false,
            ultraNarrow = false, showTripLegChip = true, showResetChip = true, showGearChip = true, showObdChip = true
        )
        assertFalse(layout.hasHorizontalOverlap)
        assertFalse(layout.hasVerticalOverlap)
        assertTrue(layout.showGearResolved)

        val tripWidgetSrc = listOf(
            File("src/main/java/tools/hulauncher/ui/components/TripComputerWidget.kt"),
            File("app/src/main/java/tools/hulauncher/ui/components/TripComputerWidget.kt"),
            File("source/app/src/main/java/tools/hulauncher/ui/components/TripComputerWidget.kt")
        ).firstOrNull { it.isFile }
        assertNotNull("Expected TripComputerWidget.kt source", tripWidgetSrc)
        val src = tripWidgetSrc!!.readText()
        assertFalse("TripComputerWidget must not box cardSizeDp in Pair", src.contains("mutableStateOf(240f to 110f)"))
        assertTrue("TripComputerWidget must memoize resolveTripHeaderChipLayout via remember", src.contains("remember(") && src.contains("resolveTripHeaderChipLayout("))
    }

    @Test
    fun perf016_tileRepositoryHandleDecodeOomAlsoClearsNightTileTinterScratchPools() {
        val dir = tmp.newFolder("perf016_repo")
        val ctx = FakeDataCtx(dir)
        val repo = TileRepository(ctx, initialNight = true, isOnlineOverride = { false })
        NightTileTinter.clearScratchPools()
        try {
            NightTileTinter.releaseShortScratch(ShortArray(256 * 256))
            NightTileTinter.releaseIntScratch(IntArray(256 * 256))
            assertEquals(1 to 1, NightTileTinter.scratchPoolSizes())

            val handleOom = TileRepository::class.java.getDeclaredMethod("handleDecodeOom").apply { isAccessible = true }
            handleOom.invoke(repo)
            assertEquals(
                "TileRepository.handleDecodeOom must release NightTileTinter scratch pools",
                0 to 0,
                NightTileTinter.scratchPoolSizes()
            )
        } finally {
            NightTileTinter.clearScratchPools()
            repo.close()
        }
    }

    // =========================================================================
    // 4. AppCatalogRepository & QuickApp:
    //    BUG-039, BUG-040, CONCURRENCY-035, CONCURRENCY-036, UX-011, MATH-010
    // =========================================================================

    @Test
    fun bug039_and_bug040_packageChangedRegisteredIconMissingEvictedAndRevisionBumped() {
        val dir = tmp.newFolder("bug039_040")
        val ctx = FakeDataCtx(dir)
        val installedList = AtomicReference(emptyList<AppCatalogEntryRaw>())
        val iconReturn = AtomicReference<LoadedIconResult?>(null)
        val repo = AppCatalogRepository(
            context = ctx,
            appListLoader = { installedList.get() },
            iconLoader = { pkg ->
                iconReturn.get() ?: throw android.content.pm.PackageManager.NameNotFoundException(pkg)
            }
        )
        try {
            // BUG-039: package broadcast action list used by registerPackageReceiver must include ACTION_PACKAGE_CHANGED
            val actionsGetter = AppCatalogRepository.Companion::class.java.declaredMethods.firstOrNull {
                it.name.contains("PACKAGE_BROADCAST_ACTIONS")
            }
            assertNotNull("AppCatalogRepository.Companion must expose PACKAGE_BROADCAST_ACTIONS used by registerPackageReceiver", actionsGetter)
            @Suppress("UNCHECKED_CAST")
            val actions = actionsGetter!!.invoke(AppCatalogRepository.Companion) as List<String>
            assertTrue(
                "registerPackageReceiver actions must include Intent.ACTION_PACKAGE_CHANGED",
                Intent.ACTION_PACKAGE_CHANGED in actions
            )

            // BUG-040 part 1: mark com.newly.installed missing, then discover it in reloadApps -> must evict from iconMissing
            assertNull(repo.getIcon("com.newly.installed"))
            awaitCatalogIdle(repo)
            assertEquals(1, repo.iconMissingCount())

            iconReturn.set(LoadedIconResult(FakeImageBitmap(), 16_384))
            installedList.set(listOf(AppCatalogEntryRaw("com.newly.installed") { "NewApp" }))
            repo.reloadApps()
            awaitCatalogIdle(repo)
            assertEquals(
                "reloadApps() must evict newly discovered installed packages from iconMissing",
                0,
                repo.iconMissingCount()
            )

            // BUG-040 part 2: ACTION_PACKAGE_ADDED / REPLACED / CHANGED for a package absent from cache/iconMissing must still bump iconRevision
            val handler = AppCatalogRepository::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("handlePackageBroadcast") && it.parameterCount == 3
            }
            assertNotNull("AppCatalogRepository must expose handlePackageBroadcast(action, pkg, replacing)", handler)
            handler!!.isAccessible = true
            for (act in listOf(Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REPLACED, Intent.ACTION_PACKAGE_CHANGED)) {
                val revBefore = repo.iconRevision.value
                handler.invoke(repo, act, "com.brand.new.pkg", false)
                awaitCatalogIdle(repo)
                assertTrue(
                    "$act must bump iconRevision even when package was absent from cache/iconMissing",
                    repo.iconRevision.value > revBefore
                )
            }
        } finally {
            repo.close()
        }
    }

    @Test
    fun concurrency035_updatePinnedSetPromotesLruAtomicallyAndForegroundResumeWarmsMissingPinned() {
        val dir = tmp.newFolder("conc035")
        val ctx = FakeDataCtx(dir)
        val allowIconDecode = AtomicBoolean(true)
        val repo = AppCatalogRepository(
            context = ctx,
            appListLoader = null,
            iconLoader = {
                if (allowIconDecode.get()) LoadedIconResult(FakeImageBitmap(), 16_384) else null
            }
        )
        try {
            // Warm com.lru.promo into regular LRU cache
            assertNull(repo.getIcon("com.lru.promo"))
            awaitCatalogIdle(repo)
            assertTrue(repo.isLruIconCached("com.lru.promo"))
            assertFalse(repo.isPinnedIconCached("com.lru.promo"))

            // updatePinnedSet() MUST promote existing LRU entry into pinnedIconCache atomically right away
            repo.updatePinnedSet(listOf("com.lru.promo", "com.missing.pin"))
            assertTrue(
                "updatePinnedSet() must promote LRU-cached icon into pinnedIconCache before onTrimMemory()",
                repo.isPinnedIconCached("com.lru.promo")
            )
            repo.onTrimMemory()
            assertNotNull("Promoted pinned icon must survive onTrimMemory()", repo.getIcon("com.lru.promo"))

            // onForegroundResume() must re-warm missing pinned icon ("com.missing.pin")
            assertFalse(repo.isPinnedIconCached("com.missing.pin"))
            repo.onForegroundResume()
            awaitCatalogIdle(repo)
            assertTrue(
                "onForegroundResume() must warm missing pinned icons",
                repo.isPinnedIconCached("com.missing.pin")
            )
        } finally {
            repo.close()
        }
    }

    @Test
    fun concurrency036_getIconBoundsLengthInFlightAndEvictsIconMissingIncrementally() {
        val dir = tmp.newFolder("conc036")
        val ctx = FakeDataCtx(dir)
        val repo = AppCatalogRepository(
            context = ctx,
            appListLoader = null,
            iconLoader = { pkg -> throw android.content.pm.PackageManager.NameNotFoundException(pkg) }
        )
        try {
            // 1) Overlong package name must be rejected without polluting iconMissing
            val overlong = "com." + "a".repeat(500)
            assertNull(repo.getIcon(overlong))
            awaitCatalogIdle(repo)
            assertEquals("Overlong package name must not enter iconMissing", 0, repo.iconMissingCount())

            // 2) Incremental FIFO/LRU eviction on iconMissing (at MAX_ICON_MISSING_ENTRIES + 1, size stays at cap, NOT 1!)
            val maxMissing = AppCatalogRepository.MAX_ICON_MISSING_ENTRIES
            for (i in 0..maxMissing) {
                repo.decodeAndCacheIconSync("com.miss.pkg$i")
            }
            assertEquals(
                "iconMissing must evict incrementally at cap (size == $maxMissing), not cliff-clear to 1",
                maxMissing,
                repo.iconMissingCount()
            )
        } finally {
            repo.close()
        }
    }

    @Test
    fun ux011_friendlyFallbackLabelSanitizesControlsBidiAndBoundsLength() {
        val hostile = "com.example.\u202Eevil\r\n\u0000" + "x".repeat(200)
        val label = QuickApp.friendlyFallbackLabel(hostile)
        assertTrue("Label length ${label.length} must be <= ${AppCatalogRepository.MAX_APP_LABEL_LEN}", label.length <= AppCatalogRepository.MAX_APP_LABEL_LEN)
        assertFalse("BiDi override U+202E must be stripped", label.contains('\u202E'))
        assertFalse("CR/LF/NUL must be stripped", label.any { it == '\r' || it == '\n' || it == '\u0000' })
        assertTrue("Non-empty visible text must remain", label.isNotEmpty())
        assertEquals("", QuickApp.friendlyFallbackLabel(""))
        assertEquals("Dashcam", QuickApp.friendlyFallbackLabel("com.example.dashcam"))
        // Unicode uppercase expansions (U+00DF -> "SS", U+FB03 -> "FFI") must still obey MAX_APP_LABEL_LEN (64)
        val sharpS = QuickApp.friendlyFallbackLabel("com.example.\u00DF" + "a".repeat(63))
        assertTrue("U+00DF uppercase expansion must stay <= 64 chars (got ${sharpS.length})", sharpS.length <= AppCatalogRepository.MAX_APP_LABEL_LEN)
        val ligature = QuickApp.friendlyFallbackLabel("com.example.\uFB03" + "a".repeat(63))
        assertTrue("U+FB03 uppercase expansion must stay <= 64 chars (got ${ligature.length})", ligature.length <= AppCatalogRepository.MAX_APP_LABEL_LEN)
    }

    @Test
    fun math010_boundedIconCacheUsesLongTotalBytesAndSkipsOversizedWithoutWipingWarmIcons() {
        val dir = tmp.newFolder("math010")
        val ctx = FakeDataCtx(dir)
        val repo = AppCatalogRepository(
            context = ctx,
            appListLoader = null,
            iconLoader = { pkg ->
                when (pkg) {
                    "com.warm.one", "com.warm.two" -> LoadedIconResult(FakeImageBitmap(), 16_384)
                    "com.huge.oversized" -> LoadedIconResult(FakeImageBitmap(), Int.MAX_VALUE)
                    else -> null
                }
            }
        )
        try {
            repo.decodeAndCacheIconSync("com.warm.one")
            repo.decodeAndCacheIconSync("com.warm.two")
            assertTrue(repo.isLruIconCached("com.warm.one"))
            assertTrue(repo.isLruIconCached("com.warm.two"))

            // Inserting an oversized entry (> maxBytes, even Int.MAX_VALUE) must NOT wipe existing warm entries or overflow Int32!
            repo.decodeAndCacheIconSync("com.huge.oversized")
            assertFalse("Oversized entry must not be cached", repo.isLruIconCached("com.huge.oversized"))
            assertTrue("Warm icon 1 must survive oversized insertion", repo.isLruIconCached("com.warm.one"))
            assertTrue("Warm icon 2 must survive oversized insertion", repo.isLruIconCached("com.warm.two"))

            // Overwriting an existing warm key with an oversized value must remove the stale entry for that key
            val cacheField = AppCatalogRepository::class.java.getDeclaredField("iconCache").apply { isAccessible = true }
            val cacheObj = cacheField.get(repo)!!
            val totalField = cacheObj.javaClass.getDeclaredField("totalBytes").apply { isAccessible = true }
            assertEquals(
                "BoundedIconCache.totalBytes must be 64-bit Long to prevent Int32 overflow",
                Long::class.javaPrimitiveType,
                totalField.type
            )
            val cachedIconCls = Class.forName("tools.hulauncher.data.AppCatalogRepository\$CachedIcon")
            val ciCtor = cachedIconCls.getDeclaredConstructor(ImageBitmap::class.java, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val hugeCached = ciCtor.newInstance(FakeImageBitmap(), Int.MAX_VALUE)
            val putM = cacheObj.javaClass.getDeclaredMethod("put", String::class.java, cachedIconCls)
                .apply { isAccessible = true }
            putM.invoke(cacheObj, "com.warm.one", hugeCached)
            assertFalse("Stale entry for oversized overwrite must be evicted", repo.isLruIconCached("com.warm.one"))
            assertTrue("Unrelated warm entry must still survive", repo.isLruIconCached("com.warm.two"))
        } finally {
            repo.close()
        }
    }
}
