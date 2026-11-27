package tools.hulauncher.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.LinearGradient
import android.graphics.Paint as AndroidPaint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.EmojiSupportMatch
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.roundToInt

/**
 * Zero-FBO rounded touch highlight tailored for PowerVR GE8320: draws a native Skia
 * rounded-rect overlay (`drawOutline`) ONLY while pressed, avoiding `.clip(RoundedCornerShape)`
 * offscreen `Scratch RenderTarget` FBO masks while preventing rectangular ripple bleed at corners.
 */
private data class ShapePressIndication(
    private val shape: Shape
) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        ShapePressIndicationNode(interactionSource, shape)
}

private val PRESS_OVERLAY_COLOR = Color(0x338090A8)
private val CARD_SHAPE_22 = RoundedCornerShape(22.dp)
private val EDIT_ULTRA_SLIM_SHAPE = RoundedCornerShape(20.5.dp)
private val EDIT_SPLIT_PILL_SHAPE = RoundedCornerShape(10.dp)
private val EDIT_HEADER_SHAPE = RoundedCornerShape(
    topStart = 20.5.dp,
    topEnd = 20.5.dp,
    bottomStart = 12.dp,
    bottomEnd = 12.dp
)
private val EDIT_CHIP_SHAPE = RoundedCornerShape(8.dp)
private val THUMB_BUTTON_SHAPE = RoundedCornerShape(18.dp)
private val NO_EMOJI_COMPAT_PLATFORM_STYLE = PlatformTextStyle(
    emojiSupportMatch = EmojiSupportMatch.None
)

/**
 * Lightweight Compose Foundation text primitive replacing `material3.Text` (zero Material3
 * CompositionLocal lookup overhead and skips unused emoji2 span matching).
 */
@Composable
fun LacettiText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textAlign: TextAlign = TextAlign.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE
) {
    val resolvedColor = if (color == Color.Unspecified) LocalLacettiPalette.current.textPrimary else color
    val textStyle = remember(resolvedColor, fontSize, fontWeight, letterSpacing, textAlign) {
        TextStyle(
            color = resolvedColor,
            fontSize = fontSize,
            fontWeight = fontWeight,
            letterSpacing = letterSpacing,
            textAlign = textAlign,
            platformStyle = NO_EMOJI_COMPAT_PLATFORM_STYLE
        )
    }
    BasicText(
        text = text,
        modifier = modifier,
        style = textStyle,
        overflow = overflow,
        softWrap = softWrap,
        maxLines = maxLines
    )
}

