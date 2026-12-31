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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.CoolantThermalZone
import tools.hulauncher.domain.EngineThermalMonitor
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
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val TeyesRailShape = RoundedCornerShape(20.dp)
private val RailTileShape = RoundedCornerShape(12.dp)

internal fun partitionTeyesColumns(
    visibleSlots: List<WidgetSlotConfig>
): Pair<List<WidgetSlotConfig>, List<WidgetSlotConfig>> {
    val leftCount = when {
        visibleSlots.size <= 1 -> visibleSlots.size
        visibleSlots.size <= 3 -> 1
        visibleSlots.size == 4 -> 2
        else -> 3
    }
    return visibleSlots.take(leftCount) to visibleSlots.drop(leftCount)
}

internal fun resolveTeyesColumnWeights(leftCount: Int, rightCount: Int): Pair<Float, Float> = when {
    leftCount <= 0 -> 0f to 1f
    rightCount <= 0 -> 1f to 0f
    rightCount >= 4 -> 0.38f to 0.62f
    else -> 0.44f to 0.56f
}

@Immutable
internal data class TeyesRailEditSlotSpec(
    val icon: CockpitIcon,
    val label: String,
    val highlighted: Boolean,
    val contentDesc: String,
    val action: DashboardAction
)

internal fun resolveTeyesRailEditSlot(
    driveLockActive: Boolean,
    editMode: Boolean
): TeyesRailEditSlotSpec = when {
    driveLockActive -> TeyesRailEditSlotSpec(
        icon = CockpitIcon.STAR_FILLED,
        label = "Места",
        highlighted = false,
        contentDesc = "Избранные места",
        action = DashboardAction.OpenSavedPlaces
    )
    editMode -> TeyesRailEditSlotSpec(
        icon = CockpitIcon.CHECK,
        label = "Ок",
        highlighted = true,
        contentDesc = "Завершить правку",
        action = DashboardAction.ToggleEditMode
    )
    else -> TeyesRailEditSlotSpec(
        icon = CockpitIcon.EDIT_PENCIL,
        label = "Правка",
        highlighted = false,
        contentDesc = "Правка виджетов",
        action = DashboardAction.ToggleEditMode
    )
}

/**
 * Flagship Skin #2: Teyes Cockpit with uniform geometric vector rail icons, 1dp rail tile borders,
 * tabular clock, partial-OBD safe rail chip, and 0..10 responsive 2-column widget deck.
 */
