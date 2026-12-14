package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import tools.hulauncher.domain.BlackIceRisk
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.roundToInt

@Immutable
data class DailyWeatherForecast(
    val isoDate: String,
    val dayLabelRu: String,
    val tempMinC: Int,
    val tempMaxC: Int,
    val wmoCode: Int,
    val precipProbPct: Int,
    val windMaxKmh: Int,
    val blackIceRisk: BlackIceRisk
)

enum class WeatherCacheAgeBucket(val labelRu: String) {
    FRESH("Только что"),
    RECENT("< 15 мин"),
    WARM("15–60 мин"),
    STALE("1–6 ч"),
    EXPIRED("> 6 ч"),
    OFFLINE("Оффлайн")
}

@Immutable
data class NextDayIceOutlook(
    val risk: BlackIceRisk,
    val summaryRu: String
)

/**
 * Pure-JVM 5-day Open-Meteo daily forecast parser, next-day Siberian black-ice outlook,
 * and truthful weather cache-age bucket formatter (replaces misleading '4G' empty label).
 */
object WeatherForecastModel {
    const val FORECAST_DAYS = 5
    const val SCHEMA_VERSION = 1
    const val MAX_JSON_BYTES = 16 * 1024

    fun resolveCacheAgeBucket(updatedAtEpochMs: Long, nowEpochMs: Long, isRefreshing: Boolean): WeatherCacheAgeBucket {
        if (updatedAtEpochMs <= 0L) return WeatherCacheAgeBucket.OFFLINE
        if (nowEpochMs < updatedAtEpochMs) return WeatherCacheAgeBucket.STALE
        val ageMin = (nowEpochMs - updatedAtEpochMs) / 60_000L
        if (isRefreshing && ageMin > 360L) return WeatherCacheAgeBucket.EXPIRED
        return when {
            ageMin < 2L -> WeatherCacheAgeBucket.FRESH
            ageMin < 15L -> WeatherCacheAgeBucket.RECENT
            ageMin < 60L -> WeatherCacheAgeBucket.WARM
            ageMin <= 360L -> WeatherCacheAgeBucket.STALE
            else -> WeatherCacheAgeBucket.EXPIRED
        }
    }

    fun formatWidgetStatusBadgeRu(updatedAtEpochMs: Long, nowEpochMs: Long, isRefreshing: Boolean): String {
        if (isRefreshing) return "Обновл…"
        return resolveCacheAgeBucket(updatedAtEpochMs, nowEpochMs, isRefreshing = false).labelRu
    }

    /**
     * Evaluates Siberian daily black-ice risk monotonically across the full continuous `[tMinC, tMaxC]`
     * interval:
     * - `[lo, hi]` intersecting `[-5, +3] °C` with wet/fog WMO code -> [BlackIceRisk.HIGH]
     * - Freezing rain/drizzle (`56, 57, 66, 67`) intersecting `[-12, +2] °C` -> [BlackIceRisk.HIGH]
     * - Dry freeze-thaw swing (`lo <= 0 && hi >= 1 && precipProbPct >= 35`) -> [BlackIceRisk.HIGH]
     * - Other wet/fog WMO intersecting `[-12, +2] °C`, or dry interval intersecting `[-4, +3] °C` -> [BlackIceRisk.CAUTION]
     * - Otherwise -> [BlackIceRisk.NONE]
     */
    fun evaluateDailyBlackIceRisk(tMinC: Int, tMaxC: Int, wmoCode: Int, precipProbPct: Int): BlackIceRisk {
        val lo = minOf(tMinC, tMaxC)
        val hi = maxOf(tMinC, tMaxC)
        val wetOrFog = wmoCode == 45 || wmoCode == 48 || wmoCode in 51..86 || wmoCode in 95..99
        val freezingPrecip = wmoCode == 56 || wmoCode == 57 || wmoCode == 66 || wmoCode == 67
        return when {
            wetOrFog && lo <= 3 && hi >= -5 -> BlackIceRisk.HIGH
            freezingPrecip && lo <= 2 && hi >= -12 -> BlackIceRisk.HIGH
            lo <= 0 && hi >= 1 && precipProbPct >= 35 -> BlackIceRisk.HIGH
            wetOrFog && lo <= 2 && hi >= -12 -> BlackIceRisk.CAUTION
            lo <= 3 && hi >= -4 -> BlackIceRisk.CAUTION
            else -> BlackIceRisk.NONE
        }
    }

