package tools.hulauncher.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SavedPlacesCatalog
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
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Deep, thread-safe preferences store backed by [SharedPreferences] + atomic JSON backup.
 * Exposes a narrow 7-method transactional surface (`updatePrefs`, `editLayout`, `editPinnedPackage`,
 * `recordRadioState`, `recordTelemetrySnapshot`, `saveWeather`, `runBackup`) under a single `writeLock`.
 */
class PrefsStore(context: Context) {
    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    // Strict lock DAG: backupIoLock -> writeLock and backupIoLock -> SettingsBackupCodec.fileIoLock
    private val backupIoLock = Any()
    private val writeLock = Any()

    private val initialPrefs = loadInitial()

    @Volatile
    var background: BackgroundPrefsSnapshot = BackgroundPrefsSnapshot(
        lastLat = loadDoubleClamped(KEY_LAST_LAT, LauncherPrefs.DEFAULT_LAT_KEMEROVO, -85.05, 85.05),
        lastLon = loadDoubleClamped(KEY_LAST_LON, LauncherPrefs.DEFAULT_LON_KEMEROVO, -180.0, 180.0),
        lastRadioFreqMhz = FmRadioPresets.clampMhz(loadDoubleClamped(KEY_LAST_RADIO_FREQ, 102.3, 87.5, 108.0)),
        radioPresetsTenths = FmRadioPresets.parse(
            runCatching { prefs.getString(KEY_RADIO_PRESETS, null) }.getOrNull()
        ),
        totalGpsDistanceKm = loadDoubleClamped(KEY_TOTAL_GPS_KM, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM),
        totalEngineSeconds = MaintenanceTracker.sanitizeEngineSeconds(loadLong(KEY_TOTAL_ENGINE_SEC, 0L)),
        cachedWeather = loadCachedWeather(),
        pendingAppWidgetId = loadInt(KEY_PENDING_APP_WIDGET_ID, -1).let { if (it >= 0) it else -1 }
    )
        private set

    internal fun setPendingAppWidgetId(widgetId: Int) {
        val safeId = if (widgetId >= 0) widgetId else -1
        synchronized(writeLock) {
            if (background.pendingAppWidgetId == safeId) return
            background = background.copy(pendingAppWidgetId = safeId)
            enqueueBackgroundCommit(prefs.edit().putInt(KEY_PENDING_APP_WIDGET_ID, safeId))
        }
    }

    private val _state = MutableStateFlow(initialPrefs)
    val state: StateFlow<LauncherPrefs> = _state.asStateFlow()

    /**
     * Atomic read-modify-write for reactive [LauncherPrefs] fields under [writeLock].
     * Sanitizes hues & maintenance config automatically and persists only changed keys.
     */
    fun updatePrefs(transform: (LauncherPrefs) -> LauncherPrefs) {
        synchronized(writeLock) {
            val prev = _state.value
            val raw = transform(prev)
            val next = sanitizeReactivePrefs(prev, raw)
            if (next == prev) return
            _state.value = next
            persistReactiveDiff(prev, next)
        }
    }

    /** Atomic widget layout command applied to [skin] (defaults to the active skin). */
    fun editLayout(command: LayoutCommand, skin: LauncherSkin? = null) {
        synchronized(writeLock) {
            val current = _state.value
            val targetSkin = skin ?: current.skin
            val prevSlots = current.slotsBySkin[targetSkin] ?: WidgetLayoutEngine.defaultSlotsFor(targetSkin)
            val updated = when (command) {
                is LayoutCommand.Toggle -> WidgetLayoutEngine.toggleVisibility(prevSlots, command.type)
                is LayoutCommand.EnsureVisible -> WidgetLayoutEngine.setVisible(prevSlots, command.type, visible = true)
                is LayoutCommand.CycleSize -> WidgetLayoutEngine.cycleSize(prevSlots, command.type)
                is LayoutCommand.Move -> WidgetLayoutEngine.moveSlot(prevSlots, command.type, command.delta)
                is LayoutCommand.MoveInGroup ->
                    WidgetLayoutEngine.moveWithinGroup(prevSlots, command.type, command.groupTypes, command.delta)
                LayoutCommand.ResetToDefault -> WidgetLayoutEngine.defaultSlotsFor(targetSkin)
            }
            if (updated == prevSlots) return
            val encoded = WidgetLayoutEngine.encode(updated)
            _state.value = current.copy(slotsBySkin = current.slotsBySkin + (targetSkin to updated))
            enqueueBackgroundCommit(prefs.edit().putString(slotsKey(targetSkin), encoded))
        }
    }

    /** Atomically toggles a pinned app (or strictly removes it when [removeOnly] is `true`). */
    fun editPinnedPackage(packageName: String, removeOnly: Boolean = false) {
        val clean = packageName.trim()
        if (clean.isEmpty()) return
        synchronized(writeLock) {
            val current = _state.value
            val updated = when {
                clean in current.pinnedPackages -> current.pinnedPackages.filterNot { it == clean }
                removeOnly -> return
                !SettingsBackupCodec.isValidPackageName(clean) -> return
                else -> (current.pinnedPackages + clean).take(SettingsBackupCodec.MAX_PINNED)
            }
            if (updated == current.pinnedPackages) return
            _state.value = current.copy(pinnedPackages = updated)
            enqueueBackgroundCommit(prefs.edit().putString(KEY_PINNED_APPS, encodePinned(updated)))
        }
    }

