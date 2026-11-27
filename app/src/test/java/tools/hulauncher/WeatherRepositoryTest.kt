package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.data.WeatherRepository

class WeatherRepositoryTest {
    @Test
    fun parsesValidOpenMeteoJsonAccurately() {
        val json = """
            {
              "current": {
                "temperature_2m": -12.6,
                "apparent_temperature": -17.2,
                "weather_code": 73,
                "wind_speed_10m": 18.4
              },
              "daily": {
                "temperature_2m_min": [-19.4],
                "temperature_2m_max": [-9.6]
              }
            }
        """.trimIndent()

        val info = WeatherRepository.parseOpenMeteoJson(json, updatedAtMs = 1_700_000_000_000L)
        assertNotNull(info)
        info!!
        assertEquals(-13, info.tempC)
        assertEquals(-17, info.feelsLikeC)
        assertEquals(-19, info.minC)
        assertEquals(-10, info.maxC)
        assertEquals(18, info.windKmh)
        assertEquals(73, info.wmoCode)
        assertEquals("Снег", info.conditionRu)
        assertEquals("❄", info.iconSymbol)
        assertFalse(info.isOfflineCache)
        assertNull(info.humidityPercent)
        assertNull(info.pressureMmHg)
    }

    @Test
    fun parsesHumidityAndConvertsSurfacePressureHpaToMmHg() {
        val json = """
            {
              "current": {
                "temperature_2m": 14.2,
                "apparent_temperature": 13.0,
                "weather_code": 1,
                "wind_speed_10m": 7.6,
                "relative_humidity_2m": 67.6,
                "surface_pressure": 1013.25
              },
              "daily": {
                "temperature_2m_min": [9.1],
                "temperature_2m_max": [18.7]
              }
            }
        """.trimIndent()

        val info = WeatherRepository.parseOpenMeteoJson(json, updatedAtMs = 1_700_000_000_000L)
        assertNotNull(info)
        info!!
        assertEquals(68, info.humidityPercent)
        assertEquals(760, info.pressureMmHg)

        val cached = info.copy(isOfflineCache = true)
        assertEquals(68, cached.humidityPercent)
        assertEquals(760, cached.pressureMmHg)
    }

    @Test
    fun clampsBoundaryHumidityAndPressureAndRejectsNonFiniteOrBogusPressure() {
        val boundaryHigh = """
            {
              "current": {
                "temperature_2m": 10.0,
                "relative_humidity_2m": 115.4,
                "surface_pressure": 1200.0
              }
            }
        """.trimIndent()
        val high = WeatherRepository.parseOpenMeteoJson(boundaryHigh, 1_000L)!!
        assertEquals(100, high.humidityPercent)
        assertEquals(850, high.pressureMmHg)

        val boundaryLow = """
            {
              "current": {
                "temperature_2m": -2.0,
                "relative_humidity_2m": -5.2,
                "surface_pressure": 800.0
              }
            }
        """.trimIndent()
        val low = WeatherRepository.parseOpenMeteoJson(boundaryLow, 1_000L)!!
        assertEquals(0, low.humidityPercent)
        assertEquals(650, low.pressureMmHg)

        val nonFiniteAndNull = """
            {
              "current": {
                "temperature_2m": 3.0,
                "relative_humidity_2m": "NaN",
                "surface_pressure": "Infinity"
              }
            }
        """.trimIndent()
        val badStrings = WeatherRepository.parseOpenMeteoJson(nonFiniteAndNull, 1_000L)!!
        assertNull(badStrings.humidityPercent)
        assertNull(badStrings.pressureMmHg)

        val zeroPressure = """{"current":{"temperature_2m":3.0,"relative_humidity_2m":null,"surface_pressure":0.0}}"""
        val zeroInfo = WeatherRepository.parseOpenMeteoJson(zeroPressure, 1_000L)!!
        assertNull(zeroInfo.humidityPercent)
        assertNull(zeroInfo.pressureMmHg)

        val pascalsInsteadOfHpa = """{"current":{"temperature_2m":3.0,"surface_pressure":101325.0}}"""
        assertNull(WeatherRepository.parseOpenMeteoJson(pascalsInsteadOfHpa, 1_000L)!!.pressureMmHg)

        val negativePressure = """{"current":{"temperature_2m":3.0,"surface_pressure":-50.0}}"""
        assertNull(WeatherRepository.parseOpenMeteoJson(negativePressure, 1_000L)!!.pressureMmHg)
    }

