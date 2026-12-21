package tools.hulauncher.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.LinearGradient
import android.graphics.Paint as AndroidPaint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick as semanticsOnClick
import androidx.compose.ui.semantics.onLongClick as semanticsOnLongClick
import androidx.compose.ui.semantics.role as semanticsRole
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.EmojiSupportMatch
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.DESTRUCTIVE_HOLD_DURATION_MS
import tools.hulauncher.ui.theme.DestructiveHoldLoopAction
import tools.hulauncher.ui.theme.DestructiveHoldStateMachine
import tools.hulauncher.ui.theme.HoldTickOutcome
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.dispatchDestructiveHoldPointerStep
import kotlin.math.roundToInt

/**
 * Non-`@Composable` initial snapshot readers for `collectAsStateWithLifecycle(initialValue = ...)`
 * so zero `@Composable` function bodies ever invoke `StateFlow.value` directly.
 */
internal fun <T> readInitialState(flow: StateFlow<T>): T = flow.value

internal fun <T, R> readInitialSlice(flow: StateFlow<T>, transform: (T) -> R): R = transform(flow.value)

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

private val PRESS_OVERLAY_NIGHT = Color(0x28FFFFFF)
private val PRESS_OVERLAY_DAY = Color(0x220E1B33)
private val FOCUS_RING_OUTER = Color(0xFF030509)
private val FOCUS_RING_INNER = Color(0xFFDCE8F8)
private val CARD_SHAPE_22 = RoundedCornerShape(22.dp)
private val THUMB_BUTTON_SHAPE_COMPACT = RoundedCornerShape(12.dp)
private val THUMB_BUTTON_SHAPE_STANDARD = RoundedCornerShape(15.dp)
internal val NO_EMOJI_COMPAT_PLATFORM_STYLE = PlatformTextStyle(
    emojiSupportMatch = EmojiSupportMatch.None
)

/**
 * Lightweight Compose Foundation text primitive replacing `material3.Text` (zero Material3
 * CompositionLocal lookup overhead and skips unused emoji2 span matching).
 * Set [tabularNums] = true on live numerical readouts (clocks, speed, FM, trip, OBD) to prevent
 * horizontal 1 Hz jitter via OpenType `"tnum"` tabular figures.
 */
