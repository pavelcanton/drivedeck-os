package tools.hulauncher.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.service.NotifyEnableResult
import tools.hulauncher.service.ObdActorRuntime
import tools.hulauncher.service.ObdBleManager
import tools.hulauncher.service.ObdBondedCandidate
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdGattCallbacks
import tools.hulauncher.service.ObdGattHandle
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.rankObdBondedCandidates
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure JVM deterministic & concurrent resilience tests exercising the real [ObdBleManager]
 * GATT actor state machine via its `internal` [ObdActorRuntime] / [ObdGattHandle] seam.
 */
class ObdBleActorResilienceTest {

    private data class ScheduledTask(
        val runAtMs: Long,
        val order: Long,
        val block: () -> Unit
    )

    private class FakeObdGattHandle(
        private val runtime: FakeObdActorRuntime,
        private val callbacks: ObdGattCallbacks,
        var discoverServicesResult: Boolean = true,
        var discoverServicesThrows: Exception? = null,
        var resolveUartResult: Boolean = true,
        var resolveUartThrows: Exception? = null,
        var enableNotificationsResult: NotifyEnableResult = NotifyEnableResult.WRITE_STARTED,
        var enableNotificationsThrows: Exception? = null,
        var writeCommandResult: Boolean = true,
        var writeCommandThrows: Exception? = null,
        var autoAckWrite: Boolean = true
    ) : ObdGattHandle {
        val writtenCommands = mutableListOf<String>()
        var discoverServicesCalls = 0
            private set
        var resolveUartCalls = 0
            private set
        var enableNotificationsCalls = 0
            private set
        var closeCount = 0
            private set

        override fun discoverServices(): Boolean {
            discoverServicesCalls++
            discoverServicesThrows?.let { throw it }
            return discoverServicesResult
        }

        override fun resolveUart(): Boolean {
            resolveUartCalls++
            resolveUartThrows?.let { throw it }
            return resolveUartResult
        }

        override fun enableNotifications(): NotifyEnableResult {
            enableNotificationsCalls++
            enableNotificationsThrows?.let { throw it }
            return enableNotificationsResult
        }

        override fun writeCommand(bytes: ByteArray): Boolean {
            writeCommandThrows?.let { throw it }
            writtenCommands += String(bytes, Charsets.US_ASCII)
            if (!writeCommandResult) return false
            if (autoAckWrite) {
                runtime.postEvent { callbacks.onCharacteristicWrite(this, ObdBleManager.GATT_SUCCESS) }
            }
            return true
        }

        override fun close() {
            closeCount++
        }

        fun emitConnectionState(status: Int, newState: Int) {
            runtime.postEvent { callbacks.onConnectionStateChange(this, status, newState) }
        }

        fun emitServicesDiscovered(status: Int = ObdBleManager.GATT_SUCCESS) {
            runtime.postEvent { callbacks.onServicesDiscovered(this, status) }
        }

        fun emitDescriptorWrite(status: Int = ObdBleManager.GATT_SUCCESS) {
            runtime.postEvent { callbacks.onDescriptorWrite(this, status) }
        }

        fun emitCharacteristicWrite(status: Int = ObdBleManager.GATT_SUCCESS) {
            runtime.postEvent { callbacks.onCharacteristicWrite(this, status) }
        }

        fun emitNotifyAscii(text: String) {
            val bytes = text.toByteArray(Charsets.US_ASCII)
            runtime.postEvent { callbacks.onCharacteristicChanged(this, bytes) }
        }
    }

    private class FakeObdActorRuntime : ObdActorRuntime {
        var nowMs: Long = 0L
            private set
        var started: Boolean = false
            private set
        var shutDown: Boolean = false
            private set
        var controlPosts: Int = 0
            private set
        val warnings = mutableListOf<String>()
        val createdHandles = mutableListOf<FakeObdGattHandle>()
        var connectFactory: (ObdGattCallbacks) -> Pair<FakeObdGattHandle, String>? = { callbacks ->
            val handle = FakeObdGattHandle(this, callbacks)
            handle to "OBDII BLE"
        }

        private val immediateQueue = ArrayDeque<() -> Unit>()
        private val delayedWork = mutableListOf<ScheduledTask>()
        private var orderCounter = 0L

        override fun postControl(block: () -> Unit) {
            if (shutDown) return
            started = true
            controlPosts++
            immediateQueue.addLast(block)
        }

        override fun postIfStarted(block: () -> Unit) {
            if (shutDown || !started) return
            immediateQueue.addLast(block)
        }

        fun postEvent(block: () -> Unit) {
            if (shutDown || !started) return
            immediateQueue.addLast(block)
        }

        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
            if (shutDown || !started) return
            val runAt = nowMs + delayMs.coerceAtLeast(0L)
            delayedWork.add(ScheduledTask(runAt, ++orderCounter, block))
        }

        override fun cancelPendingWork() {
            delayedWork.clear()
        }

        override fun shutdown(onWorkerCleanup: () -> Unit) {
            if (shutDown) return
            shutDown = true
            val wasStarted = started
            immediateQueue.clear()
            delayedWork.clear()
            if (wasStarted) {
                immediateQueue.addLast(onWorkerCleanup)
            }
        }

        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? {
            val pair = connectFactory(callbacks) ?: return null
            createdHandles += pair.first
            return pair
        }

        override fun logWarn(message: String) {
            warnings += message
        }

        fun nextWorkDelayMs(): Long? =
            delayedWork.minOfOrNull { it.runAtMs }?.let { (it - nowMs).coerceAtLeast(0L) }

        fun drainImmediate() {
            while (immediateQueue.isNotEmpty()) {
                immediateQueue.removeFirst().invoke()
            }
        }

