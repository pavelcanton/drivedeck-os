package tools.hulauncher.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.LazyListScrollEdgeOverlay
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val PinModalShape = RoundedCornerShape(22.dp)
private val PinItemShape = RoundedCornerShape(12.dp)
private val PinDoneBtnShape = RoundedCornerShape(12.dp)
private val PinLimitBadgeShape = RoundedCornerShape(8.dp)
internal val DAY_ORPHAN_REMOVE_INK = Color(0xFFB91C1C)

@Immutable
internal data class PinPickerListState(
    val isLoading: Boolean,
    val maxPinned: Int,
    val uniquePinnedPackages: List<String>,
    val missingPinned: List<String>,
    val uniqueApps: List<InstalledApp>,
    val isCapFull: Boolean
)

internal fun resolvePinPickerListState(
    apps: List<InstalledApp>,
    pinnedPackages: List<String>,
    loadedOnce: Boolean
): PinPickerListState {
    val maxPinned = SettingsBackupCodec.MAX_PINNED
    val uniqueApps = apps.distinctBy { it.packageName }
    val uniquePinned = pinnedPackages.distinct()
    val isLoading = !loadedOnce && uniqueApps.isEmpty()
    val installedPkgSet = uniqueApps.mapTo(HashSet(uniqueApps.size)) { it.packageName }
    val missingPinned = if (isLoading) emptyList() else uniquePinned.filter { it !in installedPkgSet }
    return PinPickerListState(
        isLoading = isLoading,
        maxPinned = maxPinned,
        uniquePinnedPackages = uniquePinned,
        missingPinned = missingPinned,
        uniqueApps = uniqueApps,
        isCapFull = uniquePinned.size >= maxPinned
    )
}

/**
 * Inline picker modal triggered by '+' on the Pinned Apps widget.
 * Extracted from CustomizerSheet to preserve Deslop LOC headroom.
 * Respects EasyRemind bottom bar safe zone, uses tokenized modal colors, WCAG AA+ Day orphaned
 * danger ink (`#B91C1C`, >= 5.3:1), and zero-FBO scroll edge cues.
 */
@Composable
fun PinAppPickerOverlay(
    apps: List<InstalledApp>,
    pinnedPackages: List<String>,
    onTogglePin: (String) -> Unit,
    onClose: () -> Unit,
    loadedOnce: Boolean = true
) {
    val palette = LocalLacettiPalette.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val pickerState = remember(apps, pinnedPackages, loadedOnce) {
        resolvePinPickerListState(apps, pinnedPackages, loadedOnce)
    }
    val pinnedSet = remember(pickerState.uniquePinnedPackages) { pickerState.uniquePinnedPackages.toHashSet() }
    val isCapFull = pickerState.isCapFull
    val maxPinned = pickerState.maxPinned
    val listState = rememberLazyListState()
    val orphanRemoveColor = if (palette.isNight) palette.danger else DAY_ORPHAN_REMOVE_INK

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.modalScrim)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 100.dp, end = 100.dp, top = 14.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.modalCardBg, PinModalShape)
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
                    text = "Закрепить приложения (${pickerState.uniquePinnedPackages.size}/$maxPinned)",
                    color = palette.textHero,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    tabularNums = true
                )
                Row(
                    modifier = Modifier
                        .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                        .background(rememberAccentSheenBrush(palette), PinDoneBtnShape)
                        .border(1.dp, palette.accent, PinDoneBtnShape)
                        .shapeClickable(PinDoneBtnShape, role = Role.Button, contentDescription = "Готово") { onClose() }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                    LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                }
            }
            if (pickerState.uniquePinnedPackages.isNotEmpty()) {
                val appLabelByPkg = remember(pickerState.uniqueApps) {
                    pickerState.uniqueApps.associate { it.packageName to it.label }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LacettiText("Закреплённые:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    for (pkg in pickerState.uniquePinnedPackages) {
                        val chipLabel = appLabelByPkg[pkg] ?: QuickApp.friendlyFallbackLabel(pkg)
                        Row(
                            modifier = Modifier
                                .heightIn(min = CockpitMetrics.COMPACT_TOUCH_MIN_DP)
                                .background(palette.accentSoft, PinItemShape)
                                .border(1.dp, palette.accent.copy(alpha = 0.65f), PinItemShape)
                                .shapeClickable(
                                    shape = PinItemShape,
                                    role = Role.Button,
                                    contentDescription = "Открепить $chipLabel"
                                ) { onTogglePin(pkg) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            LacettiText(chipLabel, color = palette.accentText, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = palette.accentText, size = 11.dp, strokeWidth = 2.dp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (pickerState.isLoading) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        LacettiText(
                            text = "Загрузка приложений...",
                            color = palette.textSecondary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(end = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(pickerState.missingPinned, key = { "missing:$it" }) { pkg ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CockpitMetrics.MODAL_ROW_MIN_DP)
                                .background(palette.danger.copy(alpha = 0.14f), PinItemShape)
                                .border(1.dp, orphanRemoveColor.copy(alpha = 0.55f), PinItemShape)
                                .shapeClickable(PinItemShape, role = Role.Button) { onTogglePin(pkg) }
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
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CockpitVectorIcon(
                                    icon = CockpitIcon.CLOSE,
                                    tint = orphanRemoveColor,
                                    size = 13.dp,
                                    strokeWidth = 2.dp
                                )
                                LacettiText(
                                    text = "Удалить",
                                    color = orphanRemoveColor,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                        }
                    }
                    items(pickerState.uniqueApps, key = { it.packageName }) { app ->
                        val pinned = app.packageName in pinnedSet
                        val blockedByCap = !pinned && isCapFull
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CockpitMetrics.MODAL_ROW_MIN_DP)
                                .background(if (pinned) palette.accentSoft else palette.cardElevated, PinItemShape)
                                .border(1.dp, if (pinned) palette.accent else if (blockedByCap) palette.cardBorder else palette.interactiveControlBorder, PinItemShape)
                                .shapeClickable(
                                    shape = PinItemShape,
                                    enabled = !blockedByCap,
                                    role = Role.Button,
                                    selected = pinned
                                ) { onTogglePin(app.packageName) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            LacettiText(
                                text = app.label,
                                color = if (blockedByCap) palette.textMuted else palette.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            if (blockedByCap) {
                                Box(
                                    modifier = Modifier
                                        .background(palette.cardBg, PinLimitBadgeShape)
                                        .border(1.dp, palette.cardBorder, PinLimitBadgeShape)
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    LacettiText(
                                        text = "Лимит $maxPinned/$maxPinned",
                                        color = palette.textMuted,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        tabularNums = true
                                    )
                                }
                            } else {
                                val badgeTint = if (pinned) palette.accentText else palette.textSecondary
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    CockpitVectorIcon(
                                        icon = if (pinned) CockpitIcon.STAR_FILLED else CockpitIcon.PLUS,
                                        tint = badgeTint,
                                        size = 13.dp,
                                        strokeWidth = 1.9.dp
                                    )
                                    LacettiText(
                                        text = if (pinned) "Закреплено" else "Добавить",
                                        color = badgeTint,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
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
    }
}
