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

@Immutable
internal data class AmbientHeaderMetrics(
    val clockSp: Float,
    val greetingSp: Float,
    val dateSp: Float,
    val clockSpacerDp: Float,
    val chipSp: Float,
    val chipHPadDp: Float,
    val chipGapDp: Float,
    val compactChipLabels: Boolean
)

internal fun resolveAmbientHeaderMetrics(fontScale: Float): AmbientHeaderMetrics {
    val fs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    if (fs <= 1.15f) {
        return AmbientHeaderMetrics(42f, 15f, 11f, 12f, 12f, 12f, 6f, false)
    }
    val s = (1.12f / fs).coerceIn(0.66f, 1f)
    return AmbientHeaderMetrics(
        clockSp = (42f * s).coerceIn(28f, 36f),
        greetingSp = (15f * s).coerceIn(10.5f, 14f),
        dateSp = (11f * s).coerceIn(8.5f, 10.5f),
        clockSpacerDp = if (fs >= 1.25f) 8f else 10f,
        chipSp = (12f * s).coerceIn(9.5f, 11.5f),
        chipHPadDp = if (fs >= 1.25f) 8f else 10f,
        chipGapDp = if (fs >= 1.25f) 4f else 5f,
        compactChipLabels = fs >= 1.25f
    )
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
    val headerMetrics = resolveAmbientHeaderMetrics(LocalDensity.current.fontScale)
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
                metrics = headerMetrics,
                onClickClock = { onAction(DashboardAction.EnterNightHighway) },
                modifier = Modifier.weight(1f, fill = false)
            )

            Spacer(Modifier.width(if (headerMetrics.compactChipLabels) 6.dp else 10.dp))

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
                    horizontalArrangement = Arrangement.spacedBy(headerMetrics.chipGapDp.dp),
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
                        metrics = headerMetrics,
                        onClick = { onAction(DashboardAction.ToggleDayNight) },
                        onLongClick = { onAction(DashboardAction.ResetDayNightAuto) }
                    )
                    ObdHeaderChipLeaf(
                        obdFlow = state.obdFlow,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.CAR_SCANNER)) },
                        onLongClick = { onAction(DashboardAction.OpenTier2Sheet(Tier2SheetKind.OBD_DTC_FUEL)) }
                    )
                    HeaderChip(
                        label = if (headerMetrics.compactChipLabels) "DSP" else "DSP Звук",
                        icon = CockpitIcon.EQUALIZER,
                        metrics = headerMetrics,
                        onClick = { onAction(DashboardAction.OpenQuickApp(QuickApp.DSP)) }
                    )
                    AmbientWidgetsHeaderChipLeaf(
                        safetyFlow = state.safetyFlow,
                        editMode = state.editMode,
                        metrics = headerMetrics,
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
    metrics: AmbientHeaderMetrics,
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
            fontSize = metrics.clockSp.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = (-1.2).sp,
            maxLines = 1,
            tabularNums = true
        )
        Spacer(Modifier.width(metrics.clockSpacerDp.dp))
        Column(modifier = Modifier.weight(1f, fill = false).padding(bottom = 5.dp)) {
            LacettiText(
                text = formatAmbientHeaderGreeting(clock.greetingRu, palette.isNight),
                color = palette.textPrimary,
                fontSize = metrics.greetingSp.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            LacettiText(
                text = "${clock.dateText} • ${if (palette.isNight) "Ночь" else "День"} (${dayNight.source.labelRu})",
                color = palette.textSecondary,
                fontSize = metrics.dateSp.sp,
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
    metrics: AmbientHeaderMetrics,
    onToggleEdit: () -> Unit,
    onOpenWidgetsTab: () -> Unit
) {
    if (rememberDriveLockActive(safetyFlow)) return
    val haptic = LocalHapticFeedback.current
    HeaderChip(
        label = if (editMode) "Готово" else "Виджеты",
        icon = if (editMode) CockpitIcon.CHECK else CockpitIcon.LAYOUT_GRID,
        accent = editMode,
        metrics = metrics,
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
    metrics: AmbientHeaderMetrics = resolveAmbientHeaderMetrics(1f),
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
            .padding(horizontal = metrics.chipHPadDp.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            CockpitVectorIcon(icon = icon, tint = if (accent) palette.onAccent else palette.accentText, size = 15.dp, strokeWidth = 1.7.dp)
        }
        LacettiText(
            text = label,
            color = fg,
            fontSize = metrics.chipSp.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}
