package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import kotlin.math.abs

/**
 * Speedometer threshold presets calibrated for Russian road limits (+20 km/h tolerance).
 * Tapping the speedometer cycles through presets without obstructing driving.
 */
enum class SpeedLimitPreset(
    val limitKmh: Int,
    val badgeRu: String,
    val labelRu: String
) {
    CITY_78(78, "≤78", "Город 78"),
    HIGHWAY_108(108, "≤108", "Трасса 108"),
    EXPRESS_128(128, "≤128", "Магистраль 128"),
    OFF(0, "Выкл", "Без порога");

    fun next(): SpeedLimitPreset = when (this) {
        CITY_78 -> HIGHWAY_108
        HIGHWAY_108 -> EXPRESS_128
        EXPRESS_128 -> OFF
        OFF -> CITY_78
    }
}

enum class SpeedAlertState {
    NORMAL,
    APPROACHING,
    EXCEEDING
}

enum class BlackIceRisk(val badgeRu: String) {
    NONE(""),
    CAUTION("❄ Гололёд"),
    HIGH("❄ Гололёд!")
}

/**
 * Optional cold-boot auto-launch target triggered once after head-unit startup.
 */
enum class AutoLaunchTarget(val labelRu: String) {
    NONE("Лаунчер"),
    YANDEX_MAPS("Я.Карты"),
    YANDEX_MUSIC("Я.Музыка"),
    ZLINK("ZLink")
}

/**
 * Automatic Day/Night display brightness settings.
 */
@Immutable
data class AutoBrightnessConfig(
    val enabled: Boolean = false,
    val dayPercent: Int = DEFAULT_DAY_PERCENT,
    val nightPercent: Int = DEFAULT_NIGHT_PERCENT
) {
    companion object {
        const val MIN_PERCENT = 10
        const val MAX_PERCENT = 100
        const val DEFAULT_DAY_PERCENT = 85
        const val DEFAULT_NIGHT_PERCENT = 25

        val DAY_PRESETS: List<Int> = listOf(60, 80, 90, 100)
        val NIGHT_PRESETS: List<Int> = listOf(15, 25, 35, 50)
    }
}

/**
 * Acoustic Safety Co-Pilot configuration (emergency chimes, opt-in overspeed ping, highway fatigue rest).
 */
@Immutable
data class SafetyAlertsConfig(
    val emergencyChimeEnabled: Boolean = true,
    val overspeedChimeEnabled: Boolean = false,
    val fatigueIntervalMinutes: Int = DEFAULT_FATIGUE_MINUTES,
    val hideEditControlsWhileDriving: Boolean = true
) {
    companion object {
        const val DEFAULT_FATIGUE_MINUTES = 120
        val ALLOWED_FATIGUE_MINUTES: List<Int> = listOf(0, 120, 180)
        private const val MAX_ENCODED_LEN = 32

        fun encode(config: SafetyAlertsConfig): String {
            val safe = DriverAssistRules.sanitizeSafetyAlerts(config)
            val em = if (safe.emergencyChimeEnabled) 1 else 0
            val sp = if (safe.overspeedChimeEnabled) 1 else 0
            val dl = if (safe.hideEditControlsWhileDriving) 1 else 0
            return "$em,$sp,${safe.fatigueIntervalMinutes},$dl"
        }

        fun decode(raw: String?): SafetyAlertsConfig {
            if (raw.isNullOrBlank() || raw.length > MAX_ENCODED_LEN) return SafetyAlertsConfig()
            val parts = raw.split(',')
            if (parts.size != 3 && parts.size != 4) return SafetyAlertsConfig()
            val em = parseFlag(parts[0]) ?: return SafetyAlertsConfig()
            val sp = parseFlag(parts[1]) ?: return SafetyAlertsConfig()
            val fatigue = parts[2].trim().toIntOrNull() ?: return SafetyAlertsConfig()
            val dl = if (parts.size == 4) parseFlag(parts[3]) ?: return SafetyAlertsConfig() else true
            return DriverAssistRules.sanitizeSafetyAlerts(
                SafetyAlertsConfig(
                    emergencyChimeEnabled = em,
                    overspeedChimeEnabled = sp,
                    fatigueIntervalMinutes = fatigue,
                    hideEditControlsWhileDriving = dl
                )
            )
        }

        private fun parseFlag(raw: String): Boolean? = when (raw.trim()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> null
        }
    }
}

