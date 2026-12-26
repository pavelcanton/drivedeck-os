package tools.hulauncher.ui.components

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.os.Bundle
import android.util.Log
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
import androidx.compose.foundation.layout.heightIn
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
import kotlinx.coroutines.delay
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalDashboardActive
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.roundToInt

private val UTIL_CARD_22 = RoundedCornerShape(22.dp)
private val UTIL_TILE_13 = RoundedCornerShape(13.dp)
private val UTIL_TILE_12 = RoundedCornerShape(12.dp)
private val UTIL_ICON_9 = RoundedCornerShape(9.dp)
private val QUICK_ACTION_GRID_RANGES: List<IntRange> = listOf(0..2, 3..4)

private const val APP_WIDGET_LOG_TAG = "AndroidAppWidgetSlot"

internal fun shouldDispatchAppWidgetSize(widthPx: Int, heightPx: Int): Boolean =
    widthPx > 0 && heightPx > 0

internal fun normalizePinnedApps(pinnedApps: List<InstalledApp>): List<InstalledApp> =
    pinnedApps.distinctBy { it.packageName }.take(8)

internal sealed interface AppWidgetLookupResult {
    data object Unbound : AppWidgetLookupResult
    data object Orphaned : AppWidgetLookupResult
    data class TransientError(val cause: Throwable) : AppWidgetLookupResult
    data class Found<T>(val info: T) : AppWidgetLookupResult
}

internal fun <T> resolveAppWidgetInfoSafe(
    appWidgetId: Int,
    lookup: (Int) -> T?
): AppWidgetLookupResult {
    if (appWidgetId == -1) return AppWidgetLookupResult.Unbound
    return try {
        val found = lookup(appWidgetId)
        if (found != null) AppWidgetLookupResult.Found(found) else AppWidgetLookupResult.Orphaned
    } catch (t: Throwable) {
        AppWidgetLookupResult.TransientError(t)
    }
}

internal class AppWidgetSizeSyncTracker(
    var lastWidthDp: Int = 0,
    var lastHeightDp: Int = 0
) {
    fun syncIfNeeded(
        sizeReady: Boolean,
        widthDp: Int,
        heightDp: Int,
        dispatch: (Int, Int) -> Unit
    ): Boolean {
        if (!sizeReady || (lastWidthDp == widthDp && lastHeightDp == heightDp)) return false
        return runCatching {
            dispatch(widthDp, heightDp)
            lastWidthDp = widthDp
            lastHeightDp = heightDp
            true
        }.getOrElse { false }
    }
}

