package tools.hulauncher.service

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tools.hulauncher.automotive.ObdDtcCatalog
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.domain.ObdPid
import java.util.EnumSet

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

    // Actor-thread-only GATT state (connectionGen is @Volatile for lock-free generation binding)
    private var activeHandle: ObdGattHandle? = null
    private var activeIntentSeq: Long = 0L
    @Volatile
    private var connectionGen: Int = 0
    private var reconnectAttempt: Int = 0
    private var gattPhase: GattPhase = GattPhase.IDLE
    private var discoverySettlePending: Boolean = false
    private var cccdFallbackFired: Boolean = false
    private var writeInFlight: Boolean = false
    private var pendingSendAfterWrite: Boolean = false
    private var unackedFallbackWrite: Boolean = false
    private var absorbedStaleAck: Boolean = false
    private var zeroAckMode: Boolean = false
    private var dtcScanPending: Boolean = false
    private var dtcScanRequestGen: Int = -1
    private var dtcScanInFlight: Boolean = false
    private var dtcTimeoutExtended: Boolean = false
    private val dtcRxBuffer = StringBuilder(256)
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
        runtime.setBluetoothStateListener { btOn -> onBluetoothStateChanged(btOn) }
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

    /**
     * Queues a strictly read-only OBD-II Mode `03` DTC scan on the GATT actor thread.
     * NEVER emits Mode `04` clear commands. Safe no-op while OBD is disabled/disconnected.
     */
    fun requestReadOnlyDtcScan() {
        val (seq, reqGen) = synchronized(controlLock) {
            val cur = _state.value
            if (closed || !desiredEnabled || pausedForExternalApp) return
            if (cur.status != ObdConnectionStatus.CONNECTED || cur.dtcScanInProgress) return
            emitStateLocked(cur.copy(dtcScanInProgress = true, dtcScanError = null))
            intentSeq to connectionGen
        }
        runtime.postIfStarted {
            if (!isIntentActive(seq) || reqGen != connectionGen) return@postIfStarted
            if (gattPhase != GattPhase.READY) {
                if (!dtcScanPending && !dtcScanInFlight) {
                    emitStateIfIntentMatches(seq) { cur ->
                        if (cur.dtcScanInProgress) cur.copy(dtcScanInProgress = false) else cur
                    }
                }
                return@postIfStarted
            }
            dtcScanRequestGen = reqGen
            dtcScanPending = true
        }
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

    /** Resumes BLE polling after returning from Car Scanner Pro, or nudges retry backoff after ACC wake. */
    fun onLauncherResumed() {
        val (seq, wasPaused) = synchronized(controlLock) {
            if (closed || !desiredEnabled) return
            if (pausedForExternalApp) {
                pausedForExternalApp = false
                val nextSeq = ++intentSeq
                emitStateLocked(ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING))
                nextSeq to true
            } else {
                intentSeq to false
            }
        }
        if (wasPaused) {
            runtime.postControl { reconcileIntentOnWorker(seq, connectDelayMs = RESUME_RECONNECT_DELAY_MS) }
        } else {
            runtime.postIfStarted { wakeIfIdleOnWorker(seq) }
        }
    }

    /** Nudges BLE reconnect immediately after ACC deep-sleep wake when stuck in retry backoff. */
    internal fun onSystemWake() {
        val seq = synchronized(controlLock) {
            if (closed || !desiredEnabled || pausedForExternalApp) return
            intentSeq
        }
        runtime.postIfStarted { wakeIfIdleOnWorker(seq) }
    }

    /** Handles Android Bluetooth adapter OFF/ON transitions cleanly on the actor thread. */
    internal fun onBluetoothStateChanged(btOn: Boolean) {
        val seq = synchronized(controlLock) {
            if (closed || !desiredEnabled || pausedForExternalApp) return
            intentSeq
        }
        runtime.postIfStarted {
            if (!isIntentActive(seq)) return@postIfStarted
            if (!btOn) {
                if (activeHandle != null || gattPhase != GattPhase.IDLE) {
                    failAndRetryOnWorker(
                        seq, ObdConnectionStatus.UNAVAILABLE, "Bluetooth turned off; closing OBD GATT",
                        clearDeviceName = true, diagReason = ObdDiagReason.BT_OFF
                    )
                } else {
                    connectionGen++
                    runtime.cancelPendingWork()
                    reconnectAttempt = 1
                    emitStateIfIntentMatches(seq) { cur ->
                        ObdLiveState(
                            enabled = true,
                            status = ObdConnectionStatus.UNAVAILABLE,
                            deviceName = "",
                            diagReason = ObdDiagReason.BT_OFF,
                            bondedMatchCount = cur.bondedMatchCount
                        )
                    }
                }
            } else {
                wakeIfIdleOnWorker(seq)
            }
        }
    }

    private fun wakeIfIdleOnWorker(seq: Long) {
        if (!isIntentActive(seq) || gattPhase != GattPhase.IDLE || activeHandle != null || reconnectAttempt <= 0) return
        reconnectAttempt = 0
        val gen = ++connectionGen
        runtime.cancelPendingWork()
        emitStateIfIntentMatches(seq) { cur ->
            if (cur.status == ObdConnectionStatus.SEARCHING) cur
            else ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING)
        }
        if (gen == connectionGen && isIntentActive(seq)) {
            connectIfWantedOnWorker(seq)
        }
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

    private fun scheduleRetryOnWorker(
        seq: Long,
        status: ObdConnectionStatus,
        clearDeviceName: Boolean = false,
        diagReason: ObdDiagReason = ObdDiagReason.NONE,
        lastGattStatus: Int = 0,
        bondedMatchCount: Int? = null,
        dtcScanError: String? = null
    ) {
        if (!isIntentActive(seq)) return
        val delayMs = when (reconnectAttempt) {
            0 -> RETRY_DELAY_SHORT_MS
            1 -> RETRY_DELAY_MED_MS
            else -> RETRY_DELAY_LONG_MS
        }
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(3)
        // Clear stale readings on unexpected disconnect so driver never sees frozen engine telemetry
        emitStateIfIntentMatches(seq) { cur ->
            val effectiveErr = dtcScanError ?: cur.dtcScanError
            ObdLiveState(
                enabled = true,
                status = status,
                deviceName = if (clearDeviceName) "" else cur.deviceName,
                diagReason = diagReason,
                lastGattStatus = lastGattStatus,
                bondedMatchCount = bondedMatchCount ?: cur.bondedMatchCount,
                dtcEntries = cur.dtcEntries,
                lastDtcScanEpochMs = if (cur.milOn == true || effectiveErr != null) 0L else cur.lastDtcScanEpochMs,
                dtcScanError = effectiveErr
            )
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
        clearDeviceName: Boolean = false,
        diagReason: ObdDiagReason = ObdDiagReason.NONE,
        lastGattStatus: Int = 0,
        bondedMatchCount: Int? = null,
        dtcScanError: String? = null
    ) {
        if (warnMsg != null) runtime.logWarn(warnMsg)
        val scanWasActive = dtcScanInFlight || dtcScanPending
        val resolvedErr = dtcScanError ?: if (scanWasActive) formatDtcScanAbortError(diagReason, lastGattStatus) else null
        closeGattOnWorker()
        scheduleRetryOnWorker(seq, status, clearDeviceName, diagReason, lastGattStatus, bondedMatchCount, resolvedErr)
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
        } catch (se: SecurityException) {
            failAndRetryOnWorker(
                seq, ObdConnectionStatus.UNAVAILABLE, "OBD BLE permission denied: ${se.javaClass.simpleName}",
                clearDeviceName = true, diagReason = ObdDiagReason.NO_PERMISSION
            )
            return
        } catch (e: Exception) {
            failAndRetryOnWorker(
                seq, ObdConnectionStatus.UNAVAILABLE, "OBD BLE connect failed: ${e.javaClass.simpleName}",
                clearDeviceName = true, diagReason = ObdDiagReason.GATT_CONNECT_FAILED
            )
            return
        }
        if (connected == null) {
            val diag = runtime.lastProbeDiagnostics()
            scheduleRetryOnWorker(
                seq, ObdConnectionStatus.UNAVAILABLE, clearDeviceName = true,
                diagReason = diag.diagReason, bondedMatchCount = diag.bondedMatchCount
            )
            return
        }
        val (handle, devName) = connected
        if (!isIntentActive(seq)) {
            runSafely { handle.close() }
            return
        }
        val matchCount = runtime.lastProbeDiagnostics().bondedMatchCount
        emitStateIfIntentMatches(seq) { cur ->
            ObdLiveState(
                enabled = true, status = ObdConnectionStatus.CONNECTING, deviceName = devName,
                diagReason = ObdDiagReason.NONE, bondedMatchCount = matchCount,
                dtcEntries = cur.dtcEntries,
                lastDtcScanEpochMs = if (cur.milOn == true || cur.dtcScanError != null) 0L else cur.lastDtcScanEpochMs,
                dtcScanError = cur.dtcScanError
            )
        }
        val gen = ++connectionGen
        activeHandle = handle
        gattPhase = GattPhase.CONNECTING
        runtime.postWorkDelayed(CONNECT_TIMEOUT_MS) {
            if (gen == connectionGen && gattPhase == GattPhase.CONNECTING && isIntentActive(seq)) {
                failAndRetryOnWorker(seq, diagReason = ObdDiagReason.GATT_CONNECT_FAILED)
            }
        }
    }

    private fun handleConnectionStateChangeOnWorker(handle: ObdGattHandle, status: Int, newState: Int) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || !isIntentActive(seq)) return
        if (status == GATT_SUCCESS && newState == STATE_CONNECTING) return
        if (status == GATT_SUCCESS && newState == STATE_CONNECTED) {
            if (gattPhase != GattPhase.CONNECTING || discoverySettlePending) return
            runtime.cancelPendingWork()
            val gen = connectionGen
            val settleDelayMs = runtime.postConnectDiscoveryDelayMs
            if (settleDelayMs > 0L) {
                discoverySettlePending = true
                runtime.postWorkDelayed(settleDelayMs) {
                    if (gen == connectionGen && handle === activeHandle && gattPhase == GattPhase.CONNECTING && isIntentActive(seq)) {
                        discoverySettlePending = false
                        startServiceDiscoveryOnWorker(handle, seq, gen)
                    }
                }
            } else {
                startServiceDiscoveryOnWorker(handle, seq, gen)
            }
        } else {
            val reason = if (status != GATT_SUCCESS) ObdDiagReason.GATT_CONNECT_FAILED else ObdDiagReason.NONE
            failAndRetryOnWorker(seq, diagReason = reason, lastGattStatus = status)
        }
    }

    private fun startServiceDiscoveryOnWorker(handle: ObdGattHandle, seq: Long, gen: Int) {
        discoverySettlePending = false
        gattPhase = GattPhase.DISCOVERING_SERVICES
        if (!runSafelyBoolean { handle.discoverServices() }) {
            failAndRetryOnWorker(seq, warnMsg = "OBD BLE discoverServices() returned false", diagReason = ObdDiagReason.GATT_CONNECT_FAILED)
        } else {
            runtime.postWorkDelayed(SERVICE_DISCOVERY_TIMEOUT_MS) {
                if (gen == connectionGen && gattPhase == GattPhase.DISCOVERING_SERVICES && isIntentActive(seq)) {
                    failAndRetryOnWorker(seq, warnMsg = "OBD BLE service discovery timed out", diagReason = ObdDiagReason.INIT_TIMEOUT)
                }
            }
        }
    }

    private fun handleServicesDiscoveredOnWorker(handle: ObdGattHandle, status: Int) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || !isIntentActive(seq) || gattPhase != GattPhase.DISCOVERING_SERVICES) return
        runtime.cancelPendingWork()
        if (status != GATT_SUCCESS) {
            failAndRetryOnWorker(
                seq, warnMsg = "OBD BLE service discovery failed (status=$status)",
                diagReason = ObdDiagReason.GATT_CONNECT_FAILED, lastGattStatus = status
            )
            return
        }
        if (!runSafelyBoolean { handle.resolveUart() }) {
            failAndRetryOnWorker(
                seq, ObdConnectionStatus.UNAVAILABLE, "OBD BLE UART characteristics not found",
                diagReason = ObdDiagReason.NO_UART_SERVICE
            )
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
            NotifyEnableResult.FAILED -> failAndRetryOnWorker(seq, warnMsg = "OBD BLE notification enable failed", diagReason = ObdDiagReason.GATT_CONNECT_FAILED)
        }
    }

    private fun handleDescriptorWriteOnWorker(handle: ObdGattHandle, status: Int) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || !isIntentActive(seq)) return
        if (gattPhase == GattPhase.ENABLING_NOTIFY) {
            runtime.cancelPendingWork()
            val gen = connectionGen
            if (status != GATT_SUCCESS) {
                failAndRetryOnWorker(
                    seq, warnMsg = "OBD BLE CCCD descriptor write failed (status=$status)",
                    diagReason = ObdDiagReason.GATT_CONNECT_FAILED, lastGattStatus = status
                )
                return
            }
            gattPhase = GattPhase.READY
            scheduleReadySendOnWorker(seq, gen, POST_DISCOVERY_DELAY_MS)
        } else if (cccdFallbackFired) {
            cccdFallbackFired = false
            if (status != GATT_SUCCESS) {
                failAndRetryOnWorker(
                    seq, warnMsg = "OBD BLE late CCCD descriptor write failed (status=$status)",
                    diagReason = ObdDiagReason.GATT_CONNECT_FAILED, lastGattStatus = status
                )
            }
        }
    }

    private fun handleCharacteristicWriteOnWorker(handle: ObdGattHandle, status: Int) {
        val seq = activeIntentSeq
        if (handle !== activeHandle || gattPhase != GattPhase.READY || !isIntentActive(seq)) return
        zeroAckMode = false
        if (status != GATT_SUCCESS) {
            writeInFlight = false
            unackedFallbackWrite = false
            absorbedStaleAck = false
            failAndRetryOnWorker(
                seq, warnMsg = "OBD BLE characteristic write failed (status=$status)",
                diagReason = ObdDiagReason.GATT_CONNECT_FAILED, lastGattStatus = status
            )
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
        if (dtcScanInFlight) {
            handleDtcScanBytesOnWorker(seq, rawBytes)
            return
        }
        when (val event = session.onIncomingBytes(rawBytes)) {
            Elm327SessionMachine.IncomingEvent.Ignored -> return
            is Elm327SessionMachine.IncomingEvent.ExtendTimeout ->
                scheduleCommandTimeoutOnWorker(seq, connectionGen, event.command, event.timeoutMs)
            is Elm327SessionMachine.IncomingEvent.Completed -> {
                val outcome = event.outcome
                if (outcome.initializedNow) reconnectAttempt = 0
                // Complete '>' response while waiting on an unacked fallback write (or established zero-ack clone) proves command completed
                if (writeInFlight && (unackedFallbackWrite || zeroAckMode)) {
                    zeroAckMode = true
                    writeInFlight = false
                    unackedFallbackWrite = false
                    absorbedStaleAck = false
                    pendingSendAfterWrite = false
                }
                runtime.cancelPendingWork()
                if (outcome.needsReconnect) {
                    failAndRetryOnWorker(
                        seq,
                        warnMsg = "OBD BLE repeated adapter reset; closing GATT and reconnecting",
                        diagReason = ObdDiagReason.INIT_TIMEOUT
                    )
                    return
                }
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
        if (dtcScanPending && dtcScanRequestGen == expectedGen && session.isInitialized) {
            dtcScanPending = false
            dtcScanInFlight = true
            dtcTimeoutExtended = false
            dtcRxBuffer.setLength(0)
            writeInFlight = true
            absorbedStaleAck = false
            try {
                if (!handle.writeCommand("03\r".toByteArray(Charsets.US_ASCII))) {
                    dtcScanInFlight = false; writeInFlight = false
                    failAndRetryOnWorker(seq, warnMsg = "OBD BLE Mode 03 write returned false", diagReason = ObdDiagReason.GATT_CONNECT_FAILED, dtcScanError = "Ошибка записи Mode 03")
                    return
                }
                val initialTimeout = if (session.isKwpProtocolAcquired) DTC_SCAN_TIMEOUT_MS else Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS
                scheduleDtcTimeoutOnWorker(seq, expectedGen, initialTimeout)
            } catch (e: Exception) {
                dtcScanInFlight = false; writeInFlight = false
                failAndRetryOnWorker(seq, warnMsg = "OBD BLE Mode 03 write threw ${e.javaClass.simpleName}", diagReason = ObdDiagReason.GATT_CONNECT_FAILED, dtcScanError = "Ошибка записи Mode 03")
            }
            return
        }
        val req = session.nextRequest()
        writeInFlight = true
        absorbedStaleAck = false
        try {
            if (!handle.writeCommand("${req.command}\r".toByteArray(Charsets.US_ASCII))) {
                writeInFlight = false
                failAndRetryOnWorker(seq, warnMsg = "OBD BLE writeCharacteristic returned false for ${req.command}", diagReason = ObdDiagReason.GATT_CONNECT_FAILED)
                return
            }
            scheduleCommandTimeoutOnWorker(seq, expectedGen, req.command, req.timeoutMs)
        } catch (e: Exception) {
            writeInFlight = false
            failAndRetryOnWorker(seq, warnMsg = "OBD BLE writeCharacteristic threw ${e.javaClass.simpleName}", diagReason = ObdDiagReason.GATT_CONNECT_FAILED)
        }
    }

    private fun scheduleCommandTimeoutOnWorker(seq: Long, expectedGen: Int, cmd: String, timeoutMs: Long) {
        runtime.cancelPendingWork()
        runtime.postWorkDelayed(timeoutMs) {
            if (expectedGen != connectionGen || !isIntentActive(seq)) return@postWorkDelayed
            val wasInitializing = !session.isInitialized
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
                    warnMsg = "OBD BLE unresponsive after ${Elm327SessionMachine.MAX_CONSECUTIVE_TIMEOUTS} timeouts; reconnecting",
                    diagReason = if (wasInitializing) ObdDiagReason.INIT_TIMEOUT else ObdDiagReason.ECU_SLEEPING
                )
                return@postWorkDelayed
            }
            scheduleReadySendOnWorker(seq, expectedGen, timeoutOutcome.nextDelayMs)
        }
    }

    private fun scheduleDtcTimeoutOnWorker(seq: Long, expectedGen: Int, timeoutMs: Long) {
        runtime.cancelPendingWork()
        runtime.postWorkDelayed(timeoutMs) {
            if (expectedGen == connectionGen && dtcScanInFlight && isIntentActive(seq)) {
                dtcScanInFlight = false; dtcTimeoutExtended = false; dtcRxBuffer.setLength(0)
                if (writeInFlight && !absorbedStaleAck) unackedFallbackWrite = true
                writeInFlight = false; pendingSendAfterWrite = false; absorbedStaleAck = false
                emitStateIfIntentMatches(seq) { it.copy(dtcScanInProgress = false, dtcScanError = "Таймаут ответа ЭБУ") }
                scheduleReadySendOnWorker(seq, expectedGen, POST_DISCOVERY_DELAY_MS)
            }
        }
    }

    private fun handleDtcScanBytesOnWorker(seq: Long, rawBytes: ByteArray) {
        val bounded = if (rawBytes.size > MAX_DTC_RX_CHARS) rawBytes.copyOfRange(rawBytes.size - MAX_DTC_RX_CHARS, rawBytes.size) else rawBytes
        val firstFrame = extractNonEmptyDtcFrame(dtcRxBuffer, String(bounded, Charsets.US_ASCII), MAX_DTC_RX_CHARS)
        if (firstFrame == null) {
            if (!dtcTimeoutExtended && isDtcSearchingChunk(dtcRxBuffer.toString())) {
                dtcTimeoutExtended = true
                scheduleDtcTimeoutOnWorker(seq, connectionGen, Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS)
            }
            return
        }
        var rawResp = firstFrame
        var sawResetBanner = isDtcResetBanner(rawResp)
        while (true) {
            val more = extractNonEmptyDtcFrame(dtcRxBuffer, "", MAX_DTC_RX_CHARS) ?: break
            if (isDtcResetBanner(more)) sawResetBanner = true
            rawResp = more
        }
        dtcRxBuffer.setLength(0); dtcScanInFlight = false; dtcTimeoutExtended = false
        if (writeInFlight && (unackedFallbackWrite || zeroAckMode)) {
            zeroAckMode = true; writeInFlight = false; unackedFallbackWrite = false
            absorbedStaleAck = false; pendingSendAfterWrite = false
        }
        runtime.cancelPendingWork()
        if (sawResetBanner) {
            val outcome = session.onExternalAdapterResetBanner()
            if (outcome.needsReconnect) {
                failAndRetryOnWorker(
                    seq, warnMsg = "OBD BLE adapter reset during Mode 03; reconnecting",
                    diagReason = ObdDiagReason.INIT_TIMEOUT, dtcScanError = "Сброс адаптера (LV RESET)"
                )
                return
            }
            emitStateIfIntentMatches(seq) { cur -> cur.applyFrameOutcome(outcome).copy(dtcScanInProgress = false, dtcScanError = "Сброс адаптера (LV RESET)") }
            scheduleReadySendOnWorker(seq, connectionGen, outcome.nextDelayMs)
            return
        }
        val parsed = ObdDtcCatalog.parseMode03Response(rawResp)
        emitStateIfIntentMatches(seq) { cur ->
            if (parsed == null) cur.copy(dtcScanInProgress = false, dtcScanError = formatDtcErrorReason(rawResp))
            else cur.copy(dtcEntries = parsed, dtcCount = parsed.size, dtcScanInProgress = false, dtcScanError = null, lastDtcScanEpochMs = System.currentTimeMillis())
        }
        scheduleReadySendOnWorker(seq, connectionGen, POST_DISCOVERY_DELAY_MS)
    }

    private fun closeGattOnWorker() {
        val existing = activeHandle
        activeHandle = null
        gattPhase = GattPhase.IDLE
        discoverySettlePending = false
        cccdFallbackFired = false
        writeInFlight = false
        pendingSendAfterWrite = false
        unackedFallbackWrite = false
        absorbedStaleAck = false
        zeroAckMode = false
        dtcScanPending = false
        dtcScanRequestGen = -1
        dtcScanInFlight = false
        dtcTimeoutExtended = false
        dtcRxBuffer.setLength(0)
        session.reset()
        if (existing != null) runSafely { existing.close() }
    }

    companion object {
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
        internal const val POST_CONNECT_DISCOVERY_DELAY_MS = AndroidObdActorRuntime.POST_CONNECT_DISCOVERY_DELAY_MS
        internal const val RETRY_DELAY_SHORT_MS = 5_000L
        internal const val RETRY_DELAY_MED_MS = 15_000L
        internal const val RETRY_DELAY_LONG_MS = 30_000L
        internal const val DTC_SCAN_TIMEOUT_MS = 4_000L
        private const val MAX_DTC_RX_CHARS = 2_048

        internal fun sliceTrailingRxBytes(bytes: ByteArray): ByteArray = sliceTrailingObdRxBytes(bytes)

        private inline fun runSafely(block: () -> Unit) = try { block() } catch (_: Exception) {}
        private inline fun runSafelyBoolean(block: () -> Boolean): Boolean = try { block() } catch (_: Exception) { false }
    }
}
