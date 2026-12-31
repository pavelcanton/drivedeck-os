package tools.hulauncher.ui.sheets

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.persistence.CockpitNotice
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.rememberGatedStateSlice
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val NoticePillShape = RoundedCornerShape(14.dp)
private val HintsCardShape = RoundedCornerShape(14.dp)
private val OLED_DARK_NOTICE_BG = Color(0xFF0A1018)
private val OLED_DARK_NOTICE_TEXT = Color(0xFFDCE8F8)
private val OLED_DARK_NOTICE_ACCENT = Color(0xFF66C7FF)
private val OLED_DARK_NOTICE_DANGER = Color(0xFFFF6B78)
private val OLED_DARK_NOTICE_WARN = Color(0xFFFFB74D)

/**
 * Computes bottom notice padding so `CockpitNoticePillLeaf` & `DriveLockNoticePill` sit cleanly
 * above the `54dp` bottom dock on Ambient Horizon & Night Drive dashboards, while keeping
 * `NAVBAR_SAFE_BOTTOM_DP + 14.dp` on Teyes Cockpit, NightHighwayOverlay, and full-screen modals (UX-QW-03).
 */
internal fun resolveBottomNoticePaddingDp(
    skin: LauncherSkin,
    dashboardActive: Boolean
): Dp {
    val dockVisible = dashboardActive &&
        (skin == LauncherSkin.AMBIENT_HORIZON || skin == LauncherSkin.NIGHT_DRIVE)
    return if (dockVisible) {
        NAVBAR_SAFE_BOTTOM_DP + CockpitMetrics.DOCK_HEIGHT_DP + 14.dp
    } else {
        NAVBAR_SAFE_BOTTOM_DP + 14.dp
    }
}

@Immutable
internal data class CockpitNoticeColors(
    val bg: Color,
    val border: Color,
    val text: Color,
    val iconTint: Color,
    val closeTint: Color
)

internal fun resolveCockpitNoticeColors(
    palette: LacettiPalette,
    isError: Boolean,
    forceDarkSurface: Boolean
): CockpitNoticeColors = if (forceDarkSurface) {
    CockpitNoticeColors(
        bg = OLED_DARK_NOTICE_BG,
        border = if (isError) OLED_DARK_NOTICE_DANGER else OLED_DARK_NOTICE_ACCENT,
        text = OLED_DARK_NOTICE_TEXT,
        iconTint = if (isError) OLED_DARK_NOTICE_DANGER else OLED_DARK_NOTICE_ACCENT,
        closeTint = OLED_DARK_NOTICE_TEXT
    )
} else {
    CockpitNoticeColors(
        bg = palette.cardElevated,
        border = if (isError) palette.danger else palette.accent,
        text = palette.textHero,
        iconTint = if (isError) palette.danger else palette.accentText,
        closeTint = palette.textSecondary
    )
}

/**
 * Zero-FBO transient recovery & feedback notice pill anchored safely above EasyRemind navbar
 * and OLED-glare-safe over `NightHighwayOverlay` (`forceDarkSurface = true`).
 */
@Composable
fun CockpitNoticePillLeaf(
    noticeFlow: StateFlow<CockpitNotice?>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    forceDarkSurface: Boolean = false,
    useOuterBottomPadding: Boolean = true
) {
    val notice by noticeFlow.collectAsStateWithLifecycle()
    val active = notice ?: return
    val palette = LocalLacettiPalette.current
    val colors = resolveCockpitNoticeColors(palette, active.isError, forceDarkSurface)
    val icon = if (active.isError) CockpitIcon.WARNING_TRIANGLE else CockpitIcon.CHECK
    val padMod = if (useOuterBottomPadding) {
        modifier.fillMaxWidth().padding(bottom = NAVBAR_SAFE_BOTTOM_DP + 14.dp, start = 16.dp, end = 16.dp)
    } else {
        modifier.fillMaxWidth()
    }

    Box(
        modifier = padMod.semantics { liveRegion = LiveRegionMode.Polite },
        contentAlignment = Alignment.BottomCenter
    ) {
        Row(
            modifier = Modifier
                .widthIn(min = 240.dp, max = 560.dp)
                .heightIn(min = CockpitMetrics.COMPACT_TOUCH_MIN_DP)
                .background(colors.bg, NoticePillShape)
                .border(1.5.dp, colors.border, NoticePillShape)
                .shapeClickable(
                    shape = NoticePillShape,
                    role = Role.Button,
                    contentDescription = "${active.messageRu}. Нажмите чтобы скрыть"
                ) { onDismiss() }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CockpitVectorIcon(icon = icon, tint = colors.iconTint, size = 15.dp, strokeWidth = 2.dp)
            LacettiText(
                text = active.messageRu,
                color = colors.text,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(Modifier.width(2.dp))
            CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = colors.closeTint, size = 13.dp, strokeWidth = 2.dp)
        }
    }
}

