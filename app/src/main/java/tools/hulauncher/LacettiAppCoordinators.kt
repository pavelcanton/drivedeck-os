package tools.hulauncher

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.service.TelemetryState
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.round
import kotlin.math.roundToInt

internal class ColdBootAutoLaunchCoordinator {
    private val pending = AtomicBoolean(true)
    fun isPending(): Boolean = pending.get()
    fun disarm() { pending.set(false) }
    fun peekTarget(target: AutoLaunchTarget): QuickApp? = if (pending.get()) mapTarget(target) else null

    fun consumeIfReady(target: AutoLaunchTarget, isForeground: Boolean, hasBlockingUi: Boolean): QuickApp? {
        if (!isForeground || hasBlockingUi) { pending.set(false); return null }
        if (!pending.compareAndSet(true, false)) return null
        return mapTarget(target)
    }

    private fun mapTarget(target: AutoLaunchTarget): QuickApp? = when (target) {
        AutoLaunchTarget.YANDEX_MAPS -> QuickApp.YANDEX_MAPS
        AutoLaunchTarget.YANDEX_MUSIC -> QuickApp.YANDEX_MUSIC
        AutoLaunchTarget.ZLINK -> QuickApp.ZLINK
        AutoLaunchTarget.NONE -> null
    }
}

internal class CanLightEpochCoordinator(private val onApply: (Boolean?) -> Unit) {
    private val lock = Any()
    private var liveEpoch = 0L
    fun currentEpoch(): Long = synchronized(lock) { liveEpoch }

    fun applyLiveEvent(event: CanLightEvent): Boolean {
        if (event == CanLightEvent.Ignore) return false
        val target = if (event is CanLightEvent.SetNight) event.isNight else null
        synchronized(lock) { liveEpoch++; onApply(target) }
        return true
    }

    fun applyInitialReadIfCurrent(capturedEpoch: Long, event: CanLightEvent): Boolean {
        if (event == CanLightEvent.Ignore) return false
        val target = if (event is CanLightEvent.SetNight) event.isNight else null
        synchronized(lock) {
            if (liveEpoch != capturedEpoch) return false
            onApply(target)
        }
        return true
    }
}

internal class WeatherRefreshPolicyGate(
    private val coldBootReadyMonoMs: Long,
    private val triggerIntervalMs: Long = 60_000L,
    private val triggerDisplacementM: Double = 5_000.0
) {
    private val lock = Any()
    private var lastMonoMs = 0L
    private var lastLat = Double.NaN
    private var lastLon = Double.NaN

    fun tryAcquireForLocationFix(lat: Double, lon: Double, nowMonoMs: Long): Boolean {
        if (nowMonoMs < coldBootReadyMonoMs || !lat.isFinite() || !lon.isFinite()) return false
        return synchronized(lock) {
            val timeElapsed = lastMonoMs == 0L || (nowMonoMs - lastMonoMs) >= triggerIntervalMs
            val movedFar = lastLat.isFinite() && lastLon.isFinite() &&
                TileCoordMath.haversineMeters(lastLat, lastLon, lat, lon) >= triggerDisplacementM
            if (timeElapsed || movedFar) { lastMonoMs = nowMonoMs; lastLat = lat; lastLon = lon; true } else false
        }
    }

    fun tryAcquireForExplicitRefresh(lat: Double, lon: Double, nowMonoMs: Long): Boolean {
        if (nowMonoMs < coldBootReadyMonoMs) return false
        synchronized(lock) { lastMonoMs = nowMonoMs; lastLat = lat; lastLon = lon }
        return true
    }

    fun lastTrackedSnapshot(): Triple<Long, Double, Double> = synchronized(lock) { Triple(lastMonoMs, lastLat, lastLon) }
}

internal class ProcessAutoBrightnessRunner(
    private val canWriteSettings: () -> Boolean,
    private val writeSystemBrightness: (Int) -> Boolean
) {
    private val lock = Any()
    private var lastAppliedValue = -1
    fun invalidateCache() { synchronized(lock) { lastAppliedValue = -1 } }

    fun start(
        scope: CoroutineScope,
        prefsFlow: StateFlow<LauncherPrefs>,
        telemetryFlow: StateFlow<TelemetryState>,
        clockTickFlow: StateFlow<ClockTick>
    ): Job = scope.launch {
        combine(
            prefsFlow.map { it.themeOverride to it.autoBrightness }.distinctUntilChanged(),
            telemetryFlow.map { t ->
                Triple(
                    t.canHeadlightsOn,
                    if (t.lat.isFinite()) round(t.lat * 10.0) / 10.0 else LauncherPrefs.DEFAULT_LAT_KEMEROVO,
                    if (t.lon.isFinite()) round(t.lon * 10.0) / 10.0 else LauncherPrefs.DEFAULT_LON_KEMEROVO
                )
            }.distinctUntilChanged(),
            clockTickFlow
        ) { (overrideMode, cfg), (canHeadlights, lat, lon), tick ->
            val safe = DriverAssistRules.sanitizeAutoBrightness(cfg)
            if (!safe.enabled) { invalidateCache(); return@combine -1 }
            val instant = Instant.ofEpochMilli(tick.minuteEpoch * 60_000L)
            val utc = instant.atZone(ZoneOffset.UTC)
            val zone = runCatching { ZoneId.of(tick.zoneId) }.getOrElse { ZoneId.systemDefault() }
            val isNight = DayNightController.resolve(
                overrideMode, canHeadlights, lat, lon,
                utc.dayOfYear, utc.hour + utc.minute / 60.0, instant.atZone(zone).hour
            ).isNight
            ((DriverAssistRules.targetBrightnessPercent(safe, isNight) / 100f) * 255f).roundToInt().coerceIn(25, 255)
        }.collect { sysVal ->
            if (sysVal < 0 || synchronized(lock) { lastAppliedValue == sysVal } || !canWriteSettings()) return@collect
            if (writeSystemBrightness(sysVal)) synchronized(lock) { lastAppliedValue = sysVal }
        }
    }
}

/**
 * Atomic, non-sticky OBD Bluetooth permission prompt token coordinator (BUG-030).
 * Thread-safe increments lose zero requests under contention and each token is consumed at most once
 * so Activity recreation or `MainActivity.onCreate` never replays stale system dialogs.
 */
internal class ObdPermissionPromptCoordinator {
    private val lastConsumed = AtomicInteger(0)
    private val _token = MutableStateFlow(0)
    val tokenFlow: StateFlow<Int> = _token.asStateFlow()

    fun requestPrompt(): Int = _token.updateAndGet { it + 1 }

    fun tryConsume(token: Int): Boolean {
        if (token <= 0) return false
        while (true) {
            val prev = lastConsumed.get()
            if (token <= prev) return false
            if (lastConsumed.compareAndSet(prev, token)) return true
        }
    }

    fun markHandledUpToCurrent() {
        while (true) {
            val cur = _token.value
            val prev = lastConsumed.get()
            if (cur <= prev || lastConsumed.compareAndSet(prev, cur)) return
        }
    }
}
