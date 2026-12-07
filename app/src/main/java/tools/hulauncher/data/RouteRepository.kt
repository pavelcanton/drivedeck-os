package tools.hulauncher.data

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import tools.hulauncher.automotive.TwoGisAndDeepLinkParser
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.YandexLinkParser
import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.Objects
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Immutable
sealed interface ActiveRouteState {
    data object Idle : ActiveRouteState
    data class Loading(val label: String) : ActiveRouteState
    data class Active(
        val label: String,
        val destLat: Double,
        val destLon: Double,
        val coordsLatLon: DoubleArray,
        val cumDistMeters: FloatArray,
        val totalDistMeters: Double,
        val remainingDistMeters: Double,
        val etaSeconds: Int,
        val remainingEtaSeconds: Int,
        val progressSegmentIndex: Int,
        val isOfflineFallback: Boolean,
        val isOffRoute: Boolean,
        val updatedAtMs: Long
    ) : ActiveRouteState {
        override fun equals(other: Any?): Boolean = this === other || (
            other is Active && label == other.label && destLat == other.destLat && destLon == other.destLon &&
                (coordsLatLon === other.coordsLatLon || coordsLatLon.contentEquals(other.coordsLatLon)) &&
                (cumDistMeters === other.cumDistMeters || cumDistMeters.contentEquals(other.cumDistMeters)) &&
                totalDistMeters == other.totalDistMeters && remainingDistMeters == other.remainingDistMeters &&
                etaSeconds == other.etaSeconds && remainingEtaSeconds == other.remainingEtaSeconds &&
                progressSegmentIndex == other.progressSegmentIndex && isOfflineFallback == other.isOfflineFallback &&
                isOffRoute == other.isOffRoute && updatedAtMs == other.updatedAtMs
            )

        override fun hashCode(): Int = Objects.hash(
            label, destLat, destLon, coordsLatLon.contentHashCode(), cumDistMeters.contentHashCode(),
            totalDistMeters, remainingDistMeters, etaSeconds, remainingEtaSeconds,
            progressSegmentIndex, isOfflineFallback, isOffRoute, updatedAtMs
        )
    }
}

internal data class OsrmRouteParsed(
    val coordsLatLon: DoubleArray,
    val distanceMeters: Double,
    val durationSeconds: Int
) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is OsrmRouteParsed &&
            (coordsLatLon === other.coordsLatLon || coordsLatLon.contentEquals(other.coordsLatLon)) &&
            distanceMeters == other.distanceMeters && durationSeconds == other.durationSeconds
        )

    override fun hashCode(): Int = Objects.hash(coordsLatLon.contentHashCode(), distanceMeters, durationSeconds)
}

/**
 * Owns shared-target route ingestion, bounded HTTPS short-link redirect resolution, OSRM car routing
 * with offline great-circle fallback, live GPS snapping/rerouting, and atomic JSON persistence.
 */
