package tools.hulauncher.data

import androidx.compose.runtime.Immutable
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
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
)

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
    val vehicleName: String = ""
) {
    fun slotsForCurrentSkin(): List<WidgetSlotConfig> =
        slotsBySkin[skin] ?: WidgetLayoutEngine.defaultSlotsFor(skin)

    companion object {
        const val DEFAULT_LAT_KEMEROVO = 55.354968
        const val DEFAULT_LON_KEMEROVO = 86.087314
        const val MAX_VEHICLE_NAME_LEN = 24

        private val VEHICLE_CTRL_REGEX = Regex("""[\p{Cntrl}]+""")
        private val VEHICLE_WS_REGEX = Regex("""\s+""")

        val DEFAULT_PINNED_PACKAGES: List<String> = QuickApp.DEFAULT_PINNED_PACKAGES

        /**
         * Strips control characters/newlines, collapses whitespace, trims, and clamps to
         * [MAX_VEHICLE_NAME_LEN] chars; blank input becomes `""` (neutral DriveDeck OS greeting).
         */
        fun sanitizeVehicleName(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val noCtrl = VEHICLE_CTRL_REGEX.replace(raw.take(256), " ")
            return VEHICLE_WS_REGEX.replace(noCtrl, " ")
                .trim()
                .take(MAX_VEHICLE_NAME_LEN)
                .trimEnd()
        }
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
