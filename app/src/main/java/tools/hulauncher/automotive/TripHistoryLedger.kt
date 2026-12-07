package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import tools.hulauncher.domain.GeoCoordBounds
import tools.hulauncher.domain.TileCoordMath
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Immutable
data class TripHistoryEntry(
    val id: Long,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val distanceKm: Double,
    val durationSec: Long,
    val avgSpeedKmh: Double,
    val maxSpeedKmh: Double,
    val avgFuelLPer100Km: Double? = null,
    val endLabel: String = ""
)

@Immutable
data class ParkedPin(
    val lat: Double,
    val lon: Double,
    val parkedAtEpochMs: Long,
    val label: String = "Парковка"
)

@Immutable
data class TripHistorySnapshot(
    val trips: List<TripHistoryEntry> = emptyList(),
    val parkedPin: ParkedPin? = null
)

/**
 * Pure-JVM offline 30-trip history ledger and automatic Last-Parked GPS pin manager.
 */
object TripHistoryLedger {
    const val SCHEMA_VERSION = 1
    const val MAX_TRIPS = 30
    const val MIN_RECORDABLE_DISTANCE_KM = 0.2
    const val MIN_RECORDABLE_DURATION_SEC = 30L
    const val MAX_JSON_BYTES = 64 * 1024
    private val COMPASS_RU = arrayOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")

    /** Appends a completed trip (ignoring micro-movements < 0.2 km or < 30 s) keeping newest 30 first. */
    fun recordTrip(
        snapshot: TripHistorySnapshot,
        startedAtEpochMs: Long,
        endedAtEpochMs: Long,
        distanceKm: Double,
        durationSec: Long,
        maxSpeedKmh: Double,
        avgFuelLPer100Km: Double? = null,
        endLabel: String = ""
    ): TripHistorySnapshot {
        if (!distanceKm.isFinite() || distanceKm < MIN_RECORDABLE_DISTANCE_KM || durationSec < MIN_RECORDABLE_DURATION_SEC) {
            return snapshot
        }
        val safeStart = startedAtEpochMs.coerceAtLeast(0L)
        val safeEnd = endedAtEpochMs.coerceAtLeast(safeStart)
        val clampedDist = distanceKm.coerceAtMost(50_000.0)
        val avgSpeed = ((clampedDist / (durationSec.toDouble() / 3600.0))).coerceIn(0.0, 320.0)
        val safeMax = if (maxSpeedKmh.isFinite()) maxSpeedKmh.coerceIn(avgSpeed, 320.0) else avgSpeed
        val safeFuel = if (avgFuelLPer100Km != null && avgFuelLPer100Km in 1.0..99.9) avgFuelLPer100Km else null
        var maxId = 0L
        for (t in snapshot.trips) if (t.id > maxId) maxId = t.id
        val nextId = maxId + 1L
        val entry = TripHistoryEntry(
            id = nextId,
            startedAtEpochMs = safeStart,
            endedAtEpochMs = safeEnd,
            distanceKm = clampedDist,
            durationSec = durationSec,
            avgSpeedKmh = avgSpeed,
            maxSpeedKmh = safeMax,
            avgFuelLPer100Km = safeFuel,
            endLabel = endLabel.trim().take(48)
        )
        val updated = (listOf(entry) + snapshot.trips).take(MAX_TRIPS)
        return snapshot.copy(trips = updated)
    }

    /** Captures a validated Last-Parked GPS pin (rejecting Null Island & out-of-range coords). */
    fun recordParkedPin(
        snapshot: TripHistorySnapshot,
        lat: Double,
        lon: Double,
        parkedAtEpochMs: Long,
        label: String = "Парковка"
    ): TripHistorySnapshot {
        if (!GeoCoordBounds.isValidMercatorCoord(lat, lon)) return snapshot
        val pin = ParkedPin(
            lat = lat,
            lon = lon,
            parkedAtEpochMs = parkedAtEpochMs.coerceAtLeast(0L),
            label = label.trim().ifBlank { "Парковка" }.take(40)
        )
        return snapshot.copy(parkedPin = pin)
    }

    fun clearParkedPin(snapshot: TripHistorySnapshot): TripHistorySnapshot = snapshot.copy(parkedPin = null)

    fun formatDistanceAndBearingToPinRu(
        pin: ParkedPin,
        fromLat: Double,
        fromLon: Double
    ): String? {
        if (!GeoCoordBounds.isValidMercatorCoord(fromLat, fromLon)) return null
        val distM = TileCoordMath.haversineMeters(fromLat, fromLon, pin.lat, pin.lon)
        val dir = compassLabelRu(initialBearingDeg(fromLat, fromLon, pin.lat, pin.lon))
        return if (distM < 1_000.0) {
            "${distM.roundToInt()} м • $dir"
        } else {
            String.format(Locale.ROOT, "%.1f км • %s", distM / 1_000.0, dir)
        }
    }

