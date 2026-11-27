package tools.hulauncher.domain

import kotlin.math.abs

/**
 * Speed-adaptive map zoom controller with hysteresis confirmation,
 * manual override cooldown, and emergency-braking immediate unlock.
 */
class SpeedAdaptiveZoom(
    initialZoom: Int = 16,
    private val minZoom: Int = 6,
    private val maxZoom: Int = 18,
    private val hysteresisMs: Long = 3_500L,
    private val manualCooldownMs: Long = 20_000L,
    private val emergencyDeltaKmh: Double = 30.0
) {
    var currentZoom: Int = initialZoom.coerceIn(minZoom, maxZoom)
        private set

    private var candidateZoom: Int? = null
    private var candidateSinceMs: Long = 0L

    private var manualOverrideUntilMs: Long = 0L
    private var speedAtManualOverrideKmh: Double = 0.0

    fun isManualOverrideActive(nowMs: Long): Boolean = nowMs < manualOverrideUntilMs

    /**
     * Applies a manual zoom change (buttons or pinch) and locks auto-zoom for [manualCooldownMs].
     */
    fun onManualZoom(newZoom: Int, currentSpeedKmh: Double, nowMs: Long): Int {
        currentZoom = newZoom.coerceIn(minZoom, maxZoom)
        manualOverrideUntilMs = nowMs + manualCooldownMs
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

        if (nowMs < manualOverrideUntilMs) {
            val speedDelta = abs(clampedSpeed - speedAtManualOverrideKmh)
            if (allowEmergencyUnlock && speedDelta >= emergencyDeltaKmh) {
                // Emergency braking / abrupt acceleration unlocks auto-zoom immediately
                manualOverrideUntilMs = 0L
                candidateZoom = null
            } else {
                return currentZoom
            }
        }

        val target = targetZoomForSpeed(clampedSpeed).coerceIn(minZoom, maxZoom)
        if (target == currentZoom) {
            candidateZoom = null
            return currentZoom
        }

        if (candidateZoom != target) {
            candidateZoom = target
            candidateSinceMs = nowMs
            return currentZoom
        }

        if (nowMs - candidateSinceMs >= hysteresisMs) {
            currentZoom = target
            candidateZoom = null
        }
        return currentZoom
    }

    companion object {
        /**
         * Four-band highway/city driving curve:
         * - < 30 km/h: 17 (parking / intersections)
         * - 30..69.99 km/h: 16 (city driving)
         * - 70..89.99 km/h: 15 (suburban avenues)
         * - >= 90 km/h: 14 (R-255 Siberia highway)
         */
        fun targetZoomForSpeed(speedKmh: Double): Int = when {
            speedKmh < 30.0 -> 17
            speedKmh < 70.0 -> 16
            speedKmh < 90.0 -> 15
            else -> 14
        }
    }
}
