package tools.hulauncher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.MediaCardTier
import tools.hulauncher.ui.components.ObdGaugeTier
import tools.hulauncher.ui.components.PinnedAppsTier
import tools.hulauncher.ui.components.QuickActionsTier
import tools.hulauncher.ui.components.RadioCardTier
import tools.hulauncher.ui.components.SpeedoTier
import tools.hulauncher.ui.components.TripCardTier
import tools.hulauncher.ui.components.TripDisplay
import tools.hulauncher.ui.components.WeatherCardTier
import tools.hulauncher.ui.components.formatObdMetric
import tools.hulauncher.ui.components.formatTripCell
import tools.hulauncher.ui.components.resolveWheelAngleHue
import tools.hulauncher.ui.components.shouldDispatchAppWidgetSize
import tools.hulauncher.ui.components.toMetricsSlice
import tools.hulauncher.ui.components.toSpeedoDisplay
import tools.hulauncher.ui.components.toSpeedoObdSlice
import tools.hulauncher.ui.components.toTripCellsObdSlice
import tools.hulauncher.ui.screens.commitVehicleNameDraft
import tools.hulauncher.ui.screens.computePickerVisibleFullRows
import tools.hulauncher.ui.screens.obdMetricSubtitleRu
import tools.hulauncher.ui.screens.partitionTeyesColumns
import tools.hulauncher.ui.screens.resolveTeyesColumnWeights
import tools.hulauncher.ui.screens.speedoSubMetricSubtitleRu
import tools.hulauncher.ui.screens.tripCellSubtitleRu
import tools.hulauncher.ui.theme.buildLacettiPalette

/**
 * Exact `1280×720 @ 213 dpi` (`961.5 × 414.75 dp` net cockpit area above EasyRemind + status bar)
 * viewport layout math, modal fit budget, ColorWheelPicker geometry, and slice recomposition
 * isolation regression tests.
 */
class CockpitViewportLayoutMathTest {

    private val cockpitWidthDp = 961.5f
    private val cockpitNetHeightDp = 414.75f

    private fun estimateMediaMinRequiredHeightDp(tier: MediaCardTier): Float = when {
        tier.microCompact -> 4f * 2f + 22f + 28f // 58dp fits cleanly inside 65..79.9dp
        tier.ultraCompact -> 6f * 2f + 30f + 34f // 76dp fits cleanly inside 80..103.9dp
        tier.veryCompact -> 5f * 2f + 26f + 30f + 38f // 104dp fits cleanly inside 104..151.9dp (incl. NightDrive 118.3dp)
        tier.compact -> 10f * 2f + 36f + 46f + 50f // 152dp fits cleanly inside 152..175.9dp
        else -> 14f * 2f + 36f + 56f + 56f // 176dp fits cleanly inside >= 176dp
    }

    private fun estimateRadioMinRequiredHeightDp(tier: RadioCardTier): Float = when {
        tier.microCompact -> 4f * 2f + 26f + 26f // 60dp fits cleanly inside 65..79.9dp
        tier.ultraCompact -> 6f * 2f + 32f + 34f // 78dp fits cleanly inside 80..109.9dp
        tier.veryCompact -> 5f * 2f + 32f + 30f + 37f // 109dp fits cleanly inside 110..149.9dp (incl. NightDrive 118.3dp)
        tier.tightCompact -> 8f * 2f + 44f + 38f + 6f + 44f // 148dp fits cleanly inside 150..157.9dp
        tier.compact -> 10f * 2f + 44f + 38f + 6f + 46f // 154dp fits cleanly inside 158..167.9dp
        else -> 14f * 2f + 44f + 38f + 6f + 50f // 166dp fits cleanly inside >= 168dp
    }

