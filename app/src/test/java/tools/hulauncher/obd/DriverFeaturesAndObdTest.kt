package tools.hulauncher.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MilStatus
import tools.hulauncher.domain.ObdBluetoothPermissionPolicy
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.SpeedAlertState
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.ui.components.SpeedoDisplay
import tools.hulauncher.ui.components.SpeedoObdSlice
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.SpeedoMetricFormatter
import tools.hulauncher.ui.screens.HeaderObdSlice
import tools.hulauncher.ui.screens.resolveRussianGreeting
import tools.hulauncher.ui.theme.buildLacettiPalette
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import kotlin.math.abs
import kotlin.random.Random

/**
 * Independent hard-oracle test suite for the demand-driven KWP2000 OBD scheduler (200-cycle
 * fairness & budget invariants, ACC pre-lock safety, graceful 3-miss PID degradation),
 * BigDecimal zero-alloc integer-tenths formatting oracles, driver-assist rules, backup codec,
 * and TelemetryHub lifetime counters.
 */
class DriverFeaturesAndObdTest {

    private val pidByCmd: Map<String, ObdPid> = ObdPid.entries.associateBy { it.command }
    private val priorityFastPids = setOf(ObdPid.VEHICLE_SPEED, ObdPid.ENGINE_RPM)
    private val secondaryFastPids = setOf(
        ObdPid.THROTTLE_POS,
        ObdPid.ENGINE_LOAD,
        ObdPid.INTAKE_MAP,
        ObdPid.TIMING_ADVANCE
    )
    private val slowPids = setOf(
        ObdPid.INTAKE_TEMP,
        ObdPid.MIL_STATUS,
        ObdPid.SHORT_FUEL_TRIM,
        ObdPid.DIST_SINCE_DTC
    )

    private fun validReplyFor(cmd: String): String = when (cmd) {
        "ATRV" -> "14.2V\r>"
        "0105" -> "41 05 82\r>"
        "010C" -> "41 0C 0C 80\r>"
        "010D" -> "41 0D 46\r>"
        "0111" -> "41 11 40\r>"
        "0104" -> "41 04 59\r>"
        "010B" -> "41 0B 24\r>"
        "010E" -> "41 0E 94\r>"
        "010F" -> "41 0F 3F\r>"
        "0101" -> "41 01 00 07 65 00\r>"
        "0106" -> "41 06 84\r>"
        "0131" -> "41 31 04 D2\r>"
        else -> "NO DATA\r>"
    }

