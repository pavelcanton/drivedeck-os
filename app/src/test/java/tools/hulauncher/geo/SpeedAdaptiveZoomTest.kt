package tools.hulauncher.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.SpeedAdaptiveZoom
import kotlin.math.abs
import kotlin.random.Random

class SpeedAdaptiveZoomTest {
    /**
     * Independent specification-level reference model for speed-adaptive zoom state transitions.
     * Built directly from the 4-band driving policy, hysteresis hold, and manual lockout rules.
     */
    private class ReferenceZoomOracle(
        initialZoom: Int,
        private val minZoom: Int,
        private val maxZoom: Int,
        private val dwellMs: Long,
        private val lockoutMs: Long,
        private val emergencyDeltaKmh: Double
    ) {
        var zoom: Int = initialZoom.coerceIn(minZoom, maxZoom)
        private var pendingTarget: Int? = null
        private var pendingStartMs: Long = 0L
        private var lockUntilMs: Long = 0L
        private var lockAnchorSpeed: Double = 0.0

        fun isLocked(nowMs: Long): Boolean = nowMs < lockUntilMs

        fun manual(requested: Int, speedKmh: Double, nowMs: Long): Int {
            zoom = requested.coerceIn(minZoom, maxZoom)
            lockUntilMs = nowMs + lockoutMs
            lockAnchorSpeed = if (speedKmh.isFinite() && speedKmh >= 0.0) speedKmh else 0.0
            pendingTarget = null
            return zoom
        }

        fun step(speedKmh: Double, nowMs: Long, allowEmergencyUnlock: Boolean = true): Int {
            if (!speedKmh.isFinite()) return zoom
            val v = if (speedKmh < 0.0) 0.0 else speedKmh
            if (nowMs < lockUntilMs) {
                if (allowEmergencyUnlock && abs(v - lockAnchorSpeed) >= emergencyDeltaKmh) {
                    lockUntilMs = 0L
                    pendingTarget = null
                } else {
                    return zoom
                }
            }
            val desired = when {
                v < 30.0 -> 17
                v < 70.0 -> 16
                v < 90.0 -> 15
                else -> 14
            }.coerceIn(minZoom, maxZoom)

            if (desired == zoom) {
                pendingTarget = null
                return zoom
            }
            if (pendingTarget != desired) {
                pendingTarget = desired
                pendingStartMs = nowMs
                return zoom
            }
            if (nowMs - pendingStartMs >= dwellMs) {
                zoom = desired
                pendingTarget = null
            }
            return zoom
        }
    }