    /** Persists FM frequency and/or editable presets without emitting to [_state]. */
    fun recordRadioState(lastFreqMhz: Double? = null, presetsTenths: List<Int>? = null) {
        synchronized(writeLock) {
            var snap = background
            var dirty = false
            val editor = prefs.edit()
            if (lastFreqMhz != null && lastFreqMhz.isFinite()) {
                val clamped = FmRadioPresets.clampMhz(lastFreqMhz)
                if (abs(snap.lastRadioFreqMhz - clamped) >= 0.001) {
                    snap = snap.copy(lastRadioFreqMhz = clamped)
                    editor.putLong(KEY_LAST_RADIO_FREQ, java.lang.Double.doubleToRawLongBits(clamped))
                    dirty = true
                }
            }
            if (presetsTenths != null) {
                val normalized = FmRadioPresets.normalize(presetsTenths)
                if (snap.radioPresetsTenths != normalized) {
                    snap = snap.copy(radioPresetsTenths = normalized)
                    editor.putString(KEY_RADIO_PRESETS, FmRadioPresets.encodeNormalized(normalized))
                    dirty = true
                }
            }
            if (dirty) {
                background = snap
                enqueueBackgroundCommit(editor)
            }
        }
    }

    /** Persists background GPS location and/or lifetime odometer/moto-hours without emitting to [_state]. */
    fun recordTelemetrySnapshot(
        lat: Double? = null,
        lon: Double? = null,
        gpsDistanceKm: Double? = null,
        engineSeconds: Long? = null
    ) {
        synchronized(writeLock) {
            var snap = background
            var dirty = false
            val editor = prefs.edit()
            if (lat != null && lon != null &&
                lat.isFinite() && lon.isFinite() &&
                lat in -85.05..85.05 && lon in -180.0..180.0
            ) {
                val safeLat = DataJsonSecurity.canonicalizeZero(lat)
                val safeLon = DataJsonSecurity.canonicalizeZero(lon)
                snap = snap.copy(lastLat = safeLat, lastLon = safeLon)
                editor
                    .putLong(KEY_LAST_LAT, java.lang.Double.doubleToRawLongBits(safeLat))
                    .putLong(KEY_LAST_LON, java.lang.Double.doubleToRawLongBits(safeLon))
                dirty = true
            }
            if (gpsDistanceKm != null && gpsDistanceKm.isFinite()) {
                val safeKm = MaintenanceTracker.sanitizeKm(gpsDistanceKm)
                snap = snap.copy(totalGpsDistanceKm = safeKm)
                editor.putLong(KEY_TOTAL_GPS_KM, java.lang.Double.doubleToRawLongBits(safeKm))
                dirty = true
            }
            if (engineSeconds != null) {
                val safeSec = MaintenanceTracker.sanitizeEngineSeconds(engineSeconds)
                snap = snap.copy(totalEngineSeconds = safeSec)
                editor.putLong(KEY_TOTAL_ENGINE_SEC, safeSec)
                dirty = true
            }
            if (dirty) {
                background = snap
                enqueueBackgroundCommit(editor)
            }
        }
    }

    /** Persists cached weather without emitting to [_state] (WeatherRepository owns reactive weather flow). */
    fun saveWeather(info: WeatherInfo) {
        synchronized(writeLock) {
            val sanitized = WeatherInfo.sanitizeWeatherInfo(info)
            val safeHumidity = sanitized.humidityPercent
            val safePressure = sanitized.pressureMmHg
            background = background.copy(cachedWeather = sanitized)
            val editor = prefs.edit()
                .putInt(KEY_WEATHER_TEMP, sanitized.tempC)
                .putInt(KEY_WEATHER_FEELS, sanitized.feelsLikeC)
                .putInt(KEY_WEATHER_MIN, sanitized.minC)
                .putInt(KEY_WEATHER_MAX, sanitized.maxC)
                .putInt(KEY_WEATHER_WIND, sanitized.windKmh)
                .putInt(KEY_WEATHER_CODE, sanitized.wmoCode)
                .putString(KEY_WEATHER_COND, sanitized.conditionRu)
                .putString(KEY_WEATHER_ICON, sanitized.iconSymbol)
                .putLong(KEY_WEATHER_UPDATED, sanitized.updatedAtMs)
            if (safeHumidity != null) editor.putInt(KEY_WEATHER_HUMIDITY, safeHumidity) else editor.remove(KEY_WEATHER_HUMIDITY)
            if (safePressure != null) editor.putInt(KEY_WEATHER_PRESSURE_MMHG, safePressure) else editor.remove(KEY_WEATHER_PRESSURE_MMHG)
            enqueueBackgroundCommit(editor)
        }
    }

    private fun enqueueInitialSeedCommit(keys: List<String>, seedBits: Long) {
        pendingBackgroundCommits.incrementAndGet()
        val task = Runnable {
            try {
                val ed = synchronized(writeLock) {
                    val editor = prefs.edit()
                    var dirty = false
                    for (key in keys) {
                        if (!prefs.contains(key)) {
                            editor.putLong(key, seedBits)
                            dirty = true
                        }
                    }
                    if (dirty) editor else null
                }
                // Commit outside writeLock so eMMC fsync never stalls callers and bypasses Android 9 QueuedWork.
                runCatching { ed?.commit() }
            } finally {
                pendingBackgroundCommits.decrementAndGet()
            }
        }
        runCatching {
            backgroundCommitExecutor.execute(task)
        }.onFailure {
            pendingBackgroundCommits.decrementAndGet()
            synchronized(writeLock) {
                val ed = prefs.edit()
                var dirty = false
                for (key in keys) {
                    if (!prefs.contains(key)) {
                        ed.putLong(key, seedBits)
                        dirty = true
                    }
                }
                if (dirty) ed.apply()
            }
        }
    }

    private fun enqueueBackgroundCommit(editor: SharedPreferences.Editor) {
        pendingBackgroundCommits.incrementAndGet()
        runCatching {
            backgroundCommitExecutor.execute {
                try {
                    runCatching { editor.commit() }
                } finally {
                    pendingBackgroundCommits.decrementAndGet()
                }
            }
        }.onFailure {
            pendingBackgroundCommits.decrementAndGet()
            editor.apply()
        }
    }