@Composable
fun LacettiText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified,
    textAlign: TextAlign = TextAlign.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    tabularNums: Boolean = false
) {
    val resolvedColor = if (color == Color.Unspecified) LocalLacettiPalette.current.textPrimary else color
    val fontFeatures = if (tabularNums) "tnum" else null
    val textStyle = remember(resolvedColor, fontSize, fontWeight, letterSpacing, lineHeight, textAlign, fontFeatures) {
        TextStyle(
            color = resolvedColor,
            fontSize = fontSize,
            fontWeight = fontWeight,
            letterSpacing = letterSpacing,
            lineHeight = lineHeight,
            textAlign = textAlign,
            fontFeatureSettings = fontFeatures,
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

private const val PRESS_RELEASE_HOLD_MS = 90L

private class ShapePressIndicationNode(
    private val interactionSource: InteractionSource,
    private val shape: Shape
) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
    private var isPressed = false
    private var isFocused = false
    private var releaseHoldJob: Job? = null
    private var cachedOutline: Outline? = null
    private var cachedSize: Size = Size.Unspecified
    private var cachedLayoutDirection: LayoutDirection? = null
    private var cachedDensity: Float = Float.NaN
    private var cachedOuterFocusStroke: Stroke? = null
    private var cachedInnerFocusStroke: Stroke? = null
    private var cachedFocusStrokeDensity: Float = Float.NaN

    override fun onAttach() {
        coroutineScope.launch {
            var pressCount = 0
            var focusCount = 0
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        releaseHoldJob?.cancel()
                        releaseHoldJob = null
                        pressCount++
                        if (!isPressed) { isPressed = true; invalidateDraw() }
                    }
                    is PressInteraction.Release -> {
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                        if (pressCount == 0 && isPressed) {
                            releaseHoldJob?.cancel()
                            releaseHoldJob = coroutineScope.launch {
                                delay(PRESS_RELEASE_HOLD_MS)
                                if (pressCount == 0 && isPressed) { isPressed = false; invalidateDraw() }
                            }
                        }
                    }
                    is PressInteraction.Cancel -> {
                        releaseHoldJob?.cancel()
                        releaseHoldJob = null
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                        if (pressCount == 0 && isPressed) { isPressed = false; invalidateDraw() }
                    }
                    is FocusInteraction.Focus -> {
                        focusCount++
                        if (!isFocused) { isFocused = true; invalidateDraw() }
                    }
                    is FocusInteraction.Unfocus -> {
                        focusCount = (focusCount - 1).coerceAtLeast(0)
                        val nowFocused = focusCount > 0
                        if (nowFocused != isFocused) { isFocused = nowFocused; invalidateDraw() }
                    }
                }
            }
        }
    }

    override fun onDetach() {
        releaseHoldJob?.cancel(); releaseHoldJob = null
        isPressed = false; isFocused = false
        cachedOutline = null; cachedSize = Size.Unspecified; cachedLayoutDirection = null
        cachedDensity = Float.NaN; cachedOuterFocusStroke = null; cachedInnerFocusStroke = null; cachedFocusStrokeDensity = Float.NaN
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!isPressed && !isFocused) return
        val outline = if (cachedOutline != null && cachedSize == size && cachedLayoutDirection == layoutDirection && cachedDensity == density) {
            cachedOutline!!
        } else {
            shape.createOutline(size, layoutDirection, this).also {
                cachedOutline = it; cachedSize = size; cachedLayoutDirection = layoutDirection; cachedDensity = density
            }
        }
        val palette = currentValueOf(LocalLacettiPalette)
        if (isPressed) drawOutline(outline = outline, color = if (palette.isNight) PRESS_OVERLAY_NIGHT else PRESS_OVERLAY_DAY)
        if (isFocused) {
            if (cachedOuterFocusStroke == null || cachedInnerFocusStroke == null || cachedFocusStrokeDensity != density) {
                cachedOuterFocusStroke = Stroke(width = 4.dp.toPx())
                cachedInnerFocusStroke = Stroke(width = 2.dp.toPx())
                cachedFocusStrokeDensity = density
            }
            drawOutline(outline = outline, color = FOCUS_RING_OUTER, style = cachedOuterFocusStroke!!)
            drawOutline(outline = outline, color = FOCUS_RING_INNER, style = cachedInnerFocusStroke!!)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
fun Modifier.shapeClickable(
    shape: Shape,
    enabled: Boolean = true,
    role: Role? = Role.Button,
    contentDescription: String? = null,
    selected: Boolean? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
): Modifier {
    val base = if (onLongClick == null) {
        clickable(null, ShapePressIndication(shape), enabled, role = role, onClick = onClick)
    } else {
        combinedClickable(null, ShapePressIndication(shape), enabled, role = role, onLongClick = onLongClick, onClick = onClick)
    }
    return if (contentDescription != null || selected != null) {
        base.semantics {
            if (contentDescription != null) this.contentDescription = contentDescription
            if (selected != null) this.selected = selected
        }
    } else base
}

/**
 * Zero-FBO true 1-second (`900-1000ms`) press-and-hold guard for destructive controls.
 * Drives [DestructiveHoldStateMachine] and captures callbacks via [rememberUpdatedState] so
 * 1 Hz telemetry recompositions never restart `pointerInput` or cancel an active hold.
 */
@Composable
internal fun Modifier.destructiveHoldClickable(
    shape: Shape,
    onShortTap: () -> Unit,
    onHoldConfirmed: () -> Unit,
    holdDurationMs: Long = DESTRUCTIVE_HOLD_DURATION_MS,
    enabled: Boolean = true,
    role: Role? = Role.Button,
    contentDescription: String? = null,
    selected: Boolean? = null,
    interactionSource: MutableInteractionSource? = null,
    drawIndication: Boolean = true
): Modifier {
    val safeHoldMs = holdDurationMs.coerceAtLeast(1L)
    val latestShortTap by rememberUpdatedState(onShortTap)
    val latestHoldConfirmed by rememberUpdatedState(onHoldConfirmed)
    val effectiveInteraction = interactionSource ?: remember { MutableInteractionSource() }
    val pressIndication = remember(shape) { ShapePressIndication(shape) }
    val pressMod = (if (drawIndication) this.indication(effectiveInteraction, pressIndication) else this)
        .focusable(enabled = enabled, interactionSource = effectiveInteraction)
    val pointerMod = if (!enabled) pressMod else pressMod.pointerInput(safeHoldMs, effectiveInteraction) {
        val slopPx = viewConfiguration.touchSlop.coerceAtLeast(16f)
        coroutineScope {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                down.consume()
                val machine = DestructiveHoldStateMachine(safeHoldMs, slopPx)
                machine.onPointerDown(down.uptimeMillis, down.position.x, down.position.y)
                val press = PressInteraction.Press(down.position)
                effectiveInteraction.tryEmit(press)
                var endedNormally = false
                val holdJob = launch {
                    delay(safeHoldMs)
                    if (machine.onTimerTick(down.uptimeMillis + safeHoldMs) == HoldTickOutcome.Triggered) latestHoldConfirmed()
                }
                try {
                    val pointerId = down.id
                    while (true) {
                        val mainCh = awaitPointerEvent(PointerEventPass.Main).changes.firstOrNull { it.id == pointerId }
                        if (mainCh == null || mainCh.isConsumed) { machine.onPointerCancel(); break }
                        val ch = awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == pointerId }
                        val step = dispatchDestructiveHoldPointerStep(
                            machine = machine, pointerPresent = ch != null, pressed = ch?.pressed == true,
                            isConsumed = ch?.isConsumed == true, uptimeMillis = ch?.uptimeMillis ?: 0L,
                            x = ch?.position?.x ?: 0f, y = ch?.position?.y ?: 0f,
                            onShortTap = { latestShortTap() }, onHoldConfirmed = { latestHoldConfirmed() }
                        )
                        if (step == DestructiveHoldLoopAction.END_NORMALLY) { endedNormally = true; ch?.consume(); break }
                        if (step == DestructiveHoldLoopAction.CANCELLED) break
                    }
                } finally {
                    holdJob.cancel()
                    effectiveInteraction.tryEmit(if (endedNormally) PressInteraction.Release(press) else PressInteraction.Cancel(press))
                }
            }
        }
    }
    return pointerMod.semantics(mergeDescendants = true) {
        if (role != null) semanticsRole = role
        if (contentDescription != null) this.contentDescription = contentDescription
        if (selected != null) this.selected = selected
        if (enabled) {
            semanticsOnClick { latestShortTap(); true }
            semanticsOnLongClick { latestHoldConfirmed(); true }
        } else disabled()
    }
}

