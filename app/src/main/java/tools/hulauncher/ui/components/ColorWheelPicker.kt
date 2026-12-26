package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.highContrastOnColor
import tools.hulauncher.ui.theme.hsvColor
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

internal const val SWATCH_MATCH_TOLERANCE_DEG = 5f
internal const val WHEEL_KEY_STEP_DEG = 15f
private val WHEEL_FOCUS_RING_OUTER = Color(0xFF030509)
private val WHEEL_FOCUS_RING_INNER = Color(0xFFDCE8F8)

internal fun stepWheelHueByDegrees(currentHue: Float, deltaDeg: Float): Float =
    quantizeHueDegrees(normalizeHueDegrees(currentHue) + deltaDeg)

private val AUTOMOTIVE_HUE_SWATCHES = listOf(
    205f, // Ice Cyan (DriveDeck default)
    218f, // Electric Blue
    154f, // Emerald
    40f,  // Amber Gold
    352f, // Sport Crimson
    274f, // Violet Neon
    18f,  // Sunset Coral
    180f  // Aqua Mint
)
private val AUTOMOTIVE_HUE_SWATCHES_COMPACT = AUTOMOTIVE_HUE_SWATCHES.chunked(4)
private val AUTOMOTIVE_HUE_SWATCHES_SINGLE = listOf(AUTOMOTIVE_HUE_SWATCHES)

@Immutable
internal data class ColorWheelGeometry(
    val radiusDp: Float,
    val ringWidthDp: Float,
    val orbRadiusDp: Float
)

internal fun normalizeHueDegrees(hue: Float): Float {
    if (!hue.isFinite()) return 205f
    var norm = hue % 360f
    if (norm < 0f) norm += 360f
    return if (norm >= 360f || norm == 0f) 0f else norm
}

/** Quantizes a hue angle to 1° integer steps (`0..359`) so 60 Hz drags rebuild theme palettes only when degree changes. */
internal fun quantizeHueDegrees(hue: Float): Float =
    normalizeHueDegrees(normalizeHueDegrees(hue).roundToInt().toFloat())

internal fun computeColorWheelGeometry(wheelSizeDp: Float): ColorWheelGeometry {
    val safeSize = if (wheelSizeDp.isFinite()) wheelSizeDp.coerceAtLeast(24f) else 152f
    val ringWidthDp = (safeSize * 0.145f).coerceIn(12f, 22f)
    val radiusDp = ((safeSize - ringWidthDp) * 0.5f).coerceAtLeast(1f)
    val orbRadiusDp = (radiusDp - ringWidthDp * 0.68f).coerceAtLeast(1f)
    return ColorWheelGeometry(radiusDp = radiusDp, ringWidthDp = ringWidthDp, orbRadiusDp = orbRadiusDp)
}

internal fun resolveWheelDeadzoneDp(wheelSizeDp: Float): Float {
    val geom = computeColorWheelGeometry(wheelSizeDp)
    return maxOf(CockpitMetrics.WHEEL_DEADZONE_DP.value, geom.orbRadiusDp * 0.85f)
}

internal fun resolveWheelPreviewColor(hue: Float, isNight: Boolean): Color {
    val safeHue = normalizeHueDegrees(hue)
    return if (isNight) hsvColor(safeHue, 0.78f, 0.96f) else hsvColor(safeHue, 0.84f, 0.72f)
}

internal fun isHueSwatchSelected(selectedHue: Float, swatchHue: Float): Boolean {
    val normSelected = normalizeHueDegrees(selectedHue)
    val normSwatch = normalizeHueDegrees(swatchHue)
    val rawDiff = abs(normSelected - normSwatch)
    val angularDist = minOf(rawDiff, 360f - rawDiff)
    return angularDist < SWATCH_MATCH_TOLERANCE_DEG
}

/**
 * Pure angle resolver for [ColorWheelPicker]: rejects taps inside the center deadzone
 * (`hypot(dx, dy) < deadzoneRadiusPx`) so touching the center preview orb never snaps to `0°` red.
 */
