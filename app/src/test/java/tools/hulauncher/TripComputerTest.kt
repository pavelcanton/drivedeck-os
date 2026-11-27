package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.TripComputer

class TripComputerTest {
    @Test
    fun accumulatesPlausibleDistanceAndRejectsGpsTeleportAndJitter() {
        val trip = TripComputer()
        // Start in Kemerovo
        trip.onLocationFix(55.354968, 86.087314, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 1_000L)

        // Stationary micro-jitter (< 2m) should be ignored
        val afterJitter = trip.onLocationFix(55.354970, 86.087315, speedKmh = 0.5, accuracyMeters = 8f, nowMs = 2_000L)
        assertEquals(0.0, afterJitter.distanceKm, 1e-6)

        // Realistic movement ~111 meters north over 10 seconds (~40 km/h)
        val afterDrive = trip.onLocationFix(55.355968, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 12_000L)
        assertTrue("Expected ~0.111 km, got ${afterDrive.distanceKm}", afterDrive.distanceKm in 0.10..0.12)
        assertEquals(40.0, afterDrive.maxSpeedKmh, 1e-6)
        assertEquals(10_000L, afterDrive.movingMs)

        // Teleport spike (+5 degrees latitude in 1 second -> >500 km/s) must be rejected
        val afterSpike = trip.onLocationFix(60.355968, 86.087314, speedKmh = 45.0, accuracyMeters = 6f, nowMs = 13_000L)
        assertEquals(afterDrive.distanceKm, afterSpike.distanceKm, 1e-6)

        // Reset zeroes all counters cleanly
        val reset = trip.reset(20_000L)
        assertEquals(0.0, reset.distanceKm, 1e-6)
        assertEquals(0.0, reset.maxSpeedKmh, 1e-6)
        assertEquals(0L, reset.movingMs)
    }

    @Test
    fun accumulatesSlowCrawlTrafficAt6KmhAccurately() {
        val trip = TripComputer()
        // 6.0 km/h = 1.6667 m/s (~0.000015 deg latitude per second -> < 2.0m per 1s fix!)
        var lat = 55.354968
        val lon = 86.087314
        val degPerSec = (6.0 / 3.6) / 111_195.0 // ~1.6667 m north per second
        var tMs = 1_000L

        trip.onLocationFix(lat, lon, speedKmh = 6.0, accuracyMeters = 6f, nowMs = tMs)
        for (i in 1..60) {
            lat += degPerSec
            tMs += 1_000L
            trip.onLocationFix(lat, lon, speedKmh = 6.0, accuracyMeters = 6f, nowMs = tMs)
        }
        val snap = trip.snapshot(tMs)
        // 60 seconds at 6 km/h = 100 meters = 0.100 km
        assertTrue("Expected ~0.100 km slow crawl, got ${snap.distanceKm}", snap.distanceKm in 0.090..0.110)
        assertEquals(60_000L, snap.movingMs)
        assertEquals(6.0, snap.maxSpeedKmh, 1e-6)
    }

