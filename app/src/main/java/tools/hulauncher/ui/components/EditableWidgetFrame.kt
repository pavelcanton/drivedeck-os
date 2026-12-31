package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette

private val EDIT_CARD_SHAPE_22 = RoundedCornerShape(22.dp)
private val EDIT_ULTRA_SLIM_SHAPE = RoundedCornerShape(20.5.dp)
private val EDIT_SPLIT_PILL_SHAPE = RoundedCornerShape(10.dp)
private val EDIT_HEADER_SHAPE = RoundedCornerShape(
    topStart = 20.5.dp,
    topEnd = 20.5.dp,
    bottomStart = 12.dp,
    bottomEnd = 12.dp
)
private val EDIT_CHIP_SHAPE = RoundedCornerShape(8.dp)
internal val NIGHT_EDIT_DANGER_BG = Color(0xFF2A0E14)

internal enum class EditBarLayout {
    ULTRA_SLIM,
    SPLIT_TOP_BOTTOM,
    COMPACT_HEADER,
    HEADER_WITH_TITLE
}

@Immutable
internal data class EditBarMetrics(
    val layout: EditBarLayout,
    val hideHitWidthDp: Float,
    val hideHitHeightDp: Float,
    val moveHitWidthDp: Float,
    val moveHitHeightDp: Float,
    val extraHitWidthDp: Float,
    val extraHitHeightDp: Float,
    val extraAvailableWidthDp: Float,
    val hideOverlapsMove: Boolean,
    val hideOverlapsExtra: Boolean,
    val extraOverlapsMove: Boolean,
    val moveChipsOverlap: Boolean,
    val verticalGapDp: Float = 0f,
    val chipWidthDp: Float = 28f,
    val chipGapDp: Float = 3f,
    val hPadDp: Float = 8f,
    val extraChipsOverlap: Boolean = false,
    val extraGapDp: Float = 4f,
    val hideChipWidthDp: Float = chipWidthDp,
    val headerHeightDp: Float = 40f
)

internal fun resolveEditBarLayout(widthDp: Float, heightDp: Float): EditBarLayout =
    resolveEditBarLayout(widthDp, heightDp, hasExtras = false, hasTwoExtras = false)

internal fun resolveEditBarLayout(
    widthDp: Float,
    heightDp: Float,
    hasExtras: Boolean,
    hasTwoExtras: Boolean = false
): EditBarLayout {
    val minUltraSlimW = when {
        hasExtras && hasTwoExtras -> 230f
        hasExtras -> 186f
        else -> 132f
    }
    return when {
        heightDp < 46f -> EditBarLayout.ULTRA_SLIM
        heightDp < 68f && widthDp >= minUltraSlimW -> EditBarLayout.ULTRA_SLIM
        widthDp < 142f || (heightDp < 68f && hasExtras) -> EditBarLayout.SPLIT_TOP_BOTTOM
        widthDp < 218f -> EditBarLayout.COMPACT_HEADER
        else -> EditBarLayout.HEADER_WITH_TITLE
    }
}

