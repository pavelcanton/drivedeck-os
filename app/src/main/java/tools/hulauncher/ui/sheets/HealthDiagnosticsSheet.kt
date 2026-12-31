package tools.hulauncher.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.HealthStatus
import tools.hulauncher.automotive.SubsystemHealthDiagnostics
import tools.hulauncher.automotive.SubsystemHealthItem
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.ScrollEdgeOverlay
import tools.hulauncher.ui.components.isValidScrollMaxValue
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import java.util.concurrent.atomic.AtomicBoolean

private val DiagSheetShape = RoundedCornerShape(22.dp)
private val DiagCardShape = RoundedCornerShape(14.dp)
private val DiagPillShape = RoundedCornerShape(11.dp)
private val DiagBadgeShape = RoundedCornerShape(7.dp)

/**
 * Pure-JVM synchronous CAS re-entrancy guard and exception boundary for support report export
 * so rapid double-taps before recomposition/coroutine start cannot overlap and non-cancellation
 * I/O/Security exceptions never escape uncaught (BUG-001).
 */
internal class SupportExportCoordinator {
    private val inFlight = AtomicBoolean(false)

    fun tryAcquire(): Boolean = inFlight.compareAndSet(false, true)

    fun release() {
        inFlight.set(false)
    }

    suspend fun executeExportSafely(
        exportAction: suspend () -> String,
        onStateChanged: (Boolean) -> Unit = {}
    ): String? {
        if (!tryAcquire()) return null
        onStateChanged(true)
        return try {
            exportAction()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            "Ошибка экспорта диагностического отчёта"
        } finally {
            release()
            onStateChanged(false)
        }
    }
}

internal fun shouldUseCompactHealthRowFit(fontScale: Float): Boolean =
    !fontScale.isFinite() || fontScale <= 1.05f

internal fun computeHealthSheetRowsTotalHeightDp(rowCount: Int, compactFit: Boolean): Float {
    val n = rowCount.coerceAtLeast(0)
    if (n == 0) return 0f
    val rowH = if (compactFit) 44f else 62f
    val gap = if (compactFit) 5f else 8f
    return n * rowH + (n - 1) * gap
}

internal fun resolveHealthRowRecoveryCtaLabel(
    itemId: String,
    input: HealthDiagnosticsInput,
    hasOpenBt: Boolean,
    hasRequestObdPerm: Boolean,
    hasOpenNotif: Boolean,
    hasOpenLocation: Boolean
): String? = when (itemId) {
    "gps" -> if (!input.hasLocationPermission && hasOpenLocation) "Разрешить GPS" else null
    "media" -> if (!input.notifListenerBound && !input.isLowRamDevice && hasOpenNotif) "Уведомления" else null
    "obd" -> when {
        input.obdEnabled && input.obdPermissionDenied && hasRequestObdPerm -> "Разрешить BT"
        input.obdEnabled && !input.obdConnected && input.obdDiagReason.showBluetoothSettings && hasOpenBt -> "Настройки BT"
        else -> null
    }
    else -> null
}

/**
 * 6-subsystem in-car health strip modal (truthful GPS, low_ram-aware NotificationListener,
 * reason-coded MBTiles SD diagnostics, OBD-II, CAN-light/Audio, Backup) + 1-tap PII-redacted
 * support report export.
 */
