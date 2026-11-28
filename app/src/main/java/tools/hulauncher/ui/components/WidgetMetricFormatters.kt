package tools.hulauncher.ui.components

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import tools.hulauncher.domain.CoolantThermalZone
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.LacettiPalette
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Immutable
internal data class TripDisplay(
    val distTenths: Int,
    val totalMinutes: Int,
    val avgInt: Int,
    val maxInt: Int,
    val lifetimeGpsTenthsKm: Int,
    val lifetimeEngineMins: Int
)

internal fun TelemetryState.toTripDisplay(): TripDisplay {
    val t = trip
    return TripDisplay(
        distTenths = (t.distanceKm * 10.0).safeNonNegRoundToInt(),
        totalMinutes = (t.elapsedMs / 60_000L).toInt().coerceAtLeast(0),
        avgInt = t.avgSpeedKmh.safeNonNegRoundToInt(),
        maxInt = t.maxSpeedKmh.safeNonNegRoundToInt(),
        lifetimeGpsTenthsKm = (lifetimeGpsKm * 10.0).safeNonNegRoundToInt(),
        lifetimeEngineMins = (lifetimeEngineSec / 60L)
            .coerceIn(0L, Int.MAX_VALUE.toLong())
            .toInt()
    )
}

@Immutable
internal data class ObdTileFormat(
    val label: String,
    val tag: String?,
    val tagColor: Color,
    val value: String,
    val compactValue: String,
    val valueColor: Color,
    val barFraction: Float? = null,
    val barColor: Color = Color.Unspecified,
    val isAlerting: Boolean = false,
    val hasReading: Boolean = false
)

@Immutable
internal data class TripCellFormat(
    val label: String,
    val value: String,
    val valueColor: Color,
    val compactValue: String = value
)

/**
 * Pure zero-FBO metric formatter for `ObdGaugesWidget` tiles (all 15 [ObdMetricKind] metrics)
 * and `TripComputerWidget`'s 2-slot live OBD strip. Surfaces `"Н/Д"` / `"Нет в ЭБУ"` when a
 * demanded Mode 01 PID is soft-disabled in [ObdLiveState.unsupportedPids].
 */
