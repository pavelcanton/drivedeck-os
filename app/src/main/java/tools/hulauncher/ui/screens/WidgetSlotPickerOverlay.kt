package tools.hulauncher.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val PickerModalShape = RoundedCornerShape(22.dp)
private val PickerPillShape = RoundedCornerShape(11.dp)
private val PickerTileShape = RoundedCornerShape(13.dp)
private val PickerBadgeShape = RoundedCornerShape(7.dp)

@Immutable
sealed interface WidgetPickerTarget {
    data class ObdGauges(val initialSlot: Int = 0) : WidgetPickerTarget
    data class TripComputer(val initialSection: Int = 0, val initialSlot: Int = 0) : WidgetPickerTarget
    data object Speedometer : WidgetPickerTarget
    data class QuickActions(val initialSlot: Int = 0) : WidgetPickerTarget
    data object Weather : WidgetPickerTarget
}

@Immutable
private data class PickerOption(
    val title: String,
    val subtitle: String,
    val badge: String? = null,
    val isSelectedForActiveSlot: Boolean = false,
    val isAssignedElsewhere: Boolean = false,
    val onSelect: () -> Unit
)

/**
 * Unified 100%-opaque PowerVR-HSR-friendly slot & metric picker overlay for all 5 customizable
 * dashboard widgets (`ObdGauges`, `TripComputer`, `Speedometer`, `QuickActions`, `Weather`).
 */
