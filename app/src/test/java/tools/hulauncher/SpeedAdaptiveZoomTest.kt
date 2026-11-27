package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.SpeedAdaptiveZoom

class SpeedAdaptiveZoomTest {
    @Test
    fun speedBandsMapToExpectedHighwayAndCityZooms() {
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(0.0))
        assertEquals(17, SpeedAdaptiveZoom.targetZoomForSpeed(29.9))
        assertEquals(16, SpeedAdaptiveZoom.targetZoomForSpeed(30.0))
        assertEquals(16, SpeedAdaptiveZoom.targetZoomForSpeed(69.9))
        assertEquals(15, SpeedAdaptiveZoom.targetZoomForSpeed(70.0))
        assertEquals(15, SpeedAdaptiveZoom.targetZoomForSpeed(89.9))
        assertEquals(14, SpeedAdaptiveZoom.targetZoomForSpeed(90.0))
        assertEquals(14, SpeedAdaptiveZoom.targetZoomForSpeed(140.0))
    }

    @Test
    fun hysteresisRequires3500msBeforeSwitchingZoom() {
        val ctrl = SpeedAdaptiveZoom(initialZoom = 16)
        assertEquals(16, ctrl.update(100.0, 1_000L))
        assertEquals(16, ctrl.update(100.0, 4_499L))
        assertEquals(14, ctrl.update(100.0, 4_500L))
    }

    @Test
    fun manualZoomHoldsFor20SecondsUnlessEmergencyBrakingOccurs() {
        val ctrl = SpeedAdaptiveZoom(initialZoom = 16)
        assertEquals(13, ctrl.onManualZoom(13, currentSpeedKmh = 95.0, nowMs = 10_000L))
        assertTrue(ctrl.isManualOverrideActive(15_000L))

        // Minor speed change stays locked during cooldown
        assertEquals(13, ctrl.update(80.0, 20_000L))
        assertTrue(ctrl.isManualOverrideActive(20_000L))

        // After 20s cooldown expires, auto-zoom resumes smoothly with hysteresis
        assertFalse(ctrl.isManualOverrideActive(30_001L))
        assertEquals(13, ctrl.update(10.0, 30_100L))
        assertEquals(17, ctrl.update(10.0, 33_600L))
    }

    @Test
    fun emergencyBrakingUnlocksManualZoomImmediately() {
        val ctrl = SpeedAdaptiveZoom(initialZoom = 14)
        ctrl.onManualZoom(13, currentSpeedKmh = 100.0, nowMs = 5_000L)
        assertTrue(ctrl.isManualOverrideActive(6_000L))

        // Sudden drop of 45 km/h (>= 30 km/h) unlocks manual override immediately
        ctrl.update(55.0, 7_000L)
        assertFalse(ctrl.isManualOverrideActive(7_001L))
        assertEquals(16, ctrl.update(55.0, 10_500L))
    }

    @Test
    fun nonFiniteSpeedInputsDoNotBreakManualZoomLock() {
        val ctrl = SpeedAdaptiveZoom(initialZoom = 16)
        ctrl.onManualZoom(13, currentSpeedKmh = 60.0, nowMs = 5_000L)
        assertTrue(ctrl.isManualOverrideActive(6_000L))

        assertEquals(13, ctrl.update(Double.POSITIVE_INFINITY, 7_000L))
        assertTrue("Infinity speed must NOT falsely trigger emergency unlock", ctrl.isManualOverrideActive(7_001L))
        assertEquals(13, ctrl.update(Double.NEGATIVE_INFINITY, 8_000L))
        assertTrue(ctrl.isManualOverrideActive(8_001L))
        assertEquals(13, ctrl.update(Double.NaN, 9_000L))
        assertTrue(ctrl.isManualOverrideActive(9_001L))
    }

    @Test
    fun constructorClampsInitialZoomOutsideMinMaxBounds() {
        val low = SpeedAdaptiveZoom(initialZoom = 2, minZoom = 6, maxZoom = 18)
        assertEquals(6, low.currentZoom)
        val high = SpeedAdaptiveZoom(initialZoom = 25, minZoom = 6, maxZoom = 18)
        assertEquals(18, high.currentZoom)

        // Custom min/max bounds also clamp auto-zoom targets
        val narrow = SpeedAdaptiveZoom(initialZoom = 15, minZoom = 15, maxZoom = 16)
        assertEquals(15, narrow.update(110.0, 1_000L))
        assertEquals(15, narrow.update(110.0, 5_000L))
        assertEquals(15, narrow.update(0.0, 6_000L))
        assertEquals(16, narrow.update(0.0, 9_500L))
    }

    @Test
    fun negativeSpeedClampsToZeroAndTargetsCityZoom() {
        val ctrl = SpeedAdaptiveZoom(initialZoom = 15)
        assertEquals(15, ctrl.update(-25.0, 1_000L))
        assertEquals(17, ctrl.update(-25.0, 4_500L))
    }

    @Test
    fun candidateOscillationResetsHysteresisTimer() {
        val ctrl = SpeedAdaptiveZoom(initialZoom = 16)
        assertEquals(16, ctrl.update(100.0, 1_000L)) // candidate = 14
        assertEquals(16, ctrl.update(75.0, 3_500L))  // candidate changes to 15 -> timer resets to 3_500L
        assertEquals(16, ctrl.update(75.0, 6_999L))  // 3_499ms since switch -> still 16
        assertEquals(15, ctrl.update(75.0, 7_000L))  // 3_500ms since switch -> 15
    }

    @Test
    fun returningToCurrentZoomClearsPendingCandidate() {
        val ctrl = SpeedAdaptiveZoom(initialZoom = 16)
        assertEquals(16, ctrl.update(100.0, 1_000L)) // candidate = 14
        assertEquals(16, ctrl.update(50.0, 3_000L))  // matches currentZoom 16 -> clears candidate
        assertEquals(16, ctrl.update(100.0, 4_000L)) // fresh candidate = 14 starting at 4_000L
        assertEquals(16, ctrl.update(100.0, 7_499L))
        assertEquals(14, ctrl.update(100.0, 7_500L))
    }

    @Test
    fun allowEmergencyUnlockFlagAbruptAccelerationAndManualZoomClamping() {
        val ctrl = SpeedAdaptiveZoom(initialZoom = 16, minZoom = 6, maxZoom = 18)
        assertEquals(18, ctrl.onManualZoom(99, currentSpeedKmh = Double.NaN, nowMs = 1_000L))
        assertEquals(6, ctrl.onManualZoom(1, currentSpeedKmh = -40.0, nowMs = 2_000L))
        assertTrue(ctrl.isManualOverrideActive(2_500L))

        // allowEmergencyUnlock=false blocks unlock even on +50 km/h speed jump
        assertEquals(6, ctrl.update(50.0, 3_000L, allowEmergencyUnlock = false))
        assertTrue(ctrl.isManualOverrideActive(3_001L))

        // Abrupt acceleration (+30 km/h from sanitized 0.0 baseline) unlocks immediately when enabled
        assertEquals(6, ctrl.update(30.0, 4_000L, allowEmergencyUnlock = true))
        assertFalse(ctrl.isManualOverrideActive(4_001L))
        assertEquals(16, ctrl.update(30.0, 7_500L, allowEmergencyUnlock = true))
    }
}
