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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.ScrollEdgeOverlay
import tools.hulauncher.ui.components.destructiveHoldClickable
import tools.hulauncher.ui.components.quickActionIcon
import tools.hulauncher.ui.components.quickActionIconTint
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val PickerModalShape = RoundedCornerShape(22.dp)
private val PickerPillShape = RoundedCornerShape(11.dp)
private val PickerTileShape = RoundedCornerShape(13.dp)
private val PickerBadgeShape = RoundedCornerShape(7.dp)
private val PickerIconWellShape = RoundedCornerShape(9.dp)

internal const val PICKER_HEADER_HEIGHT_DP = 48f
internal const val PICKER_HEADER_GAP_DP = 6f
internal const val PICKER_PRESET_ROW_DP = 46f
internal const val PICKER_SLOT_ROW_DP = 46f
internal const val PICKER_SECTION_GAP_DP = 6f
internal const val PICKER_TILE_HEIGHT_DP = 48f
internal const val PICKER_GRID_GAP_DP = 6f

/**
 * Computes how many complete 3-column option rows fit cleanly without mid-card vertical clipping
 * inside [modalInteriorHeightDp] on `1280×720 @ 213 dpi` (`~370dp` interior).
 */
internal fun computePickerVisibleFullRows(
    modalInteriorHeightDp: Float,
    hasPresetRow: Boolean
): Int {
    val chromeDp = PICKER_HEADER_HEIGHT_DP +
        PICKER_HEADER_GAP_DP +
        (if (hasPresetRow) PICKER_PRESET_ROW_DP + PICKER_SECTION_GAP_DP else 0f) +
        PICKER_SLOT_ROW_DP +
        PICKER_SECTION_GAP_DP
    val gridAvailableDp = (modalInteriorHeightDp - chromeDp).coerceAtLeast(0f)
    if (gridAvailableDp < PICKER_TILE_HEIGHT_DP) return 0
    return ((gridAvailableDp + PICKER_GRID_GAP_DP) / (PICKER_TILE_HEIGHT_DP + PICKER_GRID_GAP_DP)).toInt()
}

internal fun obdMetricSubtitleRu(kind: ObdMetricKind): String = when (kind) {
    ObdMetricKind.COOLANT_TEMP -> "°C • Охлаждение ДВС"
    ObdMetricKind.BATTERY_VOLTS -> "В • Бортсеть"
    ObdMetricKind.ENGINE_RPM -> "об/мин • Тахометр"
    ObdMetricKind.OBD_SPEED -> "км/ч • Скорость ЭБУ"
    ObdMetricKind.INTAKE_TEMP -> "°C • Воздух на впуске"
    ObdMetricKind.ENGINE_LOAD -> "% • Расчётная нагрузка"
    ObdMetricKind.THROTTLE_POS -> "% • Положение заслонки"
    ObdMetricKind.INTAKE_MAP -> "кПа • Впускной коллектор"
    ObdMetricKind.TIMING_ADVANCE -> "° • Угол опережения"
    ObdMetricKind.SHORT_FUEL_TRIM -> "% • Краткосроч. топливо"
    ObdMetricKind.OBD_DIST_DTC -> "км • После сброса DTC"
    ObdMetricKind.DTC_STATUS -> "ЭБУ • Ошибки MIL"
    ObdMetricKind.GPS_ODOMETER -> "км • Одометр GPS"
    ObdMetricKind.OIL_REMAINING -> "км • Остаток до ТО"
    ObdMetricKind.TRIP_DISTANCE -> "км • Текущая поездка"
}

internal fun quickActionSubtitleRu(kind: QuickActionKind): String = when (kind) {
    QuickActionKind.ZLINK -> "Android Auto / CarPlay"
    QuickActionKind.YANDEX_MAPS -> "Яндекс Навигатор"
    QuickActionKind.YANDEX_MUSIC -> "Яндекс Музыка"
    QuickActionKind.BT_AUDIO -> "Поток Bluetooth A2DP"
    QuickActionKind.RADIO_FM -> "Штатный тюнер FM"
    QuickActionKind.CAR_SCANNER -> "Диагностика ELM327"
    QuickActionKind.DSP -> "Эквалайзер и звук ГУ"
    QuickActionKind.SETTINGS -> "Скин, цвета и система"
    QuickActionKind.NIGHT_HIGHWAY -> "Чёрный экран трассы"
    QuickActionKind.TOGGLE_DAY_NIGHT -> "Смена темы День/Ночь"
    QuickActionKind.APP_DRAWER -> "Все приложения ГУ"
    QuickActionKind.REFRESH_WEATHER -> "Запрос прогноза по 4G"
    QuickActionKind.SAVED_PLACES -> "Избранные точки и маршруты"
    QuickActionKind.ROUTE_HOME -> "Быстрый маршрут до «Дом»"
}

