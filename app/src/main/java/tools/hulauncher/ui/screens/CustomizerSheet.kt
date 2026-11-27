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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.DayNightDecision
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.ColorWheelPicker
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NumericKeypadOverlay
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val ModalCardShape = RoundedCornerShape(24.dp)
private val DoneBtnShape = RoundedCornerShape(12.dp)
private val SkinCardShape = RoundedCornerShape(14.dp)
private val RowCardShape = RoundedCornerShape(14.dp)
private val TabPillShape = RoundedCornerShape(12.dp)
private val ChoicePillShape = RoundedCornerShape(11.dp)
private val PinModalShape = RoundedCornerShape(22.dp)
private val PinItemShape = RoundedCornerShape(12.dp)

/** Narrow sealed intent contract replacing the 27-field Customizer + SystemTab callback bags. */
@Immutable
sealed interface CustomizerAction {
    data class SelectSkin(val skin: LauncherSkin) : CustomizerAction
    data class SelectThemeOverride(val mode: ThemeOverrideMode) : CustomizerAction
    data class ToggleWallpaper(val enabled: Boolean) : CustomizerAction
    data class SelectAccentHue(val hue: Float) : CustomizerAction
    data class SelectTextTintMode(val mode: TextTintMode) : CustomizerAction
    data class SelectTextHue(val hue: Float) : CustomizerAction
    data class EditLayout(val command: LayoutCommand) : CustomizerAction
    data object ToggleEditMode : CustomizerAction
    data object PickAppWidget : CustomizerAction
    data object ClearAppWidget : CustomizerAction
    data class System(val action: SystemTabAction) : CustomizerAction
}

private sealed interface ActiveKeypad {
    val spec: NumericKeypadSpec
    data class IntKeypad(override val spec: NumericKeypadSpec, val onConfirm: (Int) -> Unit) : ActiveKeypad
    data class DateKeypad(override val spec: NumericKeypadSpec, val onConfirmEpochDay: (Long) -> Unit) : ActiveKeypad
}

/**
 * Full automotive Customizer overlay (adapted for 961.5 × 480.75dp / ~414.75dp cockpit height;
 * modal uses 10dp top + 60dp bottom safe padding = ~410.75dp interior):
 * - Tab 0: Skins, Day/Night/Auto, Wallpaper/OLED, 360° RGB Accent Wheel & Text Color Tinting
 * - Tab 1: Modular Widget Builder (Visibility, S/M/L Size, Order, Android AppWidget)
 * - Tab 2: Maintenance/ОСАГО, Auto-Brightness, FM Labels, Driver Assist, OBD BLE, Backup & System
 */
