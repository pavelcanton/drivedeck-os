package tools.hulauncher.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.*
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.*
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.theme.LacettiTheme
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val ModalCardShape = RoundedCornerShape(24.dp)
private val DoneBtnShape = RoundedCornerShape(12.dp)
private val SkinCardShape = RoundedCornerShape(14.dp)
private val RowCardShape = RoundedCornerShape(14.dp)
private val WheelPanelShape = RoundedCornerShape(16.dp)
private val PreviewChipShape = RoundedCornerShape(9.dp)
private val TabPillShape = RoundedCornerShape(12.dp)
private val ChoicePillShape = RoundedCornerShape(11.dp)
private val EMPTY_CUST_OBD_DENIED_FLOW: StateFlow<Boolean> = MutableStateFlow(false)
private val EMPTY_CUST_BACKUP_UNDO_FLOW: StateFlow<Long> = MutableStateFlow(0L)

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
 * Full automotive Customizer overlay with 48dp primary tabs & CTAs, uniform geometric vector icons,
 * framed adaptive RGB wheel panels, tokenized modal surfaces, and zero-FBO scroll indicators.
 */
@OptIn(ExperimentalComposeUiApi::class)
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
    onOpenWidgetPicker: (WidgetPickerTarget) -> Unit = {},
    driveLockActive: Boolean = false,
    obdPermissionDeniedFlow: StateFlow<Boolean> = EMPTY_CUST_OBD_DENIED_FLOW,
    onDriveLockBlocked: () -> Unit = {},
    onUndoBackupRestore: (suspend () -> String)? = null,
    onHasPreviousBackup: () -> Boolean = { false },
    onRestorePreviousBackup: (suspend () -> String)? = null,
    backupUndoExpiresAtMonoFlow: StateFlow<Long> = EMPTY_CUST_BACKUP_UNDO_FLOW,
    remainingBackupUndoMs: () -> Long = { 0L }
) {
    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var activeKeypad by remember { mutableStateOf<ActiveKeypad?>(null) }
    LaunchedEffect(driveLockActive) {
        if (driveLockActive) {
            if (activeKeypad != null) activeKeypad = null
            if (selectedTab == 1) selectedTab = 0
        }
    }
    var backupRestoreEpoch by remember { mutableIntStateOf(0) }
    val latestBackupEpoch = rememberUpdatedState(backupRestoreEpoch)
    val draftAccentState = remember { mutableFloatStateOf(prefs.accentHue) }
    val draftTextState = remember { mutableFloatStateOf(prefs.textHue) }
    val latestCommittedAccent = remember { mutableFloatStateOf(prefs.accentHue) }
    val latestCommittedText = remember { mutableFloatStateOf(prefs.textHue) }
    val syncedAccentEpoch = remember { mutableIntStateOf(backupRestoreEpoch) }
    val syncedTextEpoch = remember { mutableIntStateOf(backupRestoreEpoch) }
    val latestOnAction by rememberUpdatedState(onAction)
    LaunchedEffect(prefs.accentHue, backupRestoreEpoch) {
        draftAccentState.floatValue = prefs.accentHue
        latestCommittedAccent.floatValue = prefs.accentHue
        syncedAccentEpoch.intValue = backupRestoreEpoch
    }
    LaunchedEffect(prefs.textHue, backupRestoreEpoch) {
        draftTextState.floatValue = prefs.textHue
        latestCommittedText.floatValue = prefs.textHue
        syncedTextEpoch.intValue = backupRestoreEpoch
    }
    DisposableEffect(Unit) {
        onDispose {
            val epochNow = latestBackupEpoch.value
            if (syncedAccentEpoch.intValue == epochNow && draftAccentState.floatValue != latestCommittedAccent.floatValue) {
                latestOnAction(CustomizerAction.SelectAccentHue(draftAccentState.floatValue))
            }
            if (syncedTextEpoch.intValue == epochNow && draftTextState.floatValue != latestCommittedText.floatValue) {
                latestOnAction(CustomizerAction.SelectTextHue(draftTextState.floatValue))
            }
        }
    }
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val palette = LocalLacettiPalette.current
    val keypadOpen = activeKeypad != null && !driveLockActive
    val sheetOcclusionMod = if (keypadOpen) {
        Modifier.focusProperties { canFocus = false; enter = { FocusRequester.Cancel } }.semantics { invisibleToUser() }
    } else Modifier

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(sheetOcclusionMod)
                .background(palette.modalScrim)
                .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
                .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.modalCardBg, ModalCardShape)
                    .border(1.dp, palette.cardBorder, ModalCardShape)
                    .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                    .padding(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TabPill(CockpitIcon.PALETTE, "Стиль и Цвета", selectedTab == 0) { selectedTab = 0 }
                        TabPill(CockpitIcon.MENU_GRID, "Виджеты (S/M/L)", selectedTab == 1, enabled = !driveLockActive || editMode) { selectedTab = 1 }
                        TabPill(CockpitIcon.GEAR, "Система и Карты", selectedTab == 2) { selectedTab = 2 }
                    }

                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(rememberAccentSheenBrush(palette), DoneBtnShape)
                            .border(1.dp, palette.accent, DoneBtnShape)
                            .shapeClickable(DoneBtnShape, role = Role.Button, contentDescription = "Закрыть настройки") { onClose() }
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                        LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }

                Spacer(Modifier.height(10.dp))

                when (selectedTab) {
                    0 -> StyleAndColorTab(
                        prefs = prefs,
                        dayNight = dayNight,
                        draftAccentState = draftAccentState,
                        draftTextState = draftTextState,
                        onDraftAccentHue = { draftAccentState.floatValue = it },
                        onCommitAccentHue = { hue ->
                            draftAccentState.floatValue = hue
                            latestCommittedAccent.floatValue = hue
                            onAction(CustomizerAction.SelectAccentHue(hue))
                        },
                        onDraftTextHue = { draftTextState.floatValue = it },
                        onCommitTextHue = { hue ->
                            draftTextState.floatValue = hue
                            latestCommittedText.floatValue = hue
                            onAction(CustomizerAction.SelectTextHue(hue))
                        },
                        onAction = onAction,
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                    1 -> WidgetsBuilderTab(
                        prefs = prefs,
                        editMode = editMode,
                        driveLockActive = driveLockActive,
                        onAction = onAction,
                        onOpenWidgetPicker = onOpenWidgetPicker,
                        onToggleEditModeAndClose = {
                            onAction(CustomizerAction.ToggleEditMode)
                            if (!driveLockActive || editMode) onClose()
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth()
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
                        onOpenKeypad = { spec, onApply ->
                            if (driveLockActive) onDriveLockBlocked() else activeKeypad = ActiveKeypad.IntKeypad(spec, onApply)
                        },
                        onOpenDateKeypad = { spec, onApplyEpochDay ->
                            if (driveLockActive) onDriveLockBlocked() else activeKeypad = ActiveKeypad.DateKeypad(spec, onApplyEpochDay)
                        },
                        onRunBackup = onRunBackup,
                        backupRestoreEpoch = backupRestoreEpoch,
                        onBackupRestored = { backupRestoreEpoch++ },
                        driveLockActive = driveLockActive,
                        obdPermissionDeniedFlow = obdPermissionDeniedFlow,
                        onUndoBackupRestore = onUndoBackupRestore,
                        onDriveLockBlocked = onDriveLockBlocked,
                        onHasPreviousBackup = onHasPreviousBackup,
                        onRestorePreviousBackup = onRestorePreviousBackup,
                        backupUndoExpiresAtMonoFlow = backupUndoExpiresAtMonoFlow,
                        remainingBackupUndoMs = remainingBackupUndoMs,
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                }
            }
        }

        val keypadState = activeKeypad
        if (keypadState != null && !driveLockActive) {
            NumericKeypadOverlay(
                spec = keypadState.spec,
                onConfirm = { value ->
                    if (keypadState is ActiveKeypad.IntKeypad) keypadState.onConfirm(value)
                    activeKeypad = null
                },
                onDismiss = { activeKeypad = null },
                onConfirmDateEpochDay = if (keypadState is ActiveKeypad.DateKeypad) {
                    { epochDay -> keypadState.onConfirmEpochDay(epochDay); activeKeypad = null }
                } else null
            )
        }
    }
}

