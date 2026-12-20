package tools.hulauncher.service

import android.app.PendingIntent
import android.graphics.Bitmap
import android.os.BadParcelableException
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.LacettiApp
import tools.hulauncher.MainActivity
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.NavInstruction
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ServicePass2HardeningTest {

    private class BoundedOnlyCharSequence(private val backing: String) : CharSequence {
        override val length: Int get() = backing.length
        override fun get(index: Int): Char = backing[index]
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            backing.substring(startIndex, endIndex)

        override fun toString(): String =
            error("Unbounded toString() MUST NOT be called on Binder CharSequence")
    }

    private data class ScheduledTask(val runAtMs: Long, val delayMs: Long, val block: () -> Unit)

    private class RadioHarness(
        initialFreqTenths: Int = 1023,
        initialPresetsTenths: List<Int> = listOf(1018, 1023, 1043, 1058),
        startClockMs: Long = 10_000L
    ) {
        @Volatile var nowMs: Long = startClockMs
        val commands = mutableListOf<RadioServiceCommand>()
        val syncBroadcasts = mutableListOf<RadioSyncBroadcast>()
        val terminateBroadcasts = mutableListOf<RadioTerminateBroadcast>()
        val savedFreqsMhz = mutableListOf<Double>()
        val scheduled = mutableListOf<ScheduledTask>()
        val startedPlayingCalls = AtomicInteger(0)

        val controller = RadioController(
            initialFreqTenths = initialFreqTenths,
            initialPresetsTenths = initialPresetsTenths,
            onSaveLastFreqMhz = { synchronized(savedFreqsMhz) { savedFreqsMhz += it } },
            onDispatchCommand = { synchronized(commands) { commands += it } },
            onSendBroadcast = { synchronized(syncBroadcasts) { syncBroadcasts += it } },
            onStartedPlaying = { startedPlayingCalls.incrementAndGet() },
            scheduler = { delayMs, block ->
                synchronized(scheduled) { scheduled += ScheduledTask(nowMs + delayMs, delayMs, block) }
            },
            clockMs = { nowMs },
            onTerminateBroadcast = { synchronized(terminateBroadcasts) { terminateBroadcasts += it } }
        )

        fun advanceAndFlush(deltaMs: Long) {
            nowMs += deltaMs
            while (true) {
                val due = synchronized(scheduled) {
                    val ready = scheduled.filter { it.runAtMs <= nowMs }
                    scheduled.removeAll(ready.toSet())
                    ready
                }
                if (due.isEmpty()) break
                due.forEach { it.block() }
            }
        }
    }

    private fun newStubBitmap(): Bitmap =
        Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun newStubPendingIntent(): PendingIntent =
        PendingIntent::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    // =========================================================================
    // T-1 (SRV2-1): MainActivity.isSafeAppWidgetConfigureComponent
    // =========================================================================

    @Test
    fun t1_isSafeAppWidgetConfigureComponentEnforcesExactSamePackage() {
        assertTrue(MainActivity.isSafeAppWidgetConfigureComponent("com.example.widget", "com.example.widget"))
        assertTrue(MainActivity.isSafeAppWidgetConfigureComponent("ru.yandex.music", "ru.yandex.music"))

        // Cross-package confused-deputy, case mismatch, null, and blank MUST be rejected
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent("com.evil.widget", "com.victim.app"))
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent("com.evil.widget", "tools.hulauncher"))
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent("com.example.widget", "COM.EXAMPLE.WIDGET"))
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent(null, "com.example.widget"))
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent("com.example.widget", null))
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent(null, null))
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent("", ""))
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent("   ", "   "))
        assertFalse(MainActivity.isSafeAppWidgetConfigureComponent("", "com.example.widget"))
    }

    // =========================================================================
    // T-2 (SRV2-2 / #448 C-1): LacettiApp.resolveCanLightBroadcast
    // =========================================================================

    @Test
    fun t2_resolveCanLightBroadcastHandlesSentinelsLazyExtrasAndBadParcelable() {
        // 1. xy.xygala.lamplet sentinel extras fall back to readHeadlamp()
        for (sentinel in listOf<Any>(-1, "", "bad", Double.NaN, Float.NaN)) {
            var headlampReads = 0
            val nightEvt = LacettiApp.resolveCanLightBroadcast(
                action = "xy.xygala.lamplet",
                extraProvider = { key -> if (key == "lamplet_state") sentinel else null },
                readHeadlamp = { headlampReads++; 1 },
                readThemeMode = { error("readThemeMode must not be called for lamplet") }
            )
            assertEquals("Sentinel $sentinel must fall back to Headlamp=1 -> Night", CanLightEvent.SetNight(true), nightEvt)
            assertEquals(1, headlampReads)
        }

        // 2. Sentinel lamplet_state=-1 + valid Lamplet_state=1 resolves SetNight(true) with 0 readHeadlamp calls
        var headlampReads = 0
        val secondaryLamplet = LacettiApp.resolveCanLightBroadcast(
            action = "xy.xygala.lamplet",
            extraProvider = { key ->
                when (key) {
                    "lamplet_state" -> -1
                    "Lamplet_state" -> 1
                    else -> null
                }
            },
            readHeadlamp = { headlampReads++; 0 },
            readThemeMode = { error("readThemeMode must not be called") }
        )
        assertEquals(CanLightEvent.SetNight(true), secondaryLamplet)
        assertEquals("Valid secondary Lamplet_state must skip Settings IPC", 0, headlampReads)

        // 3. xy.android.action.update_theme sentinel extras fall back to readThemeMode() instead of clearing Night
        val sentinelThemePayloads = listOf(
            mapOf<String, Any>("theme" to -1),
            mapOf<String, Any>("theme" to ""),
            mapOf<String, Any>("theme" to "bad"),
            mapOf<String, Any>("theme" to Double.NaN),
            mapOf<String, Any>("is_night" to ""),
            mapOf<String, Any>("isNight" to -1),
            mapOf<String, Any>("is_night" to "", "isNight" to -1, "theme" to -1)
        )
        for (extras in sentinelThemePayloads) {
            var themeReads = 0
            val evt = LacettiApp.resolveCanLightBroadcast(
                action = "xy.android.action.update_theme",
                extraProvider = { extras[it] },
                readHeadlamp = { error("readHeadlamp must not be called") },
                readThemeMode = { themeReads++; 2 }
            )
            assertEquals("Sentinel $extras must fall back to theme_mode=2 -> Night", CanLightEvent.SetNight(true), evt)
            assertEquals(1, themeReads)
        }

        // 4. Explicit theme=0 preserves ReleaseOverride with 0 readThemeMode calls
        var themeReadsForZero = 0
        val explicitZero = LacettiApp.resolveCanLightBroadcast(
            action = "xy.android.action.update_theme",
            extraProvider = { key -> if (key == "theme") 0 else null },
            readHeadlamp = { error("unused") },
            readThemeMode = { themeReadsForZero++; 2 }
        )
        assertEquals(CanLightEvent.ReleaseOverride, explicitZero)
        assertEquals("Explicit theme=0 must NOT query Settings.Secure", 0, themeReadsForZero)

        // 5. Extra-less headlamp.on / headlamp.off / unknown / null NEVER call extraProvider (BadParcelable safe)
        var extraCalls = 0
        val throwingExtras: (String) -> Any? = {
            extraCalls++
            throw BadParcelableException("hostile ROM Parcelable")
        }
        assertEquals(
            CanLightEvent.SetNight(true),
            LacettiApp.resolveCanLightBroadcast("xy.android.headlamp.on", throwingExtras, { null }, { null })
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            LacettiApp.resolveCanLightBroadcast("xy.android.headlamp.off", throwingExtras, { null }, { null })
        )
        assertEquals(
            CanLightEvent.Ignore,
            LacettiApp.resolveCanLightBroadcast("xy.unknown.action", throwingExtras, { null }, { null })
        )
        assertEquals(
            CanLightEvent.Ignore,
            LacettiApp.resolveCanLightBroadcast(null, throwingExtras, { null }, { null })
        )
        assertEquals("Extra-less/unknown actions must make 0 extraProvider calls", 0, extraCalls)
    }

    // =========================================================================
    // T-3 (SRV2-3): Stale OEM freq during 350ms settle must not cancel deferred seek
    // =========================================================================

    @Test
    fun t3_staleOemFreqDuringSettleWindowDoesNotCancelDeferredSeekAndUpdatesFallbackBase() {
        val h = RadioHarness(initialFreqTenths = 1023, initialPresetsTenths = listOf(1018, 1023, 1043, 1058))
        // Play then Mute -> starts 350ms settle window
        h.controller.togglePlayMute()
        h.controller.togglePlayMute()
        assertFalse(h.controller.state.value.isPlaying)
        h.commands.clear()
        h.scheduled.clear()

        // T+100ms: rapid seekUp() deferred by 250ms
        h.nowMs += 100L
        h.controller.seekUp()
        assertTrue(h.controller.state.value.isPlaying)
        assertTrue(h.commands.isEmpty())

        // T+150ms (BEFORE settle expires): stale ACTION_FREQ_VALUE(101.8) arrives
        h.nowMs += 50L
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "101.8 MHz")
        assertEquals(1018, h.controller.state.value.freqTenths)

        // T+350ms (settle expires): deferred [isplay=1, frd] MUST still dispatch!
        h.advanceAndFlush(200L)
        assertTrue(h.controller.state.value.isPlaying)
        assertEquals(
            listOf(
                RadioController.buildPlayToggleCommand(true),
                RadioController.buildSavedStationStepCommand(next = true)
            ),
            h.commands
        )

        // Same-freq echo of updated base (101.8) after dispatch must NOT cancel 450ms fallback
        h.commands.clear()
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "101.8 MHz")

        // After 450ms OEM silence, fallback fires from updated base 1018 -> next preset 1023
        h.advanceAndFlush(RadioController.SAVED_STEP_FALLBACK_MS)
        assertEquals(1023, h.controller.state.value.freqTenths)
        assertEquals(1, h.commands.size)
        assertEquals(102_300, h.commands.single().paramFreqKhz)
    }

    // =========================================================================
    // T-4 (SRV2-4): reassertPendingFrequency TOCTOU race & failed reassert guard
    // =========================================================================

    @Test
    fun t4_reassertPendingFrequencyLatchRaceTerminatesResurrectedServiceAndFailedReassertSkipsSync() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            // 4a. onRadioAppOpened() 1200ms reassert races onExternalAudioTookFocus() mid-IPC
            val h1 = RadioHarness(initialFreqTenths = 1018)
            h1.controller.setFrequencyTenths(1058)
            h1.controller.onRadioAppOpened()
            h1.syncBroadcasts.clear()
            h1.terminateBroadcasts.clear()

            val ipcEntered1 = CountDownLatch(1)
            val releaseIpc1 = CountDownLatch(1)
            val reassertDone1 = CountDownLatch(1)
            val err1 = AtomicReference<Throwable?>(null)

            h1.controller.dispatchCommandHook = { cmd ->
                synchronized(h1.commands) { h1.commands += cmd }
                ipcEntered1.countDown()
                assertTrue(releaseIpc1.await(5, TimeUnit.SECONDS))
                true
            }

            // Trigger 1200ms reassert task on background thread
            val firstReassertTask = h1.scheduled.first { it.delayMs == 1_200L }.block
            pool.execute {
                try {
                    firstReassertTask()
                } catch (t: Throwable) {
                    err1.set(t)
                } finally {
                    reassertDone1.countDown()
                }
            }
            assertTrue(ipcEntered1.await(5, TimeUnit.SECONDS))
            // Mid-IPC external audio takes focus -> mutes stateLock immediately and serializes teardown on dispatchLock (CONCURRENCY-024)
            val focusDone1 = CountDownLatch(1)
            pool.execute {
                try { h1.controller.onExternalAudioTookFocus() } finally { focusDone1.countDown() }
            }
            val deadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (h1.controller.state.value.isPlaying && System.nanoTime() < deadline1) Thread.sleep(5L)

            // Release in-flight reassert IPC -> must NOT send xy.update.freq and MUST terminate resurrected service once
            releaseIpc1.countDown()
            assertTrue(reassertDone1.await(5, TimeUnit.SECONDS))
            assertTrue(focusDone1.await(5, TimeUnit.SECONDS))
            assertNull(err1.get())
            assertFalse(h1.controller.state.value.isPlaying)
            assertTrue("Raced reassert must send 0 xy.update.freq broadcasts", h1.syncBroadcasts.isEmpty())
            assertEquals(
                "Raced reassert must re-terminate resurrected RadioService",
                RadioController.buildTerminateBroadcasts(),
                h1.terminateBroadcasts
            )

            // 4b. onOemFrequency mismatch reassert races togglePlayMute() mid-IPC
            val h2 = RadioHarness(initialFreqTenths = 1018)
            h2.controller.setFrequencyTenths(1058)
            h2.controller.onRadioAppOpened()
            h2.syncBroadcasts.clear()
            h2.terminateBroadcasts.clear()

            val ipcEntered2 = CountDownLatch(1)
            val releaseIpc2 = CountDownLatch(1)
            val reassertDone2 = CountDownLatch(1)
            val err2 = AtomicReference<Throwable?>(null)

            h2.controller.dispatchCommandHook = { cmd ->
                synchronized(h2.commands) { h2.commands += cmd }
                ipcEntered2.countDown()
                assertTrue(releaseIpc2.await(5, TimeUnit.SECONDS))
                true
            }

            pool.execute {
                try {
                    h2.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "101.8 MHz")
                } catch (t: Throwable) {
                    err2.set(t)
                } finally {
                    reassertDone2.countDown()
                }
            }
            assertTrue(ipcEntered2.await(5, TimeUnit.SECONDS))
            val muteDone2 = CountDownLatch(1)
            pool.execute {
                try { h2.controller.togglePlayMute() } finally { muteDone2.countDown() }
            }
            val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (h2.controller.state.value.isPlaying && System.nanoTime() < deadline2) Thread.sleep(5L)

            releaseIpc2.countDown()
            assertTrue(reassertDone2.await(5, TimeUnit.SECONDS))
            assertTrue(muteDone2.await(5, TimeUnit.SECONDS))
            assertNull(err2.get())
            assertFalse(h2.controller.state.value.isPlaying)
            assertTrue("Raced mismatch reassert must send 0 xy.update.freq", h2.syncBroadcasts.isEmpty())
            assertEquals(
                "Raced mismatch reassert must terminate resurrected service",
                RadioController.buildTerminateBroadcasts(),
                h2.terminateBroadcasts
            )

            // 4c. Failed reassert dispatch returns false -> sends 0 xy.update.freq
            val h3 = RadioHarness(initialFreqTenths = 1018)
            h3.controller.setFrequencyTenths(1058)
            h3.controller.onRadioAppOpened()
            h3.syncBroadcasts.clear()
            h3.terminateBroadcasts.clear()
            h3.controller.dispatchCommandHook = { false }
            h3.advanceAndFlush(1_200L)
            h3.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "101.8 MHz")
            assertTrue("Failed reassert must send 0 xy.update.freq broadcasts", h3.syncBroadcasts.isEmpty())
            assertTrue("Failed reassert must send 0 spurious teardowns", h3.terminateBroadcasts.isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // T-5 (SRV2-5): scheduleSavedStepFallback TOCTOU vs focus loss / newer tune
    // =========================================================================

    @Test
    fun t5_savedStepFallbackRaceNeitherResurrectsMutedRadioNorClobbersNewerTune() {
        // 5a. Focus loss lands right between scheduleSavedStepFallback releasing stateLock and setFrequencyTenthsInternal
        val h1 = RadioHarness(initialFreqTenths = 1023, initialPresetsTenths = listOf(1018, 1023, 1043, 1058))
        h1.controller.seekUp()
        h1.commands.clear()
        h1.syncBroadcasts.clear()
        h1.startedPlayingCalls.set(0)

        h1.controller.beforeFallbackTuneHook = {
            h1.controller.onExternalAudioTookFocus()
        }
        h1.advanceAndFlush(RadioController.SAVED_STEP_FALLBACK_MS)
        assertFalse("Stale fallback must NOT resurrect muted radio", h1.controller.state.value.isPlaying)
        assertEquals(1023, h1.controller.state.value.freqTenths)
        assertTrue("Stale fallback must dispatch 0 commands", h1.commands.isEmpty())
        assertTrue("Stale fallback must send 0 sync broadcasts", h1.syncBroadcasts.isEmpty())
        assertEquals("Stale fallback must NOT invoke onStartedPlaying", 0, h1.startedPlayingCalls.get())
        // Advance past settle window to confirm no deferred play was sneaked in either
        h1.advanceAndFlush(RadioController.TERMINATE_SETTLE_MS + 100L)
        assertFalse(h1.controller.state.value.isPlaying)
        assertTrue(h1.commands.isEmpty())

        // 5b. Newer setFrequencyTenths(1058) lands in exact TOCTOU gap before fallback executes
        val h2 = RadioHarness(initialFreqTenths = 1023, initialPresetsTenths = listOf(1018, 1023, 1043, 1058))
        h2.controller.seekUp()
        h2.commands.clear()
        h2.controller.beforeFallbackTuneHook = {
            h2.controller.setFrequencyTenths(1058)
        }
        h2.advanceAndFlush(RadioController.SAVED_STEP_FALLBACK_MS)
        assertEquals("Stale fallback 1043 must NOT clobber newer tune 1058", 1058, h2.controller.state.value.freqTenths)
        assertEquals(1, h2.commands.size)
        assertEquals(105_800, h2.commands.single().paramFreqKhz)
    }

    // =========================================================================
    // T-6 (SRV2-6): RadioProtocol strict Numbers, dedup save, Long step, post-IPC guard, lazy extras
    // =========================================================================

    @Test
    fun t6_radioProtocolRejectsBigNumbersDedupsSaveWrapsLongStepAnchorsPostIpcGuardAndSkipsExtras() {
        // 6a. Reject BigDecimal / BigInteger in parseIsPlayValue
        for (bad in listOf<Any>(
            BigDecimal("1.9"),
            BigDecimal("0.9"),
            BigDecimal("1.0"),
            BigInteger("4294967297"),
            BigInteger("1")
        )) {
            assertNull("parseIsPlayValue must reject $bad", RadioController.parseIsPlayValue(bad))
        }

        // 6b. ACTION_UPDATE_FREQ rejects BigDecimal/BigInteger and accepts valid String/Float/Double/Long
        val h = RadioHarness(initialFreqTenths = 1023)
        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = BigDecimal("102300.0"))
        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = BigInteger("104300"))
        assertEquals(1023, h.controller.state.value.freqTenths)

        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = "104.3")
        assertEquals(1043, h.controller.state.value.freqTenths)
        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = "105800")
        assertEquals(1058, h.controller.state.value.freqTenths)
        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = 101.8f)
        assertEquals(1018, h.controller.state.value.freqTenths)
        h.controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = 102300.0)
        assertEquals(1023, h.controller.state.value.freqTenths)

        // 6c. Duplicate identical ACTION_FREQ_VALUE triggers 0 redundant onSaveLastFreqMhz writes
        h.savedFreqsMhz.clear()
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "102.3 MHz")
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "102.3 MHz")
        assertTrue("Identical OEM freq echoes must trigger 0 redundant saves", h.savedFreqsMhz.isEmpty())
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "105.8 MHz")
        h.controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "105.8 MHz")
        assertEquals(listOf(105.8), h.savedFreqsMhz)

        // 6d. stepFrequency Int.MAX_VALUE / Int.MIN_VALUE Long arithmetic wrap
        h.controller.stepFrequency(Int.MAX_VALUE)
        assertEquals(RadioController.MIN_TENTHS, h.controller.state.value.freqTenths)
        h.controller.stepFrequency(Int.MIN_VALUE)
        assertEquals(RadioController.MAX_TENTHS, h.controller.state.value.freqTenths)

        // 6e. Clock advance inside dispatchCommandHook anchors PLAY_GPS_GUARD_MS to post-IPC commit time
        val hClock = RadioHarness(initialFreqTenths = 1023, startClockMs = 10_000L)
        hClock.controller.dispatchCommandHook = { cmd ->
            if (cmd.method == RadioServiceCommand.METHOD_SET_FREQ) {
                hClock.nowMs += 300L // Slow 300ms Binder IPC
            }
            true
        }
        hClock.controller.setFrequencyTenths(1043) // t_start=10_000, t_commit=10_300
        assertTrue(hClock.controller.state.value.isPlaying)
        // At t_start + 500ms (= t_commit + 200ms < 400ms), guard MUST still be active
        hClock.nowMs = 10_500L
        hClock.controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertTrue("PLAY_GPS_GUARD_MS must anchor to post-IPC commit time", hClock.controller.state.value.isPlaying)
        // At t_commit + 400ms = 10_700ms, guard expires
        hClock.nowMs = 10_700L
        hClock.controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse("Guard must expire at t_commit + PLAY_GPS_GUARD_MS", hClock.controller.state.value.isPlaying)

        // 6f. Extra-less dispatchRadioIntent actions never touch extraProvider; freq actions bound CharSequence
        var extraReads = 0
        val throwingProvider: (String) -> Any? = {
            extraReads++
            throw BadParcelableException("bad ROM extra")
        }
        hClock.controller.dispatchRadioIntent(RadioController.ACTION_SET_AUDIO_TO_RADIO, throwingProvider)
        assertTrue(hClock.controller.state.value.isPlaying)
        hClock.nowMs += RadioController.PLAY_GPS_GUARD_MS + 100L
        hClock.controller.dispatchRadioIntent(RadioController.ACTION_SET_AUDIO_TO_GPS, throwingProvider)
        assertFalse(hClock.controller.state.value.isPlaying)
        assertEquals("Extra-less audio focus actions must make 0 extra reads", 0, extraReads)

        // Bounded CharSequence on ACTION_FREQ_VALUE must cap via subSequence without full toString()
        val hugeFreqStr = BoundedOnlyCharSequence("104.3 MHz " + "X".repeat(100_000))
        hClock.controller.dispatchRadioIntent(RadioController.ACTION_FREQ_VALUE) { key ->
            when (key) {
                "fmoram" -> BoundedOnlyCharSequence("FM1")
                "freqstr" -> hugeFreqStr
                else -> null
            }
        }
        assertEquals(1043, hClock.controller.state.value.freqTenths)
    }

    // =========================================================================
    // T-7 (SRV2-7 Hub): Sentinel collision, negative pre-boot mono, -0.0f, Long.MAX_VALUE
    // =========================================================================

    @Test
    fun t7_telemetryHubColdBootZeroAndNegativeCachedFixesExpireAndCanonicalizeNegativeZero() {
        // 7a. Cached fresh fix at monotonicMs = 0L expires cleanly on checkSignalFreshness(15_000L)
        val hubZero = TelemetryHub()
        hubZero.onLocationUpdate(
            lat = 55.3549, lon = 86.0873,
            speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false,
            accuracyMeters = 10f,
            monotonicMs = 0L, epochMs = 1_700_000_000_000L,
            isGpsProvider = true, isCached = true, isCachedFresh = true
        )
        assertTrue(hubZero.state.value.hasFix)
        hubZero.checkSignalFreshness(15_000L)
        assertFalse("Cached fix at mono=0L must NOT stay permanently stuck hasFix=true", hubZero.state.value.hasFix)

        // 7b. Cached fresh GPS fix at pre-boot monotonicMs = -15_000L expires AND accepts live Network at 15_000L
        val hubNeg = TelemetryHub()
        hubNeg.onLocationUpdate(
            lat = 55.3549, lon = 86.0873,
            speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false,
            accuracyMeters = 12f,
            monotonicMs = -15_000L, epochMs = 1_700_000_000_000L,
            isGpsProvider = true, isCached = true, isCachedFresh = true
        )
        assertTrue(hubNeg.state.value.hasFix)
        hubNeg.checkSignalFreshness(15_000L)
        assertFalse("Pre-boot cached fix (-15s) must drop hasFix at +15s", hubNeg.state.value.hasFix)
        // Live Network fix at 15_000L (30s after -15_000L >= 15s GPS precedence) accepted immediately
        hubNeg.onLocationUpdate(
            lat = 55.3600, lon = 86.0900,
            speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false,
            accuracyMeters = -0.0f,
            monotonicMs = 15_000L, epochMs = 1_700_000_030_000L,
            isGpsProvider = false, isCached = false, isCachedFresh = false
        )
        assertTrue(hubNeg.state.value.hasFix)
        assertEquals(55.3600, hubNeg.state.value.lat, 1e-6)
        assertEquals(0, java.lang.Float.floatToRawIntBits(hubNeg.state.value.accuracyMeters))

        // 7c. -0.0f speed & accuracy canonicalized to +0.0 / +0.0f
        hubNeg.onLocationUpdate(
            lat = 55.3610, lon = 86.0910,
            speedMetersPerSec = -0.0f, hasSpeed = true,
            bearingDegRaw = 90f, hasBearing = true,
            accuracyMeters = -0.0f,
            monotonicMs = 20_000L, epochMs = 1_700_000_035_000L,
            isGpsProvider = true, isCached = false, isCachedFresh = false
        )
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(hubNeg.state.value.speedKmh))
        assertEquals(0, java.lang.Float.floatToRawIntBits(hubNeg.state.value.accuracyMeters))

        // 7d. Extreme Long.MAX_VALUE - 5_000L monotonicMs is overflow-safe
        val hubMax = TelemetryHub()
        val nearMax = Long.MAX_VALUE - 5_000L
        hubMax.onLocationUpdate(
            lat = 55.3549, lon = 86.0873,
            speedMetersPerSec = 10f, hasSpeed = true,
            bearingDegRaw = 0f, hasBearing = true,
            accuracyMeters = 5f,
            monotonicMs = nearMax, epochMs = 1_700_000_000_000L,
            isGpsProvider = true
        )
        hubMax.checkSignalFreshness(Long.MAX_VALUE)
        assertTrue("5s elapsed near Long.MAX_VALUE must remain fresh", hubMax.state.value.hasFix)

        // Negative pre-boot timestamp vs Long.MAX_VALUE checkSignalFreshness saturates without wrap
        val hubWrap = TelemetryHub()
        hubWrap.onLocationUpdate(
            lat = 55.3549, lon = 86.0873,
            speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false,
            accuracyMeters = 10f,
            monotonicMs = -15_000L, epochMs = 1_700_000_000_000L,
            isGpsProvider = true, isCached = true, isCachedFresh = true
        )
        hubWrap.checkSignalFreshness(Long.MAX_VALUE)
        assertFalse("Huge elapsed across 0 must saturate stale without Long wrap", hubWrap.state.value.hasFix)
    }

    // =========================================================================
    // T-8 (SRV2-7 Service + SRV2-11): resolveCachedFixTiming & permission gate
    // =========================================================================

    @Test
    fun t8_telemetryServiceResolveCachedFixTimingMatrixAndPermissionGate() {
        val epoch = 1_700_000_000_000L

        // 1. elapsedRealtimeNanos > 0 fresh & stale
        assertEquals(
            true to 5_000L,
            TelemetryService.resolveCachedFixTiming(
                nowMonoMs = 15_000L, nowMonoNanos = 15_000_000_000L, nowEpochMs = epoch,
                elapsedRealtimeNanos = 5_000_000_000L, locationTimeMs = epoch - 10_000L
            )
        )
        assertEquals(
            false to 5_000L,
            TelemetryService.resolveCachedFixTiming(
                nowMonoMs = 70_000L, nowMonoNanos = 70_000_000_000L, nowEpochMs = epoch,
                elapsedRealtimeNanos = 5_000_000_000L, locationTimeMs = epoch - 65_000L
            )
        )

        // 2. Sub-ms elapsedRealtimeNanos = 500_000L -> fresh, fixMonoMs = 0L
        assertEquals(
            true to 0L,
            TelemetryService.resolveCachedFixTiming(
                nowMonoMs = 15_000L, nowMonoNanos = 15_000_000_000L, nowEpochMs = epoch,
                elapsedRealtimeNanos = 500_000L, locationTimeMs = 0L
            )
        )

        // 3. elapsedRealtimeNanos == 0 with uptime (15s) < wallAge (30s) -> preserves negative -15_000L!
        assertEquals(
            true to -15_000L,
            TelemetryService.resolveCachedFixTiming(
                nowMonoMs = 15_000L, nowMonoNanos = 15_000_000_000L, nowEpochMs = epoch,
                elapsedRealtimeNanos = 0L, locationTimeMs = epoch - 30_000L
            )
        )

        // 4. Future elapsedRealtimeNanos and future locationTimeMs rejected (isCachedFresh = false)
        assertEquals(
            false to 15_000L,
            TelemetryService.resolveCachedFixTiming(
                nowMonoMs = 15_000L, nowMonoNanos = 15_000_000_000L, nowEpochMs = epoch,
                elapsedRealtimeNanos = 20_000_000_000L, locationTimeMs = epoch
            )
        )
        assertEquals(
            false to 15_000L,
            TelemetryService.resolveCachedFixTiming(
                nowMonoMs = 15_000L, nowMonoNanos = 15_000_000_000L, nowEpochMs = epoch,
                elapsedRealtimeNanos = 0L, locationTimeMs = epoch + 5_000L
            )
        )

        // 5. Huge wallAgeMs underflow check -> floored at Long.MIN_VALUE + 1L (never wraps positive or hits MIN_VALUE)
        val (hugeFresh, hugeMono) = TelemetryService.resolveCachedFixTiming(
            nowMonoMs = -100L, nowMonoNanos = 0L, nowEpochMs = Long.MAX_VALUE,
            elapsedRealtimeNanos = 0L, locationTimeMs = 1L
        )
        assertFalse(hugeFresh)
        assertEquals(Long.MIN_VALUE + 1L, hugeMono)

        // 6. hasAnyLocationPermissionGate 4-row truth table
        assertFalse(TelemetryService.hasAnyLocationPermissionGate(hasFine = false, hasCoarse = false))
        assertTrue(TelemetryService.hasAnyLocationPermissionGate(hasFine = true, hasCoarse = false))
        assertTrue(TelemetryService.hasAnyLocationPermissionGate(hasFine = false, hasCoarse = true))
        assertTrue(TelemetryService.hasAnyLocationPermissionGate(hasFine = true, hasCoarse = true))
    }

    // =========================================================================
    // T-9 (SRV2-8): MediaNotificationListener icon, RemoteViews pkg, CharSequence cap
    // =========================================================================

    @Test
    fun t9_mediaNotificationListenerIconRemoteViewsAndBoundedCharSequenceGuards() {
        val navPkg = "ru.yandex.yandexmaps"

        // Safe icon types accepted
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_BITMAP, null, navPkg))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_DATA, null, navPkg))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_ADAPTIVE_BITMAP, null, navPkg))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, navPkg, navPkg))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, "android", navPkg))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, null, navPkg))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, "", navPkg))

        // URI, URI_ADAPTIVE_BITMAP, foreign RESOURCE, and unknown icon types rejected
        assertFalse(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_URI, navPkg, navPkg))
        assertFalse(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_URI_ADAPTIVE_BITMAP, navPkg, navPkg))
        assertFalse(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, "com.evil.app", navPkg))
        assertFalse(MediaNotificationListener.isSafeNavIcon(0, null, navPkg))
        assertFalse(MediaNotificationListener.isSafeNavIcon(99, null, navPkg))

        // RemoteViews package allowlist
        assertTrue(MediaNotificationListener.isAllowedRemoteViewsPackage(navPkg, navPkg))
        assertTrue(MediaNotificationListener.isAllowedRemoteViewsPackage("android", navPkg))
        assertFalse(MediaNotificationListener.isAllowedRemoteViewsPackage("com.evil.app", navPkg))
        assertFalse(MediaNotificationListener.isAllowedRemoteViewsPackage("RU.YANDEX.YANDEXMAPS", navPkg))
        assertFalse(MediaNotificationListener.isAllowedRemoteViewsPackage(null, navPkg))
        assertFalse(MediaNotificationListener.isAllowedRemoteViewsPackage("", navPkg))

        // boundNotifCharSequence calls subSequence BEFORE toString on 100 KB BoundedOnlyCharSequence
        val huge = BoundedOnlyCharSequence("Turn right onto Lenina " + "A".repeat(100_000))
        val bounded = MediaNotificationListener.boundNotifCharSequence(huge)
        assertNotNull(bounded)
        assertEquals(512, bounded!!.length)
        assertTrue(bounded.startsWith("Turn right onto Lenina "))
        assertNull(MediaNotificationListener.boundNotifCharSequence(null))
        assertNull(MediaNotificationListener.boundNotifCharSequence(""))
        assertNull(MediaNotificationListener.boundNotifCharSequence("ok", maxLen = 0))
    }

    // =========================================================================
    // T-10 (SRV2-9): Cross-app RouteFinished & empty MediaSession fallback guard
    // =========================================================================

    @Test
    fun t10_routeFinishedOwnershipAndEmptyMediaSessionFallbackTruthTables() {
        assertTrue(MediaNotificationListener.shouldClearNavOnRouteFinished(null, "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.shouldClearNavOnRouteFinished("ru.yandex.yandexmaps", "ru.yandex.yandexmaps"))
        assertFalse(MediaNotificationListener.shouldClearNavOnRouteFinished("ru.yandex.yandexmaps", "com.google.android.apps.maps"))
        assertFalse(MediaNotificationListener.shouldClearNavOnRouteFinished("ru.yandex.yandexmaps", "ru.dublgis.dgismobile"))
        assertFalse(MediaNotificationListener.shouldClearNavOnRouteFinished("ru.yandex.yandexmaps", null))

        // 4-state truth table for shouldClearMediaSessionOnEmpty
        assertFalse(MediaNotificationListener.shouldClearMediaSessionOnEmpty(hadPublishedController = false, hasActiveFallback = true))
        assertTrue(MediaNotificationListener.shouldClearMediaSessionOnEmpty(hadPublishedController = false, hasActiveFallback = false))
        assertTrue(MediaNotificationListener.shouldClearMediaSessionOnEmpty(hadPublishedController = true, hasActiveFallback = false))
        assertTrue(MediaNotificationListener.shouldClearMediaSessionOnEmpty(hadPublishedController = true, hasActiveFallback = true))
    }

    // =========================================================================
    // T-11 (SRV2-10 Nav): Atomic updateNav clear-order & zero-tearing stress
    // =========================================================================

    @Test
    fun t11_navMediaHubAtomicUpdateNavPreservesClearOrderAndZeroTearingAcross300Rounds() {
        val hub = NavMediaHub()
        val pool = Executors.newSingleThreadExecutor()
        val failure = AtomicReference<Throwable?>(null)
        try {
            for (round in 0 until 300) {
                val instr = NavInstruction(icon = "R", distance = "${round}m", streetOrAction = "Street $round")
                val bmp = newStubBitmap()
                val pi = newStubPendingIntent()

                // Phase A: set from null -> reader observing non-null nav MUST already see matching bmp & pi
                val phaseAStart = CountDownLatch(1)
                val phaseADone = CountDownLatch(1)
                val readerSawSet = AtomicBoolean(false)
                pool.execute {
                    try {
                        phaseAStart.countDown()
                        var spins = 0
                        while (!readerSawSet.get() && spins++ < 50_000) {
                            val n = hub.nav.value
                            if (n != null) {
                                val observedPi = hub.currentNavContentIntent()
                                val observedBmp = hub.navManeuverBitmap.value
                                assertSame("Round $round: non-null nav must observe matching PendingIntent", pi, observedPi)
                                assertSame("Round $round: non-null nav must observe matching Bitmap", bmp, observedBmp)
                                readerSawSet.set(true)
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        phaseADone.countDown()
                    }
                }
                assertTrue(phaseAStart.await(5, TimeUnit.SECONDS))
                hub.updateNav(instr, bmp, pi)
                assertTrue(phaseADone.await(5, TimeUnit.SECONDS))
                assertNull("Phase A failure at round $round: ${failure.get()}", failure.get())
                assertSame(pi, hub.currentNavContentIntent())
                assertSame(bmp, hub.navManeuverBitmap.value)

                // Phase B: clear to null -> reader observing nav == null MUST NEVER observe non-null pi or bmp
                val phaseBStart = CountDownLatch(1)
                val phaseBDone = CountDownLatch(1)
                val readerSawClear = AtomicBoolean(false)
                pool.execute {
                    try {
                        phaseBStart.countDown()
                        var spins = 0
                        while (!readerSawClear.get() && spins++ < 50_000) {
                            val n = hub.nav.value
                            if (n == null) {
                                assertNull("Round $round: nav==null observed non-null PendingIntent", hub.currentNavContentIntent())
                                assertNull("Round $round: nav==null observed non-null Bitmap", hub.navManeuverBitmap.value)
                                readerSawClear.set(true)
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        phaseBDone.countDown()
                    }
                }
                assertTrue(phaseBStart.await(5, TimeUnit.SECONDS))
                if (round % 2 == 0) {
                    hub.updateNav(null, null, null)
                } else {
                    hub.updateNavInstruction(null)
                }
                assertTrue(phaseBDone.await(5, TimeUnit.SECONDS))
                assertNull("Phase B failure at round $round: ${failure.get()}", failure.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // T-12 (SRV2-10 AOSP resume): Legacy AOSP playPause toggles isPlaying & mutes radio
    // =========================================================================

    @Test
    fun t12_legacyAospResumeViaPlayPauseTogglesIsPlayingDispatchesMediaKeyAndNotifiesAudioFocus() {
        val dispatchedKeys = mutableListOf<Int>()
        var btStartedCount = 0
        val hub = NavMediaHub(
            onDispatchMediaKey = { code -> dispatchedKeys += code; true },
            onBtStartedPlaying = { btStartedCount++ }
        )

        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = 1,
            track = "USB MP3"
        )
        assertEquals("USB MP3", hub.media.value.title)
        assertEquals("", hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)
        assertEquals(1, btStartedCount)

        // External audio (FM radio) takes focus -> pauses legacy AOSP card
        hub.onExternalAudioTookFocus()
        assertFalse(hub.media.value.isPlaying)

        // Resuming via playPause() must flip isPlaying=true, send KEYCODE_MEDIA_PLAY_PAUSE, AND fire onBtStartedPlaying
        hub.playPause()
        assertTrue("Resumed legacy AOSP card must show isPlaying=true", hub.media.value.isPlaying)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE), dispatchedKeys)
        assertEquals("Resuming paused AOSP track must fire onBtStartedPlaying", 2, btStartedCount)
    }

    // =========================================================================
    // T-13 (SRV2-10 Skip): dispatchSkip re-reads state after mid-IPC session death
    // =========================================================================

    @Test
    fun t13_dispatchSkipRereadsStateAfterMidIpcSessionClearAndLaunchesPreferredMusic() {
        val dispatchedKeys = mutableListOf<Int>()
        val xyBroadcasts = mutableListOf<String>()
        var preferredLaunches = 0
        lateinit var hub: NavMediaHub
        hub = NavMediaHub(
            onSendBroadcast = { xyBroadcasts += it },
            onDispatchMediaKey = { dispatchedKeys += it; true },
            onLaunchPreferredMusic = { preferredLaunches++ }
        )

        val dyingTransport = object : TransportControlsDelegate {
            override val isAlive: Boolean = true
            override fun play(): Boolean = false
            override fun pause(): Boolean = false
            override fun skipToNext(): Boolean {
                hub.updateMediaSessionInternal(null, false, null, null, null, false, null)
                return false
            }
            override fun skipToPrevious(): Boolean {
                hub.updateMediaSessionInternal(null, false, null, null, null, false, null)
                return false
            }
        }

        hub.updateMediaSessionInternal(
            transport = dyingTransport,
            hasSession = true,
            title = "Track A",
            artist = "Artist A",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        hub.nextTrack()
        assertEquals(1, preferredLaunches)
        assertTrue("Dead session on nextTrack must dispatch 0 stray media keys", dispatchedKeys.isEmpty())
        assertTrue("Dead session on nextTrack must send 0 stray XY broadcasts", xyBroadcasts.isEmpty())

        hub.updateMediaSessionInternal(
            transport = dyingTransport,
            hasSession = true,
            title = "Track B",
            artist = "Artist B",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        hub.previousTrack()
        assertEquals(2, preferredLaunches)
        assertTrue(dispatchedKeys.isEmpty())
        assertTrue(xyBroadcasts.isEmpty())
    }

    // =========================================================================
    // T-14 (SRV2-12): Adversarial AvrcpMediaParser control/BiDi/BOM/surrogate matrix
    // =========================================================================

    @Test
    fun t14_avrcpMediaParserBlocksBomZwspBidiNulSentinelBypassAndPreservesSurrogatesAndCyrillic() {
        // BOM / ZWSP / BiDi / NUL wrapped sentinels MUST sanitize to null
        val hostileSentinels = listOf(
            "\uFEFFNot Provided",
            "Not Provided\u200B",
            "\u202ENot Provided\u0000",
            "\u200E<unknown>\u2069",
            "\u061C\u200FNot Provided\u007F",
            "\u0085\u009Fnot provided\r\n"
        )
        for (raw in hostileSentinels) {
            assertNull("Hostile sentinel must sanitize to null: $raw", AvrcpMediaParser.sanitizeMediaText(raw))
        }

        // NUL-padded 265-char sentinel via boundRawCharSequence -> sanitizeMediaText must be null (never "Not Pro")
        val nulPadded = BoundedOnlyCharSequence("\u0000".repeat(265) + "Not Provided")
        val boundedNul = AvrcpMediaParser.boundRawCharSequence(nulPadded)
        assertNull("NUL-padded sentinel must sanitize to null", AvrcpMediaParser.sanitizeMediaText(boundedNul))

        // Embedded control, DEL, C1, and BiDi chars stripped while normal spaces preserved
        val dirty = "A\r\n\t\u0000\u001B\u007F\u0080\u009F\u202A\u202E\u2066\u2069 B"
        assertEquals("A B", AvrcpMediaParser.sanitizeMediaText(dirty))

        // UTF-16 surrogate pair boundary: "A".repeat(255) + "🎵" must back off 1 char (zero dangling high surrogate)
        val boundaryEmoji = "A".repeat(255) + "\uD83C\uDFB5"
        val capped = AvrcpMediaParser.sanitizeMediaText(boundaryEmoji)
        assertNotNull(capped)
        assertEquals(255, capped!!.length)
        assertFalse("Capped text must never end on a dangling high surrogate", capped.last().isHighSurrogate())

        val fitsEmoji = "A".repeat(254) + "\uD83C\uDFB5"
        assertEquals(fitsEmoji, AvrcpMediaParser.sanitizeMediaText(fitsEmoji))
        assertNull(AvrcpMediaParser.sanitizeMediaText("\uD83C\uDFB5", maxLen = 1))

        // Cyrillic, normal spaces, and supplementary emoji preserved verbatim & idempotent
        val clean = "Кино — Track \uD83C\uDFB5 123"
        val once = AvrcpMediaParser.sanitizeMediaText(clean)
        assertEquals(clean, once)
        assertEquals(once, AvrcpMediaParser.sanitizeMediaText(once))
    }

    // =========================================================================
    // T-15 (SRV2-11 Chime): Prompt release with long autoReleaseDelayMs
    // =========================================================================

    @Test
    fun t15_softChimePlayerReleaseFreesHandlePromptlyDespite10sAutoReleaseDelay() {
        val toneStarted = CountDownLatch(1)
        val handleReleased = CountDownLatch(1)
        val releasedCount = AtomicInteger(0)

        val player = SoftChimePlayer(
            toneFactory = {
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean {
                        toneStarted.countDown()
                        return true
                    }

                    override fun release() {
                        releasedCount.incrementAndGet()
                        handleReleased.countDown()
                    }
                }
            },
            autoReleaseDelayMs = 10_000L
        )

        player.playWarmupChime()
        assertTrue("Tone must start promptly", toneStarted.await(2, TimeUnit.SECONDS))
        val releaseStartNs = System.nanoTime()
        player.release()
        assertTrue("release() must free handle promptly (< 2s) without waiting 10s", handleReleased.await(2, TimeUnit.SECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseStartNs)
        assertTrue("Release took ${elapsedMs}ms (expected < 2000ms)", elapsedMs < 2_000L)
        assertEquals(1, releasedCount.get())
    }

    // =========================================================================
    // T-16 (SRV2-11 Brightness): Non-finite target guard
    // =========================================================================

    @Test
    fun t16_screenBrightnessControllerRejectsNonFiniteTargets() {
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.NaN, Float.NaN))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(0.5f, Float.NaN))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.NaN, Float.POSITIVE_INFINITY))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.NaN, Float.NEGATIVE_INFINITY))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(0.5f, Float.POSITIVE_INFINITY))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(0.5f, Float.NEGATIVE_INFINITY))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.NaN, 0.5f))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.POSITIVE_INFINITY, 0.5f))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(0.5f, 0.5f))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(0.5f, 0.55f))
    }
}
