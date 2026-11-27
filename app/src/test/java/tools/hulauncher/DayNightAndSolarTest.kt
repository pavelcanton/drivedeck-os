package tools.hulauncher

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

class DayNightAndSolarTest {
    private val kemLat = 55.354968
    private val kemLon = 86.087314

    @Test
    fun noaaSolarDistinguishesSiberiaSummerAndWinterDayNight() {
        // Summer solstice in Kemerovo: 06:00 UTC = 13:00 local (bright midday)
        val summerNoonZenith = NoaaSolarCalculator.solarZenithDegrees(kemLat, kemLon, 172, 6.0)
        assertTrue("Expected low zenith at summer noon, got $summerNoonZenith", summerNoonZenith < 40.0)
        assertFalse(NoaaSolarCalculator.isAstronomicalNight(kemLat, kemLon, 172, 6.0))

        // Summer solstice in Kemerovo: 18:00 UTC = 01:00 local (night)
        assertTrue(NoaaSolarCalculator.isAstronomicalNight(kemLat, kemLon, 172, 18.0))

        // Winter solstice in Kemerovo: 06:00 UTC = 13:00 local (day, low winter sun ~79°)
        assertFalse(NoaaSolarCalculator.isAstronomicalNight(kemLat, kemLon, 355, 6.0))

        // Winter solstice in Kemerovo: 11:00 UTC = 18:00 local (already dark night in Siberia)
        assertTrue(NoaaSolarCalculator.isAstronomicalNight(kemLat, kemLon, 355, 11.0))
    }

    @Test
    fun fourTierArbiterRespectsPriorityOrder() {
        // 1. Manual override wins over CAN and Solar
        val manualDay = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.DAY,
            canHeadlightsOn = true,
            latDeg = kemLat,
            lonDeg = kemLon,
            utcDayOfYear = 355,
            utcHours = 18.0,
            localHourOfDay = 1
        )
        assertFalse(manualDay.isNight)
        assertEquals(ThemeSource.MANUAL, manualDay.source)

