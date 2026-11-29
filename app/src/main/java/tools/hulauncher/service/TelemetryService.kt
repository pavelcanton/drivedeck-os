package tools.hulauncher.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat

internal data class ProviderSubscriptionResult(
    val subscribedAny: Boolean,
    val subscribedGps: Boolean
)

/**
 * Pure JVM-testable lifecycle coordinator backing [TelemetryService].
 * Enforces Android 8-10 foreground-service delivery on every [onStartCommand],
 * one-time notification channel creation, `stopSelf(startId)` when permissions are absent,
 * COARSE->FINE upgrade rebinding, and retry of failed GPS/GNSS subscriptions.
 */
internal class TelemetryServiceLifecycle(
    private val createNotificationChannel: () -> Boolean,
    private val postForegroundNotification: () -> Unit,
    private val removeForegroundNotification: () -> Unit,
    private val hasFinePermission: () -> Boolean,
    private val hasCoarsePermission: () -> Boolean,
    private val registerLocationProviders: (hasFine: Boolean, forceRebind: Boolean) -> ProviderSubscriptionResult,
    private val registerGnssCallback: () -> Boolean,
    private val stopSelfWithId: (Int) -> Unit,
    private val startWatchdog: () -> Unit,
    private val stopWatchdog: () -> Unit,
    private val unregisterSensors: () -> Unit
) {
    var channelCreated: Boolean = false
        private set
    var isListening: Boolean = false
        private set
    var listeningWithFine: Boolean = false
        private set
    var gnssRegistered: Boolean = false
        private set

    fun onCreate() {
        ensureForeground()
        syncSensors(forceRebind = false)
        startWatchdog()
    }

    /**
     * Returns `true` for `START_STICKY`, or `false` for `START_NOT_STICKY` when permissions are absent.
     */
    fun onStartCommand(startId: Int): Boolean {
        // Android 8-10 requires calling startForeground() on every startForegroundService() delivery
        ensureForeground()
        val hasFine = hasFinePermission()
        val hasCoarse = hasCoarsePermission()
        if (!hasFine && !hasCoarse) {
            stopSelfWithId(startId)
            return false
        }
        if (!isListening || (hasFine && !listeningWithFine)) {
            syncSensors(forceRebind = isListening)
        } else if (hasFine && !gnssRegistered) {
            if (registerGnssCallback()) {
                gnssRegistered = true
            }
        }
        return true
    }

    fun onProviderEnabled() {
        syncSensors(forceRebind = true)
    }

    fun onDestroy() {
        stopWatchdog()
        unregisterSensors()
        gnssRegistered = false
        isListening = false
        listeningWithFine = false
        channelCreated = false
        removeForegroundNotification()
    }

    private fun ensureForeground() {
        if (!channelCreated && createNotificationChannel()) {
            channelCreated = true
        }
        postForegroundNotification()
    }

    private fun syncSensors(forceRebind: Boolean) {
        val hasFine = hasFinePermission()
        val hasCoarse = hasCoarsePermission()
        if (!hasFine && !hasCoarse) return

        val result = registerLocationProviders(hasFine, forceRebind)
        if (hasFine && !gnssRegistered) {
            if (registerGnssCallback()) {
                gnssRegistered = true
            }
        }
        isListening = result.subscribedAny
        listeningWithFine = hasFine && result.subscribedGps
    }
}

/**
 * Single foreground owner of [LocationManager] and [GnssStatus.Callback].
 * Eliminates the legacy duplicate GPS/GNSS subscriptions between Activity and Service.
 */
