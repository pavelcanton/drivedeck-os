package tools.hulauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.service.RadioState
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.PI
import kotlin.math.sin

private val RADIO_SHAPE_10 = RoundedCornerShape(10.dp)
private val RADIO_SHAPE_9 = RoundedCornerShape(9.dp)
private val RADIO_SHAPE_8 = RoundedCornerShape(8.dp)
private const val RADIO_WAVE_FRAME_MS = 83L // ~12 FPS throttled wave (5x lighter than 60 FPS InfiniteTransition)
private const val WAVE_LUT_SIZE = 64
private val WAVE_SIN_LUT = FloatArray(WAVE_LUT_SIZE) { i ->
    ((sin(i * (2.0 * PI / WAVE_LUT_SIZE)) + 1.0) * 0.5).toFloat()
}
private const val PRESET_SAVED_FLASH_MS = 1_400L

@Immutable
internal data class RadioCardTier(
    val compact: Boolean = false,
    val tightCompact: Boolean = false,
    val veryCompact: Boolean = false,
    val ultraCompact: Boolean = false,
    val microCompact: Boolean = false,
    val narrow: Boolean = false,
    val ultraNarrow: Boolean = false,
    val microNarrow: Boolean = false
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): RadioCardTier = RadioCardTier(
            compact = hDp < 168f,
            tightCompact = hDp < 158f,
            veryCompact = hDp < 150f,
            ultraCompact = hDp < 110f,
            microCompact = hDp < 80f,
            narrow = wDp < 275f,
            ultraNarrow = wDp < 210f,
            microNarrow = wDp < 140f
        )

        fun seedForSize(size: WidgetSize?): RadioCardTier = when (size) {
            WidgetSize.S -> RadioCardTier(compact = true, tightCompact = true, narrow = true, ultraNarrow = true)
            WidgetSize.M -> RadioCardTier(compact = true)
            WidgetSize.L, null -> RadioCardTier()
        }
    }
}

@Stable
data class RadioActions(
    val onStepDown: () -> Unit,
    val onStepUp: () -> Unit,
    val onSeekDown: () -> Unit,
    val onSeekUp: () -> Unit,
    val onPresetSelect: (Int) -> Unit,
    val onPresetSave: (Int) -> Unit,
    val onTogglePlay: () -> Unit,
    val onOpenRadioApp: () -> Unit
)

/**
 * Adaptive large-button FM Radio widget with low-FPS throttled wave visualization,
 * hardware Play/Mute toggle, outlined tonal FM preset chips distinct from elevated transport keys,
 * tabular numerals, and micro-height/micro-width stress-layout tiers.
 */
@Composable
fun BigRadioCard(
    radio: RadioState,
    actions: RadioActions,
    modifier: Modifier = Modifier,
    customLabels: Map<Int, String> = emptyMap(),
    initialSize: WidgetSize? = null
) {
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    var tier by remember { mutableStateOf(RadioCardTier.seedForSize(initialSize)) }
    var savedSlotIndex by remember { mutableIntStateOf(-1) }
    var savedFeedbackToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(savedFeedbackToken) {
        if (savedFeedbackToken > 0) {
            delay(PRESET_SAVED_FLASH_MS)
            savedSlotIndex = -1
        }
    }

    GlassCard(
        modifier = modifier.onSizeChanged { sz ->
            if (sz.width > 0 && sz.height > 0) {
                val next = RadioCardTier.fromDp(sz.width / density, sz.height / density)
                if (next != tier) tier = next
            }
        }
    ) {
        val pad = when {
            tier.microCompact -> 4.dp
            tier.ultraCompact -> 6.dp
            tier.veryCompact -> 5.dp
            tier.tightCompact || tier.narrow -> 8.dp
            tier.compact -> 10.dp
            else -> 14.dp
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            RadioHeaderRow(
                radio = radio,
                customLabels = customLabels,
                tier = tier,
                savedSlotIndex = savedSlotIndex,
                onTogglePlay = actions.onTogglePlay,
                onOpenRadioApp = actions.onOpenRadioApp
            )
            if (!tier.ultraCompact) {
                RadioPresetRow(
                    presetsTenths = radio.presetsTenths,
                    activeFreqTenths = radio.freqTenths,
                    customLabels = customLabels,
                    savedSlotIndex = savedSlotIndex,
                    tier = tier,
                    onPresetSelect = actions.onPresetSelect,
                    onPresetSave = { idx ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        actions.onPresetSave(idx)
                        savedSlotIndex = idx
                        savedFeedbackToken++
                    }
                )
                if (!tier.veryCompact) {
                    Spacer(Modifier.height(6.dp))
                }
            }
            RadioTransportRow(
                tier = tier,
                onSeekDown = actions.onSeekDown,
                onStepDown = actions.onStepDown,
                onStepUp = actions.onStepUp,
                onSeekUp = actions.onSeekUp
            )
        }
    }
}