internal fun tripCellSubtitleRu(kind: TripCellKind): String = when (kind) {
    TripCellKind.TRIP_DISTANCE -> "км • Текущая поездка"
    TripCellKind.TRIP_TIME -> "ч:м • В пути"
    TripCellKind.AVG_MAX_SPEED -> "км/ч • Средн. и макс."
    TripCellKind.ODOMETER -> "км • Общий одометр"
    TripCellKind.OIL_REMAINING -> "км • До замены масла"
    TripCellKind.MOTO_HOURS -> "мч • Моточасы ДВС"
    TripCellKind.COOLANT_TEMP -> "°C • Охлаждение ДВС"
    TripCellKind.BATTERY_VOLTS -> "В • Бортсеть"
    TripCellKind.ENGINE_RPM -> "об/мин • Тахометр"
    TripCellKind.OBD_SPEED -> "км/ч • Скорость ЭБУ"
    TripCellKind.OBD_DIST_DTC -> "км • После сброса DTC"
}

internal fun speedoSubMetricSubtitleRu(metric: SpeedoSubMetric): String = when (metric) {
    SpeedoSubMetric.GNSS_STATUS -> "GPS • Спутники и фикс"
    SpeedoSubMetric.COOLANT_BATTERY -> "°C / В • OBD-II ДВС"
    SpeedoSubMetric.ENGINE_RPM -> "об/мин • Тахометр ЭБУ"
    SpeedoSubMetric.TRIP_DISTANCE -> "км • Текущая поездка"
    SpeedoSubMetric.OIL_REMAINING -> "км • До замены масла"
    SpeedoSubMetric.TRIP_TIME -> "ч:м • Время в пути"
    SpeedoSubMetric.OBD_DIST_DTC -> "км • После сброса DTC"
}

@Immutable
sealed interface WidgetPickerTarget {
    data class ObdGauges(val initialSlot: Int = 0) : WidgetPickerTarget
    data class TripComputer(val initialSection: Int = 0, val initialSlot: Int = 0) : WidgetPickerTarget
    data object Speedometer : WidgetPickerTarget
    data class QuickActions(val initialSlot: Int = 0) : WidgetPickerTarget
    data object Weather : WidgetPickerTarget
}

@Immutable
internal data class PickerOption(
    val title: String,
    val subtitle: String,
    val badge: String? = null,
    val isSelectedForActiveSlot: Boolean = false,
    val isAssignedElsewhere: Boolean = false,
    val showCheckBadge: Boolean = false,
    val leadingIcon: CockpitIcon? = null,
    val leadingIconTint: Color = Color.Unspecified,
    val onSelect: () -> Unit
)

internal fun assignObdGaugeSlot(prefs: WidgetPrefs, slotIndex: Int, item: ObdMetricKind): WidgetPrefs =
    prefs.copy(obdGaugeSlots = WidgetMetricsEngine.assignSlot(prefs.obdGaugeSlots, slotIndex, item))

internal fun assignTripCellSlot(prefs: WidgetPrefs, slotIndex: Int, item: TripCellKind): WidgetPrefs =
    prefs.copy(tripCells = WidgetMetricsEngine.assignSlot(prefs.tripCells, slotIndex, item))

internal fun assignTripObdStripSlot(prefs: WidgetPrefs, slotIndex: Int, item: ObdMetricKind): WidgetPrefs =
    prefs.copy(tripObdStripSlots = WidgetMetricsEngine.assignSlot(prefs.tripObdStripSlots, slotIndex, item))

internal fun assignQuickActionSlot(prefs: WidgetPrefs, slotIndex: Int, item: QuickActionKind): WidgetPrefs =
    prefs.copy(quickActionSlots = WidgetMetricsEngine.assignSlot(prefs.quickActionSlots, slotIndex, item))

