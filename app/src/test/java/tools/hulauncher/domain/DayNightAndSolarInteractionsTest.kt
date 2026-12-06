package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DayNightAndSolarInteractionsTest {

    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
        private const val MSK_LAT = 55.7558
        private const val MSK_LON = 37.6173
        private const val MURMANSK_LAT = 68.9707
        private const val MURMANSK_LON = 33.0750
        private const val SYDNEY_LAT = -33.8688
        private const val SYDNEY_LON = 151.2093
    }

    // -------------------------------------------------------------------------
    // Group 1: NoaaSolarCalculator (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun noaaSolarCalculator_noonAndMidnightAtKemerovoAndMoscow() {
        // Kemerovo solar noon ~06:15 UTC, solar midnight ~18:15 UTC on vernal equinox (day 80)
        val kemNoonZenith = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, dayOfYear = 80, utcHours = 6.25)
        val kemNightZenith = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, dayOfYear = 80, utcHours = 18.25)
        assertTrue("Kemerovo equinox noon zenith should be ~55 deg, got $kemNoonZenith", kemNoonZenith in 50.0..60.0)
        assertTrue("Kemerovo equinox midnight zenith should be ~125 deg, got $kemNightZenith", kemNightZenith in 120.0..130.0)
        assertFalse(NoaaSolarCalculator.isAstronomicalNight(KEM_LAT, KEM_LON, dayOfYear = 80, utcHours = 6.25))
        assertTrue(NoaaSolarCalculator.isAstronomicalNight(KEM_LAT, KEM_LON, dayOfYear = 80, utcHours = 18.25))

        // Moscow solar noon ~09:30 UTC, solar midnight ~21:30 UTC
        assertFalse(NoaaSolarCalculator.isAstronomicalNight(MSK_LAT, MSK_LON, dayOfYear = 172, utcHours = 9.5))
        assertTrue(NoaaSolarCalculator.isAstronomicalNight(MSK_LAT, MSK_LON, dayOfYear = 355, utcHours = 21.5))
    }

    @Test
    fun noaaSolarCalculator_exact90Point833SunsetBoundaryAndLeapDay366() {
        // Bisect Kemerovo sunset on vernal equinox (between 06:25 UTC noon and 18:25 UTC midnight)
        var lo = 6.25
        var hi = 18.25
        repeat(40) {
            val mid = (lo + hi) / 2.0
            if (NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 80, mid) > NoaaSolarCalculator.SUNSET_ZENITH_DEG) {
                hi = mid
            } else {
                lo = mid
            }
        }
        val sunsetUtc = (lo + hi) / 2.0
        assertEquals(NoaaSolarCalculator.SUNSET_ZENITH_DEG, NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 80, sunsetUtc), 1e-3)
        assertFalse(NoaaSolarCalculator.isAstronomicalNight(KEM_LAT, KEM_LON, 80, sunsetUtc - 0.01))
        assertTrue(NoaaSolarCalculator.isAstronomicalNight(KEM_LAT, KEM_LON, 80, sunsetUtc + 0.01))

        // Leap day 366 and day 1 must produce valid finite zeniths in [0, 180]
        val leapNoon = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, dayOfYear = 366, utcHours = 6.25)
        val jan1Noon = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, dayOfYear = 1, utcHours = 6.25)
        assertTrue(leapNoon in 0.0..180.0 && leapNoon.isFinite())
        assertTrue(jan1Noon in 0.0..180.0 && jan1Noon.isFinite())
        assertEquals(jan1Noon, leapNoon, 0.5)
    }

    @Test
    fun noaaSolarCalculator_polarDayNightExtremeLatClampAndNegativeUtcWrap() {
        // Murmansk (68.97°N): midnight sun on summer solstice (day 172), polar night on winter solstice (day 355)
        for (h in 0 until 24) {
            assertFalse(
                "Murmansk summer solstice hour $h must be polar day",
                NoaaSolarCalculator.isAstronomicalNight(MURMANSK_LAT, MURMANSK_LON, dayOfYear = 172, utcHours = h.toDouble())
            )
            assertTrue(
                "Murmansk winter solstice hour $h must be polar night",
                NoaaSolarCalculator.isAstronomicalNight(MURMANSK_LAT, MURMANSK_LON, dayOfYear = 355, utcHours = h.toDouble())
            )
        }

        // Latitude beyond ±90 clamped to ±90.0 (MATH-007); negative and >24h UTC hours wrap cleanly
        val clampedNorth = NoaaSolarCalculator.solarZenithDegrees(120.0, 0.0, 172, 12.0)
        val exactClampNorth = NoaaSolarCalculator.solarZenithDegrees(90.0, 0.0, 172, 12.0)
        assertEquals(exactClampNorth, clampedNorth, 1e-9)

        val negUtc = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 80, -5.75)
        val wrappedUtc = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, 79, 18.25)
        assertTrue(negUtc.isFinite() && negUtc in 0.0..180.0)
        assertEquals(wrappedUtc, negUtc, 1e-6)
    }

    @Test
    fun noaaSolarCalculator_24HourSweepSeasonalDaylightOrdering() {
        fun daylightMinutes(lat: Double, lon: Double, doy: Int): Int {
            var count = 0
            for (step in 0 until 144) { // 10-minute increments
                if (!NoaaSolarCalculator.isAstronomicalNight(lat, lon, doy, step / 6.0)) {
                    count += 10
                }
            }
            return count
        }

        val summer = daylightMinutes(KEM_LAT, KEM_LON, 172)
        val equinox = daylightMinutes(KEM_LAT, KEM_LON, 80)
        val winter = daylightMinutes(KEM_LAT, KEM_LON, 355)
        assertTrue("Summer ($summer) > Equinox ($equinox) > Winter ($winter)", summer > equinox && equinox > winter)
        assertTrue("Kemerovo summer day should exceed 16h", summer >= 16 * 60)
        assertTrue("Kemerovo winter day should be under 8h", winter <= 8 * 60)
    }

    @Test
    fun noaaSolarCalculator_southernHemisphereSeasonalInversionAndDeterminism() {
        var sydneyJuneDay = 0
        var sydneyDecDay = 0
        for (h in 0 until 24) {
            if (!NoaaSolarCalculator.isAstronomicalNight(SYDNEY_LAT, SYDNEY_LON, 172, h.toDouble())) sydneyJuneDay++
            if (!NoaaSolarCalculator.isAstronomicalNight(SYDNEY_LAT, SYDNEY_LON, 355, h.toDouble())) sydneyDecDay++
        }
        assertTrue("Sydney December daylight ($sydneyDecDay) must exceed June ($sydneyJuneDay)", sydneyDecDay > sydneyJuneDay)

        val z1 = NoaaSolarCalculator.solarZenithDegrees(SYDNEY_LAT, SYDNEY_LON, 100, 3.75)
        val z2 = NoaaSolarCalculator.solarZenithDegrees(SYDNEY_LAT, SYDNEY_LON, 100, 3.75)
        assertEquals(z1, z2, 0.0)
    }

    // -------------------------------------------------------------------------
    // Group 2: DayNightController.resolve (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun dayNightResolve_autoSolarDayAndNightForKemerovo() {
        val day = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = null,
            latDeg = KEM_LAT,
            lonDeg = KEM_LON,
            utcDayOfYear = 172,
            utcHours = 6.25,
            localHourOfDay = 23 // clock says night, solar says day -> solar wins!
        )
        assertEquals(DayNightDecision(false, ThemeSource.SOLAR), day)

        val night = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = null,
            latDeg = KEM_LAT,
            lonDeg = KEM_LON,
            utcDayOfYear = 355,
            utcHours = 18.25,
            localHourOfDay = 12 // clock says day, solar says night -> solar wins!
        )
        assertEquals(DayNightDecision(true, ThemeSource.SOLAR), night)
    }

    @Test
    fun dayNightResolve_exactClockFallbackBoundaries6_7_18_19AndCanPrecedence() {
        // Without GPS or CAN headlights, clock fallback flips at exact hours 7 (day) and 19 (night)
        assertEquals(DayNightDecision(true, ThemeSource.CLOCK), DayNightController.resolve(ThemeOverrideMode.AUTO, null, null, null, 80, 12.0, 6))
        assertEquals(DayNightDecision(false, ThemeSource.CLOCK), DayNightController.resolve(ThemeOverrideMode.AUTO, null, null, null, 80, 12.0, 7))
        assertEquals(DayNightDecision(false, ThemeSource.CLOCK), DayNightController.resolve(ThemeOverrideMode.AUTO, null, null, null, 80, 12.0, 18))
        assertEquals(DayNightDecision(true, ThemeSource.CLOCK), DayNightController.resolve(ThemeOverrideMode.AUTO, null, null, null, 80, 12.0, 19))

        // CAN headlights ON overrides bright solar noon
        assertEquals(
            DayNightDecision(true, ThemeSource.CAN_BUS),
            DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlightsOn = true, latDeg = KEM_LAT, lonDeg = KEM_LON, utcDayOfYear = 172, utcHours = 6.25, localHourOfDay = 13)
        )
        // CAN headlights OFF (false) releases CAN tier so solar night still takes effect!
        assertEquals(
            DayNightDecision(true, ThemeSource.SOLAR),
            DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlightsOn = false, latDeg = KEM_LAT, lonDeg = KEM_LON, utcDayOfYear = 355, utcHours = 18.25, localHourOfDay = 13)
        )
    }

    @Test
    fun dayNightResolve_invalidGpsNullZeroZeroAndNonFiniteFallbackToClock() {
        val invalidCoords = listOf(
            null to KEM_LON,
            KEM_LAT to null,
            0.0 to 0.0,
            Double.NaN to KEM_LON,
            KEM_LAT to Double.POSITIVE_INFINITY,
            90.5 to KEM_LON,
            KEM_LAT to -181.0
        )
        for ((lat, lon) in invalidCoords) {
            val dayDecision = DayNightController.resolve(ThemeOverrideMode.AUTO, null, lat, lon, 355, 18.25, localHourOfDay = 12)
            assertEquals("Expected CLOCK fallback for ($lat,$lon)", DayNightDecision(false, ThemeSource.CLOCK), dayDecision)
            val nightDecision = DayNightController.resolve(ThemeOverrideMode.AUTO, null, lat, lon, 172, 6.25, localHourOfDay = 22)
            assertEquals("Expected CLOCK night fallback for ($lat,$lon)", DayNightDecision(true, ThemeSource.CLOCK), nightDecision)
        }
    }

    @Test
    fun dayNightResolve_fullTransitionSequenceManualCanOnOffAndSolarFallback() {
        // 1. Bright Kemerovo afternoon in AUTO -> SOLAR day
        val step1 = DayNightController.resolve(ThemeOverrideMode.AUTO, null, KEM_LAT, KEM_LON, 172, 6.25, 13)
        assertEquals(DayNightDecision(false, ThemeSource.SOLAR), step1)

        // 2. Driver enters tunnel, turns headlights ON -> CAN_BUS night
        val step2 = DayNightController.resolve(ThemeOverrideMode.AUTO, true, KEM_LAT, KEM_LON, 172, 6.25, 13)
        assertEquals(DayNightDecision(true, ThemeSource.CAN_BUS), step2)

        // 3. Driver forces manual DAY despite headlights ON -> MANUAL day
        val step3 = DayNightController.resolve(ThemeOverrideMode.DAY, true, KEM_LAT, KEM_LON, 172, 6.25, 13)
        assertEquals(DayNightDecision(false, ThemeSource.MANUAL), step3)

        // 4. Driver switches to manual NIGHT -> MANUAL night
        val step4 = DayNightController.resolve(ThemeOverrideMode.NIGHT, false, KEM_LAT, KEM_LON, 172, 6.25, 13)
        assertEquals(DayNightDecision(true, ThemeSource.MANUAL), step4)

        // 5. Back to AUTO with headlights OFF at midnight -> SOLAR night
        val step5 = DayNightController.resolve(ThemeOverrideMode.AUTO, false, KEM_LAT, KEM_LON, 355, 18.25, 1)
        assertEquals(DayNightDecision(true, ThemeSource.SOLAR), step5)
    }

    @Test
    fun dayNightResolve_identicalTickIdempotencyAndOverrideIndependence() {
        val first = DayNightController.resolve(ThemeOverrideMode.AUTO, true, KEM_LAT, KEM_LON, 172, 6.25, 13)
        repeat(10) {
            assertEquals(first, DayNightController.resolve(ThemeOverrideMode.AUTO, true, KEM_LAT, KEM_LON, 172, 6.25, 13))
        }
        // Manual overrides never depend on GPS, CAN, or clock
        for (can in listOf(null, false, true)) {
            for (hour in listOf(0, 12, 23)) {
                assertEquals(
                    DayNightDecision(false, ThemeSource.MANUAL),
                    DayNightController.resolve(ThemeOverrideMode.DAY, can, null, null, 1, 0.0, hour)
                )
                assertEquals(
                    DayNightDecision(true, ThemeSource.MANUAL),
                    DayNightController.resolve(ThemeOverrideMode.NIGHT, can, null, null, 1, 0.0, hour)
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 3: DayNightController.parseCanLightSignal (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun parseCanLightSignal_allFiveOemActionsAndPolymorphicExtraTypes() {
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 1))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = false))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", stateExtra = "on"))

        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = "1"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = null, settingsHeadlamp = 0))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = null, settingsHeadlamp = 1))

        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.headlamp.on"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.headlamp.off"))

        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "night"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightCamelExtra = "day"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 2))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", settingsThemeMode = 1))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme"))
    }

    @Test
    fun parseCanLightSignal_boundaryValuesZeroOneNegativeAndMaxExtraLen32Vs33() {
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 0))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 2))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = -1))

        // themeIntExtra = 0 releases override; -1 falls through to settingsThemeMode / ReleaseOverride
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 0))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = 2))

        // Exact MAX_SIGNAL_EXTRA_LEN = 32 boundary
        val exact32 = " ".repeat(28) + "true"
        val over33 = " ".repeat(29) + "true"
        assertEquals(32, exact32.length)
        assertEquals(33, over33.length)
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = exact32))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = over33))
    }

    @Test
    fun parseCanLightSignal_unknownActionHostileTypesNanBlankAndOversizedIgnored() {
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal(""))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("com.evil.spoof.light", lightExtra = 1))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Double.NaN))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = Double.POSITIVE_INFINITY))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = "   "))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = listOf(1)))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = "garbage", settingsHeadlamp = -5))
        // update_theme with hostile/negative extras and no settings falls back cleanly to ReleaseOverride
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = Double.NaN, isNightCamelExtra = -1, themeIntExtra = -2))
    }

    @Test
    fun parseCanLightSignal_headlightStreamWithCanDayReleaseAndThemeFallback() {
        val stream = listOf(
            DayNightController.parseCanLightSignal("xy.android.headlamp.on"),
            DayNightController.parseCanLightSignal("xy.android.headlamp.off"),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme"),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 1),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "0", isNightCamelExtra = "1")
        )
        assertEquals(
            listOf(
                CanLightEvent.SetNight(true),
                CanLightEvent.SetNight(false),
                CanLightEvent.ReleaseOverride,
                CanLightEvent.SetNight(true),
                CanLightEvent.SetNight(false) // snake_case has higher priority than camelCase
            ),
            stream
        )
    }

    @Test
    fun parseCanLightSignal_caseWhitespaceNormalizationAndDeterminism() {
        val variants = listOf("  TRUE ", "On", "  ON\t", "1", 1, 1.0, true)
        for (raw in variants) {
            assertEquals(
                "Variant $raw failed on canbus.light",
                CanLightEvent.SetNight(true),
                DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = raw)
            )
            assertEquals(
                "Variant $raw failed on update_theme",
                CanLightEvent.SetNight(true),
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = raw)
            )
        }
        val falseVariants = listOf(" false ", "OFF", "0", 0, 0.0, false)
        for (raw in falseVariants) {
            assertEquals(
                CanLightEvent.SetNight(false),
                DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = raw)
            )
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: parseHeadlampSetting / parseLampletStateSetting / parseThemeModeSetting (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun settingsParsers_nominalValidCodesMatchYt5760bRomContract() {
        // Headlamp: 0=Day, 1=Night
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseHeadlampSetting(0))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseHeadlampSetting(1))

        // Lamplet_state (+1 ROM offset): 1=Day, 2=Night
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseLampletStateSetting(1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseLampletStateSetting(2))

        // theme_mode: 1=Day, 2=Night
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseThemeModeSetting(1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseThemeModeSetting(2))
    }

    @Test
    fun settingsParsers_exactBoundaryCodesMinus1_0_1_2_3AcrossAllThreeParsers() {
        // -1
        assertEquals(CanLightEvent.Ignore, DayNightController.parseHeadlampSetting(-1))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(-1))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(-1))
        // 0
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseHeadlampSetting(0))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(0))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(0))
        // 1
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseHeadlampSetting(1))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseLampletStateSetting(1))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseThemeModeSetting(1))
        // 2
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseHeadlampSetting(2))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseLampletStateSetting(2))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseThemeModeSetting(2))
        // 3
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseHeadlampSetting(3))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseLampletStateSetting(3))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseThemeModeSetting(3))
    }

    @Test
    fun settingsParsers_nullNegativeExtremeIntValuesHandledSafely() {
        assertEquals(CanLightEvent.Ignore, DayNightController.parseHeadlampSetting(null))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(null))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(null))

        assertEquals(CanLightEvent.Ignore, DayNightController.parseHeadlampSetting(Int.MIN_VALUE))
        assertEquals(CanLightEvent.Ignore, DayNightController.parseLampletStateSetting(Int.MIN_VALUE))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(Int.MIN_VALUE))

        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseHeadlampSetting(Int.MAX_VALUE))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseLampletStateSetting(Int.MAX_VALUE))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseThemeModeSetting(Int.MAX_VALUE))
    }

    @Test
    fun settingsParsers_sequentialOemSettingsToggleIntegratedWithDayNightResolve() {
        var canHeadlights: Boolean? = null
        fun apply(ev: CanLightEvent) {
            when (ev) {
                is CanLightEvent.SetNight -> canHeadlights = ev.isNight
                CanLightEvent.ReleaseOverride -> canHeadlights = null
                CanLightEvent.Ignore -> Unit
            }
        }

        // Boot reading Lamplet_state=1 (Day) -> sets false -> resolve falls through to solar
        apply(DayNightController.parseLampletStateSetting(1))
        assertEquals(false, canHeadlights)
        assertEquals(
            DayNightDecision(false, ThemeSource.SOLAR),
            DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlights, KEM_LAT, KEM_LON, 172, 6.25, 13)
        )

        // Headlights turned on -> Lamplet_state=2 (Night) -> CAN_BUS night
        apply(DayNightController.parseLampletStateSetting(2))
        assertEquals(true, canHeadlights)
        assertEquals(
            DayNightDecision(true, ThemeSource.CAN_BUS),
            DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlights, KEM_LAT, KEM_LON, 172, 6.25, 13)
        )

        // theme_mode=0 -> releases override cleanly back to solar
        apply(DayNightController.parseThemeModeSetting(0))
        assertEquals(null, canHeadlights)
        assertEquals(
            DayNightDecision(false, ThemeSource.SOLAR),
            DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlights, KEM_LAT, KEM_LON, 172, 6.25, 13)
        )
    }

    @Test
    fun settingsParsers_idempotencyAcrossRepeatedIdenticalReadings() {
        val values = listOf(null, -10, 0, 1, 2, 5)
        for (v in values) {
            val h = DayNightController.parseHeadlampSetting(v)
            val l = DayNightController.parseLampletStateSetting(v)
            val t = DayNightController.parseThemeModeSetting(v)
            repeat(5) {
                assertEquals(h, DayNightController.parseHeadlampSetting(v))
                assertEquals(l, DayNightController.parseLampletStateSetting(v))
                assertEquals(t, DayNightController.parseThemeModeSetting(v))
            }
        }
    }

    @Test
    fun canPolymorphicTrapNegativeSentinelAndNonFiniteSolarToBrightnessPipeline() {
        val brightnessCfg = AutoBrightnessConfig(enabled = true, dayPercent = 88, nightPercent = 22)
        var canHeadlights: Boolean? = null
        fun applyEvent(ev: CanLightEvent) {
            when (ev) {
                is CanLightEvent.SetNight -> canHeadlights = ev.isNight
                CanLightEvent.ReleaseOverride -> canHeadlights = null
                CanLightEvent.Ignore -> Unit
            }
        }

        // 1. Negative primary sentinel (-1) falls through to valid secondary extra/setting
        val lightFallback = DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = -1, stateExtra = 1)
        assertEquals(CanLightEvent.SetNight(true), lightFallback)
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = -99, stateExtra = 0)
        )
        assertEquals(
            CanLightEvent.Ignore,
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = -1, stateExtra = -1)
        )
        applyEvent(lightFallback)
        val canNightDecision = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = canHeadlights,
            latDeg = KEM_LAT,
            lonDeg = KEM_LON,
            utcDayOfYear = 172,
            utcHours = 6.25,
            localHourOfDay = 13
        )
        assertEquals(DayNightDecision(true, ThemeSource.CAN_BUS), canNightDecision)
        assertEquals(22, DriverAssistRules.targetBrightnessPercent(brightnessCfg, canNightDecision.isNight))

        // 2. Polymorphic traps on update_theme (Long wrap, fractional float, boolean themeIntExtra) release override cleanly
        val trapEvent = DayNightController.parseCanLightSignal(
            action = "xy.android.action.update_theme",
            isNightSnakeExtra = 1L shl 32,
            isNightCamelExtra = 0.5,
            themeIntExtra = true,
            settingsThemeMode = null
        )
        assertEquals(CanLightEvent.ReleaseOverride, trapEvent)
        applyEvent(trapEvent)
        assertEquals(null, canHeadlights)

        // 3. xy.xygala.lamplet negative sentinel falls back to settingsHeadlamp
        val lampletFallbackOn = DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = -1, settingsHeadlamp = 1)
        assertEquals(CanLightEvent.SetNight(true), lampletFallbackOn)
        val lampletFallbackOff = DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = -1, settingsHeadlamp = 0)
        assertEquals(CanLightEvent.SetNight(false), lampletFallbackOff)
        applyEvent(lampletFallbackOff)
        assertEquals(false, canHeadlights)

        // 4. Non-finite utcHours and invalid utcDayOfYear fall through to CLOCK -> brightness pipeline
        for (badUtc in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val clockDay = DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlights, KEM_LAT, KEM_LON, 172, badUtc, localHourOfDay = 13)
            val clockNight = DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlights, KEM_LAT, KEM_LON, 172, badUtc, localHourOfDay = 21)
            assertEquals(DayNightDecision(false, ThemeSource.CLOCK), clockDay)
            assertEquals(DayNightDecision(true, ThemeSource.CLOCK), clockNight)
            assertEquals(88, DriverAssistRules.targetBrightnessPercent(brightnessCfg, clockDay.isNight))
            assertEquals(22, DriverAssistRules.targetBrightnessPercent(brightnessCfg, clockNight.isNight))
        }
        val badDoyClock = DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlights, KEM_LAT, KEM_LON, utcDayOfYear = 0, utcHours = 6.25, localHourOfDay = 21)
        assertEquals(DayNightDecision(true, ThemeSource.CLOCK), badDoyClock)
        assertEquals(22, DriverAssistRules.targetBrightnessPercent(brightnessCfg, badDoyClock.isNight))

        // 5. Restored valid solar coordinates + time take precedence over clock when CAN=false
        val solarNight = DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlights, KEM_LAT, KEM_LON, utcDayOfYear = 355, utcHours = 18.25, localHourOfDay = 13)
        assertEquals(DayNightDecision(true, ThemeSource.SOLAR), solarNight)
        assertEquals(22, DriverAssistRules.targetBrightnessPercent(brightnessCfg, solarNight.isNight))
    }

    @Test
    fun branchCoverage_dayNightSignalParsingDriverAssistAndKemerovoDirectory() {
        // DayNightController: null island / lat=0,lon!=0 / parseThemeCode / parseSignalInt / parseSignalBool exhaustive matrix
        assertEquals(ThemeSource.CLOCK, DayNightController.resolve(ThemeOverrideMode.AUTO, null, 0.0, 0.0, 172, 6.0, 12).source)
        assertEquals(ThemeSource.SOLAR, DayNightController.resolve(ThemeOverrideMode.AUTO, null, 0.0, 10.0, 172, 6.0, 12).source)
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "day"))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "night"))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "1"))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = "x".repeat(40)))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = Any()))
        for (sTrue in listOf("true", "on", "1", "night", "2")) {
            assertEquals(CanLightEvent.SetNight(true), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = sTrue))
        }
        for (sFalse in listOf("false", "off", "0", "day")) {
            assertEquals(CanLightEvent.SetNight(false), DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = sFalse))
        }
        for (sBad in listOf<Any>("-1", "xyz", "a".repeat(40), -1, java.math.BigDecimal.ONE, Any())) {
            assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = sBad))
        }
        val canLightCases = listOf<Pair<Any, CanLightEvent>>(
            "true" to CanLightEvent.SetNight(true),
            "on" to CanLightEvent.SetNight(true),
            "false" to CanLightEvent.SetNight(false),
            "off" to CanLightEvent.SetNight(false),
            "1" to CanLightEvent.SetNight(true),
            "a".repeat(40) to CanLightEvent.Ignore,
            1.toByte() to CanLightEvent.SetNight(true),
            0.toShort() to CanLightEvent.SetNight(false),
            1f to CanLightEvent.SetNight(true),
            0.0 to CanLightEvent.SetNight(false),
            java.math.BigDecimal.ONE to CanLightEvent.Ignore,
            Any() to CanLightEvent.Ignore
        )
        for ((intSig, expectedEvent) in canLightCases) {
            assertEquals(
                "Unexpected CanLightEvent for lightExtra=$intSig",
                expectedEvent,
                DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = intSig)
            )
        }

        // DriverAssistRules: encode hideEditControls=false, NaN swipe params, OverspeedAudioGuard overflow, FatigueRestTracker bounds, DriveLockGuard
        assertEquals("1,0,120,0", SafetyAlertsConfig.encode(SafetyAlertsConfig(hideEditControlsWhileDriving = false)))
        for (i in 0..6) {
            val a = FloatArray(7) { idx -> if (idx == 2) -100f else 100f }; a[i] = Float.NaN
            assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(a[0], a[1], a[2], a[3], a[4], a[5], a[6], false))
        }
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(Float.NaN, 0f, 50f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(100f, Float.NaN, 50f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(100f, 0f, Float.NaN, false))
        val osg = OverspeedAudioGuard()
        assertFalse(osg.onSpeedSample(90, SpeedLimitPreset.OFF, 1_000L))
        assertTrue(osg.onSpeedSample(85, SpeedLimitPreset.CITY_78, Long.MIN_VALUE + 10L))
        assertFalse(osg.onSpeedSample(60, SpeedLimitPreset.CITY_78, Long.MIN_VALUE + 20L))
        assertTrue(osg.onSpeedSample(85, SpeedLimitPreset.CITY_78, 1_000L)) // Long elapsed overflow
        val ft = FatigueRestTracker()
        val f0 = ft.onDrivingSample(80, true, 1_000L, thresholdMinutes = -5)
        assertEquals(0, f0.continuousMinutes)
        assertFalse(f0.shouldRemind)
        val f1 = ft.onDrivingSample(80, true, 1_000L, thresholdMinutes = 60)
        assertEquals(0L, f1.continuousDrivingMs)
        assertEquals(0, f1.continuousMinutes)
        assertFalse(f1.shouldRemind)
        ft.snooze(10_000L)
        val f2 = ft.onDrivingSample(80, true, 5_000L, thresholdMinutes = 5_000) // >MAX_THRESHOLD_MINUTES clamped
        assertEquals(4_000L, f2.continuousDrivingMs)
        assertEquals(0, f2.continuousMinutes)
        assertFalse(f2.shouldRemind)
        ft.snooze(Long.MAX_VALUE - 5L) // saturatingAdd overflow
        val f3 = ft.onDrivingSample(80, true, Long.MIN_VALUE + 10L, thresholdMinutes = 120) // backward clock jump + snooze clamp
        assertEquals(4_000L, f3.continuousDrivingMs)
        assertEquals(0, f3.continuousMinutes)
        assertFalse(f3.shouldRemind)
        val f4 = ft.onDrivingSample(80, true, 1_000L, thresholdMinutes = 120) // safePositiveDelta overflow >= stopResetMs -> resets
        assertEquals(0L, f4.continuousDrivingMs)
        assertEquals(0, f4.continuousMinutes)
        assertFalse(f4.shouldRemind)
        val dl = DriveLockGuard()
        assertFalse(dl.onSpeedSample(Float.NaN, hasFix = true, enabled = true))
        assertFalse(dl.onSpeedSample(20f, hasFix = false, enabled = true))
        assertTrue(dl.onSpeedSample(12f, hasFix = true, enabled = true))
        dl.reset()
        assertFalse(dl.onSpeedSample(7f, hasFix = true, enabled = true))
        assertEquals("FM", KemerovoFmDirectory.sanitizeCustomLabel(" ".repeat(260) + "\u00A0FM"))
        assertEquals(null, KemerovoFmDirectory.sanitizeCustomLabel("\u20DD\u0903\uD83F\uDFFE\uDB40\uDC01\uDB80\uDC00"))
    }

    @Test
    fun branchCoverage_driverAssistInfinityAndFatigueNonMovingTransition() {
        for (i in 0..6) {
            val a = FloatArray(7) { idx -> if (idx == 2) -100f else 100f }; a[i] = Float.POSITIVE_INFINITY
            assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(a[0], a[1], a[2], a[3], a[4], a[5], a[6], false))
        }
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(Float.POSITIVE_INFINITY, 0f, 50f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(100f, Float.POSITIVE_INFINITY, 50f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(100f, 0f, Float.POSITIVE_INFINITY, false))
        assertFalse(DriveLockGuard().onSpeedSample(Float.POSITIVE_INFINITY, hasFix = true, enabled = true))
        val ft = FatigueRestTracker()
        ft.onDrivingSample(speedKmh = 0, hasFix = true, nowMonoMs = 1_000L, thresholdMinutes = 120)
        assertEquals(0, ft.onDrivingSample(speedKmh = 60, hasFix = true, nowMonoMs = 2_000L, thresholdMinutes = 120).continuousMinutes)
        assertEquals(
            EngineEmergencyAlert.VOLTAGE_HIGH.titleRu,
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, null, Double.MAX_VALUE)
        )
        val slots = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        val t0 = slots.first().type
        assertEquals(slots, WidgetLayoutEngine.moveWithinGroup(slots, t0, listOf(t0, t0), delta = 1))
    }
}
