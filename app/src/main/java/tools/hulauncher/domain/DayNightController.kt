package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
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
    private const val J2000_REF_EPOCH_DAYS = 9496.5 // 2026-01-01 00:00 UTC (JD 2461041.5 - J2000.0)
    private const val TROPICAL_YEAR_DAYS = 365.24219

    fun solarZenithDegrees(
        latDeg: Double,
        lonDeg: Double,
        dayOfYear: Int,
        utcHours: Double
    ): Double {
        if (!latDeg.isFinite() || !lonDeg.isFinite() || !utcHours.isFinite()) return Double.NaN
        val rawDays = (dayOfYear.toDouble() - 1.0) + (utcHours / 24.0)
        val wrappedDays = if (abs(rawDays) > 3660.0) {
            val m = rawDays % TROPICAL_YEAR_DAYS
            if (m < 0.0) m + TROPICAL_YEAR_DAYS else m
        } else {
            rawDays
        }
        val n = J2000_REF_EPOCH_DAYS + wrappedDays
        val meanLonDeg = normalizeDeg360(280.460 + 0.9856474 * n)
        val meanAnomalyRad = Math.toRadians(normalizeDeg360(357.528 + 0.9856003 * n))
        val eclipticLonRad = Math.toRadians(
            meanLonDeg + 1.915 * sin(meanAnomalyRad) + 0.020 * sin(2.0 * meanAnomalyRad)
        )
        val obliquityRad = Math.toRadians(23.439 - 0.0000004 * n)
        val decl = asin((sin(obliquityRad) * sin(eclipticLonRad)).coerceIn(-1.0, 1.0))

        val rightAscensionDeg = normalizeDeg360(
            Math.toDegrees(atan2(cos(obliquityRad) * sin(eclipticLonRad), cos(eclipticLonRad)))
        )
        var diffDeg = (meanLonDeg - rightAscensionDeg + 180.0) % 360.0
        if (diffDeg < 0.0) diffDeg += 360.0
        val eqTime = 4.0 * (diffDeg - 180.0)

        val trueSolarTimeMinutes = ((utcHours % 24.0) * 60.0 + eqTime + 4.0 * (lonDeg % 360.0)) % 1440.0
        val normalizedSolarMinutes = if (trueSolarTimeMinutes < 0.0) {
            trueSolarTimeMinutes + 1440.0
        } else {
            trueSolarTimeMinutes
        }
        val hourAngleRad = Math.toRadians(normalizedSolarMinutes / 4.0 - 180.0)
        val latRad = Math.toRadians(latDeg.coerceIn(-90.0, 90.0))

        val cosZenith = (
            sin(latRad) * sin(decl) +
                cos(latRad) * cos(decl) * cos(hourAngleRad)
            ).coerceIn(-1.0, 1.0)

        return Math.toDegrees(acos(cosZenith))
    }

    private fun normalizeDeg360(deg: Double): Double {
        var v = deg % 360.0
        if (v < 0.0) v += 360.0
        return v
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
            utcDayOfYear in 1..366 && utcHours.isFinite() && utcHours in 0.0..24.0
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
