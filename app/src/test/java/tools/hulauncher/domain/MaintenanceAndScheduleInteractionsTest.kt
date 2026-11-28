package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.random.Random

class MaintenanceAndScheduleInteractionsTest {

    // -------------------------------------------------------------------------
    // Group 1: MaintenanceTracker.sanitizeConfig / sanitizeEngineSeconds / TripCardMode.next (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun maintenanceSanitize_nominalConfigEngineSecondsAndTripCardModeCycle() {
        val valid = MaintenanceConfig(
            odometerBaseKm = 142_500.0,
            serviceIntervalKm = 7_500,
            serviceIntervalHours = 250,
            serviceStartOdoKm = 140_000.0,
            serviceStartEngineSec = 36_000L,
            grmIntervalKm = 60_000,
            grmStartOdoKm = 110_000.0,
            plugsIntervalKm = 30_000,
            plugsStartOdoKm = 130_000.0,
            brakeFluidIntervalKm = 40_000,
            brakeFluidStartOdoKm = 120_000.0,
            osagoExpiryEpochDay = LocalDate.of(2027, 6, 15).toEpochDay()
        )
        assertEquals(valid, MaintenanceTracker.sanitizeConfig(valid))
        assertEquals(72_000L, MaintenanceTracker.sanitizeEngineSeconds(72_000L))

