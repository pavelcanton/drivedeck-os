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

/**
 * Lightweight 2-method soft notification chime player (`playWarmupChime`, `release`).
 * Lazily spawns a single daemon thread (with core-thread idle timeout) only when first played,
 * uses `STREAM_NOTIFICATION` at modest volume (zero audio-focus steal from FM radio or Yandex Music),
 * wraps all native `ToneGenerator` calls in `runCatching`, and auto-releases the AudioTrack after playback.
 */
class SoftChimePlayer internal constructor(
    private val toneFactory: () -> ChimeToneHandle?,
    private val autoReleaseDelayMs: Long = AUTO_RELEASE_DELAY_MS
) {
    constructor() : this(::createDefaultToneHandle, AUTO_RELEASE_DELAY_MS)

    private val lock = Any()
    private var executor: ScheduledExecutorService? = null
    private var toneGenerator: ChimeToneHandle? = null
    private var pendingAutoRelease: ScheduledFuture<*>? = null

    @Volatile
    private var released: Boolean = false

    fun playWarmupChime() {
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
                if (released) return@execute
                pendingAutoRelease?.cancel(false)
                pendingAutoRelease = null
                val gen = toneGenerator ?: runCatching {
                    toneFactory()
                }.getOrNull()?.also { created ->
                    if (released) {
                        runCatching { created.release() }
                        return@execute
                    }
                    toneGenerator = created
                } ?: return@execute
                if (released) {
                    releaseToneGeneratorOnWorker()
                    return@execute
                }
                runCatching {
                    gen.startTone(ToneGenerator.TONE_PROP_ACK, TONE_DURATION_MS)
                }
                if (released) {
                    releaseToneGeneratorOnWorker()
                    return@execute
                }
                pendingAutoRelease = runCatching {
                    exec.schedule({ releaseToneGeneratorOnWorker() }, autoReleaseDelayMs, TimeUnit.MILLISECONDS)
                }.getOrNull()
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
                    pendingAutoRelease?.cancel(false)
                    pendingAutoRelease = null
                    releaseToneGeneratorOnWorker()
                }
            }
        } finally {
            runCatching { exec.shutdown() }
        }
    }

    private fun releaseToneGeneratorOnWorker() {
        pendingAutoRelease = null
        val gen = toneGenerator ?: return
        toneGenerator = null
        runCatching { gen.release() }
    }

    companion object {
        private const val CHIME_VOLUME_PERCENT = 45
        private const val TONE_DURATION_MS = 180
        private const val AUTO_RELEASE_DELAY_MS = 1_500L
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