internal fun formatObdMetric(
    kind: ObdMetricKind,
    obd: ObdLiveState,
    telemetry: TelemetryState?,
    maintenanceConfig: MaintenanceConfig,
    palette: LacettiPalette
): ObdTileFormat {
    if (kind.requiresObd) {
        if (!obd.hasLiveReadings) {
            return ObdTileFormat(kind.shortRu, null, palette.textSecondary, "—", "—", palette.textMuted)
        }
        val reqPid = kind.requiredPid
        if (reqPid != null && reqPid in obd.unsupportedPids) {
            return ObdTileFormat(kind.shortRu, "Нет в ЭБУ", palette.textSecondary, "Н/Д", "Н/Д", palette.textSecondary)
        }
    }
    return when (kind) {
        ObdMetricKind.COOLANT_TEMP -> formatCoolantMetric(obd, palette)
        ObdMetricKind.BATTERY_VOLTS -> formatBatteryMetric(obd, palette)
        ObdMetricKind.ENGINE_RPM -> formatRpmMetric(obd, palette)
        ObdMetricKind.OBD_SPEED -> {
            val spd = obd.speedKmh
            ObdTileFormat(
                kind.shortRu, null, palette.textSecondary,
                spd?.let { "$it км/ч" } ?: "—", spd?.toString() ?: "—",
                if (spd != null) palette.textHero else palette.textMuted,
                spd?.let { (it / 180f).coerceIn(0.03f, 1f) }, palette.accent, hasReading = spd != null
            )
        }
        ObdMetricKind.INTAKE_TEMP -> {
            val iat = obd.intakeTempC
            val txt = obd.intakeText ?: "—"
            val color = when {
                iat == null -> palette.textMuted
                iat >= 55 -> palette.warning
                iat < 0 -> palette.cold
                else -> palette.textHero
            }
            ObdTileFormat(kind.shortRu, null, palette.textSecondary, txt, txt, color, hasReading = iat != null)
        }
        ObdMetricKind.ENGINE_LOAD -> {
            val load = obd.engineLoadPct
            val txt = load?.let { "$it%" } ?: "—"
            val barColor = when {
                load == null -> palette.accent
                load >= 85 -> palette.danger
                load >= 65 -> palette.warning
                else -> palette.accent
            }
            ObdTileFormat(
                kind.shortRu, null, palette.textSecondary, txt, txt,
                if (load != null) palette.textHero else palette.textMuted,
                load?.let { (it / 100f).coerceIn(0.03f, 1f) }, barColor, hasReading = load != null
            )
        }
        ObdMetricKind.THROTTLE_POS -> {
            val thr = obd.throttlePct
            val txt = thr?.let { "$it%" } ?: "—"
            ObdTileFormat(
                kind.shortRu, null, palette.textSecondary, txt, txt,
                if (thr != null) palette.textHero else palette.textMuted,
                thr?.let { (it / 100f).coerceIn(0.03f, 1f) },
                if (thr != null && thr >= 80) palette.warning else palette.accentSecondary,
                hasReading = thr != null
            )
        }
        ObdMetricKind.INTAKE_MAP -> {
            val map = obd.intakeMapKpa
            val tag = when {
                map == null -> null
                map <= 38 -> "ХХ"
                map >= 90 -> "Полн."
                else -> null
            }
            ObdTileFormat(
                kind.shortRu, tag, palette.textSecondary,
                map?.let { "$it кПа" } ?: "—", map?.toString() ?: "—",
                if (map != null) palette.textHero else palette.textMuted,
                map?.let { (it / 120f).coerceIn(0.04f, 1f) }, palette.accent, hasReading = map != null
            )
        }
        ObdMetricKind.TIMING_ADVANCE -> {
            val deg = obd.timingAdvanceDeg?.takeIf { it.isFinite() }
            val txt = deg?.let { formatSignedTenths(it, "°") } ?: "—"
            val color = if (deg == null) palette.textMuted else if (deg < -5.0) palette.warning else palette.textHero
            ObdTileFormat(kind.shortRu, null, palette.textSecondary, txt, txt, color, hasReading = deg != null)
        }
        ObdMetricKind.SHORT_FUEL_TRIM -> {
            val stft = obd.shortFuelTrimPct?.takeIf { it.isFinite() }
            val txt = stft?.let { formatSignedTenths(it, "%") } ?: "—"
            val mag = stft?.let { abs(it) }
            val color = when {
                mag == null -> palette.textMuted
                mag >= 15.0 -> palette.danger
                mag >= 8.0 -> palette.warning
                else -> palette.success
            }
            val tag = when {
                mag == null -> null
                mag >= 15.0 -> "Откл."
                mag >= 8.0 -> "Вним."
                else -> "Норма"
            }
            ObdTileFormat(kind.shortRu, tag, color, txt, txt, color, hasReading = stft != null)
        }
        ObdMetricKind.OBD_DIST_DTC -> {
            val km = obd.distSinceDtcKm
            val num = km?.let { MaintenanceTracker.formatKmInteger(it.toDouble()) }
            ObdTileFormat(
                kind.shortRu, if (km != null) "DTC" else null, palette.textSecondary,
                num?.let { "$it км" } ?: "—", num ?: "—",
                if (km != null) palette.textHero else palette.textMuted, hasReading = km != null
            )
        }
        ObdMetricKind.DTC_STATUS -> {
            val mil = obd.milOn
            val dtc = obd.dtcCount
            val hasVal = mil != null || dtc != null
            val fault = mil == true || (dtc ?: 0) > 0
            val txt = when {
                !hasVal -> "—"
                fault && (dtc ?: 0) > 0 -> "CHECK: $dtc"
                fault -> "CHECK"
                else -> "OK (0)"
            }
            val color = if (!hasVal) palette.textMuted else if (fault) palette.danger else palette.success
            ObdTileFormat(
                kind.shortRu, if (!hasVal) null else if (fault) "Ошибки" else "Чисто", color, txt,
                if (!hasVal) "—" else if (fault && (dtc ?: 0) > 0) "CHK:$dtc" else if (fault) "CHECK" else "OK",
                color, isAlerting = fault, hasReading = hasVal
            )
        }
        ObdMetricKind.GPS_ODOMETER -> {
            val status = MaintenanceTracker.computeStatus(
                maintenanceConfig, telemetry?.lifetimeGpsKm ?: 0.0, telemetry?.lifetimeEngineSec ?: 0L
            )
            val num = MaintenanceTracker.formatKmInteger(status.totalOdometerKm)
            ObdTileFormat(kind.shortRu, "GPS", palette.textSecondary, "$num км", num, palette.textHero, hasReading = true)
        }
        ObdMetricKind.OIL_REMAINING -> {
            val status = MaintenanceTracker.computeStatus(
                maintenanceConfig, telemetry?.lifetimeGpsKm ?: 0.0, telemetry?.lifetimeEngineSec ?: 0L
            )
            val num = if (status.serviceRemainingKm <= 0.0) "ТО!" else MaintenanceTracker.formatKmInteger(status.serviceRemainingKm)
            val txt = if (status.serviceRemainingKm <= 0.0) "ТО!" else "$num км"
            val color = serviceAlertColor(status.alertLevel, palette)
            val tag = when (status.alertLevel) {
                ServiceAlertLevel.OVERDUE -> "Проср."
                ServiceAlertLevel.WARNING -> "Скоро"
                ServiceAlertLevel.OK -> "Масло"
            }
            ObdTileFormat(
                kind.shortRu, tag, if (status.alertLevel == ServiceAlertLevel.OK) palette.textSecondary else color,
                txt, num, color, status.progressFraction.coerceIn(0.03f, 1f),
                if (status.alertLevel == ServiceAlertLevel.OK) palette.accent else color,
                isAlerting = status.alertLevel == ServiceAlertLevel.OVERDUE, hasReading = true
            )
        }
        ObdMetricKind.TRIP_DISTANCE -> {
            val tenths = ((telemetry?.trip?.distanceKm ?: 0.0) * 10.0).safeNonNegRoundToInt()
            val num = "${tenths / 10}.${tenths % 10}"
            ObdTileFormat(kind.shortRu, "GPS", palette.textSecondary, "$num км", num, palette.textHero, hasReading = true)
        }
    }
}

