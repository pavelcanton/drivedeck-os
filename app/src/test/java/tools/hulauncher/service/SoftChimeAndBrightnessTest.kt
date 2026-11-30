package tools.hulauncher.service

import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SoftChimeAndBrightnessTest {

    // =========================================================================
    // 1. SoftChimePlayer lifecycle, auto-release & concurrency stress
    // =========================================================================

    @Test
    fun softChimePlayerRapidRetriggerCancelsPriorAutoReleaseAndFiresCleanly() {
        val created = AtomicInteger(0)
        val started = AtomicInteger(0)
        val released = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val secondStarted = CountDownLatch(2)
        val handleReleased = CountDownLatch(1)

        val player = SoftChimePlayer(
            toneFactory = {
                created.incrementAndGet()
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean {
                        started.incrementAndGet()
                        firstStarted.countDown()
                        secondStarted.countDown()
                        return true
                    }

                    override fun release() {
                        released.incrementAndGet()
                        handleReleased.countDown()
                    }
                }
            },
            autoReleaseDelayMs = 200L
        )

        try {
            player.playWarmupChime()
            assertTrue("Expected first startTone call", firstStarted.await(3, TimeUnit.SECONDS))
            player.playWarmupChime()
            assertTrue("Expected 2 startTone calls", secondStarted.await(3, TimeUnit.SECONDS))
            assertEquals("Rapid re-trigger must reuse single ToneHandle", 1, created.get())
            assertEquals("Prior auto-release must be cancelled while re-trigger active", 0, released.get())

            assertTrue("Auto-release timer must release native handle cleanly", handleReleased.await(3, TimeUnit.SECONDS))
            assertEquals(1, released.get())
            assertEquals(2, started.get())
        } finally {
            player.release()
        }
    }

    @Test
    fun softChimePlayerFactoryFailureNullAndDefaultConstructorSafety() {
        val failing = SoftChimePlayer(toneFactory = { throw RuntimeException("AudioTrack unavailable") }, autoReleaseDelayMs = 50L)
        failing.playWarmupChime()
        failing.playWarmupChime()
        failing.release()
        failing.release()

        val returningNull = SoftChimePlayer(toneFactory = { null }, autoReleaseDelayMs = 50L)
        returningNull.playWarmupChime()
        returningNull.release()

        // Public no-arg constructor smoke under unitTests.isReturnDefaultValues = true
        val prodDefault = SoftChimePlayer()
        prodDefault.playWarmupChime()
        prodDefault.release()
        prodDefault.playWarmupChime()
    }

    @Test
    fun softChimePlayerReleaseDuringFactoryCreateLeaksZeroHandlesAndZeroPostReleaseStartTone() {
        val factoryEntered = CountDownLatch(1)
        val proceedFactory = CountDownLatch(1)
        val created = AtomicInteger(0)
        val released = AtomicInteger(0)
        val startedAfterRelease = AtomicInteger(0)
        val releasedFlag = AtomicBoolean(false)
        val handleReleasedLatch = CountDownLatch(1)

        val player = SoftChimePlayer(
            toneFactory = {
                factoryEntered.countDown()
                proceedFactory.await(5, TimeUnit.SECONDS)
                created.incrementAndGet()
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean {
                        if (releasedFlag.get()) startedAfterRelease.incrementAndGet()
                        return true
                    }

                    override fun release() {
                        released.incrementAndGet()
                        handleReleasedLatch.countDown()
                    }
                }
            },
            autoReleaseDelayMs = 500L
        )

        player.playWarmupChime()
        assertTrue(factoryEntered.await(3, TimeUnit.SECONDS))

        // Race release() while toneFactory() is mid-creation
        releasedFlag.set(true)
        player.release()
        proceedFactory.countDown()

        assertTrue("Raced newly created handle must be released immediately", handleReleasedLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, created.get())
        assertEquals(1, released.get())
        assertEquals("startTone must NEVER run after release()", 0, startedAfterRelease.get())
    }

    @Test
    fun softChimePlayerConcurrentPlayVsReleaseStressLeaksZeroHandles() {
        val pool = Executors.newFixedThreadPool(4)
        val failure = AtomicReference<Throwable?>(null)
        try {
            repeat(20) { round ->
                val releaseLock = Object()
                val created = AtomicInteger(0)
                val released = AtomicInteger(0)
                val workerThread = AtomicReference<Thread?>(null)
                val player = SoftChimePlayer(
                    toneFactory = {
                        workerThread.set(Thread.currentThread())
                        synchronized(releaseLock) { created.incrementAndGet() }
                        object : ChimeToneHandle {
                            override fun startTone(toneType: Int, durationMs: Int): Boolean = true
                            override fun release() {
                                synchronized(releaseLock) {
                                    released.incrementAndGet()
                                    releaseLock.notifyAll()
                                }
                            }
                        }
                    },
                    autoReleaseDelayMs = 40L
                )
                val start = CountDownLatch(1)
                val done = CountDownLatch(4)
                repeat(3) {
                    pool.execute {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            repeat(10) { player.playWarmupChime() }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            done.countDown()
                        }
                    }
                }
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        if (round % 2 == 0) Thread.yield()
                        player.release()
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
                start.countDown()
                assertTrue("Round $round timed out", done.await(10, TimeUnit.SECONDS))

                // Join the shut-down worker thread & await any in-flight handle release via monitor
                workerThread.get()?.join(3_000L)
                synchronized(releaseLock) {
                    val deadlineMs = System.nanoTime() / 1_000_000L + 3_000L
                    while (released.get() < created.get()) {
                        val rem = deadlineMs - System.nanoTime() / 1_000_000L
                        if (rem <= 0L) break
                        releaseLock.wait(rem)
                    }
                }
                assertEquals(
                    "Round $round leaked ToneHandle (created=${created.get()}, released=${released.get()})",
                    created.get(),
                    released.get()
                )
            }
            assertNull("Stress failure: ${failure.get()}", failure.get())
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // 2. ScreenBrightnessController pure quantization, clamping & NaN guards
    // =========================================================================

    @Test
    fun screenBrightnessComputeSystemAndWindowBoundsClamping() {
        // System brightness clamped strictly to [25, 255]
        assertEquals(25, ScreenBrightnessController.computeSystemBrightness(Int.MIN_VALUE))
        assertEquals(25, ScreenBrightnessController.computeSystemBrightness(-10))
        assertEquals(25, ScreenBrightnessController.computeSystemBrightness(0))
        assertEquals(25, ScreenBrightnessController.computeSystemBrightness(9))
        assertEquals(26, ScreenBrightnessController.computeSystemBrightness(10))
        assertEquals(64, ScreenBrightnessController.computeSystemBrightness(25))
        assertEquals(128, ScreenBrightnessController.computeSystemBrightness(50))
        assertEquals(217, ScreenBrightnessController.computeSystemBrightness(85))
        assertEquals(255, ScreenBrightnessController.computeSystemBrightness(100))
        assertEquals(255, ScreenBrightnessController.computeSystemBrightness(150))
        assertEquals(255, ScreenBrightnessController.computeSystemBrightness(Int.MAX_VALUE))

        // Window brightness clamped strictly to [0.10f, 1.0f]
        assertEquals(0.10f, ScreenBrightnessController.computeWindowBrightness(Int.MIN_VALUE), 1e-6f)
        assertEquals(0.10f, ScreenBrightnessController.computeWindowBrightness(-5), 1e-6f)
        assertEquals(0.10f, ScreenBrightnessController.computeWindowBrightness(0), 1e-6f)
        assertEquals(0.10f, ScreenBrightnessController.computeWindowBrightness(10), 1e-6f)
        assertEquals(0.25f, ScreenBrightnessController.computeWindowBrightness(25), 1e-6f)
        assertEquals(0.85f, ScreenBrightnessController.computeWindowBrightness(85), 1e-6f)
        assertEquals(1.0f, ScreenBrightnessController.computeWindowBrightness(100), 1e-6f)
        assertEquals(1.0f, ScreenBrightnessController.computeWindowBrightness(200), 1e-6f)
    }

    @Test
    fun screenBrightnessShouldUpdateHandlesNanInfinityEpsilonAndOverrideNone() {
        val overrideNone = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE // -1f

        // Non-finite current window brightness must always trigger clean overwrite
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.NaN, 0.5f))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.NaN, overrideNone))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.POSITIVE_INFINITY, 0.5f))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(Float.NEGATIVE_INFINITY, 0.5f))

        // Exact 0.005f threshold check (0.0f -> 0.005f has exact difference 0.005f in IEEE-754)
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(0.0f, 0.005f))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(0.0f, 0.0049f))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(0.50f, 0.50f))
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(0.50f, 0.504f))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(0.50f, 0.506f))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(0.50f, 0.494f))

        // BRIGHTNESS_OVERRIDE_NONE transitions
        assertFalse(ScreenBrightnessController.shouldUpdateWindowBrightness(overrideNone, overrideNone))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(overrideNone, 0.25f))
        assertTrue(ScreenBrightnessController.shouldUpdateWindowBrightness(0.25f, overrideNone))
    }
}