@Composable
private fun StyleAndColorTab(
    prefs: LauncherPrefs,
    dayNight: DayNightDecision,
    draftAccentState: FloatState,
    draftTextState: FloatState,
    onDraftAccentHue: (Float) -> Unit,
    onCommitAccentHue: (Float) -> Unit,
    onDraftTextHue: (Float) -> Unit,
    onCommitTextHue: (Float) -> Unit,
    onAction: (CustomizerAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val leftScrollState = rememberScrollState()
    var wheelAreaHeightDp by remember { mutableFloatStateOf(240f) }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(modifier = Modifier.weight(1.05f).fillMaxHeight()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(leftScrollState)
                    .then(if (isValidScrollMaxValue(leftScrollState.maxValue)) Modifier.padding(end = 6.dp) else Modifier),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SectionLabel("СКИН РАБОЧЕГО СТОЛА")
                for (skin in LauncherSkin.entries) {
                    val active = prefs.skin == skin
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (active) palette.accentSoft else palette.cardElevated, SkinCardShape)
                            .border(
                                width = if (active) 2.dp else 1.dp,
                                color = if (active) palette.accent else palette.interactiveControlBorder,
                                shape = SkinCardShape
                            )
                            .shapeClickable(SkinCardShape, role = Role.RadioButton, selected = active) {
                                onAction(CustomizerAction.SelectSkin(skin))
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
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
                        if (active) {
                            Spacer(Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .background(palette.accent, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                            }
                        }
                    }
                }

                SectionLabel("ДЕНЬ / НОЧЬ (ТЕКУЩИЙ: ${if (palette.isNight) "НОЧЬ" else "ДЕНЬ"} • ${dayNight.source.labelRu})")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ChoicePill("Авто (CAN/Солнце)", prefs.themeOverride == ThemeOverrideMode.AUTO, Modifier.weight(1.25f)) {
                        onAction(CustomizerAction.SelectThemeOverride(ThemeOverrideMode.AUTO))
                    }
                    ChoicePill("День", prefs.themeOverride == ThemeOverrideMode.DAY, Modifier.weight(0.88f), icon = CockpitIcon.SUN) {
                        onAction(CustomizerAction.SelectThemeOverride(ThemeOverrideMode.DAY))
                    }
                    ChoicePill("Ночь", prefs.themeOverride == ThemeOverrideMode.NIGHT, Modifier.weight(0.88f), icon = CockpitIcon.MOON) {
                        onAction(CustomizerAction.SelectThemeOverride(ThemeOverrideMode.NIGHT))
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ChoicePill("Атмосферный фон", prefs.wallpaperEnabled, Modifier.weight(1f)) {
                        onAction(CustomizerAction.ToggleWallpaper(true))
                    }
                    ChoicePill(
                        label = if (palette.isNight) "Чистый OLED чёрный" else "Матовый фон",
                        selected = !prefs.wallpaperEnabled,
                        modifier = Modifier.weight(1f)
                    ) {
                        onAction(CustomizerAction.ToggleWallpaper(false))
                    }
                }
            }
            ScrollEdgeOverlay(
                scrollState = leftScrollState,
                fadeColor = palette.modalCardBg,
                indicatorColor = palette.accentText,
                modifier = Modifier.matchParentSize()
            )
        }

        // Right column: non-scrolling container with adaptive wheelSize via onSizeChanged so
        // ColorWheelPicker drags never fight verticalScroll and swatches never clip at fontScale >= 1.15.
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
                val fs = LocalDensity.current.fontScale
                for (mode in TextTintMode.entries) {
                    val pillLabel = if (mode == TextTintMode.CUSTOM_HUE && fs >= 1.25f) "Свой цвет" else mode.labelRu
                    ChoicePill(
                        label = pillLabel,
                        selected = prefs.textTintMode == mode,
                        modifier = Modifier.weight(1f),
                        contentDesc = mode.labelRu
                    ) {
                        onAction(CustomizerAction.SelectTextTintMode(mode))
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged { sz ->
                        val h = sz.height / density
                        if (h > 40f) wheelAreaHeightDp = h
                    }
            ) {
                if (prefs.textTintMode == TextTintMode.CUSTOM_HUE) {
                    val dualWheelDp = (wheelAreaHeightDp - 148f).coerceIn(78f, 108f).dp
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            LacettiText(
                                text = "РАЗДЕЛЬНАЯ ПАЛИТРА (360°)",
                                color = palette.accentText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 0.7.sp
                            )
                            LiveThemePreviewChip(prefs, draftAccentState, draftTextState)
                        }
                        Row(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            WheelCardPanel(title = "АКЦЕНТ (360°)", modifier = Modifier.weight(1f).fillMaxHeight()) {
                                ColorWheelPicker(
                                    selectedHue = draftAccentState.floatValue,
                                    onHueSelected = onDraftAccentHue,
                                    onHueCommitted = onCommitAccentHue,
                                    wheelSize = dualWheelDp,
                                    compactSwatches = true
                                )
                            }
                            WheelCardPanel(title = "ТЕКСТ (360°)", modifier = Modifier.weight(1f).fillMaxHeight()) {
                                ColorWheelPicker(
                                    selectedHue = draftTextState.floatValue,
                                    onHueSelected = onDraftTextHue,
                                    onHueCommitted = onCommitTextHue,
                                    wheelSize = dualWheelDp,
                                    compactSwatches = true
                                )
                            }
                        }
                    }
                } else {
                    val singleWheelDp = (wheelAreaHeightDp - 110f).coerceIn(104f, 146f).dp
                    WheelCardPanel(
                        title = "ЦВЕТ АКЦЕНТА (360° RGB)",
                        previewHeader = { LiveThemePreviewChip(prefs, draftAccentState, draftTextState) },
                        modifier = Modifier.fillMaxSize()
                    ) {
                        ColorWheelPicker(
                            selectedHue = draftAccentState.floatValue,
                            onHueSelected = onDraftAccentHue,
                            onHueCommitted = onCommitAccentHue,
                            wheelSize = singleWheelDp,
                            compactSwatches = false
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveThemePreviewChip(
    prefs: LauncherPrefs,
    draftAccentState: FloatState,
    draftTextState: FloatState
) {
    val outerPalette = LocalLacettiPalette.current
    LacettiTheme(
        isNight = outerPalette.isNight,
        wallpaperEnabled = prefs.wallpaperEnabled,
        accentHue = draftAccentState.floatValue,
        textTintMode = prefs.textTintMode,
        textHue = draftTextState.floatValue
    ) {
        val palette = LocalLacettiPalette.current
        val clock = rememberClockSnapshot(isNight = palette.isNight)
        Row(
            modifier = Modifier
                .background(palette.cardBg, PreviewChipShape)
                .border(1.dp, palette.accent.copy(alpha = 0.55f), PreviewChipShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(6.dp).background(palette.accent, CircleShape))
            LacettiText(clock.timeText, color = palette.textHero, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, tabularNums = true)
            LacettiText("•", color = palette.textMuted, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
            LacettiText("ОЖ 88°C", color = palette.accentText, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, tabularNums = true)
        }
    }
}

@Composable
private fun WheelCardPanel(
    title: String,
    modifier: Modifier = Modifier,
    previewHeader: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Column(
        modifier = modifier
            .background(palette.cardElevated, WheelPanelShape)
            .border(1.dp, palette.cardBorder, WheelPanelShape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly
    ) {
        if (previewHeader != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                LacettiText(title, color = palette.accentText, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.7.sp)
                previewHeader()
            }
        } else {
            LacettiText(title, color = palette.accentText, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.7.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        }
        content()
    }
}

@Composable
private fun WidgetsBuilderTab(
    prefs: LauncherPrefs,
    editMode: Boolean,
    driveLockActive: Boolean,
    onAction: (CustomizerAction) -> Unit,
    onOpenWidgetPicker: (WidgetPickerTarget) -> Unit,
    onToggleEditModeAndClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val slots = prefs.slotsForCurrentSkin()
    val listState = rememberLazyListState()
    var resetHint by remember { mutableStateOf(false) }
    LaunchedEffect(resetHint) {
        if (resetHint) {
            delay(1_800L)
            resetHint = false
        }
    }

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
                ChoicePill("Правка на экране", editMode, icon = CockpitIcon.EDIT_PENCIL, enabled = !driveLockActive || editMode) { onToggleEditModeAndClose() }
                ChoicePill("+ Android-виджет", false, enabled = !driveLockActive) { onAction(CustomizerAction.PickAppWidget) }
                if (prefs.appWidgetId != -1) {
                    ChoicePill("Очистить виджет", false, enabled = !driveLockActive) { onAction(CustomizerAction.ClearAppWidget) }
                }
                ChoicePill(
                    label = if (resetHint) "Удерж. 1с" else "Сброс",
                    selected = resetHint,
                    enabled = !driveLockActive,
                    contentDesc = "Сбросить виджеты, удерживайте 1 секунду",
                    holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        resetHint = false
                        onAction(CustomizerAction.EditLayout(LayoutCommand.ResetToDefault))
                    }
                ) { resetHint = true }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(end = 6.dp),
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
                                if (slot.visible) palette.accent.copy(alpha = 0.45f) else palette.cardBorder,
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
                            slot.type.toWidgetPickerTarget()?.let { target ->
                                IconChoicePill(CockpitIcon.GEAR, "Настроить слоты: ${slot.type.titleRu}", enabled = !driveLockActive) {
                                    onOpenWidgetPicker(target)
                                }
                            }
                            ChoicePill("▲", false, enabled = !driveLockActive, contentDesc = "Переместить ${slot.type.titleRu} выше") {
                                onAction(CustomizerAction.EditLayout(LayoutCommand.Move(slot.type, -1)))
                            }
                            ChoicePill("▼", false, enabled = !driveLockActive, contentDesc = "Переместить ${slot.type.titleRu} ниже") {
                                onAction(CustomizerAction.EditLayout(LayoutCommand.Move(slot.type, +1)))
                            }
                            ChoicePill("Размер: ${slot.size.label}", slot.visible, enabled = !driveLockActive) {
                                onAction(CustomizerAction.EditLayout(LayoutCommand.CycleSize(slot.type)))
                            }
                            ChoicePill(
                                label = if (slot.visible) "ВКЛ" else "ВЫКЛ",
                                selected = slot.visible,
                                enabled = !driveLockActive
                            ) { onAction(CustomizerAction.EditLayout(LayoutCommand.Toggle(slot.type))) }
                        }
                    }
                }
            }
            LazyListScrollEdgeOverlay(
                listState = listState,
                fadeColor = palette.modalCardBg,
                indicatorColor = palette.accentText,
                modifier = Modifier.matchParentSize()
            )
        }
    }
}

