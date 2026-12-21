package tools.hulauncher.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.KeypadInputMode
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.NIGHT_EDIT_DANGER_BG
import tools.hulauncher.ui.components.NIGHT_SERVICE_WARN_BG
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.SpeedoMetricFormatter
import tools.hulauncher.ui.components.TripMetricFormatter
import tools.hulauncher.ui.components.WeatherMetricFormatter
import tools.hulauncher.ui.components.computeColorWheelGeometry
import tools.hulauncher.ui.components.computeTouchHitboxPx
import tools.hulauncher.ui.components.isKeypadInputValid
import tools.hulauncher.ui.components.quickActionIconTint
import tools.hulauncher.ui.components.resolveAccentSheenStops
import tools.hulauncher.ui.components.resolveFatigueToastColors
import tools.hulauncher.ui.components.resolveNavBannerColors
import tools.hulauncher.ui.components.resolveWarmupToastColors
import tools.hulauncher.ui.components.resolveWheelAngleHue
import tools.hulauncher.ui.components.resolveWheelDeadzoneDp
import tools.hulauncher.ui.sheets.resolveCockpitNoticeColors
import tools.hulauncher.ui.screens.DAY_ORPHAN_REMOVE_INK
import tools.hulauncher.ui.screens.DashboardAction
import tools.hulauncher.ui.screens.DIM_CLOCK_COLOR
import tools.hulauncher.ui.screens.DIM_DANGER_COLOR
import tools.hulauncher.ui.screens.DIM_HINT_COLOR
import tools.hulauncher.ui.screens.DIM_PILL_BG
import tools.hulauncher.ui.screens.DIM_PILL_BORDER
import tools.hulauncher.ui.screens.DIM_SPEED_COLOR
import tools.hulauncher.ui.screens.DIM_SUBTLE_COLOR
import tools.hulauncher.ui.screens.DIM_WARN_COLOR
import tools.hulauncher.ui.screens.resolveAlertingBadgeBg
import tools.hulauncher.ui.screens.resolveHomePlaceGeoUri
import tools.hulauncher.ui.screens.resolveBottomDockItems
import tools.hulauncher.ui.screens.resolveSharedHeaderObdFallback
import tools.hulauncher.ui.screens.resolveTeyesRailEditSlot
import tools.hulauncher.ui.screens.toHeaderObdSlice
import tools.hulauncher.ui.screens.toNightHighwayObdSlice
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.buildLacettiPalette
import kotlin.math.pow

/**
 * Component-level composited WCAG 2.1 AA/AAA oracle, surface hierarchy & border visibility
 * contract, automotive touch-target contract, partial-OBD non-blank guarantees, and hostile
 * numeric edge-case regression suite.
 */
class UiContrastAndErgonomicsContractTest {

    private fun srgbLinearize(channel: Double): Double =
        if (channel <= 0.03928) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

    private fun luminance(c: Color): Double =
        0.2126 * srgbLinearize(c.red.toDouble()) +
            0.7152 * srgbLinearize(c.green.toDouble()) +
            0.0722 * srgbLinearize(c.blue.toDouble())