        // 2. CAN headlights ON beats Solar and Clock in AUTO mode (forces night)
        val canNight = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = true,
            latDeg = kemLat,
            lonDeg = kemLon,
            utcDayOfYear = 172,
            utcHours = 6.0,
            localHourOfDay = 13
        )
        assertTrue(canNight.isNight)
        assertEquals(ThemeSource.CAN_BUS, canNight.source)

        // 2b. CAN headlights OFF does NOT force Day — falls through to Solar
        val canOffSolarDay = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = false,
            latDeg = kemLat,
            lonDeg = kemLon,
            utcDayOfYear = 172,
            utcHours = 6.0,
            localHourOfDay = 13
        )
        assertFalse(canOffSolarDay.isNight)
        assertEquals(ThemeSource.SOLAR, canOffSolarDay.source)

        // 3. Solar wins when CAN is absent and coordinates exist
        val solarDay = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = null,
            latDeg = kemLat,
            lonDeg = kemLon,
            utcDayOfYear = 172,
            utcHours = 6.0,
            localHourOfDay = 23 // deliberate mismatch to verify solar took precedence
        )
        assertFalse(solarDay.isNight)
        assertEquals(ThemeSource.SOLAR, solarDay.source)

        // 4. Clock fallback when both CAN and GPS coordinates are absent
        val clockNight = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = null,
            latDeg = null,
            lonDeg = null,
            utcDayOfYear = 172,
            utcHours = 6.0,
            localHourOfDay = 21
        )
        assertTrue(clockNight.isNight)
        assertEquals(ThemeSource.CLOCK, clockNight.source)
    }

    @Test
    fun parsesCanBusHeadlightAndThemeBroadcastsCleanly() {
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 1)
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = 0)
        )
        assertEquals(
            CanLightEvent.Ignore,
            DayNightController.parseCanLightSignal("xy.auto.canbus.light")
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 1)
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = false)
        )
        // Aligned with XYAuto Settings.Secure "theme_mode" polarity (verified from GalaRadio/BTSuite DEX):
        // 0 = ReleaseOverride, 1 = Day, 2 = Night
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 1)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 2)
        )
        assertEquals(
            CanLightEvent.ReleaseOverride,
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 0)
        )
        assertEquals(
            CanLightEvent.ReleaseOverride,
            DayNightController.parseCanLightSignal("xy.android.action.update_theme")
        )
    }

    @Test
    fun parsesLampletState2ThemeModeHeadlampActionsAndPolymorphicExtras() {
        // lamplet_state = 2 (low/high beam) and 1 (parking lights) -> Night; 0 -> Day
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 2)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = "2")
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 0)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = true)
        )
        // Missing lamplet_state extra falls back to Settings.System "Headlamp" != 0
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", settingsHeadlamp = 2)
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", settingsHeadlamp = 0)
        )
        assertEquals(
            CanLightEvent.Ignore,
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", settingsHeadlamp = null)
        )

        // xy.auto.canbus.light polymorphic Boolean/Number/String extras and > 0 values
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 2)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = "1")
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = false)
        )
        assertEquals(
            CanLightEvent.Ignore,
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Any())
        )

        // Explicit headlamp on/off actions
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.android.headlamp.on")
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.android.headlamp.off")
        )

        // xy.android.action.update_theme without extras reads Settings.Secure "theme_mode" (1=Day, !=1=Night)
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", settingsThemeMode = 1)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", settingsThemeMode = 2)
        )
        // Explicit polymorphic extras take priority over Settings.Secure "theme_mode"
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal(
                "xy.android.action.update_theme",
                isNightSnakeExtra = "true",
                settingsThemeMode = 1
            )
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal(
                "xy.android.action.update_theme",
                isNightCamelExtra = 0,
                settingsThemeMode = 2
            )
        )

        // Direct ContentObserver settings parsers
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseHeadlampSetting(2))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseHeadlampSetting(0))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseHeadlampSetting(null))
        // Settings.System "Lamplet_state" +1 offset: 1=Day, 2=Night; <=0/null -> Ignore
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseLampletStateSetting(1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseLampletStateSetting(2))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseLampletStateSetting(3))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(0))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(-1))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(null))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseThemeModeSetting(1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseThemeModeSetting(2))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(0))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(null))

        // Verify Headlamp=0 (canHeadlightsOn=false) NEVER locks out astronomical night during Siberian evening
        val canOffSolarNight = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = false,
            latDeg = kemLat,
            lonDeg = kemLon,
            utcDayOfYear = 355,
            utcHours = 11.0, // 18:00 local Kemerovo winter (dark)
            localHourOfDay = 18
        )
        assertTrue("canHeadlightsOn=false must allow Solar Night transition", canOffSolarNight.isNight)
        assertEquals(ThemeSource.SOLAR, canOffSolarNight.source)
    }

    @Test
    fun russianGreetingSyncsWithEveningAndWinterSolarNight() {
        // Neutral DriveDeck OS default (blank vehicleName)
        assertEquals("Доброе утро • Хорошей дороги", resolveRussianGreeting(hour = 8, isNight = true))
        assertEquals("Доброе утро • Хорошей дороги", resolveRussianGreeting(hour = 11, isNight = false))
        assertEquals("Добрый день • Хорошей дороги", resolveRussianGreeting(hour = 14, isNight = false))
        assertEquals("Добрый день • Хорошей дороги", resolveRussianGreeting(hour = 16, isNight = false))
        assertEquals("Добрый вечер • Хорошей дороги", resolveRussianGreeting(hour = 16, isNight = true))
        assertEquals("Добрый вечер • Хорошей дороги", resolveRussianGreeting(hour = 17, isNight = false))
        assertEquals("Добрый вечер • Хорошей дороги", resolveRussianGreeting(hour = 17, isNight = true))
        assertEquals("Добрый вечер • Хорошей дороги", resolveRussianGreeting(hour = 22, isNight = true))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(hour = 23, isNight = true))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(hour = 3, isNight = true))
        assertEquals("Доброе утро • Хорошей дороги", resolveRussianGreeting(hour = 9, isNight = false, vehicleName = "  \n\t  "))

        // Custom user-configured vehicle names
        assertEquals("Доброе утро • Lacetti", resolveRussianGreeting(hour = 8, isNight = true, vehicleName = "Lacetti"))
        assertEquals("Добрый день • Lacetti", resolveRussianGreeting(hour = 14, isNight = false, vehicleName = "Lacetti"))
        assertEquals("Добрый вечер • Lacetti", resolveRussianGreeting(hour = 16, isNight = true, vehicleName = "Lacetti"))
        assertEquals("Добрый вечер • Camry", resolveRussianGreeting(hour = 19, isNight = true, vehicleName = "Camry"))
        assertEquals("Ночной режим • Camry", resolveRussianGreeting(hour = 23, isNight = true, vehicleName = "Camry"))

        // Sanitization of control chars, collapsed whitespace, and 24-char truncation
        assertEquals(
            "Доброе утро • Toyota Camry",
            resolveRussianGreeting(hour = 9, isNight = false, vehicleName = "  Toyota\n\tCamry\u0007  ")
        )
        val overlong = "A".repeat(40)
        assertEquals(LauncherPrefs.MAX_VEHICLE_NAME_LEN, LauncherPrefs.sanitizeVehicleName(overlong).length)
        assertEquals(
            "Добрый вечер • ${"A".repeat(LauncherPrefs.MAX_VEHICLE_NAME_LEN)}",
            resolveRussianGreeting(hour = 18, isNight = true, vehicleName = overlong)
        )
    }

    @Test
    fun resolveRussianGreetingExhaustive24HoursDayNightAndVehicleNames() {
        for (hour in 0..23) {
            for (isNight in listOf(false, true)) {
                val expectedPrefix = when {
                    hour in 5..11 -> "Доброе утро"
                    hour in 17..22 || (hour == 16 && isNight) -> "Добрый вечер"
                    hour in 12..16 -> "Добрый день"
                    else -> "Ночной режим"
                }
                val expectedNeutralSuffix = if (expectedPrefix == "Ночной режим") "Будьте внимательны" else "Хорошей дороги"
                assertEquals(
                    "$expectedPrefix • $expectedNeutralSuffix",
                    resolveRussianGreeting(hour = hour, isNight = isNight, vehicleName = "")
                )
                assertEquals(
                    "$expectedPrefix • Lacetti",
                    resolveRussianGreeting(hour = hour, isNight = isNight, vehicleName = "Lacetti")
                )
            }
        }
    }

    @Test
    fun resolveRussianGreetingSanitizesControlCharsAnd24CharVehicleName() {
        val exact24 = "123456789012345678901234"
        assertEquals("Добрый день • $exact24", resolveRussianGreeting(13, false, exact24))
        assertEquals("Добрый день • 12345678901234567890123", resolveRussianGreeting(13, false, "12345678901234567890123 X"))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(0, true, "\u0000\u0001\r\n\t"))
    }

    @Test
    fun formatRussianAppsCountPluralizationCoversAllRussianCases() {
        assertEquals("0 программ", formatRussianAppsCount(0))
        assertEquals("1 программа", formatRussianAppsCount(1))
        assertEquals("2 программы", formatRussianAppsCount(2))
        assertEquals("4 программы", formatRussianAppsCount(4))
        assertEquals("5 программ", formatRussianAppsCount(5))
        assertEquals("11 программ", formatRussianAppsCount(11))
        assertEquals("12 программ", formatRussianAppsCount(12))
        assertEquals("14 программ", formatRussianAppsCount(14))
        assertEquals("21 программа", formatRussianAppsCount(21))
        assertEquals("22 программы", formatRussianAppsCount(22))
        assertEquals("25 программ", formatRussianAppsCount(25))
        assertEquals("101 программа", formatRussianAppsCount(101))
        assertEquals("111 программ", formatRussianAppsCount(111))
        assertEquals("114 программ", formatRussianAppsCount(114))
    }

    @Test
    fun dayNightControllerManualNightOverrideBeatsCanSolarAndClock() {
        val manualNight = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.NIGHT,
            canHeadlightsOn = false,
            latDeg = kemLat,
            lonDeg = kemLon,
            utcDayOfYear = 172,
            utcHours = 6.0,
            localHourOfDay = 13
        )
        assertTrue(manualNight.isNight)
        assertEquals(ThemeSource.MANUAL, manualNight.source)
    }

    @Test
    fun dayNightControllerInvalidAndNullIslandCoordsFallBackToClock() {
        val invalidCoords = listOf(
            0.0 to 0.0,
            Double.NaN to kemLon,
            kemLat to Double.NaN,
            90.1 to 0.0,
            -90.1 to 0.0,
            0.0 to 180.1,
            0.0 to -180.1,
            null to kemLon,
            kemLat to null
        )
        for ((lat, lon) in invalidCoords) {
            val res = DayNightController.resolve(
                overrideMode = ThemeOverrideMode.AUTO,
                canHeadlightsOn = null,
                latDeg = lat,
                lonDeg = lon,
                utcDayOfYear = 172,
                utcHours = 6.0,
                localHourOfDay = 12
            )
            assertEquals("Coords ($lat, $lon) must fall back to CLOCK", ThemeSource.CLOCK, res.source)
            assertFalse(res.isNight)
        }
    }

    @Test
    fun dayNightControllerClockFallbackExactHourBoundaries() {
        val expectedNightByHour = mapOf(
            0 to true,
            6 to true,
            7 to false,
            12 to false,
            18 to false,
            19 to true,
            23 to true
        )
        for ((hour, expectedNight) in expectedNightByHour) {
            val res = DayNightController.resolve(
                overrideMode = ThemeOverrideMode.AUTO,
                canHeadlightsOn = null,
                latDeg = null,
                lonDeg = null,
                utcDayOfYear = 172,
                utcHours = 6.0,
                localHourOfDay = hour
            )
            assertEquals(ThemeSource.CLOCK, res.source)
            assertEquals("Hour $hour night mismatch", expectedNight, res.isNight)
        }
    }

    @Test
    fun noaaSolarCalculatorPolarMidnightSunAndPolarNight() {
        val latArctic = 78.0
        val lonArctic = 15.0
        for (utc in listOf(0.0, 6.0, 12.0, 18.0, 23.0)) {
            assertFalse(
                "Arctic summer solstice must have midnight sun at utc=$utc",
                NoaaSolarCalculator.isAstronomicalNight(latArctic, lonArctic, 172, utc)
            )
            assertTrue(
                "Arctic winter solstice must have polar night at utc=$utc",
                NoaaSolarCalculator.isAstronomicalNight(latArctic, lonArctic, 355, utc)
            )
        }
    }

    @Test
    fun noaaSolarCalculatorSouthernHemisphereAndWesternLongitudeWrap() {
        // Sydney summer (Dec, day 355): 02:00 UTC = 12:00 local -> bright high sun
        val sydneySummerNoon = NoaaSolarCalculator.solarZenithDegrees(-33.86, 151.21, 355, 2.0)
        assertTrue("Expected high southern summer sun, got $sydneySummerNoon", sydneySummerNoon < 25.0)
        assertFalse(NoaaSolarCalculator.isAstronomicalNight(-33.86, 151.21, 355, 2.0))
        // Sydney winter midnight (June, day 172): 14:00 UTC = 00:00 local -> dark night
        assertTrue(NoaaSolarCalculator.isAstronomicalNight(-33.86, 151.21, 172, 14.0))

        // San Francisco (West lon = -122.42) triggers negative trueSolarTimeMinutes wrap at 00:00 UTC (16:00 local)
        assertFalse(
            "SF 00:00 UTC (16:00 PDT) in June must be daytime after negative TST wrap",
            NoaaSolarCalculator.isAstronomicalNight(37.77, -122.42, 172, 0.0)
        )
        assertTrue(
            "SF 08:00 UTC (00:00 PST) in June must be nighttime",
            NoaaSolarCalculator.isAstronomicalNight(37.77, -122.42, 172, 8.0)
        )
    }

    @Test
    fun noaaSolarCalculatorDayOfYearBoundsAndSunsetZenithConstant() {
        assertEquals(90.833, NoaaSolarCalculator.SUNSET_ZENITH_DEG, 0.0001)
        val zDay1 = NoaaSolarCalculator.solarZenithDegrees(kemLat, kemLon, 1, 6.0)
        val zDay366 = NoaaSolarCalculator.solarZenithDegrees(kemLat, kemLon, 366, 6.0)
        assertTrue(zDay1.isFinite() && zDay1 in 0.0..180.0)
        assertTrue(zDay366.isFinite() && zDay366 in 0.0..180.0)
        assertEquals(zDay1 > NoaaSolarCalculator.SUNSET_ZENITH_DEG, NoaaSolarCalculator.isAstronomicalNight(kemLat, kemLon, 1, 6.0))
    }

    @Test
    fun parseCanLightSignalUnknownActionAndPolymorphicStringNumberExtras() {
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("com.example.unknown"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "on"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "OFF"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = "true"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = "false"))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Double.NaN))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Double.POSITIVE_INFINITY))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "1".repeat(33)))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = -1))
    }

    @Test
    fun parseCanLightSignalUpdateThemePolymorphicBooleansAndNegativeFallthrough() {
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "night"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "DAY"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightCamelExtra = "on"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightCamelExtra = "off"))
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
        assertEquals(
            CanLightEvent.ReleaseOverride,
            DayNightController.parseCanLightSignal(
                "xy.android.action.update_theme",
                isNightSnakeExtra = -1,
                isNightCamelExtra = Any(),
                themeIntExtra = -1,
                settingsThemeMode = null
            )
        )
    }

    @Test
    fun parseHeadlampAndThemeModeSettingsHandleNegativeSentinels() {
        assertEquals(CanLightEvent.Ignore, DayNightController.parseHeadlampSetting(-1))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseHeadlampSetting(-100))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(-1))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(-99))
    }
}
