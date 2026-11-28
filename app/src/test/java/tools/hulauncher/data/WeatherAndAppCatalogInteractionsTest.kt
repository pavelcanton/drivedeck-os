package tools.hulauncher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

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
}
