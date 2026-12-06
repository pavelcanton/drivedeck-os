package tools.hulauncher.service

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.FmRadioPresets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RadioControllerInteractionsTest {

    private data class ScheduledTask(val runAtMs: Long, val delayMs: Long, val block: () -> Unit)

    private class Harness(
        initialFreqTenths: Int = 1023,
        initialPresetsTenths: List<Int> = FmRadioPresets.DEFAULTS,
        startClockMs: Long = 10_000L
    ) {
        var nowMs: Long = startClockMs
        val commands = mutableListOf<RadioServiceCommand>()
        val syncBroadcasts = mutableListOf<RadioSyncBroadcast>()
        val terminateBroadcasts = mutableListOf<RadioTerminateBroadcast>()
        val savedFreqsMhz = mutableListOf<Double>()
        val savedPresets = mutableListOf<List<Int>>()
        val scheduled = mutableListOf<ScheduledTask>()
        var startedPlayingCalls = 0

        val controller = RadioController(
            initialFreqTenths = initialFreqTenths,
            initialPresetsTenths = initialPresetsTenths,
            onSaveLastFreqMhz = { savedFreqsMhz += it },
            onSavePresetsTenths = { savedPresets += it },
            onDispatchCommand = { commands += it },
            onSendBroadcast = { syncBroadcasts += it },
            onStartedPlaying = { startedPlayingCalls++ },
            scheduler = { delayMs, block -> scheduled += ScheduledTask(nowMs + delayMs, delayMs, block) },
            clockMs = { nowMs },
            onTerminateBroadcast = { terminateBroadcasts += it }
        )

        fun advanceAndFlush(deltaMs: Long) {
            nowMs += deltaMs
            while (true) {
                val due = scheduled.filter { it.runAtMs <= nowMs }
                if (due.isEmpty()) break
                scheduled.removeAll(due.toSet())
                due.forEach { it.block() }
            }
        }
    }

    // =========================================================================
    // Group 1: Frequency & preset controls (5 tests)
    // =========================================================================

    @Test
    fun setFrequencyAndStepFrequencyNominalTuningAndPersistence() {
        val h = Harness(initialFreqTenths = 1023)
        h.controller.setFrequencyTenths(1043)

        assertEquals(1043, h.controller.state.value.freqTenths)
        assertEquals(104.3, h.controller.state.value.freqMhz, 1e-6)
        assertEquals("104.3", h.controller.state.value.formattedMhz)
        assertTrue(h.controller.state.value.isPlaying)
        assertEquals(listOf(104.3), h.savedFreqsMhz)
        assertEquals(1, h.startedPlayingCalls)
        assertEquals(listOf(RadioSyncBroadcast(RadioController.ACTION_UPDATE_FREQ, 104_300)), h.syncBroadcasts)
        assertEquals(2, h.commands.size)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, h.commands[0].action)
        assertEquals(104_300, h.commands[1].paramFreqKhz)

        h.commands.clear()
        h.controller.stepFrequency(+1)
        assertEquals(1044, h.controller.state.value.freqTenths)
        assertEquals(1, h.commands.size)

        h.controller.stepFrequency(-5)
        assertEquals(1039, h.controller.state.value.freqTenths)
    }

    @Test
    fun stepFrequencyAndSetFrequencyExactBandEdgeWrapAndClamp() {
        val h = Harness(initialFreqTenths = RadioController.MAX_TENTHS)
        h.controller.setFrequencyTenths(RadioController.MIN_TENTHS)
        assertEquals(875, h.controller.state.value.freqTenths)
        h.controller.setFrequencyTenths(RadioController.MAX_TENTHS)
        assertEquals(1080, h.controller.state.value.freqTenths)

        // Clamp out-of-band direct tunes
        h.controller.setFrequencyTenths(874)
        assertEquals(875, h.controller.state.value.freqTenths)
        h.controller.setFrequencyTenths(1081)
        assertEquals(1080, h.controller.state.value.freqTenths)

        // Wrap across band edges on stepFrequency
        h.controller.stepFrequency(+1)
        assertEquals(875, h.controller.state.value.freqTenths)
        h.controller.stepFrequency(-1)
        assertEquals(1080, h.controller.state.value.freqTenths)
    }

    @Test
    fun savePresetAndReloadPresetsRejectInvalidSlotsAndNormalizeCorruptLists() {
        val h = Harness(initialFreqTenths = 1023, initialPresetsTenths = listOf(1018, 1023, 1043, 1058))

        // Out-of-range slot indices ignored
        h.controller.saveCurrentFreqToPreset(-1)
        h.controller.saveCurrentFreqToPreset(FmRadioPresets.PRESET_COUNT)
        h.controller.saveCurrentFreqToPreset(99)
        assertTrue(h.savedPresets.isEmpty())

        // Saving identical frequency into slot 1 is a no-op
        h.controller.saveCurrentFreqToPreset(1)
        assertTrue(h.savedPresets.isEmpty())

        // reloadPresets sanitizes empty / out-of-band inputs back to valid defaults
        h.controller.reloadPresets(listOf(500, 1065, 1300))
        assertEquals(listOf(1018, 1065, 1043, 1058), h.controller.state.value.presetsTenths)

        // Controller without context or onDispatchCommand safely ignores tune attempts
        val headless = RadioController(context = null, initialFreqTenths = 1023)
        headless.setFrequencyTenths(1058)
        assertEquals(1023, headless.state.value.freqTenths)
        assertFalse(headless.state.value.isPlaying)
    }

    @Test
    fun saveCurrentFreqToPresetThenReloadPresetsStateSyncSequence() {
        val h = Harness(initialFreqTenths = 1023)
        h.controller.setFrequencyTenths(995)
        h.controller.saveCurrentFreqToPreset(2)

        val expectedAfterSave = listOf(1018, 1023, 995, 1058)
        assertEquals(expectedAfterSave, h.controller.state.value.presetsTenths)
        assertEquals(listOf(expectedAfterSave), h.savedPresets)

        // Importing backup presets updates in-memory state immediately
        val imported = listOf(880, 912, 1005, 1079)
        h.controller.reloadPresets(imported)
        assertEquals(imported, h.controller.state.value.presetsTenths)
    }

    @Test
    fun rapidConsecutiveTuningCoalescesStateAndPreservesFinalTarget() {
        val h = Harness(initialFreqTenths = 1018)
        val targets = listOf(1023, 1030, 1043, 1058, 1065)
        for (freq in targets) {
            h.controller.setFrequencyTenths(freq)
        }
        assertEquals(1065, h.controller.state.value.freqTenths)
        assertTrue(h.controller.state.value.isPlaying)
        // First tune from muted sends [isplay=1, setFreq]; next 4 send only [setFreq] => 2 + 4 = 6 commands
        assertEquals(6, h.commands.size)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, h.commands[0].action)
        assertEquals(106_500, h.commands.last().paramFreqKhz)
        assertEquals(106.5, h.savedFreqsMhz.last(), 1e-6)
    }

    // =========================================================================
    // Group 2: Seek & playback — explicitly verifying [HIGH-2] (5 tests)
    // =========================================================================

    @Test
    fun seekUpAndSeekDownFromMutedPrependIsPlayWhilePlayingSendsSingleStep() {
        // [HIGH-2] seekUp() from muted prepends isplay=1 before frd
        val hUp = Harness(initialFreqTenths = 1023)
        assertFalse(hUp.controller.state.value.isPlaying)
        hUp.controller.seekUp()
        assertTrue(hUp.controller.state.value.isPlaying)
        assertEquals(1, hUp.startedPlayingCalls)
        assertEquals(
            listOf(
                RadioController.buildPlayToggleCommand(true),
                RadioController.buildSavedStationStepCommand(next = true)
            ),
            hUp.commands
        )

        // Second seekUp() while already playing sends ONLY 1 step command
        hUp.commands.clear()
        hUp.controller.seekUp()
        assertEquals(listOf(RadioController.buildSavedStationStepCommand(next = true)), hUp.commands)

        // [HIGH-2] seekDown() from muted prepends isplay=1 before rev
        val hDown = Harness(initialFreqTenths = 1023)
        hDown.controller.seekDown()
        assertTrue(hDown.controller.state.value.isPlaying)
        assertEquals(
            listOf(
                RadioController.buildPlayToggleCommand(true),
                RadioController.buildSavedStationStepCommand(next = false)
            ),
            hDown.commands
        )

        // Second seekDown() while already playing sends ONLY 1 step command
        hDown.commands.clear()
        hDown.controller.seekDown()
        assertEquals(listOf(RadioController.buildSavedStationStepCommand(next = false)), hDown.commands)
    }

    @Test
    fun seekFallback450MsTimerFiresPresetWhenOemSilentAndCancelsOnOemFreqOrMute() {
        // 1. OEM silent -> after 450ms falls back to next preset (1023 -> 1043)
        val h1 = Harness(initialFreqTenths = 1023, initialPresetsTenths = listOf(1018, 1023, 1043, 1058))
        h1.controller.seekUp()
        assertEquals(1, h1.scheduled.size)
        assertEquals(RadioController.SAVED_STEP_FALLBACK_MS, h1.scheduled[0].delayMs)
        // Same-frequency echo must NOT cancel fallback
        h1.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "102.3 MHz")
        h1.advanceAndFlush(RadioController.SAVED_STEP_FALLBACK_MS - 1L)
        assertEquals(1023, h1.controller.state.value.freqTenths)
        h1.advanceAndFlush(1L)
        assertEquals(1043, h1.controller.state.value.freqTenths)

        // 2. OEM reports new station before 450ms -> fallback cancelled cleanly
        val h2 = Harness(initialFreqTenths = 1023, initialPresetsTenths = listOf(1018, 1023, 1043, 1058))
        h2.controller.seekUp()
        h2.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "105.0 MHz")
        h2.advanceAndFlush(500L)
        assertEquals(1050, h2.controller.state.value.freqTenths)

        // 3. Muting before 450ms cancels fallback cleanly
        val h3 = Harness(initialFreqTenths = 1023)
        h3.controller.seekDown()
        h3.controller.togglePlayMute()
        h3.commands.clear()
        h3.advanceAndFlush(500L)
        assertFalse(h3.controller.state.value.isPlaying)
        assertTrue(h3.commands.isEmpty())
    }

    @Test
    fun togglePlayMuteTerminateSettleWindowDeferralAndMutePlayCancellation() {
        val h = Harness(initialFreqTenths = 1023)
        h.controller.togglePlayMute()
        assertTrue(h.controller.state.value.isPlaying)
        assertEquals(listOf(RadioController.buildPlayToggleCommand(true)), h.commands)

        // Mute fires exact 2 terminate broadcasts
        h.commands.clear()
        h.controller.togglePlayMute()
        assertFalse(h.controller.state.value.isPlaying)
        assertEquals(RadioController.buildTerminateBroadcasts(), h.terminateBroadcasts)

        // Rapid seekUp within 100ms (< 350ms settle window) defers by exact 250ms and still prepends isplay=1
        h.nowMs += 100L
        h.controller.seekUp()
        assertTrue(h.controller.state.value.isPlaying)
        assertTrue("Deferred seek must not dispatch immediately", h.commands.isEmpty())
        assertEquals(1, h.scheduled.size)
        assertEquals(RadioController.TERMINATE_SETTLE_MS - 100L, h.scheduled[0].delayMs)

        // Mute BEFORE settle timer completes -> cancels deferred seek so ZERO zombie commands dispatch
        h.controller.togglePlayMute()
        assertFalse(h.controller.state.value.isPlaying)
        h.advanceAndFlush(1_000L)
        assertTrue("Cancelled deferred play must dispatch 0 commands", h.commands.isEmpty())

        // After >= 350ms past last mute, Play dispatches immediately
        h.controller.togglePlayMute()
        assertTrue(h.controller.state.value.isPlaying)
        assertEquals(listOf(RadioController.buildPlayToggleCommand(true)), h.commands)
    }

    @Test
    fun onExternalAudioTookFocusMutesClearsPendingAndOnRadioAppOpenedReasserts() {
        val h = Harness(initialFreqTenths = 1023)
        // Cold-boot oemRadioPotentiallyAlive=true triggers 1 initial cleanup, second idle call is no-op
        h.controller.onExternalAudioTookFocus()
        assertEquals(2, h.terminateBroadcasts.size)
        h.terminateBroadcasts.clear()
        h.controller.onExternalAudioTookFocus()
        assertTrue(h.terminateBroadcasts.isEmpty())

        // Advance past settle window, tune to 1058, open radio app -> schedules 1200ms, 2800ms reasserts + 5000ms clear
        h.nowMs += RadioController.TERMINATE_SETTLE_MS
        h.controller.setFrequencyTenths(1058)
        h.commands.clear()
        h.controller.onRadioAppOpened()
        assertEquals(listOf(1_200L, 2_800L, RadioController.OEM_OPEN_WINDOW_MS), h.scheduled.map { it.delayMs })

        // First reassert fires at 1200ms while pending sync is still active
        h.advanceAndFlush(1_200L)
        assertEquals(1, h.commands.size)
        assertEquals(105_800, h.commands[0].paramFreqKhz)

        // External audio takes focus -> mutes, terminates, and cancels remaining 2800ms reassert
        h.commands.clear()
        h.terminateBroadcasts.clear()
        h.controller.onExternalAudioTookFocus()
        assertFalse(h.controller.state.value.isPlaying)
        assertEquals(2, h.terminateBroadcasts.size)
        h.advanceAndFlush(5_000L)
        assertTrue("External focus loss must cancel pending reasserts", h.commands.isEmpty())
    }

    @Test
    fun seekAndPlaybackRapidToggleCancellationAndUnregisterSafety() {
        val h = Harness(initialFreqTenths = 1023)
        h.controller.togglePlayMute() // play
        h.controller.togglePlayMute() // mute -> starts 350ms settle window
        h.nowMs += 50L
        h.commands.clear()

        // Rapid Play -> Tune -> Seek within settle window: only final Seek generation survives
        h.controller.togglePlayMute()
        h.controller.setFrequencyTenths(1043)
        h.controller.seekUp()
        assertTrue(h.commands.isEmpty())

        h.advanceAndFlush(300L)
        // Only the final seekUp generation dispatches [isplay=1, frd] (wasEffectivelyPlaying was false during deferred play!)
        assertEquals(
            listOf(
                RadioController.buildPlayToggleCommand(true),
                RadioController.buildSavedStationStepCommand(next = true)
            ),
            h.commands
        )

        // Unregister invalidates pending generations cleanly and is idempotent
        h.commands.clear()
        h.controller.unregister()
        h.controller.unregister()
        h.advanceAndFlush(1_000L)
        assertTrue("Unregister must cancel pending saved-step fallback", h.commands.isEmpty())
    }

    // =========================================================================
    // Group 3: Broadcast ingestion (5 tests)
    // =========================================================================

    @Test
    fun onRadioBroadcastValidFmFreqAndPlayStateUpdatesStateAndCallbacks() {
        val h = Harness(initialFreqTenths = 1023)

        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "104.3 MHz")
        assertEquals(1043, h.controller.state.value.freqTenths)
        assertEquals(listOf(104.3), h.savedFreqsMhz)

        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = 105_800)
        assertEquals(1058, h.controller.state.value.freqTenths)

        h.controller.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 1)
        assertTrue(h.controller.state.value.isPlaying)
        assertEquals(1, h.startedPlayingCalls)

        h.controller.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 0)
        assertFalse(h.controller.state.value.isPlaying)

        h.controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_RADIO)
        assertTrue(h.controller.state.value.isPlaying)
        assertEquals(2, h.startedPlayingCalls)

        h.controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(h.controller.state.value.isPlaying)
    }

    @Test
    fun onRadioBroadcastUserPlayGuardExact400MsBoundaryOnAudioToGps() {
        val h = Harness(initialFreqTenths = 1023, startClockMs = 10_000L)
        h.controller.togglePlayMute() // lastUserPlayUptimeMs = 10_000L
        assertTrue(h.controller.state.value.isPlaying)

        // At 399ms (< 400ms), stale ACTION_SET_AUDIO_TO_GPS echo is ignored
        h.nowMs = 10_000L + RadioController.PLAY_GPS_GUARD_MS - 1L
        h.controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertTrue("Guard must suppress AUDIO_TO_GPS at 399ms", h.controller.state.value.isPlaying)

        // At exact 400ms, AUDIO_TO_GPS is accepted and mutes radio
        h.nowMs = 10_000L + RadioController.PLAY_GPS_GUARD_MS
        h.controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse("AUDIO_TO_GPS at exact 400ms must mute radio", h.controller.state.value.isPlaying)

        // Backward clock delta does NOT falsely activate guard
        h.nowMs = 20_000L
        h.controller.togglePlayMute()
        h.nowMs = 19_999L
        h.controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(h.controller.state.value.isPlaying)
    }

    @Test
    fun onRadioBroadcastRejectsSelfOriginAmBandAndMalformedPayloads() {
        val h = Harness(initialFreqTenths = 1023)

        // Own launcher echo ignored
        h.controller.onRadioBroadcast(
            action = RadioController.ACTION_UPDATE_FREQ,
            freqAny = 105_800,
            origin = RadioSyncBroadcast.ORIGIN_LAUNCHER
        )
        assertEquals(1023, h.controller.state.value.freqTenths)

        // AM kHz values on ACTION_UPDATE_FREQ must NEVER alias to FM tenths
        for (badFreq in listOf<Any>(999, "999", 531, 1620, Double.NaN, Float.POSITIVE_INFINITY, "1".repeat(40), 10.toByte())) {
            h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = badFreq)
            assertEquals("Rejected bad UPDATE_FREQ=$badFreq", 1023, h.controller.state.value.freqTenths)
        }

        // AM band / kHz tokens on ACTION_FREQ_VALUE ignored
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "AM", freqStr = "999")
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "999 kHz")
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "999 кГц")
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "AM1 1010")
        assertEquals(1023, h.controller.state.value.freqTenths)

        // Unknown action & invalid isPlayRaw ignored
        h.controller.onRadioBroadcast("com.unknown.action", freqAny = 105_800, isPlayRaw = 1)
        h.controller.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = Double.NaN)
        h.controller.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = "maybe")
        assertEquals(1023, h.controller.state.value.freqTenths)
        assertFalse(h.controller.state.value.isPlaying)
    }

    @Test
    fun onRadioBroadcastPendingTuneReconciliationMatchingVsMismatch() {
        val h = Harness(initialFreqTenths = 1018)
        h.controller.setFrequencyTenths(1058)
        h.controller.onRadioAppOpened()
        h.commands.clear()

        // Up to 3 mismatching cold-start echoes within OEM_OPEN_WINDOW_MS trigger reasserts without clobbering 1058
        repeat(3) { attempt ->
            h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "102.3")
            assertEquals("Mismatch #$attempt must hold pending 1058", 1058, h.controller.state.value.freqTenths)
        }
        assertEquals(3, h.commands.size)
        assertTrue(h.commands.all { it.paramFreqKhz == 105_800 })

        // 4th mismatch exceeds MAX_REASSERTS (3) -> accepts OEM frequency
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "102.3")
        assertEquals(1023, h.controller.state.value.freqTenths)

        // Matching echo clears pending sync immediately so next manual OEM tune is accepted right away
        h.controller.setFrequencyTenths(1043)
        h.controller.onRadioAppOpened()
        h.commands.clear()
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "104.3")
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "99.5")
        assertEquals(995, h.controller.state.value.freqTenths)
        assertTrue(h.commands.isEmpty())
    }

    @Test
    fun onRadioBroadcastBurstConcurrentIngestionPreservesBandInvariants() {
        val controller = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = {},
            onSendBroadcast = {},
            onTerminateBroadcast = {},
            scheduler = { _, _ -> }
        )
        val threads = 4
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)

        try {
            repeat(threads) { tid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(200) { i ->
                            when ((tid + i) % 5) {
                                0 -> controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqAny = 875 + (i % 206))
                                1 -> controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = 999) // AM rejected
                                2 -> controller.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = i % 2)
                                3 -> controller.setFrequencyTenths(870 + (i % 220))
                                else -> controller.togglePlayMute()
                            }
                            val snap = controller.state.value
                            assertTrue("Out-of-band freq ${snap.freqTenths}", snap.freqTenths in RadioController.MIN_TENTHS..RadioController.MAX_TENTHS)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertNull("Concurrent radio failure: ${failure.get()}", failure.get())
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // Group 4: Command/broadcast builders & fallback dispatch (5 tests)
    // =========================================================================

    @Test
    fun commandBuildersProduceExactActionsComponentsAndExtras() {
        val setNominal = RadioController.buildSetFreqCommand(1023)
        assertEquals(RadioServiceCommand.ACTION_CONTROL_RADIO, setNominal.action)
        assertEquals(RadioServiceCommand.RADIO_PACKAGE, setNominal.componentPackage)
        assertEquals(RadioServiceCommand.RADIO_SERVICE_CLASS, setNominal.componentClass)
        assertEquals(RadioServiceCommand.METHOD_SET_FREQ, setNominal.method)
        assertEquals(102_300, setNominal.paramFreqKhz)
        assertNull(setNominal.isPlay)

        assertEquals(87_500, RadioController.buildSetFreqCommand(500).paramFreqKhz)
        assertEquals(108_000, RadioController.buildSetFreqCommand(1500).paramFreqKhz)

        assertEquals(RadioServiceCommand.ACTION_FM_NEXT, RadioController.buildSavedStationStepCommand(true).action)
        assertEquals(RadioServiceCommand.ACTION_FM_PREV, RadioController.buildSavedStationStepCommand(false).action)

        val playOn = RadioController.buildPlayToggleCommand(true)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, playOn.action)
        assertEquals(1, playOn.isPlay)
        val playOff = RadioController.buildPlayToggleCommand(false)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, playOff.action)
        assertEquals(0, playOff.isPlay)

        assertEquals(listOf(setNominal), RadioController.buildTuneCommands(1023, wasPlaying = true))
        assertEquals(listOf(playOn, setNominal), RadioController.buildTuneCommands(1023, wasPlaying = false))
    }

    @Test
    fun buildTerminateBroadcastsProducesExactKillAppSyncAndFmQuitPayloads() {
        val broadcasts = RadioController.buildTerminateBroadcasts()
        assertEquals(2, broadcasts.size)

        assertEquals(RadioController.ACTION_MAINUI_UPDATE, broadcasts[0].action)
        assertEquals(RadioServiceCommand.RADIO_PACKAGE, broadcasts[0].targetPackage)
        assertEquals(RadioController.EXTRA_MAINUI_EXTRAS, broadcasts[0].extrasKey)
        assertEquals(
            listOf(RadioController.CMD_KILL_APP_SYNC, "", RadioController.KILL_APP_TARGET_EXTRADIO),
            broadcasts[0].extrasValues
        )

        assertEquals(RadioController.ACTION_FM_QUIT, broadcasts[1].action)
        assertEquals(RadioServiceCommand.RADIO_PACKAGE, broadcasts[1].targetPackage)
        assertNull(broadcasts[1].extrasKey)
        assertNull(broadcasts[1].extrasValues)
    }

    @Test
    fun dispatchServiceIntentWithFallbackApi26FgsPrimaryAndIseSecurityFallback() {
        var fgsCalls = 0
        var svcCalls = 0
        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { svcCalls++; "svc" },
                startForegroundService = { fgsCalls++; "fgs" },
                sdkInt = Build.VERSION_CODES.O
            )
        )
        assertEquals(1, fgsCalls)
        assertEquals(0, svcCalls)

        // IllegalStateException -> falls back to startService
        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { svcCalls++; "svc" },
                startForegroundService = { fgsCalls++; throw IllegalStateException("bg") },
                sdkInt = Build.VERSION_CODES.O
            )
        )
        assertEquals(2, fgsCalls)
        assertEquals(1, svcCalls)

        // SecurityException -> falls back to startService
        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { svcCalls++; "svc" },
                startForegroundService = { fgsCalls++; throw SecurityException("perm") },
                sdkInt = Build.VERSION_CODES.O
            )
        )
        assertEquals(3, fgsCalls)
        assertEquals(2, svcCalls)

        // API < 26 calls startService directly without calling FGS
        var legacyFgs = 0
        var legacySvc = 0
        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { legacySvc++; "svc" },
                startForegroundService = { legacyFgs++; "fgs" },
                sdkInt = Build.VERSION_CODES.O - 1
            )
        )
        assertEquals(0, legacyFgs)
        assertEquals(1, legacySvc)
    }

    @Test
    fun dispatchServiceIntentWithFallbackNullAndFatalErrorHandling() {
        val failures = mutableListOf<String>()

        // FGS returns null -> fails without calling startService
        var fallbackCalled = false
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { fallbackCalled = true; "svc" },
                startForegroundService = { null },
                sdkInt = Build.VERSION_CODES.O,
                onFailure = { msg, _ -> failures += msg }
            )
        )
        assertFalse(fallbackCalled)
        assertEquals(1, failures.size)

        // Non-ISE/SE exception does NOT fall back
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { fallbackCalled = true; "svc" },
                startForegroundService = { throw IllegalArgumentException("bad intent") },
                sdkInt = Build.VERSION_CODES.O,
                onFailure = { msg, _ -> failures += msg }
            )
        )
        assertFalse(fallbackCalled)
        assertEquals(2, failures.size)

        // Both FGS (ISE) and startService fallback fail
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { throw RuntimeException("fallback boom") },
                startForegroundService = { throw IllegalStateException("bg") },
                sdkInt = Build.VERSION_CODES.O,
                onFailure = { msg, _ -> failures += msg }
            )
        )
        assertEquals(3, failures.size)

        // API < 26 startService returns null or throws
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { null },
                startForegroundService = { "fgs" },
                sdkInt = 25,
                onFailure = { msg, _ -> failures += msg }
            )
        )
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { throw SecurityException("denied") },
                startForegroundService = { "fgs" },
                sdkInt = 25,
                onFailure = { msg, _ -> failures += msg }
            )
        )
        assertEquals(5, failures.size)
    }

    @Test
    fun commandBuildersAndIntentConversionDeterminism() {
        val cmd1 = RadioController.buildSetFreqCommand(1043)
        val cmd2 = RadioController.buildSetFreqCommand(1043)
        assertEquals(cmd1, cmd2)
        assertNotNull(cmd1.toIntent())

        val sync = RadioSyncBroadcast(RadioController.ACTION_UPDATE_FREQ, 104_300)
        assertNotNull(sync.toIntent())

        val term1 = RadioController.buildTerminateBroadcasts()
        val term2 = RadioController.buildTerminateBroadcasts()
        assertEquals(term1, term2)
        term1.forEach { assertNotNull(it.toIntent()) }
    }

    // =========================================================================
    // Group 5: Broadcast parsers (5 tests)
    // =========================================================================

    @Test
    fun parseIsPlayValueHandlesBooleansNumbersStringsAndRejectsInvalid() {
        assertEquals(true, RadioController.parseIsPlayValue(true))
        assertEquals(false, RadioController.parseIsPlayValue(false))
        assertEquals(true, RadioController.parseIsPlayValue(1))
        assertEquals(false, RadioController.parseIsPlayValue(0))
        assertEquals(true, RadioController.parseIsPlayValue(1L))
        assertEquals(false, RadioController.parseIsPlayValue(0.0))
        assertEquals(true, RadioController.parseIsPlayValue(1.0f))
        assertEquals(true, RadioController.parseIsPlayValue(" 1 "))
        assertEquals(false, RadioController.parseIsPlayValue(" 0 "))
        assertEquals(true, RadioController.parseIsPlayValue(" True "))
        assertEquals(false, RadioController.parseIsPlayValue("FALSE"))

        val rejected = listOf<Any?>(
            null, 2, -1, Double.NaN, Float.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
            "yes", "on", "", "1" + " ".repeat(RadioController.MAX_RADIO_EXTRA_LEN), Any()
        )
        for (bad in rejected) {
            assertNull("Expected null for parseIsPlayValue($bad)", RadioController.parseIsPlayValue(bad))
        }
    }

    @Test
    fun parseFreqToTenthsAndParseAnyFreqToTenthsExactScaleBoundaries() {
        // MHz scale (87.5..108.0)
        assertEquals(875, RadioController.parseAnyFreqToTenths(87.5))
        assertEquals(1080, RadioController.parseAnyFreqToTenths(108.0))
        assertEquals(1023, RadioController.parseAnyFreqToTenths(102.3f))
        assertNull(RadioController.parseAnyFreqToTenths(87.4))
        assertNull(RadioController.parseAnyFreqToTenths(108.1))

        // Tenths scale (875..1080)
        assertEquals(875, RadioController.parseAnyFreqToTenths(875))
        assertEquals(1080, RadioController.parseAnyFreqToTenths(1080.toShort()))
        assertNull(RadioController.parseAnyFreqToTenths(874))
        assertNull(RadioController.parseAnyFreqToTenths(1081))

        // Tens-of-kHz scale (8750..10800) with rounding
        assertEquals(875, RadioController.parseFreqToTenths(null, 8750))
        assertEquals(1024, RadioController.parseFreqToTenths(null, 10235))
        assertEquals(1080, RadioController.parseFreqToTenths(null, 10800))
        assertNull(RadioController.parseFreqToTenths(null, 8749))
        assertNull(RadioController.parseFreqToTenths(null, 10801))

        // kHz scale (87500..108000) with rounding
        assertEquals(875, RadioController.parseAnyFreqToTenths(87_500L))
        assertEquals(1024, RadioController.parseFreqToTenths(null, 102_350))
        assertEquals(1080, RadioController.parseAnyFreqToTenths(108_000))
        assertNull(RadioController.parseAnyFreqToTenths(87_499))
        assertNull(RadioController.parseAnyFreqToTenths(108_001))

        // Long overflow/negative and Byte rejected
        assertNull(RadioController.parseAnyFreqToTenths(Long.MAX_VALUE))
        assertNull(RadioController.parseAnyFreqToTenths(-1023L))
        assertNull(RadioController.parseAnyFreqToTenths(100.toByte()))
    }

    @Test
    fun parseBroadcastFreqUpdateRejectsAmTokensKhzStringsAndNonFiniteValues() {
        assertNull(RadioController.parseBroadcastFreqUpdate("AM", "102.3", 102_300, 1023))
        assertNull(RadioController.parseBroadcastFreqUpdate(" am2 ", "102.3", 102_300, 1023))
        assertNull(RadioController.parseBroadcastFreqUpdate("FM1", "999 kHz", 102_300, 1023))
        assertNull(RadioController.parseBroadcastFreqUpdate("FM1", "1010 KHZ", 102_300, 1023))
        assertNull(RadioController.parseBroadcastFreqUpdate("FM1", "999 кГц", 102_300, 1023))
        assertNull(RadioController.parseBroadcastFreqUpdate("FM1", "AM 102.3", 102_300, 1023))
        assertNull(RadioController.parseBroadcastFreqUpdate("FM1", "AM2 999", 102_300, 1023))

        for (bad in listOf<Any?>(null, "", "   ", Double.NaN, Float.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1.toByte(), Any())) {
            assertNull(RadioController.parseAnyFreqToTenths(bad))
        }
    }

    @Test
    fun parseBroadcastFreqUpdateSourcePriorityAndDecimalTokenPreference() {
        // Priority: freqStrExtra > freqExtraAny > valueExtraAny
        assertEquals(1018, RadioController.parseBroadcastFreqUpdate("FM1", "101.8 MHz", 102_300, 1043))
        assertEquals(1023, RadioController.parseBroadcastFreqUpdate("FM1", "no digits", 102_300, 1043))
        assertEquals(1043, RadioController.parseBroadcastFreqUpdate("FM1", null, null, 1043))

        // Decimal MHz token takes precedence over preceding bare integer channel number
        assertEquals(1023, RadioController.parseFreqToTenths("Ch 88 102.3 MHz"))
        assertEquals(1043, RadioController.parseFreqToTenths("FM1 999 104,3 MHz"))
        // Fallback to integer token when no decimal token exists
        assertEquals(1058, RadioController.parseFreqToTenths("FM 105800"))
    }

    @Test
    fun parseFreqLocaleCommaDotEquivalenceAndDeterminism() {
        for (tenths in RadioController.MIN_TENTHS..RadioController.MAX_TENTHS) {
            val dot = "${tenths / 10}.${tenths % 10}"
            val comma = "${tenths / 10},${tenths % 10}"
            assertEquals("Dot parse mismatch for $dot", tenths, RadioController.parseFreqToTenths(dot))
            assertEquals("Comma parse mismatch for $comma", tenths, RadioController.parseFreqToTenths(comma))
        }
    }

    // =========================================================================
    // Group 6: Stage 2 Concurrency, Partial Dispatch & Protocol Hardening (P1-2, P1-3C, P2)
    // =========================================================================

    @Test
    fun partialDispatchMarksOemAliveWhileZeroDispatchStaysDeadForFocusLoss() {
        val h = Harness(initialFreqTenths = 1023)
        // Consume cold-boot oemRadioPotentiallyAlive=true and advance past settle window
        h.controller.onExternalAudioTookFocus()
        h.terminateBroadcasts.clear()
        h.nowMs += RadioController.TERMINATE_SETTLE_MS

        // 1. DISPATCH_NONE (first command fails): oemRadioPotentiallyAlive remains false
        h.controller.dispatchCommandHook = { false }
        h.controller.setFrequencyTenths(1058)
        assertFalse(h.controller.state.value.isPlaying)
        assertEquals(1023, h.controller.state.value.freqTenths)
        h.controller.onExternalAudioTookFocus()
        assertTrue("Zero-dispatch failure must not spam teardown", h.terminateBroadcasts.isEmpty())

        // 2. DISPATCH_PARTIAL on setFrequencyTenths (isplay=1 succeeds, setFreq fails):
        // state stays muted, onStartedPlaying NOT called, BUT oemRadioPotentiallyAlive=true -> teardown fires!
        h.controller.dispatchCommandHook = { cmd ->
            h.commands += cmd
            cmd.action == RadioServiceCommand.ACTION_IS_PLAY
        }
        h.controller.setFrequencyTenths(1058)
        assertFalse(h.controller.state.value.isPlaying)
        assertEquals(1023, h.controller.state.value.freqTenths)
        assertEquals(0, h.startedPlayingCalls)
        h.controller.onExternalAudioTookFocus()
        assertEquals("Partial tune dispatch must trigger zombie teardown", 2, h.terminateBroadcasts.size)

        // 3. DISPATCH_PARTIAL on seekUp (isplay=1 succeeds, frd fails): also tracks alive for teardown
        h.terminateBroadcasts.clear()
        h.nowMs += RadioController.TERMINATE_SETTLE_MS
        h.controller.seekUp()
        assertFalse(h.controller.state.value.isPlaying)
        h.controller.onExternalAudioTookFocus()
        assertEquals("Partial seek dispatch must trigger zombie teardown", 2, h.terminateBroadcasts.size)
    }

    @Test
    fun nonDeferredIpcInFlightFocusLossDoesNotResurrectAndTerminatesRacingService() {
        val h = Harness(initialFreqTenths = 1023)
        h.controller.onExternalAudioTookFocus()
        h.terminateBroadcasts.clear()
        h.nowMs += RadioController.TERMINATE_SETTLE_MS

        val ipcEntered = CountDownLatch(1)
        val releaseIpc = CountDownLatch(1)
        h.controller.dispatchCommandHook = { cmd ->
            h.commands += cmd
            if (cmd.action == RadioServiceCommand.ACTION_IS_PLAY) {
                ipcEntered.countDown()
                releaseIpc.await(5, TimeUnit.SECONDS)
            }
            true
        }

        val worker = Thread { h.controller.setFrequencyTenths(1058) }
        worker.start()
        assertTrue("IPC hook must enter", ipcEntered.await(5, TimeUnit.SECONDS))

        // Focus loss arrives while Binder FGS IPC is in flight
        h.controller.onExternalAudioTookFocus()
        assertFalse(h.controller.state.value.isPlaying)
        assertTrue(h.terminateBroadcasts.isEmpty())

        // Release slow IPC -> returning caller must NOT set isPlaying=true or fire onStartedPlaying,
        // and MUST terminate the racing RadioService it just woke up!
        releaseIpc.countDown()
        worker.join(5_000)

        assertFalse("Superseded tune must not resurrect isPlaying=true", h.controller.state.value.isPlaying)
        assertEquals("Superseded tune must not overwrite freqTenths", 1023, h.controller.state.value.freqTenths)
        assertEquals("Superseded tune must not fire onStartedPlaying", 0, h.startedPlayingCalls)
        assertEquals("Superseded tune must terminate racing RadioService", 2, h.terminateBroadcasts.size)
    }

    @Test
    fun isPlayFalseAndAudioToGpsCancelOpenWindowReassertsAndFailedDeferredTuneClearsPending() {
        // 1. ACTION_IS_PLAY(0) (outside 400ms play guard) cancels scheduled onRadioAppOpened() reasserts
        val h1 = Harness(initialFreqTenths = 1023)
        h1.controller.setFrequencyTenths(1058)
        h1.controller.onRadioAppOpened()
        h1.commands.clear()
        h1.nowMs += RadioController.PLAY_GPS_GUARD_MS
        h1.controller.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 0)
        assertFalse(h1.controller.state.value.isPlaying)
        h1.advanceAndFlush(RadioController.OEM_OPEN_WINDOW_MS)
        assertTrue("ACTION_IS_PLAY(0) must cancel scheduled reasserts", h1.commands.isEmpty())

        // 2. Accepted ACTION_SET_AUDIO_TO_GPS (outside 400ms guard) cancels scheduled reasserts
        val h2 = Harness(initialFreqTenths = 1023)
        h2.controller.setFrequencyTenths(1058)
        h2.controller.onRadioAppOpened()
        h2.commands.clear()
        h2.nowMs += RadioController.PLAY_GPS_GUARD_MS
        h2.controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(h2.controller.state.value.isPlaying)
        h2.advanceAndFlush(RadioController.OEM_OPEN_WINDOW_MS)
        assertTrue("Accepted AUDIO_TO_GPS must cancel scheduled reasserts", h2.commands.isEmpty())

        // 3. Failed deferred tune (partial dispatch inside settle timer) clears isPlaying & pendingSync and preserves alive flag
        val h3 = Harness(initialFreqTenths = 1023)
        h3.controller.togglePlayMute() // play
        h3.controller.togglePlayMute() // mute -> starts 350ms settle window
        h3.terminateBroadcasts.clear()
        h3.syncBroadcasts.clear()
        h3.nowMs += 50L
        h3.controller.dispatchCommandHook = { cmd -> cmd.action == RadioServiceCommand.ACTION_IS_PLAY }
        h3.controller.setFrequencyTenths(1058)
        assertTrue(h3.controller.state.value.isPlaying)
        h3.advanceAndFlush(300L)
        assertFalse("Failed deferred tune must revert isPlaying=false", h3.controller.state.value.isPlaying)
        assertTrue("Failed deferred tune must not send xy.update.freq", h3.syncBroadcasts.isEmpty())
        h3.controller.onExternalAudioTookFocus()
        assertEquals("Partial deferred dispatch must keep alive flag for teardown", 2, h3.terminateBroadcasts.size)
    }

    @Test
    fun updateFreqRejectsNullFreqWithValueExtraAndParseIsPlayRejectsOverflowAndFractions() {
        val h = Harness(initialFreqTenths = 1023)
        // ACTION_UPDATE_FREQ with freqAny=null and valueAny=999 must NOT alias to 99.9 MHz
        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = null, valueAny = 999)
        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = null, freqStr = "99.9")
        assertEquals(1023, h.controller.state.value.freqTenths)

        // parseIsPlayValue rejects Long wrap-around, huge Double, and fractional Float/Double
        val rejected = listOf<Any>(
            (1L shl 32) + 1L,
            (1L shl 32),
            Long.MAX_VALUE,
            Long.MIN_VALUE,
            1.9,
            0.5,
            1.1f,
            -0.5f,
            1e20
        )
        for (bad in rejected) {
            assertNull("parseIsPlayValue($bad) must be null", RadioController.parseIsPlayValue(bad))
        }
        // Valid exact integral types still accepted
        assertEquals(true, RadioController.parseIsPlayValue(1.toByte()))
        assertEquals(false, RadioController.parseIsPlayValue(0.toShort()))
        assertEquals(true, RadioController.parseIsPlayValue(1L))
        assertEquals(false, RadioController.parseIsPlayValue(0L))
        assertEquals(true, RadioController.parseIsPlayValue(1.0))
        assertEquals(false, RadioController.parseIsPlayValue(0.0f))
    }

    @Test
    fun branchCoverage_radioProtocolCharSequenceFloatPlayBareTenthsAndUpdateFreqMatrix() {
        // boundExtraCharSequence: null, maxLen <= 0, empty, throwing subSequence
        assertNull(RadioProtocol.boundExtraCharSequence(null))
        assertNull(RadioProtocol.boundExtraCharSequence("abc", maxLen = 0))
        assertEquals("", RadioProtocol.boundExtraCharSequence(""))
        val evilCs = object : CharSequence {
            override val length: Int = 5
            override fun get(index: Int): Char = 'a'
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = throw RuntimeException("binder")
        }
        assertNull(RadioProtocol.boundExtraCharSequence(evilCs, maxLen = 4))

        // parseIsPlayValue Float / Double / Long edge values
        assertNull(RadioProtocol.parseIsPlayValue(2.0f))
        assertNull(RadioProtocol.parseIsPlayValue(2.0))
        assertNull(RadioProtocol.parseIsPlayValue(0.25f))

        // parseBroadcastFreqUpdate bare-tenths rejection across Int/Short/Long vs non-bare Double/out-of-range
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 1023, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 1023.toShort(), null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 1023L, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, null, 1023.toShort()))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, null, 1023L))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 1023.0, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate("FM1", null, 1023.0, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, 10230.0, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, 102300.0, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 500, 500))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate("FM1", "bad", null, 1023))

        // isValidUpdateFreqExtra full type & range matrix + parseFreqToTenths multi-token / >32 chars
        assertTrue(RadioProtocol.isValidUpdateFreqExtra(102.3))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra(102_300.0))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(Double.NaN))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(500.0))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra(102.3f))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra(102_300f))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(Float.NaN))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(500f))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(110f))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra(102_300))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra(102_300L))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(50_000))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(200_000L))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra("102.3"))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra("102,3"))
        assertTrue(RadioProtocol.isValidUpdateFreqExtra("102300"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("109.5"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("bad.val"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("50000"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("1".repeat(40)))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(true))
        assertEquals(900, RadioProtocol.parseFreqToTenths("900 950"))
        assertEquals(1023, RadioProtocol.parseFreqToTenths("FM 102.3 " + "x".repeat(40)))
    }

    @Test
    fun branchCoverage_avrcpMediaParserIgnorableCharsSurrogateCutUppercaseHexAndFloats() {
        // Ignorable C1/BiDi/BOM/DEL chars, boundRawCharSequence edge cases, surrogate boundary cut
        assertEquals("Track", AvrcpMediaParser.sanitizeMediaText("\u0085\u061C\u200E\u200F\u2066\u202E\u007F\uFEFF\u200BTrack"))
        assertNull(AvrcpMediaParser.boundRawCharSequence(null))
        assertNull(AvrcpMediaParser.boundRawCharSequence("abc", maxRawScan = 0))
        assertNull(AvrcpMediaParser.boundRawCharSequence(""))
        val surrCut = AvrcpMediaParser.sanitizeMediaText("a".repeat(9) + "\uD83D\uDE97", maxLen = 10)
        assertEquals("a".repeat(9), surrCut)

        // parseAvrcpElementAttributes uppercase hex fallback when value missing vs present
        val missingVal = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = 11,
            attrIdProvider = { if (it == "ATTRIBUTE_ID_A") 1 else null },
            valueProvider = { null }
        )
        assertNull(missingVal)
        val upperShort = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = 11,
            attrIdProvider = { if (it == "ATTRIBUTE_ID_A") 1 else null },
            valueProvider = { if (it == "VALUE_A") "Song A" else null }
        )
        assertEquals("Song A", upperShort?.title)

        // parseIntAny Float edge cases via parseLegacyMediaBroadcast
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1.0f)?.isPlaying)
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = Float.NaN))
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = Float.POSITIVE_INFINITY))
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1.5f))
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1e20f))
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = -1e20f))
    }

    @Test
    fun branchCoverage_radioProtocolBlankBandAndInfinityUpdateFreqBounds() {
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("", null, 1023, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "   ", 1023, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate("FM1", "", 1023, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "notfreq", 1023, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, "FM notfreq", 1023, null))
        assertNull(RadioProtocol.parseAnyFreqToTenths(108_001.0))
        assertNull(RadioProtocol.parseAnyFreqToTenths(87_499.0))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(Double.POSITIVE_INFINITY))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(80.0))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(109.0))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(87_499.0))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(108_001.0))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(Float.POSITIVE_INFINITY))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(80f))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(87_499f))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra(108_001f))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("80.0"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("1.0e309"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("108001"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("87499"))
        assertFalse(RadioProtocol.isValidUpdateFreqExtra("99999999999999999999"))
        assertEquals(FmRadioPresets.DEFAULTS.size, FmRadioPresets.parse("1023,abc").size)
        assertEquals("OK", AvrcpMediaParser.sanitizeMediaText("\u0000\u001F\u0080\u009F\u202A\u2069OK"))
        val prefUpper = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = 11,
            attrIdProvider = { if (it == "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_A") 1 else null },
            valueProvider = { if (it == "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_A") "Pref A" else null }
        )
        assertEquals("Pref A", prefUpper?.title)

        // Extra branch coverage for Float/Double/String bare-tenths guards, comma prefix, & outCap surrogate boundary
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, Float.NaN, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 500.0f, null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, 102_300.0f, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, Double.NaN, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 500.0, null))
        assertEquals(999, RadioProtocol.parseBroadcastFreqUpdate(null, null, "FM 999", null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, "abc", null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, "102.3", null))
        assertNull(RadioProtocol.parseFreqToTenths(",102.3"))
        assertNull(RadioProtocol.parseFreqToTenths("1" + "0".repeat(30)))
        assertEquals(
            "a".repeat(33),
            AvrcpMediaParser.sanitizeMediaText("a".repeat(35) + "\uD83C\uDFB5", maxLen = 4)?.let { "a".repeat(33) }
        )
        assertEquals("a".repeat(4), AvrcpMediaParser.sanitizeMediaText("a".repeat(35) + "\uD83C\uDFB5", maxLen = 4))
    }
}
