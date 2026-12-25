package tools.hulauncher.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tools.hulauncher.automotive.AudioVolumePolicy
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.PersistedTripState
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
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import java.io.File
import kotlin.math.abs

/**
 * Deep, thread-safe preferences store backed by [SharedPreferences] + atomic JSON backup.
 * Exposes a narrow 7-method transactional surface (`updatePrefs`, `editLayout`, `editPinnedPackage`,
 * `recordRadioState`, `recordTelemetrySnapshot`, `saveWeather`, `runBackup`) under a single `writeLock`.
 */
class PrefsStore internal constructor(
    context: Context,
    private val backupCandidatesProvider: (() -> List<Pair<File, Boolean>>)?
) {
    constructor(context: Context) : this(context, null)

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PrefsKeys.PREFS_NAME, Context.MODE_PRIVATE)
    // Strict lock DAG: backupIoLock -> writeLock -> commitQueueLock, and backupIoLock -> SettingsBackupCodec.fileIoLock
    internal val backupIoLock = Any()
    private val writeLock = Any()

    private val initialPrefs = loadInitial()

    @Volatile private var backupPreferInternal: Boolean = loadBool(PrefsKeys.BACKUP_PREFER_INTERNAL, false)
    private val _prefsHealthy = MutableStateFlow(true)
    val prefsHealthyFlow: StateFlow<Boolean> = _prefsHealthy.asStateFlow()
    @Volatile internal var maxPreferredAppsBytes: Int = PreferredAppsConfig.MAX_JSON_BYTES
    @Volatile var background: BackgroundPrefsSnapshot = loadInitialBackground()
        private set

    internal fun isPrefsHealthy(): Boolean = _prefsHealthy.value

    private fun loadInitialBackground(): BackgroundPrefsSnapshot {
        val cached = loadCachedWeather()
        val wLat = if (cached != null) loadOptionalDoubleClamped(PrefsKeys.WEATHER_LAT, -85.05, 85.05) else null
        val wLon = if (cached != null) loadOptionalDoubleClamped(PrefsKeys.WEATHER_LON, -180.0, 180.0) else null
        val validWeatherCoords = cached != null && wLat != null && wLon != null
        return BackgroundPrefsSnapshot(
            lastLat = loadDoubleClamped(PrefsKeys.LAST_LAT, LauncherPrefs.DEFAULT_LAT_KEMEROVO, -85.05, 85.05),
            lastLon = loadDoubleClamped(PrefsKeys.LAST_LON, LauncherPrefs.DEFAULT_LON_KEMEROVO, -180.0, 180.0),
            lastRadioFreqMhz = FmRadioPresets.clampMhz(loadDoubleClamped(PrefsKeys.LAST_RADIO_FREQ, 102.3, 87.5, 108.0)),
            radioPresetsTenths = FmRadioPresets.parse(loadString(PrefsKeys.RADIO_PRESETS)),
            totalGpsDistanceKm = loadDoubleClamped(PrefsKeys.TOTAL_GPS_KM, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM),
            totalEngineSeconds = MaintenanceTracker.sanitizeEngineSeconds(loadLong(PrefsKeys.TOTAL_ENGINE_SEC, 0L)),
            cachedWeather = cached,
            pendingAppWidgetId = PrefsCommitCoordinator.sanitizeAppWidgetId(loadInt(PrefsKeys.PENDING_APP_WIDGET_ID, -1)),
            weatherLat = if (validWeatherCoords) wLat else null,
            weatherLon = if (validWeatherCoords) wLon else null,
            tripAState = PersistedTripState.decode(loadString(PrefsKeys.TRIP_A_STATE)),
            tripBState = PersistedTripState.decode(loadString(PrefsKeys.TRIP_B_STATE)),
            activeTripLeg = TripLegId.fromWire(loadString(PrefsKeys.ACTIVE_TRIP_LEG))
        )
    }

    internal fun setPendingAppWidgetId(widgetId: Int): Boolean {
        val safeId = PrefsCommitCoordinator.sanitizeAppWidgetId(widgetId)
        synchronized(writeLock) {
            if (background.pendingAppWidgetId == safeId) return false
            background = background.copy(pendingAppWidgetId = safeId)
            enqueueBackgroundCommit(prefs.edit().putInt(PrefsKeys.PENDING_APP_WIDGET_ID, safeId))
            return true
        }
    }

    /** Flushes pending background SharedPreferences commits within a bounded timeout (safe for teardown). */
    fun flush(timeoutMs: Long = PrefsCommitCoordinator.DEFAULT_FLUSH_TIMEOUT_MS): Boolean =
        PrefsCommitCoordinator.flush(timeoutMs)

    /** Drains pending commits within [timeoutMs] before process/service shutdown. */
    fun close(timeoutMs: Long = PrefsCommitCoordinator.DEFAULT_FLUSH_TIMEOUT_MS) {
        flush(timeoutMs)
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
            enqueueBackgroundCommit(prefs.edit().putString(PrefsKeys.PINNED_APPS, encodePinned(updated)))
        }
    }

    /** Atomically removes all specified pinned packages in one lock, state emission, and SharedPreferences commit. */
    fun removePinnedPackages(packages: Collection<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        val targets = packages.asSequence().map(String::trim).filter(String::isNotEmpty).toHashSet()
        if (targets.isEmpty()) return emptySet()
        synchronized(writeLock) {
            val current = _state.value
            val removed = LinkedHashSet<String>()
            val updated = ArrayList<String>(current.pinnedPackages.size)
            for (pkg in current.pinnedPackages) {
                if (pkg in targets) removed.add(pkg) else updated.add(pkg)
            }
            if (removed.isEmpty()) return emptySet()
            _state.value = current.copy(pinnedPackages = updated)
            enqueueBackgroundCommit(prefs.edit().putString(PrefsKeys.PINNED_APPS, encodePinned(updated)))
            return removed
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
                    editor.putLong(PrefsKeys.LAST_RADIO_FREQ, java.lang.Double.doubleToRawLongBits(clamped))
                    dirty = true
                }
            }
            if (presetsTenths != null) {
                val normalized = FmRadioPresets.normalize(presetsTenths)
                if (snap.radioPresetsTenths != normalized) {
                    snap = snap.copy(radioPresetsTenths = normalized)
                    editor.putString(PrefsKeys.RADIO_PRESETS, FmRadioPresets.encodeNormalized(normalized))
                    dirty = true
                }
            }
            if (dirty) {
                background = snap
                enqueueBackgroundCommit(editor, coalescable = true)
            }
        }
    }

    /** Persists background GPS location, lifetime odometer/moto-hours, and/or Dual Trip A/B state without emitting to [_state]. */
    fun recordTelemetrySnapshot(
        lat: Double? = null,
        lon: Double? = null,
        gpsDistanceKm: Double? = null,
        engineSeconds: Long? = null,
        tripAState: PersistedTripState? = null,
        tripBState: PersistedTripState? = null,
        activeTripLeg: TripLegId? = null
    ) {
        synchronized(writeLock) {
            var snap = background
            var dirty = false
            val editor = prefs.edit()
            if (lat != null && lon != null && lat.isFinite() && lon.isFinite() && lat in -85.05..85.05 && lon in -180.0..180.0) {
                val safeLat = DataJsonSecurity.canonicalizeZero(lat); val safeLon = DataJsonSecurity.canonicalizeZero(lon)
                if (snap.lastLat != safeLat || snap.lastLon != safeLon) {
                    snap = snap.copy(lastLat = safeLat, lastLon = safeLon)
                    editor.putLong(PrefsKeys.LAST_LAT, java.lang.Double.doubleToRawLongBits(safeLat))
                        .putLong(PrefsKeys.LAST_LON, java.lang.Double.doubleToRawLongBits(safeLon))
                    dirty = true
                }
            }
            if (gpsDistanceKm != null && gpsDistanceKm.isFinite()) {
                val safeKm = MaintenanceTracker.sanitizeKm(gpsDistanceKm)
                if (snap.totalGpsDistanceKm != safeKm) {
                    snap = snap.copy(totalGpsDistanceKm = safeKm)
                    editor.putLong(PrefsKeys.TOTAL_GPS_KM, java.lang.Double.doubleToRawLongBits(safeKm))
                    dirty = true
                }
            }
            if (engineSeconds != null) {
                val safeSec = MaintenanceTracker.sanitizeEngineSeconds(engineSeconds)
                if (snap.totalEngineSeconds != safeSec) {
                    snap = snap.copy(totalEngineSeconds = safeSec)
                    editor.putLong(PrefsKeys.TOTAL_ENGINE_SEC, safeSec)
                    dirty = true
                }
            }
            if (tripAState != null) {
                val safeA = PersistedTripState.sanitize(tripAState)
                if (snap.tripAState != safeA) {
                    snap = snap.copy(tripAState = safeA); editor.putString(PrefsKeys.TRIP_A_STATE, PersistedTripState.encode(safeA)); dirty = true
                }
            }
            if (tripBState != null) {
                val safeB = PersistedTripState.sanitize(tripBState)
                if (snap.tripBState != safeB) {
                    snap = snap.copy(tripBState = safeB); editor.putString(PrefsKeys.TRIP_B_STATE, PersistedTripState.encode(safeB)); dirty = true
                }
            }
            if (activeTripLeg != null && snap.activeTripLeg != activeTripLeg) {
                snap = snap.copy(activeTripLeg = activeTripLeg); editor.putString(PrefsKeys.ACTIVE_TRIP_LEG, activeTripLeg.wireCode); dirty = true
            }
            if (dirty) {
                background = snap
                enqueueBackgroundCommit(editor, coalescable = true)
            }
        }
    }

    /** Persists cached weather and optional fetch coordinates without emitting to [_state]; clears atomically if `updatedAtMs <= 0L`. */
    fun saveWeather(info: WeatherInfo, fetchedLat: Double? = null, fetchedLon: Double? = null) {
        synchronized(writeLock) {
            if (info.updatedAtMs <= 0L) {
                clearWeatherLocked()
                return
            }
            val sanitized = WeatherInfo.sanitizeWeatherInfo(info)
            val safeHumidity = sanitized.humidityPercent
            val safePressure = sanitized.pressureMmHg
            val validCoords = fetchedLat != null && fetchedLon != null &&
                fetchedLat.isFinite() && fetchedLon.isFinite() &&
                fetchedLat in -85.05..85.05 && fetchedLon in -180.0..180.0
            val safeLat = if (validCoords) DataJsonSecurity.canonicalizeZero(fetchedLat!!) else null
            val safeLon = if (validCoords) DataJsonSecurity.canonicalizeZero(fetchedLon!!) else null
            background = background.copy(cachedWeather = sanitized, weatherLat = safeLat, weatherLon = safeLon)
            val editor = prefs.edit()
                .putInt(PrefsKeys.WEATHER_TEMP, sanitized.tempC)
                .putInt(PrefsKeys.WEATHER_FEELS, sanitized.feelsLikeC)
                .putInt(PrefsKeys.WEATHER_MIN, sanitized.minC)
                .putInt(PrefsKeys.WEATHER_MAX, sanitized.maxC)
                .putInt(PrefsKeys.WEATHER_WIND, sanitized.windKmh)
                .putInt(PrefsKeys.WEATHER_CODE, sanitized.wmoCode)
                .putString(PrefsKeys.WEATHER_COND, sanitized.conditionRu)
                .putString(PrefsKeys.WEATHER_ICON, sanitized.iconSymbol)
                .putLong(PrefsKeys.WEATHER_UPDATED, sanitized.updatedAtMs)
            if (safeHumidity != null) editor.putInt(PrefsKeys.WEATHER_HUMIDITY, safeHumidity) else editor.remove(PrefsKeys.WEATHER_HUMIDITY)
            if (safePressure != null) editor.putInt(PrefsKeys.WEATHER_PRESSURE_MMHG, safePressure) else editor.remove(PrefsKeys.WEATHER_PRESSURE_MMHG)
            if (safeLat != null && safeLon != null) {
                editor.putLong(PrefsKeys.WEATHER_LAT, java.lang.Double.doubleToRawLongBits(safeLat))
                    .putLong(PrefsKeys.WEATHER_LON, java.lang.Double.doubleToRawLongBits(safeLon))
            } else {
                editor.remove(PrefsKeys.WEATHER_LAT).remove(PrefsKeys.WEATHER_LON)
            }
            enqueueBackgroundCommit(editor, coalescable = true)
        }
    }

    private fun clearWeatherLocked() {
        background = background.copy(cachedWeather = null, weatherLat = null, weatherLon = null)
        val editor = prefs.edit()
            .remove(PrefsKeys.WEATHER_TEMP).remove(PrefsKeys.WEATHER_FEELS)
            .remove(PrefsKeys.WEATHER_MIN).remove(PrefsKeys.WEATHER_MAX)
            .remove(PrefsKeys.WEATHER_WIND).remove(PrefsKeys.WEATHER_CODE)
            .remove(PrefsKeys.WEATHER_COND).remove(PrefsKeys.WEATHER_ICON)
            .remove(PrefsKeys.WEATHER_UPDATED).remove(PrefsKeys.WEATHER_HUMIDITY)
            .remove(PrefsKeys.WEATHER_PRESSURE_MMHG).remove(PrefsKeys.WEATHER_LAT).remove(PrefsKeys.WEATHER_LON)
        enqueueBackgroundCommit(editor)
    }

    private fun buildMissingSeedEditor(keys: List<String>, seedBits: Long): SharedPreferences.Editor? {
        val editor = prefs.edit()
        var dirty = false
        for (key in keys) {
            if (!prefs.contains(key)) { editor.putLong(key, seedBits); dirty = true }
        }
        return if (dirty) editor else null
    }

    private fun enqueueInitialSeedCommit(keys: List<String>, seedBits: Long) {
        val submitted = PrefsCommitCoordinator.submit("Initial seed") {
            val ed = synchronized(writeLock) { buildMissingSeedEditor(keys, seedBits) }
            if (ed != null) PrefsCommitCoordinator.commitSafely("Initial seed", ed) { ok -> _prefsHealthy.value = ok }
        }
        if (!submitted) synchronized(writeLock) { buildMissingSeedEditor(keys, seedBits)?.apply() }
    }

    private fun enqueueBackgroundCommit(editor: SharedPreferences.Editor, coalescable: Boolean = false) {
        if (!PrefsCommitCoordinator.submit("Background", coalescable = coalescable) {
                PrefsCommitCoordinator.commitSafely("Background", editor) { ok -> _prefsHealthy.value = ok }
            }
        ) {
            editor.apply()
        }
    }

    private class ValidBackupCandidate(
        val file: File,
        val isSd: Boolean,
        val snapshot: SettingsBackupSnapshot,
        val mtimeMs: Long
    )

    /** Atomically exports or imports `/sdcard/hulauncher/backup.json` (consistent SD vs internal recency & fail-closed). */
    fun runBackup(op: BackupOp): BackupOutcome = synchronized(backupIoLock) {
        val candidates = backupCandidatesProvider?.invoke() ?: backupCandidateFiles()
        when (op) {
            BackupOp.EXPORT -> runBackupExportLocked(candidates)
            BackupOp.IMPORT -> runBackupImportLocked(candidates)
        }
    }

    private fun runBackupExportLocked(candidates: List<Pair<File, Boolean>>): BackupOutcome {
        val snapshot = buildBackupSnapshot()
        for ((file, isSd) in candidates) {
            if (SettingsBackupCodec.writeAtomic(file, snapshot)) {
                val fellBackToInternal = !isSd && candidates.any { it.second }
                recordBackupPreferInternal(fellBackToInternal)
                if (isSd) {
                    for ((otherFile, otherIsSd) in candidates) {
                        if (!otherIsSd && otherFile.absolutePath != file.absolutePath) {
                            AtomicJsonFileStore.deleteRegularFileNoFollow(otherFile)
                            otherFile.parentFile?.let { p ->
                                AtomicJsonFileStore.deleteRegularFileNoFollow(File(p, "${otherFile.name}.bak"))
                            }
                        }
                    }
                }
                return BackupOutcome.Exported(file, isSd)
            }
        }
        return BackupOutcome.Failed("Ошибка записи backup.json")
    }

    private fun runBackupImportLocked(candidates: List<Pair<File, Boolean>>): BackupOutcome {
        val valid = ArrayList<ValidBackupCandidate>(candidates.size)
        for ((candidate, isSd) in candidates) {
            val directAttrs = AtomicJsonFileStore.readAttributesNoFollow(candidate)
            if (directAttrs != null && !AtomicJsonFileStore.isRegularNonSymlink(directAttrs)) {
                val place = if (isSd) "SD" else "памяти"
                return BackupOutcome.Failed("Повреждён backup.json на $place")
            }
            if (!AtomicJsonFileStore.existsOrRecoverable(candidate)) continue
            val mtimeMs = resolveCandidateMtimeMs(candidate)
            val snapshot = SettingsBackupCodec.readBounded(candidate)
            if (snapshot == null) {
                // Never silently ignore a corrupt or symlinked backup copy
                val place = if (isSd) "SD" else "памяти"
                return BackupOutcome.Failed("Повреждён backup.json на $place")
            }
            valid.add(ValidBackupCandidate(candidate, isSd, snapshot, mtimeMs))
        }
        if (valid.isEmpty()) return BackupOutcome.Failed("Файл backup.json не найден")
        val preferInternalOnTie = backupPreferInternal
        var chosen = valid[0]
        for (idx in 1 until valid.size) {
            val next = valid[idx]
            val pickNext = next.mtimeMs > chosen.mtimeMs ||
                (next.mtimeMs == chosen.mtimeMs && preferInternalOnTie && !next.isSd && chosen.isSd)
            if (pickNext) chosen = next
        }
        applyBackupSnapshot(chosen.snapshot)
        return BackupOutcome.Imported(chosen.file, chosen.snapshot, chosen.isSd)
    }

    private fun resolveCandidateMtimeMs(file: File): Long {
        val direct = AtomicJsonFileStore.readAttributesNoFollow(file)
        if (AtomicJsonFileStore.isRegularNonSymlink(direct)) {
            return direct!!.lastModifiedTime().toMillis()
        }
        val parent = file.parentFile ?: return Long.MIN_VALUE
        val bak = AtomicJsonFileStore.readAttributesNoFollow(File(parent, "${file.name}.bak"))
        return if (AtomicJsonFileStore.isRegularNonSymlink(bak)) bak!!.lastModifiedTime().toMillis() else Long.MIN_VALUE
    }

    private fun recordBackupPreferInternal(preferInternal: Boolean) {
        synchronized(writeLock) {
            if (backupPreferInternal == preferInternal && loadBool(PrefsKeys.BACKUP_PREFER_INTERNAL, false) == preferInternal) return
            backupPreferInternal = preferInternal
            enqueueBackgroundCommit(prefs.edit().putBoolean(PrefsKeys.BACKUP_PREFER_INTERNAL, preferInternal))
        }
    }

    private fun loadInitial(): LauncherPrefs {
        flushPendingBackgroundCommits()
        val pinnedRaw = loadString(PrefsKeys.PINNED_APPS)
        val pinned = when {
            pinnedRaw == null -> LauncherPrefs.DEFAULT_PINNED_PACKAGES
            pinnedRaw == PrefsKeys.EMPTY_PINNED_SENTINEL || pinnedRaw.isBlank() -> emptyList()
            pinnedRaw.length > PrefsKeys.MAX_PINNED_RAW_LEN -> LauncherPrefs.DEFAULT_PINNED_PACKAGES
            else -> SettingsBackupCodec.sanitizePinnedPackages(pinnedRaw.split("|"))
        }
        return LauncherPrefs(
            skin = loadEnum(PrefsKeys.SKIN, LauncherSkin.AMBIENT_HORIZON),
            accentHue = SettingsBackupCodec.normalizeHue(loadFloat(PrefsKeys.ACCENT_HUE, 205f), 205f),
            textTintMode = loadEnum(PrefsKeys.TEXT_TINT_MODE, TextTintMode.DEFAULT),
            textHue = SettingsBackupCodec.normalizeHue(loadFloat(PrefsKeys.TEXT_HUE, 195f), 195f),
            themeOverride = loadEnum(PrefsKeys.THEME_OVERRIDE, ThemeOverrideMode.AUTO),
            wallpaperEnabled = loadBool(PrefsKeys.WALLPAPER_ENABLED, true),
            slotsBySkin = LauncherSkin.entries.associateWith { s -> WidgetLayoutEngine.decode(loadString(slotsKey(s)), s) },
            pinnedPackages = pinned,
            appWidgetId = PrefsCommitCoordinator.sanitizeAppWidgetId(loadInt(PrefsKeys.APP_WIDGET_ID, -1)),
            speedLimitPreset = loadEnum(PrefsKeys.SPEED_LIMIT_PRESET, SpeedLimitPreset.HIGHWAY_108),
            autoLaunchTarget = loadEnum(PrefsKeys.AUTO_LAUNCH_TARGET, AutoLaunchTarget.NONE),
            obdLiveEnabled = loadBool(PrefsKeys.OBD_LIVE_ENABLED, false),
            tripCardMode = loadEnum(PrefsKeys.TRIP_CARD_MODE, TripCardMode.TRIP),
            maintenanceConfig = loadMaintenanceConfig(),
            warmupChimeEnabled = loadBool(PrefsKeys.WARMUP_CHIME_ENABLED, false),
            autoBrightness = DriverAssistRules.sanitizeAutoBrightness(
                AutoBrightnessConfig(
                    enabled = loadBool(PrefsKeys.AUTO_BRIGHT_ENABLED, false),
                    dayPercent = loadInt(PrefsKeys.AUTO_BRIGHT_DAY_PCT, AutoBrightnessConfig.DEFAULT_DAY_PERCENT),
                    nightPercent = loadInt(PrefsKeys.AUTO_BRIGHT_NIGHT_PCT, AutoBrightnessConfig.DEFAULT_NIGHT_PERCENT)
                )
            ),
            radioCustomLabels = decodeRadioCustomLabels(loadString(PrefsKeys.RADIO_CUSTOM_LABELS)),
            widgetPrefs = loadWidgetPrefs(),
            vehicleName = LauncherPrefs.sanitizeVehicleName(loadString(PrefsKeys.VEHICLE_NAME)),
            safetyAlerts = SafetyAlertsConfig.decode(loadString(PrefsKeys.SAFETY_ALERTS)),
            savedPlaces = SavedPlacesCatalog.decode(loadString(PrefsKeys.SAVED_PLACES)),
            preferredApps = PreferredAppsConfig.decodeJson(loadString(PrefsKeys.PREFERRED_APPS)),
            coldBootVolumeCapPct = AudioVolumePolicy.clampCapPct(loadInt(PrefsKeys.COLD_BOOT_VOL_CAP_PCT, 0)),
            fuelCalibration = SettingsBackupCodec.decodeFuelCalibrationJson(loadString(PrefsKeys.FUEL_CALIBRATION))
        )
    }

    private fun loadWidgetPrefs(): WidgetPrefs = WidgetMetricsEngine.sanitize(
        WidgetPrefs(
            obdGaugeSlots = decodePrefList(PrefsKeys.WP_OBD_GAUGE_SLOTS, WidgetPrefs.OBD_GAUGE_SLOT_COUNT, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries),
            tripObdStripSlots = decodePrefList(PrefsKeys.WP_TRIP_OBD_STRIP_SLOTS, WidgetPrefs.TRIP_OBD_STRIP_SLOT_COUNT, WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS, ObdMetricKind.entries),
            tripCells = decodePrefList(PrefsKeys.WP_TRIP_CELLS, WidgetPrefs.TRIP_CELL_COUNT, WidgetPrefs.DEFAULT_TRIP_CELLS, TripCellKind.entries),
            speedSource = loadEnum(PrefsKeys.WP_SPEED_SOURCE, SpeedSource.GPS),
            speedoSubMetric = loadEnum(PrefsKeys.WP_SPEEDO_SUB_METRIC, SpeedoSubMetric.GNSS_STATUS),
            quickActionSlots = decodePrefList(PrefsKeys.WP_QUICK_ACTION_SLOTS, WidgetPrefs.QUICK_ACTION_SLOT_COUNT, WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS, QuickActionKind.entries),
            weatherDetailMode = loadEnum(PrefsKeys.WP_WEATHER_DETAIL_MODE, WeatherDetailMode.RANGE_AND_WIND)
        )
    )

    private fun <T : Enum<T>> decodePrefList(key: String, size: Int, defaults: List<T>, entries: List<T>): List<T> =
        WidgetMetricsEngine.decodeList(loadString(key), size, defaults, entries)

    private fun loadMaintenanceConfig(): MaintenanceConfig {
        val odoBase = loadDoubleClamped(PrefsKeys.ODO_BASE_KM, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val gpsKm = loadDoubleClamped(PrefsKeys.TOTAL_GPS_KM, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val currentTotalOdo = (odoBase + gpsKm).coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)

        val missingStartKeys = ArrayList<String>(3)
        fun loadOrSeedStartOdo(key: String): Double {
            if (prefs.contains(key)) {
                return loadDoubleClamped(key, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM)
            }
            missingStartKeys.add(key)
            return currentTotalOdo
        }

        val grmStart = loadOrSeedStartOdo(PrefsKeys.GRM_START_ODO_KM)
        val plugsStart = loadOrSeedStartOdo(PrefsKeys.PLUGS_START_ODO_KM)
        val brakeStart = loadOrSeedStartOdo(PrefsKeys.BRAKE_START_ODO_KM)
        if (missingStartKeys.isNotEmpty()) {
            enqueueInitialSeedCommit(missingStartKeys, java.lang.Double.doubleToRawLongBits(currentTotalOdo))
        }

        return MaintenanceTracker.sanitizeConfig(
            MaintenanceConfig(
                odometerBaseKm = odoBase,
                serviceIntervalKm = loadInt(PrefsKeys.SERVICE_INTERVAL_KM, MaintenanceConfig.DEFAULT_INTERVAL_KM),
                serviceIntervalHours = loadInt(PrefsKeys.SERVICE_INTERVAL_HOURS, MaintenanceConfig.DEFAULT_INTERVAL_HOURS),
                serviceStartOdoKm = loadDoubleClamped(PrefsKeys.SERVICE_START_ODO_KM, 0.0, 0.0, MaintenanceConfig.MAX_ODOMETER_KM),
                serviceStartEngineSec = loadLong(PrefsKeys.SERVICE_START_ENGINE_SEC, 0L),
                grmIntervalKm = loadInt(PrefsKeys.GRM_INTERVAL_KM, MaintenanceConfig.DEFAULT_GRM_INTERVAL_KM),
                grmStartOdoKm = grmStart,
                plugsIntervalKm = loadInt(PrefsKeys.PLUGS_INTERVAL_KM, MaintenanceConfig.DEFAULT_PLUGS_INTERVAL_KM),
                plugsStartOdoKm = plugsStart,
                brakeFluidIntervalKm = loadInt(PrefsKeys.BRAKE_INTERVAL_KM, MaintenanceConfig.DEFAULT_BRAKE_FLUID_INTERVAL_KM),
                brakeFluidStartOdoKm = brakeStart,
                osagoExpiryEpochDay = loadLong(PrefsKeys.OSAGO_EXPIRY_EPOCH_DAY, 0L)
            )
        )
    }

    private fun sanitizeHueStep(prevHue: Float, rawHue: Float): Float {
        if (!rawHue.isFinite()) return prevHue
        val c = SettingsBackupCodec.normalizeHue(rawHue, prevHue)
        return if (abs(prevHue - c) < 0.01f) prevHue else c
    }

    private fun sanitizeReactivePrefs(prev: LauncherPrefs, raw: LauncherPrefs): LauncherPrefs {
        val candPref = raw.preferredApps.normalized()
        val safePref = if (PreferredAppsConfig.encodeJsonChecked(candPref, maxPreferredAppsBytes) != null) candPref else prev.preferredApps
        return raw.copy(
            appWidgetId = PrefsCommitCoordinator.sanitizeAppWidgetId(raw.appWidgetId),
            accentHue = sanitizeHueStep(prev.accentHue, raw.accentHue),
            textHue = sanitizeHueStep(prev.textHue, raw.textHue),
            maintenanceConfig = MaintenanceTracker.sanitizeConfig(raw.maintenanceConfig),
            autoBrightness = DriverAssistRules.sanitizeAutoBrightness(raw.autoBrightness),
            radioCustomLabels = KemerovoFmDirectory.sanitizeCustomLabelsMap(raw.radioCustomLabels),
            widgetPrefs = WidgetMetricsEngine.sanitize(raw.widgetPrefs),
            vehicleName = LauncherPrefs.sanitizeVehicleName(raw.vehicleName),
            safetyAlerts = DriverAssistRules.sanitizeSafetyAlerts(raw.safetyAlerts),
            savedPlaces = SavedPlacesCatalog.sanitizeList(raw.savedPlaces),
            preferredApps = safePref,
            coldBootVolumeCapPct = AudioVolumePolicy.clampCapPct(raw.coldBootVolumeCapPct),
            fuelCalibration = raw.fuelCalibration.normalized(),
            slotsBySkin = prev.slotsBySkin,
            pinnedPackages = prev.pinnedPackages
        )
    }

    private fun persistReactiveDiff(prev: LauncherPrefs, next: LauncherPrefs) {
        val editor = prefs.edit()
        if (next.skin != prev.skin) editor.putString(PrefsKeys.SKIN, next.skin.name)
        if (next.accentHue != prev.accentHue) editor.putFloat(PrefsKeys.ACCENT_HUE, next.accentHue)
        if (next.textTintMode != prev.textTintMode) editor.putString(PrefsKeys.TEXT_TINT_MODE, next.textTintMode.name)
        if (next.textHue != prev.textHue) editor.putFloat(PrefsKeys.TEXT_HUE, next.textHue)
        if (next.themeOverride != prev.themeOverride) editor.putString(PrefsKeys.THEME_OVERRIDE, next.themeOverride.name)
        if (next.wallpaperEnabled != prev.wallpaperEnabled) editor.putBoolean(PrefsKeys.WALLPAPER_ENABLED, next.wallpaperEnabled)
        if (next.appWidgetId != prev.appWidgetId) editor.putInt(PrefsKeys.APP_WIDGET_ID, next.appWidgetId)
        if (next.speedLimitPreset != prev.speedLimitPreset) editor.putString(PrefsKeys.SPEED_LIMIT_PRESET, next.speedLimitPreset.name)
        if (next.autoLaunchTarget != prev.autoLaunchTarget) editor.putString(PrefsKeys.AUTO_LAUNCH_TARGET, next.autoLaunchTarget.name)
        if (next.obdLiveEnabled != prev.obdLiveEnabled) editor.putBoolean(PrefsKeys.OBD_LIVE_ENABLED, next.obdLiveEnabled)
        if (next.tripCardMode != prev.tripCardMode) editor.putString(PrefsKeys.TRIP_CARD_MODE, next.tripCardMode.name)
        if (next.warmupChimeEnabled != prev.warmupChimeEnabled) editor.putBoolean(PrefsKeys.WARMUP_CHIME_ENABLED, next.warmupChimeEnabled)
        if (next.autoBrightness != prev.autoBrightness) writeAutoBrightness(editor, next.autoBrightness)
        if (next.radioCustomLabels != prev.radioCustomLabels) editor.putString(PrefsKeys.RADIO_CUSTOM_LABELS, encodeRadioCustomLabels(next.radioCustomLabels))
        if (next.maintenanceConfig != prev.maintenanceConfig) writeMaintenance(editor, next.maintenanceConfig)
        if (next.widgetPrefs != prev.widgetPrefs) writeWidgetPrefs(editor, next.widgetPrefs)
        if (next.vehicleName != prev.vehicleName) editor.putString(PrefsKeys.VEHICLE_NAME, next.vehicleName)
        if (next.safetyAlerts != prev.safetyAlerts) editor.putString(PrefsKeys.SAFETY_ALERTS, SafetyAlertsConfig.encode(next.safetyAlerts))
        if (next.savedPlaces != prev.savedPlaces) editor.putString(PrefsKeys.SAVED_PLACES, SavedPlacesCatalog.encode(next.savedPlaces))
        if (next.preferredApps != prev.preferredApps) PreferredAppsConfig.encodeJsonChecked(next.preferredApps, maxPreferredAppsBytes)?.let { editor.putString(PrefsKeys.PREFERRED_APPS, it) }
        if (next.coldBootVolumeCapPct != prev.coldBootVolumeCapPct) editor.putInt(PrefsKeys.COLD_BOOT_VOL_CAP_PCT, next.coldBootVolumeCapPct)
        if (next.fuelCalibration != prev.fuelCalibration) editor.putString(PrefsKeys.FUEL_CALIBRATION, SettingsBackupCodec.encodeFuelCalibrationJson(next.fuelCalibration))
        enqueueBackgroundCommit(editor)
    }

    private fun writeWidgetPrefs(editor: SharedPreferences.Editor, wp: WidgetPrefs) {
        editor.putString(PrefsKeys.WP_OBD_GAUGE_SLOTS, WidgetMetricsEngine.encodeList(wp.obdGaugeSlots))
            .putString(PrefsKeys.WP_TRIP_OBD_STRIP_SLOTS, WidgetMetricsEngine.encodeList(wp.tripObdStripSlots))
            .putString(PrefsKeys.WP_TRIP_CELLS, WidgetMetricsEngine.encodeList(wp.tripCells))
            .putString(PrefsKeys.WP_SPEED_SOURCE, wp.speedSource.name)
            .putString(PrefsKeys.WP_SPEEDO_SUB_METRIC, wp.speedoSubMetric.name)
            .putString(PrefsKeys.WP_QUICK_ACTION_SLOTS, WidgetMetricsEngine.encodeList(wp.quickActionSlots))
            .putString(PrefsKeys.WP_WEATHER_DETAIL_MODE, wp.weatherDetailMode.name)
    }

    private fun writeMaintenance(editor: SharedPreferences.Editor, m: MaintenanceConfig) {
        editor.putLong(PrefsKeys.ODO_BASE_KM, java.lang.Double.doubleToRawLongBits(m.odometerBaseKm))
            .putInt(PrefsKeys.SERVICE_INTERVAL_KM, m.serviceIntervalKm).putInt(PrefsKeys.SERVICE_INTERVAL_HOURS, m.serviceIntervalHours)
            .putLong(PrefsKeys.SERVICE_START_ODO_KM, java.lang.Double.doubleToRawLongBits(m.serviceStartOdoKm))
            .putLong(PrefsKeys.SERVICE_START_ENGINE_SEC, m.serviceStartEngineSec).putInt(PrefsKeys.GRM_INTERVAL_KM, m.grmIntervalKm)
            .putLong(PrefsKeys.GRM_START_ODO_KM, java.lang.Double.doubleToRawLongBits(m.grmStartOdoKm))
            .putInt(PrefsKeys.PLUGS_INTERVAL_KM, m.plugsIntervalKm).putLong(PrefsKeys.PLUGS_START_ODO_KM, java.lang.Double.doubleToRawLongBits(m.plugsStartOdoKm))
            .putInt(PrefsKeys.BRAKE_INTERVAL_KM, m.brakeFluidIntervalKm).putLong(PrefsKeys.BRAKE_START_ODO_KM, java.lang.Double.doubleToRawLongBits(m.brakeFluidStartOdoKm))
            .putLong(PrefsKeys.OSAGO_EXPIRY_EPOCH_DAY, m.osagoExpiryEpochDay)
    }

    private fun writeAutoBrightness(editor: SharedPreferences.Editor, cfg: AutoBrightnessConfig) {
        editor.putBoolean(PrefsKeys.AUTO_BRIGHT_ENABLED, cfg.enabled)
            .putInt(PrefsKeys.AUTO_BRIGHT_DAY_PCT, cfg.dayPercent).putInt(PrefsKeys.AUTO_BRIGHT_NIGHT_PCT, cfg.nightPercent)
    }

    internal fun buildBackupSnapshot(): SettingsBackupSnapshot = synchronized(writeLock) {
        val cur = _state.value; val bg = background
        SettingsBackupSnapshot(
            skin = cur.skin, accentHue = cur.accentHue, textTintMode = cur.textTintMode, textHue = cur.textHue,
            themeOverride = cur.themeOverride, wallpaperEnabled = cur.wallpaperEnabled, slotsBySkin = cur.slotsBySkin,
            pinnedPackages = cur.pinnedPackages, radioPresetsTenths = bg.radioPresetsTenths, speedLimitPreset = cur.speedLimitPreset,
            autoLaunchTarget = cur.autoLaunchTarget, obdLiveEnabled = cur.obdLiveEnabled, tripCardMode = cur.tripCardMode,
            maintenanceConfig = cur.maintenanceConfig, totalGpsDistanceKm = bg.totalGpsDistanceKm, totalEngineSeconds = bg.totalEngineSeconds,
            warmupChimeEnabled = cur.warmupChimeEnabled, autoBrightness = cur.autoBrightness, radioCustomLabels = cur.radioCustomLabels,
            widgetPrefs = cur.widgetPrefs, vehicleName = cur.vehicleName, safetyAlerts = cur.safetyAlerts, savedPlaces = cur.savedPlaces,
            tripAState = bg.tripAState, tripBState = bg.tripBState, activeTripLeg = bg.activeTripLeg,
            preferredApps = cur.preferredApps, coldBootVolumeCapPct = cur.coldBootVolumeCapPct, fuelCalibration = cur.fuelCalibration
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
        val safeTripA = PersistedTripState.sanitize(s.tripAState)
        val safeTripB = PersistedTripState.sanitize(s.tripBState)
        val safePreferredApps = s.preferredApps.normalized()
        val encodedPreferredApps = PreferredAppsConfig.encodeJsonChecked(safePreferredApps, maxPreferredAppsBytes)
        val safeColdBootCap = AudioVolumePolicy.clampCapPct(s.coldBootVolumeCapPct)
        val safeFuelCal = s.fuelCalibration.normalized()
        synchronized(writeLock) {
            background = background.copy(
                radioPresetsTenths = safePresets, totalGpsDistanceKm = safeGpsKm, totalEngineSeconds = safeEngineSec,
                tripAState = safeTripA, tripBState = safeTripB, activeTripLeg = s.activeTripLeg
            )
            _state.update { cur ->
                cur.copy(
                    skin = s.skin, accentHue = safeAccentHue, textTintMode = s.textTintMode, textHue = safeTextHue,
                    themeOverride = s.themeOverride, wallpaperEnabled = s.wallpaperEnabled, slotsBySkin = safeSlotsBySkin,
                    pinnedPackages = safePinned, speedLimitPreset = s.speedLimitPreset, autoLaunchTarget = s.autoLaunchTarget,
                    obdLiveEnabled = s.obdLiveEnabled, tripCardMode = s.tripCardMode, maintenanceConfig = safeMaint,
                    warmupChimeEnabled = s.warmupChimeEnabled, autoBrightness = safeBright, radioCustomLabels = safeLabels,
                    widgetPrefs = safeWidgetPrefs, vehicleName = safeVehicleName, safetyAlerts = safeSafety, savedPlaces = safePlaces,
                    preferredApps = if (encodedPreferredApps != null) safePreferredApps else cur.preferredApps, coldBootVolumeCapPct = safeColdBootCap, fuelCalibration = safeFuelCal
                )
            }
            // Write maintenanceConfig, dual trip, and lifetime telemetry counters in one atomic SharedPreferences commit
            val editor = prefs.edit().putString(PrefsKeys.SKIN, s.skin.name).putFloat(PrefsKeys.ACCENT_HUE, safeAccentHue)
                .putString(PrefsKeys.TEXT_TINT_MODE, s.textTintMode.name).putFloat(PrefsKeys.TEXT_HUE, safeTextHue)
                .putString(PrefsKeys.THEME_OVERRIDE, s.themeOverride.name).putBoolean(PrefsKeys.WALLPAPER_ENABLED, s.wallpaperEnabled)
                .putString(PrefsKeys.PINNED_APPS, encodePinned(safePinned)).putString(PrefsKeys.RADIO_PRESETS, FmRadioPresets.encodeNormalized(safePresets))
                .putString(PrefsKeys.SPEED_LIMIT_PRESET, s.speedLimitPreset.name).putString(PrefsKeys.AUTO_LAUNCH_TARGET, s.autoLaunchTarget.name)
                .putBoolean(PrefsKeys.OBD_LIVE_ENABLED, s.obdLiveEnabled).putString(PrefsKeys.TRIP_CARD_MODE, s.tripCardMode.name)
                .putBoolean(PrefsKeys.WARMUP_CHIME_ENABLED, s.warmupChimeEnabled).putString(PrefsKeys.RADIO_CUSTOM_LABELS, encodeRadioCustomLabels(safeLabels))
                .putString(PrefsKeys.VEHICLE_NAME, safeVehicleName).putString(PrefsKeys.SAFETY_ALERTS, SafetyAlertsConfig.encode(safeSafety))
                .putString(PrefsKeys.SAVED_PLACES, SavedPlacesCatalog.encode(safePlaces))
                .putLong(PrefsKeys.TOTAL_GPS_KM, java.lang.Double.doubleToRawLongBits(safeGpsKm)).putLong(PrefsKeys.TOTAL_ENGINE_SEC, safeEngineSec)
                .putString(PrefsKeys.TRIP_A_STATE, PersistedTripState.encode(safeTripA)).putString(PrefsKeys.TRIP_B_STATE, PersistedTripState.encode(safeTripB))
                .putString(PrefsKeys.ACTIVE_TRIP_LEG, s.activeTripLeg.wireCode)
                .putInt(PrefsKeys.COLD_BOOT_VOL_CAP_PCT, safeColdBootCap)
                .putString(PrefsKeys.FUEL_CALIBRATION, SettingsBackupCodec.encodeFuelCalibrationJson(safeFuelCal))
            encodedPreferredApps?.let { editor.putString(PrefsKeys.PREFERRED_APPS, it) }
            writeMaintenance(editor, safeMaint)
            writeAutoBrightness(editor, safeBright)
            writeWidgetPrefs(editor, safeWidgetPrefs)
            for (skin in LauncherSkin.entries) {
                val slots = safeSlotsBySkin[skin] ?: WidgetLayoutEngine.defaultSlotsFor(skin)
                editor.putString(slotsKey(skin), WidgetLayoutEngine.encode(slots))
            }
            enqueueBackgroundCommit(editor)
        }
    }

    private fun loadDoubleClamped(key: String, defaultValue: Double, min: Double, max: Double): Double = runCatching {
        val v = java.lang.Double.longBitsToDouble(prefs.getLong(key, java.lang.Double.doubleToRawLongBits(defaultValue)))
        if (v.isFinite()) DataJsonSecurity.canonicalizeZero(v.coerceIn(min, max)) else defaultValue
    }.getOrDefault(defaultValue)

    private fun loadOptionalDoubleClamped(key: String, min: Double, max: Double): Double? {
        if (!prefs.contains(key)) return null
        return runCatching {
            val v = java.lang.Double.longBitsToDouble(prefs.getLong(key, 0L))
            if (v.isFinite() && v in min..max) DataJsonSecurity.canonicalizeZero(v) else null
        }.getOrNull()
    }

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
        if (!prefs.contains(PrefsKeys.WEATHER_UPDATED)) return null
        val updated = loadLong(PrefsKeys.WEATHER_UPDATED, 0L)
        if (updated <= 0L) return null
        return WeatherInfo.sanitizeWeatherInfo(
            WeatherInfo(
                tempC = loadInt(PrefsKeys.WEATHER_TEMP, 0),
                feelsLikeC = loadInt(PrefsKeys.WEATHER_FEELS, 0),
                minC = loadInt(PrefsKeys.WEATHER_MIN, 0),
                maxC = loadInt(PrefsKeys.WEATHER_MAX, 0),
                windKmh = loadInt(PrefsKeys.WEATHER_WIND, 0),
                wmoCode = loadInt(PrefsKeys.WEATHER_CODE, 0),
                conditionRu = loadString(PrefsKeys.WEATHER_COND) ?: WeatherInfo.DEFAULT_CONDITION_RU,
                iconSymbol = loadString(PrefsKeys.WEATHER_ICON) ?: WeatherInfo.DEFAULT_ICON_SYMBOL,
                updatedAtMs = updated,
                isOfflineCache = true,
                humidityPercent = loadOptionalIntClamped(
                    PrefsKeys.WEATHER_HUMIDITY,
                    WeatherInfo.MIN_HUMIDITY_PCT,
                    WeatherInfo.MAX_HUMIDITY_PCT
                ),
                pressureMmHg = loadOptionalIntClamped(
                    PrefsKeys.WEATHER_PRESSURE_MMHG,
                    WeatherInfo.MIN_PRESSURE_MMHG,
                    WeatherInfo.MAX_PRESSURE_MMHG
                )
            )
        )
    }

    private fun encodePinned(list: List<String>): String =
        if (list.isEmpty()) PrefsKeys.EMPTY_PINNED_SENTINEL else list.joinToString("|")

    @Suppress("DEPRECATION")
    internal fun backupCandidateFiles(): List<Pair<File, Boolean>> = buildList {
        runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { sd ->
            add(File(File(sd, "hulauncher"), PrefsKeys.BACKUP_FILE_NAME) to true)
        }
        add(File(appContext.filesDir, PrefsKeys.BACKUP_FILE_NAME) to false)
    }

    private fun slotsKey(skin: LauncherSkin) = "slots_v3_${skin.name}"

    companion object {
        private val commitQueueLock: Any = PrefsCommitCoordinator.queueLock

        internal fun flushPendingBackgroundCommits(timeoutMs: Long = PrefsCommitCoordinator.DEFAULT_FLUSH_TIMEOUT_MS): Boolean =
            PrefsCommitCoordinator.flush(timeoutMs)

        internal fun encodeRadioCustomLabels(labels: Map<Int, String>): String {
            val safe = KemerovoFmDirectory.sanitizeCustomLabelsMap(labels)
            if (safe.isEmpty()) return ""
            return safe.entries.joinToString("|") { (freq, name) -> "$freq=$name" }
        }

        internal fun decodeRadioCustomLabels(raw: String?): Map<Int, String> {
            if (raw.isNullOrBlank() || raw.length > PrefsKeys.MAX_RADIO_LABELS_ENCODED_LEN) return emptyMap()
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
