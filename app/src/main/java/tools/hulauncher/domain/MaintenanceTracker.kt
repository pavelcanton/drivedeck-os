package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import kotlin.math.roundToLong

enum class TripCardMode(val shortRu: String) {
    TRIP("ПОЕЗДКА"),
    SERVICE("ТО / МАСЛО"),
    ODOMETER("ОДОМЕТР");

    fun next(): TripCardMode = when (this) {
        TRIP -> SERVICE
        SERVICE -> ODOMETER
        ODOMETER -> TRIP
    }
}

enum class ServiceAlertLevel {
    OK,
    WARNING,
    OVERDUE
}

@Immutable
data class MaintenanceConfig(
    val odometerBaseKm: Double = 0.0,
    val serviceIntervalKm: Int = DEFAULT_INTERVAL_KM,
    val serviceIntervalHours: Int = DEFAULT_INTERVAL_HOURS,
    val serviceStartOdoKm: Double = 0.0,
    val serviceStartEngineSec: Long = 0L,
    val grmIntervalKm: Int = DEFAULT_GRM_INTERVAL_KM,
    val grmStartOdoKm: Double = 0.0,
    val plugsIntervalKm: Int = DEFAULT_PLUGS_INTERVAL_KM,
    val plugsStartOdoKm: Double = 0.0,
    val brakeFluidIntervalKm: Int = DEFAULT_BRAKE_FLUID_INTERVAL_KM,
    val brakeFluidStartOdoKm: Double = 0.0,
    val osagoExpiryEpochDay: Long = 0L
) {
    companion object {
        const val DEFAULT_INTERVAL_KM = 7_500
        const val DEFAULT_INTERVAL_HOURS = 250
        const val DEFAULT_GRM_INTERVAL_KM = 60_000
        const val DEFAULT_PLUGS_INTERVAL_KM = 30_000
        const val DEFAULT_BRAKE_FLUID_INTERVAL_KM = 40_000
        const val MIN_INTERVAL_KM = 1_000
        const val MAX_INTERVAL_KM = 30_000
        const val MAX_EXTENDED_INTERVAL_KM = 200_000
        const val MIN_INTERVAL_HOURS = 50
        const val MAX_INTERVAL_HOURS = 1_000
        const val MAX_ODOMETER_KM = 2_000_000.0
        const val MAX_ENGINE_SECONDS = 3_600_000_000L // 1,000,000 moto-hours cap (prevents Long overflow / Int truncation)
        const val WARNING_REMAINING_KM = 500.0
        const val WARNING_REMAINING_HOURS = 20.0
        const val MIN_OSAGO_EPOCH_DAY = 18_262L // 2020-01-01
        const val MAX_OSAGO_EPOCH_DAY = 47_481L // 2099-12-31

        val INTERVAL_KM_OPTIONS: List<Int> = listOf(5_000, 7_500, 10_000)
        val INTERVAL_HOURS_OPTIONS: List<Int> = listOf(200, 250, 300)
        val GRM_INTERVAL_KM_OPTIONS: List<Int> = listOf(50_000, 60_000, 75_000)
        val PLUGS_INTERVAL_KM_OPTIONS: List<Int> = listOf(20_000, 30_000, 40_000)
        val BRAKE_FLUID_INTERVAL_KM_OPTIONS: List<Int> = listOf(30_000, 40_000, 60_000)
    }
}

@Immutable
data class MaintenanceStatus(
    val totalOdometerKm: Double,
    val serviceDoneKm: Double,
    val serviceRemainingKm: Double,
    val serviceIntervalKm: Int,
    val serviceDoneHours: Double,
    val serviceRemainingHours: Double,
    val serviceIntervalHours: Int,
    val progressFraction: Float,
    val alertLevel: ServiceAlertLevel
)

/**
 * Pure domain logic for lifetime odometer, oil-change service tracking, and moto-hours.
 * Works purely from GPS distance + ignition-on runtime without requiring OBD/CAN odometer PIDs.
 */