internal fun resolveHitMinPx(minDp: Dp, densityPxPerDp: Float): Int =
    if (minDp == Dp.Unspecified || !minDp.value.isFinite() || minDp.value <= 0f || !densityPxPerDp.isFinite() || densityPxPerDp <= 0f) 0
    else (minDp.value * densityPxPerDp).roundToInt().coerceAtLeast(0)

internal fun computeTouchHitboxPx(visualW: Int, visualH: Int, minHitW: Int, minHitH: Int): Pair<Int, Int> =
    maxOf(visualW.coerceAtLeast(0), minHitW.coerceAtLeast(0)) to maxOf(visualH.coerceAtLeast(0), minHitH.coerceAtLeast(0))

internal fun computeClampedHitboxPx(
    visualW: Int, visualH: Int, minHitW: Int, minHitH: Int,
    maxHorizontalExpansionPx: Int = Int.MAX_VALUE, maxVerticalExpansionPx: Int = Int.MAX_VALUE
): Pair<Int, Int> {
    val safeW = visualW.coerceAtLeast(0); val safeH = visualH.coerceAtLeast(0)
    val capW = minOf(minHitW.coerceAtLeast(0).toLong(), safeW.toLong() + maxHorizontalExpansionPx.coerceAtLeast(0).toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val capH = minOf(minHitH.coerceAtLeast(0).toLong(), safeH.toLong() + maxVerticalExpansionPx.coerceAtLeast(0).toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return maxOf(safeW, capW) to maxOf(safeH, capH)
}

internal fun resolveThumbButtonContentDescription(label: String, contentDesc: String?): String? =
    contentDesc?.takeIf { it.isNotBlank() } ?: label.takeIf { it.isNotBlank() }

/**
 * Zero-FBO invisible >=44dp touch hit-box wrapper using multi-content [Layout] (safe for 0/1/N
 * content nodes and [Dp.Unspecified]), optional true-1s [longClickHoldMs], and visual-only press highlight.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CompactTouchHitbox(
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    minWidth: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    minHeight: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    enabled: Boolean = true,
    role: Role? = Role.Button,
    contentDescription: String? = null,
    selected: Boolean? = null,
    onLongClick: (() -> Unit)? = null,
    longClickHoldMs: Long = 0L,
    content: @Composable (Modifier) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressIndication = remember(shape) { ShapePressIndication(shape) }
    val hitMod = Modifier.clearAndSetSemantics {}.then(
        if (onLongClick != null && longClickHoldMs > 0L) {
            Modifier.destructiveHoldClickable(
                shape = shape, onShortTap = onClick, onHoldConfirmed = onLongClick,
                holdDurationMs = longClickHoldMs, enabled = enabled, role = role,
                contentDescription = contentDescription, interactionSource = interactionSource,
                drawIndication = false
            )
        } else if (onLongClick == null) {
            Modifier.clickable(interactionSource, indication = null, enabled = enabled, role = role, onClick = onClick)
        } else {
            Modifier.combinedClickable(interactionSource, indication = null, enabled = enabled, role = role, onLongClick = onLongClick, onClick = onClick)
        }
    )
    val a11yMod = modifier.semantics(mergeDescendants = true) {
        if (role != null) this.semanticsRole = role
        if (contentDescription != null) this.contentDescription = contentDescription
        if (selected != null) this.selected = selected
        if (!enabled) disabled()
        semanticsOnClick(label = null) { if (enabled) { onClick(); true } else false }
        if (onLongClick != null) {
            semanticsOnLongClick(label = null) { if (enabled) { onLongClick(); true } else false }
        }
    }
    val visIndMod = if (contentDescription != null) {
        Modifier.indication(interactionSource, pressIndication).clearAndSetSemantics {}
    } else {
        Modifier.indication(interactionSource, pressIndication)
    }
    Layout(
        modifier = a11yMod,
        contents = listOf({ content(visIndMod) }, { Spacer(modifier = hitMod) })
    ) { (visMeasurables, hitMeasurables), constraints ->
        val visPlaceables = visMeasurables.map { it.measure(constraints) }
        val visW = (visPlaceables.maxOfOrNull { it.width } ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
        val visH = (visPlaceables.maxOfOrNull { it.height } ?: 0).coerceIn(constraints.minHeight, constraints.maxHeight)
        val (hitW, hitH) = computeTouchHitboxPx(visW, visH, resolveHitMinPx(minWidth, density), resolveHitMinPx(minHeight, density))
        val hitPlaceable = hitMeasurables.firstOrNull()?.measure(Constraints.fixed(hitW, hitH))
        layout(visW, visH) {
            for (p in visPlaceables) p.placeRelative(0, 0)
            hitPlaceable?.placeRelative(-(hitW - visW) / 2, -(hitH - visH) / 2)
        }
    }
}

/**
 * Pure contrast-preserving vertical sheen stop resolver for primary accent CTAs.
 * Moves strictly AWAY from [LacettiPalette.onAccent] so BOTH stops mathematically maintain
 * or exceed `wcagContrastRatio(palette.accent, palette.onAccent)` across all 360° hues.
 */
internal fun resolveAccentSheenStops(palette: LacettiPalette): Pair<Color, Color> =
    if (palette.onAccent == Color.White) {
        palette.accent to lerp(palette.accent, Color.Black, 0.12f)
    } else {
        lerp(palette.accent, Color.White, 0.10f) to palette.accent
    }

@Composable
internal fun rememberAccentSheenBrush(palette: LacettiPalette = LocalLacettiPalette.current): Brush =
    remember(palette.accent, palette.onAccent) {
        val (top, bottom) = resolveAccentSheenStops(palette)
        Brush.verticalGradient(listOf(top, bottom))
    }

@Composable
internal fun rememberSpecularBorderBrush(palette: LacettiPalette = LocalLacettiPalette.current): Brush =
    remember(palette.cardTopBorder, palette.cardBottomBorder) {
        Brush.verticalGradient(listOf(palette.cardTopBorder, palette.cardBottomBorder))
    }

@Composable
internal fun rememberElevatedKeyBrush(palette: LacettiPalette = LocalLacettiPalette.current): Brush =
    remember(palette.isNight, palette.cardElevated) {
        val top = if (palette.isNight) lerp(palette.cardElevated, Color.White, 0.045f) else Color.White
        val bottom = if (palette.isNight) lerp(palette.cardElevated, Color.Black, 0.08f) else palette.cardElevated
        Brush.verticalGradient(listOf(top, bottom))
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
    paint.shader = LinearGradient(0f, 0f, 0f, h, background.toArgb(), backgroundDeep.toArgb(), Shader.TileMode.CLAMP)
    canvas.drawRect(0f, 0f, w, h, paint)
    val alphaPrimary = if (isNight) 0.24f else 0.16f
    val alphaSecondary = if (isNight) 0.18f else 0.12f
    val c1x = w * 0.18f; val c1y = h * 0.16f; val r1 = w * 0.52f
    paint.shader = RadialGradient(c1x, c1y, r1, accent.copy(alpha = alphaPrimary).toArgb(), accent.copy(alpha = 0f).toArgb(), Shader.TileMode.CLAMP)
    canvas.drawCircle(c1x, c1y, r1, paint)
    val c2x = w * 0.84f; val c2y = h * 0.78f; val r2 = w * 0.48f
    paint.shader = RadialGradient(c2x, c2y, r2, accentSecondary.copy(alpha = alphaSecondary).toArgb(), accentSecondary.copy(alpha = 0f).toArgb(), Shader.TileMode.CLAMP)
    canvas.drawCircle(c2x, c2y, r2, paint)
    bmp.asImageBitmap()
}.getOrNull()

@Composable
fun AuroraBackdrop(modifier: Modifier = Modifier) {
    val palette = LocalLacettiPalette.current
    if (!palette.wallpaperEnabled) {
        val bg = palette.backgroundDeep
        Spacer(modifier = modifier.fillMaxSize().drawWithCache { onDrawBehind { drawRect(bg) } })
        return
    }
    val cachedBitmap = remember(palette.isNight, palette.background, palette.backgroundDeep, palette.accent, palette.accentSecondary) {
        renderAuroraBitmap(palette.isNight, palette.background, palette.backgroundDeep, palette.accent, palette.accentSecondary)
    }
    val fallbackBg = palette.backgroundDeep
    Spacer(
        modifier = modifier.fillMaxSize().drawWithCache {
            val dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1))
            onDrawBehind {
                if (cachedBitmap != null) drawImage(cachedBitmap, dstSize = dstSize, filterQuality = FilterQuality.Low)
                else drawRect(fallbackBg)
            }
        }
    )
}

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
    val surfaceBrush = backgroundBrush ?: remember(palette.cardTopBg, palette.cardBottomBg) {
        Brush.verticalGradient(listOf(palette.cardTopBg, palette.cardBottomBg))
    }
    val borderMod = if (borderColor != null) Modifier.border(1.dp, borderColor, shape)
    else Modifier.border(1.dp, rememberSpecularBorderBrush(palette), shape)
    Box(modifier = modifier.background(surfaceBrush, shape).then(borderMod), content = content)
}

