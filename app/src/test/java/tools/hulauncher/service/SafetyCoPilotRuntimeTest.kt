package tools.hulauncher.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.WidgetPrefs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Runtime, coroutine-collector, edge-branch, and concurrency tests for [SafetyCoPilotRuntime].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SafetyCoPilotRuntimeTest {

    @Test
    fun startCollecting_drivesBackgroundFatigueChimeAndWarmupAutoExpiryWithoutUi() = runTest {
        val chimes = CopyOnWriteArrayList<ChimePattern>()
        var nowMs = 1_000L
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { nowMs })

        val telemetryFlow = MutableStateFlow(TelemetryState(speedKmh = 0.0, hasFix = true))
        val obdFlow = MutableStateFlow(
            ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 30, batteryVolts = 14.0, rpm = 800)
        )
        val prefsFlow = MutableStateFlow(
            LauncherPrefs(
                warmupChimeEnabled = true,
                safetyAlerts = SafetyAlertsConfig(fatigueIntervalMinutes = 0, hideEditControlsWhileDriving = true)
            )
        )

        val job = runtime.startCollecting(
            scope = this,
            telemetryFlow = telemetryFlow,
            obdFlow = obdFlow,
            prefsFlow = prefsFlow,
            tickIntervalMs = 30_000L,
            warmupCheckDelayMs = SafetyCoPilotRuntime.WARMUP_TOAST_DURATION_MS + 50L
        )
        runCurrent()

        // 1. Cold -> warm OBD triggers warmup toast + chime; virtual-time expiry clears it automatically
        nowMs = 2_000L
        obdFlow.value = obdFlow.value.copy(coolantTempC = 55)
        runCurrent()
        assertTrue(runtime.state.value.warmupToastVisible)
        assertEquals(55, runtime.state.value.warmupTempC)
        assertEquals(listOf(ChimePattern.WARMUP), chimes)

        nowMs += SafetyCoPilotRuntime.WARMUP_TOAST_DURATION_MS + 50L
        advanceTimeBy(SafetyCoPilotRuntime.WARMUP_TOAST_DURATION_MS + 50L)
        runCurrent()
        assertFalse("Warmup toast must auto-expire in background collector", runtime.state.value.warmupToastVisible)

        // 2. Enable fatigue tracking while driving at 75 km/h with ZERO UI mounted -> >15m & 120m chime
        prefsFlow.value = prefsFlow.value.copy(
            safetyAlerts = prefsFlow.value.safetyAlerts.copy(fatigueIntervalMinutes = 120)
        )
        telemetryFlow.value = TelemetryState(speedKmh = 75.0, hasFix = true)
        runCurrent()
        assertTrue(runtime.state.value.driveLockActive)

        repeat(240) {
            nowMs += 30_000L
            advanceTimeBy(30_000L)
            runCurrent()
        }
        assertTrue("Background driving >120 min must trigger fatigue reminder", runtime.state.value.fatigueReminderActive)
        assertEquals(120, runtime.state.value.fatigueDrivingMinutes)
        assertEquals(1, chimes.count { it == ChimePattern.FATIGUE })

        // Subsequent tick while reminder still active must NOT double-chime
        nowMs += 30_000L
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(1, chimes.count { it == ChimePattern.FATIGUE })

        job.cancel()
    }

    @Test
    fun onSample_coversObdSpeedSourceNoOpDismissalsClockRollbackDisabledChimesAndOverflow() {
        val chimes = ArrayList<ChimePattern>()
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { 5_000L })

        // Secondary constructor with SoftChimePlayer
        val chimePlayer = SoftChimePlayer(toneFactory = { null })
        val secondaryRt = SafetyCoPilotRuntime(chimePlayer = chimePlayer)
        secondaryRt.dismissCriticalAlert()
        secondaryRt.dismissWarmupToast()
        chimePlayer.release()

        // No-op dismiss calls when nothing active
        runtime.dismissCriticalAlert()
        runtime.dismissWarmupToast()
        assertNull(runtime.state.value.criticalAlert)
        assertFalse(runtime.state.value.warmupToastVisible)

        // OBD speed source with no GPS fix engages Drive-Lock via OBD speed
        val obdSpeedPrefs = LauncherPrefs(
            warmupChimeEnabled = false,
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            widgetPrefs = WidgetPrefs(speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK),
            safetyAlerts = SafetyAlertsConfig(
                emergencyChimeEnabled = false,
                overspeedChimeEnabled = false,
                fatigueIntervalMinutes = 120,
                hideEditControlsWhileDriving = true
            )
        )
        val liveObdSpeed = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 35,
            batteryVolts = 11.2,
            rpm = 0,
            speedKmh = 15
        )
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = false), liveObdSpeed, obdSpeedPrefs, nowMs = 1_000L)
        assertTrue("OBD speed 15 km/h with no GPS fix must engage Drive-Lock", runtime.state.value.driveLockActive)
        assertEquals(EngineEmergencyAlert.BATTERY_LOW, runtime.state.value.criticalAlert)
        assertTrue("emergencyChimeEnabled=false must suppress chime", chimes.isEmpty())

        // Non-finite, negative, and huge GPS speeds handled safely when OBD speed unavailable
        val gpsPrefs = obdSpeedPrefs.copy(widgetPrefs = WidgetPrefs(speedSource = SpeedSource.GPS))
        runtime.onSample(TelemetryState(speedKmh = Double.NaN, hasFix = true), ObdLiveState(), gpsPrefs, nowMs = 2_000L)
        assertFalse(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = Double.POSITIVE_INFINITY, hasFix = true), ObdLiveState(), gpsPrefs, nowMs = 2_500L)
        assertFalse(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 20.0, hasFix = true), liveObdSpeed.copy(speedKmh = null), obdSpeedPrefs, nowMs = 2_750L)
        assertTrue(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = -12.0, hasFix = true), ObdLiveState(), gpsPrefs, nowMs = 3_000L)
        assertFalse(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 350.0, hasFix = true), ObdLiveState(), gpsPrefs, nowMs = 4_000L)
        assertTrue(runtime.state.value.driveLockActive)

        // Warmup with warmupChimeEnabled=false, backward clock jump, intermediate tick, manual dismiss, and Long.MAX_VALUE saturation
        val warmObd = liveObdSpeed.copy(coolantTempC = 55, batteryVolts = 14.0, rpm = 900)
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), liveObdSpeed.copy(batteryVolts = 14.0), gpsPrefs, nowMs = 5_000L)
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), warmObd, gpsPrefs, nowMs = 6_000L)
        assertTrue(runtime.state.value.warmupToastVisible)
        assertTrue("warmupChimeEnabled=false must suppress warmup chime", chimes.isEmpty())
        // Backward clock jump re-anchors warmup expiry without clearing
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), warmObd, gpsPrefs, nowMs = 3_000L)
        assertTrue(runtime.state.value.warmupToastVisible)
        // Before expiry stays visible
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), warmObd, gpsPrefs, nowMs = 5_000L)
        assertTrue(runtime.state.value.warmupToastVisible)
        // Manual dismiss clears toast immediately
        runtime.dismissWarmupToast()
        assertFalse(runtime.state.value.warmupToastVisible)

        // Saturating addition near Long.MAX_VALUE never overflows to negative
        val rtOverflow = SafetyCoPilotRuntime(onPlayChime = {}, clock = { Long.MAX_VALUE - 10L })
        rtOverflow.onSample(TelemetryState(), liveObdSpeed.copy(batteryVolts = 14.0), gpsPrefs, nowMs = Long.MAX_VALUE - 20L)
        rtOverflow.onSample(TelemetryState(), warmObd, gpsPrefs, nowMs = Long.MAX_VALUE - 10L)
        assertTrue(rtOverflow.state.value.warmupToastVisible)
    }

    @Test
    fun concurrentSamplesAndDismissals_remainThreadSafeWithoutExceptions() {
        val runtime = SafetyCoPilotRuntime(onPlayChime = {}, clock = { 10_000L })
        val prefsOn = LauncherPrefs(
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            safetyAlerts = SafetyAlertsConfig(emergencyChimeEnabled = true, overspeedChimeEnabled = true, fatigueIntervalMinutes = 120)
        )
        val prefsOff = prefsOn.copy(safetyAlerts = prefsOn.safetyAlerts.copy(hideEditControlsWhileDriving = false))
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val failure = AtomicReference<Throwable?>(null)
        try {
            repeat(4) { tid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(200) { i ->
                            val speed = if ((i + tid) % 2 == 0) 85.0 else 3.0
                            val temp = if (i % 5 == 0) 108 else 85
                            val obd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = temp, batteryVolts = 14.0, rpm = 2_000)
                            runtime.onSample(TelemetryState(speedKmh = speed, hasFix = true), obd, if (i % 3 == 0) prefsOff else prefsOn, 10_000L + i * 500L)
                            if (i % 7 == 0) runtime.dismissCriticalAlert()
                            if (i % 11 == 0) runtime.snoozeFatigueReminder(10_000L + i * 500L)
                            if (i % 13 == 0) runtime.dismissFatigueReminder()
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertNull("Concurrent SafetyCoPilotRuntime stress threw: ${failure.get()}", failure.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun driveLockHysteresisToggleBackgroundStopBridgeAndFourTierEmergencyEscalation() {
        val chimes = ArrayList<ChimePattern>()
        var nowMs = 10_000L
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { nowMs })
        val prefs = LauncherPrefs(
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            safetyAlerts = SafetyAlertsConfig(
                emergencyChimeEnabled = true,
                overspeedChimeEnabled = true,
                fatigueIntervalMinutes = 120,
                hideEditControlsWhileDriving = true
            )
        )
        val okObd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 85, batteryVolts = 14.0, rpm = 900)

        // Exact Drive-Lock hysteresis: 9.9 -> false, 10.0 -> true, 5.0 -> true, 4.9 -> false
        runtime.onSample(TelemetryState(speedKmh = 9.9, hasFix = true), okObd, prefs, nowMs)
        assertFalse(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 10.0, hasFix = true), okObd, prefs, nowMs + 1_000L)
        assertTrue(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 5.0, hasFix = true), okObd, prefs, nowMs + 2_000L)
        assertTrue(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 4.9, hasFix = true), okObd, prefs, nowMs + 3_000L)
        assertFalse(runtime.state.value.driveLockActive)

        // Live toggle off -> releases immediately at 80 km/h; live toggle back on -> engages immediately
        runtime.onSample(TelemetryState(speedKmh = 80.0, hasFix = true), okObd, prefs, nowMs + 4_000L)
        assertTrue(runtime.state.value.driveLockActive)
        val unlocked = prefs.copy(safetyAlerts = prefs.safetyAlerts.copy(hideEditControlsWhileDriving = false))
        runtime.onSample(TelemetryState(speedKmh = 80.0, hasFix = true), okObd, unlocked, nowMs + 5_000L)
        assertFalse(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 80.0, hasFix = true), okObd, prefs, nowMs + 6_000L)
        assertTrue(runtime.state.value.driveLockActive)

        // Background stop bridge: 20m drive + 14m59s stop preserves 20m; 15m00s stop resets to 0
        nowMs = 2_000_000L
        runtime.onSample(TelemetryState(speedKmh = 70.0, hasFix = true), okObd, prefs, nowMs)
        repeat(40) { nowMs += 30_000L; runtime.onSample(TelemetryState(speedKmh = 70.0, hasFix = true), okObd, prefs, nowMs) }
        assertEquals(20, runtime.state.value.fatigueDrivingMinutes)
        nowMs += 1_000L
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), okObd, prefs, nowMs)
        nowMs += 14L * 60_000L + 59_000L
        runtime.onSample(TelemetryState(speedKmh = 70.0, hasFix = true), okObd, prefs, nowMs)
        assertEquals("Stop < 15 min must preserve accumulated background drive time", 20, runtime.state.value.fatigueDrivingMinutes)
        nowMs += 1_000L
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), okObd, prefs, nowMs)
        nowMs += 15L * 60_000L
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), okObd, prefs, nowMs)
        assertEquals("Stop >= 15 min must reset fatigue timer", 0, runtime.state.value.fatigueDrivingMinutes)

        // 4-tier strict emergency escalation: BATTERY_LOW -> ALTERNATOR_LOW -> VOLTAGE_HIGH -> OVERHEAT
        chimes.clear()
        val states = listOf(
            okObd.copy(rpm = 0, batteryVolts = 11.4) to EngineEmergencyAlert.BATTERY_LOW,
            okObd.copy(rpm = 1200, batteryVolts = 11.9) to EngineEmergencyAlert.ALTERNATOR_LOW,
            okObd.copy(rpm = 1200, batteryVolts = 15.6) to EngineEmergencyAlert.VOLTAGE_HIGH,
            okObd.copy(rpm = 1200, coolantTempC = 107) to EngineEmergencyAlert.OVERHEAT
        )
        for ((obd, expected) in states) {
            nowMs += 1_000L
            runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), obd, prefs, nowMs)
            assertEquals(expected, runtime.state.value.criticalAlert)
            runtime.dismissCriticalAlert()
        }
        assertEquals(4, chimes.count { it == ChimePattern.EMERGENCY })

        // Direct onSample fatigue chime rising-edge + no-double-chime + clear re-arm branch coverage
        chimes.clear()
        nowMs = 5_000_000L
        runtime.dismissFatigueReminder()
        runtime.onSample(TelemetryState(speedKmh = 75.0, hasFix = true), okObd, prefs, nowMs)
        repeat(241) {
            nowMs += 30_000L
            runtime.onSample(TelemetryState(speedKmh = 75.0, hasFix = true), okObd, prefs, nowMs)
        }
        assertTrue(runtime.state.value.fatigueReminderActive)
        assertEquals(1, chimes.count { it == ChimePattern.FATIGUE })
        nowMs += 30_000L
        runtime.onSample(TelemetryState(speedKmh = 75.0, hasFix = true), okObd, prefs, nowMs)
        assertEquals(1, chimes.count { it == ChimePattern.FATIGUE })
        runtime.snoozeFatigueReminder(nowMs)
        assertFalse(runtime.state.value.fatigueReminderActive)

        // Exhaustive branch coverage for PERF-008 input deduplication comparators
        val baseT = TelemetryState(speedKmh = 60.0, hasFix = true)
        assertTrue(SafetyCoPilotRuntime.sameSafetyTelemetry(baseT, baseT.copy(lat = 56.0, lifetimeEngineSec = 999L)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyTelemetry(baseT, baseT.copy(hasFix = false)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyTelemetry(baseT, baseT.copy(speedKmh = 61.0)))
        val baseO = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 85, batteryVolts = 14.0, rpm = 900, speedKmh = 60)
        assertTrue(SafetyCoPilotRuntime.sameSafetyObd(baseO, baseO.copy(engineLoadPct = 40)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyObd(baseO, baseO.copy(status = ObdConnectionStatus.DISABLED)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyObd(baseO, baseO.copy(speedKmh = 65)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyObd(baseO, baseO.copy(coolantTempC = 90)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyObd(baseO, baseO.copy(batteryVolts = 13.8)))
        val lowVolt = baseO.copy(batteryVolts = 12.4)
        assertFalse(SafetyCoPilotRuntime.sameSafetyObd(lowVolt, lowVolt.copy(rpm = 0)))
        val baseP = LauncherPrefs(
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            widgetPrefs = WidgetPrefs(speedSource = SpeedSource.GPS),
            safetyAlerts = SafetyAlertsConfig(fatigueIntervalMinutes = 120)
        )
        assertTrue(SafetyCoPilotRuntime.sameSafetyPrefs(baseP, baseP.copy(obdLiveEnabled = !baseP.obdLiveEnabled)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyPrefs(baseP, baseP.copy(widgetPrefs = WidgetPrefs(speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK))))
        assertFalse(SafetyCoPilotRuntime.sameSafetyPrefs(baseP, baseP.copy(warmupChimeEnabled = !baseP.warmupChimeEnabled)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyPrefs(baseP, baseP.copy(speedLimitPreset = SpeedLimitPreset.HIGHWAY_108)))
        assertFalse(SafetyCoPilotRuntime.sameSafetyPrefs(baseP, baseP.copy(safetyAlerts = SafetyAlertsConfig(fatigueIntervalMinutes = 60))))
    }

    @Test
    fun dismissedAlert_clearsOnNormalRecoveryAndReTriggersOnSameAlertRecurrence() {
        val chimes = ArrayList<ChimePattern>()
        var nowMs = 20_000L
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { nowMs })
        val prefs = LauncherPrefs(
            safetyAlerts = SafetyAlertsConfig(emergencyChimeEnabled = true, overspeedChimeEnabled = false, fatigueIntervalMinutes = 0)
        )
        val normalObd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 88, batteryVolts = 14.0, rpm = 1_500)
        val overheatObd = normalObd.copy(coolantTempC = 107)
        val t = TelemetryState(speedKmh = 60.0, hasFix = true)

        // 1. Initial overheat raises banner & EMERGENCY chime
        runtime.onSample(t, overheatObd, prefs, nowMs)
        assertEquals(EngineEmergencyAlert.OVERHEAT, runtime.state.value.criticalAlert)
        assertEquals(1, chimes.count { it == ChimePattern.EMERGENCY })

        // 2. Driver dismisses overheat -> suppressed while still overheating
        runtime.dismissCriticalAlert()
        assertNull(runtime.state.value.criticalAlert)
        nowMs += 1_000L
        runtime.onSample(t, overheatObd, prefs, nowMs)
        assertNull(runtime.state.value.criticalAlert)
        assertEquals(1, chimes.count { it == ChimePattern.EMERGENCY })

        // 3. Engine cools to normal (activeAlert == null) -> MUST clear dismissedAlert state
        nowMs += 5_000L
        runtime.onSample(t, normalObd, prefs, nowMs)
        assertNull(runtime.state.value.criticalAlert)

        // 4. Same OVERHEAT recurs -> MUST re-appear and re-chime EMERGENCY
        nowMs += 5_000L
        runtime.onSample(t, overheatObd, prefs, nowMs)
        assertEquals("Recurring OVERHEAT after normal recovery must re-appear", EngineEmergencyAlert.OVERHEAT, runtime.state.value.criticalAlert)
        assertEquals("Recurring OVERHEAT after normal recovery must re-chime EMERGENCY", 2, chimes.count { it == ChimePattern.EMERGENCY })
    }

    @Test
    fun collectFatigueTicks_nonPositiveTickIntervalClampsToAtLeast1MsAndSuspends() = runTest {
        var clockReads = 0
        var hotSpun = false
        lateinit var job: kotlinx.coroutines.Job
        val runtime = SafetyCoPilotRuntime(
            onPlayChime = {},
            clock = {
                clockReads++
                if (clockReads > 20) {
                    hotSpun = true
                    job.cancel()
                }
                1_000L + clockReads
            }
        )
        val telemetry = MutableStateFlow(TelemetryState(speedKmh = 60.0, hasFix = true))
        val obd = MutableStateFlow(ObdLiveState())
        val prefs = MutableStateFlow(LauncherPrefs(safetyAlerts = SafetyAlertsConfig(fatigueIntervalMinutes = 60)))

        job = runtime.startCollecting(this, telemetry, obd, prefs, tickIntervalMs = 0L)
        try {
            runCurrent()
            assertFalse("tickIntervalMs = 0L must suspend instead of spinning", hotSpun)
            val beforeAdvance = clockReads
            advanceTimeBy(1L)
            runCurrent()
            assertTrue("Clamped 1ms tick must fire after 1ms virtual time", clockReads > beforeAdvance)
        } finally {
            job.cancel()
        }
    }
}
