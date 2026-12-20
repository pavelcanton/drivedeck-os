package tools.hulauncher.service

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface ChimeToneHandle {
    fun startTone(toneType: Int, durationMs: Int): Boolean
    fun release()
}

internal interface ChimeFocusToken {
    fun abandon()
}

internal interface ChimeAudioEnvironment {
    fun isNotificationMuted(): Boolean
    fun isDndActive(): Boolean
    fun isInActiveCall(): Boolean
    fun requestTransientDuckFocus(usage: Int, contentType: Int): ChimeFocusToken?
}

internal data class ChimeAudioSpec(
    val streamType: Int,
    val volumePercent: Int,
    val requestTransientDuckFocus: Boolean,
    val usage: Int,
    val contentType: Int,
    val suppressedByCall: Boolean
)

enum class ChimePattern {
    WARMUP,
    EMERGENCY,
    OVERSPEED,
    FATIGUE
}

private class AndroidChimeAudioEnvironment(context: Context) : ChimeAudioEnvironment {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? by lazy {
        runCatching { appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
    }
    private val notificationManager: NotificationManager? by lazy {
        runCatching { appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager }.getOrNull()
    }

    override fun isNotificationMuted(): Boolean = runCatching {
        val am = audioManager ?: return@runCatching true
        am.isStreamMute(AudioManager.STREAM_NOTIFICATION) ||
            am.getStreamVolume(AudioManager.STREAM_NOTIFICATION) <= 0 ||
            am.ringerMode != AudioManager.RINGER_MODE_NORMAL
    }.getOrDefault(true)

    override fun isDndActive(): Boolean = runCatching {
        val filter = notificationManager?.currentInterruptionFilter ?: return@runCatching false
        filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }.getOrDefault(false)

    override fun isInActiveCall(): Boolean = runCatching {
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    }.getOrDefault(false)

