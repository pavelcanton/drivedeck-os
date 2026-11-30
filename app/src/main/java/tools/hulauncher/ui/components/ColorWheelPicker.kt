package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.highContrastOnColor
import tools.hulauncher.ui.theme.hsvColor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

internal const val SWATCH_MATCH_TOLERANCE_DEG = 5f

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
    if (!x.isFinite() || !y.isFinite() || !centerX.isFinite() || !centerY.isFinite()) return null
    val dx = (x - centerX).toDouble()
    val dy = (y - centerY).toDouble()
    val minR = deadzoneRadiusPx.coerceAtLeast(0f).toDouble()
    if (hypot(dx, dy) < minR) return null
    val angle = Math.toDegrees(atan2(dy, dx))
    val norm = ((angle + 360.0) % 360.0).toFloat()
    return if (norm >= 360f || norm == 0f) 0f else norm
}

/**
 * Interactive 360° RGB Hue Ring + quick swatches for accent color and text tinting.
 * Caches the rainbow sweep shader via [Modifier.drawWithCache], rejects center deadzone taps,
 * and commits to [onHueSelected] ONLY on normal pointer-up (reverting cleanly on gesture cancel).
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
    val isDraggingRef = remember { AtomicBoolean(false) }
    val previewHueState = remember { mutableFloatStateOf(normalizedSelectedHue) }
    val isNight = palette.isNight
    val geom = remember(wheelSize) { computeColorWheelGeometry(wheelSize.value) }
    val deadzonePx = with(LocalDensity.current) { resolveWheelDeadzoneDp(wheelSize.value).dp.toPx() }

    LaunchedEffect(normalizedSelectedHue) {
        if (!isDraggingRef.get()) {
            previewHueState.floatValue = normalizedSelectedHue
        }
    }

    val sweepColors = remember(isNight) {
        val sat = if (isNight) 0.86f else 0.84f
        val value = if (isNight) 0.96f else 0.76f
        listOf(
            hsvColor(0f, sat, value),
            hsvColor(60f, sat, value),
            hsvColor(120f, sat, value),
            hsvColor(180f, sat, value),
            hsvColor(240f, sat, value),
            hsvColor(300f, sat, value),
            hsvColor(360f, sat, value)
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
            Spacer(
                modifier = Modifier
                    .size(wheelSize)
                    .semantics {
                        contentDescription = "Цветовой круг 360 градусов, выбран оттенок ${normalizedSelectedHue.toInt()}°"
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
                            val startHue = previewHueState.floatValue
                            var lastHue = quantizeHueDegrees(initialHue)
                            var lastEmittedHue = quantizeHueDegrees(startHue)
                            var completed = false
                            isDraggingRef.set(true)
                            previewHueState.floatValue = lastHue
                            if (latestOnHueCommitted != null && lastHue != lastEmittedHue) {
                                lastEmittedHue = lastHue
                                latestOnHueSelected(lastHue)
                            }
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
                                        val nextHue = quantizeHueDegrees(rawHue)
                                        if (nextHue != lastHue) {
                                            lastHue = nextHue
                                            previewHueState.floatValue = nextHue
                                            if (latestOnHueCommitted != null && nextHue != lastEmittedHue) {
                                                lastEmittedHue = nextHue
                                                latestOnHueSelected(nextHue)
                                            }
                                        }
                                    }
                                }
                            } finally {
                                isDraggingRef.set(false)
                                val commitCb = latestOnHueCommitted
                                if (completed) {
                                    val finalHue = quantizeHueDegrees(lastHue)
                                    latestOnHueSelected(finalHue)
                                    commitCb?.invoke(finalHue)
                                } else {
                                    previewHueState.floatValue = startHue
                                    if (commitCb != null) {
                                        latestOnHueSelected(normalizeHueDegrees(startHue))
                                    }
                                }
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
                        val ringBrush = Brush.sweepGradient(sweepColors, center = center)
                        val orbRadius = (radius - ringWidth * 0.68f).coerceAtLeast(1f)
                        val thumbOuterR = (ringWidth * 0.50f).coerceIn(7.5.dp.toPx(), 11.dp.toPx())
                        val thumbHaloR = thumbOuterR + 1.5.dp.toPx()
                        val thumbInnerR = (thumbOuterR * 0.62f).coerceAtLeast(4.dp.toPx())
                        val thumbHaloColor = Color.Black.copy(alpha = 0.42f)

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
                previewHueState.floatValue = hue
                latestOnHueSelected(hue)
                latestOnHueCommitted?.invoke(hue)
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
                                    color = if (isSelected) palette.textHero else palette.cardBorder,
                                    shape = CircleShape
                                )
                        )
                    }
                }
            }
        }
    }
}
