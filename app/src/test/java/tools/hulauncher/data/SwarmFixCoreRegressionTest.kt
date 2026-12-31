package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.automotive.BackupFailureReason
import tools.hulauncher.automotive.NavDeepLinkProvider
import tools.hulauncher.automotive.RoutePayloadCodec
import tools.hulauncher.automotive.SubsystemHealthDiagnostics
import tools.hulauncher.automotive.TwoGisAndDeepLinkParser
import tools.hulauncher.automotive.WeatherForecastModel
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.domain.YandexNavParser
import tools.hulauncher.persistence.BackupRotationManager
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.withLock

/**
 * Pure-JVM regression suite verifying all 11 core/domain/automotive/data/persistence swarm fixes
 * (#9.1-#9.9, #13.2, #15.1) and all newly introduced branches.
 */
class SwarmFixCoreRegressionTest {

    private class FakeImgBmp(val tag: String = "bmp") : ImageBitmap {
        override val width: Int = 48
        override val height: Int = 48
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = true
        override fun readPixels(
            buffer: IntArray, startX: Int, startY: Int, width: Int, height: Int, bufferOffset: Int, stride: Int
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    private class InMemorySharedPrefs : SharedPreferences {
        private val lock = ReentrantLock()
        private val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(map) }
        override fun getString(key: String?, defValue: String?): String? = lock.withLock { map[key] as? String ?: defValue }
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = lock.withLock { map[key] as? Int ?: defValue }
        override fun getLong(key: String?, defValue: Long): Long = lock.withLock { map[key] as? Long ?: defValue }
        override fun getFloat(key: String?, defValue: Float): Float = lock.withLock { map[key] as? Float ?: defValue }
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = lock.withLock { map[key] as? Boolean ?: defValue }
        override fun contains(key: String?): Boolean = lock.withLock { map.containsKey(key) }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = HashSet<String>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = this
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) removed.add(k) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                lock.withLock {
                    if (clearAll) map.clear()
                    removed.forEach { map.remove(it) }
                    pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                }
                return true
            }
            override fun apply() { commit() }
        }
    }

    private class FakeContext(
        private val rootDir: File,
        private val prefs: SharedPreferences = InMemorySharedPrefs()
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(rootDir, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(rootDir, "cache").apply { mkdirs() }
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getPackageManager(): PackageManager? = null
        override fun getPackageName(): String = "tools.hulauncher.test"
        override fun getSystemService(name: String): Any? = null
    }

    private class FakeHttpsConnection(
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

    private fun buildWeatherBody(tempC: Double, dayMaxC: Double): String = JSONObject()
        .put(
            "current",
            JSONObject()
                .put("temperature_2m", tempC)
                .put("apparent_temperature", tempC - 1.0)
                .put("weather_code", 3)
                .put("wind_speed_10m", 8.0)
        )
        .put(
            "daily",
            JSONObject()
                .put("time", JSONArray(listOf("2026-12-10", "2026-12-11", "2026-12-12")))
                .put("temperature_2m_min", JSONArray(listOf(tempC - 3.0, tempC - 2.0, tempC - 1.0)))
                .put("temperature_2m_max", JSONArray(listOf(dayMaxC, dayMaxC + 1.0, dayMaxC + 2.0)))
                .put("weather_code", JSONArray(listOf(3, 61, 0)))
        )
        .toString()

    // =========================================================================
    // Fix #1 (P1 #9.1): AppCatalogRepository.iconFlow self-healing across all 6 paths
    // =========================================================================

    @Test
    fun fix1_appCatalogIconFlowSelfHealsAcrossTrimResumeResubscribeStaleEpochPackageUpdateAndQueueSaturation() = runBlocking {
        val tmp = Files.createTempDirectory("swarm-fix1-catalog").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val generation = AtomicInteger(1)
            val staleTripped = AtomicBoolean(false)
            val gateQueue = AtomicBoolean(false)
            val workersEntered = CountDownLatch(2)
            val releaseWorkers = CountDownLatch(1)
            val repoRef = AtomicReference<AppCatalogRepository?>(null)

            val repo = AppCatalogRepository(
                context = FakeContext(tmp),
                appListLoader = { emptyList() },
                iconLoader = { pkg ->
                    if (pkg == "com.stale.pkg" && staleTripped.compareAndSet(false, true)) {
                        repoRef.get()?.updatePinnedSet(listOf("com.pinned.bump"))
                    }
                    if (gateQueue.get() && pkg.startsWith("com.q.")) {
                        workersEntered.countDown()
                        releaseWorkers.await(5, TimeUnit.SECONDS)
                    }
                    LoadedIconResult(FakeImgBmp("$pkg#${generation.get()}"), 16_384)
                }
            )
            repoRef.set(repo)
            try {
                // Path 1: onTrimMemory() + onForegroundResume() rehydrates actively collected iconFlow automatically
                val flowA = repo.iconFlow("com.app.active")
                val latestA = AtomicReference<ImageBitmap?>(null)
                val subscribedA = CountDownLatch(1)
                val collectorA = scope.launch {
                    flowA.collect { bmp ->
                        latestA.set(bmp)
                        subscribedA.countDown()
                    }
                }
                assertTrue(subscribedA.await(3, TimeUnit.SECONDS))
                withTimeout(3_000L) { while (latestA.get() == null) delay(10L) }
                val firstA = latestA.get()!!

                repo.onTrimMemory()
                assertNull("Unpinned slot clears on onTrimMemory", flowA.value)
                generation.incrementAndGet()
                repo.onForegroundResume()
                withTimeout(3_000L) { while (latestA.get() == null) delay(10L) }
                assertNotSame("Foreground resume must rehydrate active unpinned icon slot", firstA, latestA.get())

                // Path 2: SelfHealingIconFlow.collect re-triggers decode on lifecycle re-subscription after onTrimMemory
                collectorA.cancel()
                withTimeout(2_000L) { delay(30L) }
                repo.onTrimMemory()
                assertNull(flowA.value)
                val resubA = AtomicReference<ImageBitmap?>(null)
                val collectorA2 = scope.launch { flowA.collect { resubA.set(it) } }
                withTimeout(3_000L) { while (resubA.get() == null) delay(10L) }
                assertNotNull("Re-subscribing to cleared SelfHealingIconFlow must self-heal", resubA.get())
                // Return to foreground state so subsequent STALE_EPOCH retry is not suppressed by background trim flag
                repo.onForegroundResume()

                // Path 5: ACTION_PACKAGE_REPLACED rehydrates active subscriber with new bitmap
                val beforeUpdate = resubA.get()!!
                generation.incrementAndGet()
                repo.handlePackageBroadcast(Intent.ACTION_PACKAGE_REPLACED, "com.app.active", replacing = false)
                withTimeout(3_000L) { while (resubA.get() == null || resubA.get() === beforeUpdate) delay(10L) }
                assertNotSame("ACTION_PACKAGE_REPLACED must emit updated bitmap to active subscriber", beforeUpdate, resubA.get())

                // Path 4: STALE_EPOCH mid-decode auto-retries and populates slot
                val staleFlow = repo.iconFlow("com.stale.pkg")
                withTimeout(3_000L) { while (staleFlow.value == null) delay(10L) }
                assertNotNull("STALE_EPOCH race must auto-retry and populate iconFlow", staleFlow.value)

                // Path 3: MAX_ICON_IN_FLIGHT (32) overflow queues & drains instead of silently dropping
                gateQueue.set(true)
                val queuedFlows = (1..40).map { i -> repo.iconFlow("com.q.$i") }
                assertTrue("Icon workers must saturate before releasing queue", workersEntered.await(3, TimeUnit.SECONDS))
                releaseWorkers.countDown()
                gateQueue.set(false)
                withTimeout(5_000L) {
                    while (queuedFlows.any { it.value == null }) delay(15L)
                }
                assertTrue("All 40 queued icon slots beyond MAX_ICON_IN_FLIGHT=32 must decode", queuedFlows.all { it.value != null })

                // Path 6: MAX_ICON_SLOT_FLOWS (128) never evicts an actively subscribed slot, and LRU onEvict keeps active slot non-null
                for (i in 1..140) {
                    repo.iconFlow("com.evict.$i")
                }
                assertSame("Actively collected iconFlow must NEVER be evicted from iconSlotFlows", flowA, repo.iconFlow("com.app.active"))
                assertNotNull("Actively collected iconFlow must stay non-null across LRU eviction pressure", flowA.value)
                collectorA2.cancel()
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun fix1_boundedIconCacheOnEvictClearsUncollectedSlotWhilePreservingActiveCollector() = runBlocking {
        val tmp = Files.createTempDirectory("swarm-fix1-lru").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Each icon is 1.5 MiB -> 2.5 MiB cache holds only 1 unpinned icon at a time
            val repo = AppCatalogRepository(
                context = FakeContext(tmp),
                appListLoader = { emptyList() },
                iconLoader = { pkg -> LoadedIconResult(FakeImgBmp(pkg), 1_500_000) }
            )
            try {
                val activeFlow = repo.iconFlow("com.lru.active")
                val activeSubReady = CountDownLatch(1)
                val activeSub = scope.launch {
                    activeFlow.collect { activeSubReady.countDown() }
                }
                assertTrue(activeSubReady.await(3, TimeUnit.SECONDS))
                withTimeout(3_000L) { while (activeFlow.value == null) delay(10L) }
                // Load idleFlow -> evicts com.lru.active from BoundedIconCache, but activeFlow has subscriptionCount > 0 so stays non-null
                val idleFlow = repo.iconFlow("com.lru.idle")
                withTimeout(3_000L) { while (idleFlow.value == null) delay(10L) }
                assertNotNull("Active subscriber slot must not be nulled by LRU onEvict", activeFlow.value)
                // Load a 3rd icon -> evicts com.lru.idle (subscriptionCount == 0), so idleFlow MUST clear to null
                val thirdFlow = repo.iconFlow("com.lru.third")
                withTimeout(3_000L) { while (thirdFlow.value == null) delay(10L) }
                assertNull("Uncollected slot must still clear on LRU onEvict", idleFlow.value)
                activeSub.cancel()
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    // =========================================================================
    // Fix #2 (P1 #9.2): SubsystemHealthDiagnostics lon,lat redaction for |lon| > 90
    // =========================================================================

    @Test
    fun fix2_redactPiiRedactsBothLatLonAndSwappedLonLatForEasternSiberiaWhileKeepingKeyedAndInvalidStrict() {
        // Krasnoyarsk (92.8932, 56.0153), Irkutsk (104.2890, 52.2869), Vladivostok (131.8855, 43.1155), San Francisco (-122.4194, 37.7749)
        val kras = SubsystemHealthDiagnostics.redactPii("https://2gis.ru/krasnoyarsk/geo/92.893215,56.015312")
        assertFalse("Krasnoyarsk lon leaked: $kras", kras.contains("92.893215"))
        assertFalse("Krasnoyarsk lat leaked: $kras", kras.contains("56.015312"))
        assertTrue("Expected approx [COORD_APPROX_56.0,92.9] in $kras", kras.contains("[COORD_APPROX_56.0,92.9]"))
        assertEquals(kras, SubsystemHealthDiagnostics.redactPii(kras))

        val irk = SubsystemHealthDiagnostics.redactPii("https://yandex.ru/maps/?ll=104.289012,52.286945")
        assertFalse("Irkutsk lon leaked: $irk", irk.contains("104.289012"))
        assertTrue(irk.contains("[COORD_APPROX_52.3,104.3]"))

        val west = SubsystemHealthDiagnostics.redactPii("pt=-122.419415,37.774929")
        assertFalse(west.contains("-122.419415"))
        assertTrue(west.contains("[COORD_APPROX_37.8,-122.4]"))

        // Standard lat,lon still redacted as lat,lon
        val kem = SubsystemHealthDiagnostics.redactPii("pos 55.354968, 86.087314")
        assertTrue(kem.contains("[COORD_APPROX_55.4,86.1]"))

        // Invalid in BOTH orders (both > 90 or any > 180) and invalid keyed lat=95 stay verbatim
        assertTrue(SubsystemHealthDiagnostics.redactPii("sensor=95.1234,96.0873").contains("95.1234,96.0873"))
        assertTrue(SubsystemHealthDiagnostics.redactPii("sensor=185.1234,55.3549").contains("185.1234,55.3549"))
        assertTrue(SubsystemHealthDiagnostics.redactPii("lat=95.1234 lon=86.1234").contains("95.1234"))
    }

    // =========================================================================
    // Fix #3 (P1 #9.3) & Fix #11 (DEX #15.1): 2GIS `|` redirect + Yandex mobile/www redirect + ETA regex parity
    // =========================================================================

    @Test
    fun fix3AndFix11_redirectHandlesRawPipeAndYandexMobileWwwHostsAndEtaRegexParity() {
        // Raw `|` in 2GIS directions Location header & baseUrl resolves cleanly without IllegalArgumentException
        val twoGisRedirect = RoutePayloadCodec.resolveAllowedRedirect(
            "https://go.2gis.com/xY9zQ1",
            "https://2gis.ru/kemerovo/directions/points/86.0873,55.3549|86.1234,55.3812"
        )
        assertNotNull("2GIS redirect with raw pipe must succeed", twoGisRedirect)
        assertTrue(twoGisRedirect!!.contains("%7C"))
        val parsedRoute = TwoGisAndDeepLinkParser.parseSharedLink(twoGisRedirect)
        assertNotNull(parsedRoute)
        assertEquals(55.3812, parsedRoute!!.target.destLat, 1e-6)
        assertEquals(86.1234, parsedRoute.target.destLon, 1e-6)

        val pipeBaseRel = RoutePayloadCodec.resolveAllowedRedirect(
            "https://2gis.ru/kemerovo/directions/points/86.08,55.35|86.12,55.38",
            "/kemerovo/geo/86.0912,55.3567"
        )
        assertEquals("https://2gis.ru/kemerovo/geo/86.0912,55.3567", pipeBaseRel)

        // Yandex mobile/www redirect hosts accepted; evil subdomain rejected
        for (host in listOf("m.maps.yandex.ru", "www.yandex.ru", "m.maps.yandex.com", "www.yandex.com")) {
            assertTrue("Expected allowed redirect host: $host", YandexLinkParser.isAllowedRedirectHost(host))
            assertNotNull(
                "ya.cc -> https://$host redirect must resolve",
                RoutePayloadCodec.resolveAllowedRedirect("https://ya.cc/m/abc", "https://$host/maps/?ll=86.0873,55.3549")
            )
        }
        assertFalse(YandexLinkParser.isAllowedRedirectHost("evil.yandex.ru"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://ya.cc/m/abc", "https://evil.yandex.ru/maps/"))

        // Fix #11: deduplicated buildDurationBody regex parity across Russian/English day+hour+min/clock forms
        val mSubDay = YandexNavParser.parse("ru.yandex.yandexmaps", "Через 200 м направо", "ул. Ленина", subText = "1 д 2 ч 30 мин")
        assertTrue(mSubDay is NavParseResult.Maneuver)
        assertEquals("1 д 2 ч 30 мин", (mSubDay as NavParseResult.Maneuver).instruction.remainingTime)

        val mBareDaySub = YandexNavParser.parse("ru.yandex.yandexnavi", "500 м прямо", "Трасса", subText = "2 д")
        assertEquals("2 д", (mBareDaySub as NavParseResult.Maneuver).instruction.remainingTime)

        val mDayMinBody = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м налево", "ул. Кирова • 1 д 20 мин • 14:45")
        val instBody = (mDayMinBody as NavParseResult.Maneuver).instruction
        assertEquals("1 д 20 мин", instBody.remainingTime)
        assertEquals("14:45", instBody.arrivalTime)

        val mEnDur = YandexNavParser.parse("com.google.android.apps.maps", "400 m turn left", "Main St • 1d 2h 15 min")
        assertEquals("1d 2h 15 min", (mEnDur as NavParseResult.Maneuver).instruction.remainingTime)
    }

    // =========================================================================
    // Fix #4 (P2 #9.4): TwoGisAndDeepLinkParser benign Russian prose vs SEC-009 blocking
    // =========================================================================

    @Test
    fun fix4_twoGisParserAcceptsRussianProseAndStillBlocksMaliciousTokens() {
        val benignCases = listOf(
            "Ж/д вокзал https://2gis.ru/kemerovo/geo/86.0873,55.3549" to NavDeepLinkProvider.TWO_GIS,
            "ул. Ленина, д.12/1 https://yandex.ru/maps/?ll=86.0873,55.3549" to NavDeepLinkProvider.YANDEX,
            "Кафе / бар, 08:00-22:00, вход #5\nhttps://2gis.ru/kemerovo/geo/86.0873,55.3549" to NavDeepLinkProvider.TWO_GIS,
            "Режим: 09:00–18:30 (без выходных) 55.3549, 86.0873" to NavDeepLinkProvider.YANDEX,
            "Адрес:ул.Ленина 55.3549, 86.0873" to NavDeepLinkProvider.YANDEX,
            "Подъезд #5 55.3549, 86.0873" to NavDeepLinkProvider.YANDEX
        )
        for ((text, expectedProvider) in benignCases) {
            val res = TwoGisAndDeepLinkParser.parseSharedLink(text)
            assertNotNull("Benign Russian share text must parse: $text", res)
            assertEquals(expectedProvider, res!!.provider)
            assertEquals(55.3549, res.target.destLat, 1e-4)
            assertEquals(86.0873, res.target.destLon, 1e-4)
        }

        val blockedCases = listOf(
            "evil.com#frag 55.3549, 86.0873",
            "127.0.0.1:8080 55.3549, 86.0873",
            "localhost:8080 55.3549, 86.0873",
            "evil.com/ 55.3549, 86.0873",
            "word/slug 55.3549, 86.0873",
            "bad:scheme 55.3549, 86.0873",
            "//evil.com/p 55.3549, 86.0873"
        )
        for (bad in blockedCases) {
            assertNull("Malicious token must remain rejected: $bad", TwoGisAndDeepLinkParser.parseSharedLink(bad))
        }
    }

    // =========================================================================
    // Fix #5 (P2 #9.5): RouteRepository per-host OSRM 503/429 failover + backoff
    // =========================================================================

    @Test
    fun fix5_routeRepositoryFailsOverToSecondaryOsrmOnPrimary503And429WithPerHostBackoff() = runBlocking {
        val dir = Files.createTempDirectory("swarm-fix5-osrm").toFile()
        val mono = AtomicLong(10_000L)
        val wall = AtomicLong(1_700_000_000_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val validOsrmJson = """{"code":"Ok","routes":[{"geometry":"_p~iF~ps|U_ulLnnqC","distance":5200.0,"duration":420.0}]}"""
        val primaryCalls = AtomicInteger(0)
        val secondaryCalls = AtomicInteger(0)
        val primaryMode = AtomicReference("429") // "429", "503_SIMP", "200", "503_BOTH"

        val repo = RouteRepository(
            filesDir = dir,
            scope = scope,
            nowMonoMs = { mono.get() },
            nowEpochMs = { wall.get() },
            osrmFetcher = null,
            onBeforeTempSync = null,
            redirectConnectionOpener = null,
            osrmConnectionOpener = { urlStr ->
                val isPrimary = urlStr.contains("routing.openstreetmap.de")
                if (isPrimary) {
                    primaryCalls.incrementAndGet()
                    when (primaryMode.get()) {
                        "429" -> FakeHttpsConnection(urlStr, statusCode = 429, headers = mapOf("Retry-After" to "120"))
                        "503_SIMP" -> if (urlStr.contains("overview=full")) {
                            FakeHttpsConnection(urlStr, statusCode = 200, contentLength = 200_000L)
                        } else {
                            FakeHttpsConnection(urlStr, statusCode = 503)
                        }
                        "503_BOTH" -> FakeHttpsConnection(urlStr, statusCode = 503)
                        else -> FakeHttpsConnection(urlStr, statusCode = 200, contentLength = validOsrmJson.length.toLong(), body = validOsrmJson.toByteArray())
                    }
                } else {
                    secondaryCalls.incrementAndGet()
                    if (primaryMode.get() == "503_BOTH") {
                        FakeHttpsConnection(urlStr, statusCode = 503)
                    } else {
                        FakeHttpsConnection(urlStr, statusCode = 200, contentLength = validOsrmJson.length.toLong(), body = validOsrmJson.toByteArray())
                    }
                }
            }
        )
        try {
            // 1. Primary returns 429 Retry-After: 120 -> immediately fails over to secondary (200 OK online route!)
            assertTrue(repo.ingestSharedTarget("55.3800, 86.1200", 55.3500, 86.0800))
            withTimeout(5_000L) { while (repo.activeRoute.value !is ActiveRouteState.Active) delay(20L) }
            val r1 = repo.activeRoute.value as ActiveRouteState.Active
            assertFalse("Primary 429 must fail over to secondary online OSRM", r1.isOfflineFallback)
            assertEquals(1, primaryCalls.get())
            assertEquals(1, secondaryCalls.get())

            // 2. +30s later (primary still backed off for 120s) -> SKIPS primary, hits secondary directly
            mono.addAndGet(30_000L)
            assertTrue(repo.ingestSharedTarget("55.3900, 86.1300", 55.3500, 86.0800))
            withTimeout(6_000L) {
                while (true) {
                    val s = repo.activeRoute.value
                    if (s is ActiveRouteState.Active && kotlin.math.abs(s.destLat - 55.39) < 1e-4) break
                    delay(20L)
                }
            }
            assertFalse((repo.activeRoute.value as ActiveRouteState.Active).isOfflineFallback)
            assertEquals("Backed-off primary host must be skipped", 1, primaryCalls.get())
            assertEquals(2, secondaryCalls.get())

            // 3. +130s later (primary backoff expired) -> primary returns >128KB full then 503 simplified -> fails over to secondary
            mono.addAndGet(130_000L)
            primaryMode.set("503_SIMP")
            assertTrue(repo.ingestSharedTarget("55.4000, 86.1400", 55.3500, 86.0800))
            withTimeout(6_000L) {
                while (true) {
                    val s = repo.activeRoute.value
                    if (s is ActiveRouteState.Active && kotlin.math.abs(s.destLat - 55.40) < 1e-4) break
                    delay(20L)
                }
            }
            assertFalse("Primary simplified 503 must fail over to secondary", (repo.activeRoute.value as ActiveRouteState.Active).isOfflineFallback)
            assertEquals(3, primaryCalls.get())
            assertEquals(3, secondaryCalls.get())

            // 4. +130s later -> primary recovers (200 OK) and resets its per-host backoff
            mono.addAndGet(130_000L)
            primaryMode.set("200")
            assertTrue(repo.ingestSharedTarget("55.4100, 86.1500", 55.3500, 86.0800))
            withTimeout(6_000L) {
                while (true) {
                    val s = repo.activeRoute.value
                    if (s is ActiveRouteState.Active && kotlin.math.abs(s.destLat - 55.41) < 1e-4) break
                    delay(20L)
                }
            }
            assertEquals(4, primaryCalls.get())
            assertEquals("Recovered primary should handle request without calling secondary", 3, secondaryCalls.get())

            // 5. Saturation edge near Long.MAX_VALUE when both hosts return 503 -> offline fallback + global backoff
            mono.set(Long.MAX_VALUE - 5_000L)
            primaryMode.set("503_BOTH")
            assertTrue(repo.ingestSharedTarget("55.4200, 86.1600", 55.3500, 86.0800))
            withTimeout(6_000L) {
                while (true) {
                    val s = repo.activeRoute.value
                    if (s is ActiveRouteState.Active && kotlin.math.abs(s.destLat - 55.42) < 1e-4) break
                    delay(20L)
                }
            }
            assertTrue((repo.activeRoute.value as ActiveRouteState.Active).isOfflineFallback)
        } finally {
            repo.close()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // Fix #6 (P2 #9.7): DriverAssistRules black-ice alignment for freezing drizzle/rain
    // =========================================================================

    @Test
    fun fix6_driverAssistRulesMatchesDailyForecastModelForFreezingDrizzleAndRain() {
        val freezingCodes = intArrayOf(56, 57, 66, 67)
        for (wmo in freezingCodes) {
            assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-13, wmo))
            for (t in -12..2) {
                assertEquals("WMO $wmo at $t C must be HIGH", BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(t, wmo))
                assertEquals(
                    "Instant and daily models must agree for WMO $wmo at $t C",
                    WeatherForecastModel.evaluateDailyBlackIceRisk(t, t, wmo, 0),
                    DriverAssistRules.evaluateBlackIceRisk(t, wmo)
                )
            }
            assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(3, wmo))
            assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(4, wmo))
        }
        // Regular rain (61) and snow (71) remain NONE at -6 C
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-6, 61))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-6, 71))
    }

    // =========================================================================
    // Fix #7 (P2 #13.2): WeatherRepository >25 km drift vs throttle/backoff/inFlight
    // =========================================================================

    @Test
    fun fix7_weatherRepositoryDriftBypassesSuccessThrottleAndPreservesForecastUnderBackoffOrInFlight() = runBlocking {
        val tmp = Files.createTempDirectory("swarm-fix7-weather").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wall = AtomicLong(1_796_900_000_000L) // 2026-12-10
        val mono = AtomicLong(10_000L)
        val fetchCount = AtomicInteger(0)
        val failNext = AtomicBoolean(false)
        val holdLatch = AtomicReference<CountDownLatch?>(null)
        val enteredLatch = AtomicReference<CountDownLatch?>(null)
        try {
            val ctx = FakeContext(tmp)
            val prefs = PrefsStore(ctx) { emptyList() }
            val repo = WeatherRepository(
                context = ctx,
                prefsStore = prefs,
                scope = scope,
                nowWallMs = { wall.get() },
                nowMonoMs = { mono.get() },
                isOnlineOverride = { true },
                bodyFetcher = { url ->
                    fetchCount.incrementAndGet()
                    enteredLatch.get()?.countDown()
                    holdLatch.get()?.await(5, TimeUnit.SECONDS)
                    if (failNext.get()) null
                    else if (url.contains("latitude=55.03")) buildWeatherBody(-15.0, -10.0)
                    else buildWeatherBody(-2.0, 1.0)
                }
            )
            try {
                // 1. Initial fetch at Kemerovo (55.35, 86.08) sets 60s success throttle (consecutiveFailures == 0)
                repo.refreshIfStale(55.35, 86.08, force = true)
                withTimeout(3_000L) { while (repo.isRefreshing.value || repo.dailyForecast.value.isEmpty()) delay(15L) }
                assertEquals(1, repo.dailyForecast.value[0].tempMaxC)
                assertEquals(1, fetchCount.get())

                // 2. +20s (< 60s success throttle) move >25 km to Novosibirsk (55.03, 82.92) -> MUST bypass throttle and refresh!
                mono.addAndGet(20_000L)
                repo.refreshIfStale(55.03, 82.92, force = false)
                withTimeout(3_000L) { while (repo.isRefreshing.value || fetchCount.get() < 2) delay(15L) }
                assertEquals("Drift >25 km must refresh instead of blanking forecast", -10, repo.dailyForecast.value[0].tempMaxC)

                // 3. Failure backoff active (consecutiveFailures > 0): >25 km drift with force=false MUST NOT wipe dailyForecast
                failNext.set(true)
                repo.refreshIfStale(55.03, 82.92, force = true)
                withTimeout(3_000L) { while (repo.isRefreshing.value || fetchCount.get() < 3) delay(15L) }
                failNext.set(false)
                mono.addAndGet(15_000L) // still inside 60s failure backoff
                repo.refreshIfStale(55.35, 86.08, force = false)
                assertEquals("Failure backoff must preserve existing dailyForecast instead of wiping it", 3, repo.dailyForecast.value.size)
                assertEquals(3, fetchCount.get())

                // 4. Already inFlight: >25 km drift call returns early WITHOUT wiping dailyForecast
                mono.addAndGet(120_000L)
                val entered = CountDownLatch(1)
                val hold = CountDownLatch(1)
                enteredLatch.set(entered)
                holdLatch.set(hold)
                repo.refreshIfStale(55.03, 82.92, force = true)
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                repo.refreshIfStale(55.35, 86.08, force = true) // blocked by inFlight
                assertEquals("Concurrent inFlight call must not wipe dailyForecast", 3, repo.dailyForecast.value.size)
                hold.countDown()
                withTimeout(3_000L) { while (repo.isRefreshing.value) delay(15L) }
                enteredLatch.set(null)
                holdLatch.set(null)
            } finally {
                repo.close()
            }

            // 5. Server HTTP 429 Retry-After backoff active: >25 km drift even with force=true MUST preserve dailyForecast
            val dir429 = File(tmp, "r429").apply { mkdirs() }
            val ctx429 = FakeContext(dir429)
            val prefs429 = PrefsStore(ctx429) { emptyList() }
            val scope429 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val return429 = AtomicBoolean(false)
            val repo429 = WeatherRepository(
                context = ctx429,
                prefsStore = prefs429,
                scope = scope429,
                nowWallMs = { wall.get() },
                nowMonoMs = { mono.get() },
                isOnlineOverride = { true },
                bodyFetcher = null,
                connectionOpener = { url ->
                    if (return429.get()) {
                        FakeHttpsConnection(url, statusCode = 429, headers = mapOf("Retry-After" to "120"))
                    } else {
                        val b = buildWeatherBody(-4.0, 2.0).toByteArray(StandardCharsets.UTF_8)
                        FakeHttpsConnection(url, statusCode = 200, contentLength = b.size.toLong(), body = b)
                    }
                }
            )
            try {
                repo429.refreshIfStale(55.35, 86.08, force = true)
                withTimeout(3_000L) { while (repo429.isRefreshing.value || repo429.dailyForecast.value.isEmpty()) delay(15L) }
                return429.set(true)
                repo429.refreshIfStale(55.35, 86.08, force = true)
                withTimeout(3_000L) { while (repo429.isRefreshing.value) delay(15L) }
                mono.addAndGet(20_000L) // inside 120s Retry-After
                repo429.refreshIfStale(55.03, 82.92, force = true)
                assertEquals("Active HTTP 429 Retry-After must preserve dailyForecast on >25 km drift", 3, repo429.dailyForecast.value.size)
            } finally {
                repo429.close()
                scope429.cancel()
            }
        } finally {
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    // =========================================================================
    // Fix #8 (P3 #9.6): PrefsCommitCoordinator preserves foreign snapshots across nested evictions
    // =========================================================================

    @Test
    fun fix8_prefsCommitCoordinatorPreservesForeignSnapshotsAcrossNestedOverflowEvictions() {
        assertTrue(PrefsCommitCoordinator.flush(3_000L))
        val workerHold = CountDownLatch(1)
        val releaseHold = CountDownLatch(1)
        val ownerA = Any()
        val ownerB = Any()
        val ownerC = Any()
        val ownerD = Any()
        val snapARan = AtomicInteger(0)
        val snapBRan = AtomicInteger(0)
        val snapCRan = AtomicInteger(0)
        val snapDRan = AtomicInteger(0)
        val snapERan = AtomicInteger(0)
        val unownedRan = AtomicInteger(0)
        val snapA: () -> Unit = { snapARan.incrementAndGet() }
        val snapB: () -> Unit = { snapBRan.incrementAndGet() }
        val snapC: () -> Unit = { snapCRan.incrementAndGet() }
        val snapD: () -> Unit = { snapDRan.incrementAndGet() }
        val snapE: () -> Unit = { snapERan.incrementAndGet() }

        try {
            assertTrue(
                PrefsCommitCoordinator.submit("fix8-hold") {
                    workerHold.countDown()
                    releaseHold.await(5, TimeUnit.SECONDS)
                }
            )
            assertTrue(workerHold.await(3, TimeUnit.SECONDS))

            // 1. Fill all 512 slots with ownerA coalescable tasks
            for (i in 1..PrefsCommitCoordinator.MAX_QUEUE_CAPACITY) {
                assertTrue(PrefsCommitCoordinator.submit("a-$i", coalescable = true, owner = ownerA, onOverflowSnapshot = snapA) {})
            }
            // 2. ownerB overflows and evicts ownerA -> itemB carries snapA + snapB
            assertTrue(PrefsCommitCoordinator.submit("b-overflow", owner = ownerB, onOverflowSnapshot = snapB) {})
            // 3. Convert the remaining 511 ownerA non-snapshot tasks into distinct snapshot tasks so itemB reaches index 0
            //    and fill-1 (at index 1 after itemB) carries snapE so we also verify snapshot -> unowned -> snapshot!
            for (i in 1 until PrefsCommitCoordinator.MAX_QUEUE_CAPACITY) {
                val fillerOwner = Any()
                val fillerSnap: () -> Unit = if (i == 1) snapE else ({})
                assertTrue(PrefsCommitCoordinator.submit("fill-$i", owner = fillerOwner, onOverflowSnapshot = fillerSnap) {})
            }
            // 4. Nested eviction (if-branch): queue is 512 snapshot tasks with itemB at head -> ownerC evicts itemB
            assertTrue(PrefsCommitCoordinator.submit("c-nested", owner = ownerC, onOverflowSnapshot = snapC) {})
            // 5. Nested eviction (else-branch -> if-branch): unowned task evicts fill-1 (carrying snapE),
            //    then ownerD evicts that unowned task -> itemD MUST still preserve snapE!
            assertTrue(PrefsCommitCoordinator.submit("unowned-evict", owner = null, onOverflowSnapshot = null) { unownedRan.incrementAndGet() })
            assertTrue(PrefsCommitCoordinator.submit("d-after-unowned", owner = ownerD, onOverflowSnapshot = snapD) {})

            // Purge ownerC must NOT drop itemC because hasForeignAction == true (carries snapA & snapB)
            PrefsCommitCoordinator.purgePendingOwnerTasks(ownerC)
            releaseHold.countDown()
        } finally {
            releaseHold.countDown()
        }
        assertTrue(PrefsCommitCoordinator.flush(5_000L))
        assertTrue("Foreign snapA must survive nested eviction (ran=${snapARan.get()})", snapARan.get() >= 1)
        assertTrue("Foreign snapB must survive nested eviction (ran=${snapBRan.get()})", snapBRan.get() >= 1)
        assertTrue("Owner snapC must survive purge when carrying foreign snapshots (ran=${snapCRan.get()})", snapCRan.get() >= 1)
        assertTrue("Owner snapD must execute (ran=${snapDRan.get()})", snapDRan.get() >= 1)
        assertTrue("Foreign snapE must survive snapshot -> unowned -> snapshot eviction (ran=${snapERan.get()})", snapERan.get() >= 1)
        assertEquals("Unowned task evicted by ownerD should not run directly while preserving carried snapshots", 0, unownedRan.get())
    }

    // =========================================================================
    // Fix #9 (P3 #9.8): Cross-storage internal -> SD backup rotation & stale internal prev cleanup
    // =========================================================================

    @Test
    fun fix9_crossStorageInternalToSdExportPreservesPriorInternalBackupAndDeletesStaleInternalPrev() {
        val tmp = Files.createTempDirectory("swarm-fix9-backup").toFile()
        try {
            val prefsDir = File(tmp, "prefs").apply { mkdirs() }
            val sdDir = File(tmp, "sd").apply { mkdirs() }
            val intDir = File(tmp, "internal").apply { mkdirs() }
            val sdFile = File(sdDir, "backup.json")
            val sdPrev = File(sdDir, "backup.prev.json")
            val intFile = File(intDir, "backup.json")
            val intPrev = File(intDir, "backup.prev.json")
            val intPrevBak = File(intDir, "backup.prev.json.bak")
            val sp = InMemorySharedPrefs()
            var allowSd = false
            val provider: () -> List<Pair<File, Boolean>> = {
                if (allowSd) listOf(sdFile to true, intFile to false)
                else listOf(File(sdDir, "blocked_dir").apply { mkdirs() } to true, intFile to false)
            }
            val store = PrefsStore(FakeContext(prefsDir, sp), provider)
            val mgr = BackupRotationManager { 50_000L }

            // Case A: 2 exports while SD is unavailable -> populates intFile (TEYES_COCKPIT) and intPrev (NIGHT_DRIVE)
            store.updatePrefs { it.copy(skin = LauncherSkin.NIGHT_DRIVE) }
            assertTrue(mgr.exportWithRotation(store, provider()).isSuccess)
            store.updatePrefs { it.copy(skin = LauncherSkin.TEYES_COCKPIT) }
            val expInt2 = mgr.exportWithRotation(store, provider())
            assertTrue(expInt2.isSuccess && expInt2.rotatedPreviousBackup)
            assertTrue(intFile.exists() && intPrev.exists())
            intPrevBak.writeText("{}")
            assertTrue(store.isBackupPreferInternal())

            // Now SD mounts -> export AMBIENT_HORIZON to SD:
            // Prior internal backup (TEYES_COCKPIT) MUST rotate into sdPrev; intFile & stale intPrev/.bak MUST be deleted!
            allowSd = true
            store.updatePrefs { it.copy(skin = LauncherSkin.AMBIENT_HORIZON) }
            val expSd = mgr.exportWithRotation(store, provider())
            assertEquals(BackupFailureReason.OK, expSd.reason)
            assertTrue("Cross-storage internal->SD export must rotate prior internal backup into sdPrev", expSd.rotatedPreviousBackup)
            assertTrue(sdFile.exists() && sdPrev.exists())
            assertFalse("Internal backup.json must be removed after SD export", intFile.exists())
            assertFalse("Stale internal backup.prev.json must be removed after SD export", intPrev.exists())
            assertFalse("Stale internal backup.prev.json.bak must be removed after SD export", intPrevBak.exists())
            assertEquals(LauncherSkin.TEYES_COCKPIT, SettingsBackupCodec.readBounded(sdPrev)?.skin)

            // restorePreviousBackup restores TEYES_COCKPIT cleanly
            val restored = mgr.restorePreviousBackup(store, provider())
            assertTrue(restored.isSuccess)
            assertEquals(LauncherSkin.TEYES_COCKPIT, store.state.value.skin)

            // Case B: Older SD + newer internal -> SD export rotates newer internal into sdPrev
            store.updatePrefs { it.copy(skin = LauncherSkin.NIGHT_DRIVE) }
            assertTrue(SettingsBackupCodec.writeAtomic(sdFile, store.buildBackupSnapshot()))
            Files.setLastModifiedTime(sdFile.toPath(), FileTime.fromMillis(1_700_000_000_000L))
            store.updatePrefs { it.copy(skin = LauncherSkin.AMBIENT_HORIZON) }
            assertTrue(SettingsBackupCodec.writeAtomic(intFile, store.buildBackupSnapshot()))
            Files.setLastModifiedTime(intFile.toPath(), FileTime.fromMillis(1_700_000_060_000L))
            store.updatePrefs { it.copy(skin = LauncherSkin.TEYES_COCKPIT) }
            val expNewerInt = mgr.exportWithRotation(store, provider())
            assertTrue(expNewerInt.isSuccess && expNewerInt.rotatedPreviousBackup)
            assertEquals("Newer internal backup must win rotation over older SD backup", LauncherSkin.AMBIENT_HORIZON, SettingsBackupCodec.readBounded(sdPrev)?.skin)

            // Case C: Equal mtime tie with backupPreferInternal=true -> internal wins tie
            allowSd = false
            store.updatePrefs { it.copy(skin = LauncherSkin.NIGHT_DRIVE) }
            assertTrue(mgr.exportWithRotation(store, provider()).isSuccess) // sets backupPreferInternal=true
            allowSd = true
            store.updatePrefs { it.copy(skin = LauncherSkin.TEYES_COCKPIT) }
            assertTrue(SettingsBackupCodec.writeAtomic(sdFile, store.buildBackupSnapshot()))
            val sameTs = FileTime.fromMillis(1_700_000_120_000L)
            Files.setLastModifiedTime(sdFile.toPath(), sameTs)
            Files.setLastModifiedTime(intFile.toPath(), sameTs)
            store.updatePrefs { it.copy(skin = LauncherSkin.AMBIENT_HORIZON) }
            val expTie = mgr.exportWithRotation(store, provider())
            assertTrue(expTie.isSuccess && expTie.rotatedPreviousBackup)
            assertEquals("Same-mtime tie with preferInternal=true must preserve internal backup", LauncherSkin.NIGHT_DRIVE, SettingsBackupCodec.readBounded(sdPrev)?.skin)
        } finally {
            tmp.deleteRecursively()
        }
    }

    // =========================================================================
    // Fix #10 (P3 #9.9): Elm327Protocol.parseBatteryVoltage 2-decimal ATRV support
    // =========================================================================

    @Test
    fun fix10_elm327ParseBatteryVoltageAcceptsOneAndTwoDecimalsAndRejectsThreeDecimals() {
        assertEquals(12.65, Elm327Protocol.parseBatteryVoltage("12.65V")!!, 1e-6)
        assertEquals(14.18, Elm327Protocol.parseBatteryVoltage("ATRV\r14.18 V\r>")!!, 1e-6)
        assertEquals(13.85, Elm327Protocol.parseBatteryVoltage("13,85v")!!, 1e-6)
        assertEquals(12.65, Elm327Protocol.parseBatteryVoltage("12.65")!!, 1e-6)
        assertEquals(6.0, Elm327Protocol.parseBatteryVoltage("6.00V")!!, 1e-6)
        assertEquals(18.5, Elm327Protocol.parseBatteryVoltage("18.50V")!!, 1e-6)
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("14.2V")!!, 1e-6)

        assertNull("3 fractional digits must stay rejected", Elm327Protocol.parseBatteryVoltage("12.654V"))
        assertNull("Below 6.0V with 2 decimals rejected", Elm327Protocol.parseBatteryVoltage("5.99V"))
        assertNull("Above 18.5V with 2 decimals rejected", Elm327Protocol.parseBatteryVoltage("18.51V"))
    }
}
