package tools.hulauncher.ui.components

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.CoolantThermalZone
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.LacettiPalette
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Immutable
internal data class TripDisplay(
    val distTenths: Int,
    val totalMinutes: Int,
    val avgInt: Int,
    val maxInt: Int,
    val lifetimeGpsTenthsKm: Int,
    val lifetimeEngineMins: Int,
    val activeLeg: TripLegId = TripLegId.TRIP_A
)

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
 * Narrow projected slice of [ObdLiveState] restricted strictly to the metrics demanded by `slots`
 * (plus optional header fields), isolating slow/hybrid OBD widgets from unrelated 1–3 Hz PID churn.
 */
@Immutable
internal data class ObdMetricsSlice(
    val enabled: Boolean = false,
    val status: ObdConnectionStatus = ObdConnectionStatus.DISABLED,
    val deviceName: String = "",
    val hasLiveReadings: Boolean = false,
    val isAlerting: Boolean = false,
    val isBatteryAlerting: Boolean = false,
    val isEngineRunning: Boolean = false,
    val milOn: Boolean? = null,
    val dtcCount: Int? = null,
    val coolantTempC: Int? = null,
    val batteryTenths: Int? = null,
    val rpm: Int? = null,
    val speedKmh: Int? = null,
    val intakeTempC: Int? = null,
    val engineLoadPct: Int? = null,
    val throttlePct: Int? = null,
    val intakeMapKpa: Int? = null,
    val timingTenths: Int? = null,
    val stftTenths: Int? = null,
    val distSinceDtcKm: Int? = null,
    val unsupportedPids: Set<ObdPid> = emptySet(),
    val diagReason: ObdDiagReason = ObdDiagReason.NONE,
    val lastGattStatus: Int = 0
) {
    internal fun toProjectedObdState(): ObdLiveState = ObdLiveState(
        enabled = enabled,
        status = status,
        deviceName = deviceName,
        coolantTempC = coolantTempC,
        batteryVolts = batteryTenths?.let { it / 10.0 },
        rpm = rpm,
        intakeTempC = intakeTempC,
        milOn = milOn,
        dtcCount = dtcCount,
        speedKmh = speedKmh,
        engineLoadPct = engineLoadPct,
        throttlePct = throttlePct,
        intakeMapKpa = intakeMapKpa,
        timingAdvanceDeg = timingTenths?.let { it / 10.0 },
        shortFuelTrimPct = stftTenths?.let { it / 10.0 },
        distSinceDtcKm = distSinceDtcKm,
        unsupportedPids = unsupportedPids,
        diagReason = diagReason,
        lastGattStatus = lastGattStatus
    )
}

@Immutable
internal data class SpeedoDisplay(
    val gpsSpeedInt: Int,
    val compass: String,
    val satellitesVisible: Int,
    val satellitesUsed: Int,
    val hasFix: Boolean,
    val tripDistTenths: Int = 0,
    val tripMins: Int = 0,
    val lifetimeGpsTenthsKm: Int = 0,
    val lifetimeEngineMins: Int = 0
)

@Immutable
internal data class SpeedoObdSlice(
    val hasLive: Boolean = false,
    val speedKmh: Int? = null,
    val coolantTempC: Int? = null,
    val batteryTenths: Int? = null,
    val rpm: Int? = null,
    val distSinceDtcKm: Int? = null,
    val isCoolantAlerting: Boolean = false,
    val isBatteryAlerting: Boolean = false,
    val distUnsupported: Boolean = false,
    val rpmUnsupported: Boolean = false
)

internal object ObdMetricFormatter {
    fun safeScaledTenths(value: Double?, maxAbsUnits: Double = 999.9): Int? {
        if (value == null || !value.isFinite() || !maxAbsUnits.isFinite() || maxAbsUnits < 0.0 || abs(value) > maxAbsUnits) {
            return null
        }
        val scaled = value * 10.0
        if (!scaled.isFinite() || scaled < Int.MIN_VALUE.toDouble() || scaled > Int.MAX_VALUE.toDouble()) {
            return null
        }
        val rounded = scaled.roundToLong()
        return if (rounded in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) rounded.toInt() else null
    }

