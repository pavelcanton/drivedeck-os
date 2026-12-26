package tools.hulauncher.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.FmRadioPresets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Hardware FM Radio controller for YT5760B / XYAuto (`com.acloud.stub.extradio`).
 * Uses FGS-first `startForegroundService()` on API >= 26 and tears down `RadioService`/`QtActivity`
 * via package-scoped `KillAppSync` + `xy.fmradio.quit` on mute or external audio focus loss.
 */
class RadioController(
    context: Context? = null,
    initialFreqTenths: Int = 1023,
    initialPresetsTenths: List<Int> = FmRadioPresets.DEFAULTS,
    private val onSaveLastFreqMhz: (Double) -> Unit = {},
    private val onSavePresetsTenths: (List<Int>) -> Unit = {},
    private val onDispatchCommand: ((RadioServiceCommand) -> Unit)? = null,
    private val onSendBroadcast: ((RadioSyncBroadcast) -> Unit)? = null,
    private val onStartedPlaying: (() -> Unit)? = null,
    private val scheduler: ((Long, () -> Unit) -> Unit)? = null,
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val onTerminateBroadcast: ((RadioTerminateBroadcast) -> Unit)? = null
) {
    constructor(context: Context, prefsStore: PrefsStore, onStartedPlaying: (() -> Unit)? = null) : this(
        context = context,
        initialFreqTenths = FmRadioPresets.clampTenths((prefsStore.background.lastRadioFreqMhz * 10.0).roundToInt()),
        initialPresetsTenths = prefsStore.background.radioPresetsTenths,
        onSaveLastFreqMhz = { mhz -> prefsStore.recordRadioState(lastFreqMhz = mhz) },
        onSavePresetsTenths = { presets -> prefsStore.recordRadioState(presetsTenths = presets) },
        onStartedPlaying = onStartedPlaying
    )

    private val appContext: Context? = context?.applicationContext
    @Volatile internal var dispatchCommandHook: ((RadioServiceCommand) -> Boolean)? = null
    @Volatile internal var beforeFallbackTuneHook: (() -> Unit)? = null
    private val receiverRegistered = AtomicBoolean(false)
    private val mainHandler: Handler? by lazy { if (appContext != null) Handler(Looper.getMainLooper()) else null }
    private val dispatchLock = Any() // Serializes non-deferred play/tune IPCs (strict lock order: dispatchLock -> stateLock)
    private val persistLock = Any()  // Serializes onSaveLastFreqMhz writes (strict lock order: persistLock -> stateLock)
    private val stateLock = Any()    // Guards _state and reconciliation fields; IPC/callbacks run outside lock
    private val _state = MutableStateFlow(
        RadioState(FmRadioPresets.clampTenths(initialFreqTenths), false, FmRadioPresets.normalize(initialPresetsTenths))
    )
    val state: StateFlow<RadioState> = _state.asStateFlow()

    private var pendingOemSyncTenths: Int? = null
    private var reassertsLeft = 0
    private var radioAppOpenedAtMs = Long.MIN_VALUE
    private var syncGeneration = 0
    private var lastTerminatedGen = Int.MIN_VALUE
    private var savedStepGeneration = 0
    private var pendingSavedStepGeneration = 0
    private var pendingSavedStepBaseTenths = 0
    private var oemFreqSeq = 0
    private var saveFreqEpoch = 0L
    private var presetEpoch = 0L
    private var unregistered = false
    // GalaRadio.apk manifest declares 0 static <receiver>s (dynamic-only), so teardown broadcasts are a 0-cost
    // no-op when GalaRadio is dead; start true so boot_xyapkstart=1 / pre-existing RadioService is cleaned up once.
    private var oemRadioPotentiallyAlive = true
    private var lastTerminateUptimeMs = Long.MIN_VALUE
    private var lastUserPlayUptimeMs = Long.MIN_VALUE
    private var pendingDeferredPlay = false
    private var inFlightUserPlayCount = 0

    private val radioReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                val action = intent?.action ?: return
                var extrasLoaded = false
                var cachedExtras: Bundle? = null
                dispatchRadioIntent(action) { key ->
                    if (!extrasLoaded) {
                        extrasLoaded = true
                        cachedExtras = intent.extras
                    }
                    cachedExtras?.get(key)
                }
            } catch (_: Throwable) {
                // Guard against malformed / BadParcelableException intents from third-party/ROM senders
            }
        }
    }

    internal fun dispatchRadioIntent(action: String?, extraProvider: (String) -> Any?) {
        fun boundAny(raw: Any?): Any? =
            if (raw is CharSequence) RadioProtocol.boundExtraCharSequence(raw, MAX_RADIO_EXTRA_LEN + 1) else raw
        when (action) {
            ACTION_SET_AUDIO_TO_GPS, ACTION_SET_AUDIO_TO_RADIO -> onRadioBroadcast(action = action)
            ACTION_IS_PLAY -> onRadioBroadcast(action = action, isPlayRaw = boundAny(extraProvider(RadioServiceCommand.EXTRA_IS_PLAY)))
            ACTION_FREQ_VALUE, ACTION_UPDATE_FREQ -> onRadioBroadcast(
                action = action,
                fmOrAm = RadioProtocol.boundExtraCharSequence(extraProvider("fmoram") as? CharSequence, MAX_RADIO_EXTRA_LEN + 1),
                freqStr = RadioProtocol.boundExtraCharSequence(extraProvider("freqstr") as? CharSequence, MAX_RADIO_EXTRA_LEN + 1),
                freqAny = boundAny(extraProvider("freq")),
                valueAny = boundAny(extraProvider("value")),
                origin = RadioProtocol.boundExtraCharSequence(extraProvider(RadioSyncBroadcast.EXTRA_ORIGIN) as? CharSequence)
            )
        }
    }

    internal fun onRadioBroadcast(
        action: String,
        fmOrAm: String? = null,
        freqStr: String? = null,
        freqAny: Any? = null,
        valueAny: Any? = null,
        isPlayRaw: Any? = null,
        origin: String? = null
    ) {
        when (action) {
            ACTION_FREQ_VALUE, ACTION_UPDATE_FREQ -> {
                if (origin == RadioSyncBroadcast.ORIGIN_LAUNCHER) return
                // Reject missing or AM kHz extras on xy.update.freq that could alias to FM tenths.
                if (action == ACTION_UPDATE_FREQ && (freqAny == null || !RadioProtocol.isValidUpdateFreqExtra(freqAny))) return
                val parsedTenths = parseBroadcastFreqUpdate(fmOrAm, freqStr, freqAny, valueAny) ?: return
                onOemFrequency(parsedTenths.coerceIn(MIN_TENTHS, MAX_TENTHS))
            }
            ACTION_IS_PLAY -> {
                val playing = parseIsPlayValue(isPlayRaw) ?: return
                synchronized(stateLock) {
                    val now = clockMs()
                    if (!playing) {
                        oemRadioPotentiallyAlive = true
                        if (isWithinUserPlayGuardLocked(now)) return
                        resetPendingPlaybackLocked()
                    } else {
                        if (!_state.value.isPlaying && remainingTerminateSettleMsLocked(now) > 0L) return
                        oemRadioPotentiallyAlive = true
                    }
                    _state.value = _state.value.copy(isPlaying = playing)
                }
                if (playing) onStartedPlaying?.invoke()
            }
            ACTION_SET_AUDIO_TO_GPS -> {
                synchronized(stateLock) {
                    val now = clockMs()
                    oemRadioPotentiallyAlive = true
                    if (isWithinUserPlayGuardLocked(now)) return
                    resetPendingPlaybackLocked()
                    _state.value = _state.value.copy(isPlaying = false)
                }
            }
            ACTION_SET_AUDIO_TO_RADIO -> {
                synchronized(stateLock) {
                    if (!_state.value.isPlaying && remainingTerminateSettleMsLocked(clockMs()) > 0L) return
                    oemRadioPotentiallyAlive = true
                    _state.value = _state.value.copy(isPlaying = true)
                }
                onStartedPlaying?.invoke()
            }
        }
    }

    /** Tears down zombie GalaRadio `RadioService` whenever FM was playing, syncing, or potentially alive. */
    fun onExternalAudioTookFocus() {
        val termGen = synchronized(stateLock) {
            val current = _state.value
            val terminate = current.isPlaying || pendingOemSyncTenths != null || oemRadioPotentiallyAlive
            resetPendingPlaybackLocked()
            if (current.isPlaying) _state.value = current.copy(isPlaying = false)
            if (terminate) {
                oemRadioPotentiallyAlive = false; lastTerminateUptimeMs = clockMs(); syncGeneration
            } else null
        }
        termGen?.let { terminateOemRadioService(it) }
    }

    private fun onOemFrequency(tenths: Int) {
        var reassertTenths: Int? = null
        var reassertGen = 0
        var freqSave: Pair<Long, Int>? = null
        synchronized(stateLock) {
            oemRadioPotentiallyAlive = true
            // CONCURRENCY-008: Ignore stale pre-dispatch OEM frequency echoes from dying GalaRadio
            // while a deferred tune command is still awaiting TERMINATE_SETTLE_MS dispatch.
            if (pendingDeferredPlay && pendingOemSyncTenths != null) return
            if (tenths != _state.value.freqTenths || (pendingSavedStepGeneration != 0 && tenths != pendingSavedStepBaseTenths)) {
                oemFreqSeq++
            }
            if (pendingSavedStepGeneration != 0) {
                if (!pendingDeferredPlay) {
                    if (tenths != pendingSavedStepBaseTenths) pendingSavedStepGeneration = 0
                } else pendingSavedStepBaseTenths = tenths
            }
            val pending = pendingOemSyncTenths
            if (pending != null) {
                if (tenths == pending) {
                    clearPendingSyncLocked()
                } else if (isWithinOpenWindowLocked() && reassertsLeft > 0) {
                    reassertsLeft--
                    reassertTenths = pending
                    reassertGen = syncGeneration
                } else {
                    clearPendingSyncLocked()
                }
            }
            if (reassertTenths == null) {
                if (_state.value.freqTenths != tenths) {
                    _state.value = _state.value.copy(freqTenths = tenths)
                    freqSave = ++saveFreqEpoch to tenths
                }
            }
        }
        reassertTenths?.let { reassertPendingFrequency(it, reassertGen); return }
        freqSave?.let { (epoch, savedTenths) -> saveLastFreqSerialized(epoch, savedTenths) }
    }

    fun register() {
        synchronized(stateLock) { unregistered = false }
        val ctx = appContext ?: return
        if (!receiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            listOf(ACTION_FREQ_VALUE, ACTION_UPDATE_FREQ, ACTION_IS_PLAY, ACTION_SET_AUDIO_TO_GPS, ACTION_SET_AUDIO_TO_RADIO)
                .forEach(::addAction)
        }
        try {
            ContextCompat.registerReceiver(ctx, radioReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            receiverRegistered.set(false)
            Log.w(TAG, "Radio broadcast receiver registration failed: ${e.javaClass.simpleName}")
        }
    }

    fun unregister() {
        synchronized(stateLock) {
            unregistered = true
            val clearOptimistic = pendingDeferredPlay
            resetPendingPlaybackLocked()
            if (clearOptimistic) _state.value = _state.value.copy(isPlaying = false)
        }
        if (appContext != null) mainHandler?.removeCallbacksAndMessages(null)
        val ctx = appContext ?: return
        if (!receiverRegistered.compareAndSet(true, false)) return
        runCatching { ctx.unregisterReceiver(radioReceiver) }
    }

    fun stepFrequency(deltaTenths: Int) {
        val current = synchronized(stateLock) { _state.value.freqTenths }
        val rawNext = current.toLong() + deltaTenths.toLong()
        val next = when {
            rawNext > MAX_TENTHS -> MIN_TENTHS
            rawNext < MIN_TENTHS -> MAX_TENTHS
            else -> rawNext.toInt()
        }
        setFrequencyTenths(next)
    }

    fun setFrequencyTenths(tenths: Int) = setFrequencyTenthsInternal(tenths, expectedGen = null)

    private fun setFrequencyTenthsInternal(tenths: Int, expectedGen: Int? = null) {
        if (!canDispatch()) return
        val clamped = FmRadioPresets.clampTenths(tenths)
        var deferred: Triple<Long, Int, Long>? = null
        var deferredCmds: List<RadioServiceCommand>? = null
        var committedSaveEpoch: Long? = null
        synchronized(dispatchLock) {
            var wasEff = false
            var delayMs = 0L
            var startGen = 0
            var deferredGen = 0
            var deferredEpoch = 0L
            synchronized(stateLock) {
                if (unregistered) return
                if (expectedGen != null && (syncGeneration != expectedGen || !_state.value.isPlaying)) return
                val now = clockMs()
                delayMs = remainingTerminateSettleMsLocked(now)
                wasEff = delayMs == 0L && _state.value.isPlaying && !pendingDeferredPlay
                if (delayMs > 0L) {
                    deferredGen = applyTuneStateLocked(clamped, now, true)
                    deferredEpoch = ++saveFreqEpoch
                } else {
                    startGen = syncGeneration
                    inFlightUserPlayCount++
                }
            }
            val cmds = buildTuneCommands(clamped, wasEff)
            if (delayMs > 0L) {
                deferred = Triple(delayMs, deferredGen, deferredEpoch)
                deferredCmds = cmds
            } else {
                val ok = runNonDeferred(startGen, { dispatchAllStatus(cmds) }, {
                    applyTuneStateLocked(clamped, clockMs(), false)
                    committedSaveEpoch = ++saveFreqEpoch
                })
                if (!ok) return
            }
        }
        deferred?.let { (delayMs, deferredGen, deferredEpoch) ->
            saveLastFreqSerialized(deferredEpoch, clamped)
            onStartedPlaying?.invoke()
            scheduleDeferredPlay(delayMs, deferredGen, dispatch = { dispatchAllStatus(deferredCmds.orEmpty()) }) { sendSyncBroadcast(clamped) }
            return
        }
        committedSaveEpoch?.let { saveLastFreqSerialized(it, clamped) }
        sendSyncBroadcast(clamped)
        onStartedPlaying?.invoke()
    }

    /** Saves the currently tuned FM frequency into one of the 4 persistent quick-access preset slots. */
    fun saveCurrentFreqToPreset(slotIndex: Int) {
        if (slotIndex !in 0 until FmRadioPresets.PRESET_COUNT) return
        val snapshot = synchronized(stateLock) {
            val current = _state.value
            val next = FmRadioPresets.withSlot(current.presetsTenths, slotIndex, current.freqTenths)
            if (next == current.presetsTenths) return@synchronized null
            _state.value = current.copy(presetsTenths = next)
            ++presetEpoch to next
        } ?: return
        synchronized(persistLock) {
            if (synchronized(stateLock) { presetEpoch } != snapshot.first) return
            onSavePresetsTenths(snapshot.second)
        }
    }

    /** Refreshes in-memory presets immediately after importing `backup.json`. */
    fun reloadPresets(presetsTenths: List<Int>) {
        val normalized = FmRadioPresets.normalize(presetsTenths)
        synchronized(stateLock) { ++presetEpoch }
        synchronized(persistLock) {
            synchronized(stateLock) {
                ++presetEpoch
                val current = _state.value
                if (current.presetsTenths != normalized) _state.value = current.copy(presetsTenths = normalized)
            }
        }
    }

    fun seekUp() = stepSavedStation(next = true)
    fun seekDown() = stepSavedStation(next = false)

    /** Steps GalaRadio saved stations (`frd`/`rev`), falling back to launcher presets after [SAVED_STEP_FALLBACK_MS]. */
    private fun stepSavedStation(next: Boolean) {
        if (!canDispatch()) { synchronized(stateLock) { pendingSavedStepGeneration = 0 }; return }
        var baseTenths = 0
        var deferred: Triple<Long, Int, Int>? = null
        var deferredCmds: List<RadioServiceCommand>? = null
        var token = 0
        synchronized(dispatchLock) {
            var wasEff = false; var delayMs = 0L; var startGen = 0; var startFreqSeq = 0
            var deferredGen = 0; var deferredToken = 0
            synchronized(stateLock) {
                if (unregistered) { pendingSavedStepGeneration = 0; return }
                val now = clockMs()
                baseTenths = _state.value.freqTenths
                delayMs = remainingTerminateSettleMsLocked(now)
                wasEff = delayMs == 0L && _state.value.isPlaying && !pendingDeferredPlay
                if (delayMs > 0L) {
                    val (g, t) = applySavedStepStateLocked(baseTenths, now, true)
                    deferredGen = g; deferredToken = t
                } else {
                    startGen = syncGeneration; startFreqSeq = oemFreqSeq; inFlightUserPlayCount++
                }
            }
            val stepCmd = buildSavedStationStepCommand(next)
            val cmds = if (wasEff) listOf(stepCmd) else listOf(buildPlayToggleCommand(true), stepCmd)
            if (delayMs > 0L) {
                deferred = Triple(delayMs, deferredGen, deferredToken)
                deferredCmds = cmds
            } else {
                val ok = runNonDeferred(
                    startGen,
                    { dispatchAllStatus(cmds) },
                    onCommitLocked = {
                        if (oemFreqSeq == startFreqSeq) {
                            token = applySavedStepStateLocked(baseTenths, clockMs(), false).second
                        } else {
                            clearPendingSyncLocked(); markUserPlayLocked(clockMs(), false)
                            pendingSavedStepGeneration = 0; _state.value = _state.value.copy(isPlaying = true)
                        }
                    },
                    onAbortedLocked = { pendingSavedStepGeneration = 0 }
                )
                if (!ok) return
            }
        }
        deferred?.let { (delayMs, deferredGen, deferredToken) ->
            onStartedPlaying?.invoke()
            scheduleDeferredPlay(delayMs, deferredGen, deferredToken, { dispatchAllStatus(deferredCmds.orEmpty()) }) {
                val currentBase = synchronized(stateLock) {
                    if (pendingSavedStepGeneration == deferredToken) pendingSavedStepBaseTenths else baseTenths
                }
                scheduleSavedStepFallback(deferredToken, currentBase, next)
            }
            return
        }
        onStartedPlaying?.invoke()
        if (token != 0) scheduleSavedStepFallback(token, baseTenths, next)
    }

    private fun scheduleSavedStepFallback(token: Int, baseTenths: Int, next: Boolean) {
        schedule(
            delayMs = SAVED_STEP_FALLBACK_MS,
            onStale = {
                synchronized(stateLock) {
                    if (pendingSavedStepGeneration == token) pendingSavedStepGeneration = 0
                }
            }
        ) {
            val fallback = synchronized(stateLock) {
                if (pendingSavedStepGeneration != token || !_state.value.isPlaying) return@schedule
                pendingSavedStepGeneration = 0
                val target = FmRadioPresets.resolveNextPresetTenths(baseTenths, _state.value.presetsTenths, forward = next)
                    ?: return@schedule
                target to syncGeneration
            }
            beforeFallbackTuneHook?.invoke()
            setFrequencyTenthsInternal(fallback.first, expectedGen = fallback.second)
        }
    }

    fun togglePlayMute() {
        val muteGen = synchronized(stateLock) {
            if (unregistered) return@synchronized null
            if (_state.value.isPlaying) {
                resetPendingPlaybackLocked()
                oemRadioPotentiallyAlive = false; lastTerminateUptimeMs = clockMs()
                _state.value = _state.value.copy(isPlaying = false)
                syncGeneration
            } else null
        }
        if (muteGen != null) { terminateOemRadioService(muteGen); return }
        var deferred: Pair<Long, Int>? = null
        var started = false
        val cmd = buildPlayToggleCommand(true)
        synchronized(dispatchLock) {
            var delayMs = 0L; var startGen = 0; var deferredGen = 0
            val proceed = synchronized(stateLock) {
                if (unregistered || _state.value.isPlaying) return@synchronized false
                pendingSavedStepGeneration = 0
                if (!canDispatch()) return@synchronized false
                val now = clockMs()
                delayMs = remainingTerminateSettleMsLocked(now)
                if (delayMs > 0L) {
                    deferredGen = markUserPlayLocked(now, true)
                    _state.value = _state.value.copy(isPlaying = true)
                } else { startGen = syncGeneration; inFlightUserPlayCount++ }
                true
            }
            if (!proceed) return
            if (delayMs > 0L) deferred = delayMs to deferredGen else {
                started = runNonDeferred(startGen, { dispatchSingleStatus(cmd) }, {
                    markUserPlayLocked(clockMs(), false)
                    _state.value = _state.value.copy(isPlaying = true)
                })
            }
        }
        deferred?.let { (delayMs, deferredGen) ->
            onStartedPlaying?.invoke()
            scheduleDeferredPlay(delayMs, deferredGen, dispatch = { dispatchSingleStatus(cmd) })
            return
        }
        if (started) onStartedPlaying?.invoke()
    }

    private fun runNonDeferred(startGen: Int, dispatch: () -> Int, onCommitLocked: () -> Unit, onAbortedLocked: () -> Unit = {}): Boolean {
        var threw = true
        return try {
            val status = dispatch(); threw = false
            executeNonDeferred(startGen, status, onCommitLocked, onAbortedLocked)
        } finally { if (threw) synchronized(stateLock) { inFlightUserPlayCount-- } }
    }

    private fun executeNonDeferred(
        startGen: Int, status: Int, onCommitLocked: () -> Unit, onAbortedLocked: () -> Unit = {}
    ): Boolean {
        var termGen: Int? = null
        val committed = synchronized(stateLock) {
            inFlightUserPlayCount--
            val any = status != DISPATCH_NONE
            if (any) oemRadioPotentiallyAlive = true
            when {
                syncGeneration != startGen -> {
                    if (!_state.value.isPlaying && any) {
                        oemRadioPotentiallyAlive = false; lastTerminateUptimeMs = clockMs(); termGen = syncGeneration
                    }
                    false
                }
                status != DISPATCH_ALL -> { onAbortedLocked(); false }
                else -> { onCommitLocked(); true }
            }
        }
        termGen?.let { dispatchTerminateLocked(it) }
        return committed
    }

    private fun resetPendingPlaybackLocked() {
        pendingSavedStepGeneration = 0
        pendingDeferredPlay = false
        clearPendingSyncLocked()
        syncGeneration++
    }

    private fun markUserPlayLocked(nowMs: Long, deferred: Boolean): Int {
        lastUserPlayUptimeMs = nowMs; oemRadioPotentiallyAlive = true; pendingDeferredPlay = deferred
        return ++syncGeneration
    }

    private fun applyTuneStateLocked(clamped: Int, nowMs: Long, deferred: Boolean): Int {
        pendingSavedStepGeneration = 0
        _state.value = _state.value.copy(freqTenths = clamped, isPlaying = true)
        pendingOemSyncTenths = clamped; reassertsLeft = MAX_REASSERTS
        return markUserPlayLocked(nowMs, deferred)
    }

    private fun applySavedStepStateLocked(baseTenths: Int, nowMs: Long, deferred: Boolean): Pair<Int, Int> {
        clearPendingSyncLocked()
        val gen = markUserPlayLocked(nowMs, deferred)
        val token = ++savedStepGeneration
        pendingSavedStepGeneration = token; pendingSavedStepBaseTenths = baseTenths
        _state.value = _state.value.copy(isPlaying = true)
        return gen to token
    }

    private fun scheduleDeferredPlay(
        delayMs: Long,
        gen: Int,
        expectedStepToken: Int = 0,
        dispatch: () -> Int,
        onDispatched: () -> Unit = {}
    ) {
        schedule(
            delayMs = delayMs,
            onStale = {
                synchronized(stateLock) {
                    if (gen == syncGeneration) {
                        pendingDeferredPlay = false
                        clearPendingSyncLocked()
                        if (expectedStepToken != 0 && pendingSavedStepGeneration == expectedStepToken) {
                            pendingSavedStepGeneration = 0
                        }
                        _state.value = _state.value.copy(isPlaying = false)
                    }
                }
            }
        ) {
            var runCallback = false
            synchronized(dispatchLock) {
                var seqBefore = 0
                val stillValid = synchronized(stateLock) {
                    val valid = !unregistered && gen == syncGeneration && _state.value.isPlaying &&
                        (expectedStepToken == 0 || pendingSavedStepGeneration == expectedStepToken)
                    if (valid) { inFlightUserPlayCount++; seqBefore = oemFreqSeq }
                    else if (gen == syncGeneration) pendingDeferredPlay = false
                    valid
                }
                if (!stillValid) return@schedule
                var status = DISPATCH_NONE
                var termGen: Int? = null
                try { status = dispatch() } finally {
                    val any = status != DISPATCH_NONE
                    synchronized(stateLock) {
                        inFlightUserPlayCount--
                        if (any) oemRadioPotentiallyAlive = true
                        if (gen == syncGeneration) {
                            pendingDeferredPlay = false
                            if (status == DISPATCH_ALL) {
                                lastUserPlayUptimeMs = clockMs()
                                if (expectedStepToken != 0 && oemFreqSeq != seqBefore) {
                                    if (pendingSavedStepGeneration == expectedStepToken) pendingSavedStepGeneration = 0
                                } else runCallback = true
                            } else {
                                clearPendingSyncLocked()
                                if (expectedStepToken != 0 && pendingSavedStepGeneration == expectedStepToken) pendingSavedStepGeneration = 0
                                _state.value = _state.value.copy(isPlaying = false)
                            }
                        } else if (!_state.value.isPlaying && any) {
                            oemRadioPotentiallyAlive = false; lastTerminateUptimeMs = clockMs(); termGen = syncGeneration
                        }
                    }
                }
                termGen?.let { dispatchTerminateLocked(it) }
            }
            if (runCallback) onDispatched()
        }
    }

    /** Re-asserts a pending launcher tune if GalaRadio's freshly opened `QtActivity` snaps to a stale frequency. */
    fun onRadioAppOpened() {
        val snapshot = synchronized(stateLock) {
            radioAppOpenedAtMs = clockMs()
            oemRadioPotentiallyAlive = true
            val pending = pendingOemSyncTenths ?: return@synchronized null
            pending to syncGeneration
        } ?: return
        val (pending, generation) = snapshot
        for (delayMs in REASSERT_DELAYS_MS) {
            schedule(delayMs) {
                if (synchronized(stateLock) { pendingOemSyncTenths == pending && generation == syncGeneration }) {
                    reassertPendingFrequency(pending, generation)
                }
            }
        }
        val clearSync: () -> Unit = { synchronized(stateLock) { if (generation == syncGeneration) clearPendingSyncLocked() } }
        schedule(OEM_OPEN_WINDOW_MS, onStale = clearSync, block = clearSync)
    }

    private fun canDispatch(): Boolean = dispatchCommandHook != null || onDispatchCommand != null || appContext != null

    private fun remainingTerminateSettleMsLocked(nowMs: Long): Long {
        if (lastTerminateUptimeMs == Long.MIN_VALUE) return 0L
        val elapsed = nowMs - lastTerminateUptimeMs
        return if (elapsed in 0L until TERMINATE_SETTLE_MS) TERMINATE_SETTLE_MS - elapsed else 0L
    }

    private fun isWithinUserPlayGuardLocked(nowMs: Long): Boolean =
        inFlightUserPlayCount > 0 ||
            (lastUserPlayUptimeMs != Long.MIN_VALUE && (nowMs - lastUserPlayUptimeMs) in 0L until PLAY_GPS_GUARD_MS)

    private fun isWithinOpenWindowLocked(): Boolean =
        radioAppOpenedAtMs != Long.MIN_VALUE && (clockMs() - radioAppOpenedAtMs) in 0L..OEM_OPEN_WINDOW_MS

    private fun reassertPendingFrequency(tenths: Int, expectedGen: Int) {
        var shouldSendSync = false
        synchronized(dispatchLock) {
            val stillValid = synchronized(stateLock) { syncGeneration == expectedGen && pendingOemSyncTenths == tenths }
            if (!stillValid) return
            val ok = dispatchServiceCommand(buildSetFreqCommand(tenths))
            val termGen = synchronized(stateLock) {
                if (ok) oemRadioPotentiallyAlive = true
                if (syncGeneration != expectedGen) {
                    if (!_state.value.isPlaying && ok) {
                        oemRadioPotentiallyAlive = false; lastTerminateUptimeMs = clockMs(); syncGeneration
                    } else null
                } else {
                    if (ok) shouldSendSync = true; null
                }
            }
            termGen?.let { dispatchTerminateLocked(it) }
        }
        if (shouldSendSync) sendSyncBroadcast(tenths)
    }

    private fun clearPendingSyncLocked() { pendingOemSyncTenths = null; reassertsLeft = 0 }

    private fun saveLastFreqSerialized(expectedEpoch: Long, tenths: Int) {
        synchronized(persistLock) {
            val current = synchronized(stateLock) { saveFreqEpoch }
            if (expectedEpoch != current) return
            onSaveLastFreqMhz(tenths / 10.0)
        }
    }

    private fun schedule(delayMs: Long, onStale: () -> Unit = {}, block: () -> Unit) {
        if (synchronized(stateLock) { unregistered }) { runCatching(onStale); return }
        val scheduledAtMs = clockMs()
        val guarded: () -> Unit = {
            val elapsed = clockMs() - scheduledAtMs
            val stale = elapsed < 0L || elapsed > delayMs + STALE_TIMER_SLACK_MS
            if (!synchronized(stateLock) { unregistered }) {
                if (stale) runCatching(onStale) else block()
            }
        }
        val custom = scheduler
        val enqueued = if (custom != null) {
            runCatching { custom.invoke(delayMs, guarded); true }.getOrDefault(false)
        } else {
            runCatching { mainHandler?.postDelayed({ runCatching(guarded) }, delayMs) == true }.getOrDefault(false)
        }
        if (!enqueued) runCatching(onStale)
    }

    private fun sendSyncBroadcast(tenths: Int) {
        val broadcast = RadioSyncBroadcast(ACTION_UPDATE_FREQ, tenths.coerceIn(MIN_TENTHS, MAX_TENTHS) * 100)
        onSendBroadcast?.let { it(broadcast); return }
        val ctx = appContext ?: return
        runCatching { ctx.sendBroadcast(broadcast.toIntent()) }
            .onFailure { Log.w(TAG, "xy.update.freq broadcast failed: ${it.javaClass.simpleName}") }
    }

    private fun terminateOemRadioService(expectedGen: Int) {
        synchronized(dispatchLock) { dispatchTerminateLocked(expectedGen) }
    }

    private fun dispatchTerminateLocked(expectedGen: Int) {
        val shouldSend = synchronized(stateLock) {
            if (syncGeneration != expectedGen || _state.value.isPlaying || lastTerminatedGen == expectedGen) false
            else { lastTerminatedGen = expectedGen; true }
        }
        if (!shouldSend) return
        val broadcasts = buildTerminateBroadcasts()
        onTerminateBroadcast?.let { cb -> broadcasts.forEach(cb); return }
        val ctx = appContext ?: return
        for (b in broadcasts) {
            runCatching { ctx.sendBroadcast(b.toIntent()) }
                .onFailure { Log.w(TAG, "${b.action} broadcast failed: ${it.javaClass.simpleName}") }
        }
    }

    private fun dispatchSingleStatus(command: RadioServiceCommand): Int =
        if (dispatchServiceCommand(command)) DISPATCH_ALL else DISPATCH_NONE

    private fun dispatchAllStatus(commands: List<RadioServiceCommand>): Int {
        var any = false
        for (cmd in commands) {
            if (dispatchServiceCommand(cmd)) any = true else return if (any) DISPATCH_PARTIAL else DISPATCH_NONE
        }
        return DISPATCH_ALL
    }

    private fun dispatchServiceCommand(command: RadioServiceCommand): Boolean {
        dispatchCommandHook?.let { return it(command) }
        onDispatchCommand?.let { it(command); return true }
        val ctx = appContext ?: return false
        val intent = command.toIntent()
        var loggedFailure = false
        val dispatched = dispatchServiceIntentWithFallback(
            startService = { ctx.startService(intent) },
            startForegroundService = { ctx.startForegroundService(intent) },
            sdkInt = Build.VERSION.SDK_INT,
            onFailure = { msg, err -> loggedFailure = true; Log.w(TAG, "$msg (${command.action}): ${err.javaClass.simpleName}") }
        )
        if (!dispatched && !loggedFailure) Log.w(TAG, "Radio service command dispatch failed: ${command.action}")
        return dispatched
    }

    companion object {
        private const val TAG = "RadioController"
        private const val DISPATCH_NONE = 0
        private const val DISPATCH_PARTIAL = 1
        private const val DISPATCH_ALL = 2
        const val MIN_TENTHS = RadioProtocol.MIN_TENTHS
        const val MAX_TENTHS = RadioProtocol.MAX_TENTHS
        const val MAX_RADIO_EXTRA_LEN = RadioProtocol.MAX_RADIO_EXTRA_LEN

        const val ACTION_FREQ_VALUE = RadioProtocol.ACTION_FREQ_VALUE
        const val ACTION_UPDATE_FREQ = RadioProtocol.ACTION_UPDATE_FREQ
        const val ACTION_IS_PLAY = RadioProtocol.ACTION_IS_PLAY
        const val ACTION_SET_AUDIO_TO_GPS = RadioProtocol.ACTION_SET_AUDIO_TO_GPS
        const val ACTION_SET_AUDIO_TO_RADIO = RadioProtocol.ACTION_SET_AUDIO_TO_RADIO
        const val ACTION_MAINUI_UPDATE = RadioProtocol.ACTION_MAINUI_UPDATE
        const val ACTION_FM_QUIT = RadioProtocol.ACTION_FM_QUIT
        const val EXTRA_MAINUI_EXTRAS = RadioProtocol.EXTRA_MAINUI_EXTRAS
        const val CMD_KILL_APP_SYNC = RadioProtocol.CMD_KILL_APP_SYNC
        const val KILL_APP_TARGET_EXTRADIO = RadioProtocol.KILL_APP_TARGET_EXTRADIO
        const val FM_KHZ_MIN = RadioProtocol.FM_KHZ_MIN
        const val FM_KHZ_MAX = RadioProtocol.FM_KHZ_MAX

        /** After the launcher opens GalaRadio, a mismatching echo within this window is a cold-start snap. */
        const val OEM_OPEN_WINDOW_MS = 5_000L
        internal val REASSERT_DELAYS_MS = longArrayOf(1_200L, 2_800L)
        private const val MAX_REASSERTS = 3
        /** Wait window for GalaRadio `frd`/`rev` to emit a new station before falling back to launcher presets. */
        const val SAVED_STEP_FALLBACK_MS = 450L
        /** Settle window after `KillAppSync`/`xy.fmradio.quit` before rapid Play/Tune dispatches FGS start. */
        const val TERMINATE_SETTLE_MS = 350L
        /** Window after explicit user Play/Tune during which late `ACTION_SET_AUDIO_TO_GPS` / `ACTION_IS_PLAY(0)` echoes are ignored. */
        const val PLAY_GPS_GUARD_MS = 400L
        /** Maximum acceptable timer jitter before treating a delayed callback as stale post-ACC-sleep. */
        internal const val STALE_TIMER_SLACK_MS = 5_000L

        internal fun dispatchServiceIntentWithFallback(
            startService: () -> Any?,
            startForegroundService: () -> Any?,
            sdkInt: Int = Build.VERSION.SDK_INT,
            onFailure: (String, Exception) -> Unit = { _, _ -> }
        ): Boolean = RadioProtocol.dispatchServiceIntentWithFallback(startService, startForegroundService, sdkInt, onFailure)

        internal fun buildSetFreqCommand(tenths: Int): RadioServiceCommand = RadioProtocol.buildSetFreqCommand(tenths)
        internal fun buildSavedStationStepCommand(next: Boolean): RadioServiceCommand = RadioProtocol.buildSavedStationStepCommand(next)
        internal fun buildPlayToggleCommand(playing: Boolean): RadioServiceCommand = RadioProtocol.buildPlayToggleCommand(playing)
        internal fun buildTerminateBroadcasts(): List<RadioTerminateBroadcast> = RadioProtocol.buildTerminateBroadcasts()
        internal fun buildTuneCommands(tenths: Int, wasPlaying: Boolean): List<RadioServiceCommand> = RadioProtocol.buildTuneCommands(tenths, wasPlaying)
        internal fun parseIsPlayValue(raw: Any?): Boolean? = RadioProtocol.parseIsPlayValue(raw)
        internal fun parseBroadcastFreqUpdate(fmOrAm: String?, freqStrExtra: String?, freqExtraAny: Any?, valueExtraAny: Any?): Int? =
            RadioProtocol.parseBroadcastFreqUpdate(fmOrAm, freqStrExtra, freqExtraAny, valueExtraAny)
        internal fun parseAnyFreqToTenths(raw: Any?): Int? = RadioProtocol.parseAnyFreqToTenths(raw)
        internal fun parseFreqToTenths(rawStr: String?, rawInt: Int = -1): Int? = RadioProtocol.parseFreqToTenths(rawStr, rawInt)
    }
}
