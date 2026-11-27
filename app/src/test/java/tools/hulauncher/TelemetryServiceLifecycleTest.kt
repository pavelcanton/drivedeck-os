package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.service.ProviderSubscriptionResult
import tools.hulauncher.service.TelemetryServiceLifecycle

class TelemetryServiceLifecycleTest {

    @Test
    fun repeatedStartForegroundServiceCallsPostForegroundEveryTimeWithoutRecreatingChannel() {
        val events = mutableListOf<String>()
        var channelCreateCalls = 0
        var foregroundCalls = 0
        val registerCalls = mutableListOf<Pair<Boolean, Boolean>>()
        var gnssCalls = 0

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = {
                channelCreateCalls++
                events += "channel"
                true
            },
            postForegroundNotification = {
                foregroundCalls++
                events += "foreground"
            },
            removeForegroundNotification = { events += "stopForeground" },
            hasFinePermission = { true },
            hasCoarsePermission = { true },
            registerLocationProviders = { hasFine, forceRebind ->
                registerCalls += hasFine to forceRebind
                events += "register($hasFine,$forceRebind)"
                ProviderSubscriptionResult(subscribedAny = true, subscribedGps = hasFine)
            },
            registerGnssCallback = {
                gnssCalls++
                events += "gnss"
                true
            },
            stopSelfWithId = { id -> events += "stopSelf($id)" },
            startWatchdog = { events += "watchdogStart" },
            stopWatchdog = { events += "watchdogStop" },
            unregisterSensors = { events += "unregister" }
        )

        // Cold start: onCreate + initial onStartCommand(1)
        lifecycle.onCreate()
        assertTrue(lifecycle.onStartCommand(startId = 1))

        // Repeated startForegroundService deliveries from MainActivity.onResume()
        assertTrue(lifecycle.onStartCommand(startId = 2))
        assertTrue(lifecycle.onStartCommand(startId = 3))
        assertTrue(lifecycle.onStartCommand(startId = 4))

        assertEquals("NotificationChannel must be created exactly once per service lifetime", 1, channelCreateCalls)
        assertEquals("startForeground() must run on onCreate + every onStartCommand delivery", 5, foregroundCalls)
        assertEquals("Healthy GPS/GNSS subscriptions must not be torn down on resume", 1, registerCalls.size)
        assertEquals(true to false, registerCalls.single())
        assertEquals(1, gnssCalls)
        assertTrue(lifecycle.channelCreated)
        assertTrue(lifecycle.isListening)
        assertTrue(lifecycle.listeningWithFine)
        assertTrue(lifecycle.gnssRegistered)

        // Destroy resets state cleanly so a subsequent cold restart recreates channel and sensors
        lifecycle.onDestroy()
        assertFalse(lifecycle.channelCreated)
        assertFalse(lifecycle.isListening)
        assertFalse(lifecycle.listeningWithFine)
        assertFalse(lifecycle.gnssRegistered)

