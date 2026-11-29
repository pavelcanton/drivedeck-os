package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.util.Locale
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.truncate

/**
 * Pure offline NOAA Solar Position approximation for determining astronomical
 * day vs night from GPS coordinates and UTC time (no network needed).
 */
object NoaaSolarCalculator {
    const val SUNSET_ZENITH_DEG = 90.833

    /**
     * Computes solar zenith angle in degrees (0° = overhead, 90.833° = horizon/sunset).
     *
     * @param latDeg Latitude in degrees (-90..90)
     * @param lonDeg Longitude in degrees (-180..180, East positive)
     * @param dayOfYear 1..366 (UTC)
     * @param utcHours Fractional UTC hour 0.0..24.0
     */
    fun solarZenithDegrees(
        latDeg: Double,
        lonDeg: Double,
        dayOfYear: Int,
        utcHours: Double
    ): Double {
        if (!latDeg.isFinite() || !lonDeg.isFinite() || !utcHours.isFinite()) return Double.NaN
        val dayOffset = ((dayOfYear.toDouble() - 1.0) % 365.0 + ((utcHours / 24.0) - 0.5) % 365.0) % 365.0
        val gamma = (2.0 * PI / 365.0) * dayOffset

        // Equation of time in minutes
        val eqTime = 229.18 * (
            0.000075 +
                0.001868 * cos(gamma) -
                0.032077 * sin(gamma) -
                0.014615 * cos(2.0 * gamma) -
                0.040849 * sin(2.0 * gamma)
            )

        // Solar declination in radians
        val decl = 0.006918 -
            0.399912 * cos(gamma) +
            0.070257 * sin(gamma) -
            0.006758 * cos(2.0 * gamma) +
            0.000907 * sin(2.0 * gamma) -
            0.002697 * cos(3.0 * gamma) +
            0.00148 * sin(3.0 * gamma)

        val trueSolarTimeMinutes = ((utcHours % 24.0) * 60.0 + eqTime + 4.0 * (lonDeg % 360.0)) % 1440.0
        val normalizedSolarMinutes = if (trueSolarTimeMinutes < 0.0) {
            trueSolarTimeMinutes + 1440.0
        } else {
            trueSolarTimeMinutes
        }
        val hourAngleDeg = normalizedSolarMinutes / 4.0 - 180.0
        val hourAngleRad = Math.toRadians(hourAngleDeg)
        val latRad = Math.toRadians(latDeg.coerceIn(-89.9, 89.9))

        val cosZenith = (
            sin(latRad) * sin(decl) +
                cos(latRad) * cos(decl) * cos(hourAngleRad)
            ).coerceIn(-1.0, 1.0)

        return Math.toDegrees(acos(cosZenith))
    }

    fun isAstronomicalNight(
        latDeg: Double,
        lonDeg: Double,
        dayOfYear: Int,
        utcHours: Double
    ): Boolean = solarZenithDegrees(latDeg, lonDeg, dayOfYear, utcHours) > SUNSET_ZENITH_DEG
}

enum class ThemeOverrideMode {
    AUTO,
    DAY,
    NIGHT
}

enum class ThemeSource(val labelRu: String) {
    MANUAL("Ручной"),
    CAN_BUS("CAN-шина"),
    SOLAR("Солнце"),
    CLOCK("Часы")
}

@Immutable
data class ClockTick(
    val minuteEpoch: Long,
    val zoneId: String
)

@Immutable
data class DayNightDecision(
    val isNight: Boolean,
    val source: ThemeSource
)

/**
 * 4-tier Day/Night arbiter:
 * 1. Manual override (DAY / NIGHT)
 * 2. CAN bus headlights / XYAuto theme signal (`xy.auto.canbus.light`, `xy.android.action.update_theme`)
 * 3. Offline NOAA Solar elevation from last GPS coordinates
 * 4. Local clock fallback (night if hour < 7 or hour >= 19)
 */
