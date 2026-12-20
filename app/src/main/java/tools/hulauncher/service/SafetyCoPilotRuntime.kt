package tools.hulauncher.service

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.DriveLockGuard
import tools.hulauncher.domain.EmergencyAudioGuard
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.EngineWarmupTracker
import tools.hulauncher.domain.FatigueReminderState
import tools.hulauncher.domain.FatigueRestTracker
import tools.hulauncher.domain.OverspeedAudioGuard
import tools.hulauncher.domain.WarmupEvent
import tools.hulauncher.domain.WidgetMetricsEngine

/**
 * Immutable UI-facing snapshot produced by [SafetyCoPilotRuntime] for banners and non-blocking
 * Drive-Lock affordances across all cockpit skins.
 */
@Immutable
data class SafetyUiState(
    val criticalAlert: EngineEmergencyAlert? = null,
    val dismissedAlertKey: String? = null,
    val warmupToastVisible: Boolean = false,
    val fatigueReminderActive: Boolean = false,
    val fatigueDrivingMinutes: Int = 0,
    val driveLockActive: Boolean = false,
    val criticalAlertMessage: String? = null,
    val warmupTempC: Int? = null
)

/**
 * Process-scoped Acoustic Safety Co-Pilot and non-blocking Drive-Lock runtime owned by
 * [tools.hulauncher.LacettiApp]. Survives background navigation (Yandex Maps / ZLink) and low-RAM
 * Activity recreation so fatigue tracking and emergency/overspeed chimes never reset or stop.
 */
