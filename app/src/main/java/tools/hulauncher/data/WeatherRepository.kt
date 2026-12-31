package tools.hulauncher.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import tools.hulauncher.automotive.DailyWeatherForecast
import tools.hulauncher.automotive.WeatherForecastModel
import tools.hulauncher.domain.TileCoordMath
import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import kotlin.math.roundToInt

/**
 * Lightweight Open-Meteo weather fetcher over the head unit's 4G SIM connection, with
 * ConnectivityManager pre-check, RFC 9110 `Retry-After` compliance on HTTP 429/503, exponential
 * backoff (`1m -> 2m -> 5m -> 15m`), coarse `%.2f` coordinate rounding, and persistent offline cache.
 *
 * Data attribution & license notice: Weather data by Open-Meteo.com (CC BY 4.0,
 * https://creativecommons.org/licenses/by/4.0/). Open-Meteo's free API is non-commercial only;
 * commercial downstream MIT forks must obtain a paid Open-Meteo plan or switch weather providers.
 */
class WeatherRepository private constructor(
    context: Context?,
    private val prefsStore: PrefsStore,
    private val scope: CoroutineScope,
    private val nowWallMs: () -> Long,
    private val nowMonoMs: () -> Long,
    private val isOnlineOverride: (() -> Boolean)?,
    private val bodyFetcher: ((String) -> String?)?,
    private val connectionOpener: ((String) -> HttpsURLConnection)?,
    private val asyncInitialLoad: Boolean
) : Closeable {
    internal constructor(
        context: Context?,
        prefsStore: PrefsStore,
        scope: CoroutineScope,
        nowWallMs: () -> Long,
        nowMonoMs: () -> Long,
        isOnlineOverride: (() -> Boolean)?,
        bodyFetcher: ((String) -> String?)?,
        connectionOpener: ((String) -> HttpsURLConnection)? = null
    ) : this(
        context = context,
        prefsStore = prefsStore,
        scope = scope,
        nowWallMs = nowWallMs,
        nowMonoMs = nowMonoMs,
        isOnlineOverride = isOnlineOverride,
        bodyFetcher = bodyFetcher,
        connectionOpener = connectionOpener,
        asyncInitialLoad = false
    )

    constructor(
        context: Context? = null,
        prefsStore: PrefsStore
    ) : this(
        context = context,
        prefsStore = prefsStore,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        nowWallMs = { System.currentTimeMillis() },
        nowMonoMs = { SystemClock.elapsedRealtime() },
        isOnlineOverride = null,
        bodyFetcher = null,
        connectionOpener = null,
        asyncInitialLoad = true
    )

    private val appContext: Context? = context?.applicationContext
    private val connectivityManager: ConnectivityManager? by lazy {
        appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }
    private val lifecycleLock = Any()
    private val inFlight = AtomicBoolean(false)
    private val consecutiveFailures = AtomicInteger(0)
    private var initialLoadJob: Job? = null
    private var activeJob: Job? = null
    private var activeConn: HttpsURLConnection? = null
    private var weatherUpdateGeneration = 0L
    @Volatile
    private var closed = false

    private class LatLon(val lat: Double, val lon: Double)
    private class CachedDailyForecastResult(
        val days: List<DailyWeatherForecast>,
        val coords: LatLon?
    )

    private val initialBg = prefsStore.background
    private val forecastCacheFile: File? = appContext?.filesDir?.let { File(it, FORECAST_CACHE_FILENAME) }
    @Volatile
    private var nextAllowedAttemptMonoMs = 0L
    @Volatile
    private var rateLimitBackoffUntilMonoMs = 0L
    @Volatile
    private var lastFetchedCoords: LatLon? =
        if (initialBg.cachedWeather != null &&
            initialBg.weatherLat != null && initialBg.weatherLon != null &&
            isValidCoordinate(initialBg.weatherLat, initialBg.weatherLon)
        ) {
            LatLon(initialBg.weatherLat, initialBg.weatherLon)
        } else {
            null
        }

    private val initialDailyForecast: CachedDailyForecastResult =
        if (asyncInitialLoad) CachedDailyForecastResult(emptyList(), null) else loadCachedDailyForecast()
    @Volatile
    private var cachedForecastCoords: LatLon? = initialDailyForecast.coords

    private val _weather = MutableStateFlow(initialBg.cachedWeather)
    val weather: StateFlow<WeatherInfo?> = _weather.asStateFlow()
    private val _dailyForecast = MutableStateFlow(initialDailyForecast.days)
    val dailyForecast: StateFlow<List<DailyWeatherForecast>> = _dailyForecast.asStateFlow()
    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    init {
        if (asyncInitialLoad && forecastCacheFile != null) {
            initialLoadJob = scope.launch(Dispatchers.IO) {
                val loaded = loadCachedDailyForecast()
                if (loaded.days.isEmpty()) return@launch
                synchronized(lifecycleLock) {
                    if (!closed && weatherUpdateGeneration == 0L && _dailyForecast.value.isEmpty()) {
                        _dailyForecast.value = loaded.days
                        cachedForecastCoords = loaded.coords
                    }
                }
            }
        }
    }

    internal suspend fun awaitInitialCacheLoadForTest() {
        initialLoadJob?.join()
    }

    fun refreshIfStale(lat: Double, lon: Double, force: Boolean = false) {
        if (closed || !isValidCoordinate(lat, lon)) return
        val jobToStart: Job = synchronized(lifecycleLock) {
            if (closed) return
            val nowWall = nowWallMs()
            val nowMono = nowMonoMs()
            relabelDailyForecastLocked(nowWall)
            // Preserve active server HTTP 429/503 Retry-After window even when force=true
            if (rateLimitBackoffUntilMonoMs > 0L && nowMono < rateLimitBackoffUntilMonoMs) {
                return
            }
            val forecastCoords = cachedForecastCoords
            val forecastDrifted = forecastCoords != null &&
                hasMovedBeyondThreshold(forecastCoords.lat, forecastCoords.lon, lat, lon, FORECAST_LOCATION_MAX_DRIFT_M)
            val existing = _weather.value
            val ageMs = if (existing != null) computeAgeMs(nowWall, existing.updatedAtMs) else Long.MAX_VALUE
            val prevCoords = lastFetchedCoords
            val movedFar = prevCoords == null || hasMovedBeyondThreshold(prevCoords.lat, prevCoords.lon, lat, lon)
            val stale = existing == null || ageMs >= REFRESH_INTERVAL_MS || movedFar || forecastDrifted
            val retryBlocked = nextAllowedAttemptMonoMs > 0L &&
                nowMono < nextAllowedAttemptMonoMs &&
                !(forecastDrifted && consecutiveFailures.get() == 0)
            if (!force && (!stale || retryBlocked)) {
                return
            }
            if (!inFlight.compareAndSet(false, true)) return
            if (forecastDrifted) {
                _dailyForecast.value = emptyList()
                cachedForecastCoords = null
            }
            _isRefreshing.value = true
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val myJob = coroutineContext[Job]
                try {
                    if (closed) return@launch
                    if (!isNetworkConnected()) {
                        synchronized(lifecycleLock) {
                            if (closed) return@synchronized
                            if (!force) {
                                nextAllowedAttemptMonoMs = saturatingAddMono(nowMonoMs(), OFFLINE_CHECK_COOLDOWN_MS)
                            }
                            markExistingAsOfflineCacheLocked()
                        }
                        return@launch
                    }
                    fetchNow(lat, lon)
                } finally {
                    synchronized(lifecycleLock) {
                        if (activeJob === myJob) {
                            activeJob = null
                        }
                        inFlight.set(false)
                        _isRefreshing.value = false
                    }
                }
            }
            activeJob = job
            job.invokeOnCompletion {
                synchronized(lifecycleLock) {
                    if (activeJob === job) {
                        activeJob = null
                        inFlight.set(false)
                        _isRefreshing.value = false
                    }
                }
            }
            job
        }
        jobToStart.start()
    }

    private fun fetchNow(lat: Double, lon: Double) {
        val urlStr = buildForecastUrl(lat, lon) ?: return
        var conn: HttpsURLConnection? = null
        var keepAliveReusable = false
        var rateLimited = false
        var retryAfterHeader: String? = null
        var persistInfo: WeatherInfo? = null
        var persistDaily: List<DailyWeatherForecast> = emptyList()
        var persistGen = 0L
        var persistWallMs = 0L
        try {
            val body: String? = if (bodyFetcher != null) {
                bodyFetcher.invoke(urlStr)
            } else {
                val opened = connectionOpener?.invoke(urlStr) ?: DataNetSecurity.openVerifiedHttpsConnection(
                    urlStr = urlStr,
                    connectTimeoutMs = 4_000,
                    readTimeoutMs = 5_000,
                    userAgent = APP_USER_AGENT,
                    accept = "application/json",
                    acceptEncoding = "identity"
                )
                val aborted = synchronized(lifecycleLock) {
                    if (closed) true else { activeConn = opened; false }
                }
                if (aborted) {
                    runCatching { opened.disconnect() }
                    return
                }
                conn = opened
                val statusCode = conn.responseCode
                if (statusCode != HttpURLConnection.HTTP_OK) {
                    Log.w(TAG, "Weather HTTP error status=$statusCode")
                    if (statusCode == 429 || statusCode == HttpURLConnection.HTTP_UNAVAILABLE) {
                        rateLimited = true
                        retryAfterHeader = conn.getHeaderField("Retry-After")
                    }
                    DataNetSecurity.drainQuietly(conn.errorStream)
                    null
                } else {
                    val contentLength = conn.contentLengthLong
                    if (contentLength > MAX_WEATHER_BODY_BYTES) {
                        Log.w(TAG, "Weather HTTP body too large ($contentLength B)")
                        DataNetSecurity.drainQuietly(conn.inputStream)
                        null
                    } else {
                        val bodyBytes = DataNetSecurity.readBounded(
                            input = conn.inputStream,
                            maxBytes = MAX_WEATHER_BODY_BYTES,
                            maxDurationMs = WEATHER_READ_DEADLINE_MS,
                            initialBufferSize = 2_048,
                            expectedContentLength = contentLength
                        )
                        if (bodyBytes == null) {
                            Log.w(TAG, "Weather HTTP stream exceeded cap or deadline")
                            null
                        } else {
                            keepAliveReusable = !closed
                            String(bodyBytes, StandardCharsets.UTF_8)
                        }
                    }
                }
            }
            if (closed) return
            val nowWall = nowWallMs()
            val info = if (body != null) parseOpenMeteoJson(body, nowWall) else null
            val parsedDaily = if (body != null && info != null) {
                runCatching {
                    WeatherForecastModel.parseOpenMeteoDaily(JSONObject(body), localDateForWallMs(nowWall))
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            synchronized(lifecycleLock) {
                if (closed) return@synchronized
                if (info != null) {
                    val nowMono = nowMonoMs()
                    consecutiveFailures.set(0)
                    if (nowMono >= rateLimitBackoffUntilMonoMs) rateLimitBackoffUntilMonoMs = 0L
                    nextAllowedAttemptMonoMs = saturatingAddMono(nowMono, BACKOFF_STEPS_MS[0])
                    lastFetchedCoords = LatLon(lat, lon)
                    _weather.value = info
                    if (parsedDaily.isNotEmpty()) {
                        _dailyForecast.value = parsedDaily
                        cachedForecastCoords = LatLon(lat, lon)
                    }
                    weatherUpdateGeneration++
                    persistInfo = info
                    persistDaily = parsedDaily
                    persistGen = weatherUpdateGeneration
                    persistWallMs = nowWall
                } else {
                    if (body != null) Log.w(TAG, "Weather JSON parse failed")
                    if (rateLimited) recordRateLimitBackoffLocked(retryAfterHeader)
                    else recordFailureBackoffLocked()
                    markExistingAsOfflineCacheLocked()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Weather fetch failed: ${e.javaClass.simpleName}")
            synchronized(lifecycleLock) {
                if (!closed) {
                    recordFailureBackoffLocked()
                    markExistingAsOfflineCacheLocked()
                }
            }
        } finally {
            synchronized(lifecycleLock) {
                if (activeConn === conn) activeConn = null
            }
            if (!keepAliveReusable || closed) runCatching { conn?.disconnect() }
        }
        // Isolate local cache persistence errors from network/offline failure state (BUG-114).
        val toPersist = persistInfo
        if (toPersist != null) {
            val stillLatest = synchronized(lifecycleLock) {
                !closed && weatherUpdateGeneration == persistGen
            }
            if (stillLatest) {
                runCatching {
                    prefsStore.saveWeather(toPersist, fetchedLat = lat, fetchedLon = lon)
                    if (persistDaily.isNotEmpty()) {
                        persistCachedDailyForecast(persistDaily, fetchedAtEpochMs = persistWallMs, lat = lat, lon = lon)
                    }
                }.onFailure { e ->
                    Log.w(TAG, "Weather persistence failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun recordFailureBackoffLocked() {
        val failIdx = consecutiveFailures.getAndIncrement().coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
        nextAllowedAttemptMonoMs = saturatingAddMono(nowMonoMs(), BACKOFF_STEPS_MS[failIdx])
    }

    private fun recordRateLimitBackoffLocked(retryAfterHeader: String?) {
        val failIdx = consecutiveFailures.getAndIncrement().coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
        val delayMs = DataNetSecurity.parseRetryAfterMs(
            header = retryAfterHeader,
            nowWallMs = nowWallMs(),
            minMs = BACKOFF_STEPS_MS[0],
            maxMs = BACKOFF_STEPS_MS.last()
        ) ?: BACKOFF_STEPS_MS[failIdx]
        val until = saturatingAddMono(nowMonoMs(), delayMs)
        rateLimitBackoffUntilMonoMs = maxOf(rateLimitBackoffUntilMonoMs, until)
        nextAllowedAttemptMonoMs = maxOf(nextAllowedAttemptMonoMs, until)
    }

    private fun isNetworkConnected(): Boolean {
        isOnlineOverride?.let { return it.invoke() }
        val cm = connectivityManager ?: return appContext == null
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun markExistingAsOfflineCacheLocked() {
        _weather.update { existing ->
            if (existing != null && !existing.isOfflineCache) existing.copy(isOfflineCache = true) else existing
        }
    }

    private fun localDateForWallMs(epochMs: Long): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDate()

    private fun relabelDailyForecastLocked(nowWall: Long) {
        val current = _dailyForecast.value
        if (current.isEmpty()) return
        val relabeled = WeatherForecastModel.relabelForDate(current, localDateForWallMs(nowWall))
        if (relabeled != current) _dailyForecast.value = relabeled
    }

    private fun loadCachedDailyForecast(): CachedDailyForecastResult {
        val empty = CachedDailyForecastResult(emptyList(), null)
        val file = forecastCacheFile ?: return empty
        val bytes = AtomicJsonFileStore.readAtomicBytes(file, MAX_FORECAST_CACHE_BYTES) ?: return empty
        val raw = String(bytes, StandardCharsets.UTF_8)
        if (!DataJsonSecurity.isSafeJsonPayload(raw, maxUtf8Bytes = MAX_FORECAST_CACHE_BYTES)) return empty
        val nowWall = nowWallMs()
        val today = localDateForWallMs(nowWall)
        return try {
            val env = JSONObject(raw)
            if (DataJsonSecurity.optExactInt(env, "schemaVersion", -1) != FORECAST_CACHE_SCHEMA_VERSION) return empty
            val fetchedAt = DataJsonSecurity.optSaturatedLong(env, "fetchedAtEpochMs", -1L)
            if (fetchedAt <= 0L || computeAgeMs(nowWall, fetchedAt) > FORECAST_CACHE_TTL_MS) return empty
            val envLat = env.optDouble("lat", Double.NaN)
            val envLon = env.optDouble("lon", Double.NaN)
            if (!isValidCoordinate(envLat, envLon)) return empty
            val refCoords = lastFetchedCoords
            if (refCoords != null &&
                hasMovedBeyondThreshold(envLat, envLon, refCoords.lat, refCoords.lon, FORECAST_LOCATION_MAX_DRIFT_M)
            ) return empty
            val bg = prefsStore.background
            if (isValidCoordinate(bg.lastLat, bg.lastLon) &&
                hasMovedBeyondThreshold(envLat, envLon, bg.lastLat, bg.lastLon, FORECAST_LOCATION_MAX_DRIFT_M)
            ) return empty
            val decoded = WeatherForecastModel.decodeForecastJson(raw, today)
            if (decoded.isEmpty()) return empty
            val hasCurrentOrFutureDay = decoded.any { d ->
                runCatching { !LocalDate.parse(d.isoDate).isBefore(today) }.getOrDefault(false)
            }
            if (!hasCurrentOrFutureDay) return empty
            CachedDailyForecastResult(WeatherForecastModel.relabelForDate(decoded, today), LatLon(envLat, envLon))
        } catch (_: Exception) {
            empty
        }
    }

    internal fun persistCachedDailyForecast(
        days: List<DailyWeatherForecast>,
        fetchedAtEpochMs: Long,
        lat: Double,
        lon: Double
    ): Boolean {
        val file = forecastCacheFile ?: return false
        if (!isValidCoordinate(lat, lon) || fetchedAtEpochMs <= 0L) return false
        val boundedDays = days.take(MAX_FORECAST_DAYS)
        if (boundedDays.isEmpty()) return false
        val payload = runCatching {
            val envelope = JSONObject(WeatherForecastModel.encodeForecastJson(boundedDays))
                .put("schemaVersion", FORECAST_CACHE_SCHEMA_VERSION)
                .put("fetchedAtEpochMs", fetchedAtEpochMs)
                .put("lat", DataJsonSecurity.canonicalizeZero((lat * 100.0).roundToInt() / 100.0))
                .put("lon", DataJsonSecurity.canonicalizeZero((lon * 100.0).roundToInt() / 100.0))
            envelope.toString().toByteArray(StandardCharsets.UTF_8)
        }.getOrNull() ?: return false
        if (payload.size > MAX_FORECAST_CACHE_BYTES) {
            Log.w(TAG, "Weather forecast cache payload exceeds cap (${payload.size} B)")
            return false
        }
        return AtomicJsonFileStore.writeAtomicBytes(file, payload)
    }

    override fun close() {
        val connToDisconnect: HttpsURLConnection? = synchronized(lifecycleLock) {
            closed = true
            weatherUpdateGeneration++
            initialLoadJob?.cancel()
            initialLoadJob = null
            activeJob?.cancel()
            activeJob = null
            inFlight.set(false)
            _isRefreshing.value = false
            val c = activeConn
            activeConn = null
            c
        }
        // Disconnect active connection strictly outside lifecycleLock to avoid deadlock
        runCatching { connToDisconnect?.disconnect() }
        scope.cancel()
    }

    companion object {
        private const val TAG = "WeatherRepository"
        private const val FORECAST_CACHE_FILENAME = "weather_forecast_5d.json"
        private const val FORECAST_CACHE_SCHEMA_VERSION = 1
        private const val MAX_FORECAST_DAYS = 5
        private const val FORECAST_CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        private const val FORECAST_LOCATION_MAX_DRIFT_M = 25_000.0
        private const val MAX_FORECAST_CACHE_BYTES = 16 * 1024
        const val APP_USER_AGENT = DataNetSecurity.DEFAULT_USER_AGENT
        const val ATTRIBUTION_TEXT = WeatherInfo.ATTRIBUTION_TEXT
        const val ATTRIBUTION_LICENSE_URL = WeatherInfo.ATTRIBUTION_LICENSE_URL
        const val ATTRIBUTION_FULL = WeatherInfo.ATTRIBUTION_FULL
        const val COMMERCIAL_USE_NOTICE = WeatherInfo.COMMERCIAL_USE_NOTICE
        private const val MAX_WEATHER_BODY_BYTES = 128 * 1024
        private const val WEATHER_READ_DEADLINE_MS = 15_000L
        private const val REFRESH_INTERVAL_MS = 30 * 60 * 1000L
        private const val OFFLINE_CHECK_COOLDOWN_MS = 15_000L
        private const val HPA_TO_MMHG = 0.750062
        internal const val MIN_TEMP_C = WeatherInfo.MIN_TEMP_C
        internal const val MAX_TEMP_C = WeatherInfo.MAX_TEMP_C
        internal const val MAX_WIND_KMH = WeatherInfo.MAX_WIND_KMH
        internal const val MIN_HUMIDITY_PCT = WeatherInfo.MIN_HUMIDITY_PCT
        internal const val MAX_HUMIDITY_PCT = WeatherInfo.MAX_HUMIDITY_PCT
        private const val MIN_VALID_PRESSURE_HPA = 500.0
        private const val MAX_VALID_PRESSURE_HPA = 1_300.0
        internal const val MIN_PRESSURE_MMHG = WeatherInfo.MIN_PRESSURE_MMHG
        internal const val MAX_PRESSURE_MMHG = WeatherInfo.MAX_PRESSURE_MMHG
        internal const val MAX_CONDITION_LEN = WeatherInfo.MAX_CONDITION_LEN
        internal const val MAX_ICON_SYMBOL_LEN = WeatherInfo.MAX_ICON_SYMBOL_LEN
        internal const val DEFAULT_CONDITION_RU = WeatherInfo.DEFAULT_CONDITION_RU
        internal const val DEFAULT_ICON_SYMBOL = WeatherInfo.DEFAULT_ICON_SYMBOL
        internal const val DISPLACEMENT_TRIGGER_M = 5_000.0
        private val BACKOFF_STEPS_MS = longArrayOf(
            60_000L,      // 1 min
            120_000L,     // 2 min
            300_000L,     // 5 min
            900_000L      // 15 min
        )

        internal fun computeAgeMs(nowWall: Long, updatedAtMs: Long): Long {
            if (nowWall < updatedAtMs) return Long.MAX_VALUE
            val diff = nowWall - updatedAtMs
            return if (diff < 0L) Long.MAX_VALUE else diff
        }

        internal fun saturatingAddMono(base: Long, delta: Long): Long {
            if (delta > 0L && base > Long.MAX_VALUE - delta) return Long.MAX_VALUE
            if (delta < 0L && base < Long.MIN_VALUE - delta) return Long.MIN_VALUE
            return base + delta
        }

        internal fun sanitizeWeatherInfo(info: WeatherInfo): WeatherInfo =
            WeatherInfo.sanitizeWeatherInfo(info)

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
                    "&daily=temperature_2m_max,temperature_2m_min,weather_code,precipitation_probability_max,wind_speed_10m_max&timezone=auto&forecast_days=5",
                lat,
                lon
            )
        }

        /**
         * Null/NaN-safe parser for Open-Meteo current + daily forecast JSON responses.
         */
        fun parseOpenMeteoJson(body: String, updatedAtMs: Long): WeatherInfo? {
            if (body.isBlank() || body.length > MAX_WEATHER_BODY_BYTES) return null
            if (!DataJsonSecurity.isSafeJsonObject(body)) return null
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
                val wmo = DataJsonSecurity.optSaturatedInt(current, "weather_code", 0)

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
