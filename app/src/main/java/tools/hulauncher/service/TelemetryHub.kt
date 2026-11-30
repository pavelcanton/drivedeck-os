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
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.SpeedAdaptiveZoom
import tools.hulauncher.domain.TripComputer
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
    val lastFixEpochMs: Long = 0L
)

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
    private val engineRunningProvider: () -> Boolean? = { null }
) {
    constructor(
        prefsStore: PrefsStore,
        engineRunningProvider: () -> Boolean? = { null }
    ) : this(
        initialLat = prefsStore.background.lastLat,
        initialLon = prefsStore.background.lastLon,
        initialLifetimeGpsKm = prefsStore.background.totalGpsDistanceKm,
        initialLifetimeEngineSec = prefsStore.background.totalEngineSeconds,
        onPersistLocation = { lat, lon -> prefsStore.recordTelemetrySnapshot(lat = lat, lon = lon) },
        onPersistLifetimeCounters = { km, sec ->
            prefsStore.recordTelemetrySnapshot(gpsDistanceKm = km, engineSeconds = sec)
        },
        engineRunningProvider = engineRunningProvider
    )

    private val lock = Any()
    private val persistLock = Any()
    private val locationPersistLock = Any()
    private val bearingFilter = BearingEmaFilter(alpha = 0.20, minSpeedKmh = 3.0)
    private val angleUnwrapper = AngleUnwrapper(0.0)
    private val speedZoom = SpeedAdaptiveZoom(initialZoom = 16)
    private val tripComputer = TripComputer()

    private val hasValidInitCoords = isValidCoordinate(initialLat, initialLon)
    private val safeInitialLat = if (hasValidInitCoords) initialLat else LauncherPrefs.DEFAULT_LAT_KEMEROVO
    private val safeInitialLon = if (hasValidInitCoords) initialLon else LauncherPrefs.DEFAULT_LON_KEMEROVO

    private var lastSavedLocMonoMs = Long.MIN_VALUE
    private var lastSavedLat = safeInitialLat
    private var lastSavedLon = safeInitialLon
    private var lastGpsFixMonoMs = Long.MIN_VALUE
    private var lastLiveFixMonoMs = Long.MIN_VALUE
    private var persistEpoch = 0L
    private var completedPersistEpoch = 0L
    private var locationPersistEpoch = 0L

    private var lifetimeGpsKm = if (initialLifetimeGpsKm.isFinite()) {
        initialLifetimeGpsKm.coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
    } else {
        0.0
    }
    private var lifetimeEngineSec = MaintenanceTracker.sanitizeEngineSeconds(initialLifetimeEngineSec)
    private var lastTripDistanceKm = 0.0
    private var lastRuntimeTickMonoMs = 0L
    private var runtimeRemainderMs = 0L
    private var lastPersistedLifetimeKm = lifetimeGpsKm
    private var lastPersistedEngineSec = lifetimeEngineSec

    private val _state = MutableStateFlow(
        TelemetryState(
            lat = safeInitialLat,
            lon = safeInitialLon,
            lifetimeGpsKm = lifetimeGpsKm,
            lifetimeEngineSec = lifetimeEngineSec
        )
    )
    val state: StateFlow<TelemetryState> = _state.asStateFlow()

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
    ) {
        if (!isValidCoordinate(lat, lon)) {
            return
        }
        val safeMonoMs = if (monotonicMs == Long.MIN_VALUE) Long.MIN_VALUE + 1L else monotonicMs

        // Cached fixes seed position for map/weather without corrupting trip or setting false live fix when stale
        if (isCached) {
            val shouldMarkFix = isCachedFresh
            synchronized(lock) {
                if (lastLiveFixMonoMs != Long.MIN_VALUE && (!shouldMarkFix || safeMonoMs < lastLiveFixMonoMs)) {
                    return
                }
                if (shouldMarkFix) {
                    lastLiveFixMonoMs = safeMonoMs
                    if (isGpsProvider) lastGpsFixMonoMs = safeMonoMs
                }
                _state.update {
                    it.copy(
                        lat = lat,
                        lon = lon,
                        accuracyMeters = sanitizeAccuracy(accuracyMeters, it.accuracyMeters),
                        hasFix = shouldMarkFix,
                        lastFixEpochMs = if (shouldMarkFix) epochMs else it.lastFixEpochMs
                    )
                }
            }
            return
        }

        // Guard: never let NETWORK_PROVIDER overwrite a fresh GPS fix (< 15s) with speed=0 or trigger false brake unlock
        if (!isGpsProvider) {
            val locPersistEpoch = synchronized(lock) {
                if (lastLiveFixMonoMs != Long.MIN_VALUE && safeMonoMs < lastLiveFixMonoMs) {
                    return
                }
                val gpsElapsed = elapsedSince(safeMonoMs, lastGpsFixMonoMs)
                if (lastGpsFixMonoMs != Long.MIN_VALUE && (gpsElapsed < 0L || gpsElapsed < GPS_PRECEDENCE_WINDOW_MS)) {
                    return
                }
                lastLiveFixMonoMs = safeMonoMs
                // GPS has been absent for >= GPS_PRECEDENCE_WINDOW_MS (15s): zero speed and allow auto-zoom
                // to decay cleanly toward stationary z17 once any manual zoom lock expires (never false brake-unlock).
                val newZoom = speedZoom.update(0.0, safeMonoMs, allowEmergencyUnlock = false)
                val manualLocked = speedZoom.isManualOverrideActive(safeMonoMs)
                val nextTrip = if (tripComputer.hasStarted) tripComputer.snapshot(safeMonoMs) else _state.value.trip
                _state.update {
                    it.copy(
                        lat = lat,
                        lon = lon,
                        speedKmh = 0.0,
                        accuracyMeters = sanitizeAccuracy(accuracyMeters, it.accuracyMeters),
                        hasFix = true,
                        autoZoom = newZoom,
                        manualZoomLocked = manualLocked,
                        trip = nextTrip,
                        lastFixEpochMs = epochMs
                    )
                }
                claimLocationPersistEpochLocked(lat, lon, safeMonoMs)
            }
            if (locPersistEpoch != null) {
                persistLocationSerialized(locPersistEpoch, lat, lon)
            }
            return
        }

        val speedKmh = if (hasSpeed && speedMetersPerSec.isFinite() && speedMetersPerSec > 0f) {
            (speedMetersPerSec * 3.6).coerceAtMost(320.0)
        } else {
            0.0
        }

        var lifetimeToPersist: Triple<Long, Double, Long>? = null
        val locPersistEpoch = synchronized(lock) {
            if ((lastGpsFixMonoMs != Long.MIN_VALUE && safeMonoMs < lastGpsFixMonoMs) ||
                (lastLiveFixMonoMs != Long.MIN_VALUE && safeMonoMs < lastLiveFixMonoMs)
            ) {
                return
            }
            lastGpsFixMonoMs = safeMonoMs
            lastLiveFixMonoMs = safeMonoMs
            advanceRuntimeLocked(safeMonoMs)
            val smoothedBearing = bearingFilter.update(
                rawBearingDeg = bearingDegRaw.toDouble(),
                speedKmh = speedKmh,
                hasBearing = hasBearing
            )
            val continuousBearing = angleUnwrapper.update(smoothedBearing)
            val newZoom = speedZoom.update(speedKmh, safeMonoMs)
            val manualLocked = speedZoom.isManualOverrideActive(safeMonoMs)
            val tripSnapshot = tripComputer.onLocationFix(
                lat = lat,
                lon = lon,
                speedKmh = speedKmh,
                accuracyMeters = accuracyMeters,
                nowMs = safeMonoMs
            )
            val deltaKm = (tripSnapshot.distanceKm - lastTripDistanceKm).coerceAtLeast(0.0)
            lastTripDistanceKm = tripSnapshot.distanceKm
            if (deltaKm > 0.0) {
                lifetimeGpsKm = (lifetimeGpsKm + deltaKm).coerceAtMost(MaintenanceConfig.MAX_ODOMETER_KM)
            }
            lifetimeToPersist = consumeLifetimePersistLocked()
            _state.update {
                it.copy(
                    lat = lat,
                    lon = lon,
                    speedKmh = speedKmh,
                    bearingDeg = smoothedBearing,
                    continuousBearingDeg = continuousBearing,
                    accuracyMeters = sanitizeAccuracy(accuracyMeters, it.accuracyMeters),
                    hasFix = true,
                    autoZoom = newZoom,
                    manualZoomLocked = manualLocked,
                    trip = tripSnapshot,
                    lifetimeGpsKm = lifetimeGpsKm,
                    lifetimeEngineSec = lifetimeEngineSec,
                    lastFixEpochMs = epochMs
                )
            }
            claimLocationPersistEpochLocked(lat, lon, safeMonoMs)
        }

        if (locPersistEpoch != null) {
            persistLocationSerialized(locPersistEpoch, lat, lon)
        }
        lifetimeToPersist?.let { (epoch, km, sec) -> persistLifetimeSerialized(epoch, km, sec) }
    }

    /**
     * Checks whether the live GNSS/location fix has gone stale (> 12s without updates, e.g. in a tunnel
     * or underground parking). Drives [SpeedAdaptiveZoom] continuously toward stationary zoom while stale,
     * zeroes displayed speed, clears `hasFix`, propagates `manualZoomLocked` expiry, and advances
     * ignition-on moto-hours cleanly.
     */
    fun checkSignalFreshness(monotonicMs: Long) {
        var lifetimeToPersist: Triple<Long, Double, Long>? = null
        synchronized(lock) {
            val runtimeAdvanced = advanceRuntimeLocked(monotonicMs)
            val cur = _state.value
            val stale = elapsedSince(monotonicMs, lastLiveFixMonoMs) > SIGNAL_LOSS_TIMEOUT_MS
            val gpsTimedOut = elapsedSince(monotonicMs, lastGpsFixMonoMs) > SIGNAL_LOSS_TIMEOUT_MS
            val gpsSpeedStale = gpsTimedOut && cur.speedKmh > 0.0
            val shouldDecayZoom = stale || gpsTimedOut
            val newZoom = if (shouldDecayZoom) {
                speedZoom.update(0.0, monotonicMs, allowEmergencyUnlock = false)
            } else {
                cur.autoZoom
            }
            val manualLocked = speedZoom.isManualOverrideActive(monotonicMs)
            val nextTrip = if (tripComputer.hasStarted) tripComputer.snapshot(monotonicMs) else cur.trip
            val tripChanged = nextTrip != cur.trip
            if (runtimeAdvanced) {
                lifetimeToPersist = consumeLifetimePersistLocked()
            }

            if (stale) {
                if (cur.hasFix || cur.speedKmh > 0.0 || cur.autoZoom != newZoom ||
                    cur.manualZoomLocked != manualLocked || tripChanged || runtimeAdvanced
                ) {
                    _state.update {
                        it.copy(
                            speedKmh = 0.0,
                            hasFix = false,
                            autoZoom = newZoom,
                            manualZoomLocked = manualLocked,
                            trip = nextTrip,
                            lifetimeEngineSec = lifetimeEngineSec
                        )
                    }
                }
            } else if (gpsSpeedStale || cur.autoZoom != newZoom ||
                cur.manualZoomLocked != manualLocked || tripChanged || runtimeAdvanced
            ) {
                _state.update {
                    it.copy(
                        speedKmh = if (gpsSpeedStale) 0.0 else it.speedKmh,
                        autoZoom = newZoom,
                        manualZoomLocked = manualLocked,
                        trip = nextTrip,
                        lifetimeEngineSec = lifetimeEngineSec
                    )
                }
            }
        }
        lifetimeToPersist?.let { (epoch, km, sec) -> persistLifetimeSerialized(epoch, km, sec) }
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

    private fun consumeLifetimePersistLocked(): Triple<Long, Double, Long>? {
        val kmChanged = abs(lifetimeGpsKm - lastPersistedLifetimeKm) >= LIFETIME_PERSIST_KM_STEP
        val secChanged = abs(lifetimeEngineSec - lastPersistedEngineSec) >= LIFETIME_PERSIST_SEC_STEP
        if (!kmChanged && !secChanged) return null
        val epoch = ++persistEpoch
        lastPersistedLifetimeKm = lifetimeGpsKm
        lastPersistedEngineSec = lifetimeEngineSec
        return Triple(epoch, lifetimeGpsKm, lifetimeEngineSec)
    }

    private fun persistLifetimeSerialized(expectedEpoch: Long, km: Double, sec: Long) {
        synchronized(persistLock) {
            val currentEpoch = synchronized(lock) { persistEpoch }
            if (expectedEpoch != currentEpoch) return
            onPersistLifetimeCounters(km, sec)
            synchronized(lock) {
                if (expectedEpoch > completedPersistEpoch) {
                    completedPersistEpoch = expectedEpoch
                }
            }
        }
    }

    /**
     * Synchronizes lifetime odometer/moto-hours: flushes any dirty remainder to persistence when called
     * with no arguments (blocking behind any in-flight persist barrier), or atomically restores sanitized
     * counters from a backup snapshot (advancing [persistEpoch] so no older in-flight GPS tick can overwrite).
     */
    fun syncLifetimeCounters(restoreGpsKm: Double? = null, restoreEngineSec: Long? = null) {
        if (restoreGpsKm != null || restoreEngineSec != null) {
            val restored = synchronized(lock) {
                val safeKm = if (restoreGpsKm != null && restoreGpsKm.isFinite()) {
                    restoreGpsKm.coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
                } else {
                    lifetimeGpsKm
                }
                val safeSec = restoreEngineSec?.let { MaintenanceTracker.sanitizeEngineSeconds(it) }
                    ?: lifetimeEngineSec
                val epoch = ++persistEpoch
                lifetimeGpsKm = safeKm
                lifetimeEngineSec = safeSec
                lastPersistedLifetimeKm = safeKm
                lastPersistedEngineSec = safeSec
                _state.update {
                    it.copy(
                        lifetimeGpsKm = safeKm,
                        lifetimeEngineSec = safeSec
                    )
                }
                Triple(epoch, safeKm, safeSec)
            }
            persistLifetimeSerialized(restored.first, restored.second, restored.third)
            return
        }
        val needsFlush = synchronized(lock) {
            lifetimeGpsKm != lastPersistedLifetimeKm ||
                lifetimeEngineSec != lastPersistedEngineSec ||
                persistEpoch != completedPersistEpoch
        }
        if (!needsFlush) return
        synchronized(persistLock) {
            val snapshot = synchronized(lock) {
                val dirty = lifetimeGpsKm != lastPersistedLifetimeKm ||
                    lifetimeEngineSec != lastPersistedEngineSec
                if (!dirty && persistEpoch == completedPersistEpoch) {
                    null
                } else {
                    val epoch = ++persistEpoch
                    lastPersistedLifetimeKm = lifetimeGpsKm
                    lastPersistedEngineSec = lifetimeEngineSec
                    Triple(epoch, lifetimeGpsKm, lifetimeEngineSec)
                }
            } ?: return
            val (epoch, km, sec) = snapshot
            onPersistLifetimeCounters(km, sec)
            synchronized(lock) {
                if (epoch > completedPersistEpoch) {
                    completedPersistEpoch = epoch
                }
            }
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

    fun onGnssUpdate(visible: Int, used: Int) {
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

    fun resetTrip(monotonicMs: Long) {
        synchronized(lock) {
            val snap = tripComputer.reset(monotonicMs)
            lastTripDistanceKm = 0.0
            _state.update { it.copy(trip = snap) }
        }
    }

    companion object {
        const val GPS_PRECEDENCE_WINDOW_MS = 15_000L
        const val SIGNAL_LOSS_TIMEOUT_MS = 12_000L
        const val MAX_RUNTIME_STEP_MS = 30_000L
        const val LIFETIME_PERSIST_KM_STEP = 0.5
        const val LIFETIME_PERSIST_SEC_STEP = 60L
        private const val SAVE_LOCATION_INTERVAL_MS = 30_000L
        private const val MIN_PERSIST_DEG_DELTA = 0.0005 // ~55m lat / ~32m lon at 55°N

        internal fun isValidCoordinate(lat: Double, lon: Double): Boolean =
            lat.isFinite() && lon.isFinite() &&
                lat in -85.05..85.05 && lon in -180.0..180.0 &&
                !(lat == 0.0 && lon == 0.0)
    }
}
