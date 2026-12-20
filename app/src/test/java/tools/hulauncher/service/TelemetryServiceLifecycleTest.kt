package tools.hulauncher.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.service.ProviderSubscriptionResult
import tools.hulauncher.service.TelemetryService
import tools.hulauncher.service.TelemetryServiceLifecycle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

class TelemetryServiceLifecycleTest {
    /**
     * Independent specification-level reference model for TelemetryServiceLifecycle state transitions.
     */
    private class ReferenceLifecycleOracle {
        var channelCreated: Boolean = false
        var isListening: Boolean = false
        var listeningWithFine: Boolean = false
        var gnssRegistered: Boolean = false

        var channelCalls: Int = 0
        var foregroundCalls: Int = 0
        var removeForegroundCalls: Int = 0
        var watchdogStartCalls: Int = 0
        var watchdogStopCalls: Int = 0
        var unregisterCalls: Int = 0
        var unregisterGnssCalls: Int = 0
        val registerHistory = mutableListOf<Pair<Boolean, Boolean>>()
        var gnssCalls: Int = 0
        val stoppedIds = mutableListOf<Int>()

        fun onCreate(
            allowChannel: Boolean,
            hasFine: Boolean,
            hasCoarse: Boolean,
            subAny: Boolean,
            subGps: Boolean,
            allowGnss: Boolean
        ) {
            ensureFg(allowChannel)
            sync(hasFine, hasCoarse, forceRebind = false, subAny = subAny, subGps = subGps, allowGnss = allowGnss)
            watchdogStartCalls++
        }

        fun onStartCommand(
            startId: Int,
            allowChannel: Boolean,
            hasFine: Boolean,
            hasCoarse: Boolean,
            subAny: Boolean,
            subGps: Boolean,
            allowGnss: Boolean
        ): Boolean {
            ensureFg(allowChannel)
            if (!hasFine && !hasCoarse) {
                if (gnssRegistered) {
                    unregisterGnssCalls++
                    gnssRegistered = false
                }
                isListening = false
                listeningWithFine = false
                stoppedIds += startId
                return false
            }
            if (!isListening || (hasFine && !listeningWithFine) || (!hasFine && (listeningWithFine || gnssRegistered))) {
                sync(hasFine, hasCoarse, forceRebind = isListening, subAny = subAny, subGps = subGps, allowGnss = allowGnss)
            } else if (hasFine && !gnssRegistered) {
                gnssCalls++
                if (allowGnss) gnssRegistered = true
            }
            return true
        }

        fun onProviderEnabled(
            hasFine: Boolean,
            hasCoarse: Boolean,
            subAny: Boolean,
            subGps: Boolean,
            allowGnss: Boolean
        ) {
            sync(hasFine, hasCoarse, forceRebind = true, subAny = subAny, subGps = subGps, allowGnss = allowGnss)
        }

        fun onDestroy() {
            watchdogStopCalls++
            unregisterCalls++
            gnssRegistered = false
            isListening = false
            listeningWithFine = false
            channelCreated = false
            removeForegroundCalls++
        }

        private fun ensureFg(allowChannel: Boolean) {
            if (!channelCreated) {
                channelCalls++
                if (allowChannel) channelCreated = true
            }
            foregroundCalls++
        }

        private fun sync(
            hasFine: Boolean,
            hasCoarse: Boolean,
            forceRebind: Boolean,
            subAny: Boolean,
            subGps: Boolean,
            allowGnss: Boolean
        ) {
            if (!hasFine && !hasCoarse) {
                if (gnssRegistered) {
                    unregisterGnssCalls++
                    gnssRegistered = false
                }
                isListening = false
                listeningWithFine = false
                return
            }
            if (!hasFine && gnssRegistered) {
                unregisterGnssCalls++
                gnssRegistered = false
            }
            registerHistory += hasFine to forceRebind
            if (hasFine) {
                if (forceRebind && gnssRegistered) {
                    unregisterGnssCalls++
                    gnssRegistered = false
                }
                if (!gnssRegistered) {
                    gnssCalls++
                    if (allowGnss) gnssRegistered = true
                }
            }
            isListening = subAny
            listeningWithFine = hasFine && subGps
        }
    }

