package tools.hulauncher.service

import android.media.AudioManager
import android.media.ToneGenerator
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Lightweight 2-method soft notification chime player (`playWarmupChime`, `release`).
 * Lazily spawns a single daemon thread only when first played, uses `STREAM_NOTIFICATION`
 * at modest volume (zero audio-focus steal from FM radio or Yandex Music), wraps all native
 * `ToneGenerator` calls in `runCatching`, and auto-releases the AudioTrack after playback.
 */
class SoftChimePlayer {
    private val lock = Any()
    private var executor: ScheduledExecutorService? = null
    private var toneGenerator: ToneGenerator? = null
    private var pendingAutoRelease: ScheduledFuture<*>? = null

    @Volatile
    private var released: Boolean = false

    fun playWarmupChime() {
        val exec = synchronized(lock) {
            if (released) return
            executor ?: Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "LacettiSoftChime").apply { isDaemon = true }
            }.also { executor = it }
        }
        runCatching {
            exec.execute {
                if (released) return@execute
                pendingAutoRelease?.cancel(false)
                pendingAutoRelease = null
                val gen = toneGenerator ?: runCatching {
                    ToneGenerator(AudioManager.STREAM_NOTIFICATION, CHIME_VOLUME_PERCENT)
                }.getOrNull()?.also { toneGenerator = it } ?: return@execute
                runCatching {
                    gen.startTone(ToneGenerator.TONE_PROP_ACK, TONE_DURATION_MS)
                }
                pendingAutoRelease = runCatching {
                    exec.schedule({ releaseToneGeneratorOnWorker() }, AUTO_RELEASE_DELAY_MS, TimeUnit.MILLISECONDS)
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
        runCatching {
            exec.execute {
                pendingAutoRelease?.cancel(false)
                pendingAutoRelease = null
                releaseToneGeneratorOnWorker()
            }
            exec.shutdown()
        }
    }

    private fun releaseToneGeneratorOnWorker() {
        val gen = toneGenerator ?: return
        toneGenerator = null
        runCatching { gen.release() }
    }

    companion object {
        private const val CHIME_VOLUME_PERCENT = 45
        private const val TONE_DURATION_MS = 180
        private const val AUTO_RELEASE_DELAY_MS = 1_500L
    }
}
