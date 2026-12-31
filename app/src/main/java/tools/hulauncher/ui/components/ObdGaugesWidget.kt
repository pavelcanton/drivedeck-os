package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SafetyUiState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val OBD_WIDGET_CARD_SHAPE = RoundedCornerShape(22.dp)
private val OBD_WIDGET_TILE_SHAPE = RoundedCornerShape(12.dp)
private val OBD_WIDGET_CHIP_SHAPE = RoundedCornerShape(8.dp)
private val OBD_WIDGET_BAR_SHAPE = RoundedCornerShape(3.dp)

@Immutable
private data class HybridTelemetrySlice(
    val tripDistTenths: Int,
    val lifetimeGpsTenthsKm: Long,
    val lifetimeEngineMins: Long
)

private fun TelemetryState.toHybridTelemetrySlice(): HybridTelemetrySlice {
    val activeDist = activeTrip.distanceKm
    return HybridTelemetrySlice(
        tripDistTenths = if (activeDist.isFinite()) (activeDist * 10.0).roundToInt().coerceAtLeast(0) else 0,
        lifetimeGpsTenthsKm = if (lifetimeGpsKm.isFinite()) (lifetimeGpsKm * 10.0).roundToLong().coerceAtLeast(0L) else 0L,
        lifetimeEngineMins = (lifetimeEngineSec / 60L).coerceAtLeast(0L)
    )
}

private fun HybridTelemetrySlice.toTelemetryState(): TelemetryState = TelemetryState(
    trip = TripSnapshot(distanceKm = tripDistTenths / 10.0),
    lifetimeGpsKm = lifetimeGpsTenthsKm / 10.0,
    lifetimeEngineSec = lifetimeEngineMins * 60L
)

@Immutable
internal data class ObdGaugeTier(
    val ultraCompact: Boolean = false,
    val tightGrid: Boolean = false,
    val narrowTiles: Boolean = false,
    val narrowHeader: Boolean = false,
    val wide: Boolean = false,
    val showBars: Boolean = false,
    val showThirdInUltraCompact: Boolean = false,
    val wideDisconnected: Boolean = false
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): ObdGaugeTier = fromDp(wDp, hDp, 1f)

        fun fromDp(wDp: Float, hDp: Float, fontScale: Float): ObdGaugeTier {
            val fs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
            return ObdGaugeTier(
                ultraCompact = hDp < 118f || wDp < 165f,
                tightGrid = hDp < 145f || wDp < 235f || (fs >= 1.2f && hDp < 190f),
                narrowTiles = wDp < 235f,
                narrowHeader = wDp < 215f,
                wide = wDp >= 320f && hDp >= 165f,
                showBars = hDp >= 175f && fs < 1.3f,
                showThirdInUltraCompact = wDp >= 195f,
                wideDisconnected = wDp >= 330f && hDp >= 95f
            )
        }

        fun seedForSize(size: WidgetSize?): ObdGaugeTier = when (size) {
            WidgetSize.S -> ObdGaugeTier(tightGrid = true, narrowTiles = true, narrowHeader = true)
            WidgetSize.M -> ObdGaugeTier(tightGrid = false)
            WidgetSize.L, null -> ObdGaugeTier()
        }
    }
}

@Immutable
internal data class ObdTileTextSpec(
    val valueSp: Float,
    val labelSp: Float,
    val tagSp: Float,
    val vPadDp: Float,
    val useCompactValue: Boolean,
    val hideMissingEcuTag: Boolean
)