internal fun resolveWheelAngleHue(
    x: Float,
    y: Float,
    centerX: Float,
    centerY: Float,
    deadzoneRadiusPx: Float
): Float? {
    if (!x.isFinite() || !y.isFinite() || !centerX.isFinite() || !centerY.isFinite() || !deadzoneRadiusPx.isFinite()) return null
    val dx = (x - centerX).toDouble()
    val dy = (y - centerY).toDouble()
    val minR = deadzoneRadiusPx.coerceAtLeast(0f).toDouble()
    if (hypot(dx, dy) < minR) return null
    val angle = Math.toDegrees(atan2(dy, dx))
    val norm = ((angle + 360.0) % 360.0).toFloat()
    return if (norm >= 360f || norm == 0f) 0f else norm
}

@Immutable
internal data class DragEndOutcome(
    val previewHue: Float,
    val emitSelected: Float?,
    val emitCommitted: Float?
)

/**
 * Pure-JVM drag/cancel/external-sync/dispose coordinator for [ColorWheelPicker].
 * Prevents cancelled drags from reverting over concurrent swatch/external hue updates and
 * guarantees mid-drag disposals never fire late commits.
 */
internal class ColorWheelInteractionState(initialHue: Float) {
    private var externalHue: Float = normalizeHueDegrees(initialHue)
    private var externalRevision: Long = 0L
    var previewHue: Float = externalHue
        private set
    var isDragging: Boolean = false
        private set
    private var dragStartRevision: Long = 0L
    private var dragLastHue: Float = externalHue
    private var dragEmittedLivePreview: Boolean = false
    private val pendingLiveEchoes = ArrayDeque<Float>()

    fun onExternalHueChanged(hue: Float): Float {
        val norm = normalizeHueDegrees(hue)
        val echoIdx = pendingLiveEchoes.indexOfFirst { it == norm }
        if (echoIdx >= 0) {
            repeat(echoIdx + 1) { pendingLiveEchoes.removeFirst() }
            if (!isDragging) previewHue = externalHue
            return previewHue
        }
        pendingLiveEchoes.clear()
        if (norm != externalHue) {
            externalHue = norm
            externalRevision++
        }
        if (!isDragging) {
            previewHue = externalHue
        }
        return previewHue
    }

    fun onSwatchSelected(hue: Float): Float {
        val norm = normalizeHueDegrees(hue)
        pendingLiveEchoes.clear()
        externalHue = norm
        externalRevision++
        previewHue = norm
        return norm
    }

    fun onDragStart(rawHue: Float, hasCommitCallback: Boolean): Float? {
        val qHue = quantizeHueDegrees(rawHue)
        isDragging = true
        dragStartRevision = externalRevision
        dragLastHue = qHue
        previewHue = qHue
        pendingLiveEchoes.clear()
        val startQuantized = quantizeHueDegrees(externalHue)
        return if (hasCommitCallback && qHue != startQuantized) {
            dragEmittedLivePreview = true
            pendingLiveEchoes.addLast(qHue)
            qHue
        } else {
            dragEmittedLivePreview = false
            null
        }
    }

    fun onDragMove(rawHue: Float, hasCommitCallback: Boolean): Float? {
        if (!isDragging) return null
        val nextHue = quantizeHueDegrees(rawHue)
        if (nextHue == dragLastHue) return null
        dragLastHue = nextHue
        previewHue = nextHue
        return if (hasCommitCallback) {
            dragEmittedLivePreview = true
            pendingLiveEchoes.addLast(nextHue)
            nextHue
        } else {
            null
        }
    }

