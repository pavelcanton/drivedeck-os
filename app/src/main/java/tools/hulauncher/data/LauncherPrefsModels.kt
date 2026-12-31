package tools.hulauncher.data

import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType

@Immutable
data class WeatherInfo(
    val tempC: Int,
    val feelsLikeC: Int,
    val minC: Int,
    val maxC: Int,
    val windKmh: Int,
    val wmoCode: Int,
    val conditionRu: String,
    val iconSymbol: String,
    val updatedAtMs: Long,
    val isOfflineCache: Boolean = false,
    val humidityPercent: Int? = null,
    val pressureMmHg: Int? = null
) {
    /** Static offline CC BY 4.0 attribution required alongside displayed Open-Meteo weather data. */
    val attribution: String
        get() = ATTRIBUTION_FULL

    companion object {
        const val ATTRIBUTION_TEXT = "Weather data by Open-Meteo.com (CC BY 4.0)"
        const val ATTRIBUTION_LICENSE_URL = "https://creativecommons.org/licenses/by/4.0/"
        const val ATTRIBUTION_FULL = "$ATTRIBUTION_TEXT — $ATTRIBUTION_LICENSE_URL"
        const val COMMERCIAL_USE_NOTICE =
            "Open-Meteo free API is non-commercial only; commercial downstream MIT forks must obtain a paid Open-Meteo plan or switch providers."
        internal const val MIN_TEMP_C = -90
        internal const val MAX_TEMP_C = 70
        internal const val MAX_WIND_KMH = 300
        internal const val MIN_HUMIDITY_PCT = 0
        internal const val MAX_HUMIDITY_PCT = 100
        internal const val MIN_PRESSURE_MMHG = 650
        internal const val MAX_PRESSURE_MMHG = 850
        internal const val MIN_WMO_CODE = 0
        internal const val MAX_WMO_CODE = 99
        internal const val MAX_CONDITION_LEN = 32
        internal const val MAX_ICON_SYMBOL_LEN = 8
        internal const val DEFAULT_CONDITION_RU = "Ясно"
        internal const val DEFAULT_ICON_SYMBOL = "☀"

        internal fun sanitizeWeatherInfo(info: WeatherInfo): WeatherInfo {
            val temp = info.tempC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)
            val feels = info.feelsLikeC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)
            val clampedMin = info.minC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)
            val clampedMax = info.maxC.coerceIn(MIN_TEMP_C, MAX_TEMP_C)
            val minC = minOf(clampedMin, clampedMax)
            val maxC = maxOf(clampedMin, clampedMax)
            val wind = info.windKmh.coerceIn(0, MAX_WIND_KMH)
            val wmo = if (info.wmoCode in MIN_WMO_CODE..MAX_WMO_CODE) info.wmoCode else 0
            val updatedAt = info.updatedAtMs.coerceAtLeast(0L)
            val cond = DataTextSanitizer.sanitizeDisplayText(info.conditionRu, MAX_CONDITION_LEN, maxScanChars = 128)
                .ifEmpty { DEFAULT_CONDITION_RU }
            val symbol = DataTextSanitizer.sanitizeDisplayText(info.iconSymbol, MAX_ICON_SYMBOL_LEN, maxScanChars = 32)
                .ifEmpty { DEFAULT_ICON_SYMBOL }
            val humidity = info.humidityPercent?.coerceIn(MIN_HUMIDITY_PCT, MAX_HUMIDITY_PCT)
            val pressure = info.pressureMmHg?.coerceIn(MIN_PRESSURE_MMHG, MAX_PRESSURE_MMHG)
            return info.copy(
                tempC = temp,
                feelsLikeC = feels,
                minC = minC,
                maxC = maxC,
                windKmh = wind,
                wmoCode = wmo,
                conditionRu = cond,
                iconSymbol = symbol,
                updatedAtMs = updatedAt,
                humidityPercent = humidity,
                pressureMmHg = pressure
            )
        }
    }
}

