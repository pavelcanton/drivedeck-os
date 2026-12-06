package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Locale
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class MaintenanceAndSolarPropertyTest {

    @Test
    fun maintenanceAndSchedule_300SeededOpChainsPreserveSiblingIsolationAndInvariants() {
        val rng = Random(0xAA17_1001L)
        var cfg = MaintenanceConfig(
            odometerBaseKm = 1_200.0,
            serviceStartOdoKm = 800.0,
            grmStartOdoKm = 500.0,
            plugsStartOdoKm = 900.0,
            brakeFluidStartOdoKm = 600.0
        )
        var gpsKm = 350.0
        var engineSec = 100_000L

        // Targeted mutant-killer: baseDelta > 0 && gpsKm > 0 must preserve EVERY sibling doneKm exactly
        val beforeItems = ServiceSchedule.computeItems(cfg, gpsKm, engineSec).associateBy { it.kind }
        val raisedOil = MaintenanceTracker.withServiceDoneKm(cfg, gpsKm, alreadyDrivenKm = 5_000.0)
        val afterOilItems = ServiceSchedule.computeItems(raisedOil, gpsKm, engineSec).associateBy { it.kind }
        assertEquals(5_000.0, afterOilItems.getValue(MaintenanceItemKind.OIL).doneKm, 1e-6)
        for (sibling in listOf(MaintenanceItemKind.GRM, MaintenanceItemKind.PLUGS_FILTERS, MaintenanceItemKind.BRAKE_FLUID)) {
            assertEquals("Sibling $sibling distorted by oil baseDelta", beforeItems.getValue(sibling).doneKm, afterOilItems.getValue(sibling).doneKm, 1e-6)
        }

        for (target in listOf(MaintenanceItemKind.GRM, MaintenanceItemKind.PLUGS_FILTERS, MaintenanceItemKind.BRAKE_FLUID)) {
            val baseBefore = ServiceSchedule.computeItems(cfg, gpsKm, engineSec).associateBy { it.kind }
            val raised = ServiceSchedule.withItemDoneKm(cfg, target, gpsKm, alreadyDrivenKm = 9_500.0)
            val baseAfter = ServiceSchedule.computeItems(raised, gpsKm, engineSec).associateBy { it.kind }
            assertEquals(9_500.0, baseAfter.getValue(target).doneKm, 1e-6)
            for (sibling in MaintenanceItemKind.entries) {
                if (sibling != target) {
                    assertEquals(
                        "Sibling $sibling distorted when raising $target under baseDelta>0 && gpsKm>0",
                        baseBefore.getValue(sibling).doneKm,
                        baseAfter.getValue(sibling).doneKm,
                        1e-6
                    )
                }
            }
        }

        // 300 seeded op chains verifying invariants, sanitizeConfig idempotence, and monotonic alert escalation
        for (step in 0 until 300) {
            val prevItems = ServiceSchedule.computeItems(cfg, gpsKm, engineSec).associateBy { it.kind }
            when (rng.nextInt(7)) {
                0 -> {
                    val target = MaintenanceItemKind.entries[rng.nextInt(4)]
                    val desiredDone = rng.nextDouble() * target.maxIntervalKm
                    val next = ServiceSchedule.withItemDoneKm(cfg, target, gpsKm, desiredDone)
                    val nextItems = ServiceSchedule.computeItems(next, gpsKm, engineSec).associateBy { it.kind }
                    // Sibling doneKm preserved whenever odometer didn't hit MAX cap
                    val curTotal = (cfg.odometerBaseKm + gpsKm)
                    if (curTotal < MaintenanceConfig.MAX_ODOMETER_KM - target.maxIntervalKm) {
                        for (s in MaintenanceItemKind.entries) {
                            if (s != target) {
                                assertEquals(
                                    "Step $step sibling $s changed after withItemDoneKm($target)",
                                    prevItems.getValue(s).doneKm,
                                    nextItems.getValue(s).doneKm,
                                    1e-5
                                )
                            }
                        }
                    }
                    cfg = next
                }
                1 -> {
                    val desiredOdo = gpsKm + rng.nextDouble() * 400_000.0
                    val next = MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsKm, desiredOdo)
                    val nextItems = ServiceSchedule.computeItems(next, gpsKm, engineSec).associateBy { it.kind }
                    val maxDone = prevItems.values.maxOf { it.doneKm }
                    if (desiredOdo >= maxDone && desiredOdo <= MaintenanceConfig.MAX_ODOMETER_KM - 1.0) {
                        for (k in MaintenanceItemKind.entries) {
                            assertEquals(
                                "Step $step item $k doneKm changed after withDisplayedOdometerKm",
                                prevItems.getValue(k).doneKm,
                                nextItems.getValue(k).doneKm,
                                1e-5
                            )
                        }
                    }
                    cfg = next
                }
                2 -> {
                    val target = MaintenanceItemKind.entries[rng.nextInt(4)]
                    cfg = ServiceSchedule.markItemDone(cfg, target, gpsKm, engineSec)
                }
                3 -> {
                    val target = MaintenanceItemKind.entries[rng.nextInt(4)]
                    cfg = ServiceSchedule.withItemIntervalKm(cfg, target, rng.nextInt(-5_000, 250_000))
                }
                4 -> {
                    // Advance gpsKm + engineSec -> alert level must never downgrade monotonically
                    val nextGps = gpsKm + rng.nextDouble() * 500.0
                    val nextEng = engineSec + rng.nextLong(0L, 50_000L)
                    val nextItems = ServiceSchedule.computeItems(cfg, nextGps, nextEng).associateBy { it.kind }
                    for (k in MaintenanceItemKind.entries) {
                        assertTrue(
                            "Step $step alert downgraded for $k",
                            nextItems.getValue(k).alertLevel.ordinal >= prevItems.getValue(k).alertLevel.ordinal
                        )
                    }
                    gpsKm = nextGps
                    engineSec = nextEng
                }
                5 -> {
                    // Hostile unsanitized config idempotence check
                    val hostile = cfg.copy(
                        odometerBaseKm = if (rng.nextBoolean()) Double.NaN else -50.0,
                        serviceIntervalKm = -100,
                        serviceIntervalHours = 999_999
                    )
                    val s1 = MaintenanceTracker.sanitizeConfig(hostile)
                    val s2 = MaintenanceTracker.sanitizeConfig(s1)
                    assertEquals("sanitizeConfig idempotence failed at step $step", s1, s2)
                }
                else -> {
                    gpsKm += rng.nextDouble() * 50.0
                    engineSec += rng.nextLong(0L, 3_600L)
                }
            }

            val sanitized = MaintenanceTracker.sanitizeConfig(cfg)
            assertEquals("sanitizeConfig not idempotent at step $step", sanitized, MaintenanceTracker.sanitizeConfig(sanitized))
            val items = ServiceSchedule.computeItems(cfg, gpsKm, engineSec)
            for (item in items) {
                assertEquals("Step $step ${item.kind} doneKm + remainingKm == intervalKm", item.intervalKm.toDouble(), item.doneKm + item.remainingKm, 1e-6)
                assertTrue("Step $step ${item.kind} progress in [0,1]", item.progressFraction in 0f..1f)
            }
        }
    }

    @Test
    fun osagoCalendar_exhaustive29220DaysUnderUsAndRuLocalesPlusAll60NonLeapFeb29Rejections() {
        val prevLocale = Locale.getDefault()
        try {
            val start = LocalDate.of(2020, 1, 1)
            val end = LocalDate.of(2099, 12, 31)
            val totalDays = end.toEpochDay() - start.toEpochDay() + 1L
            assertEquals(29_220L, totalDays)

            for (loc in listOf(Locale.US, Locale("ru", "RU"))) {
                Locale.setDefault(loc)
                var day = start.toEpochDay()
                while (day <= end.toEpochDay()) {
                    val formatted = ServiceSchedule.formatEpochDayRu(day)
                    assertEquals("Locale $loc day $day format len", 10, formatted.length)
                    val digits = formatted.replace(".", "")
                    val parsed = ServiceSchedule.parseDateDigitsToEpochDay(digits)
                    assertEquals("Locale $loc roundtrip mismatch for $formatted", day, parsed)
                    day++
                }
            }

            // All 60 non-leap years in 2020..2099 must reject 29.02.YYYY; all 20 leap years must accept
            var nonLeapCount = 0
            var leapCount = 0
            for (year in 2020..2099) {
                val res = ServiceSchedule.parseDateDigitsToEpochDay("2902$year")
                if (LocalDate.of(year, 1, 1).isLeapYear) {
                    assertNotNull("Leap year $year Feb 29 must parse", res)
                    leapCount++
                } else {
                    assertNull("Non-leap year $year Feb 29 must reject", res)
                    nonLeapCount++
                }
            }
            assertEquals(60, nonLeapCount)
            assertEquals(20, leapCount)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun noaaSolarCalculator_matchesAnalyticOracleAndPeriodicIdentitiesAcross500GlobalPoints() {
        val rng = Random(0x501A_2002L)
        for (i in 0 until 500) {
            val lat = -89.5 + rng.nextDouble() * 179.0
            val lon = -180.0 + rng.nextDouble() * 360.0
            val doy = 1 + rng.nextInt(364)
            val utc = rng.nextDouble() * 24.0

            val actual = NoaaSolarCalculator.solarZenithDegrees(lat, lon, doy, utc)
            val expected = independentNoaaZenithOracle(lat, lon, doy, utc)
            assertEquals("Point #$i oracle mismatch", expected, actual, 1e-6)
            assertTrue("Point #$i zenith in [0,180]", actual in 0.0..180.0)

            // Periodicity: lon +- 360 deg
            val plus360 = NoaaSolarCalculator.solarZenithDegrees(lat, lon + 360.0, doy, utc)
            val minus360 = NoaaSolarCalculator.solarZenithDegrees(lat, lon - 360.0, doy, utc)
            assertEquals("Point #$i lon+360 periodicity", actual, plus360, 1e-6)
            assertEquals("Point #$i lon-360 periodicity", actual, minus360, 1e-6)

            // Periodicity: (doy, utc + 24) == (doy + 1, utc)
            val nextViaUtc = NoaaSolarCalculator.solarZenithDegrees(lat, lon, doy, utc + 24.0)
            val nextViaDoy = NoaaSolarCalculator.solarZenithDegrees(lat, lon, doy + 1, utc)
            assertEquals("Point #$i (doy,utc+24)==(doy+1,utc)", nextViaDoy, nextViaUtc, 1e-6)
        }
    }

    @Test
    fun fmRadioPresets_resolveNextPresetTenthsInvertibilityAndFullCycleVisit() {
        val rng = Random(0xF320_3003L)
        for (trial in 0 until 200) {
            val count = 2 + rng.nextInt(8)
            val presets = buildList {
                while (size < count) {
                    val f = FmRadioPresets.MIN_TENTHS + rng.nextInt(FmRadioPresets.MAX_TENTHS - FmRadioPresets.MIN_TENTHS + 1)
                    if (f !in this) add(f)
                }
            }
            // Start from any preset: forward then backward returns to exact start; N forward steps visit every preset once
            for (start in presets) {
                val fwd = FmRadioPresets.resolveNextPresetTenths(start, presets, forward = true)
                assertNotNull(fwd)
                val back = FmRadioPresets.resolveNextPresetTenths(fwd!!, presets, forward = false)
                assertEquals("Trial $trial forward/backward invertibility from $start", start, back)
            }
            val visitedFwd = LinkedHashSet<Int>()
            var cur = presets[0]
            repeat(presets.size) {
                visitedFwd.add(cur)
                cur = FmRadioPresets.resolveNextPresetTenths(cur, presets, forward = true)!!
            }
            assertEquals("Trial $trial full-cycle forward return", presets[0], cur)
            assertEquals("Trial $trial full-cycle visits all presets", presets.toSet(), visitedFwd)

            val visitedBack = LinkedHashSet<Int>()
            cur = presets[0]
            repeat(presets.size) {
                visitedBack.add(cur)
                cur = FmRadioPresets.resolveNextPresetTenths(cur, presets, forward = false)!!
            }
            assertEquals("Trial $trial full-cycle backward return", presets[0], cur)
            assertEquals("Trial $trial full-cycle backward visits all presets", presets.toSet(), visitedBack)

            // Between-preset frequency jumps to nearest directional preset (or wraps)
            val offFreq = FmRadioPresets.MIN_TENTHS + rng.nextInt(FmRadioPresets.MAX_TENTHS - FmRadioPresets.MIN_TENTHS + 1)
            if (offFreq !in presets) {
                val sorted = presets.sorted()
                val expFwd = sorted.firstOrNull { it > offFreq } ?: sorted.first()
                val expBack = sorted.lastOrNull { it < offFreq } ?: sorted.last()
                assertEquals(expFwd, FmRadioPresets.resolveNextPresetTenths(offFreq, presets, forward = true))
                assertEquals(expBack, FmRadioPresets.resolveNextPresetTenths(offFreq, presets, forward = false))
            }
        }
    }

    private fun independentNoaaZenithOracle(latDeg: Double, lonDeg: Double, doy: Int, utcHours: Double): Double {
        // USNO Astronomical Almanac / NOAA J2000 low-precision solar coordinates (MATH-007)
        val n = 9496.5 + (doy - 1.0) + (utcHours / 24.0)
        val l = (((280.460 + 0.9856474 * n) % 360.0) + 360.0) % 360.0
        val gRad = Math.toRadians((((357.528 + 0.9856003 * n) % 360.0) + 360.0) % 360.0)
        val lambdaRad = Math.toRadians(l + 1.915 * sin(gRad) + 0.020 * sin(2.0 * gRad))
        val epsRad = Math.toRadians(23.439 - 0.0000004 * n)
        val declRad = kotlin.math.asin((sin(epsRad) * sin(lambdaRad)).coerceIn(-1.0, 1.0))
        val raDeg = (((Math.toDegrees(kotlin.math.atan2(cos(epsRad) * sin(lambdaRad), cos(lambdaRad))) % 360.0) + 360.0) % 360.0)
        val diffDeg = ((((l - raDeg + 180.0) % 360.0) + 360.0) % 360.0) - 180.0
        val eqMin = 4.0 * diffDeg
        var tst = ((utcHours % 24.0) * 60.0 + eqMin + 4.0 * (lonDeg % 360.0)) % 1440.0
        if (tst < 0.0) tst += 1440.0
        val haRad = Math.toRadians(tst / 4.0 - 180.0)
        val latRad = Math.toRadians(latDeg.coerceIn(-90.0, 90.0))
        val cz = (sin(latRad) * sin(declRad) + cos(latRad) * cos(declRad) * cos(haRad)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cz))
    }
}