    fun projectSlice(
        obd: ObdLiveState,
        slots: List<ObdMetricKind>,
        includeHeader: Boolean = true
    ): ObdMetricsSlice {
        val hasCoolant = ObdMetricKind.COOLANT_TEMP in slots
        val hasBattery = ObdMetricKind.BATTERY_VOLTS in slots
        val hasRpm = ObdMetricKind.ENGINE_RPM in slots
        val hasSpeed = ObdMetricKind.OBD_SPEED in slots
        val hasIntake = ObdMetricKind.INTAKE_TEMP in slots
        val hasLoad = ObdMetricKind.ENGINE_LOAD in slots
        val hasThrottle = ObdMetricKind.THROTTLE_POS in slots
        val hasMap = ObdMetricKind.INTAKE_MAP in slots
        val hasTiming = ObdMetricKind.TIMING_ADVANCE in slots
        val hasStft = ObdMetricKind.SHORT_FUEL_TRIM in slots
        val hasDist = ObdMetricKind.OBD_DIST_DTC in slots
        val hasDtc = includeHeader || ObdMetricKind.DTC_STATUS in slots
        val relevantUnsup = if (obd.unsupportedPids.isEmpty()) {
            emptySet()
        } else {
            val demanded = slots.mapNotNull { it.requiredPid }.toSet()
            obd.unsupportedPids.intersect(demanded)
        }
        return ObdMetricsSlice(
            enabled = if (includeHeader) obd.enabled else obd.hasLiveReadings,
            status = if (includeHeader) obd.status else if (obd.hasLiveReadings) ObdConnectionStatus.CONNECTED else ObdConnectionStatus.DISABLED,
            deviceName = if (includeHeader) obd.deviceName else "",
            hasLiveReadings = obd.hasLiveReadings,
            isAlerting = obd.isAlerting,
            isBatteryAlerting = if (hasBattery) obd.isBatteryAlerting else false,
            isEngineRunning = if (hasBattery) obd.isEngineRunning else false,
            milOn = if (hasDtc) obd.milOn else null,
            dtcCount = if (hasDtc) obd.dtcCount else null,
            coolantTempC = if (hasCoolant) obd.coolantTempC else null,
            batteryTenths = if (hasBattery) safeScaledTenths(obd.batteryVolts) else null,
            rpm = if (hasRpm) obd.rpm else null,
            speedKmh = if (hasSpeed) obd.speedKmh else null,
            intakeTempC = if (hasIntake) obd.intakeTempC else null,
            engineLoadPct = if (hasLoad) obd.engineLoadPct else null,
            throttlePct = if (hasThrottle) obd.throttlePct else null,
            intakeMapKpa = if (hasMap) obd.intakeMapKpa else null,
            timingTenths = if (hasTiming) safeScaledTenths(obd.timingAdvanceDeg) else null,
            stftTenths = if (hasStft) safeScaledTenths(obd.shortFuelTrimPct) else null,
            distSinceDtcKm = if (hasDist) obd.distSinceDtcKm else null,
            unsupportedPids = relevantUnsup,
            diagReason = if (includeHeader) obd.diagReason else ObdDiagReason.NONE,
            lastGattStatus = if (includeHeader) obd.lastGattStatus else 0
        )
    }

    fun formatCompact(obd: ObdLiveState, ultraNarrow: Boolean = false): String {
        if (!obd.hasLiveReadings) return if (ultraNarrow) "OBD" else "OBD ↗"
        val core = obd.formatCompact(ultraNarrow)
        if (core.isNotEmpty()) return core
        val dtc = obd.dtcCount ?: 0
        return when {
            obd.milOn == true || dtc > 0 -> if (dtc > 0 && !ultraNarrow) "CHK:$dtc" else "CHECK"
            obd.intakeText != null -> obd.intakeText!!
            obd.speedKmh != null -> "${obd.speedKmh} км/ч"
            else -> if (ultraNarrow) "OBD" else "OBD OK"
        }
    }

