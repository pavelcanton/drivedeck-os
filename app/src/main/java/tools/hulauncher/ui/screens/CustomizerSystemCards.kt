package tools.hulauncher.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NO_EMOJI_COMPAT_PLATFORM_STYLE
import tools.hulauncher.ui.components.destructiveHoldClickable
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.theme.LocalLacettiPalette

private val CardRowShape = RoundedCornerShape(14.dp)
private val CardPillShape = RoundedCornerShape(10.dp)

@Immutable
internal data class BackupActionOutcome(
    val statusText: String,
    val restored: Boolean
)

internal fun commitVehicleNameDraft(draft: String, currentVehicleName: String): String? {
    val clean = LauncherPrefs.sanitizeVehicleName(draft)
    return if (clean != currentVehicleName) clean else null
}

internal fun resolveVehicleNameDisposeCommit(
    draft: String,
    lastCommitted: String,
    syncedBackupEpoch: Int = 0,
    currentBackupEpoch: Int = syncedBackupEpoch
): String? {
    if (currentBackupEpoch != syncedBackupEpoch) return null
    return commitVehicleNameDraft(draft, lastCommitted)
}

internal fun truncateVehicleNameDraft(
    raw: String,
    maxLen: Int = LauncherPrefs.MAX_VEHICLE_NAME_LEN
): String {
    val flat = raw.replace('\n', ' ').replace('\r', ' ')
    val limit = maxLen.coerceAtLeast(0)
    var end = minOf(flat.length, limit)
    if (end > 0 && end < flat.length && flat[end - 1].isHighSurrogate()) end--
    return flat.substring(0, end)
}

internal suspend fun executeBackupActionSafely(
    op: BackupOp,
    onRunBackup: suspend (BackupOp) -> String
): BackupActionOutcome = try {
    val text = onRunBackup(op)
    BackupActionOutcome(
        statusText = text,
        restored = op == BackupOp.IMPORT && text.startsWith("Восстановлено", ignoreCase = true)
    )
} catch (ce: CancellationException) {
    throw ce
} catch (_: Exception) {
    BackupActionOutcome(
        statusText = when (op) {
            BackupOp.EXPORT -> "Ошибка сохранения резервной копии"
            BackupOp.IMPORT -> "Ошибка восстановления резервной копии"
        },
        restored = false
    )
}

