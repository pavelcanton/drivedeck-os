package tools.hulauncher.ui.components

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.os.Bundle
import android.widget.FrameLayout
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.emptyFlow
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.roundToInt

private val UTIL_CARD_22 = RoundedCornerShape(22.dp)
private val UTIL_TILE_13 = RoundedCornerShape(13.dp)
private val UTIL_TILE_12 = RoundedCornerShape(12.dp)
private val UTIL_ICON_9 = RoundedCornerShape(9.dp)
private val QUICK_ACTION_GRID_RANGES: List<IntRange> = listOf(0..2, 3..4)

internal fun shouldDispatchAppWidgetSize(widthPx: Int, heightPx: Int): Boolean =
    widthPx > 0 && heightPx > 0

@Immutable
internal data class PinnedAppsTier(
    val compact: Boolean = false,
    val ultraCompact: Boolean = false,
    val allowTwoRows: Boolean = false,
    val compactTwoRows: Boolean = false,
    val narrowTwoRowCols: Boolean = false,
    val allowSixSingleRow: Boolean = true
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): PinnedAppsTier = PinnedAppsTier(
            compact = hDp < 130f,
            ultraCompact = hDp < 105f,
            allowTwoRows = hDp >= 165f || (hDp >= 130f && wDp < 320f),
            compactTwoRows = hDp in 130f..165f,
            narrowTwoRowCols = wDp < 275f,
            allowSixSingleRow = wDp >= 320f
        )

        fun seedForSize(size: WidgetSize?): PinnedAppsTier = when (size) {
            WidgetSize.S -> PinnedAppsTier(compact = true, allowSixSingleRow = false)
            WidgetSize.M -> PinnedAppsTier(compact = true)
            WidgetSize.L, null -> PinnedAppsTier()
        }
    }
}

@Immutable
internal data class QuickActionsTier(
    val ultraSlim: Boolean = false,
    val narrowGrid: Boolean = false,
    val showSubtitleInGrid: Boolean = false
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): QuickActionsTier = QuickActionsTier(
            ultraSlim = hDp < 62f,
            narrowGrid = wDp < 260f || (wDp < 330f && hDp >= 82f),
            showSubtitleInGrid = hDp >= 125f
        )

        fun seedForSize(size: WidgetSize?): QuickActionsTier = when (size) {
            WidgetSize.S -> QuickActionsTier(ultraSlim = true)
            WidgetSize.M, WidgetSize.L, null -> QuickActionsTier()
        }
    }
}

/**
 * Customizable Pinned Apps strip showing up to all 8 pinned apps (2-row grid when >= 130dp tall,
 * `ultraCompact` tier below 105dp, smooth horizontal LazyRow otherwise). Unified 1dp borders.
 */