@Composable
private fun AnimatedRadioBars(
    primaryColor: Color,
    secondaryColor: Color,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val dashboardActive = LocalDashboardActive.current
    val wavePhaseStep = remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycleOwner, dashboardActive) {
        if (!dashboardActive) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(RADIO_WAVE_FRAME_MS)
                wavePhaseStep.intValue = (wavePhaseStep.intValue + 2) and (WAVE_LUT_SIZE - 1)
            }
        }
    }
    Spacer(
        modifier = modifier
            .graphicsLayer()
            .drawWithCache {
                val barCount = 11
                val barW = 2.8.dp.toPx().coerceAtLeast(2f)
                val capHalf = barW * 0.5f
                val gap = size.width / barCount
                val xs = FloatArray(barCount) { i -> i * gap + gap * 0.5f }
                val barOffsets = IntArray(barCount) { i -> ((i * 0.65 / (2.0 * PI)) * WAVE_LUT_SIZE).toInt() }
                val envelope = FloatArray(barCount) { i ->
                    val norm = (i - (barCount - 1) * 0.5f) / ((barCount - 1) * 0.5f)
                    1f - 0.34f * norm * norm
                }
                val usableH = (size.height - barW).coerceAtLeast(2f)
                val bottomY = size.height - capHalf
                val secondaryCol = secondaryColor.copy(alpha = 0.85f)
                onDrawBehind {
                    val phaseIdx = wavePhaseStep.intValue
                    for (i in 0 until barCount) {
                        val lutVal = WAVE_SIN_LUT[(phaseIdx + barOffsets[i]) and (WAVE_LUT_SIZE - 1)]
                        val amp = (0.30f + 0.68f * lutVal) * envelope[i]
                        val barH = usableH * amp
                        val x = xs[i]
                        drawLine(
                            color = if (i % 3 == 0) primaryColor else secondaryCol,
                            start = Offset(x, bottomY),
                            end = Offset(x, bottomY - barH),
                            strokeWidth = barW,
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
    )
}

@Composable
private fun StaticRadioBars(
    primaryColor: Color,
    secondaryColor: Color,
    modifier: Modifier = Modifier
) {
    Spacer(
        modifier = modifier.drawWithCache {
            val barCount = 11
            val barW = 2.8.dp.toPx().coerceAtLeast(2f)
            val capHalf = barW * 0.5f
            val gap = size.width / barCount
            val xs = FloatArray(barCount) { i -> i * gap + gap * 0.5f }
            val usableH = (size.height - barW).coerceAtLeast(2f)
            val bottomY = size.height - capHalf
            val heights = FloatArray(barCount) { i ->
                val norm = (i - (barCount - 1) * 0.5f) / ((barCount - 1) * 0.5f)
                val harmonic = (0.32f + if (i % 2 == 0) 0.22f else 0.08f) * (1f - 0.38f * norm * norm)
                usableH * harmonic
            }
            val primaryCol = primaryColor.copy(alpha = 0.86f)
            val secondaryCol = secondaryColor.copy(alpha = 0.70f)
            onDrawBehind {
                for (i in 0 until barCount) {
                    val x = xs[i]
                    drawLine(
                        color = if (i % 3 == 0) primaryCol else secondaryCol,
                        start = Offset(x, bottomY),
                        end = Offset(x, bottomY - heights[i]),
                        strokeWidth = barW,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    )
}

@Composable
private fun RadioHeaderRow(
    radio: RadioState,
    customLabels: Map<Int, String>,
    tier: RadioCardTier,
    savedSlotIndex: Int,
    onTogglePlay: () -> Unit,
    onOpenRadioApp: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val stationHeader = KemerovoFmDirectory.resolveHeaderLabel(radio.freqTenths, customLabels)
    val freqSp = when {
        tier.microNarrow || tier.microCompact -> 15.5.sp
        tier.ultraCompact -> 18.sp
        tier.veryCompact || tier.narrow -> 22.sp
        tier.compact -> 27.sp
        else -> 31.sp
    }
    val waveHeight = if (tier.veryCompact) 22.dp else if (tier.compact) 28.dp else 34.dp
    val waveWidth = if (tier.veryCompact) 62.dp else 78.dp
    val playBtnMinH = when {
        tier.microCompact -> 26.dp
        tier.microNarrow || tier.ultraCompact || tier.veryCompact -> 32.dp
        else -> 46.dp
    }
    val playBtnMinW = when {
        tier.microNarrow -> 34.dp
        tier.compact || tier.veryCompact || tier.ultraCompact || tier.microCompact -> 44.dp
        else -> 48.dp
    }
    val playDesc = if (radio.isPlaying) "Пауза FM радио" else "Включить FM радио"

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .shapeClickable(
                    shape = RADIO_SHAPE_10,
                    role = Role.Button,
                    contentDescription = "Открыть приложение FM Радио"
                ) { onOpenRadioApp() },
            verticalAlignment = Alignment.Bottom
        ) {
            Column {
                if (!tier.veryCompact && !tier.microNarrow) {
                    val caption = when {
                        savedSlotIndex >= 0 -> "СОХРАНЕНО • P${savedSlotIndex + 1}"
                        stationHeader != null -> "FM • ${stationHeader.uppercase()}"
                        else -> "FM РАДИО"
                    }
                    LacettiText(
                        text = caption,
                        color = palette.accentText,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.7.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(verticalAlignment = Alignment.Bottom) {
                    LacettiText(
                        text = radio.formattedMhz,
                        color = palette.textHero,
                        fontSize = freqSp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        tabularNums = true
                    )
                    if (!tier.microNarrow) {
                        if (tier.veryCompact && stationHeader != null) {
                            Spacer(Modifier.width(8.dp))
                            LacettiText(
                                text = "•",
                                color = palette.textMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                modifier = Modifier.padding(bottom = 2.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            LacettiText(
                                text = stationHeader,
                                color = palette.accentText,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .padding(bottom = 2.dp)
                            )
                        } else {
                            Spacer(Modifier.width(5.dp))
                            LacettiText(
                                text = if (tier.veryCompact) "FM" else "MHz",
                                color = palette.textSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(bottom = if (tier.veryCompact) 2.dp else 4.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.width(if (tier.microNarrow) 4.dp else 6.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val playBgMod = if (radio.isPlaying) {
                Modifier.background(rememberAccentSheenBrush(palette), RADIO_SHAPE_10)
            } else {
                Modifier.background(palette.cardElevated, RADIO_SHAPE_10)
            }
            CompactTouchHitbox(
                shape = RADIO_SHAPE_10,
                role = Role.Button,
                contentDescription = playDesc,
                selected = radio.isPlaying,
                onClick = onTogglePlay
            ) { indMod ->
                Box(
                    modifier = Modifier
                        .widthIn(min = playBtnMinW)
                        .heightIn(min = playBtnMinH)
                        .then(playBgMod)
                        .border(
                            1.dp,
                            if (radio.isPlaying) palette.accent else palette.cardBorder,
                            RADIO_SHAPE_10
                        )
                        .then(indMod)
                        .padding(horizontal = if (tier.microNarrow) 6.dp else 10.dp, vertical = if (tier.veryCompact) 4.dp else 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CockpitVectorIcon(
                        icon = if (radio.isPlaying) CockpitIcon.PAUSE else CockpitIcon.PLAY,
                        tint = if (radio.isPlaying) palette.onAccent else palette.textHero,
                        size = if (tier.microCompact || tier.microNarrow) 12.dp else 14.dp
                    )
                }
            }

            if (!tier.narrow) {
                CompactTouchHitbox(
                    shape = RADIO_SHAPE_8,
                    role = Role.Button,
                    contentDescription = playDesc,
                    onClick = onTogglePlay
                ) { indMod ->
                    val waveMod = Modifier
                        .width(waveWidth)
                        .height(waveHeight)
                        .then(indMod)
                    if (radio.isPlaying) {
                        AnimatedRadioBars(palette.accentText, palette.accent, waveMod)
                    } else {
                        StaticRadioBars(palette.accentText, palette.accent, waveMod)
                    }
                }
            }
        }
    }
}

@Composable
private fun RadioPresetRow(
    presetsTenths: List<Int>,
    activeFreqTenths: Int,
    customLabels: Map<Int, String>,
    savedSlotIndex: Int,
    tier: RadioCardTier,
    onPresetSelect: (Int) -> Unit,
    onPresetSave: (Int) -> Unit
) {
    val presetPadV = if (tier.veryCompact || tier.compact) 3.dp else 5.dp
    val presetCount = if (tier.ultraNarrow) minOf(2, presetsTenths.size) else presetsTenths.size
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (tier.ultraNarrow) 4.dp else 6.dp)
    ) {
        for (idx in 0 until presetCount) {
            val tenths = presetsTenths[idx]
            key(idx) {
                val stationLabel = KemerovoFmDirectory.resolveChipLabel(tenths, customLabels)
                RadioPresetChip(
                    tenths = tenths,
                    stationLabel = stationLabel,
                    selected = activeFreqTenths == tenths,
                    justSaved = savedSlotIndex == idx,
                    veryCompact = tier.veryCompact,
                    narrow = tier.narrow,
                    padV = presetPadV,
                    onSelect = { onPresetSelect(tenths) },
                    onSave = { onPresetSave(idx) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun RadioTransportRow(
    tier: RadioCardTier,
    onSeekDown: () -> Unit,
    onStepDown: () -> Unit,
    onStepUp: () -> Unit,
    onSeekUp: () -> Unit
) {
    val btnHeight = when {
        tier.microCompact -> 26.dp
        tier.ultraCompact -> 34.dp
        tier.veryCompact -> 37.dp
        tier.tightCompact -> 44.dp
        tier.compact -> 46.dp
        else -> 50.dp
    }
    val dense = tier.veryCompact || tier.narrow
    val stepDownLabel = if (tier.ultraNarrow) "−" else "−0.1"
    val stepUpLabel = if (tier.ultraNarrow) "+" else "+0.1"
    val stepSp = if (tier.microCompact) 11 else if (tier.ultraNarrow) 16 else if (dense) 12 else 15
    val iconSize = if (tier.microCompact) 13.dp else if (dense) 15.dp else 18.dp
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (tier.ultraNarrow) 4.dp else if (dense) 5.dp else 8.dp)
    ) {
        LargeThumbIconButton(
            icon = CockpitIcon.PREV_TRACK,
            contentDesc = "Поиск станции назад",
            sizeDp = btnHeight,
            iconSize = iconSize,
            onClick = onSeekDown,
            modifier = Modifier.weight(1f)
        )
        LargeThumbButton(
            label = stepDownLabel,
            sizeDp = btnHeight,
            fontSizeSp = stepSp,
            contentDesc = "Частота −0.1 МГц",
            tabularNums = true,
            onClick = onStepDown,
            modifier = Modifier.weight(1f)
        )
        LargeThumbButton(
            label = stepUpLabel,
            sizeDp = btnHeight,
            fontSizeSp = stepSp,
            contentDesc = "Частота +0.1 МГц",
            tabularNums = true,
            onClick = onStepUp,
            modifier = Modifier.weight(1f)
        )
        LargeThumbIconButton(
            icon = CockpitIcon.NEXT_TRACK,
            contentDesc = "Поиск станции вперёд",
            sizeDp = btnHeight,
            iconSize = iconSize,
            onClick = onSeekUp,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun RadioPresetChip(
    tenths: Int,
    stationLabel: String?,
    selected: Boolean,
    justSaved: Boolean,
    veryCompact: Boolean,
    narrow: Boolean,
    padV: Dp,
    onSelect: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val highlighted = selected || justSaved
    val freqLabel = FmRadioPresets.formatTenths(tenths)
    val showTwoLines = !veryCompact && stationLabel != null
    val minHeight = when {
        showTwoLines -> 38.dp
        veryCompact -> 30.dp
        else -> 36.dp
    }
    // Outlined tonal style distinguishes preset memory chips cleanly from elevated transport keys
    val bgColor = if (highlighted) palette.accentSoft else palette.cardElevated
    val borderColor = if (highlighted) palette.accent else palette.cardBorder
    val borderW = if (highlighted) 1.5.dp else 1.dp
    val titleColor = if (highlighted) palette.accentText else palette.textHero
    val subColor = if (highlighted) palette.accentText else palette.textSecondary
    CompactTouchHitbox(
        shape = RADIO_SHAPE_9,
        role = Role.Button,
        contentDescription = "Пресет $freqLabel МГц${stationLabel?.let { ", $it" } ?: ""}",
        selected = selected,
        onLongClick = onSave,
        onClick = onSelect,
        modifier = modifier
    ) { indMod ->
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .background(bgColor, RADIO_SHAPE_9)
                .border(borderW, borderColor, RADIO_SHAPE_9)
                .then(indMod)
                .padding(horizontal = 4.dp, vertical = if (showTwoLines) 3.dp else padV),
            contentAlignment = Alignment.Center
        ) {
        if (showTwoLines) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (justSaved) {
                        CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = titleColor, size = 10.dp, strokeWidth = 1.8.dp)
                    }
                    LacettiText(
                        text = freqLabel,
                        color = titleColor,
                        fontSize = if (narrow) 10.5.sp else 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        softWrap = false,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        tabularNums = true
                    )
                }
                LacettiText(
                    text = stationLabel!!,
                    color = subColor,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    softWrap = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (justSaved) {
                    CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = titleColor, size = 10.dp, strokeWidth = 1.8.dp)
                }
                    LacettiText(
                        text = freqLabel,
                        color = if (highlighted) palette.accentText else palette.textPrimary,
                        fontSize = if (veryCompact || narrow) 11.sp else 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        softWrap = false,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        tabularNums = true
                    )
                }
            }
        }
    }
}