    private fun contrastRatio(a: Color, b: Color): Double {
        val l1 = luminance(a)
        val l2 = luminance(b)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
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

    @Test
    fun componentLevelCompositedWcagAaAcrossAll360HuesDayNightAndOled() {
        for (hue in 0 until 360) {
            for (isNight in listOf(true, false)) {
                for (wallpaper in listOf(true, false)) {
                    val p = buildLacettiPalette(isNight, wallpaper, hue.toFloat(), TextTintMode.DEFAULT, hue.toFloat())
                    val ctx = "night=$isNight wp=$wallpaper hue=$hue"
                    val cardFlat = if (isNight && wallpaper) Color(0xFF111927) else p.cardBg
                    val elevFlat = if (isNight && wallpaper) Color(0xFF1A2538) else p.cardElevated

                    // 1) NavHudBanner (normal + dimmedNight): opaque fg on bg AND on composited ETA pill
                    val navCols = resolveNavBannerColors(p, dimmedNight = false)
                    assertEquals("NavHudBanner fg must be 100% opaque ($ctx)", 1f, navCols.fg.alpha, 1e-4f)
                    val navCrBg = contrastRatio(navCols.fg, navCols.bg)
                    val navPillFlat = compositeOver(navCols.pillBg, navCols.bg)
                    val navCrPill = contrastRatio(navCols.fg, navPillFlat)
                    assertTrue("NavHudBanner bg CR=$navCrBg ($ctx)", navCrBg >= 4.50)
                    assertTrue("NavHudBanner ETA pill CR=$navCrPill ($ctx)", navCrPill >= 4.50)

                    // 2) Accent CTA vertical sheen: BOTH top & bottom stops >= 4.50:1 with onAccent
                    val (sheenTop, sheenBottom) = resolveAccentSheenStops(p)
                    assertTrue("Sheen top CR ($ctx)", contrastRatio(p.onAccent, sheenTop) >= 4.50)
                    assertTrue("Sheen bottom CR ($ctx)", contrastRatio(p.onAccent, sheenBottom) >= 4.50)

                    // 3) EngineAlertBanner, ObdLiveStripLeaf, SharedObdHeaderChipLeaf: opaque onDanger on danger
                    val dangerCr = contrastRatio(p.onDanger, p.danger)
                    assertTrue("Emergency onDanger@danger CR=$dangerCr ($ctx)", dangerCr >= 4.50)
                    val dismissTint = if (p.onDanger == Color.White) Color.Black.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.24f)
                    val dismissBg = compositeOver(dismissTint, p.danger)
                    assertTrue("EngineAlert dismiss well CR ($ctx)", contrastRatio(p.onDanger, dismissBg) >= 4.50)
                    val milBadgeBg = compositeOver(resolveAlertingBadgeBg(p), p.danger)
                    val milBadgeCr = contrastRatio(p.onDanger, milBadgeBg)
                    assertTrue("SharedObdHeaderChip alerting MIL badge CR=$milBadgeCr ($ctx)", milBadgeCr >= 4.50)

                    // 4) MapOverlayControls.RouteStatusTag (isOffRoute): warning on warning@16% over cardFlat
                    val routeTagBg = compositeOver(p.warning.copy(alpha = 0.16f), cardFlat)
                    val routeTagCr = contrastRatio(p.warning, routeTagBg)
                    assertTrue("RouteStatusTag isOffRoute CR=$routeTagCr ($ctx)", routeTagCr >= 4.50)

                    // 5) PinAppPickerOverlay orphaned app pill: DAY_ORPHAN_REMOVE_INK / danger on danger@14% over modalCardBg
                    val orphanBg = compositeOver(p.danger.copy(alpha = 0.14f), p.modalCardBg)
                    val orphanFg = if (isNight) p.danger else DAY_ORPHAN_REMOVE_INK
                    val orphanCr = contrastRatio(orphanFg, orphanBg)
                    assertTrue("PinAppPickerOverlay orphan CR=$orphanCr ($ctx)", orphanCr >= 4.50)

                    // 6) NumericKeypadOverlay disabled Apply: textMuted on cardElevated
                    assertTrue("Disabled Apply CR ($ctx)", contrastRatio(p.textMuted, elevFlat) >= 4.50)

                    // 7) WeatherWidget black-ice pills (High & Caution)
                    val iceHighBg = if (isNight) Color(0xFF3A1219) else Color(0xFFB91C1C)
                    val iceHighFg = if (isNight) p.danger else Color.White
                    val iceWarnBg = if (isNight) Color(0xFF33220B) else Color(0xFF92400E)
                    val iceWarnFg = if (isNight) p.warning else Color.White
                    assertTrue("Weather ice HIGH CR ($ctx)", contrastRatio(iceHighFg, iceHighBg) >= 4.50)
                    assertTrue("Weather ice CAUTION CR ($ctx)", contrastRatio(iceWarnFg, iceWarnBg) >= 4.50)

                    // 8) BigMediaCard TEYES_GRADIENT top stop composited over cardFlat + recessed artwork well
                    val teyesTop = compositeOver(p.accent.copy(alpha = if (isNight) 0.18f else 0.16f), cardFlat)
                    assertTrue("TEYES_GRADIENT textHero CR ($ctx)", contrastRatio(p.textHero, teyesTop) >= 4.50)
                    assertTrue("TEYES_GRADIENT accentText CR ($ctx)", contrastRatio(p.accentText, teyesTop) >= 4.50)
                    assertTrue("TEYES_GRADIENT recessed art well accentText CR ($ctx)", contrastRatio(p.accentText, elevFlat) >= 4.50)

                    // 8b) EngineAlertBanner warmup toast + dismiss well (both >= 4.50:1 AA+)
                    val warmupToastBg = if (isNight) Color(0xFF0E231B) else Color(0xFFECFDF5)
                    val warmupDismissBg = compositeOver(p.success.copy(alpha = 0.16f), warmupToastBg)
                    assertTrue("Warmup toast title CR ($ctx)", contrastRatio(p.success, warmupToastBg) >= 4.50)
                    assertTrue("Warmup toast dismiss well CR ($ctx)", contrastRatio(p.success, warmupDismissBg) >= 4.50)

                    // 9) GlassCard gradient top/bottom stops keep primary & secondary text >= 4.50:1
                    val topFlat = compositeOver(p.cardTopBg, p.background)
                    val botFlat = compositeOver(p.cardBottomBg, p.background)
                    assertTrue("GlassCard top textSecondary CR ($ctx)", contrastRatio(p.textSecondary, topFlat) >= 4.50)
                    assertTrue("GlassCard bot textSecondary CR ($ctx)", contrastRatio(p.textSecondary, botFlat) >= 4.50)

                    // 9b) WCAG 2.2 SC 1.4.11 Non-text UI boundary contrast: inputBorder >= 3.00:1 on cardBg, cardElevated & modalCardBg
                    assertTrue("inputBorder@cardBg CR ($ctx)", contrastRatio(p.inputBorder, cardFlat) >= 3.00)
                    assertTrue("inputBorder@cardElevated CR ($ctx)", contrastRatio(p.inputBorder, elevFlat) >= 3.00)
                    assertTrue("inputBorder@modalCardBg CR ($ctx)", contrastRatio(p.inputBorder, p.modalCardBg) >= 3.00)
                }
            }
        }

        // 10) NightHighwayOverlay OLED tokens (glare ceiling L <= 0.68, AAA >= 10.0 speed, >= 7.0 clock, >= 1.50 border)
        assertTrue("NightHighway Speed glare ceiling L=${luminance(DIM_SPEED_COLOR)} <= 0.68", luminance(DIM_SPEED_COLOR) <= 0.68)
        assertTrue("NightHighway Speed AAA >= 10.0", contrastRatio(DIM_SPEED_COLOR, Color.Black) >= 10.0)
        assertTrue("NightHighway Clock AAA", contrastRatio(DIM_CLOCK_COLOR, Color.Black) >= 7.0)
        assertTrue("NightHighway Clock@Pill AAA", contrastRatio(DIM_CLOCK_COLOR, DIM_PILL_BG) >= 7.0)
        assertTrue("NightHighway PillBorder >= 1.50", contrastRatio(DIM_PILL_BORDER, Color.Black) >= 1.50)
        assertTrue("NightHighway Warn@Pill AA", contrastRatio(DIM_WARN_COLOR, DIM_PILL_BG) >= 4.50)
        assertTrue("NightHighway Danger@Pill AA", contrastRatio(DIM_DANGER_COLOR, DIM_PILL_BG) >= 4.50)
        assertTrue("NightHighway Subtle@Pill AA", contrastRatio(DIM_SUBTLE_COLOR, DIM_PILL_BG) >= 4.50)
        assertTrue("NightHighway Hint@Black AA", contrastRatio(DIM_HINT_COLOR, Color.Black) >= 4.50)
        val dimNav = resolveNavBannerColors(buildLacettiPalette(true, false, 205f, TextTintMode.DEFAULT, 195f), dimmedNight = true)
        assertTrue("Dimmed NavHudBanner bg CR", contrastRatio(dimNav.fg, dimNav.bg) >= 7.0)
        assertTrue("Dimmed NavHudBanner pill CR", contrastRatio(dimNav.fg, dimNav.pillBg) >= 7.0)
    }