    /** Parses Open-Meteo `daily` JSON block into up to 5 [DailyWeatherForecast] entries resolved by calendar date. */
    @JvmOverloads
    fun parseOpenMeteoDaily(root: JSONObject, today: LocalDate? = null): List<DailyWeatherForecast> {
        val daily = root.optJSONObject("daily") ?: return emptyList()
        val times = daily.optJSONArray("time") ?: return emptyList()
        val mins = daily.optJSONArray("temperature_2m_min") ?: return emptyList()
        val maxs = daily.optJSONArray("temperature_2m_max") ?: return emptyList()
        val codes = daily.optJSONArray("weather_code") ?: daily.optJSONArray("weathercode") ?: return emptyList()
        val probs = daily.optJSONArray("precipitation_probability_max")
        val winds = daily.optJSONArray("wind_speed_10m_max")

        val count = minOf(times.length(), mins.length(), maxs.length(), codes.length(), FORECAST_DAYS)
        val refToday = today ?: StrictJsonGuard.optArrayStringOrNull(times, 0)
            ?.let { parseIsoDateOrNull(StrictJsonGuard.sanitizeDisplayText(it, 16)) }
        val out = ArrayList<DailyWeatherForecast>(count)
        for (i in 0 until count) {
            val rawIso = StrictJsonGuard.optArrayStringOrNull(times, i) ?: continue
            val iso = StrictJsonGuard.sanitizeDisplayText(rawIso, 16)
            val tMinRaw = StrictJsonGuard.optFiniteDoubleAt(mins, i)
            val tMaxRaw = StrictJsonGuard.optFiniteDoubleAt(maxs, i)
            val code = StrictJsonGuard.optStrictIntAt(codes, i)
            if (iso.isEmpty() || tMinRaw == null || tMaxRaw == null || code == null || code !in 0..99) continue
            val tMin = tMinRaw.roundToInt().coerceIn(-70, 65)
            val tMax = tMaxRaw.roundToInt().coerceIn(tMin, 65)
            val prob = optClampedRoundedInt(probs, i, 0, 100)
            val wind = optClampedRoundedInt(winds, i, 0, 250)
            val worstIce = evaluateDailyBlackIceRisk(tMin, tMax, code, prob)
            out.add(
                DailyWeatherForecast(
                    isoDate = iso,
                    dayLabelRu = formatRussianDayLabel(iso, refToday),
                    tempMinC = tMin,
                    tempMaxC = tMax,
                    wmoCode = code,
                    precipProbPct = prob,
                    windMaxKmh = wind,
                    blackIceRisk = worstIce
                )
            )
        }
        return out
    }

    /** Re-computes calendar day labels (`Сегодня`/`Завтра`/weekday) after local midnight rollover. */
    fun relabelForDate(days: List<DailyWeatherForecast>, today: LocalDate): List<DailyWeatherForecast> =
        days.map { d -> d.copy(dayLabelRu = formatRussianDayLabel(d.isoDate, today)) }

    /** Evaluates tomorrow's black-ice outlook strictly by ISO calendar date (`today + 1 day`). */
    @JvmOverloads
    fun computeNextDayIceOutlook(days: List<DailyWeatherForecast>, today: LocalDate? = null): NextDayIceOutlook {
        if (days.isEmpty()) return NextDayIceOutlook(BlackIceRisk.NONE, "Прогноз на завтра недоступен")
        val target = if (today != null) {
            val tomorrow = today.plusDays(1)
            days.firstOrNull { parseIsoDateOrNull(it.isoDate) == tomorrow }
        } else {
            val firstDate = parseIsoDateOrNull(days[0].isoDate)
            when {
                days.size == 1 -> days[0]
                firstDate != null -> days.firstOrNull { parseIsoDateOrNull(it.isoDate) == firstDate.plusDays(1) }
                else -> days.getOrNull(1)
            }
        } ?: return NextDayIceOutlook(BlackIceRisk.NONE, "Прогноз на завтра недоступен")

        return when (target.blackIceRisk) {
            BlackIceRisk.HIGH -> NextDayIceOutlook(
                BlackIceRisk.HIGH,
                "Завтра гололёд (${target.tempMinC}…${target.tempMaxC}°, осадки ${target.precipProbPct}%)"
            )
            BlackIceRisk.CAUTION -> NextDayIceOutlook(
                BlackIceRisk.CAUTION,
                "Завтра скользко у 0° (${target.tempMinC}…${target.tempMaxC}°)"
            )
            BlackIceRisk.NONE -> NextDayIceOutlook(
                BlackIceRisk.NONE,
                "Завтра без риска гололёда (${target.tempMinC}…${target.tempMaxC}°)"
            )
        }
    }

