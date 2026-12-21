package tools.hulauncher.service

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.AngleUnwrapper
import tools.hulauncher.domain.BearingEmaFilter
import tools.hulauncher.domain.DualTripComputer
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SpeedAdaptiveZoom
import tools.hulauncher.domain.TripComputer
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.TripSnapshot
import kotlin.math.abs

@Immutable
data class TelemetryState(
    val lat: Double = LauncherPrefs.DEFAULT_LAT_KEMEROVO,
    val lon: Double = LauncherPrefs.DEFAULT_LON_KEMEROVO,
    val speedKmh: Double = 0.0,
    val bearingDeg: Double = 0.0,
    val continuousBearingDeg: Double = 0.0,
    val accuracyMeters: Float = 999f,
    val satellitesVisible: Int = 0,
    val satellitesUsed: Int = 0,
    val hasFix: Boolean = false,
    val autoZoom: Int = 16,
    val manualZoomLocked: Boolean = false,
    val trip: TripSnapshot = TripSnapshot(),
    val lifetimeGpsKm: Double = 0.0,
    val lifetimeEngineSec: Long = 0L,
    val canHeadlightsOn: Boolean? = null,
    val lastFixEpochMs: Long = 0L,
    val tripB: TripSnapshot = TripSnapshot(),
    val activeTripLeg: TripLegId = TripLegId.TRIP_A
) {
    val activeTrip: TripSnapshot
        get() = if (activeTripLeg == TripLegId.TRIP_A) trip else tripB
}

/**
 * Process-wide reactive telemetry hub owned by [tools.hulauncher.LacettiApp].
 * Fed by the single [TelemetryService] instance (no duplicate GPS/GNSS listeners).
 *
 * Accepts lightweight persistence callbacks so [TelemetryHub] is 100% unit-testable on the JVM.
 */