@Composable
fun PinnedAppsWidget(
    pinnedApps: List<InstalledApp>,
    appCatalog: AppCatalogRepository,
    onLaunchApp: (String) -> Unit,
    onOpenPinPicker: () -> Unit,
    modifier: Modifier = Modifier,
    initialSize: WidgetSize? = null
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    var tier by remember { mutableStateOf(PinnedAppsTier.seedForSize(initialSize)) }

    GlassCard(
        modifier = modifier.onSizeChanged { sz ->
            if (sz.width > 0 && sz.height > 0) {
                val next = PinnedAppsTier.fromDp(sz.width / density, sz.height / density)
                if (next != tier) tier = next
            }
        }
    ) {
        val useTwoRows = pinnedApps.size > 4 && tier.allowTwoRows
        val sixInSingleRow = !useTwoRows && pinnedApps.size == 6 && tier.allowSixSingleRow
        val pad = when {
            tier.ultraCompact -> 6.dp
            tier.compact || (useTwoRows && tier.compactTwoRows) -> 7.dp
            else -> 11.dp
        }
        val iconSize = when {
            tier.ultraCompact -> 22.dp
            useTwoRows && tier.compactTwoRows -> 22.dp
            useTwoRows -> 26.dp
            sixInSingleRow && tier.compact -> 26.dp
            sixInSingleRow -> 30.dp
            tier.compact -> 28.dp
            else -> 36.dp
        }
        val tilePadV = if (tier.ultraCompact || (useTwoRows && tier.compactTwoRows)) 2.dp else 4.dp
        val labelSp = 10.5.sp

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText(
                    text = "ИЗБРАННЫЕ (${pinnedApps.size})",
                    color = palette.accentText,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.6.sp,
                    tabularNums = true
                )
                if (pinnedApps.isNotEmpty()) {
                    val addHitSize = when {
                        tier.ultraCompact || (useTwoRows && tier.compactTwoRows) -> 30.dp
                        tier.compact -> 36.dp
                        else -> 42.dp
                    }
                    val addDotSize = when {
                        tier.ultraCompact || (useTwoRows && tier.compactTwoRows) -> 22.dp
                        tier.compact -> 26.dp
                        else -> 28.dp
                    }
                    Box(
                        modifier = Modifier
                            .size(addHitSize)
                            .shapeClickable(
                                shape = CircleShape,
                                role = Role.Button,
                                contentDescription = "Закрепить или убрать избранные приложения"
                            ) { onOpenPinPicker() },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(addDotSize)
                                .background(palette.accentSoft, CircleShape)
                                .border(1.dp, palette.accent.copy(alpha = 0.45f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            CockpitVectorIcon(
                                icon = CockpitIcon.PLUS,
                                tint = palette.accentText,
                                size = if (tier.ultraCompact || (useTwoRows && tier.compactTwoRows)) 11.dp else 13.dp,
                                strokeWidth = 2.dp
                            )
                        }
                    }
                }
            }

            if (pinnedApps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .background(palette.accentSoft, UTIL_TILE_12)
                            .border(1.dp, palette.accent.copy(alpha = 0.45f), UTIL_TILE_12)
                            .shapeClickable(UTIL_TILE_12, role = Role.Button) { onOpenPinPicker() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.PLUS, tint = palette.accentText, size = 13.dp, strokeWidth = 2.dp)
                        LacettiText(
                            text = "Закрепить приложения",
                            color = palette.accentText,
                            fontSize = if (tier.ultraCompact) 11.sp else 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }
            } else if (useTwoRows) {
                val perRow = if (tier.narrowTwoRowCols && pinnedApps.size <= 6) 3 else 4
                val rows = pinnedApps.take(8).chunked(perRow)
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(if (tier.compactTwoRows) 4.dp else 5.dp)
                ) {
                    for (rowApps in rows) {
                        Row(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(if (tier.compactTwoRows) 4.dp else 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            for (app in rowApps) {
                                key(app.packageName) {
                                    PinnedAppTile(
                                        app = app,
                                        appCatalog = appCatalog,
                                        iconSize = iconSize,
                                        tilePadV = tilePadV,
                                        labelSp = labelSp,
                                        onLaunchApp = onLaunchApp,
                                        modifier = Modifier.weight(1f).fillMaxHeight()
                                    )
                                }
                            }
                            repeat(perRow - rowApps.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            } else if (pinnedApps.size <= 5 || sixInSingleRow) {
                Row(
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(top = if (tier.ultraCompact) 2.dp else 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (sixInSingleRow) 4.dp else 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (app in pinnedApps) {
                        key(app.packageName) {
                            PinnedAppTile(
                                app = app,
                                appCatalog = appCatalog,
                                iconSize = iconSize,
                                tilePadV = tilePadV,
                                labelSp = labelSp,
                                onLaunchApp = onLaunchApp,
                                modifier = Modifier.weight(1f).fillMaxHeight()
                            )
                        }
                    }
                }
            } else {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(top = if (tier.ultraCompact) 2.dp else 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items(pinnedApps.take(8), key = { it.packageName }) { app ->
                        PinnedAppTile(
                            app = app,
                            appCatalog = appCatalog,
                            iconSize = iconSize,
                            tilePadV = tilePadV,
                            labelSp = labelSp,
                            onLaunchApp = onLaunchApp,
                            modifier = Modifier.width(64.dp).fillMaxHeight()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PinnedAppTile(
    app: InstalledApp,
    appCatalog: AppCatalogRepository,
    iconSize: Dp,
    tilePadV: Dp,
    labelSp: TextUnit,
    onLaunchApp: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val dashboardActive = LocalDashboardActive.current
    val gatedIconRevFlow = remember(appCatalog, dashboardActive) {
        if (dashboardActive) appCatalog.iconRevision else emptyFlow()
    }
    val initialIconRev = remember(appCatalog, dashboardActive) { readInitialState(appCatalog.iconRevision) }
    val iconRevision by gatedIconRevFlow.collectAsStateWithLifecycle(initialValue = initialIconRev)
    val iconBmp = remember(app.packageName, iconRevision) { appCatalog.getIcon(app.packageName) }
    Column(
        modifier = modifier
            .background(palette.cardElevated, UTIL_TILE_12)
            .border(1.dp, palette.cardBorder, UTIL_TILE_12)
            .shapeClickable(UTIL_TILE_12, role = Role.Button, contentDescription = app.label) { onLaunchApp(app.packageName) }
            .padding(vertical = tilePadV, horizontal = 3.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (iconBmp != null) {
            Image(
                bitmap = iconBmp,
                contentDescription = app.label,
                modifier = Modifier.size(iconSize)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(iconSize)
                    .background(palette.accentSoft, UTIL_ICON_9),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(
                    text = app.label.take(1).uppercase(),
                    color = palette.accentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        LacettiText(
            text = app.label,
            color = palette.textPrimary,
            fontSize = labelSp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Adaptive 5-slot Quick automotive shortcut strip (all 12 [QuickActionKind] actions supported).
 * Switches to a crisp 2-row (3 + 2) grid below 260dp width; long-press any tile to reassign its slot.
 */
@Composable
fun QuickActionsWidget(
    slots: List<QuickActionKind>,
    onTriggerAction: (QuickActionKind) -> Unit,
    modifier: Modifier = Modifier,
    onConfigureSlot: (Int) -> Unit = {},
    initialSize: WidgetSize? = null
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    var tier by remember { mutableStateOf(QuickActionsTier.seedForSize(initialSize)) }
    val resolvedSlots = remember(slots) {
        if (slots.size == WidgetPrefs.QUICK_ACTION_SLOT_COUNT) slots
        else WidgetMetricsEngine.sanitize(WidgetPrefs(quickActionSlots = slots)).quickActionSlots
    }

    GlassCard(
        modifier = modifier.onSizeChanged { sz ->
            if (sz.width > 0 && sz.height > 0) {
                val next = QuickActionsTier.fromDp(sz.width / density, sz.height / density)
                if (next != tier) tier = next
            }
        }
    ) {
        if (tier.narrowGrid) {
            Column(modifier = Modifier.fillMaxSize().padding(6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                for (range in QUICK_ACTION_GRID_RANGES) {
                    Row(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        for (idx in range) {
                            val kind = resolvedSlots[idx]
                            QuickTile(
                                title = kind.titleRu,
                                subtitle = kind.subtitleRu,
                                icon = quickActionIcon(kind),
                                iconTint = quickActionIconTint(kind, palette),
                                ultraSlim = !tier.showSubtitleInGrid,
                                onClick = { onTriggerAction(kind) },
                                onLongClick = { onConfigureSlot(idx) },
                                modifier = Modifier.weight(1f),
                                narrow = true
                            )
                        }
                    }
                }
            }
        } else {
            val ultraSlim = tier.ultraSlim
            Row(
                modifier = Modifier.fillMaxSize().padding(if (ultraSlim) 5.dp else 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                resolvedSlots.forEachIndexed { idx, kind ->
                    QuickTile(
                        title = kind.titleRu,
                        subtitle = kind.subtitleRu,
                        icon = quickActionIcon(kind),
                        iconTint = quickActionIconTint(kind, palette),
                        ultraSlim = ultraSlim,
                        onClick = { onTriggerAction(kind) },
                        onLongClick = { onConfigureSlot(idx) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

internal fun quickActionIcon(kind: QuickActionKind): CockpitIcon = when (kind) {
    QuickActionKind.ZLINK -> CockpitIcon.CAR_LINK
    QuickActionKind.YANDEX_MAPS -> CockpitIcon.MAP_PIN
    QuickActionKind.YANDEX_MUSIC -> CockpitIcon.MUSIC_NOTE
    QuickActionKind.BT_AUDIO -> CockpitIcon.BLUETOOTH
    QuickActionKind.RADIO_FM -> CockpitIcon.RADIO_WAVES
    QuickActionKind.CAR_SCANNER -> CockpitIcon.CAR_OBD
    QuickActionKind.DSP -> CockpitIcon.EQUALIZER
    QuickActionKind.SETTINGS -> CockpitIcon.GEAR
    QuickActionKind.NIGHT_HIGHWAY -> CockpitIcon.MOON
    QuickActionKind.TOGGLE_DAY_NIGHT -> CockpitIcon.SUN
    QuickActionKind.APP_DRAWER -> CockpitIcon.MENU_GRID
    QuickActionKind.REFRESH_WEATHER -> CockpitIcon.PARTLY_CLOUDY
    QuickActionKind.SAVED_PLACES -> CockpitIcon.STAR_FILLED
    QuickActionKind.ROUTE_HOME -> CockpitIcon.HOME_HOUSE
}

internal fun quickActionIconTint(kind: QuickActionKind, palette: LacettiPalette): Color = when (kind) {
    QuickActionKind.ZLINK, QuickActionKind.BT_AUDIO, QuickActionKind.YANDEX_MAPS,
    QuickActionKind.RADIO_FM, QuickActionKind.APP_DRAWER, QuickActionKind.SETTINGS,
    QuickActionKind.SAVED_PLACES -> palette.accentText
    QuickActionKind.CAR_SCANNER, QuickActionKind.ROUTE_HOME -> palette.success
    QuickActionKind.DSP, QuickActionKind.YANDEX_MUSIC, QuickActionKind.TOGGLE_DAY_NIGHT -> palette.warning
    QuickActionKind.NIGHT_HIGHWAY, QuickActionKind.REFRESH_WEATHER -> palette.cold
}

@Composable
private fun QuickTile(
    title: String,
    subtitle: String,
    icon: CockpitIcon,
    iconTint: Color,
    ultraSlim: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    narrow: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val longPressHandler: () -> Unit = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onLongClick()
    }
    if (ultraSlim) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .background(palette.cardElevated, UTIL_TILE_12)
                .border(1.dp, palette.cardBorder, UTIL_TILE_12)
                .shapeClickable(UTIL_TILE_12, role = Role.Button, onLongClick = longPressHandler, onClick = onClick)
                .padding(horizontal = if (narrow) 3.dp else 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            CockpitVectorIcon(icon = icon, tint = iconTint, size = if (narrow) 12.dp else 13.dp, strokeWidth = 1.6.dp)
            Spacer(Modifier.width(if (narrow) 3.dp else 4.dp))
            LacettiText(title, color = palette.textHero, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(palette.cardElevated, UTIL_TILE_13)
                .border(1.dp, palette.cardBorder, UTIL_TILE_13)
                .shapeClickable(UTIL_TILE_13, role = Role.Button, onLongClick = longPressHandler, onClick = onClick)
                .padding(horizontal = if (narrow) 2.dp else 4.dp, vertical = 3.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            CockpitVectorIcon(icon = icon, tint = iconTint, size = if (narrow) 14.dp else 15.dp, strokeWidth = 1.6.dp)
            Spacer(Modifier.height(if (narrow) 2.dp else 3.dp))
            LacettiText(title, color = palette.textHero, fontSize = if (narrow) 10.5.sp else 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LacettiText(subtitle, color = palette.textSecondary, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Isolated optional Android 3rd-party AppWidget slot (e.g. Car Scanner / Weather / Clock).
 * Gates `updateAppWidgetSize` strictly on `slotPx.width > 0 && slotPx.height > 0` so Frame 1
 * never dispatches a bogus `60×60 dp` Binder IPC before real layout dimensions arrive.
 */
@Composable
fun AndroidAppWidgetSlot(
    appWidgetId: Int,
    appWidgetHost: AppWidgetHost?,
    appWidgetManager: AppWidgetManager?,
    onPickWidget: () -> Unit,
    modifier: Modifier = Modifier,
    onOrphanedWidget: (Int) -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val density = LocalDensity.current.density
    val info = remember(appWidgetId, appWidgetManager) {
        if (appWidgetId != -1 && appWidgetManager != null) {
            runCatching { appWidgetManager.getAppWidgetInfo(appWidgetId) }.getOrNull()
        } else {
            null
        }
    }

    LaunchedEffect(appWidgetId, appWidgetManager, info) {
        if (appWidgetId != -1 && appWidgetManager != null && info == null) {
            onOrphanedWidget(appWidgetId)
        }
    }

    var slotPx by remember { mutableStateOf(IntSize.Zero) }
    var hostViewFailed by remember(appWidgetId) { mutableStateOf(false) }

    GlassCard(
        modifier = modifier.onSizeChanged { sz ->
            if (sz != slotPx) slotPx = sz
        }
    ) {
        if (info != null && appWidgetHost != null && !hostViewFailed) {
            val sizeReady = shouldDispatchAppWidgetSize(slotPx.width, slotPx.height)
            val widthDp = if (sizeReady) ((slotPx.width / density) - 12f).roundToInt().coerceAtLeast(60) else 0
            val heightDp = if (sizeReady) ((slotPx.height / density) - 12f).roundToInt().coerceAtLeast(60) else 0

            Box(modifier = Modifier.fillMaxSize()) {
                key(appWidgetId) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize().padding(6.dp),
                        factory = { ctx ->
                            val container = FrameLayout(ctx)
                            val ok = runCatching {
                                val hostView = appWidgetHost.createView(ctx, appWidgetId, info)
                                hostView.setAppWidget(appWidgetId, info)
                                if (sizeReady) {
                                    @Suppress("DEPRECATION")
                                    hostView.updateAppWidgetSize(Bundle(), widthDp, heightDp, widthDp, heightDp)
                                }
                                container.tag = AppWidgetHolder(hostView, widthDp, heightDp)
                                container.addView(hostView)
                                true
                            }.getOrDefault(false)
                            if (!ok) {
                                hostViewFailed = true
                            }
                            container
                        },
                        update = { container ->
                            val holder = container.tag as? AppWidgetHolder
                            if (holder != null && sizeReady && (holder.lastWidthDp != widthDp || holder.lastHeightDp != heightDp)) {
                                holder.lastWidthDp = widthDp
                                holder.lastHeightDp = heightDp
                                runCatching {
                                    @Suppress("DEPRECATION")
                                    holder.hostView.updateAppWidgetSize(Bundle(), widthDp, heightDp, widthDp, heightDp)
                                }
                            }
                        },
                        onRelease = { container ->
                            container.removeAllViews()
                            container.tag = null
                        }
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .shapeClickable(UTIL_CARD_22, role = Role.Button) { onPickWidget() }
                    .padding(12.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LacettiText(
                    text = if (hostViewFailed) "Виджет недоступен • Сменить" else "+ Добавить Android-виджет",
                    color = palette.accentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                LacettiText(
                    text = "Car Scanner, часы или системный виджет",
                    color = palette.textSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private class AppWidgetHolder(
    val hostView: AppWidgetHostView,
    var lastWidthDp: Int,
    var lastHeightDp: Int
)
