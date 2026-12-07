package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

@Immutable
data class FuelCalibration(
    val displacementLiters: Double = 1.6,
    val volumetricEfficiencyPct: Double = 82.0,
    val stoichAfr: Double = 14.7,
    val fuelDensityGPerL: Double = 745.0
) {
    fun normalized(): FuelCalibration = FuelCalibration(
        displacementLiters = clampFinite(displacementLiters, 0.6, 8.0, 1.6),
        volumetricEfficiencyPct = clampFinite(volumetricEfficiencyPct, 40.0, 120.0, 82.0),
        stoichAfr = clampFinite(stoichAfr, 9.0, 22.0, 14.7),
        fuelDensityGPerL = clampFinite(fuelDensityGPerL, 500.0, 950.0, 745.0)
    )

    private fun clampFinite(v: Double, min: Double, max: Double, fallback: Double): Double =
        if (v.isFinite()) v.coerceIn(min, max) else fallback
}

@Immutable
data class FuelInstantReading(
    val litersPerHour: Double,
    val litersPer100Km: Double?,
    val source: FuelSource
) {
    fun formatPrimaryRu(): String = if (litersPer100Km != null) {
        String.format(Locale.ROOT, "%.1f л/100", litersPer100Km)
    } else {
        String.format(Locale.ROOT, "%.1f л/ч", litersPerHour)
    }
}

enum class FuelSource(val labelRu: String) {
    OBD_MAF("MAF"),
    OBD_SPEED_DENSITY("MAP"),
    MANUAL_FILLUP("Заправки")
}

@Immutable
data class FuelFillupRecord(
    val timestampEpochMs: Long,
    val odometerKm: Double,
    val liters: Double,
    val computedLPer100Km: Double? = null
)

/**
 * Pure-JVM OBD-II (MAF / Speed-Density MAP+IAT+RPM) and manual fill-up fuel economy estimator.
 * Designed for Sirius D42 / MR-140 (Chevrolet Lacetti 1.4/1.6/1.8) and generic ELM327 ECUs.
 */
object FuelEconomyEstimator {
    const val MAX_FILLUPS = 20
    const val MIN_SPEED_FOR_L100_KMH = 5.0
    private const val MOLAR_MASS_AIR = 28.97
    private const val GAS_CONSTANT_R = 8.314462618
    private const val MAX_L_PER_HOUR = 65.0
    private const val MAX_L_PER_100KM = 99.9

    /** Computes fuel burn directly from OBD-II PID 0110 MAF (grams/sec). */
    fun fromMaf(
        mafGramsPerSec: Double,
        speedKmh: Double,
        cal: FuelCalibration = FuelCalibration()
    ): FuelInstantReading? {
        if (!mafGramsPerSec.isFinite() || mafGramsPerSec < 0.0 || mafGramsPerSec > 500.0) return null
        val safeCal = cal.normalized()
        val lph = ((mafGramsPerSec * 3600.0) / (safeCal.stoichAfr * safeCal.fuelDensityGPerL))
            .coerceIn(0.0, MAX_L_PER_HOUR)
        val l100 = computeLPer100Km(lph, speedKmh)
        return FuelInstantReading(lph, l100, FuelSource.OBD_MAF)
    }

    /**
     * Estimates MAF via Speed-Density ideal gas law when ECU lacks PID 0110 MAF (common on Lacetti):
     *   IMAP = (RPM * MAP_kPa) / (IAT_Kelvin * 120)
     *   MAF(g/s) = IMAP * (VE / 100) * displacement_L * (28.97 / 8.3145)
     */
    fun fromSpeedDensity(
        rpm: Int,
        mapKpa: Int,
        intakeTempC: Int,
        speedKmh: Double,
        cal: FuelCalibration = FuelCalibration()
    ): FuelInstantReading? {
        if (rpm !in 1..12_000 || mapKpa !in 5..300 || intakeTempC !in -50..140) return null
        val safeCal = cal.normalized()
        val iatKelvin = intakeTempC.toDouble() + 273.15
        val imap = (rpm.toDouble() * mapKpa.toDouble()) / (iatKelvin * 120.0)
        val mafGps = imap * (safeCal.volumetricEfficiencyPct / 100.0) *
            safeCal.displacementLiters * (MOLAR_MASS_AIR / GAS_CONSTANT_R)
        val lph = ((mafGps * 3600.0) / (safeCal.stoichAfr * safeCal.fuelDensityGPerL))
            .coerceIn(0.0, MAX_L_PER_HOUR)
        val l100 = computeLPer100Km(lph, speedKmh)
        return FuelInstantReading(lph, l100, FuelSource.OBD_SPEED_DENSITY)
    }