@Composable
fun TeyesCockpitScreen(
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

    val (leftSlots, rightSlots) = remember(visibleSlots) {
        partitionTeyesColumns(visibleSlots)
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(
            modifier = Modifier
                .width(74.dp)
                .fillMaxHeight()
                .background(palette.cardBg, TeyesRailShape)
                .border(1.dp, rememberSpecularBorderBrush(palette), TeyesRailShape)
                .padding(vertical = 6.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            TeyesRailClockLeaf(
                onClickClock = { onAction(DashboardAction.EnterNightHighway) },
                onLongClickToggleTheme = { onAction(DashboardAction.ToggleDayNight) }
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp)
                    .height(1.dp)
                    .background(palette.cardBorder)
            )
            Spacer(Modifier.height(5.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                RailTile(CockpitIcon.MENU_GRID, "Меню", onClick = { onAction(DashboardAction.OpenDrawer) }, modifier = Modifier.weight(1f), highlighted = true)
                RailTile(CockpitIcon.MAP_PIN, "Карты", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MAPS)) }, modifier = Modifier.weight(1f))
                RailTile(CockpitIcon.CAR_LINK, "ZLink", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.ZLINK)) }, modifier = Modifier.weight(1f))
                RailTile(
                    icon = CockpitIcon.BLUETOOTH,
                    label = "BT",
                    onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.BLUETOOTH_AUDIO)) },
                    onLongClick = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.AUDIO_AND_APPS)) },
                    modifier = Modifier.weight(1f)
                )
                TeyesObdRailTileLeaf(
                    obdFlow = state.obdFlow,
                    onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                    onLongClick = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL)) },
                    modifier = Modifier.weight(1f)
                )
                TeyesEditOrPlacesRailTileLeaf(
                    safetyFlow = state.safetyFlow,
                    editMode = state.editMode,
                    onAction = onAction,
                    modifier = Modifier.weight(1f)
                )
                RailTile(CockpitIcon.GEAR, "Тема", onClick = { onAction(DashboardAction.OpenCustomizer()) }, modifier = Modifier.weight(1f))
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HeaderNavOrFallback(
                showNavWhenPresent = !mapVisible,
                navFlow = state.navFlow,
                onOpenYandexMaps = { onAction(DashboardAction.OpenActiveRouteInYandex) },
                navManeuverBitmapFlow = state.navManeuverBitmapFlow,
                modifier = Modifier.fillMaxWidth()
            ) {}

            if (visibleSlots.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    LacettiText(
                        text = "Все виджеты скрыты — нажмите «Тема» на левой панели",
                        color = palette.textSecondary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            } else {
                val (leftWeight, rightWeight) = resolveTeyesColumnWeights(leftSlots.size, rightSlots.size)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (leftSlots.isNotEmpty()) {
                        TeyesWidgetColumn(
                            slots = leftSlots,
                            reorderGroup = visibleOrder,
                            state = state,
                            onAction = onAction,
                            tileRepository = tileRepository,
                            appWidgetHost = appWidgetHost,
                            appWidgetManager = appWidgetManager,
                            mediaStyle = MediaCardStyle.TEYES_GRADIENT,
                            compactMap = rightSlots.isNotEmpty(),
                            modifier = Modifier
                                .weight(leftWeight)
                                .fillMaxHeight()
                        )
                    }

                    if (rightSlots.isNotEmpty()) {
                        TeyesWidgetColumn(
                            slots = rightSlots,
                            reorderGroup = visibleOrder,
                            state = state,
                            onAction = onAction,
                            tileRepository = tileRepository,
                            appWidgetHost = appWidgetHost,
                            appWidgetManager = appWidgetManager,
                            mediaStyle = MediaCardStyle.TEYES_GRADIENT,
                            compactMap = rightSlots.size > 2,
                            modifier = Modifier
                                .weight(rightWeight)
                                .fillMaxHeight()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TeyesWidgetColumn(
    slots: List<WidgetSlotConfig>,
    reorderGroup: List<WidgetType>,
    state: DashboardState,
    onAction: (DashboardAction) -> Unit,
    tileRepository: TileRepository,
    appWidgetHost: AppWidgetHost?,
    appWidgetManager: AppWidgetManager?,
    mediaStyle: MediaCardStyle,
    compactMap: Boolean,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (slots.size <= 3) {
            for (slot in slots) {
                val colWeight = when {
                    slot.type == WidgetType.MAP_3D -> slot.size.weight.coerceAtLeast(1.35f)
                    slot.type == WidgetType.MEDIA -> slot.size.weight.coerceAtLeast(1.22f)
                    slot.type == WidgetType.QUICK_ACTIONS && slots.size >= 3 -> 0.52f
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
                        mediaStyle = mediaStyle,
                        compactMap = compactMap,
                        isVertical = true,
                        reorderGroup = reorderGroup,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(colWeight)
                    )
                }
            }
        } else {
            val head = slots.first()
            val pairedRows = slots.drop(1).chunked(2)
            val headWeight = if (pairedRows.size >= 3) {
                head.size.weight.coerceIn(1.10f, 1.25f)
            } else {
                head.size.weight.coerceAtLeast(1.18f)
            }

            key(head.type) {
                ModularWidgetSlot(
                    slot = head,
                    state = state,
                    onAction = onAction,
                    tileRepository = tileRepository,
                    appWidgetHost = appWidgetHost,
                    appWidgetManager = appWidgetManager,
                    mediaStyle = mediaStyle,
                    compactMap = compactMap,
                    isVertical = true,
                    reorderGroup = reorderGroup,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(headWeight)
                )
            }
            for (rowSlots in pairedRows) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.95f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val singleCardRow = rowSlots.size == 1
                    for (slot in rowSlots) {
                        key(slot.type) {
                            ModularWidgetSlot(
                                slot = slot,
                                state = state,
                                onAction = onAction,
                                tileRepository = tileRepository,
                                appWidgetHost = appWidgetHost,
                                appWidgetManager = appWidgetManager,
                                mediaStyle = mediaStyle,
                                compactMap = true,
                                isVertical = singleCardRow,
                                reorderGroup = reorderGroup,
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

internal fun resolveTeyesRailFontSizesSp(fontScale: Float): Pair<Float, Float> {
    val fs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    val clockSp = if (fs >= 1.4f) 11.5f else if (fs >= 1.25f) 13f else 15.5f
    val tileSp = if (fs >= 1.4f) 8.2f else if (fs >= 1.25f) 9f else 10f
    return clockSp to tileSp
}

@Composable
private fun TeyesRailClockLeaf(
    onClickClock: () -> Unit,
    onLongClickToggleTheme: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val clockSp = resolveTeyesRailFontSizesSp(LocalDensity.current.fontScale).first.sp
    val clock = rememberClockSnapshot(isNight = palette.isNight)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .shapeClickable(
                shape = RailTileShape,
                role = Role.Button,
                contentDescription = "Открыть режим Ночная трасса, удержание меняет День/Ночь",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClickToggleTheme()
                },
                onClick = onClickClock
            )
            .padding(horizontal = 3.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        LacettiText(
            text = clock.timeText,
            color = palette.textHero,
            fontSize = clockSp,
            fontWeight = FontWeight.Black,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
        )
        Spacer(Modifier.height(2.dp))
        CockpitVectorIcon(
            icon = if (palette.isNight) CockpitIcon.MOON else CockpitIcon.SUN,
            tint = palette.accentText,
            size = 11.dp,
            strokeWidth = 1.5.dp
        )
    }
}

internal fun resolveTeyesObdRailDisplayTexts(obd: HeaderObdSlice): Pair<String, String> {
    val hasMil = obd.hasMil
    if (obd.isAlerting && obd.coolantText == null && obd.batteryText == null && !hasMil) {
        return (obd.rpmText ?: "OBD !") to "АВАРИЯ"
    }
    return ObdMetricFormatter.resolveTeyesRailTexts(
        coolantText = obd.coolantText,
        batteryText = obd.batteryText,
        rpmText = obd.rpmText,
        hasMil = hasMil
    )
}

@Composable
private fun TeyesObdRailTileLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: () -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val obd = rememberGatedHeaderObdSlice(obdFlow)
    if (!obd.hasLiveReadings) {
        RailTile(CockpitIcon.CAR_OBD, "OBD", onClick = onClick, onLongClick = onLongClick, modifier = modifier)
        return
    }
    val abnormal = obd.isAlerting
    val hasMil = obd.hasMil
    val zone = EngineThermalMonitor.classifyCoolant(obd.coolantTempC)
    val bgColor = if (abnormal) palette.danger else palette.cardElevated
    val borderColor = when {
        abnormal || hasMil -> palette.danger
        zone == CoolantThermalZone.COLD -> palette.cold
        zone == CoolantThermalZone.WARM -> palette.warning
        else -> palette.interactiveControlBorder
    }
    val (topText, bottomText) = resolveTeyesObdRailDisplayTexts(obd)
    val topColor = when {
        abnormal -> palette.onDanger
        obd.coolantText != null && zone == CoolantThermalZone.COLD -> palette.cold
        obd.coolantText != null && zone == CoolantThermalZone.WARM -> palette.warning
        obd.coolantText != null && zone == CoolantThermalZone.OVERHEAT -> palette.danger
        else -> palette.textHero
    }
    val bottomColor = when {
        abnormal -> palette.onDanger
        hasMil -> palette.danger
        else -> palette.textPrimary
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(bgColor, RailTileShape)
            .border(1.dp, borderColor, RailTileShape)
            .shapeClickable(
                shape = RailTileShape,
                role = Role.Button,
                contentDescription = "OBD: $topText $bottomText, открыть Car Scanner",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                }
            ) { onClick() }
            .padding(horizontal = 3.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        LacettiText(
            text = topText,
            color = topColor,
            fontSize = 14.sp,
            fontWeight = FontWeight.Black,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
        )
        LacettiText(
            text = bottomText,
            color = bottomColor,
            fontSize = if (hasMil) 10.5.sp else 11.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            tabularNums = true
        )
    }
}

@Composable
private fun TeyesEditOrPlacesRailTileLeaf(
    safetyFlow: StateFlow<SafetyUiState>,
    editMode: Boolean,
    onAction: (DashboardAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val driveLockActive = rememberDriveLockActive(safetyFlow)
    val spec = resolveTeyesRailEditSlot(driveLockActive = driveLockActive, editMode = editMode)
    RailTile(
        icon = spec.icon,
        label = spec.label,
        onClick = { onAction(spec.action) },
        onLongClick = if (driveLockActive) ({ onAction(DashboardAction.RouteToHomePlace) }) else null,
        modifier = modifier,
        highlighted = spec.highlighted,
        contentDesc = spec.contentDesc
    )
}

@Composable
private fun RailTile(
    icon: CockpitIcon,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    contentDesc: String = label,
    onLongClick: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val labelSp = resolveTeyesRailFontSizesSp(LocalDensity.current.fontScale).second.sp
    val fg = if (highlighted) palette.accentText else palette.textHero
    val borderMod = if (highlighted) {
        Modifier.border(1.5.dp, palette.accent, RailTileShape)
    } else {
        Modifier.border(1.dp, palette.interactiveControlBorder, RailTileShape)
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(if (highlighted) palette.accentSoft else palette.cardElevated, RailTileShape)
            .then(borderMod)
            .shapeClickable(
                shape = RailTileShape,
                role = Role.Button,
                contentDescription = contentDesc,
                selected = highlighted,
                onLongClick = onLongClick?.let { cb ->
                    { haptic.performHapticFeedback(HapticFeedbackType.LongPress); cb() }
                }
            ) { onClick() }
            .padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CockpitVectorIcon(icon = icon, tint = fg, size = 16.dp, strokeWidth = 1.7.dp)
        Spacer(Modifier.height(2.dp))
        LacettiText(
            text = label,
            color = if (highlighted) palette.accentText else palette.textPrimary,
            fontSize = labelSp,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
