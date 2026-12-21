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
import androidx.compose.runtime.mutableFloatStateOf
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
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LacettiPalette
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
private const val RADIO_SEEK_CUE_MS = 700L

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

@Immutable
internal data class RadioVerticalLayout(
    val padDp: Float,
    val playBtnHeightDp: Float,
    val headerToPresetGapDp: Float,
    val presetHeightDp: Float,
    val presetToTransportGapDp: Float,
    val transportHeightDp: Float,
    val playHitMinHeightDp: Float,
    val presetHitMinHeightDp: Float,
    val showPresets: Boolean,
    val twoLinePresets: Boolean,
    val playHitMinWidthDp: Float = CockpitMetrics.COMPACT_TOUCH_MIN_DP.value
)

internal fun resolveVisiblePresetCount(totalPresets: Int, ultraNarrow: Boolean): Int {
    val capped = totalPresets.coerceIn(0, FmRadioPresets.PRESET_COUNT)
    return if (ultraNarrow) minOf(2, capped) else capped
}

internal fun computeRadioRowSlotHitMinWidthDp(
    cardWidthDp: Float,
    padDp: Float,
    slotCount: Int,
    gapDp: Float
): Float {
    val safeW = if (cardWidthDp.isFinite() && cardWidthDp > 0f) cardWidthDp else 240f
    val safeCount = slotCount.coerceAtLeast(1)
    val innerW = (safeW - padDp * 2f).coerceAtLeast(0f)
    val slotW = ((innerW - gapDp * (safeCount - 1)) / safeCount.toFloat()).coerceAtLeast(0f)
    return minOf(CockpitMetrics.COMPACT_TOUCH_MIN_DP.value, slotW + gapDp.coerceAtLeast(0f))
}

internal fun resolveRadioVerticalLayout(tier: RadioCardTier): RadioVerticalLayout {
    val target = CockpitMetrics.COMPACT_TOUCH_MIN_DP.value
    val padDp: Float
    val playH: Float
    val headerPresetGap: Float
    val presetH: Float
    val presetTransportGap: Float
    val transportH: Float
    val showPresets = !tier.ultraCompact
    val twoLinePresets = !tier.veryCompact
    when {
        tier.microCompact -> {
            padDp = 4f; playH = 26f; headerPresetGap = 10f; presetH = 0f; presetTransportGap = 0f; transportH = 26f
        }
        tier.ultraCompact -> {
            padDp = 6f; playH = 32f; headerPresetGap = 8f; presetH = 0f; presetTransportGap = 0f; transportH = 34f
        }
        tier.veryCompact -> {
            padDp = 4f; playH = 28f; headerPresetGap = 8f; presetH = 26f; presetTransportGap = 6f; transportH = 34f
        }
        tier.tightCompact -> {
            padDp = 6f; playH = 36f; headerPresetGap = 8f; presetH = 38f; presetTransportGap = 8f; transportH = 44f
        }
        tier.compact -> {
            padDp = 7f; playH = 38f; headerPresetGap = 8f; presetH = 38f; presetTransportGap = 8f; transportH = 44f
        }
        else -> {
            padDp = 10f; playH = 44f; headerPresetGap = 8f; presetH = 38f; presetTransportGap = 8f; transportH = 48f
        }
    }
    // Guarantee zero vertical hitbox collision across header, presets, and LargeThumbButton transport overhang
    val transportUp = ((target - transportH) * 0.5f).coerceAtLeast(0f)
    val playHitH = if (showPresets) {
        maxOf(playH, minOf(target, playH + headerPresetGap))
    } else {
        val availDown = (headerPresetGap - transportUp).coerceAtLeast(0f)
        maxOf(playH, minOf(target, playH + availDown * 2f))
    }
    val presetHitH = if (showPresets) {
        val playDown = ((playHitH - playH) * 0.5f).coerceAtLeast(0f)
        val availUp = (headerPresetGap - playDown).coerceAtLeast(0f)
        val availDown = (presetTransportGap - transportUp).coerceAtLeast(0f)
        maxOf(presetH, minOf(target, presetH + minOf(availUp, availDown) * 2f))
    } else 0f
    val playBtnMinW = when {
        tier.microNarrow -> 34f
        tier.compact || tier.veryCompact || tier.ultraCompact || tier.microCompact -> 44f
        else -> 48f
    }
    val headerGap = if (tier.microNarrow) 4f else 6f
    val playHitMinW = maxOf(playBtnMinW, minOf(target, playBtnMinW + headerGap * 2f))
    return RadioVerticalLayout(
        padDp = padDp, playBtnHeightDp = playH, headerToPresetGapDp = headerPresetGap,
        presetHeightDp = presetH, presetToTransportGapDp = presetTransportGap, transportHeightDp = transportH,
        playHitMinHeightDp = playHitH, presetHitMinHeightDp = presetHitH,
        showPresets = showPresets, twoLinePresets = twoLinePresets, playHitMinWidthDp = playHitMinW
    )
}

