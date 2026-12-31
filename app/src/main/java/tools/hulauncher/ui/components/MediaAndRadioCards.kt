package tools.hulauncher.ui.components

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.service.MediaState
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.roundToLong

private val MEDIA_SHAPE_14 = RoundedCornerShape(14.dp)
private val MEDIA_SHAPE_12 = RoundedCornerShape(12.dp)
private val MEDIA_SHAPE_10 = RoundedCornerShape(10.dp)
private val MEDIA_SHAPE_8 = RoundedCornerShape(8.dp)
private const val OPTIMISTIC_PLAY_HOLD_MS = 1_500L
private const val MEDIA_SKIP_CUE_MS = 900L

internal fun canUseOptimisticPlayToggle(media: MediaState): Boolean =
    media.hasActiveSession || media.title != MediaState.DEFAULT_TITLE

internal fun computeOptimisticToggleAnchor(
    media: MediaState,
    wasPlaying: Boolean,
    toggleMonoMs: Long
): Pair<Long, Long> {
    val frozenPosMs = estimatePlaybackPositionMs(
        positionMs = media.positionMs,
        durationMs = media.durationMs,
        updatedAtMonoMs = media.positionUpdatedAtMonoMs,
        playbackSpeed = media.playbackSpeed,
        isPlaying = wasPlaying,
        nowMonoMs = toggleMonoMs
    )
    return frozenPosMs to toggleMonoMs
}

internal fun computeNextOptimisticToggleAnchor(
    media: MediaState,
    effectivePosMs: Long,
    effectiveUpdatedAtMonoMs: Long,
    wasPlaying: Boolean,
    toggleMonoMs: Long
): Pair<Long, Long> = computeOptimisticToggleAnchor(
    media = media.copy(positionMs = effectivePosMs, positionUpdatedAtMonoMs = effectiveUpdatedAtMonoMs),
    wasPlaying = wasPlaying,
    toggleMonoMs = toggleMonoMs
)

internal fun resolveMediaArtistDisplay(media: MediaState): Pair<String, Boolean> =
    resolveMediaArtistDisplay(media, isLowRamDevice = false)

internal fun resolveMediaArtistDisplay(media: MediaState, isLowRamDevice: Boolean): Pair<String, Boolean> {
    val missingNotifHint = !media.listenerConnected && !media.hasActiveSession &&
        (media.artist.isBlank() || media.artist == MediaState.DEFAULT_ARTIST)
    if (missingNotifHint) {
        return if (isLowRamDevice) {
            "BT Audio / FM • Нажмите для выбора плеера" to false
        } else {
            "Нет доступа к уведомлениям • Откройте плеер" to true
        }
    }
    return media.artist.ifBlank { "Нажмите для выбора музыки" } to false
}

@Immutable
internal data class MediaVerticalLayout(
    val padDp: Float,
    val headerChipMinHDp: Float,
    val artSizeDp: Float,
    val trackPadVDp: Float,
    val titleSp: Float,
    val artistSp: Float,
    val btnHeightDp: Float,
    val playBtnHeightDp: Float,
    val iconSizeDp: Float,
    val playIconSizeDp: Float
)