    /** Appends a manual fill-up record, computing tank-to-tank L/100km from previous odometer entry. */
    fun addFillup(
        existing: List<FuelFillupRecord>,
        odometerKm: Double,
        liters: Double,
        timestampEpochMs: Long
    ): List<FuelFillupRecord>? {
        if (!odometerKm.isFinite() || odometerKm < 0.0 || odometerKm > 9_999_999.0) return null
        if (!liters.isFinite() || liters <= 0.1 || liters > 250.0) return null
        val prev = existing.lastOrNull()
        val deltaKm = if (prev != null) odometerKm - prev.odometerKm else 0.0
        val computed = if (prev != null && deltaKm >= 1.0 && deltaKm <= 5_000.0) {
            ((liters / deltaKm) * 100.0).coerceIn(1.0, MAX_L_PER_100KM)
        } else {
            null
        }
        val entry = FuelFillupRecord(
            timestampEpochMs = timestampEpochMs.coerceAtLeast(0L),
            odometerKm = odometerKm,
            liters = liters,
            computedLPer100Km = computed
        )
        val merged = existing + entry
        return if (merged.size > MAX_FILLUPS) merged.takeLast(MAX_FILLUPS) else merged
    }

    /** Computes weighted average L/100km across all valid consecutive fill-ups. */
    fun averageManualLPer100Km(records: List<FuelFillupRecord>): Double? {
        if (records.size < 2) return null
        var totalLiters = 0.0
        var totalKm = 0.0
        for (i in 1 until records.size) {
            val dKm = records[i].odometerKm - records[i - 1].odometerKm
            if (dKm >= 1.0 && dKm <= 5_000.0 && records[i].liters > 0.1) {
                totalKm += dKm
                totalLiters += records[i].liters
            }
        }
        return if (totalKm >= 1.0) ((totalLiters / totalKm) * 100.0).coerceIn(1.0, MAX_L_PER_100KM) else null
    }

    fun encodeFillupsJson(records: List<FuelFillupRecord>): String {
        val arr = JSONArray()
        for (r in records.takeLast(MAX_FILLUPS)) {
            arr.put(
                JSONObject()
                    .put("ts", r.timestampEpochMs)
                    .put("odo", r.odometerKm)
                    .put("liters", r.liters)
                    .apply { if (r.computedLPer100Km != null) put("l100", r.computedLPer100Km) }
            )
        }
        return arr.toString()
    }

    fun decodeFillupsJson(raw: String?): List<FuelFillupRecord> {
        if (raw.isNullOrBlank() || raw.length > 32 * 1024) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<FuelFillupRecord>(minOf(arr.length(), MAX_FILLUPS))
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val odo = obj.optDouble("odo", Double.NaN)
                val liters = obj.optDouble("liters", Double.NaN)
                val ts = obj.optLong("ts", 0L).coerceAtLeast(0L)
                if (!odo.isFinite() || odo < 0.0 || !liters.isFinite() || liters <= 0.1) continue
                val rawL100 = obj.optDouble("l100", Double.NaN)
                val l100 = if (rawL100 in 1.0..MAX_L_PER_100KM) rawL100 else null
                out.add(FuelFillupRecord(ts, odo, liters, l100))
            }
            if (out.size > MAX_FILLUPS) out.takeLast(MAX_FILLUPS) else out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun computeLPer100Km(lph: Double, speedKmh: Double): Double? {
        if (!speedKmh.isFinite() || speedKmh < MIN_SPEED_FOR_L100_KMH) return null
        return ((lph / speedKmh) * 100.0).coerceIn(0.0, MAX_L_PER_100KM)
    }
}