    /** Atomically exports or imports `/sdcard/hulauncher/backup.json` (with explicit SD vs internal-memory reporting). */
    fun runBackup(op: BackupOp): BackupOutcome = synchronized(backupIoLock) {
        when (op) {
            BackupOp.EXPORT -> {
                val snapshot = buildBackupSnapshot()
                val candidates = backupCandidateFiles()
                candidates.firstNotNullOfOrNull { (file, isSd) ->
                    if (SettingsBackupCodec.writeAtomic(file, snapshot)) {
                        BackupOutcome.Exported(file, isSd)
                    } else {
                        null
                    }
                } ?: BackupOutcome.Failed("Ошибка записи backup.json")
            }
            BackupOp.IMPORT -> {
                val candidates = backupCandidateFiles()
                var outcome: BackupOutcome? = null
                for ((candidate, isSd) in candidates) {
                    if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                    val snapshot = SettingsBackupCodec.readBounded(candidate)
                    if (snapshot != null) {
                        applyBackupSnapshot(snapshot)
                        outcome = BackupOutcome.Imported(candidate, snapshot, isSd)
                    } else {
                        // Never silently fall back from a corrupt/symlinked SD backup to a stale private copy
                        val place = if (isSd) "SD" else "памяти"
                        outcome = BackupOutcome.Failed("Повреждён backup.json на $place")
                    }
                    break
                }
                outcome ?: BackupOutcome.Failed("Файл backup.json не найден")
            }
        }
    }

    private fun loadInitial(): LauncherPrefs {
        flushPendingBackgroundCommits()
        val skin = loadEnum(KEY_SKIN, LauncherSkin.AMBIENT_HORIZON)
        val accentHue = normalizeHueOrDefault(loadFloat(KEY_ACCENT_HUE, 205f), 205f)
        val textMode = loadEnum(KEY_TEXT_TINT_MODE, TextTintMode.DEFAULT)
        val textHue = normalizeHueOrDefault(loadFloat(KEY_TEXT_HUE, 195f), 195f)
        val themeOverride = loadEnum(KEY_THEME_OVERRIDE, ThemeOverrideMode.AUTO)
        val wallpaperEnabled = loadBool(KEY_WALLPAPER_ENABLED, true)

        val slotsBySkin = LauncherSkin.entries.associateWith { s ->
            WidgetLayoutEngine.decode(loadString(slotsKey(s)), s)
        }

        val pinnedRaw = loadString(KEY_PINNED_APPS)
        val pinned = when {
            pinnedRaw == null -> LauncherPrefs.DEFAULT_PINNED_PACKAGES
            pinnedRaw == EMPTY_PINNED_SENTINEL || pinnedRaw.isBlank() -> emptyList()
            pinnedRaw.length > MAX_PINNED_RAW_LEN -> LauncherPrefs.DEFAULT_PINNED_PACKAGES
            else -> SettingsBackupCodec.sanitizePinnedPackages(pinnedRaw.split("|"))
        }

        val appWidgetId = loadInt(KEY_APP_WIDGET_ID, -1)
        val speedLimit = loadEnum(KEY_SPEED_LIMIT_PRESET, SpeedLimitPreset.HIGHWAY_108)
        val autoLaunch = loadEnum(KEY_AUTO_LAUNCH_TARGET, AutoLaunchTarget.NONE)
        val obdLive = loadBool(KEY_OBD_LIVE_ENABLED, false)
        val tripMode = loadEnum(KEY_TRIP_CARD_MODE, TripCardMode.TRIP)
        val maintConfig = loadMaintenanceConfig()
        val warmupChime = loadBool(KEY_WARMUP_CHIME_ENABLED, false)
        val autoBrightness = DriverAssistRules.sanitizeAutoBrightness(
            AutoBrightnessConfig(
                enabled = loadBool(KEY_AUTO_BRIGHT_ENABLED, false),
                dayPercent = loadInt(KEY_AUTO_BRIGHT_DAY_PCT, AutoBrightnessConfig.DEFAULT_DAY_PERCENT),
                nightPercent = loadInt(KEY_AUTO_BRIGHT_NIGHT_PCT, AutoBrightnessConfig.DEFAULT_NIGHT_PERCENT)
            )
        )
        val radioCustomLabels = decodeRadioCustomLabels(loadString(KEY_RADIO_CUSTOM_LABELS))
        val widgetPrefs = loadWidgetPrefs()
        val vehicleName = LauncherPrefs.sanitizeVehicleName(loadString(KEY_VEHICLE_NAME))
        val safetyAlerts = SafetyAlertsConfig.decode(loadString(KEY_SAFETY_ALERTS))
        val savedPlaces = SavedPlacesCatalog.decode(loadString(KEY_SAVED_PLACES))

        return LauncherPrefs(
            skin = skin,
            accentHue = accentHue,
            textTintMode = textMode,
            textHue = textHue,
            themeOverride = themeOverride,
            wallpaperEnabled = wallpaperEnabled,
            slotsBySkin = slotsBySkin,
            pinnedPackages = pinned,
            appWidgetId = appWidgetId,
            speedLimitPreset = speedLimit,
            autoLaunchTarget = autoLaunch,
            obdLiveEnabled = obdLive,
            tripCardMode = tripMode,
            maintenanceConfig = maintConfig,
            warmupChimeEnabled = warmupChime,
            autoBrightness = autoBrightness,
            radioCustomLabels = radioCustomLabels,
            widgetPrefs = widgetPrefs,
            vehicleName = vehicleName,
            safetyAlerts = safetyAlerts,
            savedPlaces = savedPlaces
        )
    }

