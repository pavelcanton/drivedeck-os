package tools.hulauncher.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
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
import java.util.Locale
import java.util.UUID

/**
 * Single-threaded GATT-actor BLE ELM327 mini-poller (opt-in, zero threads or Bluetooth calls
 * while disabled; verified on Chevrolet Lacetti J200 KWP2000 / YT5760B).
 * - Connects directly to already-bonded BLE OBD adapters (e.g. `AA:BB:CC:DD:EE:FF [LE] OBD BLE`)
 *   without active LE scanning (zero interference with `BTSuite`).
 * - Passes `handler = null` to `connectGatt(...)` so API 26-29 `onCharacteristicChanged` snapshots
 *   `characteristic.value?.copyOf()` synchronously on Binder BEFORE the next BLE packet overwrites
 *   `mValue`, then posts the immutable `ByteArray` (and all other GATT callbacks) to `workerHandler`
 *   so all GATT operations serialize on a single actor thread.
 * - Uses monotonic [intentSeq] + token-scoped [workToken] timers so rapid control transitions
 *   (`yield -> resume`, `off -> on`) never cancel newer transitions or emit stale states.
 */
class ObdBleManager(
    context: Context,
    initialEnabled: Boolean = false
) {
    private val appContext: Context = context.applicationContext
    private val controlLock = Any()
    private val workToken = Any()

    private val _state = MutableStateFlow(
        ObdLiveState(
            enabled = initialEnabled,
            status = if (initialEnabled) ObdConnectionStatus.SEARCHING else ObdConnectionStatus.DISABLED
        )
    )
    val state: StateFlow<ObdLiveState> = _state.asStateFlow()

    // Control intent & _state emissions guarded by controlLock; all GATT objects touched strictly on workerThread
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var desiredEnabled: Boolean = initialEnabled
    private var pausedForExternalApp: Boolean = false
    private var closed: Boolean = false
    private var intentSeq: Long = 0L
    private var desiredRequestedPids: Set<ObdPid> = ObdPid.DEFAULT_DEMANDED

    // Actor-thread-only GATT state
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var activeIntentSeq: Long = 0L
    private var connectionGen: Int = 0
    private var reconnectAttempt: Int = 0
    private var awaitingCccdWrite: Boolean = false
    private val session = Elm327SessionMachine()

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            postToWorker { handleConnectionStateChangeOnWorker(g, status, newState) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            postToWorker { handleServicesDiscoveredOnWorker(g, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            postToWorker { handleDescriptorWriteOnWorker(g, status) }
        }

        @Deprecated("Required for API 26-29 BLE GATT notifications")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            // Snapshot value synchronously on Binder thread before the next BLE notification mutates mValue
            @Suppress("DEPRECATION")
            val snapshot = characteristic.value?.copyOf() ?: return
            postToWorker { handleCharacteristicChangedOnWorker(g, snapshot) }
        }
    }

    init {
        if (initialEnabled) {
            val seq = synchronized(controlLock) { intentSeq }
            postControl { reconcileIntentOnWorker(seq, connectDelayMs = COLD_BOOT_CONNECT_DELAY_MS) }
        }
    }

    fun setEnabled(enable: Boolean) {
        val seq = synchronized(controlLock) {
            if (closed || desiredEnabled == enable) return
            desiredEnabled = enable
            pausedForExternalApp = false
            val nextSeq = ++intentSeq
            if (enable) {
                emitStateLocked(ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING))
            }
            nextSeq
        }
        postControl { reconcileIntentOnWorker(seq, connectDelayMs = 250L) }
    }

    /**
     * Updates optional Mode 01 PIDs demanded by visible widgets without disconnecting GATT or
     * spawning a worker thread while OBD polling is disabled.
     */
    fun setRequestedPids(pids: Set<ObdPid>) {
        val normalized = pids.filterTo(LinkedHashSet()) { it != ObdPid.COOLANT_TEMP }.toSet()
        val handler = synchronized(controlLock) {
            if (closed || desiredRequestedPids == normalized) return
            desiredRequestedPids = normalized
            workerHandler
        }
        handler?.post { applyRequestedPidsOnWorker() }
    }

    /** Immediately releases BLE GATT so Car Scanner Pro gets exclusive adapter access. */
    fun yieldForExternalScanner() {
        val seq = synchronized(controlLock) {
            if (closed || !desiredEnabled) return
            pausedForExternalApp = true
            ++intentSeq
        }
        postControl { reconcileIntentOnWorker(seq, connectDelayMs = 0L) }
    }

    /** Resumes BLE polling after returning from Car Scanner Pro (or if Car Scanner failed to launch). */
    fun onLauncherResumed() {
        val seq = synchronized(controlLock) {
            if (closed || !desiredEnabled || !pausedForExternalApp) return
            pausedForExternalApp = false
            val nextSeq = ++intentSeq
            emitStateLocked(_state.value.copy(enabled = true, status = ObdConnectionStatus.SEARCHING))
            nextSeq
        }
        postControl { reconcileIntentOnWorker(seq, connectDelayMs = RESUME_RECONNECT_DELAY_MS) }
    }

    fun close() {
        val handler: Handler?
        val thread: HandlerThread?
        synchronized(controlLock) {
            if (closed) return
            closed = true
            desiredEnabled = false
            pausedForExternalApp = false
            ++intentSeq
            handler = workerHandler
            thread = workerThread
            workerHandler = null
            workerThread = null
            emitStateLocked(ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED))
        }
        if (handler != null && thread != null) {
            handler.removeCallbacksAndMessages(null)
            handler.post {
                connectionGen++
                closeGattOnWorker()
                runCatching { thread.quitSafely() }
            }
        }
    }

    private fun isIntentActive(expectedSeq: Long): Boolean = synchronized(controlLock) {
        !closed && intentSeq == expectedSeq && desiredEnabled && !pausedForExternalApp
    }

    private fun emitStateLocked(next: ObdLiveState) {
        if (_state.value != next) {
            _state.value = next
        }
    }

    private fun emitStateIfIntentMatches(expectedSeq: Long, transform: (ObdLiveState) -> ObdLiveState) {
        synchronized(controlLock) {
            if (closed || intentSeq != expectedSeq) return
            emitStateLocked(transform(_state.value))
        }
    }

    private fun postControl(block: () -> Unit) {
        val handler = synchronized(controlLock) {
            if (closed) return
            workerHandler ?: run {
                val t = HandlerThread("LacettiObdBle").apply { start() }
                val h = Handler(t.looper)
                workerThread = t
                workerHandler = h
                h
            }
        }
        handler.post(block)
    }

    private fun currentWorkerHandler(): Handler? = synchronized(controlLock) { workerHandler }

    /** Posts an untagged callback onto the actor thread so [cancelPendingWork] never drops GATT events. */
    private fun postToWorker(block: () -> Unit) {
        currentWorkerHandler()?.post(block)
    }

    /** Schedules GATT-only timers tagged with [workToken] so cancelling timers never drops control or RX events. */
    private fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
        val handler = currentWorkerHandler() ?: return
        val msg = Message.obtain(handler, block).apply { obj = workToken }
        handler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
    }

    private fun cancelPendingWork() {
        currentWorkerHandler()?.removeCallbacksAndMessages(workToken)
    }

    private fun applyRequestedPidsOnWorker() {
        val target = synchronized(controlLock) {
            if (closed) return
            desiredRequestedPids
        }
        val removed = session.setDemandedPids(target)
        if (removed.isNotEmpty()) {
            synchronized(controlLock) {
                if (!closed) {
                    emitStateLocked(_state.value.applyClearedPids(clearedPids = removed))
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
        cancelPendingWork()
        closeGattOnWorker()
        applyRequestedPidsOnWorker()

        when {
            !enabled -> {
                reconnectAttempt = 0
                emitStateIfIntentMatches(seq) {
                    ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED)
                }
            }
            paused -> {
                emitStateIfIntentMatches(seq) {
                    ObdLiveState(enabled = true, status = ObdConnectionStatus.PAUSED_FOR_APP)
                }
            }
            else -> {
                reconnectAttempt = 0
                val gen = connectionGen
                postWorkDelayed(connectDelayMs) {
                    if (gen == connectionGen && isIntentActive(seq)) {
                        connectIfWantedOnWorker(seq)
                    }
                }
            }
        }
    }

    private fun scheduleRetryOnWorker(seq: Long, status: ObdConnectionStatus) {
        if (!isIntentActive(seq)) return
        val delayMs = when (reconnectAttempt) {
            0 -> RETRY_DELAY_SHORT_MS
            1 -> RETRY_DELAY_MED_MS
            else -> RETRY_DELAY_LONG_MS
        }
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(3)
        // Clear stale readings on unexpected disconnect so driver never sees frozen engine telemetry
        emitStateIfIntentMatches(seq) { cur ->
            ObdLiveState(
                enabled = true,
                status = status,
                deviceName = cur.deviceName
            )
        }
        val gen = ++connectionGen
        cancelPendingWork()
        postWorkDelayed(delayMs) {
            if (gen == connectionGen && isIntentActive(seq)) {
                connectIfWantedOnWorker(seq)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectIfWantedOnWorker(seq: Long) {
        if (!isIntentActive(seq)) return
        activeIntentSeq = seq
        closeGattOnWorker()
        val found = findBondedObdDevice()
        if (found == null) {
            scheduleRetryOnWorker(seq, ObdConnectionStatus.UNAVAILABLE)
            return
        }
        val (candidate, devName) = found
        emitStateIfIntentMatches(seq) {
            ObdLiveState(
                enabled = true,
                status = ObdConnectionStatus.CONNECTING,
                deviceName = devName
            )
        }
        val gen = ++connectionGen
        try {
            // Pass handler = null so Binder delivers onCharacteristicChanged synchronously for safe copyOf(),
            // avoiding Android 8-12 mValue overwrite races on multi-packet ELM327 BLE responses.
            val createdGatt = candidate.connectGatt(
                appContext,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK,
                null
            )
            if (createdGatt == null) {
                scheduleRetryOnWorker(seq, ObdConnectionStatus.UNAVAILABLE)
                return
            }
            gatt = createdGatt
            postWorkDelayed(CONNECT_TIMEOUT_MS) {
                if (gen == connectionGen && isIntentActive(seq) && _state.value.status == ObdConnectionStatus.CONNECTING) {
                    closeGattOnWorker()
                    scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "OBD BLE connect failed: ${e.javaClass.simpleName}")
            closeGattOnWorker()
            scheduleRetryOnWorker(seq, ObdConnectionStatus.UNAVAILABLE)
        }
    }

    @SuppressLint("MissingPermission")
    private fun findBondedObdDevice(): Pair<BluetoothDevice, String>? {
        return try {
            val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter = bm?.adapter ?: return null
            if (!adapter.isEnabled) return null
            val bonded = adapter.bondedDevices ?: return null
            val matches = bonded.mapNotNull { dev ->
                val cleanName = Elm327Protocol.matchObdDeviceName(runCatching { dev.name }.getOrNull())
                if (cleanName != null) dev to cleanName else null
            }
            matches.firstOrNull { it.first.type == BluetoothDevice.DEVICE_TYPE_LE }
                ?: matches.firstOrNull { it.first.type == BluetoothDevice.DEVICE_TYPE_DUAL }
                ?: matches.firstOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleConnectionStateChangeOnWorker(g: BluetoothGatt, status: Int, newState: Int) {
        val seq = activeIntentSeq
        if (g !== gatt || !isIntentActive(seq)) return
        if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
            reconnectAttempt = 0
            cancelPendingWork()
            val gen = connectionGen
            val started = runCatching { g.discoverServices() }.getOrDefault(false)
            if (!started) {
                Log.w(TAG, "OBD BLE discoverServices() returned false")
                closeGattOnWorker()
                scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
            } else {
                postWorkDelayed(SERVICE_DISCOVERY_TIMEOUT_MS) {
                    if (gen == connectionGen && isIntentActive(seq) && _state.value.status == ObdConnectionStatus.CONNECTING) {
                        Log.w(TAG, "OBD BLE service discovery timed out")
                        closeGattOnWorker()
                        scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
                    }
                }
            }
        } else {
            closeGattOnWorker()
            scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleServicesDiscoveredOnWorker(g: BluetoothGatt, status: Int) {
        val seq = activeIntentSeq
        if (g !== gatt || !isIntentActive(seq)) return
        cancelPendingWork()
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "OBD BLE service discovery failed (status=$status)")
            closeGattOnWorker()
            scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
            return
        }
        val pair = resolveUartCharacteristics(g)
        if (pair == null) {
            Log.w(TAG, "OBD BLE UART characteristics not found")
            closeGattOnWorker()
            scheduleRetryOnWorker(seq, ObdConnectionStatus.UNAVAILABLE)
            return
        }
        writeChar = pair.second
        session.reset()
        applyRequestedPidsOnWorker()
        val gen = connectionGen
        when (enableNotificationsOnWorker(g, pair.first)) {
            NotifyEnableResult.WRITE_STARTED -> {
                awaitingCccdWrite = true
                // Fallback kick in case a non-compliant BLE clone drops onDescriptorWrite
                postWorkDelayed(CCCD_WRITE_TIMEOUT_MS) {
                    if (gen == connectionGen && awaitingCccdWrite && isIntentActive(seq)) {
                        awaitingCccdWrite = false
                        sendNextCommandOnWorker(seq, gen)
                    }
                }
            }
            NotifyEnableResult.NO_CCCD -> {
                postWorkDelayed(POST_DISCOVERY_DELAY_MS) {
                    if (gen == connectionGen && isIntentActive(seq)) sendNextCommandOnWorker(seq, gen)
                }
            }
            NotifyEnableResult.FAILED -> {
                Log.w(TAG, "OBD BLE notification enable failed")
                closeGattOnWorker()
                scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
            }
        }
    }

    private fun handleDescriptorWriteOnWorker(g: BluetoothGatt, status: Int) {
        val seq = activeIntentSeq
        if (g !== gatt || !isIntentActive(seq)) return
        if (!awaitingCccdWrite) return
        awaitingCccdWrite = false
        cancelPendingWork()
        val gen = connectionGen
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "OBD BLE CCCD descriptor write failed (status=$status)")
            closeGattOnWorker()
            scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
            return
        }
        postWorkDelayed(POST_DISCOVERY_DELAY_MS) {
            if (gen == connectionGen && isIntentActive(seq)) sendNextCommandOnWorker(seq, gen)
        }
    }

    private fun handleCharacteristicChangedOnWorker(g: BluetoothGatt, rawBytes: ByteArray) {
        val seq = activeIntentSeq
        if (g !== gatt || !isIntentActive(seq)) return
        when (val event = session.onIncomingBytes(rawBytes)) {
            Elm327SessionMachine.IncomingEvent.Ignored -> return
            is Elm327SessionMachine.IncomingEvent.ExtendTimeout -> {
                scheduleCommandTimeoutOnWorker(seq, connectionGen, event.command, event.timeoutMs)
                return
            }
            is Elm327SessionMachine.IncomingEvent.Completed -> {
                val outcome = event.outcome
                cancelPendingWork()
                emitStateIfIntentMatches(seq) { cur -> cur.applyFrameOutcome(outcome) }
                val gen = connectionGen
                postWorkDelayed(outcome.nextDelayMs) {
                    if (gen == connectionGen && isIntentActive(seq)) sendNextCommandOnWorker(seq, gen)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendNextCommandOnWorker(seq: Long, expectedGen: Int) {
        if (!isIntentActive(seq) || expectedGen != connectionGen) return
        val targetGatt = gatt ?: return
        val targetChar = writeChar ?: return
        val req = session.nextRequest()
        try {
            @Suppress("DEPRECATION")
            targetChar.value = "${req.command}\r".toByteArray(Charsets.US_ASCII)
            targetChar.writeType = if (
                (targetChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            ) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            @Suppress("DEPRECATION")
            val ok = targetGatt.writeCharacteristic(targetChar)
            if (!ok) {
                Log.w(TAG, "OBD BLE writeCharacteristic returned false for ${req.command}")
                closeGattOnWorker()
                scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
                return
            }
            scheduleCommandTimeoutOnWorker(seq, expectedGen, req.command, req.timeoutMs)
        } catch (e: Throwable) {
            Log.w(TAG, "OBD BLE writeCharacteristic threw ${e.javaClass.simpleName}")
            closeGattOnWorker()
            scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
        }
    }

    private fun scheduleCommandTimeoutOnWorker(
        seq: Long,
        expectedGen: Int,
        cmd: String,
        timeoutMs: Long
    ) {
        cancelPendingWork()
        postWorkDelayed(timeoutMs) {
            if (expectedGen != connectionGen || !isIntentActive(seq)) return@postWorkDelayed
            val timeoutOutcome = session.onCommandTimeout(cmd) ?: return@postWorkDelayed
            emitStateIfIntentMatches(seq) { cur ->
                cur.applyClearedPids(
                    clearedPids = timeoutOutcome.clearedPids,
                    clearBatteryVolts = timeoutOutcome.clearBatteryVolts,
                    nextUnsupportedPids = timeoutOutcome.unsupportedPids
                )
            }
            if (timeoutOutcome.needsReconnect) {
                Log.w(TAG, "OBD BLE unresponsive after ${Elm327SessionMachine.MAX_CONSECUTIVE_TIMEOUTS} timeouts; reconnecting")
                closeGattOnWorker()
                scheduleRetryOnWorker(seq, ObdConnectionStatus.SEARCHING)
                return@postWorkDelayed
            }
            postWorkDelayed(timeoutOutcome.nextDelayMs) {
                if (expectedGen == connectionGen && isIntentActive(seq)) sendNextCommandOnWorker(seq, expectedGen)
            }
        }
    }

    private fun resolveUartCharacteristics(
        g: BluetoothGatt
    ): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        val services = g.services ?: return null
        for (profile in Elm327Protocol.KNOWN_BLE_PROFILES) {
            val svc = services.firstOrNull { it.uuid.toString().equals(profile.serviceUuid, ignoreCase = true) }
                ?: continue
            val notify = svc.characteristics.firstOrNull { c ->
                profile.notifyCharUuid != null &&
                    c.uuid.toString().equals(profile.notifyCharUuid, ignoreCase = true) &&
                    isNotifiable(c)
            } ?: svc.characteristics.firstOrNull { isNotifiable(it) }
            val write = svc.characteristics.firstOrNull { c ->
                profile.writeCharUuid != null &&
                    c.uuid.toString().equals(profile.writeCharUuid, ignoreCase = true) &&
                    isWritable(c)
            } ?: svc.characteristics.firstOrNull { isWritable(it) }
            if (notify != null && write != null) return notify to write
        }
        // Generic fallback for unknown ELM327 BLE clones, explicitly skipping standard Bluetooth SIG services
        for (svc in services) {
            val uuidLower = svc.uuid.toString().lowercase(Locale.ROOT)
            if (Elm327Protocol.isStandardBluetoothSigService(uuidLower)) continue
            val notify = svc.characteristics.firstOrNull { isNotifiable(it) }
            val write = svc.characteristics.firstOrNull { isWritable(it) }
            if (notify != null && write != null) return notify to write
        }
        return null
    }

    private enum class NotifyEnableResult {
        WRITE_STARTED,
        NO_CCCD,
        FAILED
    }

    @SuppressLint("MissingPermission")
    private fun enableNotificationsOnWorker(g: BluetoothGatt, char: BluetoothGattCharacteristic): NotifyEnableResult {
        val localOk = runCatching { g.setCharacteristicNotification(char, true) }.getOrDefault(false)
        if (!localOk) return NotifyEnableResult.FAILED
        val cccd = char.getDescriptor(UUID.fromString(Elm327Protocol.CCCD_UUID))
            ?: return NotifyEnableResult.NO_CCCD
        val hasNotify = (char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
        @Suppress("DEPRECATION")
        cccd.value = if (hasNotify) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        @Suppress("DEPRECATION")
        val writeOk = runCatching { g.writeDescriptor(cccd) }.getOrDefault(false)
        return if (writeOk) NotifyEnableResult.WRITE_STARTED else NotifyEnableResult.FAILED
    }

    private fun isNotifiable(c: BluetoothGattCharacteristic): Boolean =
        (c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0

    private fun isWritable(c: BluetoothGattCharacteristic): Boolean =
        (c.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0

    @SuppressLint("MissingPermission")
    private fun closeGattOnWorker() {
        val existing = gatt
        gatt = null
        writeChar = null
        awaitingCccdWrite = false
        session.reset()
        if (existing != null) {
            runCatching { existing.disconnect() }
            runCatching { existing.close() }
        }
    }

    companion object {
        private const val TAG = "ObdBleManager"
        private const val COLD_BOOT_CONNECT_DELAY_MS = 4_000L
        private const val RESUME_RECONNECT_DELAY_MS = 1_500L
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val SERVICE_DISCOVERY_TIMEOUT_MS = 10_000L
        private const val CCCD_WRITE_TIMEOUT_MS = 1_500L
        private const val POST_DISCOVERY_DELAY_MS = 150L
        private const val RETRY_DELAY_SHORT_MS = 5_000L
        private const val RETRY_DELAY_MED_MS = 15_000L
        private const val RETRY_DELAY_LONG_MS = 30_000L
    }
}
