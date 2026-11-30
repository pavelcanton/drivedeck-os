package tools.hulauncher.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.SpeedAdaptiveZoom
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TripComputer
import kotlin.math.cos

class TripAndZoomInteractionsTest {

    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
        private const val METERS_PER_DEG_LAT = 111_194.9266
    }

    private fun shiftNorth(lat: Double, meters: Double): Double = lat + meters / METERS_PER_DEG_LAT

    private fun shiftEast(lat: Double, lon: Double, meters: Double): Double =
        lon + meters / (METERS_PER_DEG_LAT * cos(Math.toRadians(lat)))

    // -------------------------------------------------------------------------
    // Group 1: TripComputer.onLocationFix (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun tripComputer_onLocationFix_nominalUrbanDriveAccumulatesDistanceMovingTimeMaxAndAvg() {
        val trip = TripComputer()
        var lat = KEM_LAT
        var tMs = 10_000L

        trip.onLocationFix(lat, KEM_LON, speedKmh = 36.0, accuracyMeters = 6f, nowMs = tMs)
        assertTrue(trip.hasStarted)

        // Drive north 10 seconds at 36 km/h (10 m/s = 100 m), then 10 seconds at 72 km/h (20 m/s = 200 m)
        repeat(10) {
            lat = shiftNorth(lat, 10.0)
            tMs += 1_000L
            trip.onLocationFix(lat, KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = tMs)
        }
        repeat(10) {
            lat = shiftNorth(lat, 20.0)
            tMs += 1_000L
            trip.onLocationFix(lat, KEM_LON, speedKmh = 72.0, accuracyMeters = 5f, nowMs = tMs)
        }

        val snap = trip.snapshot(tMs)
        assertEquals(0.300, snap.distanceKm, 0.005)
        assertEquals(20_000L, snap.elapsedMs)
        assertEquals(20_000L, snap.movingMs)
        assertEquals(72.0, snap.maxSpeedKmh, 1e-6)
        assertEquals(54.0, snap.avgSpeedKmh, 1.0)
    }

    @Test
    fun tripComputer_onLocationFix_exactAccuracyStepMovingAnd15sGapThresholds() {
        val trip = TripComputer(minStepMeters = 2.0, maxAccuracyMeters = 50f, movingThresholdKmh = 3.0)
        var lat = KEM_LAT
        var tMs = 1_000L

        // Accuracy 50.1m rejected before anchor; 50.0m accepted as anchor
        trip.onLocationFix(lat, KEM_LON, speedKmh = 20.0, accuracyMeters = 50.1f, nowMs = tMs)
        tMs += 1_000L
        trip.onLocationFix(lat, KEM_LON, speedKmh = 20.0, accuracyMeters = 50.0f, nowMs = tMs)

        // Step 1.5m (< 2.0m) while moving advances movingMs but not distance anchor
        val lat15 = shiftNorth(lat, 1.5)
        tMs += 1_000L
        val afterSmall = trip.onLocationFix(lat15, KEM_LON, speedKmh = 3.0, accuracyMeters = 5f, nowMs = tMs)
        assertEquals(0.0, afterSmall.distanceKm, 1e-9)
        assertEquals(1_000L, afterSmall.movingMs)

        // Additional 1.0m reaches cumulative 2.5m >= 2.0m from anchor
        lat = shiftNorth(lat, 2.5)
        tMs += 1_000L
        val afterStep = trip.onLocationFix(lat, KEM_LON, speedKmh = 2.99, accuracyMeters = 5f, nowMs = tMs)
        // At speed 2.99 < 3.0, movingMs does not increment and requiredStepMeters = max(2, 5) = 5m -> still 0 km
        assertEquals(1_000L, afterStep.movingMs)
        assertEquals(0.0, afterStep.distanceKm, 1e-9)

        // Exact 15_000 ms gap counts toward movingMs; 15_001 ms gap does NOT count
        lat = shiftNorth(lat, 100.0)
        tMs += 15_000L
        val after15s = trip.onLocationFix(lat, KEM_LON, speedKmh = 24.0, accuracyMeters = 4f, nowMs = tMs)
        assertEquals(16_000L, after15s.movingMs)
        assertTrue(after15s.distanceKm > 0.095)

        lat = shiftNorth(lat, 100.0)
        tMs += 15_001L
        val afterGap = trip.onLocationFix(lat, KEM_LON, speedKmh = 24.0, accuracyMeters = 4f, nowMs = tMs)
        assertEquals(16_000L, afterGap.movingMs)
    }

    @Test
    fun tripComputer_onLocationFix_nonFiniteCoordsNegativeAccuracyOutOfBoundsAndClockRollback() {
        val trip = TripComputer()
        trip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 5_000L)

        // Hostile coords & accuracy must not throw or poison anchor
        trip.onLocationFix(Double.NaN, KEM_LON, speedKmh = 80.0, accuracyMeters = 5f, nowMs = 6_000L)
        trip.onLocationFix(95.0, KEM_LON, speedKmh = 80.0, accuracyMeters = 5f, nowMs = 6_500L)
        trip.onLocationFix(KEM_LAT, 185.0, speedKmh = 80.0, accuracyMeters = 5f, nowMs = 7_000L)
        trip.onLocationFix(shiftNorth(KEM_LAT, 50.0), KEM_LON, speedKmh = 80.0, accuracyMeters = -1f, nowMs = 7_500L)
        trip.onLocationFix(shiftNorth(KEM_LAT, 50.0), KEM_LON, speedKmh = 80.0, accuracyMeters = Float.NaN, nowMs = 8_000L)
        // Clock rollback <= lastFixMs ignored
        trip.onLocationFix(shiftNorth(KEM_LAT, 50.0), KEM_LON, speedKmh = 80.0, accuracyMeters = 5f, nowMs = 4_000L)

        val snap = trip.snapshot(8_000L)
        assertEquals(0.0, snap.distanceKm, 1e-9)
        assertEquals(0L, snap.movingMs)
        assertEquals(40.0, snap.maxSpeedKmh, 1e-9)

        // Non-finite / negative / excessive speed clamped to [0, 320]
        val latNext = shiftNorth(KEM_LAT, 20.0)
        trip.onLocationFix(latNext, KEM_LON, speedKmh = Double.NaN, accuracyMeters = 5f, nowMs = 9_000L)
        assertEquals(40.0, trip.snapshot(9_000L).maxSpeedKmh, 1e-9)
        trip.onLocationFix(shiftNorth(latNext, 20.0), KEM_LON, speedKmh = 999.0, accuracyMeters = 5f, nowMs = 10_000L)
        assertEquals(320.0, trip.snapshot(10_000L).maxSpeedKmh, 1e-9)
    }

    @Test
    fun tripComputer_onLocationFix_singleTeleportRejectedAndThreeFixTunnelRecoveryReanchors() {
        val trip = TripComputer(outlierRecoveryFixes = 3)
        var tMs = 1_000L
        trip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 60.0, accuracyMeters = 5f, nowMs = tMs)

        // Single 10 km GPS glitch spike in 1 second -> rejected completely
        val glitchLat = shiftNorth(KEM_LAT, 10_000.0)
        tMs += 1_000L
        val afterSpike = trip.onLocationFix(glitchLat, KEM_LON, speedKmh = 60.0, accuracyMeters = 5f, nowMs = tMs)
        assertEquals(0.0, afterSpike.distanceKm, 1e-9)

        // Normal next fix resumes cleanly from original anchor
        val normalLat = shiftNorth(KEM_LAT, 30.0)
        tMs += 1_000L
        val afterNormal = trip.onLocationFix(normalLat, KEM_LON, speedKmh = 60.0, accuracyMeters = 5f, nowMs = tMs)
        assertEquals(0.030, afterNormal.distanceKm, 0.002)

        // Tunnel exit 5 km away: 3 mutually consistent fixes re-anchor WITHOUT adding the 5 km teleport jump
        var tunnelLat = shiftNorth(normalLat, 5_000.0)
        repeat(3) {
            tunnelLat = shiftNorth(tunnelLat, 15.0)
            tMs += 1_000L
            trip.onLocationFix(tunnelLat, KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = tMs)
        }
        val afterReanchor = trip.snapshot(tMs)
        assertEquals("Re-anchoring must not add 5 km jump", 0.030, afterReanchor.distanceKm, 0.003)

        // 4th fix after re-anchor resumes normal distance accumulation from tunnel exit
        val afterTunnelLat = shiftNorth(tunnelLat, 50.0)
        tMs += 1_000L
        val resumed = trip.onLocationFix(afterTunnelLat, KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = tMs)
        assertEquals(0.080, resumed.distanceKm, 0.004)
    }

    @Test
    fun tripComputer_onLocationFix_duplicateTimestampsAndParkedWinterWanderZeroDrift() {
        val trip = TripComputer()
        var tMs = 10_000L
        trip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 0.0, accuracyMeters = 20f, nowMs = tMs)

        // Duplicate timestamps ignored idempotently
        repeat(5) {
            val snap = trip.onLocationFix(shiftNorth(KEM_LAT, 100.0), KEM_LON, speedKmh = 50.0, accuracyMeters = 5f, nowMs = tMs)
            assertEquals(0.0, snap.distanceKm, 1e-9)
        }

        // Parked winter-warmup GPS wander (5..12 m around parked car at 20 m accuracy, speed < 3 km/h)
        val wanderOffsets = listOf(6.0 to 4.0, -7.0 to 5.0, 8.0 to -6.0, -5.0 to -5.0, 9.0 to 2.0)
        for ((dn, de) in wanderOffsets) {
            tMs += 2_000L
            val wLat = shiftNorth(KEM_LAT, dn)
            val wLon = shiftEast(KEM_LAT, KEM_LON, de)
            val step = TileCoordMath.haversineMeters(KEM_LAT, KEM_LON, wLat, wLon)
            assertTrue(step < 20.0)
            val snap = trip.onLocationFix(wLat, wLon, speedKmh = 0.8, accuracyMeters = 20f, nowMs = tMs)
            assertEquals("Parked GPS wander must not inflate Trip A", 0.0, snap.distanceKm, 1e-9)
            assertEquals(0L, snap.movingMs)
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: TripComputer.reset / snapshot (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun tripComputer_snapshot_midTripVsStoppedComputesDistinctElapsedAndMovingAvg() {
        val trip = TripComputer()
        var lat = KEM_LAT
        var tMs = 1_000L
        trip.onLocationFix(lat, KEM_LON, speedKmh = 72.0, accuracyMeters = 4f, nowMs = tMs)

        // Drive 10 seconds at 72 km/h (200 m)
        repeat(10) {
            lat = shiftNorth(lat, 20.0)
            tMs += 1_000L
            trip.onLocationFix(lat, KEM_LON, speedKmh = 72.0, accuracyMeters = 4f, nowMs = tMs)
        }
        val movingSnap = trip.snapshot(tMs)
        assertEquals(10_000L, movingSnap.elapsedMs)
        assertEquals(10_000L, movingSnap.movingMs)
        assertEquals(72.0, movingSnap.avgSpeedKmh, 1.0)

        // Sit stopped at red light for 60 seconds: elapsed grows, movingMs & moving-based avg remain stable
        tMs += 60_000L
        val stoppedSnap = trip.snapshot(tMs)
        assertEquals(70_000L, stoppedSnap.elapsedMs)
        assertEquals(10_000L, stoppedSnap.movingMs)
        assertEquals(movingSnap.avgSpeedKmh, stoppedSnap.avgSpeedKmh, 1e-9)
    }

    @Test
    fun tripComputer_snapshot_exactFiveSecondAvgThresholdAnd320KmhCap() {
        val trip = TripComputer()
        var lat = KEM_LAT
        var tMs = 1_000L
        trip.onLocationFix(lat, KEM_LON, speedKmh = 60.0, accuracyMeters = 4f, nowMs = tMs)

        // 4_999 ms moving -> avgSpeedKmh is still 0.0 (below 5_000 ms floor)
        lat = shiftNorth(lat, 80.0)
        tMs += 4_999L
        val before5s = trip.onLocationFix(lat, KEM_LON, speedKmh = 60.0, accuracyMeters = 4f, nowMs = tMs)
        assertEquals(4_999L, before5s.movingMs)
        assertEquals(0.0, before5s.avgSpeedKmh, 1e-9)

        // +1 ms reaches exact 5_000 ms (0.05 m step keeps implied speed <= 120 m/s) -> avgSpeedKmh activates
        lat = shiftNorth(lat, 0.05)
        tMs += 1L
        val at5s = trip.onLocationFix(lat, KEM_LON, speedKmh = 60.0, accuracyMeters = 4f, nowMs = tMs)
        assertEquals(5_000L, at5s.movingMs)
        assertTrue(at5s.avgSpeedKmh > 50.0)

        // Implied extreme speed (115 m/s = 414 km/h, within maxPlausibleSpeedMs=120) caps avgSpeedKmh at 320.0
        val fastTrip = TripComputer()
        var fLat = KEM_LAT
        var fMs = 1_000L
        fastTrip.onLocationFix(fLat, KEM_LON, speedKmh = 320.0, accuracyMeters = 4f, nowMs = fMs)
        repeat(6) {
            fLat = shiftNorth(fLat, 115.0)
            fMs += 1_000L
            fastTrip.onLocationFix(fLat, KEM_LON, speedKmh = 320.0, accuracyMeters = 4f, nowMs = fMs)
        }
        assertEquals(320.0, fastTrip.snapshot(fMs).avgSpeedKmh, 1e-9)
    }

    @Test
    fun tripComputer_snapshot_clockRollbackBeforeStartClampsElapsedToZero() {
        val trip = TripComputer()
        assertFalse(trip.hasStarted)
        assertEquals(0L, trip.snapshot(5_000L).elapsedMs)

        trip.reset(nowMs = 10_000L)
        assertTrue(trip.hasStarted)
        assertEquals(0L, trip.snapshot(9_999L).elapsedMs)
        assertEquals(0L, trip.snapshot(0L).elapsedMs)
        assertEquals(0L, trip.snapshot(-500L).elapsedMs)
        assertEquals(0L, trip.snapshot(10_000L).elapsedMs)
        assertEquals(2_500L, trip.snapshot(12_500L).elapsedMs)
    }

    @Test
    fun tripComputer_reset_multiTripIsolationClearsPreviousDistanceAndOutlierState() {
        val trip = TripComputer()
        trip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 60.0, accuracyMeters = 4f, nowMs = 1_000L)
        trip.onLocationFix(shiftNorth(KEM_LAT, 100.0), KEM_LON, speedKmh = 95.0, accuracyMeters = 4f, nowMs = 7_000L)
        // Prime an in-progress outlier chain before reset
        trip.onLocationFix(shiftNorth(KEM_LAT, 5_000.0), KEM_LON, speedKmh = 95.0, accuracyMeters = 4f, nowMs = 8_000L)
        assertTrue(trip.snapshot(8_000L).distanceKm > 0.09)

        val cleared = trip.reset(nowMs = 20_000L)
        assertEquals(0.0, cleared.distanceKm, 0.0)
        assertEquals(0L, cleared.elapsedMs)
        assertEquals(0L, cleared.movingMs)
        assertEquals(0.0, cleared.maxSpeedKmh, 0.0)
        assertEquals(0.0, cleared.avgSpeedKmh, 0.0)

        // Second trip starts cleanly at a completely different city without outlier rejection!
        val nskLat = 55.008353
        val nskLon = 82.935733
        trip.onLocationFix(nskLat, nskLon, speedKmh = 45.0, accuracyMeters = 5f, nowMs = 21_000L)
        val afterSecondLeg = trip.onLocationFix(shiftNorth(nskLat, 50.0), nskLon, speedKmh = 45.0, accuracyMeters = 5f, nowMs = 25_000L)
        assertEquals(0.050, afterSecondLeg.distanceKm, 0.002)
        assertEquals(5_000L, afterSecondLeg.elapsedMs)
        assertEquals(45.0, afterSecondLeg.maxSpeedKmh, 1e-6)
    }

    @Test
    fun tripComputer_snapshot_isPureAndIdempotentAcrossRepeatedQueries() {
        val trip = TripComputer()
        trip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 50.0, accuracyMeters = 5f, nowMs = 1_000L)
        trip.onLocationFix(shiftNorth(KEM_LAT, 80.0), KEM_LON, speedKmh = 55.0, accuracyMeters = 5f, nowMs = 7_000L)

        val s1 = trip.snapshot(10_000L)
        val s2 = trip.snapshot(10_000L)
        val sLater = trip.snapshot(25_000L)
        val s3 = trip.snapshot(10_000L)
        assertEquals(s1, s2)
        assertEquals(s1, s3)
        assertEquals(s1.distanceKm, sLater.distanceKm, 0.0)
        assertEquals(s1.movingMs, sLater.movingMs)
        assertEquals(24_000L, sLater.elapsedMs)
    }

    // -------------------------------------------------------------------------
    // Group 3: SpeedAdaptiveZoom.targetZoomForSpeed / update (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun speedAdaptiveZoom_targetZoomCoversAllFourDrivingBandsAndUpdateTransitions() {
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(0.0))
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(20.0))
        assertEquals(16, SpeedAdaptiveZoom.targetZoomForSpeed(50.0))
        assertEquals(15, SpeedAdaptiveZoom.targetZoomForSpeed(80.0))
        assertEquals(14, SpeedAdaptiveZoom.targetZoomForSpeed(110.0))

        val zoom = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 3_500L)
        assertEquals(16, zoom.update(100.0, nowMs = 0L))
        assertEquals(14, zoom.update(100.0, nowMs = 3_500L))
        assertEquals(14, zoom.update(10.0, nowMs = 4_000L))
        assertEquals(17, zoom.update(10.0, nowMs = 7_500L))
    }

    @Test
    fun speedAdaptiveZoom_exactBandBoundaries30_70_90AndHysteresisDwell3499Vs3500Ms() {
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(29.999))
        assertEquals(16, SpeedAdaptiveZoom.targetZoomForSpeed(30.0))
        assertEquals(16, SpeedAdaptiveZoom.targetZoomForSpeed(69.999))
        assertEquals(15, SpeedAdaptiveZoom.targetZoomForSpeed(70.0))
        assertEquals(15, SpeedAdaptiveZoom.targetZoomForSpeed(89.999))
        assertEquals(14, SpeedAdaptiveZoom.targetZoomForSpeed(90.0))

        val zoom = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 3_500L)
        assertEquals(16, zoom.update(70.0, nowMs = 1_000L))
        assertEquals(16, zoom.update(70.0, nowMs = 4_499L)) // 3_499 ms < 3_500 ms
        assertEquals(15, zoom.update(70.0, nowMs = 4_500L)) // exact 3_500 ms transitions
    }

    @Test
    fun speedAdaptiveZoom_nonFiniteAndNegativeSpeedsHandledWithoutCorruptingZoom() {
        val zoom = SpeedAdaptiveZoom(initialZoom = 15, hysteresisMs = 1_000L)
        assertEquals(15, zoom.update(Double.NaN, nowMs = 0L))
        assertEquals(15, zoom.update(Double.POSITIVE_INFINITY, nowMs = 2_000L))
        assertEquals(15, zoom.update(Double.NEGATIVE_INFINITY, nowMs = 4_000L))

        // Negative speed clamps to 0.0 -> target 17 after hysteresis
        assertEquals(15, zoom.update(-25.0, nowMs = 5_000L))
        assertEquals(17, zoom.update(-25.0, nowMs = 6_000L))
        assertEquals(17, zoom.update(Double.NaN, nowMs = 10_000L))
    }

    @Test
    fun speedAdaptiveZoom_cityToHighwayToTrafficJamSequenceWithBouncingReset() {
        val zoom = SpeedAdaptiveZoom(initialZoom = 17, hysteresisMs = 3_500L)

        // Brief spike to 50 km/h for 2 s then back to 20 km/h must cancel candidate timer
        assertEquals(17, zoom.update(50.0, nowMs = 0L))
        assertEquals(17, zoom.update(50.0, nowMs = 2_000L))
        assertEquals(17, zoom.update(20.0, nowMs = 2_500L))
        // Re-entering 50 km/h restarts the full 3_500 ms dwell
        assertEquals(17, zoom.update(50.0, nowMs = 3_000L))
        assertEquals(17, zoom.update(50.0, nowMs = 6_499L))
        assertEquals(16, zoom.update(50.0, nowMs = 6_500L))

        // Accelerate to R-255 highway (95 km/h) -> z14
        assertEquals(16, zoom.update(95.0, nowMs = 10_000L))
        assertEquals(14, zoom.update(95.0, nowMs = 13_500L))

        // Hit Kemerovo traffic jam (12 km/h) -> z17
        assertEquals(14, zoom.update(12.0, nowMs = 20_000L))
        assertEquals(17, zoom.update(12.0, nowMs = 23_500L))
    }

    @Test
    fun speedAdaptiveZoom_repeatedSteadySpeedCallsAreIdempotent() {
        val zoom = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 3_500L)
        zoom.update(80.0, nowMs = 0L)
        zoom.update(80.0, nowMs = 3_500L)
        assertEquals(15, zoom.currentZoom)
        for (t in 4_000L..60_000L step 1_000L) {
            assertEquals(15, zoom.update(80.0, nowMs = t))
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: SpeedAdaptiveZoom.onManualZoom / isManualOverrideActive (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun speedAdaptiveZoom_onManualZoomLocksAutoZoomAndAppliesRequestedZoom() {
        val zoom = SpeedAdaptiveZoom(initialZoom = 16, manualCooldownMs = 20_000L, hysteresisMs = 3_500L)
        assertFalse(zoom.isManualOverrideActive(nowMs = 0L))

        assertEquals(13, zoom.onManualZoom(newZoom = 13, currentSpeedKmh = 50.0, nowMs = 1_000L))
        assertEquals(13, zoom.currentZoom)
        assertTrue(zoom.isManualOverrideActive(nowMs = 1_000L))
        assertTrue(zoom.isManualOverrideActive(nowMs = 15_000L))

        // Normal speed changes within emergencyDelta (< 30 km/h) keep manual zoom locked
        assertEquals(13, zoom.update(65.0, nowMs = 5_000L))
        assertEquals(13, zoom.update(65.0, nowMs = 15_000L))
    }

    @Test
    fun speedAdaptiveZoom_exactLockoutExpiryBoundaryUntilMinus1VsUntil() {
        val zoom = SpeedAdaptiveZoom(initialZoom = 16, manualCooldownMs = 20_000L, hysteresisMs = 3_500L)
        zoom.onManualZoom(newZoom = 12, currentSpeedKmh = 50.0, nowMs = 5_000L) // until 25_000L

        assertTrue(zoom.isManualOverrideActive(24_999L))
        assertFalse(zoom.isManualOverrideActive(25_000L))

        // At 24_999 still locked; at 25_000 starts candidate dwell -> transitions at 28_500
        assertEquals(12, zoom.update(50.0, nowMs = 24_999L))
        assertEquals(12, zoom.update(50.0, nowMs = 25_000L))
        assertEquals(12, zoom.update(50.0, nowMs = 28_499L))
        assertEquals(16, zoom.update(50.0, nowMs = 28_500L))
    }

    @Test
    fun speedAdaptiveZoom_outOfRangeManualZoomClampedAndNegativeOrNanAnchorSpeedSafe() {
        val zoom = SpeedAdaptiveZoom(initialZoom = 99, minZoom = 6, maxZoom = 18, manualCooldownMs = 10_000L)
        assertEquals(18, zoom.currentZoom)

        assertEquals(6, zoom.onManualZoom(newZoom = -10, currentSpeedKmh = Double.NaN, nowMs = 1_000L))
        assertEquals(18, zoom.onManualZoom(newZoom = 42, currentSpeedKmh = -30.0, nowMs = 2_000L))
        // Anchor speed was sanitized to 0.0 -> delta to 29.9 km/h stays locked, delta to 30.0 unlocks
        assertEquals(18, zoom.update(29.9, nowMs = 3_000L))
        assertTrue(zoom.isManualOverrideActive(3_000L))
        assertEquals(18, zoom.update(30.0, nowMs = 4_000L))
        assertFalse(zoom.isManualOverrideActive(4_000L))
    }

    @Test
    fun speedAdaptiveZoom_emergencyBrakingUnlockHonorsAllowEmergencyUnlockFlag() {
        val zoom = SpeedAdaptiveZoom(
            initialZoom = 14,
            hysteresisMs = 3_500L,
            manualCooldownMs = 20_000L,
            emergencyDeltaKmh = 30.0
        )
        zoom.onManualZoom(newZoom = 12, currentSpeedKmh = 95.0, nowMs = 1_000L)

        // Cell-tower / signal-loss fallback tick with speed=0 and allowEmergencyUnlock=false must NOT unlock
        assertEquals(12, zoom.update(speedKmh = 0.0, nowMs = 5_000L, allowEmergencyUnlock = false))
        assertTrue(zoom.isManualOverrideActive(5_000L))

        // Real GPS delta 29.9 km/h (95 -> 65.1) stays locked
        assertEquals(12, zoom.update(speedKmh = 65.1, nowMs = 6_000L, allowEmergencyUnlock = true))
        assertTrue(zoom.isManualOverrideActive(6_000L))

        // Real GPS emergency brake delta >= 30.0 km/h (95 -> 20) unlocks immediately and begins dwell to z17
        assertEquals(12, zoom.update(speedKmh = 20.0, nowMs = 7_000L, allowEmergencyUnlock = true))
        assertFalse(zoom.isManualOverrideActive(7_000L))
        assertEquals(17, zoom.update(speedKmh = 20.0, nowMs = 10_500L, allowEmergencyUnlock = true))
    }

    @Test
    fun speedAdaptiveZoom_repeatedManualZoomRefreshesLockoutAndClearsPendingCandidate() {
        val zoom = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 3_500L, manualCooldownMs = 20_000L)
        // Start a pending candidate to z14
        zoom.update(100.0, nowMs = 0L)
        zoom.update(100.0, nowMs = 3_000L)
        // Manual tap before hysteresis finishes clears candidate and locks until 23_000
        assertEquals(15, zoom.onManualZoom(15, currentSpeedKmh = 100.0, nowMs = 3_000L))
        assertTrue(zoom.isManualOverrideActive(22_999L))

        // Second manual tap at 18_000 extends lockout until 38_000
        assertEquals(16, zoom.onManualZoom(16, currentSpeedKmh = 100.0, nowMs = 18_000L))
        assertTrue(zoom.isManualOverrideActive(37_999L))
        assertFalse(zoom.isManualOverrideActive(38_000L))
    }

    @Test
    fun tripComputer_adversarialDelayedOutlierRecoveryOneZeroNegativeAndOverflowTimestamps() {
        // 1. Delayed out-of-order fix mid-outlier-chain (lastFixMs < nowMs <= outlierMs) must NOT reset count
        val delayedTrip = TripComputer(outlierRecoveryFixes = 3)
        delayedTrip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = 10_000L)
        val tunnelLat = shiftNorth(KEM_LAT, 5_000.0)
        delayedTrip.onLocationFix(tunnelLat, KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = 11_000L)
        delayedTrip.onLocationFix(shiftNorth(tunnelLat, 15.0), KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = 12_000L)
        // Delayed fix at 11_500L arrives mid-chain -> ignored, does not rewind outlierMs or reset consecutiveOutliers
        delayedTrip.onLocationFix(shiftNorth(tunnelLat, 7.0), KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = 11_500L)
        // 3rd consistent fix at 13_000L completes re-anchor with 0m added
        val reanchored = delayedTrip.onLocationFix(shiftNorth(tunnelLat, 30.0), KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = 13_000L)
        assertEquals(0.0, reanchored.distanceKm, 1e-9)
        // Next fix accumulates normally from the re-anchored tunnel position
        val postReanchor = delayedTrip.onLocationFix(shiftNorth(tunnelLat, 80.0), KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = 17_000L)
        assertEquals(0.050, postReanchor.distanceKm, 0.003)

        // 2. outlierRecoveryFixes = 1 re-anchors immediately on the first teleport fix
        val fastRecover = TripComputer(outlierRecoveryFixes = 1)
        fastRecover.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 1_000L)
        val jumpTarget = shiftNorth(KEM_LAT, 5_000.0)
        assertEquals(0.0, fastRecover.onLocationFix(jumpTarget, KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 2_000L).distanceKm, 1e-9)
        val afterJump = fastRecover.onLocationFix(shiftNorth(jumpTarget, 50.0), KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 6_000L)
        assertEquals(0.050, afterJump.distanceKm, 0.003)

        // 3. First fix at nowMs = 0L starts trip cleanly so movingMs never exceeds elapsedMs
        val zeroTrip = TripComputer()
        zeroTrip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 0L)
        assertTrue(zeroTrip.hasStarted)
        val afterOneSec = zeroTrip.onLocationFix(shiftNorth(KEM_LAT, 10.0), KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 1_000L)
        assertEquals(1_000L, afterOneSec.elapsedMs)
        assertEquals(1_000L, afterOneSec.movingMs)
        assertTrue(afterOneSec.movingMs <= afterOneSec.elapsedMs)

        // 4. Negative initial nowMs followed by positive fix & signed Long span overflow immunity
        val negTrip = TripComputer()
        negTrip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = -1_000L)
        assertTrue(negTrip.hasStarted)
        val posSnap = negTrip.onLocationFix(shiftNorth(KEM_LAT, 20.0), KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 1_000L)
        assertEquals(2_000L, posSnap.elapsedMs)
        assertEquals(2_000L, posSnap.movingMs)

        val spanOverflowTrip = TripComputer()
        spanOverflowTrip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = -1_000L)
        val hugeSnap = spanOverflowTrip.onLocationFix(
            shiftNorth(KEM_LAT, 100.0), KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = Long.MAX_VALUE - 1_000L
        )
        assertEquals(Long.MAX_VALUE, hugeSnap.elapsedMs)
        assertEquals(0L, hugeSnap.movingMs)
        assertTrue(hugeSnap.distanceKm.isFinite() && hugeSnap.distanceKm > 0.09)
        assertTrue(hugeSnap.avgSpeedKmh.isFinite() && hugeSnap.avgSpeedKmh >= 0.0)
    }

    @Test
    fun branchCoverage_zoomConstructorOverflowAndTripInvalidArgsAndOutlierBranches() {
        // SpeedAdaptiveZoom: non-finite/0 emergencyDelta, manualCooldown=0, NaN/neg speed, Long.MAX_VALUE rollback & dwell overflow
        val z0 = SpeedAdaptiveZoom(initialZoom = 16, manualCooldownMs = 0L, emergencyDeltaKmh = 0.0)
        assertEquals(15, z0.onManualZoom(15, currentSpeedKmh = Double.NaN, nowMs = 1_000L))
        assertFalse(z0.isManualOverrideActive(1_000L))
        val zNan = SpeedAdaptiveZoom(initialZoom = 16, manualCooldownMs = 20_000L, emergencyDeltaKmh = Double.NaN)
        zNan.onManualZoom(14, currentSpeedKmh = -5.0, nowMs = Long.MAX_VALUE - 5L)
        assertEquals(14, zNan.update(50.0, nowMs = Long.MAX_VALUE - 10L)) // rollback near Long.MAX_VALUE
        val zOvf = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 3_500L)
        zOvf.update(100.0, nowMs = Long.MIN_VALUE + 10L)
        assertEquals(14, zOvf.update(100.0, nowMs = 1_000L)) // signed Long elapsed overflow -> Long.MAX_VALUE

        // TripComputer: invalid constructor args, invalid coords/speeds, stationary active outlier, >15s moving gap
        val tc = TripComputer(minStepMeters = Double.NaN, maxPlausibleSpeedMs = 0.0, maxAccuracyMeters = -1f, movingThresholdKmh = -1.0)
        assertEquals(0.0, tc.onLocationFix(Double.NaN, 86.0, 20.0, 5f, 1_000L).distanceKm, 1e-9)
        assertEquals(0.0, tc.onLocationFix(55.3, Double.NaN, 20.0, 5f, 1_000L).distanceKm, 1e-9)
        assertEquals(0.0, tc.onLocationFix(95.0, 86.0, 20.0, 5f, 1_000L).distanceKm, 1e-9)
        assertEquals(0.0, tc.onLocationFix(55.3, 190.0, 20.0, 5f, 1_000L).distanceKm, 1e-9)
        tc.onLocationFix(KEM_LAT, KEM_LON, speedKmh = Double.NaN, accuracyMeters = 5f, nowMs = 1_000L)
        tc.onLocationFix(shiftNorth(KEM_LAT, 50.0), KEM_LON, speedKmh = -5.0, accuracyMeters = 5f, nowMs = 25_000L) // >15s gap, neg speed
        val bigGap = tc.onLocationFix(shiftNorth(KEM_LAT, 150.0), KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 50_000L)
        assertEquals("Gap > 15s must not add to movingMs", 0L, bigGap.movingMs)
        // Stationary fix while outlier active + inconsistent second outlier
        tc.onLocationFix(shiftNorth(KEM_LAT, 8_000.0), KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 51_000L)
        tc.onLocationFix(shiftNorth(KEM_LAT, 16_000.0), KEM_LON, speedKmh = 0.0, accuracyMeters = 5f, nowMs = 52_000L)
        assertTrue(tc.snapshot(52_000L).distanceKm < 0.3)
    }

    @Test
    fun branchCoverage_savedPlacesCatalogSanitizationDecodeFormatAndInvisibleMarks() {
        val base = (1..SavedPlacesCatalog.MAX_PLACES).map { i ->
            SavedPlace("id_$i", "Место $i", 55.3 + i * 0.01, 86.08, SavedPlaceIcon.HOME)
        }
        // Duplicate IDs collapsed; upsert invalid returns base; upsert at MAX_PLACES returns base; blank remove no-op
        assertEquals(1, SavedPlacesCatalog.sanitizeList(listOf(base[0], base[0])).size)
        assertEquals(base.size, SavedPlacesCatalog.upsert(base, SavedPlace("bad", "X", 0.0, 0.0)).size)
        assertEquals(base.size, SavedPlacesCatalog.upsert(base, SavedPlace("id_9", "Overflow", 55.5, 86.1)).size)
        assertEquals(base.size, SavedPlacesCatalog.remove(base, "   ").size)

        // decode edge cases: >2048 chars, >8 records, blank/short/bad-lat/bad-lon/invalid-mercator/unknown-icon
        assertTrue(SavedPlacesCatalog.decode("a".repeat(2_049)).isEmpty())
        val messy = ";;short|only;id1|BADICON|notlat|86.1|A;id2|HOME|55.3|notlon|B;id3|HOME|89.0|86.1|Pole;" +
            (1..10).joinToString(";") { i -> "k$i|WORK|${55.1 + i * 0.01}|86.1|L$i" }
        assertEquals(SavedPlacesCatalog.MAX_PLACES, SavedPlacesCatalog.decode(messy).size)

        // formatDistanceAndBearingRu: invalid coords, <10m, 1..10km, >=10km + isValidMercatorCoord matrix
        assertEquals("", SavedPlacesCatalog.formatDistanceAndBearingRu(55.35, 86.08, 0.0, 0.0))
        assertEquals("0 м", SavedPlacesCatalog.formatDistanceAndBearingRu(55.35, 86.08, 55.35, 86.08))
        assertTrue(SavedPlacesCatalog.formatDistanceAndBearingRu(55.35, 86.08, 55.38, 86.08).contains("км • С"))
        assertTrue(SavedPlacesCatalog.formatDistanceAndBearingRu(55.35, 86.08, 55.55, 86.08).contains("км • С"))
        assertFalse(SavedPlacesCatalog.isValidMercatorCoord(Double.NaN, 10.0))
        assertFalse(SavedPlacesCatalog.isValidMercatorCoord(10.0, Double.NaN))
        assertFalse(SavedPlacesCatalog.isValidMercatorCoord(86.0, 10.0))
        assertFalse(SavedPlacesCatalog.isValidMercatorCoord(10.0, 181.0))
        assertTrue(SavedPlacesCatalog.isValidMercatorCoord(0.0, 10.0))
        assertTrue(SavedPlacesCatalog.isValidMercatorCoord(10.0, 0.0))

        // sanitizeLabel: supplementary nonchar/format/PUA/emoji overflow, lone surrogates, separators, invisible fillers/marks + sanitizeId
        assertEquals(SavedPlaceIcon.WORK.labelRu, SavedPlacesCatalog.sanitizeLabel(null, SavedPlaceIcon.WORK))
        assertEquals("a".repeat(17), SavedPlacesCatalog.sanitizeLabel("a".repeat(17) + "\uD83D\uDE97"))
        assertEquals("\uD83D\uDE97A x B", SavedPlacesCatalog.sanitizeLabel("\uD83F\uDFFE\uDB40\uDC01\uDB80\uDC00\uD83D\uDE97A\u00A0\u2028\u2029\uE000\u034F\u00AD|;\uFDD0\uFFFF\uD83Dx\uDE97 B"))
        val invisibleOnly = "\u2800\u3164\uFFA0\u115F\u1160\u0301\u20DD\u0903"
        assertEquals(SavedPlaceIcon.PIN.labelRu, SavedPlacesCatalog.sanitizeLabel(invisibleOnly, SavedPlaceIcon.PIN))
        val longIdSan = SavedPlacesCatalog.sanitizeList(listOf(SavedPlace("AZ_az-09!" + "x".repeat(40), "Ok", 55.35, 86.08))).single()
        assertEquals(32, longIdSan.id.length)
        val emptyIdSan = SavedPlacesCatalog.sanitizeList(listOf(SavedPlace("!!!", "Ok", 55.35, 86.08))).single()
        assertTrue(emptyIdSan.id.startsWith("p_0_"))
    }

    @Test
    fun branchCoverage_tripAndZoomInfinityBoundsAndSavedPlacesUpsertReplace() {
        val zInf = SpeedAdaptiveZoom(initialZoom = 16, emergencyDeltaKmh = Double.POSITIVE_INFINITY)
        assertEquals(15, zInf.onManualZoom(15, currentSpeedKmh = Double.POSITIVE_INFINITY, nowMs = 1_000L))
        assertFalse(SavedPlacesCatalog.isValidMercatorCoord(Double.POSITIVE_INFINITY, 10.0))
        assertFalse(SavedPlacesCatalog.isValidMercatorCoord(10.0, Double.POSITIVE_INFINITY))
        val full = (1..SavedPlacesCatalog.MAX_PLACES).map { i -> SavedPlace("id_$i", "L$i", 55.3 + i * 0.01, 86.08) }
        assertEquals("Upd", SavedPlacesCatalog.upsert(full, SavedPlace("id_1", "Upd", 55.31, 86.08)).first().label)
        assertEquals(1, SavedPlacesCatalog.upsert(emptyList(), SavedPlace("new_1", "Дом", 55.35, 86.08)).size)
        assertEquals(full.size - 1, SavedPlacesCatalog.remove(full, "id_1").size)
        assertEquals(SavedPlaceIcon.PIN.labelRu, SavedPlacesCatalog.sanitizeLabel("\u00A0", SavedPlaceIcon.PIN))
        assertEquals(SavedPlaceIcon.PIN.labelRu, SavedPlacesCatalog.sanitizeLabel("\u2800 \u2800", SavedPlaceIcon.PIN))

        val tcNeg = TripComputer(minStepMeters = -1.0, maxPlausibleSpeedMs = Double.NaN, maxAccuracyMeters = Float.NaN, movingThresholdKmh = Double.NaN)
        val tcInf = TripComputer(minStepMeters = Double.POSITIVE_INFINITY, maxPlausibleSpeedMs = Double.POSITIVE_INFINITY, maxAccuracyMeters = Float.POSITIVE_INFINITY, movingThresholdKmh = Double.POSITIVE_INFINITY)
        assertEquals(0.0, tcNeg.onLocationFix(Double.POSITIVE_INFINITY, 86.0, 10.0, 5f, 1_000L).distanceKm, 1e-9)
        assertEquals(0.0, tcNeg.onLocationFix(55.3, Double.POSITIVE_INFINITY, 10.0, 5f, 1_000L).distanceKm, 1e-9)
        assertEquals(0.0, tcNeg.onLocationFix(-95.0, 86.0, 10.0, 5f, 1_000L).distanceKm, 1e-9)
        assertEquals(0.0, tcNeg.onLocationFix(55.3, -185.0, 10.0, 5f, 1_000L).distanceKm, 1e-9)
        tcInf.onLocationFix(KEM_LAT, KEM_LON, speedKmh = Double.POSITIVE_INFINITY, accuracyMeters = 5f, nowMs = 1_000L)
        val movedSlow = tcInf.onLocationFix(shiftNorth(KEM_LAT, 30.0), KEM_LON, speedKmh = 1.0, accuracyMeters = 5f, nowMs = 2_000L)
        assertEquals(0L, movedSlow.movingMs)
    }

    @Test
    fun branchCoverage_tripComputerActiveOutlierReturnAndExact15sMovingBoundary() {
        val tc = TripComputer(outlierRecoveryFixes = 3)
        tc.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 1_000L)
        // Exact 15_000ms moving gap counts; 15_001ms does not
        val at15s = tc.onLocationFix(shiftNorth(KEM_LAT, 150.0), KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 16_000L)
        assertEquals(15_000L, at15s.movingMs)
        val at31s = tc.onLocationFix(shiftNorth(KEM_LAT, 300.0), KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 31_001L)
        assertEquals(15_000L, at31s.movingMs)
        // Outlier #1 followed by huge inconsistent outlier #2 (>maxPlausibleSpeed from outlier #1) then return to valid position
        tc.onLocationFix(shiftNorth(KEM_LAT, 50_000.0), KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 32_000L)
        tc.onLocationFix(shiftNorth(KEM_LAT, 150_000.0), KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 33_000L)
        val recovered = tc.onLocationFix(shiftNorth(KEM_LAT, 320.0), KEM_LON, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 35_000L)
        assertEquals(18_999L, recovered.movingMs)
    }
}
