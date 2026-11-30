package tools.hulauncher.data

import androidx.compose.runtime.Immutable
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.WidgetLayoutEngine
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
    companion object {
        internal const val MIN_TEMP_C = -90
        internal const val MAX_TEMP_C = 70
        internal const val MAX_WIND_KMH = 300
        internal const val MIN_HUMIDITY_PCT = 0
        internal const val MAX_HUMIDITY_PCT = 100
        internal const val MIN_PRESSURE_MMHG = 650
        internal const val MAX_PRESSURE_MMHG = 850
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
                conditionRu = cond,
                iconSymbol = symbol,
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
    val lastLat: Double = DEFAULT_LAT_KEMEROVO,
    val lastLon: Double = DEFAULT_LON_KEMEROVO,
    val lastRadioFreqMhz: Double = 102.3,
    val cachedWeather: WeatherInfo? = null,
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
    val savedPlaces: List<SavedPlace> = emptyList()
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
    val cachedWeather: WeatherInfo? = null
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
