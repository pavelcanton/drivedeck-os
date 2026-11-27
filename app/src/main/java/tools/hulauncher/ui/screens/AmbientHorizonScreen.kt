package tools.hulauncher.ui.screens

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.CoolantThermalZone
import tools.hulauncher.domain.DayNightDecision
import tools.hulauncher.domain.EngineThermalMonitor
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.MediaCardStyle
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val HeaderChipShape = RoundedCornerShape(12.dp)

/**
 * Flagship Skin #1: Ambient Horizon (adapted for 961.5 × 414.75dp net YT5760B cockpit height:
 * 480.75dp content minus 8dp top and 58dp bottom [52dp EasyRemind + 6dp padding]).
 * - Compact hero clock + Russian time-of-day greeting
 * - Default 4-widget layout: Left Hero 3D Map + Right full-width Big Media on top + Weather & Speedo below
 * - Handles 0..10 visible widgets cleanly without clipping or dropping slots
 */
@Composable
fun AmbientHorizonScreen(
    state: DashboardState,
    onAction: (DashboardAction) -> Unit,
    tileRepository: TileRepository,
    appWidgetHost: AppWidgetHost?,
    appWidgetManager: AppWidgetManager?
) {
    val palette = LocalLacettiPalette.current
    val visibleSlots = state.prefs.slotsForCurrentSkin().filter { it.visible }
    val visibleOrder = remember(visibleSlots) { visibleSlots.map { it.type } }
    val mapVisible = visibleSlots.any { it.type == WidgetType.MAP_3D }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Compact Atmospheric Hero Header (~48dp tall so widget deck retains ~300dp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            AmbientClockHeaderLeaf(
                dayNight = state.dayNight,
                vehicleName = state.prefs.vehicleName,
                onClickClock = { onAction(DashboardAction.EnterNightHighway) },
                modifier = Modifier.weight(1f, fill = false)
            )

            Spacer(Modifier.width(10.dp))

            // If 3D Map is hidden in Ambient, show live Turn-by-Turn banner directly in the header leaf
            HeaderNavOrFallback(
                showNavWhenPresent = !mapVisible,
                navFlow = state.navFlow,
                onOpenYandexMaps = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MAPS)) },
                modifier = Modifier.widthIn(min = 260.dp, max = 380.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HeaderChip(
                        label = if (palette.isNight) "🌙 Ночь" else "☀ День",
                        onClick = { onAction(DashboardAction.ToggleDayNight) },
                        onLongClick = { onAction(DashboardAction.ResetDayNightAuto) }
                    )
                    ObdHeaderChipLeaf(
                        obdFlow = state.obdFlow,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) }
                    )
                    HeaderChip(
                        label = "DSP Звук",
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.DSP)) }
                    )
                    // Keep strictly ONE accent "✓ Готово" button (in bottom dock) during Edit Mode
                    HeaderChip(
                        label = if (state.editMode) "Настроить" else "Виджеты",
                        accent = false,
                        onClick = { onAction(DashboardAction.OpenCustomizer(initialTab = 1)) }
                    )
                }
            }
        }

        // Modular Responsive Widget Deck (supports 0..10 visible widgets cleanly)
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                visibleSlots.isEmpty() -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        LacettiText(
                            text = "Все виджеты скрыты — нажмите «⚙ Тема» чтобы включить нужные",
                            color = palette.textSecondary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                visibleSlots.size <= 3 -> {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        for (slot in visibleSlots) {
                            key(slot.type) {
                                ModularWidgetSlot(
                                    slot = slot,
                                    state = state,
                                    onAction = onAction,
                                    tileRepository = tileRepository,
                                    appWidgetHost = appWidgetHost,
                                    appWidgetManager = appWidgetManager,
                                    mediaStyle = MediaCardStyle.GLASS,
                                    reorderGroup = visibleOrder,
                                    modifier = Modifier
                                        .weight(slot.size.weight)
                                        .fillMaxHeight()
                                )
                            }
                        }
                    }
                }
                visibleSlots.size <= 6 -> {
                    val heroSlot = visibleSlots.first()
                    val secondary = visibleSlots.drop(1)
                    // Default 4-widget layout (secondary.size == 3): full-width MEDIA on top + WEATHER & SPEEDO below
                    val topRow: List<WidgetSlotConfig>
                    val bottomRow: List<WidgetSlotConfig>
                    if (secondary.size == 3) {
                        topRow = secondary.take(1)
                        bottomRow = secondary.drop(1)
                    } else {
                        val split = secondary.size / 2
                        topRow = secondary.take(split)
                        bottomRow = secondary.drop(split)
                    }

                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        key(heroSlot.type) {
                            ModularWidgetSlot(
                                slot = heroSlot,
                                state = state,
                                onAction = onAction,
                                tileRepository = tileRepository,
                                appWidgetHost = appWidgetHost,
                                appWidgetManager = appWidgetManager,
                                mediaStyle = MediaCardStyle.GLASS,
                                reorderGroup = visibleOrder,
                                modifier = Modifier
                                    .weight((heroSlot.size.weight * 0.72f).coerceIn(0.78f, 1.28f))
                                    .fillMaxHeight()
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1.15f)
                                .fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(if (secondary.size == 3) 1.22f else 1.05f)
                                    .fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                for (slot in topRow) {
                                    key(slot.type) {
                                        ModularWidgetSlot(
                                            slot = slot,
                                            state = state,
                                            onAction = onAction,
                                            tileRepository = tileRepository,
                                            appWidgetHost = appWidgetHost,
                                            appWidgetManager = appWidgetManager,
                                            mediaStyle = MediaCardStyle.GLASS,
                                            compactMap = true,
                                            reorderGroup = visibleOrder,
                                            modifier = Modifier
                                                .weight(slot.size.weight)
                                                .fillMaxHeight()
                                        )
                                    }
                                }
                            }
                            if (bottomRow.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .weight(0.95f)
                                        .fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    for (slot in bottomRow) {
                                        key(slot.type) {
                                            ModularWidgetSlot(
                                                slot = slot,
                                                state = state,
                                                onAction = onAction,
                                                tileRepository = tileRepository,
                                                appWidgetHost = appWidgetHost,
                                                appWidgetManager = appWidgetManager,
                                                mediaStyle = MediaCardStyle.GLASS,
                                                compactMap = true,
                                                reorderGroup = visibleOrder,
                                                modifier = Modifier
                                                    .weight(slot.size.weight)
                                                    .fillMaxHeight()
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                    // 7..10 visible widgets: 2 stacked on left + 2 balanced rows on right so zero widgets are dropped
                    val leftSlots = visibleSlots.take(2)
                    val rightSlots = visibleSlots.drop(2)
                    val topCount = (rightSlots.size + 1) / 2
                    val topRow = rightSlots.take(topCount)
                    val bottomRow = rightSlots.drop(topCount)

                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(0.92f)
                                .fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for (slot in leftSlots) {
                                key(slot.type) {
                                    ModularWidgetSlot(
                                        slot = slot,
                                        state = state,
                                        onAction = onAction,
                                        tileRepository = tileRepository,
                                        appWidgetHost = appWidgetHost,
                                        appWidgetManager = appWidgetManager,
                                        mediaStyle = MediaCardStyle.GLASS,
                                        compactMap = true,
                                        isVertical = true,
                                        reorderGroup = visibleOrder,
                                        modifier = Modifier
                                            .weight(slot.size.weight)
                                            .fillMaxWidth()
                                    )
                                }
                            }
                        }

                        Column(
                            modifier = Modifier
                                .weight(1.42f)
                                .fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                for (slot in topRow) {
                                    key(slot.type) {
                                        ModularWidgetSlot(
                                            slot = slot,
                                            state = state,
                                            onAction = onAction,
                                            tileRepository = tileRepository,
                                            appWidgetHost = appWidgetHost,
                                            appWidgetManager = appWidgetManager,
                                            mediaStyle = MediaCardStyle.GLASS,
                                            compactMap = true,
                                            reorderGroup = visibleOrder,
                                            modifier = Modifier
                                                .weight(slot.size.weight)
                                                .fillMaxHeight()
                                        )
                                    }
                                }
                            }
                            if (bottomRow.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    for (slot in bottomRow) {
                                        key(slot.type) {
                                            ModularWidgetSlot(
                                                slot = slot,
                                                state = state,
                                                onAction = onAction,
                                                tileRepository = tileRepository,
                                                appWidgetHost = appWidgetHost,
                                                appWidgetManager = appWidgetManager,
                                                mediaStyle = MediaCardStyle.GLASS,
                                                compactMap = true,
                                                reorderGroup = visibleOrder,
                                                modifier = Modifier
                                                    .weight(slot.size.weight)
                                                    .fillMaxHeight()
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        BottomAutomotiveDock(
            editMode = state.editMode,
            onAction = onAction
        )
    }
}

/**
 * Isolated minute-tick clock leaf so clock updates never recompose the widget deck or dock.
 */
@Composable
private fun AmbientClockHeaderLeaf(
    dayNight: DayNightDecision,
    vehicleName: String,
    onClickClock: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val clock = rememberClockSnapshot(isNight = palette.isNight, vehicleName = vehicleName)
    Row(
        verticalAlignment = Alignment.Bottom,
        modifier = modifier
            .shapeClickable(HeaderChipShape) { onClickClock() }
            .padding(horizontal = 4.dp)
    ) {
        LacettiText(
            text = clock.timeText,
            color = palette.textHero,
            fontSize = 42.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = (-1.2).sp,
            maxLines = 1
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.padding(bottom = 5.dp)) {
            LacettiText(
                text = clock.greetingRu,
                color = palette.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            LacettiText(
                text = "${clock.dateText} • ${if (palette.isNight) "Ночь" else "День"} (${dayNight.source.labelRu})",
                color = palette.textSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ObdHeaderChipLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val obd by obdFlow.collectAsStateWithLifecycle()
    val hasData = obd.hasLiveReadings
    val abnormal = obd.isAlerting
    val hasMil = hasData && (obd.milOn == true || (obd.dtcCount ?: 0) > 0)
    val zone = if (hasData) EngineThermalMonitor.classifyCoolant(obd.coolantTempC) else null
    val coolantColor = when {
        abnormal -> palette.onDanger
        zone == CoolantThermalZone.COLD -> palette.cold
        zone == CoolantThermalZone.WARM -> palette.warning
        zone == CoolantThermalZone.OVERHEAT -> palette.danger
        else -> palette.textHero
    }
    val valueColor = if (abnormal) palette.onDanger else palette.textHero
    val sepColor = if (abnormal) palette.onDanger.copy(alpha = 0.70f) else palette.textSecondary
    val borderColor = when {
        abnormal || hasMil -> palette.danger
        zone == CoolantThermalZone.COLD -> palette.cold.copy(alpha = 0.75f)
        zone == CoolantThermalZone.WARM -> palette.warning.copy(alpha = 0.80f)
        hasData -> palette.accent.copy(alpha = 0.75f)
        else -> palette.cardBorder
    }

    Row(
        modifier = Modifier
            .background(if (abnormal) palette.danger else palette.cardBg, HeaderChipShape)
            .border(width = if (hasData) 1.5.dp else 1.dp, color = borderColor, shape = HeaderChipShape)
            .shapeClickable(HeaderChipShape) { onClick() }
            .padding(horizontal = if (hasData) 12.dp else 11.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!hasData) {
            LacettiText("OBD / Сканер", color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        } else {
            val coolant = obd.coolantText
            val volts = obd.batteryText
            if (coolant != null) {
                LacettiText("ОЖ $coolant", color = coolantColor, fontSize = 15.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            }
            if (coolant != null && volts != null) {
                LacettiText("•", color = sepColor, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            if (volts != null) {
                LacettiText("АКБ $volts", color = valueColor, fontSize = 15.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            }
            if (coolant == null && volts == null && obd.rpmText != null) {
                LacettiText(obd.rpmText!!, color = valueColor, fontSize = 15.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            }
            if (hasMil) {
                val milLabel = (obd.dtcCount ?: 0).let { if (it > 0) "CHECK:$it" else "CHECK" }
                val milBg = if (abnormal) palette.onDanger.copy(alpha = 0.22f) else palette.danger
                Box(
                    modifier = Modifier
                        .background(milBg, RoundedCornerShape(6.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                ) {
                    LacettiText(milLabel, color = palette.onDanger, fontSize = 9.5.sp, fontWeight = FontWeight.Black, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun HeaderChip(
    label: String,
    accent: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = Modifier
            .background(if (accent) palette.accent else palette.cardBg, HeaderChipShape)
            .border(1.dp, if (accent) palette.accent else palette.cardBorder, HeaderChipShape)
            .shapeClickable(HeaderChipShape, onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        LacettiText(
            text = label,
            color = if (accent) palette.onAccent else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}
