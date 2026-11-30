package tools.hulauncher.ui.screens

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SafetyUiState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.MediaCardStyle
import tools.hulauncher.ui.components.rememberDriveLockActive
import tools.hulauncher.ui.components.rememberSpecularBorderBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val NightClockShape = RoundedCornerShape(10.dp)

/**
 * Flagship Skin #3: Night Drive (Classic 2-Column Driver Cockpit for 961.5 × 414.75dp net height).
 * Features 46dp header chips with vector Sun/Moon icon, tabular clock, 0..10 responsive split,
 * and 54dp bottom automotive dock (48dp touch targets) above EasyRemind.
 */
@Composable
fun NightDriveScreen(
    state: DashboardState,
    onAction: (DashboardAction) -> Unit,
    tileRepository: TileRepository,
    appWidgetHost: AppWidgetHost?,
    appWidgetManager: AppWidgetManager?
) {
    val palette = LocalLacettiPalette.current
    val visibleSlots = remember(state.prefs.skin, state.prefs.slotsBySkin) {
        state.prefs.slotsForCurrentSkin().filter { it.visible }
    }
    val visibleOrder = remember(visibleSlots) { visibleSlots.map { it.type } }
    val mapVisible = remember(visibleSlots) { visibleSlots.any { it.type == WidgetType.MAP_3D } }

    val heroSlot = visibleSlots.firstOrNull()
    val otherSlots = if (heroSlot != null) visibleSlots.drop(1) else emptyList()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            NightDriveClockLeaf(
                vehicleName = state.prefs.vehicleName,
                onClickClock = { onAction(DashboardAction.EnterNightHighway) },
                modifier = Modifier.weight(1f, fill = false)
            )

            HeaderNavOrFallback(
                showNavWhenPresent = !mapVisible,
                navFlow = state.navFlow,
                onOpenYandexMaps = { onAction(DashboardAction.OpenActiveRouteInYandex) },
                navManeuverBitmapFlow = state.navManeuverBitmapFlow,
                modifier = Modifier.widthIn(min = 250.dp, max = 380.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    NightDriveObdBadgeLeaf(
                        obdFlow = state.obdFlow,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) }
                    )
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                            .background(palette.cardBg, NightClockShape)
                            .border(1.dp, rememberSpecularBorderBrush(palette), NightClockShape)
                            .shapeClickable(
                                shape = NightClockShape,
                                role = Role.Button,
                                contentDescription = if (palette.isNight) "Переключить на дневной режим" else "Переключить на ночной режим",
                                onLongClick = { onAction(DashboardAction.ResetDayNightAuto) },
                                onClick = { onAction(DashboardAction.ToggleDayNight) }
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(
                            icon = if (palette.isNight) CockpitIcon.MOON else CockpitIcon.SUN,
                            tint = palette.accentText,
                            size = 15.dp,
                            strokeWidth = 1.7.dp
                        )
                        LacettiText(
                            text = if (palette.isNight) "Ночь" else "День",
                            color = palette.textPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                    NightDriveWidgetsHeaderChipLeaf(
                        safetyFlow = state.safetyFlow,
                        editMode = state.editMode,
                        onToggleEdit = { onAction(DashboardAction.ToggleEditMode) },
                        onOpenWidgetsTab = { onAction(DashboardAction.OpenCustomizer(initialTab = 1)) }
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (heroSlot == null) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    LacettiText(
                        text = "Все виджеты скрыты — нажмите «Тема» чтобы включить нужные",
                        color = palette.textSecondary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            } else if (otherSlots.isEmpty()) {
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
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                val underHeroCount = when {
                    otherSlots.size >= 7 -> 3
                    otherSlots.size >= 4 -> 2
                    else -> 0
                }
                val leftBottomSlots: List<WidgetSlotConfig> =
                    if (underHeroCount > 0) otherSlots.takeLast(underHeroCount) else emptyList()
                val rightSlots: List<WidgetSlotConfig> =
                    if (underHeroCount > 0) otherSlots.dropLast(underHeroCount) else otherSlots

                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .weight(if (leftBottomSlots.isEmpty()) 0.52f else 0.50f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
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
                                compactMap = false,
                                reorderGroup = visibleOrder,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(
                                        if (leftBottomSlots.isEmpty()) {
                                            1f
                                        } else {
                                            (heroSlot.size.weight * 1.45f).coerceIn(1.35f, 2.20f)
                                        }
                                    )
                            )
                        }

                        if (leftBottomSlots.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(0.78f),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                for (slot in leftBottomSlots) {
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

                    Column(
                        modifier = Modifier
                            .weight(if (leftBottomSlots.isEmpty()) 0.48f else 0.50f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (rightSlots.size <= 3) {
                            for (slot in rightSlots) {
                                val slotWeight = when {
                                    slot.type == WidgetType.QUICK_ACTIONS && rightSlots.size >= 3 -> 0.42f
                                    slot.type == WidgetType.MEDIA -> slot.size.weight.coerceAtLeast(1.18f)
                                    slot.type == WidgetType.RADIO -> slot.size.weight.coerceAtLeast(1.18f)
                                    else -> slot.size.weight
                                }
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
                                            .fillMaxWidth()
                                            .weight(slotWeight)
                                    )
                                }
                            }
                        } else {
                            val head = rightSlots.take(2)
                            val tailRows = rightSlots.drop(2).chunked(2)
                            for (slot in head) {
                                val slotWeight = if (slot.type == WidgetType.QUICK_ACTIONS) {
                                    0.50f
                                } else {
                                    slot.size.weight.coerceAtMost(1.05f)
                                }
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
                                            .fillMaxWidth()
                                            .weight(slotWeight)
                                    )
                                }
                            }
                            for (rowSlots in tailRows) {
                                val singleCardRow = rowSlots.size == 1
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1.12f),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    for (slot in rowSlots) {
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
                                                isVertical = singleCardRow,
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

@Composable
private fun NightDriveWidgetsHeaderChipLeaf(
    safetyFlow: StateFlow<SafetyUiState>,
    editMode: Boolean,
    onToggleEdit: () -> Unit,
    onOpenWidgetsTab: () -> Unit
) {
    if (rememberDriveLockActive(safetyFlow)) return
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val fg = if (editMode) palette.onAccent else palette.textPrimary
    val iconTint = if (editMode) palette.onAccent else palette.accentText
    val borderMod = if (editMode) {
        Modifier.border(1.dp, palette.accent, NightClockShape)
    } else {
        Modifier.border(1.dp, rememberSpecularBorderBrush(palette), NightClockShape)
    }
    Row(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .background(if (editMode) palette.accent else palette.cardBg, NightClockShape)
            .then(borderMod)
            .shapeClickable(
                shape = NightClockShape,
                role = Role.Button,
                contentDescription = if (editMode) "Завершить правку виджетов" else "Виджеты и правка экрана",
                selected = editMode,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onOpenWidgetsTab()
                },
                onClick = onToggleEdit
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CockpitVectorIcon(
            icon = if (editMode) CockpitIcon.CHECK else CockpitIcon.LAYOUT_GRID,
            tint = iconTint,
            size = 15.dp,
            strokeWidth = 1.7.dp
        )
        LacettiText(
            text = if (editMode) "Готово" else "Виджеты",
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

@Composable
private fun NightDriveObdBadgeLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    onClick: () -> Unit
) {
    SharedObdHeaderChipLeaf(
        obdFlow = obdFlow,
        shape = NightClockShape,
        valueSp = 14.5.sp,
        showWhenIdle = false,
        onClick = onClick,
        horizontalPadLive = 11.dp
    )
}

@Composable
private fun NightDriveClockLeaf(
    vehicleName: String,
    onClickClock: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val clock = rememberClockSnapshot(isNight = palette.isNight, vehicleName = vehicleName)
    val cleanVehicle = LauncherPrefs.sanitizeVehicleName(vehicleName)
    val dateLine = if (cleanVehicle.isNotEmpty()) "${clock.dateText} • $cleanVehicle" else clock.dateText
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .shapeClickable(
                shape = NightClockShape,
                role = Role.Button,
                contentDescription = "Открыть режим Ночная трасса"
            ) { onClickClock() }
            .padding(horizontal = 4.dp)
    ) {
        LacettiText(
            text = clock.timeText,
            color = palette.textHero,
            fontSize = 22.sp,
            fontWeight = FontWeight.Black,
            maxLines = 1,
            tabularNums = true
        )
        LacettiText(
            text = dateLine,
            color = palette.textSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
