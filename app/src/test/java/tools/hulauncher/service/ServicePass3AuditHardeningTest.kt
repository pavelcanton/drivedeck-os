package tools.hulauncher.service

import android.graphics.Bitmap
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.ColdBootSyncGate
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.NavInstruction
import java.io.File
import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ServicePass3AuditHardeningTest {

    // -------------------------------------------------------------------------
    // Shared Test Harnesses
    // -------------------------------------------------------------------------

    private data class WorkTask(val runAtMs: Long, val seq: Long, val block: () -> Unit) : Comparable<WorkTask> {
        override fun compareTo(other: WorkTask): Int =
            compareValuesBy(this, other, { it.runAtMs }, { it.seq })
    }

    private class FakeObdRuntime(
        override val postConnectDiscoveryDelayMs: Long = 0L
    ) : ObdActorRuntime {
        var nowMs: Long = 0L
        private var seqGen: Long = 0L
        private val controlQueue = ArrayDeque<() -> Unit>()
        private val workQueue = PriorityQueue<WorkTask>()
        var started: Boolean = false
        var btListener: ((Boolean) -> Unit)? = null
        var connectCalls: Int = 0
        var connectFactory: ((ObdGattCallbacks) -> Pair<ObdGattHandle, String>?) = { null }
        val warnings = mutableListOf<String>()

        override fun setBluetoothStateListener(listener: ((Boolean) -> Unit)?) { btListener = listener }
        override fun postControl(block: () -> Unit) { started = true; controlQueue.addLast(block) }
        override fun postIfStarted(block: () -> Unit) { if (started) controlQueue.addLast(block) }
        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
            workQueue.add(WorkTask(nowMs + delayMs.coerceAtLeast(0L), ++seqGen, block))
        }
        override fun cancelPendingWork() { workQueue.clear() }
        override fun shutdown(onWorkerCleanup: () -> Unit) {
            started = false
            btListener = null
            controlQueue.clear()
            workQueue.clear()
            onWorkerCleanup()
        }
        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? {
            connectCalls++
            return connectFactory(callbacks)
        }
        override fun logWarn(message: String) { warnings += message }

        fun drainImmediate() {
            while (controlQueue.isNotEmpty()) controlQueue.removeFirst().invoke()
        }

        fun advanceBy(deltaMs: Long) {
            val target = nowMs + deltaMs
            drainImmediate()
            while (true) {
                val next = workQueue.peek() ?: break
                if (next.runAtMs > target) break
                workQueue.poll()
                nowMs = next.runAtMs
                next.block()
                drainImmediate()
            }
            nowMs = target
        }
    }

    private class FakeGattHandle(
        private val rt: FakeObdRuntime,
        private val cb: ObdGattCallbacks,
        private val autoAckWrite: Boolean = true
    ) : ObdGattHandle {
        var discoverCalls = 0
        var closeCalls = 0
        val written = mutableListOf<String>()

        override fun discoverServices(): Boolean { discoverCalls++; return true }
        override fun resolveUart(): Boolean = true
        override fun enableNotifications(): NotifyEnableResult = NotifyEnableResult.WRITE_STARTED
        override fun writeCommand(bytes: ByteArray): Boolean {
            written += bytes.toString(Charsets.US_ASCII)
            if (autoAckWrite) {
                rt.postIfStarted { cb.onCharacteristicWrite(this, ObdBleManager.GATT_SUCCESS) }
            }
            return true
        }
        override fun close() { closeCalls++ }

        fun emitConnect(state: Int = ObdBleManager.STATE_CONNECTED, status: Int = ObdBleManager.GATT_SUCCESS) {
            rt.postIfStarted { cb.onConnectionStateChange(this, status, state) }
        }
        fun emitDiscovered() { rt.postIfStarted { cb.onServicesDiscovered(this, ObdBleManager.GATT_SUCCESS) } }
        fun emitCccdOk() { rt.postIfStarted { cb.onDescriptorWrite(this, ObdBleManager.GATT_SUCCESS) } }
        fun emitRx(ascii: String) {
            rt.postIfStarted { cb.onCharacteristicChanged(this, ascii.toByteArray(Charsets.US_ASCII)) }
        }
    }

    private fun newStubBitmap(): Bitmap =
        Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    // =========================================================================
    // SVC-2: ColdBootSyncGate lifecycle ordering & recovery
    // =========================================================================

    @Test
    fun svc2_coldBootSyncGateHandlesNormalStoppedBeforeFrame1StoppedBeforeResumeAndResumeBeforePostFrame() {
        // 1. Normal cold boot: first onResume skipped, decorView.post runs once, second onResume runs
        val normal = ColdBootSyncGate()
        assertFalse("First onResume on cold boot must defer to postFrame", normal.onResume())
        assertTrue("First postFrame while started must run", normal.onPostFrame(isStarted = true))
        assertFalse("Duplicate postFrame must NOT re-run", normal.onPostFrame(isStarted = true))
        normal.onStop()
        assertTrue("Subsequent foreground onResume must run", normal.onResume())

        // 2. Stopped before Frame 1: onCreate -> onStart -> onResume(skipped) -> onStop -> postFrame(false) -> next onResume MUST run!
        val stoppedBeforeFrame1 = ColdBootSyncGate()
        assertFalse(stoppedBeforeFrame1.onResume())
        stoppedBeforeFrame1.onStop()
        assertFalse("postFrame while stopped must NOT run", stoppedBeforeFrame1.onPostFrame(isStarted = false))
        assertTrue("Next onResume after stopped-before-Frame-1 MUST recover", stoppedBeforeFrame1.onResume())
        assertFalse("Late postFrame after onResume recovery must NOT double-run", stoppedBeforeFrame1.onPostFrame(isStarted = true))

        // 3. Stopped before onResume ever fired: onCreate -> onStart -> onStop -> postFrame(false) -> onStart -> onResume MUST run!
        val stoppedBeforeResume = ColdBootSyncGate()
        stoppedBeforeResume.onStop()
        assertFalse(stoppedBeforeResume.onPostFrame(isStarted = false))
        assertTrue("onResume after onStop-before-onResume MUST run immediately", stoppedBeforeResume.onResume())

        // 4. Resume wins before postFrame (e.g. postFrame delayed past stop+resume): postFrame must NOT double-run
        val resumeBeforePostFrame = ColdBootSyncGate()
        resumeBeforePostFrame.onStop()
        assertTrue(resumeBeforePostFrame.onResume())
        assertFalse("postFrame after onResume already ran must NOT double-run", resumeBeforePostFrame.onPostFrame(isStarted = true))
    }

    // =========================================================================
    // SVC-4.1: ObdBleManager 400ms post-connect discovery settle delay
    // =========================================================================

    @Test
    fun svc4_postConnectDiscoverySettleDelayWaits400msAndCancelsOnDisconnect() {
        // 4a. Normal connect waits full 400ms before calling discoverServices()
        val rt = FakeObdRuntime(postConnectDiscoveryDelayMs = ObdBleManager.POST_CONNECT_DISCOVERY_DELAY_MS)
        lateinit var handle: FakeGattHandle
        rt.connectFactory = { cb -> FakeGattHandle(rt, cb).also { handle = it } to "Vgate BLE" }
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        rt.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        handle.emitConnect()
        rt.drainImmediate()
        assertEquals("discoverServices must NOT fire synchronously on STATE_CONNECTED", 0, handle.discoverCalls)

        rt.advanceBy(ObdBleManager.POST_CONNECT_DISCOVERY_DELAY_MS - 1L)
        assertEquals("discoverServices must wait full 400ms settle delay", 0, handle.discoverCalls)

        rt.advanceBy(1L)
        assertEquals("discoverServices must fire exactly at 400ms", 1, handle.discoverCalls)
        mgr.close()

        // 4b. Disconnect arriving during the 400ms settle window cancels discovery cleanly
        val rtDisc = FakeObdRuntime(postConnectDiscoveryDelayMs = ObdBleManager.POST_CONNECT_DISCOVERY_DELAY_MS)
        lateinit var hDisc: FakeGattHandle
        rtDisc.connectFactory = { cb -> FakeGattHandle(rtDisc, cb).also { hDisc = it } to "Vgate BLE" }
        val mgrDisc = ObdBleManager(initialEnabled = true, runtime = rtDisc)
        rtDisc.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        hDisc.emitConnect()
        rtDisc.drainImmediate()
        rtDisc.advanceBy(200L)
        hDisc.emitConnect(state = ObdBleManager.STATE_DISCONNECTED, status = 133)
        rtDisc.drainImmediate()
        rtDisc.advanceBy(500L)
        assertEquals("Cancelled settle timer must NEVER call discoverServices on closed GATT", 0, hDisc.discoverCalls)
        assertEquals(1, hDisc.closeCalls)
        mgrDisc.close()
    }

    // =========================================================================
    // SVC-4.2 & SVC-4.3: ObdBleManager ACC wake, BT STATE_OFF/ON & zero-ack heal
    // =========================================================================

    @Test
    fun svc4_accWakeAndBluetoothStateRecoverFrom30sBackoffWithoutDisturbingReadySession() {
        val rt = FakeObdRuntime()
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        // Drive into 30s long retry backoff (3 unavailable attempts: 4s, +5s, +15s)
        rt.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        assertEquals(1, rt.connectCalls)
        rt.advanceBy(ObdBleManager.RETRY_DELAY_SHORT_MS)
        assertEquals(2, rt.connectCalls)
        rt.advanceBy(ObdBleManager.RETRY_DELAY_MED_MS)
        assertEquals(3, rt.connectCalls)
        assertEquals(ObdConnectionStatus.UNAVAILABLE, mgr.state.value.status)

        // Now stuck in 30s backoff; adapter powers up on ACC wake -> onLauncherResumed recovers immediately!
        lateinit var handle: FakeGattHandle
        rt.connectFactory = { cb -> FakeGattHandle(rt, cb).also { handle = it } to "OBDII BLE" }
        mgr.onLauncherResumed()
        rt.drainImmediate()
        assertEquals("onLauncherResumed must break out of 30s backoff immediately", 4, rt.connectCalls)

        // Complete handshake to READY
        handle.emitConnect(); rt.drainImmediate()
        handle.emitDiscovered(); rt.drainImmediate()
        handle.emitCccdOk(); rt.drainImmediate()
        rt.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        for (cmd in Elm327Protocol.INIT_COMMANDS) {
            assertEquals("$cmd\r", handle.written.last())
            handle.emitRx("OK\r>")
            rt.drainImmediate()
            if (cmd != Elm327Protocol.INIT_COMMANDS.last()) {
                rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
            }
        }
        assertEquals(ObdConnectionStatus.CONNECTED, mgr.state.value.status)

        // Calling onLauncherResumed / onSystemWake / BT STATE_ON while READY must NOT disturb active GATT
        val closesBefore = handle.closeCalls
        mgr.onLauncherResumed()
        mgr.onSystemWake()
        rt.btListener?.invoke(true)
        rt.drainImmediate()
        assertEquals("Active READY session must remain undisturbed by wake nudges", closesBefore, handle.closeCalls)
        assertEquals(ObdConnectionStatus.CONNECTED, mgr.state.value.status)

        // Bluetooth STATE_OFF closes stale GATT cleanly & marks UNAVAILABLE; STATE_ON immediately reconnects
        rt.btListener?.invoke(false)
        rt.drainImmediate()
        assertEquals("Bluetooth STATE_OFF must close active GATT", closesBefore + 1, handle.closeCalls)
        assertEquals(ObdConnectionStatus.UNAVAILABLE, mgr.state.value.status)

        rt.btListener?.invoke(true)
        rt.drainImmediate()
        assertEquals("Bluetooth STATE_ON must break backoff and reconnect immediately", 5, rt.connectCalls)
        mgr.close()
    }

    @Test
    fun svc4_lostCharacteristicWriteAckOnZeroAckCloneHealsOnPromptWithoutPermanent1sStall() {
        val rt = FakeObdRuntime()
        lateinit var handle: FakeGattHandle
        // Peripheral NEVER fires onCharacteristicWrite (autoAckWrite = false), only notifies '>'
        rt.connectFactory = { cb -> FakeGattHandle(rt, cb, autoAckWrite = false).also { handle = it } to "Clone BLE" }
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        rt.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        handle.emitConnect(); rt.drainImmediate()
        handle.emitDiscovered(); rt.drainImmediate()
        handle.emitCccdOk(); rt.drainImmediate()
        rt.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        assertEquals(listOf("ATZ\r"), handle.written)

        // Write #1 (ATZ) ack lost -> '>' arrives -> single 1s fallback fires Write #2 (ATE0) with unackedFallbackWrite=true
        handle.emitRx("ELM327 v1.5\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        rt.advanceBy(ObdBleManager.WRITE_CALLBACK_FALLBACK_MS)
        assertEquals(listOf("ATZ\r", "ATE0\r"), handle.written)

        // Write #2 (ATE0) ack ALSO lost -> '>' arrives -> enters zeroAckMode & sends Cmd 3 (ATL0) with 0s stall!
        handle.emitRx("OK\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        assertEquals("Zero-ack Cmd 3 (ATL0) must send without 1s fallback stall", listOf("ATZ\r", "ATE0\r", "ATL0\r"), handle.written)

        // Cmd 4 (ATS0) and Cmd 5 (ATH0) ALSO send at INIT_STEP_DELAY_MS with ZERO alternating 1s stalls!
        handle.emitRx("OK\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        assertEquals("Zero-ack Cmd 4 (ATS0) must NOT stall", listOf("ATZ\r", "ATE0\r", "ATL0\r", "ATS0\r"), handle.written)

        handle.emitRx("OK\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        assertEquals("Zero-ack Cmd 5 (ATH0) must NOT stall", listOf("ATZ\r", "ATE0\r", "ATL0\r", "ATS0\r", "ATH0\r"), handle.written)
        mgr.close()
    }

    // =========================================================================
    // SVC-5: RadioController guards, ACC stale timers, unregister, concurrency
    // =========================================================================

    @Test
    fun svc5_radioPlayGuardProtectsActionIsPlayZeroAndDiscardsPostSleepAndPostUnregisterTimers() {
        var nowMs = 10_000L
        val commands = mutableListOf<RadioServiceCommand>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val ctrl = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { commands += it },
            scheduler = { delayMs, block -> scheduled += delayMs to block },
            clockMs = { nowMs }
        )

        // 1. Dying GalaRadio ACTION_IS_PLAY(0) within 400ms play guard MUST be ignored
        ctrl.setFrequencyTenths(1058)
        assertTrue(ctrl.state.value.isPlaying)
        nowMs += 200L
        ctrl.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 0)
        assertTrue("ACTION_IS_PLAY(0) within PLAY_GPS_GUARD_MS must be ignored", ctrl.state.value.isPlaying)

        // After guard expires (>= 400ms), ACTION_IS_PLAY(0) is honored
        nowMs += 200L
        ctrl.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 0)
        assertFalse("ACTION_IS_PLAY(0) after guard expires must update isPlaying=false", ctrl.state.value.isPlaying)

        // 2. ACC deep-sleep clock jump (> delayMs + 5000ms) discards stale scheduled timer
        nowMs += RadioController.TERMINATE_SETTLE_MS + 1_000L
        ctrl.setFrequencyTenths(1043)
        scheduled.clear()
        commands.clear()
        ctrl.onRadioAppOpened()
        assertTrue("onRadioAppOpened should schedule reassert timers", scheduled.isNotEmpty())
        val firstTimer = scheduled.first()
        // Simulate 2-hour ACC deep sleep jump before timer fires
        nowMs += firstTimer.first + RadioController.STALE_TIMER_SLACK_MS + 1L
        firstTimer.second.invoke()
        assertTrue("Stale post-sleep timer must NOT dispatch commands", commands.isEmpty())

        // 2b. Stale post-sleep discard of scheduleDeferredPlay rolls back isPlaying=false & pendingDeferredPlay=false
        ctrl.onExternalAudioTookFocus()
        scheduled.clear()
        commands.clear()
        nowMs += 50L // Still within 350ms settle window -> togglePlayMute defers!
        ctrl.togglePlayMute()
        assertTrue("Deferred play optimistically shows isPlaying=true", ctrl.state.value.isPlaying)
        assertEquals(1, scheduled.size)
        val deferredTimer = scheduled.single()
        nowMs += deferredTimer.first + RadioController.STALE_TIMER_SLACK_MS + 10L
        deferredTimer.second.invoke()
        assertFalse("Stale post-sleep deferred play MUST roll back isPlaying=false", ctrl.state.value.isPlaying)
        assertTrue("Stale post-sleep deferred play must NOT dispatch stale isplay=1", commands.isEmpty())
        // Subsequent tune after rollback cleanly prepends isplay=1 + setFreq (proving pendingDeferredPlay was cleared)
        ctrl.setFrequencyTenths(1018)
        assertEquals(2, commands.size)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, commands[0].action)
        assertEquals(101_800, commands[1].paramFreqKhz)

        // 3. Post-unregister refuses new timers & drops pending callbacks
        scheduled.clear()
        ctrl.unregister()
        ctrl.onRadioAppOpened()
        assertTrue("Post-unregister must refuse scheduling new timers", scheduled.isEmpty())

        // 4. Bare AM int (875..1080) with null fmOrAm & null freqStr rejected, while FM1 + 1043 accepted
        assertNull(RadioController.parseBroadcastFreqUpdate(null, null, 999, null))
        assertNull(RadioController.parseBroadcastFreqUpdate(null, null, null, 1023))
        assertEquals(1043, RadioController.parseBroadcastFreqUpdate("FM1", null, null, 1043))
        assertEquals(1043, RadioController.parseBroadcastFreqUpdate(null, null, 104_300, null))
    }

    @Test
    fun svc5_radioConcurrentRapidTunesSerializeUiSyncAndSaveFreqEpochOrder() {
        val t1InIpc = CountDownLatch(1)
        val releaseT1 = CountDownLatch(1)
        val savedMhz = mutableListOf<Double>()
        val t1InSave = CountDownLatch(1)
        val releaseSave1 = CountDownLatch(1)
        val saveCalls = AtomicInteger(0)

        val ctrl = RadioController(
            initialFreqTenths = 1023,
            onSaveLastFreqMhz = { mhz ->
                if (saveCalls.incrementAndGet() == 1) {
                    t1InSave.countDown()
                    releaseSave1.await(5, TimeUnit.SECONDS)
                }
                synchronized(savedMhz) { savedMhz += mhz }
            },
            clockMs = { 50_000L }
        )
        ctrl.dispatchCommandHook = { cmd ->
            if (cmd.paramFreqKhz == 104_300) {
                t1InIpc.countDown()
                releaseT1.await(5, TimeUnit.SECONDS)
            }
            true
        }

        val pool = Executors.newFixedThreadPool(1)
        try {
            val f1 = pool.submit { ctrl.setFrequencyTenths(1043) }
            assertTrue(t1InIpc.await(5, TimeUnit.SECONDS))
            val t2Started = CountDownLatch(1)
            val t2 = Thread {
                t2Started.countDown()
                ctrl.setFrequencyTenths(1058)
            }
            t2.start()
            assertTrue(t2Started.await(5, TimeUnit.SECONDS))
            val dispatchWaitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (t2.state != Thread.State.BLOCKED && System.nanoTime() < dispatchWaitDeadline) {
                Thread.yield()
            }
            assertEquals("Second tune must contend on dispatchLock", Thread.State.BLOCKED, t2.state)
            releaseT1.countDown()
            assertTrue(t1InSave.await(5, TimeUnit.SECONDS))
            // Wait deterministically for second tune to commit 1058 and advance saveFreqEpoch before releasing save #1
            runBlocking { withTimeout(5_000L) { ctrl.state.first { it.freqTenths == 1058 } } }
            val saveWaitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (t2.state != Thread.State.BLOCKED &&
                t2.state != Thread.State.WAITING &&
                t2.state != Thread.State.TIMED_WAITING &&
                t2.isAlive &&
                System.nanoTime() < saveWaitDeadline
            ) {
                Thread.yield()
            }
            releaseSave1.countDown()
            f1.get(5, TimeUnit.SECONDS)
            t2.join(5_000)
            assertFalse(t2.isAlive)

            assertEquals("Serialized rapid tunes must finish on newer freq 1058", 1058, ctrl.state.value.freqTenths)
            assertTrue(ctrl.state.value.isPlaying)
            assertEquals("Final persisted freq must be the newest 105.8 MHz", 105.8, savedMhz.last(), 1e-6)
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // SVC-6: MediaNotificationListener, NavMediaHub, AvrcpMediaParser hardening
    // =========================================================================

    @Test
    fun svc6_fallbackIsPlayingInferencePreventsPausedNotifFromMutingFmRadio() {
        // Play/Resume actions without Pause -> PAUSED (false), both English & Russian
        assertFalse(MediaNotificationListener.inferFallbackIsPlaying(listOf("Previous", "Play", "Next"), true))
        assertFalse(MediaNotificationListener.inferFallbackIsPlaying(listOf("Resume"), true))
        assertFalse(MediaNotificationListener.inferFallbackIsPlaying(listOf("Предыдущий", "Воспроизвести", "Следующий"), false))
        assertFalse(MediaNotificationListener.inferFallbackIsPlaying(listOf("Играть"), false))
        assertFalse(MediaNotificationListener.inferFallbackIsPlaying(listOf("Продолжить"), false))

        // Pause action, non-play word like "Playlist", or empty actions -> PLAYING (true)
        assertTrue(MediaNotificationListener.inferFallbackIsPlaying(listOf("Previous", "Pause", "Next"), true))
        assertTrue(MediaNotificationListener.inferFallbackIsPlaying(listOf("Пауза"), false))
        assertTrue(MediaNotificationListener.inferFallbackIsPlaying(listOf("Приостановить"), false))
        assertTrue("Word 'Playlist' must NOT false-match 'play'", MediaNotificationListener.inferFallbackIsPlaying(listOf("Playlist", "Like"), true))
        assertTrue(MediaNotificationListener.inferFallbackIsPlaying(emptyList(), false))

        // Paused fallback notification MUST NOT fire onBtStartedPlaying (mutes FM radio) or set isPlaying=true
        var btStarted = 0
        val hub = NavMediaHub(onBtStartedPlaying = { btStarted++ })
        val acceptedPaused = hub.onFallbackNotificationPostedAccepted(
            sourcePackage = "ru.yandex.music",
            title = "Paused Track",
            artist = "Artist",
            hasViableController = false,
            isPlaying = false
        )
        assertTrue(acceptedPaused)
        assertFalse("Paused fallback notif must keep isPlaying=false", hub.media.value.isPlaying)
        assertEquals("Paused fallback notif must NOT fire onBtStartedPlaying", 0, btStarted)

        // Transitioning to playing fallback fires onBtStartedPlaying exactly once
        val acceptedPlaying = hub.onFallbackNotificationPostedAccepted(
            sourcePackage = "ru.yandex.music",
            title = "Playing Track",
            artist = "Artist",
            hasViableController = false,
            isPlaying = true
        )
        assertTrue(acceptedPlaying)
        assertTrue(hub.media.value.isPlaying)
        assertEquals(1, btStarted)
    }

    @Test
    fun svc6_navMediaHubStopsBtStormsGuardsOptimisticPlayPauseRejectsSpoofedBtAndTrimsBitmaps() {
        // 1. Repeated BT play_status heartbeats while ALREADY BT-playing must NOT storm onBtStartedPlaying
        var btStarted = 0
        val hub = NavMediaHub(onBtStartedPlaying = { btStarted++ })
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "Song 1")
        assertEquals(1, btStarted)
        repeat(5) { idx ->
            hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "Song ${idx + 2}")
        }
        assertEquals("Repeated BT playing heartbeats must NOT re-fire onBtStartedPlaying", 1, btStarted)

        // 2. playPause() with NO working fallback transport (no broadcast, no media key, no context) must NOT flip isPlaying or fire onBtStartedPlaying
        val noTransportHub = NavMediaHub(
            onDispatchMediaKey = { false },
            onBtStartedPlaying = { btStarted++ }
        )
        noTransportHub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "BT Track")
        noTransportHub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse(noTransportHub.media.value.isPlaying)
        val startedBeforeTap = btStarted
        noTransportHub.playPause()
        assertFalse("Failed fallback transport must NOT optimistically flip isPlaying=true", noTransportHub.media.value.isPlaying)
        assertEquals("Failed fallback transport must NOT fire onBtStartedPlaying", startedBeforeTap, btStarted)

        // 3. updateMediaSessionInternalAccepted returns false when paused non-BT rejected over BT
        val rejected = hub.updateMediaSessionInternalAccepted(
            transport = null,
            hasSession = true,
            title = "Paused YM",
            artist = "YM",
            sourcePackage = "ru.yandex.music",
            isPlaying = false,
            artwork = null
        )
        assertFalse("Paused non-BT session rejected over BT must return accepted=false", rejected)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)

        // 4. Strict BT package allowlist accepts known OEM/AOSP & rejects spoofed packages
        for (okPkg in listOf(
            "com.autochips.bluetooth", "com.android.bluetooth", "COM.XYAUTO.BLUETOOTH",
            "com.xygala.bluetooth", "com.xyauto.btmusic", "com.xyauto.bt",
            "com.syu.bt", "com.qf.btmusic", "com.ts.bt", "com.tw.bt", "com.microntek.bluetooth"
        )) {
            assertTrue("Allowlist must accept $okPkg", NavMediaHub.isBluetoothPackage(okPkg))
        }
        for (evilPkg in listOf(
            "com.evil.bluetooth", "com.evil.bt", "com.attacker.btmusic", "org.fake.bluetooth.app", "ru.yandex.music"
        )) {
            assertFalse("Allowlist must reject spoofed $evilPkg", NavMediaHub.isBluetoothPackage(evilPkg))
        }

        // 5. trimBitmaps() clears cached artwork & navManeuverBitmap cleanly
        val art = newStubBitmap()
        val navBmp = newStubBitmap()
        hub.updateMediaSessionInternal(null, true, "Art Track", "Artist", "ru.yandex.music", isPlaying = true, artwork = art)
        hub.updateNav(NavInstruction("R", "100m", "Lenina"), navBmp, null)
        assertNotNull(hub.media.value.artwork)
        assertNotNull(hub.navManeuverBitmap.value)
        hub.trimBitmaps()
        assertNull("trimBitmaps must clear media artwork", hub.media.value.artwork)
        assertNull("trimBitmaps must clear nav maneuver bitmap", hub.navManeuverBitmap.value)
        assertEquals("trimBitmaps must preserve track title", "Art Track", hub.media.value.title)
    }

    @Test
    fun svc6_avrcpMediaParserBoundsHugeStringsAndParsesUppercaseHexAttributes10To15() {
        // 1. Huge 1MB hostile string finishes in O(1) bounded scan & output
        val huge = "A".repeat(1_000_000)
        val t0 = System.nanoTime()
        val sanitized = AvrcpMediaParser.sanitizeMediaText(huge, maxLen = 64)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertNotNull(sanitized)
        assertEquals(64, sanitized?.length)
        assertTrue("Bounded sanitizeMediaText on 1MB string should complete quickly (<500ms), took ${elapsedMs}ms", elapsedMs < 500L)

        // 2. Uppercase hex keys (%X) for attribute indices 10..15 (A..F)
        val attrs = mapOf<String, Any>(
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_A" to 1,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_A" to "Hex Title",
            "ATTRIBUTE_ID_F" to 2,
            "VALUE_F" to "Hex Artist"
        )
        val parsed = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = 16,
            attrIdProvider = { attrs[it] },
            valueProvider = { attrs[it] as? String }
        )
        assertNotNull(parsed)
        assertEquals("Hex Title", parsed?.title)
        assertEquals("Hex Artist", parsed?.artist)
    }

    // =========================================================================
    // SVC-7: TelemetryService GNSS forceRebind, cached fix age & Hub persist epoch
    // =========================================================================

    @Test
    fun svc7_forceRebindUnregistersAndReregistersGnssAndFreshNetworkBeatsStaleGps() {
        // 1. TelemetryServiceLifecycle forceRebind unregisters & re-registers GNSS callback
        val events = mutableListOf<String>()
        val lc = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = {},
            removeForegroundNotification = {},
            hasFinePermission = { true },
            hasCoarsePermission = { true },
            registerLocationProviders = { fine, force ->
                events += "loc($fine,$force)"
                ProviderSubscriptionResult(subscribedAny = true, subscribedGps = fine)
            },
            registerGnssCallback = { events += "regGnss"; true },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = { events += "unregAll" },
            unregisterGnssCallback = { events += "unregGnss" }
        )
        lc.onCreate()
        assertEquals(listOf("loc(true,false)", "regGnss"), events)
        assertTrue(lc.gnssRegistered)

        events.clear()
        lc.onProviderEnabled()
        assertEquals(listOf("loc(true,true)", "unregGnss", "regGnss"), events)
        assertTrue(lc.gnssRegistered)

        // 2. Cached fix candidate age comparison: fresh wall-clock NETWORK (5s old, elapsedNanos=0)
        //    MUST beat stale monotonic GPS (2h old, elapsedNanos > 0)!
        data class FakeFix(val name: String, val elapsedNanos: Long, val wallMs: Long)
        val nowMonoNanos = 10_000_000_000_000L // 10,000s uptime
        val nowEpochMs = 1_700_000_000_000L
        val staleGps = FakeFix("gps", elapsedNanos = nowMonoNanos - 7_200_000_000_000L, wallMs = nowEpochMs - 7_200_000L)
        val freshNet = FakeFix("network", elapsedNanos = 0L, wallMs = nowEpochMs - 5_000L)
        val futureFake = FakeFix("future", elapsedNanos = nowMonoNanos + 60_000_000_000L, wallMs = nowEpochMs + 60_000L)

        val picked = TelemetryService.pickFreshestCachedCandidate(
            candidates = listOf(staleGps, freshNet, futureFake),
            ageProvider = { TelemetryService.estimateCachedFixAgeMs(nowMonoNanos, nowEpochMs, it.elapsedNanos, it.wallMs) },
            fallbackOrder = { it.wallMs }
        )
        assertEquals("Fresh wall-clock NETWORK must beat stale monotonic GPS and future fix", "network", picked?.name)
    }

    @Test
    fun svc7_telemetryHubSerializedLocationPersistPreventsOutOfOrderOverwrite() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val persisted = mutableListOf<Pair<Double, Double>>()
        val calls = AtomicInteger(0)

        val hub = TelemetryHub(
            onPersistLocation = { lat, lon ->
                if (calls.incrementAndGet() == 1) {
                    firstEntered.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
                synchronized(persisted) { persisted += lat to lon }
            }
        )

        val pool = Executors.newFixedThreadPool(1)
        try {
            val f1 = pool.submit {
                hub.onLocationUpdate(55.35, 86.08, 10f, true, 0f, true, 5f, monotonicMs = 10_000L, epochMs = 10_000L)
            }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            // Second fix arrives >= 30s later while fix #1 is mid-persist -> serializes behind persistLock & writes newest last
            val t2 = Thread {
                hub.onLocationUpdate(55.45, 86.18, 10f, true, 0f, true, 5f, monotonicMs = 45_000L, epochMs = 45_000L)
            }
            t2.start()
            runBlocking { withTimeout(5_000L) { hub.state.first { it.lat == 55.45 } } }
            val persistWaitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (t2.state != Thread.State.BLOCKED && System.nanoTime() < persistWaitDeadline) {
                Thread.yield()
            }
            assertEquals("Second location persist must block on locationPersistLock", Thread.State.BLOCKED, t2.state)
            releaseFirst.countDown()
            f1.get(5, TimeUnit.SECONDS)
            t2.join(5_000)
            assertFalse(t2.isAlive)

            assertEquals("Last persisted coordinate must be the newest fix", 55.45 to 86.18, persisted.last())
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // SVC-9, SVC-10, SVC-11, SVC-1, SVC-3: Brightness, Chime, Manifest & Guards
    // =========================================================================

    @Test
    fun svc9_conflatedBrightnessDispatcherCoalescesRapidSliderDragsOffMainThread() {
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "TestBrightnessWorker") }
        val dispatcher = ConflatedBrightnessDispatcher(worker)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val finalDone = CountDownLatch(1)
        val appliedValues = mutableListOf<Int>()
        val callerThread = Thread.currentThread().name
        val workerThreadSeen = AtomicReference<String?>(null)

        try {
            dispatcher.submit {
                workerThreadSeen.set(Thread.currentThread().name)
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                synchronized(appliedValues) { appliedValues += 10 }
            }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

            // Rapid slider burst (20..99) while worker is busy -> must coalesce to latest target (100)
            for (v in 20..99) {
                dispatcher.submit { synchronized(appliedValues) { appliedValues += v } }
            }
            dispatcher.submit {
                synchronized(appliedValues) { appliedValues += 100 }
                finalDone.countDown()
            }
            releaseFirst.countDown()
            assertTrue("Latest coalesced target must execute", finalDone.await(5, TimeUnit.SECONDS))

            assertTrue("Dispatcher must run off caller thread", workerThreadSeen.get() != callerThread)
            assertEquals("Intermediate drags must coalesce strictly to [10, 100]", listOf(10, 100), appliedValues)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun svc10_softChimePlayerImmediatelyReleasesBrokenToneHandleAndUses400msAutoRelease() {
        assertEquals(400L, SoftChimePlayer.AUTO_RELEASE_DELAY_MS)

        // 1. startTone returning false immediately releases handle (not held for autoReleaseDelayMs!)
        val releasedFalse = CountDownLatch(1)
        val createdCount = AtomicInteger(0)
        val pFalse = SoftChimePlayer(
            toneFactory = {
                createdCount.incrementAndGet()
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean = false
                    override fun release() { releasedFalse.countDown() }
                }
            },
            autoReleaseDelayMs = 60_000L
        )
        try {
            pFalse.playWarmupChime()
            assertTrue("startTone()==false must release broken ToneGenerator immediately", releasedFalse.await(2, TimeUnit.SECONDS))
            assertEquals(1, createdCount.get())
        } finally {
            pFalse.release()
        }

        // 2. startTone throwing RuntimeException immediately releases handle
        val releasedThrow = CountDownLatch(1)
        val pThrow = SoftChimePlayer(
            toneFactory = {
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean = throw RuntimeException("dead AudioTrack")
                    override fun release() { releasedThrow.countDown() }
                }
            },
            autoReleaseDelayMs = 60_000L
        )
        try {
            pThrow.playWarmupChime()
            assertTrue("startTone() throw must release broken ToneGenerator immediately", releasedThrow.await(2, TimeUnit.SECONDS))
        } finally {
            pThrow.release()
        }
    }

    @Test
    fun svc1AndSvc11_manifestDeclaresBluetoothConnectAndLacettiAppGuardsLateinitCallbacks() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).firstOrNull { it.exists() }
        assertNotNull("AndroidManifest.xml must exist in project", manifestFile)
        val manifestText = manifestFile?.readText().orEmpty()
        assertTrue(
            "Manifest must declare BLUETOOTH_CONNECT for API 31+ OBD BLE",
            manifestText.contains("android.permission.BLUETOOTH_CONNECT")
        )

        val appFile = listOf(
            File("src/main/java/tools/hulauncher/LacettiApp.kt"),
            File("app/src/main/java/tools/hulauncher/LacettiApp.kt")
        ).firstOrNull { it.exists() }
        assertNotNull("LacettiApp.kt must exist in project", appFile)
        val appText = appFile?.readText().orEmpty()
        assertTrue(
            "SVC-1: navMediaHub callback must guard ::radioController.isInitialized",
            appText.contains("::radioController.isInitialized")
        )
        assertTrue(
            "SVC-1: radioController callback must guard ::navMediaHub.isInitialized",
            appText.contains("::navMediaHub.isInitialized")
        )
    }

    @Test
    fun task7_mediaBtTakeoverInvalidatesPublishDedupeSoSameTrackPlayReclaimsCard() {
        val hub = NavMediaHub()
        val gate = MediaPublishDedupeGate<String>()
        val controllerA = "yandex.music.controller"
        val playing = 3 // PlaybackState.STATE_PLAYING
        val paused = 2 // PlaybackState.STATE_PAUSED

        // 1. Yandex Music plays -> accepted & stored in dedupe gate
        val gen0 = hub.currentTakeoverGeneration()
        val acc1 = hub.updateMediaSessionInternalAccepted(
            transport = null, hasSession = true, title = "Кино", artist = "Группа крови",
            sourcePackage = "ru.yandex.music", isPlaying = true, artwork = null
        )
        assertTrue(acc1)
        gate.onPublishResult(controllerA, playing, gen0, acc1)
        assertTrue(gate.shouldSkip(controllerA, playing, hub.currentTakeoverGeneration()))

        // 2. BT Audio takes over via ROM broadcast -> bumps takeover generation
        hub.onLegacyMediaBroadcast(action = NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)
        assertFalse("BT takeover must invalidate dedupe even before pause arrives", gate.shouldSkip(controllerA, playing, hub.currentTakeoverGeneration()))

        // 3. Yandex Music pauses -> NavMediaHub rejects (APPLY_REJECTED) -> gate clears!
        val genAfterBt = hub.currentTakeoverGeneration()
        val accPause = hub.updateMediaSessionInternalAccepted(
            transport = null, hasSession = true, title = "Кино", artist = "Группа крови",
            sourcePackage = "ru.yandex.music", isPlaying = false, artwork = null
        )
        assertFalse(accPause)
        gate.onPublishResult(controllerA, paused, genAfterBt, accPause)
        assertNull(gate.lastController)

        // 4. User presses Play on SAME track -> NOT skipped -> reclaims Media card cleanly!
        assertFalse(gate.shouldSkip(controllerA, playing, hub.currentTakeoverGeneration()))
        val genResume = hub.currentTakeoverGeneration()
        val accResume = hub.updateMediaSessionInternalAccepted(
            transport = null, hasSession = true, title = "Кино", artist = "Группа крови",
            sourcePackage = "ru.yandex.music", isPlaying = true, artwork = null
        )
        assertTrue(accResume)
        gate.onPublishResult(controllerA, playing, genResume, accResume)
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Кино", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)
    }

    @Test
    fun task7_api26To27IconGuardFailsClosedWithoutCallingLoadDrawableAndPkgCacheEvicts() {
        // API 26-27: NEVER invokes pieIconProvider (Icon.loadDrawable); falls back strictly to legacy Bitmap extra
        for (sdk in listOf(26, 27)) {
            assertFalse(MediaNotificationListener.canSafelyLoadIcon(sdk))
            var pieCalled = false
            val res = MediaNotificationListener.resolveNavBitmapForSdk(
                sdkInt = sdk,
                legacyBitmapProvider = { "legacy_bmp" },
                pieIconProvider = { pieCalled = true; "pie_icon" }
            )
            assertFalse("SDK $sdk must NEVER invoke Icon.loadDrawable()", pieCalled)
            assertEquals("legacy_bmp", res)
            assertNull(
                MediaNotificationListener.resolveNavBitmapForSdk<String>(
                    sdkInt = sdk,
                    legacyBitmapProvider = { null },
                    pieIconProvider = { pieCalled = true; "pie_icon" }
                )
            )
            assertFalse("SDK $sdk with null legacy bitmap must fail closed", pieCalled)
        }

        // API 28+ (Pie and newer): uses pieIconProvider (safe Icon.getType() inspection)
        assertTrue(MediaNotificationListener.canSafelyLoadIcon(28))
        var pieCalled28 = false
        val pieRes = MediaNotificationListener.resolveNavBitmapForSdk(
            sdkInt = 28,
            legacyBitmapProvider = { "legacy_bmp" },
            pieIconProvider = { pieCalled28 = true; "pie_icon" }
        )
        assertTrue(pieCalled28)
        assertEquals("pie_icon", pieRes)

        // PackageContextCache: hits on matching updateTime, recreates on package update, evicts on failure & LRU cap
        val cache = PackageContextCache<String>(maxEntries = 2)
        var creates = 0
        assertEquals("ctx1", cache.getOrCreate("pkg.a", 100L) { creates++; "ctx1" })
        assertEquals("ctx1", cache.getOrCreate("pkg.a", 100L) { creates++; "ctx_dup" })
        assertEquals(1, creates)
        assertEquals("ctx2", cache.getOrCreate("pkg.a", 200L) { creates++; "ctx2" })
        assertEquals(2, creates)
        cache.evict("pkg.a")
        assertEquals("ctx3", cache.getOrCreate("pkg.a", 200L) { creates++; "ctx3" })
        assertEquals(3, creates)
        cache.getOrCreate("pkg.b", 1L) { "b" }
        cache.getOrCreate("pkg.c", 1L) { "c" }
        assertEquals("Cache must stay bounded to maxEntries=2", 2, cache.size())
    }
}
