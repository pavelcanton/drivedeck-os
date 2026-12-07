package tools.hulauncher

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.session.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.service.AvrcpMediaParser
import tools.hulauncher.service.ChimePattern
import tools.hulauncher.service.ChimeToneHandle
import tools.hulauncher.service.MediaNotificationListener
import tools.hulauncher.service.MediaPublishDedupeGate
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.PackageContextCache
import tools.hulauncher.service.ProviderSubscriptionResult
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.RadioProtocol
import tools.hulauncher.service.RadioServiceCommand
import tools.hulauncher.service.RadioSyncBroadcast
import tools.hulauncher.service.RadioTerminateBroadcast
import tools.hulauncher.service.SafetyCoPilotRuntime
import tools.hulauncher.service.ServiceHost
import tools.hulauncher.service.SoftChimePlayer
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.service.TelemetryService
import tools.hulauncher.service.TelemetryServiceLifecycle
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.service.TransportControlsDelegate
import java.io.File
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 4.2A mechanical Red->Green TDD regression & protocol suite covering all 21 SPEC IDs
 * in lane `lane42c_service`:
 * BUG-080..BUG-096, PROTO-004, HW-002, PROTO-009, PROTO-011.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Phase42ServiceTest {

    private fun resolveAppDir(): File {
        val candidates = listOf(File("."), File("app"))
        return candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("Could not locate app module dir from cwd=${File("").absolutePath}")
    }

    private class FakeTransport(
        override var isAlive: Boolean = true,
        private val succeed: Boolean = true
    ) : TransportControlsDelegate {
        override fun play(): Boolean = succeed
        override fun pause(): Boolean = succeed
        override fun skipToNext(): Boolean = succeed
        override fun skipToPrevious(): Boolean = succeed
    }

    private fun allocateStubBitmap(): Bitmap {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val alloc = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private fun allocateStubPendingIntent(): PendingIntent {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val alloc = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, PendingIntent::class.java) as PendingIntent
    }

    // -------------------------------------------------------------------------
    // BUG-080: Acoustic priority inversion in SafetyCoPilotRuntime & SoftChimePlayer
    // -------------------------------------------------------------------------

    @Test
    fun bug080_emergencyStrictlyPreemptsLowerPriorityChimesInRuntimeAndPlayer() {
        // Part A: SafetyCoPilotRuntime same-batch priority — EMERGENCY suppresses WARMUP & OVERSPEED
        val emitted = ArrayList<ChimePattern>()
        val runtime = SafetyCoPilotRuntime(onPlayChime = { emitted.add(it) }, clock = { 10_000L })
        val prefs = LauncherPrefs(
            warmupChimeEnabled = true,
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            safetyAlerts = SafetyAlertsConfig(
                emergencyChimeEnabled = true,
                overspeedChimeEnabled = true,
                fatigueIntervalMinutes = 0
            )
        )
        val coldOk = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 30,
            batteryVolts = 14.0,
            rpm = 900
        )
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = true), coldOk, prefs, nowMs = 1_000L)
        assertTrue(emitted.isEmpty())

        // Simultaneous WARMUP (55C) + BATTERY_LOW emergency (11.2V, rpm=0) + OVERSPEED (95 km/h >= 78)
        val simultaneous = coldOk.copy(coolantTempC = 55, batteryVolts = 11.2, rpm = 0)
        runtime.onSample(TelemetryState(speedKmh = 95.0, hasFix = true), simultaneous, prefs, nowMs = 2_000L)
        assertEquals(
            "EMERGENCY must strictly preempt lower-priority chimes in the same batch",
            listOf(ChimePattern.EMERGENCY),
            emitted
        )

        // Part B: SoftChimePlayer worker — lower-priority chimes must NOT cancel EMERGENCY double-beep
        val toneHistory = CopyOnWriteArrayList<Int>()
        val firstEmergencyBeep = CountDownLatch(1)
        val secondEmergencyBeep = CountDownLatch(2)
        val emergencyReleased = CountDownLatch(1)
        val postWarmupBeep = CountDownLatch(1)
        val emergencyAfterWarmup = CountDownLatch(1)
        val allReleased = AtomicInteger(0)
        val createdCount = AtomicInteger(0)
        val phase = AtomicInteger(0) // 0=emergency active, 1=post-emergency warmup, 2=preempt warmup

        val player = SoftChimePlayer(
            toneFactory = {
                createdCount.incrementAndGet()
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean {
                        toneHistory.add(toneType)
                        when (phase.get()) {
                            0 -> if (toneType == ToneGenerator.TONE_PROP_NACK) {
                                firstEmergencyBeep.countDown()
                                secondEmergencyBeep.countDown()
                            }
                            1 -> if (toneType == ToneGenerator.TONE_PROP_ACK) {
                                postWarmupBeep.countDown()
                            }
                            2 -> if (toneType == ToneGenerator.TONE_PROP_NACK) {
                                emergencyAfterWarmup.countDown()
                            }
                        }
                        return true
                    }

                    override fun release() {
                        allReleased.incrementAndGet()
                        if (phase.get() == 0) {
                            emergencyReleased.countDown()
                        }
                    }
                }
            },
            autoReleaseDelayMs = 80L,
            emergencySecondBeepDelayMs = 120L
        )
        try {
            player.playPattern(ChimePattern.EMERGENCY)
            assertTrue("First EMERGENCY beep must start", firstEmergencyBeep.await(3, TimeUnit.SECONDS))

            // Flood lower-priority chimes while EMERGENCY double-beep sequence is pending
            player.playPattern(ChimePattern.WARMUP)
            player.playPattern(ChimePattern.OVERSPEED)
            player.playPattern(ChimePattern.FATIGUE)

            assertTrue(
                "Lower-priority chimes must NOT cancel EMERGENCY second beep (tones=$toneHistory)",
                secondEmergencyBeep.await(3, TimeUnit.SECONDS)
            )
            assertEquals(
                "Only EMERGENCY double-beep may sound while EMERGENCY sequence is active",
                listOf(ToneGenerator.TONE_PROP_NACK, ToneGenerator.TONE_PROP_NACK),
                toneHistory.toList()
            )
            assertTrue("ToneGenerator must auto-release after EMERGENCY completes", emergencyReleased.await(3, TimeUnit.SECONDS))

            // Negative criterion: once released, WARMUP plays normally, and EMERGENCY interrupts WARMUP immediately
            phase.set(1)
            player.playPattern(ChimePattern.WARMUP)
            assertTrue("WARMUP must play after EMERGENCY finishes", postWarmupBeep.await(3, TimeUnit.SECONDS))

            phase.set(2)
            player.playPattern(ChimePattern.EMERGENCY)
            assertTrue("EMERGENCY must interrupt lower-priority WARMUP immediately", emergencyAfterWarmup.await(3, TimeUnit.SECONDS))
        } finally {
            player.release()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-081: Multi-threaded snapshot/clock race across 3 collector coroutines
    // -------------------------------------------------------------------------

    @Test
    fun bug081_safetyCoPilotCollectorsReadLatestSnapshotsAndClockUnderLock() {
        val chimes = CopyOnWriteArrayList<ChimePattern>()
        val clockCalls = AtomicInteger(0)
        val call1Done = CountDownLatch(1)
        val call2Entered = CountDownLatch(1)
        val releaseCall2 = CountDownLatch(1)
        val call3Entered = CountDownLatch(1)

        val runtime = SafetyCoPilotRuntime(
            onPlayChime = { chimes.add(it) },
            clock = {
                val n = clockCalls.incrementAndGet()
                when (n) {
                    1 -> {
                        call1Done.countDown()
                        1_000L
                    }
                    2 -> {
                        call2Entered.countDown()
                        releaseCall2.await(5, TimeUnit.SECONDS)
                        2_000L
                    }
                    else -> {
                        call3Entered.countDown()
                        3_000L + n
                    }
                }
            }
        )

        val coolObd = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 85,
            batteryVolts = 14.0,
            rpm = 900
        )
        val hotObd = coolObd.copy(coolantTempC = 108)
        val telemetryFlow = MutableStateFlow(TelemetryState(speedKmh = 0.0, hasFix = true))
        val obdFlow = MutableStateFlow(coolObd)
        val prefsFlow = MutableStateFlow(
            LauncherPrefs(
                speedLimitPreset = SpeedLimitPreset.CITY_78,
                safetyAlerts = SafetyAlertsConfig(
                    emergencyChimeEnabled = true,
                    overspeedChimeEnabled = false,
                    fatigueIntervalMinutes = 0,
                    hideEditControlsWhileDriving = true
                )
            )
        )

        val pool = Executors.newFixedThreadPool(2)
        val dispatcher = pool.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            runtime.startCollecting(scope, telemetryFlow, obdFlow, prefsFlow)
            assertTrue("Initial collection must execute", call1Done.await(5, TimeUnit.SECONDS))
            // Mutex barrier: acquires the same internal lock so call #1 is guaranteed to have
            // finished reading coolObd inside evaluateLocked() before we emit hotObd.
            runtime.dismissWarmupToast()

            // Emit hot state -> collector enters clock() #2
            obdFlow.value = hotObd
            assertTrue("Collector must reach clock() on update", call2Entered.await(5, TimeUnit.SECONDS))

            // While collector is gated at clock(), state cools back down before lock evaluation reads flow values
            obdFlow.value = coolObd
            prefsFlow.value = prefsFlow.value.copy(speedLimitPreset = SpeedLimitPreset.HIGHWAY_108)
            releaseCall2.countDown()

            assertTrue("Subsequent emission must run proving call #2 completed", call3Entered.await(5, TimeUnit.SECONDS))
            runtime.dismissWarmupToast()
            assertNull("Cleared overheat must NOT be resurrected by stale snapshot", runtime.state.value.criticalAlert)
            assertTrue(
                "Stale hot snapshot captured outside lock must NOT fire EMERGENCY chime (got $chimes)",
                chimes.isEmpty()
            )
        } finally {
            scope.cancel()
            pool.shutdownNow()
        }

        // Negative criterion: onPlayChime callback MUST run strictly outside state lock (zero cross-thread deadlock)
        val deadlocked = AtomicBoolean(false)
        lateinit var lockCheckRt: SafetyCoPilotRuntime
        lockCheckRt = SafetyCoPilotRuntime(
            onPlayChime = {
                val t = Thread { lockCheckRt.dismissCriticalAlert() }
                t.start()
                t.join(3_000L)
                if (t.isAlive) {
                    deadlocked.set(true)
                    t.interrupt()
                }
            },
            clock = { 10_000L }
        )
        lockCheckRt.onSample(TelemetryState(hasFix = true), hotObd, prefsFlow.value, nowMs = 10_000L)
        assertFalse("onPlayChime must NOT be invoked while holding state lock", deadlocked.get())
    }

    // -------------------------------------------------------------------------
    // BUG-082: TelemetryHub returns acceptance & TelemetryService forwards only accepted fixes with fixMonoMs
    // -------------------------------------------------------------------------

    @Test
    fun bug082_telemetryHubReturnsAcceptanceAndServiceForwardsOnlyAcceptedFixesWithFixMonoMs() {
        val hub = TelemetryHub()
        val updateMethod = TelemetryHub::class.java.methods.firstOrNull {
            it.name == "onLocationUpdate" && it.parameterCount == 12
        }
        assertNotNull("TelemetryHub.onLocationUpdate must exist", updateMethod)
        assertEquals(
            "TelemetryHub.onLocationUpdate must return Boolean acceptance status",
            Boolean::class.javaPrimitiveType,
            updateMethod!!.returnType
        )

        fun callUpdate(
            lat: Double,
            lon: Double,
            mono: Long,
            isGps: Boolean = true,
            isCached: Boolean = false,
            isCachedFresh: Boolean = false
        ): Boolean = updateMethod.invoke(
            hub,
            lat, lon, 10f, true, 90f, true, 5f, mono, 1_700_000_000_000L + mono,
            isGps, isCached, isCachedFresh
        ) as Boolean

        assertFalse("Invalid (0,0) coordinate must return false", callUpdate(0.0, 0.0, 1_000L))
        assertTrue("Valid live GPS fix must return true", callUpdate(55.3550, 86.0874, 10_000L, isGps = true))
        assertFalse(
            "NETWORK fix rejected by 15s GPS precedence must return false",
            callUpdate(55.3900, 86.1200, 20_000L, isGps = false)
        )
        assertFalse(
            "Out-of-order backward GPS fix must return false",
            callUpdate(55.3400, 86.0700, 9_000L, isGps = true)
        )
        assertTrue(
            "Fallback NETWORK fix at >= 15s after GPS must return true",
            callUpdate(55.3600, 86.0900, 25_000L, isGps = false)
        )

        // Verify TelemetryService policy forwarding helper gates on acceptance and passes authentic fixMonoMs
        val forwarded = ArrayList<Triple<Double, Double, Long>>()
        val svcHub = TelemetryHub()
        val fakeHost = object : ServiceHost {
            override val telemetryHub: TelemetryHub = svcHub
            override val navMediaHub: NavMediaHub = NavMediaHub()
            override val notifAppName: String = "Test"
            override val notifChannelName: String = "Test"
            override val notifGpsText: String = "GPS"
            override val notifSmallIconRes: Int = 0
            override fun onLocationFixedForPolicies(lat: Double, lon: Double, monotonicMs: Long) {
                forwarded.add(Triple(lat, lon, monotonicMs))
            }
        }
        val ingestMethod = TelemetryService.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("ingestLocationAndNotifyPolicies")
        }
        assertNotNull("TelemetryService.Companion must expose ingestLocationAndNotifyPolicies", ingestMethod)
        ingestMethod!!.isAccessible = true

        // 1. Live GPS accepted -> forwarded with authentic fixMonoMs=10_000
        ingestMethod.invoke(
            TelemetryService.Companion,
            fakeHost, 55.3550, 86.0874, 10f, true, 90f, true, 5f, 10_000L, 1_700_000_010_000L, true, false, false
        )
        assertEquals(listOf(Triple(55.3550, 86.0874, 10_000L)), forwarded)

        // 2. Coarse NETWORK fix inside 15s GPS precedence -> rejected -> NOT forwarded to policies!
        ingestMethod.invoke(
            TelemetryService.Companion,
            fakeHost, 55.4000, 86.2000, 0f, false, 0f, false, 150f, 18_000L, 1_700_000_018_000L, false, false, false
        )
        assertEquals("Rejected NETWORK fix must NOT be forwarded to policies", 1, forwarded.size)

        // 3. Stale cached fix after live fix -> rejected -> NOT forwarded
        ingestMethod.invoke(
            TelemetryService.Companion,
            fakeHost, 55.4100, 86.2100, 0f, false, 0f, false, 15f, 12_000L, 1_700_000_012_000L, true, true, false
        )
        assertEquals(1, forwarded.size)

        // 4. Fresh cached GPS fix newer than live fix -> forwarded with authentic fixMonoMs=12_500
        ingestMethod.invoke(
            TelemetryService.Companion,
            fakeHost, 55.3560, 86.0880, 0f, false, 0f, false, 8f, 12_500L, 1_700_000_012_500L, true, true, true
        )
        assertEquals(Triple(55.3560, 86.0880, 12_500L), forwarded.last())
        assertEquals(2, forwarded.size)

        // 5. Fallback NETWORK fix at >= 15s past 12_500 (27_500) -> accepted & forwarded
        ingestMethod.invoke(
            TelemetryService.Companion,
            fakeHost, 55.3570, 86.0890, 0f, false, 0f, false, 50f, 27_500L, 1_700_000_027_500L, false, false, false
        )
        assertEquals(Triple(55.3570, 86.0890, 27_500L), forwarded.last())
        assertEquals(3, forwarded.size)

        // 6. Verify TelemetryService.dispatchLocation delegates to ingestLocationAndNotifyPolicies
        val src = File(resolveAppDir(), "src/main/java/tools/hulauncher/service/TelemetryService.kt")
            .readText(StandardCharsets.UTF_8)
        assertTrue(
            "TelemetryService.dispatchLocation must delegate through ingestLocationAndNotifyPolicies",
            src.contains("ingestLocationAndNotifyPolicies(")
        )
    }

    // -------------------------------------------------------------------------
    // BUG-083: Dismissed OVERHEAT clears when lower-priority fault persists
    // -------------------------------------------------------------------------

    @Test
    fun bug083_clearingDismissedOverheatRestoresLowerVoltageFaultAndRecurringOverheat() {
        val chimes = ArrayList<ChimePattern>()
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { 1_000L })
        val prefs = LauncherPrefs(
            safetyAlerts = SafetyAlertsConfig(emergencyChimeEnabled = true, overspeedChimeEnabled = false)
        )
        val stationary = TelemetryState(speedKmh = 0.0, hasFix = true)

        // Simultaneous OVERHEAT (107C) + ALTERNATOR_LOW (11.5V, engine running)
        val bothFaults = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 107,
            batteryVolts = 11.5,
            rpm = 1200
        )
        runtime.onSample(stationary, bothFaults, prefs, nowMs = 1_000L)
        assertEquals(EngineEmergencyAlert.OVERHEAT, runtime.state.value.criticalAlert)
        assertEquals(1, chimes.count { it == ChimePattern.EMERGENCY })

        // Driver dismisses OVERHEAT -> stays suppressed while OVERHEAT persists
        runtime.dismissCriticalAlert()
        assertNull(runtime.state.value.criticalAlert)
        runtime.onSample(stationary, bothFaults, prefs, nowMs = 2_000L)
        assertNull("Persisting dismissed OVERHEAT must stay suppressed", runtime.state.value.criticalAlert)
        assertEquals(1, chimes.count { it == ChimePattern.EMERGENCY })

        // OVERHEAT resolves (90C) while ALTERNATOR_LOW (11.5V, rpm=1200) persists!
        val altOnly = bothFaults.copy(coolantTempC = 90)
        runtime.onSample(stationary, altOnly, prefs, nowMs = 3_000L)
        assertEquals(
            "Resolving OVERHEAT must reveal remaining unacknowledged ALTERNATOR_LOW",
            EngineEmergencyAlert.ALTERNATOR_LOW,
            runtime.state.value.criticalAlert
        )
        assertNull("dismissedAlertKey must clear when active alert changes", runtime.state.value.dismissedAlertKey)
        assertEquals(
            "Remaining unacknowledged ALTERNATOR_LOW must chime",
            2,
            chimes.count { it == ChimePattern.EMERGENCY }
        )

        // Persisting ALTERNATOR_LOW does NOT double-chime
        runtime.onSample(stationary, altOnly, prefs, nowMs = 4_000L)
        assertEquals(EngineEmergencyAlert.ALTERNATOR_LOW, runtime.state.value.criticalAlert)
        assertEquals(2, chimes.count { it == ChimePattern.EMERGENCY })

        // Recurring OVERHEAT returns -> MUST show AND chime again!
        runtime.onSample(stationary, bothFaults, prefs, nowMs = 5_000L)
        assertEquals(EngineEmergencyAlert.OVERHEAT, runtime.state.value.criticalAlert)
        assertEquals(3, chimes.count { it == ChimePattern.EMERGENCY })
    }

    // -------------------------------------------------------------------------
    // BUG-084: Stale GNSS satellite counts reset on timeout, disable, stop, teardown
    // -------------------------------------------------------------------------

    @Test
    fun bug084_staleGnssSatelliteCountsResetOnTimeoutDisableStopAndTeardown() {
        val hub = TelemetryHub()
        hub.onLocationUpdate(55.3550, 86.0874, 15f, true, 90f, true, 5f, 10_000L, 1_700_000_010_000L, isGpsProvider = true)
        hub.onGnssUpdate(visible = 14, used = 9)

        // Negative criterion: live counts preserved up to exact 12_000ms freshness boundary
        hub.checkSignalFreshness(22_000L)
        assertEquals(14, hub.state.value.satellitesVisible)
        assertEquals(9, hub.state.value.satellitesUsed)

        // GPS signal timeout (> 12_000ms) -> resets both satellitesVisible and satellitesUsed to 0
        hub.checkSignalFreshness(22_001L)
        assertFalse(hub.state.value.hasFix)
        assertEquals("satellitesVisible must reset to 0 on GPS timeout", 0, hub.state.value.satellitesVisible)
        assertEquals("satellitesUsed must reset to 0 on GPS timeout", 0, hub.state.value.satellitesUsed)

        // GPS timeout while fresh NETWORK fallback fix keeps hasFix=true -> still resets GNSS counts to 0
        hub.onLocationUpdate(55.3560, 86.0880, 10f, true, 90f, true, 5f, 30_000L, 1_700_000_030_000L, isGpsProvider = true)
        hub.onGnssUpdate(visible = 11, used = 7)
        hub.onLocationUpdate(55.3570, 86.0890, 0f, false, 0f, false, 40f, 45_000L, 1_700_000_045_000L, isGpsProvider = false)
        hub.checkSignalFreshness(45_001L)
        assertTrue(hub.state.value.hasFix)
        assertEquals(0, hub.state.value.satellitesVisible)
        assertEquals(0, hub.state.value.satellitesUsed)

        // Lifecycle hooks: onProviderDisabled(GPS), onGnssStopped(), and onDestroy() invoke onResetSatellites
        val ctor13 = TelemetryServiceLifecycle::class.java.declaredConstructors.firstOrNull {
            it.parameterCount == 13
        }
        assertNotNull("TelemetryServiceLifecycle must expose onResetSatellites callback", ctor13)
        ctor13!!.isAccessible = true
        val resets = AtomicInteger(0)
        val noOp: () -> Unit = {}
        val lifecycle = ctor13.newInstance(
            { true },
            noOp,
            noOp,
            { true },
            { true },
            { _: Boolean, _: Boolean -> ProviderSubscriptionResult(subscribedAny = true, subscribedGps = true) },
            { true },
            { _: Int -> },
            noOp,
            noOp,
            noOp,
            noOp,
            { resets.incrementAndGet(); Unit }
        ) as TelemetryServiceLifecycle

        val onDisabled = TelemetryServiceLifecycle::class.java.getMethod("onProviderDisabled", Boolean::class.javaPrimitiveType)
        val onGnssStopped = TelemetryServiceLifecycle::class.java.getMethod("onGnssStopped")

        onDisabled.invoke(lifecycle, false) // NETWORK disabled must not clear GNSS satellites
        assertEquals(0, resets.get())
        onDisabled.invoke(lifecycle, true)  // GPS disabled resets satellites
        assertEquals(1, resets.get())
        onGnssStopped.invoke(lifecycle)     // GNSS onStopped resets satellites
        assertEquals(2, resets.get())
        lifecycle.onDestroy()               // Service teardown resets satellites
        assertEquals(3, resets.get())

        val svcSrc = File(resolveAppDir(), "src/main/java/tools/hulauncher/service/TelemetryService.kt")
            .readText(StandardCharsets.UTF_8)
        assertTrue("TelemetryService must override GnssStatus.Callback.onStopped", svcSrc.contains("override fun onStopped()"))
        assertTrue(
            "TelemetryService.onProviderDisabled must reset GNSS satellites for GPS_PROVIDER",
            svcSrc.contains("LocationManager.GPS_PROVIDER") && svcSrc.contains("resetGnssSatellitesSafe()")
        )
    }

    // -------------------------------------------------------------------------
    // BUG-085: collectWarmupExpiry loops until warmupToastVisible expires
    // -------------------------------------------------------------------------

    @Test
    fun bug085_collectWarmupExpiryLoopsAfterBackwardClockJumpAndEarlyWake() = runTest {
        var nowMs = 10_000L
        val runtime = SafetyCoPilotRuntime(onPlayChime = {}, clock = { nowMs })
        val telemetryFlow = MutableStateFlow(TelemetryState(hasFix = true))
        val obdFlow = MutableStateFlow(
            ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 30, batteryVolts = 14.0, rpm = 900)
        )
        val prefsFlow = MutableStateFlow(LauncherPrefs(warmupChimeEnabled = true))

        val job = runtime.startCollecting(
            scope = this,
            telemetryFlow = telemetryFlow,
            obdFlow = obdFlow,
            prefsFlow = prefsFlow,
            warmupCheckDelayMs = SafetyCoPilotRuntime.WARMUP_TOAST_DURATION_MS + 50L
        )
        runCurrent()

        // Trigger warmup at nowMs=10_000 (initial expiry = 18_000)
        obdFlow.value = obdFlow.value.copy(coolantTempC = 55)
        runCurrent()
        assertTrue(runtime.state.value.warmupToastVisible)

        // Simulate backward clock jump to 3_000 with NO further flow updates when first delay fires
        nowMs = 3_000L
        advanceTimeBy(SafetyCoPilotRuntime.WARMUP_TOAST_DURATION_MS + 50L)
        runCurrent()
        assertTrue("Toast re-anchors on backward clock jump and remains visible", runtime.state.value.warmupToastVisible)

        // Now clock advances only partway (early wake at 7_000 < 11_000)
        nowMs = 7_000L
        advanceTimeBy(SafetyCoPilotRuntime.WARMUP_TOAST_DURATION_MS + 50L)
        runCurrent()
        assertTrue("Toast stays visible before re-anchored 11_000 expiry", runtime.state.value.warmupToastVisible)

        // Now clock crosses re-anchored expiry 11_000 -> loop MUST clear toast with zero flow updates!
        nowMs = 11_100L
        advanceTimeBy(SafetyCoPilotRuntime.WARMUP_TOAST_DURATION_MS + 50L)
        runCurrent()
        assertFalse(
            "collectWarmupExpiry must loop and expire warmup toast after backward clock jump / early wake",
            runtime.state.value.warmupToastVisible
        )

        job.cancel()
    }

    // -------------------------------------------------------------------------
    // BUG-086: handleCachedLocation rejects mono <= lastLiveFixMonoMs & enforces 15s GPS precedence
    // -------------------------------------------------------------------------

    @Test
    fun bug086_handleCachedLocationRejectsSameMsAndEnforcesGpsPrecedenceWindow() {
        // Negative criterion: cold-boot seeding before any live fix still succeeds
        val coldStale = TelemetryHub()
        coldStale.onLocationUpdate(55.0302, 82.9204, 0f, false, 0f, false, 20f, 1_000L, 1_700_000_001_000L, isGpsProvider = false, isCached = true, isCachedFresh = false)
        assertEquals(55.0302, coldStale.state.value.lat, 1e-6)
        assertFalse(coldStale.state.value.hasFix)

        val coldFresh = TelemetryHub()
        coldFresh.onLocationUpdate(55.0400, 82.9300, 0f, false, 0f, false, 15f, 1_000L, 1_700_000_001_000L, isGpsProvider = false, isCached = true, isCachedFresh = true)
        assertEquals(55.0400, coldFresh.state.value.lat, 1e-6)
        assertTrue(coldFresh.state.value.hasFix)

        // Live GPS fix at 10_000ms
        val hub = TelemetryHub()
        hub.onLocationUpdate(55.3550, 86.0874, 15f, true, 90f, true, 5f, 10_000L, 1_700_000_010_000L, isGpsProvider = true)

        // Same-ms cached GPS fix (mono == lastLiveFixMonoMs) MUST be rejected
        hub.onLocationUpdate(55.9000, 86.9000, 0f, false, 0f, false, 5f, 10_000L, 1_700_000_010_000L, isGpsProvider = true, isCached = true, isCachedFresh = true)
        assertEquals("Same-ms cached GPS fix must not overwrite live GPS", 55.3550, hub.state.value.lat, 1e-6)

        // Same-ms cached NETWORK fix MUST be rejected
        hub.onLocationUpdate(55.8000, 86.8000, 0f, false, 0f, false, 50f, 10_000L, 1_700_000_010_000L, isGpsProvider = false, isCached = true, isCachedFresh = true)
        assertEquals("Same-ms cached NETWORK fix must not overwrite live GPS", 55.3550, hub.state.value.lat, 1e-6)

        // Fresh cached NETWORK fix within 15_000ms GPS precedence window (at 24_999ms) MUST be rejected
        hub.onLocationUpdate(55.7000, 86.7000, 0f, false, 0f, false, 50f, 24_999L, 1_700_000_024_999L, isGpsProvider = false, isCached = true, isCachedFresh = true)
        assertEquals("Cached NETWORK fix within 15s GPS precedence must be rejected", 55.3550, hub.state.value.lat, 1e-6)

        // Fresh cached NETWORK fix at exact 15_000ms boundary (25_000ms) IS accepted
        hub.onLocationUpdate(55.3600, 86.0900, 0f, false, 0f, false, 50f, 25_000L, 1_700_000_025_000L, isGpsProvider = false, isCached = true, isCachedFresh = true)
        assertEquals(55.3600, hub.state.value.lat, 1e-6)
        assertTrue(hub.state.value.hasFix)

        // Fresh cached GPS fix strictly newer than lastLiveFixMonoMs (25_001ms) IS accepted
        hub.onLocationUpdate(55.3610, 86.0910, 0f, false, 0f, false, 6f, 25_001L, 1_700_000_025_001L, isGpsProvider = true, isCached = true, isCachedFresh = true)
        assertEquals(55.3610, hub.state.value.lat, 1e-6)
    }

    // -------------------------------------------------------------------------
    // BUG-087: evaluateOverspeedLocked gated on hasSpeedFix
    // -------------------------------------------------------------------------

    @Test
    fun bug087_overspeedEvaluationGatedOnHasSpeedFix() {
        val chimes = ArrayList<ChimePattern>()
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { 1_000L })
        val gpsPrefs = LauncherPrefs(
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            widgetPrefs = WidgetPrefs(speedSource = SpeedSource.GPS),
            safetyAlerts = SafetyAlertsConfig(overspeedChimeEnabled = true, emergencyChimeEnabled = false)
        )

        // Stale non-fix GPS speed must NOT chime OVERSPEED
        runtime.onSample(TelemetryState(speedKmh = 120.0, hasFix = false), ObdLiveState(), gpsPrefs, nowMs = 1_000L)
        assertTrue("Non-fix GPS speed must NOT chime OVERSPEED (got $chimes)", chimes.isEmpty())

        // Live GPS fix DOES chime OVERSPEED
        runtime.onSample(TelemetryState(speedKmh = 85.0, hasFix = true), ObdLiveState(), gpsPrefs, nowMs = 2_000L)
        assertEquals(listOf(ChimePattern.OVERSPEED), chimes)

        // Drop fix (passes 0 -> re-arms hysteresis), then live OBD speed with GPS hasFix=false DOES chime OVERSPEED
        runtime.onSample(TelemetryState(speedKmh = 120.0, hasFix = false), ObdLiveState(), gpsPrefs, nowMs = 3_000L)
        assertEquals(1, chimes.size)
        val obdPrefs = gpsPrefs.copy(widgetPrefs = WidgetPrefs(speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK))
        val liveObd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, speedKmh = 90)
        runtime.onSample(TelemetryState(speedKmh = 0.0, hasFix = false), liveObd, obdPrefs, nowMs = 60_000L)
        assertEquals("Live OBD speed must chime OVERSPEED even when GPS hasFix=false", 2, chimes.size)
    }

    // -------------------------------------------------------------------------
    // BUG-088: Playing legacy AOSP media protected from idle BT stubs & empty session refreshes
    // -------------------------------------------------------------------------

    @Test
    fun bug088_playingLegacyAospMediaSurvivesIdleBtStubAndEmptySessionRefresh() {
        val hub = NavMediaHub()
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "USB Highway Rock",
            artist = "Local Artist"
        )
        assertFalse(hub.media.value.hasActiveSession)
        assertEquals("", hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)
        assertEquals("USB Highway Rock", hub.media.value.title)

        // Idle com.android.bluetooth stub must NOT wipe playing legacy AOSP media
        hub.updateMediaSessionInternal(
            transport = FakeTransport(),
            hasSession = true,
            title = "Not Provided",
            artist = "<unknown>",
            sourcePackage = NavMediaHub.AOSP_BT_PACKAGE,
            isPlaying = false,
            artwork = null
        )
        assertEquals("Idle AOSP BT stub must not wipe playing legacy AOSP track", "USB Highway Rock", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)

        // Empty MediaSession refresh must NOT wipe playing legacy AOSP media
        hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
        assertEquals("Empty MediaSession refresh must not wipe playing legacy AOSP track", "USB Highway Rock", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)

        // MediaNotificationListener helper rejects empty clear when legacy media is active and no controller was published
        val shouldClear3 = MediaNotificationListener.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("shouldClearMediaSessionOnEmpty") && it.parameterCount == 3
        }
        assertNotNull("shouldClearMediaSessionOnEmpty must support hasActiveLegacyMedia guard", shouldClear3)
        shouldClear3!!.isAccessible = true
        assertEquals(false, shouldClear3.invoke(MediaNotificationListener.Companion, false, false, true))
        assertEquals(true, shouldClear3.invoke(MediaNotificationListener.Companion, true, false, true))

        // Negative criterion: genuinely stopped real AOSP BT MediaSession disconnects cleanly
        hub.updateMediaSessionInternal(FakeTransport(), true, "Phone Track", "Artist", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = true, artwork = null)
        hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        assertFalse(hub.media.value.isPlaying)

        // Stopped legacy AOSP media (isPlaying=false) is still clearable on idle refresh
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_METACHANGED, playingAny = false, track = "Paused USB", artist = "Local")
        hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
    }

    // -------------------------------------------------------------------------
    // BUG-089: Monotonic navEpoch inside NavMediaHub.navLock & cache invalidation
    // -------------------------------------------------------------------------

    @Test
    fun bug089_navEpochPreventsStaleAsyncNavExtrasOverwriteAndCachePoisoning() {
        val hub = NavMediaHub()
        val updateWithEpoch = NavMediaHub::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("updateNavWithEpoch")
        }
        assertNotNull("NavMediaHub must expose updateNavWithEpoch", updateWithEpoch)
        updateWithEpoch!!.isAccessible = true

        val updateExtrasEpoch = NavMediaHub::class.java.methods.firstOrNull {
            it.name == "updateNavExtras" && it.parameterCount == 3
        }
        assertNotNull("NavMediaHub must expose updateNavExtras(expectedEpoch, bmp, intent)", updateExtrasEpoch)

        val instr1 = NavInstruction("↱", "200 м", "ул. Кирова")
        val instr2 = NavInstruction("↰", "50 м", "пр. Ленина")
        val bmp1 = allocateStubBitmap()
        val bmp2 = allocateStubBitmap()
        val pi1 = allocateStubPendingIntent()
        val pi2 = allocateStubPendingIntent()

        val epoch1 = updateWithEpoch.invoke(hub, instr1, null, pi1) as Long
        val epoch2 = updateWithEpoch.invoke(hub, instr2, null, pi2) as Long
        assertTrue("navEpoch must be strictly monotonic", epoch2 > epoch1)

        // Stale async decode from epoch1 MUST be rejected under navLock
        val staleApplied = updateExtrasEpoch!!.invoke(hub, epoch1, bmp1, pi1) as Boolean
        assertFalse("Stale epoch1 updateNavExtras must be rejected", staleApplied)
        assertNull("Stale bmp1 must not overwrite epoch2", hub.navManeuverBitmap.value)
        assertTrue("Stale pi1 must not overwrite epoch2 pi2", hub.currentNavContentIntent() === pi2)

        // Matching epoch2 IS applied
        val freshApplied = updateExtrasEpoch.invoke(hub, epoch2, bmp2, pi2) as Boolean
        assertTrue(freshApplied)
        assertTrue(hub.navManeuverBitmap.value === bmp2)

        // Clearing nav bumps epoch -> epoch2 can no longer re-attach extras
        hub.updateNav(null, null, null)
        assertFalse(updateExtrasEpoch.invoke(hub, epoch2, bmp2, pi2) as Boolean)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.currentNavContentIntent())

        // PackageContextCache invalidates in-flight factory write raced by clear() (onListenerDisconnected)
        val cache = PackageContextCache<String>(maxEntries = 4)
        val created = cache.getOrCreate("ru.yandex.yandexmaps", 100L) {
            cache.clear() // Simulate concurrent onListenerDisconnected() during createPackageContext()
            "stale_ctx"
        }
        assertEquals("stale_ctx", created)
        assertEquals("Cleared PackageContextCache must not retain pre-clear in-flight entry", 0, cache.size())

        val listenerSrc = File(resolveAppDir(), "src/main/java/tools/hulauncher/service/MediaNotificationListener.kt")
            .readText(StandardCharsets.UTF_8)
        assertTrue("MediaNotificationListener must use updateNavWithEpoch", listenerSrc.contains("updateNavWithEpoch("))
        assertTrue("MediaNotificationListener must pass epoch into updateNavExtras", listenerSrc.contains("hub.updateNavExtras(epoch,"))
    }

    // -------------------------------------------------------------------------
    // BUG-090: scheduleDeferredPlay refreshes lastUserPlayUptimeMs on dispatch
    // -------------------------------------------------------------------------

    @Test
    fun bug090_scheduleDeferredPlayRefreshesUserPlayGuardOnActualDispatch() {
        var nowMs = 1_000L
        val scheduled = ArrayList<Pair<Long, () -> Unit>>()
        var dispatchResult = true
        val radio = RadioController(
            initialFreqTenths = 1023,
            scheduler = { delay, block -> scheduled.add(delay to block) },
            clockMs = { nowMs }
        ).apply { dispatchCommandHook = { dispatchResult } }

        radio.togglePlayMute()
        assertTrue(radio.state.value.isPlaying)

        // Mute at t=2_000 -> starts 350ms settle window
        nowMs = 2_000L
        radio.togglePlayMute()
        assertFalse(radio.state.value.isPlaying)

        // Re-press play immediately at t=2_000 -> deferred by 350ms
        scheduled.clear()
        radio.togglePlayMute()
        assertEquals(1, scheduled.size)
        assertEquals(RadioController.TERMINATE_SETTLE_MS, scheduled[0].first)

        // Execute deferred dispatch at t=2_350
        nowMs = 2_350L
        scheduled[0].second.invoke()
        assertTrue(radio.state.value.isPlaying)

        // At t=2_600 (= 2_350 + 250ms < 400ms PLAY_GPS_GUARD_MS, while 2_000 + 600ms > 400ms!)
        nowMs = 2_600L
        radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertTrue("Full 400ms PLAY_GPS_GUARD_MS must protect deferred playback after actual dispatch", radio.state.value.isPlaying)

        // At t=2_750 (= 2_350 + 400ms), guard expires
        nowMs = 2_750L
        radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse("Guard must expire at dispatchTime + PLAY_GPS_GUARD_MS", radio.state.value.isPlaying)

        // Negative criterion: failed deferred dispatch must NOT refresh guard or stay playing
        nowMs = 5_000L
        radio.togglePlayMute() // play
        nowMs = 6_000L
        radio.togglePlayMute() // mute -> settle
        scheduled.clear()
        radio.togglePlayMute() // deferred play
        nowMs = 6_350L
        dispatchResult = false
        scheduled[0].second.invoke()
        assertFalse("Failed deferred dispatch must roll back isPlaying=false", radio.state.value.isPlaying)
        // External SET_AUDIO_TO_RADIO then immediate AUDIO_TO_GPS at 6_450 (6_000+450 > 400) proves guard was NOT refreshed to 6_350
        radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_RADIO)
        assertTrue(radio.state.value.isPlaying)
        nowMs = 6_450L
        radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse("Failed deferred dispatch must NOT refresh lastUserPlayUptimeMs", radio.state.value.isPlaying)
    }

    // -------------------------------------------------------------------------
    // BUG-091: scheduleDeferredPlay & reassertPendingFrequency serialize under dispatchLock
    // -------------------------------------------------------------------------

    @Test
    fun bug091_deferredPlayAndReassertSerializeUnderDispatchLock() {
        var nowMs = 1_000L
        val scheduled = CopyOnWriteArrayList<Pair<Long, () -> Unit>>()
        val activeDispatches = AtomicInteger(0)
        val maxConcurrentDispatches = AtomicInteger(0)
        val dispatchedFreqs = CopyOnWriteArrayList<Int>()
        val blockFirstTune = AtomicBoolean(false)
        val firstTuneEntered = CountDownLatch(1)
        val releaseFirstTune = CountDownLatch(1)

        val radio = RadioController(
            initialFreqTenths = 1023,
            scheduler = { d, fn -> scheduled.add(d to fn) },
            clockMs = { nowMs }
        )
        radio.dispatchCommandHook = { cmd ->
            val cur = activeDispatches.incrementAndGet()
            maxConcurrentDispatches.accumulateAndGet(cur, ::maxOf)
            try {
                cmd.paramFreqKhz?.let { dispatchedFreqs.add(it) }
                if (blockFirstTune.compareAndSet(true, false)) {
                    firstTuneEntered.countDown()
                    releaseFirstTune.await(5, TimeUnit.SECONDS)
                }
                true
            } finally {
                activeDispatches.decrementAndGet()
            }
        }

        // Part A: reassertPendingFrequency serialized under dispatchLock and drops stale gen after wait
        radio.setFrequencyTenths(1018)
        radio.onRadioAppOpened()
        val reassertBlock = scheduled[0].second // 1_200ms reassert for 1018
        nowMs += 1_200L
        dispatchedFreqs.clear()
        blockFirstTune.set(true)

        val pool = Executors.newFixedThreadPool(2)
        try {
            val userTuneDone = CountDownLatch(1)
            pool.execute {
                radio.setFrequencyTenths(1058)
                userTuneDone.countDown()
            }
            assertTrue(firstTuneEntered.await(5, TimeUnit.SECONDS))

            val reassertStarted = CountDownLatch(1)
            val reassertDone = CountDownLatch(1)
            pool.execute {
                reassertStarted.countDown()
                reassertBlock.invoke()
                reassertDone.countDown()
            }
            assertTrue(reassertStarted.await(5, TimeUnit.SECONDS))
            // Give thread a scheduling chance without Thread.sleep: yield while releasing after verifying contention?
            // Even better: release once reassertDone is checked over a quick Thread.yield spin bounded by iteration count
            repeat(50) { Thread.yield() }
            assertEquals(
                "reassertPendingFrequency must NOT execute IPC concurrently while dispatchLock is held",
                1,
                maxConcurrentDispatches.get()
            )
            releaseFirstTune.countDown()
            assertTrue(userTuneDone.await(5, TimeUnit.SECONDS))
            assertTrue(reassertDone.await(5, TimeUnit.SECONDS))
            assertEquals("Only newer 105.8 MHz must have dispatched (stale 101.8 dropped)", listOf(105_800), dispatchedFreqs.toList())

            // Part B: scheduleDeferredPlay serialized under dispatchLock
            val defEntered = CountDownLatch(1)
            val releaseDef = CountDownLatch(1)
            nowMs += 1_000L
            radio.togglePlayMute() // mute -> starts settle window
            scheduled.clear()
            radio.setFrequencyTenths(1018) // deferred
            val deferredBlock = scheduled[0].second
            nowMs += RadioController.TERMINATE_SETTLE_MS

            dispatchedFreqs.clear()
            maxConcurrentDispatches.set(0)
            val holdUser = AtomicBoolean(true)
            radio.dispatchCommandHook = { cmd ->
                val cur = activeDispatches.incrementAndGet()
                maxConcurrentDispatches.accumulateAndGet(cur, ::maxOf)
                try {
                    cmd.paramFreqKhz?.let { dispatchedFreqs.add(it) }
                    if (holdUser.compareAndSet(true, false)) {
                        defEntered.countDown()
                        releaseDef.await(5, TimeUnit.SECONDS)
                    }
                    true
                } finally {
                    activeDispatches.decrementAndGet()
                }
            }
            val t1Done = CountDownLatch(1)
            val t2Done = CountDownLatch(1)
            pool.execute {
                radio.setFrequencyTenths(1075)
                t1Done.countDown()
            }
            assertTrue(defEntered.await(5, TimeUnit.SECONDS))
            pool.execute {
                deferredBlock.invoke()
                t2Done.countDown()
            }
            repeat(50) { Thread.yield() }
            assertEquals(
                "scheduleDeferredPlay must NOT execute IPC concurrently while dispatchLock is held",
                1,
                maxConcurrentDispatches.get()
            )
            releaseDef.countDown()
            assertTrue(t1Done.await(5, TimeUnit.SECONDS))
            assertTrue(t2Done.await(5, TimeUnit.SECONDS))
            assertEquals("Stale deferred 101.8 must be dropped behind newer 107.5", listOf(107_500), dispatchedFreqs.toList())
        } finally {
            pool.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-092: Unregistered/unschedulable deferred play rollback & onRadioAppOpened ACC sleep cleanup
    // -------------------------------------------------------------------------

    @Test
    fun bug092_radioControllerRefusesDeferredPlayWhenUnregisteredOrUnschedulableAndClearsOemSyncOnSleep() {
        // Part A: Post-unregister() must refuse arming deferred play (never wedge isPlaying=true)
        var nowMs = 1_000L
        val scheduled = ArrayList<Pair<Long, () -> Unit>>()
        var startedEvents = 0
        val radioUnreg = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = {},
            onStartedPlaying = { startedEvents++ },
            scheduler = { d, fn -> scheduled.add(d to fn) },
            clockMs = { nowMs }
        )
        radioUnreg.togglePlayMute() // play
        nowMs = 2_000L
        radioUnreg.togglePlayMute() // mute -> enters settle window
        startedEvents = 0
        scheduled.clear()
        radioUnreg.unregister()

        nowMs = 2_050L
        radioUnreg.togglePlayMute()
        assertFalse("Post-unregister togglePlayMute must NOT wedge isPlaying=true", radioUnreg.state.value.isPlaying)
        radioUnreg.setFrequencyTenths(1053)
        assertFalse("Post-unregister setFrequencyTenths must NOT wedge isPlaying=true", radioUnreg.state.value.isPlaying)
        radioUnreg.seekUp()
        assertFalse("Post-unregister seekUp must NOT wedge isPlaying=true", radioUnreg.state.value.isPlaying)
        assertTrue(scheduled.isEmpty())
        assertEquals(0, startedEvents)

        // Part B: Null scheduler & null appContext -> schedule() rolls back via onStale (not wedged at isPlaying=true)
        var clockNoSched = 1_000L
        val radioNoSched = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = {},
            scheduler = null,
            clockMs = { clockNoSched }
        )
        radioNoSched.togglePlayMute()
        clockNoSched = 2_000L
        radioNoSched.togglePlayMute() // mute -> settle
        clockNoSched = 2_050L
        radioNoSched.togglePlayMute()
        assertFalse("Unschedulable deferred play must roll back isPlaying=false", radioNoSched.state.value.isPlaying)

        // Part C: Scheduler failure -> invokes onStale rollback cleanly
        var clockFailSched = 1_000L
        val radioFailSched = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = {},
            scheduler = { _, _ -> throw IllegalStateException("handler looper dead") },
            clockMs = { clockFailSched }
        )
        radioFailSched.togglePlayMute()
        clockFailSched = 2_000L
        radioFailSched.togglePlayMute()
        clockFailSched = 2_050L
        radioFailSched.setFrequencyTenths(1048)
        assertFalse("Failed schedule() must roll back isPlaying=false via onStale", radioFailSched.state.value.isPlaying)

        // Part D: onRadioAppOpened() clears pendingOemSyncTenths when 5s timer becomes stale after ACC sleep
        var clockSleep = 1_000L
        val sleepScheduled = ArrayList<Pair<Long, () -> Unit>>()
        val cmds = ArrayList<RadioServiceCommand>()
        val radioSleep = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { cmds.add(it) },
            scheduler = { d, fn -> sleepScheduled.add(d to fn) },
            clockMs = { clockSleep }
        )
        radioSleep.setFrequencyTenths(1053)
        sleepScheduled.clear()
        radioSleep.onRadioAppOpened()
        assertEquals(3, sleepScheduled.size)

        // Simulate ACC deep sleep beyond OEM_OPEN_WINDOW_MS + STALE_TIMER_SLACK_MS
        clockSleep += RadioController.OEM_OPEN_WINDOW_MS + RadioController.STALE_TIMER_SLACK_MS + 1_000L
        sleepScheduled.forEach { it.second.invoke() }

        // After wake, opening GalaRadio again must NOT resurrect stale 1053 reassert!
        cmds.clear()
        sleepScheduled.clear()
        radioSleep.onRadioAppOpened()
        assertTrue(
            "pendingOemSyncTenths must be cleared on stale ACC-sleep timer (got ${sleepScheduled.size} reassert timers)",
            sleepScheduled.isEmpty()
        )
        radioSleep.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = 101_800)
        assertEquals(1018, radioSleep.state.value.freqTenths)
        assertTrue(cmds.isEmpty())
    }

    // -------------------------------------------------------------------------
    // BUG-093: boundRawCharSequence embedded-control sentinels & runCatching, track fallback, playPause identity
    // -------------------------------------------------------------------------

    @Test
    fun bug093_boundRawCharSequenceFiltersEmbeddedIgnorablesTrackFallbackAndPlayPauseIdentity() {
        // Part A: Embedded nulls inside sentinel ("Not\0... Provided") must NOT truncate into "Not"
        val splitSentinel = "Not" + "\u0000".repeat(400) + " Provided"
        val bounded = AvrcpMediaParser.boundRawCharSequence(splitSentinel)
        assertNull(
            "Embedded-control padded sentinel must sanitize to null, got bounded='$bounded'",
            AvrcpMediaParser.sanitizeMediaText(bounded)
        )

        // Binder-throwing CharSequence must return null instead of throwing
        val throwingCs = object : CharSequence {
            override val length: Int = 10
            override fun get(index: Int): Char = throw RuntimeException("binder dead")
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = throw RuntimeException("binder dead")
        }
        assertNull(AvrcpMediaParser.boundRawCharSequence(throwingCs))

        // O(maxRawScan) cap preserved against oversized CharSequence
        val reads = AtomicInteger(0)
        val hugeCs = object : CharSequence {
            override val length: Int = 1_000_000
            override fun get(index: Int): Char {
                reads.incrementAndGet()
                return '\u0000'
            }
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = ""
        }
        assertNull(AvrcpMediaParser.boundRawCharSequence(hugeCs, maxRawScan = 512))
        assertTrue("Expected <= 512 reads, got ${reads.get()}", reads.get() <= 512)

        // Part B: legacyMediaReceiver track/title fallback via firstMeaningfulText
        val resolveTrack = NavMediaHub.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("resolveLegacyTrackExtra")
        }
        assertNotNull("NavMediaHub.Companion must expose resolveLegacyTrackExtra", resolveTrack)
        resolveTrack!!.isAccessible = true
        assertEquals("Real Title", resolveTrack.invoke(NavMediaHub.Companion, "   ", "Real Title"))
        assertEquals("Real Title", resolveTrack.invoke(NavMediaHub.Companion, "Not Provided", "Real Title"))
        assertEquals("Real Title", resolveTrack.invoke(NavMediaHub.Companion, "<unknown>", "Real Title"))
        assertEquals("Real Track", resolveTrack.invoke(NavMediaHub.Companion, "Real Track", "Fallback Title"))

        // Part C: playPause() must verify source identity before optimistic isPlaying flip
        lateinit var hub: NavMediaHub
        hub = NavMediaHub(
            onSendBroadcast = {
                // While fallback broadcast dispatches outside stateLock, another paused source takes over
                hub.updateMediaSessionInternal(
                    transport = FakeTransport(),
                    hasSession = true,
                    title = "YM Paused Song",
                    artist = "Band",
                    sourcePackage = "ru.yandex.music",
                    isPlaying = true,
                    artwork = null
                )
                hub.updateMediaSessionInternal(
                    transport = FakeTransport(),
                    hasSession = true,
                    title = "YM Paused Song",
                    artist = "Band",
                    sourcePackage = "ru.yandex.music",
                    isPlaying = false,
                    artwork = null
                )
            }
        )
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 1.toByte(), track = "BT Song")
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse(hub.media.value.isPlaying)

        hub.playPause()
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertFalse(
            "playPause() fallback MUST NOT flip isPlaying of a switched source",
            hub.media.value.isPlaying
        )
    }

    // -------------------------------------------------------------------------
    // BUG-094: sessionTakeoverGen increments on BT pause & fallback playPause flip
    // -------------------------------------------------------------------------

    @Test
    fun bug094_sessionTakeoverGenIncrementsOnBtPauseAndFallbackPlayPauseFlip() {
        val hub = NavMediaHub(onSendBroadcast = {}, onDispatchMediaKey = { true })
        val gate = MediaPublishDedupeGate<String>()
        val ctrlToken = "bt-controller"
        val btTransport = FakeTransport(isAlive = true)

        // 1. Live AOSP BT session playing -> cached in MediaPublishDedupeGate
        val gen0 = hub.currentTakeoverGeneration()
        val accepted = hub.updateMediaSessionInternalAccepted(
            btTransport, true, "Track 1", "Artist", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = true, artwork = null
        )
        assertTrue(accepted)
        gate.onPublishResult(ctrlToken, PlaybackState.STATE_PLAYING, gen0, accepted)
        // Negative criterion: identical callback with no state override stays deduped
        assertTrue(gate.shouldSkip(ctrlToken, PlaybackState.STATE_PLAYING, hub.currentTakeoverGeneration()))

        // 2. ROM BT pause broadcast flips isPlaying to false on preserved live BT session
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse(hub.media.value.isPlaying)
        val gen1 = hub.currentTakeoverGeneration()
        assertTrue("BT pause broadcast changing isPlaying must increment sessionTakeoverGen", gen1 > gen0)
        assertFalse(
            "Subsequent STATE_PLAYING callback must NOT be dropped by MediaPublishDedupeGate",
            gate.shouldSkip(ctrlToken, PlaybackState.STATE_PLAYING, gen1)
        )

        // 3. Fallback playPause() optimistic flip must increment sessionTakeoverGen
        val deadTransport = FakeTransport(isAlive = false)
        val gen2 = hub.currentTakeoverGeneration()
        hub.updateMediaSessionInternalAccepted(
            deadTransport, true, "Track 2", "Artist", "ru.yandex.music", isPlaying = true, artwork = null
        )
        gate.onPublishResult("ym-controller", PlaybackState.STATE_PLAYING, gen2, true)
        hub.playPause() // dead transport -> fallback MEDIA_KEY -> flips isPlaying to false
        assertFalse(hub.media.value.isPlaying)
        val gen3 = hub.currentTakeoverGeneration()
        assertTrue("Fallback playPause() flip must increment sessionTakeoverGen", gen3 > gen2)
        assertFalse(gate.shouldSkip("ym-controller", PlaybackState.STATE_PLAYING, gen3))

        // 4. Dead BT transport detached in applyBtMetadataLocked (same isPlaying) also increments sessionTakeoverGen
        val dyingBt = FakeTransport(isAlive = true)
        hub.updateMediaSessionInternalAccepted(
            dyingBt, true, "Track 3", "Artist", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = false, artwork = null
        )
        val gen4 = hub.currentTakeoverGeneration()
        dyingBt.isAlive = false
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse(hub.hasActiveTransport())
        assertTrue("Detaching activeTransportRef must increment sessionTakeoverGen", hub.currentTakeoverGeneration() > gen4)
    }

    // -------------------------------------------------------------------------
    // PROTO-004: Bare string tenths, negative strings, decimal kHz alignment
    // -------------------------------------------------------------------------

    @Test
    fun proto004_radioProtocolRejectsBareStringTenthsNegativeStringsAndAlignsDecimalKhz() {
        // Bare integer strings in 875..1080 without FM band metadata rejected
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, "999", null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, "1008", null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "999", null, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, null, "1023"))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("", " 1008 ", null, null))

        // Negative numeric strings rejected
        assertNull(RadioProtocol.parseFreqToTenths("-102.3"))
        assertNull(RadioProtocol.parseFreqToTenths("-1000"))
        assertNull(RadioProtocol.parseFreqToTenths(" -105,3 "))
        assertNull(RadioProtocol.parseFreqToTenths("FM -102.3"))

        // isValidUpdateFreqExtra decimal kHz string aligned with Double
        assertEquals(
            RadioProtocol.isValidUpdateFreqExtra(102_300.0),
            RadioProtocol.isValidUpdateFreqExtra("102300.0")
        )
        assertTrue(RadioProtocol.isValidUpdateFreqExtra("102300.0"))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra("102300,5"))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra("87500.0"))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra("108000.0"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("87499.9"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("108000.1"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("999.0"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("-102.3"))

        // Negative criterion: valid FM MHz / kHz / banded tenths accepted
        assertEquals(999, RadioProtocol.parseBroadcastFreqUpdate("FM1", null, "999", null))
        assertEquals(1008, RadioProtocol.parseBroadcastFreqUpdate("FM2", "1008", null, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, "102.3", null, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, "102300", null))
    }

    // -------------------------------------------------------------------------
    // BUG-095: NavMediaHub tears down FM Radio on direct playing package switch
    // -------------------------------------------------------------------------

    @Test
    fun bug095_navMediaHubTriggersRadioFocusTeardownOnDirectPlayingPackageSwitch() {
        var focusNotifyCount = 0
        val hub = NavMediaHub(onBtStartedPlaying = { focusNotifyCount++ })
        val ymTransport = FakeTransport()
        val spTransport = FakeTransport()

        hub.updateMediaSessionInternal(ymTransport, true, "Track 1", "A", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals(1, focusNotifyCount)

        // Same-package track metadata change stays silent
        hub.updateMediaSessionInternal(ymTransport, true, "Track 2", "B", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals("Same-package track update must NOT re-trigger onBtStartedPlaying", 1, focusNotifyCount)

        // Direct switch to another playing MediaSession package MUST notify to tear down FM Radio
        hub.updateMediaSessionInternal(spTransport, true, "Song X", "C", "com.spotify.music", isPlaying = true, artwork = null)
        assertEquals("Direct switch to another playing package must trigger onBtStartedPlaying", 2, focusNotifyCount)

        // Same-package track update on new package stays silent
        hub.updateMediaSessionInternal(spTransport, true, "Song Y", "D", "com.spotify.music", isPlaying = true, artwork = null)
        assertEquals(2, focusNotifyCount)
    }

    // -------------------------------------------------------------------------
    // BUG-096: In-flight user play guard during non-deferred RadioController IPC
    // -------------------------------------------------------------------------

    @Test
    fun bug096_inFlightUserPlayGuardBlocksStaleAudioToGpsAndIsPlayZeroDuringNonDeferredIpc() {
        var nowMs = 10_000L
        val terminated = CopyOnWriteArrayList<RadioTerminateBroadcast>()
        val radio = RadioController(
            initialFreqTenths = 1023,
            clockMs = { nowMs },
            onTerminateBroadcast = { terminated.add(it) }
        )

        val ipcEntered = CountDownLatch(1)
        val releaseIpc = CountDownLatch(1)
        val holdOnce = AtomicBoolean(true)
        radio.dispatchCommandHook = { cmd ->
            if (cmd.method == RadioServiceCommand.METHOD_SET_FREQ && holdOnce.compareAndSet(true, false)) {
                ipcEntered.countDown()
                releaseIpc.await(5, TimeUnit.SECONDS)
                nowMs += 300L // Slow 300ms Binder IPC
            }
            true
        }

        val pool = Executors.newSingleThreadExecutor()
        try {
            val tuneDone = CountDownLatch(1)
            pool.execute {
                radio.setFrequencyTenths(1053)
                tuneDone.countDown()
            }
            assertTrue(ipcEntered.await(5, TimeUnit.SECONDS))

            // Stale OEM AUDIO_TO_GPS & IS_PLAY(0) arrive MID-IPC
            radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
            radio.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 0)
            releaseIpc.countDown()
            assertTrue(tuneDone.await(5, TimeUnit.SECONDS))

            assertTrue("Stale AUDIO_TO_GPS/IS_PLAY(0) mid-IPC must NOT abort user play", radio.state.value.isPlaying)
            assertEquals(1053, radio.state.value.freqTenths)
            assertTrue("Must NOT send terminate broadcasts on stale mid-IPC OEM echo", terminated.isEmpty())

            // Commit-time PLAY_GPS_GUARD_MS anchor preserved (committed at 10_300ms)
            nowMs = 10_500L
            radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
            assertTrue("Guard must stay active 200ms post-commit", radio.state.value.isPlaying)
            nowMs = 10_700L
            radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
            assertFalse("Guard must expire at commit + 400ms", radio.state.value.isPlaying)

            // Same protection for togglePlayMute() mid-IPC
            nowMs = 12_000L
            val playEntered = CountDownLatch(1)
            val releasePlay = CountDownLatch(1)
            radio.dispatchCommandHook = {
                playEntered.countDown()
                releasePlay.await(5, TimeUnit.SECONDS)
                true
            }
            val playDone = CountDownLatch(1)
            pool.execute {
                radio.togglePlayMute()
                playDone.countDown()
            }
            assertTrue(playEntered.await(5, TimeUnit.SECONDS))
            radio.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 0)
            releasePlay.countDown()
            assertTrue(playDone.await(5, TimeUnit.SECONDS))
            assertTrue("togglePlayMute mid-IPC must ignore stale IS_PLAY(0)", radio.state.value.isPlaying)

            // Negative criterion: explicit onExternalAudioTookFocus() mid-IPC STILL aborts & terminates
            nowMs = 13_000L
            radio.togglePlayMute() // mute
            terminated.clear()
            nowMs = 14_000L
            val extEntered = CountDownLatch(1)
            val releaseExt = CountDownLatch(1)
            radio.dispatchCommandHook = {
                extEntered.countDown()
                releaseExt.await(5, TimeUnit.SECONDS)
                true
            }
            val extDone = CountDownLatch(1)
            pool.execute {
                radio.togglePlayMute()
                extDone.countDown()
            }
            assertTrue(extEntered.await(5, TimeUnit.SECONDS))
            radio.onExternalAudioTookFocus()
            releaseExt.countDown()
            assertTrue(extDone.await(5, TimeUnit.SECONDS))
            assertFalse("Explicit onExternalAudioTookFocus mid-IPC must abort play", radio.state.value.isPlaying)
            assertTrue("Racing IPC after explicit focus loss must terminate OEM service", terminated.isNotEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // HW-002: Emergency chime AudioFocusRequest, STREAM_ALARM >=75% fallback, active call respect
    // -------------------------------------------------------------------------

    @Test
    fun hw002_emergencyChimeAudioFocusAlarmFallbackAndActiveCallRespect() {
        val resolveSpec = SoftChimePlayer.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("resolveAudioSpec")
        }
        assertNotNull("SoftChimePlayer.Companion must expose resolveAudioSpec policy helper", resolveSpec)
        resolveSpec!!.isAccessible = true

        fun readProp(obj: Any, name: String): Any? =
            obj.javaClass.getMethod("get${name.replaceFirstChar { it.uppercaseChar() }}").invoke(obj)

        // 1. EMERGENCY with audible notifications & no DND & no active call
        val normalEmerg = resolveSpec.invoke(SoftChimePlayer.Companion, ChimePattern.EMERGENCY, false, false, false)!!
        assertEquals(AudioManager.STREAM_NOTIFICATION, readProp(normalEmerg, "streamType"))
        assertTrue((readProp(normalEmerg, "volumePercent") as Int) >= 75)
        assertEquals(true, readProp(normalEmerg, "requestTransientDuckFocus"))
        assertEquals(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, readProp(normalEmerg, "usage"))
        assertEquals(false, readProp(normalEmerg, "suppressedByCall"))

        // 2. EMERGENCY when STREAM_NOTIFICATION is muted -> STREAM_ALARM at >= 75% with USAGE_ALARM
        val mutedEmerg = resolveSpec.invoke(SoftChimePlayer.Companion, ChimePattern.EMERGENCY, true, false, false)!!
        assertEquals(AudioManager.STREAM_ALARM, readProp(mutedEmerg, "streamType"))
        assertTrue((readProp(mutedEmerg, "volumePercent") as Int) >= 75)
        assertEquals(true, readProp(mutedEmerg, "requestTransientDuckFocus"))
        assertEquals(AudioAttributes.USAGE_ALARM, readProp(mutedEmerg, "usage"))
        assertEquals(false, readProp(mutedEmerg, "suppressedByCall"))

        // 3. EMERGENCY when DND is active -> STREAM_ALARM at >= 75% with USAGE_ALARM
        val dndEmerg = resolveSpec.invoke(SoftChimePlayer.Companion, ChimePattern.EMERGENCY, false, true, false)!!
        assertEquals(AudioManager.STREAM_ALARM, readProp(dndEmerg, "streamType"))
        assertTrue((readProp(dndEmerg, "volumePercent") as Int) >= 75)
        assertEquals(AudioAttributes.USAGE_ALARM, readProp(dndEmerg, "usage"))

        // 4. Active call respected (suppressedByCall = true)
        val inCallEmerg = resolveSpec.invoke(SoftChimePlayer.Companion, ChimePattern.EMERGENCY, true, true, true)!!
        assertEquals(true, readProp(inCallEmerg, "suppressedByCall"))

        // 5. Non-emergency pattern keeps STREAM_NOTIFICATION @ 45% with zero AudioFocus steal
        val warmupSpec = resolveSpec.invoke(SoftChimePlayer.Companion, ChimePattern.WARMUP, true, true, false)!!
        assertEquals(AudioManager.STREAM_NOTIFICATION, readProp(warmupSpec, "streamType"))
        assertEquals(45, readProp(warmupSpec, "volumePercent"))
        assertEquals(false, readProp(warmupSpec, "requestTransientDuckFocus"))

        // 6. Verify public Context constructor exists alongside legacy 0-arg constructor
        val ctxCtor = SoftChimePlayer::class.java.getConstructor(Context::class.java)
        assertNotNull(ctxCtor)

        // 7. Verify API 26+ AudioFocusRequest + abandonAudioFocusRequest runtime lifecycle with fake ChimeAudioEnvironment
        val envClass = Class.forName("tools.hulauncher.service.ChimeAudioEnvironment")
        val tokenClass = Class.forName("tools.hulauncher.service.ChimeFocusToken")
        val requestedFocus = AtomicInteger(0)
        val abandonedFocus = AtomicInteger(0)
        val abandonLatch = CountDownLatch(1)
        val inCallFlag = AtomicBoolean(false)
        val observedStream = AtomicInteger(-1)
        val observedVol = AtomicInteger(-1)
        val toneStarts = AtomicInteger(0)

        val envProxy = Proxy.newProxyInstance(envClass.classLoader, arrayOf(envClass)) { _, method, _ ->
            when (method.name) {
                "isNotificationMuted" -> true
                "isDndActive" -> false
                "isInActiveCall" -> inCallFlag.get()
                "requestTransientDuckFocus" -> {
                    requestedFocus.incrementAndGet()
                    Proxy.newProxyInstance(tokenClass.classLoader, arrayOf(tokenClass)) { _, tm, _ ->
                        if (tm.name == "abandon") {
                            abandonedFocus.incrementAndGet()
                            abandonLatch.countDown()
                        }
                        null
                    }
                }
                else -> null
            }
        }
        val richCtor = SoftChimePlayer::class.java.declaredConstructors.first { it.parameterCount == 5 }
        richCtor.isAccessible = true
        val specFactory: (Int, Int) -> ChimeToneHandle = { stream, vol ->
            observedStream.set(stream)
            observedVol.set(vol)
            object : ChimeToneHandle {
                override fun startTone(toneType: Int, durationMs: Int): Boolean {
                    toneStarts.incrementAndGet()
                    return true
                }
                override fun release() = Unit
            }
        }
        val monoClock: () -> Long = { System.nanoTime() / 1_000_000L }
        val player = richCtor.newInstance(specFactory, envProxy, 50L, 40L, monoClock) as SoftChimePlayer
        try {
            player.playPattern(ChimePattern.EMERGENCY)
            assertTrue("AudioFocus must be abandoned after EMERGENCY playback completes", abandonLatch.await(3, TimeUnit.SECONDS))
            assertEquals(AudioManager.STREAM_ALARM, observedStream.get())
            assertTrue(observedVol.get() >= 75)
            assertEquals(requestedFocus.get(), abandonedFocus.get())
            assertTrue(requestedFocus.get() >= 1)
            assertEquals(2, toneStarts.get())
        } finally {
            player.release()
        }

        // Source contract for Android API 26+ AudioFocusRequest wiring & LacettiApp Context wiring
        val src = File(resolveAppDir(), "src/main/java/tools/hulauncher/service/SoftChimePlayer.kt")
            .readText(StandardCharsets.UTF_8)
        assertTrue(src.contains("AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK"))
        assertTrue(src.contains("AudioFocusRequest.Builder"))
        assertTrue(src.contains("abandonAudioFocusRequest"))
        assertTrue(src.contains("USAGE_ALARM"))
        assertTrue(src.contains("STREAM_ALARM"))
        val appSrc = File(resolveAppDir(), "src/main/java/tools/hulauncher/LacettiApp.kt")
            .readText(StandardCharsets.UTF_8)
        assertTrue(
            "LacettiApp must wire SoftChimePlayer(this) with Context so AndroidChimeAudioEnvironment is active",
            appSrc.contains("softChimePlayer = SoftChimePlayer(this)")
        )
        assertFalse(
            "LacettiApp must not construct 0-arg SoftChimePlayer() with null Context",
            appSrc.contains("softChimePlayer = SoftChimePlayer()")
        )
    }

    // -------------------------------------------------------------------------
    // PROTO-009: Multi-dot, negative, MW/LW/SW bands, Float/Double/String bare tenths, placeholder freqStr
    // -------------------------------------------------------------------------

    @Test
    fun proto009_radioProtocolRejectsMultiDotNegativeMwLwSwAndPlaceholderFreqStrAliasing() {
        // Negative & multi-dot strings (including mixed sign prefixes like "-+102.3")
        assertNull(RadioProtocol.parseFreqToTenths("-102.3"))
        assertNull(RadioProtocol.parseFreqToTenths("-1000"))
        assertNull(RadioProtocol.parseFreqToTenths("-+102.3"))
        assertNull(RadioProtocol.parseFreqToTenths("\u2212102.3"))
        assertNull(RadioProtocol.parseFreqToTenths("\u2212+102.3"))
        assertNull(RadioProtocol.parseFreqToTenths("102.3.4"))
        assertNull(RadioProtocol.parseFreqToTenths("102,3,4"))
        assertNull(RadioProtocol.parseFreqToTenths("102..3"))
        assertNull(RadioProtocol.parseFreqToTenths(".102.3"))
        assertNull(RadioProtocol.parseFreqToTenths("102.3,4 MHz"))

        // Float / Double / String bare-tenths anti-aliasing without explicit FM band
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 999.0, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 999.0f, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, null, 1023.0))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, null, 1023.0f))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "999.0", null, null))

        // AM / MW / LW / SW band & kHz/кГц rejection uniformly across fmOrAm, freqStr, freqExtraAny, valueExtraAny
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("MW", null, 999, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("mw1", "102.3", 102_300, 1023))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("LW", "102.3", 102_300, 1023))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("SW", "102.3", 102_300, 1023))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("SW2", null, 999, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("FM1", "MW 999", 102_300, 1023))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("FM1", "LW 225", 102_300, 1023))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("FM1", "SW1 9500", 102_300, 1023))
        assertNull("String freqExtraAny MW must be rejected", RadioProtocol.parseBroadcastFreqUpdate(null, null, "MW 9990", null))
        assertNull("String freqExtraAny SW must be rejected", RadioProtocol.parseBroadcastFreqUpdate(null, null, "SW 9500", null))
        assertNull("String freqExtraAny kHz must be rejected", RadioProtocol.parseBroadcastFreqUpdate(null, null, "9990 kHz", null))
        assertNull("String freqExtraAny кГц must be rejected", RadioProtocol.parseBroadcastFreqUpdate(null, null, "999 кГц", null))
        assertNull("String freqExtraAny AM must be rejected even with fmOrAm=FM1", RadioProtocol.parseBroadcastFreqUpdate("FM1", null, "AM 999", null))
        assertNull("String valueExtraAny LW must be rejected", RadioProtocol.parseBroadcastFreqUpdate(null, null, null, "LW 9990"))
        assertNull("String valueExtraAny kHz must be rejected", RadioProtocol.parseBroadcastFreqUpdate("FM1", null, null, "9990 kHz"))

        // Non-numeric placeholder freqStr ('---') must NOT disable bare-tenths anti-aliasing
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "---", 999, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "---", 999.0, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "---", "999", null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "N/A", null, 1023))

        // Negative criteria: valid FM frequencies continue working
        assertEquals(875, RadioProtocol.parseBroadcastFreqUpdate(null, "87.5", null, null))
        assertEquals(1080, RadioProtocol.parseBroadcastFreqUpdate(null, "108.0 MHz", null, null))
        assertEquals(875, RadioProtocol.parseBroadcastFreqUpdate(null, null, 87_500, null))
        assertEquals(1080, RadioProtocol.parseBroadcastFreqUpdate(null, null, 108_000, null))
        assertEquals(999, RadioProtocol.parseBroadcastFreqUpdate("FM1", null, 999, null))
        assertEquals(999, RadioProtocol.parseBroadcastFreqUpdate("FM1", null, 999.0, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, "---", 102_300, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate("FM", "FM 102.3", null, null))
    }

    // -------------------------------------------------------------------------
    // PROTO-011: UTF-16 surrogate pair boundary & unpaired surrogate stripping
    // -------------------------------------------------------------------------

    @Test
    fun proto011_avrcpMediaParserPreservesIntactSurrogatesAndStripsSplitOrUnpairedSurrogates() {
        val noteEmoji = "\uD83C\uDFB5" // U+1F3B5 musical note

        // boundRawCharSequence must back up by 1 char when output cap (272) lands on high surrogate
        val rawAtCap = "a".repeat(AvrcpMediaParser.MAX_MEDIA_TEXT_LEN + 15) + noteEmoji
        val boundedCap = AvrcpMediaParser.boundRawCharSequence(rawAtCap)
        assertNotNull(boundedCap)
        assertEquals("Must back up before split high surrogate", AvrcpMediaParser.MAX_MEDIA_TEXT_LEN + 15, boundedCap!!.length)
        assertFalse("Last char must not be lone high surrogate", boundedCap.last().isHighSurrogate())

        // boundRawCharSequence must also back up when maxRawScan lands on high surrogate
        assertEquals("aaaaa", AvrcpMediaParser.boundRawCharSequence("aaaaa$noteEmoji", maxRawScan = 6))
        // Intact emoji within limit is preserved
        assertEquals("aaaaa$noteEmoji", AvrcpMediaParser.boundRawCharSequence("aaaaa$noteEmoji", maxRawScan = 7))
        // Lone high surrogate only -> null
        assertNull(AvrcpMediaParser.boundRawCharSequence("\uD83C"))

        // sanitizeMediaText strips unpaired high & low surrogates while keeping intact pairs
        assertEquals("Song", AvrcpMediaParser.sanitizeMediaText("Song\uD83C"))
        assertNull(AvrcpMediaParser.sanitizeMediaText("\uD800"))
        assertNull(AvrcpMediaParser.sanitizeMediaText("\uDC00"))
        assertNull(AvrcpMediaParser.sanitizeMediaText("\uDC00\uD800"))
        assertEquals("ABC", AvrcpMediaParser.sanitizeMediaText("A\uD800B\uDC00C"))
        assertEquals(noteEmoji, AvrcpMediaParser.sanitizeMediaText("\uD800$noteEmoji"))
        assertEquals("Music $noteEmoji Hit", AvrcpMediaParser.sanitizeMediaText("Music $noteEmoji Hit"))
        assertNull(AvrcpMediaParser.sanitizeMediaText("Not\uD800 Provided"))
    }
}