@Composable
fun CustomizerOverlay(
    prefs: LauncherPrefs,
    dayNight: DayNightDecision,
    editMode: Boolean,
    telemetryFlow: StateFlow<TelemetryState>,
    mediaFlow: StateFlow<MediaState>,
    radioFlow: StateFlow<RadioState>,
    obdFlow: StateFlow<ObdLiveState>,
    tileStatusFlow: StateFlow<TileEngineStatus>,
    canWriteSystemBrightness: Boolean,
    onAction: (CustomizerAction) -> Unit,
    onRunBackup: suspend (BackupOp) -> String,
    onClose: () -> Unit,
    initialTab: Int = 0,
    onOpenWidgetPicker: (WidgetPickerTarget) -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var activeKeypad by remember { mutableStateOf<ActiveKeypad?>(null) }
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrimBg = if (palette.isNight) Color(0xFF050911) else Color(0xFFCFDCEB)
    val modalCardBg = if (palette.isNight) Color(0xFF0D1420) else Color(0xFFFFFFFF)

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(scrimBg)
                .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
                .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(modalCardBg, ModalCardShape)
                    .border(1.dp, palette.cardBorder, ModalCardShape)
                    // Consume interior taps properly so tapping blank dialog areas never dismisses the modal
                    .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                    .padding(14.dp)
            ) {
                // Top bar + Tabs
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TabPill("🎨 Стиль и Цвета", selectedTab == 0) { selectedTab = 0 }
                        TabPill("⊞ Виджеты (S/M/L)", selectedTab == 1) { selectedTab = 1 }
                        TabPill("⚙ Система и Карты", selectedTab == 2) { selectedTab = 2 }
                    }

                    Box(
                        modifier = Modifier
                            .background(palette.accent, DoneBtnShape)
                            .shapeClickable(DoneBtnShape) { onClose() }
                            .padding(horizontal = 16.dp, vertical = 9.dp)
                    ) {
                        LacettiText("Готово ✓", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Spacer(Modifier.height(10.dp))

                when (selectedTab) {
                    0 -> StyleAndColorTab(
                        prefs = prefs,
                        dayNight = dayNight,
                        onAction = onAction,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                    1 -> WidgetsBuilderTab(
                        prefs = prefs,
                        editMode = editMode,
                        onAction = onAction,
                        onOpenWidgetPicker = onOpenWidgetPicker,
                        onToggleEditModeAndClose = {
                            onAction(CustomizerAction.ToggleEditMode)
                            onClose()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                    else -> SystemAndMapsTab(
                        prefs = prefs,
                        telemetryFlow = telemetryFlow,
                        mediaFlow = mediaFlow,
                        radioFlow = radioFlow,
                        obdFlow = obdFlow,
                        tileStatusFlow = tileStatusFlow,
                        canWriteSystemBrightness = canWriteSystemBrightness,
                        onAction = { sysAction -> onAction(CustomizerAction.System(sysAction)) },
                        onOpenKeypad = { spec, onApply -> activeKeypad = ActiveKeypad.IntKeypad(spec, onApply) },
                        onOpenDateKeypad = { spec, onApplyEpochDay ->
                            activeKeypad = ActiveKeypad.DateKeypad(spec, onApplyEpochDay)
                        },
                        onRunBackup = onRunBackup,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }
            }
        }

        val keypadState = activeKeypad
        if (keypadState != null) {
            NumericKeypadOverlay(
                spec = keypadState.spec,
                onConfirm = { value ->
                    if (keypadState is ActiveKeypad.IntKeypad) keypadState.onConfirm(value)
                    activeKeypad = null
                },
                onDismiss = { activeKeypad = null },
                onConfirmDateEpochDay = if (keypadState is ActiveKeypad.DateKeypad) {
                    { epochDay ->
                        keypadState.onConfirmEpochDay(epochDay)
                        activeKeypad = null
                    }
                } else {
                    null
                }
            )
        }
    }
}

@Composable
private fun StyleAndColorTab(
    prefs: LauncherPrefs,
    dayNight: DayNightDecision,
    onAction: (CustomizerAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Left column: Skins + Day/Night + Wallpaper
        Column(
            modifier = Modifier
                .weight(1.05f)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SectionLabel("СКИН РАБОЧЕГО СТОЛА")
            for (skin in LauncherSkin.entries) {
                val active = prefs.skin == skin
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (active) palette.accentSoft else palette.cardElevated, SkinCardShape)
                        .border(
                            width = if (active) 2.dp else 1.dp,
                            color = if (active) palette.accent else palette.cardBorder,
                            shape = SkinCardShape
                        )
                        .shapeClickable(SkinCardShape) { onAction(CustomizerAction.SelectSkin(skin)) }
                        .padding(10.dp)
                ) {
                    LacettiText(
                        text = skin.titleRu,
                        color = palette.textHero,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    LacettiText(
                        text = skin.subtitleRu,
                        color = palette.textSecondary,
                        fontSize = 11.sp
                    )
                }
            }

            Spacer(Modifier.height(2.dp))
            SectionLabel("ДЕНЬ / НОЧЬ (ТЕКУЩИЙ: ${if (palette.isNight) "НОЧЬ" else "ДЕНЬ"} • ${dayNight.source.labelRu})")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ChoicePill("Авто (CAN/Солнце)", prefs.themeOverride == ThemeOverrideMode.AUTO, Modifier.weight(1.25f)) {
                    onAction(CustomizerAction.SelectThemeOverride(ThemeOverrideMode.AUTO))
                }
                ChoicePill("☀ День", prefs.themeOverride == ThemeOverrideMode.DAY, Modifier.weight(0.88f)) {
                    onAction(CustomizerAction.SelectThemeOverride(ThemeOverrideMode.DAY))
                }
                ChoicePill("🌙 Ночь", prefs.themeOverride == ThemeOverrideMode.NIGHT, Modifier.weight(0.88f)) {
                    onAction(CustomizerAction.SelectThemeOverride(ThemeOverrideMode.NIGHT))
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ChoicePill("✨ Атмосферный фон", prefs.wallpaperEnabled, Modifier.weight(1f)) {
                    onAction(CustomizerAction.ToggleWallpaper(true))
                }
                ChoicePill(
                    label = if (palette.isNight) "◼ Чистый OLED чёрный" else "◻ Матовый фон",
                    selected = !prefs.wallpaperEnabled,
                    modifier = Modifier.weight(1f)
                ) {
                    onAction(CustomizerAction.ToggleWallpaper(false))
                }
            }
        }

        // Right column: non-scrolling layout so ColorWheelPicker drag gestures never fight verticalScroll,
        // and both Accent + Custom Text wheels fit cleanly side-by-side without clipping on 1280×720.
        Column(
            modifier = Modifier
                .weight(1.05f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            SectionLabel("ЦВЕТ ТЕКСТА И ЧАСОВ")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (mode in TextTintMode.entries) {
                    ChoicePill(
                        label = mode.labelRu,
                        selected = prefs.textTintMode == mode,
                        modifier = Modifier.weight(1f)
                    ) {
                        onAction(CustomizerAction.SelectTextTintMode(mode))
                    }
                }
            }

            if (prefs.textTintMode == TextTintMode.CUSTOM_HUE) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SectionLabel("АКЦЕНТ (360° RGB)")
                        ColorWheelPicker(
                            selectedHue = prefs.accentHue,
                            onHueSelected = { onAction(CustomizerAction.SelectAccentHue(it)) },
                            wheelSize = 114.dp,
                            compactSwatches = true
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SectionLabel("ТЕКСТ (360° RGB)")
                        ColorWheelPicker(
                            selectedHue = prefs.textHue,
                            onHueSelected = { onAction(CustomizerAction.SelectTextHue(it)) },
                            wheelSize = 114.dp,
                            compactSwatches = true
                        )
                    }
                }
            } else {
                Spacer(Modifier.height(4.dp))
                SectionLabel("ЦВЕТ АКЦЕНТА (360° RGB)")
                ColorWheelPicker(
                    selectedHue = prefs.accentHue,
                    onHueSelected = { onAction(CustomizerAction.SelectAccentHue(it)) },
                    wheelSize = 148.dp,
                    compactSwatches = false
                )
            }
        }
    }
}