@Composable
internal fun DriveLockNoticePill(
    text: String,
    modifier: Modifier = Modifier,
    forceDarkSurface: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    val darkOled = forceDarkSurface
    val bg = if (darkOled) OLED_DARK_NOTICE_BG else palette.cardElevated
    val border = if (darkOled) OLED_DARK_NOTICE_WARN else palette.warning
    val fg = if (darkOled) OLED_DARK_NOTICE_TEXT else palette.textHero
    Box(
        modifier = modifier
            .background(bg, NoticePillShape)
            .border(1.5.dp, border, NoticePillShape)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = text,
            color = fg,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Collapsible contextual gesture-tips card inside Customizer -> System tab so drivers can discover
 * long-press & edge-swipe shortcuts without cluttering the driving dashboard.
 */
@Composable
fun ContextualGestureHintsCard(modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.cardElevated, HintsCardShape)
            .border(1.dp, palette.interactiveControlBorder, HintsCardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                .shapeClickable(
                    shape = NoticePillShape,
                    role = Role.Button,
                    contentDescription = if (expanded) "Скрыть подсказки жестов" else "Показать подсказки жестов"
                ) { expanded = !expanded },
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                LacettiText("Подсказки жестов и быстрых действий", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                LacettiText("Удержания, свайпы и передача маршрутов из 2ГИС / Яндекс", color = palette.textSecondary, fontSize = 11.sp)
            }
            Spacer(Modifier.width(8.dp))
            CockpitVectorIcon(
                icon = if (expanded) CockpitIcon.CARET_DOWN else CockpitIcon.CHEVRON_RIGHT,
                tint = palette.accentText,
                size = 16.dp,
                strokeWidth = 2.dp
            )
        }
        if (expanded) {
            val hints = listOf(
                "Удержание ★ на карте — мгновенный маршрут «Домой»",
                "Удержание FM-пресета — сохранить текущую частоту",
                "Удержание виджета — настройка слотов и метрик",
                "Свайп с правого края влево — открыть меню приложений",
                "«Поделиться» в 2ГИС или Яндекс Картах — маршрут на мини-карту"
            )
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                for (hint in hints) {
                    LacettiText("• $hint", color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

/**
 * Zero-FBO >=48dp 1-tap header Audio Mute chip (UX-105): short tap toggles universal mute
 * (Media + FM mute when playing), long press opens the AUDIO_AND_APPS Tier-2 sheet.
 */
@Composable
fun AudioMuteHeaderChipLeaf(
    audioVolumeFlow: StateFlow<AudioVolumeState>,
    shape: Shape,
    onToggleMute: () -> Unit,
    onLongPressAudioSheet: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val muted = rememberGatedStateSlice(audioVolumeFlow, LocalDashboardActive.current) { it.isMuted }
    val bg = if (muted) palette.danger else palette.cardBg
    val borderColor = if (muted) palette.danger else palette.interactiveControlBorder
    val fg = if (muted) palette.onDanger else palette.textPrimary
    Row(
        modifier = modifier
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .widthIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(bg, shape)
            .border(if (muted) 1.5.dp else 1.dp, borderColor, shape)
            .shapeClickable(
                shape = shape,
                role = Role.Button,
                contentDescription = if (muted) "Включить звук (удержание — настройки звука)" else "Выключить звук (удержание — настройки звука)",
                selected = muted,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPressAudioSheet()
                }
            ) { onToggleMute() }
            .padding(horizontal = if (muted) 10.dp else 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CockpitVectorIcon(
            icon = if (muted) CockpitIcon.VOLUME_MUTE else CockpitIcon.VOLUME_ON,
            tint = fg,
            size = 16.dp,
            strokeWidth = 1.9.dp
        )
        if (muted) {
            LacettiText("Без зв.", color = fg, fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
        }
    }
}
