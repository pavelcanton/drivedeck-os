package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure JVM interaction suite covering [WeatherRepository] geo/URL/JSON/WMO helpers,
 * [QuickApp] resolution & labeling, and [AppCatalogRepository.resolveAndLaunchPackage].
 */
class WeatherAndAppCatalogInteractionsTest {

    // -------------------------------------------------------------------------
    // 1. WeatherRepository geo & URL (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun weatherGeo_isValidCoordinate_acceptsKemerovoAndExactMercatorBoundsAndRejectsOutside() {
        assertTrue(WeatherRepository.isValidCoordinate(55.354968, 86.087314))
        assertTrue(WeatherRepository.isValidCoordinate(0.0, 0.0))
        assertTrue(WeatherRepository.isValidCoordinate(-85.05, -180.0))
        assertTrue(WeatherRepository.isValidCoordinate(85.05, 180.0))

        assertFalse(WeatherRepository.isValidCoordinate(85.051, 86.0))
        assertFalse(WeatherRepository.isValidCoordinate(-85.051, 86.0))
        assertFalse(WeatherRepository.isValidCoordinate(90.0, 0.0))
        assertFalse(WeatherRepository.isValidCoordinate(55.0, 180.01))
        assertFalse(WeatherRepository.isValidCoordinate(55.0, -180.01))
        assertFalse(WeatherRepository.isValidCoordinate(Double.NaN, 86.0))
        assertFalse(WeatherRepository.isValidCoordinate(55.0, Double.POSITIVE_INFINITY))
        assertFalse(WeatherRepository.isValidCoordinate(Double.NEGATIVE_INFINITY, 86.0))
    }

    @Test
    fun weatherGeo_hasMovedBeyondThreshold_enforcesExact5KmAndCustomBoundaries() {
        val baseLat = 55.354968
        val baseLon = 86.087314
        // 1 deg latitude ~ 111.195 km -> 0.044 deg ~ 4.89 km (< 5 km), 0.046 deg ~ 5.11 km (>= 5 km)
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, baseLat, baseLon))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, baseLat + 0.044, baseLon))
        assertTrue(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, baseLat + 0.046, baseLon))

        // Custom 100m threshold: 0.0005 deg ~ 55.6 m (< 100m), 0.0012 deg ~ 133 m (>= 100m)
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, baseLat + 0.0005, baseLon, 100.0))
        assertTrue(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, baseLat + 0.0012, baseLon, 100.0))
    }

    @Test
    fun weatherGeo_hasMovedBeyondThreshold_rejectsNonFiniteOrOutOfRangeCoordinates() {
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(Double.NaN, 86.0, 55.4, 86.1))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(55.3, Double.NEGATIVE_INFINITY, 55.4, 86.1))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(55.3, 86.0, 86.0, 86.1)) // lat > 85.05 invalid
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(55.3, 86.0, 55.4, Double.POSITIVE_INFINITY))
    }

    @Test
    fun weatherGeo_buildForecastUrl_isLocaleIndependentAndNullOnInvalidCoords() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY) // uses comma as decimal separator
            val url = WeatherRepository.buildForecastUrl(55.354968, 86.087314)
            assertNotNull(url)
            assertTrue(url!!.startsWith("https://api.open-meteo.com/v1/forecast?"))
            assertTrue("URL must use dot decimals", url.contains("latitude=55.35&longitude=86.09"))
            assertFalse("URL must never contain decimal commas", url.contains("55,35"))
            assertTrue(url.contains("surface_pressure"))
            assertTrue(url.contains("relative_humidity_2m"))

            assertNull(WeatherRepository.buildForecastUrl(Double.NaN, 86.0))
            assertNull(WeatherRepository.buildForecastUrl(85.5, 86.0))
            assertNull(WeatherRepository.buildForecastUrl(55.0, 181.0))
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun weatherGeo_hasMovedBeyondThreshold_isSymmetricAndDeterministicForValidPairs() {
        val pairs = listOf(
            Pair(55.35 to 86.08, 55.42 to 86.15),
            Pair(55.35 to 86.08, 55.36 to 86.09),
            Pair(-33.86 to 151.20, -33.95 to 151.20)
        )
        for ((a, b) in pairs) {
            val ab = WeatherRepository.hasMovedBeyondThreshold(a.first, a.second, b.first, b.second)
            val ba = WeatherRepository.hasMovedBeyondThreshold(b.first, b.second, a.first, a.second)
            assertEquals(ab, ba)
            assertEquals(ab, WeatherRepository.hasMovedBeyondThreshold(a.first, a.second, b.first, b.second))
        }
    }

    // -------------------------------------------------------------------------
    // 2. WeatherRepository JSON & WMO (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun parseOpenMeteoJson_parsesFullPayloadWithHumidityAndHpaToMmHgConversion() {
        val json = """
            {
              "current": {
                "temperature_2m": -5.6,
                "apparent_temperature": -11.4,
                "weather_code": 73,
                "wind_speed_10m": 18.7,
                "relative_humidity_2m": 82.4,
                "surface_pressure": 1013.25
              },
              "daily": {
                "temperature_2m_min": [-14.2],
                "temperature_2m_max": [-2.8]
              }
            }
        """.trimIndent()

        val info = WeatherRepository.parseOpenMeteoJson(json, updatedAtMs = 1_700_000_123_456L)
        assertNotNull(info)
        assertEquals(-6, info!!.tempC)
        assertEquals(-11, info.feelsLikeC)
        assertEquals(-14, info.minC)
        assertEquals(-3, info.maxC)
        assertEquals(19, info.windKmh)
        assertEquals(73, info.wmoCode)
        assertEquals("Снег", info.conditionRu)
        assertEquals("❄", info.iconSymbol)
        assertEquals(1_700_000_123_456L, info.updatedAtMs)
        assertFalse(info.isOfflineCache)
        assertEquals(82, info.humidityPercent)
        assertEquals(760, info.pressureMmHg)
    }

    @Test
    fun parseOpenMeteoJson_enforcesExactClampingBoundsForTempWindHumidityAndPressure() {
        val extremeHigh = """
            {
              "current": {
                "temperature_2m": 120.0,
                "apparent_temperature": 140.0,
                "weather_code": 0,
                "wind_speed_10m": 500.0,
                "relative_humidity_2m": 140.0,
                "surface_pressure": 1300.0
              },
              "daily": {
                "temperature_2m_min": [-150.0],
                "temperature_2m_max": [150.0]
              }
            }
        """.trimIndent()
        val hi = WeatherRepository.parseOpenMeteoJson(extremeHigh, 100L)!!
        assertEquals(70, hi.tempC)
        assertEquals(70, hi.feelsLikeC)
        assertEquals(-90, hi.minC)
        assertEquals(70, hi.maxC)
        assertEquals(300, hi.windKmh)
        assertEquals(100, hi.humidityPercent)
        assertEquals(850, hi.pressureMmHg) // 1300 * 0.750062 = 975 -> clamped to 850

        // Pressure outside [500, 1300] hPa rejected as null; negative wind/humidity clamped to 0
        val outOfRangePressure = """
            {
              "current": {
                "temperature_2m": -120.0,
                "wind_speed_10m": -15.0,
                "relative_humidity_2m": -5.0,
                "surface_pressure": 499.9
              }
            }
        """.trimIndent()
        val lo = WeatherRepository.parseOpenMeteoJson(outOfRangePressure, 200L)!!
        assertEquals(-90, lo.tempC)
        assertEquals(0, lo.windKmh)
        assertEquals(0, lo.humidityPercent)
        assertNull(lo.pressureMmHg)
    }

    @Test
    fun parseOpenMeteoJson_rejectsMalformedMissingCurrentAndMissingTemperature() {
        assertNull(WeatherRepository.parseOpenMeteoJson("", 1L))
        assertNull(WeatherRepository.parseOpenMeteoJson("{not json", 1L))
        assertNull(WeatherRepository.parseOpenMeteoJson("""{"daily":{}}""", 1L))
        assertNull(WeatherRepository.parseOpenMeteoJson("""{"current":{}}""", 1L))
        assertNull(WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":null}}""", 1L))
        assertNull(WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":"bad"}}""", 1L))
    }

    @Test
    fun parseOpenMeteoJson_handlesOmittedDailyHumidityAndPressureFieldsGracefully() {
        val minimal = """
            {
              "current": {
                "temperature_2m": 15.0,
                "relative_humidity_2m": null,
                "surface_pressure": null
              }
            }
        """.trimIndent()
        val info = WeatherRepository.parseOpenMeteoJson(minimal, 500L)!!
        assertEquals(15, info.tempC)
        assertEquals(15, info.feelsLikeC)
        assertEquals(13, info.minC)
        assertEquals(17, info.maxC)
        assertEquals(0, info.windKmh)
        assertEquals(0, info.wmoCode)
        assertNull(info.humidityPercent)
        assertNull(info.pressureMmHg)
    }

    @Test
    fun mapWmoCode_coversAll28DocumentedCodesAndUnknownFallbackDeterministically() {
        val expected = mapOf(
            0 to ("Ясно" to "☀"),
            1 to ("Почти ясно" to "🌤"),
            2 to ("Перем. облачно" to "⛅"),
            3 to ("Пасмурно" to "☁"),
            45 to ("Туман" to "🌫"),
            48 to ("Туман" to "🌫"),
            51 to ("Морось" to "🌦"),
            53 to ("Морось" to "🌦"),
            55 to ("Морось" to "🌦"),
            56 to ("Ледяная морось" to "🌨"),
            57 to ("Ледяная морось" to "🌨"),
            61 to ("Дождь" to "🌧"),
            63 to ("Дождь" to "🌧"),
            65 to ("Дождь" to "🌧"),
            66 to ("Ледяной дождь" to "🌧"),
            67 to ("Ледяной дождь" to "🌧"),
            71 to ("Снег" to "❄"),
            73 to ("Снег" to "❄"),
            75 to ("Снег" to "❄"),
            77 to ("Снежная крупа" to "❄"),
            80 to ("Ливень" to "⛈"),
            81 to ("Ливень" to "⛈"),
            82 to ("Ливень" to "⛈"),
            85 to ("Снегопад" to "🌨"),
            86 to ("Снегопад" to "🌨"),
            95 to ("Гроза" to "⚡"),
            96 to ("Гроза" to "⚡"),
            99 to ("Гроза" to "⚡")
        )
        assertEquals(28, expected.size)
        for ((code, pair) in expected) {
            assertEquals("WMO $code", pair, WeatherRepository.mapWmoCode(code))
        }
        for (unknown in listOf(-1, 4, 44, 100, 999)) {
            assertEquals("Облачно" to "⛅", WeatherRepository.mapWmoCode(unknown))
        }
    }

    // -------------------------------------------------------------------------
    // 3. QuickApp & AppCatalogRepository.resolveAndLaunchPackage (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun quickApp_forPackage_resolvesEveryCandidateAliasAndRejectsUnknownOrBlank() {
        for (app in QuickApp.entries) {
            for (pkg in app.candidates) {
                assertEquals("Candidate $pkg must map to $app", app, QuickApp.forPackage(pkg))
            }
        }
        // Extra AOSP Bluetooth alias
        assertEquals(QuickApp.BLUETOOTH_AUDIO, QuickApp.forPackage("com.android.bluetooth"))

        assertNull(QuickApp.forPackage(""))
        assertNull(QuickApp.forPackage("com.unknown.app"))
        assertNull(QuickApp.forPackage("RU.YANDEX.YANDEXMAPS")) // case-sensitive
    }

    @Test
    fun quickApp_friendlyLabels_overrideOemPackagesFormatYandexAndCapitalizeFallback() {
        assertEquals("Радио FM", QuickApp.friendlyLabelOverride("com.acloud.stub.extradio"))
        assertEquals("Радио FM", QuickApp.friendlyLabelOverride("com.xyauto.radio"))
        assertEquals("ZLink", QuickApp.friendlyLabelOverride("com.zjinnova.zlink"))
        assertEquals("ZLink", QuickApp.friendlyLabelOverride("com.zjinnova.zlink5"))
        assertEquals("ZLink", QuickApp.friendlyLabelOverride("com.carlink.e"))
        assertEquals("BT Audio", QuickApp.friendlyLabelOverride("com.autochips.bluetooth"))
        assertEquals("Car Scanner", QuickApp.friendlyLabelOverride("com.ovz.carscanner.rustore"))
        assertEquals("DSP Звук", QuickApp.friendlyLabelOverride("com.xyauto.dspSetting"))
        assertNull(QuickApp.friendlyLabelOverride("ru.yandex.yandexmaps"))

        assertEquals("Я.Карты", QuickApp.friendlyFallbackLabel("ru.yandex.yandexmaps"))
        assertEquals("Я.Музыка", QuickApp.friendlyFallbackLabel("ru.yandex.music"))
        assertEquals("Радио FM", QuickApp.friendlyFallbackLabel("com.acloud.stub.extradio"))
        assertEquals("Dashcam", QuickApp.friendlyFallbackLabel("com.example.dashcam"))
        assertEquals("Tool", QuickApp.friendlyFallbackLabel("tool"))
        assertEquals("", QuickApp.friendlyFallbackLabel(""))
    }

    @Test
    fun appCatalog_resolveAndLaunchPackage_prefersDirectThenFallsBackToQuickGroup() {
        val directCalls = mutableListOf<String>()
        val quickCalls = mutableListOf<QuickApp>()

        // Direct succeeds -> returns QuickApp without calling quick fallback
        val directHit = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "ru.yandex.yandexnavi",
            launchDirect = { directCalls += it; true },
            launchQuick = { quickCalls += it; true }
        )
        assertEquals(QuickApp.YANDEX_MAPS, directHit)
        assertEquals(listOf("ru.yandex.yandexnavi"), directCalls)
        assertTrue(quickCalls.isEmpty())

        // Direct fails -> falls back to QuickApp group
        directCalls.clear()
        val fallbackHit = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "ru.yandex.yandexnavi",
            launchDirect = { directCalls += it; false },
            launchQuick = { quickCalls += it; true }
        )
        assertEquals(QuickApp.YANDEX_MAPS, fallbackHit)
        assertEquals(listOf("ru.yandex.yandexnavi"), directCalls)
        assertEquals(listOf(QuickApp.YANDEX_MAPS), quickCalls)

        // Both fail -> returns null
        val bothFail = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "ru.yandex.yandexnavi",
            launchDirect = { false },
            launchQuick = { false }
        )
        assertNull(bothFail)
    }

    @Test
    fun appCatalog_resolveAndLaunchPackage_redirectsAospBtStubAndHandlesUnknownPackages() {
        val directCalls = mutableListOf<String>()
        val quickCalls = mutableListOf<QuickApp>()

        // AOSP BT stub bypasses direct launch and invokes QuickApp.BLUETOOTH_AUDIO
        val btOk = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "com.android.bluetooth",
            launchDirect = { directCalls += it; true },
            launchQuick = { quickCalls += it; true }
        )
        assertEquals(QuickApp.BLUETOOTH_AUDIO, btOk)
        assertTrue(directCalls.isEmpty())
        assertEquals(listOf(QuickApp.BLUETOOTH_AUDIO), quickCalls)

        val btFail = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "com.android.bluetooth",
            launchDirect = { true },
            launchQuick = { false }
        )
        assertNull(btFail)

        // Unknown package invokes direct only, never quick, and returns null
        directCalls.clear(); quickCalls.clear()
        val unknown = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "com.thirdparty.dashcam",
            launchDirect = { directCalls += it; true },
            launchQuick = { quickCalls += it; true }
        )
        assertNull(unknown)
        assertEquals(listOf("com.thirdparty.dashcam"), directCalls)
        assertTrue(quickCalls.isEmpty())
    }

    @Test
    fun quickApp_defaultPinnedPackagesAreUniqueValidAndDeterministicAcrossLookups() {
        val defaults = QuickApp.DEFAULT_PINNED_PACKAGES
        assertTrue(defaults.isNotEmpty())
        assertTrue(defaults.size <= 8)
        assertEquals(defaults.size, defaults.toSet().size)
        for (pkg in defaults) {
            assertTrue("Default pinned $pkg must be valid syntax", SettingsBackupCodec.isValidPackageName(pkg))
            val resolved = QuickApp.forPackage(pkg)
            assertNotNull("Default pinned $pkg must belong to a QuickApp", resolved)
            assertEquals(resolved, QuickApp.forPackage(pkg))
        }
    }

    // -------------------------------------------------------------------------
    // 4. Stage-2 Hardening & AppCatalog Concurrency Tests (AT6, BT6)
    // -------------------------------------------------------------------------

    private class FakeCatalogContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "tools.hulauncher"
        override fun getSystemService(name: String): Any? = null
    }

    private class FakeImageBitmap : ImageBitmap {
        override val width: Int = 64
        override val height: Int = 64
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = true
        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    private fun awaitAppCatalogIdle(repo: AppCatalogRepository, timeoutMs: Long = 5_000L) {
        val scope = AppCatalogRepository::class.java.getDeclaredField("scope")
            .apply { isAccessible = true }
            .get(repo) as CoroutineScope
        val job = requireNotNull(scope.coroutineContext[Job])
        runBlocking {
            withTimeout(timeoutMs) {
                if (job.isCancelled) {
                    job.join()
                } else {
                    while (true) {
                        val children = job.children.toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                }
            }
        }
    }

    @Test
    fun weatherHttpAndAppLabel_enforceValidOversizeCapMinMaxOrderCrlfStripAndBigRetryAfter() {
        // AT6: valid >128 KiB Open-Meteo JSON MUST be rejected before JSONObject allocation
        val oversizedValid = """{"current":{"temperature_2m":1.0},"pad":"${"x".repeat(128 * 1024)}"}"""
        assertTrue(oversizedValid.length > 128 * 1024)
        assertNull(WeatherRepository.parseOpenMeteoJson(oversizedValid, 1_000L))

        // AT6: inverted minC > maxC normalized so minC <= maxC
        val invertedDaily = """
            {
              "current": {"temperature_2m": 5.0},
              "daily": {"temperature_2m_min": [18.0], "temperature_2m_max": [-4.0]}
            }
        """.trimIndent()
        val normalized = WeatherRepository.parseOpenMeteoJson(invertedDaily, 1_000L)!!
        assertEquals(-4, normalized.minC)
        assertEquals(18, normalized.maxC)
        assertTrue(normalized.minC <= normalized.maxC)

        // AT6: OsmTileHttpClient User-Agent CRLF stripping + 25-digit Retry-After -> 300_000L
        OsmTileHttpClient(FakeCatalogContext(), "DriveDeck/3.0\r\nX-Evil: 1\u0000\u007F") {}.use { client ->
            assertFalse(client.sanitizedUserAgent.any { it < ' ' || it == '\u007F' || it.isISOControl() })
            assertEquals("DriveDeck/3.0X-Evil: 1", client.sanitizedUserAgent)
        }
        OsmTileHttpClient(FakeCatalogContext(), "\r\n\u0000   ") {}.use { client ->
            assertEquals(TileRepository.APP_USER_AGENT, client.sanitizedUserAgent)
        }
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs("9999999999999999999999999", streak = 0))
        assertEquals(60_000L, OsmTileHttpClient.computeRateLimitBackoffMs("0000000000000000000000000", streak = 1))

        // AT6: AppCatalogRepository.sanitizeAppLabel
        val longRaw = "A".repeat(10_000)
        val longSanitized = AppCatalogRepository.sanitizeAppLabel(longRaw, "com.example.app")
        assertEquals(AppCatalogRepository.MAX_APP_LABEL_LEN, longSanitized.length)
        assertEquals("Yandex Maps", AppCatalogRepository.sanitizeAppLabel(" \r\n\u0000Yandex\t  Maps\u007F ", "com.fallback.app"))
        assertEquals("com.fallback.app", AppCatalogRepository.sanitizeAppLabel("   \r\n\u0000  ", "com.fallback.app"))
        assertEquals("com.fallback.app", AppCatalogRepository.sanitizeAppLabel(null, "com.fallback.app"))
    }

    @Test
    fun appCatalog_reloadApps_survivesSingleThrowingApkLabelAndRejectsStaleCancelledReload() {
        // BT6 part 1: throwing single APK loadLabel must NOT abort reloadApps or keep loadedOnce == false
        val entries = listOf(
            AppCatalogEntryRaw("com.good.zeta") { "  Zeta\r\nApp\u0000  " },
            AppCatalogEntryRaw("com.corrupt.oem") { throw RuntimeException("Corrupt OEM resources") },
            AppCatalogEntryRaw("com.good.alpha") { "Alpha" },
            AppCatalogEntryRaw("tools.hulauncher") { "SelfExcluded" }
        )
        AppCatalogRepository(
            context = FakeCatalogContext(),
            appListLoader = { entries },
            iconLoader = null
        ).use { repo ->
            repo.reloadApps()
            awaitAppCatalogIdle(repo)
            assertTrue("loadedOnce must become true despite one throwing APK", repo.loadedOnce.value)
            val apps = repo.apps.value
            assertEquals(3, apps.size)
            assertEquals(listOf("com.good.alpha", "com.corrupt.oem", "com.good.zeta"), apps.map { it.packageName })
            assertEquals("Alpha", apps[0].label)
            assertEquals("com.corrupt.oem", apps[1].label)
            assertEquals("Zeta App", apps[2].label)
        }

        // BT6 part 2: slower cancelled reloadApps blocked on barrier must NOT overwrite newer reloadApps
        val callNum = AtomicInteger(0)
        val call1Entered = CountDownLatch(1)
        val releaseCall1 = CountDownLatch(1)
        AppCatalogRepository(
            context = FakeCatalogContext(),
            appListLoader = {
                if (callNum.incrementAndGet() == 1) {
                    call1Entered.countDown()
                    releaseCall1.await(5, TimeUnit.SECONDS)
                    listOf(AppCatalogEntryRaw("com.stale.old") { "StaleOld" })
                } else {
                    listOf(AppCatalogEntryRaw("com.fresh.new") { "FreshNew" })
                }
            },
            iconLoader = null
        ).use { repo ->
            repo.reloadApps()
            assertTrue(call1Entered.await(5, TimeUnit.SECONDS))
            repo.reloadApps()
            runBlocking {
                withTimeout(5_000L) { repo.apps.first { list -> list.map { it.packageName } == listOf("com.fresh.new") } }
            }
            releaseCall1.countDown()
            awaitAppCatalogIdle(repo)
            assertEquals(listOf("com.fresh.new"), repo.apps.value.map { it.packageName })
        }
    }

    @Test
    fun appCatalog_preloadIcons_promotesExistingLruCacheAndRejectsStaleUnpinnedRace() {
        // BT6 part 3: preloadIcons promotes existing LRU iconCache hit into pinnedIconCache without re-decoding
        val decodeCounts = HashMap<String, AtomicInteger>()
        val unpinEntered = CountDownLatch(1)
        val releaseUnpin = CountDownLatch(1)

        AppCatalogRepository(
            context = FakeCatalogContext(),
            appListLoader = null,
            iconLoader = { pkg ->
                synchronized(decodeCounts) {
                    decodeCounts.getOrPut(pkg) { AtomicInteger(0) }.incrementAndGet()
                }
                if (pkg == "com.race.unpinned") {
                    unpinEntered.countDown()
                    releaseUnpin.await(5, TimeUnit.SECONDS)
                }
                LoadedIconResult(FakeImageBitmap(), 16_384)
            }
        ).use { repo ->
            // Warm com.example.promo via getIcon (not pinned -> goes into LRU iconCache)
            assertNull(repo.getIcon("com.example.promo"))
            awaitAppCatalogIdle(repo)
            assertTrue(repo.isLruIconCached("com.example.promo"))
            assertFalse(repo.isPinnedIconCached("com.example.promo"))
            assertEquals(1, synchronized(decodeCounts) { decodeCounts["com.example.promo"]?.get() ?: 0 })

            // preloadIcons must promote existing LRU entry into pinnedIconCache without re-decoding
            repo.preloadIcons(listOf("com.example.promo"))
            awaitAppCatalogIdle(repo)
            assertTrue(repo.isPinnedIconCached("com.example.promo"))
            assertEquals(1, synchronized(decodeCounts) { decodeCounts["com.example.promo"]?.get() ?: 0 })

            // Promoted pinned icon survives onTrimMemory()
            repo.onTrimMemory()
            assertNotNull(repo.getIcon("com.example.promo"))

            // Racing decode vs updatePinnedSet(emptyList()) must NOT re-insert into pinnedIconCache or iconCache
            repo.updatePinnedSet(listOf("com.race.unpinned"))
            assertNull(repo.getIcon("com.race.unpinned"))
            assertTrue(unpinEntered.await(5, TimeUnit.SECONDS))
            repo.updatePinnedSet(emptyList())
            releaseUnpin.countDown()
            awaitAppCatalogIdle(repo)
            assertFalse("Unpinned racing icon must not land in pinnedIconCache", repo.isPinnedIconCached("com.race.unpinned"))
            assertFalse("Epoch-invalidated racing icon must not land in iconCache", repo.isLruIconCached("com.race.unpinned"))
        }
    }

    @Test
    fun perf08_appCatalog_onTrimMemoryDefersIconRevisionBumpUntilForegroundResume() {
        assertEquals(1_048_576, AppCatalogRepository.resolveIconCacheBytes(isLowRam = true))
        assertEquals(2_621_440, AppCatalogRepository.resolveIconCacheBytes(isLowRam = false))
        AppCatalogRepository(
            context = FakeCatalogContext(),
            appListLoader = null,
            iconLoader = { LoadedIconResult(FakeImageBitmap(), 16_384) }
        ).use { repo ->
            assertEquals(2_621_440, repo.iconCacheMaxBytesForTest())
            assertNull(repo.getIcon("com.example.drawer"))
            awaitAppCatalogIdle(repo)
            assertTrue(repo.isLruIconCached("com.example.drawer"))
            assertTrue(repo.iconRevision.value >= 1L)
            val revBeforeTrim = repo.iconRevision.value

            // Background onTrimMemory evicts LRU icons without bumping iconRevision while backgrounded
            repo.onTrimMemory()
            assertFalse(repo.isLruIconCached("com.example.drawer"))
            awaitAppCatalogIdle(repo)
            assertEquals("onTrimMemory must not bump iconRevision before foreground resume", revBeforeTrim, repo.iconRevision.value)

            // onForegroundResume bumps iconRevision exactly once, then is idempotent
            repo.onForegroundResume()
            assertEquals(revBeforeTrim + 1L, repo.iconRevision.value)
            repo.onForegroundResume()
            assertEquals(revBeforeTrim + 1L, repo.iconRevision.value)
        }
    }
}
