package tools.hulauncher.data

import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import tools.hulauncher.automotive.RoutePayloadCodec
import tools.hulauncher.automotive.RoutePersistenceRecord
import tools.hulauncher.automotive.TwoGisAndDeepLinkParser
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.YandexLinkParser
import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Objects
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.math.roundToInt

@Immutable
sealed interface ActiveRouteState {
    data object Idle : ActiveRouteState
    data class Loading(val label: String) : ActiveRouteState
    data class Active(
        val label: String, val destLat: Double, val destLon: Double,
        val coordsLatLon: DoubleArray, val cumDistMeters: FloatArray,
        val totalDistMeters: Double, val remainingDistMeters: Double,
        val etaSeconds: Int, val remainingEtaSeconds: Int,
        val progressSegmentIndex: Int, val isOfflineFallback: Boolean,
        val isOffRoute: Boolean, val updatedAtMs: Long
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

internal data class OsrmRouteParsed(val coordsLatLon: DoubleArray, val distanceMeters: Double, val durationSeconds: Int) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is OsrmRouteParsed && (coordsLatLon === other.coordsLatLon || coordsLatLon.contentEquals(other.coordsLatLon)) &&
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
    private val osrmConnectionOpener: ((String) -> HttpsURLConnection)?,
    private val onRouteError: ((String) -> Unit)? = null
) : Closeable {
    internal constructor(
        filesDir: File, scope: CoroutineScope, nowMonoMs: () -> Long, nowEpochMs: () -> Long,
        osrmFetcher: ((Double, Double, Double, Double) -> OsrmRouteParsed?)?,
        onBeforeTempSync: (() -> Unit)?, redirectConnectionOpener: ((String) -> HttpsURLConnection)?,
        osrmConnectionOpener: ((String) -> HttpsURLConnection)?
    ) : this(filesDir, scope, nowMonoMs, nowEpochMs, osrmFetcher, onBeforeTempSync, redirectConnectionOpener, osrmConnectionOpener, null)

    internal constructor(
        filesDir: File, scope: CoroutineScope, nowMonoMs: () -> Long, nowEpochMs: () -> Long,
        osrmFetcher: ((Double, Double, Double, Double) -> OsrmRouteParsed?)?,
        onBeforeTempSync: (() -> Unit)? = null, redirectConnectionOpener: ((String) -> HttpsURLConnection)? = null
    ) : this(filesDir, scope, nowMonoMs, nowEpochMs, osrmFetcher, onBeforeTempSync, redirectConnectionOpener, null, null)

    constructor(
        filesDir: File, scope: CoroutineScope, onRouteError: ((String) -> Unit)?
    ) : this(filesDir, scope, { SystemClock.elapsedRealtime() }, { System.currentTimeMillis() }, null, null, null, null, onRouteError)

    constructor(
        filesDir: File, scope: CoroutineScope,
        nowMonoMs: () -> Long = { SystemClock.elapsedRealtime() },
        nowEpochMs: () -> Long = { System.currentTimeMillis() }
    ) : this(filesDir, scope, nowMonoMs, nowEpochMs, null, null, null, null, null)

    // Strict lock order: fileIoLock -> stateLock (NEVER acquire fileIoLock while holding stateLock)
    private val fileIoLock = Any(); private val stateLock = Any()
    private val fileIoDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val routeFile = File(filesDir, ROUTE_FILE_NAME)
    private val _activeRoute = MutableStateFlow<ActiveRouteState>(ActiveRouteState.Idle)
    val activeRoute: StateFlow<ActiveRouteState> = _activeRoute.asStateFlow()
    private var activeJob: Job? = null; private var rerouteJob: Job? = null; private var restoreJob: Job? = null
    private val pendingIoLatches = ArrayList<CountDownLatch>(4)
    private val activeConnections = HashSet<HttpsURLConnection>(4)
    private val lastOsrmHostRequestRealMonoMs = HashMap<String, Long>(4)
    private val osrmHostBackoffUntilMonoMs = HashMap<String, Long>(4)
    private val osrmHostFailures = HashMap<String, Int>(4)
    private var requestGeneration = 0L; private var persistVersion = 0L
    private var lastRerouteMonoMs = Long.MIN_VALUE; private var lastFixMonoMs = Long.MIN_VALUE
    private var consecutiveOsrmFailures = 0
    @Volatile private var rateLimitBackoffUntilMonoMs = 0L
    @Volatile private var closed = false
    @Volatile internal var mainThreadCheckForTest: (() -> Boolean)? = null
    private fun isOnMainThread(): Boolean = mainThreadCheckForTest?.invoke() ?: runCatching { Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)

    init {
        restoreJob = scope.launch(Dispatchers.IO) {
            val restored = readPersistedRoute() ?: return@launch
            synchronized(stateLock) {
                if (!closed && requestGeneration == 0L && _activeRoute.value === ActiveRouteState.Idle) _activeRoute.value = restored
            }
        }
    }

    internal suspend fun awaitInitialRestoreForTest() { restoreJob?.join() }

    private var pendingFallbackRoute: ActiveRouteState.Active? = null

    fun ingestSharedTarget(rawText: String?, currentLat: Double, currentLon: Double): Boolean {
        if (closed) return false
        val parsed = TwoGisAndDeepLinkParser.parseSharedLink(rawText)?.target
        if (parsed == null) {
            onRouteError?.invoke("Не удалось распознать ссылку маршрута")
            return false
        }
        val loadingLabel = sanitizeRouteLabel(parsed.label)
        val (jobToStart, connsToDisconnect) = synchronized(stateLock) {
            if (closed) return false
            val priorActive = (_activeRoute.value as? ActiveRouteState.Active) ?: pendingFallbackRoute
            val conns = cancelJobsLocked()
            pendingFallbackRoute = priorActive
            lastClearedRoute = null; lastClearedMonoMs = Long.MIN_VALUE; lastFixMonoMs = Long.MIN_VALUE
            _activeRoute.value = ActiveRouteState.Loading(loadingLabel)
            val gen = requestGeneration
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                runIngestRouteJob(gen, parsed, loadingLabel, currentLat, currentLon, priorActive)
            }
            activeJob = job; job to conns
        }
        disconnectAllQuietly(connsToDisconnect)
        jobToStart.start()
        return true
    }