        lifecycle.onCreate()
        assertEquals(2, channelCreateCalls)
        assertEquals(6, foregroundCalls)
        assertEquals(2, registerCalls.size)
        assertEquals(2, gnssCalls)
    }

    @Test
    fun noPermissionStartCallsForegroundBeforeStopSelfWithStartIdAndReturnsNotSticky() {
        val events = mutableListOf<String>()
        val stoppedIds = mutableListOf<Int>()
        var registerCount = 0

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = {
                events += "channel"
                true
            },
            postForegroundNotification = { events += "foreground" },
            removeForegroundNotification = { events += "stopForeground" },
            hasFinePermission = { false },
            hasCoarsePermission = { false },
            registerLocationProviders = { _, _ ->
                registerCount++
                ProviderSubscriptionResult(subscribedAny = true, subscribedGps = true)
            },
            registerGnssCallback = { true },
            stopSelfWithId = { id ->
                stoppedIds += id
                events += "stopSelf($id)"
            },
            startWatchdog = { events += "watchdogStart" },
            stopWatchdog = { events += "watchdogStop" },
            unregisterSensors = { events += "unregister" }
        )

        lifecycle.onCreate()
        val sticky = lifecycle.onStartCommand(startId = 7)

        assertFalse("Missing permissions must return START_NOT_STICKY", sticky)
        assertEquals(listOf(7), stoppedIds)
        assertEquals(0, registerCount)
        assertFalse(lifecycle.isListening)
        assertEquals(
            listOf("channel", "foreground", "watchdogStart", "foreground", "stopSelf(7)"),
            events
        )
    }

    @Test
    fun coarseToFinePermissionUpgradeRebindsAndRegistersGnss() {
        var hasFine = false
        val hasCoarse = true
        val registerCalls = mutableListOf<Pair<Boolean, Boolean>>()
        var gnssCalls = 0

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = {},
            removeForegroundNotification = {},
            hasFinePermission = { hasFine },
            hasCoarsePermission = { hasCoarse },
            registerLocationProviders = { fine, forceRebind ->
                registerCalls += fine to forceRebind
                ProviderSubscriptionResult(subscribedAny = true, subscribedGps = fine)
            },
            registerGnssCallback = {
                gnssCalls++
                true
            },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = {}
        )

        // Start with COARSE only
        lifecycle.onCreate()
        assertTrue(lifecycle.onStartCommand(startId = 1))
        assertTrue(lifecycle.isListening)
        assertFalse(lifecycle.listeningWithFine)
        assertFalse(lifecycle.gnssRegistered)
        assertEquals(listOf(false to false), registerCalls)
        assertEquals(0, gnssCalls)

        // User upgrades permission to FINE in Android Settings -> MainActivity.onResume() restarts service
        hasFine = true
        assertTrue(lifecycle.onStartCommand(startId = 2))
        assertTrue(lifecycle.isListening)
        assertTrue(lifecycle.listeningWithFine)
        assertTrue(lifecycle.gnssRegistered)
        assertEquals(listOf(false to false, true to true), registerCalls)
        assertEquals(1, gnssCalls)
    }

    @Test
    fun failedGpsAndGnssRegistrationsRetryCleanlyWithoutTearingDownHealthyGps() {
        var gpsReady = false
        var gnssReady = false
        val registerCalls = mutableListOf<Pair<Boolean, Boolean>>()
        var gnssAttempts = 0

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = {},
            removeForegroundNotification = {},
            hasFinePermission = { true },
            hasCoarsePermission = { true },
            registerLocationProviders = { hasFine, forceRebind ->
                registerCalls += hasFine to forceRebind
                // NETWORK always succeeds; GPS succeeds only once gpsReady == true
                ProviderSubscriptionResult(subscribedAny = true, subscribedGps = hasFine && gpsReady)
            },
            registerGnssCallback = {
                gnssAttempts++
                gnssReady
            },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = {}
        )

        // 1. Initial start: NETWORK succeeds, GPS & GNSS fail -> listeningWithFine MUST remain false
        lifecycle.onCreate()
        assertTrue(lifecycle.isListening)
        assertFalse("NETWORK-only subscription must NOT set listeningWithFine=true", lifecycle.listeningWithFine)
        assertFalse("Failed GNSS registration must NOT mark gnssRegistered=true", lifecycle.gnssRegistered)
        assertEquals(1, registerCalls.size)
        assertEquals(1, gnssAttempts)

        // 2. GPS becomes ready, GNSS still fails -> onStartCommand rebinds GPS (forceRebind=true)
        gpsReady = true
        assertTrue(lifecycle.onStartCommand(startId = 1))
        assertTrue(lifecycle.listeningWithFine)
        assertFalse(lifecycle.gnssRegistered)
        assertEquals(listOf(true to false, true to true), registerCalls)
        assertEquals(2, gnssAttempts)

        // 3. GNSS becomes ready -> next onStartCommand retries ONLY GNSS without tearing down healthy GPS updates
        gnssReady = true
        assertTrue(lifecycle.onStartCommand(startId = 2))
        assertTrue(lifecycle.listeningWithFine)
        assertTrue(lifecycle.gnssRegistered)
        assertEquals("Healthy GPS listener must not be rebound solely to retry GNSS", 2, registerCalls.size)
        assertEquals(3, gnssAttempts)

        // 4. Subsequent onProviderEnabled still triggers clean forceRebind=true without duplicating GNSS
        lifecycle.onProviderEnabled()
        assertEquals(3, registerCalls.size)
        assertEquals(true to true, registerCalls.last())
        assertEquals(3, gnssAttempts)
    }

    @Test
    fun failedChannelCreationRetriesOnSubsequentStartCommandUntilSuccess() {
        var channelAttempts = 0
        var allowChannel = false
        var foregroundPosts = 0

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = {
                channelAttempts++
                allowChannel
            },
            postForegroundNotification = { foregroundPosts++ },
            removeForegroundNotification = {},
            hasFinePermission = { true },
            hasCoarsePermission = { true },
            registerLocationProviders = { fine, _ -> ProviderSubscriptionResult(subscribedAny = true, subscribedGps = fine) },
            registerGnssCallback = { true },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = {}
        )

        lifecycle.onCreate()
        assertFalse(lifecycle.channelCreated)
        assertEquals(1, channelAttempts)

        assertTrue(lifecycle.onStartCommand(startId = 1))
        assertFalse(lifecycle.channelCreated)
        assertEquals(2, channelAttempts)

        allowChannel = true
        assertTrue(lifecycle.onStartCommand(startId = 2))
        assertTrue(lifecycle.channelCreated)
        assertEquals(3, channelAttempts)

        // Once created, subsequent onStartCommand deliveries do not recreate the channel
        assertTrue(lifecycle.onStartCommand(startId = 3))
        assertEquals(3, channelAttempts)
        assertEquals(4, foregroundPosts)
    }

    @Test
    fun failedInitialProviderRegistrationRetriesWithForceRebindFalse() {
        var providersReady = false
        val registerCalls = mutableListOf<Pair<Boolean, Boolean>>()

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = {},
            removeForegroundNotification = {},
            hasFinePermission = { true },
            hasCoarsePermission = { true },
            registerLocationProviders = { hasFine, forceRebind ->
                registerCalls += hasFine to forceRebind
                ProviderSubscriptionResult(subscribedAny = providersReady, subscribedGps = hasFine && providersReady)
            },
            registerGnssCallback = { true },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = {}
        )

        lifecycle.onCreate()
        assertFalse(lifecycle.isListening)
        assertFalse(lifecycle.listeningWithFine)
        assertEquals(listOf(true to false), registerCalls)

        providersReady = true
        assertTrue(lifecycle.onStartCommand(startId = 1))
        assertTrue(lifecycle.isListening)
        assertTrue(lifecycle.listeningWithFine)
        assertEquals(
            "Retry after subscribedAny=false must pass forceRebind=false",
            listOf(true to false, true to false),
            registerCalls
        )
    }

    @Test
    fun onDestroyExecutesExactTeardownCallbackOrderAndResetsFlags() {
        val events = mutableListOf<String>()
        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = {},
            removeForegroundNotification = { events += "stopForeground" },
            hasFinePermission = { true },
            hasCoarsePermission = { true },
            registerLocationProviders = { fine, _ -> ProviderSubscriptionResult(subscribedAny = true, subscribedGps = fine) },
            registerGnssCallback = { true },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = { events += "watchdogStop" },
            unregisterSensors = { events += "unregister" }
        )

        lifecycle.onCreate()
        assertTrue(lifecycle.onStartCommand(startId = 1))
        events.clear()

        lifecycle.onDestroy()
        assertEquals(listOf("watchdogStop", "unregister", "stopForeground"), events)
        assertFalse(lifecycle.channelCreated)
        assertFalse(lifecycle.isListening)
        assertFalse(lifecycle.listeningWithFine)
        assertFalse(lifecycle.gnssRegistered)
    }

    @Test
    fun onProviderEnabledWithoutPermissionsIsSafeNoOp() {
        var registerCalls = 0
        var gnssCalls = 0
        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = {},
            removeForegroundNotification = {},
            hasFinePermission = { false },
            hasCoarsePermission = { false },
            registerLocationProviders = { _, _ ->
                registerCalls++
                ProviderSubscriptionResult(subscribedAny = true, subscribedGps = true)
            },
            registerGnssCallback = {
                gnssCalls++
                true
            },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = {}
        )

        lifecycle.onProviderEnabled()
        assertEquals(0, registerCalls)
        assertEquals(0, gnssCalls)
        assertFalse(lifecycle.isListening)
        assertFalse(lifecycle.listeningWithFine)
    }
}
