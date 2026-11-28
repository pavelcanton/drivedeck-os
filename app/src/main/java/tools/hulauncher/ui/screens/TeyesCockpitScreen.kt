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
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.MediaCardStyle
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val TeyesRailShape = RoundedCornerShape(20.dp)
private val RailTileShape = RoundedCornerShape(12.dp)

/**
 * Pure positional 2-column partition for Teyes Cockpit:
 * - Preserves exact user slot order (0..10 visible widgets, zero dropped slots)
 * - Keeps default 5-widget split (Left: 3, Right: 2 hero) and keeps MAP_3D in the wide right
 *   column for 5..10 enabled widgets
 * - Enables a single contiguous `reorderGroup = visibleOrder` so EVERY non-boundary ▲/▼/◀/▶ tap
 *   produces an immediate visible swap with zero dead column/overflow boundary taps.
 */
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

/**
 * Column width ratio for Teyes Cockpit:
 * - Standard 2..6 widgets (`rightCount <= 3`, single-column right stack): 44% left / 56% right.
 * - Dense 7..9 widgets (`rightCount >= 4`, paired S/M/L utility rows on right): 38% left / 62% right
 *   so on YT5760B (`845.5dp` deck) left stays >= 320dp (6 single-row pinned apps + wide Media card)
 *   while paired `S` + `M` right-column cards stay >= 218dp (keeping all 7..9 Edit Mode titles visible).
 */
internal fun resolveTeyesColumnWeights(leftCount: Int, rightCount: Int): Pair<Float, Float> = when {
    leftCount <= 0 -> 0f to 1f
    rightCount <= 0 -> 1f to 0f
    rightCount >= 4 -> 0.38f to 0.62f
    else -> 0.44f to 0.56f
}

/**
 * Flagship Skin #2: Teyes Cockpit (adapted for 961.5 × 414.75dp net YT5760B cockpit height:
 * 480.75dp content minus 8dp top and 58dp bottom [52dp EasyRemind + 6dp padding]).
 * - Flexible Left Driver Rail (each tile uses Modifier.weight(1f) so "⚙ Тема" is ALWAYS visible)
 * - Respects slot ordering, never drops any visible widget (0..10), avoids empty column voids
 * - Shows Turn-by-Turn NavHudBanner when MAP_3D is hidden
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
        // Left Driver Control Rail (74dp wide; flexible weight(1f) per tile prevents bottom clipping)
        Column(
            modifier = Modifier
                .width(74.dp)
                .fillMaxHeight()
                .background(palette.cardBg, TeyesRailShape)
                .border(1.dp, palette.cardBorder, TeyesRailShape)
                .padding(vertical = 6.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            TeyesRailClockLeaf(onClickClock = { onAction(DashboardAction.EnterNightHighway) })
            Spacer(Modifier.height(4.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                RailTile("⊞", "Меню", onClick = { onAction(DashboardAction.OpenDrawer) }, modifier = Modifier.weight(1f), highlighted = true)
                RailTile("🗺", "Карты", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MAPS)) }, modifier = Modifier.weight(1f))
                RailTile("AA", "ZLink", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.ZLINK)) }, modifier = Modifier.weight(1f))
                RailTile("♫", "BT", onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.BLUETOOTH_AUDIO)) }, modifier = Modifier.weight(1f))
                TeyesObdRailTileLeaf(
                    obdFlow = state.obdFlow,
                    onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                    modifier = Modifier.weight(1f)
                )
                RailTile(
                    icon = "✎",
                    label = if (state.editMode) "Ок" else "Видж",
                    onClick = { onAction(DashboardAction.ToggleEditMode) },
                    modifier = Modifier.weight(1f),
                    highlighted = state.editMode
                )
                RailTile("⚙", "Тема", onClick = { onAction(DashboardAction.OpenCustomizer()) }, modifier = Modifier.weight(1f))
            }
        }

        // Main Cockpit Deck right of rail
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Keep Turn-by-Turn navigation HUD visible in isolated leaf even when the 3D Map widget is hidden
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
                        text = "Все виджеты скрыты — нажмите «⚙ Тема» на левой панели",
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
            // Primary slot full-width on top; remaining slots chunked into pairs so zero slots are dropped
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

/**
 * Isolated minute-tick clock leaf for the Teyes left rail.
 */
@Composable
private fun TeyesRailClockLeaf(onClickClock: () -> Unit) {
    val palette = LocalLacettiPalette.current
    val clock = rememberClockSnapshot(isNight = palette.isNight)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .shapeClickable(RailTileShape) { onClickClock() }
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = clock.timeText,
            color = palette.textHero,
            fontSize = 15.sp,
            fontWeight = FontWeight.Black,
            maxLines = 1
        )
    }
}

@Composable
private fun TeyesObdRailTileLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val obd = rememberGatedHeaderObdSlice(obdFlow)
    if (!obd.hasLiveReadings) {
        RailTile("🚗", "OBD", onClick = onClick, modifier = modifier)
        return
    }
    val abnormal = obd.isAlerting
    val hasMil = obd.milOn == true || (obd.dtcCount ?: 0) > 0
    val zone = EngineThermalMonitor.classifyCoolant(obd.coolantTempC)
    val bgColor = if (abnormal) palette.danger else palette.cardElevated
    val borderColor = when {
        abnormal || hasMil -> palette.danger
        zone == CoolantThermalZone.COLD -> palette.cold.copy(alpha = 0.75f)
        zone == CoolantThermalZone.WARM -> palette.warning.copy(alpha = 0.80f)
        else -> palette.accent.copy(alpha = 0.65f)
    }
    val topText = obd.coolantText ?: obd.batteryText ?: obd.rpmText.orEmpty()
    val topColor = when {
        abnormal -> palette.onDanger
        obd.coolantText != null && zone == CoolantThermalZone.COLD -> palette.cold
        obd.coolantText != null && zone == CoolantThermalZone.WARM -> palette.warning
        obd.coolantText != null && zone == CoolantThermalZone.OVERHEAT -> palette.danger
        else -> palette.textHero
    }
    val bottomText = when {
        hasMil -> "CHECK"
        obd.coolantText != null -> obd.batteryText ?: "OBD"
        else -> "АКБ"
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
            .shapeClickable(RailTileShape) { onClick() }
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
            overflow = TextOverflow.Ellipsis
        )
        LacettiText(
            text = bottomText,
            color = bottomColor,
            fontSize = if (hasMil) 9.5.sp else 11.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun RailTile(
    icon: String,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(if (highlighted) palette.accent else palette.cardElevated, RailTileShape)
            .shapeClickable(RailTileShape) { onClick() },
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        LacettiText(
            text = icon,
            color = if (highlighted) palette.onAccent else palette.textHero,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        LacettiText(
            text = label,
            color = if (highlighted) palette.onAccent else palette.textSecondary,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}