class SafetyCoPilotRuntime(
    private val onPlayChime: (ChimePattern) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    constructor(
        chimePlayer: SoftChimePlayer,
        clock: () -> Long = { System.nanoTime() / 1_000_000L }
    ) : this(onPlayChime = chimePlayer::playPattern, clock = clock)

    private val lock = Any()
    private val warmupTracker = EngineWarmupTracker()
    private val emergencyAudioGuard = EmergencyAudioGuard()
    private val overspeedAudioGuard = OverspeedAudioGuard()
    private val fatigueTracker = FatigueRestTracker()
    private val driveLockGuard = DriveLockGuard()

    private var lastActiveAlert: EngineEmergencyAlert? = null
    private var dismissedAlert: EngineEmergencyAlert? = null
    private var warmupTempC: Int? = null
    private var warmupStartedAtMonoMs: Long = 0L
    private var warmupExpiresAtMonoMs: Long = 0L
    private var fatigueChimed: Boolean = false

    private val _state = MutableStateFlow(SafetyUiState())
    val state: StateFlow<SafetyUiState> = _state.asStateFlow()

    fun onSample(
        telemetry: TelemetryState,
        obd: ObdLiveState,
        prefs: LauncherPrefs,
        nowMs: Long = clock()
    ) {
        val chimes = synchronized(lock) { evaluateLocked(telemetry, obd, prefs, nowMs) }
        dispatchChimes(chimes)
    }

    internal fun onLiveSample(
        telemetryFlow: StateFlow<TelemetryState>,
        obdFlow: StateFlow<ObdLiveState>,
        prefsFlow: StateFlow<LauncherPrefs>
    ) {
        val chimes = synchronized(lock) {
            val now = clock()
            evaluateLocked(telemetryFlow.value, obdFlow.value, prefsFlow.value, now)
        }
        dispatchChimes(chimes)
    }

    private fun evaluateLocked(
        telemetry: TelemetryState,
        obd: ObdLiveState,
        prefs: LauncherPrefs,
        nowMs: Long
    ): List<ChimePattern> {
        val (effectiveSpeedInt, isFromObd) = WidgetMetricsEngine.resolveDisplaySpeed(
            gpsSpeedKmh = telemetry.speedKmh,
            obdSpeedKmh = obd.speedKmh,
            obdHasLive = obd.hasLiveReadings,
            source = prefs.widgetPrefs.speedSource
        )
        val effectiveSpeedFloat = resolvePreciseSpeedFloat(telemetry.speedKmh, obd.speedKmh, isFromObd)
        val hasSpeedFix = telemetry.hasFix || isFromObd
        val chimes = ArrayList<ChimePattern>(4)

        val (visibleAlert, alertMessage) = evaluateEmergencyLocked(
            obd = obd,
            chimeEnabled = prefs.safetyAlerts.emergencyChimeEnabled,
            chimes = chimes
        )
        evaluateWarmupLocked(obd, prefs.warmupChimeEnabled, nowMs, chimes)
        evaluateOverspeedLocked(effectiveSpeedInt, hasSpeedFix, prefs, nowMs, chimes)
        val fatigue = evaluateFatigueLocked(effectiveSpeedInt, hasSpeedFix, prefs, nowMs, chimes)
        val driveLock = driveLockGuard.onSpeedSample(
            speedKmh = effectiveSpeedFloat,
            hasFix = hasSpeedFix,
            enabled = prefs.safetyAlerts.hideEditControlsWhileDriving
        )
        _state.value = SafetyUiState(
            criticalAlert = visibleAlert,
            dismissedAlertKey = dismissedAlert?.name,
            warmupToastVisible = warmupTempC != null,
            fatigueReminderActive = fatigue.shouldRemind,
            fatigueDrivingMinutes = fatigue.continuousMinutes,
            driveLockActive = driveLock,
            criticalAlertMessage = alertMessage,
            warmupTempC = warmupTempC
        )
        return chimes
    }

    private fun dispatchChimes(chimes: List<ChimePattern>) {
        if (ChimePattern.EMERGENCY in chimes) {
            onPlayChime(ChimePattern.EMERGENCY)
        } else {
            for (pattern in chimes) {
                onPlayChime(pattern)
            }
        }
    }

    fun dismissCriticalAlert() {
        synchronized(lock) {
            val active = lastActiveAlert ?: return
            dismissedAlert = active
            _state.value = _state.value.copy(
                criticalAlert = null,
                dismissedAlertKey = active.name,
                criticalAlertMessage = null
            )
        }
    }

    fun dismissWarmupToast() {
        synchronized(lock) {
            if (warmupTempC == null) return
            clearWarmupLocked()
            _state.value = _state.value.copy(warmupToastVisible = false, warmupTempC = null)
        }
    }

    fun snoozeFatigueReminder(nowMs: Long = clock()) {
        synchronized(lock) {
            fatigueTracker.snooze(nowMs)
            fatigueChimed = false
            _state.value = _state.value.copy(fatigueReminderActive = false)
        }
    }

    fun dismissFatigueReminder() {
        synchronized(lock) {
            fatigueTracker.reset()
            fatigueChimed = false
            _state.value = _state.value.copy(
                fatigueReminderActive = false,
                fatigueDrivingMinutes = 0
            )
        }
    }

    internal fun startCollecting(
        scope: CoroutineScope,
        telemetryFlow: StateFlow<TelemetryState>,
        obdFlow: StateFlow<ObdLiveState>,
        prefsFlow: StateFlow<LauncherPrefs>,
        tickIntervalMs: Long = FATIGUE_TICK_INTERVAL_MS,
        warmupCheckDelayMs: Long = WARMUP_TOAST_DURATION_MS + WARMUP_CLOCK_SLACK_MS
    ): Job = scope.launch {
        launch { collectSafetyInputs(telemetryFlow, obdFlow, prefsFlow) }
        launch { collectWarmupExpiry(telemetryFlow, obdFlow, prefsFlow, warmupCheckDelayMs) }
        launch { collectFatigueTicks(telemetryFlow, obdFlow, prefsFlow, tickIntervalMs) }
    }

    private fun Flow<TelemetryState>.dedupSafetyTelemetry(): Flow<TelemetryState> =
        distinctUntilChanged(::sameSafetyTelemetry)

    private fun Flow<ObdLiveState>.dedupSafetyObd(): Flow<ObdLiveState> =
        distinctUntilChanged(::sameSafetyObd)

    private fun Flow<LauncherPrefs>.dedupSafetyPrefs(): Flow<LauncherPrefs> =
        distinctUntilChanged(::sameSafetyPrefs)

    private suspend fun collectSafetyInputs(
        telemetryFlow: StateFlow<TelemetryState>,
        obdFlow: StateFlow<ObdLiveState>,
        prefsFlow: StateFlow<LauncherPrefs>
    ) {
        combine(
            telemetryFlow.dedupSafetyTelemetry(),
            obdFlow.dedupSafetyObd(),
            prefsFlow.dedupSafetyPrefs()
        ) { _, _, _ -> Unit }
            .collect { onLiveSample(telemetryFlow, obdFlow, prefsFlow) }
    }

    private suspend fun collectWarmupExpiry(
        telemetryFlow: StateFlow<TelemetryState>,
        obdFlow: StateFlow<ObdLiveState>,
        prefsFlow: StateFlow<LauncherPrefs>,
        warmupCheckDelayMs: Long
    ) {
        val slackMs = (warmupCheckDelayMs - WARMUP_TOAST_DURATION_MS).coerceAtLeast(1L)
        val capMs = warmupCheckDelayMs.coerceAtLeast(1L)
        state.map { it.warmupToastVisible }.distinctUntilChanged().collectLatest { visible ->
            if (!visible) return@collectLatest
            while (coroutineContext.isActive) {
                val waitMs = synchronized(lock) { computeWarmupWaitMsLocked(clock(), slackMs, capMs) }
                if (waitMs < 0L) break
                delay(waitMs)
                onLiveSample(telemetryFlow, obdFlow, prefsFlow)
            }
        }
    }

    private fun computeWarmupWaitMsLocked(now: Long, slackMs: Long, capMs: Long): Long {
        if (warmupTempC == null) return -1L
        if (now < warmupStartedAtMonoMs) {
            warmupStartedAtMonoMs = now
            warmupExpiresAtMonoMs = saturatingAdd(now, WARMUP_TOAST_DURATION_MS)
        }
        val remaining = if (now >= warmupExpiresAtMonoMs) 0L else warmupExpiresAtMonoMs - now
        return if (remaining <= 0L) slackMs else saturatingAdd(remaining, slackMs).coerceAtMost(capMs)
    }

    private suspend fun collectFatigueTicks(
        telemetryFlow: StateFlow<TelemetryState>,
        obdFlow: StateFlow<ObdLiveState>,
        prefsFlow: StateFlow<LauncherPrefs>,
        tickIntervalMs: Long
    ) {
        val safeIntervalMs = tickIntervalMs.coerceAtLeast(1L)
        prefsFlow.map { it.safetyAlerts.fatigueIntervalMinutes > 0 }
            .distinctUntilChanged()
            .collectLatest { enabled ->
                if (!enabled) return@collectLatest
                while (coroutineContext.isActive) {
                    delay(safeIntervalMs)
                    onLiveSample(telemetryFlow, obdFlow, prefsFlow)
                }
            }
    }

    private fun evaluateEmergencyLocked(
        obd: ObdLiveState,
        chimeEnabled: Boolean,
        chimes: MutableList<ChimePattern>
    ): Pair<EngineEmergencyAlert?, String?> {
        val activeAlert = EngineThermalMonitor.evaluateEmergencyAlert(
            hasLiveReadings = obd.hasLiveReadings,
            coolantTempC = obd.coolantTempC,
            batteryVolts = obd.batteryVolts,
            engineRunning = obd.isEngineRunning
        )
        lastActiveAlert = activeAlert
        val prevDismissed = dismissedAlert
        if (prevDismissed != null && activeAlert != prevDismissed) {
            dismissedAlert = null
            if (activeAlert != null && activeAlert.priority < prevDismissed.priority) {
                emergencyAudioGuard.reset()
            }
        }
        if (!chimeEnabled) {
            emergencyAudioGuard.reset()
        } else {
            val toChime = emergencyAudioGuard.onAlertState(activeAlert, dismissedAlert)
            if (toChime != null) {
                chimes.add(ChimePattern.EMERGENCY)
            }
        }
        val visibleAlert = if (EngineThermalMonitor.shouldShowAlert(activeAlert, dismissedAlert)) {
            activeAlert
        } else {
            null
        }
        val message = visibleAlert?.let {
            EngineThermalMonitor.formatAlertMessage(it, obd.coolantTempC, obd.batteryVolts)
        }
        return visibleAlert to message
    }

    private fun evaluateWarmupLocked(
        obd: ObdLiveState,
        warmupChimeEnabled: Boolean,
        nowMs: Long,
        chimes: MutableList<ChimePattern>
    ) {
        if (!obd.enabled || obd.status != ObdConnectionStatus.CONNECTED) {
            warmupTracker.reset()
        }
        val event = warmupTracker.onReading(obd.hasLiveReadings, obd.coolantTempC)
        if (event is WarmupEvent.WarmedUp) {
            warmupTempC = event.tempC
            warmupStartedAtMonoMs = nowMs
            warmupExpiresAtMonoMs = saturatingAdd(nowMs, WARMUP_TOAST_DURATION_MS)
            if (warmupChimeEnabled) {
                chimes.add(ChimePattern.WARMUP)
            }
            return
        }
        if (warmupTempC != null) {
            if (nowMs < warmupStartedAtMonoMs) {
                warmupStartedAtMonoMs = nowMs
                warmupExpiresAtMonoMs = saturatingAdd(nowMs, WARMUP_TOAST_DURATION_MS)
            } else if (nowMs >= warmupExpiresAtMonoMs) {
                clearWarmupLocked()
            }
        }
    }

    private fun evaluateOverspeedLocked(
        effectiveSpeedInt: Int,
        hasSpeedFix: Boolean,
        prefs: LauncherPrefs,
        nowMs: Long,
        chimes: MutableList<ChimePattern>
    ) {
        val gatedSpeed = if (hasSpeedFix) effectiveSpeedInt else 0
        if (!prefs.safetyAlerts.overspeedChimeEnabled) {
            overspeedAudioGuard.reset()
        } else if (overspeedAudioGuard.onSpeedSample(gatedSpeed, prefs.speedLimitPreset, nowMs)) {
            chimes.add(ChimePattern.OVERSPEED)
        }
    }

    private fun evaluateFatigueLocked(
        effectiveSpeedInt: Int,
        hasSpeedFix: Boolean,
        prefs: LauncherPrefs,
        nowMs: Long,
        chimes: MutableList<ChimePattern>
    ): FatigueReminderState {
        val fatigue = fatigueTracker.onDrivingSample(
            speedKmh = effectiveSpeedInt,
            hasFix = hasSpeedFix,
            nowMonoMs = nowMs,
            thresholdMinutes = prefs.safetyAlerts.fatigueIntervalMinutes
        )
        if (fatigue.shouldRemind && !fatigueChimed) {
            fatigueChimed = true
            chimes.add(ChimePattern.FATIGUE)
        } else if (!fatigue.shouldRemind) {
            fatigueChimed = false
        }
        return fatigue
    }

    private fun clearWarmupLocked() {
        warmupTempC = null
        warmupStartedAtMonoMs = 0L
        warmupExpiresAtMonoMs = 0L
    }

    private fun resolvePreciseSpeedFloat(
        gpsSpeedKmh: Double,
        obdSpeedKmh: Int?,
        isFromObd: Boolean
    ): Float {
        if (isFromObd && obdSpeedKmh != null) {
            return obdSpeedKmh.toFloat()
        }
        if (gpsSpeedKmh.isFinite() && gpsSpeedKmh >= 0.0) {
            return gpsSpeedKmh.coerceAtMost(MAX_PRECISE_SPEED_KMH).toFloat()
        }
        return 0f
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        if (b <= 0L) return a
        return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    companion object {
        const val WARMUP_TOAST_DURATION_MS = 8_000L
        const val FATIGUE_TICK_INTERVAL_MS = 30_000L
        private const val WARMUP_CLOCK_SLACK_MS = 50L
        private const val MAX_PRECISE_SPEED_KMH = 300.0

        internal fun sameSafetyTelemetry(a: TelemetryState, b: TelemetryState): Boolean =
            a.hasFix == b.hasFix && a.speedKmh.toBits() == b.speedKmh.toBits()

        internal fun sameSafetyObd(a: ObdLiveState, b: ObdLiveState): Boolean =
            a.enabled == b.enabled &&
                a.status == b.status &&
                a.hasLiveReadings == b.hasLiveReadings &&
                a.speedKmh == b.speedKmh &&
                a.coolantTempC == b.coolantTempC &&
                a.batteryVolts == b.batteryVolts &&
                a.isEngineRunning == b.isEngineRunning

        internal fun sameSafetyPrefs(a: LauncherPrefs, b: LauncherPrefs): Boolean =
            a.widgetPrefs.speedSource == b.widgetPrefs.speedSource &&
                a.warmupChimeEnabled == b.warmupChimeEnabled &&
                a.speedLimitPreset == b.speedLimitPreset &&
                a.safetyAlerts == b.safetyAlerts
    }
}
