package tools.hulauncher

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.ObdDiagReason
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
        // BUG-086: explicit refresh rejects non-finite / out-of-range WGS-84 coordinates
        assertFalse(gate.tryAcquireForExplicitRefresh(Double.NaN, Double.NaN, 500L))
        assertFalse(gate.tryAcquireForExplicitRefresh(91.0, 86.08, 500L))
        assertFalse(gate.tryAcquireForExplicitRefresh(55.35, -181.0, 500L))
        assertTrue(gate.tryAcquireForExplicitRefresh(55.35, 86.08, 500L))
        assertFalse(gate.tryAcquireForLocationFix(55.35, 86.08, 1_000L)) // interval not elapsed and not moved far
        assertTrue(gate.tryAcquireForLocationFix(55.35, 86.08, 11_000L)) // interval elapsed
        assertTrue(gate.tryAcquireForLocationFix(55.40, 86.08, 12_000L)) // moved > 1000m
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun obdDtcFormattingAndAutoBrightnessMidWriteInvalidationBranches() = runTest(StandardTestDispatcher()) {
        // ObdLiveState DTC helper branches
        val sb = StringBuilder()
        val longPrefix = "A".repeat(32)
        assertEquals("AAAAA4301>", "${tools.hulauncher.service.extractNonEmptyDtcFrame(sb, "${longPrefix}4301>", maxChars = 10)}>")
        assertEquals("Пустой ответ ЭБУ", tools.hulauncher.service.formatDtcErrorReason("  \r\n "))
        assertEquals("NO DATA", tools.hulauncher.service.formatDtcErrorReason("NO DATA\r\n"))
        assertTrue(tools.hulauncher.service.isDtcSearchingChunk("X".repeat(600) + "SEARCHING..."))
        assertFalse(tools.hulauncher.service.isDtcSearchingChunk("X".repeat(600) + "43 00"))
        assertEquals("Bluetooth выключен", tools.hulauncher.service.formatDtcScanAbortError(ObdDiagReason.BT_OFF, 0))
        assertEquals("Сброс адаптера (LV RESET)", tools.hulauncher.service.formatDtcScanAbortError(ObdDiagReason.INIT_TIMEOUT, 0))
        assertEquals("Ошибка GATT (133)", tools.hulauncher.service.formatDtcScanAbortError(ObdDiagReason.NONE, 133))
        assertEquals("Потеряна связь с ELM327", tools.hulauncher.service.formatDtcScanAbortError(ObdDiagReason.NONE, 0))

        // PreferredAppBindings edge cases
        assertEquals(emptyList<String>(), tools.hulauncher.automotive.PreferredAppBindings.orderRouteLaunchUris(null, " ", null, ""))
        assertEquals("Аудио", tools.hulauncher.automotive.PreferredAppBindings.resolveDisplayLabelRu("   "))
        assertEquals("Аудио", tools.hulauncher.automotive.PreferredAppBindings.resolveDisplayLabelRu("..."))

        // ProcessAutoBrightnessRunner: invalidation DURING writeSystemBrightness prevents caching stale writeGen
        lateinit var runner: ProcessAutoBrightnessRunner
        var writes = 0
        runner = ProcessAutoBrightnessRunner(
            canWriteSettings = { true },
            writeSystemBrightness = {
                writes++
                if (writes == 1) runner.invalidateCache()
                true
            }
        )
        val prefsFlow = kotlinx.coroutines.flow.MutableStateFlow(
            tools.hulauncher.data.LauncherPrefs(
                themeOverride = tools.hulauncher.domain.ThemeOverrideMode.DAY,
                autoBrightness = tools.hulauncher.domain.AutoBrightnessConfig(enabled = true, dayPercent = 80, nightPercent = 25)
            )
        )
        val teleFlow = kotlinx.coroutines.flow.MutableStateFlow(tools.hulauncher.service.TelemetryState(lat = 55.35, lon = 86.08))
        val clockFlow = kotlinx.coroutines.flow.MutableStateFlow(tools.hulauncher.domain.ClockTick(29_000_000L, "UTC"))
        val job = runner.start(this, prefsFlow, teleFlow, clockFlow)
        try {
            advanceUntilIdle()
            assertEquals(2, writes)
        } finally {
            job.cancel()
        }
    }
}