@Immutable
internal data class RadioMuteVisualSpec(
    val isMuted: Boolean,
    val statusTagRu: String?,
    val playContentDesc: String,
    val wavePrimaryAlpha: Float,
    val freqColor: Color,
    val wavePrimaryColor: Color,
    val playButtonBorderColor: Color
)

internal const val STATIC_RADIO_BAR_ALPHA = 0.40f

internal fun computeStaticRadioBarFractions(barCount: Int = 11): FloatArray = FloatArray(barCount.coerceAtLeast(1)) { i ->
    val norm = if (barCount > 1) (i - (barCount - 1) * 0.5f) / ((barCount - 1) * 0.5f) else 0f
    (0.14f + 0.06f * (1f - norm * norm)).coerceIn(0.14f, 0.20f)
}

@Immutable
internal data class RadioHeaderDisplay(
    val topCaption: String?,
    val inlineTag: String?,
    val inlineIsSavedFeedback: Boolean,
    val inlineIsMuted: Boolean
)

internal fun resolveRadioHeaderDisplay(
    stationHeader: String?,
    savedSlotIndex: Int,
    muteSpec: RadioMuteVisualSpec,
    veryCompact: Boolean,
    microNarrow: Boolean
): RadioHeaderDisplay {
    val savedText = if (savedSlotIndex >= 0) "Сохранено • P${savedSlotIndex + 1}" else null
    if (!veryCompact && !microNarrow) {
        val caption = when {
            savedText != null -> savedText.uppercase()
            muteSpec.isMuted && stationHeader != null -> "FM • ${stationHeader.uppercase()} • ${muteSpec.statusTagRu}"
            muteSpec.isMuted -> "FM РАДИО • ${muteSpec.statusTagRu}"
            stationHeader != null -> "FM • ${stationHeader.uppercase()}"
            else -> "FM РАДИО"
        }
        return RadioHeaderDisplay(caption, null, savedText != null, muteSpec.isMuted)
    }
    if (microNarrow) return RadioHeaderDisplay(null, null, false, muteSpec.isMuted)
    val inlineTag = when {
        savedText != null -> savedText
        muteSpec.isMuted && stationHeader != null -> "$stationHeader • ${muteSpec.statusTagRu}"
        muteSpec.isMuted -> "FM • ${muteSpec.statusTagRu}"
        stationHeader != null -> stationHeader
        else -> "FM"
    }
    return RadioHeaderDisplay(null, inlineTag, savedText != null, muteSpec.isMuted)
}