    @Test
    fun targetZoomCurveIsStrictlyAntitoneAcrossZeroTo200Kmh() {
        var prevZoom = Int.MAX_VALUE
        for (tenths in 0..2_000) {
            val speed = tenths / 10.0
            val z = SpeedAdaptiveZoom.targetZoomForSpeed(speed)
            assertTrue("Zoom must be non-increasing with speed: at $speed km/h got $z > $prevZoom", z <= prevZoom)
            val expected = when {
                speed < 30.0 -> 17
                speed < 70.0 -> 16
                speed < 90.0 -> 15
                else -> 14
            }
            assertEquals("Speed band mismatch at $speed km/h", expected, z)
            prevZoom = z
        }

        // Exact threshold cutoffs
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(-50.0))
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(29.9999))
        assertEquals(16, SpeedAdaptiveZoom.targetZoomForSpeed(30.0))
        assertEquals(16, SpeedAdaptiveZoom.targetZoomForSpeed(69.9999))
        assertEquals(15, SpeedAdaptiveZoom.targetZoomForSpeed(70.0))
        assertEquals(15, SpeedAdaptiveZoom.targetZoomForSpeed(89.9999))
        assertEquals(14, SpeedAdaptiveZoom.targetZoomForSpeed(90.0))
    }

    @Test
    fun sixHundredStepRandomDriveSimulationMatchesIndependentOracleAndHoldsInvariants() {
        val rng = Random(20261128)
        val ctrl = SpeedAdaptiveZoom(initialZoom = 16, minZoom = 6, maxZoom = 18, hysteresisMs = 3_500L, manualCooldownMs = 20_000L, emergencyDeltaKmh = 30.0)
        val oracle = ReferenceZoomOracle(initialZoom = 16, minZoom = 6, maxZoom = 18, dwellMs = 3_500L, lockoutMs = 20_000L, emergencyDeltaKmh = 30.0)

        var nowMs = 1_000L
        var speed = 0.0
        var lastZoomChangeMs = 0L
        var lastZoom = ctrl.currentZoom

        for (step in 0 until 600) {
            nowMs += rng.nextLong(250L, 1_200L)

            // Script realistic driving regimes across the 600-step trace
            speed = when {
                step < 100 -> (speed + rng.nextDouble(-8.0, 10.0)).coerceIn(0.0, 45.0)       // City traffic
                step < 180 -> 30.0 + if (step % 2 == 0) 0.5 else -0.5                         // Jitter around 30 km/h
                step < 260 -> (speed + rng.nextDouble(0.5, 4.0)).coerceIn(30.0, 130.0)       // Highway acceleration 30 -> 130 km/h
                step < 340 -> 90.0 + if (step % 2 == 0) 0.5 else -0.5                         // Jitter around 90 km/h
                step < 400 -> (speed - rng.nextDouble(3.0, 15.0)).coerceIn(0.0, 130.0)       // Braking down to stop
                step < 480 -> 70.0 + if (step % 2 == 0) 0.5 else -0.5                         // Jitter around 70 km/h
                else -> rng.nextDouble(0.0, 135.0)                                            // Mixed random drive
            }

            // Inject periodic manual zoom overrides & adversarial non-finite/negative speeds
            if (step % 95 == 40) {
                val reqZoom = rng.nextInt(4, 21)
                val injectedSpeed = if (step == 135) Double.NaN else speed
                assertEquals(oracle.manual(reqZoom, injectedSpeed, nowMs), ctrl.onManualZoom(reqZoom, injectedSpeed, nowMs))
                lastZoom = ctrl.currentZoom
                lastZoomChangeMs = nowMs
                continue
            }

            val feedSpeed = when (step) {
                55 -> Double.NaN
                125 -> Double.POSITIVE_INFINITY
                225 -> Double.NEGATIVE_INFINITY
                325 -> -20.0
                else -> speed
            }
            val allowEmergency = (step % 7 != 0)
            val expectedZoom = oracle.step(feedSpeed, nowMs, allowEmergency)
            val actualZoom = ctrl.update(feedSpeed, nowMs, allowEmergency)

            assertEquals("Step $step zoom mismatch (speed=$feedSpeed, t=$nowMs)", expectedZoom, actualZoom)
            assertEquals("Step $step lock-state mismatch (t=$nowMs)", oracle.isLocked(nowMs), ctrl.isManualOverrideActive(nowMs))
            assertTrue("Zoom $actualZoom escaped [6, 18]", actualZoom in 6..18)

            // Verify auto-zoom never switches twice within < 3500ms without a manual intervention
            if (actualZoom != lastZoom) {
                assertTrue(
                    "Auto-zoom switched too fast at step $step: delta=${nowMs - lastZoomChangeMs}ms < 3500ms",
                    nowMs - lastZoomChangeMs >= 3_500L || lastZoomChangeMs == 0L
                )
                lastZoom = actualZoom
                lastZoomChangeMs = nowMs
            }
        }
    }

    @Test
    fun thresholdBoundaryJitterPlusMinusHalfKmhNeverCausesZoomFlicker() {
        for (boundary in listOf(30.0, 70.0, 90.0)) {
            val ctrl = SpeedAdaptiveZoom(initialZoom = SpeedAdaptiveZoom.targetZoomForSpeed(boundary - 5.0), hysteresisMs = 3_500L)
            val initial = ctrl.currentZoom
            var t = 1_000L
            // Oscillate ±0.5 km/h across the threshold every 1,000 ms for 60 seconds (< 3,500 ms dwell per side)
            for (i in 0 until 60) {
                t += 1_000L
                val v = if (i % 2 == 0) boundary + 0.5 else boundary - 0.5
                val z = ctrl.update(v, t)
                assertEquals("Jitter around $boundary km/h must NOT flicker zoom at tick $i", initial, z)
            }
            // Once speed stabilizes at boundary + 0.5 for >= 3,500 ms, it transitions cleanly once
            val expectedAfterHold = SpeedAdaptiveZoom.targetZoomForSpeed(boundary + 0.5)
            t += 1_000L
            assertEquals(initial, ctrl.update(boundary + 0.5, t))
            assertEquals(initial, ctrl.update(boundary + 0.5, t + 3_499L))
            assertEquals(expectedAfterHold, ctrl.update(boundary + 0.5, t + 3_500L))
        }
    }

    @Test
    fun configuredDwellTimesManualLockoutEmergencyUnlockAndInvalidSpeedImmunity() {
        // 1. Custom configured dwell (1,000ms and 5,000ms) & min/max zoom clamping
        val fastDwell = SpeedAdaptiveZoom(initialZoom = 2, minZoom = 15, maxZoom = 16, hysteresisMs = 1_000L)
        assertEquals(15, fastDwell.currentZoom)
        assertEquals(15, fastDwell.update(10.0, 1_000L))
        assertEquals(15, fastDwell.update(10.0, 1_999L))
        assertEquals(16, fastDwell.update(10.0, 2_000L)) // clamped to maxZoom=16

        val slowDwell = SpeedAdaptiveZoom(initialZoom = 25, minZoom = 6, maxZoom = 18, hysteresisMs = 5_000L)
        assertEquals(18, slowDwell.currentZoom)
        assertEquals(18, slowDwell.update(100.0, 1_000L))
        assertEquals(18, slowDwell.update(100.0, 5_999L))
        assertEquals(14, slowDwell.update(100.0, 6_000L))

        // Candidate switch resets dwell timer
        assertEquals(14, slowDwell.update(75.0, 7_000L))  // candidate = 15
        assertEquals(14, slowDwell.update(45.0, 10_000L)) // candidate changes to 16 -> resets start to 10_000L
        assertEquals(14, slowDwell.update(45.0, 14_999L))
        assertEquals(16, slowDwell.update(45.0, 15_000L))

        // Returning to currentZoom clears pending candidate
        assertEquals(16, slowDwell.update(110.0, 20_000L))
        assertEquals(16, slowDwell.update(50.0, 23_000L))
        assertEquals(16, slowDwell.update(110.0, 24_000L))
        assertEquals(16, slowDwell.update(110.0, 28_999L))
        assertEquals(14, slowDwell.update(110.0, 29_000L))

        // 2. Manual lockout exact boundaries, emergency braking/acceleration, allowEmergencyUnlock=false, NaN/Inf immunity
        val ctrl = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 3_500L, manualCooldownMs = 20_000L, emergencyDeltaKmh = 30.0)
        assertEquals(13, ctrl.onManualZoom(13, currentSpeedKmh = 100.0, nowMs = 10_000L))
        assertTrue(ctrl.isManualOverrideActive(29_999L))
        assertFalse(ctrl.isManualOverrideActive(30_000L))

        // 29.99 km/h delta must NOT unlock; non-finite speeds must NOT unlock
        assertEquals(13, ctrl.update(70.01, 12_000L))
        assertTrue(ctrl.isManualOverrideActive(12_001L))
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertEquals(13, ctrl.update(bad, 13_000L))
            assertTrue("Non-finite speed $bad must not break manual lock", ctrl.isManualOverrideActive(13_001L))
        }

        // allowEmergencyUnlock = false suppresses even a 100 km/h drop
        assertEquals(13, ctrl.update(0.0, 14_000L, allowEmergencyUnlock = false))
        assertTrue(ctrl.isManualOverrideActive(14_001L))

        // Exact 30.0 km/h emergency braking drop with allowEmergencyUnlock = true unlocks immediately
        assertEquals(13, ctrl.update(70.0, 15_000L, allowEmergencyUnlock = true))
        assertFalse(ctrl.isManualOverrideActive(15_001L))
        assertEquals(15, ctrl.update(70.0, 18_500L))

        // Negative speed clamps to 0 km/h (city zoom 17) & manual zoom clamps out-of-range zoom and NaN/negative anchor speed
        assertEquals(6, ctrl.onManualZoom(1, currentSpeedKmh = -40.0, nowMs = 20_000L))
        assertEquals(6, ctrl.update(30.0, 21_000L, allowEmergencyUnlock = true)) // +30 from sanitized 0.0 -> unlocks
        assertFalse(ctrl.isManualOverrideActive(21_001L))
        assertEquals(16, ctrl.update(30.0, 24_500L))
        assertEquals(16, ctrl.update(-25.0, 25_000L))
        assertEquals(17, ctrl.update(-25.0, 28_500L))
    }

    @Test
    fun adversarialLongOverflowNegativeClockZeroHysteresisNanTargetAndClockRollback() {
        // 1. Cooldown saturates cleanly near Long.MAX_VALUE without signed overflow
        val overflowCtrl = SpeedAdaptiveZoom(initialZoom = 16, manualCooldownMs = 20_000L)
        assertEquals(13, overflowCtrl.onManualZoom(13, currentSpeedKmh = 50.0, nowMs = Long.MAX_VALUE - 1_000L))
        assertTrue(overflowCtrl.isManualOverrideActive(Long.MAX_VALUE - 1_000L))
        assertTrue(overflowCtrl.isManualOverrideActive(Long.MAX_VALUE - 1L))
        assertEquals(13, overflowCtrl.update(55.0, Long.MAX_VALUE - 500L))

        // 2. Negative nowMs before manual zoom and after emergency unlock
        val negCtrl = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 3_500L, manualCooldownMs = 20_000L, emergencyDeltaKmh = 30.0)
        assertFalse(negCtrl.isManualOverrideActive(-100L))
        assertFalse(negCtrl.isManualOverrideActive(Long.MIN_VALUE))
        assertEquals(12, negCtrl.onManualZoom(12, currentSpeedKmh = 80.0, nowMs = -50_000L))
        assertTrue(negCtrl.isManualOverrideActive(-30_001L))
        assertFalse(negCtrl.isManualOverrideActive(-30_000L))
        assertEquals(12, negCtrl.update(40.0, nowMs = -45_000L, allowEmergencyUnlock = true))
        assertFalse("Emergency unlock at negative nowMs must stay unlocked", negCtrl.isManualOverrideActive(-45_000L))
        assertFalse(negCtrl.isManualOverrideActive(-44_999L))
        assertEquals(16, negCtrl.update(40.0, nowMs = -41_500L))

        // 3. hysteresisMs == 0L transitions on a single tick
        val instant = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 0L)
        assertEquals(14, instant.update(100.0, nowMs = 1_000L))
        assertEquals(17, instant.update(10.0, nowMs = 1_000L))

        // 4. targetZoomForSpeed on NaN and ±Infinity
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(Double.NaN))
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(Double.NEGATIVE_INFINITY))
        assertEquals(14, SpeedAdaptiveZoom.targetZoomForSpeed(Double.POSITIVE_INFINITY))

        // 5. Clock rollback during dwell re-anchors candidateSinceMs instead of stalling
        val rollback = SpeedAdaptiveZoom(initialZoom = 16, hysteresisMs = 3_500L)
        assertEquals(16, rollback.update(100.0, nowMs = 10_000L))
        assertEquals(16, rollback.update(100.0, nowMs = 8_000L))
        assertEquals(16, rollback.update(100.0, nowMs = 11_499L))
        assertEquals(14, rollback.update(100.0, nowMs = 11_500L))

        // 6. Inverted minZoom/maxZoom and negative/NaN constructor args are safely sanitized
        val inverted = SpeedAdaptiveZoom(
            initialZoom = 12,
            minZoom = 18,
            maxZoom = 6,
            hysteresisMs = -500L,
            manualCooldownMs = -1_000L,
            emergencyDeltaKmh = Double.NaN
        )
        assertEquals(12, inverted.currentZoom)
        assertEquals(14, inverted.update(100.0, nowMs = 1_000L))
    }
}