internal fun resolveObdTileTextSpec(
    tier: ObdGaugeTier,
    valueLength: Int,
    fontScale: Float
): ObdTileTextSpec {
    val fs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    val scale = if (fs > 1.05f) (1.05f / fs).coerceIn(0.62f, 1f) else 1f
    val longOnMedium = valueLength >= 10 && !tier.wide
    val useCompact = (tier.narrowTiles && valueLength >= 9) || longOnMedium || (fs >= 1.3f && valueLength >= 9 && !tier.wide)
    val baseVal = when {
        tier.wide -> 22f
        tier.narrowTiles -> 14.5f
        longOnMedium -> 15f
        tier.tightGrid -> 15.5f
        else -> 18f
    }
    val baseLabel = if (tier.tightGrid) 10.5f else 11f
    val vPadDp = when {
        fs >= 1.25f -> 2f
        tier.wide -> 6f
        tier.tightGrid -> 3f
        else -> 5f
    }
    return ObdTileTextSpec(
        valueSp = (baseVal * scale).coerceAtLeast(11.5f),
        labelSp = (baseLabel * scale).coerceAtLeast(7.8f),
        tagSp = (10.5f * scale).coerceAtLeast(7.5f),
        vPadDp = vPadDp,
        useCompactValue = useCompact,
        hideMissingEcuTag = tier.tightGrid || tier.narrowTiles || fs >= 1.2f
    )
}

internal fun resolveObdHybridHeaderStatus(obd: ObdMetricsSlice): String? {
    if (obd.hasLiveReadings) return null
    if (!obd.enabled) return "OBD выкл"
    if (obd.diagReason != ObdDiagReason.NONE) {
        return if (obd.lastGattStatus != 0) "${obd.diagReason.causeRu} (${obd.lastGattStatus})" else obd.diagReason.causeRu
    }
    return obd.status.labelRu
}

/**
 * 10th modular widget (`WidgetType.OBD_GAUGES`): customizable 4-slot ELM327 BLE & hybrid
 * GPS/maintenance instrument panel. Slices `obdFlow` strictly to displayed slot PIDs, gates
 * `telemetryFlow` when no hybrid slot is active, and respects `LocalDashboardActive`. Zero FBOs.
 */
@Composable
fun ObdGaugesWidget(
    obdFlow: StateFlow<ObdLiveState>,
    onOpenCarScanner: () -> Unit,
    modifier: Modifier = Modifier,
    onEnableObd: () -> Unit = {},
    slots: List<ObdMetricKind> = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
    telemetryFlow: StateFlow<TelemetryState>? = null,
    maintenanceConfig: MaintenanceConfig = MaintenanceConfig(),
    onConfigureSlot: (Int) -> Unit = {},
    initialSize: WidgetSize? = null,
    safetyFlow: StateFlow<SafetyUiState>? = null,
    onOpenDtcSheet: (() -> Unit)? = null,
    onOpenBluetoothSettings: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val densityLocal = LocalDensity.current
    val density = densityLocal.density
    val fontScale = densityLocal.fontScale
    val haptic = LocalHapticFeedback.current
    val dashboardActive = LocalDashboardActive.current

    val safeSlots = remember(slots) {
        if (slots.size == WidgetPrefs.OBD_GAUGE_SLOT_COUNT) slots else WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS
    }
    val needsTelemetry = remember(safeSlots) { safeSlots.any { !it.requiresObd } }

    val obdSlice = rememberGatedStateSlice(
        flow = obdFlow,
        active = dashboardActive,
        key1 = safeSlots
    ) { ObdMetricFormatter.projectSlice(it, safeSlots, includeHeader = true) }
    val projectedObd = remember(obdSlice) { obdSlice.toProjectedObdState() }

    val hybridSlice = if (needsTelemetry && telemetryFlow != null) {
        rememberGatedStateSlice(
            flow = telemetryFlow,
            active = dashboardActive,
            transform = TelemetryState::toHybridTelemetrySlice
        )
    } else {
        null
    }
    val telemetry = remember(hybridSlice) { hybridSlice?.toTelemetryState() }

    var tier by remember { mutableStateOf(ObdGaugeTier.seedForSize(initialSize)) }
    val showGrid = obdSlice.hasLiveReadings || needsTelemetry

    GlassCard(
        borderColor = if (obdSlice.isAlerting) palette.danger else null,
        modifier = modifier
            .shapeClickable(
                shape = OBD_WIDGET_CARD_SHAPE,
                role = Role.Button,
                contentDescription = "OBD-II датчики, открыть Car Scanner",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfigureSlot(0)
                },
                onClick = onOpenCarScanner
            )
            .onSizeChanged { sz ->
                if (sz.width > 0 && sz.height > 0) {
                    val next = ObdGaugeTier.fromDp(sz.width / density, sz.height / density, fontScale)
                    if (next != tier) tier = next
                }
            }
    ) {
        val pad = when {
            fontScale >= 1.25f -> 6.dp
            tier.ultraCompact || tier.tightGrid -> 8.dp
            tier.wide -> 12.dp
            else -> 10.dp
        }
        Column(
            modifier = Modifier.fillMaxSize().padding(pad),
            verticalArrangement = if (showGrid && !tier.ultraCompact) {
                Arrangement.spacedBy(if (fontScale >= 1.25f) 3.dp else if (tier.tightGrid) 4.dp else 6.dp)
            } else {
                Arrangement.SpaceBetween
            }
        ) {
            ObdGaugesHeader(
                obd = obdSlice,
                tier = tier,
                showHybridDisconnectedStatus = showGrid && !obdSlice.hasLiveReadings,
                safetyFlow = safetyFlow,
                onOpenCarScanner = onOpenCarScanner,
                onOpenDtcSheet = onOpenDtcSheet,
                onConfigure = { onConfigureSlot(0) }
            )
            when {
                !showGrid -> ObdDisconnectedBody(
                    obdSlice, safeSlots, tier.ultraCompact || tier.tightGrid, tier.wideDisconnected,
                    safetyFlow, onEnableObd, onOpenCarScanner, onOpenBluetoothSettings, Modifier.fillMaxWidth().weight(1f)
                )
                tier.ultraCompact -> ObdUltraCompactBody(
                    safeSlots, projectedObd, obdSlice, telemetry, maintenanceConfig, tier.showThirdInUltraCompact, fontScale
                )
                else -> ObdLiveGridBody(
                    safeSlots, projectedObd, obdSlice, telemetry, maintenanceConfig, tier, fontScale,
                    onOpenCarScanner, onConfigureSlot, Modifier.fillMaxWidth().weight(1f)
                )
            }
        }
    }
}