@Composable
private fun WidgetsBuilderTab(
    prefs: LauncherPrefs,
    editMode: Boolean,
    onAction: (CustomizerAction) -> Unit,
    onOpenWidgetPicker: (WidgetPickerTarget) -> Unit,
    onToggleEditModeAndClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val slots = prefs.slotsForCurrentSkin()

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText(
                text = "Скин: ${prefs.skin.titleRu} — включите нужные виджеты и выберите размер S / M / L",
                color = palette.textSecondary,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoicePill("✎ Правка на экране", editMode) { onToggleEditModeAndClose() }
                ChoicePill("+ Android-виджет", false) { onAction(CustomizerAction.PickAppWidget) }
                if (prefs.appWidgetId != -1) {
                    ChoicePill("Очистить виджет", false) { onAction(CustomizerAction.ClearAppWidget) }
                }
                ChoicePill("Сброс", false) { onAction(CustomizerAction.EditLayout(LayoutCommand.ResetToDefault)) }
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(slots, key = { it.type.name }) { slot ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (slot.visible) palette.cardElevated else palette.backgroundDeep.copy(alpha = 0.55f),
                            RowCardShape
                        )
                        .border(
                            1.dp,
                            if (slot.visible) palette.accent.copy(alpha = 0.4f) else palette.cardBorder,
                            RowCardShape
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        LacettiText(
                            text = slot.type.titleRu,
                            color = if (slot.visible) palette.textHero else palette.textMuted,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        LacettiText(
                            text = if (slot.visible) "Показан • Размер ${slot.size.label}" else "Скрыт",
                            color = palette.textSecondary,
                            fontSize = 11.sp
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        pickerTargetFor(slot.type)?.let { target ->
                            ChoicePill("⚙", false) { onOpenWidgetPicker(target) }
                        }
                        ChoicePill("▲", false) { onAction(CustomizerAction.EditLayout(LayoutCommand.Move(slot.type, -1))) }
                        ChoicePill("▼", false) { onAction(CustomizerAction.EditLayout(LayoutCommand.Move(slot.type, +1))) }
                        ChoicePill("Размер: ${slot.size.label}", slot.visible) {
                            onAction(CustomizerAction.EditLayout(LayoutCommand.CycleSize(slot.type)))
                        }
                        ChoicePill(
                            label = if (slot.visible) "ВКЛ" else "ВЫКЛ",
                            selected = slot.visible
                        ) { onAction(CustomizerAction.EditLayout(LayoutCommand.Toggle(slot.type))) }
                    }
                }
            }
        }
    }
}

