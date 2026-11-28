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
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdGattCallbacks
import tools.hulauncher.service.ObdGattHandle
import tools.hulauncher.service.ObdLiveState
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
        var resolveUartResult: Boolean = true,
        var enableNotificationsResult: NotifyEnableResult = NotifyEnableResult.WRITE_STARTED,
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
            return discoverServicesResult
        }

        override fun resolveUart(): Boolean {
            resolveUartCalls++
            return resolveUartResult
        }

        override fun enableNotifications(): NotifyEnableResult {
            enableNotificationsCalls++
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
}
