package tools.hulauncher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.data.WeatherRepository
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.ui.components.WeatherMetricFormatter
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class WeatherRepositoryTest {
    companion object {
        private const val STD_ATM_HPA = 1_013.25
        private const val STD_ATM_MMHG = 760.0
        private const val EARTH_RADIUS_M = 6_371_000.0
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
    }

    /** Independent first-principles atmospheric conversion: 1 atm = 1013.25 hPa = 760 mmHg. */
    private fun oracleHpaToMmHgClamped(hpa: Double): Int =
        (hpa * (STD_ATM_MMHG / STD_ATM_HPA)).roundToInt().coerceIn(650, 850)

    /** Independent spherical Law-of-Cosines distance oracle for displacement threshold tests. */
    private fun oracleSphericalMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        return EARTH_RADIUS_M * acos((sin(p1) * sin(p2) + cos(p1) * cos(p2) * cos(dl)).coerceIn(-1.0, 1.0))
    }

    @Test
    fun parsesAllWmoCodesAndValidOpenMeteoPayloadsWithExactAtmosphericPhysicsOracle() {
        val expectedWmo = mapOf(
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
            99 to ("Гроза" to "⚡"),
            -1 to ("Облачно" to "⛅"),
            4 to ("Облачно" to "⛅"),
            100 to ("Облачно" to "⛅")
        )
        for ((code, expectedPair) in expectedWmo) {
            assertEquals("WMO direct map mismatch for $code", expectedPair, WeatherRepository.mapWmoCode(code))
            val json = """
                {
                  "current": {
                    "temperature_2m": -12.6,
                    "apparent_temperature": -17.2,
                    "weather_code": $code,
                    "wind_speed_10m": 18.4,
                    "relative_humidity_2m": 67.6,
                    "surface_pressure": 1013.25
                  },
                  "daily": {
                    "temperature_2m_min": [-19.4],
                    "temperature_2m_max": [-9.6]
                  }
                }
            """.trimIndent()
            val info = WeatherRepository.parseOpenMeteoJson(json, updatedAtMs = 1_700_000_000_000L)
            assertNotNull("Valid JSON failed for WMO=$code", info)
            info!!
            assertEquals(-13, info.tempC)
            assertEquals(-17, info.feelsLikeC)
            assertEquals(-19, info.minC)
            assertEquals(-10, info.maxC)
            assertEquals(18, info.windKmh)
            assertEquals(68, info.humidityPercent)
            assertEquals(760, info.pressureMmHg)
            assertEquals(code, info.wmoCode)
            assertEquals(expectedPair.first, info.conditionRu)
            assertEquals(expectedPair.second, info.iconSymbol)
            assertFalse(info.isOfflineCache)
        }

        // Sweep barometric pressure from 500..1300 hPa in 5 hPa increments against independent physics oracle
        for (hpaInt in 500..1_300 step 5) {
            val hpa = hpaInt.toDouble()
            val json = """{"current":{"temperature_2m":0.0,"surface_pressure":$hpa}}"""
            val parsed = WeatherRepository.parseOpenMeteoJson(json, 1_000L)!!
            assertEquals("Pressure mismatch at $hpa hPa", oracleHpaToMmHgClamped(hpa), parsed.pressureMmHg)
        }
    }

    @Test
    fun enforcesExactClampBoundariesForTemperatureWindHumidityAndPressure() {
        // Temperature exact clamp boundaries: -91/-90/-89 and 69/70/71 + extreme +/-1e12 and -0.0
        val tempCases = listOf(
            -1e12 to -90,
            -91.0 to -90,
            -90.0 to -90,
            -89.0 to -89,
            -0.0 to 0,
            0.0 to 0,
            69.0 to 69,
            70.0 to 70,
            71.0 to 70,
            1e12 to 70
        )
        for ((raw, expected) in tempCases) {
            val json = """
                {
                  "current": {"temperature_2m": $raw, "apparent_temperature": $raw},
                  "daily": {"temperature_2m_min": [$raw], "temperature_2m_max": [$raw]}
                }
            """.trimIndent()
            val info = WeatherRepository.parseOpenMeteoJson(json, 1_000L)!!
            assertEquals("tempC clamp failed for $raw", expected, info.tempC)
            assertEquals("feelsLikeC clamp failed for $raw", expected, info.feelsLikeC)
            assertEquals("minC clamp failed for $raw", expected, info.minC)
            assertEquals("maxC clamp failed for $raw", expected, info.maxC)
        }

        // Fallback daily range (temp +/- 2) stays strictly within [-90, 70]
        val fbLow = WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":-90.0}}""", 1_000L)!!
        assertEquals(-90, fbLow.minC)
        assertEquals(-88, fbLow.maxC)
        val fbHigh = WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":70.0}}""", 1_000L)!!
        assertEquals(68, fbHigh.minC)
        assertEquals(70, fbHigh.maxC)

        // Wind exact clamp boundaries: -1/0/1/299/300/301 and +/-1e9
        for ((raw, expected) in listOf(-1e9 to 0, -1.0 to 0, -0.0 to 0, 0.0 to 0, 1.0 to 1, 299.0 to 299, 300.0 to 300, 301.0 to 300, 1e9 to 300)) {
            val info = WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":0.0,"wind_speed_10m":$raw}}""", 1_000L)!!
            assertEquals("windKmh clamp failed for $raw", expected, info.windKmh)
        }

        // Humidity exact clamp boundaries: -1/0/1/99/100/101 and +/-1e9
        for ((raw, expected) in listOf(-1e9 to 0, -1.0 to 0, 0.0 to 0, 1.0 to 1, 99.0 to 99, 100.0 to 100, 101.0 to 100, 1e9 to 100)) {
            val info = WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":0.0,"relative_humidity_2m":$raw}}""", 1_000L)!!
            assertEquals("humidity clamp failed for $raw", expected, info.humidityPercent)
        }

        // Pressure valid hPa gate [500, 1300] and mmHg clamp [650, 850]
        val pressureCases: List<Pair<Double, Int?>> = listOf(
            -50.0 to null,
            0.0 to null,
            499.9 to null,
            500.0 to 650,
            865.0 to 650,
            868.0 to 651,
            1_000.0 to 750,
            1_013.25 to 760,
            1_132.0 to 849,
            1_135.0 to 850,
            1_300.0 to 850,
            1_300.1 to null,
            101_325.0 to null
        )
        for ((rawHpa, expectedMmHg) in pressureCases) {
            val info = WeatherRepository.parseOpenMeteoJson("""{"current":{"temperature_2m":0.0,"surface_pressure":$rawHpa}}""", 1_000L)!!
            assertEquals("pressureMmHg mismatch for $rawHpa hPa", expectedMmHg, info.pressureMmHg)
        }
    }

    @Test
    fun adversarialJsonFuzzerSurvivesMalformedTruncatedDeeplyNestedAndOversizedPayloads() {
        // 1. Handcrafted adversarial payloads
        val mustReturnNull = listOf(
            "",
            "   ",
            "[]",
            "null",
            "not valid json {{{",
            """{"daily":{"temperature_2m_min":[1]}}""",
            """{"current":null}""",
            """{"current":[]}""",
            """{"current":{}}""",
            """{"current":{"temperature_2m":null,"weather_code":0}}""",
            """{"current":{"temperature_2m":"NaN"}}""",
            """{"current":{"temperature_2m":"Infinity"}}""",
            """{"current":{"temperature_2m":"-Infinity"}}""",
            """{"current":{"temperature_2m":"1e309"}}""",
            """{"current":{"temperature_2m":{}}}""",
            """{"current":{"temperature_2m":[]}}""",
            // Deeply nested JSON (exceeds org.json nesting depth 512)
            "{\"a\":".repeat(600) + "1" + "}".repeat(600),
            // Oversized invalid payload (256 KB)
            "{\"junk\":\"" + "x".repeat(256 * 1024) + "\"}"
        )
        for ((idx, payload) in mustReturnNull.withIndex()) {
            assertNull("Adversarial payload #$idx must return null", WeatherRepository.parseOpenMeteoJson(payload, 1_000L))
        }

        // 2. Null / non-finite / wrong-type secondary fields fall back cleanly without crashing
        val messyValid = """
            {
              "current": {
                "temperature_2m": 5.4,
                "apparent_temperature": "NaN",
                "weather_code": null,
                "wind_speed_10m": "Infinity",
                "relative_humidity_2m": "NaN",
                "surface_pressure": "-Infinity"
              },
              "daily": {
                "temperature_2m_min": [null],
                "temperature_2m_max": ["bad"]
              }
            }
        """.trimIndent()
        val parsedMessy = WeatherRepository.parseOpenMeteoJson(messyValid, 1_700_000_000_000L)!!
        assertEquals(5, parsedMessy.tempC)
        assertEquals(5, parsedMessy.feelsLikeC)
        assertEquals(3, parsedMessy.minC)
        assertEquals(7, parsedMessy.maxC)
        assertEquals(0, parsedMessy.windKmh)
        assertEquals(0, parsedMessy.wmoCode)
        assertNull(parsedMessy.humidityPercent)
        assertNull(parsedMessy.pressureMmHg)
        val cachedCopy: WeatherInfo = parsedMessy.copy(isOfflineCache = true)
        assertTrue(cachedCopy.isOfflineCache)

        // Empty daily arrays fallback cleanly
        val emptyDaily = """{"current":{"temperature_2m":8.0,"wind_speed_10m":-12.6},"daily":{"temperature_2m_min":[],"temperature_2m_max":[]}}"""
        val parsedEmptyDaily = WeatherRepository.parseOpenMeteoJson(emptyDaily, 2_000L)!!
        assertEquals(6, parsedEmptyDaily.minC)
        assertEquals(10, parsedEmptyDaily.maxC)
        assertEquals(0, parsedEmptyDaily.windKmh)

        // 3. Every single strict prefix (truncation at every byte offset!) of a valid payload must return null without throwing
        val validSample = """{"current":{"temperature_2m":12.3,"apparent_temperature":10.1,"weather_code":61,"wind_speed_10m":15.0,"relative_humidity_2m":80,"surface_pressure":1005.0},"daily":{"temperature_2m_min":[4.0],"temperature_2m_max":[16.0]}}"""
        assertNotNull(WeatherRepository.parseOpenMeteoJson(validSample, 1_000L))
        for (len in 0 until validSample.length) {
            assertNull("Truncated prefix len=$len must return null", WeatherRepository.parseOpenMeteoJson(validSample.substring(0, len), 1_000L))
        }

        // 4. Deterministic 250-sample random fuzzing (random corrupt JSON mutations & random valid numbers)
        val rng = Random(20261128)
        for (i in 0 until 250) {
            if (i % 2 == 0) {
                val sb = StringBuilder(64)
                val alphabet = "{}[],:\"0123456789.-eENaInf\\ntrufls "
                repeat(rng.nextInt(1, 120)) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
                val res = WeatherRepository.parseOpenMeteoJson(sb.toString(), 1_000L)
                if (res != null) {
                    assertTrue(res.tempC in -90..70 && res.windKmh in 0..300)
                }
            } else {
                val t = rng.nextDouble(-500.0, 500.0)
                val w = rng.nextDouble(-200.0, 800.0)
                val h = rng.nextDouble(-100.0, 300.0)
                val p = rng.nextDouble(-100.0, 2000.0)
                val json = """{"current":{"temperature_2m":$t,"wind_speed_10m":$w,"relative_humidity_2m":$h,"surface_pressure":$p}}"""
                val info = WeatherRepository.parseOpenMeteoJson(json, 1_000L)!!
                assertTrue(info.tempC in -90..70)
                assertTrue(info.feelsLikeC in -90..70)
                assertTrue(info.minC in -90..70)
                assertTrue(info.maxC in -90..70)
                assertTrue(info.windKmh in 0..300)
                assertTrue(info.humidityPercent == null || info.humidityPercent in 0..100)
                assertTrue(info.pressureMmHg == null || info.pressureMmHg in 650..850)
            }
        }
    }

    @Test
    fun blackIceRiskExhaustiveMatrixCovers4551TempByWmoCombinations() {
        var cells = 0
        for (tempC in -20..20) {
            for (wmo in -5..105) {
                val isFreezingPrecip = wmo == 56 || wmo == 57 || wmo == 66 || wmo == 67
                val isWetOrFog = wmo == 45 || wmo == 48 || wmo in 51..86 || wmo in 95..99
                val expected = when {
                    isFreezingPrecip && tempC in -12..2 -> BlackIceRisk.HIGH
                    isWetOrFog && tempC in -5..3 -> BlackIceRisk.HIGH
                    tempC in -4..3 -> BlackIceRisk.CAUTION
                    else -> BlackIceRisk.NONE
                }
                assertEquals(
                    "Black-ice mismatch at tempC=$tempC wmo=$wmo",
                    expected,
                    DriverAssistRules.evaluateBlackIceRisk(tempC, wmo)
                )
                cells++
            }
        }
        assertEquals(41 * 111, cells)

        // Verify exact critical Siberian boundary rows
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-13, 66))  // freezing rain below -12 -> NONE
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(-12, 66))  // freezing rain at -12 -> HIGH
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(-6, 66))   // freezing rain at -6 -> HIGH
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-6, 61))   // regular rain below -5 -> NONE
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(-5, 66))   // wet at -5 -> HIGH
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-5, 0))    // dry at -5 -> NONE
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(-4, 0)) // dry at -4 -> CAUTION
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(3, 0))  // dry at +3 -> CAUTION
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(3, 45))    // fog at +3 -> HIGH
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(4, 45))    // fog at +4 -> NONE
    }

    @Test
    fun offlineIceCacheFreshnessExactSecondMillisecondAndClockRollbackBoundaries() {
        val maxAgeMin = 360L // 6 hours
        val baseMin = 28_333_333L
        val alignedUpdatedMs = baseMin * 60_000L

        // Invalid updatedAtMs (0 or negative) is NEVER fresh
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, 0L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, -1L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(0L, 0L))

        // Exact second / millisecond steps from aligned minute timestamp
        assertTrue("0s elapsed -> fresh", WeatherMetricFormatter.isOfflineIceCacheFresh((alignedUpdatedMs) / 60_000L, alignedUpdatedMs))
        assertTrue("59s elapsed -> fresh", WeatherMetricFormatter.isOfflineIceCacheFresh((alignedUpdatedMs + 59_000L) / 60_000L, alignedUpdatedMs))
        assertTrue("60s elapsed -> fresh", WeatherMetricFormatter.isOfflineIceCacheFresh((alignedUpdatedMs + 60_000L) / 60_000L, alignedUpdatedMs))
        assertTrue("360m - 1ms -> fresh", WeatherMetricFormatter.isOfflineIceCacheFresh((alignedUpdatedMs + maxAgeMin * 60_000L - 1L) / 60_000L, alignedUpdatedMs))
        assertTrue("exact 360m -> fresh", WeatherMetricFormatter.isOfflineIceCacheFresh((alignedUpdatedMs + maxAgeMin * 60_000L) / 60_000L, alignedUpdatedMs))
        assertTrue("360m + 59.999s (same 360th minute bucket) -> fresh", WeatherMetricFormatter.isOfflineIceCacheFresh((alignedUpdatedMs + maxAgeMin * 60_000L + 59_999L) / 60_000L, alignedUpdatedMs))
        assertFalse("361m -> stale", WeatherMetricFormatter.isOfflineIceCacheFresh((alignedUpdatedMs + (maxAgeMin + 1L) * 60_000L) / 60_000L, alignedUpdatedMs))

        // End-of-minute updatedAtMs (xx:59.999): exact 360m is still bucket +360 (fresh), +1ms flips to bucket +361 (stale!)
        val endOfMinuteMs = baseMin * 60_000L + 59_999L
        assertTrue("360m at end-of-minute -> fresh", WeatherMetricFormatter.isOfflineIceCacheFresh((endOfMinuteMs + maxAgeMin * 60_000L) / 60_000L, endOfMinuteMs))
        assertFalse("360m + 1ms crosses into 361st minute -> stale", WeatherMetricFormatter.isOfflineIceCacheFresh((endOfMinuteMs + maxAgeMin * 60_000L + 1L) / 60_000L, endOfMinuteMs))

        // Clock rollback (minuteEpoch < updatedAtMs / 60_000L) MUST return false
        assertFalse("1 minute clock rollback -> stale", WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin - 1L, alignedUpdatedMs))
        assertFalse("1 hour clock rollback -> stale", WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin - 60L, alignedUpdatedMs))
        assertFalse("Epoch 0 clock rollback -> stale", WeatherMetricFormatter.isOfflineIceCacheFresh(0L, alignedUpdatedMs))
        assertFalse("Future minuteEpoch far beyond 360m -> stale", WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin + 10_000L, alignedUpdatedMs))
    }

    @Test
    fun forecastUrlValidationAndDisplacementTriggerMatchIndependentSphericalOracle() {
        val url = WeatherRepository.buildForecastUrl(KEM_LAT, KEM_LON)!!
        assertTrue(url.startsWith("https://api.open-meteo.com/v1/forecast?"))
        assertTrue(url.contains("latitude=55.35&"))
        assertTrue(url.contains("longitude=86.09&"))
        assertTrue(url.contains("relative_humidity_2m"))
        assertTrue(url.contains("surface_pressure"))
        assertNotNull(WeatherRepository.buildForecastUrl(-85.05, -180.0))
        assertNotNull(WeatherRepository.buildForecastUrl(85.05, 180.0))
        for ((lat, lon) in listOf(-85.06 to 86.0, 85.06 to 86.0, 55.35 to -180.01, 55.35 to 180.01, Double.NaN to 86.0, 55.35 to Double.POSITIVE_INFINITY)) {
            assertNull("Invalid coords ($lat, $lon) must return null URL", WeatherRepository.buildForecastUrl(lat, lon))
        }

        // Compute exact 5,000m offset independently via spherical geometry: dLat = d / R
        val dLat4990 = Math.toDegrees(4_990.0 / EARTH_RADIUS_M)
        val dLat5010 = Math.toDegrees(5_010.0 / EARTH_RADIUS_M)
        assertTrue(oracleSphericalMeters(KEM_LAT, KEM_LON, KEM_LAT + dLat4990, KEM_LON) < 5_000.0)
        assertTrue(oracleSphericalMeters(KEM_LAT, KEM_LON, KEM_LAT + dLat5010, KEM_LON) > 5_000.0)

        assertFalse(WeatherRepository.hasMovedBeyondThreshold(KEM_LAT, KEM_LON, KEM_LAT, KEM_LON))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(KEM_LAT, KEM_LON, KEM_LAT + dLat4990, KEM_LON))
        assertTrue(WeatherRepository.hasMovedBeyondThreshold(KEM_LAT, KEM_LON, KEM_LAT + dLat5010, KEM_LON))

        // Custom 100m threshold & non-finite / out-of-bounds guards
        val dLat95 = Math.toDegrees(95.0 / EARTH_RADIUS_M)
        val dLat105 = Math.toDegrees(105.0 / EARTH_RADIUS_M)
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(KEM_LAT, KEM_LON, KEM_LAT + dLat95, KEM_LON, 100.0))
        assertTrue(WeatherRepository.hasMovedBeyondThreshold(KEM_LAT, KEM_LON, KEM_LAT + dLat105, KEM_LON, 100.0))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(Double.NaN, KEM_LON, KEM_LAT + 0.1, KEM_LON))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(KEM_LAT, Double.POSITIVE_INFINITY, KEM_LAT + 0.1, KEM_LON))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(KEM_LAT, KEM_LON, 95.0, KEM_LON))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(KEM_LAT, KEM_LON, KEM_LAT + 0.1, Double.NaN))
    }
}
