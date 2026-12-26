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
import androidx.compose.runtime.Immutable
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
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.sheets.AudioMuteHeaderChipLeaf
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val NightClockShape = RoundedCornerShape(10.dp)
internal const val NIGHT_DRIVE_QUICK_ACTIONS_WEIGHT = 0.58f

@Immutable
internal data class NightDriveColumnLayout(
    val leftColumnWeight: Float,
    val rightColumnWeight: Float,
    val leftTopWeight: Float,
    val leftBottomWeight: Float,
    val leftBottomItemWeights: List<Float>,
    val rightRowWeights: List<Float>,
    val rightTailRowItemWeights: List<List<Float>>,
    val leftBottomSlots: List<WidgetSlotConfig>,
    val rightSlots: List<WidgetSlotConfig>,
    val rightHeadSlots: List<WidgetSlotConfig>,
    val rightTailRows: List<List<WidgetSlotConfig>>
)

internal fun enforceMinWeightFractions(
    rawWeights: List<Float>,
    minFractions: List<Float>
): List<Float> {
    val n = rawWeights.size
    if (n == 0) return emptyList()
    if (n == 1) return listOf(1f)
    val safeRaw = FloatArray(n) { i -> rawWeights[i].takeIf { it.isFinite() && it > 0f } ?: 1f }
    val rawMins = FloatArray(n) { i -> minFractions.getOrElse(i) { 0f }.takeIf { it.isFinite() && it > 0f } ?: 0f }
    val minSum = rawMins.sum()
    val mins = if (minSum > 1f) FloatArray(n) { i -> rawMins[i] / minSum } else rawMins
    val pinned = BooleanArray(n)
    val result = FloatArray(n)
    while (true) {
        var pinnedSum = 0f
        var freeRawSum = 0f
        for (i in 0 until n) {
            if (pinned[i]) pinnedSum += result[i] else freeRawSum += safeRaw[i]
        }
        val remaining = (1f - pinnedSum).coerceAtLeast(0f)
        var newlyPinned = false
        for (i in 0 until n) {
            if (!pinned[i]) {
                val share = if (freeRawSum > 0f) remaining * (safeRaw[i] / freeRawSum) else 0f
                if (share < mins[i]) {
                    result[i] = mins[i]
                    pinned[i] = true
                    newlyPinned = true
                } else {
                    result[i] = share
                }
            }
        }
        if (!newlyPinned) break
    }
    return result.toList()
}