    fun formatDetailed(obd: ObdLiveState): String {
        if (!obd.hasLiveReadings) return ""
        val core = obd.formatDetailed()
        if (core.isNotEmpty()) return core
        val dtc = obd.dtcCount ?: 0
        return when {
            obd.milOn == true || dtc > 0 -> if (dtc > 0) "CHECK: $dtc" else "CHECK"
            obd.intakeText != null -> "Впуск ${obd.intakeText}"
            obd.speedKmh != null -> "OBD ${obd.speedKmh} км/ч"
            else -> "OBD OK"
        }
    }

    fun resolveTeyesRailTexts(
        coolantText: String?,
        batteryText: String?,
        rpmText: String?,
        hasMil: Boolean
    ): Pair<String, String> = when {
        coolantText != null -> coolantText to (if (hasMil) "CHECK" else batteryText ?: "OBD")
        batteryText != null -> batteryText to (if (hasMil) "CHECK" else "АКБ")
        rpmText != null -> rpmText to (if (hasMil) "CHECK" else "OBD")
        hasMil -> "CHECK" to "ЭБУ"
        else -> "OBD" to "OK"
    }

    fun formatTile(
        kind: ObdMetricKind,
        obd: ObdLiveState,
        telemetry: TelemetryState?,
        maintenanceConfig: MaintenanceConfig,
        palette: LacettiPalette,
        hasLiveOverride: Boolean = obd.hasLiveReadings,
        isBatteryAlertingOverride: Boolean? = null,
        isEngineRunningOverride: Boolean? = null
    ): ObdTileFormat {
        if (kind.requiresObd) {
            if (!hasLiveOverride) {
                return ObdTileFormat(kind.shortRu, null, palette.textSecondary, "—", "—", palette.textMuted)
            }
            val reqPid = kind.requiredPid
            if (reqPid != null && reqPid in obd.unsupportedPids) {
                return ObdTileFormat(kind.shortRu, "Нет в ЭБУ", palette.textSecondary, "Н/Д", "Н/Д", palette.textSecondary)
            }
        }
        return when (kind) {
            ObdMetricKind.COOLANT_TEMP -> formatCoolantMetric(obd, palette)
            ObdMetricKind.BATTERY_VOLTS -> formatBatteryMetric(obd, palette, isBatteryAlertingOverride, isEngineRunningOverride)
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
                val fault = hasVal && (mil == true || (dtc ?: 0) > 0)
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
                val overdue = status.alertLevel == ServiceAlertLevel.OVERDUE
                val num = if (overdue) "ТО!" else MaintenanceTracker.formatKmInteger(status.serviceRemainingKm)
                val txt = if (overdue) "ТО!" else "$num км"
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
                val tenths = ((telemetry?.activeTrip?.distanceKm ?: 0.0) * 10.0).safeNonNegRoundToInt()
                val num = "${tenths / 10}.${tenths % 10}"
                ObdTileFormat(kind.shortRu, "GPS", palette.textSecondary, "$num км", num, palette.textHero, hasReading = true)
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
            temp?.let { ((it + 20f) / 135f).coerceIn(0.05f, 1f) }, barColor, temp != null && obd.isCoolantAlerting, temp != null
        )
    }

