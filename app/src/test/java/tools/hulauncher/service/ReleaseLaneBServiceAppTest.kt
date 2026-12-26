package tools.hulauncher.service

import android.Manifest
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.LacettiRootBridge
import tools.hulauncher.MainActivity
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.DtcEntry
import tools.hulauncher.automotive.FuelEconomyEstimator
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.persistence.AudioVolumeBackend
import tools.hulauncher.persistence.AudioVolumeController
import tools.hulauncher.persistence.BackupRotationManager
import tools.hulauncher.persistence.DriveDeckTier2Runtime
import tools.hulauncher.persistence.SupportReportExporter
import tools.hulauncher.persistence.TripHistoryStore
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Release Lane B regression suite covering 9 Kotlin Spec IDs:
 * BUG-004, BUG-006, BUG-007, BUG-012, BUG-014, CONCURRENCY-007, CONCURRENCY-008, CONCURRENCY-009, PROTO-004.
 */
class ReleaseLaneBServiceAppTest {

    private fun resolveMainFile(relPath: String): File {
        val candidates = listOf(
            File("app/src/main/java/$relPath"),
            File("src/main/java/$relPath")
        )
        return candidates.first { it.isFile }
    }

    // =========================================================================
    // 1. BUG-004: Universal Mute syncs OS STREAM_MUSIC before evaluating FM mute
    // =========================================================================

    @Test
    fun bug004_universalMuteSyncsSystemBeforeEvaluatingFmRadioTransition() {
        var liveOsVolume = 8
        var failOsWrite = false
        val backend = object : AudioVolumeBackend {
            override fun getCurrentMusicVolume(): Int = liveOsVolume
            override fun getMaxMusicVolume(): Int = 15
            override fun setMusicVolume(index: Int, showUi: Boolean) {
                if (failOsWrite) throw SecurityException("Audio policy denied")
                liveOsVolume = index
            }
        }
        val volCtrl = AudioVolumeController(backend, initialColdBootCapPct = 0)
        val fmToggles = AtomicInteger(0)
        val fmPlaying = RadioState(freqTenths = 1023, isPlaying = true)

        // Scenario A: External OS muted STREAM_MUSIC to 0 while cached AudioVolumeState still says isMuted=false.
        // Universal Mute must sync first -> discover OS is already muted -> UNMUTE STREAM_MUSIC -> NEVER mute FM!
        liveOsVolume = 0
        assertFalse("Cached state is stale (isMuted=false) before sync", volCtrl.state.value.isMuted)
        LacettiRootBridge.executeUniversalMuteWithSystemSync(
            radioState = fmPlaying,
            syncAudioVolume = volCtrl::syncFromSystem,
            toggleAudioMute = { cb -> volCtrl.toggleMute(cb); true },
            currentAudioState = { volCtrl.state.value },
            toggleFmPlay = { fmToggles.incrementAndGet() }
        )
        assertEquals("OS STREAM_MUSIC must unmute back to savedPreMuteIndex=8", 8, liveOsVolume)
        assertFalse("Post-toggle state must be unmuted", volCtrl.state.value.isMuted)
        assertEquals("FM radio MUST NOT be muted when unmuting externally-muted OS volume", 0, fmToggles.get())

        // Scenario B: Now mute STREAM_MUSIC normally -> cached isMuted=true -> externally turn steering wheel knob up to 10.
        // Next Universal Mute must sync first -> discover OS is unmuted (10) -> MUTE STREAM_MUSIC -> signal FM mute once!
        volCtrl.toggleMute()
        assertTrue(volCtrl.state.value.isMuted)
        assertEquals(0, liveOsVolume)
        liveOsVolume = 10
        LacettiRootBridge.executeUniversalMuteWithSystemSync(
            radioState = fmPlaying,
            syncAudioVolume = volCtrl::syncFromSystem,
            toggleAudioMute = { cb -> volCtrl.toggleMute(cb); true },
            currentAudioState = { volCtrl.state.value },
            toggleFmPlay = { fmToggles.incrementAndGet() }
        )
        assertEquals("OS STREAM_MUSIC must mute to 0", 0, liveOsVolume)
        assertTrue(volCtrl.state.value.isMuted)
        assertEquals("FM radio MUST be muted once on unmuted->muted transition", 1, fmToggles.get())

        // Scenario C: OS volume mutation fails (SecurityException / applied=false) -> FM must NOT be toggled
        liveOsVolume = 9
        failOsWrite = true
        LacettiRootBridge.executeUniversalMuteWithSystemSync(
            radioState = fmPlaying,
            syncAudioVolume = volCtrl::syncFromSystem,
            toggleAudioMute = { cb -> volCtrl.toggleMute(cb); true },
            currentAudioState = { volCtrl.state.value },
            toggleFmPlay = { fmToggles.incrementAndGet() }
        )
        assertEquals("OS write failure must NOT signal FM radio", 1, fmToggles.get())

        // Scenario D: FM not playing -> never signals FM even on genuine unmuted->muted transition
        failOsWrite = false
        liveOsVolume = 9
        LacettiRootBridge.executeUniversalMuteWithSystemSync(
            radioState = RadioState(freqTenths = 1023, isPlaying = false),
            syncAudioVolume = volCtrl::syncFromSystem,
            toggleAudioMute = { cb -> volCtrl.toggleMute(cb); true },
            currentAudioState = { volCtrl.state.value },
            toggleFmPlay = { fmToggles.incrementAndGet() }
        )
        assertEquals(0, liveOsVolume)
        assertEquals(1, fmToggles.get())
    }