object DayNightController {
    fun resolve(
        overrideMode: ThemeOverrideMode,
        canHeadlightsOn: Boolean?,
        latDeg: Double?,
        lonDeg: Double?,
        utcDayOfYear: Int,
        utcHours: Double,
        localHourOfDay: Int
    ): DayNightDecision {
        when (overrideMode) {
            ThemeOverrideMode.DAY -> return DayNightDecision(false, ThemeSource.MANUAL)
            ThemeOverrideMode.NIGHT -> return DayNightDecision(true, ThemeSource.MANUAL)
            ThemeOverrideMode.AUTO -> Unit
        }

        // CAN headlights: only `true` forces CAN-BUS night mode.
        // `false` (headlights off) releases the CAN tier so solar/clock can decide —
        // the device may report Headlamp=0 / Lamplet_state=1 (Day) persistently,
        // and latching CAN=Day would kill solar twilight detection.
        if (canHeadlightsOn == true) {
            return DayNightDecision(true, ThemeSource.CAN_BUS)
        }

        if (latDeg != null && lonDeg != null &&
            latDeg in -90.0..90.0 && lonDeg in -180.0..180.0 &&
            !(latDeg == 0.0 && lonDeg == 0.0) &&
            utcDayOfYear in 1..366 && utcHours.isFinite()
        ) {
            val zenith = NoaaSolarCalculator.solarZenithDegrees(
                latDeg = latDeg,
                lonDeg = lonDeg,
                dayOfYear = utcDayOfYear,
                utcHours = utcHours
            )
            if (zenith.isFinite()) {
                return DayNightDecision(zenith > NoaaSolarCalculator.SUNSET_ZENITH_DEG, ThemeSource.SOLAR)
            }
        }

        val clockNight = localHourOfDay < 7 || localHourOfDay >= 19
        return DayNightDecision(clockNight, ThemeSource.CLOCK)
    }

    /**
     * Pure polymorphic parser for XYAuto / YT5760B CAN headlight & theme broadcasts.
     * Accepts [Boolean], [Number], or [String] extras cleanly without typed-extra mismatches.
     *
     * Verified ROM behavior (confirmed via live `mediatek-services.jar` + `CanBus1.apk` disassembly):
     * - `xy.xygala.lamplet`: broadcast extra `lamplet_state` uses `0=Day, 1=Night` (any `> 0` -> Night);
     *   note that `Settings.System "Lamplet_state"` stores `+1` (`1=Day, 2=Night`), whereas this broadcast
     *   parser falls back to `Settings.System "Headlamp" != 0` when the broadcast extra is absent.
     * - `xy.auto.canbus.light`: `light > 0` (or `state > 0`) -> Night, `0` -> Day.
     * - `xy.android.headlamp.on` / `xy.android.headlamp.off` -> Night / Day.
     * - `xy.android.action.update_theme`: honors explicit night/theme extra; if absent, falls back
     *   to `Settings.Secure "theme_mode"` (`1` -> Day, `!= 1` e.g. `2` -> Night), or releases CAN override
     *   if no setting is available.
     */
    fun parseCanLightSignal(
        action: String,
        lightExtra: Any? = null,
        stateExtra: Any? = null,
        lampletStateExtra: Any? = null,
        isNightSnakeExtra: Any? = null,
        isNightCamelExtra: Any? = null,
        themeIntExtra: Any? = null,
        settingsHeadlamp: Int? = null,
        settingsThemeMode: Int? = null
    ): CanLightEvent = when (action) {
        "xy.auto.canbus.light" -> {
            val v = parseSignalInt(lightExtra)?.takeIf { it >= 0 } ?: parseSignalInt(stateExtra)
            when {
                v == null || v < 0 -> CanLightEvent.Ignore
                v == 0 -> CanLightEvent.SetNight(false)
                else -> CanLightEvent.SetNight(true)
            }
        }
        "xy.xygala.lamplet" -> {
            val v = parseSignalInt(lampletStateExtra)?.takeIf { it >= 0 } ?: settingsHeadlamp
            when {
                v == null || v < 0 -> CanLightEvent.Ignore
                v == 0 -> CanLightEvent.SetNight(false)
                else -> CanLightEvent.SetNight(true)
            }
        }
        "xy.android.headlamp.on" -> CanLightEvent.SetNight(true)
        "xy.android.headlamp.off" -> CanLightEvent.SetNight(false)
        "xy.android.action.update_theme" -> {
            val snakeBool = parseSignalBool(isNightSnakeExtra)
            val camelBool = parseSignalBool(isNightCamelExtra)
            val themeInt = parseThemeCode(themeIntExtra)
            when {
                snakeBool != null -> CanLightEvent.SetNight(snakeBool)
                camelBool != null -> CanLightEvent.SetNight(camelBool)
                themeInt != null && themeInt >= 0 -> parseThemeModeSetting(themeInt)
                settingsThemeMode != null -> parseThemeModeSetting(settingsThemeMode)
                else -> CanLightEvent.ReleaseOverride
            }
        }
        else -> CanLightEvent.Ignore
    }

