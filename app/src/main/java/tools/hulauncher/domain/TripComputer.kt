package tools.hulauncher.domain

import androidx.compose.runtime.Immutable

@Immutable
data class TripSnapshot(
    val distanceKm: Double = 0.0,
    val elapsedMs: Long = 0L,
    val movingMs: Long = 0L,
    val maxSpeedKmh: Double = 0.0,
    val avgSpeedKmh: Double = 0.0
)

/**
 * Pure GPS trip computer with jump/outlier rejection.
 * Works reliably on Chevrolet Lacetti J200 without requiring OBD/CAN PIDs.
 */
class TripComputer(
    minStepMeters: Double = 2.0,
    maxPlausibleSpeedMs: Double = 120.0, // 432 km/h sanity cap
    maxAccuracyMeters: Float = 50f,
    movingThresholdKmh: Double = 3.0,
    outlierRecoveryFixes: Int = 3
) {
    private val safeMinStepMeters: Double =
        if (minStepMeters.isFinite() && minStepMeters >= 0.0) minStepMeters else 2.0
    private val safeMaxPlausibleSpeedMs: Double =
        if (maxPlausibleSpeedMs.isFinite() && maxPlausibleSpeedMs > 0.0) maxPlausibleSpeedMs else 120.0
    private val safeMaxAccuracyMeters: Float =
        if (maxAccuracyMeters.isFinite() && maxAccuracyMeters >= 0f) maxAccuracyMeters else 50f
    private val safeMovingThresholdKmh: Double =
        if (movingThresholdKmh.isFinite() && movingThresholdKmh >= 0.0) movingThresholdKmh else 3.0
    private val safeOutlierRecoveryFixes: Int = outlierRecoveryFixes.coerceAtLeast(1)

    private var started: Boolean = false
    private var startedAtMs: Long = 0L
    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var lastValidLat: Double? = null
    private var lastValidLon: Double? = null
    private var lastFixMs: Long = 0L

    private var outlierLat: Double? = null
    private var outlierLon: Double? = null
    private var outlierMs: Long = 0L
    private var outlierStartMs: Long = 0L
    private var consecutiveOutliers: Int = 0

    private var totalDistanceMeters: Double = 0.0
    private var movingMs: Long = 0L
    private var maxSpeedKmh: Double = 0.0

    val hasStarted: Boolean get() = started

    fun reset(nowMs: Long = 0L): TripSnapshot {
        started = nowMs > 0L
        startedAtMs = if (started) nowMs else 0L
        lastLat = null
        lastLon = null
        lastValidLat = null
        lastValidLon = null
        lastFixMs = 0L
        clearOutlierChain()
        totalDistanceMeters = 0.0
        movingMs = 0L
        maxSpeedKmh = 0.0
        return TripSnapshot()
    }

    fun onLocationFix(
        lat: Double,
        lon: Double,
        speedKmh: Double,
        accuracyMeters: Float,
        nowMs: Long
    ): TripSnapshot {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            return snapshot(nowMs)
        }
        if (started && nowMs < startedAtMs) {
            return snapshot(nowMs)
        }
        if (!started) {
            started = true
            startedAtMs = nowMs
        }
        val safeSpeed = if (!speedKmh.isFinite() || speedKmh < 0.0) 0.0 else speedKmh.coerceAtMost(320.0)
        val validAccuracy = accuracyMeters.isFinite() && accuracyMeters > 0f && accuracyMeters <= safeMaxAccuracyMeters
        if (!validAccuracy) {
            return snapshot(nowMs)
        }

        val prevLat = lastLat
        val prevLon = lastLon
        val prevValidLat = lastValidLat
        val prevValidLon = lastValidLon
        if (prevLat == null || prevLon == null || prevValidLat == null || prevValidLon == null) {
            if (safeSpeed > maxSpeedKmh) maxSpeedKmh = safeSpeed
            lastLat = lat
            lastLon = lon
            lastValidLat = lat
            lastValidLon = lon
            lastFixMs = nowMs
            clearOutlierChain()
            return snapshot(nowMs)
        }

        if (nowMs <= lastFixMs) {
            return snapshot(nowMs)
        }

        val prevOutLat = outlierLat
        val prevOutLon = outlierLon
        val hasActiveOutlier = consecutiveOutliers > 0 && prevOutLat != null && prevOutLon != null
        if (hasActiveOutlier && nowMs <= outlierMs) {
            return snapshot(nowMs)
        }
        val consistentWithOutlier = consecutiveOutliers > 0 && prevOutLat != null && prevOutLon != null && run {
            val outStep = TileCoordMath.haversineMeters(prevOutLat, prevOutLon, lat, lon)
            val outDtSec = saturatingDiffMs(nowMs, outlierMs).toDouble() / 1000.0
            outDtSec > 0.0 && (outStep / outDtSec) <= safeMaxPlausibleSpeedMs
        }

        val jumpRefEndMs = if ((consistentWithOutlier || (hasActiveOutlier && safeSpeed < safeMovingThresholdKmh)) &&
            outlierStartMs > lastFixMs
        ) outlierStartMs else nowMs
        val dtSec = saturatingDiffMs(jumpRefEndMs, lastFixMs).toDouble() / 1000.0
        val jumpMeters = TileCoordMath.haversineMeters(prevValidLat, prevValidLon, lat, lon)
        val impliedSpeedMs = if (dtSec > 0.0) jumpMeters / dtSec else Double.POSITIVE_INFINITY

        if (impliedSpeedMs <= safeMaxPlausibleSpeedMs) {
            clearOutlierChain()
            if (safeSpeed > maxSpeedKmh) {
                maxSpeedKmh = safeSpeed
            }
            val moveDtMs = saturatingDiffMs(nowMs, lastFixMs)
            if (safeSpeed >= safeMovingThresholdKmh && moveDtMs in 1L..15_000L) {
                movingMs += moveDtMs
            }
            lastValidLat = lat
            lastValidLon = lon
            lastFixMs = nowMs

            // Only advance the distance anchor once cumulative movement crosses requiredStepMeters:
            // while moving (>= 3 km/h), minStepMeters (2m) captures slow crawl accurately;
            // while stationary/speedless (< 3 km/h), require exceeding reported accuracy so parked
            // winter-warmup GPS wander (3-8m @ 15-30m accuracy) never inflates Trip A or odometer.
            val stepMeters = TileCoordMath.haversineMeters(prevLat, prevLon, lat, lon)
            val requiredStepMeters = if (safeSpeed >= safeMovingThresholdKmh) {
                safeMinStepMeters
            } else {
                maxOf(safeMinStepMeters, accuracyMeters.toDouble())
            }
            if (stepMeters >= requiredStepMeters) {
                totalDistanceMeters += stepMeters
                lastLat = lat
                lastLon = lon
            }
        } else {
            // Reject GPS teleport spikes without poisoning lastLat/lastLon, and re-anchor cleanly
            // after [safeOutlierRecoveryFixes] mutually consistent fixes (delayed fixes guarded above).
            if (consistentWithOutlier) {
                consecutiveOutliers += 1
                outlierLat = lat
                outlierLon = lon
                outlierMs = nowMs
            } else {
                consecutiveOutliers = 1
                outlierLat = lat
                outlierLon = lon
                outlierMs = nowMs
                if (!hasActiveOutlier) outlierStartMs = nowMs
            }
            if (consecutiveOutliers >= safeOutlierRecoveryFixes) {
                lastLat = lat
                lastLon = lon
                lastValidLat = lat
                lastValidLon = lon
                lastFixMs = nowMs
                clearOutlierChain()
            }
        }

        return snapshot(nowMs)
    }

    private fun clearOutlierChain() {
        outlierLat = null
        outlierLon = null
        outlierMs = 0L
        outlierStartMs = 0L
        consecutiveOutliers = 0
    }

    private fun saturatingDiffMs(later: Long, earlier: Long): Long {
        if (later <= earlier) return 0L
        val diff = later - earlier
        return if (diff < 0L) Long.MAX_VALUE else diff
    }

    fun snapshot(nowMs: Long): TripSnapshot {
        val elapsed = if (started) saturatingDiffMs(nowMs, startedAtMs) else 0L
        val distanceKm = totalDistanceMeters / 1000.0
        val avgKmh = if (movingMs >= 5_000L) {
            distanceKm / (movingMs / 3_600_000.0)
        } else if (elapsed >= 5_000L && distanceKm > 0.01) {
            distanceKm / (elapsed / 3_600_000.0)
        } else {
            0.0
        }
        return TripSnapshot(
            distanceKm = distanceKm,
            elapsedMs = elapsed,
            movingMs = movingMs,
            maxSpeedKmh = maxSpeedKmh,
            avgSpeedKmh = avgKmh.coerceAtMost(320.0)
        )
    }
}
