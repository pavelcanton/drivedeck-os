package tools.hulauncher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.KeypadInputMode
import tools.hulauncher.ui.components.KeypadKey
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.SpeedoDisplay
import tools.hulauncher.ui.components.SpeedoObdSlice
import tools.hulauncher.ui.components.TripDisplay
import tools.hulauncher.ui.components.applyKeypadKey
import tools.hulauncher.ui.components.formatDateMaskRu
import tools.hulauncher.ui.components.formatDigitGrouping
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.SpeedoMetricFormatter
import tools.hulauncher.ui.components.TripMetricFormatter
import tools.hulauncher.ui.components.WeatherMetricFormatter
import tools.hulauncher.ui.components.parseKeypadInt
import tools.hulauncher.ui.components.resolveInitialDateDigits
import tools.hulauncher.ui.components.shouldRenderTripObdStrip
import tools.hulauncher.ui.theme.buildLacettiPalette

class WidgetFormattersAndKeypadInteractionsTest {

    private val palette = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
    private val defaultCfg = MaintenanceConfig(
        odometerBaseKm = 157_900.0,
        serviceStartOdoKm = 155_000.0,
        serviceIntervalKm = 7_500
    )

    private fun liveObd(
        coolant: Int? = 88,
        volts: Double? = 14.1,
        rpm: Int? = 2_300,
        speed: Int? = 78,
        intake: Int? = 22,
        load: Int? = 44,
        throttle: Int? = 35,
        map: Int? = 48,
        timing: Double? = 12.5,
        stft: Double? = -2.3,
        distDtc: Int? = 12_345,
        milOn: Boolean? = false,
        dtcCount: Int? = 0,
        unsupported: Set<ObdPid> = emptySet()
    ) = ObdLiveState(
        enabled = true,
        status = ObdConnectionStatus.CONNECTED,
        coolantTempC = coolant,
        batteryVolts = volts,
        rpm = rpm,
        speedKmh = speed,
        intakeTempC = intake,
        engineLoadPct = load,
        throttlePct = throttle,
        intakeMapKpa = map,
        timingAdvanceDeg = timing,
        shortFuelTrimPct = stft,
        distSinceDtcKm = distDtc,
        milOn = milOn,
        dtcCount = dtcCount,
        unsupportedPids = unsupported
    )

    // =========================================================================
    // Group 1: toTripDisplay + core formatObdMetric + [LOW-2b] NaN safety (5 tests)
    // =========================================================================

    @Test
    fun toTripDisplayAndCoreObdFormattersNominalReadings() {
        val tele = TelemetryState(
            trip = TripSnapshot(distanceKm = 12.36, elapsedMs = 3_900_000L, avgSpeedKmh = 45.2, maxSpeedKmh = 108.4),
            lifetimeGpsKm = 75.4,
            lifetimeEngineSec = 11_100L
        )
        assertEquals(TripDisplay(124, 65, 45, 108, 754, 185), TripMetricFormatter.projectDisplay(tele))

        val obd = liveObd()
        val coolant = ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, obd, tele, defaultCfg, palette)
        assertEquals("88°C", coolant.value)
        assertEquals("88°", coolant.compactValue)
        assertTrue(coolant.hasReading && !coolant.isAlerting)

        val batt = ObdMetricFormatter.formatTile(ObdMetricKind.BATTERY_VOLTS, obd, tele, defaultCfg, palette)
        assertEquals("14.1V", batt.value)
        assertEquals("Заряд", batt.tag)
        assertEquals(palette.success, batt.valueColor)