    fun onDragEnd(completed: Boolean, disposed: Boolean, hasCommitCallback: Boolean): DragEndOutcome {
        if (!isDragging) return DragEndOutcome(previewHue, null, null)
        isDragging = false
        val hadLiveEmit = dragEmittedLivePreview
        dragEmittedLivePreview = false
        pendingLiveEchoes.clear()
        if (completed && !disposed) {
            val finalHue = quantizeHueDegrees(dragLastHue)
            externalHue = finalHue
            externalRevision++
            previewHue = finalHue
            return DragEndOutcome(
                previewHue = finalHue,
                emitSelected = finalHue,
                emitCommitted = if (hasCommitCallback) finalHue else null
            )
        }
        // Cancelled or disposed mid-drag: sync preview cleanly to latest external/swatch hue, never commit
        val targetHue = externalHue
        previewHue = targetHue
        val syncSelected = if (!disposed && hadLiveEmit) targetHue else null
        return DragEndOutcome(previewHue = targetHue, emitSelected = syncSelected, emitCommitted = null)
    }
}

/**
 * Interactive 360° RGB Hue Ring + quick swatches for accent color and text tinting.
 * Caches the rainbow sweep shader via [Modifier.drawWithCache], rejects center deadzone taps,
 * and commits to [onHueSelected] ONLY on normal pointer-up (syncing cleanly on cancel/dispose).
 */