    @Test
    fun allThreeTextTintModesAcrossDayNightOledAndQuickActionIndicatorsPassWcag() {
        for (isNight in listOf(true, false)) {
            for (wallpaper in listOf(true, false)) {
                for (mode in TextTintMode.entries) {
                    val accentStep = if (mode == TextTintMode.CUSTOM_HUE) 30 else 10
                    val textHues = if (mode == TextTintMode.CUSTOM_HUE) (0 until 360 step 30).toList() else listOf(195)
                    for (accentHue in 0 until 360 step accentStep) {
                        for (textHue in textHues) {
                            val p = buildLacettiPalette(isNight, wallpaper, accentHue.toFloat(), mode, textHue.toFloat())
                            val ctx = "night=$isNight wp=$wallpaper mode=$mode a=$accentHue t=$textHue"
                            val auroraPeak = if (wallpaper) {
                                compositeOver(p.accent.copy(alpha = if (isNight) 0.24f else 0.16f), p.background)
                            } else {
                                p.background
                            }
                            val cardTopOverAurora = compositeOver(p.cardTopBg, auroraPeak)
                            val cardFlat = if (isNight && wallpaper) Color(0xFF111927) else p.cardBg
                            val elevFlat = if (isNight && wallpaper) Color(0xFF1A2538) else p.cardElevated
                            val softCard = compositeOver(p.accentSoft, cardFlat)
                            val softElev = compositeOver(p.accentSoft, elevFlat)
                            val teyesTop = compositeOver(p.accent.copy(alpha = if (isNight) 0.18f else 0.16f), cardFlat)

                            for (surf in listOf(cardTopOverAurora, elevFlat, softCard, softElev, teyesTop)) {
                                assertTrue("textHero CR ($ctx)", contrastRatio(p.textHero, surf) >= 4.50)
                                assertTrue("textPrimary CR ($ctx)", contrastRatio(p.textPrimary, surf) >= 4.50)
                                assertTrue("textSecondary CR ($ctx)", contrastRatio(p.textSecondary, surf) >= 4.50)
                                assertTrue("accentText CR ($ctx)", contrastRatio(p.accentText, surf) >= 4.50)
                            }
                            // QuickAction vector icon tints must never fade below 3.0:1 non-text contrast
                            for (kind in QuickActionKind.entries) {
                                val iconCr = contrastRatio(quickActionIconTint(kind, p), elevFlat)
                                assertTrue("QuickAction $kind icon CR=$iconCr ($ctx)", iconCr >= 3.0)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun surfaceLuminanceMonotonicityBorderVisibilityAndTouchTargetContracts() {
        for (wallpaper in listOf(true, false)) {
            val night = buildLacettiPalette(true, wallpaper, 205f, TextTintMode.DEFAULT, 195f)
            val nightCard = if (wallpaper) Color(0xFF111927) else night.cardBg
            val nightElev = if (wallpaper) Color(0xFF1A2538) else night.cardElevated
            assertTrue("Night bgDeep <= bg", luminance(night.backgroundDeep) <= luminance(night.background))
            assertTrue("Night bg < cardBg", luminance(night.background) < luminance(nightCard))
            assertTrue("Night cardBg < cardElevated", luminance(nightCard) < luminance(nightElev))
            val nightBorderFlat = compositeOver(night.cardBorder, nightCard)
            val nightBorderCr = contrastRatio(nightBorderFlat, nightCard)
            assertTrue("Night cardBorder CR=$nightBorderCr must be >= 1.50", nightBorderCr >= 1.50)

            val nightTopBg = compositeOver(night.cardTopBg, night.background)
            val nightBotBg = compositeOver(night.cardBottomBg, night.background)
            val nightTopBorderCr = contrastRatio(compositeOver(night.cardTopBorder, nightTopBg), nightTopBg)
            val nightBotBorderCr = contrastRatio(compositeOver(night.cardBottomBorder, nightBotBg), nightBotBg)
            assertTrue("Night cardTopBorder CR=$nightTopBorderCr must be >= 1.45", nightTopBorderCr >= 1.45)
            assertTrue("Night cardBottomBorder CR=$nightBotBorderCr must be >= 1.45", nightBotBorderCr >= 1.45)

            val day = buildLacettiPalette(false, wallpaper, 205f, TextTintMode.DEFAULT, 195f)
            assertTrue("Day cardBg > cardElevated", luminance(day.cardBg) > luminance(day.cardElevated))
            assertTrue("Day cardBg > background", luminance(day.cardBg) > luminance(day.background))
            val dayCardSep = contrastRatio(day.cardBg, day.background)
            val minDayCardSep = if (wallpaper) 1.24 else 1.21
            assertTrue("Day cardBg vs background CR=$dayCardSep (wp=$wallpaper) must be >= $minDayCardSep", dayCardSep >= minDayCardSep)
            val dayBorderFlat = compositeOver(day.cardBorder, day.cardBg)
            val dayBorderCr = contrastRatio(dayBorderFlat, day.cardBg)
            assertTrue("Day cardBorder CR=$dayBorderCr must be >= 1.55", dayBorderCr >= 1.55)
            val dayTopBorderCr = contrastRatio(compositeOver(day.cardTopBorder, day.cardTopBg), day.cardTopBg)
            val dayBotBorderCr = contrastRatio(compositeOver(day.cardBottomBorder, day.cardBottomBg), day.cardBottomBg)
            assertTrue("Day cardTopBorder CR=$dayTopBorderCr must be >= 1.55", dayTopBorderCr >= 1.55)
            assertTrue("Day cardBottomBorder CR=$dayBotBorderCr must be >= 1.55", dayBotBorderCr >= 1.55)
            assertTrue("Day textMuted on backgroundDeep >= 5.15", contrastRatio(day.textMuted, day.backgroundDeep) >= 5.15)
        }

        // Automotive touch-target floors
        assertTrue(CockpitMetrics.PRIMARY_TOUCH_MIN_DP >= 48.dp)
        assertTrue(CockpitMetrics.HEADER_CHIP_MIN_DP >= 46.dp)
        assertTrue(CockpitMetrics.COMPACT_TOUCH_MIN_DP >= 44.dp)
        assertTrue(CockpitMetrics.WIDGET_CHIP_MIN_DP >= 36.dp)
        assertEquals(44 to 44, computeTouchHitboxPx(22, 22, 44, 44))
        assertEquals(90 to 44, computeTouchHitboxPx(90, 28, 44, 44))
        assertEquals(60 to 56, computeTouchHitboxPx(60, 56, 44, 44))
        val dockButtonHeight = CockpitMetrics.DOCK_HEIGHT_DP - (CockpitMetrics.DOCK_VERTICAL_PAD_DP * 2)
        assertTrue("Bottom dock button height ($dockButtonHeight) must be >= 48.dp", dockButtonHeight >= 48.dp)
    }

    @Test
    fun partialObdReadingsNeverProduceBlankOrMisleadingAkbLabels() {
        // Case 1: Only intakeTempC present (coolant, volts, rpm all null)
        val intakeOnly = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            intakeTempC = 22
        )
        assertTrue(intakeOnly.hasLiveReadings)
        assertEquals("22°C", ObdMetricFormatter.formatCompact(intakeOnly, ultraNarrow = false))
        assertEquals("Впуск 22°C", ObdMetricFormatter.formatDetailed(intakeOnly))
        assertEquals("Впуск 22°C", intakeOnly.toNightHighwayObdSlice().detailedText)
        assertEquals("OBD OK", resolveSharedHeaderObdFallback(intakeOnly.toHeaderObdSlice()))
        val (railTop1, railBot1) = ObdMetricFormatter.resolveTeyesRailTexts(null, null, null, hasMil = false)
        assertEquals("OBD", railTop1)
        assertEquals("OK", railBot1)
        assertNotEquals("АКБ", railBot1)

        // Case 2: Only milOn = false present
        val milClear = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            milOn = false
        )
        assertTrue(milClear.hasLiveReadings)
        assertEquals("OBD OK", ObdMetricFormatter.formatCompact(milClear, ultraNarrow = false))
        assertEquals("OBD", ObdMetricFormatter.formatCompact(milClear, ultraNarrow = true))
        assertEquals("OBD OK", ObdMetricFormatter.formatDetailed(milClear))
        assertEquals("OBD OK", resolveSharedHeaderObdFallback(milClear.toHeaderObdSlice()))

        // Case 3: Only MIL fault present (milOn = true, dtcCount = 2)
        val milFault = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            milOn = true,
            dtcCount = 2
        )
        assertEquals("CHK:2", ObdMetricFormatter.formatCompact(milFault, ultraNarrow = false))
        assertEquals("CHECK", ObdMetricFormatter.formatCompact(milFault, ultraNarrow = true))
        assertEquals("CHECK: 2", ObdMetricFormatter.formatDetailed(milFault))
        assertNull("Header chip renders CHECK badge directly when MIL active", resolveSharedHeaderObdFallback(milFault.toHeaderObdSlice()))
        val (railTopMil, railBotMil) = ObdMetricFormatter.resolveTeyesRailTexts(null, null, null, hasMil = true)
        assertEquals("CHECK", railTopMil)
        assertEquals("ЭБУ", railBotMil)

        // Case 4: Only RPM present (never claims "АКБ")
        val (railTopRpm, railBotRpm) = ObdMetricFormatter.resolveTeyesRailTexts(null, null, "900 об", hasMil = false)
        assertEquals("900 об", railTopRpm)
        assertEquals("OBD", railBotRpm)

        // Case 5: Battery only -> properly shows "АКБ"
        val (railTopBatt, railBotBatt) = ObdMetricFormatter.resolveTeyesRailTexts(null, "14.1V", null, hasMil = false)
        assertEquals("14.1V", railTopBatt)
        assertEquals("АКБ", railBotBatt)
    }

    @Test
    fun hostileNumericBoundariesNegativeWindAndDateKeypadNullCallbackSafety() {
        // 1) Long.MAX_VALUE elapsedMs clamps to Int.MAX_VALUE instead of negative Int wraparound
        val hugeElapsedTele = TelemetryState(trip = TripSnapshot(distanceKm = Double.MAX_VALUE, elapsedMs = Long.MAX_VALUE))
        assertEquals(Int.MAX_VALUE, TripMetricFormatter.projectDisplay(hugeElapsedTele).totalMinutes)
        assertEquals(Int.MAX_VALUE, SpeedoMetricFormatter.projectDisplay(hugeElapsedTele, SpeedoSubMetric.TRIP_TIME).tripMins)

        // 2) Double.MAX_VALUE / huge finite / NaN / -0.0 batteryVolts safely handled
        assertNull(ObdMetricFormatter.safeScaledTenths(Double.MAX_VALUE))
        assertNull(ObdMetricFormatter.safeScaledTenths(1e15))
        assertNull(ObdMetricFormatter.safeScaledTenths(Double.NaN))
        assertNull(ObdMetricFormatter.safeScaledTenths(Double.NEGATIVE_INFINITY))
        assertEquals(0, ObdMetricFormatter.safeScaledTenths(-0.0))
        assertEquals(141, ObdMetricFormatter.safeScaledTenths(14.1))
        assertEquals(-125, ObdMetricFormatter.safeScaledTenths(-12.5))

        val hugeVoltsObd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = Double.MAX_VALUE)
        assertNull(hugeVoltsObd.toHeaderObdSlice().batteryTenths)
        assertNull(SpeedoMetricFormatter.projectObdSlice(hugeVoltsObd, SpeedSource.GPS, SpeedoSubMetric.COOLANT_BATTERY).batteryTenths)

        // 3) Negative windKmh clamped to 0 while keeping exact "-1°..7°" range format
        val negWindWeather = WeatherInfo(
            tempC = -10, feelsLikeC = -14, minC = -1, maxC = 7, windKmh = -5, wmoCode = 3,
            conditionRu = "Пасмурно", iconSymbol = "☁", updatedAtMs = 1_000L, humidityPercent = null, pressureMmHg = null
        )
        assertEquals("-1°..7° • Ветер 0 км/ч", WeatherMetricFormatter.formatDetailLine(negWindWeather, WeatherDetailMode.RANGE_AND_WIND, false))
        assertEquals("-1°..7° • 0 км/ч", WeatherMetricFormatter.formatDetailLine(negWindWeather, WeatherDetailMode.RANGE_AND_WIND, true))

        // 4) DATE_DDMMYYYY keypad requires onConfirmDateEpochDay callback to enable Confirm
        val dateSpec = NumericKeypadSpec("ОСАГО", "ДД.ММ.ГГГГ", inputMode = KeypadInputMode.DATE_DDMMYYYY)
        assertFalse(isKeypadInputValid(dateSpec, "15032027", hasDateCallback = false))
        assertTrue(isKeypadInputValid(dateSpec, "15032027", hasDateCallback = true))
        assertFalse(isKeypadInputValid(dateSpec, "31022027", hasDateCallback = true))

        // 5) Snowflake emoji stripping helper
        assertEquals("Гололёд", WeatherMetricFormatter.stripLeadingSnowflake("❄️ Гололёд"))
        assertEquals("Риск льда", WeatherMetricFormatter.stripLeadingSnowflake("❄ Риск льда"))
        assertEquals("Лёд!", WeatherMetricFormatter.stripLeadingSnowflake("Лёд!"))
    }

    @Test
    fun textMuted360x360DayColdSuccessNightBadgesAndWheelOrbDeadzoneContracts() {
        for (isNight in listOf(true, false)) {
            for (wallpaper in listOf(true, false)) {
                for (accentHue in 0 until 360 step 15) {
                    val p = buildLacettiPalette(isNight, wallpaper, accentHue.toFloat(), TextTintMode.CUSTOM_HUE, ((accentHue + 90) % 360).toFloat())
                    val ctx = "night=$isNight wp=$wallpaper a=$accentHue"
                    val elevFlat = if (isNight && wallpaper) Color(0xFF1A2538) else p.cardElevated
                    val softElev = compositeOver(p.accentSoft, elevFlat)
                    assertTrue("textMuted@softElev CR ($ctx)", contrastRatio(p.textMuted, softElev) >= 4.50)

                    if (!isNight) {
                        assertTrue("Day cold@bgDeep CR ($ctx)", contrastRatio(p.cold, p.backgroundDeep) >= 4.50)
                        assertTrue("Day success@bgDeep CR ($ctx)", contrastRatio(p.success, p.backgroundDeep) >= 4.50)
                        val coldBadgeBg = compositeOver(p.cold.copy(alpha = 0.14f), p.cardBg)
                        val successBadgeBg = compositeOver(p.success.copy(alpha = 0.14f), p.cardBg)
                        assertTrue("Day cold@badge CR ($ctx)", contrastRatio(p.cold, coldBadgeBg) >= 4.50)
                        assertTrue("Day success@badge CR ($ctx)", contrastRatio(p.success, successBadgeBg) >= 4.50)
                    } else {
                        assertTrue("Night warning badge CR ($ctx)", contrastRatio(p.warning, NIGHT_SERVICE_WARN_BG) >= 4.50)
                        assertTrue("Night edit danger chip CR ($ctx)", contrastRatio(p.danger, NIGHT_EDIT_DANGER_BG) >= 4.50)
                    }
                }
            }
        }

        // ColorWheelPicker deadzone guards center preview orb taps across single & dual wheel sizes
        for (wheelDp in listOf(78f, 96f, 118f, 146f, 152f)) {
            val geom = computeColorWheelGeometry(wheelDp)
            val deadzoneDp = resolveWheelDeadzoneDp(wheelDp)
            assertTrue("Deadzone ($deadzoneDp) must be >= 0.85 * orbRadius (${geom.orbRadiusDp})", deadzoneDp >= geom.orbRadiusDp * 0.85f)
            assertNull("Tap inside orb at 80% orbRadius must be rejected", resolveWheelAngleHue(50f + geom.orbRadiusDp * 0.80f, 50f, 50f, 50f, deadzoneDp))
        }
    }

    @Test
    fun v304DockContractTeyesDriveLockSwapAndNightHighwayNonGlareToasts() {
        // 1) Normal mode 6-button dock order & highlighting; no BT Audio / no Правка
        val normalDock = resolveBottomDockItems(editMode = false)
        assertEquals(6, normalDock.size)
        assertEquals(listOf("Меню", "Карты", "Музыка", "Радио", "ZLink", "Тема"), normalDock.map { it.label })
        assertTrue(normalDock[0].highlighted)
        assertTrue(normalDock.drop(1).none { it.highlighted || it.primary })

        // 2) Edit mode 3-button bar with exact weights (2f / 1.5f / 1f)
        val editDock = resolveBottomDockItems(editMode = true)
        assertEquals(3, editDock.size)
        assertEquals(listOf("Готово", "Виджеты (S/M/L)", "Тема"), editDock.map { it.label })
        assertEquals(2.0f, editDock[0].weight, 1e-4f)
        assertTrue(editDock[0].primary && editDock[0].highlighted)
        assertEquals(1.5f, editDock[1].weight, 1e-4f)
        assertEquals(1.0f, editDock[2].weight, 1e-4f)
        assertEquals(DashboardAction.ToggleEditMode, editDock[0].action)
        assertEquals(DashboardAction.OpenCustomizer(initialTab = 1), editDock[1].action)
        assertEquals(DashboardAction.OpenCustomizer(initialTab = 0), editDock[2].action)

        // 3) Teyes left-rail 6th tile Drive-Lock in-place swap (zero vertical jump)
        val lockedIdle = resolveTeyesRailEditSlot(driveLockActive = true, editMode = false)
        val lockedEdit = resolveTeyesRailEditSlot(driveLockActive = true, editMode = true)
        assertEquals(lockedIdle, lockedEdit)
        assertEquals(CockpitIcon.STAR_FILLED, lockedIdle.icon)
        assertEquals("Места", lockedIdle.label)
        assertEquals(DashboardAction.OpenSavedPlaces, lockedIdle.action)

        val unlockedIdle = resolveTeyesRailEditSlot(driveLockActive = false, editMode = false)
        assertEquals(CockpitIcon.EDIT_PENCIL, unlockedIdle.icon)
        assertEquals("Правка", unlockedIdle.label)
        assertEquals(DashboardAction.ToggleEditMode, unlockedIdle.action)
        assertFalse(unlockedIdle.highlighted)

        val unlockedEdit = resolveTeyesRailEditSlot(driveLockActive = false, editMode = true)
        assertEquals(CockpitIcon.CHECK, unlockedEdit.icon)
        assertEquals("Ок", unlockedEdit.label)
        assertTrue(unlockedEdit.highlighted)

        // 4) Non-glare dark toast surface over #000000 NightHighwayOverlay even in Day mode + WCAG AA+
        for (isNight in listOf(true, false)) {
            for (forceDark in listOf(false, true)) {
                for (hue in 0 until 360 step 30) {
                    val p = buildLacettiPalette(isNight, true, hue.toFloat(), TextTintMode.CUSTOM_HUE, ((hue + 120) % 360).toFloat())
                    val warmup = resolveWarmupToastColors(p, forceDarkSurface = forceDark)
                    val fatigue = resolveFatigueToastColors(p, forceDarkSurface = forceDark)
                    val ctx = "night=$isNight forceDark=$forceDark hue=$hue"
                    if (forceDark) {
                        assertTrue("Warmup toast over NightHighway must stay dark L<=0.05 ($ctx)", luminance(warmup.bg) <= 0.05)
                        assertTrue("Fatigue toast over NightHighway must stay dark L<=0.05 ($ctx)", luminance(fatigue.bg) <= 0.05)
                    }
                    assertTrue("Warmup accent@bg CR ($ctx)", contrastRatio(warmup.accent, warmup.bg) >= 4.50)
                    assertTrue("Warmup subtitle@bg CR ($ctx)", contrastRatio(warmup.subtitle, warmup.bg) >= 4.50)
                    assertTrue("Warmup dismiss@well CR ($ctx)", contrastRatio(warmup.accent, compositeOver(warmup.accent.copy(alpha = 0.16f), warmup.bg)) >= 4.50)
                    assertTrue("Fatigue accent@bg CR ($ctx)", contrastRatio(fatigue.accent, fatigue.bg) >= 4.50)
                    assertTrue("Fatigue subtitle@bg CR ($ctx)", contrastRatio(fatigue.subtitle, fatigue.bg) >= 4.50)
                    assertTrue("Fatigue snooze@well CR ($ctx)", contrastRatio(fatigue.accent, compositeOver(fatigue.accent.copy(alpha = 0.18f), fatigue.bg)) >= 4.50)
                }
            }
        }
    }

    @Test
    fun routeToHomePlaceValidatesMercatorCoordsAndFallsBackWhenMissingOrInvalid() {
        assertNull(resolveHomePlaceGeoUri(emptyList()))
        assertNull(
            resolveHomePlaceGeoUri(
                listOf(SavedPlace(id = "w", label = "Работа", lat = 55.355, lon = 86.087, icon = SavedPlaceIcon.WORK))
            )
        )
        // Invalid Mercator coordinates on HOME must return null (opening SavedPlacesOverlay)
        assertNull(
            resolveHomePlaceGeoUri(
                listOf(
                    SavedPlace(id = "h1", label = "Дом", lat = Double.NaN, lon = 86.087, icon = SavedPlaceIcon.HOME),
                    SavedPlace(id = "h2", label = "Дом", lat = 89.5, lon = 86.087, icon = SavedPlaceIcon.HOME),
                    SavedPlace(id = "h3", label = "Дом", lat = 55.355, lon = 200.0, icon = SavedPlaceIcon.HOME),
                    SavedPlace(id = "h4", label = "Дом", lat = Double.POSITIVE_INFINITY, lon = 86.0, icon = SavedPlaceIcon.HOME)
                )
            )
        )
        // Skips invalid HOME entry and resolves subsequent valid HOME or valid "дом"
        val validHome = SavedPlace(id = "h-ok", label = "Дом", lat = 55.355, lon = 86.087, icon = SavedPlaceIcon.HOME)
        val uriFromValidHome = resolveHomePlaceGeoUri(
            listOf(SavedPlace(id = "h-bad", label = "Дом", lat = 91.0, lon = 86.0, icon = SavedPlaceIcon.HOME), validHome)
        )
        assertTrue("Valid HOME must produce geo: URI, got $uriFromValidHome", uriFromValidHome != null && uriFromValidHome.startsWith("geo:55.355"))

        val uriFromLabelFallback = resolveHomePlaceGeoUri(
            listOf(
                SavedPlace(id = "h-bad", label = "Битый", lat = Double.NaN, lon = 0.0, icon = SavedPlaceIcon.HOME),
                SavedPlace(id = "p-dom", label = "дом", lat = 55.3549, lon = 86.0873, icon = SavedPlaceIcon.WORK)
            )
        )
        assertTrue("Case-insensitive 'дом' fallback must produce geo: URI, got $uriFromLabelFallback", uriFromLabelFallback != null && uriFromLabelFallback.startsWith("geo:55.3549"))
    }

    @Test
    fun ux102_ux002_and_math011_360HueFocusHaloBadgesVolumeBarAndOledNoticeInvariants() {
        val outerRing = Color(0xFF030509)
        val innerRing = Color(0xFFDCE8F8)
        val nightCriticalBg = Color(0xFF3A1219)
        for (hue in 0 until 360) {
            for (isNight in listOf(true, false)) {
                val p = buildLacettiPalette(isNight, true, hue.toFloat(), TextTintMode.DEFAULT, hue.toFloat())
                val trackBg = if (isNight) p.backgroundDeep else p.cardBg
                val compTrackBorder = compositeOver(p.interactiveControlBorder, trackBg)
                assertTrue("Volume bar border CR >= 4.5 (night=$isNight hue=$hue)", contrastRatio(compTrackBorder, trackBg) >= 4.50)
                assertTrue("Volume bar accentText fill CR >= 4.5 (night=$isNight hue=$hue)", contrastRatio(compositeOver(p.accentText, trackBg), trackBg) >= 4.50)
                assertTrue("Volume bar muted warning fill CR >= 4.5 (night=$isNight hue=$hue)", contrastRatio(compositeOver(p.warning, trackBg), trackBg) >= 4.50)
                if (isNight) {
                    assertTrue("Night CRITICAL DTC / HIGH ice badge >= 4.50 (hue=$hue)", contrastRatio(p.danger, nightCriticalBg) >= 4.50)
                    val auroraPeak = compositeOver(p.accent.copy(alpha = 0.24f), p.background)
                    val cardOverAurora = compositeOver(p.cardBg, auroraPeak)
                    val elevOverAurora = compositeOver(p.cardElevated, auroraPeak)
                    assertTrue("Aurora-composited textMuted >= 4.50 (hue=$hue)", contrastRatio(p.textMuted, compositeOver(p.accentSoft, elevOverAurora)) >= 4.50)
                    assertTrue("interactiveControlBorder@cardOverAurora >= 3.0 (hue=$hue)", contrastRatio(compositeOver(p.interactiveControlBorder, cardOverAurora), cardOverAurora) >= 3.0)
                }
                for (tintMode in TextTintMode.entries) {
                    val tp = buildLacettiPalette(isNight, true, hue.toFloat(), tintMode, hue.toFloat())
                    val oledCols = resolveCockpitNoticeColors(tp, isError = false, forceDarkSurface = true)
                    assertTrue("OLED dark notice bg L <= 0.025 (night=$isNight tint=$tintMode hue=$hue)", luminance(oledCols.bg) <= 0.025)
                    assertTrue("OLED dark notice text CR >= 7.0 (night=$isNight tint=$tintMode hue=$hue)", contrastRatio(compositeOver(oledCols.text, oledCols.bg), oledCols.bg) >= 7.0)
                }
            }
        }
        for (step in 0..100) {
            val l = step / 100.0
            val cOuter = (maxOf(l, luminance(outerRing)) + 0.05) / (minOf(l, luminance(outerRing)) + 0.05)
            val cInner = (maxOf(l, luminance(innerRing)) + 0.05) / (minOf(l, luminance(innerRing)) + 0.05)
            assertTrue("Dual-ring focus halo CR >= 4.06 across L=$l", maxOf(cOuter, cInner) >= 4.06)
        }
    }
}