internal fun computeEditBarMetrics(
    widthDp: Float,
    heightDp: Float,
    hasExtras: Boolean,
    hasTwoExtras: Boolean = false
): EditBarMetrics {
    val safeW = if (widthDp.isFinite() && widthDp > 0f) widthDp else 240f
    val safeH = if (heightDp.isFinite() && heightDp > 0f) heightDp else 120f
    val target = CockpitMetrics.COMPACT_TOUCH_MIN_DP.value
    val layout = resolveEditBarLayout(safeW, safeH, hasExtras, hasTwoExtras)
    fun clampAxis(visual: Float, gap: Float): Float = maxOf(visual, minOf(target, visual + gap.coerceAtLeast(0f)))
    fun overhangsOverlap(visA: Float, hitA: Float, visB: Float, hitB: Float, gap: Float): Boolean {
        if (gap < -0.01f) return true
        val overA = ((hitA - visA) * 0.5f).coerceAtLeast(0f)
        val overB = ((hitB - visB) * 0.5f).coerceAtLeast(0f)
        return overA + overB > gap + 0.01f
    }

    return when (layout) {
        EditBarLayout.ULTRA_SLIM -> {
            val minUltraSlimW = when {
                hasExtras && hasTwoExtras -> 230f
                hasExtras -> 186f
                else -> 132f
            }
            val compactUltra = safeW < minUltraSlimW
            val hPad = if (compactUltra) 2f else if (safeW < 150f) 4f else 8f
            val chipGap = if (compactUltra) 2f else 3f
            val sideGap = if (compactUltra) 2f else 4f
            val extraGap = if (compactUltra) 2f else 4f
            val innerW = safeW - 3f - hPad * 2f
            val chipW = if (!compactUltra) {
                28f
            } else {
                val units = if (!hasExtras) 4f else if (hasTwoExtras) 6f else 5f
                val fixedGaps = 2f * chipGap + (if (hasExtras) 2f * sideGap else sideGap) + (if (hasTwoExtras) extraGap else 0f)
                minOf(28f, ((innerW - fixedGaps) / units).coerceAtLeast(12f))
            }
            val moveGroupW = chipW * 3f + chipGap * 2f
            val rawFreeMidW = innerW - chipW - moveGroupW
            val rawExtraAvailW = if (hasExtras) rawFreeMidW - sideGap * 2f else 0f
            val extraAvailW = rawExtraAvailW.coerceAtLeast(0f)
            val rawSideGap = if (hasExtras) minOf(sideGap, rawFreeMidW * 0.5f) else rawFreeMidW
            val hideHitW = clampAxis(chipW, rawSideGap)
            val moveHitW = clampAxis(chipW, minOf(chipGap, rawSideGap))
            val extraChipW = if (hasTwoExtras) ((extraAvailW - extraGap) * 0.5f).coerceAtLeast(0f) else extraAvailW
            val minExtraVisW = if (hasExtras) minOf(20f, extraChipW) else 0f
            val extraGapH = if (hasTwoExtras) minOf(extraGap, rawSideGap) else rawSideGap
            val extraHitW = if (hasExtras) minOf(target, clampAxis(minExtraVisW, extraGapH)) else 0f
            val hitH = target
            EditBarMetrics(
                layout = layout,
                hideHitWidthDp = hideHitW, hideHitHeightDp = hitH,
                moveHitWidthDp = moveHitW, moveHitHeightDp = hitH,
                extraHitWidthDp = extraHitW, extraHitHeightDp = hitH,
                extraAvailableWidthDp = extraAvailW,
                hideOverlapsMove = !hasExtras && overhangsOverlap(chipW, hideHitW, chipW, moveHitW, rawFreeMidW),
                hideOverlapsExtra = hasExtras && (rawExtraAvailW < -0.01f || overhangsOverlap(chipW, hideHitW, minExtraVisW, extraHitW, rawSideGap)),
                extraOverlapsMove = hasExtras && (rawExtraAvailW < -0.01f || overhangsOverlap(minExtraVisW, extraHitW, chipW, moveHitW, rawSideGap)),
                moveChipsOverlap = overhangsOverlap(chipW, moveHitW, chipW, moveHitW, chipGap),
                verticalGapDp = safeH,
                chipWidthDp = chipW,
                chipGapDp = chipGap,
                hPadDp = hPad,
                extraChipsOverlap = hasExtras && hasTwoExtras && overhangsOverlap(minExtraVisW, extraHitW, minExtraVisW, extraHitW, extraGap),
                extraGapDp = extraGap
            )
        }
        EditBarLayout.SPLIT_TOP_BOTTOM -> {
            val tightH = safeH < 68f
            val pillMargin = if (tightH) 1f else if (safeH < 72f || safeW < 120f) 2f else 5f
            val innerVPad = if (tightH) 1f else 2f
            val hideH = if (tightH) 20f else 26f
            val moveH = if (tightH) 20f else 25f
            val extraH = if (tightH) 20f else 25f
            val hideW = 26f; val moveW = 24f; val moveGap = 2f
            val centerExtras = hasExtras && safeH >= 108f
            val topBottomY = pillMargin + innerVPad * 2f + hideH
            val botTopY = safeH - (pillMargin + innerVPad * 2f + moveH)
            val rawVGap = if (centerExtras) {
                val centerTopY = (safeH - (extraH + innerVPad * 2f)) * 0.5f
                val centerBotY = (safeH + (extraH + innerVPad * 2f)) * 0.5f
                minOf(centerTopY - topBottomY, botTopY - centerBotY)
            } else {
                botTopY - topBottomY
            }
            val topPillOuterW = pillMargin + hideW + 4f
            val rawExtraAvailW = if (centerExtras) {
                safeW - pillMargin * 2f - 6f
            } else {
                safeW - topPillOuterW - (pillMargin + 6f) - 4f
            }
            val extraAvailW = rawExtraAvailW.coerceAtLeast(0f)
            val rawTopRowGapH = if (hasExtras && !centerExtras) {
                safeW - topPillOuterW - (pillMargin + 6f + extraAvailW)
            } else {
                safeW
            }
            val hideHitW = clampAxis(hideW, rawTopRowGapH)
            val hideHitH = clampAxis(hideH, rawVGap)
            val moveHitW = clampAxis(moveW, moveGap)
            val moveHitH = clampAxis(moveH, rawVGap)
            val extraGap = if (extraAvailW < 48f) 2f else 4f
            val extraChipMaxW = if (hasTwoExtras) ((extraAvailW - extraGap) * 0.5f).coerceAtLeast(0f) else extraAvailW
            val minExtraVisW = if (hasExtras) minOf(20f, extraChipMaxW) else 0f
            val extraGapH = if (hasTwoExtras) minOf(extraGap, rawTopRowGapH) else rawTopRowGapH
            val extraHitW = if (hasExtras) minOf(target, clampAxis(minExtraVisW, extraGapH)) else 0f
            val extraHitH = clampAxis(extraH, rawVGap)
            EditBarMetrics(
                layout = layout,
                hideHitWidthDp = hideHitW, hideHitHeightDp = hideHitH,
                moveHitWidthDp = moveHitW, moveHitHeightDp = moveHitH,
                extraHitWidthDp = extraHitW, extraHitHeightDp = extraHitH,
                extraAvailableWidthDp = extraAvailW,
                hideOverlapsMove = overhangsOverlap(hideH, hideHitH, moveH, moveHitH, botTopY - topBottomY),
                hideOverlapsExtra = hasExtras && if (centerExtras) {
                    overhangsOverlap(hideH, hideHitH, extraH, extraHitH, rawVGap)
                } else {
                    rawExtraAvailW < -0.01f || overhangsOverlap(hideW, hideHitW, minExtraVisW, extraHitW, rawTopRowGapH)
                },
                extraOverlapsMove = hasExtras && overhangsOverlap(extraH, extraHitH, moveH, moveHitH, rawVGap),
                moveChipsOverlap = overhangsOverlap(moveW, moveHitW, moveW, moveHitW, moveGap),
                verticalGapDp = rawVGap,
                extraChipsOverlap = hasExtras && hasTwoExtras && overhangsOverlap(minExtraVisW, extraHitW, minExtraVisW, extraHitW, extraGap),
                extraGapDp = extraGap
            )
        }
        EditBarLayout.COMPACT_HEADER, EditBarLayout.HEADER_WITH_TITLE -> {
            val isFull = layout == EditBarLayout.HEADER_WITH_TITLE
            val shortCard = safeH < 160f
            val tightVertical = hasExtras && safeH < 78f
            val tightTitle = isFull && safeW < 250f
            val chipW = if (isFull) 38f else 28f
            val hideChipW = if (tightTitle) 32f else chipW
            val chipH = if (tightVertical) 22f else if (shortCard) 24f else if (isFull) 36f else 28f
            val headerPad = if (tightVertical) 1f else 1.5f
            val headerH = when {
                tightVertical -> 28f
                shortCard && safeH >= 110f -> 36f
                shortCard -> 32f
                safeH >= 200f -> 66f
                else -> 56f
            }
            val chipGap = if (isFull) 6f else 4f
            val extraH = if (tightVertical) 24f else if (shortCard) 26f else 30f
            val extraOuterBottom = if (tightVertical) 2f + 4f + extraH else 6f + 6f + extraH
            val rawVGap = if (hasExtras) safeH - (headerPad + headerH) - extraOuterBottom else safeH
            val hPad = if (tightTitle) 4f else 6f
            val innerW = (safeW - headerPad * 2f - hPad * 2f).coerceAtLeast(0f)
            val freeHeaderW = (innerW - hideChipW - chipW * 3f - chipGap * 2f).coerceAtLeast(0f)
            val hideHitW = clampAxis(hideChipW, freeHeaderW)
            val hideHitH = clampAxis(chipH, rawVGap)
            val moveHitW = clampAxis(chipW, chipGap)
            val moveHitH = clampAxis(chipH, rawVGap)
            val extraAvailW = (safeW - 20f).coerceAtLeast(0f)
            val extraGap = if (extraAvailW < 48f) 2f else 4f
            val minExtraVisW = if (hasTwoExtras) 20f else if (!isFull) 24f else 28f
            val extraHitW = if (hasExtras) minOf(target, clampAxis(minExtraVisW, if (hasTwoExtras) extraGap else extraAvailW)) else 0f
            val extraHitH = clampAxis(extraH, rawVGap)
            EditBarMetrics(
                layout = layout,
                hideHitWidthDp = hideHitW, hideHitHeightDp = hideHitH,
                moveHitWidthDp = moveHitW, moveHitHeightDp = moveHitH,
                extraHitWidthDp = extraHitW, extraHitHeightDp = extraHitH,
                extraAvailableWidthDp = extraAvailW,
                hideOverlapsMove = overhangsOverlap(hideChipW, hideHitW, chipW, moveHitW, freeHeaderW),
                hideOverlapsExtra = hasExtras && overhangsOverlap(chipH, hideHitH, extraH, extraHitH, rawVGap),
                extraOverlapsMove = hasExtras && overhangsOverlap(extraH, extraHitH, chipH, moveHitH, rawVGap),
                moveChipsOverlap = overhangsOverlap(chipW, moveHitW, chipW, moveHitW, chipGap),
                verticalGapDp = rawVGap,
                chipWidthDp = chipW,
                chipGapDp = chipGap,
                hPadDp = hPad,
                extraChipsOverlap = hasExtras && hasTwoExtras && overhangsOverlap(minExtraVisW, extraHitW, minExtraVisW, extraHitW, extraGap),
                extraGapDp = extraGap,
                hideChipWidthDp = hideChipW,
                headerHeightDp = headerH
            )
        }
    }
}