@Composable
fun ColorWheelPicker(
    selectedHue: Float,
    onHueSelected: (Float) -> Unit,
    modifier: Modifier = Modifier,
    wheelSize: Dp = 152.dp,
    compactSwatches: Boolean = false,
    onHueCommitted: ((Float) -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val normalizedSelectedHue = normalizeHueDegrees(selectedHue)
    val latestOnHueSelected by rememberUpdatedState(onHueSelected)
    val latestOnHueCommitted by rememberUpdatedState(onHueCommitted)
    val interaction = remember { ColorWheelInteractionState(normalizedSelectedHue) }
    val previewHueState = remember { mutableFloatStateOf(normalizedSelectedHue) }
    val isNight = palette.isNight
    val geom = remember(wheelSize) { computeColorWheelGeometry(wheelSize.value) }
    val deadzonePx = with(LocalDensity.current) { resolveWheelDeadzoneDp(wheelSize.value).dp.toPx() }

    LaunchedEffect(normalizedSelectedHue) {
        previewHueState.floatValue = interaction.onExternalHueChanged(normalizedSelectedHue)
    }

    val sweepColorStops = remember(isNight) {
        val sat = if (isNight) 0.86f else 0.84f
        val value = if (isNight) 0.96f else 0.76f
        val c0 = hsvColor(0f, sat, value)
        arrayOf(
            0f to c0,
            (1f / 6f) to hsvColor(60f, sat, value),
            (2f / 6f) to hsvColor(120f, sat, value),
            (3f / 6f) to hsvColor(180f, sat, value),
            (4f / 6f) to hsvColor(240f, sat, value),
            (5f / 6f) to hsvColor(300f, sat, value),
            1f to c0
        )
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.size(wheelSize),
            contentAlignment = Alignment.Center
        ) {
            val wheelInteraction = remember { MutableInteractionSource() }
            val wheelFocusedFlag = wheelInteraction.collectIsFocusedAsState()
            val commitHueStep: (Float) -> Unit = { targetHue ->
                val norm = interaction.onSwatchSelected(targetHue)
                previewHueState.floatValue = norm
                latestOnHueSelected(norm)
                latestOnHueCommitted?.invoke(norm)
            }
            Spacer(
                modifier = Modifier
                    .size(wheelSize)
                    .focusable(interactionSource = wheelInteraction)
                    .onPreviewKeyEvent { keyEvent ->
                        if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (keyEvent.key) {
                            Key.DirectionLeft -> {
                                commitHueStep(stepWheelHueByDegrees(previewHueState.floatValue, -WHEEL_KEY_STEP_DEG))
                                true
                            }
                            Key.DirectionRight -> {
                                commitHueStep(stepWheelHueByDegrees(previewHueState.floatValue, WHEEL_KEY_STEP_DEG))
                                true
                            }
                            else -> false
                        }
                    }
                    .semantics {
                        contentDescription = "Цветовой круг 360 градусов, стрелки влево и вправо меняют оттенок"
                        stateDescription = "${normalizedSelectedHue.toInt()}°"
                        progressBarRangeInfo = ProgressBarRangeInfo(normalizedSelectedHue, 0f..359f, 24)
                        setProgress { value ->
                            commitHueStep(quantizeHueDegrees(value))
                            true
                        }
                    }
                    .pointerInput(deadzonePx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val cx = size.width / 2f
                            val cy = size.height / 2f
                            val initialHue = resolveWheelAngleHue(
                                x = down.position.x,
                                y = down.position.y,
                                centerX = cx,
                                centerY = cy,
                                deadzoneRadiusPx = deadzonePx
                            ) ?: return@awaitEachGesture
                            down.consume()
                            val hasCommit = latestOnHueCommitted != null
                            var completed = false
                            var disposed = false
                            interaction.onDragStart(initialHue, hasCommit)?.let { latestOnHueSelected(it) }
                            previewHueState.floatValue = interaction.previewHue
                            try {
                                val pointerId = down.id
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                    if (!change.pressed) {
                                        completed = !change.isConsumed
                                        if (completed) change.consume()
                                        break
                                    }
                                    change.consume()
                                    resolveWheelAngleHue(
                                        x = change.position.x,
                                        y = change.position.y,
                                        centerX = cx,
                                        centerY = cy,
                                        deadzoneRadiusPx = deadzonePx
                                    )?.let { rawHue ->
                                        val liveEmit = interaction.onDragMove(rawHue, latestOnHueCommitted != null)
                                        previewHueState.floatValue = interaction.previewHue
                                        if (liveEmit != null) latestOnHueSelected(liveEmit)
                                    }
                                }
                            } catch (ce: CancellationException) {
                                disposed = true
                                throw ce
                            } finally {
                                val commitCb = latestOnHueCommitted
                                val outcome = interaction.onDragEnd(completed, disposed, commitCb != null)
                                previewHueState.floatValue = outcome.previewHue
                                outcome.emitSelected?.let { latestOnHueSelected(it) }
                                outcome.emitCommitted?.let { commitCb?.invoke(it) }
                            }
                        }
                    }
                    .drawWithCache {
                        val ringWidth = geom.ringWidthDp.dp.toPx()
                        val radius = ((size.minDimension - ringWidth) * 0.5f).coerceAtLeast(1f)
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val ringStroke = Stroke(width = ringWidth)
                        val rimStroke = Stroke(width = 1.dp.toPx().coerceAtLeast(1f))
                        val rimColor = if (isNight) Color.White.copy(alpha = 0.22f) else Color(0xFF0E1B33).copy(alpha = 0.24f)
                        val outerRimR = radius + ringWidth * 0.5f
                        val innerRimR = (radius - ringWidth * 0.5f).coerceAtLeast(1f)
                        val ringBrush = Brush.sweepGradient(*sweepColorStops, center = center)
                        val orbRadius = (radius - ringWidth * 0.68f).coerceAtLeast(1f)
                        val thumbOuterR = (ringWidth * 0.50f).coerceIn(7.5.dp.toPx(), 11.dp.toPx())
                        val thumbHaloR = thumbOuterR + 1.5.dp.toPx()
                        val thumbInnerR = (thumbOuterR * 0.62f).coerceAtLeast(4.dp.toPx())
                        val thumbHaloColor = Color.Black.copy(alpha = 0.42f)
                        val focusOuterStroke = Stroke(width = 4.dp.toPx())
                        val focusInnerStroke = Stroke(width = 2.dp.toPx())
                        val focusRingR = (outerRimR + 1.dp.toPx()).coerceAtMost(size.minDimension * 0.5f - 2.dp.toPx()).coerceAtLeast(1f)

                        onDrawBehind {
                            val hue = normalizeHueDegrees(previewHueState.floatValue)
                            val previewCol = resolveWheelPreviewColor(hue, isNight)
                            drawCircle(
                                brush = ringBrush,
                                radius = radius,
                                center = center,
                                style = ringStroke
                            )
                            drawCircle(color = rimColor, radius = outerRimR, center = center, style = rimStroke)
                            drawCircle(color = rimColor, radius = innerRimR, center = center, style = rimStroke)
                            if (wheelFocusedFlag.value) {
                                drawCircle(color = WHEEL_FOCUS_RING_OUTER, radius = focusRingR, center = center, style = focusOuterStroke)
                                drawCircle(color = WHEEL_FOCUS_RING_INNER, radius = focusRingR, center = center, style = focusInnerStroke)
                            }

                            drawCircle(
                                color = previewCol,
                                radius = orbRadius,
                                center = center
                            )

                            val thumbZeroCenter = Offset(center.x + radius, center.y)
                            rotate(degrees = hue, pivot = center) {
                                drawCircle(
                                    color = thumbHaloColor,
                                    radius = thumbHaloR,
                                    center = thumbZeroCenter
                                )
                                drawCircle(
                                    color = Color.White,
                                    radius = thumbOuterR,
                                    center = thumbZeroCenter
                                )
                                drawCircle(
                                    color = previewCol,
                                    radius = thumbInnerR,
                                    center = thumbZeroCenter
                                )
                            }
                        }
                    }
            )

            HueDegreeLabel(
                previewHueState = previewHueState,
                isNight = isNight,
                compact = wheelSize < 120.dp
            )
        }

        Spacer(Modifier.height(if (compactSwatches) 4.dp else 8.dp))

        HueSwatchesRow(
            selectedHue = normalizedSelectedHue,
            compactSwatches = compactSwatches,
            onSelectSwatch = { hue ->
                val norm = interaction.onSwatchSelected(hue)
                previewHueState.floatValue = norm
                latestOnHueSelected(norm)
                latestOnHueCommitted?.invoke(norm)
            }
        )
    }
}

