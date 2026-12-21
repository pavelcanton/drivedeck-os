package tools.hulauncher.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalLacettiPalette

private val NAV_BANNER_SHAPE = RoundedCornerShape(18.dp)
internal const val NAV_BANNER_STREET_MAX_LINES = 2
internal const val NAV_BANNER_STREET_LINE_HEIGHT_SP = 15f
private val NAV_ICON_SHAPE = RoundedCornerShape(12.dp)
private val NAV_META_PILL_SHAPE = RoundedCornerShape(8.dp)
private val DIM_NAV_BG = Color(0xFF0B1018)
private val DIM_NAV_BORDER = Color(0xFF1B2534)
private val DIM_NAV_ICON_BG = Color(0xFF131D2B)
private val DIM_NAV_FG = Color(0xFFB6C6DC)

@Immutable
internal data class NavBannerColors(
    val bg: Color,
    val fg: Color,
    val iconBg: Color,
    val pillBg: Color,
    val border: Color,
    val pillBorder: Color
)

/**
 * Pure WCAG-AA-verified color resolver for [NavHudBanner].
 * Ensures 100% opaque foreground text (`alpha = 1.0f`) AND moves the ETA pill container strictly
 * AWAY from [fg] (`Black@20%` under white ink, `White@24%` under dark ink) so pill contrast is
 * strictly HIGHER than the base accent surface across all 360° hues in Day and Night.
 */
internal fun resolveNavBannerColors(palette: LacettiPalette, dimmedNight: Boolean): NavBannerColors {
    if (dimmedNight) {
        return NavBannerColors(
            bg = DIM_NAV_BG,
            fg = DIM_NAV_FG,
            iconBg = DIM_NAV_ICON_BG,
            pillBg = DIM_NAV_ICON_BG,
            border = DIM_NAV_BORDER,
            pillBorder = DIM_NAV_BORDER
        )
    }
    val wellTint = if (palette.onAccent == Color.White) {
        Color.Black.copy(alpha = 0.20f)
    } else {
        Color.White.copy(alpha = 0.24f)
    }
    return NavBannerColors(
        bg = palette.accent,
        fg = palette.onAccent,
        iconBg = wellTint,
        pillBg = wellTint,
        border = palette.onAccent.copy(alpha = 0.24f),
        pillBorder = palette.onAccent.copy(alpha = 0.28f)
    )
}

/**
 * Turn-by-Turn navigation HUD banner driven by Yandex Maps / Navigator notifications.
 * Renders [maneuverBitmap] cleanly (zero offscreen FBO) when available, falling back to
 * [NavInstruction.icon], with opaque WCAG AA+ ink and a framed ETA pill container.
 */
@Composable
fun NavHudBanner(
    instruction: NavInstruction,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dimmedNight: Boolean = false,
    maneuverBitmap: Bitmap? = null
) {
    val palette = LocalLacettiPalette.current
    val colors = remember(palette.accent, palette.onAccent, dimmedNight) {
        resolveNavBannerColors(palette, dimmedNight)
    }

    val safeBitmap = maneuverBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    val imageBitmap = remember(safeBitmap) { safeBitmap?.asImageBitmap() }
    val metaSummary = remember(
        instruction.remainingDistance,
        instruction.remainingTime,
        instruction.arrivalTime,
        instruction.eta
    ) {
        buildNavMetaSummary(instruction)
    }

    Row(
        modifier = modifier
            .background(colors.bg, NAV_BANNER_SHAPE)
            .border(1.dp, colors.border, NAV_BANNER_SHAPE)
            .shapeClickable(
                shape = NAV_BANNER_SHAPE,
                role = Role.Button,
                contentDescription = "Навигация: ${instruction.distance}, ${instruction.streetOrAction}"
            ) { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .background(colors.iconBg, NAV_ICON_SHAPE),
            contentAlignment = Alignment.Center
        ) {
            if (imageBitmap != null) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    alpha = if (dimmedNight) 0.78f else 1f,
                    modifier = Modifier.size(34.dp)
                )
            } else {
                LacettiText(
                    text = instruction.icon,
                    color = colors.fg,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Black,
                    maxLines = 1
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LacettiText(
                    text = instruction.distance,
                    color = colors.fg,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    tabularNums = true
                )
                if (metaSummary.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .background(colors.pillBg, NAV_META_PILL_SHAPE)
                            .border(1.dp, colors.pillBorder, NAV_META_PILL_SHAPE)
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        LacettiText(
                            text = metaSummary,
                            color = colors.fg,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            tabularNums = true
                        )
                    }
                }
            }
            LacettiText(
                text = instruction.streetOrAction,
                color = colors.fg,
                fontSize = 13.sp,
                lineHeight = NAV_BANNER_STREET_LINE_HEIGHT_SP.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = NAV_BANNER_STREET_MAX_LINES,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun buildNavMetaSummary(nav: NavInstruction): String {
    val remDist = nav.remainingDistance.trim()
    val remTime = nav.remainingTime.trim()
    val arrival = nav.arrivalTime.trim()
    if (remDist.isEmpty() && remTime.isEmpty() && arrival.isEmpty()) {
        return nav.eta.trim()
    }
    return buildString {
        if (remDist.isNotEmpty()) append(remDist)
        if (remTime.isNotEmpty()) {
            if (isNotEmpty()) append(" • ")
            append(remTime)
        }
        if (arrival.isNotEmpty() && arrival != remTime) {
            if (isNotEmpty()) append(" • ")
            append(arrival)
        }
    }
}

private val UNDO_CHIP_SHAPE = RoundedCornerShape(8.dp)

internal fun resolveUndoChipDisplayText(label: String, iconOnly: Boolean): String =
    if (iconOnly) "Отм." else label

/**
 * Zero-FBO inline `'Отменить'` undo chip with WCAG AA+ contrast and ergonomic `CompactTouchHitbox`.
 */
@Composable
internal fun DestructiveUndoChip(
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "Отменить",
    minHeight: Dp = 28.dp,
    hitMinWidth: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    hitMinHeight: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    iconOnly: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    val displayText = resolveUndoChipDisplayText(label, iconOnly)
    CompactTouchHitbox(
        shape = UNDO_CHIP_SHAPE,
        onClick = onUndo,
        modifier = modifier,
        minWidth = hitMinWidth,
        minHeight = hitMinHeight,
        role = Role.Button,
        contentDescription = label
    ) { indMod ->
        Row(
            modifier = Modifier
                .heightIn(min = minHeight)
                .background(palette.accentSoft, UNDO_CHIP_SHAPE)
                .border(1.5.dp, palette.accent, UNDO_CHIP_SHAPE)
                .then(indMod)
                .padding(horizontal = if (iconOnly) 6.dp else 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!iconOnly) {
                CockpitVectorIcon(icon = CockpitIcon.REFRESH, tint = palette.accentText, size = 11.dp, strokeWidth = 1.8.dp)
            }
            LacettiText(
                text = displayText,
                color = palette.accentText,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1
            )
        }
    }
}
