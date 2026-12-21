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
    CHEVRON_RIGHT,
    CLOUD,
    PARTLY_CLOUDY,
    RAIN,
    STORM,
    FOG,
    EQUALIZER,
    LAYOUT_GRID,
    STAR_FILLED,
    STAR_OUTLINE,
    WARNING_TRIANGLE,
    CLOSE,
    EXTERNAL_ARROW,
    REFRESH,
    CARET_DOWN,
    PLUS,
    RECENTER,
    BACKSPACE,
    HOME_HOUSE,
    COFFEE_CUP,
    VOLUME_ON,
    VOLUME_MUTE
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
        // Sculpted artist palette silhouette with lower-right thumb cutout
        moveTo(w * 0.50f, h * 0.14f)
        cubicTo(w * 0.74f, h * 0.14f, w * 0.88f, h * 0.30f, w * 0.86f, h * 0.50f)
        cubicTo(w * 0.85f, h * 0.60f, w * 0.76f, h * 0.62f, w * 0.70f, h * 0.62f)
        cubicTo(w * 0.63f, h * 0.62f, w * 0.60f, h * 0.67f, w * 0.62f, h * 0.74f)
        cubicTo(w * 0.64f, h * 0.82f, w * 0.58f, h * 0.86f, w * 0.48f, h * 0.86f)
        cubicTo(w * 0.25f, h * 0.86f, w * 0.12f, h * 0.68f, w * 0.14f, h * 0.48f)
        cubicTo(w * 0.16f, h * 0.28f, w * 0.30f, h * 0.14f, w * 0.50f, h * 0.14f)
        close()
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
    CockpitIcon.CLOUD -> buildCloudPath(w, h, topY = 0.28f, bottomY = 0.76f, leftX = 0.14f, rightX = 0.86f)
    CockpitIcon.PARTLY_CLOUDY -> buildCloudPath(w, h, topY = 0.42f, bottomY = 0.82f, leftX = 0.12f, rightX = 0.76f)
    CockpitIcon.RAIN -> buildCloudPath(w, h, topY = 0.16f, bottomY = 0.58f, leftX = 0.16f, rightX = 0.84f)
    CockpitIcon.STORM -> buildCloudPath(w, h, topY = 0.14f, bottomY = 0.55f, leftX = 0.16f, rightX = 0.84f)
    CockpitIcon.FOG -> buildCloudPath(w, h, topY = 0.16f, bottomY = 0.52f, leftX = 0.18f, rightX = 0.82f)
    CockpitIcon.STAR_FILLED, CockpitIcon.STAR_OUTLINE -> Path().apply {
        val cx = w * 0.50f
        val cy = h * 0.52f
        val outerR = minOf(w, h) * 0.40f
        val innerR = minOf(w, h) * 0.18f
        for (i in 0 until 10) {
            val r = if (i % 2 == 0) outerR else innerR
            val angle = (-90.0 + i * 36.0) * (PI / 180.0)
            val px = cx + cos(angle).toFloat() * r
            val py = cy + sin(angle).toFloat() * r
            if (i == 0) moveTo(px, py) else lineTo(px, py)
        }
        close()
    }
    CockpitIcon.WARNING_TRIANGLE -> Path().apply {
        moveTo(w * 0.50f, h * 0.15f)
        lineTo(w * 0.88f, h * 0.83f)
        lineTo(w * 0.12f, h * 0.83f)
        close()
    }
    CockpitIcon.CLOSE -> Path().apply {
        moveTo(w * 0.24f, h * 0.24f); lineTo(w * 0.76f, h * 0.76f)
        moveTo(w * 0.76f, h * 0.24f); lineTo(w * 0.24f, h * 0.76f)
    }
    CockpitIcon.EXTERNAL_ARROW -> Path().apply {
        moveTo(w * 0.25f, h * 0.75f); lineTo(w * 0.75f, h * 0.25f)
        moveTo(w * 0.39f, h * 0.25f); lineTo(w * 0.75f, h * 0.25f); lineTo(w * 0.75f, h * 0.61f)
    }
    CockpitIcon.REFRESH -> Path().apply {
        val pad = minOf(w, h) * 0.20f
        arcTo(Rect(pad, pad, w - pad, h - pad), -55f, 295f, false)
        moveTo(w * 0.62f, h * 0.15f); lineTo(w * 0.78f, h * 0.24f); lineTo(w * 0.66f, h * 0.38f)
    }
    CockpitIcon.CARET_DOWN -> Path().apply {
        moveTo(w * 0.24f, h * 0.36f)
        lineTo(w * 0.50f, h * 0.65f)
        lineTo(w * 0.76f, h * 0.36f)
    }
    CockpitIcon.PLUS -> Path().apply {
        moveTo(w * 0.50f, h * 0.20f); lineTo(w * 0.50f, h * 0.80f)
        moveTo(w * 0.20f, h * 0.50f); lineTo(w * 0.80f, h * 0.50f)
    }
    CockpitIcon.BACKSPACE -> Path().apply {
        moveTo(w * 0.35f, h * 0.23f)
        lineTo(w * 0.86f, h * 0.23f)
        lineTo(w * 0.86f, h * 0.77f)
        lineTo(w * 0.35f, h * 0.77f)
        lineTo(w * 0.14f, h * 0.50f)
        close()
    }
    CockpitIcon.HOME_HOUSE -> Path().apply {
        moveTo(w * 0.14f, h * 0.48f)
        lineTo(w * 0.50f, h * 0.16f)
        lineTo(w * 0.86f, h * 0.48f)
        moveTo(w * 0.24f, h * 0.44f)
        lineTo(w * 0.24f, h * 0.84f)
        lineTo(w * 0.76f, h * 0.84f)
        lineTo(w * 0.76f, h * 0.44f)
    }
    CockpitIcon.COFFEE_CUP -> Path().apply {
        moveTo(w * 0.18f, h * 0.40f)
        lineTo(w * 0.68f, h * 0.40f)
        lineTo(w * 0.64f, h * 0.66f)
        cubicTo(w * 0.62f, h * 0.77f, w * 0.54f, h * 0.80f, w * 0.43f, h * 0.80f)
        cubicTo(w * 0.32f, h * 0.80f, w * 0.24f, h * 0.77f, w * 0.22f, h * 0.66f)
        close()
        moveTo(w * 0.68f, h * 0.46f)
        cubicTo(w * 0.85f, h * 0.46f, w * 0.85f, h * 0.67f, w * 0.65f, h * 0.67f)
        moveTo(w * 0.14f, h * 0.88f)
        lineTo(w * 0.76f, h * 0.88f)
    }
    CockpitIcon.VOLUME_ON, CockpitIcon.VOLUME_MUTE -> Path().apply {
        moveTo(w * 0.14f, h * 0.38f)
        lineTo(w * 0.30f, h * 0.38f)
        lineTo(w * 0.50f, h * 0.20f)
        lineTo(w * 0.50f, h * 0.80f)
        lineTo(w * 0.30f, h * 0.62f)
        lineTo(w * 0.14f, h * 0.62f)
        close()
    }
    else -> null
}

