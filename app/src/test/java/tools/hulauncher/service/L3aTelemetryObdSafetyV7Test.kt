package tools.hulauncher.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
import tools.hulauncher.automotive.DtcEntry
import tools.hulauncher.automotive.DtcSeverity
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.TripSnapshot
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive behavioral, protocol, concurrency, and performance TDD suite for Lane L3a (23 Spec IDs):
 * TelemetryService, TelemetryHub, ObdLiveState, ObdBleManager, ObdBleAndroidRuntime,
 * SafetyCoPilotRuntime, SoftChimePlayer, and ScreenBrightnessController.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class L3aTelemetryObdSafetyV7Test {

    // =========================================================================
    // Helper deterministic OBD actor runtime
    // =========================================================================

    private class FakeObdHandle(
        private val onDiscover: () -> Unit = {},
        private val onWrite: (String) -> Unit = {}
    ) : ObdGattHandle {
        var callbacks: ObdGattCallbacks? = null
        var closed: Boolean = false
        var discoverCalls: Int = 0
        var notifyResult: NotifyEnableResult = NotifyEnableResult.NO_CCCD
        val written = mutableListOf<String>()

        override fun discoverServices(): Boolean {
            discoverCalls++
            onDiscover()
            return true
        }

        override fun resolveUart(): Boolean = true
        override fun enableNotifications(): NotifyEnableResult = notifyResult
        override fun writeCommand(bytes: ByteArray): Boolean {
            val cmd = String(bytes, Charsets.US_ASCII)
            written.add(cmd)
            onWrite(cmd.trim())
            return true
        }

        override fun close() { closed = true }
    }

    private class FakeObdRuntime : ObdActorRuntime {
        override var postConnectDiscoveryDelayMs: Long = 0L
        var btListener: ((Boolean) -> Unit)? = null
        var started = false
        var activeHandle: FakeObdHandle? = null
        var connectException: Exception? = null
        var allowConnect = true
        var autoReply = true
        var notifyResult: NotifyEnableResult = NotifyEnableResult.NO_CCCD
        val pendingWork = ArrayDeque<Pair<Long, () -> Unit>>()
        val postedCallbacks = ArrayDeque<() -> Unit>()
        var responder: (String) -> String = { cmd ->
            when (cmd) {
                "ATZ" -> "ELM327 v1.5\r>"
                "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0", "AT FE" -> "OK\r>"
                "ATRV" -> "14.1V\r>"
                "0105" -> "41 05 7A\r>"
                "010C" -> "41 0C 0B B8\r>"
                else -> "NO DATA\r>"
            }
        }

        override fun setBluetoothStateListener(listener: ((Boolean) -> Unit)?) { btListener = listener }
        override fun postControl(block: () -> Unit) { started = true; block() }
        override fun postIfStarted(block: () -> Unit) { if (started) block() }
        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) { pendingWork.addLast(delayMs to block) }
        override fun cancelPendingWork() { pendingWork.clear() }
        override fun shutdown(onWorkerCleanup: () -> Unit) { pendingWork.clear(); started = false; onWorkerCleanup() }
        override fun logWarn(message: String) = Unit

        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? {
            connectException?.let { throw it }
            if (!allowConnect) return null
            lateinit var h: FakeObdHandle
            h = FakeObdHandle(
                onDiscover = { postedCallbacks.addLast { h.callbacks?.onServicesDiscovered(h, 0) } },
                onWrite = { cmd ->
                    if (autoReply) {
                        val reply = responder(cmd)
                        postedCallbacks.addLast {
                            h.callbacks?.onCharacteristicWrite(h, 0)
                            h.callbacks?.onCharacteristicChanged(h, reply.toByteArray(Charsets.US_ASCII))
                        }
                    }
                }
            )
            h.notifyResult = notifyResult
            h.callbacks = callbacks
            activeHandle = h
            return h to "OBD BLE"
        }

        fun pump(maxSteps: Int = 30) {
            var steps = 0
            while ((postedCallbacks.isNotEmpty() || pendingWork.isNotEmpty()) && steps < maxSteps) {
                if (postedCallbacks.isNotEmpty()) postedCallbacks.removeFirst().invoke()
                else pendingWork.removeFirst().second.invoke()
                steps++
            }
        }

        fun connectToReady(mgr: ObdBleManager, acquireKwp: Boolean = true) {
            pump(1)
            val h = requireNotNull(activeHandle)
            h.callbacks?.onConnectionStateChange(h, 0, 2)
            var guard = 0
            while (guard++ < 40) {
                val st = mgr.state.value
                val ready = st.status == ObdConnectionStatus.CONNECTED && (!acquireKwp || st.coolantTempC != null)
                if (ready && postedCallbacks.isEmpty()) break
                if (postedCallbacks.isNotEmpty()) postedCallbacks.removeFirst().invoke()
                else if (pendingWork.isNotEmpty()) pendingWork.removeFirst().second.invoke()
                else break
            }
            assertEquals("FakeObdRuntime must reach CONNECTED", ObdConnectionStatus.CONNECTED, mgr.state.value.status)
            if (acquireKwp) assertNotNull("FakeObdRuntime must acquire KWP coolant", mgr.state.value.coolantTempC)
            assertTrue("postedCallbacks must be drained before next command", postedCallbacks.isEmpty())
        }
    }

    // =========================================================================
    // 1. TelemetryHub: BUG-041..045, CONCURRENCY-019, CONCURRENCY-037
    // =========================================================================

    @Test
    fun bug041_restoreLifetimeCountersBypasses4hAutoResetAndClearsUndoBackupAndRemainder() {
        val nowEpoch = AtomicLong(1_700_050_000_000L)
        val hub = TelemetryHub(nowEpochMsProvider = { nowEpoch.get() })

        // Create an active Trip A and take a reset backup
        hub.onLocationUpdate(55.3550, 86.0873, 15f, true, 0f, true, 5f, 10_000L, nowEpoch.get())
        hub.onLocationUpdate(55.3570, 86.0873, 15f, true, 0f, true, 5f, 20_000L, nowEpoch.get() + 10_000L)
        hub.checkSignalFreshness(20_500L) // accumulate 500ms runtimeRemainderMs
        hub.resetTrip(21_000L, TripLegId.TRIP_A)

        // Restore a backup whose Trip A lastUpdateEpochMs is 6 hours older than nowEpoch!
        val sixHoursAgo = nowEpoch.get() - (6L * 3_600_000L)
        val restoredA = PersistedTripState(
            distanceKm = 12.5,
            elapsedMs = 900_000L,
            movingMs = 850_000L,
            maxSpeedKmh = 92.0,
            lastUpdateEpochMs = sixHoursAgo
        )
        hub.syncLifetimeCounters(restoreGpsKm = 120.0, restoreEngineSec = 3_600L, restoreTripA = restoredA)

        assertEquals(
            "Explicit restoreLifetimeCounters must NOT wipe >= 4h old restored Trip A via auto-reset",
            12.5,
            hub.state.value.trip.distanceKm,
            1e-3
        )
        assertFalse(
            "restoreLifetimeCounters must clear stale lastResetBackup so undo cannot clobber restored state",
            hub.undoLastResetTrip(22_000L)
        )
        val remField = TelemetryHub::class.java.getDeclaredField("runtimeRemainderMs").apply { isAccessible = true }
        assertEquals("restoreLifetimeCounters must zero runtimeRemainderMs", 0L, remField.getLong(hub))
    }

    @Test
    fun bug042_syncLifetimeCountersAlwaysSyncsStateLifetimeEngineSecEvenWhenAlreadyPersisted() {
        val hub = TelemetryHub(initialLifetimeEngineSec = 50L)
        hub.checkSignalFreshness(1_000L) // anchor runtime clock
        // Advance 20s -> 70s (crosses 60s quantum -> state=70, persisted still 50)
        hub.checkSignalFreshness(21_000L)
        assertEquals(70L, hub.state.value.lifetimeEngineSec)
        // Advance +20s -> 90s (same minute bucket -> state stays 70)
        hub.checkSignalFreshness(41_000L)
        // Advance +20s -> 110s (110 - 50 == 60 -> auto-persisted! state STILL stale at 70!)
        hub.checkSignalFreshness(61_000L)
        assertEquals(110L, hub.currentLifetimeEngineSec())

        hub.syncLifetimeCounters()
        assertEquals(
            "syncLifetimeCounters() must always sync state.value.lifetimeEngineSec to exact counter",
            110L,
            hub.state.value.lifetimeEngineSec
        )
    }

    @Test
    fun bug043_tripResetLegToggleSelectAnd4hAutoResetPersistImmediately() {
        val batchCalls = AtomicInteger(0)
        val lastPersistedLeg = AtomicReference<TripLegId?>(null)
        val lastPersistedTripA = AtomicReference<PersistedTripState?>(null)
        val hub = TelemetryHub(
            onPersistTelemetryBatch = { _, _, tripA, _, activeLeg ->
                batchCalls.incrementAndGet()
                lastPersistedLeg.set(activeLeg)
                lastPersistedTripA.set(tripA)
            }
        )
        // 1) selectTripLeg must persist immediately
        val c0 = batchCalls.get()
        hub.selectTripLeg(TripLegId.TRIP_B)
        assertTrue("selectTripLeg must immediately persist batch", batchCalls.get() > c0)
        assertEquals(TripLegId.TRIP_B, lastPersistedLeg.get())

        // 2) toggleTripLeg must persist immediately
        val c1 = batchCalls.get()
        hub.toggleTripLeg()
        assertTrue("toggleTripLeg must immediately persist batch", batchCalls.get() > c1)
        assertEquals(TripLegId.TRIP_A, lastPersistedLeg.get())

        // 3) resetTrip must persist immediately
        hub.onLocationUpdate(55.3550, 86.0873, 10f, true, 0f, true, 5f, 10_000L, 1_700_000_010_000L)
        hub.onLocationUpdate(55.3560, 86.0873, 10f, true, 0f, true, 5f, 20_000L, 1_700_000_020_000L)
        val c2 = batchCalls.get()
        hub.resetTrip(25_000L, TripLegId.TRIP_A)
        assertTrue("resetTrip must immediately persist batch", batchCalls.get() > c2)
        assertEquals(0.0, lastPersistedTripA.get()!!.distanceKm, 1e-6)

        // 4) 4-hour monotonic auto-reset on next small fix (< 0.5 km step) must persist immediately
        hub.onLocationUpdate(55.3561, 86.0873, 10f, true, 0f, true, 5f, 30_000L, 1_700_000_030_000L)
        hub.onLocationUpdate(55.3571, 86.0873, 10f, true, 0f, true, 5f, 40_000L, 1_700_000_040_000L)
        val c3 = batchCalls.get()
        val after4h = 40_000L + (4L * 3_600_000L) + 5_000L
        hub.onLocationUpdate(55.3572, 86.0873, 5f, true, 0f, true, 5f, after4h, 1_700_020_000_000L)
        assertTrue("4-hour Trip A auto-reset must immediately persist batch", batchCalls.get() > c3)

        // 5) Constructor-time 4-hour auto-reset marks tripStateDirty so syncLifetimeCounters() persists wiped Trip A
        val bootPersistCalls = AtomicInteger(0)
        val bootHub = TelemetryHub(
            initialTripAState = PersistedTripState(distanceKm = 8.0, elapsedMs = 600_000L, lastUpdateEpochMs = 1_700_000_000_000L),
            nowEpochMsProvider = { 1_700_000_000_000L + 5L * 3_600_000L },
            onPersistTelemetryBatch = { _, _, _, _, _ -> bootPersistCalls.incrementAndGet() }
        )
        assertEquals(0.0, bootHub.state.value.trip.distanceKm, 1e-6)
        bootHub.syncLifetimeCounters()
        assertTrue("Constructor 4h auto-reset must mark tripStateDirty for syncLifetimeCounters()", bootPersistCalls.get() >= 1)
    }

    @Test
    fun bug044_lifetimeOdometerNeverDropsDistanceWhenTripBResetMidDrive() {
        val hub = TelemetryHub(initialLifetimeGpsKm = 100.0)
        // Drive 111 m north
        hub.onLocationUpdate(55.3550, 86.0873, 11.1f, true, 0f, true, 5f, 10_000L, 1_700_000_010_000L)
        hub.onLocationUpdate(55.3560, 86.0873, 11.1f, true, 0f, true, 5f, 20_000L, 1_700_000_020_000L)
        val kmAfterLeg1 = hub.state.value.lifetimeGpsKm
        assertTrue("Expected ~0.111 km accumulated", kmAfterLeg1 - 100.0 in 0.10..0.12)

        // Reset Trip B while moving!
        hub.resetTrip(25_000L, TripLegId.TRIP_B)
        assertEquals(0.0, hub.state.value.tripB.distanceKm, 1e-9)

        // Next GPS fix 111 m further north MUST still add +0.111 km to lifetimeGpsKm!
        hub.onLocationUpdate(55.3570, 86.0873, 11.1f, true, 0f, true, 5f, 30_000L, 1_700_000_030_000L)
        val kmAfterLeg2 = hub.state.value.lifetimeGpsKm
        assertTrue(
            "Lifetime odometer must advance ~0.111 km across Trip B reset (before=$kmAfterLeg1 after=$kmAfterLeg2)",
            kmAfterLeg2 - kmAfterLeg1 in 0.10..0.12
        )
    }

    @Test
    fun bug045_cachedLocationZeroesStaleSpeedDoesNotExtendGpsTimeoutAndSanitizesEpoch() {
        val hub = TelemetryHub()
        val liveEpoch = 1_700_000_010_000L
        hub.onLocationUpdate(55.3550, 86.0873, 25f, true, 0f, true, 5f, 10_000L, liveEpoch, isGpsProvider = true)
        hub.onGnssUpdate(12, 8)
        assertEquals(90.0, hub.state.value.speedKmh, 0.2)
        assertEquals(liveEpoch, hub.state.value.lastFixEpochMs)

        // Inject fresh cached GPS location at t=15s with negative/regressing epochMs
        assertTrue(
            hub.onLocationUpdate(
                55.3560, 86.0873, 0f, false, 0f, false, 10f,
                monotonicMs = 15_000L, epochMs = -500L,
                isGpsProvider = true, isCached = true, isCachedFresh = true
            )
        )
        assertEquals("Cached location must zero stale GPS speedKmh", 0.0, hub.state.value.speedKmh, 1e-6)
        assertTrue(
            "lastFixEpochMs must remain non-negative and non-regressing (got ${hub.state.value.lastFixEpochMs})",
            hub.state.value.lastFixEpochMs >= liveEpoch
        )
        // At t=23s (> 12s after live GPS at 10s, even though cached GPS was at 15s), GPS satellites MUST time out!
        hub.checkSignalFreshness(23_000L)
        assertEquals(
            "Cached GPS location must NOT extend live GPS freshness timer (satellites must clear after 12s from live fix)",
            0,
            hub.state.value.satellitesUsed
        )
    }

    @Test
    fun concurrency019_undoBackupPreservedOnInvalidAgeAndMonotonicClockNeverRegresses() {
        val hub = TelemetryHub()
        hub.onLocationUpdate(55.3550, 86.0873, 12f, true, 0f, true, 5f, 10_000L, 1_700_000_010_000L)
        hub.onLocationUpdate(55.3560, 86.0873, 12f, true, 0f, true, 5f, 20_000L, 1_700_000_020_000L)
        val distBeforeReset = hub.state.value.trip.distanceKm
        assertTrue(distBeforeReset > 0.05)

        hub.resetTrip(25_000L, TripLegId.TRIP_A)
        // Out-of-order clock call before resetAtMonoMs -> returns false, MUST NOT wipe lastResetBackup!
        assertFalse(hub.undoLastResetTrip(monotonicMs = 20_000L))
        // Immediately following valid call within window MUST succeed!
        assertTrue("Invalid negative-age undo must NOT destroy lastResetBackup", hub.undoLastResetTrip(monotonicMs = 26_000L))
        assertEquals(distBeforeReset, hub.state.value.trip.distanceKm, 1e-6)

        // Advance lastObservedMonoMs via watchdog to 50_000L, then deliver live GPS fix with mono=40_000L -> lastObservedMonoMs must NOT regress!
        hub.checkSignalFreshness(50_000L)
        hub.onLocationUpdate(55.3570, 86.0873, 12f, true, 0f, true, 5f, 40_000L, 1_700_000_040_000L)
        val monoField = TelemetryHub::class.java.getDeclaredField("lastObservedMonoMs").apply { isAccessible = true }
        assertTrue("lastObservedMonoMs must never regress below 50_000L", monoField.getLong(hub) >= 50_000L)
    }

    @Test
    fun concurrency037_onGnssUpdateAcquiresTelemetryHubLock() {
        val hub = TelemetryHub()
        val lockObj = TelemetryHub::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(hub)!!
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val gnssDone = CountDownLatch(1)

        val holder = Thread {
            synchronized(lockObj) {
                lockHeld.countDown()
                releaseLock.await(3, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        holder.start()
        assertTrue(lockHeld.await(2, TimeUnit.SECONDS))

        val updater = Thread {
            hub.onGnssUpdate(14, 9)
            gnssDone.countDown()
        }.apply { isDaemon = true }
        updater.start()
        try {
            assertFalse(
                "onGnssUpdate() must block while TelemetryHub.lock is held (synchronized with checkSignalFreshnessLocked)",
                gnssDone.await(150, TimeUnit.MILLISECONDS)
            )
        } finally {
            releaseLock.countDown()
            holder.join(2_000L)
            updater.join(2_000L)
        }
        assertTrue(gnssDone.await(2, TimeUnit.SECONDS))
        assertEquals(9, hub.state.value.satellitesUsed)
    }

    // =========================================================================
    // 2. TelemetryService: CONCURRENCY-018, BUG-115, BUG-116, BUG-117
    // =========================================================================

    @Test
    fun concurrency018_telemetryServiceDestroyDrainsWorkerBarrierBeforeSatelliteResetAndFlush() {
        val execMethod = TelemetryService.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("executeDestroySequence") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 7
        }
        assertNotNull("TelemetryService.Companion must expose deterministic executeDestroySequence coordinator", execMethod)
        execMethod!!.isAccessible = true
        val events = mutableListOf<String>()
        execMethod.invoke(
            TelemetryService.Companion,
            { events += "markDestroyed" },
            { events += "clearMain" },
            { events += "lifecycleDestroy" },
            { timeoutMs: Long ->
                assertTrue("Drain barrier timeout must be bounded > 0", timeoutMs in 1L..2_000L)
                events += "drainWorkerBarrier"
                true
            },
            { events += "clearAndQuitWorker" },
            { events += "resetSatellites" },
            { events += "flushHost" }
        )
        assertEquals(
            listOf("markDestroyed", "clearMain", "lifecycleDestroy", "drainWorkerBarrier", "clearAndQuitWorker", "resetSatellites", "flushHost"),
            events
        )
    }

    @Test
    fun bug115_syncSensorsUnregistersGnssOnFineToCoarseDowngradeAndFullRevocation() {
        var hasFine = true
        var hasCoarse = true
        var unregisterGnssCalls = 0
        var resetSatCalls = 0
        val lc = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = {},
            removeForegroundNotification = {},
            hasFinePermission = { hasFine },
            hasCoarsePermission = { hasCoarse },
            registerLocationProviders = { fine, _ -> ProviderSubscriptionResult(subscribedAny = true, subscribedGps = fine) },
            registerGnssCallback = { true },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = {},
            unregisterGnssCallback = { unregisterGnssCalls++ },
            onResetSatellites = { resetSatCalls++ }
        )
        lc.onCreate()
        assertTrue(lc.gnssRegistered)

        // Downgrade FINE -> COARSE: GNSS MUST be unregistered & satellites reset!
        hasFine = false
        lc.onProviderEnabled()
        assertFalse("FINE->COARSE downgrade must clear gnssRegistered", lc.gnssRegistered)
        assertEquals("FINE->COARSE downgrade must invoke unregisterGnssCallback", 1, unregisterGnssCalls)
        assertTrue("FINE->COARSE downgrade must reset satellites", resetSatCalls >= 1)

        // Upgrade back to FINE, then revoke BOTH permissions -> onStartCommand must also unregister GNSS!
        hasFine = true
        assertTrue(lc.onStartCommand(2))
        assertTrue(lc.gnssRegistered)
        hasFine = false
        hasCoarse = false
        assertFalse(lc.onStartCommand(3))
        assertFalse("Full revocation must clear gnssRegistered", lc.gnssRegistered)
        assertEquals("Full revocation must invoke unregisterGnssCallback", 2, unregisterGnssCalls)
    }

    @Test
    fun bug116_watchdogIdleChecksTripBAndRebindOnWakeCoalesces() {
        val idleMethod = TelemetryService.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("isWatchdogIdle") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 1
        }
        assertNotNull("TelemetryService.Companion must expose isWatchdogIdle(TelemetryState?)", idleMethod)
        idleMethod!!.isAccessible = true

        val completelyIdle = TelemetryState(hasFix = false, speedKmh = 0.0, manualZoomLocked = false)
        assertTrue(idleMethod.invoke(TelemetryService.Companion, completelyIdle) as Boolean)

        val tripBActive = completelyIdle.copy(tripB = TripSnapshot(distanceKm = 2.4, elapsedMs = 120_000L))
        assertFalse(
            "Watchdog idle predicate MUST return false when Trip B is active",
            idleMethod.invoke(TelemetryService.Companion, tripBActive) as Boolean
        )

        val rebindMethod = TelemetryService.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("tryCoalesceRebind") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 4
        }
        assertNotNull("TelemetryService.Companion must expose tryCoalesceRebind behavioral coordinator", rebindMethod)
        rebindMethod!!.isAccessible = true
        val pending = AtomicBoolean(false)
        val postedQueue = ArrayList<() -> Unit>()
        val ranCount = AtomicInteger(0)
        val firstPosted = rebindMethod.invoke(
            TelemetryService.Companion, pending, { false },
            { r: () -> Unit -> postedQueue.add(r); true }, { ranCount.incrementAndGet(); Unit }
        ) as Boolean
        val secondPosted = rebindMethod.invoke(
            TelemetryService.Companion, pending, { false },
            { r: () -> Unit -> postedQueue.add(r); true }, { ranCount.incrementAndGet(); Unit }
        ) as Boolean
        assertTrue("First wake rebind must enqueue", firstPosted)
        assertFalse("Duplicate wake rebind before first executes must coalesce", secondPosted)
        assertEquals(1, postedQueue.size)
        postedQueue.removeAt(0).invoke()
        assertEquals(1, ranCount.get())
        assertFalse("Pending flag must reset after main callback executes", pending.get())
    }

    @Test
    fun bug117_workerHotPathExceptionIsolationNeverPropagatesRuntimeException() {
        val isolateMethod = TelemetryService.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("runWorkerSafe") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 3
        }
        assertNotNull("TelemetryService.Companion must expose runWorkerSafe exception isolation helper", isolateMethod)
        isolateMethod!!.isAccessible = true
        val errorsLogged = AtomicInteger(0)
        // Must swallow RuntimeException cleanly with bounded logging
        val ok = isolateMethod.invoke(
            TelemetryService.Companion,
            "location",
            { _: String, _: Exception -> errorsLogged.incrementAndGet(); Unit },
            { throw IllegalStateException("HAL vendor parcel crash") }
        ) as Boolean
        assertFalse(ok)
        assertEquals(1, errorsLogged.get())
    }

    // =========================================================================
    // 3. OBD Suite: BUG-046, PROTO-001, CONCURRENCY-020, CONCURRENCY-021, BUG-118, BUG-119, CONCURRENCY-038
    // =========================================================================

    @Test
    fun bug046_obdLiveStateMotoHoursFallbackWhenRpmAndVoltsAbsentAndZeroRpmOverridesChargerVoltage() {
        // Coolant-only live reading (no RPM, no batteryVolts) -> engineRunningForMotoHours MUST be null (not false!)
        val coolantOnly = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 82,
            rpm = null,
            batteryVolts = null
        )
        assertTrue(coolantOnly.hasLiveReadings)
        assertNull(
            "engineRunningForMotoHours must return null when both RPM and batteryVolts are absent",
            coolantOnly.engineRunningForMotoHours
        )

        // Explicit rpm == 0 with high float/charger voltage (13.8 V) -> engine is OFF!
        val onChargerEngineOff = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 45,
            rpm = 0,
            batteryVolts = 13.8
        )
        assertFalse("Explicit rpm == 0 must override charger voltage 13.8V", onChargerEngineOff.isEngineRunning)
        assertEquals(false, onChargerEngineOff.engineRunningForMotoHours)

        // RPM absent + high voltage 14.1V -> still infers engine running
        val noRpmAlternatorOn = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 85,
            rpm = null,
            batteryVolts = 14.1
        )
        assertTrue(noRpmAlternatorOn.isEngineRunning)
        assertEquals(true, noRpmAlternatorOn.engineRunningForMotoHours)
    }

    @Test
    fun proto001_mode03DtcScanErrorStateBufferCapPromptStrayPromptBrownoutAndKwpTimeout() {
        // 1) NO DATA / 7F 03 12 / CAN ERROR must NOT advance lastDtcScanEpochMs and MUST set dtcScanError
        val errField = ObdLiveState::class.java.declaredFields.firstOrNull { it.name == "dtcScanError" }
        assertNotNull("ObdLiveState must expose dtcScanError for truthful Mode 03 error rendering", errField)
        errField!!.isAccessible = true

        for (errPayload in listOf("NO DATA\r>", "7F 03 12\r>", "CAN ERROR\r>")) {
            val rt = FakeObdRuntime()
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            try {
                rt.connectToReady(mgr, acquireKwp = true)
                rt.autoReply = false
                mgr.requestReadOnlyDtcScan()
                rt.pump(1) // sends 03\r
                val h = rt.activeHandle!!
                assertEquals("03\r", h.written.last())
                h.callbacks?.onCharacteristicWrite(h, 0)
                h.callbacks?.onCharacteristicChanged(h, errPayload.toByteArray(Charsets.US_ASCII))
                assertFalse(mgr.state.value.dtcScanInProgress)
                assertEquals(
                    "Failed Mode 03 ($errPayload) must NEVER stamp lastDtcScanEpochMs",
                    0L,
                    mgr.state.value.lastDtcScanEpochMs
                )
                assertNotNull("Failed Mode 03 ($errPayload) must populate dtcScanError", errField.get(mgr.state.value))
            } finally {
                mgr.close()
            }
        }

        // 2) Buffer cap > 2048 bytes + '>' AND stray empty '>' prompt
        run {
            val rt = FakeObdRuntime()
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            try {
                rt.connectToReady(mgr, acquireKwp = true)
                rt.autoReply = false
                mgr.requestReadOnlyDtcScan()
                rt.pump(1)
                val h = rt.activeHandle!!
                h.callbacks?.onCharacteristicWrite(h, 0)

                // Stray empty prompt '>' MUST NOT terminate dtcScanInFlight!
                h.callbacks?.onCharacteristicChanged(h, "  \r\n>".toByteArray(Charsets.US_ASCII))
                assertTrue("Stray empty '>' must NOT abort Mode 03 scan", mgr.state.value.dtcScanInProgress)

                // Flood > 2048 bytes of prefix junk followed by valid Mode 03 frame + '>'
                val oversized = (" ".repeat(2200) + "\r43 01 03 00\r>").toByteArray(Charsets.US_ASCII)
                h.callbacks?.onCharacteristicChanged(h, oversized)
                assertFalse("Prompt after >2048B chunk must still complete scan", mgr.state.value.dtcScanInProgress)
                assertEquals(listOf("P0300"), mgr.state.value.dtcEntries.map { it.code })
                assertTrue(mgr.state.value.lastDtcScanEpochMs > 0L)
                assertNull(errField.get(mgr.state.value))
            } finally {
                mgr.close()
            }
        }

        // 3) LV RESET during Mode 03 triggers Elm327SessionMachine brownout re-init & sets dtcScanError
        run {
            val rt = FakeObdRuntime()
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            try {
                rt.connectToReady(mgr, acquireKwp = true)
                rt.autoReply = false
                mgr.requestReadOnlyDtcScan()
                rt.pump(1)
                val h = rt.activeHandle!!
                h.callbacks?.onCharacteristicWrite(h, 0)
                h.callbacks?.onCharacteristicChanged(h, "LV RESET\r>".toByteArray(Charsets.US_ASCII))
                assertFalse(mgr.state.value.dtcScanInProgress)
                assertEquals(0L, mgr.state.value.lastDtcScanEpochMs)
                assertNotNull("LV RESET during Mode 03 must set dtcScanError", errField.get(mgr.state.value))
                // Next command after LV RESET MUST start brownout re-init (ATE0/ATZ), NOT raw Mode 01!
                rt.pump(1)
                val nextCmd = h.written.last().trim()
                assertTrue(
                    "LV RESET during Mode 03 must arm brownout re-init (got $nextCmd)",
                    nextCmd == "ATE0" || nextCmd == "ATZ"
                )
            } finally {
                mgr.close()
            }
        }

        // 4) SEARCHING.../BUS INIT extends Mode 03 timeout to 10_000ms (KWP_SEARCH_TIMEOUT_MS)
        run {
            val rt = FakeObdRuntime()
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            try {
                rt.connectToReady(mgr, acquireKwp = true)
                rt.autoReply = false
                mgr.requestReadOnlyDtcScan()
                rt.pump(1)
                val h = rt.activeHandle!!
                h.callbacks?.onCharacteristicWrite(h, 0)
                h.callbacks?.onCharacteristicChanged(h, "SEARCHING...\r".toByteArray(Charsets.US_ASCII))
                val lastDelay = rt.pendingWork.lastOrNull()?.first
                assertEquals(
                    "SEARCHING... during Mode 03 must extend timeout to KWP_SEARCH_TIMEOUT_MS (10_000ms)",
                    Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS,
                    lastDelay
                )
            } finally {
                mgr.close()
            }
        }

        // 5) ObdDtcAndFuelSheet empty message AND non-empty-list error banner helpers
        val sheetCls = Class.forName("tools.hulauncher.ui.sheets.ObdDtcAndFuelSheetKt")
        val resolveMsg = sheetCls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveDtcEmptyMessage") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 1
        }
        assertNotNull("ObdDtcAndFuelSheet must expose resolveDtcEmptyMessage helper", resolveMsg)
        resolveMsg!!.isAccessible = true
        val milOnZeroDtc = ObdLiveState(
            enabled = true, status = ObdConnectionStatus.CONNECTED,
            milOn = true, dtcEntries = emptyList(), lastDtcScanEpochMs = 1_700_000_000_000L
        )
        val milMsg = resolveMsg.invoke(null, milOnZeroDtc) as String
        assertFalse("Active MIL must NEVER render 'Все системы в норме': $milMsg", milMsg.contains("Все системы в норме"))

        val resolveErrBanner = sheetCls.declaredMethods.firstOrNull {
            it.name.startsWith("resolveDtcErrorBannerText") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 1
        }
        assertNotNull("ObdDtcAndFuelSheet must expose resolveDtcErrorBannerText for non-empty dtcEntries error banner", resolveErrBanner)
        resolveErrBanner!!.isAccessible = true
        // Reproduce non-empty prior dtcEntries + failed re-scan error -> banner MUST be non-null!
        val rtErr = FakeObdRuntime()
        val mgrErr = ObdBleManager(initialEnabled = true, runtime = rtErr)
        try {
            rtErr.connectToReady(mgrErr, acquireKwp = true)
            rtErr.autoReply = false
            mgrErr.requestReadOnlyDtcScan()
            rtErr.pump(1)
            val hErr = rtErr.activeHandle!!
            hErr.callbacks?.onCharacteristicWrite(hErr, 0)
            hErr.callbacks?.onCharacteristicChanged(hErr, "43 01 03 00\r>".toByteArray(Charsets.US_ASCII))
            assertEquals(listOf("P0300"), mgrErr.state.value.dtcEntries.map { it.code })
            assertNull(resolveErrBanner.invoke(null, mgrErr.state.value))
            // Second scan fails with NO DATA while prior P0300 remains in dtcEntries!
            mgrErr.requestReadOnlyDtcScan()
            rtErr.pump(1)
            hErr.callbacks?.onCharacteristicWrite(hErr, 0)
            hErr.callbacks?.onCharacteristicChanged(hErr, "NO DATA\r>".toByteArray(Charsets.US_ASCII))
            assertEquals(listOf("P0300"), mgrErr.state.value.dtcEntries.map { it.code })
            val bannerWithExisting = resolveErrBanner.invoke(null, mgrErr.state.value) as? String
            assertNotNull("Failed re-scan with non-empty dtcEntries must surface explicit error banner", bannerWithExisting)
            assertTrue("Error banner must mention NO DATA (got $bannerWithExisting)", bannerWithExisting!!.contains("NO DATA"))
        } finally {
            mgrErr.close()
        }
        // Synthetic non-empty entry sanity check
        val dummyEntry = DtcEntry("P0300", "Пропуски", "Проверить", DtcSeverity.CRITICAL, true)
        assertNull(resolveErrBanner.invoke(null, ObdLiveState(enabled = true, dtcEntries = listOf(dummyEntry))))

        // 6) Async GATT write error (status=133) & mid-scan disconnect after prior clean '43 00' MUST set dtcScanError & NEVER render 'Все системы в норме'
        for (abortKind in listOf("gatt_write_133", "disconnect_8")) {
            val rtAbort = FakeObdRuntime()
            val mgrAbort = ObdBleManager(initialEnabled = true, runtime = rtAbort)
            try {
                rtAbort.connectToReady(mgrAbort, acquireKwp = true)
                rtAbort.autoReply = false
                // First clean scan ('43 00') -> lastDtcScanEpochMs > 0, dtcEntries empty
                mgrAbort.requestReadOnlyDtcScan()
                rtAbort.pump(1)
                val hA = rtAbort.activeHandle!!
                hA.callbacks?.onCharacteristicWrite(hA, 0)
                hA.callbacks?.onCharacteristicChanged(hA, "43 00\r>".toByteArray(Charsets.US_ASCII))
                assertTrue(mgrAbort.state.value.lastDtcScanEpochMs > 0L)
                // Second scan aborted asynchronously before '>' arrives
                mgrAbort.requestReadOnlyDtcScan()
                rtAbort.pump(1)
                if (abortKind == "gatt_write_133") {
                    hA.callbacks?.onCharacteristicWrite(hA, 133)
                } else {
                    hA.callbacks?.onConnectionStateChange(hA, 8, 0)
                }
                val errVal = errField.get(mgrAbort.state.value) as? String
                assertNotNull("Mode 03 abort ($abortKind) must propagate explicit dtcScanError", errVal)
                val msg = resolveMsg.invoke(null, mgrAbort.state.value) as String
                assertFalse("Mode 03 abort ($abortKind) must NEVER render 'Все системы в норме': $msg", msg.contains("Все системы в норме"))
            } finally {
                mgrAbort.close()
            }
        }

        // 7) Active MIL + clean '43 00' followed by BLE disconnect MUST NEVER flip to 'Все системы в норме'
        val disconnectedAfterMil = ObdLiveState(
            enabled = true, status = ObdConnectionStatus.SEARCHING,
            milOn = null, dtcEntries = emptyList(), lastDtcScanEpochMs = 1_700_000_000_000L
        )
        val discMsg = resolveMsg.invoke(null, disconnectedAfterMil) as String
        assertFalse("Disconnected state must NEVER render 'Все системы в норме': $discMsg", discMsg.contains("Все системы в норме"))

        // 8) > 512 prefix bytes before LV RESET still triggers brownout re-init (ATE0/ATZ)
        run {
            val rtLong = FakeObdRuntime()
            val mgrLong = ObdBleManager(initialEnabled = true, runtime = rtLong)
            try {
                rtLong.connectToReady(mgrLong, acquireKwp = true)
                rtLong.autoReply = false
                mgrLong.requestReadOnlyDtcScan()
                rtLong.pump(1)
                val hL = rtLong.activeHandle!!
                hL.callbacks?.onCharacteristicWrite(hL, 0)
                val payload = (" ".repeat(650) + "\rLV RESET\r>").toByteArray(Charsets.US_ASCII)
                hL.callbacks?.onCharacteristicChanged(hL, payload)
                assertNotNull(">512B prefix LV RESET must set dtcScanError", errField.get(mgrLong.state.value))
                rtLong.pump(1)
                val nextCmd = hL.written.last().trim()
                assertTrue(">512B prefix LV RESET must arm brownout re-init (got $nextCmd)", nextCmd == "ATE0" || nextCmd == "ATZ")
            } finally {
                mgrLong.close()
            }
        }
    }

    @Test
    fun concurrency020_mode03TimeoutArmsUnackedFallbackWriteAbaGuard() {
        val rt = FakeObdRuntime()
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        try {
            rt.connectToReady(mgr, acquireKwp = true)
            rt.autoReply = false
            mgr.requestReadOnlyDtcScan()
            rt.pump(1) // writes 03\r; intentionally DO NOT deliver onCharacteristicWrite ACK yet!
            val h = rt.activeHandle!!
            assertEquals("03\r", h.written.last())

            // Fire Mode 03 timeout while writeInFlight is still true
            assertTrue(rt.pendingWork.isNotEmpty())
            rt.pendingWork.removeFirst().second.invoke()
            assertFalse(mgr.state.value.dtcScanInProgress)

            // Verify unackedFallbackWrite was armed before next command sends
            val unackedField = ObdBleManager::class.java.getDeclaredField("unackedFallbackWrite").apply { isAccessible = true }
            val writeInFlightField = ObdBleManager::class.java.getDeclaredField("writeInFlight").apply { isAccessible = true }
            assertTrue("Mode 03 timeout must arm unackedFallbackWrite ABA guard", unackedField.getBoolean(mgr))

            // Send next scheduled poll command -> writeInFlight becomes true
            rt.pump(1)
            assertTrue(writeInFlightField.getBoolean(mgr))

            // Late ACK from timed-out Mode 03 arrives -> MUST be absorbed without clearing writeInFlight for the live command!
            h.callbacks?.onCharacteristicWrite(h, 0)
            assertTrue(
                "Late Mode 03 onCharacteristicWrite ACK must be absorbed by unackedFallbackWrite without clearing live writeInFlight",
                writeInFlightField.getBoolean(mgr)
            )
            assertFalse(unackedField.getBoolean(mgr))
        } finally {
            mgr.close()
        }
    }

    @Test
    fun concurrency021_requestReadOnlyDtcScanIsIdempotentAndBoundToConnectionGen() {
        val rt = FakeObdRuntime()
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        try {
            rt.connectToReady(mgr, acquireKwp = true)
            // Intercept postIfStarted to simulate queued scan crossing a disconnect/reconnect generation boundary
            val queued = ArrayList<() -> Unit>()
            val delayedRt = object : ObdActorRuntime by rt {
                var deferPost = false
                override fun postIfStarted(block: () -> Unit) {
                    if (deferPost) queued.add(block) else rt.postIfStarted(block)
                }
            }
            val mgr2 = ObdBleManager(initialEnabled = true, runtime = delayedRt)
            try {
                rt.connectToReady(mgr2, acquireKwp = true)
                val h1 = rt.activeHandle!!
                delayedRt.deferPost = true
                // Rapid double-tap while first request is queued -> 2nd call MUST be idempotent no-op
                mgr2.requestReadOnlyDtcScan()
                mgr2.requestReadOnlyDtcScan()
                assertEquals("Repeated requestReadOnlyDtcScan while in-progress must be idempotent", 1, queued.size)

                // Disconnect & reconnect before the queued scan runs on worker
                delayedRt.deferPost = false
                h1.callbacks?.onConnectionStateChange(h1, 133, 0)
                rt.connectToReady(mgr2, acquireKwp = true)
                val h2 = rt.activeHandle!!
                val writtenBefore = h2.written.size

                // Deliver stale queued scan lambda from old connectionGen -> MUST NOT execute ghost Mode 03!
                queued.forEach { it.invoke() }
                rt.pump(4)
                assertFalse(
                    "Stale Mode 03 request from prior connection generation must NOT execute on new connection",
                    h2.written.drop(writtenBefore).any { it.startsWith("03") }
                )

                // Also verify a stale lambda from old gen arriving while a NEW-gen scan is active does NOT clear dtcScanInProgress!
                val stale2 = ArrayList<() -> Unit>()
                delayedRt.deferPost = true
                queued.clear()
                mgr2.requestReadOnlyDtcScan()
                stale2.addAll(queued)
                queued.clear()
                delayedRt.deferPost = false
                h2.callbacks?.onConnectionStateChange(h2, 133, 0)
                rt.connectToReady(mgr2, acquireKwp = true)
                rt.autoReply = false
                mgr2.requestReadOnlyDtcScan()
                assertTrue("New-gen scan must set dtcScanInProgress=true", mgr2.state.value.dtcScanInProgress)
                stale2.forEach { it.invoke() }
                assertTrue(
                    "Stale prior-gen scan lambda must NEVER clear dtcScanInProgress for an active newer-gen scan",
                    mgr2.state.value.dtcScanInProgress
                )
                val h3 = rt.activeHandle!!
                val writtenBefore3 = h3.written.size
                rt.pump(1)
                assertTrue(
                    "Active new-gen Mode 03 scan must still transmit 03\\r after stale lambda arrived",
                    h3.written.drop(writtenBefore3).any { it == "03\r" }
                )
            } finally {
                mgr2.close()
            }
        } finally {
            mgr.close()
        }
    }

    @Test
    fun bug118_gattWriteErrorDiagBtOffDuringIdleBackoffAndDuplicateStateConnectedSettle() {
        // 1) Characteristic write non-zero status propagates lastGattStatus & GATT_CONNECT_FAILED
        run {
            val rt = FakeObdRuntime()
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            try {
                rt.connectToReady(mgr, acquireKwp = true)
                rt.autoReply = false
                val h = rt.activeHandle!!
                h.callbacks?.onCharacteristicWrite(h, 133)
                assertEquals(133, mgr.state.value.lastGattStatus)
                assertEquals(ObdDiagReason.GATT_CONNECT_FAILED, mgr.state.value.diagReason)
            } finally {
                mgr.close()
            }
        }

        // 2) Bluetooth OFF during idle backoff (activeHandle == null, gattPhase == IDLE) sets BT_OFF
        run {
            val rt = FakeObdRuntime()
            rt.allowConnect = false
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            try {
                rt.pump(1) // fails connect -> idle backoff with NO_BONDED_ADAPTER
                assertEquals(ObdDiagReason.NO_BONDED_ADAPTER, mgr.state.value.diagReason)
                rt.btListener?.invoke(false)
                assertEquals(ObdConnectionStatus.UNAVAILABLE, mgr.state.value.status)
                assertEquals(
                    "BT-off during idle backoff must transition diagReason to BT_OFF",
                    ObdDiagReason.BT_OFF,
                    mgr.state.value.diagReason
                )
            } finally {
                mgr.close()
            }
        }

        // 3) Duplicate STATE_CONNECTED during 400ms settle window must NOT reset settle timer or double-discover
        run {
            val rt = FakeObdRuntime()
            rt.postConnectDiscoveryDelayMs = 400L
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            try {
                rt.pump(1)
                val h = rt.activeHandle!!
                h.callbacks?.onConnectionStateChange(h, 0, 2)
                assertEquals(1, rt.pendingWork.size)
                val firstTask = rt.pendingWork.first().second
                // Duplicate STATE_CONNECTED arrives during 400ms settle window
                h.callbacks?.onConnectionStateChange(h, 0, 2)
                assertEquals("Duplicate STATE_CONNECTED must not reset pending settle task", firstTask, rt.pendingWork.firstOrNull()?.second)
            } finally {
                mgr.close()
            }
        }
    }

    @Test
    fun bug119_securityExceptionDuringConnectClassifiesAsNoPermission() {
        val rt = FakeObdRuntime()
        rt.connectException = SecurityException("Missing BLUETOOTH_CONNECT")
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        try {
            rt.pump(1)
            assertEquals(
                "SecurityException during OBD BLE connect must map to ObdDiagReason.NO_PERMISSION",
                ObdDiagReason.NO_PERMISSION,
                mgr.state.value.diagReason
            )
        } finally {
            mgr.close()
        }

        // Direct AndroidObdActorRuntime probe throwing SecurityException must also report NO_PERMISSION
        val secCtx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? {
                throw SecurityException("Revoked BLUETOOTH_CONNECT")
            }
        }
        val androidRt = AndroidObdActorRuntime(secCtx)
        val noOpCb = object : ObdGattCallbacks {
            override fun onConnectionStateChange(handle: ObdGattHandle, status: Int, newState: Int) = Unit
            override fun onServicesDiscovered(handle: ObdGattHandle, status: Int) = Unit
            override fun onDescriptorWrite(handle: ObdGattHandle, status: Int) = Unit
            override fun onCharacteristicWrite(handle: ObdGattHandle, status: Int) = Unit
            override fun onCharacteristicChanged(handle: ObdGattHandle, bytes: ByteArray) = Unit
        }
        assertNull(androidRt.connectBondedObd(noOpCb))
        assertEquals(
            "AndroidObdActorRuntime SecurityException must map to ObdDiagReason.NO_PERMISSION",
            ObdDiagReason.NO_PERMISSION,
            androidRt.lastProbeDiagnostics().diagReason
        )
    }

    @Test
    fun concurrency038_androidObdActorRuntimeRetriesBtReceiverRegistrationAndPreventsPostCleanupPost() {
        val registerAttempts = AtomicInteger(0)
        val failFirstRegister = AtomicBoolean(true)
        fun onReg(): Intent? {
            registerAttempts.incrementAndGet()
            if (failFirstRegister.getAndSet(false)) throw IllegalStateException("Transient Binder error")
            return null
        }
        val fakeCtx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? = onReg()
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? = onReg()
            override fun registerReceiver(
                receiver: BroadcastReceiver?,
                filter: IntentFilter?,
                broadcastPermission: String?,
                scheduler: Handler?
            ): Intent? = onReg()
            override fun registerReceiver(
                receiver: BroadcastReceiver?,
                filter: IntentFilter?,
                broadcastPermission: String?,
                scheduler: Handler?,
                flags: Int
            ): Intent? = onReg()
            override fun unregisterReceiver(receiver: BroadcastReceiver?) = Unit
        }
        val runtime = AndroidObdActorRuntime(fakeCtx)
        try {
            // First postControl fails receiver registration; second postControl MUST retry registration!
            runtime.postControl { }
            assertEquals(1, registerAttempts.get())
            runtime.postControl { }
            assertEquals(
                "Failed BT receiver registration must be retried on subsequent postControl()",
                2,
                registerAttempts.get()
            )
        } finally {
            runtime.shutdown { }
        }
        // After shutdown(), postControl MUST NOT register or re-open worker
        runtime.postControl { }
        assertEquals("Shutdown must prevent post-cleanup BT receiver registration", 2, registerAttempts.get())
    }

    // =========================================================================
    // 4. SafetyCoPilotRuntime, SoftChimePlayer, ScreenBrightnessController:
    //    BUG-052, PERF-018, BUG-125, CONCURRENCY-027, PERF-019
    // =========================================================================

    @Test
    fun bug052_emergencyChimeEnabledMidEmergencyTriggersChimeImmediately() {
        val chimes = ArrayList<ChimePattern>()
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { 10_000L })
        val overheatObd = ObdLiveState(
            enabled = true, status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 107, batteryVolts = 14.0, rpm = 1_500
        )
        val prefsMuted = LauncherPrefs(
            safetyAlerts = SafetyAlertsConfig(emergencyChimeEnabled = false, overspeedChimeEnabled = false, fatigueIntervalMinutes = 0)
        )
        val prefsEnabled = prefsMuted.copy(
            safetyAlerts = prefsMuted.safetyAlerts.copy(emergencyChimeEnabled = true)
        )
        val t = TelemetryState(speedKmh = 60.0, hasFix = true)

        // Alert arises while emergencyChimeEnabled == false -> silent, must NOT latch rising edge!
        runtime.onSample(t, overheatObd, prefsMuted, nowMs = 10_000L)
        assertTrue(chimes.isEmpty())

        // User enables emergencyChimeEnabled while overheat is still active -> MUST chime immediately!
        runtime.onSample(t, overheatObd, prefsEnabled, nowMs = 11_000L)
        assertEquals(
            "Enabling emergencyChimeEnabled during an ongoing emergency must fire ChimePattern.EMERGENCY",
            listOf(ChimePattern.EMERGENCY),
            chimes
        )
    }

    @Test
    fun perf018_collectFatigueTicksClampsNonPositiveTickIntervalToPreventHotSpin() = runTest {
        val clockCalls = AtomicInteger(0)
        val spun = AtomicBoolean(false)
        val jobRef = AtomicReference<Job?>(null)
        val runtime = SafetyCoPilotRuntime(
            onPlayChime = {},
            clock = {
                val n = clockCalls.incrementAndGet()
                if (n > 25) {
                    spun.set(true)
                    jobRef.get()?.cancel()
                }
                1_000L + n
            }
        )
        val telemetry = MutableStateFlow(TelemetryState(speedKmh = 60.0, hasFix = true))
        val obd = MutableStateFlow(ObdLiveState())
        val prefs = MutableStateFlow(LauncherPrefs(safetyAlerts = SafetyAlertsConfig(fatigueIntervalMinutes = 60)))

        val job = runtime.startCollecting(this, telemetry, obd, prefs, tickIntervalMs = 0L)
        jobRef.set(job)
        try {
            runCurrent()
        } finally {
            job.cancel()
        }
        assertFalse("tickIntervalMs = 0L must clamp to >= 1ms and suspend instead of spinning at t=0", spun.get())
        assertTrue("Expected <= 3 initial evaluations before time advances, got ${clockCalls.get()}", clockCalls.get() <= 3)

        // With 1ms virtual time advancement, tick fires cleanly once
        clockCalls.set(0)
        val job2 = runtime.startCollecting(this, telemetry, obd, prefs, tickIntervalMs = 0L)
        jobRef.set(job2)
        try {
            runCurrent()
            val before = clockCalls.get()
            advanceTimeBy(1L)
            runCurrent()
            assertTrue("Clamped 1ms fatigue tick must fire after advancing 1ms", clockCalls.get() > before)
        } finally {
            job2.cancel()
        }
    }

    @Test
    fun bug125_softChimePlayerEmergencySecondBeepRechecksActiveCallAndAborts() {
        val inCall = AtomicBoolean(false)
        val startToneCount = AtomicInteger(0)
        val firstBeepStarted = CountDownLatch(1)
        val releasedLatch = CountDownLatch(1)
        val focusAbandoned = CountDownLatch(1)

        val env = object : ChimeAudioEnvironment {
            override fun isNotificationMuted(): Boolean = false
            override fun isDndActive(): Boolean = false
            override fun isInActiveCall(): Boolean = inCall.get()
            override fun requestTransientDuckFocus(usage: Int, contentType: Int): ChimeFocusToken =
                object : ChimeFocusToken {
                    override fun abandon() { focusAbandoned.countDown() }
                }
        }
        val player = SoftChimePlayer(
            specToneFactory = { _, _ ->
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean {
                        startToneCount.incrementAndGet()
                        firstBeepStarted.countDown()
                        return true
                    }
                    override fun release() { releasedLatch.countDown() }
                }
            },
            audioEnv = env,
            autoReleaseDelayMs = 400L,
            emergencySecondBeepDelayMs = 120L,
            monoClockMs = { System.nanoTime() / 1_000_000L }
        )
        try {
            player.playPattern(ChimePattern.EMERGENCY)
            assertTrue("First emergency beep must start", firstBeepStarted.await(2, TimeUnit.SECONDS))
            // Phone call begins BEFORE second beep delay elapses!
            inCall.set(true)
            assertTrue("ToneHandle must be released when second beep aborts for active call", releasedLatch.await(2, TimeUnit.SECONDS))
            assertTrue("Audio focus must be abandoned on call abort", focusAbandoned.await(2, TimeUnit.SECONDS))
            Thread.sleep(100L)
            assertEquals("Second emergency beep MUST NOT fire during active phone call", 1, startToneCount.get())
        } finally {
            player.release()
        }
    }

    @Test
    fun concurrency027_conflatedBrightnessDispatcherPreservesConcurrentAndReentrantTasksOnReject() {
        // Part A: Re-entrant submit() inside onRejected MUST NOT be permanently stranded
        run {
            val failNext = AtomicBoolean(true)
            val ran = CopyOnWriteArrayList<String>()
            val directExec = Executor { r ->
                if (failNext.getAndSet(false)) throw RejectedExecutionException("transient reject")
                r.run()
            }
            val dispatcher = ConflatedBrightnessDispatcher(directExec, onWarn = {})
            dispatcher.submit(
                task = { ran.add("first") },
                onRejected = {
                    dispatcher.submit(task = { ran.add("reentrant_fallback") })
                }
            )
            assertEquals(
                "Re-entrant submit() inside onRejected must execute and never strand",
                listOf("reentrant_fallback"),
                ran
            )
        }

        // Part B: Concurrent task B arriving while task A's executor.execute() rejects MUST NOT be clobbered
        run {
            val execEntered = CountDownLatch(1)
            val allowReject = CountDownLatch(1)
            val firstCall = AtomicBoolean(true)
            val ran = CopyOnWriteArrayList<String>()
            val bRanLatch = CountDownLatch(1)
            val pool = Executors.newSingleThreadExecutor()
            val flakyExec = Executor { r ->
                if (firstCall.getAndSet(false)) {
                    execEntered.countDown()
                    allowReject.await(2, TimeUnit.SECONDS)
                    throw RejectedExecutionException("transient reject on A")
                }
                pool.execute(r)
            }
            val dispatcher = ConflatedBrightnessDispatcher(flakyExec, onWarn = {})
            try {
                val tA = Thread { dispatcher.submit(task = { ran.add("A") }) }.apply { isDaemon = true }
                tA.start()
                assertTrue(execEntered.await(2, TimeUnit.SECONDS))
                // Submit task B concurrently while task A is inside failing executor.execute()
                dispatcher.submit(task = { ran.add("B"); bRanLatch.countDown() })
                allowReject.countDown()
                tA.join(2_000L)
                assertTrue("Concurrent task B must NOT be clobbered/lost by task A's rejection", bRanLatch.await(2, TimeUnit.SECONDS))
                assertTrue("Expected B to run, got $ran", "B" in ran)
            } finally {
                pool.shutdownNow()
            }
        }

        // Part C: Persistent rejection while task B arrives concurrently MUST invoke B's onRejected fallback!
        run {
            val execEntered = CountDownLatch(1)
            val allowReject = CountDownLatch(1)
            val firstCall = AtomicBoolean(true)
            val bRejectedCalled = AtomicBoolean(false)
            val alwaysRejectExec = Executor {
                if (firstCall.getAndSet(false)) {
                    execEntered.countDown()
                    allowReject.await(2, TimeUnit.SECONDS)
                }
                throw RejectedExecutionException("persistent reject")
            }
            val dispatcher = ConflatedBrightnessDispatcher(alwaysRejectExec, onWarn = {})
            val tA = Thread { dispatcher.submit(task = {}, onRejected = {}) }.apply { isDaemon = true }
            tA.start()
            assertTrue(execEntered.await(2, TimeUnit.SECONDS))
            dispatcher.submit(task = {}, onRejected = { bRejectedCalled.set(true) })
            allowReject.countDown()
            tA.join(2_000L)
            assertTrue(
                "Concurrent task B's onRejected callback MUST be preserved and invoked on persistent rejection",
                bRejectedCalled.get()
            )
        }

        // Part D: Error (e.g. OutOfMemoryError) from executor.execute MUST reset draining so future submits never strand!
        run {
            val throwOom = AtomicBoolean(true)
            val recovered = AtomicBoolean(false)
            val oomOnceExec = Executor { r ->
                if (throwOom.getAndSet(false)) throw OutOfMemoryError("simulated thread creation OOM")
                r.run()
            }
            val dispatcher = ConflatedBrightnessDispatcher(oomOnceExec, onWarn = {})
            var caughtError = false
            try {
                dispatcher.submit(task = {})
            } catch (_: OutOfMemoryError) {
                caughtError = true
            }
            assertTrue("OutOfMemoryError must propagate cleanly", caughtError)
            dispatcher.submit(task = { recovered.set(true) })
            assertTrue("Dispatcher must reset draining=false on Error so subsequent submits execute", recovered.get())
        }
    }

    @Test
    fun perf019_screenBrightnessApplyRunsCanWriteSystemSettingsOffCallingThread() {
        val applyInternal = ScreenBrightnessController::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("applyWithSeams") &&
                !it.name.contains("lambda") &&
                !it.isSynthetic &&
                it.parameterCount == 7 &&
                it.parameterTypes[0] == AutoBrightnessConfig::class.java
        }
        assertNotNull("ScreenBrightnessController must expose applyWithSeams for off-main permission check", applyInternal)
        applyInternal!!.isAccessible = true

        val callerThreadId = Thread.currentThread().id
        val checkThreadId = AtomicLong(-1L)
        val appliedWindow = AtomicReference<Float?>(null)
        val done = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "TestBrightnessWorker").apply { isDaemon = true } }
        val dispatcher = ConflatedBrightnessDispatcher(worker, onWarn = {})
        try {
            applyInternal.invoke(
                ScreenBrightnessController,
                AutoBrightnessConfig(enabled = true, dayPercent = 80, nightPercent = 25),
                true,
                dispatcher,
                {
                    checkThreadId.set(Thread.currentThread().id)
                    false // WRITE_SETTINGS denied -> must fall back to window brightness
                },
                { _: Int -> true },
                { block: () -> Unit -> block() },
                { value: Float -> appliedWindow.set(value); done.countDown() }
            )
            assertTrue("Worker brightness task must complete", done.await(2, TimeUnit.SECONDS))
            assertTrue(
                "canWriteSystemSettings must execute off the calling thread (caller=$callerThreadId check=${checkThreadId.get()})",
                checkThreadId.get() != -1L && checkThreadId.get() != callerThreadId
            )
            assertEquals(0.25f, appliedWindow.get()!!, 1e-4f)
        } finally {
            worker.shutdownNow()
        }
    }
}
