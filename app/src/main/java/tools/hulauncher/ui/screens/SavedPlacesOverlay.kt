package tools.hulauncher.ui.screens

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.*
import tools.hulauncher.ui.theme.*
import kotlin.math.round
import java.util.Locale

private val PlacesModalShape = RoundedCornerShape(22.dp)
private val PlacesCardShape = RoundedCornerShape(14.dp)
private val PlacesPillShape = RoundedCornerShape(11.dp)
private val PlacesIconWellShape = RoundedCornerShape(10.dp)
private val PlacesInputShape = RoundedCornerShape(10.dp)
private const val DISPLAY_COORD_QUANT_SCALE = 10_000.0 // ~11.1 m lat / ~6.3 m lon at 55°N

@Immutable
internal data class PlacesDisplayFixSlice(
    val hasFix: Boolean,
    val quantizedLat: Double,
    val quantizedLon: Double
)

@Immutable
private data class ActiveFinishTarget(
    val label: String,
    val lat: Double,
    val lon: Double
)

internal fun TelemetryState.toHasValidFixSlice(): Boolean =
    hasFix && SavedPlacesCatalog.isValidMercatorCoord(lat, lon)

internal fun TelemetryState.toPlacesDisplayFixSlice(): PlacesDisplayFixSlice {
    if (!toHasValidFixSlice()) {
        return PlacesDisplayFixSlice(hasFix = false, quantizedLat = 0.0, quantizedLon = 0.0)
    }
    return PlacesDisplayFixSlice(
        hasFix = true,
        quantizedLat = round(lat * DISPLAY_COORD_QUANT_SCALE) / DISPLAY_COORD_QUANT_SCALE,
        quantizedLon = round(lon * DISPLAY_COORD_QUANT_SCALE) / DISPLAY_COORD_QUANT_SCALE
    )
}

internal fun resolveLiveSaveCoords(telemetry: TelemetryState): Pair<Double, Double>? =
    if (telemetry.toHasValidFixSlice()) telemetry.lat to telemetry.lon else null

private fun ActiveRouteState.toFinishTarget(): ActiveFinishTarget? = when (this) {
    is ActiveRouteState.Active -> ActiveFinishTarget(label = label, lat = destLat, lon = destLon)
    else -> null
}

private fun savedPlaceCockpitIcon(icon: SavedPlaceIcon): CockpitIcon = when (icon) {
    SavedPlaceIcon.HOME -> CockpitIcon.HOME_HOUSE
    SavedPlaceIcon.WORK -> CockpitIcon.STAR_FILLED
    SavedPlaceIcon.GARAGE -> CockpitIcon.CAR_OBD
    SavedPlaceIcon.DACHA -> CockpitIcon.SUN
    SavedPlaceIcon.FUEL -> CockpitIcon.MAP_PIN
    SavedPlaceIcon.SERVICE -> CockpitIcon.GEAR
    SavedPlaceIcon.PIN -> CockpitIcon.MAP_PIN
}

private fun formatCoordsFallback(lat: Double, lon: Double): String =
    String.format(Locale.US, "%.4f, %.4f", lat, lon)

/**
 * Opaque HSR offline Saved Places & 1-Tap Quick-Route Hub (max 8 slots).
 * Zero FBO, zero Material3, zero `StateFlow.value` reads, 48dp+ automotive touch targets,
 * 360° WCAG AA+ contrast, and 1-second long-press delete confirmation.
 */
