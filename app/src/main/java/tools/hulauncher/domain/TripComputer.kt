package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.util.Locale

@Immutable
data class TripSnapshot(
    val distanceKm: Double = 0.0,
    val elapsedMs: Long = 0L,
    val movingMs: Long = 0L,
    val maxSpeedKmh: Double = 0.0,
    val avgSpeedKmh: Double = 0.0
)

/** Selector for dual persistent trip legs (Trip A auto-leg vs Trip B manual tank leg). */
enum class TripLegId(val wireCode: String) {
    TRIP_A("TRIP_A"),
    TRIP_B("TRIP_B");

    companion object {
        /** R8/ProGuard-safe explicit wire decoder (never depends on reflective `valueOf`/`values()`). */
        fun fromWire(raw: String?): TripLegId = if (raw == TRIP_B.wireCode) TRIP_B else TRIP_A
    }
}

/**
 * Compact persisted snapshot for a single trip leg surviving ACC sleep, cold boots, and LMK kills.
 */
@Immutable
data class PersistedTripState(
    val distanceKm: Double = 0.0,
    val elapsedMs: Long = 0L,
    val movingMs: Long = 0L,
    val maxSpeedKmh: Double = 0.0,
    val lastUpdateEpochMs: Long = 0L
) {
    val isEmpty: Boolean
        get() = distanceKm <= 0.0 && elapsedMs <= 0L && movingMs <= 0L && maxSpeedKmh <= 0.0

    companion object {
        private const val MAX_ENCODED_LEN = 128
        private const val MAX_DISTANCE_KM = 1_000_000.0
        private const val MAX_SPEED_KMH = 320.0

        fun sanitize(raw: PersistedTripState): PersistedTripState {
            val rawDist = if (raw.distanceKm.isFinite() && raw.distanceKm >= 0.0) {
                raw.distanceKm.coerceAtMost(MAX_DISTANCE_KM)
            } else 0.0
            val dist = if (rawDist == 0.0) 0.0 else rawDist
            val mov = raw.movingMs.coerceAtLeast(0L)
            val elap = raw.elapsedMs.coerceAtLeast(mov)
            val rawMaxSpd = if (raw.maxSpeedKmh.isFinite() && raw.maxSpeedKmh >= 0.0) {
                raw.maxSpeedKmh.coerceAtMost(MAX_SPEED_KMH)
            } else 0.0
            val maxSpd = if (rawMaxSpd == 0.0) 0.0 else rawMaxSpd
            val epoch = raw.lastUpdateEpochMs.coerceAtLeast(0L)
            return PersistedTripState(
                distanceKm = dist,
                elapsedMs = elap,
                movingMs = mov,
                maxSpeedKmh = maxSpd,
                lastUpdateEpochMs = epoch
            )
        }

        fun encode(state: PersistedTripState): String {
            val s = sanitize(state)
            return String.format(
                Locale.US,
                "%.4f,%d,%d,%.1f,%d",
                s.distanceKm,
                s.elapsedMs,
                s.movingMs,
                s.maxSpeedKmh,
                s.lastUpdateEpochMs
            )
        }

        fun decode(raw: String?): PersistedTripState {
            if (raw.isNullOrBlank() || raw.length > MAX_ENCODED_LEN) return PersistedTripState()
            val parts = raw.split(',')
            if (parts.size != 5) return PersistedTripState()
            val dist = parts[0].trim().toDoubleOrNull() ?: return PersistedTripState()
            val elap = parts[1].trim().toLongOrNull() ?: return PersistedTripState()
            val mov = parts[2].trim().toLongOrNull() ?: return PersistedTripState()
            val maxSpd = parts[3].trim().toDoubleOrNull() ?: return PersistedTripState()
            val epoch = parts[4].trim().toLongOrNull() ?: return PersistedTripState()
            return sanitize(PersistedTripState(dist, elap, mov, maxSpd, epoch))
        }
    }
}