object MaintenanceTracker {
    fun sanitizeConfig(raw: MaintenanceConfig): MaintenanceConfig {
        val baseKm = sanitizeKm(raw.odometerBaseKm)
        val intervalKm = raw.serviceIntervalKm.coerceIn(
            MaintenanceConfig.MIN_INTERVAL_KM,
            MaintenanceConfig.MAX_INTERVAL_KM
        )
        val intervalHours = raw.serviceIntervalHours.coerceIn(
            MaintenanceConfig.MIN_INTERVAL_HOURS,
            MaintenanceConfig.MAX_INTERVAL_HOURS
        )
        val startOdoKm = sanitizeKm(raw.serviceStartOdoKm)
        val startSec = sanitizeEngineSeconds(raw.serviceStartEngineSec)
        val grmIntervalKm = raw.grmIntervalKm.coerceIn(
            MaintenanceConfig.MIN_INTERVAL_KM,
            MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM
        )
        val grmStartOdoKm = sanitizeKm(raw.grmStartOdoKm)
        val plugsIntervalKm = raw.plugsIntervalKm.coerceIn(
            MaintenanceConfig.MIN_INTERVAL_KM,
            MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM
        )
        val plugsStartOdoKm = sanitizeKm(raw.plugsStartOdoKm)
        val brakeFluidIntervalKm = raw.brakeFluidIntervalKm.coerceIn(
            MaintenanceConfig.MIN_INTERVAL_KM,
            MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM
        )
        val brakeFluidStartOdoKm = sanitizeKm(raw.brakeFluidStartOdoKm)
        val osagoExpiryEpochDay = if (
            raw.osagoExpiryEpochDay in MaintenanceConfig.MIN_OSAGO_EPOCH_DAY..MaintenanceConfig.MAX_OSAGO_EPOCH_DAY
        ) {
            raw.osagoExpiryEpochDay
        } else {
            0L
        }
        return MaintenanceConfig(
            odometerBaseKm = baseKm,
            serviceIntervalKm = intervalKm,
            serviceIntervalHours = intervalHours,
            serviceStartOdoKm = startOdoKm,
            serviceStartEngineSec = startSec,
            grmIntervalKm = grmIntervalKm,
            grmStartOdoKm = grmStartOdoKm,
            plugsIntervalKm = plugsIntervalKm,
            plugsStartOdoKm = plugsStartOdoKm,
            brakeFluidIntervalKm = brakeFluidIntervalKm,
            brakeFluidStartOdoKm = brakeFluidStartOdoKm,
            osagoExpiryEpochDay = osagoExpiryEpochDay
        )
    }

    fun sanitizeEngineSeconds(sec: Long): Long =
        sec.coerceIn(0L, MaintenanceConfig.MAX_ENGINE_SECONDS)

    fun computeStatus(
        config: MaintenanceConfig,
        gpsAccumulatedKm: Double,
        totalEngineSeconds: Long
    ): MaintenanceStatus {
        val safeCfg = sanitizeConfig(config)
        val safeGpsKm = sanitizeKm(gpsAccumulatedKm)
        val safeEngineSec = sanitizeEngineSeconds(totalEngineSeconds)

        val totalOdoKm = (safeCfg.odometerBaseKm + safeGpsKm)
            .coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val doneKm = (totalOdoKm - safeCfg.serviceStartOdoKm).coerceAtLeast(0.0)
        val remainingKm = safeCfg.serviceIntervalKm - doneKm

        val doneHours = ((safeEngineSec - safeCfg.serviceStartEngineSec).coerceAtLeast(0L)) / 3600.0
        val remainingHours = safeCfg.serviceIntervalHours - doneHours

        val kmFrac = (doneKm / safeCfg.serviceIntervalKm.toDouble()).coerceIn(0.0, 1.0)
        val hoursFrac = (doneHours / safeCfg.serviceIntervalHours.toDouble()).coerceIn(0.0, 1.0)
        val progress = maxOf(kmFrac, hoursFrac).toFloat().coerceIn(0f, 1f)

        val alert = when {
            doneKm >= safeCfg.serviceIntervalKm || doneHours >= safeCfg.serviceIntervalHours ->
                ServiceAlertLevel.OVERDUE
            remainingKm <= MaintenanceConfig.WARNING_REMAINING_KM ||
                remainingHours <= MaintenanceConfig.WARNING_REMAINING_HOURS ->
                ServiceAlertLevel.WARNING
            else -> ServiceAlertLevel.OK
        }

        return MaintenanceStatus(
            totalOdometerKm = totalOdoKm,
            serviceDoneKm = doneKm,
            serviceRemainingKm = remainingKm,
            serviceIntervalKm = safeCfg.serviceIntervalKm,
            serviceDoneHours = doneHours,
            serviceRemainingHours = remainingHours,
            serviceIntervalHours = safeCfg.serviceIntervalHours,
            progressFraction = progress,
            alertLevel = alert
        )
    }

    /** Marks oil change as completed right now (resets km & moto-hours since service to 0). */
    fun markOilChanged(
        config: MaintenanceConfig,
        gpsAccumulatedKm: Double,
        totalEngineSeconds: Long
    ): MaintenanceConfig {
        val safeCfg = sanitizeConfig(config)
        val totalOdoKm = (safeCfg.odometerBaseKm + sanitizeKm(gpsAccumulatedKm))
            .coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        return safeCfg.copy(
            serviceStartOdoKm = totalOdoKm,
            serviceStartEngineSec = sanitizeEngineSeconds(totalEngineSeconds)
        )
    }