/** Pure formatter for all 11 [TripCellKind] options rendered inside `TripComputerWidget`. */
internal fun formatTripCell(
    kind: TripCellKind,
    display: TripDisplay,
    maintenanceConfig: MaintenanceConfig,
    obd: ObdLiveState?,
    palette: LacettiPalette,
    ultraNarrow: Boolean
): TripCellFormat {
    val liveObd = obd?.takeIf { it.hasLiveReadings }
    return when (kind) {
        TripCellKind.TRIP_DISTANCE -> {
            val num = "${display.distTenths / 10}.${display.distTenths % 10}"
            TripCellFormat("Пробег", "$num км", palette.textHero, num)
        }
        TripCellKind.TRIP_TIME -> {
            val h = display.totalMinutes / 60
            val m = display.totalMinutes % 60
            TripCellFormat("Время", "${if (h < 10) "0" else ""}$h:${if (m < 10) "0" else ""}$m", palette.textHero)
        }
        TripCellKind.AVG_MAX_SPEED -> TripCellFormat(
            "Ср/Макс",
            if (ultraNarrow) "${display.avgInt}/${display.maxInt} км/ч" else "${display.avgInt}/${display.maxInt}",
            palette.textHero,
            "${display.avgInt}/${display.maxInt}"
        )
        TripCellKind.ODOMETER -> {
            val status = MaintenanceTracker.computeStatus(
                maintenanceConfig, display.lifetimeGpsTenthsKm / 10.0, display.lifetimeEngineMins * 60L
            )
            val num = MaintenanceTracker.formatKmInteger(status.totalOdometerKm)
            TripCellFormat("Одометр", "$num км", palette.textHero, num)
        }
        TripCellKind.OIL_REMAINING -> {
            val status = MaintenanceTracker.computeStatus(
                maintenanceConfig, display.lifetimeGpsTenthsKm / 10.0, display.lifetimeEngineMins * 60L
            )
            val num = if (status.serviceRemainingKm <= 0.0) "ТО!" else MaintenanceTracker.formatKmInteger(status.serviceRemainingKm)
            val txt = if (status.serviceRemainingKm <= 0.0) "ТО!" else "$num км"
            TripCellFormat("До ТО", txt, serviceAlertColor(status.alertLevel, palette), num)
        }
        TripCellKind.MOTO_HOURS -> TripCellFormat("Моточасы", "${display.lifetimeEngineMins / 60} ч", palette.textHero)
        TripCellKind.COOLANT_TEMP -> {
            val temp = liveObd?.coolantTempC
            val color = if (temp == null) palette.textMuted else coolantMetricColor(EngineThermalMonitor.classifyCoolant(temp), palette)
            TripCellFormat("ОЖ", liveObd?.coolantText ?: "—", color)
        }
        TripCellKind.BATTERY_VOLTS -> {
            val txt = liveObd?.batteryText
            val color = when {
                txt == null -> palette.textMuted
                liveObd.isBatteryAlerting -> palette.danger
                liveObd.isEngineRunning -> palette.success
                else -> palette.textHero
            }
            TripCellFormat("АКБ", txt ?: "—", color)
        }
        TripCellKind.ENGINE_RPM -> {
            val unsupported = liveObd != null && ObdPid.ENGINE_RPM in liveObd.unsupportedPids
            val rpm = liveObd?.rpm
            val txt = if (unsupported) "Н/Д" else liveObd?.rpmText ?: "—"
            val color = when {
                unsupported -> palette.textSecondary
                rpm != null -> palette.textHero
                else -> palette.textMuted
            }
            TripCellFormat("Обороты", txt, color, if (unsupported) "Н/Д" else rpm?.toString() ?: "—")
        }
        TripCellKind.OBD_SPEED -> {
            val unsupported = liveObd != null && ObdPid.VEHICLE_SPEED in liveObd.unsupportedPids
            val spd = liveObd?.speedKmh
            val txt = if (unsupported) "Н/Д" else spd?.let { "$it км/ч" } ?: "—"
            val color = when {
                unsupported -> palette.textSecondary
                spd != null -> palette.textHero
                else -> palette.textMuted
            }
            TripCellFormat("OBD км/ч", txt, color, if (unsupported) "Н/Д" else spd?.toString() ?: "—")
        }
        TripCellKind.OBD_DIST_DTC -> {
            val unsupported = liveObd != null && ObdPid.DIST_SINCE_DTC in liveObd.unsupportedPids
            val km = liveObd?.distSinceDtcKm
            val num = km?.let { MaintenanceTracker.formatKmInteger(it.toDouble()) }
            val txt = if (unsupported) "Н/Д" else num?.let { "$it км" } ?: "—"
            val color = when {
                unsupported -> palette.textSecondary
                km != null -> palette.textHero
                else -> palette.textMuted
            }
            TripCellFormat("OBD км", txt, color, if (unsupported) "Н/Д" else num ?: "—")
        }
    }
}