internal fun isValidScrollMaxValue(maxVal: Int): Boolean = maxVal in 1 until Int.MAX_VALUE

/**
 * Reusable zero-FBO scroll affordance overlay for `verticalScroll` containers:
 * guards against unmeasured `ScrollState.maxValue == Int.MAX_VALUE` sentinel (0 recompositions).
 */
@Composable
internal fun ScrollEdgeOverlay(
    scrollState: ScrollState,
    fadeColor: Color,
    indicatorColor: Color,
    modifier: Modifier = Modifier
) {
    Spacer(
        modifier = modifier.drawWithCache {
            val fadeH = 26.dp.toPx().coerceAtMost(size.height * 0.35f)
            val fadeTop = (size.height - fadeH).coerceAtLeast(0f)
            val fadeBrush = Brush.verticalGradient(listOf(Color.Transparent, fadeColor), startY = fadeTop, endY = size.height)
            val barW = 3.dp.toPx()
            val barX = (size.width - barW - 1.dp.toPx()).coerceAtLeast(0f)
            val barPadV = 4.dp.toPx()
            val trackH = (size.height - barPadV * 2f).coerceAtLeast(1f)
            val barRadius = CornerRadius(barW * 0.5f, barW * 0.5f)
            val trackColor = indicatorColor.copy(alpha = 0.16f)
            val thumbColor = indicatorColor.copy(alpha = 0.62f)
            val minThumbH = 22.dp.toPx().coerceAtMost(trackH)
            onDrawBehind {
                val maxVal = scrollState.maxValue
                if (isValidScrollMaxValue(maxVal) && size.height > 8f) {
                    val cur = scrollState.value.coerceIn(0, maxVal)
                    val remaining = (maxVal - cur).toFloat()
                    if (remaining > 1f && fadeH > 1f) {
                        val fadeScale = (remaining / fadeH).coerceIn(0f, 1f)
                        if (fadeScale >= 0.99f) {
                            drawRect(fadeBrush, Offset(0f, fadeTop), Size(size.width, fadeH))
                        } else {
                            scale(scaleX = 1f, scaleY = fadeScale, pivot = Offset(0f, size.height)) {
                                drawRect(fadeBrush, Offset(0f, fadeTop), Size(size.width, fadeH), alpha = fadeScale)
                            }
                        }
                    }
                    drawRoundRect(trackColor, Offset(barX, barPadV), Size(barW, trackH), barRadius)
                    val viewport = scrollState.viewportSize.toFloat().coerceAtLeast(size.height)
                    val thumbH = (trackH * (viewport / (viewport + maxVal.toFloat()))).coerceIn(minThumbH, trackH)
                    val thumbY = barPadV + (trackH - thumbH).coerceAtLeast(0f) * (cur.toFloat() / maxVal.toFloat())
                    drawRoundRect(thumbColor, Offset(barX, thumbY), Size(barW, thumbH), barRadius)
                }
            }
        }
    )
}

