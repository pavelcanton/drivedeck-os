package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.time.LocalDate
import java.util.Locale

enum class MaintenanceItemKind(
    val titleRu: String,
    val shortRu: String,
    val defaultIntervalKm: Int,
    val minIntervalKm: Int,
    val maxIntervalKm: Int,
    val warningRemainingKm: Double,
    val presetIntervalsKm: List<Int>
) {
    OIL(
        titleRu = "Масло двигателя",
        shortRu = "Масло",
        defaultIntervalKm = MaintenanceConfig.DEFAULT_INTERVAL_KM,
        minIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM,
        maxIntervalKm = MaintenanceConfig.MAX_INTERVAL_KM,
        warningRemainingKm = MaintenanceConfig.WARNING_REMAINING_KM,
        presetIntervalsKm = MaintenanceConfig.INTERVAL_KM_OPTIONS
    ),
    GRM(
        titleRu = "Ремень ГРМ",
        shortRu = "ГРМ",
        defaultIntervalKm = MaintenanceConfig.DEFAULT_GRM_INTERVAL_KM,
        minIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM,
        maxIntervalKm = MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM,
        warningRemainingKm = 3_000.0,
        presetIntervalsKm = MaintenanceConfig.GRM_INTERVAL_KM_OPTIONS
    ),
    PLUGS_FILTERS(
        titleRu = "Свечи / Фильтры",
        shortRu = "Свечи",
        defaultIntervalKm = MaintenanceConfig.DEFAULT_PLUGS_INTERVAL_KM,
        minIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM,
        maxIntervalKm = MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM,
        warningRemainingKm = 2_000.0,
        presetIntervalsKm = MaintenanceConfig.PLUGS_INTERVAL_KM_OPTIONS
    ),
    BRAKE_FLUID(
        titleRu = "Тормозная жидкость",
        shortRu = "Торм.жидк.",
        defaultIntervalKm = MaintenanceConfig.DEFAULT_BRAKE_FLUID_INTERVAL_KM,
        minIntervalKm = MaintenanceConfig.MIN_INTERVAL_KM,
        maxIntervalKm = MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM,
        warningRemainingKm = 2_000.0,
        presetIntervalsKm = MaintenanceConfig.BRAKE_FLUID_INTERVAL_KM_OPTIONS
    )
}

@Immutable
data class MaintenanceItemStatus(
    val kind: MaintenanceItemKind,
    val doneKm: Double,
    val remainingKm: Double,
    val intervalKm: Int,
    val doneHours: Double? = null,
    val remainingHours: Double? = null,
    val intervalHours: Int? = null,
    val progressFraction: Float,
    val alertLevel: ServiceAlertLevel
)

@Immutable
data class OsagoStatus(
    val expiryEpochDay: Long,
    val daysRemaining: Long,
    val alertLevel: ServiceAlertLevel
)

/**
 * Pure Lacetti J200 extended maintenance schedule & ОСАГО policy evaluator.
 * Complements [MaintenanceTracker] with timing belt (ГРМ), spark plugs/filters,
 * brake fluid, and calendar-validated ОСАГО expiry tracking.
 */
object ServiceSchedule {
    const val OSAGO_WARNING_DAYS = 30L
    const val MIN_DATE_YEAR = 2020
    const val MAX_DATE_YEAR = 2099

    fun computeItems(
        config: MaintenanceConfig,
        gpsAccumulatedKm: Double,
        totalEngineSeconds: Long
    ): List<MaintenanceItemStatus> {
        val safeCfg = MaintenanceTracker.sanitizeConfig(config)
        val safeGpsKm = sanitizeKm(gpsAccumulatedKm)
        val totalOdoKm = (safeCfg.odometerBaseKm + safeGpsKm)
            .coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val oil = MaintenanceTracker.computeStatus(safeCfg, safeGpsKm, totalEngineSeconds)

        return listOf(
            MaintenanceItemStatus(
                kind = MaintenanceItemKind.OIL,
                doneKm = oil.serviceDoneKm,
                remainingKm = oil.serviceRemainingKm,
                intervalKm = oil.serviceIntervalKm,
                doneHours = oil.serviceDoneHours,
                remainingHours = oil.serviceRemainingHours,
                intervalHours = oil.serviceIntervalHours,
                progressFraction = oil.progressFraction,
                alertLevel = oil.alertLevel
            ),
            computeDistanceItem(
                kind = MaintenanceItemKind.GRM,
                totalOdoKm = totalOdoKm,
                startOdoKm = safeCfg.grmStartOdoKm,
                intervalKm = safeCfg.grmIntervalKm
            ),
            computeDistanceItem(
                kind = MaintenanceItemKind.PLUGS_FILTERS,
                totalOdoKm = totalOdoKm,
                startOdoKm = safeCfg.plugsStartOdoKm,
                intervalKm = safeCfg.plugsIntervalKm
            ),
            computeDistanceItem(
                kind = MaintenanceItemKind.BRAKE_FLUID,
                totalOdoKm = totalOdoKm,
                startOdoKm = safeCfg.brakeFluidStartOdoKm,
                intervalKm = safeCfg.brakeFluidIntervalKm
            )
        )
    }

