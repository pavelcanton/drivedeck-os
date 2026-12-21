package tools.hulauncher.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.applyRadioCustomLabelEdit
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceItemStatus
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.TripCardTier
import tools.hulauncher.ui.components.isHueSwatchSelected
import tools.hulauncher.ui.components.resolveEditBarLayout
import tools.hulauncher.ui.components.resolveWheelPreviewColor
import tools.hulauncher.ui.screens.WidgetPickerTarget
import tools.hulauncher.ui.screens.buildSummaryLine
import tools.hulauncher.ui.screens.formatAmbientHeaderGreeting
import tools.hulauncher.ui.screens.formatPresetKmLabel
import tools.hulauncher.ui.screens.formatRussianAppsCount
import tools.hulauncher.ui.screens.partitionTeyesColumns
import tools.hulauncher.ui.screens.resolveRussianGreeting
import tools.hulauncher.ui.screens.resolveTeyesColumnWeights
import tools.hulauncher.ui.screens.resolveVehicleNameDisposeCommit
import tools.hulauncher.ui.screens.toWidgetPickerTarget
import tools.hulauncher.ui.theme.buildLacettiPalette
import tools.hulauncher.ui.theme.highContrastOnColor
import tools.hulauncher.ui.theme.hsvColor
import tools.hulauncher.ui.theme.wcagContrastRatio

class ThemeAndScreenHelpersInteractionsTest {

    private fun compositeOverOpaque(fg: Color, bg: Color): Color {
        val a = fg.alpha
        val inv = 1f - a
        return Color(
            red = fg.red * a + bg.red * inv,
            green = fg.green * a + bg.green * inv,
            blue = fg.blue * a + bg.blue * inv,
            alpha = 1f
        )
    }

    // =========================================================================
    // Group 1: LacettiTheme color primitives (5 tests)
    // =========================================================================

    @Test
    fun hsvColorNominalPrimaryHuesAndComponentAccuracy() {
        val red = hsvColor(0f, 1f, 1f)
        assertEquals(1f, red.red, 1e-3f)
        assertEquals(0f, red.green, 1e-3f)
        assertEquals(0f, red.blue, 1e-3f)
        assertEquals(1f, red.alpha, 1e-3f)

        val green = hsvColor(120f, 1f, 1f)
        assertEquals(0f, green.red, 1e-3f)
        assertEquals(1f, green.green, 1e-3f)
        assertEquals(0f, green.blue, 1e-3f)

        val blue = hsvColor(240f, 1f, 1f, 0.5f)
        assertEquals(0f, blue.red, 1e-3f)
        assertEquals(0f, blue.green, 1e-3f)
        assertEquals(1f, blue.blue, 1e-3f)
        assertEquals(128f / 255f, blue.alpha, 1e-5f)

        assertEquals(Color.White, hsvColor(45f, 0f, 1f))
        assertEquals(Color.Black, hsvColor(180f, 1f, 0f))
    }

    @Test
    fun hsvColorHueWrappingBoundariesAndChannelClamping() {
        assertEquals(hsvColor(0f, 0.8f, 0.9f), hsvColor(360f, 0.8f, 0.9f))
        assertEquals(hsvColor(0f, 0.8f, 0.9f), hsvColor(720f, 0.8f, 0.9f))
        assertEquals(hsvColor(0f, 0.8f, 0.9f), hsvColor(-360f, 0.8f, 0.9f))
        assertEquals(hsvColor(0f, 0.8f, 0.9f), hsvColor(-0.0f, 0.8f, 0.9f))
        assertEquals(hsvColor(330f, 0.8f, 0.9f), hsvColor(-30f, 0.8f, 0.9f))
        assertEquals(hsvColor(60f, 0.8f, 0.9f), hsvColor(420f, 0.8f, 0.9f))

        // Out-of-range saturation/value/alpha clamped to [0, 1]
        assertEquals(hsvColor(200f, 0f, 0f, 0f), hsvColor(200f, -0.5f, -1f, -2f))
        assertEquals(hsvColor(200f, 1f, 1f, 1f), hsvColor(200f, 2.5f, 5f, 3f))
    }

