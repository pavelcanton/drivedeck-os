package tools.hulauncher.ui.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Uniform zero-FBO geometric cockpit vector icons rendered purely via cached [Path] / line strokes
 * inside `drawWithCache` (zero Android 8.1 raster emojis, zero offscreen FBO masks, zero per-frame allocs).
 */
enum class CockpitIcon {
    MENU_GRID,
    MAP_PIN,
    MUSIC_NOTE,
    BLUETOOTH,
    CAR_LINK,
    RADIO_WAVES,
    EDIT_PENCIL,
    CHECK,
    GEAR,
    PALETTE,
    SUN,
    MOON,
    SNOWFLAKE,
    CAR_OBD,
    PREV_TRACK,
    PLAY,
    PAUSE,
    NEXT_TRACK,
    CHEVRON_LEFT,
    CHEVRON_RIGHT
}

@Composable
fun CockpitVectorIcon(
    icon: CockpitIcon,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    strokeWidth: Dp = 1.8.dp
) {
    Spacer(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val sw = strokeWidth.toPx().coerceAtLeast(1.2f)
                val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val thinStroke = Stroke(width = (sw * 0.85f).coerceAtLeast(1.1f), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val cachedPath = buildIconPath(icon, w, h)
                val cachedExtraPath = buildIconSecondaryPath(icon, w, h)
                onDrawBehind {
                    drawCockpitIcon(
                        icon = icon,
                        tint = tint,
                        w = w,
                        h = h,
                        sw = sw,
                        stroke = stroke,
                        thinStroke = thinStroke,
                        primaryPath = cachedPath,
                        secondaryPath = cachedExtraPath
                    )
                }
            }
    )
}