@Composable
fun HealthDiagnosticsSheet(
    diagnosticsInput: HealthDiagnosticsInput,
    onRescanExternalMaps: () -> Unit,
    onExportSupportReport: suspend () -> String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    driveLockActive: Boolean = false,
    onDriveLockBlocked: () -> Unit = {},
    onOpenBluetoothSettings: (() -> Unit)? = null,
    onRequestObdPermission: (() -> Unit)? = null,
    onOpenNotifAccess: (() -> Unit)? = null,
    onOpenLocationSettings: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val compactFit = shouldUseCompactHealthRowFit(LocalDensity.current.fontScale)
    val scope = rememberCoroutineScope()
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrollState = rememberScrollState()
    val items = remember(diagnosticsInput) { SubsystemHealthDiagnostics.evaluate(diagnosticsInput) }
    val exportCoordinator = remember { SupportExportCoordinator() }
    var exportStatusRu by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.modalScrim)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.modalCardBg, DiagSheetShape)
                .border(1.dp, palette.cardBorder, DiagSheetShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(if (compactFit) 12.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (compactFit) 7.dp else 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    LacettiText("Диагностика 6 подсистем ГУ", color = palette.textHero, fontSize = 15.5.sp, fontWeight = FontWeight.ExtraBold)
                    LacettiText(
                        text = exportStatusRu ?: "Реальный статус GPS, OBD, MBTiles SD, уведомлений, аудио и хранилища",
                        color = if (exportStatusRu != null) palette.accentText else palette.textSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    DiagActionPill("Обновить SD", highlighted = false, enabled = true, visuallyDisabled = driveLockActive) {
                        if (driveLockActive) onDriveLockBlocked() else onRescanExternalMaps()
                    }
                    DiagActionPill(
                        label = if (exporting) "Экспорт…" else "Экспорт отчёта",
                        highlighted = true,
                        enabled = !exporting,
                        visuallyDisabled = exporting || driveLockActive
                    ) {
                        if (driveLockActive) {
                            onDriveLockBlocked()
                        } else {
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                val status = exportCoordinator.executeExportSafely(
                                    exportAction = onExportSupportReport,
                                    onStateChanged = { exporting = it }
                                )
                                if (status != null) exportStatusRu = status
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(rememberAccentSheenBrush(palette), DiagPillShape)
                            .border(1.dp, palette.accent, DiagPillShape)
                            .shapeClickable(DiagPillShape, role = Role.Button, contentDescription = "Закрыть диагностику") { onClose() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                        LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                        .then(if (isValidScrollMaxValue(scrollState.maxValue)) Modifier.padding(end = 6.dp) else Modifier),
                    verticalArrangement = Arrangement.spacedBy(if (compactFit) 5.dp else 8.dp)
                ) {
                    for (item in items) {
                        val ctaLabel = resolveHealthRowRecoveryCtaLabel(
                            itemId = item.id,
                            input = diagnosticsInput,
                            hasOpenBt = onOpenBluetoothSettings != null,
                            hasRequestObdPerm = onRequestObdPermission != null,
                            hasOpenNotif = onOpenNotifAccess != null,
                            hasOpenLocation = onOpenLocationSettings != null
                        )
                        val ctaHandler: (() -> Unit)? = when (ctaLabel) {
                            "Разрешить GPS" -> onOpenLocationSettings
                            "Уведомления" -> onOpenNotifAccess
                            "Разрешить BT" -> onRequestObdPermission
                            "Настройки BT" -> onOpenBluetoothSettings
                            else -> null
                        }
                        SubsystemHealthRow(
                            item = item,
                            compactFit = compactFit,
                            actionLabel = ctaLabel,
                            visuallyDisabled = driveLockActive,
                            onAction = ctaHandler?.let { handler ->
                                { if (driveLockActive) onDriveLockBlocked() else handler() }
                            }
                        )
                    }
                }
                ScrollEdgeOverlay(scrollState, palette.modalCardBg, palette.accentText, Modifier.matchParentSize())
            }
        }
    }
}

@Immutable
internal data class HealthBadgeColors(
    val foreground: Color,
    val background: Color,
    val border: Color
)

/**
 * Resolves WCAG 2.1 AA (>= 4.50:1) foreground/background/border colors for [HealthDiagnosticsSheet]
 * status badges across all day/night/OLED/CUSTOM_HUE palettes. OFFLINE uses [LacettiPalette.textPrimary]
 * over a neutral card surface so dimmed blue/violet custom text hues never drop below 4.50:1.
 */
internal fun resolveHealthBadgeColors(status: HealthStatus, palette: LacettiPalette): HealthBadgeColors =
    when (status) {
        HealthStatus.OK -> HealthBadgeColors(palette.success, palette.success.copy(alpha = 0.16f), palette.success)
        HealthStatus.WARN -> HealthBadgeColors(palette.warning, palette.warning.copy(alpha = 0.16f), palette.warning)
        HealthStatus.OFFLINE -> HealthBadgeColors(
            foreground = palette.textPrimary,
            background = palette.cardBg,
            border = palette.interactiveControlBorder
        )
        HealthStatus.RESTRICTED -> HealthBadgeColors(palette.cold, palette.cold.copy(alpha = 0.16f), palette.cold)
    }

@Composable
private fun SubsystemHealthRow(
    item: SubsystemHealthItem,
    compactFit: Boolean = false,
    actionLabel: String? = null,
    visuallyDisabled: Boolean = false,
    onAction: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val badgeColors = resolveHealthBadgeColors(item.status, palette)
    val combinedLine = if (compactFit && !item.actionHintRu.isNullOrBlank()) {
        "${item.detailRu} • ${item.actionHintRu}"
    } else item.detailRu
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, DiagCardShape)
            .border(1.dp, palette.cardBorder, DiagCardShape)
            .padding(horizontal = 12.dp, vertical = if (compactFit) 5.dp else 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (compactFit) 1.dp else 2.dp)) {
            LacettiText(item.titleRu, color = palette.textHero, fontSize = if (compactFit) 13.sp else 13.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LacettiText(combinedLine, color = palette.textSecondary, fontSize = if (compactFit) 11.sp else 11.5.sp, maxLines = if (compactFit) 1 else 2, overflow = TextOverflow.Ellipsis)
            if (!compactFit && !item.actionHintRu.isNullOrBlank()) {
                LacettiText(item.actionHintRu, color = badgeColors.foreground, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(8.dp))
            DiagActionPill(label = actionLabel, highlighted = false, enabled = true, visuallyDisabled = visuallyDisabled, onClick = onAction)
        }
        Spacer(Modifier.width(10.dp))
        Box(
            modifier = Modifier
                .background(badgeColors.background, DiagBadgeShape)
                .border(1.dp, badgeColors.border, DiagBadgeShape)
                .padding(horizontal = 9.dp, vertical = if (compactFit) 4.dp else 5.dp),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(item.status.labelRu, color = badgeColors.foreground, fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
        }
    }
}

@Composable
private fun DiagActionPill(
    label: String,
    highlighted: Boolean,
    enabled: Boolean = true,
    visuallyDisabled: Boolean = !enabled,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val muted = !enabled || visuallyDisabled
    Box(
        modifier = Modifier
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (highlighted && !muted) palette.accentSoft else palette.cardElevated, DiagPillShape)
            .border(
                1.dp,
                when {
                    muted -> palette.cardBorder
                    highlighted -> palette.accent
                    else -> palette.interactiveControlBorder
                },
                DiagPillShape
            )
            .shapeClickable(DiagPillShape, enabled = enabled, role = Role.Button, contentDescription = label) { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (muted) palette.textMuted else if (highlighted) palette.accentText else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}