@Immutable
data class LauncherPrefs(
    val skin: LauncherSkin = LauncherSkin.AMBIENT_HORIZON,
    val accentHue: Float = 205f,
    val textTintMode: TextTintMode = TextTintMode.DEFAULT,
    val textHue: Float = 195f,
    val themeOverride: ThemeOverrideMode = ThemeOverrideMode.AUTO,
    val wallpaperEnabled: Boolean = true,
    val slotsBySkin: Map<LauncherSkin, List<WidgetSlotConfig>> = LauncherSkin.entries.associateWith {
        WidgetLayoutEngine.defaultSlotsFor(it)
    },
    val pinnedPackages: List<String> = DEFAULT_PINNED_PACKAGES,
    val appWidgetId: Int = -1,
    val speedLimitPreset: SpeedLimitPreset = SpeedLimitPreset.HIGHWAY_108,
    val autoLaunchTarget: AutoLaunchTarget = AutoLaunchTarget.NONE,
    val obdLiveEnabled: Boolean = false,
    val tripCardMode: TripCardMode = TripCardMode.TRIP,
    val maintenanceConfig: MaintenanceConfig = MaintenanceConfig(),
    val warmupChimeEnabled: Boolean = false,
    val autoBrightness: AutoBrightnessConfig = AutoBrightnessConfig(),
    val radioCustomLabels: Map<Int, String> = emptyMap(),
    val widgetPrefs: WidgetPrefs = WidgetPrefs(),
    val vehicleName: String = "",
    val safetyAlerts: SafetyAlertsConfig = SafetyAlertsConfig(),
    val savedPlaces: List<SavedPlace> = emptyList(),
    val preferredApps: PreferredAppsConfig = PreferredAppsConfig(),
    val coldBootVolumeCapPct: Int = 0,
    val fuelCalibration: FuelCalibration = FuelCalibration()
) {
    fun slotsForCurrentSkin(): List<WidgetSlotConfig> =
        slotsBySkin[skin] ?: WidgetLayoutEngine.defaultSlotsFor(skin)

    companion object {
        const val DEFAULT_LAT_KEMEROVO = 55.354968
        const val DEFAULT_LON_KEMEROVO = 86.087314
        const val MAX_VEHICLE_NAME_LEN = 24

        val DEFAULT_PINNED_PACKAGES: List<String> = QuickApp.DEFAULT_PINNED_PACKAGES

        /**
         * Strips BiDi/format/control/noncharacter/unpaired-surrogate characters, collapses whitespace,
         * trims, and clamps surrogate-safely to [MAX_VEHICLE_NAME_LEN] chars; blank/mark-only input
         * becomes `""` (neutral DriveDeck OS greeting).
         */
        fun sanitizeVehicleName(raw: String?): String =
            DataTextSanitizer.sanitizeDisplayText(raw, MAX_VEHICLE_NAME_LEN, maxScanChars = 256)
    }
}

/** Non-reactive background persistence snapshot read at startup so GPS/FM/Weather writes never recompose UI. */
@Immutable
data class BackgroundPrefsSnapshot(
    val lastLat: Double = LauncherPrefs.DEFAULT_LAT_KEMEROVO,
    val lastLon: Double = LauncherPrefs.DEFAULT_LON_KEMEROVO,
    val lastRadioFreqMhz: Double = 102.3,
    val radioPresetsTenths: List<Int> = FmRadioPresets.DEFAULTS,
    val totalGpsDistanceKm: Double = 0.0,
    val totalEngineSeconds: Long = 0L,
    val cachedWeather: WeatherInfo? = null,
    val pendingAppWidgetId: Int = -1,
    val weatherLat: Double? = null,
    val weatherLon: Double? = null,
    val tripAState: PersistedTripState = PersistedTripState(),
    val tripBState: PersistedTripState = PersistedTripState(),
    val activeTripLeg: TripLegId = TripLegId.TRIP_A
)

@Immutable
sealed interface LayoutCommand {
    data class Toggle(val type: WidgetType) : LayoutCommand
    data class EnsureVisible(val type: WidgetType) : LayoutCommand
    data class CycleSize(val type: WidgetType) : LayoutCommand
    data class Move(val type: WidgetType, val delta: Int) : LayoutCommand
    data class MoveInGroup(val type: WidgetType, val groupTypes: List<WidgetType>, val delta: Int) : LayoutCommand
    data object ResetToDefault : LayoutCommand
}

