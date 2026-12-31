package tools.hulauncher.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.automotive.VerifiedAppEntry
import tools.hulauncher.data.QuickApp
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.ScrollEdgeOverlay
import tools.hulauncher.ui.components.isValidScrollMaxValue
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP

private val AudioSheetShape = RoundedCornerShape(22.dp)
private val AudioCardShape = RoundedCornerShape(14.dp)
private val AudioPillShape = RoundedCornerShape(11.dp)
private val AudioBarShape = RoundedCornerShape(4.dp)
private val COLD_BOOT_CAP_OPTIONS = listOf(0, 30, 50, 70)

internal fun resolveZlinkAutostartPackage(
    installedPackages: Set<String>,
    selectedAutostartPackage: String?
): String = QuickApp.ZLINK.candidates.firstOrNull { it in installedPackages }
    ?: selectedAutostartPackage?.takeIf { sel -> QuickApp.ZLINK.candidates.any { it.equals(sel, ignoreCase = true) } }
    ?: QuickApp.ZLINK.candidates.first()

internal fun resolveAutostartCatalog(
    installedPackages: Set<String>,
    selectedAutostartPackage: String?
): List<VerifiedAppEntry> = PreferredAppBindings.VERIFIED_NAV_APPS +
    PreferredAppBindings.VERIFIED_AUDIO_APPS +
    listOf(VerifiedAppEntry(resolveZlinkAutostartPackage(installedPackages, selectedAutostartPackage), "ZLink / CarPlay", "link"))

/**
 * Universal Audio Mute / Volume Steppers / Opt-In Cold-Boot Safe Volume Cap + Opt-In Preferred
 * Navigation & Russian Music App Bindings sheet (verified Play Store package IDs only).
 */
@Composable
fun PreferredAppsAndAudioSheet(
    audioState: AudioVolumeState,
    coldBootCapPct: Int,
    preferredApps: PreferredAppsConfig,
    installedPackages: Set<String>,
    onToggleMute: () -> Unit,
    onStepVolume: (Int) -> Unit,
    onSetColdBootCapPct: (Int) -> Unit,
    onUpdatePreferredApps: (PreferredAppsConfig) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    driveLockActive: Boolean = false,
    onDriveLockBlocked: () -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrollState = rememberScrollState()
    val normPrefs = remember(preferredApps) { preferredApps.normalized() }
    val autostartCatalog = remember(installedPackages, normPrefs.autostartPackage) {
        resolveAutostartCatalog(installedPackages, normPrefs.autostartPackage)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.modalScrim)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.modalCardBg, AudioSheetShape)
                .border(1.dp, palette.cardBorder, AudioSheetShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    LacettiText("Звук, Громкость и Выбор приложений", color = palette.textHero, fontSize = 15.5.sp, fontWeight = FontWeight.ExtraBold)
                    LacettiText("Быстрый Mute, защита от громкого старта и предпочитаемые Навигатор / Музыка", color = palette.textSecondary, fontSize = 11.sp)
                }
                Spacer(Modifier.width(8.dp))
                Row(
                    modifier = Modifier
                        .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                        .background(rememberAccentSheenBrush(palette), AudioPillShape)
                        .border(1.dp, palette.accent, AudioPillShape)
                        .shapeClickable(AudioPillShape, role = Role.Button, contentDescription = "Закрыть настройки звука и приложений") { onClose() }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                    LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                        .then(if (isValidScrollMaxValue(scrollState.maxValue)) Modifier.padding(end = 6.dp) else Modifier),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AudioVolumeControlCard(
                        audioState = audioState,
                        coldBootCapPct = coldBootCapPct,
                        driveLockActive = driveLockActive,
                        onToggleMute = onToggleMute,
                        onStepVolume = onStepVolume,
                        onSetColdBootCapPct = { pct ->
                            if (driveLockActive) onDriveLockBlocked() else onSetColdBootCapPct(pct)
                        }
                    )

                    PreferredAppCategoryCard(
                        title = "Предпочитаемый Навигатор (кнопка «Карты»)",
                        subtitle = if (driveLockActive) "Выбор приложений доступен на стоянке" else "По умолчанию: автопоиск Яндекс Карты / Навигатор / 2ГИС / OsmAnd / Organic Maps / CoMaps / Magic Earth",
                        selectedPackage = normPrefs.navigationPackage,
                        catalog = PreferredAppBindings.VERIFIED_NAV_APPS,
                        installedPackages = installedPackages,
                        driveLockActive = driveLockActive,
                        onSelectPackage = { pkg ->
                            if (driveLockActive) onDriveLockBlocked() else onUpdatePreferredApps(normPrefs.copy(navigationPackage = pkg))
                        }
                    )

                    PreferredAppCategoryCard(
                        title = "Предпочитаемая Музыка (кнопка «Музыка»)",
                        subtitle = if (driveLockActive) "Выбор приложений доступен на стоянке" else "По умолчанию: автопоиск Яндекс Музыка / Звук / AIMP / Poweramp / Spotify",
                        selectedPackage = normPrefs.musicPackage,
                        catalog = PreferredAppBindings.VERIFIED_AUDIO_APPS,
                        installedPackages = installedPackages,
                        driveLockActive = driveLockActive,
                        onSelectPackage = { pkg ->
                            if (driveLockActive) onDriveLockBlocked() else onUpdatePreferredApps(normPrefs.copy(musicPackage = pkg))
                        }
                    )

                    PreferredAppCategoryCard(
                        title = "Автостарт при запуске ГУ",
                        subtitle = if (driveLockActive) "Выбор автостарта доступен на стоянке" else "Приоритетнее штатного автостарта • «Авто» использует общую настройку",
                        selectedPackage = normPrefs.autostartPackage,
                        catalog = autostartCatalog,
                        installedPackages = installedPackages,
                        driveLockActive = driveLockActive,
                        onSelectPackage = { pkg ->
                            if (driveLockActive) onDriveLockBlocked() else onUpdatePreferredApps(normPrefs.copy(autostartPackage = pkg))
                        }
                    )
                }
                ScrollEdgeOverlay(scrollState, palette.modalCardBg, palette.accentText, Modifier.matchParentSize())
            }
        }
    }
}

