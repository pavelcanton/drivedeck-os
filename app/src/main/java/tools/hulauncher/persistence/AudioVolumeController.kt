package tools.hulauncher.persistence

import android.content.Context
import android.media.AudioManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tools.hulauncher.automotive.AudioVolumePolicy
import tools.hulauncher.automotive.AudioVolumeState
import java.util.concurrent.atomic.AtomicBoolean

internal interface AudioVolumeBackend {
    fun getCurrentMusicVolume(): Int
    fun getMaxMusicVolume(): Int
    fun setMusicVolume(index: Int, showUi: Boolean)
    fun trySetMusicVolume(index: Int, showUi: Boolean): Boolean =
        try {
            setMusicVolume(index, showUi)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
}

private class AndroidAudioVolumeBackend(context: Context) : AudioVolumeBackend {
    private val am: AudioManager? = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    override fun getCurrentMusicVolume(): Int =
        runCatching { am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0 }.getOrDefault(0)

    override fun getMaxMusicVolume(): Int =
        runCatching { am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15 }.getOrDefault(15).coerceAtLeast(1)

    override fun setMusicVolume(index: Int, showUi: Boolean) {
        val flags = if (showUi) AudioManager.FLAG_SHOW_UI else 0
        am?.setStreamVolume(AudioManager.STREAM_MUSIC, index, flags)
    }

    override fun trySetMusicVolume(index: Int, showUi: Boolean): Boolean {
        val mgr = am ?: return false
        val flags = if (showUi) AudioManager.FLAG_SHOW_UI else 0
        return try {
            mgr.setStreamVolume(AudioManager.STREAM_MUSIC, index, flags)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }
}

/**
 * Thread-safe universal audio mute, volume stepper, and opt-in downward-only cold-boot safe volume
 * cap controller for AOSP `STREAM_MUSIC` (with optional OEM FM radio mute coordination).
 */
class AudioVolumeController internal constructor(
    private val backend: AudioVolumeBackend,
    initialColdBootCapPct: Int = 0
) {
    constructor(context: Context, initialColdBootCapPct: Int = 0) : this(
        backend = AndroidAudioVolumeBackend(context.applicationContext),
        initialColdBootCapPct = initialColdBootCapPct
    )

    private val lock = Any()
    private val coldBootCapApplied = AtomicBoolean(false)
    private val _state = MutableStateFlow(readInitialSnapshot(initialColdBootCapPct))
    val state: StateFlow<AudioVolumeState> = _state.asStateFlow()

    private fun readInitialSnapshot(capPct: Int): AudioVolumeState {
        val max = backend.getMaxMusicVolume().coerceAtLeast(1)
        val cur = backend.getCurrentMusicVolume().coerceIn(0, max)
        return AudioVolumeState(
            currentIndex = cur,
            maxIndex = max,
            isMuted = cur == 0,
            savedPreMuteIndex = if (cur > 0) cur else (max / 3).coerceAtLeast(1),
            coldBootCapPct = AudioVolumePolicy.clampCapPct(capPct)
        )
    }

    /** Refreshes cached volume state from hardware/OS without mutating volume. */
    fun syncFromSystem(): AudioVolumeState = synchronized(lock) {
        val next = syncFromSystemLocked()
        _state.value = next
        next
    }

    /** Toggles mute on `STREAM_MUSIC`, restoring previous non-zero volume on unmute. */
    fun toggleMute(onToggleFmMute: (() -> Unit)? = null): AudioVolumeState {
        val (next, applied) = synchronized(lock) {
            val synced = syncFromSystemLocked()
            val updated = AudioVolumePolicy.toggleMute(synced)
            val ok = backend.trySetMusicVolume(updated.currentIndex, showUi = true)
            val committed = if (ok) updated else syncFromSystemLocked()
            _state.value = committed
            committed to ok
        }
        if (applied) onToggleFmMute?.invoke()
        return next
    }

    /** Steps `STREAM_MUSIC` volume up or down cleanly (unmuting from saved index on positive step). */
    fun stepVolume(deltaSteps: Int): AudioVolumeState = synchronized(lock) {
        val synced = syncFromSystemLocked()
        val updated = AudioVolumePolicy.stepVolume(synced, deltaSteps)
        val ok = backend.trySetMusicVolume(updated.currentIndex, showUi = true)
        val committed = if (ok) updated else syncFromSystemLocked()
        _state.value = committed
        committed
    }

    /** Updates configured cold-boot cap percentage (`0` = disabled, `10..100`). */
    fun setColdBootCapPct(capPct: Int) {
        synchronized(lock) {
            _state.value = _state.value.copy(coldBootCapPct = AudioVolumePolicy.clampCapPct(capPct))
        }
    }

    /**
     * Applies opt-in downward-only safe volume cap ONCE per process cold boot under a single lock.
     * Never increases volume and is a no-op when `capPct <= 0` or if OS volume write fails.
     */
    fun applyColdBootCapOnce(capPct: Int): Boolean = synchronized(lock) {
        val clampedCap = AudioVolumePolicy.clampCapPct(capPct)
        val synced = syncFromSystemLocked().copy(coldBootCapPct = clampedCap)
        _state.value = synced
        if (clampedCap <= 0 || coldBootCapApplied.get()) return false
        val cappedIndex = AudioVolumePolicy.applyColdBootCap(synced.currentIndex, synced.maxIndex, clampedCap)
        if (cappedIndex < synced.currentIndex) {
            if (!backend.trySetMusicVolume(cappedIndex, showUi = false)) {
                _state.value = syncFromSystemLocked().copy(coldBootCapPct = clampedCap)
                return false
            }
            coldBootCapApplied.set(true)
            _state.value = synced.copy(
                currentIndex = cappedIndex,
                isMuted = cappedIndex == 0,
                savedPreMuteIndex = if (cappedIndex > 0) cappedIndex else synced.savedPreMuteIndex,
                coldBootCapPct = clampedCap
            )
            true
        } else {
            coldBootCapApplied.set(true)
            false
        }
    }

    private fun syncFromSystemLocked(): AudioVolumeState {
        val prev = _state.value
        val max = backend.getMaxMusicVolume().coerceAtLeast(1)
        val cur = backend.getCurrentMusicVolume().coerceIn(0, max)
        return prev.copy(
            currentIndex = cur,
            maxIndex = max,
            isMuted = cur == 0,
            savedPreMuteIndex = if (cur > 0) cur else prev.savedPreMuteIndex.coerceIn(1, max)
        )
    }
}