    @Test
    fun rejectsSingleSpikeWithoutPoisoningAnchorAndRecoversAfterConsecutiveFixes() {
        val trip = TripComputer()
        trip.onLocationFix(55.354968, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 1_000L)
        val leg1 = trip.onLocationFix(55.355968, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 11_000L)
        assertTrue(leg1.distanceKm in 0.10..0.12)

        // Single teleport spike (+4 deg north) must be rejected and NOT poison anchor
        val spike = trip.onLocationFix(59.355968, 86.087314, speedKmh = 45.0, accuracyMeters = 6f, nowMs = 12_000L)
        assertEquals(leg1.distanceKm, spike.distanceKm, 1e-6)

        // Next real fix from original anchor must accumulate normally (~0.222 km total)
        val leg2 = trip.onLocationFix(55.356968, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 22_000L)
        assertTrue("Anchor poisoned! Expected ~0.222 km, got ${leg2.distanceKm}", leg2.distanceKm in 0.21..0.24)

        // Tunnel exit recovery: 3 mutually consistent fixes at a distant location re-anchor cleanly
        val tunnelBaseLat = 55.400000
        trip.onLocationFix(tunnelBaseLat, 86.087314, speedKmh = 50.0, accuracyMeters = 6f, nowMs = 23_000L)
        trip.onLocationFix(tunnelBaseLat + 0.00014, 86.087314, speedKmh = 50.0, accuracyMeters = 6f, nowMs = 24_000L)
        val recovered = trip.onLocationFix(tunnelBaseLat + 0.00028, 86.087314, speedKmh = 50.0, accuracyMeters = 6f, nowMs = 25_000L)
        // Re-anchoring must not add the huge tunnel jump distance
        assertEquals(leg2.distanceKm, recovered.distanceKm, 1e-6)

        // Further movement after recovery accumulates distance normally
        val postRecovery = trip.onLocationFix(tunnelBaseLat + 0.00128, 86.087314, speedKmh = 50.0, accuracyMeters = 6f, nowMs = 35_000L)
        assertTrue(
            "Post-recovery movement must accumulate distance, got ${postRecovery.distanceKm}",
            postRecovery.distanceKm > leg2.distanceKm + 0.09
        )
    }

    @Test
    fun guardsAgainstNonFiniteNanAndInfiniteInputs() {
        val trip = TripComputer()
        trip.onLocationFix(55.354968, 86.087314, speedKmh = 30.0, accuracyMeters = 6f, nowMs = 1_000L)
        val s1 = trip.onLocationFix(Double.NaN, 86.087314, speedKmh = Double.NaN, accuracyMeters = 6f, nowMs = 2_000L)
        val s2 = trip.onLocationFix(55.355000, Double.POSITIVE_INFINITY, speedKmh = 30.0, accuracyMeters = 6f, nowMs = 3_000L)
        val s3 = trip.onLocationFix(55.355000, 86.087314, speedKmh = Double.POSITIVE_INFINITY, accuracyMeters = Float.NaN, nowMs = 4_000L)
        // Valid coordinates & accuracy with non-finite / negative / excessive speed exercises safeSpeed directly
        val s4 = trip.onLocationFix(55.355000, 86.087314, speedKmh = Double.NaN, accuracyMeters = 6f, nowMs = 5_000L)
        val s5 = trip.onLocationFix(55.355000, 86.087314, speedKmh = -15.0, accuracyMeters = 6f, nowMs = 6_000L)
        val s6 = trip.onLocationFix(55.355000, 86.087314, speedKmh = 450.0, accuracyMeters = 6f, nowMs = 7_000L)
        // Low accuracy (> 50m) must be ignored
        val s7 = trip.onLocationFix(55.356500, 86.087314, speedKmh = 50.0, accuracyMeters = 75f, nowMs = 17_000L)

        assertTrue(s1.distanceKm.isFinite() && s1.maxSpeedKmh.isFinite() && s1.avgSpeedKmh.isFinite())
        assertTrue(s2.distanceKm.isFinite() && s2.maxSpeedKmh.isFinite() && s2.avgSpeedKmh.isFinite())
        assertTrue(s3.distanceKm.isFinite() && s3.maxSpeedKmh.isFinite() && s3.avgSpeedKmh.isFinite())
        assertEquals(30.0, s4.maxSpeedKmh, 1e-6)
        assertEquals(30.0, s5.maxSpeedKmh, 1e-6)
        assertEquals("Speed must be capped at 320 km/h", 320.0, s6.maxSpeedKmh, 1e-6)
        assertEquals("Accuracy > 50m must not accumulate trip distance", s6.distanceKm, s7.distanceKm, 1e-6)
    }