internal fun resolveRadioMuteVisualSpec(
    isPlaying: Boolean,
    palette: LacettiPalette
): RadioMuteVisualSpec = if (isPlaying) {
    RadioMuteVisualSpec(
        isMuted = false,
        statusTagRu = null,
        playContentDesc = "Выключить звук FM радио",
        wavePrimaryAlpha = 1f,
        freqColor = palette.textHero,
        wavePrimaryColor = palette.accentText,
        playButtonBorderColor = palette.accent
    )
} else {
    RadioMuteVisualSpec(
        isMuted = true,
        statusTagRu = "ВЫКЛ",
        playContentDesc = "Включить звук FM радио (сейчас без звука)",
        wavePrimaryAlpha = STATIC_RADIO_BAR_ALPHA,
        freqColor = palette.textSecondary,
        wavePrimaryColor = palette.textMuted,
        playButtonBorderColor = palette.warning
    )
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
    var cardWidthDp by remember { mutableFloatStateOf(240f) }
    var savedSlotIndex by remember { mutableIntStateOf(-1) }
    var savedFeedbackToken by remember { mutableIntStateOf(0) }
    var seekCueRu by remember { mutableStateOf<String?>(null) }
    var seekCueToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(savedFeedbackToken) { if (savedFeedbackToken > 0) { delay(PRESET_SAVED_FLASH_MS); savedSlotIndex = -1 } }
    LaunchedEffect(seekCueToken) { if (seekCueToken > 0) { delay(RADIO_SEEK_CUE_MS); seekCueRu = null } }

    GlassCard(
        modifier = modifier.onSizeChanged { sz ->
            if (sz.width > 0 && sz.height > 0) {
                val wDp = sz.width / density
                if (kotlin.math.abs(wDp - cardWidthDp) >= 1f) cardWidthDp = wDp
                val next = RadioCardTier.fromDp(wDp, sz.height / density)
                if (next != tier) tier = next
            }
        }
    ) {
        val vLayout = resolveRadioVerticalLayout(tier)
        val muteSpec = resolveRadioMuteVisualSpec(radio.isPlaying, LocalLacettiPalette.current)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(vLayout.padDp.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            RadioHeaderRow(
                radio = radio, customLabels = customLabels, tier = tier, vLayout = vLayout,
                muteSpec = muteSpec, savedSlotIndex = savedSlotIndex, seekCueRu = seekCueRu,
                onTogglePlay = actions.onTogglePlay, onOpenRadioApp = actions.onOpenRadioApp
            )
            if (vLayout.showPresets) {
                Spacer(Modifier.height(vLayout.headerToPresetGapDp.dp))
                RadioPresetRow(
                    presetsTenths = radio.presetsTenths, activeFreqTenths = radio.freqTenths,
                    customLabels = customLabels, savedSlotIndex = savedSlotIndex, tier = tier, vLayout = vLayout,
                    cardWidthDp = cardWidthDp,
                    onPresetSelect = actions.onPresetSelect,
                    onPresetSave = { idx ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        actions.onPresetSave(idx); savedSlotIndex = idx; savedFeedbackToken++
                    }
                )
                if (vLayout.presetToTransportGapDp > 0f) Spacer(Modifier.height(vLayout.presetToTransportGapDp.dp))
            } else if (vLayout.headerToPresetGapDp > 0f) {
                Spacer(Modifier.height(vLayout.headerToPresetGapDp.dp))
            }
            RadioTransportRow(
                tier = tier, vLayout = vLayout, cardWidthDp = cardWidthDp,
                onSeekDown = { seekCueRu = "◂ ПОИСК"; seekCueToken++; actions.onSeekDown() },
                onStepDown = actions.onStepDown,
                onStepUp = actions.onStepUp,
                onSeekUp = { seekCueRu = "ПОИСК ▸"; seekCueToken++; actions.onSeekUp() }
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
    mutedColor: Color,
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
            val fractions = computeStaticRadioBarFractions(barCount)
            val heights = FloatArray(barCount) { i -> usableH * fractions[i] }
            val restingCol = mutedColor.copy(alpha = STATIC_RADIO_BAR_ALPHA)
            onDrawBehind {
                for (i in 0 until barCount) {
                    val x = xs[i]
                    drawLine(restingCol, Offset(x, bottomY), Offset(x, bottomY - heights[i]), barW, StrokeCap.Round)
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
    vLayout: RadioVerticalLayout,
    muteSpec: RadioMuteVisualSpec,
    savedSlotIndex: Int,
    seekCueRu: String?,
    onTogglePlay: () -> Unit,
    onOpenRadioApp: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val stationHeader = KemerovoFmDirectory.resolveHeaderLabel(radio.freqTenths, customLabels)
    val freqSp = when {
        tier.microNarrow || tier.microCompact -> 15.5.sp
        tier.ultraCompact -> 18.sp
        tier.veryCompact || tier.narrow -> 22.sp
        tier.compact -> 26.sp
        else -> 30.sp
    }
    val waveHeight = if (tier.veryCompact) 20.dp else if (tier.compact) 26.dp else 32.dp
    val waveWidth = if (tier.veryCompact) 62.dp else 78.dp
    val playBtnMinH = vLayout.playBtnHeightDp.dp
    val playBtnMinW = when {
        tier.microNarrow -> 34.dp
        tier.compact || tier.veryCompact || tier.ultraCompact || tier.microCompact -> 44.dp
        else -> 48.dp
    }
    val playDesc = muteSpec.playContentDesc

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
            val headerDisp = resolveRadioHeaderDisplay(stationHeader, savedSlotIndex, muteSpec, tier.veryCompact, tier.microNarrow)
            val effectiveTopCaption = when {
                seekCueRu != null && headerDisp.topCaption != null -> "FM • $seekCueRu"
                else -> headerDisp.topCaption
            }
            val effectiveInlineTag = when {
                seekCueRu != null && !tier.microNarrow && tier.veryCompact -> seekCueRu
                else -> headerDisp.inlineTag
            }
            Column {
                if (effectiveTopCaption != null) {
                    LacettiText(
                        text = effectiveTopCaption,
                        color = if (seekCueRu != null) palette.accentText else if (muteSpec.isMuted && !headerDisp.inlineIsSavedFeedback) palette.textSecondary else palette.accentText,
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
                        color = muteSpec.freqColor,
                        fontSize = freqSp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        tabularNums = true
                    )
                    if (!tier.microNarrow) {
                        if (tier.veryCompact && effectiveInlineTag != null && effectiveInlineTag != "FM") {
                            Spacer(Modifier.width(6.dp))
                            LacettiText("•", color = palette.textMuted, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(bottom = 2.dp))
                            Spacer(Modifier.width(5.dp))
                            LacettiText(
                                text = effectiveInlineTag,
                                color = if (seekCueRu != null || headerDisp.inlineIsSavedFeedback || !headerDisp.inlineIsMuted) palette.accentText else palette.textSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.ExtraBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false).padding(bottom = 2.dp)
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
                minWidth = vLayout.playHitMinWidthDp.dp,
                minHeight = vLayout.playHitMinHeightDp.dp,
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
                            if (muteSpec.isMuted) 1.5.dp else 1.dp,
                            muteSpec.playButtonBorderColor,
                            RADIO_SHAPE_10
                        )
                        .then(indMod)
                        .padding(horizontal = if (tier.microNarrow) 6.dp else 10.dp, vertical = if (tier.veryCompact) 3.dp else 5.dp),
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
                    minHeight = vLayout.playHitMinHeightDp.dp,
                    role = Role.Button,
                    contentDescription = playDesc,
                    onClick = onTogglePlay
                ) { indMod ->
                    val waveMod = Modifier
                        .width(waveWidth)
                        .height(waveHeight)
                        .then(indMod)
                    if (radio.isPlaying) {
                        AnimatedRadioBars(muteSpec.wavePrimaryColor, palette.accent, waveMod)
                    } else {
                        StaticRadioBars(muteSpec.wavePrimaryColor, waveMod)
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
    vLayout: RadioVerticalLayout,
    cardWidthDp: Float,
    onPresetSelect: (Int) -> Unit,
    onPresetSave: (Int) -> Unit
) {
    val presetPadV = if (tier.veryCompact || tier.compact) 2.dp else 4.dp
    val presetCount = resolveVisiblePresetCount(presetsTenths.size, tier.ultraNarrow)
    val presetGap = if (tier.ultraNarrow) 4.dp else 6.dp
    val presetHitMinW = computeRadioRowSlotHitMinWidthDp(cardWidthDp, vLayout.padDp, presetCount, presetGap.value).dp
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(presetGap)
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
                    minHeightDp = vLayout.presetHeightDp.dp,
                    hitMinWidthDp = presetHitMinW,
                    hitMinHeightDp = vLayout.presetHitMinHeightDp.dp,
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
    vLayout: RadioVerticalLayout,
    cardWidthDp: Float,
    onSeekDown: () -> Unit,
    onStepDown: () -> Unit,
    onStepUp: () -> Unit,
    onSeekUp: () -> Unit
) {
    val btnHeight = vLayout.transportHeightDp.dp
    val dense = tier.veryCompact || tier.narrow
    val stepDownLabel = if (tier.ultraNarrow) "−" else "−0.1"
    val stepUpLabel = if (tier.ultraNarrow) "+" else "+0.1"
    val stepSp = if (tier.microCompact) 11 else if (tier.ultraNarrow) 16 else if (dense) 12 else 15
    val iconSize = if (tier.microCompact) 13.dp else if (dense) 15.dp else 18.dp
    val transportGap = if (tier.ultraNarrow) 4.dp else if (dense) 5.dp else 8.dp
    val maxHitW = computeRadioRowSlotHitMinWidthDp(cardWidthDp, vLayout.padDp, 4, transportGap.value).dp
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(transportGap)) {
        LargeThumbIconButton(CockpitIcon.PREV_TRACK, "Поиск станции назад", onSeekDown, Modifier.weight(1f), btnHeight, iconSize, siblingGap = transportGap, maxHitWidthDp = maxHitW)
        LargeThumbButton(stepDownLabel, onStepDown, Modifier.weight(1f), btnHeight, fontSizeSp = stepSp, contentDesc = "Частота −0.1 МГц", tabularNums = true, siblingGap = transportGap, maxHitWidthDp = maxHitW)
        LargeThumbButton(stepUpLabel, onStepUp, Modifier.weight(1f), btnHeight, fontSizeSp = stepSp, contentDesc = "Частота +0.1 МГц", tabularNums = true, siblingGap = transportGap, maxHitWidthDp = maxHitW)
        LargeThumbIconButton(CockpitIcon.NEXT_TRACK, "Поиск станции вперёд", onSeekUp, Modifier.weight(1f), btnHeight, iconSize, siblingGap = transportGap, maxHitWidthDp = maxHitW)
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
    minHeightDp: Dp,
    hitMinWidthDp: Dp,
    hitMinHeightDp: Dp,
    padV: Dp,
    onSelect: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val highlighted = selected || justSaved
    val freqLabel = FmRadioPresets.formatTenths(tenths)
    val showTwoLines = !veryCompact && stationLabel != null
    val minHeight = minHeightDp
    // Outlined tonal style distinguishes preset memory chips cleanly from elevated transport keys
    val bgColor = if (highlighted) palette.accentSoft else palette.cardElevated
    val borderColor = if (highlighted) palette.accent else palette.interactiveControlBorder
    val borderW = if (highlighted) 1.5.dp else 1.dp
    val titleColor = if (highlighted) palette.accentText else palette.textHero
    val subColor = if (highlighted) palette.accentText else palette.textSecondary
    CompactTouchHitbox(
        shape = RADIO_SHAPE_9,
        minWidth = hitMinWidthDp,
        minHeight = hitMinHeightDp,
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
