package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import kotlin.math.abs

/**
 * Speedometer threshold presets calibrated for Russian road limits (+20 km/h tolerance).
 * Tapping the speedometer cycles through presets without obstructing driving.
 */
enum class SpeedLimitPreset(
    val limitKmh: Int,
    val badgeRu: String,
    val labelRu: String
) {
    CITY_78(78, "≤78", "Город 78"),
    HIGHWAY_108(108, "≤108", "Трасса 108"),
    EXPRESS_128(128, "≤128", "Магистраль 128"),
    OFF(0, "Выкл", "Без порога");

    fun next(): SpeedLimitPreset = when (this) {
        CITY_78 -> HIGHWAY_108
        HIGHWAY_108 -> EXPRESS_128
        EXPRESS_128 -> OFF
        OFF -> CITY_78
    }
}

enum class SpeedAlertState {
    NORMAL,
    APPROACHING,
    EXCEEDING
}

enum class BlackIceRisk(val badgeRu: String) {
    NONE(""),
    CAUTION("❄ Гололёд"),
    HIGH("❄ Гололёд!")
}

/**
 * Optional cold-boot auto-launch target triggered once after head-unit startup.
 */
enum class AutoLaunchTarget(val labelRu: String) {
    NONE("Лаунчер"),
    YANDEX_MAPS("Я.Карты"),
    YANDEX_MUSIC("Я.Музыка"),
    ZLINK("ZLink")
}

/**
 * Automatic Day/Night display brightness settings.
 */
@Immutable
data class AutoBrightnessConfig(
    val enabled: Boolean = false,
    val dayPercent: Int = DEFAULT_DAY_PERCENT,
    val nightPercent: Int = DEFAULT_NIGHT_PERCENT
) {
    companion object {
        const val MIN_PERCENT = 10
        const val MAX_PERCENT = 100
        const val DEFAULT_DAY_PERCENT = 85
        const val DEFAULT_NIGHT_PERCENT = 25

        val DAY_PRESETS: List<Int> = listOf(60, 80, 90, 100)
        val NIGHT_PRESETS: List<Int> = listOf(15, 25, 35, 50)
    }
}

/**
 * Pure driver-assistance rules (speed threshold state, Siberian black-ice weather risk,
 * and Day/Night automatic display brightness clamping).
 */
object DriverAssistRules {
    private const val APPROACHING_MARGIN_KMH = 5

    fun evaluateSpeedAlert(speedKmh: Int, preset: SpeedLimitPreset): SpeedAlertState {
        val limit = preset.limitKmh
        if (limit <= 0 || speedKmh <= 0) return SpeedAlertState.NORMAL
        return when {
            speedKmh >= limit -> SpeedAlertState.EXCEEDING
            speedKmh >= limit - APPROACHING_MARGIN_KMH -> SpeedAlertState.APPROACHING
            else -> SpeedAlertState.NORMAL
        }
    }

    /**
     * Evaluates Siberian black-ice risk from Open-Meteo temperature and WMO weather code:
     * - Precipitation/fog (`45, 48, 51..86, 95..99`) within `-5..+3 °C` -> [BlackIceRisk.HIGH]
     * - Dry conditions within `-4..+3 °C` -> [BlackIceRisk.CAUTION]
     * - Outside that window -> [BlackIceRisk.NONE]
     */
    fun evaluateBlackIceRisk(tempC: Int, wmoCode: Int): BlackIceRisk {
        val wetOrFog = wmoCode == 45 || wmoCode == 48 || wmoCode in 51..86 || wmoCode in 95..99
        return when {
            wetOrFog && tempC in -5..3 -> BlackIceRisk.HIGH
            tempC in -4..3 -> BlackIceRisk.CAUTION
            else -> BlackIceRisk.NONE
        }
    }

    fun sanitizeAutoBrightness(raw: AutoBrightnessConfig): AutoBrightnessConfig =
        AutoBrightnessConfig(
            enabled = raw.enabled,
            dayPercent = raw.dayPercent.coerceIn(AutoBrightnessConfig.MIN_PERCENT, AutoBrightnessConfig.MAX_PERCENT),
            nightPercent = raw.nightPercent.coerceIn(AutoBrightnessConfig.MIN_PERCENT, AutoBrightnessConfig.MAX_PERCENT)
        )

    fun targetBrightnessPercent(config: AutoBrightnessConfig, isNight: Boolean): Int {
        val safe = sanitizeAutoBrightness(config)
        return if (isNight) safe.nightPercent else safe.dayPercent
    }

    /**
     * Pure gesture classifier for opening the App Drawer with a right-to-left (towards driver) swipe.
     * - Within `edgeZonePx` of the right display edge, a clear horizontal left swipe always opens the
     *   drawer even when a 3D map sits on the right side (e.g. Teyes Cockpit).
     * - Across the rest of the dashboard, it fires ONLY when no child (3D map pan / horizontal scroll)
     *   consumed the drag, preventing gesture conflicts.
     */
    fun shouldTriggerRightToLeftDrawerOpen(
        startX: Float,
        containerWidthPx: Float,
        totalDx: Float,
        totalDy: Float,
        edgeZonePx: Float,
        edgeThresholdPx: Float,
        bodyThresholdPx: Float,
        childConsumed: Boolean
    ): Boolean {
        if (!startX.isFinite() || !containerWidthPx.isFinite() || !totalDx.isFinite() ||
            !totalDy.isFinite() || !edgeZonePx.isFinite() || !edgeThresholdPx.isFinite() ||
            !bodyThresholdPx.isFinite()
        ) return false
        if (containerWidthPx <= 0f || totalDx >= 0f ||
            edgeZonePx < 0f || edgeZonePx > containerWidthPx ||
            edgeThresholdPx <= 0f || bodyThresholdPx <= 0f
        ) return false
        val absDx = abs(totalDx)
        val absDy = abs(totalDy)
        val isRightEdge = edgeZonePx > 0f && startX >= (containerWidthPx - edgeZonePx)
        if (isRightEdge) {
            return absDx >= edgeThresholdPx && absDx > absDy * 1.35f
        }
        if (childConsumed) return false
        return absDx >= bodyThresholdPx && absDx > absDy * 1.55f
    }

    /**
     * Pure gesture classifier for closing the App Drawer with a left-to-right swipe from page 0.
     */
    fun shouldTriggerLeftToRightDrawerClose(
        totalDx: Float,
        totalDy: Float,
        thresholdPx: Float,
        childConsumed: Boolean
    ): Boolean {
        if (childConsumed || !totalDx.isFinite() || !totalDy.isFinite() || !thresholdPx.isFinite()) {
            return false
        }
        if (totalDx <= 0f || thresholdPx <= 0f) return false
        return totalDx >= thresholdPx && totalDx > abs(totalDy) * 1.50f
    }
}