/**
 * Unified 100%-opaque PowerVR-HSR-friendly slot & metric picker overlay for all 5 customizable
 * dashboard widgets (`ObdGauges`, `TripComputer`, `Speedometer`, `QuickActions`, `Weather`).
 * Features outlined tonal presets distinct from solid active-slot tabs, 4 full visible OBD rows
 * without mid-card slicing on 1280×720, zero-FBO scroll edge cues, and descriptive unit subtitles.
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
    val haptic = LocalHapticFeedback.current
    val safePrefs = remember(widgetPrefs) { WidgetMetricsEngine.sanitize(widgetPrefs) }
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    var resetHint by remember { mutableStateOf(false) }
    LaunchedEffect(resetHint) {
        if (resetHint) {
            delay(1_800L)
            resetHint = false
        }
    }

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
            .background(palette.modalScrim)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.modalCardBg, PickerModalShape)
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
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(if (resetHint) palette.accentSoft else palette.cardElevated, PickerPillShape)
                            .border(
                                if (resetHint) 1.5.dp else 1.dp,
                                if (resetHint) palette.accent else palette.interactiveControlBorder,
                                PickerPillShape
                            )
                            .destructiveHoldClickable(
                                shape = PickerPillShape,
                                holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                                role = Role.Button,
                                contentDescription = "Сбросить настройки виджета, удерживайте 1 секунду",
                                onShortTap = { resetHint = true },
                                onHoldConfirmed = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    resetHint = false
                                    onResetTarget()
                                }
                            )
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText(
                            text = if (resetHint) "Удерж. 1с" else "Сброс",
                            color = if (resetHint) palette.accentText else palette.textPrimary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(rememberAccentSheenBrush(palette), PickerPillShape)
                            .border(1.dp, palette.accent, PickerPillShape)
                            .shapeClickable(PickerPillShape, role = Role.Button, contentDescription = "Закрыть настройку виджета") {
                                onClose()
                            }
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                        LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    }
                }
            }

            Spacer(Modifier.height(PICKER_HEADER_GAP_DP.dp))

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

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(PICKER_SECTION_GAP_DP.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText("Пресеты:", color = palette.textSecondary, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            for (preset in ObdGaugePreset.entries) {
                PresetTonalChip(preset.labelRu, slots == preset.slots, Modifier.weight(1f)) {
                    onUpdateWidgetPrefs { it.copy(obdGaugeSlots = preset.slots) }
                }
            }
        }

        SlotSelectorStrip(slots.mapIndexed { idx, k -> "Слот ${idx + 1}: ${k.shortRu}" }, selectedSlot) { selectedSlot = it }

        val options = remember(slots, selectedSlot, onUpdateWidgetPrefs) {
            buildSlotOptions(
                entries = ObdMetricKind.entries,
                currentSlots = slots,
                selectedSlot = selectedSlot,
                titleOf = { it.titleRu },
                subtitleOf = ::obdMetricSubtitleRu
            ) { item -> onUpdateWidgetPrefs { cur -> assignObdGaugeSlot(cur, selectedSlot, item) } }
        }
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

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(PICKER_SECTION_GAP_DP.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PresetTonalChip("Ячейки поездки (3)", section == 0, Modifier.weight(1f)) { section = 0 }
            PresetTonalChip("OBD-строка (2)", section == 1, Modifier.weight(1f)) { section = 1 }
        }

        if (section == 0) {
            SlotSelectorStrip(tripCells.mapIndexed { idx, k -> "Ячейка ${idx + 1}: ${k.shortRu}" }, tripSlot) { tripSlot = it }
            val options = remember(tripCells, tripSlot, onUpdateWidgetPrefs) {
                buildSlotOptions(
                    entries = TripCellKind.entries,
                    currentSlots = tripCells,
                    selectedSlot = tripSlot,
                    titleOf = { it.titleRu },
                    subtitleOf = ::tripCellSubtitleRu
                ) { item -> onUpdateWidgetPrefs { cur -> assignTripCellSlot(cur, tripSlot, item) } }
            }
            MetricPickerGrid(options, Modifier.weight(1f).fillMaxWidth())
        } else {
            SlotSelectorStrip(obdStripSlots.mapIndexed { idx, k -> "OBD-строка ${idx + 1}: ${k.shortRu}" }, stripSlot) { stripSlot = it }
            val options = remember(obdStripSlots, stripSlot, onUpdateWidgetPrefs) {
                buildSlotOptions(
                    entries = ObdMetricKind.entries,
                    currentSlots = obdStripSlots,
                    selectedSlot = stripSlot,
                    titleOf = { it.titleRu },
                    subtitleOf = ::obdMetricSubtitleRu
                ) { item -> onUpdateWidgetPrefs { cur -> assignTripObdStripSlot(cur, stripSlot, item) } }
            }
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
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    option = PickerOption(src.labelRu, desc, isSelectedForActiveSlot = active, showCheckBadge = active) {
                        onUpdateWidgetPrefs { it.copy(speedSource = src) }
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        LacettiText("Дополнительная строка под скоростью", color = palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        val options = remember(subMetric, onUpdateWidgetPrefs) {
            SpeedoSubMetric.entries.map { metric ->
                val active = subMetric == metric
                PickerOption(metric.titleRu, speedoSubMetricSubtitleRu(metric), isSelectedForActiveSlot = active, showCheckBadge = active) {
                    onUpdateWidgetPrefs { it.copy(speedoSubMetric = metric) }
                }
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
    val palette = LocalLacettiPalette.current
    var selectedSlot by remember(initialSlot) {
        mutableIntStateOf(initialSlot.coerceIn(0, WidgetPrefs.QUICK_ACTION_SLOT_COUNT - 1))
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(PICKER_SECTION_GAP_DP.dp)) {
        SlotSelectorStrip(slots.mapIndexed { idx, k -> "Кнопка ${idx + 1}: ${k.titleRu}" }, selectedSlot) { selectedSlot = it }
        val options = remember(slots, selectedSlot, palette, onUpdateWidgetPrefs) {
            buildSlotOptions(
                entries = QuickActionKind.entries,
                currentSlots = slots,
                selectedSlot = selectedSlot,
                titleOf = { it.titleRu },
                subtitleOf = ::quickActionSubtitleRu,
                iconOf = ::quickActionIcon,
                iconTintOf = { quickActionIconTint(it, palette) }
            ) { item -> onUpdateWidgetPrefs { cur -> assignQuickActionSlot(cur, selectedSlot, item) } }
        }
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
    val scrollState = rememberScrollState()
    Box(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(end = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LacettiText("Нижняя информационная строка погоды", color = palette.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            for (mode in WeatherDetailMode.entries) {
                val active = detailMode == mode
                val preview = when (mode) {
                    WeatherDetailMode.RANGE_AND_WIND -> "${mode.subtitleRu} • напр. −5°..+2° • Ветер 12 км/ч"
                    WeatherDetailMode.FEELS_AND_HUMIDITY -> "${mode.subtitleRu} • напр. Ощущ. −9° • Влажн. 74%"
                    WeatherDetailMode.PRESSURE_AND_WIND -> "${mode.subtitleRu} • напр. 760 мм • Ветер 12 км/ч"
                }
                PickerOptionCard(
                    option = PickerOption(mode.labelRu, preview, isSelectedForActiveSlot = active, showCheckBadge = active) {
                        onUpdateWidgetPrefs { it.copy(weatherDetailMode = mode) }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        ScrollEdgeOverlay(
            scrollState = scrollState,
            fadeColor = palette.modalCardBg,
            indicatorColor = palette.accentText,
            modifier = Modifier.matchParentSize()
        )
    }
}

internal fun <T> buildSlotOptions(
    entries: List<T>,
    currentSlots: List<T>,
    selectedSlot: Int,
    titleOf: (T) -> String,
    subtitleOf: (T) -> String,
    iconOf: ((T) -> CockpitIcon)? = null,
    iconTintOf: ((T) -> Color)? = null,
    onSelectItem: (T) -> Unit
): List<PickerOption> = entries.map { item ->
    val assignedIdx = currentSlots.indexOf(item)
    PickerOption(
        title = titleOf(item),
        subtitle = subtitleOf(item),
        badge = if (assignedIdx >= 0) "#${assignedIdx + 1}" else null,
        isSelectedForActiveSlot = assignedIdx == selectedSlot,
        isAssignedElsewhere = assignedIdx >= 0 && assignedIdx != selectedSlot,
        leadingIcon = iconOf?.invoke(item),
        leadingIconTint = iconTintOf?.invoke(item) ?: Color.Unspecified,
        onSelect = { onSelectItem(item) }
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

/**
 * Outlined tonal preset chip: visually subordinate to solid active-slot pills so `Слот 1..4`
 * remains the unmistakable primary selector inside the picker modal.
 */
