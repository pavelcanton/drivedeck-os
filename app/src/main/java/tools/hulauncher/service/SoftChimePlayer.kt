package tools.hulauncher.service

import android.media.AudioManager
import android.media.ToneGenerator
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal interface ChimeToneHandle {
    fun startTone(toneType: Int, durationMs: Int): Boolean
    fun release()
}

enum class ChimePattern {
    WARMUP,
    EMERGENCY,
    OVERSPEED,
    FATIGUE
}

/**
 * Lightweight 3-method soft notification chime player (`playWarmupChime`, `playPattern`, `release`).
 * Lazily spawns a single daemon thread (with core-thread idle timeout) only when first played,
 * uses `STREAM_NOTIFICATION` at modest volume (zero audio-focus steal from FM radio or Yandex Music),
 * wraps all native `ToneGenerator` calls in `runCatching`, and auto-releases the AudioTrack after playback.
 */
class SoftChimePlayer internal constructor(
    private val toneFactory: () -> ChimeToneHandle?,
    private val autoReleaseDelayMs: Long = AUTO_RELEASE_DELAY_MS,
    private val emergencySecondBeepDelayMs: Long = EMERGENCY_SECOND_BEEP_DELAY_MS
) {
    constructor() : this(::createDefaultToneHandle, AUTO_RELEASE_DELAY_MS, EMERGENCY_SECOND_BEEP_DELAY_MS)

    private val lock = Any()
    private var executor: ScheduledExecutorService? = null
    private var toneGenerator: ChimeToneHandle? = null
    private var pendingAutoRelease: ScheduledFuture<*>? = null
    private var pendingSecondBeep: ScheduledFuture<*>? = null

    @Volatile
    private var released: Boolean = false

    fun playWarmupChime() = playPattern(ChimePattern.WARMUP)

    fun playPattern(pattern: ChimePattern) {
        val exec = synchronized(lock) {
            if (released) return
            executor ?: ScheduledThreadPoolExecutor(1) { runnable ->
                Thread(runnable, "LacettiSoftChime").apply { isDaemon = true }
            }.apply {
                setKeepAliveTime(CORE_THREAD_KEEP_ALIVE_SEC, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
                removeOnCancelPolicy = true
                executeExistingDelayedTasksAfterShutdownPolicy = false
            }.also { executor = it }
        }
        runCatching {
            exec.execute {
                playPatternOnWorker(exec, pattern)
            }
        }
    }

    fun release() {
        val exec = synchronized(lock) {
            if (released) return
            released = true
            executor.also { executor = null }
        } ?: return
        try {
            runCatching {
                exec.execute {
                    cancelScheduledOnWorker()
                    releaseToneGeneratorOnWorker()
                }
            }
        } finally {
            runCatching { exec.shutdown() }
        }
    }

    private fun playPatternOnWorker(exec: ScheduledExecutorService, pattern: ChimePattern) {
        if (released) return
        cancelScheduledOnWorker()
        val gen = obtainToneGeneratorOnWorker() ?: return
        val (toneType, durationMs) = toneSpecFor(pattern)
        val started = runCatching { gen.startTone(toneType, durationMs) }.getOrDefault(false)
        if (released || !started) {
            releaseToneGeneratorOnWorker()
            return
        }
        if (pattern == ChimePattern.EMERGENCY) {
            pendingSecondBeep = runCatching {
                exec.schedule(
                    {
                        pendingSecondBeep = null
                        if (released) {
                            releaseToneGeneratorOnWorker()
                            return@schedule
                        }
                        val activeGen = toneGenerator ?: return@schedule
                        val secondStarted = runCatching {
                            activeGen.startTone(toneType, durationMs)
                        }.getOrDefault(false)
                        if (released || !secondStarted) {
                            releaseToneGeneratorOnWorker()
                            return@schedule
                        }
                        scheduleAutoReleaseOnWorker(exec)
                    },
                    emergencySecondBeepDelayMs,
                    TimeUnit.MILLISECONDS
                )
            }.getOrNull()
            if (pendingSecondBeep == null) {
                scheduleAutoReleaseOnWorker(exec)
            }
        } else {
            scheduleAutoReleaseOnWorker(exec)
        }
    }

    private fun obtainToneGeneratorOnWorker(): ChimeToneHandle? {
        val existing = toneGenerator
        if (existing != null) {
            if (released) {
                releaseToneGeneratorOnWorker()
                return null
            }
            return existing
        }
        val created = runCatching { toneFactory() }.getOrNull() ?: return null
        if (released) {
            runCatching { created.release() }
            return null
        }
        toneGenerator = created
        return created
    }

    private fun scheduleAutoReleaseOnWorker(exec: ScheduledExecutorService) {
        pendingAutoRelease = runCatching {
            exec.schedule({ releaseToneGeneratorOnWorker() }, autoReleaseDelayMs, TimeUnit.MILLISECONDS)
        }.getOrNull()
    }

    private fun cancelScheduledOnWorker() {
        pendingSecondBeep?.cancel(false)
        pendingSecondBeep = null
        pendingAutoRelease?.cancel(false)
        pendingAutoRelease = null
    }

    private fun releaseToneGeneratorOnWorker() {
        pendingAutoRelease = null
        val gen = toneGenerator ?: return
        toneGenerator = null
        runCatching { gen.release() }
    }

    private fun toneSpecFor(pattern: ChimePattern): Pair<Int, Int> = when (pattern) {
        ChimePattern.WARMUP -> ToneGenerator.TONE_PROP_ACK to TONE_DURATION_MS
        ChimePattern.EMERGENCY -> ToneGenerator.TONE_PROP_NACK to EMERGENCY_TONE_DURATION_MS
        ChimePattern.OVERSPEED -> ToneGenerator.TONE_PROP_BEEP to OVERSPEED_TONE_DURATION_MS
        ChimePattern.FATIGUE -> ToneGenerator.TONE_PROP_PROMPT to FATIGUE_TONE_DURATION_MS
    }

    companion object {
        private const val CHIME_VOLUME_PERCENT = 45
        private const val TONE_DURATION_MS = 180
        private const val EMERGENCY_TONE_DURATION_MS = 220
        private const val OVERSPEED_TONE_DURATION_MS = 140
        private const val FATIGUE_TONE_DURATION_MS = 220
        internal const val EMERGENCY_SECOND_BEEP_DELAY_MS = 280L
        internal const val AUTO_RELEASE_DELAY_MS = 400L
        private const val CORE_THREAD_KEEP_ALIVE_SEC = 5L

        private fun createDefaultToneHandle(): ChimeToneHandle {
            val native = ToneGenerator(AudioManager.STREAM_NOTIFICATION, CHIME_VOLUME_PERCENT)
            return object : ChimeToneHandle {
                override fun startTone(toneType: Int, durationMs: Int): Boolean =
                    native.startTone(toneType, durationMs)

                override fun release() = native.release()
            }
        }
    }
}
