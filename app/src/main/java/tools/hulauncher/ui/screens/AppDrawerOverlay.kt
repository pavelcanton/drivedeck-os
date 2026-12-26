package tools.hulauncher.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import kotlin.math.abs

private val CloseBtnShape = RoundedCornerShape(14.dp)
private val DrawerCardShape = RoundedCornerShape(16.dp)
private val IconWellShape = RoundedCornerShape(14.dp)
private val FallbackIconShape = RoundedCornerShape(12.dp)
private val PageNavBtnShape = RoundedCornerShape(12.dp)

internal const val MAX_PINNED_REACHED_NOTICE_RU: String =
    "Закреплено максимум 8 приложений — снимите ★ с одного, чтобы закрепить другое"

internal fun isPinStarBlockedByCap(isPinned: Boolean, pinnedCount: Int): Boolean =
    !isPinned && pinnedCount >= SettingsBackupCodec.MAX_PINNED

/**
 * Isolates async icon-load emissions per `packageName` via `distinctUntilChanged()` so a single
 * decoded icon only updates that app's icon leaf instead of recomposing all 15 cards on a page (PERF-002).
 */
internal fun <T> observePackageIcon(
    iconRevision: StateFlow<Long>,
    lookupIcon: (String) -> T?,
    packageName: String
): Flow<T?> = iconRevision.map { lookupIcon(packageName) }.distinctUntilChanged()

internal fun formatRussianAppsCount(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    val noun = when {
        mod100 in 11..14 -> "программ"
        mod10 == 1 -> "программа"
        mod10 in 2..4 -> "программы"
        else -> "программ"
    }
    return "$count $noun"
}

/**
 * 5×3 Horizontal Paginated Automotive App Drawer with solid high-legibility pinned star badges,
 * tonal squircle icon wells, 56×48dp page buttons, and PowerVR-HSR opaque backdrop.
 */
