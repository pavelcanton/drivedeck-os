package tools.hulauncher.service

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.FmRadioPresets
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.truncate

@Immutable
data class RadioState(
    val freqTenths: Int = 1023, // 102.3 MHz stored as integer tenths (zero floating drift)
    val isPlaying: Boolean = false,
    val presetsTenths: List<Int> = FmRadioPresets.DEFAULTS
) {
    val freqMhz: Double get() = freqTenths / 10.0
    val formattedMhz: String get() = FmRadioPresets.formatTenths(freqTenths)
}

/** Explicit XYAuto GalaRadio service command verified from GalaRadio.apk (`RadioService.parseIntent`). */
data class RadioServiceCommand(
    val action: String,
    val componentPackage: String = RADIO_PACKAGE,
    val componentClass: String = RADIO_SERVICE_CLASS,
    val method: String? = null,
    val paramFreqKhz: Int? = null,
    val isPlay: Int? = null
) {
    fun toIntent(): Intent = Intent(action).apply {
        component = ComponentName(componentPackage, componentClass)
        if (method != null) putExtra(EXTRA_METHOD, method)
        if (paramFreqKhz != null) putExtra(EXTRA_PARAM_FREQ, paramFreqKhz)
        if (isPlay != null) putExtra(EXTRA_IS_PLAY, isPlay)
    }

    companion object {
        const val RADIO_PACKAGE = "com.acloud.stub.extradio"
        const val RADIO_SERVICE_CLASS = "com.radio.service.RadioService"
        const val ACTION_CONTROL_RADIO = "com.android.xygala.ACTION_CONTROL_RADIO"
        const val ACTION_IS_PLAY = "xy.android.radio.isplay"
        /** Freeze-free saved-station steps (`Savelast`/`SaveNext`) — never enters `Tuner.mIsScaning` hang loop. */
        const val ACTION_FM_PREV = "xy.android.fmradio.rev"
        const val ACTION_FM_NEXT = "xy.android.fmradio.frd"
        const val EXTRA_METHOD = "method"
        const val EXTRA_PARAM_FREQ = "param_freq"
        const val EXTRA_IS_PLAY = "isplay"
        const val METHOD_SET_FREQ = "method_setFreq"
    }
}

/** Package-scoped UI-sync broadcast for GalaRadio's `QtActivity` (`xy.update.freq`, int extra `freq` in kHz). */
data class RadioSyncBroadcast(
    val action: String,
    val freqKhz: Int,
    val targetPackage: String = RadioServiceCommand.RADIO_PACKAGE
) {
    fun toIntent(): Intent = Intent(action).apply {
        setPackage(targetPackage)
        putExtra(EXTRA_FREQ, freqKhz)
        putExtra(EXTRA_ORIGIN, ORIGIN_LAUNCHER)
    }

    companion object {
        const val EXTRA_FREQ = "freq"
        const val EXTRA_ORIGIN = "lacetti_origin"
        const val ORIGIN_LAUNCHER = "tools.hulauncher"
    }
}