@Composable
private fun PresetTonalChip(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .heightIn(min = PICKER_PRESET_ROW_DP.dp)
            .background(if (selected) palette.accentSoft else palette.cardElevated, PickerPillShape)
            .border(if (selected) 1.5.dp else 1.dp, if (selected) palette.accent else palette.interactiveControlBorder, PickerPillShape)
            .shapeClickable(PickerPillShape, role = Role.Tab, contentDescription = label, selected = selected) { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (selected) palette.accentText else palette.textPrimary,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun PickerTogglePill(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .heightIn(min = PICKER_SLOT_ROW_DP.dp)
            .background(if (selected) palette.accent else palette.cardElevated, PickerPillShape)
            .border(if (selected) 1.5.dp else 1.dp, if (selected) palette.accent else palette.interactiveControlBorder, PickerPillShape)
            .shapeClickable(PickerPillShape, role = Role.Tab, contentDescription = label, selected = selected) { onClick() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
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
    val palette = LocalLacettiPalette.current
    val scrollState = rememberScrollState()
    val rows = remember(options) { options.chunked(3) }
    Box(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(end = 6.dp),
            verticalArrangement = Arrangement.spacedBy(PICKER_GRID_GAP_DP.dp)
        ) {
            for (rowOptions in rows) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (opt in rowOptions) {
                        PickerOptionCard(opt, Modifier.weight(1f))
                    }
                    repeat(3 - rowOptions.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        ScrollEdgeOverlay(
            scrollState = scrollState,
            fadeColor = palette.modalCardBg,
            indicatorColor = palette.accentText,
            modifier = Modifier.matchParentSize()
        )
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
    val badgeDisplay = when {
        option.badge == null -> ""
        option.isAssignedElsewhere -> "⇄ ${option.badge}"
        else -> option.badge
    }
    val cardDesc = if (option.isAssignedElsewhere && option.badge != null) {
        "${option.title}, ${option.subtitle}, поменять местами со слотом ${option.badge}"
    } else {
        "${option.title}, ${option.subtitle}"
    }
    Row(
        modifier = modifier
            .heightIn(min = CockpitMetrics.MODAL_ROW_MIN_DP)
            .background(bg, PickerTileShape)
            .border(if (option.isSelectedForActiveSlot) 1.5.dp else 1.dp, border, PickerTileShape)
            .shapeClickable(
                shape = PickerTileShape,
                role = Role.RadioButton,
                contentDescription = cardDesc,
                selected = option.isSelectedForActiveSlot
            ) { option.onSelect() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (option.leadingIcon != null) {
            val tint = if (option.leadingIconTint == Color.Unspecified) palette.accentText else option.leadingIconTint
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(palette.cardBg, PickerIconWellShape)
                    .border(1.dp, palette.cardBorder, PickerIconWellShape),
                contentAlignment = Alignment.Center
            ) {
                CockpitVectorIcon(icon = option.leadingIcon, tint = tint, size = 15.dp, strokeWidth = 1.6.dp)
            }
            Spacer(Modifier.width(8.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            LacettiText(option.title, color = palette.textHero, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LacettiText(option.subtitle, color = palette.textSecondary, fontSize = 10.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (option.badge != null || option.showCheckBadge) {
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .background(if (option.isSelectedForActiveSlot) palette.accent else palette.cardBg, PickerBadgeShape)
                    .border(1.dp, if (option.isSelectedForActiveSlot) palette.accent else palette.cardBorder, PickerBadgeShape)
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                contentAlignment = Alignment.Center
            ) {
                if (option.showCheckBadge) {
                    CockpitVectorIcon(
                        icon = CockpitIcon.CHECK,
                        tint = if (option.isSelectedForActiveSlot) palette.onAccent else palette.accentText,
                        size = 12.dp,
                        strokeWidth = 2.dp
                    )
                } else {
                    LacettiText(
                        text = badgeDisplay,
                        color = if (option.isSelectedForActiveSlot) palette.onAccent else palette.accentText,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        tabularNums = true
                    )
                }
            }
        }
    }
}
