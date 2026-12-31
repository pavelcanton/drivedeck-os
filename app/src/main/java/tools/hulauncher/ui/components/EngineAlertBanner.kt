package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.service.SafetyUiState
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val BANNER_CARD_SHAPE = RoundedCornerShape(16.dp)
private val BANNER_DISMISS_SHAPE = RoundedCornerShape(12.dp)
private val DARK_WARMUP_BG = Color(0xFF0E231B)
private val DAY_WARMUP_BG = Color(0xFFECFDF5)
private val DARK_WARMUP_ACCENT = Color(0xFF39D98A)
private val DARK_FATIGUE_BG = Color(0xFF231B0E)
private val DAY_FATIGUE_BG = Color(0xFFFFFBEB)
private val DARK_FATIGUE_ACCENT = Color(0xFFFFB547)
private val DARK_TOAST_SUBTITLE = Color(0xFFA8B9D0)

@Immutable
internal data class SafetyToastColors(
    val bg: Color,
    val accent: Color,
    val subtitle: Color
)

@Immutable
private data class SafetyBannerSlice(
    val criticalAlert: EngineEmergencyAlert?,
    val criticalAlertMessage: String?,
    val warmupToastVisible: Boolean,
    val warmupTempC: Int?,
    val fatigueReminderActive: Boolean,
    val fatigueDrivingMinutes: Int
)

private fun SafetyUiState.toBannerSlice(): SafetyBannerSlice = SafetyBannerSlice(
    criticalAlert = criticalAlert,
    criticalAlertMessage = criticalAlertMessage,
    warmupToastVisible = warmupToastVisible,
    warmupTempC = warmupTempC,
    fatigueReminderActive = fatigueReminderActive,
    fatigueDrivingMinutes = fatigueDrivingMinutes
)

internal fun resolveWarmupToastColors(
    palette: LacettiPalette,
    forceDarkSurface: Boolean
): SafetyToastColors = when {
    forceDarkSurface -> SafetyToastColors(
        bg = DARK_WARMUP_BG,
        accent = DARK_WARMUP_ACCENT,
        subtitle = DARK_TOAST_SUBTITLE
    )
    palette.isNight -> SafetyToastColors(
        bg = DARK_WARMUP_BG,
        accent = palette.success,
        subtitle = palette.textSecondary
    )
    else -> SafetyToastColors(
        bg = DAY_WARMUP_BG,
        accent = palette.success,
        subtitle = palette.textSecondary
    )
}

internal fun resolveFatigueToastColors(
    palette: LacettiPalette,
    forceDarkSurface: Boolean
): SafetyToastColors = when {
    forceDarkSurface -> SafetyToastColors(
        bg = DARK_FATIGUE_BG,
        accent = DARK_FATIGUE_ACCENT,
        subtitle = DARK_TOAST_SUBTITLE
    )
    palette.isNight -> SafetyToastColors(
        bg = DARK_FATIGUE_BG,
        accent = palette.warning,
        subtitle = palette.textSecondary
    )
    else -> SafetyToastColors(
        bg = DAY_FATIGUE_BG,
        accent = palette.warning,
        subtitle = palette.textSecondary
    )
}

internal fun formatFatigueDurationRu(minutes: Int): String {
    val safeMin = minutes.coerceAtLeast(60)
    val h = safeMin / 60
    val rem = safeMin % 60
    return if (rem >= 15) "$h ч $rem м" else "$h ч"
}

@Immutable
internal data class GatedSliceEmission<R>(
    val token: Any?,
    val value: R
)

internal fun <R> resolveGatedSliceDisplayValue(
    currentToken: Any?,
    syncSnapshot: R,
    lastEmission: GatedSliceEmission<R>?
): R = if (lastEmission != null && lastEmission.token === currentToken) {
    lastEmission.value
} else {
    syncSnapshot
}

