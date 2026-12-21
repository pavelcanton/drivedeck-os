package tools.hulauncher.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.SpeedoDisplay
import tools.hulauncher.ui.components.SpeedoObdSlice
import tools.hulauncher.ui.components.TripCardTier
import tools.hulauncher.ui.components.TripDisplay
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.SpeedoMetricFormatter
import tools.hulauncher.ui.components.TripMetricFormatter
import tools.hulauncher.ui.components.WeatherMetricFormatter
import tools.hulauncher.ui.components.resolveEditBarLayout
import tools.hulauncher.ui.screens.DIM_HINT_COLOR
import tools.hulauncher.ui.screens.DIM_PILL_BG
import tools.hulauncher.ui.screens.DIM_SUBTLE_COLOR
import tools.hulauncher.ui.screens.WidgetPickerTarget
import tools.hulauncher.ui.screens.partitionTeyesColumns
import tools.hulauncher.ui.screens.resolveTeyesColumnWeights
import tools.hulauncher.ui.screens.toWidgetPickerTarget
import tools.hulauncher.ui.theme.buildLacettiPalette
import tools.hulauncher.ui.theme.highContrastOnColor
import tools.hulauncher.ui.theme.hsvColor
import tools.hulauncher.ui.theme.wcagContrastRatio
import kotlin.math.abs
import kotlin.math.pow
import kotlin.random.Random

/**
 * Independent hard-oracle test suite for:
 * 1) WCAG 2.1 relative luminance & contrast ratios (independent Double sRGB linearization,
 *    full 360° hue sweeps × Day/Night × wallpaper × all TextTintModes + cross-hue CUSTOM_HUE matrix);
 * 2) Algebraic slot, smart-swap, permutation, involution, and lossless codec invariants across
 *    500 seeded fuzz sequences;
 * 3) Layout partitioning, EditBar/TripCardTier geometry, demand-driven PIDs, speed fallback & formatters.
 */
class WidgetLayoutConfigTest {

    // --- Independent WCAG 2.1 Double-precision oracle (zero calls into production wcagContrastRatio) ---
    private fun srgbLinearize(channel: Double): Double =
        if (channel <= 0.03928) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

    private fun independentLuminance(c: Color): Double =
        0.2126 * srgbLinearize(c.red.toDouble()) +
            0.7152 * srgbLinearize(c.green.toDouble()) +
            0.0722 * srgbLinearize(c.blue.toDouble())