@Composable
internal fun VehicleNameSettingsCard(
    vehicleName: String,
    onSave: (String) -> Unit,
    backupRestoreEpoch: Int = 0,
    driveLockActive: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val draftState = remember { mutableStateOf(vehicleName) }
    val lastCommittedState = remember { mutableStateOf(vehicleName) }
    val syncedBackupEpoch = remember { mutableIntStateOf(backupRestoreEpoch) }
    val latestBackupEpoch = rememberUpdatedState(backupRestoreEpoch)
    val latestDriveLock = rememberUpdatedState(driveLockActive)
    LaunchedEffect(vehicleName, backupRestoreEpoch) {
        draftState.value = vehicleName
        lastCommittedState.value = vehicleName
        syncedBackupEpoch.intValue = backupRestoreEpoch
    }
    LaunchedEffect(driveLockActive) {
        if (driveLockActive) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
    var isFocused by remember { mutableStateOf(false) }
    val draft = draftState.value
    val dirty = !driveLockActive && LauncherPrefs.sanitizeVehicleName(draft) != lastCommittedState.value
    val latestOnSave by rememberUpdatedState(onSave)

    DisposableEffect(focusManager, keyboardController) {
        onDispose {
            if (!latestDriveLock.value) {
                resolveVehicleNameDisposeCommit(
                    draft = draftState.value,
                    lastCommitted = lastCommittedState.value,
                    syncedBackupEpoch = syncedBackupEpoch.intValue,
                    currentBackupEpoch = latestBackupEpoch.value
                )?.let(latestOnSave)
            }
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    fun commit() {
        if (driveLockActive) return
        val clean = LauncherPrefs.sanitizeVehicleName(draftState.value)
        val prev = lastCommittedState.value
        draftState.value = clean
        lastCommittedState.value = clean
        if (clean != prev) onSave(clean)
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    fun clearToNeutral() {
        if (driveLockActive) return
        val prev = lastCommittedState.value
        draftState.value = ""
        lastCommittedState.value = ""
        if (prev.isNotEmpty()) onSave("")
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, CardRowShape)
            .border(1.dp, palette.cardBorder, CardRowShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText(
                text = if (vehicleName.isNotEmpty()) "Название автомобиля: $vehicleName" else "Название автомобиля (в заголовке экрана)",
                color = palette.textHero,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            LacettiText(
                text = "${draft.length}/${LauncherPrefs.MAX_VEHICLE_NAME_LEN}",
                color = if (draft.length >= LauncherPrefs.MAX_VEHICLE_NAME_LEN) palette.accentText else palette.textMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                tabularNums = true
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = draft,
                onValueChange = { raw -> if (!driveLockActive) draftState.value = truncateVehicleNameDraft(raw) },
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
                keyboardActions = KeyboardActions(onDone = { commit() }),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                    .onFocusChanged { isFocused = it.isFocused && !driveLockActive }
                    .background(palette.cardBg, CardPillShape)
                    .border(
                        width = if (isFocused || dirty) 1.5.dp else 1.dp,
                        color = if (isFocused || dirty) palette.accent else palette.inputBorder,
                        shape = CardPillShape
                    ),
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (draft.isEmpty()) {
                            LacettiText(
                                text = if (driveLockActive) {
                                    "Только на стоянке • Ввод заблокирован в движении"
                                } else {
                                    "Название авто (напр. Lacetti) — пусто = нейтрально"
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
            SysPill("Применить", selected = dirty, enabled = !driveLockActive) { commit() }
            SysPill(
                label = "",
                selected = false,
                enabled = !driveLockActive,
                modifier = Modifier.widthIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP),
                contentDesc = "Очистить название авто",
                trailingIcon = CockpitIcon.CLOSE
            ) {
                clearToNeutral()
            }
        }
    }
}

private val EMPTY_BACKUP_UNDO_FLOW: StateFlow<Long> = MutableStateFlow(0L)

@Composable
internal fun BackupSettingsCard(
    onRunBackup: suspend (BackupOp) -> String,
    onBackupRestored: () -> Unit = {},
    onUndoRestore: (suspend () -> String)? = null,
    driveLockActive: Boolean = false,
    onDriveLockBlocked: () -> Unit = {},
    onHasPreviousBackup: () -> Boolean = { false },
    onRestorePreviousBackup: (suspend () -> String)? = null,
    backupUndoExpiresAtMonoFlow: StateFlow<Long> = EMPTY_BACKUP_UNDO_FLOW,
    remainingBackupUndoMs: () -> Long = { 0L }
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var statusText by remember { mutableStateOf("Файл: /sdcard/hulauncher/backup.json (с ротацией в backup.prev.json)") }
    var restoreHint by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val undoExpiresAtMono by backupUndoExpiresAtMonoFlow.collectAsStateWithLifecycle()
    var undoAvailable by remember(undoExpiresAtMono) { mutableStateOf(remainingBackupUndoMs() > 0L) }
    var undoEpoch by remember { mutableIntStateOf(0) }
    var prevBackupAvailable by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        prevBackupAvailable = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { onHasPreviousBackup() }
    }

    LaunchedEffect(restoreHint) {
        if (restoreHint != null) {
            delay(1_800L)
            restoreHint = null
        }
    }
    LaunchedEffect(undoExpiresAtMono, undoEpoch) {
        val remMs = remainingBackupUndoMs()
        if (remMs > 0L) {
            undoAvailable = true
            delay(remMs + 25L)
            undoAvailable = remainingBackupUndoMs() > 0L
        } else if (undoEpoch > 0 && undoExpiresAtMono == 0L) {
            delay(60_000L)
            undoAvailable = false
        } else {
            undoAvailable = false
        }
    }

    fun trigger(op: BackupOp) {
        if (driveLockActive) { onDriveLockBlocked(); return }
        if (busy) return
        busy = true
        scope.launch {
            try {
                val outcome = executeBackupActionSafely(op, onRunBackup)
                statusText = outcome.statusText
                if (op == BackupOp.EXPORT) {
                    prevBackupAvailable = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { onHasPreviousBackup() }
                }
                if (outcome.restored) {
                    if (onUndoRestore != null) {
                        undoAvailable = true
                        undoEpoch++
                    }
                    onBackupRestored()
                }
            } finally {
                busy = false
            }
        }
    }

    fun triggerRestorePrevious() {
        if (driveLockActive) { onDriveLockBlocked(); return }
        val cb = onRestorePreviousBackup ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                val msg = cb()
                statusText = msg
                if (msg.startsWith("Восстановлен")) {
                    if (onUndoRestore != null) { undoAvailable = true; undoEpoch++ }
                    onBackupRestored()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                statusText = "Ошибка восстановления предыдущей копии"
            } finally {
                busy = false
            }
        }
    }

    fun triggerUndo() {
        if (driveLockActive) { onDriveLockBlocked(); return }
        val cb = onUndoRestore ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                statusText = cb()
                undoAvailable = false
                onBackupRestored()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                statusText = "Ошибка отката резервной копии"
            } finally {
                busy = false
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, CardRowShape)
            .border(1.dp, palette.cardBorder, CardRowShape)
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            LacettiText("Резервная копия настроек (backup.json)", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            LacettiText(
                text = if (driveLockActive) "Только на стоянке • Резервное копирование заблокировано в движении" else statusText,
                color = palette.textSecondary,
                fontSize = 11.sp
            )
        }
        Spacer(Modifier.width(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (undoAvailable && onUndoRestore != null) {
                SysPill("Откатить", selected = true, enabled = !busy, visuallyDisabled = busy || driveLockActive) { triggerUndo() }
            }
            if (prevBackupAvailable && onRestorePreviousBackup != null) {
                SysPill("Пред. копия", selected = false, enabled = !busy, visuallyDisabled = busy || driveLockActive) { triggerRestorePrevious() }
            }
            SysPill(if (busy) "..." else "Сохранить", selected = true, enabled = !busy, visuallyDisabled = busy || driveLockActive) { trigger(BackupOp.EXPORT) }
            Box(
                modifier = Modifier
                    .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                    .background(palette.cardBg, CardPillShape)
                    .border(1.dp, if (busy || driveLockActive) palette.cardBorder else palette.interactiveControlBorder, CardPillShape)
                    .destructiveHoldClickable(
                        shape = CardPillShape,
                        holdDurationMs = if (driveLockActive) 0L else DESTRUCTIVE_HOLD_DURATION_MS,
                        enabled = !busy,
                        role = Role.Button,
                        contentDescription = "Восстановить настройки, удерживайте 1 секунду",
                        onShortTap = { if (driveLockActive) onDriveLockBlocked() else restoreHint = "Удерживайте 1 сек" },
                        onHoldConfirmed = {
                            if (driveLockActive) {
                                onDriveLockBlocked()
                            } else {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                restoreHint = null
                                trigger(BackupOp.IMPORT)
                            }
                        }
                    )
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(
                    text = if (busy) "..." else restoreHint ?: "Восстановить (удерж.)",
                    color = if (busy || driveLockActive) palette.textMuted else palette.textPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun SysPill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    visuallyDisabled: Boolean = !enabled,
    contentDesc: String? = null,
    trailingIcon: CockpitIcon? = null,
    minHeight: Dp = CockpitMetrics.HEADER_CHIP_MIN_DP,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val muted = !enabled || visuallyDisabled
    val fg = when {
        muted -> palette.textMuted
        selected -> palette.accentText
        else -> palette.textPrimary
    }
    Row(
        modifier = modifier
            .heightIn(min = minHeight)
            .widthIn(min = minHeight)
            .background(if (selected && !muted) palette.accentSoft else palette.cardBg, CardPillShape)
            .border(
                if (selected && !muted) 1.5.dp else 1.dp,
                when {
                    muted -> palette.cardBorder
                    selected -> palette.accent
                    else -> palette.interactiveControlBorder
                },
                CardPillShape
            )
            .shapeClickable(
                shape = CardPillShape,
                enabled = enabled,
                role = Role.Button,
                contentDescription = contentDesc ?: label,
                selected = selected
            ) { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (label.isNotEmpty()) {
            LacettiText(
                text = label,
                color = fg,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                tabularNums = true
            )
        }
        if (trailingIcon != null) {
            CockpitVectorIcon(icon = trailingIcon, tint = fg, size = 13.dp, strokeWidth = 1.8.dp)
        }
    }
}