private fun buildIconPath(icon: CockpitIcon, w: Float, h: Float): Path? = when (icon) {
    CockpitIcon.MAP_PIN -> Path().apply {
        val cx = w * 0.50f
        moveTo(cx, h * 0.88f)
        cubicTo(w * 0.22f, h * 0.62f, w * 0.20f, h * 0.44f, w * 0.20f, h * 0.36f)
        arcTo(Rect(w * 0.20f, h * 0.12f, w * 0.80f, h * 0.62f), 180f, 180f, false)
        cubicTo(w * 0.80f, h * 0.44f, w * 0.78f, h * 0.62f, cx, h * 0.88f)
        close()
    }
    CockpitIcon.MUSIC_NOTE -> Path().apply {
        moveTo(w * 0.38f, h * 0.74f)
        lineTo(w * 0.38f, h * 0.22f)
        lineTo(w * 0.80f, h * 0.14f)
        lineTo(w * 0.80f, h * 0.66f)
    }
    CockpitIcon.BLUETOOTH -> Path().apply {
        moveTo(w * 0.30f, h * 0.32f)
        lineTo(w * 0.72f, h * 0.68f)
        lineTo(w * 0.48f, h * 0.88f)
        lineTo(w * 0.48f, h * 0.12f)
        lineTo(w * 0.72f, h * 0.32f)
        lineTo(w * 0.30f, h * 0.68f)
    }
    CockpitIcon.CAR_LINK -> Path().apply {
        // Steering/CarLink twin linked arcs / road chevron
        moveTo(w * 0.16f, h * 0.66f)
        lineTo(w * 0.24f, h * 0.38f)
        cubicTo(w * 0.27f, h * 0.28f, w * 0.34f, h * 0.24f, w * 0.44f, h * 0.24f)
        lineTo(w * 0.56f, h * 0.24f)
        cubicTo(w * 0.66f, h * 0.24f, w * 0.73f, h * 0.28f, w * 0.76f, h * 0.38f)
        lineTo(w * 0.84f, h * 0.66f)
        lineTo(w * 0.84f, h * 0.78f)
        lineTo(w * 0.16f, h * 0.78f)
        close()
    }
    CockpitIcon.RADIO_WAVES -> Path().apply {
        // Tuner body + diagonal antenna
        moveTo(w * 0.26f, h * 0.36f)
        lineTo(w * 0.68f, h * 0.14f)
    }
    CockpitIcon.EDIT_PENCIL -> Path().apply {
        moveTo(w * 0.20f, h * 0.80f)
        lineTo(w * 0.26f, h * 0.58f)
        lineTo(w * 0.68f, h * 0.16f)
        lineTo(w * 0.84f, h * 0.32f)
        lineTo(w * 0.42f, h * 0.74f)
        close()
    }
    CockpitIcon.CHECK -> Path().apply {
        moveTo(w * 0.18f, h * 0.52f)
        lineTo(w * 0.40f, h * 0.75f)
        lineTo(w * 0.84f, h * 0.26f)
    }
    CockpitIcon.PALETTE -> Path().apply {
        addOval(Rect(w * 0.14f, h * 0.14f, w * 0.86f, h * 0.86f))
    }
    CockpitIcon.MOON -> Path().apply {
        // Crisp geometric crescent moon (single stroked outline, zero FBOs)
        moveTo(w * 0.60f, h * 0.14f)
        cubicTo(w * 0.30f, h * 0.16f, w * 0.14f, h * 0.42f, w * 0.22f, h * 0.68f)
        cubicTo(w * 0.30f, h * 0.88f, w * 0.60f, h * 0.94f, w * 0.82f, h * 0.74f)
        cubicTo(w * 0.58f, h * 0.74f, w * 0.44f, h * 0.56f, w * 0.48f, h * 0.36f)
        cubicTo(w * 0.50f, h * 0.26f, w * 0.54f, h * 0.19f, w * 0.60f, h * 0.14f)
        close()
    }
    CockpitIcon.CAR_OBD -> Path().apply {
        // OBD-II trapezoid connector outline + ECG pulse inside
        moveTo(w * 0.14f, h * 0.24f)
        lineTo(w * 0.86f, h * 0.24f)
        lineTo(w * 0.76f, h * 0.78f)
        lineTo(w * 0.24f, h * 0.78f)
        close()
    }
    CockpitIcon.PLAY -> Path().apply {
        // Optically centered right-pointing triangle (+0.06w shift so visual centroid aligns dead-center)
        moveTo(w * 0.28f, h * 0.16f)
        lineTo(w * 0.84f, h * 0.50f)
        lineTo(w * 0.28f, h * 0.84f)
        close()
    }
    CockpitIcon.PREV_TRACK -> Path().apply {
        // Left-pointing triangle paired with left vertical stop bar
        moveTo(w * 0.82f, h * 0.20f)
        lineTo(w * 0.38f, h * 0.50f)
        lineTo(w * 0.82f, h * 0.80f)
        close()
    }
    CockpitIcon.NEXT_TRACK -> Path().apply {
        // Right-pointing triangle paired with right vertical stop bar
        moveTo(w * 0.18f, h * 0.20f)
        lineTo(w * 0.62f, h * 0.50f)
        lineTo(w * 0.18f, h * 0.80f)
        close()
    }
    CockpitIcon.CHEVRON_LEFT -> Path().apply {
        moveTo(w * 0.64f, h * 0.20f)
        lineTo(w * 0.34f, h * 0.50f)
        lineTo(w * 0.64f, h * 0.80f)
    }
    CockpitIcon.CHEVRON_RIGHT -> Path().apply {
        moveTo(w * 0.36f, h * 0.20f)
        lineTo(w * 0.66f, h * 0.50f)
        lineTo(w * 0.36f, h * 0.80f)
    }
    else -> null
}

