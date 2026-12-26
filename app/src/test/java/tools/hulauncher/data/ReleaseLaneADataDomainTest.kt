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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.automotive.BackupDiagnostics
import tools.hulauncher.automotive.BackupFailureReason
import tools.hulauncher.automotive.DailyWeatherForecast
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import tools.hulauncher.automotive.ObdDtcCatalog
import tools.hulauncher.automotive.TwoGisAndDeepLinkParser
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.domain.YandexNavParser
import tools.hulauncher.persistence.BackupRotationManager
import tools.hulauncher.persistence.TripHistoryStore
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.cert.Certificate
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.CoroutineContext

/**
 * Consolidated Release Lane A regression suite covering all 18+ P1 fixes across
 * domain/, automotive/, data/, and persistence/ (BUG-002/008/009/011/012/013,
 * CONCURRENCY-001/002/003/004/005/006/010/011/012/013, SEC-004,
 * PROTO-001/002/003/005, PERF-002/003/006).
 */
class ReleaseLaneADataDomainTest {

    // -------------------------------------------------------------------------
    // Shared Lightweight Test Harnesses (all temp dirs cleaned in try/finally)
    // -------------------------------------------------------------------------

    private class MemoryPrefs(
        private val commitBehavior: (Map<String, Any?>) -> Boolean = { true }
    ) : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any>()
        val commitCalls = AtomicInteger(0)
        val applyCalls = AtomicInteger(0)