    override fun requestTransientDuckFocus(usage: Int, contentType: Int): ChimeFocusToken? = runCatching {
        val am = audioManager ?: return@runCatching null
        val attrs = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(contentType)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .build()
        val result = am.requestAudioFocus(request)
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return@runCatching null
        val abandoned = AtomicBoolean(false)
        object : ChimeFocusToken {
            override fun abandon() {
                if (abandoned.compareAndSet(false, true)) {
                    runCatching { am.abandonAudioFocusRequest(request) }
                }
            }
        }
    }.getOrNull()
}

/**
 * Priority-aware chime player (`playWarmupChime`, `playPattern`, `release`).
 * Soft patterns use `STREAM_NOTIFICATION` at 45% without audio-focus steal.
 * [ChimePattern.EMERGENCY] strictly preempts lower-priority chimes, cannot be interrupted while its
 * double-beep sequence is active, requests transient ducking [AudioFocusRequest] (API 26+), falls
 * back to `STREAM_ALARM` at 80% when notifications are muted or DND is active, respects active calls,
 * and always releases native `ToneGenerator` and audio focus handles cleanly.
 */
class SoftChimePlayer internal constructor(
    private val specToneFactory: (streamType: Int, volumePercent: Int) -> ChimeToneHandle?,
    private val audioEnv: ChimeAudioEnvironment?,
    private val autoReleaseDelayMs: Long,
    private val emergencySecondBeepDelayMs: Long,
    private val monoClockMs: () -> Long
) {
    constructor() : this(context = null)

    constructor(context: Context?) : this(
        specToneFactory = ::createDefaultToneHandle,
        audioEnv = context?.let(::AndroidChimeAudioEnvironment),
        autoReleaseDelayMs = AUTO_RELEASE_DELAY_MS,
        emergencySecondBeepDelayMs = EMERGENCY_SECOND_BEEP_DELAY_MS,
        monoClockMs = DEFAULT_MONO_CLOCK
    )

    internal constructor(toneFactory: () -> ChimeToneHandle?) : this(
        specToneFactory = { _, _ -> toneFactory() },
        audioEnv = null,
        autoReleaseDelayMs = AUTO_RELEASE_DELAY_MS,
        emergencySecondBeepDelayMs = EMERGENCY_SECOND_BEEP_DELAY_MS,
        monoClockMs = DEFAULT_MONO_CLOCK
    )

    internal constructor(
        toneFactory: () -> ChimeToneHandle?,
        autoReleaseDelayMs: Long
    ) : this(
        specToneFactory = { _, _ -> toneFactory() },
        audioEnv = null,
        autoReleaseDelayMs = autoReleaseDelayMs,
        emergencySecondBeepDelayMs = EMERGENCY_SECOND_BEEP_DELAY_MS,
        monoClockMs = DEFAULT_MONO_CLOCK
    )

    internal constructor(
        toneFactory: () -> ChimeToneHandle?,
        autoReleaseDelayMs: Long,
        emergencySecondBeepDelayMs: Long
    ) : this(
        specToneFactory = { _, _ -> toneFactory() },
        audioEnv = null,
        autoReleaseDelayMs = autoReleaseDelayMs,
        emergencySecondBeepDelayMs = emergencySecondBeepDelayMs,
        monoClockMs = DEFAULT_MONO_CLOCK
    )

    private val lock = Any()
    private var executor: ScheduledExecutorService? = null
    private var toneGenerator: ChimeToneHandle? = null
    private var activeStreamType: Int = Int.MIN_VALUE
    private var activeVolumePercent: Int = Int.MIN_VALUE
    private var activeFocusToken: ChimeFocusToken? = null
    private var pendingAutoRelease: ScheduledFuture<*>? = null
    private var pendingSecondBeep: ScheduledFuture<*>? = null
    private var emergencyActiveUntilMonoMs: Long = Long.MIN_VALUE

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

    private fun isEmergencySequenceActiveOnWorker(): Boolean {
        if (pendingSecondBeep != null) return true
        val until = emergencyActiveUntilMonoMs
        if (until == Long.MIN_VALUE || toneGenerator == null) return false
        return monoClockMs() < until
    }

    private fun playPatternOnWorker(exec: ScheduledExecutorService, pattern: ChimePattern) {
        if (released) return
        if (pattern != ChimePattern.EMERGENCY && isEmergencySequenceActiveOnWorker()) return

        val env = audioEnv
        val spec = resolveAudioSpec(
            pattern = pattern,
            isNotificationMuted = env?.let { runCatching { it.isNotificationMuted() }.getOrDefault(true) } ?: true,
            isDndActive = env?.let { runCatching { it.isDndActive() }.getOrDefault(false) } ?: false,
            isInCall = env?.let { runCatching { it.isInActiveCall() }.getOrDefault(false) } ?: false
        )
        if (spec.suppressedByCall) return

        cancelScheduledOnWorker()
        abandonFocusOnWorker()
        if (spec.requestTransientDuckFocus && env != null) {
            activeFocusToken = runCatching {
                env.requestTransientDuckFocus(spec.usage, spec.contentType)
            }.getOrNull()
        }
        if (released) {
            releaseToneGeneratorOnWorker()
            return
        }
        val gen = obtainToneGeneratorOnWorker(spec.streamType, spec.volumePercent)
        if (gen == null) {
            abandonFocusOnWorker()
            return
        }
        val (toneType, durationMs) = toneSpecFor(pattern)
        val started = runCatching { gen.startTone(toneType, durationMs) }.getOrDefault(false)
        if (released || !started) {
            releaseToneGeneratorOnWorker()
            return
        }
        if (pattern == ChimePattern.EMERGENCY) {
            emergencyActiveUntilMonoMs = saturatingAdd(monoClockMs(), durationMs.toLong())
            pendingSecondBeep = runCatching {
                exec.schedule(
                    {
                        pendingSecondBeep = null
                        if (released) {
                            releaseToneGeneratorOnWorker()
                            return@schedule
                        }
                        val inCallNow = audioEnv?.let {
                            runCatching { it.isInActiveCall() }.getOrDefault(false)
                        } ?: false
                        if (inCallNow) {
                            releaseToneGeneratorOnWorker()
                            return@schedule
                        }
                        val activeGen = toneGenerator
                        if (activeGen == null) {
                            abandonFocusOnWorker()
                            emergencyActiveUntilMonoMs = Long.MIN_VALUE
                            return@schedule
                        }
                        val secondStarted = runCatching {
                            activeGen.startTone(toneType, durationMs)
                        }.getOrDefault(false)
                        if (released || !secondStarted) {
                            releaseToneGeneratorOnWorker()
                            return@schedule
                        }
                        emergencyActiveUntilMonoMs = saturatingAdd(monoClockMs(), durationMs.toLong())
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
            emergencyActiveUntilMonoMs = Long.MIN_VALUE
            scheduleAutoReleaseOnWorker(exec)
        }
    }

    private fun obtainToneGeneratorOnWorker(streamType: Int, volumePercent: Int): ChimeToneHandle? {
        val existing = toneGenerator
        if (existing != null) {
            if (released) {
                releaseToneGeneratorOnWorker()
                return null
            }
            if (activeStreamType == streamType && activeVolumePercent == volumePercent) {
                return existing
            }
            toneGenerator = null
            activeStreamType = Int.MIN_VALUE
            activeVolumePercent = Int.MIN_VALUE
            runCatching { existing.release() }
        }
        val created = runCatching { specToneFactory(streamType, volumePercent) }.getOrNull() ?: return null
        if (released) {
            runCatching { created.release() }
            abandonFocusOnWorker()
            return null
        }
        toneGenerator = created
        activeStreamType = streamType
        activeVolumePercent = volumePercent
        return created
    }

    private fun scheduleAutoReleaseOnWorker(exec: ScheduledExecutorService) {
        pendingAutoRelease = runCatching {
            exec.schedule({ releaseToneGeneratorOnWorker() }, autoReleaseDelayMs, TimeUnit.MILLISECONDS)
        }.getOrNull()
        if (pendingAutoRelease == null) {
            releaseToneGeneratorOnWorker()
        }
    }

    private fun cancelScheduledOnWorker() {
        pendingSecondBeep?.cancel(false)
        pendingSecondBeep = null
        pendingAutoRelease?.cancel(false)
        pendingAutoRelease = null
        emergencyActiveUntilMonoMs = Long.MIN_VALUE
    }

    private fun abandonFocusOnWorker() {
        val token = activeFocusToken ?: return
        activeFocusToken = null
        runCatching { token.abandon() }
    }

    private fun releaseToneGeneratorOnWorker() {
        pendingAutoRelease = null
        emergencyActiveUntilMonoMs = Long.MIN_VALUE
        val gen = toneGenerator
        toneGenerator = null
        activeStreamType = Int.MIN_VALUE
        activeVolumePercent = Int.MIN_VALUE
        try {
            if (gen != null) runCatching { gen.release() }
        } finally {
            abandonFocusOnWorker()
        }
    }

    private fun toneSpecFor(pattern: ChimePattern): Pair<Int, Int> = when (pattern) {
        ChimePattern.WARMUP -> ToneGenerator.TONE_PROP_ACK to TONE_DURATION_MS
        ChimePattern.EMERGENCY -> ToneGenerator.TONE_PROP_NACK to EMERGENCY_TONE_DURATION_MS
        ChimePattern.OVERSPEED -> ToneGenerator.TONE_PROP_BEEP to OVERSPEED_TONE_DURATION_MS
        ChimePattern.FATIGUE -> ToneGenerator.TONE_PROP_PROMPT to FATIGUE_TONE_DURATION_MS
    }

    companion object {
        private const val CHIME_VOLUME_PERCENT = 45
        internal const val EMERGENCY_VOLUME_PERCENT = 80
        private const val TONE_DURATION_MS = 180
        private const val EMERGENCY_TONE_DURATION_MS = 220
        private const val OVERSPEED_TONE_DURATION_MS = 140
        private const val FATIGUE_TONE_DURATION_MS = 220
        internal const val EMERGENCY_SECOND_BEEP_DELAY_MS = 280L
        internal const val AUTO_RELEASE_DELAY_MS = 400L
        private const val CORE_THREAD_KEEP_ALIVE_SEC = 5L
        private val DEFAULT_MONO_CLOCK: () -> Long = { System.nanoTime() / 1_000_000L }

        internal fun resolveAudioSpec(
            pattern: ChimePattern,
            isNotificationMuted: Boolean,
            isDndActive: Boolean,
            isInCall: Boolean
        ): ChimeAudioSpec {
            if (pattern != ChimePattern.EMERGENCY) {
                return ChimeAudioSpec(
                    streamType = AudioManager.STREAM_NOTIFICATION,
                    volumePercent = CHIME_VOLUME_PERCENT,
                    requestTransientDuckFocus = false,
                    usage = AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                    contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION,
                    suppressedByCall = isInCall
                )
            }
            val useAlarmFallback = isNotificationMuted || isDndActive
            return ChimeAudioSpec(
                streamType = if (useAlarmFallback) AudioManager.STREAM_ALARM else AudioManager.STREAM_NOTIFICATION,
                volumePercent = EMERGENCY_VOLUME_PERCENT,
                requestTransientDuckFocus = true,
                usage = if (useAlarmFallback) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION,
                suppressedByCall = isInCall
            )
        }

        private fun saturatingAdd(a: Long, b: Long): Long =
            if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

        private fun createDefaultToneHandle(streamType: Int, volumePercent: Int): ChimeToneHandle {
            val native = ToneGenerator(streamType, volumePercent)
            return object : ChimeToneHandle {
                override fun startTone(toneType: Int, durationMs: Int): Boolean =
                    native.startTone(toneType, durationMs)

                override fun release() = native.release()
            }
        }
    }
}