@Composable
private fun HueDegreeLabel(
    previewHueState: FloatState,
    isNight: Boolean,
    compact: Boolean
) {
    val hueInt by remember(previewHueState) {
        derivedStateOf { normalizeHueDegrees(previewHueState.floatValue).toInt() }
    }
    val previewColor = resolveWheelPreviewColor(hueInt.toFloat(), isNight)
    LacettiText(
        text = "${hueInt}°",
        color = highContrastOnColor(previewColor),
        fontSize = if (compact) 12.5.sp else 15.sp,
        fontWeight = FontWeight.ExtraBold,
        tabularNums = true
    )
}

@Composable
private fun HueSwatchesRow(
    selectedHue: Float,
    compactSwatches: Boolean,
    onSelectSwatch: (Float) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val hitSize = CockpitMetrics.HEADER_CHIP_MIN_DP
    val dotSize = if (compactSwatches) 28.dp else 32.dp
    val rows = if (compactSwatches) AUTOMOTIVE_HUE_SWATCHES_COMPACT else AUTOMOTIVE_HUE_SWATCHES_SINGLE
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        for (rowHues in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)
            ) {
                for (hue in rowHues) {
                    val isSelected = isHueSwatchSelected(selectedHue, hue)
                    Box(
                        modifier = Modifier
                            .size(hitSize)
                            .shapeClickable(
                                shape = CircleShape,
                                role = Role.RadioButton,
                                contentDescription = "Выбрать оттенок ${hue.toInt()}°",
                                selected = isSelected
                            ) { onSelectSwatch(hue) },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(dotSize)
                                .background(resolveWheelPreviewColor(hue, palette.isNight), CircleShape)
                                .border(
                                    width = if (isSelected) 2.5.dp else 1.dp,
                                    color = if (isSelected) palette.textHero else palette.interactiveControlBorder,
                                    shape = CircleShape
                                )
                        )
                    }
                }
            }
        }
    }
}
