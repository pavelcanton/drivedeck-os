package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.NoaaSolarCalculator
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.ThemeSource
import tools.hulauncher.ui.screens.formatRussianAppsCount
import tools.hulauncher.ui.screens.resolveRussianGreeting
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tan

class DayNightAndSolarTest {
    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
        private const val MSK_LAT = 55.7558
        private const val MSK_LON = 37.6173
        private const val EQ_LAT = 0.0
        private const val EQ_LON = 0.0
        private const val MURMANSK_LAT = 68.9707
        private const val MURMANSK_LON = 33.0750
        private const val SYDNEY_LAT = -33.8688
        private const val SYDNEY_LON = 151.2093
        private const val SF_LAT = 37.7749
        private const val SF_LON = -122.4194
        private const val SOLAR_HORIZON_ZENITH_DEG = 90.833
    }

    /**
     * Independent astronomical Julian Day calculation (Jean Meeus, Astronomical Algorithms, Ch. 7).
     */
    private fun oracleJulianDay(year: Int, month: Int, day: Int, utcHours: Double): Double {
        var y = year
        var m = month
        if (m <= 2) {
            y -= 1
            m += 12
        }
        val a = y / 100
        val b = 2 - a + (a / 4)
        return floor(365.25 * (y + 4716)) + floor(30.6001 * (m + 1)) + day + utcHours / 24.0 + b - 1524.5
    }

    /**
     * Completely independent NOAA/Meeus J2000.0 solar elevation & zenith oracle:
     * computes Julian Day -> Julian century T -> geometric mean longitude L0 -> mean anomaly M ->
     * eccentricity e -> equation of center C -> apparent ecliptic longitude lambda -> obliquity eps ->
     * declination delta -> equation of time -> true solar time -> hour angle H ->
     * sin(alpha) = sin(phi)sin(delta) + cos(phi)cos(delta)cos(H).
     * Returns solar zenith angle in degrees (90 - elevation).
     */
    private fun oracleMeeusSolarZenithDeg(
        latDeg: Double,
        lonDeg: Double,
        year: Int,
        month: Int,
        day: Int,
        utcHours: Double
    ): Double {
        val jd = oracleJulianDay(year, month, day, utcHours)
        val t = (jd - 2451545.0) / 36525.0

        val l0 = ((280.46646 + t * (36000.76983 + 0.0003032 * t)) % 360.0 + 360.0) % 360.0
        val meanAnomalyDeg = 357.52911 + t * (35999.05029 - 0.0001537 * t)
        val mRad = Math.toRadians(meanAnomalyDeg)
        val ecc = 0.016708634 - t * (0.000042037 + 0.0000001267 * t)

        val eqOfCenterDeg = sin(mRad) * (1.914602 - t * (0.004817 + 0.000014 * t)) +
            sin(2.0 * mRad) * (0.019993 - 0.000101 * t) +
            sin(3.0 * mRad) * 0.000289

        val sunTrueLongDeg = l0 + eqOfCenterDeg
        val omegaDeg = 125.04 - 1934.136 * t
        val apparentLongDeg = sunTrueLongDeg - 0.00569 - 0.00478 * sin(Math.toRadians(omegaDeg))

        val meanObliqDeg = 23.0 + (26.0 + (21.448 - t * (46.815 + t * (0.00059 - t * 0.001813))) / 60.0) / 60.0
        val corrObliqDeg = meanObliqDeg + 0.00256 * cos(Math.toRadians(omegaDeg))
        val obliqRad = Math.toRadians(corrObliqDeg)
        val lambdaRad = Math.toRadians(apparentLongDeg)

        val declRad = asin((sin(obliqRad) * sin(lambdaRad)).coerceIn(-1.0, 1.0))

        val yTan = tan(obliqRad / 2.0)
        val ySq = yTan * yTan
        val l0Rad = Math.toRadians(l0)
        val eqTimeRad = ySq * sin(2.0 * l0Rad) -
            2.0 * ecc * sin(mRad) +
            4.0 * ecc * ySq * sin(mRad) * cos(2.0 * l0Rad) -
            0.5 * ySq * ySq * sin(4.0 * l0Rad) -
            1.25 * ecc * ecc * sin(2.0 * mRad)
        val eqTimeMin = 4.0 * Math.toDegrees(eqTimeRad)

        val rawTst = (utcHours * 60.0 + eqTimeMin + 4.0 * lonDeg) % 1440.0
        val tstMin = if (rawTst < 0.0) rawTst + 1440.0 else rawTst
        val hourAngleRad = Math.toRadians(tstMin / 4.0 - 180.0)
        val latRad = Math.toRadians(latDeg)

        val sinAlpha = (sin(latRad) * sin(declRad) + cos(latRad) * cos(declRad) * cos(hourAngleRad)).coerceIn(-1.0, 1.0)
        val elevationDeg = Math.toDegrees(asin(sinAlpha))
        return 90.0 - elevationDeg
    }

    private fun daysInMonths(year: Int): IntArray {
        val isLeap = (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)
        return intArrayOf(31, if (isLeap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
    }

    @Test
    fun noaaSolarCalculatorMatchesIndependentMeeusOracleAcross365DaysBy24HoursForFiveCities() {
        data class City(val name: String, val lat: Double, val lon: Double)
        val cities = listOf(
            City("Kemerovo", KEM_LAT, KEM_LON),
            City("Moscow", MSK_LAT, MSK_LON),
            City("Equator", EQ_LAT, EQ_LON),
            City("Murmansk", MURMANSK_LAT, MURMANSK_LON),
            City("Sydney", SYDNEY_LAT, SYDNEY_LON),
            City("SanFrancisco", SF_LAT, SF_LON)
        )
        val year = 2026
        val monthDays = daysInMonths(year)
        val maxAllowedZenithErrDeg = 0.65

        for (city in cities) {
            var dayOfYear = 0
            var worstErr = 0.0
            for (month in 1..12) {
                for (day in 1..monthDays[month - 1]) {
                    dayOfYear++
                    for (hour in 0..23) {
                        val utc = hour.toDouble()
                        val actualZenith = NoaaSolarCalculator.solarZenithDegrees(city.lat, city.lon, dayOfYear, utc)
                        val oracleZenith = oracleMeeusSolarZenithDeg(city.lat, city.lon, year, month, day, utc)
                        val err = abs(actualZenith - oracleZenith)
                        if (err > worstErr) worstErr = err

                        assertTrue(
                            "${city.name} $year-$month-$day ${hour}h UTC: zenith=$actualZenith vs Meeus=$oracleZenith (err=$err°)",
                            err <= maxAllowedZenithErrDeg
                        )
                        // Outside the ±0.65° twilight horizon band, astronomical day/night MUST agree 100%
                        if (abs(oracleZenith - SOLAR_HORIZON_ZENITH_DEG) > maxAllowedZenithErrDeg) {
                            val expectedNight = oracleZenith > SOLAR_HORIZON_ZENITH_DEG
                            assertEquals(
                                "${city.name} $year-$month-$day ${hour}h UTC day/night mismatch",
                                expectedNight,
                                NoaaSolarCalculator.isAstronomicalNight(city.lat, city.lon, dayOfYear, utc)
                            )
                        }
                    }
                }
            }
            assertTrue("${city.name} worst Meeus error $worstErr° exceeded limit", worstErr <= maxAllowedZenithErrDeg)
        }
    }

    @Test
    fun noaaSolarCalculatorHandlesPolarDayPolarNightSouthernHemisphereAndLeapYears2024And2028() {
        // 1. Murmansk (68.97°N, 33.08°E): June 21 = 24h polar day (NEVER night), Dec 21 = 24h polar night (NEVER day)
        for (minute in 0 until 1440 step 15) {
            val utc = minute / 60.0
            assertFalse(
                "Murmansk June 21 (polar day) must NEVER be night at utc=$utc",
                NoaaSolarCalculator.isAstronomicalNight(MURMANSK_LAT, MURMANSK_LON, 172, utc)
            )
            assertTrue(
                "Murmansk Dec 21 (polar night) must NEVER be day at utc=$utc",
                NoaaSolarCalculator.isAstronomicalNight(MURMANSK_LAT, MURMANSK_LON, 355, utc)
            )
        }

        // 2. Sydney (-33.87°S, 151.21°E): Dec 21 is austral summer (high noon sun), June 21 is austral winter
        val sydneySummerNoon = NoaaSolarCalculator.solarZenithDegrees(SYDNEY_LAT, SYDNEY_LON, 355, 2.0)
        val sydneyWinterNoon = NoaaSolarCalculator.solarZenithDegrees(SYDNEY_LAT, SYDNEY_LON, 172, 2.0)
        assertTrue("Sydney Dec noon zenith ($sydneySummerNoon°) must be much lower than Jun noon ($sydneyWinterNoon°)", sydneySummerNoon + 35.0 < sydneyWinterNoon)
        assertFalse(NoaaSolarCalculator.isAstronomicalNight(SYDNEY_LAT, SYDNEY_LON, 355, 2.0))
        assertTrue(NoaaSolarCalculator.isAstronomicalNight(SYDNEY_LAT, SYDNEY_LON, 172, 14.0))

        // 3. Leap days Feb 29, 2024 & Feb 29, 2028 (dayOfYear = 60) + Dec 31 leap year (dayOfYear = 366)
        for (leapYear in listOf(2024, 2028)) {
            for (hour in 0..23) {
                val utc = hour.toDouble()
                val feb29Actual = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 60, utc)
                val feb29Oracle = oracleMeeusSolarZenithDeg(KEM_LAT, KEM_LON, leapYear, 2, 29, utc)
                assertEquals("Leap day $leapYear-02-29 ${hour}h UTC", feb29Oracle, feb29Actual, 0.75)

                val dec31Actual = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 366, utc)
                val dec31Oracle = oracleMeeusSolarZenithDeg(KEM_LAT, KEM_LON, leapYear, 12, 31, utc)
                assertEquals("Leap year-end $leapYear-12-31 ${hour}h UTC", dec31Oracle, dec31Actual, 0.75)
            }
        }
    }

    @Test
    fun diurnalMinuteSweepHasZeroFlickerAndAtMostTwoTransitionsPerDay() {
        // Sweep a 1,440-minute local solar day starting from local solar midnight on equinoxes & solstices:
        // mid-latitude cities must start/end in night and have strictly 2 transitions (1 sunrise, 1 sunset),
        // proving monotonic horizon crossing without flicker even when equinox sunrise drifts across 00:00 UTC.
        for (dayOfYear in listOf(80, 172, 265, 355)) {
            for ((lat, lon) in listOf(KEM_LAT to KEM_LON, MSK_LAT to MSK_LON, EQ_LAT to EQ_LON, SYDNEY_LAT to SYDNEY_LON)) {
                val offsetMin = Math.round((lon / 15.0) * 60.0).toInt()
                val utcStartMin = -offsetMin
                fun isNightAtLocalMinute(localMin: Int): Boolean {
                    val totalUtcMin = utcStartMin + localMin
                    val evalDoy = dayOfYear + Math.floorDiv(totalUtcMin, 1_440)
                    val evalUtcHours = Math.floorMod(totalUtcMin, 1_440) / 60.0
                    return NoaaSolarCalculator.isAstronomicalNight(lat, lon, evalDoy, evalUtcHours)
                }

                var prev = isNightAtLocalMinute(0)
                assertTrue("Local solar midnight must be night for ($lat,$lon) doy=$dayOfYear", prev)
                var transitions = 0
                for (m in 1..1_440) {
                    val cur = isNightAtLocalMinute(m)
                    if (cur != prev) {
                        transitions++
                        prev = cur
                    }
                }
                assertTrue("Next local solar midnight must be night for ($lat,$lon) doy=$dayOfYear", prev)
                assertEquals(
                    "Expected exactly 2 clean day/night transitions (zero flicker) for ($lat,$lon) doy=$dayOfYear",
                    2,
                    transitions
                )
            }
        }
    }

    @Test
    fun dayNightControllerExhaustive72StateTruthTableAndAntiLatchVerification() {
        // Complete Cartesian product:
        // 3 ThemeOverrideMode × 3 canHeadlightsOn (null, false, true) × 2 solar states (day, night)
        // × 2 GPS validity states (valid Kemerovo, missing/invalid) × 2 clock states (day=13h, night=22h) = 72 cases
        val modes = ThemeOverrideMode.entries
        val canStates = listOf<Boolean?>(null, false, true)
        val solarScenarios = listOf(
            Triple("summerNoonDay", 172, 6.0) to false,
            Triple("winterEveningNight", 355, 11.0) to true
        )
        val gpsScenarios = listOf(
            (KEM_LAT to KEM_LON) to true,
            (null to null) to false
        )
        val clockScenarios = listOf(13 to false, 22 to true)

        var casesChecked = 0
        for (mode in modes) {
            for (can in canStates) {
                for ((solarInfo, expectedSolarNight) in solarScenarios) {
                    val (_, doy, utcHours) = solarInfo
                    for ((coords, hasValidGps) in gpsScenarios) {
                        val (lat, lon) = coords
                        for ((localHour, expectedClockNight) in clockScenarios) {
                            val actual = DayNightController.resolve(
                                overrideMode = mode,
                                canHeadlightsOn = can,
                                latDeg = lat,
                                lonDeg = lon,
                                utcDayOfYear = doy,
                                utcHours = utcHours,
                                localHourOfDay = localHour
                            )
                            val (expectedNight, expectedSource) = when {
                                mode == ThemeOverrideMode.DAY -> false to ThemeSource.MANUAL
                                mode == ThemeOverrideMode.NIGHT -> true to ThemeSource.MANUAL
                                can == true -> true to ThemeSource.CAN_BUS
                                hasValidGps -> expectedSolarNight to ThemeSource.SOLAR
                                else -> expectedClockNight to ThemeSource.CLOCK
                            }
                            assertEquals(
                                "Truth-table source mismatch: mode=$mode can=$can solar=$expectedSolarNight gps=$hasValidGps hr=$localHour",
                                expectedSource,
                                actual.source
                            )
                            assertEquals(
                                "Truth-table isNight mismatch: mode=$mode can=$can solar=$expectedSolarNight gps=$hasValidGps hr=$localHour",
                                expectedNight,
                                actual.isNight
                            )
                            casesChecked++
                        }
                    }
                }
            }
        }
        assertEquals(72, casesChecked)

        // Invalid / Null-Island / NaN / out-of-bounds coordinates always fall back to CLOCK
        val badCoords = listOf(
            0.0 to 0.0,
            Double.NaN to KEM_LON,
            KEM_LAT to Double.NaN,
            Double.POSITIVE_INFINITY to KEM_LON,
            90.0001 to 10.0,
            -90.0001 to 10.0,
            10.0 to 180.0001,
            10.0 to -180.0001,
            null to KEM_LON,
            KEM_LAT to null
        )
        for ((lat, lon) in badCoords) {
            val res = DayNightController.resolve(ThemeOverrideMode.AUTO, null, lat, lon, 172, 6.0, 12)
            assertEquals("Bad coords ($lat, $lon) must use CLOCK", ThemeSource.CLOCK, res.source)
            assertFalse(res.isNight)
        }

        // Exhaustive 24-hour clock fallback boundary oracle (night iff hour < 7 || hour >= 19)
        for (hour in 0..23) {
            val res = DayNightController.resolve(ThemeOverrideMode.AUTO, null, null, null, 172, 6.0, hour)
            assertEquals(ThemeSource.CLOCK, res.source)
            assertEquals("Clock hour $hour mismatch", hour < 7 || hour >= 19, res.isNight)
        }
    }

    @Test
    fun parsesAllCanBusBroadcastsSettingsObserversAndAdversarialExtras() {
        // xy.auto.canbus.light
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 2))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = 0))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = "1"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "on"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "OFF"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = "true"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = false))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light"))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = -1))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Double.NaN))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Double.POSITIVE_INFINITY))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "1".repeat(33)))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Any()))

        // xy.xygala.lamplet + Settings.System "Headlamp" fallback
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 2))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = "2"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 0))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = true))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.xygala.lamplet", settingsHeadlamp = 2))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.xygala.lamplet", settingsHeadlamp = 0))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.xygala.lamplet", settingsHeadlamp = null))

        // Explicit headlamp actions & unknown action
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.headlamp.on"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.headlamp.off"))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("com.example.unknown"))

        // xy.android.action.update_theme polarity (0=Release, 1=Day, 2=Night) & priority order
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = false))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "night", settingsThemeMode = 1))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "DAY", settingsThemeMode = 2))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightCamelExtra = "on"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightCamelExtra = 0, settingsThemeMode = 2))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 2))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 0))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", settingsThemeMode = 1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", settingsThemeMode = 2))
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal(
                "xy.android.action.update_theme",
                isNightSnakeExtra = Double.NaN,
                isNightCamelExtra = "night".repeat(10),
                themeIntExtra = -1,
                settingsThemeMode = 1
            )
        )
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme"))

        // Direct Settings ContentObserver parsers (+1 offset for Lamplet_state)
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseHeadlampSetting(2))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseHeadlampSetting(0))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseHeadlampSetting(-1))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseHeadlampSetting(null))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseLampletStateSetting(1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseLampletStateSetting(2))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseLampletStateSetting(3))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(0))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(-1))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(null))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseThemeModeSetting(1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseThemeModeSetting(2))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(0))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(-99))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(null))
    }

    @Test
    fun russianGreetingAndSlavicPluralizationOracleCoverFullRangeAndSanitization() {
        // 1. Exhaustive 24h × 2 day/night greeting check (neutral & custom vehicle names)
        for (hour in 0..23) {
            for (isNight in listOf(false, true)) {
                val expectedPrefix = when {
                    hour in 5..11 -> "Доброе утро"
                    hour in 17..22 || (hour == 16 && isNight) -> "Добрый вечер"
                    hour in 12..16 -> "Добрый день"
                    else -> "Ночной режим"
                }
                val neutralSuffix = if (expectedPrefix == "Ночной режим") "Будьте внимательны" else "Хорошей дороги"
                assertEquals("$expectedPrefix • $neutralSuffix", resolveRussianGreeting(hour, isNight, ""))
                assertEquals("$expectedPrefix • Lacetti", resolveRussianGreeting(hour, isNight, "Lacetti"))
            }
        }

        // Control chars, whitespace collapse, and exact 24-char truncation
        assertEquals(
            "Доброе утро • Toyota Camry",
            resolveRussianGreeting(9, false, "  Toyota\n\tCamry\u0007  ")
        )
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(0, true, "\u0000\u0001\r\n\t"))
        val exact24 = "123456789012345678901234"
        assertEquals("Добрый день • $exact24", resolveRussianGreeting(13, false, exact24))
        assertEquals("Добрый день • 12345678901234567890123", resolveRussianGreeting(13, false, "12345678901234567890123 X"))
        assertEquals(LauncherPrefs.MAX_VEHICLE_NAME_LEN, LauncherPrefs.sanitizeVehicleName("A".repeat(40)).length)

        // 2. Independent Slavic East-Russian pluralization oracle across 0..250
        for (n in 0..250) {
            val lastTwo = n % 100
            val lastOne = n % 10
            val expectedNoun = if (lastTwo in 11..14) {
                "программ"
            } else when (lastOne) {
                1 -> "программа"
                2, 3, 4 -> "программы"
                else -> "программ"
            }
            assertEquals("Pluralization mismatch for n=$n", "$n $expectedNoun", formatRussianAppsCount(n))
        }
    }

    @Test
    fun solarCalculatorAndResolveAdversarialNonFiniteAndExtremeDayOfYearPropertyTest() {
        val nonFinite = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        for (bad in nonFinite) {
            assertTrue(
                "Non-finite lat=$bad must yield NaN",
                NoaaSolarCalculator.solarZenithDegrees(bad, KEM_LON, 172, 6.0).isNaN()
            )
            assertTrue(
                "Non-finite lon=$bad must yield NaN",
                NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, bad, 172, 6.0).isNaN()
            )
            assertTrue(
                "Non-finite utcHours=$bad must yield NaN",
                NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 172, bad).isNaN()
            )
            assertFalse(NoaaSolarCalculator.isAstronomicalNight(KEM_LAT, KEM_LON, 172, bad))

            // DayNightController.resolve falls through to CLOCK on non-finite utcHours
            val clockDay = DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, 172, bad, 12)
            val clockNight = DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, 172, bad, 22)
            assertEquals(DayNightDecision(false, ThemeSource.CLOCK), clockDay)
            assertEquals(DayNightDecision(true, ThemeSource.CLOCK), clockNight)
        }

        // Huge finite values and extreme dayOfYear must never overflow to NaN/Infinity in solarZenithDegrees
        val extremeFinite = listOf(-Double.MAX_VALUE, -1e308, 1e308, Double.MAX_VALUE)
        val extremeDays = listOf(Int.MIN_VALUE, -1, 0, 1, 366, 367, Int.MAX_VALUE)
        for (doy in extremeDays) {
            for (huge in extremeFinite) {
                val zUtc = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, doy, huge)
                assertTrue("Zenith must be finite in [0,180] for doy=$doy utc=$huge, got $zUtc", zUtc.isFinite() && zUtc in 0.0..180.0)
                val zLon = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, huge, doy, 6.0)
                assertTrue("Zenith must be finite in [0,180] for doy=$doy lon=$huge, got $zLon", zLon.isFinite() && zLon in 0.0..180.0)
            }
        }

        // Preserve latitude clamp (120 -> 90.0, -120 -> -90.0 per MATH-007) and negative utcHours wrap
        assertEquals(
            NoaaSolarCalculator.solarZenithDegrees(90.0, KEM_LON, 172, 6.0),
            NoaaSolarCalculator.solarZenithDegrees(120.0, KEM_LON, 172, 6.0),
            1e-9
        )
        assertEquals(
            NoaaSolarCalculator.solarZenithDegrees(-90.0, KEM_LON, 172, 6.0),
            NoaaSolarCalculator.solarZenithDegrees(-120.0, KEM_LON, 172, 6.0),
            1e-9
        )
        assertEquals(
            NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 79, 18.25),
            NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 80, -5.75),
            1e-6
        )

        // Out-of-range utcDayOfYear in DayNightController.resolve falls through to CLOCK; 1 and 366 stay SOLAR
        for (badDoy in listOf(Int.MIN_VALUE, -1, 0, 367, Int.MAX_VALUE)) {
            assertEquals(
                "doy=$badDoy must fall through to CLOCK day",
                DayNightDecision(false, ThemeSource.CLOCK),
                DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, badDoy, 6.25, 13)
            )
            assertEquals(
                "doy=$badDoy must fall through to CLOCK night",
                DayNightDecision(true, ThemeSource.CLOCK),
                DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, badDoy, 6.25, 22)
            )
        }
        assertEquals(ThemeSource.SOLAR, DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, 1, 6.25, 22).source)
        assertEquals(ThemeSource.SOLAR, DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, 366, 6.25, 22).source)
        // Out-of-range finite utcHours fall back to CLOCK (MATH-007: valid range 0.0..24.0)
        assertEquals(ThemeSource.CLOCK, DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, 172, 1e308, 22).source)
        assertEquals(ThemeSource.CLOCK, DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, 172, -1e308, 22).source)
    }

    @Test
    fun canSignalParserAdversarialNumericOverflowFractionalAndThemeExtraPropertyTest() {
        // Long 32-bit wrap multiples and out-of-Int range values must NEVER truncate to 0 or 1
        val overflowLongs = listOf(
            1L shl 32,
            (1L shl 32) + 1L,
            -(1L shl 32),
            Int.MAX_VALUE.toLong() + 1L,
            Int.MIN_VALUE.toLong() - 1L,
            Long.MAX_VALUE,
            Long.MIN_VALUE
        )
        for (raw in overflowLongs) {
            assertEquals("canbus.light must ignore Long overflow $raw", CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = raw))
            assertEquals("lamplet must ignore Long overflow $raw", CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = raw))
            assertEquals(
                "update_theme must ignore Long overflow $raw and fall back to settingsThemeMode",
                CanLightEvent.SetNight(true),
                DayNightController.parseCanLightSignal(
                    "xy.android.action.update_theme",
                    isNightSnakeExtra = raw,
                    isNightCamelExtra = raw,
                    themeIntExtra = raw,
                    settingsThemeMode = 2
                )
            )
            assertEquals(
                CanLightEvent.ReleaseOverride,
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = raw, themeIntExtra = raw)
            )
        }

        // Valid in-range Byte, Short, Long, and whole-valued Double/Float still parse cleanly
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 0.toByte()))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 1.toByte()))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 2.toShort()))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Int.MAX_VALUE.toLong()))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 1.0f))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 1.0))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 2L))

        // Fractional and out-of-Int floating-point extras must NEVER silently truncate to 0 or Int.MAX_VALUE
        val badFloats: List<Number> = listOf(
            -0.5, 0.5, 1.9, -0.5f, 0.5f, 1.9f, 2.0001,
            1e300, -1e300, 2147483648.0, -2147483649.0,
            Double.MAX_VALUE, -Double.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE
        )
        for (raw in badFloats) {
            assertEquals("canbus.light must ignore $raw", CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = raw))
            assertEquals(
                "update_theme isNightSnakeExtra must ignore $raw",
                CanLightEvent.SetNight(false),
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = raw, settingsThemeMode = 1)
            )
            assertEquals(
                "update_theme themeIntExtra must ignore $raw",
                CanLightEvent.SetNight(true),
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = raw, settingsThemeMode = 2)
            )
        }

        // themeIntExtra must reject booleans & on/off strings (prevents true -> 1 = Day inversion!) while honoring day/night/ints
        for (rejected in listOf<Any>(true, false, "on", "ON", "true", "off", "OFF", "false")) {
            assertEquals(
                "themeIntExtra=$rejected must not invert or override settingsThemeMode=2",
                CanLightEvent.SetNight(true),
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = rejected, settingsThemeMode = 2)
            )
            assertEquals(
                "themeIntExtra=$rejected without settings must release override",
                CanLightEvent.ReleaseOverride,
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = rejected)
            )
        }
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "day", settingsThemeMode = 2))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = " DAY ", settingsThemeMode = 2))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "night", settingsThemeMode = 1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = " NIGHT ", settingsThemeMode = 1))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "0", settingsThemeMode = 2))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "1", settingsThemeMode = 2))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "2", settingsThemeMode = 1))
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = " ".repeat(28) + "night", settingsThemeMode = 1)
        )
    }
}