@Immutable
data class FatigueReminderState(
    val continuousDrivingMs: Long = 0L,
    val shouldRemind: Boolean = false,
    val continuousMinutes: Int = 0
)

/**
 * Pure driver-assistance rules (speed threshold state, Siberian black-ice weather risk,
 * and Day/Night automatic display brightness clamping).
 */
object DriverAssistRules {
    private const val APPROACHING_MARGIN_KMH = 5

    fun evaluateSpeedAlert(speedKmh: Int, preset: SpeedLimitPreset): SpeedAlertState {
        val limit = preset.limitKmh
        if (limit <= 0 || speedKmh <= 0) return SpeedAlertState.NORMAL
        return when {
            speedKmh >= limit -> SpeedAlertState.EXCEEDING
            speedKmh >= limit - APPROACHING_MARGIN_KMH -> SpeedAlertState.APPROACHING
            else -> SpeedAlertState.NORMAL
        }
    }

    /**
     * Evaluates Siberian black-ice risk from Open-Meteo temperature and WMO weather code:
     * - Precipitation/fog (`45, 48, 51..86, 95..99`) within `-5..+3 °C` -> [BlackIceRisk.HIGH]
     * - Dry conditions within `-4..+3 °C` -> [BlackIceRisk.CAUTION]
     * - Outside that window -> [BlackIceRisk.NONE]
     */
    fun evaluateBlackIceRisk(tempC: Int, wmoCode: Int): BlackIceRisk {
        val wetOrFog = wmoCode == 45 || wmoCode == 48 || wmoCode in 51..86 || wmoCode in 95..99
        val freezingPrecip = wmoCode == 56 || wmoCode == 57 || wmoCode == 66 || wmoCode == 67
        return when {
            wetOrFog && tempC in -5..3 -> BlackIceRisk.HIGH
            freezingPrecip && tempC in -12..2 -> BlackIceRisk.HIGH
            tempC in -4..3 -> BlackIceRisk.CAUTION
            else -> BlackIceRisk.NONE
        }
    }

    fun sanitizeAutoBrightness(raw: AutoBrightnessConfig): AutoBrightnessConfig =
        AutoBrightnessConfig(
            enabled = raw.enabled,
            dayPercent = raw.dayPercent.coerceIn(AutoBrightnessConfig.MIN_PERCENT, AutoBrightnessConfig.MAX_PERCENT),
            nightPercent = raw.nightPercent.coerceIn(AutoBrightnessConfig.MIN_PERCENT, AutoBrightnessConfig.MAX_PERCENT)
        )

    fun targetBrightnessPercent(config: AutoBrightnessConfig, isNight: Boolean): Int {
        val safe = sanitizeAutoBrightness(config)
        return if (isNight) safe.nightPercent else safe.dayPercent
    }

    /**
     * Pure gesture classifier for opening the App Drawer with a right-to-left (towards driver) swipe.
     * - Within `edgeZonePx` of the right display edge, a clear horizontal left swipe always opens the
     *   drawer even when a 3D map sits on the right side (e.g. Teyes Cockpit).
     * - Across the rest of the dashboard, it fires ONLY when no child (3D map pan / horizontal scroll)
     *   consumed the drag, preventing gesture conflicts.
     */
    fun shouldTriggerRightToLeftDrawerOpen(
        startX: Float,
        containerWidthPx: Float,
        totalDx: Float,
        totalDy: Float,
        edgeZonePx: Float,
        edgeThresholdPx: Float,
        bodyThresholdPx: Float,
        childConsumed: Boolean
    ): Boolean {
        if (!startX.isFinite() || !containerWidthPx.isFinite() || !totalDx.isFinite() ||
            !totalDy.isFinite() || !edgeZonePx.isFinite() || !edgeThresholdPx.isFinite() ||
            !bodyThresholdPx.isFinite()
        ) return false
        if (containerWidthPx <= 0f || totalDx >= 0f ||
            edgeZonePx < 0f || edgeZonePx > containerWidthPx ||
            edgeThresholdPx <= 0f || bodyThresholdPx <= 0f
        ) return false
        val absDx = abs(totalDx)
        val absDxD = absDx.toDouble()
        val absDyD = abs(totalDy).toDouble()
        val isRightEdge = edgeZonePx > 0f && startX >= (containerWidthPx - edgeZonePx)
        if (isRightEdge) {
            return absDx >= edgeThresholdPx && absDxD > absDyD * 1.35
        }
        if (childConsumed) return false
        return absDx >= bodyThresholdPx && absDxD > absDyD * 1.55
    }