/** SharedPreferences key schema owned by [PrefsStore]. */
internal object PrefsKeys {
    const val PREFS_NAME = "lacetti_drive_os_v3"
    const val EMPTY_PINNED_SENTINEL = "__EMPTY__"
    const val BACKUP_FILE_NAME = "backup.json"
    const val MAX_PINNED_RAW_LEN = 2_048
    const val MAX_RADIO_LABELS_ENCODED_LEN = 512
    const val SKIN = "skin"
    const val ACCENT_HUE = "accent_hue"
    const val TEXT_TINT_MODE = "text_tint_mode"
    const val TEXT_HUE = "text_hue"
    const val THEME_OVERRIDE = "theme_override"
    const val WALLPAPER_ENABLED = "wallpaper_enabled"
    const val PINNED_APPS = "pinned_apps"
    const val APP_WIDGET_ID = "app_widget_id"
    const val PENDING_APP_WIDGET_ID = "pending_app_widget_id"
    const val LAST_LAT = "last_lat"
    const val LAST_LON = "last_lon"
    const val LAST_RADIO_FREQ = "last_radio_freq"
    const val RADIO_PRESETS = "radio_presets_tenths"
    const val RADIO_CUSTOM_LABELS = "radio_custom_labels"
    const val SPEED_LIMIT_PRESET = "speed_limit_preset"
    const val AUTO_LAUNCH_TARGET = "auto_launch_target"
    const val OBD_LIVE_ENABLED = "obd_live_enabled"
    const val TRIP_CARD_MODE = "trip_card_mode"
    const val WARMUP_CHIME_ENABLED = "warmup_chime_enabled"
    const val AUTO_BRIGHT_ENABLED = "auto_bright_enabled"
    const val AUTO_BRIGHT_DAY_PCT = "auto_bright_day_pct"
    const val AUTO_BRIGHT_NIGHT_PCT = "auto_bright_night_pct"
    const val ODO_BASE_KM = "odo_base_km"
    const val SERVICE_INTERVAL_KM = "service_interval_km"
    const val SERVICE_INTERVAL_HOURS = "service_interval_hours"
    const val SERVICE_START_ODO_KM = "service_start_odo_km"
    const val SERVICE_START_ENGINE_SEC = "service_start_engine_sec"
    const val GRM_INTERVAL_KM = "grm_interval_km"
    const val GRM_START_ODO_KM = "grm_start_odo_km"
    const val PLUGS_INTERVAL_KM = "plugs_interval_km"
    const val PLUGS_START_ODO_KM = "plugs_start_odo_km"
    const val BRAKE_INTERVAL_KM = "brake_interval_km"
    const val BRAKE_START_ODO_KM = "brake_start_odo_km"
    const val OSAGO_EXPIRY_EPOCH_DAY = "osago_expiry_epoch_day"
    const val TOTAL_GPS_KM = "total_gps_km"
    const val TOTAL_ENGINE_SEC = "total_engine_sec"
    const val WEATHER_TEMP = "weather_temp"
    const val WEATHER_FEELS = "weather_feels"
    const val WEATHER_MIN = "weather_min"
    const val WEATHER_MAX = "weather_max"
    const val WEATHER_WIND = "weather_wind"
    const val WEATHER_CODE = "weather_code"
    const val WEATHER_COND = "weather_cond"
    const val WEATHER_ICON = "weather_icon"
    const val WEATHER_UPDATED = "weather_updated"
    const val WEATHER_HUMIDITY = "weather_humidity"
    const val WEATHER_PRESSURE_MMHG = "weather_pressure_mmhg"
    const val WEATHER_LAT = "weather_lat"
    const val WEATHER_LON = "weather_lon"
    const val BACKUP_PREFER_INTERNAL = "backup_prefer_internal"
    const val VEHICLE_NAME = "vehicle_name"
    const val WP_OBD_GAUGE_SLOTS = "wp_obd_gauge_slots"
    const val WP_TRIP_OBD_STRIP_SLOTS = "wp_trip_obd_strip_slots"
    const val WP_TRIP_CELLS = "wp_trip_cells"
    const val WP_SPEED_SOURCE = "wp_speed_source"
    const val WP_SPEEDO_SUB_METRIC = "wp_speedo_sub_metric"
    const val WP_QUICK_ACTION_SLOTS = "wp_quick_action_slots"
    const val WP_WEATHER_DETAIL_MODE = "wp_weather_detail_mode"
    const val SAFETY_ALERTS = "safety_alerts_v1"
    const val SAVED_PLACES = "saved_places_v1"
    const val TRIP_A_STATE = "trip_a_state_v1"
    const val TRIP_B_STATE = "trip_b_state_v1"
    const val ACTIVE_TRIP_LEG = "active_trip_leg_v1"
    const val PREFERRED_APPS = "preferred_apps_v1"
    const val COLD_BOOT_VOL_CAP_PCT = "cold_boot_vol_cap_pct"
    const val FUEL_CALIBRATION = "fuel_calibration_v1"
}