@Immutable
internal data class LazyScrollbarMetrics(val visible: Boolean, val thumbFraction: Float, val progress: Float)

internal fun fillLazyScrollbarMetrics(
    totalItemsCount: Int, visibleItemsCount: Int, firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int, firstVisibleItemSizePx: Int, viewportHeightPx: Float,
    sumVisibleItemSizesPx: Int, canScrollForward: Boolean, canScrollBackward: Boolean,
    out: FloatArray, mainAxisItemSpacingPx: Int = 0, beforeContentPaddingPx: Int = 0, afterContentPaddingPx: Int = 0
) {
    if ((!canScrollForward && !canScrollBackward) || totalItemsCount <= 0 || visibleItemsCount <= 0 || !viewportHeightPx.isFinite() || viewportHeightPx <= 8f) {
        out[0] = 0f; out[1] = 1f; out[2] = 0f; return
    }
    val viewportD = viewportHeightPx.toDouble()
    val avgItemD = if (sumVisibleItemSizesPx > 0) sumVisibleItemSizesPx.toDouble() / visibleItemsCount.toDouble() else viewportD / visibleItemsCount.toDouble()
    if (!avgItemD.isFinite() || avgItemD <= 1.0) { out[0] = 0f; out[1] = 1f; out[2] = 0f; return }
    val spacingD = mainAxisItemSpacingPx.coerceAtLeast(0).toDouble()
    val padD = beforeContentPaddingPx.coerceAtLeast(0).toDouble() + afterContentPaddingPx.coerceAtLeast(0).toDouble()
    val rawTotalD = padD + avgItemD * totalItemsCount.toDouble() + spacingD * (totalItemsCount - 1).coerceAtLeast(0).toDouble()
    val estTotalD = if (rawTotalD.isFinite()) maxOf(rawTotalD, viewportD + 1.0) else (viewportD + 1.0)
    val thumbFrac = (viewportD / estTotalD).toFloat().let { if (it.isFinite()) it.coerceIn(0.08f, 1f) else 0.08f }
    val clampedFirstIdx = firstVisibleItemIndex.coerceIn(0, (totalItemsCount - 1).coerceAtLeast(0))
    val itemPitchD = avgItemD + spacingD
    val firstPitchD = (if (firstVisibleItemSizePx > 0) firstVisibleItemSizePx.toDouble() else avgItemD) + spacingD
    val itemOffsetFrac = if (firstPitchD.isFinite() && firstPitchD > 0.0) (firstVisibleItemScrollOffset.coerceAtLeast(0).toDouble() / firstPitchD).coerceIn(0.0, 1.0) else 0.0
    val scrolledD = (clampedFirstIdx.toDouble() + itemOffsetFrac) * itemPitchD
    val maxScrollD = (estTotalD - viewportD).coerceAtLeast(1.0)
    val rawProgress = if (scrolledD.isFinite() && maxScrollD.isFinite() && maxScrollD > 0.0) (scrolledD / maxScrollD).toFloat() else 0f
    val progress = when {
        !canScrollBackward && clampedFirstIdx == 0 && firstVisibleItemScrollOffset <= 0 -> 0f
        !canScrollForward -> 1f
        rawProgress.isFinite() -> rawProgress.coerceIn(0f, 1f)
        else -> 0f
    }
    out[0] = 1f; out[1] = thumbFrac; out[2] = progress
}