private class ShapePressIndicationNode(
    private val interactionSource: InteractionSource,
    private val shape: Shape
) : Modifier.Node(), DrawModifierNode {
    private var isPressed = false
    private var cachedOutline: Outline? = null
    private var cachedSize: Size = Size.Unspecified
    private var cachedLayoutDirection: LayoutDirection? = null
    private var cachedDensity: Float = Float.NaN

    override fun onAttach() {
        coroutineScope.launch {
            var pressCount = 0
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> pressCount++
                    is PressInteraction.Release, is PressInteraction.Cancel ->
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                }
                val nowPressed = pressCount > 0
                if (nowPressed != isPressed) {
                    isPressed = nowPressed
                    invalidateDraw()
                }
            }
        }
    }

    override fun onDetach() {
        isPressed = false
        cachedOutline = null
        cachedSize = Size.Unspecified
        cachedLayoutDirection = null
        cachedDensity = Float.NaN
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (isPressed) {
            val outline = if (
                cachedOutline != null &&
                cachedSize == size &&
                cachedLayoutDirection == layoutDirection &&
                cachedDensity == density
            ) {
                cachedOutline!!
            } else {
                shape.createOutline(size, layoutDirection, this).also {
                    cachedOutline = it
                    cachedSize = size
                    cachedLayoutDirection = layoutDirection
                    cachedDensity = density
                }
            }
            drawOutline(
                outline = outline,
                color = PRESS_OVERLAY_COLOR
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
fun Modifier.shapeClickable(
    shape: Shape,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
): Modifier = if (onLongClick == null) {
    clickable(null, ShapePressIndication(shape), enabled, onClick = onClick)
} else {
    combinedClickable(null, ShapePressIndication(shape), enabled, onLongClick = onLongClick, onClick = onClick)
}

private const val AURORA_TEX_W = 160
private const val AURORA_TEX_H = 90

private fun renderAuroraBitmap(
    isNight: Boolean,
    background: Color,
    backgroundDeep: Color,
    accent: Color,
    accentSecondary: Color
): ImageBitmap? = runCatching {
    val bmp = Bitmap.createBitmap(AURORA_TEX_W, AURORA_TEX_H, Bitmap.Config.RGB_565)
    val canvas = AndroidCanvas(bmp)
    val paint = AndroidPaint(AndroidPaint.DITHER_FLAG)
    val w = AURORA_TEX_W.toFloat()
    val h = AURORA_TEX_H.toFloat()

    // Base vertical gradient
    paint.shader = LinearGradient(
        0f, 0f, 0f, h,
        background.toArgb(),
        backgroundDeep.toArgb(),
        Shader.TileMode.CLAMP
    )
    canvas.drawRect(0f, 0f, w, h, paint)

    val alphaPrimary = if (isNight) 0.24f else 0.16f
    val alphaSecondary = if (isNight) 0.18f else 0.12f

    // Upper-left ambient glow orb (fade to zero-alpha same hue to avoid dark Day-mode fringe)
    val c1x = w * 0.18f
    val c1y = h * 0.16f
    val r1 = w * 0.52f
    paint.shader = RadialGradient(
        c1x, c1y, r1,
        accent.copy(alpha = alphaPrimary).toArgb(),
        accent.copy(alpha = 0f).toArgb(),
        Shader.TileMode.CLAMP
    )
    canvas.drawCircle(c1x, c1y, r1, paint)

    // Lower-right secondary aurora glow
    val c2x = w * 0.84f
    val c2y = h * 0.78f
    val r2 = w * 0.48f
    paint.shader = RadialGradient(
        c2x, c2y, r2,
        accentSecondary.copy(alpha = alphaSecondary).toArgb(),
        accentSecondary.copy(alpha = 0f).toArgb(),
        Shader.TileMode.CLAMP
    )
    canvas.drawCircle(c2x, c2y, r2, paint)

    bmp.asImageBitmap()
}.getOrNull()

/**
 * Full-screen atmospheric cockpit backdrop.
 * Renders gradient + 2 ambient orbs ONCE per backdrop color tuple into a 160×90 RGB_565 ImageBitmap
 * and blits with a single drawImage call (eliminating 3x radial-shader GPU overdraw per frame).
 */
@Composable
fun AuroraBackdrop(modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    if (!palette.wallpaperEnabled) {
        // Pure OLED black in Night mode or clean solid matte surface in Day mode — zero bitmap allocation
        val bg = palette.backgroundDeep
        Spacer(
            modifier = modifier
                .fillMaxSize()
                .drawWithCache {
                    onDrawBehind { drawRect(bg) }
                }
        )
        return
    }

    val cachedBitmap = remember(
        palette.isNight,
        palette.background,
        palette.backgroundDeep,
        palette.accent,
        palette.accentSecondary
    ) {
        renderAuroraBitmap(
            isNight = palette.isNight,
            background = palette.background,
            backgroundDeep = palette.backgroundDeep,
            accent = palette.accent,
            accentSecondary = palette.accentSecondary
        )
    }
    val fallbackBg = palette.backgroundDeep
    Spacer(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                val dstSize = IntSize(
                    width = size.width.roundToInt().coerceAtLeast(1),
                    height = size.height.roundToInt().coerceAtLeast(1)
                )
                onDrawBehind {
                    if (cachedBitmap != null) {
                        drawImage(
                            image = cachedBitmap,
                            dstSize = dstSize,
                            filterQuality = FilterQuality.Low
                        )
                    } else {
                        drawRect(fallbackBg)
                    }
                }
            }
    )
}

/**
 * Standard Lacetti Drive OS automotive glass/ceramic surface card.
 * Uses shape-bounded `background(..., shape)` without `.clip(shape)` to eliminate
 * offscreen `Scratch RenderTarget` FBO stalls on PowerVR GE8320.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    borderColor: Color? = null,
    backgroundBrush: Brush? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalLacettiPalette.current
    val shape = if (cornerRadius == 22.dp) CARD_SHAPE_22 else remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val mod = modifier
        .let { m ->
            if (backgroundBrush != null) m.background(backgroundBrush, shape) else m.background(palette.cardBg, shape)
        }
        .border(1.dp, borderColor ?: palette.cardBorder, shape)

    Box(modifier = mod, content = content)
}

internal enum class EditBarLayout {
    ULTRA_SLIM,
    SPLIT_TOP_BOTTOM,
    COMPACT_HEADER,
    HEADER_WITH_TITLE
}

internal fun resolveEditBarLayout(widthDp: Float, heightDp: Float): EditBarLayout = when {
    heightDp < 68f && widthDp >= 132f -> EditBarLayout.ULTRA_SLIM
    widthDp < 142f -> EditBarLayout.SPLIT_TOP_BOTTOM
    widthDp < 218f -> EditBarLayout.COMPACT_HEADER
    else -> EditBarLayout.HEADER_WITH_TITLE
}

/**
 * Wrapper that overlays ergonomic Edit Mode controls (S/M/L resize, move, hide)
 * onto any modular widget card when layout editing is enabled:
 * - Zero overhead (`Box`) when `editMode == false`.
 * - Translucent touch-shield veil dims underlying widget chrome and blocks accidental app launches/swipes.
 * - Full-width 100% opaque top Edit Header Strip cleanly masks underlying card headers (`МЕДИА`, `Я.Музыка`,
 *   `Я.Карты`, `ПОГОДА`, `Кэш`, `ПОЕЗДКА`, `ИЗБРАННЫЕ`, `FM РАДИО`) so zero chopped letters bleed through.
 * - Hide (`✕`) is permanently anchored at far-left and `[◀] [S/M/L] [▶]` at far-right (or split top/bottom
 *   below 142dp width), so cycling `S -> M -> L` never shifts `✕` under the driver's finger and narrow
 *   7..9-widget layouts never suffer control collisions.
 */
@Composable
fun EditableWidgetFrame(
    editMode: Boolean,
    size: WidgetSize,
    onCycleSize: () -> Unit,
    onMovePrev: () -> Unit,
    onMoveNext: () -> Unit,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = "",
    isVertical: Boolean = false,
    extraActionLabel: String? = null,
    onExtraAction: (() -> Unit)? = null,
    extraDangerLabel: String? = null,
    onExtraDanger: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    // Stable Box root keeps child content() identity intact across Edit Mode toggles
    // (never tears down NativeMapView or AppWidgetHostView) AND avoids BoxWithConstraints
    // SubcomposeLayout overhead completely during normal driving (!editMode).
    Box(modifier = modifier) {
        content()

        if (editMode) {
            EditableWidgetOverlay(
                size = size,
                title = title,
                isVertical = isVertical,
                onCycleSize = onCycleSize,
                onMovePrev = onMovePrev,
                onMoveNext = onMoveNext,
                onHide = onHide,
                extraActionLabel = extraActionLabel,
                onExtraAction = onExtraAction,
                extraDangerLabel = extraDangerLabel,
                onExtraDanger = onExtraDanger,
                modifier = Modifier.matchParentSize()
            )
        }
    }
}

@Composable
private fun EditableWidgetOverlay(
    size: WidgetSize,
    title: String,
    isVertical: Boolean,
    onCycleSize: () -> Unit,
    onMovePrev: () -> Unit,
    onMoveNext: () -> Unit,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
    extraActionLabel: String? = null,
    onExtraAction: (() -> Unit)? = null,
    extraDangerLabel: String? = null,
    onExtraDanger: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val shieldColor = if (palette.isNight) Color(0x8A050A12) else Color(0x7CD8E3F2)
    val barBg = if (palette.isNight) Color(0xFF0B1220) else Color(0xFFFFFFFF)
    val barBorder = palette.accent.copy(alpha = 0.65f)
    val prevGlyph = if (isVertical) "▲" else "◀"
    val nextGlyph = if (isVertical) "▼" else "▶"
    val prevDesc = if (isVertical) "Переместить виджет вверх" else "Переместить виджет влево"
    val nextDesc = if (isVertical) "Переместить виджет вниз" else "Переместить виджет вправо"
    val sizeDesc = "Размер виджета: ${size.label}"
    val hasExtraAction = !extraActionLabel.isNullOrBlank() && onExtraAction != null
    val hasExtraDanger = !extraDangerLabel.isNullOrBlank() && onExtraDanger != null
    val hasExtras = hasExtraAction || hasExtraDanger

    BoxWithConstraints(modifier = modifier) {
        val cardWidth = maxWidth
        val cardHeight = maxHeight
        val layoutTier = resolveEditBarLayout(cardWidth.value, cardHeight.value)

        // Touch-shield veil: consume ALL pointer events (taps, drags, pinches) to prevent
        // accidental map panning / app widget interaction under the edit overlay
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(shieldColor, CARD_SHAPE_22)
                .border(1.5.dp, palette.accent.copy(alpha = 0.85f), CARD_SHAPE_22)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
        )

        when (layoutTier) {
            EditBarLayout.ULTRA_SLIM -> {
                val hPad = if (cardWidth < 150.dp) 4.dp else 8.dp
                Row(
                    modifier = Modifier
                        .matchParentSize()
                        .padding(1.5.dp)
                        .background(barBg, EDIT_ULTRA_SLIM_SHAPE)
                        .padding(horizontal = hPad),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MiniEditChip("✕", "Убрать виджет", danger = true, chipWidth = 28.dp, chipHeight = 26.dp, onClick = onHide)
                    if (hasExtras) {
                        Box(Modifier.weight(1f).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                            EditExtraActionChips(extraActionLabel, onExtraAction, extraDangerLabel, onExtraDanger, 26.dp, cardWidth < 220.dp)
                        }
                    } else if (title.isNotBlank() && cardWidth >= 205.dp) {
                        LacettiText(
                            text = title,
                            color = palette.textPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    EditMoveSizeChips(
                        prevGlyph, nextGlyph, prevDesc, nextDesc, size.label, sizeDesc,
                        chipWidth = 28.dp, chipHeight = 26.dp, chipGap = 3.dp,
                        onMovePrev = onMovePrev, onCycleSize = onCycleSize, onMoveNext = onMoveNext
                    )
                }
            }
            EditBarLayout.SPLIT_TOP_BOTTOM -> {
                val tightHeight = cardHeight < 68.dp
                val pillMargin = if (tightHeight) 1.dp else if (cardHeight < 72.dp) 2.dp else 5.dp
                val innerVPad = if (tightHeight) 1.dp else 2.dp
                val hideChipH = if (tightHeight) 20.dp else 26.dp
                val moveChipH = if (tightHeight) 20.dp else 25.dp
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(pillMargin)
                        .background(barBg, EDIT_SPLIT_PILL_SHAPE)
                        .border(1.dp, palette.danger.copy(alpha = 0.72f), EDIT_SPLIT_PILL_SHAPE)
                        .padding(horizontal = 2.dp, vertical = innerVPad)
                ) {
                    MiniEditChip("✕", "Убрать виджет", danger = true, chipWidth = 26.dp, chipHeight = hideChipH, onClick = onHide)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(pillMargin)
                        .background(barBg, EDIT_SPLIT_PILL_SHAPE)
                        .border(1.dp, palette.accent, EDIT_SPLIT_PILL_SHAPE)
                        .padding(horizontal = 3.dp, vertical = innerVPad)
                ) {
                    EditMoveSizeChips(
                        prevGlyph, nextGlyph, prevDesc, nextDesc, size.label, sizeDesc,
                        chipWidth = 24.dp, chipHeight = moveChipH, chipGap = 2.dp,
                        onMovePrev = onMovePrev, onCycleSize = onCycleSize, onMoveNext = onMoveNext
                    )
                }
                if (hasExtras) {
                    Box(
                        modifier = Modifier
                            .align(if (cardHeight >= 96.dp) Alignment.Center else Alignment.TopEnd)
                            .padding(pillMargin)
                            .background(barBg, EDIT_SPLIT_PILL_SHAPE)
                            .border(1.dp, barBorder, EDIT_SPLIT_PILL_SHAPE)
                            .padding(horizontal = 3.dp, vertical = innerVPad)
                    ) {
                        EditExtraActionChips(
                            extraActionLabel, onExtraAction, extraDangerLabel, onExtraDanger,
                            chipHeight = if (tightHeight) 20.dp else 25.dp, compact = true
                        )
                    }
                }
            }
            EditBarLayout.COMPACT_HEADER, EditBarLayout.HEADER_WITH_TITLE -> {
                val isFullHeader = layoutTier == EditBarLayout.HEADER_WITH_TITLE
                val showTitle = isFullHeader && title.isNotBlank()
                val shortCard = cardHeight < 160.dp
                val tightTitleWidth = isFullHeader && cardWidth < 250.dp
                val chipW = if (isFullHeader) 32.dp else 28.dp
                val chipH = if (shortCard) 23.dp else if (isFullHeader) 28.dp else 26.dp
                val headerH = if (shortCard) 30.dp else 38.dp
                val chipGap = if (isFullHeader && !tightTitleWidth) 4.dp else 3.dp
                val hPad = if (tightTitleWidth) 4.dp else 6.dp
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(1.5.dp)
                        .height(headerH)
                        .background(barBg, EDIT_HEADER_SHAPE)
                        .border(1.dp, barBorder, EDIT_HEADER_SHAPE)
                        .padding(horizontal = hPad),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MiniEditChip("✕", "Убрать виджет", danger = true, chipWidth = chipW, chipHeight = chipH, onClick = onHide)
                    if (showTitle) {
                        LacettiText(
                            text = title,
                            color = palette.textPrimary,
                            fontSize = if (tightTitleWidth) 10.sp else 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f).padding(horizontal = if (tightTitleWidth) 2.dp else 4.dp)
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    EditMoveSizeChips(
                        prevGlyph, nextGlyph, prevDesc, nextDesc, size.label, sizeDesc,
                        chipWidth = chipW, chipHeight = chipH, chipGap = chipGap,
                        onMovePrev = onMovePrev, onCycleSize = onCycleSize, onMoveNext = onMoveNext
                    )
                }
                if (hasExtras) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .background(barBg, EDIT_SPLIT_PILL_SHAPE)
                            .border(1.dp, barBorder, EDIT_SPLIT_PILL_SHAPE)
                            .padding(horizontal = 4.dp, vertical = 3.dp)
                    ) {
                        EditExtraActionChips(
                            extraActionLabel, onExtraAction, extraDangerLabel, onExtraDanger,
                            chipHeight = if (shortCard) 24.dp else 28.dp, compact = !isFullHeader
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EditExtraActionChips(
    actionLabel: String?,
    onAction: (() -> Unit)?,
    dangerLabel: String?,
    onDanger: (() -> Unit)?,
    chipHeight: Dp,
    compact: Boolean
) {
    val hPad = if (compact) 6.dp else 9.dp
    val fontSp = if (compact) 10.sp else 11.sp
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            val displayLabel = if (compact && actionLabel.startsWith("⚙")) "⚙" else actionLabel
            EditActionPill(displayLabel, danger = false, chipHeight = chipHeight, hPad = hPad, fontSp = fontSp, onClick = onAction, contentDesc = actionLabel)
        }
        if (!dangerLabel.isNullOrBlank() && onDanger != null) {
            EditActionPill(dangerLabel, danger = true, chipHeight = chipHeight, hPad = hPad, fontSp = fontSp, onClick = onDanger, contentDesc = dangerLabel)
        }
    }
}

@Composable
private fun EditActionPill(
    label: String,
    danger: Boolean,
    chipHeight: Dp,
    hPad: Dp,
    fontSp: TextUnit,
    onClick: () -> Unit,
    contentDesc: String = label
) {
    val palette = LocalLacettiPalette.current
    val bg = when {
        danger -> if (palette.isNight) Color(0xFF3A161E) else Color(0xFFFDE4E7)
        else -> if (palette.isNight) Color(0xFF1A2538) else Color(0xFFE7EFF9)
    }
    val fg = when {
        danger -> if (palette.isNight) palette.danger else Color(0xFFB91C1C)
        else -> palette.textPrimary
    }
    val borderCol = if (danger) fg.copy(alpha = 0.55f) else palette.accent.copy(alpha = 0.55f)
    Box(
        modifier = Modifier
            .height(chipHeight)
            .background(bg, EDIT_CHIP_SHAPE)
            .border(1.dp, borderCol, EDIT_CHIP_SHAPE)
            .shapeClickable(EDIT_CHIP_SHAPE) { onClick() }
            .padding(horizontal = hPad)
            .clearAndSetSemantics { contentDescription = contentDesc },
        contentAlignment = Alignment.Center
    ) {
        LacettiText(label, color = fg, fontSize = fontSp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun EditMoveSizeChips(
    prevGlyph: String,
    nextGlyph: String,
    prevDesc: String,
    nextDesc: String,
    sizeLabel: String,
    sizeDesc: String,
    chipWidth: Dp,
    chipHeight: Dp,
    chipGap: Dp,
    onMovePrev: () -> Unit,
    onCycleSize: () -> Unit,
    onMoveNext: () -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(chipGap), verticalAlignment = Alignment.CenterVertically) {
        MiniEditChip(prevGlyph, prevDesc, chipWidth = chipWidth, chipHeight = chipHeight, onClick = onMovePrev)
        MiniEditChip(sizeLabel, sizeDesc, highlighted = true, chipWidth = chipWidth, chipHeight = chipHeight, onClick = onCycleSize)
        MiniEditChip(nextGlyph, nextDesc, chipWidth = chipWidth, chipHeight = chipHeight, onClick = onMoveNext)
    }
}

@Composable
private fun MiniEditChip(
    label: String,
    contentDesc: String,
    highlighted: Boolean = false,
    danger: Boolean = false,
    chipWidth: Dp = 28.dp,
    chipHeight: Dp = 26.dp,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val bg = when {
        danger -> if (palette.isNight) Color(0xFF3A161E) else Color(0xFFFDE4E7)
        highlighted -> palette.accent
        else -> if (palette.isNight) Color(0xFF1A2538) else Color(0xFFE7EFF9)
    }
    val fg = when {
        danger -> if (palette.isNight) palette.danger else Color(0xFFB91C1C)
        highlighted -> palette.onAccent
        else -> palette.textPrimary
    }
    Box(
        modifier = Modifier
            .size(width = chipWidth, height = chipHeight)
            .background(bg, EDIT_CHIP_SHAPE)
            .shapeClickable(EDIT_CHIP_SHAPE) { onClick() }
            .clearAndSetSemantics { contentDescription = contentDesc },
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

/**
 * Large thumb-friendly automotive action button (>= 52dp).
 */
@Composable
fun LargeThumbButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    sizeDp: Dp = 56.dp,
    primary: Boolean = false,
    fontSizeSp: Int = 20
) {
    val palette = LocalLacettiPalette.current
    val bg = if (primary) palette.accent else palette.cardElevated
    val fg = if (primary) palette.onAccent else palette.textHero
    val borderCol = if (primary) palette.accent else palette.cardBorder

    Box(
        modifier = modifier
            .size(sizeDp)
            .background(bg, THUMB_BUTTON_SHAPE)
            .border(1.dp, borderCol, THUMB_BUTTON_SHAPE)
            .shapeClickable(THUMB_BUTTON_SHAPE) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = fg,
            fontSize = fontSizeSp.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
    }
}
