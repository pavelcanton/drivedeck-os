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
        internal const val MAX_PLAUSIBLE_EPOCH_MS = 4_102_444_800_000L // 2100-01-01T00:00:00Z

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
            val epoch = raw.lastUpdateEpochMs.coerceIn(0L, MAX_PLAUSIBLE_EPOCH_MS)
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
    private var movingDistanceMeters: Double = 0.0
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
        movingDistanceMeters = 0.0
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
        movingDistanceMeters = if (clean.movingMs > 0L) clean.distanceKm * 1000.0 else 0.0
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
        // Hold outlierStartMs reference for the full uninterrupted stationary multipath bounce chain
        // (while <=15s between consecutive bounces), while moving fixes and >15s dropouts use full dt.
        val activeStationaryMultipath = hasActiveOutlier &&
            safeSpeed < safeMovingThresholdKmh &&
            saturatingDiffMs(nowMs, outlierMs) <= 15_000L &&
            jumpMeters > requiredStepMeters &&
            outlierStartMs > lastFixMs
        val jumpRefEndMs = if (activeStationaryMultipath) outlierStartMs else nowMs
        val dtSec = saturatingDiffMs(jumpRefEndMs, lastFixMs).toDouble() / 1000.0
        val impliedSpeedMs = if (dtSec > 0.0) jumpMeters / dtSec else Double.POSITIVE_INFINITY
        val effectiveMaxSpeedMs = if (activeStationaryMultipath) minOf(safeMaxPlausibleSpeedMs, 40.0) else safeMaxPlausibleSpeedMs

        if (impliedSpeedMs <= effectiveMaxSpeedMs) {
            clearOutlierChain()
            if (safeSpeed > maxSpeedKmh) {
                maxSpeedKmh = safeSpeed
            }
            val moveDtMs = saturatingDiffMs(nowMs, lastFixMs)
            val creditedMoving = safeSpeed >= safeMovingThresholdKmh && moveDtMs in 1L..15_000L
            if (creditedMoving) {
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
                if (creditedMoving) movingDistanceMeters += stepMeters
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
        val distanceKm = canonicalZero(totalDistanceMeters / 1000.0)
        val movingDistKm = canonicalZero(movingDistanceMeters / 1000.0)
        val avgKmh = if (movingMs >= 5_000L && movingDistKm > 0.0) {
            movingDistKm / (movingMs / 3_600_000.0)
        } else if (elapsed >= 5_000L && distanceKm > 0.01) {
            distanceKm / (elapsed / 3_600_000.0)
        } else {
            0.0
        }
        return TripSnapshot(
            distanceKm = distanceKm,
            elapsedMs = elapsed,
            movingMs = movingMs,
            maxSpeedKmh = canonicalZero(maxSpeedKmh),
            avgSpeedKmh = canonicalZero(avgKmh.coerceAtMost(320.0))
        )
    }

    private fun canonicalZero(v: Double): Double = if (v == 0.0) 0.0 else v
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
    private var lastTripAActivityMonoMs: Long = Long.MIN_VALUE
    private var tripAHasUnstampedFix: Boolean = false
    private var tripBHasUnstampedFix: Boolean = false

    /** Pre-reset Trip A snapshot captured when the 4-hour auto-reset gate fired on the last restore/fix. */
    var lastAutoResetTripA: PersistedTripState? = null
        private set

    val hasStarted: Boolean
        get() = tripA.hasStarted || tripB.hasStarted

    fun selectLeg(leg: TripLegId) {
        activeLeg = leg
    }

    fun toggleActiveLeg(): TripLegId {
        activeLeg = if (activeLeg == TripLegId.TRIP_A) TripLegId.TRIP_B else TripLegId.TRIP_A
        return activeLeg
    }

    @JvmOverloads
    fun restore(
        tripAState: PersistedTripState,
        tripBState: PersistedTripState,
        nowMonoMs: Long,
        nowEpochMs: Long,
        activeLeg: TripLegId = TripLegId.TRIP_A,
        skipAutoReset: Boolean = false
    ): DualTripSnapshot {
        this.activeLeg = activeLeg
        val cleanA = PersistedTripState.sanitize(tripAState)
        val cleanB = PersistedTripState.sanitize(tripBState)
        val safeNowEpoch = clampEpoch(nowEpochMs)
        val shouldAutoResetA = !skipAutoReset &&
            cleanA.lastUpdateEpochMs > 0L &&
            safeNowEpoch > cleanA.lastUpdateEpochMs &&
            saturatingEpochDiff(safeNowEpoch, cleanA.lastUpdateEpochMs) >= safeAutoResetGapMs
        if (shouldAutoResetA) {
            lastAutoResetTripA = if (!cleanA.isEmpty) cleanA else null
            tripA.reset(0L)
            lastTripAUpdateEpochMs = 0L
            lastTripAActivityMonoMs = Long.MIN_VALUE
        } else {
            lastAutoResetTripA = null
            tripA.restoreFromPersisted(cleanA, nowMonoMs)
            lastTripAUpdateEpochMs = cleanA.lastUpdateEpochMs
            lastTripAActivityMonoMs = if (!cleanA.isEmpty && nowMonoMs > 0L) nowMonoMs else Long.MIN_VALUE
        }
        tripB.restoreFromPersisted(cleanB, nowMonoMs)
        lastTripBUpdateEpochMs = cleanB.lastUpdateEpochMs
        tripAHasUnstampedFix = false
        tripBHasUnstampedFix = false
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
        // Live in-process 4h auto-reset uses strictly monotonic elapsed time (immune to NITZ/NTP RTC jumps).
        if (lastTripAActivityMonoMs != Long.MIN_VALUE &&
            nowMonoMs > lastTripAActivityMonoMs &&
            saturatingEpochDiff(nowMonoMs, lastTripAActivityMonoMs) >= safeAutoResetGapMs
        ) {
            val archived = tripA.exportPersisted(lastTripAActivityMonoMs, lastTripAUpdateEpochMs)
            lastAutoResetTripA = if (!archived.isEmpty) archived else null
            tripA.reset(0L)
            lastTripAUpdateEpochMs = 0L
            lastTripAActivityMonoMs = Long.MIN_VALUE
            tripAHasUnstampedFix = false
        } else {
            lastAutoResetTripA = null
        }
        val prevSeqA = tripA.acceptedFixSeq
        val prevSeqB = tripB.acceptedFixSeq
        val snapA = tripA.onLocationFix(lat, lon, speedKmh, accuracyMeters, nowMonoMs)
        val snapB = tripB.onLocationFix(lat, lon, speedKmh, accuracyMeters, nowMonoMs)
        val safeEpoch = clampEpoch(nowEpochMs)
        if (tripA.acceptedFixSeq != prevSeqA) {
            lastTripAActivityMonoMs = nowMonoMs
            if (safeEpoch > 0L) {
                lastTripAUpdateEpochMs = safeEpoch
                tripAHasUnstampedFix = false
            } else {
                tripAHasUnstampedFix = true
            }
        }
        if (tripB.acceptedFixSeq != prevSeqB) {
            if (safeEpoch > 0L) {
                lastTripBUpdateEpochMs = safeEpoch
                tripBHasUnstampedFix = false
            } else {
                tripBHasUnstampedFix = true
            }
        }
        return DualTripSnapshot(tripA = snapA, tripB = snapB, activeLeg = activeLeg)
    }

    @JvmOverloads
    fun resetLeg(leg: TripLegId, nowMonoMs: Long = 0L, nowEpochMs: Long = 0L): DualTripSnapshot {
        lastAutoResetTripA = null
        val safeEpoch = clampEpoch(nowEpochMs)
        when (leg) {
            TripLegId.TRIP_A -> {
                tripA.reset(nowMonoMs)
                lastTripAUpdateEpochMs = if (nowMonoMs > 0L) safeEpoch else 0L
                lastTripAActivityMonoMs = if (nowMonoMs > 0L) nowMonoMs else Long.MIN_VALUE
                tripAHasUnstampedFix = false
            }
            TripLegId.TRIP_B -> {
                tripB.reset(nowMonoMs)
                lastTripBUpdateEpochMs = if (nowMonoMs > 0L) safeEpoch else 0L
                tripBHasUnstampedFix = false
            }
        }
        return snapshot(nowMonoMs)
    }

    fun snapshot(nowMonoMs: Long): DualTripSnapshot = DualTripSnapshot(
        tripA = tripA.snapshot(nowMonoMs),
        tripB = tripB.snapshot(nowMonoMs),
        activeLeg = activeLeg
    )

    fun exportPersisted(nowMonoMs: Long, nowEpochMs: Long): Pair<PersistedTripState, PersistedTripState> {
        val safeNow = clampEpoch(nowEpochMs)
        val epochA = if (safeNow > 0L && (tripAHasUnstampedFix || (tripA.hasStarted && lastTripAUpdateEpochMs == 0L))) {
            safeNow
        } else {
            lastTripAUpdateEpochMs
        }
        val epochB = if (safeNow > 0L && (tripBHasUnstampedFix || (tripB.hasStarted && lastTripBUpdateEpochMs == 0L))) {
            safeNow
        } else {
            lastTripBUpdateEpochMs
        }
        return tripA.exportPersisted(nowMonoMs, epochA) to tripB.exportPersisted(nowMonoMs, epochB)
    }

    private fun clampEpoch(epochMs: Long): Long =
        epochMs.coerceIn(0L, PersistedTripState.MAX_PLAUSIBLE_EPOCH_MS)

    private fun saturatingEpochDiff(later: Long, earlier: Long): Long {
        if (later <= earlier) return 0L
        val diff = later - earlier
        return if (diff < 0L) Long.MAX_VALUE else diff
    }

    companion object {
        const val TRIP_A_AUTO_RESET_GAP_MS = 4L * 60L * 60L * 1000L
    }
}