class TelemetryHub(
    initialLat: Double = LauncherPrefs.DEFAULT_LAT_KEMEROVO,
    initialLon: Double = LauncherPrefs.DEFAULT_LON_KEMEROVO,
    initialLifetimeGpsKm: Double = 0.0,
    initialLifetimeEngineSec: Long = 0L,
    private val onPersistLocation: (Double, Double) -> Unit = { _, _ -> },
    private val onPersistLifetimeCounters: (Double, Long) -> Unit = { _, _ -> },
    private val engineRunningProvider: () -> Boolean? = { null },
    initialTripAState: PersistedTripState = PersistedTripState(),
    initialTripBState: PersistedTripState = PersistedTripState(),
    initialActiveTripLeg: TripLegId = TripLegId.TRIP_A,
    private val onPersistTelemetryBatch: ((Double, Long, PersistedTripState, PersistedTripState, TripLegId) -> Unit)? = null,
    private val nowEpochMsProvider: () -> Long = { System.currentTimeMillis() },
    private val onTripAAutoReset: ((PersistedTripState) -> Unit)? = null
) {
    constructor(
        prefsStore: PrefsStore,
        engineRunningProvider: () -> Boolean? = { null },
        onTripAAutoReset: ((PersistedTripState) -> Unit)? = null
    ) : this(
        initialLat = prefsStore.background.lastLat,
        initialLon = prefsStore.background.lastLon,
        initialLifetimeGpsKm = prefsStore.background.totalGpsDistanceKm,
        initialLifetimeEngineSec = prefsStore.background.totalEngineSeconds,
        onPersistLocation = { lat, lon -> prefsStore.recordTelemetrySnapshot(lat = lat, lon = lon) },
        onPersistLifetimeCounters = { km, sec ->
            prefsStore.recordTelemetrySnapshot(gpsDistanceKm = km, engineSeconds = sec)
        },
        engineRunningProvider = engineRunningProvider,
        initialTripAState = prefsStore.background.tripAState,
        initialTripBState = prefsStore.background.tripBState,
        initialActiveTripLeg = prefsStore.background.activeTripLeg,
        onPersistTelemetryBatch = { km, sec, tripA, tripB, activeLeg ->
            prefsStore.recordTelemetrySnapshot(
                gpsDistanceKm = km,
                engineSeconds = sec,
                tripAState = tripA,
                tripBState = tripB,
                activeTripLeg = activeLeg
            )
        },
        onTripAAutoReset = onTripAAutoReset
    )

    private class LifetimePersistPayload(
        val epoch: Long,
        val km: Double,
        val sec: Long,
        val tripA: PersistedTripState,
        val tripB: PersistedTripState,
        val activeLeg: TripLegId
    )

    private class TripResetBackup(
        val tripA: PersistedTripState,
        val tripB: PersistedTripState,
        val activeLeg: TripLegId,
        val resetAtMonoMs: Long
    )

    private val lock = Any()
    private val persistLock = Any()
    private val locationPersistLock = Any()
    private val bearingFilter = BearingEmaFilter(alpha = 0.20, minSpeedKmh = 3.0)
    private val angleUnwrapper = AngleUnwrapper(0.0)
    private val speedZoom = SpeedAdaptiveZoom(initialZoom = 16)
    private val dualTrip = DualTripComputer()
    private val odometerTrip = TripComputer()

    private val hasValidInitCoords = isValidCoordinate(initialLat, initialLon)
    private val safeInitialLat = if (hasValidInitCoords) initialLat else LauncherPrefs.DEFAULT_LAT_KEMEROVO
    private val safeInitialLon = if (hasValidInitCoords) initialLon else LauncherPrefs.DEFAULT_LON_KEMEROVO

    private var lastSavedLocMonoMs = Long.MIN_VALUE
    private var lastSavedLat = safeInitialLat
    private var lastSavedLon = safeInitialLon
    private var lastGpsFixMonoMs = Long.MIN_VALUE
    private var lastLiveFixMonoMs = Long.MIN_VALUE
    private var lastObservedMonoMs = 0L
    private var lastObservedEpochMs = 0L
    private var persistEpoch = 0L
    private var completedPersistEpoch = 0L
    private var locationPersistEpoch = 0L
    private var tripStateDirty = false
    private var lastResetBackup: TripResetBackup? = null

    private var lifetimeGpsKm = if (initialLifetimeGpsKm.isFinite()) {
        initialLifetimeGpsKm.coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
    } else {
        0.0
    }
    private var lifetimeEngineSec = MaintenanceTracker.sanitizeEngineSeconds(initialLifetimeEngineSec)
    private var lastRuntimeTickMonoMs = 0L
    private var runtimeRemainderMs = 0L
    private var lastPersistedLifetimeKm = lifetimeGpsKm
    private var lastPersistedEngineSec = lifetimeEngineSec

    private val initialDualSnap = dualTrip.restore(
        tripAState = initialTripAState,
        tripBState = initialTripBState,
        nowMonoMs = 0L,
        nowEpochMs = nowEpochMsProvider().coerceAtLeast(0L),
        activeLeg = initialActiveTripLeg
    ).also {
        dualTrip.lastAutoResetTripA?.let { expired ->
            tripStateDirty = true
            runCatching { onTripAAutoReset?.invoke(expired) }
        }
    }

    private val _state = MutableStateFlow(
        TelemetryState(
            lat = safeInitialLat,
            lon = safeInitialLon,
            trip = initialDualSnap.tripA,
            lifetimeGpsKm = lifetimeGpsKm,
            lifetimeEngineSec = lifetimeEngineSec,
            tripB = initialDualSnap.tripB,
            activeTripLeg = initialDualSnap.activeLeg
        )
    )
    val state: StateFlow<TelemetryState> = _state.asStateFlow()

    /** Exact 1-second internal moto-hours counter (independent of 60s quantized idle StateFlow broadcasts). */
    fun currentLifetimeEngineSec(): Long = synchronized(lock) { lifetimeEngineSec }

    fun onLocationUpdate(
        lat: Double,
        lon: Double,
        speedMetersPerSec: Float,
        hasSpeed: Boolean,
        bearingDegRaw: Float,
        hasBearing: Boolean,
        accuracyMeters: Float,
        monotonicMs: Long,
        epochMs: Long,
        isGpsProvider: Boolean = true,
        isCached: Boolean = false,
        isCachedFresh: Boolean = false
    ): Boolean {
        if (!isValidCoordinate(lat, lon)) return false
        val safeMonoMs = if (monotonicMs == Long.MIN_VALUE) Long.MIN_VALUE + 1L else monotonicMs
        return when {
            isCached -> handleCachedLocation(lat, lon, accuracyMeters, safeMonoMs, epochMs, isGpsProvider, isCachedFresh)
            !isGpsProvider -> handleNetworkLocation(lat, lon, accuracyMeters, safeMonoMs, epochMs)
            else -> handleGpsLocation(
                lat, lon, speedMetersPerSec, hasSpeed, bearingDegRaw, hasBearing, accuracyMeters, safeMonoMs, epochMs
            )
        }
    }

    private fun isWithinGpsPrecedenceLocked(safeMonoMs: Long): Boolean =
        lastGpsFixMonoMs != Long.MIN_VALUE && elapsedSince(safeMonoMs, lastGpsFixMonoMs) < GPS_PRECEDENCE_WINDOW_MS

    private fun handleCachedLocation(
        lat: Double, lon: Double, accuracyMeters: Float, safeMonoMs: Long,
        epochMs: Long, isGpsProvider: Boolean, isCachedFresh: Boolean
    ): Boolean {
        synchronized(lock) {
            if (lastLiveFixMonoMs != Long.MIN_VALUE && (!isCachedFresh || safeMonoMs <= lastLiveFixMonoMs)) return false
            if (!isGpsProvider && isWithinGpsPrecedenceLocked(safeMonoMs)) return false
            if (isCachedFresh) {
                lastLiveFixMonoMs = safeMonoMs
            }
            _state.update {
                val safeEpoch = if (isCachedFresh) sanitizeFixEpochMs(epochMs, it.lastFixEpochMs) else it.lastFixEpochMs
                it.copy(
                    lat = lat,
                    lon = lon,
                    speedKmh = 0.0,
                    accuracyMeters = sanitizeAccuracy(accuracyMeters, it.accuracyMeters),
                    hasFix = isCachedFresh,
                    lastFixEpochMs = safeEpoch
                )
            }
            return true
        }
    }

    private fun handleNetworkLocation(
        lat: Double, lon: Double, accuracyMeters: Float, safeMonoMs: Long, epochMs: Long
    ): Boolean {
        val locPersistEpoch = synchronized(lock) {
            if (lastLiveFixMonoMs != Long.MIN_VALUE && safeMonoMs < lastLiveFixMonoMs) return false
            if (isWithinGpsPrecedenceLocked(safeMonoMs)) return false
            lastLiveFixMonoMs = safeMonoMs
            val newZoom = speedZoom.update(0.0, safeMonoMs, allowEmergencyUnlock = false)
            val manualLocked = speedZoom.isManualOverrideActive(safeMonoMs)
            val nextDual = if (dualTrip.hasStarted) dualTrip.snapshot(safeMonoMs) else null
            _state.update {
                it.copy(
                    lat = lat, lon = lon, speedKmh = 0.0,
                    accuracyMeters = sanitizeAccuracy(accuracyMeters, it.accuracyMeters),
                    hasFix = true, autoZoom = newZoom, manualZoomLocked = manualLocked,
                    trip = nextDual?.tripA ?: it.trip, tripB = nextDual?.tripB ?: it.tripB,
                    lastFixEpochMs = sanitizeFixEpochMs(epochMs, it.lastFixEpochMs)
                )
            }
            claimLocationPersistEpochLocked(lat, lon, safeMonoMs)
        }
        if (locPersistEpoch != null) persistLocationSerialized(locPersistEpoch, lat, lon)
        return true
    }

    private fun handleGpsLocation(
        lat: Double, lon: Double, speedMetersPerSec: Float, hasSpeed: Boolean,
        bearingDegRaw: Float, hasBearing: Boolean, accuracyMeters: Float, safeMonoMs: Long, epochMs: Long
    ): Boolean {
        val speedKmh = if (hasSpeed && speedMetersPerSec.isFinite() && speedMetersPerSec > 0f) {
            (speedMetersPerSec * 3.6).coerceAtMost(320.0)
        } else 0.0
        var lifetimeToPersist: LifetimePersistPayload? = null
        var autoResetTripA: PersistedTripState? = null
        val locPersistEpoch = synchronized(lock) {
            if ((lastGpsFixMonoMs != Long.MIN_VALUE && safeMonoMs < lastGpsFixMonoMs) ||
                (lastLiveFixMonoMs != Long.MIN_VALUE && safeMonoMs < lastLiveFixMonoMs)
            ) return false
            val (payload, expired) = applyGpsFixLocked(
                lat, lon, speedKmh, bearingDegRaw, hasBearing, accuracyMeters, safeMonoMs, epochMs
            )
            lifetimeToPersist = payload
            autoResetTripA = expired
            claimLocationPersistEpochLocked(lat, lon, safeMonoMs)
        }
        if (locPersistEpoch != null) persistLocationSerialized(locPersistEpoch, lat, lon)
        lifetimeToPersist?.let(::persistLifetimeSerialized)
        autoResetTripA?.let { expired -> runCatching { onTripAAutoReset?.invoke(expired) } }
        return true
    }

    private fun applyGpsFixLocked(
        lat: Double, lon: Double, speedKmh: Double, bearingDegRaw: Float,
        hasBearing: Boolean, accuracyMeters: Float, safeMonoMs: Long, epochMs: Long
    ): Pair<LifetimePersistPayload?, PersistedTripState?> {
        lastGpsFixMonoMs = safeMonoMs
        lastLiveFixMonoMs = safeMonoMs
        lastObservedMonoMs = maxOf(lastObservedMonoMs, safeMonoMs)
        val safeEpoch = sanitizeFixEpochMs(epochMs, maxOf(_state.value.lastFixEpochMs, lastObservedEpochMs))
        if (safeEpoch > 0L) lastObservedEpochMs = safeEpoch
        advanceRuntimeLocked(safeMonoMs)
        val smoothedBearing = bearingFilter.update(bearingDegRaw.toDouble(), speedKmh, hasBearing)
        val continuousBearing = angleUnwrapper.update(smoothedBearing)
        val newZoom = speedZoom.update(speedKmh, safeMonoMs)
        val manualLocked = speedZoom.isManualOverrideActive(safeMonoMs)
        val prevOdoKm = odometerTrip.snapshot(safeMonoMs).distanceKm
        val odoSnap = odometerTrip.onLocationFix(lat, lon, speedKmh, accuracyMeters, safeMonoMs)
        val dualSnap = dualTrip.onLocationFix(lat, lon, speedKmh, accuracyMeters, safeMonoMs, safeEpoch)
        val expiredTripA = dualTrip.lastAutoResetTripA
        val autoResetTriggered = expiredTripA != null
        val deltaKm = (odoSnap.distanceKm - prevOdoKm).coerceAtLeast(0.0)
        if (deltaKm > 0.0) {
            lifetimeGpsKm = (lifetimeGpsKm + deltaKm).coerceAtMost(MaintenanceConfig.MAX_ODOMETER_KM)
            tripStateDirty = true
        }
        if (autoResetTriggered) {
            tripStateDirty = true
        }
        _state.update {
            it.copy(
                lat = lat, lon = lon, speedKmh = speedKmh, bearingDeg = smoothedBearing,
                continuousBearingDeg = continuousBearing,
                accuracyMeters = sanitizeAccuracy(accuracyMeters, it.accuracyMeters),
                hasFix = true, autoZoom = newZoom, manualZoomLocked = manualLocked,
                trip = dualSnap.tripA, tripB = dualSnap.tripB, activeTripLeg = dualSnap.activeLeg,
                lifetimeGpsKm = lifetimeGpsKm, lifetimeEngineSec = lifetimeEngineSec, lastFixEpochMs = safeEpoch
            )
        }
        return consumeLifetimePersistLocked(force = autoResetTriggered) to expiredTripA
    }

    fun checkSignalFreshness(monotonicMs: Long) {
        val lifetimeToPersist = synchronized(lock) { checkSignalFreshnessLocked(monotonicMs) }
        lifetimeToPersist?.let(::persistLifetimeSerialized)
    }

    private fun checkSignalFreshnessLocked(monotonicMs: Long): LifetimePersistPayload? {
        lastObservedMonoMs = maxOf(lastObservedMonoMs, monotonicMs)
        val runtimeAdvanced = advanceRuntimeLocked(monotonicMs)
        val cur = _state.value
        val stale = elapsedSince(monotonicMs, lastLiveFixMonoMs) > SIGNAL_LOSS_TIMEOUT_MS
        val gpsTimedOut = elapsedSince(monotonicMs, lastGpsFixMonoMs) > SIGNAL_LOSS_TIMEOUT_MS
        val gpsSpeedStale = gpsTimedOut && cur.speedKmh > 0.0
        val satsStale = (stale || gpsTimedOut) && (cur.satellitesVisible != 0 || cur.satellitesUsed != 0)
        val newZoom = if (stale || gpsTimedOut) speedZoom.update(0.0, monotonicMs, allowEmergencyUnlock = false) else cur.autoZoom
        val manualLocked = speedZoom.isManualOverrideActive(monotonicMs)
        val nextDual = if (dualTrip.hasStarted) dualTrip.snapshot(monotonicMs) else null
        val nextTripA = nextDual?.tripA ?: cur.trip
        val nextTripB = nextDual?.tripB ?: cur.tripB
        val engineMinuteChanged = (lifetimeEngineSec / LIFETIME_EMIT_QUANTUM_SEC) != (cur.lifetimeEngineSec / LIFETIME_EMIT_QUANTUM_SEC)
        val changed = cur.autoZoom != newZoom || cur.manualZoomLocked != manualLocked ||
            nextTripA != cur.trip || nextTripB != cur.tripB || engineMinuteChanged
        if (stale && (cur.hasFix || cur.speedKmh > 0.0 || satsStale || changed)) {
            _state.update {
                it.copy(
                    speedKmh = 0.0, hasFix = false, satellitesVisible = 0, satellitesUsed = 0,
                    autoZoom = newZoom, manualZoomLocked = manualLocked,
                    trip = nextTripA, tripB = nextTripB, lifetimeEngineSec = lifetimeEngineSec
                )
            }
        } else if (!stale && (gpsSpeedStale || satsStale || changed)) {
            _state.update {
                it.copy(
                    speedKmh = if (gpsSpeedStale) 0.0 else it.speedKmh,
                    satellitesVisible = if (satsStale) 0 else it.satellitesVisible,
                    satellitesUsed = if (satsStale) 0 else it.satellitesUsed,
                    autoZoom = newZoom, manualZoomLocked = manualLocked,
                    trip = nextTripA, tripB = nextTripB, lifetimeEngineSec = lifetimeEngineSec
                )
            }
        }
        return if (runtimeAdvanced) consumeLifetimePersistLocked() else null
    }

    private fun advanceRuntimeLocked(monotonicMs: Long): Boolean {
        if (monotonicMs <= 0L) return false
        val prev = lastRuntimeTickMonoMs
        if (prev <= 0L) {
            lastRuntimeTickMonoMs = monotonicMs
            return false
        }
        // Ignore out-of-order / backward timestamps without shifting baseline backward
        if (monotonicMs < prev) return false
        lastRuntimeTickMonoMs = monotonicMs
        if (runCatching { engineRunningProvider() }.getOrNull() == false) return false
        val dt = monotonicMs - prev
        if (dt !in 1L..MAX_RUNTIME_STEP_MS) return false
        runtimeRemainderMs += dt
        val wholeSec = runtimeRemainderMs / 1_000L
        if (wholeSec <= 0L) return false
        runtimeRemainderMs -= wholeSec * 1_000L
        val nextSec = MaintenanceTracker.sanitizeEngineSeconds(
            (lifetimeEngineSec + wholeSec).coerceAtLeast(lifetimeEngineSec)
        )
        if (nextSec == lifetimeEngineSec) return false
        lifetimeEngineSec = nextSec
        return true
    }

    private fun buildPersistPayloadLocked(epoch: Long): LifetimePersistPayload {
        val (tripA, tripB) = dualTrip.exportPersisted(lastObservedMonoMs, lastObservedEpochMs)
        val activeLeg = _state.value.activeTripLeg
        tripStateDirty = false
        return LifetimePersistPayload(epoch, lifetimeGpsKm, lifetimeEngineSec, tripA, tripB, activeLeg)
    }

    private fun consumeLifetimePersistLocked(force: Boolean = false): LifetimePersistPayload? {
        val kmChanged = abs(lifetimeGpsKm - lastPersistedLifetimeKm) >= LIFETIME_PERSIST_KM_STEP
        val secChanged = abs(lifetimeEngineSec - lastPersistedEngineSec) >= LIFETIME_PERSIST_SEC_STEP
        if (!force && !kmChanged && !secChanged) return null
        val epoch = ++persistEpoch
        lastPersistedLifetimeKm = lifetimeGpsKm
        lastPersistedEngineSec = lifetimeEngineSec
        return buildPersistPayloadLocked(epoch)
    }

    private fun persistLifetimeSerialized(payload: LifetimePersistPayload) {
        synchronized(persistLock) {
            val currentEpoch = synchronized(lock) { persistEpoch }
            if (payload.epoch != currentEpoch) return
            val batch = onPersistTelemetryBatch
            if (batch != null) {
                batch(payload.km, payload.sec, payload.tripA, payload.tripB, payload.activeLeg)
            } else {
                onPersistLifetimeCounters(payload.km, payload.sec)
            }
            synchronized(lock) {
                if (payload.epoch > completedPersistEpoch) {
                    completedPersistEpoch = payload.epoch
                }
            }
        }
    }

    /**
     * Synchronizes lifetime odometer/moto-hours and Dual Trip A/B: flushes any dirty remainder to
     * persistence when called with no arguments, or atomically restores sanitized counters/trips
     * from a backup snapshot (advancing [persistEpoch] so no older in-flight GPS tick can overwrite).
     */
    fun syncLifetimeCounters(
        restoreGpsKm: Double? = null,
        restoreEngineSec: Long? = null,
        restoreTripA: PersistedTripState? = null,
        restoreTripB: PersistedTripState? = null,
        restoreActiveTripLeg: TripLegId? = null
    ) {
        if (restoreGpsKm != null || restoreEngineSec != null ||
            restoreTripA != null || restoreTripB != null || restoreActiveTripLeg != null
        ) {
            restoreLifetimeCounters(restoreGpsKm, restoreEngineSec, restoreTripA, restoreTripB, restoreActiveTripLeg)
        } else {
            flushDirtyLifetimeCounters()
        }
    }

    private fun restoreLifetimeCounters(
        restoreGpsKm: Double?,
        restoreEngineSec: Long?,
        restoreTripA: PersistedTripState?,
        restoreTripB: PersistedTripState?,
        restoreActiveTripLeg: TripLegId?
    ) {
        val payload = synchronized(lock) {
            val safeKm = if (restoreGpsKm != null && restoreGpsKm.isFinite()) {
                restoreGpsKm.coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
            } else lifetimeGpsKm
            val safeSec = restoreEngineSec?.let(MaintenanceTracker::sanitizeEngineSeconds) ?: lifetimeEngineSec
            val epoch = ++persistEpoch
            lifetimeGpsKm = safeKm; lifetimeEngineSec = safeSec
            lastPersistedLifetimeKm = safeKm; lastPersistedEngineSec = safeSec
            lastResetBackup = null
            runtimeRemainderMs = 0L
            lastRuntimeTickMonoMs = if (lastObservedMonoMs > 0L) lastObservedMonoMs else 0L
            val dualSnap = if (restoreTripA != null || restoreTripB != null || restoreActiveTripLeg != null) {
                val (curA, curB) = dualTrip.exportPersisted(lastObservedMonoMs, lastObservedEpochMs)
                dualTrip.restore(
                    tripAState = restoreTripA ?: curA,
                    tripBState = restoreTripB ?: curB,
                    nowMonoMs = lastObservedMonoMs,
                    nowEpochMs = nowEpochMsProvider().coerceAtLeast(0L),
                    activeLeg = restoreActiveTripLeg ?: _state.value.activeTripLeg,
                    skipAutoReset = true
                )
            } else null
            _state.update {
                it.copy(
                    lifetimeGpsKm = safeKm,
                    lifetimeEngineSec = safeSec,
                    trip = dualSnap?.tripA ?: it.trip,
                    tripB = dualSnap?.tripB ?: it.tripB,
                    activeTripLeg = dualSnap?.activeLeg ?: it.activeTripLeg
                )
            }
            buildPersistPayloadLocked(epoch)
        }
        persistLifetimeSerialized(payload)
    }

    private fun flushDirtyLifetimeCounters() {
        val needsFlush = synchronized(lock) {
            if (_state.value.lifetimeEngineSec != lifetimeEngineSec) {
                _state.update { it.copy(lifetimeEngineSec = lifetimeEngineSec) }
            }
            lifetimeGpsKm != lastPersistedLifetimeKm ||
                lifetimeEngineSec != lastPersistedEngineSec ||
                tripStateDirty ||
                persistEpoch != completedPersistEpoch
        }
        if (!needsFlush) return
        synchronized(persistLock) {
            val payload = synchronized(lock) {
                val dirty = lifetimeGpsKm != lastPersistedLifetimeKm ||
                    lifetimeEngineSec != lastPersistedEngineSec ||
                    tripStateDirty
                if (!dirty && persistEpoch == completedPersistEpoch) null else {
                    val epoch = ++persistEpoch
                    lastPersistedLifetimeKm = lifetimeGpsKm; lastPersistedEngineSec = lifetimeEngineSec
                    if (_state.value.lifetimeEngineSec != lifetimeEngineSec) {
                        _state.update { it.copy(lifetimeEngineSec = lifetimeEngineSec) }
                    }
                    buildPersistPayloadLocked(epoch)
                }
            } ?: return
            val batch = onPersistTelemetryBatch
            if (batch != null) {
                batch(payload.km, payload.sec, payload.tripA, payload.tripB, payload.activeLeg)
            } else {
                onPersistLifetimeCounters(payload.km, payload.sec)
            }
            synchronized(lock) { if (payload.epoch > completedPersistEpoch) completedPersistEpoch = payload.epoch }
        }
    }

    private fun claimLocationPersistEpochLocked(lat: Double, lon: Double, monotonicMs: Long): Long? {
        val movedEnough = abs(lat - lastSavedLat) > MIN_PERSIST_DEG_DELTA ||
            abs(lon - lastSavedLon) > MIN_PERSIST_DEG_DELTA
        val intervalElapsed = lastSavedLocMonoMs == Long.MIN_VALUE ||
            elapsedSince(monotonicMs, lastSavedLocMonoMs) >= SAVE_LOCATION_INTERVAL_MS
        if (movedEnough && intervalElapsed) {
            lastSavedLocMonoMs = monotonicMs
            lastSavedLat = lat
            lastSavedLon = lon
            return ++locationPersistEpoch
        }
        return null
    }

    private fun persistLocationSerialized(expectedEpoch: Long, lat: Double, lon: Double) {
        synchronized(locationPersistLock) {
            val currentEpoch = synchronized(lock) { locationPersistEpoch }
            if (expectedEpoch != currentEpoch) return
            onPersistLocation(lat, lon)
        }
    }

    private fun elapsedSince(nowMs: Long, prevMs: Long): Long {
        if (prevMs == Long.MIN_VALUE || nowMs < prevMs) return -1L
        val d = nowMs - prevMs
        return if (d < 0L) Long.MAX_VALUE else d
    }

    private fun sanitizeAccuracy(accuracyMeters: Float, fallback: Float): Float =
        if (accuracyMeters.isFinite() && accuracyMeters >= 0f) {
            if (accuracyMeters == 0f) 0f else accuracyMeters
        } else {
            fallback
        }

    private fun sanitizeFixEpochMs(rawEpochMs: Long, prevEpochMs: Long): Long {
        val safePrev = prevEpochMs.coerceIn(0L, PersistedTripState.MAX_PLAUSIBLE_EPOCH_MS)
        if (rawEpochMs <= 0L) return safePrev
        val clamped = rawEpochMs.coerceAtMost(PersistedTripState.MAX_PLAUSIBLE_EPOCH_MS)
        return maxOf(clamped, safePrev)
    }

    fun onGnssUpdate(visible: Int, used: Int) {
        synchronized(lock) {
            val v = visible.coerceAtLeast(0)
            val u = used.coerceAtLeast(0)
            val cur = _state.value
            if (cur.satellitesVisible == v && cur.satellitesUsed == u) return
            _state.update {
                it.copy(
                    satellitesVisible = v,
                    satellitesUsed = u
                )
            }
        }
    }

    fun onManualZoom(newZoom: Int, monotonicMs: Long): Int {
        return synchronized(lock) {
            val speed = _state.value.speedKmh
            val applied = speedZoom.onManualZoom(newZoom, speed, monotonicMs)
            _state.update {
                it.copy(autoZoom = applied, manualZoomLocked = true)
            }
            applied
        }
    }

    fun onCanHeadlightsChanged(isNight: Boolean?) {
        _state.update { it.copy(canHeadlightsOn = isNight) }
    }

    fun selectTripLeg(leg: TripLegId) {
        val payload = synchronized(lock) {
            dualTrip.selectLeg(leg)
            tripStateDirty = true
            _state.update { it.copy(activeTripLeg = leg) }
            claimImmediatePersistPayloadLocked()
        }
        persistLifetimeSerialized(payload)
    }

    fun toggleTripLeg(): TripLegId {
        val (next, payload) = synchronized(lock) {
            val leg = dualTrip.toggleActiveLeg()
            tripStateDirty = true
            _state.update { it.copy(activeTripLeg = leg) }
            leg to claimImmediatePersistPayloadLocked()
        }
        persistLifetimeSerialized(payload)
        return next
    }

    fun resetTrip(monotonicMs: Long) {
        val payload = synchronized(lock) {
            resetTripLocked(monotonicMs, _state.value.activeTripLeg)
        }
        persistLifetimeSerialized(payload)
    }

    fun resetTrip(monotonicMs: Long, leg: TripLegId) {
        val payload = synchronized(lock) {
            resetTripLocked(monotonicMs, leg)
        }
        persistLifetimeSerialized(payload)
    }

    private fun claimImmediatePersistPayloadLocked(): LifetimePersistPayload {
        val epoch = ++persistEpoch
        lastPersistedLifetimeKm = lifetimeGpsKm
        lastPersistedEngineSec = lifetimeEngineSec
        return buildPersistPayloadLocked(epoch)
    }

    private fun resetTripLocked(monotonicMs: Long, leg: TripLegId): LifetimePersistPayload {
        lastObservedMonoMs = maxOf(lastObservedMonoMs, monotonicMs)
        val (prevA, prevB) = dualTrip.exportPersisted(lastObservedMonoMs, lastObservedEpochMs)
        lastResetBackup = TripResetBackup(prevA, prevB, _state.value.activeTripLeg, monotonicMs)
        val nowEpoch = nowEpochMsProvider().coerceAtLeast(0L)
        val snap = dualTrip.resetLeg(leg, monotonicMs, nowEpoch)
        tripStateDirty = true
        _state.update { it.copy(trip = snap.tripA, tripB = snap.tripB, activeTripLeg = snap.activeLeg) }
        return claimImmediatePersistPayloadLocked()
    }

    fun undoLastResetTrip(monotonicMs: Long = Long.MIN_VALUE, maxAgeMs: Long = TRIP_UNDO_WINDOW_MS): Boolean {
        val payload = synchronized(lock) {
            val resolvedMono = if (monotonicMs == Long.MIN_VALUE) lastObservedMonoMs else monotonicMs
            val backup = lastResetBackup ?: return false
            val age = elapsedSince(resolvedMono, backup.resetAtMonoMs)
            val safeMaxAge = maxAgeMs.coerceAtLeast(1L)
            if (age < 0L) return false
            if (age >= safeMaxAge) {
                lastResetBackup = null
                return false
            }
            lastResetBackup = null
            lastObservedMonoMs = maxOf(lastObservedMonoMs, resolvedMono)
            val dualSnap = dualTrip.restore(
                tripAState = backup.tripA,
                tripBState = backup.tripB,
                nowMonoMs = lastObservedMonoMs,
                nowEpochMs = nowEpochMsProvider().coerceAtLeast(0L),
                activeLeg = backup.activeLeg,
                skipAutoReset = true
            )
            tripStateDirty = true
            _state.update {
                it.copy(trip = dualSnap.tripA, tripB = dualSnap.tripB, activeTripLeg = dualSnap.activeLeg)
            }
            claimImmediatePersistPayloadLocked()
        }
        persistLifetimeSerialized(payload)
        return true
    }

    companion object {
        const val GPS_PRECEDENCE_WINDOW_MS = 15_000L
        const val SIGNAL_LOSS_TIMEOUT_MS = 12_000L
        const val MAX_RUNTIME_STEP_MS = 30_000L
        const val TRIP_UNDO_WINDOW_MS = 6_000L
        const val LIFETIME_PERSIST_KM_STEP = 0.5
        const val LIFETIME_PERSIST_SEC_STEP = 60L
        private const val LIFETIME_EMIT_QUANTUM_SEC = 60L
        private const val SAVE_LOCATION_INTERVAL_MS = 30_000L
        private const val MIN_PERSIST_DEG_DELTA = 0.0005 // ~55m lat / ~32m lon at 55°N

        internal fun isValidCoordinate(lat: Double, lon: Double): Boolean =
            lat.isFinite() && lon.isFinite() &&
                lat in -85.05..85.05 && lon in -180.0..180.0 &&
                !(lat == 0.0 && lon == 0.0)
    }
}