internal fun resolveNightDriveLayout(visibleSlots: List<WidgetSlotConfig>): NightDriveColumnLayout {
    if (visibleSlots.size <= 1) {
        return NightDriveColumnLayout(
            leftColumnWeight = if (visibleSlots.isEmpty()) 0f else 1f,
            rightColumnWeight = 0f,
            leftTopWeight = if (visibleSlots.isEmpty()) 0f else 1f,
            leftBottomWeight = 0f,
            leftBottomItemWeights = emptyList(),
            rightRowWeights = emptyList(),
            rightTailRowItemWeights = emptyList(),
            leftBottomSlots = emptyList(),
            rightSlots = emptyList(),
            rightHeadSlots = emptyList(),
            rightTailRows = emptyList()
        )
    }
    val heroSlot = visibleSlots.first()
    val otherSlots = visibleSlots.drop(1)
    val underHeroCount = when {
        otherSlots.size >= 7 -> 3
        otherSlots.size >= 4 -> 2
        else -> 0
    }
    val leftBottomSlots = if (underHeroCount > 0) otherSlots.takeLast(underHeroCount) else emptyList()
    val rightSlots = if (underHeroCount > 0) otherSlots.dropLast(underHeroCount) else otherSlots
    val leftColW = if (leftBottomSlots.isEmpty()) 0.52f else 0.50f
    val rightColW = if (leftBottomSlots.isEmpty()) 0.48f else 0.50f

    val leftVert = if (leftBottomSlots.isEmpty()) {
        listOf(1f, 0f)
    } else {
        val rawHero = (heroSlot.size.weight * 1.35f).coerceIn(1.25f, 2.00f)
        enforceMinWeightFractions(listOf(rawHero, 0.96f), listOf(0.54f, 0.34f))
    }
    val leftBottomItemWs = if (leftBottomSlots.isEmpty()) {
        emptyList()
    } else {
        val minItemFrac = if (leftBottomSlots.size >= 3) 0.30f else 0.38f
        val rawBottom = if (leftBottomSlots.size == 2 &&
            leftBottomSlots.any { it.type == WidgetType.TRIP_COMPUTER } &&
            leftBottomSlots.any { it.type == WidgetType.WEATHER } &&
            leftBottomSlots[0].size == leftBottomSlots[1].size
        ) {
            leftBottomSlots.map { if (it.type == WidgetType.TRIP_COMPUTER) 0.56f else 0.44f }
        } else {
            leftBottomSlots.map { it.size.weight }
        }
        enforceMinWeightFractions(rawBottom, List(leftBottomSlots.size) { minItemFrac })
    }

    val rightHeadSlots: List<WidgetSlotConfig>
    val rightTailRows: List<List<WidgetSlotConfig>>
    val rightRowWs: List<Float>
    val rightTailItemWs: List<List<Float>>
    if (rightSlots.size <= 3) {
        rightHeadSlots = rightSlots
        rightTailRows = emptyList()
        val rawRight = rightSlots.map { slot ->
            when {
                slot.type == WidgetType.QUICK_ACTIONS && rightSlots.size >= 3 -> NIGHT_DRIVE_QUICK_ACTIONS_WEIGHT
                slot.type == WidgetType.MEDIA -> slot.size.weight.coerceAtLeast(1.18f)
                slot.type == WidgetType.RADIO -> slot.size.weight.coerceAtLeast(1.18f)
                else -> slot.size.weight
            }
        }
        val minRight = when (rightSlots.size) {
            1 -> listOf(1f)
            2 -> rightSlots.map { if (it.type == WidgetType.QUICK_ACTIONS) 0.22f else 0.30f }
            else -> rightSlots.map { if (it.type == WidgetType.QUICK_ACTIONS) 0.198f else 0.248f }
        }
        rightRowWs = enforceMinWeightFractions(rawRight, minRight)
        rightTailItemWs = emptyList()
    } else {
        rightHeadSlots = rightSlots.take(2)
        rightTailRows = rightSlots.drop(2).chunked(2)
        val totalRows = rightHeadSlots.size + rightTailRows.size
        val qaMin = if (totalRows >= 4) 0.202f else 0.198f
        val cardMin = if (totalRows >= 4) 0.242f else 0.248f
        val rawRight = buildList {
            for (slot in rightHeadSlots) {
                add(if (slot.type == WidgetType.QUICK_ACTIONS) NIGHT_DRIVE_QUICK_ACTIONS_WEIGHT else slot.size.weight.coerceAtMost(1.05f))
            }
            repeat(rightTailRows.size) { add(1.12f) }
        }
        val minRight = buildList {
            for (slot in rightHeadSlots) {
                add(if (slot.type == WidgetType.QUICK_ACTIONS) qaMin else cardMin)
            }
            for (rowSlots in rightTailRows) {
                add(if (rowSlots.all { it.type == WidgetType.QUICK_ACTIONS }) qaMin else cardMin)
            }
        }
        rightRowWs = enforceMinWeightFractions(rawRight, minRight)
        rightTailItemWs = rightTailRows.map { rowSlots ->
            if (rowSlots.size <= 1) listOf(1f)
            else enforceMinWeightFractions(rowSlots.map { it.size.weight }, List(rowSlots.size) { 0.38f })
        }
    }

    return NightDriveColumnLayout(
        leftColumnWeight = leftColW,
        rightColumnWeight = rightColW,
        leftTopWeight = leftVert[0],
        leftBottomWeight = leftVert[1],
        leftBottomItemWeights = leftBottomItemWs,
        rightRowWeights = rightRowWs,
        rightTailRowItemWeights = rightTailItemWs,
        leftBottomSlots = leftBottomSlots,
        rightSlots = rightSlots,
        rightHeadSlots = rightHeadSlots,
        rightTailRows = rightTailRows
    )
}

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

            Spacer(Modifier.width(8.dp))

            HeaderNavOrFallback(
                showNavWhenPresent = !mapVisible,
                navFlow = state.navFlow,
                onOpenYandexMaps = { onAction(DashboardAction.OpenActiveRouteInYandex) },
                navManeuverBitmapFlow = state.navManeuverBitmapFlow,
                obdFlow = state.obdFlow,
                showObdWhenIdle = false,
                navMinWidthDp = 250f,
                pinnedStatus = {
                    NightDriveObdBadgeLeaf(
                        obdFlow = state.obdFlow,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                        onLongClick = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL)) }
                    )
                }
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AudioMuteHeaderChipLeaf(
                        audioVolumeFlow = state.audioVolumeFlow,
                        shape = NightClockShape,
                        onToggleMute = { onAction(DashboardAction.ToggleAudioMute) },
                        onLongPressAudioSheet = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.AUDIO_AND_APPS)) }
                    )
                    NightDriveObdBadgeLeaf(
                        obdFlow = state.obdFlow,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                        onLongClick = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL)) }
                    )
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                            .background(palette.cardBg, NightClockShape)
                            .border(1.dp, palette.interactiveControlBorder, NightClockShape)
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
                val layout = remember(visibleSlots) { resolveNightDriveLayout(visibleSlots) }
                val leftBottomSlots = layout.leftBottomSlots

                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .weight(layout.leftColumnWeight)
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
                                    .weight(layout.leftTopWeight)
                            )
                        }

                        if (leftBottomSlots.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(layout.leftBottomWeight),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                leftBottomSlots.forEachIndexed { idx, slot ->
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
                                                .weight(layout.leftBottomItemWeights[idx])
                                                .fillMaxHeight()
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .weight(layout.rightColumnWeight)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        layout.rightHeadSlots.forEachIndexed { idx, slot ->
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
                                        .weight(layout.rightRowWeights[idx])
                                )
                            }
                        }
                        layout.rightTailRows.forEachIndexed { rowIdx, rowSlots ->
                            val singleCardRow = rowSlots.size == 1
                            val rowWeight = layout.rightRowWeights[layout.rightHeadSlots.size + rowIdx]
                            val itemWeights = layout.rightTailRowItemWeights[rowIdx]
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(rowWeight),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                rowSlots.forEachIndexed { itemIdx, slot ->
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
                                                .weight(itemWeights[itemIdx])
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
        Modifier.border(1.dp, palette.interactiveControlBorder, NightClockShape)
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
    onClick: () -> Unit,
    onLongClick: () -> Unit = {}
) {
    SharedObdHeaderChipLeaf(
        obdFlow = obdFlow,
        shape = NightClockShape,
        valueSp = 14.5.sp,
        showWhenIdle = false,
        onClick = onClick,
        horizontalPadLive = 11.dp,
        onLongClick = onLongClick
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
