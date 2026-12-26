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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.util.Log
import androidx.core.content.ContextCompat
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.ObdDiagReason
import java.util.Locale
import java.util.UUID

/**
 * Android BLE GATT runtime backing [ObdBleManager] on YT5760B / Android 9+.
 * - Defers `discoverServices()` by [POST_CONNECT_DISCOVERY_DELAY_MS] (400ms) on Pie stacks.
 * - Listens to `BluetoothAdapter.ACTION_STATE_CHANGED` only while worker is started (unregistered on shutdown).
 * - Holds `charValueLock` strictly around `characteristic.value`/`writeType` mutation, NEVER across Binder IPC.
 */
internal class AndroidObdActorRuntime(private val appContext: Context) : ObdActorRuntime {
    private val lock = Any()
    private val workToken = Any()
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var shutDown: Boolean = false
    private var candidateCursor: Int = 0
    private var loggedMissingBtPermission: Boolean = false
    private var btReceiverRegistered: Boolean = false
    private var btReceiverRegistering: Boolean = false
    @Volatile
    private var btStateListener: ((Boolean) -> Unit)? = null
    @Volatile
    private var lastProbeDiag: ObdProbeDiagnostics = ObdProbeDiagnostics()

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = runCatching {
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            }.getOrDefault(BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> btStateListener?.invoke(false)
                BluetoothAdapter.STATE_ON -> btStateListener?.invoke(true)
            }
        }
    }

    override val postConnectDiscoveryDelayMs: Long get() = POST_CONNECT_DISCOVERY_DELAY_MS

    override fun setBluetoothStateListener(listener: ((Boolean) -> Unit)?) {
        btStateListener = listener
    }

    override fun postControl(block: () -> Unit) {
        synchronized(lock) {
            if (shutDown) return
            val handler = workerHandler ?: HandlerThread("LacettiObdBle").apply { start() }.let { t ->
                workerThread = t
                Handler(t.looper).also { workerHandler = it }
            }
            handler.post(block)
        }
        ensureBtReceiverRegistered()
    }

    private fun ensureBtReceiverRegistered() {
        val shouldRegisterBt = synchronized(lock) {
            if (shutDown || btReceiverRegistered || btReceiverRegistering) {
                false
            } else {
                btReceiverRegistering = true
                true
            }
        }
        if (!shouldRegisterBt) return
        val registered = try {
            ContextCompat.registerReceiver(
                appContext,
                btStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                BT_STATE_RECEIVER_FLAGS
            )
            true
        } catch (e: Exception) {
            logWarn("OBD Bluetooth receiver registration failed: ${e.javaClass.simpleName}")
            false
        }
        val unregisterImmediately = synchronized(lock) {
            btReceiverRegistering = false
            if (registered && shutDown) {
                btReceiverRegistered = false
                true
            } else {
                btReceiverRegistered = registered
                false
            }
        }
        if (unregisterImmediately) {
            runSafely { appContext.unregisterReceiver(btStateReceiver) }
        }
    }

    override fun postIfStarted(block: () -> Unit) {
        synchronized(lock) {
            if (!shutDown) workerHandler?.post(block)
        }
    }

    override fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
        synchronized(lock) {
            val handler = if (shutDown) return else (workerHandler ?: return)
            handler.sendMessageDelayed(Message.obtain(handler, block).apply { obj = workToken }, delayMs.coerceAtLeast(0L))
        }
    }

    override fun cancelPendingWork() {
        synchronized(lock) { workerHandler?.removeCallbacksAndMessages(workToken) }
    }

    override fun shutdown(onWorkerCleanup: () -> Unit) {
        var shouldUnregisterBt = false
        synchronized(lock) {
            if (shutDown) return
            shutDown = true
            btStateListener = null
            if (btReceiverRegistered) {
                btReceiverRegistered = false
                shouldUnregisterBt = true
            }
            val handler = workerHandler
            val thread = workerThread
            workerHandler = null
            workerThread = null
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
        if (shouldUnregisterBt) {
            runSafely { appContext.unregisterReceiver(btStateReceiver) }
        }
    }

    @SuppressLint("MissingPermission")
    override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? {
        ensureBtReceiverRegistered()
        val (candidate, devName) = findBondedObdDevice() ?: return null
        val handle = AndroidGattHandle(::postIfStarted, callbacks)
        // handler = null keeps Binder onCharacteristicChanged synchronous for safe byte snapshot on API 26-32.
        val createdGatt = try {
            candidate.connectGatt(
                appContext, false, handle.androidCallback,
                BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, null
            )
        } catch (se: SecurityException) {
            logWarn("OBD BLE connectGatt permission denied: ${se.javaClass.simpleName}")
            lastProbeDiag = ObdProbeDiagnostics(ObdDiagReason.NO_PERMISSION, lastProbeDiag.bondedMatchCount)
            return null
        }
        if (createdGatt == null) {
            lastProbeDiag = ObdProbeDiagnostics(ObdDiagReason.GATT_CONNECT_FAILED, lastProbeDiag.bondedMatchCount)
            return null
        }
        handle.attach(createdGatt)
        return handle to devName
    }

    override fun lastProbeDiagnostics(): ObdProbeDiagnostics = lastProbeDiag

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
                lastProbeDiag = ObdProbeDiagnostics(
                    Elm327Protocol.classifyObdDiagReason(
                        enabled = true, hasBluetoothPermission = false, bluetoothEnabled = false,
                        yieldedToScanner = false, bleCandidateCount = 0, classicOnlyMatchCount = 0
                    ),
                    bondedMatchCount = 0
                )
                return null
            }
            loggedMissingBtPermission = false
            val adapter: BluetoothAdapter? = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            val btEnabled = adapter != null && adapter.isEnabled
            if (!btEnabled) {
                lastProbeDiag = ObdProbeDiagnostics(
                    Elm327Protocol.classifyObdDiagReason(
                        enabled = true, hasBluetoothPermission = true, bluetoothEnabled = false,
                        yieldedToScanner = false, bleCandidateCount = 0, classicOnlyMatchCount = 0
                    ),
                    bondedMatchCount = 0
                )
                return null
            }
            val bonded = adapter!!.bondedDevices
            val bleCandidates = ArrayList<ObdBondedCandidate<BluetoothDevice>>()
            var classicOnlyCount = 0
            if (bonded != null) {
                for (dev in bonded) {
                    val devName = try { dev.name } catch (se: SecurityException) { throw se } catch (_: Exception) { null }
                    val matched = Elm327Protocol.matchObdDeviceName(devName) ?: continue
                    val devType = try { dev.type } catch (se: SecurityException) { throw se } catch (_: Exception) { BluetoothDevice.DEVICE_TYPE_UNKNOWN }
                    if (devType == BluetoothDevice.DEVICE_TYPE_CLASSIC) {
                        classicOnlyCount++
                        continue
                    }
                    val addr = try { dev.address.orEmpty() } catch (se: SecurityException) { throw se } catch (_: Exception) { "" }
                    val rank = when (devType) {
                        BluetoothDevice.DEVICE_TYPE_LE -> 0
                        BluetoothDevice.DEVICE_TYPE_DUAL -> 1
                        else -> 2
                    }
                    bleCandidates.add(ObdBondedCandidate(dev, matched, addr, rank))
                }
            }
            val ranked = rankObdBondedCandidates(bleCandidates)
            val reason = Elm327Protocol.classifyObdDiagReason(
                enabled = true, hasBluetoothPermission = true, bluetoothEnabled = true,
                yieldedToScanner = false, bleCandidateCount = ranked.size, classicOnlyMatchCount = classicOnlyCount
            )
            lastProbeDiag = ObdProbeDiagnostics(reason, bondedMatchCount = ranked.size + classicOnlyCount)
            if (ranked.isEmpty()) {
                candidateCursor = 0
                null
            } else {
                val picked = ranked[candidateCursor % ranked.size]
                candidateCursor = (candidateCursor + 1) and 0x7FFF_FFFF
                picked.device to picked.displayName
            }
        } catch (se: SecurityException) {
            logWarn("OBD bonded device lookup permission denied: ${se.javaClass.simpleName}")
            lastProbeDiag = ObdProbeDiagnostics(ObdDiagReason.NO_PERMISSION, 0)
            null
        } catch (e: Exception) {
            logWarn("OBD bonded device lookup failed: ${e.javaClass.simpleName}")
            lastProbeDiag = ObdProbeDiagnostics(ObdDiagReason.NO_BONDED_ADAPTER, 0)
            null
        }
    }

    companion object {
        private const val TAG = "ObdBleManager"
        internal const val POST_CONNECT_DISCOVERY_DELAY_MS = 400L
        internal const val BT_STATE_RECEIVER_FLAGS = ContextCompat.RECEIVER_EXPORTED
        private val CCCD_UUID_OBJ: UUID = UUID.fromString(Elm327Protocol.CCCD_UUID)

        private inline fun runSafely(block: () -> Unit) = try { block() } catch (_: Exception) {}
        private inline fun runSafelyBoolean(block: () -> Boolean): Boolean = try { block() } catch (_: Exception) { false }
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
                val bounded = sliceTrailingObdRxBytes(value)
                postEvent { callbacks.onCharacteristicChanged(this@AndroidGattHandle, bounded) }
            }

            @Deprecated("Required for API 26-32 BLE GATT notifications")
            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (closed || Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || characteristic !== notifyChar) return
                val bounded = synchronized(charValueLock) {
                    @Suppress("DEPRECATION")
                    val raw = characteristic.value
                    if (raw == null || raw.isEmpty()) null else sliceTrailingObdRxBytes(raw)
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return g.writeCharacteristic(targetChar, bytes, writeType) == BluetoothStatusCodes.SUCCESS
            }
            // Hold charValueLock ONLY around mValue/writeType mutation; never across blocking Binder IPC (prevents AB-BA deadlock).
            if (targetChar === notifyChar) {
                synchronized(charValueLock) {
                    @Suppress("DEPRECATION")
                    targetChar.value = bytes
                    targetChar.writeType = writeType
                }
            } else {
                @Suppress("DEPRECATION")
                targetChar.value = bytes
                targetChar.writeType = writeType
            }
            @Suppress("DEPRECATION")
            return g.writeCharacteristic(targetChar)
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
