package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.persistence.TripHistoryStore
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.cert.Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection

/**
 * Law-3 Red->Green regression contract suite (Part B — 19 Spec IDs) covering:
 * Group 6 (OsmTileHttpClient/TileDiskCache/TileRepository): LEGAL-002 (P0), BUG-036, CONCURRENCY-014, LEGAL-005, PROTO-021
 * Group 7 (RouteRepository): LEGAL-008, BUG-113, CONCURRENCY-015, CONCURRENCY-016, PERF-009, BUG-112, MATH-009, PROTO-020
 * Group 8 (WeatherRepository/TripHistoryStore): SEC-013 (P0), BUG-037, BUG-038, CONCURRENCY-017, BUG-114, PERF-001
 */
class DataContractsV7PartBTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // =========================================================================
    // Group 6: OsmTileHttpClient & TileDiskCache & TileRepository
    // =========================================================================

    @Test
    fun legal002_osmTileHttpClientNeverTargetsTileOpenstreetmapDe() {
        val httpSrc = readMainSource("data/OsmTileHttpClient.kt")
        val repoSrc = readMainSource("data/TileRepository.kt")
        assertFalse(
            "LEGAL-002: OsmTileHttpClient MUST NOT contain tile.openstreetmap.de",
            httpSrc.contains("tile.openstreetmap.de", ignoreCase = true)
        )
        assertFalse(
            "LEGAL-002: TileRepository comments MUST NOT reference .de mirror",
            repoSrc.contains(".de mirror", ignoreCase = true) || repoSrc.contains("tile.openstreetmap.de", ignoreCase = true)
        )
        val builderMethod = OsmTileHttpClient.Companion::class.java.declaredMethods
            .firstOrNull { it.name.startsWith("buildTileUrls") }
        assertNotNull("OsmTileHttpClient.Companion must expose buildTileUrls(z, x, y)", builderMethod)
        builderMethod!!.isAccessible = true
        val rawUrls = builderMethod.invoke(OsmTileHttpClient.Companion, 12, 3028, 1280) as? List<*>
        assertEquals(listOf("https://tile.openstreetmap.org/12/3028/1280.png"), rawUrls?.map { it.toString() })
    }

    @Test
    fun proto021_osmTileHttpClientBackoffsOn204_401_407_408_451() {
        for (code in listOf(204, 302, 307, 401, 403, 407, 408, 451, 500, 502)) {
            assertTrue("HTTP $code MUST be classified as backoffable", OsmTileHttpClient.isBackoffableHttpStatus(code))
        }
        for (code in listOf(200, 304, 404, 429, 503)) {
            assertFalse("HTTP $code must NOT trigger client-error backoff", OsmTileHttpClient.isBackoffableHttpStatus(code))
        }
    }

    @Test
    fun bug036_osmTileHttpClientTracksNetworksForWifiTo4gFailover() {
        val dir = tmp.newFolder("bug036_net")
        val sp = createInMemorySharedPrefs()
        val callbacks = AtomicInteger(0)
        val client = OsmTileHttpClient(createFakeContext(dir, sp), DataNetSecurity.DEFAULT_USER_AGENT) {
            callbacks.incrementAndGet()
        }
        val onAvail = OsmTileHttpClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("onNetworkHandleAvailable") && it.parameterCount == 1
        }
        val onLost = OsmTileHttpClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("onNetworkHandleLost") && it.parameterCount == 1
        }
        assertNotNull("OsmTileHttpClient must expose onNetworkHandleAvailable(Long)", onAvail)
        assertNotNull("OsmTileHttpClient must expose onNetworkHandleLost(Long)", onLost)
        onAvail!!.isAccessible = true
        onLost!!.isAccessible = true
        try {
            assertFalse("Initially offline before any default network callback", client.isNetworkConnected())

            // 1. Wi-Fi becomes default network
            onAvail.invoke(client, 100L)
            assertTrue("Online on Wi-Fi", client.isNetworkConnected())
            assertEquals("Initial online transition fires onInternetAvailable once", 1, callbacks.get())

            // 2. AOSP registerDefaultNetworkCallback hands over to 4G WITHOUT calling onLost(100L)
            onAvail.invoke(client, 200L)
            assertTrue("Online on 4G after handover", client.isNetworkConnected())
            assertEquals("Wi-Fi -> 4G handover fires onInternetAvailable for retry recovery", 2, callbacks.get())

            // 3. Late stale onLost(100L) for superseded Wi-Fi must NOT drop active 4G or trigger spurious callback
            onLost.invoke(client, 100L)
            assertTrue("Superseded Wi-Fi onLost must NOT drop active 4G", client.isNetworkConnected())
            assertEquals(2, callbacks.get())

            // 4. Active 4G drops -> completely offline! MUST become disconnected and MUST NOT fire onInternetAvailable!
            onLost.invoke(client, 200L)
            assertFalse("Losing active 4G default network MUST transition isNetworkConnected() to false", client.isNetworkConnected())
            assertEquals("Offline transition MUST NOT fire onInternetAvailable()", 2, callbacks.get())

            // 5. 4G reconnects -> online again
            onAvail.invoke(client, 300L)
            assertTrue("Reconnected 4G must restore isNetworkConnected()", client.isNetworkConnected())
            assertEquals(3, callbacks.get())
        } finally {
            client.close()
        }
        val src = readMainSource("data/OsmTileHttpClient.kt")
        assertTrue("OsmTileHttpClient must use registerDefaultNetworkCallback", src.contains("registerDefaultNetworkCallback"))
    }

    @Test
    fun concurrency014_osmTileHttpClientTracksAndDisconnectsActiveConnectionsOnClose() {
        val dir = tmp.newFolder("conc014_osm")
        val sp = createInMemorySharedPrefs()
        val client = OsmTileHttpClient(createFakeContext(dir, sp), DataNetSecurity.DEFAULT_USER_AGENT) { }
        val fetchCond = OsmTileHttpClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("fetchTileConditional") && !it.name.contains("\$default") && it.parameterCount == 6
        }
        assertNotNull("OsmTileHttpClient must expose fetchTileConditional(z,x,y,validators,opener,nowWallMs)", fetchCond)
        fetchCond!!.isAccessible = true
        val openedLatch = CountDownLatch(1)
        val disconnectedLatch = CountDownLatch(1)
        val opener: (String) -> HttpsURLConnection = { urlStr -> BlockingHttpsConnection(urlStr, openedLatch, disconnectedLatch) }
        val nowFn: () -> Long = { 1_800_000_000_000L }
        val worker = Thread {
            fetchCond.invoke(client, 12, 3028, 1280, null, opener, nowFn)
        }.apply { start() }
        assertTrue("fetchTileConditional must open connection on worker thread", openedLatch.await(3, TimeUnit.SECONDS))
        client.close()
        assertTrue(
            "OsmTileHttpClient.close() MUST disconnect active in-flight HttpsURLConnection immediately",
            disconnectedLatch.await(2, TimeUnit.SECONDS)
        )
        worker.join(3_000L)

        // Post-close fetch must fail closed without invoking opener
        val postCloseCalls = AtomicInteger(0)
        val postOpener: (String) -> HttpsURLConnection = {
            postCloseCalls.incrementAndGet(); FakeHttpsConnection(it, 200)
        }
        fetchCond.invoke(client, 12, 3028, 1280, null, postOpener, nowFn)
        assertEquals("Closed OsmTileHttpClient must not open new connections", 0, postCloseCalls.get())
    }

    @Test
    fun legal005_userAgentContactUrlSevenDayRetentionConditional304AndUnwritableCachePause() {
        val expectedUrl = "https://github.com/pavelcanton/drivedeck-os"
        assertTrue(
            "DEFAULT_USER_AGENT must include project contact URL ($expectedUrl), got: ${DataNetSecurity.DEFAULT_USER_AGENT}",
            DataNetSecurity.DEFAULT_USER_AGENT.contains(expectedUrl)
        )
        assertTrue(
            "TileRepository.APP_USER_AGENT must include project contact URL",
            TileRepository.APP_USER_AGENT.contains(expectedUrl)
        )
        val appSrc = readMainSource("LacettiApp.kt")
        assertTrue(
            "LacettiApp must build TileRepository User-Agent with contact URL via DataNetSecurity.buildUserAgent",
            appSrc.contains("DataNetSecurity.buildUserAgent(")
        )

        // 7-day retention floor on TileDiskCache.pruneDirectory: fresh tiles (<7d) protected; expired (>=7d) evicted
        val cacheRoot = tmp.newFolder("legal005_cache")
        val nowMs = 1_800_000_000_000L
        val oneDayMs = 86_400_000L
        val freshTile = File(cacheRoot, "14/100/1.png").apply {
            parentFile?.mkdirs(); writeBytes(ByteArray(2_048) { 1 })
        }
        val oldTile = File(cacheRoot, "14/100/2.png").apply {
            parentFile?.mkdirs(); writeBytes(ByteArray(2_048) { 2 })
        }
        Files.setLastModifiedTime(freshTile.toPath(), FileTime.fromMillis(nowMs - oneDayMs))
        Files.setLastModifiedTime(oldTile.toPath(), FileTime.fromMillis(nowMs - 8L * oneDayMs))

        val deleted = TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 1_024L, maxScanFiles = 100, nowEpochMs = nowMs)
        assertEquals("Only expired (>=7d) tile may be evicted; <7d tile must be retained", 1, deleted)
        assertTrue("Fresh (<7 day) tile MUST survive soft LRU prune", freshTile.exists())
        assertFalse("Expired (>=7 day) tile must be evicted", oldTile.exists())

        // Conditional HTTP 304 revalidation + 7-day floor + unwritable disk cache pause/self-heal behavioral checks
        val sp = createInMemorySharedPrefs()
        val osmClient = OsmTileHttpClient(createFakeContext(cacheRoot, sp), DataNetSecurity.DEFAULT_USER_AGENT) { }
        try {
            val valCls = OsmTileHttpClient::class.java.declaredClasses.firstOrNull { it.simpleName == "CachedTileValidators" }
            val fetchCond = OsmTileHttpClient::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("fetchTileConditional") && !it.name.contains("\$default") && it.parameterCount == 6
            }
            assertNotNull("OsmTileHttpClient must expose CachedTileValidators", valCls)
            assertNotNull("OsmTileHttpClient must expose fetchTileConditional", fetchCond)
            fetchCond!!.isAccessible = true
            val validators = valCls!!.getDeclaredConstructor(String::class.java, String::class.java)
                .apply { isAccessible = true }
                .newInstance("\"v1\"", "Mon, 01 Jan 2026 00:00:00 GMT")
            val sentHeaders = ConcurrentHashMap<String, String>()
            val opener: (String) -> HttpsURLConnection = { urlStr ->
                object : FakeHttpsConnection(urlStr, statusCode = 304, headers = mapOf("Cache-Control" to "max-age=60")) {
                    override fun setRequestProperty(key: String?, value: String?) {
                        if (key != null && value != null) sentHeaders[key] = value
                    }
                }
            }
            val nowFn: () -> Long = { nowMs }
            val r304 = fetchCond.invoke(osmClient, 14, 100, 1, validators, opener, nowFn)!!
            val notMod = r304.javaClass.getMethod("getNotModified").invoke(r304) as Boolean
            val expiresAt = r304.javaClass.getMethod("getExpiresAtEpochMs").invoke(r304) as Long
            assertTrue("HTTP 304 must return notModified=true", notMod)
            assertEquals("\"v1\"", sentHeaders["If-None-Match"])
            assertTrue(
                "Effective cache expiry must honor >= 7-day OSMF floor",
                expiresAt >= nowMs + 7L * oneDayMs
            )
        } finally {
            osmClient.close()
        }

        val freeSpace = AtomicLong(1_024L) // below 32 MiB minimum -> unwritable
        val monoDisk = AtomicLong(1_000L)
        val diskCache = TileDiskCache(
            appContext = createFakeContext(cacheRoot, sp),
            nowMonoMs = { monoDisk.get() },
            usableSpaceProvider = { freeSpace.get() }
        )
        val isWritableFn = TileDiskCache::class.java.declaredMethods.firstOrNull {
            it.name == "isWritableForOnlineCaching" && it.parameterCount == 0
        }
        assertNotNull("TileDiskCache must expose isWritableForOnlineCaching()", isWritableFn)
        diskCache.initForTesting(cacheRoot, isExternal = false)
        assertFalse("writeAtomic must fail when free space < 32 MiB", diskCache.writeAtomic(14, 100, 3, ByteArray(64) { 1 }))
        assertFalse("isWritableForOnlineCaching must pause online fetching after write failure", isWritableFn!!.invoke(diskCache) as Boolean)
        freeSpace.set(128L * 1024L * 1024L)
        monoDisk.addAndGet(35_000L)
        assertTrue("isWritableForOnlineCaching must auto-recover after cooldown once space returns", isWritableFn.invoke(diskCache) as Boolean)
        diskCache.close()

        val repoSrc = readMainSource("data/TileRepository.kt")
        assertTrue("TileRepository must pause online fetches when disk cache is unwritable", repoSrc.contains("isWritableForOnlineCaching"))
    }

    // =========================================================================
    // Group 7: RouteRepository (LEGAL-008, BUG-113, CONCURRENCY-015/016, PERF-009, BUG-112, MATH-009, PROTO-020)
    // =========================================================================

    @Test
    fun legal008_routeRepositoryEnforces1ReqPerSecPreservesBackoffAndHonorsRetryAfter() = runBlocking {
        val dir = tmp.newFolder("legal008_route")
        val mono = AtomicLong(100_000L)
        val wall = AtomicLong(1_700_000_000_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Part 1: overview=full >128KB triggers overview=simplified -> MUST pace >= 1,000 ms on same host
        val requestRealTimesMs = mutableListOf<Long>()
        val requestedUrls = mutableListOf<String>()
        val validOsrmJson = """{"code":"Ok","routes":[{"geometry":"_p~iF~ps|U_ulLnnqC","distance":5200.0,"duration":420.0}]}"""
        val repo1 = RouteRepository(
            filesDir = dir,
            scope = scope,
            nowMonoMs = { mono.get() },
            nowEpochMs = { wall.get() },
            osrmFetcher = null,
            onBeforeTempSync = null,
            redirectConnectionOpener = null,
            osrmConnectionOpener = { urlStr ->
                synchronized(requestedUrls) {
                    requestedUrls.add(urlStr)
                    requestRealTimesMs.add(System.nanoTime() / 1_000_000L)
                }
                if (urlStr.contains("overview=full")) {
                    FakeHttpsConnection(urlStr, statusCode = 200, contentLength = 200_000L, body = ByteArray(0))
                } else {
                    FakeHttpsConnection(urlStr, statusCode = 200, contentLength = validOsrmJson.length.toLong(), body = validOsrmJson.toByteArray())
                }
            }
        )
        assertTrue(repo1.ingestSharedTarget("55.3800, 86.1200", 55.3500, 86.0800))
        var tries = 0
        while (repo1.activeRoute.value !is ActiveRouteState.Active && tries++ < 200) delay(25L)
        assertTrue("Route must resolve via simplified fallback", repo1.activeRoute.value is ActiveRouteState.Active)
        assertEquals("Expected full then simplified request on FOSSGIS", 2, requestedUrls.size)
        val spacingMs = requestRealTimesMs[1] - requestRealTimesMs[0]
        assertTrue("FOSSGIS full->simplified spacing MUST be >= 950ms (1 req/s), got ${spacingMs}ms", spacingMs >= 950L)
        repo1.close()

        // Part 2: HTTP 429 Retry-After: 120 MUST NOT be wiped by new ingestSharedTarget()
        val calls429 = AtomicInteger(0)
        val repo2 = RouteRepository(
            filesDir = tmp.newFolder("legal008_429"),
            scope = scope,
            nowMonoMs = { mono.get() },
            nowEpochMs = { wall.get() },
            osrmFetcher = null,
            onBeforeTempSync = null,
            redirectConnectionOpener = null,
            osrmConnectionOpener = { urlStr ->
                calls429.incrementAndGet()
                FakeHttpsConnection(urlStr, statusCode = 429, headers = mapOf("Retry-After" to "120"))
            }
        )
        assertTrue(repo2.ingestSharedTarget("55.3800, 86.1200", 55.3500, 86.0800))
        tries = 0
        while (repo2.activeRoute.value !is ActiveRouteState.Active && tries++ < 150) delay(20L)
        assertTrue((repo2.activeRoute.value as ActiveRouteState.Active).isOfflineFallback)
        val callsAfterFirst = calls429.get()
        assertEquals(2, callsAfterFirst) // 1 primary + 1 failover attempt to secondary OSRM host

        // Advance only 60s (< 120s Retry-After, > 30s default backoff) and ingest a NEW target -> MUST still respect Retry-After!
        mono.addAndGet(60_000L)
        assertTrue(repo2.ingestSharedTarget("55.3900, 86.1500", 55.3500, 86.0800))
        tries = 0
        while (repo2.activeRoute.value !is ActiveRouteState.Active && tries++ < 150) delay(20L)
        assertTrue((repo2.activeRoute.value as ActiveRouteState.Active).isOfflineFallback)
        assertEquals(
            "ingestSharedTarget MUST preserve active 120s Retry-After backoff (0 extra HTTP calls at +60s)",
            callsAfterFirst,
            calls429.get()
        )
        repo2.close()
        scope.cancel()
    }

    @Test
    fun bug113_lastClearedRouteInvalidatedOnNewIngestCommitArrivalLoadingCancelAndClose() = runBlocking {
        val dir = tmp.newFolder("bug113_route")
        val mono = AtomicLong(10_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val blockSecond = CountDownLatch(1)
        val count = AtomicInteger(0)
        val repo = RouteRepository(
            filesDir = dir,
            scope = scope,
            nowMonoMs = { mono.get() },
            nowEpochMs = { 1_700_000_000_000L },
            osrmFetcher = { fLat, fLon, dLat, dLon ->
                if (count.incrementAndGet() == 2) blockSecond.await(5, TimeUnit.SECONDS)
                OsrmRouteParsed(doubleArrayOf(fLat, fLon, dLat, dLon), 5_000.0, 300)
            }
        )
        assertTrue(repo.ingestSharedTarget("55.38, 86.12", 55.35, 86.08))
        var tries = 0
        while (repo.activeRoute.value !is ActiveRouteState.Active && tries++ < 100) delay(15L)
        // Clear route A -> arms lastClearedRoute
        repo.clearRoute()
        // Ingest route B (enters Loading) -> MUST invalidate lastClearedRoute!
        assertTrue(repo.ingestSharedTarget("55.40, 86.15", 55.35, 86.08))
        // Cancel Loading B -> MUST NOT allow Undo to resurrect unrelated route A!
        repo.clearRoute()
        blockSecond.countDown()
        assertFalse(
            "undoClearedRoute MUST return false after a new route was ingested and cancelled in Loading",
            repo.undoClearedRoute()
        )

        // Also test arrival auto-clear invalidation + close() invalidation
        assertTrue(repo.ingestSharedTarget("55.38, 86.12", 55.35, 86.08))
        tries = 0
        while (repo.activeRoute.value !is ActiveRouteState.Active && tries++ < 100) delay(15L)
        repo.onLocationFix(55.38, 86.12, mono.addAndGet(1_000L)) // arrival auto-clear
        assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
        assertFalse("Arrival auto-clear must NOT arm/retain undoClearedRoute", repo.undoClearedRoute())

        repo.close()
        scope.cancel()
    }

    @Test
    fun concurrency015AndPerf009_undoClearedRouteDispatchesDiskWriteOffCallerThread() = runBlocking {
        val dir = tmp.newFolder("conc015_route")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val enteredBeforeSync = CountDownLatch(1)
        val allowSyncFinish = CountDownLatch(1)
        val syncThreadName = java.util.concurrent.atomic.AtomicReference<String>("")
        val syncCount = AtomicInteger(0)
        val repo = RouteRepository(
            filesDir = dir,
            scope = scope,
            nowMonoMs = { 50_000L },
            nowEpochMs = { 1_700_000_000_000L },
            osrmFetcher = { fLat, fLon, dLat, dLon -> OsrmRouteParsed(doubleArrayOf(fLat, fLon, dLat, dLon), 4_000.0, 240) },
            onBeforeTempSync = {
                if (syncCount.incrementAndGet() == 2) {
                    syncThreadName.set(Thread.currentThread().name)
                    enteredBeforeSync.countDown()
                    allowSyncFinish.await(5, TimeUnit.SECONDS)
                }
            }
        )
        assertTrue(repo.ingestSharedTarget("55.38, 86.12", 55.35, 86.08))
        var tries = 0
        while (syncCount.get() < 1 && tries++ < 100) delay(15L)
        delay(50L)

        repo.clearRoute()
        val callerThread = Thread.currentThread().name
        // If undoClearedRoute ran writePersistedRoute synchronously on caller thread, allowSyncFinish would deadlock for 5s!
        val t0 = System.nanoTime()
        assertTrue("undoClearedRoute must succeed immediately in RAM", repo.undoClearedRoute())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("undoClearedRoute MUST NOT block caller thread on fsync (took ${elapsedMs}ms)", elapsedMs < 1_000L)
        assertTrue("Async undo write must start on background IO thread", enteredBeforeSync.await(3, TimeUnit.SECONDS))
        assertTrue("Async undo write must run off caller thread ($callerThread vs ${syncThreadName.get()})", syncThreadName.get() != callerThread)
        allowSyncFinish.countDown()
        repo.close()
        scope.cancel()
    }

    @Test
    fun concurrency016_routeRepositoryDisconnectsActiveConnectionOnCancelAndClose() = runBlocking {
        val dir = tmp.newFolder("conc016_route")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val openedLatch = CountDownLatch(1)
        val disconnectedLatch = CountDownLatch(1)
        val repo = RouteRepository(
            filesDir = dir,
            scope = scope,
            nowMonoMs = { 10_000L },
            nowEpochMs = { 1_700_000_000_000L },
            osrmFetcher = null,
            onBeforeTempSync = null,
            redirectConnectionOpener = null,
            osrmConnectionOpener = { urlStr ->
                BlockingHttpsConnection(urlStr, openedLatch, disconnectedLatch)
            }
        )
        assertTrue(repo.ingestSharedTarget("55.38, 86.12", 55.35, 86.08))
        assertTrue("Connection must open on IO worker", openedLatch.await(3, TimeUnit.SECONDS))
        repo.clearRoute()
        assertTrue(
            "clearRoute()/cancelJobsLocked() MUST disconnect in-flight HttpsURLConnection immediately",
            disconnectedLatch.await(2, TimeUnit.SECONDS)
        )
        repo.close()
        scope.cancel()
    }

    @Test
    fun bug112_oversizeRouteWriteDeletesStalePersistedActiveRouteJson() = runBlocking {
        val dir = tmp.newFolder("bug112_route")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // Build a route whose polyline JSON exceeds 128 KiB (>30,000 distinct alternating coordinates)
        val hugeCoords = DoubleArray(40_000) { idx ->
            if (idx % 2 == 0) 55.35 + ((idx / 2) % 2) * 0.15 + idx * 1e-6
            else 86.08 + ((idx / 2) % 2) * 0.15 + idx * 1e-6
        }
        val callNum = AtomicInteger(0)
        val repo = RouteRepository(
            filesDir = dir,
            scope = scope,
            nowMonoMs = { 10_000L },
            nowEpochMs = { 1_700_000_000_000L },
            osrmFetcher = { fLat, fLon, dLat, dLon ->
                if (callNum.incrementAndGet() == 1) {
                    OsrmRouteParsed(doubleArrayOf(fLat, fLon, dLat, dLon), 4_000.0, 240)
                } else {
                    OsrmRouteParsed(hugeCoords, 50_000.0, 3_600)
                }
            }
        )
        assertTrue(repo.ingestSharedTarget("55.38, 86.12", 55.35, 86.08))
        val routeFile = File(dir, "active_route.json")
        var tries = 0
        while (!routeFile.exists() && tries++ < 100) delay(20L)
        assertTrue("Initial small route must persist active_route.json", routeFile.exists())

        // Ingest route #2 whose serialized JSON > 128 KiB
        assertTrue(repo.ingestSharedTarget("55.45, 86.25", 55.35, 86.08))
        tries = 0
        while ((repo.activeRoute.value as? ActiveRouteState.Active)?.destLat != 55.45 && tries++ < 150) delay(20L)
        delay(200L)
        repo.close()

        // Reload in a fresh repo: MUST NOT resurrect route #1 (destLat=55.38)!
        val reloaded = RouteRepository(dir, scope, { 20_000L }, { 1_700_000_000_000L }, null)
        reloaded.awaitInitialRestoreForTest()
        val restored = reloaded.activeRoute.value as? ActiveRouteState.Active
        assertFalse(
            "Stale route #1 (55.38) MUST NOT resurrect on restart after oversize route #2",
            restored != null && kotlin.math.abs(restored.destLat - 55.38) < 1e-4
        )
        reloaded.close()
        scope.cancel()
    }

    @Test
    fun math009_routeRepositoryScalesSimplifiedPolylineRemainingDistanceAndEtaSmoothly() = runBlocking {
        val dir = tmp.newFolder("math009_route")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // 2-point chord is ~3,400 m, while road distanceMeters is 10,000 m and etaSeconds is 600s
        val repo = RouteRepository(
            filesDir = dir,
            scope = scope,
            nowMonoMs = { 10_000L },
            nowEpochMs = { 1_700_000_000_000L },
            osrmFetcher = { _, _, _, _ ->
                OsrmRouteParsed(doubleArrayOf(55.3500, 86.0800, 55.3800, 86.0800), 10_000.0, 600)
            }
        )
        assertTrue(repo.ingestSharedTarget("55.3800, 86.0800", 55.3500, 86.0800))
        var tries = 0
        while (repo.activeRoute.value !is ActiveRouteState.Active && tries++ < 100) delay(15L)

        // At exact origin: remainingDistMeters MUST stay ~10,000m (NOT drop to chord ~3,335m!) and ETA ~600s!
        repo.onLocationFix(55.3500, 86.0800, 11_000L)
        val atStart = repo.activeRoute.value as ActiveRouteState.Active
        assertEquals("At origin on simplified polyline, remainingDist must stay 100% (~10000m)", 10_000.0, atStart.remainingDistMeters, 150.0)
        assertEquals("At origin on simplified polyline, remainingEta must stay ~600s", 600, atStart.remainingEtaSeconds)

        // At midpoint: ~5,000m & ~300s
        repo.onLocationFix(55.3650, 86.0800, 12_000L)
        val atMid = repo.activeRoute.value as ActiveRouteState.Active
        assertEquals("At midpoint, remainingDist must scale to ~5000m", 5_000.0, atMid.remainingDistMeters, 250.0)
        assertTrue("At midpoint, remainingEta must scale to ~300s (got ${atMid.remainingEtaSeconds})", atMid.remainingEtaSeconds in 285..315)
        repo.close()
        scope.cancel()
    }

    @Test
    fun proto020_routeRepositoryPassesAcceptEncodingIdentity() {
        val src = readMainSource("data/RouteRepository.kt")
        val fn = src.substringAfter("private fun openSecureConnection").substringBefore("private fun readPersistedRoute")
        assertTrue(
            "RouteRepository.openSecureConnection must pass acceptEncoding = \"identity\"",
            fn.contains("acceptEncoding = \"identity\"")
        )
    }

    // =========================================================================
    // Group 8: WeatherRepository & TripHistoryStore (SEC-013 P0, BUG-037, BUG-038, CONCURRENCY-017, BUG-114, PERF-001)
    // =========================================================================

    @Test
    fun sec013_weatherRepositoryPreValidatesForecastCacheDepthBeforeJsonParse() {
        val dir = tmp.newFolder("sec013_weather")
        val t0 = java.time.LocalDateTime.of(2026, 12, 10, 12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        // 1. Valid schemaVersion=1 envelope WITH a depth-40 nested object (passes org.json if pre-parse guard is removed,
        //    MUST be rejected strictly by maxDepth=32 pre-parse guard!) -> guarantees mechanical Revert-to-Red!
        val depth40 = """{"a":""" .repeat(40) + "1" + "}".repeat(40)
        val validWithDeepExtra = """{"schemaVersion":1,"fetchedAtEpochMs":$t0,"lat":55.35,"lon":86.08,"days":[{"date":"2026-12-10","min":-5,"max":0,"wmo":3,"prob":20,"wind":10,"ice":"NONE"}],"extra":$depth40}"""
        assertTrue(validWithDeepExtra.length < 16 * 1024)
        File(dir, "weather_forecast_5d.json").writeText(validWithDeepExtra, StandardCharsets.UTF_8)

        val src = readMainSource("data/WeatherRepository.kt")
        val loadFn = src.substringAfter("private fun loadCachedDailyForecast").substringBefore("internal fun persistCachedDailyForecast")
        val guardIdx = loadFn.indexOf("isSafeJsonPayload(")
        val parseIdx = loadFn.indexOf("JSONObject(raw)")
        assertTrue(
            "loadCachedDailyForecast must invoke DataJsonSecurity.isSafeJsonPayload(...) strictly BEFORE JSONObject(raw)",
            guardIdx in 0 until parseIdx
        )

        val sp = createInMemorySharedPrefs()
        val prefs = PrefsStore(createFakeContext(dir, sp))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = WeatherRepository(
            context = createFakeContext(dir, sp),
            prefsStore = prefs,
            scope = scope,
            nowWallMs = { t0 },
            nowMonoMs = { 10_000L },
            isOnlineOverride = { false },
            bodyFetcher = null
        )
        assertTrue(
            "Valid envelope containing depth-40 JSON object MUST be rejected before JSONObject parse",
            repo.dailyForecast.value.isEmpty()
        )
        repo.close()

        // 2. Also verify deeply nested 1,500-level malformed cache safely returns emptyList()
        val deepNested = """{"a":""" .repeat(1_500) + "1" + "}".repeat(1_500)
        File(dir, "weather_forecast_5d.json").writeText(deepNested, StandardCharsets.UTF_8)
        val repo2 = WeatherRepository(
            context = createFakeContext(dir, sp),
            prefsStore = prefs,
            scope = scope,
            nowWallMs = { t0 },
            nowMonoMs = { 10_000L },
            isOnlineOverride = { false },
            bodyFetcher = null
        )
        assertTrue("Deeply nested 1,500-level cached forecast JSON must safely fall back to emptyList()", repo2.dailyForecast.value.isEmpty())
        repo2.close()
        scope.cancel()
    }

    @Test
    fun bug037_weatherForecastCacheEnforcesSchemaVersionTtlAndLocationCoherence() = runBlocking {
        val dir = tmp.newFolder("bug037_weather")
        val sp = createInMemorySharedPrefs()
        val prefs = PrefsStore(createFakeContext(dir, sp))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val t0 = java.time.LocalDateTime.of(2026, 12, 10, 12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val body = JSONObject()
            .put("current", JSONObject().put("temperature_2m", -4.0).put("weather_code", 3))
            .put(
                "daily",
                JSONObject()
                    .put("time", JSONArray(listOf("2026-12-10", "2026-12-11", "2026-12-12")))
                    .put("temperature_2m_min", JSONArray(listOf(-8.0, -5.0, -3.0)))
                    .put("temperature_2m_max", JSONArray(listOf(-2.0, 0.0, 2.0)))
                    .put("weather_code", JSONArray(listOf(3, 61, 0)))
            ).toString()

        val repo1 = WeatherRepository(createFakeContext(dir, sp), prefs, scope, { t0 }, { 10_000L }, { true }, { body })
        repo1.refreshIfStale(55.35, 86.08, force = true)
        var tries = 0
        while ((repo1.dailyForecast.value.isEmpty() || repo1.isRefreshing.value) && tries++ < 100) delay(15L)
        assertEquals(3, repo1.dailyForecast.value.size)
        repo1.close()

        val rawCache = File(dir, "weather_forecast_5d.json").readText(StandardCharsets.UTF_8)
        assertTrue("Persisted weather_forecast_5d.json must include schemaVersion & fetchedAtEpochMs & lat/lon",
            rawCache.contains("schemaVersion") && rawCache.contains("fetchedAtEpochMs") && rawCache.contains("lat") && rawCache.contains("lon"))

        // 1. Expired TTL (+48 hours) -> MUST drop cached forecast
        val expiredRepo = WeatherRepository(createFakeContext(dir, sp), prefs, scope, { t0 + 48L * 3_600_000L }, { 20_000L }, { false }, null)
        assertTrue("48h-old cached forecast MUST be dropped on load", expiredRepo.dailyForecast.value.isEmpty())
        expiredRepo.close()

        // 2. Different city (>200 km away, Novosibirsk) via offline GPS travel (weatherLat still Kemerovo, lastLat moved to Novosibirsk!)
        prefs.recordTelemetrySnapshot(lat = 55.03, lon = 82.92)
        PrefsStore.flushPendingBackgroundCommits()
        val traveledPrefs = PrefsStore(createFakeContext(dir, sp))
        val traveledRepo = WeatherRepository(createFakeContext(dir, sp), traveledPrefs, scope, { t0 + 3_600_000L }, { 20_000L }, { false }, null)
        assertTrue("250 km offline GPS travel MUST drop stale Kemerovo forecast on cold start", traveledRepo.dailyForecast.value.isEmpty())
        traveledRepo.close()

        // 3. Different city weather coords + live offline >25 km drift in refreshIfStale
        prefs.recordTelemetrySnapshot(lat = 55.35, lon = 86.08)
        PrefsStore.flushPendingBackgroundCommits()
        val sameCityPrefs = PrefsStore(createFakeContext(dir, sp))
        val liveRepo = WeatherRepository(createFakeContext(dir, sp), sameCityPrefs, scope, { t0 + 3_600_000L }, { 20_000L }, { false }, null)
        assertEquals("Same-city fresh forecast must load", 3, liveRepo.dailyForecast.value.size)
        liveRepo.refreshIfStale(55.03, 82.92, force = false)
        assertTrue("Live >25 km offline travel in refreshIfStale MUST clear stale city forecast", liveRepo.dailyForecast.value.isEmpty())
        liveRepo.close()
        scope.cancel()
    }

    @Test
    fun bug038_weatherForecastPersistEnforcesWriteSide16KiBCap() {
        val dir = tmp.newFolder("bug038_weather")
        val sp = createInMemorySharedPrefs()
        val prefs = PrefsStore(createFakeContext(dir, sp))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = WeatherRepository(createFakeContext(dir, sp), prefs, scope, { 1_700_000_000_000L }, { 10_000L }, { false }, null)
        try {
            val persistMethod = WeatherRepository::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("persistCachedDailyForecast") && it.parameterCount == 4
            }
            assertNotNull("WeatherRepository must expose 4-arg persistCachedDailyForecast(days, fetchedAt, lat, lon)", persistMethod)
            persistMethod!!.isAccessible = true
            val twentyDays = (1..20).map { i ->
                tools.hulauncher.automotive.DailyWeatherForecast(
                    isoDate = "2026-12-%02d".format(i),
                    dayLabelRu = "День $i",
                    tempMinC = -10, tempMaxC = 0, wmoCode = 3,
                    precipProbPct = 20, windMaxKmh = 12,
                    blackIceRisk = tools.hulauncher.domain.BlackIceRisk.NONE
                )
            }
            assertEquals(true, persistMethod.invoke(repo, twentyDays, 1_700_000_000_000L, 55.35, 86.08))
            val cacheFile = File(dir, "weather_forecast_5d.json")
            assertTrue(cacheFile.length() in 1L..(16L * 1024L))
            val persistedObj = JSONObject(cacheFile.readText(StandardCharsets.UTF_8))
            assertEquals("persistCachedDailyForecast must cap persisted days to <= 5", 5, persistedObj.getJSONArray("days").length())
            assertEquals(false, persistMethod.invoke(repo, twentyDays, 1_700_000_000_000L, Double.NaN, 86.08))
        } finally {
            repo.close()
            scope.cancel()
        }
        val src = readMainSource("data/WeatherRepository.kt")
        val persistFn = src.substringAfter("internal fun persistCachedDailyForecast").substringBefore("override fun close()")
        assertTrue(
            "persistCachedDailyForecast must enforce payload.size <= MAX_FORECAST_CACHE_BYTES on write path",
            persistFn.contains("MAX_FORECAST_CACHE_BYTES")
        )
    }

    @Test
    fun concurrency017_weatherRepositoryCancelBeforeStartAndCloseResetIsRefreshing() = runBlocking {
        val dir = tmp.newFolder("conc017_weather")
        val sp = createInMemorySharedPrefs()
        val prefs = PrefsStore(createFakeContext(dir, sp))
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = WeatherRepository(
            context = createFakeContext(dir, sp),
            prefsStore = prefs,
            scope = scope,
            nowWallMs = { 1_700_000_000_000L },
            nowMonoMs = { 10_000L },
            isOnlineOverride = { true },
            bodyFetcher = {
                blocked.countDown()
                release.await(5, TimeUnit.SECONDS)
                null
            }
        )
        repo.refreshIfStale(55.35, 86.08, force = true)
        assertTrue(blocked.await(3, TimeUnit.SECONDS))
        assertTrue(repo.isRefreshing.value)
        repo.close()
        assertFalse("close() MUST immediately reset isRefreshing to false", repo.isRefreshing.value)
        release.countDown()

        val src = readMainSource("data/WeatherRepository.kt")
        assertTrue(
            "WeatherRepository must attach invokeOnCompletion on LAZY refresh job",
            src.contains("invokeOnCompletion")
        )
        scope.cancel()
    }

    @Test
    fun bug114_weatherRepositoryIsolatesPersistenceErrorsFromNetworkFailures() = runBlocking {
        val dir = tmp.newFolder("bug114_weather")
        val failEdit = AtomicBoolean(false)
        val sp = createInMemorySharedPrefs(onEdit = { if (failEdit.get()) throw IllegalStateException("disk full") })
        val prefs = PrefsStore(createFakeContext(dir, sp))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val body = JSONObject()
            .put("current", JSONObject().put("temperature_2m", 12.0).put("weather_code", 0))
            .toString()

        val repo = WeatherRepository(
            context = createFakeContext(dir, sp),
            prefsStore = prefs,
            scope = scope,
            nowWallMs = { 1_700_000_000_000L },
            nowMonoMs = { 10_000L },
            isOnlineOverride = { true },
            bodyFetcher = { body }
        )
        failEdit.set(true)
        repo.refreshIfStale(55.35, 86.08, force = true)
        var tries = 0
        while ((repo.weather.value == null || repo.isRefreshing.value) && tries++ < 100) delay(15L)
        assertNotNull("Fresh weather MUST be published even when prefsStore.saveWeather throws", repo.weather.value)
        assertFalse(
            "Persistence failure MUST NOT mark freshly fetched weather as isOfflineCache=true",
            repo.weather.value!!.isOfflineCache
        )
        repo.close()
        scope.cancel()
    }

    @Test
    fun perf001_tripHistoryStoreAndWeatherRepositoryOffloadColdStartAndUiDiskIo() = runBlocking {
        // 1. DriveDeckTier2Runtime wires async-IO scope into TripHistoryStore; WeatherRepository public ctor offloads disk load
        val rtSrc = readMainSource("persistence/DriveDeckTier2Runtime.kt")
        assertTrue(
            "DriveDeckTier2Runtime must pass scope into TripHistoryStore for off-Main-Thread IO",
            rtSrc.contains("TripHistoryStore(context.applicationContext.filesDir, scope)")
        )
        val weatherSrc = readMainSource("data/WeatherRepository.kt")
        assertTrue(
            "WeatherRepository public constructor must offload initial cached forecast load to Dispatchers.IO",
            weatherSrc.contains("asyncInitialLoad = true")
        )

        // 2. Live zero-data-loss early mutation before hydration + zero-hang cancelled-scope teardown on TripHistoryStore(dir, scope)
        val dir = tmp.newFolder("perf001_trips")
        val seed = TripHistoryStore(dir)
        assertTrue(seed.recordCompletedTrip(1_000L, 601_000L, 10.0, 600L, 80.0, endLabel = "Seed1"))
        assertTrue(seed.recordCompletedTrip(2_000_000L, 2_600_000L, 15.0, 600L, 90.0, endLabel = "Seed2"))
        assertTrue(seed.addManualFillup(100_000.0, 35.0, 3_000_000L))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val asyncCtor = TripHistoryStore::class.java.getConstructor(File::class.java, CoroutineScope::class.java)
        val awaitMethod = TripHistoryStore::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("awaitPendingIoForTest") && !it.name.contains("\$default") && it.parameterCount == 1
        }
        assertNotNull("TripHistoryStore must expose awaitPendingIoForTest", awaitMethod)
        awaitMethod!!.isAccessible = true
        val store = asyncCtor.newInstance(dir, scope)
        // Mutate IMMEDIATELY before async cold-start hydration finishes -> MUST NOT wipe Seed1/Seed2 or fillup!
        assertTrue(store.recordParkedPin(55.3549, 86.0873, 4_000_000L, "EarlyPark"))
        assertTrue(store.addManualFillup(100_400.0, 38.0, 4_100_000L))
        assertEquals(true, awaitMethod.invoke(store, 3_000L))
        assertEquals("Pre-hydration mutation MUST preserve both seeded trips", 2, store.history.value.trips.size)
        assertNotNull("Pre-hydration parked pin MUST be applied on top of hydrated ledger", store.history.value.parkedPin)
        assertEquals("Pre-hydration fillup MUST preserve seeded fillup", 2, store.fillups.value.size)
        (store as? java.io.Closeable)?.close()
        // Reload from disk to confirm zero data loss persisted
        val verified = TripHistoryStore(dir)
        assertEquals(2, verified.history.value.trips.size)
        assertNotNull(verified.history.value.parkedPin)
        assertEquals(2, verified.fillups.value.size)
        scope.cancel()

        // 3. Cancelled scope close() must NEVER stall for 2 seconds waiting on an orphaned hydrate latch
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cancelledScope.cancel()
        val fastStore = asyncCtor.newInstance(dir, cancelledScope)
        val tClose0 = System.nanoTime()
        (fastStore as? java.io.Closeable)?.close()
        val closeElapsedMs = (System.nanoTime() - tClose0) / 1_000_000L
        assertTrue("close() on cancelled scope MUST complete promptly (<500ms, took ${closeElapsedMs}ms)", closeElapsedMs < 500L)

        // 4. WeatherRepository public constructor hydrates forecast asynchronously off caller thread
        val wDir = tmp.newFolder("perf001_weather")
        val sp = createInMemorySharedPrefs()
        val prefs = PrefsStore(createFakeContext(wDir, sp))
        val nowWall = System.currentTimeMillis()
        val todayIso = java.time.Instant.ofEpochMilli(nowWall).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
        File(wDir, "weather_forecast_5d.json").writeText(
            """{"schemaVersion":1,"fetchedAtEpochMs":$nowWall,"lat":55.35,"lon":86.08,"days":[{"date":"$todayIso","min":-4,"max":2,"wmo":0,"prob":10,"wind":8,"ice":"NONE"}]}""",
            StandardCharsets.UTF_8
        )
        val prodWeather = WeatherRepository(createFakeContext(wDir, sp), prefs)
        var tries = 0
        while (prodWeather.dailyForecast.value.isEmpty() && tries++ < 100) delay(20L)
        assertEquals("Public WeatherRepository must hydrate cached forecast asynchronously", 1, prodWeather.dailyForecast.value.size)
        prodWeather.close()
    }

    // =========================================================================
    // Helpers & Fakes
    // =========================================================================

    private open class FakeHttpsConnection(
        urlStr: String,
        private val statusCode: Int,
        private val contentLength: Long = -1L,
        private val body: ByteArray = ByteArray(0),
        private val headers: Map<String, String> = emptyMap()
    ) : HttpsURLConnection(URL(urlStr)) {
        override fun getResponseCode(): Int = statusCode
        override fun getContentLengthLong(): Long = contentLength
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(body)
        override fun getHeaderField(name: String?): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private class BlockingHttpsConnection(
        urlStr: String,
        private val openedLatch: CountDownLatch,
        private val disconnectedLatch: CountDownLatch
    ) : FakeHttpsConnection(urlStr, statusCode = 200) {
        override fun getResponseCode(): Int {
            openedLatch.countDown()
            disconnectedLatch.await(10, TimeUnit.SECONDS)
            throw java.io.IOException("Socket disconnected")
        }
        override fun disconnect() {
            disconnectedLatch.countDown()
        }
    }

    private fun readMainSource(rel: String): String {
        val root = listOf(File("src/main/java/tools/hulauncher"), File("app/src/main/java/tools/hulauncher"))
            .firstOrNull { it.isDirectory } ?: error("Main src root not found")
        return File(root, rel).readText(StandardCharsets.UTF_8)
    }

    private fun createInMemorySharedPrefs(onEdit: (() -> Unit)? = null): SharedPreferences {
        val store = ConcurrentHashMap<String, Any?>()
        val editorProxy: SharedPreferences.Editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean" -> {
                    val k = args[0] as String; val v = args[1]
                    if (v == null) store.remove(k) else store[k] = v; proxy
                }
                "remove" -> { store.remove(args[0] as String); proxy }
                "clear" -> { store.clear(); proxy }
                "commit" -> true
                "apply" -> Unit
                else -> proxy
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getString" -> (store[args[0] as String] as? String) ?: args[1]
                "getInt" -> (store[args[0] as String] as? Int) ?: args[1]
                "getLong" -> (store[args[0] as String] as? Long) ?: args[1]
                "getFloat" -> (store[args[0] as String] as? Float) ?: args[1]
                "getBoolean" -> (store[args[0] as String] as? Boolean) ?: args[1]
                "contains" -> store.containsKey(args[0] as String)
                "getAll" -> HashMap(store)
                "edit" -> { onEdit?.invoke(); editorProxy }
                else -> null
            }
        } as SharedPreferences
    }

    private fun createFakeContext(filesDir: File, sp: SharedPreferences): Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
            override fun getSystemService(name: String): Any? = null
        }
}