internal fun resolveMediaVerticalLayout(
    tier: MediaCardTier,
    hasProgress: Boolean,
    fontScale: Float = 1f
): MediaVerticalLayout {
    val fs = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
    val largeFont = fs >= 1.2f
    val narrowLarge = tier.narrow && fs >= 1.25f
    return when {
        tier.microCompact -> MediaVerticalLayout(4f, 0f, 22f, 0f, 11f, 10.5f, 26f, 28f, 13f, 14f)
        tier.ultraCompact -> MediaVerticalLayout(
            5f, 0f, 26f, 0f,
            if (largeFont) 11f else 12.5f, if (largeFont) 9.5f else 10.5f,
            30f, 32f, 15f, 16f
        )
        tier.veryCompact -> MediaVerticalLayout(
            4f, if (hasProgress) 22f else 24f, if (hasProgress) 24f else 26f, 0f,
            if (hasProgress && largeFont) 10f else if (narrowLarge) 10.5f else if (largeFont) 11f else if (hasProgress) 11.5f else 12.5f,
            if (hasProgress && largeFont) 8.5f else if (largeFont || hasProgress) 9.5f else 10.5f,
            if (hasProgress && largeFont) 26f else if (hasProgress) 28f else if (largeFont) 30f else 34f,
            if (hasProgress && largeFont) 28f else if (hasProgress) 30f else if (largeFont) 32f else 36f,
            15f, 17f
        )
        tier.compact -> MediaVerticalLayout(
            7f, if (hasProgress || largeFont) 30f else 34f,
            if (hasProgress || largeFont) 36f else 40f, 0f,
            if (narrowLarge) 13f else if (largeFont) 13.5f else 15.5f,
            if (largeFont) 10.5f else 12f,
            if (hasProgress || largeFont) 42f else 46f,
            if (hasProgress || largeFont) 44f else 48f,
            19f, 21f
        )
        else -> MediaVerticalLayout(
            10f, 34f, if (largeFont) 44f else 48f, if (largeFont) 0f else 2f,
            if (narrowLarge) 15f else if (largeFont) 16f else 18.5f,
            if (largeFont) 11.5f else 13f,
            if (largeFont) 46f else 50f,
            if (largeFont) 48f else 52f,
            20f, 22f
        )
    }
}

internal fun estimatePlaybackPositionMs(
    positionMs: Long,
    durationMs: Long,
    updatedAtMonoMs: Long,
    playbackSpeed: Float,
    isPlaying: Boolean,
    nowMonoMs: Long
): Long {
    val safeDur = durationMs.coerceAtLeast(0L)
    val basePos = positionMs.coerceAtLeast(0L)
    if (safeDur <= 0L) return basePos
    if (!isPlaying || updatedAtMonoMs <= 0L) return basePos.coerceAtMost(safeDur)
    val elapsed = (nowMonoMs - updatedAtMonoMs).coerceAtLeast(0L)
    val speed = if (playbackSpeed.isFinite() && playbackSpeed > 0f) playbackSpeed.coerceIn(0.25f, 4f) else 1f
    return (basePos + (elapsed * speed.toDouble()).roundToLong()).coerceIn(0L, safeDur)
}

internal fun shouldContinueMediaProgressTick(
    positionMs: Long,
    durationMs: Long,
    updatedAtMonoMs: Long,
    playbackSpeed: Float,
    isPlaying: Boolean,
    nowMonoMs: Long
): Boolean {
    if (!isPlaying || durationMs <= 0L) return false
    return estimatePlaybackPositionMs(positionMs, durationMs, updatedAtMonoMs, playbackSpeed, true, nowMonoMs) < durationMs
}

internal fun shouldShowMediaFmChip(
    cardWidthDp: Float,
    showFmToggle: Boolean,
    narrow: Boolean
): Boolean {
    val safeW = if (cardWidthDp.isFinite() && cardWidthDp > 0f) cardWidthDp else 260f
    return safeW >= 190f && (showFmToggle || !narrow)
}

internal fun computeMediaProgressFraction(
    positionMs: Long,
    durationMs: Long,
    updatedAtMonoMs: Long,
    playbackSpeed: Float,
    isPlaying: Boolean,
    nowMonoMs: Long
): Float {
    if (durationMs <= 0L) return 0f
    val est = estimatePlaybackPositionMs(positionMs, durationMs, updatedAtMonoMs, playbackSpeed, isPlaying, nowMonoMs)
    return (est.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
}

internal fun formatTrackTimeMmSs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1_000L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return if (sec < 10L) "$min:0$sec" else "$min:$sec"
}

enum class MediaCardStyle {
    GLASS,
    TEYES_GRADIENT
}

internal sealed interface MediaInfoClickTarget {
    data object OpenBluetoothAudio : MediaInfoClickTarget
    data class OpenSourceApp(val packageName: String) : MediaInfoClickTarget
    data object OpenYandexMusic : MediaInfoClickTarget
}