private fun buildIconSecondaryPath(icon: CockpitIcon, w: Float, h: Float): Path? = when (icon) {
    CockpitIcon.CAR_OBD -> Path().apply {
        // Diagnostic heartbeat wave inside OBD trapezoid
        moveTo(w * 0.26f, h * 0.52f)
        lineTo(w * 0.40f, h * 0.52f)
        lineTo(w * 0.47f, h * 0.36f)
        lineTo(w * 0.55f, h * 0.66f)
        lineTo(w * 0.62f, h * 0.52f)
        lineTo(w * 0.74f, h * 0.52f)
    }
    CockpitIcon.SNOWFLAKE -> Path().apply {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = minOf(w, h) * 0.42f
        val branchStart = r * 0.56f
        val branchLen = r * 0.24f
        for (i in 0 until 6) {
            val angle = i * (PI / 3.0)
            val dx = cos(angle).toFloat()
            val dy = sin(angle).toFloat()
            moveTo(cx, cy)
            lineTo(cx + dx * r, cy + dy * r)
            val bx = cx + dx * branchStart
            val by = cy + dy * branchStart
            val leftA = angle + PI / 4.0
            val rightA = angle - PI / 4.0
            moveTo(bx, by)
            lineTo(bx + cos(leftA).toFloat() * branchLen, by + sin(leftA).toFloat() * branchLen)
            moveTo(bx, by)
            lineTo(bx + cos(rightA).toFloat() * branchLen, by + sin(rightA).toFloat() * branchLen)
        }
    }
    else -> null
}

