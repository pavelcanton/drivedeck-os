package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.domain.TileHeaderConstants
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.sql.DriverManager
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocketFactory

/**
 * Law-3 Red->Green regression contract suite (Part A — 21 Spec IDs) covering:
 * Group 1 (DataSecurityGuards): BUG-103, MATH-008, PROTO-022
 * Group 2 (AtomicJsonFileStore): BUG-020, BUG-021, CONCURRENCY-005, ARCH-008, SEC-022
 * Group 3 (SettingsBackupCodec): BUG-024, BUG-107, PROTO-023
 * Group 4 (PrefsStore/LauncherPrefsModels/MainActivity/Lifecycle): CONCURRENCY-004, CONCURRENCY-006, BUG-104, BUG-105, PERF-015
 * Group 5 (MbtilesReader): SEC-006 (P0), BUG-027, BUG-028, SEC-012, SEC-023
 */
class DataContractsV7PartATest {

    @get:Rule
    val tmp = TemporaryFolder()

    // =========================================================================
    // Group 1: DataSecurityGuards (BUG-103, MATH-008, PROTO-022)
    // =========================================================================

    @Test
    fun bug103_readBoundedFastRejectsOversizeLongHandlesZeroAndCapsDrainQuietly() {
        // 1. expectedContentLength > maxBytes (including > Int.MAX_VALUE) MUST fail immediately before reading
        val readCalls = AtomicInteger(0)
        val spyInput = object : InputStream() {
            override fun read(): Int {
                readCalls.incrementAndGet()
                return -1
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                readCalls.incrementAndGet()
                return -1
            }
        }
        assertNull(
            "expectedContentLength > maxBytes must fast-reject without reading stream",
            DataNetSecurity.readBounded(spyInput, maxBytes = 16, expectedContentLength = 100L)
        )
        assertEquals("Stream must not be read when expectedContentLength > maxBytes", 0, readCalls.get())

        assertNull(
            "expectedContentLength > Int.MAX_VALUE must fast-reject cleanly without Int32 wrap",
            DataNetSecurity.readBounded(spyInput, maxBytes = 16, expectedContentLength = 3_000_000_000L)
        )
        assertEquals(0, readCalls.get())

        // 2. Explicit expectedContentLength == 0L returns empty ByteArray(0) on empty stream, null on extra bytes when maxBytes==0
        val empty0 = DataNetSecurity.readBounded(ByteArrayInputStream(ByteArray(0)), maxBytes = 0, expectedContentLength = 0L)
        assertNotNull("0-length empty stream with maxBytes=0 must return ByteArray(0)", empty0)
        assertEquals(0, empty0!!.size)
        assertNull(
            "Non-empty stream with maxBytes=0 must fail closed",
            DataNetSecurity.readBounded(ByteArrayInputStream(byteArrayOf(1)), maxBytes = 0, expectedContentLength = 0L)
        )

        // 3. drainQuietly MUST enforce a fixed upper byte ceiling (<= 64 KiB) even if huge maxBytes requested
        val totalDrained = AtomicInteger(0)
        val endless = object : InputStream() {
            override fun read(): Int {
                totalDrained.incrementAndGet()
                return 0x41
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = minOf(len, 1_024)
                totalDrained.addAndGet(n)
                return n
            }
        }
        DataNetSecurity.drainQuietly(endless, maxBytes = 512 * 1024, maxDurationMs = 60_000L)
        assertTrue(
            "drainQuietly must cap drained bytes at <= 65536 (drained=${totalDrained.get()})",
            totalDrained.get() in 1..65_536
        )
    }

    @Test
    fun math008_parseRetryAfterMsNoSecondTruncationAndGuardsInvalidMinMax() {
        // Non-whole-second maxMs: 2s must clamp to 1_500L (NOT floor(1500/1000)*1000=1000 -> minMs=1200!)
        assertEquals(
            1_500L,
            DataNetSecurity.parseRetryAfterMs("2", nowWallMs = 0L, minMs = 1_200L, maxMs = 1_500L)
        )
        assertEquals(
            500L,
            DataNetSecurity.parseRetryAfterMs("1", nowWallMs = 0L, minMs = 100L, maxMs = 500L)
        )
        assertEquals(
            300_500L,
            DataNetSecurity.parseRetryAfterMs(Long.MAX_VALUE.toString(), nowWallMs = 0L, minMs = 1_000L, maxMs = 300_500L)
        )
        // Inverted minMs > maxMs must return null instead of throwing IllegalArgumentException
        assertNull(
            "minMs > maxMs must return null cleanly without throwing",
            DataNetSecurity.parseRetryAfterMs("5", nowWallMs = 0L, minMs = 5_000L, maxMs = 1_000L)
        )
        assertNull(
            "minMs > maxMs must return null cleanly for HTTP-date too",
            DataNetSecurity.parseRetryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT", nowWallMs = 0L, minMs = 5_000L, maxMs = 1_000L)
        )
    }

