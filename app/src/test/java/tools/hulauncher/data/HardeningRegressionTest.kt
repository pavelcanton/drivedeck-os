package tools.hulauncher.data

import android.app.Notification
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.BackupOutcome
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.OsmTileHttpClient
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.data.TileDiskCache
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.MediaNotificationListener
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.RadioServiceCommand
import tools.hulauncher.service.RadioSyncBroadcast
import tools.hulauncher.service.TelemetryService
import tools.hulauncher.service.TransportControlsDelegate
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class HardeningRegressionTest {

    // =========================================================================
    // Pure-JVM Thread-Safe SharedPreferences & Context Harness for PrefsStore
    // =========================================================================

    private data class PrefsTransaction(
        val isCommit: Boolean,
        val threadName: String,
        val writtenKeys: Set<String>,
        val valuesSnapshot: Map<String, Any?>
    )

    private class RecordingSharedPreferences(
        private val yieldOnCommit: Boolean = false
    ) : SharedPreferences {
        private val lock = ReentrantLock()
        private val commitCondition = lock.newCondition()
        private val store = LinkedHashMap<String, Any?>()
        val transactions = ArrayList<PrefsTransaction>()
        private var commitCount = 0

        fun awaitCommitsAtLeast(target: Int, timeoutMs: Long = 5_000L): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            lock.withLock {
                while (commitCount < target) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0L) return false
                    commitCondition.awaitNanos(remaining)
                }
                return true
            }
        }

        fun snapshotTransactions(): List<PrefsTransaction> = lock.withLock { transactions.toList() }

        fun currentCommitCount(): Int = lock.withLock { commitCount }

        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(store) }

        override fun getString(key: String?, defValue: String?): String? = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? String ?: defValue)
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = lock.withLock {
            if (key == null || !store.containsKey(key)) defValues else (store[key] as? Set<String>)?.toMutableSet() ?: defValues
        }

        override fun getInt(key: String?, defValue: Int): Int = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? Int ?: defValue)
        }

        override fun getLong(key: String?, defValue: Long): Long = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? Long ?: defValue)
        }

        override fun getFloat(key: String?, defValue: Float): Float = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? Float ?: defValue)
        }

        override fun getBoolean(key: String?, defValue: Boolean): Boolean = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? Boolean ?: defValue)
        }

        override fun contains(key: String?): Boolean = lock.withLock {
            key != null && store.containsKey(key)
        }

        override fun edit(): SharedPreferences.Editor = RecordingEditor()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class RecordingEditor : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (value == null) removals += key else { pending[key] = value; removals -= key }
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (values == null) removals += key else { pending[key] = values.toSet(); removals -= key }
                }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) { pending[key] = value; removals -= key }
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) { pending[key] = value; removals -= key }
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) { pending[key] = value; removals -= key }
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) { pending[key] = value; removals -= key }
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) { pending.remove(key); removals += key }
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
                pending.clear()
                removals.clear()
            }

            override fun commit(): Boolean {
                if (yieldOnCommit) Thread.yield()
                flush(isCommit = true)
                return true
            }

            override fun apply() {
                flush(isCommit = false)
            }

            private fun flush(isCommit: Boolean) {
                lock.withLock {
                    if (clearAll) store.clear()
                    for (k in removals) store.remove(k)
                    for ((k, v) in pending) store[k] = v
                    val written = LinkedHashSet<String>(pending.keys.size + removals.size).apply {
                        addAll(pending.keys)
                        addAll(removals)
                    }
                    transactions += PrefsTransaction(
                        isCommit = isCommit,
                        threadName = Thread.currentThread().name,
                        writtenKeys = written,
                        valuesSnapshot = LinkedHashMap(pending)
                    )
                    if (isCommit) {
                        commitCount++
                        commitCondition.signalAll()
                    }
                }
            }
        }
    }

    private class FakePrefsContext(
        private val prefs: SharedPreferences,
        private val filesRoot: File
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getFilesDir(): File = filesRoot
        override fun getCacheDir(): File = filesRoot
    }

    // =========================================================================
    // 1. SettingsBackupCodec v1/v2/v3 Security & 100-Config Round-Trip Fuzzer
    // =========================================================================

    @Test
    fun settingsBackupCodecV3Lossless100ConfigRandomizedRoundTripFuzzer() {
        val rng = Random(20261128L)
        val tempDir = Files.createTempDirectory("lacetti-backup-fuzz").toFile()
        try {
            val target = File(tempDir, "hulauncher/backup.json")
            val validPkgPool = listOf(
                "ru.yandex.yandexmaps",
                "ru.yandex.music",
                "com.zjinnova.zlink",
                "com.ovz.carscanner.rustore",
                "com.autochips.bluetooth",
                "com.acloud.stub.extradio",
                "com.spotify.music",
                "ru.dublgis.dgismobile",
                "com.vkontakte.android",
                "org.prowl.torque"
            )
            val vehicleNames = listOf(
                "",
                "Lacetti J200",
                "Chevrolet Lacetti 1.6",
                "Лачетти 2008 Сибирь",
                "A".repeat(LauncherPrefs.MAX_VEHICLE_NAME_LEN)
            )
            val customLabelWords = listOf("Маяк", "Вести FM", "NRJ", "DFM", "Наше", "Ретро FM", "Пи FM", "Хит FM")

            // Track coverage of EVERY enum across all 100 iterations to prove full enum coverage
            val seenSkins = HashSet<LauncherSkin>()
            val seenTextTint = HashSet<TextTintMode>()
            val seenThemeOverride = HashSet<ThemeOverrideMode>()
            val seenSpeedLimit = HashSet<SpeedLimitPreset>()
            val seenAutoLaunch = HashSet<AutoLaunchTarget>()
            val seenTripMode = HashSet<TripCardMode>()
            val seenSpeedSource = HashSet<SpeedSource>()
            val seenSpeedoSub = HashSet<SpeedoSubMetric>()
            val seenWeatherDetail = HashSet<WeatherDetailMode>()
            val seenObdMetrics = HashSet<ObdMetricKind>()
            val seenTripCells = HashSet<TripCellKind>()
            val seenQuickActions = HashSet<QuickActionKind>()

            repeat(100) { iter ->
                val skin = LauncherSkin.entries[iter % LauncherSkin.entries.size]
                val textTint = TextTintMode.entries[iter % TextTintMode.entries.size]
                val themeOverride = ThemeOverrideMode.entries[iter % ThemeOverrideMode.entries.size]
                val speedLimit = SpeedLimitPreset.entries[iter % SpeedLimitPreset.entries.size]
                val autoLaunch = AutoLaunchTarget.entries[iter % AutoLaunchTarget.entries.size]
                val tripMode = TripCardMode.entries[iter % TripCardMode.entries.size]
                val speedSource = SpeedSource.entries[iter % SpeedSource.entries.size]
                val speedoSub = SpeedoSubMetric.entries[iter % SpeedoSubMetric.entries.size]
                val weatherDetail = WeatherDetailMode.entries[iter % WeatherDetailMode.entries.size]

                val obdSlots = ObdMetricKind.entries.shuffled(rng).take(WidgetPrefs.OBD_GAUGE_SLOT_COUNT)
                val stripSlots = ObdMetricKind.entries.shuffled(rng).take(WidgetPrefs.TRIP_OBD_STRIP_SLOT_COUNT)
                val tripCells = TripCellKind.entries.shuffled(rng).take(WidgetPrefs.TRIP_CELL_COUNT)
                val quickSlots = QuickActionKind.entries.shuffled(rng).take(WidgetPrefs.QUICK_ACTION_SLOT_COUNT)

                seenSkins += skin; seenTextTint += textTint; seenThemeOverride += themeOverride
                seenSpeedLimit += speedLimit; seenAutoLaunch += autoLaunch; seenTripMode += tripMode
                seenSpeedSource += speedSource; seenSpeedoSub += speedoSub; seenWeatherDetail += weatherDetail
                seenObdMetrics += obdSlots; seenObdMetrics += stripSlots; seenTripCells += tripCells; seenQuickActions += quickSlots

                val slotsBySkin = LauncherSkin.entries.associateWith { s ->
                    WidgetType.entries.shuffled(rng).map { wt ->
                        WidgetSlotConfig(wt, visible = rng.nextBoolean(), size = WidgetSize.entries[rng.nextInt(WidgetSize.entries.size)])
                    }
                }
                val pinned = validPkgPool.shuffled(rng).take(rng.nextInt(9)) // 0..8
                val presets = List(4) { 875 + rng.nextInt(206) }
                val labelsCount = rng.nextInt(KemerovoFmDirectory.MAX_CUSTOM_LABELS + 1)
                val customLabels = LinkedHashMap<Int, String>().apply {
                    repeat(labelsCount) { k ->
                        put(875 + k * 10, "${customLabelWords[k % customLabelWords.size]}${k % 10}")
                    }
                }
                val odoBase = (rng.nextInt(500_000) + rng.nextInt(100) / 100.0)
                val gpsDist = (rng.nextInt(200_000) + rng.nextInt(100) / 100.0)
                val engineSec = rng.nextInt(5_000_000).toLong()
                val osagoDay = if (iter % 3 == 0) 0L else MaintenanceConfig.MIN_OSAGO_EPOCH_DAY + rng.nextInt(25_000).toLong()

                val snapshot = SettingsBackupSnapshot(
                    skin = skin,
                    accentHue = (rng.nextInt(3590) / 10f),
                    textTintMode = textTint,
                    textHue = (rng.nextInt(3590) / 10f),
                    themeOverride = themeOverride,
                    wallpaperEnabled = rng.nextBoolean(),
                    slotsBySkin = slotsBySkin,
                    pinnedPackages = pinned,
                    radioPresetsTenths = presets,
                    speedLimitPreset = speedLimit,
                    autoLaunchTarget = autoLaunch,
                    obdLiveEnabled = rng.nextBoolean(),
                    tripCardMode = tripMode,
                    maintenanceConfig = MaintenanceConfig(
                        odometerBaseKm = odoBase,
                        serviceIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM + rng.nextInt(MaintenanceConfig.MAX_INTERVAL_KM - MaintenanceConfig.MIN_INTERVAL_KM + 1),
                        serviceIntervalHours = MaintenanceConfig.MIN_INTERVAL_HOURS + rng.nextInt(MaintenanceConfig.MAX_INTERVAL_HOURS - MaintenanceConfig.MIN_INTERVAL_HOURS + 1),
                        serviceStartOdoKm = rng.nextInt(400_000).toDouble(),
                        serviceStartEngineSec = rng.nextInt(4_000_000).toLong(),
                        grmIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM + rng.nextInt(150_000),
                        grmStartOdoKm = rng.nextInt(400_000).toDouble(),
                        plugsIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM + rng.nextInt(100_000),
                        plugsStartOdoKm = rng.nextInt(400_000).toDouble(),
                        brakeFluidIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM + rng.nextInt(100_000),
                        brakeFluidStartOdoKm = rng.nextInt(400_000).toDouble(),
                        osagoExpiryEpochDay = osagoDay
                    ),
                    totalGpsDistanceKm = gpsDist,
                    totalEngineSeconds = engineSec,
                    warmupChimeEnabled = rng.nextBoolean(),
                    autoBrightness = AutoBrightnessConfig(
                        enabled = rng.nextBoolean(),
                        dayPercent = AutoBrightnessConfig.MIN_PERCENT + rng.nextInt(91),
                        nightPercent = AutoBrightnessConfig.MIN_PERCENT + rng.nextInt(91)
                    ),
                    radioCustomLabels = customLabels,
                    widgetPrefs = WidgetMetricsEngine.sanitize(
                        WidgetPrefs(
                            obdGaugeSlots = obdSlots,
                            tripObdStripSlots = stripSlots,
                            tripCells = tripCells,
                            speedSource = speedSource,
                            speedoSubMetric = speedoSub,
                            quickActionSlots = quickSlots,
                            weatherDetailMode = weatherDetail
                        )
                    ),
                    vehicleName = vehicleNames[iter % vehicleNames.size]
                )

                // Full atomic file write + bounded read round-trip (verifying schemaVersion == 4)
                val encoded = SettingsBackupCodec.encode(snapshot)
                assertEquals(4, JSONObject(encoded).getInt("schemaVersion"))
                assertTrue("Iter $iter writeAtomic failed", SettingsBackupCodec.writeAtomic(target, snapshot))
                assertFalse("Iter $iter left stale .tmp", File(target.parentFile, "${target.name}.tmp").exists())
                assertFalse("Iter $iter left stale .bak", File(target.parentFile, "${target.name}.bak").exists())

                val restored = SettingsBackupCodec.readBounded(target)
                assertNotNull("Iter $iter readBounded returned null", restored)
                assertEquals("Iter $iter lossless round-trip mismatch", snapshot, restored)
            }

            // Confirm 100% enum coverage across the fuzzer run
            assertEquals(LauncherSkin.entries.toSet(), seenSkins)
            assertEquals(TextTintMode.entries.toSet(), seenTextTint)
            assertEquals(ThemeOverrideMode.entries.toSet(), seenThemeOverride)
            assertEquals(SpeedLimitPreset.entries.toSet(), seenSpeedLimit)
            assertEquals(AutoLaunchTarget.entries.toSet(), seenAutoLaunch)
            assertEquals(TripCardMode.entries.toSet(), seenTripMode)
            assertEquals(SpeedSource.entries.toSet(), seenSpeedSource)
            assertEquals(SpeedoSubMetric.entries.toSet(), seenSpeedoSub)
            assertEquals(WeatherDetailMode.entries.toSet(), seenWeatherDetail)
            assertEquals(ObdMetricKind.entries.toSet(), seenObdMetrics)
            assertEquals(TripCellKind.entries.toSet(), seenTripCells)
            assertEquals(QuickActionKind.entries.toSet(), seenQuickActions)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun settingsBackupCodecSizeBoundsSymlinksV1V2MigrationAndAdversarialJsonInjection() {
        val tempDir = Files.createTempDirectory("lacetti-backup-sec").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-backup-sec-out").toFile()
        try {
            // 1. Exact 65,536 B vs 65,537 B boundary (both ASCII and multi-byte UTF-8 Cyrillic!)
            assertNull(SettingsBackupCodec.readBounded(File(tempDir, "missing.json")))
            assertNull(SettingsBackupCodec.readBounded(tempDir))
            assertNull(SettingsBackupCodec.readBounded(File(tempDir, "empty.json").apply { writeBytes(ByteArray(0)) }))

            val baseAscii = """{"schemaVersion":3,"skin":"NIGHT_DRIVE"}"""
            val exact64kAscii = baseAscii + " ".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES - baseAscii.length)
            assertEquals(SettingsBackupCodec.MAX_BACKUP_BYTES, exact64kAscii.toByteArray(Charsets.UTF_8).size)
            val exactFile = File(tempDir, "exact64k.json").apply { writeText(exact64kAscii, Charsets.UTF_8) }
            assertEquals(LauncherSkin.NIGHT_DRIVE, SettingsBackupCodec.readBounded(exactFile)?.skin)

            val over64kFile = File(tempDir, "over64k.json").apply { writeText("$exact64kAscii ", Charsets.UTF_8) }
            assertEquals(SettingsBackupCodec.MAX_BACKUP_BYTES + 1, over64kFile.length().toInt())
            assertNull("65,537 B file MUST be rejected by readBounded", SettingsBackupCodec.readBounded(over64kFile))
            assertNull("65,537 char JSON MUST be rejected by decode", SettingsBackupCodec.decode("$exact64kAscii "))

            // Multi-byte UTF-8 file: char count < 65,536, byte count == 65,537 -> readBounded MUST reject on bytes!
            val cyrPrefix = """{"schemaVersion":3,"vehicleName":"Лачетти"}"""
            val cyrPrefixBytes = cyrPrefix.toByteArray(Charsets.UTF_8).size
            val exactUtf8Bytes = cyrPrefix + " ".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES - cyrPrefixBytes)
            assertEquals(SettingsBackupCodec.MAX_BACKUP_BYTES, exactUtf8Bytes.toByteArray(Charsets.UTF_8).size)
            val exactUtf8File = File(tempDir, "exact_utf8.json").apply { writeText(exactUtf8Bytes, Charsets.UTF_8) }
            assertEquals("Лачетти", SettingsBackupCodec.readBounded(exactUtf8File)?.vehicleName)
            val overUtf8File = File(tempDir, "over_utf8.json").apply { writeText("$exactUtf8Bytes ", Charsets.UTF_8) }
            assertEquals(SettingsBackupCodec.MAX_BACKUP_BYTES + 1, overUtf8File.length().toInt())
            assertTrue("Char length < 65536 while UTF-8 byte length == 65537", overUtf8File.readText(Charsets.UTF_8).length < SettingsBackupCodec.MAX_BACKUP_BYTES)
            assertNull("UTF-8 65,537-byte file MUST be rejected by readBounded", SettingsBackupCodec.readBounded(overUtf8File))

            // 2. Symlink rejection across target, parent, .tmp, and .bak (OS-guarded)
            val outsideFile = File(outsideDir, "secret.json").apply { writeText("""{"schemaVersion":3}""") }
            val probeSnap = SettingsBackupCodec.decode("""{"schemaVersion":3}""")!!
            val symTarget = File(tempDir, "sym_target.json")
            if (runCatching { Files.createSymbolicLink(symTarget.toPath(), outsideFile.toPath()); true }.getOrDefault(false)) {
                assertFalse(SettingsBackupCodec.writeAtomic(symTarget, probeSnap))
                assertNull(SettingsBackupCodec.readBounded(symTarget))
            }
            val symParent = File(tempDir, "sym_parent")
            if (runCatching { Files.createSymbolicLink(symParent.toPath(), outsideDir.toPath()); true }.getOrDefault(false)) {
                assertFalse(SettingsBackupCodec.writeAtomic(File(symParent, "backup.json"), probeSnap))
                assertNull(SettingsBackupCodec.readBounded(File(symParent, "secret.json")))
            }
            val tmpDir = File(tempDir, "tmp_sym").apply { mkdirs() }
            if (runCatching { Files.createSymbolicLink(File(tmpDir, "backup.json.tmp").toPath(), outsideFile.toPath()); true }.getOrDefault(false)) {
                assertFalse(SettingsBackupCodec.writeAtomic(File(tmpDir, "backup.json"), probeSnap))
            }
            val bakDir = File(tempDir, "bak_sym").apply { mkdirs() }
            if (runCatching { Files.createSymbolicLink(File(bakDir, "backup.json.bak").toPath(), outsideFile.toPath()); true }.getOrDefault(false)) {
                assertFalse(SettingsBackupCodec.writeAtomic(File(bakDir, "backup.json"), probeSnap))
            }

            // 3. Legacy v1 & v2 fixture migration parity
            val v1Fixture = """
                {
                  "schemaVersion": 1,
                  "skin": "TEYES_COCKPIT",
                  "accentHue": 180.0,
                  "pinnedPackages": ["ru.yandex.yandexmaps", "ru.yandex.music"],
                  "radioPresetsTenths": [910, 1023, 1043, 1058],
                  "maintenance": {
                    "odometerBaseKm": 140000.0,
                    "serviceIntervalKm": 10000,
                    "serviceStartOdoKm": 139000.0,
                    "totalGpsDistanceKm": 2500.0,
                    "totalEngineSeconds": 72000
                  }
                }
            """.trimIndent()
            val v1 = SettingsBackupCodec.decode(v1Fixture)!!
            assertEquals(LauncherSkin.TEYES_COCKPIT, v1.skin)
            assertEquals(180f, v1.accentHue, 0.01f)
            assertEquals(listOf("ru.yandex.yandexmaps", "ru.yandex.music"), v1.pinnedPackages)
            assertEquals(142_500.0, v1.maintenanceConfig.grmStartOdoKm, 1e-6)
            assertEquals(142_500.0, v1.maintenanceConfig.plugsStartOdoKm, 1e-6)
            assertEquals(142_500.0, v1.maintenanceConfig.brakeFluidStartOdoKm, 1e-6)
            assertEquals(0L, v1.maintenanceConfig.osagoExpiryEpochDay)
            assertEquals(WidgetPrefs(), v1.widgetPrefs)
            assertEquals("", v1.vehicleName)
            assertEquals(AutoBrightnessConfig(), v1.autoBrightness)

            val v2Fixture = """
                {
                  "schemaVersion": 2,
                  "skin": "NIGHT_DRIVE",
                  "warmupChimeEnabled": true,
                  "autoBrightness": { "enabled": true, "dayPercent": 90, "nightPercent": 20 },
                  "radioCustomLabels": { "1023": "Маяк" },
                  "maintenance": {
                    "odometerBaseKm": 100000.0,
                    "grmIntervalKm": 50000,
                    "grmStartOdoKm": 95000.0,
                    "osagoExpiryEpochDay": 20500,
                    "totalGpsDistanceKm": 500.0,
                    "totalEngineSeconds": 10800
                  }
                }
            """.trimIndent()
            val v2 = SettingsBackupCodec.decode(v2Fixture)!!
            assertEquals(LauncherSkin.NIGHT_DRIVE, v2.skin)
            assertTrue(v2.warmupChimeEnabled)
            assertEquals(AutoBrightnessConfig(true, 90, 20), v2.autoBrightness)
            assertEquals(mapOf(1023 to "Маяк"), v2.radioCustomLabels)
            assertEquals(95_000.0, v2.maintenanceConfig.grmStartOdoKm, 1e-6)
            assertEquals(100_500.0, v2.maintenanceConfig.plugsStartOdoKm, 1e-6)
            assertEquals(20_500L, v2.maintenanceConfig.osagoExpiryEpochDay)
            assertEquals(WidgetPrefs(), v2.widgetPrefs)

            // 4. Adversarial JSON injection, schema boundary, deeply nested / corrupt payloads
            for (bad in listOf(
                null, "", "   ", "{not-json", "[]", "123",
                """{"schemaVersion":0}""", """{"schemaVersion":-1}""", """{"schemaVersion":5}""", """{"skin":"NIGHT_DRIVE"}""",
                "{".repeat(1_000) + "}".repeat(1_000)
            )) {
                assertNull("Malformed/invalid schema payload must return null: ${bad?.take(32)}", SettingsBackupCodec.decode(bad))
            }

            val hostilePackages = listOf(
                "../etc/passwd",
                ";rm -rf /",
                "com.evil;id",
                "ru.yandex|evil",
                "com..double.dot",
                "1invalid.start",
                "singleword",
                "com.space pkg",
                "a.".repeat(70) + "z",
                "ru.yandex.music", // valid
                "ru.yandex.music", // duplicate
                "com.spotify.music" // valid
            )
            val fortyLabels = (0 until 40).joinToString(",") { i -> "\"${875 + i * 5}\":\"St$i|=\\n\\u0007\"" }
            val overlongSlots = "MAP_3D:1:L;".repeat(250)
            val hostileJson = """
                {
                  "schemaVersion": 3,
                  "skin": "INVALID_SKIN_INJECTION",
                  "accentHue": "NaN",
                  "textTintMode": "__PROTO__",
                  "textHue": -45.0,
                  "themeOverride": "DROP TABLE",
                  "slotsBySkin": { "AMBIENT_HORIZON": "$overlongSlots" },
                  "pinnedPackages": [${hostilePackages.joinToString(",") { "\"$it\"" }}, null],
                  "radioPresetsTenths": [100, 999, -50, 9999],
                  "speedLimitPreset": "MACH_5",
                  "autoLaunchTarget": "SHELL",
                  "tripCardMode": "HACK",
                  "autoBrightness": { "enabled": true, "dayPercent": 999, "nightPercent": -50 },
                  "radioCustomLabels": {$fortyLabels, "500": "OutOfBand"},
                  "maintenance": {
                    "odometerBaseKm": -999999.0,
                    "serviceIntervalKm": 1,
                    "serviceIntervalHours": 999999,
                    "serviceStartOdoKm": "NaN",
                    "serviceStartEngineSec": -500,
                    "grmIntervalKm": 99999999,
                    "grmStartOdoKm": "Infinity",
                    "osagoExpiryEpochDay": 9999999,
                    "totalGpsDistanceKm": 999999999.0,
                    "totalEngineSeconds": 999999999999999
                  },
                  "vehicleName": "\u0000Lacetti\r\n\t\u0007\u001F\u007F   2008 ExtraLongTailBeyond24Chars",
                  "widgetPrefs": {
                    "obdGaugeSlots": ["FAKE", "COOLANT_TEMP", "COOLANT_TEMP", null],
                    "speedSource": "WARP_DRIVE",
                    "speedoSubMetric": "NOPE",
                    "weatherDetailMode": "UNKNOWN"
                  }
                }
            """.trimIndent()

            val sanitized = SettingsBackupCodec.decode(hostileJson)!!
            assertEquals(LauncherSkin.AMBIENT_HORIZON, sanitized.skin)
            assertEquals(205f, sanitized.accentHue, 0.01f)
            assertEquals(315f, sanitized.textHue, 0.01f)
            assertEquals(TextTintMode.DEFAULT, sanitized.textTintMode)
            assertEquals(ThemeOverrideMode.AUTO, sanitized.themeOverride)
            assertEquals(WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON), sanitized.slotsBySkin[LauncherSkin.AMBIENT_HORIZON])
            assertEquals(listOf("ru.yandex.music", "com.spotify.music"), sanitized.pinnedPackages)
            assertEquals(listOf(1018, 999, 1043, 1058), sanitized.radioPresetsTenths)
            assertEquals(SpeedLimitPreset.HIGHWAY_108, sanitized.speedLimitPreset)
            assertEquals(AutoLaunchTarget.NONE, sanitized.autoLaunchTarget)
            assertEquals(TripCardMode.TRIP, sanitized.tripCardMode)
            assertEquals(AutoBrightnessConfig(true, 100, 10), sanitized.autoBrightness)
            assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, sanitized.radioCustomLabels.size)
            assertFalse(500 in sanitized.radioCustomLabels)
            assertTrue(sanitized.radioCustomLabels.values.all { '|' !in it && '=' !in it && it.length <= KemerovoFmDirectory.MAX_CUSTOM_LABEL_LEN })
            assertEquals(0.0, sanitized.maintenanceConfig.odometerBaseKm, 1e-6)
            assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, sanitized.maintenanceConfig.serviceIntervalKm)
            assertEquals(MaintenanceConfig.MAX_INTERVAL_HOURS, sanitized.maintenanceConfig.serviceIntervalHours)
            assertEquals(0.0, sanitized.maintenanceConfig.serviceStartOdoKm, 1e-6)
            assertEquals(0L, sanitized.maintenanceConfig.serviceStartEngineSec)
            assertEquals(MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM, sanitized.maintenanceConfig.grmIntervalKm)
            assertEquals(MaintenanceConfig.MAX_ODOMETER_KM, sanitized.maintenanceConfig.grmStartOdoKm, 1e-6)
            assertEquals(0L, sanitized.maintenanceConfig.osagoExpiryEpochDay)
            assertEquals(MaintenanceConfig.MAX_ODOMETER_KM, sanitized.totalGpsDistanceKm, 1e-6)
            assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, sanitized.totalEngineSeconds)
            assertEquals("Lacetti 2008 ExtraLongTa", sanitized.vehicleName)
            assertEquals(LauncherPrefs.MAX_VEHICLE_NAME_LEN, sanitized.vehicleName.length)
            assertEquals(SpeedSource.GPS, sanitized.widgetPrefs.speedSource)
            assertEquals(SpeedoSubMetric.GNSS_STATUS, sanitized.widgetPrefs.speedoSubMetric)
            assertEquals(WeatherDetailMode.RANGE_AND_WIND, sanitized.widgetPrefs.weatherDetailMode)
            assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, sanitized.widgetPrefs.obdGaugeSlots.size)
            assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, sanitized.widgetPrefs.obdGaugeSlots.distinct().size)
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 2. PrefsStore FIFO Ordering & Concurrency Stress (Real PrefsStore on JVM)
    // =========================================================================

    @Test
    fun prefsStoreDisjointSyncVsBackgroundFifoOrderingAndZeroRegressionConcurrencyStress() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-fifo").toFile()
        try {
            val fakePrefs = RecordingSharedPreferences(yieldOnCommit = true)
            // Pre-seed the 3 extended maintenance start keys so loadMaintenanceConfig doesn't emit a boot seed commit
            fakePrefs.edit()
                .putLong("grm_start_odo_km", java.lang.Double.doubleToRawLongBits(0.0))
                .putLong("plugs_start_odo_km", java.lang.Double.doubleToRawLongBits(0.0))
                .putLong("brake_start_odo_km", java.lang.Double.doubleToRawLongBits(0.0))
                .apply()
            val initialApplyCount = fakePrefs.snapshotTransactions().size
            assertEquals(1, initialApplyCount)

            val store = PrefsStore(FakePrefsContext(fakePrefs, tempDir))
            assertEquals(0, fakePrefs.currentCommitCount())

            // Monotonic burst + interleaved sync reactive writes across 6 threads:
            // - 2 threads strictly increment odometer + motohours through a shared monotonic guard
            //   so every call to recordTelemetrySnapshot submits a strictly higher value;
            // - 2 threads hammer updatePrefs + editLayout + editPinnedPackage + recordRadioState (sync apply);
            // - 2 threads hammer saveWeather (background FIFO commit) + read state/background.
            val monotonicGuard = Any()
            var nextKmTenths = 0
            var nextEngSec = 0L
            val submittedTelemetry = AtomicInteger(0)
            val submittedWeather = AtomicInteger(0)
            val failure = AtomicReference<Throwable?>(null)

            val pool = Executors.newFixedThreadPool(6)
            val start = CountDownLatch(1)
            val done = CountDownLatch(6)

            try {
                repeat(2) { tid ->
                    pool.execute {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            repeat(100) { i ->
                                synchronized(monotonicGuard) {
                                    nextKmTenths += 1
                                    nextEngSec += 5L
                                    store.recordTelemetrySnapshot(
                                        lat = 55.35 + (tid * 0.001) + (i * 0.0001),
                                        lon = 86.08 + (i * 0.0001),
                                        gpsDistanceKm = nextKmTenths / 10.0,
                                        engineSeconds = nextEngSec
                                    )
                                }
                                submittedTelemetry.incrementAndGet()
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            done.countDown()
                        }
                    }
                }
                repeat(2) { tid ->
                    pool.execute {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            repeat(100) { i ->
                                val skin = LauncherSkin.entries[(i + tid) % LauncherSkin.entries.size]
                                store.updatePrefs {
                                    it.copy(
                                        skin = skin,
                                        accentHue = ((i * 7 + tid * 3) % 360).toFloat(),
                                        vehicleName = "Car $tid-$i"
                                    )
                                }
                                store.editLayout(LayoutCommand.CycleSize(WidgetType.MAP_3D), skin)
                                store.recordRadioState(lastFreqMhz = 87.5 + ((i % 200) * 0.1))
                                if (i % 5 == 0) {
                                    store.editPinnedPackage("com.example.app$tid")
                                }
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            done.countDown()
                        }
                    }
                }
                repeat(2) { tid ->
                    pool.execute {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            repeat(50) { i ->
                                store.saveWeather(
                                    WeatherInfo(
                                        tempC = -20 + i,
                                        feelsLikeC = -25 + i,
                                        minC = -25 + i,
                                        maxC = -15 + i,
                                        windKmh = 10 + tid,
                                        wmoCode = 0,
                                        conditionRu = "Ясно",
                                        iconSymbol = "☀",
                                        updatedAtMs = 1_700_000_000_000L + (tid * 1000L) + i,
                                        humidityPercent = 65,
                                        pressureMmHg = 755
                                    )
                                )
                                submittedWeather.incrementAndGet()
                                // Concurrent lock-free reads of state and background snapshot
                                val bg = store.background
                                val ui = store.state.value
                                if (bg.totalGpsDistanceKm < 0.0 || bg.totalEngineSeconds < 0L) {
                                    error("Negative background counter observed")
                                }
                                if (ui.vehicleName.length > LauncherPrefs.MAX_VEHICLE_NAME_LEN) {
                                    error("Unsanitized vehicleName observed")
                                }
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            done.countDown()
                        }
                    }
                }

                start.countDown()
                assertTrue("PrefsStore concurrency stress timed out", done.await(15, TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }

            assertNull("Unexpected failure during PrefsStore stress: ${failure.get()}", failure.get())
            assertEquals(200, submittedTelemetry.get())
            assertEquals(100, submittedWeather.get())
            assertTrue(
                "All background FIFO commits must drain within timeout",
                PrefsStore.flushPendingBackgroundCommits(10_000L)
            )

            // Verify PERF-08 zero-apply() QueuedWork bypass, disjoint key domains & non-regressing FIFO ordering
            // (including under bounded-queue overflow coalescing on constrained CI runners).
            val txns = fakePrefs.snapshotTransactions().drop(initialApplyCount)
            val backgroundOnlyKeys = setOf("last_lat", "last_lon", "total_gps_km", "total_engine_sec", "weather_updated")
            val syncTxns = txns.filter { !it.isCommit }
            val commitTxns = txns.filter { it.isCommit }
            assertTrue("PERF-08: zero .apply() QueuedWork transactions must occur (found ${syncTxns.size})", syncTxns.isEmpty())
            assertTrue("Commits must drain (${commitTxns.size})", commitTxns.isNotEmpty())

            // Disjoint key domains: non-snapshot reactive commits MUST NEVER touch background-only telemetry/weather keys
            val reactiveTxns = commitTxns.filter {
                !it.writtenKeys.contains(PrefsKeys.ODO_BASE_KM) &&
                    (it.writtenKeys.contains("skin") || it.writtenKeys.contains("vehicle_name"))
            }
            for (rt in reactiveTxns) {
                assertTrue(
                    "Pure reactive commit must not touch background-only keys: ${rt.writtenKeys}",
                    rt.writtenKeys.intersect(backgroundOnlyKeys).isEmpty()
                )
            }
            assertTrue(
                "Reactive keys must be persisted via delta or full snapshot",
                commitTxns.any { it.writtenKeys.contains("skin") || it.writtenKeys.contains("vehicle_name") }
            )
            // Every background commit MUST execute on the single FIFO LacettiPrefsIO thread
            val commitThreads = commitTxns.map { it.threadName }.toSet()
            assertEquals("All background commits must run on single LacettiPrefsIO thread", setOf("LacettiPrefsIO"), commitThreads)

            // Every telemetry commit's total_gps_km and total_engine_sec MUST never regress (strict > for pure delta commits, >= across overflow snapshots)
            var prevCommittedKm = -1.0
            var prevCommittedSec = -1L
            var telemetryCommitCount = 0
            var pureDeltaTelemetryCount = 0
            for (ct in commitTxns) {
                val kmBits = ct.valuesSnapshot["total_gps_km"] as? Long
                val engSec = ct.valuesSnapshot["total_engine_sec"] as? Long
                if (kmBits != null && engSec != null) {
                    val km = java.lang.Double.longBitsToDouble(kmBits)
                    val isFullSnapshot = ct.writtenKeys.contains(PrefsKeys.ODO_BASE_KM)
                    if (isFullSnapshot) {
                        assertTrue("Telemetry snapshot regression on km: $km < $prevCommittedKm", km >= prevCommittedKm)
                        assertTrue("Telemetry snapshot regression on engineSec: $engSec < $prevCommittedSec", engSec >= prevCommittedSec)
                    } else {
                        assertTrue("Telemetry FIFO regression on km: $km <= $prevCommittedKm", km > prevCommittedKm)
                        assertTrue("Telemetry FIFO regression on engineSec: $engSec <= $prevCommittedSec", engSec > prevCommittedSec)
                        pureDeltaTelemetryCount++
                    }
                    prevCommittedKm = km
                    prevCommittedSec = engSec
                    telemetryCommitCount++
                }
            }
            assertTrue("At least one telemetry commit must occur (got $telemetryCommitCount)", telemetryCommitCount >= 1)
            assertTrue("Pure telemetry delta commits must not exceed 200 (got $pureDeltaTelemetryCount)", pureDeltaTelemetryCount <= 200)
            assertEquals(20.0, prevCommittedKm, 1e-9)
            assertEquals(1_000L, prevCommittedSec)

            // Final persisted SharedPreferences matches in-memory background + reloads cleanly into a fresh PrefsStore
            assertEquals(20.0, store.background.totalGpsDistanceKm, 1e-9)
            assertEquals(1_000L, store.background.totalEngineSeconds)
            val reloaded = PrefsStore(FakePrefsContext(fakePrefs, tempDir))
            assertEquals(store.state.value.skin, reloaded.state.value.skin)
            assertEquals(store.state.value.vehicleName, reloaded.state.value.vehicleName)
            assertEquals(store.state.value.pinnedPackages, reloaded.state.value.pinnedPackages)
            assertEquals(20.0, reloaded.background.totalGpsDistanceKm, 1e-9)
            assertEquals(1_000L, reloaded.background.totalEngineSeconds)

            // Export -> mutate -> Import round-trips via filesDir and serializes telemetry commit on LacettiPrefsIO
            val exported = store.runBackup(BackupOp.EXPORT)
            assertTrue("Expected BackupOutcome.Exported, got $exported", exported is BackupOutcome.Exported)
            val beforeImportCommits = fakePrefs.currentCommitCount()
            store.updatePrefs { it.copy(skin = LauncherSkin.NIGHT_DRIVE, vehicleName = "TempMutated") }
            store.recordTelemetrySnapshot(gpsDistanceKm = 5.0, engineSeconds = 100L)
            assertTrue(fakePrefs.awaitCommitsAtLeast(beforeImportCommits + 1))

            val imported = store.runBackup(BackupOp.IMPORT)
            assertTrue("Expected BackupOutcome.Imported, got $imported", imported is BackupOutcome.Imported)
            assertTrue(fakePrefs.awaitCommitsAtLeast(beforeImportCommits + 2))
            assertEquals(20.0, store.background.totalGpsDistanceKm, 1e-9)
            assertEquals(1_000L, store.background.totalEngineSeconds)
            assertEquals(reloaded.state.value.vehicleName, store.state.value.vehicleName)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 3. Hardening Regressions (TelemetryService 64-Row Truth Table, Radio, Media, QuickApp, Catalog, DayNight, ServiceSchedule)
    // =========================================================================

    @Test
    fun telemetryServiceShouldDispatchStartExhaustive64CaseTruthTable() {
        // Independent boolean specification oracle over all 2^6 = 64 combinations:
        // Dispatch iff (!isRunning) OR force OR (!isListeningAny) OR (hasFineNow && (!isListeningWithFine || !isGnssRegistered))
        var cases = 0
        for (isRunning in listOf(false, true)) {
            for (force in listOf(false, true)) {
                for (hasFineNow in listOf(false, true)) {
                    for (isListeningAny in listOf(false, true)) {
                        for (isListeningWithFine in listOf(false, true)) {
                            for (isGnssRegistered in listOf(false, true)) {
                                val expected = !isRunning || force || !isListeningAny ||
                                    (hasFineNow && (!isListeningWithFine || !isGnssRegistered))
                                val actual = TelemetryService.shouldDispatchStart(
                                    isRunning = isRunning,
                                    force = force,
                                    hasFineNow = hasFineNow,
                                    isListeningAny = isListeningAny,
                                    isListeningWithFine = isListeningWithFine,
                                    isGnssRegistered = isGnssRegistered
                                )
                                assertEquals(
                                    "Truth table mismatch ($isRunning,$force,$hasFineNow,$isListeningAny,$isListeningWithFine,$isGnssRegistered)",
                                    expected,
                                    actual
                                )
                                cases++
                            }
                        }
                    }
                }
            }
        }
        assertEquals(64, cases)
    }

    @Test
    fun hardeningRegressionsAcrossDiskCacheHttpBackoffMediaRadioCatalogDayNightAndPrefsCodecs() {
        // 1. TileDiskCache maxDepth(3), symlink, scan-cap hardening
        val tempRoot = Files.createTempDirectory("lacetti-hardening-reg").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-hardening-out").toFile()
        try {
            val cacheRoot = File(tempRoot, "cache").apply { mkdirs() }
            val tiles = (1..4).map { i ->
                File(cacheRoot, "${14 + i / 3}/${100 * i}/$i.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(1_024) { i.toByte() })
                    setLastModified(i * 1_000L)
                }
            }
            val deepTile = File(cacheRoot, "16/300/extra/deep.png").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(4_096))
                setLastModified(100L)
            }
            val outsideFile = File(outsideDir, "user.png").apply { writeBytes(ByteArray(4_096)); setLastModified(50L) }
            val sym = File(cacheRoot, "14/100/sym.png")
            val symCreated = runCatching { Files.createSymbolicLink(sym.toPath(), outsideFile.toPath()); true }.getOrDefault(false)
            assertFalse(TileDiskCache.isSymbolicLinkSafe(tiles[0]))
            if (symCreated) assertTrue(TileDiskCache.isSymbolicLinkSafe(sym))
            assertEquals(2, TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 2_500L, maxScanFiles = 100))
            assertTrue(deepTile.exists() && outsideFile.exists())

            val capRoot = File(tempRoot, "cap").apply { mkdirs() }
            for (i in 0 until 10) {
                File(capRoot, "12/50/$i.png").apply { parentFile?.mkdirs(); writeBytes(ByteArray(512)); setLastModified(1_000L + i * 100L) }
            }
            val capDeleted = TileDiskCache.pruneDirectory(capRoot, maxBytes = 100L, maxScanFiles = 3)
            assertTrue(capDeleted in 1..3)
        } finally {
            tempRoot.deleteRecursively()
            outsideDir.deleteRecursively()
        }

        // 2. OsmTileHttpClient Retry-After Long overflow clamp
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs(Long.MAX_VALUE.toString(), 0))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs("9223372036854776", 0))
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("1", 3))
        // RFC 9110 §10.2.3: past IMF-fixdate clamps to min backoff (30s); unparseable falls back to streak (240s)
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("Wed, 21 Oct 2026 07:28:00 GMT", 3, nowWallMs = 1_796_544_000_000L))
        assertEquals(240_000L, OsmTileHttpClient.computeRateLimitBackoffMs("not-a-valid-http-date", 3, nowWallMs = 1_796_544_000_000L))

        // 3. MediaNotificationListener fallback markers & removal protection
        assertFalse(MediaNotificationListener.isFallbackMediaNotification(false, null, false))
        assertFalse(MediaNotificationListener.isFallbackMediaNotification(false, "promo", false))
        assertTrue(MediaNotificationListener.isFallbackMediaNotification(true, null, false))
        assertTrue(MediaNotificationListener.isFallbackMediaNotification(false, Notification.CATEGORY_TRANSPORT, false))
        assertTrue(MediaNotificationListener.isFallbackMediaNotification(false, null, true))
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification(null, "k1"))
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification("k1", "k2"))
        assertTrue(MediaNotificationListener.shouldClearFallbackNotification("k1", "k1"))

        val hub = NavMediaHub(onSendBroadcast = {})
        hub.onFallbackNotificationPosted("ru.yandex.music", "Группа крови", "Кино", hasViableController = false)
        hub.onFallbackNotificationRemoved("ru.yandex.music")
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        val liveTransport = object : TransportControlsDelegate {
            override val isAlive = true
            override fun play() = true
            override fun pause() = true
            override fun skipToNext() = true
            override fun skipToPrevious() = true
        }
        hub.updateMediaSessionInternal(liveTransport, true, "Кукушка", "Кино", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.onFallbackNotificationRemoved("ru.yandex.music")
        assertEquals("Кукушка", hub.media.value.title)

        // 4. RadioController saveCurrentFreqToPreset runs outside stateLock & focus loss cancels delayed open reasserts
        val commands = mutableListOf<RadioServiceCommand>()
        val broadcasts = mutableListOf<RadioSyncBroadcast>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val reentrantDone = AtomicBoolean(false)
        lateinit var radio: RadioController
        radio = RadioController(
            initialFreqTenths = 1023,
            onSavePresetsTenths = {
                // CONCURRENCY-026 serializes saveCurrentFreqToPreset & reloadPresets under persistLock,
                // so probe a stateLock-only broadcast to verify onSavePresetsTenths runs outside stateLock.
                val t = Thread {
                    radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
                    reentrantDone.set(true)
                }
                t.start()
                t.join(2_000)
            },
            onDispatchCommand = { commands += it },
            onSendBroadcast = { broadcasts += it },
            scheduler = { d, task -> scheduled += d to task }
        )
        radio.setFrequencyTenths(1058)
        radio.onRadioAppOpened()
        assertEquals(3, scheduled.size)
        radio.onExternalAudioTookFocus()
        commands.clear(); broadcasts.clear()
        scheduled.forEach { it.second.invoke() }
        assertTrue(commands.isEmpty() && broadcasts.isEmpty())
        radio.saveCurrentFreqToPreset(0)
        assertTrue("onSavePresetsTenths must run strictly outside stateLock", reentrantDone.get())

        // 5. LauncherPrefs, PrefsStore radio labels codec, QuickApp, AppCatalogRepository, DayNight, ServiceSchedule
        assertEquals(
            WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE),
            LauncherPrefs(skin = LauncherSkin.NIGHT_DRIVE, slotsBySkin = emptyMap()).slotsForCurrentSkin()
        )
        assertEquals("", LauncherPrefs.sanitizeVehicleName(" ".repeat(260) + "Lacetti"))
        assertEquals("A B C", LauncherPrefs.sanitizeVehicleName("\u0000A\u0001\u001FB\u007FC"))
        assertEquals("12345678901234567890123", LauncherPrefs.sanitizeVehicleName("12345678901234567890123 567"))

        assertEquals("", PrefsStore.encodeRadioCustomLabels(emptyMap()))
        assertTrue(PrefsStore.decodeRadioCustomLabels(null).isEmpty())
        val prefix = "1023=Mayak|"
        assertEquals(mapOf(1023 to "Mayak"), PrefsStore.decodeRadioCustomLabels(prefix + "x".repeat(512 - prefix.length)))
        assertTrue(PrefsStore.decodeRadioCustomLabels(prefix + "x".repeat(513 - prefix.length)).isEmpty())
        assertEquals(mapOf(1023 to "Second"), PrefsStore.decodeRadioCustomLabels("=abc|1023=|874=Lo|1081=Hi|1023=First|1023=Second"))

        assertEquals(8, QuickApp.entries.size)
        for (app in QuickApp.entries) {
            for (pkg in app.candidates) assertEquals(app, QuickApp.forPackage(pkg))
        }
        assertEquals(QuickApp.BLUETOOTH_AUDIO, QuickApp.forPackage("com.android.bluetooth"))
        assertEquals("Радио FM", QuickApp.friendlyLabelOverride("com.acloud.stub.extradio"))
        assertEquals("ZLink", QuickApp.friendlyLabelOverride("com.zjinnova.zlink"))
        assertEquals("Я.Карты", QuickApp.friendlyFallbackLabel("ru.yandex.yandexmaps"))
        assertTrue(QuickApp.DEFAULT_PINNED_PACKAGES.all { SettingsBackupCodec.isValidPackageName(it) && QuickApp.forPackage(it) != null })

        val directCalls = mutableListOf<String>()
        val quickCalls = mutableListOf<QuickApp>()
        assertEquals(
            QuickApp.BLUETOOTH_AUDIO,
            AppCatalogRepository.resolveAndLaunchPackage("com.android.bluetooth", { directCalls += it; true }, { quickCalls += it; true })
        )
        assertTrue(directCalls.isEmpty() && quickCalls == listOf(QuickApp.BLUETOOTH_AUDIO))
        directCalls.clear(); quickCalls.clear()
        assertEquals(
            QuickApp.YANDEX_MAPS,
            AppCatalogRepository.resolveAndLaunchPackage("ru.dublgis.dgismobile", { directCalls += it; true }, { quickCalls += it; true })
        )
        assertEquals(listOf("ru.dublgis.dgismobile"), directCalls)
        assertTrue(quickCalls.isEmpty())

        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(null))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(-1))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(0))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseThemeModeSetting(1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseThemeModeSetting(2))
        assertEquals(
            CanLightEvent.ReleaseOverride,
            DayNightController.parseCanLightSignal(action = "xy.android.action.update_theme", settingsThemeMode = -1)
        )

        assertEquals(MaintenanceConfig.INTERVAL_KM_OPTIONS, MaintenanceItemKind.OIL.presetIntervalsKm)
        assertEquals(MaintenanceConfig.GRM_INTERVAL_KM_OPTIONS, MaintenanceItemKind.GRM.presetIntervalsKm)
        assertEquals(MaintenanceConfig.PLUGS_INTERVAL_KM_OPTIONS, MaintenanceItemKind.PLUGS_FILTERS.presetIntervalsKm)
        assertEquals(MaintenanceConfig.BRAKE_FLUID_INTERVAL_KM_OPTIONS, MaintenanceItemKind.BRAKE_FLUID.presetIntervalsKm)
    }
}