private fun DrawScope.drawCockpitIcon(
    icon: CockpitIcon,
    tint: Color,
    w: Float,
    h: Float,
    sw: Float,
    stroke: Stroke,
    thinStroke: Stroke,
    primaryPath: Path?,
    secondaryPath: Path?
) {
    when (icon) {
        CockpitIcon.MENU_GRID -> {
            val cell = w * 0.31f
            val r = CornerRadius(w * 0.08f, w * 0.08f)
            val p1 = w * 0.14f
            val p2 = w * 0.55f
            drawRoundRect(tint, Offset(p1, p1), Size(cell, cell), r, style = stroke)
            drawRoundRect(tint, Offset(p2, p1), Size(cell, cell), r, style = stroke)
            drawRoundRect(tint, Offset(p1, p2), Size(cell, cell), r, style = stroke)
            drawRoundRect(tint, Offset(p2, p2), Size(cell, cell), r, style = stroke)
        }
        CockpitIcon.MAP_PIN -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            drawCircle(tint, radius = w * 0.10f, center = Offset(w * 0.50f, h * 0.37f))
        }
        CockpitIcon.MUSIC_NOTE -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            drawCircle(tint, radius = w * 0.12f, center = Offset(w * 0.28f, h * 0.76f))
            drawCircle(tint, radius = w * 0.12f, center = Offset(w * 0.70f, h * 0.68f))
        }
        CockpitIcon.BLUETOOTH -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
        }
        CockpitIcon.CAR_LINK -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            // Headlights + wireless signal arc above roof
            drawCircle(tint, radius = w * 0.06f, center = Offset(w * 0.32f, h * 0.60f))
            drawCircle(tint, radius = w * 0.06f, center = Offset(w * 0.68f, h * 0.60f))
            drawLine(tint, Offset(w * 0.24f, h * 0.46f), Offset(w * 0.76f, h * 0.46f), strokeWidth = sw * 0.8f, cap = StrokeCap.Round)
        }
        CockpitIcon.RADIO_WAVES -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            drawRoundRect(
                color = tint,
                topLeft = Offset(w * 0.14f, h * 0.36f),
                size = Size(w * 0.72f, h * 0.48f),
                cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                style = stroke
            )
            drawCircle(tint, radius = w * 0.09f, center = Offset(w * 0.66f, h * 0.60f))
            drawLine(tint, Offset(w * 0.26f, h * 0.54f), Offset(w * 0.46f, h * 0.54f), strokeWidth = sw * 0.85f, cap = StrokeCap.Round)
            drawLine(tint, Offset(w * 0.26f, h * 0.67f), Offset(w * 0.42f, h * 0.67f), strokeWidth = sw * 0.85f, cap = StrokeCap.Round)
        }
        CockpitIcon.EDIT_PENCIL -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            drawLine(tint, Offset(w * 0.56f, h * 0.28f), Offset(w * 0.72f, h * 0.44f), strokeWidth = sw * 0.85f, cap = StrokeCap.Round)
        }
        CockpitIcon.CHECK -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
        }
        CockpitIcon.GEAR -> {
            val cx = w * 0.5f
            val cy = h * 0.5f
            val outerR = minOf(w, h) * 0.40f
            val bodyR = minOf(w, h) * 0.28f
            val innerR = minOf(w, h) * 0.12f
            drawCircle(tint, radius = bodyR, center = Offset(cx, cy), style = stroke)
            drawCircle(tint, radius = innerR, center = Offset(cx, cy))
            for (i in 0 until 8) {
                val a = i * (PI / 4.0)
                val dx = cos(a).toFloat()
                val dy = sin(a).toFloat()
                drawLine(
                    color = tint,
                    start = Offset(cx + dx * (bodyR + sw * 0.15f), cy + dy * (bodyR + sw * 0.15f)),
                    end = Offset(cx + dx * outerR, cy + dy * outerR),
                    strokeWidth = sw * 1.05f,
                    cap = StrokeCap.Round
                )
            }
        }
        CockpitIcon.PALETTE -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            drawCircle(tint, radius = w * 0.07f, center = Offset(w * 0.36f, h * 0.38f))
            drawCircle(tint, radius = w * 0.07f, center = Offset(w * 0.58f, h * 0.34f))
            drawCircle(tint, radius = w * 0.07f, center = Offset(w * 0.66f, h * 0.54f))
            drawCircle(tint, radius = w * 0.09f, center = Offset(w * 0.40f, h * 0.62f))
        }
        CockpitIcon.SUN -> {
            val cx = w * 0.5f
            val cy = h * 0.5f
            val coreR = minOf(w, h) * 0.21f
            val rayIn = minOf(w, h) * 0.31f
            val rayOut = minOf(w, h) * 0.43f
            drawCircle(tint, radius = coreR, center = Offset(cx, cy), style = stroke)
            for (i in 0 until 8) {
                val a = i * (PI / 4.0)
                val dx = cos(a).toFloat()
                val dy = sin(a).toFloat()
                drawLine(
                    color = tint,
                    start = Offset(cx + dx * rayIn, cy + dy * rayIn),
                    end = Offset(cx + dx * rayOut, cy + dy * rayOut),
                    strokeWidth = sw * 0.95f,
                    cap = StrokeCap.Round
                )
            }
        }
        CockpitIcon.MOON -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
        }
        CockpitIcon.SNOWFLAKE -> {
            secondaryPath?.let { drawPath(it, tint, style = thinStroke) }
        }
        CockpitIcon.CAR_OBD -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            secondaryPath?.let { drawPath(it, tint, style = thinStroke) }
        }
        CockpitIcon.PLAY -> {
            primaryPath?.let { drawPath(it, tint) }
        }
        CockpitIcon.PAUSE -> {
            val barW = w * 0.20f
            val barH = h * 0.64f
            val top = h * 0.18f
            val r = CornerRadius(barW * 0.35f, barW * 0.35f)
            drawRoundRect(tint, Offset(w * 0.24f, top), Size(barW, barH), r)
            drawRoundRect(tint, Offset(w * 0.56f, top), Size(barW, barH), r)
        }
        CockpitIcon.PREV_TRACK -> {
            val barW = w * 0.13f
            val r = CornerRadius(barW * 0.4f, barW * 0.4f)
            drawRoundRect(tint, Offset(w * 0.20f, h * 0.20f), Size(barW, h * 0.60f), r)
            primaryPath?.let { drawPath(it, tint) }
        }
        CockpitIcon.NEXT_TRACK -> {
            val barW = w * 0.13f
            val r = CornerRadius(barW * 0.4f, barW * 0.4f)
            drawRoundRect(tint, Offset(w * 0.67f, h * 0.20f), Size(barW, h * 0.60f), r)
            primaryPath?.let { drawPath(it, tint) }
        }
        CockpitIcon.CHEVRON_LEFT, CockpitIcon.CHEVRON_RIGHT -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
        }
    }
}