    fun sanitizeSafetyAlerts(raw: SafetyAlertsConfig): SafetyAlertsConfig {
        val safeMinutes = if (raw.fatigueIntervalMinutes in SafetyAlertsConfig.ALLOWED_FATIGUE_MINUTES) {
            raw.fatigueIntervalMinutes
        } else {
            SafetyAlertsConfig.DEFAULT_FATIGUE_MINUTES
        }
        return SafetyAlertsConfig(
            emergencyChimeEnabled = raw.emergencyChimeEnabled,
            overspeedChimeEnabled = raw.overspeedChimeEnabled,
            fatigueIntervalMinutes = safeMinutes,
            hideEditControlsWhileDriving = raw.hideEditControlsWhileDriving
        )
    }

    /**
     * Pure gesture classifier for closing the App Drawer with a left-to-right swipe from page 0.
     */
    fun shouldTriggerLeftToRightDrawerClose(
        totalDx: Float,
        totalDy: Float,
        thresholdPx: Float,
        childConsumed: Boolean
    ): Boolean {
        if (childConsumed || !totalDx.isFinite() || !totalDy.isFinite() || !thresholdPx.isFinite()) {
            return false
        }
        if (totalDx <= 0f || thresholdPx <= 0f) return false
        return totalDx >= thresholdPx && totalDx.toDouble() > abs(totalDy).toDouble() * 1.50
    }
}

/**
 * Hysteresis + cooldown guard for opt-in overspeed audio pings.
 * Fires once when speed >= preset limit; re-arms only after dropping <= limit - 5 km/h
 * and waiting >= 30s monotonic cooldown. Resets immediately on preset change or OFF.
 */
class OverspeedAudioGuard(
    hysteresisKmh: Int = DEFAULT_HYSTERESIS_KMH,
    cooldownMs: Long = DEFAULT_COOLDOWN_MS
) {
    private val safeHysteresisKmh: Int = hysteresisKmh.coerceAtLeast(1)
    private val safeCooldownMs: Long = cooldownMs.coerceAtLeast(0L)
    private var lastPreset: SpeedLimitPreset = SpeedLimitPreset.OFF
    private var droppedBelowHysteresis: Boolean = true
    private var hasFired: Boolean = false
    private var lastFireMonoMs: Long = 0L

    fun onSpeedSample(speedKmh: Int, preset: SpeedLimitPreset, nowMonoMs: Long): Boolean {
        val limit = preset.limitKmh
        if (preset == SpeedLimitPreset.OFF || limit <= 0) {
            reset()
            return false
        }
        if (preset != lastPreset) {
            lastPreset = preset
            droppedBelowHysteresis = true
            hasFired = false
            lastFireMonoMs = nowMonoMs
        }
        if (speedKmh < 0) return false
        if (hasFired && nowMonoMs < lastFireMonoMs) {
            lastFireMonoMs = nowMonoMs
        }
        val rearmLimit = (limit - safeHysteresisKmh).coerceAtLeast(0)
        if (speedKmh <= rearmLimit) {
            droppedBelowHysteresis = true
            return false
        }
        if (speedKmh < limit) return false
        if (!droppedBelowHysteresis) return false
        if (hasFired) {
            val rawElapsed = nowMonoMs - lastFireMonoMs
            val elapsed = if (rawElapsed < 0L) Long.MAX_VALUE else rawElapsed
            if (elapsed < safeCooldownMs) return false
        }
        droppedBelowHysteresis = false
        hasFired = true
        lastFireMonoMs = nowMonoMs
        return true
    }

    fun reset() {
        lastPreset = SpeedLimitPreset.OFF
        droppedBelowHysteresis = true
        hasFired = false
        lastFireMonoMs = 0L
    }

    companion object {
        const val DEFAULT_HYSTERESIS_KMH = 5
        const val DEFAULT_COOLDOWN_MS = 30_000L
    }
}