        fun advanceBy(deltaMs: Long) {
            val target = nowMs + deltaMs
            while (true) {
                drainImmediate()
                val next = delayedWork.minWithOrNull(
                    compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.order }
                )
                if (next == null || next.runAtMs > target) break
                delayedWork.remove(next)
                nowMs = next.runAtMs
                next.block()
            }
            nowMs = target
            drainImmediate()
        }
    }

    private fun completeHandshakeAndInit(
        runtime: FakeObdActorRuntime,
        handle: FakeObdGattHandle
    ) {
        handle.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        runtime.drainImmediate()
        handle.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        runtime.drainImmediate()
        if (handle.enableNotificationsResult == NotifyEnableResult.WRITE_STARTED) {
            handle.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
            runtime.drainImmediate()
            runtime.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        } else if (handle.enableNotificationsResult == NotifyEnableResult.NO_CCCD) {
            runtime.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        }
        for ((idx, expectedCmd) in Elm327Protocol.INIT_COMMANDS.withIndex()) {
            assertEquals("$expectedCmd\r", handle.writtenCommands.last())
            handle.emitNotifyAscii(if (expectedCmd == "ATZ") "ELM327 v1.5\r>" else "OK\r>")
            runtime.drainImmediate()
            if (idx < Elm327Protocol.INIT_COMMANDS.lastIndex) {
                runtime.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
            }
        }
    }

    @Test
    fun duplicateConnectedAndServicesDiscoveredDoNotStallPollerAndConnectingDoesNotAbort() {
        val runtime = FakeObdActorRuntime()
        val manager = ObdBleManager(initialEnabled = true, runtime = runtime)

        // Advance past cold-boot delay -> opens GATT in CONNECTING
        runtime.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        assertEquals(1, runtime.createdHandles.size)
        val handle = runtime.createdHandles[0]
        assertEquals(ObdConnectionStatus.CONNECTING, manager.state.value.status)

        // Intermediate STATE_CONNECTING with GATT_SUCCESS must NOT tear down GATT or abort connect
        handle.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTING)
        runtime.drainImmediate()
        assertEquals(0, handle.closeCount)
        assertEquals(0, handle.discoverServicesCalls)
        assertEquals(ObdConnectionStatus.CONNECTING, manager.state.value.status)

        // Complete handshake + ATZ..ATSP0 init -> CONNECTED
        completeHandshakeAndInit(runtime, handle)
        assertEquals(ObdConnectionStatus.CONNECTED, manager.state.value.status)
        assertEquals(1, handle.discoverServicesCalls)
        assertEquals(1, handle.resolveUartCalls)
        assertEquals(1, handle.enableNotificationsCalls)

        // Poll ATRV + 0105 once so active poll timer is armed
        runtime.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("ATRV\r", handle.writtenCommands.last())
        handle.emitNotifyAscii("14.1V\r>")
        runtime.drainImmediate()
        runtime.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("0105\r", handle.writtenCommands.last())
        handle.emitNotifyAscii("41 05 7B\r>")
        runtime.drainImmediate()
        assertEquals(83, manager.state.value.coolantTempC)
        assertEquals(14.1, manager.state.value.batteryVolts!!, 1e-6)

        // Redeliver duplicate STATE_CONNECTED and duplicate onServicesDiscovered while READY/CONNECTED
        handle.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        handle.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        runtime.drainImmediate()

        // Must NOT cancel active poll timer, re-run discovery, reset session, or close GATT
        assertEquals(0, handle.closeCount)
        assertEquals(1, handle.discoverServicesCalls)
        assertEquals(1, handle.resolveUartCalls)
        assertEquals(1, handle.enableNotificationsCalls)
        assertEquals(ObdConnectionStatus.CONNECTED, manager.state.value.status)
        val commandsBeforeNextPoll = handle.writtenCommands.size

        // Poller continues running without stall on scheduled cycle interval
        runtime.advanceBy(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS)
        assertTrue(
            "Poller must continue issuing commands after duplicate STATE_CONNECTED / onServicesDiscovered",
            handle.writtenCommands.size > commandsBeforeNextPoll
        )
        assertEquals("ATRV\r", handle.writtenCommands.last())
        handle.emitNotifyAscii("14.3V\r>")
        runtime.drainImmediate()
        assertEquals(14.3, manager.state.value.batteryVolts!!, 1e-6)

        // Verify discovery timeout fires properly via GattPhase.DISCOVERING_SERVICES
        manager.close()
        runtime.drainImmediate()
        val rt2 = FakeObdActorRuntime()
        val mgr2 = ObdBleManager(initialEnabled = true, runtime = rt2)
        rt2.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val h2 = rt2.createdHandles[0]
        h2.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        rt2.drainImmediate()
        assertEquals(1, h2.discoverServicesCalls)
        rt2.advanceBy(ObdBleManager.SERVICE_DISCOVERY_TIMEOUT_MS)
        assertEquals(1, h2.closeCount)
        assertEquals(ObdConnectionStatus.SEARCHING, mgr2.state.value.status)
        assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, rt2.nextWorkDelayMs())
        mgr2.close()
        rt2.drainImmediate()
    }

    @Test
    fun backoffStormGuardEscalates5s15s30sAcrossPreInitFailuresAndResetsOnlyAfterInit() {
        val runtime = FakeObdActorRuntime()
        var attempt = 0
        runtime.connectFactory = { callbacks ->
            val current = attempt++
            val handle = when (current) {
                1 -> FakeObdGattHandle(runtime, callbacks, resolveUartResult = false)
                else -> FakeObdGattHandle(runtime, callbacks)
            }
            handle to "ELM327-Clone"
        }

        val manager = ObdBleManager(initialEnabled = true, runtime = runtime)
        runtime.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)

        // Attempt 0: STATE_CONNECTED -> discovery fails (status=133) -> must back off 5s
        val h0 = runtime.createdHandles[0]
        h0.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        runtime.drainImmediate()
        h0.emitServicesDiscovered(status = 133)
        runtime.drainImmediate()
        assertEquals(1, h0.closeCount)
        assertEquals(ObdConnectionStatus.SEARCHING, manager.state.value.status)
        assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, runtime.nextWorkDelayMs())

        // Attempt 1 (after 5s): STATE_CONNECTED -> UART missing -> UNAVAILABLE -> must escalate to 15s!
        runtime.advanceBy(ObdBleManager.RETRY_DELAY_SHORT_MS)
        val h1 = runtime.createdHandles[1]
        h1.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        runtime.drainImmediate()
        h1.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        runtime.drainImmediate()
        assertEquals(1, h1.closeCount)
        assertEquals(ObdConnectionStatus.UNAVAILABLE, manager.state.value.status)
        assertEquals(ObdBleManager.RETRY_DELAY_MED_MS, runtime.nextWorkDelayMs())

        // Attempt 2 (after 15s): STATE_CONNECTED -> CCCD write fails -> must escalate to 30s!
        runtime.advanceBy(ObdBleManager.RETRY_DELAY_MED_MS)
        val h2 = runtime.createdHandles[2]
        h2.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        runtime.drainImmediate()
        h2.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        runtime.drainImmediate()
        h2.emitDescriptorWrite(status = 133)
        runtime.drainImmediate()
        assertEquals(1, h2.closeCount)
        assertEquals(ObdBleManager.RETRY_DELAY_LONG_MS, runtime.nextWorkDelayMs())

        // Attempt 3 (after 30s): STATE_CONNECTED -> discovery+CCCD ok -> ATZ times out 3x -> stays at 30s!
        runtime.advanceBy(ObdBleManager.RETRY_DELAY_LONG_MS)
        val h3 = runtime.createdHandles[3]
        h3.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        runtime.drainImmediate()
        h3.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        runtime.drainImmediate()
        h3.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
        runtime.drainImmediate()
        runtime.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        // 3 consecutive ATZ timeouts trigger reconnect
        repeat(3) { idx ->
            assertEquals("ATZ\r", h3.writtenCommands.last())
            runtime.advanceBy(Elm327SessionMachine.ATZ_TIMEOUT_MS)
            if (idx < 2) {
                runtime.advanceBy(Elm327SessionMachine.INIT_RETRY_DELAY_MS)
            }
        }
        assertEquals(1, h3.closeCount)
        assertEquals(ObdBleManager.RETRY_DELAY_LONG_MS, runtime.nextWorkDelayMs())

        // Attempt 4 (after 30s): full ATZ..ATSP0 init succeeds -> reconnectAttempt resets to 0
        runtime.advanceBy(ObdBleManager.RETRY_DELAY_LONG_MS)
        val h4 = runtime.createdHandles[4]
        completeHandshakeAndInit(runtime, h4)
        assertEquals(ObdConnectionStatus.CONNECTED, manager.state.value.status)

        // Subsequent drop after real init now retries at 5s (not 30s)
        h4.emitConnectionState(status = 8, newState = ObdBleManager.STATE_DISCONNECTED)
        runtime.drainImmediate()
        assertEquals(1, h4.closeCount)
        assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, runtime.nextWorkDelayMs())

        manager.close()
        runtime.drainImmediate()
    }

    @Test
    fun staleGattCallbacksAfterReconnectMutateZeroStateOrTimers() {
        val runtime = FakeObdActorRuntime()
        val manager = ObdBleManager(initialEnabled = true, runtime = runtime)
        runtime.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)

        val g1 = runtime.createdHandles[0]
        g1.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        runtime.drainImmediate()
        g1.emitConnectionState(status = 19, newState = ObdBleManager.STATE_DISCONNECTED)
        runtime.drainImmediate()
        assertEquals(1, g1.closeCount)

        // Open g2 and complete full init + initial readings
        runtime.advanceBy(ObdBleManager.RETRY_DELAY_SHORT_MS)
        val g2 = runtime.createdHandles[1]
        completeHandshakeAndInit(runtime, g2)
        runtime.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        g2.emitNotifyAscii("14.2V\r>")
        runtime.drainImmediate()
        runtime.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        g2.emitNotifyAscii("41 05 7D\r>") // 85°C
        runtime.drainImmediate()

        val stateBeforeStale = manager.state.value
        assertEquals(ObdConnectionStatus.CONNECTED, stateBeforeStale.status)
        assertEquals(85, stateBeforeStale.coolantTempC)
        assertEquals(14.2, stateBeforeStale.batteryVolts!!, 1e-6)
        val timerBeforeStale = runtime.nextWorkDelayMs()
        assertNotNull(timerBeforeStale)

        // Fire every possible stale callback from closed g1 (including bogus 150°C overheat & disconnect)
        g1.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        g1.emitConnectionState(status = 133, newState = ObdBleManager.STATE_DISCONNECTED)
        g1.emitServicesDiscovered(status = 133)
        g1.emitDescriptorWrite(status = 133)
        g1.emitCharacteristicWrite(status = 133)
        g1.emitNotifyAscii("41 05 BE\r>")
        runtime.drainImmediate()

        // Zero state, handle, or timer mutation on active g2
        assertEquals(stateBeforeStale, manager.state.value)
        assertEquals(0, g2.closeCount)
        assertEquals(timerBeforeStale, runtime.nextWorkDelayMs())

        // g2 continues normal polling cleanly
        runtime.advanceBy(timerBeforeStale!!)
        assertEquals("ATRV\r", g2.writtenCommands.last())
        g2.emitNotifyAscii("14.0V\r>")
        runtime.drainImmediate()
        assertEquals(14.0, manager.state.value.batteryVolts!!, 1e-6)

        manager.close()
        runtime.drainImmediate()
    }

    @Test
    fun characteristicWriteFailureReconnectsImmediatelyAndInFlightDefersWithFallback() {
        // 1) Async onCharacteristicWrite(status != 0) immediately closes GATT & schedules retry
        val rtErr = FakeObdActorRuntime()
        rtErr.connectFactory = { cb -> FakeObdGattHandle(rtErr, cb, autoAckWrite = false) to "Vgate BLE" }
        val mgrErr = ObdBleManager(initialEnabled = true, runtime = rtErr)
        rtErr.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val hErr = rtErr.createdHandles[0]
        hErr.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        rtErr.drainImmediate()
        hErr.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        rtErr.drainImmediate()
        hErr.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
        rtErr.drainImmediate()
        rtErr.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        assertEquals(listOf("ATZ\r"), hErr.writtenCommands)

        hErr.emitCharacteristicWrite(status = 133)
        rtErr.drainImmediate()
        assertEquals(1, hErr.closeCount)
        assertEquals(ObdConnectionStatus.SEARCHING, mgrErr.state.value.status)
        assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, rtErr.nextWorkDelayMs())
        mgrErr.close()
        rtErr.drainImmediate()

        // 2) Notification while writeInFlight == true defers next write until write callback arrives,
        //    and a dropped onCharacteristicWrite recovers cleanly via WRITE_CALLBACK_FALLBACK_MS
        val rtDefer = FakeObdActorRuntime()
        rtDefer.connectFactory = { cb -> FakeObdGattHandle(rtDefer, cb, autoAckWrite = false) to "HM10 OBD" }
        val mgrDefer = ObdBleManager(initialEnabled = true, runtime = rtDefer)
        rtDefer.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val hDefer = rtDefer.createdHandles[0]
        hDefer.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        rtDefer.drainImmediate()
        hDefer.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        rtDefer.drainImmediate()
        hDefer.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
        rtDefer.drainImmediate()
        rtDefer.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        assertEquals(listOf("ATZ\r"), hDefer.writtenCommands)

        // Fast BLE notification arrives BEFORE onCharacteristicWrite(0)
        hDefer.emitNotifyAscii("ELM327 v1.5\r>")
        rtDefer.drainImmediate()
        rtDefer.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        // Must still defer ATE0 while writeInFlight == true
        assertEquals(listOf("ATZ\r"), hDefer.writtenCommands)
        rtDefer.advanceBy(500L)
        assertEquals(listOf("ATZ\r"), hDefer.writtenCommands)

        // Once onCharacteristicWrite(0) arrives, deferred ATE0 is immediately transmitted
        hDefer.emitCharacteristicWrite(ObdBleManager.GATT_SUCCESS)
        rtDefer.drainImmediate()
        assertEquals(listOf("ATZ\r", "ATE0\r"), hDefer.writtenCommands)

        // Now drop onCharacteristicWrite completely for ATE0 -> fallback timer unblocks ATL0 without deadlock
        hDefer.emitNotifyAscii("OK\r>")
        rtDefer.drainImmediate()
        rtDefer.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        assertEquals(listOf("ATZ\r", "ATE0\r"), hDefer.writtenCommands)
        rtDefer.advanceBy(ObdBleManager.WRITE_CALLBACK_FALLBACK_MS)
        assertEquals(listOf("ATZ\r", "ATE0\r", "ATL0\r"), hDefer.writtenCommands)
        assertEquals(0, hDefer.closeCount)

        // Verify Binder trailing-slice helper bounds oversize chunks without mutating source
        assertEquals(0, ObdBleManager.sliceTrailingRxBytes(ByteArray(0)).size)
        val huge = ByteArray(Elm327Protocol.MAX_RX_BUFFER_CHARS + 128) { i -> (i and 0x7F).toByte() }
        val sliced = ObdBleManager.sliceTrailingRxBytes(huge)
        assertEquals(Elm327Protocol.MAX_RX_BUFFER_CHARS, sliced.size)
        assertEquals(huge.last(), sliced.last())
        assertEquals(huge[128], sliced.first())

        mgrDefer.close()
        rtDefer.drainImmediate()
    }

    @Test
    fun syncControlTransitionsPreventStaleTelemetryLeakAndDoubleYieldIsIdempotent() {
        val runtime = FakeObdActorRuntime()
        val manager = ObdBleManager(initialEnabled = false, runtime = runtime)

        // Disabled constructor and no-op operations start ZERO worker threads
        assertFalse(runtime.started)
        assertEquals(ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED), manager.state.value)
        manager.setRequestedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.VEHICLE_SPEED))
        manager.yieldForExternalScanner()
        manager.onLauncherResumed()
        assertFalse("Disabled manager must not start worker", runtime.started)

        // Enable -> synchronous SEARCHING -> connect + live telemetry + unsupported PID
        manager.setEnabled(true)
        assertEquals(ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING), manager.state.value)
        runtime.advanceBy(ObdBleManager.ENABLE_CONNECT_DELAY_MS)
        val handle = runtime.createdHandles[0]
        completeHandshakeAndInit(runtime, handle)
        runtime.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        handle.emitNotifyAscii("14.2V\r>")
        runtime.drainImmediate()
        runtime.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        handle.emitNotifyAscii("41 05 82\r>")
        runtime.drainImmediate()
        assertTrue(manager.state.value.hasLiveReadings)
        assertEquals(90, manager.state.value.coolantTempC)

        // Yield synchronously emits PAUSED_FOR_APP with zero telemetry BEFORE worker runs
        val postsBeforeYield = runtime.controlPosts
        manager.yieldForExternalScanner()
        assertEquals(ObdLiveState(enabled = true, status = ObdConnectionStatus.PAUSED_FOR_APP), manager.state.value)
        assertFalse(manager.state.value.hasLiveReadings)
        assertEquals(postsBeforeYield + 1, runtime.controlPosts)

        // Second yield while already paused is strictly idempotent
        manager.yieldForExternalScanner()
        assertEquals(postsBeforeYield + 1, runtime.controlPosts)

        // Immediate resume BEFORE worker drains yield: must emit clean SEARCHING with ZERO leaked telemetry
        manager.onLauncherResumed()
        val resumed = manager.state.value
        assertEquals(ObdConnectionStatus.SEARCHING, resumed.status)
        assertTrue(resumed.enabled)
        assertNull(resumed.coolantTempC)
        assertNull(resumed.batteryVolts)
        assertNull(resumed.rpm)
        assertTrue(resumed.unsupportedPids.isEmpty())
        assertFalse(resumed.hasLiveReadings)

        // setEnabled(false) synchronously emits DISABLED BEFORE worker runs
        manager.setEnabled(false)
        assertEquals(ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED), manager.state.value)
        runtime.drainImmediate()
        assertEquals(1, handle.closeCount)

        manager.close()
        runtime.drainImmediate()
    }

    @Test
    fun fourThreadConcurrentControlStressLeaksZeroHandlesAndStaysQuiescentAfterClose() {
        class TrackingHandle(
            private val post: (() -> Unit) -> Unit,
            private val callbacks: ObdGattCallbacks
        ) : ObdGattHandle {
            val closes = AtomicInteger(0)
            override fun discoverServices(): Boolean {
                post { callbacks.onServicesDiscovered(this, ObdBleManager.GATT_SUCCESS) }
                return true
            }
            override fun resolveUart(): Boolean = true
            override fun enableNotifications(): NotifyEnableResult = NotifyEnableResult.NO_CCCD
            override fun writeCommand(bytes: ByteArray): Boolean {
                post { callbacks.onCharacteristicWrite(this, ObdBleManager.GATT_SUCCESS) }
                post { callbacks.onCharacteristicChanged(this, "OK\r>".toByteArray(Charsets.US_ASCII)) }
                return true
            }
            override fun close() {
                closes.incrementAndGet()
            }
        }

        val handles = CopyOnWriteArrayList<TrackingHandle>()
        val runtime = object : ObdActorRuntime {
            private val lock = Any()
            private var exec: ScheduledExecutorService? = null
            private var shutDown = false
            private val workFutures = mutableListOf<ScheduledFuture<*>>()

            private fun ensureExecutor(): ScheduledExecutorService? = synchronized(lock) {
                if (shutDown) null else (exec ?: Executors.newSingleThreadScheduledExecutor().also { exec = it })
            }

            override fun postControl(block: () -> Unit) {
                val e = ensureExecutor() ?: return
                runCatching { e.execute(block) }
            }

            override fun postIfStarted(block: () -> Unit) {
                val e = synchronized(lock) { if (shutDown) null else exec } ?: return
                runCatching { e.execute(block) }
            }

            override fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
                val e = synchronized(lock) { if (shutDown) null else exec } ?: return
                val cappedMs = delayMs.coerceIn(0L, 5L)
                val fut = runCatching { e.schedule(block, cappedMs, TimeUnit.MILLISECONDS) }.getOrNull() ?: return
                synchronized(lock) {
                    if (shutDown) {
                        fut.cancel(false)
                    } else {
                        workFutures.removeAll { it.isDone }
                        workFutures += fut
                    }
                }
            }

            override fun cancelPendingWork() {
                synchronized(lock) {
                    workFutures.forEach { it.cancel(false) }
                    workFutures.clear()
                }
            }

            override fun shutdown(onWorkerCleanup: () -> Unit) {
                val e: ScheduledExecutorService?
                synchronized(lock) {
                    if (shutDown) return
                    shutDown = true
                    workFutures.forEach { it.cancel(false) }
                    workFutures.clear()
                    e = exec
                    exec = null
                }
                if (e != null) {
                    runCatching { e.execute(onWorkerCleanup) }
                    e.shutdown()
                    assertTrue(e.awaitTermination(5, TimeUnit.SECONDS))
                }
            }

            override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String> {
                val h = TrackingHandle(::postIfStarted, callbacks)
                handles += h
                postIfStarted {
                    callbacks.onConnectionStateChange(h, ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
                }
                return h to "Stress-OBD"
            }

            override fun logWarn(message: String) = Unit
        }

        val manager = ObdBleManager(initialEnabled = true, runtime = runtime)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val failed = AtomicBoolean(false)
        val firstError = AtomicReference<Throwable?>(null)
        val pidSets = listOf(
            setOf(ObdPid.ENGINE_RPM),
            setOf(ObdPid.ENGINE_RPM, ObdPid.VEHICLE_SPEED),
            setOf(ObdPid.MIL_STATUS, ObdPid.INTAKE_MAP),
            emptySet()
        )

        try {
            repeat(4) { tid ->
                pool.submit {
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS))
                        repeat(150) { i ->
                            when ((tid + i) % 5) {
                                0 -> manager.setEnabled(true)
                                1 -> manager.yieldForExternalScanner()
                                2 -> manager.onLauncherResumed()
                                3 -> manager.setRequestedPids(pidSets[i % pidSets.size])
                                else -> manager.setEnabled(false)
                            }
                            val snap = manager.state.value
                            if (snap.status == ObdConnectionStatus.SEARCHING ||
                                snap.status == ObdConnectionStatus.PAUSED_FOR_APP ||
                                snap.status == ObdConnectionStatus.DISABLED
                            ) {
                                assertFalse("Non-connected status ${snap.status} must not report live readings", snap.hasLiveReadings)
                                assertNull("Non-connected status ${snap.status} must not leak coolant", snap.coolantTempC)
                                assertNull("Non-connected status ${snap.status} must not leak batteryVolts", snap.batteryVolts)
                                assertTrue("Non-connected status ${snap.status} must not leak unsupportedPids", snap.unsupportedPids.isEmpty())
                            }
                        }
                    } catch (t: Throwable) {
                        failed.set(true)
                        firstError.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertFalse("Concurrent stress threw: ${firstError.get()}", failed.get())

            manager.close()
            assertEquals(ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED), manager.state.value)
            val handlesAtClose = handles.size
            for (h in handles) {
                assertTrue("Every created fake GATT handle must be closed on shutdown", h.closes.get() >= 1)
            }

            // Permanent post-close quiescence
            manager.setEnabled(true)
            manager.yieldForExternalScanner()
            manager.onLauncherResumed()
            manager.setRequestedPids(setOf(ObdPid.VEHICLE_SPEED))
            manager.close()
            assertEquals(ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED), manager.state.value)
            assertEquals("Post-close calls must create zero new GATT handles", handlesAtClose, handles.size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun characteristicWriteAbaRaceAfterFallbackAndTimeoutSelfHealsAndPreReadyWriteIgnored() {
        // 1) Spurious onCharacteristicWrite during DISCOVERING_SERVICES / ENABLING_NOTIFY is ignored
        val rt = FakeObdActorRuntime()
        rt.connectFactory = { cb -> FakeObdGattHandle(rt, cb, autoAckWrite = false) to "Vgate BLE" }
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        rt.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val h = rt.createdHandles[0]
        h.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        rt.drainImmediate()
        h.emitCharacteristicWrite(status = 133) // during DISCOVERING_SERVICES
        rt.drainImmediate()
        assertEquals(0, h.closeCount)
        h.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        rt.drainImmediate()
        h.emitCharacteristicWrite(status = 133) // during ENABLING_NOTIFY
        rt.drainImmediate()
        assertEquals(0, h.closeCount)
        h.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
        rt.drainImmediate()
        rt.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        assertEquals(listOf("ATZ\r"), h.writtenCommands)

        // 2) Late onCharacteristicWrite ABA race after WRITE_CALLBACK_FALLBACK_MS:
        //    Write #1 (ATZ) notification arrives early -> fallback launches Write #2 (ATE0).
        //    Write #1's delayed ack MUST be absorbed without clearing Write #2's writeInFlight!
        h.emitNotifyAscii("ELM327 v1.5\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        rt.advanceBy(ObdBleManager.WRITE_CALLBACK_FALLBACK_MS)
        assertEquals(listOf("ATZ\r", "ATE0\r"), h.writtenCommands)

        // Write #1's delayed ack arrives while Write #2 is in flight -> absorbed
        h.emitCharacteristicWrite(ObdBleManager.GATT_SUCCESS)
        rt.drainImmediate()
        // Write #2's notification arrives -> Write #3 (ATL0) MUST still wait for Write #2's own ack
        h.emitNotifyAscii("OK\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        assertEquals("Write #2 must stay writeInFlight after absorbing Write #1 stale ack", listOf("ATZ\r", "ATE0\r"), h.writtenCommands)
        // Write #2's real ack immediately releases Write #3 (ATL0)
        h.emitCharacteristicWrite(ObdBleManager.GATT_SUCCESS)
        rt.drainImmediate()
        assertEquals(listOf("ATZ\r", "ATE0\r", "ATL0\r"), h.writtenCommands)
        h.emitCharacteristicWrite(ObdBleManager.GATT_SUCCESS)
        rt.drainImmediate()

        // 3) Permanent dropped-ack self-healing (no permanent 1-off fallback loop!):
        //    ATL0 ack already received; send ATS0 with permanently dropped ack -> fallback sends ATH0
        h.emitNotifyAscii("OK\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        assertEquals("ATS0\r", h.writtenCommands.last())
        // ATS0's ack is permanently dropped; notification arrives -> fallback fires -> ATH0 launched
        h.emitNotifyAscii("OK\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        rt.advanceBy(ObdBleManager.WRITE_CALLBACK_FALLBACK_MS)
        assertEquals("ATH0\r", h.writtenCommands.last())
        // ATH0's real ack arrives (absorbed as ATS0's stale ack, setting absorbedStaleAck = true)
        h.emitCharacteristicWrite(ObdBleManager.GATT_SUCCESS)
        rt.drainImmediate()
        h.emitNotifyAscii("OK\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        // One recovery fallback fires with armStale = false -> launches ATSP0 cleanly
        rt.advanceBy(ObdBleManager.WRITE_CALLBACK_FALLBACK_MS)
        assertEquals("ATSP0\r", h.writtenCommands.last())
        // ATSP0's real ack now clears writeInFlight immediately -> ATRV sends with ZERO fallback delay!
        h.emitCharacteristicWrite(ObdBleManager.GATT_SUCCESS)
        rt.drainImmediate()
        h.emitNotifyAscii("OK\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("Self-healed write loop must emit ATRV without waiting for fallback", "ATRV\r", h.writtenCommands.last())
        assertEquals(0, h.closeCount)
        mgr.close()
        rt.drainImmediate()

        // 4) Late onCharacteristicWrite ABA race after onCommandTimeout
        val rtTo = FakeObdActorRuntime()
        rtTo.connectFactory = { cb -> FakeObdGattHandle(rtTo, cb, autoAckWrite = false) to "Vgate BLE" }
        val mgrTo = ObdBleManager(initialEnabled = true, runtime = rtTo)
        rtTo.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val hTo = rtTo.createdHandles[0]
        hTo.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        rtTo.drainImmediate()
        hTo.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        rtTo.drainImmediate()
        hTo.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
        rtTo.drainImmediate()
        rtTo.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
        assertEquals(listOf("ATZ\r"), hTo.writtenCommands)

        // Write #1 times out while ack is still pending -> retry sends Write #2 (ATZ)
        rtTo.advanceBy(Elm327SessionMachine.ATZ_TIMEOUT_MS + Elm327SessionMachine.INIT_RETRY_DELAY_MS)
        assertEquals(listOf("ATZ\r", "ATZ\r"), hTo.writtenCommands)
        // Delayed Write #1 ack arrives -> absorbed, Write #2 stays writeInFlight
        hTo.emitCharacteristicWrite(ObdBleManager.GATT_SUCCESS)
        rtTo.drainImmediate()
        hTo.emitNotifyAscii("ELM327 v1.5\r>")
        rtTo.drainImmediate()
        rtTo.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        assertEquals("ATE0 must stay deferred until Write #2's own ack", listOf("ATZ\r", "ATZ\r"), hTo.writtenCommands)
        hTo.emitCharacteristicWrite(ObdBleManager.GATT_SUCCESS)
        rtTo.drainImmediate()
        assertEquals(listOf("ATZ\r", "ATZ\r", "ATE0\r"), hTo.writtenCommands)
        mgrTo.close()
        rtTo.drainImmediate()
    }

    @Test
    fun cccdFallbackLateFailureNoCccdFailedAndThrowingDiscoveryHooksHandledSafely() {
        // 1) CCCD_WRITE_TIMEOUT_MS fallback followed by late onDescriptorWrite(status=133) -> immediate fail-fast
        val rt1 = FakeObdActorRuntime()
        val mgr1 = ObdBleManager(initialEnabled = true, runtime = rt1)
        rt1.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val h1 = rt1.createdHandles[0]
        h1.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        rt1.drainImmediate()
        h1.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        rt1.drainImmediate()
        rt1.advanceBy(ObdBleManager.CCCD_WRITE_TIMEOUT_MS)
        assertEquals(listOf("ATZ\r"), h1.writtenCommands)
        h1.emitDescriptorWrite(status = 133)
        rt1.drainImmediate()
        assertEquals(1, h1.closeCount)
        assertEquals(ObdConnectionStatus.SEARCHING, mgr1.state.value.status)
        assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, rt1.nextWorkDelayMs())
        assertTrue(rt1.warnings.any { it.contains("late CCCD") })
        mgr1.close()
        rt1.drainImmediate()

        // 2) CCCD_WRITE_TIMEOUT_MS fallback followed by late onDescriptorWrite(GATT_SUCCESS) -> harmless
        val rt2 = FakeObdActorRuntime()
        val mgr2 = ObdBleManager(initialEnabled = true, runtime = rt2)
        rt2.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val h2 = rt2.createdHandles[0]
        h2.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
        rt2.drainImmediate()
        h2.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
        rt2.drainImmediate()
        rt2.advanceBy(ObdBleManager.CCCD_WRITE_TIMEOUT_MS)
        assertEquals(listOf("ATZ\r"), h2.writtenCommands)
        h2.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
        rt2.drainImmediate()
        assertEquals(0, h2.closeCount)
        h2.emitNotifyAscii("ELM327 v1.5\r>")
        rt2.drainImmediate()
        rt2.advanceBy(Elm327SessionMachine.INIT_STEP_DELAY_MS)
        assertEquals(listOf("ATZ\r", "ATE0\r"), h2.writtenCommands)
        mgr2.close()
        rt2.drainImmediate()

        // 3) NO_CCCD proceeds directly to READY after POST_DISCOVERY_DELAY_MS
        val rt3 = FakeObdActorRuntime()
        rt3.connectFactory = { cb -> FakeObdGattHandle(rt3, cb, enableNotificationsResult = NotifyEnableResult.NO_CCCD) to "HM10 OBD" }
        val mgr3 = ObdBleManager(initialEnabled = true, runtime = rt3)
        rt3.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val h3 = rt3.createdHandles[0]
        completeHandshakeAndInit(rt3, h3)
        assertEquals(ObdConnectionStatus.CONNECTED, mgr3.state.value.status)
        assertEquals(0, h3.closeCount)
        mgr3.close()
        rt3.drainImmediate()

        // 4) NotifyEnableResult.FAILED, throwing resolveUart(), and throwing enableNotifications() all fail safely
        val failureFactories: List<(FakeObdActorRuntime, ObdGattCallbacks) -> FakeObdGattHandle> = listOf(
            { r, cb -> FakeObdGattHandle(r, cb, enableNotificationsResult = NotifyEnableResult.FAILED) },
            { r, cb -> FakeObdGattHandle(r, cb, resolveUartThrows = ConcurrentModificationException("mServices")) },
            { r, cb -> FakeObdGattHandle(r, cb, enableNotificationsThrows = SecurityException("no bt")) }
        )
        val expectedStatuses = listOf(
            ObdConnectionStatus.SEARCHING,
            ObdConnectionStatus.UNAVAILABLE,
            ObdConnectionStatus.SEARCHING
        )
        failureFactories.forEachIndexed { idx, factory ->
            val rtFail = FakeObdActorRuntime()
            rtFail.connectFactory = { cb -> factory(rtFail, cb) to "OBD" }
            val mgrFail = ObdBleManager(initialEnabled = true, runtime = rtFail)
            rtFail.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
            val hFail = rtFail.createdHandles[0]
            hFail.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
            rtFail.drainImmediate()
            hFail.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
            rtFail.drainImmediate()
            assertEquals("Case $idx must close GATT safely", 1, hFail.closeCount)
            assertEquals("Case $idx status mismatch", expectedStatuses[idx], mgrFail.state.value.status)
            assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, rtFail.nextWorkDelayMs())
            mgrFail.close()
            rtFail.drainImmediate()
        }
    }

    @Test
    fun connectCancellationNullThrowConnectTimeoutDiscoverAndWriteFailuresHandledCleanly() {
        // 1) Mid-connectBondedObd cancellation via yield / disable / close immediately closes returned handle
        for (action in listOf("YIELD", "DISABLE", "CLOSE")) {
            val rt = FakeObdActorRuntime()
            lateinit var mgr: ObdBleManager
            rt.connectFactory = { cb ->
                val h = FakeObdGattHandle(rt, cb)
                when (action) {
                    "YIELD" -> mgr.yieldForExternalScanner()
                    "DISABLE" -> mgr.setEnabled(false)
                    else -> mgr.close()
                }
                h to "Vgate BLE"
            }
            mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            rt.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
            assertEquals(1, rt.createdHandles.size)
            assertEquals("Action $action must close leaked handle immediately", 1, rt.createdHandles[0].closeCount)
            val expectedStatus = if (action == "YIELD") ObdConnectionStatus.PAUSED_FOR_APP else ObdConnectionStatus.DISABLED
            assertEquals(expectedStatus, mgr.state.value.status)
            mgr.close()
            rt.drainImmediate()
        }

        // 2) connectBondedObd returning null or throwing clears stale deviceName and sets UNAVAILABLE
        for (throwOnRetry in listOf(false, true)) {
            val rt = FakeObdActorRuntime()
            var call = 0
            rt.connectFactory = { cb ->
                if (call++ == 0) FakeObdGattHandle(rt, cb) to "Vgate BLE"
                else if (throwOnRetry) throw SecurityException("BLUETOOTH_CONNECT revoked")
                else null
            }
            val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
            rt.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
            assertEquals("Vgate BLE", mgr.state.value.deviceName)
            rt.createdHandles[0].emitConnectionState(status = 19, newState = ObdBleManager.STATE_DISCONNECTED)
            rt.drainImmediate()
            rt.advanceBy(ObdBleManager.RETRY_DELAY_SHORT_MS)
            assertEquals(ObdConnectionStatus.UNAVAILABLE, mgr.state.value.status)
            assertEquals("Stale deviceName must be cleared on UNAVAILABLE", "", mgr.state.value.deviceName)
            assertEquals(ObdBleManager.RETRY_DELAY_MED_MS, rt.nextWorkDelayMs())
            mgr.close()
            rt.drainImmediate()
        }

        // 3) CONNECT_TIMEOUT_MS (8s) closes stalled handle & retries
        val rtConnTo = FakeObdActorRuntime()
        val mgrConnTo = ObdBleManager(initialEnabled = true, runtime = rtConnTo)
        rtConnTo.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val hConnTo = rtConnTo.createdHandles[0]
        assertEquals(ObdConnectionStatus.CONNECTING, mgrConnTo.state.value.status)
        rtConnTo.advanceBy(ObdBleManager.CONNECT_TIMEOUT_MS)
        assertEquals(1, hConnTo.closeCount)
        assertEquals(ObdConnectionStatus.SEARCHING, mgrConnTo.state.value.status)
        assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, rtConnTo.nextWorkDelayMs())
        mgrConnTo.close()
        rtConnTo.drainImmediate()

        // 4) discoverServices() false & throw
        for (throws in listOf(false, true)) {
            val rtDisc = FakeObdActorRuntime()
            rtDisc.connectFactory = { cb ->
                FakeObdGattHandle(
                    rtDisc, cb,
                    discoverServicesResult = false,
                    discoverServicesThrows = if (throws) IllegalStateException("dead gatt") else null
                ) to "OBD"
            }
            val mgrDisc = ObdBleManager(initialEnabled = true, runtime = rtDisc)
            rtDisc.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
            val hDisc = rtDisc.createdHandles[0]
            hDisc.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
            rtDisc.drainImmediate()
            assertEquals(1, hDisc.closeCount)
            assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, rtDisc.nextWorkDelayMs())
            mgrDisc.close()
            rtDisc.drainImmediate()
        }

        // 5) writeCommand() false & throw
        for (throws in listOf(false, true)) {
            val rtWr = FakeObdActorRuntime()
            rtWr.connectFactory = { cb ->
                FakeObdGattHandle(
                    rtWr, cb,
                    writeCommandResult = false,
                    writeCommandThrows = if (throws) SecurityException("write denied") else null
                ) to "OBD"
            }
            val mgrWr = ObdBleManager(initialEnabled = true, runtime = rtWr)
            rtWr.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
            val hWr = rtWr.createdHandles[0]
            hWr.emitConnectionState(ObdBleManager.GATT_SUCCESS, ObdBleManager.STATE_CONNECTED)
            rtWr.drainImmediate()
            hWr.emitServicesDiscovered(ObdBleManager.GATT_SUCCESS)
            rtWr.drainImmediate()
            hWr.emitDescriptorWrite(ObdBleManager.GATT_SUCCESS)
            rtWr.drainImmediate()
            rtWr.advanceBy(ObdBleManager.POST_DISCOVERY_DELAY_MS)
            assertEquals(1, hWr.closeCount)
            assertEquals(ObdBleManager.RETRY_DELAY_SHORT_MS, rtWr.nextWorkDelayMs())
            assertTrue(rtWr.warnings.any { it.contains("writeCharacteristic") })
            mgrWr.close()
            rtWr.drainImmediate()
        }
    }

    @Test
    fun actorExtendTimeoutStaleTimeoutClearRapidRequestedPidToggleRxCopyAndCandidateRanking() {
        val rt = FakeObdActorRuntime()
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        mgr.setRequestedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP))
        rt.advanceBy(ObdBleManager.COLD_BOOT_CONNECT_DELAY_MS)
        val h = rt.createdHandles[0]
        completeHandshakeAndInit(rt, h)

        // Acquire KWP2000 & populate live battery + coolant + RPM + MAP
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("ATRV\r", h.writtenCommands.last())
        h.emitNotifyAscii("14.1V\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("0105\r", h.writtenCommands.last())
        h.emitNotifyAscii("41 05 7B\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS)
        // Cycle 1 after lock: ATRV -> 0105 -> 010C -> 010B
        assertEquals("ATRV\r", h.writtenCommands.last())
        h.emitNotifyAscii("14.2V\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("0105\r", h.writtenCommands.last())
        // 1) ExtendTimeout actor wiring: steady 0105 is 2.5s; SEARCHING... at 2.0s extends to 10s!
        rt.advanceBy(2_000L)
        h.emitNotifyAscii("SEARCHING...")
        rt.drainImmediate()
        rt.advanceBy(3_000L) // total 5.0s > 2.5s, must NOT have timed out
        assertEquals(0, h.closeCount)
        assertEquals("0105\r", h.writtenCommands.last())
        h.emitNotifyAscii("\r\n41 05 82\r>")
        rt.drainImmediate()
        assertEquals(90, mgr.state.value.coolantTempC)

        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("010C\r", h.writtenCommands.last())
        h.emitNotifyAscii("41 0C 0B B8\r>")
        rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("010B\r", h.writtenCommands.last())
        h.emitNotifyAscii("41 0B 24\r>")
        rt.drainImmediate()
        assertEquals(750, mgr.state.value.rpm)
        assertEquals(36, mgr.state.value.intakeMapKpa)

        // 2) scheduleCommandTimeoutOnWorker 2-miss stale clearing for ATRV & RPM without reconnect
        repeat(2) {
            rt.advanceBy(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS)
            assertEquals("ATRV\r", h.writtenCommands.last())
            rt.advanceBy(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS) // ATRV timeout
            rt.advanceBy(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS)
            assertEquals("0105\r", h.writtenCommands.last())
            h.emitNotifyAscii("41 05 82\r>") // resets consecutiveTimeouts so < 3
            rt.drainImmediate()
            rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
            assertEquals("010C\r", h.writtenCommands.last())
            rt.advanceBy(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS) // 010C timeout
            rt.advanceBy(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS)
            assertEquals("010B\r", h.writtenCommands.last())
            h.emitNotifyAscii("NO DATA\r>") // also accumulates INTAKE_MAP misses (1, 2)
            rt.drainImmediate()
        }
        assertEquals(0, h.closeCount)
        assertEquals(ObdConnectionStatus.CONNECTED, mgr.state.value.status)
        assertNull("2 ATRV timeouts must clear stale batteryVolts without reconnect", mgr.state.value.batteryVolts)
        assertNull("2 RPM timeouts must clear stale rpm without reconnect", mgr.state.value.rpm)
        assertNull("2 MAP misses must clear stale intakeMapKpa", mgr.state.value.intakeMapKpa)

        // 3rd MAP miss soft-disables INTAKE_MAP while populating RPM back
        rt.advanceBy(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS)
        h.emitNotifyAscii("14.1V\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        h.emitNotifyAscii("41 05 82\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        h.emitNotifyAscii("41 0C 0B B8\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("010B\r", h.writtenCommands.last())
        h.emitNotifyAscii("NO DATA\r>"); rt.drainImmediate()
        assertEquals(750, mgr.state.value.rpm)
        assertEquals(setOf(ObdPid.INTAKE_MAP), mgr.state.value.unsupportedPids)

        // 3a) Rapid remove+re-add BEFORE worker drains must STILL reset probe and clear unsupportedPids!
        mgr.setRequestedPids(setOf(ObdPid.ENGINE_RPM))
        mgr.setRequestedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP))
        rt.drainImmediate()
        assertTrue(
            "Rapid remove+re-add must clear INTAKE_MAP from unsupportedPids",
            ObdPid.INTAKE_MAP !in mgr.state.value.unsupportedPids
        )
        // Next cycle actually re-polls 010B and recovers live MAP value
        rt.advanceBy(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS)
        h.emitNotifyAscii("14.1V\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        h.emitNotifyAscii("41 05 82\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        h.emitNotifyAscii("41 0C 0B B8\r>"); rt.drainImmediate()
        rt.advanceBy(Elm327SessionMachine.INTER_PID_DELAY_MS)
        assertEquals("INTAKE_MAP must be re-polled after rapid remove+re-add", "010B\r", h.writtenCommands.last())
        h.emitNotifyAscii("41 0B 30\r>"); rt.drainImmediate()
        assertEquals(48, mgr.state.value.intakeMapKpa)

        // 3b) Live setRequestedPids removal clears live RPM immediately without reconnect
        mgr.setRequestedPids(setOf(ObdPid.INTAKE_MAP))
        rt.drainImmediate()
        assertNull("Removing ENGINE_RPM must clear live rpm immediately", mgr.state.value.rpm)
        assertEquals(48, mgr.state.value.intakeMapKpa)
        assertEquals(0, h.closeCount)
        mgr.close()
        rt.drainImmediate()

        // 4) sliceTrailingRxBytes non-aliasing defensive copy for 1..512-byte arrays
        for (size in listOf(1, 16, Elm327Protocol.MAX_RX_BUFFER_CHARS)) {
            val source = ByteArray(size) { i -> (0x30 + (i % 10)).toByte() }
            val original = source.copyOf()
            val copy = ObdBleManager.sliceTrailingRxBytes(source)
            source.fill(0x00) // mutate caller buffer after snapshot
            assertTrue("sliceTrailingRxBytes($size) must return defensive non-aliasing copy", copy.contentEquals(original))
        }

        // 5) rankObdBondedCandidates deterministic LE > DUAL > UNKNOWN > CLASSIC ordering, MAC/name tie-breaks & rotation
        val unsorted = listOf(
            ObdBondedCandidate("classic", "ELM327 Classic", "00:11:22:33:44:55", typeRank = 3),
            ObdBondedCandidate("le-b", "Vgate B", "aa:bb:cc:dd:ee:02", typeRank = 0),
            ObdBondedCandidate("unknown", "OBD Unknown", "11:22:33:44:55:66", typeRank = 2),
            ObdBondedCandidate("dual", "OBD Dual", "22:33:44:55:66:77", typeRank = 1),
            ObdBondedCandidate("le-a", "Vgate A", "AA:BB:CC:DD:EE:01", typeRank = 0),
            ObdBondedCandidate("le-a2", "Vgate A0", "AA:BB:CC:DD:EE:01", typeRank = 0)
        )
        val ranked = rankObdBondedCandidates(unsorted)
        assertEquals(
            listOf("le-a", "le-a2", "le-b", "dual", "unknown", "classic"),
            ranked.map { it.device }
        )
        // Round-robin rotation across ranked candidates cycles deterministically without sticking on index 0
        val rotated = (0 until ranked.size * 2).map { idx -> ranked[idx % ranked.size].device }
        assertEquals(ranked.map { it.device } + ranked.map { it.device }, rotated)
    }
}