    @Test
    fun hsvColorNonFiniteInputsSanitizeSafelyToFallbackDefaults() {
        val expectedFallback = hsvColor(205f, 0.8f, 0.9f, 1f)
        assertEquals(expectedFallback, hsvColor(Float.NaN, Float.NaN, Float.NaN, Float.NaN))
        assertEquals(
            expectedFallback,
            hsvColor(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        )
    }

    @Test
    fun wcagContrastRatioBoundsSymmetryAndHighContrastOnColorChoice() {
        assertEquals(21.0f, wcagContrastRatio(Color.Black, Color.White), 0.01f)
        assertEquals(21.0f, wcagContrastRatio(Color.White, Color.Black), 0.01f)
        assertEquals(1.0f, wcagContrastRatio(Color(0xFF1A2538), Color(0xFF1A2538)), 1e-4f)

        assertEquals(Color(0xFF030509), highContrastOnColor(Color.White))
        assertEquals(Color(0xFF030509), highContrastOnColor(hsvColor(60f, 0.9f, 0.95f)))
        assertEquals(Color.White, highContrastOnColor(Color.Black))
        assertEquals(Color.White, highContrastOnColor(Color(0xFF0B1324)))
    }

    @Test
    fun themeColorPrimitivesDeterminismAcrossFullHueSweep() {
        for (hue in 0 until 360 step 10) {
            val c1 = hsvColor(hue.toFloat(), 0.85f, 0.95f)
            val c2 = hsvColor(hue.toFloat(), 0.85f, 0.95f)
            assertEquals(c1, c2)
            val onC = highContrastOnColor(c1)
            val crForward = wcagContrastRatio(c1, onC)
            val crReverse = wcagContrastRatio(onC, c1)
            assertEquals("Symmetry at $hue°", crForward, crReverse, 1e-4f)
            assertTrue("Contrast >= 4.5 at $hue°: $crForward", crForward >= 4.5f)
        }
    }

    // =========================================================================
    // Group 2: LacettiTheme buildLacettiPalette (5 tests)
    // =========================================================================

    @Test
    fun buildLacettiPaletteDayNightAndOledWallpaperSurfaceRegimes() {
        val oledNight = buildLacettiPalette(true, false, 205f, TextTintMode.DEFAULT, 195f)
        assertEquals(Color(0xFF000000), oledNight.background)
        assertEquals(Color(0xFF000000), oledNight.backgroundDeep)
        assertTrue(oledNight.isNight && !oledNight.wallpaperEnabled)

        val wpNight = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
        assertEquals(Color(0xFF080D16), wpNight.background)
        assertEquals(Color(0xFF04070D), wpNight.backgroundDeep)
        assertTrue(wpNight.cardBg.alpha < 1f)

        val matteDay = buildLacettiPalette(false, false, 205f, TextTintMode.DEFAULT, 195f)
        assertEquals(Color(0xFFE2EAF4), matteDay.background)
        assertEquals(Color(0xFFFFFFFF), matteDay.cardBg)
        assertTrue("Matte Day card separation >= 1.21", wcagContrastRatio(matteDay.cardBg, matteDay.background) >= 1.21f)

        val wpDay = buildLacettiPalette(false, true, 205f, TextTintMode.DEFAULT, 195f)
        assertEquals(Color(0xFFDDE6F2), wpDay.background)
        assertEquals(Color(0xFFD2DFEE), wpDay.backgroundDeep)
        assertTrue("Aurora Day card separation >= 1.24", wcagContrastRatio(wpDay.cardBg, wpDay.background) >= 1.24f)
    }

    @Test
    fun buildLacettiPaletteWcagAaLegibilityAcrossAllModesAndCardSurfaces() {
        val sampleHues = listOf(0f, 45f, 60f, 120f, 180f, 205f, 240f, 270f, 300f, 330f)
        for (isNight in listOf(true, false)) {
            for (wallpaper in listOf(true, false)) {
                for (mode in TextTintMode.entries) {
                    for (hue in sampleHues) {
                        val p = buildLacettiPalette(isNight, wallpaper, hue, mode, hue)
                        val cardFlat = if (isNight && wallpaper) Color(0xFF111927) else p.cardBg
                        val elevFlat = if (isNight && wallpaper) Color(0xFF1A2538) else p.cardElevated
                        val softElev = compositeOverOpaque(p.accentSoft, elevFlat)
                        for (surf in listOf(p.background, p.backgroundDeep, cardFlat, elevFlat, softElev)) {
                            assertTrue("textHero CR", wcagContrastRatio(p.textHero, surf) >= 4.5f)
                            assertTrue("textPrimary CR", wcagContrastRatio(p.textPrimary, surf) >= 4.5f)
                            assertTrue("textSecondary CR", wcagContrastRatio(p.textSecondary, surf) >= 4.5f)
                            assertTrue("accentText CR", wcagContrastRatio(p.accentText, surf) >= 4.5f)
                        }
                        assertTrue("textMuted CR", wcagContrastRatio(p.textMuted, elevFlat) >= 4.5f)
                        assertTrue("onAccent CR", wcagContrastRatio(p.accent, p.onAccent) >= 4.5f)
                        assertTrue("onDanger CR", wcagContrastRatio(p.danger, p.onDanger) >= 4.5f)
                    }
                }
            }
        }
    }

    @Test
    fun buildLacettiPaletteNonFiniteAndExtremeHueSanitization() {
        for (isNight in listOf(true, false)) {
            val nanPalette = buildLacettiPalette(isNight, true, Float.NaN, TextTintMode.CUSTOM_HUE, Float.POSITIVE_INFINITY)
            val expectedAccent = hsvColor(205f, if (isNight) 0.78f else 0.84f, if (isNight) 0.96f else 0.72f)
            assertEquals(expectedAccent, nanPalette.accent)
            val cardFlat = if (isNight) Color(0xFF111927) else nanPalette.cardBg
            assertTrue(wcagContrastRatio(nanPalette.accent, nanPalette.onAccent) >= 4.5f)
            assertTrue(wcagContrastRatio(nanPalette.textHero, cardFlat) >= 4.5f)
            assertTrue(wcagContrastRatio(nanPalette.textPrimary, cardFlat) >= 4.5f)
            assertTrue(wcagContrastRatio(nanPalette.accentText, cardFlat) >= 4.5f)

            val negWrap = buildLacettiPalette(isNight, true, -720f, TextTintMode.CUSTOM_HUE, 1080f)
            val zeroHue = buildLacettiPalette(isNight, true, 0f, TextTintMode.CUSTOM_HUE, 0f)
            assertEquals(zeroHue, negWrap)
        }
    }

    @Test
    fun buildLacettiPaletteDayNightAndCrossHueCustomTextTransitionSequence() {
        val crossPairs = listOf(60f to 240f, 240f to 0f, 120f to 300f, 0f to 180f)
        for ((accentHue, textHue) in crossPairs) {
            val day = buildLacettiPalette(false, true, accentHue, TextTintMode.CUSTOM_HUE, textHue)
            val night = buildLacettiPalette(true, true, accentHue, TextTintMode.CUSTOM_HUE, textHue)
            val oled = buildLacettiPalette(true, false, accentHue, TextTintMode.CUSTOM_HUE, textHue)

            val daySoft = compositeOverOpaque(day.accentSoft, day.cardElevated)
            val nightSoft = compositeOverOpaque(night.accentSoft, Color(0xFF1A2538))
            val oledSoft = compositeOverOpaque(oled.accentSoft, oled.cardElevated)

            assertTrue(wcagContrastRatio(day.textHero, daySoft) >= 4.5f)
            assertTrue(wcagContrastRatio(day.textSecondary, daySoft) >= 4.5f)
            assertTrue(wcagContrastRatio(night.textHero, nightSoft) >= 4.5f)
            assertTrue(wcagContrastRatio(oled.textPrimary, oledSoft) >= 4.5f)
        }
    }

    @Test
    fun buildLacettiPalettePureDeterminismAndHueWrapEquivalence() {
        val p1 = buildLacettiPalette(true, true, 205f, TextTintMode.CUSTOM_HUE, 195f)
        val p2 = buildLacettiPalette(true, true, 565f, TextTintMode.CUSTOM_HUE, -165f)
        assertEquals(p1, p2)
    }

    // =========================================================================
    // Group 3: Layout geometry helpers (5 tests)
    // =========================================================================

    @Test
    fun resolveEditBarLayoutAllFourRegimesAndExactBreakpointBoundaries() {
        // height < 68 && width >= 132 -> ULTRA_SLIM
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(132f, 67.9f))
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(300f, 50f))
        // width < 132 with height < 68 falls through to SPLIT_TOP_BOTTOM
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(131.9f, 67.9f))
        // height >= 68: width < 142 -> SPLIT_TOP_BOTTOM
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(141.9f, 68f))
        // 142 <= width < 218 -> COMPACT_HEADER
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(142f, 68f))
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(217.9f, 120f))
        // width >= 218 -> HEADER_WITH_TITLE
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, resolveEditBarLayout(218f, 68f))
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, resolveEditBarLayout(420f, 200f))
    }

    @Test
    fun tripCardTierFromDpAllFlagsAndExactWidthHeightThresholds() {
        val tiny = TripCardTier.fromDp(154.9f, 94.9f)
        assertTrue(tiny.compact && tiny.veryCompact && tiny.ultraNarrow && tiny.narrowTitle && tiny.narrowOdo && tiny.narrowAlertStrip && tiny.narrowHeaderWithLiveObd)
        assertFalse(tiny.canShowObdStrip || tiny.largeObdStrip || tiny.showModePills)
        assertEquals(0, tiny.obdWidthBucket)

        val mid = TripCardTier.fromDp(214.9f, 118f)
        assertTrue(mid.compact && !mid.veryCompact && mid.canShowObdStrip && !mid.largeObdStrip && mid.showModePills && mid.ultraNarrow)
        assertEquals(1, mid.obdWidthBucket)

        val bucket2 = TripCardTier.fromDp(264.9f, 136f)
        assertFalse(bucket2.compact || bucket2.ultraNarrow || bucket2.narrowTitle || bucket2.narrowOdo || bucket2.narrowAlertStrip || bucket2.narrowHeaderWithLiveObd)
        assertTrue(bucket2.largeObdStrip && bucket2.canShowObdStrip && bucket2.showModePills)
        assertEquals(2, bucket2.obdWidthBucket)

        val wide = TripCardTier.fromDp(265f, 140f)
        assertEquals(3, wide.obdWidthBucket)
        assertTrue(wide.largeObdStrip)
    }

    @Test
    fun partitionTeyesColumnsAllCounts0Through10AndOrderConservation() {
        val allTen = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)
        val expected = mapOf(
            0 to (0 to 0),
            1 to (1 to 0),
            2 to (1 to 1),
            3 to (1 to 2),
            4 to (2 to 2),
            5 to (3 to 2),
            6 to (3 to 3),
            7 to (3 to 4),
            8 to (3 to 5),
            9 to (3 to 6),
            10 to (3 to 7)
        )
        for ((n, exp) in expected) {
            val subset = allTen.take(n)
            val (left, right) = partitionTeyesColumns(subset)
            assertEquals("Split mismatch for $n", exp, left.size to right.size)
            assertEquals("Order must be preserved for $n", subset, left + right)
        }
    }

    @Test
    fun resolveTeyesColumnWeightsAndZeroNegativeDpResilience() {
        assertEquals(0f to 1f, resolveTeyesColumnWeights(0, 3))
        assertEquals(0f to 1f, resolveTeyesColumnWeights(-2, 3))
        assertEquals(1f to 0f, resolveTeyesColumnWeights(3, 0))
        assertEquals(1f to 0f, resolveTeyesColumnWeights(3, -1))
        assertEquals(0.44f to 0.56f, resolveTeyesColumnWeights(3, 3))
        assertEquals(0.38f to 0.62f, resolveTeyesColumnWeights(3, 4))
        assertEquals(0.38f to 0.62f, resolveTeyesColumnWeights(3, 7))

        // Zero and negative dp inputs never crash (h < 46dp falls back to ULTRA_SLIM per UX-003)
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(0f, 0f))
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(-50f, -20f))
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(100f, 50f))
        val negTier = TripCardTier.fromDp(-10f, -10f)
        assertTrue(negTier.compact && negTier.veryCompact && negTier.ultraNarrow)
        assertEquals(0, negTier.obdWidthBucket)
    }

    @Test
    fun layoutGeometryHelpersPureDeterminismAndPhysicalWeightSum() {
        for (left in 1..3) {
            for (right in 1..7) {
                val (lw, rw) = resolveTeyesColumnWeights(left, right)
                assertEquals(1.0f, lw + rw, 1e-5f)
                assertEquals(lw to rw, resolveTeyesColumnWeights(left, right))
            }
        }
        assertEquals(resolveEditBarLayout(220f, 90f), resolveEditBarLayout(220f, 90f))
        assertEquals(TripCardTier.fromDp(240f, 120f), TripCardTier.fromDp(240f, 120f))
    }

    // =========================================================================
    // Group 4: Russian formatting helpers (5 tests)
    // =========================================================================

    @Test
    fun formatRussianAppsCountFullSlavicPluralizationRules() {
        val cases = mapOf(
            0 to "0 программ",
            1 to "1 программа",
            2 to "2 программы",
            3 to "3 программы",
            4 to "4 программы",
            5 to "5 программ",
            10 to "10 программ",
            11 to "11 программ",
            12 to "12 программ",
            13 to "13 программ",
            14 to "14 программ",
            15 to "15 программ",
            20 to "20 программ",
            21 to "21 программа",
            22 to "22 программы",
            24 to "24 программы",
            25 to "25 программ",
            101 to "101 программа",
            102 to "102 программы",
            111 to "111 программ",
            112 to "112 программ",
            114 to "114 программ",
            121 to "121 программа"
        )
        for ((count, expected) in cases) {
            assertEquals("Pluralization mismatch for $count", expected, formatRussianAppsCount(count))
        }
    }

    @Test
    fun formatRussianAppsCountNegativeAndLargeValuesResilience() {
        assertEquals("-1 программ", formatRussianAppsCount(-1))
        assertEquals("-11 программ", formatRussianAppsCount(-11))
        assertEquals("1000 программ", formatRussianAppsCount(1000))
        assertEquals("1001 программа", formatRussianAppsCount(1001))
        assertEquals("1014 программ", formatRussianAppsCount(1014))
        assertEquals("1022 программы", formatRussianAppsCount(1022))
    }

    @Test
    fun formatPresetKmLabelWholeAndFractionalThousandsBoundaries() {
        assertEquals("5к", formatPresetKmLabel(5_000))
        assertEquals("7.5к", formatPresetKmLabel(7_500))
        assertEquals("10к", formatPresetKmLabel(10_000))
        assertEquals("15к", formatPresetKmLabel(15_000))
        assertEquals("30к", formatPresetKmLabel(30_000))
        assertEquals("60к", formatPresetKmLabel(60_000))
        assertEquals("1.2к", formatPresetKmLabel(1_200))
        assertEquals("0к", formatPresetKmLabel(0))
        assertEquals("0.5к", formatPresetKmLabel(500))
    }

    @Test
    fun buildSummaryLineOilHoursRemainingAndOverdueBranches() {
        val oilItem = MaintenanceItemStatus(
            kind = MaintenanceItemKind.OIL,
            doneKm = 3_200.0,
            remainingKm = 4_300.0,
            intervalKm = 7_500,
            doneHours = 120.4,
            remainingHours = 129.6,
            intervalHours = 250,
            progressFraction = 0.48f,
            alertLevel = ServiceAlertLevel.OK
        )
        assertEquals(
            "Одометр: 158 200 км • Масло: 3 200 / 7 500 км • 120 / 250 мч",
            buildSummaryLine("158 200", oilItem, "3 200", "7 500")
        )

        val grmRemaining = MaintenanceItemStatus(
            kind = MaintenanceItemKind.GRM,
            doneKm = 42_000.0,
            remainingKm = 18_000.0,
            intervalKm = 60_000,
            progressFraction = 0.7f,
            alertLevel = ServiceAlertLevel.OK
        )
        assertEquals(
            "Одометр: 158 200 км • ГРМ: 42 000 / 60 000 км • ост. 18 000 км",
            buildSummaryLine("158 200", grmRemaining, "42 000", "60 000")
        )

        val plugsOverdue = MaintenanceItemStatus(
            kind = MaintenanceItemKind.PLUGS_FILTERS,
            doneKm = 31_250.0,
            remainingKm = -1_250.0,
            intervalKm = 30_000,
            progressFraction = 1f,
            alertLevel = ServiceAlertLevel.OVERDUE
        )
        assertEquals(
            "Одометр: 158 200 км • Свечи: 31 250 / 30 000 км • просрочено (+1 250 км)",
            buildSummaryLine("158 200", plugsOverdue, "31 250", "30 000")
        )

        val brakeZero = MaintenanceItemStatus(
            kind = MaintenanceItemKind.BRAKE_FLUID,
            doneKm = 40_000.0,
            remainingKm = 0.0,
            intervalKm = 40_000,
            progressFraction = 1f,
            alertLevel = ServiceAlertLevel.OVERDUE
        )
        assertEquals(
            "Одометр: 158 200 км • Торм.ж: 40 000 / 40 000 км • просрочено (+0 км)",
            buildSummaryLine("158 200", brakeZero, "40 000", "40 000")
        )
    }

    @Test
    fun buildSummaryLineNonFiniteDoneHoursSafetyAndDeterminism() {
        for (badHours in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -12.5)) {
            val item = MaintenanceItemStatus(
                kind = MaintenanceItemKind.OIL,
                doneKm = 1_000.0,
                remainingKm = 6_500.0,
                intervalKm = 7_500,
                doneHours = badHours,
                remainingHours = 250.0,
                intervalHours = 250,
                progressFraction = 0.13f,
                alertLevel = ServiceAlertLevel.OK
            )
            val line = buildSummaryLine("158 000", item, "1 000", "7 500")
            assertEquals("Одометр: 158 000 км • Масло: 1 000 / 7 500 км • 0 / 250 мч", line)
            assertEquals(line, buildSummaryLine("158 000", item, "1 000", "7 500"))
        }
    }

    // =========================================================================
    // Group 5: Screen helpers (toWidgetPickerTarget & resolveRussianGreeting) (5 tests)
    // =========================================================================

    @Test
    fun toWidgetPickerTargetMapsExactFiveCustomizableAndFiveNonCustomizableTypes() {
        assertEquals(WidgetPickerTarget.ObdGauges(0), WidgetType.OBD_GAUGES.toWidgetPickerTarget())
        assertEquals(WidgetPickerTarget.TripComputer(0, 0), WidgetType.TRIP_COMPUTER.toWidgetPickerTarget())
        assertEquals(WidgetPickerTarget.Speedometer, WidgetType.SPEEDOMETER.toWidgetPickerTarget())
        assertEquals(WidgetPickerTarget.QuickActions(0), WidgetType.QUICK_ACTIONS.toWidgetPickerTarget())
        assertEquals(WidgetPickerTarget.Weather, WidgetType.WEATHER.toWidgetPickerTarget())

        val nonCustomizable = listOf(
            WidgetType.MAP_3D,
            WidgetType.MEDIA,
            WidgetType.RADIO,
            WidgetType.PINNED_APPS,
            WidgetType.THIRD_PARTY_WIDGET
        )
        for (type in nonCustomizable) {
            assertNull("${type.name} must not map to WidgetPickerTarget", type.toWidgetPickerTarget())
        }
    }

    @Test
    fun resolveRussianGreetingAllFourTimePeriodsBlankVsCustomVehicleName() {
        assertEquals("Доброе утро • Хорошей дороги", resolveRussianGreeting(8, isNight = false))
        assertEquals("Добрый день • Хорошей дороги", resolveRussianGreeting(14, isNight = false))
        assertEquals("Добрый вечер • Хорошей дороги", resolveRussianGreeting(20, isNight = true))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(2, isNight = true))

        assertEquals("Доброе утро • Chevrolet Lacetti", resolveRussianGreeting(8, isNight = false, vehicleName = "Chevrolet Lacetti"))
        assertEquals("Добрый день • Chevrolet Lacetti", resolveRussianGreeting(14, isNight = false, vehicleName = "Chevrolet Lacetti"))
        assertEquals("Добрый вечер • Chevrolet Lacetti", resolveRussianGreeting(20, isNight = true, vehicleName = "Chevrolet Lacetti"))
        assertEquals("Ночной режим • Chevrolet Lacetti", resolveRussianGreeting(2, isNight = true, vehicleName = "Chevrolet Lacetti"))
    }

    @Test
    fun resolveRussianGreetingExactHourTransitionBoundariesAndHour16NightRule() {
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(0, isNight = true))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(4, isNight = false))
        assertEquals("Доброе утро • Хорошей дороги", resolveRussianGreeting(5, isNight = true))
        assertEquals("Доброе утро • Хорошей дороги", resolveRussianGreeting(11, isNight = false))
        assertEquals("Добрый день • Хорошей дороги", resolveRussianGreeting(12, isNight = false))
        assertEquals("Добрый день • Хорошей дороги", resolveRussianGreeting(15, isNight = true))
        // Hour 16 switches dynamically with Siberian winter sunset / CAN headlights
        assertEquals("Добрый день • Хорошей дороги", resolveRussianGreeting(16, isNight = false))
        assertEquals("Добрый вечер • Хорошей дороги", resolveRussianGreeting(16, isNight = true))
        assertEquals("Добрый вечер • Хорошей дороги", resolveRussianGreeting(17, isNight = false))
        assertEquals("Добрый вечер • Хорошей дороги", resolveRussianGreeting(22, isNight = false))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(23, isNight = false))
    }

    @Test
    fun resolveRussianGreetingSanitizesHostileControlCharsLongNamesAndInvalidHours() {
        assertEquals(
            "Доброе утро • Хорошей дороги",
            resolveRussianGreeting(9, isNight = false, vehicleName = " \t\n\r\u0000 ")
        )
        assertEquals(
            "Добрый день • Lacetti J200",
            resolveRussianGreeting(13, isNight = false, vehicleName = "  Lacetti\n\t  J200  ")
        )
        val longName = "A".repeat(40)
        val expectedTrunc = "A".repeat(LauncherPrefs.MAX_VEHICLE_NAME_LEN)
        assertEquals(
            "Добрый вечер • $expectedTrunc",
            resolveRussianGreeting(19, isNight = true, vehicleName = longName)
        )
        // Invalid hours (-1, 24, 99) safely fall through to night greeting
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(-1, isNight = false))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(24, isNight = false))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(99, isNight = false))
    }

    @Test
    fun screenHelpersDeterminismAndVehicleNameSanitizationIdempotency() {
        val rawNames = listOf("", "  Лачетти 1.6  ", "Car\t\nModel", "X".repeat(30))
        for (raw in rawNames) {
            val sanitized = LauncherPrefs.sanitizeVehicleName(raw)
            for (hour in listOf(3, 8, 16, 20)) {
                val g1 = resolveRussianGreeting(hour, isNight = true, vehicleName = raw)
                val g2 = resolveRussianGreeting(hour, isNight = true, vehicleName = sanitized)
                assertEquals("Sanitization idempotency for '$raw' at $hour", g1, g2)
            }
        }
        for (type in WidgetType.entries) {
            assertEquals(type.toWidgetPickerTarget(), type.toWidgetPickerTarget())
        }
    }

    // =========================================================================
    // Group 6: Pass-2 UI2-1 / UI2-4 / UI2-10 / UI2-13 Contract Tests (T-3, T-4)
    // =========================================================================

    @Test
    fun applyRadioCustomLabelEditLruEvictionRecencyRefreshInvalidGuardAndClear() {
        var map = emptyMap<Int, String>()
        for (i in 0 until KemerovoFmDirectory.MAX_CUSTOM_LABELS) {
            map = applyRadioCustomLabelEdit(map, 880 + i, "Ст$i")
        }
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, map.size)

        // Invalid out-of-band frequencies NEVER evict valid labels
        val afterInvalidLow = applyRadioCustomLabelEdit(map, 500, "Плох")
        val afterInvalidHigh = applyRadioCustomLabelEdit(map, 1081, "Плох")
        assertEquals(map, afterInvalidLow)
        assertEquals(map, afterInvalidHigh)

        // Updating oldest entry (880) refreshes its recency to the tail
        val refreshed = applyRadioCustomLabelEdit(map, 880, "Драйв")
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, refreshed.size)
        assertEquals("Драйв", refreshed[880])
        assertEquals(881, refreshed.keys.first())
        assertEquals(880, refreshed.keys.last())

        // Adding 17th frequency (1053) evicts 881 (now oldest), retaining refreshed 880 AND new 1053
        val after17th = applyRadioCustomLabelEdit(refreshed, 1053, "Рок")
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, after17th.size)
        assertFalse("Oldest unrefreshed key 881 must be evicted", after17th.containsKey(881))
        assertEquals("Драйв", after17th[880])
        assertEquals("Рок", after17th[1053])
        assertEquals(1053, after17th.keys.last())

        // Clearing removes key without disturbing other entries
        val afterClear = applyRadioCustomLabelEdit(after17th, 1053, "   ")
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS - 1, afterClear.size)
        assertFalse(afterClear.containsKey(1053))
        assertEquals("Драйв", afterClear[880])
    }

    @Test
    fun resolveVehicleNameDisposeCommitClearThenDisposeReturnsNull() {
        // User types "Bad", taps Clear (sets draft="" and lastCommitted=""), then onDispose runs -> null!
        assertNull(resolveVehicleNameDisposeCommit(draft = "", lastCommitted = ""))
        assertNull(resolveVehicleNameDisposeCommit(draft = "  Lacetti  ", lastCommitted = "Lacetti"))
        assertEquals("Lacetti 1.6", resolveVehicleNameDisposeCommit(draft = "  Lacetti 1.6 ", lastCommitted = "Lacetti"))
        assertEquals("", resolveVehicleNameDisposeCommit(draft = "   ", lastCommitted = "Lacetti"))
    }

    @Test
    fun formatAmbientHeaderGreetingFixesMidnightDayModeContradiction() {
        val midnightNamed = resolveRussianGreeting(hour = 1, isNight = false, vehicleName = "Lacetti")
        assertEquals("Доброй ночи • Lacetti", formatAmbientHeaderGreeting(midnightNamed, isNight = false))
        assertFalse(formatAmbientHeaderGreeting(midnightNamed, isNight = false).contains("Ночной режим"))

        val midnightNeutral = resolveRussianGreeting(hour = 3, isNight = false, vehicleName = "")
        assertEquals("Доброй ночи • Будьте внимательны", formatAmbientHeaderGreeting(midnightNeutral, isNight = false))

        // Night mode keeps "Ночной режим", daytime greetings remain untouched
        assertEquals("Ночной режим • Lacetti", formatAmbientHeaderGreeting(midnightNamed, isNight = true))
        assertEquals("Доброе утро • Lacetti", formatAmbientHeaderGreeting("Доброе утро • Lacetti", isNight = false))
    }

    @Test
    fun colorWheelPreviewMatchesPaletteAccentDayAndNightAndTightensSwatchPrecision() {
        for (isNight in listOf(true, false)) {
            for (hue in 0 until 360 step 15) {
                val expected = buildLacettiPalette(isNight, true, hue.toFloat(), TextTintMode.DEFAULT, 195f).accent
                val preview = resolveWheelPreviewColor(hue.toFloat(), isNight)
                assertEquals("Red parity night=$isNight hue=$hue", expected.red, preview.red, 0.005f)
                assertEquals("Green parity night=$isNight hue=$hue", expected.green, preview.green, 0.005f)
                assertEquals("Blue parity night=$isNight hue=$hue", expected.blue, preview.blue, 0.005f)
            }
        }
        assertTrue(isHueSwatchSelected(205f, 205f))
        assertTrue(isHueSwatchSelected(209.9f, 205f))
        assertFalse("5° delta must NOT match swatch", isHueSwatchSelected(210f, 205f))
        assertFalse("7° drift (205° vs 198°) must NOT false-match", isHueSwatchSelected(205f, 198f))
        assertTrue("Wrap-around 358° vs 2° (4° dist) must match", isHueSwatchSelected(358f, 2f))
        assertFalse("Wrap-around 357° vs 3° (6° dist) must NOT match", isHueSwatchSelected(357f, 3f))
    }
}