@Composable
internal fun SavedPlacesOverlay(
    places: List<SavedPlace>,
    telemetryFlow: StateFlow<TelemetryState>,
    routeFlow: StateFlow<ActiveRouteState>,
    onSavePlace: (label: String, lat: Double, lon: Double, icon: SavedPlaceIcon) -> Unit,
    onRemovePlace: (String) -> Unit,
    onRouteOnMinimap: (SavedPlace) -> Unit,
    onOpenInYandex: (SavedPlace) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    driveLockActive: Boolean = false,
    onDriveLockBlocked: () -> Unit = {},
    onRestorePlaces: ((List<SavedPlace>) -> Unit)? = null,
    preferredNavLabel: String = "Я.Карты",
    onOpenTripHistory: (() -> Unit)? = null,
    onPostNotice: ((String, Boolean) -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }

    LaunchedEffect(driveLockActive) {
        if (driveLockActive) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    DisposableEffect(focusManager, keyboardController) {
        onDispose {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    val gpsFixSliceFlow = remember(telemetryFlow) {
        telemetryFlow.map { it.toHasValidFixSlice() to it.satellitesVisible }.distinctUntilChanged()
    }
    val initialGpsFixSlice = remember(telemetryFlow) {
        readInitialSlice(telemetryFlow) { it.toHasValidFixSlice() to it.satellitesVisible }
    }
    val gpsFixSlice by gpsFixSliceFlow.collectAsStateWithLifecycle(initialValue = initialGpsFixSlice)
    val hasValidFix = gpsFixSlice.first
    val satellitesVisible = gpsFixSlice.second

    val finishFlow = remember(routeFlow) {
        routeFlow.map(ActiveRouteState::toFinishTarget).distinctUntilChanged()
    }
    val initialFinish = remember(routeFlow) { readInitialSlice(routeFlow, ActiveRouteState::toFinishTarget) }
    val finishTarget by finishFlow.collectAsStateWithLifecycle(initialValue = initialFinish)

    var selectedIcon by remember { mutableStateOf(SavedPlaceIcon.HOME) }
    var customLabel by remember { mutableStateOf("") }
    var deleteHintId by remember { mutableStateOf<String?>(null) }
    var savedFlash by remember { mutableStateOf(SavedFlashSource.NONE) }
    val placeUndoCtrl = remember { DestructiveUndoController<SavedPlaceUndoSnapshot>(DESTRUCTIVE_UNDO_TIMEOUT_MS) }
    var undoDeletedLabel by remember { mutableStateOf<String?>(null) }
    var undoToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(deleteHintId) { if (deleteHintId != null) { delay(2_500L); deleteHintId = null } }
    LaunchedEffect(savedFlash) { if (savedFlash != SavedFlashSource.NONE) { delay(1_400L); savedFlash = SavedFlashSource.NONE } }
    LaunchedEffect(places.size) {
        if (places.size >= SavedPlacesCatalog.MAX_PLACES && undoDeletedLabel != null) {
            placeUndoCtrl.clear()
            undoDeletedLabel = null
        }
    }
    LaunchedEffect(undoToken) {
        if (undoDeletedLabel != null) {
            delay(DESTRUCTIVE_UNDO_TIMEOUT_MS)
            placeUndoCtrl.expireIfDue(SystemClock.elapsedRealtime())
            undoDeletedLabel = null
        }
    }

    val isFull = places.size >= SavedPlacesCatalog.MAX_PLACES
    val canSaveHere = !driveLockActive && !isFull && hasValidFix
    val currentFinish = finishTarget
    val canSaveFinish = !driveLockActive && !isFull && currentFinish != null &&
        SavedPlacesCatalog.isValidMercatorCoord(currentFinish.lat, currentFinish.lon)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.modalScrim)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.modalCardBg, PlacesModalShape)
                .border(1.dp, palette.cardBorder, PlacesModalShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SavedPlacesHeader(
                count = places.size,
                showUndo = undoDeletedLabel != null && !driveLockActive && onRestorePlaces != null,
                onUndoDelete = {
                    val prevLabel = undoDeletedLabel
                    val restored = restoreSavedPlaceFromUndo(placeUndoCtrl, SystemClock.elapsedRealtime(), places)
                    if (restored != null) {
                        onRestorePlaces?.invoke(restored)
                    } else if (places.size >= SavedPlacesCatalog.MAX_PLACES && prevLabel != null) {
                        onPostNotice?.invoke("Лимит ${SavedPlacesCatalog.MAX_PLACES} мест заполнен — «$prevLabel» не восстановлено", true)
                    }
                    undoDeletedLabel = null
                },
                onOpenTripHistory = onOpenTripHistory,
                onClose = onClose
            )

            SavedPlacesCaptureBar(
                selectedIcon = selectedIcon,
                customLabel = customLabel,
                driveLockActive = driveLockActive,
                isFull = isFull,
                hasValidFix = hasValidFix,
                satellitesVisible = satellitesVisible,
                canSaveHere = canSaveHere,
                savedFlash = savedFlash,
                finishTarget = finishTarget,
                canSaveFinish = canSaveFinish,
                onSelectIcon = { if (driveLockActive) onDriveLockBlocked() else selectedIcon = it },
                onLabelChange = { raw ->
                    if (driveLockActive) return@SavedPlacesCaptureBar
                    val flat = raw.replace('\n', ' ').replace('\r', ' ')
                    var end = minOf(flat.length, SavedPlacesCatalog.MAX_LABEL_LEN)
                    if (end > 0 && end < flat.length && flat[end - 1].isHighSurrogate()) end--
                    customLabel = flat.substring(0, end)
                },
                onClearFocus = { focusManager.clearFocus(force = true); keyboardController?.hide() },
                onSaveHere = {
                    if (driveLockActive) { onDriveLockBlocked(); return@SavedPlacesCaptureBar }
                    val coords = resolveLiveSaveCoords(readInitialState(telemetryFlow)) ?: return@SavedPlacesCaptureBar
                    focusManager.clearFocus(force = true); keyboardController?.hide()
                    val label = customLabel.trim().ifEmpty { selectedIcon.labelRu }
                    onSavePlace(label, coords.first, coords.second, selectedIcon)
                    customLabel = ""; savedFlash = SavedFlashSource.HERE
                },
                onSaveFinish = {
                    if (driveLockActive) { onDriveLockBlocked(); return@SavedPlacesCaptureBar }
                    val target = finishTarget ?: return@SavedPlacesCaptureBar
                    focusManager.clearFocus(force = true); keyboardController?.hide()
                    val label = customLabel.trim().ifEmpty { target.label.ifBlank { selectedIcon.labelRu } }
                    onSavePlace(label, target.lat, target.lon, selectedIcon)
                    customLabel = ""; savedFlash = SavedFlashSource.FINISH
                }
            )

            SavedPlacesListLeaf(
                places = places,
                telemetryFlow = telemetryFlow,
                hasValidFix = hasValidFix,
                satellitesVisible = satellitesVisible,
                driveLockActive = driveLockActive,
                preferredNavLabel = preferredNavLabel,
                deleteHintId = deleteHintId,
                onRouteOnMinimap = onRouteOnMinimap,
                onOpenInYandex = onOpenInYandex,
                onDeleteTap = { place ->
                    if (driveLockActive) onDriveLockBlocked() else deleteHintId = place.id
                },
                onDeleteLongPress = { place ->
                    if (driveLockActive) {
                        onDriveLockBlocked()
                    } else {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        deleteHintId = null
                        if (onRestorePlaces != null) {
                            placeUndoCtrl.record(
                                DestructiveUndoKind.SAVED_PLACE_DELETE,
                                SavedPlaceUndoSnapshot(place),
                                "Удалено: ${place.label}",
                                SystemClock.elapsedRealtime()
                            )
                            undoDeletedLabel = place.label
                            undoToken++
                        }
                        onRemovePlace(place.id)
                    }
                },
                modifier = Modifier.weight(1f).fillMaxWidth()
            )
        }
    }
}