        assertEquals(TripCardMode.SERVICE, TripCardMode.TRIP.next())
        assertEquals(TripCardMode.ODOMETER, TripCardMode.SERVICE.next())
        assertEquals(TripCardMode.TRIP, TripCardMode.ODOMETER.next())
    }

    @Test
    fun maintenanceSanitize_exactMinMaxIntervalOdometerEngineSecAndOsagoBoundaries() {
        val atMin = MaintenanceTracker.sanitizeConfig(
            MaintenanceConfig(
                odometerBaseKm = 0.0,
                serviceIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM,
                serviceIntervalHours = MaintenanceConfig.MIN_INTERVAL_HOURS,
                serviceStartEngineSec = 0L,
                grmIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM,
                plugsIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM,
                brakeFluidIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM,
                osagoExpiryEpochDay = MaintenanceConfig.MIN_OSAGO_EPOCH_DAY
            )
        )
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, atMin.serviceIntervalKm)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_HOURS, atMin.serviceIntervalHours)
        assertEquals(MaintenanceConfig.MIN_OSAGO_EPOCH_DAY, atMin.osagoExpiryEpochDay)

        val atMax = MaintenanceTracker.sanitizeConfig(
            MaintenanceConfig(
                odometerBaseKm = MaintenanceConfig.MAX_ODOMETER_KM,
                serviceIntervalKm = MaintenanceConfig.MAX_INTERVAL_KM,
                serviceIntervalHours = MaintenanceConfig.MAX_INTERVAL_HOURS,
                serviceStartEngineSec = MaintenanceConfig.MAX_ENGINE_SECONDS,
                grmIntervalKm = MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM,
                plugsIntervalKm = MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM,
                brakeFluidIntervalKm = MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM,
                osagoExpiryEpochDay = MaintenanceConfig.MAX_OSAGO_EPOCH_DAY
            )
        )
        assertEquals(MaintenanceConfig.MAX_ODOMETER_KM, atMax.odometerBaseKm, 0.0)
        assertEquals(MaintenanceConfig.MAX_INTERVAL_KM, atMax.serviceIntervalKm)
        assertEquals(MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM, atMax.grmIntervalKm)
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, atMax.serviceStartEngineSec)
        assertEquals(MaintenanceConfig.MAX_OSAGO_EPOCH_DAY, atMax.osagoExpiryEpochDay)

        // Just outside OSAGO bounds resets to 0L
        assertEquals(0L, MaintenanceTracker.sanitizeConfig(MaintenanceConfig(osagoExpiryEpochDay = MaintenanceConfig.MIN_OSAGO_EPOCH_DAY - 1L)).osagoExpiryEpochDay)
        assertEquals(0L, MaintenanceTracker.sanitizeConfig(MaintenanceConfig(osagoExpiryEpochDay = MaintenanceConfig.MAX_OSAGO_EPOCH_DAY + 1L)).osagoExpiryEpochDay)
    }

    @Test
    fun maintenanceSanitize_nanInfinityNegativeAndOverflowInputsRecovered() {
        val hostile = MaintenanceConfig(
            odometerBaseKm = Double.NaN,
            serviceIntervalKm = -500,
            serviceIntervalHours = 99_999,
            serviceStartOdoKm = Double.POSITIVE_INFINITY,
            serviceStartEngineSec = -100L,
            grmIntervalKm = 500_000,
            grmStartOdoKm = Double.NEGATIVE_INFINITY,
            plugsIntervalKm = 0,
            plugsStartOdoKm = -400.0,
            brakeFluidIntervalKm = Int.MAX_VALUE,
            brakeFluidStartOdoKm = 9_999_999.0,
            osagoExpiryEpochDay = -999L
        )
        val clean = MaintenanceTracker.sanitizeConfig(hostile)
        assertEquals(0.0, clean.odometerBaseKm, 0.0)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, clean.serviceIntervalKm)
        assertEquals(MaintenanceConfig.MAX_INTERVAL_HOURS, clean.serviceIntervalHours)
        assertEquals(0.0, clean.serviceStartOdoKm, 0.0)
        assertEquals(0L, clean.serviceStartEngineSec)
        assertEquals(MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM, clean.grmIntervalKm)
        assertEquals(0.0, clean.grmStartOdoKm, 0.0)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, clean.plugsIntervalKm)
        assertEquals(0.0, clean.plugsStartOdoKm, 0.0)
        assertEquals(MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM, clean.brakeFluidIntervalKm)
        assertEquals(MaintenanceConfig.MAX_ODOMETER_KM, clean.brakeFluidStartOdoKm, 0.0)
        assertEquals(0L, clean.osagoExpiryEpochDay)

        assertEquals(0L, MaintenanceTracker.sanitizeEngineSeconds(-1L))
        assertEquals(0L, MaintenanceTracker.sanitizeEngineSeconds(Long.MIN_VALUE))
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, MaintenanceTracker.sanitizeEngineSeconds(Long.MAX_VALUE))
    }

    @Test
    fun maintenanceSanitize_corruptMixedConfigPreservesAllValidFields() {
        val validOsago = LocalDate.of(2028, 3, 1).toEpochDay()
        val mixed = MaintenanceConfig(
            odometerBaseKm = 150_000.0,
            serviceIntervalKm = 8_000,
            serviceIntervalHours = -10, // corrupt
            serviceStartOdoKm = 145_000.0,
            serviceStartEngineSec = Long.MAX_VALUE, // corrupt
            grmIntervalKm = 55_000,
            grmStartOdoKm = 120_000.0,
            plugsIntervalKm = 25_000,
            plugsStartOdoKm = Double.NaN, // corrupt
            brakeFluidIntervalKm = 40_000,
            brakeFluidStartOdoKm = 130_000.0,
            osagoExpiryEpochDay = validOsago
        )
        val clean = MaintenanceTracker.sanitizeConfig(mixed)
        assertEquals(150_000.0, clean.odometerBaseKm, 0.0)
        assertEquals(8_000, clean.serviceIntervalKm)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_HOURS, clean.serviceIntervalHours)
        assertEquals(145_000.0, clean.serviceStartOdoKm, 0.0)
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, clean.serviceStartEngineSec)
        assertEquals(55_000, clean.grmIntervalKm)
        assertEquals(120_000.0, clean.grmStartOdoKm, 0.0)
        assertEquals(25_000, clean.plugsIntervalKm)
        assertEquals(0.0, clean.plugsStartOdoKm, 0.0)
        assertEquals(130_000.0, clean.brakeFluidStartOdoKm, 0.0)
        assertEquals(validOsago, clean.osagoExpiryEpochDay)
    }

    @Test
    fun maintenanceSanitize_idempotencyAndTripCardModeThreeStepIdentity() {
        val raw = MaintenanceConfig(
            odometerBaseKm = -50.0,
            serviceIntervalKm = 999_999,
            serviceIntervalHours = 5,
            serviceStartEngineSec = -5L,
            osagoExpiryEpochDay = 100L
        )
        val once = MaintenanceTracker.sanitizeConfig(raw)
        val twice = MaintenanceTracker.sanitizeConfig(once)
        assertEquals(once, twice)

        for (mode in TripCardMode.entries) {
            assertEquals(mode, mode.next().next().next())
            assertTrue(mode.shortRu.isNotBlank())
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: MaintenanceTracker.computeStatus / formatKmInteger (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun maintenanceComputeStatus_nominalOkWarningOverdueByKmAndMotoHours() {
        val cfg = MaintenanceConfig(
            odometerBaseKm = 100_000.0,
            serviceIntervalKm = 7_500,
            serviceIntervalHours = 250,
            serviceStartOdoKm = 100_000.0,
            serviceStartEngineSec = 0L
        )
        // Freshly serviced -> OK
        val ok = MaintenanceTracker.computeStatus(cfg, gpsAccumulatedKm = 3_000.0, totalEngineSeconds = 100 * 3_600L)
        assertEquals(ServiceAlertLevel.OK, ok.alertLevel)
        assertEquals(103_000.0, ok.totalOdometerKm, 1e-6)
        assertEquals(4_500.0, ok.serviceRemainingKm, 1e-6)
        assertEquals(150.0, ok.serviceRemainingHours, 1e-6)
        assertEquals(0.4f, ok.progressFraction, 1e-4f)

        // Low km (1000 km) but high Siberian winter idle hours (235h -> 15h left <= 20h) -> WARNING by hours
        val warnHours = MaintenanceTracker.computeStatus(cfg, gpsAccumulatedKm = 1_000.0, totalEngineSeconds = 235 * 3_600L)
        assertEquals(ServiceAlertLevel.WARNING, warnHours.alertLevel)
        assertEquals(235.0 / 250.0, warnHours.progressFraction.toDouble(), 1e-4)

        // Overdue by hours while km is fine -> OVERDUE
        val overdueHours = MaintenanceTracker.computeStatus(cfg, gpsAccumulatedKm = 1_000.0, totalEngineSeconds = 250 * 3_600L)
        assertEquals(ServiceAlertLevel.OVERDUE, overdueHours.alertLevel)
        assertEquals(1.0f, overdueHours.progressFraction, 0f)
    }

    @Test
    fun maintenanceComputeStatus_exact500Km20HoursAndFormatKmGroupingBoundaries() {
        val cfg = MaintenanceConfig(odometerBaseKm = 10_000.0, serviceIntervalKm = 7_500, serviceIntervalHours = 250, serviceStartOdoKm = 10_000.0)
        // Exact km warning boundary: remaining = 500.0 -> WARNING; 500.1 -> OK
        assertEquals(ServiceAlertLevel.OK, MaintenanceTracker.computeStatus(cfg, 6_999.9, 0L).alertLevel)
        assertEquals(ServiceAlertLevel.WARNING, MaintenanceTracker.computeStatus(cfg, 7_000.0, 0L).alertLevel)
        assertEquals(ServiceAlertLevel.WARNING, MaintenanceTracker.computeStatus(cfg, 7_499.9, 0L).alertLevel)
        assertEquals(ServiceAlertLevel.OVERDUE, MaintenanceTracker.computeStatus(cfg, 7_500.0, 0L).alertLevel)

        // Exact hours warning boundary: 229.9h -> OK (20.1h left); 230.0h -> WARNING (20.0h left); 250.0h -> OVERDUE
        assertEquals(ServiceAlertLevel.OK, MaintenanceTracker.computeStatus(cfg, 0.0, (229.9 * 3600).toLong()).alertLevel)
        assertEquals(ServiceAlertLevel.WARNING, MaintenanceTracker.computeStatus(cfg, 0.0, 230L * 3600L).alertLevel)
        assertEquals(ServiceAlertLevel.OVERDUE, MaintenanceTracker.computeStatus(cfg, 0.0, 250L * 3600L).alertLevel)

        // formatKmInteger grouping boundaries
        assertEquals("0", MaintenanceTracker.formatKmInteger(0.0))
        assertEquals("999", MaintenanceTracker.formatKmInteger(999.4))
        assertEquals("1 000", MaintenanceTracker.formatKmInteger(999.6))
        assertEquals("1 000", MaintenanceTracker.formatKmInteger(1_000.0))
        assertEquals("100 000", MaintenanceTracker.formatKmInteger(100_000.0))
        assertEquals("1 234 567", MaintenanceTracker.formatKmInteger(1_234_567.0))
    }

    @Test
    fun maintenanceComputeStatus_nanNegativeGpsAndStartAheadOfCurrentOdoSafe() {
        val cfg = MaintenanceConfig(
            odometerBaseKm = 50_000.0,
            serviceStartOdoKm = 60_000.0, // start ahead of current odo -> doneKm clamps to 0.0
            serviceStartEngineSec = 50_000L
        )
        val status = MaintenanceTracker.computeStatus(cfg, gpsAccumulatedKm = Double.NaN, totalEngineSeconds = -100L)
        assertEquals(50_000.0, status.totalOdometerKm, 0.0)
        assertEquals(0.0, status.serviceDoneKm, 0.0)
        assertEquals(0.0, status.serviceDoneHours, 0.0)
        assertEquals(ServiceAlertLevel.OK, status.alertLevel)

        assertEquals("0", MaintenanceTracker.formatKmInteger(Double.NaN))
        assertEquals("0", MaintenanceTracker.formatKmInteger(Double.NEGATIVE_INFINITY))
        assertEquals("0", MaintenanceTracker.formatKmInteger(Double.POSITIVE_INFINITY))
        assertEquals("0", MaintenanceTracker.formatKmInteger(-123.0))
    }

    @Test
    fun maintenanceComputeStatus_drivingAccumulationCrossesOkWarningOverdue() {
        val cfg = MaintenanceConfig(odometerBaseKm = 142_000.0, serviceIntervalKm = 5_000, serviceStartOdoKm = 142_000.0)
        val levels = listOf(0.0, 2_500.0, 4_499.0, 4_500.0, 4_999.0, 5_000.0, 5_800.0).map { km ->
            MaintenanceTracker.computeStatus(cfg, gpsAccumulatedKm = km, totalEngineSeconds = 0L).alertLevel
        }
        assertEquals(
            listOf(
                ServiceAlertLevel.OK,
                ServiceAlertLevel.OK,
                ServiceAlertLevel.OK,
                ServiceAlertLevel.WARNING,
                ServiceAlertLevel.WARNING,
                ServiceAlertLevel.OVERDUE,
                ServiceAlertLevel.OVERDUE
            ),
            levels
        )
    }

    @Test
    fun maintenanceFormatKmInteger_roundTripDigitPreservationAndDeterminism() {
        val values = longArrayOf(0L, 5L, 42L, 999L, 1_000L, 12_345L, 142_500L, 2_000_000L)
        for (v in values) {
            val formatted = MaintenanceTracker.formatKmInteger(v.toDouble())
            assertEquals(v, formatted.replace(" ", "").toLong())
            assertEquals(formatted, MaintenanceTracker.formatKmInteger(v.toDouble()))
        }
    }

    // -------------------------------------------------------------------------
    // Group 3: markOilChanged / withDisplayedOdometerKm / withServiceDoneKm (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun maintenanceMutations_nominalOilResetOdometerSyncAndServiceDoneAdjustment() {
        val base = MaintenanceConfig(
            odometerBaseKm = 100_000.0,
            serviceStartOdoKm = 94_000.0,
            serviceStartEngineSec = 10_000L,
            grmStartOdoKm = 80_000.0
        )
        // Mark oil changed at +1_500 GPS km & 900_000 engine sec
        val afterOil = MaintenanceTracker.markOilChanged(base, gpsAccumulatedKm = 1_500.0, totalEngineSeconds = 900_000L)
        assertEquals(101_500.0, afterOil.serviceStartOdoKm, 1e-6)
        assertEquals(900_000L, afterOil.serviceStartEngineSec)
        assertEquals(80_000.0, afterOil.grmStartOdoKm, 1e-6)
        val oilStatus = MaintenanceTracker.computeStatus(afterOil, 1_500.0, 900_000L)
        assertEquals(0.0, oilStatus.serviceDoneKm, 1e-6)
        assertEquals(0.0, oilStatus.serviceDoneHours, 1e-6)

        // Sync displayed odometer to 142_500 km while keeping exact 0 km oil done & 21_500 km GRM done
        val synced = MaintenanceTracker.withDisplayedOdometerKm(afterOil, gpsAccumulatedKm = 1_500.0, desiredDisplayedOdoKm = 142_500.0)
        assertEquals(142_500.0, MaintenanceTracker.computeStatus(synced, 1_500.0, 900_000L).totalOdometerKm, 1e-6)
        assertEquals(0.0, MaintenanceTracker.computeStatus(synced, 1_500.0, 900_000L).serviceDoneKm, 1e-6)
        assertEquals(21_500.0, 142_500.0 - synced.grmStartOdoKm, 1e-6)

        // Set oil already driven 1_800 km before launcher install
        val withDone = MaintenanceTracker.withServiceDoneKm(synced, gpsAccumulatedKm = 1_500.0, alreadyDrivenKm = 1_800.0)
        assertEquals(1_800.0, MaintenanceTracker.computeStatus(withDone, 1_500.0, 900_000L).serviceDoneKm, 1e-6)
    }

    @Test
    fun maintenanceMutations_exactZeroMaxClampAndEqualToCurrentBoundaries() {
        val cfg = MaintenanceConfig(odometerBaseKm = 10_000.0, serviceStartOdoKm = 8_000.0)
        // Setting desired odometer equal to current is a no-op
        val same = MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsAccumulatedKm = 500.0, desiredDisplayedOdoKm = 10_500.0)
        assertEquals(cfg, same)

        // Clamping desired odometer to 0.0 when gps=500 -> base clamps to 0.0, displayed is 500.0
        val toZero = MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsAccumulatedKm = 500.0, desiredDisplayedOdoKm = 0.0)
        assertEquals(0.0, toZero.odometerBaseKm, 0.0)
        assertTrue(toZero.serviceStartOdoKm in 0.0..500.0)

        // Clamping desired odometer to MAX_ODOMETER_KM
        val toMax = MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsAccumulatedKm = 0.0, desiredDisplayedOdoKm = MaintenanceConfig.MAX_ODOMETER_KM)
        assertEquals(MaintenanceConfig.MAX_ODOMETER_KM, toMax.odometerBaseKm, 0.0)
    }

    @Test
    fun maintenanceMutations_nanNegativeAndExcessiveAlreadyDrivenClampedSafely() {
        val cfg = MaintenanceConfig(odometerBaseKm = 12_000.0, serviceStartOdoKm = 10_000.0)
        assertEquals(cfg, MaintenanceTracker.withDisplayedOdometerKm(cfg, 0.0, Double.NaN))
        assertEquals(cfg, MaintenanceTracker.withDisplayedOdometerKm(cfg, 0.0, Double.POSITIVE_INFINITY))
        assertEquals(cfg, MaintenanceTracker.withServiceDoneKm(cfg, 0.0, Double.NaN))

        // Negative alreadyDrivenKm clamps to 0.0
        val negDone = MaintenanceTracker.withServiceDoneKm(cfg, gpsAccumulatedKm = 0.0, alreadyDrivenKm = -500.0)
        assertEquals(0.0, MaintenanceTracker.computeStatus(negDone, 0.0, 0L).serviceDoneKm, 1e-6)

        // Excessive alreadyDrivenKm (> MAX_INTERVAL_KM = 30_000) clamps to 30_000 and lifts base odometer cleanly
        val hugeDone = MaintenanceTracker.withServiceDoneKm(cfg, gpsAccumulatedKm = 100.0, alreadyDrivenKm = 999_999.0)
        val st = MaintenanceTracker.computeStatus(hugeDone, gpsAccumulatedKm = 100.0, totalEngineSeconds = 0L)
        assertEquals(MaintenanceConfig.MAX_INTERVAL_KM.toDouble(), st.serviceDoneKm, 1e-6)
        assertEquals(MaintenanceConfig.MAX_INTERVAL_KM.toDouble(), st.totalOdometerKm, 1e-6)
    }

    @Test
    fun maintenanceMutations_calibrateOdoDriveMarkOilChangedRecalibrateSequence() {
        var cfg = MaintenanceConfig()
        // 1. Fresh install: sync cluster odometer to 142_500 km
        cfg = MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsAccumulatedKm = 0.0, desiredDisplayedOdoKm = 142_500.0)
        // 2. Mark oil changed 2_000 km ago
        cfg = MaintenanceTracker.withServiceDoneKm(cfg, gpsAccumulatedKm = 0.0, alreadyDrivenKm = 2_000.0)
        assertEquals(2_000.0, MaintenanceTracker.computeStatus(cfg, 0.0, 0L).serviceDoneKm, 1e-6)
        // 3. Drive 5_600 GPS km -> oil overdue (7_600 >= 7_500)
        assertEquals(ServiceAlertLevel.OVERDUE, MaintenanceTracker.computeStatus(cfg, 5_600.0, 150 * 3_600L).alertLevel)
        // 4. Perform oil change -> resets to 0 km & 0 hours
        cfg = MaintenanceTracker.markOilChanged(cfg, gpsAccumulatedKm = 5_600.0, totalEngineSeconds = 150 * 3_600L)
        val post = MaintenanceTracker.computeStatus(cfg, 5_600.0, 150 * 3_600L)
        assertEquals(ServiceAlertLevel.OK, post.alertLevel)
        assertEquals(0.0, post.serviceDoneKm, 1e-6)
        assertEquals(148_100.0, post.totalOdometerKm, 1e-6)
    }

    @Test
    fun maintenanceMutations_oilAdjustmentsPreserveExtendedServiceItemsInvariance() {
        val cfg = MaintenanceConfig(
            odometerBaseKm = 1_000.0,
            serviceStartOdoKm = 500.0,
            grmStartOdoKm = 200.0,
            plugsStartOdoKm = 400.0,
            brakeFluidStartOdoKm = 600.0
        )
        val before = ServiceSchedule.computeItems(cfg, gpsAccumulatedKm = 0.0, totalEngineSeconds = 0L)
            .associateBy { it.kind }

        // Setting oil done = 5_000 km lifts odometerBaseKm from 1_000 -> 5_000 (+4_000 delta)
        // Extended items (GRM/Plugs/BrakeFluid) must keep their exact doneKm (800, 600, 400)!
        val updated = MaintenanceTracker.withServiceDoneKm(cfg, gpsAccumulatedKm = 0.0, alreadyDrivenKm = 5_000.0)
        val after = ServiceSchedule.computeItems(updated, gpsAccumulatedKm = 0.0, totalEngineSeconds = 0L)
            .associateBy { it.kind }

        assertEquals(5_000.0, after[MaintenanceItemKind.OIL]!!.doneKm, 1e-6)
        assertEquals(before[MaintenanceItemKind.GRM]!!.doneKm, after[MaintenanceItemKind.GRM]!!.doneKm, 1e-6)
        assertEquals(before[MaintenanceItemKind.PLUGS_FILTERS]!!.doneKm, after[MaintenanceItemKind.PLUGS_FILTERS]!!.doneKm, 1e-6)
        assertEquals(before[MaintenanceItemKind.BRAKE_FLUID]!!.doneKm, after[MaintenanceItemKind.BRAKE_FLUID]!!.doneKm, 1e-6)
    }

    // -------------------------------------------------------------------------
    // Group 4: ServiceSchedule items (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun serviceSchedule_computeItemsAllFourKindsWithDistinctHoursAndIntervals() {
        val cfg = MaintenanceConfig(
            odometerBaseKm = 100_000.0,
            serviceStartOdoKm = 99_000.0,
            grmStartOdoKm = 60_000.0,
            plugsStartOdoKm = 80_000.0,
            brakeFluidStartOdoKm = 70_000.0
        )
        val items = ServiceSchedule.computeItems(cfg, gpsAccumulatedKm = 0.0, totalEngineSeconds = 36_000L)
        assertEquals(4, items.size)
        assertEquals(listOf(MaintenanceItemKind.OIL, MaintenanceItemKind.GRM, MaintenanceItemKind.PLUGS_FILTERS, MaintenanceItemKind.BRAKE_FLUID), items.map { it.kind })

        // Only OIL carries engine hours
        assertNotNull(items[0].doneHours)
        assertEquals(10.0, items[0].doneHours!!, 1e-6)
        assertNull(items[1].doneHours)
        assertNull(items[2].doneHours)
        assertNull(items[3].doneHours)

        assertEquals(40_000.0, items[1].doneKm, 1e-6)
        assertEquals(20_000.0, items[2].doneKm, 1e-6)
        assertEquals(30_000.0, items[3].doneKm, 1e-6)
    }

    @Test
    fun serviceSchedule_exactQuarterIntervalWarningCapAndIntervalMinMaxBounds() {
        // For GRM (warningRemainingKm = 3000) with short custom interval 4000 km:
        // warnThreshold = min(3000, 4000 * 0.25) = 1000 km!
        var cfg = MaintenanceConfig(odometerBaseKm = 10_000.0, grmStartOdoKm = 10_000.0)
        cfg = ServiceSchedule.withItemIntervalKm(cfg, MaintenanceItemKind.GRM, 4_000)
        assertEquals(4_000, cfg.grmIntervalKm)

        val grmAt2999 = ServiceSchedule.computeItems(cfg, gpsAccumulatedKm = 2_999.0, totalEngineSeconds = 0L)[1]
        val grmAt3000 = ServiceSchedule.computeItems(cfg, gpsAccumulatedKm = 3_000.0, totalEngineSeconds = 0L)[1]
        val grmAt4000 = ServiceSchedule.computeItems(cfg, gpsAccumulatedKm = 4_000.0, totalEngineSeconds = 0L)[1]
        assertEquals(ServiceAlertLevel.OK, grmAt2999.alertLevel)
        assertEquals(ServiceAlertLevel.WARNING, grmAt3000.alertLevel)
        assertEquals(ServiceAlertLevel.OVERDUE, grmAt4000.alertLevel)

        // Interval clamping across all 4 kinds
        for (kind in MaintenanceItemKind.entries) {
            val low = ServiceSchedule.withItemIntervalKm(cfg, kind, 10)
            val high = ServiceSchedule.withItemIntervalKm(cfg, kind, 999_999)
            val lowItem = ServiceSchedule.computeItems(low, 0.0, 0L).first { it.kind == kind }
            val highItem = ServiceSchedule.computeItems(high, 0.0, 0L).first { it.kind == kind }
            assertEquals(kind.minIntervalKm, lowItem.intervalKm)
            assertEquals(kind.maxIntervalKm, highItem.intervalKm)
        }
    }

    @Test
    fun serviceSchedule_nanNegativeAndOutOfRangeInputsAcrossAllMutators() {
        val cfg = MaintenanceConfig(odometerBaseKm = 50_000.0, grmStartOdoKm = 20_000.0)
        // NaN alreadyDrivenKm is ignored cleanly
        for (kind in MaintenanceItemKind.entries) {
            assertEquals(cfg, ServiceSchedule.withItemDoneKm(cfg, kind, 0.0, Double.NaN))
            val neg = ServiceSchedule.withItemDoneKm(cfg, kind, 0.0, -500.0)
            val item = ServiceSchedule.computeItems(neg, 0.0, 0L).first { it.kind == kind }
            assertEquals(0.0, item.doneKm, 1e-6)
        }
        // NaN gpsAccumulatedKm in computeItems & markItemDone
        val marked = ServiceSchedule.markItemDone(cfg, MaintenanceItemKind.GRM, Double.NaN, -1L)
        assertEquals(50_000.0, marked.grmStartOdoKm, 1e-6)
        val computed = ServiceSchedule.computeItems(marked, Double.NEGATIVE_INFINITY, -10L)
        assertEquals(0.0, computed[1].doneKm, 1e-6)
    }

    @Test
    fun serviceSchedule_multiItemLifecycleMarksEachIndependentlyWithoutCrossContamination() {
        var cfg = MaintenanceConfig(
            odometerBaseKm = 150_000.0,
            serviceStartOdoKm = 144_000.0,
            grmStartOdoKm = 95_000.0,
            plugsStartOdoKm = 122_000.0,
            brakeFluidStartOdoKm = 112_000.0
        )

        // Mark ONLY GRM done -> Oil, Plugs, BrakeFluid untouched
        cfg = ServiceSchedule.markItemDone(cfg, MaintenanceItemKind.GRM, gpsAccumulatedKm = 0.0, totalEngineSeconds = 0L)
        var map = ServiceSchedule.computeItems(cfg, 0.0, 0L).associateBy { it.kind }
        assertEquals(0.0, map[MaintenanceItemKind.GRM]!!.doneKm, 1e-6)
        assertEquals(6_000.0, map[MaintenanceItemKind.OIL]!!.doneKm, 1e-6)
        assertEquals(28_000.0, map[MaintenanceItemKind.PLUGS_FILTERS]!!.doneKm, 1e-6)
        assertEquals(38_000.0, map[MaintenanceItemKind.BRAKE_FLUID]!!.doneKm, 1e-6)

        // Mark ONLY PLUGS_FILTERS done -> others untouched
        cfg = ServiceSchedule.markItemDone(cfg, MaintenanceItemKind.PLUGS_FILTERS, 0.0, 0L)
        map = ServiceSchedule.computeItems(cfg, 0.0, 0L).associateBy { it.kind }
        assertEquals(0.0, map[MaintenanceItemKind.PLUGS_FILTERS]!!.doneKm, 1e-6)
        assertEquals(38_000.0, map[MaintenanceItemKind.BRAKE_FLUID]!!.doneKm, 1e-6)

        // Mark ONLY BRAKE_FLUID done -> Oil still 6_000
        cfg = ServiceSchedule.markItemDone(cfg, MaintenanceItemKind.BRAKE_FLUID, 0.0, 0L)
        map = ServiceSchedule.computeItems(cfg, 0.0, 0L).associateBy { it.kind }
        assertEquals(0.0, map[MaintenanceItemKind.BRAKE_FLUID]!!.doneKm, 1e-6)
        assertEquals(6_000.0, map[MaintenanceItemKind.OIL]!!.doneKm, 1e-6)
    }

    @Test
    fun serviceSchedule_repeatedMarkItemDoneIdempotencyAndWithItemDoneLowOdoLift() {
        val base = MaintenanceConfig(odometerBaseKm = 1_000.0, serviceStartOdoKm = 500.0, grmStartOdoKm = 1_000.0)
        // Setting GRM done = 25_000 km on a 1_000 km base lifts odo to 25_000 while keeping OIL done = 500 km!
        val lifted = ServiceSchedule.withItemDoneKm(base, MaintenanceItemKind.GRM, 0.0, 25_000.0)
        val map = ServiceSchedule.computeItems(lifted, 0.0, 0L).associateBy { it.kind }
        assertEquals(25_000.0, map[MaintenanceItemKind.GRM]!!.doneKm, 1e-6)
        assertEquals(500.0, map[MaintenanceItemKind.OIL]!!.doneKm, 1e-6)

        // Repeated markItemDone is strictly idempotent
        for (kind in MaintenanceItemKind.entries) {
            val once = ServiceSchedule.markItemDone(lifted, kind, 200.0, 12_000L)
            val twice = ServiceSchedule.markItemDone(once, kind, 200.0, 12_000L)
            assertEquals(once, twice)
        }
    }

    // -------------------------------------------------------------------------
    // Group 5: ServiceSchedule OSAGO (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun osago_nominalOkWarningOverdueAndRussianDateFormatting() {
        val today = LocalDate.of(2026, 11, 28).toEpochDay()
        val okDay = LocalDate.of(2027, 5, 1).toEpochDay()
        val warnDay = today + 15L
        val overdueDay = today - 5L

        val ok = ServiceSchedule.evaluateOsago(okDay, today)
        assertNotNull(ok)
        assertEquals(ServiceAlertLevel.OK, ok!!.alertLevel)
        assertEquals(okDay - today, ok.daysRemaining)

        val warn = ServiceSchedule.evaluateOsago(warnDay, today)
        assertEquals(ServiceAlertLevel.WARNING, warn!!.alertLevel)
        assertEquals(15L, warn.daysRemaining)

        val overdue = ServiceSchedule.evaluateOsago(overdueDay, today)
        assertEquals(ServiceAlertLevel.OVERDUE, overdue!!.alertLevel)
        assertEquals(-5L, overdue.daysRemaining)

        assertEquals("01.05.2027", ServiceSchedule.formatEpochDayRu(okDay))
    }

    @Test
    fun osago_exact30DayZeroDayLeapYears2024_2028AndMinMaxEpochDayBoundaries() {
        val today = LocalDate.of(2026, 6, 1).toEpochDay()
        assertEquals(ServiceAlertLevel.OK, ServiceSchedule.evaluateOsago(today + 31L, today)!!.alertLevel)
        assertEquals(ServiceAlertLevel.WARNING, ServiceSchedule.evaluateOsago(today + 30L, today)!!.alertLevel)
        assertEquals(ServiceAlertLevel.WARNING, ServiceSchedule.evaluateOsago(today + 1L, today)!!.alertLevel)
        assertEquals(ServiceAlertLevel.OVERDUE, ServiceSchedule.evaluateOsago(today, today)!!.alertLevel)

        // Leap years 2024 & 2028 valid; non-leap 2025 & century 2100 rejected
        val feb29_2024 = ServiceSchedule.parseDateDigitsToEpochDay("29022024")
        val feb29_2028 = ServiceSchedule.parseDateDigitsToEpochDay("29022028")
        assertEquals(LocalDate.of(2024, 2, 29).toEpochDay(), feb29_2024)
        assertEquals(LocalDate.of(2028, 2, 29).toEpochDay(), feb29_2028)
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("29022025"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("29022100"))

        // Exact MIN (2020-01-01) and MAX (2099-12-31) boundaries
        assertEquals(MaintenanceConfig.MIN_OSAGO_EPOCH_DAY, ServiceSchedule.parseDateDigitsToEpochDay("01012020"))
        assertEquals(MaintenanceConfig.MAX_OSAGO_EPOCH_DAY, ServiceSchedule.parseDateDigitsToEpochDay("31122099"))
        assertEquals("01.01.2020", ServiceSchedule.formatEpochDayRu(MaintenanceConfig.MIN_OSAGO_EPOCH_DAY))
        assertEquals("31.12.2099", ServiceSchedule.formatEpochDayRu(MaintenanceConfig.MAX_OSAGO_EPOCH_DAY))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("31122019"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("01012100"))
    }

    @Test
    fun osago_invalidCalendarDatesNonLeapFeb29ShortNonDigitAndOutOfRangeRejected() {
        val badInputs = listOf(
            "", "1234567", "123456789", "00000000", "32012026", "00012026",
            "15132026", "31042026", "31062026", "30022024", "29022026",
            "15.06.26", "ab062026", "1506202a", "15 62026"
        )
        for (raw in badInputs) {
            assertNull("Expected null for invalid input '$raw'", ServiceSchedule.parseDateDigitsToEpochDay(raw))
        }
        assertNull(ServiceSchedule.evaluateOsago(0L))
        assertNull(ServiceSchedule.evaluateOsago(MaintenanceConfig.MIN_OSAGO_EPOCH_DAY - 1L))
        assertNull(ServiceSchedule.evaluateOsago(MaintenanceConfig.MAX_OSAGO_EPOCH_DAY + 1L))
        assertEquals("", ServiceSchedule.formatEpochDayRu(0L))
        assertEquals("", ServiceSchedule.formatEpochDayRu(MaintenanceConfig.MIN_OSAGO_EPOCH_DAY - 1L))
        assertEquals("", ServiceSchedule.formatEpochDayRu(MaintenanceConfig.MAX_OSAGO_EPOCH_DAY + 1L))
    }

    @Test
    fun osago_keypadDateEntryCountdownSequenceAcrossOkWarningOverdue() {
        val expiry = ServiceSchedule.parseDateDigitsToEpochDay("15032027")
        assertNotNull(expiry)
        val checkpoints = listOf(-45L, -31L, -30L, -1L, 0L, 1L, 10L)
        val alerts = checkpoints.map { offset ->
            ServiceSchedule.evaluateOsago(expiry!!, todayEpochDay = expiry + offset)!!.alertLevel
        }
        assertEquals(
            listOf(
                ServiceAlertLevel.OK,
                ServiceAlertLevel.OK,
                ServiceAlertLevel.WARNING,
                ServiceAlertLevel.WARNING,
                ServiceAlertLevel.OVERDUE,
                ServiceAlertLevel.OVERDUE,
                ServiceAlertLevel.OVERDUE
            ),
            alerts
        )
    }

    @Test
    fun osago_formatAndParseLosslessRoundTripAcrossFullValidRange() {
        val sampleDays = longArrayOf(
            MaintenanceConfig.MIN_OSAGO_EPOCH_DAY,
            LocalDate.of(2024, 2, 29).toEpochDay(),
            LocalDate.of(2026, 11, 28).toEpochDay(),
            LocalDate.of(2035, 7, 4).toEpochDay(),
            LocalDate.of(2064, 12, 31).toEpochDay(),
            MaintenanceConfig.MAX_OSAGO_EPOCH_DAY
        )
        for (epochDay in sampleDays) {
            val formatted = ServiceSchedule.formatEpochDayRu(epochDay)
            val digits = formatted.replace(".", "")
            assertEquals("Round-trip failed for $formatted", epochDay, ServiceSchedule.parseDateDigitsToEpochDay(digits))
        }
    }

    @Test
    fun osago_64BitOverflowProtectionAcrossLongMinAndMaxBoundaries() {
        val expiries = longArrayOf(
            MaintenanceConfig.MIN_OSAGO_EPOCH_DAY,
            LocalDate.of(2027, 6, 15).toEpochDay(),
            MaintenanceConfig.MAX_OSAGO_EPOCH_DAY
        )
        for (expiry in expiries) {
            val minStatus = requireNotNull(ServiceSchedule.evaluateOsago(expiry, todayEpochDay = Long.MIN_VALUE))
            assertEquals(Long.MAX_VALUE, minStatus.daysRemaining)
            assertEquals(ServiceAlertLevel.OK, minStatus.alertLevel)

            val minPlusOne = requireNotNull(ServiceSchedule.evaluateOsago(expiry, todayEpochDay = Long.MIN_VALUE + 1L))
            assertEquals(Long.MAX_VALUE, minPlusOne.daysRemaining)
            assertEquals(ServiceAlertLevel.OK, minPlusOne.alertLevel)

            // Exact overflow threshold: today = expiry - Long.MAX_VALUE - 1 -> saturates to Long.MAX_VALUE
            val justOverflow = requireNotNull(
                ServiceSchedule.evaluateOsago(expiry, todayEpochDay = expiry - Long.MAX_VALUE - 1L)
            )
            assertEquals(Long.MAX_VALUE, justOverflow.daysRemaining)
            assertEquals(ServiceAlertLevel.OK, justOverflow.alertLevel)

            // Exact non-overflow boundary: today = expiry - Long.MAX_VALUE -> exact Long.MAX_VALUE
            val exactMax = requireNotNull(
                ServiceSchedule.evaluateOsago(expiry, todayEpochDay = expiry - Long.MAX_VALUE)
            )
            assertEquals(Long.MAX_VALUE, exactMax.daysRemaining)
            assertEquals(ServiceAlertLevel.OK, exactMax.alertLevel)

            // One day past exact non-overflow boundary -> Long.MAX_VALUE - 1
            val belowMax = requireNotNull(
                ServiceSchedule.evaluateOsago(expiry, todayEpochDay = expiry - Long.MAX_VALUE + 1L)
            )
            assertEquals(Long.MAX_VALUE - 1L, belowMax.daysRemaining)
            assertEquals(ServiceAlertLevel.OK, belowMax.alertLevel)

            // Far-future today = Long.MAX_VALUE -> negative remaining days, OVERDUE, zero overflow
            val farFuture = requireNotNull(ServiceSchedule.evaluateOsago(expiry, todayEpochDay = Long.MAX_VALUE))
            assertEquals(expiry - Long.MAX_VALUE, farFuture.daysRemaining)
            assertTrue(farFuture.daysRemaining < 0L)
            assertEquals(ServiceAlertLevel.OVERDUE, farFuture.alertLevel)
        }
    }

    @Test
    fun withDisplayedOdometerKm_300StepSeededFuzzerProbingBasePlusGpsOverflowAndTargetBelowGps() {
        // Explicit regression: base + gps > MAX_ODOMETER_KM must reach exact lower target with zero phantom wear
        val overflowCfg = MaintenanceConfig(
            odometerBaseKm = 1_900_000.0,
            serviceStartOdoKm = 1_995_000.0,
            grmStartOdoKm = 1_950_000.0,
            plugsStartOdoKm = 1_980_000.0,
            brakeFluidStartOdoKm = 1_970_000.0
        )
        val overflowGps = 200_000.0
        val beforeOverflow = ServiceSchedule.computeItems(overflowCfg, overflowGps, 36_000L)
        val recalibrated = MaintenanceTracker.withDisplayedOdometerKm(overflowCfg, overflowGps, 1_950_000.0)
        val afterOverflowStatus = MaintenanceTracker.computeStatus(recalibrated, overflowGps, 36_000L)
        val afterOverflowItems = ServiceSchedule.computeItems(recalibrated, overflowGps, 36_000L)
        assertEquals(1_950_000.0, afterOverflowStatus.totalOdometerKm, 1e-6)
        for (i in 0 until 4) {
            assertEquals(
                "Overflow recalibration distorted ${beforeOverflow[i].kind} doneKm",
                beforeOverflow[i].doneKm,
                afterOverflowItems[i].doneKm,
                1e-6
            )
        }

        // 300-step seeded fuzzer probing both base+gps > MAX_ODOMETER_KM and target < gps
        val rng = Random(20261129)
        var overflowBasePlusGpsCases = 0
        var targetBelowGpsCases = 0

        repeat(300) { step ->
            val probeOverflow = step % 2 == 0
            val baseKm = if (probeOverflow) {
                rng.nextDouble(1_300_000.0, MaintenanceConfig.MAX_ODOMETER_KM)
            } else {
                rng.nextDouble(0.0, 400_000.0)
            }
            val gpsKm = if (probeOverflow) {
                val minGpsForOverflow = (MaintenanceConfig.MAX_ODOMETER_KM - baseKm + 1_000.0).coerceAtMost(900_000.0)
                rng.nextDouble(minGpsForOverflow, 1_000_000.0)
            } else {
                rng.nextDouble(5_000.0, 300_000.0)
            }
            val currentTotal = (baseKm + gpsKm).coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
            val maxDone = minOf(50_000.0, currentTotal)

            val cfg = MaintenanceConfig(
                odometerBaseKm = baseKm,
                serviceStartOdoKm = currentTotal - rng.nextDouble(0.0, maxDone),
                serviceStartEngineSec = 10_000L,
                grmStartOdoKm = currentTotal - rng.nextDouble(0.0, maxDone),
                plugsStartOdoKm = currentTotal - rng.nextDouble(0.0, maxDone),
                brakeFluidStartOdoKm = currentTotal - rng.nextDouble(0.0, maxDone)
            )
            val engineSec = 50_000L

            val desiredTarget = when (step % 3) {
                0 -> rng.nextDouble(0.0, gpsKm) // target < gps (clamps base to 0)
                1 -> rng.nextDouble(gpsKm, MaintenanceConfig.MAX_ODOMETER_KM) // exact reachable target
                else -> rng.nextDouble(MaintenanceConfig.MAX_ODOMETER_KM, MaintenanceConfig.MAX_ODOMETER_KM + 500_000.0)
            }

            if (baseKm + gpsKm > MaintenanceConfig.MAX_ODOMETER_KM) overflowBasePlusGpsCases++
            if (desiredTarget < gpsKm) targetBelowGpsCases++

            val beforeItems = ServiceSchedule.computeItems(cfg, gpsKm, engineSec)
            val updated = MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsKm, desiredTarget)
            val afterStatus = MaintenanceTracker.computeStatus(updated, gpsKm, engineSec)
            val afterItems = ServiceSchedule.computeItems(updated, gpsKm, engineSec)

            val clampedTarget = desiredTarget.coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
            val expectedTotal = maxOf(clampedTarget, gpsKm).coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
            assertEquals("step=$step totalOdometerKm mismatch", expectedTotal, afterStatus.totalOdometerKm, 1e-6)

            for (i in 0 until 4) {
                val expectedDone = minOf(beforeItems[i].doneKm, expectedTotal)
                assertEquals(
                    "step=$step ${beforeItems[i].kind} doneKm mismatch",
                    expectedDone,
                    afterItems[i].doneKm,
                    1e-6
                )
                assertTrue(
                    "step=$step ${beforeItems[i].kind} phantom wear detected",
                    afterItems[i].doneKm <= beforeItems[i].doneKm + 1e-6
                )
            }
        }

        assertTrue("Expected >= 140 overflow cases, got $overflowBasePlusGpsCases", overflowBasePlusGpsCases >= 140)
        assertTrue("Expected >= 90 target<gps cases, got $targetBelowGpsCases", targetBelowGpsCases >= 90)
    }
}
