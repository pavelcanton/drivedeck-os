package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverAssistRulesInteractionsTest {

    // -------------------------------------------------------------------------
    // Group 1: SpeedLimitPreset.next + evaluateSpeedAlert (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun speedLimitPresetAndAlert_fullCycleAndNominalTiersAcrossAllPresets() {
        assertEquals(SpeedLimitPreset.HIGHWAY_108, SpeedLimitPreset.CITY_78.next())
        assertEquals(SpeedLimitPreset.EXPRESS_128, SpeedLimitPreset.HIGHWAY_108.next())
        assertEquals(SpeedLimitPreset.OFF, SpeedLimitPreset.EXPRESS_128.next())
        assertEquals(SpeedLimitPreset.CITY_78, SpeedLimitPreset.OFF.next())

        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(60, SpeedLimitPreset.CITY_78))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(75, SpeedLimitPreset.CITY_78))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(82, SpeedLimitPreset.CITY_78))

        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(95, SpeedLimitPreset.HIGHWAY_108))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(105, SpeedLimitPreset.HIGHWAY_108))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(115, SpeedLimitPreset.HIGHWAY_108))

        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(110, SpeedLimitPreset.EXPRESS_128))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(125, SpeedLimitPreset.EXPRESS_128))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(135, SpeedLimitPreset.EXPRESS_128))
    }

    @Test
    fun speedAlert_exactFiveKmhApproachingAndLimitExceedingBoundaries() {
        val activePresets = listOf(
            SpeedLimitPreset.CITY_78,
            SpeedLimitPreset.HIGHWAY_108,
            SpeedLimitPreset.EXPRESS_128
        )
        for (preset in activePresets) {
            val limit = preset.limitKmh
            assertEquals("$preset at limit-6", SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(limit - 6, preset))
            assertEquals("$preset at limit-5", SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(limit - 5, preset))
            assertEquals("$preset at limit-1", SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(limit - 1, preset))
            assertEquals("$preset at limit", SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(limit, preset))
            assertEquals("$preset at limit+1", SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(limit + 1, preset))
        }
    }

    @Test
    fun speedAlert_zeroNegativeExtremeAndOffPresetAlwaysSafe() {
        for (preset in SpeedLimitPreset.entries) {
            assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(0, preset))
            assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(-1, preset))
            assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(Int.MIN_VALUE, preset))
        }
        for (speed in listOf(0, 60, 128, 250, Int.MAX_VALUE)) {
            assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(speed, SpeedLimitPreset.OFF))
        }
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(Int.MAX_VALUE, SpeedLimitPreset.EXPRESS_128))
    }

    @Test
    fun speedAlert_accelerationAndBrakingRampTransitionsAcrossTiers() {
        val preset = SpeedLimitPreset.CITY_78
        val upStates = (65..85).map { DriverAssistRules.evaluateSpeedAlert(it, preset) }
        val firstApproaching = upStates.indexOf(SpeedAlertState.APPROACHING)
        val firstExceeding = upStates.indexOf(SpeedAlertState.EXCEEDING)
        assertEquals(73 - 65, firstApproaching)
        assertEquals(78 - 65, firstExceeding)
        // Monotonic non-decreasing severity on acceleration
        for (i in 1 until upStates.size) {
            assertTrue(upStates[i].ordinal >= upStates[i - 1].ordinal)
        }
        // Deceleration mirrors back down monotonically
        val downStates = (85 downTo 65).map { DriverAssistRules.evaluateSpeedAlert(it, preset) }
        assertEquals(upStates.reversed(), downStates)
    }

    @Test
    fun speedLimitPreset_fourStepNextCycleIsExactIdentity() {
        for (start in SpeedLimitPreset.entries) {
            var cur = start
            val visited = mutableSetOf<SpeedLimitPreset>()
            repeat(4) {
                visited.add(cur)
                cur = cur.next()
            }
            assertEquals("4 calls to next() must return to $start", start, cur)
            assertEquals(SpeedLimitPreset.entries.size, visited.size)
            assertTrue(start.badgeRu.isNotBlank() && start.labelRu.isNotBlank())
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: evaluateBlackIceRisk (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun blackIceRisk_nominalClearWarmDryFreezingAndWetSiberianConditions() {
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(tempC = 18, wmoCode = 0))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(tempC = 10, wmoCode = 61))
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(tempC = 0, wmoCode = 0))
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(tempC = -2, wmoCode = 3))
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(tempC = 0, wmoCode = 61))
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(tempC = -3, wmoCode = 73))
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(tempC = 1, wmoCode = 45))
    }

    @Test
    fun blackIceRisk_exactTempCutoffsMinus6Minus5Minus4Plus3Plus4AndWmoBoundaries() {
        // Dry WMO = 0: CAUTION strictly in [-4..+3]
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-6, 0))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-5, 0))
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(-4, 0))
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(3, 0))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(4, 0))

        // Wet/fog WMO = 61: HIGH strictly in [-5..+3]
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-6, 61))
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(-5, 61))
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(3, 61))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(4, 61))

        // Exact WMO code range boundaries at 0°C
        val wetBoundaryCodes = listOf(45, 48, 51, 86, 95, 99)
        val dryBoundaryCodes = listOf(44, 46, 47, 49, 50, 87, 94, 100)
        for (code in wetBoundaryCodes) {
            assertEquals("WMO $code should be wet/HIGH at 0°C", BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(0, code))
        }
        for (code in dryBoundaryCodes) {
            assertEquals("WMO $code should be dry/CAUTION at 0°C", BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(0, code))
        }
    }

    @Test
    fun blackIceRisk_unknownWmoNegativeCodeAndExtremeSiberianTemperatures() {
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(0, -1))
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(0, 999))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-55, 75))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-40, 0))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(45, 95))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(Int.MIN_VALUE, 61))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(Int.MAX_VALUE, 61))
    }

    @Test
    fun blackIceRisk_coolingFrontAndPrecipitationSequenceTransitions() {
        // Siberian October evening: +6 clear -> +2 clear -> +1 light rain -> -5 snow -> -15 dry cold
        val trajectory = listOf(
            6 to 0,
            2 to 1,
            1 to 61,
            -5 to 71,
            -15 to 0
        ).map { (t, wmo) -> DriverAssistRules.evaluateBlackIceRisk(t, wmo) }
        assertEquals(
            listOf(
                BlackIceRisk.NONE,
                BlackIceRisk.CAUTION,
                BlackIceRisk.HIGH,
                BlackIceRisk.HIGH,
                BlackIceRisk.NONE
            ),
            trajectory
        )
    }

    @Test
    fun blackIceRisk_deterministicPurityAndNonBlankAlertBadges() {
        assertEquals("", BlackIceRisk.NONE.badgeRu)
        assertTrue(BlackIceRisk.CAUTION.badgeRu.isNotBlank())
        assertTrue(BlackIceRisk.HIGH.badgeRu.isNotBlank())
        assertTrue(BlackIceRisk.HIGH.badgeRu != BlackIceRisk.CAUTION.badgeRu)

        for (t in -10..10) {
            for (wmo in listOf(0, 45, 51, 73, 95)) {
                val first = DriverAssistRules.evaluateBlackIceRisk(t, wmo)
                assertEquals(first, DriverAssistRules.evaluateBlackIceRisk(t, wmo))
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 3: sanitizeAutoBrightness + targetBrightnessPercent (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun autoBrightness_nominalDefaultsPresetsAndDayNightTargetSelection() {
        val defaultCfg = AutoBrightnessConfig()
        assertFalse(defaultCfg.enabled)
        assertEquals(AutoBrightnessConfig.DEFAULT_DAY_PERCENT, DriverAssistRules.targetBrightnessPercent(defaultCfg, isNight = false))
        assertEquals(AutoBrightnessConfig.DEFAULT_NIGHT_PERCENT, DriverAssistRules.targetBrightnessPercent(defaultCfg, isNight = true))

        for (p in AutoBrightnessConfig.DAY_PRESETS + AutoBrightnessConfig.NIGHT_PRESETS) {
            assertTrue("Preset $p must lie within [10, 100]", p in AutoBrightnessConfig.MIN_PERCENT..AutoBrightnessConfig.MAX_PERCENT)
        }
    }

    @Test
    fun autoBrightness_exactMin10Max100ClampingAndInvertedDayBelowNight() {
        val atMin = DriverAssistRules.sanitizeAutoBrightness(AutoBrightnessConfig(enabled = true, dayPercent = 10, nightPercent = 10))
        assertEquals(10, atMin.dayPercent)
        assertEquals(10, atMin.nightPercent)

        val belowMin = DriverAssistRules.sanitizeAutoBrightness(AutoBrightnessConfig(enabled = true, dayPercent = 9, nightPercent = 0))
        assertEquals(10, belowMin.dayPercent)
        assertEquals(10, belowMin.nightPercent)

        val atMax = DriverAssistRules.sanitizeAutoBrightness(AutoBrightnessConfig(enabled = true, dayPercent = 100, nightPercent = 101))
        assertEquals(100, atMax.dayPercent)
        assertEquals(100, atMax.nightPercent)

        // Inverted day < night is preserved verbatim as long as both lie in [10, 100]
        val inverted = AutoBrightnessConfig(enabled = true, dayPercent = 20, nightPercent = 70)
        assertEquals(inverted, DriverAssistRules.sanitizeAutoBrightness(inverted))
        assertEquals(20, DriverAssistRules.targetBrightnessPercent(inverted, isNight = false))
        assertEquals(70, DriverAssistRules.targetBrightnessPercent(inverted, isNight = true))
    }

    @Test
    fun autoBrightness_negativeZeroOverflowIntMinMaxAndDisabledConfig() {
        val hostile = AutoBrightnessConfig(enabled = false, dayPercent = Int.MAX_VALUE, nightPercent = Int.MIN_VALUE)
        val sanitized = DriverAssistRules.sanitizeAutoBrightness(hostile)
        assertFalse(sanitized.enabled)
        assertEquals(100, sanitized.dayPercent)
        assertEquals(10, sanitized.nightPercent)
        // targetBrightnessPercent returns sanitized percentages purely regardless of enabled flag
        assertEquals(100, DriverAssistRules.targetBrightnessPercent(hostile, isNight = false))
        assertEquals(10, DriverAssistRules.targetBrightnessPercent(hostile, isNight = true))
    }

    @Test
    fun autoBrightness_dayNightTransitionSequenceWithEnabledFlagPreserved() {
        val cfg = AutoBrightnessConfig(enabled = true, dayPercent = 90, nightPercent = 22)
        val states = listOf(false, true, true, false, true).map { isNight ->
            DriverAssistRules.targetBrightnessPercent(cfg, isNight)
        }
        assertEquals(listOf(90, 22, 22, 90, 22), states)
        assertTrue(DriverAssistRules.sanitizeAutoBrightness(cfg).enabled)
    }

    @Test
    fun autoBrightness_sanitizeIsIdempotentAcrossRangeOfConfigs() {
        val samples = listOf(
            AutoBrightnessConfig(false, -50, 200),
            AutoBrightnessConfig(true, 10, 100),
            AutoBrightnessConfig(true, 55, 35),
            AutoBrightnessConfig(false, 0, 0)
        )
        for (raw in samples) {
            val once = DriverAssistRules.sanitizeAutoBrightness(raw)
            val twice = DriverAssistRules.sanitizeAutoBrightness(once)
            assertEquals(once, twice)
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: Drawer gesture classifiers (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun drawerGestures_nominalRightEdgeBodyOpenAndLeftToRightClose() {
        // Right edge swipe left opens even when map child consumed drag
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 980f,
                containerWidthPx = 1024f,
                totalDx = -80f,
                totalDy = 10f,
                edgeZonePx = 96f,
                edgeThresholdPx = 48f,
                bodyThresholdPx = 96f,
                childConsumed = true
            )
        )
        // Body swipe left opens when no child consumed drag
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 500f,
                containerWidthPx = 1024f,
                totalDx = -120f,
                totalDy = 20f,
                edgeZonePx = 96f,
                edgeThresholdPx = 48f,
                bodyThresholdPx = 96f,
                childConsumed = false
            )
        )
        // Left-to-right close from page 0
        assertTrue(
            DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                totalDx = 110f,
                totalDy = 20f,
                thresholdPx = 80f,
                childConsumed = false
            )
        )
    }

    @Test
    fun drawerGestures_exactEdgeZoneDistanceAndSlope135_155_150Boundaries() {
        // Exact edge zone boundary: startX == width - edgeZone -> right edge; startX < width - edgeZone -> body
        val w = 1000f
        val edgeZone = 100f
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 900f, containerWidthPx = w, totalDx = -50f, totalDy = 0f,
                edgeZonePx = edgeZone, edgeThresholdPx = 50f, bodyThresholdPx = 100f, childConsumed = true
            )
        )
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 899.9f, containerWidthPx = w, totalDx = -50f, totalDy = 0f,
                edgeZonePx = edgeZone, edgeThresholdPx = 50f, bodyThresholdPx = 100f, childConsumed = false
            )
        )

        // Exact edge slope > 1.35: absDx=135, absDy=100 -> equal (false); absDx=136 -> true
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 950f, containerWidthPx = w, totalDx = -135f, totalDy = 100f,
                edgeZonePx = edgeZone, edgeThresholdPx = 50f, bodyThresholdPx = 100f, childConsumed = false
            )
        )
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 950f, containerWidthPx = w, totalDx = -136f, totalDy = 100f,
                edgeZonePx = edgeZone, edgeThresholdPx = 50f, bodyThresholdPx = 100f, childConsumed = false
            )
        )

        // Exact body slope > 1.55: absDx=155, absDy=100 -> false; absDx=156 -> true
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 400f, containerWidthPx = w, totalDx = -155f, totalDy = 100f,
                edgeZonePx = edgeZone, edgeThresholdPx = 50f, bodyThresholdPx = 100f, childConsumed = false
            )
        )
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 400f, containerWidthPx = w, totalDx = -156f, totalDy = 100f,
                edgeZonePx = edgeZone, edgeThresholdPx = 50f, bodyThresholdPx = 100f, childConsumed = false
            )
        )

        // Exact close slope > 1.50 and distance >= threshold
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(150f, 100f, thresholdPx = 80f, childConsumed = false))
        assertTrue(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(151f, 100f, thresholdPx = 80f, childConsumed = false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(79.9f, 0f, thresholdPx = 80f, childConsumed = false))
        assertTrue(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(80f, 0f, thresholdPx = 80f, childConsumed = false))
    }

    @Test
    fun drawerGestures_verticalScrollReverseDirectionNanAndZeroWidthRejected() {
        // Zero / negative width
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(0f, 0f, -100f, 0f, 50f, 40f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(0f, -100f, -100f, 0f, 50f, 40f, 80f, false))
        // Reverse direction (rightward dx >= 0 for open; leftward dx <= 0 for close)
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(980f, 1024f, 0f, 0f, 96f, 48f, 96f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(980f, 1024f, 120f, 0f, 96f, 48f, 96f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(0f, 0f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(-120f, 0f, 80f, false))
        // Steep vertical scroll rejected on both open and close
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(980f, 1024f, -100f, 200f, 96f, 48f, 96f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(100f, -200f, 80f, false))
        // NaN inputs rejected cleanly
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(Float.NaN, 1024f, -100f, 0f, 96f, 48f, 96f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(980f, 1024f, Float.NaN, 0f, 96f, 48f, 96f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(980f, 1024f, -100f, Float.NaN, 96f, 48f, 96f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(Float.NaN, 0f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(100f, Float.NaN, 80f, false))
    }

    @Test
    fun drawerGestures_mapPanChildConsumedArbitrationAndOpenClosePair() {
        // Panning 3D map in body (childConsumed=true) must NOT hijack into drawer open
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 700f, containerWidthPx = 1024f, totalDx = -200f, totalDy = 5f,
                edgeZonePx = 80f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = true
            )
        )
        // Starting from right edge DOES open drawer even over 3D map
        val opened = DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
            startX = 990f, containerWidthPx = 1024f, totalDx = -90f, totalDy = -12f,
            edgeZonePx = 80f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = true
        )
        assertTrue(opened)
        // Swiping inner drawer pager (childConsumed=true) must NOT close drawer
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(150f, 0f, 80f, childConsumed = true))
        // Swiping from page 0 (childConsumed=false) closes drawer
        assertTrue(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(150f, -20f, 80f, childConsumed = false))
    }

    @Test
    fun drawerGestures_proportionalScaleInvarianceAcrossScreenWidths() {
        // Same fractional drag geometry produces identical open/close verdicts at 800px, 1024px, 1280px, 1920px
        val widths = floatArrayOf(800f, 1024f, 1280f, 1920f)
        for (w in widths) {
            assertTrue(
                "Edge open failed at width $w",
                DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                    startX = w * 0.95f,
                    containerWidthPx = w,
                    totalDx = -w * 0.08f,
                    totalDy = w * 0.02f,
                    edgeZonePx = w * 0.10f,
                    edgeThresholdPx = w * 0.05f,
                    bodyThresholdPx = w * 0.12f,
                    childConsumed = true
                )
            )
            assertTrue(
                "Close failed at width $w",
                DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                    totalDx = w * 0.10f,
                    totalDy = w * 0.03f,
                    thresholdPx = w * 0.08f,
                    childConsumed = false
                )
            )
        }
    }

    @Test
    fun drawerGestures_degenerateThresholdsEdgeZonesAndBezelOverscanPreserved() {
        // Non-positive thresholds always rejected on open and close
        for (badThreshold in floatArrayOf(0f, -1f, -50f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertFalse(
                "edgeThresholdPx=$badThreshold must be rejected",
                DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                    startX = 980f, containerWidthPx = 1024f, totalDx = -120f, totalDy = 0f,
                    edgeZonePx = 96f, edgeThresholdPx = badThreshold, bodyThresholdPx = 96f, childConsumed = false
                )
            )
            assertFalse(
                "bodyThresholdPx=$badThreshold must be rejected",
                DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                    startX = 500f, containerWidthPx = 1024f, totalDx = -120f, totalDy = 0f,
                    edgeZonePx = 96f, edgeThresholdPx = 48f, bodyThresholdPx = badThreshold, childConsumed = false
                )
            )
            assertFalse(
                "close thresholdPx=$badThreshold must be rejected",
                DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                    totalDx = 120f, totalDy = 0f, thresholdPx = badThreshold, childConsumed = false
                )
            )
        }

        // Degenerate edgeZonePx (< 0, > width, Float.MAX_VALUE, non-finite) always rejected
        for (badEdge in floatArrayOf(-0.1f, -100f, 1024.1f, 2048f, Float.MAX_VALUE, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFalse(
                "edgeZonePx=$badEdge must be rejected",
                DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                    startX = 980f, containerWidthPx = 1024f, totalDx = -120f, totalDy = 0f,
                    edgeZonePx = badEdge, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = false
                )
            )
        }

        // edgeZonePx == 0f disables right-edge override even at startX == width or startX > width
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 1024f, containerWidthPx = 1024f, totalDx = -120f, totalDy = 0f,
                edgeZonePx = 0f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = true
            )
        )
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 1040f, containerWidthPx = 1024f, totalDx = -60f, totalDy = 0f,
                edgeZonePx = 0f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = false
            )
        )
        // Body swipe still opens when edgeZonePx == 0f and drag meets body threshold with childConsumed = false
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 1024f, containerWidthPx = 1024f, totalDx = -120f, totalDy = 0f,
                edgeZonePx = 0f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = false
            )
        )

        // Exact edgeZonePx == containerWidthPx is valid
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 0f, containerWidthPx = 1024f, totalDx = -60f, totalDy = 0f,
                edgeZonePx = 1024f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = true
            )
        )

        // Bezel overscan (startX > containerWidthPx and startX < 0f) MUST remain supported
        assertTrue(
            "Right bezel overscan must trigger edge open",
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 1045f, containerWidthPx = 1024f, totalDx = -60f, totalDy = 5f,
                edgeZonePx = 96f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = true
            )
        )
        assertTrue(
            "Left bezel overscan body swipe must still open when unconsumed",
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = -15f, containerWidthPx = 1024f, totalDx = -120f, totalDy = 5f,
                edgeZonePx = 96f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = false
            )
        )
        assertFalse(
            "Left bezel overscan must not count as right-edge override",
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = -15f, containerWidthPx = 1024f, totalDx = -120f, totalDy = 5f,
                edgeZonePx = 96f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = true
            )
        )

        // Huge totalDy causing slope multiplication to Infinity is rejected safely
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 980f, containerWidthPx = 1024f, totalDx = -200f, totalDy = Float.MAX_VALUE,
                edgeZonePx = 96f, edgeThresholdPx = 48f, bodyThresholdPx = 96f, childConsumed = false
            )
        )
        assertFalse(
            DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                totalDx = 200f, totalDy = Float.MAX_VALUE, thresholdPx = 80f, childConsumed = false
            )
        )
    }

    @Test
    fun speedFallbackToSpeedAlertAndSiberianFreezingRainBlackIceCrossRule() {
        // 1. OBD live speed takes precedence over GPS and feeds directly into evaluateSpeedAlert
        val (obdSpeed, fromObd) = WidgetMetricsEngine.resolveDisplaySpeed(
            gpsSpeedKmh = 95.0,
            obdSpeedKmh = 108,
            obdHasLive = true,
            source = SpeedSource.OBD_WITH_GPS_FALLBACK
        )
        assertEquals(108, obdSpeed)
        assertTrue(fromObd)
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(obdSpeed, SpeedLimitPreset.HIGHWAY_108))
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(obdSpeed, SpeedLimitPreset.EXPRESS_128))

        // 2. OBD disconnect seamlessly falls back to rounded GPS speed -> CITY_78 APPROACHING
        val (gpsFallback, fromObd2) = WidgetMetricsEngine.resolveDisplaySpeed(
            gpsSpeedKmh = 73.4,
            obdSpeedKmh = 110,
            obdHasLive = false,
            source = SpeedSource.OBD_WITH_GPS_FALLBACK
        )
        assertEquals(73, gpsFallback)
        assertFalse(fromObd2)
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(gpsFallback, SpeedLimitPreset.CITY_78))

        // 3. Corrupt OBD speed (> 255) falls back to GPS -> CITY_78 EXCEEDING; NaN GPS with no OBD -> 0 NORMAL
        val (gpsOnCorruptObd, fromObd3) = WidgetMetricsEngine.resolveDisplaySpeed(
            gpsSpeedKmh = 78.2,
            obdSpeedKmh = 256,
            obdHasLive = true,
            source = SpeedSource.OBD_WITH_GPS_FALLBACK
        )
        assertEquals(78, gpsOnCorruptObd)
        assertFalse(fromObd3)
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(gpsOnCorruptObd, SpeedLimitPreset.CITY_78))

        val (nanGpsSpeed, fromObd4) = WidgetMetricsEngine.resolveDisplaySpeed(
            gpsSpeedKmh = Double.NaN,
            obdSpeedKmh = null,
            obdHasLive = false,
            source = SpeedSource.OBD_WITH_GPS_FALLBACK
        )
        assertEquals(0, nanGpsSpeed)
        assertFalse(fromObd4)
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(nanGpsSpeed, SpeedLimitPreset.CITY_78))

        // 4. Siberian freezing-rain WMO codes (56, 57 freezing drizzle; 66, 67 freezing rain) vs dry cold at -13..+4 C
        val freezingRainWmoCodes = intArrayOf(56, 57, 66, 67)
        for (wmo in freezingRainWmoCodes) {
            assertEquals("WMO $wmo at -13 C", BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-13, wmo))
            for (temp in -12..3) {
                assertEquals("WMO $wmo at $temp C must be HIGH", BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(temp, wmo))
            }
            assertEquals("WMO $wmo at +4 C", BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(4, wmo))
        }
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-5, 0))
    }
}
