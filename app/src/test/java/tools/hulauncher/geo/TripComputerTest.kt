package tools.hulauncher.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.TripComputer
import tools.hulauncher.service.TelemetryHub
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class TripComputerTest {
    companion object {
        private const val EARTH_RADIUS_M = 6_371_000.0
        private const val START_LAT = 55.354968
        private const val START_LON = 86.087314
    }

    /**
     * Independent kinematics integrator advancing a vehicle on a sphere by speed [speedKmh]
     * along heading [headingDeg] for [dtSec] seconds. Returns next (lat, lon) and exact integrated meters.
     */
    private fun advanceVehicle(
        lat: Double,
        lon: Double,
        speedKmh: Double,
        headingDeg: Double,
        dtSec: Double
    ): Triple<Double, Double, Double> {
        val dsMeters = (speedKmh / 3.6) * dtSec
        val rad = Math.toRadians(headingDeg)
        val dLatDeg = Math.toDegrees((dsMeters * cos(rad)) / EARTH_RADIUS_M)
        val dLonDeg = Math.toDegrees((dsMeters * sin(rad)) / (EARTH_RADIUS_M * cos(Math.toRadians(lat))))
        return Triple(lat + dLatDeg, lon + dLonDeg, dsMeters)
    }

    @Test
    fun multiSegmentKinematicsOracleVerifiesDistanceMovingTimeAvgSpeedMaxSpeedAndOdometer() {
        val rng = Random(20261128)
        val trip = TripComputer()
        val hub = TelemetryHub(initialLat = START_LAT, initialLon = START_LON, initialLifetimeGpsKm = 1_000.0, initialLifetimeEngineSec = 3_600L)

        var lat = START_LAT
        var lon = START_LON
        var nowMs = 10_000L
        var heading = 35.0
        var oracleDistMeters = 0.0
        var oracleMovingMs = 0L
        var oracleMaxKmh = 0.0

        fun emitFix(
            fixLat: Double,
            fixLon: Double,
            speedKmh: Double,
            accMeters: Float,
            tMs: Long
        ) {
            trip.onLocationFix(fixLat, fixLon, speedKmh = speedKmh, accuracyMeters = accMeters, nowMs = tMs)
            hub.onLocationUpdate(
                lat = fixLat,
                lon = fixLon,
                speedMetersPerSec = (speedKmh / 3.6).toFloat(),
                hasSpeed = true,
                bearingDegRaw = heading.toFloat(),
                hasBearing = speedKmh >= 3.0,
                accuracyMeters = accMeters,
                monotonicMs = tMs,
                epochMs = 1_700_000_000_000L + tMs,
                isGpsProvider = true
            )
        }

        // Initial stationary fix
        emitFix(lat, lon, 0.0, 6f, nowMs)

        // Segment 1: 60s slow crawl traffic at 6.0 km/h (1.667 m/s < 2.0m per 1s tick -> exact 100.0 m)
        repeat(60) {
            nowMs += 1_000L
            val (nLat, nLon, ds) = advanceVehicle(lat, lon, 6.0, 0.0, 1.0)
            lat = nLat
            lon = nLon
            oracleDistMeters += ds
            oracleMovingMs += 1_000L
            oracleMaxKmh = maxOf(oracleMaxKmh, 6.0)
            emitFix(lat, lon, 6.0, 6f, nowMs)
        }
        val afterCrawl = trip.snapshot(nowMs)
        assertEquals("60s @ 6 km/h integral = 0.100 km", oracleDistMeters / 1000.0, afterCrawl.distanceKm, 0.004)
        assertEquals(oracleMovingMs, afterCrawl.movingMs)
        assertEquals(6.0, afterCrawl.maxSpeedKmh, 1e-6)

        // Segment 2: Stop-and-go city driving with smooth heading turns and stoplight pauses (120s)
        for (sec in 1..120) {
            nowMs += 1_000L
            val speedKmh = when {
                sec in 1..20 -> 0.0 // Red light stop with tiny < 1.5m jitter
                sec in 21..50 -> 20.0 + (sec - 20) * 1.0 // Accelerate 21 -> 50 km/h
                sec in 51..80 -> 50.0 // City cruise
                sec in 81..100 -> 0.0 // Second stoplight stop
                else -> 36.0 // Resume
            }
            if (speedKmh == 0.0) {
                val jitterLat = lat + rng.nextDouble(-0.00001, 0.00001)
                val jitterLon = lon + rng.nextDouble(-0.00001, 0.00001)
                emitFix(jitterLat, jitterLon, 0.0, 15f, nowMs)
            } else {
                heading = (heading + 1.5) % 360.0
                val (nLat, nLon, ds) = advanceVehicle(lat, lon, speedKmh, heading, 1.0)
                lat = nLat
                lon = nLon
                oracleDistMeters += ds
                oracleMovingMs += 1_000L
                oracleMaxKmh = maxOf(oracleMaxKmh, speedKmh)
                emitFix(lat, lon, speedKmh, 5f, nowMs)
            }
        }

        // Segment 3: Mid-drive impossible teleport spike (> 500 km/s) must be rejected without poisoning anchor
        val distBeforeSpike = trip.snapshot(nowMs).distanceKm
        trip.onLocationFix(lat + 5.0, lon, speedKmh = 60.0, accuracyMeters = 5f, nowMs = nowMs + 500L)
        assertEquals(distBeforeSpike, trip.snapshot(nowMs + 500L).distanceKm, 1e-9)

        // Segment 4: Highway cruise at 108 km/h (30 m/s) for 120s -> exact integral = 3.600 km
        repeat(120) {
            nowMs += 1_000L
            val (nLat, nLon, ds) = advanceVehicle(lat, lon, 108.0, 90.0, 1.0)
            lat = nLat
            lon = nLon
            oracleDistMeters += ds
            oracleMovingMs += 1_000L
            oracleMaxKmh = maxOf(oracleMaxKmh, 108.0)
            emitFix(lat, lon, 108.0, 5f, nowMs)
        }

        // Verify integrated kinematics oracle on both TripComputer and TelemetryHub lifetime counters
        val finalSnap = trip.snapshot(nowMs)
        val oracleDistKm = oracleDistMeters / 1000.0
        val oracleAvgKmh = oracleDistKm / (oracleMovingMs / 3_600_000.0)
        assertEquals("Integrated distance must match ∫v dt within 1%", oracleDistKm, finalSnap.distanceKm, oracleDistKm * 0.01)
        assertEquals("Moving time mismatch", oracleMovingMs, finalSnap.movingMs)
        assertEquals("Elapsed time mismatch", nowMs - 10_000L, finalSnap.elapsedMs)
        assertEquals("Max speed mismatch", oracleMaxKmh, finalSnap.maxSpeedKmh, 1e-6)
        assertEquals("Average speed must match dist / movingTime", oracleAvgKmh, finalSnap.avgSpeedKmh, 0.5)

        val hubState = hub.state.value
        assertEquals("Lifetime GPS odometer must integrate exact trip distance", 1_000.0 + oracleDistKm, hubState.lifetimeGpsKm, oracleDistKm * 0.01)
        assertEquals("Lifetime moto-hours must integrate exact ignition seconds", 3_600L + (nowMs - 10_000L) / 1_000L, hubState.lifetimeEngineSec)
    }

    @Test
    fun tunnelDropoutReanchorsCleanlyAfterThreeConsistentFixesAndRejectsInconsistentSpikes() {
        val trip = TripComputer()
        trip.onLocationFix(START_LAT, START_LON, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 1_000L)
        val leg1 = trip.onLocationFix(START_LAT + 0.001, START_LON, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 11_000L)
        val expectedLeg1Km = (0.001 * Math.PI / 180.0 * EARTH_RADIUS_M) / 1000.0
        assertEquals(expectedLeg1Km, leg1.distanceKm, 0.002)

        // Two mutually inconsistent teleport spikes must reset consecutiveOutliers=1 without falsely re-anchoring
        trip.onLocationFix(58.0, START_LON, speedKmh = 45.0, accuracyMeters = 6f, nowMs = 12_000L)
        trip.onLocationFix(62.0, START_LON, speedKmh = 45.0, accuracyMeters = 6f, nowMs = 13_000L)
        val afterBadChain = trip.onLocationFix(62.0001, START_LON, speedKmh = 45.0, accuracyMeters = 6f, nowMs = 14_000L)
        assertEquals(leg1.distanceKm, afterBadChain.distanceKm, 1e-9)

        // Real fix from intact original anchor accumulates cleanly
        val leg2 = trip.onLocationFix(START_LAT + 0.002, START_LON, speedKmh = 40.0, accuracyMeters = 6f, nowMs = 21_000L)
        assertEquals(2.0 * expectedLeg1Km, leg2.distanceKm, 0.003)

        // Tunnel exit 5 km away: 3 mutually consistent fixes re-anchor WITHOUT adding the 5 km jump
        val exitLat = START_LAT + 0.05
        trip.onLocationFix(exitLat, START_LON, speedKmh = 54.0, accuracyMeters = 6f, nowMs = 22_000L)
        trip.onLocationFix(exitLat + 0.000135, START_LON, speedKmh = 54.0, accuracyMeters = 6f, nowMs = 23_000L)
        val recovered = trip.onLocationFix(exitLat + 0.000270, START_LON, speedKmh = 54.0, accuracyMeters = 6f, nowMs = 24_000L)
        assertEquals("Tunnel re-anchor must not add skipped tunnel jump distance", leg2.distanceKm, recovered.distanceKm, 1e-9)

        // Post-recovery movement resumes integrating distance normally
        val postExit = trip.onLocationFix(exitLat + 0.001270, START_LON, speedKmh = 54.0, accuracyMeters = 6f, nowMs = 34_000L)
        assertEquals(leg2.distanceKm + expectedLeg1Km, postExit.distanceKm, 0.003)
    }

    @Test
    fun parkedWinterWarmupWanderRejectedWhileSpeedlessDrivingAndLongGapHandled() {
        val trip = TripComputer()
        var tMs = 1_000L
        trip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 20f, nowMs = tMs)

        // 40 parked courtyard fixes wandering 6-10m inside 18-24m accuracy radius -> strictly 0.0 km
        val offsets = listOf(0.00006 to 0.00004, -0.00005 to 0.00006, 0.00007 to -0.00005, -0.00006 to -0.00007)
        for (i in 0 until 40) {
            val (dLat, dLon) = offsets[i % offsets.size]
            tMs += 5_000L
            val snap = trip.onLocationFix(
                lat = START_LAT + dLat,
                lon = START_LON + dLon,
                speedKmh = if (i % 3 == 0) 1.2 else 0.0,
                accuracyMeters = if (i % 2 == 0) 18f else 24f,
                nowMs = tMs
            )
            assertEquals("Parked GPS wander must not inflate trip distance", 0.0, snap.distanceKm, 1e-9)
        }

        // Speedless driving (speedKmh = 0.0, acc = 10m) at 12 m/s for 20s -> ~240 m accumulated
        var lat = START_LAT
        val degPerSec = Math.toDegrees(12.0 / EARTH_RADIUS_M)
        repeat(20) {
            lat += degPerSec
            tMs += 1_000L
            trip.onLocationFix(lat, START_LON, speedKmh = 0.0, accuracyMeters = 10f, nowMs = tMs)
        }
        val afterSpeedless = trip.snapshot(tMs)
        assertEquals(0.240, afterSpeedless.distanceKm, 0.015)

        // Moving gap > 15s (20s) must NOT inflate movingMs, whereas <= 15s (10s) adds exact 10_000ms
        val gapTrip = TripComputer()
        gapTrip.onLocationFix(START_LAT, START_LON, 20.0, 6f, 1_000L)
        val after20sGap = gapTrip.onLocationFix(START_LAT + 0.001, START_LON, 20.0, 6f, 21_000L)
        assertTrue(after20sGap.distanceKm in 0.105..0.115)
        assertEquals(0L, after20sGap.movingMs)
        val after10sStep = gapTrip.onLocationFix(START_LAT + 0.002, START_LON, 20.0, 6f, 31_000L)
        assertEquals(10_000L, after10sStep.movingMs)
    }

    @Test
    fun guardsAgainstNonFiniteCoordsNegativeOrPoorAccuracyClockRollbackAndSpeedCaps() {
        val trip = TripComputer()
        assertFalse(trip.hasStarted)

        // Invalid coordinates must NOT start the trip
        val invalidCoords = listOf(
            90.001 to START_LON, -90.001 to START_LON,
            START_LAT to 180.001, START_LAT to -180.001,
            Double.NaN to START_LON, START_LAT to Double.POSITIVE_INFINITY
        )
        for ((idx, pair) in invalidCoords.withIndex()) {
            val s = trip.onLocationFix(pair.first, pair.second, 30.0, 5f, 1_000L + idx * 1_000L)
            assertTrue(s.distanceKm.isFinite() && s.maxSpeedKmh.isFinite() && s.avgSpeedKmh.isFinite())
        }
        assertFalse(trip.hasStarted)

        // Negative, NaN, and > 50m accuracy fixes must be ignored and MUST NOT prematurely start elapsed clock (MATH-005)
        val sNegAcc = trip.onLocationFix(START_LAT, START_LON, 60.0, -1f, 10_000L)
        assertFalse(trip.hasStarted)
        assertEquals(0.0, sNegAcc.maxSpeedKmh, 1e-9)
        assertEquals(0.0, sNegAcc.distanceKm, 1e-9)

        val sNanAcc = trip.onLocationFix(START_LAT, START_LON, 60.0, Float.NaN, 11_000L)
        assertFalse(trip.hasStarted)
        assertEquals(0.0, sNanAcc.maxSpeedKmh, 1e-9)

        // First valid accuracy fix establishes anchor and starts elapsed clock
        trip.onLocationFix(START_LAT, START_LON, 30.0, 6f, 12_000L)
        assertTrue(trip.hasStarted)
        val sPoorAcc = trip.onLocationFix(START_LAT + 0.002, START_LON, 50.0, 50.1f, 22_000L)
        assertEquals(0.0, sPoorAcc.distanceKm, 1e-9)

        // Non-finite / negative / excessive speed sanitization (cap = 320 km/h)
        assertEquals(30.0, trip.onLocationFix(START_LAT, START_LON, Double.NaN, 6f, 23_000L).maxSpeedKmh, 1e-9)
        assertEquals(30.0, trip.onLocationFix(START_LAT, START_LON, -15.0, 6f, 24_000L).maxSpeedKmh, 1e-9)
        assertEquals(320.0, trip.onLocationFix(START_LAT, START_LON, 450.0, 6f, 25_000L).maxSpeedKmh, 1e-9)

        // Non-monotonic timestamps equal to or older than lastFixMs are ignored
        val monoTrip = TripComputer()
        monoTrip.onLocationFix(START_LAT, START_LON, 40.0, 6f, 10_000L)
        val legit = monoTrip.onLocationFix(START_LAT + 0.001, START_LON, 40.0, 6f, 20_000L)
        val eq = monoTrip.onLocationFix(START_LAT + 0.002, START_LON, 90.0, 6f, 20_000L)
        val older = monoTrip.onLocationFix(START_LAT + 0.003, START_LON, 110.0, 6f, 15_000L)
        assertEquals(legit.distanceKm, eq.distanceKm, 1e-9)
        assertEquals(legit.movingMs, eq.movingMs)
        assertEquals(40.0, eq.maxSpeedKmh, 1e-9)
        assertEquals(legit.distanceKm, older.distanceKm, 1e-9)
        assertEquals(legit.movingMs, older.movingMs)
        assertEquals(40.0, older.maxSpeedKmh, 1e-9)

        // Reset & clock-before-start & elapsed-fallback avgSpeed & 320 km/h avgSpeed cap
        monoTrip.reset(10_000L)
        assertTrue(monoTrip.hasStarted)
        val beforeStart = monoTrip.snapshot(5_000L)
        assertEquals(0L, beforeStart.elapsedMs)
        assertEquals(0.0, beforeStart.avgSpeedKmh, 1e-9)
        monoTrip.reset(0L)
        assertFalse(monoTrip.hasStarted)

        val fallbackTrip = TripComputer()
        fallbackTrip.onLocationFix(START_LAT, START_LON, 0.0, 5f, 1_000L)
        val after10s = fallbackTrip.onLocationFix(START_LAT + 0.001, START_LON, 0.0, 5f, 11_000L)
        assertEquals(0L, after10s.movingMs)
        assertEquals((after10s.distanceKm / (10_000.0 / 3_600_000.0)), after10s.avgSpeedKmh, 1e-6)

        val fastTrip = TripComputer()
        fastTrip.onLocationFix(55.350000, START_LON, 300.0, 5f, 1_000L)
        val fastSnap = fastTrip.onLocationFix(55.355935, START_LON, 300.0, 5f, 7_000L) // ~110 m/s = 396 km/h -> capped 320
        assertEquals(320.0, fastSnap.avgSpeedKmh, 1e-6)
    }

    @Test
    fun parkedCarRejectsSingleTeleportSpikeAfterExtendedStationaryWait() {
        // Real-world automotive scenario: car sits parked for 60 seconds receiving valid 1 Hz fixes
        // at its parking spot, then a single 1-second GPS glitch teleports 5 km north (18,000 km/h!).
        // A trip computer MUST reject that single 5 km teleport instead of dividing 5 km by stale anchor age (61s)!
        val trip = TripComputer()
        var tMs = 1_000L
        trip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = tMs)
        repeat(60) {
            tMs += 1_000L
            trip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = tMs)
        }
        assertEquals(0.0, trip.snapshot(tMs).distanceKm, 1e-9)

        // 1 second after last confirmed parked fix: 5 km teleport (~0.045° north in 1 second = 18,000 km/h)
        tMs += 1_000L
        val afterTeleport = trip.onLocationFix(START_LAT + 0.045, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = tMs)
        assertEquals(
            "1-second 5 km GPS teleport after 60s parked wait must NOT add +5 km to trip distance",
            0.0,
            afterTeleport.distanceKm,
            1e-9
        )
    }

    @Test
    fun clockRollbackWhileParkedMustNotCorruptMovingCheckBaseline() {
        // Car is parked for 60s (valid 1 Hz fixes inside accuracy radius), then an out-of-order delayed fix
        // with timestamp 30s arrives, followed by actual departure at t=62s (moving 10m in 1s).
        // The delayed 30s fix must be ignored and must NOT rewind lastMovingCheckMs to 30s (which would create
        // a fake 32s gap > 15s cap and drop legitimate moving time!).
        val trip = TripComputer()
        trip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 10f, nowMs = 1_000L)
        for (sec in 2..61) {
            trip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 10f, nowMs = sec * 1_000L)
        }

        // Delayed out-of-order fix from 31 seconds earlier
        trip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 10f, nowMs = 30_000L)

        // Actual departure at t = 62_000L (only 1s after the t = 61_000L fix)
        val depLat = START_LAT + Math.toDegrees(10.0 / EARTH_RADIUS_M)
        val afterDepart = trip.onLocationFix(depLat, START_LON, speedKmh = 36.0, accuracyMeters = 6f, nowMs = 62_000L)
        assertEquals(
            "Out-of-order parked fix must not rewind moving baseline and drop the 1s departure step",
            1_000L,
            afterDepart.movingMs
        )
    }

    @Test
    fun parkedMidRange350mMultipathJumpHeldThreeSecondsAndReturnAddsZeroDistance() {
        val trip = TripComputer(outlierRecoveryFixes = 3)
        trip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 10_000L)

        // Urban multipath jump 350m north (in (120m..360m] band where 350m / 3s <= 120 m/s!)
        val jumpLat = START_LAT + Math.toDegrees(350.0 / EARTH_RADIUS_M)
        for (sec in 11..13) {
            val snap = trip.onLocationFix(jumpLat, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = sec * 1_000L)
            assertEquals("350m multipath tick $sec must not inflate distance", 0.0, snap.distanceKm, 1e-9)
        }
        // Return to true parking spot for 3 ticks -> re-anchors back with 0.0 km added
        for (sec in 14..16) {
            val snap = trip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = sec * 1_000L)
            assertEquals("350m return tick $sec must not inflate distance", 0.0, snap.distanceKm, 1e-9)
        }

        // Transient 2-tick 350m jump returning before 3rd tick clears chain and resumes normal tracking
        val transientTrip = TripComputer(outlierRecoveryFixes = 3)
        transientTrip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 10_000L)
        transientTrip.onLocationFix(jumpLat, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 11_000L)
        transientTrip.onLocationFix(jumpLat, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 12_000L)
        val backHome = transientTrip.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 13_000L)
        assertEquals(0.0, backHome.distanceKm, 1e-9)
        val departLat = START_LAT + Math.toDegrees(20.0 / EARTH_RADIUS_M)
        val resumed = transientTrip.onLocationFix(departLat, START_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 15_000L)
        assertEquals(0.020, resumed.distanceKm, 0.002)

        // Delayed out-of-order fix mid-350m multipath jump (t=10s@0m, t=11s@350m, t=14s@350m, delayed t=13.5s@350m)
        // must be ignored before plausibility evaluation so 350m/3.5s cannot bypass outlierStartMs!
        val delayedMidRange = TripComputer(outlierRecoveryFixes = 3)
        delayedMidRange.onLocationFix(START_LAT, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 10_000L)
        delayedMidRange.onLocationFix(jumpLat, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 11_000L)
        delayedMidRange.onLocationFix(jumpLat, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 14_000L)
        val afterDelayed = delayedMidRange.onLocationFix(jumpLat, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 13_500L)
        assertEquals("Delayed fix mid-350m outlier chain must add 0m", 0.0, afterDelayed.distanceKm, 1e-9)
        // 3rd consistent fix at t=15s completes re-anchor with 0m added (chain preserved across delayed fix)
        val afterThird = delayedMidRange.onLocationFix(jumpLat, START_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 15_000L)
        assertEquals("3rd consistent fix after delayed fix must re-anchor at 0m", 0.0, afterThird.distanceKm, 1e-9)
        val postReanchor = delayedMidRange.onLocationFix(
            jumpLat + Math.toDegrees(30.0 / EARTH_RADIUS_M), START_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 18_000L
        )
        assertEquals(0.030, postReanchor.distanceKm, 0.002)
    }
}
