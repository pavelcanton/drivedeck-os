package tools.hulauncher.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.CoolantThermalZone
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.EngineWarmupTracker
import tools.hulauncher.domain.MilStatus
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.WarmupEvent
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure JVM interaction suite covering [ObdLiveState] gating/formatting/mutations,
 * [EngineThermalMonitor] thermal zones & emergency priority, and [EngineWarmupTracker].
 */
class ObdLiveStateAndThermalInteractionsTest {

    // -------------------------------------------------------------------------
    // 1. Live gating & alerts (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun hasLiveReadings_gatesOnEnabledConnectedAndEachReadingFieldIncludingLow3Fields() {
        val base = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
        assertFalse(base.hasLiveReadings)

        // [LOW-3] intakeTempC, milOn, dtcCount must each satisfy hasLiveReadings
        assertTrue(base.copy(intakeTempC = 22).hasLiveReadings)
        assertTrue(base.copy(milOn = false).hasLiveReadings)
        assertTrue(base.copy(dtcCount = 0).hasLiveReadings)

        // All remaining core & extended fields also satisfy hasLiveReadings
        assertTrue(base.copy(coolantTempC = 85).hasLiveReadings)
        assertTrue(base.copy(batteryVolts = 14.1).hasLiveReadings)
        assertTrue(base.copy(rpm = 800).hasLiveReadings)
        assertTrue(base.copy(speedKmh = 0).hasLiveReadings)
        assertTrue(base.copy(engineLoadPct = 20).hasLiveReadings)
        assertTrue(base.copy(throttlePct = 12).hasLiveReadings)
        assertTrue(base.copy(intakeMapKpa = 34).hasLiveReadings)
        assertTrue(base.copy(timingAdvanceDeg = 10.0).hasLiveReadings)
        assertTrue(base.copy(shortFuelTrimPct = -1.6).hasLiveReadings)
        assertTrue(base.copy(distSinceDtcKm = 120).hasLiveReadings)

