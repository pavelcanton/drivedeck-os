package tools.hulauncher.integration

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.EngineWarmupTracker
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.NotifyEnableResult
import tools.hulauncher.service.ObdActorRuntime
import tools.hulauncher.service.ObdBleManager
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdGattCallbacks
import tools.hulauncher.service.ObdGattHandle
import tools.hulauncher.service.TelemetryHub

class ObdManagerLifecycleTelemetryIntegrationTest {

    private class FakeGattHandle(
        private val onDiscover: () -> Unit,
        private val onWrite: (String) -> Unit
    ) : ObdGattHandle {
        var callbacks: ObdGattCallbacks? = null
        var closed: Boolean = false
        val writtenCommands = mutableListOf<String>()

        override fun discoverServices(): Boolean {
            onDiscover()
            return true
        }

        override fun resolveUart(): Boolean = true

        override fun enableNotifications(): NotifyEnableResult = NotifyEnableResult.NO_CCCD

        override fun writeCommand(bytes: ByteArray): Boolean {
            val cmd = String(bytes, Charsets.US_ASCII).trim()
            writtenCommands.add(cmd)
            onWrite(cmd)
            return true
        }

        override fun close() {
            closed = true
        }
    }

    private class DeterministicObdRuntime : ObdActorRuntime {
        var btListener: ((Boolean) -> Unit)? = null
        var started: Boolean = false
        var allowConnect: Boolean = true
        var connectCount: Int = 0
        var activeHandle: FakeGattHandle? = null
        val closedHandles = mutableListOf<FakeGattHandle>()
        val pendingWork = ArrayDeque<Pair<Long, () -> Unit>>()
        val bleCallbacks = ArrayDeque<() -> Unit>()
        var responder: (String) -> String = { cmd ->
            when (cmd) {
                "ATZ" -> "ELM327 v1.5\r>"
                "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0" -> "OK\r>"
                "ATRV" -> "14.2V\r>"
                "0105" -> "41 05 7A\r>" // 82C
                "010C" -> "41 0C 0B B8\r>" // 750 RPM
                "0101" -> "41 01 00 00 00 00\r>"
                "010D" -> "41 0D 3C\r>" // 60 km/h
                else -> "NO DATA\r>"
            }
        }

        override fun setBluetoothStateListener(listener: ((Boolean) -> Unit)?) {
            btListener = listener
        }

        override fun postControl(block: () -> Unit) {
            started = true
            block()
        }

        override fun postIfStarted(block: () -> Unit) {
            if (started) block()
        }

        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) {
            pendingWork.addLast(delayMs to block)
        }

        override fun cancelPendingWork() {
            pendingWork.clear()
        }

        override fun shutdown(onWorkerCleanup: () -> Unit) {
            pendingWork.clear()
            started = false
            onWorkerCleanup()
        }

        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? {
            connectCount++
            if (!allowConnect) return null
            lateinit var handle: FakeGattHandle
            handle = FakeGattHandle(
                onDiscover = {
                    bleCallbacks.addLast { handle.callbacks?.onServicesDiscovered(handle, 0) }
                },
                onWrite = { cmd ->
                    val reply = responder(cmd)
                    bleCallbacks.addLast {
                        handle.callbacks?.onCharacteristicWrite(handle, 0)
                        handle.callbacks?.onCharacteristicChanged(handle, reply.toByteArray(Charsets.US_ASCII))
                    }
                }
            )
            handle.callbacks = callbacks
            activeHandle = handle
            return handle to "OBD BLE"
        }

        override fun logWarn(message: String) = Unit

        fun pumpSteps(maxSteps: Int = 20) {
            var steps = 0
            while ((bleCallbacks.isNotEmpty() || pendingWork.isNotEmpty()) && steps < maxSteps) {
                if (bleCallbacks.isNotEmpty()) {
                    bleCallbacks.removeFirst().invoke()
                } else {
                    pendingWork.removeFirst().second.invoke()
                }
                steps++
            }
        }