@Composable
fun AppDrawerOverlay(
    apps: List<InstalledApp>,
    pinnedPackages: List<String>,
    appCatalog: AppCatalogRepository,
    onLaunchApp: (String) -> Unit,
    onTogglePin: (String) -> Unit,
    onClose: () -> Unit,
    loadedOnce: Boolean = true
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val pages = remember(apps) {
        if (apps.isEmpty()) listOf(emptyList()) else apps.chunked(15)
    }
    val pinnedSet = remember(pinnedPackages) { pinnedPackages.toHashSet() }
    var capNoticeVisible by remember { mutableStateOf(false) }
    LaunchedEffect(capNoticeVisible) {
        if (capNoticeVisible) {
            delay(2_600L)
            capNoticeVisible = false
        }
    }
    LaunchedEffect(pinnedSet.size) {
        if (pinnedSet.size < SettingsBackupCodec.MAX_PINNED) capNoticeVisible = false
    }
    val pagerState = rememberPagerState(pageCount = { pages.size })
    val bgInteraction = remember { MutableInteractionSource() }
    val closeThresholdPx = with(density) { 72.dp.toPx() }
    val currentOnClose by rememberUpdatedState(onClose)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.modalScrim)
            .clickable(interactionSource = bgInteraction, indication = null, onClick = {})
            .pointerInput(closeThresholdPx, pagerState) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (pagerState.currentPage != 0 || abs(pagerState.currentPageOffsetFraction) > 0.05f) return@awaitEachGesture
                    val pointerId = down.id
                    val startX = down.position.x
                    val startY = down.position.y
                    var pagerConsumed = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        if (event.changes.count { it.pressed } > 1) break
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) break
                        if (pagerState.currentPage != 0 || abs(pagerState.currentPageOffsetFraction) > 0.05f) break
                        val dx = change.position.x - startX
                        val dy = change.position.y - startY
                        if (dx < -touchSlop && change.isConsumed) pagerConsumed = true
                        if (DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                                totalDx = dx,
                                totalDy = dy,
                                thresholdPx = closeThresholdPx,
                                childConsumed = pagerConsumed
                            )
                        ) {
                            currentOnClose()
                            break
                        }
                    }
                }
            }
            .padding(start = 18.dp, end = 18.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    LacettiText(
                        text = "Все приложения",
                        color = palette.textHero,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Black,
                        maxLines = 1
                    )
                    LacettiText(
                        text = if (capNoticeVisible) MAX_PINNED_REACHED_NOTICE_RU else "${formatRussianAppsCount(apps.size)} • ★ закрепить на главном (${pinnedSet.size}/${SettingsBackupCodec.MAX_PINNED})",
                        color = if (capNoticeVisible) palette.warning else palette.textSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = if (capNoticeVisible) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    modifier = Modifier
                        .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                        .background(palette.cardElevated, CloseBtnShape)
                        .border(1.dp, palette.interactiveControlBorder, CloseBtnShape)
                        .shapeClickable(CloseBtnShape, role = Role.Button, contentDescription = "Закрыть меню приложений") { onClose() }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.CLOSE, tint = palette.textHero, size = 14.dp, strokeWidth = 2.dp)
                    LacettiText(
                        text = "Назад",
                        color = palette.textHero,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            if (!loadedOnce && apps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    LacettiText(
                        text = "Загрузка приложений...",
                        color = palette.textSecondary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            } else {
                BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    val compact = (maxHeight / 3f) < 106.dp
                    HorizontalPager(
                        state = pagerState,
                        beyondViewportPageCount = 0,
                        key = { it },
                        modifier = Modifier.fillMaxSize()
                    ) { pageIndex ->
                        val pageApps = pages.getOrElse(pageIndex) { emptyList() }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for (rowIndex in 0 until 3) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    for (colIndex in 0 until 5) {
                                        val idx = rowIndex * 5 + colIndex
                                        val app = pageApps.getOrNull(idx)
                                        if (app != null) {
                                            key(app.packageName) {
                                                val isAppPinned = app.packageName in pinnedSet
                                                val blockedByCap = isPinStarBlockedByCap(isAppPinned, pinnedSet.size)
                                                DrawerAppCard(
                                                    app = app,
                                                    appCatalog = appCatalog,
                                                    isPinned = isAppPinned,
                                                    blockedByCap = blockedByCap,
                                                    compact = compact,
                                                    onLaunch = {
                                                        onLaunchApp(app.packageName)
                                                        onClose()
                                                    },
                                                    onTogglePin = {
                                                        if (blockedByCap) capNoticeVisible = true else onTogglePin(app.packageName)
                                                    },
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .fillMaxHeight()
                                                )
                                            }
                                        } else {
                                            Spacer(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .fillMaxHeight()
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (pages.size > 1) {
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val curPage = pagerState.currentPage
                    DrawerPageButton(
                        icon = CockpitIcon.CHEVRON_LEFT,
                        contentDesc = "Предыдущая страница",
                        enabled = curPage > 0,
                        onClick = { scope.launch { pagerState.animateScrollToPage((curPage - 1).coerceAtLeast(0)) } }
                    )
                    for (i in pages.indices) {
                        val active = i == curPage
                        Box(
                            modifier = Modifier
                                .height(CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                                .widthIn(min = CockpitMetrics.COMPACT_TOUCH_MIN_DP)
                                .shapeClickable(
                                    shape = CircleShape,
                                    role = Role.Tab,
                                    contentDescription = "Страница ${i + 1}",
                                    selected = active
                                ) { scope.launch { pagerState.animateScrollToPage(i) } },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(width = if (active) 24.dp else 8.dp, height = 8.dp)
                                    .background(if (active) palette.accent else palette.inputBorder, CircleShape)
                            )
                        }
                    }
                    DrawerPageButton(
                        icon = CockpitIcon.CHEVRON_RIGHT,
                        contentDesc = "Следующая страница",
                        enabled = curPage < pages.lastIndex,
                        onClick = { scope.launch { pagerState.animateScrollToPage((curPage + 1).coerceAtMost(pages.lastIndex)) } }
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerPageButton(
    icon: CockpitIcon,
    contentDesc: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = Modifier
            .padding(horizontal = 8.dp)
            .size(width = 56.dp, height = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (enabled) palette.cardElevated else palette.modalCardBg, PageNavBtnShape)
            .border(1.dp, if (enabled) palette.interactiveControlBorder else palette.cardBorder.copy(alpha = 0.45f), PageNavBtnShape)
            .shapeClickable(PageNavBtnShape, enabled = enabled, role = Role.Button, contentDescription = contentDesc) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        CockpitVectorIcon(
            icon = icon,
            tint = if (enabled) palette.textHero else palette.textMuted.copy(alpha = 0.40f),
            size = 18.dp,
            strokeWidth = 2.dp
        )
    }
}

@Composable
private fun DrawerAppCard(
    app: InstalledApp,
    appCatalog: AppCatalogRepository,
    isPinned: Boolean,
    blockedByCap: Boolean,
    compact: Boolean,
    onLaunch: () -> Unit,
    onTogglePin: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val wellSize = if (compact) 44.dp else 54.dp
    val iconSize = if (compact) 34.dp else 40.dp
    val cardBorderMod = if (isPinned) {
        Modifier.border(1.5.dp, palette.accent, DrawerCardShape)
    } else {
        Modifier.border(1.dp, palette.interactiveControlBorder, DrawerCardShape)
    }
    val pinnedTintMod = if (isPinned) Modifier.background(palette.accentSoft, DrawerCardShape) else Modifier

    Box(
        modifier = modifier
            .background(palette.modalCardBg, DrawerCardShape)
            .then(pinnedTintMod)
            .then(cardBorderMod)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .shapeClickable(DrawerCardShape, role = Role.Button, contentDescription = app.label) { onLaunch() }
                .padding(if (compact) 6.dp else 8.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(wellSize)
                    .background(palette.cardElevated, IconWellShape)
                    .border(1.dp, palette.cardBorder, IconWellShape),
                contentAlignment = Alignment.Center
            ) {
                DrawerAppIconLeaf(app = app, appCatalog = appCatalog, iconSize = iconSize, compact = compact)
            }
            Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
            LacettiText(
                text = app.label,
                color = palette.textPrimary,
                fontSize = if (compact) 12.sp else 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }

        DrawerPinStar(
            appLabel = app.label,
            isPinned = isPinned,
            blockedByCap = blockedByCap,
            compact = compact,
            onTogglePin = onTogglePin,
            modifier = Modifier.align(Alignment.TopEnd)
        )
    }
}

@Composable
private fun DrawerAppIconLeaf(
    app: InstalledApp,
    appCatalog: AppCatalogRepository,
    iconSize: Dp,
    compact: Boolean
) {
    val palette = LocalLacettiPalette.current
    val iconFlow = remember(appCatalog, app.packageName) {
        observePackageIcon(appCatalog.iconRevision, appCatalog::getIcon, app.packageName)
    }
    val initialIcon = remember(appCatalog, app.packageName) { appCatalog.getIcon(app.packageName) }
    val iconBmp by iconFlow.collectAsStateWithLifecycle(initialValue = initialIcon)
    if (iconBmp != null) {
        Image(bitmap = iconBmp!!, contentDescription = app.label, modifier = Modifier.size(iconSize))
    } else {
        Box(
            modifier = Modifier.size(iconSize).background(palette.accentSoft, FallbackIconShape),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(
                text = app.label.take(1).uppercase(),
                color = palette.accentText,
                fontSize = if (compact) 17.sp else 20.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun DrawerPinStar(
    appLabel: String,
    isPinned: Boolean,
    blockedByCap: Boolean,
    compact: Boolean,
    onTogglePin: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val desc = when {
        isPinned -> "Открепить $appLabel"
        blockedByCap -> "$appLabel — лимит ${SettingsBackupCodec.MAX_PINNED} закреплённых достигнут"
        else -> "Закрепить $appLabel на главном"
    }
    val starBg = when {
        isPinned -> palette.accent
        blockedByCap -> palette.modalCardBg
        else -> palette.cardElevated
    }
    val starBorder = when {
        isPinned -> palette.accent
        blockedByCap -> palette.cardBorder
        else -> palette.interactiveControlBorder
    }
    Box(
        modifier = modifier
            .size(if (compact) 44.dp else 46.dp)
            .shapeClickable(
                shape = CircleShape,
                role = Role.Button,
                contentDescription = desc,
                selected = isPinned
            ) { onTogglePin() }
            .padding(top = 6.dp, end = 6.dp),
        contentAlignment = Alignment.TopEnd
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .background(starBg, CircleShape)
                .border(1.dp, starBorder, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            CockpitVectorIcon(
                icon = if (isPinned) CockpitIcon.STAR_FILLED else CockpitIcon.STAR_OUTLINE,
                tint = if (isPinned) palette.onAccent else palette.textMuted,
                size = 15.dp,
                strokeWidth = 1.6.dp
            )
        }
    }
}