/** Package-scoped teardown broadcast (`KillAppSync` + `xy.fmradio.quit`) preventing zombie wake receivers. */
data class RadioTerminateBroadcast(
    val action: String,
    val targetPackage: String = RadioServiceCommand.RADIO_PACKAGE,
    val extrasKey: String? = null,
    val extrasValues: List<String>? = null
) {
    fun toIntent(): Intent = Intent(action).apply {
        setPackage(targetPackage)
        if (extrasKey != null && extrasValues != null) putExtra(extrasKey, extrasValues.toTypedArray())
    }
}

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
    @Volatile private var receiverRegistered = false
    private val mainHandler: Handler? by lazy { if (appContext != null) Handler(Looper.getMainLooper()) else null }
    private val stateLock = Any() // Guards _state and reconciliation fields; IPC/callbacks run outside lock
    private val _state = MutableStateFlow(
        RadioState(FmRadioPresets.clampTenths(initialFreqTenths), false, FmRadioPresets.normalize(initialPresetsTenths))
    )
    val state: StateFlow<RadioState> = _state.asStateFlow()

    private var pendingOemSyncTenths: Int? = null
    private var reassertsLeft = 0
    private var radioAppOpenedAtMs = Long.MIN_VALUE
    private var syncGeneration = 0
    private var savedStepGeneration = 0
    private var pendingSavedStepGeneration = 0
    private var pendingSavedStepBaseTenths = 0
    // GalaRadio.apk manifest declares 0 static <receiver>s (dynamic-only), so teardown broadcasts are a 0-cost
    // no-op when GalaRadio is dead; start true so boot_xyapkstart=1 / pre-existing RadioService is cleaned up once.
    private var oemRadioPotentiallyAlive = true
    private var lastTerminateUptimeMs = Long.MIN_VALUE
    private var lastUserPlayUptimeMs = Long.MIN_VALUE
    private var pendingDeferredPlay = false

    private val radioReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                val action = intent?.action ?: return
                val extras = intent.extras
                onRadioBroadcast(
                    action = action,
                    fmOrAm = intent.getStringExtra("fmoram")?.take(MAX_RADIO_EXTRA_LEN),
                    freqStr = intent.getStringExtra("freqstr")?.take(MAX_RADIO_EXTRA_LEN),
                    freqAny = extras?.get("freq"),
                    valueAny = extras?.get("value"),
                    isPlayRaw = extras?.get(RadioServiceCommand.EXTRA_IS_PLAY),
                    origin = intent.getStringExtra(RadioSyncBroadcast.EXTRA_ORIGIN)?.take(MAX_RADIO_EXTRA_LEN)
                )
            } catch (_: Throwable) {
                // Guard against malformed / BadParcelableException intents from third-party/ROM senders
            }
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
                if (action == ACTION_UPDATE_FREQ && (freqAny == null || !isValidUpdateFreqExtra(freqAny))) return
                val parsedTenths = parseBroadcastFreqUpdate(fmOrAm, freqStr, freqAny, valueAny) ?: return
                onOemFrequency(parsedTenths.coerceIn(MIN_TENTHS, MAX_TENTHS))
            }
            ACTION_IS_PLAY -> {
                val playing = parseIsPlayValue(isPlayRaw) ?: return
                synchronized(stateLock) {
                    oemRadioPotentiallyAlive = true
                    if (!playing) resetPendingPlaybackLocked()
                    _state.value = _state.value.copy(isPlaying = playing)
                }
                if (playing) onStartedPlaying?.invoke()
            }
            ACTION_SET_AUDIO_TO_GPS -> {
                val now = clockMs()
                synchronized(stateLock) {
                    oemRadioPotentiallyAlive = true
                    if (isWithinUserPlayGuardLocked(now)) return
                    resetPendingPlaybackLocked()
                    _state.value = _state.value.copy(isPlaying = false)
                }
            }
            ACTION_SET_AUDIO_TO_RADIO -> {
                synchronized(stateLock) {
                    oemRadioPotentiallyAlive = true
                    _state.value = _state.value.copy(isPlaying = true)
                }
                onStartedPlaying?.invoke()
            }
        }
    }

    /** Tears down zombie GalaRadio `RadioService` whenever FM was playing, syncing, or potentially alive. */
    fun onExternalAudioTookFocus() {
        val shouldTerminate = synchronized(stateLock) {
            val current = _state.value
            val terminate = current.isPlaying || pendingOemSyncTenths != null || oemRadioPotentiallyAlive
            resetPendingPlaybackLocked()
            if (current.isPlaying) _state.value = current.copy(isPlaying = false)
            if (terminate) {
                oemRadioPotentiallyAlive = false
                lastTerminateUptimeMs = clockMs()
            }
            terminate
        }
        if (shouldTerminate) terminateOemRadioService()
    }

    private fun onOemFrequency(tenths: Int) {
        var reassertTenths: Int? = null
        var freqToSave: Int? = null
        synchronized(stateLock) {
            oemRadioPotentiallyAlive = true
            if (pendingSavedStepGeneration != 0 && tenths != pendingSavedStepBaseTenths) pendingSavedStepGeneration = 0
            val pending = pendingOemSyncTenths
            if (pending != null) {
                if (tenths == pending) clearPendingSyncLocked()
                else if (isWithinOpenWindowLocked() && reassertsLeft > 0) { reassertsLeft--; reassertTenths = pending }
                else clearPendingSyncLocked()
            }
            if (reassertTenths == null) {
                if (_state.value.freqTenths != tenths) _state.value = _state.value.copy(freqTenths = tenths)
                freqToSave = tenths
            }
        }
        reassertTenths?.let { reassertPendingFrequency(it); return }
        freqToSave?.let { onSaveLastFreqMhz(it / 10.0) }
    }

    fun register() {
        val ctx = appContext ?: return
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            listOf(ACTION_FREQ_VALUE, ACTION_UPDATE_FREQ, ACTION_IS_PLAY, ACTION_SET_AUDIO_TO_GPS, ACTION_SET_AUDIO_TO_RADIO)
                .forEach(::addAction)
        }
        try {
            ContextCompat.registerReceiver(ctx, radioReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Radio broadcast receiver registration failed: ${e.javaClass.simpleName}")
        }
    }

    fun unregister() {
        synchronized(stateLock) { resetPendingPlaybackLocked() }
        if (appContext != null) mainHandler?.removeCallbacksAndMessages(null)
        val ctx = appContext ?: return
        if (!receiverRegistered) return
        runCatching { ctx.unregisterReceiver(radioReceiver) }
        receiverRegistered = false
    }

    fun stepFrequency(deltaTenths: Int) {
        val current = synchronized(stateLock) { _state.value.freqTenths }
        var next = current + deltaTenths
        if (next > MAX_TENTHS) next = MIN_TENTHS
        if (next < MIN_TENTHS) next = MAX_TENTHS
        setFrequencyTenths(next)
    }

    fun setFrequencyTenths(tenths: Int) {
        if (!canDispatch()) return
        val clamped = FmRadioPresets.clampTenths(tenths)
        val now = clockMs()
        var wasEff = false
        var delayMs = 0L
        var startGen = 0
        var deferredGen = 0
        synchronized(stateLock) {
            wasEff = _state.value.isPlaying && !pendingDeferredPlay
            delayMs = remainingTerminateSettleMsLocked(now)
            if (delayMs > 0L) deferredGen = applyTuneStateLocked(clamped, now, true) else startGen = syncGeneration
        }
        val cmds = buildTuneCommands(clamped, wasEff)
        if (delayMs > 0L) {
            onSaveLastFreqMhz(clamped / 10.0)
            onStartedPlaying?.invoke()
            scheduleDeferredPlay(delayMs, deferredGen, dispatch = { dispatchAllStatus(cmds) }) { sendSyncBroadcast(clamped) }
            return
        }
        if (!executeNonDeferred(startGen, dispatchAllStatus(cmds), { applyTuneStateLocked(clamped, now, false) })) return
        onSaveLastFreqMhz(clamped / 10.0)
        sendSyncBroadcast(clamped)
        onStartedPlaying?.invoke()
    }

    /** Saves the currently tuned FM frequency into one of the 4 persistent quick-access preset slots. */
    fun saveCurrentFreqToPreset(slotIndex: Int) {
        if (slotIndex !in 0 until FmRadioPresets.PRESET_COUNT) return
        val updated = synchronized(stateLock) {
            val current = _state.value
            val next = FmRadioPresets.withSlot(current.presetsTenths, slotIndex, current.freqTenths)
            if (next == current.presetsTenths) return@synchronized null
            _state.value = current.copy(presetsTenths = next)
            next
        } ?: return
        onSavePresetsTenths(updated)
    }

    /** Refreshes in-memory presets immediately after importing `backup.json`. */
    fun reloadPresets(presetsTenths: List<Int>) {
        val normalized = FmRadioPresets.normalize(presetsTenths)
        synchronized(stateLock) {
            val current = _state.value
            if (current.presetsTenths != normalized) _state.value = current.copy(presetsTenths = normalized)
        }
    }

    fun seekUp() = stepSavedStation(next = true)
    fun seekDown() = stepSavedStation(next = false)

    /** Steps GalaRadio saved stations (`frd`/`rev`), falling back to launcher presets after [SAVED_STEP_FALLBACK_MS]. */
    private fun stepSavedStation(next: Boolean) {
        if (!canDispatch()) { synchronized(stateLock) { pendingSavedStepGeneration = 0 }; return }
        val now = clockMs()
        var baseTenths = 0
        var wasEff = false
        var delayMs = 0L
        var startGen = 0
        var deferredGen = 0
        var deferredToken = 0
        synchronized(stateLock) {
            baseTenths = _state.value.freqTenths
            wasEff = _state.value.isPlaying && !pendingDeferredPlay
            delayMs = remainingTerminateSettleMsLocked(now)
            if (delayMs > 0L) {
                val (g, t) = applySavedStepStateLocked(baseTenths, now, true)
                deferredGen = g; deferredToken = t
            } else startGen = syncGeneration
        }
        val stepCmd = buildSavedStationStepCommand(next)
        val cmds = if (wasEff) listOf(stepCmd) else listOf(buildPlayToggleCommand(true), stepCmd)
        if (delayMs > 0L) {
            onStartedPlaying?.invoke()
            scheduleDeferredPlay(delayMs, deferredGen, deferredToken, { dispatchAllStatus(cmds) }) {
                scheduleSavedStepFallback(deferredToken, baseTenths, next)
            }
            return
        }
        var token = 0
        val ok = executeNonDeferred(
            startGen,
            dispatchAllStatus(cmds),
            onCommitLocked = { token = applySavedStepStateLocked(baseTenths, now, false).second },
            onAbortedLocked = { pendingSavedStepGeneration = 0 }
        )
        if (!ok) return
        onStartedPlaying?.invoke()
        scheduleSavedStepFallback(token, baseTenths, next)
    }

    private fun scheduleSavedStepFallback(token: Int, baseTenths: Int, next: Boolean) {
        schedule(SAVED_STEP_FALLBACK_MS) {
            val fallbackTenths = synchronized(stateLock) {
                if (pendingSavedStepGeneration != token) return@schedule
                pendingSavedStepGeneration = 0
                FmRadioPresets.resolveNextPresetTenths(baseTenths, _state.value.presetsTenths, forward = next)
            }
            if (fallbackTenths != null) setFrequencyTenths(fallbackTenths)
        }
    }

    fun togglePlayMute() {
        val now = clockMs()
        var delayMs = 0L
        var startGen = 0
        var deferredGen = 0
        val shouldPlay = synchronized(stateLock) {
            if (_state.value.isPlaying) {
                resetPendingPlaybackLocked()
                oemRadioPotentiallyAlive = false
                lastTerminateUptimeMs = now
                _state.value = _state.value.copy(isPlaying = false)
                false
            } else {
                pendingSavedStepGeneration = 0
                if (!canDispatch()) return
                delayMs = remainingTerminateSettleMsLocked(now)
                if (delayMs > 0L) {
                    deferredGen = markUserPlayLocked(now, true)
                    _state.value = _state.value.copy(isPlaying = true)
                } else startGen = syncGeneration
                true
            }
        }
        if (!shouldPlay) { terminateOemRadioService(); return }
        val cmd = buildPlayToggleCommand(true)
        if (delayMs > 0L) {
            onStartedPlaying?.invoke()
            scheduleDeferredPlay(delayMs, deferredGen, dispatch = { dispatchSingleStatus(cmd) })
            return
        }
        if (executeNonDeferred(startGen, dispatchSingleStatus(cmd), {
                markUserPlayLocked(now, false)
                _state.value = _state.value.copy(isPlaying = true)
            })
        ) onStartedPlaying?.invoke()
    }

    private fun executeNonDeferred(
        startGen: Int,
        status: Int,
        onCommitLocked: () -> Unit,
        onAbortedLocked: () -> Unit = {}
    ): Boolean {
        var terminateRacing = false
        val committed = synchronized(stateLock) {
            val any = status != DISPATCH_NONE
            if (any) oemRadioPotentiallyAlive = true
            when {
                syncGeneration != startGen -> {
                    if (!_state.value.isPlaying && any) {
                        oemRadioPotentiallyAlive = false
                        lastTerminateUptimeMs = clockMs()
                        terminateRacing = true
                    }
                    false
                }
                status != DISPATCH_ALL -> { onAbortedLocked(); false }
                else -> { onCommitLocked(); true }
            }
        }
        if (terminateRacing) terminateOemRadioService()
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
        schedule(delayMs) {
            val stillValid = synchronized(stateLock) {
                val valid = gen == syncGeneration && _state.value.isPlaying &&
                    (expectedStepToken == 0 || pendingSavedStepGeneration == expectedStepToken)
                if (!valid && gen == syncGeneration) pendingDeferredPlay = false
                valid
            }
            if (!stillValid) return@schedule
            val status = dispatch()
            val any = status != DISPATCH_NONE
            var terminateRacing = false
            var runCallback = false
            synchronized(stateLock) {
                if (any) oemRadioPotentiallyAlive = true
                if (gen == syncGeneration) {
                    pendingDeferredPlay = false
                    if (status == DISPATCH_ALL) runCallback = true
                    else {
                        clearPendingSyncLocked()
                        if (expectedStepToken != 0 && pendingSavedStepGeneration == expectedStepToken) pendingSavedStepGeneration = 0
                        _state.value = _state.value.copy(isPlaying = false)
                    }
                } else if (!_state.value.isPlaying && any) {
                    oemRadioPotentiallyAlive = false
                    lastTerminateUptimeMs = clockMs()
                    terminateRacing = true
                }
            }
            if (terminateRacing) terminateOemRadioService() else if (runCallback) onDispatched()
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
                    reassertPendingFrequency(pending)
                }
            }
        }
        schedule(OEM_OPEN_WINDOW_MS) {
            synchronized(stateLock) { if (generation == syncGeneration) clearPendingSyncLocked() }
        }
    }

    private fun canDispatch(): Boolean = dispatchCommandHook != null || onDispatchCommand != null || appContext != null

    private fun remainingTerminateSettleMsLocked(nowMs: Long): Long {
        if (lastTerminateUptimeMs == Long.MIN_VALUE) return 0L
        val elapsed = nowMs - lastTerminateUptimeMs
        return if (elapsed in 0L until TERMINATE_SETTLE_MS) TERMINATE_SETTLE_MS - elapsed else 0L
    }

    private fun isWithinUserPlayGuardLocked(nowMs: Long): Boolean =
        lastUserPlayUptimeMs != Long.MIN_VALUE && (nowMs - lastUserPlayUptimeMs) in 0L until PLAY_GPS_GUARD_MS

    private fun isWithinOpenWindowLocked(): Boolean =
        radioAppOpenedAtMs != Long.MIN_VALUE && (clockMs() - radioAppOpenedAtMs) in 0L..OEM_OPEN_WINDOW_MS

    private fun reassertPendingFrequency(tenths: Int) {
        dispatchServiceCommand(buildSetFreqCommand(tenths)); sendSyncBroadcast(tenths)
    }

    private fun clearPendingSyncLocked() { pendingOemSyncTenths = null; reassertsLeft = 0 }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        scheduler?.invoke(delayMs, block) ?: mainHandler?.postDelayed({ runCatching(block) }, delayMs)
    }

    private fun sendSyncBroadcast(tenths: Int) {
        val broadcast = RadioSyncBroadcast(ACTION_UPDATE_FREQ, tenths.coerceIn(MIN_TENTHS, MAX_TENTHS) * 100)
        onSendBroadcast?.let { it(broadcast); return }
        val ctx = appContext ?: return
        runCatching { ctx.sendBroadcast(broadcast.toIntent()) }
            .onFailure { Log.w(TAG, "xy.update.freq broadcast failed: ${it.javaClass.simpleName}") }
    }

    private fun terminateOemRadioService() {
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
        const val MIN_TENTHS = FmRadioPresets.MIN_TENTHS   // 87.5 MHz
        const val MAX_TENTHS = FmRadioPresets.MAX_TENTHS   // 108.0 MHz
        const val MAX_RADIO_EXTRA_LEN = 32

        const val ACTION_FREQ_VALUE = "com.android.radio.widget.freq_volue"
        const val ACTION_UPDATE_FREQ = "xy.update.freq"
        const val ACTION_IS_PLAY = RadioServiceCommand.ACTION_IS_PLAY
        const val ACTION_SET_AUDIO_TO_GPS = "xy.android.galaxradio.setaudiotogps"
        const val ACTION_SET_AUDIO_TO_RADIO = "xy.android.galaxradio.setaudiotoradio"
        const val ACTION_MAINUI_UPDATE = "com.acloud.intent.android.MAINUI_UPDATE"
        const val ACTION_FM_QUIT = "xy.fmradio.quit"
        const val EXTRA_MAINUI_EXTRAS = "extras"
        const val CMD_KILL_APP_SYNC = "KillAppSync"
        const val KILL_APP_TARGET_EXTRADIO = "?com.acloud.stub.extradio?"
        private val NUMERIC_TOKEN_REGEX = Regex("""\d+(?:[.,]\d+)?""")
        private val AM_BAND_TOKEN_REGEX = Regex("""\bAM\d*\b""", RegexOption.IGNORE_CASE)

        /** GalaRadio's int `freq` extras are raw kHz; FM band in kHz. */
        const val FM_KHZ_MIN = 87_500L
        const val FM_KHZ_MAX = 108_000L

        /** After the launcher opens GalaRadio, a mismatching echo within this window is a cold-start snap. */
        const val OEM_OPEN_WINDOW_MS = 5_000L
        internal val REASSERT_DELAYS_MS = longArrayOf(1_200L, 2_800L)
        private const val MAX_REASSERTS = 3
        /** Wait window for GalaRadio `frd`/`rev` to emit a new station before falling back to launcher presets. */
        const val SAVED_STEP_FALLBACK_MS = 450L
        /** Settle window after `KillAppSync`/`xy.fmradio.quit` before rapid Play/Tune dispatches FGS start. */
        const val TERMINATE_SETTLE_MS = 350L
        /** Window after explicit user Play/Tune during which late `ACTION_SET_AUDIO_TO_GPS` echoes are ignored. */
        const val PLAY_GPS_GUARD_MS = 400L

        /** FGS-first dispatch on API >= 26 (`startService` fallback on ISE/SecurityException); null result fails. */
        internal fun dispatchServiceIntentWithFallback(
            startService: () -> Any?,
            startForegroundService: () -> Any?,
            sdkInt: Int = Build.VERSION.SDK_INT,
            onFailure: (String, Exception) -> Unit = { _, _ -> }
        ): Boolean {
            if (sdkInt >= Build.VERSION_CODES.O) {
                return try {
                    resolvedOrFail(startForegroundService(), "startForegroundService", onFailure)
                } catch (e: Exception) {
                    if (e is IllegalStateException || e is SecurityException) {
                        try {
                            resolvedOrFail(startService(), "startService fallback", onFailure)
                        } catch (fallbackErr: Exception) {
                            onFailure("startForegroundService (${e.javaClass.simpleName}) and startService fallback failed", fallbackErr)
                            false
                        }
                    } else {
                        onFailure("startForegroundService failed without fallback", e)
                        false
                    }
                }
            }
            return try {
                resolvedOrFail(startService(), "startService", onFailure)
            } catch (e: Exception) {
                onFailure("startService failed on API < 26", e)
                false
            }
        }

        private fun resolvedOrFail(result: Any?, label: String, onFailure: (String, Exception) -> Unit): Boolean {
            if (result != null) return true
            onFailure("$label returned null (service not found)", IllegalStateException("service not found"))
            return false
        }

        internal fun buildSetFreqCommand(tenths: Int): RadioServiceCommand = RadioServiceCommand(
            action = RadioServiceCommand.ACTION_CONTROL_RADIO,
            method = RadioServiceCommand.METHOD_SET_FREQ,
            paramFreqKhz = tenths.coerceIn(MIN_TENTHS, MAX_TENTHS) * 100
        )

        internal fun buildSavedStationStepCommand(next: Boolean): RadioServiceCommand =
            RadioServiceCommand(action = if (next) RadioServiceCommand.ACTION_FM_NEXT else RadioServiceCommand.ACTION_FM_PREV)

        internal fun buildPlayToggleCommand(playing: Boolean): RadioServiceCommand =
            RadioServiceCommand(action = RadioServiceCommand.ACTION_IS_PLAY, isPlay = if (playing) 1 else 0)

        internal fun buildTerminateBroadcasts(): List<RadioTerminateBroadcast> = listOf(
            RadioTerminateBroadcast(
                action = ACTION_MAINUI_UPDATE,
                targetPackage = RadioServiceCommand.RADIO_PACKAGE,
                extrasKey = EXTRA_MAINUI_EXTRAS,
                extrasValues = listOf(CMD_KILL_APP_SYNC, "", KILL_APP_TARGET_EXTRADIO)
            ),
            RadioTerminateBroadcast(action = ACTION_FM_QUIT, targetPackage = RadioServiceCommand.RADIO_PACKAGE)
        )

        /** Prepends `isplay=1` when tuning from muted/inactive so GalaRadio routes DSP audio to FM. */
        internal fun buildTuneCommands(tenths: Int, wasPlaying: Boolean): List<RadioServiceCommand> =
            if (wasPlaying) listOf(buildSetFreqCommand(tenths)) else listOf(buildPlayToggleCommand(true), buildSetFreqCommand(tenths))

        internal fun parseIsPlayValue(raw: Any?): Boolean? = when (raw) {
            is Boolean -> raw
            is Long -> when (raw) { 1L -> true; 0L -> false; else -> null }
            is Float -> if (raw.isFinite() && raw == truncate(raw)) when (raw) { 1f -> true; 0f -> false; else -> null } else null
            is Double -> if (raw.isFinite() && raw == truncate(raw)) when (raw) { 1.0 -> true; 0.0 -> false; else -> null } else null
            is Number -> when (raw.toInt()) { 1 -> true; 0 -> false; else -> null }
            is String -> if (raw.length > MAX_RADIO_EXTRA_LEN) null else when (raw.trim().lowercase(Locale.ROOT)) {
                "1", "true" -> true; "0", "false" -> false; else -> null
            }
            else -> null
        }

        internal fun parseBroadcastFreqUpdate(fmOrAm: String?, freqStrExtra: String?, freqExtraAny: Any?, valueExtraAny: Any?): Int? {
            val boundedBand = fmOrAm?.take(MAX_RADIO_EXTRA_LEN)
            if (boundedBand != null && boundedBand.trim().startsWith("AM", ignoreCase = true)) return null
            val boundedFreqStr = freqStrExtra?.take(MAX_RADIO_EXTRA_LEN)
            if (!boundedFreqStr.isNullOrBlank()) {
                if (boundedFreqStr.contains("KHZ", ignoreCase = true) ||
                    boundedFreqStr.contains("КГЦ", ignoreCase = true) ||
                    AM_BAND_TOKEN_REGEX.containsMatchIn(boundedFreqStr)
                ) return null
                parseAnyFreqToTenths(boundedFreqStr)?.let { return it }
            }
            return parseAnyFreqToTenths(freqExtraAny) ?: parseAnyFreqToTenths(valueExtraAny)
        }

        internal fun parseAnyFreqToTenths(raw: Any?): Int? = when (raw) {
            null, is Byte -> null
            is String -> parseFreqToTenths(raw, -1)
            is Int -> parseFreqToTenths(null, raw)
            is Long -> if (raw in 0..Int.MAX_VALUE) parseFreqToTenths(null, raw.toInt()) else null
            is Short -> parseFreqToTenths(null, raw.toInt())
            is Float -> if (raw.isFinite()) parseDoubleToTenths(raw.toDouble()) else null
            is Double -> if (raw.isFinite()) parseDoubleToTenths(raw) else null
            else -> null
        }

        private fun parseDoubleToTenths(d: Double): Int? = when {
            d in 87.5..108.0 -> (d * 10.0).roundToInt()
            d in 875.0..1080.0 -> d.roundToInt()
            d in 8750.0..10800.0 -> (d / 10.0).roundToInt()
            d in 87500.0..108000.0 -> (d / 100.0).roundToInt()
            else -> null
        }

        private fun isValidUpdateFreqExtra(raw: Any): Boolean = when (raw) {
            is Double -> raw.isFinite() && (raw in 87.5..108.0 || raw in FM_KHZ_MIN.toDouble()..FM_KHZ_MAX.toDouble())
            is Float -> raw.isFinite() && (raw in 87.5f..108.0f || raw.toDouble() in FM_KHZ_MIN.toDouble()..FM_KHZ_MAX.toDouble())
            is Number -> raw.toLong() in FM_KHZ_MIN..FM_KHZ_MAX
            is String -> if (raw.length > MAX_RADIO_EXTRA_LEN) false else {
                val t = raw.trim()
                if (t.contains('.') || t.contains(',')) {
                    val d = t.replace(',', '.').toDoubleOrNull()
                    d != null && d.isFinite() && d in 87.5..108.0
                } else {
                    t.toLongOrNull() in FM_KHZ_MIN..FM_KHZ_MAX
                }
            }
            else -> false
        }

        internal fun parseFreqToTenths(rawStr: String?, rawInt: Int = -1): Int? {
            if (!rawStr.isNullOrBlank()) {
                val bounded = if (rawStr.length > MAX_RADIO_EXTRA_LEN) rawStr.substring(0, MAX_RADIO_EXTRA_LEN) else rawStr
                // Prefer decimal MHz tokens ("Ch 88 102.3" -> 102.3) before bare integer tokens ("102300")
                var firstIntegerFallback: Int? = null
                for (token in NUMERIC_TOKEN_REGEX.findAll(bounded)) {
                    val rawTok = token.value
                    val d = rawTok.replace(',', '.').toDoubleOrNull() ?: continue
                    if (!d.isFinite()) continue
                    val parsed = parseDoubleToTenths(d) ?: continue
                    if (rawTok.contains('.') || rawTok.contains(',')) return parsed
                    if (firstIntegerFallback == null) firstIntegerFallback = parsed
                }
                if (firstIntegerFallback != null) return firstIntegerFallback
            }
            return if (rawInt > 0) when (rawInt) {
                in 875..1080 -> rawInt
                in 8750..10800 -> ((rawInt + 5) / 10).coerceIn(MIN_TENTHS, MAX_TENTHS)
                in 87500..108000 -> ((rawInt + 50) / 100).coerceIn(MIN_TENTHS, MAX_TENTHS)
                else -> null
            } else null
        }
    }
}
