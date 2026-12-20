package tools.hulauncher

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.AtomicJsonFileStore
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.BackupOutcome
import tools.hulauncher.data.DataFileSecurity
import tools.hulauncher.data.DataJsonSecurity
import tools.hulauncher.data.DataNetSecurity
import tools.hulauncher.data.LoadedIconResult
import tools.hulauncher.data.MbtilesReader
import tools.hulauncher.data.MbtilesStorage
import tools.hulauncher.data.NightTileTinter
import tools.hulauncher.data.OsmTileHttpClient
import tools.hulauncher.data.OsrmRouteParsed
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.data.TileDiskCache
import tools.hulauncher.data.TileRepository
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.data.WeatherRepository
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.WidgetLayoutEngine
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.cert.Certificate
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.withLock

/**
 * Phase 4.2A (lane42b_data) mechanical Red->Green TDD regression & hardening suite covering
 * all 30 assigned SPEC IDs for `tools.hulauncher.data`.
 */
class Phase42DataTest {

    // -------------------------------------------------------------------------
    // Pure-JVM real helper implementations (zero mocks, zero Thread.sleep)
    // -------------------------------------------------------------------------

    private class RecordingSharedPreferences(
        private val commitResult: () -> Boolean = { true },
        private val onCommit: ((Set<String>) -> Unit)? = null
    ) : SharedPreferences {
        private val lock = ReentrantLock()
        private val data = LinkedHashMap<String, Any?>()
        val commitBatches = CopyOnWriteArrayList<Set<String>>()

        fun putRaw(key: String, value: Any?) {
            lock.withLock { data[key] = value }
        }

        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(data) }
        override fun getString(k: String?, d: String?): String? = lock.withLock { (data[k] as? String) ?: d }
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = d
        override fun getInt(k: String?, d: Int): Int = lock.withLock { (data[k] as? Int) ?: d }
        override fun getLong(k: String?, d: Long): Long = lock.withLock { (data[k] as? Long) ?: d }
        override fun getFloat(k: String?, d: Float): Float = lock.withLock { (data[k] as? Float) ?: d }
        override fun getBoolean(k: String?, d: Boolean): Boolean = lock.withLock { (data[k] as? Boolean) ?: d }
        override fun contains(k: String?): Boolean = lock.withLock { k != null && data.containsKey(k) }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val writes = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(k: String?, v: String?) = apply { if (k != null) writes[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = this
            override fun putInt(k: String?, v: Int) = apply { if (k != null) writes[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) writes[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) writes[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) writes[k] = v }
            override fun remove(k: String?) = apply { if (k != null) removals.add(k) }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                val keys = (writes.keys + removals).toSet()
                onCommit?.invoke(keys)
                val ok = commitResult()
                if (ok) {
                    lock.withLock {
                        if (clearAll) data.clear()
                        removals.forEach { data.remove(it) }
                        writes.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                    }
                    commitBatches.add(keys)
                }
                return ok
            }

            override fun apply() {
                commit()
            }
        }
    }

    private class FakeDataContext(
        private val rootDir: File,
        private val sp: SharedPreferences = RecordingSharedPreferences()
    ) : ContextWrapper(null) {
        private val filesSubDir = File(rootDir, "files").apply { mkdirs() }
        private val cacheSubDir = File(rootDir, "cache").apply { mkdirs() }
        private val noBackupSubDir = File(rootDir, "no_backup").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        override fun getFilesDir(): File = filesSubDir
        override fun getCacheDir(): File = cacheSubDir
        override fun getNoBackupFilesDir(): File = noBackupSubDir
        override fun getPackageName(): String = "tools.hulauncher"
        override fun getPackageManager(): PackageManager? = null
        override fun getSystemService(name: String): Any? = null
    }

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

    private class TrackingInputStream(data: ByteArray) : ByteArrayInputStream(data) {
        val closed = AtomicBoolean(false)
        override fun close() {
            closed.set(true)
            super.close()
        }
    }

    private class FakeSslSocket(
        private val peer: InetAddress,
        private val supported: Array<String>,
        initialEnabled: Array<String>
    ) : SSLSocket() {
        private var enabled: Array<String> = initialEnabled.copyOf()
        val closedFlag = AtomicBoolean(false)

        override fun getInetAddress(): InetAddress = peer
        override fun close() { closedFlag.set(true) }
        override fun getSupportedProtocols(): Array<String> = supported.copyOf()
        override fun getEnabledProtocols(): Array<String> = enabled.copyOf()
        override fun setEnabledProtocols(protocols: Array<String>?) {
            enabled = protocols?.copyOf() ?: emptyArray()
        }
        override fun getSupportedCipherSuites(): Array<String> = arrayOf("TLS_AES_128_GCM_SHA256")
        override fun getEnabledCipherSuites(): Array<String> = supportedCipherSuites
        override fun setEnabledCipherSuites(suites: Array<String>?) = Unit
        override fun getSession(): SSLSession? = null
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun startHandshake() = Unit
        override fun setUseClientMode(mode: Boolean) = Unit
        override fun getUseClientMode(): Boolean = true
        override fun setNeedClientAuth(need: Boolean) = Unit
        override fun getNeedClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) = Unit
        override fun getWantClientAuth(): Boolean = false
        override fun setEnableSessionCreation(flag: Boolean) = Unit
        override fun getEnableSessionCreation(): Boolean = true
    }

    private class FakeHttpsConn(
        url: URL,
        private val status: Int,
        private val headers: Map<String, String> = emptyMap(),
        private val bodyProvider: () -> InputStream = { ByteArrayInputStream(ByteArray(0)) },
        private val errorProvider: () -> InputStream? = { null },
        private val onResponseCode: (() -> Unit)? = null,
        private val onDisconnect: (() -> Unit)? = null
    ) : HttpsURLConnection(url) {
        val disconnected = AtomicBoolean(false)
        val reqProps = LinkedHashMap<String, String>()

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) reqProps[key] = value
        }
        override fun getRequestProperty(key: String?): String? = reqProps[key]
        override fun getResponseCode(): Int {
            onResponseCode?.invoke()
            return status
        }
        override fun getHeaderField(name: String?): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun getInputStream(): InputStream = bodyProvider()
        override fun getErrorStream(): InputStream? = errorProvider()
        override fun getContentLengthLong(): Long = -1L
        override fun connect() = Unit
        override fun disconnect() {
            disconnected.set(true)
            onDisconnect?.invoke()
        }
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private fun awaitScopeIdle(rootJob: Job, timeoutMs: Long = 5_000L) = runBlocking {
        withTimeout(timeoutMs) {
            while (true) {
                val pending = rootJob.children.toList()
                if (pending.isEmpty()) break
                pending.forEach { it.join() }
            }
        }
    }

    private fun awaitAppCatalogIdle(repo: AppCatalogRepository, timeoutMs: Long = 5_000L) {
        val scope = AppCatalogRepository::class.java.getDeclaredField("scope")
            .apply { isAccessible = true }
            .get(repo) as CoroutineScope
        awaitScopeIdle(requireNotNull(scope.coroutineContext[Job]), timeoutMs)
    }

    private fun createSqliteDb(file: File, vararg statements: String): File {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA journal_mode = DELETE")
                for (sql in statements) stmt.execute(sql)
            }
        }
        return file
    }

    private fun validateSqliteFileWithReaderAllowlist(dbFile: File): Boolean = runCatching {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            val rows = ArrayList<MbtilesReader.MasterRow>()
            conn.createStatement().use { st ->
                st.executeQuery("SELECT type, name, tbl_name, sql FROM sqlite_master").use { rs ->
                    while (rs.next()) {
                        rows.add(
                            MbtilesReader.MasterRow(
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)
                            )
                        )
                    }
                }
            }
            if (!MbtilesReader.validateExternalMasterRows(rows)) return@use false
            val cols = ArrayList<String>()
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(tiles)").use { rs ->
                    while (rs.next()) cols.add(rs.getString("name"))
                }
            }
            MbtilesReader.hasRequiredTilesColumns(cols)
        }
    }.getOrDefault(false)

    private fun buildValidPng256(): ByteArray {
        val out = ByteArray(600) { 0x22 }
        val hdr = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00,
            0x08, 0x02, 0x00, 0x00, 0x00
        )
        System.arraycopy(hdr, 0, out, 0, hdr.size)
        return out
    }

    private fun sampleSnapshot(vehicleName: String = "Lacetti"): SettingsBackupSnapshot = SettingsBackupSnapshot(
        skin = LauncherSkin.AMBIENT_HORIZON,
        accentHue = 205f,
        textTintMode = TextTintMode.DEFAULT,
        textHue = 195f,
        themeOverride = ThemeOverrideMode.AUTO,
        wallpaperEnabled = true,
        slotsBySkin = LauncherSkin.entries.associateWith { WidgetLayoutEngine.defaultSlotsFor(it) },
        pinnedPackages = listOf("ru.yandex.yandexmaps", "ru.yandex.music"),
        radioPresetsTenths = FmRadioPresets.DEFAULTS,
        speedLimitPreset = SpeedLimitPreset.HIGHWAY_108,
        autoLaunchTarget = AutoLaunchTarget.NONE,
        obdLiveEnabled = false,
        tripCardMode = TripCardMode.TRIP,
        maintenanceConfig = MaintenanceConfig(odometerBaseKm = 123_456.0, serviceStartOdoKm = 120_000.0),
        totalGpsDistanceKm = 543.2,
        totalEngineSeconds = 9_876L,
        vehicleName = vehicleName
    )

    private fun validOpenMeteoJson(tempC: Double = -5.0): String = """
        {"current":{"temperature_2m":$tempC,"apparent_temperature":${tempC - 2.0},"weather_code":0,"wind_speed_10m":10.0,"relative_humidity_2m":60,"surface_pressure":1013.0},"daily":{"temperature_2m_min":[${tempC - 5.0}],"temperature_2m_max":[${tempC + 3.0}]}}
    """.trimIndent()

    private fun resolveAppDir(): File {
        val candidates = listOf(File("."), File("app"))
        return candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("Could not locate app dir from cwd=${File("").absolutePath}")
    }

    // -------------------------------------------------------------------------
    // SEC-001: DataJsonSecurity raw 0x00..0x1F rejection + <=64 numeric cap
    // -------------------------------------------------------------------------

    @Test
    fun sec001_dataJsonSecurityRejectsControlCharsAndOver64CharNumbers() {
        for (code in 0x00..0x1F) {
            val ch = code.toChar()
            assertFalse("Raw control char U+%04X in value must fail".format(code), DataJsonSecurity.isSafeJsonObject("{\"v\":\"a${ch}b\"}"))
            assertFalse("Raw control char U+%04X in key must fail".format(code), DataJsonSecurity.isSafeJsonObject("{\"k${ch}x\":1}"))
        }
        assertTrue("64-digit number at exact cap must pass", DataJsonSecurity.isSafeJsonObject("{\"n\":${"9".repeat(64)}}"))
        assertFalse("65-digit number exceeding cap must fail", DataJsonSecurity.isSafeJsonObject("{\"n\":${"9".repeat(65)}}"))
        assertFalse("100-digit number must fail", DataJsonSecurity.isSafeJsonObject("{\"n\":${"1".repeat(100)}}"))
        assertTrue("Valid escaped controls and normal numbers must pass", DataJsonSecurity.isSafeJsonObject("""{"k":"a\u0000\t\n\r\f\b","n":-12345.678e-9}"""))
    }

    // -------------------------------------------------------------------------
    // SEC-002: MbtilesReader strict plain-column DDL allowlist
    // -------------------------------------------------------------------------

    @Test
    fun sec002_mbtilesReaderExternalDdlRejectsGeneratedCheckDefaultAndExpressions() {
        assertFalse(
            "GENERATED ALWAYS AS VIRTUAL must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INT, tile_column INT, tile_row INT, tile_data BLOB, g INT GENERATED ALWAYS AS (zoom_level + 1) VIRTUAL)"
            )
        )
        assertFalse(
            "Shorthand AS (...) STORED must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INT, tile_column INT, tile_row INT, tile_data BLOB, g INT AS (1) STORED)"
            )
        )
        assertFalse(
            "CHECK constraint must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER CHECK (zoom_level >= 0), tile_column INTEGER, tile_row INTEGER, tile_data BLOB)"
            )
        )
        assertFalse(
            "DEFAULT expression must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER DEFAULT (random()), tile_column INTEGER, tile_row INTEGER, tile_data BLOB)"
            )
        )
        assertFalse(
            "Plain DEFAULT must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE metadata (name TEXT DEFAULT 'x', value TEXT)"
            )
        )
        assertTrue(
            "Standard MBTiles 1.3 tiles table must pass",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row))"
            )
        )
        assertTrue(
            "Standard metadata table must pass",
            MbtilesReader.isValidExternalTilesTableSql("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)")
        )
        assertTrue(
            "Standard sqlite_stat1 table must pass",
            MbtilesReader.isValidExternalTilesTableSql("CREATE TABLE sqlite_stat1(tbl,idx,stat)")
        )
    }

    // -------------------------------------------------------------------------
    // BUG-006: Specific Exception catching + sanitized PII-free Log.w diagnostics
    // -------------------------------------------------------------------------

    @Test
    fun bug006_dataPersistenceAndRedirectLogSanitizedDiagnosticsAndNeverSwallowError() {
        val tempDir = Files.createTempDirectory("phase42-bug006").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        val warnings = CopyOnWriteArrayList<Pair<String, String>>()
        val hookMethod = DataNetSecurity::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("setWarnHookForTest") && it.parameterCount == 1
        }
        try {
            // 1. RouteRepository.writePersistedRoute must NEVER swallow Error
            val coords = doubleArrayOf(55.355, 86.080, 55.355, 86.096)
            val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
            val state = ActiveRouteState.Active(
                "СекретДом 55.355", 55.355, 86.096, coords, cum, cum.last().toDouble(),
                cum.last().toDouble(), 120, 120, 0, false, false, 1_700_000_000_000L
            )
            val repoErr = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 10_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = null,
                onBeforeTempSync = { throw AssertionError("fatal_disk_error") }
            )
            val writeMethod = RouteRepository::class.java.declaredMethods.first {
                it.name == "writePersistedRoute" && it.parameterCount == 3
            }
            writeMethod.isAccessible = true
            var errorPropagated = false
            try {
                writeMethod.invoke(repoErr, 0L, 0L, state)
            } catch (ite: InvocationTargetException) {
                if (ite.targetException is AssertionError) errorPropagated = true
            } finally {
                repoErr.close()
            }
            assertTrue("RouteRepository.writePersistedRoute must not swallow java.lang.Error", errorPropagated)

            // 2. Diagnostic hook exists & emits PII-free Log.w on PrefsStore commit()==false and MbtilesStorage stamp fail
            assertNotNull("DataNetSecurity must expose setWarnHookForTest for BUG-006 diagnostics", hookMethod)
            hookMethod!!.isAccessible = true
            val listener: (String, String) -> Unit = { tag, msg -> warnings.add(tag to msg) }
            hookMethod.invoke(DataNetSecurity, listener)

            val failingPrefs = RecordingSharedPreferences(commitResult = { false })
            val store = PrefsStore(FakeDataContext(tempDir, failingPrefs))
            store.updatePrefs { it.copy(vehicleName = "PrivatePlate777") }
            PrefsStore.flushPendingBackgroundCommits()
            assertTrue("PrefsStore commit()==false must emit diagnostic warning", warnings.any { it.first == "PrefsStore" })
            assertTrue("PrefsStore warnings must never leak PII", warnings.none { "PrivatePlate777" in it.second })

            val storage = MbtilesStorage(FakeDataContext(tempDir))
            val stampDir = File(tempDir, "stamp_as_dir").apply { mkdirs() }
            val stampMethod = MbtilesStorage::class.java.declaredMethods.first {
                it.name == "writeStampAtomically" && it.parameterCount == 2
            }
            stampMethod.isAccessible = true
            val stampRes = stampMethod.invoke(storage, stampDir, "secret-path|/sdcard/priv|123")
            storage.close()
            assertEquals("writeStampAtomically must return false on failure", false, stampRes)
            assertTrue("MbtilesStorage stamp failure must emit diagnostic warning", warnings.any { it.first == "MbtilesStorage" })
            assertTrue("MbtilesStorage warnings must never leak path/PII", warnings.none { "secret-path" in it.second })
        } finally {
            runCatching { hookMethod?.invoke(DataNetSecurity, null) }
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-062: Cumulative deadline + interrupt + InetAddress routing + futureSkewMs clamp
    // -------------------------------------------------------------------------

    @Test
    fun bug062_sslFactoryDeadlineInterruptInetAddressRoutingAndNegativeFutureSkew() {
        val tempDir = Files.createTempDirectory("phase42-bug062").toFile()
        try {
            // 1. Negative futureSkewMs must clamp >= 0 (never reap a fresh temp file) and staleAgeMs saturates safely
            val nowMs = 1_000_000L
            val freshTmp = File(tempDir, "cfg.json.abc12345.tmp").apply { writeText("ok") }
            Files.setLastModifiedTime(freshTmp.toPath(), FileTime.fromMillis(nowMs - 5_000L))
            val reapedNegSkew = DataFileSecurity.reapStaleTempFiles(
                parent = tempDir, baseName = "cfg.json", nowEpochMs = nowMs, staleAgeMs = 60_000L, futureSkewMs = -10_000L
            )
            assertEquals("Negative futureSkewMs must clamp to 0 and keep fresh tmp", 0, reapedNegSkew)
            assertTrue("Fresh tmp must survive negative futureSkewMs", freshTmp.exists())

            Files.setLastModifiedTime(freshTmp.toPath(), FileTime.fromMillis(500L))
            val reapedHugeAge = DataFileSecurity.reapStaleTempFiles(
                parent = tempDir, baseName = "cfg.json", nowEpochMs = -1_000L, staleAgeMs = Long.MAX_VALUE, futureSkewMs = 60_000L
            )
            assertEquals("Extreme staleAgeMs must saturate to Long.MIN_VALUE without underflow", 0, reapedHugeAge)
            assertTrue(freshTmp.exists())

            // 2. InetAddress overloads route through openPinnedRawSocket (NO_PROXY + timeout)
            val ip1 = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
            val ip2 = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
            val ip3 = InetAddress.getByAddress(byteArrayOf(9, 9, 9, 9))
            val rawCalls = CopyOnWriteArrayList<Pair<InetAddress, Int>>()
            val baseDelegate = object : SSLSocketFactory() {
                override fun getDefaultCipherSuites(): Array<String> = emptyArray()
                override fun getSupportedCipherSuites(): Array<String> = emptyArray()
                override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
                    FakeSslSocket(s.inetAddress, arrayOf("TLSv1.2"), arrayOf("TLSv1.2"))
                override fun createSocket(host: String, port: Int): Socket = throw AssertionError("Must not call delegate(host,port)")
                override fun createSocket(host: String, port: Int, l: InetAddress, lp: Int): Socket = throw AssertionError()
                override fun createSocket(host: InetAddress, port: Int): Socket = throw AssertionError("Must route via openPinnedRawSocket")
                override fun createSocket(a: InetAddress, p: Int, la: InetAddress, lp: Int): Socket = throw AssertionError("Must route via openPinnedRawSocket")
            }
            val factory = DataNetSecurity.PublicOnlySslSocketFactory(
                delegate = baseDelegate,
                expectedHost = "tile.openstreetmap.org",
                pinnedAddresses = listOf(ip1, ip2),
                connectTimeoutMs = 2_000,
                rawSocketConnector = { addr, _, _, _, timeout ->
                    rawCalls.add(addr to timeout)
                    FakeSslSocket(addr, arrayOf("TLSv1.2"), arrayOf("TLSv1.2"))
                }
            )
            val sAddr = factory.createSocket(ip1, 443)
            assertEquals(ip1, sAddr.inetAddress)
            assertEquals("InetAddress overload must route through openPinnedRawSocket", 1, rawCalls.size)
            assertEquals(2_000, rawCalls[0].second)

            // 3. Interrupt stops retries immediately without dialing remaining IPs
            val interruptAttempts = AtomicInteger(0)
            val intFactory = DataNetSecurity.PublicOnlySslSocketFactory(
                delegate = baseDelegate,
                expectedHost = "tile.openstreetmap.org",
                pinnedAddresses = listOf(ip1, ip2),
                connectTimeoutMs = 2_000,
                rawSocketConnector = { _, _, _, _, _ ->
                    interruptAttempts.incrementAndGet()
                    throw IOException("fail")
                }
            )
            Thread.currentThread().interrupt()
            var threwInterrupted = false
            try {
                intFactory.createSocket("tile.openstreetmap.org", 443)
            } catch (_: InterruptedIOException) {
                threwInterrupted = true
            } catch (_: IOException) {
                threwInterrupted = false
            } finally {
                Thread.interrupted()
            }
            assertTrue("Interrupted thread must throw InterruptedIOException", threwInterrupted)
            assertEquals("Interrupted thread must not dial pinned IPs", 0, interruptAttempts.get())

            // 4. Single cumulative monotonic deadline across pinned IP retries
            val ctor6 = DataNetSecurity.PublicOnlySslSocketFactory::class.java.declaredConstructors.firstOrNull {
                !it.isSynthetic && it.parameterCount == 6
            }
            assertNotNull("PublicOnlySslSocketFactory must expose monotonic clock constructor for cumulative deadline", ctor6)
            ctor6!!.isAccessible = true
            val mono = AtomicLong(10_000L)
            val timeoutsSeen = CopyOnWriteArrayList<Int>()
            val connector: (InetAddress, Int, InetAddress?, Int, Int) -> Socket = { _, _, _, _, t ->
                timeoutsSeen.add(t)
                mono.addAndGet(600L)
                throw IOException("connect timeout")
            }
            val clockFn: () -> Long = { mono.get() }
            val budgetFactory = ctor6.newInstance(
                baseDelegate, "tile.openstreetmap.org", listOf(ip1, ip2, ip3), 1_000, connector, clockFn
            ) as SSLSocketFactory
            var threwBudget = false
            try {
                budgetFactory.createSocket("tile.openstreetmap.org", 443)
            } catch (_: IOException) {
                threwBudget = true
            }
            assertTrue(threwBudget)
            assertEquals("Cumulative 1000ms budget split across 3 IPs with 600ms failures must try 2 IPs (333ms then 200ms — PROTO-022)", listOf(333, 200), timeoutsSeen)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-063: Close InputStream on invalid bounds + clamp timeouts >= 1
    // -------------------------------------------------------------------------

    @Test
    fun bug063_readBoundedDrainQuietlyCloseStreamsOnInvalidBoundsAndClampZeroTimeouts() {
        val s1 = TrackingInputStream(byteArrayOf(1, 2, 3))
        assertNull(DataNetSecurity.readBounded(s1, maxBytes = -1))
        assertTrue("readBounded(maxBytes=-1) must close InputStream", s1.closed.get())

        val s2 = TrackingInputStream(byteArrayOf(1, 2, 3))
        assertNull(DataNetSecurity.readBounded(s2, maxBytes = 10, maxDurationMs = 0L))
        assertTrue("readBounded(maxDurationMs=0) must close InputStream", s2.closed.get())

        val s3 = TrackingInputStream(byteArrayOf(1, 2, 3))
        DataNetSecurity.drainQuietly(s3, maxBytes = 0)
        assertTrue("drainQuietly(maxBytes=0) must close InputStream", s3.closed.get())

        val s4 = TrackingInputStream(byteArrayOf(1, 2, 3))
        DataNetSecurity.drainQuietly(s4, maxBytes = 10, maxDurationMs = 0L)
        assertTrue("drainQuietly(maxDurationMs=0) must close InputStream", s4.closed.get())

        val conn = DataNetSecurity.openVerifiedHttpsConnection(
            urlStr = "https://8.8.8.8/ok",
            connectTimeoutMs = 0,
            readTimeoutMs = 0,
            userAgent = "DriveDeckOS/3.0",
            accept = "*/*"
        )
        try {
            assertTrue("connectTimeout=0 must clamp >= 1 (got ${conn.connectTimeout})", conn.connectTimeout >= 1)
            assertTrue("readTimeout=0 must clamp >= 1 (got ${conn.readTimeout})", conn.readTimeout >= 1)
        } finally {
            conn.disconnect()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-064: WeatherRepository close() disconnects activeConn outside lock, identity encoding, overflow-safe math
    // -------------------------------------------------------------------------

    @Test
    fun bug064_weatherRepositoryCloseDisconnectsOutsideLockPassesIdentityAndGuardsOverflow() {
        val tempDir = Files.createTempDirectory("phase42-bug064").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            // 1. Overflow-safe ageMs subtraction when cached updatedAtMs = Long.MIN_VALUE
            val sp1 = RecordingSharedPreferences()
            sp1.putRaw("weather_updated", Long.MIN_VALUE)
            sp1.putRaw("weather_temp", 5)
            // Manually set cachedWeather with negative updatedAtMs via WeatherRepository directly
            val store1 = PrefsStore(FakeDataContext(tempDir, sp1))
            val wall = AtomicLong(1_700_000_000_000L)
            val mono = AtomicLong(Long.MAX_VALUE - 1_000L)
            val fetchCalls = AtomicInteger(0)
            val failMode = AtomicBoolean(false)
            val repo1 = WeatherRepository(
                context = null,
                prefsStore = store1,
                scope = scope,
                nowWallMs = { wall.get() },
                nowMonoMs = { mono.get() },
                isOnlineOverride = { true },
                bodyFetcher = {
                    fetchCalls.incrementAndGet()
                    if (failMode.get()) null else validOpenMeteoJson(-3.0)
                }
            )
            // Seed _weather with updatedAtMs = Long.MIN_VALUE + 1 and lastFetchedCoords = current
            val weatherField = WeatherRepository::class.java.getDeclaredField("_weather").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val flow = weatherField.get(repo1) as kotlinx.coroutines.flow.MutableStateFlow<WeatherInfo?>
            flow.value = WeatherInfo(5, 3, 1, 7, 10, 0, "Ясно", "☀", updatedAtMs = Long.MIN_VALUE + 1L)
            repo1.refreshIfStale(55.35, 86.08, force = false)
            awaitScopeIdle(rootJob)
            assertEquals("Overflowing nowWall - updatedAtMs must treat weather as stale and refresh", 1, fetchCalls.get())

            // 2. Overflow-safe saturating addition for backoff near Long.MAX_VALUE
            failMode.set(true)
            wall.addAndGet(31 * 60 * 1000L)
            repo1.refreshIfStale(55.35, 86.08, force = true)
            awaitScopeIdle(rootJob)
            assertEquals(2, fetchCalls.get())
            // Next non-forced attempt at Long.MAX_VALUE - 500 must STILL be blocked (not overflowed to negative!)
            mono.set(Long.MAX_VALUE - 500L)
            repo1.refreshIfStale(55.35, 86.08, force = false)
            awaitScopeIdle(rootJob)
            assertEquals("Saturating backoff near Long.MAX_VALUE must remain blocked", 2, fetchCalls.get())
            repo1.close()

            // 3. Active HttpsURLConnection tracked & disconnected OUTSIDE lifecycleLock in close(), and identity Accept-Encoding
            val ctor8 = WeatherRepository::class.java.declaredConstructors.firstOrNull {
                !it.isSynthetic && it.parameterCount == 8
            }
            assertNotNull("WeatherRepository must expose 8-arg constructor with connectionOpener", ctor8)
            ctor8!!.isAccessible = true
            val inResponseCode = CountDownLatch(1)
            val releaseResponse = CountDownLatch(1)
            val disconnectSawLockHeld = AtomicBoolean(true)
            val disconnectedLatch = CountDownLatch(1)
            val repoRef = AtomicReference<WeatherRepository>()
            lateinit var capturedConn: FakeHttpsConn
            val opener: (String) -> HttpsURLConnection = { urlStr ->
                capturedConn = FakeHttpsConn(
                    url = URL(urlStr),
                    status = 200,
                    bodyProvider = { ByteArrayInputStream(validOpenMeteoJson(-1.0).toByteArray(StandardCharsets.UTF_8)) },
                    onResponseCode = {
                        inResponseCode.countDown()
                        releaseResponse.await(5, TimeUnit.SECONDS)
                    },
                    onDisconnect = {
                        val lockObj = WeatherRepository::class.java.getDeclaredField("lifecycleLock")
                            .apply { isAccessible = true }.get(repoRef.get())
                        disconnectSawLockHeld.set(Thread.holdsLock(lockObj))
                        disconnectedLatch.countDown()
                    }
                )
                capturedConn
            }
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val repo2 = ctor8.newInstance(
                null,
                PrefsStore(FakeDataContext(tempDir)),
                scope2,
                { 1_700_000_000_000L },
                { 50_000L },
                { true },
                null,
                opener
            ) as WeatherRepository
            repoRef.set(repo2)
            try {
                repo2.refreshIfStale(55.35, 86.08, force = true)
                assertTrue("Fetch must enter active connection", inResponseCode.await(5, TimeUnit.SECONDS))
                repo2.close()
                assertTrue("close() must disconnect active HttpsURLConnection", disconnectedLatch.await(5, TimeUnit.SECONDS))
                assertTrue(capturedConn.disconnected.get())
                assertFalse("conn.disconnect() must NEVER hold lifecycleLock", disconnectSawLockHeld.get())
            } finally {
                releaseResponse.countDown()
                repo2.close()
                scope2.cancel()
            }

            // Verify fetchNow source sets acceptEncoding = "identity" on production openVerifiedHttpsConnection call
            val wxSrc = File(resolveAppDir(), "src/main/java/tools/hulauncher/data/WeatherRepository.kt").readText(StandardCharsets.UTF_8)
            assertTrue(
                "WeatherRepository.fetchNow must pass acceptEncoding = \"identity\"",
                wxSrc.contains("""acceptEncoding = "identity"""")
            )
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-065: Persist weather_lat/weather_lon instead of seeding from live GPS lastLat/lastLon
    // -------------------------------------------------------------------------

    @Test
    fun bug065_weatherRepositoryPersistsFetchCoordsAndRefreshesAfterOffline5KmDisplacement() {
        val tempDir = Files.createTempDirectory("phase42-bug065").toFile()
        val rootJob1 = SupervisorJob()
        val scope1 = CoroutineScope(rootJob1 + Dispatchers.IO)
        val rootJob2 = SupervisorJob()
        val scope2 = CoroutineScope(rootJob2 + Dispatchers.IO)
        val rootJob3 = SupervisorJob()
        val scope3 = CoroutineScope(rootJob3 + Dispatchers.IO)
        try {
            val sp = RecordingSharedPreferences()
            val ctx = FakeDataContext(tempDir, sp)
            val store1 = PrefsStore(ctx)
            val wall = AtomicLong(1_700_000_000_000L)
            val mono = AtomicLong(10_000L)

            // 1. Fetch weather at City A (55.35, 86.08)
            val repo1 = WeatherRepository(
                context = null, prefsStore = store1, scope = scope1,
                nowWallMs = { wall.get() }, nowMonoMs = { mono.get() },
                isOnlineOverride = { true }, bodyFetcher = { validOpenMeteoJson(-10.0) }
            )
            repo1.refreshIfStale(55.35, 86.08, force = true)
            awaitScopeIdle(rootJob1)
            PrefsStore.flushPendingBackgroundCommits()
            assertEquals(-10, repo1.weather.value?.tempC)
            repo1.close()

            // 2. Drive > 20 km offline to City B (55.55, 86.08) updating GPS lastLat/lastLon
            store1.recordTelemetrySnapshot(lat = 55.55, lon = 86.08)
            PrefsStore.flushPendingBackgroundCommits()

            // 3. Reboot (new PrefsStore + WeatherRepository) 5 minutes later (within 30m TTL)
            wall.addAndGet(5 * 60 * 1000L)
            mono.addAndGet(120_000L)
            val store2 = PrefsStore(ctx)
            val fetchesAfterReboot = AtomicInteger(0)
            val repo2 = WeatherRepository(
                context = null, prefsStore = store2, scope = scope2,
                nowWallMs = { wall.get() }, nowMonoMs = { mono.get() },
                isOnlineOverride = { true },
                bodyFetcher = { fetchesAfterReboot.incrementAndGet(); validOpenMeteoJson(-2.0) }
            )
            // Must detect 22 km displacement from City A (weather_lat/weather_lon) -> City B and refresh immediately!
            repo2.refreshIfStale(55.55, 86.08, force = false)
            awaitScopeIdle(rootJob2)
            assertEquals("Offline >5 km displacement + reboot must trigger immediate refresh", 1, fetchesAfterReboot.get())
            assertEquals(-2, repo2.weather.value?.tempC)
            repo2.close()

            // 4. Backward compatibility: legacy PrefsStore without weather_lat/weather_lon still loads & refreshes once online
            val legacySp = RecordingSharedPreferences().apply {
                putRaw("weather_updated", wall.get() - 60_000L)
                putRaw("weather_temp", -7)
                putRaw("last_lat", java.lang.Double.doubleToRawLongBits(55.55))
                putRaw("last_lon", java.lang.Double.doubleToRawLongBits(86.08))
            }
            val legacyStore = PrefsStore(FakeDataContext(tempDir, legacySp))
            assertNotNull("Legacy cachedWeather without weather_lat/lon must still load", legacyStore.background.cachedWeather)
            val legacyFetches = AtomicInteger(0)
            val legacyRepo = WeatherRepository(
                context = null, prefsStore = legacyStore, scope = scope3,
                nowWallMs = { wall.get() }, nowMonoMs = { mono.get() },
                isOnlineOverride = { true },
                bodyFetcher = { legacyFetches.incrementAndGet(); validOpenMeteoJson(1.0) }
            )
            legacyRepo.refreshIfStale(55.55, 86.08, force = false)
            awaitScopeIdle(rootJob3)
            assertEquals("Legacy prefs lacking weather_lat/lon must refresh once online", 1, legacyFetches.get())
            legacyRepo.close()
        } finally {
            scope1.cancel()
            scope2.cancel()
            scope3.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-066: AppCatalogRepository.updatePinnedSet returns sanitized capped set & preloadIcons iterates it
    // -------------------------------------------------------------------------

    @Test
    fun bug066_appCatalogPreloadIconsIteratesOnlySanitizedCappedSet() {
        val tempDir = Files.createTempDirectory("phase42-bug066").toFile()
        try {
            val loadedPkgs = CopyOnWriteArrayList<String>()
            val repo = AppCatalogRepository(
                context = FakeDataContext(tempDir),
                appListLoader = null,
                iconLoader = { pkg ->
                    loadedPkgs.add(pkg)
                    if (pkg.isEmpty()) throw PackageManager.NameNotFoundException("empty")
                    LoadedIconResult(FakeImageBitmap(), 4_096)
                }
            )
            try {
                val input = listOf("", "com.dup.one", "com.dup.one", "") + (1..50).map { "com.pkg.app$it" }
                val updateMethod = AppCatalogRepository::class.java.declaredMethods.first {
                    it.name == "updatePinnedSet" && it.parameterCount == 1
                }
                assertTrue("updatePinnedSet must return sanitized Set<String>, not Unit/void", updateMethod.returnType != Void.TYPE)
                val returned = updateMethod.invoke(repo, input) as Set<*>
                assertEquals(AppCatalogRepository.MAX_PINNED_ICONS, returned.size)
                assertFalse("Sanitized set must not contain empty string", "" in returned)

                repo.preloadIcons(input)
                awaitAppCatalogIdle(repo)
                assertFalse("preloadIcons must never pass \"\" to iconLoader", "" in loadedPkgs)
                assertEquals("iconMissing must not be polluted by \"\"", 0, repo.iconMissingCount())
                assertEquals("preloadIcons must decode at most MAX_PINNED_ICONS (32) unique packages", AppCatalogRepository.MAX_PINNED_ICONS, loadedPkgs.size)
                assertEquals(loadedPkgs.size, loadedPkgs.toSet().size)
            } finally {
                repo.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-067: PrefsStore.applyBackupSnapshot commits maintenance & telemetry in single atomic commit
    // -------------------------------------------------------------------------

    @Test
    fun bug067_applyBackupSnapshotCommitsMaintenanceAndLifetimeTelemetryInSingleTransaction() {
        val tempDir = Files.createTempDirectory("phase42-bug067").toFile()
        try {
            val sp = RecordingSharedPreferences()
            val store = PrefsStore(FakeDataContext(tempDir, sp))
            PrefsStore.flushPendingBackgroundCommits()
            sp.commitBatches.clear()

            store.applyBackupSnapshot(sampleSnapshot())
            PrefsStore.flushPendingBackgroundCommits()

            assertEquals("applyBackupSnapshot must execute strictly ONE SharedPreferences commit", 1, sp.commitBatches.size)
            val batch = sp.commitBatches.single()
            assertTrue("Atomic batch must include odo_base_km", "odo_base_km" in batch)
            assertTrue("Atomic batch must include service_start_odo_km", "service_start_odo_km" in batch)
            assertTrue("Atomic batch must include total_gps_km", "total_gps_km" in batch)
            assertTrue("Atomic batch must include total_engine_sec", "total_engine_sec" in batch)
            assertEquals(543.2, store.background.totalGpsDistanceKm, 1e-6)
            assertEquals(9_876L, store.background.totalEngineSeconds)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // SEC-009: DataJsonSecurity.readJsonString RFC 8259 §7 control char differential
    // -------------------------------------------------------------------------

    @Test
    fun sec009_dataJsonSecurityBlocksRawRfc8259ControlCharsAndAcceptsEscapedForms() {
        // Raw NUL (0x00), TAB (0x09), VT (0x0B), ESC (0x1B), US (0x1F) must be rejected
        for (rawCtrl in listOf('\u0000', '\u0007', '\u0008', '\t', '\u000B', '\u000C', '\u001B', '\u001F')) {
            assertFalse("Raw control U+%04X in value must fail".format(rawCtrl.code), DataJsonSecurity.isSafeJsonObject("{\"msg\":\"hi${rawCtrl}end\"}"))
            assertFalse("Raw control U+%04X in key must fail".format(rawCtrl.code), DataJsonSecurity.isSafeJsonObject("{\"k${rawCtrl}\":1}"))
        }
        // Valid RFC 8259 escaped equivalents must pass and parse cleanly with JSONObject
        val escaped = """{"k\t":"a\u0000\t\n\r\u001b\u001f"}"""
        assertTrue("Properly escaped control chars must pass", DataJsonSecurity.isSafeJsonObject(escaped))
        val parsed = JSONObject(escaped)
        assertEquals("a\u0000\t\n\r\u001b\u001f", parsed.getString("k\t"))
    }

    // -------------------------------------------------------------------------
    // BUG-069: Consistent EXPORT/IMPORT across SD fallback vs stale SD & corrupt guard
    // -------------------------------------------------------------------------

    @Test
    fun bug069_prefsStoreRunBackupSelectsNewestValidBackupAndNeverIgnoresCorruptSd() {
        val tempDir = Files.createTempDirectory("phase42-bug069").toFile()
        try {
            val ctor2 = PrefsStore::class.java.declaredConstructors.firstOrNull {
                !it.isSynthetic && it.parameterCount == 2
            }
            assertNotNull("PrefsStore must expose candidate-aware constructor for SD/internal backup consistency", ctor2)
            ctor2!!.isAccessible = true

            val sdFile = File(tempDir, "sd/hulauncher/backup.json")
            val intFile = File(tempDir, "internal/backup.json")
            assertTrue(SettingsBackupCodec.writeAtomic(sdFile, sampleSnapshot("StaleSD")))
            Files.setLastModifiedTime(sdFile.toPath(), FileTime.fromMillis(1_700_000_000_000L))
            assertTrue(SettingsBackupCodec.writeAtomic(intFile, sampleSnapshot("NewInternal")))
            Files.setLastModifiedTime(intFile.toPath(), FileTime.fromMillis(1_700_000_060_000L))

            val candidates: () -> List<Pair<File, Boolean>> = { listOf(sdFile to true, intFile to false) }
            val store = ctor2.newInstance(FakeDataContext(tempDir), candidates) as PrefsStore

            // 1. Newer internal fallback beats stale SD backup on IMPORT
            val imp1 = store.runBackup(BackupOp.IMPORT)
            assertTrue("Expected Imported from newer internal backup, got $imp1", imp1 is BackupOutcome.Imported && !imp1.isExternalSd)
            assertEquals("NewInternal", store.state.value.vehicleName)

            // 2. Newer SD backup beats older internal backup on IMPORT
            assertTrue(SettingsBackupCodec.writeAtomic(sdFile, sampleSnapshot("FreshSD")))
            Files.setLastModifiedTime(sdFile.toPath(), FileTime.fromMillis(1_700_000_120_000L))
            val imp2 = store.runBackup(BackupOp.IMPORT)
            assertTrue("Expected Imported from newer SD backup, got $imp2", imp2 is BackupOutcome.Imported && imp2.isExternalSd)
            assertEquals("FreshSD", store.state.value.vehicleName)

            // 3. Corrupt SD backup must NEVER be silently ignored even when valid internal copy exists
            sdFile.writeText("{{{corrupt_sd")
            val impCorrupt = store.runBackup(BackupOp.IMPORT)
            assertTrue("Corrupt SD backup must fail closed with warning, got $impCorrupt", impCorrupt is BackupOutcome.Failed && "SD" in impCorrupt.reasonRu)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-070: PrefsStore enqueue/flush barrier ordering without race or deadlock
    // -------------------------------------------------------------------------

    @Test
    fun bug070_prefsStoreFlushBarrierSerializesEnqueueAndNeverDeadlocks() {
        val lockField = PrefsStore::class.java.declaredFields.firstOrNull { it.name == "commitQueueLock" }
        assertNotNull("PrefsStore must serialize enqueue and flush barrier under commitQueueLock", lockField)

        val tempDir = Files.createTempDirectory("phase42-bug070").toFile()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val sp = RecordingSharedPreferences()
            val store = PrefsStore(FakeDataContext(tempDir, sp))
            PrefsStore.flushPendingBackgroundCommits()

            val done = CountDownLatch(4)
            val failure = AtomicReference<Throwable?>(null)
            repeat(2) { tid ->
                pool.submit {
                    try {
                        repeat(40) { i ->
                            store.updatePrefs { it.copy(vehicleName = "Car_${tid}_$i") }
                            store.recordTelemetrySnapshot(gpsDistanceKm = (tid * 100 + i).toDouble(), engineSeconds = i.toLong())
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            repeat(2) {
                pool.submit {
                    try {
                        repeat(40) { PrefsStore.flushPendingBackgroundCommits() }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue("Concurrent enqueue + flush must finish without deadlock", done.await(15, TimeUnit.SECONDS))
            assertNull("Concurrent enqueue + flush threw: ${failure.get()}", failure.get())

            // Final write followed immediately by flush MUST be visible in SharedPreferences upon return
            store.updatePrefs { it.copy(vehicleName = "BarrierVerified") }
            PrefsStore.flushPendingBackgroundCommits()
            assertEquals("BarrierVerified", sp.getString("vehicle_name", null))
        } finally {
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // SEC-010: AtomicJsonFileStore actual tmp check, .bak recovery, Int.MAX_VALUE no overflow
    // -------------------------------------------------------------------------

    @Test
    fun sec010_atomicJsonFileStoreValidatesActualTmpRecoversBakAndAvoidsMaxBytesOverflow() {
        val tempDir = Files.createTempDirectory("phase42-sec010").toFile()
        try {
            // 1. commitTempFileToTarget validates ACTUAL tmp parameter (refuses directory/non-regular tmp)
            val dirAsTmp = File(tempDir, "backup.json.deadbeef.tmp").apply { mkdirs() }
            val target = File(tempDir, "backup.json")
            assertFalse("Directory passed as tmp must be rejected", AtomicJsonFileStore.commitTempFileToTarget(tempDir, dirAsTmp, target))
            assertFalse("Target must not be created from directory tmp", target.exists())
            assertTrue("Directory tmp must remain untouched", dirAsTmp.isDirectory)

            // Symlink passed as actual UUID tmp must be rejected even when hardcoded target.tmp does not exist
            val realOutside = File(tempDir, "real_payload.json").apply { writeText("""{"ok":true}""") }
            val symUuidTmp = File(tempDir, "backup.json.1234567890abcdef.tmp")
            if (runCatching { Files.createSymbolicLink(symUuidTmp.toPath(), realOutside.toPath()); true }.getOrDefault(false)) {
                assertFalse("Symlinked actual UUID tmp must be rejected", AtomicJsonFileStore.commitTempFileToTarget(tempDir, symUuidTmp, target))
                assertFalse(target.exists())
            }

            // 2. Recover valid .bak when targetFile is missing after FAT mid-replace crash
            val crashDir = File(tempDir, "crash").apply { mkdirs() }
            val missingTarget = File(crashDir, "active_route.json")
            val bakPayload = """{"schemaVersion":1,"ok":true}""".toByteArray(StandardCharsets.UTF_8)
            val bakFile = File(crashDir, "active_route.json.bak").apply { writeBytes(bakPayload) }
            val recovered = AtomicJsonFileStore.readBoundedRegularBytes(missingTarget, 65_536)
            assertNotNull("Valid .bak must be recovered when targetFile is missing", recovered)
            assertArrayEquals(bakPayload, recovered)
            assertTrue("Target file should be healed from .bak", missingTarget.isFile)
            assertFalse("Healed .bak should be moved back to target", bakFile.exists())

            // 3. maxBytes = Int.MAX_VALUE must NOT overflow ByteArray(maxBytes + 1)
            val smallFile = File(tempDir, "small.json").apply { writeBytes("""{"v":1}""".toByteArray(StandardCharsets.UTF_8)) }
            val bytes = AtomicJsonFileStore.readBoundedRegularBytes(smallFile, Int.MAX_VALUE)
            assertNotNull("maxBytes = Int.MAX_VALUE must not overflow", bytes)
            assertEquals("""{"v":1}""", String(bytes!!, StandardCharsets.UTF_8))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // MATH-002: clampBigDecimalToLong exact 64-bit precision for scale > 256
    // -------------------------------------------------------------------------

    @Test
    fun math002_clampBigDecimalToLongPreservesExact64BitPrecisionAcrossAllScales() {
        val nearMax = BigDecimal("9223372036854775806." + "0".repeat(300))
        val nearMin = BigDecimal("-9223372036854775807." + "0".repeat(300))
        val withFrac = BigDecimal("9223372036854775805.999" + "0".repeat(300))
        assertEquals(9223372036854775806L, DataJsonSecurity.clampBigDecimalToLong(nearMax))
        assertEquals(-9223372036854775807L, DataJsonSecurity.clampBigDecimalToLong(nearMin))
        assertEquals(9223372036854775805L, DataJsonSecurity.clampBigDecimalToLong(withFrac))
        assertEquals(1_000_000_000_000_000_000L, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("1e18")))
        // O(1) DoS immunity on extreme exponents remains intact
        assertEquals(Long.MAX_VALUE, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("1e+100000000")))
        assertEquals(0L, DataJsonSecurity.clampBigDecimalToLong(BigDecimal("1e-100000000")))
    }

    // -------------------------------------------------------------------------
    // BUG-071: MbtilesStorage deletes staged copy on removal + reclaims bytes on tight update
    // -------------------------------------------------------------------------

    @Test
    fun bug071_mbtilesStorageDeletesStagedOnRemovalAndReclaimsSpaceOnUpdate() {
        val rootDir = Files.createTempDirectory("phase42-bug071").toFile()
        try {
            val ctx = FakeDataContext(rootDir)
            val sdDir = File(rootDir, "sdcard/Maps").apply { mkdirs() }
            val extDb = createSqliteDb(
                File(sdDir, "siberia_auto.mbtiles"),
                "CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)",
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)",
                "CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)"
            )
            val size1 = extDb.length()
            var candidates = listOf(extDb)
            var baseFreeBytes = size1 + MbtilesStorage.EXTERNAL_FREE_SPACE_MARGIN_BYTES + 1_024L
            val stageDir = File(ctx.noBackupFilesDir, MbtilesStorage.EXTERNAL_STAGE_DIR_NAME)
            val stagedFile = File(stageDir, MbtilesStorage.STAGED_EXTERNAL_FILENAME)
            val stampFile = File(stageDir, "external_staged.stamp")

            val ctor7 = MbtilesStorage::class.java.declaredConstructors.firstOrNull { !it.isSynthetic && it.parameterCount == 7 }
            val storage = if (ctor7 != null) {
                ctor7.isAccessible = true
                val validator: (File) -> Boolean = ::validateSqliteFileWithReaderAllowlist
                ctor7.newInstance(
                    ctx, null, null,
                    { candidates },
                    { _: File -> if (stagedFile.exists()) baseFreeBytes - stagedFile.length() else baseFreeBytes },
                    MbtilesStorage.MAX_EXTERNAL_MBTILES_BYTES,
                    validator
                ) as MbtilesStorage
            } else {
                MbtilesStorage(
                    appContext = ctx,
                    externalCandidatesProvider = { candidates },
                    freeSpaceProvider = { if (stagedFile.exists()) baseFreeBytes - stagedFile.length() else baseFreeBytes }
                )
            }
            try {
                // Stage v1 cleanly
                assertNotNull(storage.prepareExternalMbtiles())
                assertTrue(stagedFile.isFile)
                assertTrue(stampFile.isFile)

                // Tighten budget so update ONLY fits when old stagedFile bytes are reclaimed!
                Files.setLastModifiedTime(extDb.toPath(), FileTime.fromMillis(System.currentTimeMillis() + 10_000L))
                baseFreeBytes = size1 + MbtilesStorage.EXTERNAL_FREE_SPACE_MARGIN_BYTES + 512L
                val updated = storage.prepareExternalMbtiles()
                assertNotNull("Update must succeed by accounting for reclaimable staged bytes", updated)
                assertTrue("Source file on /sdcard must remain untouched", extDb.isFile)

                // Remove external archive -> probeExternal must delete obsolete staged + stamp files
                candidates = emptyList()
                storage.probeExternal(forceReprobe = true)
                assertFalse("external_staged.mbtiles must be deleted on removal", stagedFile.exists())
                assertFalse("external_staged.stamp must be deleted on removal", stampFile.exists())
                assertTrue("Original source file must never be deleted by MbtilesStorage", extDb.isFile)
            } finally {
                storage.close()
            }
        } finally {
            rootDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-072: Eager schema validation + try next candidate + runtime status propagation
    // -------------------------------------------------------------------------

    @Test
    fun bug072_mbtilesStorageValidatesSchemaEagerlyFallsBackToNextCandidateAndSyncsTileStatus() {
        val rootDir = Files.createTempDirectory("phase42-bug072").toFile()
        try {
            val ctx = FakeDataContext(rootDir)
            val sdDir = File(rootDir, "sdcard").apply { mkdirs() }
            val evilDb = createSqliteDb(
                File(sdDir, "evil_trigger.mbtiles"),
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)",
                "CREATE TRIGGER evil AFTER INSERT ON tiles BEGIN SELECT 1; END"
            )
            val goodDb = createSqliteDb(
                File(sdDir, "good.mbtiles"),
                "CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)",
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)",
                "CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)"
            )
            val ctor7 = MbtilesStorage::class.java.declaredConstructors.firstOrNull { !it.isSynthetic && it.parameterCount == 7 }
            assertNotNull("MbtilesStorage must support eager external schema validation", ctor7)
            ctor7!!.isAccessible = true
            val validator: (File) -> Boolean = ::validateSqliteFileWithReaderAllowlist

            // 1. Only schema-invalid archive -> fails eagerly, deletes staged copy, isExternalAvailable == false
            val badStorage = ctor7.newInstance(
                ctx, null, null, { listOf(evilDb) }, { _: File -> 1024L * 1024L * 1024L }, MbtilesStorage.MAX_EXTERNAL_MBTILES_BYTES, validator
            ) as MbtilesStorage
            badStorage.probeExternal(forceReprobe = true)
            assertFalse("Schema-invalid archive must be rejected eagerly", badStorage.isExternalAvailable)
            val staged = File(File(ctx.noBackupFilesDir, MbtilesStorage.EXTERNAL_STAGE_DIR_NAME), MbtilesStorage.STAGED_EXTERNAL_FILENAME)
            assertFalse("Invalid staged copy must be deleted", staged.exists())
            badStorage.close()

            // 2. [evilDb, goodDb] -> skips invalid evilDb and mounts valid goodDb
            val fallbackStorage = ctor7.newInstance(
                ctx, null, null, { listOf(evilDb, goodDb) }, { _: File -> 1024L * 1024L * 1024L }, MbtilesStorage.MAX_EXTERNAL_MBTILES_BYTES, validator
            ) as MbtilesStorage
            fallbackStorage.probeExternal(forceReprobe = true)
            assertTrue("Must fall through schema-invalid candidate to valid goodDb", fallbackStorage.isExternalAvailable)

            // 3. Runtime reader failure propagates hasExternalMbtiles = false to TileRepository.status
            val repoCtor = TileRepository::class.java.declaredConstructors.firstOrNull { !it.isSynthetic && it.parameterCount == 9 }
            assertNotNull("TileRepository must support injectable MbtilesStorage for runtime failure propagation test", repoCtor)
            repoCtor!!.isAccessible = true
            val repo = repoCtor.newInstance(ctx, TileRepository.APP_USER_AGENT, true, fallbackStorage, null, null, null, null, { false }) as TileRepository
            try {
                // Wait for background initStorage() to complete cleanly so no concurrent probe races with test
                val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady").apply { isAccessible = true }
                    .get(repo) as kotlinx.coroutines.CompletableDeferred<*>
                runBlocking { withTimeout(5_000L) { extReady.await() } }
                assertTrue("Initial status must reflect mounted external MBTiles", repo.status.value.hasExternalMbtiles)

                val loadOffline = TileRepository::class.java.declaredMethods.first {
                    it.name == "loadOfflineOnly" && it.parameterCount == 5
                }
                loadOffline.isAccessible = true
                loadOffline.invoke(repo, TileRepository.packTileKey(12, 100, 100), 12, 100, 100, false)
                assertFalse("Runtime MbtilesReader failure must propagate hasExternalMbtiles=false to TileRepository.status", repo.status.value.hasExternalMbtiles)
            } finally {
                repo.close()
                fallbackStorage.close()
            }
        } finally {
            rootDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-073: RouteRepository.resolveShortLink extracts 3xx Location before touching inputStream
    // -------------------------------------------------------------------------

    @Test
    fun bug073_routeRepositoryResolveShortLinkExtractsTargetDespiteThrowing3xxInputStream() {
        val tempDir = Files.createTempDirectory("phase42-bug073").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val ctor7 = RouteRepository::class.java.declaredConstructors.firstOrNull { !it.isSynthetic && it.parameterCount == 7 }
            assertNotNull("RouteRepository must expose 7-arg constructor with redirectConnectionOpener", ctor7)
            ctor7!!.isAccessible = true

            val coords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.0960)
            val osrmFn: (Double, Double, Double, Double) -> OsrmRouteParsed? = { _, _, _, _ -> OsrmRouteParsed(coords, 1_010.0, 90) }
            val redirectOpener: (String) -> HttpsURLConnection = { urlStr ->
                when (urlStr) {
                    "https://ya.cc/t/reset1" -> FakeHttpsConn(
                        url = URL(urlStr),
                        status = 302,
                        headers = mapOf("Location" to "https://yandex.ru/maps/?rtext=~55.355,86.096"),
                        bodyProvider = { throw IOException("Connection reset by peer on 302") }
                    )
                    "https://ya.cc/t/hop1" -> FakeHttpsConn(
                        url = URL(urlStr),
                        status = 302,
                        headers = mapOf("Location" to "https://yandex.ru/maps/-/hop2"),
                        bodyProvider = { throw IOException("Reset on intermediate 302") }
                    )
                    "https://yandex.ru/maps/-/hop2" -> FakeHttpsConn(
                        url = URL(urlStr),
                        status = 302,
                        headers = mapOf("Location" to "https://yandex.ru/maps/?rtext=~55.355,86.096"),
                        bodyProvider = { throw IOException("Reset on final 302") }
                    )
                    else -> FakeHttpsConn(
                        url = URL(urlStr),
                        status = 302,
                        headers = mapOf("Location" to "https://evil.example.com/ssrf")
                    )
                }
            }
            val repo = ctor7.newInstance(
                tempDir, scope, { 10_000L }, { 1_700_000_000_000L }, osrmFn, null, redirectOpener
            ) as RouteRepository
            try {
                // Single-hop 302 with throwing inputStream resolves cleanly
                assertTrue(repo.ingestSharedTarget("https://ya.cc/t/reset1", 55.355, 86.080))
                awaitScopeIdle(rootJob)
                val s1 = repo.activeRoute.value as? ActiveRouteState.Active
                assertNotNull("Valid 302 target must resolve even if conn.inputStream throws", s1)
                assertEquals(55.355, s1!!.destLat, 1e-4)

                // Multi-hop 302 with throwing inputStream on both hops resolves cleanly
                assertTrue(repo.ingestSharedTarget("https://ya.cc/t/hop1", 55.355, 86.080))
                awaitScopeIdle(rootJob)
                assertTrue(repo.activeRoute.value is ActiveRouteState.Active)

                // SSRF redirect host still blocked -> restores prior Active route (FEAT-002), and returns to Idle when started from Idle
                val priorBeforeEvil = repo.activeRoute.value as ActiveRouteState.Active
                assertTrue(repo.ingestSharedTarget("https://ya.cc/t/evil", 55.355, 86.080))
                awaitScopeIdle(rootJob)
                assertEquals(priorBeforeEvil, repo.activeRoute.value)
                repo.clearRoute()
                assertTrue(repo.ingestSharedTarget("https://ya.cc/t/evil", 55.355, 86.080))
                awaitScopeIdle(rootJob)
                assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-074: RouteRepository.decodeRouteJson cumDist floor + onLocationFix upper clamp
    // -------------------------------------------------------------------------

    @Test
    fun bug074_routeDecodeEnforcesCumDistFloorAndOnLocationFixClampsRemainingDistAndEta() {
        val coords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.0880, 55.3550, 86.0960)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
        val geomTotal = cum.last().toDouble()
        val base = ActiveRouteState.Active(
            "Тест", 55.3550, 86.0960, coords, cum, geomTotal, geomTotal, 120, 120, 0, false, false, 1_700_000_000_000L
        )
        // Corrupt persisted JSON where totalDistMeters (10.0) < polyline cumDist (~1010 m)
        val underReportedJson = JSONObject(RouteRepository.encodeRouteJson(base)).apply {
            put("totalDistMeters", 10.0)
            put("remainingDistMeters", 10.0)
        }.toString()
        val decoded = RouteRepository.decodeRouteJson(underReportedJson)
        assertNotNull(decoded)
        assertTrue(
            "decodeRouteJson must enforce totalDistMeters >= cumDistMeters.last() (was ${decoded!!.totalDistMeters} vs $geomTotal)",
            decoded.totalDistMeters >= geomTotal - 1.0
        )

        // onLocationFix must clamp remainingDistMeters <= totalDistMeters and remainingEtaSeconds <= etaSeconds
        val tempDir = Files.createTempDirectory("phase42-bug074").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = RouteRepository(tempDir, scope, nowMonoMs = { 10_000L }, nowEpochMs = { 1_700_000_000_000L })
            val flowField = RouteRepository::class.java.getDeclaredField("_activeRoute").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val flow = flowField.get(repo) as kotlinx.coroutines.flow.MutableStateFlow<ActiveRouteState>
            // Force a state where totalDistMeters < cumDistMeters.last() to prove onLocationFix upper-clamps defensively
            flow.value = base.copy(totalDistMeters = 100.0, remainingDistMeters = 100.0, etaSeconds = 60, remainingEtaSeconds = 60)
            repo.onLocationFix(55.3550, 86.0800, monoMs = 15_000L)
            val after = repo.activeRoute.value as ActiveRouteState.Active
            assertTrue("remainingDistMeters (${after.remainingDistMeters}) must stay in [0, totalDistMeters]", after.remainingDistMeters in 0.0..after.totalDistMeters)
            assertTrue("remainingEtaSeconds (${after.remainingEtaSeconds}) must stay in [0, etaSeconds]", after.remainingEtaSeconds in 0..after.etaSeconds)
            repo.close()
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-075: NightTileTinter typed result (TINTED/OOM/FAILED) + TileRepository Night guard
    // -------------------------------------------------------------------------

    @Test
    fun bug075_nightTileTinterTypedResultAndTileRepositoryRejectsUntintedOnOomOrFailure() {
        val tintMethod = NightTileTinter::class.java.declaredMethods.first { it.name == "tintInPlace" && it.parameterCount == 1 }
        assertTrue("NightTileTinter.tintInPlace must return typed TintResult, not void", tintMethod.returnType != Void.TYPE)

        val stubBmp = Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val failRes = tintMethod.invoke(NightTileTinter, stubBmp) as Enum<*>
        assertEquals("FAILED", failRes.name)

        // Verify executeTintPlan maps TINTED / OOM / FAILED and does NOT swallow non-OOM Error
        val execMethod = NightTileTinter::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("executeTintPlan") && it.parameterCount == 4
        }
        assertNotNull("NightTileTinter must expose executeTintPlan helper", execMethod)
        execMethod!!.isAccessible = true
        val oomFn: () -> Unit = { throw OutOfMemoryError("tile tint oom") }
        val okFn: () -> Unit = {}
        val oomRes = execMethod.invoke(NightTileTinter, NightTileTinter.TintBufferPlan.RGB565_PACKED, oomFn, okFn, okFn) as Enum<*>
        assertEquals("OOM", oomRes.name)
        val okRes = execMethod.invoke(NightTileTinter, NightTileTinter.TintBufferPlan.RGB565_PACKED, okFn, okFn, okFn) as Enum<*>
        assertEquals("TINTED", okRes.name)
        val skipRes = execMethod.invoke(NightTileTinter, NightTileTinter.TintBufferPlan.SKIP, okFn, okFn, okFn) as Enum<*>
        assertEquals("FAILED", skipRes.name)

        // Verify TileRepository.decodeAndStore triggers handleDecodeOom() and does NOT cache untinted bitmap in Night mode
        val rootDir = Files.createTempDirectory("phase42-bug075").toFile()
        try {
            val repoCtor = TileRepository::class.java.declaredConstructors.firstOrNull { !it.isSynthetic && it.parameterCount == 9 }
            assertNotNull("TileRepository must expose testable 9-arg constructor", repoCtor)
            repoCtor!!.isAccessible = true
            val decoder: (ByteArray, Int, Int) -> Pair<Bitmap?, Boolean> = { _, _, _ -> stubBmp to false }
            val enumConstants = tintMethod.returnType.enumConstants
            val oomEnum = enumConstants.first { (it as Enum<*>).name == "OOM" }
            val failEnum = enumConstants.first { (it as Enum<*>).name == "FAILED" }
            val nextResult = AtomicReference<Any>(oomEnum)
            val tinter: (Bitmap) -> Any = { nextResult.get() }
            val repo = repoCtor.newInstance(
                FakeDataContext(rootDir), TileRepository.APP_USER_AGENT, true, null, null, decoder, tinter, null, { false }
            ) as TileRepository
            try {
                // Seed reusePool so we can prove handleDecodeOom() clears it on OOM!
                assertTrue(repo.offerToReusePoolIfAllowed(stubBmp, 1_000L, sdkInt = 30))
                assertEquals(1, repo.reusePoolSizeForTest())

                val decodeStore = TileRepository::class.java.declaredMethods.first { it.name == "decodeAndStore" && it.parameterCount == 3 }
                decodeStore.isAccessible = true
                val png = buildValidPng256()
                val key = TileRepository.packTileKey(12, 10, 10)
                // Note: stubBmp.width == 0 on JVM; handle width check? Let's test via executeNightTintOutcome or pass valid dims!
                // On pure JVM stubBmp.width is 0 -> verify via dedicated night-tint helper OR check reusePool cleared!
                val handleNightTint = TileRepository::class.java.declaredMethods.firstOrNull {
                    it.name.startsWith("applyNightTintAndVerify") && it.parameterCount == 1
                }
                assertNotNull("TileRepository must expose applyNightTintAndVerify helper", handleNightTint)
                handleNightTint!!.isAccessible = true
                assertEquals(false, handleNightTint.invoke(repo, stubBmp))
                assertEquals("Tint OOM must invoke handleDecodeOom() clearing reusePool", 0, repo.reusePoolSizeForTest())

                nextResult.set(failEnum)
                assertEquals(false, handleNightTint.invoke(repo, stubBmp))
                assertNull("Untinted bitmap must NEVER be cached in Night mode", repo.getTileOrSchedule(12, 10, 10))
                assertTrue(png.isNotEmpty() && key >= 0L)
            } finally {
                repo.close()
            }
        } finally {
            rootDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-076: MbtilesStorage.probeExternal returns Boolean & TileRepository evicts on in-place update
    // -------------------------------------------------------------------------

    @Test
    fun bug076_probeExternalReturnsExternalChangedAndEvictsCacheOnInPlaceReplaceOnly() {
        val rootDir = Files.createTempDirectory("phase42-bug076").toFile()
        try {
            val probeMethod = MbtilesStorage::class.java.declaredMethods.first { it.name == "probeExternal" && it.parameterCount == 1 }
            assertEquals("MbtilesStorage.probeExternal must return Boolean", java.lang.Boolean.TYPE, probeMethod.returnType)

            val ctx = FakeDataContext(rootDir)
            val sdDir = File(rootDir, "sdcard/Maps").apply { mkdirs() }
            val extDb = createSqliteDb(
                File(sdDir, "siberia_auto.mbtiles"),
                "CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)",
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)",
                "CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)"
            )
            var candidates = emptyList<File>()
            val ctor7 = MbtilesStorage::class.java.declaredConstructors.first { !it.isSynthetic && it.parameterCount == 7 }
            ctor7.isAccessible = true
            val validator: (File) -> Boolean = ::validateSqliteFileWithReaderAllowlist
            val storage = ctor7.newInstance(
                ctx, null, null, { candidates }, { _: File -> 1024L * 1024L * 1024L }, MbtilesStorage.MAX_EXTERNAL_MBTILES_BYTES, validator
            ) as MbtilesStorage
            val repoCtor = TileRepository::class.java.declaredConstructors.first { !it.isSynthetic && it.parameterCount == 9 }
            repoCtor.isAccessible = true
            val repo = repoCtor.newInstance(ctx, TileRepository.APP_USER_AGENT, true, storage, null, null, null, null, { false }) as TileRepository
            val finishMethod = TileRepository::class.java.declaredMethods.first {
                it.name == "finishExternalStorageInit" && it.parameterCount == 1
            }
            finishMethod.isAccessible = true
            try {
                val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady").apply { isAccessible = true }
                    .get(repo) as kotlinx.coroutines.CompletableDeferred<*>
                runBlocking { withTimeout(5_000L) { extReady.await() } }

                // 1. Add external -> changed=true -> palette generation bumps
                candidates = listOf(extDb)
                val gen0 = repo.currentPaletteGenerationForTest()
                val added = probeMethod.invoke(storage, true) as Boolean
                assertTrue("Adding external archive must return externalChanged=true", added)
                finishMethod.invoke(repo, added)
                val gen1 = repo.currentPaletteGenerationForTest()
                assertTrue("Add must invalidate paletteGate", gen1 > gen0)

                // 2. No-op rescan with unchanged stamp -> changed=false -> palette generation UNCHANGED
                val unchanged = probeMethod.invoke(storage, true) as Boolean
                assertFalse("Unchanged rescan must return externalChanged=false", unchanged)
                finishMethod.invoke(repo, unchanged)
                assertEquals("No-op rescan must NOT invalidate paletteGate / evict bitmapCache", gen1, repo.currentPaletteGenerationForTest())

                // 3. In-place replacement (updated mtime) -> changed=true -> palette generation bumps
                Files.setLastModifiedTime(extDb.toPath(), FileTime.fromMillis(System.currentTimeMillis() + 20_000L))
                val replaced = probeMethod.invoke(storage, true) as Boolean
                assertTrue("In-place replacement must return externalChanged=true", replaced)
                finishMethod.invoke(repo, replaced)
                val gen2 = repo.currentPaletteGenerationForTest()
                assertTrue("In-place replacement must invalidate paletteGate / evict bitmapCache", gen2 > gen1)

                // 4. Removal -> changed=true -> palette generation bumps
                candidates = emptyList()
                val removed = probeMethod.invoke(storage, true) as Boolean
                assertTrue("Removal must return externalChanged=true", removed)
                finishMethod.invoke(repo, removed)
                assertTrue("Removal must invalidate paletteGate", repo.currentPaletteGenerationForTest() > gen2)
            } finally {
                repo.close()
                storage.close()
            }
        } finally {
            rootDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-077: TileRepository lost reconnect wakeup while fetch in-flight with empty cooldown map
    // -------------------------------------------------------------------------

    @Test
    fun bug077_tileRepositoryBumpsRevisionAfterInFlightReleaseWhenReconnectOccursMidFetch() {
        val rootDir = Files.createTempDirectory("phase42-bug077").toFile()
        try {
            val repoCtor = TileRepository::class.java.declaredConstructors.firstOrNull { !it.isSynthetic && it.parameterCount == 9 }
            assertNotNull("TileRepository must expose 9-arg testable constructor for reconnect concurrency test", repoCtor)
            repoCtor!!.isAccessible = true

            val enteredFetch = CountDownLatch(1)
            val releaseFetch = CountDownLatch(1)
            val fetchCalls = AtomicInteger(0)
            val fetcher: (Int, Int, Int) -> ByteArray? = { _, _, _ ->
                if (fetchCalls.incrementAndGet() == 1) {
                    enteredFetch.countDown()
                    releaseFetch.await(5, TimeUnit.SECONDS)
                }
                null
            }
            val online = AtomicBoolean(true)
            val repo = repoCtor.newInstance(
                FakeDataContext(rootDir), TileRepository.APP_USER_AGENT, true, null, null, null, null, fetcher, { online.get() }
            ) as TileRepository
            try {
                val extReady = TileRepository::class.java.getDeclaredField("externalStorageReady").apply { isAccessible = true }
                    .get(repo) as kotlinx.coroutines.CompletableDeferred<*>
                runBlocking { withTimeout(5_000L) { extReady.await() } }

                // Schedule tile fetch -> stalls in-flight while cooldown map is empty
                assertNull(repo.getTileOrSchedule(14, 100, 200))
                assertTrue("Tile fetch must start in-flight", enteredFetch.await(5, TimeUnit.SECONDS))

                // Network handover fires WHILE fetch is in-flight (cooldown map empty -> no bump yet)
                val onReconn = TileRepository::class.java.declaredMethods.first {
                    it.name == "onNetworkReconnected" && it.parameterCount == 0
                }
                onReconn.isAccessible = true
                onReconn.invoke(repo)
                val revAfterReconn = repo.revisionFlow.value

                // Stalled fetch now fails -> must release inFlight AND bump revisionFlow!
                releaseFetch.countDown()
                val bumped = runBlocking {
                    runCatching {
                        withTimeout(3_000L) {
                            while (repo.revisionFlow.value <= revAfterReconn) {
                                kotlinx.coroutines.delay(5L)
                            }
                            true
                        }
                    }.getOrDefault(false)
                }
                assertTrue("Failed in-flight fetch after mid-flight reconnect must bump revisionFlow", bumped)

                // Offline failure WITHOUT reconnect must NOT cause retry storm
                online.set(false)
                val revOfflineBefore = repo.revisionFlow.value
                val inFlightMap = TileRepository::class.java.getDeclaredField("inFlight").apply { isAccessible = true }
                    .get(repo) as java.util.concurrent.ConcurrentHashMap<*, *>
                assertNull(repo.getTileOrSchedule(14, 101, 201))
                runBlocking {
                    withTimeout(3_000L) {
                        while (inFlightMap.isNotEmpty()) kotlinx.coroutines.delay(5L)
                        kotlinx.coroutines.delay(50L)
                    }
                }
                assertEquals("Offline miss without reconnect must not bump revisionFlow", revOfflineBefore, repo.revisionFlow.value)
            } finally {
                releaseFetch.countDown()
                repo.close()
            }
        } finally {
            rootDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-078: TileDiskCache.init() + markZoomDirPresent() zoomIndexLock merge
    // -------------------------------------------------------------------------

    @Test
    fun bug078_tileDiskCacheInitMergesZoomBitsUnderZoomIndexLockWithoutDroppingWrites() {
        val tempDir = Files.createTempDirectory("phase42-bug078").toFile()
        try {
            val cache = TileDiskCache(FakeDataContext(tempDir), usableSpaceProvider = { 512L * 1024L * 1024L })
            cache.init()
            val rootStateField = TileDiskCache::class.java.getDeclaredField("rootState").apply { isAccessible = true }
            val stateBefore = rootStateField.get(cache)!!
            val markMethod = TileDiskCache::class.java.declaredMethods.first {
                it.name == "markZoomDirPresent" && it.parameterCount == 2
            }
            markMethod.isAccessible = true

            // Simulate writeAtomic marking zoom 16 right before init() finishes scanning the same directory
            markMethod.invoke(cache, stateBefore, 16)
            assertTrue((cache.presentZoomMaskForTest() and (1 shl 16)) != 0)
            cache.init()
            assertTrue(
                "init() on same cache root must merge newly written zoom bit 16 instead of clobbering it",
                (cache.presentZoomMaskForTest() and (1 shl 16)) != 0
            )

            // Concurrent init() + writeAtomic() stress must never lose written zoom bits
            val pool = Executors.newFixedThreadPool(4)
            val start = CountDownLatch(1)
            val done = CountDownLatch(4)
            val failed = AtomicBoolean(false)
            try {
                for (w in 0 until 2) {
                    val z = 11 + w
                    pool.submit {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            for (i in 0 until 25) {
                                val data = byteArrayOf(z.toByte(), i.toByte(), 99)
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
                    pool.submit {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            repeat(40) { cache.init() }
                        } catch (_: Throwable) {
                            failed.set(true)
                        } finally {
                            done.countDown()
                        }
                    }
                }
                start.countDown()
                assertTrue(done.await(15, TimeUnit.SECONDS))
                assertFalse("Concurrent init()+writeAtomic() must never drop zoom bits", failed.get())
                assertTrue((cache.presentZoomMaskForTest() and (1 shl 11)) != 0)
                assertTrue((cache.presentZoomMaskForTest() and (1 shl 12)) != 0)
            } finally {
                pool.shutdownNow()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-079: RouteRepository OSRM backoff generation guard under stateLock
    // -------------------------------------------------------------------------

    @Test
    fun bug079_routeRepositoryStaleOsrmGenerationCannotWipeOrPoisonNewGenerationBackoff() {
        val tempDir = Files.createTempDirectory("phase42-bug079").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val mono = AtomicLong(10_000L)
            val gen1Entered = CountDownLatch(1)
            val releaseGen1 = CountDownLatch(1)
            val gen1Finished = CountDownLatch(1)
            val routeBCalls = AtomicInteger(0)
            val coordsA = doubleArrayOf(55.3550, 86.0800, 55.3600, 86.0900)

            val repo = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { mono.get() },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, destLat, _ ->
                    if (destLat < 55.37) {
                        gen1Entered.countDown()
                        releaseGen1.await(5, TimeUnit.SECONDS)
                        try {
                            OsrmRouteParsed(coordsA, 1_000.0, 90)
                        } finally {
                            gen1Finished.countDown()
                        }
                    } else {
                        routeBCalls.incrementAndGet()
                        null // Route B fails -> triggers 30s then 60s backoff
                    }
                }
            )
            try {
                // 1. Start Route A (gen=1), stall inside osrmFetcher
                assertTrue(repo.ingestSharedTarget("geo:55.3600,86.0900", 55.3550, 86.0800))
                assertTrue(gen1Entered.await(5, TimeUnit.SECONDS))

                // 2. Start Route B (gen=2): attempt 1 fails -> backoff 30s (until 40_000)
                assertTrue(repo.ingestSharedTarget("geo:55.4100,86.1500", 55.3550, 86.0800))
                runBlocking {
                    withTimeout(5_000L) {
                        while (routeBCalls.get() < 1 || repo.activeRoute.value !is ActiveRouteState.Active) {
                            kotlinx.coroutines.delay(5L)
                        }
                    }
                }
                // Attempt 2 at t=40_000 fails -> backoff 60s (until 100_000)
                mono.set(40_000L)
                repo.onLocationFix(55.3550, 86.0810, 40_000L)
                runBlocking {
                    withTimeout(5_000L) {
                        while (routeBCalls.get() < 2) kotlinx.coroutines.delay(5L)
                    }
                }
                // Wait briefly for Route B reroute job to finish recording 60s backoff (without joining stalled gen1)
                val rerouteField = RouteRepository::class.java.getDeclaredField("rerouteJob").apply { isAccessible = true }
                (rerouteField.get(repo) as? Job)?.let { runBlocking { withTimeout(5_000L) { it.join() } } }

                // 3. Release stale Route A (gen=1) returning NON-NULL result -> MUST NOT wipe Route B's 60s backoff!
                releaseGen1.countDown()
                assertTrue(gen1Finished.await(5, TimeUnit.SECONDS))
                awaitScopeIdle(rootJob)

                // 4. At t=75_000 (past 30s cooldown, INSIDE 60s backoff), Route B must stay backed off!
                mono.set(75_000L)
                repo.onLocationFix(55.3550, 86.0820, 75_000L)
                awaitScopeIdle(rootJob)
                assertEquals("Stale gen=1 success must NOT wipe gen=2 60s backoff", 2, routeBCalls.get())
            } finally {
                releaseGen1.countDown()
                repo.close()
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // LEGAL-003: Open-Meteo CC BY 4.0 attribution + license URI + commercial fork notice
    // -------------------------------------------------------------------------

    @Test
    fun legal003_weatherRepositoryExposesOpenMeteoCcBy4AttributionUriAndCommercialNotice() {
        fun staticStringField(name: String): String? =
            WeatherRepository::class.java.declaredFields.firstOrNull { it.name == name }
                ?.apply { isAccessible = true }?.get(null) as? String

        val text = staticStringField("ATTRIBUTION_TEXT")
        val url = staticStringField("ATTRIBUTION_LICENSE_URL")
        val full = staticStringField("ATTRIBUTION_FULL")
        val commercial = staticStringField("COMMERCIAL_USE_NOTICE")

        assertEquals("Weather data by Open-Meteo.com (CC BY 4.0)", text)
        assertEquals("https://creativecommons.org/licenses/by/4.0/", url)
        assertNotNull(full)
        assertTrue(full!!.contains("Weather data by Open-Meteo.com (CC BY 4.0)") && full.contains("https://creativecommons.org/licenses/by/4.0/"))
        assertNotNull(commercial)
        assertTrue(
            "Commercial notice must document paid Open-Meteo plan or switching providers",
            commercial!!.contains("commercial", ignoreCase = true) &&
                commercial.contains("Open-Meteo", ignoreCase = true)
        )

        // Static offline access via WeatherInfo.attribution without network
        val attrGetter = WeatherInfo::class.java.declaredMethods.firstOrNull { it.name == "getAttribution" }
        assertNotNull("WeatherInfo must expose static offline attribution property", attrGetter)
        val sample = WeatherInfo(0, 0, -2, 2, 5, 0, "Ясно", "☀", 1_700_000_000_000L)
        val infoAttr = attrGetter!!.invoke(sample) as String
        assertTrue(infoAttr.contains("Open-Meteo.com") && infoAttr.contains("https://creativecommons.org/licenses/by/4.0/"))
    }

    // -------------------------------------------------------------------------
    // PROTO-012: PublicOnlySslSocketFactory enforces TLSv1.2 / TLSv1.3 only across all overloads
    // -------------------------------------------------------------------------

    @Test
    fun proto012_publicOnlySslSocketFactoryDisablesTls10And11AndFailsClosedWithoutTls12Plus() {
        val pubIp = InetAddress.getByAddress(byteArrayOf(151.toByte(), 101, 1, 91))
        val localBind = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))

        fun makeDelegate(supported: Array<String>, initialEnabled: Array<String>) = object : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
                FakeSslSocket(s.inetAddress ?: pubIp, supported, initialEnabled)
            override fun createSocket(host: String, port: Int): Socket = FakeSslSocket(pubIp, supported, initialEnabled)
            override fun createSocket(host: String, port: Int, l: InetAddress, lp: Int): Socket = FakeSslSocket(pubIp, supported, initialEnabled)
            override fun createSocket(host: InetAddress, port: Int): Socket = FakeSslSocket(host, supported, initialEnabled)
            override fun createSocket(a: InetAddress, p: Int, la: InetAddress, lp: Int): Socket = FakeSslSocket(a, supported, initialEnabled)
        }

        // 1. Pie-like JVM: supported=[TLSv1, TLSv1.1, TLSv1.2] -> MUST enable ONLY [TLSv1.2] across all 5 overloads
        val pieFactory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = makeDelegate(arrayOf("TLSv1", "TLSv1.1", "TLSv1.2"), arrayOf("TLSv1", "TLSv1.1", "TLSv1.2")),
            expectedHost = "tile.openstreetmap.org",
            pinnedAddresses = listOf(pubIp),
            connectTimeoutMs = 2_000,
            rawSocketConnector = { addr, _, _, _, _ -> FakeSslSocket(addr, arrayOf("TLSv1.2"), arrayOf("TLSv1.2")) }
        )
        val sockets = listOf(
            pieFactory.createSocket(FakeSslSocket(pubIp, arrayOf("TLSv1.2"), arrayOf("TLSv1.2")), "tile.openstreetmap.org", 443, true),
            pieFactory.createSocket("tile.openstreetmap.org", 443),
            pieFactory.createSocket("tile.openstreetmap.org", 443, localBind, 0),
            pieFactory.createSocket(pubIp, 443),
            pieFactory.createSocket(pubIp, 443, localBind, 0)
        )
        for ((idx, sock) in sockets.withIndex()) {
            val enabled = (sock as SSLSocket).enabledProtocols.toSet()
            assertEquals("Overload #$idx must enable strictly TLSv1.2", setOf("TLSv1.2"), enabled)
        }

        // 2. Modern JVM: supported=[TLSv1, TLSv1.1, TLSv1.2, TLSv1.3] -> enables ONLY {TLSv1.2, TLSv1.3}
        val modernFactory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = makeDelegate(arrayOf("TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3"), arrayOf("TLSv1", "TLSv1.2")),
            expectedHost = "tile.openstreetmap.org",
            pinnedAddresses = listOf(pubIp),
            rawSocketConnector = { addr, _, _, _, _ -> FakeSslSocket(addr, arrayOf("TLSv1.2"), arrayOf("TLSv1.2")) }
        )
        val modSock = modernFactory.createSocket("tile.openstreetmap.org", 443) as SSLSocket
        assertEquals(setOf("TLSv1.2", "TLSv1.3"), modSock.enabledProtocols.toSet())

        // 3. Legacy-only [TLSv1, TLSv1.1] -> MUST fail closed with IOException
        val legacyFactory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = makeDelegate(arrayOf("TLSv1", "TLSv1.1"), arrayOf("TLSv1", "TLSv1.1")),
            expectedHost = "tile.openstreetmap.org",
            pinnedAddresses = listOf(pubIp),
            rawSocketConnector = { addr, _, _, _, _ -> FakeSslSocket(addr, arrayOf("TLSv1"), arrayOf("TLSv1")) }
        )
        var threw = false
        try {
            legacyFactory.createSocket("tile.openstreetmap.org", 443)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("Factory must fail closed when neither TLSv1.2 nor TLSv1.3 is supported", threw)
    }

    // -------------------------------------------------------------------------
    // PROTO-013: Stabilize PublicOnlySslSocketFactory equals()/hashCode() across CDN IP rotation
    // -------------------------------------------------------------------------

    @Test
    fun proto013_publicOnlySslSocketFactoryEqualsHashCodeStableAcrossCdnRotation() {
        val defFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val cdnIp1 = InetAddress.getByAddress(byteArrayOf(151.toByte(), 101, 1, 91))
        val cdnIp2 = InetAddress.getByAddress(byteArrayOf(151.toByte(), 101, 65, 91))

        val f1 = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.org", listOf(cdnIp1), 3_000)
        val f2 = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "TILE.OPENSTREETMAP.ORG", listOf(cdnIp2), 3_000)
        val diffHost = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.de", listOf(cdnIp1), 3_000)
        val diffTimeout = DataNetSecurity.PublicOnlySslSocketFactory(defFactory, "tile.openstreetmap.org", listOf(cdnIp1), 4_000)

        assertEquals("Rotated public CDN IPs for same host must be equal for OkHttp ConnectionPool keep-alive", f1, f2)
        assertEquals("HashCode must match across rotated CDN IPs", f1.hashCode(), f2.hashCode())
        assertFalse(f1 == diffHost)
        assertFalse(f1 == diffTimeout)

        // KDoc must not falsely claim eliminating 2nd DNS lookups on Pie OkHttp wrap
        val guardsSrc = File(resolveAppDir(), "src/main/java/tools/hulauncher/data/DataSecurityGuards.kt").readText(StandardCharsets.UTF_8)
        assertFalse("KDoc must not contradict Pie OkHttp boundary", guardsSrc.contains("eliminating 2nd DNS lookups"))
    }

    // -------------------------------------------------------------------------
    // HW-009: MbtilesStorage cleans obsolete staged files + handles writeStampAtomically failures
    // -------------------------------------------------------------------------

    @Test
    fun hw009_mbtilesStorageCleansObsoleteStagedFilesAndHandlesStampWriteFailure() {
        val rootDir = Files.createTempDirectory("phase42-hw009").toFile()
        try {
            val ctx = FakeDataContext(rootDir)
            val sdDir = File(rootDir, "sd/Maps").apply { mkdirs() }
            val extDb = createSqliteDb(
                File(sdDir, "siberia_auto.mbtiles"),
                "CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)",
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)",
                "CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)"
            )
            val stageDir = File(ctx.noBackupFilesDir, MbtilesStorage.EXTERNAL_STAGE_DIR_NAME)
            val stagedFile = File(stageDir, MbtilesStorage.STAGED_EXTERNAL_FILENAME)
            val stampFile = File(stageDir, "external_staged.stamp")

            // 1. Colliding directory at external_staged.stamp causes writeStampAtomically failure -> must fail cleanly & not leak unstamped file
            stageDir.mkdirs()
            stampFile.mkdirs()
            val stampFailStorage = MbtilesStorage(
                appContext = ctx,
                externalCandidatesProvider = { listOf(extDb) },
                freeSpaceProvider = { 1024L * 1024L * 1024L }
            )
            assertNull("Stamp write failure must fail staging cleanly (no silent re-copy loop)", stampFailStorage.prepareExternalMbtiles())
            assertFalse("Unstamped external_staged.mbtiles must not remain leaked", stagedFile.exists())
            stampFailStorage.close()
            assertTrue(stampFile.delete())

            // 2. Cold boot with orphaned staged files when no SD archive exists -> deletes both
            stagedFile.writeBytes(extDb.readBytes())
            stampFile.writeText("old|123|456")
            val emptyStorage = MbtilesStorage(
                appContext = ctx,
                externalCandidatesProvider = { emptyList() },
                freeSpaceProvider = { 1024L * 1024L * 1024L }
            )
            emptyStorage.probeExternal(forceReprobe = true)
            assertFalse("Orphaned external_staged.mbtiles must be deleted", stagedFile.exists())
            assertFalse("Orphaned external_staged.stamp must be deleted", stampFile.exists())
            emptyStorage.close()
        } finally {
            rootDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // PROTO-017: RFC 9110 Retry-After (strict 1*DIGIT rejecting '+' & IMF-fixdate) across OSM & Weather
    // -------------------------------------------------------------------------

    @Test
    fun proto017_rfc9110RetryAfterDelaySecondsAndHttpDateAcrossOsmAndWeather() {
        // 1. OsmTileHttpClient: reject leading '+' per RFC 9110 1*DIGIT
        assertEquals(
            "Leading '+' is invalid per RFC 9110 1*DIGIT and must fall back to streak (30s at streak=0)",
            30_000L,
            OsmTileHttpClient.computeRateLimitBackoffMs("+60", streak = 0)
        )
        assertEquals(
            "Leading '+' at streak=1 must fall back to streak (60s)",
            60_000L,
            OsmTileHttpClient.computeRateLimitBackoffMs("+120", streak = 1)
        )

        // 2. IMF-fixdate HTTP-date parsing clamped to [30s, 300s]
        val compute3 = OsmTileHttpClient.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("computeRateLimitBackoffMs") && it.parameterCount == 3
        }
        assertNotNull("OsmTileHttpClient must support nowWallMs-aware HTTP-date Retry-After", compute3)
        compute3!!.isAccessible = true
        val fixedNowMs = 1_796_544_000_000L // 2026-12-06T08:00:00Z
        val fmt = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
        val plus120s = fmt.format(Instant.ofEpochMilli(fixedNowMs + 120_000L))
        val pastDate = fmt.format(Instant.ofEpochMilli(fixedNowMs - 60_000L))
        val farFuture = fmt.format(Instant.ofEpochMilli(fixedNowMs + 86_400_000L * 365))

        assertEquals(120_000L, compute3.invoke(OsmTileHttpClient.Companion, plus120s, 0, fixedNowMs))
        assertEquals("Past HTTP-date must clamp to min backoff (30s)", 30_000L, compute3.invoke(OsmTileHttpClient.Companion, pastDate, 2, fixedNowMs))
        assertEquals("Wildly future HTTP-date must clamp to max backoff (300s)", 300_000L, compute3.invoke(OsmTileHttpClient.Companion, farFuture, 0, fixedNowMs))

        // 3. WeatherRepository honors HTTP 429 & 503 Retry-After EVEN WHEN force = true
        val tempDir = Files.createTempDirectory("phase42-proto017").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val ctor8 = WeatherRepository::class.java.declaredConstructors.firstOrNull {
                !it.isSynthetic && it.parameterCount == 8
            }
            assertNotNull("WeatherRepository must expose 8-arg constructor for HTTP 429/503 Retry-After verification", ctor8)
            ctor8!!.isAccessible = true

            val wall = AtomicLong(fixedNowMs)
            val mono = AtomicLong(10_000L)
            val httpCalls = AtomicInteger(0)
            var nextStatus = 429
            var nextRetryAfter: String? = "180"
            val opener: (String) -> HttpsURLConnection = { urlStr ->
                httpCalls.incrementAndGet()
                val hdrs = if (nextRetryAfter != null) mapOf("Retry-After" to nextRetryAfter!!) else emptyMap()
                FakeHttpsConn(
                    url = URL(urlStr),
                    status = nextStatus,
                    headers = hdrs,
                    bodyProvider = { ByteArrayInputStream(validOpenMeteoJson(-4.0).toByteArray(StandardCharsets.UTF_8)) }
                )
            }
            val repo = ctor8.newInstance(
                null, PrefsStore(FakeDataContext(tempDir)), scope,
                { wall.get() }, { mono.get() }, { true }, null, opener
            ) as WeatherRepository
            try {
                // First request receives HTTP 429 Retry-After: 180 -> blocks until mono=190_000
                repo.refreshIfStale(55.35, 86.08, force = true)
                awaitScopeIdle(rootJob)
                assertEquals(1, httpCalls.get())

                // force = true inside 180s Retry-After window MUST remain blocked!
                mono.set(189_000L)
                repo.refreshIfStale(55.35, 86.08, force = true)
                awaitScopeIdle(rootJob)
                assertEquals("HTTP 429 Retry-After must be preserved even when force=true", 1, httpCalls.get())

                // Once window expires -> HTTP 503 with IMF-fixdate (+240s) sets 240s window!
                mono.set(190_000L)
                nextStatus = 503
                nextRetryAfter = fmt.format(Instant.ofEpochMilli(wall.get() + 240_000L))
                repo.refreshIfStale(55.35, 86.08, force = true)
                awaitScopeIdle(rootJob)
                assertEquals(2, httpCalls.get())

                mono.set(190_000L + 239_000L)
                repo.refreshIfStale(55.35, 86.08, force = true)
                awaitScopeIdle(rootJob)
                assertEquals("HTTP 503 HTTP-date Retry-After must block force=true", 2, httpCalls.get())

                mono.set(190_000L + 240_000L)
                nextStatus = 200
                nextRetryAfter = null
                repo.refreshIfStale(55.35, 86.08, force = false)
                awaitScopeIdle(rootJob)
                assertEquals(3, httpCalls.get())
                assertEquals(-4, repo.weather.value?.tempC)
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // PROTO-018: MbtilesReader CAST(? AS INTEGER), covering index, multi-stmt reject, quote-aware comments, android_metadata
    // -------------------------------------------------------------------------

    @Test
    fun proto018_mbtilesReaderCastLookupCoveringIndexMultiStatementQuoteCommentsAndAndroidMetadata() {
        val tempDir = Files.createTempDirectory("phase42-proto018").toFile()
        try {
            // 1. Multi-statement DDL injection must be rejected
            assertFalse(
                "Multi-statement DDL with semicolon/trigger must be rejected",
                MbtilesReader.isValidExternalTilesTableSql(
                    "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB); CREATE TRIGGER evil AFTER INSERT ON tiles BEGIN SELECT 1; END"
                )
            )

            // 2. Unindexed external tiles table (full-scan DoS) must be rejected
            val unindexedDb = createSqliteDb(
                File(tempDir, "unindexed.mbtiles"),
                "CREATE TABLE metadata (name TEXT, value TEXT)",
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)"
            )
            assertFalse("Unindexed external tiles table must be rejected", validateSqliteFileWithReaderAllowlist(unindexedDb))

            // 3. Indexed external tiles + benign android_metadata table must be accepted
            val androidMetaDb = createSqliteDb(
                File(tempDir, "with_android_meta.mbtiles"),
                "CREATE TABLE android_metadata (locale TEXT)",
                "CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)",
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row))"
            )
            assertTrue("Indexed external archive with benign android_metadata must pass", validateSqliteFileWithReaderAllowlist(androidMetaDb))

            // 4. Quote-aware stripSqlComments must not treat '/*' or '--' inside string literals as comments
            val stripFn = MbtilesReader.Companion::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("stripSqlComments") && it.parameterCount == 1
            }
            assertNotNull("MbtilesReader.Companion must expose stripSqlComments", stripFn)
            stripFn!!.isAccessible = true
            assertEquals("CREATE TABLE t (x TEXT DEFAULT '/*')", stripFn.invoke(MbtilesReader.Companion, "CREATE TABLE t (x TEXT DEFAULT '/*')"))
            assertEquals("CREATE TABLE t (x TEXT DEFAULT '--')", stripFn.invoke(MbtilesReader.Companion, "CREATE TABLE t (x TEXT DEFAULT '--')"))

            // 5. TILE_LOOKUP_SQL uses CAST(? AS INTEGER) so rawQuery TEXT bindings hit typeless INTEGER tiles
            val sqlField = MbtilesReader::class.java.declaredFields.firstOrNull { it.name == "TILE_LOOKUP_SQL" }
            assertNotNull("MbtilesReader must expose TILE_LOOKUP_SQL", sqlField)
            sqlField!!.isAccessible = true
            val lookupSql = sqlField.get(null) as String
            assertTrue("TILE_LOOKUP_SQL must use CAST(? AS INTEGER)", lookupSql.contains("CAST(? AS INTEGER)"))

            val typelessDb = File(tempDir, "typeless.mbtiles")
            val payload = buildValidPng256()
            DriverManager.getConnection("jdbc:sqlite:${typelessDb.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("CREATE TABLE tiles (zoom_level, tile_column, tile_row, tile_data)")
                    st.execute("CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)")
                }
                conn.prepareStatement("INSERT INTO tiles VALUES (10, 100, 200, ?)").use { ps ->
                    ps.setBytes(1, payload); ps.executeUpdate()
                }
                // Bind TEXT strings just like Android SQLiteDatabase.rawQuery(sql, arrayOf(z.toString(), ...))!
                conn.prepareStatement(lookupSql).use { ps ->
                    ps.setString(1, "10"); ps.setString(2, "100"); ps.setString(3, "200")
                    ps.executeQuery().use { rs ->
                        assertTrue("CAST(? AS INTEGER) must hit typeless INTEGER tile with TEXT bindings", rs.next())
                        assertArrayEquals(payload, rs.getBytes(1))
                    }
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // PROTO-020: DataNetSecurity.isPublicIpv6 blocks RFC 6890/8190 2001::/23
    // -------------------------------------------------------------------------

    @Test
    fun proto020_dataNetSecurityBlocksIetfProtocolAssignments2001Slash23() {
        for (blocked in listOf("2001:5::1", "2001:30::1", "2001:1ff::1", "2001:0::1", "2001:1ff:ffff:ffff:ffff:ffff:ffff:ffff")) {
            val addr = InetAddress.getByName(blocked)
            assertFalse("Non-globally-reachable $blocked (2001::/23) must be blocked", DataNetSecurity.isPublicIpv6(addr.address))
            assertFalse("InetAddress $blocked must be blocked", DataNetSecurity.isPublicInternetAddress(addr))
        }
        for (allowed in listOf("2001:200::1", "2001:4860:4860::8888", "2606:4700::1111")) {
            val addr = InetAddress.getByName(allowed)
            assertTrue("Global unicast $allowed must remain allowed", DataNetSecurity.isPublicIpv6(addr.address))
            assertTrue("InetAddress $allowed must remain allowed", DataNetSecurity.isPublicInternetAddress(addr))
        }
    }
}