@Composable
private fun SavedPlacesHeader(
    count: Int,
    showUndo: Boolean,
    onUndoDelete: () -> Unit,
    onOpenTripHistory: (() -> Unit)?,
    onClose: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            CockpitVectorIcon(icon = CockpitIcon.STAR_FILLED, tint = palette.accentText, size = 18.dp, strokeWidth = 1.8.dp)
            LacettiText(
                text = "Избранные места",
                color = palette.textHero,
                fontSize = 16.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Box(
                modifier = Modifier
                    .background(palette.accentSoft, PlacesPillShape)
                    .border(1.dp, palette.cardBorder, PlacesPillShape)
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                LacettiText("$count/${SavedPlacesCatalog.MAX_PLACES}", color = palette.accentText, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, tabularNums = true, maxLines = 1)
            }
        }
        Spacer(Modifier.width(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (showUndo) {
                DestructiveUndoChip(
                    onUndo = onUndoDelete,
                    minHeight = CockpitMetrics.PRIMARY_TOUCH_MIN_DP,
                    hitMinHeight = CockpitMetrics.PRIMARY_TOUCH_MIN_DP
                )
            }
            if (onOpenTripHistory != null) {
                Row(
                    modifier = Modifier
                        .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                        .background(palette.cardElevated, PlacesPillShape)
                        .border(1.dp, palette.interactiveControlBorder, PlacesPillShape)
                        .shapeClickable(PlacesPillShape, role = Role.Button, contentDescription = "Открыть журнал поездок и парковку") {
                            onOpenTripHistory()
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LacettiText("Журнал", color = palette.textPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
            Row(
                modifier = Modifier
                    .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .background(rememberAccentSheenBrush(palette), PlacesPillShape)
                    .border(1.dp, palette.accent, PlacesPillShape)
                    .shapeClickable(PlacesPillShape, role = Role.Button, contentDescription = "Закрыть избранные места") {
                        onClose()
                    }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SavedPlacesListLeaf(
    places: List<SavedPlace>,
    telemetryFlow: StateFlow<TelemetryState>,
    hasValidFix: Boolean,
    satellitesVisible: Int,
    driveLockActive: Boolean,
    preferredNavLabel: String,
    deleteHintId: String?,
    onRouteOnMinimap: (SavedPlace) -> Unit,
    onOpenInYandex: (SavedPlace) -> Unit,
    onDeleteTap: (SavedPlace) -> Unit,
    onDeleteLongPress: (SavedPlace) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val listScroll = rememberScrollState()
    Box(modifier = modifier) {
        if (places.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.cardElevated, PlacesCardShape)
                    .border(1.dp, palette.cardBorder, PlacesCardShape)
                    .padding(20.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(
                    text = resolveSavedPlacesEmptyCopy(hasValidFix, satellitesVisible),
                    color = palette.textSecondary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            val displayFixFlow = remember(telemetryFlow) {
                telemetryFlow.map(TelemetryState::toPlacesDisplayFixSlice).distinctUntilChanged()
            }
            val initialDisplayFix = remember(telemetryFlow) {
                readInitialSlice(telemetryFlow, TelemetryState::toPlacesDisplayFixSlice)
            }
            val displayFix by displayFixFlow.collectAsStateWithLifecycle(initialValue = initialDisplayFix)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(listScroll)
                    .then(if (isValidScrollMaxValue(listScroll.maxValue)) Modifier.padding(end = 6.dp) else Modifier),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for (place in places) {
                    key(place.id) {
                        SavedPlaceRow(
                            place = place,
                            fix = displayFix,
                            driveLockActive = driveLockActive,
                            preferredNavLabel = preferredNavLabel,
                            showDeleteHint = deleteHintId == place.id,
                            onRouteOnMinimap = { onRouteOnMinimap(place) },
                            onOpenInYandex = { onOpenInYandex(place) },
                            onDeleteTap = { onDeleteTap(place) },
                            onDeleteLongPress = { onDeleteLongPress(place) }
                        )
                    }
                }
            }
            ScrollEdgeOverlay(
                scrollState = listScroll,
                fadeColor = palette.modalCardBg,
                indicatorColor = palette.accentText,
                modifier = Modifier.matchParentSize()
            )
        }
    }
}

@Composable
private fun SavedPlacesCaptureBar(
    selectedIcon: SavedPlaceIcon,
    customLabel: String,
    driveLockActive: Boolean,
    isFull: Boolean,
    hasValidFix: Boolean,
    satellitesVisible: Int,
    canSaveHere: Boolean,
    savedFlash: SavedFlashSource,
    finishTarget: ActiveFinishTarget?,
    canSaveFinish: Boolean,
    onSelectIcon: (SavedPlaceIcon) -> Unit,
    onLabelChange: (String) -> Unit,
    onClearFocus: () -> Unit,
    onSaveHere: () -> Unit,
    onSaveFinish: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, PlacesCardShape)
            .border(1.dp, palette.cardBorder, PlacesCardShape)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (driveLockActive) {
            LacettiText(
                text = "Только на стоянке • Добавление и удаление мест заблокировано в движении",
                color = palette.warning,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            for (icon in SavedPlaceIcon.entries) {
                val active = icon == selectedIcon
                val pillBorder = when {
                    driveLockActive -> palette.cardBorder
                    active -> palette.accent
                    else -> palette.interactiveControlBorder
                }
                val pillFg = when {
                    driveLockActive -> palette.textMuted
                    active -> palette.accentText
                    else -> palette.textPrimary
                }
                Row(
                    modifier = Modifier
                        .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                        .background(if (active && !driveLockActive) palette.accentSoft else palette.cardBg, PlacesPillShape)
                        .border(if (active && !driveLockActive) 1.5.dp else 1.dp, pillBorder, PlacesPillShape)
                        .shapeClickable(
                            shape = PlacesPillShape,
                            role = Role.RadioButton,
                            contentDescription = "Категория места: ${icon.labelRu}",
                            selected = active,
                            onClick = { onSelectIcon(icon) }
                        )
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(
                        icon = savedPlaceCockpitIcon(icon),
                        tint = if (driveLockActive) palette.textMuted else if (active) palette.accentText else palette.textSecondary,
                        size = 14.dp,
                        strokeWidth = 1.8.dp
                    )
                    LacettiText(text = icon.labelRu, color = pillFg, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
        }

        var isLabelFocused by remember { mutableStateOf(false) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = customLabel,
                onValueChange = { if (!driveLockActive) onLabelChange(it) },
                enabled = !driveLockActive,
                readOnly = driveLockActive,
                singleLine = true,
                textStyle = TextStyle(
                    color = if (driveLockActive) palette.textMuted else palette.textHero,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    platformStyle = NO_EMOJI_COMPAT_PLATFORM_STYLE
                ),
                cursorBrush = SolidColor(palette.accentText),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onClearFocus() }),
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { isLabelFocused = it.isFocused && !driveLockActive },
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(palette.cardBg, PlacesInputShape)
                            .border(
                                width = if (isLabelFocused) 1.5.dp else 1.dp,
                                color = if (isLabelFocused) palette.accent else palette.inputBorder,
                                shape = PlacesInputShape
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (customLabel.isEmpty()) {
                            LacettiText(
                                text = if (driveLockActive) {
                                    "Только на стоянке • Ввод заблокирован в движении"
                                } else {
                                    "Название (по умолч. ${selectedIcon.labelRu})"
                                },
                                color = palette.textSecondary,
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        innerTextField()
                    }
                }
            )

            val flashedHere = savedFlash == SavedFlashSource.HERE
            val flashedFinish = savedFlash == SavedFlashSource.FINISH
            CaptureActionButton(
                label = if (isFull && !driveLockActive && !flashedHere) "Лимит 8"
                else resolveSaveHereLabel(hasValidFix, satellitesVisible, driveLockActive, flashedHere),
                icon = if (flashedHere) CockpitIcon.CHECK else CockpitIcon.MAP_PIN,
                activeStyle = canSaveHere || flashedHere,
                clickable = canSaveHere || driveLockActive,
                emphasized = canSaveHere || flashedHere,
                contentDesc = "Сохранить текущие GPS-координаты в избранное",
                onClick = onSaveHere
            )

            if (finishTarget != null) {
                CaptureActionButton(
                    label = if (flashedFinish) "Сохранено ✓" else "Сохранить финиш",
                    icon = if (flashedFinish) CockpitIcon.CHECK else CockpitIcon.STAR_OUTLINE,
                    activeStyle = canSaveFinish || flashedFinish,
                    clickable = canSaveFinish || driveLockActive,
                    emphasized = flashedFinish,
                    contentDesc = "Сохранить конечную точку активного маршрута",
                    onClick = onSaveFinish
                )
            }
        }
    }
}

@Composable
private fun CaptureActionButton(
    label: String,
    icon: CockpitIcon,
    activeStyle: Boolean,
    clickable: Boolean,
    emphasized: Boolean,
    contentDesc: String,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val bgModifier = when {
        activeStyle && emphasized -> Modifier.background(rememberAccentSheenBrush(palette), PlacesPillShape)
        activeStyle -> Modifier.background(palette.accentSoft, PlacesPillShape)
        else -> Modifier.background(palette.cardBg, PlacesPillShape)
    }
    val borderColor = if (activeStyle) palette.accent else palette.cardBorder
    val fgColor = when {
        activeStyle && emphasized -> palette.onAccent
        activeStyle -> palette.accentText
        else -> palette.textMuted
    }
    Row(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .then(bgModifier)
            .border(1.dp, borderColor, PlacesPillShape)
            .shapeClickable(
                shape = PlacesPillShape,
                enabled = clickable,
                role = Role.Button,
                contentDescription = contentDesc,
                onClick = onClick
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CockpitVectorIcon(icon = icon, tint = fgColor, size = 14.dp, strokeWidth = 1.9.dp)
        LacettiText(text = label, color = fgColor, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

@Composable
private fun SavedPlaceRow(
    place: SavedPlace,
    fix: PlacesDisplayFixSlice,
    driveLockActive: Boolean,
    preferredNavLabel: String,
    showDeleteHint: Boolean,
    onRouteOnMinimap: () -> Unit,
    onOpenInYandex: () -> Unit,
    onDeleteTap: () -> Unit,
    onDeleteLongPress: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val distanceLabel = remember(fix.hasFix, fix.quantizedLat, fix.quantizedLon, place.lat, place.lon) {
        if (fix.hasFix) {
            SavedPlacesCatalog.formatDistanceAndBearingRu(fix.quantizedLat, fix.quantizedLon, place.lat, place.lon)
                .ifEmpty { formatCoordsFallback(place.lat, place.lon) }
        } else {
            formatCoordsFallback(place.lat, place.lon)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, PlacesCardShape)
            .border(1.dp, palette.cardBorder, PlacesCardShape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                .shapeClickable(
                    shape = PlacesPillShape,
                    role = Role.Button,
                    contentDescription = "Построить маршрут на мини-карте: ${place.label}",
                    onClick = onRouteOnMinimap
                )
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(40.dp).background(palette.accentSoft, PlacesIconWellShape).border(1.dp, palette.cardBorder, PlacesIconWellShape),
                contentAlignment = Alignment.Center
            ) {
                CockpitVectorIcon(icon = savedPlaceCockpitIcon(place.icon), tint = palette.accentText, size = 18.dp, strokeWidth = 1.9.dp)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                LacettiText(place.label, color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                LacettiText("${place.icon.labelRu} • $distanceLabel", color = palette.textSecondary, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, tabularNums = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                modifier = Modifier
                    .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .background(palette.accentSoft, PlacesPillShape)
                    .border(1.dp, palette.accent, PlacesPillShape)
                    .shapeClickable(
                        shape = PlacesPillShape,
                        role = Role.Button,
                        contentDescription = "Построить маршрут на мини-карте: ${place.label}",
                        onClick = onRouteOnMinimap
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CockpitVectorIcon(icon = CockpitIcon.MAP_PIN, tint = palette.accentText, size = 14.dp, strokeWidth = 1.9.dp)
                LacettiText("На карту", color = palette.accentText, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }

            Row(
                modifier = Modifier
                    .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .background(palette.cardBg, PlacesPillShape)
                    .border(1.dp, palette.interactiveControlBorder, PlacesPillShape)
                    .shapeClickable(
                        shape = PlacesPillShape,
                        role = Role.Button,
                        contentDescription = "Открыть в $preferredNavLabel: ${place.label}",
                        onClick = onOpenInYandex
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText(preferredNavLabel, color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                CockpitVectorIcon(icon = CockpitIcon.EXTERNAL_ARROW, tint = palette.textSecondary, size = 12.dp, strokeWidth = 1.9.dp)
            }

            Box(
                modifier = Modifier
                    .widthIn(min = 68.dp)
                    .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .background(if (showDeleteHint && !driveLockActive) palette.danger else palette.cardBg, PlacesPillShape)
                    .border(
                        if (showDeleteHint && !driveLockActive) 1.5.dp else 1.dp,
                        if (showDeleteHint && !driveLockActive) palette.danger else if (driveLockActive) palette.cardBorder else palette.interactiveControlBorder,
                        PlacesPillShape
                    )
                    .destructiveHoldClickable(
                        shape = PlacesPillShape,
                        holdDurationMs = DESTRUCTIVE_HOLD_DURATION_MS,
                        enabled = true,
                        role = Role.Button,
                        contentDescription = "Удалить точку ${place.label}, удерживайте 1 секунду",
                        onShortTap = onDeleteTap,
                        onHoldConfirmed = onDeleteLongPress
                    )
                    .padding(horizontal = if (showDeleteHint && !driveLockActive) 10.dp else 14.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                if (showDeleteHint && !driveLockActive) {
                    LacettiText("Удерж.", color = palette.onDanger, fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                } else {
                    CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = if (driveLockActive) palette.textMuted else palette.textSecondary, size = 14.dp, strokeWidth = 2.dp)
                }
            }
        }
    }
}