        val rpmFmt = ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_RPM, obd, tele, defaultCfg, palette)
        assertEquals("2300 об", rpmFmt.value)
        assertEquals("2300", rpmFmt.compactValue)

        val spdFmt = ObdMetricFormatter.formatTile(ObdMetricKind.OBD_SPEED, obd, tele, defaultCfg, palette)
        assertEquals("78 км/ч", spdFmt.value)
        assertEquals("78", spdFmt.compactValue)
        assertNotNull(spdFmt.barFraction)
    }

    @Test
    fun coreObdFormattersExactThermalRpmBatteryAndBarBoundaries() {
        // Coolant zones: 49 COLD, 50 NORMAL, 100 NORMAL, 101 WARM, 107 WARM, 108 OVERHEAT
        assertEquals(palette.cold, ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, liveObd(coolant = 49), null, defaultCfg, palette).valueColor)
        assertEquals(palette.textHero, ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, liveObd(coolant = 50), null, defaultCfg, palette).valueColor)
        assertEquals(palette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, liveObd(coolant = 101), null, defaultCfg, palette).valueColor)
        val overheat = ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, liveObd(coolant = 108), null, defaultCfg, palette)
        assertEquals(palette.danger, overheat.valueColor)
        assertTrue(overheat.isAlerting)

        // RPM thresholds: 4199 accent, 4200 warning, 5499 warning, 5500 danger
        assertEquals(palette.accent, ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_RPM, liveObd(rpm = 4_199), null, defaultCfg, palette).barColor)
        assertEquals(palette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_RPM, liveObd(rpm = 4_200), null, defaultCfg, palette).barColor)
        val redline = ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_RPM, liveObd(rpm = 5_500), null, defaultCfg, palette)
        assertEquals(palette.danger, redline.barColor)
        assertEquals(palette.danger, redline.valueColor)

        // Battery ACC vs Charging vs Alerting
        val acc = ObdMetricFormatter.formatTile(ObdMetricKind.BATTERY_VOLTS, liveObd(volts = 12.6, rpm = 0), null, defaultCfg, palette)
        assertEquals("ACC", acc.tag)
        assertEquals(palette.textHero, acc.valueColor)
        val lowRunning = ObdMetricFormatter.formatTile(ObdMetricKind.BATTERY_VOLTS, liveObd(volts = 11.8, rpm = 900), null, defaultCfg, palette)
        assertEquals("Тревога", lowRunning.tag)
        assertEquals(palette.danger, lowRunning.valueColor)
        assertTrue(lowRunning.isAlerting)
    }

    @Test
    fun toTripDisplayAndFormatObdMetricNonFiniteDoubleSafetyLow2b() {
        // [LOW-2b]: NaN / ±Inf doubles MUST NEVER throw IllegalArgumentException in .roundToInt()!
        val hostileTele = TelemetryState(
            trip = TripSnapshot(
                distanceKm = Double.NaN,
                elapsedMs = -5_000L,
                avgSpeedKmh = Double.POSITIVE_INFINITY,
                maxSpeedKmh = Double.NEGATIVE_INFINITY
            ),
            lifetimeGpsKm = Double.NaN,
            lifetimeEngineSec = Long.MAX_VALUE
        )
        val display = TripMetricFormatter.projectDisplay(hostileTele)
        assertEquals(0, display.distTenths)
        assertEquals(0, display.totalMinutes)
        assertEquals(0, display.avgInt)
        assertEquals(0, display.maxInt)
        assertEquals(0, display.lifetimeGpsTenthsKm)
        assertEquals(Int.MAX_VALUE, display.lifetimeEngineMins)

        val infTele = TelemetryState(
            trip = TripSnapshot(distanceKm = Double.POSITIVE_INFINITY, avgSpeedKmh = -10.0, maxSpeedKmh = Double.NaN),
            lifetimeGpsKm = Double.NEGATIVE_INFINITY,
            lifetimeEngineSec = -100L
        )
        assertEquals(TripDisplay(0, 0, 0, 0, 0, 0), TripMetricFormatter.projectDisplay(infTele))

        // formatObdMetric TRIP_DISTANCE & non-finite OBD doubles never throw
        val tripNan = ObdMetricFormatter.formatTile(ObdMetricKind.TRIP_DISTANCE, liveObd(), hostileTele, defaultCfg, palette)
        assertEquals("0.0 км", tripNan.value)
        val tripInf = ObdMetricFormatter.formatTile(ObdMetricKind.TRIP_DISTANCE, liveObd(), infTele, defaultCfg, palette)
        assertEquals("0.0 км", tripInf.value)

        val badDoublesObd = liveObd(
            volts = Double.NaN,
            timing = Double.POSITIVE_INFINITY,
            stft = Double.NEGATIVE_INFINITY
        )
        assertEquals("—", ObdMetricFormatter.formatTile(ObdMetricKind.BATTERY_VOLTS, badDoublesObd, hostileTele, defaultCfg, palette).value)
        assertFalse(ObdMetricFormatter.formatTile(ObdMetricKind.BATTERY_VOLTS, badDoublesObd, hostileTele, defaultCfg, palette).hasReading)
        assertEquals("—", ObdMetricFormatter.formatTile(ObdMetricKind.TIMING_ADVANCE, badDoublesObd, hostileTele, defaultCfg, palette).value)
        assertEquals("—", ObdMetricFormatter.formatTile(ObdMetricKind.SHORT_FUEL_TRIM, badDoublesObd, hostileTele, defaultCfg, palette).value)
    }

    @Test
    fun coreObdFormattersOfflineToConnectedToUnsupportedSequence() {
        val offline = ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING, speedKmh = 50)
        val offFmt = ObdMetricFormatter.formatTile(ObdMetricKind.OBD_SPEED, offline, null, defaultCfg, palette)
        assertEquals("—", offFmt.value)
        assertFalse(offFmt.hasReading)

        val live = liveObd(speed = 65)
        val liveFmt = ObdMetricFormatter.formatTile(ObdMetricKind.OBD_SPEED, live, null, defaultCfg, palette)
        assertEquals("65 км/ч", liveFmt.value)
        assertTrue(liveFmt.hasReading)

        val unsup = live.copy(speedKmh = null, unsupportedPids = setOf(ObdPid.VEHICLE_SPEED))
        val unsupFmt = ObdMetricFormatter.formatTile(ObdMetricKind.OBD_SPEED, unsup, null, defaultCfg, palette)
        assertEquals("Н/Д", unsupFmt.value)
        assertEquals("Нет в ЭБУ", unsupFmt.tag)
        assertFalse(unsupFmt.hasReading)
    }

    @Test
    fun toTripDisplayAndCoreFormattersDeterminismAndNullTelemetry() {
        val obd = liveObd()
        val f1 = ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, obd, null, defaultCfg, palette)
        val f2 = ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, obd, null, defaultCfg, palette)
        assertEquals(f1, f2)
        val t = TelemetryState(trip = TripSnapshot(distanceKm = 5.5, elapsedMs = 600_000L, avgSpeedKmh = 33.0, maxSpeedKmh = 60.0))
        assertEquals(TripMetricFormatter.projectDisplay(t), TripMetricFormatter.projectDisplay(t))
    }

    // =========================================================================
    // Group 2: Extended + hybrid formatObdMetric (5 tests)
    // =========================================================================

    @Test
    fun extendedObdFormattersNominalReadingsAcrossAllExtendedPids() {
        val obd = liveObd()
        assertEquals("22°C", ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_TEMP, obd, null, defaultCfg, palette).value)
        assertEquals("44%", ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_LOAD, obd, null, defaultCfg, palette).value)
        assertEquals("35%", ObdMetricFormatter.formatTile(ObdMetricKind.THROTTLE_POS, obd, null, defaultCfg, palette).value)
        assertEquals("48 кПа", ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_MAP, obd, null, defaultCfg, palette).value)
        assertEquals("+12.5°", ObdMetricFormatter.formatTile(ObdMetricKind.TIMING_ADVANCE, obd, null, defaultCfg, palette).value)
        assertEquals("-2.3%", ObdMetricFormatter.formatTile(ObdMetricKind.SHORT_FUEL_TRIM, obd, null, defaultCfg, palette).value)
        assertEquals("12 345 км", ObdMetricFormatter.formatTile(ObdMetricKind.OBD_DIST_DTC, obd, null, defaultCfg, palette).value)
        val dtcOk = ObdMetricFormatter.formatTile(ObdMetricKind.DTC_STATUS, obd, null, defaultCfg, palette)
        assertEquals("OK (0)", dtcOk.value)
        assertEquals("OK", dtcOk.compactValue)
        assertEquals("Чисто", dtcOk.tag)
        assertFalse(dtcOk.isAlerting)
    }

    @Test
    fun extendedObdFormattersExactThresholdColorsTagsAndZeroSignBoundary() {
        // INTAKE_TEMP: <0 cold, 0..54 hero, >=55 warning
        assertEquals(palette.cold, ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_TEMP, liveObd(intake = -1), null, defaultCfg, palette).valueColor)
        assertEquals(palette.textHero, ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_TEMP, liveObd(intake = 0), null, defaultCfg, palette).valueColor)
        assertEquals(palette.textHero, ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_TEMP, liveObd(intake = 54), null, defaultCfg, palette).valueColor)
        assertEquals(palette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_TEMP, liveObd(intake = 55), null, defaultCfg, palette).valueColor)

        // ENGINE_LOAD: <65 accent, 65..84 warning, >=85 danger
        assertEquals(palette.accent, ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_LOAD, liveObd(load = 64), null, defaultCfg, palette).barColor)
        assertEquals(palette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_LOAD, liveObd(load = 65), null, defaultCfg, palette).barColor)
        assertEquals(palette.danger, ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_LOAD, liveObd(load = 85), null, defaultCfg, palette).barColor)

        // THROTTLE_POS: <80 accentSecondary, >=80 warning
        assertEquals(palette.accentSecondary, ObdMetricFormatter.formatTile(ObdMetricKind.THROTTLE_POS, liveObd(throttle = 79), null, defaultCfg, palette).barColor)
        assertEquals(palette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.THROTTLE_POS, liveObd(throttle = 80), null, defaultCfg, palette).barColor)

        // INTAKE_MAP: <=38 "ХХ", 39..89 null, >=90 "Полн."
        assertEquals("ХХ", ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_MAP, liveObd(map = 38), null, defaultCfg, palette).tag)
        assertNull(ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_MAP, liveObd(map = 39), null, defaultCfg, palette).tag)
        assertEquals("Полн.", ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_MAP, liveObd(map = 90), null, defaultCfg, palette).tag)

        // TIMING_ADVANCE: < -5.0 warning, >= -5.0 hero, abs < 0.05 -> "0.0°"
        assertEquals(palette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.TIMING_ADVANCE, liveObd(timing = -5.1), null, defaultCfg, palette).valueColor)
        assertEquals(palette.textHero, ObdMetricFormatter.formatTile(ObdMetricKind.TIMING_ADVANCE, liveObd(timing = -5.0), null, defaultCfg, palette).valueColor)
        assertEquals("0.0°", ObdMetricFormatter.formatTile(ObdMetricKind.TIMING_ADVANCE, liveObd(timing = -0.04), null, defaultCfg, palette).value)

        // SHORT_FUEL_TRIM: <8 success/"Норма", 8..14.9 warning/"Вним.", >=15 danger/"Откл.", abs < 0.05 -> "0.0%"
        val stftOk = ObdMetricFormatter.formatTile(ObdMetricKind.SHORT_FUEL_TRIM, liveObd(stft = 0.03), null, defaultCfg, palette)
        assertEquals("0.0%", stftOk.value)
        assertEquals("Норма", stftOk.tag)
        assertEquals(palette.success, stftOk.valueColor)
        val stftWarn = ObdMetricFormatter.formatTile(ObdMetricKind.SHORT_FUEL_TRIM, liveObd(stft = -8.0), null, defaultCfg, palette)
        assertEquals("Вним.", stftWarn.tag)
        assertEquals(palette.warning, stftWarn.valueColor)
        val stftBad = ObdMetricFormatter.formatTile(ObdMetricKind.SHORT_FUEL_TRIM, liveObd(stft = 15.0), null, defaultCfg, palette)
        assertEquals("Откл.", stftBad.tag)
        assertEquals(palette.danger, stftBad.valueColor)
    }

    @Test
    fun dtcStatusAndUnsupportedAndNonFiniteExtendedMetricHandling() {
        val milOnly = ObdMetricFormatter.formatTile(ObdMetricKind.DTC_STATUS, liveObd(milOn = true, dtcCount = 0), null, defaultCfg, palette)
        assertEquals("CHECK", milOnly.value)
        assertEquals("CHECK", milOnly.compactValue)
        assertEquals("Ошибки", milOnly.tag)
        assertTrue(milOnly.isAlerting && milOnly.hasReading)

        val milWithCodes = ObdMetricFormatter.formatTile(ObdMetricKind.DTC_STATUS, liveObd(milOn = true, dtcCount = 3), null, defaultCfg, palette)
        assertEquals("CHECK: 3", milWithCodes.value)
        assertEquals("CHK:3", milWithCodes.compactValue)
        assertTrue(milWithCodes.isAlerting)

        val dtcMissing = ObdMetricFormatter.formatTile(ObdMetricKind.DTC_STATUS, liveObd(milOn = null, dtcCount = null), null, defaultCfg, palette)
        assertEquals("—", dtcMissing.value)
        assertFalse(dtcMissing.hasReading)

        val unsup = liveObd(unsupported = setOf(ObdPid.INTAKE_MAP, ObdPid.SHORT_FUEL_TRIM, ObdPid.DIST_SINCE_DTC))
        for (kind in listOf(ObdMetricKind.INTAKE_MAP, ObdMetricKind.SHORT_FUEL_TRIM, ObdMetricKind.OBD_DIST_DTC)) {
            val fmt = ObdMetricFormatter.formatTile(kind, unsup, null, defaultCfg, palette)
            assertEquals("Н/Д", fmt.value)
            assertEquals("Нет в ЭБУ", fmt.tag)
        }
    }

    @Test
    fun hybridMetricsRenderEvenWhenObdDisconnectedAndTrackOilAlertTransitions() {
        val offline = ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED)
        val teleOk = TelemetryState(trip = TripSnapshot(distanceKm = 42.3), lifetimeGpsKm = 100.0)

        val odo = ObdMetricFormatter.formatTile(ObdMetricKind.GPS_ODOMETER, offline, teleOk, defaultCfg, palette)
        assertTrue(odo.hasReading)
        assertEquals("158 000 км", odo.value)

        val oilOk = ObdMetricFormatter.formatTile(ObdMetricKind.OIL_REMAINING, offline, teleOk, defaultCfg, palette)
        assertEquals("Масло", oilOk.tag)
        assertEquals(palette.textHero, oilOk.valueColor)
        assertFalse(oilOk.isAlerting)

        // Advance GPS km into WARNING (<= 500 km remaining: 155_000 + 7_500 = 162_500; 157_900 + 4_200 = 162_100 -> 400 km rem)
        val oilWarn = ObdMetricFormatter.formatTile(ObdMetricKind.OIL_REMAINING, offline, TelemetryState(lifetimeGpsKm = 4_200.0), defaultCfg, palette)
        assertEquals("Скоро", oilWarn.tag)
        assertEquals(palette.warning, oilWarn.valueColor)
        assertFalse(oilWarn.isAlerting)

        // Advance past interval -> OVERDUE ("ТО!", isAlerting = true)
        val oilOverdue = ObdMetricFormatter.formatTile(ObdMetricKind.OIL_REMAINING, offline, TelemetryState(lifetimeGpsKm = 5_000.0), defaultCfg, palette)
        assertEquals("ТО!", oilOverdue.value)
        assertEquals("Проср.", oilOverdue.tag)
        assertEquals(palette.danger, oilOverdue.valueColor)
        assertTrue(oilOverdue.isAlerting)
    }

    @Test
    fun extendedAndHybridFormattersNullTelemetryResilienceAndDeterminism() {
        val offline = ObdLiveState()
        val tripNull = ObdMetricFormatter.formatTile(ObdMetricKind.TRIP_DISTANCE, offline, null, defaultCfg, palette)
        assertEquals("0.0 км", tripNull.value)
        assertTrue(tripNull.hasReading)

        val odoNull = ObdMetricFormatter.formatTile(ObdMetricKind.GPS_ODOMETER, offline, null, defaultCfg, palette)
        assertEquals("157 900 км", odoNull.value)
        assertEquals(odoNull, ObdMetricFormatter.formatTile(ObdMetricKind.GPS_ODOMETER, offline, null, defaultCfg, palette))
    }

    // =========================================================================
    // Group 3: All 11 formatTripCell kinds (5 tests)
    // =========================================================================

    @Test
    fun formatTripCellNominalAllElevenKinds() {
        val disp = TripDisplay(distTenths = 154, totalMinutes = 85, avgInt = 52, maxInt = 112, lifetimeGpsTenthsKm = 1_000, lifetimeEngineMins = 305)
        val obd = liveObd()
        assertEquals("15.4 км", TripMetricFormatter.formatCell(TripCellKind.TRIP_DISTANCE, disp, defaultCfg, obd, palette, false).value)
        assertEquals("01:25", TripMetricFormatter.formatCell(TripCellKind.TRIP_TIME, disp, defaultCfg, obd, palette, false).value)
        assertEquals("52/112", TripMetricFormatter.formatCell(TripCellKind.AVG_MAX_SPEED, disp, defaultCfg, obd, palette, false).value)
        assertEquals("158 000 км", TripMetricFormatter.formatCell(TripCellKind.ODOMETER, disp, defaultCfg, obd, palette, false).value)
        assertEquals("4 500 км", TripMetricFormatter.formatCell(TripCellKind.OIL_REMAINING, disp, defaultCfg, obd, palette, false).value)
        assertEquals("5 ч", TripMetricFormatter.formatCell(TripCellKind.MOTO_HOURS, disp, defaultCfg, obd, palette, false).value)
        assertEquals("88°C", TripMetricFormatter.formatCell(TripCellKind.COOLANT_TEMP, disp, defaultCfg, obd, palette, false).value)
        assertEquals("14.1V", TripMetricFormatter.formatCell(TripCellKind.BATTERY_VOLTS, disp, defaultCfg, obd, palette, false).value)
        assertEquals("2300 об", TripMetricFormatter.formatCell(TripCellKind.ENGINE_RPM, disp, defaultCfg, obd, palette, false).value)
        assertEquals("78 км/ч", TripMetricFormatter.formatCell(TripCellKind.OBD_SPEED, disp, defaultCfg, obd, palette, false).value)
        assertEquals("12 345 км", TripMetricFormatter.formatCell(TripCellKind.OBD_DIST_DTC, disp, defaultCfg, obd, palette, false).value)
    }

    @Test
    fun formatTripCellTimePaddingUltraNarrowAndOilThresholds() {
        assertEquals("00:00", TripMetricFormatter.formatCell(TripCellKind.TRIP_TIME, TripDisplay(0, 0, 0, 0, 0, 0), defaultCfg, null, palette, false).value)
        assertEquals("09:05", TripMetricFormatter.formatCell(TripCellKind.TRIP_TIME, TripDisplay(0, 545, 0, 0, 0, 0), defaultCfg, null, palette, false).value)
        assertEquals("100:59", TripMetricFormatter.formatCell(TripCellKind.TRIP_TIME, TripDisplay(0, 6_059, 0, 0, 0, 0), defaultCfg, null, palette, false).value)

        val avgNarrow = TripMetricFormatter.formatCell(TripCellKind.AVG_MAX_SPEED, TripDisplay(0, 0, 45, 108, 0, 0), defaultCfg, null, palette, ultraNarrow = true)
        assertEquals("45/108 км/ч", avgNarrow.value)
        assertEquals("45/108", avgNarrow.compactValue)

        assertEquals("1 ч", TripMetricFormatter.formatCell(TripCellKind.MOTO_HOURS, TripDisplay(0, 0, 0, 0, 0, 119), defaultCfg, null, palette, false).value)
        assertEquals("2 ч", TripMetricFormatter.formatCell(TripCellKind.MOTO_HOURS, TripDisplay(0, 0, 0, 0, 0, 120), defaultCfg, null, palette, false).value)

        val oilOverdue = TripMetricFormatter.formatCell(TripCellKind.OIL_REMAINING, TripDisplay(0, 0, 0, 0, 50_000, 0), defaultCfg, null, palette, false)
        assertEquals("ТО!", oilOverdue.value)
        assertEquals(palette.danger, oilOverdue.valueColor)
    }

    @Test
    fun formatTripCellObdOfflineNullAndUnsupportedPidMatrix() {
        val disp = TripDisplay(10, 10, 20, 40, 10, 60)
        val obdKinds = listOf(
            TripCellKind.COOLANT_TEMP,
            TripCellKind.BATTERY_VOLTS,
            TripCellKind.ENGINE_RPM,
            TripCellKind.OBD_SPEED,
            TripCellKind.OBD_DIST_DTC
        )
        val offline = ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING, coolantTempC = 90)
        for (kind in obdKinds) {
            assertEquals("—", TripMetricFormatter.formatCell(kind, disp, defaultCfg, null, palette, false).value)
            assertEquals(palette.textMuted, TripMetricFormatter.formatCell(kind, disp, defaultCfg, offline, palette, false).valueColor)
        }

        val unsup = liveObd(unsupported = setOf(ObdPid.ENGINE_RPM, ObdPid.VEHICLE_SPEED, ObdPid.DIST_SINCE_DTC))
        for (kind in listOf(TripCellKind.ENGINE_RPM, TripCellKind.OBD_SPEED, TripCellKind.OBD_DIST_DTC)) {
            val fmt = TripMetricFormatter.formatCell(kind, disp, defaultCfg, unsup, palette, false)
            assertEquals("Н/Д", fmt.value)
            assertEquals("Н/Д", fmt.compactValue)
            assertEquals(palette.textSecondary, fmt.valueColor)
        }
    }

    @Test
    fun formatTripCellBatteryAndCoolantStateColorProgression() {
        val disp = TripDisplay(0, 0, 0, 0, 0, 0)
        assertEquals(palette.textHero, TripMetricFormatter.formatCell(TripCellKind.BATTERY_VOLTS, disp, defaultCfg, liveObd(volts = 12.6, rpm = 0), palette, false).valueColor)
        assertEquals(palette.success, TripMetricFormatter.formatCell(TripCellKind.BATTERY_VOLTS, disp, defaultCfg, liveObd(volts = 14.2, rpm = 850), palette, false).valueColor)
        assertEquals(palette.danger, TripMetricFormatter.formatCell(TripCellKind.BATTERY_VOLTS, disp, defaultCfg, liveObd(volts = 11.7, rpm = 850), palette, false).valueColor)

        assertEquals(palette.cold, TripMetricFormatter.formatCell(TripCellKind.COOLANT_TEMP, disp, defaultCfg, liveObd(coolant = 35), palette, false).valueColor)
        assertEquals(palette.textHero, TripMetricFormatter.formatCell(TripCellKind.COOLANT_TEMP, disp, defaultCfg, liveObd(coolant = 88), palette, false).valueColor)
        assertEquals(palette.warning, TripMetricFormatter.formatCell(TripCellKind.COOLANT_TEMP, disp, defaultCfg, liveObd(coolant = 100), palette, false).valueColor)
        assertEquals(palette.danger, TripMetricFormatter.formatCell(TripCellKind.COOLANT_TEMP, disp, defaultCfg, liveObd(coolant = 110), palette, false).valueColor)
    }

    @Test
    fun formatTripCellDeterminismAndCompactFallbackConsistency() {
        val disp = TripDisplay(256, 125, 48, 99, 500, 600)
        val obd = liveObd()
        for (kind in TripCellKind.entries) {
            for (narrow in listOf(false, true)) {
                val a = TripMetricFormatter.formatCell(kind, disp, defaultCfg, obd, palette, narrow)
                val b = TripMetricFormatter.formatCell(kind, disp, defaultCfg, obd, palette, narrow)
                assertEquals(a, b)
                assertTrue(a.label.isNotBlank() && a.value.isNotBlank() && a.compactValue.isNotBlank())
            }
        }
    }

    // =========================================================================
    // Group 4: TelemetryAndUtilityWidgets helpers (5 tests)
    // =========================================================================

    @Test
    fun resolveSpeedoSubMetricNominalAllSevenModesAndVeryCompactVariants() {
        val disp = SpeedoDisplay(60, "С", satellitesVisible = 12, satellitesUsed = 8, hasFix = true, tripDistTenths = 124, tripMins = 65, lifetimeGpsTenthsKm = 1_000, lifetimeEngineMins = 180)
        val obd = SpeedoObdSlice(hasLive = true, speedKmh = 62, coolantTempC = 88, batteryTenths = 141, rpm = 2_100, distSinceDtcKm = 12_345)

        assertEquals("GNSS 8/12" to palette.success, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.GNSS_STATUS, disp, obd, defaultCfg, false, palette))
        assertEquals("88° • 14.1V" to palette.accentText, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.COOLANT_BATTERY, disp, obd, defaultCfg, false, palette))
        assertEquals("2100 об" to palette.accentText, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.ENGINE_RPM, disp, obd, defaultCfg, false, palette))
        assertEquals("Путь 12.4 км" to palette.accentText, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.TRIP_DISTANCE, disp, obd, defaultCfg, false, palette))
        assertEquals("12.4 км" to palette.accentText, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.TRIP_DISTANCE, disp, obd, defaultCfg, true, palette))
        assertEquals("ТО 4 500 км" to palette.success, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OIL_REMAINING, disp, obd, defaultCfg, false, palette))
        assertEquals("ТО 4 500" to palette.success, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OIL_REMAINING, disp, obd, defaultCfg, true, palette))
        assertEquals("В пути 01:05" to palette.accentText, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.TRIP_TIME, disp, obd, defaultCfg, false, palette))
        assertEquals("01:05" to palette.accentText, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.TRIP_TIME, disp, obd, defaultCfg, true, palette))
        assertEquals("OBD 12 345 км" to palette.accentText, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OBD_DIST_DTC, disp, obd, defaultCfg, false, palette))
    }

    @Test
    fun isOfflineIceCacheFreshExact360MinuteAndClockRollbackBoundaries() {
        val baseMin = 30_000_000L
        assertTrue(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, baseMin * 60_000L))
        assertTrue(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, baseMin * 60_000L + 59_999L))
        assertTrue(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin + 360L, baseMin * 60_000L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin + 361L, baseMin * 60_000L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin - 1L, baseMin * 60_000L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, 0L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, -60_000L))
    }

    @Test
    fun resolveSpeedoSubMetricEdgeCasesNegativeBatteryUnsupportedAndOffline() {
        val noSatsFix = SpeedoDisplay(0, "С", satellitesVisible = 0, satellitesUsed = 0, hasFix = true)
        val noFix = SpeedoDisplay(0, "С", satellitesVisible = 0, satellitesUsed = 0, hasFix = false)
        assertEquals("GPS OK" to palette.success, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.GNSS_STATUS, noSatsFix, SpeedoObdSlice(), defaultCfg, false, palette))
        assertEquals("Поиск GPS" to palette.warning, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.GNSS_STATUS, noFix, SpeedoObdSlice(), defaultCfg, false, palette))

        // Partial & negative battery tenths + alerting color
        assertEquals("ОЖ 88°C" to palette.accentText, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.COOLANT_BATTERY, noFix, SpeedoObdSlice(hasLive = true, coolantTempC = 88), defaultCfg, false, palette))
        assertEquals("АКБ -12.5V" to palette.danger, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.COOLANT_BATTERY, noFix, SpeedoObdSlice(hasLive = true, batteryTenths = -125, isBatteryAlerting = true), defaultCfg, false, palette))
        assertEquals("OBD —" to palette.textSecondary, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.COOLANT_BATTERY, noFix, SpeedoObdSlice(hasLive = false, coolantTempC = 90), defaultCfg, false, palette))
        assertEquals("OBD —" to palette.textSecondary, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.ENGINE_RPM, noFix, SpeedoObdSlice(hasLive = true, rpm = null), defaultCfg, false, palette))
        assertEquals("OBD Н/Д" to palette.textSecondary, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OBD_DIST_DTC, noFix, SpeedoObdSlice(hasLive = true, distUnsupported = true), defaultCfg, false, palette))
        assertEquals("OBD —" to palette.textSecondary, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OBD_DIST_DTC, noFix, SpeedoObdSlice(hasLive = false), defaultCfg, false, palette))
    }

    @Test
    fun formatWeatherDetailLineAllThreeModesCompactAndMissingOptionalFallbacks() {
        val full = WeatherInfo(tempC = 4, feelsLikeC = 2, minC = -1, maxC = 7, windKmh = 12, wmoCode = 3, conditionRu = "Пасмурно", iconSymbol = "☁", updatedAtMs = 1_000L, humidityPercent = 64, pressureMmHg = 758)
        assertEquals("-1°..7° • Ветер 12 км/ч", WeatherMetricFormatter.formatDetailLine(full, WeatherDetailMode.RANGE_AND_WIND, compact = false))
        assertEquals("-1°..7° • 12 км/ч", WeatherMetricFormatter.formatDetailLine(full, WeatherDetailMode.RANGE_AND_WIND, compact = true))
        assertEquals("Ощущ. +2° • Влажн. 64%", WeatherMetricFormatter.formatDetailLine(full, WeatherDetailMode.FEELS_AND_HUMIDITY, compact = false))
        assertEquals("Ощущ. +2° • 64%", WeatherMetricFormatter.formatDetailLine(full, WeatherDetailMode.FEELS_AND_HUMIDITY, compact = true))
        assertEquals("758 мм • Ветер 12 км/ч", WeatherMetricFormatter.formatDetailLine(full, WeatherDetailMode.PRESSURE_AND_WIND, compact = false))
        assertEquals("758 мм • 12 км/ч", WeatherMetricFormatter.formatDetailLine(full, WeatherDetailMode.PRESSURE_AND_WIND, compact = true))

        // Missing humidity/pressure degrade gracefully + non-positive feelsLike has no '+' prefix
        val minimal = full.copy(feelsLikeC = 0, humidityPercent = null, pressureMmHg = null)
        assertEquals("Ощущ. 0° • Ветер 12 км/ч", WeatherMetricFormatter.formatDetailLine(minimal, WeatherDetailMode.FEELS_AND_HUMIDITY, compact = false))
        assertEquals("Ощущ. 0° • 12 км/ч", WeatherMetricFormatter.formatDetailLine(minimal, WeatherDetailMode.FEELS_AND_HUMIDITY, compact = true))
        assertEquals("-1°..7° • Ветер 12 км/ч", WeatherMetricFormatter.formatDetailLine(minimal, WeatherDetailMode.PRESSURE_AND_WIND, compact = false))
    }

    @Test
    fun speedoSubMetricOilAlertTransitionsAndDeterminism() {
        val warnDisp = SpeedoDisplay(0, "С", 0, 0, true, lifetimeGpsTenthsKm = 42_000)
        val warn = SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OIL_REMAINING, warnDisp, SpeedoObdSlice(), defaultCfg, false, palette)
        assertEquals(palette.warning, warn.second)
        assertEquals(warn, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OIL_REMAINING, warnDisp, SpeedoObdSlice(), defaultCfg, false, palette))

        val overdueDisp = SpeedoDisplay(0, "С", 0, 0, true, lifetimeGpsTenthsKm = 50_000)
        assertEquals("ТО!" to palette.danger, SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OIL_REMAINING, overdueDisp, SpeedoObdSlice(), defaultCfg, false, palette))
    }

    // =========================================================================
    // Group 5: NumericKeypadOverlay (10 tests)
    // =========================================================================

    @Test
    fun applyKeypadKeyNominalDigitBackspaceAndClear() {
        assertEquals("1", applyKeypadKey("", KeypadKey.Digit('1'), maxDigits = 6))
        assertEquals("123", applyKeypadKey("12", KeypadKey.Digit('3'), maxDigits = 6))
        assertEquals("12", applyKeypadKey("123", KeypadKey.Backspace, maxDigits = 6))
        assertEquals("", applyKeypadKey("12345", KeypadKey.Clear, maxDigits = 6))
    }

    @Test
    fun applyKeypadKeyAllowLeadingZeroAndMaxDigitsClampingBoundaries() {
        // allowLeadingZero = false
        assertEquals("0", applyKeypadKey("0", KeypadKey.Digit('0'), maxDigits = 6, allowLeadingZero = false))
        assertEquals("7", applyKeypadKey("0", KeypadKey.Digit('7'), maxDigits = 6, allowLeadingZero = false))
        // allowLeadingZero = true (date mode)
        assertEquals("00", applyKeypadKey("0", KeypadKey.Digit('0'), maxDigits = 8, allowLeadingZero = true))
        assertEquals("05", applyKeypadKey("0", KeypadKey.Digit('5'), maxDigits = 8, allowLeadingZero = true))

        // maxDigits clamped to [1..9]
        assertEquals("9", applyKeypadKey("9", KeypadKey.Digit('1'), maxDigits = 0)) // clamped to 1
        assertEquals("123456789", applyKeypadKey("12345678", KeypadKey.Digit('9'), maxDigits = 20)) // clamped to 9
        assertEquals("123456789", applyKeypadKey("123456789", KeypadKey.Digit('0'), maxDigits = 20))
    }

    @Test
    fun applyKeypadKeyRejectsNonDigitCharsAndEmptyBackspaceIsSafe() {
        for (badChar in listOf('a', 'Z', '-', '+', '.', ',', ' ', '/', ':')) {
            assertEquals("12", applyKeypadKey("12", KeypadKey.Digit(badChar), maxDigits = 6))
        }
        assertEquals("", applyKeypadKey("", KeypadKey.Backspace, maxDigits = 6))
        assertEquals("", applyKeypadKey("", KeypadKey.Clear, maxDigits = 6))
    }

    @Test
    fun parseKeypadIntValidRangeExactBoundariesAndInvalidInputs() {
        assertEquals(0, parseKeypadInt("0", 0, 2_000_000))
        assertEquals(1_000, parseKeypadInt("1000", 1_000, 30_000))
        assertEquals(30_000, parseKeypadInt("30000", 1_000, 30_000))
        assertNull(parseKeypadInt("999", 1_000, 30_000))
        assertNull(parseKeypadInt("30001", 1_000, 30_000))
        assertNull(parseKeypadInt("", 0, 100))
        assertNull(parseKeypadInt("1000000000", 0, Int.MAX_VALUE)) // > 9 digits rejected
        assertNull(parseKeypadInt("-5", -10, 10))
        assertNull(parseKeypadInt("12a", 0, 1_000))
    }

    @Test
    fun keypadTypingBackspaceClearRetypeSequenceAndIdempotency() {
        var digits = "0"
        for (ch in "158250") digits = applyKeypadKey(digits, KeypadKey.Digit(ch), maxDigits = 7)
        assertEquals("158250", digits)
        digits = applyKeypadKey(digits, KeypadKey.Backspace, maxDigits = 7)
        digits = applyKeypadKey(digits, KeypadKey.Backspace, maxDigits = 7)
        digits = applyKeypadKey(digits, KeypadKey.Digit('4'), maxDigits = 7)
        digits = applyKeypadKey(digits, KeypadKey.Digit('0'), maxDigits = 7)
        assertEquals(158_240, parseKeypadInt(digits, 0, 2_000_000))

        digits = applyKeypadKey(digits, KeypadKey.Clear, maxDigits = 7)
        assertEquals("", digits)
        assertEquals("", applyKeypadKey(digits, KeypadKey.Clear, maxDigits = 7))
        for (ch in "7500") digits = applyKeypadKey(digits, KeypadKey.Digit(ch), maxDigits = 7)
        assertEquals(7_500, parseKeypadInt(digits, 1_000, 30_000))
    }

    @Test
    fun formatDateMaskRuEmptyPartialFullAndOversizedDigits() {
        assertEquals("ДД.ММ.ГГГГ", formatDateMaskRu(""))
        assertEquals("1Д.ММ.ГГГГ", formatDateMaskRu("1"))
        assertEquals("15.ММ.ГГГГ", formatDateMaskRu("15"))
        assertEquals("15.0М.ГГГГ", formatDateMaskRu("150"))
        assertEquals("15.03.ГГГГ", formatDateMaskRu("1503"))
        assertEquals("15.03.20ГГ", formatDateMaskRu("150320"))
        assertEquals("15.03.2027", formatDateMaskRu("15032027"))
        assertEquals("15.03.2027", formatDateMaskRu("15032027999"))
    }

    @Test
    fun formatDigitGroupingExactLength1Through9Boundaries() {
        assertEquals("", formatDigitGrouping(""))
        assertEquals("0", formatDigitGrouping("0"))
        assertEquals("12", formatDigitGrouping("12"))
        assertEquals("123", formatDigitGrouping("123"))
        assertEquals("1 234", formatDigitGrouping("1234"))
        assertEquals("12 345", formatDigitGrouping("12345"))
        assertEquals("123 456", formatDigitGrouping("123456"))
        assertEquals("1 234 567", formatDigitGrouping("1234567"))
        assertEquals("12 345 678", formatDigitGrouping("12345678"))
        assertEquals("123 456 789", formatDigitGrouping("123456789"))
    }

    @Test
    fun resolveInitialDateDigitsPriorityInitialDateDigitsThenDdmmyyyyThenEpochDay() {
        // 1. Explicit 8-digit initialDateDigits takes highest priority
        val fromStr = NumericKeypadSpec("ОСАГО", "", initialValue = 20_000, inputMode = KeypadInputMode.DATE_DDMMYYYY, initialDateDigits = "15032027")
        assertEquals("15032027", resolveInitialDateDigits(fromStr))

        // 2. DDMMYYYY int (with leading zero day) parsed cleanly
        val fromIntDate = NumericKeypadSpec("ОСАГО", "", initialValue = 5_03_2027, inputMode = KeypadInputMode.DATE_DDMMYYYY)
        assertEquals("05032027", resolveInitialDateDigits(fromIntDate))

        // 3. Epoch day within MIN_OSAGO_EPOCH_DAY..MAX_OSAGO_EPOCH_DAY converted via formatEpochDayRu
        val epochDay = ServiceSchedule.parseDateDigitsToEpochDay("29022024")!!
        val fromEpoch = NumericKeypadSpec("ОСАГО", "", initialValue = epochDay.toInt(), inputMode = KeypadInputMode.DATE_DDMMYYYY)
        assertEquals("29022024", resolveInitialDateDigits(fromEpoch))
    }

    @Test
    fun resolveInitialDateDigitsRejectsInvalidStringsNegativeAndOutOfRangeValues() {
        assertEquals("", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "", initialValue = 0, inputMode = KeypadInputMode.DATE_DDMMYYYY)))
        assertEquals("", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "", initialValue = -10, inputMode = KeypadInputMode.DATE_DDMMYYYY)))
        assertEquals("", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "", initialValue = 32_13_2026, inputMode = KeypadInputMode.DATE_DDMMYYYY)))
        assertEquals("", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "", initialValue = 100, inputMode = KeypadInputMode.DATE_DDMMYYYY)))
        assertEquals("", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "", initialValue = 0, inputMode = KeypadInputMode.DATE_DDMMYYYY, initialDateDigits = "1234567")))
        assertEquals("", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "", initialValue = 0, inputMode = KeypadInputMode.DATE_DDMMYYYY, initialDateDigits = "12ab2026")))
    }

    @Test
    fun dateKeypadFormatParseAndResolveRoundTripIdempotency() {
        val boundaryDays = listOf(
            MaintenanceConfig.MIN_OSAGO_EPOCH_DAY,
            ServiceSchedule.parseDateDigitsToEpochDay("29022024")!!,
            MaintenanceConfig.MAX_OSAGO_EPOCH_DAY
        )
        for (day in boundaryDays) {
            val spec = NumericKeypadSpec("ОСАГО", "", initialValue = day.toInt(), inputMode = KeypadInputMode.DATE_DDMMYYYY)
            val digits = resolveInitialDateDigits(spec)
            assertEquals(8, digits.length)
            assertEquals(ServiceSchedule.formatEpochDayRu(day), formatDateMaskRu(digits))
            assertEquals(day, ServiceSchedule.parseDateDigitsToEpochDay(digits))
        }
    }

    @Test
    fun tripObdStripRemainsVisibleOnOverheatAlertEvenWhenCustomSlotsAreBlank() {
        // T-9: Overheating ECU (coolantTempC = 108 -> isAlerting = true) while user configured
        // custom strip slots [TIMING_ADVANCE, SHORT_FUEL_TRIM] that currently have null readings ("—")
        val overheatingBlankCustom = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 108,
            timingAdvanceDeg = null,
            shortFuelTrimPct = null
        )
        assertTrue(overheatingBlankCustom.hasLiveReadings)
        assertTrue(overheatingBlankCustom.isAlerting)

        val customSlots = listOf(ObdMetricKind.TIMING_ADVANCE, ObdMetricKind.SHORT_FUEL_TRIM)
        val slice = ObdMetricFormatter.projectSlice(overheatingBlankCustom, customSlots, includeHeader = false)
        assertTrue("Slice must preserve hasLiveReadings", slice.hasLiveReadings)
        assertTrue("Slice must preserve global overheat isAlerting", slice.isAlerting)
        assertTrue("Alerting OBD strip must ALWAYS render even when both custom slots are '—'", shouldRenderTripObdStrip(slice))

        val projected = slice.toProjectedObdState()
        val left = ObdMetricFormatter.formatTile(customSlots[0], projected, null, defaultCfg, palette, hasLiveOverride = slice.hasLiveReadings)
        val right = ObdMetricFormatter.formatTile(customSlots[1], projected, null, defaultCfg, palette, hasLiveOverride = slice.hasLiveReadings)
        assertEquals("—", left.value)
        assertEquals("—", right.value)
        assertFalse(left.hasReading)
        assertFalse(right.hasReading)

        // Disconnected non-alerting slice does NOT render the strip
        val offlineSlice = ObdMetricFormatter.projectSlice(
            ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED),
            customSlots,
            includeHeader = false
        )
        assertFalse(shouldRenderTripObdStrip(offlineSlice))
    }
}