internal fun computeLazyScrollbarMetrics(
    totalItemsCount: Int, visibleItemsCount: Int, firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int, firstVisibleItemSizePx: Int, viewportHeightPx: Float,
    sumVisibleItemSizesPx: Int, canScrollForward: Boolean, canScrollBackward: Boolean,
    mainAxisItemSpacingPx: Int = 0, beforeContentPaddingPx: Int = 0, afterContentPaddingPx: Int = 0
): LazyScrollbarMetrics {
    val buf = FloatArray(3)
    fillLazyScrollbarMetrics(
        totalItemsCount, visibleItemsCount, firstVisibleItemIndex, firstVisibleItemScrollOffset,
        firstVisibleItemSizePx, viewportHeightPx, sumVisibleItemSizesPx, canScrollForward, canScrollBackward,
        buf, mainAxisItemSpacingPx, beforeContentPaddingPx, afterContentPaddingPx
    )
    return LazyScrollbarMetrics(visible = buf[0] > 0.5f, thumbFraction = buf[1], progress = buf[2])
}

/**
 * Reusable zero-FBO scroll affordance overlay for `LazyColumn` containers (`WidgetsBuilderTab`, etc.).
 */
@Composable
internal fun LazyListScrollEdgeOverlay(
    listState: LazyListState,
    fadeColor: Color,
    indicatorColor: Color,
    modifier: Modifier = Modifier
) {
    Spacer(
        modifier = modifier.drawWithCache {
            val fadeH = 24.dp.toPx().coerceAtMost(size.height * 0.35f)
            val fadeTop = (size.height - fadeH).coerceAtLeast(0f)
            val fadeBrush = Brush.verticalGradient(listOf(Color.Transparent, fadeColor), startY = fadeTop, endY = size.height)
            val barW = 3.dp.toPx()
            val barX = (size.width - barW - 1.dp.toPx()).coerceAtLeast(0f)
            val barPadV = 4.dp.toPx()
            val trackH = (size.height - barPadV * 2f).coerceAtLeast(1f)
            val barRadius = CornerRadius(barW * 0.5f, barW * 0.5f)
            val trackColor = indicatorColor.copy(alpha = 0.16f)
            val thumbColor = indicatorColor.copy(alpha = 0.62f)
            val minThumbH = 22.dp.toPx().coerceAtMost(trackH)
            val metricsBuf = FloatArray(3)
            onDrawBehind {
                val info = listState.layoutInfo
                val visible = info.visibleItemsInfo
                val canFwd = listState.canScrollForward
                val canBack = listState.canScrollBackward
                if ((canFwd || canBack) && visible.isNotEmpty() && size.height > 8f) {
                    var sumVisiblePx = 0
                    for (i in 0 until visible.size) sumVisiblePx += visible[i].size
                    fillLazyScrollbarMetrics(
                        totalItemsCount = info.totalItemsCount, visibleItemsCount = visible.size,
                        firstVisibleItemIndex = listState.firstVisibleItemIndex,
                        firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                        firstVisibleItemSizePx = visible[0].size, viewportHeightPx = size.height,
                        sumVisibleItemSizesPx = sumVisiblePx, canScrollForward = canFwd, canScrollBackward = canBack,
                        out = metricsBuf, mainAxisItemSpacingPx = info.mainAxisItemSpacing,
                        beforeContentPaddingPx = info.beforeContentPadding, afterContentPaddingPx = info.afterContentPadding
                    )
                    if (metricsBuf[0] > 0.5f) {
                        if (canFwd) drawRect(fadeBrush, Offset(0f, fadeTop), Size(size.width, fadeH))
                        drawRoundRect(trackColor, Offset(barX, barPadV), Size(barW, trackH), barRadius)
                        val thumbH = (trackH * metricsBuf[1]).coerceIn(minThumbH, trackH)
                        val thumbY = barPadV + (trackH - thumbH) * metricsBuf[2]
                        drawRoundRect(thumbColor, Offset(barX, thumbY), Size(barW, thumbH), barRadius)
                    }
                }
            }
        }
    )
}