    @Test
    fun shouldDispatchStartExhaustive64StateTruthTable() {
        var statesChecked = 0
        for (isRunning in listOf(false, true)) {
            for (force in listOf(false, true)) {
                for (hasFineNow in listOf(false, true)) {
                    for (isListeningAny in listOf(false, true)) {
                        for (isListeningWithFine in listOf(false, true)) {
                            for (isGnssRegistered in listOf(false, true)) {
                                // Independent contract: must dispatch startForegroundService iff service is stopped,
                                // forced, not listening at all, or FINE permission is granted while GPS or GNSS is missing.
                                val expected = !isRunning ||
                                    force ||
                                    !isListeningAny ||
                                    (hasFineNow && (!isListeningWithFine || !isGnssRegistered))
                                val actual = TelemetryService.shouldDispatchStart(
                                    isRunning = isRunning,
                                    force = force,
                                    hasFineNow = hasFineNow,
                                    isListeningAny = isListeningAny,
                                    isListeningWithFine = isListeningWithFine,
                                    isGnssRegistered = isGnssRegistered
                                )
                                assertEquals(
                                    "shouldDispatchStart mismatch for run=$isRunning force=$force fine=$hasFineNow " +
                                        "any=$isListeningAny fineL=$isListeningWithFine gnss=$isGnssRegistered",
                                    expected,
                                    actual
                                )
                                statesChecked++
                            }
                        }
                    }
                }
            }
        }
        assertEquals(64, statesChecked)
    }

    @Test
    fun threeHundredStepRandomStateMachineFuzzerMatchesIndependentLifecycleOracle() {
        val rng = Random(20261128)
        var allowChannel = false
        var hasFine = false
        var hasCoarse = false
        var subAny = false
        var subGps = false
        var allowGnss = false

        var channelCalls = 0
        var foregroundCalls = 0
        var removeForegroundCalls = 0
        var watchdogStartCalls = 0
        var watchdogStopCalls = 0
        var unregisterCalls = 0
        var unregisterGnssCalls = 0
        val registerHistory = mutableListOf<Pair<Boolean, Boolean>>()
        var gnssCalls = 0
        val stoppedIds = mutableListOf<Int>()

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = {
                channelCalls++
                allowChannel
            },
            postForegroundNotification = { foregroundCalls++ },
            removeForegroundNotification = { removeForegroundCalls++ },
            hasFinePermission = { hasFine },
            hasCoarsePermission = { hasCoarse },
            registerLocationProviders = { fine, forceRebind ->
                registerHistory += fine to forceRebind
                ProviderSubscriptionResult(subscribedAny = subAny, subscribedGps = fine && subGps)
            },
            registerGnssCallback = {
                gnssCalls++
                allowGnss
            },
            stopSelfWithId = { id -> stoppedIds += id },
            startWatchdog = { watchdogStartCalls++ },
            stopWatchdog = { watchdogStopCalls++ },
            unregisterSensors = { unregisterCalls++ },
            unregisterGnssCallback = { unregisterGnssCalls++ }
        )
        val oracle = ReferenceLifecycleOracle()