internal fun resolveMediaInfoClickTarget(media: MediaState): MediaInfoClickTarget = when {
    media.isBluetoothSource || media.sourceLabel.equals("Bluetooth Audio", ignoreCase = true) ->
        MediaInfoClickTarget.OpenBluetoothAudio
    media.sourcePackage.isNotBlank() ->
        MediaInfoClickTarget.OpenSourceApp(media.sourcePackage)
    else ->
        MediaInfoClickTarget.OpenYandexMusic
}

@Immutable
internal data class MediaCardTier(
    val compact: Boolean = false,
    val veryCompact: Boolean = false,
    val ultraCompact: Boolean = false,
    val microCompact: Boolean = false,
    val narrow: Boolean = false
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): MediaCardTier = MediaCardTier(
            compact = hDp < 176f,
            veryCompact = hDp < 152f,
            ultraCompact = hDp < 104f,
            microCompact = hDp < 80f,
            narrow = wDp < 290f
        )

        fun seedForSize(size: WidgetSize?): MediaCardTier = when (size) {
            WidgetSize.S -> MediaCardTier(compact = true, veryCompact = true, narrow = true)
            WidgetSize.M -> MediaCardTier(compact = true)
            WidgetSize.L, null -> MediaCardTier()
        }
    }
}

/**
 * Adaptive thumb-friendly Media Player widget with optically centered geometric vector transport
 * controls (46–56dp standard, micro-height tier below 80dp), safe pre-rounded artwork (zero Compose
 * `.clip()` FBO passes), and BT Audio + Yandex Music launchers.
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
    style: MediaCardStyle = MediaCardStyle.GLASS,
    initialSize: WidgetSize? = null,
    preferredMusicPackage: String? = null,
    showFmToggle: Boolean = false,
    fmPlaying: Boolean = false,
    onToggleFm: (() -> Unit)? = null,
    isLowRamDevice: Boolean? = null
) {
    val palette = LocalLacettiPalette.current
    val densityLocal = LocalDensity.current
    val density = densityLocal.density
    val fontScale = densityLocal.fontScale
    val ctx = LocalContext.current
    val lowRam = isLowRamDevice ?: remember(ctx) {
        runCatching { (ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true }.getOrDefault(false)
    }
    val dashboardActive = LocalDashboardActive.current
    val isTeyes = style == MediaCardStyle.TEYES_GRADIENT
    var tier by remember { mutableStateOf(MediaCardTier.seedForSize(initialSize)) }
    var cardWidthDp by remember { mutableFloatStateOf(260f) }
    var optimisticPlaying by remember { mutableStateOf<Boolean?>(null) }
    var optimisticAnchor by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    var optimisticToken by remember { mutableIntStateOf(0) }
    var skipCueRu by remember { mutableStateOf<String?>(null) }
    var skipCueToken by remember { mutableIntStateOf(0) }
    LaunchedEffect(media.title, media.sourcePackage, media.sourceLabel) {
        optimisticPlaying = null
        optimisticAnchor = null
        skipCueRu = null
    }
    LaunchedEffect(media.isPlaying, media.hasActiveSession) {
        if (optimisticPlaying != null && media.isPlaying == optimisticPlaying) {
            optimisticPlaying = null
            optimisticAnchor = null
        }
    }
    LaunchedEffect(optimisticToken) {
        if (optimisticToken > 0) {
            delay(OPTIMISTIC_PLAY_HOLD_MS)
            optimisticPlaying = null
            optimisticAnchor = null
        }
    }
    LaunchedEffect(skipCueToken) {
        if (skipCueToken > 0) {
            delay(MEDIA_SKIP_CUE_MS)
            skipCueRu = null
        }
    }
    val effectivePlaying = optimisticPlaying ?: media.isPlaying
    val effectivePosMs = optimisticAnchor?.first ?: media.positionMs
    val effectiveUpdatedAtMonoMs = optimisticAnchor?.second ?: media.positionUpdatedAtMonoMs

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
            if (sz.width > 0 && sz.height > 0) {
                val wDp = sz.width / density
                if (kotlin.math.abs(wDp - cardWidthDp) >= 1f) cardWidthDp = wDp
                val next = MediaCardTier.fromDp(wDp, sz.height / density)
                if (next != tier) tier = next
            }
        },
        backgroundBrush = gradientBrush,
        borderColor = if (isTeyes && effectivePlaying) palette.accent.copy(alpha = 0.45f) else null
    ) {
        val veryCompact = tier.veryCompact
        val ultraCompact = tier.ultraCompact
        val microCompact = tier.microCompact
        val narrow = tier.narrow
        val hasProgress = !ultraCompact && !microCompact && media.durationMs > 0L
        val mLayout = resolveMediaVerticalLayout(tier, hasProgress, fontScale)
        val pad = mLayout.padDp.dp
        val hPad = maxOf(mLayout.padDp, if (microCompact) 5f else 7f).dp
        val artSize = mLayout.artSizeDp.dp
        val btnHeight = mLayout.btnHeightDp.dp
        val playBtnHeight = mLayout.playBtnHeightDp.dp
        val titleSp = mLayout.titleSp.sp
        val artistSp = mLayout.artistSp.sp
        val iconSize = mLayout.iconSizeDp.dp
        val playIconSize = mLayout.playIconSizeDp.dp

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = hPad, vertical = pad),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            if (!ultraCompact) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f, fill = false),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (effectivePlaying) {
                            Box(Modifier.size(6.dp).background(palette.accent, CircleShape))
                        }
                        val sourceHeader = when {
                            skipCueRu != null -> "${media.sourceLabel.uppercase()} • $skipCueRu"
                            media.hasActiveSession && !effectivePlaying -> "${media.sourceLabel.uppercase()} • ПАУЗА"
                            else -> media.sourceLabel.uppercase()
                        }
                        LacettiText(
                            text = sourceHeader,
                            color = palette.accentText,
                            fontSize = if (veryCompact) 10.5.sp else 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.6.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val safePreferredMusicPkg = PreferredAppsConfig.sanitizePackage(preferredMusicPackage)
                        val primaryMusicLabel = PreferredAppBindings.resolveMusicChipLabelRu(safePreferredMusicPkg, narrow)
                        val primaryMusicActive = if (safePreferredMusicPkg != null) {
                            media.sourcePackage.equals(safePreferredMusicPkg, ignoreCase = true)
                        } else {
                            media.sourcePackage.contains("yandex.music", ignoreCase = true)
                        }
                        SourcePillChip(
                            label = primaryMusicLabel,
                            active = primaryMusicActive,
                            compact = veryCompact,
                            minChipHeight = mLayout.headerChipMinHDp.dp,
                            onClick = onOpenYandexMusic
                        )
                        SourcePillChip(
                            label = if (narrow) "BT" else "BT Audio",
                            active = media.isBluetoothSource,
                            compact = veryCompact,
                            minChipHeight = mLayout.headerChipMinHDp.dp,
                            onClick = onOpenBluetoothAudio
                        )
                        if (onToggleFm != null && shouldShowMediaFmChip(cardWidthDp, showFmToggle, narrow)) {
                            SourcePillChip(
                                label = "FM",
                                active = fmPlaying,
                                compact = veryCompact,
                                minChipHeight = mLayout.headerChipMinHDp.dp,
                                onClick = onToggleFm
                            )
                        }
                    }
                }
            }

            // Track Info + Safe Artwork (zero .clip() FBO pass, recycled-bitmap guarded)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .shapeClickable(
                        shape = MEDIA_SHAPE_12,
                        role = Role.Button,
                        contentDescription = "Открыть источник музыки: ${media.sourceLabel}"
                    ) {
                        when (val target = resolveMediaInfoClickTarget(media)) {
                            MediaInfoClickTarget.OpenBluetoothAudio -> onOpenBluetoothAudio()
                            is MediaInfoClickTarget.OpenSourceApp -> onOpenSourceApp(target.packageName)
                            MediaInfoClickTarget.OpenYandexMusic -> onOpenYandexMusic()
                        }
                    }
                    .padding(vertical = mLayout.trackPadVDp.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val safeArt = media.artwork?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
                val artBitmap = remember(safeArt) { safeArt?.asImageBitmap() }
                val artShape = if (veryCompact) MEDIA_SHAPE_10 else MEDIA_SHAPE_14
                Box(
                    modifier = Modifier
                        .size(artSize)
                        .background(if (isTeyes) palette.cardElevated else palette.accentSoft, artShape)
                        .border(1.dp, palette.accent.copy(alpha = 0.35f), artShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (artBitmap != null) {
                        Image(
                            bitmap = artBitmap,
                            contentDescription = "Обложка трека",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        CockpitVectorIcon(
                            icon = CockpitIcon.MUSIC_NOTE,
                            tint = palette.accentText,
                            size = if (microCompact) 13.dp else if (veryCompact) 16.dp else 22.dp
                        )
                    }
                }
                Spacer(Modifier.width(if (microCompact) 6.dp else if (veryCompact) 8.dp else 10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    LacettiText(
                        text = media.title,
                        color = palette.textHero,
                        fontSize = titleSp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!microCompact) {
                        val (artistText, isMissingPermissionWarning) = resolveMediaArtistDisplay(media, lowRam)
                        val artistMaxLines = if (!veryCompact && !ultraCompact && !microCompact && media.durationMs <= 0L && fontScale < 1.25f) 2 else 1
                        LacettiText(
                            text = artistText,
                            color = if (isMissingPermissionWarning) palette.warning else palette.textSecondary,
                            fontSize = artistSp,
                            fontWeight = if (isMissingPermissionWarning) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = artistMaxLines,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (!ultraCompact && !microCompact && media.durationMs > 0L) {
                MediaProgressLeaf(
                    positionMs = effectivePosMs,
                    durationMs = media.durationMs,
                    positionUpdatedAtMonoMs = effectiveUpdatedAtMonoMs,
                    playbackSpeed = media.playbackSpeed,
                    effectivePlaying = effectivePlaying,
                    dashboardActive = dashboardActive,
                    veryCompact = veryCompact,
                    trackColor = palette.cardBorder,
                    fillColor = palette.accent,
                    timeColor = palette.textMuted
                )
            }

            // Large adaptive optically-centered vector transport controls
            val transportGap = if (microCompact) 4.dp else if (veryCompact) 6.dp else 10.dp
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(transportGap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LargeThumbIconButton(
                    icon = CockpitIcon.PREV_TRACK,
                    contentDesc = "Предыдущий трек",
                    sizeDp = btnHeight,
                    iconSize = iconSize,
                    siblingGap = transportGap,
                    onClick = {
                        if (canUseOptimisticPlayToggle(media)) {
                            skipCueRu = "◂ ПРЕД."
                            skipCueToken++
                        }
                        onPrev()
                    },
                    modifier = Modifier.weight(1f)
                )
                LargeThumbIconButton(
                    icon = if (effectivePlaying) CockpitIcon.PAUSE else CockpitIcon.PLAY,
                    contentDesc = if (effectivePlaying) "Пауза" else "Воспроизвести",
                    sizeDp = playBtnHeight,
                    iconSize = playIconSize,
                    primary = true,
                    siblingGap = transportGap,
                    onClick = {
                        if (canUseOptimisticPlayToggle(media)) {
                            val toggleMono = SystemClock.elapsedRealtime()
                            optimisticAnchor = computeNextOptimisticToggleAnchor(
                                media = media,
                                effectivePosMs = effectivePosMs,
                                effectiveUpdatedAtMonoMs = effectiveUpdatedAtMonoMs,
                                wasPlaying = effectivePlaying,
                                toggleMonoMs = toggleMono
                            )
                            optimisticPlaying = !effectivePlaying
                            optimisticToken++
                        }
                        onPlayPause()
                    },
                    modifier = Modifier.weight(1.25f)
                )
                LargeThumbIconButton(
                    icon = CockpitIcon.NEXT_TRACK,
                    contentDesc = "Следующий трек",
                    sizeDp = btnHeight,
                    iconSize = iconSize,
                    siblingGap = transportGap,
                    onClick = {
                        if (canUseOptimisticPlayToggle(media)) {
                            skipCueRu = "СЛЕД. ▸"
                            skipCueToken++
                        }
                        onNext()
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun MediaProgressLeaf(
    positionMs: Long,
    durationMs: Long,
    positionUpdatedAtMonoMs: Long,
    playbackSpeed: Float,
    effectivePlaying: Boolean,
    dashboardActive: Boolean,
    veryCompact: Boolean,
    trackColor: Color,
    fillColor: Color,
    timeColor: Color
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowMonoMs by remember(positionUpdatedAtMonoMs, positionMs) {
        mutableLongStateOf(if (positionUpdatedAtMonoMs > 0L) positionUpdatedAtMonoMs else SystemClock.elapsedRealtime())
    }
    LaunchedEffect(lifecycleOwner, dashboardActive, effectivePlaying, durationMs, positionUpdatedAtMonoMs, positionMs, playbackSpeed) {
        if (dashboardActive && effectivePlaying && durationMs > 0L) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val now = SystemClock.elapsedRealtime()
                    nowMonoMs = now
                    if (!shouldContinueMediaProgressTick(positionMs, durationMs, positionUpdatedAtMonoMs, playbackSpeed, true, now)) break
                    delay(1_000L)
                }
            }
        }
    }
    val estPosMs = estimatePlaybackPositionMs(
        positionMs = positionMs,
        durationMs = durationMs,
        updatedAtMonoMs = positionUpdatedAtMonoMs,
        playbackSpeed = playbackSpeed,
        isPlaying = effectivePlaying,
        nowMonoMs = nowMonoMs
    )
    val progressFrac = (estPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Spacer(
            modifier = Modifier
                .weight(1f)
                .height(3.dp)
                .drawWithCache {
                    val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                    onDrawBehind {
                        drawRoundRect(trackColor, Offset.Zero, size, radius)
                        if (progressFrac > 0.005f) {
                            drawRoundRect(fillColor, Offset.Zero, Size(size.width * progressFrac, size.height), radius)
                        }
                    }
                }
        )
        if (!veryCompact) {
            LacettiText(
                text = "${formatTrackTimeMmSs(estPosMs)} / ${formatTrackTimeMmSs(durationMs)}",
                color = timeColor,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                tabularNums = true
            )
        }
    }
}

@Composable
private fun SourcePillChip(
    label: String,
    active: Boolean,
    compact: Boolean = false,
    minChipHeight: Dp = if (compact) 26.dp else 34.dp,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val fontScale = LocalDensity.current.fontScale
    val chipShape = if (compact) MEDIA_SHAPE_8 else MEDIA_SHAPE_10
    val visualMinW = if (compact) 38.dp else CockpitMetrics.COMPACT_TOUCH_MIN_DP
    val vPad = if (compact) 2.dp else if (minChipHeight <= 30.dp) 3.dp else 5.dp
    val fontSp = when {
        compact && fontScale >= 1.2f -> 9.5.sp
        compact -> 10.5.sp
        fontScale >= 1.2f -> 11.sp
        else -> 12.sp
    }
    CompactTouchHitbox(
        shape = chipShape,
        minWidth = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
        minHeight = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
        role = Role.Button,
        contentDescription = label,
        selected = active,
        onClick = onClick
    ) { indMod ->
        Box(
            modifier = Modifier
                .widthIn(min = visualMinW)
                .heightIn(min = minChipHeight)
                .background(if (active) palette.accentSoft else palette.cardElevated, chipShape)
                .border(if (active) 1.5.dp else 1.dp, if (active) palette.accent else palette.interactiveControlBorder, chipShape)
                .then(indMod)
                .padding(horizontal = if (compact) 6.dp else 10.dp, vertical = vPad),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(
                text = label,
                color = if (active) palette.accentText else palette.textPrimary,
                fontSize = fontSp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}
