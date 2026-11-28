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
    private var startedAtMs: Long = 0L
    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var lastValidLat: Double? = null
    private var lastValidLon: Double? = null
    private var lastFixMs: Long = 0L

    private var outlierLat: Double? = null
    private var outlierLon: Double? = null
    private var outlierMs: Long = 0L
    private var consecutiveOutliers: Int = 0

    private var totalDistanceMeters: Double = 0.0
    private var movingMs: Long = 0L
    private var maxSpeedKmh: Double = 0.0

    val hasStarted: Boolean get() = startedAtMs > 0L

    fun reset(nowMs: Long = 0L): TripSnapshot {
        startedAtMs = nowMs
        lastLat = null
        lastLon = null
        lastValidLat = null
        lastValidLon = null
        lastFixMs = 0L
        outlierLat = null
        outlierLon = null
        outlierMs = 0L
        consecutiveOutliers = 0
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
        if (startedAtMs == 0L) {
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

        val dtSec = (nowMs - lastFixMs) / 1000.0
        val jumpMeters = TileCoordMath.haversineMeters(prevValidLat, prevValidLon, lat, lon)
        val impliedSpeedMs = if (dtSec > 0.0) jumpMeters / dtSec else Double.POSITIVE_INFINITY

        if (impliedSpeedMs <= maxPlausibleSpeedMs) {
            clearOutlierChain()
            if (safeSpeed > maxSpeedKmh) {
                maxSpeedKmh = safeSpeed
            }
            val moveDtMs = (nowMs - lastFixMs).coerceAtLeast(0L)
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
            // Reject single GPS teleport spike without poisoning lastLat/lastLon,
            // but recover cleanly after [outlierRecoveryFixes] mutually consistent fixes (e.g. tunnel exit).
            val prevOutLat = outlierLat
            val prevOutLon = outlierLon
            val consistentWithOutlier = prevOutLat != null && prevOutLon != null && nowMs > outlierMs && run {
                val outStep = TileCoordMath.haversineMeters(prevOutLat, prevOutLon, lat, lon)
                val outDtSec = (nowMs - outlierMs) / 1000.0
                outDtSec > 0.0 && (outStep / outDtSec) <= maxPlausibleSpeedMs
            }

            if (consistentWithOutlier) {
                consecutiveOutliers += 1
                outlierLat = lat
                outlierLon = lon
                outlierMs = nowMs
                if (consecutiveOutliers >= outlierRecoveryFixes) {
                    lastLat = lat
                    lastLon = lon
                    lastValidLat = lat
                    lastValidLon = lon
                    lastFixMs = nowMs
                    clearOutlierChain()
                }
            } else {
                consecutiveOutliers = 1
                outlierLat = lat
                outlierLon = lon
                outlierMs = nowMs
            }
        }

        return snapshot(nowMs)
    }

    private fun clearOutlierChain() {
        outlierLat = null
        outlierLon = null
        outlierMs = 0L
        consecutiveOutliers = 0
    }

    fun snapshot(nowMs: Long): TripSnapshot {
        val elapsed = if (startedAtMs > 0L && nowMs >= startedAtMs) nowMs - startedAtMs else 0L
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