    private fun independentWcagCr(a: Color, b: Color): Double {
        val l1 = independentLuminance(a)
        val l2 = independentLuminance(b)
        val hi = maxOf(l1, l2)
        val lo = minOf(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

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

    private fun independentHsvToRgb(hueDeg: Double, s: Double, v: Double): Triple<Double, Double, Double> {
        val h = ((hueDeg % 360.0) + 360.0) % 360.0
        val c = v * s
        val x = c * (1.0 - abs(((h / 60.0) % 2.0) - 1.0))
        val m = v - c
        val (r1, g1, b1) = when {
            h < 60.0 -> Triple(c, x, 0.0)
            h < 120.0 -> Triple(x, c, 0.0)
            h < 180.0 -> Triple(0.0, c, x)
            h < 240.0 -> Triple(0.0, x, c)
            h < 300.0 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        return Triple(r1 + m, g1 + m, b1 + m)
    }

    @Test
    fun independentWcag21OracleSweepsAll360HuesAcrossDayNightWallpaperAndAllTextTintModes() {
        // Cross-check production wcagContrastRatio & hsvColor against independent Double math across all 360°
        assertEquals(21.0, independentWcagCr(Color.Black, Color.White), 1e-6)
        assertEquals(21.0f, wcagContrastRatio(Color.Black, Color.White), 0.01f)
        assertEquals(1.0f, wcagContrastRatio(Color(0xFF1A2538), Color(0xFF1A2538)), 1e-4f)
        assertEquals(Color(0xFF030509), highContrastOnColor(Color.White))
        assertEquals(Color.White, highContrastOnColor(Color.Black))

        for (hue in 0 until 360) {
            val h = hue.toFloat()
            val c = hsvColor(h, 0.85f, 0.96f)
            val (er, eg, eb) = independentHsvToRgb(hue.toDouble(), 0.85, 0.96)
            assertEquals("HSV red at $hue°", er, c.red.toDouble(), 0.005)
            assertEquals("HSV green at $hue°", eg, c.green.toDouble(), 0.005)
            assertEquals("HSV blue at $hue°", eb, c.blue.toDouble(), 0.005)

            // Production wcagContrastRatio agrees with independent WCAG 2.1 equation and is symmetric
            val onOrb = highContrastOnColor(c)
            val indCr = independentWcagCr(c, onOrb)
            val prodCr = wcagContrastRatio(c, onOrb).toDouble()
            assertEquals("wcagContrastRatio symmetry at $hue°", prodCr, wcagContrastRatio(onOrb, c).toDouble(), 1e-4)
            assertEquals("Production vs independent WCAG CR drift at $hue°", indCr, prodCr, 0.05)
            assertTrue("ColorWheelPicker orb contrast < 4.50 at $hue°: $indCr", indCr >= 4.50)

            // Full Day/Night × Wallpaper/OLED × all 3 TextTintMode sweep
            for (isNight in listOf(true, false)) {
                for (wallpaper in listOf(true, false)) {
                    for (mode in TextTintMode.entries) {
                        val p = buildLacettiPalette(
                            isNight = isNight,
                            wallpaperEnabled = wallpaper,
                            accentHue = h,
                            textTintMode = mode,
                            textHue = h
                        )
                        val cardBgFlat = if (isNight && wallpaper) Color(0xFF111927) else p.cardBg
                        val cardElevFlat = if (isNight && wallpaper) Color(0xFF1A2538) else p.cardElevated
                        val softBg = compositeOverOpaque(p.accentSoft, cardBgFlat)
                        val softElev = compositeOverOpaque(p.accentSoft, cardElevFlat)
                        val surfaces = listOf(
                            "bg" to p.background,
                            "bgDeep" to p.backgroundDeep,
                            "cardBg" to cardBgFlat,
                            "cardElev" to cardElevFlat,
                            "softBg" to softBg,
                            "softElev" to softElev
                        )
                        val ctx = "night=$isNight wp=$wallpaper mode=$mode hue=$hue"

                        for ((sName, surf) in surfaces) {
                            assertTrue("textHero@$sName ($ctx) CR=${independentWcagCr(p.textHero, surf)}", independentWcagCr(p.textHero, surf) >= 4.50)
                            assertTrue("textPrimary@$sName ($ctx) CR=${independentWcagCr(p.textPrimary, surf)}", independentWcagCr(p.textPrimary, surf) >= 4.50)
                            assertTrue("textSecondary@$sName ($ctx) CR=${independentWcagCr(p.textSecondary, surf)}", independentWcagCr(p.textSecondary, surf) >= 4.50)
                            assertTrue("accentText@$sName ($ctx) CR=${independentWcagCr(p.accentText, surf)}", independentWcagCr(p.accentText, surf) >= 4.50)
                        }
                        for ((sName, surf) in listOf("bg" to p.background, "bgDeep" to p.backgroundDeep, "cardBg" to cardBgFlat, "cardElev" to cardElevFlat)) {
                            assertTrue("textMuted@$sName ($ctx) CR=${independentWcagCr(p.textMuted, surf)}", independentWcagCr(p.textMuted, surf) >= 4.50)
                        }
                        assertTrue("onAccent ($ctx) CR=${independentWcagCr(p.accent, p.onAccent)}", independentWcagCr(p.accent, p.onAccent) >= 4.50)
                        assertTrue("onDanger ($ctx) CR=${independentWcagCr(p.danger, p.onDanger)}", independentWcagCr(p.danger, p.onDanger) >= 4.50)
                        for (sem in listOf(p.success, p.warning, p.cold, p.danger)) {
                            assertTrue("sem@cardBg ($ctx) CR=${independentWcagCr(sem, cardBgFlat)}", independentWcagCr(sem, cardBgFlat) >= 4.50)
                            assertTrue("sem@cardElev ($ctx) CR=${independentWcagCr(sem, cardElevFlat)}", independentWcagCr(sem, cardElevFlat) >= 4.50)
                        }
                    }
                }
            }
        }

        // NightHighwayOverlay dimmed OLED contrast & hsvColor non-finite/wrap sanitization
        assertTrue("DIM_HINT@Black must pass WCAG AA", independentWcagCr(DIM_HINT_COLOR, Color.Black) >= 4.50)
        assertTrue("DIM_SUBTLE@DIM_PILL_BG must pass WCAG AA", independentWcagCr(DIM_SUBTLE_COLOR, DIM_PILL_BG) >= 4.50)
        assertTrue("DIM_SUBTLE@Black must pass WCAG AA", independentWcagCr(DIM_SUBTLE_COLOR, Color.Black) >= 4.50)

        val nanColor = hsvColor(Float.NaN, Float.NaN, Float.NaN, Float.NaN)
        val infColor = hsvColor(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        assertTrue(nanColor.red in 0f..1f && nanColor.green in 0f..1f && nanColor.blue in 0f..1f && nanColor.alpha == 1f)
        assertTrue(infColor.red in 0f..1f && infColor.green in 0f..1f && infColor.blue in 0f..1f && infColor.alpha == 1f)
        assertEquals(hsvColor(330f, 0.8f, 0.9f), hsvColor(-30f, 0.8f, 0.9f))
        assertEquals(hsvColor(60f, 0.8f, 0.9f), hsvColor(420f, 0.8f, 0.9f))
    }

    @Test
    fun independentWcag21CrossHueCustomTextMatrixOnAccentSoftSurfacesMeetsAa() {
        // Users choose accentHue and textHue independently in TextTintMode.CUSTOM_HUE.
        // Components (PickerOptionCard, MaintPill, OsagoControlsRow, KeypadButton) render textHero/textPrimary/textSecondary
        // directly over accentSoft composited on cardBg/cardElevated — ALL (accentHue, textHue) pairs MUST meet WCAG AA (>= 4.50:1).
        for (isNight in listOf(true, false)) {
            for (wallpaper in listOf(true, false)) {
                for (accentDeg in 0 until 360 step 15) {
                    for (textDeg in 0 until 360 step 15) {
                        val p = buildLacettiPalette(
                            isNight = isNight,
                            wallpaperEnabled = wallpaper,
                            accentHue = accentDeg.toFloat(),
                            textTintMode = TextTintMode.CUSTOM_HUE,
                            textHue = textDeg.toFloat()
                        )
                        val cardElevFlat = if (isNight && wallpaper) Color(0xFF1A2538) else p.cardElevated
                        val softElev = compositeOverOpaque(p.accentSoft, cardElevFlat)
                        val ctx = "night=$isNight wp=$wallpaper accentHue=$accentDeg textHue=$textDeg"
                        val crHero = independentWcagCr(p.textHero, softElev)
                        val crPrimary = independentWcagCr(p.textPrimary, softElev)
                        val crSecondary = independentWcagCr(p.textSecondary, softElev)
                        assertTrue("Cross-hue textHero@softElev failed WCAG AA ($ctx): CR=$crHero", crHero >= 4.50)
                        assertTrue("Cross-hue textPrimary@softElev failed WCAG AA ($ctx): CR=$crPrimary", crPrimary >= 4.50)
                        assertTrue("Cross-hue textSecondary@softElev failed WCAG AA ($ctx): CR=$crSecondary", crSecondary >= 4.50)
                    }
                }
            }
        }
    }

    @Test
    fun algebraicSlotSmartSwapAndLayoutFuzzing500RandomSequencesPreserveAllInvariants() {
        val rng = Random(20261128)
        val allTypes = WidgetType.entries.toSet()
        assertEquals(10, allTypes.size)
        assertEquals(11, ObdPid.entries.size)
        assertEquals(15, ObdMetricKind.entries.size)
        assertEquals(4, ObdGaugePreset.entries.size)
        assertEquals(11, TripCellKind.entries.size)
        assertEquals(2, SpeedSource.entries.size)
        assertEquals(7, SpeedoSubMetric.entries.size)
        assertEquals(14, QuickActionKind.entries.size)
        assertEquals(3, WeatherDetailMode.entries.size)

        // 1) Layout engine 500-step algebraic fuzzing across all 3 skins
        for (skin in LauncherSkin.entries) {
            val canonical = WidgetLayoutEngine.defaultSlotsFor(skin)
            assertEquals(10, canonical.size)
            assertEquals(allTypes, canonical.map { it.type }.toSet())
            assertFalse("OBD_GAUGES defaults hidden on $skin", canonical.first { it.type == WidgetType.OBD_GAUGES }.visible)

            var slots = canonical
            repeat(500) { step ->
                val target = WidgetType.entries[rng.nextInt(WidgetType.entries.size)]
                when (rng.nextInt(6)) {
                    0 -> {
                        // toggleVisibility is an exact involution: toggle(toggle(s, t), t) == s
                        val once = WidgetLayoutEngine.toggleVisibility(slots, target)
                        assertEquals("toggle involution violated on $skin step $step", slots, WidgetLayoutEngine.toggleVisibility(once, target))
                        slots = once
                    }
                    1 -> {
                        // cycleSize generates cyclic group Z_3: cycle^3(s, t) == s
                        val s1 = WidgetLayoutEngine.cycleSize(slots, target)
                        val s2 = WidgetLayoutEngine.cycleSize(s1, target)
                        val s3 = WidgetLayoutEngine.cycleSize(s2, target)
                        assertEquals("cycleSize^3 != id on $skin step $step", slots, s3)
                        slots = s1
                    }
                    2 -> {
                        val delta = rng.nextInt(-5, 6)
                        slots = WidgetLayoutEngine.moveSlot(slots, target, delta)
                    }
                    3 -> {
                        val visibleOrder = slots.filter { it.visible }.map { it.type }
                        if (visibleOrder.size >= 2) {
                            val idx = rng.nextInt(visibleOrder.size)
                            val dir = if (idx == 0) +1 else if (idx == visibleOrder.lastIndex) -1 else if (rng.nextBoolean()) +1 else -1
                            val picked = visibleOrder[idx]
                            val moved = WidgetLayoutEngine.moveWithinGroup(slots, picked, visibleOrder, dir)
                            val newVisibleOrder = moved.filter { it.visible }.map { it.type }
                            // Exact adjacent swap involution skipping hidden slots
                            assertEquals(picked, newVisibleOrder[idx + dir])
                            assertEquals(visibleOrder[idx + dir], newVisibleOrder[idx])
                            assertEquals(
                                "moveWithinGroup involution failed on $skin step $step",
                                slots,
                                WidgetLayoutEngine.moveWithinGroup(moved, picked, newVisibleOrder, -dir)
                            )
                            slots = moved
                        }
                    }
                    4 -> {
                        slots = WidgetLayoutEngine.setVisible(slots, target, rng.nextBoolean())
                    }
                    else -> {
                        // Reset returns exact canonical defaults
                        slots = WidgetLayoutEngine.defaultSlotsFor(skin)
                        assertEquals(canonical, slots)
                    }
                }

                // Universal invariants after EVERY operation
                assertEquals("Slot count altered on $skin step $step", 10, slots.size)
                assertEquals("Bijection broken on $skin step $step", allTypes, slots.map { it.type }.toSet())

                // Lossless encode/decode round-trip every 10 steps
                if (step % 10 == 0) {
                    val encoded = WidgetLayoutEngine.encode(slots)
                    assertEquals("Round-trip mismatch on $skin step $step", slots, WidgetLayoutEngine.decode(encoded, skin))
                }
            }
        }

        // 2) Modular picker smart-swap & WidgetPrefs 500-step algebraic fuzzing across all 5 pickers
        var prefs = WidgetPrefs()
        repeat(500) { step ->
            when (rng.nextInt(6)) {
                0 -> {
                    val i = rng.nextInt(WidgetPrefs.OBD_GAUGE_SLOT_COUNT)
                    val m = ObdMetricKind.entries[rng.nextInt(ObdMetricKind.entries.size)]
                    val prev = prefs.obdGaugeSlots
                    val next = WidgetMetricsEngine.assignSlot(prev, i, m)
                    if (m in prev) {
                        // Smart-swap is an exact involution conserving the active set
                        assertEquals("Smart-swap must conserve set", prev.toSet(), next.toSet())
                        assertEquals("Smart-swap involution failed at step $step", prev, WidgetMetricsEngine.assignSlot(next, i, prev[i]))
                    }
                    assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, next.size)
                    assertEquals("ObdGauges duplicate created at step $step", next.size, next.toSet().size)
                    prefs = prefs.copy(obdGaugeSlots = next)
                }
                1 -> {
                    val i = rng.nextInt(WidgetPrefs.TRIP_OBD_STRIP_SLOT_COUNT)
                    val m = ObdMetricKind.entries[rng.nextInt(ObdMetricKind.entries.size)]
                    val prev = prefs.tripObdStripSlots
                    val next = WidgetMetricsEngine.assignSlot(prev, i, m)
                    if (m in prev) {
                        assertEquals(prev, WidgetMetricsEngine.assignSlot(next, i, prev[i]))
                    }
                    assertEquals(WidgetPrefs.TRIP_OBD_STRIP_SLOT_COUNT, next.toSet().size)
                    prefs = prefs.copy(tripObdStripSlots = next)
                }
                2 -> {
                    val i = rng.nextInt(WidgetPrefs.TRIP_CELL_COUNT)
                    val c = TripCellKind.entries[rng.nextInt(TripCellKind.entries.size)]
                    val prev = prefs.tripCells
                    val next = WidgetMetricsEngine.assignSlot(prev, i, c)
                    if (c in prev) {
                        assertEquals(prev, WidgetMetricsEngine.assignSlot(next, i, prev[i]))
                    }
                    assertEquals(WidgetPrefs.TRIP_CELL_COUNT, next.toSet().size)
                    prefs = prefs.copy(tripCells = next)
                }
                3 -> {
                    val i = rng.nextInt(WidgetPrefs.QUICK_ACTION_SLOT_COUNT)
                    val a = QuickActionKind.entries[rng.nextInt(QuickActionKind.entries.size)]
                    val prev = prefs.quickActionSlots
                    val next = WidgetMetricsEngine.assignSlot(prev, i, a)
                    if (a in prev) {
                        assertEquals(prev, WidgetMetricsEngine.assignSlot(next, i, prev[i]))
                    }
                    assertEquals(WidgetPrefs.QUICK_ACTION_SLOT_COUNT, next.toSet().size)
                    prefs = prefs.copy(quickActionSlots = next)
                }
                4 -> {
                    prefs = prefs.copy(
                        speedSource = SpeedSource.entries[rng.nextInt(SpeedSource.entries.size)],
                        speedoSubMetric = SpeedoSubMetric.entries[rng.nextInt(SpeedoSubMetric.entries.size)],
                        weatherDetailMode = WeatherDetailMode.entries[rng.nextInt(WeatherDetailMode.entries.size)]
                    )
                }
                else -> {
                    // Preset apply or canonical reset
                    prefs = if (rng.nextBoolean()) {
                        val preset = ObdGaugePreset.entries[rng.nextInt(ObdGaugePreset.entries.size)]
                        prefs.copy(obdGaugeSlots = preset.slots)
                    } else {
                        WidgetPrefs()
                    }
                }
            }

            // sanitize() is idempotent on every valid state & list codec round-trips losslessly
            assertEquals("sanitize() altered valid state at step $step", prefs, WidgetMetricsEngine.sanitize(prefs))
            if (step % 10 == 0) {
                assertEquals(
                    prefs.obdGaugeSlots,
                    WidgetMetricsEngine.decodeList(
                        WidgetMetricsEngine.encodeList(prefs.obdGaugeSlots),
                        WidgetPrefs.OBD_GAUGE_SLOT_COUNT,
                        WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
                        ObdMetricKind.entries
                    )
                )
                assertEquals(
                    prefs.tripCells,
                    WidgetMetricsEngine.decodeList(
                        WidgetMetricsEngine.encodeList(prefs.tripCells),
                        WidgetPrefs.TRIP_CELL_COUNT,
                        WidgetPrefs.DEFAULT_TRIP_CELLS,
                        TripCellKind.entries
                    )
                )
                assertEquals(
                    prefs.quickActionSlots,
                    WidgetMetricsEngine.decodeList(
                        WidgetMetricsEngine.encodeList(prefs.quickActionSlots),
                        WidgetPrefs.QUICK_ACTION_SLOT_COUNT,
                        WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS,
                        QuickActionKind.entries
                    )
                )
            }
        }

        // Out-of-bounds assignSlot & corrupted decodeList/layout decode resilience
        val std = ObdGaugePreset.STANDARD.slots
        assertEquals(std, WidgetMetricsEngine.assignSlot(std, -1, ObdMetricKind.OBD_SPEED))
        assertEquals(std, WidgetMetricsEngine.assignSlot(std, 4, ObdMetricKind.OBD_SPEED))
        assertEquals(emptyList<ObdMetricKind>(), WidgetMetricsEngine.decodeList("COOLANT_TEMP", 0, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries))
        assertEquals(WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, WidgetMetricsEngine.decodeList("A".repeat(513), 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries))
        val overflowRaw = (1..20).joinToString(",") { "INVALID_$it" } + ",OBD_SPEED"
        assertEquals(WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, WidgetMetricsEngine.decodeList(overflowRaw, 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries))

        val corruptedLayout = "MAP_3D:0:S;MAP_3D:1:L;BAD:1:M;MEDIA:1:GIGANTIC"
        val decLayout = WidgetLayoutEngine.decode(corruptedLayout, LauncherSkin.NIGHT_DRIVE)
        assertEquals(10, decLayout.size)
        assertEquals(allTypes, decLayout.map { it.type }.toSet())
        assertFalse(decLayout.first { it.type == WidgetType.MAP_3D }.visible)
        assertEquals(WidgetSize.S, decLayout.first { it.type == WidgetType.MAP_3D }.size)
        assertEquals(WidgetSize.M, decLayout.first { it.type == WidgetType.MEDIA }.size)
    }

    @Test
    fun teyesCockpitPartitionColumnWeightsEditBarAndTripCardTierGeometryOracles() {
        // 1) Teyes Cockpit 0..10 partition & weights + YT5760B 845.5dp physical geometry invariant
        val base = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)
        val expectedSplits = mapOf(
            0 to (0 to 0), 1 to (1 to 0), 2 to (1 to 1), 3 to (1 to 2), 4 to (2 to 2),
            5 to (3 to 2), 6 to (3 to 3), 7 to (3 to 4), 8 to (3 to 5), 9 to (3 to 6), 10 to (3 to 7)
        )
        for ((count, expected) in expectedSplits) {
            val visible = base.take(count)
            val (left, right) = partitionTeyesColumns(visible)
            assertEquals("Count $count split mismatch", expected, left.size to right.size)
            assertEquals("Count $count order conservation", visible, left + right)
            if (count >= 5) assertEquals(WidgetType.MAP_3D, right.first().type)
        }
        assertEquals(0f to 1f, resolveTeyesColumnWeights(0, 3))
        assertEquals(1f to 0f, resolveTeyesColumnWeights(3, 0))
        assertEquals(0.44f to 0.56f, resolveTeyesColumnWeights(3, 3))
        assertEquals(0.38f to 0.62f, resolveTeyesColumnWeights(3, 4))

        val deckDp = 845.5f
        val (denseL, denseR) = resolveTeyesColumnWeights(3, 7)
        assertTrue(deckDp * denseL >= 320f)
        val pairedSmallDp = ((deckDp * denseR) - 8f) * (WidgetSize.S.weight / (WidgetSize.S.weight + WidgetSize.M.weight))
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, resolveEditBarLayout(pairedSmallDp, 90f))

        // 2) Exhaustive EditBarLayout 2D breakpoint verification
        val widths = listOf(0f, 100f, 131.9f, 132f, 141.9f, 142f, 217.9f, 218f, 450f)
        val heights = listOf(0f, 52f, 67.9f, 68f, 92f, 240f)
        for (w in widths) {
            for (h in heights) {
                val expected = when {
                    h < 46f || (h < 68f && w >= 132f) -> EditBarLayout.ULTRA_SLIM
                    w < 142f -> EditBarLayout.SPLIT_TOP_BOTTOM
                    w < 218f -> EditBarLayout.COMPACT_HEADER
                    else -> EditBarLayout.HEADER_WITH_TITLE
                }
                assertEquals("EditBarLayout($w, $h)", expected, resolveEditBarLayout(w, h))
            }
        }

        // 3) TripCardTier exact breakpoint verification
        for (w in listOf(154.9f, 155f, 204.9f, 205f, 214.9f, 215f, 229.9f, 230f, 244.9f, 245f, 249.9f, 250f, 259.9f, 260f, 264.9f, 265f)) {
            for (h in listOf(94.9f, 95f, 114.9f, 115f, 117.9f, 118f, 135.9f, 136f)) {
                val t = TripCardTier.fromDp(w, h)
                assertEquals(h < 115f || w < 250f, t.compact)
                assertEquals(h < 95f, t.veryCompact)
                assertEquals(h >= 118f, t.canShowObdStrip)
                assertEquals(h >= 136f && w >= 250f, t.largeObdStrip)
                assertEquals(h >= 118f && w >= 205f, t.showModePills)
                assertEquals(w < 215f, t.ultraNarrow)
                val expectedBucket = when {
                    w < 155f -> 0
                    w < 215f -> 1
                    w < 265f -> 2
                    else -> 3
                }
                assertEquals(expectedBucket, t.obdWidthBucket)
            }
        }

        // 4) WidgetPickerTarget exact 5-customizable mapping & WidgetSize strict ordering
        assertTrue(WidgetType.OBD_GAUGES.toWidgetPickerTarget() is WidgetPickerTarget.ObdGauges)
        assertTrue(WidgetType.TRIP_COMPUTER.toWidgetPickerTarget() is WidgetPickerTarget.TripComputer)
        assertEquals(WidgetPickerTarget.Speedometer, WidgetType.SPEEDOMETER.toWidgetPickerTarget())
        assertTrue(WidgetType.QUICK_ACTIONS.toWidgetPickerTarget() is WidgetPickerTarget.QuickActions)
        assertEquals(WidgetPickerTarget.Weather, WidgetType.WEATHER.toWidgetPickerTarget())
        for (nonCustom in listOf(WidgetType.MAP_3D, WidgetType.MEDIA, WidgetType.RADIO, WidgetType.PINNED_APPS, WidgetType.THIRD_PARTY_WIDGET)) {
            assertNull(nonCustom.toWidgetPickerTarget())
        }
        assertTrue(WidgetSize.S.weight < WidgetSize.M.weight && WidgetSize.M.weight < WidgetSize.L.weight)
    }

    @Test
    fun widgetMetricsDemandSpeedFallbackAndAllFormattersOracle() {
        // 1) Demand-driven PID union always includes ENGINE_RPM + MIL_STATUS, strips COOLANT_TEMP, and ignores hidden widgets
        assertEquals(
            setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS),
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.MAP_3D, WidgetType.MEDIA),
                widgetPrefs = WidgetPrefs(obdGaugeSlots = ObdGaugePreset.DRIVE.slots, speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK)
            )
        )
        val unionPids = WidgetMetricsEngine.computeRequestedObdPids(
            visibleWidgets = setOf(WidgetType.OBD_GAUGES, WidgetType.TRIP_COMPUTER, WidgetType.SPEEDOMETER),
            widgetPrefs = WidgetPrefs(
                obdGaugeSlots = listOf(ObdMetricKind.COOLANT_TEMP, ObdMetricKind.INTAKE_MAP, ObdMetricKind.TIMING_ADVANCE, ObdMetricKind.SHORT_FUEL_TRIM),
                tripObdStripSlots = listOf(ObdMetricKind.COOLANT_TEMP, ObdMetricKind.THROTTLE_POS),
                tripCells = listOf(TripCellKind.COOLANT_TEMP, TripCellKind.OBD_DIST_DTC, TripCellKind.TRIP_DISTANCE),
                speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                speedoSubMetric = SpeedoSubMetric.COOLANT_BATTERY
            )
        )
        assertFalse(ObdPid.COOLANT_TEMP in unionPids)
        assertEquals(
            setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS, ObdPid.INTAKE_MAP, ObdPid.TIMING_ADVANCE, ObdPid.SHORT_FUEL_TRIM, ObdPid.THROTTLE_POS, ObdPid.DIST_SINCE_DTC, ObdPid.VEHICLE_SPEED),
            unionPids
        )

        // 2) Exhaustive display speed fallback oracle
        val gpsSamples = listOf(Double.NaN, Double.POSITIVE_INFINITY, -12.5, 0.0, 64.6, 299.6, 350.0)
        val obdSamples = listOf(null, -1, 0, 78, 255, 256, 300)
        for (src in SpeedSource.entries) {
            for (live in listOf(false, true)) {
                for (gps in gpsSamples) {
                    for (obd in obdSamples) {
                        val useObd = src == SpeedSource.OBD_WITH_GPS_FALLBACK && live && obd != null && obd in 0..255
                        val expected = if (useObd) {
                            obd!! to true
                        } else {
                            val clamped = if (gps.isFinite() && gps >= 0.0) Math.round(gps).toInt().coerceIn(0, 300) else 0
                            clamped to false
                        }
                        assertEquals("resolveDisplaySpeed($gps,$obd,$live,$src)", expected, WidgetMetricsEngine.resolveDisplaySpeed(gps, obd, live, src))
                    }
                }
            }
        }

        // 3) All 15 ObdMetricKind, 11 TripCellKind, 7 SpeedoSubMetric, 3 WeatherDetailMode & TripDisplay saturation
        val palette = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
        val cfg = MaintenanceConfig(odometerBaseKm = 157_900.0, serviceStartOdoKm = 155_000.0, serviceIntervalKm = 7_500)
        val tele = TelemetryState(
            trip = TripSnapshot(distanceKm = 12.36, elapsedMs = 3_900_000L, avgSpeedKmh = 45.2, maxSpeedKmh = 108.4),
            lifetimeGpsKm = 75.0,
            lifetimeEngineSec = 11_100L
        )
        val display = TripMetricFormatter.projectDisplay(tele)
        assertEquals(TripDisplay(124, 65, 45, 108, 750, 185), display)
        assertEquals(Int.MAX_VALUE, TripMetricFormatter.projectDisplay(TelemetryState(lifetimeEngineSec = Long.MAX_VALUE)).lifetimeEngineMins)

        val liveObd = ObdLiveState(
            enabled = true, status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 88, batteryVolts = 14.1, rpm = 2_300, speedKmh = 78,
            intakeTempC = 22, engineLoadPct = 44, throttlePct = 80, intakeMapKpa = 38,
            timingAdvanceDeg = 12.5, shortFuelTrimPct = -8.0, distSinceDtcKm = 12_345,
            milOn = false, dtcCount = 0
        )
        for (kind in ObdMetricKind.entries) {
            val fmt = ObdMetricFormatter.formatTile(kind, liveObd, tele, cfg, palette)
            assertTrue("${kind.name} must have live reading", fmt.hasReading)
            assertTrue("${kind.name} must not be blank", fmt.value.isNotBlank() && fmt.compactValue.isNotBlank())
        }
        val offline = ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING, coolantTempC = 90)
        for (kind in ObdMetricKind.entries) {
            val fmt = ObdMetricFormatter.formatTile(kind, offline, tele, cfg, palette)
            assertEquals(!kind.requiresObd, fmt.hasReading)
        }
        for (cell in TripCellKind.entries) {
            val fmt = TripMetricFormatter.formatCell(cell, display, cfg, liveObd, palette, ultraNarrow = false)
            assertTrue("${cell.name} must format cleanly", fmt.value.isNotBlank() && fmt.value != "—")
        }
        val speedoDisp = SpeedoDisplay(60, "С", 12, 9, true, 124, 65, 750, 185)
        val speedoObd = SpeedoObdSlice(true, 78, 88, 141, 2_300, 12_345)
        for (sub in SpeedoSubMetric.entries) {
            val (txt, _) = SpeedoMetricFormatter.resolveSubMetric(sub, speedoDisp, speedoObd, cfg, veryCompact = false, palette = palette)
            assertTrue("${sub.name} must format cleanly: '$txt'", txt.isNotBlank() && !txt.endsWith("—"))
        }

        val weather = WeatherInfo(-2, -6, -8, 1, 14, 3, "Пасмурно", "☁", 1_000L, humidityPercent = 78, pressureMmHg = 756)
        assertEquals("-8°..1° • Ветер 14 км/ч", WeatherMetricFormatter.formatDetailLine(weather, WeatherDetailMode.RANGE_AND_WIND, false))
        assertEquals("Ощущ. -6° • Влажн. 78%", WeatherMetricFormatter.formatDetailLine(weather, WeatherDetailMode.FEELS_AND_HUMIDITY, false))
        assertEquals("756 мм • Ветер 14 км/ч", WeatherMetricFormatter.formatDetailLine(weather, WeatherDetailMode.PRESSURE_AND_WIND, false))

        val baseMin = 30_000_000L
        assertTrue(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, baseMin * 60_000L + 59_999L))
        assertTrue(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin + 360L, baseMin * 60_000L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin + 361L, baseMin * 60_000L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin - 1L, baseMin * 60_000L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, 0L))
    }
}