/**
 * Large thumb-friendly automotive text action button with horizontal sibling-gap hitbox capping
 * and deduplicated accessibility semantics (`contentDesc ?: label`).
 */
@Composable
fun LargeThumbButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    sizeDp: Dp = 56.dp,
    primary: Boolean = false,
    fontSizeSp: Int = 20,
    contentDesc: String? = null,
    tabularNums: Boolean = false,
    siblingGap: Dp = 4.dp,
    maxHitWidthDp: Dp = Dp.Unspecified
) {
    val palette = LocalLacettiPalette.current
    val shape = if (sizeDp <= 40.dp) THUMB_BUTTON_SHAPE_COMPACT else THUMB_BUTTON_SHAPE_STANDARD
    val fg = if (primary) palette.onAccent else palette.textHero
    val bgMod = if (primary) Modifier.background(rememberAccentSheenBrush(palette), shape) else Modifier.background(rememberElevatedKeyBrush(palette), shape)
    val borderMod = if (primary) Modifier.border(1.dp, palette.accent, shape) else Modifier.border(1.dp, palette.interactiveControlBorder, shape)
    val effectiveDesc = resolveThumbButtonContentDescription(label, contentDesc)
    if (sizeDp < CockpitMetrics.COMPACT_TOUCH_MIN_DP) {
        val hitMinW = minOf(CockpitMetrics.COMPACT_TOUCH_MIN_DP, sizeDp + siblingGap.coerceAtLeast(0.dp), if (maxHitWidthDp != Dp.Unspecified) maxHitWidthDp.coerceAtLeast(0.dp) else CockpitMetrics.COMPACT_TOUCH_MIN_DP)
        CompactTouchHitbox(
            shape = shape, onClick = onClick, modifier = modifier,
            minWidth = hitMinW, minHeight = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
            role = Role.Button, contentDescription = effectiveDesc
        ) { indMod ->
            Box(modifier = Modifier.size(sizeDp).then(bgMod).then(borderMod).then(indMod).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                LacettiText(label, color = fg, fontSize = fontSizeSp.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, tabularNums = tabularNums)
            }
        }
    } else {
        Box(
            modifier = modifier.size(sizeDp).then(bgMod).then(borderMod).shapeClickable(shape, role = Role.Button, contentDescription = effectiveDesc) { onClick() },
            contentAlignment = Alignment.Center
        ) {
            LacettiText(label, modifier = Modifier.clearAndSetSemantics {}, color = fg, fontSize = fontSizeSp.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, tabularNums = tabularNums)
        }
    }
}

