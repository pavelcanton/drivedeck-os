package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.NoaaSolarCalculator
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.ThemeSource
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.service.RadioController
import tools.hulauncher.ui.components.KeypadInputMode
import tools.hulauncher.ui.components.KeypadKey
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.applyKeypadKey
import tools.hulauncher.ui.components.formatDateMaskRu
import tools.hulauncher.ui.components.formatDigitGrouping
import tools.hulauncher.ui.components.parseKeypadInt
import tools.hulauncher.ui.components.resolveInitialDateDigits
import tools.hulauncher.ui.screens.buildSummaryLine
import tools.hulauncher.ui.screens.formatPresetKmLabel
import java.math.BigDecimal
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Independent hard-oracle test suite for:
 * 1) Proleptic Gregorian civil-calendar & exact arithmetic oracle for all 5 maintenance items
 *    (Oil + motohours, GRM, Spark Plugs/Filters, Brake Fluid, OSAGO) + numeric/date keypad state machine;
 * 2) FM broadcast band (87.5–108.0 MHz in 0.1 MHz steps), cyclic tuning wrap, preset navigation algebra,
 *    Kemerovo 28-station directory & custom label sanitization;
 * 3) Auto-brightness clamping `[min, max]` and solar-elevation / CAN / manual-override monotonicity.
 */
class MaintenanceFmBrightnessTest {