@Composable
private fun AudioVolumeControlCard(
    audioState: AudioVolumeState,
    coldBootCapPct: Int,
    driveLockActive: Boolean,
    onToggleMute: () -> Unit,
    onStepVolume: (Int) -> Unit,
    onSetColdBootCapPct: (Int) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val fillFrac = (audioState.volumePct / 100f).coerceIn(0f, 1f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, AudioCardShape)
            .border(1.dp, palette.cardBorder, AudioCardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LacettiText(
                    text = if (audioState.isMuted) "Звук мультимедиа: ВЫКЛ (Mute)" else "Громкость мультимедиа: ${audioState.volumePct}% (${audioState.currentIndex}/${audioState.maxIndex})",
                    color = if (audioState.isMuted) palette.warning else palette.textHero,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    tabularNums = true
                )
                val trackBg = if (palette.isNight) palette.backgroundDeep else palette.cardBg
                val fillCol = if (audioState.isMuted) palette.warning else palette.accentText
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .background(trackBg, AudioBarShape)
                        .border(1.dp, palette.interactiveControlBorder, AudioBarShape)
                ) {
                    if (fillFrac > 0.01f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(fillFrac)
                                .fillMaxHeight()
                                .background(fillCol, AudioBarShape)
                        )
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                AudioChoicePill(if (audioState.isMuted) "Вкл. звук" else "Без звука", selected = audioState.isMuted, minWidthDp = 92) {
                    onToggleMute()
                }
                AudioChoicePill("−", selected = false, minWidthDp = 52) { onStepVolume(-1) }
                AudioChoicePill("+", selected = false, minWidthDp = 52) { onStepVolume(+1) }
            }
        }

        WrapChipLayout(
            modifier = Modifier.fillMaxWidth(),
            horizontalSpacing = 6.dp,
            verticalSpacing = 6.dp
        ) {
            LacettiText(
                "Лимит громкости при старте ГУ:",
                color = palette.textSecondary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold
            )
            for (pct in COLD_BOOT_CAP_OPTIONS) {
                val label = if (pct == 0) "Выкл" else "≤ $pct%"
                AudioChoicePill(label, selected = coldBootCapPct == pct, enabled = true, visuallyDisabled = driveLockActive) { onSetColdBootCapPct(pct) }
            }
        }
    }
}