    @Test
    fun handlesNullFieldsAndMissingDailyArraysWithoutCrashingOrNan() {
        val jsonWithNulls = """
            {
              "current": {
                "temperature_2m": 5.4,
                "apparent_temperature": null,
                "weather_code": null,
                "wind_speed_10m": null
              },
              "daily": {
                "temperature_2m_min": [null],
                "temperature_2m_max": [null]
              }
            }
        """.trimIndent()

        val info = WeatherRepository.parseOpenMeteoJson(jsonWithNulls, updatedAtMs = 1_700_000_000_000L)
        assertNotNull("Null secondary fields must fall back cleanly instead of throwing", info)
        info!!
        assertEquals(5, info.tempC)
        assertEquals(5, info.feelsLikeC)
        assertEquals(3, info.minC)
        assertEquals(7, info.maxC)
        assertEquals(0, info.windKmh)
        assertEquals(0, info.wmoCode)
        assertFalse(info.isOfflineCache)
        assertNull(info.humidityPercent)
        assertNull(info.pressureMmHg)

        // Marking cached state preserves all fields and sets isOfflineCache=true
        val cached: WeatherInfo = info.copy(isOfflineCache = true)
        assertTrue(cached.isOfflineCache)
        assertEquals(5, cached.tempC)
    }

    @Test
    fun returnsNullWhenPrimaryTemperatureIsNullMissingOrMalformed() {
        val nullTemp = """{"current":{"temperature_2m":null,"weather_code":0}}"""
        assertNull(WeatherRepository.parseOpenMeteoJson(nullTemp, 1_000L))

        val missingCurrent = """{"daily":{"temperature_2m_min":[1]}}"""
        assertNull(WeatherRepository.parseOpenMeteoJson(missingCurrent, 1_000L))

        assertNull(WeatherRepository.parseOpenMeteoJson("not valid json {{{", 1_000L))
    }

    @Test
    fun buildForecastUrlRoundsToTwoDecimalsAndValidatesLatLonBounds() {
        val url = WeatherRepository.buildForecastUrl(55.354968, 86.087314)
        assertNotNull(url)
        assertTrue("Expected HTTPS Open-Meteo endpoint, got $url", url!!.startsWith("https://api.open-meteo.com/v1/forecast?"))
        assertTrue("Expected latitude rounded to %.2f (55.35), got $url", url.contains("latitude=55.35&"))
        assertTrue("Expected longitude rounded to %.2f (86.09), got $url", url.contains("longitude=86.09&"))
        assertTrue("Expected relative_humidity_2m in current=, got $url", url.contains("relative_humidity_2m"))
        assertTrue("Expected surface_pressure in current=, got $url", url.contains("surface_pressure"))

        // Valid boundary coordinates
        assertNotNull(WeatherRepository.buildForecastUrl(-85.05, -180.0))
        assertNotNull(WeatherRepository.buildForecastUrl(85.05, 180.0))

        // Out-of-bounds and non-finite coordinates must be rejected
        assertNull(WeatherRepository.buildForecastUrl(-85.06, 86.0))
        assertNull(WeatherRepository.buildForecastUrl(85.06, 86.0))
        assertNull(WeatherRepository.buildForecastUrl(55.35, -180.01))
        assertNull(WeatherRepository.buildForecastUrl(55.35, 180.01))
        assertNull(WeatherRepository.buildForecastUrl(Double.NaN, 86.0))
        assertNull(WeatherRepository.buildForecastUrl(55.35, Double.POSITIVE_INFINITY))
    }

    @Test
    fun displacementTriggerFiresOnlyAtOrBeyond5Km() {
        val baseLat = 55.354968
        val baseLon = 86.087314
        // 0 m -> false
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, baseLat, baseLon))
        // ~4.45 km north (+0.04 deg lat) -> false
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, baseLat + 0.04, baseLon))
        // ~5.56 km north (+0.05 deg lat) -> true
        assertTrue(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, baseLat + 0.05, baseLon))
        // Uninitialized NaN last coords or invalid new coords -> false
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(Double.NaN, baseLon, baseLat + 0.1, baseLon))
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(baseLat, baseLon, 95.0, baseLon))
    }
}