    /**
     * Adjusts displayed dashboard odometer (e.g. syncing 142,500 km from the Lacetti cluster)
     * while preserving the exact distance already driven since all 4 tracked services (Oil,
     * ГРМ, Spark Plugs/Filters, Brake Fluid) — even when `odometerBaseKm` clamps at `0.0` or
     * `MAX_ODOMETER_KM`.
     */
    fun withDisplayedOdometerKm(
        config: MaintenanceConfig,
        gpsAccumulatedKm: Double,
        desiredDisplayedOdoKm: Double
    ): MaintenanceConfig {
        val safeCfg = sanitizeConfig(config)
        if (!desiredDisplayedOdoKm.isFinite()) return safeCfg
        val safeGpsKm = sanitizeKm(gpsAccumulatedKm)
        val currentTotalOdo = (safeCfg.odometerBaseKm + safeGpsKm)
            .coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val targetTotalOdo = sanitizeKm(desiredDisplayedOdoKm)
        val requestedDelta = targetTotalOdo - currentTotalOdo
        val newBase = (safeCfg.odometerBaseKm + requestedDelta).coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val actualDelta = newBase - safeCfg.odometerBaseKm
        val newTotal = (newBase + safeGpsKm).coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        return safeCfg.copy(
            odometerBaseKm = newBase,
            serviceStartOdoKm = (safeCfg.serviceStartOdoKm + actualDelta).coerceIn(0.0, newTotal),
            grmStartOdoKm = (safeCfg.grmStartOdoKm + actualDelta).coerceIn(0.0, newTotal),
            plugsStartOdoKm = (safeCfg.plugsStartOdoKm + actualDelta).coerceIn(0.0, newTotal),
            brakeFluidStartOdoKm = (safeCfg.brakeFluidStartOdoKm + actualDelta).coerceIn(0.0, newTotal)
        )
    }

    /**
     * Adjusts how many km were already driven since the last oil change (e.g. oil was changed
     * 1,500 km ago before installing the launcher) without distorting extended service items.
     */
    fun withServiceDoneKm(
        config: MaintenanceConfig,
        gpsAccumulatedKm: Double,
        alreadyDrivenKm: Double
    ): MaintenanceConfig {
        val safeCfg = sanitizeConfig(config)
        if (!alreadyDrivenKm.isFinite()) return safeCfg
        val safeGpsKm = sanitizeKm(gpsAccumulatedKm)
        val totalOdo = (safeCfg.odometerBaseKm + safeGpsKm)
            .coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val clampedDone = sanitizeKm(alreadyDrivenKm).coerceAtMost(MaintenanceConfig.MAX_INTERVAL_KM.toDouble())
        val newBase = if (totalOdo < clampedDone) {
            (clampedDone - safeGpsKm).coerceAtLeast(0.0)
        } else {
            safeCfg.odometerBaseKm
        }
        val baseDelta = newBase - safeCfg.odometerBaseKm
        val adjustedTotal = (newBase + safeGpsKm)
            .coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val newStart = (adjustedTotal - clampedDone).coerceAtLeast(0.0)
        return safeCfg.copy(
            odometerBaseKm = newBase,
            serviceStartOdoKm = newStart,
            grmStartOdoKm = if (baseDelta > 0.0) {
                (safeCfg.grmStartOdoKm + baseDelta).coerceIn(0.0, adjustedTotal)
            } else {
                safeCfg.grmStartOdoKm
            },
            plugsStartOdoKm = if (baseDelta > 0.0) {
                (safeCfg.plugsStartOdoKm + baseDelta).coerceIn(0.0, adjustedTotal)
            } else {
                safeCfg.plugsStartOdoKm
            },
            brakeFluidStartOdoKm = if (baseDelta > 0.0) {
                (safeCfg.brakeFluidStartOdoKm + baseDelta).coerceIn(0.0, adjustedTotal)
            } else {
                safeCfg.brakeFluidStartOdoKm
            }
        )
    }

    fun formatKmInteger(km: Double): String {
        val whole = if (km.isFinite() && km >= 0.0) {
            km.coerceAtMost(MaintenanceConfig.MAX_ODOMETER_KM * 10.0).roundToLong()
        } else {
            0L
        }
        val digits = whole.toString()
        if (digits.length <= 3) return digits
        val sb = StringBuilder(digits.length + 2)
        val rem = digits.length % 3
        for (i in digits.indices) {
            if (i > 0 && (i - rem) % 3 == 0) sb.append(' ')
            sb.append(digits[i])
        }
        return sb.toString()
    }

    private fun sanitizeKm(km: Double): Double =
        if (km.isFinite()) km.coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM) else 0.0
}