@Composable
private fun ObdGaugesHeader(
    obd: ObdMetricsSlice,
    tier: ObdGaugeTier,
    showHybridDisconnectedStatus: Boolean,
    safetyFlow: StateFlow<SafetyUiState>?,
    onOpenCarScanner: () -> Unit,
    onOpenDtcSheet: (() -> Unit)?,
    onConfigure: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val hybridBadge = if (showHybridDisconnectedStatus) resolveObdHybridHeaderStatus(obd) else null
    val title = when {
        hybridBadge != null && !tier.ultraCompact -> "OBD-II • $hybridBadge"
        tier.wide && obd.deviceName.isNotBlank() -> "OBD-II • ${obd.deviceName}"
        else -> "OBD-II"
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        LacettiText(
            text = title,
            color = if (hybridBadge != null && obd.diagReason != ObdDiagReason.NONE) palette.warning else palette.accentText,
            fontSize = if (tier.ultraCompact) 10.5.sp else 11.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.4.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).padding(end = 6.dp)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (obd.hasLiveReadings && (obd.milOn != null || (obd.dtcCount ?: 0) > 0)) {
                val dtc = obd.dtcCount ?: 0
                val milFault = obd.milOn == true || dtc > 0
                val badgeBg = if (milFault) palette.danger else if (palette.isNight) palette.success.copy(alpha = 0.20f) else palette.success
                val badgeFg = if (milFault) palette.onDanger else if (palette.isNight) palette.success else Color.White
                val badgeText = if (milFault && dtc > 0) "CHECK: $dtc" else if (milFault) "CHECK" else "OK"
                if (onOpenDtcSheet != null) {
                    CompactTouchHitbox(
                        shape = OBD_WIDGET_CHIP_SHAPE,
                        role = Role.Button,
                        contentDescription = "Открыть ошибки ЭБУ",
                        onClick = onOpenDtcSheet
                    ) { indMod ->
                        Box(Modifier.background(badgeBg, OBD_WIDGET_CHIP_SHAPE).then(indMod).padding(horizontal = 7.dp, vertical = 3.dp)) {
                            LacettiText(badgeText, color = badgeFg, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, tabularNums = true)
                        }
                    }
                } else {
                    Box(Modifier.background(badgeBg, OBD_WIDGET_CHIP_SHAPE).padding(horizontal = 6.dp, vertical = 2.dp)) {
                        LacettiText(badgeText, color = badgeFg, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, tabularNums = true)
                    }
                }
            }
            val chipMinH = when {
                tier.ultraCompact -> 26.dp
                tier.tightGrid -> 32.dp
                else -> CockpitMetrics.WIDGET_CHIP_MIN_DP
            }
            if (!tier.ultraCompact && !tier.narrowHeader) {
                ObdGearChipLeaf(
                    safetyFlow = safetyFlow,
                    minH = chipMinH,
                    minW = if (tier.tightGrid) 34.dp else CockpitMetrics.WIDGET_CHIP_MIN_DP,
                    onConfigure = onConfigure
                )
            }
            val obdBtnBgMod = if (obd.isAlerting) {
                Modifier.background(palette.danger, OBD_WIDGET_CHIP_SHAPE)
            } else {
                Modifier.background(rememberAccentSheenBrush(palette), OBD_WIDGET_CHIP_SHAPE)
            }
            val obdBtnFg = if (obd.isAlerting) palette.onDanger else palette.onAccent
            CompactTouchHitbox(
                shape = OBD_WIDGET_CHIP_SHAPE,
                role = Role.Button,
                contentDescription = "Открыть Car Scanner",
                onClick = onOpenCarScanner
            ) { indMod ->
                Row(
                    modifier = Modifier
                        .heightIn(min = chipMinH)
                        .widthIn(min = if (tier.ultraCompact) 32.dp else CockpitMetrics.WIDGET_CHIP_MIN_DP)
                        .then(obdBtnBgMod)
                        .then(indMod)
                        .padding(horizontal = if (tier.ultraCompact) 6.dp else 9.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!(tier.ultraCompact && obd.hasLiveReadings)) {
                        LacettiText(
                            text = "OBD",
                            color = obdBtnFg,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1
                        )
                    }
                    CockpitVectorIcon(icon = CockpitIcon.EXTERNAL_ARROW, tint = obdBtnFg, size = 11.dp, strokeWidth = 1.9.dp)
                }
            }
        }
    }
}

