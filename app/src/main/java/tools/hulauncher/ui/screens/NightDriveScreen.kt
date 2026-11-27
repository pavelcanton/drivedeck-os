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
import androidx.compose.foundation.layout.padding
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
import tools.hulauncher.data.LauncherPrefs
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

private val NightClockShape = RoundedCornerShape(10.dp)

/**
 * Flagship Skin #3: Night Drive (Classic 2-Column Driver Cockpit for 961.5 × 414.75dp net height:
 * 480.75dp content minus 8dp top and 58dp bottom [52dp EasyRemind + 6dp padding]).
 * - Renders ALL visible slots (0..10) without dropping WEATHER or crushing MEDIA side-by-side
 *   (recommended 4..6 widgets for maximum glanceability; 8..10 simultaneous widgets stay compact)
 * - Shows Turn-by-Turn NavHudBanner in header when MAP_3D is hidden
 * - Slim automotive bottom dock safely above EasyRemind navbar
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
    val visibleSlots = state.prefs.slotsForCurrentSkin().filter { it.visible }
    val visibleOrder = remember(visibleSlots) { visibleSlots.map { it.type } }
    val mapVisible = visibleSlots.any { it.type == WidgetType.MAP_3D }

    // Respect user slot order (MAP_3D is index 0 by default, and reordering moves the hero cleanly)
    val heroSlot = visibleSlots.firstOrNull()
    val otherSlots = if (heroSlot != null) visibleSlots.drop(1) else emptyList()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Slim Cockpit Status Strip (displays live NavHudBanner when MAP_3D is hidden)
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
                onOpenYandexMaps = { onAction(DashboardAction.OpenQuickApp(QuickApp.YANDEX_MAPS)) },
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
                    Box(
                        modifier = Modifier
                            .background(palette.cardBg, NightClockShape)
                            .border(1.dp, palette.cardBorder, NightClockShape)
                            .shapeClickable(
                                shape = NightClockShape,
                                onLongClick = { onAction(DashboardAction.ResetDayNightAuto) },
                                onClick = { onAction(DashboardAction.ToggleDayNight) }
                            )
                            .padding(horizontal = 11.dp, vertical = 5.dp)
                    ) {
                        LacettiText(
                            text = if (palette.isNight) "🌙 Ночь" else "☀ День",
                            color = palette.accentText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // Main 2-Column Cockpit Split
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
                        text = "Все виджеты скрыты — нажмите «⚙ Тема» чтобы включить нужные",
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
                // When 5+ total widgets are visible (incl. default 6: MAP_3D + RADIO + QUICK + MEDIA + TRIP + WEATHER),
                // place the trailing compact widgets beneath the Hero on the left so RADIO and MEDIA each get full
                // right-column width and ZERO widgets are ever dropped.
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
                    // Left Column: Hero (3D Map) + optional compact utility strip underneath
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

                    // Right Column: Full-width Radio / QuickActions / Media stack (pairs extra rows if 4+)
                    Column(
                        modifier = Modifier
                            .weight(if (leftBottomSlots.isEmpty()) 0.48f else 0.50f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (rightSlots.size <= 3) {
                            for (slot in rightSlots) {
                                val slotWeight = when {
                                    slot.type == WidgetType.QUICK_ACTIONS && rightSlots.size >= 3 -> 0.48f
                                    slot.type == WidgetType.MEDIA -> slot.size.weight.coerceAtLeast(1.18f)
                                    slot.type == WidgetType.RADIO -> slot.size.weight.coerceAtLeast(1.12f)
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
                            // 4..6 right slots (when 7..10 total widgets are enabled): top 2 stacked + rest paired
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
private fun NightDriveObdBadgeLeaf(
    obdFlow: StateFlow<ObdLiveState>,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val obd by obdFlow.collectAsStateWithLifecycle()
    if (!obd.hasLiveReadings) return
    val abnormal = obd.isAlerting
    val hasMil = obd.milOn == true || (obd.dtcCount ?: 0) > 0
    val zone = EngineThermalMonitor.classifyCoolant(obd.coolantTempC)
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
        else -> palette.accent.copy(alpha = 0.70f)
    }

    Row(
        modifier = Modifier
            .background(if (abnormal) palette.danger else palette.cardBg, NightClockShape)
            .border(1.5.dp, borderColor, NightClockShape)
            .shapeClickable(NightClockShape) { onClick() }
            .padding(horizontal = 11.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val coolant = obd.coolantText
        val volts = obd.batteryText
        if (coolant != null) {
            LacettiText("ОЖ $coolant", color = coolantColor, fontSize = 14.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
        }
        if (coolant != null && volts != null) {
            LacettiText("•", color = sepColor, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        if (volts != null) {
            LacettiText("АКБ $volts", color = valueColor, fontSize = 14.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
        }
        if (coolant == null && volts == null && obd.rpmText != null) {
            LacettiText(obd.rpmText!!, color = valueColor, fontSize = 14.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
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

/**
 * Isolated minute-tick clock leaf for the Night Drive status strip.
 */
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
        verticalAlignment = Alignment.Bottom,
        modifier = modifier
            .shapeClickable(NightClockShape) { onClickClock() }
            .padding(horizontal = 4.dp)
    ) {
        LacettiText(
            text = clock.timeText,
            color = palette.textHero,
            fontSize = 22.sp,
            fontWeight = FontWeight.Black,
            maxLines = 1
        )
        LacettiText(
            text = dateLine,
            color = palette.textSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 2.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