    @Test
    fun rejectsParkedWinterWarmupGpsWanderWhilePreservingSpeedlessDriving() {
        val trip = TripComputer()
        val baseLat = 55.354968
        val baseLon = 86.087314
        var tMs = 1_000L

        trip.onLocationFix(baseLat, baseLon, speedKmh = 0.0, accuracyMeters = 20f, nowMs = tMs)

        // 20 minutes of parked courtyard winter-warmup GPS wander (5-10m around parked car @ 15-25m accuracy)
        val wanderOffsetsDeg = listOf(
            0.00006 to 0.00004,
            -0.00005 to 0.00006,
            0.00007 to -0.00005,
            -0.00006 to -0.00007
        )
        for (i in 0 until 40) {
            val (dLat, dLon) = wanderOffsetsDeg[i % wanderOffsetsDeg.size]
            tMs += 5_000L
            val acc = if (i % 2 == 0) 18f else 24f
            val snap = trip.onLocationFix(
                lat = baseLat + dLat,
                lon = baseLon + dLon,
                speedKmh = if (i % 3 == 0) 1.2 else 0.0,
                accuracyMeters = acc,
                nowMs = tMs
            )
            assertEquals("Parked GPS wander inside accuracy radius must not inflate trip distance", 0.0, snap.distanceKm, 1e-6)
        }

        // Driving with speedless GPS (speedKmh = 0.0, accuracy = 10m) moving steadily ~12 m/s north for 20s (~240m)
        var driveLat = baseLat
        val degPerSec = 12.0 / 111_195.0
        for (sec in 1..20) {
            driveLat += degPerSec
            tMs += 1_000L
            trip.onLocationFix(driveLat, baseLon, speedKmh = 0.0, accuracyMeters = 10f, nowMs = tMs)
        }
        val afterDrive = trip.snapshot(tMs)
        assertTrue(
            "Speedless driving exceeding accuracy must still accumulate distance (~0.24 km), got ${afterDrive.distanceKm}",
            afterDrive.distanceKm in 0.22..0.26
        )
    }

    @Test
    fun hasStartedTransitionsAcrossInvalidCoordsPoorAccuracyAndReset() {
        val trip = TripComputer()
        assertFalse(trip.hasStarted)

        // Out-of-bounds and NaN coordinates must NOT start the trip
        trip.onLocationFix(91.0, 86.0, 30.0, 5f, 1_000L)
        trip.onLocationFix(-91.0, 86.0, 30.0, 5f, 2_000L)
        trip.onLocationFix(55.0, 181.0, 30.0, 5f, 3_000L)
        trip.onLocationFix(55.0, -181.0, 30.0, 5f, 4_000L)
        trip.onLocationFix(Double.NaN, 86.0, 30.0, 5f, 5_000L)
        assertFalse(trip.hasStarted)

        // Valid coordinates with poor accuracy (> 50m) still start elapsed clock
        trip.onLocationFix(55.354968, 86.087314, 0.0, 80f, 6_000L)
        assertTrue(trip.hasStarted)

        trip.reset(0L)
        assertFalse(trip.hasStarted)
        trip.reset(10_000L)
        assertTrue(trip.hasStarted)
    }

    @Test
    fun nonMonotonicTimestampsEqualOrOlderThanLastFixAreIgnored() {
        val trip = TripComputer()
        trip.onLocationFix(55.354968, 86.087314, 40.0, 6f, 10_000L)
        val legit = trip.onLocationFix(55.355968, 86.087314, 40.0, 6f, 20_000L)

        // Equal and older timestamps must not alter distance, movingMs, or maxSpeedKmh
        val eq = trip.onLocationFix(55.356968, 86.087314, 90.0, 6f, 20_000L)
        val older = trip.onLocationFix(55.357968, 86.087314, 110.0, 6f, 15_000L)
        assertEquals(legit.distanceKm, eq.distanceKm, 1e-6)
        assertEquals(legit.movingMs, eq.movingMs)
        assertEquals(40.0, eq.maxSpeedKmh, 1e-6)
        assertEquals(legit.distanceKm, older.distanceKm, 1e-6)
        assertEquals(legit.movingMs, older.movingMs)
        assertEquals(40.0, older.maxSpeedKmh, 1e-6)
    }