        var nextStartId = 1
        for (step in 0 until 300) {
            // Randomly toggle environmental conditions (permissions, ROM channel/GPS/GNSS readiness)
            allowChannel = rng.nextBoolean()
            hasFine = rng.nextBoolean()
            hasCoarse = rng.nextBoolean()
            subAny = rng.nextBoolean()
            subGps = subAny && rng.nextBoolean()
            allowGnss = rng.nextBoolean()

            when (rng.nextInt(10)) {
                0, 1 -> {
                    lifecycle.onCreate()
                    oracle.onCreate(allowChannel, hasFine, hasCoarse, subAny, subGps, allowGnss)
                }
                2, 3, 4, 5 -> {
                    val sid = nextStartId++
                    val actualSticky = lifecycle.onStartCommand(sid)
                    val expectedSticky = oracle.onStartCommand(sid, allowChannel, hasFine, hasCoarse, subAny, subGps, allowGnss)
                    assertEquals("Step $step START_STICKY mismatch", expectedSticky, actualSticky)
                }
                6, 7 -> {
                    lifecycle.onProviderEnabled()
                    oracle.onProviderEnabled(hasFine, hasCoarse, subAny, subGps, allowGnss)
                }
                else -> {
                    lifecycle.onDestroy()
                    oracle.onDestroy()
                }
            }

            assertEquals("Step $step channelCreated", oracle.channelCreated, lifecycle.channelCreated)
            assertEquals("Step $step isListening", oracle.isListening, lifecycle.isListening)
            assertEquals("Step $step listeningWithFine", oracle.listeningWithFine, lifecycle.listeningWithFine)
            assertEquals("Step $step gnssRegistered", oracle.gnssRegistered, lifecycle.gnssRegistered)
            assertEquals("Step $step channelCalls", oracle.channelCalls, channelCalls)
            assertEquals("Step $step foregroundCalls", oracle.foregroundCalls, foregroundCalls)
            assertEquals("Step $step removeForegroundCalls", oracle.removeForegroundCalls, removeForegroundCalls)
            assertEquals("Step $step watchdogStartCalls", oracle.watchdogStartCalls, watchdogStartCalls)
            assertEquals("Step $step watchdogStopCalls", oracle.watchdogStopCalls, watchdogStopCalls)
            assertEquals("Step $step unregisterCalls", oracle.unregisterCalls, unregisterCalls)
            assertEquals("Step $step unregisterGnssCalls", oracle.unregisterGnssCalls, unregisterGnssCalls)
            assertEquals("Step $step registerHistory", oracle.registerHistory, registerHistory)
            assertEquals("Step $step gnssCalls", oracle.gnssCalls, gnssCalls)
            assertEquals("Step $step stoppedIds", oracle.stoppedIds, stoppedIds)
        }
    }

    @Test
    fun exactCallbackOrderingForColdStartDuplicateStartPermissionUpgradeRecoveryAndTeardown() {
        val events = mutableListOf<String>()
        var allowChannel = false
        var hasFine = false
        var hasCoarse = false
        var netReady = false
        var gpsReady = false
        var gnssReady = false

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = {
                events += "channel($allowChannel)"
                allowChannel
            },
            postForegroundNotification = { events += "foreground" },
            removeForegroundNotification = { events += "stopForeground" },
            hasFinePermission = { hasFine },
            hasCoarsePermission = { hasCoarse },
            registerLocationProviders = { fine, forceRebind ->
                events += "register($fine,$forceRebind)"
                ProviderSubscriptionResult(subscribedAny = netReady || (fine && gpsReady), subscribedGps = fine && gpsReady)
            },
            registerGnssCallback = {
                events += "gnss($gnssReady)"
                gnssReady
            },
            stopSelfWithId = { id -> events += "stopSelf($id)" },
            startWatchdog = { events += "watchdogStart" },
            stopWatchdog = { events += "watchdogStop" },
            unregisterSensors = { events += "unregister" },
            unregisterGnssCallback = { events += "unregisterGnss" }
        )

        // 1. No-permission start: foreground posted BEFORE stopSelf(startId), returns START_NOT_STICKY
        lifecycle.onCreate()
        assertFalse(lifecycle.onStartCommand(startId = 7))
        assertEquals(listOf("channel(false)", "foreground", "watchdogStart", "channel(false)", "foreground", "stopSelf(7)"), events)
        assertFalse(lifecycle.channelCreated)
        assertFalse(lifecycle.isListening)

        // 2. Channel creation succeeds + COARSE permission granted + providers fail -> retries with forceRebind=false
        events.clear()
        allowChannel = true
        hasCoarse = true
        assertTrue(lifecycle.onStartCommand(startId = 8))
        assertTrue(lifecycle.channelCreated)
        assertFalse(lifecycle.isListening)
        assertEquals(listOf("channel(true)", "foreground", "register(false,false)"), events)

        // 3. NETWORK ready under COARSE -> channel NOT recreated; forceRebind=false because !isListening
        events.clear()
        netReady = true
        assertTrue(lifecycle.onStartCommand(startId = 9))
        assertTrue(lifecycle.isListening)
        assertFalse(lifecycle.listeningWithFine)
        assertEquals(listOf("foreground", "register(false,false)"), events)

        // 4. Duplicate start under healthy COARSE -> only foreground posted, no duplicate registration
        events.clear()
        assertTrue(lifecycle.onStartCommand(startId = 10))
        assertEquals(listOf("foreground"), events)

        // 5. COARSE -> FINE upgrade while GPS & GNSS transiently fail -> forceRebind=true, listeningWithFine stays false
        events.clear()
        hasFine = true
        assertTrue(lifecycle.onStartCommand(startId = 11))
        assertTrue(lifecycle.isListening)
        assertFalse(lifecycle.listeningWithFine)
        assertFalse(lifecycle.gnssRegistered)
        assertEquals(listOf("foreground", "register(true,true)", "gnss(false)"), events)

        // 6. GPS becomes ready, GNSS still fails -> rebinds GPS, listeningWithFine becomes true
        events.clear()
        gpsReady = true
        assertTrue(lifecycle.onStartCommand(startId = 12))
        assertTrue(lifecycle.listeningWithFine)
        assertFalse(lifecycle.gnssRegistered)
        assertEquals(listOf("foreground", "register(true,true)", "gnss(false)"), events)

        // 7. GNSS becomes ready -> retries ONLY GNSS without tearing down healthy GPS!
        events.clear()
        gnssReady = true
        assertTrue(lifecycle.onStartCommand(startId = 13))
        assertTrue(lifecycle.gnssRegistered)
        assertEquals(listOf("foreground", "gnss(true)"), events)

        // 8. Duplicate start under fully healthy FINE+GNSS -> strictly foreground only
        events.clear()
        assertTrue(lifecycle.onStartCommand(startId = 14))
        assertEquals(listOf("foreground"), events)

        // 9. Provider re-enabled -> forceRebind=true re-registers GNSS callback cleanly (ACC wake recovery)
        events.clear()
        lifecycle.onProviderEnabled()
        assertEquals(listOf("register(true,true)", "unregisterGnss", "gnss(true)"), events)

        // 10. Exact onDestroy teardown order: watchdogStop -> unregister -> stopForeground + full flag reset
        events.clear()
        lifecycle.onDestroy()
        assertEquals(listOf("watchdogStop", "unregister", "stopForeground"), events)
        assertFalse(lifecycle.channelCreated)
        assertFalse(lifecycle.isListening)
        assertFalse(lifecycle.listeningWithFine)
        assertFalse(lifecycle.gnssRegistered)

        // 11. Cold restart recreates channel and sensors cleanly
        events.clear()
        lifecycle.onCreate()
        assertEquals(listOf("channel(true)", "foreground", "register(true,false)", "gnss(true)", "watchdogStart"), events)
        assertTrue(lifecycle.channelCreated && lifecycle.isListening && lifecycle.listeningWithFine && lifecycle.gnssRegistered)
    }

    @Test
    fun concurrentStartStopAndProviderRebindRaceThroughMainLooperMaintainsCleanInvariants() {
        val foregroundCount = AtomicInteger(0)
        val stopSelfCount = AtomicInteger(0)
        val destroyCount = AtomicInteger(0)
        val activeFine = AtomicReference(true)
        val activeCoarse = AtomicReference(true)

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = { foregroundCount.incrementAndGet() },
            removeForegroundNotification = {},
            hasFinePermission = { activeFine.get() },
            hasCoarsePermission = { activeCoarse.get() },
            registerLocationProviders = { fine, _ -> ProviderSubscriptionResult(subscribedAny = true, subscribedGps = fine) },
            registerGnssCallback = { true },
            stopSelfWithId = { stopSelfCount.incrementAndGet() },
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = { destroyCount.incrementAndGet() }
        )

        // Mirrors TelemetryService marshaling concurrent callbacks onto mainHandler
        val mainLooperSim = Executors.newSingleThreadExecutor()
        val producers = Executors.newFixedThreadPool(8)
        val startGate = CountDownLatch(1)
        val submitted = CountDownLatch(8)
        val failure = AtomicReference<Throwable?>(null)
        val startIdSeq = AtomicInteger(1)

        try {
            for (tid in 0 until 8) {
                producers.submit {
                    val rng = Random(20261128 + tid * 31)
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        for (i in 0 until 64) {
                            val op = rng.nextInt(5)
                            mainLooperSim.execute {
                                try {
                                    when (op) {
                                        0 -> lifecycle.onCreate()
                                        1, 2 -> lifecycle.onStartCommand(startIdSeq.getAndIncrement())
                                        3 -> lifecycle.onProviderEnabled()
                                        4 -> lifecycle.onDestroy()
                                    }
                                } catch (t: Throwable) {
                                    failure.compareAndSet(null, t)
                                }
                            }
                            if (i % 16 == 0) {
                                activeFine.set(rng.nextBoolean())
                                activeCoarse.set(rng.nextBoolean())
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        submitted.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue(submitted.await(10, TimeUnit.SECONDS))

            // Drain main looper with a final authoritative onDestroy()
            val finalDrained = CountDownLatch(1)
            mainLooperSim.execute {
                try {
                    lifecycle.onDestroy()
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    finalDrained.countDown()
                }
            }
            assertTrue(finalDrained.await(10, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Concurrent lifecycle race failure", it) }

            assertTrue("Expected foreground posts during race", foregroundCount.get() > 0)
            assertTrue("Expected teardowns during race", destroyCount.get() > 0)
            assertTrue("stopSelfCount non-negative", stopSelfCount.get() >= 0)
            assertFalse(lifecycle.channelCreated)
            assertFalse(lifecycle.isListening)
            assertFalse(lifecycle.listeningWithFine)
            assertFalse(lifecycle.gnssRegistered)
        } finally {
            producers.shutdownNow()
            mainLooperSim.shutdownNow()
            producers.awaitTermination(5, TimeUnit.SECONDS)
            mainLooperSim.awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