internal fun <T> bindAppWidgetHostView(
    createView: () -> T,
    attachView: (T) -> Unit,
    sizeReady: Boolean,
    widthDp: Int,
    heightDp: Int,
    updateSize: (T, Int, Int) -> Unit,
    tracker: AppWidgetSizeSyncTracker,
    onSizeError: (Throwable) -> Unit = {}
): T? {
    val hostView = runCatching(createView).getOrNull() ?: return null
    attachView(hostView)
    if (sizeReady) {
        runCatching {
            updateSize(hostView, widthDp, heightDp)
            tracker.lastWidthDp = widthDp
            tracker.lastHeightDp = heightDp
        }.onFailure(onSizeError)
    }
    return hostView
}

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
            compactTwoRows = hDp >= 130f && hDp < 165f,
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
    val showSubtitleInGrid: Boolean = false,
    val compactStripPad: Boolean = false
) {
    companion object {
        fun fromDp(wDp: Float, hDp: Float): QuickActionsTier = fromDp(wDp, hDp, fontScale = 1f)

        fun fromDp(wDp: Float, hDp: Float, fontScale: Float): QuickActionsTier {
            val safeScale = if (fontScale.isFinite() && fontScale > 0f) fontScale.coerceIn(0.85f, 2f) else 1f
            val ultraThreshold = maxOf(62f, 58f * safeScale)
            val gridSubThreshold = 125f * safeScale
            return QuickActionsTier(
                ultraSlim = hDp < ultraThreshold,
                narrowGrid = wDp < 260f || (wDp < 330f && hDp >= 82f),
                showSubtitleInGrid = hDp >= gridSubThreshold,
                compactStripPad = hDp < 78f * safeScale
            )
        }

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
    val visibleApps = remember(pinnedApps) { normalizePinnedApps(pinnedApps) }

    GlassCard(
        modifier = modifier.onSizeChanged { sz ->
            if (sz.width > 0 && sz.height > 0) {
                val next = PinnedAppsTier.fromDp(sz.width / density, sz.height / density)
                if (next != tier) tier = next
            }
        }
    ) {
        val useTwoRows = visibleApps.size > 4 && tier.allowTwoRows
        val sixInSingleRow = !useTwoRows && visibleApps.size == 6 && tier.allowSixSingleRow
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
                    text = "ИЗБРАННЫЕ (${visibleApps.size})",
                    color = palette.accentText,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.6.sp,
                    tabularNums = true
                )
                if (visibleApps.isNotEmpty()) {
                    val addDotSize = when {
                        tier.ultraCompact || (useTwoRows && tier.compactTwoRows) -> 22.dp
                        tier.compact -> 26.dp
                        else -> 28.dp
                    }
                    CompactTouchHitbox(
                        shape = CircleShape,
                        role = Role.Button,
                        contentDescription = "Закрепить или убрать избранные приложения",
                        onClick = onOpenPinPicker
                    ) { indMod ->
                        Box(
                            modifier = Modifier
                                .size(addDotSize)
                                .background(palette.accentSoft, CircleShape)
                                .border(1.dp, palette.accentText, CircleShape)
                                .then(indMod),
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

            if (visibleApps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.COMPACT_TOUCH_MIN_DP)
                            .background(palette.accentSoft, UTIL_TILE_12)
                            .border(1.dp, palette.accentText, UTIL_TILE_12)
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
                val perRow = if (tier.narrowTwoRowCols && visibleApps.size <= 6) 3 else 4
                val rows = visibleApps.chunked(perRow)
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
            } else if (visibleApps.size <= 5 || sixInSingleRow) {
                Row(
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(top = if (tier.ultraCompact) 2.dp else 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (sixInSingleRow) 4.dp else 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (app in visibleApps) {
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
                    items(visibleApps, key = { it.packageName }) { app ->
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
    val iconRevision = rememberGatedStateSlice(
        flow = appCatalog.iconRevision,
        active = dashboardActive
    ) { it }
    val iconBmp = remember(app.packageName, iconRevision) { appCatalog.getIcon(app.packageName) }
    Column(
        modifier = modifier
            .background(palette.cardElevated, UTIL_TILE_12)
            .border(1.dp, palette.interactiveControlBorder, UTIL_TILE_12)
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
    val densityLocal = LocalDensity.current
    val density = densityLocal.density
    val fontScale = densityLocal.fontScale
    var tier by remember { mutableStateOf(QuickActionsTier.seedForSize(initialSize)) }
    var lastSizePx by remember { mutableStateOf(IntSize.Zero) }
    var weatherPulse by remember { mutableStateOf(false) }
    LaunchedEffect(weatherPulse) {
        if (weatherPulse) {
            delay(1_400L)
            weatherPulse = false
        }
    }
    LaunchedEffect(lastSizePx, density, fontScale) {
        if (lastSizePx.width > 0 && lastSizePx.height > 0) {
            val next = QuickActionsTier.fromDp(lastSizePx.width / density, lastSizePx.height / density, fontScale)
            if (next != tier) tier = next
        }
    }
    val resolvedSlots = remember(slots) {
        if (slots.size == WidgetPrefs.QUICK_ACTION_SLOT_COUNT) slots
        else WidgetMetricsEngine.sanitize(WidgetPrefs(quickActionSlots = slots)).quickActionSlots
    }

    GlassCard(
        modifier = modifier.onSizeChanged { sz ->
            if (sz.width > 0 && sz.height > 0) {
                lastSizePx = sz
                val next = QuickActionsTier.fromDp(sz.width / density, sz.height / density, fontScale)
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
                            val isWeatherAck = weatherPulse && kind == QuickActionKind.REFRESH_WEATHER
                            QuickTile(
                                title = kind.titleRu,
                                subtitle = if (isWeatherAck) "Запрос…" else kind.subtitleRu,
                                icon = if (isWeatherAck) CockpitIcon.CHECK else quickActionIcon(kind, palette.isNight),
                                iconTint = if (isWeatherAck) palette.success else quickActionIconTint(kind, palette),
                                ultraSlim = !tier.showSubtitleInGrid,
                                onClick = {
                                    if (kind == QuickActionKind.REFRESH_WEATHER) weatherPulse = true
                                    onTriggerAction(kind)
                                },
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
            val stripPadDp = if (ultraSlim) resolveQuickActionsStripPadDp(true) else if (tier.compactStripPad) 5f else resolveQuickActionsStripPadDp(false)
            Row(
                modifier = Modifier.fillMaxSize().padding(stripPadDp.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                resolvedSlots.forEachIndexed { idx, kind ->
                    val isWeatherAck = weatherPulse && kind == QuickActionKind.REFRESH_WEATHER
                    QuickTile(
                        title = kind.titleRu,
                        subtitle = if (isWeatherAck) "Запрос…" else kind.subtitleRu,
                        icon = if (isWeatherAck) CockpitIcon.CHECK else quickActionIcon(kind, palette.isNight),
                        iconTint = if (isWeatherAck) palette.success else quickActionIconTint(kind, palette),
                        ultraSlim = ultraSlim,
                        compactPad = tier.compactStripPad,
                        onClick = {
                            if (kind == QuickActionKind.REFRESH_WEATHER) weatherPulse = true
                            onTriggerAction(kind)
                        },
                        onLongClick = { onConfigureSlot(idx) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

internal fun resolveQuickActionsStripPadDp(ultraSlim: Boolean): Float = if (ultraSlim) 4f else 8f

internal fun quickActionIcon(kind: QuickActionKind): CockpitIcon = quickActionIcon(kind, isNight = true)

internal fun quickActionIcon(kind: QuickActionKind, isNight: Boolean): CockpitIcon = when (kind) {
    QuickActionKind.ZLINK -> CockpitIcon.CAR_LINK
    QuickActionKind.YANDEX_MAPS -> CockpitIcon.MAP_PIN
    QuickActionKind.YANDEX_MUSIC -> CockpitIcon.MUSIC_NOTE
    QuickActionKind.BT_AUDIO -> CockpitIcon.BLUETOOTH
    QuickActionKind.RADIO_FM -> CockpitIcon.RADIO_WAVES
    QuickActionKind.CAR_SCANNER -> CockpitIcon.CAR_OBD
    QuickActionKind.DSP -> CockpitIcon.EQUALIZER
    QuickActionKind.SETTINGS -> CockpitIcon.GEAR
    QuickActionKind.NIGHT_HIGHWAY -> CockpitIcon.MOON
    QuickActionKind.TOGGLE_DAY_NIGHT -> if (isNight) CockpitIcon.SUN else CockpitIcon.MOON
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
    narrow: Boolean = false,
    compactPad: Boolean = false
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
                .border(1.dp, palette.interactiveControlBorder, UTIL_TILE_12)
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
                .border(1.dp, palette.interactiveControlBorder, UTIL_TILE_13)
                .shapeClickable(UTIL_TILE_13, role = Role.Button, onLongClick = longPressHandler, onClick = onClick)
                .padding(horizontal = if (narrow) 2.dp else 4.dp, vertical = if (compactPad) 2.dp else 3.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            CockpitVectorIcon(icon = icon, tint = iconTint, size = if (narrow || compactPad) 13.dp else 15.dp, strokeWidth = 1.6.dp)
            Spacer(Modifier.height(if (narrow || compactPad) 1.dp else 3.dp))
            LacettiText(title, color = palette.textHero, fontSize = if (narrow) 10.5.sp else if (compactPad) 11.sp else 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LacettiText(subtitle, color = palette.textSecondary, fontSize = if (compactPad) 9.5.sp else 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    val lookupResult = remember(appWidgetId, appWidgetManager) {
        if (appWidgetManager == null) AppWidgetLookupResult.Unbound
        else resolveAppWidgetInfoSafe(appWidgetId) { id -> appWidgetManager.getAppWidgetInfo(id) }
    }
    val info = (lookupResult as? AppWidgetLookupResult.Found<*>)?.info as? android.appwidget.AppWidgetProviderInfo

    LaunchedEffect(appWidgetId, appWidgetManager, lookupResult) {
        when (lookupResult) {
            AppWidgetLookupResult.Orphaned -> if (appWidgetManager != null) onOrphanedWidget(appWidgetId)
            is AppWidgetLookupResult.TransientError ->
                Log.w(APP_WIDGET_LOG_TAG, "Transient Binder error reading widget $appWidgetId; keeping bound", lookupResult.cause)
            else -> Unit
        }
    }

    var slotPx by remember { mutableStateOf(IntSize.Zero) }
    var hostViewFailed by remember(appWidgetId, appWidgetHost) { mutableStateOf(false) }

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
                key(appWidgetId, appWidgetHost) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize().padding(6.dp),
                        factory = { ctx ->
                            val container = FrameLayout(ctx)
                            val tracker = AppWidgetSizeSyncTracker()
                            val bound = bindAppWidgetHostView(
                                createView = {
                                    appWidgetHost.createView(ctx, appWidgetId, info).also { hv ->
                                        hv.setAppWidget(appWidgetId, info)
                                    }
                                },
                                attachView = { hv ->
                                    container.tag = AppWidgetHolder(hv, tracker)
                                    container.addView(hv)
                                },
                                sizeReady = sizeReady,
                                widthDp = widthDp,
                                heightDp = heightDp,
                                updateSize = { hv, w, h ->
                                    @Suppress("DEPRECATION")
                                    hv.updateAppWidgetSize(Bundle(), w, h, w, h)
                                },
                                tracker = tracker,
                                onSizeError = { err ->
                                    Log.w(APP_WIDGET_LOG_TAG, "Transient updateAppWidgetSize IPC error on bind", err)
                                }
                            )
                            if (bound == null) {
                                hostViewFailed = true
                            }
                            container
                        },
                        update = { container ->
                            val holder = container.tag as? AppWidgetHolder
                            holder?.tracker?.syncIfNeeded(sizeReady, widthDp, heightDp) { w, h ->
                                @Suppress("DEPRECATION")
                                holder.hostView.updateAppWidgetSize(Bundle(), w, h, w, h)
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
            val transientUnavailable = lookupResult is AppWidgetLookupResult.TransientError
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .shapeClickable(UTIL_CARD_22, role = Role.Button) { onPickWidget() }
                    .padding(12.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LacettiText(
                    text = when {
                        transientUnavailable -> "Виджет временно недоступен"
                        hostViewFailed -> "Виджет недоступен • Сменить"
                        else -> "+ Добавить Android-виджет"
                    },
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
    val tracker: AppWidgetSizeSyncTracker
)