private fun pickerTargetFor(type: WidgetType): WidgetPickerTarget? = when (type) {
    WidgetType.OBD_GAUGES -> WidgetPickerTarget.ObdGauges()
    WidgetType.TRIP_COMPUTER -> WidgetPickerTarget.TripComputer()
    WidgetType.SPEEDOMETER -> WidgetPickerTarget.Speedometer
    WidgetType.QUICK_ACTIONS -> WidgetPickerTarget.QuickActions()
    WidgetType.WEATHER -> WidgetPickerTarget.Weather
    else -> null
}

@Composable
private fun TabPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = Modifier
            .background(if (selected) palette.accent else palette.cardElevated, TabPillShape)
            .shapeClickable(TabPillShape) { onClick() }
            .padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        LacettiText(
            text = label,
            color = if (selected) palette.onAccent else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun ChoicePill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .background(if (selected) palette.accent else palette.cardElevated, ChoicePillShape)
            .border(1.dp, if (selected) palette.accent else palette.cardBorder, ChoicePillShape)
            .shapeClickable(ChoicePillShape) { onClick() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (selected) palette.onAccent else palette.textPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    val palette = LocalLacettiPalette.current
    LacettiText(
        text = text,
        color = palette.accentText,
        fontSize = 10.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = 0.8.sp,
        modifier = Modifier.fillMaxWidth()
    )
}

/**
 * Inline picker modal triggered by '+' on the Pinned Apps widget.
 * Respects EasyRemind bottom bar safe zone, properly consumes interior taps, and exposes any
 * uninstalled/disabled pinned packages at the top so the driver can remove orphaned pins cleanly.
 */
@Composable
fun PinAppPickerOverlay(
    apps: List<InstalledApp>,
    pinnedPackages: List<String>,
    onTogglePin: (String) -> Unit,
    onClose: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrimBg = if (palette.isNight) Color(0xFF050911) else Color(0xFFCFDCEB)
    val modalCardBg = if (palette.isNight) Color(0xFF0D1420) else Color(0xFFFFFFFF)
    val installedPkgSet = remember(apps) { apps.mapTo(HashSet(apps.size)) { it.packageName } }
    val missingPinned = remember(pinnedPackages, installedPkgSet) {
        pinnedPackages.filter { it !in installedPkgSet }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(scrimBg)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 100.dp, end = 100.dp, top = 14.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(modalCardBg, PinModalShape)
                .border(1.dp, palette.cardBorder, PinModalShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText(
                    text = "Закрепить приложения (${pinnedPackages.size}/8)",
                    color = palette.textHero,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                ChoicePill("Готово", selected = true, onClick = onClose)
            }
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(missingPinned, key = { "missing:$it" }) { pkg ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(palette.danger.copy(alpha = 0.14f), PinItemShape)
                            .border(1.dp, palette.danger.copy(alpha = 0.45f), PinItemShape)
                            .shapeClickable(PinItemShape) { onTogglePin(pkg) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LacettiText(
                            text = "${QuickApp.friendlyFallbackLabel(pkg)} (не установлено)",
                            color = palette.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        LacettiText(
                            text = "✕ Удалить",
                            color = palette.danger,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                items(apps, key = { it.packageName }) { app ->
                    val pinned = app.packageName in pinnedPackages
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (pinned) palette.accentSoft else palette.cardElevated, PinItemShape)
                            .shapeClickable(PinItemShape) { onTogglePin(app.packageName) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LacettiText(
                            text = app.label,
                            color = palette.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        LacettiText(
                            text = if (pinned) "★ Закреплено" else "+ Добавить",
                            color = if (pinned) palette.accentText else palette.textSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