    fun encodeForecastJson(days: List<DailyWeatherForecast>): String {
        val arr = JSONArray()
        for (d in days.take(FORECAST_DAYS)) {
            val safeDate = StrictJsonGuard.sanitizeDisplayText(d.isoDate, 16)
            val safeMin = d.tempMinC.coerceIn(-70, 65)
            val safeMax = d.tempMaxC.coerceIn(safeMin, 65)
            arr.put(
                JSONObject()
                    .put("date", safeDate)
                    .put("min", safeMin)
                    .put("max", safeMax)
                    .put("wmo", d.wmoCode.coerceIn(0, 99))
                    .put("prob", d.precipProbPct.coerceIn(0, 100))
                    .put("wind", d.windMaxKmh.coerceIn(0, 250))
                    .put("ice", encodeBlackIceWire(d.blackIceRisk))
            )
        }
        return JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("days", arr)
            .toString()
    }

    @JvmOverloads
    fun decodeForecastJson(raw: String?, today: LocalDate? = null): List<DailyWeatherForecast> {
        if (!StrictJsonGuard.hasSafeJsonStructure(
                raw = raw,
                maxDepth = StrictJsonGuard.DEFAULT_MAX_DEPTH,
                maxUtf8Bytes = MAX_JSON_BYTES,
                rootKind = JsonRootKind.OBJECT_OR_ARRAY
            )
        ) {
            return emptyList()
        }
        return try {
            val trimmed = raw!!.trimStart()
            val arr = if (trimmed.startsWith('{')) {
                val root = JSONObject(raw)
                val ver = StrictJsonGuard.optStrictInt(root, "schemaVersion")
                if (ver != SCHEMA_VERSION) return emptyList()
                root.optJSONArray("days") ?: return emptyList()
            } else {
                JSONArray(raw)
            }
            val refToday = today ?: arr.optJSONObject(0)
                ?.let { StrictJsonGuard.optStringOrNull(it, "date") }
                ?.let { parseIsoDateOrNull(StrictJsonGuard.sanitizeDisplayText(it, 16)) }
            val out = ArrayList<DailyWeatherForecast>(minOf(arr.length(), FORECAST_DAYS))
            for (i in 0 until minOf(arr.length(), FORECAST_DAYS)) {
                val o = arr.optJSONObject(i) ?: continue
                val date = StrictJsonGuard.sanitizeDisplayText(StrictJsonGuard.optStringSafe(o, "date", ""), 16)
                if (date.isEmpty()) continue
                val min = StrictJsonGuard.optStrictInt(o, "min") ?: continue
                val max = StrictJsonGuard.optStrictInt(o, "max") ?: continue
                val wmo = StrictJsonGuard.optStrictInt(o, "wmo") ?: continue
                if (min !in -70..65 || max !in -70..65 || min > max || wmo !in 0..99) continue
                val prob = (StrictJsonGuard.optStrictInt(o, "prob") ?: 0).coerceIn(0, 100)
                val wind = (StrictJsonGuard.optStrictInt(o, "wind") ?: 0).coerceIn(0, 250)
                val ice = decodeBlackIceWire(StrictJsonGuard.optStringSafe(o, "ice", "NONE"))
                out.add(DailyWeatherForecast(date, formatRussianDayLabel(date, refToday), min, max, wmo, prob, wind, ice))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun encodeBlackIceWire(risk: BlackIceRisk): String = when (risk) {
        BlackIceRisk.HIGH -> "HIGH"
        BlackIceRisk.CAUTION -> "CAUTION"
        BlackIceRisk.NONE -> "NONE"
    }

    private fun decodeBlackIceWire(raw: String): BlackIceRisk = when (raw) {
        "HIGH" -> BlackIceRisk.HIGH
        "CAUTION" -> BlackIceRisk.CAUTION
        else -> BlackIceRisk.NONE
    }

    private fun optClampedRoundedInt(arr: JSONArray?, index: Int, minVal: Int, maxVal: Int): Int {
        if (arr == null) return 0
        val v = StrictJsonGuard.optFiniteDoubleAt(arr, index) ?: return 0
        return v.roundToInt().coerceIn(minVal, maxVal)
    }

    private fun parseIsoDateOrNull(isoDate: String): LocalDate? =
        if (isoDate.length != 10) null else try { LocalDate.parse(isoDate) } catch (_: Exception) { null }

    fun formatRussianDayLabel(isoDate: String, today: LocalDate?): String {
        val parsed = parseIsoDateOrNull(isoDate) ?: return isoDate.takeLast(5)
        if (today != null) {
            if (parsed == today) return "Сегодня"
            if (parsed == today.plusDays(1)) return "Завтра"
        }
        return when (parsed.dayOfWeek) {
            DayOfWeek.MONDAY -> "Пн"
            DayOfWeek.TUESDAY -> "Вт"
            DayOfWeek.WEDNESDAY -> "Ср"
            DayOfWeek.THURSDAY -> "Чт"
            DayOfWeek.FRIDAY -> "Пт"
            DayOfWeek.SATURDAY -> "Сб"
            DayOfWeek.SUNDAY -> "Вс"
        }
    }
}
