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
    private val minStepMeters: Double = 2.0,
    private val maxPlausibleSpeedMs: Double = 120.0, // 432 km/h sanity cap
    private val maxAccuracyMeters: Float = 50f,
    private val movingThresholdKmh: Double = 3.0,
    private val outlierRecoveryFixes: Int = 3
) {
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
        if (!started) {
            started = true
            startedAtMs = nowMs
        }
        val safeSpeed = if (!speedKmh.isFinite() || speedKmh < 0.0) 0.0 else speedKmh.coerceAtMost(320.0)
        val validAccuracy = accuracyMeters.isFinite() && accuracyMeters in 0f..maxAccuracyMeters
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
            val outDtSec = (nowMs.toDouble() - outlierMs.toDouble()) / 1000.0
            outDtSec > 0.0 && (outStep / outDtSec) <= maxPlausibleSpeedMs
        }

        val jumpRefEndMs = if (consistentWithOutlier && outlierStartMs > lastFixMs) outlierStartMs else nowMs
        val dtSec = (jumpRefEndMs.toDouble() - lastFixMs.toDouble()) / 1000.0
        val jumpMeters = TileCoordMath.haversineMeters(prevValidLat, prevValidLon, lat, lon)
        val impliedSpeedMs = if (dtSec > 0.0) jumpMeters / dtSec else Double.POSITIVE_INFINITY

        if (impliedSpeedMs <= maxPlausibleSpeedMs) {
            clearOutlierChain()
            if (safeSpeed > maxSpeedKmh) {
                maxSpeedKmh = safeSpeed
            }
            val moveDtMs = saturatingDiffMs(nowMs, lastFixMs)
            if (safeSpeed >= movingThresholdKmh && moveDtMs in 1L..15_000L) {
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
            val requiredStepMeters = if (safeSpeed >= movingThresholdKmh) {
                minStepMeters
            } else {
                maxOf(minStepMeters, accuracyMeters.toDouble())
            }
            if (stepMeters >= requiredStepMeters) {
                totalDistanceMeters += stepMeters
                lastLat = lat
                lastLon = lon
            }
        } else {
            // Reject GPS teleport spikes without poisoning lastLat/lastLon, and re-anchor cleanly
            // after [outlierRecoveryFixes] mutually consistent fixes (delayed fixes guarded above).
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
                outlierStartMs = nowMs
            }
            if (consecutiveOutliers >= outlierRecoveryFixes.coerceAtLeast(1)) {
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
