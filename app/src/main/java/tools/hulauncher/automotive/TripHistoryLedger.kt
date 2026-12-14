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

sealed interface TripHistoryDecodeResult {
    data class Loaded(val snapshot: TripHistorySnapshot) : TripHistoryDecodeResult
    data class FutureSchemaReadOnly(val schemaVersion: Int) : TripHistoryDecodeResult
    data object CorruptOrInvalid : TripHistoryDecodeResult
}

/**
 * Pure-JVM offline 30-trip history ledger and automatic Last-Parked GPS pin manager.
 */
object TripHistoryLedger {
    const val SCHEMA_VERSION = 1
    const val MAX_TRIPS = 30
    const val MIN_RECORDABLE_DISTANCE_KM = 0.2
    const val MIN_RECORDABLE_DURATION_SEC = 30L
    const val MAX_RECORDABLE_DURATION_SEC = 31_536_000L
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
        val safeDur = durationSec.coerceAtMost(MAX_RECORDABLE_DURATION_SEC)
        val safeStart = startedAtEpochMs.coerceAtLeast(0L)
        val safeEnd = endedAtEpochMs.coerceAtLeast(safeStart)
        val clampedDist = StrictJsonGuard.canonicalizeZero(distanceKm.coerceAtMost(50_000.0))
        val avgSpeed = StrictJsonGuard.canonicalizeZero(
            ((clampedDist / (safeDur.toDouble() / 3600.0))).coerceIn(0.0, 320.0)
        )
        val safeMax = StrictJsonGuard.canonicalizeZero(
            if (maxSpeedKmh.isFinite()) maxSpeedKmh.coerceIn(avgSpeed, 320.0) else avgSpeed
        )
        val safeFuel = if (avgFuelLPer100Km != null && avgFuelLPer100Km.isFinite() && avgFuelLPer100Km in 1.0..99.9) {
            avgFuelLPer100Km
        } else {
            null
        }
        val nextId = allocateNextTripId(snapshot.trips)
        val entry = TripHistoryEntry(
            id = nextId,
            startedAtEpochMs = safeStart,
            endedAtEpochMs = safeEnd,
            distanceKm = clampedDist,
            durationSec = safeDur,
            avgSpeedKmh = avgSpeed,
            maxSpeedKmh = safeMax,
            avgFuelLPer100Km = safeFuel,
            endLabel = StrictJsonGuard.sanitizeDisplayText(endLabel, 48)
        )
        val updated = (listOf(entry) + snapshot.trips).take(MAX_TRIPS)
        return snapshot.copy(trips = updated)
    }

    private fun allocateNextTripId(trips: List<TripHistoryEntry>): Long {
        var maxId = 0L
        val used = HashSet<Long>(trips.size)
        for (t in trips) {
            used.add(t.id)
            if (t.id > maxId) maxId = t.id
        }
        if (maxId < Long.MAX_VALUE) return maxId + 1L
        var candidate = 1L
        while (candidate in used && candidate < Long.MAX_VALUE) candidate++
        return candidate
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
            label = StrictJsonGuard.sanitizeDisplayText(label, 40).ifBlank { "Парковка" }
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
        if (!GeoCoordBounds.isValidWgs84Coord(pin.lat, pin.lon)) return null
        val distM = TileCoordMath.haversineMeters(fromLat, fromLon, pin.lat, pin.lon)
        val dir = compassLabelRu(initialBearingDeg(fromLat, fromLon, pin.lat, pin.lon))
        val roundedM = distM.roundToInt()
        return if (roundedM < 1_000) {
            "$roundedM м • $dir"
        } else {
            String.format(Locale.ROOT, "%.1f км • %s", distM / 1_000.0, dir)
        }
    }

    fun formatParkedAgeRu(parkedAtEpochMs: Long, nowEpochMs: Long): String {
        val diffMs = if (nowEpochMs <= parkedAtEpochMs) {
            0L
        } else {
            val d = nowEpochMs - parkedAtEpochMs
            if (d < 0L) Long.MAX_VALUE else d
        }
        val diffSec = diffMs / 1_000L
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
            val safeStart = t.startedAtEpochMs.coerceAtLeast(0L)
            val safeEnd = t.endedAtEpochMs.coerceAtLeast(safeStart)
            val safeDist = if (t.distanceKm.isFinite()) StrictJsonGuard.canonicalizeZero(t.distanceKm.coerceIn(0.0, 50_000.0)) else 0.0
            val safeDur = t.durationSec.coerceIn(0L, MAX_RECORDABLE_DURATION_SEC)
            val safeAvg = if (t.avgSpeedKmh.isFinite()) StrictJsonGuard.canonicalizeZero(t.avgSpeedKmh.coerceIn(0.0, 320.0)) else 0.0
            val safeMax = if (t.maxSpeedKmh.isFinite()) StrictJsonGuard.canonicalizeZero(t.maxSpeedKmh.coerceIn(safeAvg, 320.0)) else safeAvg
            val safeFuel = t.avgFuelLPer100Km?.takeIf { it.isFinite() && it in 1.0..99.9 }
            arr.put(
                JSONObject()
                    .put("id", t.id.coerceAtLeast(1L))
                    .put("startMs", safeStart)
                    .put("endMs", safeEnd)
                    .put("distKm", safeDist)
                    .put("durSec", safeDur)
                    .put("avgKmh", safeAvg)
                    .put("maxKmh", safeMax)
                    .put("endLabel", StrictJsonGuard.sanitizeDisplayText(t.endLabel, 48))
                    .apply { if (safeFuel != null) put("fuelL100", safeFuel) }
            )
        }
        root.put("trips", arr)
        snapshot.parkedPin?.let { p ->
            if (GeoCoordBounds.isValidWgs84Coord(p.lat, p.lon)) {
                root.put(
                    "parkedPin",
                    JSONObject()
                        .put("lat", StrictJsonGuard.canonicalizeZero(p.lat))
                        .put("lon", StrictJsonGuard.canonicalizeZero(p.lon))
                        .put("ts", p.parkedAtEpochMs.coerceAtLeast(0L))
                        .put("label", StrictJsonGuard.sanitizeDisplayText(p.label, 40).ifBlank { "Парковка" })
                )
            }
        }
        return root.toString()
    }

    /**
     * Structured forward-compatibility-safe decoder distinguishing unknown future schema versions
     * ([TripHistoryDecodeResult.FutureSchemaReadOnly]) from corrupt payloads so persistence stores
     * refuse destructive overwrite of newer v2+ trip ledgers.
     */
    fun decodeJsonResult(raw: String?): TripHistoryDecodeResult {
        if (!StrictJsonGuard.hasSafeJsonStructure(
                raw = raw,
                maxDepth = StrictJsonGuard.DEFAULT_MAX_DEPTH,
                maxUtf8Bytes = MAX_JSON_BYTES,
                rootKind = JsonRootKind.OBJECT
            )
        ) {
            return TripHistoryDecodeResult.CorruptOrInvalid
        }
        return try {
            val root = JSONObject(raw!!)
            val ver = StrictJsonGuard.optStrictInt(root, "schemaVersion") ?: return TripHistoryDecodeResult.CorruptOrInvalid
            if (ver < 1) return TripHistoryDecodeResult.CorruptOrInvalid
            if (ver > SCHEMA_VERSION) return TripHistoryDecodeResult.FutureSchemaReadOnly(ver)
            val trips = ArrayList<TripHistoryEntry>(MAX_TRIPS)
            val arr = root.optJSONArray("trips")
            if (arr != null) {
                for (i in 0 until minOf(arr.length(), MAX_TRIPS)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val dist = StrictJsonGuard.optFiniteDouble(o, "distKm") ?: continue
                    val dur = StrictJsonGuard.optStrictLong(o, "durSec") ?: continue
                    if (dist < MIN_RECORDABLE_DISTANCE_KM || dur < MIN_RECORDABLE_DURATION_SEC) continue
                    val startMs = (StrictJsonGuard.optStrictLong(o, "startMs") ?: 0L).coerceAtLeast(0L)
                    val endMs = (StrictJsonGuard.optStrictLong(o, "endMs") ?: startMs).coerceAtLeast(startMs)
                    val avg = (StrictJsonGuard.optFiniteDouble(o, "avgKmh") ?: 0.0).coerceIn(0.0, 320.0)
                    val max = (StrictJsonGuard.optFiniteDouble(o, "maxKmh") ?: avg).coerceIn(avg, 320.0)
                    val fuel = StrictJsonGuard.optFiniteDouble(o, "fuelL100")?.takeIf { it in 1.0..99.9 }
                    val rawEndLabel = StrictJsonGuard.optStringSafe(o, "endLabel", "")
                    trips.add(
                        TripHistoryEntry(
                            id = (StrictJsonGuard.optStrictLong(o, "id") ?: (i + 1).toLong()).coerceAtLeast(1L),
                            startedAtEpochMs = startMs,
                            endedAtEpochMs = endMs,
                            distanceKm = dist.coerceAtMost(50_000.0),
                            durationSec = dur.coerceAtMost(MAX_RECORDABLE_DURATION_SEC),
                            avgSpeedKmh = avg,
                            maxSpeedKmh = max,
                            avgFuelLPer100Km = fuel,
                            endLabel = StrictJsonGuard.sanitizeDisplayText(rawEndLabel, 48)
                        )
                    )
                }
            }
            val pinObj = root.optJSONObject("parkedPin")
            val pin = if (pinObj != null) {
                val lat = StrictJsonGuard.optFiniteDouble(pinObj, "lat")
                val lon = StrictJsonGuard.optFiniteDouble(pinObj, "lon")
                if (lat != null && lon != null && GeoCoordBounds.isValidMercatorCoord(lat, lon)) {
                    val rawLabel = StrictJsonGuard.optStringSafe(pinObj, "label", "Парковка")
                    ParkedPin(
                        lat = lat,
                        lon = lon,
                        parkedAtEpochMs = (StrictJsonGuard.optStrictLong(pinObj, "ts") ?: 0L).coerceAtLeast(0L),
                        label = StrictJsonGuard.sanitizeDisplayText(rawLabel, 40).ifBlank { "Парковка" }
                    )
                } else null
            } else null
            TripHistoryDecodeResult.Loaded(TripHistorySnapshot(trips = trips, parkedPin = pin))
        } catch (_: Exception) {
            TripHistoryDecodeResult.CorruptOrInvalid
        }
    }

    fun decodeJson(raw: String?): TripHistorySnapshot =
        (decodeJsonResult(raw) as? TripHistoryDecodeResult.Loaded)?.snapshot ?: TripHistorySnapshot()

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
