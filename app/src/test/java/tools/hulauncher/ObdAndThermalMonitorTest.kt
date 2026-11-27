package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.CoolantThermalZone
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.EngineWarmupTracker
import tools.hulauncher.domain.MilStatus
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.WarmupEvent
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SoftChimePlayer
import tools.hulauncher.service.TelemetryHub
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ObdAndThermalMonitorTest {

    private fun initSession(sm: Elm327SessionMachine) {
        for (cmd in Elm327Protocol.INIT_COMMANDS) {
            assertEquals(cmd, sm.nextRequest().command)
            val ev = sm.onIncomingAscii("OK\r>")
            assertTrue(ev is Elm327SessionMachine.IncomingEvent.Completed)
        }
        assertTrue(sm.isInitialized)
    }

    private fun acquireKwp2000(sm: Elm327SessionMachine, volts: String = "14.1V", coolantHex: String = "82") {
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("$volts\r>")
        val req = sm.nextRequest()
        assertEquals("0105", req.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, req.timeoutMs)
        val out = (sm.onIncomingAscii("41 05 $coolantHex\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNotNull(out.coolantTempC)
    }

    @Test
    fun coolantThermalZoneClassifiesAllBoundariesAccurately() {
        assertNull(EngineThermalMonitor.classifyCoolant(null))
        assertEquals(CoolantThermalZone.COLD, EngineThermalMonitor.classifyCoolant(-40))
        assertEquals(CoolantThermalZone.COLD, EngineThermalMonitor.classifyCoolant(-25))
        assertEquals(CoolantThermalZone.COLD, EngineThermalMonitor.classifyCoolant(0))
        assertEquals(CoolantThermalZone.COLD, EngineThermalMonitor.classifyCoolant(49))
        assertEquals(CoolantThermalZone.NORMAL, EngineThermalMonitor.classifyCoolant(50))
        assertEquals(CoolantThermalZone.NORMAL, EngineThermalMonitor.classifyCoolant(88))
        assertEquals(CoolantThermalZone.NORMAL, EngineThermalMonitor.classifyCoolant(97))
        assertEquals(CoolantThermalZone.WARM, EngineThermalMonitor.classifyCoolant(98))
        assertEquals(CoolantThermalZone.WARM, EngineThermalMonitor.classifyCoolant(102))
        assertEquals(CoolantThermalZone.OVERHEAT, EngineThermalMonitor.classifyCoolant(103))
        assertEquals(CoolantThermalZone.OVERHEAT, EngineThermalMonitor.classifyCoolant(115))
    }

    @Test
    fun engineWarmupTrackerFollowsOneShotStateMachineAndHysteresis() {
        val tracker = EngineWarmupTracker()
        assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)

        // Warm start / returning from Car Scanner at 85°C must NOT fire a false warmup event
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 85))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
        // Slight dip to 45°C (>= 42°C deadband) must NOT re-arm
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 45))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 55))

        // Cooling strictly below 42°C (<= 41°C) re-arms ARMED_COLD
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 42))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 41))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        // Disconnected / null reading preserves ARMED_COLD without firing
        assertNull(tracker.onReading(hasLiveReadings = false, coolantTempC = 60))
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = null))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        // Crossing 50°C fires one-shot WarmedUp event and transitions to NOTIFIED
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 49))
        val event = tracker.onReading(hasLiveReadings = true, coolantTempC = 50)
        assertEquals(WarmupEvent.WarmedUp(50), event)
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)

        // Subsequent warm readings do not re-fire
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 52))
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 90))

        // Cold start from reset() -> UNKNOWN -> ARMED_COLD -> WarmedUp(53)
        tracker.reset()
        assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = -18))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)
        assertEquals(WarmupEvent.WarmedUp(53), tracker.onReading(hasLiveReadings = true, coolantTempC = 53))
    }

    @Test
    fun emergencyAlertEvaluatesPriorityLiveGatingAndDismissal() {
        // Live-reading gating: disconnected OBD never produces an emergency alert
        assertNull(
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = false,
                coolantTempC = 112,
                batteryVolts = 16.0,
                engineRunning = true
            )
        )

        // Priority 1: OVERHEAT (>= 103°C) beats VOLTAGE_HIGH and ALTERNATOR_LOW
        assertEquals(
            EngineEmergencyAlert.OVERHEAT,
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 103,
                batteryVolts = 16.0,
                engineRunning = true
            )
        )
        assertEquals(
            EngineEmergencyAlert.OVERHEAT,
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 105,
                batteryVolts = 11.2,
                engineRunning = true
            )
        )

        // Priority 2: VOLTAGE_HIGH (> 15.2V) beats lower alerts; 15.2V is boundary normal
        assertNull(
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 95,
                batteryVolts = 15.2,
                engineRunning = true
            )
        )
        assertEquals(
            EngineEmergencyAlert.VOLTAGE_HIGH,
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 102,
                batteryVolts = 15.3,
                engineRunning = true
            )
        )

        // Priority 3: ALTERNATOR_LOW (< 12.2V while running) beats BATTERY_LOW (< 11.8V)
        assertNull(
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 90,
                batteryVolts = 12.2,
                engineRunning = true
            )
        )
        assertEquals(
            EngineEmergencyAlert.ALTERNATOR_LOW,
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 90,
                batteryVolts = 12.1,
                engineRunning = true
            )
        )
        assertEquals(
            EngineEmergencyAlert.ALTERNATOR_LOW,
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 90,
                batteryVolts = 11.5,
                engineRunning = true
            )
        )

        // Priority 4: BATTERY_LOW (< 11.8V when engine not running); 12.0V ACC resting is normal
        assertNull(
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = null,
                batteryVolts = 12.0,
                engineRunning = false
            )
        )
        assertNull(
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = null,
                batteryVolts = 11.8,
                engineRunning = false
            )
        )
        assertEquals(
            EngineEmergencyAlert.BATTERY_LOW,
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = null,
                batteryVolts = 11.7,
                engineRunning = false
            )
        )

        // Non-finite voltage never causes false alert
        assertNull(
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 85,
                batteryVolts = Double.NaN,
                engineRunning = true
            )
        )
        assertNull(
            EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = true,
                coolantTempC = 85,
                batteryVolts = Double.POSITIVE_INFINITY,
                engineRunning = true
            )
        )

        // Dismissal stays hidden for same or lower priority, re-surfaces on higher-priority fault
        assertFalse(EngineThermalMonitor.shouldShowAlert(null, null))
        assertTrue(EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.BATTERY_LOW, null))
        assertFalse(
            EngineThermalMonitor.shouldShowAlert(
                active = EngineEmergencyAlert.BATTERY_LOW,
                dismissed = EngineEmergencyAlert.BATTERY_LOW
            )
        )
        assertTrue(
            EngineThermalMonitor.shouldShowAlert(
                active = EngineEmergencyAlert.ALTERNATOR_LOW,
                dismissed = EngineEmergencyAlert.BATTERY_LOW
            )
        )
        assertTrue(
            EngineThermalMonitor.shouldShowAlert(
                active = EngineEmergencyAlert.OVERHEAT,
                dismissed = EngineEmergencyAlert.VOLTAGE_HIGH
            )
        )

        // Message formatting includes readings
        assertTrue(EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.OVERHEAT, 106, 14.0).contains("106°C"))
        assertTrue(EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.ALTERNATOR_LOW, 90, 11.9).contains("11.9V"))
    }

    @Test
    fun elm327ExtendedPidParsersAndAbnormalReadingContractWorkAccurately() {
        // 010C Engine RPM: (A * 256 + B) / 4, valid 0..16383
        assertEquals(750, Elm327Protocol.parseEngineRpm("41 0C 0B B8"))
        assertEquals(1726, Elm327Protocol.parseEngineRpm("410C1AF8"))
        assertEquals(875, Elm327Protocol.parseEngineRpm("7E8 04 41 0C 0D AC"))
        assertEquals(0, Elm327Protocol.parseEngineRpm("41 0C 00 00"))
        assertEquals(16383, Elm327Protocol.parseEngineRpm("41 0C FF FF"))
        assertEquals(800, Elm327Protocol.parseEngineRpm("NO DATA\r\n41 0C 0C 80"))
        assertNull("Truncated single-byte RPM must return null", Elm327Protocol.parseEngineRpm("41 0C 0B"))
        assertNull(Elm327Protocol.parseEngineRpm("NO DATA"))

        // 010F Intake Air Temperature: A - 40, valid -40..150
        assertEquals(-40, Elm327Protocol.parseIntakeTempC("41 0F 00"))
        assertEquals(0, Elm327Protocol.parseIntakeTempC("41 0F 28"))
        assertEquals(23, Elm327Protocol.parseIntakeTempC("41 0F 3F"))
        assertEquals(80, Elm327Protocol.parseIntakeTempC("410F78"))
        assertEquals(150, Elm327Protocol.parseIntakeTempC("41 0F BE"))
        assertNull("Out-of-range IAT (>150°C) must return null", Elm327Protocol.parseIntakeTempC("41 0F FF"))
        assertNull(Elm327Protocol.parseIntakeTempC("UNABLE TO CONNECT"))

        // 0101 MIL / DTC status: bit7 = milOn, bits0..6 = dtcCount
        assertEquals(MilStatus(milOn = false, dtcCount = 0), Elm327Protocol.parseMilStatus("41 01 00 07 65 00"))
        assertEquals(MilStatus(milOn = true, dtcCount = 2), Elm327Protocol.parseMilStatus("41 01 82 07 65 00"))
        assertEquals(MilStatus(milOn = false, dtcCount = 3), Elm327Protocol.parseMilStatus("410103076500"))
        assertEquals(MilStatus(milOn = true, dtcCount = 127), Elm327Protocol.parseMilStatus("7E8 06 41 01 FF 00 00 00"))
        assertNull(Elm327Protocol.parseMilStatus("41 01"))
        assertNull(Elm327Protocol.parseMilStatus("NO DATA"))

        // Backward-compatible 2-arg and engineRunning-aware 3-arg isAbnormalReading
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 12.0))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 12.0, engineRunning = true))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 12.2, engineRunning = true))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 11.7, engineRunning = false))
    }

    @Test
    fun elm327SessionMachineExtendsOnceForSplitChunkKwp2000Banners() {
        val sm = Elm327SessionMachine()
        initSession(sm)

        // Acquire KWP2000 first so steady-state 0105 uses 2.5s timeout
        acquireKwp2000(sm)
        // Complete acquired cycle 0 quickly
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        // Split-chunk "BUS " + "INIT: " across two 20B BLE packets on steady-state 0105 (M-1 fix!)
        val req = sm.nextRequest()
        assertEquals("0105", req.command)
        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, req.timeoutMs)
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("BUS "))
        assertEquals(
            "Assembled rxBuffer 'BUS INIT: ' must trigger ExtendTimeout once",
            Elm327SessionMachine.IncomingEvent.ExtendTimeout("0105", Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS),
            sm.onIncomingAscii("INIT: ")
        )
        assertEquals(
            "Subsequent dot stream must NOT repeatedly reset timeout",
            Elm327SessionMachine.IncomingEvent.Ignored,
            sm.onIncomingAscii("...")
        )
        assertEquals(
            Elm327SessionMachine.IncomingEvent.Ignored,
            sm.onIncomingAscii("...\r")
        )
        val completed = sm.onIncomingAscii("41 05 78\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(80, completed.outcome.coolantTempC)

        // Flag resets in nextRequest() so a later command can extend once on split "SEAR" + "CHING..."
        val rpmReq = sm.nextRequest()
        assertEquals("010C", rpmReq.command)
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("SEAR"))
        assertEquals(
            Elm327SessionMachine.IncomingEvent.ExtendTimeout("010C", Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS),
            sm.onIncomingAscii("CHING...\r")
        )
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("..."))
    }

    @Test
    fun elm327SessionMachineEnforcesAccSafeCadenceAndMaxOneSlowPiggyback() {
        val sm = Elm327SessionMachine()
        initSession(sm)

        // While !kwpProtocolAcquired (ACC mode): strictly [ATRV, 0105] across 3 cycles (no 010C/010F/0101)
        repeat(3) {
            assertEquals("ATRV", sm.nextRequest().command)
            sm.onIncomingAscii("12.4V\r>")
            val coolReq = sm.nextRequest()
            assertEquals("0105", coolReq.command)
            assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, coolReq.timeoutMs)
            sm.onIncomingAscii("NO DATA\r>")
        }

        // Engine starts -> 0105 acquires KWP2000
        acquireKwp2000(sm)

        fun runFullCycle(): List<String> {
            val cmds = mutableListOf<String>()
            while (true) {
                val cmd = sm.nextRequest().command
                cmds.add(cmd)
                val reply = when (cmd) {
                    "ATRV" -> "14.2V\r>"
                    "0105" -> "41 05 82\r>"
                    "010C" -> "41 0C 0B B8\r>"
                    "010F" -> "41 0F 3C\r>"
                    "0101" -> "41 01 00 07 65 00\r>"
                    else -> "NO DATA\r>"
                }
                val ev = sm.onIncomingAscii(reply) as Elm327SessionMachine.IncomingEvent.Completed
                if (ev.outcome.nextDelayMs == Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS) {
                    return cmds
                }
            }
        }

        // Verify exact schedule for acquired cycles 0..9:
        // c=0: 010F (c%4==0); c=1: 0101 (c%8==1); c=2,3: core+RPM; c=4: 010F; c=5,6,7: core+RPM; c=8: 010F; c=9: 0101
        val expectedByCycle = listOf(
            listOf("ATRV", "0105", "010C", "010F"), // 0
            listOf("ATRV", "0105", "010C", "0101"), // 1
            listOf("ATRV", "0105", "010C"),         // 2
            listOf("ATRV", "0105", "010C"),         // 3
            listOf("ATRV", "0105", "010C", "010F"), // 4
            listOf("ATRV", "0105", "010C"),         // 5
            listOf("ATRV", "0105", "010C"),         // 6
            listOf("ATRV", "0105", "010C"),         // 7
            listOf("ATRV", "0105", "010C", "010F"), // 8
            listOf("ATRV", "0105", "010C", "0101")  // 9
        )
        for ((idx, expected) in expectedByCycle.withIndex()) {
            val actual = runFullCycle()
            assertEquals("Unexpected poll queue on acquired cycle $idx", expected, actual)
            val slowCount = actual.count { it == "010F" || it == "0101" }
            assertTrue("At most one slow piggyback per cycle", slowCount <= 1)
        }
    }

    @Test
    fun optionalPidSoftDisablesAtThreeMissesAndReEnablesAfterEcuSleep() {
        val sm = Elm327SessionMachine()
        initSession(sm)
        acquireKwp2000(sm)

        // Cycle 0: 010C miss #1 (no clear yet), 010F valid
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        assertEquals("0105", sm.nextRequest().command)
        sm.onIncomingAscii("41 05 82\r>")
        assertEquals("010C", sm.nextRequest().command)
        val rpmMiss1 = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNull(rpmMiss1.rpm)
        assertFalse("1st RPM miss must not clear", rpmMiss1.clearRpm)
        assertEquals("010F", sm.nextRequest().command)
        val iatOk = (sm.onIncomingAscii("41 0F 3F\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(23, iatOk.intakeTempC)

        // Cycle 1: 010C miss #2 -> clears RPM, still enabled for 3rd check; 0101 valid
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        assertEquals("0105", sm.nextRequest().command)
        sm.onIncomingAscii("41 05 82\r>")
        assertEquals("010C", sm.nextRequest().command)
        val rpmMiss2 = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertTrue("2nd RPM miss must clear RPM", rpmMiss2.clearRpm)
        assertEquals("0101", sm.nextRequest().command)
        val milOk = (sm.onIncomingAscii("41 01 81 00 00 00\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(MilStatus(milOn = true, dtcCount = 1), milOk.milStatus)

        // Cycle 2: 010C miss #3 -> session-disabled without resetting KWP2000!
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        val steadyCool = sm.nextRequest()
        assertEquals("0105", steadyCool.command)
        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, steadyCool.timeoutMs)
        sm.onIncomingAscii("41 05 82\r>")
        assertEquals("010C", sm.nextRequest().command)
        val rpmMiss3 = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertTrue(rpmMiss3.clearRpm)

        // Cycle 3: 010C is skipped; 0105 still stays steady-state KWP2000!
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        val stillSteadyCool = sm.nextRequest()
        assertEquals("0105", stillSteadyCool.command)
        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, stillSteadyCool.timeoutMs)
        val coolEnd = (sm.onIncomingAscii("41 05 82\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, coolEnd.nextDelayMs)
        assertEquals("Next request after disabled 010C must wrap back to ATRV", "ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("12.4V\r>")

        // Now ECU sleeps: 0105 misses twice -> clears coolant+RPM+IAT+MIL and re-enables optional probes
        assertEquals("0105", sm.nextRequest().command)
        val coolMiss1 = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertFalse(coolMiss1.clearCoolantTemp)
        assertFalse(coolMiss1.clearRpm)

        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("12.3V\r>")
        assertEquals("0105", sm.nextRequest().command)
        val coolMiss2 = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertTrue("2nd 0105 miss clears coolant", coolMiss2.clearCoolantTemp)
        assertTrue("2nd 0105 miss clears RPM", coolMiss2.clearRpm)
        assertTrue("2nd 0105 miss clears IAT", coolMiss2.clearIntakeTemp)
        assertTrue("2nd 0105 miss clears MIL", coolMiss2.clearMilStatus)

        // ECU wakes back up: 0105 has re-armed 10s KWP window AND 010C is re-enabled!
        acquireKwp2000(sm)
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.2V\r>")
        assertEquals("0105", sm.nextRequest().command)
        sm.onIncomingAscii("41 05 70\r>")
        assertEquals("010C must be re-enabled after ECU wake-up", "010C", sm.nextRequest().command)
        val rpmRecovered = (sm.onIncomingAscii("41 0C 0C 80\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(800, rpmRecovered.rpm)
    }

    @Test
    fun slowOptionalPidsSoftDisableIndependentlyAndCoolantTimeoutClearsAllEcuMetrics() {
        val sm = Elm327SessionMachine()
        initSession(sm)
        acquireKwp2000(sm)

        var iatPollCount = 0
        var milPollCount = 0
        var iatClearedOnSecondMiss = false
        var milClearedOnSecondMiss = false

        // Run 26 acquired cycles where 010F and 0101 always reply NO DATA while 0105 and 010C stay healthy
        repeat(26) {
            while (true) {
                val req = sm.nextRequest()
                val ev = when (req.command) {
                    "ATRV" -> sm.onIncomingAscii("14.1V\r>")
                    "0105" -> {
                        assertEquals(
                            "Unsupported 010F/0101 must never reset KWP2000",
                            Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS,
                            req.timeoutMs
                        )
                        sm.onIncomingAscii("41 05 82\r>")
                    }
                    "010C" -> sm.onIncomingAscii("41 0C 0C 80\r>")
                    "010F" -> {
                        iatPollCount++
                        val out = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
                        if (iatPollCount == 1) assertFalse(out.clearIntakeTemp)
                        if (iatPollCount == 2) iatClearedOnSecondMiss = out.clearIntakeTemp
                        Elm327SessionMachine.IncomingEvent.Completed(out)
                    }
                    "0101" -> {
                        milPollCount++
                        val out = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
                        if (milPollCount == 1) assertFalse(out.clearMilStatus)
                        if (milPollCount == 2) milClearedOnSecondMiss = out.clearMilStatus
                        Elm327SessionMachine.IncomingEvent.Completed(out)
                    }
                    else -> error("Unexpected command ${req.command}")
                } as Elm327SessionMachine.IncomingEvent.Completed
                if (ev.outcome.nextDelayMs == Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS) break
            }
        }

        assertEquals("010F must disable after exactly 3 misses", 3, iatPollCount)
        assertEquals("0101 must disable after exactly 3 misses", 3, milPollCount)
        assertTrue("010F must clear IAT on 2nd miss", iatClearedOnSecondMiss)
        assertTrue("0101 must clear MIL on 2nd miss", milClearedOnSecondMiss)

        // Two consecutive 0105 timeouts clear coolant + RPM + IAT + MIL and re-arm 10s KWP window
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("12.4V\r>")
        assertEquals("0105", sm.nextRequest().command)
        val to1 = sm.onCommandTimeout("0105")!!
        assertFalse(to1.clearCoolantTemp)
        assertFalse(to1.needsReconnect)

        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("12.3V\r>")
        assertEquals("0105", sm.nextRequest().command)
        val to2 = sm.onCommandTimeout("0105")!!
        assertTrue(to2.clearCoolantTemp)
        assertTrue(to2.clearRpm)
        assertTrue(to2.clearIntakeTemp)
        assertTrue(to2.clearMilStatus)
        assertFalse(to2.needsReconnect)
    }

    @Test
    fun obdLiveStateEngineRunningAndTelemetryHubSmartMotoHoursWorkWithoutCatchUpJump() {
        // Disconnected OBD -> null moto-hours signal (fallback to ignition-on timer)
        val disconnected = ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING, rpm = 900, batteryVolts = 14.2)
        assertFalse(disconnected.isEngineRunning)
        assertNull(disconnected.engineRunningForMotoHours)

        // Connected ACC-only (12.4V, rpm null or 0 or 300) -> false (pauses moto-hours)
        val accOnly = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = null, batteryVolts = 12.4, rpm = 0)
        assertTrue(accOnly.hasLiveReadings)
        assertFalse(accOnly.isEngineRunning)
        assertEquals(false, accOnly.engineRunningForMotoHours)

        val boundaryRpm = accOnly.copy(rpm = 300)
        assertFalse("RPM=300 must not count as running (> 300)", boundaryRpm.isEngineRunning)
        assertTrue("RPM=301 must count as running", accOnly.copy(rpm = 301).isEngineRunning)

        // Dead alternator while running (RPM=850, 11.9V) -> engine running AND battery alerting!
        val deadAlt = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 85, batteryVolts = 11.9, rpm = 850)
        assertTrue(deadAlt.isEngineRunning)
        assertEquals(true, deadAlt.engineRunningForMotoHours)
        assertTrue(deadAlt.isBatteryAlerting)
        assertTrue(deadAlt.isAlerting)

        // Voltage-only running fallback (RPM unsupported/null, >= 13.3V)
        val voltRunning = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 80, batteryVolts = 13.3, rpm = null)
        assertTrue(voltRunning.isEngineRunning)
        assertEquals(true, voltRunning.engineRunningForMotoHours)

        // RPM-only live reading still formats cleanly (never returns blank when hasLiveReadings == true)
        val rpmOnly = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = null, batteryVolts = null, rpm = 850)
        assertTrue(rpmOnly.hasLiveReadings)
        assertEquals("850 об", rpmOnly.formatCompact(ultraNarrow = false))
        assertEquals("850 об", rpmOnly.formatCompact(ultraNarrow = true))
        assertEquals("850 об", rpmOnly.formatDetailed())

        // TelemetryHub smart moto-hours: null -> counts, true -> counts, false (ACC) -> pauses with zero catch-up jump
        var engineState: Boolean? = null
        val hub = TelemetryHub(
            initialLifetimeEngineSec = 100L,
            engineRunningProvider = { engineState }
        )
        // Seed baseline at t=10s
        hub.checkSignalFreshness(monotonicMs = 10_000L)
        assertEquals(100L, hub.state.value.lifetimeEngineSec)

        // Provider = null (OBD off/disconnected): 10s passes -> +10s
        hub.checkSignalFreshness(monotonicMs = 20_000L)
        assertEquals(110L, hub.state.value.lifetimeEngineSec)

        // Provider = true (engine running): 10s passes -> +10s
        engineState = true
        hub.checkSignalFreshness(monotonicMs = 30_000L)
        assertEquals(120L, hub.state.value.lifetimeEngineSec)

        // Provider = false (ACC-only parking for 25s across ticks): moto-hours MUST stay frozen at 120s
        engineState = false
        hub.checkSignalFreshness(monotonicMs = 40_000L)
        hub.checkSignalFreshness(monotonicMs = 50_000L)
        hub.checkSignalFreshness(monotonicMs = 55_000L)
        assertEquals("ACC-only parking must pause moto-hours", 120L, hub.state.value.lifetimeEngineSec)

        // Engine restarts (provider = true): next 5s tick adds ONLY 5s (NO 30s catch-up jump!)
        engineState = true
        hub.checkSignalFreshness(monotonicMs = 60_000L)
        assertEquals("Resuming after ACC pause must add only elapsed running delta without catch-up jump", 125L, hub.state.value.lifetimeEngineSec)
    }

    @Test
    fun softChimePlayerReleaseIsIdempotentAndSafeOnJvm() {
        val player = SoftChimePlayer()
        player.release()
        player.release()
        // Calling playWarmupChime after release is a clean no-op
        player.playWarmupChime()
    }

    @Test
    fun elm327NewMode01ParsersHandleValidMultiLineNegativeAndBoundsCleanly() {
        // 010D Vehicle Speed: A (0..255 km/h)
        assertEquals(0, Elm327Protocol.parseVehicleSpeedKmh("41 0D 00"))
        assertEquals(60, Elm327Protocol.parseVehicleSpeedKmh("41 0D 3C"))
        assertEquals(120, Elm327Protocol.parseVehicleSpeedKmh("410D78"))
        assertEquals(80, Elm327Protocol.parseVehicleSpeedKmh("7E8 03 41 0D 50"))
        assertEquals(42, Elm327Protocol.parseVehicleSpeedKmh("NO DATA\r\n41 0D 2A"))
        assertEquals(255, Elm327Protocol.parseVehicleSpeedKmh("41 0D FF"))
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("41 0D"))
        assertNull(Elm327Protocol.parseVehicleSpeedKmh("NO DATA"))
        assertNull("Cross-byte match must be rejected", Elm327Protocol.parseVehicleSpeedKmh("7E8 04 10 D5"))

        // 0104 Calculated Engine Load: round(A * 100 / 255) (0..100%)
        assertEquals(0, Elm327Protocol.parseEngineLoadPct("41 04 00"))
        assertEquals(20, Elm327Protocol.parseEngineLoadPct("410433"))
        assertEquals(50, Elm327Protocol.parseEngineLoadPct("41 04 80"))
        assertEquals(100, Elm327Protocol.parseEngineLoadPct("41 04 FF"))
        assertEquals(35, Elm327Protocol.parseEngineLoadPct("SEARCHING...\r\n7E8 03 41 04 59"))
        assertNull(Elm327Protocol.parseEngineLoadPct("41 04"))
        assertNull(Elm327Protocol.parseEngineLoadPct("ERROR"))

        // 0111 Throttle Position: round(A * 100 / 255) (0..100%)
        assertEquals(0, Elm327Protocol.parseThrottlePosPct("41 11 00"))
        assertEquals(15, Elm327Protocol.parseThrottlePosPct("41 11 26"))
        assertEquals(50, Elm327Protocol.parseThrottlePosPct("411180"))
        assertEquals(100, Elm327Protocol.parseThrottlePosPct("41 11 FF"))
        assertEquals(25, Elm327Protocol.parseThrottlePosPct("NO DATA\r\n41 11 40"))
        assertNull(Elm327Protocol.parseThrottlePosPct("UNABLE TO CONNECT"))

        // 010B Intake Manifold Absolute Pressure: A (0..255 kPa)
        assertEquals(0, Elm327Protocol.parseIntakeMapKpa("41 0B 00"))
        assertEquals(32, Elm327Protocol.parseIntakeMapKpa("41 0B 20"))
        assertEquals(100, Elm327Protocol.parseIntakeMapKpa("410B64"))
        assertEquals(33, Elm327Protocol.parseIntakeMapKpa("7E8 03 41 0B 21"))
        assertEquals(255, Elm327Protocol.parseIntakeMapKpa("41 0B FF"))
        assertNull(Elm327Protocol.parseIntakeMapKpa("41 0B"))
        assertNull(Elm327Protocol.parseIntakeMapKpa("?"))

        // 010E Timing Advance: (A / 2.0) - 64.0 (-64.0..63.5 deg)
        assertEquals(-64.0, Elm327Protocol.parseTimingAdvanceDeg("41 0E 00")!!, 0.001)
        assertEquals(-10.0, Elm327Protocol.parseTimingAdvanceDeg("41 0E 6C")!!, 0.001)
        val zeroTiming = Elm327Protocol.parseTimingAdvanceDeg("41 0E 80")!!
        assertEquals(0, java.lang.Double.compare(0.0, zeroTiming))
        assertEquals(10.0, Elm327Protocol.parseTimingAdvanceDeg("410E94")!!, 0.001)
        assertEquals(10.5, Elm327Protocol.parseTimingAdvanceDeg("NO DATA\r\n7E8 03 41 0E 95")!!, 0.001)
        assertEquals(63.5, Elm327Protocol.parseTimingAdvanceDeg("41 0E FF")!!, 0.001)
        assertNull(Elm327Protocol.parseTimingAdvanceDeg("41 0E"))
        assertNull(Elm327Protocol.parseTimingAdvanceDeg("NO DATA"))

        // 0106 Short Term Fuel Trim Bank 1: ((A - 128) * 100 / 128) rounded to 0.1 (-100.0..99.2%)
        assertEquals(-100.0, Elm327Protocol.parseShortFuelTrimPct("41 06 00")!!, 0.001)
        assertEquals(-3.1, Elm327Protocol.parseShortFuelTrimPct("41 06 7C")!!, 0.001)
        val zeroStft = Elm327Protocol.parseShortFuelTrimPct("41 06 80")!!
        assertEquals(0, java.lang.Double.compare(0.0, zeroStft))
        assertEquals(3.1, Elm327Protocol.parseShortFuelTrimPct("410684")!!, 0.001)
        assertEquals(7.8, Elm327Protocol.parseShortFuelTrimPct("NO DATA\r\n41 06 8A")!!, 0.001)
        assertEquals(99.2, Elm327Protocol.parseShortFuelTrimPct("41 06 FF")!!, 0.001)
        assertNull(Elm327Protocol.parseShortFuelTrimPct("41 06"))
        assertNull(Elm327Protocol.parseShortFuelTrimPct("STOPPED"))

        // 0131 Distance Traveled Since Codes Cleared: (A * 256 + B) (0..65535 km)
        assertEquals(0, Elm327Protocol.parseDistSinceDtcKm("41 31 00 00"))
        assertEquals(500, Elm327Protocol.parseDistSinceDtcKm("41 31 01 F4"))
        assertEquals(10_000, Elm327Protocol.parseDistSinceDtcKm("41312710"))
        assertEquals(1_234, Elm327Protocol.parseDistSinceDtcKm("7E8 04 41 31 04 D2"))
        assertEquals(65_535, Elm327Protocol.parseDistSinceDtcKm("41 31 FF FF"))
        assertEquals(256, Elm327Protocol.parseDistSinceDtcKm("NO DATA\r\n41 31 01 00"))
        assertNull("Truncated single-byte 0131 must return null", Elm327Protocol.parseDistSinceDtcKm("41 31 01"))
        assertNull(Elm327Protocol.parseDistSinceDtcKm("NO DATA"))
    }

    @Test
    fun elm327SessionMachineDemandDrivenFastCapSlowScheduleAndDynamicSwapWorkCleanly() {
        val allOptional = ObdPid.entries.filter { it != ObdPid.COOLANT_TEMP }.toSet()
        val sm = Elm327SessionMachine(initialDemandedPids = allOptional)
        initSession(sm)

        // ACC mode (before KWP lock): strictly [ATRV, 0105] with 3s interval even though VEHICLE_SPEED is demanded
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("12.4V\r>")
        assertEquals("0105", sm.nextRequest().command)
        val accMiss = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, accMiss.nextDelayMs)

        // Acquire KWP2000: driving PIDs active -> 1s driving interval
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.2V\r>")
        val firstCool = sm.nextRequest()
        assertEquals("0105", firstCool.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, firstCool.timeoutMs)
        val acquiredOut = (sm.onIncomingAscii("41 05 82\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS, acquiredOut.nextDelayMs)

        fun runCycleAndCollect(): Pair<List<String>, Long> {
            val cmds = mutableListOf<String>()
            while (true) {
                val cmd = sm.nextRequest().command
                cmds.add(cmd)
                val reply = when (cmd) {
                    "ATRV" -> "14.2V\r>"
                    "0105" -> "41 05 82\r>"
                    "010C" -> "41 0C 0C 80\r>"
                    "010D" -> "41 0D 3C\r>"
                    "0111" -> "41 11 40\r>"
                    "0104" -> "41 04 59\r>"
                    "010B" -> "41 0B 22\r>"
                    "010E" -> "41 0E 94\r>"
                    "010F" -> "41 0F 3F\r>"
                    "0101" -> "41 01 00 07 65 00\r>"
                    "0106" -> "41 06 84\r>"
                    "0131" -> "41 31 04 D2\r>"
                    else -> "NO DATA\r>"
                }
                val out = (sm.onIncomingAscii(reply) as Elm327SessionMachine.IncomingEvent.Completed).outcome
                if (out.nextDelayMs != Elm327SessionMachine.INTER_PID_DELAY_MS) {
                    return cmds to out.nextDelayMs
                }
            }
        }

        // All 6 fast + all 4 slow demanded:
        // - Strictly 3 fast PIDs/cycle: VEHICLE_SPEED & ENGINE_RPM every cycle + 1 round-robin overflow (0111,0104,010B,010E)
        // - Strictly max 1 slow piggyback/cycle: c=0:010F, c=1:0101, c=2:0106, c=3:0131, c=4:010F, c=5:none, c=6:0106, c=7:none
        val expectedQueues = listOf(
            listOf("ATRV", "0105", "010D", "010C", "0111", "010F"), // c=0
            listOf("ATRV", "0105", "010D", "010C", "0104", "0101"), // c=1
            listOf("ATRV", "0105", "010D", "010C", "010B", "0106"), // c=2
            listOf("ATRV", "0105", "010D", "010C", "010E", "0131"), // c=3
            listOf("ATRV", "0105", "010D", "010C", "0111", "010F"), // c=4
            listOf("ATRV", "0105", "010D", "010C", "0104"),         // c=5
            listOf("ATRV", "0105", "010D", "010C", "010B", "0106"), // c=6
            listOf("ATRV", "0105", "010D", "010C", "010E")          // c=7
        )
        for ((idx, expected) in expectedQueues.withIndex()) {
            val (actual, delay) = runCycleAndCollect()
            assertEquals("Cycle $idx queue mismatch", expected, actual)
            assertEquals(Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS, delay)
        }

        // Dynamic setDemandedPids: drop driving PIDs (010D/0111) -> interval drops to 3s without KWP reset!
        val removed = sm.setDemandedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP, ObdPid.TIMING_ADVANCE))
        assertTrue(ObdPid.VEHICLE_SPEED in removed)
        assertTrue(ObdPid.THROTTLE_POS in removed)
        assertTrue(ObdPid.DIST_SINCE_DTC in removed)
        assertFalse(ObdPid.ENGINE_RPM in removed)

        // Next 0105 still uses steady-state 2.5s timeout (zero KWP reset) and cycle returns 3s idle interval
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        val steadyCool = sm.nextRequest()
        assertEquals("0105", steadyCool.command)
        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, steadyCool.timeoutMs)
        sm.onIncomingAscii("41 05 82\r>")
        assertEquals("010C", sm.nextRequest().command)
        sm.onIncomingAscii("41 0C 0C 80\r>")
        assertEquals("010B", sm.nextRequest().command)
        sm.onIncomingAscii("41 0B 20\r>")
        assertEquals("010E", sm.nextRequest().command)
        val idleEnd = (sm.onIncomingAscii("41 0E 94\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, idleEnd.nextDelayMs)

        // Adding newly demanded slow PID (DIST_SINCE_DTC) on an open slot triggers immediate first-probe!
        assertEquals(
            setOf(ObdPid.INTAKE_MAP, ObdPid.TIMING_ADVANCE),
            sm.setDemandedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.DIST_SINCE_DTC))
        )
        val (probeCmds, probeDelay) = runCycleAndCollect()
        assertEquals(listOf("ATRV", "0105", "010C", "0131"), probeCmds)
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, probeDelay)

        // Late in-flight response for a PID removed mid-flight is safely discarded (no phantom value)
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        assertEquals("0105", sm.nextRequest().command)
        sm.onIncomingAscii("41 05 82\r>")
        assertEquals("010C", sm.nextRequest().command)
        val removedMidFlight = sm.setDemandedPids(emptySet())
        assertEquals(setOf(ObdPid.ENGINE_RPM, ObdPid.DIST_SINCE_DTC), removedMidFlight)
        val lateRpm = (sm.onIncomingAscii("41 0C 0C 80\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNull("Late response for removed PID must not emit a value", lateRpm.rpm)
    }

    @Test
    fun unsupportedNewPidSoftDisablesInLiveStateAndCoolantSleepClearsAllElevenPids() {
        val sm = Elm327SessionMachine(
            initialDemandedPids = setOf(ObdPid.VEHICLE_SPEED, ObdPid.THROTTLE_POS, ObdPid.DIST_SINCE_DTC)
        )
        initSession(sm)
        acquireKwp2000(sm)

        var live = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)

        // Populate speed & throttle while 0131 misses 3 times (e.g. older Sirius D42 firmware)
        var distMissCount = 0
        var clearedOnSecond = false
        repeat(15) {
            while (true) {
                val req = sm.nextRequest()
                val reply = when (req.command) {
                    "ATRV" -> "14.1V\r>"
                    "0105" -> {
                        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, req.timeoutMs)
                        "41 05 82\r>"
                    }
                    "010D" -> "41 0D 46\r>"
                    "0111" -> "41 11 33\r>"
                    "0131" -> {
                        distMissCount++
                        "NO DATA\r>"
                    }
                    else -> error("Unexpected command ${req.command}")
                }
                val out = (sm.onIncomingAscii(reply) as Elm327SessionMachine.IncomingEvent.Completed).outcome
                if (req.command == "0131" && distMissCount == 2) {
                    clearedOnSecond = ObdPid.DIST_SINCE_DTC in out.clearedPids
                }
                live = live.applyFrameOutcome(out)
                if (out.nextDelayMs != Elm327SessionMachine.INTER_PID_DELAY_MS) break
            }
        }

        assertEquals("0131 must soft-disable after exactly 3 misses", 3, distMissCount)
        assertTrue("0131 must clear stale value on 2nd miss", clearedOnSecond)
        assertTrue(ObdPid.DIST_SINCE_DTC in live.unsupportedPids)
        assertEquals(70, live.speedKmh)
        assertEquals(20, live.throttlePct)
        assertEquals(90, live.coolantTempC)

        // 0105 misses twice (ECU sleep) -> clears ALL ECU readings (including speed/throttle) & clears unsupportedPids
        assertEquals("ATRV", sm.nextRequest().command)
        live = live.applyFrameOutcome((sm.onIncomingAscii("12.4V\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome)
        assertEquals("0105", sm.nextRequest().command)
        live = live.applyFrameOutcome((sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome)
        assertEquals(70, live.speedKmh)

        assertEquals("ATRV", sm.nextRequest().command)
        live = live.applyFrameOutcome((sm.onIncomingAscii("12.3V\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome)
        assertEquals("0105", sm.nextRequest().command)
        val sleepOut = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        live = live.applyFrameOutcome(sleepOut)
        assertNull(live.coolantTempC)
        assertNull(live.speedKmh)
        assertNull(live.throttlePct)
        assertEquals(12.3, live.batteryVolts!!, 0.01)
        assertTrue("ECU sleep must reset unsupportedPids so probes re-enable on wake", live.unsupportedPids.isEmpty())

        // applyClearedPids removes specific PIDs without touching unaffected values
        val populated = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 88,
            speedKmh = 65,
            timingAdvanceDeg = 12.5,
            shortFuelTrimPct = -2.3,
            unsupportedPids = setOf(ObdPid.DIST_SINCE_DTC, ObdPid.INTAKE_MAP)
        )
        val afterPartialClear = populated.applyClearedPids(setOf(ObdPid.VEHICLE_SPEED, ObdPid.DIST_SINCE_DTC))
        assertEquals(88, afterPartialClear.coolantTempC)
        assertNull(afterPartialClear.speedKmh)
        assertEquals(12.5, afterPartialClear.timingAdvanceDeg!!, 0.001)
        assertEquals(setOf(ObdPid.INTAKE_MAP), afterPartialClear.unsupportedPids)
    }

    @Test
    fun elm327MatchObdDeviceNameCoversAll8TokensCaseInsensitiveAndTruncation() {
        val allTokenNames = listOf(
            "obd-ii adapter",
            "elm327 mini",
            "vgate iCar",
            "vLink MC+",
            "viecar 4.0",
            "konnwei kw902",
            "Carista BLE",
            "veepeak obdcheck"
        )
        for (raw in allTokenNames) {
            assertEquals(raw, Elm327Protocol.matchObdDeviceName(raw))
        }
        assertNull(Elm327Protocol.matchObdDeviceName(""))
        assertNull(Elm327Protocol.matchObdDeviceName("   \t\r\n "))
        // Token placed strictly past the 64-char scan cap must be ignored
        assertNull(Elm327Protocol.matchObdDeviceName("A".repeat(65) + "OBD"))
        // Output display name truncates cleanly at 32 chars and collapses control chars
        val longName = Elm327Protocol.matchObdDeviceName("VEEPEAK\t\n" + "X".repeat(50))
        assertNotNull(longName)
        assertEquals(32, longName!!.length)
        assertTrue(longName.startsWith("VEEPEAK X"))
    }

    @Test
    fun elm327StandardSigServiceAndBoundedAsciiChunkEdgeCases() {
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("00001800-0000-1000-8000-00805f9b34fb"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("00001801-0000-1000-8000-00805f9b34fb"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("0000180a-0000-1000-8000-00805f9b34fb"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("0000180f-0000-1000-8000-00805f9b34fb"))
        // Caller normalizes to lowercase; uppercase UUID does not match lowercase prefix list
        assertFalse(Elm327Protocol.isStandardBluetoothSigService("0000180A-0000-1000-8000-00805f9b34fb"))
        assertFalse(Elm327Protocol.isStandardBluetoothSigService("0000ffe0-0000-1000-8000-00805f9b34fb"))
        assertFalse(Elm327Protocol.isStandardBluetoothSigService(""))

        assertEquals("", Elm327Protocol.decodeBoundedAsciiChunk(ByteArray(0)))
        val exact512 = ByteArray(Elm327Protocol.MAX_RX_BUFFER_CHARS) { 'A'.code.toByte() }
        assertEquals("A".repeat(512), Elm327Protocol.decodeBoundedAsciiChunk(exact512))
        val over512 = ByteArray(600) { idx -> if (idx < 88) 'A'.code.toByte() else 'B'.code.toByte() }
        assertEquals("B".repeat(512), Elm327Protocol.decodeBoundedAsciiChunk(over512))
    }

    @Test
    fun elm327AppendAndExtractFrameHandlesMultiFrameConsecutivePromptsAndOverflowReset() {
        val rx = StringBuilder()
        // Multi-frame single chunk extracts first frame and leaves second queued in buffer
        assertEquals("OK\r", Elm327Protocol.appendAndExtractFrame(rx, "OK\r>41 05 82\r>"))
        assertEquals("41 05 82\r", Elm327Protocol.appendAndExtractFrame(rx, ""))
        assertNull(Elm327Protocol.appendAndExtractFrame(rx, ""))

        // Consecutive empty prompts skipped cleanly
        assertNull(Elm327Protocol.appendAndExtractFrame(rx, ">>>"))
        assertEquals("41 05 82", Elm327Protocol.appendAndExtractFrame(rx, ">>>41 05 82>"))

        // Single chunk > 512 keeps tail and extracts prompt-terminated frame
        val hugeChunk = "Z".repeat(600) + "41 05 82>"
        val tailFrame = Elm327Protocol.appendAndExtractFrame(rx, hugeChunk)
        assertNotNull(tailFrame)
        assertTrue(tailFrame!!.endsWith("41 05 82"))

        // Pre-full buffer (>= 512) clears before appending new chunk
        val preFull = StringBuilder("Q".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS))
        assertEquals("OK", Elm327Protocol.appendAndExtractFrame(preFull, "OK>"))
    }

    @Test
    fun elm327ParseBatteryVoltageExactBoundariesPrecedenceAndLengthCap() {
        assertNull(Elm327Protocol.parseBatteryVoltage(""))
        assertNull(Elm327Protocol.parseBatteryVoltage("   "))
        assertNull(Elm327Protocol.parseBatteryVoltage("5.9V"))
        assertEquals(6.0, Elm327Protocol.parseBatteryVoltage("6.0V")!!, 0.001)
        assertEquals(18.5, Elm327Protocol.parseBatteryVoltage("18.5V")!!, 0.001)
        assertNull(Elm327Protocol.parseBatteryVoltage("18.6V"))
        // Unitless value works and comma decimal works
        assertEquals(13.8, Elm327Protocol.parseBatteryVoltage("13.8")!!, 0.001)
        assertEquals(13.8, Elm327Protocol.parseBatteryVoltage("13,8")!!, 0.001)
        // Value carrying 'V' unit takes precedence over a later plain number
        assertEquals(14.1, Elm327Protocol.parseBatteryVoltage("14.1V\r12.0")!!, 0.001)
        // Input past MAX_RX_BUFFER_CHARS is ignored
        assertNull(Elm327Protocol.parseBatteryVoltage(" ".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS) + "14.2V"))
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("14.2V" + " ".repeat(600))!!, 0.001)
    }

    @Test
    fun elm327Mode01CompactCanHeaderCaseAndInvalidByteEdgeCases() {
        // Compact 11-bit CAN response header 7E8 (idx == 5) accepted; non-7E odd alignment rejected
        assertEquals(90, Elm327Protocol.parseCoolantTempC("7E803410582"))
        assertEquals(90, Elm327Protocol.parseCoolantTempC("7e803410582"))
        assertNull(Elm327Protocol.parseCoolantTempC("AB123410582"))

        // Lowercase hex spaced response
        assertEquals(750, Elm327Protocol.parseEngineRpm("41 0c 0b b8"))
        // Non-hex byte halts payload assembly instead of skipping garbage
        assertNull(Elm327Protocol.parseEngineRpm("41 0C 0B ZZ"))
        assertNull(Elm327Protocol.parseEngineRpm("41 0C 0B ZZ B8"))

        // Coolant > 150°C rejected; exact 150°C (0xBE) accepted
        assertNull(Elm327Protocol.parseCoolantTempC("41 05 FF"))
        assertEquals(150, Elm327Protocol.parseCoolantTempC("41 05 BE"))

        // STFT exact neighbors around 0.0% (0x7F -> -0.8%, 0x81 -> +0.8%)
        assertEquals(-0.8, Elm327Protocol.parseShortFuelTrimPct("41 06 7F")!!, 0.001)
        assertEquals(0.8, Elm327Protocol.parseShortFuelTrimPct("41 06 81")!!, 0.001)
    }

    @Test
    fun elm327IsAbnormalReadingExactThresholdsAndNanSafety() {
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 102, batteryVolts = 14.0))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 103, batteryVolts = 14.0))

        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 11.79, engineRunning = false))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 11.8, engineRunning = false))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 12.19, engineRunning = false))

        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 12.19, engineRunning = true))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 12.2, engineRunning = true))

        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 15.2, engineRunning = true))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 15.21, engineRunning = true))

        // Overheat still fires even when batteryVolts is NaN; normal coolant + NaN/Inf volts is not abnormal
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 103, batteryVolts = Double.NaN, engineRunning = true))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = Double.NaN, engineRunning = true))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = Double.POSITIVE_INFINITY, engineRunning = true))
    }

    @Test
    fun elm327SessionMachineResetMidInitAndMidPollRestartsCleanly() {
        val sm = Elm327SessionMachine()
        assertEquals("ATZ", sm.nextRequest().command)
        sm.onIncomingAscii("ELM327 v1.5\r>")
        assertEquals("ATE0", sm.nextRequest().command)
        sm.reset()
        assertFalse(sm.isInitialized)
        val afterMidInitReset = sm.nextRequest()
        assertEquals("ATZ", afterMidInitReset.command)
        assertEquals(Elm327SessionMachine.ATZ_TIMEOUT_MS, afterMidInitReset.timeoutMs)

        // Complete init, lock KWP2000, issue ATRV, then reset mid-poll
        sm.onIncomingAscii("OK\r>")
        for (idx in 1 until Elm327Protocol.INIT_COMMANDS.size) {
            sm.nextRequest()
            sm.onIncomingAscii("OK\r>")
        }
        assertTrue(sm.isInitialized)
        acquireKwp2000(sm)
        assertEquals("ATRV", sm.nextRequest().command)
        sm.reset()
        assertFalse(sm.isInitialized)
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("14.1V\r>"))

        // Re-init must re-arm 10s KWP2000 search window for 0105
        initSession(sm)
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        val rearmedCool = sm.nextRequest()
        assertEquals("0105", rearmedCool.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, rearmedCool.timeoutMs)
    }

    @Test
    fun elm327SessionMachineIgnoresUnsolicitedFramesAndStaleTimeouts() {
        val sm = Elm327SessionMachine()
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, sm.onIncomingAscii("OK\r>"))
        assertNull(sm.onCommandTimeout("ATZ"))

        assertEquals("ATZ", sm.nextRequest().command)
        assertNull("Stale timeout for wrong command must return null", sm.onCommandTimeout("ATE0"))
        assertTrue(sm.onIncomingAscii("ELM327\r>") is Elm327SessionMachine.IncomingEvent.Completed)

        for (idx in 1 until Elm327Protocol.INIT_COMMANDS.size) {
            sm.nextRequest()
            sm.onIncomingAscii("OK\r>")
        }
        assertEquals("ATRV", sm.nextRequest().command)
        assertNull(sm.onCommandTimeout("0105"))
        val ev = sm.onIncomingAscii("14.2V\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(14.2, ev.outcome.batteryVolts!!, 0.001)
    }

    @Test
    fun elm327SessionMachineThreeConsecutiveInitTimeoutsTriggerReconnectAndResetStep() {
        val sm = Elm327SessionMachine()
        assertEquals("ATZ", sm.nextRequest().command)
        sm.onIncomingAscii("ELM327\r>")
        assertEquals("ATE0", sm.nextRequest().command)

        val to1 = sm.onCommandTimeout("ATE0")!!
        assertFalse(to1.needsReconnect)
        assertEquals(Elm327SessionMachine.INIT_RETRY_DELAY_MS, to1.nextDelayMs)
        // Step must have reset back to 0 (ATZ)
        assertEquals("ATZ", sm.nextRequest().command)

        val to2 = sm.onCommandTimeout("ATZ")!!
        assertFalse(to2.needsReconnect)
        assertEquals("ATZ", sm.nextRequest().command)

        val to3 = sm.onCommandTimeout("ATZ")!!
        assertTrue("3rd consecutive init timeout must request GATT reconnect", to3.needsReconnect)
        assertFalse(sm.isInitialized)
        assertEquals("ATZ", sm.nextRequest().command)
    }

    @Test
    fun elm327SessionMachineOptionalPidTimeoutsClearOnSecondAndSoftDisableOnThird() {
        val sm = Elm327SessionMachine(initialDemandedPids = setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP))
        initSession(sm)
        acquireKwp2000(sm)

        fun pollCycleWithMapTimeout(): Elm327SessionMachine.TimeoutOutcome {
            assertEquals("ATRV", sm.nextRequest().command)
            sm.onIncomingAscii("14.1V\r>")
            val cool = sm.nextRequest()
            assertEquals("0105", cool.command)
            assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, cool.timeoutMs)
            sm.onIncomingAscii("41 05 82\r>")
            assertEquals("010C", sm.nextRequest().command)
            sm.onIncomingAscii("41 0C 0C 80\r>")
            assertEquals("010B", sm.nextRequest().command)
            return sm.onCommandTimeout("010B")!!
        }

        val miss1 = pollCycleWithMapTimeout()
        assertTrue(miss1.clearedPids.isEmpty())
        assertTrue(miss1.unsupportedPids.isEmpty())
        assertFalse(miss1.needsReconnect)

        val miss2 = pollCycleWithMapTimeout()
        assertEquals(setOf(ObdPid.INTAKE_MAP), miss2.clearedPids)
        assertTrue(miss2.unsupportedPids.isEmpty())

        val miss3 = pollCycleWithMapTimeout()
        assertEquals(setOf(ObdPid.INTAKE_MAP), miss3.clearedPids)
        assertEquals(setOf(ObdPid.INTAKE_MAP), miss3.unsupportedPids)

        // Next cycle skips soft-disabled 010B completely
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        assertEquals("0105", sm.nextRequest().command)
        sm.onIncomingAscii("41 05 82\r>")
        assertEquals("010C", sm.nextRequest().command)
        val rpmEnd = (sm.onIncomingAscii("41 0C 0C 80\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, rpmEnd.nextDelayMs)
        assertEquals("ATRV", sm.nextRequest().command)
    }

    @Test
    fun elm327SessionMachineBatteryFrameMissesClearOnSecondAndRecoverOnValid() {
        val sm = Elm327SessionMachine(initialDemandedPids = emptySet())
        initSession(sm)
        acquireKwp2000(sm)

        fun runBatteryAndCoolant(atrvReply: String): Elm327SessionMachine.FrameOutcome {
            assertEquals("ATRV", sm.nextRequest().command)
            val batt = (sm.onIncomingAscii(atrvReply) as Elm327SessionMachine.IncomingEvent.Completed).outcome
            assertEquals("0105", sm.nextRequest().command)
            sm.onIncomingAscii("41 05 82\r>")
            return batt
        }

        val miss1 = runBatteryAndCoolant("NO DATA\r>")
        assertNull(miss1.batteryVolts)
        assertFalse(miss1.clearBatteryVolts)

        val miss2 = runBatteryAndCoolant("NO DATA\r>")
        assertNull(miss2.batteryVolts)
        assertTrue(miss2.clearBatteryVolts)

        val recovered = runBatteryAndCoolant("14.0V\r>")
        assertEquals(14.0, recovered.batteryVolts!!, 0.001)
        assertFalse(recovered.clearBatteryVolts)

        val afterRecoveryMiss1 = runBatteryAndCoolant("NO DATA\r>")
        assertFalse("Valid battery reading must reset consecutive miss counter", afterRecoveryMiss1.clearBatteryVolts)
    }

    @Test
    fun elm327SessionMachineSetDemandedPidsStripsCoolantIsIdempotentPrunesQueueAndResetsSoftDisabled() {
        val sm = Elm327SessionMachine(
            initialDemandedPids = setOf(ObdPid.COOLANT_TEMP, ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP, ObdPid.TIMING_ADVANCE)
        )
        initSession(sm)
        acquireKwp2000(sm)

        // Idempotent call including COOLANT_TEMP strips COOLANT_TEMP and returns emptySet()
        assertEquals(
            emptySet<ObdPid>(),
            sm.setDemandedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP, ObdPid.TIMING_ADVANCE))
        )

        // Mid-cycle queue pruning: while awaiting 0105, remove INTAKE_MAP so 010B is pruned before being sent
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        assertEquals("0105", sm.nextRequest().command)
        assertEquals(
            setOf(ObdPid.INTAKE_MAP),
            sm.setDemandedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.TIMING_ADVANCE))
        )
        sm.onIncomingAscii("41 05 82\r>")
        assertEquals("010C", sm.nextRequest().command)
        sm.onIncomingAscii("41 0C 0C 80\r>")
        assertEquals("010E", sm.nextRequest().command)
        sm.onIncomingAscii("41 0E 94\r>")

        // Soft-disable TIMING_ADVANCE after 3 misses, then remove + re-add -> probe resets & polls again!
        repeat(3) {
            assertEquals("ATRV", sm.nextRequest().command); sm.onIncomingAscii("14.1V\r>")
            assertEquals("0105", sm.nextRequest().command); sm.onIncomingAscii("41 05 82\r>")
            assertEquals("010C", sm.nextRequest().command); sm.onIncomingAscii("41 0C 0C 80\r>")
            assertEquals("010E", sm.nextRequest().command); sm.onIncomingAscii("NO DATA\r>")
        }
        assertEquals(setOf(ObdPid.TIMING_ADVANCE), sm.setDemandedPids(setOf(ObdPid.ENGINE_RPM)))
        assertEquals(emptySet<ObdPid>(), sm.setDemandedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.TIMING_ADVANCE)))

        assertEquals("ATRV", sm.nextRequest().command); sm.onIncomingAscii("14.1V\r>")
        assertEquals("0105", sm.nextRequest().command); sm.onIncomingAscii("41 05 82\r>")
        assertEquals("010C", sm.nextRequest().command); sm.onIncomingAscii("41 0C 0C 80\r>")
        assertEquals("Re-added PID must reset soft-disabled probe state", "010E", sm.nextRequest().command)
        val timingOk = (sm.onIncomingAscii("41 0E 94\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(10.0, timingOk.timingAdvanceDeg!!, 0.001)
        assertTrue(timingOk.unsupportedPids.isEmpty())
    }

    @Test
    fun elm327SessionMachineSecondaryFastNonRoundRobinAndThrottleOnlyIntervalTransition() {
        // 2 secondary fast PIDs with 0 priority fast PIDs -> remainingFast=3 >= 2 -> both polled every cycle
        val sm = Elm327SessionMachine(initialDemandedPids = setOf(ObdPid.THROTTLE_POS, ObdPid.ENGINE_LOAD))
        initSession(sm)
        acquireKwp2000(sm)

        repeat(2) {
            assertEquals("ATRV", sm.nextRequest().command); sm.onIncomingAscii("14.1V\r>")
            assertEquals("0105", sm.nextRequest().command); sm.onIncomingAscii("41 05 82\r>")
            assertEquals("0111", sm.nextRequest().command); sm.onIncomingAscii("41 11 40\r>")
            assertEquals("0104", sm.nextRequest().command)
            val end = (sm.onIncomingAscii("41 04 59\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
            assertEquals(Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS, end.nextDelayMs)
        }

        // THROTTLE_POS-only cycle runs at 1000ms, then drops to 3000ms immediately after 3rd miss soft-disables it
        val throttleOnly = Elm327SessionMachine(initialDemandedPids = setOf(ObdPid.THROTTLE_POS))
        initSession(throttleOnly)
        acquireKwp2000(throttleOnly)

        val delays = mutableListOf<Long>()
        repeat(3) {
            assertEquals("ATRV", throttleOnly.nextRequest().command); throttleOnly.onIncomingAscii("14.1V\r>")
            assertEquals("0105", throttleOnly.nextRequest().command); throttleOnly.onIncomingAscii("41 05 82\r>")
            assertEquals("0111", throttleOnly.nextRequest().command)
            val out = (throttleOnly.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
            delays += out.nextDelayMs
        }
        assertEquals(
            listOf(
                Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS,
                Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS,
                Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS
            ),
            delays
        )
    }

    @Test
    fun engineThermalMonitorFormatMessagesDismissalAndWarmupConcurrencyStress() {
        // All 4 alerts with valid metrics vs null/NaN/Infinity
        assertEquals(
            "${EngineEmergencyAlert.OVERHEAT.titleRu} • 108°C",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.OVERHEAT, 108, 14.1)
        )
        assertEquals(
            EngineEmergencyAlert.OVERHEAT.titleRu,
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.OVERHEAT, null, 14.1)
        )
        assertEquals(
            "${EngineEmergencyAlert.VOLTAGE_HIGH.titleRu} • 15.6V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, 90, 15.6)
        )
        assertEquals(
            EngineEmergencyAlert.VOLTAGE_HIGH.titleRu,
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.VOLTAGE_HIGH, 90, Double.NaN)
        )
        assertEquals(
            "${EngineEmergencyAlert.ALTERNATOR_LOW.titleRu} • 11.9V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.ALTERNATOR_LOW, 90, 11.9)
        )
        assertEquals(
            EngineEmergencyAlert.ALTERNATOR_LOW.titleRu,
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.ALTERNATOR_LOW, 90, Double.POSITIVE_INFINITY)
        )
        assertEquals(
            "${EngineEmergencyAlert.BATTERY_LOW.titleRu} • 11.3V",
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 40, 11.3)
        )
        assertEquals(
            EngineEmergencyAlert.BATTERY_LOW.titleRu,
            EngineThermalMonitor.formatAlertMessage(EngineEmergencyAlert.BATTERY_LOW, 40, null)
        )

        // Lower-priority active alert than dismissed stays suppressed
        assertFalse(
            EngineThermalMonitor.shouldShowAlert(
                active = EngineEmergencyAlert.BATTERY_LOW,
                dismissed = EngineEmergencyAlert.OVERHEAT
            )
        )
        assertFalse(
            EngineThermalMonitor.shouldShowAlert(
                active = EngineEmergencyAlert.ALTERNATOR_LOW,
                dismissed = EngineEmergencyAlert.VOLTAGE_HIGH
            )
        )

        // Exact 49/50/42/41 transitions from UNKNOWN
        val tracker = EngineWarmupTracker()
        assertNull(tracker.onReading(true, 49))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)
        assertEquals(WarmupEvent.WarmedUp(50), tracker.onReading(true, 50))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
        assertNull(tracker.onReading(true, 42))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
        assertNull(tracker.onReading(true, 41))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        // Multi-threaded synchronized race: exactly ONE thread fires WarmedUp when armed cold
        val raceTracker = EngineWarmupTracker()
        raceTracker.onReading(true, 30)
        val pool = Executors.newFixedThreadPool(4)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(4)
        val firedCount = AtomicInteger(0)
        val hadError = AtomicBoolean(false)
        repeat(4) {
            pool.execute {
                try {
                    startLatch.await(5, TimeUnit.SECONDS)
                    repeat(500) {
                        if (raceTracker.onReading(true, 55) != null) {
                            firedCount.incrementAndGet()
                        }
                    }
                } catch (_: Throwable) {
                    hadError.set(true)
                } finally {
                    doneLatch.countDown()
                }
            }
        }
        startLatch.countDown()
        assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertFalse(hadError.get())
        assertEquals("Warmup tracker must fire strictly once under concurrent 55°C readings", 1, firedCount.get())
    }
}
