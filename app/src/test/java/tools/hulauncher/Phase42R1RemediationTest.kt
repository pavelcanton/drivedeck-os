package tools.hulauncher

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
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
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.BackupOutcome
import tools.hulauncher.data.BackgroundPrefsSnapshot
import tools.hulauncher.data.DataNetSecurity
import tools.hulauncher.data.DataTextSanitizer
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.MbtilesReader
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.DualTripComputer
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.service.ConflatedBrightnessDispatcher
import tools.hulauncher.service.NotifyEnableResult
import tools.hulauncher.service.ObdActorRuntime
import tools.hulauncher.service.ObdBleManager
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdGattCallbacks
import tools.hulauncher.service.ObdGattHandle
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.ui.screens.loadOpenSourceLicensesText
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.cert.Certificate
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.withLock
import kotlin.math.roundToLong

/**
 * Phase 4.2A-R1 mechanical Red->Green TDD remediation suite covering all Court R1 Kotlin/docs
 * blocking defects across domain, data, service, UI, and MainActivity.
 */
class Phase42R1RemediationTest {

    // -------------------------------------------------------------------------
    // Real JVM test doubles (zero mocks, zero Thread.sleep)
    // -------------------------------------------------------------------------

    private class R1SharedPreferences(
        private val onCommit: ((Set<String>) -> Unit)? = null
    ) : SharedPreferences {
        private val lock = ReentrantLock()
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(data) }
        override fun getString(k: String?, d: String?): String? = lock.withLock { (data[k] as? String) ?: d }
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = d
        override fun getInt(k: String?, d: Int): Int = lock.withLock { (data[k] as? Int) ?: d }
        override fun getLong(k: String?, d: Long): Long = lock.withLock { (data[k] as? Long) ?: d }
        override fun getFloat(k: String?, d: Float): Float = lock.withLock { (data[k] as? Float) ?: d }
        override fun getBoolean(k: String?, d: Boolean): Boolean = lock.withLock { (data[k] as? Boolean) ?: d }
        override fun contains(k: String?): Boolean = lock.withLock { data.containsKey(k) }
        override fun edit(): SharedPreferences.Editor = Ed()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class Ed : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(k: String?, v: String?) = apply { if (k != null) { updates[k] = v; removals.remove(k) } }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = this
            override fun putInt(k: String?, v: Int) = apply { if (k != null) { updates[k] = v; removals.remove(k) } }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) { updates[k] = v; removals.remove(k) } }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) { updates[k] = v; removals.remove(k) } }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) { updates[k] = v; removals.remove(k) } }
            override fun remove(k: String?) = apply { if (k != null) { removals.add(k); updates.remove(k) } }
            override fun clear() = apply { clearAll = true; updates.clear(); removals.clear() }
            override fun commit(): Boolean {
                val touched = LinkedHashSet<String>()
                touched.addAll(updates.keys)
                touched.addAll(removals)
                onCommit?.invoke(touched)
                lock.withLock {
                    if (clearAll) data.clear()
                    for (r in removals) data.remove(r)
                    for ((k, v) in updates) {
                        if (v == null) data.remove(k) else data[k] = v
                    }
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    private class R1Context(
        private val rootDir: File,
        private val sp: SharedPreferences = R1SharedPreferences()
    ) : ContextWrapper(null) {
        private val files = File(rootDir, "files").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
    }

    private class FakeOsrmHttpsConn(
        urlStr: String,
        private val status: Int,
        private val bodyBytes: ByteArray = ByteArray(0),
        private val contentLengthOverride: Long = bodyBytes.size.toLong()
    ) : HttpsURLConnection(URL(urlStr)) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = status
        override fun getContentLengthLong(): Long = contentLengthOverride
        override fun getInputStream(): InputStream = ByteArrayInputStream(bodyBytes)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(bodyBytes)
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private class ScriptedObdRuntime : ObdActorRuntime {
        var nextConnect: ((ObdGattCallbacks) -> Pair<ObdGattHandle, String>?)? = null
        val delayedTasks = ArrayDeque<Pair<Long, () -> Unit>>()
        val warnings = CopyOnWriteArrayList<String>()
        var btListener: ((Boolean) -> Unit)? = null

        override fun setBluetoothStateListener(listener: ((Boolean) -> Unit)?) {
            btListener = listener
        }

        override fun postControl(block: () -> Unit) = block()
        override fun postIfStarted(block: () -> Unit) = block()
        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
            delayedTasks.addLast(delayMs to block)
        }

        override fun cancelPendingWork() {
            delayedTasks.clear()
        }

        override fun shutdown(onWorkerCleanup: () -> Unit) {
            delayedTasks.clear()
            onWorkerCleanup()
        }

        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? =
            nextConnect?.invoke(callbacks)

        override fun logWarn(message: String) {
            warnings.add(message)
        }

        fun runNextDelayed(): Boolean {
            val next = delayedTasks.removeFirstOrNull() ?: return false
            next.second()
            return true
        }
    }

    private class FakeObdGattHandle(
        private val resolveUartOk: Boolean = true,
        private val notifyResult: NotifyEnableResult = NotifyEnableResult.NO_CCCD
    ) : ObdGattHandle {
        val written = CopyOnWriteArrayList<String>()
        override fun discoverServices(): Boolean = true
        override fun resolveUart(): Boolean = resolveUartOk
        override fun enableNotifications(): NotifyEnableResult = notifyResult
        override fun writeCommand(bytes: ByteArray): Boolean {
            written.add(String(bytes, Charsets.US_ASCII))
            return true
        }

        override fun close() {}
    }

    private fun findRepoRoot(): File {
        var dir: File? = File(".").canonicalFile
        while (dir != null) {
            if (File(dir, "app/src/main/java/tools/hulauncher/LacettiApp.kt").isFile) return dir
            dir = dir.parentFile
        }
        error("Could not locate repository root from ${File(".").canonicalPath}")
    }

    private fun encodePolyline5Test(coordsLatLon: DoubleArray): String {
        val sb = StringBuilder(coordsLatLon.size * 4)
        var prevLat = 0L
        var prevLon = 0L
        fun appendSigned(delta: Long) {
            var v = if (delta < 0L) (delta shl 1).inv() else (delta shl 1)
            while (v >= 0x20L) {
                sb.append((((0x20L or (v and 0x1FL)) + 63L).toInt()).toChar())
                v = v ushr 5
            }
            sb.append(((v + 63L).toInt()).toChar())
        }
        for (i in 0 until coordsLatLon.size / 2) {
            val latE5 = (coordsLatLon[i * 2] * 1e5).roundToLong()
            val lonE5 = (coordsLatLon[i * 2 + 1] * 1e5).roundToLong()
            appendSigned(latE5 - prevLat)
            appendSigned(lonE5 - prevLon)
            prevLat = latE5
            prevLon = lonE5
        }
        return sb.toString()
    }

    private fun sampleSnapshot(vehicleName: String): SettingsBackupSnapshot = SettingsBackupSnapshot(
        skin = LauncherSkin.AMBIENT_HORIZON,
        accentHue = 205f,
        textTintMode = TextTintMode.DEFAULT,
        textHue = 195f,
        themeOverride = ThemeOverrideMode.AUTO,
        wallpaperEnabled = true,
        slotsBySkin = LauncherSkin.entries.associateWith { WidgetLayoutEngine.defaultSlotsFor(it) },
        pinnedPackages = LauncherPrefs.DEFAULT_PINNED_PACKAGES,
        radioPresetsTenths = FmRadioPresets.DEFAULTS,
        speedLimitPreset = SpeedLimitPreset.HIGHWAY_108,
        autoLaunchTarget = AutoLaunchTarget.NONE,
        obdLiveEnabled = false,
        tripCardMode = TripCardMode.TRIP,
        maintenanceConfig = MaintenanceConfig(),
        totalGpsDistanceKm = 12.5,
        totalEngineSeconds = 360L,
        vehicleName = vehicleName
    )

    private fun awaitScopeIdle(rootJob: Job) = runBlocking {
        withTimeout(10_000L) {
            while (true) {
                val kids = rootJob.children.toList()
                if (kids.isEmpty()) break
                kids.forEach { it.join() }
            }
        }
    }

    private fun readSqliteMasterRows(dbFile: File): List<MbtilesReader.MasterRow> {
        val rows = ArrayList<MbtilesReader.MasterRow>()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT type, name, tbl_name, sql FROM sqlite_master").use { rs ->
                    while (rs.next()) {
                        rows.add(
                            MbtilesReader.MasterRow(
                                type = rs.getString(1),
                                name = rs.getString(2),
                                tblName = rs.getString(3),
                                sql = rs.getString(4)
                            )
                        )
                    }
                }
            }
        }
        return rows
    }

    private fun explainQueryPlan(dbFile: File, sql: String): List<String> {
        val details = ArrayList<String>()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.prepareStatement("EXPLAIN QUERY PLAN $sql").use { ps ->
                ps.setString(1, "10")
                ps.setString(2, "756")
                ps.setString(3, "700")
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        details.add(rs.getString(4))
                    }
                }
            }
        }
        return details
    }

    // -------------------------------------------------------------------------
    // 1. SEC-008: DataTextSanitizer strips/rejects all 5 invisible blank fillers
    // -------------------------------------------------------------------------

    @Test
    fun sec008_dataTextSanitizerStripsAllFiveInvisibleFillers() {
        val fillers = listOf('\u2800', '\u3164', '\uFFA0', '\u115F', '\u1160')
        for (cp in fillers) {
            val single = cp.toString()
            assertEquals(
                "Standalone invisible filler U+%04X must sanitize to empty".format(cp.code),
                "",
                DataTextSanitizer.sanitizeDisplayText(single, maxLen = 64)
            )
            assertEquals(
                "Filler U+%04X mixed with visible text must be stripped".format(cp.code),
                "Lacetti",
                DataTextSanitizer.sanitizeDisplayText("${cp}Lacetti${cp}", maxLen = 64)
            )
        }
        val combined = fillers.joinToString("")
        assertEquals("", DataTextSanitizer.sanitizeDisplayText(combined, maxLen = 64))
        assertEquals("ABCDE", DataTextSanitizer.sanitizeDisplayText("A\u2800B\u3164C\uFFA0D\u115FE\u1160", maxLen = 64))
        assertEquals("", LauncherPrefs.sanitizeVehicleName(combined))
        assertEquals("Маршрут", RouteRepository.sanitizeRouteLabel(combined))
    }

    // -------------------------------------------------------------------------
    // 2. PROTO-014: DataNetSecurity.readBounded fails closed on premature EOF
    // -------------------------------------------------------------------------

    @Test
    fun proto014_dataNetSecurityReadBoundedFailsClosedOnPrematureEof() {
        val truncated = ByteArray(600) { 0x41 }
        assertNull(
            "Premature EOF (600B < Content-Length 20000B) must fail closed with null",
            DataNetSecurity.readBounded(
                input = ByteArrayInputStream(truncated),
                maxBytes = 65_536,
                expectedContentLength = 20_000L
            )
        )
        assertNull(
            "Zero-byte EOF when Content-Length is 512 must fail closed with null",
            DataNetSecurity.readBounded(
                input = ByteArrayInputStream(ByteArray(0)),
                maxBytes = 65_536,
                expectedContentLength = 512L
            )
        )
        val exact = ByteArray(600) { 0x42 }
        assertArrayEquals(
            exact,
            DataNetSecurity.readBounded(
                input = ByteArrayInputStream(exact),
                maxBytes = 65_536,
                expectedContentLength = 600L
            )
        )
        assertArrayEquals(
            exact,
            DataNetSecurity.readBounded(
                input = ByteArrayInputStream(exact),
                maxBytes = 65_536,
                expectedContentLength = -1L
            )
        )
    }

    // -------------------------------------------------------------------------
    // 3. BUG-056: RouteRepository.fetchOsrmRoute falls back to overview=simplified
    // -------------------------------------------------------------------------

    @Test
    fun bug056_routeRepositoryFetchOsrmFallsBackToOverviewSimplified() {
        val ctor8 = RouteRepository::class.java.declaredConstructors.firstOrNull {
            !it.isSynthetic && it.parameterCount == 8
        }
        assertNotNull(
            "RouteRepository must expose 8-arg internal constructor with osrmConnectionOpener for BUG-056 fallback",
            ctor8
        )
        ctor8!!.isAccessible = true

        // Build >8,000-point polyline that decodePolyline5 rejects as empty (8,005 points)
        val overCapCoords = DoubleArray(8_005 * 2)
        for (i in 0 until 8_005) {
            overCapCoords[i * 2] = 55.3550 + i * 0.00001
            overCapCoords[i * 2 + 1] = 86.0870 + i * 0.00001
        }
        val overCapPoly = encodePolyline5Test(overCapCoords)
        assertTrue(
            "Fixture >8000-point polyline must be rejected by decodePolyline5",
            RouteGeometryMath.decodePolyline5(overCapPoly).isEmpty()
        )
        val simplifiedPoly = encodePolyline5Test(doubleArrayOf(55.3550, 86.0870, 55.4100, 86.1500))
        assertEquals(4, RouteGeometryMath.decodePolyline5(simplifiedPoly).size)

        val fullJson = JSONObject().put("code", "Ok").put(
            "routes",
            org.json.JSONArray().put(
                JSONObject().put("geometry", overCapPoly).put("distance", 12_000.0).put("duration", 900.0)
            )
        ).toString().toByteArray(StandardCharsets.UTF_8)
        val simplifiedJson = JSONObject().put("code", "Ok").put(
            "routes",
            org.json.JSONArray().put(
                JSONObject().put("geometry", simplifiedPoly).put("distance", 12_000.0).put("duration", 900.0)
            )
        ).toString().toByteArray(StandardCharsets.UTF_8)

        val tempDir = Files.createTempDirectory("phase42-r1-bug056").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val mono = AtomicLong(10_000L)
            val requested = CopyOnWriteArrayList<String>()
            val mode = AtomicInteger(0) // 0=over-8000pts, 1=oversized-body, 2=http-429
            val opener: (String) -> HttpsURLConnection = { urlStr ->
                requested.add(urlStr)
                when (mode.get()) {
                    0 -> if ("overview=full" in urlStr) FakeOsrmHttpsConn(urlStr, 200, fullJson)
                    else FakeOsrmHttpsConn(urlStr, 200, simplifiedJson)
                    1 -> if ("overview=full" in urlStr) FakeOsrmHttpsConn(urlStr, 200, ByteArray(0), contentLengthOverride = 200_000L)
                    else FakeOsrmHttpsConn(urlStr, 200, simplifiedJson)
                    else -> FakeOsrmHttpsConn(urlStr, 429, ByteArray(0))
                }
            }
            val repo = ctor8.newInstance(
                tempDir, scope, { mono.get() }, { 1_700_000_000_000L }, null, null, null, opener
            ) as RouteRepository
            try {
                // Case 1: overview=full returns >8,000 points -> falls back to overview=simplified on same host
                assertTrue(repo.ingestSharedTarget("geo:55.4100,86.1500?q=Work", 55.3550, 86.0870))
                awaitScopeIdle(rootJob)
                val active1 = repo.activeRoute.value as? ActiveRouteState.Active
                assertNotNull("Route must become Active after overview=simplified fallback", active1)
                assertFalse("Route must stay online (not offline fallback)", active1!!.isOfflineFallback)
                assertEquals(4, active1.coordsLatLon.size)
                assertEquals(2, requested.size)
                assertTrue("First call must try overview=full", "overview=full" in requested[0])
                assertTrue("Second call must fall back to overview=simplified", "overview=simplified" in requested[1])
                assertTrue(
                    "Fallback must hit same primary host first",
                    requested[0].substringBefore('?') == requested[1].substringBefore('?')
                )

                // Case 2: overview=full exceeds 128 KiB Content-Length -> falls back to overview=simplified
                requested.clear()
                mode.set(1)
                mono.addAndGet(60_000L)
                assertTrue(repo.ingestSharedTarget("geo:55.4100,86.1500?q=Big", 55.3550, 86.0870))
                awaitScopeIdle(rootJob)
                val active2 = repo.activeRoute.value as? ActiveRouteState.Active
                assertNotNull(active2)
                assertFalse("Oversized overview=full must recover via overview=simplified", active2!!.isOfflineFallback)
                assertEquals(2, requested.size)
                assertTrue("overview=simplified" in requested[1])

                // Case 3: HTTP 429 rate-limit stops immediately (no simplified retry storm)
                requested.clear()
                mode.set(2)
                mono.addAndGet(60_000L)
                assertTrue(repo.ingestSharedTarget("geo:55.4100,86.1500?q=Limit", 55.3550, 86.0870))
                awaitScopeIdle(rootJob)
                val active3 = repo.activeRoute.value as? ActiveRouteState.Active
                assertNotNull(active3)
                assertTrue("HTTP 429 must fall back offline", active3!!.isOfflineFallback)
                assertEquals("HTTP 429 must try primary + mirror overview=full without hammering overview=simplified", 2, requested.size)
                assertTrue("HTTP 429 must never hammer overview=simplified", requested.none { "overview=simplified" in it })
                assertTrue("HTTP 429 failover must only send overview=full", requested.all { "overview=full" in it })
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 4. PROTO-008: Active-poll ELM327 v1.5 reboot banner triggers re-init + 10s KWP
    // -------------------------------------------------------------------------

    @Test
    fun proto008_elm327ActivePollRebootBannerTriggersReinitAnd10sKwpTimeout() {
        fun initAndAcquire(machine: Elm327SessionMachine) {
            repeat(Elm327Protocol.INIT_COMMANDS.size) {
                val req = machine.nextRequest()
                val reply = if (req.command == "ATZ") "ELM327 v1.5\r\n>" else "OK\r\n>"
                assertTrue(machine.onIncomingAscii(reply) is Elm327SessionMachine.IncomingEvent.Completed)
            }
            assertTrue(machine.isInitialized)
            // Complete first ATRV + 0105 so KWP protocol is acquired
            assertEquals("ATRV", machine.nextRequest().command)
            machine.onIncomingAscii("14.1V\r\n>")
            assertEquals("0105", machine.nextRequest().command)
            machine.onIncomingAscii("41 05 7B\r\n>")
        }

        // Case A: Reboot banner ("ELM327 v1.5\r\n>", NO "LV RESET") during active ATRV poll
        val mAtrv = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        initAndAcquire(mAtrv)
        var req = mAtrv.nextRequest()
        while (req.command != "ATRV") {
            val resp = if (req.command == "0105") "41 05 7C\r\n>" else "41 0C 0B B8\r\n>"
            mAtrv.onIncomingAscii(resp)
            req = mAtrv.nextRequest()
        }
        val evAtrv = mAtrv.onIncomingAscii("ELM327 v1.5\r\n>") as Elm327SessionMachine.IncomingEvent.Completed
        assertNull("Reboot banner during ATRV must not parse false voltage", evAtrv.outcome.batteryVolts)
        assertFalse("ELM327 v1.5 banner during ATRV must mark session uninitialized for re-init", mAtrv.isInitialized)
        val reinitCmds = List(Elm327Protocol.BROWNOUT_REINIT_COMMANDS.size - 1) {
            val r = mAtrv.nextRequest()
            mAtrv.onIncomingAscii("OK\r\n>")
            r.command
        }
        assertEquals(listOf("ATE0", "ATL0", "ATS0", "ATH0", "AT FE", "ATSP0"), reinitCmds)
        assertEquals("ATRV", mAtrv.nextRequest().command)
        mAtrv.onIncomingAscii("14.0V\r\n>")
        val coolantAfterReinit = mAtrv.nextRequest()
        assertEquals("0105", coolantAfterReinit.command)
        assertEquals(
            "First 0105 after brownout reboot banner must arm 10s KWP timeout",
            Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS,
            coolantAfterReinit.timeoutMs
        )

        // Case B: Reboot banner during active 0105 coolant poll
        val mCoolant = Elm327SessionMachine(emptySet())
        initAndAcquire(mCoolant)
        assertEquals("ATRV", mCoolant.nextRequest().command)
        mCoolant.onIncomingAscii("14.1V\r\n>")
        assertEquals("0105", mCoolant.nextRequest().command)
        mCoolant.onIncomingAscii("ELM327 v2.1\r\n>")
        assertFalse("ELM327 v2.1 banner during 0105 must trigger re-init", mCoolant.isInitialized)
        assertEquals("ATE0", mCoolant.nextRequest().command)

        // Case C: Reboot banner during active optional 010C poll must re-init without disabling RPM
        val mRpm = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        initAndAcquire(mRpm)
        var rpmReq = mRpm.nextRequest()
        while (rpmReq.command != "010C") {
            val resp = if (rpmReq.command == "ATRV") "14.1V\r\n>" else "41 05 7C\r\n>"
            mRpm.onIncomingAscii(resp)
            rpmReq = mRpm.nextRequest()
        }
        assertEquals("010C", rpmReq.command)
        val evRpm = mRpm.onIncomingAscii("ELM327 v1.5\r\n>") as Elm327SessionMachine.IncomingEvent.Completed
        assertFalse("ELM327 v1.5 banner during 010C must trigger re-init", mRpm.isInitialized)
        assertFalse("Brownout reboot banner must never disable optional PID", ObdPid.ENGINE_RPM in evRpm.outcome.unsupportedPids)
        assertEquals("ATE0", mRpm.nextRequest().command)
    }

    // -------------------------------------------------------------------------
    // 5. ARCH-004: All 4 deprecated clear* properties removed from TimeoutOutcome
    // -------------------------------------------------------------------------

    @Test
    fun arch004_timeoutOutcomeRemovesAllFourDeprecatedClearProperties() {
        val methodNames = Elm327SessionMachine.TimeoutOutcome::class.java.declaredMethods.map { it.name }.toSet()
        for (legacy in listOf("getClearCoolantTemp", "getClearRpm", "getClearIntakeTemp", "getClearMilStatus")) {
            assertFalse(
                "Legacy TimeoutOutcome property getter $legacy must be completely removed per ARCH-004",
                legacy in methodNames
            )
        }
        val legacyTestSrc = File(
            findRepoRoot(),
            "app/src/test/java/tools/hulauncher/obd/Elm327SessionMachineInteractionsTest.kt"
        ).readText(StandardCharsets.UTF_8)
        for (legacyProp in listOf(".clearCoolantTemp", ".clearRpm", ".clearIntakeTemp", ".clearMilStatus")) {
            assertFalse(
                "Elm327SessionMachineInteractionsTest must not reference $legacyProp",
                legacyProp in legacyTestSrc
            )
        }
    }

    // -------------------------------------------------------------------------
    // 6. FEAT-002: DualTripComputer 4h parked timer + PrefsStore/Backup/TelemetryHub wiring
    // -------------------------------------------------------------------------

    @Test
    fun feat002_dualTripParkedWakeupDoesNotReset4hTimerAndWiresIntoPrefsBackupAndTelemetryHub() {
        // Part A: Domain 4h auto-reset bug — parked wakeup/flush or rejected coarse fix must NOT advance lastUpdateEpochMs
        val t0 = 1_700_000_000_000L
        val drive = DualTripComputer()
        drive.onLocationFix(55.3550, 86.0870, speedKmh = 40.0, accuracyMeters = 8f, nowMonoMs = 10_000L, nowEpochMs = t0)
        drive.onLocationFix(55.3595, 86.0870, speedKmh = 45.0, accuracyMeters = 8f, nowMonoMs = 40_000L, nowEpochMs = t0 + 30_000L)
        val (expA1, expB1) = drive.exportPersisted(nowMonoMs = 45_000L, nowEpochMs = t0 + 35_000L)
        assertTrue("Expected ~0.500 km driven, got ${expA1.distanceKm}", expA1.distanceKm in 0.45..0.55)
        assertEquals(
            "exportPersisted must preserve actual last valid fix epoch, not wall-clock flush time",
            t0 + 30_000L,
            expA1.lastUpdateEpochMs
        )

        // Brief parked wakeup at T0 + 2h with 0 valid fixes + 1 rejected coarse fix (accuracy = 120m)
        val wakeupAt2h = DualTripComputer()
        wakeupAt2h.restore(expA1, expB1, nowMonoMs = 1_000L, nowEpochMs = t0 + 7_200_000L)
        wakeupAt2h.onLocationFix(55.3600, 86.0870, speedKmh = 0.0, accuracyMeters = 120f, nowMonoMs = 3_000L, nowEpochMs = t0 + 7_202_000L)
        val (expA2, expB2) = wakeupAt2h.exportPersisted(nowMonoMs = 6_000L, nowEpochMs = t0 + 7_205_000L)
        assertEquals(
            "Parked wakeup + rejected fix at +2h must NOT advance Trip A lastUpdateEpochMs",
            t0 + 30_000L,
            expA2.lastUpdateEpochMs
        )

        // Resume at T0 + 5h (>= 4h continuous parking since last valid fix at T0 + 30s) -> Trip A MUST auto-reset, Trip B preserved
        val resumeAt5h = DualTripComputer()
        val snap5h = resumeAt5h.restore(expA2, expB2, nowMonoMs = 1_000L, nowEpochMs = t0 + 18_000_000L)
        assertEquals("Trip A must auto-reset after >= 4h continuous parking", 0.0, snap5h.tripA.distanceKm, 1e-6)
        assertTrue("Trip B must survive 5h parking intact", snap5h.tripB.distanceKm in 0.45..0.55)

        // Contrast: real valid fix at T0 + 2h DOES advance lastUpdateEpochMs so T0 + 5h (3h later) preserves Trip A
        val drivenAt2h = DualTripComputer()
        drivenAt2h.restore(expA1, expB1, nowMonoMs = 1_000L, nowEpochMs = t0 + 7_200_000L)
        drivenAt2h.onLocationFix(55.3596, 86.0870, speedKmh = 20.0, accuracyMeters = 6f, nowMonoMs = 5_000L, nowEpochMs = t0 + 7_204_000L)
        val (expA3, expB3) = drivenAt2h.exportPersisted(nowMonoMs = 10_000L, nowEpochMs = t0 + 7_209_000L)
        assertEquals(t0 + 7_204_000L, expA3.lastUpdateEpochMs)
        val snap3hLater = DualTripComputer().restore(expA3, expB3, nowMonoMs = 1_000L, nowEpochMs = t0 + 18_000_000L)
        assertTrue("Trip A must stay preserved 3h after real fix", snap3hLater.tripA.distanceKm in 0.45..0.55)

        // Part B: Data & Service wiring (BackgroundPrefsSnapshot, SettingsBackupCodec, PrefsStore, TelemetryHub)
        val bgFields = BackgroundPrefsSnapshot::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("BackgroundPrefsSnapshot must carry tripAState", "tripAState" in bgFields)
        assertTrue("BackgroundPrefsSnapshot must carry tripBState", "tripBState" in bgFields)
        assertTrue("BackgroundPrefsSnapshot must carry activeTripLeg", "activeTripLeg" in bgFields)

        val backupFields = SettingsBackupSnapshot::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("SettingsBackupSnapshot must carry tripAState", "tripAState" in backupFields)
        assertTrue("SettingsBackupSnapshot must carry tripBState", "tripBState" in backupFields)
        assertTrue("SettingsBackupSnapshot must carry activeTripLeg", "activeTripLeg" in backupFields)

        val tempDir = Files.createTempDirectory("phase42-r1-feat002").toFile()
        try {
            val nowWall = System.currentTimeMillis() - 120_000L
            val sp = R1SharedPreferences()
            val store1 = PrefsStore(R1Context(tempDir, sp))
            val hub1 = TelemetryHub(store1)
            assertTrue(
                hub1.onLocationUpdate(55.3550, 86.0870, 12f, true, 0f, true, 6f, monotonicMs = 10_000L, epochMs = nowWall)
            )
            assertTrue(
                hub1.onLocationUpdate(55.3605, 86.0870, 14f, true, 0f, true, 6f, monotonicMs = 45_000L, epochMs = nowWall + 35_000L)
            )
            val toggleFn = TelemetryHub::class.java.declaredMethods.firstOrNull {
                it.name == "toggleTripLeg" && it.parameterCount == 0
            }
            assertNotNull("TelemetryHub must expose toggleTripLeg()", toggleFn)
            assertEquals(TripLegId.TRIP_B, toggleFn!!.invoke(hub1))
            hub1.syncLifetimeCounters()
            PrefsStore.flushPendingBackgroundCommits()

            // Verify backup codec round-trips dual trip via PrefsStore export/import AND legacy v4 JSON decodes cleanly
            val backupFile = File(tempDir, "feat002_backup.json")
            val ctor2 = PrefsStore::class.java.declaredConstructors.first { !it.isSynthetic && it.parameterCount == 2 }
            ctor2.isAccessible = true
            val exportStore = ctor2.newInstance(R1Context(tempDir, sp), { listOf(backupFile to false) }) as PrefsStore
            val exported = exportStore.runBackup(BackupOp.EXPORT)
            assertTrue("Backup export must succeed, got $exported", exported is BackupOutcome.Exported)
            val encodedJson = backupFile.readText(StandardCharsets.UTF_8)
            val decodedSnap = SettingsBackupCodec.decode(encodedJson)
            assertNotNull(decodedSnap)
            val getTripB = SettingsBackupSnapshot::class.java.getMethod("getTripBState")
            val getActiveLeg = SettingsBackupSnapshot::class.java.getMethod("getActiveTripLeg")
            val decodedB = getTripB.invoke(decodedSnap) as PersistedTripState
            assertTrue("Backup codec must round-trip Trip B distance", decodedB.distanceKm > 0.5)
            assertEquals(TripLegId.TRIP_B, getActiveLeg.invoke(decodedSnap))
            val legacyV4 = JSONObject(encodedJson).apply { remove("dualTrip") }.toString()
            val decodedLegacy = SettingsBackupCodec.decode(legacyV4)
            assertNotNull("Legacy v4 backup without dualTrip must decode cleanly", decodedLegacy)

            // High-uptime Android restart regression (SystemClock.elapsedRealtime() = 2h = 7,200,000ms):
            // checkSignalFreshness + syncLifetimeCounters + second restart MUST NOT add uptime to Trip A/B elapsedMs!
            val elapsedBeforeRestart = hub1.state.value.trip.elapsedMs
            assertEquals(35_000L, elapsedBeforeRestart)
            val hubHighUptime1 = TelemetryHub(PrefsStore(R1Context(tempDir, sp)))
            hubHighUptime1.checkSignalFreshness(7_200_000L)
            assertEquals(
                "High-uptime freshness tick after cold restore must NOT inflate Trip A elapsedMs",
                elapsedBeforeRestart,
                hubHighUptime1.state.value.trip.elapsedMs
            )
            assertEquals(
                "High-uptime freshness tick after cold restore must NOT inflate Trip B elapsedMs",
                elapsedBeforeRestart,
                hubHighUptime1.state.value.tripB.elapsedMs
            )
            hubHighUptime1.syncLifetimeCounters()
            PrefsStore.flushPendingBackgroundCommits()

            val hubHighUptime2 = TelemetryHub(PrefsStore(R1Context(tempDir, sp)))
            hubHighUptime2.checkSignalFreshness(7_260_000L)
            assertEquals(
                "Second restart must NOT compound uptime into Trip A elapsedMs",
                elapsedBeforeRestart,
                hubHighUptime2.state.value.trip.elapsedMs
            )
            // First valid driving fix anchors session lazily, then +10s fix increments elapsedMs by +10_000ms only
            hubHighUptime2.onLocationUpdate(55.3605, 86.0870, 12f, true, 0f, true, 6f, monotonicMs = 7_265_000L, epochMs = nowWall + 60_000L)
            hubHighUptime2.onLocationUpdate(55.3615, 86.0870, 12f, true, 0f, true, 6f, monotonicMs = 7_275_000L, epochMs = nowWall + 70_000L)
            assertEquals(elapsedBeforeRestart + 10_000L, hubHighUptime2.state.value.trip.elapsedMs)

            // Pre-tick backup restore at high uptime (3,600,000ms) must also NOT inflate elapsedMs
            val hubBackup = TelemetryHub(PrefsStore(R1Context(tempDir, R1SharedPreferences())))
            hubBackup.syncLifetimeCounters(
                restoreGpsKm = 1.0,
                restoreEngineSec = 60L,
                restoreTripA = PersistedTripState(0.5, 35_000L, 30_000L, 45.0, nowWall + 35_000L),
                restoreTripB = PersistedTripState(1.2, 80_000L, 70_000L, 60.0, nowWall + 35_000L),
                restoreActiveTripLeg = TripLegId.TRIP_A
            )
            hubBackup.checkSignalFreshness(3_600_000L)
            assertEquals(35_000L, hubBackup.state.value.trip.elapsedMs)
            assertEquals(80_000L, hubBackup.state.value.tripB.elapsedMs)

            // Cold restart: new PrefsStore + new TelemetryHub must restore Trip A, Trip B, activeTripLeg without double-counting lifetimeGpsKm
            val store2 = PrefsStore(R1Context(tempDir, sp))
            val hub2 = TelemetryHub(store2)
            val restoredState = hub2.state.value
            val getStateTripB = restoredState.javaClass.getMethod("getTripB")
            val getStateActiveLeg = restoredState.javaClass.getMethod("getActiveTripLeg")
            val restoredDistA = restoredState.trip.distanceKm
            val restoredDistB = (getStateTripB.invoke(restoredState) as tools.hulauncher.domain.TripSnapshot).distanceKm
            val restoredLifetimeKm = restoredState.lifetimeGpsKm
            assertTrue("Restored Trip A must keep ~0.61 km, got $restoredDistA", restoredDistA > 0.5)
            assertTrue("Restored Trip B must keep ~0.61 km, got $restoredDistB", restoredDistB > 0.5)
            assertEquals(TripLegId.TRIP_B, getStateActiveLeg.invoke(restoredState))

            // Feed one more valid fix: lifetimeGpsKm must increase ONLY by incremental step (zero double-counting!)
            hub2.onLocationUpdate(55.3605, 86.0870, 12f, true, 0f, true, 6f, monotonicMs = 5_000L, epochMs = nowWall + 60_000L)
            hub2.onLocationUpdate(55.3615, 86.0870, 12f, true, 0f, true, 6f, monotonicMs = 15_000L, epochMs = nowWall + 70_000L)
            val deltaLifetime = hub2.state.value.lifetimeGpsKm - restoredLifetimeKm
            assertTrue("Incremental lifetime delta must be ~0.11 km (no double-count), got $deltaLifetime", deltaLifetime in 0.08..0.18)

            // Reset Trip A only -> Trip A = 0, Trip B untouched
            val resetLegFn = TelemetryHub::class.java.declaredMethods.firstOrNull {
                it.name == "resetTrip" && it.parameterCount == 2
            }
            assertNotNull("TelemetryHub must expose resetTrip(monotonicMs, leg)", resetLegFn)
            resetLegFn!!.invoke(hub2, 20_000L, TripLegId.TRIP_A)
            assertEquals(0.0, hub2.state.value.trip.distanceKm, 1e-6)
            assertTrue((getStateTripB.invoke(hub2.state.value) as tools.hulauncher.domain.TripSnapshot).distanceKm > 0.6)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 7. UX-011: Verified scanner yield packages & ObdDiagReason wired into QuickApp/ObdBle
    // -------------------------------------------------------------------------

    @Test
    fun ux011_wiresVerifiedScannerYieldPackagesAndObdDiagReasonIntoQuickAppAndObdRuntime() {
        // 1. QuickApp.CAR_SCANNER must include every Play-verified scanner yield package (and zero 404 IDs)
        for (pkg in Elm327Protocol.VERIFIED_SCANNER_YIELD_PACKAGES) {
            assertTrue(
                "QuickApp.CAR_SCANNER.candidates must contain verified scanner $pkg",
                pkg in QuickApp.CAR_SCANNER.candidates
            )
            assertEquals(
                "QuickApp.forPackage($pkg) must resolve to CAR_SCANNER for OBD yield",
                QuickApp.CAR_SCANNER,
                QuickApp.forPackage(pkg)
            )
        }
        assertEquals(QuickApp.CAR_SCANNER, QuickApp.forPackage("com.ovz.carscanner.rustore"))
        assertNull("Unverified 404 package com.scantool.obdlink must NOT be listed", QuickApp.forPackage("com.scantool.obdlink"))
        assertNull("Unverified 404 package ru.spb.OpenDiag must NOT be listed", QuickApp.forPackage("ru.spb.OpenDiag"))

        // 2. ObdLiveState exposes diagReason, lastGattStatus, bondedMatchCount; ObdActorRuntime exposes lastProbeDiagnostics
        val getDiagReason = ObdLiveState::class.java.declaredMethods.firstOrNull { it.name == "getDiagReason" }
        val getLastGattStatus = ObdLiveState::class.java.declaredMethods.firstOrNull { it.name == "getLastGattStatus" }
        val getBondedMatchCount = ObdLiveState::class.java.declaredMethods.firstOrNull { it.name == "getBondedMatchCount" }
        assertNotNull("ObdLiveState must expose diagReason: ObdDiagReason", getDiagReason)
        assertNotNull("ObdLiveState must expose lastGattStatus: Int", getLastGattStatus)
        assertNotNull("ObdLiveState must expose bondedMatchCount: Int", getBondedMatchCount)
        assertNotNull(
            "ObdActorRuntime must expose lastProbeDiagnostics()",
            ObdActorRuntime::class.java.declaredMethods.firstOrNull { it.name.startsWith("lastProbeDiagnostics") }
        )

        // 3. Live ObdBleManager transitions emit exact ObdDiagReason + lastGattStatus
        val rt = ScriptedObdRuntime()
        val mgr = ObdBleManager(initialEnabled = false, runtime = rt)
        try {
            assertEquals(ObdDiagReason.DISABLED, getDiagReason!!.invoke(mgr.state.value))

            mgr.setEnabled(true)
            mgr.yieldForExternalScanner()
            assertEquals(ObdDiagReason.YIELDED_TO_SCANNER, getDiagReason.invoke(mgr.state.value))

            // Resume -> no bonded adapter found -> NO_BONDED_ADAPTER
            rt.nextConnect = { null }
            mgr.onLauncherResumed()
            assertTrue(rt.runNextDelayed())
            assertEquals(ObdConnectionStatus.UNAVAILABLE, mgr.state.value.status)
            assertEquals(ObdDiagReason.NO_BONDED_ADAPTER, getDiagReason.invoke(mgr.state.value))

            // GATT error status=133 -> GATT_CONNECT_FAILED + lastGattStatus=133
            var capturedCallbacks: ObdGattCallbacks? = null
            var activeHandle = FakeObdGattHandle()
            rt.nextConnect = { cb -> capturedCallbacks = cb; activeHandle to "OBD BLE" }
            assertTrue(rt.runNextDelayed())
            capturedCallbacks!!.onConnectionStateChange(activeHandle, status = 133, newState = 0)
            assertEquals(ObdDiagReason.GATT_CONNECT_FAILED, getDiagReason.invoke(mgr.state.value))
            assertEquals(133, getLastGattStatus!!.invoke(mgr.state.value))

            // Missing BLE UART service -> NO_UART_SERVICE
            activeHandle = FakeObdGattHandle(resolveUartOk = false)
            assertTrue(rt.runNextDelayed())
            capturedCallbacks!!.onConnectionStateChange(activeHandle, status = 0, newState = 2)
            capturedCallbacks!!.onServicesDiscovered(activeHandle, status = 0)
            assertEquals(ObdConnectionStatus.UNAVAILABLE, mgr.state.value.status)
            assertEquals(ObdDiagReason.NO_UART_SERVICE, getDiagReason.invoke(mgr.state.value))

            // 3 consecutive ATZ init timeouts -> INIT_TIMEOUT
            activeHandle = FakeObdGattHandle(resolveUartOk = true)
            assertTrue(rt.runNextDelayed())
            capturedCallbacks!!.onConnectionStateChange(activeHandle, status = 0, newState = 2)
            capturedCallbacks!!.onServicesDiscovered(activeHandle, status = 0)
            assertTrue(rt.runNextDelayed()) // send ATZ #1
            assertTrue(rt.runNextDelayed()) // timeout #1
            assertTrue(rt.runNextDelayed()) // send ATZ #2
            assertTrue(rt.runNextDelayed()) // timeout #2
            assertTrue(rt.runNextDelayed()) // send ATZ #3
            assertTrue(rt.runNextDelayed()) // timeout #3 -> needsReconnect with INIT_TIMEOUT
            assertEquals(ObdDiagReason.INIT_TIMEOUT, getDiagReason.invoke(mgr.state.value))

            // Full init success -> CONNECTED + diagReason == NONE + lastGattStatus == 0
            activeHandle = FakeObdGattHandle(resolveUartOk = true)
            assertTrue(rt.runNextDelayed())
            capturedCallbacks!!.onConnectionStateChange(activeHandle, status = 0, newState = 2)
            capturedCallbacks!!.onServicesDiscovered(activeHandle, status = 0)
            assertTrue(rt.runNextDelayed()) // ATZ
            for (i in Elm327Protocol.INIT_COMMANDS.indices) {
                capturedCallbacks!!.onCharacteristicWrite(activeHandle, status = 0)
                val reply = if (i == 0) "ELM327 v1.5\r\n>" else "OK\r\n>"
                capturedCallbacks!!.onCharacteristicChanged(activeHandle, reply.toByteArray(Charsets.US_ASCII))
                if (i < Elm327Protocol.INIT_COMMANDS.lastIndex) assertTrue(rt.runNextDelayed())
            }
            assertEquals(ObdConnectionStatus.CONNECTED, mgr.state.value.status)
            assertEquals(ObdDiagReason.NONE, getDiagReason.invoke(mgr.state.value))
            assertEquals(0, getLastGattStatus.invoke(mgr.state.value))

            // Bluetooth turned OFF -> BT_OFF
            rt.btListener?.invoke(false)
            assertEquals(ObdConnectionStatus.UNAVAILABLE, mgr.state.value.status)
            assertEquals(ObdDiagReason.BT_OFF, getDiagReason.invoke(mgr.state.value))
        } finally {
            mgr.close()
        }

        // 4. AndroidObdActorRuntime must wire Elm327Protocol.classifyObdDiagReason and exclude DEVICE_TYPE_CLASSIC from BLE candidates
        val androidRtSrc = File(
            findRepoRoot(),
            "app/src/main/java/tools/hulauncher/service/ObdBleAndroidRuntime.kt"
        ).readText(StandardCharsets.UTF_8)
        assertTrue(
            "ObdBleAndroidRuntime must call Elm327Protocol.classifyObdDiagReason",
            "Elm327Protocol.classifyObdDiagReason(" in androidRtSrc
        )
        assertTrue(
            "ObdBleAndroidRuntime must detect and separate BluetoothDevice.DEVICE_TYPE_CLASSIC",
            "DEVICE_TYPE_CLASSIC" in androidRtSrc
        )
    }

    // -------------------------------------------------------------------------
    // 8. LEGAL-003: Open-Meteo CC BY 4.0 attribution, URI & commercial fork notice
    // -------------------------------------------------------------------------

    @Test
    fun legal003_openMeteoCcBy4AttributionUriAndCommercialNoticeInDocsAssetsCustomizerAndWeatherWidget() {
        val root = findRepoRoot()
        val requiredCredit = "Weather data by Open-Meteo.com (CC BY 4.0)"
        val requiredUri = "https://creativecommons.org/licenses/by/4.0/"

        val readmeRu = File(root, "README.md").readText(StandardCharsets.UTF_8)
        assertTrue("README.md must contain '$requiredCredit'", requiredCredit in readmeRu)
        assertTrue("README.md must contain '$requiredUri'", requiredUri in readmeRu)
        assertTrue(
            "README.md must include commercial downstream MIT fork notice for Open-Meteo",
            "MIT" in readmeRu && ("коммерческ" in readmeRu.lowercase() || "commercial" in readmeRu.lowercase())
        )

        val readmeEn = File(root, "README.en.md").readText(StandardCharsets.UTF_8)
        assertTrue("README.en.md must contain '$requiredCredit'", requiredCredit in readmeEn)
        assertTrue("README.en.md must contain '$requiredUri'", requiredUri in readmeEn)
        assertTrue(
            "README.en.md must include commercial downstream MIT fork notice for Open-Meteo",
            "commercial" in readmeEn.lowercase() && "MIT" in readmeEn
        )

        val noticesFile = File(root, "app/src/main/assets/legal/OPEN_SOURCE_LICENSES.txt")
        val noticesText = loadOpenSourceLicensesText { FileInputStream(noticesFile) }
        assertTrue("OPEN_SOURCE_LICENSES.txt must contain '$requiredCredit'", requiredCredit in noticesText)
        assertTrue("OPEN_SOURCE_LICENSES.txt must contain '$requiredUri'", requiredUri in noticesText)
        assertTrue(
            "OPEN_SOURCE_LICENSES.txt must include commercial downstream MIT fork notice",
            "commercial" in noticesText.lowercase() && "MIT" in noticesText
        )

        // Fallback summary when asset stream fails must also retain full offline attribution & notice
        val fallbackText = loadOpenSourceLicensesText { throw IOException("asset missing") }
        assertTrue("CustomizerLicensesCard fallback must contain '$requiredCredit'", requiredCredit in fallbackText)
        assertTrue("CustomizerLicensesCard fallback must contain '$requiredUri'", requiredUri in fallbackText)
        assertTrue("CustomizerLicensesCard fallback must contain commercial notice", "commercial" in fallbackText.lowercase())

        val licensesCardSrc = File(
            root,
            "app/src/main/java/tools/hulauncher/ui/screens/CustomizerLicensesCard.kt"
        ).readText(StandardCharsets.UTF_8)
        assertTrue(
            "CustomizerLicensesCard.kt must reference WeatherInfo.ATTRIBUTION_FULL or ATTRIBUTION_TEXT",
            "WeatherInfo.ATTRIBUTION_" in licensesCardSrc
        )
        assertTrue(
            "CustomizerLicensesCard.kt must reference WeatherInfo.COMMERCIAL_USE_NOTICE",
            "WeatherInfo.COMMERCIAL_USE_NOTICE" in licensesCardSrc
        )

        val widgetsSrc = File(
            root,
            "app/src/main/java/tools/hulauncher/ui/components/TelemetryAndUtilityWidgets.kt"
        ).readText(StandardCharsets.UTF_8)
        val weatherWidgetSlice = widgetsSrc.substringAfter("fun WeatherWidget(")
        assertTrue(
            "WeatherWidget in TelemetryAndUtilityWidgets.kt must surface WeatherInfo Open-Meteo CC BY 4.0 attribution",
            "WeatherInfo.ATTRIBUTION_" in weatherWidgetSlice
        )
    }

    // -------------------------------------------------------------------------
    // 9. BUG-006: ScreenBrightnessController, NavMediaHub & ObdBleAndroidRuntime
    // -------------------------------------------------------------------------

    @Test
    fun bug006_serviceBrightnessNavMediaAndObdRuntimeLogWarnAndNeverSwallowError() {
        // Part A: Live ConflatedBrightnessDispatcher rejection fallback, warning & Error propagation
        val ctor2 = ConflatedBrightnessDispatcher::class.java.declaredConstructors.firstOrNull {
            !it.isSynthetic && it.parameterCount == 2
        }
        assertNotNull(
            "ConflatedBrightnessDispatcher must expose (Executor, onWarn) constructor for BUG-006",
            ctor2
        )
        val submit2 = ConflatedBrightnessDispatcher::class.java.declaredMethods.firstOrNull {
            (it.name == "submit" || it.name.startsWith("submit$")) && !it.isSynthetic && it.parameterCount == 2
        }
        assertNotNull(
            "ConflatedBrightnessDispatcher must expose submit(task, onRejected) for window fallback",
            submit2
        )

        val warnings = CopyOnWriteArrayList<String>()
        val mode = AtomicInteger(0) // 0=reject, 1=run, 2=throw AssertionError
        val exec = Executor { r ->
            when (mode.get()) {
                0 -> throw RejectedExecutionException("pool-down")
                1 -> r.run()
                else -> throw AssertionError("fatal-vm-error")
            }
        }
        val dispatcher = ctor2!!.newInstance(exec, { msg: String -> warnings.add(msg) }) as ConflatedBrightnessDispatcher

        var taskRan = false
        var fallbackRan = false
        submit2!!.invoke(dispatcher, { taskRan = true }, { fallbackRan = true })
        assertFalse("Rejected task must not execute on worker", taskRan)
        assertTrue("onRejected window fallback MUST execute on RejectedExecutionException", fallbackRan)
        assertTrue(
            "RejectedExecutionException must emit PII-free warning, got $warnings",
            warnings.any { "RejectedExecutionException" in it }
        )

        // Subsequent non-rejecting submission recovers cleanly
        mode.set(1)
        var recoveredRan = false
        submit2.invoke(dispatcher, { recoveredRan = true }, { error("fallback should not run") })
        assertTrue("Dispatcher must recover after RejectedExecutionException", recoveredRan)

        // java.lang.Error in executor MUST propagate (never swallowed by catch Throwable)
        mode.set(2)
        var propagatedExecError = false
        try {
            submit2.invoke(dispatcher, {}, null)
        } catch (e: InvocationTargetException) {
            if (e.targetException is AssertionError) propagatedExecError = true
        }
        assertTrue("java.lang.Error from executor must propagate, never be swallowed", propagatedExecError)

        // java.lang.Error inside task drainLoop MUST also propagate (never swallowed by runCatching)
        mode.set(1)
        var propagatedTaskError = false
        try {
            submit2.invoke(dispatcher, { throw AssertionError("task-oom-sim") }, null)
        } catch (e: InvocationTargetException) {
            if (e.targetException is AssertionError) propagatedTaskError = true
        }
        assertTrue("java.lang.Error inside drainLoop task must propagate", propagatedTaskError)

        // Part B: Source verification across all 3 remaining BUG-006 files
        val root = findRepoRoot()
        val brightnessSrc = File(root, "app/src/main/java/tools/hulauncher/service/ScreenBrightnessController.kt")
            .readText(StandardCharsets.UTF_8)
        assertFalse("ScreenBrightnessController.kt must not contain silent catch (_: Throwable)", "catch (_: Throwable)" in brightnessSrc)
        assertTrue("ScreenBrightnessController.kt must emit Log.w diagnostics", "Log.w(" in brightnessSrc)
        assertTrue("ScreenBrightnessController.apply must pass onRejected window fallback", "onRejected" in brightnessSrc)

        val navMediaSrc = File(root, "app/src/main/java/tools/hulauncher/service/NavMediaHub.kt")
            .readText(StandardCharsets.UTF_8)
        assertFalse("NavMediaHub.kt must not contain silent catch (_: Throwable)", "catch (_: Throwable)" in navMediaSrc)
        assertTrue("NavMediaHub.kt must emit Log.w diagnostics on receiver failure", "Log.w(" in navMediaSrc)

        val obdRtSrc = File(root, "app/src/main/java/tools/hulauncher/service/ObdBleAndroidRuntime.kt")
            .readText(StandardCharsets.UTF_8)
        assertFalse("ObdBleAndroidRuntime.kt must not contain silent catch (_: Throwable)", "catch (_: Throwable)" in obdRtSrc)
        assertTrue(
            "ObdBleAndroidRuntime.kt must log warnings on BT receiver & bonded-device failures",
            Regex("""logWarn\(""").findAll(obdRtSrc).count() >= 3
        )
    }

    // -------------------------------------------------------------------------
    // 10. BUG-069: SD export deletes zombie internal .bak & avoids async flag race
    // -------------------------------------------------------------------------

    @Test
    fun bug069_prefsStoreSdExportDeletesInternalBakAndAvoidsAsyncPreferInternalRace() {
        val ctor2 = PrefsStore::class.java.declaredConstructors.firstOrNull {
            !it.isSynthetic && it.parameterCount == 2
        }
        assertNotNull("PrefsStore must expose 2-arg internal constructor", ctor2)
        ctor2!!.isAccessible = true

        val tempDir = Files.createTempDirectory("phase42-r1-bug069").toFile()
        try {
            // Part A: Zombie internal backup.json.bak MUST be deleted on successful SD EXPORT
            val sdFile = File(tempDir, "sd/hulauncher/backup.json")
            val intFile = File(tempDir, "internal/backup.json")
            val intBak = File(tempDir, "internal/backup.json.bak").apply {
                parentFile!!.mkdirs()
                writeText(SettingsBackupCodec.encode(sampleSnapshot("ZombieBak")), StandardCharsets.UTF_8)
            }
            // Give zombie .bak a future mtime so if it survives SD export it wins on IMPORT
            val futureMs = System.currentTimeMillis() + 120_000L
            Files.setLastModifiedTime(intBak.toPath(), FileTime.fromMillis(futureMs))

            val storeA = ctor2.newInstance(
                R1Context(tempDir),
                { listOf(sdFile to true, intFile to false) }
            ) as PrefsStore
            storeA.updatePrefs { it.copy(vehicleName = "FreshSD") }
            val expA = storeA.runBackup(BackupOp.EXPORT)
            assertTrue("Expected SD export success, got $expA", expA is BackupOutcome.Exported && expA.isExternalSd)
            assertFalse("Successful SD export MUST delete zombie internal backup.json.bak", intBak.exists())

            val impA = storeA.runBackup(BackupOp.IMPORT)
            assertTrue("Import after SD export must load FreshSD from SD, got $impA", impA is BackupOutcome.Imported && impA.isExternalSd)
            assertEquals("FreshSD", storeA.state.value.vehicleName)

            // Part B: Async BACKUP_PREFER_INTERNAL flag race on tied mtimes (FAT32 2s granularity)
            val sdValid = File(tempDir, "sd_race/hulauncher/backup.json")
            val sdBlockedDir = File(tempDir, "sd_blocked/backup.json").apply { mkdirs() }
            val intRace = File(tempDir, "internal_race/backup.json")
            assertTrue(SettingsBackupCodec.writeAtomic(sdValid, sampleSnapshot("StaleSD")))

            val commitEntered = CountDownLatch(1)
            val releaseCommit = CountDownLatch(1)
            val blockFlagCommit = AtomicBoolean(false)
            val spRace = R1SharedPreferences(onCommit = { keys ->
                if (blockFlagCommit.get() && "backup_prefer_internal" in keys) {
                    commitEntered.countDown()
                    releaseCommit.await(10, TimeUnit.SECONDS)
                }
            })

            var useBlockedSdForExport = true
            val storeB = ctor2.newInstance(
                R1Context(tempDir, spRace),
                {
                    if (useBlockedSdForExport) listOf(sdBlockedDir to true, intRace to false)
                    else listOf(sdValid to true, intRace to false)
                }
            ) as PrefsStore
            try {
                storeB.updatePrefs { it.copy(vehicleName = "NewInternal") }
                PrefsStore.flushPendingBackgroundCommits()

                // Stall the async SharedPreferences commit for backup_prefer_internal while EXPORT falls back to internal
                blockFlagCommit.set(true)
                val expB = storeB.runBackup(BackupOp.EXPORT)
                assertTrue("Expected fallback internal export, got $expB", expB is BackupOutcome.Exported && !expB.isExternalSd)
                assertTrue("Background commit of backup_prefer_internal should be in flight", commitEntered.await(5, TimeUnit.SECONDS))

                // Force tied mtime between stale SD and newly exported internal backup, then IMPORT immediately BEFORE commit completes
                val tiedTime = FileTime.fromMillis(1_700_000_000_000L)
                Files.setLastModifiedTime(sdValid.toPath(), tiedTime)
                Files.setLastModifiedTime(intRace.toPath(), tiedTime)
                useBlockedSdForExport = false

                val impB = storeB.runBackup(BackupOp.IMPORT)
                assertTrue(
                    "IMPORT on tied mtime must immediately honor in-memory preferInternal flag before async commit completes, got $impB",
                    impB is BackupOutcome.Imported && !impB.isExternalSd
                )
                assertEquals("NewInternal", storeB.state.value.vehicleName)
            } finally {
                blockFlagCommit.set(false)
                releaseCommit.countDown()
                PrefsStore.flushPendingBackgroundCommits()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 11. PROTO-018: MbtilesReader requires INTEGER affinity on external tiles
    // -------------------------------------------------------------------------

    @Test
    fun proto018_mbtilesReaderRequiresIntegerAffinityOnExternalTilesAndEnforcesIndexSearch() {
        // 1. Typeless and non-INTEGER coordinate columns MUST be rejected
        assertFalse(
            "Typeless tiles table must be rejected to prevent SQLite full-table SCAN DoS",
            MbtilesReader.isValidExternalTilesTableSql("CREATE TABLE tiles (zoom_level, tile_column, tile_row, tile_data)")
        )
        assertFalse(
            "Typeless tiles table with PRIMARY KEY must still be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level, tile_column, tile_row, tile_data, PRIMARY KEY (zoom_level, tile_column, tile_row))"
            )
        )
        assertFalse(
            "TEXT-typed zoom_level must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level TEXT, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row))"
            )
        )
        assertFalse(
            "NUMERIC-typed tile_column must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column NUMERIC, tile_row INTEGER, tile_data BLOB)"
            )
        )
        assertFalse(
            "BLOB-typed tile_row must be rejected",
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row BLOB, tile_data BLOB)"
            )
        )

        // 2. Standard INTEGER / INT / BIGINT / SMALLINT affinities MUST pass (and non-tiles metadata/sqlite_stat1 unaffected)
        assertTrue(
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level INTEGER, tile_column INT, tile_row BIGINT, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row))"
            )
        )
        assertTrue(MbtilesReader.isValidExternalTilesTableSql("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)"))
        assertTrue(MbtilesReader.isValidExternalTilesTableSql("CREATE TABLE sqlite_stat1(tbl,idx,stat)"))

        // 3. Live SQLite EXPLAIN QUERY PLAN verification against MbtilesReader.TILE_LOOKUP_SQL
        val tempDir = Files.createTempDirectory("phase42-r1-proto018").toFile()
        try {
            val typelessDb = File(tempDir, "typeless_pk.mbtiles")
            DriverManager.getConnection("jdbc:sqlite:${typelessDb.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)")
                    st.execute("CREATE TABLE tiles (zoom_level, tile_column, tile_row, tile_data, PRIMARY KEY (zoom_level, tile_column, tile_row))")
                }
            }
            val typelessPlan = explainQueryPlan(typelessDb, MbtilesReader.TILE_LOOKUP_SQL).joinToString(" | ")
            assertTrue(
                "Sanity check: typeless tiles triggers SQLite SCAN tiles (got: $typelessPlan)",
                "SCAN tiles" in typelessPlan
            )
            assertFalse(
                "validateExternalMasterRows MUST reject typeless tiles DB even with PRIMARY KEY",
                MbtilesReader.validateExternalMasterRows(readSqliteMasterRows(typelessDb))
            )

            val typedDb = File(tempDir, "typed_pk.mbtiles")
            DriverManager.getConnection("jdbc:sqlite:${typedDb.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT)")
                    st.execute("CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row))")
                }
            }
            assertTrue(
                "validateExternalMasterRows MUST accept INTEGER-typed indexed tiles DB",
                MbtilesReader.validateExternalMasterRows(readSqliteMasterRows(typedDb))
            )
            val typedPlan = explainQueryPlan(typedDb, MbtilesReader.TILE_LOOKUP_SQL).joinToString(" | ")
            assertTrue(
                "INTEGER-typed tiles must execute indexed SEARCH (got: $typedPlan)",
                "SEARCH tiles" in typedPlan && "INDEX" in typedPlan && "SCAN tiles" !in typedPlan
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 12. HW-008: MainActivity.openNotificationListenerSettings guards low_ram
    // -------------------------------------------------------------------------

    @Test
    fun hw008_mainActivityOpenNotificationListenerSettingsGuardsLowRamDevice() {
        val resolver = MainActivity.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("resolveNotificationListenerSettingsAction") && it.parameterCount == 3
        }
        assertNotNull(
            "MainActivity.Companion must expose resolveNotificationListenerSettingsAction(isLowRamDevice, openListener, openGeneral)",
            resolver
        )
        resolver!!.isAccessible = true

        // 1. low_ram = true -> blocks settings launch and returns clear Russian notice mentioning low_ram
        var listenerCalls = 0
        var generalCalls = 0
        val lowRamRes = resolver.invoke(
            MainActivity.Companion,
            true,
            { listenerCalls++; true },
            { generalCalls++; true }
        )!!
        val isLaunched = lowRamRes.javaClass.getMethod("getLaunched")
        val isBlockedLowRam = lowRamRes.javaClass.getMethod("getBlockedLowRam")
        val getNotice = lowRamRes.javaClass.getMethod("getUserNoticeRu")
        assertEquals(0, listenerCalls)
        assertEquals(0, generalCalls)
        assertEquals(false, isLaunched.invoke(lowRamRes))
        assertEquals(true, isBlockedLowRam.invoke(lowRamRes))
        val notice = getNotice.invoke(lowRamRes) as? String
        assertNotNull("low_ram guard must provide Russian user notice", notice)
        assertTrue("Notice must mention low_ram limitation, got: $notice", "low_ram" in notice!!)

        // 2. low_ram = false & listener settings opens -> launches listener settings, no fallback, no notice
        val normalRes = resolver.invoke(
            MainActivity.Companion,
            false,
            { listenerCalls++; true },
            { generalCalls++; true }
        )!!
        assertEquals(1, listenerCalls)
        assertEquals(0, generalCalls)
        assertEquals(true, isLaunched.invoke(normalRes))
        assertEquals(false, isBlockedLowRam.invoke(normalRes))
        assertNull(getNotice.invoke(normalRes))

        // 3. low_ram = false & listener settings fails -> falls back to general settings
        val fallbackRes = resolver.invoke(
            MainActivity.Companion,
            false,
            { listenerCalls++; false },
            { generalCalls++; true }
        )!!
        assertEquals(2, listenerCalls)
        assertEquals(1, generalCalls)
        assertEquals(true, isLaunched.invoke(fallbackRes))
        assertEquals(false, isBlockedLowRam.invoke(fallbackRes))
        assertNull(getNotice.invoke(fallbackRes))

        // 4. MainActivity.openNotificationListenerSettings wires ActivityManager.isLowRamDevice()
        val mainActSrc = File(
            findRepoRoot(),
            "app/src/main/java/tools/hulauncher/MainActivity.kt"
        ).readText(StandardCharsets.UTF_8)
        val openFnSlice = mainActSrc.substringAfter("private fun openNotificationListenerSettings()").substringBefore("companion object")
        assertTrue("openNotificationListenerSettings must check isLowRamDevice", "isLowRamDevice" in openFnSlice)
        assertTrue(
            "openNotificationListenerSettings must call resolveNotificationListenerSettingsAction",
            "resolveNotificationListenerSettingsAction" in openFnSlice
        )
    }
}