    private fun loadWidgetPrefs(): WidgetPrefs = WidgetMetricsEngine.sanitize(
        WidgetPrefs(
            obdGaugeSlots = decodePrefList(KEY_WP_OBD_GAUGE_SLOTS, WidgetPrefs.OBD_GAUGE_SLOT_COUNT, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries),
            tripObdStripSlots = decodePrefList(KEY_WP_TRIP_OBD_STRIP_SLOTS, WidgetPrefs.TRIP_OBD_STRIP_SLOT_COUNT, WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS, ObdMetricKind.entries),
            tripCells = decodePrefList(KEY_WP_TRIP_CELLS, WidgetPrefs.TRIP_CELL_COUNT, WidgetPrefs.DEFAULT_TRIP_CELLS, TripCellKind.entries),
            speedSource = loadEnum(KEY_WP_SPEED_SOURCE, SpeedSource.GPS),
            speedoSubMetric = loadEnum(KEY_WP_SPEEDO_SUB_METRIC, SpeedoSubMetric.GNSS_STATUS),
            quickActionSlots = decodePrefList(KEY_WP_QUICK_ACTION_SLOTS, WidgetPrefs.QUICK_ACTION_SLOT_COUNT, WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS, QuickActionKind.entries),
            weatherDetailMode = loadEnum(KEY_WP_WEATHER_DETAIL_MODE, WeatherDetailMode.RANGE_AND_WIND)
        )
    )

    private fun <T : Enum<T>> decodePrefList(key: String, size: Int, defaults: List<T>, entries: List<T>): List<T> =
        WidgetMetricsEngine.decodeList(loadString(key), size, defaults, entries)