/**
 * Shared Frame-1-fresh gated StateFlow slice collector:
 * - Maintains 0 Hz background collection (`emptyFlow()`) whenever [active] is false.
 * - Immediately exposes the synchronous snapshot via [readInitialSlice] on Frame 1 of EVERY
 *   `active` / flow / config key transition (eliminating `collectAsStateWithLifecycle` stale initialValue flashes).
 */
@Composable
internal fun <T, R> rememberGatedStateSlice(
    flow: StateFlow<T>,
    active: Boolean,
    key1: Any? = Unit,
    key2: Any? = Unit,
    transform: (T) -> R
): R {
    val token = remember(flow, active, key1, key2) { Any() }
    val syncSnapshot = remember(token) { readInitialSlice(flow, transform) }
    val gatedFlow = remember(token) {
        if (active) {
            flow.map { GatedSliceEmission(token, transform(it)) }.distinctUntilChanged()
        } else {
            emptyFlow()
        }
    }
    val collected by gatedFlow.collectAsStateWithLifecycle(initialValue = null)
    return resolveGatedSliceDisplayValue(token, syncSnapshot, collected)
}

/**
 * Narrow leaf collector for non-blocking Drive-Lock (`distinctUntilChanged` boolean slice).
 * Recomputes ONLY on `false <-> true` speed hysteresis flips (`>= 10 km/h` / `< 5 km/h`),
 * causing zero dashboard or widget-body recompositions per km/h.
 */
@Composable
internal fun rememberDriveLockActive(safetyFlow: StateFlow<SafetyUiState>?): Boolean {
    if (safetyFlow == null) return false
    return rememberGatedStateSlice(
        flow = safetyFlow,
        active = LocalDashboardActive.current
    ) { it.driveLockActive }
}

/**
 * Isolated top/bottom banner leaf collecting banner-only fields from process-scoped
 * [tools.hulauncher.service.SafetyCoPilotRuntime.state] above all skins and overlays
 * (zero `.clip()`, zero FBO, zero local state-machine guards).
 */
@Composable
fun EngineAlertBannerLeaf(
    safetyFlow: StateFlow<SafetyUiState>,
    onOpenCarScanner: () -> Unit,
    onDismissCriticalAlert: () -> Unit,
    onDismissWarmupToast: () -> Unit,
    onSnoozeFatigue: () -> Unit,
    onDismissFatigue: () -> Unit,
    modifier: Modifier = Modifier,
    preferBottomWarmupToast: Boolean = false,
    renderBottomToasts: Boolean = true
) {
    val banner = rememberGatedStateSlice(
        flow = safetyFlow,
        active = true,
        transform = SafetyUiState::toBannerSlice
    )

    val activeAlert = banner.criticalAlert
    val warmupTemp = if (banner.warmupToastVisible) banner.warmupTempC else null
    when {
        activeAlert != null -> EmergencyAlertBanner(
            alert = activeAlert,
            message = banner.criticalAlertMessage ?: activeAlert.titleRu,
            onOpenCarScanner = onOpenCarScanner,
            onDismiss = onDismissCriticalAlert,
            modifier = modifier
        )
        preferBottomWarmupToast && !renderBottomToasts -> Unit
        warmupTemp != null -> WarmupToastBanner(
            tempC = warmupTemp,
            preferBottom = preferBottomWarmupToast,
            inlineInColumn = false,
            onDismiss = onDismissWarmupToast,
            modifier = modifier
        )
        banner.fatigueReminderActive -> FatigueRestBanner(
            drivingMinutes = banner.fatigueDrivingMinutes,
            preferBottom = preferBottomWarmupToast,
            inlineInColumn = false,
            onSnooze = onSnoozeFatigue,
            onDismiss = onDismissFatigue,
            modifier = modifier
        )
    }
}