/**
 * Offline Siberian highway fatigue tracker using monotonic timestamps.
 * Accumulates continuous drive time when `hasFix && speedKmh >= 3`, bridges traffic stops < 15 min,
 * resets completely after >= 15 min stopped, supports 30 min snooze, and survives backward clock jumps.
 */
class FatigueRestTracker(
    stopResetMs: Long = DEFAULT_STOP_RESET_MS,
    snoozeDurationMs: Long = DEFAULT_SNOOZE_MS,
    movingSpeedThresholdKmh: Int = DEFAULT_MOVING_SPEED_KMH,
    maxMovingGapMs: Long = DEFAULT_MAX_MOVING_GAP_MS
) {
    private val safeStopResetMs: Long = stopResetMs.coerceAtLeast(1_000L)
    private val safeSnoozeMs: Long = snoozeDurationMs.coerceAtLeast(1_000L)
    private val safeMovingThreshold: Int = movingSpeedThresholdKmh.coerceAtLeast(1)
    private val safeMaxMovingGapMs: Long = maxMovingGapMs.coerceIn(1_000L, safeStopResetMs)

    private var hasLastSample: Boolean = false
    private var lastSampleMonoMs: Long = 0L
    private var wasMoving: Boolean = false
    private var hasStoppedSince: Boolean = false
    private var stoppedSinceMonoMs: Long = 0L
    private var continuousDrivingMs: Long = 0L
    private var hasSnooze: Boolean = false
    private var snoozedUntilMonoMs: Long = 0L

    fun onDrivingSample(
        speedKmh: Int,
        hasFix: Boolean,
        nowMonoMs: Long,
        thresholdMinutes: Int
    ): FatigueReminderState {
        val safeThresholdMin = if (thresholdMinutes in SafetyAlertsConfig.ALLOWED_FATIGUE_MINUTES) {
            thresholdMinutes
        } else if (thresholdMinutes <= 0) {
            0
        } else {
            thresholdMinutes.coerceAtMost(MAX_THRESHOLD_MINUTES)
        }
        if (safeThresholdMin <= 0) {
            reset()
            return FatigueReminderState()
        }
        if (hasLastSample && nowMonoMs < lastSampleMonoMs) {
            lastSampleMonoMs = nowMonoMs
            if (hasStoppedSince && nowMonoMs < stoppedSinceMonoMs) {
                stoppedSinceMonoMs = nowMonoMs
            }
        }
        if (hasSnooze) {
            val maxSnoozeUntil = saturatingAdd(nowMonoMs, safeSnoozeMs)
            if (snoozedUntilMonoMs > maxSnoozeUntil) {
                snoozedUntilMonoMs = maxSnoozeUntil
            }
        }
        val isMoving = hasFix && speedKmh >= safeMovingThreshold
        if (isMoving) {
            if (wasMoving && hasLastSample) {
                val delta = safePositiveDelta(nowMonoMs, lastSampleMonoMs)
                when {
                    delta >= safeStopResetMs -> {
                        continuousDrivingMs = 0L
                        hasSnooze = false
                        snoozedUntilMonoMs = 0L
                    }
                    delta <= safeMaxMovingGapMs -> {
                        continuousDrivingMs = saturatingAdd(continuousDrivingMs, delta)
                    }
                }
            } else if (hasStoppedSince) {
                val stoppedElapsed = safePositiveDelta(nowMonoMs, stoppedSinceMonoMs)
                if (stoppedElapsed >= safeStopResetMs) {
                    continuousDrivingMs = 0L
                    hasSnooze = false
                    snoozedUntilMonoMs = 0L
                }
            }
            wasMoving = true
            hasStoppedSince = false
        } else {
            if (wasMoving) {
                val gap = if (hasLastSample) safePositiveDelta(nowMonoMs, lastSampleMonoMs) else 0L
                wasMoving = false
                if (gap >= safeStopResetMs) {
                    continuousDrivingMs = 0L
                    hasSnooze = false
                    snoozedUntilMonoMs = 0L
                    hasStoppedSince = false
                } else {
                    hasStoppedSince = true
                    stoppedSinceMonoMs = if (hasLastSample && gap > safeMaxMovingGapMs) lastSampleMonoMs else nowMonoMs
                }
            } else if (hasStoppedSince) {
                val stoppedElapsed = safePositiveDelta(nowMonoMs, stoppedSinceMonoMs)
                if (stoppedElapsed >= safeStopResetMs) {
                    continuousDrivingMs = 0L
                    hasSnooze = false
                    snoozedUntilMonoMs = 0L
                    hasStoppedSince = false
                }
            }
        }
        hasLastSample = true
        lastSampleMonoMs = nowMonoMs

        if (hasSnooze && nowMonoMs >= snoozedUntilMonoMs) {
            hasSnooze = false
        }
        val thresholdMs = safeThresholdMin.toLong() * 60_000L
        val shouldRemind = continuousDrivingMs >= thresholdMs && !hasSnooze
        val minutes = (continuousDrivingMs / 60_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return FatigueReminderState(
            continuousDrivingMs = continuousDrivingMs,
            shouldRemind = shouldRemind,
            continuousMinutes = minutes
        )
    }

    fun snooze(nowMonoMs: Long) {
        hasSnooze = true
        snoozedUntilMonoMs = saturatingAdd(nowMonoMs, safeSnoozeMs)
    }

    fun reset() {
        hasLastSample = false
        lastSampleMonoMs = 0L
        wasMoving = false
        hasStoppedSince = false
        stoppedSinceMonoMs = 0L
        continuousDrivingMs = 0L
        hasSnooze = false
        snoozedUntilMonoMs = 0L
    }

    private fun safePositiveDelta(nowMs: Long, prevMs: Long): Long {
        if (nowMs <= prevMs) return 0L
        val diff = nowMs - prevMs
        return if (diff < 0L) Long.MAX_VALUE else diff
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        if (b <= 0L) return a
        return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    companion object {
        const val DEFAULT_STOP_RESET_MS = 15L * 60_000L
        const val DEFAULT_SNOOZE_MS = 30L * 60_000L
        const val DEFAULT_MOVING_SPEED_KMH = 3
        const val DEFAULT_MAX_MOVING_GAP_MS = 2L * 60_000L
        private const val MAX_THRESHOLD_MINUTES = 24 * 60
    }
}

/**
 * Rising-edge and strict priority-escalation guard for OBD engine emergency audio chimes.
 */
class EmergencyAudioGuard {
    private var lastChimedAlert: EngineEmergencyAlert? = null

    fun onAlertState(
        activeAlert: EngineEmergencyAlert?,
        dismissedAlert: EngineEmergencyAlert?
    ): EngineEmergencyAlert? {
        if (activeAlert == null) {
            lastChimedAlert = null
            return null
        }
        if (!EngineThermalMonitor.shouldShowAlert(activeAlert, dismissedAlert)) {
            lastChimedAlert = activeAlert
            return null
        }
        val prev = lastChimedAlert
        if (prev == null || activeAlert.priority > prev.priority) {
            lastChimedAlert = activeAlert
            return activeAlert
        }
        if (activeAlert.priority < prev.priority) {
            lastChimedAlert = activeAlert
        }
        return null
    }

    fun reset() {
        lastChimedAlert = null
    }
}

/**
 * Hysteresis state machine for non-blocking Drive-Lock (hides edit affordances while moving).
 * Engages at `>= 10.0 km/h` with a valid speed fix; releases below `< 5.0 km/h`, when fix is lost,
 * or immediately when [enabled] is `false`.
 */
class DriveLockGuard(
    engageSpeedKmh: Float = DEFAULT_ENGAGE_SPEED_KMH,
    releaseSpeedKmh: Float = DEFAULT_RELEASE_SPEED_KMH
) {
    private val safeEngageSpeedKmh: Float =
        if (engageSpeedKmh.isFinite() && engageSpeedKmh > 0f) engageSpeedKmh else DEFAULT_ENGAGE_SPEED_KMH
    private val safeReleaseSpeedKmh: Float =
        (if (releaseSpeedKmh.isFinite() && releaseSpeedKmh > 0f) releaseSpeedKmh else DEFAULT_RELEASE_SPEED_KMH)
            .coerceAtMost(safeEngageSpeedKmh)
    private var active: Boolean = false

    fun onSpeedSample(speedKmh: Float, hasFix: Boolean, enabled: Boolean): Boolean {
        if (!enabled || !hasFix || !speedKmh.isFinite() || speedKmh < safeReleaseSpeedKmh) {
            active = false
            return false
        }
        if (speedKmh >= safeEngageSpeedKmh) {
            active = true
        }
        return active
    }

    fun reset() {
        active = false
    }

    companion object {
        const val DEFAULT_ENGAGE_SPEED_KMH = 10.0f
        const val DEFAULT_RELEASE_SPEED_KMH = 5.0f
    }
}

@Immutable
data class ObdPermissionReconcileAction(
    val shouldSyncDemand: Boolean,
    val shouldEnableObd: Boolean,
    val shouldResumeObd: Boolean
)

@Immutable
data class ObdPermissionResultAction(
    val shouldSyncDemand: Boolean,
    val shouldEnableObd: Boolean,
    val shouldResumeObd: Boolean,
    val deniedNoticeRu: String?
)

@Immutable
data class ObdBluetoothPermissionState(
    val sdkInt: Int,
    val obdLiveEnabled: Boolean,
    val bluetoothConnectGranted: Boolean
)

@Immutable
data class ObdBluetoothPermissionDecision(
    val hasPermission: Boolean,
    val shouldRequest: Boolean,
    @get:JvmName("getIsDenied") val isDenied: Boolean,
    val requestPermissions: List<String>,
    val runtimeReconcile: ObdPermissionReconcileAction,
    val permissionResult: ObdPermissionResultAction
)

/**
 * Pure SDK-level OBD Bluetooth permission policy shared downward by [tools.hulauncher.LacettiApp]
 * and [tools.hulauncher.MainActivity] (zero `android.*` imports, breaks `LacettiApp <-> MainActivity` cycle).
 * Primary narrow entry point is [evaluate]; legacy compatibility wrappers delegate directly to [evaluate].
 */
object ObdBluetoothPermissionPolicy {
    const val ANDROID_S_API_LEVEL = 31
    const val PERMISSION_BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
    const val OBD_BT_PERMISSION_DENIED_NOTICE_RU =
        "Для OBD BLE требуется разрешение «Устройства поблизости» (Bluetooth) в настройках Android"

    /** Evaluates the complete OBD Bluetooth permission decision from structured [state] without positional Booleans. */
    fun evaluate(state: ObdBluetoothPermissionState): ObdBluetoothPermissionDecision {
        val hasPermission = state.sdkInt < ANDROID_S_API_LEVEL || state.bluetoothConnectGranted
        val needsRequest = state.sdkInt >= ANDROID_S_API_LEVEL && state.obdLiveEnabled && !state.bluetoothConnectGranted
        val allowed = state.obdLiveEnabled && hasPermission
        return ObdBluetoothPermissionDecision(
            hasPermission = hasPermission,
            shouldRequest = needsRequest,
            isDenied = needsRequest,
            requestPermissions = if (needsRequest) listOf(PERMISSION_BLUETOOTH_CONNECT) else emptyList(),
            runtimeReconcile = ObdPermissionReconcileAction(
                shouldSyncDemand = state.obdLiveEnabled,
                shouldEnableObd = allowed,
                shouldResumeObd = allowed
            ),
            permissionResult = ObdPermissionResultAction(
                shouldSyncDemand = allowed,
                shouldEnableObd = allowed,
                shouldResumeObd = allowed,
                deniedNoticeRu = if (needsRequest) OBD_BT_PERMISSION_DENIED_NOTICE_RU else null
            )
        )
    }

    fun hasBluetoothConnectPermission(sdkInt: Int, granted: Boolean): Boolean =
        evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled = true, bluetoothConnectGranted = granted)).hasPermission

    fun shouldRequestBluetoothConnect(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): Boolean =
        evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).shouldRequest

    fun isBluetoothPermissionDenied(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): Boolean =
        evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).isDenied

    fun buildBluetoothConnectRequestPermissions(sdkInt: Int, obdLiveEnabled: Boolean, granted: Boolean): List<String> =
        evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).requestPermissions

    fun resolveRuntimeReconcileAction(
        sdkInt: Int,
        obdLiveEnabled: Boolean,
        granted: Boolean
    ): ObdPermissionReconcileAction =
        evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).runtimeReconcile

    fun resolvePermissionResultAction(
        sdkInt: Int,
        granted: Boolean,
        obdLiveEnabled: Boolean
    ): ObdPermissionResultAction =
        evaluate(ObdBluetoothPermissionState(sdkInt, obdLiveEnabled, granted)).permissionResult
}