        fun snapshot(): Map<String, Any> = HashMap(map)

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(k: String?, d: String?): String? = if (k == null) d else map[k] as? String ?: d
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? =
            if (k == null) d else (map[k] as? Set<String>)?.toMutableSet() ?: d
        override fun getInt(k: String?, d: Int): Int = if (k == null) d else map[k] as? Int ?: d
        override fun getLong(k: String?, d: Long): Long = if (k == null) d else map[k] as? Long ?: d
        override fun getFloat(k: String?, d: Float): Float = if (k == null) d else map[k] as? Float ?: d
        override fun getBoolean(k: String?, d: Boolean): Boolean = if (k == null) d else map[k] as? Boolean ?: d
        override fun contains(k: String?): Boolean = k != null && map.containsKey(k)
        override fun edit(): SharedPreferences.Editor = Ed()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Ed : SharedPreferences.Editor {
            private val puts = LinkedHashMap<String, Any>()
            private val rems = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(k: String?, v: String?): SharedPreferences.Editor = apply {
                if (k != null) if (v == null) rems.add(k) else { puts[k] = v; rems.remove(k) }
            }
            override fun putStringSet(k: String?, v: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (k != null) if (v == null) rems.add(k) else { puts[k] = v.toSet(); rems.remove(k) }
            }
            override fun putInt(k: String?, v: Int): SharedPreferences.Editor = apply { if (k != null) { puts[k] = v; rems.remove(k) } }
            override fun putLong(k: String?, v: Long): SharedPreferences.Editor = apply { if (k != null) { puts[k] = v; rems.remove(k) } }
            override fun putFloat(k: String?, v: Float): SharedPreferences.Editor = apply { if (k != null) { puts[k] = v; rems.remove(k) } }
            override fun putBoolean(k: String?, v: Boolean): SharedPreferences.Editor = apply { if (k != null) { puts[k] = v; rems.remove(k) } }
            override fun remove(k: String?): SharedPreferences.Editor = apply { if (k != null) { puts.remove(k); rems.add(k) } }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true; puts.clear(); rems.clear() }
            override fun commit(): Boolean {
                commitCalls.incrementAndGet()
                val ok = commitBehavior(puts)
                if (ok) {
                    if (clearAll) map.clear()
                    rems.forEach { map.remove(it) }
                    map.putAll(puts)
                }
                return ok
            }
            override fun apply() {
                applyCalls.incrementAndGet()
                if (clearAll) map.clear()
                rems.forEach { map.remove(it) }
                map.putAll(puts)
            }
        }
    }

    private class FakeContext(
        private val rootDir: File,
        private val sp: SharedPreferences = MemoryPrefs(),
        private val permGrant: Int = PackageManager.PERMISSION_GRANTED
    ) : ContextWrapper(null) {
        private val filesSub = File(rootDir, "files").apply { mkdirs() }
        private val cacheSub = File(rootDir, "cache").apply { mkdirs() }
        private val noBackupSub = File(rootDir, "nobackup").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "tools.hulauncher"
        override fun getFilesDir(): File = filesSub
        override fun getCacheDir(): File = cacheSub
        override fun getNoBackupFilesDir(): File = noBackupSub
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        override fun getSystemService(name: String): Any? = null
        override fun checkPermission(permission: String, pid: Int, uid: Int): Int = permGrant
    }

    private class FakeImgBmp : ImageBitmap {
        override val width: Int = 48
        override val height: Int = 48
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = true
        override fun readPixels(b: IntArray, sx: Int, sy: Int, w: Int, h: Int, off: Int, stride: Int) = Unit
        override fun prepareToDraw() = Unit
    }

    private class BlockingDisconnectHttpsConn(
        urlStr: String,
        private val enteredLatch: CountDownLatch,
        private val disconnectedLatch: CountDownLatch,
        private val disconnectThreadRef: AtomicReference<Thread?> = AtomicReference(null)
    ) : HttpsURLConnection(URL(urlStr)) {
        private val unblock = CountDownLatch(1)
        val disconnected = AtomicBoolean(false)

        override fun getResponseCode(): Int {
            enteredLatch.countDown()
            unblock.await(5, TimeUnit.SECONDS)
            throw IOException("socket closed")
        }
        override fun disconnect() {
            disconnectThreadRef.set(Thread.currentThread())
            disconnected.set(true)
            disconnectedLatch.countDown()
            unblock.countDown()
        }
        override fun connect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream? = null
    }

    private fun buildMinimalValidPng256(): ByteArray {
        val baos = java.io.ByteArrayOutputStream()
        fun writeChunk(type: String, data: ByteArray) {
            val len = data.size
            baos.write(byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte()))
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            baos.write(typeBytes)
            baos.write(data)
            val crc = java.util.zip.CRC32().apply { update(typeBytes); update(data) }.value
            baos.write(byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte()))
        }
        baos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = byteArrayOf(
            0, 0, 1, 0, // width=256
            0, 0, 1, 0, // height=256
            8, 2, 0, 0, 0
        )
        writeChunk("IHDR", ihdr)
        writeChunk("IDAT", byteArrayOf(0x78, 0x01, 0x01, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00, 0x00, 0x01))
        writeChunk("IEND", ByteArray(0))
        return baos.toByteArray()
    }

    // -------------------------------------------------------------------------
    // 1. BUG-002 & CONCURRENCY-005: BackupRotationManager
    // -------------------------------------------------------------------------

    @Test
    fun bug002_restorePreviousBackupFailsClosedOnSymlinkOrDirAndPicksNewestMtime() {
        val tmp = Files.createTempDirectory("lanea-bug002").toFile()
        try {
            val sp = MemoryPrefs()
            val sdDir = File(tmp, "sd").apply { mkdirs() }
            val intDir = File(tmp, "int").apply { mkdirs() }
            val sdBackup = File(sdDir, "backup.json")
            val intBackup = File(intDir, "backup.json")
            val candidates = listOf(sdBackup to true, intBackup to false)
            val store = PrefsStore(FakeContext(tmp, sp)) { candidates }
            val mgr = BackupRotationManager()

            // Create two valid backup.prev.json files: internal is NEWER than SD
            val snapOldSd = store.buildBackupSnapshot().copy(skin = LauncherSkin.NIGHT_DRIVE, vehicleName = "OldSD")
            val snapNewInt = store.buildBackupSnapshot().copy(skin = LauncherSkin.TEYES_COCKPIT, vehicleName = "NewInternal")
            val sdPrev = File(sdDir, BackupDiagnostics.PREV_BACKUP_FILENAME)
            val intPrev = File(intDir, BackupDiagnostics.PREV_BACKUP_FILENAME)
            assertTrue(SettingsBackupCodec.writeAtomic(sdPrev, snapOldSd))
            assertTrue(SettingsBackupCodec.writeAtomic(intPrev, snapNewInt))
            Files.setLastModifiedTime(sdPrev.toPath(), FileTime.fromMillis(1_700_000_000_000L))
            Files.setLastModifiedTime(intPrev.toPath(), FileTime.fromMillis(1_700_000_500_000L))

            val rep1 = mgr.restorePreviousBackup(store, candidates)
            assertTrue("Expected OK, got $rep1", rep1.isSuccess)
            assertEquals("Newer internal backup.prev.json must win over older SD copy", LauncherSkin.TEYES_COCKPIT, store.state.value.skin)
            assertEquals("NewInternal", store.state.value.vehicleName)

            // Now make SD newer -> SD must win
            Files.setLastModifiedTime(sdPrev.toPath(), FileTime.fromMillis(1_700_001_000_000L))
            val rep2 = mgr.restorePreviousBackup(store, candidates)
            assertTrue(rep2.isSuccess)
            assertEquals("Newer SD backup.prev.json must win", LauncherSkin.NIGHT_DRIVE, store.state.value.skin)

            // Replace SD backup.prev.json with a directory (non-regular hazard) -> MUST fail closed (NOT fall through to internal, NOT FILE_NOT_FOUND)
            assertTrue(sdPrev.delete())
            assertTrue(sdPrev.mkdir())
            val dirRep = mgr.restorePreviousBackup(store, candidates)
            assertEquals(BackupFailureReason.SYMLINK_OR_IO_ERROR, dirRep.reason)
            assertEquals("State must remain unchanged on fail-closed", LauncherSkin.NIGHT_DRIVE, store.state.value.skin)
            assertTrue(sdPrev.delete())

            // Symlinked SD backup.prev.json -> MUST fail closed (if OS permits symlink creation)
            val outside = File(tmp, "outside.json").apply { writeText(SettingsBackupCodec.encode(snapNewInt)) }
            val symOk = runCatching { Files.createSymbolicLink(sdPrev.toPath(), outside.toPath()); true }.getOrDefault(false)
            if (symOk) {
                val symRep = mgr.restorePreviousBackup(store, candidates)
                assertEquals("Symlinked SD backup.prev.json must fail closed", BackupFailureReason.SYMLINK_OR_IO_ERROR, symRep.reason)
            }
            store.flush()
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun concurrency005_backupRotationUndoTokenAndExpiryFlowStayAtomicWithoutBlockingOnIoLock() {
        val tmp = Files.createTempDirectory("lanea-conc005").toFile()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val sp = MemoryPrefs()
            val bkFile = File(tmp, "backup.json")
            val candidates = listOf(bkFile to false)
            val store = PrefsStore(FakeContext(tmp, sp)) { candidates }
            val mono = AtomicLong(1_000L)
            val mgr = BackupRotationManager(nowMonoMs = { mono.get() })
            assertTrue(mgr.exportWithRotation(store, candidates).isSuccess)
            assertTrue(mgr.importWithDiagnosticsAndUndo(store, candidates).isSuccess)
            assertTrue(mgr.undoExpiresAtMonoMs.value > 0L)

            // Verify remainingUndoMs() does NOT acquire prefsStore.backupIoLock (no UI stall behind disk I/O)
            val uiReturned = CountDownLatch(1)
            synchronized(store.backupIoLock) {
                pool.execute {
                    assertTrue(mgr.remainingUndoMs() > 0L)
                    uiReturned.countDown()
                }
                assertTrue("remainingUndoMs() must not block on backupIoLock", uiReturned.await(1, TimeUnit.SECONDS))
            }

            // Concurrent arm/clear/expiry/read stress: undoExpiresAtMonoMs must match live/expired consistency
            val failed = AtomicReference<Throwable?>(null)
            val done = CountDownLatch(4)
            repeat(2) {
                pool.execute {
                    try {
                        repeat(100) { step ->
                            mono.addAndGet(if (step % 5 == 0) 70_000L else 10L)
                            mgr.importWithDiagnosticsAndUndo(store, candidates)
                            mgr.undoLastRestore(store)
                        }
                    } catch (t: Throwable) { failed.compareAndSet(null, t) } finally { done.countDown() }
                }
            }
            repeat(2) {
                pool.execute {
                    try {
                        repeat(300) {
                            val rem = mgr.remainingUndoMs()
                            assertTrue(rem in 0L..BackupDiagnostics.UNDO_WINDOW_MS)
                        }
                    } catch (t: Throwable) { failed.compareAndSet(null, t) } finally { done.countDown() }
                }
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertNull("Concurrent undo operations threw: ${failed.get()}", failed.get())

            // After expiration, both remainingUndoMs() and undoExpiresAtMonoMs converge cleanly to 0L
            mono.addAndGet(BackupDiagnostics.UNDO_WINDOW_MS + 10_000L)
            assertEquals(0L, mgr.remainingUndoMs())
            assertEquals(0L, mgr.undoExpiresAtMonoMs.value)
            store.flush()
        } finally {
            pool.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. BUG-008 & BUG-009: YandexNavParser DISTANCE / ETA / DURATION
    // -------------------------------------------------------------------------

    @Test
    fun bug008_distanceRegexNeverGluesClockMinutesOrDottedNumbersOntoDistances() {
        val r1 = YandexNavParser.parse("ru.yandex.yandexmaps", "14:30 260 км • Прямо", "Трасса Р-255") as NavParseResult.Maneuver
        assertEquals("260 км", r1.instruction.distance)
        assertEquals("14:30", r1.instruction.arrivalTime)

        val r2 = YandexNavParser.parse("com.google.android.apps.maps", "18:45 120 km • Turn right", "Main St") as NavParseResult.Maneuver
        assertEquals("120 km", r2.instruction.distance)
        assertEquals("18:45", r2.instruction.arrivalTime)

        val r3 = YandexNavParser.parse("ru.yandex.yandexmaps", "Прибытие 14:25 м. Сокол", "Москва")
        assertEquals("Clock minutes before 'м.' must not match as distance", NavParseResult.Ignored, r3)

        val r4 = YandexNavParser.parse("ru.yandex.yandexmaps", "01.05 200 км • Налево", "ул. Ленина") as NavParseResult.Maneuver
        assertEquals("200 км", r4.instruction.distance)

        val r5 = YandexNavParser.parse("ru.yandex.yandexmaps", "1.2.3 м", "Точка")
        assertEquals("Multi-dotted version token must not match distance", NavParseResult.Ignored, r5)

        // Valid space-grouped & decimal distances preserved
        val r6 = YandexNavParser.parse("ru.yandex.yandexmaps", "1 200 км • Прямо", "Р-255") as NavParseResult.Maneuver
        assertEquals("1 200 км", r6.instruction.distance)
        val r7 = YandexNavParser.parse("ru.yandex.yandexmaps", "1,5 км • Направо", "ул. Советская") as NavParseResult.Maneuver
        assertEquals("1,5 км", r7.instruction.distance)
        val r8 = YandexNavParser.parse("com.google.android.apps.maps", "2.5 km • Keep right", "Exit 1") as NavParseResult.Maneuver
        assertEquals("2.5 km", r8.instruction.distance)
    }

    @Test
    fun bug009_etaAndDurationRegexesGuardClockColonDecimalsAndLeadingLetters() {
        val clockCh = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Направо", "ул. Ленина", "14:30 ч") as NavParseResult.Maneuver
        assertEquals("14:30", clockCh.instruction.arrivalTime)
        assertEquals("Must not fabricate '30 ч' from '14:30 ч'", "", clockCh.instruction.remainingTime)

        for (decimalDur in listOf("0,5 ч", "1,5 ч", "1.5 h", "12,5 мин")) {
            val res = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "Р-255", decimalDur) as NavParseResult.Maneuver
            assertFalse(
                "Must never truncate '$decimalDur' to '${res.instruction.remainingTime}'",
                res.instruction.remainingTime in setOf("5 ч", "5 h", "5 мин")
            )
        }

        val alnum = YandexNavParser.parse("com.google.android.apps.maps", "300 m • Turn right", "A10h road", "A10h") as NavParseResult.Maneuver
        assertEquals("Alphanumeric token A10h must produce no duration", "", alnum.instruction.remainingTime)

        // Valid duration range & multi-unit durations preserved
        val range = YandexNavParser.parse("ru.yandex.yandexmaps", "400 м • Направо", "пр. Ленина", "10-15 мин") as NavParseResult.Maneuver
        assertEquals("15 мин", range.instruction.remainingTime)
        val multi = YandexNavParser.parse("ru.yandex.yandexmaps", "400 м • Прямо", "Р-255", "1 ч 25 мин") as NavParseResult.Maneuver
        assertEquals("1 ч 25 мин", multi.instruction.remainingTime)
        val days = YandexNavParser.parse("ru.yandex.yandexmaps", "400 м • Прямо", "Р-255", "2 д 3 ч 10 мин") as NavParseResult.Maneuver
        assertEquals("2 д 3 ч 10 мин", days.instruction.remainingTime)
    }

    // -------------------------------------------------------------------------
    // 3. BUG-011 & PROTO-005: MbtilesReader
    // -------------------------------------------------------------------------

    @Test
    fun bug011AndProto005_mbtilesReaderUsesNonDestructiveErrorHandlerAndRejectsStrictDdl() {
        // Non-destructive DatabaseErrorHandler never throws or deletes when invoked
        MbtilesReader.NON_DESTRUCTIVE_ERROR_HANDLER.onCorruption(null)
        val readerSrc = File("src/main/java/tools/hulauncher/data/MbtilesReader.kt").takeIf { it.isFile }
            ?: File("app/src/main/java/tools/hulauncher/data/MbtilesReader.kt")
        val text = readerSrc.readText()
        assertTrue(
            "openAndValidateLocked must use 4-arg openDatabase with NON_DESTRUCTIVE_ERROR_HANDLER",
            text.contains("NON_DESTRUCTIVE_ERROR_HANDLER") && text.contains("SQLiteDatabase.openDatabase(")
        )

        // PROTO-005: Reject SQLite 3.37+ STRICT DDL (unsupported on Android 9 Pie SQLite 3.22.0) while preserving WITHOUT ROWID
        assertFalse(
            "STRICT table must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB) STRICT"
            )
        )
        assertFalse(
            "WITHOUT ROWID, STRICT table must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row)) WITHOUT ROWID, STRICT"
            )
        )
        assertTrue(
            "WITHOUT ROWID without STRICT must remain accepted",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row)) WITHOUT ROWID"
            )
        )
    }

    // -------------------------------------------------------------------------
    // 4. BUG-012 (Data Half): MbtilesStorage API 33+ targetSdk=28 permission check
    // -------------------------------------------------------------------------

    @Test
    fun bug012_mbtilesStorageEnforcesLegacyReadPermissionOnApi33PlusForTargetSdk28() {
        assertFalse("API 33 with targetSdk=28 must NOT skip legacy READ_EXTERNAL_STORAGE", MbtilesStorage.shouldBypassLegacyExternalReadCheck(33, 28))
        assertFalse("API 34 with targetSdk=28 must NOT skip legacy READ_EXTERNAL_STORAGE", MbtilesStorage.shouldBypassLegacyExternalReadCheck(34, 28))
        assertFalse("API 28 with targetSdk=28 must check legacy permission", MbtilesStorage.shouldBypassLegacyExternalReadCheck(28, 28))
        assertFalse("API 30 with targetSdk=28 must check legacy permission", MbtilesStorage.shouldBypassLegacyExternalReadCheck(30, 28))
        assertTrue("API 33 with targetSdk=33 may bypass legacy READ_EXTERNAL_STORAGE", MbtilesStorage.shouldBypassLegacyExternalReadCheck(33, 33))

        val tmp = Files.createTempDirectory("lanea-bug012").toFile()
        try {
            val deniedCtx = FakeContext(tmp, permGrant = PackageManager.PERMISSION_DENIED)
            val missingCandidate = File(tmp, "Maps/siberia_auto.mbtiles")
            MbtilesStorage(
                appContext = deniedCtx,
                externalCandidatesProvider = { listOf(missingCandidate) },
                storagePermissionChecker = { false }
            ).use { storage ->
                assertFalse(storage.checkExternalReadPermission(sdkInt = 34, targetSdkVersion = 28))
                assertTrue(storage.checkExternalReadPermission(sdkInt = 34, targetSdkVersion = 33))
                storage.probeExternal(forceReprobe = true)
                assertEquals(
                    "Denied storage permission must report PERMISSION_DENIED, not MISSING_FILE",
                    MbtilesDiagnosticCode.PERMISSION_DENIED,
                    storage.externalDiagnosticCode
                )
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 5. BUG-013, CONCURRENCY-010, CONCURRENCY-013, PERF-006: TileDiskCache
    // -------------------------------------------------------------------------

    @Test
    fun bug013_tileDiskCacheCoolsDownSoftPruneForFreshTilesAndEnforcesHardCapBackstop() {
        val tmp = Files.createTempDirectory("lanea-bug013").toFile()
        try {
            val cacheDir = File(tmp, "cache").apply { mkdirs() }
            val mono = AtomicLong(1_000L)
            val softPruneDispatches = AtomicInteger(0)
            // Use 1 MiB cap so 7-day OSMF retention floor is active (>= MIN_RETENTION_ENFORCEMENT_CAP_BYTES)
            val capBytes = 1024L * 1024L
            val cache = TileDiskCache(
                appContext = FakeContext(tmp),
                nowMonoMs = { mono.get() },
                usableSpaceProvider = { 512L * 1024L * 1024L },
                maxPruneScanFiles = 500,
                maxCacheBytes = capBytes,
                pruneAsyncExecutor = { r -> softPruneDispatches.incrementAndGet(); r.run() }
            )
            cache.initForTesting(cacheDir, isExternal = false)
            val tileChunk = ByteArray(128 * 1024) { 0x42 } // 128 KiB per fresh tile

            // Write 9 fresh tiles (1152 KiB > 1024 KiB soft cap, <= 1280 KiB hard cap)
            for (i in 0 until 9) {
                assertTrue(cache.writeAtomic(14, 100, i, tileChunk))
            }
            assertEquals("Soft prune should run once when crossing soft cap", 1, softPruneDispatches.get())
            // All 9 fresh (<7d) tiles MUST survive soft prune under OSMF 7-day retention
            for (i in 0 until 9) {
                assertNotNull("Fresh tile $i must survive under-hard-cap soft prune", cache.read(14, 100, i))
            }

            // Write 10th tile (1280 KiB == hard cap): soft prune must NOT spin-scan during cooldown
            assertTrue(cache.writeAtomic(14, 100, 9, tileChunk))
            assertEquals("Soft prune must stay cooled down instead of spinning on every write", 1, softPruneDispatches.get())

            // Write 11th tile (1408 KiB > 1280 KiB hard cap): hard-cap backstop MUST reclaim oldest fresh tiles cleanly!
            // Set distinct older mtimes on tiles 0..4 so LRU ordering is deterministic
            val nowMs = System.currentTimeMillis()
            for (i in 0 until 10) {
                val f = File(cacheDir, "14/100/$i.png")
                Files.setLastModifiedTime(f.toPath(), FileTime.fromMillis(nowMs - (20 - i) * 1_000L))
            }
            assertTrue(cache.writeAtomic(14, 100, 10, tileChunk))

            val remainingFiles = File(cacheDir, "14/100").listFiles()?.count { it.name.endsWith(".png") } ?: 0
            assertTrue(
                "Hard-cap backstop must evict fresh tiles below soft cap (remaining=$remainingFiles <= 7)",
                remainingFiles <= 7
            )
            cache.close()
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun concurrency010AndPerf006AndConcurrency013_indexResetGenNoDoubleCountAndCleanClose() {
        val tmp = Files.createTempDirectory("lanea-disk-conc").toFile()
        try {
            val cacheDir = File(tmp, "cache").apply { mkdirs() }
            val cache = TileDiskCache(
                appContext = FakeContext(tmp),
                usableSpaceProvider = { 512L * 1024L * 1024L },
                maxPruneScanFiles = 25_000,
                maxCacheBytes = 256L * 1024L * 1024L
            )
            cache.initForTesting(cacheDir, isExternal = false)
            val png = buildMinimalValidPng256()
            assertTrue(cache.writeAtomic(14, 50, 10, png))

            // CONCURRENCY-010: simulate rescan/prune clearing keyWriteGens + bumping indexResetGen;
            // delayed evictIndexedKeyWithResetGen with stale resetGen MUST NOT evict the live surviving tile!
            val st = TileDiskCache::class.java.getDeclaredField("rootState").apply { isAccessible = true }.get(cache)!!
            val resetGenAtomic = st.javaClass.getDeclaredField("indexResetGen").apply { isAccessible = true }.get(st) as AtomicLong
            val writeSeqAtomic = st.javaClass.getDeclaredField("writeSeq").apply { isAccessible = true }.get(st) as AtomicLong
            val staleResetGen = resetGenAtomic.get()
            val staleWriteGen = writeSeqAtomic.get()
            cache.rescanZoomIndex() // clears keyWriteGens and increments indexResetGen
            assertNotEquals(staleResetGen, resetGenAtomic.get())
            assertArrayEquals(png, cache.read(14, 50, 10)) // ensures z=14 is indexed with keyWriteGens empty

            val evictResetFn = TileDiskCache::class.java.declaredMethods.first { it.name == "evictIndexedKeyWithResetGen" }
            evictResetFn.isAccessible = true
            evictResetFn.invoke(cache, st, TileRepository.packTileKey(14, 50, 10), -1L, staleWriteGen, staleResetGen)
            assertArrayEquals("Delayed miss with stale indexResetGen must NOT evict live tile", png, cache.read(14, 50, 10))

            // PERF-006: 64,600 unique keys already in cachedKeySizes (including 1,000 z=14 keys on disk),
            // clearing indexedZoomDirs bit 14 and reading z=14 MUST NOT double-count into indexOverflowed=true!
            @Suppress("UNCHECKED_CAST")
            val cachedKeySizes = st.javaClass.getDeclaredField("cachedKeySizes").apply { isAccessible = true }.get(st) as ConcurrentHashMap<Long, Int>
            val indexedZoomDirs = st.javaClass.getDeclaredField("indexedZoomDirs").apply { isAccessible = true }.get(st) as AtomicInteger
            val presentZoomDirs = st.javaClass.getDeclaredField("presentZoomDirs").apply { isAccessible = true }.get(st) as AtomicInteger
            val indexOverflowed = st.javaClass.getDeclaredField("indexOverflowed").apply { isAccessible = true }.get(st) as AtomicBoolean

            val z14x51 = File(cacheDir, "14/51").apply { mkdirs() }
            for (y in 0 until 1_000) {
                File(z14x51, "$y.png").writeBytes(byteArrayOf(1, 2, 3, 4))
                cachedKeySizes[TileRepository.packTileKey(14, 51, y)] = 4
            }
            // Populate 63,599 distinct z=15 keys so total unique keys = 64,600 (<= 65,536, but 64,600 + 1,001 > 65,536!)
            for (k in 0 until 63_599) {
                cachedKeySizes[TileRepository.packTileKey(15, k / 256, k % 256)] = 4
            }
            assertEquals(64_600, cachedKeySizes.size)
            presentZoomDirs.set(presentZoomDirs.get() or (1 shl 14))
            indexedZoomDirs.set(indexedZoomDirs.get() and (1 shl 14).inv())
            indexOverflowed.set(false)

            // Trigger ensureZoomKeysIndexed(state, 14) via read miss on z=14
            assertNull(cache.read(14, 51, 9_999))
            assertFalse("PERF-006: existing z=14 keys must NOT double-count into indexOverflowed=true", indexOverflowed.get())
            assertTrue("z=14 bit must be marked indexed for O(1) miss skip", (indexedZoomDirs.get() and (1 shl 14)) != 0)
            assertTrue("cachedKeySizes must remain strictly <= 65,536", cachedKeySizes.size <= 65_536)

            // CONCURRENCY-013: close() awaits prune executor and flushes .prune_meta atomically; no hardcoded .probe left
            cache.close()
            assertTrue(".prune_meta must be flushed atomically on close()", File(cacheDir, ".prune_meta").isFile)
            assertFalse("Hardcoded .probe file must not exist", File(cacheDir, ".probe").exists())
            assertNull("rootState must be cleared on close()", TileDiskCache::class.java.getDeclaredField("rootState").apply { isAccessible = true }.get(cache))
        } finally {
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 6. CONCURRENCY-001, SEC-004, CONCURRENCY-002: PrefsStore & PrefsCommitCoordinator
    // -------------------------------------------------------------------------

    @Test
    fun concurrency001AndSec004_prefsStoreFreshBootSeedHealthAndSymlinkImportFailClosed() {
        val tmp = Files.createTempDirectory("lanea-prefs-sec").toFile()
        try {
            // CONCURRENCY-001: fresh boot where initial seed commit returns false MUST set prefsHealthy=false without NPE
            val failingSp = MemoryPrefs(commitBehavior = { false })
            val failingStore = PrefsStore(FakeContext(tmp, failingSp)) { emptyList() }
            assertTrue(failingStore.flush(3_000L))
            assertFalse("Fresh-boot seed commit failure must report prefsHealthy=false", failingStore.prefsHealthyFlow.value)

            // SEC-004: symlinked/non-regular .bak or parent dir fails closed instead of falling back to internal backup
            val sdDir = File(tmp, "sd_sec").apply { mkdirs() }
            val intDir = File(tmp, "int_sec").apply { mkdirs() }
            val sdBk = File(sdDir, "backup.json")
            val intBk = File(intDir, "backup.json")
            val cands = listOf(sdBk to true, intBk to false)
            val healthySp = MemoryPrefs()
            val store = PrefsStore(FakeContext(tmp, healthySp)) { cands }
            val snapInt = store.buildBackupSnapshot().copy(vehicleName = "InternalValid")
            assertTrue(SettingsBackupCodec.writeAtomic(intBk, snapInt))

            // 1) Normal absent SD candidate cleanly falls back to internal copy
            val okFallback = store.runBackup(BackupOp.IMPORT)
            assertTrue("Normal missing SD should fall back to internal, got $okFallback", okFallback is BackupOutcome.Imported)
            assertEquals("InternalValid", store.state.value.vehicleName)

            // 2) Directory occupying SD backup.json.bak when backup.json is absent -> MUST fail closed!
            val sdBak = File(sdDir, "backup.json.bak")
            assertTrue(sdBak.mkdir())
            val dirBakFail = store.runBackup(BackupOp.IMPORT)
            assertTrue("Directory .bak must fail closed, got $dirBakFail", dirBakFail is BackupOutcome.Failed)
            assertTrue((dirBakFail as BackupOutcome.Failed).reasonRu.contains("Повреждён backup.json на SD"))
            assertTrue(sdBak.delete())

            // 3) Symlinked SD backup.json.bak (if OS permits symlinks) -> MUST fail closed!
            val symBakOk = runCatching { Files.createSymbolicLink(sdBak.toPath(), intBk.toPath()); true }.getOrDefault(false)
            if (symBakOk) {
                val symBakFail = store.runBackup(BackupOp.IMPORT)
                assertTrue("Symlinked .bak must fail closed", symBakFail is BackupOutcome.Failed)
                assertTrue(sdBak.delete())
            }

            // 4) Symlinked SD parent directory -> MUST fail closed!
            val symParent = File(tmp, "sd_sym_parent")
            val symParentOk = runCatching { Files.createSymbolicLink(symParent.toPath(), intDir.toPath()); true }.getOrDefault(false)
            if (symParentOk) {
                val symStore = PrefsStore(FakeContext(tmp, healthySp)) { listOf(File(symParent, "backup.json") to true, intBk to false) }
                val symParentFail = symStore.runBackup(BackupOp.IMPORT)
                assertTrue("Symlinked parent dir must fail closed", symParentFail is BackupOutcome.Failed)
                assertTrue((symParentFail as BackupOutcome.Failed).reasonRu.contains("Повреждён backup.json на SD"))
            }
            store.flush()
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun concurrency002_prefsCommitCoordinatorOverflowNeverDropsDeltaKeysAndRollsBackScheduleFailure() {
        val tmp = Files.createTempDirectory("lanea-conc002").toFile()
        try {
            val sp = MemoryPrefs()
            val ctx = FakeContext(tmp, sp)
            val store = PrefsStore(ctx) { emptyList() }
            assertTrue(store.flush(3_000L))

            // 1) Block LacettiPrefsIO worker and saturate queue past MAX_QUEUE_CAPACITY (512)
            val workerBlocked = CountDownLatch(1)
            val releaseWorker = CountDownLatch(1)
            try {
                assertTrue(
                    PrefsCommitCoordinator.submit("conc002-blocker") {
                        workerBlocked.countDown()
                        releaseWorker.await(5, TimeUnit.SECONDS)
                    }
                )
                assertTrue(workerBlocked.await(3, TimeUnit.SECONDS))

                // Earliest delta writes set skin + vehicleName; 600 subsequent writes overflow queue (> 512)
                store.updatePrefs { it.copy(skin = LauncherSkin.NIGHT_DRIVE) }
                store.updatePrefs { it.copy(vehicleName = "LacettiKeep") }
                for (i in 1..600) {
                    store.updatePrefs { it.copy(accentHue = (i % 359).toFloat()) }
                }
                assertTrue("Queue must stay bounded <= ${PrefsCommitCoordinator.MAX_QUEUE_CAPACITY}", PrefsCommitCoordinator.queuedTaskCountForTest() <= PrefsCommitCoordinator.MAX_QUEUE_CAPACITY)
                assertEquals("Zero editor.apply() races permitted under overflow", 0, sp.applyCalls.get())
            } finally {
                releaseWorker.countDown()
            }
            assertTrue(store.flush(5_000L))

            // Reload fresh PrefsStore from SharedPreferences: earliest delta writes MUST survive overflow!
            val reloaded = PrefsStore(ctx) { emptyList() }
            assertEquals("Earliest skin delta must NOT be dropped on overflow", LauncherSkin.NIGHT_DRIVE, reloaded.state.value.skin)
            assertEquals("Earliest vehicleName delta must NOT be dropped on overflow", "LacettiKeep", reloaded.state.value.vehicleName)
            assertEquals((600 % 359).toFloat(), reloaded.state.value.accentHue, 0.05f)
            assertEquals("Zero editor.apply() calls throughout", 0, sp.applyCalls.get())

            // 2) Schedule failure rolls back TaskItem and queuedTaskCount cleanly
            assertTrue(PrefsCommitCoordinator.flush(3_000L))
            val beforeCount = PrefsCommitCoordinator.queuedTaskCountForTest()
            PrefsCommitCoordinator.scheduleExecutorForTest = { throw RejectedExecutionException("pool down") }
            try {
                assertFalse(PrefsCommitCoordinator.submit("rejected-task") {})
                assertEquals("Failed schedule must roll back queuedTaskCount", beforeCount, PrefsCommitCoordinator.queuedTaskCountForTest())
                assertFalse("workerRunning must be false after rejected schedule", PrefsCommitCoordinator.isWorkerRunningForTest())
            } finally {
                PrefsCommitCoordinator.scheduleExecutorForTest = null
            }
            assertTrue(PrefsCommitCoordinator.flush(3_000L))

            // 3) Overflow snapshot never allows older trailing deltas to regress odometer/state,
            //    and purgePendingOwnerTasks preserves BarrierItems, other owners, and foreign-owner snapshots.
            val workerHold = CountDownLatch(1)
            val releaseHold = CountDownLatch(1)
            val otherOwner = Any()
            val otherOwnerRan = java.util.concurrent.atomic.AtomicInteger(0)
            val otherSnapRan = java.util.concurrent.atomic.AtomicInteger(0)
            val storeOwnerRan = java.util.concurrent.atomic.AtomicInteger(0)
            try {
                assertTrue(
                    PrefsCommitCoordinator.submit("conc002-purge-hold") {
                        workerHold.countDown()
                        releaseHold.await(5, TimeUnit.SECONDS)
                    }
                )
                assertTrue(workerHold.await(3, TimeUnit.SECONDS))

                // Fill all 512 queue slots with otherOwner tasks so store's submit evicts otherOwner
                // and creates an isSnapshotTask with hasForeignAction = true.
                for (i in 1..PrefsCommitCoordinator.MAX_QUEUE_CAPACITY) {
                    assertTrue(
                        PrefsCommitCoordinator.submit(
                            label = "other-owner-task-$i",
                            coalescable = true,
                            owner = otherOwner,
                            onOverflowSnapshot = { otherSnapRan.incrementAndGet() }
                        ) { otherOwnerRan.incrementAndGet() }
                    )
                }
                store.recordTelemetrySnapshot(gpsDistanceKm = 51.2, engineSeconds = 512L)

                // Drop queue below MAX_QUEUE_CAPACITY while store's snapshot task stays queued, then submit
                // another store delta: hoisted existingSnapIdx guard must coalesce into the queued snapshot
                // instead of appending a trailing delta behind it.
                PrefsCommitCoordinator.purgePendingOwnerTasks(otherOwner)
                val countWithOnlyStoreSnap = PrefsCommitCoordinator.queuedTaskCountForTest()
                assertEquals(1, countWithOnlyStoreSnap)
                store.recordTelemetrySnapshot(gpsDistanceKm = 60.0, engineSeconds = 600L)
                assertEquals("Delta after queued snapshot must coalesce into snapshot rather than trailing it", 1, PrefsCommitCoordinator.queuedTaskCountForTest())

                // Enqueue a BarrierItem, another owner's task, and an exclusive store task after the barrier
                val flushThread = Thread { PrefsCommitCoordinator.flush(5_000L) }.apply { start() }
                val deadline = System.nanoTime() + 1_000_000_000L
                while (System.nanoTime() < deadline && flushThread.state == Thread.State.RUNNABLE) {
                    Thread.yield()
                }
                assertTrue(
                    PrefsCommitCoordinator.submit("after-barrier-other", owner = otherOwner) {
                        otherOwnerRan.incrementAndGet()
                    }
                )
                assertTrue(
                    PrefsCommitCoordinator.submit("after-barrier-store", owner = store) {
                        storeOwnerRan.incrementAndGet()
                    }
                )
                // Direct purge for store drops store's own non-foreign task while preserving BarrierItem,
                // otherOwner's task, and store's hasForeignAction=true combined overflow snapshot.
                PrefsCommitCoordinator.purgePendingOwnerTasks(store)
                releaseHold.countDown()
                flushThread.join(5_000L)
                assertFalse("Flush barrier must complete cleanly after purge", flushThread.isAlive)
            } finally {
                releaseHold.countDown()
            }
            assertTrue(store.flush(5_000L))
            assertEquals("Purged exclusive store task must not execute", 0, storeOwnerRan.get())
            assertTrue("Foreign overflow snapshot must still execute", otherSnapRan.get() >= 1)
            assertTrue("Other owner task after barrier must still execute", otherOwnerRan.get() >= 1)
            val afterOverflowReload = PrefsStore(ctx) { emptyList() }
            assertEquals(60.0, afterOverflowReload.background.totalGpsDistanceKm, 1e-9)
            assertEquals(600L, afterOverflowReload.background.totalEngineSeconds)
        } finally {
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 7. CONCURRENCY-003 & CONCURRENCY-004: TripHistoryStore
    // -------------------------------------------------------------------------

    @Test
    fun concurrency003_tripHistoryCoalescedAsyncFailuresRollBackToPersistedS0AndInvokeAllCallbacks() {
        val tmp = Files.createTempDirectory("lanea-conc003").toFile()
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "lanea-trip-c3").apply { isDaemon = true } }
        val gateOpen = AtomicBoolean(true)
        val gateLatch = AtomicReference(CountDownLatch(0))
        val gatedDisp = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                ioExec.execute {
                    if (!gateOpen.get()) gateLatch.get().await(5, TimeUnit.SECONDS)
                    block.run()
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + gatedDisp)
        val store = TripHistoryStore(tmp, scope, gatedDisp)
        val ioLock = TripHistoryStore::class.java.getDeclaredField("ioLock").apply { isAccessible = true }.get(store)!!
        try {
            assertTrue(store.awaitPendingIoForTest(3_000L))
            // Seed durably persisted S0 (1 trip, pin null) and F0 (1 fillup)
            assertTrue(store.recordCompletedTrip(1_000L, 61_000L, 5.0, 60L, 50.0))
            assertTrue(store.addManualFillup(10_000.0, 30.0, 10_000L))
            assertTrue(store.awaitPendingIoForTest(3_000L))
            val s0 = store.history.value
            val f0 = store.fillups.value
            assertEquals(1, s0.trips.size)
            assertEquals(1, f0.size)

            // Gate async worker so M1 & M2 coalesce before IO executes; block both files with directories so persistence FAILS
            val release = CountDownLatch(1)
            gateLatch.set(release)
            gateOpen.set(false)

            val cb1Fired = AtomicBoolean(false)
            val cb2Fired = AtomicBoolean(false)
            val sawLockHeld = AtomicBoolean(false)
            assertTrue(store.recordParkedPin(55.35, 86.08, 20_000L, "Pin1") {
                if (Thread.holdsLock(ioLock)) sawLockHeld.set(true)
                cb1Fired.set(true)
            })
            assertTrue(store.recordParkedPin(55.36, 86.09, 30_000L, "Pin2") {
                if (Thread.holdsLock(ioLock)) sawLockHeld.set(true)
                cb2Fired.set(true)
            })
            assertTrue(store.addManualFillup(10_400.0, 32.0, 20_000L))
            assertTrue(store.addManualFillup(10_800.0, 34.0, 30_000L))

            val histFile = File(tmp, TripHistoryStore.HISTORY_FILENAME)
            val fillFile = File(tmp, TripHistoryStore.FILLUPS_FILENAME)
            assertTrue(histFile.delete() && histFile.mkdir())
            assertTrue(fillFile.delete() && fillFile.mkdir())

            gateOpen.set(true)
            release.countDown()
            assertTrue(store.awaitPendingIoForTest(3_000L))

            assertEquals("History must roll back to durably persisted S0, not phantom S1", s0, store.history.value)
            assertEquals("Fillups must roll back to durably persisted F0, not phantom F1", f0, store.fillups.value)
            assertTrue("Coalesced M1 onPersistFailed callback must fire", cb1Fired.get())
            assertTrue("Final M2 onPersistFailed callback must fire", cb2Fired.get())
            assertFalse("Callbacks must never run while holding ioLock", sawLockHeld.get())
        } finally {
            store.close()
            scope.cancel()
            ioExec.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun concurrency004_preHydrationStableTripIdNeverDeletesHistoricalTrip1AndCloseDrainsPending() {
        val tmp = Files.createTempDirectory("lanea-conc004").toFile()
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "lanea-trip-c4").apply { isDaemon = true } }
        try {
            // Seed disk with historical trip #1 (id = 1L)
            TripHistoryStore(tmp, asyncScope = null).use { seed ->
                val id1 = seed.recordCompletedTripReturningId(1_000L, 61_000L, 12.0, 60L, 60.0, endLabel = "HistTrip1")
                assertEquals(1L, id1)
            }

            // 1) Pre-hydration recordCompletedTripReturningId + removeTripEntry(newId) MUST preserve historical trip #1
            val hydrateEntered = CountDownLatch(1)
            val releaseHydrate = CountDownLatch(1)
            val gatedDisp = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    ioExec.execute {
                        hydrateEntered.countDown()
                        releaseHydrate.await(5, TimeUnit.SECONDS)
                        block.run()
                    }
                }
            }
            val scope = CoroutineScope(SupervisorJob() + gatedDisp)
            val store = TripHistoryStore(tmp, scope, gatedDisp)
            try {
                assertTrue(hydrateEntered.await(3, TimeUnit.SECONDS))
                val newId = store.recordCompletedTripReturningId(200_000L, 260_000L, 3.0, 60L, 40.0, endLabel = "NewPreHydrate")
                assertNotNull(newId)
                assertNotEquals("Pre-hydration trip ID must not collide with historical id=1L", 1L, newId)
                assertTrue(store.removeTripEntry(newId!!))

                releaseHydrate.countDown()
                assertTrue(store.awaitPendingIoForTest(3_000L))
                assertEquals(1, store.history.value.trips.size)
                assertEquals("Historical trip #1 must survive undo of pre-hydration trip", 1L, store.history.value.trips[0].id)
                assertEquals("HistTrip1", store.history.value.trips[0].endLabel)
            } finally {
                releaseHydrate.countDown()
                store.close()
                scope.cancel()
            }

            // 2) close() before hydration finishes MUST persist acknowledged pre-hydration trip & fillup (never discard)
            val hydrate2Entered = CountDownLatch(1)
            val releaseHydrate2 = CountDownLatch(1)
            val gatedDisp2 = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    ioExec.execute {
                        hydrate2Entered.countDown()
                        releaseHydrate2.await(5, TimeUnit.SECONDS)
                        block.run()
                    }
                }
            }
            val scope2 = CoroutineScope(SupervisorJob() + gatedDisp2)
            val store2 = TripHistoryStore(tmp, scope2, gatedDisp2)
            assertTrue(hydrate2Entered.await(3, TimeUnit.SECONDS))
            assertNotNull(store2.recordCompletedTripReturningId(500_000L, 560_000L, 8.5, 60L, 70.0, endLabel = "SavedOnClose"))
            assertTrue(store2.addManualFillup(15_000.0, 42.0, 500_000L))
            releaseHydrate2.countDown()
            store2.close()
            scope2.cancel()

            TripHistoryStore(tmp, asyncScope = null).use { reloaded ->
                assertEquals("Both historical and pre-hydration trips must persist across close()", 2, reloaded.history.value.trips.size)
                assertTrue(reloaded.history.value.trips.any { it.endLabel == "SavedOnClose" })
                assertTrue(reloaded.history.value.trips.any { it.endLabel == "HistTrip1" })
                assertEquals("Pre-hydration fillup must persist across close()", 1, reloaded.fillups.value.size)
            }
        } finally {
            ioExec.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 8. CONCURRENCY-006: WeatherRepository cachedForecastCoords race
    // -------------------------------------------------------------------------

    @Test
    fun concurrency006_weatherAsyncLoadNeverClobbersFreshForecastCoordsFromNewCity() {
        val tmp = Files.createTempDirectory("lanea-conc006").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sp = MemoryPrefs()
            val ctx = FakeContext(tmp, sp)
            val prefsStore = PrefsStore(ctx) { emptyList() }
            val nowWall = 1_750_000_000_000L
            val today = java.time.Instant.ofEpochMilli(nowWall).atZone(java.time.ZoneId.systemDefault()).toLocalDate()

            // Seed weather_forecast_5d.json for Kemerovo (55.35, 86.08)
            val seeder = WeatherRepository(ctx, prefsStore, scope, { nowWall }, { 1_000L }, { false }, null)
            val oldDays = listOf(DailyWeatherForecast(today.toString(), "Сегодня", 10, 20, 1, 10, 12, BlackIceRisk.NONE))
            assertTrue(seeder.persistCachedDailyForecast(oldDays, nowWall - 1_000L, 55.35, 86.08))
            seeder.close()

            // Create new async WeatherRepository via reflection with asyncInitialLoad=true and mock live fetch for Novosibirsk (55.01, 82.93 -> >200 km)
            val ctor = WeatherRepository::class.java.declaredConstructors.first { it.parameterCount == 9 }.apply { isAccessible = true }
            val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val liveJson = """
                {
                  "current": {"temperature_2m": 18.0, "apparent_temperature": 17.0, "weather_code": 0, "wind_speed_10m": 5.0},
                  "daily": {
                    "time": ["$today", "${today.plusDays(1)}"],
                    "temperature_2m_max": [22.0, 24.0],
                    "temperature_2m_min": [12.0, 14.0],
                    "weather_code": [0, 1],
                    "precipitation_probability_max": [0, 10],
                    "wind_speed_10m_max": [8.0, 10.0]
                  }
                }
            """.trimIndent()
            val repo = ctor.newInstance(
                ctx, prefsStore, liveScope,
                { nowWall }, { 10_000L }, { true }, { _: String -> liveJson }, null, true
            ) as WeatherRepository
            try {
                // Immediately fetch fresh Novosibirsk weather while asyncInitialLoad reads Kemerovo file
                repo.refreshIfStale(55.01, 82.93, force = true)
                runBlocking {
                    withTimeout(5_000L) {
                        repo.awaitInitialCacheLoadForTest()
                        while (repo.isRefreshing.value || repo.dailyForecast.value.size < 2) {
                            kotlinx.coroutines.delay(15L)
                        }
                    }
                }
                // Next refreshIfStale at Novosibirsk MUST NOT wipe the fresh 5-day forecast (cachedForecastCoords was not clobbered by Kemerovo!)
                repo.refreshIfStale(55.01, 82.93, force = false)
                assertEquals(2, repo.dailyForecast.value.size)
                assertEquals(22, repo.dailyForecast.value[0].tempMaxC)
            } finally {
                repo.close()
                liveScope.cancel()
            }
            prefsStore.flush()
        } finally {
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 9. CONCURRENCY-011: TileRepository & OsmTileHttpClient cancellation disconnect
    // -------------------------------------------------------------------------

    @Test
    fun concurrency011_cancelledTileFetchDisconnectsBlockingSocketImmediatelyWithoutBackoff() {
        val tmp = Files.createTempDirectory("lanea-conc011").toFile()
        try {
            val ctx = FakeContext(tmp)
            val client = OsmTileHttpClient(ctx, DataNetSecurity.DEFAULT_USER_AGENT) {}
            val entered = CountDownLatch(1)
            val disconnected = CountDownLatch(1)
            val connRef = AtomicReference<BlockingDisconnectHttpsConn?>(null)
            val job = Job()
            val caughtCancel = AtomicBoolean(false)

            val worker = Thread {
                try {
                    client.fetchTileConditionalWithCancel(
                        z = 12, x = 3028, y = 1280,
                        connectionOpener = { url ->
                            BlockingDisconnectHttpsConn(url, entered, disconnected).also { connRef.set(it) }
                        },
                        cancelJob = job
                    )
                } catch (_: CancellationException) {
                    caughtCancel.set(true)
                }
            }.apply { isDaemon = true; start() }

            assertTrue("HTTP worker must block in getResponseCode()", entered.await(3, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            job.cancel()
            assertTrue("Cancellation must disconnect active HttpsURLConnection promptly", disconnected.await(500, TimeUnit.MILLISECONDS))
            worker.join(2_000L)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

            assertTrue("Cancellation disconnect took ${elapsedMs}ms (must be < 500ms)", elapsedMs < 500L)
            assertTrue("OsmTileHttpClient must rethrow CancellationException", caughtCancel.get())
            assertFalse("Cancelled tile fetch must NOT trigger network backoff", client.isBackedOff(0L))

            // Healthy completed HTTP 200 must NOT disconnect keep-alive connection
            val validPng = buildMinimalValidPng256()
            val healthyDisconnected = AtomicBoolean(false)
            val healthyJob = Job()
            val okRes = client.fetchTileConditionalWithCancel(
                z = 12, x = 3028, y = 1281,
                connectionOpener = { url ->
                    object : HttpsURLConnection(URL(url)) {
                        override fun getResponseCode(): Int = 200
                        override fun getContentLengthLong(): Long = validPng.size.toLong()
                        override fun getInputStream(): InputStream = ByteArrayInputStream(validPng)
                        override fun getErrorStream(): InputStream? = null
                        override fun disconnect() { healthyDisconnected.set(true) }
                        override fun connect() = Unit
                        override fun usingProxy(): Boolean = false
                        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
                        override fun getLocalCertificates(): Array<Certificate>? = null
                        override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    }
                },
                cancelJob = healthyJob
            )
            assertNotNull(okRes.bytes)
            assertFalse("Healthy HTTP 200 must preserve keep-alive connection", healthyDisconnected.get())
            client.close()
        } finally {
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 10. CONCURRENCY-012: RouteRepository .bak-first delete, off-main disconnect/IO, interrupt restore
    // -------------------------------------------------------------------------

    @Test
    fun concurrency012_routeRepositoryDeletesBakBeforePrimaryOffloadsMainThreadAndRestoresInterrupt() {
        val tmp = Files.createTempDirectory("lanea-conc012").toFile()
        try {
            // 1) .bak MUST be deleted BEFORE active_route.json so a failed .bak delete never leaves orphan .bak to resurrect cleared route
            val routeFile = File(tmp, "active_route.json")
            val bakDir = File(tmp, "active_route.json.bak")
            val coords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.0960)
            val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
            val sampleRoute = ActiveRouteState.Active(
                "Кемерово", 55.3550, 86.0960, coords, cum, cum.last().toDouble(), cum.last().toDouble(),
                120, 120, 0, isOfflineFallback = false, isOffRoute = false, updatedAtMs = 1_700_000_000_000L
            )
            routeFile.writeText(RouteRepository.encodeRouteJson(sampleRoute))
            assertTrue(bakDir.mkdir())
            assertFalse("deleteFileAndBackupNoFollow must fail when .bak cannot be removed", AtomicJsonFileStore.deleteFileAndBackupNoFollow(routeFile))
            assertTrue("Primary active_route.json must NOT be deleted when .bak removal fails", routeFile.exists())
            assertTrue(bakDir.delete())
            assertTrue(File(tmp, "active_route.json.bak").apply { writeText("old-bak") }.isFile)
            assertTrue(AtomicJsonFileStore.deleteFileAndBackupNoFollow(routeFile))
            assertFalse(File(tmp, "active_route.json.bak").exists())
            assertFalse(routeFile.exists())

            // 2) On Main thread with cancelled scope: clearRoute() offloads disconnect & delete off Main thread
            routeFile.writeText(RouteRepository.encodeRouteJson(sampleRoute))
            val activeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val repo = RouteRepository(tmp, activeScope)
            runBlocking { withTimeout(3_000L) { repo.awaitInitialRestoreForTest() } }
            val fakeMainThread = Thread.currentThread()
            repo.mainThreadCheckForTest = { Thread.currentThread() === fakeMainThread }

            val disconnectThread = AtomicReference<Thread?>(null)
            val discLatch = CountDownLatch(1)
            val activeConnsField = RouteRepository::class.java.getDeclaredField("activeConnections").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val activeConns = activeConnsField.get(repo) as MutableSet<HttpsURLConnection>
            activeConns.add(BlockingDisconnectHttpsConn("https://routing.openstreetmap.de/test", CountDownLatch(1), discLatch, disconnectThread))

            activeScope.cancel()
            repo.clearRoute()
            assertTrue("Disconnect must execute on background IO thread", discLatch.await(3, TimeUnit.SECONDS))
            assertNotEquals("disconnectAllQuietly must NEVER run synchronously on Main thread", fakeMainThread, disconnectThread.get())
            assertTrue("Offloaded fallback delete must complete", repo.awaitPendingDeleteForTest(3_000L))
            assertFalse("active_route.json must be deleted off Main thread", routeFile.exists())

            // 3) close() restores Thread.currentThread().isInterrupted on InterruptedException
            val blockingLatch = CountDownLatch(1)
            val latchesField = RouteRepository::class.java.getDeclaredField("pendingIoLatches").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (latchesField.get(repo) as MutableList<CountDownLatch>).add(blockingLatch)
            val wasInterruptedAfterClose = AtomicBoolean(false)
            val t = Thread {
                Thread.currentThread().interrupt()
                repo.close()
                wasInterruptedAfterClose.set(Thread.currentThread().isInterrupted)
            }.apply { start() }
            t.join(3_000L)
            assertTrue("RouteRepository.close() must preserve interrupt flag on InterruptedException", wasInterruptedAfterClose.get())
        } finally {
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 11. PROTO-001: SavedPlacesCatalog.toGeoUri fixed-point decimal formatting
    // -------------------------------------------------------------------------

    @Test
    fun proto001_savedPlacesToGeoUriEmitsFixedPointDecimalsUnderCommaLocaleAndRoundTrips() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val vectors = listOf(
                51.477928 to 0.000512345678,
                0.000123456 to 36.821945,
                51.477928 to -0.0001234567,
                1e-9 to 86.087314
            )
            val geoRe = Regex("""^geo:[+-]?\d+(?:\.\d+)?,[+-]?\d+(?:\.\d+)?\?q=[+-]?\d+(?:\.\d+)?,[+-]?\d+(?:\.\d+)?\(.*\)$""")
            for ((idx, pair) in vectors.withIndex()) {
                val (lat, lon) = pair
                val place = SavedPlace("p$idx", "Point$idx", lat, lon, SavedPlaceIcon.PIN)
                val uri = SavedPlacesCatalog.toGeoUri(place)
                assertFalse("Must never emit scientific notation: $uri", uri.contains("E-") || uri.contains("e-"))
                assertTrue("Must match RFC 5870 fixed-decimal geo URI: $uri", geoRe.matches(uri))

                val parsedYandex = YandexLinkParser.parseSharedText(uri)
                assertNotNull("YandexLinkParser must parse $uri", parsedYandex)
                assertEquals(lat, parsedYandex!!.destLat, 1e-10)
                assertEquals(lon, parsedYandex.destLon, 1e-10)

                val parsedDeep = TwoGisAndDeepLinkParser.parseSharedLink(uri)
                assertNotNull("TwoGisAndDeepLinkParser must parse $uri", parsedDeep)
                assertEquals(lat, parsedDeep!!.target.destLat, 1e-10)
                assertEquals(lon, parsedDeep.target.destLon, 1e-10)

                val roundTripped = SavedPlacesCatalog.decode(SavedPlacesCatalog.encode(listOf(place)))
                assertEquals(1, roundTripped.size)
                assertEquals(lat, roundTripped[0].lat, 1e-12)
                assertEquals(lon, roundTripped[0].lon, 1e-12)
            }
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    // -------------------------------------------------------------------------
    // 12. PROTO-002: ObdDtcCatalog cross-ECU odd-byte framing desync
    // -------------------------------------------------------------------------

    @Test
    fun proto002_obdDtcCatalogEnforcesEvenFramingPerEcuAndNeverFabricatesPhantomDtcs() {
        // 1) Multi-ECU CAN SF: ECU 7E8 has truncated odd payload (3 bytes: 01 15 03); ECU 7E9 has healthy P0304 (03 04)
        val canSfMulti = "7E8 05 43 02 01 15 03\r7E9 04 43 01 03 04\r>"
        val sfCodes = ObdDtcCatalog.parseMode03Response(canSfMulti)!!.map { it.code }.toSet()
        assertEquals(setOf("P0115", "P0304"), sfCodes)
        assertFalse("Must NOT fabricate phantom P0301", "P0301" in sfCodes)

        // 2) Truncated CAN ATH1 ISO-TP MF on 7E8 (missing trailing byte) + healthy ECU 7E9 (P0562)
        val canMfTrunc = "7E8 10 09 43 03 01 15 03\r7E9 04 43 01 05 62\r>"
        val mfCodes = ObdDtcCatalog.parseMode03Response(canMfTrunc)!!.map { it.code }.toSet()
        assertEquals(setOf("P0115", "P0562"), mfCodes)
        assertFalse("Must NOT fabricate phantom P0305", "P0305" in mfCodes)

        // 3) Truncated ATH0 ISO-TP MF (5 bytes total: 43 02 01 15 03) followed by healthy 43 01 05 62
        val ath0Trunc = "005\r0: 43 02 01 15 03\r43 01 05 62\r>"
        val ath0Codes = ObdDtcCatalog.parseMode03Response(ath0Trunc)!!.map { it.code }.toSet()
        assertEquals(setOf("P0115", "P0562"), ath0Codes)

        // 4) KWP2000 even dataLen=4 (`43 01 15 03` -> 3 DTC bytes, odd!) + second ECU (`43 05 62`)
        val kwpOdd = "84 F1 10 43 01 15 03 AA\r83 F1 11 43 05 62 BB\r>"
        val kwpCodes = ObdDtcCatalog.parseMode03Response(kwpOdd)!!.map { it.code }.toSet()
        assertEquals(setOf("P0115", "P0562"), kwpCodes)

        // 5) Odd headerless frame (`43 91 00 15` -> 3 bytes after 43, 0x91 > 32) + healthy `43 03 04`
        val oddHeaderless = "43 91 00 15\r43 03 04\r>"
        val hlCodes = ObdDtcCatalog.parseMode03Response(oddHeaderless)!!.map { it.code }.toSet()
        assertTrue("Healthy ECU P0304 must survive odd headerless predecessor", "P0304" in hlCodes)
        assertFalse("Stray byte 0x15 must not pair with next ECU's 0x03", "P1503" in hlCodes)
    }

    // -------------------------------------------------------------------------
    // 13. PROTO-003: TwoGisAndDeepLinkParser multi-stop /directions/points/
    // -------------------------------------------------------------------------

    @Test
    fun proto003_twoGisMultiStopDirectionsParseFirstAsOriginLastAsDestAndNeverFallBackToViewportM() {
        // 3-waypoint URL with %7C and ?m= viewport center -> origin=p1, dest=p3 (NOT ?m=)
        val url3 = "https://2gis.ru/kemerovo/directions/points/86.0800,55.3500;111%7C86.1000,55.3600;222%7C86.1200,55.3700;333?m=86.0000,55.0000%2F12"
        val p3 = TwoGisAndDeepLinkParser.parseSharedLink(url3)
        assertNotNull(p3)
        assertEquals(55.3700, p3!!.target.destLat, 1e-6)
        assertEquals(86.1200, p3.target.destLon, 1e-6)
        assertEquals(55.3500, p3.target.originLat!!, 1e-6)
        assertEquals(86.0800, p3.target.originLon!!, 1e-6)

        // 4-waypoint URL with raw | and %3B object IDs
        val url4 = "https://2gis.ru/kemerovo/directions/points/86.08,55.35%3B1|86.09,55.36|86.10,55.37;3|86.11,55.38?m=85.00,54.00/10"
        val p4 = TwoGisAndDeepLinkParser.parseSharedLink(url4)
        assertNotNull(p4)
        assertEquals(55.38, p4!!.target.destLat, 1e-6)
        assertEquals(86.11, p4.target.destLon, 1e-6)
        assertEquals(55.35, p4.target.originLat!!, 1e-6)
        assertEquals(86.08, p4.target.originLon!!, 1e-6)

        // 2-waypoint URL with leading blank origin (`|dest`) still works
        val url2 = "https://2gis.ru/kemerovo/directions/points/%7C86.1200,55.3700?m=86.0000,55.0000/12"
        val p2 = TwoGisAndDeepLinkParser.parseSharedLink(url2)
        assertNotNull(p2)
        assertNull(p2!!.target.originLat)
        assertEquals(55.3700, p2.target.destLat, 1e-6)
        assertEquals(86.1200, p2.target.destLon, 1e-6)

        // Malformed OR unbounded (>16 stops) /directions/points/ MUST return null and NEVER fall through to ?m=
        assertNull(
            TwoGisAndDeepLinkParser.parseSharedLink(
                "https://2gis.ru/kemerovo/directions/points/86.08,55.35|bad_stop|86.12,55.37?m=86.00,55.00/12"
            )
        )
        val tooMany = (1..20).joinToString("%7C") { "86.08,55.35" }
        assertNull(
            TwoGisAndDeepLinkParser.parseSharedLink(
                "https://2gis.ru/kemerovo/directions/points/$tooMany?m=86.00,55.00/12"
            )
        )

        // Regular non-directions ?m= link still works
        val geoM = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo?m=86.0873,55.3549%2F14")
        assertNotNull(geoM)
        assertEquals(55.3549, geoM!!.target.destLat, 1e-6)
    }

    // -------------------------------------------------------------------------
    // 14. PERF-002 (data half) & PERF-003: AppCatalogRepository
    // -------------------------------------------------------------------------

    @Test
    fun perf002AndPerf003_appCatalogPerPackageIconFlowIsolatesUpdatesAndSkipsOverrideLabelLoads() {
        val tmp = Files.createTempDirectory("lanea-perf-catalog").toFile()
        try {
            val overrideLoadLabelCalled = AtomicInteger(0)
            val iconDecodeCalls = ConcurrentHashMap<String, AtomicInteger>()
            val repo = AppCatalogRepository(
                context = FakeContext(tmp),
                appListLoader = {
                    listOf(
                        AppCatalogEntryRaw("com.acloud.stub.extradio") {
                            overrideLoadLabelCalled.incrementAndGet()
                            "ShouldNotBeCalled"
                        },
                        AppCatalogEntryRaw("com.example.alpha") { "Alpha" },
                        AppCatalogEntryRaw("com.example.beta") { "Beta" }
                    )
                },
                iconLoader = { pkg ->
                    iconDecodeCalls.computeIfAbsent(pkg) { AtomicInteger(0) }.incrementAndGet()
                    LoadedIconResult(FakeImgBmp(), 9_216)
                }
            )
            try {
                // reloadApps must NOT eagerly pre-decode icons AND must skip loadLabel() for friendlyLabelOverride packages
                repo.reloadApps()
                runBlocking { withTimeout(3_000L) { while (!repo.loadedOnce.value) kotlinx.coroutines.delay(10L) } }
                assertEquals("friendlyLabelOverride must skip PM loadLabel()", 0, overrideLoadLabelCalled.get())
                assertTrue("reloadApps must NOT eagerly decode all app icons", iconDecodeCalls.isEmpty())
                assertEquals("Радио FM", repo.apps.value.first { it.packageName == "com.acloud.stub.extradio" }.label)

                // Per-package iconFlow(pkgA) updates ONLY pkgA without touching pkgB's slot or decoding pkgB
                val flowA = repo.iconFlow("com.example.alpha")
                runBlocking { withTimeout(3_000L) { while (flowA.value == null) kotlinx.coroutines.delay(10L) } }
                assertNotNull(flowA.value)
                assertEquals(1, iconDecodeCalls["com.example.alpha"]?.get())
                assertNull("Unrequested package beta must not be decoded", iconDecodeCalls["com.example.beta"])

                // onTrimMemory clears non-pinned slot flows while keeping pinned slot flows alive
                repo.preloadIcons(listOf("com.example.beta"))
                val flowB = repo.iconFlow("com.example.beta")
                runBlocking { withTimeout(3_000L) { while (flowB.value == null) kotlinx.coroutines.delay(10L) } }
                repo.onTrimMemory()
                assertNull("Non-pinned slot flow must clear on onTrimMemory()", flowA.value)
                assertNotNull("Pinned slot flow must survive onTrimMemory()", flowB.value)
            } finally {
                repo.close()
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 15. Edge-branch verification for AtomicJsonFileStore, TwoGisAndDeepLinkParser, TripHistoryStore
    // -------------------------------------------------------------------------

    @Test
    fun atomicJsonFileStoreAndDataFileSecurityEdgeBranches() {
        val tmp = Files.createTempDirectory("lanea-atomic-edges").toFile()
        try {
            // 1. DataFileSecurity.reapStaleTempFiles extreme timestamps, future skew, dir .tmp, short .tmp
            DataFileSecurity.fsyncDirBestEffort(null)
            val staleTmp = File(tmp, "cfg.json.abc123.tmp").apply { writeText("old") }
            val futureTmp = File(tmp, "cfg.json.def456.tmp").apply { writeText("fut") }
            val dirTmp = File(tmp, "cfg.json.dir789.tmp").apply { mkdir() }
            val shortTmp = File(tmp, "cfg.json..tmp").apply { writeText("short") }
            val exactShort = File(tmp, "cfg.json.tmp").apply { writeText("short2") }
            val now = 1_700_000_000_000L
            Files.setLastModifiedTime(staleTmp.toPath(), FileTime.fromMillis(now - 120_000L))
            Files.setLastModifiedTime(futureTmp.toPath(), FileTime.fromMillis(now + 600_000L))
            val reaped = DataFileSecurity.reapStaleTempFiles(tmp, "cfg.json", nowEpochMs = now)
            assertEquals("Stale + future-skewed temp files must be reaped", 2, reaped)
            assertTrue("Directory .tmp must not be reaped", dirTmp.isDirectory)
            assertTrue("Short .tmp must not be reaped", exactShort.isFile)
            assertEquals(0, DataFileSecurity.reapStaleTempFiles(tmp, "cfg.json", nowEpochMs = Long.MIN_VALUE))
            assertEquals(0, DataFileSecurity.reapStaleTempFiles(tmp, "cfg.json", nowEpochMs = Long.MAX_VALUE))
            shortTmp.delete()

            // 2. readRegularBytesReadOnly + existsOrRecoverable + hasUnsafeCandidatePath hazards
            val regularFile = File(tmp, "plain.json").apply { writeText("{\"a\":1}") }
            assertNull(AtomicJsonFileStore.readRegularBytesReadOnly(regularFile, 0))
            assertNull(AtomicJsonFileStore.readRegularBytesReadOnly(File(tmp, "missing.json"), 1024))
            assertNotNull(AtomicJsonFileStore.readRegularBytesReadOnly(regularFile, 1024))
            assertFalse(AtomicJsonFileStore.hasUnsafeCandidatePath(regularFile))
            assertTrue(AtomicJsonFileStore.existsOrRecoverable(regularFile))

            // Ancestor is regular file (not dir) -> hasUnsafeCandidatePath=true, existsOrRecoverable=false
            val ancestorAsFile = File(tmp, "anc_file").apply { writeText("x") }
            val underAncFile = File(File(ancestorAsFile, "sub"), "x.json")
            assertTrue(AtomicJsonFileStore.hasUnsafeCandidatePath(underAncFile))
            assertFalse(AtomicJsonFileStore.existsOrRecoverable(underAncFile))

            // Parent is regular file -> hasUnsafeCandidatePath=true, existsOrRecoverable=false
            val underParentFile = File(ancestorAsFile, "x.json")
            assertTrue(AtomicJsonFileStore.hasUnsafeCandidatePath(underParentFile))
            assertFalse(AtomicJsonFileStore.existsOrRecoverable(underParentFile))

            // Target is directory -> unsafe & not recoverable & delete returns false
            val targetDir = File(tmp, "target_as_dir.json").apply { mkdir() }
            assertTrue(AtomicJsonFileStore.hasUnsafeCandidatePath(targetDir))
            assertFalse(AtomicJsonFileStore.existsOrRecoverable(targetDir))
            assertFalse(AtomicJsonFileStore.deleteFileAndBackupNoFollow(targetDir))

            // Absent target + .bak is directory -> unsafe & delete fails closed
            val bakHazardTarget = File(tmp, "bak_hazard.json")
            val bakHazardDir = File(tmp, "bak_hazard.json.bak").apply { mkdir() }
            assertTrue(AtomicJsonFileStore.hasUnsafeCandidatePath(bakHazardTarget))
            assertFalse(AtomicJsonFileStore.existsOrRecoverable(bakHazardTarget))
            assertFalse(AtomicJsonFileStore.deleteFileAndBackupNoFollow(bakHazardTarget))
            bakHazardDir.delete()

            // Absent target + regular .bak -> safe, recoverable, and delete removes .bak cleanly
            val bakOnlyTarget = File(tmp, "bak_only.json")
            val bakOnly = File(tmp, "bak_only.json.bak").apply { writeText("{}") }
            assertFalse(AtomicJsonFileStore.hasUnsafeCandidatePath(bakOnlyTarget))
            assertTrue(AtomicJsonFileStore.existsOrRecoverable(bakOnlyTarget))
            assertTrue(AtomicJsonFileStore.deleteFileAndBackupNoFollow(bakOnlyTarget))
            assertFalse(bakOnly.exists())

            // Both target + .bak regular -> delete removes both cleanly
            val bothTarget = File(tmp, "both.json").apply { writeText("{}") }
            val bothBak = File(tmp, "both.json.bak").apply { writeText("{}") }
            assertTrue(AtomicJsonFileStore.deleteFileAndBackupNoFollow(bothTarget))
            assertFalse(bothTarget.exists())
            assertFalse(bothBak.exists())

            // prepareSafeWriteParent rejects directory target and creates missing parent cleanly
            assertNull(AtomicJsonFileStore.prepareSafeWriteParent(targetDir))
            val nestedTarget = File(File(tmp, "newsub"), "ok.json")
            assertTrue(AtomicJsonFileStore.writeAtomicBytes(nestedTarget, "{\"ok\":true}".toByteArray()))
            assertTrue(nestedTarget.isFile)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun twoGisAndDeepLinkParserEdgeWrappersProseAndStrictTokenBranches() {
        // Outbound builders: with origin, without origin, invalid dest
        assertEquals("", TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(91.0, 86.0))
        assertTrue(TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(55.3549, 86.0873).contains("/to/86.087300,55.354900"))
        assertTrue(
            TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(55.3549, 86.0873, 55.34, 86.07)
                .contains("/from/86.070000,55.340000/to/86.087300,55.354900")
        )
        assertEquals("", TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(Double.NaN, 86.0))
        assertTrue(TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(55.3549, 86.0873).contains("lat_to=55.354900"))
        assertTrue(
            TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(55.3549, 86.0873, 55.34, 86.07)
                .contains("lat_from=55.340000&lon_from=86.070000&lat_to=55.354900")
        )

        // Nested parens in geo:, outer brackets/quotes/punctuation, schemeless promotion, prose fallback
        val geoNested = TwoGisAndDeepLinkParser.parseSharedLink(
            "(geo:55.3549,86.0873?q=55.3549,86.0873(Кафе (Центр) 24))!!!"
        )
        assertNotNull(geoNested)
        assertEquals(55.3549, geoNested!!.target.destLat, 1e-6)

        val geoBracketed = TwoGisAndDeepLinkParser.parseSharedLink("[geo:55.3549,86.0873]")
        assertNotNull(geoBracketed)
        assertEquals(55.3549, geoBracketed!!.target.destLat, 1e-6)

        val twoGisPort443 = TwoGisAndDeepLinkParser.parseSharedLink(
            "https://2gis.ru:443/kemerovo/geo/86.0873,55.3549\nВстреча в 14:30 дом 12/3"
        )
        assertNotNull(twoGisPort443)
        assertEquals(55.3549, twoGisPort443!!.target.destLat, 1e-6)

        val promotedTwoGis = TwoGisAndDeepLinkParser.parseSharedLink("2gis.ru/kemerovo/geo/86.0873,55.3549")
        assertNotNull(promotedTwoGis)
        assertEquals(55.3549, promotedTwoGis!!.target.destLat, 1e-6)

        // Unknown URL-like tokens fail closed under SEC-007
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("foo?bar=1 https://yandex.ru/maps/?ll=86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("encoded%3Alink https://yandex.ru/maps/?ll=86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("word/slug https://yandex.ru/maps/?ll=86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("bad:colon https://yandex.ru/maps/?ll=86.0873,55.3549"))

        val proseOnlyFallback = TwoGisAndDeepLinkParser.parseSharedLink(
            "https://yandex.ru/maps/?ll=86.0873,55.3549&z=15\n" +
                "Дом 12/3 в 14:30"
        )
        assertNotNull(proseOnlyFallback)
        assertEquals("Дом 12/3 в 14:30", proseOnlyFallback!!.target.label)

        // Strict 2GIS token variants: userinfo/non-443 port rejected, dgis from/to, dgis to, dgis unknown path
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://user@2gis.ru/kemerovo/geo/86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru:8443/kemerovo/geo/86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/unknown/path?m=86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/from/86.07,55.34/to/999.0,999.0"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/to/999.0,999.0"))

        val dgisFromTo = TwoGisAndDeepLinkParser.parseSharedLink(
            "dgis://2gis.ru/routeSearch/rsType/car/from/86.07,55.34/to/86.0873,55.3549"
        )
        assertNotNull(dgisFromTo)
        assertEquals(55.3549, dgisFromTo!!.target.destLat, 1e-6)
        assertEquals(55.34, dgisFromTo.target.originLat!!, 1e-6)

        val dgisTo = TwoGisAndDeepLinkParser.parseSharedLink(
            "dgis://2gis.ru/routeSearch/rsType/car/to/86.0873,55.3549"
        )
        assertNotNull(dgisTo)
        assertEquals(55.3549, dgisTo!!.target.destLat, 1e-6)

        // Bracketed IPv6 literal [::1] does not crash wrapper stripping
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("[::1]"))
    }

    @Test
    fun tripHistoryStorePreHydrationFutureSchemaClosedAndSyncFallbackBranches() {
        // 1. Pre-hydration queued trips + fillups + clear replay cleanly once paused dispatcher runs
        val tmp1 = Files.createTempDirectory("lanea-ths-prehyd").toFile()
        val pendingJobs = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val manualDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                pendingJobs.add(block)
            }
        }
        val scope1 = CoroutineScope(SupervisorJob() + manualDispatcher)
        try {
            val store = TripHistoryStore(tmp1, asyncScope = scope1, ioDispatcher = manualDispatcher)
            // Pre-hydration mutations queued before hydrate runs
            val preId = store.recordCompletedTripReturningId(
                startedAtEpochMs = 1_700_000_000_000L,
                endedAtEpochMs = 1_700_000_600_000L,
                distanceKm = 12.4,
                durationSec = 600L,
                maxSpeedKmh = 78.0,
                endLabel = "Кемерово"
            )
            assertNotNull("Pre-hydration trip must allocate stable ID", preId)
            // Invalid short trip returns null even pre-hydration
            assertNull(store.recordCompletedTripReturningId(1_700_000_000_000L, 1_700_000_001_000L, 0.0, 1L, 0.0))
            assertTrue(store.addManualFillup(100_000.0, 40.0, 1_700_000_000_000L))
            assertTrue(store.clearManualFillups())
            assertTrue(store.addManualFillup(100_100.0, 35.0, 1_700_000_500_000L))
            // Drain hydration + replay
            while (pendingJobs.isNotEmpty()) pendingJobs.poll()?.run()
            assertEquals(1, store.history.value.trips.size)
            assertEquals(preId, store.history.value.trips.first().id)
            assertEquals(1, store.fillups.value.size)

            // Post-hydration no-op clears return false
            assertFalse(store.clearParkedPin())
            assertTrue(store.clearTripEntries())
            assertFalse(store.clearTripEntries())
            while (pendingJobs.isNotEmpty()) pendingJobs.poll()?.run()

            // Close rejects all further mutations
            store.close()
            assertNull(store.recordCompletedTripReturningId(1_700_001_000_000L, 1_700_001_600_000L, 5.0, 600L, 60.0))
            assertFalse(store.recordParkedPin(55.35, 86.08, 1_700_001_600_000L))
            assertFalse(store.addManualFillup(100_500.0, 30.0, 1_700_001_600_000L))
            assertFalse(store.clearManualFillups())
        } finally {
            scope1.cancel()
            tmp1.deleteRecursively()
        }

        // 2. Future schema read-only mode fires queued onPersistFailed callback AFTER releasing ioLock
        val tmp2 = Files.createTempDirectory("lanea-ths-future").toFile()
        val pendingJobs2 = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val manualDispatcher2 = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                pendingJobs2.add(block)
            }
        }
        val scope2 = CoroutineScope(SupervisorJob() + manualDispatcher2)
        try {
            File(tmp2, TripHistoryStore.HISTORY_FILENAME).writeText("""{"schemaVersion":999,"trips":[]}""")
            val store2 = TripHistoryStore(tmp2, asyncScope = scope2, ioDispatcher = manualDispatcher2)
            val failCbCount = AtomicInteger(0)
            assertTrue(store2.recordParkedPin(55.35, 86.08, 1_700_000_100_000L, onPersistFailed = { failCbCount.incrementAndGet() }))
            while (pendingJobs2.isNotEmpty()) pendingJobs2.poll()?.run()
            assertEquals("Future-schema read-only must invoke queued fail callback", 1, failCbCount.get())
            assertFalse("Post-hydration mutation on future schema must fail closed", store2.recordParkedPin(55.35, 86.08, 1_700_000_200_000L))
            store2.close()
        } finally {
            scope2.cancel()
            tmp2.deleteRecursively()
        }

        // 3. Sync fallback (asyncScope = null): record, remove, clear, and closed rejection
        val tmp3 = Files.createTempDirectory("lanea-ths-sync").toFile()
        try {
            val syncStore = TripHistoryStore(tmp3, asyncScope = null)
            val id = syncStore.recordCompletedTripReturningId(1_700_000_000_000L, 1_700_000_600_000L, 8.2, 600L, 65.0)
            assertNotNull(id)
            assertTrue(syncStore.recordParkedPin(55.3549, 86.0873, 1_700_000_600_000L))
            assertTrue(syncStore.clearParkedPin())
            assertFalse(syncStore.clearParkedPin())
            assertTrue(syncStore.removeTripEntry(id!!))
            assertFalse(syncStore.clearTripEntries())
            assertTrue(syncStore.addManualFillup(100_000.0, 42.0, 1_700_000_000_000L))
            assertTrue(syncStore.clearManualFillups())
            assertFalse(syncStore.clearManualFillups())
            syncStore.close()
            assertNull(syncStore.recordCompletedTripReturningId(1_700_001_000_000L, 1_700_001_600_000L, 8.2, 600L, 65.0))
            assertFalse(syncStore.addManualFillup(100_200.0, 30.0, 1_700_001_600_000L))
        } finally {
            tmp3.deleteRecursively()
        }
    }

    @Test
    fun ledgerTwoGisAndYandexNavBoundaryBranches() {
        // 1. TripHistoryLedger boundary & non-finite branches
        val existingMax = tools.hulauncher.automotive.TripHistoryEntry(
            id = Long.MAX_VALUE,
            startedAtEpochMs = 1_000L,
            endedAtEpochMs = 2_000L,
            distanceKm = Double.NaN,
            durationSec = Long.MAX_VALUE,
            avgSpeedKmh = Double.NaN,
            maxSpeedKmh = Double.NaN,
            avgFuelLPer100Km = Double.NaN,
            endLabel = "\u2003=SUM(A1)"
        )
        val existingOne = tools.hulauncher.automotive.TripHistoryEntry(
            id = 1L,
            startedAtEpochMs = 2_000L,
            endedAtEpochMs = 3_000L,
            distanceKm = -2.0,
            durationSec = 100L,
            avgSpeedKmh = 40.0,
            maxSpeedKmh = 60.0,
            avgFuelLPer100Km = 150.0,
            endLabel = "Ок"
        )
        val existingLowFuel = existingOne.copy(id = 2L, avgFuelLPer100Km = 0.5)
        val snap = tools.hulauncher.automotive.TripHistorySnapshot(trips = listOf(existingMax, existingOne, existingLowFuel))

        // preferredId=0 (invalid), preferredId=1 (collision), and maxId=Long.MAX_VALUE fallback scan -> allocates 3L
        val afterRec1 = tools.hulauncher.automotive.TripHistoryLedger.recordTrip(
            snapshot = snap,
            startedAtEpochMs = 0L,
            endedAtEpochMs = 0L,
            distanceKm = 5.0,
            durationSec = 300L,
            maxSpeedKmh = Double.NaN,
            avgFuelLPer100Km = Double.NaN,
            deduplicateByEndEpoch = true,
            preferredId = 0L
        )
        assertEquals(3L, afterRec1.trips.first().id)
        val afterRec2 = tools.hulauncher.automotive.TripHistoryLedger.recordTrip(
            snapshot = afterRec1,
            startedAtEpochMs = 10_000L,
            endedAtEpochMs = 11_000L,
            distanceKm = 5.0,
            durationSec = 300L,
            maxSpeedKmh = 50.0,
            avgFuelLPer100Km = 150.0,
            preferredId = 1L
        )
        assertEquals(4L, afterRec2.trips.first().id)

        val summary = tools.hulauncher.automotive.TripHistoryLedger.computePeriodSummary(
            trips = listOf(existingMax, existingOne, existingLowFuel),
            fallbackAvgFuelLPer100Km = 9.0
        )
        assertTrue(summary.totalDurationSec > 0L)

        val badFillups = listOf(
            tools.hulauncher.automotive.FuelFillupRecord(
                timestampEpochMs = Long.MAX_VALUE,
                odometerKm = Double.NaN,
                liters = Double.NaN,
                computedLPer100Km = Double.NaN
            ),
            tools.hulauncher.automotive.FuelFillupRecord(
                timestampEpochMs = 1_700_000_000_000L,
                odometerKm = 100_000.0,
                liters = 40.0,
                computedLPer100Km = 150.0
            )
        )
        val csv = tools.hulauncher.automotive.TripHistoryLedger.encodeTripsAndFillupsCsv(
            trips = listOf(existingMax.copy(endedAtEpochMs = Long.MAX_VALUE), existingOne),
            fillups = badFillups
        )
        assertTrue(csv.contains("TRIP,"))
        assertTrue(csv.contains("FILLUP,"))
        assertTrue(csv.contains("'"))
        val encoded = tools.hulauncher.automotive.TripHistoryLedger.encodeJson(snap)
        assertTrue(encoded.contains("\"trips\""))
        assertTrue(tools.hulauncher.automotive.TripHistoryLedger.decodeJson("""{"version":999,"trips":[]}""").trips.isEmpty())

        // 2. TwoGisAndDeepLinkParser host/redirect, empty lines, NBSP, directions bounds
        assertFalse(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost(null))
        assertTrue(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost("  2GIS.RU  "))
        assertFalse(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost("example.com"))
        val emptyLineProse = TwoGisAndDeepLinkParser.parseSharedLink(
            "\n  \nДом\nhttps://yandex.ru/maps/?ll=86.0873,55.3549\u00A0"
        )
        assertNotNull(emptyLineProse)
        assertEquals("Дом", emptyLineProse!!.target.label)
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("http://2gis.ru:443/kemerovo/geo/86.0873,55.3549"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/directions/points/"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/directions/points/86.0873,55.3549"))
        assertNull(
            TwoGisAndDeepLinkParser.parseSharedLink(
                "https://2gis.ru/kemerovo/directions/points/" + "86.08,55.35|".repeat(120)
            )
        )

        // 3. YandexNavParser prepositions (на/по/в/к), NBSP, equal text==title, invisible fillers, surrogate boundary
        val pSame = YandexNavParser.parse("ru.yandex.yandexmaps", "Поворот\u00A0300 м", "Поворот\u00A0300 м")
        assertTrue(pSame is NavParseResult.Maneuver)
        val pPreps1 = YandexNavParser.parse("ru.yandex.yandexmaps", "Через 200 м направо на ул. Ленина", "200 м")
        assertTrue(pPreps1 is NavParseResult.Maneuver)
        val pPreps2 = YandexNavParser.parse("ru.yandex.yandexmaps", "Через 200 м прямо по проспекту Ленина", "")
        assertTrue(pPreps2 is NavParseResult.Maneuver)
        val pPreps3 = YandexNavParser.parse("ru.yandex.yandexmaps", "Через 200 м в тоннель", "к вокзалу")
        assertTrue(pPreps3 is NavParseResult.Maneuver)
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "\u200B\uFEFF\u0301", "\u200B\uFEFF\u0301"))
        val surrogateLong = "200 м " + "А".repeat(113) + "\uD83D\uDE97"
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", surrogateLong, "200 м") is NavParseResult.Maneuver)
        assertNull(YandexLinkParser.parseSharedText("geo:"))
        assertNotNull(YandexLinkParser.parseSharedText("geo:55.3549,86.0873\u00A0текст"))

        // 4. DayNightController.parseCanLightSignal string/bool/int variants
        for (s in listOf("true", "on", "1", "night", "2")) {
            assertEquals(
                tools.hulauncher.domain.CanLightEvent.SetNight(true),
                tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = s)
            )
        }
        for (s in listOf("false", "off", "0", "day")) {
            assertEquals(
                tools.hulauncher.domain.CanLightEvent.SetNight(false),
                tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = s)
            )
        }
        assertEquals(
            tools.hulauncher.domain.CanLightEvent.SetNight(true),
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "on")
        )
        assertEquals(
            tools.hulauncher.domain.CanLightEvent.SetNight(true),
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "true")
        )
        assertEquals(
            tools.hulauncher.domain.CanLightEvent.SetNight(false),
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "off")
        )
        assertEquals(
            tools.hulauncher.domain.CanLightEvent.SetNight(false),
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "false")
        )
        assertEquals(
            tools.hulauncher.domain.CanLightEvent.ReleaseOverride,
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "bad")
        )
        assertEquals(
            tools.hulauncher.domain.CanLightEvent.ReleaseOverride,
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "-1")
        )

        // 5. MapFrustumCuller non-finite, huge-coord overflow, and bowtie edge-intersection branches
        val nanCorners = tools.hulauncher.ui.map.MapFrustumCuller.projectScreenCornersToMapPlane(
            Float.NaN, -1f, Float.NaN, Float.NaN, Float.NaN, Float.NaN, Float.NaN
        )
        assertEquals(8, nanCorners.size)
        val zeroCamCorners = tools.hulauncher.ui.map.MapFrustumCuller.projectScreenCornersToMapPlane(
            1280f, 720f, 640f, 360f, 44f, 0f, 0f
        )
        assertEquals(8, zeroCamCorners.size)
        // Huge finite quad causing product overflow -> !p.isFinite() / !r0.isFinite() fail-open true
        val hugeQuad = floatArrayOf(0f, 0f, Float.MAX_VALUE, 0f, Float.MAX_VALUE, Float.MAX_VALUE, 0f, Float.MAX_VALUE)
        assertTrue(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(0f, 0f, 256f, 256f, hugeQuad))
        // Bowtie quad where edge (1-2) intersects (3-0) (hits s1 branch in tileIntersectsNonConvexQuad)
        val bowtieS1 = floatArrayOf(0f, 0f, 0f, 200f, 200f, 0f, 200f, 200f)
        assertTrue(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(50f, 50f, 150f, 150f, bowtieS1))
        assertFalse(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(500f, 500f, 600f, 600f, bowtieS1))
        // Degenerate zero-edge non-convex quad (hits nx==0 && ny==0 in rectIntersectsTri)
        val degNonConvex = floatArrayOf(0f, 0f, 100f, 0f, 50f, 50f, 50f, 50f)
        assertTrue(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(10f, 10f, 60f, 60f, degNonConvex))
        // PreparedFrustumQuad with huge values & non-finite fallback
        val prep = tools.hulauncher.ui.map.PreparedFrustumQuad()
        assertFalse(prep.prepare(floatArrayOf(0f, Float.NaN, 1f, 1f, 2f, 2f, 3f, 3f)))
        assertTrue(prep.prepare(hugeQuad))
        assertTrue(prep.intersectsRect(0f, 0f, 256f, 256f))

        // 6. ObdDtcCatalog compact 29-bit CAN, KWP 0xC3 / 0xC0 4-byte, BUS INIT OK, CAN SF 7F 03 78
        val compact29 = ObdDtcCatalog.parseMode03Response("BUS INIT: OK\r18DAF1100443010115\r>")
        assertNotNull(compact29)
        assertEquals(listOf("P0115"), compact29!!.map { it.code })
        val kwpC3 = ObdDtcCatalog.parseMode03Response("C3 F1 10 43 01 15\r>")
        assertNotNull(kwpC3)
        assertEquals(listOf("P0115"), kwpC3!!.map { it.code })
        val kwpC0 = ObdDtcCatalog.parseMode03Response("C0 F1 10 03 43 01 15\r>")
        assertNotNull(kwpC0)
        assertEquals(listOf("P0115"), kwpC0!!.map { it.code })
        val canSfPending = ObdDtcCatalog.parseMode03Response("03 7F 03 78\r04 43 01 01 15\r>")
        assertNotNull(canSfPending)
        assertEquals(listOf("P0115"), canSfPending!!.map { it.code })
    }

    @Test
    fun telemetryHubAndDataNetSecurityBoundaryBranches() {
        // 1. DataNetSecurity boundary guards
        assertNull(DataNetSecurity.parseRetryAfterMs(null, 1_000L, 100L, 10_000L))
        for (badHost in listOf("[]", " ", "host%0")) {
            assertTrue(runCatching { DataNetSecurity.resolvePublicAddresses(badHost) }.isFailure)
        }
        for (badUrl in listOf(
            "https://example.com/\u0085",
            "https://example.com/\u2028",
            "https://example.com/\u2029",
            "https://example.com:8443/x",
            "https:///path",
            "https://[fe80::1%25eth0]/x",
            "http://example.com/x",
            "https://user@example.com/x"
        )) {
            assertTrue(
                "Expected IOException for $badUrl",
                runCatching { DataNetSecurity.openVerifiedHttpsConnection(badUrl, 500, 500, "UA", "*/*") }.isFailure
            )
        }

        // 2. TelemetryHub network/GPS/freshness/restore branches
        val hub = tools.hulauncher.service.TelemetryHub(initialLifetimeGpsKm = Double.NaN)
        assertEquals(0.0, hub.state.value.lifetimeGpsKm, 1e-6)
        // Network fix before dualTrip started
        assertTrue(hub.onLocationUpdate(55.35, 86.08, 0f, false, 0f, false, 15f, 10_000L, 1_700_000_010_000L, isGpsProvider = false))
        // Stale monotonic network fix rejected
        assertFalse(hub.onLocationUpdate(55.35, 86.08, 0f, false, 0f, false, 15f, 5_000L, 1_700_000_005_000L, isGpsProvider = false))
        // GPS fix with negative & NaN speed, then real speed + satellites
        assertTrue(hub.onLocationUpdate(55.351, 86.081, -5f, true, 90f, true, 5f, 12_000L, 1_700_000_012_000L, isGpsProvider = true))
        assertTrue(hub.onLocationUpdate(55.352, 86.082, Float.NaN, true, 90f, true, 5f, 13_000L, 1_700_000_013_000L, isGpsProvider = true))
        assertTrue(hub.onLocationUpdate(55.353, 86.083, 15f, true, 90f, true, 5f, 14_000L, 1_700_000_014_000L, isGpsProvider = true))
        hub.onGnssUpdate(10, 6)
        // Network fix after GPS precedence window expires (keeps hasFix=true while GPS is timed out)
        assertTrue(hub.onLocationUpdate(55.354, 86.084, 0f, false, 0f, false, 20f, 35_000L, 1_700_000_035_000L, isGpsProvider = false))
        hub.checkSignalFreshness(36_000L)
        // Full staleness clears hasFix + sats
        hub.onGnssUpdate(8, 4)
        hub.checkSignalFreshness(120_000L)
        assertFalse(hub.state.value.hasFix)
        // Partial restore branches: NaN km, restoreTripA only, restoreActiveTripLeg only
        val tripSnap = tools.hulauncher.domain.PersistedTripState(distanceKm = 4.2, elapsedMs = 300_000L, movingMs = 240_000L, maxSpeedKmh = 60.0)
        hub.syncLifetimeCounters(restoreGpsKm = Double.NaN, restoreTripA = tripSnap)
        hub.syncLifetimeCounters(restoreTripB = tripSnap)
        hub.syncLifetimeCounters(restoreActiveTripLeg = tools.hulauncher.domain.TripLegId.TRIP_B)
        assertEquals(tools.hulauncher.domain.TripLegId.TRIP_B, hub.state.value.activeTripLeg)

        // 3. SettingsBackupCodec edge branches
        assertEquals(tools.hulauncher.automotive.FuelCalibration(), SettingsBackupCodec.decodeFuelCalibrationJson(null))
        assertEquals(tools.hulauncher.automotive.FuelCalibration(), SettingsBackupCodec.decodeFuelCalibrationJson("{bad"))
        val oversizedLayout = "A".repeat(tools.hulauncher.domain.WidgetLayoutEngine.MAX_ENCODED_LEN + 10)
        val decoded = SettingsBackupCodec.decode(
            """{"schemaVersion":4,"widgetLayout":"$oversizedLayout","maintenance":{"odometerKm":"NaN"}}"""
        )
        assertNotNull(decoded)
    }

    @Test
    fun ciPortableDomainBranchCoverage_fmDirectoryElm327AndDeepLinks() {
        // 1. KemerovoFmDirectory L75: leading whitespace exceeding maxSkip (256)
        assertNotNull(tools.hulauncher.domain.KemerovoFmDirectory.sanitizeCustomLabel(" ".repeat(260) + "FM"))

        // 2. DayNightController L58 (solar diffDeg < 0) + L287/L305 signal parsing branches
        for (day in listOf(30, 120, 210, 310)) {
            assertNotNull(
                tools.hulauncher.domain.DayNightController.resolve(
                    overrideMode = tools.hulauncher.domain.ThemeOverrideMode.AUTO,
                    canHeadlightsOn = null,
                    latDeg = 37.7749,
                    lonDeg = -122.4194,
                    utcDayOfYear = day,
                    utcHours = 12.0,
                    localHourOfDay = 12
                )
            )
        }
        for (raw in listOf("true", "on", "false", "off", "1", "0", "2", "-1", "day", "night", "bad", "x".repeat(40), true, false, 1, 0, -1, 1.5, 2.0, Long.MAX_VALUE, Any())) {
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = raw)
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = raw)
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = raw)
        }

        // 3. TripHistoryLedger NaN/out-of-range/overflow branches in computePeriodSummary + encodeTripsAndFillupsCsv + recordTrip
        val nanTrip = tools.hulauncher.automotive.TripHistoryEntry(
            id = 1L,
            startedAtEpochMs = 1_000L,
            endedAtEpochMs = Long.MAX_VALUE,
            distanceKm = Double.NaN,
            durationSec = 100L,
            avgSpeedKmh = Double.NaN,
            maxSpeedKmh = Double.NaN,
            avgFuelLPer100Km = Double.NaN,
            endLabel = "NaN trip"
        )
        val lowFuelTrip = nanTrip.copy(id = 2L, distanceKm = -1.0, avgFuelLPer100Km = 0.5)
        val highFuelTrip = nanTrip.copy(id = 3L, distanceKm = 12.0, avgFuelLPer100Km = 150.0)
        val summary = tools.hulauncher.automotive.TripHistoryLedger.computePeriodSummary(
            listOf(nanTrip, lowFuelTrip, highFuelTrip),
            fallbackAvgFuelLPer100Km = 8.5
        )
        assertEquals(3, summary.tripCount)
        assertEquals(12.0, summary.totalDistanceKm, 1e-6)
        val nanFillup = tools.hulauncher.automotive.FuelFillupRecord(
            timestampEpochMs = Long.MAX_VALUE,
            odometerKm = Double.NaN,
            liters = Double.NaN,
            computedLPer100Km = Double.NaN
        )
        val lowFillup = nanFillup.copy(odometerKm = 10_000.0, liters = 30.0, computedLPer100Km = 0.5)
        val highFillup = nanFillup.copy(odometerKm = 10_300.0, liters = 30.0, computedLPer100Km = 150.0)
        val csv = tools.hulauncher.automotive.TripHistoryLedger.encodeTripsAndFillupsCsv(
            listOf(nanTrip, lowFuelTrip, highFuelTrip),
            listOf(nanFillup, lowFillup, highFillup)
        )
        assertTrue(csv.contains("TRIP,"))
        assertTrue(csv.contains("FILLUP,"))
        tools.hulauncher.automotive.TripHistoryLedger.recordTrip(
            snapshot = tools.hulauncher.automotive.TripHistorySnapshot(),
            startedAtEpochMs = 1_000L,
            endedAtEpochMs = 600_000L,
            distanceKm = 5.0,
            durationSec = 300L,
            maxSpeedKmh = 60.0,
            avgFuelLPer100Km = Double.NaN,
            endLabel = "Test"
        )
        tools.hulauncher.automotive.TripHistoryLedger.recordTrip(
            snapshot = tools.hulauncher.automotive.TripHistorySnapshot(),
            startedAtEpochMs = 1_000L,
            endedAtEpochMs = 600_000L,
            distanceKm = 5.0,
            durationSec = 300L,
            maxSpeedKmh = 60.0,
            avgFuelLPer100Km = 0.5,
            endLabel = "Test2"
        )

        // 4. ObdDtcCatalog KWP/29-bit/ISO-TP NRC & BUS INIT branches
        assertEquals(1, ObdDtcCatalog.parseMode03Response("BUS INIT: OK\r43 01 33")?.size)
        ObdDtcCatalog.parseMode03Response("18DAF110 06 43 01 01 33 00 00")
        ObdDtcCatalog.parseMode03Response("83 F1 10 43 01 33 C7")
        ObdDtcCatalog.parseMode03Response("80 F1 10 03 43 01 33 C7")
        ObdDtcCatalog.parseMode03Response("C0 F1 10 03 43 01 33 C7")
        ObdDtcCatalog.parseMode03Response("7E8 03 7F 03 78\r7E8 04 43 01 01 33")
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 03 7F 03 11"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 02 7F 03"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 01 41"))

        // 5. YandexNavParser whitespace/preposition/extraLines/invisible branches
        for (input in listOf(
            Triple("300 м\t\n", "на проспект Ленина", listOf("поверните налево")),
            Triple("500 м\u00A0", "по улице Советской", listOf("разворот")),
            Triple("200 м\r", "в сторону центра", listOf("\u200B")),
            Triple("400 м", "к вокзалу", emptyList()),
            Triple("400 м", "400 м", emptyList()),
            Triple("Поворот налево", "", listOf("через 150 м", "налево")),
            Triple("\u200B", "\u200B", listOf("300 м"))
        )) {
            YandexNavParser.parse(
                packageName = "ru.yandex.yandexmaps",
                title = input.first,
                text = input.second,
                subText = null,
                extraLines = input.third
            )
        }

        // 6. Portable branch headroom across DriveLockPolicy, RoutePayloadCodec, MediaPublishDedupeGate,
        //    TileMissGuard, PreferredAppCatalog, SubsystemHealthDiagnostics, TripHistoryLedger bounds,
        //    SettingsBackupCodec invalid UTF-8, and AtomicJsonFileStore bare/bak/symlink paths.
        assertTrue(
            tools.hulauncher.DriveLockPolicy.isCustomizerActionBlocked(
                tools.hulauncher.ui.screens.CustomizerAction.System(tools.hulauncher.ui.screens.SystemTabAction.OpenBluetoothSettings),
                driveLockActive = true
            )
        )
        assertNull(
            tools.hulauncher.automotive.RoutePayloadCodec.decodeRouteJson(
                json = """{"schemaVersion":1,"destLat":55.35}""",
                sanitizeLabel = { it.orEmpty() },
                optSaturatedInt = { _, _, d -> d },
                optSaturatedLong = { _, _, d -> d }
            )
        )
        assertFalse(tools.hulauncher.automotive.RoutePayloadCodec.isAllowedRedirectSource("https://user@ya.cc/m/abc"))

        val dedupeGate = tools.hulauncher.service.MediaPublishDedupeGate<String>()
        dedupeGate.onPublishResult("ctrlA", stateCode = 3, takeoverGen = 1, accepted = true, positionMs = 100L, positionUpdateTimeMs = 1_000L, playbackSpeed = 1f)
        assertFalse(dedupeGate.shouldSkip("ctrlA", stateCode = 2, takeoverGen = 1, positionMs = 100L, positionUpdateTimeMs = 1_000L, playbackSpeed = 1f))
        assertFalse(dedupeGate.shouldSkip("ctrlA", stateCode = 3, takeoverGen = 1, positionMs = 100L, positionUpdateTimeMs = 2_000L, playbackSpeed = 1f))
        assertTrue(dedupeGate.shouldSkip("ctrlA", stateCode = 3, takeoverGen = 1, positionMs = 100L, positionUpdateTimeMs = 1_000L, playbackSpeed = 1f))

        val missGuard = TileMissGuard(maxOfflineEntries = 2, maxCooldownEntries = 2)
        val ep = missGuard.currentReconnectEpoch()
        assertTrue(missGuard.recordCooldownIfCurrent(1L, untilMonoMs = 100L, reconnectEpochAtStart = ep, nowMonoMs = 50L))
        assertTrue(missGuard.recordCooldownIfCurrent(2L, untilMonoMs = 500L, reconnectEpochAtStart = ep, nowMonoMs = 50L))
        // Now at maxCooldownEntries=2: entry 1L expired (<= 200L) gets evicted; entry 2L stays
        assertTrue(missGuard.recordCooldownIfCurrent(3L, untilMonoMs = 600L, reconnectEpochAtStart = ep, nowMonoMs = 200L))
        // Now 2 entries both unexpired (> 250L) -> hits clear() overflow fallback
        assertTrue(missGuard.recordCooldownIfCurrent(4L, untilMonoMs = 700L, reconnectEpochAtStart = ep, nowMonoMs = 250L))

        assertEquals("App", tools.hulauncher.automotive.PreferredAppBindings.resolveDisplayLabelRu("com.example.App"))
        assertEquals("Test", tools.hulauncher.automotive.PreferredAppBindings.resolveDisplayLabelRu("com.example.test"))

        val redReport = tools.hulauncher.automotive.SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 28,
            deviceModel = "YT5760B",
            items = emptyList(),
            extraNotes = "A".repeat(495) + "55.354900,86.087300"
        )
        assertTrue(redReport.isNotEmpty())

        // TripHistoryLedger upper-bound coerceIn + duration saturation branches
        val hugeTrip = tools.hulauncher.automotive.TripHistoryEntry(
            id = Long.MAX_VALUE,
            startedAtEpochMs = 1_000L,
            endedAtEpochMs = 500_000L,
            distanceKm = 99_999.0,
            durationSec = 100_000L,
            avgSpeedKmh = 999.0,
            maxSpeedKmh = 999.0,
            avgFuelLPer100Km = 9.5,
            endLabel = "Huge"
        )
        val hugeFillup = tools.hulauncher.automotive.FuelFillupRecord(
            timestampEpochMs = 500_000L,
            odometerKm = 20_000_000.0,
            liters = 500.0,
            computedLPer100Km = 9.5
        )
        val hugeSummary = tools.hulauncher.automotive.TripHistoryLedger.computePeriodSummary(listOf(hugeTrip))
        assertEquals(50_000.0, hugeSummary.totalDistanceKm, 1e-6)
        val hugeCsv = tools.hulauncher.automotive.TripHistoryLedger.encodeTripsAndFillupsCsv(
            listOf(hugeTrip), listOf(hugeFillup), maxBytes = 128
        )
        assertTrue(hugeCsv.startsWith("type,"))
        // Trigger allocateNextTripId wrap-around scan (id == Long.MAX_VALUE and id == 1L already used)
        val wrapped = tools.hulauncher.automotive.TripHistoryLedger.recordTrip(
            snapshot = tools.hulauncher.automotive.TripHistorySnapshot(trips = listOf(hugeTrip, hugeTrip.copy(id = 1L))),
            startedAtEpochMs = 1_000L,
            endedAtEpochMs = 700_000L,
            distanceKm = 2.0,
            durationSec = 120L,
            maxSpeedKmh = 50.0,
            avgFuelLPer100Km = 8.0,
            endLabel = "Wrap"
        )
        assertEquals(2L, wrapped.trips.first().id)

        // DataNetSecurity.readBounded maxBytes<=0 + DataJsonSecurity optExactInt null / optSaturatedLong String
        assertNull(DataNetSecurity.readBounded(java.io.ByteArrayInputStream(byteArrayOf(1)), maxBytes = 0, maxDurationMs = 1000L))
        assertEquals(7, DataJsonSecurity.optExactInt(org.json.JSONObject(), "missing", 7))
        assertEquals(42L, DataJsonSecurity.optSaturatedLong(org.json.JSONObject().put("k", "42"), "k", 0L))
        assertEquals(0L, DataJsonSecurity.optSaturatedLong(org.json.JSONObject().put("k", ""), "k", 0L))
        assertEquals(0L, DataJsonSecurity.optSaturatedLong(org.json.JSONObject().put("k", "1".repeat(200)), "k", 0L))

        // RouteGeometryMath decodePolyline5 growing buffer (> initial capacity)
        val polyCoords = DoubleArray(200) { idx -> if (idx % 2 == 0) 55.35 + idx * 0.0001 else 86.08 + idx * 0.0001 }
        val encodedPoly = tools.hulauncher.automotive.RoutePayloadCodec.encodePolyline5(polyCoords)
        assertEquals(200, RouteGeometryMath.decodePolyline5(encodedPoly).size)

        // AtomicJsonFileStore bare paths + live+bak coexist + SettingsBackupCodec bad UTF-8 + POSIX symlinks
        assertFalse(AtomicJsonFileStore.hasUnsafeCandidatePath(File("bare_no_parent.json")))
        assertFalse(AtomicJsonFileStore.deleteFileAndBackupNoFollow(File("bare_no_parent.json")))
        val tmpIo = Files.createTempDirectory("lanea-portable-io").toFile()
        try {
            val badUtf8 = File(tmpIo, "bad_utf8.json").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte())) }
            assertNull(SettingsBackupCodec.readBounded(badUtf8))

            val live = File(tmpIo, "coexist.json").apply { writeText("""{"ok":1}""") }
            File(tmpIo, "coexist.json.bak").writeText("""{"ok":0}""")
            assertNotNull(AtomicJsonFileStore.readBoundedRegularBytes(live, 1024))

            // On POSIX/Linux CI (and Windows with Developer Mode), verify symlink fail-closed branches directly
            val realDir = File(tmpIo, "real_dir").apply { mkdirs() }
            val realFile = File(realDir, "real.json").apply { writeText("{}") }
            val symDir = File(tmpIo, "sym_dir")
            val symFile = File(realDir, "sym.json")
            val symBakTarget = File(realDir, "with_sym_bak.json").apply { writeText("{}") }
            val symBak = File(realDir, "with_sym_bak.json.bak")
            val symOk = runCatching {
                Files.createSymbolicLink(symDir.toPath(), realDir.toPath())
                Files.createSymbolicLink(symFile.toPath(), realFile.toPath())
                Files.createSymbolicLink(symBak.toPath(), realFile.toPath())
                true
            }.getOrDefault(false)
            if (symOk) {
                assertTrue(AtomicJsonFileStore.hasUnsafeCandidatePath(File(symDir, "nested/x.json")))
                assertTrue(AtomicJsonFileStore.hasUnsafeCandidatePath(File(symDir, "x.json")))
                assertTrue(AtomicJsonFileStore.hasUnsafeCandidatePath(symFile))
                assertFalse(AtomicJsonFileStore.existsOrRecoverable(File(symDir, "nested/x.json")))
                assertFalse(AtomicJsonFileStore.deleteFileAndBackupNoFollow(File(symDir, "x.json")))
                assertNull(AtomicJsonFileStore.prepareSafeWriteParent(File(symDir, "nested/x.json")))
                assertFalse(AtomicJsonFileStore.commitTempFileToTarget(symDir, realFile, File(symDir, "t.json")))
                assertFalse(AtomicJsonFileStore.commitTempFileToTarget(realDir, realFile, symFile))
                assertFalse(AtomicJsonFileStore.commitTempFileToTarget(realDir, realFile, symBakTarget))
                assertNull(AtomicJsonFileStore.readBoundedRegularBytes(File(symDir, "real.json"), 1024))
                DataFileSecurity.fsyncDirBestEffort(symDir)
                DataFileSecurity.reapStaleTempFiles(symDir, "cfg")
            }
        } finally {
            tmpIo.deleteRecursively()
        }
    }
}
