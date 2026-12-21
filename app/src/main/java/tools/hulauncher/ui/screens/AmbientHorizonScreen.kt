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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.DayNightDecision
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SafetyUiState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.MediaCardStyle
import tools.hulauncher.ui.components.rememberDriveLockActive
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.sheets.AudioMuteHeaderChipLeaf
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val HeaderChipShape = RoundedCornerShape(12.dp)

internal fun formatAmbientHeaderGreeting(greetingRu: String, isNight: Boolean): String =
    if (!isNight && greetingRu.startsWith("Ночной режим")) {
        greetingRu.replaceFirst("Ночной режим", "Доброй ночи")
    } else {
        greetingRu
    }

/**
 * Flagship Skin #1: Ambient Horizon (adapted for 961.5 × 414.75dp net YT5760B cockpit height).
 * - Compact hero tabular clock + Russian time-of-day greeting
 * - 46dp header chips with uniform geometric vector icons + 54dp bottom dock (48dp buttons)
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
    val visibleSlots = remember(state.prefs.skin, state.prefs.slotsBySkin) {
        state.prefs.slotsForCurrentSkin().filter { it.visible }
    }
    val visibleOrder = remember(visibleSlots) { visibleSlots.map { it.type } }
    val mapVisible = remember(visibleSlots) { visibleSlots.any { it.type == WidgetType.MAP_3D } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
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

            HeaderNavOrFallback(
                showNavWhenPresent = !mapVisible,
                navFlow = state.navFlow,
                onOpenYandexMaps = { onAction(DashboardAction.OpenActiveRouteInYandex) },
                navManeuverBitmapFlow = state.navManeuverBitmapFlow,
                obdFlow = state.obdFlow,
                showObdWhenIdle = true,
                pinnedStatus = {
                    ObdHeaderChipLeaf(
                        obdFlow = state.obdFlow,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                        onLongClick = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL)) }
                    )
                }
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AudioMuteHeaderChipLeaf(
                        audioVolumeFlow = state.audioVolumeFlow,
                        shape = HeaderChipShape,
                        onToggleMute = { onAction(DashboardAction.ToggleAudioMute) },
                        onLongPressAudioSheet = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.AUDIO_AND_APPS)) }
                    )
                    HeaderChip(
                        label = if (palette.isNight) "Ночь" else "День",
                        icon = if (palette.isNight) CockpitIcon.MOON else CockpitIcon.SUN,
                        onClick = { onAction(DashboardAction.ToggleDayNight) },
                        onLongClick = { onAction(DashboardAction.ResetDayNightAuto) }
                    )
                    ObdHeaderChipLeaf(
                        obdFlow = state.obdFlow,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                        onLongClick = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL)) }
                    )
                    HeaderChip(
                        label = "DSP Звук",
                        icon = CockpitIcon.EQUALIZER,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.DSP)) }
                    )
                    AmbientWidgetsHeaderChipLeaf(
                        safetyFlow = state.safetyFlow,
                        editMode = state.editMode,
                        onToggleEdit = { onAction(DashboardAction.ToggleEditMode) },
                        onOpenWidgetsTab = { onAction(DashboardAction.OpenCustomizer(initialTab = 1)) }
                    )
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                visibleSlots.isEmpty() -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        LacettiText(
                            text = "Все виджеты скрыты — нажмите «Виджеты» чтобы включить нужные",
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
            .shapeClickable(
                shape = HeaderChipShape,
                role = Role.Button,
                contentDescription = "Открыть режим Ночная трасса"
            ) { onClickClock() }
            .padding(horizontal = 4.dp)
    ) {
        LacettiText(
            text = clock.timeText,
            color = palette.textHero,
            fontSize = 42.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = (-1.2).sp,
            maxLines = 1,
            tabularNums = true
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.padding(bottom = 5.dp)) {
            LacettiText(
                text = formatAmbientHeaderGreeting(clock.greetingRu, palette.isNight),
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
private fun AmbientWidgetsHeaderChipLeaf(
    safetyFlow: StateFlow<SafetyUiState>,
    editMode: Boolean,
    onToggleEdit: () -> Unit,
    onOpenWidgetsTab: () -> Unit
) {
    if (rememberDriveLockActive(safetyFlow)) return
    val haptic = LocalHapticFeedback.current
    HeaderChip(
        label = if (editMode) "Готово" else "Виджеты",
        icon = if (editMode) CockpitIcon.CHECK else CockpitIcon.LAYOUT_GRID,
        accent = editMode,
        onLongClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onOpenWidgetsTab()
        },
        onClick = onToggleEdit
    )
}

@Composable
private fun ObdHeaderChipLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {}
) {
    SharedObdHeaderChipLeaf(
        obdFlow = obdFlow,
        shape = HeaderChipShape,
        valueSp = 15.5.sp,
        showWhenIdle = true,
        onClick = onClick,
        onLongClick = onLongClick
    )
}

@Composable
private fun HeaderChip(
    label: String,
    icon: CockpitIcon? = null,
    accent: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val fg = if (accent) palette.onAccent else palette.textPrimary
    val borderMod = if (accent) {
        Modifier.border(1.dp, palette.accent, HeaderChipShape)
    } else {
        Modifier.border(1.dp, palette.interactiveControlBorder, HeaderChipShape)
    }
    Row(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .background(if (accent) palette.accent else palette.cardBg, HeaderChipShape)
            .then(borderMod)
            .shapeClickable(HeaderChipShape, role = Role.Button, contentDescription = label, onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            CockpitVectorIcon(icon = icon, tint = if (accent) palette.onAccent else palette.accentText, size = 15.dp, strokeWidth = 1.7.dp)
        }
        LacettiText(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}