    /** Marks the given maintenance [kind] as completed at the current odometer (and engine hours for Oil). */
    fun markItemDone(
        config: MaintenanceConfig,
        kind: MaintenanceItemKind,
        gpsAccumulatedKm: Double,
        totalEngineSeconds: Long
    ): MaintenanceConfig {
        if (kind == MaintenanceItemKind.OIL) {
            return MaintenanceTracker.markOilChanged(config, gpsAccumulatedKm, totalEngineSeconds)
        }
        val safeCfg = MaintenanceTracker.sanitizeConfig(config)
        val totalOdoKm = (safeCfg.odometerBaseKm + sanitizeKm(gpsAccumulatedKm))
            .coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        return when (kind) {
            MaintenanceItemKind.OIL -> safeCfg
            MaintenanceItemKind.GRM -> safeCfg.copy(grmStartOdoKm = totalOdoKm)
            MaintenanceItemKind.PLUGS_FILTERS -> safeCfg.copy(plugsStartOdoKm = totalOdoKm)
            MaintenanceItemKind.BRAKE_FLUID -> safeCfg.copy(brakeFluidStartOdoKm = totalOdoKm)
        }
    }

    /** Sets how many km were already driven since the last [kind] replacement without distorting other items. */
    fun withItemDoneKm(
        config: MaintenanceConfig,
        kind: MaintenanceItemKind,
        gpsAccumulatedKm: Double,
        alreadyDrivenKm: Double
    ): MaintenanceConfig {
        if (kind == MaintenanceItemKind.OIL) {
            return MaintenanceTracker.withServiceDoneKm(config, gpsAccumulatedKm, alreadyDrivenKm)
        }
        val safeCfg = MaintenanceTracker.sanitizeConfig(config)
        if (!alreadyDrivenKm.isFinite()) return safeCfg
        val safeGpsKm = sanitizeKm(gpsAccumulatedKm)
        val totalOdo = (safeCfg.odometerBaseKm + safeGpsKm)
            .coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val clampedDone = sanitizeKm(alreadyDrivenKm).coerceAtMost(kind.maxIntervalKm.toDouble())
        val newBase = if (totalOdo < clampedDone) {
            (clampedDone - safeGpsKm).coerceAtLeast(0.0)
        } else {
            safeCfg.odometerBaseKm
        }
        val baseDelta = newBase - safeCfg.odometerBaseKm
        val adjustedTotal = (newBase + safeGpsKm).coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM)
        val newStart = (adjustedTotal - clampedDone).coerceAtLeast(0.0)
        val shifted = if (baseDelta > 0.0) {
            safeCfg.copy(
                odometerBaseKm = newBase,
                serviceStartOdoKm = (safeCfg.serviceStartOdoKm + baseDelta).coerceIn(0.0, adjustedTotal),
                grmStartOdoKm = (safeCfg.grmStartOdoKm + baseDelta).coerceIn(0.0, adjustedTotal),
                plugsStartOdoKm = (safeCfg.plugsStartOdoKm + baseDelta).coerceIn(0.0, adjustedTotal),
                brakeFluidStartOdoKm = (safeCfg.brakeFluidStartOdoKm + baseDelta).coerceIn(0.0, adjustedTotal)
            )
        } else {
            safeCfg
        }
        return when (kind) {
            MaintenanceItemKind.OIL -> shifted
            MaintenanceItemKind.GRM -> shifted.copy(grmStartOdoKm = newStart)
            MaintenanceItemKind.PLUGS_FILTERS -> shifted.copy(plugsStartOdoKm = newStart)
            MaintenanceItemKind.BRAKE_FLUID -> shifted.copy(brakeFluidStartOdoKm = newStart)
        }
    }

    /** Updates the replacement interval (km) for [kind], clamped to that item's valid bounds. */
    fun withItemIntervalKm(
        config: MaintenanceConfig,
        kind: MaintenanceItemKind,
        intervalKm: Int
    ): MaintenanceConfig {
        val safeCfg = MaintenanceTracker.sanitizeConfig(config)
        val clamped = intervalKm.coerceIn(kind.minIntervalKm, kind.maxIntervalKm)
        return when (kind) {
            MaintenanceItemKind.OIL -> safeCfg.copy(serviceIntervalKm = clamped)
            MaintenanceItemKind.GRM -> safeCfg.copy(grmIntervalKm = clamped)
            MaintenanceItemKind.PLUGS_FILTERS -> safeCfg.copy(plugsIntervalKm = clamped)
            MaintenanceItemKind.BRAKE_FLUID -> safeCfg.copy(brakeFluidIntervalKm = clamped)
        }
    }

    /**
     * Evaluates ОСАГО policy status against [todayEpochDay], returning `null` when no valid
     * expiry date is configured (`0L` or out-of-range).
     */
    fun evaluateOsago(
        expiryEpochDay: Long,
        todayEpochDay: Long = LocalDate.now().toEpochDay()
    ): OsagoStatus? {
        if (expiryEpochDay !in MaintenanceConfig.MIN_OSAGO_EPOCH_DAY..MaintenanceConfig.MAX_OSAGO_EPOCH_DAY) {
            return null
        }
        val daysRemaining = if (todayEpochDay < expiryEpochDay - Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            expiryEpochDay - todayEpochDay
        }
        val alert = when {
            daysRemaining <= 0L -> ServiceAlertLevel.OVERDUE
            daysRemaining <= OSAGO_WARNING_DAYS -> ServiceAlertLevel.WARNING
            else -> ServiceAlertLevel.OK
        }
        return OsagoStatus(
            expiryEpochDay = expiryEpochDay,
            daysRemaining = daysRemaining,
            alertLevel = alert
        )
    }

    /**
     * Parses a strict 8-digit `DDMMYYYY` keypad input into a real calendar epoch day (`2020..2099`),
     * rejecting invalid calendar dates such as `29.02.2025` or `31.04.2026`.
     */
    fun parseDateDigitsToEpochDay(digits: String): Long? {
        if (digits.length != 8) return null
        for (ch in digits) {
            if (ch !in '0'..'9') return null
        }
        val day = digits.substring(0, 2).toInt()
        val month = digits.substring(2, 4).toInt()
        val year = digits.substring(4, 8).toInt()
        if (year !in MIN_DATE_YEAR..MAX_DATE_YEAR || month !in 1..12 || day !in 1..31) {
            return null
        }
        return runCatching { LocalDate.of(year, month, day).toEpochDay() }.getOrNull()
    }

    /** Formats a valid epoch day as `DD.MM.YYYY`, or empty string if unset/out of range. */
    fun formatEpochDayRu(epochDay: Long): String {
        if (epochDay !in MaintenanceConfig.MIN_OSAGO_EPOCH_DAY..MaintenanceConfig.MAX_OSAGO_EPOCH_DAY) {
            return ""
        }
        val date = LocalDate.ofEpochDay(epochDay)
        return String.format(Locale.US, "%02d.%02d.%04d", date.dayOfMonth, date.monthValue, date.year)
    }

    private fun computeDistanceItem(
        kind: MaintenanceItemKind,
        totalOdoKm: Double,
        startOdoKm: Double,
        intervalKm: Int
    ): MaintenanceItemStatus {
        val doneKm = (totalOdoKm - startOdoKm).coerceAtLeast(0.0)
        val remainingKm = intervalKm - doneKm
        val progress = (doneKm / intervalKm.toDouble()).toFloat().coerceIn(0f, 1f)
        val warnThresholdKm = minOf(kind.warningRemainingKm, intervalKm * 0.25)
        val alert = when {
            doneKm >= intervalKm -> ServiceAlertLevel.OVERDUE
            remainingKm <= warnThresholdKm -> ServiceAlertLevel.WARNING
            else -> ServiceAlertLevel.OK
        }
        return MaintenanceItemStatus(
            kind = kind,
            doneKm = doneKm,
            remainingKm = remainingKm,
            intervalKm = intervalKm,
            progressFraction = progress,
            alertLevel = alert
        )
    }

    private fun sanitizeKm(km: Double): Double =
        if (km.isFinite()) km.coerceIn(0.0, MaintenanceConfig.MAX_ODOMETER_KM) else 0.0
}