    private fun formatBatteryMetric(
        obd: ObdLiveState,
        palette: LacettiPalette,
        isBatteryAlertingOverride: Boolean? = null,
        isEngineRunningOverride: Boolean? = null
    ): ObdTileFormat {
        val txt = obd.batteryText?.takeIf { it.isNotEmpty() }
        val batteryAlerting = txt != null && (isBatteryAlertingOverride ?: obd.isBatteryAlerting)
        val engineRunning = isEngineRunningOverride ?: obd.isEngineRunning
        val color = when {
            txt == null -> palette.textMuted
            batteryAlerting -> palette.danger
            engineRunning -> palette.success
            else -> palette.textHero
        }
        val tag = when {
            txt == null -> null
            batteryAlerting -> "Тревога"
            engineRunning -> "Заряд"
            else -> "ACC"
        }
        return ObdTileFormat(
            ObdMetricKind.BATTERY_VOLTS.shortRu, tag, color, txt ?: "—", txt ?: "—", color,
            isAlerting = batteryAlerting, hasReading = txt != null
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
}

internal object TripMetricFormatter {
    fun projectDisplay(telemetry: TelemetryState, leg: TripLegId = telemetry.activeTripLeg): TripDisplay {
        val t = if (leg == TripLegId.TRIP_A) telemetry.trip else telemetry.tripB
        return TripDisplay(
            distTenths = (t.distanceKm * 10.0).safeNonNegRoundToInt(),
            totalMinutes = (t.elapsedMs / 60_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            avgInt = t.avgSpeedKmh.safeNonNegRoundToInt(),
            maxInt = t.maxSpeedKmh.safeNonNegRoundToInt(),
            lifetimeGpsTenthsKm = (telemetry.lifetimeGpsKm * 10.0).safeNonNegRoundToInt(),
            lifetimeEngineMins = (telemetry.lifetimeEngineSec / 60L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            activeLeg = leg
        )
    }

    fun formatCell(
        kind: TripCellKind,
        display: TripDisplay,
        maintenanceConfig: MaintenanceConfig,
        obd: ObdLiveState?,
        palette: LacettiPalette,
        ultraNarrow: Boolean,
        isBatteryAlertingOverride: Boolean? = null,
        isEngineRunningOverride: Boolean? = null,
        compactLabel: Boolean = ultraNarrow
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
                if (compactLabel || ultraNarrow) "Ср/Макс" else "Ср/Макс км/ч",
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
                val overdue = status.alertLevel == ServiceAlertLevel.OVERDUE
                val num = if (overdue) "ТО!" else MaintenanceTracker.formatKmInteger(status.serviceRemainingKm)
                val txt = if (overdue) "ТО!" else "$num км"
                TripCellFormat("До ТО", txt, serviceAlertColor(status.alertLevel, palette), num)
            }
            TripCellKind.MOTO_HOURS -> TripCellFormat("Моточасы", "${display.lifetimeEngineMins / 60} ч", palette.textHero)
            TripCellKind.COOLANT_TEMP -> {
                val temp = liveObd?.coolantTempC
                val color = if (temp == null) palette.textMuted else coolantMetricColor(EngineThermalMonitor.classifyCoolant(temp), palette)
                TripCellFormat("ОЖ", liveObd?.coolantText ?: "—", color)
            }
            TripCellKind.BATTERY_VOLTS -> {
                val txt = liveObd?.batteryText?.takeIf { it.isNotEmpty() }
                val batteryAlerting = txt != null && (isBatteryAlertingOverride ?: (liveObd?.isBatteryAlerting == true))
                val engineRunning = isEngineRunningOverride ?: (liveObd?.isEngineRunning == true)
                val color = when {
                    txt == null -> palette.textMuted
                    batteryAlerting -> palette.danger
                    engineRunning -> palette.success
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
}

internal object SpeedoMetricFormatter {
    fun projectDisplay(telemetry: TelemetryState, subMetric: SpeedoSubMetric): SpeedoDisplay {
        val showGnss = subMetric == SpeedoSubMetric.GNSS_STATUS
        val activeTrip = telemetry.activeTrip
        return SpeedoDisplay(
            gpsSpeedInt = WidgetMetricsEngine.resolveDisplaySpeed(telemetry.speedKmh, null, false, SpeedSource.GPS).first,
            compass = TileCoordMath.headingToRussianCompass(telemetry.bearingDeg),
            satellitesVisible = if (showGnss) telemetry.satellitesVisible else 0,
            satellitesUsed = if (showGnss) telemetry.satellitesUsed else 0,
            hasFix = if (showGnss) telemetry.hasFix else false,
            tripDistTenths = if (subMetric == SpeedoSubMetric.TRIP_DISTANCE) (activeTrip.distanceKm * 10.0).safeNonNegRoundToInt() else 0,
            tripMins = if (subMetric == SpeedoSubMetric.TRIP_TIME) {
                (activeTrip.elapsedMs / 60_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            } else 0,
            lifetimeGpsTenthsKm = if (subMetric == SpeedoSubMetric.OIL_REMAINING) (telemetry.lifetimeGpsKm * 10.0).safeNonNegRoundToInt() else 0,
            lifetimeEngineMins = if (subMetric == SpeedoSubMetric.OIL_REMAINING) {
                (telemetry.lifetimeEngineSec / 60L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            } else 0
        )
    }

    fun projectObdSlice(
        obd: ObdLiveState,
        speedSource: SpeedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
        subMetric: SpeedoSubMetric = SpeedoSubMetric.COOLANT_BATTERY
    ): SpeedoObdSlice {
        val needSpd = speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK
        val needCoolBatt = subMetric == SpeedoSubMetric.COOLANT_BATTERY
        val needRpm = subMetric == SpeedoSubMetric.ENGINE_RPM
        val needDist = subMetric == SpeedoSubMetric.OBD_DIST_DTC
        return SpeedoObdSlice(
            hasLive = obd.hasLiveReadings,
            speedKmh = if (needSpd) obd.speedKmh else null,
            coolantTempC = if (needCoolBatt) obd.coolantTempC else null,
            batteryTenths = if (needCoolBatt) ObdMetricFormatter.safeScaledTenths(obd.batteryVolts) else null,
            rpm = if (needRpm) obd.rpm else null,
            distSinceDtcKm = if (needDist) obd.distSinceDtcKm else null,
            isCoolantAlerting = if (needCoolBatt) obd.isCoolantAlerting else false,
            isBatteryAlerting = if (needCoolBatt) obd.isBatteryAlerting else false,
            distUnsupported = if (obd.hasLiveReadings && needDist) ObdPid.DIST_SINCE_DTC in obd.unsupportedPids else false,
            rpmUnsupported = if (obd.hasLiveReadings && needRpm) ObdPid.ENGINE_RPM in obd.unsupportedPids else false
        )
    }

    fun resolveSubMetric(
        subMetric: SpeedoSubMetric,
        display: SpeedoDisplay,
        obd: SpeedoObdSlice,
        maintenanceConfig: MaintenanceConfig,
        veryCompact: Boolean,
        palette: LacettiPalette
    ): Pair<String, Color> = when (subMetric) {
        SpeedoSubMetric.GNSS_STATUS -> {
            val text = when {
                display.satellitesVisible > 0 -> "GNSS ${display.satellitesUsed}/${display.satellitesVisible}"
                display.hasFix -> "GPS OK"
                else -> "Поиск GPS"
            }
            text to if (display.hasFix) palette.success else palette.warning
        }
        SpeedoSubMetric.COOLANT_BATTERY -> {
            val voltsStr = obd.batteryTenths?.let { tenths ->
                val sign = if (tenths < 0) "-" else ""
                "$sign${abs(tenths / 10)}.${abs(tenths % 10)}V"
            }
            val hasReading = obd.hasLive && (obd.coolantTempC != null || voltsStr != null)
            val text = when {
                !hasReading -> "OBD —"
                obd.coolantTempC != null && voltsStr != null -> "${obd.coolantTempC}° • $voltsStr"
                obd.coolantTempC != null -> "ОЖ ${obd.coolantTempC}°C"
                else -> "АКБ $voltsStr"
            }
            val alerting = hasReading && ((obd.coolantTempC != null && obd.isCoolantAlerting) || (voltsStr != null && obd.isBatteryAlerting))
            val color = when {
                alerting -> palette.danger
                hasReading -> palette.accentText
                else -> palette.textSecondary
            }
            text to color
        }
        SpeedoSubMetric.ENGINE_RPM -> when {
            !obd.hasLive -> "OBD —" to palette.textSecondary
            obd.rpmUnsupported -> "OBD Н/Д" to palette.textSecondary
            obd.rpm != null -> "${obd.rpm} об" to palette.accentText
            else -> "OBD —" to palette.textSecondary
        }
        SpeedoSubMetric.TRIP_DISTANCE -> {
            val dist = "${display.tripDistTenths / 10}.${display.tripDistTenths % 10}"
            (if (veryCompact) "$dist км" else "Путь $dist км") to palette.accentText
        }
        SpeedoSubMetric.OIL_REMAINING -> {
            val st = MaintenanceTracker.computeStatus(maintenanceConfig, display.lifetimeGpsTenthsKm / 10.0, display.lifetimeEngineMins * 60L)
            val text = when {
                st.alertLevel == ServiceAlertLevel.OVERDUE -> "ТО!"
                veryCompact -> "ТО ${MaintenanceTracker.formatKmInteger(st.serviceRemainingKm)}"
                else -> "ТО ${MaintenanceTracker.formatKmInteger(st.serviceRemainingKm)} км"
            }
            val color = when (st.alertLevel) {
                ServiceAlertLevel.OVERDUE -> palette.danger
                ServiceAlertLevel.WARNING -> palette.warning
                ServiceAlertLevel.OK -> palette.success
            }
            text to color
        }
        SpeedoSubMetric.TRIP_TIME -> {
            val h = display.tripMins / 60
            val m = display.tripMins % 60
            val ts = "${if (h < 10) "0" else ""}$h:${if (m < 10) "0" else ""}$m"
            (if (veryCompact) ts else "В пути $ts") to palette.accentText
        }
        SpeedoSubMetric.OBD_DIST_DTC -> when {
            !obd.hasLive -> "OBD —" to palette.textSecondary
            obd.distUnsupported -> "OBD Н/Д" to palette.textSecondary
            obd.distSinceDtcKm != null ->
                "OBD ${MaintenanceTracker.formatKmInteger(obd.distSinceDtcKm.toDouble())} км" to palette.accentText
            else -> "OBD —" to palette.textSecondary
        }
    }
}

internal object WeatherMetricFormatter {
    private const val WEATHER_ICE_MAX_CACHE_AGE_MINUTES = 360L

    fun isOfflineIceCacheFresh(minuteEpoch: Long, updatedAtMs: Long): Boolean =
        updatedAtMs > 0L && (minuteEpoch - (updatedAtMs / 60_000L)) in 0L..WEATHER_ICE_MAX_CACHE_AGE_MINUTES

    fun isReadingFresh(weather: WeatherInfo?, nowMinuteEpoch: Long): Boolean =
        weather != null && isOfflineIceCacheFresh(nowMinuteEpoch, weather.updatedAtMs)

    fun stripLeadingSnowflake(badgeRu: String): String =
        badgeRu.trimStart { it == '❄' || it == '\uFE0F' || it == ' ' }

    fun formatDetailLine(w: WeatherInfo, mode: WeatherDetailMode, compact: Boolean): String {
        val safeWind = w.windKmh.coerceAtLeast(0)
        val rangeWind = if (compact) "${w.minC}°..${w.maxC}° • $safeWind км/ч" else "${w.minC}°..${w.maxC}° • Ветер $safeWind км/ч"
        return when (mode) {
            WeatherDetailMode.RANGE_AND_WIND -> rangeWind
            WeatherDetailMode.FEELS_AND_HUMIDITY -> {
                val feels = "${if (w.feelsLikeC > 0) "+" else ""}${w.feelsLikeC}°"
                val hum = w.humidityPercent
                when {
                    hum != null && compact -> "Ощущ. $feels • $hum%"
                    hum != null -> "Ощущ. $feels • Влажн. $hum%"
                    compact -> "Ощущ. $feels • $safeWind км/ч"
                    else -> "Ощущ. $feels • Ветер $safeWind км/ч"
                }
            }
            WeatherDetailMode.PRESSURE_AND_WIND -> {
                val mmHg = w.pressureMmHg
                when {
                    mmHg != null && compact -> "$mmHg мм • $safeWind км/ч"
                    mmHg != null -> "$mmHg мм • Ветер $safeWind км/ч"
                    else -> rangeWind
                }
            }
        }
    }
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
    if (isFinite() && this >= 0.0 && this <= Int.MAX_VALUE.toDouble()) roundToInt().coerceAtLeast(0)
    else if (isFinite() && this > Int.MAX_VALUE.toDouble()) Int.MAX_VALUE
    else 0

private fun formatSignedTenths(value: Double, suffix: String): String =
    if (abs(value) < 0.05) "0.0$suffix" else String.format(Locale.US, "%+.1f%s", value, suffix)
