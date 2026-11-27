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
}
