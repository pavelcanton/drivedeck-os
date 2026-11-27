package tools.hulauncher

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.ui.theme.buildLacettiPalette
import tools.hulauncher.ui.theme.highContrastOnColor
import tools.hulauncher.ui.theme.hsvColor
import tools.hulauncher.ui.theme.wcagContrastRatio
import java.time.LocalDate

class MaintenanceFmBrightnessTest {

    @Test
    fun serviceScheduleComputesAllFourItemsMarksDoneAndUpdatesIntervals() {
        val cfg = MaintenanceConfig(
            odometerBaseKm = 150_000.0,
            serviceIntervalKm = 7_500,
            serviceIntervalHours = 250,
            serviceStartOdoKm = 148_000.0,      // 2,000 done -> OK
            serviceStartEngineSec = 0L,
            grmIntervalKm = 60_000,
            grmStartOdoKm = 92_000.0,           // 58,000 done, 2,000 left <= 3,000 -> WARNING
            plugsIntervalKm = 30_000,
            plugsStartOdoKm = 119_500.0,        // 30,500 done >= 30,000 -> OVERDUE
            brakeFluidIntervalKm = 40_000,
            brakeFluidStartOdoKm = 140_000.0    // 10,000 done -> OK
        )
        val items = ServiceSchedule.computeItems(cfg, gpsAccumulatedKm = 0.0, totalEngineSeconds = 50L * 3600L)
        assertEquals(4, items.size)
        assertEquals(
            listOf(
                MaintenanceItemKind.OIL,
                MaintenanceItemKind.GRM,
                MaintenanceItemKind.PLUGS_FILTERS,
                MaintenanceItemKind.BRAKE_FLUID
            ),
            items.map { it.kind }
        )

        val oil = items[0]
        assertEquals(2_000.0, oil.doneKm, 0.01)
        assertEquals(5_500.0, oil.remainingKm, 0.01)
        assertEquals(50.0, oil.doneHours!!, 0.01)
        assertEquals(ServiceAlertLevel.OK, oil.alertLevel)

        val grm = items[1]
        assertEquals(58_000.0, grm.doneKm, 0.01)
        assertEquals(2_000.0, grm.remainingKm, 0.01)
        assertNull(grm.doneHours)
        assertEquals(ServiceAlertLevel.WARNING, grm.alertLevel)

        val plugs = items[2]
        assertEquals(30_500.0, plugs.doneKm, 0.01)
        assertEquals(-500.0, plugs.remainingKm, 0.01)
        assertEquals(1.0f, plugs.progressFraction, 0.001f)
        assertEquals(ServiceAlertLevel.OVERDUE, plugs.alertLevel)

        val brake = items[3]
        assertEquals(10_000.0, brake.doneKm, 0.01)
        assertEquals(30_000.0, brake.remainingKm, 0.01)
        assertEquals(0.25f, brake.progressFraction, 0.001f)
        assertEquals(ServiceAlertLevel.OK, brake.alertLevel)

        // Marking GRM done resets ONLY GRM while keeping Oil, Plugs, and Brake Fluid intact
        val afterGrm = ServiceSchedule.markItemDone(cfg, MaintenanceItemKind.GRM, gpsAccumulatedKm = 500.0, totalEngineSeconds = 60L * 3600L)
        val afterGrmItems = ServiceSchedule.computeItems(afterGrm, gpsAccumulatedKm = 500.0, totalEngineSeconds = 60L * 3600L)
        assertEquals(0.0, afterGrmItems[1].doneKm, 0.01)
        assertEquals(ServiceAlertLevel.OK, afterGrmItems[1].alertLevel)
        assertEquals(2_500.0, afterGrmItems[0].doneKm, 0.01)
        assertEquals(31_000.0, afterGrmItems[2].doneKm, 0.01)
        assertEquals(10_500.0, afterGrmItems[3].doneKm, 0.01)

        // Setting already-driven km on GRM from fresh 0 km odometer does NOT corrupt other items
        val freshGrm = ServiceSchedule.withItemDoneKm(MaintenanceConfig(), MaintenanceItemKind.GRM, gpsAccumulatedKm = 0.0, alreadyDrivenKm = 25_000.0)
        val freshItems = ServiceSchedule.computeItems(freshGrm, gpsAccumulatedKm = 0.0, totalEngineSeconds = 0L)
        assertEquals(0.0, freshItems[0].doneKm, 0.01)
        assertEquals(25_000.0, freshItems[1].doneKm, 0.01)
        assertEquals(0.0, freshItems[2].doneKm, 0.01)
        assertEquals(0.0, freshItems[3].doneKm, 0.01)

        // NaN/Infinity already-driven km is safely ignored
        assertEquals(freshGrm, ServiceSchedule.withItemDoneKm(freshGrm, MaintenanceItemKind.PLUGS_FILTERS, 0.0, Double.NaN))
        assertEquals(freshGrm, ServiceSchedule.withItemDoneKm(freshGrm, MaintenanceItemKind.BRAKE_FLUID, 0.0, Double.POSITIVE_INFINITY))

        // Interval clamping respects per-kind bounds (Oil max 30k, extended items max 200k)
        val clampedOil = ServiceSchedule.withItemIntervalKm(cfg, MaintenanceItemKind.OIL, 99_999)
        assertEquals(MaintenanceConfig.MAX_INTERVAL_KM, clampedOil.serviceIntervalKm)
        val clampedGrm = ServiceSchedule.withItemIntervalKm(cfg, MaintenanceItemKind.GRM, 500_000)
        assertEquals(MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM, clampedGrm.grmIntervalKm)
        val clampedPlugs = ServiceSchedule.withItemIntervalKm(cfg, MaintenanceItemKind.PLUGS_FILTERS, 250)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, clampedPlugs.plugsIntervalKm)
        val clampedBrake = ServiceSchedule.withItemIntervalKm(cfg, MaintenanceItemKind.BRAKE_FLUID, 45_000)
        assertEquals(45_000, clampedBrake.brakeFluidIntervalKm)
    }

    @Test
    fun odometerCalibrationShiftsAllFourStartOdometersWithoutFalseOverdueAlerts() {
        // Fresh launcher calibrated from 0 km (with 1.74 km GPS already driven) to Lacetti cluster 157,975 km ->
        // all 4 items preserve exact 1.74 km driven and remain OK (ZERO false overdue alerts!)
        val calibratedFromFresh = MaintenanceTracker.withDisplayedOdometerKm(
            config = MaintenanceConfig(),
            gpsAccumulatedKm = 1.74,
            desiredDisplayedOdoKm = 157_975.0
        )
        val freshItems = ServiceSchedule.computeItems(calibratedFromFresh, gpsAccumulatedKm = 1.74, totalEngineSeconds = 0L)
        for (item in freshItems) {
            assertEquals("Calibrating odometer must preserve ${item.kind} doneKm=1.74", 1.74, item.doneKm, 0.01)
            assertEquals("Calibrating fresh odometer must keep ${item.kind} OK", ServiceAlertLevel.OK, item.alertLevel)
        }

        // Existing tracked intervals (Oil 1,400 km, GRM 18,500 km, Plugs 9,200 km, Brake 12,000 km) preserved across cluster sync
        val tracked = MaintenanceConfig(
            odometerBaseKm = 140_000.0,
            serviceStartOdoKm = 138_800.0,
            grmStartOdoKm = 121_700.0,
            plugsStartOdoKm = 131_000.0,
            brakeFluidStartOdoKm = 128_200.0
        )
        val synced = MaintenanceTracker.withDisplayedOdometerKm(tracked, gpsAccumulatedKm = 200.0, desiredDisplayedOdoKm = 157_975.0)
        val syncedItems = ServiceSchedule.computeItems(synced, gpsAccumulatedKm = 200.0, totalEngineSeconds = 0L)
        assertEquals(1_400.0, syncedItems[0].doneKm, 0.01)
        assertEquals(18_500.0, syncedItems[1].doneKm, 0.01)
        assertEquals(9_200.0, syncedItems[2].doneKm, 0.01)
        assertEquals(12_000.0, syncedItems[3].doneKm, 0.01)

        // Clamped base at 0 km must still preserve all 4 items without phantom wear
        val clampedCfg = MaintenanceConfig(
            odometerBaseKm = 0.0,
            serviceStartOdoKm = 1_500.0,
            grmStartOdoKm = 1_200.0,
            plugsStartOdoKm = 1_000.0,
            brakeFluidStartOdoKm = 500.0
        )
        val clamped = MaintenanceTracker.withDisplayedOdometerKm(clampedCfg, gpsAccumulatedKm = 2_000.0, desiredDisplayedOdoKm = 1_000.0)
        val clampedItems = ServiceSchedule.computeItems(clamped, gpsAccumulatedKm = 2_000.0, totalEngineSeconds = 0L)
        assertEquals(500.0, clampedItems[0].doneKm, 0.01)
        assertEquals(800.0, clampedItems[1].doneKm, 0.01)
        assertEquals(1_000.0, clampedItems[2].doneKm, 0.01)
        assertEquals(1_500.0, clampedItems[3].doneKm, 0.01)

        // Extended config sanitization clamps out-of-range intervals, NaN start odometers, and bad OSAGO epoch days
        val dirty = MaintenanceTracker.sanitizeConfig(
            MaintenanceConfig(
                grmIntervalKm = -5,
                grmStartOdoKm = Double.NaN,
                plugsIntervalKm = 999_999,
                plugsStartOdoKm = Double.POSITIVE_INFINITY,
                brakeFluidIntervalKm = 0,
                brakeFluidStartOdoKm = -100.0,
                osagoExpiryEpochDay = Long.MAX_VALUE
            )
        )
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, dirty.grmIntervalKm)
        assertEquals(0.0, dirty.grmStartOdoKm, 0.001)
        assertEquals(MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM, dirty.plugsIntervalKm)
        assertEquals(0.0, dirty.plugsStartOdoKm, 0.001)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, dirty.brakeFluidIntervalKm)
        assertEquals(0.0, dirty.brakeFluidStartOdoKm, 0.001)
        assertEquals(0L, dirty.osagoExpiryEpochDay)
    }

    @Test
    fun osagoEvaluationAndStrictDdMmYyyyDateParsingHandleLeapYearsAndBoundaries() {
        // Unset / invalid epoch days return null status and empty formatted date
        assertNull(ServiceSchedule.evaluateOsago(0L, todayEpochDay = 20_500L))
        assertNull(ServiceSchedule.evaluateOsago(-10L, todayEpochDay = 20_500L))
        assertNull(ServiceSchedule.evaluateOsago(100L, todayEpochDay = 20_500L))
        assertEquals("", ServiceSchedule.formatEpochDayRu(0L))
        assertEquals("", ServiceSchedule.formatEpochDayRu(Long.MAX_VALUE))

        val expiry = ServiceSchedule.parseDateDigitsToEpochDay("15092026")
        assertNotNull(expiry)
        assertEquals(LocalDate.of(2026, 9, 15).toEpochDay(), expiry)
        assertEquals("15.09.2026", ServiceSchedule.formatEpochDayRu(expiry!!))

        // Threshold checks: >30 OK, 30..1 WARNING, <=0 OVERDUE
        val ok = ServiceSchedule.evaluateOsago(expiry, todayEpochDay = expiry - 31L)!!
        assertEquals(31L, ok.daysRemaining)
        assertEquals(ServiceAlertLevel.OK, ok.alertLevel)

        val warnBoundary = ServiceSchedule.evaluateOsago(expiry, todayEpochDay = expiry - 30L)!!
        assertEquals(30L, warnBoundary.daysRemaining)
        assertEquals(ServiceAlertLevel.WARNING, warnBoundary.alertLevel)

        val warnOneDay = ServiceSchedule.evaluateOsago(expiry, todayEpochDay = expiry - 1L)!!
        assertEquals(1L, warnOneDay.daysRemaining)
        assertEquals(ServiceAlertLevel.WARNING, warnOneDay.alertLevel)

        val overdueToday = ServiceSchedule.evaluateOsago(expiry, todayEpochDay = expiry)!!
        assertEquals(0L, overdueToday.daysRemaining)
        assertEquals(ServiceAlertLevel.OVERDUE, overdueToday.alertLevel)

        val overduePast = ServiceSchedule.evaluateOsago(expiry, todayEpochDay = expiry + 12L)!!
        assertEquals(-12L, overduePast.daysRemaining)
        assertEquals(ServiceAlertLevel.OVERDUE, overduePast.alertLevel)

        // Leading-zero days/months, leap years, and 2020..2099 calendar boundaries
        val leadingZero = ServiceSchedule.parseDateDigitsToEpochDay("05032027")
        assertEquals("05.03.2027", ServiceSchedule.formatEpochDayRu(leadingZero!!))

        val leap2024 = ServiceSchedule.parseDateDigitsToEpochDay("29022024")
        assertNotNull(leap2024)
        assertEquals("29.02.2024", ServiceSchedule.formatEpochDayRu(leap2024!!))
        assertNotNull(ServiceSchedule.parseDateDigitsToEpochDay("29022028"))
        assertNull("2025 is not a leap year", ServiceSchedule.parseDateDigitsToEpochDay("29022025"))
        assertNull("April has 30 days", ServiceSchedule.parseDateDigitsToEpochDay("31042026"))
        assertNull("Month 13 invalid", ServiceSchedule.parseDateDigitsToEpochDay("15132026"))
        assertNull("Day 00 invalid", ServiceSchedule.parseDateDigitsToEpochDay("00012026"))

        // Year range 2020..2099
        assertEquals(MaintenanceConfig.MIN_OSAGO_EPOCH_DAY, ServiceSchedule.parseDateDigitsToEpochDay("01012020"))
        assertEquals(MaintenanceConfig.MAX_OSAGO_EPOCH_DAY, ServiceSchedule.parseDateDigitsToEpochDay("31122099"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("31122019"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("01012100"))

        // Malformed lengths & non-digits rejected
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay(""))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("1509202"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("150920260"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("15.09.26"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("1509202a"))
    }

    @Test
    fun kemerovoFmDirectoryCoversAll28VerifiedStationsCustomLabelsAndSanitization() {
        assertEquals(28, KemerovoFmDirectory.KEMEROVO_STATIONS.size)
        val freqs = KemerovoFmDirectory.KEMEROVO_STATIONS.map { it.freqTenths }
        assertEquals("All 28 Kemerovo frequencies must be unique", 28, freqs.toSet().size)
        assertEquals("Kemerovo directory must be sorted ascending", freqs.sorted(), freqs)
        assertTrue(freqs.all { it in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS })

        // Verify all 4 default presets + key Kemerovo stations + 103.8 alias
        assertEquals("DFM", KemerovoFmDirectory.resolveChipLabel(1018))
        assertEquals("DFM", KemerovoFmDirectory.resolveHeaderLabel(1018))
        assertEquals("Маяк", KemerovoFmDirectory.resolveChipLabel(1023))
        assertEquals("Радио Маяк", KemerovoFmDirectory.resolveHeaderLabel(1023))
        assertEquals("Вера", KemerovoFmDirectory.resolveChipLabel(1043))
        assertEquals("Радио ВЕРА", KemerovoFmDirectory.resolveHeaderLabel(1043))
        assertEquals("Пи FM", KemerovoFmDirectory.resolveChipLabel(1058))
        assertEquals("Пи FM", KemerovoFmDirectory.resolveHeaderLabel(1058))
        assertEquals("Р.России", KemerovoFmDirectory.resolveChipLabel(1037))
        assertEquals("Р.России", KemerovoFmDirectory.resolveChipLabel(1038))
        assertEquals("Радио России / Кузбасс", KemerovoFmDirectory.resolveHeaderLabel(1038))
        assertEquals("Мир", KemerovoFmDirectory.resolveChipLabel(876))
        assertEquals("Ретро FM", KemerovoFmDirectory.resolveChipLabel(1079))
        assertEquals("Гордость", KemerovoFmDirectory.resolveChipLabel(1062))
        assertEquals("Кузбасс", KemerovoFmDirectory.resolveChipLabel(910))
        assertEquals("Сер.Дождь", KemerovoFmDirectory.resolveChipLabel(915))

        // Non-Kemerovo frequency (e.g. 101.6 Anzhero-Sudzhensk) returns null without custom label
        assertNull(KemerovoFmDirectory.lookupStation(1016))
        assertNull(KemerovoFmDirectory.resolveChipLabel(1016))
        assertNull(KemerovoFmDirectory.resolveHeaderLabel(1016))

        // Custom labels override directory & label unlisted frequencies
        val custom = mapOf(1023 to "Мой Маяк", 1016 to "Дача Анжерка")
        assertEquals("Мой Маяк", KemerovoFmDirectory.resolveChipLabel(1023, custom))
        assertEquals("Мой Маяк", KemerovoFmDirectory.resolveHeaderLabel(1023, custom))
        assertEquals("Дача Анжерка", KemerovoFmDirectory.resolveChipLabel(1016, custom))
        assertEquals("Дача Анжерка", KemerovoFmDirectory.resolveHeaderLabel(1016, custom))

        // Custom label sanitization: <= 12 chars, strips ISO control chars, '|', '='
        assertEquals("MyFM1", KemerovoFmDirectory.sanitizeCustomLabel("  \u0000My|FM=1\n\r\t  "))
        assertEquals("123456789012", KemerovoFmDirectory.sanitizeCustomLabel("12345678901234567890"))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel("   | = \u0007 \n  "))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel(null))

        // Map sanitization enforces valid FM range 875..1080, non-blank labels, and max 16 entries
        val dirtyMap = linkedMapOf<Int, String>().apply {
            put(874, "TooLow")
            put(1081, "TooHigh")
            put(875, "  |=  ")
            for (i in 0 until 22) {
                put(880 + i * 5, "Station $i LongName")
            }
        }
        val cleanMap = KemerovoFmDirectory.sanitizeCustomLabelsMap(dirtyMap)
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, cleanMap.size)
        assertFalse(874 in cleanMap)
        assertFalse(1081 in cleanMap)
        assertFalse(875 in cleanMap)
        assertTrue(cleanMap.keys.all { it in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS })
        assertTrue(cleanMap.values.all { it.length <= KemerovoFmDirectory.MAX_CUSTOM_LABEL_LEN })
    }

    @Test
    fun autoBrightnessConfigSanitizesClampsAndResolvesDayNightTargets() {
        val defaults = AutoBrightnessConfig()
        assertFalse(defaults.enabled)
        assertEquals(85, defaults.dayPercent)
        assertEquals(25, defaults.nightPercent)
        assertEquals(listOf(60, 80, 90, 100), AutoBrightnessConfig.DAY_PRESETS)
        assertEquals(listOf(15, 25, 35, 50), AutoBrightnessConfig.NIGHT_PRESETS)

        val clamped = DriverAssistRules.sanitizeAutoBrightness(
            AutoBrightnessConfig(enabled = true, dayPercent = 250, nightPercent = -5)
        )
        assertTrue(clamped.enabled)
        assertEquals(100, clamped.dayPercent)
        assertEquals(10, clamped.nightPercent)

        assertEquals(100, DriverAssistRules.targetBrightnessPercent(clamped, isNight = false))
        assertEquals(10, DriverAssistRules.targetBrightnessPercent(clamped, isNight = true))
        assertEquals(85, DriverAssistRules.targetBrightnessPercent(defaults, isNight = false))
        assertEquals(25, DriverAssistRules.targetBrightnessPercent(defaults, isNight = true))
    }

    @Test
    fun obdGaugesWidgetAppendsCleanlyToAllSkinsAndLegacy9WidgetLayouts() {
        assertEquals(10, WidgetType.entries.size)
        assertEquals("Приборы OBD-II (ОЖ / АКБ / об)", WidgetType.OBD_GAUGES.titleRu)
        assertEquals("OBD Приборы", WidgetType.OBD_GAUGES.shortRu)

        for (skin in LauncherSkin.entries) {
            val defaults = WidgetLayoutEngine.defaultSlotsFor(skin)
            assertEquals("Skin $skin must have 10 widgets", 10, defaults.size)
            val obdSlot = defaults.first { it.type == WidgetType.OBD_GAUGES }
            assertFalse("OBD_GAUGES must be opt-in hidden by default on $skin", obdSlot.visible)
            assertEquals(WidgetSize.M, obdSlot.size)
        }

        // Legacy v1 9-widget serialized layout decodes cleanly and appends OBD_GAUGES
        val legacy9 = listOf(
            "MAP_3D:1:L",
            "MEDIA:1:M",
            "WEATHER:1:S",
            "SPEEDOMETER:1:S",
            "RADIO:0:M",
            "TRIP_COMPUTER:0:S",
            "PINNED_APPS:0:M",
            "QUICK_ACTIONS:0:S",
            "THIRD_PARTY_WIDGET:0:M"
        ).joinToString(";")
        val decoded = WidgetLayoutEngine.decode(legacy9, LauncherSkin.AMBIENT_HORIZON)
        assertEquals(10, decoded.size)
        assertEquals(WidgetType.OBD_GAUGES, decoded.last().type)
        assertFalse(decoded.last().visible)
        assertEquals(WidgetSize.M, decoded.last().size)
    }

    @Test
    fun full360DegreeWcagAaContrastSweepPassesOnAccentNightAccentTextAndColdEngineColor() {
        val nightCardBgOpaque = Color(0xFF111927)
        val nightCardElevatedOpaque = Color(0xFF1A2538)
        val dayCardBg = Color(0xFFFFFFFF)
        val dayCardElevated = Color(0xFFEFF4FB)

        for (hue in 0 until 360) {
            val h = hue.toFloat()

            // Night (wallpaper + OLED) with CUSTOM_HUE text tint
            for (wallpaper in listOf(true, false)) {
                val night = buildLacettiPalette(
                    isNight = true,
                    wallpaperEnabled = wallpaper,
                    accentHue = h,
                    textTintMode = TextTintMode.CUSTOM_HUE,
                    textHue = h
                )
                val onAccentCr = wcagContrastRatio(night.accent, night.onAccent)
                assertTrue(
                    "Night onAccent failed WCAG AA at hue=$hue (wallpaper=$wallpaper): $onAccentCr",
                    onAccentCr >= 4.5f
                )
                val onDangerCr = wcagContrastRatio(night.danger, night.onDanger)
                assertTrue("Night onDanger failed WCAG AA at hue=$hue: $onDangerCr", onDangerCr >= 4.5f)

                // Night accentText against cardBg, cardElevated, and accentSoft composited over cardElevated
                val cardBgFlat = if (wallpaper) nightCardBgOpaque else night.cardBg
                val cardElevFlat = if (wallpaper) nightCardElevatedOpaque else night.cardElevated
                val accentSoftOverElev = compositeOver(night.accentSoft, cardElevFlat)

                val crBg = wcagContrastRatio(night.accentText, cardBgFlat)
                val crElev = wcagContrastRatio(night.accentText, cardElevFlat)
                val crSoft = wcagContrastRatio(night.accentText, accentSoftOverElev)
                assertTrue("Night accentText on cardBg failed at hue=$hue: $crBg", crBg >= 4.5f)
                assertTrue("Night accentText on cardElevated failed at hue=$hue: $crElev", crElev >= 4.5f)
                assertTrue("Night accentText on accentSoft@cardElevated failed at hue=$hue: $crSoft", crSoft >= 4.5f)

                // Night textHero (CUSTOM_HUE) against cardBg & cardElevated
                val crHeroBg = wcagContrastRatio(night.textHero, cardBgFlat)
                val crHeroElev = wcagContrastRatio(night.textHero, cardElevFlat)
                assertTrue("Night textHero(CUSTOM_HUE) on cardBg failed at hue=$hue: $crHeroBg", crHeroBg >= 4.5f)
                assertTrue("Night textHero(CUSTOM_HUE) on cardElevated failed at hue=$hue: $crHeroElev", crHeroElev >= 4.5f)

                assertEquals(Color(0xFF5CC8FF), night.cold)
            }

            // Day (wallpaper + OLED)
            val day = buildLacettiPalette(
                isNight = false,
                wallpaperEnabled = true,
                accentHue = h,
                textTintMode = TextTintMode.CUSTOM_HUE,
                textHue = h
            )
            val dayOnAccentCr = wcagContrastRatio(day.accent, day.onAccent)
            assertTrue("Day onAccent failed WCAG AA at hue=$hue: $dayOnAccentCr", dayOnAccentCr >= 4.5f)
            val dayOnDangerCr = wcagContrastRatio(day.danger, day.onDanger)
            assertTrue("Day onDanger failed WCAG AA at hue=$hue: $dayOnDangerCr", dayOnDangerCr >= 4.5f)
            val dayAccentTextBgCr = wcagContrastRatio(day.accentText, dayCardBg)
            val dayAccentTextElevCr = wcagContrastRatio(day.accentText, dayCardElevated)
            val dayAccentSoftOverElev = compositeOver(day.accentSoft, dayCardElevated)
            val dayAccentTextSoftCr = wcagContrastRatio(day.accentText, dayAccentSoftOverElev)
            assertTrue("Day accentText on cardBg failed at hue=$hue: $dayAccentTextBgCr", dayAccentTextBgCr >= 4.5f)
            assertTrue("Day accentText on cardElevated failed at hue=$hue: $dayAccentTextElevCr", dayAccentTextElevCr >= 4.5f)
            assertTrue("Day accentText on accentSoft@cardElevated failed at hue=$hue: $dayAccentTextSoftCr", dayAccentTextSoftCr >= 4.5f)
            assertEquals(Color(0xFF0369A1), day.cold)
            assertTrue("Day cold color on cardBg must pass WCAG AA", wcagContrastRatio(day.cold, dayCardBg) >= 4.5f)
            assertTrue("Day cold color on cardElevated must pass WCAG AA", wcagContrastRatio(day.cold, dayCardElevated) >= 4.5f)

            // ColorWheelPicker HueDegreeLabel preview orb contrast across all 360°
            val orb = hsvColor(h, 0.85f, 0.96f)
            val orbCr = wcagContrastRatio(orb, highContrastOnColor(orb))
            assertTrue("ColorWheelPicker orb label failed WCAG AA at hue=$hue: $orbCr", orbCr >= 4.5f)
        }
    }

    private fun compositeOver(fg: Color, bg: Color): Color {
        val a = fg.alpha
        val inv = 1f - a
        return Color(
            red = fg.red * a + bg.red * inv,
            green = fg.green * a + bg.green * inv,
            blue = fg.blue * a + bg.blue * inv,
            alpha = 1f
        )
    }
}