    fun parseHeadlampSetting(value: Int?): CanLightEvent = when {
        value == null || value < 0 -> CanLightEvent.Ignore
        else -> CanLightEvent.SetNight(value != 0)
    }

    /**
     * Parses `Settings.System "Lamplet_state"` which uses a `+1` offset on YT5760B
     * (`1=Day, 2=Night`, verified via `mediatek-services.jar` + `CanBus1.apk`),
     * whereas the `xy.xygala.lamplet` broadcast extra `lamplet_state` uses `0=Day, 1=Night`.
     */
    fun parseLampletStateSetting(value: Int?): CanLightEvent = when {
        value == null || value < 1 -> CanLightEvent.Ignore
        else -> CanLightEvent.SetNight(value >= 2)
    }

    fun parseThemeModeSetting(value: Int?): CanLightEvent = when {
        value == null || value <= 0 -> CanLightEvent.ReleaseOverride
        value == 1 -> CanLightEvent.SetNight(false)
        else -> CanLightEvent.SetNight(true)
    }

    private fun parseNumberAsInt(raw: Number): Int? = when (raw) {
        is Byte, is Short, is Int -> raw.toInt()
        is Long -> if (raw in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) raw.toInt() else null
        is Float, is Double -> {
            val d = raw.toDouble()
            if (d.isFinite() && d >= Int.MIN_VALUE.toDouble() && d <= Int.MAX_VALUE.toDouble() && d == truncate(d)) {
                d.toInt()
            } else {
                null
            }
        }
        else -> null
    }

    private fun parseThemeCode(raw: Any?): Int? = when (raw) {
        null -> null
        is Boolean -> null
        is Number -> parseNumberAsInt(raw)
        is String -> {
            if (raw.length > MAX_SIGNAL_EXTRA_LEN) {
                null
            } else {
                when (raw.trim().lowercase(Locale.ROOT)) {
                    "day" -> 1
                    "night" -> 2
                    else -> raw.trim().toIntOrNull()
                }
            }
        }
        else -> null
    }

    private fun parseSignalInt(raw: Any?): Int? = when (raw) {
        null -> null
        is Boolean -> if (raw) 1 else 0
        is Number -> parseNumberAsInt(raw)
        is String -> {
            if (raw.length > MAX_SIGNAL_EXTRA_LEN) {
                null
            } else {
                when (raw.trim().lowercase(Locale.ROOT)) {
                    "true", "on" -> 1
                    "false", "off" -> 0
                    else -> raw.trim().toIntOrNull()
                }
            }
        }
        else -> null
    }

    private fun parseSignalBool(raw: Any?): Boolean? = when (raw) {
        null -> null
        is Boolean -> raw
        is Number -> parseNumberAsInt(raw)?.takeIf { it >= 0 }?.let { it != 0 }
        is String -> {
            if (raw.length > MAX_SIGNAL_EXTRA_LEN) {
                null
            } else {
                when (raw.trim().lowercase(Locale.ROOT)) {
                    "true", "on", "1", "night" -> true
                    "false", "off", "0", "day" -> false
                    else -> raw.trim().toIntOrNull()?.takeIf { it >= 0 }?.let { it != 0 }
                }
            }
        }
        else -> null
    }

    private const val MAX_SIGNAL_EXTRA_LEN = 32
}

sealed class CanLightEvent {
    data class SetNight(val isNight: Boolean) : CanLightEvent()
    data object ReleaseOverride : CanLightEvent()
    data object Ignore : CanLightEvent()
}