    private suspend fun runIngestRouteJob(
        gen: Long, parsed: tools.hulauncher.domain.ParsedRouteTarget, loadingLabel: String,
        currentLat: Double, currentLon: Double, priorActive: ActiveRouteState.Active?
    ) {
        var committed = false; var cancelled = false; var errMsg = "Не удалось построить маршрут"
        try {
            kotlin.coroutines.coroutineContext.ensureActive()
            val isStillCurrent = { isGenerationCurrent(gen) }
            val resolved = if (parsed.shortLinkUrl != null) {
                errMsg = "Не удалось открыть короткую ссылку маршрута"
                resolveShortLink(parsed.shortLinkUrl, parsed.label, isStillCurrent)
            } else parsed
            if (resolved == null || !isValidCoord(resolved.destLat, resolved.destLon)) return
            val (fromLat, fromLon) = resolveOriginCoords(resolved, currentLat, currentLon)
            kotlin.coroutines.coroutineContext.ensureActive()
            if (fromLat == resolved.destLat && fromLon == resolved.destLon) {
                errMsg = "Точка назначения совпадает с текущим положением"; return
            }
            val nextLabel = sanitizeRouteLabel(resolved.label.ifBlank { loadingLabel })
            errMsg = "Не удалось построить маршрут"
            val nextState = computeRouteState(gen, nextLabel, fromLat, fromLon, resolved.destLat, resolved.destLon, isStillCurrent) ?: return
            kotlin.coroutines.coroutineContext.ensureActive()
            commitRouteIfCurrent(gen, nextState, resetRerouteStamp = true)
            committed = true
        } catch (ce: kotlinx.coroutines.CancellationException) {
            cancelled = true; throw ce
        } catch (_: Exception) {
            // Fail closed: finally restores prior active route without deleting active_route.json.
        } finally {
            if (!committed && !cancelled) restorePriorOrIdleIfCurrent(gen, priorActive, errMsg)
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
        val polyTotal = cur.cumDistMeters.lastOrNull()?.toDouble() ?: 0.0
        val rawRem = snap.remainingMeters.takeIf { it.isFinite() }
        val scaledRem = when {
            rawRem == null -> cur.totalDistMeters
            polyTotal > 1e-3 && polyTotal < cur.totalDistMeters ->
                (rawRem * (cur.totalDistMeters / polyTotal)).coerceIn(0.0, cur.totalDistMeters)
            else -> rawRem.coerceIn(0.0, cur.totalDistMeters)
        }
        val clampedRemDist = DataJsonSecurity.canonicalizeZero(scaledRem)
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
        val (clearGen, latch, conns) = synchronized(stateLock) {
            val active = _activeRoute.value as? ActiveRouteState.Active
            lastClearedRoute = active
            lastClearedMonoMs = if (active != null) nowMonoMs() else Long.MIN_VALUE
            resetToIdleLocked(allowAsyncWhenClosed = false)
        }
        disconnectAllQuietly(conns)
        dispatchDeleteRoute(clearGen, latch)
    }

    fun undoClearedRoute(windowMs: Long = 5_000L): Boolean {
        val (nextGen, nextPersistVersion, prev, latch) = synchronized(stateLock) {
            val candidate = lastClearedRoute ?: return false
            if (closed || _activeRoute.value !== ActiveRouteState.Idle) return false
            val elapsed = nowMonoMs() - lastClearedMonoMs
            lastClearedRoute = null; lastClearedMonoMs = Long.MIN_VALUE
            if (elapsed !in 0L..windowMs) return false
            val gen = ++requestGeneration; val pVer = ++persistVersion
            _activeRoute.value = candidate
            UndoRestorePlan(gen, pVer, candidate, createIoLatchIfActiveLocked())
        }
        if (latch == null) dispatchFileIoOffMain { writePersistedRoute(nextGen, nextPersistVersion, prev) }
        else dispatchAsyncFileIo(latch) { writePersistedRoute(nextGen, nextPersistVersion, prev) }
        return true
    }

    private data class UndoRestorePlan(
        val gen: Long, val persistVersion: Long, val route: ActiveRouteState.Active, val latch: CountDownLatch?
    )

    private fun clearRouteIfGeneration(expectedGen: Long, fixMonoMs: Long) {
        val (clearGen, latch, conns) = synchronized(stateLock) {
            if (closed || requestGeneration != expectedGen) return
            if (lastFixMonoMs != Long.MIN_VALUE && fixMonoMs < lastFixMonoMs) return
            lastClearedRoute = null; lastClearedMonoMs = Long.MIN_VALUE
            resetToIdleLocked(allowAsyncWhenClosed = true)
        }
        disconnectAllQuietly(conns)
        dispatchDeleteRoute(clearGen, latch)
    }

    private fun resetToIdleLocked(allowAsyncWhenClosed: Boolean): Triple<Long, CountDownLatch?, List<HttpsURLConnection>> {
        val activeConns = cancelJobsLocked()
        pendingFallbackRoute = null
        lastRerouteMonoMs = Long.MIN_VALUE; lastFixMonoMs = Long.MIN_VALUE
        _activeRoute.value = ActiveRouteState.Idle
        val latch = if ((!allowAsyncWhenClosed && closed) || !scope.isActive) null else createIoLatchIfActiveLocked()
        return Triple(requestGeneration, latch, activeConns)
    }

    private fun createIoLatchIfActiveLocked(): CountDownLatch? =
        if (!scope.isActive) null else CountDownLatch(1).also { pendingIoLatches.add(it) }

    private fun dispatchDeleteRoute(clearGen: Long, latch: CountDownLatch?) {
        if (latch == null) dispatchFileIoOffMain { deletePersistedRouteIfGeneration(clearGen) }
        else dispatchAsyncFileIo(latch) { deletePersistedRouteIfGeneration(clearGen) }
    }

    private fun dispatchFileIoOffMain(block: () -> Unit) {
        if (!isOnMainThread()) { block(); return }
        val latch = synchronized(stateLock) { CountDownLatch(1).also { pendingIoLatches.add(it) } }
        val runBlock = { try { block() } finally { synchronized(stateLock) { pendingIoLatches.remove(latch) }; latch.countDown() } }
        if (!runCatching { fileIoDispatcher.dispatch(EmptyCoroutineContext) { runBlock() }; true }.getOrDefault(false)) {
            synchronized(stateLock) { pendingIoLatches.remove(latch) }; latch.countDown()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun dispatchAsyncFileIo(latch: CountDownLatch, block: () -> Unit) {
        val runBlock = { try { block() } finally { synchronized(stateLock) { pendingIoLatches.remove(latch) }; latch.countDown() } }
        val launched = runCatching { scope.launch(fileIoDispatcher, start = CoroutineStart.ATOMIC) { runBlock() }; true }.getOrDefault(false)
        if (!launched) {
            val offloaded = isOnMainThread() && runCatching { fileIoDispatcher.dispatch(EmptyCoroutineContext) { runBlock() }; true }.getOrDefault(false)
            if (!offloaded) runBlock()
        }
    }

    internal fun awaitPendingDeleteForTest(timeoutMs: Long = 3_000L): Boolean {
        val latches = synchronized(stateLock) { pendingIoLatches.toList() }
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        return latches.all {
            val remNs = (deadlineNs - System.nanoTime()).coerceAtLeast(1L)
            it.await(remNs, TimeUnit.NANOSECONDS)
        }
    }

    private fun deletePersistedRouteIfGeneration(clearGen: Long) {
        synchronized(fileIoLock) {
            val stillCleared = synchronized(stateLock) {
                requestGeneration == clearGen || (closed && _activeRoute.value == ActiveRouteState.Idle)
            }
            if (!stillCleared) return
            runCatching { AtomicJsonFileStore.deleteFileAndBackupNoFollow(routeFile) }
        }
    }

    private fun restorePriorOrIdleIfCurrent(gen: Long, priorActive: ActiveRouteState.Active?, errMsg: String) {
        val notify = synchronized(stateLock) {
            if (!closed && gen == requestGeneration) {
                pendingFallbackRoute = null
                _activeRoute.value = priorActive ?: ActiveRouteState.Idle
                true
            } else false
        }
        if (notify) onRouteError?.invoke(errMsg)
    }

    private fun isGenerationCurrent(gen: Long): Boolean = synchronized(stateLock) { !closed && requestGeneration == gen }

    fun buildYandexMapsUri(currentLat: Double?, currentLon: Double?): String? =
        (_activeRoute.value as? ActiveRouteState.Active)?.let { YandexLinkParser.buildYandexMapsRouteUri(currentLat, currentLon, it.destLat, it.destLon).ifEmpty { null } }
    fun buildYandexNaviUri(currentLat: Double?, currentLon: Double?): String? =
        (_activeRoute.value as? ActiveRouteState.Active)?.let { TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(it.destLat, it.destLon, currentLat, currentLon).ifEmpty { null } }
    fun buildTwoGisUri(currentLat: Double?, currentLon: Double?): String? =
        (_activeRoute.value as? ActiveRouteState.Active)?.let { TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(it.destLat, it.destLon, currentLat, currentLon).ifEmpty { null } }

    override fun close() {
        val (latches, conns) = synchronized(stateLock) {
            closed = true
            lastClearedRoute = null; lastClearedMonoMs = Long.MIN_VALUE
            val activeConns = cancelJobsLocked()
            pendingIoLatches.toList() to activeConns
        }
        disconnectAllQuietly(conns)
        val deadlineNs = System.nanoTime() + 2_000_000_000L
        for (latch in latches) {
            val remNs = deadlineNs - System.nanoTime()
            if (remNs <= 0L) break
            try { latch.await(remNs, TimeUnit.NANOSECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
    }

    private fun cancelJobsLocked(): List<HttpsURLConnection> {
        requestGeneration++; persistVersion++
        restoreJob?.cancel(); activeJob?.cancel(); rerouteJob?.cancel()
        restoreJob = null; activeJob = null; rerouteJob = null
        val conns = activeConnections.toList()
        activeConnections.clear()
        return conns
    }

    private fun disconnectAllQuietly(conns: List<HttpsURLConnection>) {
        if (conns.isEmpty()) return
        if (isOnMainThread()) {
            val dispatched = runCatching {
                Dispatchers.IO.dispatch(EmptyCoroutineContext) { for (c in conns) runCatching { c.disconnect() } }; true
            }.getOrDefault(false)
            if (dispatched) return
        }
        for (c in conns) runCatching { c.disconnect() }
    }

    private fun commitRouteIfCurrent(expectedGen: Long, next: ActiveRouteState.Active, resetRerouteStamp: Boolean) {
        val publishFirst = next.isOfflineFallback || onBeforeTempSync != null
        val myPersistVersion = synchronized(stateLock) {
            if (closed || expectedGen != requestGeneration) -1L else {
                if (publishFirst) applyActiveRouteLocked(next, resetRerouteStamp)
                ++persistVersion
            }
        }
        if (myPersistVersion < 0L) return
        writePersistedRoute(expectedGen, myPersistVersion, next)
        if (!publishFirst) synchronized(stateLock) {
            if (!closed && expectedGen == requestGeneration && persistVersion == myPersistVersion) applyActiveRouteLocked(next, resetRerouteStamp)
        }
    }

    private fun applyActiveRouteLocked(next: ActiveRouteState.Active, resetRerouteStamp: Boolean) {
        pendingFallbackRoute = null; lastClearedRoute = null; lastClearedMonoMs = Long.MIN_VALUE; _activeRoute.value = next
        if (resetRerouteStamp) { lastRerouteMonoMs = nowMonoMs(); lastFixMonoMs = Long.MIN_VALUE }
    }

    private fun resetOsrmBackoff(expectedGen: Long) {
        synchronized(stateLock) {
            if (closed || requestGeneration != expectedGen) return
            consecutiveOsrmFailures = 0; rateLimitBackoffUntilMonoMs = 0L
        }
    }

    private fun computeBackoffUntil(delayMs: Long): Long {
        val now = nowMonoMs()
        return if (now > Long.MAX_VALUE - delayMs) Long.MAX_VALUE else now + delayMs
    }

    private fun recordOsrmFailureBackoff(expectedGen: Long, retryAfterMs: Long? = null) {
        synchronized(stateLock) {
            if (closed || requestGeneration != expectedGen) return
            val idx = consecutiveOsrmFailures.coerceIn(0, OSRM_BACKOFF_STEPS_MS.lastIndex)
            if (consecutiveOsrmFailures < OSRM_BACKOFF_STEPS_MS.lastIndex) consecutiveOsrmFailures++
            val until = computeBackoffUntil(maxOf(OSRM_BACKOFF_STEPS_MS[idx], retryAfterMs ?: 0L))
            rateLimitBackoffUntilMonoMs = maxOf(rateLimitBackoffUntilMonoMs, until)
        }
    }

    private fun isOsrmHostBackedOff(host: String): Boolean = synchronized(stateLock) {
        val until = osrmHostBackoffUntilMonoMs[host] ?: return false
        nowMonoMs() < until
    }

    private fun resetOsrmHostBackoff(host: String) = synchronized(stateLock) {
        osrmHostFailures.remove(host); osrmHostBackoffUntilMonoMs.remove(host)
    }

    private fun recordOsrmHostBackoff(host: String, retryAfterMs: Long?) = synchronized(stateLock) {
        val failures = osrmHostFailures[host] ?: 0
        val idx = failures.coerceIn(0, OSRM_BACKOFF_STEPS_MS.lastIndex)
        osrmHostFailures[host] = (failures + 1).coerceAtMost(OSRM_BACKOFF_STEPS_MS.lastIndex)
        val until = computeBackoffUntil(maxOf(OSRM_BACKOFF_STEPS_MS[idx], retryAfterMs ?: 0L))
        osrmHostBackoffUntilMonoMs[host] = maxOf(osrmHostBackoffUntilMonoMs[host] ?: 0L, until)
    }

    private suspend fun requestOsrmRoute(
        expectedGen: Long, fromLat: Double, fromLon: Double, destLat: Double, destLon: Double
    ): OsrmRouteParsed? {
        val canProceed = synchronized(stateLock) {
            !closed && requestGeneration == expectedGen && nowMonoMs() >= rateLimitBackoffUntilMonoMs
        }
        if (!canProceed) return null
        val isStillCurrent = { isGenerationCurrent(expectedGen) }
        val (parsed, retryAfterMs) = if (osrmFetcher != null) {
            osrmFetcher.invoke(fromLat, fromLon, destLat, destLon) to null
        } else {
            fetchOsrmRoute(fromLat, fromLon, destLat, destLon, isStillCurrent)
        }
        if (parsed != null) resetOsrmBackoff(expectedGen) else recordOsrmFailureBackoff(expectedGen, retryAfterMs)
        return parsed
    }

    private suspend fun computeRouteState(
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

    private suspend fun resolveShortLink(initialUrl: String, fallbackLabel: String, isStillCurrent: () -> Boolean): tools.hulauncher.domain.ParsedRouteTarget? {
        return try {
            var currentUrl = initialUrl
            for (hop in 0 until MAX_REDIRECT_HOPS) {
                coroutineContext.ensureActive()
                if (!isStillCurrent() || !RoutePayloadCodec.isAllowedRedirectSource(currentUrl)) return null
                var conn: HttpsURLConnection? = null
                var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
                try {
                    val opened = redirectConnectionOpener?.invoke(currentUrl) ?: openSecureConnection(currentUrl, "text/html,*/*;q=0.5")
                    if (!registerActiveConnection(opened, isStillCurrent)) { runCatching { opened.disconnect() }; return null }
                    conn = opened
                    cancelHandle = coroutineContext[Job]?.invokeOnCompletion { runCatching { opened.disconnect() } }
                    val code = opened.responseCode
                    if (code in 300..399) {
                        val nextUrl = resolveAllowedRedirect(currentUrl, opened.getHeaderField("Location"))
                        if (nextUrl == null || !isStillCurrent()) return null
                        extractResolvedTarget(nextUrl, fallbackLabel)?.let { return it }
                        DataNetSecurity.drainQuietly(runCatching { opened.inputStream }.getOrNull())
                        currentUrl = nextUrl
                    } else {
                        DataNetSecurity.drainQuietly(runCatching { if (code < 400) opened.inputStream else opened.errorStream }.getOrNull())
                        break
                    }
                } finally {
                    cancelHandle?.dispose()
                    unregisterActiveConnection(conn)
                    runCatching { conn?.disconnect() }
                }
            }
            if (!isStillCurrent()) null else extractResolvedTarget(currentUrl, fallbackLabel)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            DataNetSecurity.warn(TAG, "Short-link resolve failed: ${e.javaClass.simpleName}"); null
        }
    }

    private fun registerActiveConnection(conn: HttpsURLConnection, isStillCurrent: () -> Boolean): Boolean =
        synchronized(stateLock) { if (closed || !isStillCurrent()) false else { activeConnections.add(conn); true } }

    private fun unregisterActiveConnection(conn: HttpsURLConnection?) {
        if (conn != null) synchronized(stateLock) { activeConnections.remove(conn) }
    }

    private fun extractResolvedTarget(url: String, fallbackLabel: String) =
        TwoGisAndDeepLinkParser.parseSharedLink(url)?.target
            ?.takeIf { it.shortLinkUrl == null && isValidCoord(it.destLat, it.destLon) }
            ?.let {
                val isGeneric = it.label.isBlank() || it.label == "Точка 2ГИС" || it.label == "Маршрут 2ГИС"
                if (isGeneric && fallbackLabel.isNotBlank()) it.copy(label = fallbackLabel) else it
            }

    private class OsrmFetchAttempt(
        val parsed: OsrmRouteParsed?, val rateLimited: Boolean, val shouldTrySimplified: Boolean, val retryAfterMs: Long? = null
    )

    private suspend fun paceOsrmHostRequest(urlStr: String, isStillCurrent: () -> Boolean): Boolean {
        val host = runCatching { URI(urlStr).host?.lowercase(Locale.US) }.getOrNull() ?: return isStillCurrent()
        while (true) {
            coroutineContext.ensureActive()
            if (!isStillCurrent()) return false
            val nowRealMs = System.nanoTime() / 1_000_000L
            val waitMs = synchronized(stateLock) {
                if (closed) return false
                val last = lastOsrmHostRequestRealMonoMs[host]
                val elapsed = if (last == null) OSRM_MIN_HOST_SPACING_MS else nowRealMs - last
                if (elapsed >= OSRM_MIN_HOST_SPACING_MS) {
                    lastOsrmHostRequestRealMonoMs[host] = nowRealMs; 0L
                } else OSRM_MIN_HOST_SPACING_MS - elapsed
            }
            if (waitMs <= 0L) return isStillCurrent()
            delay(waitMs)
        }
    }

    private suspend fun fetchOsrmRoute(
        fromLat: Double, fromLon: Double, destLat: Double, destLon: Double, isStillCurrent: () -> Boolean
    ): Pair<OsrmRouteParsed?, Long?> {
        if (!isStillCurrent() || !isValidCoord(fromLat, fromLon) || !isValidCoord(destLat, destLon)) return null to null
        if (nowMonoMs() < rateLimitBackoffUntilMonoMs) return null to null
        val path = String.format(Locale.US, "%.6f,%.6f;%.6f,%.6f", fromLon, fromLat, destLon, destLat)
        val bases = listOf(
            "routing.openstreetmap.de" to "https://routing.openstreetmap.de/routed-car/route/v1/driving/$path",
            "router.project-osrm.org" to "https://router.project-osrm.org/route/v1/driving/$path"
        )
        var maxRetryAfterMs: Long? = null
        for ((host, base) in bases) {
            if (!isStillCurrent()) return null to null
            if (isOsrmHostBackedOff(host)) continue
            val full = fetchOsrmFromUrl("$base?overview=full&geometries=polyline&steps=false", isStillCurrent)
            if (full.parsed != null) { resetOsrmHostBackoff(host); return full.parsed to null }
            if (full.rateLimited) {
                recordOsrmHostBackoff(host, full.retryAfterMs)
                full.retryAfterMs?.let { r -> maxRetryAfterMs = maxOf(maxRetryAfterMs ?: 0L, r) }
                continue
            }
            if (full.shouldTrySimplified && isStillCurrent()) {
                val simplified = fetchOsrmFromUrl("$base?overview=simplified&geometries=polyline&steps=false", isStillCurrent)
                if (simplified.parsed != null) { resetOsrmHostBackoff(host); return simplified.parsed to null }
                if (simplified.rateLimited) {
                    recordOsrmHostBackoff(host, simplified.retryAfterMs)
                    simplified.retryAfterMs?.let { r -> maxRetryAfterMs = maxOf(maxRetryAfterMs ?: 0L, r) }
                    continue
                }
            }
        }
        return null to maxRetryAfterMs
    }

    private suspend fun fetchOsrmFromUrl(urlStr: String, isStillCurrent: () -> Boolean): OsrmFetchAttempt {
        if (!paceOsrmHostRequest(urlStr, isStillCurrent)) return OsrmFetchAttempt(null, false, false)
        var conn: HttpsURLConnection? = null
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
        var keepAliveReusable = false
        return try {
            val opened = osrmConnectionOpener?.invoke(urlStr) ?: openSecureConnection(urlStr, "application/json")
            if (!registerActiveConnection(opened, isStillCurrent)) {
                runCatching { opened.disconnect() }
                return OsrmFetchAttempt(null, false, false)
            }
            conn = opened
            cancelHandle = coroutineContext[Job]?.invokeOnCompletion { runCatching { opened.disconnect() } }
            val code = opened.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                val isRateLimited = code == 429 || code == HttpURLConnection.HTTP_UNAVAILABLE
                val retryAfterMs = if (isRateLimited) {
                    DataNetSecurity.parseRetryAfterMs(
                        opened.getHeaderField("Retry-After"), nowWallMs = nowEpochMs(),
                        minMs = OSRM_BACKOFF_STEPS_MS[0], maxMs = OSRM_BACKOFF_STEPS_MS.last()
                    )
                } else null
                DataNetSecurity.drainQuietly(opened.errorStream)
                return OsrmFetchAttempt(null, rateLimited = isRateLimited, shouldTrySimplified = false, retryAfterMs = retryAfterMs)
            }
            val contentLength = opened.contentLengthLong
            if (contentLength > MAX_HTTP_BODY_BYTES) {
                DataNetSecurity.drainQuietly(opened.inputStream)
                return OsrmFetchAttempt(null, rateLimited = false, shouldTrySimplified = true)
            }
            val bytes = DataNetSecurity.readBounded(
                opened.inputStream, MAX_HTTP_BODY_BYTES, maxDurationMs = HTTP_READ_DEADLINE_MS, expectedContentLength = contentLength
            ) ?: return OsrmFetchAttempt(null, rateLimited = false, shouldTrySimplified = true)
            if (!isStillCurrent()) return OsrmFetchAttempt(null, rateLimited = false, shouldTrySimplified = false)
            keepAliveReusable = !closed
            val parsed = parseOsrmRouteJson(String(bytes, StandardCharsets.UTF_8))
            OsrmFetchAttempt(parsed, rateLimited = false, shouldTrySimplified = parsed == null)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            DataNetSecurity.warn(TAG, "OSRM request failed: ${e.javaClass.simpleName}")
            OsrmFetchAttempt(null, rateLimited = false, shouldTrySimplified = false)
        } finally {
            cancelHandle?.dispose()
            unregisterActiveConnection(conn)
            if (!keepAliveReusable || closed) runCatching { conn?.disconnect() }
        }
    }

    private fun openSecureConnection(urlStr: String, accept: String): HttpsURLConnection =
        DataNetSecurity.openVerifiedHttpsConnection(
            urlStr = urlStr, connectTimeoutMs = HTTP_CONNECT_TIMEOUT_MS, readTimeoutMs = HTTP_READ_TIMEOUT_MS,
            userAgent = DataNetSecurity.DEFAULT_USER_AGENT, accept = accept, acceptEncoding = "identity"
        )

    private fun readPersistedRoute(): ActiveRouteState.Active? = synchronized(fileIoLock) {
        AtomicJsonFileStore.readAtomicBytes(routeFile, MAX_HTTP_BODY_BYTES)?.let { decodeRouteJson(String(it, StandardCharsets.UTF_8)) }
    }

    private fun writePersistedRoute(expectedGen: Long, expectedPersistVersion: Long, state: ActiveRouteState.Active) {
        try {
            val encoded = encodeRouteJson(state).toByteArray(StandardCharsets.UTF_8)
            if (encoded.size > MAX_HTTP_BODY_BYTES) { deletePersistedRouteIfGeneration(expectedGen); return }
            AtomicJsonFileStore.writeAtomicBytes(
                targetFile = routeFile, bytes = encoded, onBeforeSync = onBeforeTempSync,
                commitRunner = { commit -> commitPersistedRouteLocked(expectedGen, expectedPersistVersion, commit) }
            )
        } catch (e: Exception) {
            DataNetSecurity.warn(TAG, "Persisted route write failed: ${e.javaClass.simpleName}")
        }
    }

    private fun commitPersistedRouteLocked(expectedGen: Long, expectedPersistVersion: Long, commitAction: () -> Boolean): Boolean =
        synchronized(fileIoLock) {
            val stillCurrent = synchronized(stateLock) {
                !closed && expectedGen == requestGeneration && persistVersion == expectedPersistVersion && _activeRoute.value !== ActiveRouteState.Idle
            }
            if (!stillCurrent) false else commitAction()
        }

    companion object {
        private const val TAG = "RouteRepository"; private const val ROUTE_FILE_NAME = "active_route.json"
        private const val DEFAULT_ROUTE_LABEL = "Маршрут"; private const val HTTP_CONNECT_TIMEOUT_MS = 3_000
        private const val HTTP_READ_TIMEOUT_MS = 4_500; private const val HTTP_READ_DEADLINE_MS = 15_000L
        private const val MAX_HTTP_BODY_BYTES = 128 * 1024; private const val MAX_REDIRECT_HOPS = 3
        internal const val MAX_ROUTE_DISTANCE_METERS = 50_000_000.0; internal const val MAX_ROUTE_DURATION_SECONDS = 2_592_000
        private const val OFF_ROUTE_REROUTE_COOLDOWN_MS = 15_000L; private const val OFFLINE_UPGRADE_COOLDOWN_MS = 30_000L
        private const val OSRM_MIN_HOST_SPACING_MS = 1_000L; private const val OFFLINE_EST_SPEED_MPS = 13.89
        private val OSRM_BACKOFF_STEPS_MS = longArrayOf(30_000L, 60_000L, 120_000L, 300_000L)

        internal fun sanitizeRouteLabel(raw: String?): String =
            DataTextSanitizer.sanitizeDisplayText(raw, maxLen = 64, maxScanChars = 512).ifEmpty { DEFAULT_ROUTE_LABEL }

        internal fun parseOsrmRouteJson(json: String): OsrmRouteParsed? =
            RoutePayloadCodec.parseOsrmJson(json)?.let { OsrmRouteParsed(it.coordsLatLon, it.distanceMeters, it.durationSeconds) }
        internal fun encodeRouteJson(s: ActiveRouteState.Active): String = RoutePayloadCodec.encodeRouteJson(
            RoutePersistenceRecord(s.label, s.destLat, s.destLon, s.coordsLatLon, s.cumDistMeters, s.totalDistMeters, s.remainingDistMeters, s.etaSeconds, s.remainingEtaSeconds, s.progressSegmentIndex, s.isOfflineFallback, s.isOffRoute, s.updatedAtMs),
            ::sanitizeRouteLabel
        )
        internal fun decodeRouteJson(json: String): ActiveRouteState.Active? = RoutePayloadCodec.decodeRouteJson(
            json, ::sanitizeRouteLabel, DataJsonSecurity::optSaturatedInt, DataJsonSecurity::optSaturatedLong
        )?.let { r -> ActiveRouteState.Active(r.label, r.destLat, r.destLon, r.coordsLatLon, r.cumDistMeters, r.totalDistMeters, r.remainingDistMeters, r.etaSeconds, r.remainingEtaSeconds, r.progressSegmentIndex, r.isOfflineFallback, r.isOffRoute, r.updatedAtMs) }
        internal fun resolveAllowedRedirect(baseUrl: String, locationHeader: String?): String? = RoutePayloadCodec.resolveAllowedRedirect(baseUrl, locationHeader)
        private fun isValidCoord(lat: Double, lon: Double): Boolean = YandexLinkParser.isValidCoord(lat, lon)
    }
}