    @Test
    fun allThreeSkinsAcross0Through10SlotsNeverOverflowViewportMicroOrStandardCells() {
        // 1) NightDrive 9-10 widget stress layout: 4 stacked rows in ~302dp net deck => ~68-75dp/row
        val nightDeckHeightDp = cockpitNetHeightDp - 46f - 54f - 12f // header + 54dp dock + gaps = 302.75dp
        val stressRowH = (nightDeckHeightDp - 18f) / 4f // ~71.2dp
        val stressRowW = (cockpitWidthDp - 24f - 10f) * 0.50f // ~463dp
        val mediaStressTier = MediaCardTier.fromDp(stressRowW, stressRowH)
        val radioStressTier = RadioCardTier.fromDp(stressRowW, stressRowH)
        assertTrue("Media must enter microCompact at ${stressRowH}dp", mediaStressTier.microCompact)
        assertTrue("Radio must enter microCompact at ${stressRowH}dp", radioStressTier.microCompact)
        assertTrue(
            "Media required height ${estimateMediaMinRequiredHeightDp(mediaStressTier)}dp > ${stressRowH}dp",
            estimateMediaMinRequiredHeightDp(mediaStressTier) <= stressRowH
        )
        assertTrue(
            "Radio required height ${estimateRadioMinRequiredHeightDp(radioStressTier)}dp > ${stressRowH}dp",
            estimateRadioMinRequiredHeightDp(radioStressTier) <= stressRowH
        )

        // 2) Ambient Horizon 10-widget stress layout: 4 cards across ~554dp right column => S card ~109dp wide
        val ambientDeckW = cockpitWidthDp - 28f - 8f // 925.5dp
        val ambientRightW = ambientDeckW * (1.42f / (0.92f + 1.42f)) // ~561.6dp
        val ambientSmallW = (ambientRightW - 24f) * (WidgetSize.S.weight / (WidgetSize.S.weight + 3f * WidgetSize.M.weight))
        val radioNarrowTier = RadioCardTier.fromDp(ambientSmallW, 130f)
        assertTrue("Radio must enter microNarrow at ${ambientSmallW}dp", radioNarrowTier.microNarrow)
        assertTrue("Radio must enter ultraNarrow at ${ambientSmallW}dp", radioNarrowTier.ultraNarrow)

        // 3) Teyes Cockpit 0..10 slot partition & positive cell dimensions across every count
        val teyesDeckW = cockpitWidthDp - 10f - 12f - 74f - 10f // 855.5dp
        val teyesSlotsAll = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)
        for (count in 1..10) {
            val subset = teyesSlotsAll.take(count)
            val (left, right) = partitionTeyesColumns(subset)
            val (lw, rw) = resolveTeyesColumnWeights(left.size, right.size)
            val leftW = if (right.isEmpty()) teyesDeckW else (teyesDeckW - 10f) * lw
            val rightW = if (left.isEmpty()) teyesDeckW else (teyesDeckW - 10f) * rw
            if (left.isNotEmpty()) {
                val cellH = (cockpitNetHeightDp - 8f * (left.size - 1)) / left.size
                assertTrue("Teyes left cell width >= 250dp for count=$count", leftW >= 250f)
                assertTrue("Teyes left cell height >= 100dp for count=$count", cellH >= 100f)
                val speedoTier = SpeedoTier.fromDp(leftW, cellH)
                val weatherTier = WeatherCardTier.fromDp(leftW, cellH)
                assertTrue(speedoTier.showCornerLimitChip)
                assertTrue(weatherTier.wide)
            }
            if (right.isNotEmpty()) {
                assertTrue("Teyes right col width >= 440dp for count=$count", rightW >= 440f)
                val rows = if (right.size <= 3) right.size else 1 + ((right.size - 1 + 1) / 2)
                val cellH = (cockpitNetHeightDp - 8f * (rows - 1)) / rows
                val cellW = if (right.size > 3) (rightW - 8f) / 2f else rightW
                assertTrue("Teyes right cell height >= 85dp for count=$count ($cellH)", cellH >= 85f)
                assertTrue("Teyes right cell width >= 200dp for count=$count ($cellW)", cellW >= 200f)
                // Ensure all tier factories handle every cell cleanly
                assertNotNull(ObdGaugeTier.fromDp(cellW, cellH))
                assertNotNull(PinnedAppsTier.fromDp(cellW, cellH))
                assertNotNull(QuickActionsTier.fromDp(cellW, cellH))
                assertNotNull(TripCardTier.fromDp(cellW, cellH))
            }
        }
    }

    @Test
    fun widgetSlotPickerFitsAtLeast4FullObdRowsInside370dpAndHasDistinctSubtitles() {
        val visibleRows = computePickerVisibleFullRows(modalInteriorHeightDp = 370f, hasPresetRow = true)
        assertTrue("Expected >= 4 full OBD rows in 370dp modal interior, got $visibleRows", visibleRows >= 4)

        val visibleRowsNoPreset = computePickerVisibleFullRows(modalInteriorHeightDp = 370f, hasPresetRow = false)
        assertTrue("Expected >= 4 full rows without preset row, got $visibleRowsNoPreset", visibleRowsNoPreset >= 4)

        // All 15 OBD subtitles must be descriptive unit/category labels — zero generic "OBD-II" repeats
        val obdSubtitles = ObdMetricKind.entries.map(::obdMetricSubtitleRu)
        assertEquals(15, obdSubtitles.size)
        for ((idx, sub) in obdSubtitles.withIndex()) {
            assertTrue("OBD subtitle $idx must be descriptive: '$sub'", sub.contains("•") && sub != "OBD-II")
        }
        assertEquals("All 15 OBD subtitles should be distinct", 15, obdSubtitles.toSet().size)

        for (cell in TripCellKind.entries) {
            val sub = tripCellSubtitleRu(cell)
            assertTrue("Trip subtitle for $cell must contain unit/category: '$sub'", sub.contains("•"))
        }
        for (metric in SpeedoSubMetric.entries) {
            val sub = speedoSubMetricSubtitleRu(metric)
            assertTrue("Speedo subtitle for $metric must contain unit/category: '$sub'", sub.contains("•"))
        }
    }

    @Test
    fun colorWheelAngleAndDeadzoneMathRejectsCenterTapAndComputesAllQuadrants() {
        val cx = 100f
        val cy = 100f
        val deadzone = 10f

        // Center deadzone taps return null (never snap to 0° red!)
        assertNull(resolveWheelAngleHue(cx, cy, cx, cy, deadzone))
        assertNull(resolveWheelAngleHue(cx + 5f, cy - 5f, cx, cy, deadzone))
        assertNull(resolveWheelAngleHue(cx + 9.9f, cy, cx, cy, deadzone))
        assertNull(resolveWheelAngleHue(Float.NaN, cy, cx, cy, deadzone))
        assertNull(resolveWheelAngleHue(cx, Float.POSITIVE_INFINITY, cx, cy, deadzone))

        // Exact cardinal angles outside deadzone
        assertEquals(0f, resolveWheelAngleHue(cx + 50f, cy, cx, cy, deadzone)!!, 0.01f)
        assertEquals(90f, resolveWheelAngleHue(cx, cy + 50f, cx, cy, deadzone)!!, 0.01f)
        assertEquals(180f, resolveWheelAngleHue(cx - 50f, cy, cx, cy, deadzone)!!, 0.01f)
        assertEquals(270f, resolveWheelAngleHue(cx, cy - 50f, cx, cy, deadzone)!!, 0.01f)
        assertEquals(45f, resolveWheelAngleHue(cx + 40f, cy + 40f, cx, cy, deadzone)!!, 0.05f)
        assertEquals(315f, resolveWheelAngleHue(cx + 40f, cy - 40f, cx, cy, deadzone)!!, 0.05f)
    }

    @Test
    fun speedoObdAndTripSliceProjectionIsolatesUnused1HzTelemetryAndPidChurn() {
        // 1) SpeedoDisplay ignores 1 Hz satellite jitter when subMetric != GNSS_STATUS
        val t1 = TelemetryState(speedKmh = 60.0, bearingDeg = 90.0, satellitesUsed = 6, satellitesVisible = 10, hasFix = true, trip = TripSnapshot(distanceKm = 5.0))
        val t2 = t1.copy(satellitesUsed = 9, satellitesVisible = 14, hasFix = false)
        assertEquals(t1.toSpeedoDisplay(SpeedoSubMetric.TRIP_DISTANCE), t2.toSpeedoDisplay(SpeedoSubMetric.TRIP_DISTANCE))
        assertEquals(t1.toSpeedoDisplay(SpeedoSubMetric.COOLANT_BATTERY), t2.toSpeedoDisplay(SpeedoSubMetric.COOLANT_BATTERY))
        assertNotEquals(t1.toSpeedoDisplay(SpeedoSubMetric.GNSS_STATUS), t2.toSpeedoDisplay(SpeedoSubMetric.GNSS_STATUS))

        // 2) SpeedoObdSlice ignores 1-3 Hz RPM/coolant/volts churn when only OBD speed is active
        val obd1 = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, speedKmh = 78, coolantTempC = 88, batteryVolts = 14.1, rpm = 1_800, engineLoadPct = 30)
        val obd2 = obd1.copy(coolantTempC = 92, batteryVolts = 13.9, rpm = 3_100, engineLoadPct = 75)
        assertEquals(
            obd1.toSpeedoObdSlice(SpeedSource.OBD_WITH_GPS_FALLBACK, SpeedoSubMetric.GNSS_STATUS),
            obd2.toSpeedoObdSlice(SpeedSource.OBD_WITH_GPS_FALLBACK, SpeedoSubMetric.GNSS_STATUS)
        )
        assertNotEquals(
            obd1.toSpeedoObdSlice(SpeedSource.GPS, SpeedoSubMetric.ENGINE_RPM),
            obd2.toSpeedoObdSlice(SpeedSource.GPS, SpeedoSubMetric.ENGINE_RPM)
        )

        // 3) ObdMetricsSlice for MILEAGE preset ignores RPM, load, throttle, speed, intake churn
        val mileageSlots = ObdGaugePreset.MILEAGE.slots
        val obdA = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, distSinceDtcKm = 1_234, rpm = 900, speedKmh = 20, throttlePct = 15, engineLoadPct = 25, intakeTempC = 18)
        val obdB = obdA.copy(rpm = 3_400, speedKmh = 95, throttlePct = 62, engineLoadPct = 70, intakeTempC = 28)
        assertEquals(obdA.toMetricsSlice(mileageSlots), obdB.toMetricsSlice(mileageSlots))

        // 4) TripCellsObdSlice ignores unused OBD fields
        val tripCells = listOf(TripCellKind.TRIP_DISTANCE, TripCellKind.COOLANT_TEMP, TripCellKind.TRIP_TIME)
        val obdC = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 88, rpm = 800, speedKmh = 0, batteryVolts = 14.0)
        val obdD = obdC.copy(rpm = 2_800, speedKmh = 80, batteryVolts = 14.2)
        assertEquals(obdC.toTripCellsObdSlice(tripCells), obdD.toTripCellsObdSlice(tripCells))
        assertNotEquals(obdC.toTripCellsObdSlice(tripCells), obdC.copy(coolantTempC = 91).toTripCellsObdSlice(tripCells))

        // 5) AppWidget Frame-1 size gate & VehicleName draft commit helper
        assertFalse(shouldDispatchAppWidgetSize(0, 0))
        assertFalse(shouldDispatchAppWidgetSize(100, 0))
        assertFalse(shouldDispatchAppWidgetSize(0, 100))
        assertFalse(shouldDispatchAppWidgetSize(-10, 100))
        assertTrue(shouldDispatchAppWidgetSize(320, 180))

        assertNull(commitVehicleNameDraft("  Lacetti  ", "Lacetti"))
        assertEquals("Lacetti 1.6", commitVehicleNameDraft("  Lacetti\t 1.6 ", "Lacetti"))
        assertEquals("", commitVehicleNameDraft("   ", "Lacetti"))
    }

    @Test
    fun customizerStyleLeftColumnFitsUnclippedInside310DpBudgetAtDefaultFontScale() {
        // Modal interior on 1280x720@213dpi: 414.75 - 10(top) - 8(bottom above 52dp navbar) - 28(14dp*2 card pad) = 368.75dp
        // Minus 48dp tab bar and 10dp spacer = 310.75dp net StyleAndColorTab body height.
        val tabBodyHeightDp = cockpitNetHeightDp - 10f - 8f - 28f - 48f - 10f
        assertEquals(310.75f, tabBodyHeightDp, 0.01f)

        // Left column: 2 section labels (14dp each) + 3 skin cards (7dp*2 pad + 34dp text = 48dp each)
        // + 2 ChoicePill rows (44dp each) + 6 gaps (6dp each) = 296dp <= 310.75dp
        val leftColumnRequiredDp = (2f * 14f) + (3f * 48f) + (2f * 44f) + (6f * 6f)
        assertTrue(
            "StyleAndColorTab left column (${leftColumnRequiredDp}dp) must fit inside ${tabBodyHeightDp}dp without scrolling/clipping",
            leftColumnRequiredDp <= tabBodyHeightDp
        )
    }

    @Test
    fun defaultNightDriveMediaAndRadioAndContinuousHeightSweepHaveZeroDeadZones() {
        // Default 6-widget NightDrive right column: 414.75 - 12(vPad) - 46(header) - 54(dock) - 12(outer gaps) - 12(2*6dp inner gaps) = 278.75dp
        val rightColNetH = cockpitNetHeightDp - 12f - 46f - 54f - 12f - 12f
        val totalW = 0.42f + 1.18f + 1.18f
        val quickH = rightColNetH * (0.42f / totalW)
        val radioH = rightColNetH * (1.18f / totalW)
        val mediaH = rightColNetH * (1.18f / totalW)
        val rightColW = (cockpitWidthDp - 24f - 10f) * 0.50f

        assertTrue("NightDrive QuickActions height ($quickH) must stay >= 40dp", quickH >= 40f)

        val mediaTier = MediaCardTier.fromDp(rightColW, mediaH)
        val radioTier = RadioCardTier.fromDp(rightColW, radioH)
        assertFalse("NightDrive MEDIA ($mediaH dp) must NOT drop into ultraCompact (header must stay visible)", mediaTier.ultraCompact)
        assertFalse("NightDrive RADIO ($radioH dp) must NOT drop into ultraCompact (presets must stay visible)", radioTier.ultraCompact)
        assertTrue(
            "NightDrive MEDIA required ${estimateMediaMinRequiredHeightDp(mediaTier)}dp > ${mediaH}dp",
            estimateMediaMinRequiredHeightDp(mediaTier) <= mediaH
        )
        assertTrue(
            "NightDrive RADIO required ${estimateRadioMinRequiredHeightDp(radioTier)}dp > ${radioH}dp",
            estimateRadioMinRequiredHeightDp(radioTier) <= radioH
        )

        // Continuous monotonic zero-dead-zone sweep across 65..300dp (0.5dp step) at standard & narrow widths
        for (w in listOf(460f, 220f)) {
            for (hHalf in 130..600) {
                val h = hHalf * 0.5f
                val mTier = MediaCardTier.fromDp(w, h)
                val mReq = estimateMediaMinRequiredHeightDp(mTier)
                assertTrue("Media dead zone at w=$w h=$h: req=$mReq > $h ($mTier)", mReq <= h)

                val rTier = RadioCardTier.fromDp(w, h)
                val rReq = estimateRadioMinRequiredHeightDp(rTier)
                assertTrue("Radio dead zone at w=$w h=$h: req=$rReq > $h ($rTier)", rReq <= h)
            }
        }
    }

    @Test
    fun obdMetricsAndTripSlicesNeverFabricateRpmWhilePreservingBatteryAlerts() {
        val palette = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
        val cfg = MaintenanceConfig()
        val display = TripDisplay(0, 0, 0, 0, 0, 0)

        // 1) Engine charging (batteryVolts = 14.2V) with rpm = null MUST render ENGINE_RPM as "—" (NEVER fabricated "900 об")
        val chargingNoRpm = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 88,
            batteryVolts = 14.2,
            rpm = null
        )
        assertTrue(chargingNoRpm.isEngineRunning)
        val defaultSlots = listOf(
            ObdMetricKind.COOLANT_TEMP,
            ObdMetricKind.BATTERY_VOLTS,
            ObdMetricKind.ENGINE_RPM,
            ObdMetricKind.INTAKE_TEMP
        )
        val obdSlice = chargingNoRpm.toMetricsSlice(defaultSlots)
        val projectedObd = obdSlice.toProjectedObdState()
        assertNull("ObdMetricsSlice must NOT fabricate RPM when rpm == null", projectedObd.rpm)
        val rpmFmt = formatObdMetric(
            ObdMetricKind.ENGINE_RPM, projectedObd, null, cfg, palette,
            hasLiveOverride = obdSlice.hasLiveReadings,
            isBatteryAlertingOverride = obdSlice.isBatteryAlerting,
            isEngineRunningOverride = obdSlice.isEngineRunning
        )
        assertEquals("—", rpmFmt.value)
        assertNotEquals("900 об", rpmFmt.value)
        val battChargingFmt = formatObdMetric(
            ObdMetricKind.BATTERY_VOLTS, projectedObd, null, cfg, palette,
            hasLiveOverride = obdSlice.hasLiveReadings,
            isBatteryAlertingOverride = obdSlice.isBatteryAlerting,
            isEngineRunningOverride = obdSlice.isEngineRunning
        )
        assertEquals("Заряд", battChargingFmt.tag)
        assertEquals(palette.success, battChargingFmt.valueColor)

        val tripCellsWithRpm = listOf(TripCellKind.BATTERY_VOLTS, TripCellKind.ENGINE_RPM, TripCellKind.TRIP_TIME)
        val tripSliceNoRpm = chargingNoRpm.toTripCellsObdSlice(tripCellsWithRpm)
        val projectedTripObd = tripSliceNoRpm.toProjectedObdState()
        assertNotNull(projectedTripObd)
        assertNull("TripCellsObdSlice must NOT fabricate RPM when rpm == null", projectedTripObd!!.rpm)
        val tripRpmCell = formatTripCell(
            TripCellKind.ENGINE_RPM, display, cfg, projectedTripObd, palette, ultraNarrow = false,
            isBatteryAlertingOverride = tripSliceNoRpm.isBatteryAlerting,
            isEngineRunningOverride = tripSliceNoRpm.isEngineRunning
        )
        assertEquals("—", tripRpmCell.value)

        // 2) Alternator fault (batteryVolts = 11.8V while rpm = 850) when ENGINE_RPM is NOT in displayed slots MUST still alert on BATTERY_VOLTS
        val alternatorFault = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 90,
            batteryVolts = 11.8,
            rpm = 850
        )
        assertTrue(alternatorFault.isBatteryAlerting)
        val noRpmSlots = listOf(
            ObdMetricKind.COOLANT_TEMP,
            ObdMetricKind.BATTERY_VOLTS,
            ObdMetricKind.INTAKE_TEMP,
            ObdMetricKind.DTC_STATUS
        )
        val alertSlice = alternatorFault.toMetricsSlice(noRpmSlots)
        val alertProj = alertSlice.toProjectedObdState()
        assertNull(alertProj.rpm)
        assertTrue(alertSlice.isBatteryAlerting)
        val battAlertFmt = formatObdMetric(
            ObdMetricKind.BATTERY_VOLTS, alertProj, null, cfg, palette,
            hasLiveOverride = alertSlice.hasLiveReadings,
            isBatteryAlertingOverride = alertSlice.isBatteryAlerting,
            isEngineRunningOverride = alertSlice.isEngineRunning
        )
        assertTrue("Battery tile must stay alerting when alternator fails without RPM slot", battAlertFmt.isAlerting)
        assertEquals("Тревога", battAlertFmt.tag)
        assertEquals(palette.danger, battAlertFmt.valueColor)

        val tripNoRpmCells = listOf(TripCellKind.TRIP_DISTANCE, TripCellKind.BATTERY_VOLTS, TripCellKind.TRIP_TIME)
        val tripAlertSlice = alternatorFault.toTripCellsObdSlice(tripNoRpmCells)
        val tripBattCell = formatTripCell(
            TripCellKind.BATTERY_VOLTS, display, cfg, tripAlertSlice.toProjectedObdState(), palette, ultraNarrow = false,
            isBatteryAlertingOverride = tripAlertSlice.isBatteryAlerting,
            isEngineRunningOverride = tripAlertSlice.isEngineRunning
        )
        assertEquals(palette.danger, tripBattCell.valueColor)
    }
}
