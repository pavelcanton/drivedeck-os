package tools.hulauncher.integration

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.applyRadioCustomLabelEdit
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.BackupOutcome
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.ServiceSchedule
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
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.KeypadInputMode
import tools.hulauncher.ui.components.KeypadKey
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.TripCardTier
import tools.hulauncher.ui.components.applyKeypadKey
import tools.hulauncher.ui.components.formatDateMaskRu
import tools.hulauncher.ui.components.formatDigitGrouping
import tools.hulauncher.ui.components.parseKeypadInt
import tools.hulauncher.ui.components.resolveEditBarLayout
import tools.hulauncher.ui.components.resolveInitialDateDigits
import tools.hulauncher.ui.screens.WidgetPickerTarget
import tools.hulauncher.ui.screens.partitionTeyesColumns
import tools.hulauncher.ui.screens.resolveTeyesColumnWeights
import tools.hulauncher.ui.screens.toWidgetPickerTarget
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class PrefsBackupSkinLayoutInteractionsTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val lock = ReentrantLock()
        private val commitCond = lock.newCondition()
        private val store = LinkedHashMap<String, Any?>()
        private var commits = 0

        fun currentCommits(): Int = lock.withLock { commits }

        fun awaitCommitsAtLeast(target: Int, timeoutMs: Long = 5_000L): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            lock.withLock {
                while (commits < target) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0L) return false
                    commitCond.awaitNanos(remaining)
                }
                return true
            }
        }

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
        override fun contains(key: String?): Boolean = lock.withLock { key != null && store.containsKey(key) }
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) if (value == null) removals += key else { pending[key] = value; removals -= key }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) if (values == null) removals += key else { pending[key] = values.toSet(); removals -= key }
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
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true; pending.clear(); removals.clear() }
            override fun commit(): Boolean { flush(isCommit = true); return true }
            override fun apply() { flush(isCommit = false) }
            private fun flush(isCommit: Boolean) = lock.withLock {
                if (clearAll) store.clear()
                for (k in removals) store.remove(k)
                for ((k, v) in pending) store[k] = v
                if (isCommit) {
                    commits++
                    commitCond.signalAll()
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

    private fun withTempDir(prefix: String, block: (File) -> Unit) {
        val dir = Files.createTempDirectory(prefix).toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun typeDigits(initial: String, text: String, maxDigits: Int, allowLeadingZero: Boolean = false): String {
        var cur = initial
        for (ch in text) {
            cur = applyKeypadKey(cur, KeypadKey.Digit(ch), maxDigits = maxDigits, allowLeadingZero = allowLeadingZero)
        }
        return cur
    }

    // =========================================================================
    // A. PrefsStore Mutation Storm -> runBackup(EXPORT) -> Fresh Store IMPORT
    // =========================================================================

    @Test
    fun prefsStoreMutationStormExportImportIntoFreshStoreIsLossless() = withTempDir("prefs-storm") { dir ->
        val sp1 = InMemorySharedPreferences()
        val store1 = PrefsStore(FakePrefsContext(sp1, dir))
        // Wait for initial seed commit
        assertTrue(sp1.awaitCommitsAtLeast(1))

        val targetMaint = MaintenanceConfig(
            odometerBaseKm = 142_500.0,
            serviceIntervalKm = 10_000,
            serviceIntervalHours = 300,
            serviceStartOdoKm = 139_000.0,
            serviceStartEngineSec = 36_000L,
            grmIntervalKm = 60_000,
            grmStartOdoKm = 110_000.0,
            plugsIntervalKm = 30_000,
            plugsStartOdoKm = 130_000.0,
            brakeFluidIntervalKm = 40_000,
            brakeFluidStartOdoKm = 125_000.0,
            osagoExpiryEpochDay = LocalDate.of(2027, 6, 15).toEpochDay()
        )
        val targetWp = WidgetPrefs(
            obdGaugeSlots = listOf(
                ObdMetricKind.COOLANT_TEMP, ObdMetricKind.SHORT_FUEL_TRIM,
                ObdMetricKind.TIMING_ADVANCE, ObdMetricKind.DTC_STATUS
            ),
            tripObdStripSlots = listOf(ObdMetricKind.ENGINE_RPM, ObdMetricKind.OBD_SPEED),
            tripCells = listOf(TripCellKind.ODOMETER, TripCellKind.OIL_REMAINING, TripCellKind.MOTO_HOURS),
            speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
            speedoSubMetric = SpeedoSubMetric.COOLANT_BATTERY,
            quickActionSlots = listOf(
                QuickActionKind.YANDEX_MAPS, QuickActionKind.RADIO_FM, QuickActionKind.CAR_SCANNER,
                QuickActionKind.NIGHT_HIGHWAY, QuickActionKind.TOGGLE_DAY_NIGHT
            ),
            weatherDetailMode = WeatherDetailMode.PRESSURE_AND_WIND
        )

        store1.updatePrefs {
            it.copy(
                skin = LauncherSkin.TEYES_COCKPIT,
                accentHue = 142.5f,
                textTintMode = TextTintMode.CUSTOM_HUE,
                textHue = 48.25f,
                themeOverride = ThemeOverrideMode.NIGHT,
                wallpaperEnabled = false,
                speedLimitPreset = SpeedLimitPreset.EXPRESS_128,
                autoLaunchTarget = AutoLaunchTarget.YANDEX_MAPS,
                obdLiveEnabled = true,
                tripCardMode = TripCardMode.SERVICE,
                maintenanceConfig = targetMaint,
                warmupChimeEnabled = true,
                autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 90, nightPercent = 20),
                radioCustomLabels = mapOf(1023 to "Маяк Сиб", 1053 to "Авто FM"),
                widgetPrefs = targetWp,
                vehicleName = "Lacetti 1.6"
            )
        }
        store1.editLayout(LayoutCommand.EnsureVisible(WidgetType.OBD_GAUGES), LauncherSkin.TEYES_COCKPIT)
        store1.editLayout(LayoutCommand.CycleSize(WidgetType.MAP_3D), LauncherSkin.AMBIENT_HORIZON)
        store1.editLayout(LayoutCommand.Move(WidgetType.WEATHER, -1), LauncherSkin.NIGHT_DRIVE)
        store1.editPinnedPackage("com.spotify.music")
        store1.recordRadioState(lastFreqMhz = 105.3, presetsTenths = listOf(880, 1023, 1053, 1079))

        val commitsBefore = sp1.currentCommits()
        store1.recordTelemetrySnapshot(lat = 55.38, lon = 86.11, gpsDistanceKm = 1_234.5, engineSeconds = 72_000L)
        store1.saveWeather(WeatherInfo(-4, -8, -9, -1, 14, 71, "Снег", "❄", 1_730_000_000_000L, false, 84, 756))
        assertTrue(sp1.awaitCommitsAtLeast(commitsBefore + 2))

        val exported = store1.runBackup(BackupOp.EXPORT)
        assertTrue("Expected Exported, got $exported", exported is BackupOutcome.Exported)
        val backupFile = (exported as BackupOutcome.Exported).file
        assertTrue(backupFile.isFile)

        // Fresh PrefsStore with brand new SharedPreferences imports backup losslessly
        val sp2 = InMemorySharedPreferences()
        val store2 = PrefsStore(FakePrefsContext(sp2, dir))
        val imported = store2.runBackup(BackupOp.IMPORT)
        assertTrue("Expected Imported, got $imported", imported is BackupOutcome.Imported)

        val s1 = store1.state.value
        val s2 = store2.state.value
        assertEquals(s1.skin, s2.skin)
        assertEquals(s1.accentHue, s2.accentHue, 1e-3f)
        assertEquals(s1.textTintMode, s2.textTintMode)
        assertEquals(s1.textHue, s2.textHue, 1e-3f)
        assertEquals(s1.themeOverride, s2.themeOverride)
        assertEquals(s1.wallpaperEnabled, s2.wallpaperEnabled)
        assertEquals(s1.slotsBySkin, s2.slotsBySkin)
        assertEquals(s1.pinnedPackages, s2.pinnedPackages)
        assertEquals(s1.speedLimitPreset, s2.speedLimitPreset)
        assertEquals(s1.autoLaunchTarget, s2.autoLaunchTarget)
        assertEquals(s1.obdLiveEnabled, s2.obdLiveEnabled)
        assertEquals(s1.tripCardMode, s2.tripCardMode)
        assertEquals(s1.maintenanceConfig, s2.maintenanceConfig)
        assertEquals(s1.warmupChimeEnabled, s2.warmupChimeEnabled)
        assertEquals(s1.autoBrightness, s2.autoBrightness)
        assertEquals(s1.radioCustomLabels, s2.radioCustomLabels)
        assertEquals(s1.widgetPrefs, s2.widgetPrefs)
        assertEquals(s1.vehicleName, s2.vehicleName)

        assertEquals(listOf(880, 1023, 1053, 1079), store2.background.radioPresetsTenths)
        assertEquals(1_234.5, store2.background.totalGpsDistanceKm, 1e-6)
        assertEquals(72_000L, store2.background.totalEngineSeconds)
    }

    @Test
    fun prefsStoreReloadFromSharedPreferencesRecoversWeatherTelemetryAndLayouts() = withTempDir("prefs-reload") { dir ->
        val sp = InMemorySharedPreferences()
        val store1 = PrefsStore(FakePrefsContext(sp, dir))
        assertTrue(sp.awaitCommitsAtLeast(1))

        val commitsBefore = sp.currentCommits()
        store1.recordTelemetrySnapshot(lat = 55.39, lon = 86.12, gpsDistanceKm = 888.8, engineSeconds = 43_200L)
        store1.saveWeather(WeatherInfo(12, 10, 6, 15, 9, 2, "Перем. облачно", "⛅", 1_730_500_000_000L, false, 64, 752))
        store1.editLayout(LayoutCommand.Toggle(WidgetType.SPEEDOMETER), LauncherSkin.AMBIENT_HORIZON)
        assertTrue(sp.awaitCommitsAtLeast(commitsBefore + 2))

        val store2 = PrefsStore(FakePrefsContext(sp, dir))
        val cached = store2.background.cachedWeather
        assertNotNull(cached)
        assertTrue(cached!!.isOfflineCache)
        assertEquals(12, cached.tempC)
        assertEquals(64, cached.humidityPercent)
        assertEquals(752, cached.pressureMmHg)
        assertEquals(55.39, store2.background.lastLat, 1e-6)
        assertEquals(86.12, store2.background.lastLon, 1e-6)
        assertEquals(888.8, store2.background.totalGpsDistanceKm, 1e-6)
        assertEquals(43_200L, store2.background.totalEngineSeconds)
        assertEquals(store1.state.value.slotsBySkin, store2.state.value.slotsBySkin)
    }

    @Test
    fun prefsStoreBackupImportHandlesMissingAndCorruptFilesWithoutDataLoss() = withTempDir("prefs-corrupt") { dir ->
        val sp = InMemorySharedPreferences()
        val store = PrefsStore(FakePrefsContext(sp, dir))
        store.updatePrefs { it.copy(vehicleName = "Safe Car", skin = LauncherSkin.NIGHT_DRIVE) }

        // Missing backup file
        val missing = store.runBackup(BackupOp.IMPORT)
        assertTrue(missing is BackupOutcome.Failed)

        // Corrupt JSON file
        File(dir, "backup.json").writeText("{not valid json", Charsets.UTF_8)
        val corrupt = store.runBackup(BackupOp.IMPORT)
        assertTrue(corrupt is BackupOutcome.Failed)
        // Existing state untouched!
        assertEquals("Safe Car", store.state.value.vehicleName)
        assertEquals(LauncherSkin.NIGHT_DRIVE, store.state.value.skin)

        // Unsupported schemaVersion=99
        File(dir, "backup.json").writeText("""{"schemaVersion":99,"skin":"AMBIENT_HORIZON"}""", Charsets.UTF_8)
        assertTrue(store.runBackup(BackupOp.IMPORT) is BackupOutcome.Failed)
        assertEquals("Safe Car", store.state.value.vehicleName)
    }

    @Test
    fun prefsStoreSanitizesHostileValuesAndMigratesLegacyV1BackupCleanly() = withTempDir("prefs-v1") { dir ->
        val sp = InMemorySharedPreferences()
        val store = PrefsStore(FakePrefsContext(sp, dir))
        store.updatePrefs {
            it.copy(
                accentHue = Float.NaN,
                textHue = -45f,
                autoBrightness = AutoBrightnessConfig(true, dayPercent = 500, nightPercent = -10),
                vehicleName = " \tLacetti\r\n" + "X".repeat(40)
            )
        }
        assertEquals(205f, store.state.value.accentHue, 1e-3f)
        assertEquals(315f, store.state.value.textHue, 1e-3f)
        assertEquals(100, store.state.value.autoBrightness.dayPercent)
        assertEquals(10, store.state.value.autoBrightness.nightPercent)
        assertEquals(LauncherPrefs.MAX_VEHICLE_NAME_LEN, store.state.value.vehicleName.length)

        // Legacy schemaVersion=1 backup lacking grm/plugs/brakeFluid startOdo and widgetPrefs
        val v1Json = """
            {
              "schemaVersion": 1,
              "skin": "NIGHT_DRIVE",
              "accentHue": 180.0,
              "maintenance": {
                "odometerBaseKm": 120000.0,
                "serviceIntervalKm": 8000,
                "serviceStartOdoKm": 118000.0,
                "totalGpsDistanceKm": 1500.0,
                "totalEngineSeconds": 36000
              }
            }
        """.trimIndent()
        File(dir, "backup.json").writeText(v1Json, Charsets.UTF_8)
        val imported = store.runBackup(BackupOp.IMPORT)
        assertTrue(imported is BackupOutcome.Imported)
        assertEquals(LauncherSkin.NIGHT_DRIVE, store.state.value.skin)
        // Missing extended startOdo fields default to current total odo (120_000 + 1_500 = 121_500)
        assertEquals(121_500.0, store.state.value.maintenanceConfig.grmStartOdoKm, 1e-6)
        assertEquals(121_500.0, store.state.value.maintenanceConfig.plugsStartOdoKm, 1e-6)
        assertEquals(WidgetPrefs(), store.state.value.widgetPrefs)
    }

    // =========================================================================
    // B. Skin Switches + Layout Engine + Teyes Columns + EditBar + TripCardTier
    // =========================================================================

    @Test
    fun skinSwitchesIsolatePerSkinSlotsAndResetToDefaultOnlyResetsTargetSkin() = withTempDir("prefs-skins") { dir ->
        val store = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))

        // Modify AMBIENT_HORIZON
        store.editLayout(LayoutCommand.Toggle(WidgetType.RADIO))
        assertTrue(store.state.value.slotsForCurrentSkin().first { it.type == WidgetType.RADIO }.visible)

        // Switch to TEYES_COCKPIT -> its own default layout is independent
        store.updatePrefs { it.copy(skin = LauncherSkin.TEYES_COCKPIT) }
        val teyesSlots = store.state.value.slotsForCurrentSkin()
        assertEquals(WidgetType.MEDIA, teyesSlots[0].type)
        store.editLayout(
            LayoutCommand.MoveInGroup(
                WidgetType.MEDIA,
                listOf(WidgetType.MEDIA, WidgetType.PINNED_APPS, WidgetType.WEATHER),
                +1
            )
        )
        assertEquals(WidgetType.PINNED_APPS, store.state.value.slotsForCurrentSkin()[0].type)

        // Switch to NIGHT_DRIVE and reset ONLY TEYES_COCKPIT
        store.updatePrefs { it.copy(skin = LauncherSkin.NIGHT_DRIVE) }
        store.editLayout(LayoutCommand.ResetToDefault, skin = LauncherSkin.TEYES_COCKPIT)
        assertEquals(
            WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT),
            store.state.value.slotsBySkin[LauncherSkin.TEYES_COCKPIT]
        )
        // AMBIENT_HORIZON edit remains intact
        assertTrue(store.state.value.slotsBySkin[LauncherSkin.AMBIENT_HORIZON]!!.first { it.type == WidgetType.RADIO }.visible)
    }

    @Test
    fun teyesColumnPartitionAndWeightsStayBalancedAcrossZeroToTenVisibleWidgets() {
        val allTeyes = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT).map { it.copy(visible = true) }
        val expectedLeftCounts = intArrayOf(0, 1, 1, 1, 2, 3, 3, 3, 3, 3, 3)

        for (count in 0..10) {
            val subset = allTeyes.take(count)
            val (left, right) = partitionTeyesColumns(subset)
            assertEquals("leftCount mismatch for count=$count", expectedLeftCounts[count], left.size)
            assertEquals("Total slots dropped for count=$count", count, left.size + right.size)
            assertEquals("Slot order altered for count=$count", subset, left + right)

            val (wLeft, wRight) = resolveTeyesColumnWeights(left.size, right.size)
            when {
                left.isEmpty() -> assertEquals(0f to 1f, wLeft to wRight)
                right.isEmpty() -> assertEquals(1f to 0f, wLeft to wRight)
                right.size >= 4 -> assertEquals(0.38f to 0.62f, wLeft to wRight)
                else -> assertEquals(0.44f to 0.56f, wLeft to wRight)
            }
        }
    }

    @Test
    fun editBarLayoutRegimesAndTripCardTierBreakpointsMatchExactDpThresholds() {
        // resolveEditBarLayout boundaries
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(widthDp = 132f, heightDp = 67.9f))
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(widthDp = 131.9f, heightDp = 60f))
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(widthDp = 141.9f, heightDp = 120f))
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(widthDp = 142f, heightDp = 120f))
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(widthDp = 217.9f, heightDp = 120f))
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, resolveEditBarLayout(widthDp = 218f, heightDp = 120f))

        // TripCardTier.fromDp breakpoints
        val tiny = TripCardTier.fromDp(140f, 88f)
        assertTrue(tiny.compact && tiny.veryCompact && tiny.ultraNarrow && !tiny.canShowObdStrip && !tiny.showModePills)
        assertEquals(0, tiny.obdWidthBucket)

        val mid = TripCardTier.fromDp(210f, 120f)
        assertTrue(mid.compact && !mid.veryCompact && mid.canShowObdStrip && mid.showModePills && !mid.largeObdStrip)
        assertEquals(1, mid.obdWidthBucket)

        val large = TripCardTier.fromDp(300f, 150f)
        assertTrue(!large.compact && large.canShowObdStrip && large.largeObdStrip && large.showModePills && !large.ultraNarrow)
        assertEquals(3, large.obdWidthBucket)
    }

    @Test
    fun widgetPrefsSmartSwapAndPerSkinVisibleWidgetsDriveRequestedObdPids() = withTempDir("prefs-wp") { dir ->
        val store = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))

        // Smart-swap: assigning BATTERY_VOLTS (slot 1) into slot 0 swaps slots 0 & 1 without duplicating
        val swapped = WidgetMetricsEngine.assignSlot(WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, 0, ObdMetricKind.BATTERY_VOLTS)
        assertEquals(ObdMetricKind.BATTERY_VOLTS, swapped[0])
        assertEquals(ObdMetricKind.COOLANT_TEMP, swapped[1])
        assertEquals(4, swapped.distinct().size)

        // Add OBD_SPEED to OBD_GAUGES and SHORT_FUEL_TRIM -> hidden OBD_GAUGES contributes 0 extra PIDs
        val customSlots = WidgetMetricsEngine.assignSlot(
            WidgetMetricsEngine.assignSlot(swapped, 2, ObdMetricKind.OBD_SPEED),
            3, ObdMetricKind.SHORT_FUEL_TRIM
        )
        store.updatePrefs { it.copy(widgetPrefs = it.widgetPrefs.copy(obdGaugeSlots = customSlots)) }

        val hiddenVisible = store.state.value.slotsForCurrentSkin().filter { it.visible }.map { it.type }.toSet()
        val pidsHidden = WidgetMetricsEngine.computeRequestedObdPids(hiddenVisible, store.state.value.widgetPrefs)
        assertFalse(ObdPid.SHORT_FUEL_TRIM in pidsHidden)

        // Making OBD_GAUGES visible immediately adds VEHICLE_SPEED & SHORT_FUEL_TRIM to requested PIDs
        store.editLayout(LayoutCommand.EnsureVisible(WidgetType.OBD_GAUGES))
        val shownVisible = store.state.value.slotsForCurrentSkin().filter { it.visible }.map { it.type }.toSet()
        val pidsShown = WidgetMetricsEngine.computeRequestedObdPids(shownVisible, store.state.value.widgetPrefs)
        assertTrue(ObdPid.VEHICLE_SPEED in pidsShown)
        assertTrue(ObdPid.SHORT_FUEL_TRIM in pidsShown)
        assertTrue(ObdPid.MIL_STATUS in pidsShown)
    }

    // =========================================================================
    // C. Interactive OSAGO & Odometer Keypad Flows -> Domain -> Prefs -> Backup
    // =========================================================================

    @Test
    fun interactiveOsagoDateKeypadToEpochDayEvaluatePrefsAndBackupRoundTrip() = withTempDir("prefs-osago") { dir ->
        // Simulate typing "15052028" with a typo + backspace correction -> "15052027"
        var digits = typeDigits("", "15052028", maxDigits = 8, allowLeadingZero = true)
        digits = applyKeypadKey(digits, KeypadKey.Backspace, maxDigits = 8, allowLeadingZero = true)
        digits = applyKeypadKey(digits, KeypadKey.Digit('7'), maxDigits = 8, allowLeadingZero = true)
        assertEquals("15052027", digits)
        assertEquals("15.05.2027", formatDateMaskRu(digits))

        val expiryDay = ServiceSchedule.parseDateDigitsToEpochDay(digits)
        assertNotNull(expiryDay)
        // Check OK (>30d), WARNING (<=30d), OVERDUE (<=0d)
        assertEquals(ServiceAlertLevel.OK, ServiceSchedule.evaluateOsago(expiryDay!!, todayEpochDay = expiryDay - 31L)!!.alertLevel)
        assertEquals(ServiceAlertLevel.WARNING, ServiceSchedule.evaluateOsago(expiryDay, todayEpochDay = expiryDay - 30L)!!.alertLevel)
        assertEquals(ServiceAlertLevel.OVERDUE, ServiceSchedule.evaluateOsago(expiryDay, todayEpochDay = expiryDay)!!.alertLevel)

        // Persist via PrefsStore -> EXPORT -> fresh PrefsStore IMPORT -> resolveInitialDateDigits round-trip
        val store1 = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))
        store1.updatePrefs { it.copy(maintenanceConfig = it.maintenanceConfig.copy(osagoExpiryEpochDay = expiryDay)) }
        assertTrue(store1.runBackup(BackupOp.EXPORT) is BackupOutcome.Exported)

        val store2 = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))
        assertTrue(store2.runBackup(BackupOp.IMPORT) is BackupOutcome.Imported)
        val restoredDay = store2.state.value.maintenanceConfig.osagoExpiryEpochDay
        assertEquals(expiryDay, restoredDay)
        val rehydrated = resolveInitialDateDigits(
            NumericKeypadSpec("ОСАГО", "", initialValue = restoredDay.toInt(), inputMode = KeypadInputMode.DATE_DDMMYYYY)
        )
        assertEquals("15052027", rehydrated)
    }

    @Test
    fun interactiveOdometerKeypadCalibrationPreservesAllFourServiceIntervalsThroughBackup() = withTempDir("prefs-odo") { dir ->
        val startCfg = MaintenanceConfig(
            odometerBaseKm = 140_000.0,
            serviceStartOdoKm = 137_500.0,     // 2,500 km done
            grmStartOdoKm = 125_000.0,         // 15,000 km done
            plugsStartOdoKm = 132_000.0,       // 8,000 km done
            brakeFluidStartOdoKm = 130_000.0   // 10,000 km done
        )

        val typed = typeDigits("", "145500", maxDigits = 7, allowLeadingZero = false)
        assertEquals("145 500", formatDigitGrouping(typed))
        val parsedKm = parseKeypadInt(typed, min = 0, max = 2_000_000)
        assertEquals(145_500, parsedKm)

        val calibrated = MaintenanceTracker.withDisplayedOdometerKm(startCfg, gpsAccumulatedKm = 0.0, desiredDisplayedOdoKm = parsedKm!!.toDouble())
        val store1 = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))
        store1.updatePrefs { it.copy(maintenanceConfig = calibrated) }
        assertTrue(store1.runBackup(BackupOp.EXPORT) is BackupOutcome.Exported)

        val store2 = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))
        assertTrue(store2.runBackup(BackupOp.IMPORT) is BackupOutcome.Imported)
        val restoredItems = ServiceSchedule.computeItems(store2.state.value.maintenanceConfig, 0.0, 0L).associateBy { it.kind }
        assertEquals(145_500.0, MaintenanceTracker.computeStatus(store2.state.value.maintenanceConfig, 0.0, 0L).totalOdometerKm, 1e-6)
        assertEquals(2_500.0, restoredItems[MaintenanceItemKind.OIL]!!.doneKm, 1e-6)
        assertEquals(15_000.0, restoredItems[MaintenanceItemKind.GRM]!!.doneKm, 1e-6)
        assertEquals(8_000.0, restoredItems[MaintenanceItemKind.PLUGS_FILTERS]!!.doneKm, 1e-6)
        assertEquals(10_000.0, restoredItems[MaintenanceItemKind.BRAKE_FLUID]!!.doneKm, 1e-6)
    }

    @Test
    fun keypadDateValidationRejectsInvalidDatesAndRoundTripsLeapDays() {
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("29022025")) // 2025 non-leap
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("31042026")) // April has 30 days
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("00012026"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("15132026"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("15052019")) // below MIN_DATE_YEAR=2020

        val leap2024 = ServiceSchedule.parseDateDigitsToEpochDay("29022024")
        val leap2028 = ServiceSchedule.parseDateDigitsToEpochDay("29022028")
        assertNotNull(leap2024)
        assertNotNull(leap2028)
        assertEquals("29.02.2024", ServiceSchedule.formatEpochDayRu(leap2024!!))
        assertEquals("29.02.2028", ServiceSchedule.formatEpochDayRu(leap2028!!))
        assertEquals("ДД.ММ.ГГГГ", formatDateMaskRu(""))
        assertEquals("29.02.ГГГГ", formatDateMaskRu("2902"))
    }

    @Test
    fun keypadIntegerMachineLeadingZeroCapClearAndRangeBounds() {
        var cur = "0"
        cur = applyKeypadKey(cur, KeypadKey.Digit('0'), maxDigits = 5, allowLeadingZero = false)
        assertEquals("0", cur)
        cur = applyKeypadKey(cur, KeypadKey.Digit('7'), maxDigits = 5, allowLeadingZero = false)
        assertEquals("7", cur)
        cur = applyKeypadKey(cur, KeypadKey.Digit('x'), maxDigits = 5, allowLeadingZero = false) // non-digit ignored
        assertEquals("7", cur)
        cur = typeDigits(cur, "50099", maxDigits = 5, allowLeadingZero = false) // capped at 5 digits -> "75009"
        assertEquals("75009", cur)
        assertNull(parseKeypadInt(cur, min = 1_000, max = 30_000)) // out of max range
        assertEquals(75_009, parseKeypadInt(cur, min = 1_000, max = 100_000))

        cur = applyKeypadKey(cur, KeypadKey.Clear, maxDigits = 5)
        assertEquals("", cur)
        assertNull(parseKeypadInt(cur, min = 0, max = 100))
    }

    // =========================================================================
    // D. App Pinning + QuickApp + sanitizePinnedPackages + resolveAndLaunchPackage
    // =========================================================================

    @Test
    fun appPinningCapHostileSanitizationAndEmptySentinelSurviveBackupRoundTrip() = withTempDir("prefs-pin") { dir ->
        val store1 = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))

        // Sanitizer strips invalid/malicious package names and caps at 8 distinct valid packages
        val sanitized = SettingsBackupCodec.sanitizePinnedPackages(
            listOf(
                "ru.yandex.yandexmaps", "../etc/passwd", "bad;cmd", "123.numeric", "singleword",
                "ru.yandex.yandexmaps", "com.app.one", "com.app.two", "com.app.three",
                "com.app.four", "com.app.five", "com.app.six", "com.app.seven", "com.app.eight"
            )
        )
        assertEquals(8, sanitized.size)
        assertTrue(sanitized.all { SettingsBackupCodec.isValidPackageName(it) })

        // Hostile pin ignored by PrefsStore.editPinnedPackage
        val before = store1.state.value.pinnedPackages
        store1.editPinnedPackage("../evil.pkg")
        store1.editPinnedPackage("com.absent.pkg", removeOnly = true)
        assertEquals(before, store1.state.value.pinnedPackages)

        // Remove all default pinned packages -> verify empty list survives EXPORT -> IMPORT
        for (pkg in before) {
            store1.editPinnedPackage(pkg, removeOnly = true)
        }
        assertTrue(store1.state.value.pinnedPackages.isEmpty())
        assertTrue(store1.runBackup(BackupOp.EXPORT) is BackupOutcome.Exported)

        val store2 = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))
        assertTrue(store2.runBackup(BackupOp.IMPORT) is BackupOutcome.Imported)
        assertTrue(store2.state.value.pinnedPackages.isEmpty())
    }

    @Test
    fun quickAppLookupFriendlyLabelsAndResolveAndLaunchFallbackChain() {
        assertEquals(QuickApp.BLUETOOTH_AUDIO, QuickApp.forPackage("com.android.bluetooth"))
        assertEquals(QuickApp.RADIO, QuickApp.forPackage("com.acloud.stub.extradio"))
        assertNull(QuickApp.forPackage("com.unknown.app"))

        assertEquals("Радио FM", QuickApp.friendlyLabelOverride("com.acloud.stub.extradio"))
        assertEquals("ZLink", QuickApp.friendlyLabelOverride("com.zjinnova.zlink"))
        assertEquals("BT Audio", QuickApp.friendlyLabelOverride("com.autochips.bluetooth"))
        assertEquals("Я.Карты", QuickApp.friendlyFallbackLabel("ru.yandex.yandexmaps"))
        assertEquals("Torque", QuickApp.friendlyFallbackLabel("org.prowl.torque"))

        // 1. AOSP com.android.bluetooth stub redirects directly to QuickApp.BLUETOOTH_AUDIO without launchDirect
        var directCalled = false
        var quickLaunched: QuickApp? = null
        val stubRes = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "com.android.bluetooth",
            launchDirect = { directCalled = true; true },
            launchQuick = { q -> quickLaunched = q; true }
        )
        assertFalse(directCalled)
        assertEquals(QuickApp.BLUETOOTH_AUDIO, quickLaunched)
        assertEquals(QuickApp.BLUETOOTH_AUDIO, stubRes)

        // 2. Direct launch succeeds -> returns QuickApp group for known app, null for third-party app
        assertEquals(
            QuickApp.YANDEX_MAPS,
            AppCatalogRepository.resolveAndLaunchPackage("ru.yandex.yandexmaps", { true }, { false })
        )
        assertNull(AppCatalogRepository.resolveAndLaunchPackage("com.custom.app", { true }, { false }))

        // 3. Direct launch fails -> falls back to QuickApp candidates; both fail -> null
        assertEquals(
            QuickApp.CAR_SCANNER,
            AppCatalogRepository.resolveAndLaunchPackage("com.ovz.carscanner.rustore", { false }, { it == QuickApp.CAR_SCANNER })
        )
        assertNull(AppCatalogRepository.resolveAndLaunchPackage("com.ovz.carscanner.rustore", { false }, { false }))
    }

    @Test
    fun widgetPickerTargetMappingAndLayoutCodecRepairAcrossAllSkins() {
        assertTrue(WidgetType.OBD_GAUGES.toWidgetPickerTarget() is WidgetPickerTarget.ObdGauges)
        assertTrue(WidgetType.TRIP_COMPUTER.toWidgetPickerTarget() is WidgetPickerTarget.TripComputer)
        assertEquals(WidgetPickerTarget.Speedometer, WidgetType.SPEEDOMETER.toWidgetPickerTarget())
        assertTrue(WidgetType.QUICK_ACTIONS.toWidgetPickerTarget() is WidgetPickerTarget.QuickActions)
        assertEquals(WidgetPickerTarget.Weather, WidgetType.WEATHER.toWidgetPickerTarget())
        assertNull(WidgetType.MAP_3D.toWidgetPickerTarget())
        assertNull(WidgetType.RADIO.toWidgetPickerTarget())

        for (skin in LauncherSkin.entries) {
            val corrupted = "MAP_3D:1:L;BAD_WIDGET:1:S;MAP_3D:0:S;RADIO:1:INVALID_SIZE"
            val repaired = WidgetLayoutEngine.decode(corrupted, skin)
            assertEquals("Repaired $skin layout must contain all 10 unique widgets", WidgetType.entries.size, repaired.size)
            assertEquals(WidgetType.entries.size, repaired.map { it.type }.distinct().size)
            assertEquals(WidgetSlotConfig(WidgetType.MAP_3D, visible = true, size = WidgetSize.L), repaired[0])
            assertEquals(WidgetSlotConfig(WidgetType.RADIO, visible = true, size = WidgetSize.M), repaired[1])
            assertEquals(repaired, WidgetLayoutEngine.decode(WidgetLayoutEngine.encode(repaired), skin))
        }
    }

    @Test
    fun radioCustomLabels17thEntryLruOrderSurvivesPrefsStoreReloadAndBackup() = withTempDir("prefs-fm-lru") { dir ->
        val sp = InMemorySharedPreferences()
        val store1 = PrefsStore(FakePrefsContext(sp, dir))
        assertTrue(sp.awaitCommitsAtLeast(1))

        // Fill 16 custom labels, refresh the oldest (880), then add a 17th (1053) -> evicts 881
        for (i in 0 until KemerovoFmDirectory.MAX_CUSTOM_LABELS) {
            store1.updatePrefs { cur ->
                cur.copy(radioCustomLabels = applyRadioCustomLabelEdit(cur.radioCustomLabels, 880 + i, "Ст$i"))
            }
        }
        store1.updatePrefs { cur ->
            cur.copy(radioCustomLabels = applyRadioCustomLabelEdit(cur.radioCustomLabels, 880, "Драйв"))
        }
        store1.updatePrefs { cur ->
            cur.copy(radioCustomLabels = applyRadioCustomLabelEdit(cur.radioCustomLabels, 1053, "Рок"))
        }

        val expectedKeys = store1.state.value.radioCustomLabels.keys.toList()
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, expectedKeys.size)
        assertFalse(881 in expectedKeys)
        assertEquals(880, expectedKeys[expectedKeys.size - 2])
        assertEquals(1053, expectedKeys.last())

        // Fresh reload from SharedPreferences preserves exact LRU order and values
        val storeReloaded = PrefsStore(FakePrefsContext(sp, dir))
        assertEquals(expectedKeys, storeReloaded.state.value.radioCustomLabels.keys.toList())
        assertEquals("Драйв", storeReloaded.state.value.radioCustomLabels[880])
        assertEquals("Рок", storeReloaded.state.value.radioCustomLabels[1053])

        // Backup EXPORT -> IMPORT into brand-new store preserves all 16 entries & updated/17th values losslessly
        assertTrue(storeReloaded.runBackup(BackupOp.EXPORT) is BackupOutcome.Exported)
        val storeImported = PrefsStore(FakePrefsContext(InMemorySharedPreferences(), dir))
        assertTrue(storeImported.runBackup(BackupOp.IMPORT) is BackupOutcome.Imported)
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, storeImported.state.value.radioCustomLabels.size)
        assertEquals(store1.state.value.radioCustomLabels, storeImported.state.value.radioCustomLabels)
    }
}