    // =========================================================================
    // 2. BUG-006: NETWORK_PROVIDER / cached / no-speed fixes must not overwrite Last-Parked Pin
    // =========================================================================

    @Test
    fun bug006_autoParkedPinRejectsNetworkAndCachedFixesDuringTunnelDropoutAndAcceptsLiveGpsStop() {
        // Pure predicate checks
        assertTrue(ServiceHost.isEligibleForAutoParkedPin(isGpsProvider = true, isCached = false, hasSpeed = true, accuracyMeters = 8f))
        assertFalse("NETWORK_PROVIDER must NEVER trigger auto parked pin", ServiceHost.isEligibleForAutoParkedPin(isGpsProvider = false, isCached = false, hasSpeed = true, accuracyMeters = 8f))
        assertFalse("Cached GPS fix must NEVER trigger auto parked pin", ServiceHost.isEligibleForAutoParkedPin(isGpsProvider = true, isCached = true, hasSpeed = true, accuracyMeters = 8f))
        assertFalse("Synthetic speed (hasSpeed=false) must NEVER trigger auto parked pin", ServiceHost.isEligibleForAutoParkedPin(isGpsProvider = true, isCached = false, hasSpeed = false, accuracyMeters = 8f))
        assertFalse("Poor accuracy >50m must NOT trigger auto parked pin", ServiceHost.isEligibleForAutoParkedPin(isGpsProvider = true, isCached = false, hasSpeed = true, accuracyMeters = 99f))
        assertFalse("NaN accuracy must NOT trigger auto parked pin", ServiceHost.isEligibleForAutoParkedPin(isGpsProvider = true, isCached = false, hasSpeed = true, accuracyMeters = Float.NaN))

        // End-to-end integration with TelemetryService.ingestLocationAndNotifyPolicies + DriveDeckTier2Runtime
        val tmpDir = Files.createTempDirectory("lane_b_bug006_").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val hub = TelemetryHub()
        val store = TripHistoryStore(tmpDir, asyncScope = null)
        val audio = AudioVolumeController(
            object : AudioVolumeBackend {
                override fun getCurrentMusicVolume(): Int = 8
                override fun getMaxMusicVolume(): Int = 15
                override fun setMusicVolume(index: Int, showUi: Boolean) = Unit
            }
        )
        val tier2 = DriveDeckTier2Runtime(audio, store, BackupRotationManager(), SupportReportExporter { emptyList() }, scope)
        try {
            val host = object : ServiceHost {
                override val telemetryHub: TelemetryHub = hub
                override val navMediaHub: NavMediaHub = NavMediaHub()
                override val notifAppName: String = "Test"
                override val notifChannelName: String = "GPS"
                override val notifGpsText: String = "GPS"
                override val notifSmallIconRes: Int = 0
                override fun onLocationFixedForPolicies(lat: Double, lon: Double, monotonicMs: Long) = Unit
                override fun onLocationFixedForPolicies(
                    lat: Double, lon: Double, monotonicMs: Long,
                    isGpsProvider: Boolean, isCached: Boolean, hasSpeed: Boolean, accuracyMeters: Float
                ) {
                    if (ServiceHost.isEligibleForAutoParkedPin(isGpsProvider, isCached, hasSpeed, accuracyMeters)) {
                        val t = telemetryHub.state.value
                        tier2.onTelemetrySample(lat, lon, t.speedKmh, t.hasFix, 1_700_000_000_000L + monotonicMs)
                    }
                }
            }

            // 1. Driving at 60 km/h (16.67 m/s) with live GPS fix -> arms wasDriving = true
            TelemetryService.ingestLocationAndNotifyPolicies(
                host, 55.3550, 86.0870, 16.67f, true, 90f, true, 6f,
                10_000L, 1_700_000_010_000L, isGpsProvider = true, isCached = false, isCachedFresh = false
            )
            assertNull("No parked pin while driving", store.history.value.parkedPin)

            // 2. Tunnel GPS dropout > 15s: coarse NETWORK_PROVIDER fix arrives with speed=0, hasFix=true
            TelemetryService.ingestLocationAndNotifyPolicies(
                host, 55.3600, 86.0950, 0f, false, 0f, false, 35f,
                30_000L, 1_700_000_030_000L, isGpsProvider = false, isCached = false, isCachedFresh = false
            )
            assertNull("NETWORK_PROVIDER during tunnel dropout MUST NOT drop Last-Parked Pin", store.history.value.parkedPin)

            // 3. Fresh cached GPS fix arrives with synthetic speed=0
            TelemetryService.ingestLocationAndNotifyPolicies(
                host, 55.3610, 86.0960, 0f, false, 0f, false, 8f,
                31_000L, 1_700_000_031_000L, isGpsProvider = true, isCached = true, isCachedFresh = true
            )
            assertNull("Fresh cached fix MUST NOT drop Last-Parked Pin", store.history.value.parkedPin)

            // 4. Legitimate live GPS stop at parking spot (speed=0.0 m/s, hasSpeed=true, accuracy=5m) -> drops pin!
            TelemetryService.ingestLocationAndNotifyPolicies(
                host, 55.3700, 86.1000, 0f, true, 90f, false, 5f,
                40_000L, 1_700_000_040_000L, isGpsProvider = true, isCached = false, isCachedFresh = false
            )
            val pin = store.history.value.parkedPin
            assertNotNull("Genuine live GPS stop after driving must capture Last-Parked Pin", pin)
            assertEquals(55.3700, pin!!.lat, 1e-6)
            assertEquals(86.1000, pin.lon, 1e-6)
        } finally {
            tier2.close()
            scope.cancel()
            tmpDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 3. BUG-007: ObdBleManager preserves DTC diagnostics & bondedMatchCount across two-stage BT off & wake
    // =========================================================================

    private class DeterministicObdRuntime : ObdActorRuntime {
        var btListener: ((Boolean) -> Unit)? = null
        var started = false
        var allowConnect = true
        var probeDiag = ObdProbeDiagnostics(ObdDiagReason.NONE, bondedMatchCount = 2)
        var activeHandle: FakeHandle? = null
        val pendingWork = ArrayDeque<Pair<Long, () -> Unit>>()
        val postedCallbacks = ArrayDeque<() -> Unit>()
        var responder: (String) -> String = { cmd ->
            when (cmd) {
                "ATZ" -> "ELM327 v1.5\r>"
                "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0", "AT FE" -> "OK\r>"
                "ATRV" -> "14.2V\r>"
                "0105" -> "41 05 7A\r>"
                "010C" -> "41 0C 0B B8\r>"
                "03" -> "43 01 15\r>"
                else -> "NO DATA\r>"
            }
        }

        class FakeHandle(private val rt: DeterministicObdRuntime) : ObdGattHandle {
            var callbacks: ObdGattCallbacks? = null
            var closed = false
            override fun discoverServices(): Boolean {
                rt.postedCallbacks.addLast { callbacks?.onServicesDiscovered(this, 0) }
                return true
            }
            override fun resolveUart(): Boolean = true
            override fun enableNotifications(): NotifyEnableResult = NotifyEnableResult.NO_CCCD
            override fun writeCommand(bytes: ByteArray): Boolean {
                val cmd = String(bytes, Charsets.US_ASCII).trim()
                val reply = rt.responder(cmd)
                rt.postedCallbacks.addLast {
                    callbacks?.onCharacteristicWrite(this, 0)
                    callbacks?.onCharacteristicChanged(this, reply.toByteArray(Charsets.US_ASCII))
                }
                return true
            }
            override fun close() { closed = true }
        }

        override fun setBluetoothStateListener(listener: ((Boolean) -> Unit)?) { btListener = listener }
        override fun postControl(block: () -> Unit) { started = true; block() }
        override fun postIfStarted(block: () -> Unit) { if (started) block() }
        override fun postWorkDelayed(delayMs: Long, block: () -> Unit) { pendingWork.addLast(delayMs to block) }
        override fun cancelPendingWork() { pendingWork.clear() }
        override fun shutdown(onWorkerCleanup: () -> Unit) { pendingWork.clear(); started = false; onWorkerCleanup() }
        override fun lastProbeDiagnostics(): ObdProbeDiagnostics = probeDiag
        override fun logWarn(message: String) = Unit

        override fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>? {
            if (!allowConnect) return null
            val h = FakeHandle(this).also { it.callbacks = callbacks }
            activeHandle = h
            return h to "OBD BLE"
        }

        fun drainUntil(maxSteps: Int = 60, predicate: () -> Boolean) {
            var steps = 0
            while (!predicate() && steps++ < maxSteps) {
                if (postedCallbacks.isNotEmpty()) postedCallbacks.removeFirst().invoke()
                else if (pendingWork.isNotEmpty()) pendingWork.removeFirst().second.invoke()
                else break
            }
        }
    }

    @Test
    fun bug007_twoStageBluetoothOffAndWakePreserveDtcDiagnosticsAndBondedMatchCountWhileClearingLiveReadings() {
        val rt = DeterministicObdRuntime()
        val mgr = ObdBleManager(initialEnabled = true, runtime = rt)
        try {
            // Connect and acquire live telemetry
            rt.pendingWork.removeFirst().second.invoke()
            val h = requireNotNull(rt.activeHandle)
            h.callbacks?.onConnectionStateChange(h, 0, ObdBleManager.STATE_CONNECTED)
            rt.drainUntil { mgr.state.value.status == ObdConnectionStatus.CONNECTED && mgr.state.value.coolantTempC != null }
            assertNotNull(mgr.state.value.coolantTempC)

            // Perform read-only Mode 03 DTC scan -> records P0115 + lastDtcScanEpochMs > 0
            mgr.requestReadOnlyDtcScan()
            rt.drainUntil { mgr.state.value.dtcEntries.isNotEmpty() && !mgr.state.value.dtcScanInProgress }
            val dtcsBefore = mgr.state.value.dtcEntries
            val scanEpochBefore = mgr.state.value.lastDtcScanEpochMs
            assertTrue("Expected non-empty DTC entries", dtcsBefore.any { it.code == "P0115" })
            assertTrue("Expected positive lastDtcScanEpochMs", scanEpochBefore > 0L)
            assertEquals(2, mgr.state.value.bondedMatchCount)

            // Stage 1 BT OFF: STATE_TURNING_OFF (activeHandle != null)
            rt.allowConnect = false
            rt.probeDiag = ObdProbeDiagnostics(ObdDiagReason.BT_OFF, bondedMatchCount = 2)
            mgr.onBluetoothStateChanged(false)
            val afterTurningOff = mgr.state.value
            assertEquals(ObdConnectionStatus.UNAVAILABLE, afterTurningOff.status)
            assertEquals(ObdDiagReason.BT_OFF, afterTurningOff.diagReason)
            assertNull("Live coolant MUST be cleared on BT off", afterTurningOff.coolantTempC)
            assertNull("Live RPM MUST be cleared on BT off", afterTurningOff.rpm)
            assertNull("Live batteryVolts MUST be cleared on BT off", afterTurningOff.batteryVolts)
            assertEquals(dtcsBefore, afterTurningOff.dtcEntries)
            assertEquals(scanEpochBefore, afterTurningOff.lastDtcScanEpochMs)
            assertEquals(2, afterTurningOff.bondedMatchCount)

            // Stage 2 BT OFF: STATE_OFF (activeHandle == null, gattPhase == IDLE -> idle branch!)
            mgr.onBluetoothStateChanged(false)
            val afterStateOff = mgr.state.value
            assertEquals(ObdConnectionStatus.UNAVAILABLE, afterStateOff.status)
            assertEquals(ObdDiagReason.BT_OFF, afterStateOff.diagReason)
            assertNull("Live coolant MUST remain null on STATE_OFF", afterStateOff.coolantTempC)
            assertEquals("dtcEntries MUST survive STATE_TURNING_OFF -> STATE_OFF", dtcsBefore, afterStateOff.dtcEntries)
            assertEquals("lastDtcScanEpochMs MUST survive STATE_TURNING_OFF -> STATE_OFF", scanEpochBefore, afterStateOff.lastDtcScanEpochMs)
            assertEquals("bondedMatchCount MUST survive STATE_TURNING_OFF -> STATE_OFF", 2, afterStateOff.bondedMatchCount)

            // BT ON / wakeIfIdleOnWorker: adapter still unavailable (so connectBondedObd returns null),
            // verify intermediate SEARCHING and retry UNAVAILABLE both preserve DTCs & bondedMatchCount!
            val observedStates = ArrayList<ObdLiveState>()
            rt.probeDiag = ObdProbeDiagnostics(ObdDiagReason.NO_BONDED_ADAPTER, bondedMatchCount = 2)
            mgr.onBluetoothStateChanged(true)
            observedStates.add(mgr.state.value)
            val afterWake = mgr.state.value
            assertEquals("dtcEntries MUST survive wakeIfIdleOnWorker", dtcsBefore, afterWake.dtcEntries)
            assertEquals("lastDtcScanEpochMs MUST survive wakeIfIdleOnWorker", scanEpochBefore, afterWake.lastDtcScanEpochMs)
            assertEquals("bondedMatchCount MUST survive wakeIfIdleOnWorker", 2, afterWake.bondedMatchCount)
            assertNull("Live readings MUST stay null while disconnected", afterWake.coolantTempC)

            // Also verify dtcScanError preservation across STATE_OFF + wake
            val baseWithErr = ObdLiveState(
                enabled = true,
                status = ObdConnectionStatus.UNAVAILABLE,
                bondedMatchCount = 3,
                dtcEntries = dtcsBefore,
                dtcScanError = "Таймаут ответа ЭБУ",
                lastDtcScanEpochMs = 123456L
            )
            val afterReset = baseWithErr.clearedForReconnect(ObdConnectionStatus.SEARCHING, deviceName = "", diagReason = ObdDiagReason.NONE)
            assertEquals(dtcsBefore, afterReset.dtcEntries)
            assertEquals("Таймаут ответа ЭБУ", afterReset.dtcScanError)
            assertEquals(0L, afterReset.lastDtcScanEpochMs)
            assertEquals(3, afterReset.bondedMatchCount)
        } finally {
            mgr.close()
        }
    }

    // =========================================================================
    // 4. BUG-012: MainActivity runtime storage permission enforcement on API 33+ with targetSdk=28
    // =========================================================================

    @Test
    fun bug012_mainActivityRequiresLegacyStoragePermissionsOnApi33PlusWhenTargetSdk28() {
        for (sdk in listOf(26, 28, 30, 32, 33, 34)) {
            assertTrue(
                "API $sdk with targetSdk=28 MUST require legacy storage permissions",
                MainActivity.requiresLegacyStorageRuntimePermissions(sdkInt = sdk, targetSdkVersion = 28)
            )
            assertFalse(
                "API $sdk with targetSdk=28 and both denied MUST report hasEffectiveStoragePermission=false",
                MainActivity.hasEffectiveStoragePermission(sdkInt = sdk, targetSdkVersion = 28, readGranted = false, writeGranted = false)
            )
            assertTrue(
                "API $sdk with targetSdk=28 and READ granted MUST report true",
                MainActivity.hasEffectiveStoragePermission(sdkInt = sdk, targetSdkVersion = 28, readGranted = true, writeGranted = false)
            )
            assertEquals(
                listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                MainActivity.collectMissingStoragePermissions(sdkInt = sdk, targetSdkVersion = 28, readGranted = false, writeGranted = false)
            )
        }

        // Only when BOTH sdkInt >= 33 AND targetSdk >= 33 are legacy permissions skipped
        assertFalse(MainActivity.requiresLegacyStorageRuntimePermissions(sdkInt = 33, targetSdkVersion = 33))
        assertTrue(MainActivity.hasEffectiveStoragePermission(sdkInt = 33, targetSdkVersion = 33, readGranted = false, writeGranted = false))
        assertEquals(emptyList<String>(), MainActivity.collectMissingStoragePermissions(sdkInt = 33, targetSdkVersion = 33, readGranted = false, writeGranted = false))
    }

    // =========================================================================
    // 5. BUG-014: Background TelemetryService restart on ACTION_SCREEN_ON guarded on API 30+
    // =========================================================================

    @Test
    fun bug014_rebindOnWakeGuardsBackgroundLocationFgsStartOnApi30PlusWhilePreservingPieAndActiveInstance() {
        // Android 9 Pie (API 28) & API 29: allowed on wake even without ACCESS_BACKGROUND_LOCATION
        assertTrue(ServiceHost.canStartLocationFgsFromWake(sdkInt = 28, hasBackgroundLocation = false, isAppInForeground = false))
        assertTrue(ServiceHost.canStartLocationFgsFromWake(sdkInt = 29, hasBackgroundLocation = false, isAppInForeground = false))

        // API 30+ in background WITHOUT ACCESS_BACKGROUND_LOCATION: MUST block FGS start (defer to foreground resume)
        for (sdk in listOf(30, 31, 33, 34)) {
            assertFalse(
                "API $sdk background wake without ACCESS_BACKGROUND_LOCATION must block FGS start",
                ServiceHost.canStartLocationFgsFromWake(sdkInt = sdk, hasBackgroundLocation = false, isAppInForeground = false)
            )
            assertTrue(
                "API $sdk background wake WITH ACCESS_BACKGROUND_LOCATION is allowed",
                ServiceHost.canStartLocationFgsFromWake(sdkInt = sdk, hasBackgroundLocation = true, isAppInForeground = false)
            )
            assertTrue(
                "API $sdk foreground wake is allowed",
                ServiceHost.canStartLocationFgsFromWake(sdkInt = sdk, hasBackgroundLocation = false, isAppInForeground = true)
            )
        }

        // Verify TelemetryService.rebindOnWake checks activeInstance first (live rebind) and guards start() with ACCESS_BACKGROUND_LOCATION
        val svcSrc = resolveMainFile("tools/hulauncher/service/TelemetryService.kt").readText(StandardCharsets.UTF_8)
        assertTrue(svcSrc.contains("active.postRebindOnMain()"))
        assertTrue(svcSrc.contains("Manifest.permission.ACCESS_BACKGROUND_LOCATION"))
        assertTrue(svcSrc.contains("ServiceHost.canStartLocationFgsFromWake"))
    }

    // =========================================================================
    // 6. CONCURRENCY-007: PendingRemoteViewsNavCoordinator removal cancellation & separate generation
    // =========================================================================

    @Test
    fun concurrency007_remoteViewsNavCoordinatorCancelsOnRemovedKeyAndIsolatesFromNavBitmapGen() {
        val coord = PendingRemoteViewsNavCoordinator()

        // 1. Removing pending notification key cancels in-flight parse (prevents ghost HUD!)
        val gen1 = coord.beginParse("0|ru.yandex.yandexmaps|101|null|1001")
        assertTrue(coord.isStillValid(gen1, "0|ru.yandex.yandexmaps|101|null|1001"))
        assertFalse("Unrelated key removal must NOT cancel pending parse", coord.cancelIfKeyMatches("0|other|999"))
        assertTrue(coord.isStillValid(gen1, "0|ru.yandex.yandexmaps|101|null|1001"))
        assertTrue("Removing matching key MUST cancel pending parse", coord.cancelIfKeyMatches("0|ru.yandex.yandexmaps|101|null|1001"))
        assertFalse("Cancelled worker job must abort", coord.isStillValid(gen1, "0|ru.yandex.yandexmaps|101|null|1001"))
        assertFalse("Cancelled Main-thread commit must abort (no ghost HUD)", coord.tryCommit(gen1, "0|ru.yandex.yandexmaps|101|null|1001"))

        // 2. Newer queued RemoteViews parse supersedes older parse AND is unaffected by external navBitmapGen bumps
        val genOld = coord.beginParse("0|ru.yandex.yandexmaps|101|null|1001")
        val genNew = coord.beginParse("0|ru.yandex.yandexmaps|101|null|1001")
        assertFalse("Older parse cannot commit after newer parse queued", coord.tryCommit(genOld, "0|ru.yandex.yandexmaps|101|null|1001"))
        assertTrue("Newer parse remains valid independently of navBitmapGen", coord.isStillValid(genNew, "0|ru.yandex.yandexmaps|101|null|1001"))
        assertTrue("Newer parse commits cleanly", coord.tryCommit(genNew, "0|ru.yandex.yandexmaps|101|null|1001"))
        assertFalse("Double commit rejected", coord.tryCommit(genNew, "0|ru.yandex.yandexmaps|101|null|1001"))

        // 3. Direct non-RemoteViews nav update cancels any pending RemoteViews parse via cancelAll()
        val genDirect = coord.beginParse("0|ru.yandex.yandexmaps|101|null|1001")
        coord.cancelAll()
        assertFalse(coord.isStillValid(genDirect, "0|ru.yandex.yandexmaps|101|null|1001"))

        // 4. Verify MediaNotificationListener uses remoteViewsNavCoord (never navBitmapGen) in dispatchRemoteViewsNavParseAsync
        val listenerSrc = resolveMainFile("tools/hulauncher/service/MediaNotificationListener.kt").readText(StandardCharsets.UTF_8)
        assertTrue(listenerSrc.contains("remoteViewsNavCoord.cancelIfKeyMatches(sbn.key)"))
        assertTrue(listenerSrc.contains("remoteViewsNavCoord.beginParse(key)"))
        assertTrue(listenerSrc.contains("remoteViewsNavCoord.tryCommit(rvGen, key)"))
    }

    // =========================================================================
    // 7. CONCURRENCY-008: RadioController ignores stale OEM freq broadcast during pendingDeferredPlay
    // =========================================================================

    @Test
    fun concurrency008_staleOemFreqDuringPendingDeferredPlayDoesNotRevertUiOrClearPendingSync() {
        var nowMs = 1_000L
        val savedFreqs = ArrayList<Double>()
        val dispatchedCmds = ArrayList<RadioServiceCommand>()
        val scheduledTasks = ArrayList<Pair<Long, () -> Unit>>()

        val ctrl = RadioController(
            initialFreqTenths = 1023,
            onSaveLastFreqMhz = { savedFreqs.add(it) },
            onDispatchCommand = { dispatchedCmds.add(it) },
            scheduler = { delayMs, block -> scheduledTasks.add(delayMs to block) },
            clockMs = { nowMs },
            onTerminateBroadcast = {}
        )

        // 1. Start playing 102.3, then mute (arms TERMINATE_SETTLE_MS = 350ms window)
        ctrl.setFrequencyTenths(1023)
        assertTrue(ctrl.state.value.isPlaying)
        ctrl.togglePlayMute()
        assertFalse(ctrl.state.value.isPlaying)

        // 2. Within TERMINATE_SETTLE_MS (at +100ms), tune to 105.3 MHz -> enters pendingDeferredPlay = true!
        nowMs += 100L
        savedFreqs.clear()
        dispatchedCmds.clear()
        scheduledTasks.clear()
        ctrl.setFrequencyTenths(1053)
        assertEquals(1053, ctrl.state.value.freqTenths)
        assertTrue(ctrl.state.value.isPlaying)
        assertEquals(listOf(105.3), savedFreqs)
        assertTrue("Deferred tune must not dispatch before settle delay", dispatchedCmds.isEmpty())
        assertEquals(1, scheduledTasks.size)

        // 3. Dying GalaRadio emits stale 102.3 MHz broadcast BEFORE deferred tune dispatches!
        nowMs += 50L
        ctrl.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, freqStr = "102.3")
        assertEquals("Stale pre-dispatch OEM broadcast MUST NOT revert UI freqTenths", 1053, ctrl.state.value.freqTenths)
        assertEquals("Stale pre-dispatch OEM broadcast MUST NOT overwrite PrefsStore", listOf(105.3), savedFreqs)

        // 4. Advance clock past settle delay and run deferred tune dispatch
        val (delayMs, deferredTask) = scheduledTasks.removeAt(0)
        nowMs += delayMs
        deferredTask.invoke()
        assertTrue("Deferred tune command must now dispatch", dispatchedCmds.isNotEmpty())
        assertEquals(1053, ctrl.state.value.freqTenths)

        // 5. Verify pendingOemSyncTenths was NOT cleared by stale pre-dispatch echo:
        // opening GalaRadio app still schedules reassert timers for 105.3!
        scheduledTasks.clear()
        ctrl.onRadioAppOpened()
        assertTrue("pendingOemSyncTenths must survive stale pre-dispatch echo so onRadioAppOpened re-asserts", scheduledTasks.isNotEmpty())

        // 6. Once pendingDeferredPlay is false and sync window closes, genuine hardware frequency update works normally!
        nowMs += RadioController.OEM_OPEN_WINDOW_MS + 100L
        ctrl.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, freqStr = "107.1")
        assertEquals("Genuine hardware freq update must apply after deferred play completes", 1071, ctrl.state.value.freqTenths)
        assertEquals(107.1, savedFreqs.last(), 1e-6)
    }