    private fun initAndAcquire(sm: Elm327SessionMachine, acquire: Boolean = true) {
        for (cmd in Elm327Protocol.INIT_COMMANDS) {
            assertEquals(cmd, sm.nextRequest().command)
            sm.onIncomingAscii("OK\r>")
        }
        assertTrue(sm.isInitialized)
        if (acquire) {
            assertEquals("ATRV", sm.nextRequest().command)
            sm.onIncomingAscii("14.2V\r>")
            val cool = sm.nextRequest()
            assertEquals("0105", cool.command)
            assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, cool.timeoutMs)
            sm.onIncomingAscii("41 05 82\r>")
        }
    }

    private fun runPollCycle(
        sm: Elm327SessionMachine,
        onOutcome: (Elm327SessionMachine.FrameOutcome) -> Unit = {},
        replyProvider: (String) -> String = ::validReplyFor
    ): Pair<List<Elm327SessionMachine.CommandRequest>, Elm327SessionMachine.FrameOutcome> {
        val reqs = mutableListOf<Elm327SessionMachine.CommandRequest>()
        while (true) {
            val req = sm.nextRequest()
            reqs += req
            val ev = sm.onIncomingAscii(replyProvider(req.command)) as Elm327SessionMachine.IncomingEvent.Completed
            onOutcome(ev.outcome)
            if (ev.outcome.nextDelayMs != Elm327SessionMachine.INTER_PID_DELAY_MS) {
                return reqs to ev.outcome
            }
        }
    }

    @Test
    fun kwp2000AccModePreCaptureSchedulesStrictlyAtrvAndCoolantRegardlessOfDemandedWidgets() {
        val allOptional = ObdPid.entries.filter { it != ObdPid.COOLANT_TEMP }.toSet()
        val demandedSets = listOf(
            emptySet(),
            ObdPid.DEFAULT_DEMANDED,
            allOptional,
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.OBD_GAUGES, WidgetType.TRIP_COMPUTER, WidgetType.SPEEDOMETER),
                widgetPrefs = WidgetPrefs(
                    obdGaugeSlots = ObdGaugePreset.DRIVE.slots,
                    tripObdStripSlots = listOf(ObdMetricKind.TIMING_ADVANCE, ObdMetricKind.SHORT_FUEL_TRIM),
                    tripCells = listOf(TripCellKind.OBD_SPEED, TripCellKind.OBD_DIST_DTC, TripCellKind.ENGINE_RPM),
                    speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                    speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC
                )
            )
        )

        for (demanded in demandedSets) {
            val sm = Elm327SessionMachine(initialDemandedPids = demanded)
            initAndAcquire(sm, acquire = false)
            repeat(20) { cycle ->
                val (reqs, finalOut) = runPollCycle(sm) { cmd ->
                    if (cmd == "ATRV") "12.4V\r>" else "NO DATA\r>"
                }
                assertEquals(
                    "ACC pre-lock cycle $cycle must strictly send [ATRV, 0105]",
                    listOf("ATRV", "0105"),
                    reqs.map { it.command }
                )
                assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, reqs[1].timeoutMs)
                assertEquals(
                    "ACC pre-lock must stay on 3.0s cadence even with driving PIDs demanded",
                    Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS,
                    finalOut.nextDelayMs
                )
            }
        }
    }

    @Test
    fun kwp2000DemandDrivenScheduler200CycleInvariantsAcrossAllPresetsAndWidgetCombos() {
        val scenarios: List<Pair<String, Set<ObdPid>>> = listOf(
            "PRESET_STANDARD" to WidgetMetricsEngine.computeRequestedObdPids(
                setOf(WidgetType.OBD_GAUGES),
                WidgetPrefs(obdGaugeSlots = ObdGaugePreset.STANDARD.slots)
            ),
            "PRESET_DRIVE" to WidgetMetricsEngine.computeRequestedObdPids(
                setOf(WidgetType.OBD_GAUGES),
                WidgetPrefs(obdGaugeSlots = ObdGaugePreset.DRIVE.slots)
            ),
            "PRESET_DIAGNOSTICS" to WidgetMetricsEngine.computeRequestedObdPids(
                setOf(WidgetType.OBD_GAUGES),
                WidgetPrefs(obdGaugeSlots = ObdGaugePreset.DIAGNOSTICS.slots)
            ),
            "PRESET_MILEAGE" to WidgetMetricsEngine.computeRequestedObdPids(
                setOf(WidgetType.OBD_GAUGES),
                WidgetPrefs(obdGaugeSlots = ObdGaugePreset.MILEAGE.slots)
            ),
            "CUSTOM_MAX_ALL_10_OPTIONAL" to ObdPid.entries.filter { it != ObdPid.COOLANT_TEMP }.toSet(),
            "TRIP_2SLOT_PLUS_SPEEDO_OBD" to WidgetMetricsEngine.computeRequestedObdPids(
                setOf(WidgetType.TRIP_COMPUTER, WidgetType.SPEEDOMETER),
                WidgetPrefs(
                    tripObdStripSlots = listOf(ObdMetricKind.INTAKE_MAP, ObdMetricKind.TIMING_ADVANCE),
                    tripCells = listOf(TripCellKind.OBD_SPEED, TripCellKind.OBD_DIST_DTC, TripCellKind.TRIP_DISTANCE),
                    speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                    speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC
                )
            ),
            "NIGHT_HIGHWAY_OBD_SPEED" to WidgetMetricsEngine.computeRequestedObdPids(
                setOf(WidgetType.SPEEDOMETER),
                WidgetPrefs(speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK, speedoSubMetric = SpeedoSubMetric.COOLANT_BATTERY)
            ),
            "NIGHT_HIGHWAY_GPS_ONLY" to WidgetMetricsEngine.computeRequestedObdPids(
                setOf(WidgetType.MAP_3D, WidgetType.SPEEDOMETER),
                WidgetPrefs(speedSource = SpeedSource.GPS, speedoSubMetric = SpeedoSubMetric.GNSS_STATUS)
            ),
            "SECONDARY_FAST_ONLY_4" to secondaryFastPids
        )

        val totalCycles = 200
        for ((name, demanded) in scenarios) {
            val sm = Elm327SessionMachine(initialDemandedPids = demanded)
            initAndAcquire(sm, acquire = true)

            val visits = mutableMapOf<ObdPid, Int>()
            val lastSeenCycle = mutableMapOf<ObdPid, Int>()
            val maxGap = mutableMapOf<ObdPid, Int>()

            val expectedDriving = (ObdPid.VEHICLE_SPEED in demanded) || (ObdPid.THROTTLE_POS in demanded)
            val expectedInterval = if (expectedDriving) {
                Elm327SessionMachine.FAST_DRIVING_POLL_INTERVAL_MS
            } else {
                Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS
            }

            val demandedPriority = demanded.intersect(priorityFastPids)
            val demandedSecondary = demanded.intersect(secondaryFastPids)
            val demandedSlow = demanded.intersect(slowPids)

            for (cycle in 0 until totalCycles) {
                val (reqs, finalOut) = runPollCycle(sm)
                val cmds = reqs.map { it.command }

                // Invariant 1: Core heartbeat [ATRV, 0105] always first; 0105 stays on steady-state 2.5s timeout
                assertEquals("$name c=$cycle first must be ATRV", "ATRV", cmds[0])
                assertEquals("$name c=$cycle second must be 0105", "0105", cmds[1])
                assertEquals(
                    "$name c=$cycle steady 0105 must not revert to 10s KWP search",
                    Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS,
                    reqs[1].timeoutMs
                )

                // Invariant 2: Exact cycle interval (1.0s iff driving PIDs active, else 3.0s)
                assertEquals("$name c=$cycle interval mismatch", expectedInterval, finalOut.nextDelayMs)

                // Invariant 3: No undemanded PIDs, no duplicates within a cycle
                val optionalPids = cmds.drop(2).map { pidByCmd.getValue(it) }
                assertEquals("$name c=$cycle duplicate PID in cycle: $cmds", optionalPids.size, optionalPids.toSet().size)
                assertTrue(
                    "$name c=$cycle polled undemanded PID: ${optionalPids - demanded}",
                    optionalPids.all { it in demanded }
                )

                // Invariant 4: Fast pool strictly <= 3 PIDs/cycle; priority fast PIDs present every cycle
                val fastInCycle = optionalPids.filter { it.isFast }
                val slowInCycle = optionalPids.filter { !it.isFast }
                assertTrue("$name c=$cycle fast pool > 3: $fastInCycle", fastInCycle.size <= 3)
                assertTrue("$name c=$cycle slow piggyback > 1: $slowInCycle", slowInCycle.size <= 1)
                for (prio in demandedPriority) {
                    assertTrue("$name c=$cycle priority PID $prio missing", prio in fastInCycle)
                }

                for (pid in optionalPids) {
                    visits[pid] = (visits[pid] ?: 0) + 1
                    val prev = lastSeenCycle[pid]
                    if (prev != null) {
                        val gap = cycle - prev
                        maxGap[pid] = maxOf(maxGap[pid] ?: 0, gap)
                    }
                    lastSeenCycle[pid] = cycle
                }
            }

            // Invariant 5: Round-robin fairness & bounded starvations over 200 cycles
            for (prio in demandedPriority) {
                assertEquals("$name priority $prio must run all $totalCycles cycles", totalCycles, visits[prio])
            }
            if (demandedSecondary.isNotEmpty()) {
                val secCounts = demandedSecondary.map { visits[it] ?: 0 }
                assertTrue("$name every secondary fast PID must be visited", secCounts.all { it > 0 })
                assertTrue(
                    "$name secondary fast round-robin unfair: $secCounts",
                    secCounts.max() - secCounts.min() <= 1
                )
                val remainingFast = 3 - demandedPriority.size
                val maxAllowedGap = (demandedSecondary.size + remainingFast - 1) / remainingFast + 1
                for (sec in demandedSecondary) {
                    assertTrue(
                        "$name secondary $sec max gap ${maxGap[sec]} > $maxAllowedGap",
                        (maxGap[sec] ?: 0) <= maxAllowedGap
                    )
                }
            }
            for (slow in demandedSlow) {
                val count = visits[slow] ?: 0
                assertTrue("$name slow PID $slow starved ($count visits in $totalCycles cycles)", count >= 24)
                assertTrue("$name slow PID $slow gap ${maxGap[slow]} > 8 cycles", (maxGap[slow] ?: 0) <= 8)
            }
        }
    }

    @Test
    fun unsupportedPidGracefulDegradation1MissStale2MissClear3MissDisableWithoutKwpReset() {
        val allOptional = ObdPid.entries.filter { it != ObdPid.COOLANT_TEMP }
        val palette = buildLacettiPalette(
            isNight = true,
            wallpaperEnabled = true,
            accentHue = 205f,
            textTintMode = TextTintMode.DEFAULT,
            textHue = 195f
        )

        // Verify EVERY optional PID degrades cleanly (1=stale, 2=clear, 3=soft-disable & Н/Д) without disturbing healthy PIDs
        for (failingPid in allOptional) {
            val healthyPid = if (failingPid == ObdPid.ENGINE_RPM) ObdPid.VEHICLE_SPEED else ObdPid.ENGINE_RPM
            val sm = Elm327SessionMachine(initialDemandedPids = setOf(failingPid, healthyPid))
            initAndAcquire(sm, acquire = true)

            var live = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
            // Seed valid initial readings across every command in 10 cycles so both PIDs & core readings populate
            repeat(10) {
                runPollCycle(sm, onOutcome = { live = live.applyFrameOutcome(it) })
            }
            // Now inject NO DATA strictly for failingPid while healthyPid + 0105 stay healthy
            var failPolls = 0
            var clearedOn1 = false
            var clearedOn2 = false
            var disabledOn2 = false
            var disabledOn3 = false

            repeat(40) {
                while (true) {
                    val req = sm.nextRequest()
                    if (req.command == "0105") {
                        assertEquals(
                            "Failing $failingPid must NEVER tear down KWP2000 steady-state timeout",
                            Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS,
                            req.timeoutMs
                        )
                    }
                    val reply = if (req.command == failingPid.command) {
                        failPolls++
                        "NO DATA\r>"
                    } else {
                        validReplyFor(req.command)
                    }
                    val out = (sm.onIncomingAscii(reply) as Elm327SessionMachine.IncomingEvent.Completed).outcome
                    live = live.applyFrameOutcome(out)
                    if (req.command == failingPid.command) {
                        when (failPolls) {
                            1 -> clearedOn1 = failingPid in out.clearedPids
                            2 -> {
                                clearedOn2 = failingPid in out.clearedPids
                                disabledOn2 = failingPid in out.unsupportedPids
                            }
                            3 -> disabledOn3 = failingPid in out.unsupportedPids
                        }
                    }
                    if (out.nextDelayMs != Elm327SessionMachine.INTER_PID_DELAY_MS) break
                }
            }

            assertEquals("$failingPid must stop polling after exactly 3 misses", 3, failPolls)
            assertFalse("$failingPid miss #1 must keep stale value", clearedOn1)
            assertTrue("$failingPid miss #2 must clear display value", clearedOn2)
            assertFalse("$failingPid miss #2 must NOT soft-disable yet", disabledOn2)
            assertTrue("$failingPid miss #3 must soft-disable for session", disabledOn3)
            assertTrue("$failingPid must appear in ObdLiveState.unsupportedPids", failingPid in live.unsupportedPids)
            assertFalse("Healthy $healthyPid must NOT be marked unsupported", healthyPid in live.unsupportedPids)
            assertEquals("Healthy coolant must stay live", 90, live.coolantTempC)

            // UI formatter must surface "Н/Д" / "Нет в ЭБУ" for the disabled PID
            val metricKind = ObdMetricKind.entries.first { it.requiredPid == failingPid }
            val fmt = ObdMetricFormatter.formatTile(metricKind, live, null, MaintenanceConfig(), palette)
            assertEquals("Disabled $failingPid must render Н/Д", "Н/Д", fmt.value)
            assertEquals("Нет в ЭБУ", fmt.tag)

            // Dynamic remove + re-add resets soft-disabled probe state cleanly without KWP reset
            assertEquals(setOf(failingPid), sm.setDemandedPids(setOf(healthyPid)))
            assertEquals(emptySet<ObdPid>(), sm.setDemandedPids(setOf(healthyPid, failingPid)))
            var polledAgain = false
            repeat(10) {
                val (reqs, _) = runPollCycle(sm)
                if (reqs.any { it.command == failingPid.command }) polledAgain = true
            }
            assertTrue("Re-adding $failingPid must re-enable probing", polledAgain)
        }

        // ECU sleep (2 consecutive 0105 misses) clears ALL 11 ECU PIDs, resets unsupportedPids, and re-arms 10s KWP window
        val sm = Elm327SessionMachine(initialDemandedPids = setOf(ObdPid.VEHICLE_SPEED, ObdPid.DIST_SINCE_DTC))
        initAndAcquire(sm, acquire = true)
        var live = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
        repeat(20) {
            runPollCycle(sm, onOutcome = { live = live.applyFrameOutcome(it) }) { cmd ->
                if (cmd == "0131") "NO DATA\r>" else validReplyFor(cmd)
            }
        }
        assertTrue(ObdPid.DIST_SINCE_DTC in live.unsupportedPids)
        assertEquals(70, live.speedKmh)

        runPollCycle(sm, onOutcome = { live = live.applyFrameOutcome(it) }) { cmd ->
            if (cmd == "ATRV") "12.4V\r>" else "NO DATA\r>"
        }
        assertEquals("1st 0105 miss must keep stale speed", 70, live.speedKmh)

        runPollCycle(sm, onOutcome = { live = live.applyFrameOutcome(it) }) { cmd ->
            if (cmd == "ATRV") "12.3V\r>" else "NO DATA\r>"
        }
        assertNull(live.coolantTempC)
        assertNull(live.speedKmh)
        assertTrue("ECU sleep must clear unsupportedPids", live.unsupportedPids.isEmpty())
        assertEquals(12.3, live.batteryVolts!!, 1e-9)

        // Next 0105 gets full 10s KWP search timeout
        assertEquals("ATRV", sm.nextRequest().command)
        sm.onIncomingAscii("14.1V\r>")
        val wakeCool = sm.nextRequest()
        assertEquals("0105", wakeCool.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, wakeCool.timeoutMs)
    }

    @Test
    fun zeroAllocIntegerTenthsFormattingOraclesMatchBigDecimalAcrossMinus500ToPlus500() {
        val palette = buildLacettiPalette(
            isNight = true,
            wallpaperEnabled = true,
            accentHue = 205f,
            textTintMode = TextTintMode.DEFAULT,
            textHue = 195f
        )
        val dummySpeedo = SpeedoDisplay(0, "С", 0, 0, false)
        val cfg = MaintenanceConfig()

        for (tenths in -500..500) {
            val bd = BigDecimal.valueOf(tenths.toLong(), 1)
            val expectedVolts = "${bd.toPlainString()}V"
            val dVal = tenths / 10.0

            // 1) ObdLiveState.formatVolts & ObdLiveState.batteryText
            assertEquals("ObdLiveState.formatVolts($dVal)", expectedVolts, ObdLiveState.formatVolts(dVal))
            val live = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = dVal)
            assertEquals("ObdLiveState.batteryText($dVal)", expectedVolts, live.batteryText)

            // 2) DashboardModels HeaderObdSlice.batteryText
            val headerSlice = HeaderObdSlice(
                hasLiveReadings = true,
                isAlerting = false,
                coolantTempC = null,
                batteryTenths = tenths,
                rpmText = null,
                milOn = null,
                dtcCount = null
            )
            assertEquals("HeaderObdSlice.batteryText($tenths)", expectedVolts, headerSlice.batteryText)

            // 3) Speedometer COOLANT_BATTERY sub-metric tenths formatting
            val (subText, _) = SpeedoMetricFormatter.resolveSubMetric(
                subMetric = SpeedoSubMetric.COOLANT_BATTERY,
                display = dummySpeedo,
                obd = SpeedoObdSlice(hasLive = true, batteryTenths = tenths),
                maintenanceConfig = cfg,
                veryCompact = false,
                palette = palette
            )
            assertEquals("SpeedoSubMetric batteryText($tenths)", "АКБ $expectedVolts", subText)

            // 4) Signed tenths formatting in WidgetMetricFormatters (TIMING_ADVANCE ° and SHORT_FUEL_TRIM %)
            val expectedSignedBase = when {
                tenths == 0 -> "0.0"
                tenths > 0 -> "+${bd.toPlainString()}"
                else -> bd.toPlainString()
            }
            val timingFmt = ObdMetricFormatter.formatTile(
                ObdMetricKind.TIMING_ADVANCE,
                ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, timingAdvanceDeg = dVal),
                null,
                cfg,
                palette
            )
            assertEquals("TIMING_ADVANCE($dVal)", "$expectedSignedBase°", timingFmt.value)

            val stftFmt = ObdMetricFormatter.formatTile(
                ObdMetricKind.SHORT_FUEL_TRIM,
                ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, shortFuelTrimPct = dVal),
                null,
                cfg,
                palette
            )
            assertEquals("SHORT_FUEL_TRIM($dVal)", "$expectedSignedBase%", stftFmt.value)
        }

        // Sub-0.05 negative/positive deadband must render unsigned "0.0" (never "-0.0")
        assertEquals("0.0V", ObdLiveState.formatVolts(-0.04))
        assertEquals("0.0V", ObdLiveState.formatVolts(0.04))
        assertEquals(
            "0.0°",
            ObdMetricFormatter.formatTile(
                ObdMetricKind.TIMING_ADVANCE,
                ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, timingAdvanceDeg = -0.04),
                null,
                cfg,
                palette
            ).value
        )
    }

    @Test
    fun obdLiveStateLiveGatingEngineRunningBoundariesAndOutcomeMutationInvariants() {
        // Disabled or non-CONNECTED states gate all live readings & alerts off
        for (status in ObdConnectionStatus.entries) {
            val s = ObdLiveState(
                enabled = status == ObdConnectionStatus.CONNECTED,
                status = status,
                coolantTempC = 112,
                batteryVolts = 11.1,
                rpm = 950
            )
            if (status == ObdConnectionStatus.CONNECTED) {
                assertTrue(s.hasLiveReadings)
                assertTrue(s.isAlerting)
            } else {
                assertFalse("Status $status must gate hasLiveReadings off", s.hasLiveReadings)
                assertFalse("Status $status must gate isAlerting off", s.isAlerting)
                assertNull(s.engineRunningForMotoHours)
            }
        }

        val disabledConnected = ObdLiveState(enabled = false, status = ObdConnectionStatus.CONNECTED, coolantTempC = 110, batteryVolts = 11.0, rpm = 900)
        assertFalse(disabledConnected.hasLiveReadings)
        assertFalse(disabledConnected.isEngineRunning)
        assertNull(disabledConnected.engineRunningForMotoHours)

        // All 13 live fields (including intakeTempC, milOn, dtcCount) activate hasLiveReadings; non-finite fields alone do not
        val emptyLive = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
        assertFalse(emptyLive.hasLiveReadings)
        val singleLiveFields = listOf(
            emptyLive.copy(coolantTempC = 85),
            emptyLive.copy(batteryVolts = 14.1),
            emptyLive.copy(rpm = 800),
            emptyLive.copy(intakeTempC = 22),
            emptyLive.copy(milOn = true),
            emptyLive.copy(dtcCount = 2),
            emptyLive.copy(speedKmh = 60),
            emptyLive.copy(engineLoadPct = 35),
            emptyLive.copy(throttlePct = 18),
            emptyLive.copy(intakeMapKpa = 32),
            emptyLive.copy(timingAdvanceDeg = 10.5),
            emptyLive.copy(shortFuelTrimPct = -1.6),
            emptyLive.copy(distSinceDtcKm = 1_250)
        )
        singleLiveFields.forEach { assertTrue(it.hasLiveReadings) }
        val nonLiveAlone = listOf(
            emptyLive.copy(batteryVolts = Double.NaN),
            emptyLive.copy(timingAdvanceDeg = Double.POSITIVE_INFINITY),
            emptyLive.copy(shortFuelTrimPct = Double.NEGATIVE_INFINITY)
        )
        nonLiveAlone.forEach { assertFalse(it.hasLiveReadings) }

        // Exhaustive isEngineRunning boundary sweep: explicit RPM is authoritative; volts >= 13.3 fallback when RPM absent
        for (rpm in listOf(null, 0, 299, 300, 301, 850)) {
            for (vTenths in listOf(null, 118, 124, 132, 133, 144)) {
                val volts = vTenths?.let { it / 10.0 }
                val st = emptyLive.copy(coolantTempC = 80, rpm = rpm, batteryVolts = volts)
                val expectedRunning = if (rpm != null) rpm > 300 else (volts != null && volts >= 13.3)
                val expectedMoto = if (rpm == null && volts == null) null else expectedRunning
                assertEquals("isEngineRunning(rpm=$rpm, V=$volts)", expectedRunning, st.isEngineRunning)
                assertEquals("engineRunningForMotoHours(rpm=$rpm, V=$volts)", expectedMoto, st.engineRunningForMotoHours)
            }
        }

        // applyFrameOutcome + non-finite rejection + applyClearedPids identity preservation
        val connecting = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTING)
        val afterInit = connecting.applyFrameOutcome(Elm327SessionMachine.FrameOutcome(initializedNow = true, nextDelayMs = 350L))
        assertEquals(ObdConnectionStatus.CONNECTED, afterInit.status)
        val populated = afterInit.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                batteryVolts = 14.2, coolantTempC = 89, rpm = 2_400, intakeTempC = 25,
                milStatus = MilStatus(true, 3), speedKmh = 78, engineLoadPct = 44,
                throttlePct = 21, intakeMapKpa = 48, timingAdvanceDeg = 14.5,
                shortFuelTrimPct = -2.3, distSinceDtcKm = 4_321, nextDelayMs = 350L
            )
        )
        val afterNaN = populated.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                batteryVolts = Double.NaN,
                timingAdvanceDeg = Double.POSITIVE_INFINITY,
                shortFuelTrimPct = Double.NEGATIVE_INFINITY,
                nextDelayMs = 350L
            )
        )
        assertEquals(14.2, afterNaN.batteryVolts!!, 1e-9)
        assertEquals(14.5, afterNaN.timingAdvanceDeg!!, 1e-9)
        assertEquals(-2.3, afterNaN.shortFuelTrimPct!!, 1e-9)
        assertTrue("No-op applyClearedPids must return identical instance", populated === populated.applyClearedPids(emptySet()))

        val clearedAll = populated.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(clearBatteryVolts = true, clearedPids = ObdPid.entries.toSet(), nextDelayMs = 3_000L)
        )
        assertNull(clearedAll.batteryVolts)
        assertNull(clearedAll.coolantTempC)
        assertNull(clearedAll.rpm)
        assertNull(clearedAll.milOn)
        assertNull(clearedAll.dtcCount)
        assertNull(clearedAll.distSinceDtcKm)
    }

    @Test
    fun speedLimitPresetsBlackIceMatrixAutoLaunchQuickActionsAndSwipeGeometryOracles() {
        // 1) Cyclic group Z_4 on SpeedLimitPreset.next()
        for (p in SpeedLimitPreset.entries) {
            assertEquals("next^4 must be identity for $p", p, p.next().next().next().next())
        }
        assertEquals(SpeedLimitPreset.HIGHWAY_108, SpeedLimitPreset.CITY_78.next())
        assertEquals(SpeedLimitPreset.EXPRESS_128, SpeedLimitPreset.HIGHWAY_108.next())
        assertEquals(SpeedLimitPreset.OFF, SpeedLimitPreset.EXPRESS_128.next())
        assertEquals(SpeedLimitPreset.CITY_78, SpeedLimitPreset.OFF.next())

        // Exhaustive speed alert sweep -20..250 km/h across all 4 presets
        for (preset in SpeedLimitPreset.entries) {
            for (speed in -20..250) {
                val expected = when {
                    preset.limitKmh <= 0 || speed <= 0 -> SpeedAlertState.NORMAL
                    speed >= preset.limitKmh -> SpeedAlertState.EXCEEDING
                    speed >= preset.limitKmh - 5 -> SpeedAlertState.APPROACHING
                    else -> SpeedAlertState.NORMAL
                }
                assertEquals("Speed alert mismatch speed=$speed preset=$preset", expected, DriverAssistRules.evaluateSpeedAlert(speed, preset))
            }
        }

        // 2) Exhaustive 2D Black-Ice matrix: -30..+20°C × WMO 0..99 (5,100 combinations)
        for (tempC in -30..20) {
            for (wmo in 0..99) {
                val freezingPrecip = wmo == 56 || wmo == 57 || wmo == 66 || wmo == 67
                val wetOrFog = wmo == 45 || wmo == 48 || wmo in 51..86 || wmo in 95..99
                val expected = when {
                    freezingPrecip && tempC in -12..2 -> BlackIceRisk.HIGH
                    wetOrFog && tempC in -5..3 -> BlackIceRisk.HIGH
                    tempC in -4..3 -> BlackIceRisk.CAUTION
                    else -> BlackIceRisk.NONE
                }
                assertEquals("BlackIce mismatch T=$tempC wmo=$wmo", expected, DriverAssistRules.evaluateBlackIceRisk(tempC, wmo))
            }
        }

        // 3) AutoLaunchTarget & QuickActionKind domain catalog invariants
        assertEquals(4, AutoLaunchTarget.entries.size)
        assertTrue(AutoLaunchTarget.entries.all { it.labelRu.isNotBlank() })
        assertEquals(4, AutoLaunchTarget.entries.map { it.labelRu }.toSet().size)

        assertEquals(14, QuickActionKind.entries.size)
        assertTrue(QuickActionKind.entries.all { it.titleRu.isNotBlank() && it.subtitleRu.isNotBlank() })
        assertEquals(14, QuickActionKind.entries.map { "${it.titleRu}|${it.subtitleRu}" }.toSet().size)

        // 4) Exhaustive 24h × Day/Night Russian greeting & vehicle name sanitization oracle
        for (hour in 0..23) {
            for (isNight in listOf(false, true)) {
                val neutral = resolveRussianGreeting(hour, isNight, "   \t\r\n ")
                val named = resolveRussianGreeting(hour, isNight, "  Lacetti\n1.6  ")
                val expectedPrefix = when {
                    hour in 5..11 -> "Доброе утро"
                    hour in 17..22 || (hour == 16 && isNight) -> "Добрый вечер"
                    hour in 12..16 -> "Добрый день"
                    else -> "Ночной режим"
                }
                assertTrue("Neutral greeting $hour/$isNight: '$neutral'", neutral.startsWith(expectedPrefix))
                assertEquals("$expectedPrefix • Lacetti 1.6", named)
            }
        }

        // 5) Seeded 500-case geometric slope oracle for drawer open & close gestures
        val rng = Random(20261128)
        val width = 1280f
        val edgeZone = 60f
        val edgeThresh = 40f
        val bodyThresh = 80f
        repeat(500) {
            val startX = rng.nextFloat() * 1400f - 50f
            val dx = rng.nextFloat() * 500f - 250f
            val dy = rng.nextFloat() * 300f - 150f
            val consumed = rng.nextBoolean()
            val expectedOpen = if (dx >= 0f) {
                false
            } else if (startX >= width - edgeZone) {
                abs(dx) >= edgeThresh && abs(dx) > abs(dy) * 1.35f
            } else {
                !consumed && abs(dx) >= bodyThresh && abs(dx) > abs(dy) * 1.55f
            }
            assertEquals(
                expectedOpen,
                DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(startX, width, dx, dy, edgeZone, edgeThresh, bodyThresh, consumed)
            )
            val expectedClose = !consumed && dx > 0f && dx >= bodyThresh && dx > abs(dy) * 1.50f
            assertEquals(
                expectedClose,
                DriverAssistRules.shouldTriggerLeftToRightDrawerClose(dx, dy, bodyThresh, consumed)
            )
        }
    }

    @Test
    fun settingsBackupCodecV1V2V3RoundTripMigrationAndAdversarialSanitization() {
        val customWidgetPrefs = WidgetPrefs(
            obdGaugeSlots = ObdGaugePreset.DRIVE.slots,
            tripObdStripSlots = listOf(ObdMetricKind.COOLANT_TEMP, ObdMetricKind.OBD_DIST_DTC),
            tripCells = listOf(TripCellKind.OBD_SPEED, TripCellKind.ODOMETER, TripCellKind.OIL_REMAINING),
            speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
            speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC,
            quickActionSlots = listOf(
                QuickActionKind.YANDEX_MAPS,
                QuickActionKind.RADIO_FM,
                QuickActionKind.NIGHT_HIGHWAY,
                QuickActionKind.CAR_SCANNER,
                QuickActionKind.SETTINGS
            ),
            weatherDetailMode = WeatherDetailMode.PRESSURE_AND_WIND
        )
        val snapshot = SettingsBackupSnapshot(
            skin = LauncherSkin.TEYES_COCKPIT,
            accentHue = 145f,
            textTintMode = TextTintMode.CUSTOM_HUE,
            textHue = 42f,
            themeOverride = ThemeOverrideMode.NIGHT,
            wallpaperEnabled = false,
            slotsBySkin = LauncherSkin.entries.associateWith { WidgetLayoutEngine.defaultSlotsFor(it) },
            pinnedPackages = listOf("ru.yandex.yandexmaps", "ru.yandex.music", "com.ovz.carscanner.rustore"),
            radioPresetsTenths = listOf(910, 956, 1005, 1043),
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            autoLaunchTarget = AutoLaunchTarget.YANDEX_MAPS,
            obdLiveEnabled = true,
            tripCardMode = TripCardMode.SERVICE,
            maintenanceConfig = MaintenanceConfig(
                odometerBaseKm = 142_000.0,
                serviceIntervalKm = 5_000,
                serviceIntervalHours = 200,
                serviceStartOdoKm = 141_200.0,
                serviceStartEngineSec = 72_000L,
                grmIntervalKm = 60_000,
                grmStartOdoKm = 110_000.0,
                plugsIntervalKm = 30_000,
                plugsStartOdoKm = 130_000.0,
                brakeFluidIntervalKm = 40_000,
                brakeFluidStartOdoKm = 120_000.0,
                osagoExpiryEpochDay = 20_750L
            ),
            totalGpsDistanceKm = 512.5,
            totalEngineSeconds = 95_000L,
            warmupChimeEnabled = true,
            autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 90, nightPercent = 20),
            radioCustomLabels = mapOf(1043 to "Comedy", 1058 to "Сибирь"),
            widgetPrefs = customWidgetPrefs,
            vehicleName = "  Lacetti\nJ200  "
        )

        val tempDir = Files.createTempDirectory("lacetti-backup-hard").toFile()
        try {
            val backupFile = File(tempDir, "hulauncher/backup.json")
            assertTrue(SettingsBackupCodec.writeAtomic(backupFile, snapshot))
            val restored = SettingsBackupCodec.readBounded(backupFile)
            assertNotNull(restored)
            assertEquals(snapshot.copy(vehicleName = "Lacetti J200"), restored)

            // RadioController live reload
            val radio = RadioController(initialFreqTenths = 1023, onDispatchCommand = {})
            radio.reloadPresets(restored!!.radioPresetsTenths)
            assertEquals(listOf(910, 956, 1005, 1043), radio.state.value.presetsTenths)

            // Oversize & corrupt rejection
            val hugeFile = File(tempDir, "huge.json")
            hugeFile.writeBytes(ByteArray(SettingsBackupCodec.MAX_BACKUP_BYTES + 1) { 'A'.code.toByte() })
            assertNull(SettingsBackupCodec.readBounded(hugeFile))
            assertNull(SettingsBackupCodec.decode("""{"schemaVersion":999}"""))
            assertNull(SettingsBackupCodec.decode("{not-json"))

            // Legacy v1 migration seeds missing extended start odometers to current total (0 false OVERDUE alerts)
            val legacyV1 = SettingsBackupCodec.decode(
                """
                {
                  "schemaVersion": 1,
                  "skin": "AMBIENT_HORIZON",
                  "maintenance": {
                    "odometerBaseKm": 157975.0,
                    "serviceStartOdoKm": 155000.0,
                    "totalGpsDistanceKm": 12.5,
                    "totalEngineSeconds": 72000
                  }
                }
                """.trimIndent()
            )!!
            val v1Items = ServiceSchedule.computeItems(legacyV1.maintenanceConfig, legacyV1.totalGpsDistanceKm, legacyV1.totalEngineSeconds)
            assertTrue(v1Items.all { it.alertLevel == ServiceAlertLevel.OK })
            for (kind in listOf(MaintenanceItemKind.GRM, MaintenanceItemKind.PLUGS_FILTERS, MaintenanceItemKind.BRAKE_FLUID)) {
                assertEquals(0.0, v1Items.first { it.kind == kind }.doneKm, 0.01)
            }
            assertEquals(WidgetPrefs(), legacyV1.widgetPrefs)
            assertEquals("", legacyV1.vehicleName)

            // Dirty v3 injection / overflow sanitization
            val overflow = (1..20).joinToString(",") { "\"BAD_$it\"" }
            val dirtyV3 = SettingsBackupCodec.decode(
                """
                {
                  "schemaVersion": 3,
                  "skin": "UNKNOWN",
                  "vehicleName": null,
                  "pinnedPackages": ["..", null, "../evil", "ru.yandex.maps", "bad|pkg", "${"a".repeat(200)}"],
                  "radioPresetsTenths": [910, 99999, -5, 1043],
                  "autoBrightness": {"enabled": true, "dayPercent": 999, "nightPercent": -5},
                  "radioCustomLabels": {"500": "Bad", "1043": "Com|edy=1\n23456789", "1058": null},
                  "widgetPrefs": {
                    "obdGaugeSlots": [null, "OBD_SPEED,TIMING_ADVANCE", "OBD_DIST_DTC", "OBD_DIST_DTC"],
                    "tripObdStripSlots": [$overflow, "INTAKE_MAP"],
                    "speedSource": "WARP",
                    "speedoSubMetric": null
                  }
                }
                """.trimIndent()
            )!!
            assertEquals("", dirtyV3.vehicleName)
            assertEquals(listOf("ru.yandex.maps"), dirtyV3.pinnedPackages)
            assertEquals(AutoBrightnessConfig(true, 100, 10), dirtyV3.autoBrightness)
            assertEquals(mapOf(1043 to "Comedy123456"), dirtyV3.radioCustomLabels)
            assertEquals(WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS, dirtyV3.widgetPrefs.tripObdStripSlots)
            assertEquals(SpeedSource.GPS, dirtyV3.widgetPrefs.speedSource)
            assertEquals(SpeedoSubMetric.GNSS_STATUS, dirtyV3.widgetPrefs.speedoSubMetric)

            // SharedPreferences custom radio label codec overflow cap (16 max, no tail concatenation)
            val overflowingRaw = (listOf("bad") + (0 until 18).map { "${880 + it * 5}=St$it" }).joinToString("|")
            val decodedOverflow = PrefsStore.decodeRadioCustomLabels(overflowingRaw)
            assertEquals(16, decodedOverflow.size)
            assertFalse(decodedOverflow.values.any { it.contains("|") })
            assertEquals("Chevrolet Lacetti Wagon", LauncherPrefs.sanitizeVehicleName("Chevrolet Lacetti Wagon 1.6 SX Edition"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun telemetryHubLifetimeDistanceAndMotoHoursPersistAcrossResetsAndIgnoreSleepGaps() {
        val persisted = mutableListOf<Pair<Double, Long>>()
        val hub = TelemetryHub(
            initialLat = 55.354968,
            initialLon = 86.087314,
            initialLifetimeGpsKm = 100.0,
            initialLifetimeEngineSec = 3_600L,
            onPersistLifetimeCounters = { km, sec -> persisted += km to sec }
        )

        hub.onLocationUpdate(55.354968, 86.087314, 18f, true, 0f, true, 5f, 10_000L, 1_000_000L)
        for (step in 1..6) {
            hub.onLocationUpdate(
                55.354968 + step * 0.0018, 86.087314, 20f, true, 0f, true, 5f,
                10_000L + step * 10_000L, 1_000_000L + step * 10_000L
            )
        }
        val mid = hub.state.value
        assertTrue(mid.lifetimeGpsKm > 101.0)
        assertEquals(3_660L, mid.lifetimeEngineSec)
        assertTrue(persisted.isNotEmpty())

        // Trip reset leaves lifetime odometer & moto-hours intact
        hub.resetTrip(70_000L)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-6)
        assertEquals(mid.lifetimeGpsKm, hub.state.value.lifetimeGpsKm, 1e-6)

        // Deep sleep (>30s) and backward clock jumps must not alter moto-hours
        hub.checkSignalFreshness(85_000L)
        assertEquals(3_675L, hub.currentLifetimeEngineSec())
        hub.checkSignalFreshness(85_000L + 3_600_000L)
        assertEquals(3_675L, hub.currentLifetimeEngineSec())
        hub.checkSignalFreshness(80_000L)
        assertEquals(3_675L, hub.currentLifetimeEngineSec())

        // Restore clamps Long.MAX_VALUE safely and persists immediately
        hub.syncLifetimeCounters(restoreGpsKm = 5_432.1, restoreEngineSec = Long.MAX_VALUE)
        assertEquals(5_432.1, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, hub.state.value.lifetimeEngineSec)
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, persisted.last().second)
    }

    @Test
    fun task9_obdSpeedRetainedForCoPilotWhenSpeedometerHiddenAndApi31BtPermissionGuarded() {
        val obdSpeedPrefs = WidgetPrefs(speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK)
        val gpsSpeedPrefs = WidgetPrefs(speedSource = SpeedSource.GPS)
        val hiddenSpeedoWidgets = setOf(WidgetType.MAP_3D, WidgetType.MEDIA, WidgetType.RADIO)

        // Default (Co-Pilot off): hidden SPEEDOMETER does not poll VEHICLE_SPEED
        val withoutCoPilot = WidgetMetricsEngine.computeRequestedObdPids(hiddenSpeedoWidgets, obdSpeedPrefs, requireSpeedForCoPilot = false)
        assertFalse(ObdPid.VEHICLE_SPEED in withoutCoPilot)

        // With active Safety Co-Pilot & OBD_WITH_GPS_FALLBACK: retains VEHICLE_SPEED even when SPEEDOMETER is hidden!
        val withCoPilot = WidgetMetricsEngine.computeRequestedObdPids(hiddenSpeedoWidgets, obdSpeedPrefs, requireSpeedForCoPilot = true)
        assertTrue("Active Co-Pilot must retain VEHICLE_SPEED with OBD speed source", ObdPid.VEHICLE_SPEED in withCoPilot)

        // With GPS speed source: Co-Pilot must NOT unnecessarily poll VEHICLE_SPEED
        val gpsWithCoPilot = WidgetMetricsEngine.computeRequestedObdPids(hiddenSpeedoWidgets, gpsSpeedPrefs, requireSpeedForCoPilot = true)
        assertFalse(ObdPid.VEHICLE_SPEED in gpsWithCoPilot)

        // API 31+ BLUETOOTH_CONNECT permission guard (zero behavior change on Pie SDK 28/29)
        assertTrue(ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(sdkInt = 28, granted = false))
        assertTrue(ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(sdkInt = 29, granted = false))
        assertFalse(ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(sdkInt = 31, granted = false))
        assertTrue(ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(sdkInt = 31, granted = true))
        assertFalse(ObdBluetoothPermissionPolicy.shouldRequestBluetoothConnect(sdkInt = 29, obdLiveEnabled = true, granted = false))
        assertTrue(ObdBluetoothPermissionPolicy.shouldRequestBluetoothConnect(sdkInt = 31, obdLiveEnabled = true, granted = false))
        assertFalse(ObdBluetoothPermissionPolicy.shouldRequestBluetoothConnect(sdkInt = 31, obdLiveEnabled = false, granted = false))
        assertFalse(ObdBluetoothPermissionPolicy.shouldRequestBluetoothConnect(sdkInt = 34, obdLiveEnabled = true, granted = true))
    }
}