    fun formatParkedAgeRu(parkedAtEpochMs: Long, nowEpochMs: Long): String {
        val diffSec = ((nowEpochMs - parkedAtEpochMs) / 1_000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "только что"
            diffSec < 3_600L -> "${diffSec / 60L} мин назад"
            diffSec < 86_400L -> "${diffSec / 3_600L} ч назад"
            else -> "${diffSec / 86_400L} дн назад"
        }
    }

    fun encodeJson(snapshot: TripHistorySnapshot): String {
        val root = JSONObject().put("schemaVersion", SCHEMA_VERSION)
        val arr = JSONArray()
        for (t in snapshot.trips.take(MAX_TRIPS)) {
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("startMs", t.startedAtEpochMs)
                    .put("endMs", t.endedAtEpochMs)
                    .put("distKm", t.distanceKm)
                    .put("durSec", t.durationSec)
                    .put("avgKmh", t.avgSpeedKmh)
                    .put("maxKmh", t.maxSpeedKmh)
                    .put("endLabel", t.endLabel)
                    .apply { if (t.avgFuelLPer100Km != null) put("fuelL100", t.avgFuelLPer100Km) }
            )
        }
        root.put("trips", arr)
        snapshot.parkedPin?.let { p ->
            root.put(
                "parkedPin",
                JSONObject()
                    .put("lat", p.lat)
                    .put("lon", p.lon)
                    .put("ts", p.parkedAtEpochMs)
                    .put("label", p.label)
            )
        }
        return root.toString()
    }

    fun decodeJson(raw: String?): TripHistorySnapshot {
        if (raw.isNullOrBlank() || raw.length > MAX_JSON_BYTES) return TripHistorySnapshot()
        return try {
            val root = JSONObject(raw)
            val ver = root.optInt("schemaVersion", -1)
            if (ver != SCHEMA_VERSION) return TripHistorySnapshot()
            val trips = ArrayList<TripHistoryEntry>(MAX_TRIPS)
            val arr = root.optJSONArray("trips")
            if (arr != null) {
                for (i in 0 until minOf(arr.length(), MAX_TRIPS)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val dist = o.optDouble("distKm", Double.NaN)
                    val dur = o.optLong("durSec", 0L)
                    if (!dist.isFinite() || dist < MIN_RECORDABLE_DISTANCE_KM || dur < MIN_RECORDABLE_DURATION_SEC) continue
                    val rawAvg = o.optDouble("avgKmh", 0.0)
                    val avg = if (rawAvg.isFinite()) rawAvg.coerceIn(0.0, 320.0) else 0.0
                    val rawMax = o.optDouble("maxKmh", avg)
                    val max = if (rawMax.isFinite()) rawMax.coerceIn(avg, 320.0) else avg
                    val rawFuel = o.optDouble("fuelL100", Double.NaN)
                    val fuel = if (rawFuel in 1.0..99.9) rawFuel else null
                    trips.add(
                        TripHistoryEntry(
                            id = o.optLong("id", (i + 1).toLong()),
                            startedAtEpochMs = o.optLong("startMs", 0L).coerceAtLeast(0L),
                            endedAtEpochMs = o.optLong("endMs", 0L).coerceAtLeast(0L),
                            distanceKm = dist.coerceAtMost(50_000.0),
                            durationSec = dur,
                            avgSpeedKmh = avg,
                            maxSpeedKmh = max,
                            avgFuelLPer100Km = fuel,
                            endLabel = o.optString("endLabel", "").trim().take(48)
                        )
                    )
                }
            }
            val pinObj = root.optJSONObject("parkedPin")
            val pin = if (pinObj != null) {
                val lat = pinObj.optDouble("lat", Double.NaN)
                val lon = pinObj.optDouble("lon", Double.NaN)
                if (GeoCoordBounds.isValidMercatorCoord(lat, lon)) {
                    ParkedPin(
                        lat = lat,
                        lon = lon,
                        parkedAtEpochMs = pinObj.optLong("ts", 0L).coerceAtLeast(0L),
                        label = pinObj.optString("label", "Парковка").trim().ifBlank { "Парковка" }.take(40)
                    )
                } else null
            } else null
            TripHistorySnapshot(trips = trips, parkedPin = pin)
        } catch (_: Exception) {
            TripHistorySnapshot()
        }
    }

    private fun initialBearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        val deg = Math.toDegrees(atan2(y, x))
        return ((deg % 360.0) + 360.0) % 360.0
    }

    private fun compassLabelRu(deg: Double): String {
        val idx = (((deg + 22.5) % 360.0) / 45.0).toInt().coerceIn(0, 7)
        return COMPASS_RU[idx]
    }
}
