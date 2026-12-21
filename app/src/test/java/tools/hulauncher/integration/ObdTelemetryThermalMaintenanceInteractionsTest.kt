package tools.hulauncher.integration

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
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WarmupEvent
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.SpeedoDisplay
import tools.hulauncher.ui.components.SpeedoObdSlice
import tools.hulauncher.ui.components.TripDisplay
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.SpeedoMetricFormatter
import tools.hulauncher.ui.components.TripMetricFormatter
import tools.hulauncher.ui.screens.buildSummaryLine
import tools.hulauncher.ui.screens.formatPresetKmLabel
import tools.hulauncher.ui.theme.buildLacettiPalette

class ObdTelemetryThermalMaintenanceInteractionsTest {

    private val nightPalette = buildLacettiPalette(
        isNight = true,
        wallpaperEnabled = true,
        accentHue = 205f,
        textTintMode = TextTintMode.DEFAULT,
        textHue = 195f
    )

    private fun initSession(machine: Elm327SessionMachine): ObdLiveState {
        var state = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTING)
        for (expectedCmd in Elm327Protocol.INIT_COMMANDS) {
            val req = machine.nextRequest()
            assertEquals(expectedCmd, req.command)
            val ev = machine.onIncomingBytes("OK\r>".toByteArray(Charsets.US_ASCII))
            assertTrue(ev is Elm327SessionMachine.IncomingEvent.Completed)
            state = state.applyFrameOutcome((ev as Elm327SessionMachine.IncomingEvent.Completed).outcome)
        }
        assertTrue(machine.isInitialized)
        assertEquals(ObdConnectionStatus.CONNECTED, state.status)
        return state
    }

    private fun feedChunked(
        machine: Elm327SessionMachine,
        response: String,
        chunkSize: Int = 3
    ): Elm327SessionMachine.FrameOutcome {
        val bytes = response.toByteArray(Charsets.US_ASCII)
        var outcome: Elm327SessionMachine.FrameOutcome? = null
        var i = 0
        while (i < bytes.size) {
            val end = minOf(i + chunkSize, bytes.size)
            val slice = bytes.copyOfRange(i, end)
            val ev = machine.onIncomingBytes(slice)
            if (ev is Elm327SessionMachine.IncomingEvent.Completed) {
                outcome = ev.outcome
            }
            i = end
        }
        assertNotNull("Expected completed frame for response: $response", outcome)
        return outcome!!
    }

    // =========================================================================
    // A. Demand-Driven PIDs ([HIGH-1]) -> ELM327 BLE -> ObdLiveState ([LOW-3]) -> 15 Formatters
    // =========================================================================

    @Test
    fun high1DefaultLayoutsAlwaysDemandMilStatusAndPollItIntoDtcCheckFormatter() {
        val emptyDemand = WidgetMetricsEngine.computeRequestedObdPids(emptySet(), WidgetPrefs())
        assertTrue("[HIGH-1] MIL_STATUS must be demanded even with 0 visible widgets", ObdPid.MIL_STATUS in emptyDemand)
        assertTrue(ObdPid.ENGINE_RPM in emptyDemand)
        assertFalse("COOLANT_TEMP is always core heartbeat, not in optional demanded set", ObdPid.COOLANT_TEMP in emptyDemand)

        for (skin in LauncherSkin.entries) {
            val visible = WidgetLayoutEngine.defaultSlotsFor(skin).filter { it.visible }.map { it.type }.toSet()
            val demanded = WidgetMetricsEngine.computeRequestedObdPids(visible, WidgetPrefs())
            assertTrue("Skin $skin default layout must demand MIL_STATUS", ObdPid.MIL_STATUS in demanded)
        }

        val machine = Elm327SessionMachine(emptyDemand)
        var obd = initSession(machine)

        // Pre-lock ACC cycle: strictly [ATRV, 0105] -> 0105 response locks KWP2000 (acquiredCycleIndex = 0)
        assertEquals("ATRV", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "14.1V\r>"))
        assertEquals("0105", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "410578\r>")) // 80°C

        // Cycle 0 (acquiredCycleIndex=0): ATRV, 0105, 010C, plus immediate first-probe slow fallback -> 0101!
        val seenCmds = mutableListOf<String>()
        repeat(8) {
            val req = machine.nextRequest()
            seenCmds += req.command
            val resp = when (req.command) {
                "ATRV" -> "14.2V\r>"
                "0105" -> "41057E\r>"
                "010C" -> "410C0D48\r>" // 850 rpm
                "0101" -> "41 01 82 07 65 00\r>" // MIL ON + 2 DTCs
                else -> "NO DATA\r>"
            }
            obd = obd.applyFrameOutcome(feedChunked(machine, resp))
        }
        assertTrue("Expected 0101 MIL_STATUS polled in session: $seenCmds", "0101" in seenCmds)
        assertEquals(true, obd.milOn)
        assertEquals(2, obd.dtcCount)

        val tile = ObdMetricFormatter.formatTile(ObdMetricKind.DTC_STATUS, obd, null, MaintenanceConfig(), nightPalette)
        assertTrue(tile.hasReading)
        assertTrue(tile.isAlerting)
        assertEquals("CHECK: 2", tile.value)
        assertEquals("CHK:2", tile.compactValue)
        assertEquals("Ошибки", tile.tag)
        assertEquals(nightPalette.danger, tile.valueColor)
    }

    @Test
    fun low3HasLiveReadingsSatisfiedByIntakeTempOrMilOrDtcAloneAndGatedByConnection() {
        val base = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
        assertFalse(base.hasLiveReadings)

        // [LOW-3]: intakeTempC, milOn, or dtcCount alone satisfies hasLiveReadings
        val iatOnly = base.copy(intakeTempC = 22)
        assertTrue(iatOnly.hasLiveReadings)
        assertEquals("22°C", ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_TEMP, iatOnly, null, MaintenanceConfig(), nightPalette).value)

        val milOnly = base.copy(milOn = false)
        assertTrue(milOnly.hasLiveReadings)
        assertEquals("OK (0)", ObdMetricFormatter.formatTile(ObdMetricKind.DTC_STATUS, milOnly, null, MaintenanceConfig(), nightPalette).value)

        val dtcOnly = base.copy(dtcCount = 0)
        assertTrue(dtcOnly.hasLiveReadings)
        assertEquals("OK (0)", ObdMetricFormatter.formatTile(ObdMetricKind.DTC_STATUS, dtcOnly, null, MaintenanceConfig(), nightPalette).value)

        // Gated off when disabled, searching, or only NaN volts
        assertFalse(iatOnly.copy(enabled = false).hasLiveReadings)
        assertFalse(iatOnly.copy(status = ObdConnectionStatus.SEARCHING).hasLiveReadings)
        assertFalse(base.copy(batteryVolts = Double.NaN).hasLiveReadings)
    }

    @Test
    fun chunkedBleBytesPopulateAll12ObdAnd3HybridMetricsAcrossAll15Kinds() {
        val allOptionalPids = ObdPid.entries.filter { it != ObdPid.COOLANT_TEMP }.toSet()
        val machine = Elm327SessionMachine(allOptionalPids)
        var obd = initSession(machine)

        val responses = mapOf(
            "ATRV" to "14.2V\r>",
            "0105" to "41 05 80\r>",        // 88°C (NORMAL)
            "010C" to "41 0C 25 80\r>",     // 2400 rpm
            "010D" to "41 0D 4C\r>",        // 76 km/h
            "0104" to "41 04 6B\r>",        // 42% load
            "0111" to "41 11 47\r>",        // 28% throttle
            "010B" to "41 0B 23\r>",        // 35 kPa ("ХХ")
            "010E" to "41 0E 99\r>",        // +12.5° timing
            "0106" to "41 06 7D\r>",        // -2.3% STFT ("Норма")
            "010F" to "41 0F 3A\r>",        // 18°C IAT
            "0131" to "41 31 11 94\r>",     // 4500 km since DTC
            "0101" to "41 01 00 07 65 00\r>" // MIL off, 0 DTCs
        )

        // Drive enough poll steps (byte-chunked at 2 bytes/chunk) for all fast + slow pools to populate
        repeat(48) {
            val req = machine.nextRequest()
            val frame = responses[req.command] ?: "NO DATA\r>"
            obd = obd.applyFrameOutcome(feedChunked(machine, frame, chunkSize = 2))
        }

        assertEquals(88, obd.coolantTempC)
        assertEquals(14.2, obd.batteryVolts!!, 1e-6)
        assertEquals(2400, obd.rpm)
        assertEquals(76, obd.speedKmh)
        assertEquals(42, obd.engineLoadPct)
        assertEquals(28, obd.throttlePct)
        assertEquals(35, obd.intakeMapKpa)
        assertEquals(12.5, obd.timingAdvanceDeg!!, 1e-6)
        assertEquals(-2.3, obd.shortFuelTrimPct!!, 0.1)
        assertEquals(18, obd.intakeTempC)
        assertEquals(4500, obd.distSinceDtcKm)
        assertEquals(false, obd.milOn)
        assertEquals(0, obd.dtcCount)

        val telemetry = TelemetryState(
            trip = TripSnapshot(distanceKm = 24.6, elapsedMs = 1_800_000L, maxSpeedKmh = 95.0, avgSpeedKmh = 52.0),
            lifetimeGpsKm = 1_500.0,
            lifetimeEngineSec = 108_000L
        )
        val maint = MaintenanceConfig(odometerBaseKm = 140_000.0, serviceIntervalKm = 7_500, serviceStartOdoKm = 138_000.0)

        for (kind in ObdMetricKind.entries) {
            val formatted = ObdMetricFormatter.formatTile(kind, obd, telemetry, maint, nightPalette)
            assertTrue("Expected live reading for ${kind.name}", formatted.hasReading)
            assertFalse("Unexpected dash for ${kind.name}", formatted.value == "—")
        }
        assertEquals("88°C", ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, obd, telemetry, maint, nightPalette).value)
        assertEquals("Заряд", ObdMetricFormatter.formatTile(ObdMetricKind.BATTERY_VOLTS, obd, telemetry, maint, nightPalette).tag)
        assertEquals("ХХ", ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_MAP, obd, telemetry, maint, nightPalette).tag)
        assertEquals("+12.5°", ObdMetricFormatter.formatTile(ObdMetricKind.TIMING_ADVANCE, obd, telemetry, maint, nightPalette).value)
        assertEquals("Норма", ObdMetricFormatter.formatTile(ObdMetricKind.SHORT_FUEL_TRIM, obd, telemetry, maint, nightPalette).tag)
        assertEquals("4 500 км", ObdMetricFormatter.formatTile(ObdMetricKind.OBD_DIST_DTC, obd, telemetry, maint, nightPalette).value)
        assertEquals("141 500 км", ObdMetricFormatter.formatTile(ObdMetricKind.GPS_ODOMETER, obd, telemetry, maint, nightPalette).value)
        assertEquals("4 000 км", ObdMetricFormatter.formatTile(ObdMetricKind.OIL_REMAINING, obd, telemetry, maint, nightPalette).value)
        assertEquals("24.6 км", ObdMetricFormatter.formatTile(ObdMetricKind.TRIP_DISTANCE, obd, telemetry, maint, nightPalette).value)
    }

    @Test
    fun kwpSearchingExtendsTimeoutAndDynamicDemandSwitchClearsRemovedPidsWithoutResettingKwp() {
        val driveDemand = WidgetMetricsEngine.computeRequestedObdPids(
            setOf(WidgetType.OBD_GAUGES),
            WidgetPrefs(obdGaugeSlots = ObdGaugePreset.DRIVE.slots)
        )
        val machine = Elm327SessionMachine(driveDemand)
        var obd = initSession(machine)

        assertEquals("ATRV", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "13.9V\r>"))

        val coolantReq = machine.nextRequest()
        assertEquals("0105", coolantReq.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, coolantReq.timeoutMs)
        val searching = machine.onIncomingBytes("SEARCHING...\r".toByteArray(Charsets.US_ASCII))
        assertEquals(
            Elm327SessionMachine.IncomingEvent.ExtendTimeout("0105", Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS),
            searching
        )
        // Second searching chunk does not re-emit ExtendTimeout
        assertEquals(
            Elm327SessionMachine.IncomingEvent.Ignored,
            machine.onIncomingBytes("BUS INIT: OK\r".toByteArray(Charsets.US_ASCII))
        )
        val locked = machine.onIncomingBytes("410564\r>".toByteArray(Charsets.US_ASCII))
        assertTrue(locked is Elm327SessionMachine.IncomingEvent.Completed)
        obd = obd.applyFrameOutcome((locked as Elm327SessionMachine.IncomingEvent.Completed).outcome)
        assertEquals(60, obd.coolantTempC)

        // Driving PIDs demanded -> fast 1s cadence active once cycle completes
        repeat(6) {
            val req = machine.nextRequest()
            val reply = when (req.command) {
                "ATRV" -> "14.1V\r>"
                "0105" -> "41056E\r>"
                "010D" -> "410D50\r>"
                "010C" -> "410C1F40\r>"
                "0111" -> "411180\r>"
                "0104" -> "410480\r>"
                else -> "410100000000\r>"
            }
            obd = obd.applyFrameOutcome(feedChunked(machine, reply))
        }
        assertEquals(80, obd.speedKmh)

        // Switch preset to DIAGNOSTICS -> removed PIDs (VEHICLE_SPEED, THROTTLE_POS, ENGINE_LOAD) cleared immediately
        val diagDemand = WidgetMetricsEngine.computeRequestedObdPids(
            setOf(WidgetType.OBD_GAUGES),
            WidgetPrefs(obdGaugeSlots = ObdGaugePreset.DIAGNOSTICS.slots)
        )
        val removed = machine.setDemandedPids(diagDemand)
        assertTrue(ObdPid.VEHICLE_SPEED in removed)
        assertTrue(ObdPid.THROTTLE_POS in removed)
        obd = obd.applyClearedPids(removed)
        assertNull(obd.speedKmh)
        assertNull(obd.throttlePct)
        // KWP remains locked (coolant intact, next coolant timeout is standard 2.5s not 10s)
        assertEquals(70, obd.coolantTempC)
    }

    @Test
    fun hybridGpsOilTripMetricsRenderEvenWhenObdIsDisconnected() {
        val offlineObd = ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED)
        val telemetry = TelemetryState(trip = TripSnapshot(distanceKm = 18.4), lifetimeGpsKm = 2_000.0)
        val maint = MaintenanceConfig(odometerBaseKm = 120_000.0, serviceIntervalKm = 7_500, serviceStartOdoKm = 115_000.0)

        for (kind in ObdMetricKind.entries) {
            val f = ObdMetricFormatter.formatTile(kind, offlineObd, telemetry, maint, nightPalette)
            if (kind.requiresObd) {
                assertFalse("OBD kind ${kind.name} must not report live reading offline", f.hasReading)
                assertEquals("—", f.value)
            } else {
                assertTrue("Hybrid kind ${kind.name} must stay live offline", f.hasReading)
            }
        }
        assertEquals("122 000 км", ObdMetricFormatter.formatTile(ObdMetricKind.GPS_ODOMETER, offlineObd, telemetry, maint, nightPalette).value)
        assertEquals("500 км", ObdMetricFormatter.formatTile(ObdMetricKind.OIL_REMAINING, offlineObd, telemetry, maint, nightPalette).value)
        assertEquals("18.4 км", ObdMetricFormatter.formatTile(ObdMetricKind.TRIP_DISTANCE, offlineObd, telemetry, maint, nightPalette).value)
    }

    @Test
    fun extendedPidThresholdBoundariesAssignExactAlertColorsAndTags() {
        val base = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 85)
        val maint = MaintenanceConfig()

        assertEquals(nightPalette.cold, ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_TEMP, base.copy(intakeTempC = -5), null, maint, nightPalette).valueColor)
        assertEquals(nightPalette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_TEMP, base.copy(intakeTempC = 55), null, maint, nightPalette).valueColor)
        assertEquals(nightPalette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_LOAD, base.copy(engineLoadPct = 65), null, maint, nightPalette).barColor)
        assertEquals(nightPalette.danger, ObdMetricFormatter.formatTile(ObdMetricKind.ENGINE_LOAD, base.copy(engineLoadPct = 85), null, maint, nightPalette).barColor)
        assertEquals(nightPalette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.THROTTLE_POS, base.copy(throttlePct = 80), null, maint, nightPalette).barColor)
        assertEquals("Полн.", ObdMetricFormatter.formatTile(ObdMetricKind.INTAKE_MAP, base.copy(intakeMapKpa = 90), null, maint, nightPalette).tag)

        val zeroTiming = ObdMetricFormatter.formatTile(ObdMetricKind.TIMING_ADVANCE, base.copy(timingAdvanceDeg = -0.02), null, maint, nightPalette)
        assertEquals("0.0°", zeroTiming.value)
        assertEquals(nightPalette.warning, ObdMetricFormatter.formatTile(ObdMetricKind.TIMING_ADVANCE, base.copy(timingAdvanceDeg = -6.0), null, maint, nightPalette).valueColor)

        val stftWarn = ObdMetricFormatter.formatTile(ObdMetricKind.SHORT_FUEL_TRIM, base.copy(shortFuelTrimPct = 8.0), null, maint, nightPalette)
        assertEquals("Вним.", stftWarn.tag)
        assertEquals(nightPalette.warning, stftWarn.valueColor)
        val stftDanger = ObdMetricFormatter.formatTile(ObdMetricKind.SHORT_FUEL_TRIM, base.copy(shortFuelTrimPct = -15.5), null, maint, nightPalette)
        assertEquals("Откл.", stftDanger.tag)
        assertEquals(nightPalette.danger, stftDanger.valueColor)

        val milOnlyFault = ObdMetricFormatter.formatTile(ObdMetricKind.DTC_STATUS, base.copy(milOn = true, dtcCount = 0), null, maint, nightPalette)
        assertEquals("CHECK", milOnlyFault.value)
        assertTrue(milOnlyFault.isAlerting)
    }

    // =========================================================================
    // B. Cold Start -> Warmup -> Overheat / Alternator Alerts -> Formatters
    // =========================================================================

    @Test
    fun siberianColdStartToWarmupChimeToOverheatBannerAndFormatterColors() {
        val tracker = EngineWarmupTracker()
        val maint = MaintenanceConfig()
        val tripDisp = TripDisplay(0, 15, 0, 0, 0, 15)

        // -18°C cold start
        var obd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = -18, batteryVolts = 14.3, rpm = 1200)
        assertNull(tracker.onReading(obd.hasLiveReadings, obd.coolantTempC))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)
        assertEquals(CoolantThermalZone.COLD, EngineThermalMonitor.classifyCoolant(obd.coolantTempC))
        assertEquals(nightPalette.cold, ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, obd, null, maint, nightPalette).valueColor)

        // Climbing 49°C -> still armed
        obd = obd.copy(coolantTempC = 49)
        assertNull(tracker.onReading(obd.hasLiveReadings, obd.coolantTempC))

        // Crossing 50°C -> fires one-shot WarmedUp(50)
        obd = obd.copy(coolantTempC = 50)
        assertEquals(WarmupEvent.WarmedUp(50), tracker.onReading(obd.hasLiveReadings, obd.coolantTempC))
        assertEquals(CoolantThermalZone.NORMAL, EngineThermalMonitor.classifyCoolant(obd.coolantTempC))
        assertNull(tracker.onReading(obd.hasLiveReadings, 60))

        // Warm 98°C -> warning color
        obd = obd.copy(coolantTempC = 98)
        assertEquals(CoolantThermalZone.WARM, EngineThermalMonitor.classifyCoolant(obd.coolantTempC))
        assertEquals(nightPalette.warning, TripMetricFormatter.formatCell(TripCellKind.COOLANT_TEMP, tripDisp, maint, obd, nightPalette, false).valueColor)

        // Overheat 104°C -> OVERHEAT alert + danger colors across formatters
        obd = obd.copy(coolantTempC = 104)
        assertTrue(obd.isCoolantAlerting)
        val alert = EngineThermalMonitor.evaluateEmergencyAlert(obd.hasLiveReadings, obd.coolantTempC, obd.batteryVolts, obd.isEngineRunning)
        assertEquals(EngineEmergencyAlert.OVERHEAT, alert)
        assertEquals("ПЕРЕГРЕВ ОЖ • 104°C", EngineThermalMonitor.formatAlertMessage(alert!!, obd.coolantTempC, obd.batteryVolts))
        assertEquals(nightPalette.danger, ObdMetricFormatter.formatTile(ObdMetricKind.COOLANT_TEMP, obd, null, maint, nightPalette).valueColor)
        assertEquals(nightPalette.danger, TripMetricFormatter.formatCell(TripCellKind.COOLANT_TEMP, tripDisp, maint, obd, nightPalette, false).valueColor)
    }

    @Test
    fun warmupTrackerPreventsWarmReconnectFalseChimeAndRearmsStrictlyBelow42C() {
        val tracker = EngineWarmupTracker()
        // Reconnect while engine is already warm (72°C) -> transitions directly to NOTIFIED without firing
        assertNull(tracker.onReading(hasLiveReadings = true, coolantTempC = 72))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)

        // Cooling to 42°C does NOT re-arm; cooling to 41°C re-arms
        assertNull(tracker.onReading(true, 42))
        assertEquals(EngineWarmupTracker.State.NOTIFIED, tracker.state)
        assertNull(tracker.onReading(true, 41))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        // Transient disconnect mid-warmup returns null and preserves ARMED_COLD
        assertNull(tracker.onReading(false, 55))
        assertEquals(EngineWarmupTracker.State.ARMED_COLD, tracker.state)

        // Next live reading >= 50°C fires WarmedUp
        assertEquals(WarmupEvent.WarmedUp(52), tracker.onReading(true, 52))
        tracker.reset()
        assertEquals(EngineWarmupTracker.State.UNKNOWN, tracker.state)
    }

    @Test
    fun emergencyAlertPriorityEscalationAndDismissalSuppression() {
        // Simultaneous overheat + overcharge + alternator fault -> OVERHEAT wins (priority 4)
        assertEquals(
            EngineEmergencyAlert.OVERHEAT,
            EngineThermalMonitor.evaluateEmergencyAlert(true, coolantTempC = 105, batteryVolts = 15.8, engineRunning = true)
        )
        // Normal coolant + 15.5V -> VOLTAGE_HIGH (priority 3)
        val highV = EngineThermalMonitor.evaluateEmergencyAlert(true, coolantTempC = 88, batteryVolts = 15.5, engineRunning = true)
        assertEquals(EngineEmergencyAlert.VOLTAGE_HIGH, highV)
        assertEquals("ПЕРЕЗАРЯД АКБ • 15.5V", EngineThermalMonitor.formatAlertMessage(highV!!, 88, 15.5))

        // Dismissing ALTERNATOR_LOW suppresses itself and lower BATTERY_LOW, but escalates on VOLTAGE_HIGH/OVERHEAT
        assertFalse(EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.ALTERNATOR_LOW, EngineEmergencyAlert.ALTERNATOR_LOW))
        assertFalse(EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.BATTERY_LOW, EngineEmergencyAlert.ALTERNATOR_LOW))
        assertTrue(EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.VOLTAGE_HIGH, EngineEmergencyAlert.ALTERNATOR_LOW))
        assertTrue(EngineThermalMonitor.shouldShowAlert(EngineEmergencyAlert.OVERHEAT, EngineEmergencyAlert.VOLTAGE_HIGH))
    }

    @Test
    fun alternatorFaultWhileRunningVsAccBatteryThresholdsDriveAlertAndCellColors() {
        val maint = MaintenanceConfig()
        val disp = TripDisplay(0, 5, 0, 0, 0, 5)

        // Engine running (rpm=850) at 12.0V -> ALTERNATOR_LOW fault
        val deadAlt = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 85, batteryVolts = 12.0, rpm = 850)
        assertTrue(deadAlt.isEngineRunning)
        assertTrue(deadAlt.isBatteryAlerting)
        val altAlert = EngineThermalMonitor.evaluateEmergencyAlert(deadAlt.hasLiveReadings, deadAlt.coolantTempC, deadAlt.batteryVolts, deadAlt.isEngineRunning)
        assertEquals(EngineEmergencyAlert.ALTERNATOR_LOW, altAlert)
        assertEquals("НЕТ ЗАРЯДА ГЕНЕРАТОРА • 12.0V", EngineThermalMonitor.formatAlertMessage(altAlert!!, deadAlt.coolantTempC, deadAlt.batteryVolts))
        val battTile = ObdMetricFormatter.formatTile(ObdMetricKind.BATTERY_VOLTS, deadAlt, null, maint, nightPalette)
        assertEquals("Тревога", battTile.tag)
        assertEquals(nightPalette.danger, battTile.valueColor)
        assertEquals(nightPalette.danger, TripMetricFormatter.formatCell(TripCellKind.BATTERY_VOLTS, disp, maint, deadAlt, nightPalette, false).valueColor)

        // ACC mode (rpm=0) at 12.0V -> normal ACC, NOT alerting
        val accOk = deadAlt.copy(rpm = 0)
        assertFalse(accOk.isEngineRunning)
        assertFalse(accOk.isBatteryAlerting)
        assertNull(EngineThermalMonitor.evaluateEmergencyAlert(accOk.hasLiveReadings, accOk.coolantTempC, accOk.batteryVolts, accOk.isEngineRunning))
        assertEquals("ACC", ObdMetricFormatter.formatTile(ObdMetricKind.BATTERY_VOLTS, accOk, null, maint, nightPalette).tag)

        // ACC mode at 11.6V -> BATTERY_LOW
        val accLow = accOk.copy(batteryVolts = 11.6)
        assertTrue(accLow.isBatteryAlerting)
        assertEquals(
            EngineEmergencyAlert.BATTERY_LOW,
            EngineThermalMonitor.evaluateEmergencyAlert(accLow.hasLiveReadings, accLow.coolantTempC, accLow.batteryVolts, accLow.isEngineRunning)
        )
    }

    @Test
    fun obdLiveStateCompactDetailedFormattingFallbackCascadeAndNonFiniteSafety() {
        val full = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 86, batteryVolts = 14.16, rpm = 920)
        assertEquals("86° 14.2V", full.formatCompact(ultraNarrow = false))
        assertEquals("86°C", full.formatCompact(ultraNarrow = true))
        assertEquals("ОЖ 86°C • АКБ 14.2V", full.formatDetailed())

        val voltsOnly = full.copy(coolantTempC = null)
        assertEquals("14.2V", voltsOnly.formatCompact())
        assertEquals("АКБ 14.2V", voltsOnly.formatDetailed())

        val rpmOnly = voltsOnly.copy(batteryVolts = null)
        assertEquals("920 об", rpmOnly.formatCompact())
        assertEquals("920 об", rpmOnly.formatDetailed())

        // Non-finite values in FrameOutcome are ignored cleanly
        val poisoned = full.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                batteryVolts = Double.NaN,
                timingAdvanceDeg = Double.POSITIVE_INFINITY,
                shortFuelTrimPct = Double.NEGATIVE_INFINITY,
                nextDelayMs = 1_000L
            )
        )
        assertEquals(14.16, poisoned.batteryVolts!!, 1e-6)
        assertNull(poisoned.timingAdvanceDeg)
        assertNull(poisoned.shortFuelTrimPct)
    }

    // =========================================================================
    // C. Smart Moto-Hours & Speed Arbitration -> Maintenance -> ServiceSchedule
    // =========================================================================

    @Test
    fun smartMotoHoursDistinguishesAccPausedFromRunningAndOfflineFallback() {
        var currentObd = ObdLiveState(
            enabled = true, status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 20, batteryVolts = 12.4, rpm = 0 // ACC only -> false
        )
        val hub = TelemetryHub(
            initialLifetimeEngineSec = 3_600L,
            engineRunningProvider = { currentObd.engineRunningForMotoHours }
        )

        // Seed monotonic baseline
        hub.checkSignalFreshness(10_000L)
        assertEquals(false, currentObd.engineRunningForMotoHours)

        // 20 s in ACC mode -> 0 moto-seconds added
        hub.checkSignalFreshness(30_000L)
        assertEquals(3_600L, hub.currentLifetimeEngineSec())

        // Engine starts (rpm=850, volts=14.1V -> true) -> 25 s added cleanly (quantized <60s idle broadcast)
        currentObd = currentObd.copy(rpm = 850, batteryVolts = 14.1)
        assertEquals(true, currentObd.engineRunningForMotoHours)
        hub.checkSignalFreshness(55_000L)
        assertEquals(3_625L, hub.currentLifetimeEngineSec())

        // OBD disconnects (DISABLED -> null) -> ignition-on fallback counts 15 s
        currentObd = currentObd.copy(enabled = false, status = ObdConnectionStatus.DISABLED)
        assertNull(currentObd.engineRunningForMotoHours)
        hub.checkSignalFreshness(70_000L)
        assertEquals(3_640L, hub.currentLifetimeEngineSec())
    }

    @Test
    fun speedSourceArbitrationSwitchesBetweenObdAndGpsFallbackSeamlessly() {
        val liveObd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, speedKmh = 84)
        // GPS mode always uses GPS
        assertEquals(81 to false, WidgetMetricsEngine.resolveDisplaySpeed(80.6, liveObd.speedKmh, liveObd.hasLiveReadings, SpeedSource.GPS))
        // OBD_WITH_GPS_FALLBACK uses OBD when connected & valid
        assertEquals(84 to true, WidgetMetricsEngine.resolveDisplaySpeed(80.6, liveObd.speedKmh, liveObd.hasLiveReadings, SpeedSource.OBD_WITH_GPS_FALLBACK))
        // OBD drops or speedKmh becomes null -> falls back to GPS seamlessly
        assertEquals(81 to false, WidgetMetricsEngine.resolveDisplaySpeed(80.6, liveObd.speedKmh, false, SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(81 to false, WidgetMetricsEngine.resolveDisplaySpeed(80.6, null, true, SpeedSource.OBD_WITH_GPS_FALLBACK))
        // Hostile NaN/negative GPS clamps to 0
        assertEquals(0 to false, WidgetMetricsEngine.resolveDisplaySpeed(Double.NaN, null, false, SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(0 to false, WidgetMetricsEngine.resolveDisplaySpeed(-15.0, null, false, SpeedSource.GPS))
    }

    @Test
    fun gpsAndMotoHoursDriveOilMaintenanceAcrossOkWarningOverdueIntoFormattersAndSummary() {
        val maint = MaintenanceConfig(
            odometerBaseKm = 140_000.0,
            serviceIntervalKm = 7_500,
            serviceIntervalHours = 250,
            serviceStartOdoKm = 140_000.0,
            serviceStartEngineSec = 0L
        )

        // 1. OK state (3,000 km, 100 h)
        val okStatus = MaintenanceTracker.computeStatus(maint, gpsAccumulatedKm = 3_000.0, totalEngineSeconds = 100L * 3600L)
        assertEquals(ServiceAlertLevel.OK, okStatus.alertLevel)

        // 2. WARNING by moto-hours alone (3,000 km remaining plenty, but 235/250 h -> 15 h <= 20 h warning!)
        val warnHours = MaintenanceTracker.computeStatus(maint, gpsAccumulatedKm = 3_000.0, totalEngineSeconds = 235L * 3600L)
        assertEquals(ServiceAlertLevel.WARNING, warnHours.alertLevel)
        val warnTele = TelemetryState(lifetimeGpsKm = 3_000.0, lifetimeEngineSec = 235L * 3600L)
        val warnTile = ObdMetricFormatter.formatTile(ObdMetricKind.OIL_REMAINING, ObdLiveState(), warnTele, maint, nightPalette)
        assertEquals("Скоро", warnTile.tag)
        assertEquals(nightPalette.warning, warnTile.valueColor)

        // 3. OVERDUE by distance (7,600 km >= 7,500 km) -> "ТО!" across OBD tile, Trip cell, Speedo submetric, summary line
        val overdueTele = TelemetryState(lifetimeGpsKm = 7_600.0, lifetimeEngineSec = 260L * 3600L)
        val overdueTile = ObdMetricFormatter.formatTile(ObdMetricKind.OIL_REMAINING, ObdLiveState(), overdueTele, maint, nightPalette)
        assertEquals("ТО!", overdueTile.value)
        assertTrue(overdueTile.isAlerting)
        assertEquals(nightPalette.danger, overdueTile.valueColor)

        val tripCell = TripMetricFormatter.formatCell(TripCellKind.OIL_REMAINING, TripMetricFormatter.projectDisplay(overdueTele), maint, null, nightPalette, false)
        assertEquals("ТО!", tripCell.value)
        assertEquals(nightPalette.danger, tripCell.valueColor)

        val motoCell = TripMetricFormatter.formatCell(TripCellKind.MOTO_HOURS, TripMetricFormatter.projectDisplay(overdueTele), maint, null, nightPalette, false)
        assertEquals("260 ч", motoCell.value)

        val speedoDisp = SpeedoDisplay(0, "С", 0, 0, false, lifetimeGpsTenthsKm = 76_000, lifetimeEngineMins = 260 * 60)
        val (subText, subColor) = SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OIL_REMAINING, speedoDisp, SpeedoObdSlice(), maint, false, nightPalette)
        assertEquals("ТО!", subText)
        assertEquals(nightPalette.danger, subColor)

        val oilItem = ServiceSchedule.computeItems(maint, 7_600.0, 260L * 3600L).first { it.kind == MaintenanceItemKind.OIL }
        val summary = buildSummaryLine("147 600", oilItem, "7 600", "7 500")
        assertEquals("Одометр: 147 600 км • Масло: 7 600 / 7 500 км • 260 / 250 мч", summary)
    }

    @Test
    fun serviceScheduleAllFourItemsIndependentLifecycleAndSummaryLineFormatting() {
        var cfg = MaintenanceConfig(
            odometerBaseKm = 140_000.0,
            serviceStartOdoKm = 135_000.0,
            grmStartOdoKm = 82_000.0,      // 58,000 / 60,000 -> WARNING (2,000 <= 3,000)
            plugsStartOdoKm = 109_000.0,   // 31,000 / 30,000 -> OVERDUE (+1,000)
            brakeFluidStartOdoKm = 120_000.0 // 20,000 / 40,000 -> OK
        )
        val itemsBefore = ServiceSchedule.computeItems(cfg, gpsAccumulatedKm = 0.0, totalEngineSeconds = 0L).associateBy { it.kind }
        assertEquals(ServiceAlertLevel.WARNING, itemsBefore[MaintenanceItemKind.GRM]!!.alertLevel)
        assertEquals(ServiceAlertLevel.OVERDUE, itemsBefore[MaintenanceItemKind.PLUGS_FILTERS]!!.alertLevel)
        assertEquals(ServiceAlertLevel.OK, itemsBefore[MaintenanceItemKind.BRAKE_FLUID]!!.alertLevel)

        val grmSummary = buildSummaryLine("140 000", itemsBefore[MaintenanceItemKind.GRM]!!, "58 000", "60 000")
        assertTrue(grmSummary.endsWith("• ост. 2 000 км"))
        val plugsSummary = buildSummaryLine("140 000", itemsBefore[MaintenanceItemKind.PLUGS_FILTERS]!!, "31 000", "30 000")
        assertTrue(plugsSummary.endsWith("• просрочено (+1 000 км)"))

        // Mark GRM done -> resets ONLY GRM while leaving Oil, Plugs, BrakeFluid untouched
        cfg = ServiceSchedule.markItemDone(cfg, MaintenanceItemKind.GRM, gpsAccumulatedKm = 0.0, totalEngineSeconds = 0L)
        val itemsAfter = ServiceSchedule.computeItems(cfg, gpsAccumulatedKm = 0.0, totalEngineSeconds = 0L).associateBy { it.kind }
        assertEquals(0.0, itemsAfter[MaintenanceItemKind.GRM]!!.doneKm, 1e-6)
        assertEquals(5_000.0, itemsAfter[MaintenanceItemKind.OIL]!!.doneKm, 1e-6)
        assertEquals(31_000.0, itemsAfter[MaintenanceItemKind.PLUGS_FILTERS]!!.doneKm, 1e-6)
        assertEquals(20_000.0, itemsAfter[MaintenanceItemKind.BRAKE_FLUID]!!.doneKm, 1e-6)

        assertEquals("7.5к", formatPresetKmLabel(7_500))
        assertEquals("60к", formatPresetKmLabel(60_000))
    }

    @Test
    fun telemetryHubSyncLifetimeCountersRestoresOdometerIntoMaintenanceFormatters() {
        val persisted = mutableListOf<Pair<Double, Long>>()
        val hub = TelemetryHub(
            initialLifetimeGpsKm = 10.0,
            initialLifetimeEngineSec = 100L,
            onPersistLifetimeCounters = { km, sec -> persisted += km to sec }
        )

        // Restore valid backup totals
        hub.syncLifetimeCounters(restoreGpsKm = 5_250.0, restoreEngineSec = 540_000L)
        assertEquals(5_250.0, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(540_000L, hub.state.value.lifetimeEngineSec)
        assertEquals(1, persisted.size)

        // NaN gps restore keeps existing value without corruption
        hub.syncLifetimeCounters(restoreGpsKm = Double.NaN, restoreEngineSec = null)
        assertEquals(5_250.0, hub.state.value.lifetimeGpsKm, 1e-6)

        val maint = MaintenanceConfig(odometerBaseKm = 100_000.0)
        val odoCell = TripMetricFormatter.formatCell(TripCellKind.ODOMETER, TripMetricFormatter.projectDisplay(hub.state.value), maint, null, nightPalette, false)
        assertEquals("105 250 км", odoCell.value)
        val motoCell = TripMetricFormatter.formatCell(TripCellKind.MOTO_HOURS, TripMetricFormatter.projectDisplay(hub.state.value), maint, null, nightPalette, false)
        assertEquals("150 ч", motoCell.value)
    }

    // =========================================================================
    // D. 3-Miss Unsupported PID Soft-Disable -> "Н/Д" -> ECU Sleep/Wake Recovery
    // =========================================================================

    @Test
    fun threeMissUnsupportedPidSoftDisablesAndPropagatesNdToAllThreeWidgetFormatters() {
        val demanded = setOf(ObdPid.ENGINE_RPM, ObdPid.DIST_SINCE_DTC)
        val machine = Elm327SessionMachine(demanded)
        var obd = initSession(machine)

        // Lock KWP2000
        assertEquals("ATRV", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "14.1V\r>"))
        assertEquals("0105", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "410578\r>"))

        // Drive cycles where 0131 always answers "NO DATA\r>" until 3 misses soft-disable it
        var distPolls = 0
        repeat(80) {
            if (ObdPid.DIST_SINCE_DTC in obd.unsupportedPids) return@repeat
            val req = machine.nextRequest()
            val resp = when (req.command) {
                "ATRV" -> "14.1V\r>"
                "0105" -> "410578\r>"
                "010C" -> "410C0D48\r>"
                "0131" -> {
                    distPolls++
                    "NO DATA\r>"
                }
                else -> "NO DATA\r>"
            }
            obd = obd.applyFrameOutcome(feedChunked(machine, resp))
        }

        assertEquals(Elm327SessionMachine.OPTIONAL_PID_DISABLE_THRESHOLD, distPolls)
        assertTrue(ObdPid.DIST_SINCE_DTC in obd.unsupportedPids)
        assertTrue("KWP2000 & other PIDs stay live", obd.coolantTempC == 80 && obd.rpm == 850)

        // Verify "Н/Д" / "Нет в ЭБУ" propagation across ALL 3 UI formatters
        val maint = MaintenanceConfig()
        val obdTile = ObdMetricFormatter.formatTile(ObdMetricKind.OBD_DIST_DTC, obd, null, maint, nightPalette)
        assertEquals("Н/Д", obdTile.value)
        assertEquals("Нет в ЭБУ", obdTile.tag)

        val tripCell = TripMetricFormatter.formatCell(TripCellKind.OBD_DIST_DTC, TripDisplay(0, 0, 0, 0, 0, 0), maint, obd, nightPalette, false)
        assertEquals("Н/Д", tripCell.value)

        val speedoSlice = SpeedoObdSlice(hasLive = obd.hasLiveReadings, distUnsupported = ObdPid.DIST_SINCE_DTC in obd.unsupportedPids)
        val (speedoSub, _) = SpeedoMetricFormatter.resolveSubMetric(
            SpeedoSubMetric.OBD_DIST_DTC, SpeedoDisplay(0, "С", 0, 0, false), speedoSlice, maint, false, nightPalette
        )
        assertEquals("OBD Н/Д", speedoSub)
    }

    @Test
    fun validResponseAfterTwoMissesResetsMissCounterAndAvoidsSoftDisable() {
        val machine = Elm327SessionMachine(setOf(ObdPid.VEHICLE_SPEED))
        var obd = initSession(machine)

        // Lock KWP2000
        assertEquals("ATRV", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "14.0V\r>"))
        assertEquals("0105", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "410578\r>"))

        // Cycle 1: valid speed 60 km/h (0x3C)
        var speedStep = 0
        val speedReplies = listOf("410D3C\r>", "NO DATA\r>", "NO DATA\r>", "410D46\r>", "NO DATA\r>")
        while (speedStep < speedReplies.size) {
            val req = machine.nextRequest()
            val resp = when (req.command) {
                "ATRV" -> "14.0V\r>"
                "0105" -> "410578\r>"
                "010D" -> speedReplies[speedStep++]
                else -> "NO DATA\r>"
            }
            obd = obd.applyFrameOutcome(feedChunked(machine, resp))
            if (speedStep == 3) {
                // After 2nd consecutive miss, value cleared but NOT yet unsupported
                assertNull(obd.speedKmh)
                assertFalse(ObdPid.VEHICLE_SPEED in obd.unsupportedPids)
            }
        }
        // After recovery (70 km/h) + 1 single miss, speed still kept & NOT unsupported
        assertEquals(70, obd.speedKmh)
        assertFalse(ObdPid.VEHICLE_SPEED in obd.unsupportedPids)
    }

    @Test
    fun ecuSleepClearsAllEcuPidsAndWakeReprobesPreviouslyUnsupportedPid() {
        val machine = Elm327SessionMachine(setOf(ObdPid.VEHICLE_SPEED))
        var obd = initSession(machine)

        // Lock KWP2000
        assertEquals("ATRV", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "14.1V\r>"))
        assertEquals("0105", machine.nextRequest().command)
        obd = obd.applyFrameOutcome(feedChunked(machine, "410578\r>"))

        // 3 misses soft-disable VEHICLE_SPEED
        repeat(15) {
            if (ObdPid.VEHICLE_SPEED in obd.unsupportedPids) return@repeat
            val req = machine.nextRequest()
            val resp = when (req.command) {
                "ATRV" -> "14.1V\r>"
                "0105" -> "410578\r>"
                else -> "NO DATA\r>"
            }
            obd = obd.applyFrameOutcome(feedChunked(machine, resp))
        }
        assertTrue(ObdPid.VEHICLE_SPEED in obd.unsupportedPids)

        // ECU sleeps: 2 consecutive 0105 misses trigger onEcuSlept() -> clears ECU PIDs, resets unsupportedPids, keeps batteryVolts
        repeat(4) {
            val req = machine.nextRequest()
            val resp = if (req.command == "ATRV") "12.5V\r>" else "NO DATA\r>"
            obd = obd.applyFrameOutcome(feedChunked(machine, resp))
        }
        assertNull(obd.coolantTempC)
        assertTrue(obd.unsupportedPids.isEmpty())
        assertEquals(12.5, obd.batteryVolts!!, 1e-6)

        // ECU wakes up: 0105 succeeds -> VEHICLE_SPEED is re-probed and recovers cleanly
        var recoveredSpeed = false
        repeat(8) {
            val req = machine.nextRequest()
            val resp = when (req.command) {
                "ATRV" -> "14.2V\r>"
                "0105" -> "410582\r>"
                "010D" -> {
                    recoveredSpeed = true
                    "410D5A\r>" // 90 km/h
                }
                else -> "NO DATA\r>"
            }
            obd = obd.applyFrameOutcome(feedChunked(machine, resp))
        }
        assertTrue("Expected VEHICLE_SPEED to be re-probed after ECU wake", recoveredSpeed)
        assertEquals(90, obd.speedKmh)
        assertTrue(obd.unsupportedPids.isEmpty())
    }

    @Test
    fun consecutiveCommandTimeoutsRequestReconnectAndIgnoreStaleTimeoutCmd() {
        val machine = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        val firstReq = machine.nextRequest()
        assertEquals("ATZ", firstReq.command)
        assertEquals(Elm327SessionMachine.ATZ_TIMEOUT_MS, firstReq.timeoutMs)

        // Mismatched/stale command timeout returns null without mutating state
        assertNull(machine.onCommandTimeout("ATE0"))

        // 3 consecutive timeouts during init restart from ATZ each time and flag needsReconnect on #3
        val t1 = machine.onCommandTimeout("ATZ")!!
        assertFalse(t1.needsReconnect)
        assertEquals("ATZ", machine.nextRequest().command)
        val t2 = machine.onCommandTimeout("ATZ")!!
        assertFalse(t2.needsReconnect)
        assertEquals("ATZ", machine.nextRequest().command)
        val t3 = machine.onCommandTimeout("ATZ")!!
        assertTrue(t3.needsReconnect)

        // reset() restores clean ATZ start
        machine.reset()
        assertFalse(machine.isInitialized)
        assertEquals("ATZ", machine.nextRequest().command)
    }
}
