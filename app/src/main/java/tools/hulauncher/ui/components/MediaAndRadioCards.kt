package tools.hulauncher.ui.components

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.service.MediaState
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

internal fun resolveMediaArtistDisplay(media: MediaState): Pair<String, Boolean> {
    val missingNotifHint = !media.listenerConnected && !media.hasActiveSession &&
        (media.artist.isBlank() || media.artist == MediaState.DEFAULT_ARTIST)
    if (missingNotifHint) return "Нет доступа к уведомлениям • Откройте плеер" to true
    return media.artist.ifBlank { "Нажмите для выбора музыки" } to false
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
    onToggleFm: (() -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val dashboardActive = LocalDashboardActive.current
    val isTeyes = style == MediaCardStyle.TEYES_GRADIENT
    var tier by remember { mutableStateOf(MediaCardTier.seedForSize(initialSize)) }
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
                val next = MediaCardTier.fromDp(sz.width / density, sz.height / density)
                if (next != tier) tier = next
            }
        },
        backgroundBrush = gradientBrush,
        borderColor = if (isTeyes && effectivePlaying) palette.accent.copy(alpha = 0.45f) else null
    ) {
        val compact = tier.compact
        val veryCompact = tier.veryCompact
        val ultraCompact = tier.ultraCompact
        val microCompact = tier.microCompact
        val narrow = tier.narrow

        val pad = when {
            microCompact -> 4.dp
            ultraCompact -> 6.dp
            veryCompact -> 5.dp
            compact -> 10.dp
            else -> 14.dp
        }
        val artSize = when {
            microCompact -> 22.dp
            ultraCompact -> 26.dp
            veryCompact -> 30.dp
            compact -> 42.dp
            else -> 52.dp
        }
        val btnHeight = when {
            microCompact -> 26.dp
            ultraCompact -> 32.dp
            veryCompact -> 36.dp
            compact -> 48.dp
            else -> 54.dp
        }
        val playBtnHeight = when {
            microCompact -> 28.dp
            ultraCompact -> 34.dp
            veryCompact -> 38.dp
            compact -> 50.dp
            else -> 56.dp
        }
        val titleSp = when {
            microCompact -> 11.sp
            ultraCompact -> 12.5.sp
            veryCompact -> 13.5.sp
            compact -> 16.5.sp
            else -> 19.sp
        }
        val artistSp = when {
            microCompact -> 10.5.sp
            ultraCompact -> 10.5.sp
            veryCompact -> 10.5.sp
            compact -> 12.5.sp
            else -> 13.5.sp
        }
        val iconSize = when {
            microCompact -> 13.dp
            ultraCompact -> 15.dp
            veryCompact -> 16.dp
            else -> 20.dp
        }
        val playIconSize = when {
            microCompact -> 14.dp
            ultraCompact -> 16.dp
            veryCompact -> 18.dp
            else -> 22.dp
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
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
                            onClick = onOpenYandexMusic
                        )
                        SourcePillChip(
                            label = if (narrow) "BT" else "BT Audio",
                            active = media.isBluetoothSource,
                            compact = veryCompact,
                            onClick = onOpenBluetoothAudio
                        )
                        if (onToggleFm != null && (showFmToggle || !narrow)) {
                            SourcePillChip(
                                label = "FM",
                                active = fmPlaying,
                                compact = veryCompact,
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
                    .padding(vertical = if (microCompact || veryCompact) 0.dp else 2.dp),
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
                        val (artistText, isMissingPermissionWarning) = resolveMediaArtistDisplay(media)
                        LacettiText(
                            text = artistText,
                            color = if (isMissingPermissionWarning) palette.warning else palette.textSecondary,
                            fontSize = artistSp,
                            fontWeight = if (isMissingPermissionWarning) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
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
                        skipCueRu = "◂ ПРЕД."
                        skipCueToken++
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
                        skipCueRu = "СЛЕД. ▸"
                        skipCueToken++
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
    var nowMonoMs by remember(positionUpdatedAtMonoMs, positionMs) {
        mutableLongStateOf(if (positionUpdatedAtMonoMs > 0L) positionUpdatedAtMonoMs else SystemClock.elapsedRealtime())
    }
    LaunchedEffect(dashboardActive, effectivePlaying, durationMs, positionUpdatedAtMonoMs, positionMs) {
        if (dashboardActive && effectivePlaying && durationMs > 0L) {
            while (true) {
                nowMonoMs = SystemClock.elapsedRealtime()
                delay(1_000L)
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
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val chipShape = if (compact) MEDIA_SHAPE_8 else MEDIA_SHAPE_10
    CompactTouchHitbox(
        shape = chipShape,
        role = Role.Button,
        contentDescription = label,
        selected = active,
        onClick = onClick
    ) { indMod ->
        Box(
            modifier = Modifier
                .heightIn(min = if (compact) 28.dp else 38.dp)
                .background(if (active) palette.accentSoft else palette.cardElevated, chipShape)
                .border(if (active) 1.5.dp else 1.dp, if (active) palette.accent else palette.interactiveControlBorder, chipShape)
                .then(indMod)
                .padding(horizontal = if (compact) 8.dp else 10.dp, vertical = if (compact) 4.dp else 6.dp),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(
                text = label,
                color = if (active) palette.accentText else palette.textPrimary,
                fontSize = if (compact) 10.5.sp else 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}
