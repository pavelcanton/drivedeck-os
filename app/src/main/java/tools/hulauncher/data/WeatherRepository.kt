package tools.hulauncher.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import tools.hulauncher.domain.TileCoordMath
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import kotlin.math.roundToInt

/**
 * Lightweight Open-Meteo weather fetcher (no API key required) over the head unit's
 * 4G SIM connection, with ConnectivityManager pre-check, exponential backoff (`1m -> 2m -> 5m -> 15m`),
 * coarse `%.2f` coordinate rounding, and persistent offline cache via [PrefsStore].
 */
class WeatherRepository(
    context: Context? = null,
    private val prefsStore: PrefsStore
) : Closeable {
    private val appContext: Context? = context?.applicationContext
    private val connectivityManager: ConnectivityManager? =
        appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = AtomicBoolean(false)
    private val consecutiveFailures = AtomicInteger(0)

    private val initialBg = prefsStore.background
    private val _weather = MutableStateFlow(initialBg.cachedWeather)
    val weather: StateFlow<WeatherInfo?> = _weather.asStateFlow()

    private class LatLon(val lat: Double, val lon: Double)

    @Volatile
    private var nextAllowedAttemptMonoMs = 0L
    @Volatile
    private var lastFetchedCoords: LatLon? =
        if (initialBg.cachedWeather != null && isValidCoordinate(initialBg.lastLat, initialBg.lastLon)) {
            LatLon(initialBg.lastLat, initialBg.lastLon)
        } else {
            null
        }

    fun refreshIfStale(lat: Double, lon: Double, force: Boolean = false) {
        if (!isValidCoordinate(lat, lon)) return
        val nowWall = System.currentTimeMillis()
        val nowMono = SystemClock.elapsedRealtime()
        val existing = _weather.value
        val ageMs = if (existing != null && nowWall >= existing.updatedAtMs) {
            nowWall - existing.updatedAtMs
        } else {
            Long.MAX_VALUE
        }
        val prevCoords = lastFetchedCoords
        val movedFar = prevCoords != null && hasMovedBeyondThreshold(prevCoords.lat, prevCoords.lon, lat, lon)
        val stale = existing == null || ageMs >= REFRESH_INTERVAL_MS || movedFar
        val retryBlocked = nextAllowedAttemptMonoMs > 0L && nowMono < nextAllowedAttemptMonoMs
        if (!force && (!stale || retryBlocked)) {
            return
        }
        if (!inFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                if (!isNetworkConnected()) {
                    if (!force) {
                        nextAllowedAttemptMonoMs = SystemClock.elapsedRealtime() + OFFLINE_CHECK_COOLDOWN_MS
                    }
                    markExistingAsOfflineCache()
                    return@launch
                }
                fetchNow(lat, lon)
            } finally {
                inFlight.set(false)
            }
        }
    }

    private fun fetchNow(lat: Double, lon: Double) {
        val urlStr = buildForecastUrl(lat, lon) ?: return
        var conn: HttpsURLConnection? = null
        try {
            conn = DataNetSecurity.openVerifiedHttpsConnection(
                urlStr = urlStr,
                connectTimeoutMs = 4_000,
                readTimeoutMs = 5_000,
                userAgent = APP_USER_AGENT,
                accept = "application/json"
            )
            val statusCode = conn.responseCode
            if (statusCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "Weather HTTP error status=$statusCode")
                drainQuietly(conn.errorStream)
                recordFailureBackoff()
                markExistingAsOfflineCache()
                return
            }
            val contentLength = conn.contentLengthLong
            if (contentLength > MAX_WEATHER_BODY_BYTES) {
                Log.w(TAG, "Weather HTTP body too large ($contentLength B)")
                drainQuietly(conn.inputStream)
                recordFailureBackoff()
                markExistingAsOfflineCache()
                return
            }
            val bodyBytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream(2_048)
                val buf = ByteArray(4_096)
                var total = 0
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    total += r
                    if (total > MAX_WEATHER_BODY_BYTES) {
                        Log.w(TAG, "Weather HTTP stream exceeded $MAX_WEATHER_BODY_BYTES B")
                        recordFailureBackoff()
                        markExistingAsOfflineCache()
                        return
                    }
                    out.write(buf, 0, r)
                }
                out.toByteArray()
            }
            val body = String(bodyBytes, StandardCharsets.UTF_8)
            val info = parseOpenMeteoJson(body, System.currentTimeMillis())
            if (info != null) {
                consecutiveFailures.set(0)
                nextAllowedAttemptMonoMs = SystemClock.elapsedRealtime() + BACKOFF_STEPS_MS[0]
                lastFetchedCoords = LatLon(lat, lon)
                prefsStore.saveWeather(info)
                _weather.value = info
            } else {
                Log.w(TAG, "Weather JSON parse failed")
                recordFailureBackoff()
                markExistingAsOfflineCache()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Weather fetch failed: ${e.javaClass.simpleName}")
            recordFailureBackoff()
            markExistingAsOfflineCache()
        } finally {
            conn?.disconnect()
        }
    }

    private fun recordFailureBackoff() {
        val failIdx = consecutiveFailures.getAndIncrement().coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
        nextAllowedAttemptMonoMs = SystemClock.elapsedRealtime() + BACKOFF_STEPS_MS[failIdx]
    }

    private fun drainQuietly(stream: InputStream?) {
        if (stream == null) return
        runCatching {
            stream.use { s ->
                val buf = ByteArray(1_024)
                var drained = 0
                while (drained < 4_096) {
                    val r = s.read(buf)
                    if (r <= 0) break
                    drained += r
                }
            }
        }
    }

    private fun isNetworkConnected(): Boolean {
        val cm = connectivityManager ?: return appContext == null
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun markExistingAsOfflineCache() {
        _weather.update { existing ->
            if (existing != null && !existing.isOfflineCache) existing.copy(isOfflineCache = true) else existing
        }
    }

    override fun close() {
        scope.cancel()
    }

    companion object {
        private const val TAG = "WeatherRepository"
        const val APP_USER_AGENT = "DriveDeckOS/3.0"
        private const val MAX_WEATHER_BODY_BYTES = 128 * 1024
        private const val REFRESH_INTERVAL_MS = 30 * 60 * 1000L
        private const val OFFLINE_CHECK_COOLDOWN_MS = 15_000L
        private const val HPA_TO_MMHG = 0.750062
        private const val MIN_TEMP_C = -90
        private const val MAX_TEMP_C = 70
        private const val MAX_WIND_KMH = 300
        private const val MIN_HUMIDITY_PCT = 0
        private const val MAX_HUMIDITY_PCT = 100
        private const val MIN_VALID_PRESSURE_HPA = 500.0
        private const val MAX_VALID_PRESSURE_HPA = 1_300.0
        private const val MIN_PRESSURE_MMHG = 650
        private const val MAX_PRESSURE_MMHG = 850
        internal const val DISPLACEMENT_TRIGGER_M = 5_000.0
        private val BACKOFF_STEPS_MS = longArrayOf(
            60_000L,      // 1 min
            120_000L,     // 2 min
            300_000L,     // 5 min
            900_000L      // 15 min
        )

        internal fun hasMovedBeyondThreshold(
            lastLat: Double,
            lastLon: Double,
            newLat: Double,
            newLon: Double,
            thresholdMeters: Double = DISPLACEMENT_TRIGGER_M
        ): Boolean =
            lastLat.isFinite() && lastLon.isFinite() &&
                isValidCoordinate(newLat, newLon) &&
                TileCoordMath.haversineMeters(lastLat, lastLon, newLat, newLon) >= thresholdMeters

        fun isValidCoordinate(lat: Double, lon: Double): Boolean =
            lat.isFinite() && lon.isFinite() && lat in -85.05..85.05 && lon in -180.0..180.0

        /**
         * Builds the Open-Meteo HTTPS URL with coordinates rounded to `%.2f` (~1.1 km precision)
         * after validating Mercator/WGS84 bounds. Returns `null` for out-of-range or non-finite inputs.
         */
        fun buildForecastUrl(lat: Double, lon: Double): String? {
            if (!isValidCoordinate(lat, lon)) return null
            return String.format(
                Locale.ROOT,
                "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f" +
                    "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m,relative_humidity_2m,surface_pressure" +
                    "&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1",
                lat,
                lon
            )
        }

        /**
         * Null/NaN-safe parser for Open-Meteo current + daily forecast JSON responses.
         */
        fun parseOpenMeteoJson(body: String, updatedAtMs: Long): WeatherInfo? {
            if (body.isBlank() || body.length > MAX_WEATHER_BODY_BYTES) return null
            return try {
                val json = JSONObject(body)
                val current = json.optJSONObject("current") ?: return null
                val daily = json.optJSONObject("daily")

                val tempDouble = current.optDouble("temperature_2m", Double.NaN).takeIf { it.isFinite() }
                    ?: return null
                val temp = tempDouble.roundToInt().coerceIn(MIN_TEMP_C, MAX_TEMP_C)
                val feelsDouble = current.optDouble("apparent_temperature", tempDouble).takeIf { it.isFinite() }
                    ?: tempDouble
                val feels = feelsDouble.roundToInt().coerceIn(MIN_TEMP_C, MAX_TEMP_C)
                val windDouble = current.optDouble("wind_speed_10m", 0.0).takeIf { it.isFinite() } ?: 0.0
                val wind = windDouble.roundToInt().coerceIn(0, MAX_WIND_KMH)
                val wmo = if (!current.isNull("weather_code")) current.optInt("weather_code", 0) else 0

                val minArr = daily?.optJSONArray("temperature_2m_min")
                val maxArr = daily?.optJSONArray("temperature_2m_max")
                val minDouble = if (minArr != null && minArr.length() > 0 && !minArr.isNull(0)) {
                    minArr.optDouble(0, Double.NaN).takeIf { it.isFinite() }
                } else {
                    null
                }
                val maxDouble = if (maxArr != null && maxArr.length() > 0 && !maxArr.isNull(0)) {
                    maxArr.optDouble(0, Double.NaN).takeIf { it.isFinite() }
                } else {
                    null
                }
                val rawMinC = (minDouble?.roundToInt() ?: (temp - 2)).coerceIn(MIN_TEMP_C, MAX_TEMP_C)
                val rawMaxC = (maxDouble?.roundToInt() ?: (temp + 2)).coerceIn(MIN_TEMP_C, MAX_TEMP_C)
                val minC = minOf(rawMinC, rawMaxC)
                val maxC = maxOf(rawMinC, rawMaxC)

                val (condRu, symbol) = mapWmoCode(wmo)
                WeatherInfo(
                    tempC = temp,
                    feelsLikeC = feels,
                    minC = minC,
                    maxC = maxC,
                    windKmh = wind,
                    wmoCode = wmo,
                    conditionRu = condRu,
                    iconSymbol = symbol,
                    updatedAtMs = updatedAtMs,
                    isOfflineCache = false,
                    humidityPercent = parseHumidityPercent(current),
                    pressureMmHg = parsePressureMmHg(current)
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun parseHumidityPercent(current: JSONObject): Int? {
            if (current.isNull("relative_humidity_2m")) return null
            val raw = current.optDouble("relative_humidity_2m", Double.NaN)
            if (!raw.isFinite()) return null
            return raw.roundToInt().coerceIn(MIN_HUMIDITY_PCT, MAX_HUMIDITY_PCT)
        }

        private fun parsePressureMmHg(current: JSONObject): Int? {
            if (current.isNull("surface_pressure")) return null
            val hpa = current.optDouble("surface_pressure", Double.NaN)
            if (!hpa.isFinite() || hpa !in MIN_VALID_PRESSURE_HPA..MAX_VALID_PRESSURE_HPA) return null
            return (hpa * HPA_TO_MMHG).roundToInt().coerceIn(MIN_PRESSURE_MMHG, MAX_PRESSURE_MMHG)
        }

        fun mapWmoCode(code: Int): Pair<String, String> = when (code) {
            0 -> "Ясно" to "☀"
            1 -> "Почти ясно" to "🌤"
            2 -> "Перем. облачно" to "⛅"
            3 -> "Пасмурно" to "☁"
            45, 48 -> "Туман" to "🌫"
            51, 53, 55 -> "Морось" to "🌦"
            56, 57 -> "Ледяная морось" to "🌨"
            61, 63, 65 -> "Дождь" to "🌧"
            66, 67 -> "Ледяной дождь" to "🌧"
            71, 73, 75 -> "Снег" to "❄"
            77 -> "Снежная крупа" to "❄"
            80, 81, 82 -> "Ливень" to "⛈"
            85, 86 -> "Снегопад" to "🌨"
            95, 96, 99 -> "Гроза" to "⚡"
            else -> "Облачно" to "⛅"
        }
    }
}