    @Test
    fun longMovingGapAbove15SecondsDoesNotInflateMovingMs() {
        val trip = TripComputer()
        trip.onLocationFix(55.354968, 86.087314, 20.0, 6f, 1_000L)
        // 20s gap (> 15_000ms cap) accumulates distance (~111m) but does NOT inflate movingMs
        val afterGap = trip.onLocationFix(55.355968, 86.087314, 20.0, 6f, 21_000L)
        assertTrue(afterGap.distanceKm in 0.10..0.12)
        assertEquals(0L, afterGap.movingMs)

        // Next 10s step (<= 15_000ms) adds exactly 10_000ms to movingMs
        val afterStep = trip.onLocationFix(55.356968, 86.087314, 20.0, 6f, 31_000L)
        assertEquals(10_000L, afterStep.movingMs)
    }

    @Test
    fun snapshotHandlesClockBeforeStartAvgSpeedFallbackAnd320KmhCap() {
        val trip = TripComputer()
        trip.reset(10_000L)
        val beforeStart = trip.snapshot(5_000L)
        assertEquals(0L, beforeStart.elapsedMs)
        assertEquals(0.0, beforeStart.avgSpeedKmh, 1e-6)

        // avgSpeedKmh fallback when movingMs < 5000 but elapsed >= 5000 and distance > 0.01 km (speedless GPS)
        val fallbackTrip = TripComputer()
        fallbackTrip.onLocationFix(55.354968, 86.087314, speedKmh = 0.0, accuracyMeters = 5f, nowMs = 1_000L)
        val after10s = fallbackTrip.onLocationFix(55.355968, 86.087314, speedKmh = 0.0, accuracyMeters = 5f, nowMs = 11_000L)
        assertEquals(0L, after10s.movingMs)
        assertEquals(10_000L, after10s.elapsedMs)
        assertTrue("Expected ~40 km/h elapsed fallback avg, got ${after10s.avgSpeedKmh}", after10s.avgSpeedKmh in 35.0..45.0)

        // avgSpeedKmh capped strictly at 320.0 km/h even under ~396 km/h plausible GPS delta
        val fastTrip = TripComputer()
        fastTrip.onLocationFix(55.350000, 86.087314, speedKmh = 300.0, accuracyMeters = 5f, nowMs = 1_000L)
        // ~660m in 6s = 110 m/s (<= 120 m/s maxPlausibleSpeedMs) = 396 km/h -> capped to 320 km/h
        val fastSnap = fastTrip.onLocationFix(55.355935, 86.087314, speedKmh = 300.0, accuracyMeters = 5f, nowMs = 7_000L)
        assertEquals(320.0, fastSnap.avgSpeedKmh, 1e-6)
    }

    @Test
    fun negativeAccuracyMetersIsRejected() {
        val trip = TripComputer()
        val s1 = trip.onLocationFix(55.354968, 86.087314, speedKmh = 60.0, accuracyMeters = -1f, nowMs = 1_000L)
        assertEquals(0.0, s1.maxSpeedKmh, 1e-6)
        assertEquals(0.0, s1.distanceKm, 1e-6)

        // Subsequent valid fix becomes first anchor (no distance jumped from rejected negative-accuracy fix)
        val s2 = trip.onLocationFix(55.356000, 86.087314, speedKmh = 40.0, accuracyMeters = 5f, nowMs = 5_000L)
        assertEquals(0.0, s2.distanceKm, 1e-6)
        assertEquals(40.0, s2.maxSpeedKmh, 1e-6)
    }

    @Test
    fun inconsistentOutlierSpikesResetConsecutiveCountWithoutFalseRecovery() {
        val trip = TripComputer()
        trip.onLocationFix(55.354968, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 1_000L)

        // Two mutually inconsistent teleport spikes must reset consecutiveOutliers=1 (no false recovery on 3rd fix)
        trip.onLocationFix(58.000000, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 2_000L)
        trip.onLocationFix(62.000000, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 3_000L)
        trip.onLocationFix(62.000100, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 4_000L)

        // Returning to real road from original anchor still accumulates cleanly (anchor was NOT replaced by 62.0!)
        val resumed = trip.onLocationFix(55.355968, 86.087314, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 11_000L)
        assertTrue("Original anchor must stay intact, got ${resumed.distanceKm}", resumed.distanceKm in 0.10..0.12)
    }
}