        fun connectAndCompleteInit() {
            pumpSteps(1) // runs delayed connectIfWantedOnWorker
            val h = activeHandle ?: error("No handle created")
            h.callbacks?.onConnectionStateChange(h, status = 0, newState = 2)
            pumpSteps(24) // finishes ATZ..ATSP0 + first poll commands
        }
    }

    private fun createInMemoryPrefsStore(): PrefsStore {
        val map = LinkedHashMap<String, Any?>()
        val sp = object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = HashMap(map)
            override fun getString(k: String?, d: String?): String? = map[k] as? String ?: d
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = map[k] as? MutableSet<String> ?: d
            override fun getInt(k: String?, d: Int): Int = map[k] as? Int ?: d
            override fun getLong(k: String?, d: Long): Long = map[k] as? Long ?: d
            override fun getFloat(k: String?, d: Float): Float = map[k] as? Float ?: d
            override fun getBoolean(k: String?, d: Boolean): Boolean = map[k] as? Boolean ?: d
            override fun contains(k: String?): Boolean = map.containsKey(k)
            override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                override fun putString(k: String?, v: String?) = apply { if (k != null) map[k] = v }
                override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) map[k] = v }
                override fun putInt(k: String?, v: Int) = apply { if (k != null) map[k] = v }
                override fun putLong(k: String?, v: Long) = apply { if (k != null) map[k] = v }
                override fun putFloat(k: String?, v: Float) = apply { if (k != null) map[k] = v }
                override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) map[k] = v }
                override fun remove(k: String?) = apply { if (k != null) map.remove(k) }
                override fun clear() = apply { map.clear() }
                override fun commit(): Boolean = true
                override fun apply() = Unit
            }
        }
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        }
        return PrefsStore(ctx)
    }

    @Test
    fun widgetObdSpeedDemand_3MissesThenRapidRemoveAndReaddClearsStaleAndReProbes() {
        val prefs = createInMemoryPrefsStore()
        prefs.updatePrefs {
            it.copy(widgetPrefs = it.widgetPrefs.copy(speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK))
        }
        val visibleWidgets = setOf(WidgetType.SPEEDOMETER, WidgetType.OBD_GAUGES)
        val pidsWithSpeed = WidgetMetricsEngine.computeRequestedObdPids(visibleWidgets, prefs.state.value.widgetPrefs)
        assertTrue(ObdPid.VEHICLE_SPEED in pidsWithSpeed)

        val runtime = DeterministicObdRuntime()
        val manager = ObdBleManager(initialEnabled = true, runtime = runtime)
        try {
            manager.setRequestedPids(pidsWithSpeed)
            runtime.connectAndCompleteInit()
            runtime.pumpSteps(40)

            assertEquals(ObdConnectionStatus.CONNECTED, manager.state.value.status)
            assertEquals(60, manager.state.value.speedKmh)
            assertEquals(
                60 to true,
                WidgetMetricsEngine.resolveDisplaySpeed(
                    gpsSpeedKmh = 54.0,
                    obdSpeedKmh = manager.state.value.speedKmh,
                    obdHasLive = manager.state.value.hasLiveReadings,
                    source = prefs.state.value.widgetPrefs.speedSource
                )
            )

            // 3 consecutive misses on 010D mark VEHICLE_SPEED unsupported and clear stale speed
            runtime.responder = { cmd ->
                when (cmd) {
                    "ATRV" -> "14.1V\r>"
                    "0105" -> "41 05 7A\r>"
                    "010C" -> "41 0C 0B B8\r>"
                    "0101" -> "41 01 00 00 00 00\r>"
                    "010D" -> "NO DATA\r>"
                    else -> "NO DATA\r>"
                }
            }
            runtime.pumpSteps(120)
            assertTrue("Expected VEHICLE_SPEED in unsupportedPids", ObdPid.VEHICLE_SPEED in manager.state.value.unsupportedPids)
            assertNull("Stale OBD speed must be cleared", manager.state.value.speedKmh)
            assertEquals(
                54 to false,
                WidgetMetricsEngine.resolveDisplaySpeed(
                    gpsSpeedKmh = 54.0,
                    obdSpeedKmh = manager.state.value.speedKmh,
                    obdHasLive = manager.state.value.hasLiveReadings,
                    source = SpeedSource.OBD_WITH_GPS_FALLBACK
                )
            )

            // Rapid remove + re-add (even before worker drains): pendingProbeResetPids forces re-probe
            runtime.responder = { cmd ->
                when (cmd) {
                    "ATRV" -> "14.2V\r>"
                    "0105" -> "41 05 7A\r>"
                    "010C" -> "41 0C 0B B8\r>"
                    "0101" -> "41 01 00 00 00 00\r>"
                    "010D" -> "41 0D 48\r>" // 72 km/h
                    else -> "NO DATA\r>"
                }
            }
            val pidsWithoutSpeed = pidsWithSpeed - ObdPid.VEHICLE_SPEED
            manager.setRequestedPids(pidsWithoutSpeed)
            manager.setRequestedPids(pidsWithSpeed)
            runtime.pumpSteps(60)

            assertFalse("VEHICLE_SPEED must be cleared from unsupportedPids after re-add", ObdPid.VEHICLE_SPEED in manager.state.value.unsupportedPids)
            assertEquals(72, manager.state.value.speedKmh)
            assertEquals(
                72 to true,
                WidgetMetricsEngine.resolveDisplaySpeed(
                    gpsSpeedKmh = 54.0,
                    obdSpeedKmh = manager.state.value.speedKmh,
                    obdHasLive = manager.state.value.hasLiveReadings,
                    source = SpeedSource.OBD_WITH_GPS_FALLBACK
                )
            )
        } finally {
            manager.close()
        }
    }

    @Test
    fun yieldForExternalScanner_switchesSmartMotoHoursToIgnitionOnAndResumeAt82CNeverFalseWarmsUp() {
        val prefs = createInMemoryPrefsStore()
        val runtime = DeterministicObdRuntime()
        // Ignition ACC ON, engine stopped (0 RPM, 12.4V)
        runtime.responder = { cmd ->
            when (cmd) {
                "ATZ" -> "ELM327 v1.5\r>"
                "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0" -> "OK\r>"
                "ATRV" -> "12.4V\r>"
                "0105" -> "41 05 7A\r>" // 82C already warm
                "010C" -> "41 0C 00 00\r>" // 0 RPM
                "0101" -> "41 01 00 00 00 00\r>"
                else -> "NO DATA\r>"
            }
        }
        val manager = ObdBleManager(initialEnabled = true, runtime = runtime)
        val warmup = EngineWarmupTracker()
        val hub = TelemetryHub(
            prefsStore = prefs,
            engineRunningProvider = { manager.state.value.engineRunningForMotoHours }
        )
        try {
            runtime.connectAndCompleteInit()
            runtime.pumpSteps(15)
            val connected = manager.state.value
            assertEquals(ObdConnectionStatus.CONNECTED, connected.status)
            assertEquals(false, connected.engineRunningForMotoHours)
            assertNull("Already-warm 82C start must not trigger WarmedUp", warmup.onReading(connected.hasLiveReadings, connected.coolantTempC))

            // While OBD reports engine stopped (false), moto-hours MUST stay 0
            hub.checkSignalFreshness(10_000L)
            hub.checkSignalFreshness(25_000L)
            assertEquals(0L, hub.state.value.lifetimeEngineSec)

            // Yield to Car Scanner Pro -> PAUSED_FOR_APP -> engineRunningForMotoHours == null (ignition fallback)
            manager.yieldForExternalScanner()
            assertEquals(ObdConnectionStatus.PAUSED_FOR_APP, manager.state.value.status)
            assertNull(manager.state.value.engineRunningForMotoHours)
            assertTrue("Active GATT handle must close on yield", runtime.activeHandle!!.closed)

            hub.checkSignalFreshness(35_000L)
            hub.checkSignalFreshness(45_000L)
            assertTrue("Ignition-on fallback must advance moto-hours while yielded", hub.state.value.lifetimeEngineSec >= 20L)

            val maintStatus = MaintenanceTracker.computeStatus(
                prefs.state.value.maintenanceConfig,
                hub.state.value.lifetimeGpsKm,
                hub.state.value.lifetimeEngineSec
            )
            assertTrue(maintStatus.serviceDoneHours >= 0.0)
            assertEquals(4, ServiceSchedule.computeItems(prefs.state.value.maintenanceConfig, hub.state.value.lifetimeGpsKm, hub.state.value.lifetimeEngineSec).size)

            // Return from Car Scanner at 82C: warmup tracker reset or steady NEVER emits false WarmedUp
            warmup.reset()
            manager.onLauncherResumed()
            runtime.connectAndCompleteInit()
            runtime.pumpSteps(15)
            val resumed = manager.state.value
            assertEquals(ObdConnectionStatus.CONNECTED, resumed.status)
            assertEquals(82, resumed.coolantTempC)
            assertNull("Resuming at 82C must never emit false WarmedUp chime", warmup.onReading(resumed.hasLiveReadings, resumed.coolantTempC))
        } finally {
            manager.close()
        }
    }

    @Test
    fun bluetoothOffDuring105COverheat_closesGattClearsAlertAndBtOnExits30sBackoffImmediately() {
        val runtime = DeterministicObdRuntime()
        runtime.responder = { cmd ->
            when (cmd) {
                "ATZ" -> "ELM327 v1.5\r>"
                "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0" -> "OK\r>"
                "ATRV" -> "14.1V\r>"
                "0105" -> "41 05 91\r>" // 0x91 = 145 -> 105C OVERHEAT
                "010C" -> "41 0C 0B B8\r>"
                "0101" -> "41 01 00 00 00 00\r>"
                else -> "NO DATA\r>"
            }
        }
        val manager = ObdBleManager(initialEnabled = true, runtime = runtime)
        try {
            runtime.connectAndCompleteInit()
            runtime.pumpSteps(10)
            val hot = manager.state.value
            assertEquals(105, hot.coolantTempC)
            val alertBefore = EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = hot.hasLiveReadings,
                coolantTempC = hot.coolantTempC,
                batteryVolts = hot.batteryVolts,
                engineRunning = hot.isEngineRunning
            )
            assertEquals(EngineEmergencyAlert.OVERHEAT, alertBefore)

            // Drive BT OFF -> closes GATT, clears alert, enters backoff; keep connect disabled to push to 30s tier
            val firstHandle = runtime.activeHandle!!
            runtime.allowConnect = false
            runtime.btListener?.invoke(false)
            assertTrue("BT OFF must close active GATT", firstHandle.closed)
            val offState = manager.state.value
            assertEquals(ObdConnectionStatus.UNAVAILABLE, offState.status)
            assertNull(offState.coolantTempC)
            val alertOff = EngineThermalMonitor.evaluateEmergencyAlert(
                hasLiveReadings = offState.hasLiveReadings,
                coolantTempC = offState.coolantTempC,
                batteryVolts = offState.batteryVolts,
                engineRunning = offState.isEngineRunning
            )
            assertNull("Thermal alert must clear when BT turns off", alertOff)

            // Exhaust short & medium retry attempts so manager enters 30s long backoff
            runtime.bleCallbacks.clear()
            runtime.pumpSteps(1) // retry 1 -> 10s
            runtime.pumpSteps(1) // retry 2 -> 30s
            assertNotNull(runtime.pendingWork.firstOrNull())
            assertTrue("Expected >= 30s backoff delay (got ${runtime.pendingWork.first().first})", runtime.pendingWork.first().first >= 30_000L)

            // BT turns back ON -> immediately cancels 30s backoff and reconnects on next call without waiting!
            val connectsBefore = runtime.connectCount
            runtime.allowConnect = true
            runtime.btListener?.invoke(true)
            assertEquals("BT ON must exit 30s backoff and reconnect immediately", connectsBefore + 1, runtime.connectCount)
            assertEquals(ObdConnectionStatus.CONNECTING, manager.state.value.status)
        } finally {
            manager.close()
        }
    }
}
