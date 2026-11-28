package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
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
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetType
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pure JVM interaction suite covering [SettingsBackupCodec], [LauncherPrefs], and [PrefsStore]
 * reactive, layout, pinned-apps, background, and atomic backup operations.
 */
class SettingsBackupAndPrefsInteractionsTest {

    // -------------------------------------------------------------------------
    // Pure JVM thread-safe SharedPreferences + ContextWrapper harness
    // -------------------------------------------------------------------------

    private class InMemorySharedPreferences : SharedPreferences {
        private val lock = ReentrantLock()
        private val commitCond = lock.newCondition()
        private val data = LinkedHashMap<String, Any?>()
        private var commitCount = 0

        fun currentCommitCount(): Int = lock.withLock { commitCount }

        fun awaitCommitsAtLeast(target: Int, timeoutMs: Long = 5_000L): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            lock.withLock {
                while (commitCount < target) {
                    val rem = deadline - System.nanoTime()
                    if (rem <= 0L) return false
                    commitCond.awaitNanos(rem)
                }
                return true
            }
        }

        fun keysSnapshot(): Set<String> = lock.withLock { data.keys.toSet() }

        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(data) }
        override fun getString(key: String?, defValue: String?): String? =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? String ?: defValue) }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            lock.withLock {
                if (key == null || !data.containsKey(key)) defValues
                else (data[key] as? Set<String>)?.toMutableSet() ?: defValues
            }

        override fun getInt(key: String?, defValue: Int): Int =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? Int ?: defValue) }

        override fun getLong(key: String?, defValue: Long): Long =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? Long ?: defValue) }

        override fun getFloat(key: String?, defValue: Float): Float =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? Float ?: defValue) }

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            lock.withLock { if (key == null || !data.containsKey(key)) defValue else (data[key] as? Boolean ?: defValue) }

        override fun contains(key: String?): Boolean = lock.withLock { key != null && data.containsKey(key) }
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val writes = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(k: String?, v: String?): SharedPreferences.Editor = apply {
                if (k != null) { if (v == null) removals += k else { writes[k] = v; removals -= k } }
            }
            override fun putStringSet(k: String?, v: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (k != null) { if (v == null) removals += k else { writes[k] = v.toSet(); removals -= k } }
            }
            override fun putInt(k: String?, v: Int): SharedPreferences.Editor = apply {
                if (k != null) { writes[k] = v; removals -= k }
            }
            override fun putLong(k: String?, v: Long): SharedPreferences.Editor = apply {
                if (k != null) { writes[k] = v; removals -= k }
            }
            override fun putFloat(k: String?, v: Float): SharedPreferences.Editor = apply {
                if (k != null) { writes[k] = v; removals -= k }
            }
            override fun putBoolean(k: String?, v: Boolean): SharedPreferences.Editor = apply {
                if (k != null) { writes[k] = v; removals -= k }
            }
            override fun remove(k: String?): SharedPreferences.Editor = apply {
                if (k != null) { writes.remove(k); removals += k }
            }
            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true; writes.clear(); removals.clear()
            }
            override fun commit(): Boolean { flush(isCommit = true); return true }
            override fun apply() { flush(isCommit = false) }

            private fun flush(isCommit: Boolean) {
                lock.withLock {
                    if (clearAll) data.clear()
                    removals.forEach { data.remove(it) }
                    data.putAll(writes)
                    if (isCommit) {
                        commitCount++
                        commitCond.signalAll()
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
    }

    private fun sampleSnapshot(): SettingsBackupSnapshot {
        val slots = LauncherSkin.entries.associateWith { skin ->
            WidgetLayoutEngine.toggleVisibility(WidgetLayoutEngine.defaultSlotsFor(skin), WidgetType.WEATHER)
        }
        return SettingsBackupSnapshot(
            skin = LauncherSkin.TEYES_COCKPIT,
            accentHue = 142.5f,
            textTintMode = TextTintMode.CUSTOM_HUE,
            textHue = 48.25f,
            themeOverride = ThemeOverrideMode.NIGHT,
            wallpaperEnabled = false,
            slotsBySkin = slots,
            pinnedPackages = listOf("ru.yandex.yandexmaps", "com.zjinnova.zlink", "com.ovz.carscanner"),
            radioPresetsTenths = listOf(880, 912, 1018, 1043),
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            autoLaunchTarget = AutoLaunchTarget.YANDEX_MAPS,
            obdLiveEnabled = true,
            tripCardMode = TripCardMode.SERVICE,
            maintenanceConfig = MaintenanceConfig(
                odometerBaseKm = 148_500.0,
                serviceIntervalKm = 7_500,
                serviceIntervalHours = 250,
                serviceStartOdoKm = 145_000.0,
                serviceStartEngineSec = 360_000L,
                grmIntervalKm = 60_000,
                grmStartOdoKm = 120_000.0,
                plugsIntervalKm = 30_000,
                plugsStartOdoKm = 135_000.0,
                brakeFluidIntervalKm = 40_000,
                brakeFluidStartOdoKm = 140_000.0,
                osagoExpiryEpochDay = 20_900L
            ),
            totalGpsDistanceKm = 1_234.5,
            totalEngineSeconds = 720_000L,
            warmupChimeEnabled = true,
            autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 85, nightPercent = 25),
            radioCustomLabels = mapOf(1023 to "Маяк", 1043 to "Европа+"),
            widgetPrefs = WidgetPrefs(
                obdGaugeSlots = listOf(
                    ObdMetricKind.OBD_SPEED,
                    ObdMetricKind.ENGINE_RPM,
                    ObdMetricKind.THROTTLE_POS,
                    ObdMetricKind.ENGINE_LOAD
                ),
                tripObdStripSlots = listOf(ObdMetricKind.INTAKE_MAP, ObdMetricKind.SHORT_FUEL_TRIM),
                tripCells = listOf(TripCellKind.ODOMETER, TripCellKind.OIL_REMAINING, TripCellKind.MOTO_HOURS),
                speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                speedoSubMetric = SpeedoSubMetric.COOLANT_BATTERY,
                quickActionSlots = listOf(
                    QuickActionKind.YANDEX_MAPS,
                    QuickActionKind.RADIO_FM,
                    QuickActionKind.CAR_SCANNER,
                    QuickActionKind.NIGHT_HIGHWAY,
                    QuickActionKind.SETTINGS
                ),
                weatherDetailMode = WeatherDetailMode.PRESSURE_AND_WIND
            ),
            vehicleName = "Lacetti 1.6"
        )
    }

    // -------------------------------------------------------------------------
    // 1. SettingsBackupCodec.encode & decode (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun backupCodec_encodeDecodeRoundTripsFullV3SnapshotWithAllFields() {
        val original = sampleSnapshot()
        val json = SettingsBackupCodec.encode(original)
        assertEquals(SettingsBackupCodec.SCHEMA_VERSION, JSONObject(json).getInt("schemaVersion"))
        val decoded = SettingsBackupCodec.decode(json)
        assertEquals(original, decoded)
    }

    @Test
    fun backupCodec_migratesV1AndV2PayloadsAndNormalizesHueBoundaries() {
        val v1Json = JSONObject().apply {
            put("schemaVersion", 1)
            put("skin", LauncherSkin.NIGHT_DRIVE.name)
            put("accentHue", -30.0)
            put("textHue", 360.0)
            put(
                "maintenance",
                JSONObject().apply {
                    put("odometerBaseKm", 100_000.0)
                    put("totalGpsDistanceKm", 250.0)
                    put("totalEngineSeconds", 50_000L)
                }
            )
        }.toString()

        val decodedV1 = SettingsBackupCodec.decode(v1Json)
        assertNotNull(decodedV1)
        assertEquals(LauncherSkin.NIGHT_DRIVE, decodedV1!!.skin)
        assertEquals(330f, decodedV1.accentHue, 1e-4f)
        assertEquals(0f, decodedV1.textHue, 1e-4f)
        // Missing GRM/plugs/brake start odometers default to odoBase + totalGpsKm
        assertEquals(100_250.0, decodedV1.maintenanceConfig.grmStartOdoKm, 1e-6)
        assertEquals(100_250.0, decodedV1.maintenanceConfig.plugsStartOdoKm, 1e-6)
        assertEquals(100_250.0, decodedV1.maintenanceConfig.brakeFluidStartOdoKm, 1e-6)
        assertEquals(WidgetPrefs(), decodedV1.widgetPrefs)
        assertEquals("", decodedV1.vehicleName)

        val v2Json = JSONObject(v1Json).apply { put("schemaVersion", 2) }.toString()
        assertNotNull(SettingsBackupCodec.decode(v2Json))
    }

    @Test
    fun backupCodec_rejectsInvalidSchemaOrOversizeAndSanitizesHostileFieldValues() {
        assertNull(SettingsBackupCodec.decode(null))
        assertNull(SettingsBackupCodec.decode("   "))
        assertNull(SettingsBackupCodec.decode("{not-json"))
        assertNull(SettingsBackupCodec.decode("""{"schemaVersion":0}"""))
        assertNull(SettingsBackupCodec.decode("""{"schemaVersion":99}"""))
        assertNull(SettingsBackupCodec.decode(" ".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES + 1)))

        val hostile = JSONObject().apply {
            put("schemaVersion", 3)
            put("skin", "UNKNOWN_SKIN")
            put("accentHue", "NaN")
            put("textTintMode", "INVALID")
            put("themeOverride", "NOPE")
            put("speedLimitPreset", "TURBO")
            put("autoLaunchTarget", "ROCKET")
            put("tripCardMode", "MAGIC")
            put("vehicleName", "  \u0000Lacetti\n\tExtremeLongVehicleNameBeyond24Chars  ")
            put(
                "maintenance",
                JSONObject().apply {
                    put("odometerBaseKm", -500.0)
                    put("totalGpsDistanceKm", 99_999_999.0)
                    put("totalEngineSeconds", -100L)
                }
            )
            put(
                "radioCustomLabels",
                JSONObject().apply {
                    put("700", "OutOfBand")
                    put("1023", "  GoodFM  ")
                    put("notANumber", "Skip")
                }
            )
        }.toString()

        val decoded = SettingsBackupCodec.decode(hostile)!!
        assertEquals(LauncherSkin.AMBIENT_HORIZON, decoded.skin)
        assertEquals(205f, decoded.accentHue, 1e-4f)
        assertEquals(0.0, decoded.maintenanceConfig.odometerBaseKm, 1e-6)
        assertEquals(MaintenanceConfig.MAX_ODOMETER_KM, decoded.totalGpsDistanceKm, 1e-6)
        assertEquals(0L, decoded.totalEngineSeconds)
        assertEquals(mapOf(1023 to "GoodFM"), decoded.radioCustomLabels)
        assertTrue(decoded.vehicleName.length <= LauncherPrefs.MAX_VEHICLE_NAME_LEN)
        assertFalse(decoded.vehicleName.any { it.isISOControl() })
    }

    @Test
    fun backupCodec_preservesPerSkinLayoutsCustomRadioLabelsMaintenanceAndWidgetPrefs() {
        val snap = sampleSnapshot()
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(snap))!!
        for (skin in LauncherSkin.entries) {
            assertEquals(snap.slotsBySkin[skin], decoded.slotsBySkin[skin])
        }
        assertEquals(snap.radioCustomLabels, decoded.radioCustomLabels)
        assertEquals(snap.maintenanceConfig, decoded.maintenanceConfig)
        assertEquals(snap.widgetPrefs, decoded.widgetPrefs)
    }

    @Test
    fun backupCodec_encodeDecodeIsIdempotentAcrossRepeatedCycles() {
        val snap = sampleSnapshot()
        val firstJson = SettingsBackupCodec.encode(snap)
        val firstDecoded = SettingsBackupCodec.decode(firstJson)!!
        val secondJson = SettingsBackupCodec.encode(firstDecoded)
        val secondDecoded = SettingsBackupCodec.decode(secondJson)!!
        assertEquals(firstJson, secondJson)
        assertEquals(firstDecoded, secondDecoded)
    }

    // -------------------------------------------------------------------------
    // 2. writeAtomic, readBounded, isValidPackageName, sanitizePinnedPackages (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun backupFileIo_writeAtomicAndReadBoundedRoundTripAndOverwriteExistingFile() {
        val tempDir = Files.createTempDirectory("lacetti-backup-io").toFile()
        try {
            val target = File(tempDir, "nested/backup.json")
            val snap1 = sampleSnapshot()
            assertTrue(SettingsBackupCodec.writeAtomic(target, snap1))
            assertTrue(target.isFile)
            assertFalse(File(target.parentFile, "backup.json.tmp").exists())
            assertEquals(snap1, SettingsBackupCodec.readBounded(target))

            val snap2 = snap1.copy(vehicleName = "Updated Car", obdLiveEnabled = false)
            assertTrue(SettingsBackupCodec.writeAtomic(target, snap2))
            assertFalse(File(target.parentFile, "backup.json.tmp").exists())
            assertFalse(File(target.parentFile, "backup.json.bak").exists())
            assertEquals(snap2, SettingsBackupCodec.readBounded(target))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backupFileIo_readBoundedEnforcesExact65536ByteCapAndRejectsEmptyFiles() {
        val tempDir = Files.createTempDirectory("lacetti-backup-cap").toFile()
        try {
            val empty = File(tempDir, "empty.json").apply { writeBytes(ByteArray(0)) }
            assertNull(SettingsBackupCodec.readBounded(empty))

            val base = """{"schemaVersion":3,"skin":"AMBIENT_HORIZON"}"""
            val exactMax = File(tempDir, "exact.json").apply {
                val padLen = SettingsBackupCodec.MAX_BACKUP_BYTES - base.length
                writeText(base + " ".repeat(padLen))
            }
            assertEquals(SettingsBackupCodec.MAX_BACKUP_BYTES.toLong(), exactMax.length())
            assertNotNull(SettingsBackupCodec.readBounded(exactMax))

            val overMax = File(tempDir, "over.json").apply {
                val padLen = SettingsBackupCodec.MAX_BACKUP_BYTES - base.length + 1
                writeText(base + " ".repeat(padLen))
            }
            assertEquals((SettingsBackupCodec.MAX_BACKUP_BYTES + 1).toLong(), overMax.length())
            assertNull(SettingsBackupCodec.readBounded(overMax))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backupFileIo_rejectsDirectoryMissingCorruptAndSymlinkTargets() {
        val tempDir = Files.createTempDirectory("lacetti-backup-sec").toFile()
        val outside = Files.createTempDirectory("lacetti-backup-out").toFile()
        try {
            assertNull(SettingsBackupCodec.readBounded(File(tempDir, "missing.json")))
            assertNull(SettingsBackupCodec.readBounded(tempDir))

            val corrupt = File(tempDir, "corrupt.json").apply { writeText("{{corrupt") }
            assertNull(SettingsBackupCodec.readBounded(corrupt))

            val realTarget = File(outside, "target.json").apply {
                writeText(SettingsBackupCodec.encode(sampleSnapshot()))
            }
            val symTarget = File(tempDir, "sym.json")
            if (runCatching { Files.createSymbolicLink(symTarget.toPath(), realTarget.toPath()); true }.getOrDefault(false)) {
                assertNull(SettingsBackupCodec.readBounded(symTarget))
                assertFalse(SettingsBackupCodec.writeAtomic(symTarget, sampleSnapshot()))
            }
        } finally {
            tempDir.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun isValidPackageName_enforcesRegexLength128CapAndRejectsTraversalAndInjection() {
        assertTrue(SettingsBackupCodec.isValidPackageName("ru.yandex.yandexmaps"))
        assertTrue(SettingsBackupCodec.isValidPackageName("com.xyauto.dspSetting"))
        assertTrue(SettingsBackupCodec.isValidPackageName("a.b_1.C2"))

        val exact128 = "a." + "b".repeat(126)
        assertEquals(128, exact128.length)
        assertTrue(SettingsBackupCodec.isValidPackageName(exact128))
        assertFalse(SettingsBackupCodec.isValidPackageName(exact128 + "c"))

        assertFalse(SettingsBackupCodec.isValidPackageName(""))
        assertFalse(SettingsBackupCodec.isValidPackageName("singleSegment"))
        assertFalse(SettingsBackupCodec.isValidPackageName("1com.example.app"))
        assertFalse(SettingsBackupCodec.isValidPackageName("com.my-app.test"))
        assertFalse(SettingsBackupCodec.isValidPackageName("../etc.passwd"))
        assertFalse(SettingsBackupCodec.isValidPackageName("com.app;rm -rf"))
        assertFalse(SettingsBackupCodec.isValidPackageName("com.app\n.next"))
    }

    @Test
    fun sanitizePinnedPackages_trimsDeduplicatesFiltersInvalidAndCapsAtEight() {
        val raw = listOf(
            "  ru.yandex.yandexmaps ",
            "invalid",
            "../bad.pkg",
            "ru.yandex.yandexmaps",
            "com.app.p1",
            "com.app.p2",
            "com.app.p3",
            "com.app.p4",
            "com.app.p5",
            "com.app.p6",
            "com.app.p7",
            "com.app.p8",
            "com.app.p9"
        )
        val sanitized = SettingsBackupCodec.sanitizePinnedPackages(raw)
        assertEquals(
            listOf(
                "ru.yandex.yandexmaps",
                "com.app.p1",
                "com.app.p2",
                "com.app.p3",
                "com.app.p4",
                "com.app.p5",
                "com.app.p6",
                "com.app.p7"
            ),
            sanitized
        )
        assertTrue(SettingsBackupCodec.sanitizePinnedPackages(emptyList()).isEmpty())
    }

    // -------------------------------------------------------------------------
    // 3. LauncherPrefs (slotsForCurrentSkin & sanitizeVehicleName) (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun launcherPrefs_slotsForCurrentSkin_returnsStoredSlotsOrSkinDefaultFallback() {
        val customSlots = WidgetLayoutEngine.toggleVisibility(
            WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT),
            WidgetType.RADIO
        )
        val withCustom = LauncherPrefs(
            skin = LauncherSkin.TEYES_COCKPIT,
            slotsBySkin = mapOf(LauncherSkin.TEYES_COCKPIT to customSlots)
        )
        assertEquals(customSlots, withCustom.slotsForCurrentSkin())

        for (skin in LauncherSkin.entries) {
            val missingMap = LauncherPrefs(skin = skin, slotsBySkin = emptyMap())
            assertEquals(WidgetLayoutEngine.defaultSlotsFor(skin), missingMap.slotsForCurrentSkin())
        }
    }

    @Test
    fun launcherPrefs_sanitizeVehicleName_enforcesExact24CharLimitAndTrimsTrailingSpaceAfterCut() {
        val exact24 = "A".repeat(LauncherPrefs.MAX_VEHICLE_NAME_LEN)
        assertEquals(exact24, LauncherPrefs.sanitizeVehicleName(exact24))
        assertEquals(exact24, LauncherPrefs.sanitizeVehicleName(exact24 + "XYZ"))

        // 23 chars + space + suffix -> cut at 24 leaves trailing space, which must be trimmed to 23
        val cutAtSpace = "B".repeat(23) + " extra"
        assertEquals("B".repeat(23), LauncherPrefs.sanitizeVehicleName(cutAtSpace))
    }

    @Test
    fun launcherPrefs_sanitizeVehicleName_stripsControlCharsNullBlankAndLongLeadingWhitespace() {
        assertEquals("", LauncherPrefs.sanitizeVehicleName(null))
        assertEquals("", LauncherPrefs.sanitizeVehicleName(""))
        assertEquals("", LauncherPrefs.sanitizeVehicleName("  \t\r\n  "))
        assertEquals("", LauncherPrefs.sanitizeVehicleName("\u0000\u0007\u001F\u007F"))
        assertEquals("", LauncherPrefs.sanitizeVehicleName(" ".repeat(260) + "Lacetti"))
        assertEquals("Car A B", LauncherPrefs.sanitizeVehicleName("\u0000Car\n\tA\r\u001FB"))
    }

    @Test
    fun launcherPrefs_sanitizeVehicleName_preservesCyrillicLatinDigitsAndCollapsesSpaces() {
        assertEquals("Лачетти 1.6 SX", LauncherPrefs.sanitizeVehicleName("  Лачетти   1.6\tSX  "))
        assertEquals("Chevrolet J200", LauncherPrefs.sanitizeVehicleName("Chevrolet    J200"))
    }

    @Test
    fun launcherPrefs_sanitizeVehicleName_isIdempotentAcrossHostileAndNormalInputs() {
        val samples = listOf(null, "", "   ", "Лачетти\n1.6", "A".repeat(40), "\u0000X\u007FY")
        for (s in samples) {
            val once = LauncherPrefs.sanitizeVehicleName(s)
            val twice = LauncherPrefs.sanitizeVehicleName(once)
            assertEquals(once, twice)
        }
    }

    // -------------------------------------------------------------------------
    // 4. PrefsStore reactive & layout APIs (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun prefsStore_updatePrefs_sanitizesHuesMaintenanceVehicleAndPersistsDiff() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-react").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val store = PrefsStore(FakePrefsContext(sp, tempDir))
            assertTrue(sp.awaitCommitsAtLeast(1)) // initial seed commit

            store.updatePrefs { cur ->
                cur.copy(
                    skin = LauncherSkin.NIGHT_DRIVE,
                    accentHue = -15f,
                    textHue = Float.NaN,
                    vehicleName = "  Lacetti\tPro  ",
                    autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 500, nightPercent = -10),
                    radioCustomLabels = mapOf(1023 to "  Маяк ", 500 to "Bad"),
                    obdLiveEnabled = true,
                    // updatePrefs intentionally protects slotsBySkin & pinnedPackages
                    pinnedPackages = emptyList()
                )
            }

            val st = store.state.value
            assertEquals(LauncherSkin.NIGHT_DRIVE, st.skin)
            assertEquals(345f, st.accentHue, 1e-4f)
            assertEquals(195f, st.textHue, 1e-4f)
            assertEquals("Lacetti Pro", st.vehicleName)
            assertEquals(mapOf(1023 to "Маяк"), st.radioCustomLabels)
            assertTrue(st.obdLiveEnabled)
            assertTrue(st.autoBrightness.dayPercent in 10..100)
            assertTrue(st.autoBrightness.nightPercent in 5..100)
            assertEquals(LauncherPrefs.DEFAULT_PINNED_PACKAGES, st.pinnedPackages)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun prefsStore_editLayout_supportsAllSixLayoutCommandsAcrossMultipleSkins() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-layout").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val store = PrefsStore(FakePrefsContext(sp, tempDir))
            val skin = LauncherSkin.TEYES_COCKPIT
            val defaults = WidgetLayoutEngine.defaultSlotsFor(skin)

            // Toggle visibility off then EnsureVisible back on
            store.editLayout(LayoutCommand.Toggle(WidgetType.WEATHER), skin)
            assertFalse(store.state.value.slotsBySkin[skin]!!.first { it.type == WidgetType.WEATHER }.visible)

            store.editLayout(LayoutCommand.EnsureVisible(WidgetType.WEATHER), skin)
            assertTrue(store.state.value.slotsBySkin[skin]!!.first { it.type == WidgetType.WEATHER }.visible)

            // CycleSize
            val prevSize = store.state.value.slotsBySkin[skin]!!.first { it.type == WidgetType.MEDIA }.size
            store.editLayout(LayoutCommand.CycleSize(WidgetType.MEDIA), skin)
            val nextSize = store.state.value.slotsBySkin[skin]!!.first { it.type == WidgetType.MEDIA }.size
            assertEquals(prevSize.next(), nextSize)
            assertTrue(nextSize in WidgetSize.entries)

            // Move & MoveInGroup
            val firstType = store.state.value.slotsBySkin[skin]!![0].type
            store.editLayout(LayoutCommand.Move(firstType, +1), skin)
            assertEquals(firstType, store.state.value.slotsBySkin[skin]!![1].type)

            val group = store.state.value.slotsBySkin[skin]!!.take(3).map { it.type }
            store.editLayout(LayoutCommand.MoveInGroup(group[0], group, +1), skin)
            assertEquals(group[0], store.state.value.slotsBySkin[skin]!![1].type)

            // ResetToDefault restores exact skin defaults
            store.editLayout(LayoutCommand.ResetToDefault, skin)
            assertEquals(defaults, store.state.value.slotsBySkin[skin])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun prefsStore_editPinnedPackage_togglesRespectsRemoveOnlyValidatesNamesAndCapsAtEight() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-pins").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val ctx = FakePrefsContext(sp, tempDir)
            val store = PrefsStore(ctx)

            // Blank, invalid, and removeOnly on non-present package are no-ops
            val initial = store.state.value.pinnedPackages
            store.editPinnedPackage("   ")
            store.editPinnedPackage("invalidPkg")
            store.editPinnedPackage("com.new.app", removeOnly = true)
            assertEquals(initial, store.state.value.pinnedPackages)

            // Add up to cap 8
            store.editPinnedPackage("com.extra.one")
            store.editPinnedPackage("com.extra.two")
            store.editPinnedPackage("com.extra.three") // exceeds cap 8 -> ignored
            assertEquals(8, store.state.value.pinnedPackages.size)
            assertFalse("com.extra.three" in store.state.value.pinnedPackages)

            // Remove all pinned packages -> writes __EMPTY__ sentinel and reloads as emptyList()
            for (pkg in store.state.value.pinnedPackages.toList()) {
                store.editPinnedPackage(pkg, removeOnly = true)
            }
            assertTrue(store.state.value.pinnedPackages.isEmpty())
            val reloaded = PrefsStore(ctx)
            assertTrue("Reload after removing all pins must stay empty, not revert to defaults", reloaded.state.value.pinnedPackages.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun prefsStore_radioCustomLabelsCodec_roundTripsAndRejectsOversizeOrCorruptTokens() {
        assertEquals("", PrefsStore.encodeRadioCustomLabels(emptyMap()))
        assertTrue(PrefsStore.decodeRadioCustomLabels(null).isEmpty())
        assertTrue(PrefsStore.decodeRadioCustomLabels("   ").isEmpty())

        val labels = mapOf(1023 to "Маяк", 1043 to "Европа+", 875 to "Старт", 1080 to "Финиш")
        val encoded = PrefsStore.encodeRadioCustomLabels(labels)
        assertEquals(labels, PrefsStore.decodeRadioCustomLabels(encoded))

        // Corrupt tokens, missing '=', out-of-band frequencies skipped; duplicate key uses latest
        val messy = "bad|=noname|1023=|874=Low|1081=High|1023=First|1023=Second"
        assertEquals(mapOf(1023 to "Second"), PrefsStore.decodeRadioCustomLabels(messy))

        // Exact 512 char cap accepted, 513 rejected
        val head = "1023=Mayak|"
        assertEquals(mapOf(1023 to "Mayak"), PrefsStore.decodeRadioCustomLabels(head + "z".repeat(512 - head.length)))
        assertTrue(PrefsStore.decodeRadioCustomLabels(head + "z".repeat(513 - head.length)).isEmpty())
    }

    @Test
    fun prefsStore_reloadFromSharedPreferences_restoresReactiveLayoutAndWidgetPrefsLosslessly() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-reload").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val ctx = FakePrefsContext(sp, tempDir)
            val store1 = PrefsStore(ctx)
            assertTrue(sp.awaitCommitsAtLeast(1))

            val customWp = sampleSnapshot().widgetPrefs
            store1.updatePrefs {
                it.copy(
                    skin = LauncherSkin.TEYES_COCKPIT,
                    accentHue = 120f,
                    textTintMode = TextTintMode.ACCENT_TINTED,
                    themeOverride = ThemeOverrideMode.DAY,
                    wallpaperEnabled = false,
                    speedLimitPreset = SpeedLimitPreset.OFF,
                    tripCardMode = TripCardMode.ODOMETER,
                    warmupChimeEnabled = true,
                    widgetPrefs = customWp,
                    vehicleName = "Кемерово Авто"
                )
            }
            store1.editLayout(LayoutCommand.Toggle(WidgetType.OBD_GAUGES), LauncherSkin.TEYES_COCKPIT)
            store1.editPinnedPackage("com.custom.dashcam")

            val store2 = PrefsStore(ctx)
            assertEquals(store1.state.value, store2.state.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 5. PrefsStore background & backup APIs (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun prefsStore_recordRadioState_clampsPersistsAndDoesNotMutateReactiveStateFlow() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-radio").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val ctx = FakePrefsContext(sp, tempDir)
            val store = PrefsStore(ctx)
            val reactiveBefore = store.state.value

            // NaN ignored; out-of-band clamped to [87.5, 108.0]
            store.recordRadioState(lastFreqMhz = Double.NaN)
            assertEquals(102.3, store.background.lastRadioFreqMhz, 1e-6)

            store.recordRadioState(lastFreqMhz = 120.0, presetsTenths = listOf(800, 1023, 1043, 1090))
            assertEquals(108.0, store.background.lastRadioFreqMhz, 1e-6)
            assertEquals(FmRadioPresets.normalize(listOf(800, 1023, 1043, 1090)), store.background.radioPresetsTenths)
            // Reactive StateFlow remains untouched
            assertEquals(reactiveBefore, store.state.value)

            val reloaded = PrefsStore(ctx)
            assertEquals(108.0, reloaded.background.lastRadioFreqMhz, 1e-6)
            assertEquals(store.background.radioPresetsTenths, reloaded.background.radioPresetsTenths)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun prefsStore_recordTelemetrySnapshot_validatesCoordsSanitizesCountersAndReloads() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-telem").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val ctx = FakePrefsContext(sp, tempDir)
            val store = PrefsStore(ctx)
            assertTrue(sp.awaitCommitsAtLeast(1))
            val c0 = sp.currentCommitCount()

            store.recordTelemetrySnapshot(lat = 55.355, lon = 86.087, gpsDistanceKm = 42.5, engineSeconds = 3_600L)
            assertTrue(sp.awaitCommitsAtLeast(c0 + 1))

            // Hostile NaN / out-of-range coords must NOT overwrite prior valid coords
            store.recordTelemetrySnapshot(lat = Double.NaN, lon = 86.0, gpsDistanceKm = -50.0, engineSeconds = -99L)
            assertTrue(sp.awaitCommitsAtLeast(c0 + 2))
            assertEquals(55.355, store.background.lastLat, 1e-6)
            assertEquals(86.087, store.background.lastLon, 1e-6)
            assertEquals(0.0, store.background.totalGpsDistanceKm, 1e-6)
            assertEquals(0L, store.background.totalEngineSeconds)

            store.recordTelemetrySnapshot(lat = 54.98, lon = 82.90, gpsDistanceKm = 123.4, engineSeconds = 9_000L)
            assertTrue(sp.awaitCommitsAtLeast(c0 + 3))

            val reloaded = PrefsStore(ctx)
            assertEquals(54.98, reloaded.background.lastLat, 1e-6)
            assertEquals(82.90, reloaded.background.lastLon, 1e-6)
            assertEquals(123.4, reloaded.background.totalGpsDistanceKm, 1e-6)
            assertEquals(9_000L, reloaded.background.totalEngineSeconds)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun prefsStore_saveWeather_clampsOptionalMetricsClearsNullOptionalsAndReloadsOffline() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-weather").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val ctx = FakePrefsContext(sp, tempDir)
            val store = PrefsStore(ctx)
            assertTrue(sp.awaitCommitsAtLeast(1))
            val c0 = sp.currentCommitCount()

            val wx = WeatherInfo(
                tempC = -12, feelsLikeC = -18, minC = -20, maxC = -8, windKmh = 14,
                wmoCode = 73, conditionRu = "Снег", iconSymbol = "❄",
                updatedAtMs = 1_700_000_000_000L, isOfflineCache = false,
                humidityPercent = 150, pressureMmHg = 999
            )
            store.saveWeather(wx)
            assertTrue(sp.awaitCommitsAtLeast(c0 + 1))
            assertEquals(100, store.background.cachedWeather?.humidityPercent)
            assertEquals(850, store.background.cachedWeather?.pressureMmHg)

            val reloaded1 = PrefsStore(ctx)
            assertTrue(reloaded1.background.cachedWeather!!.isOfflineCache)
            assertEquals(100, reloaded1.background.cachedWeather!!.humidityPercent)
            assertEquals(850, reloaded1.background.cachedWeather!!.pressureMmHg)

            // Saving weather with null optional fields removes stale keys
            store.saveWeather(wx.copy(humidityPercent = null, pressureMmHg = null))
            assertTrue(sp.awaitCommitsAtLeast(c0 + 2))
            val reloaded2 = PrefsStore(ctx)
            assertNull(reloaded2.background.cachedWeather!!.humidityPercent)
            assertNull(reloaded2.background.cachedWeather!!.pressureMmHg)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun prefsStore_runBackup_handlesMissingExportMutateImportRoundTripAndCorruptFailure() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-backup").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val ctx = FakePrefsContext(sp, tempDir)
            val store = PrefsStore(ctx)
            assertTrue(sp.awaitCommitsAtLeast(1))

            // Missing backup -> Failed
            assertTrue(store.runBackup(BackupOp.IMPORT) is BackupOutcome.Failed)

            // Populate & Export
            val c0 = sp.currentCommitCount()
            store.updatePrefs { it.copy(skin = LauncherSkin.TEYES_COCKPIT, vehicleName = "BackupCar", accentHue = 90f) }
            store.recordRadioState(presetsTenths = listOf(885, 920, 1005, 1043))
            store.recordTelemetrySnapshot(gpsDistanceKm = 55.5, engineSeconds = 4_200L)
            assertTrue(sp.awaitCommitsAtLeast(c0 + 1))

            val exported = store.runBackup(BackupOp.EXPORT)
            assertTrue(exported is BackupOutcome.Exported)
            val backupFile = (exported as BackupOutcome.Exported).file
            assertTrue(backupFile.isFile)

            // Mutate state heavily
            val c1 = sp.currentCommitCount()
            store.updatePrefs { it.copy(skin = LauncherSkin.NIGHT_DRIVE, vehicleName = "Mutated", accentHue = 10f) }
            store.recordTelemetrySnapshot(gpsDistanceKm = 1.0, engineSeconds = 10L)
            assertTrue(sp.awaitCommitsAtLeast(c1 + 1))

            // Import restores exported snapshot
            val c2 = sp.currentCommitCount()
            val imported = store.runBackup(BackupOp.IMPORT)
            assertTrue(imported is BackupOutcome.Imported)
            assertTrue(sp.awaitCommitsAtLeast(c2 + 1))
            assertEquals(LauncherSkin.TEYES_COCKPIT, store.state.value.skin)
            assertEquals("BackupCar", store.state.value.vehicleName)
            assertEquals(55.5, store.background.totalGpsDistanceKm, 1e-6)
            assertEquals(4_200L, store.background.totalEngineSeconds)

            // Corrupt backup file fails cleanly without mutating state
            backupFile.writeText("{{{corrupted")
            val failed = store.runBackup(BackupOp.IMPORT)
            assertTrue(failed is BackupOutcome.Failed)
            assertEquals("BackupCar", store.state.value.vehicleName)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun prefsStore_concurrentReactiveAndBackgroundWritesPreserveIntegrityWithoutRaces() {
        val tempDir = Files.createTempDirectory("lacetti-prefs-conc").toFile()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val sp = InMemorySharedPreferences()
            val store = PrefsStore(FakePrefsContext(sp, tempDir))
            assertTrue(sp.awaitCommitsAtLeast(1))
            val err = AtomicBoolean(false)
            val done = CountDownLatch(4)

            pool.submit {
                try {
                    repeat(60) { i -> store.updatePrefs { it.copy(accentHue = (i * 5f) % 360f, vehicleName = "Car $i") } }
                } catch (_: Throwable) { err.set(true) } finally { done.countDown() }
            }
            pool.submit {
                try {
                    repeat(60) { i -> store.recordRadioState(lastFreqMhz = 88.0 + (i % 20) * 0.5) }
                } catch (_: Throwable) { err.set(true) } finally { done.countDown() }
            }
            pool.submit {
                try {
                    repeat(60) { i -> store.recordTelemetrySnapshot(gpsDistanceKm = i.toDouble(), engineSeconds = i * 60L) }
                } catch (_: Throwable) { err.set(true) } finally { done.countDown() }
            }
            pool.submit {
                try {
                    repeat(60) { i ->
                        store.saveWeather(
                            WeatherInfo(
                                tempC = i - 20, feelsLikeC = i - 22, minC = -25, maxC = 10, windKmh = 5,
                                wmoCode = 0, conditionRu = "Ясно", iconSymbol = "☀", updatedAtMs = 10_000L + i
                            )
                        )
                    }
                } catch (_: Throwable) { err.set(true) } finally { done.countDown() }
            }

            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertFalse("Concurrent PrefsStore operations threw an exception", err.get())
            assertTrue(sp.keysSnapshot().isNotEmpty())
            assertTrue(store.background.lastRadioFreqMhz in 87.5..108.0)
        } finally {
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 6. Stage-2 Hardening & Race Tests (AT5, BT2)
    // -------------------------------------------------------------------------

    /** Android-faithful strict SharedPreferences throwing ClassCastException on wrong value types + optional commit barrier. */
    private class StrictTypeSharedPreferences(
        private val initialRaw: Map<String, Any?> = emptyMap(),
        private val firstCommitEntered: CountDownLatch? = null,
        private val firstCommitRelease: CountDownLatch? = null
    ) : SharedPreferences {
        private val lock = ReentrantLock()
        private val commitCond = lock.newCondition()
        private val data = LinkedHashMap<String, Any?>(initialRaw)
        private var commitCount = 0
        private val firstCommitBlocked = AtomicBoolean(false)

        fun awaitCommitsAtLeast(target: Int, timeoutMs: Long = 5_000L): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            lock.withLock {
                while (commitCount < target) {
                    val rem = deadline - System.nanoTime()
                    if (rem <= 0L) return false
                    commitCond.awaitNanos(rem)
                }
                return true
            }
        }

        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(data) }
        override fun getString(key: String?, defValue: String?): String? = lock.withLock {
            if (key == null || !data.containsKey(key)) defValue else data[key] as String?
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = lock.withLock {
            if (key == null || !data.containsKey(key)) defValues else (data[key] as Set<String>?)?.toMutableSet()
        }

        override fun getInt(key: String?, defValue: Int): Int = lock.withLock {
            if (key == null || !data.containsKey(key)) defValue else data[key] as Int
        }

        override fun getLong(key: String?, defValue: Long): Long = lock.withLock {
            if (key == null || !data.containsKey(key)) defValue else data[key] as Long
        }

        override fun getFloat(key: String?, defValue: Float): Float = lock.withLock {
            if (key == null || !data.containsKey(key)) defValue else data[key] as Float
        }

        override fun getBoolean(key: String?, defValue: Boolean): Boolean = lock.withLock {
            if (key == null || !data.containsKey(key)) defValue else data[key] as Boolean
        }

        override fun contains(key: String?): Boolean = lock.withLock { key != null && data.containsKey(key) }
        override fun edit(): SharedPreferences.Editor = StrictEditor()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class StrictEditor : SharedPreferences.Editor {
            private val writes = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(k: String?, v: String?): SharedPreferences.Editor = apply {
                if (k != null) { if (v == null) removals += k else { writes[k] = v; removals -= k } }
            }
            override fun putStringSet(k: String?, v: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (k != null) { if (v == null) removals += k else { writes[k] = v.toSet(); removals -= k } }
            }
            override fun putInt(k: String?, v: Int): SharedPreferences.Editor = apply {
                if (k != null) { writes[k] = v; removals -= k }
            }
            override fun putLong(k: String?, v: Long): SharedPreferences.Editor = apply {
                if (k != null) { writes[k] = v; removals -= k }
            }
            override fun putFloat(k: String?, v: Float): SharedPreferences.Editor = apply {
                if (k != null) { writes[k] = v; removals -= k }
            }
            override fun putBoolean(k: String?, v: Boolean): SharedPreferences.Editor = apply {
                if (k != null) { writes[k] = v; removals -= k }
            }
            override fun remove(k: String?): SharedPreferences.Editor = apply {
                if (k != null) { writes.remove(k); removals += k }
            }
            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true; writes.clear(); removals.clear()
            }
            override fun commit(): Boolean {
                if (firstCommitEntered != null && firstCommitRelease != null &&
                    firstCommitBlocked.compareAndSet(false, true)
                ) {
                    firstCommitEntered.countDown()
                    firstCommitRelease.await(5, TimeUnit.SECONDS)
                }
                flush(isCommit = true)
                return true
            }
            override fun apply() { flush(isCommit = false) }

            private fun flush(isCommit: Boolean) {
                lock.withLock {
                    if (clearAll) data.clear()
                    removals.forEach { data.remove(it) }
                    data.putAll(writes)
                    if (isCommit) {
                        commitCount++
                        commitCond.signalAll()
                    }
                }
            }
        }
    }

    @Test
    fun prefsStore_coldBootSurvivesWrongTypesForAllKeysAndHostile10KbPinnedApps() {
        // AT5: Android-faithful ClassCastException injection on every key in loadInitial() & loadCachedWeather()
        val tempDir = Files.createTempDirectory("lacetti-prefs-corrupt").toFile()
        try {
            val corruptedRaw = mapOf<String, Any?>(
                "skin" to 42,
                "accent_hue" to "not_a_float",
                "text_tint_mode" to true,
                "text_hue" to 999,
                "theme_override" to 3.14f,
                "wallpaper_enabled" to "yes",
                "slots_v3_AMBIENT_HORIZON" to 123,
                "slots_v3_TEYES_COCKPIT" to false,
                "slots_v3_NIGHT_DRIVE" to 456L,
                "pinned_apps" to 789,
                "app_widget_id" to "not_an_int",
                "last_lat" to "lat",
                "last_lon" to true,
                "last_radio_freq" to "102.3",
                "radio_presets_tenths" to 555,
                "radio_custom_labels" to 666,
                "speed_limit_preset" to 777,
                "auto_launch_target" to false,
                "obd_live_enabled" to "true",
                "trip_card_mode" to 888,
                "warmup_chime_enabled" to 1,
                "auto_bright_enabled" to "no",
                "auto_bright_day_pct" to "bright",
                "auto_bright_night_pct" to "dim",
                "odo_base_km" to "zero",
                "total_gps_km" to "gps",
                "total_engine_sec" to "eng",
                "grm_start_odo_km" to "bad",
                "plugs_start_odo_km" to "bad",
                "brake_start_odo_km" to "bad",
                "vehicle_name" to 9999,
                "weather_updated" to 1_700_000_000_000L, // valid Long triggers loadCachedWeather()
                "weather_temp" to "cold",
                "weather_feels" to "colder",
                "weather_min" to "lo",
                "weather_max" to "hi",
                "weather_wind" to "gust",
                "weather_code" to "snow",
                "weather_cond" to 12345,
                "weather_icon" to 67890,
                "weather_humidity" to "humid",
                "weather_pressure_mmhg" to "high"
            )
            val sp = StrictTypeSharedPreferences(corruptedRaw)
            val store = PrefsStore(FakePrefsContext(sp, tempDir))
            val st = store.state.value
            assertEquals(LauncherSkin.AMBIENT_HORIZON, st.skin)
            assertEquals(205f, st.accentHue, 1e-4f)
            assertEquals(195f, st.textHue, 1e-4f)
            assertTrue(st.wallpaperEnabled)
            assertEquals(-1, st.appWidgetId)
            assertEquals(LauncherPrefs.DEFAULT_PINNED_PACKAGES, st.pinnedPackages)
            assertNotNull(store.background.cachedWeather)
            assertEquals("Ясно", store.background.cachedWeather!!.conditionRu)
            assertEquals("☀", store.background.cachedWeather!!.iconSymbol)

            // updatePrefs must keep background-owned fields pinned to prev.*
            store.updatePrefs { cur ->
                cur.copy(
                    lastLat = 12.34,
                    lastLon = 56.78,
                    lastRadioFreqMhz = 99.9,
                    cachedWeather = null,
                    vehicleName = "SafeCar"
                )
            }
            assertEquals(LauncherPrefs.DEFAULT_LAT_KEMEROVO, store.state.value.lastLat, 1e-6)
            assertEquals(LauncherPrefs.DEFAULT_LON_KEMEROVO, store.state.value.lastLon, 1e-6)
            assertEquals(102.3, store.state.value.lastRadioFreqMhz, 1e-6)
            assertNotNull(store.state.value.cachedWeather)
            assertEquals("SafeCar", store.state.value.vehicleName)

            // Hostile 10 KB pinned_apps + invalid package filtering on load
            val hugePinned = StrictTypeSharedPreferences(
                mapOf("pinned_apps" to "../evil|".repeat(1_500))
            )
            val storeHuge = PrefsStore(FakePrefsContext(hugePinned, tempDir))
            assertEquals(LauncherPrefs.DEFAULT_PINNED_PACKAGES, storeHuge.state.value.pinnedPackages)

            val mixedPinned = StrictTypeSharedPreferences(
                mapOf("pinned_apps" to "../bad.pkg|ru.yandex.music|singleword|com.spotify.music|ru.yandex.music")
            )
            val storeMixed = PrefsStore(FakePrefsContext(mixedPinned, tempDir))
            assertEquals(listOf("ru.yandex.music", "com.spotify.music"), storeMixed.state.value.pinnedPackages)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun settingsBackupCodec_rejectsNonEmptyDirectoryTargetAndSurvivesTypeConfusionFuzzer() {
        // AT5: non-empty directory at targetFile must fail cleanly without relocating dir to .bak
        val tempDir = Files.createTempDirectory("lacetti-backup-dircol").toFile()
        try {
            val dirTarget = File(tempDir, "backup.json").apply { mkdirs() }
            val insideFile = File(dirTarget, "precious.txt").apply { writeText("preserve") }
            assertFalse(SettingsBackupCodec.writeAtomic(dirTarget, sampleSnapshot()))
            assertTrue("Directory target must remain intact", dirTarget.isDirectory)
            assertTrue("File inside target directory must survive", insideFile.isFile)
            assertFalse(File(tempDir, "backup.json.bak").exists())
            assertFalse(File(tempDir, "backup.json.tmp").exists())
        } finally {
            tempDir.deleteRecursively()
        }

        // AT5: v1/v2/v3 JSON type-confusion property fuzzer
        val hostileValues = listOf<Any>(
            JSONObject(),
            JSONArray().put("x").put(1),
            true,
            false,
            JSONObject.NULL,
            1e39,
            -1e39,
            "not_expected_type",
            -999_999_999L
        )
        val allFields = listOf(
            "skin", "accentHue", "textTintMode", "textHue", "themeOverride",
            "wallpaperEnabled", "slotsBySkin", "pinnedPackages", "radioPresetsTenths",
            "speedLimitPreset", "autoLaunchTarget", "obdLiveEnabled", "tripCardMode",
            "warmupChimeEnabled", "autoBrightness", "radioCustomLabels", "maintenance",
            "vehicleName", "widgetPrefs", "unknownFutureField"
        )
        for (version in listOf(1, 2, 3)) {
            for ((idx, hostile) in hostileValues.withIndex()) {
                val root = JSONObject().put("schemaVersion", version)
                for (field in allFields) {
                    root.put(field, hostile)
                }
                val decoded = SettingsBackupCodec.decode(root.toString())
                assertNotNull("v$version hostile #$idx must decode cleanly to safe defaults", decoded)
                decoded!!
                assertTrue(decoded.accentHue.isFinite() && decoded.accentHue in 0f..360f)
                assertTrue(decoded.textHue.isFinite() && decoded.textHue in 0f..360f)
                assertTrue(decoded.pinnedPackages.size <= 8)
                assertTrue(decoded.pinnedPackages.all { SettingsBackupCodec.isValidPackageName(it) })
                assertEquals(FmRadioPresets.PRESET_COUNT, decoded.radioPresetsTenths.size)
                assertTrue(decoded.totalGpsDistanceKm in 0.0..MaintenanceConfig.MAX_ODOMETER_KM)
                assertTrue(decoded.totalEngineSeconds >= 0L)
                assertTrue(decoded.vehicleName.length <= LauncherPrefs.MAX_VEHICLE_NAME_LEN)
            }
        }
    }

    @Test
    fun prefsStore_firstBootDelayedSeedCommitNeverOverwritesUpdatePrefsOrBackupImport() {
        // BT2 Case A: block first-boot seed commit while updatePrefs sets non-zero start odometers
        val tempDirA = Files.createTempDirectory("lacetti-prefs-bt2a").toFile()
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val sp = StrictTypeSharedPreferences(firstCommitEntered = entered, firstCommitRelease = release)
            val ctx = FakePrefsContext(sp, tempDirA)
            val store = PrefsStore(ctx)
            assertTrue("First-boot seed commit must start on LacettiPrefsIO", entered.await(5, TimeUnit.SECONDS))

            store.updatePrefs { cur ->
                cur.copy(
                    maintenanceConfig = cur.maintenanceConfig.copy(
                        grmStartOdoKm = 120_000.0,
                        plugsStartOdoKm = 135_000.0,
                        brakeFluidStartOdoKm = 140_000.0
                    )
                )
            }
            release.countDown()
            assertTrue(sp.awaitCommitsAtLeast(1))

            val reloaded = PrefsStore(ctx)
            assertEquals(120_000.0, reloaded.state.value.maintenanceConfig.grmStartOdoKm, 1e-6)
            assertEquals(135_000.0, reloaded.state.value.maintenanceConfig.plugsStartOdoKm, 1e-6)
            assertEquals(140_000.0, reloaded.state.value.maintenanceConfig.brakeFluidStartOdoKm, 1e-6)
        } finally {
            tempDirA.deleteRecursively()
        }

        // BT2 Case B: block first-boot seed commit while runBackup(IMPORT) restores non-zero start odometers
        val tempDirB = Files.createTempDirectory("lacetti-prefs-bt2b").toFile()
        try {
            val snap = sampleSnapshot()
            assertTrue(SettingsBackupCodec.writeAtomic(File(tempDirB, "backup.json"), snap))

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val sp = StrictTypeSharedPreferences(firstCommitEntered = entered, firstCommitRelease = release)
            val ctx = FakePrefsContext(sp, tempDirB)
            val store = PrefsStore(ctx)
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val outcome = store.runBackup(BackupOp.IMPORT)
            assertTrue("Expected BackupOutcome.Imported, got $outcome", outcome is BackupOutcome.Imported)
            release.countDown()
            assertTrue(sp.awaitCommitsAtLeast(2))

            val reloaded = PrefsStore(ctx)
            assertEquals(120_000.0, reloaded.state.value.maintenanceConfig.grmStartOdoKm, 1e-6)
            assertEquals(135_000.0, reloaded.state.value.maintenanceConfig.plugsStartOdoKm, 1e-6)
            assertEquals(140_000.0, reloaded.state.value.maintenanceConfig.brakeFluidStartOdoKm, 1e-6)
        } finally {
            tempDirB.deleteRecursively()
        }
    }
}
