package tools.hulauncher.ui.components

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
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
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.RadioState
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.PI
import kotlin.math.sin

private val SHAPE_14 = RoundedCornerShape(14.dp)
private val SHAPE_12 = RoundedCornerShape(12.dp)
private val SHAPE_10 = RoundedCornerShape(10.dp)
private val SHAPE_9 = RoundedCornerShape(9.dp)
private val SHAPE_8 = RoundedCornerShape(8.dp)

enum class MediaCardStyle {
    GLASS,
    TEYES_GRADIENT
}

@Immutable
private data class MediaCardTier(
    val compact: Boolean = false,
    val veryCompact: Boolean = false,
    val ultraCompact: Boolean = false,
    val narrow: Boolean = false
)

@Immutable
private data class RadioCardTier(
    val compact: Boolean = false,
    val tightCompact: Boolean = false,
    val veryCompact: Boolean = false,
    val ultraCompact: Boolean = false,
    val narrow: Boolean = false,
    val ultraNarrow: Boolean = false
)

/**
 * Adaptive thumb-friendly Media Player widget with large unclipped transport controls (46–56dp),
 * pre-rounded artwork (zero Compose `.clip()` FBO passes), and BT Audio + Yandex Music launchers.
 */
@Composable
fun BigMediaCard(
    media: MediaState,
    onPrev: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onOpenYandexMusic: () -> Unit,
    onOpenBluetoothAudio: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSourceApp: (String) -> Unit = {},
    style: MediaCardStyle = MediaCardStyle.GLASS
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val isTeyes = style == MediaCardStyle.TEYES_GRADIENT
    var tier by remember { mutableStateOf(MediaCardTier()) }

    val gradientBrush = remember(
        isTeyes,
        palette.isNight,
        palette.accent,
        palette.accentSecondary,
        palette.cardBg
    ) {
        if (isTeyes) {
            Brush.linearGradient(
                colors = listOf(
                    palette.accent.copy(alpha = if (palette.isNight) 0.18f else 0.16f),
                    palette.accentSecondary.copy(alpha = if (palette.isNight) 0.11f else 0.10f),
                    palette.cardBg
                )
            )
        } else {
            null
        }
    }

    GlassCard(
        modifier = modifier.onSizeChanged { sz ->
            val wDp = sz.width / density
            val hDp = sz.height / density
            val next = MediaCardTier(
                compact = hDp < 172f,
                veryCompact = hDp < 150f,
                ultraCompact = hDp < 120f,
                narrow = wDp < 290f
            )
            if (next != tier) tier = next
        },
        backgroundBrush = gradientBrush,
        borderColor = if (isTeyes) palette.accent.copy(alpha = 0.40f) else palette.cardBorder
    ) {
        val compact = tier.compact
        val veryCompact = tier.veryCompact
        val ultraCompact = tier.ultraCompact
        val narrow = tier.narrow

        val pad = if (ultraCompact) 6.dp else if (veryCompact) 8.dp else if (compact) 10.dp else 14.dp
        val artSize = if (ultraCompact) 26.dp else if (veryCompact) 34.dp else if (compact) 42.dp else 52.dp
        val btnHeight = if (ultraCompact) 32.dp else if (veryCompact) 42.dp else if (compact) 48.dp else 54.dp
        val playBtnHeight = if (ultraCompact) 34.dp else if (veryCompact) 44.dp else if (compact) 50.dp else 56.dp
        val titleSp = if (ultraCompact) 12.5.sp else if (veryCompact) 14.5.sp else if (compact) 16.5.sp else 19.sp
        val artistSp = if (ultraCompact) 10.5.sp else if (veryCompact) 11.5.sp else if (compact) 12.5.sp else 13.5.sp

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top source switcher pills: hidden below 105dp so transport buttons are never clipped
            if (!ultraCompact) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LacettiText(
                        text = media.sourceLabel.uppercase(),
                        color = palette.accentText,
                        fontSize = if (veryCompact) 10.sp else 11.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.6.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        SourcePillChip(
                            label = if (narrow) "Я.Муз" else "Я.Музыка",
                            active = media.sourcePackage.contains("yandex.music", ignoreCase = true),
                            compact = veryCompact,
                            onClick = onOpenYandexMusic
                        )
                        SourcePillChip(
                            label = if (narrow) "BT" else "BT Audio",
                            active = media.isBluetoothSource,
                            compact = veryCompact,
                            onClick = onOpenBluetoothAudio
                        )
                    }
                }
            }

            // Track Info + Pre-Rounded Artwork (zero .clip() FBO pass!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .shapeClickable(SHAPE_12) {
                        when {
                            media.sourcePackage.isNotBlank() -> onOpenSourceApp(media.sourcePackage)
                            media.sourceLabel.equals("Bluetooth Audio", ignoreCase = true) -> onOpenBluetoothAudio()
                            else -> onOpenYandexMusic()
                        }
                    }
                    .padding(vertical = if (veryCompact) 1.dp else 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val artBitmap = remember(media.artwork) { media.artwork?.asImageBitmap() }
                val artShape = if (veryCompact) SHAPE_10 else SHAPE_14
                Box(
                    modifier = Modifier
                        .size(artSize)
                        .background(palette.accentSoft, artShape)
                        .border(
                            1.dp,
                            palette.accent.copy(alpha = 0.35f),
                            artShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (artBitmap != null) {
                        Image(
                            bitmap = artBitmap,
                            contentDescription = "Cover",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        LacettiText(
                            text = if (media.isPlaying) "♫" else "♪",
                            color = palette.accentText,
                            fontSize = if (veryCompact) 18.sp else 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                Spacer(Modifier.width(if (veryCompact) 8.dp else 10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    LacettiText(
                        text = media.title,
                        color = palette.textHero,
                        fontSize = titleSp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    LacettiText(
                        text = media.artist.ifBlank { "Нажмите для выбора музыки" },
                        color = palette.textSecondary,
                        fontSize = artistSp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Large adaptive thumb-friendly transport controls (never clipped)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (veryCompact) 6.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LargeThumbButton(
                    label = "⏮",
                    sizeDp = btnHeight,
                    fontSizeSp = if (veryCompact) 17 else 19,
                    onClick = onPrev,
                    modifier = Modifier.weight(1f)
                )
                LargeThumbButton(
                    label = if (media.isPlaying) "❚❚" else "▶",
                    sizeDp = playBtnHeight,
                    primary = true,
                    fontSizeSp = if (veryCompact) 19 else 22,
                    onClick = onPlayPause,
                    modifier = Modifier.weight(1.25f)
                )
                LargeThumbButton(
                    label = "⏭",
                    sizeDp = btnHeight,
                    fontSizeSp = if (veryCompact) 17 else 19,
                    onClick = onNext,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun SourcePillChip(
    label: String,
    active: Boolean,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val chipShape = if (compact) SHAPE_8 else SHAPE_10
    Box(
        modifier = Modifier
            .heightIn(min = if (compact) 28.dp else 34.dp)
            .background(if (active) palette.accent else palette.cardElevated, chipShape)
            .border(1.dp, if (active) palette.accent else palette.cardBorder, chipShape)
            .shapeClickable(chipShape) { onClick() }
            .padding(horizontal = if (compact) 8.dp else 10.dp, vertical = if (compact) 4.dp else 6.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (active) palette.onAccent else palette.textPrimary,
            fontSize = if (compact) 10.5.sp else 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

private const val RADIO_WAVE_FRAME_MS = 83L // ~12 FPS throttled wave (5x lighter than 60 FPS InfiniteTransition)
private const val RADIO_WAVE_STEP_RAD = ((2.0 * PI) / 26.0).toFloat()
private const val PRESET_SAVED_FLASH_MS = 1_400L

@Composable
private fun AnimatedRadioBars(
    accent: Color,
    accentSecondary: Color,
    modifier: Modifier = Modifier
) {
    // Throttled ~12 FPS coroutine phase step read strictly inside drawWithCache onDrawBehind (0 recompositions/s),
    // gated to Lifecycle.State.STARTED AND LocalDashboardActive so backgrounded Activity or opaque overlays
    // (NightHighwayOverlay / AppDrawer / Customizer) produce 0 Main-Looper animation ticks/frames.
    val lifecycleOwner = LocalLifecycleOwner.current
    val dashboardActive = LocalDashboardActive.current
    val wavePhaseState = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(lifecycleOwner, dashboardActive) {
        if (!dashboardActive) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(RADIO_WAVE_FRAME_MS)
                var next = wavePhaseState.floatValue + RADIO_WAVE_STEP_RAD
                if (next >= (2.0 * PI).toFloat()) next -= (2.0 * PI).toFloat()
                wavePhaseState.floatValue = next
            }
        }
    }
    Spacer(
        modifier = modifier
            .graphicsLayer()
            .drawWithCache {
                val barCount = 11
                val gap = size.width / barCount
                val xs = FloatArray(barCount) { i -> i * gap + gap * 0.5f }
                val h = size.height
                val secondaryCol = accentSecondary.copy(alpha = 0.78f)
                onDrawBehind {
                    val phase = wavePhaseState.floatValue
                    for (i in 0 until barCount) {
                        val amp = 0.32f + 0.65f * ((sin(phase + i * 0.65f) + 1f) * 0.5f)
                        val barH = h * amp
                        val x = xs[i]
                        drawLine(
                            color = if (i % 3 == 0) accent else secondaryCol,
                            start = Offset(x, h),
                            end = Offset(x, h - barH),
                            strokeWidth = 4.5f
                        )
                    }
                }
            }
    )
}

@Composable
private fun StaticRadioBars(
    accent: Color,
    accentSecondary: Color,
    modifier: Modifier = Modifier
) {
    Spacer(
        modifier = modifier.drawWithCache {
            val barCount = 11
            val gap = size.width / barCount
            val xs = FloatArray(barCount) { i -> i * gap + gap * 0.5f }
            val heights = FloatArray(barCount) { i ->
                size.height * (0.24f + if (i % 2 == 0) 0.14f else 0.05f)
            }
            val h = size.height
            val primaryCol = accent.copy(alpha = 0.65f)
            val secondaryCol = accentSecondary.copy(alpha = 0.45f)
            onDrawBehind {
                for (i in 0 until barCount) {
                    val x = xs[i]
                    drawLine(
                        color = if (i % 3 == 0) primaryCol else secondaryCol,
                        start = Offset(x, h),
                        end = Offset(x, h - heights[i]),
                        strokeWidth = 4.5f
                    )
                }
            }
        }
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
 * hardware Play/Mute toggle (`xy.android.radio.isplay`), freeze-free station stepping,
 * and 4 editable persistent FM presets (tap to tune, long-press to save current station).
 */
@Composable
fun BigRadioCard(
    radio: RadioState,
    actions: RadioActions,
    modifier: Modifier = Modifier,
    customLabels: Map<Int, String> = emptyMap()
) {
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    var tier by remember { mutableStateOf(RadioCardTier()) }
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
            val wDp = sz.width / density
            val hDp = sz.height / density
            val next = RadioCardTier(
                compact = hDp < 168f,
                tightCompact = hDp < 156f,
                veryCompact = hDp < 150f,
                ultraCompact = hDp < 105f,
                narrow = wDp < 275f,
                ultraNarrow = wDp < 210f
            )
            if (next != tier) tier = next
        }
    ) {
        val pad = when {
            tier.ultraCompact || tier.veryCompact -> 6.dp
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
        tier.ultraCompact -> 18.sp
        tier.veryCompact || tier.narrow -> 23.sp
        tier.compact -> 27.sp
        else -> 31.sp
    }
    val waveHeight = if (tier.veryCompact) 22.dp else if (tier.compact) 28.dp else 34.dp
    val waveWidth = if (tier.veryCompact) 62.dp else 78.dp
    val playBtnMinH = if (tier.ultraCompact) 32.dp else if (tier.veryCompact) 38.dp else 42.dp
    val playBtnMinW = 42.dp

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .shapeClickable(SHAPE_10) { onOpenRadioApp() },
            verticalAlignment = Alignment.Bottom
        ) {
            Column {
                if (!tier.veryCompact) {
                    val caption = when {
                        savedSlotIndex >= 0 -> "СОХРАНЕНО • P${savedSlotIndex + 1}"
                        stationHeader != null -> "FM • ${stationHeader.uppercase()}"
                        else -> "FM РАДИО"
                    }
                    LacettiText(
                        text = caption,
                        color = palette.accentText,
                        fontSize = 10.sp,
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
                        maxLines = 1
                    )
                    Spacer(Modifier.width(4.dp))
                    LacettiText(
                        text = if (tier.veryCompact) (stationHeader ?: "FM") else "MHz",
                        color = if (tier.veryCompact && stationHeader != null) palette.accentText else palette.textSecondary,
                        fontSize = if (tier.veryCompact) 13.sp else 12.sp,
                        fontWeight = if (tier.veryCompact && stationHeader != null) FontWeight.ExtraBold else FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = if (tier.veryCompact) 2.dp else 4.dp)
                    )
                }
            }
        }

        Spacer(Modifier.width(6.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .widthIn(min = playBtnMinW)
                    .heightIn(min = playBtnMinH)
                    .background(
                        if (radio.isPlaying) palette.accent else palette.cardElevated,
                        SHAPE_10
                    )
                    .border(
                        1.dp,
                        if (radio.isPlaying) palette.accent else palette.cardBorder,
                        SHAPE_10
                    )
                    .shapeClickable(SHAPE_10) { onTogglePlay() }
                    .padding(horizontal = 10.dp, vertical = if (tier.veryCompact) 4.dp else 6.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(
                    text = if (radio.isPlaying) "❚❚" else "▶",
                    color = if (radio.isPlaying) palette.onAccent else palette.textHero,
                    fontSize = if (tier.veryCompact) 12.sp else 13.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            if (!tier.narrow) {
                val waveMod = Modifier
                    .width(waveWidth)
                    .height(waveHeight)
                    .shapeClickable(SHAPE_8) { onTogglePlay() }
                if (radio.isPlaying) {
                    AnimatedRadioBars(palette.accent, palette.accentSecondary, waveMod)
                } else {
                    StaticRadioBars(palette.accent, palette.accentSecondary, waveMod)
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
    val presetPadV = if (tier.veryCompact) 4.dp else if (tier.compact) 4.dp else 5.dp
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
        tier.ultraCompact -> 34.dp
        tier.veryCompact -> 40.dp
        tier.tightCompact -> 42.dp
        tier.compact -> 44.dp
        else -> 50.dp
    }
    val dense = tier.veryCompact || tier.narrow
    val stepDownLabel = if (tier.ultraNarrow) "−" else "−0.1"
    val stepUpLabel = if (tier.ultraNarrow) "+" else "+0.1"
    val stepSp = if (tier.ultraNarrow) 16 else if (dense) 12 else 15
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (tier.ultraNarrow) 4.dp else if (dense) 5.dp else 8.dp)
    ) {
        LargeThumbButton("⏮", sizeDp = btnHeight, fontSizeSp = if (dense) 15 else 18, onClick = onSeekDown, modifier = Modifier.weight(1f))
        LargeThumbButton(stepDownLabel, sizeDp = btnHeight, fontSizeSp = stepSp, onClick = onStepDown, modifier = Modifier.weight(1f))
        LargeThumbButton(stepUpLabel, sizeDp = btnHeight, fontSizeSp = stepSp, onClick = onStepUp, modifier = Modifier.weight(1f))
        LargeThumbButton("⏭", sizeDp = btnHeight, fontSizeSp = if (dense) 15 else 18, onClick = onSeekUp, modifier = Modifier.weight(1f))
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
    val freqText = when {
        justSaved && narrow -> "✓$freqLabel"
        justSaved -> "✓ $freqLabel"
        else -> freqLabel
    }
    val showTwoLines = !veryCompact && stationLabel != null
    val minHeight = when {
        showTwoLines -> 38.dp
        veryCompact -> 30.dp
        else -> 34.dp
    }
    Box(
        modifier = modifier
            .heightIn(min = minHeight)
            .background(if (highlighted) palette.accent else palette.cardElevated, SHAPE_9)
            .border(1.dp, if (highlighted) palette.accent else palette.cardBorder, SHAPE_9)
            .shapeClickable(SHAPE_9, onLongClick = onSave, onClick = onSelect)
            .padding(horizontal = 4.dp, vertical = if (showTwoLines) 3.dp else padV),
        contentAlignment = Alignment.Center
    ) {
        if (showTwoLines) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                LacettiText(
                    text = freqText,
                    color = if (highlighted) palette.onAccent else palette.textHero,
                    fontSize = if (narrow) 10.5.sp else 12.sp,
                    fontWeight = FontWeight.ExtraBold,
                    softWrap = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LacettiText(
                    text = stationLabel!!,
                    color = if (highlighted) palette.onAccent else palette.textSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    softWrap = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            LacettiText(
                text = freqText,
                color = if (highlighted) palette.onAccent else palette.textPrimary,
                fontSize = if (veryCompact || narrow) 11.sp else 12.sp,
                fontWeight = FontWeight.ExtraBold,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
