package tools.hulauncher.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.ObdPid
import java.util.EnumSet
import java.util.Locale
import java.util.UUID

/**
 * Single-threaded GATT-actor BLE ELM327 mini-poller for Chevrolet Lacetti J200 (opt-in, zero threads
 * or Bluetooth calls while disabled).
 * - Connects directly to already-bonded BLE OBD adapters (e.g. `XX:XX:XX:XX:XX:XX [LE] OBD BLE`)
 *   without active LE scanning (zero interference with `BTSuite`).
 * - Passes `handler = null` to `connectGatt(...)` so Binder notifications snapshot immutable bounded
 *   bytes immediately (API 33+ 3-arg callback without touching `mValue`; API 26-32 synchronized under
 *   `charValueLock` when shared) before posting all GATT events onto the single actor thread.
 * - Guards GATT lifecycle via [GattPhase], tracks `writeInFlight` with ABA-safe `onCharacteristicWrite`
 *   + self-healing fallback timer, resets reconnect backoff only after ELM327 init completes, and emits
 *   clean control-state snapshots synchronously under `controlLock`.
 */
class ObdBleManager internal constructor(
    initialEnabled: Boolean,
    private val runtime: ObdActorRuntime
) {
    constructor(context: Context, initialEnabled: Boolean = false) : this(
        initialEnabled = initialEnabled,
        runtime = AndroidObdActorRuntime(context.applicationContext)
    )

    private val controlLock = Any()
    private val _state = MutableStateFlow(
        ObdLiveState(
            enabled = initialEnabled,
            status = if (initialEnabled) ObdConnectionStatus.SEARCHING else ObdConnectionStatus.DISABLED
        )
    )
    val state: StateFlow<ObdLiveState> = _state.asStateFlow()

    // Control intent & _state emissions guarded by controlLock
    private var desiredEnabled: Boolean = initialEnabled
    private var pausedForExternalApp: Boolean = false
    private var closed: Boolean = false
    private var intentSeq: Long = 0L
    private var desiredRequestedPids: Set<ObdPid> = ObdPid.DEFAULT_DEMANDED
    private val pendingProbeResetPids: EnumSet<ObdPid> = EnumSet.noneOf(ObdPid::class.java)

    // Actor-thread-only GATT state
    private var activeHandle: ObdGattHandle? = null
    private var activeIntentSeq: Long = 0L
    private var connectionGen: Int = 0
    private var reconnectAttempt: Int = 0
    private var gattPhase: GattPhase = GattPhase.IDLE
    private var cccdFallbackFired: Boolean = false
    private var writeInFlight: Boolean = false
    private var pendingSendAfterWrite: Boolean = false
    private var unackedFallbackWrite: Boolean = false
    private var absorbedStaleAck: Boolean = false
    private val session = Elm327SessionMachine()

    private val gattCallbacks = object : ObdGattCallbacks {
        override fun onConnectionStateChange(handle: ObdGattHandle, status: Int, newState: Int) =
            handleConnectionStateChangeOnWorker(handle, status, newState)
        override fun onServicesDiscovered(handle: ObdGattHandle, status: Int) =
            handleServicesDiscoveredOnWorker(handle, status)
        override fun onDescriptorWrite(handle: ObdGattHandle, status: Int) =
            handleDescriptorWriteOnWorker(handle, status)
        override fun onCharacteristicWrite(handle: ObdGattHandle, status: Int) =
            handleCharacteristicWriteOnWorker(handle, status)
        override fun onCharacteristicChanged(handle: ObdGattHandle, bytes: ByteArray) =
            handleCharacteristicChangedOnWorker(handle, bytes)
    }

    init {
        if (initialEnabled) {
            val seq = synchronized(controlLock) { intentSeq }
            runtime.postControl { reconcileIntentOnWorker(seq, connectDelayMs = COLD_BOOT_CONNECT_DELAY_MS) }
        }
    }

    fun setEnabled(enable: Boolean) {
        val seq = synchronized(controlLock) {
            if (closed || desiredEnabled == enable) return
            desiredEnabled = enable
            pausedForExternalApp = false
            val nextSeq = ++intentSeq
            val status = if (enable) ObdConnectionStatus.SEARCHING else ObdConnectionStatus.DISABLED
            emitStateLocked(ObdLiveState(enabled = enable, status = status))
            nextSeq
        }
        runtime.postControl { reconcileIntentOnWorker(seq, connectDelayMs = ENABLE_CONNECT_DELAY_MS) }
    }

    /**
     * Updates optional Mode 01 PIDs demanded by visible widgets without disconnecting GATT or
     * spawning a worker thread while OBD polling is disabled.
     */
    fun setRequestedPids(pids: Set<ObdPid>) {
        val normalized = pids.filterTo(LinkedHashSet()) { it != ObdPid.COOLANT_TEMP }.toSet()
        synchronized(controlLock) {
            if (closed || desiredRequestedPids == normalized) return
            for (pid in desiredRequestedPids) {
                if (pid !in normalized) pendingProbeResetPids.add(pid)
            }
            desiredRequestedPids = normalized
        }
        runtime.postIfStarted { applyRequestedPidsOnWorker() }
    }

    /** Immediately releases BLE GATT so Car Scanner Pro gets exclusive adapter access. */
    fun yieldForExternalScanner() {
        val seq = synchronized(controlLock) {
            if (closed || !desiredEnabled || pausedForExternalApp) return
            pausedForExternalApp = true
            val nextSeq = ++intentSeq
            emitStateLocked(ObdLiveState(enabled = true, status = ObdConnectionStatus.PAUSED_FOR_APP))
            nextSeq
        }
        runtime.postControl { reconcileIntentOnWorker(seq, connectDelayMs = 0L) }
    }

    /** Resumes BLE polling after returning from Car Scanner Pro (or if Car Scanner failed to launch). */
    fun onLauncherResumed() {
        val seq = synchronized(controlLock) {
            if (closed || !desiredEnabled || !pausedForExternalApp) return
            pausedForExternalApp = false
            val nextSeq = ++intentSeq
            emitStateLocked(ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING))
            nextSeq
        }
        runtime.postControl { reconcileIntentOnWorker(seq, connectDelayMs = RESUME_RECONNECT_DELAY_MS) }
    }

    fun close() {
        synchronized(controlLock) {
            if (closed) return
            closed = true
            desiredEnabled = false
            pausedForExternalApp = false
            pendingProbeResetPids.clear()
            ++intentSeq
            emitStateLocked(ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED))
        }
        runtime.shutdown {
            connectionGen++
            closeGattOnWorker()
        }
    }

    private fun isIntentActive(expectedSeq: Long): Boolean = synchronized(controlLock) {
        !closed && intentSeq == expectedSeq && desiredEnabled && !pausedForExternalApp
    }

    private fun emitStateLocked(next: ObdLiveState) {
        if (_state.value != next) _state.value = next
    }

    private fun emitStateIfIntentMatches(expectedSeq: Long, transform: (ObdLiveState) -> ObdLiveState) {
        synchronized(controlLock) {
            if (closed || intentSeq != expectedSeq) return
            emitStateLocked(transform(_state.value))
        }
    }

    private fun applyRequestedPidsOnWorker() {
        val (target, forceReset) = synchronized(controlLock) {
            if (closed) return
            val drained = if (pendingProbeResetPids.isEmpty()) emptySet()
            else pendingProbeResetPids.toSet().also { pendingProbeResetPids.clear() }
            desiredRequestedPids to drained
        }
        val removed = session.setDemandedPids(target, forceReset)
        if (removed.isNotEmpty() || forceReset.isNotEmpty()) {
            synchronized(controlLock) {
                if (!closed) {
                    val cur = _state.value
                    val nextUnsupported = cur.unsupportedPids - removed - forceReset
                    emitStateLocked(cur.applyClearedPids(clearedPids = removed, nextUnsupportedPids = nextUnsupported))
                }
            }
        }
    }

    private fun reconcileIntentOnWorker(expectedSeq: Long, connectDelayMs: Long) {
        val snapshot = synchronized(controlLock) {
            if (closed || intentSeq != expectedSeq) return
            Triple(desiredEnabled, pausedForExternalApp, intentSeq)
        }
        val (enabled, paused, seq) = snapshot
        activeIntentSeq = seq
        connectionGen++
        runtime.cancelPendingWork()
        closeGattOnWorker()
        applyRequestedPidsOnWorker()

        when {
            !enabled -> {
                reconnectAttempt = 0
                emitStateIfIntentMatches(seq) { ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED) }
            }
            paused -> {
                emitStateIfIntentMatches(seq) { ObdLiveState(enabled = true, status = ObdConnectionStatus.PAUSED_FOR_APP) }
            }
            else -> {
                reconnectAttempt = 0
                val gen = connectionGen
                runtime.postWorkDelayed(connectDelayMs) {
                    if (gen == connectionGen && isIntentActive(seq)) connectIfWantedOnWorker(seq)
                }
            }
        }
    }

    private fun scheduleRetryOnWorker(seq: Long, status: ObdConnectionStatus, clearDeviceName: Boolean = false) {
        if (!isIntentActive(seq)) return
        val delayMs = when (reconnectAttempt) {
            0 -> RETRY_DELAY_SHORT_MS
            1 -> RETRY_DELAY_MED_MS
            else -> RETRY_DELAY_LONG_MS
        }
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(3)
        // Clear stale readings on unexpected disconnect so driver never sees frozen engine telemetry
        emitStateIfIntentMatches(seq) { cur ->
            ObdLiveState(enabled = true, status = status, deviceName = if (clearDeviceName) "" else cur.deviceName)
        }
        val gen = ++connectionGen
        runtime.cancelPendingWork()
        runtime.postWorkDelayed(delayMs) {
            if (gen == connectionGen && isIntentActive(seq)) connectIfWantedOnWorker(seq)
        }
    }

    private fun failAndRetryOnWorker(
        seq: Long,
        status: ObdConnectionStatus = ObdConnectionStatus.SEARCHING,
        warnMsg: String? = null,
        clearDeviceName: Boolean = false
    ) {
        if (warnMsg != null) runtime.logWarn(warnMsg)
        closeGattOnWorker()
        scheduleRetryOnWorker(seq, status, clearDeviceName)
    }

    private fun scheduleReadySendOnWorker(seq: Long, expectedGen: Int, delayMs: Long) {
        runtime.postWorkDelayed(delayMs) {
            if (expectedGen == connectionGen && gattPhase == GattPhase.READY && isIntentActive(seq)) {
                sendNextCommandOnWorker(seq, expectedGen)
            }
        }
    }

    private fun connectIfWantedOnWorker(seq: Long) {
        if (!isIntentActive(seq)) return
        activeIntentSeq = seq
        closeGattOnWorker()
        val connected = try {
            runtime.connectBondedObd(gattCallbacks)
        } catch (e: Exception) {
            failAndRetryOnWorker(seq, ObdConnectionStatus.UNAVAILABLE, "OBD BLE connect failed: ${e.javaClass.simpleName}", clearDeviceName = true)
            return
        }
        if (connected == null) {
            scheduleRetryOnWorker(seq, ObdConnectionStatus.UNAVAILABLE, clearDeviceName = true)
            return
        }
        val (handle, devName) = connected
        if (!isIntentActive(seq)) {
            runSafely { handle.close() }
            return
        }
        emitStateIfIntentMatches(seq) { ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTING, deviceName = devName) }
        val gen = ++connectionGen
        activeHandle = handle
        gattPhase = GattPhase.CONNECTING
        runtime.postWorkDelayed(CONNECT_TIMEOUT_MS) {
            if (gen == connectionGen && gattPhase == GattPhase.CONNECTING && isIntentActive(seq)) failAndRetryOnWorker(seq)
        }
    }

    private fun handleConnectionStateChangeOnWorker(handle: ObdGattHandle, status: Int, newState: Int) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || !isIntentActive(seq)) return
        if (status == GATT_SUCCESS && newState == STATE_CONNECTING) return
        if (status == GATT_SUCCESS && newState == STATE_CONNECTED) {
            if (gattPhase != GattPhase.CONNECTING) return
            gattPhase = GattPhase.DISCOVERING_SERVICES
            runtime.cancelPendingWork()
            val gen = connectionGen
            if (!runSafelyBoolean { handle.discoverServices() }) {
                failAndRetryOnWorker(seq, warnMsg = "OBD BLE discoverServices() returned false")
            } else {
                runtime.postWorkDelayed(SERVICE_DISCOVERY_TIMEOUT_MS) {
                    if (gen == connectionGen && gattPhase == GattPhase.DISCOVERING_SERVICES && isIntentActive(seq)) {
                        failAndRetryOnWorker(seq, warnMsg = "OBD BLE service discovery timed out")
                    }
                }
            }
        } else {
            failAndRetryOnWorker(seq)
        }
    }

    private fun handleServicesDiscoveredOnWorker(handle: ObdGattHandle, status: Int) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || !isIntentActive(seq) || gattPhase != GattPhase.DISCOVERING_SERVICES) return
        runtime.cancelPendingWork()
        if (status != GATT_SUCCESS) {
            failAndRetryOnWorker(seq, warnMsg = "OBD BLE service discovery failed (status=$status)")
            return
        }
        if (!runSafelyBoolean { handle.resolveUart() }) {
            failAndRetryOnWorker(seq, ObdConnectionStatus.UNAVAILABLE, "OBD BLE UART characteristics not found")
            return
        }
        session.reset()
        applyRequestedPidsOnWorker()
        val gen = connectionGen
        val notifyResult = try { handle.enableNotifications() } catch (_: Exception) { NotifyEnableResult.FAILED }
        when (notifyResult) {
            NotifyEnableResult.WRITE_STARTED -> {
                gattPhase = GattPhase.ENABLING_NOTIFY
                // Fallback kick in case a non-compliant BLE clone drops onDescriptorWrite
                runtime.postWorkDelayed(CCCD_WRITE_TIMEOUT_MS) {
                    if (gen == connectionGen && gattPhase == GattPhase.ENABLING_NOTIFY && isIntentActive(seq)) {
                        cccdFallbackFired = true
                        gattPhase = GattPhase.READY
                        sendNextCommandOnWorker(seq, gen)
                    }
                }
            }
            NotifyEnableResult.NO_CCCD -> {
                gattPhase = GattPhase.READY
                scheduleReadySendOnWorker(seq, gen, POST_DISCOVERY_DELAY_MS)
            }
            NotifyEnableResult.FAILED -> failAndRetryOnWorker(seq, warnMsg = "OBD BLE notification enable failed")
        }
    }

    private fun handleDescriptorWriteOnWorker(handle: ObdGattHandle, status: Int) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || !isIntentActive(seq)) return
        if (gattPhase == GattPhase.ENABLING_NOTIFY) {
            runtime.cancelPendingWork()
            val gen = connectionGen
            if (status != GATT_SUCCESS) {
                failAndRetryOnWorker(seq, warnMsg = "OBD BLE CCCD descriptor write failed (status=$status)")
                return
            }
            gattPhase = GattPhase.READY
            scheduleReadySendOnWorker(seq, gen, POST_DISCOVERY_DELAY_MS)
        } else if (cccdFallbackFired) {
            cccdFallbackFired = false
            if (status != GATT_SUCCESS) {
                failAndRetryOnWorker(seq, warnMsg = "OBD BLE late CCCD descriptor write failed (status=$status)")
            }
        }
    }

    private fun handleCharacteristicWriteOnWorker(handle: ObdGattHandle, status: Int) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || gattPhase != GattPhase.READY || !isIntentActive(seq)) return
        if (status != GATT_SUCCESS) {
            writeInFlight = false
            unackedFallbackWrite = false
            absorbedStaleAck = false
            failAndRetryOnWorker(seq, warnMsg = "OBD BLE characteristic write failed (status=$status)")
            return
        }
        if (unackedFallbackWrite) {
            unackedFallbackWrite = false
            if (writeInFlight) absorbedStaleAck = true
            return
        }
        writeInFlight = false
        absorbedStaleAck = false
        if (pendingSendAfterWrite) {
            pendingSendAfterWrite = false
            sendNextCommandOnWorker(seq, connectionGen)
        }
    }

    private fun handleCharacteristicChangedOnWorker(handle: ObdGattHandle, rawBytes: ByteArray) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || gattPhase != GattPhase.READY || !isIntentActive(seq)) return
        when (val event = session.onIncomingBytes(rawBytes)) {
            Elm327SessionMachine.IncomingEvent.Ignored -> return
            is Elm327SessionMachine.IncomingEvent.ExtendTimeout ->
                scheduleCommandTimeoutOnWorker(seq, connectionGen, event.command, event.timeoutMs)
            is Elm327SessionMachine.IncomingEvent.Completed -> {
                val outcome = event.outcome
                if (outcome.initializedNow) reconnectAttempt = 0
                runtime.cancelPendingWork()
                emitStateIfIntentMatches(seq) { cur -> cur.applyFrameOutcome(outcome) }
                scheduleReadySendOnWorker(seq, connectionGen, outcome.nextDelayMs)
            }
        }
    }

    private fun sendNextCommandOnWorker(seq: Long, expectedGen: Int) {
        if (!isIntentActive(seq) || expectedGen != connectionGen || gattPhase != GattPhase.READY) return
        val handle = activeHandle ?: return
        if (writeInFlight) {
            pendingSendAfterWrite = true
            runtime.cancelPendingWork()
            runtime.postWorkDelayed(WRITE_CALLBACK_FALLBACK_MS) {
                if (expectedGen == connectionGen && gattPhase == GattPhase.READY &&
                    writeInFlight && pendingSendAfterWrite && isIntentActive(seq)
                ) {
                    val armStale = !absorbedStaleAck
                    writeInFlight = false
                    pendingSendAfterWrite = false
                    absorbedStaleAck = false
                    unackedFallbackWrite = armStale
                    sendNextCommandOnWorker(seq, expectedGen)
                }
            }
            return
        }
        val req = session.nextRequest()
        writeInFlight = true
        absorbedStaleAck = false
        try {
            if (!handle.writeCommand("${req.command}\r".toByteArray(Charsets.US_ASCII))) {
                writeInFlight = false
                failAndRetryOnWorker(seq, warnMsg = "OBD BLE writeCharacteristic returned false for ${req.command}")
                return
            }
            scheduleCommandTimeoutOnWorker(seq, expectedGen, req.command, req.timeoutMs)
        } catch (e: Exception) {
            writeInFlight = false
            failAndRetryOnWorker(seq, warnMsg = "OBD BLE writeCharacteristic threw ${e.javaClass.simpleName}")
        }
    }

    private fun scheduleCommandTimeoutOnWorker(seq: Long, expectedGen: Int, cmd: String, timeoutMs: Long) {
        runtime.cancelPendingWork()
        runtime.postWorkDelayed(timeoutMs) {
            if (expectedGen != connectionGen || !isIntentActive(seq)) return@postWorkDelayed
            val timeoutOutcome = session.onCommandTimeout(cmd) ?: return@postWorkDelayed
            if (writeInFlight && !absorbedStaleAck) unackedFallbackWrite = true
            writeInFlight = false
            pendingSendAfterWrite = false
            absorbedStaleAck = false
            emitStateIfIntentMatches(seq) { cur ->
                cur.applyClearedPids(
                    clearedPids = timeoutOutcome.clearedPids,
                    clearBatteryVolts = timeoutOutcome.clearBatteryVolts,
                    nextUnsupportedPids = timeoutOutcome.unsupportedPids
                )
            }
            if (timeoutOutcome.needsReconnect) {
                failAndRetryOnWorker(
                    seq,
                    warnMsg = "OBD BLE unresponsive after ${Elm327SessionMachine.MAX_CONSECUTIVE_TIMEOUTS} timeouts; reconnecting"
                )
                return@postWorkDelayed
            }
            scheduleReadySendOnWorker(seq, expectedGen, timeoutOutcome.nextDelayMs)
        }
    }

    private fun closeGattOnWorker() {
        val existing = activeHandle
        activeHandle = null
        gattPhase = GattPhase.IDLE
        cccdFallbackFired = false
        writeInFlight = false
        pendingSendAfterWrite = false
        unackedFallbackWrite = false
        absorbedStaleAck = false
        session.reset()
        if (existing != null) runSafely { existing.close() }
    }

    companion object {
        private const val TAG = "ObdBleManager"
        private val CCCD_UUID_OBJ: UUID = UUID.fromString(Elm327Protocol.CCCD_UUID)

        internal const val GATT_SUCCESS = 0
        internal const val STATE_DISCONNECTED = 0
        internal const val STATE_CONNECTING = 1
        internal const val STATE_CONNECTED = 2

        internal const val COLD_BOOT_CONNECT_DELAY_MS = 4_000L
        internal const val ENABLE_CONNECT_DELAY_MS = 250L
        internal const val RESUME_RECONNECT_DELAY_MS = 1_500L
        internal const val CONNECT_TIMEOUT_MS = 8_000L
        internal const val SERVICE_DISCOVERY_TIMEOUT_MS = 10_000L
        internal const val CCCD_WRITE_TIMEOUT_MS = 1_500L
        internal const val WRITE_CALLBACK_FALLBACK_MS = 1_000L
        internal const val POST_DISCOVERY_DELAY_MS = 150L
        internal const val RETRY_DELAY_SHORT_MS = 5_000L
        internal const val RETRY_DELAY_MED_MS = 15_000L
        internal const val RETRY_DELAY_LONG_MS = 30_000L

        internal fun sliceTrailingRxBytes(bytes: ByteArray): ByteArray {
            if (bytes.isEmpty()) return bytes
            val max = Elm327Protocol.MAX_RX_BUFFER_CHARS
            return if (bytes.size > max) bytes.copyOfRange(bytes.size - max, bytes.size) else bytes.copyOf()
        }

        private inline fun runSafely(block: () -> Unit) = try { block() } catch (_: Exception) {}
        private inline fun runSafelyBoolean(block: () -> Boolean): Boolean = try { block() } catch (_: Exception) { false }
    }

    private class AndroidObdActorRuntime(private val appContext: Context) : ObdActorRuntime {
        private val lock = Any()
        private val workToken = Any()
        private var workerThread: HandlerThread? = null
        private var workerHandler: Handler? = null
        private var shutDown: Boolean = false
        private var candidateCursor: Int = 0
        private var loggedMissingBtPermission: Boolean = false

        override fun postControl(block: () -> Unit) {
            val handler = synchronized(lock) {
                if (shutDown) return
                workerHandler ?: HandlerThread("LacettiObdBle").apply { start() }.let { t ->
                    workerThread = t
                    Handler(t.looper).also { workerHandler = it }
                }
            }
            handler.post(block)
        }

        override fun postIfStarted(block: () -> Unit) {
            synchronized(lock) { if (shutDown) null else workerHandler }?.post(block)
        }

        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
            val handler = synchronized(lock) { if (shutDown) null else workerHandler } ?: return
            handler.sendMessageDelayed(Message.obtain(handler, block).apply { obj = workToken }, delayMs.coerceAtLeast(0L))
        }

        override fun cancelPendingWork() {
            synchronized(lock) { workerHandler }?.removeCallbacksAndMessages(workToken)
        }

        override fun shutdown(onWorkerCleanup: () -> Unit) {
            val (handler, thread) = synchronized(lock) {
                if (shutDown) return
                shutDown = true
                (workerHandler to workerThread).also {
                    workerHandler = null
                    workerThread = null
                }
            }
            if (handler != null && thread != null) {
                handler.removeCallbacksAndMessages(null)
                handler.post {
                    candidateCursor = 0
                    try { onWorkerCleanup() } finally { runSafely { thread.quitSafely() } }
                }
            } else {
                candidateCursor = 0
            }
        }

        @SuppressLint("MissingPermission")
        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? {
            val (candidate, devName) = findBondedObdDevice() ?: return null
            val handle = AndroidGattHandle(::postIfStarted, callbacks)
            // handler = null keeps Binder onCharacteristicChanged synchronous for safe byte snapshot on API 26-32.
            val createdGatt = candidate.connectGatt(
                appContext, false, handle.androidCallback,
                BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, null
            ) ?: return null
            handle.attach(createdGatt)
            return handle to devName
        }

        override fun logWarn(message: String) { Log.w(TAG, message) }

        @SuppressLint("MissingPermission")
        private fun findBondedObdDevice(): Pair<BluetoothDevice, String>? {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                ) {
                    if (!loggedMissingBtPermission) {
                        loggedMissingBtPermission = true
                        logWarn("OBD BLE missing BLUETOOTH_CONNECT permission on API 31+")
                    }
                    return null
                }
                loggedMissingBtPermission = false
                val adapter: BluetoothAdapter? = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                val bonded = if (adapter != null && adapter.isEnabled) adapter.bondedDevices else null
                val candidates = bonded?.mapNotNull { dev ->
                    val matched = Elm327Protocol.matchObdDeviceName(try { dev.name } catch (_: Exception) { null })
                        ?: return@mapNotNull null
                    val addr = try { dev.address.orEmpty() } catch (_: Exception) { "" }
                    val rank = when (try { dev.type } catch (_: Exception) { BluetoothDevice.DEVICE_TYPE_UNKNOWN }) {
                        BluetoothDevice.DEVICE_TYPE_LE -> 0
                        BluetoothDevice.DEVICE_TYPE_DUAL -> 1
                        BluetoothDevice.DEVICE_TYPE_UNKNOWN -> 2
                        else -> 3
                    }
                    ObdBondedCandidate(dev, matched, addr, rank)
                }.orEmpty()
                val ranked = rankObdBondedCandidates(candidates)
                if (ranked.isEmpty()) {
                    candidateCursor = 0
                    null
                } else {
                    val picked = ranked[candidateCursor % ranked.size]
                    candidateCursor = (candidateCursor + 1) and 0x7FFF_FFFF
                    picked.device to picked.displayName
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private class AndroidGattHandle(
        private val postEvent: (() -> Unit) -> Unit,
        private val callbacks: ObdGattCallbacks
    ) : ObdGattHandle {
        @Volatile private var closed: Boolean = false
        @Volatile private var gatt: BluetoothGatt? = null
        @Volatile private var notifyChar: BluetoothGattCharacteristic? = null
        @Volatile private var writeChar: BluetoothGattCharacteristic? = null
        private val charValueLock = Any()

        fun attach(bluetoothGatt: BluetoothGatt) { gatt = bluetoothGatt }

        val androidCallback: BluetoothGattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (!closed) postEvent { callbacks.onConnectionStateChange(this@AndroidGattHandle, status, newState) }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (!closed) postEvent { callbacks.onServicesDiscovered(this@AndroidGattHandle, status) }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (closed || descriptor.uuid != CCCD_UUID_OBJ || descriptor.characteristic !== notifyChar) return
                postEvent { callbacks.onDescriptorWrite(this@AndroidGattHandle, status) }
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (closed || characteristic !== writeChar) return
                postEvent { callbacks.onCharacteristicWrite(this@AndroidGattHandle, status) }
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                if (closed || characteristic !== notifyChar || value.isEmpty()) return
                val bounded = sliceTrailingRxBytes(value)
                postEvent { callbacks.onCharacteristicChanged(this@AndroidGattHandle, bounded) }
            }

            @Deprecated("Required for API 26-32 BLE GATT notifications")
            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (closed || Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || characteristic !== notifyChar) return
                val bounded = synchronized(charValueLock) {
                    @Suppress("DEPRECATION")
                    val raw = characteristic.value
                    if (raw == null || raw.isEmpty()) null else sliceTrailingRxBytes(raw)
                } ?: return
                postEvent { callbacks.onCharacteristicChanged(this@AndroidGattHandle, bounded) }
            }
        }

        @SuppressLint("MissingPermission")
        override fun discoverServices(): Boolean = gatt?.discoverServices() ?: false

        override fun resolveUart(): Boolean {
            val services = gatt?.services?.toList() ?: return false
            for (p in Elm327Protocol.KNOWN_BLE_PROFILES) {
                val svc = services.firstOrNull { it.uuid.toString().equals(p.serviceUuid, ignoreCase = true) } ?: continue
                if (bindUart(svc.characteristics?.toList().orEmpty(), p.notifyCharUuid, p.writeCharUuid)) return true
            }
            return services.any { svc ->
                !Elm327Protocol.isStandardBluetoothSigService(svc.uuid.toString().lowercase(Locale.ROOT)) &&
                    bindUart(svc.characteristics?.toList().orEmpty(), null, null)
            }
        }

        private fun bindUart(chars: List<BluetoothGattCharacteristic>, notifyUuid: String?, writeUuid: String?): Boolean {
            val notify = pickChar(chars, notifyUuid, ::isNotifiable) ?: return false
            val write = pickChar(chars, writeUuid, ::isWritable) ?: return false
            notifyChar = notify
            writeChar = write
            return true
        }

        @SuppressLint("MissingPermission")
        override fun enableNotifications(): NotifyEnableResult {
            val g = gatt ?: return NotifyEnableResult.FAILED
            val char = notifyChar ?: return NotifyEnableResult.FAILED
            if (!runSafelyBoolean { g.setCharacteristicNotification(char, true) }) return NotifyEnableResult.FAILED
            val cccd = char.getDescriptor(CCCD_UUID_OBJ) ?: return NotifyEnableResult.NO_CCCD
            val enableValue = if ((char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }
            val writeOk = runSafelyBoolean {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, enableValue) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = enableValue
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }
            return if (writeOk) NotifyEnableResult.WRITE_STARTED else NotifyEnableResult.FAILED
        }

        @SuppressLint("MissingPermission")
        override fun writeCommand(bytes: ByteArray): Boolean {
            val g = gatt ?: return false
            val targetChar = writeChar ?: return false
            val writeType = if ((targetChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            return when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                    g.writeCharacteristic(targetChar, bytes, writeType) == BluetoothStatusCodes.SUCCESS
                targetChar === notifyChar ->
                    synchronized(charValueLock) { writeCharLegacy(g, targetChar, bytes, writeType) }
                else -> writeCharLegacy(g, targetChar, bytes, writeType)
            }
        }

        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        private fun writeCharLegacy(g: BluetoothGatt, c: BluetoothGattCharacteristic, bytes: ByteArray, writeType: Int): Boolean {
            c.value = bytes
            c.writeType = writeType
            return g.writeCharacteristic(c)
        }

        @SuppressLint("MissingPermission")
        override fun close() {
            closed = true
            val existing = gatt
            gatt = null
            notifyChar = null
            writeChar = null
            if (existing != null) {
                runSafely { existing.disconnect() }
                runSafely { existing.close() }
            }
        }

        private fun pickChar(
            chars: List<BluetoothGattCharacteristic>,
            preferredUuid: String?,
            predicate: (BluetoothGattCharacteristic) -> Boolean
        ): BluetoothGattCharacteristic? = chars.firstOrNull { c ->
            preferredUuid != null && c.uuid.toString().equals(preferredUuid, ignoreCase = true) && predicate(c)
        } ?: chars.firstOrNull(predicate)

        private fun isNotifiable(c: BluetoothGattCharacteristic): Boolean =
            (c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0

        private fun isWritable(c: BluetoothGattCharacteristic): Boolean =
            (c.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
    }
}