        // Disabled or non-CONNECTED statuses strictly suppress hasLiveReadings even with data
        assertFalse(base.copy(enabled = false, coolantTempC = 90, intakeTempC = 25).hasLiveReadings)
        for (st in ObdConnectionStatus.entries) {
            if (st != ObdConnectionStatus.CONNECTED) {
                assertFalse(
                    "Status $st must not report live readings",
                    base.copy(status = st, coolantTempC = 90, milOn = true, dtcCount = 2).hasLiveReadings
                )
            }
        }
    }

    @Test
    fun isEngineRunning_enforcesExactRpm300AndVolts13Point3Boundaries() {
        val base = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)

        assertFalse(base.copy(rpm = 0).isEngineRunning)
        assertFalse(base.copy(rpm = 300).isEngineRunning)
        assertTrue(base.copy(rpm = 301).isEngineRunning)

        assertFalse(base.copy(batteryVolts = 13.29).isEngineRunning)
        assertTrue(base.copy(batteryVolts = 13.3).isEngineRunning)

        // High RPM / high volts still false when not CONNECTED
        assertFalse(base.copy(status = ObdConnectionStatus.SEARCHING, rpm = 2500, batteryVolts = 14.4).isEngineRunning)
    }

    @Test
    fun liveGating_rejectsNonFiniteVoltsTimingAndStftWithoutEnablingLiveOrRunning() {
        val base = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val state = base.copy(batteryVolts = bad, timingAdvanceDeg = bad, shortFuelTrimPct = bad)
            assertFalse(state.hasLiveReadings)
            assertFalse(state.isEngineRunning)
            assertFalse(state.isAlerting)
            assertNull(state.engineRunningForMotoHours)
        }
    }

    @Test
    fun alertFlags_separateCoolantBatteryAndCombinedAlertsAndRespectLiveGate() {
        val live = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)

        val overheatOnly = live.copy(coolantTempC = 103, batteryVolts = 14.1, rpm = 900)
        assertTrue(overheatOnly.isCoolantAlerting)
        assertFalse(overheatOnly.isBatteryAlerting)
        assertTrue(overheatOnly.isAlerting)

        val lowBattAccOnly = live.copy(coolantTempC = 80, batteryVolts = 11.7, rpm = 0)
        assertFalse(lowBattAccOnly.isCoolantAlerting)
        assertTrue(lowBattAccOnly.isBatteryAlerting)
        assertTrue(lowBattAccOnly.isAlerting)

        val deadAlternatorRunning = live.copy(coolantTempC = 85, batteryVolts = 12.1, rpm = 850)
        assertFalse(deadAlternatorRunning.isCoolantAlerting)
        assertTrue(deadAlternatorRunning.isBatteryAlerting)
        assertTrue(deadAlternatorRunning.isAlerting)

        val both = live.copy(coolantTempC = 108, batteryVolts = 15.6, rpm = 2000)
        assertTrue(both.isCoolantAlerting)
        assertTrue(both.isBatteryAlerting)
        assertTrue(both.isAlerting)

        // Disconnected state suppresses every alert flag
        val offline = both.copy(status = ObdConnectionStatus.PAUSED_FOR_APP)
        assertFalse(offline.isCoolantAlerting)
        assertFalse(offline.isBatteryAlerting)
        assertFalse(offline.isAlerting)
    }

    @Test
    fun engineRunningForMotoHours_transitionsAcrossNullFalseAndTrueStates() {
        val searching = ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING)
        assertNull(searching.engineRunningForMotoHours)

        val accParked = searching.copy(status = ObdConnectionStatus.CONNECTED, batteryVolts = 12.5, rpm = 0)
        assertEquals(false, accParked.engineRunningForMotoHours)

        val idling = accParked.copy(rpm = 820, batteryVolts = 14.2)
        assertEquals(true, idling.engineRunningForMotoHours)

        val paused = idling.copy(status = ObdConnectionStatus.PAUSED_FOR_APP)
        assertNull(paused.engineRunningForMotoHours)
    }

    // -------------------------------------------------------------------------
    // 2. Text formatters (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun formatCompactDetailedAndFieldTexts_renderNormalAndUltraNarrowLayouts() {
        val state = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 89,
            batteryVolts = 14.2,
            rpm = 850,
            intakeTempC = 18
        )
        assertEquals("89°C", state.coolantText)
        assertEquals("14.2V", state.batteryText)
        assertEquals("850 об", state.rpmText)
        assertEquals("18°C", state.intakeText)
        assertEquals("89° 14.2V", state.formatCompact(ultraNarrow = false))
        assertEquals("89°C", state.formatCompact(ultraNarrow = true))
        assertEquals("ОЖ 89°C • АКБ 14.2V", state.formatDetailed())
    }

    @Test
    fun formatVolts_handlesZeroNegativeAndTenthsRoundingBoundaries() {
        assertEquals("0.0V", ObdLiveState.formatVolts(0.0))
        assertEquals("0.0V", ObdLiveState.formatVolts(-0.0))
        assertEquals("-1.2V", ObdLiveState.formatVolts(-1.24))
        assertEquals("-1.3V", ObdLiveState.formatVolts(-1.26))
        assertEquals("12.1V", ObdLiveState.formatVolts(12.05))
        assertEquals("14.2V", ObdLiveState.formatVolts(14.24))
        assertEquals("14.3V", ObdLiveState.formatVolts(14.25))
        assertEquals("15.0V", ObdLiveState.formatVolts(14.96))
    }

    @Test
    fun formatters_ignoreNonFiniteBatteryVoltsAndFallBackCleanly() {
        val withCoolant = ObdLiveState(coolantTempC = 75, batteryVolts = Double.NaN, rpm = 900)
        assertNull(withCoolant.batteryText)
        assertEquals("75°C", withCoolant.formatCompact())
        assertEquals("ОЖ 75°C", withCoolant.formatDetailed())

        val rpmOnly = ObdLiveState(batteryVolts = Double.POSITIVE_INFINITY, rpm = 1200)
        assertNull(rpmOnly.batteryText)
        assertEquals("1200 об", rpmOnly.formatCompact())
        assertEquals("1200 об", rpmOnly.formatDetailed())

        val empty = ObdLiveState(batteryVolts = Double.NEGATIVE_INFINITY)
        assertEquals("", empty.formatCompact())
        assertEquals("", empty.formatDetailed())
    }

    @Test
    fun formatCompactAndDetailed_followExactFallbackCascade() {
        val full = ObdLiveState(coolantTempC = 90, batteryVolts = 14.1, rpm = 800)
        assertEquals("90° 14.1V", full.formatCompact())
        assertEquals("ОЖ 90°C • АКБ 14.1V", full.formatDetailed())

        val coolantOnly = ObdLiveState(coolantTempC = 90, rpm = 800)
        assertEquals("90°C", coolantOnly.formatCompact())
        assertEquals("ОЖ 90°C", coolantOnly.formatDetailed())

        val voltsOnly = ObdLiveState(batteryVolts = 12.6, rpm = 800)
        assertEquals("12.6V", voltsOnly.formatCompact())
        assertEquals("АКБ 12.6V", voltsOnly.formatDetailed())

        val rpmOnly = ObdLiveState(rpm = 750)
        assertEquals("750 об", rpmOnly.formatCompact())
        assertEquals("750 об", rpmOnly.formatDetailed())

        val intakeOnly = ObdLiveState(intakeTempC = 20)
        assertEquals("", intakeOnly.formatCompact())
        assertEquals("", intakeOnly.formatDetailed())
    }

    @Test
    fun textFormatters_areDeterministicAcrossRepeatedCalls() {
        val state = ObdLiveState(coolantTempC = -15, batteryVolts = 11.95, rpm = 1100, intakeTempC = -18)
        repeat(4) {
            assertEquals("-15° 12.0V", state.formatCompact(false))
            assertEquals("-15°C", state.formatCompact(true))
            assertEquals("ОЖ -15°C • АКБ 12.0V", state.formatDetailed())
            assertEquals("-18°C", state.intakeText)
        }
    }

    // -------------------------------------------------------------------------
    // 3. State mutations: applyFrameOutcome & applyClearedPids (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun applyFrameOutcome_mergesPartialFramesAndPromotesStatusToConnected() {
        val initial = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTING)

        val afterInit = initial.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(initializedNow = true, nextDelayMs = 350L)
        )
        assertEquals(ObdConnectionStatus.CONNECTED, afterInit.status)

        val afterBatt = afterInit.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(batteryVolts = 14.1, nextDelayMs = 350L)
        )
        val afterCoolant = afterBatt.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(coolantTempC = 88, nextDelayMs = 350L)
        )
        val afterExtended = afterCoolant.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                rpm = 950,
                speedKmh = 42,
                engineLoadPct = 35,
                throttlePct = 18,
                intakeMapKpa = 44,
                timingAdvanceDeg = 12.5,
                shortFuelTrimPct = -2.3,
                distSinceDtcKm = 1500,
                intakeTempC = 24,
                milStatus = MilStatus(milOn = true, dtcCount = 1),
                nextDelayMs = 1000L
            )
        )
        assertEquals(14.1, afterExtended.batteryVolts!!, 1e-6)
        assertEquals(88, afterExtended.coolantTempC)
        assertEquals(950, afterExtended.rpm)
        assertEquals(42, afterExtended.speedKmh)
        assertEquals(35, afterExtended.engineLoadPct)
        assertEquals(18, afterExtended.throttlePct)
        assertEquals(44, afterExtended.intakeMapKpa)
        assertEquals(12.5, afterExtended.timingAdvanceDeg!!, 1e-6)
        assertEquals(-2.3, afterExtended.shortFuelTrimPct!!, 1e-6)
        assertEquals(1500, afterExtended.distSinceDtcKm)
        assertEquals(24, afterExtended.intakeTempC)
        assertEquals(true, afterExtended.milOn)
        assertEquals(1, afterExtended.dtcCount)
    }

    @Test
    fun applyFrameOutcome_clearsTargetedPidsBatteryVoltsAndUpdatesUnsupportedSet() {
        val full = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            batteryVolts = 14.0,
            coolantTempC = 90,
            rpm = 850,
            milOn = true,
            dtcCount = 3,
            throttlePct = 15
        )
        val updated = full.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                clearBatteryVolts = true,
                clearedPids = setOf(ObdPid.MIL_STATUS, ObdPid.THROTTLE_POS),
                unsupportedPids = setOf(ObdPid.THROTTLE_POS),
                nextDelayMs = 3000L
            )
        )
        assertNull(updated.batteryVolts)
        assertEquals(90, updated.coolantTempC)
        assertEquals(850, updated.rpm)
        assertNull(updated.milOn)
        assertNull(updated.dtcCount)
        assertNull(updated.throttlePct)
        assertEquals(setOf(ObdPid.THROTTLE_POS), updated.unsupportedPids)
    }

    @Test
    fun applyFrameOutcome_ignoresNonFiniteFloatsWithoutPoisoningOrForcingConnected() {
        val connecting = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTING,
            batteryVolts = 12.6,
            timingAdvanceDeg = 8.0,
            shortFuelTrimPct = 1.5
        )
        val afterBad = connecting.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                batteryVolts = Double.NaN,
                timingAdvanceDeg = Double.POSITIVE_INFINITY,
                shortFuelTrimPct = Double.NEGATIVE_INFINITY,
                nextDelayMs = 3000L
            )
        )
        // Non-finite inputs must NOT promote CONNECTING -> CONNECTED or overwrite prior valid readings
        assertEquals(ObdConnectionStatus.CONNECTING, afterBad.status)
        assertEquals(12.6, afterBad.batteryVolts!!, 1e-6)
        assertEquals(8.0, afterBad.timingAdvanceDeg!!, 1e-6)
        assertEquals(1.5, afterBad.shortFuelTrimPct!!, 1e-6)
    }

    @Test
    fun applyClearedPids_returnsSameInstanceOnNoOpAndHandlesUnsupportedPidsResolution() {
        val state = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 85,
            rpm = 800,
            batteryVolts = 14.2,
            unsupportedPids = setOf(ObdPid.INTAKE_MAP, ObdPid.THROTTLE_POS)
        )
        assertSame(state, state.applyClearedPids(emptySet(), clearBatteryVolts = false, nextUnsupportedPids = null))
        assertSame(
            state,
            state.applyClearedPids(emptySet(), clearBatteryVolts = false, nextUnsupportedPids = state.unsupportedPids)
        )

        // Default nextUnsupportedPids = null subtracts clearedPids from unsupportedPids
        val subtracted = state.applyClearedPids(setOf(ObdPid.INTAKE_MAP, ObdPid.ENGINE_RPM))
        assertNull(subtracted.rpm)
        assertEquals(85, subtracted.coolantTempC)
        assertEquals(setOf(ObdPid.THROTTLE_POS), subtracted.unsupportedPids)

        // Explicit nextUnsupportedPids overrides directly
        val overridden = state.applyClearedPids(
            clearedPids = setOf(ObdPid.COOLANT_TEMP),
            clearBatteryVolts = true,
            nextUnsupportedPids = setOf(ObdPid.DIST_SINCE_DTC)
        )
        assertNull(overridden.coolantTempC)
        assertNull(overridden.batteryVolts)
        assertEquals(setOf(ObdPid.DIST_SINCE_DTC), overridden.unsupportedPids)
    }

    @Test
    fun applyFrameOutcome_replaysMultiFrameSessionAndEcuSleepClearPreservingBattery() {
        var state = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTING)
        val frames = listOf(
            Elm327SessionMachine.FrameOutcome(initializedNow = true, nextDelayMs = 350L),
            Elm327SessionMachine.FrameOutcome(batteryVolts = 14.3, nextDelayMs = 350L),
            Elm327SessionMachine.FrameOutcome(coolantTempC = 91, nextDelayMs = 350L),
            Elm327SessionMachine.FrameOutcome(rpm = 820, nextDelayMs = 350L),
            Elm327SessionMachine.FrameOutcome(milStatus = MilStatus(false, 0), nextDelayMs = 3000L),
            // ECU sleep clears all ECU PIDs while keeping adapter-local batteryVolts intact
            Elm327SessionMachine.FrameOutcome(clearedPids = ObdPid.entries.toSet(), nextDelayMs = 3000L)
        )
        for (f in frames) {
            state = state.applyFrameOutcome(f)
        }
        assertEquals(ObdConnectionStatus.CONNECTED, state.status)
        assertEquals(14.3, state.batteryVolts!!, 1e-6)
        assertNull(state.coolantTempC)
        assertNull(state.rpm)
        assertNull(state.milOn)
        assertNull(state.dtcCount)
        assertTrue(state.hasLiveReadings)
    }

    // -------------------------------------------------------------------------
    // 4. EngineThermalMonitor (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun classifyCoolant_coversAllFourZonesAndExactCutoffs() {
        assertNull(EngineThermalMonitor.classifyCoolant(null))
        assertEquals(CoolantThermalZone.COLD, EngineThermalMonitor.classifyCoolant(-40))
        assertEquals(CoolantThermalZone.COLD, EngineThermalMonitor.classifyCoolant(49))
        assertEquals(CoolantThermalZone.NORMAL, EngineThermalMonitor.classifyCoolant(50))
        assertEquals(CoolantThermalZone.NORMAL, EngineThermalMonitor.classifyCoolant(97))
        assertEquals(CoolantThermalZone.WARM, EngineThermalMonitor.classifyCoolant(98))
        assertEquals(CoolantThermalZone.WARM, EngineThermalMonitor.classifyCoolant(102))
        assertEquals(CoolantThermalZone.OVERHEAT, EngineThermalMonitor.classifyCoolant(103))
        assertEquals(CoolantThermalZone.OVERHEAT, EngineThermalMonitor.classifyCoolant(150))
    }

    @Test
    fun evaluateEmergencyAlert_enforcesExactThresholdsAcrossAllFourVariants() {
        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(true, 102, 14.2, engineRunning = true))
        assertEquals(
            EngineEmergencyAlert.OVERHEAT,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 103, 14.2, engineRunning = true)
        )

        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(true, 90, 15.2, engineRunning = true))
        assertEquals(
            EngineEmergencyAlert.VOLTAGE_HIGH,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 90, 15.21, engineRunning = true)
        )

        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(true, 90, 12.2, engineRunning = true))
        assertEquals(
            EngineEmergencyAlert.ALTERNATOR_LOW,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 90, 12.19, engineRunning = true)
        )

        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(true, 50, 11.8, engineRunning = false))
        assertEquals(
            EngineEmergencyAlert.BATTERY_LOW,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 50, 11.79, engineRunning = false)
        )
    }

    @Test
    fun evaluateEmergencyAlert_gatesOnLiveReadingsAndIgnoresNullOrNonFiniteVolts() {
        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(false, 120, 10.0, engineRunning = true))
        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(true, null, null, engineRunning = false))
        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(true, 90, Double.NaN, engineRunning = true))
        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(true, 90, Double.POSITIVE_INFINITY, engineRunning = true))
        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(true, 90, Double.NEGATIVE_INFINITY, engineRunning = false))

        // Overheat still triggers when live even with NaN battery voltage
        assertEquals(
            EngineEmergencyAlert.OVERHEAT,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 105, Double.NaN, engineRunning = false)
        )
    }

    @Test
    fun emergencyPriorityAndShouldShowAlert_enforceStrictHierarchy() {
        // OVERHEAT > VOLTAGE_HIGH > ALTERNATOR_LOW > BATTERY_LOW
        assertEquals(
            EngineEmergencyAlert.OVERHEAT,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 104, 16.0, engineRunning = true)
        )
        assertEquals(
            EngineEmergencyAlert.VOLTAGE_HIGH,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 95, 15.5, engineRunning = true)
        )
        assertEquals(
            EngineEmergencyAlert.ALTERNATOR_LOW,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 95, 11.2, engineRunning = true)
        )
        assertEquals(
            EngineEmergencyAlert.BATTERY_LOW,
            EngineThermalMonitor.evaluateEmergencyAlert(true, 95, 11.2, engineRunning = false)
        )

        assertFalse(EngineThermalMonitor.shouldShowAlert(null, null))
        assertTrue(EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.BATTERY_LOW, null))
        assertFalse(
            EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.BATTERY_LOW, EngineEmergencyAlert.BATTERY_LOW)
        )
        assertTrue(
            EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.ALTERNATOR_LOW, EngineEmergencyAlert.BATTERY_LOW)
        )
        assertTrue(
            EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.OVERHEAT, EngineEmergencyAlert.VOLTAGE_HIGH)
        )
        assertFalse(
            EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.VOLTAGE_HIGH, EngineEmergencyAlert.OVERHEAT)
        )
    }

    @Test
    fun formatAlertMessage_formatsAllVariantsWithPresentMissingAndNonFiniteMetrics() {
        assertEquals(
            "ПЕРЕГРЕВ ОЖ • 106°C",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.OVERHEAT, 106, 14.1)
        )
        assertEquals(
            "ПЕРЕГРЕВ ОЖ",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.OVERHEAT, null, 14.1)
        )
        assertEquals(
            "ПЕРЕЗАРЯД АКБ • 15.6V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, 90, 15.64)
        )
        assertEquals(
            "НЕТ ЗАРЯДА ГЕНЕРАТОРА • 11.9V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.ALTERNATOR_LOW, 90, 11.9)
        )
        assertEquals(
            "НИЗКИЙ ЗАРЯД АКБ • 11.4V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 20, 11.4)
        )
        assertEquals(
            "НИЗКИЙ ЗАРЯД АКБ",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 20, Double.NaN)
        )
    }

    // -------------------------------------------------------------------------
    // 5. EngineWarmupTracker (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun warmupTracker_firesExactlyOnceWhenCrossingColdToWarm() {
        val tracker = EngineWarmupTracker()
        assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)

        assertNull(tracker.onReading(true, 15))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        assertNull(tracker.onReading(true, 49))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        assertEquals(WarmupEvent.WarmedUp(50), tracker.onReading(true, 50))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)

        assertNull(tracker.onReading(true, 55))
        assertNull(tracker.onReading(true, 90))
    }

    @Test
    fun warmupTracker_enforcesWarmReconnectNoFalseFireAnd42CHysteresisRearm() {
        val tracker = EngineWarmupTracker()
        // First reading already >= 50°C -> NOTIFIED directly without firing
        assertNull(tracker.onReading(true, 50))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)

        // Exact re-arm boundary: 42°C stays NOTIFIED, 41°C re-arms ARMED_COLD
        assertNull(tracker.onReading(true, 42))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)

        assertNull(tracker.onReading(true, 41))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        // Crossing back >= 50°C fires WarmedUp
        assertEquals(WarmupEvent.WarmedUp(51), tracker.onReading(true, 51))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
    }

    @Test
    fun warmupTracker_ignoresDisconnectedOrNullReadingsAcrossAllStates() {
        val tracker = EngineWarmupTracker()
        assertNull(tracker.onReading(false, 20))
        assertNull(tracker.onReading(true, null))
        assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)

        assertNull(tracker.onReading(true, 30))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)
        assertNull(tracker.onReading(false, 60))
        assertNull(tracker.onReading(true, null))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        assertEquals(WarmupEvent.WarmedUp(52), tracker.onReading(true, 52))
        assertNull(tracker.onReading(false, 10))
        assertNull(tracker.onReading(true, null))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
    }

    @Test
    fun warmupTracker_resetRestoresUnknownAndPreventsFalseWarmReconnectTrigger() {
        val tracker = EngineWarmupTracker()
        tracker.onReading(true, 25)
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        tracker.reset()
        assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)

        // Reconnect while already warm -> NOTIFIED silently
        assertNull(tracker.onReading(true, 75))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)

        // Reset again and cold-start -> fires cleanly
        tracker.reset()
        assertNull(tracker.onReading(true, 10))
        assertEquals(WarmupEvent.WarmedUp(53), tracker.onReading(true, 53))
    }

    @Test
    fun warmupTracker_concurrentThreadsEmitExactlyOneWarmedUpPerCycle() {
        val tracker = EngineWarmupTracker()
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(5) { cycle ->
                tracker.reset()
                assertNull(tracker.onReading(true, 20))
                val ready = CountDownLatch(threads)
                val go = CountDownLatch(1)
                val done = CountDownLatch(threads)
                val fires = AtomicInteger(0)

                repeat(threads) { idx ->
                    pool.submit {
                        ready.countDown()
                        go.await(5, TimeUnit.SECONDS)
                        val ev = tracker.onReading(true, 50 + idx)
                        if (ev is WarmupEvent.WarmedUp) fires.incrementAndGet()
                        done.countDown()
                    }
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                go.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertEquals("Cycle $cycle must emit strictly 1 WarmedUp event", 1, fires.get())
                assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // 6. Overheat-Jump Suppression, Extreme/Zero Formatting & Mixed Stress
    // -------------------------------------------------------------------------

    @Test
    fun warmupTracker_suppressesWarmedUpOnOverheatJumpWhileTransitioningToNotified() {
        // Exact boundary 102°C (< OVERHEAT_COOLANT_C) still fires WarmedUp(102)
        val boundaryTracker = EngineWarmupTracker()
        assertNull(boundaryTracker.onReading(true, 25))
        assertEquals(WarmupEvent.WarmedUp(102), boundaryTracker.onReading(true, 102))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, boundaryTracker.state)

        // Jumping directly to overheat (103°C, 105°C, 150°C, Int.MAX_VALUE) transitions to NOTIFIED without chime
        for (overheatTemp in listOf(103, 105, 150, Int.MAX_VALUE)) {
            val tracker = EngineWarmupTracker()
            assertNull(tracker.onReading(true, 25))
            assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

            assertNull("Overheat jump $overheatTemp°C must suppress WarmedUp event", tracker.onReading(true, overheatTemp))
            assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
            assertNull(tracker.onReading(true, 88))

            // Cooling below 42°C re-arms cleanly for a subsequent normal warmup
            assertNull(tracker.onReading(true, 41))
            assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)
            assertEquals(WarmupEvent.WarmedUp(55), tracker.onReading(true, 55))
        }
    }

    @Test
    fun formatVoltsAndFormatAlertMessage_guardNonFiniteExtremeOverflowAndNegativeZero() {
        // Non-finite and scaling-overflow Doubles return empty string without throwing
        assertEquals("", ObdLiveState.formatVolts(Double.NaN))
        assertEquals("", ObdLiveState.formatVolts(Double.POSITIVE_INFINITY))
        assertEquals("", ObdLiveState.formatVolts(Double.NEGATIVE_INFINITY))
        assertEquals("", ObdLiveState.formatVolts(-Double.MAX_VALUE))
        assertEquals("", ObdLiveState.formatVolts(Double.MAX_VALUE))

        // Large negative finite Double (previously overflowed abs(Int.MIN_VALUE) -> "--214748364.-8V")
        val negHuge = ObdLiveState.formatVolts(-3e8)
        assertEquals("-300000000.0V", negHuge)
        assertFalse(negHuge.contains("--"))
        assertFalse(negHuge.contains(".-"))
        assertEquals("-300000000.0V", ObdLiveState(batteryVolts = -3e8).batteryText)

        // Saturated Long.MIN_VALUE guard (-1e20 * 10 saturates roundToLong to Long.MIN_VALUE)
        val satNeg = ObdLiveState.formatVolts(-1e20)
        assertTrue(satNeg.startsWith("-"))
        assertTrue(satNeg.endsWith("V"))
        assertFalse(satNeg.contains("--"))
        assertFalse(satNeg.contains(".-"))

        // formatAlertMessage normalizes sub-0.05 negative zero to "0.0V"
        assertEquals(
            "НИЗКИЙ ЗАРЯД АКБ • 0.0V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 80, -0.04)
        )
        assertEquals(
            "НИЗКИЙ ЗАРЯД АКБ • 0.0V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 80, -0.0)
        )
        assertEquals(
            "НИЗКИЙ ЗАРЯД АКБ • -0.1V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 80, -0.1)
        )
    }

    @Test
    fun warmupTracker_mixedOperation8ThreadStressNeverThrowsAndAlwaysEmitsValidWarmupRange() {
        val tracker = EngineWarmupTracker()
        val threads = 8
        val opsPerThread = 2_000
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val errors = AtomicInteger(0)
        val invalidTempEvents = AtomicInteger(0)

        try {
            repeat(threads) { tid ->
                pool.submit {
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS))
                        repeat(opsPerThread) { step ->
                            val ev = when ((tid + step) % 7) {
                                0 -> tracker.onReading(true, 20)
                                1 -> tracker.onReading(true, 41)
                                2 -> tracker.onReading(true, 55)
                                3 -> tracker.onReading(true, 105)
                                4 -> tracker.onReading(false, 80)
                                5 -> tracker.onReading(true, null)
                                else -> {
                                    tracker.reset()
                                    null
                                }
                            }
                            if (ev is WarmupEvent.WarmedUp &&
                                (ev.tempC < EngineThermalMonitor.WARMUP_THRESHOLD_C ||
                                    ev.tempC >= EngineThermalMonitor.OVERHEAT_COOLANT_C)
                            ) {
                                invalidTempEvents.incrementAndGet()
                            }
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertEquals("Mixed-operation stress must throw zero exceptions", 0, errors.get())
            assertEquals("Every WarmedUp event must satisfy 50 <= tempC < 103", 0, invalidTempEvents.get())
            assertTrue(tracker.state in EngineWarmupTracker.State.entries)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun applyFrameOutcome_emptyOrClearedOutcomeNeverPromotesSearchingOrConnectingToConnected() {
        val emptyOutcome = Elm327SessionMachine.FrameOutcome(initializedNow = false, nextDelayMs = 3_000L)
        val clearedOutcome = Elm327SessionMachine.FrameOutcome(
            initializedNow = false,
            clearBatteryVolts = true,
            clearedPids = setOf(ObdPid.COOLANT_TEMP, ObdPid.ENGINE_RPM),
            unsupportedPids = setOf(ObdPid.MIL_STATUS),
            nextDelayMs = 3_000L
        )

        for (initialStatus in listOf(ObdConnectionStatus.SEARCHING, ObdConnectionStatus.CONNECTING)) {
            val base = ObdLiveState(enabled = true, status = initialStatus)
            val afterEmpty = base.applyFrameOutcome(emptyOutcome)
            assertEquals(initialStatus, afterEmpty.status)
            assertFalse(afterEmpty.hasLiveReadings)

            val afterCleared = base.applyFrameOutcome(clearedOutcome)
            assertEquals(initialStatus, afterCleared.status)
            assertEquals(setOf(ObdPid.MIL_STATUS), afterCleared.unsupportedPids)
            assertFalse(afterCleared.hasLiveReadings)
        }
    }

    @Test
    fun extremeFiniteDoublesAndDefaultLocaleInvariance_formatConsistentlyAcrossObdLiveStateAndThermalMonitor() {
        val extremeVolts = listOf(Double.MAX_VALUE, -Double.MAX_VALUE, 1e308, -1e308)
        for (v in extremeVolts) {
            // ObdLiveState.batteryText must be null (never ""), preventing dangling spaces/prefixes and preserving RPM fallback
            val withCoolant = ObdLiveState(coolantTempC = 90, batteryVolts = v, rpm = 800)
            assertNull("batteryText must be null for extreme finite $v", withCoolant.batteryText)
            assertEquals("90°C", withCoolant.formatCompact(ultraNarrow = false))
            assertEquals("90°C", withCoolant.formatCompact(ultraNarrow = true))
            assertEquals("ОЖ 90°C", withCoolant.formatDetailed())

            val rpmFallback = ObdLiveState(batteryVolts = v, rpm = 800)
            assertNull(rpmFallback.batteryText)
            assertEquals("800 об", rpmFallback.formatCompact())
            assertEquals("800 об", rpmFallback.formatDetailed())

            val onlyExtreme = ObdLiveState(batteryVolts = v)
            assertEquals("", onlyExtreme.formatCompact())
            assertEquals("", onlyExtreme.formatDetailed())

            // EngineThermalMonitor.formatAlertMessage must omit overflow/extreme voltage instead of 311-char String.format
            for (alert in listOf(
                EngineEmergencyAlert.VOLTAGE_HIGH,
                EngineEmergencyAlert.ALTERNATOR_LOW,
                EngineEmergencyAlert.BATTERY_LOW
            )) {
                assertEquals(alert.titleRu, EngineThermalMonitor.formatAlertMessage(alert, 90, v))
            }
        }

        // Cap boundary at +/-999.9V vs +/-1000.0V
        assertEquals(
            "${EngineEmergencyAlert.VOLTAGE_HIGH.titleRu} • 999.9V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, 90, 999.9)
        )
        assertEquals(
            "${EngineEmergencyAlert.BATTERY_LOW.titleRu} • -999.9V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 90, -999.9)
        )
        assertEquals(
            EngineEmergencyAlert.VOLTAGE_HIGH.titleRu,
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, 90, 1000.0)
        )
        assertEquals(
            EngineEmergencyAlert.BATTERY_LOW.titleRu,
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 90, -1000.0)
        )

        // Exact -0.05 parity between ObdLiveState.formatVolts and EngineThermalMonitor.formatAlertMessage
        assertEquals("0.0V", ObdLiveState.formatVolts(-0.05))
        assertEquals(
            "${EngineEmergencyAlert.BATTERY_LOW.titleRu} • 0.0V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 80, -0.05)
        )

        // Non-US default locale (Locale.FRANCE uses ',' decimal separator) must never alter '.' output
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals(
                "${EngineEmergencyAlert.VOLTAGE_HIGH.titleRu} • 15.6V",
                EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, 90, 15.64)
            )
            assertEquals(
                "${EngineEmergencyAlert.ALTERNATOR_LOW.titleRu} • 11.9V",
                EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.ALTERNATOR_LOW, 90, 11.9)
            )
            assertEquals("14.2V", ObdLiveState.formatVolts(14.2))
            val frState = ObdLiveState(coolantTempC = 88, batteryVolts = 14.2)
            assertEquals("88° 14.2V", frState.formatCompact())
            assertEquals("ОЖ 88°C • АКБ 14.2V", frState.formatDetailed())
        } finally {
            Locale.setDefault(previousLocale)
        }
    }
}