@Composable
fun WidgetSlotPickerOverlay(
    target: WidgetPickerTarget,
    widgetPrefs: WidgetPrefs,
    onUpdateWidgetPrefs: ((WidgetPrefs) -> WidgetPrefs) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val safePrefs = remember(widgetPrefs) { WidgetMetricsEngine.sanitize(widgetPrefs) }
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrimBg = if (palette.isNight) Color(0xFF060B14) else Color(0xFFE4ECF7)
    val modalBg = if (palette.isNight) Color(0xFF0D1420) else Color(0xFFFFFFFF)

    val titleRu = when (target) {
        is WidgetPickerTarget.ObdGauges -> "Настройка OBD-II датчиков (4 слота)"
        is WidgetPickerTarget.TripComputer -> "Настройка бортового компьютера"
        WidgetPickerTarget.Speedometer -> "Настройка спидометра"
        is WidgetPickerTarget.QuickActions -> "Быстрые действия (5 кнопок)"
        WidgetPickerTarget.Weather -> "Настройка виджета погоды"
    }

    val onResetTarget: () -> Unit = {
        onUpdateWidgetPrefs { prefs ->
            when (target) {
                is WidgetPickerTarget.ObdGauges -> prefs.copy(obdGaugeSlots = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS)
                is WidgetPickerTarget.TripComputer -> prefs.copy(
                    tripCells = WidgetPrefs.DEFAULT_TRIP_CELLS,
                    tripObdStripSlots = WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS
                )
                WidgetPickerTarget.Speedometer -> prefs.copy(
                    speedSource = SpeedSource.GPS,
                    speedoSubMetric = SpeedoSubMetric.GNSS_STATUS
                )
                is WidgetPickerTarget.QuickActions -> prefs.copy(quickActionSlots = WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS)
                WidgetPickerTarget.Weather -> prefs.copy(weatherDetailMode = WeatherDetailMode.RANGE_AND_WIND)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(scrimBg)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(modalBg, PickerModalShape)
                .border(1.dp, palette.cardBorder, PickerModalShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText(
                    text = titleRu,
                    color = palette.textHero,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = 42.dp)
                            .background(palette.cardElevated, PickerPillShape)
                            .border(1.dp, palette.cardBorder, PickerPillShape)
                            .shapeClickable(PickerPillShape) { onResetTarget() }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText("Сброс", color = palette.textPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = 42.dp)
                            .background(palette.accent, PickerPillShape)
                            .shapeClickable(PickerPillShape) { onClose() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText("Готово ✓", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            val contentMod = Modifier.weight(1f).fillMaxWidth()
            when (target) {
                is WidgetPickerTarget.ObdGauges -> ObdGaugesPickerContent(target.initialSlot, safePrefs.obdGaugeSlots, onUpdateWidgetPrefs, contentMod)
                is WidgetPickerTarget.TripComputer -> TripComputerPickerContent(target.initialSection, target.initialSlot, safePrefs.tripCells, safePrefs.tripObdStripSlots, onUpdateWidgetPrefs, contentMod)
                WidgetPickerTarget.Speedometer -> SpeedometerPickerContent(safePrefs.speedSource, safePrefs.speedoSubMetric, onUpdateWidgetPrefs, contentMod)
                is WidgetPickerTarget.QuickActions -> QuickActionsPickerContent(target.initialSlot, safePrefs.quickActionSlots, onUpdateWidgetPrefs, contentMod)
                WidgetPickerTarget.Weather -> WeatherPickerContent(safePrefs.weatherDetailMode, onUpdateWidgetPrefs, contentMod)
            }
        }
    }
}

@Composable
private fun ObdGaugesPickerContent(
    initialSlot: Int,
    slots: List<ObdMetricKind>,
    onUpdateWidgetPrefs: ((WidgetPrefs) -> WidgetPrefs) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    var selectedSlot by remember(initialSlot) {
        mutableIntStateOf(initialSlot.coerceIn(0, WidgetPrefs.OBD_GAUGE_SLOT_COUNT - 1))
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText("Пресеты:", color = palette.textSecondary, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            for (preset in ObdGaugePreset.entries) {
                PickerTogglePill(preset.labelRu, slots == preset.slots, Modifier.weight(1f)) {
                    onUpdateWidgetPrefs { it.copy(obdGaugeSlots = preset.slots) }
                }
            }
        }

        SlotSelectorStrip(slots.mapIndexed { idx, k -> "Слот ${idx + 1}: ${k.shortRu}" }, selectedSlot) { selectedSlot = it }

        val options = buildSlotOptions(
            entries = ObdMetricKind.entries,
            currentSlots = slots,
            selectedSlot = selectedSlot,
            titleOf = { it.titleRu },
            subtitleOf = { if (it.requiresObd) "OBD-II" else "GPS / ТО" }
        ) { updated -> onUpdateWidgetPrefs { it.copy(obdGaugeSlots = updated) } }
        MetricPickerGrid(options, Modifier.weight(1f).fillMaxWidth())
    }
}

@Composable
private fun TripComputerPickerContent(
    initialSection: Int,
    initialSlot: Int,
    tripCells: List<TripCellKind>,
    obdStripSlots: List<ObdMetricKind>,
    onUpdateWidgetPrefs: ((WidgetPrefs) -> WidgetPrefs) -> Unit,
    modifier: Modifier = Modifier
) {
    var section by remember(initialSection) { mutableIntStateOf(initialSection.coerceIn(0, 1)) }
    var tripSlot by remember(initialSection, initialSlot) {
        mutableIntStateOf(if (initialSection == 0) initialSlot.coerceIn(0, WidgetPrefs.TRIP_CELL_COUNT - 1) else 0)
    }
    var stripSlot by remember(initialSection, initialSlot) {
        mutableIntStateOf(if (initialSection == 1) initialSlot.coerceIn(0, WidgetPrefs.TRIP_OBD_STRIP_SLOT_COUNT - 1) else 0)
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PickerTogglePill("Ячейки поездки (3)", section == 0, Modifier.weight(1f)) { section = 0 }
            PickerTogglePill("OBD-строка (2)", section == 1, Modifier.weight(1f)) { section = 1 }
        }

        if (section == 0) {
            SlotSelectorStrip(tripCells.mapIndexed { idx, k -> "Ячейка ${idx + 1}: ${k.shortRu}" }, tripSlot) { tripSlot = it }
            val options = buildSlotOptions(
                entries = TripCellKind.entries,
                currentSlots = tripCells,
                selectedSlot = tripSlot,
                titleOf = { it.titleRu },
                subtitleOf = { if (it.requiresObd) "OBD-II" else "GPS / ТО" }
            ) { updated -> onUpdateWidgetPrefs { it.copy(tripCells = updated) } }
            MetricPickerGrid(options, Modifier.weight(1f).fillMaxWidth())
        } else {
            SlotSelectorStrip(obdStripSlots.mapIndexed { idx, k -> "OBD-строка ${idx + 1}: ${k.shortRu}" }, stripSlot) { stripSlot = it }
            val options = buildSlotOptions(
                entries = ObdMetricKind.entries,
                currentSlots = obdStripSlots,
                selectedSlot = stripSlot,
                titleOf = { it.titleRu },
                subtitleOf = { if (it.requiresObd) "OBD-II" else "GPS / ТО" }
            ) { updated -> onUpdateWidgetPrefs { it.copy(tripObdStripSlots = updated) } }
            MetricPickerGrid(options, Modifier.weight(1f).fillMaxWidth())
        }
    }
}

@Composable
private fun SpeedometerPickerContent(
    speedSource: SpeedSource,
    subMetric: SpeedoSubMetric,
    onUpdateWidgetPrefs: ((WidgetPrefs) -> WidgetPrefs) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LacettiText("Источник скорости", color = palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (src in SpeedSource.entries) {
                val active = speedSource == src
                val desc = if (src == SpeedSource.GPS) {
                    "Классический спутниковый спидометр"
                } else {
                    "Точно в туннелях, автопереход на GPS без OBD"
                }
                PickerOptionCard(
                    option = PickerOption(src.labelRu, desc, if (active) "✓" else null, active) {
                        onUpdateWidgetPrefs { it.copy(speedSource = src) }
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        LacettiText("Дополнительная строка под скоростью", color = palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        val options = SpeedoSubMetric.entries.map { metric ->
            val active = subMetric == metric
            PickerOption(metric.titleRu, if (metric.requiresObd) "OBD-II" else "GPS / ТО", if (active) "✓" else null, active) {
                onUpdateWidgetPrefs { it.copy(speedoSubMetric = metric) }
            }
        }
        MetricPickerGrid(options, Modifier.weight(1f).fillMaxWidth())
    }
}

@Composable
private fun QuickActionsPickerContent(
    initialSlot: Int,
    slots: List<QuickActionKind>,
    onUpdateWidgetPrefs: ((WidgetPrefs) -> WidgetPrefs) -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedSlot by remember(initialSlot) {
        mutableIntStateOf(initialSlot.coerceIn(0, WidgetPrefs.QUICK_ACTION_SLOT_COUNT - 1))
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SlotSelectorStrip(slots.mapIndexed { idx, k -> "Кнопка ${idx + 1}: ${k.titleRu}" }, selectedSlot) { selectedSlot = it }
        val options = buildSlotOptions(
            entries = QuickActionKind.entries,
            currentSlots = slots,
            selectedSlot = selectedSlot,
            titleOf = { it.titleRu },
            subtitleOf = { it.subtitleRu }
        ) { updated -> onUpdateWidgetPrefs { it.copy(quickActionSlots = updated) } }
        MetricPickerGrid(options, Modifier.weight(1f).fillMaxWidth())
    }
}

@Composable
private fun WeatherPickerContent(
    detailMode: WeatherDetailMode,
    onUpdateWidgetPrefs: ((WidgetPrefs) -> WidgetPrefs) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    Column(modifier = modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LacettiText("Нижняя информационная строка погоды", color = palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        for (mode in WeatherDetailMode.entries) {
            val active = detailMode == mode
            val preview = when (mode) {
                WeatherDetailMode.RANGE_AND_WIND -> "${mode.subtitleRu} • напр. −5°..+2° • Ветер 12 км/ч"
                WeatherDetailMode.FEELS_AND_HUMIDITY -> "${mode.subtitleRu} • напр. Ощущ. −9° • Влажн. 74%"
                WeatherDetailMode.PRESSURE_AND_WIND -> "${mode.subtitleRu} • напр. 760 мм • Ветер 12 км/ч"
            }
            PickerOptionCard(
                option = PickerOption(mode.labelRu, preview, if (active) "✓" else null, active) {
                    onUpdateWidgetPrefs { it.copy(weatherDetailMode = mode) }
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

private fun <T> buildSlotOptions(
    entries: List<T>,
    currentSlots: List<T>,
    selectedSlot: Int,
    titleOf: (T) -> String,
    subtitleOf: (T) -> String,
    onAssign: (List<T>) -> Unit
): List<PickerOption> = entries.map { item ->
    val assignedIdx = currentSlots.indexOf(item)
    PickerOption(
        title = titleOf(item),
        subtitle = subtitleOf(item),
        badge = if (assignedIdx >= 0) "#${assignedIdx + 1}" else null,
        isSelectedForActiveSlot = assignedIdx == selectedSlot,
        isAssignedElsewhere = assignedIdx >= 0 && assignedIdx != selectedSlot,
        onSelect = { onAssign(WidgetMetricsEngine.assignSlot(currentSlots, selectedSlot, item)) }
    )
}

@Composable
private fun SlotSelectorStrip(slotLabels: List<String>, selectedIndex: Int, onSelectIndex: (Int) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        slotLabels.forEachIndexed { idx, label ->
            PickerTogglePill(label, idx == selectedIndex, Modifier.weight(1f)) { onSelectIndex(idx) }
        }
    }
}

@Composable
private fun PickerTogglePill(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .heightIn(min = 42.dp)
            .background(if (selected) palette.accent else palette.cardElevated, PickerPillShape)
            .border(1.dp, if (selected) palette.accent else palette.cardBorder, PickerPillShape)
            .shapeClickable(PickerPillShape) { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (selected) palette.onAccent else palette.textPrimary,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MetricPickerGrid(options: List<PickerOption>, modifier: Modifier = Modifier) {
    val rows = options.chunked(3)
    Column(modifier = modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (rowOptions in rows) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (opt in rowOptions) {
                    PickerOptionCard(opt, Modifier.weight(1f))
                }
                repeat(3 - rowOptions.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun PickerOptionCard(option: PickerOption, modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    val bg = if (option.isSelectedForActiveSlot) palette.accentSoft else palette.cardElevated
    val border = when {
        option.isSelectedForActiveSlot -> palette.accent
        option.isAssignedElsewhere -> palette.accent.copy(alpha = 0.45f)
        else -> palette.cardBorder
    }
    Row(
        modifier = modifier
            .heightIn(min = 52.dp)
            .background(bg, PickerTileShape)
            .border(if (option.isSelectedForActiveSlot) 1.5.dp else 1.dp, border, PickerTileShape)
            .shapeClickable(PickerTileShape) { option.onSelect() }
            .padding(horizontal = 11.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            LacettiText(option.title, color = palette.textHero, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LacettiText(option.subtitle, color = palette.textSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (option.badge != null) {
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .background(if (option.isSelectedForActiveSlot) palette.accent else palette.cardBg, PickerBadgeShape)
                    .border(1.dp, if (option.isSelectedForActiveSlot) palette.accent else palette.cardBorder, PickerBadgeShape)
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(
                    text = option.badge,
                    color = if (option.isSelectedForActiveSlot) palette.onAccent else palette.accentText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1
                )
            }
        }
    }
}