/**
 * Bounded single-thread background commit coordinator for [PrefsStore]:
 * - Caps pending commit tasks to prevent unbounded RAM growth under slow eMMC stalls
 * - Stores [BarrierItem]s explicitly in FIFO order so flush barriers can NEVER be evicted
 *   and pending accounting can never drift or underflow
 * - Under queue saturation, collapses owner writes into a trailing full-snapshot commit so
 *   delta-only preference mutations are NEVER silently dropped
 * - Rolls back queued items cleanly if worker scheduling fails and guards `workerRunning`
 *   in a `finally` block against abnormal `drainQueue()` exit
 */
internal object PrefsCommitCoordinator {
    private const val TAG = "PrefsStore"
    internal const val MAX_QUEUE_CAPACITY = 512
    internal const val DEFAULT_FLUSH_TIMEOUT_MS = 2_000L
    internal val queueLock = Any()

    private sealed interface QueueEntry
    private class TaskItem(
        val label: String,
        val coalescable: Boolean,
        val owner: Any?,
        val isSnapshotTask: Boolean,
        val onOverflowSnapshot: (() -> Unit)?,
        val action: () -> Unit,
        val hasForeignAction: Boolean = false,
        val carriedSnapshots: Set<() -> Unit> = emptySet()
    ) : QueueEntry
    private class BarrierItem(val latch: CountDownLatch) : QueueEntry

