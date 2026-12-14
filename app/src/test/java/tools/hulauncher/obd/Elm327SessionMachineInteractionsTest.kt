package tools.hulauncher.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdPid

/**
 * Pure JVM interaction suite covering [Elm327SessionMachine] initialization, demand-driven
 * KWP2000 scheduling, byte streaming & 3-miss graceful degradation, and timeout/ECU sleep recovery.
 */
class Elm327SessionMachineInteractionsTest {

    private fun completeInit(machine: Elm327SessionMachine) {
        for (cmd in Elm327Protocol.INIT_COMMANDS) {
            val req = machine.nextRequest()
            assertEquals(cmd, req.command)
            val ev = machine.onIncomingAscii("OK\r>")
            assertTrue(ev is Elm327SessionMachine.IncomingEvent.Completed)
        }
        assertTrue(machine.isInitialized)
    }

    private fun acquireKwp(machine: Elm327SessionMachine, coolantHex: String = "7B") {
        val battReq = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, battReq.command)
        machine.onIncomingAscii("14.1V\r>")

        val coolReq = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, coolReq.command)
        val ev = machine.onIncomingAscii("41 05 $coolantHex\r>")
        assertTrue(ev is Elm327SessionMachine.IncomingEvent.Completed)
    }

    private fun runCycleCommands(
        machine: Elm327SessionMachine,
        replyFor: (String) -> String = ::validReplyFor
    ): List<Pair<String, Elm327SessionMachine.FrameOutcome>> {
        val out = mutableListOf<Pair<String, Elm327SessionMachine.FrameOutcome>>()
        while (true) {
            val req = machine.nextRequest()
            val ev = machine.onIncomingAscii(replyFor(req.command))
            val completed = ev as Elm327SessionMachine.IncomingEvent.Completed
            out += req.command to completed.outcome
            if (completed.outcome.nextDelayMs != Elm327SessionMachine.INTER_PID_DELAY_MS) {
                return out
            }
        }
    }

    private fun validReplyFor(cmd: String): String = when (cmd) {
        Elm327Protocol.CMD_BATTERY_VOLTS -> "14.2V\r>"
        Elm327Protocol.CMD_COOLANT_TEMP -> "41 05 7B\r>"
        ObdPid.ENGINE_RPM.command -> "41 0C 0B B8\r>"
        ObdPid.VEHICLE_SPEED.command -> "41 0D 3C\r>"
        ObdPid.ENGINE_LOAD.command -> "41 04 40\r>"
        ObdPid.THROTTLE_POS.command -> "41 11 33\r>"
        ObdPid.INTAKE_MAP.command -> "41 0B 24\r>"
        ObdPid.TIMING_ADVANCE.command -> "41 0E 90\r>"
        ObdPid.SHORT_FUEL_TRIM.command -> "41 06 80\r>"
        ObdPid.INTAKE_TEMP.command -> "41 0F 3C\r>"
        ObdPid.DIST_SINCE_DTC.command -> "41 31 01 00\r>"
        ObdPid.MIL_STATUS.command -> "41 01 00 00 00 00\r>"
        else -> "OK\r>"
    }

    // -------------------------------------------------------------------------
    // 1. reset + nextRequest init chain (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun initChain_walksAllSixCommandsWithExactTimeoutsAndCompletionFlags() {
        val machine = Elm327SessionMachine()
        assertFalse(machine.isInitialized)

        Elm327Protocol.INIT_COMMANDS.forEachIndexed { idx, expectedCmd ->
            val req = machine.nextRequest()
            assertEquals(expectedCmd, req.command)
            val expectedTimeout = if (expectedCmd == "ATZ") {
                Elm327SessionMachine.ATZ_TIMEOUT_MS
            } else {
                Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS
            }
            assertEquals(expectedTimeout, req.timeoutMs)

            val ev = machine.onIncomingAscii("OK\r>") as Elm327SessionMachine.IncomingEvent.Completed
            val isLast = idx == Elm327Protocol.INIT_COMMANDS.lastIndex
            assertEquals(isLast, ev.outcome.initializedNow)
            assertEquals(
                if (isLast) Elm327SessionMachine.INTER_PID_DELAY_MS else Elm327SessionMachine.INIT_STEP_DELAY_MS,
                ev.outcome.nextDelayMs
            )
        }
        assertTrue(machine.isInitialized)
    }

    @Test
    fun initChain_reassemblesSplitBleBannerChunksAndSkipsBlankPrompts() {
        val machine = Elm327SessionMachine()
        val atz = machine.nextRequest()
        assertEquals("ATZ", atz.command)

        // Blank prompt does not advance ATZ
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, machine.onIncomingAscii(">"))
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, machine.onIncomingAscii("  \r\n>"))
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, machine.onIncomingAscii("ELM327 "))
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, machine.onIncomingAscii("v1.5\r"))

        val done = machine.onIncomingAscii(">")
        assertTrue(done is Elm327SessionMachine.IncomingEvent.Completed)
        assertEquals("ATE0", machine.nextRequest().command)
    }

    @Test
    fun initChain_toleratesUnexpectedEchoAndErrorTextOnInitSteps() {
        val machine = Elm327SessionMachine()
        assertEquals("ATZ", machine.nextRequest().command)
        assertTrue(machine.onIncomingAscii("ATZ\r\n?\r>") is Elm327SessionMachine.IncomingEvent.Completed)
        assertEquals("ATE0", machine.nextRequest().command)
        assertTrue(machine.onIncomingAscii("ATE0\rOK\r>") is Elm327SessionMachine.IncomingEvent.Completed)
        assertEquals("ATL0", machine.nextRequest().command)
    }

    @Test
    fun resetMidPoll_restartsFromAtzAndClearsKwpAndUnsupportedState() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP))
        completeInit(machine)
        acquireKwp(machine)

        // Soft-disable INTAKE_MAP via 3 misses
        repeat(3) {
            runCycleCommands(machine) { cmd ->
                if (cmd == ObdPid.INTAKE_MAP.command) "NO DATA\r>" else validReplyFor(cmd)
            }
        }

        machine.reset()
        assertFalse(machine.isInitialized)
        val atzAfterReset = machine.nextRequest()
        assertEquals("ATZ", atzAfterReset.command)
        assertEquals(Elm327SessionMachine.ATZ_TIMEOUT_MS, atzAfterReset.timeoutMs)

        completeInit(machine)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("12.6V\r>")
        // KWP must be unacquired again -> 10s search timeout on 0105
        val coolantReq = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, coolantReq.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, coolantReq.timeoutMs)
        val coolEv = machine.onIncomingAscii("41 05 7B\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertTrue("reset() must clear unsupportedPids", coolEv.outcome.unsupportedPids.isEmpty())
    }

    @Test
    fun preKwpCapture_strictlySchedulesOnlyAtrvAndCoolantRegardlessOfDemandedPids() {
        val allPids = ObdPid.entries.toSet()
        val machine = Elm327SessionMachine(allPids)
        completeInit(machine)

        // Before 0105 succeeds, cycle strictly alternates ATRV -> 0105 with 10s timeout
        repeat(2) {
            val r1 = machine.nextRequest()
            assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, r1.command)
            assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, r1.timeoutMs)
            val o1 = (machine.onIncomingAscii("12.4V\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
            assertEquals(Elm327SessionMachine.INTER_PID_DELAY_MS, o1.nextDelayMs)

            val r2 = machine.nextRequest()
            assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, r2.command)
            assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, r2.timeoutMs)
            val o2 = (machine.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
            assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, o2.nextDelayMs)
        }
    }

    // -------------------------------------------------------------------------
    // 2. setDemandedPids + KWP2000 scheduling (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun setDemandedPids_selectsFastDrivingIntervalForDrivePresetAndSlowIntervalOtherwise() {
        val drivePids = ObdGaugePreset.DRIVE.slots.mapNotNull { it.requiredPid }.toSet()
        val machine = Elm327SessionMachine(drivePids)
        completeInit(machine)
        acquireKwp(machine)

        val driveCycle = runCycleCommands(machine)
        assertEquals(Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS, driveCycle.last().second.nextDelayMs)

        // Switch to DIAGNOSTICS preset (no VEHICLE_SPEED or THROTTLE_POS) -> 3s cadence without KWP reset
        val diagPids = ObdGaugePreset.DIAGNOSTICS.slots.mapNotNull { it.requiredPid }.toSet()
        val removed = machine.setDemandedPids(diagPids)
        assertTrue(ObdPid.VEHICLE_SPEED in removed)
        assertTrue(ObdPid.THROTTLE_POS in removed)

        val diagCycle = runCycleCommands(machine)
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, diagCycle.last().second.nextDelayMs)
        val diagCmds = diagCycle.map { it.first }
        assertTrue(ObdPid.INTAKE_MAP.command in diagCmds)
        assertTrue(ObdPid.TIMING_ADVANCE.command in diagCmds)
    }

    @Test
    fun setDemandedPids_dynamicMidCycleRemovalPrunesQueuedCommandsAndResetsAddedProbes() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.VEHICLE_SPEED, ObdPid.ENGINE_LOAD))
        completeInit(machine)
        acquireKwp(machine)

        // Start a cycle: ATRV is in flight, queue has [ATRV, 0105, 010D, 010C, 0104]
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        val removed = machine.setDemandedPids(setOf(ObdPid.ENGINE_RPM))
        assertEquals(setOf(ObdPid.VEHICLE_SPEED, ObdPid.ENGINE_LOAD), removed)

        // Complete in-flight ATRV, then remaining queue must NOT include pruned 010D / 0104
        val seenCmds = mutableListOf<String>()
        var ev = machine.onIncomingAscii("14.1V\r>") as Elm327SessionMachine.IncomingEvent.Completed
        while (ev.outcome.nextDelayMs == Elm327SessionMachine.INTER_PID_DELAY_MS) {
            val req = machine.nextRequest()
            seenCmds += req.command
            ev = machine.onIncomingAscii(validReplyFor(req.command)) as Elm327SessionMachine.IncomingEvent.Completed
        }
        assertFalse(ObdPid.VEHICLE_SPEED.command in seenCmds)
        assertFalse(ObdPid.ENGINE_LOAD.command in seenCmds)
        assertTrue(ObdPid.ENGINE_RPM.command in seenCmds)
    }

    @Test
    fun setDemandedPids_emptyOrCoolantOnlyDemandSchedulesOnlyCorePair() {
        val machine = Elm327SessionMachine(setOf(ObdPid.COOLANT_TEMP))
        completeInit(machine)
        acquireKwp(machine)

        val cycle = runCycleCommands(machine)
        assertEquals(listOf(Elm327Protocol.CMD_BATTERY_VOLTS, Elm327Protocol.CMD_COOLANT_TEMP), cycle.map { it.first })
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, cycle.last().second.nextDelayMs)

        // Passing COOLANT_TEMP never counts as optional removed/added
        assertTrue(machine.setDemandedPids(emptySet()).isEmpty())
    }

    @Test
    fun kwpScheduling_enforcesFastPoolCap3WithRoundRobinSecondaryAndSingleSlowPiggyback() {
        val allOptional = ObdPid.entries.filter { it != ObdPid.COOLANT_TEMP }.toSet()
        val machine = Elm327SessionMachine(allOptional)
        completeInit(machine)
        acquireKwp(machine)

        val secondarySeen = mutableSetOf<String>()
        val slowSeen = mutableSetOf<String>()
        val secondaryCmds = setOf(
            ObdPid.THROTTLE_POS.command,
            ObdPid.ENGINE_LOAD.command,
            ObdPid.INTAKE_MAP.command,
            ObdPid.TIMING_ADVANCE.command
        )
        val slowCmds = setOf(
            ObdPid.INTAKE_TEMP.command,
            ObdPid.MIL_STATUS.command,
            ObdPid.SHORT_FUEL_TRIM.command,
            ObdPid.DIST_SINCE_DTC.command
        )

        repeat(4) {
            val cmds = runCycleCommands(machine).map { it.first }
            // Core (2) + max 3 fast + max 1 slow = at most 6 commands per cycle
            assertTrue("Cycle size ${cmds.size} exceeded 6: $cmds", cmds.size <= 6)
            assertTrue(ObdPid.VEHICLE_SPEED.command in cmds)
            assertTrue(ObdPid.ENGINE_RPM.command in cmds)
            val secInCycle = cmds.filter { it in secondaryCmds }
            val slowInCycle = cmds.filter { it in slowCmds }
            assertEquals("Priority 2 fast leaves exactly 1 secondary slot", 1, secInCycle.size)
            assertEquals("Slow pool allows strictly 1 piggyback per cycle", 1, slowInCycle.size)
            secondarySeen += secInCycle
            slowSeen += slowInCycle
        }

        // All 4 secondary fast PIDs and all 4 slow PIDs covered within 4 cycles
        assertEquals(secondaryCmds, secondarySeen)
        assertEquals(slowCmds, slowSeen)
    }

    @Test
    fun setDemandedPids_repeatedIdenticalSetIsIdempotentAndPreservesProbeMissCount() {
        val demand = setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP)
        val machine = Elm327SessionMachine(demand)
        completeInit(machine)
        acquireKwp(machine)

        // Cause 1 miss on INTAKE_MAP
        runCycleCommands(machine) { cmd ->
            if (cmd == ObdPid.INTAKE_MAP.command) "NO DATA\r>" else validReplyFor(cmd)
        }
        // Identical setDemandedPids must be a no-op and NOT wipe the 1 recorded miss
        assertTrue(machine.setDemandedPids(demand).isEmpty())
        assertTrue(machine.setDemandedPids(demand + ObdPid.COOLANT_TEMP).isEmpty())

        // 2nd miss immediately triggers stale clear
        val secondCycle = runCycleCommands(machine) { cmd ->
            if (cmd == ObdPid.INTAKE_MAP.command) "NO DATA\r>" else validReplyFor(cmd)
        }
        val mapOutcome = secondCycle.first { it.first == ObdPid.INTAKE_MAP.command }.second
        assertTrue(ObdPid.INTAKE_MAP in mapOutcome.clearedPids)
    }

    // -------------------------------------------------------------------------
    // 3. onIncomingBytes / onIncomingAscii + 3-miss graceful degradation (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun onIncomingBytes_singleByteStreamingMatchesWholeFrameAsciiOutcome() {
        val mBytes = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        val mAscii = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        completeInit(mBytes)
        completeInit(mAscii)
        acquireKwp(mBytes)
        acquireKwp(mAscii)

        // Compare battery + coolant + RPM byte-by-byte vs whole-frame
        val frames = listOf("14.3V\r>", "41 05 82\r>", "41 0C 13 88\r>")
        for (frame in frames) {
            val reqB = mBytes.nextRequest()
            val reqA = mAscii.nextRequest()
            assertEquals(reqA, reqB)

            var evB: Elm327SessionMachine.IncomingEvent = Elm327SessionMachine.IncomingEvent.Ignored
            for (b in frame.toByteArray(Charsets.US_ASCII)) {
                evB = mBytes.onIncomingBytes(byteArrayOf(b))
            }
            val evA = mAscii.onIncomingAscii(frame)
            assertEquals(evA, evB)
        }
    }

    @Test
    fun onIncomingAscii_searchingAndBusInitEmitExtendTimeoutOnlyOncePerCommand() {
        val machine = Elm327SessionMachine()
        completeInit(machine)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("12.6V\r>")

        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val firstExt = machine.onIncomingAscii("SEARCHING...")
        assertEquals(
            Elm327SessionMachine.IncomingEvent.ExtendTimeout(
                Elm327Protocol.CMD_COOLANT_TEMP,
                Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS
            ),
            firstExt
        )
        // Second searching/bus-init chunk for the same in-flight command must NOT re-emit ExtendTimeout
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, machine.onIncomingAscii("\r\nBUS INIT: ..."))
        val completed = machine.onIncomingAscii("OK\r\n41 05 7B\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(83, completed.outcome.coolantTempC)
    }

    @Test
    fun optionalPidDegradation_oneMissStaleTwoMissClearThreeMissUnsupportedWithoutKwpReset() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.THROTTLE_POS))
        completeInit(machine)
        acquireKwp(machine)

        // Miss 1: neither cleared nor unsupported
        val c1 = runCycleCommands(machine) { cmd ->
            if (cmd == ObdPid.THROTTLE_POS.command) "NO DATA\r>" else validReplyFor(cmd)
        }
        val o1 = c1.first { it.first == ObdPid.THROTTLE_POS.command }.second
        assertTrue(o1.clearedPids.isEmpty())
        assertTrue(o1.unsupportedPids.isEmpty())

        // Miss 2: cleared, still supported
        val c2 = runCycleCommands(machine) { cmd ->
            if (cmd == ObdPid.THROTTLE_POS.command) "NO DATA\r>" else validReplyFor(cmd)
        }
        val o2 = c2.first { it.first == ObdPid.THROTTLE_POS.command }.second
        assertEquals(setOf(ObdPid.THROTTLE_POS), o2.clearedPids)
        assertTrue(o2.unsupportedPids.isEmpty())

        // Miss 3: cleared AND soft-disabled in unsupportedPids, interval falls back to 3s without KWP reset
        val c3 = runCycleCommands(machine) { cmd ->
            if (cmd == ObdPid.THROTTLE_POS.command) "NO DATA\r>" else validReplyFor(cmd)
        }
        val o3 = c3.first { it.first == ObdPid.THROTTLE_POS.command }.second
        assertEquals(setOf(ObdPid.THROTTLE_POS), o3.clearedPids)
        assertEquals(setOf(ObdPid.THROTTLE_POS), o3.unsupportedPids)

        // Next cycle omits THROTTLE_POS while keeping KWP acquired (RPM still polled, 0105 timeout stays 2.5s)
        val c4 = runCycleCommands(machine)
        val cmds4 = c4.map { it.first }
        assertFalse(ObdPid.THROTTLE_POS.command in cmds4)
        assertTrue(ObdPid.ENGINE_RPM.command in cmds4)
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, c4.last().second.nextDelayMs)
    }

    @Test
    fun optionalPidRecovery_validResponseAfterTwoMissesResetsMissCounterAndKeepsSupported() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP))
        completeInit(machine)
        acquireKwp(machine)

        // Two misses on INTAKE_MAP
        repeat(2) {
            runCycleCommands(machine) { cmd ->
                if (cmd == ObdPid.INTAKE_MAP.command) "NO DATA\r>" else validReplyFor(cmd)
            }
        }
        // Valid response resets miss counter to 0
        val recovered = runCycleCommands(machine)
        val mapRec = recovered.first { it.first == ObdPid.INTAKE_MAP.command }.second
        assertEquals(36, mapRec.intakeMapKpa)
        assertTrue(mapRec.unsupportedPids.isEmpty())

        // Subsequent single miss must NOT clear or disable (counter restarted at 1)
        val afterOneMiss = runCycleCommands(machine) { cmd ->
            if (cmd == ObdPid.INTAKE_MAP.command) "NO DATA\r>" else validReplyFor(cmd)
        }
        val mapAfter = afterOneMiss.first { it.first == ObdPid.INTAKE_MAP.command }.second
        assertTrue(mapAfter.clearedPids.isEmpty())
        assertTrue(mapAfter.unsupportedPids.isEmpty())
    }

    @Test
    fun onIncomingBytes_handlesUnsolicitedAndBinaryGarbageSafely() {
        val machine = Elm327SessionMachine()
        // Unsolicited frame before any nextRequest() -> Ignored
        assertEquals(
            Elm327SessionMachine.IncomingEvent.Ignored,
            machine.onIncomingBytes("41 05 7B\r>".toByteArray(Charsets.US_ASCII))
        )

        completeInit(machine)
        acquireKwp(machine)

        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        val binaryGarbage = ByteArray(700) { idx -> (idx % 256).toByte() }
        // Feed garbage bytes without '>' -> Ignored, then send clean voltage frame
        val withoutPrompt = binaryGarbage.filter { it != '>'.code.toByte() }.toByteArray()
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, machine.onIncomingBytes(withoutPrompt))
        val completed = machine.onIncomingBytes("\r14.0V\r>".toByteArray(Charsets.US_ASCII))
            as Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(14.0, completed.outcome.batteryVolts!!, 1e-6)
    }

    // -------------------------------------------------------------------------
    // 4. onCommandTimeout + ECU sleep/wake recovery (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun onCommandTimeout_duringInitRestartsFromAtzAndFlagsReconnectAtThreeTimeouts() {
        val machine = Elm327SessionMachine()
        assertEquals("ATZ", machine.nextRequest().command)
        machine.onIncomingAscii("ELM327 v1.5\r>")
        assertEquals("ATE0", machine.nextRequest().command)

        // Timeout 1 on ATE0 -> restarts from ATZ, needsReconnect = false
        val t1 = machine.onCommandTimeout("ATE0")
        assertNotNull(t1)
        assertEquals(Elm327SessionMachine.INIT_RETRY_DELAY_MS, t1!!.nextDelayMs)
        assertFalse(t1.needsReconnect)
        assertEquals("ATZ", machine.nextRequest().command)

        // Timeout 2 on ATZ -> needsReconnect = false
        val t2 = machine.onCommandTimeout("ATZ")!!
        assertFalse(t2.needsReconnect)
        assertEquals("ATZ", machine.nextRequest().command)

        // Timeout 3 on ATZ -> needsReconnect = true
        val t3 = machine.onCommandTimeout("ATZ")!!
        assertTrue(t3.needsReconnect)
    }

    @Test
    fun onCommandTimeout_mismatchedOrIdleCommandReturnsNullWithoutMutatingState() {
        val machine = Elm327SessionMachine()
        // No command in flight
        assertNull(machine.onCommandTimeout("ATZ"))

        assertEquals("ATZ", machine.nextRequest().command)
        assertNull(machine.onCommandTimeout("ATE0"))
        assertNull(machine.onCommandTimeout("0105"))

        // Original ATZ is still awaiting and completes normally
        val ev = machine.onIncomingAscii("ELM327\r>")
        assertTrue(ev is Elm327SessionMachine.IncomingEvent.Completed)
        assertEquals("ATE0", machine.nextRequest().command)
    }

    @Test
    fun onCommandTimeout_batteryAndOptionalPidApplyIndependentStaleAndDisableThresholds() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_LOAD))
        completeInit(machine)
        acquireKwp(machine)

        // Timeout ATRV twice (broken up by valid 0105 so consecutiveTimeouts resets and stays < 3)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        val bt1 = machine.onCommandTimeout(Elm327Protocol.CMD_BATTERY_VOLTS)!!
        assertFalse(bt1.clearBatteryVolts)
        assertFalse(bt1.needsReconnect)

        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        machine.onIncomingAscii("41 05 7B\r>")
        assertEquals(ObdPid.ENGINE_LOAD.command, machine.nextRequest().command)
        val lt1 = machine.onCommandTimeout(ObdPid.ENGINE_LOAD.command)!!
        assertTrue(lt1.clearedPids.isEmpty())
        assertTrue(lt1.unsupportedPids.isEmpty())

        // Cycle 2: 2nd ATRV timeout clears battery; 2nd ENGINE_LOAD timeout clears load
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        val bt2 = machine.onCommandTimeout(Elm327Protocol.CMD_BATTERY_VOLTS)!!
        assertTrue(bt2.clearBatteryVolts)

        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        machine.onIncomingAscii("41 05 7B\r>")
        assertEquals(ObdPid.ENGINE_LOAD.command, machine.nextRequest().command)
        val lt2 = machine.onCommandTimeout(ObdPid.ENGINE_LOAD.command)!!
        assertEquals(setOf(ObdPid.ENGINE_LOAD), lt2.clearedPids)
        assertTrue(lt2.unsupportedPids.isEmpty())

        // Cycle 3: 3rd ENGINE_LOAD timeout marks ENGINE_LOAD unsupported
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        machine.onIncomingAscii("41 05 7B\r>")
        assertEquals(ObdPid.ENGINE_LOAD.command, machine.nextRequest().command)
        val lt3 = machine.onCommandTimeout(ObdPid.ENGINE_LOAD.command)!!
        assertEquals(setOf(ObdPid.ENGINE_LOAD), lt3.clearedPids)
        assertEquals(setOf(ObdPid.ENGINE_LOAD), lt3.unsupportedPids)
    }

    @Test
    fun onCommandTimeout_twoCoolantTimeoutsTriggerEcuSleepClearingAllEcuPids() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_TEMP))
        completeInit(machine)
        acquireKwp(machine)

        // 1st coolant timeout aborts rest of cycle but does NOT yet clear ECU PIDs
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("12.6V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val ct1 = machine.onCommandTimeout(Elm327Protocol.CMD_COOLANT_TEMP)!!
        assertTrue(ct1.clearedPids.isEmpty())
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, ct1.nextDelayMs)

        // Next cycle starts at ATRV (rest of previous cycle skipped)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("12.5V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val ct2 = machine.onCommandTimeout(Elm327Protocol.CMD_COOLANT_TEMP)!!
        assertTrue(ObdPid.COOLANT_TEMP in ct2.clearedPids)
        assertTrue(ObdPid.ENGINE_RPM in ct2.clearedPids)
        assertTrue(ObdPid.INTAKE_TEMP in ct2.clearedPids)
        assertTrue(ObdPid.MIL_STATUS in ct2.clearedPids)
        assertEquals(ObdPid.entries.toSet(), ct2.clearedPids)
    }

    @Test
    fun ecuSleepAndWakeCycle_reAcquiresKwpAndReProbesPreviouslyUnsupportedPids() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.DIST_SINCE_DTC))
        completeInit(machine)
        acquireKwp(machine)

        // Mark DIST_SINCE_DTC unsupported via 3 NO DATA replies (cycles 0, 3, and 11)
        var unsupportedSeen = false
        repeat(14) {
            if (!unsupportedSeen) {
                val res = runCycleCommands(machine) { cmd ->
                    if (cmd == ObdPid.DIST_SINCE_DTC.command) "NO DATA\r>" else validReplyFor(cmd)
                }
                if (ObdPid.DIST_SINCE_DTC in res.last().second.unsupportedPids) {
                    unsupportedSeen = true
                }
            }
        }
        assertTrue("Expected DIST_SINCE_DTC to become unsupported", unsupportedSeen)

        // Simulate ECU going to sleep (2 coolant NO DATA frames)
        repeat(2) {
            assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
            machine.onIncomingAscii("12.4V\r>")
            assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
            machine.onIncomingAscii("NO DATA\r>")
        }

        // ECU wakes up: 0105 must again use 10s KWP search timeout and unsupportedPids is cleared
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.2V\r>")
        val wakeReq = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, wakeReq.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, wakeReq.timeoutMs)
        val wakeOutcome = (machine.onIncomingAscii("41 05 70\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertTrue("ECU wake must re-enable previously unsupported probes", wakeOutcome.unsupportedPids.isEmpty())

        // DIST_SINCE_DTC is probed again on wake and succeeds
        var reProbedValue: Int? = null
        repeat(4) {
            val res = runCycleCommands(machine)
            res.firstOrNull { it.first == ObdPid.DIST_SINCE_DTC.command }?.let {
                reProbedValue = it.second.distSinceDtcKm
            }
        }
        assertEquals(256, reProbedValue)
    }

    // -------------------------------------------------------------------------
    // 5. Adversarial Livelock, Mid-Flight Demand, Coalesced Burst & Brownout
    // -------------------------------------------------------------------------

    @Test
    fun initOscillatingTimeoutLivelock_triggersReconnectOnThirdRestartAndResetsCleanly() {
        val machine = Elm327SessionMachine()

        // 3 oscillating cycles of ATZ ok -> ATE0 timeout must break livelock with needsReconnect == true
        repeat(3) { cycle ->
            assertEquals("ATZ", machine.nextRequest().command)
            assertTrue(machine.onIncomingAscii("ELM327 v1.5\r>") is Elm327SessionMachine.IncomingEvent.Completed)
            assertEquals("ATE0", machine.nextRequest().command)
            val timeout = machine.onCommandTimeout("ATE0")!!
            assertEquals(
                "Oscillating init restart #${cycle + 1} needsReconnect mismatch",
                cycle == 2,
                timeout.needsReconnect
            )
            assertFalse(machine.isInitialized)
        }

        // reset() clears initRestartCount so next cycle starts fresh
        machine.reset()
        assertEquals("ATZ", machine.nextRequest().command)
        machine.onIncomingAscii("ELM327 v1.5\r>")
        assertEquals("ATE0", machine.nextRequest().command)
        assertFalse(machine.onCommandTimeout("ATE0")!!.needsReconnect)

        // Completing init also resets initRestartCount
        completeInit(machine)
        assertTrue(machine.isInitialized)
    }

    @Test
    fun setDemandedPids_midFlightRemovalDropsLateValidReplyAndLateTimeoutWithoutMisses() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP))
        completeInit(machine)
        acquireKwp(machine)

        // Advance to INTAKE_MAP (010B) in flight
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        machine.onIncomingAscii("41 05 7B\r>")
        assertEquals(ObdPid.ENGINE_RPM.command, machine.nextRequest().command)
        machine.onIncomingAscii("41 0C 0B B8\r>")
        assertEquals(ObdPid.INTAKE_MAP.command, machine.nextRequest().command)

        // Remove INTAKE_MAP while 010B is in flight -> late valid reply is dropped cleanly
        assertEquals(setOf(ObdPid.INTAKE_MAP), machine.setDemandedPids(setOf(ObdPid.ENGINE_RPM)))
        val lateReply = (machine.onIncomingAscii("41 0B 30\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNull(lateReply.intakeMapKpa)
        assertTrue(lateReply.clearedPids.isEmpty())
        assertTrue(lateReply.unsupportedPids.isEmpty())

        // Re-add INTAKE_MAP, get 010B in flight again, remove it, and fire late timeout -> zero misses
        assertTrue(machine.setDemandedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP)).isEmpty())
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        machine.onIncomingAscii("41 05 7B\r>")
        assertEquals(ObdPid.ENGINE_RPM.command, machine.nextRequest().command)
        machine.onIncomingAscii("41 0C 0B B8\r>")
        assertEquals(ObdPid.INTAKE_MAP.command, machine.nextRequest().command)

        assertEquals(setOf(ObdPid.INTAKE_MAP), machine.setDemandedPids(setOf(ObdPid.ENGINE_RPM)))
        val lateTimeout = machine.onCommandTimeout(ObdPid.INTAKE_MAP.command)!!
        assertTrue(lateTimeout.clearedPids.isEmpty())
        assertTrue(lateTimeout.unsupportedPids.isEmpty())
    }

    @Test
    fun onIncomingAscii_coalescedMultiFrameSelectsLatestAndNextRequestDiscardsTrailingFragment() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))

        // Coalesced ATZ echo + banner in one BLE notification drains cleanly without leaking into ATE0
        assertEquals("ATZ", machine.nextRequest().command)
        val atzEv = machine.onIncomingAscii("ATZ\r\n>ELM327 v1.5\r\n>")
        assertTrue(atzEv is Elm327SessionMachine.IncomingEvent.Completed)
        assertEquals("ATE0", machine.nextRequest().command)
        assertEquals(Elm327SessionMachine.IncomingEvent.Ignored, machine.onIncomingAscii(""))
        for (idx in 1 until Elm327Protocol.INIT_COMMANDS.size) {
            if (idx > 1) assertEquals(Elm327Protocol.INIT_COMMANDS[idx], machine.nextRequest().command)
            assertTrue(machine.onIncomingAscii("OK\r>") is Elm327SessionMachine.IncomingEvent.Completed)
        }
        acquireKwp(machine)

        // Coalesced stale coolant + fresh ATRV in one burst -> latest frame (14.2V) wins
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        val battEv = machine.onIncomingAscii("41 05 7B\r>14.2V\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(14.2, battEv.outcome.batteryVolts!!, 1e-6)

        // Complete coolant frame followed by trailing partial fragment -> nextRequest() discards partial fragment
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val coolEv = machine.onIncomingAscii("41 05 82\r>41 0C 13 ") as Elm327SessionMachine.IncomingEvent.Completed
        assertEquals(90, coolEv.outcome.coolantTempC)

        assertEquals(ObdPid.ENGINE_RPM.command, machine.nextRequest().command)
        val rpmEv = machine.onIncomingAscii("88\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertNull("Trailing partial fragment must be wiped by nextRequest()", rpmEv.outcome.rpm)
    }

    @Test
    fun onIncomingAscii_delayedWrongPid0101DuringCoolantCountsAsMissNever150C() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS))
        completeInit(machine)
        acquireKwp(machine)

        // Cycle 1: delayed 0101 MIL frame with "4105BE" inside payload arrives on 0105 -> miss #1, never 150°C
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val miss1 = (machine.onIncomingAscii("4101004105BE\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNull(miss1.coolantTempC)
        assertTrue(miss1.clearedPids.isEmpty())

        // Cycle 2: second delayed wrong-PID frame -> miss #2 clears ALL_ECU_PIDS cleanly
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.0V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val miss2 = (machine.onIncomingAscii("4101004105BE\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNull(miss2.coolantTempC)
        assertEquals(ObdPid.entries.toSet(), miss2.clearedPids)
    }

    @Test
    fun midPollBrownoutLvResetRecoversCleanlyWithEchoedSpacedReplies() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        completeInit(machine)
        acquireKwp(machine)

        // Cranking brownout delivers LV RESET banner during 0105 (miss #1, no crash)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("12.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val brownout = (machine.onIncomingAscii("LV RESET\r\nELM327 v1.5\r\n>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNull(brownout.coolantTempC)
        assertTrue(brownout.clearedPids.isEmpty())

        // Post-brownout LV RESET re-runs ATE0..AT FE..ATSP0 init sequence, then recovers immediately (PROTO-002/005/008)
        for (reinitCmd in Elm327Protocol.BROWNOUT_REINIT_COMMANDS.drop(1)) {
            assertEquals(reinitCmd, machine.nextRequest().command)
            machine.onIncomingAscii("OK\r>")
        }
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        val battRec = (machine.onIncomingAscii("ATRV\r13.9V\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(13.9, battRec.batteryVolts!!, 1e-6)

        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val coolRec = (machine.onIncomingAscii("0105\r41 05 7E\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(86, coolRec.coolantTempC)

        // KWP re-acquired on 0105; next cycle polls full [ATRV, 0105, 010C]
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("ATRV\r13.9V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        machine.onIncomingAscii("0105\r41 05 7E\r>")
        assertEquals(ObdPid.ENGINE_RPM.command, machine.nextRequest().command)
        val rpmRec = (machine.onIncomingAscii("010C\r41 0C 0D 48\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(850, rpmRec.rpm)
    }

    // -------------------------------------------------------------------------
    // 6. Pass-2 Hardening: UART NUL Guard, Transient NRCs/Bus Errors, LV RESET & Slow Fallback
    // -------------------------------------------------------------------------

    @Test
    fun uartNulPromptDuringAtz_doesNotAdvanceInitStepAndNulPaddedPollFramesRecover() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        assertEquals("ATZ", machine.nextRequest().command)

        // Stray UART 0x00 before '>' must NOT prematurely complete ATZ or desync init
        assertEquals(
            Elm327SessionMachine.IncomingEvent.Ignored,
            machine.onIncomingBytes(byteArrayOf(0x00, '>'.code.toByte()))
        )
        assertEquals(
            Elm327SessionMachine.IncomingEvent.Ignored,
            machine.onIncomingBytes(byteArrayOf(0x00, ' '.code.toByte(), '\r'.code.toByte(), '>'.code.toByte()))
        )
        assertTrue(
            machine.onIncomingBytes("ELM327 v1.5\r>".toByteArray(Charsets.US_ASCII))
                is Elm327SessionMachine.IncomingEvent.Completed
        )
        assertEquals("ATE0", machine.nextRequest().command)

        // Finish remaining init steps cleanly
        for (idx in 1 until Elm327Protocol.INIT_COMMANDS.size) {
            if (idx > 1) assertEquals(Elm327Protocol.INIT_COMMANDS[idx], machine.nextRequest().command)
            assertTrue(machine.onIncomingAscii("OK\r>") is Elm327SessionMachine.IncomingEvent.Completed)
        }

        // NUL-padded ATRV and Mode 01 frames decode cleanly during polling
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        val batt = (machine.onIncomingBytes(byteArrayOf(0x00) + "14.1V\u0000\r>".toByteArray(Charsets.US_ASCII))
            as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(14.1, batt.batteryVolts!!, 1e-6)

        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        val cool = (machine.onIncomingBytes(byteArrayOf(0x00) + "41 05 7B\u0000\r>".toByteArray(Charsets.US_ASCII))
            as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(83, cool.coolantTempC)
    }

    @Test
    fun transientOptionalPidErrors_clearStaleAtMiss2WithoutSoftDisableWhilePermanentErrorsDisableAtMiss3() {
        // Verify Elm327Protocol.isTransientOptionalError classification across all transient & permanent forms
        val transientSamples = listOf(
            "7F 01 78", "7F 01 21", "7F 01 22",
            "7F0178", "7F0121", "7F0122",
            "7E8 03 7F 01 78", "7E8037F0121",
            "18DAF110 03 7F 01 22", "18 DA F1 10 03 7F 01 78", "18DAF110037F0122",
            "83 F1 11 7F 01 22 99", "83F1117F012199",
            "80 F1 11 03 7F 01 78 99", "80F111037F012299",
            "BUS BUSY", "STOPPED", "BUFFER FULL", "DATA ERROR", "FB ERROR",
            "CAN ERROR", "BUS ERROR", "LV RESET", "ACT ALERT", "LP ALERT"
        )
        for (sample in transientSamples) {
            assertTrue("Expected transient: '$sample'", Elm327Protocol.isTransientOptionalError(sample))
        }
        val permanentSamples = listOf(
            "NO DATA", "UNABLE TO CONNECT", "?",
            "7F 01 11", "7F 01 12", "7F0111", "7F0112",
            "7E8 03 7F 01 12", "83 F1 11 7F 01 11 00",
            "7E8 02 7F 01 22", "82 F1 11 7F 01 22", "41 05 7B"
        )
        for (sample in permanentSamples) {
            assertFalse("Expected non-transient: '$sample'", Elm327Protocol.isTransientOptionalError(sample))
        }

        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP))
        completeInit(machine)
        acquireKwp(machine)

        // 5 consecutive transient errors: clears stale at miss #2+, NEVER soft-disables
        val burst = listOf("7F 01 78\r>", "BUS BUSY\r>", "83 F1 11 7F 01 22 99\r>", "STOPPED\r>", "7E8037F0121\r>")
        burst.forEachIndexed { idx, err ->
            val res = runCycleCommands(machine) { cmd ->
                if (cmd == ObdPid.INTAKE_MAP.command) err else validReplyFor(cmd)
            }
            val mapOut = res.first { it.first == ObdPid.INTAKE_MAP.command }.second
            assertEquals("Miss #${idx + 1} stale clear", idx >= 1, ObdPid.INTAKE_MAP in mapOut.clearedPids)
            assertTrue("Transient miss #${idx + 1} must NOT soft-disable", mapOut.unsupportedPids.isEmpty())
        }
        // Recovers immediately on valid reply
        val rec = runCycleCommands(machine).first { it.first == ObdPid.INTAKE_MAP.command }.second
        assertEquals(36, rec.intakeMapKpa)
        assertTrue(rec.unsupportedPids.isEmpty())

        // Mixed 2 transient + 1 NO DATA must clear stale at #2/#3 but NOT disable (only 1 permanent miss)
        val mixed = listOf("7F 01 78\r>", "DATA ERROR\r>", "NO DATA\r>")
        mixed.forEachIndexed { idx, err ->
            val res = runCycleCommands(machine) { cmd ->
                if (cmd == ObdPid.INTAKE_MAP.command) err else validReplyFor(cmd)
            }
            val mapOut = res.first { it.first == ObdPid.INTAKE_MAP.command }.second
            assertEquals(idx >= 1, ObdPid.INTAKE_MAP in mapOut.clearedPids)
            assertTrue("Mixed 2 transient + 1 NO DATA must not disable", mapOut.unsupportedPids.isEmpty())
        }

        // 2 more permanent misses (7F 01 11 then 7F 01 12) reach permanent miss #3 -> soft-disables
        val p2 = runCycleCommands(machine) { cmd ->
            if (cmd == ObdPid.INTAKE_MAP.command) "7F 01 11\r>" else validReplyFor(cmd)
        }.first { it.first == ObdPid.INTAKE_MAP.command }.second
        assertTrue(p2.unsupportedPids.isEmpty())

        val p3 = runCycleCommands(machine) { cmd ->
            if (cmd == ObdPid.INTAKE_MAP.command) "7F 01 12\r>" else validReplyFor(cmd)
        }.first { it.first == ObdPid.INTAKE_MAP.command }.second
        assertEquals(setOf(ObdPid.INTAKE_MAP), p3.unsupportedPids)
    }

    @Test
    fun midPollLvReset_armsOneShot10sKwpTimeoutAndDynamicSlowPoolAdditionProbesImmediately() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        completeInit(machine)
        acquireKwp(machine)

        // Steady-state 0105 uses 2.5s timeout
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        val steadyCool = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, steadyCool.command)
        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, steadyCool.timeoutMs)

        // Mid-poll LV RESET on 0105 re-runs ATE0..AT FE..ATSP0 and arms 1-shot 10s KWP re-acquisition timeout for next 0105
        machine.onIncomingAscii("LV RESET\r\nELM327 v1.5\r\n>")
        for (reinitCmd in Elm327Protocol.BROWNOUT_REINIT_COMMANDS.drop(1)) {
            assertEquals(reinitCmd, machine.nextRequest().command)
            machine.onIncomingAscii("OK\r>")
        }
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("13.9V\r>")
        val reacquireCool = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, reacquireCool.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, reacquireCool.timeoutMs)
        machine.onIncomingAscii("41 05 7E\r>")
        // Following cycle reverts 0105 timeout back to 2.5s and polls RPM after KWP re-acquisition
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        val revertedCool = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, revertedCool.command)
        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, revertedCool.timeoutMs)
        machine.onIncomingAscii("41 05 7E\r>")
        assertEquals(ObdPid.ENGINE_RPM.command, machine.nextRequest().command)
        // LV RESET arriving on an optional PID resets KWP, clears in-flight PID without unsupportedMisses, and restarts pre-lock [ATRV, 0105 (10s)]
        val optResetOut = (machine.onIncomingAscii("LV RESET\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(setOf(ObdPid.ENGINE_RPM), optResetOut.clearedPids)
        assertTrue("LV RESET on optional PID must NOT soft-disable PID", optResetOut.unsupportedPids.isEmpty())

        for (reinitCmd in Elm327Protocol.BROWNOUT_REINIT_COMMANDS.drop(1)) {
            assertEquals(reinitCmd, machine.nextRequest().command)
            machine.onIncomingAscii("OK\r>")
        }
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        val afterOptLvReset = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, afterOptLvReset.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, afterOptLvReset.timeoutMs)
        machine.onIncomingAscii("41 05 7E\r>")

        // Advance to acquiredCycleIndex = 4 (4 % 8 != 3 for DIST_SINCE_DTC) so dynamic slow-pool fallback is exercised
        repeat(4) { runCycleCommands(machine) }

        // Dynamic mid-session slow-pool addition at a non-modulo acquiredCycleIndex triggers immediate first-probe fallback
        machine.setDemandedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.DIST_SINCE_DTC))
        val immediateCycle = runCycleCommands(machine).map { it.first }
        assertTrue(
            "Newly demanded slow PID DIST_SINCE_DTC must probe immediately via !hasPolledOnce fallback: $immediateCycle",
            ObdPid.DIST_SINCE_DTC.command in immediateCycle
        )
        // Next cycle (acquiredCycleIndex = 5, 5 % 8 != 3) must NOT repeat DIST_SINCE_DTC now that hasPolledOnce == true
        val followUpCycle = runCycleCommands(machine).map { it.first }
        assertFalse(
            "Once polled, DIST_SINCE_DTC must wait for its modulo-8 slot: $followUpCycle",
            ObdPid.DIST_SINCE_DTC.command in followUpCycle
        )
    }

    @Test
    fun task9_midCycleResetSignalsOnOptionalPidNeverDisablePidAndRestartCleanlyFrom0105() {
        val demanded = setOf(ObdPid.VEHICLE_SPEED, ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP)
        val machine = Elm327SessionMachine(demanded)
        completeInit(machine)
        acquireKwp(machine)

        // 5 consecutive reset signals (LV RESET, BUS INIT, SEARCHING...) must NEVER increment unsupportedMisses
        val resetPayloads = listOf(
            "LV RESET\r>",
            "BUS INIT: ...ERROR\r>",
            "SEARCHING...\r\nUNABLE TO CONNECT\r>",
            "LV RESET\r\n41 0D 28\r>",
            "SEARCHING...\r\nNO DATA\r>"
        )
        for (payload in resetPayloads) {
            assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
            machine.onIncomingAscii("14.1V\r>")
            assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
            machine.onIncomingAscii("41 05 7B\r>")

            // First optional PID (VEHICLE_SPEED = 010D) receives mid-cycle reset signal
            assertEquals(ObdPid.VEHICLE_SPEED.command, machine.nextRequest().command)
            val ev = machine.onIncomingAscii(payload) as Elm327SessionMachine.IncomingEvent.Completed
            assertEquals("In-flight PID must be cleared on '$payload'", setOf(ObdPid.VEHICLE_SPEED), ev.outcome.clearedPids)
            assertTrue("Mid-cycle reset must NEVER soft-disable PID: ${ev.outcome.unsupportedPids}", ev.outcome.unsupportedPids.isEmpty())

            // Remaining optional PIDs in cycle are aborted; LV RESET re-runs ATE0..ATSP0, then restarts via [ATRV, 0105] with 10s KWP timeout!
            while (!machine.isInitialized) {
                machine.nextRequest()
                machine.onIncomingAscii("OK\r>")
            }
            assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
            machine.onIncomingAscii("14.1V\r>")
            val restartCool = machine.nextRequest()
            assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, restartCool.command)
            assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, restartCool.timeoutMs)
            machine.onIncomingAscii("41 05 7C\r>")
        }

        // Timeout while rxBuffer holds partial BUS INIT (no '>') also resets KWP without incrementing unsupportedMisses
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        machine.onIncomingAscii("41 05 7B\r>")
        assertEquals(ObdPid.VEHICLE_SPEED.command, machine.nextRequest().command)
        machine.onIncomingAscii("BUS INIT: ...")
        val timeoutOut = requireNotNull(machine.onCommandTimeout(ObdPid.VEHICLE_SPEED.command))
        assertEquals(setOf(ObdPid.VEHICLE_SPEED), timeoutOut.clearedPids)
        assertTrue(timeoutOut.unsupportedPids.isEmpty())
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        val afterTimeout = machine.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, afterTimeout.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, afterTimeout.timeoutMs)
    }

    @Test
    fun task16_deterministicFuzzMidCycleResetsAcrossAllOptionalPidsNeverDisableAnyPid() {
        val rng = java.util.Random(0x2026_0304L)
        val demanded = ObdPid.entries.filter { it != ObdPid.COOLANT_TEMP }.toSet()
        val machine = Elm327SessionMachine(demanded)
        completeInit(machine)
        acquireKwp(machine)

        val resets = arrayOf(
            "LV RESET\r>",
            "BUS INIT: ...ERROR\r>",
            "SEARCHING...\r\nUNABLE TO CONNECT\r>",
            "SEARCHING...\r\nNO DATA\r>",
            "LV RESET\r\n41 0C 0B B8\r>"
        )
        val transients = arrayOf("7F 01 78\r>", "7F 01 21\r>", "BUS BUSY\r>", "STOPPED\r>")
        var resetEventsSeen = 0
        var expectTenSecOnNextCoolant = false

        repeat(400) {
            val req = machine.nextRequest()
            if (req.command == Elm327Protocol.CMD_COOLANT_TEMP && expectTenSecOnNextCoolant) {
                assertEquals(
                    "0105 after mid-cycle reset must use 10s KWP timeout",
                    Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS,
                    req.timeoutMs
                )
                expectTenSecOnNextCoolant = false
            }
            val isOptional = req.command != Elm327Protocol.CMD_BATTERY_VOLTS && req.command != Elm327Protocol.CMD_COOLANT_TEMP
            if (isOptional && rng.nextInt(5) == 0) {
                resetEventsSeen++
                if (rng.nextBoolean()) {
                    val ev = machine.onIncomingAscii(resets[rng.nextInt(resets.size)]) as Elm327SessionMachine.IncomingEvent.Completed
                    assertTrue("Reset frame must NEVER populate unsupportedPids", ev.outcome.unsupportedPids.isEmpty())
                } else {
                    machine.onIncomingAscii("BUS INIT: ...")
                    val to = requireNotNull(machine.onCommandTimeout(req.command))
                    assertTrue("Partial reset timeout must NEVER populate unsupportedPids", to.unsupportedPids.isEmpty())
                }
                expectTenSecOnNextCoolant = true
            } else if (isOptional && rng.nextInt(6) == 0) {
                val ev = machine.onIncomingAscii(transients[rng.nextInt(transients.size)]) as Elm327SessionMachine.IncomingEvent.Completed
                assertTrue("Transient error must NEVER populate unsupportedPids", ev.outcome.unsupportedPids.isEmpty())
            } else {
                val ev = machine.onIncomingAscii(validReplyFor(req.command)) as Elm327SessionMachine.IncomingEvent.Completed
                assertTrue("Valid reply must keep unsupportedPids empty", ev.outcome.unsupportedPids.isEmpty())
            }
        }
        assertTrue("Fuzz must exercise substantial mid-cycle resets, saw $resetEventsSeen", resetEventsSeen >= 20)
    }
}
