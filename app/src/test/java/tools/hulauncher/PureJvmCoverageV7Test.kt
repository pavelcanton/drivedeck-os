package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.persistence.TripHistoryStore
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.ui.screens.CustomizerAction
import tools.hulauncher.ui.screens.SystemTabAction
import java.io.File
import java.nio.file.Files

/**
 * Pure-JVM edge-case coverage tests for coordinators, persistence stores, and state models
 * newly included in pureJvmJacocoIncludes (TEST-002).
 */
class PureJvmCoverageV7Test {

    @Test
    fun obdLiveState_fuelEstimateClearedPidsAndFormatVoltsEdges() {
        val disconnected = ObdLiveState(status = ObdConnectionStatus.DISABLED, rpm = 1500, intakeMapKpa = 45)
        assertNull(disconnected.estimateFuelReading(60.0))

        val connectedNoRpm = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, rpm = null, intakeMapKpa = 45)
        assertNull(connectedNoRpm.estimateFuelReading(60.0))

        val connectedNoMap = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, rpm = 1500, intakeMapKpa = null)
        assertNull(connectedNoMap.estimateFuelReading(60.0))

        val connectedDefaultIat = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            rpm = 2000,
            intakeMapKpa = 55,
            intakeTempC = null,
            speedKmh = null
        )
        assertNotNull(connectedDefaultIat.estimateFuelReading(60.0))

        val connectedWithSpeedAndIat = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            rpm = 2000,
            intakeMapKpa = 55,
            intakeTempC = 28,
            speedKmh = 72,
            coolantTempC = 88
        )
        assertNotNull(connectedWithSpeedAndIat.estimateFuelReading(0.0))
        assertEquals("88°C", connectedWithSpeedAndIat.coolantText)
        assertNull(connectedNoRpm.coolantText)

        // applyFrameOutcome with non-finite floats must ignore NaN/Inf cleanly
        val populated = ObdLiveState(
            status = ObdConnectionStatus.CONNECTED,
            batteryVolts = 14.1,
            timingAdvanceDeg = 12.5,
            shortFuelTrimPct = -1.5,
            distSinceDtcKm = 1200
        )
        val nonFiniteOutcome = Elm327SessionMachine.FrameOutcome(
            batteryVolts = Double.NaN,
            timingAdvanceDeg = Double.POSITIVE_INFINITY,
            shortFuelTrimPct = Double.NEGATIVE_INFINITY,
            nextDelayMs = 250L
        )
        val afterNonFinite = populated.applyFrameOutcome(nonFiniteOutcome)
        assertEquals(14.1, afterNonFinite.batteryVolts!!, 1e-6)
        assertEquals(12.5, afterNonFinite.timingAdvanceDeg!!, 1e-6)
        assertEquals(-1.5, afterNonFinite.shortFuelTrimPct!!, 1e-6)

        // applyClearedPids clearing TIMING_ADVANCE, SHORT_FUEL_TRIM, DIST_SINCE_DTC
        val cleared = populated.applyClearedPids(
            setOf(ObdPid.TIMING_ADVANCE, ObdPid.SHORT_FUEL_TRIM, ObdPid.DIST_SINCE_DTC)
        )
        assertNull(cleared.timingAdvanceDeg)
        assertNull(cleared.shortFuelTrimPct)
        assertNull(cleared.distSinceDtcKm)

        // formatVolts overflow & negative edges
        assertEquals("", ObdLiveState.formatVolts(Double.MAX_VALUE))
        assertEquals("", ObdLiveState.formatVolts(Double.NaN))
        assertEquals("-12.4V", ObdLiveState.formatVolts(-12.4))
    }

    @Test
    fun driveLockPolicy_customizerSystemActionsAndTabResolutionEdges() {
        assertTrue(
            DriveLockPolicy.isCustomizerActionBlocked(
                CustomizerAction.System(SystemTabAction.SetOsagoExpiryEpochDay(20_000L)),
                driveLockActive = true
            )
        )
        assertTrue(
            DriveLockPolicy.isCustomizerActionBlocked(
                CustomizerAction.System(SystemTabAction.SetRadioCustomLabel(1018, "FM")),
                driveLockActive = true
            )
        )
        assertEquals(0, DriveLockPolicy.resolveCustomizerInitialTab(1, driveLockActive = true))
        assertEquals(2, DriveLockPolicy.resolveCustomizerInitialTab(2, driveLockActive = true))
        assertEquals(1, DriveLockPolicy.resolveCustomizerInitialTab(1, driveLockActive = false))
    }

    @Test
    fun tripHistoryStore_invalidInputsAndFailurePathsReturnFalseWithoutCorruptingState() {
        val dir = Files.createTempDirectory("pure-jvm-trip-store").toFile()
        try {
            val store = TripHistoryStore(dir)
            // Invalid fillup (negative liters / NaN odometer) rejected cleanly
            assertFalse(store.addManualFillup(1000.0, -5.0, 1_700_000_000_000L))
            assertFalse(store.addManualFillup(Double.NaN, 20.0, 1_700_000_000_000L))
            assertTrue(store.addManualFillup(1000.0, 35.0, 1_700_000_000_000L))

            // Invalid trip (0 distance / 0 duration) returns false without persisting
            assertFalse(store.recordCompletedTrip(1000L, 1000L, 0.0, 0L, 0.0))
            // Invalid parked pin (NaN coords) returns false
            assertFalse(store.recordParkedPin(Double.NaN, 86.08, 1_700_000_000_000L))

            // Clear manual fillups removes both file and .bak if present
            val bak = File(dir, "${TripHistoryStore.FILLUPS_FILENAME}.bak")
            bak.writeText("[]")
            assertTrue(store.clearManualFillups())
            assertFalse(bak.exists())

            // Directory obstructing target file causes atomic write failure cleanly
            val blockedDir = Files.createTempDirectory("pure-jvm-trip-blocked").toFile()
            try {
                File(blockedDir, TripHistoryStore.HISTORY_FILENAME).mkdirs()
                val blockedStore = TripHistoryStore(blockedDir)
                assertFalse(
                    blockedStore.recordParkedPin(55.355, 86.087, 1_700_000_000_000L, "Home")
                )
            } finally {
                blockedDir.deleteRecursively()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun weatherRefreshPolicyGate_explicitRefreshAndNonFiniteCoordsEdges() {
        val gate = WeatherRefreshPolicyGate(coldBootReadyMonoMs = 100L, triggerIntervalMs = 10_000L, triggerDisplacementM = 1_000.0)
        // Explicit refresh with NaN stores NaN lastLat/lastLon; subsequent finite fix still acquires via timeElapsed
        assertTrue(gate.tryAcquireForExplicitRefresh(Double.NaN, Double.NaN, 500L))
        assertFalse(gate.tryAcquireForLocationFix(55.35, 86.08, 1_000L)) // interval not elapsed and lastLat is NaN
        assertTrue(gate.tryAcquireForLocationFix(55.35, 86.08, 11_000L)) // interval elapsed
    }
}