    private fun loadMaintenanceConfig(): MaintenanceConfig {
        val odoBase = loadDoubleClamped(KEY_ODO_BASE_KM, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val gpsKm = loadDoubleClamped(KEY_TOTAL_GPS_KM, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val currentTotalOdo = (odoBase + gpsKm).coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)

        val missingStartKeys = ArrayList<String>(3)
        fun loadOrSeedStartOdo(key: String): Double {
            if (prefs.contains(key)) {
                return loadDoubleClamped(key, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM)
            }
            missingStartKeys.add(key)
            return currentTotalOdo
        }

        val grmStart = loadOrSeedStartOdo(KEY_GRM_START_ODO_KM)
        val plugsStart = loadOrSeedStartOdo(KEY_PLUGS_START_ODO_KM)
        val brakeStart = loadOrSeedStartOdo(KEY_BRAKE_START_ODO_KM)
        if (missingStartKeys.isNotEmpty()) {
            enqueueInitialSeedCommit(missingStartKeys, java.lang.Double.doubleToRawLongBits(currentTotalOdo))
        }

        return MaintenanceTracker.sanitizeConfig(
            MaintenanceConfig(
                odometerBaseKm = odoBase,
                serviceIntervalKm = loadInt(KEY_SERVICE_INTERVAL_KM, MaintenanceConfig.DEFAULT_INTERVAL_KM),
                serviceIntervalHours = loadInt(KEY_SERVICE_INTERVAL_HOURS, MaintenanceConfig.DEFAULT_INTERVAL_HOURS),
                serviceStartOdoKm = loadDoubleClamped(KEY_SERVICE_START_ODO_KM, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM),
                serviceStartEngineSec = loadLong(KEY_SERVICE_START_ENGINE_SEC, 0L),
                grmIntervalKm = loadInt(KEY_GRM_INTERVAL_KM, MaintenanceConfig.DEFAULT_GRM_INTERVAL_KM),
                grmStartOdoKm = grmStart,
                plugsIntervalKm = loadInt(KEY_PLUGS_INTERVAL_KM, MaintenanceConfig.DEFAULT_PLUGS_INTERVAL_KM),
                plugsStartOdoKm = plugsStart,
                brakeFluidIntervalKm = loadInt(KEY_BRAKE_INTERVAL_KM, MaintenanceConfig.DEFAULT_BRAKE_FLUID_INTERVAL_KM),
                brakeFluidStartOdoKm = brakeStart,
                osagoExpiryEpochDay = loadLong(KEY_OSAGO_EXPIRY_EPOCH_DAY, 0L)
            )
        )
    }

    private fun sanitizeReactivePrefs(prev: LauncherPrefs, raw: LauncherPrefs): LauncherPrefs {
        val safeAccent = if (raw.accentHue.isFinite()) {
            val c = SettingsBackupCodec.normalizeHue(raw.accentHue, prev.accentHue)
            if (abs(prev.accentHue - c) < 0.01f) prev.accentHue else c
        } else {
            prev.accentHue
        }
        val safeTextHue = if (raw.textHue.isFinite()) {
            val c = SettingsBackupCodec.normalizeHue(raw.textHue, prev.textHue)
            if (abs(prev.textHue - c) < 0.01f) prev.textHue else c
        } else {
            prev.textHue
        }
        return raw.copy(
            accentHue = safeAccent,
            textHue = safeTextHue,
            maintenanceConfig = MaintenanceTracker.sanitizeConfig(raw.maintenanceConfig),
            autoBrightness = DriverAssistRules.sanitizeAutoBrightness(raw.autoBrightness),
            radioCustomLabels = KemerovoFmDirectory.sanitizeCustomLabelsMap(raw.radioCustomLabels),
            widgetPrefs = WidgetMetricsEngine.sanitize(raw.widgetPrefs),
            vehicleName = LauncherPrefs.sanitizeVehicleName(raw.vehicleName),
            safetyAlerts = DriverAssistRules.sanitizeSafetyAlerts(raw.safetyAlerts),
            savedPlaces = SavedPlacesCatalog.sanitizeList(raw.savedPlaces),
            slotsBySkin = prev.slotsBySkin,
            pinnedPackages = prev.pinnedPackages
        )
    }

    private fun persistReactiveDiff(prev: LauncherPrefs, next: LauncherPrefs) {
        val editor = prefs.edit()
        if (next.skin != prev.skin) editor.putString(KEY_SKIN, next.skin.name)
        if (next.accentHue != prev.accentHue) editor.putFloat(KEY_ACCENT_HUE, next.accentHue)
        if (next.textTintMode != prev.textTintMode) editor.putString(KEY_TEXT_TINT_MODE, next.textTintMode.name)
        if (next.textHue != prev.textHue) editor.putFloat(KEY_TEXT_HUE, next.textHue)
        if (next.themeOverride != prev.themeOverride) editor.putString(KEY_THEME_OVERRIDE, next.themeOverride.name)
        if (next.wallpaperEnabled != prev.wallpaperEnabled) editor.putBoolean(KEY_WALLPAPER_ENABLED, next.wallpaperEnabled)
        if (next.appWidgetId != prev.appWidgetId) editor.putInt(KEY_APP_WIDGET_ID, next.appWidgetId)
        if (next.speedLimitPreset != prev.speedLimitPreset) editor.putString(KEY_SPEED_LIMIT_PRESET, next.speedLimitPreset.name)
        if (next.autoLaunchTarget != prev.autoLaunchTarget) editor.putString(KEY_AUTO_LAUNCH_TARGET, next.autoLaunchTarget.name)
        if (next.obdLiveEnabled != prev.obdLiveEnabled) editor.putBoolean(KEY_OBD_LIVE_ENABLED, next.obdLiveEnabled)
        if (next.tripCardMode != prev.tripCardMode) editor.putString(KEY_TRIP_CARD_MODE, next.tripCardMode.name)
        if (next.warmupChimeEnabled != prev.warmupChimeEnabled) editor.putBoolean(KEY_WARMUP_CHIME_ENABLED, next.warmupChimeEnabled)
        if (next.autoBrightness != prev.autoBrightness) writeAutoBrightness(editor, next.autoBrightness)
        if (next.radioCustomLabels != prev.radioCustomLabels) editor.putString(KEY_RADIO_CUSTOM_LABELS, encodeRadioCustomLabels(next.radioCustomLabels))
        if (next.maintenanceConfig != prev.maintenanceConfig) writeMaintenance(editor, next.maintenanceConfig)
        if (next.widgetPrefs != prev.widgetPrefs) writeWidgetPrefs(editor, next.widgetPrefs)
        if (next.vehicleName != prev.vehicleName) editor.putString(KEY_VEHICLE_NAME, next.vehicleName)
        if (next.safetyAlerts != prev.safetyAlerts) editor.putString(KEY_SAFETY_ALERTS, SafetyAlertsConfig.encode(next.safetyAlerts))
        if (next.savedPlaces != prev.savedPlaces) editor.putString(KEY_SAVED_PLACES, SavedPlacesCatalog.encode(next.savedPlaces))
        enqueueBackgroundCommit(editor)
    }

    private fun writeWidgetPrefs(editor: SharedPreferences.Editor, wp: WidgetPrefs) {
        editor
            .putString(KEY_WP_OBD_GAUGE_SLOTS, WidgetMetricsEngine.encodeList(wp.obdGaugeSlots))
            .putString(KEY_WP_TRIP_OBD_STRIP_SLOTS, WidgetMetricsEngine.encodeList(wp.tripObdStripSlots))
            .putString(KEY_WP_TRIP_CELLS, WidgetMetricsEngine.encodeList(wp.tripCells))
            .putString(KEY_WP_SPEED_SOURCE, wp.speedSource.name)
            .putString(KEY_WP_SPEEDO_SUB_METRIC, wp.speedoSubMetric.name)
            .putString(KEY_WP_QUICK_ACTION_SLOTS, WidgetMetricsEngine.encodeList(wp.quickActionSlots))
            .putString(KEY_WP_WEATHER_DETAIL_MODE, wp.weatherDetailMode.name)
    }

    private fun writeMaintenance(editor: SharedPreferences.Editor, m: MaintenanceConfig) {
        editor
            .putLong(KEY_ODO_BASE_KM, java.lang.Double.doubleToRawLongBits(m.odometerBaseKm))
            .putInt(KEY_SERVICE_INTERVAL_KM, m.serviceIntervalKm)
            .putInt(KEY_SERVICE_INTERVAL_HOURS, m.serviceIntervalHours)
            .putLong(KEY_SERVICE_START_ODO_KM, java.lang.Double.doubleToRawLongBits(m.serviceStartOdoKm))
            .putLong(KEY_SERVICE_START_ENGINE_SEC, m.serviceStartEngineSec)
            .putInt(KEY_GRM_INTERVAL_KM, m.grmIntervalKm)
            .putLong(KEY_GRM_START_ODO_KM, java.lang.Double.doubleToRawLongBits(m.grmStartOdoKm))
            .putInt(KEY_PLUGS_INTERVAL_KM, m.plugsIntervalKm)
            .putLong(KEY_PLUGS_START_ODO_KM, java.lang.Double.doubleToRawLongBits(m.plugsStartOdoKm))
            .putInt(KEY_BRAKE_INTERVAL_KM, m.brakeFluidIntervalKm)
            .putLong(KEY_BRAKE_START_ODO_KM, java.lang.Double.doubleToRawLongBits(m.brakeFluidStartOdoKm))
            .putLong(KEY_OSAGO_EXPIRY_EPOCH_DAY, m.osagoExpiryEpochDay)
    }

    private fun writeAutoBrightness(editor: SharedPreferences.Editor, cfg: AutoBrightnessConfig) {
        editor
            .putBoolean(KEY_AUTO_BRIGHT_ENABLED, cfg.enabled)
            .putInt(KEY_AUTO_BRIGHT_DAY_PCT, cfg.dayPercent)
            .putInt(KEY_AUTO_BRIGHT_NIGHT_PCT, cfg.nightPercent)
    }

    private fun buildBackupSnapshot(): SettingsBackupSnapshot = synchronized(writeLock) {
        val cur = _state.value
        val bg = background
        SettingsBackupSnapshot(
            skin = cur.skin,
            accentHue = cur.accentHue,
            textTintMode = cur.textTintMode,
            textHue = cur.textHue,
            themeOverride = cur.themeOverride,
            wallpaperEnabled = cur.wallpaperEnabled,
            slotsBySkin = cur.slotsBySkin,
            pinnedPackages = cur.pinnedPackages,
            radioPresetsTenths = bg.radioPresetsTenths,
            speedLimitPreset = cur.speedLimitPreset,
            autoLaunchTarget = cur.autoLaunchTarget,
            obdLiveEnabled = cur.obdLiveEnabled,
            tripCardMode = cur.tripCardMode,
            maintenanceConfig = cur.maintenanceConfig,
            totalGpsDistanceKm = bg.totalGpsDistanceKm,
            totalEngineSeconds = bg.totalEngineSeconds,
            warmupChimeEnabled = cur.warmupChimeEnabled,
            autoBrightness = cur.autoBrightness,
            radioCustomLabels = cur.radioCustomLabels,
            widgetPrefs = cur.widgetPrefs,
            vehicleName = cur.vehicleName,
            safetyAlerts = cur.safetyAlerts,
            savedPlaces = cur.savedPlaces
        )
    }

    internal fun applyBackupSnapshot(s: SettingsBackupSnapshot) {
        val safeAccentHue = SettingsBackupCodec.normalizeHue(s.accentHue, 205f)
        val safeTextHue = SettingsBackupCodec.normalizeHue(s.textHue, 195f)
        val safeSlotsBySkin = LauncherSkin.entries.associateWith { skin ->
            WidgetLayoutEngine.decode(s.slotsBySkin[skin]?.let(WidgetLayoutEngine::encode), skin)
        }
        val safeMaint = MaintenanceTracker.sanitizeConfig(s.maintenanceConfig)
        val safeBright = DriverAssistRules.sanitizeAutoBrightness(s.autoBrightness)
        val safeLabels = KemerovoFmDirectory.sanitizeCustomLabelsMap(s.radioCustomLabels)
        val safeWidgetPrefs = WidgetMetricsEngine.sanitize(s.widgetPrefs)
        val safeVehicleName = LauncherPrefs.sanitizeVehicleName(s.vehicleName)
        val safeSafety = DriverAssistRules.sanitizeSafetyAlerts(s.safetyAlerts)
        val safePlaces = SavedPlacesCatalog.sanitizeList(s.savedPlaces)
        val safePresets = FmRadioPresets.normalize(s.radioPresetsTenths)
        val safePinned = SettingsBackupCodec.sanitizePinnedPackages(s.pinnedPackages)
        val safeGpsKm = MaintenanceTracker.sanitizeKm(s.totalGpsDistanceKm)
        val safeEngineSec = MaintenanceTracker.sanitizeEngineSeconds(s.totalEngineSeconds)
        synchronized(writeLock) {
            background = background.copy(
                radioPresetsTenths = safePresets,
                totalGpsDistanceKm = safeGpsKm,
                totalEngineSeconds = safeEngineSec
            )
            _state.update { cur ->
                cur.copy(
                    skin = s.skin,
                    accentHue = safeAccentHue,
                    textTintMode = s.textTintMode,
                    textHue = safeTextHue,
                    themeOverride = s.themeOverride,
                    wallpaperEnabled = s.wallpaperEnabled,
                    slotsBySkin = safeSlotsBySkin,
                    pinnedPackages = safePinned,
                    speedLimitPreset = s.speedLimitPreset,
                    autoLaunchTarget = s.autoLaunchTarget,
                    obdLiveEnabled = s.obdLiveEnabled,
                    tripCardMode = s.tripCardMode,
                    maintenanceConfig = safeMaint,
                    warmupChimeEnabled = s.warmupChimeEnabled,
                    autoBrightness = safeBright,
                    radioCustomLabels = safeLabels,
                    widgetPrefs = safeWidgetPrefs,
                    vehicleName = safeVehicleName,
                    safetyAlerts = safeSafety,
                    savedPlaces = safePlaces
                )
            }
            val editor = prefs.edit()
                .putString(KEY_SKIN, s.skin.name)
                .putFloat(KEY_ACCENT_HUE, safeAccentHue)
                .putString(KEY_TEXT_TINT_MODE, s.textTintMode.name)
                .putFloat(KEY_TEXT_HUE, safeTextHue)
                .putString(KEY_THEME_OVERRIDE, s.themeOverride.name)
                .putBoolean(KEY_WALLPAPER_ENABLED, s.wallpaperEnabled)
                .putString(KEY_PINNED_APPS, encodePinned(safePinned))
                .putString(KEY_RADIO_PRESETS, FmRadioPresets.encodeNormalized(safePresets))
                .putString(KEY_SPEED_LIMIT_PRESET, s.speedLimitPreset.name)
                .putString(KEY_AUTO_LAUNCH_TARGET, s.autoLaunchTarget.name)
                .putBoolean(KEY_OBD_LIVE_ENABLED, s.obdLiveEnabled)
                .putString(KEY_TRIP_CARD_MODE, s.tripCardMode.name)
                .putBoolean(KEY_WARMUP_CHIME_ENABLED, s.warmupChimeEnabled)
                .putString(KEY_RADIO_CUSTOM_LABELS, encodeRadioCustomLabels(safeLabels))
                .putString(KEY_VEHICLE_NAME, safeVehicleName)
                .putString(KEY_SAFETY_ALERTS, SafetyAlertsConfig.encode(safeSafety))
                .putString(KEY_SAVED_PLACES, SavedPlacesCatalog.encode(safePlaces))
            writeMaintenance(editor, safeMaint)
            writeAutoBrightness(editor, safeBright)
            writeWidgetPrefs(editor, safeWidgetPrefs)
            for (skin in LauncherSkin.entries) {
                val slots = safeSlotsBySkin[skin] ?: WidgetLayoutEngine.defaultSlotsFor(skin)
                editor.putString(slotsKey(skin), WidgetLayoutEngine.encode(slots))
            }
            enqueueBackgroundCommit(editor)

            // Disjoint telemetry lifetime keys serialize strictly FIFO on backgroundCommitExecutor
            val telemetryEditor = prefs.edit()
                .putLong(KEY_TOTAL_GPS_KM, java.lang.Double.doubleToRawLongBits(safeGpsKm))
                .putLong(KEY_TOTAL_ENGINE_SEC, safeEngineSec)
            enqueueBackgroundCommit(telemetryEditor)
        }
    }

    private fun normalizeHueOrDefault(raw: Float, defaultValue: Float): Float =
        SettingsBackupCodec.normalizeHue(raw, defaultValue)

    private fun loadDoubleClamped(key: String, defaultValue: Double, min: Double, max: Double): Double = runCatching {
        val v = java.lang.Double.longBitsToDouble(prefs.getLong(key, java.lang.Double.doubleToRawLongBits(defaultValue)))
        if (v.isFinite()) DataJsonSecurity.canonicalizeZero(v.coerceIn(min, max)) else defaultValue
    }.getOrDefault(defaultValue)

    private inline fun <reified T : Enum<T>> loadEnum(key: String, defaultValue: T): T =
        runCatching { prefs.getString(key, null)?.let { enumValueOf<T>(it) } ?: defaultValue }.getOrDefault(defaultValue)

    private fun loadBool(key: String, defaultValue: Boolean): Boolean = runCatching { prefs.getBoolean(key, defaultValue) }.getOrDefault(defaultValue)
    private fun loadInt(key: String, defaultValue: Int): Int = runCatching { prefs.getInt(key, defaultValue) }.getOrDefault(defaultValue)
    private fun loadFloat(key: String, defaultValue: Float): Float = runCatching { prefs.getFloat(key, defaultValue) }.getOrDefault(defaultValue)
    private fun loadLong(key: String, defaultValue: Long): Long = runCatching { prefs.getLong(key, defaultValue) }.getOrDefault(defaultValue)
    private fun loadString(key: String): String? = runCatching { prefs.getString(key, null) }.getOrNull()
    private fun loadOptionalIntClamped(key: String, min: Int, max: Int): Int? =
        if (!prefs.contains(key)) null else runCatching { prefs.getInt(key, min) }.getOrNull()?.coerceIn(min, max)

    private fun loadCachedWeather(): WeatherInfo? {
        if (!prefs.contains(KEY_WEATHER_UPDATED)) return null
        val updated = loadLong(KEY_WEATHER_UPDATED, 0L)
        if (updated <= 0L) return null
        return WeatherInfo.sanitizeWeatherInfo(
            WeatherInfo(
                tempC = loadInt(KEY_WEATHER_TEMP, 0),
                feelsLikeC = loadInt(KEY_WEATHER_FEELS, 0),
                minC = loadInt(KEY_WEATHER_MIN, 0),
                maxC = loadInt(KEY_WEATHER_MAX, 0),
                windKmh = loadInt(KEY_WEATHER_WIND, 0),
                wmoCode = loadInt(KEY_WEATHER_CODE, 0),
                conditionRu = loadString(KEY_WEATHER_COND) ?: WeatherInfo.DEFAULT_CONDITION_RU,
                iconSymbol = loadString(KEY_WEATHER_ICON) ?: WeatherInfo.DEFAULT_ICON_SYMBOL,
                updatedAtMs = updated,
                isOfflineCache = true,
                humidityPercent = loadOptionalIntClamped(
                    KEY_WEATHER_HUMIDITY,
                    WeatherInfo.MIN_HUMIDITY_PCT,
                    WeatherInfo.MAX_HUMIDITY_PCT
                ),
                pressureMmHg = loadOptionalIntClamped(
                    KEY_WEATHER_PRESSURE_MMHG,
                    WeatherInfo.MIN_PRESSURE_MMHG,
                    WeatherInfo.MAX_PRESSURE_MMHG
                )
            )
        )
    }

    private fun encodePinned(list: List<String>): String =
        if (list.isEmpty()) EMPTY_PINNED_SENTINEL else list.joinToString("|")

    @Suppress("DEPRECATION")
    private fun backupCandidateFiles(): List<Pair<File, Boolean>> = buildList {
        runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { sd ->
            add(File(File(sd, "hulauncher"), BACKUP_FILE_NAME) to true)
        }
        add(File(appContext.filesDir, BACKUP_FILE_NAME) to false)
    }

    private fun slotsKey(skin: LauncherSkin) = "slots_v3_${skin.name}"

    companion object {
        // Lazy single-threaded commit executor bypasses Android 9 QueuedWork main-thread fsync stalls (0 threads on cold start)
        private val backgroundCommitExecutor by lazy {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "LacettiPrefsIO").apply { isDaemon = true }
            }
        }
        private val pendingBackgroundCommits = AtomicInteger(0)

