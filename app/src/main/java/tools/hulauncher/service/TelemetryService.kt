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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class ProviderSubscriptionResult(val subscribedAny: Boolean, val subscribedGps: Boolean)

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
    private val unregisterSensors: () -> Unit,
    private val unregisterGnssCallback: () -> Unit = {},
    private val onResetSatellites: () -> Unit = {}
) {
    var channelCreated: Boolean = false; private set
    var isListening: Boolean = false; private set
    var listeningWithFine: Boolean = false; private set
    var gnssRegistered: Boolean = false; private set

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
            clearGnssAndListening()
            stopSelfWithId(startId)
            return false
        }
        if (!isListening || (hasFine && !listeningWithFine) || (!hasFine && (listeningWithFine || gnssRegistered))) {
            syncSensors(forceRebind = isListening)
        } else if (hasFine && !gnssRegistered && registerGnssCallback()) {
            gnssRegistered = true
        }
        return true
    }

    fun onProviderEnabled() = syncSensors(forceRebind = true)
    fun onProviderDisabled(isGpsProvider: Boolean) { if (isGpsProvider) onResetSatellites() }
    fun onGnssStopped() = onResetSatellites()

    fun onDestroy() {
        stopWatchdog(); unregisterSensors(); onResetSatellites()
        gnssRegistered = false; isListening = false; listeningWithFine = false; channelCreated = false
        removeForegroundNotification()
    }

    private fun clearGnssIfRegistered() {
        if (gnssRegistered) {
            unregisterGnssCallback()
            onResetSatellites()
            gnssRegistered = false
        }
    }

    private fun clearGnssAndListening() {
        clearGnssIfRegistered()
        isListening = false
        listeningWithFine = false
    }

    private fun ensureForeground() {
        if (!channelCreated && createNotificationChannel()) channelCreated = true
        postForegroundNotification()
    }

    private fun syncSensors(forceRebind: Boolean) {
        val hasFine = hasFinePermission()
        val hasCoarse = hasCoarsePermission()
        if (!hasFine && !hasCoarse) { clearGnssAndListening(); return }
        if (!hasFine) clearGnssIfRegistered()

        val result = registerLocationProviders(hasFine, forceRebind)
        if (hasFine) {
            if (forceRebind && gnssRegistered) {
                unregisterGnssCallback()
                gnssRegistered = false
            }
            if (!gnssRegistered && registerGnssCallback()) gnssRegistered = true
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
    @Volatile private var telemetryHandler: Handler? = null
    @Volatile private var destroyed: Boolean = false
    @Volatile private var createdMonoMs: Long = Long.MIN_VALUE

    private var lastWatchdogMonoMs: Long = Long.MIN_VALUE
    private val rebindPending = AtomicBoolean(false)
    private val lastWorkerErrorLogMonoMs = AtomicLong(Long.MIN_VALUE)

    private fun logWorkerErrorBounded(label: String, e: Exception) {
        val now = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        val prev = lastWorkerErrorLogMonoMs.get()
        if (prev == Long.MIN_VALUE || (now - prev) >= WORKER_ERROR_LOG_INTERVAL_MS) {
            if (lastWorkerErrorLogMonoMs.compareAndSet(prev, now)) {
                Log.w(TAG, "Telemetry worker $label error: ${e.javaClass.simpleName}")
            }
        }
    }

    private val freshnessWatchdog = object : Runnable {
        override fun run() {
            if (destroyed) return
            val hub = ServiceHost.from(this@TelemetryService)?.telemetryHub
            try {
                runWorkerSafe("watchdog", ::logWorkerErrorBounded) {
                    val nowMono = SystemClock.elapsedRealtime()
                    val prevMono = lastWatchdogMonoMs
                    lastWatchdogMonoMs = nowMono
                    if (prevMono != Long.MIN_VALUE && (nowMono - prevMono) > SLEEP_WAKE_GAP_MS) {
                        postRebindOnMain()
                    }
                    hub?.checkSignalFreshness(nowMono)
                }
            } finally {
                if (!destroyed) {
                    val nextDelay = if (isWatchdogIdle(hub?.state?.value)) {
                        IDLE_FRESHNESS_CHECK_INTERVAL_MS
                    } else {
                        FRESHNESS_CHECK_INTERVAL_MS
                    }
                    telemetryHandler?.postDelayed(this, nextDelay)
                }
            }
        }
    }

    private fun postRebindOnMain() {
        tryCoalesceRebind(
            pending = rebindPending,
            isDestroyed = { destroyed },
            postOnMain = { block -> mainHandler.post(block) },
            onRun = {
                lifecycle.onProviderEnabled()
                syncRunningFlags(active = runningSnapshot.isRunning)
            }
        )
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (destroyed) return
            runWorkerSafe("location", ::logWorkerErrorBounded) {
                dispatchLocation(location, isCached = false)
            }
        }

        @Deprecated("Deprecated in Android Q")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

        override fun onProviderEnabled(provider: String) {
            if (destroyed) return
            // Marshal lifecycle rebind back to main thread so TelemetryServiceLifecycle remains strictly single-threaded
            postRebindOnMain()
        }

        override fun onProviderDisabled(provider: String) {
            if (destroyed) return
            runWorkerSafe("providerDisabled", ::logWorkerErrorBounded) {
                if (provider == LocationManager.GPS_PROVIDER) {
                    resetGnssSatellitesSafe()
                }
            }
        }
    }

    private fun resetGnssSatellitesSafe() {
        runCatching { ServiceHost.from(this)?.telemetryHub?.onGnssUpdate(0, 0) }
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
        unregisterSensors = ::unregisterSensorsSafe,
        unregisterGnssCallback = ::unregisterGnssCallbackSafe,
        onResetSatellites = ::resetGnssSatellitesSafe
    )

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createdMonoMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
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
        val channelName = ServiceHost.from(this)?.notifChannelName ?: DEFAULT_CHANNEL_NAME
        return try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            val channel = NotificationChannel(
                CHANNEL_ID,
                channelName,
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
        val host = ServiceHost.from(this)
        try {
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(host?.notifAppName ?: DEFAULT_APP_NAME)
                .setContentText(host?.notifGpsText ?: DEFAULT_GPS_TEXT)
                .setSmallIcon(host?.notifSmallIconRes ?: android.R.drawable.ic_menu_mylocation)
                .setOngoing(true).build()
            startForeground(NOTIF_ID, notification)
        } catch (e: Exception) { Log.w(TAG, "Unable to enter foreground: ${e.javaClass.simpleName}") }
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

            // Offload cached fix HAL reads + dispatch onto telemetryHandler so Main thread never blocks
            if (!forceRebind) {
                telemetryHandler?.post {
                    if (!destroyed) seedBestCachedLocationOnWorker(lm, hasFine)
                }
            }

            var subscribedAny = false
            var subscribedGps = false

            // Subscribe using allProviders (not only isProviderEnabled) so toggling GPS on later works seamlessly.
            // minDistance = 0f ensures stationary stops deliver 0 km/h updates and auto-zoom settles to z17.
            val targetLooper = telemetryThread?.looper ?: mainLooper
            if (hasFine && LocationManager.GPS_PROVIDER in providers) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, locationListener, targetLooper)
                    subscribedAny = true; subscribedGps = true
                }.onFailure { Log.w(TAG, "Location request failed: ${it.javaClass.simpleName}") }
            }
            // Subscribe NETWORK_PROVIDER whenever present in allProviders (not gated on isProviderEnabled)
            // so AOSP LocationManagerService tracks our listener and fires onProviderEnabled() when toggled on.
            if (LocationManager.NETWORK_PROVIDER in providers) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 10_000L, 15f, locationListener, targetLooper)
                    subscribedAny = true
                }.onFailure { Log.w(TAG, "Location request failed: ${it.javaClass.simpleName}") }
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
            override fun onStopped() {
                if (destroyed) return
                runWorkerSafe("gnssStopped", ::logWorkerErrorBounded) {
                    resetGnssSatellitesSafe()
                }
            }

            override fun onSatelliteStatusChanged(status: GnssStatus) {
                if (destroyed) return
                runWorkerSafe("gnssStatus", ::logWorkerErrorBounded) {
                    val total = status.satelliteCount
                    var used = 0
                    for (i in 0 until total) {
                        if (status.usedInFix(i)) used++
                    }
                    ServiceHost.from(this@TelemetryService)?.telemetryHub?.onGnssUpdate(total, used)
                }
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

    private fun seedBestCachedLocationOnWorker(lm: LocationManager, hasFine: Boolean) {
        if (destroyed) return
        runWorkerSafe("seedCached", ::logWorkerErrorBounded) {
            val cachedGps: Location? = if (hasFine) {
                try {
                    lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                } catch (_: SecurityException) {
                    null
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val cachedNet: Location? = try {
                lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            } catch (_: SecurityException) {
                null
            } catch (_: Exception) {
                null
            }
            val candidates = listOfNotNull(cachedGps, cachedNet)
                .filter { TelemetryHub.isValidCoordinate(it.latitude, it.longitude) }
            if (candidates.isEmpty()) return@runWorkerSafe
            val nowMonoNanos = SystemClock.elapsedRealtimeNanos()
            val nowEpochMs = System.currentTimeMillis()
            val bestCached = pickFreshestCachedCandidate(
                candidates = candidates,
                ageProvider = { loc ->
                    estimateCachedFixAgeMs(nowMonoNanos, nowEpochMs, loc.elapsedRealtimeNanos, loc.time)
                },
                fallbackOrder = { it.time }
            )
            if (bestCached != null) {
                dispatchLocation(bestCached, isCached = true)
            }
        }
    }

    private fun unregisterGnssCallbackSafe() {
        val lm = locationManager; val cb = gnssCallback; gnssCallback = null
        if (lm != null && cb != null) runCatching { lm.unregisterGnssStatusCallback(cb) }
    }

    private fun unregisterSensorsSafe() {
        locationManager?.let { lm -> runCatching { lm.removeUpdates(locationListener) } }
        unregisterGnssCallbackSafe(); resetGnssSatellitesSafe()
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

        ingestLocationAndNotifyPolicies(
            host = host,
            lat = location.latitude,
            lon = location.longitude,
            speedMetersPerSec = location.speed,
            hasSpeed = location.hasSpeed(),
            bearingDegRaw = location.bearing,
            hasBearing = location.hasBearing(),
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else 99f,
            fixMonoMs = fixMonoMs,
            fixEpochMs = fixEpochMs,
            isGpsProvider = isGps,
            isCached = isCached,
            isCachedFresh = cachedFresh
        )
    }

    override fun onDestroy() {
        val workerHandler = telemetryHandler
        val workerThread = telemetryThread
        executeDestroySequence(
            markDestroyed = {
                if (activeInstance === this) activeInstance = null
                runningSnapshot = RunningSnapshot()
                destroyed = true
                rebindPending.set(false)
            },
            clearMain = { mainHandler.removeCallbacksAndMessages(null) },
            lifecycleDestroy = { lifecycle.onDestroy() },
            drainWorkerBarrier = { timeoutMs ->
                if (workerHandler == null || workerThread == null || !workerThread.isAlive) {
                    true
                } else {
                    val barrier = CountDownLatch(1)
                    if (workerHandler.post { barrier.countDown() }) {
                        runCatching { barrier.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                    } else {
                        false
                    }
                }
            },
            clearAndQuitWorker = {
                workerHandler?.removeCallbacksAndMessages(null)
                telemetryHandler = null
                workerThread?.quitSafely()
                runCatching { workerThread?.join(WORKER_JOIN_TIMEOUT_MS) }
                telemetryThread = null
                locationManager = null
            },
            resetSatellites = ::resetGnssSatellitesSafe,
            flushHost = {
                runCatching {
                    val host = ServiceHost.from(this)
                    host?.telemetryHub?.syncLifetimeCounters()
                    host?.flushPersistedState(1_000L)
                }
            }
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    protected override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        if (writer == null) return
        runCatching {
            val snap = runningSnapshot
            val host = ServiceHost.from(this)
            val created = createdMonoMs
            val uptime = if (created == Long.MIN_VALUE) 0L else (runCatching { SystemClock.elapsedRealtime() }.getOrDefault(created) - created).coerceAtLeast(0L)
            writer.println(
                formatTelemetryServiceDump(
                    TelemetryDumpSnapshot(
                        isRunning = snap.isRunning, isListeningAny = snap.isListeningAny,
                        isListeningWithFine = snap.isListeningWithFine, isGnssRegistered = snap.isGnssRegistered,
                        destroyed = destroyed, hasWorkerThread = telemetryThread?.isAlive == true,
                        uptimeMs = uptime, state = host?.telemetryHub?.state?.value,
                        obdSummary = host?.obdDumpSummary() ?: "detached"
                    )
                )
            )
        }
    }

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
        private const val DEFAULT_CHANNEL_NAME = "GPS Telemetry"
        private const val DEFAULT_APP_NAME = "DriveDeck OS"
        private const val DEFAULT_GPS_TEXT = "GPS"
        private const val CACHED_FRESH_MAX_AGE_MS = 60_000L
        private const val FRESHNESS_CHECK_INTERVAL_MS = 3_000L
        private const val IDLE_FRESHNESS_CHECK_INTERVAL_MS = 15_000L
        private const val WORKER_DRAIN_TIMEOUT_MS = 350L
        private const val WORKER_JOIN_TIMEOUT_MS = 150L
        private const val WORKER_ERROR_LOG_INTERVAL_MS = 15_000L
        internal const val SLEEP_WAKE_GAP_MS = 60_000L

        internal fun isWatchdogIdle(cur: TelemetryState?): Boolean =
            cur != null && !cur.hasFix && cur.speedKmh == 0.0 && !cur.manualZoomLocked &&
                cur.trip.elapsedMs == 0L && cur.tripB.elapsedMs == 0L

        internal fun tryCoalesceRebind(
            pending: AtomicBoolean,
            isDestroyed: () -> Boolean,
            postOnMain: (() -> Unit) -> Boolean,
            onRun: () -> Unit
        ): Boolean {
            if (isDestroyed() || !pending.compareAndSet(false, true)) return false
            val posted = try {
                postOnMain {
                    pending.set(false)
                    if (!isDestroyed()) onRun()
                }
            } catch (_: Exception) {
                false
            }
            if (!posted) pending.set(false)
            return posted
        }

        internal fun runWorkerSafe(
            label: String,
            logError: (String, Exception) -> Unit,
            block: () -> Unit
        ): Boolean = try {
            block()
            true
        } catch (e: Exception) {
            runCatching { logError(label, e) }
            false
        }

        internal fun executeDestroySequence(
            markDestroyed: () -> Unit,
            clearMain: () -> Unit,
            lifecycleDestroy: () -> Unit,
            drainWorkerBarrier: (Long) -> Boolean,
            clearAndQuitWorker: () -> Unit,
            resetSatellites: () -> Unit,
            flushHost: () -> Unit
        ) {
            markDestroyed()
            clearMain()
            lifecycleDestroy()
            runCatching { drainWorkerBarrier(WORKER_DRAIN_TIMEOUT_MS) }
            clearAndQuitWorker()
            resetSatellites()
            flushHost()
        }

        @Volatile
        private var activeInstance: TelemetryService? = null

        @Volatile
        private var runningSnapshot = RunningSnapshot()

        internal fun estimateCachedFixAgeMs(
            nowMonoNanos: Long,
            nowEpochMs: Long,
            elapsedRealtimeNanos: Long,
            locationTimeMs: Long
        ): Long? {
            if (elapsedRealtimeNanos > 0L) {
                return if (nowMonoNanos >= elapsedRealtimeNanos) {
                    (nowMonoNanos - elapsedRealtimeNanos) / 1_000_000L
                } else {
                    null
                }
            }
            if (locationTimeMs > 0L) {
                return if (nowEpochMs >= locationTimeMs) {
                    nowEpochMs - locationTimeMs
                } else {
                    null
                }
            }
            return null
        }

        internal fun <T> pickFreshestCachedCandidate(
            candidates: List<T>,
            ageProvider: (T) -> Long?,
            fallbackOrder: (T) -> Long
        ): T? {
            if (candidates.isEmpty()) return null
            var best: T? = null
            var bestAge = Long.MAX_VALUE
            for (c in candidates) {
                val age = ageProvider(c) ?: continue
                if (age in 0L until bestAge) {
                    bestAge = age
                    best = c
                }
            }
            return best ?: candidates.maxByOrNull(fallbackOrder)
        }

        internal fun rebindOnWake(context: Context, isAppInForeground: Boolean = false) {
            val active = activeInstance
            if (active != null && !active.destroyed) {
                active.postRebindOnMain()
            } else {
                val hasBgLoc = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
                if (ServiceHost.canStartLocationFgsFromWake(Build.VERSION.SDK_INT, hasBgLoc, isAppInForeground)) {
                    start(context, force = false)
                }
            }
        }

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

        internal fun ingestLocationAndNotifyPolicies(
            host: ServiceHost, lat: Double, lon: Double, speedMetersPerSec: Float, hasSpeed: Boolean,
            bearingDegRaw: Float, hasBearing: Boolean, accuracyMeters: Float, fixMonoMs: Long, fixEpochMs: Long,
            isGpsProvider: Boolean, isCached: Boolean, isCachedFresh: Boolean
        ): Boolean {
            val accepted = host.telemetryHub.onLocationUpdate(
                lat, lon, speedMetersPerSec, hasSpeed, bearingDegRaw, hasBearing, accuracyMeters,
                fixMonoMs, fixEpochMs, isGpsProvider, isCached, isCachedFresh
            )
            if (shouldForwardLocationToPolicies(lat, lon, isCached, isCachedFresh, accepted)) {
                host.onLocationFixedForPolicies(lat, lon, fixMonoMs, isGpsProvider, isCached, hasSpeed, accuracyMeters)
            }
            return accepted
        }

        internal fun shouldForwardLocationToPolicies(
            lat: Double,
            lon: Double,
            isCached: Boolean,
            isCachedFresh: Boolean,
            accepted: Boolean = true
        ): Boolean = accepted &&
            (!isCached || isCachedFresh) &&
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
            val hasFineNow = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasCoarseNow = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasAnyLocationPermissionGate(hasFineNow, hasCoarseNow)) return
            val snap = runningSnapshot
            if (!shouldDispatchStart(snap.isRunning, force, hasFineNow, snap.isListeningAny, snap.isListeningWithFine, snap.isGnssRegistered)) return
            try {
                context.startForegroundService(Intent(context, TelemetryService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start TelemetryService: ${e.javaClass.simpleName}")
            }
        }
    }
}