class RouteRepository internal constructor(
    private val filesDir: File,
    private val scope: CoroutineScope,
    private val nowMonoMs: () -> Long,
    private val nowEpochMs: () -> Long,
    private val osrmFetcher: ((Double, Double, Double, Double) -> OsrmRouteParsed?)?,
    private val onBeforeTempSync: (() -> Unit)?,
    private val redirectConnectionOpener: ((String) -> HttpsURLConnection)?,
    private val osrmConnectionOpener: ((String) -> HttpsURLConnection)?
) : Closeable {
    internal constructor(
        filesDir: File,
        scope: CoroutineScope,
        nowMonoMs: () -> Long,
        nowEpochMs: () -> Long,
        osrmFetcher: ((Double, Double, Double, Double) -> OsrmRouteParsed?)?,
        onBeforeTempSync: (() -> Unit)? = null,
        redirectConnectionOpener: ((String) -> HttpsURLConnection)? = null
    ) : this(filesDir, scope, nowMonoMs, nowEpochMs, osrmFetcher, onBeforeTempSync, redirectConnectionOpener, null)

    constructor(
        filesDir: File,
        scope: CoroutineScope,
        nowMonoMs: () -> Long = { SystemClock.elapsedRealtime() },
        nowEpochMs: () -> Long = { System.currentTimeMillis() }
    ) : this(filesDir, scope, nowMonoMs, nowEpochMs, null, null, null, null)

    // Strict lock order: fileIoLock -> stateLock (NEVER acquire fileIoLock while holding stateLock)
    private val fileIoLock = Any()
    private val stateLock = Any()
    private val fileIoDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val routeFile = File(filesDir, ROUTE_FILE_NAME)
    private val _activeRoute = MutableStateFlow<ActiveRouteState>(ActiveRouteState.Idle)
    val activeRoute: StateFlow<ActiveRouteState> = _activeRoute.asStateFlow()

    private var activeJob: Job? = null
    private var rerouteJob: Job? = null
    private var restoreJob: Job? = null
    private val pendingDeleteLatches = ArrayList<CountDownLatch>(2)
    private var requestGeneration = 0L
    private var persistVersion = 0L
    private var lastRerouteMonoMs = Long.MIN_VALUE
    private var lastFixMonoMs = Long.MIN_VALUE
    private var consecutiveOsrmFailures = 0
    @Volatile
    private var rateLimitBackoffUntilMonoMs = 0L
    @Volatile
    private var closed = false

    init {
        restoreJob = scope.launch(Dispatchers.IO) {
            val restored = readPersistedRoute() ?: return@launch
            synchronized(stateLock) {
                if (!closed && requestGeneration == 0L && _activeRoute.value === ActiveRouteState.Idle) {
                    _activeRoute.value = restored
                }
            }
        }
    }

    internal suspend fun awaitInitialRestoreForTest() {
        restoreJob?.join()
    }

    fun ingestSharedTarget(rawText: String?, currentLat: Double, currentLon: Double): Boolean {
        if (closed) return false
        val parsed = TwoGisAndDeepLinkParser.parseSharedLink(rawText)?.target ?: return false
        val loadingLabel = sanitizeRouteLabel(parsed.label)
        val jobToStart: Job
        synchronized(stateLock) {
            if (closed) return false
            cancelJobsLocked()
            lastFixMonoMs = Long.MIN_VALUE; consecutiveOsrmFailures = 0; rateLimitBackoffUntilMonoMs = 0L
            _activeRoute.value = ActiveRouteState.Loading(loadingLabel)
            val gen = requestGeneration
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                runIngestRouteJob(gen, parsed, loadingLabel, currentLat, currentLon)
            }
            activeJob = job; jobToStart = job
        }
        jobToStart.start()
        return true
    }

    private suspend fun runIngestRouteJob(
        gen: Long, parsed: tools.hulauncher.domain.ParsedRouteTarget, loadingLabel: String, currentLat: Double, currentLon: Double
    ) {
        var committed = false
        try {
            kotlin.coroutines.coroutineContext.ensureActive()
            val isStillCurrent = { isGenerationCurrent(gen) }
            val resolved = if (parsed.shortLinkUrl != null) resolveShortLink(parsed.shortLinkUrl, parsed.label, isStillCurrent) else parsed
            if (resolved == null || !isValidCoord(resolved.destLat, resolved.destLon)) return
            val (fromLat, fromLon) = resolveOriginCoords(resolved, currentLat, currentLon)
            kotlin.coroutines.coroutineContext.ensureActive()
            val nextLabel = sanitizeRouteLabel(resolved.label.ifBlank { loadingLabel })
            val nextState = computeRouteState(gen, nextLabel, fromLat, fromLon, resolved.destLat, resolved.destLon, isStillCurrent) ?: return
            kotlin.coroutines.coroutineContext.ensureActive()
            commitRouteIfCurrent(gen, nextState, resetRerouteStamp = true)
            committed = true
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Fail closed: finally block resets Loading -> Idle and deletes stale persisted route.
        } finally {
            if (!committed) resetLoadingToIdleIfCurrent(gen)
        }
    }

    private fun resolveOriginCoords(
        resolved: tools.hulauncher.domain.ParsedRouteTarget, currentLat: Double, currentLon: Double
    ): Pair<Double, Double> {
        val origLat = resolved.originLat
        val origLon = resolved.originLon
        if (origLat != null && origLon != null && isValidCoord(origLat, origLon)) return origLat to origLon
        return if (isValidCoord(currentLat, currentLon)) currentLat to currentLon
        else LauncherPrefs.DEFAULT_LAT_KEMEROVO to LauncherPrefs.DEFAULT_LON_KEMEROVO
    }

    fun onLocationFix(lat: Double, lon: Double, monoMs: Long) {
        if (closed || !isValidCoord(lat, lon)) return
        val (cur, startGen) = synchronized(stateLock) {
            if (closed || (lastFixMonoMs != Long.MIN_VALUE && monoMs < lastFixMonoMs)) return
            val active = _activeRoute.value as? ActiveRouteState.Active ?: return
            active to requestGeneration
        }
        val distToDest = TileCoordMath.haversineMeters(lat, lon, cur.destLat, cur.destLon)
        if (distToDest.isFinite() && distToDest <= RouteGeometryMath.ARRIVAL_RADIUS_METERS) {
            clearRouteIfGeneration(startGen, monoMs); return
        }
        val snap = RouteGeometryMath.snapToRoute(cur.coordsLatLon, cur.cumDistMeters, lat, lon, cur.progressSegmentIndex) ?: return
        val clampedRemDist = DataJsonSecurity.canonicalizeZero(
            snap.remainingMeters.takeIf { it.isFinite() }?.coerceIn(0.0, cur.totalDistMeters) ?: cur.totalDistMeters
        )
        val remEta = if (cur.totalDistMeters > 1.0 && cur.etaSeconds > 0) {
            (cur.etaSeconds.toDouble() * (clampedRemDist / cur.totalDistMeters))
                .roundToInt()
                .coerceIn(0, cur.etaSeconds)
        } else 0
        val jobToStart = synchronized(stateLock) {
            applySnappedLocationLocked(cur, startGen, lat, lon, monoMs, snap, clampedRemDist, remEta)
        }
        jobToStart?.start()
    }

    private fun applySnappedLocationLocked(
        cur: ActiveRouteState.Active, startGen: Long, lat: Double, lon: Double,
        monoMs: Long, snap: tools.hulauncher.domain.RouteSnapResult, clampedRemDist: Double, remEta: Int
    ): Job? {
        if (closed || requestGeneration != startGen) return null
        if (lastFixMonoMs != Long.MIN_VALUE && monoMs < lastFixMonoMs) return null
        val latest = _activeRoute.value as? ActiveRouteState.Active ?: return null
        if (latest.coordsLatLon !== cur.coordsLatLon) return null
        lastFixMonoMs = monoMs
        val nextRemDist = clampedRemDist.coerceIn(0.0, latest.totalDistMeters)
        val nextRemEta = remEta.coerceIn(0, latest.etaSeconds)
        if (latest.progressSegmentIndex != snap.segmentIndex ||
            latest.remainingDistMeters != nextRemDist ||
            latest.remainingEtaSeconds != nextRemEta ||
            latest.isOffRoute != snap.isOffRoute
        ) {
            _activeRoute.value = latest.copy(
                remainingDistMeters = nextRemDist,
                remainingEtaSeconds = nextRemEta,
                progressSegmentIndex = snap.segmentIndex,
                isOffRoute = snap.isOffRoute,
                updatedAtMs = nowEpochMs()
            )
        }
        return maybeScheduleRerouteLocked(latest, lat, lon, monoMs, snap.isOffRoute)
    }

    private fun maybeScheduleRerouteLocked(
        latest: ActiveRouteState.Active, lat: Double, lon: Double, monoMs: Long, isOffRoute: Boolean
    ): Job? {
        val cooldownMs = when {
            isOffRoute && !latest.isOfflineFallback -> OFF_ROUTE_REROUTE_COOLDOWN_MS
            latest.isOfflineFallback -> OFFLINE_UPGRADE_COOLDOWN_MS
            else -> return null
        }
        val elapsed = if (lastRerouteMonoMs == Long.MIN_VALUE) Long.MAX_VALUE else monoMs - lastRerouteMonoMs
        val rerouteBusy = rerouteJob?.let { !it.isCompleted && !it.isCancelled } == true
        if (elapsed < cooldownMs || monoMs < rateLimitBackoffUntilMonoMs || rerouteBusy) return null
        lastRerouteMonoMs = monoMs
        val targetGen = requestGeneration
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            runRerouteJob(targetGen, latest.label, lat, lon, latest.destLat, latest.destLon)
        }
        rerouteJob = job
        return job
    }

    private suspend fun runRerouteJob(
        targetGen: Long, label: String, lat: Double, lon: Double, destLat: Double, destLon: Double
    ) {
        kotlin.coroutines.coroutineContext.ensureActive()
        val osrm = requestOsrmRoute(targetGen, lat, lon, destLat, destLon) ?: return
        kotlin.coroutines.coroutineContext.ensureActive()
        val next = buildActiveState(label, destLat, destLon, osrm.coordsLatLon, osrm.distanceMeters, osrm.durationSeconds, false) ?: return
        kotlin.coroutines.coroutineContext.ensureActive()
        commitRouteIfCurrent(targetGen, next, resetRerouteStamp = false)
    }

    private var lastClearedRoute: ActiveRouteState.Active? = null
    private var lastClearedMonoMs: Long = Long.MIN_VALUE

    fun clearRoute() {
        val (clearGen, latch) = synchronized(stateLock) {
            (_activeRoute.value as? ActiveRouteState.Active)?.let {
                lastClearedRoute = it; lastClearedMonoMs = nowMonoMs()
            }
            cancelJobsLocked()
            lastRerouteMonoMs = Long.MIN_VALUE; lastFixMonoMs = Long.MIN_VALUE
            _activeRoute.value = ActiveRouteState.Idle
            val asyncLatch = if (closed || !scope.isActive) null else CountDownLatch(1).also { pendingDeleteLatches.add(it) }
            requestGeneration to asyncLatch
        }
        if (latch == null) deletePersistedRouteIfGeneration(clearGen) else dispatchAsyncDeletePersistedRoute(clearGen, latch)
    }

    fun undoClearedRoute(windowMs: Long = 5_000L): Boolean {
        val restored = synchronized(stateLock) {
            val prev = lastClearedRoute ?: return false
            val elapsed = nowMonoMs() - lastClearedMonoMs
            if (closed || elapsed !in 0L..windowMs || _activeRoute.value !== ActiveRouteState.Idle) return false
            lastClearedRoute = null; lastClearedMonoMs = Long.MIN_VALUE
            val nextGen = ++requestGeneration
            _activeRoute.value = prev; nextGen to (++persistVersion to prev)
        }
        writePersistedRoute(restored.first, restored.second.first, restored.second.second)
        return true
    }

    private fun clearRouteIfGeneration(expectedGen: Long, fixMonoMs: Long) {
        val (clearGen, latch) = synchronized(stateLock) {
            if (closed || requestGeneration != expectedGen) return
            if (lastFixMonoMs != Long.MIN_VALUE && fixMonoMs < lastFixMonoMs) return
            cancelJobsLocked()
            lastRerouteMonoMs = Long.MIN_VALUE
            lastFixMonoMs = Long.MIN_VALUE
            _activeRoute.value = ActiveRouteState.Idle
            val asyncLatch = if (!scope.isActive) null else CountDownLatch(1).also { pendingDeleteLatches.add(it) }
            requestGeneration to asyncLatch
        }
        if (latch == null) deletePersistedRouteIfGeneration(clearGen) else dispatchAsyncDeletePersistedRoute(clearGen, latch)
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun dispatchAsyncDeletePersistedRoute(clearGen: Long, latch: CountDownLatch) {
        val launched = runCatching {
            scope.launch(fileIoDispatcher, start = CoroutineStart.ATOMIC) {
                try {
                    deletePersistedRouteIfGeneration(clearGen)
                } finally {
                    synchronized(stateLock) { pendingDeleteLatches.remove(latch) }
                    latch.countDown()
                }
            }
            true
        }.getOrDefault(false)
        if (!launched) {
            try {
                deletePersistedRouteIfGeneration(clearGen)
            } finally {
                synchronized(stateLock) { pendingDeleteLatches.remove(latch) }
                latch.countDown()
            }
        }
    }

    internal fun awaitPendingDeleteForTest(timeoutMs: Long = 3_000L): Boolean {
        val latches = synchronized(stateLock) { pendingDeleteLatches.toList() }
        return latches.all { it.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    private fun deletePersistedRouteIfGeneration(clearGen: Long) {
        synchronized(fileIoLock) {
            val stillCleared = synchronized(stateLock) {
                requestGeneration == clearGen || (closed && _activeRoute.value == ActiveRouteState.Idle)
            }
            if (!stillCleared) return
            runCatching {
                val parent = routeFile.parentFile
                if (parent != null && Files.isSymbolicLink(parent.toPath())) return@runCatching
                AtomicJsonFileStore.deleteRegularFileNoFollow(routeFile)
                if (parent != null) {
                    AtomicJsonFileStore.deleteRegularFileNoFollow(File(parent, "${routeFile.name}.bak"))
                }
            }
        }
    }

    private fun resetLoadingToIdleIfCurrent(gen: Long) {
        val cleared = synchronized(stateLock) {
            if (!closed && gen == requestGeneration) {
                persistVersion++; _activeRoute.value = ActiveRouteState.Idle; true
            } else false
        }
        if (cleared) deletePersistedRouteIfGeneration(gen)
    }

    private fun isGenerationCurrent(gen: Long): Boolean = synchronized(stateLock) { !closed && requestGeneration == gen }

    fun buildYandexMapsUri(currentLat: Double?, currentLon: Double?): String? =
        (_activeRoute.value as? ActiveRouteState.Active)?.let {
            YandexLinkParser.buildYandexMapsRouteUri(currentLat, currentLon, it.destLat, it.destLon).ifEmpty { null }
        }

    fun buildYandexNaviUri(currentLat: Double?, currentLon: Double?): String? =
        (_activeRoute.value as? ActiveRouteState.Active)?.let {
            TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(it.destLat, it.destLon, currentLat, currentLon).ifEmpty { null }
        }

    fun buildTwoGisUri(currentLat: Double?, currentLon: Double?): String? =
        (_activeRoute.value as? ActiveRouteState.Active)?.let {
            TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(it.destLat, it.destLon, currentLat, currentLon).ifEmpty { null }
        }

    override fun close() {
        val latches = synchronized(stateLock) { closed = true; cancelJobsLocked(); pendingDeleteLatches.toList() }
        for (latch in latches) runCatching { latch.await(2_000L, TimeUnit.MILLISECONDS) }
    }

    private fun cancelJobsLocked() {
        requestGeneration++; persistVersion++
        restoreJob?.cancel(); activeJob?.cancel(); rerouteJob?.cancel()
        restoreJob = null; activeJob = null; rerouteJob = null
    }

    private fun commitRouteIfCurrent(expectedGen: Long, next: ActiveRouteState.Active, resetRerouteStamp: Boolean) {
        val myPersistVersion = synchronized(stateLock) {
            if (closed || expectedGen != requestGeneration) -1L else {
                _activeRoute.value = next
                if (resetRerouteStamp) { lastRerouteMonoMs = nowMonoMs(); lastFixMonoMs = Long.MIN_VALUE }
                ++persistVersion
            }
        }
        if (myPersistVersion >= 0L) writePersistedRoute(expectedGen, myPersistVersion, next)
    }

    private fun resetOsrmBackoff(expectedGen: Long) {
        synchronized(stateLock) {
            if (closed || requestGeneration != expectedGen) return
            consecutiveOsrmFailures = 0
            rateLimitBackoffUntilMonoMs = 0L
        }
    }

    private fun recordOsrmFailureBackoff(expectedGen: Long) {
        synchronized(stateLock) {
            if (closed || requestGeneration != expectedGen) return
            val idx = consecutiveOsrmFailures.coerceIn(0, OSRM_BACKOFF_STEPS_MS.lastIndex)
            if (consecutiveOsrmFailures < OSRM_BACKOFF_STEPS_MS.lastIndex) consecutiveOsrmFailures++
            val delayMs = OSRM_BACKOFF_STEPS_MS[idx]
            val now = nowMonoMs()
            val until = if (now > Long.MAX_VALUE - delayMs) Long.MAX_VALUE else now + delayMs
            rateLimitBackoffUntilMonoMs = maxOf(rateLimitBackoffUntilMonoMs, until)
        }
    }

    private fun requestOsrmRoute(
        expectedGen: Long, fromLat: Double, fromLon: Double, destLat: Double, destLon: Double
    ): OsrmRouteParsed? {
        val canProceed = synchronized(stateLock) {
            !closed && requestGeneration == expectedGen && nowMonoMs() >= rateLimitBackoffUntilMonoMs
        }
        if (!canProceed) return null
        val isStillCurrent = { isGenerationCurrent(expectedGen) }
        val result = if (osrmFetcher != null) {
            osrmFetcher.invoke(fromLat, fromLon, destLat, destLon)
        } else {
            fetchOsrmRoute(fromLat, fromLon, destLat, destLon, isStillCurrent)
        }
        if (result != null) resetOsrmBackoff(expectedGen) else recordOsrmFailureBackoff(expectedGen)
        return result
    }

    private fun computeRouteState(
        expectedGen: Long, label: String, fromLat: Double, fromLon: Double,
        destLat: Double, destLon: Double, isStillCurrent: () -> Boolean
    ): ActiveRouteState.Active? {
        if ((fromLat == destLat && fromLon == destLon) || !isStillCurrent()) return null
        requestOsrmRoute(expectedGen, fromLat, fromLon, destLat, destLon)?.let { osrm ->
            buildActiveState(label, destLat, destLon, osrm.coordsLatLon, osrm.distanceMeters, osrm.durationSeconds, false)
                ?.let { return it }
        }
        if (!isStillCurrent()) return null
        val fallbackCoords = RouteGeometryMath.buildGreatCircleFallback(fromLat, fromLon, destLat, destLon)
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(fallbackCoords)
        if (cum.size < 2) return null
        val totalDist = cum.last().toDouble()
        if (!totalDist.isFinite() || totalDist < 1e-3) return null
        val estEta = (totalDist / OFFLINE_EST_SPEED_MPS).roundToInt().coerceIn(60, MAX_ROUTE_DURATION_SECONDS)
        return buildActiveState(label, destLat, destLon, fallbackCoords, totalDist, estEta, true)
    }

    private fun buildActiveState(
        label: String, destLat: Double, destLon: Double, coords: DoubleArray,
        distanceMeters: Double, durationSeconds: Int, isOffline: Boolean
    ): ActiveRouteState.Active? {
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
        if (cum.size < 2) return null
        val safeDist = distanceMeters.takeIf { it.isFinite() && it > 0.0 }?.coerceAtMost(MAX_ROUTE_DISTANCE_METERS)
            ?: cum.last().toDouble().coerceAtMost(MAX_ROUTE_DISTANCE_METERS)
        val totalDist = DataJsonSecurity.canonicalizeZero(maxOf(safeDist, cum.last().toDouble()).coerceAtMost(MAX_ROUTE_DISTANCE_METERS))
        val safeEta = durationSeconds.coerceIn(0, MAX_ROUTE_DURATION_SECONDS)
        return ActiveRouteState.Active(
            sanitizeRouteLabel(label),
            DataJsonSecurity.canonicalizeZero(destLat),
            DataJsonSecurity.canonicalizeZero(destLon),
            coords, cum, totalDist, totalDist, safeEta, safeEta,
            progressSegmentIndex = 0, isOfflineFallback = isOffline, isOffRoute = false, updatedAtMs = nowEpochMs()
        )
    }

    private fun resolveShortLink(initialUrl: String, fallbackLabel: String, isStillCurrent: () -> Boolean): tools.hulauncher.domain.ParsedRouteTarget? {
        return try {
            var currentUrl = initialUrl
            for (hop in 0 until MAX_REDIRECT_HOPS) {
                if (!isStillCurrent() || currentUrl.isBlank() || currentUrl.length > MAX_URL_LEN || hasControlChars(currentUrl)) return null
                val uri = URI(currentUrl)
                if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null || uri.userInfo != null ||
                    (uri.port != -1 && uri.port != 443) || !YandexLinkParser.isAllowedRedirectHost(uri.host)
                ) return null
                var conn: HttpsURLConnection? = null
                try {
                    conn = redirectConnectionOpener?.invoke(currentUrl) ?: openSecureConnection(currentUrl, "text/html,*/*;q=0.5")
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val nextUrl = resolveAllowedRedirect(currentUrl, conn.getHeaderField("Location"))
                        if (nextUrl == null || !isStillCurrent()) return null
                        extractResolvedTarget(nextUrl, fallbackLabel)?.let { return it }
                        DataNetSecurity.drainQuietly(runCatching { conn.inputStream }.getOrNull())
                        currentUrl = nextUrl
                    } else {
                        DataNetSecurity.drainQuietly(runCatching { if (code < 400) conn.inputStream else conn.errorStream }.getOrNull())
                        break
                    }
                } finally { conn?.disconnect() }
            }
            if (!isStillCurrent()) null else extractResolvedTarget(currentUrl, fallbackLabel)
        } catch (e: Exception) {
            DataNetSecurity.warn(TAG, "Short-link resolve failed: ${e.javaClass.simpleName}"); null
        }
    }

    private fun extractResolvedTarget(url: String, fallbackLabel: String) =
        TwoGisAndDeepLinkParser.parseSharedLink(url)?.target
            ?.takeIf { it.shortLinkUrl == null && isValidCoord(it.destLat, it.destLon) }
            ?.let { if (it.label.isBlank() && fallbackLabel.isNotBlank()) it.copy(label = fallbackLabel) else it }

    private class OsrmFetchAttempt(val parsed: OsrmRouteParsed?, val rateLimited: Boolean, val shouldTrySimplified: Boolean)

    private fun fetchOsrmRoute(
        fromLat: Double, fromLon: Double, destLat: Double, destLon: Double, isStillCurrent: () -> Boolean
    ): OsrmRouteParsed? {
        if (!isStillCurrent() || !isValidCoord(fromLat, fromLon) || !isValidCoord(destLat, destLon)) return null
        if (nowMonoMs() < rateLimitBackoffUntilMonoMs) return null
        val path = String.format(Locale.US, "%.6f,%.6f;%.6f,%.6f", fromLon, fromLat, destLon, destLat)
        val bases = listOf(
            "https://routing.openstreetmap.de/routed-car/route/v1/driving/$path",
            "https://router.project-osrm.org/route/v1/driving/$path"
        )
        for (base in bases) {
            if (!isStillCurrent()) return null
            val full = fetchOsrmFromUrl("$base?overview=full&geometries=polyline&steps=false", isStillCurrent)
            if (full.parsed != null) return full.parsed
            if (full.rateLimited) return null
            if (full.shouldTrySimplified && isStillCurrent()) {
                val simplified = fetchOsrmFromUrl("$base?overview=simplified&geometries=polyline&steps=false", isStillCurrent)
                if (simplified.parsed != null) return simplified.parsed
                if (simplified.rateLimited) return null
            }
        }
        return null
    }

    private fun fetchOsrmFromUrl(urlStr: String, isStillCurrent: () -> Boolean): OsrmFetchAttempt {
        var conn: HttpsURLConnection? = null
        var keepAliveReusable = false
        return try {
            conn = osrmConnectionOpener?.invoke(urlStr) ?: openSecureConnection(urlStr, "application/json")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                DataNetSecurity.drainQuietly(conn.errorStream)
                return OsrmFetchAttempt(null, rateLimited = (code == 429 || code == HttpURLConnection.HTTP_UNAVAILABLE), shouldTrySimplified = false)
            }
            val contentLength = conn.contentLengthLong
            if (contentLength > MAX_HTTP_BODY_BYTES) {
                DataNetSecurity.drainQuietly(conn.inputStream)
                return OsrmFetchAttempt(null, rateLimited = false, shouldTrySimplified = true)
            }
            val bytes = DataNetSecurity.readBounded(
                conn.inputStream, MAX_HTTP_BODY_BYTES, maxDurationMs = HTTP_READ_DEADLINE_MS, expectedContentLength = contentLength
            ) ?: return OsrmFetchAttempt(null, rateLimited = false, shouldTrySimplified = true)
            if (!isStillCurrent()) return OsrmFetchAttempt(null, rateLimited = false, shouldTrySimplified = false)
            keepAliveReusable = !closed
            val parsed = parseOsrmRouteJson(String(bytes, StandardCharsets.UTF_8))
            OsrmFetchAttempt(parsed, rateLimited = false, shouldTrySimplified = parsed == null)
        } catch (e: Exception) {
            DataNetSecurity.warn(TAG, "OSRM request failed: ${e.javaClass.simpleName}")
            OsrmFetchAttempt(null, rateLimited = false, shouldTrySimplified = false)
        } finally {
            if (!keepAliveReusable || closed) conn?.disconnect()
        }
    }

    private fun openSecureConnection(urlStr: String, accept: String): HttpsURLConnection =
        DataNetSecurity.openVerifiedHttpsConnection(
            urlStr = urlStr, connectTimeoutMs = HTTP_CONNECT_TIMEOUT_MS, readTimeoutMs = HTTP_READ_TIMEOUT_MS,
            userAgent = DataNetSecurity.DEFAULT_USER_AGENT, accept = accept
        )

    private fun readPersistedRoute(): ActiveRouteState.Active? = synchronized(fileIoLock) {
        val bytes = AtomicJsonFileStore.readBoundedRegularBytes(routeFile, MAX_HTTP_BODY_BYTES) ?: return null
        decodeRouteJson(String(bytes, StandardCharsets.UTF_8))
    }

    private fun writePersistedRoute(expectedGen: Long, expectedPersistVersion: Long, state: ActiveRouteState.Active) {
        try {
            val parent = AtomicJsonFileStore.prepareSafeWriteParent(routeFile) ?: return
            val encoded = encodeRouteJson(state).toByteArray(StandardCharsets.UTF_8)
            if (encoded.size > MAX_HTTP_BODY_BYTES) return
            DataFileSecurity.reapStaleTempFiles(parent, routeFile.name)
            val tmp = DataFileSecurity.uniqueTempFile(parent, routeFile.name)
            var tmpCreated = false
            try {
                // Encode + write + fsync unique temp file OUTSIDE fileIoLock so clearRoute()/GPS never stall on eMMC sync.
                AtomicJsonFileStore.writeTempFileFsynced(tmp, encoded, onCreated = { tmpCreated = true }, onBeforeSync = onBeforeTempSync)
                if (commitPersistedRouteLocked(parent, tmp, expectedGen, expectedPersistVersion)) tmpCreated = false
            } finally {
                if (tmpCreated) AtomicJsonFileStore.deleteRegularFileNoFollow(tmp)
            }
        } catch (e: Exception) {
            DataNetSecurity.warn(TAG, "Persisted route write failed: ${e.javaClass.simpleName}")
        }
    }

    private fun commitPersistedRouteLocked(
        parent: File, tmp: File, expectedGen: Long, expectedPersistVersion: Long
    ): Boolean = synchronized(fileIoLock) {
        val stillCurrent = synchronized(stateLock) {
            !closed && expectedGen == requestGeneration &&
                persistVersion == expectedPersistVersion &&
                _activeRoute.value is ActiveRouteState.Active
        }
        if (!stillCurrent) return false
        AtomicJsonFileStore.commitTempFileToTarget(parent, tmp, routeFile)
    }

    companion object {
        private const val TAG = "RouteRepository"
        private const val ROUTE_FILE_NAME = "active_route.json"
        private const val ROUTE_SCHEMA_VERSION = 1
        private const val DEFAULT_ROUTE_LABEL = "Маршрут"
        private const val HTTP_CONNECT_TIMEOUT_MS = 3_000
        private const val HTTP_READ_TIMEOUT_MS = 4_500
        private const val HTTP_READ_DEADLINE_MS = 15_000L
        private const val MAX_HTTP_BODY_BYTES = 128 * 1024
        private const val MAX_REDIRECT_HOPS = 3
        private const val MAX_URL_LEN = 2_048
        internal const val MAX_ROUTE_DISTANCE_METERS = 50_000_000.0
        internal const val MAX_ROUTE_DURATION_SECONDS = 2_592_000
        private const val OFF_ROUTE_REROUTE_COOLDOWN_MS = 15_000L
        private const val OFFLINE_UPGRADE_COOLDOWN_MS = 30_000L
        private val OSRM_BACKOFF_STEPS_MS = longArrayOf(30_000L, 60_000L, 120_000L, 300_000L)
        private const val OFFLINE_EST_SPEED_MPS = 13.89

        private fun hasControlChars(s: String): Boolean =
            s.any { it < ' ' || it == '\u007F' || it.isISOControl() }

        internal fun sanitizeRouteLabel(raw: String?): String =
            DataTextSanitizer.sanitizeDisplayText(raw, maxLen = 64, maxScanChars = 512)
                .ifEmpty { DEFAULT_ROUTE_LABEL }

        internal fun parseOsrmRouteJson(json: String): OsrmRouteParsed? {
            if (json.isBlank() || json.length > MAX_HTTP_BODY_BYTES) return null
            if (!DataJsonSecurity.isSafeJsonObject(json)) return null
            return runCatching {
                val root = JSONObject(json)
                if (!root.optString("code", "").equals("Ok", ignoreCase = true)) return null
                val first = root.optJSONArray("routes")?.takeIf { it.length() > 0 }?.optJSONObject(0) ?: return null
                val coords = RouteGeometryMath.decodePolyline5(first.optString("geometry", ""))
                if (coords.size < 4) return null
                val dist = first.optDouble("distance", Double.NaN)
                val dur = first.optDouble("duration", Double.NaN)
                if (!dist.isFinite() || dist <= 0.0 || dist > MAX_ROUTE_DISTANCE_METERS ||
                    !dur.isFinite() || dur < 0.0 || dur > MAX_ROUTE_DURATION_SECONDS.toDouble()
                ) return null
                OsrmRouteParsed(coords, dist, dur.roundToInt().coerceIn(0, MAX_ROUTE_DURATION_SECONDS))
            }.getOrNull()
        }

        internal fun encodeRouteJson(state: ActiveRouteState.Active): String = JSONObject().apply {
            put("schemaVersion", ROUTE_SCHEMA_VERSION); put("label", sanitizeRouteLabel(state.label))
            put("destLat", DataJsonSecurity.canonicalizeZero(state.destLat))
            put("destLon", DataJsonSecurity.canonicalizeZero(state.destLon))
            put("polyline", encodePolyline5(state.coordsLatLon))
            put("totalDistMeters", DataJsonSecurity.canonicalizeZero(state.totalDistMeters))
            put("remainingDistMeters", DataJsonSecurity.canonicalizeZero(state.remainingDistMeters))
            put("etaSeconds", state.etaSeconds); put("remainingEtaSeconds", state.remainingEtaSeconds)
            put("progressSegmentIndex", state.progressSegmentIndex)
            put("isOfflineFallback", state.isOfflineFallback); put("isOffRoute", state.isOffRoute)
            put("updatedAtMs", state.updatedAtMs)
        }.toString()

        internal fun decodeRouteJson(json: String): ActiveRouteState.Active? {
            if (json.isBlank() || json.length > MAX_HTTP_BODY_BYTES) return null
            if (!DataJsonSecurity.isSafeJsonObject(json)) return null
            return runCatching {
                val obj = JSONObject(json)
                if (DataJsonSecurity.optExactInt(obj, "schemaVersion", -1) != ROUTE_SCHEMA_VERSION) return null
                val destLat = DataJsonSecurity.canonicalizeZero(obj.optDouble("destLat", Double.NaN))
                val destLon = DataJsonSecurity.canonicalizeZero(obj.optDouble("destLon", Double.NaN))
                if (!isValidCoord(destLat, destLon)) return null
                val coords = RouteGeometryMath.decodePolyline5(obj.optString("polyline", ""))
                val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
                if (coords.size < 4 || cum.size < 2) return null
                val fallbackTotal = cum.last().toDouble().coerceAtMost(MAX_ROUTE_DISTANCE_METERS)
                val parsedTotal = obj.optDouble("totalDistMeters", fallbackTotal)
                    .takeIf { it.isFinite() && it > 0.0 && it <= MAX_ROUTE_DISTANCE_METERS } ?: fallbackTotal
                val totalDist = DataJsonSecurity.canonicalizeZero(
                    maxOf(parsedTotal, fallbackTotal).coerceAtMost(MAX_ROUTE_DISTANCE_METERS)
                )
                val remDist = DataJsonSecurity.canonicalizeZero(
                    obj.optDouble("remainingDistMeters", totalDist)
                        .takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(totalDist) ?: totalDist
                )
                val rawEta = obj.optDouble("etaSeconds", 0.0)
                val etaSec = if (rawEta.isFinite() && rawEta >= 0.0) {
                    rawEta.coerceAtMost(MAX_ROUTE_DURATION_SECONDS.toDouble()).roundToInt()
                } else 0
                val rawRemEta = obj.optDouble("remainingEtaSeconds", etaSec.toDouble())
                val remEtaSec = if (rawRemEta.isFinite() && rawRemEta >= 0.0) {
                    rawRemEta.coerceAtMost(etaSec.toDouble()).roundToInt().coerceIn(0, etaSec)
                } else etaSec
                val maxSeg = (coords.size / 2 - 2).coerceAtLeast(0)
                val rawLabel = if (obj.has("label") && !obj.isNull("label")) obj.optString("label", "") else null
                ActiveRouteState.Active(
                    label = sanitizeRouteLabel(rawLabel),
                    destLat = destLat, destLon = destLon, coordsLatLon = coords, cumDistMeters = cum,
                    totalDistMeters = totalDist, remainingDistMeters = remDist,
                    etaSeconds = etaSec, remainingEtaSeconds = remEtaSec,
                    progressSegmentIndex = DataJsonSecurity.optSaturatedInt(obj, "progressSegmentIndex", 0).coerceIn(0, maxSeg),
                    isOfflineFallback = obj.optBoolean("isOfflineFallback", false),
                    isOffRoute = obj.optBoolean("isOffRoute", false),
                    updatedAtMs = DataJsonSecurity.optSaturatedLong(obj, "updatedAtMs", 0L).coerceAtLeast(0L)
                )
            }.getOrNull()
        }

        internal fun resolveAllowedRedirect(baseUrl: String, locationHeader: String?): String? {
            if (baseUrl.isBlank() || locationHeader.isNullOrBlank()) return null
            if (hasControlChars(baseUrl) || hasControlChars(locationHeader)) return null
            val cleanBase = baseUrl.trim(' ')
            val cleanLoc = locationHeader.trim(' ')
            if (cleanBase.isEmpty() || cleanLoc.isEmpty() ||
                cleanBase.length > MAX_URL_LEN || cleanLoc.length > MAX_URL_LEN
            ) return null
            return runCatching {
                val base = URI(cleanBase)
                if (!base.scheme.equals("https", ignoreCase = true) ||
                    base.rawUserInfo != null || base.userInfo != null ||
                    (base.port != -1 && base.port != 443) ||
                    !YandexLinkParser.isAllowedRedirectHost(base.host)
                ) return null
                val resolved = base.resolve(cleanLoc)
                if (!resolved.scheme.equals("https", ignoreCase = true) ||
                    resolved.rawUserInfo != null || resolved.userInfo != null ||
                    (resolved.port != -1 && resolved.port != 443) ||
                    !YandexLinkParser.isAllowedRedirectHost(resolved.host)
                ) return null
                resolved.toASCIIString().takeIf { it.length <= MAX_URL_LEN && !hasControlChars(it) }
            }.getOrNull()
        }

        private fun encodePolyline5(coordsLatLon: DoubleArray): String {
            if (coordsLatLon.size < 2 || (coordsLatLon.size and 1) != 0) return ""
            val sb = StringBuilder(coordsLatLon.size * 4)
            var prevLat = 0L; var prevLon = 0L
            fun appendSigned(delta: Long) {
                var v = if (delta < 0L) (delta shl 1).inv() else (delta shl 1)
                while (v >= 0x20L) { sb.append((((0x20L or (v and 0x1FL)) + 63L).toInt()).toChar()); v = v ushr 5 }
                sb.append(((v + 63L).toInt()).toChar())
            }
            for (i in 0 until coordsLatLon.size / 2) {
                val latE5 = (coordsLatLon[i * 2] * 1e5).roundToLong()
                val lonE5 = (coordsLatLon[i * 2 + 1] * 1e5).roundToLong()
                appendSigned(latE5 - prevLat); appendSigned(lonE5 - prevLon)
                prevLat = latE5; prevLon = lonE5
            }
            return sb.toString()
        }

        private fun isValidCoord(lat: Double, lon: Double): Boolean = YandexLinkParser.isValidCoord(lat, lon)
    }
}