@Composable
private fun ObdGearChipLeaf(
    safetyFlow: StateFlow<SafetyUiState>?,
    minH: androidx.compose.ui.unit.Dp,
    minW: androidx.compose.ui.unit.Dp,
    onConfigure: () -> Unit
) {
    if (rememberDriveLockActive(safetyFlow)) return
    val palette = LocalLacettiPalette.current
    CompactTouchHitbox(
        shape = OBD_WIDGET_CHIP_SHAPE,
        role = Role.Button,
        contentDescription = "Настроить слоты OBD-II",
        onClick = onConfigure
    ) { indMod ->
        Box(
            modifier = Modifier
                .heightIn(min = minH)
                .widthIn(min = minW)
                .background(palette.cardElevated, OBD_WIDGET_CHIP_SHAPE)
                .border(1.dp, palette.interactiveControlBorder, OBD_WIDGET_CHIP_SHAPE)
                .then(indMod)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            CockpitVectorIcon(icon = CockpitIcon.GEAR, tint = palette.textSecondary, size = 13.dp)
        }
    }
}

@Composable
private fun ObdDisconnectedBody(
    obd: ObdMetricsSlice,
    slots: List<ObdMetricKind>,
    compact: Boolean,
    wide: Boolean,
    safetyFlow: StateFlow<SafetyUiState>?,
    onEnableObd: () -> Unit,
    onOpenCarScanner: () -> Unit,
    onOpenBluetoothSettings: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val driveLockActive = rememberDriveLockActive(safetyFlow)
    val title = if (!obd.enabled) "OBD-II выключен" else obd.status.labelRu
    val subtitle = when {
        !obd.enabled -> if (driveLockActive) "Включение OBD BLE доступно на стоянке" else "ОЖ, АКБ, обороты и датчики по BLE ELM327"
        obd.diagReason != ObdDiagReason.NONE -> {
            val gatt = if (obd.lastGattStatus != 0) " (GATT ${obd.lastGattStatus})" else ""
            "${obd.diagReason.causeRu}$gatt"
        }
        obd.deviceName.isNotBlank() -> "${obd.deviceName} • тап для Car Scanner"
        else -> "Ожидание адаптера • тап для Car Scanner"
    }
    Row(modifier = modifier, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = if (wide) 12.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            LacettiText(title, color = palette.textHero, fontSize = if (compact) 16.sp else 20.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LacettiText(subtitle, color = palette.textSecondary, fontSize = if (compact) 11.sp else 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (wide) {
            if (!obd.enabled) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val enableBgMod = if (driveLockActive) {
                        Modifier.background(palette.cardElevated, OBD_WIDGET_TILE_SHAPE).border(1.dp, palette.cardBorder, OBD_WIDGET_TILE_SHAPE)
                    } else {
                        Modifier.background(rememberAccentSheenBrush(palette), OBD_WIDGET_TILE_SHAPE)
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                            .then(enableBgMod)
                            .shapeClickable(OBD_WIDGET_TILE_SHAPE, enabled = !driveLockActive, role = Role.Button, contentDescription = "Включить OBD") { onEnableObd() }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText("Включить OBD", color = if (driveLockActive) palette.textMuted else palette.onAccent, fontSize = 12.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    }
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                            .background(palette.cardElevated, OBD_WIDGET_TILE_SHAPE)
                            .border(1.dp, palette.interactiveControlBorder, OBD_WIDGET_TILE_SHAPE)
                            .shapeClickable(OBD_WIDGET_TILE_SHAPE, role = Role.Button) { onOpenCarScanner() }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LacettiText("Car Scanner", color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        CockpitVectorIcon(icon = CockpitIcon.EXTERNAL_ARROW, tint = palette.textPrimary, size = 12.dp, strokeWidth = 1.8.dp)
                    }
                }
            } else if (obd.diagReason.showBluetoothSettings && onOpenBluetoothSettings != null) {
                Box(
                    modifier = Modifier
                        .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                        .background(palette.cardElevated, OBD_WIDGET_TILE_SHAPE)
                        .border(1.dp, if (driveLockActive) palette.cardBorder else palette.interactiveControlBorder, OBD_WIDGET_TILE_SHAPE)
                        .shapeClickable(OBD_WIDGET_TILE_SHAPE, enabled = !driveLockActive, role = Role.Button, contentDescription = "Настройки Bluetooth") {
                            onOpenBluetoothSettings()
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    LacettiText("Настройки BT", color = if (driveLockActive) palette.textMuted else palette.accentText, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (slot in slots) {
                        Column(
                            modifier = Modifier
                                .background(palette.cardElevated, OBD_WIDGET_CHIP_SHAPE)
                                .border(1.dp, palette.cardBorder, OBD_WIDGET_CHIP_SHAPE)
                                .padding(horizontal = 9.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            LacettiText("—", color = palette.textMuted, fontSize = 14.sp, fontWeight = FontWeight.Black, maxLines = 1)
                            LacettiText(slot.shortRu.uppercase(), color = palette.textSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ObdUltraCompactBody(
    slots: List<ObdMetricKind>,
    obd: ObdLiveState,
    obdSlice: ObdMetricsSlice,
    telemetry: TelemetryState?,
    maintenanceConfig: MaintenanceConfig,
    showThird: Boolean,
    fontScale: Float
) {
    val palette = LocalLacettiPalette.current
    val count = if (showThird) 3 else 2
    val scale = if (fontScale > 1.05f) (1.05f / fontScale).coerceIn(0.62f, 1f) else 1f
    val valSp = (18f * scale).coerceAtLeast(12f).sp
    val subSp = (10.5f * scale).coerceAtLeast(8f).sp
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Bottom) {
        for (i in 0 until count) {
            val fmt = ObdMetricFormatter.formatTile(
                kind = slots[i],
                obd = obd,
                telemetry = telemetry,
                maintenanceConfig = maintenanceConfig,
                palette = palette,
                hasLiveOverride = obdSlice.hasLiveReadings,
                isBatteryAlertingOverride = obdSlice.isBatteryAlerting,
                isEngineRunningOverride = obdSlice.isEngineRunning
            )
            Column(Modifier.weight(1f)) {
                LacettiText(fmt.value, color = fmt.valueColor, fontSize = valSp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
                val sub = if (fmt.tag != null) "${fmt.label} • ${fmt.tag}" else fmt.label
                LacettiText(sub, color = palette.textSecondary, fontSize = subSp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ObdLiveGridBody(
    slots: List<ObdMetricKind>,
    obd: ObdLiveState,
    obdSlice: ObdMetricsSlice,
    telemetry: TelemetryState?,
    maintenanceConfig: MaintenanceConfig,
    tier: ObdGaugeTier,
    fontScale: Float,
    onOpenCarScanner: () -> Unit,
    onConfigureSlot: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val gap = if (fontScale >= 1.25f) 3.dp else if (tier.tightGrid) 4.dp else if (tier.wide) 8.dp else 6.dp

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(gap)) {
        for (rowIdx in 0..1) {
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
                for (colIdx in 0..1) {
                    val slotIdx = rowIdx * 2 + colIdx
                    val fmt = ObdMetricFormatter.formatTile(
                        kind = slots[slotIdx],
                        obd = obd,
                        telemetry = telemetry,
                        maintenanceConfig = maintenanceConfig,
                        palette = palette,
                        hasLiveOverride = obdSlice.hasLiveReadings,
                        isBatteryAlertingOverride = obdSlice.isBatteryAlerting,
                        isEngineRunningOverride = obdSlice.isEngineRunning
                    )
                    GaugeMetricTile(
                        fmt = fmt,
                        tier = tier,
                        fontScale = fontScale,
                        onClick = onOpenCarScanner,
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onConfigureSlot(slotIdx)
                        },
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }
            }
        }
    }
}

@Composable
private fun GaugeMetricTile(
    fmt: ObdTileFormat,
    tier: ObdGaugeTier,
    fontScale: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val spec = resolveObdTileTextSpec(tier, fmt.value.length, fontScale)
    val displayValue = if (spec.useCompactValue) fmt.compactValue else fmt.value
    val visibleTag = fmt.tag?.takeUnless { spec.hideMissingEcuTag && it == "Нет в ЭБУ" }
    Column(
        modifier = modifier
            .background(palette.cardElevated, OBD_WIDGET_TILE_SHAPE)
            .border(1.dp, if (fmt.isAlerting) palette.danger else palette.interactiveControlBorder, OBD_WIDGET_TILE_SHAPE)
            .shapeClickable(
                shape = OBD_WIDGET_TILE_SHAPE,
                role = Role.Button,
                contentDescription = "${fmt.label}: $displayValue",
                onLongClick = onLongClick,
                onClick = onClick
            )
            .padding(horizontal = if (tier.wide) 10.dp else 8.dp, vertical = spec.vPadDp.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            LacettiText(
                text = fmt.label,
                color = palette.textSecondary,
                fontSize = spec.labelSp.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (visibleTag != null) {
                Spacer(Modifier.width(4.dp))
                LacettiText(
                    text = visibleTag,
                    color = fmt.tagColor,
                    fontSize = spec.tagSp.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        LacettiText(
            text = displayValue,
            color = fmt.valueColor,
            fontSize = spec.valueSp.sp,
            fontWeight = FontWeight.Black,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
        )
        val barFrac = if (tier.showBars) fmt.barFraction else null
        if (barFrac != null) {
            Box(Modifier.fillMaxWidth().height(4.dp).background(palette.cardBorder, OBD_WIDGET_BAR_SHAPE)) {
                Box(Modifier.fillMaxWidth(barFrac).height(4.dp).background(fmt.barColor, OBD_WIDGET_BAR_SHAPE))
            }
        }
    }
}