    private val pendingQueue = ArrayDeque<QueueEntry>(64)
    private var queuedTaskCount = 0
    private var workerRunning = false
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LacettiPrefsIO").apply { isDaemon = true }
    }
    @Volatile
    internal var scheduleExecutorForTest: ((Runnable) -> Unit)? = null

    fun sanitizeAppWidgetId(raw: Int): Int = if (raw > 0) raw else -1

    fun commitSafely(
        label: String,
        editor: SharedPreferences.Editor,
        onResult: ((Boolean) -> Unit)? = null
    ): Boolean {
        val ok = try {
            val committed = editor.commit()
            if (!committed) DataNetSecurity.warn(TAG, "$label prefs commit returned false")
            committed
        } catch (e: Exception) {
            DataNetSecurity.warn(TAG, "$label prefs commit failed: ${e.javaClass.simpleName}")
            false
        } catch (err: Error) {
            DataNetSecurity.warn(TAG, "$label prefs commit error: ${err.javaClass.simpleName}")
            false
        }
        onResult?.invoke(ok)
        return ok
    }

    fun submit(
        label: String,
        coalescable: Boolean = false,
        owner: Any? = null,
        onOverflowSnapshot: (() -> Unit)? = null,
        action: () -> Unit
    ): Boolean {
        return synchronized(queueLock) {
            // Never append a delta behind an already-queued live-state snapshot for the same owner:
            // once overflow created a snapshot task, move it to the tail so it runs after earlier work
            // without letting a trailing delta execute later and overwrite newer state.
            if (owner != null && onOverflowSnapshot != null) {
                val existingSnapIdx = findLastSnapshotIndexAfterBarrierLocked(owner)
                if (existingSnapIdx >= 0) {
                    val existing = pendingQueue.removeAt(existingSnapIdx) as TaskItem
                    pendingQueue.addLast(existing)
                    if (!ensureWorkerScheduledLocked()) {
                        pendingQueue.removeLast()
                        pendingQueue.add(existingSnapIdx, existing)
                        return false
                    }
                    return true
                }
            }
            var evictedIdx = -1
            var evictedEntry: TaskItem? = null
            val entryToAppend: TaskItem
            if (queuedTaskCount >= MAX_QUEUE_CAPACITY) {
                if (owner != null && onOverflowSnapshot != null) {
                    val idx = findEvictableIndexLocked(owner)
                    if (idx < 0) {
                        DataNetSecurity.warn(TAG, "$label prefs queue full")
                        return false
                    }
                    val evicted = pendingQueue.removeAt(idx) as TaskItem
                    evictedIdx = idx
                    evictedEntry = evicted
                    queuedTaskCount--
                    val carried = collectCarriedSnapshots(
                        evicted = evicted,
                        includeOwnSnapshot = (evicted.owner != null && evicted.owner !== owner),
                        excludeSnapshot = onOverflowSnapshot
                    )
                    val combinedAction: () -> Unit = if (carried.isNotEmpty()) {
                        { for (s in carried) s(); onOverflowSnapshot() }
                    } else onOverflowSnapshot
                    entryToAppend = TaskItem(
                        label = "$label(snapshot)",
                        coalescable = false,
                        owner = owner,
                        isSnapshotTask = true,
                        onOverflowSnapshot = onOverflowSnapshot,
                        action = combinedAction,
                        hasForeignAction = carried.isNotEmpty(),
                        carriedSnapshots = carried
                    )
                } else {
                    val idx = findEvictableIndexLocked(owner)
                    if (idx < 0) {
                        DataNetSecurity.warn(TAG, "$label prefs queue full")
                        return false
                    }
                    val evicted = pendingQueue.removeAt(idx) as TaskItem
                    evictedIdx = idx
                    evictedEntry = evicted
                    queuedTaskCount--
                    val carried = collectCarriedSnapshots(evicted, includeOwnSnapshot = true)
                    val combinedAction: () -> Unit = if (carried.isNotEmpty()) {
                        { for (s in carried) s(); action() }
                    } else action
                    val hasForeign = evicted.hasForeignAction || (carried.isNotEmpty() && evicted.owner !== owner)
                    entryToAppend = TaskItem(
                        label, coalescable, owner, false, null, combinedAction,
                        hasForeignAction = hasForeign,
                        carriedSnapshots = carried
                    )
                }
            } else {
                entryToAppend = TaskItem(label, coalescable, owner, false, onOverflowSnapshot, action)
            }
            pendingQueue.addLast(entryToAppend)
            queuedTaskCount++
            if (!ensureWorkerScheduledLocked()) {
                pendingQueue.removeLast()
                queuedTaskCount--
                if (evictedEntry != null && evictedIdx >= 0) {
                    pendingQueue.add(evictedIdx, evictedEntry)
                    queuedTaskCount++
                }
                return false
            }
            true
        }
    }

    /**
     * Removes superseded pending tasks belonging exclusively to [owner].
     * Invoked under the owner's write lock when capturing a fresh full snapshot so no older
     * delta already queued before the snapshot can execute afterward and regress newer state.
     */
    fun purgePendingOwnerTasks(owner: Any) {
        synchronized(queueLock) {
            val it = pendingQueue.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e is TaskItem && e.owner === owner && !e.hasForeignAction) {
                    it.remove()
                    queuedTaskCount--
                }
            }
        }
    }

    fun flush(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean {
        val safeTimeoutMs = timeoutMs.coerceIn(50L, 10_000L)
        val latch = synchronized(queueLock) {
            if (!workerRunning && pendingQueue.isEmpty()) return true
            val barrier = CountDownLatch(1)
            pendingQueue.addLast(BarrierItem(barrier))
            if (!ensureWorkerScheduledLocked()) {
                pendingQueue.removeLast()
                return false
            }
            barrier
        }
        return try {
            latch.await(safeTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            DataNetSecurity.warn(TAG, "Prefs flush barrier interrupted: ${e.javaClass.simpleName}")
            false
        }
    }

    internal fun queuedTaskCountForTest(): Int = synchronized(queueLock) { queuedTaskCount }
    internal fun isWorkerRunningForTest(): Boolean = synchronized(queueLock) { workerRunning }

    private fun collectCarriedSnapshots(
        evicted: TaskItem,
        includeOwnSnapshot: Boolean,
        excludeSnapshot: (() -> Unit)? = null
    ): Set<() -> Unit> {
        val ownSnap = if (includeOwnSnapshot) evicted.onOverflowSnapshot else null
        if (evicted.carriedSnapshots.isEmpty() && ownSnap == null) return emptySet()
        val out = LinkedHashSet<() -> Unit>(evicted.carriedSnapshots.size + 1)
        for (s in evicted.carriedSnapshots) if (s != excludeSnapshot) out.add(s)
        if (ownSnap != null && ownSnap != excludeSnapshot) out.add(ownSnap)
        return out
    }

    private fun findLastSnapshotIndexAfterBarrierLocked(owner: Any): Int {
        for (i in pendingQueue.lastIndex downTo 0) {
            val e = pendingQueue[i]
            if (e is BarrierItem) return -1
            if (e is TaskItem && e.isSnapshotTask && e.owner === owner) return i
        }
        return -1
    }

    private fun findEvictableIndexLocked(preferOwner: Any?): Int {
        if (preferOwner != null) {
            val ownCoal = pendingQueue.indexOfFirst { it is TaskItem && it.owner === preferOwner && it.coalescable && !it.isSnapshotTask }
            if (ownCoal >= 0) return ownCoal
            val ownAny = pendingQueue.indexOfFirst { it is TaskItem && it.owner === preferOwner && !it.isSnapshotTask }
            if (ownAny >= 0) return ownAny
        }
        val anyCoal = pendingQueue.indexOfFirst { it is TaskItem && it.coalescable && !it.isSnapshotTask }
        if (anyCoal >= 0) return anyCoal
        val anyNonSnap = pendingQueue.indexOfFirst { it is TaskItem && !it.isSnapshotTask }
        if (anyNonSnap >= 0) return anyNonSnap
        return pendingQueue.indexOfFirst { it is TaskItem }
    }

    private fun ensureWorkerScheduledLocked(): Boolean {
        if (workerRunning) return true
        return try {
            workerRunning = true
            val override = scheduleExecutorForTest
            if (override != null) override.invoke(::drainQueue) else executor.execute(::drainQueue)
            true
        } catch (t: Throwable) {
            workerRunning = false
            DataNetSecurity.warn(TAG, "Prefs worker schedule failed: ${t.javaClass.simpleName}")
            false
        }
    }

    private fun drainQueue() {
        var exitedNormally = false
        try {
            while (true) {
                val next: QueueEntry = synchronized(queueLock) {
                    if (pendingQueue.isEmpty()) {
                        workerRunning = false
                        exitedNormally = true
                        return
                    }
                    val entry = pendingQueue.removeFirst()
                    if (entry is TaskItem) queuedTaskCount--
                    entry
                }
                when (next) {
                    is BarrierItem -> runCatching { next.latch.countDown() }
                    is TaskItem -> {
                        try {
                            next.action()
                        } catch (t: Throwable) {
                            runCatching { DataNetSecurity.warn(TAG, "${next.label} prefs task failed: ${t.javaClass.simpleName}") }
                        }
                    }
                }
            }
        } finally {
            if (!exitedNormally) {
                synchronized(queueLock) {
                    workerRunning = false
                    if (pendingQueue.isNotEmpty()) {
                        ensureWorkerScheduledLocked()
                    }
                }
            }
        }
    }

    internal fun buildFullSnapshotEditor(
        prefs: SharedPreferences,
        cur: LauncherPrefs,
        bg: BackgroundPrefsSnapshot,
        backupPreferInternal: Boolean,
        maxPreferredAppsBytes: Int,
        encodedRadioLabels: String,
        encodedFuelCalibration: String
    ): SharedPreferences.Editor {
        val editor = prefs.edit()
            .putString(PrefsKeys.SKIN, cur.skin.name)
            .putFloat(PrefsKeys.ACCENT_HUE, cur.accentHue)
            .putString(PrefsKeys.TEXT_TINT_MODE, cur.textTintMode.name)
            .putFloat(PrefsKeys.TEXT_HUE, cur.textHue)
            .putString(PrefsKeys.THEME_OVERRIDE, cur.themeOverride.name)
            .putBoolean(PrefsKeys.WALLPAPER_ENABLED, cur.wallpaperEnabled)
            .putString(PrefsKeys.PINNED_APPS, if (cur.pinnedPackages.isEmpty()) PrefsKeys.EMPTY_PINNED_SENTINEL else cur.pinnedPackages.joinToString("|"))
            .putInt(PrefsKeys.APP_WIDGET_ID, cur.appWidgetId)
            .putInt(PrefsKeys.PENDING_APP_WIDGET_ID, bg.pendingAppWidgetId)
            .putString(PrefsKeys.SPEED_LIMIT_PRESET, cur.speedLimitPreset.name)
            .putString(PrefsKeys.AUTO_LAUNCH_TARGET, cur.autoLaunchTarget.name)
            .putBoolean(PrefsKeys.OBD_LIVE_ENABLED, cur.obdLiveEnabled)
            .putString(PrefsKeys.TRIP_CARD_MODE, cur.tripCardMode.name)
            .putBoolean(PrefsKeys.WARMUP_CHIME_ENABLED, cur.warmupChimeEnabled)
            .putBoolean(PrefsKeys.AUTO_BRIGHT_ENABLED, cur.autoBrightness.enabled)
            .putInt(PrefsKeys.AUTO_BRIGHT_DAY_PCT, cur.autoBrightness.dayPercent)
            .putInt(PrefsKeys.AUTO_BRIGHT_NIGHT_PCT, cur.autoBrightness.nightPercent)
            .putString(PrefsKeys.RADIO_CUSTOM_LABELS, encodedRadioLabels)
            .putString(PrefsKeys.VEHICLE_NAME, cur.vehicleName)
            .putString(PrefsKeys.SAFETY_ALERTS, SafetyAlertsConfig.encode(cur.safetyAlerts))
            .putString(PrefsKeys.SAVED_PLACES, SavedPlacesCatalog.encode(cur.savedPlaces))
            .putInt(PrefsKeys.COLD_BOOT_VOL_CAP_PCT, cur.coldBootVolumeCapPct)
            .putString(PrefsKeys.FUEL_CALIBRATION, encodedFuelCalibration)
            .putBoolean(PrefsKeys.BACKUP_PREFER_INTERNAL, backupPreferInternal)
            .putLong(PrefsKeys.LAST_LAT, java.lang.Double.doubleToRawLongBits(bg.lastLat))
            .putLong(PrefsKeys.LAST_LON, java.lang.Double.doubleToRawLongBits(bg.lastLon))
            .putLong(PrefsKeys.LAST_RADIO_FREQ, java.lang.Double.doubleToRawLongBits(bg.lastRadioFreqMhz))
            .putString(PrefsKeys.RADIO_PRESETS, FmRadioPresets.encodeNormalized(bg.radioPresetsTenths))
            .putLong(PrefsKeys.TOTAL_GPS_KM, java.lang.Double.doubleToRawLongBits(bg.totalGpsDistanceKm))
            .putLong(PrefsKeys.TOTAL_ENGINE_SEC, bg.totalEngineSeconds)
            .putString(PrefsKeys.TRIP_A_STATE, PersistedTripState.encode(bg.tripAState))
            .putString(PrefsKeys.TRIP_B_STATE, PersistedTripState.encode(bg.tripBState))
            .putString(PrefsKeys.ACTIVE_TRIP_LEG, bg.activeTripLeg.wireCode)
            .putString(PrefsKeys.WP_OBD_GAUGE_SLOTS, WidgetMetricsEngine.encodeList(cur.widgetPrefs.obdGaugeSlots))
            .putString(PrefsKeys.WP_TRIP_OBD_STRIP_SLOTS, WidgetMetricsEngine.encodeList(cur.widgetPrefs.tripObdStripSlots))
            .putString(PrefsKeys.WP_TRIP_CELLS, WidgetMetricsEngine.encodeList(cur.widgetPrefs.tripCells))
            .putString(PrefsKeys.WP_SPEED_SOURCE, cur.widgetPrefs.speedSource.name)
            .putString(PrefsKeys.WP_SPEEDO_SUB_METRIC, cur.widgetPrefs.speedoSubMetric.name)
            .putString(PrefsKeys.WP_QUICK_ACTION_SLOTS, WidgetMetricsEngine.encodeList(cur.widgetPrefs.quickActionSlots))
            .putString(PrefsKeys.WP_WEATHER_DETAIL_MODE, cur.widgetPrefs.weatherDetailMode.name)
            .putLong(PrefsKeys.ODO_BASE_KM, java.lang.Double.doubleToRawLongBits(cur.maintenanceConfig.odometerBaseKm))
            .putInt(PrefsKeys.SERVICE_INTERVAL_KM, cur.maintenanceConfig.serviceIntervalKm)
            .putInt(PrefsKeys.SERVICE_INTERVAL_HOURS, cur.maintenanceConfig.serviceIntervalHours)
            .putLong(PrefsKeys.SERVICE_START_ODO_KM, java.lang.Double.doubleToRawLongBits(cur.maintenanceConfig.serviceStartOdoKm))
            .putLong(PrefsKeys.SERVICE_START_ENGINE_SEC, cur.maintenanceConfig.serviceStartEngineSec)
            .putInt(PrefsKeys.GRM_INTERVAL_KM, cur.maintenanceConfig.grmIntervalKm)
            .putLong(PrefsKeys.GRM_START_ODO_KM, java.lang.Double.doubleToRawLongBits(cur.maintenanceConfig.grmStartOdoKm))
            .putInt(PrefsKeys.PLUGS_INTERVAL_KM, cur.maintenanceConfig.plugsIntervalKm)
            .putLong(PrefsKeys.PLUGS_START_ODO_KM, java.lang.Double.doubleToRawLongBits(cur.maintenanceConfig.plugsStartOdoKm))
            .putInt(PrefsKeys.BRAKE_INTERVAL_KM, cur.maintenanceConfig.brakeFluidIntervalKm)
            .putLong(PrefsKeys.BRAKE_START_ODO_KM, java.lang.Double.doubleToRawLongBits(cur.maintenanceConfig.brakeFluidStartOdoKm))
            .putLong(PrefsKeys.OSAGO_EXPIRY_EPOCH_DAY, cur.maintenanceConfig.osagoExpiryEpochDay)
        PreferredAppsConfig.encodeJsonChecked(cur.preferredApps, maxPreferredAppsBytes)?.let {
            editor.putString(PrefsKeys.PREFERRED_APPS, it)
        }
        for (skin in LauncherSkin.entries) {
            val slots = cur.slotsBySkin[skin] ?: WidgetLayoutEngine.defaultSlotsFor(skin)
            editor.putString("slots_v3_${skin.name}", WidgetLayoutEngine.encode(slots))
        }
        val w = bg.cachedWeather
        if (w != null && w.updatedAtMs > 0L) {
            editor.putInt(PrefsKeys.WEATHER_TEMP, w.tempC).putInt(PrefsKeys.WEATHER_FEELS, w.feelsLikeC)
                .putInt(PrefsKeys.WEATHER_MIN, w.minC).putInt(PrefsKeys.WEATHER_MAX, w.maxC)
                .putInt(PrefsKeys.WEATHER_WIND, w.windKmh).putInt(PrefsKeys.WEATHER_CODE, w.wmoCode)
                .putString(PrefsKeys.WEATHER_COND, w.conditionRu).putString(PrefsKeys.WEATHER_ICON, w.iconSymbol)
                .putLong(PrefsKeys.WEATHER_UPDATED, w.updatedAtMs)
            w.humidityPercent?.let { editor.putInt(PrefsKeys.WEATHER_HUMIDITY, it) } ?: editor.remove(PrefsKeys.WEATHER_HUMIDITY)
            w.pressureMmHg?.let { editor.putInt(PrefsKeys.WEATHER_PRESSURE_MMHG, it) } ?: editor.remove(PrefsKeys.WEATHER_PRESSURE_MMHG)
            if (bg.weatherLat != null && bg.weatherLon != null) {
                editor.putLong(PrefsKeys.WEATHER_LAT, java.lang.Double.doubleToRawLongBits(bg.weatherLat))
                    .putLong(PrefsKeys.WEATHER_LON, java.lang.Double.doubleToRawLongBits(bg.weatherLon))
            } else {
                editor.remove(PrefsKeys.WEATHER_LAT).remove(PrefsKeys.WEATHER_LON)
            }
        } else {
            editor.remove(PrefsKeys.WEATHER_TEMP).remove(PrefsKeys.WEATHER_FEELS)
                .remove(PrefsKeys.WEATHER_MIN).remove(PrefsKeys.WEATHER_MAX)
                .remove(PrefsKeys.WEATHER_WIND).remove(PrefsKeys.WEATHER_CODE)
                .remove(PrefsKeys.WEATHER_COND).remove(PrefsKeys.WEATHER_ICON)
                .remove(PrefsKeys.WEATHER_UPDATED).remove(PrefsKeys.WEATHER_HUMIDITY)
                .remove(PrefsKeys.WEATHER_PRESSURE_MMHG).remove(PrefsKeys.WEATHER_LAT).remove(PrefsKeys.WEATHER_LON)
        }
        return editor
    }
}
