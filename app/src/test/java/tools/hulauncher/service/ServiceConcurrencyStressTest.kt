package tools.hulauncher.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ServiceConcurrencyStressTest {

    @Test
    fun radioController_midIpcMuteAndFocusLossInNonDeferredAndDeferredPlayEmitCompensatingTeardown() {
        val clock = AtomicLong(10_000L)
        val terminated = CopyOnWriteArrayList<RadioTerminateBroadcast>()
        val synced = CopyOnWriteArrayList<RadioSyncBroadcast>()
        val savedFreqs = CopyOnWriteArrayList<Double>()
        val startedCalls = AtomicInteger(0)
        val scheduledTasks = CopyOnWriteArrayList<() -> Unit>()

        // 1. Mid-IPC mute inside executeNonDeferred (setFrequencyTenths)
        val inIpc = CountDownLatch(1)
        val resumeIpc = CountDownLatch(1)
        lateinit var radio: RadioController
        radio = RadioController(
            initialFreqTenths = 1023,
            onSaveLastFreqMhz = { savedFreqs.add(it) },
            onSendBroadcast = { synced.add(it) },
            onStartedPlaying = { startedCalls.incrementAndGet() },
            scheduler = { _, r -> scheduledTasks.add(r) },
            clockMs = { clock.get() },
            onTerminateBroadcast = { terminated.add(it) }
        )
        radio.dispatchCommandHook = {
            inIpc.countDown()
            assertTrue(resumeIpc.await(5, TimeUnit.SECONDS))
            true
        }

        val tuneFailure = AtomicReference<Throwable?>(null)
        val tuneThread = Thread {
            try {
                radio.setFrequencyTenths(1058)
            } catch (t: Throwable) {
                tuneFailure.compareAndSet(null, t)
            }
        }
        tuneThread.start()
        val focusThread = Thread { radio.onExternalAudioTookFocus() }.apply { isDaemon = true }
        val termCountBeforeResume: Int
        try {
            assertTrue("Expected tune IPC to start", inIpc.await(5, TimeUnit.SECONDS))
            termCountBeforeResume = terminated.size
            // CONCURRENCY-024: focus loss updates stateLock immediately and serializes teardown on dispatchLock
            focusThread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (focusThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(5L)
            assertEquals("Focus thread must have updated stateLock and queued on dispatchLock", Thread.State.BLOCKED, focusThread.state)
        } finally {
            resumeIpc.countDown()
            tuneThread.join(5_000L)
            focusThread.join(5_000L)
        }
        assertFalse(tuneThread.isAlive)
        assertFalse(focusThread.isAlive)
        assertTrue("Tune worker threw: ${tuneFailure.get()}", tuneFailure.get() == null)

        assertFalse("Radio must remain muted after mid-IPC focus loss", radio.state.value.isPlaying)
        assertTrue("Compensating terminate broadcasts must fire", terminated.size > termCountBeforeResume)
        assertEquals("0 stale started callbacks on aborted non-deferred tune", 0, startedCalls.get())
        assertTrue("0 stale sync broadcasts on aborted non-deferred tune", synced.isEmpty())
        assertTrue("0 stale save freq callbacks on aborted non-deferred tune", savedFreqs.isEmpty())

        // 2. Mid-IPC focus loss inside scheduleDeferredPlay (play right after terminate settle window)
        val defInIpc = CountDownLatch(1)
        val defResume = CountDownLatch(1)
        val defScheduled = CopyOnWriteArrayList<() -> Unit>()
        val defTerminated = CopyOnWriteArrayList<RadioTerminateBroadcast>()
        val defRadio = RadioController(
            initialFreqTenths = 1023,
            scheduler = { _, r -> defScheduled.add(r) },
            clockMs = { clock.get() },
            onTerminateBroadcast = { defTerminated.add(it) }
        )
        defRadio.dispatchCommandHook = { true }
        defRadio.togglePlayMute() // play
        defRadio.togglePlayMute() // mute -> sets lastTerminateUptimeMs = 10_000
        defScheduled.clear()
        defTerminated.clear()

        defRadio.dispatchCommandHook = {
            defInIpc.countDown()
            assertTrue(defResume.await(5, TimeUnit.SECONDS))
            true
        }
        clock.set(10_100L) // inside terminate settle window -> triggers scheduleDeferredPlay
        defRadio.togglePlayMute()
        assertEquals(1, defScheduled.size)

        val defFailure = AtomicReference<Throwable?>(null)
        val defWorker = Thread {
            try {
                defScheduled[0].invoke()
            } catch (t: Throwable) {
                defFailure.compareAndSet(null, t)
            }
        }
        defWorker.start()
        val defFocusThread = Thread { defRadio.onExternalAudioTookFocus() }.apply { isDaemon = true }
        val defTermBefore: Int
        try {
            assertTrue(defInIpc.await(5, TimeUnit.SECONDS))
            defTermBefore = defTerminated.size
            defFocusThread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (defFocusThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(5L)
            assertEquals(Thread.State.BLOCKED, defFocusThread.state)
        } finally {
            defResume.countDown()
            defWorker.join(5_000L)
            defFocusThread.join(5_000L)
        }
        assertFalse(defWorker.isAlive)
        assertFalse(defFocusThread.isAlive)
        assertTrue("Deferred worker threw: ${defFailure.get()}", defFailure.get() == null)
        assertFalse(defRadio.state.value.isPlaying)
        assertTrue("Deferred mid-IPC focus loss must emit compensating teardown", defTerminated.size > defTermBefore)

        // 3a. Non-deferred DISPATCH_PARTIAL rollback + oemRadioPotentiallyAlive teardown tracking
        val partTerminated = CopyOnWriteArrayList<RadioTerminateBroadcast>()
        val partRadio = RadioController(
            initialFreqTenths = 1023,
            scheduler = { _, _ -> },
            clockMs = { clock.get() },
            onTerminateBroadcast = { partTerminated.add(it) }
        )
        partRadio.onExternalAudioTookFocus()
        partTerminated.clear()
        val callIdx = AtomicInteger(0)
        // seekUp sends 2 commands (playToggle + step): 1st succeeds, 2nd fails => DISPATCH_PARTIAL
        partRadio.dispatchCommandHook = { callIdx.incrementAndGet() == 1 }
        clock.set(20_000L)
        partRadio.seekUp()
        assertFalse("DISPATCH_PARTIAL must roll back isPlaying", partRadio.state.value.isPlaying)
        partRadio.onExternalAudioTookFocus()
        assertTrue("oemRadioPotentiallyAlive must emit teardown after partial dispatch", partTerminated.isNotEmpty())

        // 3b. Deferred scheduleDeferredPlay DISPATCH_PARTIAL rollback clears optimistic isPlaying + suppresses 450ms fallback
        val defPartScheduled = CopyOnWriteArrayList<() -> Unit>()
        val defPartTerminated = CopyOnWriteArrayList<RadioTerminateBroadcast>()
        val fallbackFired = AtomicBoolean(false)
        val defPartRadio = RadioController(
            initialFreqTenths = 1023,
            scheduler = { _, r -> defPartScheduled.add(r) },
            clockMs = { clock.get() },
            onTerminateBroadcast = { defPartTerminated.add(it) }
        )
        defPartRadio.beforeFallbackTuneHook = { fallbackFired.set(true) }
        clock.set(30_000L)
        defPartRadio.onExternalAudioTookFocus() // sets lastTerminateUptimeMs = 30_000, clears oemRadioPotentiallyAlive
        defPartTerminated.clear()
        defPartScheduled.clear()

        val defCallIdx = AtomicInteger(0)
        defPartRadio.dispatchCommandHook = { defCallIdx.incrementAndGet() == 1 }
        clock.set(30_100L) // inside terminate settle window -> enters scheduleDeferredPlay with optimistic isPlaying=true
        defPartRadio.seekUp()
        assertTrue("Deferred seekUp sets optimistic isPlaying=true before timer runs", defPartRadio.state.value.isPlaying)
        assertEquals(1, defPartScheduled.size)

        // Execute deferred play: 1st cmd succeeds, 2nd fails -> DISPATCH_PARTIAL rollback
        defPartScheduled[0].invoke()
        assertFalse("Deferred DISPATCH_PARTIAL must clear optimistic isPlaying", defPartRadio.state.value.isPlaying)
        assertEquals("Deferred DISPATCH_PARTIAL must NOT schedule 450ms saved-step fallback", 1, defPartScheduled.size)
        assertFalse("450ms preset fallback must never fire after deferred partial failure", fallbackFired.get())
        // 1st cmd succeeded -> oemRadioPotentiallyAlive=true -> focus loss still emits teardown
        defPartRadio.onExternalAudioTookFocus()
        assertTrue("Deferred DISPATCH_PARTIAL must keep oemRadioPotentiallyAlive=true for teardown", defPartTerminated.isNotEmpty())
    }

    @Test
    fun crossHubRadioAndNavMediaHub_200RoundDeadlockStressAndPlayPauseMidIpcToctou() {
        val clock = AtomicLong(1_000L)
        lateinit var radio: RadioController
        lateinit var media: NavMediaHub
        media = NavMediaHub(
            onSendBroadcast = { _ -> },
            onDispatchMediaKey = { true },
            onBtStartedPlaying = { radio.onExternalAudioTookFocus() },
            clockMs = { clock.get() }
        )
        radio = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { _ -> },
            onSendBroadcast = { _ -> },
            onStartedPlaying = { media.onExternalAudioTookFocus() },
            scheduler = { _, _ -> },
            clockMs = { clock.get() },
            onTerminateBroadcast = { _ -> }
        )

        // AB-BA deadlock stress: 2 threads synchronized on CyclicBarrier for 200 rounds
        val barrier = CyclicBarrier(2)
        val failure = AtomicReference<Throwable?>(null)
        val tRadio = Thread {
            try {
                for (r in 0 until 200) {
                    barrier.await(5, TimeUnit.SECONDS)
                    clock.addAndGet(500L)
                    if (r % 2 == 0) radio.togglePlayMute() else radio.setFrequencyTenths(875 + (r % 200))
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        val tMedia = Thread {
            try {
                for (r in 0 until 200) {
                    barrier.await(5, TimeUnit.SECONDS)
                    if (r % 3 == 0) {
                        media.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3)
                    } else {
                        media.playPause()
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        tRadio.start(); tMedia.start()
        tRadio.join(5_000L); tMedia.join(5_000L)
        assertFalse("Radio thread deadlocked", tRadio.isAlive)
        assertFalse("Media thread deadlocked", tMedia.isAlive)
        assertTrue("Unexpected thread failure: ${failure.get()}", failure.get() == null)

        // NavMediaHub.playPause() mid-IPC TOCTOU #1: BT starts playing (status=3) mid-IPC
        lateinit var hub1: NavMediaHub
        hub1 = NavMediaHub(
            onSendBroadcast = {
                // Mid-IPC: ROM BT broadcast reports playing while playPause expected paused
                hub1.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3)
            },
            clockMs = { 5_000L }
        )
        hub1.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3) // establish BT owner
        hub1.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2) // paused BT
        assertFalse(hub1.media.value.isPlaying)
        hub1.playPause()
        assertTrue("Mid-IPC BT status=3 must stay playing (not flipped back to false)", hub1.media.value.isPlaying)

        // NavMediaHub.playPause() mid-IPC TOCTOU #2: fallback notification removed mid-IPC
        lateinit var hub2: NavMediaHub
        val pkg = "ru.yandex.music"
        hub2 = NavMediaHub(
            onDispatchMediaKey = {
                hub2.onFallbackNotificationRemoved(pkg)
                true
            },
            clockMs = { 6_000L }
        )
        assertTrue(hub2.onFallbackNotificationPostedAccepted(pkg, "Track", "Artist", hasViableController = false, isPlaying = true))
        hub2.playPause()
        assertEquals("Removed fallback notification must not be resurrected", MediaState.DEFAULT_TITLE, hub2.media.value.title)
        assertFalse(hub2.media.value.isPlaying)
    }

    @Test
    fun conflatedBrightnessDispatcher_errorAndRejectRecoveryAndZeroLostFinalValuesAcross200Races() {
        // 1. Throwing task + 1st RejectedExecutionException recovery via single-step custom Executor
        val queue = ArrayDeque<Runnable>()
        val rejectNext = AtomicBoolean(false)
        val manualExec = Executor { r ->
            if (rejectNext.compareAndSet(true, false)) throw RejectedExecutionException("busy")
            queue.addLast(r)
        }
        val dispatcher = ConflatedBrightnessDispatcher(manualExec)
        val ran = CopyOnWriteArrayList<String>()

        dispatcher.submit { ran.add("throw"); throw IllegalStateException("boom") }
        dispatcher.submit { ran.add("after-throw-coalesced") }
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("after-throw-coalesced"), ran)

        // Submit a throwing task that actually executes, then ensure subsequent task still runs
        ran.clear()
        dispatcher.submit { ran.add("exec-throw"); throw RuntimeException("fail-mid-drain") }
        queue.removeFirst().run()
        dispatcher.submit { ran.add("recovered-after-throw") }
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("exec-throw", "recovered-after-throw"), ran)

        // 1st RejectedExecutionException clears scheduled flag so next submit recovers cleanly
        ran.clear()
        rejectNext.set(true)
        dispatcher.submit { ran.add("rejected-first") }
        assertTrue(queue.isEmpty())
        dispatcher.submit { ran.add("recovered-after-reject") }
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("recovered-after-reject"), ran)

        // 2. 4-thread burst across 200 races: 0 lost final values
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val liveDisp = ConflatedBrightnessDispatcher(pool)
            for (round in 0 until 200) {
                val lastObserved = AtomicInteger(-1)
                val startBarrier = CyclicBarrier(4)
                val writerError = AtomicReference<Throwable?>(null)
                val threads = (0 until 4).map { tid ->
                    Thread {
                        try {
                            startBarrier.await(5, TimeUnit.SECONDS)
                            for (k in 1..25) {
                                val v = tid * 100 + k
                                liveDisp.submit { lastObserved.set(v) }
                            }
                        } catch (t: Throwable) {
                            writerError.compareAndSet(null, t)
                        }
                    }
                }
                threads.forEach { it.start() }
                threads.forEach { it.join(5_000L) }
                threads.forEach { assertFalse("Round $round writer thread stuck", it.isAlive) }
                assertTrue("Round $round writer threw: ${writerError.get()}", writerError.get() == null)
                // Final sentinel submission after all 4 writers complete MUST never be lost
                val done = CountDownLatch(1)
                val sentinelVal = 99_000 + round
                liveDisp.submit {
                    lastObserved.set(sentinelVal)
                    done.countDown()
                }
                assertTrue("Round $round lost final conflated value", done.await(5, TimeUnit.SECONDS))
                assertEquals(sentinelVal, lastObserved.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun telemetryHubSyncLifetimeCounters_concurrentRestoreVsFlushBarrierPreservesRestoredCounters() {
        val flushInCallback = CountDownLatch(1)
        val allowFlushReturn = CountDownLatch(1)
        val persisted = CopyOnWriteArrayList<Pair<Double, Long>>()
        val firstPersist = AtomicBoolean(true)

        val hub = TelemetryHub(
            initialLifetimeGpsKm = 10.0,
            initialLifetimeEngineSec = 100L,
            onPersistLifetimeCounters = { km, sec ->
                if (firstPersist.compareAndSet(true, false)) {
                    flushInCallback.countDown()
                    assertTrue(allowFlushReturn.await(5, TimeUnit.SECONDS))
                }
                persisted.add(km to sec)
            }
        )

        // Dirty the counters via a runtime tick so flush has pending work
        hub.checkSignalFreshness(1_000L)
        hub.checkSignalFreshness(11_000L)

        val flushErr = AtomicReference<Throwable?>(null)
        val restoreErr = AtomicReference<Throwable?>(null)
        val flushThread = Thread {
            try {
                hub.syncLifetimeCounters()
            } catch (t: Throwable) {
                flushErr.compareAndSet(null, t)
            }
        }
        val restoreThread = Thread {
            try {
                hub.syncLifetimeCounters(restoreGpsKm = 12_345.6, restoreEngineSec = 98_765L)
            } catch (t: Throwable) {
                restoreErr.compareAndSet(null, t)
            }
        }
        flushThread.start()
        try {
            assertTrue("Expected flush callback to block", flushInCallback.await(5, TimeUnit.SECONDS))
            restoreThread.start()
            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (hub.state.value.lifetimeEngineSec != 98_765L && System.nanoTime() < waitDeadline) {
                Thread.yield()
            }
            assertEquals(98_765L, hub.state.value.lifetimeEngineSec)
        } finally {
            allowFlushReturn.countDown()
            flushThread.join(5_000L)
            if (restoreThread.state != Thread.State.NEW) restoreThread.join(5_000L)
        }
        assertFalse(flushThread.isAlive)
        assertFalse(restoreThread.isAlive)
        assertTrue("Flush thread threw: ${flushErr.get()}", flushErr.get() == null)
        assertTrue("Restore thread threw: ${restoreErr.get()}", restoreErr.get() == null)

        // Final persisted write MUST be the restored values (never overwritten by stale pre-restore flush)
        assertTrue(persisted.isNotEmpty())
        val finalPersisted = persisted.last()
        assertEquals(12_345.6, finalPersisted.first, 1e-4)
        assertEquals(98_765L, finalPersisted.second)
        assertEquals(12_345.6, hub.state.value.lifetimeGpsKm, 1e-4)
        assertEquals(98_765L, hub.state.value.lifetimeEngineSec)
    }

    @Test
    fun softChimePlayer_emergencyDoubleBeepMidCancelStressLeaksZeroHandles() {
        for (iter in 0 until 50) {
            val firstBeepStarted = CountDownLatch(1)
            val releasedLatch = CountDownLatch(1)
            val created = AtomicInteger(0)
            val starts = AtomicInteger(0)
            val releases = AtomicInteger(0)
            val postReleaseStarts = AtomicInteger(0)

            val player = SoftChimePlayer(
                toneFactory = {
                    created.incrementAndGet()
                    val handleReleased = AtomicBoolean(false)
                    object : ChimeToneHandle {
                        override fun startTone(toneType: Int, durationMs: Int): Boolean {
                            if (handleReleased.get()) {
                                postReleaseStarts.incrementAndGet()
                                return false
                            }
                            if (starts.incrementAndGet() == 1) firstBeepStarted.countDown()
                            return true
                        }

                        override fun release() {
                            if (handleReleased.compareAndSet(false, true)) {
                                releases.incrementAndGet()
                                releasedLatch.countDown()
                            } else {
                                releases.incrementAndGet()
                            }
                        }
                    }
                },
                autoReleaseDelayMs = 200L,
                emergencySecondBeepDelayMs = 25L
            )

            player.playPattern(ChimePattern.EMERGENCY)
            assertTrue("Iter $iter first beep did not start", firstBeepStarted.await(5, TimeUnit.SECONDS))
            player.release()
            assertTrue("Iter $iter handle was not released", releasedLatch.await(5, TimeUnit.SECONDS))
            assertEquals("Iter $iter created handles must equal released handles", created.get(), releases.get())
            assertEquals("Iter $iter handle must be created & released exactly once", 1, created.get())
            assertEquals("Iter $iter zero startTone calls after release (UAF guard)", 0, postReleaseStarts.get())
            assertTrue("Iter $iter startTone count must be 1..2", starts.get() in 1..2)
            // Post-release playPattern must be a complete no-op (0 new handles, 0 post-release starts)
            player.playPattern(ChimePattern.EMERGENCY)
            assertEquals("Iter $iter post-release must not create new handle", 1, created.get())
            assertEquals("Iter $iter post-release must not start tone", 0, postReleaseStarts.get())
        }
    }
}
