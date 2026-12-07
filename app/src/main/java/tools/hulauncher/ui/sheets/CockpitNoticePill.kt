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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import tools.hulauncher.persistence.CockpitNotice
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val NoticePillShape = RoundedCornerShape(14.dp)
private val HintsCardShape = RoundedCornerShape(14.dp)

/**
 * Zero-FBO transient recovery & feedback notice pill anchored safely above EasyRemind navbar.
 */
@Composable
fun CockpitNoticePillLeaf(
    noticeFlow: StateFlow<CockpitNotice?>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val notice by noticeFlow.collectAsStateWithLifecycle()
    val active = notice ?: return
    val palette = LocalLacettiPalette.current
    val borderColor = if (active.isError) palette.danger else palette.accent
    val icon = if (active.isError) CockpitIcon.WARNING_TRIANGLE else CockpitIcon.CHECK
    val iconTint = if (active.isError) palette.danger else palette.accentText

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = NAVBAR_SAFE_BOTTOM_DP + 14.dp, start = 16.dp, end = 16.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        contentAlignment = Alignment.BottomCenter
    ) {
        Row(
            modifier = Modifier
                .widthIn(min = 240.dp, max = 560.dp)
                .heightIn(min = CockpitMetrics.COMPACT_TOUCH_MIN_DP)
                .background(palette.cardElevated, NoticePillShape)
                .border(1.5.dp, borderColor, NoticePillShape)
                .shapeClickable(
                    shape = NoticePillShape,
                    role = Role.Button,
                    contentDescription = "${active.messageRu}. Нажмите чтобы скрыть"
                ) { onDismiss() }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CockpitVectorIcon(icon = icon, tint = iconTint, size = 15.dp, strokeWidth = 2.dp)
            LacettiText(
                text = active.messageRu,
                color = palette.textHero,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(Modifier.width(2.dp))
            CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = palette.textSecondary, size = 13.dp, strokeWidth = 2.dp)
        }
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
            .border(1.dp, palette.cardBorder, HintsCardShape)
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
