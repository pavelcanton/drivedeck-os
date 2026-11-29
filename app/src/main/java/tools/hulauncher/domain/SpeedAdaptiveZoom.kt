package tools.hulauncher.domain

import kotlin.math.abs

/**
 * Speed-adaptive map zoom controller with hysteresis confirmation,
 * manual override cooldown, and emergency-braking immediate unlock.
 */
class SpeedAdaptiveZoom(
    initialZoom: Int = 16,
    minZoom: Int = 6,
    maxZoom: Int = 18,
    hysteresisMs: Long = 3_500L,
    manualCooldownMs: Long = 20_000L,
    emergencyDeltaKmh: Double = 30.0
) {
    private val safeMinZoom: Int = minOf(minZoom, maxZoom)
    private val safeMaxZoom: Int = maxOf(minZoom, maxZoom)
    private val safeHysteresisMs: Long = hysteresisMs.coerceAtLeast(0L)
    private val safeCooldownMs: Long = manualCooldownMs.coerceAtLeast(0L)
    private val safeEmergencyDeltaKmh: Double =
        if (emergencyDeltaKmh.isFinite() && emergencyDeltaKmh >= 0.0) emergencyDeltaKmh else 30.0

    var currentZoom: Int = initialZoom.coerceIn(safeMinZoom, safeMaxZoom)
        private set

    private var candidateZoom: Int? = null
    private var candidateSinceMs: Long = 0L

    private var manualOverrideActive: Boolean = false
    private var manualOverrideSinceMs: Long = Long.MIN_VALUE
    private var manualOverrideUntilMs: Long = Long.MIN_VALUE
    private var speedAtManualOverrideKmh: Double = 0.0

    fun isManualOverrideActive(nowMs: Long): Boolean = manualOverrideActive && nowMs < manualOverrideUntilMs

    /**
     * Applies a manual zoom change (buttons or pinch) and locks auto-zoom for [manualCooldownMs].
     */
    fun onManualZoom(newZoom: Int, currentSpeedKmh: Double, nowMs: Long): Int {
        currentZoom = newZoom.coerceIn(safeMinZoom, safeMaxZoom)
        if (safeCooldownMs > 0L) {
            manualOverrideActive = true
            manualOverrideSinceMs = nowMs
            manualOverrideUntilMs = if (nowMs > Long.MAX_VALUE - safeCooldownMs) {
                Long.MAX_VALUE
            } else {
                nowMs + safeCooldownMs
            }
        } else {
            manualOverrideActive = false
            manualOverrideSinceMs = Long.MIN_VALUE
            manualOverrideUntilMs = Long.MIN_VALUE
        }
        speedAtManualOverrideKmh = if (currentSpeedKmh.isFinite() && currentSpeedKmh >= 0.0) currentSpeedKmh else 0.0
        candidateZoom = null
        return currentZoom
    }

    /**
     * Updates auto-zoom from current vehicle speed in km/h and monotonic timestamp [nowMs].
     * Set [allowEmergencyUnlock] = false for non-GPS fallback / signal-loss ticks so cell-tower
     * fallback (speed=0) does not falsely trigger emergency-brake unlock while manual zoom is locked.
     */
    fun update(speedKmh: Double, nowMs: Long, allowEmergencyUnlock: Boolean = true): Int {
        if (!speedKmh.isFinite()) return currentZoom
        val clampedSpeed = if (speedKmh < 0.0) 0.0 else speedKmh

        if (manualOverrideActive && nowMs < manualOverrideSinceMs) {
            manualOverrideSinceMs = nowMs
            manualOverrideUntilMs = if (nowMs > Long.MAX_VALUE - safeCooldownMs) {
                Long.MAX_VALUE
            } else {
                nowMs + safeCooldownMs
            }
        }

        if (isManualOverrideActive(nowMs)) {
            val speedDelta = abs(clampedSpeed - speedAtManualOverrideKmh)
            if (allowEmergencyUnlock && speedDelta >= safeEmergencyDeltaKmh) {
                // Emergency braking / abrupt acceleration unlocks auto-zoom immediately
                manualOverrideActive = false
                manualOverrideSinceMs = Long.MIN_VALUE
                manualOverrideUntilMs = Long.MIN_VALUE
                candidateZoom = null
            } else {
                return currentZoom
            }
        } else if (manualOverrideActive) {
            manualOverrideActive = false
            manualOverrideSinceMs = Long.MIN_VALUE
            manualOverrideUntilMs = Long.MIN_VALUE
        }

        val target = targetZoomForSpeed(clampedSpeed).coerceIn(safeMinZoom, safeMaxZoom)
        if (target == currentZoom) {
            candidateZoom = null
            return currentZoom
        }

        if (candidateZoom != target) {
            candidateZoom = target
            candidateSinceMs = nowMs
            if (safeHysteresisMs > 0L) return currentZoom
        }

        if (nowMs < candidateSinceMs) {
            candidateSinceMs = nowMs
            return currentZoom
        }

        val rawElapsed = nowMs - candidateSinceMs
        val dwellElapsed = if (rawElapsed < 0L) Long.MAX_VALUE else rawElapsed
        if (dwellElapsed >= safeHysteresisMs) {
            currentZoom = target
            candidateZoom = null
        }
        return currentZoom
    }

    companion object {
        /**
         * Four-band highway/city driving curve:
         * - < 30 km/h (or NaN): 17 (parking / intersections)
         * - 30..69.99 km/h: 16 (city driving)
         * - 70..89.99 km/h: 15 (suburban avenues)
         * - >= 90 km/h: 14 (R-255 Siberia highway)
         */
        fun targetZoomForSpeed(speedKmh: Double): Int = when {
            speedKmh.isNaN() || speedKmh < 30.0 -> 17
            speedKmh < 70.0 -> 16
            speedKmh < 90.0 -> 15
            else -> 14
        }
    }
}