class TelemetryService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var locationManager: LocationManager? = null
    private var gnssCallback: GnssStatus.Callback? = null
    private var telemetryThread: HandlerThread? = null
    @Volatile
    private var telemetryHandler: Handler? = null
    @Volatile
    private var destroyed: Boolean = false

    private val freshnessWatchdog = object : Runnable {
        override fun run() {
            if (destroyed) return
            val hub = ServiceHost.from(this@TelemetryService)?.telemetryHub
            runCatching {
                hub?.checkSignalFreshness(SystemClock.elapsedRealtime())
            }
            if (!destroyed) {
                val cur = hub?.state?.value
                val idle = cur != null && !cur.hasFix && cur.speedKmh == 0.0 && !cur.manualZoomLocked && cur.trip.elapsedMs == 0L
                val nextDelay = if (idle) IDLE_FRESHNESS_CHECK_INTERVAL_MS else FRESHNESS_CHECK_INTERVAL_MS
                telemetryHandler?.postDelayed(this, nextDelay)
            }
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            dispatchLocation(location, isCached = false)
        }

        @Deprecated("Deprecated in Android Q")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

        override fun onProviderEnabled(provider: String) {
            // Marshal lifecycle rebind back to main thread so TelemetryServiceLifecycle remains strictly single-threaded
            mainHandler.post {
                if (!destroyed) {
                    lifecycle.onProviderEnabled()
                    syncRunningFlags(active = runningSnapshot.isRunning)
                }
            }
        }

        override fun onProviderDisabled(provider: String) = Unit
    }

    private val lifecycle = TelemetryServiceLifecycle(
        createNotificationChannel = ::createNotificationChannelSafe,
        postForegroundNotification = ::postForegroundNotificationSafe,
        removeForegroundNotification = ::removeForegroundNotificationSafe,
        hasFinePermission = { hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) },
        hasCoarsePermission = { hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION) },
        registerLocationProviders = ::registerLocationProvidersSafe,
        registerGnssCallback = ::registerGnssCallbackSafe,
        stopSelfWithId = { startId -> stopSelf(startId) },
        startWatchdog = { telemetryHandler?.postDelayed(freshnessWatchdog, FRESHNESS_CHECK_INTERVAL_MS) },
        stopWatchdog = { telemetryHandler?.removeCallbacks(freshnessWatchdog) },
        unregisterSensors = ::unregisterSensorsSafe
    )

    override fun onCreate() {
        super.onCreate()
        runningSnapshot = RunningSnapshot(isRunning = true)
        val thread = HandlerThread("LacettiTelemetry").apply { start() }
        telemetryThread = thread
        telemetryHandler = Handler(thread.looper)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        lifecycle.onCreate()
        syncRunningFlags(active = true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val staySticky = lifecycle.onStartCommand(startId)
        syncRunningFlags(active = staySticky)
        return if (staySticky) START_STICKY else START_NOT_STICKY
    }

    private fun syncRunningFlags(active: Boolean = true) {
        runningSnapshot = RunningSnapshot(
            isRunning = active,
            isListeningAny = active && lifecycle.isListening,
            isListeningWithFine = active && lifecycle.listeningWithFine,
            isGnssRegistered = active && lifecycle.gnssRegistered
        )
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun createNotificationChannelSafe(): Boolean {
        val host = ServiceHost.from(this) ?: return false
        return try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            val channel = NotificationChannel(
                CHANNEL_ID,
                host.notifChannelName,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to create notification channel: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun postForegroundNotificationSafe() {
        val host = ServiceHost.from(this) ?: return
        try {
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(host.notifAppName)
                .setContentText(host.notifGpsText)
                .setSmallIcon(host.notifSmallIconRes)
                .setOngoing(true)
                .build()

            startForeground(NOTIF_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to enter foreground: ${e.javaClass.simpleName}")
        }
    }

    private fun removeForegroundNotificationSafe() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun registerLocationProvidersSafe(
        hasFine: Boolean,
        forceRebind: Boolean
    ): ProviderSubscriptionResult {
        val lm = locationManager ?: return ProviderSubscriptionResult(subscribedAny = false, subscribedGps = false)
        return try {
            if (forceRebind) {
                runCatching { lm.removeUpdates(locationListener) }
            }

            val providers = runCatching { lm.allProviders }.getOrDefault(emptyList())

            // Seed with best cached fix so map and weather center immediately; only mark hasFix if fresh (<= 60s)
            if (!forceRebind) {
                val cachedGps = if (hasFine) {
                    runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
                } else {
                    null
                }
                val cachedNet = runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
                val candidates = listOfNotNull(cachedGps, cachedNet)
                    .filter { TelemetryHub.isValidCoordinate(it.latitude, it.longitude) }
                val monotonicCandidates = candidates.filter { it.elapsedRealtimeNanos > 0L }
                val bestCached = if (monotonicCandidates.isNotEmpty()) {
                    monotonicCandidates.maxByOrNull { it.elapsedRealtimeNanos }
                } else {
                    candidates.maxByOrNull { it.time }
                }
                if (bestCached != null) {
                    dispatchLocation(bestCached, isCached = true)
                }
            }

            var subscribedAny = false
            var subscribedGps = false

            // Subscribe using allProviders (not only isProviderEnabled) so toggling GPS on later works seamlessly.
            // minDistance = 0f ensures stationary stops deliver 0 km/h updates and auto-zoom settles to z17.
            val targetLooper = telemetryThread?.looper ?: mainLooper
            if (hasFine && LocationManager.GPS_PROVIDER in providers) {
                runCatching {
                    lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        1_000L,
                        0f,
                        locationListener,
                        targetLooper
                    )
                    subscribedAny = true
                    subscribedGps = true
                }.onFailure {
                    Log.w(TAG, "Location request failed: ${it.javaClass.simpleName}")
                }
            }
            // Subscribe NETWORK_PROVIDER whenever present in allProviders (not gated on isProviderEnabled)
            // so AOSP LocationManagerService tracks our listener and fires onProviderEnabled() when toggled on.
            if (LocationManager.NETWORK_PROVIDER in providers) {
                runCatching {
                    lm.requestLocationUpdates(
                        LocationManager.NETWORK_PROVIDER,
                        10_000L,
                        15f,
                        locationListener,
                        targetLooper
                    )
                    subscribedAny = true
                }.onFailure {
                    Log.w(TAG, "Location request failed: ${it.javaClass.simpleName}")
                }
            }

            ProviderSubscriptionResult(subscribedAny = subscribedAny, subscribedGps = subscribedGps)
        } catch (se: SecurityException) {
            Log.w(TAG, "Location permission denied: ${se.javaClass.simpleName}")
            ProviderSubscriptionResult(subscribedAny = false, subscribedGps = false)
        } catch (e: Exception) {
            Log.w(TAG, "GPS/GNSS registration error: ${e.javaClass.simpleName}")
            ProviderSubscriptionResult(subscribedAny = false, subscribedGps = false)
        }
    }

    private fun registerGnssCallbackSafe(): Boolean {
        if (gnssCallback != null) return true
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return false
        val lm = locationManager ?: return false
        val cb = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                if (destroyed) return
                val total = status.satelliteCount
                var used = 0
                for (i in 0 until total) {
                    if (status.usedInFix(i)) used++
                }
                ServiceHost.from(this@TelemetryService)?.telemetryHub?.onGnssUpdate(total, used)
            }
        }
        @Suppress("DEPRECATION")
        val registered = try {
            lm.registerGnssStatusCallback(cb, telemetryHandler)
        } catch (se: SecurityException) {
            Log.w(TAG, "GNSS permission denied: ${se.javaClass.simpleName}")
            false
        } catch (e: Exception) {
            Log.w(TAG, "GNSS registration failed: ${e.javaClass.simpleName}")
            false
        }
        if (registered) {
            gnssCallback = cb
        }
        return registered
    }

    private fun unregisterSensorsSafe() {
        val lm = locationManager
        if (lm != null) {
            runCatching { lm.removeUpdates(locationListener) }
            gnssCallback?.let { cb ->
                runCatching { lm.unregisterGnssStatusCallback(cb) }
            }
        }
        gnssCallback = null
    }

    private fun dispatchLocation(location: Location, isCached: Boolean) {
        if (destroyed) return
        val host = ServiceHost.from(this) ?: return
        val monoMs = SystemClock.elapsedRealtime()
        val nowEpoch = System.currentTimeMillis()
        val isGps = location.provider == LocationManager.GPS_PROVIDER
        val (cachedFresh, fixMonoMs) = if (!isCached) {
            false to monoMs
        } else {
            resolveCachedFixTiming(
                nowMonoMs = monoMs,
                nowMonoNanos = SystemClock.elapsedRealtimeNanos(),
                nowEpochMs = nowEpoch,
                elapsedRealtimeNanos = location.elapsedRealtimeNanos,
                locationTimeMs = location.time
            )
        }
        val fixEpochMs = if (!isCached) {
            nowEpoch
        } else {
            location.time.takeIf { it > 0L } ?: nowEpoch
        }

        host.telemetryHub.onLocationUpdate(
            lat = location.latitude,
            lon = location.longitude,
            speedMetersPerSec = location.speed,
            hasSpeed = location.hasSpeed(),
            bearingDegRaw = location.bearing,
            hasBearing = location.hasBearing(),
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else 99f,
            monotonicMs = fixMonoMs,
            epochMs = fixEpochMs,
            isGpsProvider = isGps,
            isCached = isCached,
            isCachedFresh = cachedFresh
        )
        if (shouldForwardLocationToPolicies(location.latitude, location.longitude, isCached, cachedFresh)) {
            host.onLocationFixedForPolicies(location.latitude, location.longitude, monoMs)
        }
    }

    override fun onDestroy() {
        runningSnapshot = RunningSnapshot()
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        lifecycle.onDestroy()
        telemetryHandler?.removeCallbacksAndMessages(null)
        telemetryHandler = null
        telemetryThread?.quitSafely()
        telemetryThread = null
        locationManager = null
        runCatching { ServiceHost.from(this)?.telemetryHub?.syncLifetimeCounters() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private data class RunningSnapshot(
        val isRunning: Boolean = false,
        val isListeningAny: Boolean = false,
        val isListeningWithFine: Boolean = false,
        val isGnssRegistered: Boolean = false
    )

    companion object {
        private const val TAG = "TelemetryService"
        private const val CHANNEL_ID = "lacetti_gps_telemetry"
        private const val NOTIF_ID = 3001
        private const val CACHED_FRESH_MAX_AGE_MS = 60_000L
        private const val FRESHNESS_CHECK_INTERVAL_MS = 3_000L
        private const val IDLE_FRESHNESS_CHECK_INTERVAL_MS = 15_000L

        @Volatile
        private var runningSnapshot = RunningSnapshot()

        internal fun resolveCachedFixTiming(
            nowMonoMs: Long,
            nowMonoNanos: Long,
            nowEpochMs: Long,
            elapsedRealtimeNanos: Long,
            locationTimeMs: Long
        ): Pair<Boolean, Long> {
            val safeNowMonoMs = if (nowMonoMs == Long.MIN_VALUE) Long.MIN_VALUE + 1L else nowMonoMs
            if (elapsedRealtimeNanos > 0L) {
                val isFresh = nowMonoNanos >= elapsedRealtimeNanos &&
                    ((nowMonoNanos - elapsedRealtimeNanos) / 1_000_000L) <= CACHED_FRESH_MAX_AGE_MS
                val fixMonoMs = (elapsedRealtimeNanos / 1_000_000L)
                    .coerceAtMost(safeNowMonoMs)
                    .coerceAtLeast(Long.MIN_VALUE + 1L)
                return isFresh to fixMonoMs
            }
            if (locationTimeMs > 0L) {
                if (locationTimeMs > nowEpochMs) {
                    return false to safeNowMonoMs
                }
                val wallAgeMs = nowEpochMs - locationTimeMs
                val isFresh = wallAgeMs <= CACHED_FRESH_MAX_AGE_MS
                val rawSub = safeNowMonoMs - wallAgeMs
                val fixMonoMs = if ((safeNowMonoMs < 0L && rawSub >= 0L) || rawSub == Long.MIN_VALUE) {
                    Long.MIN_VALUE + 1L
                } else {
                    rawSub
                }
                return isFresh to fixMonoMs
            }
            return false to safeNowMonoMs
        }

        internal fun hasAnyLocationPermissionGate(hasFine: Boolean, hasCoarse: Boolean): Boolean =
            hasFine || hasCoarse

        internal fun shouldForwardLocationToPolicies(
            lat: Double,
            lon: Double,
            isCached: Boolean,
            isCachedFresh: Boolean
        ): Boolean = (!isCached || isCachedFresh) &&
            TelemetryHub.isValidCoordinate(lat, lon)

        internal fun shouldDispatchStart(
            isRunning: Boolean,
            force: Boolean,
            hasFineNow: Boolean,
            isListeningAny: Boolean,
            isListeningWithFine: Boolean,
            isGnssRegistered: Boolean
        ): Boolean {
            if (!isRunning || force) return true
            if (!isListeningAny) return true
            return hasFineNow && (!isListeningWithFine || !isGnssRegistered)
        }

        fun start(context: Context, force: Boolean = false) {
            val hasFineNow = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val hasCoarseNow = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasAnyLocationPermissionGate(hasFineNow, hasCoarseNow)) {
                return
            }
            val snap = runningSnapshot
            if (!shouldDispatchStart(
                    isRunning = snap.isRunning,
                    force = force,
                    hasFineNow = hasFineNow,
                    isListeningAny = snap.isListeningAny,
                    isListeningWithFine = snap.isListeningWithFine,
                    isGnssRegistered = snap.isGnssRegistered
                )
            ) {
                return
            }
            val intent = Intent(context, TelemetryService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start TelemetryService: ${e.javaClass.simpleName}")
            }
        }
    }
}