/**
 * Large thumb-friendly automotive vector-icon action button with horizontal sibling-gap hitbox capping.
 */
@Composable
fun LargeThumbIconButton(
    icon: CockpitIcon,
    contentDesc: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    sizeDp: Dp = 56.dp,
    iconSize: Dp = 20.dp,
    primary: Boolean = false,
    siblingGap: Dp = 4.dp,
    maxHitWidthDp: Dp = Dp.Unspecified
) {
    val palette = LocalLacettiPalette.current
    val shape = if (sizeDp <= 40.dp) THUMB_BUTTON_SHAPE_COMPACT else THUMB_BUTTON_SHAPE_STANDARD
    val fg = if (primary) palette.onAccent else palette.textHero
    val bgMod = if (primary) Modifier.background(rememberAccentSheenBrush(palette), shape) else Modifier.background(rememberElevatedKeyBrush(palette), shape)
    val borderMod = if (primary) Modifier.border(1.dp, palette.accent, shape) else Modifier.border(1.dp, palette.interactiveControlBorder, shape)
    if (sizeDp < CockpitMetrics.COMPACT_TOUCH_MIN_DP) {
        val hitMinW = minOf(CockpitMetrics.COMPACT_TOUCH_MIN_DP, sizeDp + siblingGap.coerceAtLeast(0.dp), if (maxHitWidthDp != Dp.Unspecified) maxHitWidthDp.coerceAtLeast(0.dp) else CockpitMetrics.COMPACT_TOUCH_MIN_DP)
        CompactTouchHitbox(
            shape = shape, onClick = onClick, modifier = modifier,
            minWidth = hitMinW, minHeight = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
            role = Role.Button, contentDescription = contentDesc
        ) { indMod ->
            Box(modifier = Modifier.size(sizeDp).then(bgMod).then(borderMod).then(indMod).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                CockpitVectorIcon(icon = icon, tint = fg, size = iconSize)
            }
        }
    } else {
        Box(
            modifier = modifier.size(sizeDp).then(bgMod).then(borderMod).shapeClickable(shape, role = Role.Button, contentDescription = contentDesc) { onClick() },
            contentAlignment = Alignment.Center
        ) {
            CockpitVectorIcon(icon = icon, tint = fg, size = iconSize)
        }
    }
}
