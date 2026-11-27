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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.highContrastOnColor
import tools.hulauncher.ui.theme.hsvColor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

private val AUTOMOTIVE_HUE_SWATCHES = listOf(
    198f, // Ice Cyan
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

/**
 * Interactive 360° RGB Hue Ring + quick swatches for accent color and text tinting.
 * Caches the rainbow sweep shader via [Modifier.drawWithCache] and keeps live drag hue in UI preview
 * state, committing to [onHueSelected] only on pointer-up/cancel so dragging never queues 60 Hz
 * SharedPreferences disk writes (`QueuedWork` ANR protection).
 */
@Composable
fun ColorWheelPicker(
    selectedHue: Float,
    onHueSelected: (Float) -> Unit,
    modifier: Modifier = Modifier,
    wheelSize: Dp = 152.dp,
    compactSwatches: Boolean = false
) {
    val latestOnHueSelected by rememberUpdatedState(onHueSelected)
    val isDraggingRef = remember { AtomicBoolean(false) }
    val previewHueState = remember { mutableFloatStateOf(selectedHue) }

    // Only sync from external selectedHue changes (never key on isDragging, which would cause
    // a 1-frame snap-back flicker to the old hue on pointer-up before PrefsStore emits).
    LaunchedEffect(selectedHue) {
        if (!isDraggingRef.get()) {
            previewHueState.floatValue = selectedHue
        }
    }

    val sweepColors = remember {
        listOf(
            hsvColor(0f, 0.9f, 1f),
            hsvColor(60f, 0.9f, 1f),
            hsvColor(120f, 0.9f, 1f),
            hsvColor(180f, 0.9f, 1f),
            hsvColor(240f, 0.9f, 1f),
            hsvColor(300f, 0.9f, 1f),
            hsvColor(360f, 0.9f, 1f)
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
                    .pointerInput(Unit) {
                        // Unified pointer gesture consumes down/move immediately so parent verticalScroll
                        // in CustomizerSheet never steals vertical wheel drags.
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            val cx = size.width / 2f
                            val cy = size.height / 2f
                            fun computeHue(pos: Offset): Float {
                                val angle = Math.toDegrees(atan2((pos.y - cy).toDouble(), (pos.x - cx).toDouble()))
                                return ((angle + 360.0) % 360.0).toFloat()
                            }
                            isDraggingRef.set(true)
                            var lastHue = computeHue(down.position)
                            previewHueState.floatValue = lastHue
                            try {
                                val pointerId = down.id
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        break
                                    }
                                    change.consume()
                                    lastHue = computeHue(change.position)
                                    previewHueState.floatValue = lastHue
                                }
                            } finally {
                                isDraggingRef.set(false)
                                latestOnHueSelected(lastHue)
                            }
                        }
                    }
                    .drawWithCache {
                        val ringWidth = 22.dp.toPx()
                        val radius = (size.minDimension - ringWidth) / 2f
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val ringStroke = Stroke(width = ringWidth)
                        val ringBrush = Brush.sweepGradient(sweepColors, center = center)
                        val orbRadius = (radius - ringWidth * 0.82f).coerceAtLeast(1f)
                        val thumbOuterR = 11.dp.toPx()
                        val thumbInnerR = 7.dp.toPx()

                        onDrawBehind {
                            val hue = previewHueState.floatValue
                            drawCircle(
                                brush = ringBrush,
                                radius = radius,
                                center = center,
                                style = ringStroke
                            )

                            // Center live color preview orb
                            drawCircle(
                                color = hsvColor(hue, 0.85f, 0.96f),
                                radius = orbRadius,
                                center = center
                            )

                            // Thumb marker on the hue ring
                            val rad = hue * (PI / 180.0)
                            val thumbX = center.x + (radius * cos(rad)).toFloat()
                            val thumbY = center.y + (radius * sin(rad)).toFloat()
                            val thumbCenter = Offset(thumbX, thumbY)
                            drawCircle(
                                color = Color.White,
                                radius = thumbOuterR,
                                center = thumbCenter
                            )
                            drawCircle(
                                color = hsvColor(hue, 0.9f, 0.95f),
                                radius = thumbInnerR,
                                center = thumbCenter
                            )
                        }
                    }
            )

            HueDegreeLabel(previewHueState = previewHueState)
        }

        Spacer(Modifier.height(if (compactSwatches) 4.dp else 8.dp))

        // Quick preset swatches isolated from 60 Hz wheel drags (updates on commit/tap)
        HueSwatchesRow(
            selectedHue = selectedHue,
            compactSwatches = compactSwatches,
            onSelectSwatch = { hue ->
                previewHueState.floatValue = hue
                latestOnHueSelected(hue)
            }
        )
    }
}

@Composable
private fun HueDegreeLabel(previewHueState: FloatState) {
    val hueInt by remember(previewHueState) {
        derivedStateOf { previewHueState.floatValue.toInt() }
    }
    val previewColor = hsvColor(hueInt.toFloat(), 0.85f, 0.96f)
    LacettiText(
        text = "${hueInt}°",
        color = highContrastOnColor(previewColor),
        fontSize = 15.sp,
        fontWeight = FontWeight.ExtraBold
    )
}

@Composable
private fun HueSwatchesRow(
    selectedHue: Float,
    compactSwatches: Boolean,
    onSelectSwatch: (Float) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val normSelected = ((selectedHue % 360f) + 360f) % 360f
    val dotSize = if (compactSwatches) 30.dp else 32.dp
    val rows = if (compactSwatches) AUTOMOTIVE_HUE_SWATCHES_COMPACT else AUTOMOTIVE_HUE_SWATCHES_SINGLE
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        for (rowHues in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
            ) {
                for (hue in rowHues) {
                    val rawDiff = abs(normSelected - hue)
                    val angularDist = minOf(rawDiff, 360f - rawDiff)
                    val isSelected = angularDist < 10f
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .shapeClickable(CircleShape) { onSelectSwatch(hue) },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(dotSize)
                                .background(hsvColor(hue, 0.85f, 0.95f), CircleShape)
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