    // --- Independent Howard Hinnant Gregorian days-from-civil oracle (zero java.time dependency) ---
    private fun isGregorianLeap(year: Int): Boolean =
        (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

    private fun gregorianDaysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isGregorianLeap(year)) 29 else 28
        else -> 0
    }

    private fun gregorianEpochDay(year: Int, month: Int, day: Int): Long {
        val y = (year - if (month <= 2) 1 else 0).toLong()
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (month + if (month > 2) -3 else 9) + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    @Test
    fun independentGregorianCalendarOracleVerifiesOsagoDatesLeapYearsAndBoundaries() {
        // Exact epoch-day constants for 2020-01-01 and 2099-12-31
        val minEpoch = gregorianEpochDay(2020, 1, 1)
        val maxEpoch = gregorianEpochDay(2099, 12, 31)
        assertEquals(minEpoch, MaintenanceConfig.MIN_OSAGO_EPOCH_DAY)
        assertEquals(maxEpoch, MaintenanceConfig.MAX_OSAGO_EPOCH_DAY)
        assertEquals(minEpoch, ServiceSchedule.parseDateDigitsToEpochDay("01012020"))
        assertEquals(maxEpoch, ServiceSchedule.parseDateDigitsToEpochDay("31122099"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("31122019"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("01012100"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("29022000"))

        // Exhaustive leap-year Feb 28/29/Mar 1 & year-boundary Dec 31 -> Jan 1 sweep across ALL 80 years 2020..2099
        for (year in 2020..2099) {
            val yStr = String.format(Locale.US, "%04d", year)
            val feb28 = ServiceSchedule.parseDateDigitsToEpochDay("2802$yStr")
            val mar01 = ServiceSchedule.parseDateDigitsToEpochDay("0103$yStr")
            val feb29 = ServiceSchedule.parseDateDigitsToEpochDay("2902$yStr")
            assertEquals(gregorianEpochDay(year, 2, 28), feb28)
            assertEquals(gregorianEpochDay(year, 3, 1), mar01)
            assertEquals("28.02.$yStr", ServiceSchedule.formatEpochDayRu(feb28!!))
            assertEquals("01.03.$yStr", ServiceSchedule.formatEpochDayRu(mar01!!))

            if (isGregorianLeap(year)) {
                assertEquals("Leap year $year must accept Feb 29", feb28 + 1L, feb29)
                assertEquals("Leap year $year Mar 1 must be Feb 29 + 1", feb29!! + 1L, mar01)
                assertEquals("29.02.$yStr", ServiceSchedule.formatEpochDayRu(feb29))
            } else {
                assertNull("Non-leap year $year must reject Feb 29", feb29)
                assertEquals("Non-leap year $year Mar 1 must be Feb 28 + 1", feb28 + 1L, mar01)
            }

            // Year boundary Dec 31 -> Jan 1 next year
            val dec31 = ServiceSchedule.parseDateDigitsToEpochDay("3112$yStr")!!
            assertEquals(gregorianEpochDay(year, 12, 31), dec31)
            if (year < 2099) {
                val nextJan1 = ServiceSchedule.parseDateDigitsToEpochDay(String.format(Locale.US, "0101%04d", year + 1))!!
                assertEquals("Dec 31 $year -> Jan 1 ${year + 1} must be +1 day", dec31 + 1L, nextJan1)
            }

            // Invalid month-end days (Feb 30/31, Apr/Jun/Sep/Nov 31) rejected every year
            assertNull(ServiceSchedule.parseDateDigitsToEpochDay("3002$yStr"))
            assertNull(ServiceSchedule.parseDateDigitsToEpochDay("3102$yStr"))
            for (m30 in listOf(4, 6, 9, 11)) {
                assertNull(ServiceSchedule.parseDateDigitsToEpochDay(String.format(Locale.US, "31%02d%04d", m30, year)))
            }
        }

        // Invalid months/days/formats
        for (bad in listOf("", "1509202", "150920260", "15.09.26", "1509202a", "00012026", "01002026", "15132026", "32012026")) {
            assertNull("Must reject malformed date '$bad'", ServiceSchedule.parseDateDigitsToEpochDay(bad))
        }

        // OSAGO remaining days & alert thresholds across leap-year boundary (2028-02-29) & year boundary (2026-12-31 -> 2027-01-01)
        val leapExpiry = gregorianEpochDay(2028, 3, 15)
        for (delta in -30L..60L) {
            val today = leapExpiry - delta
            val status = ServiceSchedule.evaluateOsago(leapExpiry, todayEpochDay = today)!!
            assertEquals(delta, status.daysRemaining)
            val expectedAlert = when {
                delta <= 0L -> ServiceAlertLevel.OVERDUE
                delta <= 30L -> ServiceAlertLevel.WARNING
                else -> ServiceAlertLevel.OK
            }
            assertEquals("OSAGO alert at delta=$delta", expectedAlert, status.alertLevel)
        }
        assertNull(ServiceSchedule.evaluateOsago(0L, todayEpochDay = leapExpiry))
        assertNull(ServiceSchedule.evaluateOsago(minEpoch - 1L, todayEpochDay = leapExpiry))
        assertNull(ServiceSchedule.evaluateOsago(maxEpoch + 1L, todayEpochDay = leapExpiry))
        assertEquals("", ServiceSchedule.formatEpochDayRu(0L))
        assertEquals("", ServiceSchedule.formatEpochDayRu(Long.MAX_VALUE))

        // Cross-check 200 seeded random dates (valid & invalid) against Gregorian oracle
        val rng = Random(20261128)
        repeat(200) {
            val y = rng.nextInt(2018, 2102)
            val m = rng.nextInt(0, 15)
            val d = rng.nextInt(0, 34)
            val digits = String.format(Locale.US, "%02d%02d%04d", d, m, y)
            val valid = y in 2020..2099 && m in 1..12 && d in 1..gregorianDaysInMonth(y, m)
            val parsed = ServiceSchedule.parseDateDigitsToEpochDay(digits)
            if (valid) {
                assertEquals("Valid date $digits", gregorianEpochDay(y, m, d), parsed)
            } else {
                assertNull("Invalid date $digits must return null", parsed)
            }
        }
    }

    @Test
    fun maintenanceAllFourItems300SeededFuzzCalibrationIsolationAndFormattingOracle() {
        val rng = Random(20261128)

        // 300 seeded maintenance configurations verified against independent exact arithmetic oracle
        repeat(300) { idx ->
            val baseKm = rng.nextDouble(0.0, 500_000.0)
            val gpsKm = rng.nextDouble(0.0, 50_000.0)
            val engineSec = rng.nextLong(0L, 5_000_000L)
            val oilIntKm = rng.nextInt(1_000, 30_001)
            val oilIntH = rng.nextInt(50, 1_001)
            val grmIntKm = rng.nextInt(1_000, 200_001)
            val plugsIntKm = rng.nextInt(1_000, 200_001)
            val brakeIntKm = rng.nextInt(1_000, 200_001)

            val totalOdo = (baseKm + gpsKm).coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
            val oilStart = rng.nextDouble(0.0, totalOdo + 500.0).coerceAtMost(MaintenanceConfig.MAX_ODOMETER_KM)
            val oilStartSec = rng.nextLong(0L, engineSec + 10_000L)
            val grmStart = rng.nextDouble(0.0, totalOdo + 500.0).coerceAtMost(MaintenanceConfig.MAX_ODOMETER_KM)
            val plugsStart = rng.nextDouble(0.0, totalOdo + 500.0).coerceAtMost(MaintenanceConfig.MAX_ODOMETER_KM)
            val brakeStart = rng.nextDouble(0.0, totalOdo + 500.0).coerceAtMost(MaintenanceConfig.MAX_ODOMETER_KM)

            val cfg = MaintenanceConfig(
                odometerBaseKm = baseKm,
                serviceIntervalKm = oilIntKm,
                serviceIntervalHours = oilIntH,
                serviceStartOdoKm = oilStart,
                serviceStartEngineSec = oilStartSec,
                grmIntervalKm = grmIntKm,
                grmStartOdoKm = grmStart,
                plugsIntervalKm = plugsIntKm,
                plugsStartOdoKm = plugsStart,
                brakeFluidIntervalKm = brakeIntKm,
                brakeFluidStartOdoKm = brakeStart
            )

            val items = ServiceSchedule.computeItems(cfg, gpsKm, engineSec)
            assertEquals(4, items.size)

            // Oil oracle (km + motohours)
            val expOilDoneKm = maxOf(0.0, totalOdo - oilStart)
            val expOilRemKm = oilIntKm - expOilDoneKm
            val expOilDoneH = maxOf(0L, engineSec - oilStartSec) / 3600.0
            val expOilRemH = oilIntH - expOilDoneH
            val expOilAlert = when {
                expOilDoneKm >= oilIntKm || expOilDoneH >= oilIntH -> ServiceAlertLevel.OVERDUE
                expOilRemKm <= 500.0 || expOilRemH <= 20.0 -> ServiceAlertLevel.WARNING
                else -> ServiceAlertLevel.OK
            }
            assertEquals("Oil doneKm #$idx", expOilDoneKm, items[0].doneKm, 1e-6)
            assertEquals("Oil remKm #$idx", expOilRemKm, items[0].remainingKm, 1e-6)
            assertEquals("Oil doneH #$idx", expOilDoneH, items[0].doneHours!!, 1e-6)
            assertEquals("Oil alert #$idx", expOilAlert, items[0].alertLevel)

            // Extended distance items oracle (dynamic warnThreshold = min(kind.warningRemainingKm, interval * 0.25))
            val extSpecs = listOf(
                Triple(items[1], grmStart, grmIntKm),
                Triple(items[2], plugsStart, plugsIntKm),
                Triple(items[3], brakeStart, brakeIntKm)
            )
            for ((item, startOdo, intervalKm) in extSpecs) {
                val expDone = maxOf(0.0, totalOdo - startOdo)
                val expRem = intervalKm - expDone
                val warnKm = minOf(item.kind.warningRemainingKm, intervalKm * 0.25)
                val expAlert = when {
                    expDone >= intervalKm -> ServiceAlertLevel.OVERDUE
                    expRem <= warnKm -> ServiceAlertLevel.WARNING
                    else -> ServiceAlertLevel.OK
                }
                assertEquals("${item.kind} doneKm #$idx", expDone, item.doneKm, 1e-6)
                assertEquals("${item.kind} remKm #$idx", expRem, item.remainingKm, 1e-6)
                assertEquals("${item.kind} alert #$idx", expAlert, item.alertLevel)
                assertTrue(item.progressFraction in 0f..1f)
            }

            // Odometer upward calibration preserves exact doneKm for ALL 4 items (zero phantom wear!)
            if (idx % 5 == 0 && totalOdo < 1_500_000.0) {
                val syncedTarget = totalOdo + rng.nextDouble(1_000.0, 200_000.0)
                val calibrated = MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsKm, syncedTarget)
                val afterItems = ServiceSchedule.computeItems(calibrated, gpsKm, engineSec)
                for (i in 0 until 4) {
                    assertEquals(
                        "Calibration distorted ${items[i].kind} doneKm #$idx",
                        items[i].doneKm,
                        afterItems[i].doneKm,
                        0.01
                    )
                }
            }
        }

        // Isolation invariant: markItemDone & withItemDoneKm on one kind NEVER distort the other 3 kinds
        val base = MaintenanceConfig(
            odometerBaseKm = 150_000.0,
            serviceStartOdoKm = 145_000.0,
            serviceStartEngineSec = 0L,
            grmStartOdoKm = 120_000.0,
            plugsStartOdoKm = 130_000.0,
            brakeFluidStartOdoKm = 125_000.0
        )
        for (kind in MaintenanceItemKind.entries) {
            val before = ServiceSchedule.computeItems(base, 100.0, 36_000L)
            val marked = ServiceSchedule.markItemDone(base, kind, 100.0, 36_000L)
            val after = ServiceSchedule.computeItems(marked, 100.0, 36_000L)
            for (i in 0 until 4) {
                if (after[i].kind == kind) {
                    assertEquals(0.0, after[i].doneKm, 1e-6)
                    if (kind == MaintenanceItemKind.OIL) assertEquals(0.0, after[i].doneHours!!, 1e-6)
                } else {
                    assertEquals(before[i].doneKm, after[i].doneKm, 1e-6)
                }
            }

            // Base shift from 0 km odometer must NOT add phantom wear to unrelated items
            val shifted = ServiceSchedule.withItemDoneKm(MaintenanceConfig(), kind, 0.0, 12_000.0)
            val shiftedItems = ServiceSchedule.computeItems(shifted, 0.0, 0L)
            for (item in shiftedItems) {
                val expected = if (item.kind == kind) 12_000.0 else 0.0
                assertEquals("withItemDoneKm($kind) phantom wear on ${item.kind}", expected, item.doneKm, 1e-6)
            }
        }

        // Clamped base=0 calibration, NaN/Inf rejection, interval clamping, TripCardMode Z_3 cycle
        val clampedCfg = MaintenanceConfig(0.0, serviceStartOdoKm = 1_500.0, grmStartOdoKm = 1_200.0, plugsStartOdoKm = 1_000.0, brakeFluidStartOdoKm = 500.0)
        val clamped = MaintenanceTracker.withDisplayedOdometerKm(clampedCfg, 2_000.0, 1_000.0)
        val clampedItems = ServiceSchedule.computeItems(clamped, 2_000.0, 0L)
        assertEquals(listOf(500.0, 800.0, 1_000.0, 1_500.0), clampedItems.map { it.doneKm })

        assertEquals(base, MaintenanceTracker.withDisplayedOdometerKm(base, 0.0, Double.NaN))
        assertEquals(base, ServiceSchedule.withItemDoneKm(base, MaintenanceItemKind.GRM, 0.0, Double.POSITIVE_INFINITY))
        assertEquals(MaintenanceConfig.MAX_INTERVAL_KM, ServiceSchedule.withItemIntervalKm(base, MaintenanceItemKind.OIL, 99_999).serviceIntervalKm)
        assertEquals(MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM, ServiceSchedule.withItemIntervalKm(base, MaintenanceItemKind.GRM, 500_000).grmIntervalKm)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, ServiceSchedule.withItemIntervalKm(base, MaintenanceItemKind.PLUGS_FILTERS, 100).plugsIntervalKm)
        assertEquals(TripCardMode.TRIP, TripCardMode.TRIP.next().next().next())

        // Exact odometer 0.1km UI quantization off-by-1 guard & formatKmInteger / formatPresetKmLabel / buildSummaryLine
        val syncedExact = MaintenanceTracker.withDisplayedOdometerKm(MaintenanceConfig(), 1.74, 157_975.0)
        val quantized = MaintenanceTracker.computeStatus(syncedExact, 1.7, 0L)
        assertEquals("157 975", MaintenanceTracker.formatKmInteger(quantized.totalOdometerKm))
        for (v in listOf(0.0, 999.4, 999.6, 1_234_567.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY, 1e15)) {
            val expectedWhole = if (v.isFinite() && v >= 0.0) v.coerceAtMost(20_000_000.0).roundToLong() else 0L
            val expectedStr = expectedWhole.toString().reversed().chunked(3).joinToString(" ").reversed()
            assertEquals("formatKmInteger($v)", expectedStr, MaintenanceTracker.formatKmInteger(v))
        }
        assertEquals("5к", formatPresetKmLabel(5_000))
        assertEquals("7.5к", formatPresetKmLabel(7_500))
        assertEquals("60к", formatPresetKmLabel(60_000))
        val items = ServiceSchedule.computeItems(base.copy(plugsStartOdoKm = 110_000.0), 0.0, 50L * 3600L)
        assertTrue(buildSummaryLine("150 000", items[0], "5 000", "7 500").contains("50 / 250 мч"))
        assertTrue(buildSummaryLine("150 000", items[1], "30 000", "60 000").contains("ост. 30 000 км"))
        assertTrue(buildSummaryLine("150 000", items[2], "40 000", "30 000").contains("просрочено (+10 000 км)"))
    }

    @Test
    fun numericAndDateKeypadStateMachine500StepFuzzOracle() {
        val rng = Random(20261128)
        val digitChars = ('0'..'9').toList() + listOf('x', '-', '+', ' ')

        for (allowLeadingZero in listOf(false, true)) {
            val maxDigits = if (allowLeadingZero) 8 else 7
            var state = ""
            repeat(500) {
                val op = rng.nextInt(10)
                state = when {
                    op == 0 -> {
                        val next = applyKeypadKey(state, KeypadKey.Clear, maxDigits, allowLeadingZero)
                        assertEquals("", next)
                        next
                    }
                    op in 1..2 -> {
                        val expected = if (state.isEmpty()) "" else state.substring(0, state.length - 1)
                        val next = applyKeypadKey(state, KeypadKey.Backspace, maxDigits, allowLeadingZero)
                        assertEquals(expected, next)
                        next
                    }
                    else -> {
                        val ch = digitChars[rng.nextInt(digitChars.size)]
                        val next = applyKeypadKey(state, KeypadKey.Digit(ch), maxDigits, allowLeadingZero)
                        assertTrue("Length cap violated", next.length <= maxDigits)
                        assertTrue("Only ASCII digits allowed", next.all { it in '0'..'9' })
                        if (ch !in '0'..'9') {
                            assertEquals("Non-digit '$ch' must be ignored", state, next)
                        } else if (!allowLeadingZero && state == "0") {
                            assertEquals(if (ch == '0') "0" else ch.toString(), next)
                        } else if (state.length >= maxDigits) {
                            assertEquals(state, next)
                        } else {
                            assertEquals(state + ch, next)
                        }
                        next
                    }
                }
            }
        }

        // maxDigits bounds clamp to 1..9
        assertEquals("7", applyKeypadKey("7", KeypadKey.Digit('8'), maxDigits = 0))
        assertEquals("123456789", applyKeypadKey("123456789", KeypadKey.Digit('0'), maxDigits = 25))

        // parseKeypadInt strict boundaries & 9-vs-10-digit cap
        assertEquals(0, parseKeypadInt("0", 0, 2_000_000))
        assertEquals(2_000_000, parseKeypadInt("2000000", 0, 2_000_000))
        assertNull(parseKeypadInt("2000001", 0, 2_000_000))
        assertNull(parseKeypadInt("", 0, 2_000_000))
        assertNull(parseKeypadInt("+100", 0, 2_000_000))
        assertNull(parseKeypadInt("-5", -10, 10))
        assertEquals(999_999_999, parseKeypadInt("999999999", 0, Int.MAX_VALUE))
        assertNull(parseKeypadInt("1000000000", 0, Int.MAX_VALUE))

        // Exhaustive 0..8 digit date mask & initial date resolution & digit grouping
        val expectedMasks = listOf(
            "" to "ДД.ММ.ГГГГ",
            "1" to "1Д.ММ.ГГГГ",
            "15" to "15.ММ.ГГГГ",
            "150" to "15.0М.ГГГГ",
            "1509" to "15.09.ГГГГ",
            "15092" to "15.09.2ГГГ",
            "150920" to "15.09.20ГГ",
            "1509202" to "15.09.202Г",
            "15092026" to "15.09.2026"
        )
        for ((input, mask) in expectedMasks) {
            assertEquals(mask, formatDateMaskRu(input))
        }
        val ep2027 = gregorianEpochDay(2027, 6, 15).toInt()
        assertEquals("15062027", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "ДД.ММ.ГГГГ", initialValue = ep2027, inputMode = KeypadInputMode.DATE_DDMMYYYY)))
        assertEquals("05032027", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "ДД.ММ.ГГГГ", initialValue = 5_032_027, inputMode = KeypadInputMode.DATE_DDMMYYYY)))
        assertEquals("", resolveInitialDateDigits(NumericKeypadSpec("ОСАГО", "ДД.ММ.ГГГГ", initialValue = 0, inputMode = KeypadInputMode.DATE_DDMMYYYY)))
        assertEquals("157 975", formatDigitGrouping("157975"))
        assertEquals("2 000 000", formatDigitGrouping("2000000"))
    }

    @Test
    fun fmRadioBandPresetsCyclicWrapAndKemerovo28StationDirectoryOracle() {
        // 1) Exhaustive 206-step FM band oracle: 87.5..108.0 MHz in 0.1 MHz steps
        for (t in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS) {
            val expectedMhz = BigDecimal.valueOf(t.toLong(), 1).toPlainString()
            assertEquals(expectedMhz, FmRadioPresets.formatTenths(t))
            assertEquals(t, FmRadioPresets.clampTenths(t))
        }
        for (raw in listOf(-500, 0, 874)) {
            assertEquals(FmRadioPresets.MIN_TENTHS, FmRadioPresets.clampTenths(raw))
        }
        for (raw in listOf(1081, 1500, 99_999)) {
            assertEquals(FmRadioPresets.MAX_TENTHS, FmRadioPresets.clampTenths(raw))
        }

        // Cyclic 206-step tuning orbit on RadioController: +1 wraps 108.0->87.5, -1 wraps 87.5->108.0
        val radio = RadioController(initialFreqTenths = 1080, onDispatchCommand = {}, clockMs = { 1_000L })
        radio.stepFrequency(+1)
        assertEquals(875, radio.state.value.freqTenths)
        radio.stepFrequency(-1)
        assertEquals(1080, radio.state.value.freqTenths)

        val visited = HashSet<Int>(206)
        val start = radio.state.value.freqTenths
        repeat(206) {
            radio.stepFrequency(+1)
            visited += radio.state.value.freqTenths
        }
        assertEquals("Full +1 orbit must visit all 206 FM steps", 206, visited.size)
        assertEquals("206 steps must return to exact start", start, radio.state.value.freqTenths)

        // 2) Preset navigation algebraic oracle across 200 seeded preset lists
        val rng = Random(20261128)
        repeat(200) {
            val list = List(4) { rng.nextInt(FmRadioPresets.MIN_TENTHS, FmRadioPresets.MAX_TENTHS + 1) }
            val distinct = list.distinct()
            if (distinct.size >= 2) {
                for (cur in distinct) {
                    val fwd = FmRadioPresets.resolveNextPresetTenths(cur, list, forward = true)!!
                    val back = FmRadioPresets.resolveNextPresetTenths(fwd, list, forward = false)!!
                    assertEquals("Preset step forward then back must be identity", cur, back)
                }
            }
            // Off-preset frequency jumps to nearest directional preset with clean wrap
            val sorted = distinct.sorted()
            val probe = rng.nextInt(FmRadioPresets.MIN_TENTHS, FmRadioPresets.MAX_TENTHS + 1)
            if (probe !in distinct && sorted.isNotEmpty()) {
                val expectedFwd = sorted.firstOrNull { it > probe } ?: sorted.first()
                val expectedBack = sorted.lastOrNull { it < probe } ?: sorted.last()
                assertEquals(expectedFwd, FmRadioPresets.resolveNextPresetTenths(probe, list, forward = true))
                assertEquals(expectedBack, FmRadioPresets.resolveNextPresetTenths(probe, list, forward = false))
            }

            // Encode / parse lossless round-trip
            val norm = FmRadioPresets.normalize(list)
            assertEquals(norm, FmRadioPresets.parse(FmRadioPresets.encode(norm)))
        }
        assertNull(FmRadioPresets.resolveNextPresetTenths(1023, emptyList(), forward = true))
        assertNull(FmRadioPresets.resolveNextPresetTenths(1023, listOf(1023), forward = true))
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse("9".repeat(FmRadioPresets.MAX_ENCODED_LEN + 1)))

        // 3) Kemerovo 28-station directory uniqueness, strict sorting, alias & custom label sanitization
        val stations = KemerovoFmDirectory.KEMEROVO_STATIONS
        assertEquals(28, stations.size)
        val freqs = stations.map { it.freqTenths }
        assertEquals("All 28 Kemerovo stations must have unique frequencies", 28, freqs.toSet().size)
        assertEquals("Kemerovo directory must be strictly sorted ascending", freqs.sorted(), freqs)
        for (st in stations) {
            assertTrue(st.freqTenths in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS)
            assertTrue(st.fullName.isNotBlank() && st.shortLabel.isNotBlank())
            assertEquals(st, KemerovoFmDirectory.lookupStation(st.freqTenths))
            assertEquals(st.shortLabel, KemerovoFmDirectory.resolveChipLabel(st.freqTenths))
            assertEquals(st.fullName, KemerovoFmDirectory.resolveHeaderLabel(st.freqTenths))
        }
        // 103.8 MHz step alias for Радио России / Кузбасс (103.7 MHz)
        assertEquals("Р.России", KemerovoFmDirectory.resolveChipLabel(1038))
        assertEquals("Радио России / Кузбасс", KemerovoFmDirectory.resolveHeaderLabel(1038))
        assertNull(KemerovoFmDirectory.lookupStation(1016))

        // Custom label sanitization (control chars, '|', '=', 64-char pre-cap, 12-char output cap, 16-label map cap)
        assertEquals("MyFM1", KemerovoFmDirectory.sanitizeCustomLabel("  \u0000My|FM=1\n\r\t  "))
        assertEquals("123456789012", KemerovoFmDirectory.sanitizeCustomLabel("12345678901234567890"))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel("|".repeat(64) + "ValidFM"))
        assertEquals("Маяк", KemerovoFmDirectory.resolveChipLabel(1023, mapOf(1023 to "  |=  ")))
        assertEquals("Мой Маяк", KemerovoFmDirectory.resolveChipLabel(1023, mapOf(1023 to "Мой Маяк")))

        val dirtyMap = linkedMapOf<Int, String>().apply {
            put(874, "Low")
            put(1081, "High")
            put(875, " |= ")
            for (i in 0 until 24) put(880 + i * 5, "Station $i ExtraLongName")
        }
        val cleanMap = KemerovoFmDirectory.sanitizeCustomLabelsMap(dirtyMap)
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, cleanMap.size)
        assertTrue(cleanMap.keys.all { it in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS })
        assertTrue(cleanMap.values.all { it.length <= KemerovoFmDirectory.MAX_CUSTOM_LABEL_LEN && '|' !in it && '=' !in it })
    }

    @Test
    fun autoBrightnessClampingAndSolarElevationDayNightOverrideMonotonicityOracle() {
        // 1) Exhaustive strict [MIN_PERCENT..MAX_PERCENT] clamping over extreme integer bounds
        val extremes = listOf(Int.MIN_VALUE, -10_000, -1, 0, 9, 10, 11, 25, 50, 85, 99, 100, 101, 250, Int.MAX_VALUE)
        for (d in extremes) {
            for (n in extremes) {
                val safe = DriverAssistRules.sanitizeAutoBrightness(AutoBrightnessConfig(enabled = true, dayPercent = d, nightPercent = n))
                assertTrue("dayPercent=$d out of [10,100]: ${safe.dayPercent}", safe.dayPercent in 10..100)
                assertTrue("nightPercent=$n out of [10,100]: ${safe.nightPercent}", safe.nightPercent in 10..100)
                assertEquals(d.coerceIn(10, 100), safe.dayPercent)
                assertEquals(n.coerceIn(10, 100), safe.nightPercent)
                assertEquals(safe.dayPercent, DriverAssistRules.targetBrightnessPercent(safe, isNight = false))
                assertEquals(safe.nightPercent, DriverAssistRules.targetBrightnessPercent(safe, isNight = true))
            }
        }

        // All preset combinations satisfy strict day > night ordering
        for (dayP in AutoBrightnessConfig.DAY_PRESETS) {
            for (nightP in AutoBrightnessConfig.NIGHT_PRESETS) {
                assertTrue("Preset day ($dayP) must exceed night ($nightP)", dayP > nightP)
                val cfg = AutoBrightnessConfig(enabled = true, dayPercent = dayP, nightPercent = nightP)
                assertTrue(DriverAssistRules.targetBrightnessPercent(cfg, false) > DriverAssistRules.targetBrightnessPercent(cfg, true))
            }
        }

        // 2) End-to-end solar elevation curve monotonicity across Summer Solstice (172), Equinox (80), Winter Solstice (355)
        // at Kemerovo (55.354968°N, 86.087314°E): as solar zenith increases past 90.833°, brightness monotonically drops
        val cfg = AutoBrightnessConfig(enabled = true, dayPercent = 90, nightPercent = 20)
        val kemLat = 55.354968
        val kemLon = 86.087314
        for (dayOfYear in listOf(80, 172, 355)) {
            val samples = (0 until 144).map { step ->
                val utcHours = step / 6.0
                val zenith = NoaaSolarCalculator.solarZenithDegrees(kemLat, kemLon, dayOfYear, utcHours)
                val decision = DayNightController.resolve(
                    overrideMode = ThemeOverrideMode.AUTO,
                    canHeadlightsOn = null,
                    latDeg = kemLat,
                    lonDeg = kemLon,
                    utcDayOfYear = dayOfYear,
                    utcHours = utcHours,
                    localHourOfDay = ((utcHours + 7.0).toInt()) % 24
                )
                assertEquals(ThemeSource.SOLAR, decision.source)
                val target = DriverAssistRules.targetBrightnessPercent(cfg, decision.isNight)
                assertTrue(target in AutoBrightnessConfig.MIN_PERCENT..AutoBrightnessConfig.MAX_PERCENT)
                zenith to target
            }.sortedBy { it.first }

            // Strictly monotonically non-increasing brightness as solar zenith increases (sun drops lower)
            for (i in 1 until samples.size) {
                assertTrue(
                    "Brightness increased as sun got lower on doy=$dayOfYear: ${samples[i - 1]} -> ${samples[i]}",
                    samples[i].second <= samples[i - 1].second
                )
            }
            // Kemerovo always has daytime zenith < 90.833° and nighttime zenith > 90.833° on these days
            assertEquals("Solar noon must reach dayPercent on doy=$dayOfYear", 90, samples.first().second)
            assertEquals("Solar midnight must reach nightPercent on doy=$dayOfYear", 20, samples.last().second)
        }

        // 3) Manual override (DAY / NIGHT) dominates solar & CAN; CAN headlights=true forces night even at noon;
        //    CAN headlights=false releases back to solar elevation
        val noonUtc = 6.26 // ~13:15 local solar noon in Kemerovo (+7)
        val midnightUtc = 18.26
        val manualDayAtMidnightWithCan = DayNightController.resolve(ThemeOverrideMode.DAY, true, kemLat, kemLon, 355, midnightUtc, 1)
        assertEquals(ThemeSource.MANUAL, manualDayAtMidnightWithCan.source)
        assertEquals(90, DriverAssistRules.targetBrightnessPercent(cfg, manualDayAtMidnightWithCan.isNight))

        val manualNightAtNoon = DayNightController.resolve(ThemeOverrideMode.NIGHT, false, kemLat, kemLon, 172, noonUtc, 13)
        assertEquals(ThemeSource.MANUAL, manualNightAtNoon.source)
        assertEquals(20, DriverAssistRules.targetBrightnessPercent(cfg, manualNightAtNoon.isNight))

        val canOnAtNoon = DayNightController.resolve(ThemeOverrideMode.AUTO, true, kemLat, kemLon, 172, noonUtc, 13)
        assertEquals(ThemeSource.CAN_BUS, canOnAtNoon.source)
        assertEquals(20, DriverAssistRules.targetBrightnessPercent(cfg, canOnAtNoon.isNight))

        val canOffAtMidnight = DayNightController.resolve(ThemeOverrideMode.AUTO, false, kemLat, kemLon, 355, midnightUtc, 1)
        assertEquals(ThemeSource.SOLAR, canOffAtMidnight.source)
        assertEquals(20, DriverAssistRules.targetBrightnessPercent(cfg, canOffAtMidnight.isNight))
        assertTrue(abs(NoaaSolarCalculator.solarZenithDegrees(kemLat, kemLon, 355, midnightUtc)) > NoaaSolarCalculator.SUNSET_ZENITH_DEG)
    }

    @Test
    fun tileValidationWebpRiffChunkInvariantOomBombAndBitFlipFuzzer() {
        fun writeLeUInt16(buf: ByteArray, off: Int, v: Int) {
            buf[off] = (v and 0xFF).toByte()
            buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        }

        fun writeLeUInt24(buf: ByteArray, off: Int, v: Int) {
            buf[off] = (v and 0xFF).toByte()
            buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
            buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        }

        fun writeLeUInt32(buf: ByteArray, off: Int, v: Long) {
            buf[off] = (v and 0xFFL).toByte()
            buf[off + 1] = ((v ushr 8) and 0xFFL).toByte()
            buf[off + 2] = ((v ushr 16) and 0xFFL).toByte()
            buf[off + 3] = ((v ushr 24) and 0xFFL).toByte()
        }

        fun readLeUInt32(buf: ByteArray, off: Int): Long =
            (buf[off].toInt() and 0xFF).toLong() or
                ((buf[off + 1].toInt() and 0xFF).toLong() shl 8) or
                ((buf[off + 2].toInt() and 0xFF).toLong() shl 16) or
                ((buf[off + 3].toInt() and 0xFF).toLong() shl 24)

        fun writeRiffWebpPrefix(buf: ByteArray, riffSize: Long, fourCcLastByte: Int, chunkSize: Long) {
            buf[0] = 0x52; buf[1] = 0x49; buf[2] = 0x46; buf[3] = 0x46 // RIFF
            writeLeUInt32(buf, 4, riffSize)
            buf[8] = 0x57; buf[9] = 0x45; buf[10] = 0x42; buf[11] = 0x50 // WEBP
            buf[12] = 0x56; buf[13] = 0x50; buf[14] = 0x38; buf[15] = fourCcLastByte.toByte()
            writeLeUInt32(buf, 16, chunkSize)
        }

        fun buildVp8(width: Int, height: Int, riffSize: Long, chunkSize: Long, totalLen: Int): ByteArray =
            ByteArray(totalLen).also { b ->
                writeRiffWebpPrefix(b, riffSize, 0x20, chunkSize)
                b[20] = 0x30 // keyframe bit 0 == 0, show_frame bit 4 == 1, first_part_size == 1 (RFC 9649 / PROTO-010)
                b[23] = 0x9D.toByte(); b[24] = 0x01; b[25] = 0x2A
                writeLeUInt16(b, 26, width and 0x3FFF)
                writeLeUInt16(b, 28, height and 0x3FFF)
            }

        fun buildVp8L(width: Int, height: Int, riffSize: Long, chunkSize: Long, totalLen: Int): ByteArray =
            ByteArray(totalLen).also { b ->
                writeRiffWebpPrefix(b, riffSize, 0x4C, chunkSize)
                b[20] = 0x2F
                val bits = ((width - 1) and 0x3FFF) or (((height - 1) and 0x3FFF) shl 14)
                writeLeUInt32(b, 21, bits.toLong() and 0xFFFFFFFFL)
            }

        fun buildVp8X(width: Int, height: Int, riffSize: Long, chunkSize: Long, totalLen: Int): ByteArray =
            ByteArray(totalLen).also { b ->
                writeRiffWebpPrefix(b, riffSize, 0x58, chunkSize)
                writeLeUInt24(b, 24, width - 1)
                writeLeUInt24(b, 27, height - 1)
            }

        fun buildValidVp8XWithVp8L(width: Int, height: Int, vp8lChunkSize: Long = 7L): ByteArray {
            val pad = vp8lChunkSize and 1L
            val rSize = 4L + 18L + 8L + vp8lChunkSize + pad
            return ByteArray((8L + rSize).toInt()).also { b ->
                writeRiffWebpPrefix(b, rSize, 0x58, 10L)
                writeLeUInt24(b, 24, width - 1)
                writeLeUInt24(b, 27, height - 1)
                b[30] = 0x56; b[31] = 0x50; b[32] = 0x38; b[33] = 0x4C // VP8L
                writeLeUInt32(b, 34, vp8lChunkSize)
                b[38] = 0x2F
                val bits = ((width - 1) and 0x3FFF) or (((height - 1) and 0x3FFF) shl 14)
                writeLeUInt32(b, 39, bits.toLong() and 0xFFFFFFFFL)
            }
        }

        // 1. Minimal valid RFC 9649 VP8 (chunkSize > 10) / VP8L (chunkSize > 5, odd 0x00 pad) / VP8X (+ inner VP8L) accepted
        val validVp8 = buildVp8(256, 256, riffSize = 24L, chunkSize = 11L, totalLen = 32)
        val validVp8L = buildVp8L(256, 256, riffSize = 20L, chunkSize = 7L, totalLen = 28)
        val validVp8X = buildValidVp8XWithVp8L(256, 256)
        // Imageless VP8X rejected per PROTO-001
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8X(256, 256, riffSize = 22L, chunkSize = 10L, totalLen = 30)))
        for ((name, bytes) in listOf("VP8 " to validVp8, "VP8L" to validVp8L, "VP8X" to validVp8X)) {
            val packed = TileValidation.parseValidTileDimensions(bytes)
            assertTrue("$name minimal valid header rejected", packed >= 0L)
            assertEquals(256, TileValidation.unpackWidth(packed))
            assertEquals(256, TileValidation.unpackHeight(packed))
        }

        // 2. RIFF-vs-chunk invariant (12 + chunkSize > riffSize) strictly enforced across VP8 / VP8L / VP8X
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8X(256, 256, riffSize = 12L, chunkSize = 10L, totalLen = 30)))
        assertFalse(TileValidation.isValidWebpTile(buildVp8X(256, 256, riffSize = 12L, chunkSize = 10L, totalLen = 30)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8X(256, 256, riffSize = 21L, chunkSize = 10L, totalLen = 30)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8(256, 256, riffSize = 21L, chunkSize = 10L, totalLen = 40)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8(256, 256, riffSize = 30L, chunkSize = 19L, totalLen = 40)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8L(256, 256, riffSize = 16L, chunkSize = 5L, totalLen = 40)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8L(256, 256, riffSize = 25L, chunkSize = 14L, totalLen = 40)))

        // 3. Unsigned 32-bit chunkSize/riffSize overflow & dimension OOM bombs rejected
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8(256, 256, riffSize = 22L, chunkSize = 0xFFFF_FFFFL, totalLen = 30)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8L(256, 256, riffSize = 17L, chunkSize = 0xFFFF_FFFFL, totalLen = 25)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8X(256, 256, riffSize = 22L, chunkSize = 0xFFFF_FFFFL, totalLen = 30)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8X(256, 256, riffSize = 0xFFFF_FFFFL, chunkSize = 10L, totalLen = 30)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8X(513, 256, riffSize = 22L, chunkSize = 10L, totalLen = 30)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8X(16_384, 16_384, riffSize = 22L, chunkSize = 10L, totalLen = 30)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8L(256, 513, riffSize = 17L, chunkSize = 5L, totalLen = 25)))
        assertEquals(-1L, TileValidation.parseWebpDimensions(buildVp8(0, 256, riffSize = 22L, chunkSize = 10L, totalLen = 30)))

        // 4. Non-positive maxDim rejected for both WebP and PNG
        val minimalPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00
        )
        for (badMax in intArrayOf(0, -1, Int.MIN_VALUE)) {
            assertEquals(-1L, TileValidation.parseWebpDimensions(validVp8X, maxDim = badMax))
            assertEquals(-1L, TileValidation.parsePngDimensions(minimalPng, maxDim = badMax))
        }

        // 5. Seeded valid & bit-flipped RFC 9649 WebP fuzzer enforcing exact RIFF/chunk/pad post-conditions
        val rng = Random(20261129)
        repeat(150) { step ->
            val w = rng.nextInt(1, TileValidation.MAX_WEBP_DIMENSION + 1)
            val h = rng.nextInt(1, TileValidation.MAX_WEBP_DIMENSION + 1)
            val validBytes = when (step % 3) {
                0 -> {
                    val cSize = 11L + rng.nextInt(0, 16)
                    val rSize = 12L + cSize + (cSize and 1L)
                    buildVp8(w, h, rSize, cSize, (rSize + 8L).toInt())
                }
                1 -> {
                    val cSize = 6L + rng.nextInt(0, 16)
                    val rSize = 12L + cSize + (cSize and 1L)
                    buildVp8L(w, h, rSize, cSize, (rSize + 8L).toInt())
                }
                else -> buildValidVp8XWithVp8L(w, h, vp8lChunkSize = 6L + rng.nextInt(0, 16))
            }
            val packed = TileValidation.parseValidTileDimensions(validBytes)
            assertTrue("Valid generated WebP #$step rejected", packed >= 0L)
            assertEquals(w, TileValidation.unpackWidth(packed))
            assertEquals(h, TileValidation.unpackHeight(packed))

            // Bit-flip fuzzer: never throws, and any accepted mutated buffer MUST satisfy RIFF-vs-chunk & dim invariants
            val mutated = validBytes.copyOf()
            val flips = rng.nextInt(1, 5)
            repeat(flips) {
                val idx = rng.nextInt(mutated.size)
                mutated[idx] = (mutated[idx].toInt() xor (1 shl rng.nextInt(8))).toByte()
            }
            val mutPacked = TileValidation.parseWebpDimensions(mutated)
            if (mutPacked >= 0L) {
                val rSize = readLeUInt32(mutated, 4)
                val cSize = readLeUInt32(mutated, 16)
                assertTrue("Accepted mutated WebP violated riffSize bounds", rSize >= 12L && rSize + 8L <= mutated.size.toLong())
                assertTrue("Accepted mutated WebP violated 12 + chunkSize <= riffSize", 12L + cSize <= rSize)
                assertTrue(TileValidation.unpackWidth(mutPacked) in 1..TileValidation.MAX_WEBP_DIMENSION)
                assertTrue(TileValidation.unpackHeight(mutPacked) in 1..TileValidation.MAX_WEBP_DIMENSION)
            }
        }
    }
}