@Immutable
data class DualTripSnapshot(
    val tripA: TripSnapshot = TripSnapshot(),
    val tripB: TripSnapshot = TripSnapshot(),
    val activeLeg: TripLegId = TripLegId.TRIP_A
) {
    val activeSnapshot: TripSnapshot
        get() = if (activeLeg == TripLegId.TRIP_A) tripA else tripB
}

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
        if (maxAccuracyMeters.isFinite() && maxAccuracyMeters > 0f) maxAccuracyMeters else 50f
    private val safeMovingThresholdKmh: Double =
        if (movingThresholdKmh.isFinite() && movingThresholdKmh >= 0.0) movingThresholdKmh else 3.0
    private val safeOutlierRecoveryFixes: Int = outlierRecoveryFixes.coerceAtLeast(1)

    private var started: Boolean = false
    private var startedAtMs: Long = 0L
    private var sessionAnchorPending: Boolean = false
    private var baseElapsedMs: Long = 0L
    private var hasValidFix: Boolean = false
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
    internal var acceptedFixSeq: Long = 0L
        private set

    val hasStarted: Boolean get() = started

    fun reset(nowMs: Long = 0L): TripSnapshot {
        started = nowMs > 0L
        startedAtMs = if (started) nowMs else 0L
        sessionAnchorPending = false
        baseElapsedMs = 0L
        hasValidFix = false
        lastLat = null
        lastLon = null
        lastValidLat = null
        lastValidLon = null
        lastFixMs = 0L
        clearOutlierChain()
        totalDistanceMeters = 0.0
        movingMs = 0L
        maxSpeedKmh = 0.0
        acceptedFixSeq = 0L
        return TripSnapshot()
    }

    fun restoreFromPersisted(state: PersistedTripState, nowMonoMs: Long): TripSnapshot {
        val clean = PersistedTripState.sanitize(state)
        reset(0L)
        if (clean.isEmpty) return TripSnapshot()
        started = true
        if (nowMonoMs > 0L) {
            startedAtMs = nowMonoMs
            sessionAnchorPending = false
        } else {
            startedAtMs = 0L
            sessionAnchorPending = true
        }
        baseElapsedMs = clean.elapsedMs
        totalDistanceMeters = clean.distanceKm * 1000.0
        movingMs = clean.movingMs
        maxSpeedKmh = clean.maxSpeedKmh
        return snapshot(nowMonoMs)
    }

    fun exportPersisted(nowMonoMs: Long, nowEpochMs: Long): PersistedTripState {
        val snap = snapshot(nowMonoMs)
        return PersistedTripState.sanitize(
            PersistedTripState(
                distanceKm = snap.distanceKm,
                elapsedMs = snap.elapsedMs,
                movingMs = snap.movingMs,
                maxSpeedKmh = snap.maxSpeedKmh,
                lastUpdateEpochMs = nowEpochMs.coerceAtLeast(0L)
            )
        )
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
        val validAccuracy = accuracyMeters.isFinite() && accuracyMeters > 0f && accuracyMeters <= safeMaxAccuracyMeters
        if (!validAccuracy) {
            return snapshot(nowMs)
        }
        if (sessionAnchorPending) {
            startedAtMs = nowMs
            sessionAnchorPending = false
        } else if (started && nowMs < startedAtMs) {
            return snapshot(nowMs)
        }
        if (!started) {
            started = true
            startedAtMs = nowMs
            sessionAnchorPending = false
        }
        val safeSpeed = if (!speedKmh.isFinite() || speedKmh < 0.0) 0.0 else speedKmh.coerceAtMost(320.0)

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
            hasValidFix = true
            acceptedFixSeq++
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
        val consistentWithOutlier = hasActiveOutlier && run {
            val outStep = TileCoordMath.haversineMeters(prevOutLat!!, prevOutLon!!, lat, lon)
            val outDtSec = saturatingDiffMs(nowMs, outlierMs).toDouble() / 1000.0
            outDtSec > 0.0 && (outStep / outDtSec) <= safeMaxPlausibleSpeedMs
        }

        val jumpMeters = TileCoordMath.haversineMeters(prevValidLat, prevValidLon, lat, lon)
        val requiredStepMeters = if (safeSpeed >= safeMovingThresholdKmh) {
            safeMinStepMeters
        } else {
            maxOf(safeMinStepMeters, accuracyMeters.toDouble())
        }
        // Hold the outlierStartMs reference only during short parked (<= 15s) multipath jumps/holds;
        // evaluate moving fixes and post-dropout/post-tunnel arrivals against full elapsed (nowMs - lastFixMs).
        val activeStationaryMultipath = hasActiveOutlier &&
            safeSpeed < safeMovingThresholdKmh &&
            saturatingDiffMs(nowMs, outlierMs) <= 15_000L &&
            saturatingDiffMs(nowMs, lastFixMs) <= 15_000L &&
            jumpMeters > requiredStepMeters &&
            outlierStartMs > lastFixMs
        val jumpRefEndMs = if (activeStationaryMultipath) outlierStartMs else nowMs
        val dtSec = saturatingDiffMs(jumpRefEndMs, lastFixMs).toDouble() / 1000.0
        val impliedSpeedMs = if (dtSec > 0.0) jumpMeters / dtSec else Double.POSITIVE_INFINITY

        if (impliedSpeedMs <= safeMaxPlausibleSpeedMs) {
            clearOutlierChain()
            if (safeSpeed > maxSpeedKmh) {
                maxSpeedKmh = safeSpeed
            }
            val moveDtMs = saturatingDiffMs(nowMs, lastFixMs)
            if (safeSpeed >= safeMovingThresholdKmh && moveDtMs in 1L..15_000L) {
                movingMs = saturatingAdd(movingMs, moveDtMs)
            }
            lastValidLat = lat
            lastValidLon = lon
            lastFixMs = nowMs
            hasValidFix = true
            acceptedFixSeq++

            val stepMeters = TileCoordMath.haversineMeters(prevLat, prevLon, lat, lon)
            if (stepMeters >= requiredStepMeters) {
                totalDistanceMeters += stepMeters
                lastLat = lat
                lastLon = lon
            }
        } else {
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
                hasValidFix = true
                acceptedFixSeq++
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

    private fun saturatingAdd(a: Long, b: Long): Long {
        if (b <= 0L) return a
        return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    fun snapshot(nowMs: Long): TripSnapshot {
        val elapsed = if (started) {
            val rawSession = if (sessionAnchorPending) 0L else saturatingDiffMs(nowMs, startedAtMs)
            val fixFloor = if (hasValidFix && !sessionAnchorPending) saturatingDiffMs(lastFixMs, startedAtMs) else 0L
            val monotonicElapsed = saturatingAdd(baseElapsedMs, maxOf(rawSession, fixFloor))
            maxOf(monotonicElapsed, movingMs)
        } else {
            0L
        }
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

/**
 * Persistent Dual Trip Computer managing Trip A (auto-resets only after >= 4h parked gap or manual reset)
 * and Trip B (strictly manual hold-reset for tank/multi-day tracking).
 */
class DualTripComputer @JvmOverloads constructor(
    private val autoResetGapMs: Long = TRIP_A_AUTO_RESET_GAP_MS
) {
    private val safeAutoResetGapMs: Long = autoResetGapMs.coerceAtLeast(60_000L)
    private val tripA = TripComputer()
    private val tripB = TripComputer()
    private var activeLeg: TripLegId = TripLegId.TRIP_A
    private var lastTripAUpdateEpochMs: Long = 0L
    private var lastTripBUpdateEpochMs: Long = 0L

    val hasStarted: Boolean
        get() = tripA.hasStarted || tripB.hasStarted

    fun selectLeg(leg: TripLegId) {
        activeLeg = leg
    }

    fun toggleActiveLeg(): TripLegId {
        activeLeg = if (activeLeg == TripLegId.TRIP_A) TripLegId.TRIP_B else TripLegId.TRIP_A
        return activeLeg
    }

    fun restore(
        tripAState: PersistedTripState,
        tripBState: PersistedTripState,
        nowMonoMs: Long,
        nowEpochMs: Long,
        activeLeg: TripLegId = TripLegId.TRIP_A
    ): DualTripSnapshot {
        this.activeLeg = activeLeg
        val cleanA = PersistedTripState.sanitize(tripAState)
        val cleanB = PersistedTripState.sanitize(tripBState)
        val shouldAutoResetA = cleanA.lastUpdateEpochMs > 0L &&
            nowEpochMs > cleanA.lastUpdateEpochMs &&
            saturatingEpochDiff(nowEpochMs, cleanA.lastUpdateEpochMs) >= safeAutoResetGapMs
        if (shouldAutoResetA) {
            tripA.reset(0L)
            lastTripAUpdateEpochMs = 0L
        } else {
            tripA.restoreFromPersisted(cleanA, nowMonoMs)
            lastTripAUpdateEpochMs = cleanA.lastUpdateEpochMs
        }
        tripB.restoreFromPersisted(cleanB, nowMonoMs)
        lastTripBUpdateEpochMs = cleanB.lastUpdateEpochMs
        return snapshot(nowMonoMs)
    }

    fun onLocationFix(
        lat: Double,
        lon: Double,
        speedKmh: Double,
        accuracyMeters: Float,
        nowMonoMs: Long,
        nowEpochMs: Long = 0L
    ): DualTripSnapshot {
        if (nowEpochMs > 0L && lastTripAUpdateEpochMs > 0L && nowEpochMs > lastTripAUpdateEpochMs &&
            saturatingEpochDiff(nowEpochMs, lastTripAUpdateEpochMs) >= safeAutoResetGapMs
        ) {
            tripA.reset(0L)
            lastTripAUpdateEpochMs = 0L
        }
        val prevSeqA = tripA.acceptedFixSeq
        val prevSeqB = tripB.acceptedFixSeq
        val snapA = tripA.onLocationFix(lat, lon, speedKmh, accuracyMeters, nowMonoMs)
        val snapB = tripB.onLocationFix(lat, lon, speedKmh, accuracyMeters, nowMonoMs)
        if (nowEpochMs > 0L) {
            if (tripA.acceptedFixSeq != prevSeqA) lastTripAUpdateEpochMs = maxOf(lastTripAUpdateEpochMs, nowEpochMs)
            if (tripB.acceptedFixSeq != prevSeqB) lastTripBUpdateEpochMs = maxOf(lastTripBUpdateEpochMs, nowEpochMs)
        }
        return DualTripSnapshot(tripA = snapA, tripB = snapB, activeLeg = activeLeg)
    }

    fun resetLeg(leg: TripLegId, nowMonoMs: Long = 0L): DualTripSnapshot {
        when (leg) {
            TripLegId.TRIP_A -> { tripA.reset(nowMonoMs); lastTripAUpdateEpochMs = 0L }
            TripLegId.TRIP_B -> { tripB.reset(nowMonoMs); lastTripBUpdateEpochMs = 0L }
        }
        return snapshot(nowMonoMs)
    }

    fun snapshot(nowMonoMs: Long): DualTripSnapshot = DualTripSnapshot(
        tripA = tripA.snapshot(nowMonoMs),
        tripB = tripB.snapshot(nowMonoMs),
        activeLeg = activeLeg
    )

    fun exportPersisted(nowMonoMs: Long, nowEpochMs: Long): Pair<PersistedTripState, PersistedTripState> {
        val safeNow = nowEpochMs.coerceAtLeast(0L)
        val epochA = if (lastTripAUpdateEpochMs > 0L || tripA.acceptedFixSeq == 0L) lastTripAUpdateEpochMs else safeNow
        val epochB = if (lastTripBUpdateEpochMs > 0L || tripB.acceptedFixSeq == 0L) lastTripBUpdateEpochMs else safeNow
        return tripA.exportPersisted(nowMonoMs, epochA) to tripB.exportPersisted(nowMonoMs, epochB)
    }

    private fun saturatingEpochDiff(later: Long, earlier: Long): Long {
        if (later <= earlier) return 0L
        val diff = later - earlier
        return if (diff < 0L) Long.MAX_VALUE else diff
    }

    companion object {
        const val TRIP_A_AUTO_RESET_GAP_MS = 4L * 60L * 60L * 1000L
    }
}
