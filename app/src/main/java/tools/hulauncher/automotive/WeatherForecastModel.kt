package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.DriverAssistRules
import java.time.LocalDate
import java.time.DayOfWeek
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

    fun resolveCacheAgeBucket(updatedAtEpochMs: Long, nowEpochMs: Long, isRefreshing: Boolean): WeatherCacheAgeBucket {
        if (updatedAtEpochMs <= 0L) return WeatherCacheAgeBucket.OFFLINE
        val ageMin = ((nowEpochMs - updatedAtEpochMs) / 60_000L).coerceAtLeast(0L)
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

    /** Parses Open-Meteo `daily` JSON block into up to 5 [DailyWeatherForecast] entries. */
    fun parseOpenMeteoDaily(root: JSONObject): List<DailyWeatherForecast> {
        val daily = root.optJSONObject("daily") ?: return emptyList()
        val times = daily.optJSONArray("time") ?: return emptyList()
        val mins = daily.optJSONArray("temperature_2m_min") ?: return emptyList()
        val maxs = daily.optJSONArray("temperature_2m_max") ?: return emptyList()
        val codes = daily.optJSONArray("weather_code") ?: daily.optJSONArray("weathercode") ?: return emptyList()
        val probs = daily.optJSONArray("precipitation_probability_max")
        val winds = daily.optJSONArray("wind_speed_10m_max")

        val count = minOf(times.length(), mins.length(), maxs.length(), codes.length(), FORECAST_DAYS)
        val out = ArrayList<DailyWeatherForecast>(count)
        for (i in 0 until count) {
            val iso = times.optString(i, "").trim()
            val tMinRaw = mins.optDouble(i, Double.NaN)
            val tMaxRaw = maxs.optDouble(i, Double.NaN)
            val code = codes.optInt(i, -1)
            if (iso.isEmpty() || !tMinRaw.isFinite() || !tMaxRaw.isFinite() || code < 0) continue
            val tMin = tMinRaw.roundToInt().coerceIn(-70, 65)
            val tMax = tMaxRaw.roundToInt().coerceIn(tMin, 65)
            val prob = optClampedRoundedInt(probs, i, 0, 100)
            val wind = optClampedRoundedInt(winds, i, 0, 250)
            val iceMin = DriverAssistRules.evaluateBlackIceRisk(tMin, code)
            val iceMax = DriverAssistRules.evaluateBlackIceRisk(tMax, code)
            val freezeThawRisk = if (tMin <= 0 && tMax >= 1 && prob >= 35) BlackIceRisk.HIGH else BlackIceRisk.NONE
            val worstIce = maxOf(iceMin, iceMax, freezeThawRisk)
            out.add(
                DailyWeatherForecast(
                    isoDate = iso,
                    dayLabelRu = formatRussianDayLabel(iso, index = i),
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

    /** Evaluates tomorrow's (index 1, or index 0 fallback) black-ice outlook for Siberian commutes. */
    fun computeNextDayIceOutlook(days: List<DailyWeatherForecast>): NextDayIceOutlook {
        val target = days.getOrNull(1) ?: days.firstOrNull()
            ?: return NextDayIceOutlook(BlackIceRisk.NONE, "Прогноз на завтра недоступен")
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
            arr.put(
                JSONObject()
                    .put("date", d.isoDate)
                    .put("min", d.tempMinC)
                    .put("max", d.tempMaxC)
                    .put("wmo", d.wmoCode)
                    .put("prob", d.precipProbPct)
                    .put("wind", d.windMaxKmh)
                    .put("ice", encodeBlackIceWire(d.blackIceRisk))
            )
        }
        return arr.toString()
    }

    fun decodeForecastJson(raw: String?): List<DailyWeatherForecast> {
        if (raw.isNullOrBlank() || raw.length > 16 * 1024) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<DailyWeatherForecast>(minOf(arr.length(), FORECAST_DAYS))
            for (i in 0 until minOf(arr.length(), FORECAST_DAYS)) {
                val o = arr.optJSONObject(i) ?: continue
                val date = o.optString("date", "").trim()
                if (date.isEmpty()) continue
                val min = o.optInt("min", Int.MIN_VALUE)
                val max = o.optInt("max", Int.MIN_VALUE)
                val wmo = o.optInt("wmo", -1)
                if (min == Int.MIN_VALUE || max == Int.MIN_VALUE || wmo < 0) continue
                val prob = o.optInt("prob", 0).coerceIn(0, 100)
                val wind = o.optInt("wind", 0).coerceIn(0, 250)
                val ice = decodeBlackIceWire(o.optString("ice", "NONE"))
                out.add(DailyWeatherForecast(date, formatRussianDayLabel(date, i), min, max, wmo, prob, wind, ice))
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
        val v = arr.optDouble(index, 0.0)
        return if (v.isFinite()) v.roundToInt().coerceIn(minVal, maxVal) else 0
    }

    private fun formatRussianDayLabel(isoDate: String, index: Int): String {
        if (index == 0) return "Сегодня"
        if (index == 1) return "Завтра"
        return try {
            when (LocalDate.parse(isoDate).dayOfWeek) {
                DayOfWeek.MONDAY -> "Пн"
                DayOfWeek.TUESDAY -> "Вт"
                DayOfWeek.WEDNESDAY -> "Ср"
                DayOfWeek.THURSDAY -> "Чт"
                DayOfWeek.FRIDAY -> "Пт"
                DayOfWeek.SATURDAY -> "Сб"
                DayOfWeek.SUNDAY -> "Вс"
            }
        } catch (_: Exception) {
            isoDate.takeLast(5)
        }
    }
}