        internal fun flushPendingBackgroundCommits() {
            if (pendingBackgroundCommits.get() <= 0) return
            runCatching { backgroundCommitExecutor.submit {}.get() }
        }

        private const val PREFS_NAME = "lacetti_drive_os_v3"
        private const val EMPTY_PINNED_SENTINEL = "__EMPTY__"
        private const val BACKUP_FILE_NAME = "backup.json"
        private const val MAX_PINNED_RAW_LEN = 2_048
        private const val MAX_RADIO_LABELS_ENCODED_LEN = 512
        private const val KEY_SKIN = "skin"
        private const val KEY_ACCENT_HUE = "accent_hue"
        private const val KEY_TEXT_TINT_MODE = "text_tint_mode"
        private const val KEY_TEXT_HUE = "text_hue"
        private const val KEY_THEME_OVERRIDE = "theme_override"
        private const val KEY_WALLPAPER_ENABLED = "wallpaper_enabled"
        private const val KEY_PINNED_APPS = "pinned_apps"
        private const val KEY_APP_WIDGET_ID = "app_widget_id"
        private const val KEY_PENDING_APP_WIDGET_ID = "pending_app_widget_id"
        private const val KEY_LAST_LAT = "last_lat"
        private const val KEY_LAST_LON = "last_lon"
        private const val KEY_LAST_RADIO_FREQ = "last_radio_freq"
        private const val KEY_RADIO_PRESETS = "radio_presets_tenths"
        private const val KEY_RADIO_CUSTOM_LABELS = "radio_custom_labels"
        private const val KEY_SPEED_LIMIT_PRESET = "speed_limit_preset"
        private const val KEY_AUTO_LAUNCH_TARGET = "auto_launch_target"
        private const val KEY_OBD_LIVE_ENABLED = "obd_live_enabled"
        private const val KEY_TRIP_CARD_MODE = "trip_card_mode"
        private const val KEY_WARMUP_CHIME_ENABLED = "warmup_chime_enabled"
        private const val KEY_AUTO_BRIGHT_ENABLED = "auto_bright_enabled"
        private const val KEY_AUTO_BRIGHT_DAY_PCT = "auto_bright_day_pct"
        private const val KEY_AUTO_BRIGHT_NIGHT_PCT = "auto_bright_night_pct"
        private const val KEY_ODO_BASE_KM = "odo_base_km"
        private const val KEY_SERVICE_INTERVAL_KM = "service_interval_km"
        private const val KEY_SERVICE_INTERVAL_HOURS = "service_interval_hours"
        private const val KEY_SERVICE_START_ODO_KM = "service_start_odo_km"
        private const val KEY_SERVICE_START_ENGINE_SEC = "service_start_engine_sec"
        private const val KEY_GRM_INTERVAL_KM = "grm_interval_km"
        private const val KEY_GRM_START_ODO_KM = "grm_start_odo_km"
        private const val KEY_PLUGS_INTERVAL_KM = "plugs_interval_km"
        private const val KEY_PLUGS_START_ODO_KM = "plugs_start_odo_km"
        private const val KEY_BRAKE_INTERVAL_KM = "brake_interval_km"
        private const val KEY_BRAKE_START_ODO_KM = "brake_start_odo_km"
        private const val KEY_OSAGO_EXPIRY_EPOCH_DAY = "osago_expiry_epoch_day"
        private const val KEY_TOTAL_GPS_KM = "total_gps_km"
        private const val KEY_TOTAL_ENGINE_SEC = "total_engine_sec"
        private const val KEY_WEATHER_TEMP = "weather_temp"
        private const val KEY_WEATHER_FEELS = "weather_feels"
        private const val KEY_WEATHER_MIN = "weather_min"
        private const val KEY_WEATHER_MAX = "weather_max"
        private const val KEY_WEATHER_WIND = "weather_wind"
        private const val KEY_WEATHER_CODE = "weather_code"
        private const val KEY_WEATHER_COND = "weather_cond"
        private const val KEY_WEATHER_ICON = "weather_icon"
        private const val KEY_WEATHER_UPDATED = "weather_updated"
        private const val KEY_WEATHER_HUMIDITY = "weather_humidity"
        private const val KEY_WEATHER_PRESSURE_MMHG = "weather_pressure_mmhg"
        private const val KEY_VEHICLE_NAME = "vehicle_name"
        private const val KEY_WP_OBD_GAUGE_SLOTS = "wp_obd_gauge_slots"
        private const val KEY_WP_TRIP_OBD_STRIP_SLOTS = "wp_trip_obd_strip_slots"
        private const val KEY_WP_TRIP_CELLS = "wp_trip_cells"
        private const val KEY_WP_SPEED_SOURCE = "wp_speed_source"
        private const val KEY_WP_SPEEDO_SUB_METRIC = "wp_speedo_sub_metric"
        private const val KEY_WP_QUICK_ACTION_SLOTS = "wp_quick_action_slots"
        private const val KEY_WP_WEATHER_DETAIL_MODE = "wp_weather_detail_mode"
        private const val KEY_SAFETY_ALERTS = "safety_alerts_v1"
        private const val KEY_SAVED_PLACES = "saved_places_v1"

        internal fun encodeRadioCustomLabels(labels: Map<Int, String>): String {
            val safe = KemerovoFmDirectory.sanitizeCustomLabelsMap(labels)
            if (safe.isEmpty()) return ""
            return safe.entries.joinToString("|") { (freq, name) -> "$freq=$name" }
        }

        internal fun decodeRadioCustomLabels(raw: String?): Map<Int, String> {
            if (raw.isNullOrBlank() || raw.length > MAX_RADIO_LABELS_ENCODED_LEN) return emptyMap()
            val parsed = LinkedHashMap<Int, String>()
            for (token in raw.split('|')) {
                if (parsed.size >= KemerovoFmDirectory.MAX_CUSTOM_LABELS) break
                val sep = token.indexOf('=')
                if (sep <= 0 || sep >= token.lastIndex) continue
                val freq = token.substring(0, sep).trim().toIntOrNull() ?: continue
                if (freq !in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS) continue
                val clean = KemerovoFmDirectory.sanitizeCustomLabel(token.substring(sep + 1)) ?: continue
                parsed[freq] = clean
            }
            return KemerovoFmDirectory.sanitizeCustomLabelsMap(parsed)
        }
    }
}