@Composable
private fun TabPill(icon: CockpitIcon, label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    val fg = when { !enabled -> palette.textMuted; selected -> palette.accentText; else -> palette.textPrimary }
    Row(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (selected && enabled) palette.accentSoft else palette.cardElevated, TabPillShape)
            .border(
                if (selected && enabled) 1.5.dp else 1.dp,
                when {
                    !enabled -> palette.cardBorder
                    selected -> palette.accent
                    else -> palette.interactiveControlBorder
                },
                TabPillShape
            )
            .shapeClickable(TabPillShape, enabled = enabled, role = Role.Tab, contentDescription = label, selected = selected) { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CockpitVectorIcon(icon = icon, tint = fg, size = 15.dp, strokeWidth = 1.7.dp)
        LacettiText(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun IconChoicePill(icon: CockpitIcon, contentDesc: String, enabled: Boolean = true, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .widthIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .background(palette.cardElevated, ChoicePillShape)
            .border(1.dp, if (enabled) palette.interactiveControlBorder else palette.cardBorder, ChoicePillShape)
            .shapeClickable(ChoicePillShape, enabled = enabled, role = Role.Button, contentDescription = contentDesc) { onClick() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        CockpitVectorIcon(icon = icon, tint = if (enabled) palette.textPrimary else palette.textMuted, size = 15.dp)
    }
}

@Composable
private fun ChoicePill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    icon: CockpitIcon? = null,
    enabled: Boolean = true,
    contentDesc: String? = null,
    holdDurationMs: Long = 0L,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val compactFont = LocalDensity.current.fontScale >= 1.25f
    val fg = when { !enabled -> palette.textMuted; selected -> palette.accentText; else -> palette.textPrimary }
    val clickMod = if (onLongClick != null && holdDurationMs > 0L) {
        Modifier.destructiveHoldClickable(ChoicePillShape, onHoldConfirmed = onLongClick, holdDurationMs = holdDurationMs, enabled = enabled, role = Role.Button, contentDescription = contentDesc ?: label, selected = selected, onShortTap = onClick)
    } else {
        Modifier.shapeClickable(ChoicePillShape, enabled = enabled, role = Role.Button, contentDescription = contentDesc ?: label, selected = selected, onLongClick = onLongClick, onClick = onClick)
    }
    Row(
        modifier = modifier
            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .widthIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
            .background(if (selected && enabled) palette.accentSoft else palette.cardElevated, ChoicePillShape)
            .border(
                if (selected && enabled) 1.5.dp else 1.dp,
                when {
                    !enabled -> palette.cardBorder
                    selected -> palette.accent
                    else -> palette.interactiveControlBorder
                },
                ChoicePillShape
            )
            .then(clickMod)
            .padding(horizontal = if (compactFont) 7.dp else 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) CockpitVectorIcon(icon = icon, tint = fg, size = 14.dp, strokeWidth = 1.6.dp)
        LacettiText(label, color = fg, fontSize = if (compactFont) 9.5.sp else 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