private fun buildCloudPath(w: Float, h: Float, topY: Float, bottomY: Float, leftX: Float, rightX: Float): Path = Path().apply {
    val spanX = rightX - leftX
    val spanY = bottomY - topY
    val baseL = leftX + spanX * 0.18f
    val baseR = rightX - spanX * 0.16f
    moveTo(w * baseL, h * bottomY)
    lineTo(w * baseR, h * bottomY)
    cubicTo(w * (rightX + spanX * 0.03f), h * bottomY, w * (rightX + spanX * 0.03f), h * (topY + spanY * 0.36f), w * (rightX - spanX * 0.22f), h * (topY + spanY * 0.38f))
    cubicTo(w * (leftX + spanX * 0.72f), h * (topY - spanY * 0.04f), w * (leftX + spanX * 0.34f), h * (topY - spanY * 0.04f), w * (leftX + spanX * 0.28f), h * (topY + spanY * 0.42f))
    cubicTo(w * (leftX - spanX * 0.02f), h * (topY + spanY * 0.42f), w * (leftX - spanX * 0.02f), h * bottomY, w * baseL, h * bottomY)
    close()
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
    CockpitIcon.PARTLY_CLOUDY -> Path().apply {
        // Sun rays peeking above upper-right edge of the cloud
        val cx = w * 0.67f
        val cy = h * 0.34f
        val rIn = minOf(w, h) * 0.19f
        val rOut = minOf(w, h) * 0.28f
        val rayDegs = floatArrayOf(-115f, -65f, -20f, 20f)
        for (deg in rayDegs) {
            val a = deg * (PI / 180.0)
            val dx = cos(a).toFloat()
            val dy = sin(a).toFloat()
            moveTo(cx + dx * rIn, cy + dy * rIn)
            lineTo(cx + dx * rOut, cy + dy * rOut)
        }
    }
    CockpitIcon.RAIN -> Path().apply {
        moveTo(w * 0.32f, h * 0.68f); lineTo(w * 0.26f, h * 0.85f)
        moveTo(w * 0.52f, h * 0.68f); lineTo(w * 0.46f, h * 0.85f)
        moveTo(w * 0.72f, h * 0.68f); lineTo(w * 0.66f, h * 0.85f)
    }
    CockpitIcon.STORM -> Path().apply {
        moveTo(w * 0.55f, h * 0.55f)
        lineTo(w * 0.41f, h * 0.73f)
        lineTo(w * 0.55f, h * 0.73f)
        lineTo(w * 0.45f, h * 0.90f)
    }
    CockpitIcon.FOG -> Path().apply {
        moveTo(w * 0.16f, h * 0.64f); lineTo(w * 0.84f, h * 0.64f)
        moveTo(w * 0.24f, h * 0.76f); lineTo(w * 0.76f, h * 0.76f)
        moveTo(w * 0.18f, h * 0.88f); lineTo(w * 0.66f, h * 0.88f)
    }
    CockpitIcon.GEAR -> Path().apply {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val bodyR = minOf(w, h) * 0.28f
        val outerR = minOf(w, h) * 0.41f
        for (i in 0 until 8) {
            val a = i * (PI / 4.0)
            val dx = cos(a).toFloat()
            val dy = sin(a).toFloat()
            moveTo(cx + dx * bodyR, cy + dy * bodyR)
            lineTo(cx + dx * outerR, cy + dy * outerR)
        }
    }
    CockpitIcon.SUN -> Path().apply {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val rayIn = minOf(w, h) * 0.31f
        val rayOut = minOf(w, h) * 0.43f
        for (i in 0 until 8) {
            val a = i * (PI / 4.0)
            val dx = cos(a).toFloat()
            val dy = sin(a).toFloat()
            moveTo(cx + dx * rayIn, cy + dy * rayIn)
            lineTo(cx + dx * rayOut, cy + dy * rayOut)
        }
    }
    CockpitIcon.RECENTER -> Path().apply {
        moveTo(w * 0.50f, h * 0.10f); lineTo(w * 0.50f, h * 0.26f)
        moveTo(w * 0.50f, h * 0.74f); lineTo(w * 0.50f, h * 0.90f)
        moveTo(w * 0.10f, h * 0.50f); lineTo(w * 0.26f, h * 0.50f)
        moveTo(w * 0.74f, h * 0.50f); lineTo(w * 0.90f, h * 0.50f)
    }
    CockpitIcon.BACKSPACE -> Path().apply {
        moveTo(w * 0.46f, h * 0.38f); lineTo(w * 0.70f, h * 0.62f)
        moveTo(w * 0.70f, h * 0.38f); lineTo(w * 0.46f, h * 0.62f)
    }
    CockpitIcon.COFFEE_CUP -> Path().apply {
        moveTo(w * 0.33f, h * 0.31f)
        cubicTo(w * 0.29f, h * 0.24f, w * 0.37f, h * 0.20f, w * 0.33f, h * 0.13f)
        moveTo(w * 0.52f, h * 0.31f)
        cubicTo(w * 0.48f, h * 0.24f, w * 0.56f, h * 0.20f, w * 0.52f, h * 0.13f)
    }
    CockpitIcon.VOLUME_ON -> Path().apply {
        arcTo(Rect(w * 0.46f, h * 0.34f, w * 0.72f, h * 0.66f), -50f, 100f, false)
        arcTo(Rect(w * 0.52f, h * 0.20f, w * 0.88f, h * 0.80f), -52f, 104f, false)
    }
    CockpitIcon.VOLUME_MUTE -> Path().apply {
        moveTo(w * 0.62f, h * 0.36f); lineTo(w * 0.86f, h * 0.64f)
        moveTo(w * 0.86f, h * 0.36f); lineTo(w * 0.62f, h * 0.64f)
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
            val bodyR = minOf(w, h) * 0.27f
            val innerR = minOf(w, h) * 0.11f
            drawCircle(tint, radius = bodyR, center = Offset(cx, cy), style = stroke)
            drawCircle(tint, radius = innerR, center = Offset(cx, cy), style = thinStroke)
            secondaryPath?.let { drawPath(it, tint, style = stroke) }
        }
        CockpitIcon.PALETTE -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            drawCircle(tint, radius = w * 0.065f, center = Offset(w * 0.31f, h * 0.47f))
            drawCircle(tint, radius = w * 0.065f, center = Offset(w * 0.45f, h * 0.31f))
            drawCircle(tint, radius = w * 0.065f, center = Offset(w * 0.66f, h * 0.36f))
            drawCircle(tint, radius = w * 0.075f, center = Offset(w * 0.43f, h * 0.68f), style = thinStroke)
        }
        CockpitIcon.SUN -> {
            val cx = w * 0.5f
            val cy = h * 0.5f
            val coreR = minOf(w, h) * 0.21f
            drawCircle(tint, radius = coreR, center = Offset(cx, cy), style = stroke)
            secondaryPath?.let { drawPath(it, tint, style = thinStroke) }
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
        CockpitIcon.CLOUD -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
        }
        CockpitIcon.PARTLY_CLOUDY -> {
            drawCircle(tint, radius = minOf(w, h) * 0.13f, center = Offset(w * 0.67f, h * 0.34f), style = thinStroke)
            secondaryPath?.let { drawPath(it, tint, style = thinStroke) }
            primaryPath?.let { drawPath(it, tint, style = stroke) }
        }
        CockpitIcon.RAIN, CockpitIcon.STORM, CockpitIcon.FOG -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            secondaryPath?.let { drawPath(it, tint, style = thinStroke) }
        }
        CockpitIcon.EQUALIZER -> {
            val top = h * 0.16f
            val bot = h * 0.84f
            val knobR = w * 0.095f
            val x0 = w * 0.24f; val y0 = h * 0.36f
            val x1 = w * 0.50f; val y1 = h * 0.64f
            val x2 = w * 0.76f; val y2 = h * 0.42f
            drawLine(tint, Offset(x0, top), Offset(x0, bot), strokeWidth = sw * 0.9f, cap = StrokeCap.Round)
            drawLine(tint, Offset(x1, top), Offset(x1, bot), strokeWidth = sw * 0.9f, cap = StrokeCap.Round)
            drawLine(tint, Offset(x2, top), Offset(x2, bot), strokeWidth = sw * 0.9f, cap = StrokeCap.Round)
            drawCircle(tint, radius = knobR, center = Offset(x0, y0))
            drawCircle(tint, radius = knobR, center = Offset(x1, y1))
            drawCircle(tint, radius = knobR, center = Offset(x2, y2))
        }
        CockpitIcon.LAYOUT_GRID -> {
            val r = CornerRadius(w * 0.08f, w * 0.08f)
            drawRoundRect(tint, Offset(w * 0.14f, h * 0.16f), Size(w * 0.31f, h * 0.68f), r, style = stroke)
            drawRoundRect(tint, Offset(w * 0.55f, h * 0.16f), Size(w * 0.31f, h * 0.29f), r, style = stroke)
            drawRoundRect(tint, Offset(w * 0.55f, h * 0.55f), Size(w * 0.31f, h * 0.29f), r, style = stroke)
        }
        CockpitIcon.STAR_FILLED -> {
            primaryPath?.let { drawPath(it, tint) }
        }
        CockpitIcon.STAR_OUTLINE -> {
            primaryPath?.let { drawPath(it, tint, style = thinStroke) }
        }
        CockpitIcon.WARNING_TRIANGLE -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            drawLine(tint, Offset(w * 0.50f, h * 0.38f), Offset(w * 0.50f, h * 0.59f), strokeWidth = sw * 0.95f, cap = StrokeCap.Round)
            drawCircle(tint, radius = sw * 0.55f, center = Offset(w * 0.50f, h * 0.71f))
        }
        CockpitIcon.CLOSE, CockpitIcon.EXTERNAL_ARROW, CockpitIcon.REFRESH, CockpitIcon.CARET_DOWN, CockpitIcon.PLUS, CockpitIcon.HOME_HOUSE -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
        }
        CockpitIcon.RECENTER -> {
            val cx = w * 0.5f
            val cy = h * 0.5f
            drawCircle(tint, radius = minOf(w, h) * 0.26f, center = Offset(cx, cy), style = stroke)
            drawCircle(tint, radius = minOf(w, h) * 0.085f, center = Offset(cx, cy))
            secondaryPath?.let { drawPath(it, tint, style = stroke) }
        }
        CockpitIcon.BACKSPACE, CockpitIcon.COFFEE_CUP, CockpitIcon.VOLUME_ON, CockpitIcon.VOLUME_MUTE -> {
            primaryPath?.let { drawPath(it, tint, style = stroke) }
            secondaryPath?.let { drawPath(it, tint, style = thinStroke) }
        }
    }
}