/**
 * Wrapper that overlays ergonomic Edit Mode controls (S/M/L resize, move, hide)
 * onto any modular widget card when layout editing is enabled:
 * - Zero overhead (`Box`) when `editMode == false`.
 * - Translucent touch-shield veil dims underlying widget chrome and blocks accidental app launches/swipes.
 * - Full-width 100% opaque top Edit Header Strip cleanly masks underlying card headers so zero
 *   chopped letters bleed through.
 * - Hide (`✕`) is permanently anchored at far-left and `[◀] [S/M/L] [▶]` at far-right (or split top/bottom
 *   below 142dp width), so cycling `S -> M -> L` never shifts `✕` under the driver's finger and narrow
 *   7..10-widget layouts never suffer control collisions.
 */
@OptIn(ExperimentalComposeUiApi::class)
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
    extraActionIcon: CockpitIcon? = null,
    onExtraAction: (() -> Unit)? = null,
    extraDangerLabel: String? = null,
    onExtraDanger: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val contentOcclusionMod = if (editMode) {
        Modifier.focusProperties { canFocus = false; enter = { FocusRequester.Cancel } }.clearAndSetSemantics { invisibleToUser() }
    } else Modifier
    // Stable Box root + persistent child Box keeps content() identity intact across Edit Mode toggles
    // (never tears down NativeMapView or AppWidgetHostView) while suppressing underlying focus/a11y in editMode.
    Box(modifier = modifier) {
        Box(modifier = Modifier.matchParentSize().then(contentOcclusionMod)) {
            content()
        }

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
                extraActionIcon = extraActionIcon,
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
    extraActionIcon: CockpitIcon? = null,
    onExtraAction: (() -> Unit)? = null,
    extraDangerLabel: String? = null,
    onExtraDanger: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val shieldColor = if (palette.isNight) Color(0xA6050A12) else Color(0x9AD8E3F2)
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
    val hasTwoExtras = hasExtraAction && hasExtraDanger

    BoxWithConstraints(modifier = modifier) {
        val cardWidth = maxWidth
        val cardHeight = maxHeight
        val metrics = computeEditBarMetrics(cardWidth.value, cardHeight.value, hasExtras, hasTwoExtras)
        val layoutTier = metrics.layout

        // Touch-shield veil: consume ALL pointer events (taps, drags, pinches) to prevent
        // accidental map panning / app widget interaction under the edit overlay
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(shieldColor, EDIT_CARD_SHAPE_22)
                .border(1.5.dp, palette.accent.copy(alpha = 0.85f), EDIT_CARD_SHAPE_22)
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
                val hPad = metrics.hPadDp.dp
                val chipW = metrics.chipWidthDp.dp
                val chipGap = metrics.chipGapDp.dp
                Row(
                    modifier = Modifier
                        .matchParentSize()
                        .padding(1.5.dp)
                        .background(barBg, EDIT_ULTRA_SLIM_SHAPE)
                        .padding(horizontal = hPad),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MiniEditChip(
                        "", "Убрать виджет", danger = true, icon = CockpitIcon.CLOSE,
                        chipWidth = chipW, chipHeight = 26.dp,
                        hitMinWidth = metrics.hideHitWidthDp.dp, hitMinHeight = metrics.hideHitHeightDp.dp,
                        onClick = onHide
                    )
                    if (hasExtras && metrics.extraAvailableWidthDp >= 12f) {
                        Box(Modifier.weight(1f).padding(horizontal = if (metrics.hPadDp <= 2f) 2.dp else 4.dp), contentAlignment = Alignment.Center) {
                            EditExtraActionChips(
                                extraActionLabel, extraActionIcon, onExtraAction, extraDangerLabel, onExtraDanger,
                                26.dp, cardWidth < 220.dp, metrics.extraHitWidthDp.dp, metrics.extraHitHeightDp.dp,
                                maxWidth = metrics.extraAvailableWidthDp.dp,
                                chipGap = metrics.extraGapDp.dp
                            )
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
                        chipWidth = chipW, chipHeight = 26.dp, chipGap = chipGap,
                        hitMinWidth = metrics.moveHitWidthDp.dp, hitMinHeight = metrics.moveHitHeightDp.dp,
                        onMovePrev = onMovePrev, onCycleSize = onCycleSize, onMoveNext = onMoveNext
                    )
                }
            }
            EditBarLayout.SPLIT_TOP_BOTTOM -> {
                val tightHeight = cardHeight < 68.dp
                val pillMargin = if (tightHeight) 1.dp else if (cardHeight < 72.dp || cardWidth < 120.dp) 2.dp else 5.dp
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
                    MiniEditChip(
                        "", "Убрать виджет", danger = true, icon = CockpitIcon.CLOSE,
                        chipWidth = 26.dp, chipHeight = hideChipH,
                        hitMinWidth = metrics.hideHitWidthDp.dp, hitMinHeight = metrics.hideHitHeightDp.dp,
                        onClick = onHide
                    )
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
                        hitMinWidth = metrics.moveHitWidthDp.dp, hitMinHeight = metrics.moveHitHeightDp.dp,
                        onMovePrev = onMovePrev, onCycleSize = onCycleSize, onMoveNext = onMoveNext
                    )
                }
                if (hasExtras && metrics.extraAvailableWidthDp >= 12f) {
                    Box(
                        modifier = Modifier
                            .align(if (cardHeight >= 108.dp) Alignment.Center else Alignment.TopEnd)
                            .padding(pillMargin)
                            .background(barBg, EDIT_SPLIT_PILL_SHAPE)
                            .border(1.dp, barBorder, EDIT_SPLIT_PILL_SHAPE)
                            .padding(horizontal = 3.dp, vertical = innerVPad)
                    ) {
                        EditExtraActionChips(
                            extraActionLabel, extraActionIcon, onExtraAction, extraDangerLabel, onExtraDanger,
                            chipHeight = if (tightHeight) 20.dp else 25.dp, compact = true,
                            hitMinWidth = metrics.extraHitWidthDp.dp, hitMinHeight = metrics.extraHitHeightDp.dp,
                            maxWidth = metrics.extraAvailableWidthDp.dp,
                            chipGap = metrics.extraGapDp.dp
                        )
                    }
                }
            }
            EditBarLayout.COMPACT_HEADER, EditBarLayout.HEADER_WITH_TITLE -> {
                val isFullHeader = layoutTier == EditBarLayout.HEADER_WITH_TITLE
                val showTitle = isFullHeader && title.isNotBlank()
                val shortCard = cardHeight < 160.dp
                val tightVertical = hasExtras && cardHeight < 78.dp
                val tightTitleWidth = isFullHeader && cardWidth < 250.dp
                val chipW = metrics.chipWidthDp.dp
                val hideChipW = metrics.hideChipWidthDp.dp
                val chipH = if (tightVertical) 22.dp else if (shortCard) 24.dp else if (isFullHeader) 36.dp else 28.dp
                val headerPad = if (tightVertical) 1.dp else 1.5.dp
                val headerH = metrics.headerHeightDp.dp
                val chipGap = metrics.chipGapDp.dp
                val hPad = metrics.hPadDp.dp
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(headerPad)
                        .height(headerH)
                        .background(barBg, EDIT_HEADER_SHAPE)
                        .border(1.dp, barBorder, EDIT_HEADER_SHAPE)
                        .padding(horizontal = hPad),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MiniEditChip(
                        "", "Убрать виджет", danger = true, icon = CockpitIcon.CLOSE,
                        chipWidth = hideChipW, chipHeight = chipH,
                        hitMinWidth = metrics.hideHitWidthDp.dp, hitMinHeight = metrics.hideHitHeightDp.dp,
                        onClick = onHide
                    )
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
                        hitMinWidth = metrics.moveHitWidthDp.dp, hitMinHeight = metrics.moveHitHeightDp.dp,
                        onMovePrev = onMovePrev, onCycleSize = onCycleSize, onMoveNext = onMoveNext
                    )
                }
                if (hasExtras && metrics.extraAvailableWidthDp >= 12f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(horizontal = if (tightVertical) 4.dp else 6.dp, vertical = if (tightVertical) 2.dp else 6.dp)
                            .background(barBg, EDIT_SPLIT_PILL_SHAPE)
                            .border(1.dp, barBorder, EDIT_SPLIT_PILL_SHAPE)
                            .padding(horizontal = 4.dp, vertical = if (tightVertical) 2.dp else 3.dp)
                    ) {
                        EditExtraActionChips(
                            extraActionLabel, extraActionIcon, onExtraAction, extraDangerLabel, onExtraDanger,
                            chipHeight = if (tightVertical) 24.dp else if (shortCard) 26.dp else 30.dp, compact = !isFullHeader,
                            hitMinWidth = metrics.extraHitWidthDp.dp, hitMinHeight = metrics.extraHitHeightDp.dp,
                            maxWidth = metrics.extraAvailableWidthDp.dp,
                            chipGap = metrics.extraGapDp.dp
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
    actionIcon: CockpitIcon?,
    onAction: (() -> Unit)?,
    dangerLabel: String?,
    onDanger: (() -> Unit)?,
    chipHeight: Dp,
    compact: Boolean,
    hitMinWidth: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    hitMinHeight: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    maxWidth: Dp = Dp.Unspecified,
    chipGap: Dp = Dp.Unspecified
) {
    val hPad = if (compact) 4.dp else 9.dp
    val fontSp = if (compact) 10.5.sp else 11.sp
    val hasAction = !actionLabel.isNullOrBlank() && onAction != null
    val hasDanger = !dangerLabel.isNullOrBlank() && onDanger != null
    val hasBoth = hasAction && hasDanger
    val gap = if (chipGap != Dp.Unspecified) chipGap else if (maxWidth != Dp.Unspecified && maxWidth < 48.dp) 2.dp else 4.dp
    val perChipMaxW = if (maxWidth != Dp.Unspecified) {
        if (hasBoth) ((maxWidth - gap) / 2f).coerceAtLeast(0.dp) else maxWidth.coerceAtLeast(0.dp)
    } else Dp.Unspecified
    val rowMod = if (maxWidth != Dp.Unspecified) Modifier.widthIn(max = maxWidth) else Modifier
    Row(modifier = rowMod, horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
        if (hasAction) {
            val iconOnly = (compact && actionIcon != null) || (perChipMaxW != Dp.Unspecified && perChipMaxW < 42.dp && actionIcon != null)
            EditActionPill(
                label = if (iconOnly) "" else actionLabel!!,
                danger = false,
                chipHeight = chipHeight,
                hPad = hPad,
                fontSp = fontSp,
                icon = actionIcon,
                hitMinWidth = hitMinWidth,
                hitMinHeight = hitMinHeight,
                onClick = onAction!!,
                contentDesc = actionLabel!!,
                maxWidth = perChipMaxW
            )
        }
        if (hasDanger) {
            EditActionPill(
                dangerLabel!!, danger = true, chipHeight = chipHeight, hPad = hPad, fontSp = fontSp,
                hitMinWidth = hitMinWidth, hitMinHeight = hitMinHeight, onClick = onDanger!!,
                contentDesc = dangerLabel, maxWidth = perChipMaxW
            )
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
    icon: CockpitIcon? = null,
    hitMinWidth: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    hitMinHeight: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    onClick: () -> Unit,
    contentDesc: String = label,
    maxWidth: Dp = Dp.Unspecified
) {
    val palette = LocalLacettiPalette.current
    val bg = when {
        danger -> if (palette.isNight) NIGHT_EDIT_DANGER_BG else Color(0xFFFDE4E7)
        else -> if (palette.isNight) Color(0xFF1A2538) else Color(0xFFE7EFF9)
    }
    val fg = when {
        danger -> if (palette.isNight) palette.danger else Color(0xFFB91C1C)
        else -> palette.textPrimary
    }
    val borderCol = if (danger) fg else palette.interactiveControlBorder
    val boundMod = if (maxWidth != Dp.Unspecified) Modifier.widthIn(max = maxWidth) else Modifier
    CompactTouchHitbox(
        shape = EDIT_CHIP_SHAPE,
        minWidth = hitMinWidth,
        minHeight = hitMinHeight,
        role = Role.Button,
        contentDescription = contentDesc,
        onClick = onClick
    ) { indMod ->
        Row(
            modifier = Modifier
                .then(boundMod)
                .height(chipHeight)
                .background(bg, EDIT_CHIP_SHAPE)
                .border(1.dp, borderCol, EDIT_CHIP_SHAPE)
                .then(indMod)
                .padding(horizontal = hPad)
                .clearAndSetSemantics {},
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                CockpitVectorIcon(icon = icon, tint = fg, size = 12.dp, strokeWidth = 1.7.dp)
            }
            if (label.isNotEmpty()) {
                LacettiText(label, color = fg, fontSize = fontSp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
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
    hitMinWidth: Dp,
    hitMinHeight: Dp,
    onMovePrev: () -> Unit,
    onCycleSize: () -> Unit,
    onMoveNext: () -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(chipGap), verticalAlignment = Alignment.CenterVertically) {
        MiniEditChip(prevGlyph, prevDesc, chipWidth = chipWidth, chipHeight = chipHeight, hitMinWidth = hitMinWidth, hitMinHeight = hitMinHeight, onClick = onMovePrev)
        MiniEditChip(sizeLabel, sizeDesc, highlighted = true, chipWidth = chipWidth, chipHeight = chipHeight, hitMinWidth = hitMinWidth, hitMinHeight = hitMinHeight, onClick = onCycleSize)
        MiniEditChip(nextGlyph, nextDesc, chipWidth = chipWidth, chipHeight = chipHeight, hitMinWidth = hitMinWidth, hitMinHeight = hitMinHeight, onClick = onMoveNext)
    }
}

@Composable
private fun MiniEditChip(
    label: String,
    contentDesc: String,
    highlighted: Boolean = false,
    danger: Boolean = false,
    icon: CockpitIcon? = null,
    chipWidth: Dp = 28.dp,
    chipHeight: Dp = 26.dp,
    hitMinWidth: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    hitMinHeight: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val bg = when {
        danger -> if (palette.isNight) NIGHT_EDIT_DANGER_BG else Color(0xFFFDE4E7)
        highlighted -> palette.accent
        else -> if (palette.isNight) Color(0xFF1A2538) else Color(0xFFE7EFF9)
    }
    val fg = when {
        danger -> if (palette.isNight) palette.danger else Color(0xFFB91C1C)
        highlighted -> palette.onAccent
        else -> palette.textPrimary
    }
    CompactTouchHitbox(
        shape = EDIT_CHIP_SHAPE,
        minWidth = hitMinWidth,
        minHeight = hitMinHeight,
        role = Role.Button,
        contentDescription = contentDesc,
        onClick = onClick
    ) { indMod ->
        Box(
            modifier = Modifier
                .size(width = chipWidth, height = chipHeight)
                .background(bg, EDIT_CHIP_SHAPE)
                .then(indMod)
                .clearAndSetSemantics {},
            contentAlignment = Alignment.Center
        ) {
            if (icon != null) {
                CockpitVectorIcon(icon = icon, tint = fg, size = 12.dp, strokeWidth = 2.dp)
            } else {
                LacettiText(
                    text = label,
                    color = fg,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