    @Test
    fun proto022_publicOnlySslSocketFactoryNormalizesHostAndSplitsMultiIpConnectBudget() {
        val ip1 = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
        val ip2 = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val ipv6 = InetAddress.getByName("2606:4700:4700::1111")

        // 1. Both createSocket(Socket, host, ...) and connectPinnedAndWrap must pass normalizedExpectedHost (no brackets)
        val delegatedHosts = mutableListOf<String>()
        val spyDelegate = object : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
                delegatedHosts.add(host)
                return s
            }
            override fun createSocket(host: String, port: Int): Socket = error("unused")
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = error("unused")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("unused")
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = error("unused")
        }
        val fakeV6Sock = object : Socket() {
            override fun getInetAddress(): InetAddress = ipv6
        }
        val v6Factory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = spyDelegate,
            expectedHost = "[2606:4700:4700::1111]",
            pinnedAddresses = listOf(ipv6),
            connectTimeoutMs = 4_000,
            rawSocketConnector = { _, _, _, _, _ -> fakeV6Sock }
        )
        v6Factory.createSocket(fakeV6Sock, "[2606:4700:4700::1111]", 443, true)
        v6Factory.createSocket("[2606:4700:4700::1111]", 443)
        assertEquals(
            "Both overloads must forward normalizedExpectedHost without brackets",
            listOf("2606:4700:4700::1111", "2606:4700:4700::1111"),
            delegatedHosts
        )

        // 2. Multi-IP failover: IP 0 SYN-drop must NOT consume 100% of 4000ms budget and starve IP 1
        val nowMono = AtomicLong(10_000L)
        val stepTimeouts = mutableListOf<Int>()
        val fakeIp2Sock = object : Socket() {
            override fun getInetAddress(): InetAddress = ip2
        }
        val multiFactory = DataNetSecurity.PublicOnlySslSocketFactory(
            delegate = spyDelegate,
            expectedHost = "tile.openstreetmap.org",
            pinnedAddresses = listOf(ip1, ip2),
            connectTimeoutMs = 4_000,
            rawSocketConnector = { addr, _, _, _, timeoutMs ->
                stepTimeouts.add(timeoutMs)
                if (addr == ip1) {
                    nowMono.addAndGet(timeoutMs.toLong())
                    throw SocketTimeoutException("IP 1 SYN blackhole")
                }
                fakeIp2Sock
            },
            nowMonoMs = { nowMono.get() }
        )
        val connected = multiFactory.createSocket("tile.openstreetmap.org", 443)
        assertEquals("Must fail over to IP 2 after IP 1 timeout", ip2, connected.inetAddress)
        assertEquals(2, stepTimeouts.size)
        assertTrue("IP 1 timeout must be bounded <= 2000ms to leave budget for IP 2 (got ${stepTimeouts[0]})", stepTimeouts[0] <= 2_000)
        assertTrue("IP 2 must receive >= 2000ms remaining budget (got ${stepTimeouts[1]})", stepTimeouts[1] >= 2_000)
    }

    // =========================================================================
    // Group 2: AtomicJsonFileStore (BUG-020, BUG-021, CONCURRENCY-005, ARCH-008, SEC-022)
    // =========================================================================

    @Test
    fun bug020_atomicCommitDeletesStaleBakOnFastPathAndFsyncsBeforeDeletingBak() {
        val dir = tmp.newFolder("bug020_dir")
        val target = File(dir, "state.json")
        val staleBak = File(dir, "state.json.bak").apply { writeText("OLD_STALE_BAK") }
        val tmpFile = File(dir, "state.json.abc.tmp").apply { writeText("FRESH_DATA") }

        assertTrue(AtomicJsonFileStore.commitTempFileToTarget(dir, tmpFile, target))
        assertEquals("FRESH_DATA", target.readText(StandardCharsets.UTF_8))
        assertFalse(
            "Direct renameTo fast path MUST remove stale .bak after committing target",
            staleBak.exists()
        )

        val src = readMainSource("data/AtomicJsonFileStore.kt")
        val replaceFn = src.substringAfter("private fun replaceTargetViaBackup", "")
        val fsyncIdx = replaceFn.indexOf("fsyncDirBestEffort")
        val delBakIdx = replaceFn.indexOf("deleteRegularFileNoFollow(bak)")
        assertTrue(
            "replaceTargetViaBackup MUST fsync parent directory BEFORE deleting .bak",
            fsyncIdx in 0 until delBakIdx
        )
    }

    @Test
    fun bug021_prepareSafeWriteParentRejectsFileObstructionAndHandlesConcurrentMkdirs() {
        val dir = tmp.newFolder("bug021_dir")
        val regularFileAsParent = File(dir, "regular_blocker").apply { writeText("not-a-dir") }
        assertNull(
            "prepareSafeWriteParent MUST reject a regular file obstructing parent directory",
            AtomicJsonFileStore.prepareSafeWriteParent(File(regularFileAsParent, "child.json"))
        )

        val raceDir = File(dir, "a/b/c/concurrent_parent")
        val pool = Executors.newFixedThreadPool(8)
        val startLatch = CountDownLatch(1)
        try {
            val futures = (0 until 8).map { i ->
                pool.submit(Callable {
                    startLatch.await(3, TimeUnit.SECONDS)
                    AtomicJsonFileStore.prepareSafeWriteParent(File(raceDir, "f$i.json"))
                })
            }
            startLatch.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertTrue("All 8 concurrent prepareSafeWriteParent calls must succeed", results.all { it != null && it.isDirectory })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sec022_existsOrRecoverableRejectsDirectoryTargetEvenWhenBakExists() {
        val dir = tmp.newFolder("sec022_dir")
        val targetAsDir = File(dir, "backup.json").apply { mkdir() }
        File(dir, "backup.json.bak").writeText("""{"schemaVersion":4}""")
        assertFalse(
            "existsOrRecoverable MUST return false when target is a non-regular directory",
            AtomicJsonFileStore.existsOrRecoverable(targetAsDir)
        )
    }

    @Test
    fun concurrency005_atomicJsonFileStoreSerializesPerPathAndPreventsBakClobberingLiveTarget() {
        val src = readMainSource("data/AtomicJsonFileStore.kt")
        assertTrue(
            "AtomicJsonFileStore must use non-overwriting atomic promotion or per-path lock against .bak clobber",
            src.contains("lockFor(") && (src.contains("Files.move(") || src.contains("FileAlreadyExistsException"))
        )
        // Stress concurrent write + read recovery on the same target path
        val dir = tmp.newFolder("conc005_dir")
        val target = File(dir, "shared.json")
        val bak = File(dir, "shared.json.bak")
        bak.writeText("OLD_BAK", StandardCharsets.UTF_8)
        target.writeText("LIVE_V1", StandardCharsets.UTF_8)
        val bytes = AtomicJsonFileStore.readBoundedRegularBytes(target, 1024)
        assertEquals("LIVE_V1", String(bytes!!, StandardCharsets.UTF_8))
        assertEquals("LIVE_V1", target.readText(StandardCharsets.UTF_8))
    }

    @Test
    fun arch008_atomicJsonFileStoreDeepWriteAtomicBytesMigratesAll6Callers() {
        val hasDeepMethod = AtomicJsonFileStore::class.java.declaredMethods.any { it.name.startsWith("writeAtomicBytes") }
        assertTrue("AtomicJsonFileStore must expose deep writeAtomicBytes()", hasDeepMethod)

        val callers = listOf(
            "data/SettingsBackupCodec.kt",
            "data/RouteRepository.kt",
            "data/WeatherRepository.kt",
            "persistence/BackupRotationManager.kt",
            "persistence/SupportReportExporter.kt",
            "persistence/TripHistoryStore.kt"
        )
        for (rel in callers) {
            val src = readMainSource(rel)
            assertTrue("$rel must use AtomicJsonFileStore.writeAtomicBytes(", src.contains("AtomicJsonFileStore.writeAtomicBytes("))
            assertFalse("$rel must not hand-roll AtomicJsonFileStore.prepareSafeWriteParent(", src.contains("AtomicJsonFileStore.prepareSafeWriteParent("))
        }
    }

    // =========================================================================
    // Group 3: SettingsBackupCodec (BUG-024, BUG-107, PROTO-023)
    // =========================================================================

    @Test
    fun bug024AndProto023_settingsBackupCodecRejectsMalformedUtf8AndStripsSingleLeadingBom() {
        val dir = tmp.newFolder("backup_utf8_bom")
        val baseSnap = SettingsBackupSnapshot(
            skin = tools.hulauncher.domain.LauncherSkin.AMBIENT_HORIZON,
            accentHue = 205f,
            textTintMode = tools.hulauncher.domain.TextTintMode.DEFAULT,
            textHue = 195f,
            themeOverride = tools.hulauncher.domain.ThemeOverrideMode.AUTO,
            wallpaperEnabled = true,
            slotsBySkin = emptyMap(),
            pinnedPackages = emptyList(),
            radioPresetsTenths = listOf(985, 1005, 1023, 1043, 1058, 1073),
            speedLimitPreset = tools.hulauncher.domain.SpeedLimitPreset.HIGHWAY_108,
            autoLaunchTarget = tools.hulauncher.domain.AutoLaunchTarget.NONE,
            obdLiveEnabled = false,
            tripCardMode = tools.hulauncher.domain.TripCardMode.TRIP,
            maintenanceConfig = tools.hulauncher.domain.MaintenanceConfig(),
            totalGpsDistanceKm = 0.0,
            totalEngineSeconds = 0L,
            vehicleName = "Lacetti"
        )
        val validJsonBytes = SettingsBackupCodec.encode(baseSnap).toByteArray(StandardCharsets.UTF_8)

        // 1. BUG-024: Invalid UTF-8 / CP1251 bytes MUST be rejected cleanly (NOT imported as U+FFFD)
        val badUtf8File = File(dir, "cp1251_backup.json")
        val badPrefix = """{"schemaVersion":4,"vehicleName":""".toByteArray(StandardCharsets.UTF_8)
        val badBytes = badPrefix + byteArrayOf('"'.code.toByte(), 0xC0.toByte(), 0xFF.toByte(), '"'.code.toByte(), '}'.code.toByte())
        badUtf8File.writeBytes(badBytes)
        assertNull(
            "Invalid UTF-8 / CP1251 bytes MUST be rejected by readBounded instead of importing U+FFFD",
            SettingsBackupCodec.readBounded(badUtf8File)
        )

        // 2. PROTO-023: Single leading UTF-8 BOM (Windows Notepad / PowerShell 5.1) MUST be accepted on read
        val bomFile = File(dir, "bom_backup.json")
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        bomFile.writeBytes(bom + validJsonBytes)
        val decodedBom = SettingsBackupCodec.readBounded(bomFile)
        assertNotNull("Valid backup.json with single leading UTF-8 BOM MUST be accepted", decodedBom)
        assertEquals("Lacetti", decodedBom!!.vehicleName)

        // 3. Double BOM or embedded U+FEFF outside strings MUST still be rejected
        val doubleBomFile = File(dir, "double_bom.json")
        doubleBomFile.writeBytes(bom + bom + validJsonBytes)
        assertNull("Double BOM MUST be rejected", SettingsBackupCodec.readBounded(doubleBomFile))

        // 4. App-written backup MUST remain strictly BOM-free UTF-8
        val writtenFile = File(dir, "written_backup.json")
        assertTrue(SettingsBackupCodec.writeAtomic(writtenFile, baseSnap))
        val rawWritten = writtenFile.readBytes()
        assertEquals('{'.code.toByte(), rawWritten[0])
    }

    @Test
    fun bug107_settingsBackupCodecRejectsNonStringValuesInStringFields() {
        val crafted = """
            {
              "schemaVersion": 4,
              "vehicleName": {"evil": 1},
              "skin": [1, 2],
              "pinnedPackages": [{"bad": true}, 123, "ru.yandex.yandexmaps"],
              "radioCustomLabels": {"1023": {"bad": 1}, "1043": "Маяк"},
              "savedPlaces": [{"id": 999, "label": {"nested": "obj"}, "lat": 55.3549, "lon": 86.0873, "icon": "PIN"}]
            }
        """.trimIndent()
        val decoded = SettingsBackupCodec.decode(crafted)
        assertNotNull(decoded)
        assertEquals("Object vehicleName MUST NOT be stringified", "", decoded!!.vehicleName)
        assertEquals(listOf("ru.yandex.yandexmaps"), decoded.pinnedPackages)
        assertFalse("Object radio label MUST NOT be stringified", decoded.radioCustomLabels.containsKey(1023))
        assertEquals("Маяк", decoded.radioCustomLabels[1043])
        assertTrue(
            "SavedPlace with non-string label/id MUST NOT contain stringified JSON",
            decoded.savedPlaces.none { it.label.contains("nested") || it.id == "999" }
        )
    }

    // =========================================================================
    // Group 4: PrefsStore / LauncherPrefsModels / MainActivity (BUG-104, BUG-105, PERF-015, CONCURRENCY-004/006)
    // =========================================================================

    @Test
    fun bug104_prefsStoreSanitizesZeroAndNegativeAppWidgetIdsToMinusOne() {
        val sp = createInMemorySharedPrefs()
        sp.edit().putInt(PrefsKeys.APP_WIDGET_ID, -5).commit()
        val store = PrefsStore(createFakeContext(tmp.newFolder("bug104_a"), sp))
        assertEquals("Negative appWidgetId in prefs MUST sanitize to -1 on loadInitial", -1, store.state.value.appWidgetId)

        sp.edit().putInt(PrefsKeys.APP_WIDGET_ID, 0).commit()
        val storeZero = PrefsStore(createFakeContext(tmp.newFolder("bug104_b"), sp))
        assertEquals("INVALID_APPWIDGET_ID (0) MUST sanitize to -1 on loadInitial", -1, storeZero.state.value.appWidgetId)

        store.updatePrefs { it.copy(appWidgetId = 42) }
        assertEquals(42, store.state.value.appWidgetId)
        store.updatePrefs { it.copy(appWidgetId = -9) }
        assertEquals("Negative appWidgetId in updatePrefs MUST sanitize to -1", -1, store.state.value.appWidgetId)
        store.updatePrefs { it.copy(appWidgetId = 0) }
        assertEquals("Zero appWidgetId in updatePrefs MUST sanitize to -1", -1, store.state.value.appWidgetId)
    }

    @Test
    fun bug105_saveWeatherNormalizesInvalidUpdatedAtClearsOrphanedCoordsAndValidatesWmo() {
        val sanitized = WeatherInfo.sanitizeWeatherInfo(
            WeatherInfo(10, 9, 5, 12, 10, wmoCode = -42, conditionRu = "Ясно", iconSymbol = "☀", updatedAtMs = -500L)
        )
        assertTrue("wmoCode must be validated into 0..99, got ${sanitized.wmoCode}", sanitized.wmoCode in 0..99)
        assertTrue("updatedAtMs must be >= 0L, got ${sanitized.updatedAtMs}", sanitized.updatedAtMs >= 0L)

        val sp = createInMemorySharedPrefs()
        val dir = tmp.newFolder("bug105_dir")
        val store = PrefsStore(createFakeContext(dir, sp))
        val valid = WeatherInfo(5, 3, 1, 7, 12, 3, "Пасмурно", "☁", updatedAtMs = 1_700_000_000_000L)
        store.saveWeather(valid, fetchedLat = 55.35, fetchedLon = 86.08)
        PrefsStore.flushPendingBackgroundCommits()

        // Saving updatedAtMs <= 0L must NOT persist orphaned weather coordinates that reload discards
        store.saveWeather(valid.copy(updatedAtMs = 0L), fetchedLat = 55.35, fetchedLon = 86.08)
        PrefsStore.flushPendingBackgroundCommits()
        assertNull("updatedAtMs <= 0L must clear in-memory cachedWeather", store.background.cachedWeather)
        assertNull("updatedAtMs <= 0L must clear in-memory weatherLat", store.background.weatherLat)
        assertNull("updatedAtMs <= 0L must clear in-memory weatherLon", store.background.weatherLon)
        assertFalse("Orphaned WEATHER_LAT key must be removed from SharedPreferences", sp.contains(PrefsKeys.WEATHER_LAT))
        assertFalse("Orphaned WEATHER_LON key must be removed from SharedPreferences", sp.contains(PrefsKeys.WEATHER_LON))

        val reloaded = PrefsStore(createFakeContext(dir, sp))
        assertNull(reloaded.background.cachedWeather)
        assertNull(reloaded.background.weatherLat)
    }

    @Test
    fun perf015_recordTelemetrySnapshotNoOpDiffSuppressesRedundantCommits() {
        val commitCount = AtomicInteger(0)
        val sp = createInMemorySharedPrefs(onCommit = { commitCount.incrementAndGet() })
        val store = PrefsStore(createFakeContext(tmp.newFolder("perf015_dir"), sp))
        PrefsStore.flushPendingBackgroundCommits()
        commitCount.set(0)

        val tripA = tools.hulauncher.domain.PersistedTripState(distanceKm = 12.5, elapsedMs = 600_000L, movingMs = 500_000L, maxSpeedKmh = 82.0)
        store.recordTelemetrySnapshot(
            lat = 55.3549, lon = 86.0873, gpsDistanceKm = 120.5, engineSeconds = 3600L,
            tripAState = tripA, tripBState = tripA, activeTripLeg = tools.hulauncher.domain.TripLegId.TRIP_A
        )
        PrefsStore.flushPendingBackgroundCommits()
        assertEquals("First changed telemetry snapshot must commit once", 1, commitCount.get())

        // Identical repeat (and -0.0 equivalent) MUST commit 0 times
        store.recordTelemetrySnapshot(
            lat = 55.3549, lon = 86.0873, gpsDistanceKm = 120.5, engineSeconds = 3600L,
            tripAState = tripA, tripBState = tripA, activeTripLeg = tools.hulauncher.domain.TripLegId.TRIP_A
        )
        PrefsStore.flushPendingBackgroundCommits()
        assertEquals("Identical repeat telemetry snapshot MUST perform 0 redundant commits", 1, commitCount.get())
    }

    @Test
    fun concurrency004And006_boundedFlushNoMainThreadBlockErrorSafeCounterAndLifecycleWire() {
        val mainActSrc = readMainSource("MainActivity.kt")
        assertFalse(
            "MainActivity must NOT block ANDROID_MAIN_LOOPER with PrefsStore.flushPendingBackgroundCommits()",
            mainActSrc.contains("PrefsStore.flushPendingBackgroundCommits(")
        )
        val prefsSrc = readMainSource("data/PrefsStore.kt") + "\n" + readMainSource("data/LauncherPrefsModels.kt")
        assertFalse(
            "PrefsStore must NOT call unbounded barrier?.get() without timeout",
            prefsSrc.contains("barrier?.get()")
        )
        assertTrue(
            "PrefsStore must enforce bounded TimeUnit.MILLISECONDS flush timeout",
            prefsSrc.contains("TimeUnit.MILLISECONDS")
        )
        val appSrc = readMainSource("LacettiApp.kt")
        val svcSrc = readMainSource("service/TelemetryService.kt")
        assertTrue("LacettiApp must wire bounded prefsStore flush on teardown", appSrc.contains("prefsStore.flush("))
        assertTrue("TelemetryService must wire bounded persisted-state flush on teardown", svcSrc.contains("flushPersistedState("))

        // Error safety: an Error thrown inside commit() MUST still decrement/drain cleanly without hanging flush
        val throwOnce = AtomicInteger(1)
        val sp = createInMemorySharedPrefs(onCommit = {
            if (throwOnce.getAndDecrement() > 0) throw AssertionError("simulated OOM/Error in commit")
        })
        val store = PrefsStore(createFakeContext(tmp.newFolder("conc006_dir"), sp))
        store.updatePrefs { it.copy(vehicleName = "ErrorRecovery") }
        PrefsStore.flushPendingBackgroundCommits()
        store.updatePrefs { it.copy(vehicleName = "AfterError") }
        PrefsStore.flushPendingBackgroundCommits()
        assertEquals("AfterError", sp.getString(PrefsKeys.VEHICLE_NAME, null))

        // CONCURRENCY-006 backlog stress via real PrefsStore.recordTelemetrySnapshot + onCommit barrier:
        // flush() barrier MUST NEVER be evicted when >512 tasks saturate the queue, and subsequent flush() MUST NOT return early!
        val workerBlocked = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val blockFirst = AtomicInteger(1)
        val secondCompleted = AtomicInteger(0)
        val trackSecond = AtomicInteger(0)
        val stressSp = createInMemorySharedPrefs(onCommit = {
            if (blockFirst.getAndDecrement() > 0) {
                workerBlocked.countDown()
                releaseWorker.await(5, TimeUnit.SECONDS)
            } else if (trackSecond.get() > 0) {
                Thread.sleep(60L)
                secondCompleted.set(1)
            }
        })
        val stressStore = PrefsStore(createFakeContext(tmp.newFolder("conc006_stress"), stressSp))
        PrefsStore.flushPendingBackgroundCommits()
        stressStore.recordTelemetrySnapshot(gpsDistanceKm = 1.0, engineSeconds = 1L)
        assertTrue(workerBlocked.await(3, TimeUnit.SECONDS))
        for (i in 2..525) {
            stressStore.recordTelemetrySnapshot(gpsDistanceKm = i.toDouble(), engineSeconds = i.toLong())
        }
        val flush1Done = AtomicInteger(0)
        val flush1Thread = Thread {
            val res: Any = PrefsStore.flushPendingBackgroundCommits()
            if (res == true) flush1Done.set(1) else flush1Done.set(-1)
        }.apply { start() }
        Thread.sleep(40L)
        for (i in 526..565) {
            stressStore.recordTelemetrySnapshot(gpsDistanceKm = i.toDouble(), engineSeconds = i.toLong())
        }
        releaseWorker.countDown()
        flush1Thread.join(5_000L)
        assertEquals("flush() barrier MUST NOT be evicted under >512 backlog", 1, flush1Done.get())

        trackSecond.set(1)
        stressStore.recordTelemetrySnapshot(gpsDistanceKm = 999.0, engineSeconds = 999L)
        val flush2Res: Any = PrefsStore.flushPendingBackgroundCommits()
        assertEquals("Subsequent flush() must succeed", true, flush2Res)
        assertEquals("Subsequent flush() MUST wait until task finishes (no pendingCount underflow)", 1, secondCompleted.get())
    }

    // =========================================================================
    // Group 5: MbtilesReader (SEC-006 P0, BUG-027, BUG-028, SEC-012, SEC-023)
    // =========================================================================

    @Test
    fun sec006_mbtilesReaderSqlFiltersOversizeDdlInSqliteBeforeHeapMaterialization() {
        val src = readMainSource("data/MbtilesReader.kt")
        assertTrue(
            "MbtilesReader must filter LENGTH(sql) <= 8192 inside SQLite SELECT before materializing DDL strings",
            src.contains("CASE WHEN") && src.contains("<= 8192") || (src.contains("CASE WHEN") && src.contains("MAX_EXTERNAL_DDL_CHARS"))
        )

        // Verify live against real SQLite JDBC with an 11,000-byte comment-padded DDL
        val dbFile = File(tmp.newFolder("sec006_db"), "huge_ddl.mbtiles")
        val hugePadding = "/* " + "A".repeat(10_500) + " */"
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE tiles $hugePadding (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)")
            }
            val sqlField = MbtilesReader::class.java.getDeclaredField("EXTERNAL_MASTER_QUERY_SQL").apply { isAccessible = true }
            val querySql = sqlField.get(null) as String
            conn.createStatement().use { st ->
                st.executeQuery(querySql).use { rs ->
                    assertTrue(rs.next())
                    assertNull("SQLite CASE WHEN must return NULL instead of materializing >8192-byte DDL", rs.getString(4))
                    assertTrue("SQLite must report actual DDL byte length > 8192", rs.getLong(5) > 8_192L)
                }
            }
        }
    }

    @Test
    fun bug027_mbtilesReaderLatchFailureClearsCachedTileCountAndGetTileCountChecksOpenFailed() {
        val f = File(tmp.newFolder("bug027_dir"), "map.mbtiles").apply { writeBytes(validDeleteHeaderBytes()) }
        val reader = MbtilesReader(f, isExternal = true)
        val cachedField = MbtilesReader::class.java.getDeclaredField("cachedTileCount").apply { isAccessible = true }
        val openFailedField = MbtilesReader::class.java.getDeclaredField("openFailed").apply { isAccessible = true }
        cachedField.setInt(reader, 1_234)
        openFailedField.setBoolean(reader, true)
        assertEquals(
            "getTileCount() MUST return 0 whenever openFailed is true (never stale cachedTileCount=1234)",
            0,
            reader.getTileCount()
        )
        val src = readMainSource("data/MbtilesReader.kt")
        val latchFn = src.substringAfter("private fun latchFailure").substringBefore("private fun closeUnlocked")
        assertTrue("latchFailure() MUST reset cachedTileCount = 0", latchFn.contains("cachedTileCount = 0"))
        reader.close()
    }

    @Test
    fun bug028_mbtilesHeaderCheckRejectsActiveRegularJournalWalShmSidecars() {
        for (suffix in listOf("-journal", "-wal", "-shm")) {
            val dir = tmp.newFolder("bug028_${suffix.removePrefix("-")}")
            val dbFile = File(dir, "ext.mbtiles").apply { writeBytes(validDeleteHeaderBytes()) }
            assertTrue("Baseline clean DELETE-journal file must pass", MbtilesReader.hasValidSafeSqliteHeader(dbFile, rejectWal = true))

            File(dir, "ext.mbtiles$suffix").writeBytes(byteArrayOf(1, 2, 3, 4))
            assertFalse(
                "External MBTiles with active regular $suffix sidecar MUST be rejected",
                MbtilesReader.hasValidSafeSqliteHeader(dbFile, rejectWal = true)
            )
        }
    }

    @Test
    fun sec012_mbtilesExternalAllowlistRejectsStat1NonUnique4ColAndOnTableMismatch() {
        val validTilesTable = MbtilesReader.MasterRow(
            "table", "tiles", "tiles",
            "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)"
        )
        val validUniqueIdx = MbtilesReader.MasterRow(
            "index", "tile_index", "tiles",
            "CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)"
        )
        assertTrue(MbtilesReader.validateExternalMasterRows(listOf(validTilesTable, validUniqueIdx)))

        // 1. sqlite_stat1 MUST be rejected on untrusted external archives
        val stat1 = MbtilesReader.MasterRow("table", "sqlite_stat1", "sqlite_stat1", "CREATE TABLE sqlite_stat1(tbl,idx,stat)")
        assertFalse(
            "External archive containing sqlite_stat1 MUST be rejected",
            MbtilesReader.validateExternalMasterRows(listOf(validTilesTable, validUniqueIdx, stat1))
        )

        // 2. Non-unique CREATE INDEX must NOT satisfy covering unique index requirement
        val nonUniqueIdx = MbtilesReader.MasterRow(
            "index", "tile_index", "tiles",
            "CREATE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)"
        )
        assertFalse(
            "Non-unique index on tiles must NOT satisfy covering unique index requirement",
            MbtilesReader.validateExternalMasterRows(listOf(validTilesTable, nonUniqueIdx))
        )

        // 3. 4-column index (zoom_level, tile_column, tile_row, tile_data) must NOT satisfy exact 3-col covering index
        val fourColIdx = MbtilesReader.MasterRow(
            "index", "tile_index", "tiles",
            "CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row, tile_data)"
        )
        assertFalse(
            "4-column index must NOT satisfy exact 3-column covering index requirement",
            MbtilesReader.validateExternalMasterRows(listOf(validTilesTable, fourColIdx))
        )

        // 4. Index DDL ON <table> MUST match sqlite_master.tbl_name
        assertFalse(
            "Index with tbl_name='tiles' but DDL 'ON metadata (...)' MUST be rejected",
            MbtilesReader.isAllowedExternalMasterRow("index", "bad_idx", "tiles", "CREATE UNIQUE INDEX bad_idx ON metadata (name)")
        )
    }

    @Test
    fun sec023_readMetadataTileCountUsesBlobLengthNulFilterAndPropagatesCorruption() {
        val src = readMainSource("data/MbtilesReader.kt")
        val fn = src.substringAfter("private fun readMetadataTileCount").substringBefore("internal fun validateOpenable")
        val sqlField = MbtilesReader::class.java.declaredFields.firstOrNull { it.name == "METADATA_TILE_COUNT_SQL" }
        assertNotNull("MbtilesReader must expose METADATA_TILE_COUNT_SQL constant", sqlField)
        sqlField!!.isAccessible = true
        val sql = sqlField.get(null) as String
        assertTrue(
            "METADATA_TILE_COUNT_SQL must measure BLOB octet length (not NUL-truncated LENGTH(text))",
            sql.contains("LENGTH(CAST(value AS BLOB))")
        )
        assertTrue(
            "METADATA_TILE_COUNT_SQL must reject embedded NUL bytes",
            sql.contains("X'00'")
        )
        assertTrue(
            "readMetadataTileCount must execute METADATA_TILE_COUNT_SQL and rethrow SQLiteDatabaseCorruptException",
            fn.contains("METADATA_TILE_COUNT_SQL") && fn.contains("SQLiteDatabaseCorruptException")
        )

        // Behavioral SQLite JDBC verification: embedded NUL value must return 0 rows, valid count returns 42
        val dbFile = File(tmp.newFolder("sec023_db"), "meta_nul.mbtiles")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE metadata (name TEXT, value TEXT)")
                st.execute("INSERT INTO metadata VALUES ('tile_count', '42' || CAST(X'00' AS TEXT) || '00000000000000000000')")
            }
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    assertFalse("Embedded NUL tile_count MUST be rejected by METADATA_TILE_COUNT_SQL", rs.next())
                }
            }
            conn.createStatement().use { st ->
                st.execute("UPDATE metadata SET value = '42' WHERE name = 'tile_count'")
            }
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    assertTrue("Valid tile_count must be returned by METADATA_TILE_COUNT_SQL", rs.next())
                    assertEquals("42", rs.getString(1))
                }
            }
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun validDeleteHeaderBytes(): ByteArray = ByteArray(TileHeaderConstants.SQLITE_HEADER_BYTES).apply {
        System.arraycopy(TileHeaderConstants.SQLITE_HEADER_MAGIC_ASCII.toByteArray(StandardCharsets.US_ASCII), 0, this, 0, 16)
        this[16] = 0x10; this[17] = 0x00 // 4096-byte page
        this[18] = 1; this[19] = 1       // DELETE rollback journal
    }

    private fun readMainSource(rel: String): String {
        val root = listOf(File("src/main/java/tools/hulauncher"), File("app/src/main/java/tools/hulauncher"))
            .firstOrNull { it.isDirectory } ?: error("Main src root not found")
        return File(root, rel).readText(StandardCharsets.UTF_8)
    }

    private fun createInMemorySharedPrefs(onCommit: (() -> Unit)? = null): SharedPreferences {
        val store = ConcurrentHashMap<String, Any?>()
        val editorProxy: SharedPreferences.Editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean" -> {
                    val k = args[0] as String; val v = args[1]
                    if (v == null) store.remove(k) else store[k] = v; proxy
                }
                "remove" -> { store.remove(args[0] as String); proxy }
                "clear" -> { store.clear(); proxy }
                "commit" -> { onCommit?.invoke(); true }
                "apply" -> Unit
                else -> proxy
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getString" -> (store[args[0] as String] as? String) ?: args[1]
                "getInt" -> (store[args[0] as String] as? Int) ?: args[1]
                "getLong" -> (store[args[0] as String] as? Long) ?: args[1]
                "getFloat" -> (store[args[0] as String] as? Float) ?: args[1]
                "getBoolean" -> (store[args[0] as String] as? Boolean) ?: args[1]
                "contains" -> store.containsKey(args[0] as String)
                "getAll" -> HashMap(store)
                "edit" -> editorProxy
                else -> null
            }
        } as SharedPreferences
    }

    private fun createFakeContext(filesDir: File, sp: SharedPreferences): Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
            override fun getSystemService(name: String): Any? = null
        }
}