/**
 * Stacked bottom-column leaf for non-critical [SafetyUiState] toasts (warmup / fatigue)
 * over [tools.hulauncher.ui.screens.NightHighwayOverlay], co-located inside the root bottom
 * notice Column so 0dp overlap occurs with CockpitNoticePillLeaf or DriveLockNoticePill.
 */
@Composable
fun EngineBottomAlertToastsLeaf(
    safetyFlow: StateFlow<SafetyUiState>,
    onDismissWarmupToast: () -> Unit,
    onSnoozeFatigue: () -> Unit,
    onDismissFatigue: () -> Unit,
    modifier: Modifier = Modifier,
    forceDarkSurface: Boolean = true
) {
    val banner = rememberGatedStateSlice(
        flow = safetyFlow,
        active = true,
        transform = SafetyUiState::toBannerSlice
    )
    if (banner.criticalAlert != null) return
    val warmupTemp = if (banner.warmupToastVisible) banner.warmupTempC else null
    when {
        warmupTemp != null -> WarmupToastBanner(
            tempC = warmupTemp,
            preferBottom = true,
            inlineInColumn = true,
            onDismiss = onDismissWarmupToast,
            modifier = modifier,
            forceDarkSurface = forceDarkSurface
        )
        banner.fatigueReminderActive -> FatigueRestBanner(
            drivingMinutes = banner.fatigueDrivingMinutes,
            preferBottom = true,
            inlineInColumn = true,
            onSnooze = onSnoozeFatigue,
            onDismiss = onDismissFatigue,
            modifier = modifier,
            forceDarkSurface = forceDarkSurface
        )
    }
}

@Composable
private fun EmergencyAlertBanner(
    alert: EngineEmergencyAlert,
    message: String,
    onOpenCarScanner: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier
) {
    val palette = LocalLacettiPalette.current
    val dismissBg = if (palette.onDanger == Color.White) {
        Color.Black.copy(alpha = 0.22f)
    } else {
        Color.White.copy(alpha = 0.24f)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Assertive },
        contentAlignment = Alignment.TopCenter
    ) {
        Row(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 640.dp)
                .background(palette.danger, BANNER_CARD_SHAPE)
                .border(1.5.dp, palette.onDanger, BANNER_CARD_SHAPE)
                .shapeClickable(
                    shape = BANNER_CARD_SHAPE,
                    role = Role.Button,
                    contentDescription = "Предупреждение двигателя: $message. Открыть Car Scanner"
                ) { onOpenCarScanner() }
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.WARNING_TRIANGLE, tint = palette.onDanger, size = 16.dp, strokeWidth = 2.dp)
                    LacettiText(
                        text = message,
                        color = palette.onDanger,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Black,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        tabularNums = true
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LacettiText(
                        text = "${alert.hintRu} • Car Scanner",
                        color = palette.onDanger,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    CockpitVectorIcon(icon = CockpitIcon.EXTERNAL_ARROW, tint = palette.onDanger, size = 11.dp, strokeWidth = 1.8.dp)
                }
            }
            Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .size(CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .background(dismissBg, BANNER_DISMISS_SHAPE)
                    .shapeClickable(
                        shape = BANNER_DISMISS_SHAPE,
                        role = Role.Button,
                        contentDescription = "Скрыть предупреждение"
                    ) { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = palette.onDanger, size = 16.dp, strokeWidth = 2.2.dp)
            }
        }
    }
}