@Composable
private fun PreferredAppCategoryCard(
    title: String,
    subtitle: String,
    selectedPackage: String?,
    catalog: List<VerifiedAppEntry>,
    installedPackages: Set<String>,
    driveLockActive: Boolean,
    onSelectPackage: (String?) -> Unit
) {
    val palette = LocalLacettiPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, AudioCardShape)
            .border(1.dp, palette.cardBorder, AudioCardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            LacettiText(title, color = palette.textHero, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
            LacettiText(subtitle, color = palette.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        WrapChipLayout(
            modifier = Modifier.fillMaxWidth(),
            horizontalSpacing = 6.dp,
            verticalSpacing = 6.dp
        ) {
            AudioChoicePill("Авто", selected = selectedPackage == null, enabled = true, visuallyDisabled = driveLockActive) { onSelectPackage(null) }
            for (entry in catalog) {
                val installed = entry.packageName in installedPackages
                val active = selectedPackage == entry.packageName
                val chipLabel = if (installed) entry.displayNameRu else "${entry.displayNameRu} (нет)"
                val available = installed || active
                AudioChoicePill(
                    label = chipLabel,
                    selected = active,
                    enabled = available,
                    visuallyDisabled = driveLockActive || !available
                ) { onSelectPackage(entry.packageName) }
            }
        }
    }
}

@Composable
private fun WrapChipLayout(
    modifier: Modifier = Modifier,
    horizontalSpacing: Dp = 6.dp,
    verticalSpacing: Dp = 6.dp,
    content: @Composable () -> Unit
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val hGap = horizontalSpacing.roundToPx()
        val vGap = verticalSpacing.roundToPx()
        val maxW = constraints.maxWidth
        val childConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val rows = ArrayList<MutableList<androidx.compose.ui.layout.Placeable>>(4)
        val rowHeights = ArrayList<Int>(4)
        var currentRow = ArrayList<androidx.compose.ui.layout.Placeable>()
        var rowW = 0
        var rowH = 0
        for (m in measurables) {
            val p = m.measure(childConstraints)
            val addW = if (currentRow.isEmpty()) p.width else hGap + p.width
            if (currentRow.isNotEmpty() && rowW + addW > maxW) {
                rows.add(currentRow)
                rowHeights.add(rowH)
                currentRow = ArrayList()
                rowW = 0
                rowH = 0
            }
            if (currentRow.isNotEmpty()) rowW += hGap
            currentRow.add(p)
            rowW += p.width
            if (p.height > rowH) rowH = p.height
        }
        if (currentRow.isNotEmpty()) {
            rows.add(currentRow)
            rowHeights.add(rowH)
        }
        val totalH = rowHeights.sum() + if (rows.size > 1) (rows.size - 1) * vGap else 0
        layout(maxW, totalH.coerceIn(constraints.minHeight, constraints.maxHeight)) {
            var y = 0
            for (r in rows.indices) {
                val rh = rowHeights[r]
                var x = 0
                for (p in rows[r]) {
                    p.placeRelative(x, y + (rh - p.height) / 2)
                    x += p.width + hGap
                }
                y += rh + vGap
            }
        }
    }
}

@Composable
private fun AudioChoicePill(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    visuallyDisabled: Boolean = !enabled,
    minWidthDp: Int = 64,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val muted = !enabled || visuallyDisabled
    Box(
        modifier = Modifier
            .widthIn(min = minWidthDp.dp)
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (selected && !muted) palette.accentSoft else palette.cardBg, AudioPillShape)
            .border(
                if (selected && !muted) 1.5.dp else 1.dp,
                when {
                    muted -> palette.cardBorder
                    selected -> palette.accent
                    else -> palette.interactiveControlBorder
                },
                AudioPillShape
            )
            .shapeClickable(AudioPillShape, enabled = enabled, role = Role.Button, contentDescription = label, selected = selected) { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (muted) palette.textMuted else if (selected) palette.accentText else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            tabularNums = true
        )
    }
}