    // =========================================================================
    // 8. CONCURRENCY-009: Cold-boot 4h Trip A auto-archive resolves avgFuel from fuel_fillups.json
    // =========================================================================

    @Test
    fun concurrency009_coldBootTripAutoArchiveResolvesAvgFuelFromDiskWhenFillupsStateNotYetHydrated() {
        val tmpDir = Files.createTempDirectory("lane_b_conc009_").toFile()
        try {
            val fillupsFile = File(tmpDir, TripHistoryStore.FILLUPS_FILENAME)
            val seeded = listOf(
                FuelFillupRecord(odometerKm = 100_000.0, liters = 40.0, timestampEpochMs = 1_700_000_000_000L),
                FuelFillupRecord(odometerKm = 100_500.0, liters = 45.0, timestampEpochMs = 1_700_100_000_000L)
            )
            val expectedAvg = requireNotNull(FuelEconomyEstimator.averageManualLPer100Km(seeded))
            fillupsFile.writeText(FuelEconomyEstimator.encodeFillupsJson(seeded), StandardCharsets.UTF_8)

            // Pre-hydration cold boot: liveFillups StateFlow is emptyList(), disk file has >=2 fill-ups -> MUST resolve expectedAvg!
            val resolvedFromDisk = LacettiRootBridge.resolveFillupsAvgFuelForAutoArchive(
                liveFillups = emptyList(),
                fillupsFile = fillupsFile
            )
            assertNotNull("Cold-boot auto-archive MUST resolve avgFuel from fuel_fillups.json", resolvedFromDisk)
            assertEquals(expectedAvg, resolvedFromDisk!!, 1e-6)

            // Post-hydration live fill-ups take precedence without disk discrepancy
            val liveNewer = listOf(
                FuelFillupRecord(odometerKm = 200_000.0, liters = 30.0, timestampEpochMs = 1_700_200_000_000L),
                FuelFillupRecord(odometerKm = 200_400.0, liters = 32.0, timestampEpochMs = 1_700_300_000_000L)
            )
            val expectedLive = requireNotNull(FuelEconomyEstimator.averageManualLPer100Km(liveNewer))
            assertEquals(
                expectedLive,
                LacettiRootBridge.resolveFillupsAvgFuelForAutoArchive(liveNewer, fillupsFile)!!,
                1e-6
            )

            // Single live fill-up returns null without misreading older disk entries
            assertNull(
                LacettiRootBridge.resolveFillupsAvgFuelForAutoArchive(listOf(liveNewer.first()), fillupsFile)
            )

            // Missing file returns null safely
            assertNull(
                LacettiRootBridge.resolveFillupsAvgFuelForAutoArchive(emptyList(), File(tmpDir, "missing.json"))
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 9. PROTO-004: ObdBleAndroidRuntime registers ACTION_STATE_CHANGED with RECEIVER_EXPORTED
    // =========================================================================

    @Test
    fun proto004_obdBleAndroidRuntimeRegistersBtStateReceiverExportedWithNarrowFilter() {
        assertEquals(
            "BluetoothAdapter.ACTION_STATE_CHANGED system broadcast must use RECEIVER_EXPORTED on API 33+",
            ContextCompat.RECEIVER_EXPORTED,
            AndroidObdActorRuntime.BT_STATE_RECEIVER_FLAGS
        )
        val runtimeSrc = resolveMainFile("tools/hulauncher/service/ObdBleAndroidRuntime.kt").readText(StandardCharsets.UTF_8)
        assertTrue(runtimeSrc.contains("IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)"))
        assertTrue(runtimeSrc.contains("BT_STATE_RECEIVER_FLAGS"))
        assertFalse(
            "ObdBleAndroidRuntime must not register BluetoothAdapter.ACTION_STATE_CHANGED with RECEIVER_NOT_EXPORTED",
            runtimeSrc.contains("ContextCompat.RECEIVER_NOT_EXPORTED")
        )
        assertTrue(
            "btStateReceiver must keep explicit action guard",
            runtimeSrc.contains("if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return")
        )
    }
}
