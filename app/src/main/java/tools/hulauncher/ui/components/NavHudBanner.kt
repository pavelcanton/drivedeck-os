package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.ui.theme.LocalLacettiPalette

private val NAV_BANNER_SHAPE = RoundedCornerShape(18.dp)
private val NAV_ICON_SHAPE = RoundedCornerShape(12.dp)
private val DIM_NAV_BG = Color(0xFF0B1018)
private val DIM_NAV_BORDER = Color(0xFF1B2534)
private val DIM_NAV_ICON_BG = Color(0xFF131D2B)
private val DIM_NAV_FG = Color(0xFFB6C6DC)

/**
 * Turn-by-Turn navigation HUD banner driven by Yandex Maps / Navigator notifications.
 * Set [dimmedNight] = true inside Night Highway blackout mode so maneuver prompts stay legible
 * without blinding the driver on dark Siberian highways.
 */
@Composable
fun NavHudBanner(
    instruction: NavInstruction,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dimmedNight: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    val bgColor = if (dimmedNight) DIM_NAV_BG else palette.accent
    val fgColor = if (dimmedNight) DIM_NAV_FG else palette.onAccent
    val iconBg = if (dimmedNight) DIM_NAV_ICON_BG else palette.onAccent.copy(alpha = 0.16f)

    Row(
        modifier = modifier
            .background(bgColor, NAV_BANNER_SHAPE)
            .let { m -> if (dimmedNight) m.border(1.dp, DIM_NAV_BORDER, NAV_BANNER_SHAPE) else m }
            .shapeClickable(NAV_BANNER_SHAPE) { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .background(iconBg, NAV_ICON_SHAPE),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(
                text = instruction.icon,
                color = fgColor,
                fontSize = 24.sp,
                fontWeight = FontWeight.Black,
                maxLines = 1
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Bottom) {
                LacettiText(
                    text = instruction.distance,
                    color = fgColor,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (instruction.eta.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    LacettiText(
                        text = "• ${instruction.eta}",
                        color = fgColor.copy(alpha = 0.85f),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 2.dp)
                    )
                }
            }
            LacettiText(
                text = instruction.streetOrAction,
                color = fgColor.copy(alpha = 0.92f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