@Composable
private fun WarmupToastBanner(
    tempC: Int,
    preferBottom: Boolean,
    inlineInColumn: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier,
    forceDarkSurface: Boolean = preferBottom
) {
    val palette = LocalLacettiPalette.current
    val colors = resolveWarmupToastColors(palette, forceDarkSurface = forceDarkSurface)
    val toastMod = when {
        inlineInColumn -> modifier.fillMaxWidth()
        preferBottom -> modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 34.dp)
        else -> modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
    }
    Box(
        modifier = toastMod.semantics { liveRegion = LiveRegionMode.Polite },
        contentAlignment = if (inlineInColumn) Alignment.Center else if (preferBottom) Alignment.BottomCenter else Alignment.TopCenter
    ) {
        Row(
            modifier = Modifier
                .widthIn(min = 280.dp, max = 480.dp)
                .background(colors.bg, BANNER_CARD_SHAPE)
                .border(1.5.dp, colors.accent, BANNER_CARD_SHAPE)
                .shapeClickable(
                    shape = BANNER_CARD_SHAPE,
                    role = Role.Button,
                    contentDescription = "Двигатель прогрет до ${tempC}°C"
                ) { onDismiss() }
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = colors.accent, size = 15.dp, strokeWidth = 2.dp)
                    LacettiText(
                        text = "Двигатель прогрет (${tempC}°C)",
                        color = colors.accent,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        tabularNums = true
                    )
                }
                LacettiText(
                    text = "Рабочая зона охлаждающей жидкости",
                    color = colors.subtitle,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .background(colors.accent.copy(alpha = 0.16f), BANNER_DISMISS_SHAPE)
                    .border(1.dp, colors.accent, BANNER_DISMISS_SHAPE)
                    .shapeClickable(
                        shape = BANNER_DISMISS_SHAPE,
                        role = Role.Button,
                        contentDescription = "Закрыть уведомление о прогреве"
                    ) { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = colors.accent, size = 15.dp, strokeWidth = 2.dp)
            }
        }
    }
}

@Composable
private fun FatigueRestBanner(
    drivingMinutes: Int,
    preferBottom: Boolean,
    inlineInColumn: Boolean,
    onSnooze: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier,
    forceDarkSurface: Boolean = preferBottom
) {
    val palette = LocalLacettiPalette.current
    val colors = resolveFatigueToastColors(palette, forceDarkSurface = forceDarkSurface)
    val restMod = when {
        inlineInColumn -> modifier.fillMaxWidth()
        preferBottom -> modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 34.dp)
        else -> modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
    }
    val durationLabel = formatFatigueDurationRu(drivingMinutes)
    Box(
        modifier = restMod.semantics { liveRegion = LiveRegionMode.Polite },
        contentAlignment = if (inlineInColumn) Alignment.Center else if (preferBottom) Alignment.BottomCenter else Alignment.TopCenter
    ) {
        Row(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 600.dp)
                .background(colors.bg, BANNER_CARD_SHAPE)
                .border(1.5.dp, colors.accent, BANNER_CARD_SHAPE)
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.COFFEE_CUP, tint = colors.accent, size = 16.dp, strokeWidth = 1.9.dp)
                    LacettiText(
                        text = "В пути $durationLabel — сделайте перерыв",
                        color = colors.accent,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        tabularNums = true
                    )
                }
                LacettiText(
                    text = "Сброс автоматически после 15 мин стоянки",
                    color = colors.subtitle,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                modifier = Modifier
                    .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .background(colors.accent.copy(alpha = 0.18f), BANNER_DISMISS_SHAPE)
                    .border(1.dp, colors.accent, BANNER_DISMISS_SHAPE)
                    .shapeClickable(
                        shape = BANNER_DISMISS_SHAPE,
                        role = Role.Button,
                        contentDescription = "Отложить напоминание об отдыхе на 30 минут"
                    ) { onSnooze() }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(
                    text = "+30 мин",
                    color = colors.accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1
                )
            }
            Box(
                modifier = Modifier
                    .size(CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .background(colors.accent.copy(alpha = 0.16f), BANNER_DISMISS_SHAPE)
                    .border(1.dp, colors.accent, BANNER_DISMISS_SHAPE)
                    .shapeClickable(
                        shape = BANNER_DISMISS_SHAPE,
                        role = Role.Button,
                        contentDescription = "Закрыть напоминание об отдыхе"
                    ) { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = colors.accent, size = 15.dp, strokeWidth = 2.dp)
            }
        }
    }
}