private fun formatCoolantMetric(obd: ObdLiveState, palette: LacettiPalette): ObdTileFormat {
    val temp = obd.coolantTempC
    val zone = EngineThermalMonitor.classifyCoolant(temp)
    val textColor = if (temp == null) palette.textMuted else coolantMetricColor(zone, palette)
    val barColor = when (zone) {
        CoolantThermalZone.COLD -> palette.cold
        CoolantThermalZone.NORMAL -> palette.success
        CoolantThermalZone.WARM -> palette.warning
        CoolantThermalZone.OVERHEAT -> palette.danger
        null -> palette.accent
    }
    return ObdTileFormat(
        ObdMetricKind.COOLANT_TEMP.shortRu, zone?.labelRu, textColor,
        obd.coolantText ?: "—", temp?.let { "${it}°" } ?: "—", textColor,
        temp?.let { ((it + 20f) / 135f).coerceIn(0.05f, 1f) }, barColor, obd.isCoolantAlerting, temp != null
    )
}

private fun formatBatteryMetric(obd: ObdLiveState, palette: LacettiPalette): ObdTileFormat {
    val txt = obd.batteryText
    val color = when {
        txt == null -> palette.textMuted
        obd.isBatteryAlerting -> palette.danger
        obd.isEngineRunning -> palette.success
        else -> palette.textHero
    }
    val tag = when {
        txt == null -> null
        obd.isBatteryAlerting -> "Тревога"
        obd.isEngineRunning -> "Заряд"
        else -> "ACC"
    }
    return ObdTileFormat(
        ObdMetricKind.BATTERY_VOLTS.shortRu, tag, color, txt ?: "—", txt ?: "—", color,
        isAlerting = obd.isBatteryAlerting, hasReading = txt != null
    )
}

private fun formatRpmMetric(obd: ObdLiveState, palette: LacettiPalette): ObdTileFormat {
    val rpm = obd.rpm
    val barColor = when {
        rpm == null -> palette.accent
        rpm >= 5_500 -> palette.danger
        rpm >= 4_200 -> palette.warning
        else -> palette.accent
    }
    val txt = obd.rpmText ?: "—"
    val color = if (rpm == null) palette.textMuted else if (rpm >= 5_500) palette.danger else palette.textHero
    return ObdTileFormat(
        ObdMetricKind.ENGINE_RPM.shortRu, null, palette.textSecondary, txt, rpm?.toString() ?: "—", color,
        rpm?.let { (it / 6_500f).coerceIn(0.03f, 1f) }, barColor, hasReading = rpm != null
    )
}

private fun coolantMetricColor(zone: CoolantThermalZone?, palette: LacettiPalette): Color = when (zone) {
    CoolantThermalZone.COLD -> palette.cold
    CoolantThermalZone.WARM -> palette.warning
    CoolantThermalZone.OVERHEAT -> palette.danger
    CoolantThermalZone.NORMAL, null -> palette.textHero
}

private fun serviceAlertColor(level: ServiceAlertLevel, palette: LacettiPalette): Color = when (level) {
    ServiceAlertLevel.OVERDUE -> palette.danger
    ServiceAlertLevel.WARNING -> palette.warning
    ServiceAlertLevel.OK -> palette.textHero
}

private fun Double.safeNonNegRoundToInt(): Int =
    if (isFinite()) roundToInt().coerceAtLeast(0) else 0

private fun formatSignedTenths(value: Double, suffix: String): String =
    if (abs(value) < 0.05) "0.0$suffix" else String.format(Locale.US, "%+.1f%s", value, suffix)
