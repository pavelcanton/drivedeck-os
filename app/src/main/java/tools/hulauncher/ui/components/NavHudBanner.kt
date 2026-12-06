package tools.hulauncher.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.hypot

private val NAV_BANNER_SHAPE = RoundedCornerShape(18.dp)
internal const val NAV_BANNER_STREET_MAX_LINES = 2
internal const val NAV_BANNER_STREET_LINE_HEIGHT_SP = 15f
private val NAV_ICON_SHAPE = RoundedCornerShape(12.dp)
private val NAV_META_PILL_SHAPE = RoundedCornerShape(8.dp)
private val DIM_NAV_BG = Color(0xFF0B1018)
private val DIM_NAV_BORDER = Color(0xFF1B2534)
private val DIM_NAV_ICON_BG = Color(0xFF131D2B)
private val DIM_NAV_FG = Color(0xFFB6C6DC)

@Immutable
internal data class NavBannerColors(
    val bg: Color,
    val fg: Color,
    val iconBg: Color,
    val pillBg: Color,
    val border: Color,
    val pillBorder: Color
)

/**
 * Pure WCAG-AA-verified color resolver for [NavHudBanner].
 * Ensures 100% opaque foreground text (`alpha = 1.0f`) AND moves the ETA pill container strictly
 * AWAY from [fg] (`Black@20%` under white ink, `White@24%` under dark ink) so pill contrast is
 * strictly HIGHER than the base accent surface across all 360° hues in Day and Night.
 */
internal fun resolveNavBannerColors(palette: LacettiPalette, dimmedNight: Boolean): NavBannerColors {
    if (dimmedNight) {
        return NavBannerColors(
            bg = DIM_NAV_BG,
            fg = DIM_NAV_FG,
            iconBg = DIM_NAV_ICON_BG,
            pillBg = DIM_NAV_ICON_BG,
            border = DIM_NAV_BORDER,
            pillBorder = DIM_NAV_BORDER
        )
    }
    val wellTint = if (palette.onAccent == Color.White) {
        Color.Black.copy(alpha = 0.20f)
    } else {
        Color.White.copy(alpha = 0.24f)
    }
    return NavBannerColors(
        bg = palette.accent,
        fg = palette.onAccent,
        iconBg = wellTint,
        pillBg = wellTint,
        border = palette.onAccent.copy(alpha = 0.24f),
        pillBorder = palette.onAccent.copy(alpha = 0.28f)
    )
}

/**
 * Turn-by-Turn navigation HUD banner driven by Yandex Maps / Navigator notifications.
 * Renders [maneuverBitmap] cleanly (zero offscreen FBO) when available, falling back to
 * [NavInstruction.icon], with opaque WCAG AA+ ink and a framed ETA pill container.
 */
@Composable
fun NavHudBanner(
    instruction: NavInstruction,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dimmedNight: Boolean = false,
    maneuverBitmap: Bitmap? = null
) {
    val palette = LocalLacettiPalette.current
    val colors = remember(palette.accent, palette.onAccent, dimmedNight) {
        resolveNavBannerColors(palette, dimmedNight)
    }

    val safeBitmap = maneuverBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    val imageBitmap = remember(safeBitmap) { safeBitmap?.asImageBitmap() }
    val metaSummary = remember(
        instruction.remainingDistance,
        instruction.remainingTime,
        instruction.arrivalTime,
        instruction.eta
    ) {
        buildNavMetaSummary(instruction)
    }

    Row(
        modifier = modifier
            .background(colors.bg, NAV_BANNER_SHAPE)
            .border(1.dp, colors.border, NAV_BANNER_SHAPE)
            .shapeClickable(
                shape = NAV_BANNER_SHAPE,
                role = Role.Button,
                contentDescription = "Навигация: ${instruction.distance}, ${instruction.streetOrAction}"
            ) { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .background(colors.iconBg, NAV_ICON_SHAPE),
            contentAlignment = Alignment.Center
        ) {
            if (imageBitmap != null) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    alpha = if (dimmedNight) 0.78f else 1f,
                    modifier = Modifier.size(34.dp)
                )
            } else {
                LacettiText(
                    text = instruction.icon,
                    color = colors.fg,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Black,
                    maxLines = 1
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LacettiText(
                    text = instruction.distance,
                    color = colors.fg,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    tabularNums = true
                )
                if (metaSummary.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .background(colors.pillBg, NAV_META_PILL_SHAPE)
                            .border(1.dp, colors.pillBorder, NAV_META_PILL_SHAPE)
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        LacettiText(
                            text = metaSummary,
                            color = colors.fg,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            tabularNums = true
                        )
                    }
                }
            }
            LacettiText(
                text = instruction.streetOrAction,
                color = colors.fg,
                fontSize = 13.sp,
                lineHeight = NAV_BANNER_STREET_LINE_HEIGHT_SP.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = NAV_BANNER_STREET_MAX_LINES,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun buildNavMetaSummary(nav: NavInstruction): String {
    val remDist = nav.remainingDistance.trim()
    val remTime = nav.remainingTime.trim()
    val arrival = nav.arrivalTime.trim()
    if (remDist.isEmpty() && remTime.isEmpty() && arrival.isEmpty()) {
        return nav.eta.trim()
    }
    return buildString {
        if (remDist.isNotEmpty()) append(remDist)
        if (remTime.isNotEmpty()) {
            if (isNotEmpty()) append(" • ")
            append(remTime)
        }
        if (arrival.isNotEmpty() && arrival != remTime) {
            if (isNotEmpty()) append(" • ")
            append(arrival)
        }
    }
}

// =========================================================================
// FEAT-001: True 1-Second Destructive Hold State Machine & 6-Second Inline Undo
// =========================================================================

internal const val DESTRUCTIVE_HOLD_DURATION_MS = 1_000L
internal const val DESTRUCTIVE_UNDO_TIMEOUT_MS = 6_000L
private val UNDO_CHIP_SHAPE = RoundedCornerShape(8.dp)

internal sealed interface HoldTickOutcome {
    data object Idle : HoldTickOutcome
    data class Holding(val progress: Float) : HoldTickOutcome
    data object Triggered : HoldTickOutcome
    data object AlreadyTriggered : HoldTickOutcome
    data object Cancelled : HoldTickOutcome
}

internal sealed interface HoldReleaseOutcome {
    data object Idle : HoldReleaseOutcome
    data object ShortTap : HoldReleaseOutcome
    data object Triggered : HoldReleaseOutcome
    data object AlreadyTriggered : HoldReleaseOutcome
}

/**
 * Pure-JVM deterministic state machine enforcing true 1-second (`1000ms`) destructive press-and-hold
 * timing (eliminating Android's ~400ms default `combinedClickable` trigger on bumpy roads).
 */
internal class DestructiveHoldStateMachine(
    val holdDurationMs: Long = DESTRUCTIVE_HOLD_DURATION_MS,
    val touchSlopPx: Float = 24f
) {
    private val effectiveDurationMs = holdDurationMs.coerceAtLeast(1L)
    private val effectiveSlopPx = if (touchSlopPx.isFinite() && touchSlopPx >= 0f) touchSlopPx else 24f

    private var armed = false
    private var triggered = false
    private var downTimeMs = 0L
    private var startX = 0f
    private var startY = 0f

    fun onPointerDown(downTimeMs: Long, x: Float, y: Float) {
        armed = true
        triggered = false
        this.downTimeMs = downTimeMs
        startX = x
        startY = y
    }

    fun onPointerMove(nowMs: Long, x: Float, y: Float): HoldTickOutcome {
        if (!armed) return HoldTickOutcome.Idle
        if (triggered) return HoldTickOutcome.AlreadyTriggered
        val dx = (x - startX).toDouble()
        val dy = (y - startY).toDouble()
        if (!dx.isFinite() || !dy.isFinite() || hypot(dx, dy) > effectiveSlopPx.toDouble()) {
            armed = false
            return HoldTickOutcome.Cancelled
        }
        return onTimerTick(nowMs)
    }

    fun onTimerTick(nowMs: Long): HoldTickOutcome {
        if (!armed) return HoldTickOutcome.Idle
        if (triggered) return HoldTickOutcome.AlreadyTriggered
        val elapsed = (nowMs - downTimeMs).coerceAtLeast(0L)
        if (elapsed >= effectiveDurationMs) {
            triggered = true
            return HoldTickOutcome.Triggered
        }
        return HoldTickOutcome.Holding((elapsed.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f))
    }

    fun onPointerUp(nowMs: Long): HoldReleaseOutcome {
        if (!armed) return HoldReleaseOutcome.Idle
        val wasTriggered = triggered
        val elapsed = (nowMs - downTimeMs).coerceAtLeast(0L)
        armed = false
        triggered = false
        return when {
            wasTriggered -> HoldReleaseOutcome.AlreadyTriggered
            elapsed >= effectiveDurationMs -> HoldReleaseOutcome.Triggered
            else -> HoldReleaseOutcome.ShortTap
        }
    }

    fun onPointerCancel() {
        armed = false
        triggered = false
    }
}

internal enum class DestructiveHoldLoopAction {
    CONTINUE,
    END_NORMALLY,
    CANCELLED
}

/**
 * Pure-JVM pointer-step bridge driven directly by [Modifier.destructiveHoldClickable].
 * Handles in-slop ACTION_MOVE triggering `HoldTickOutcome.Triggered` at >= holdDurationMs,
 * guards consumed/cancelled ACTION_UP so intercepted gestures NEVER fire a destructive action,
 * and disarms the state machine on missing pointer or consumed events.
 */
internal fun dispatchDestructiveHoldPointerStep(
    machine: DestructiveHoldStateMachine,
    pointerPresent: Boolean,
    pressed: Boolean,
    isConsumed: Boolean,
    uptimeMillis: Long,
    x: Float,
    y: Float,
    onShortTap: () -> Unit,
    onHoldConfirmed: () -> Unit
): DestructiveHoldLoopAction {
    if (!pointerPresent) {
        machine.onPointerCancel()
        return DestructiveHoldLoopAction.CANCELLED
    }
    if (!pressed) {
        if (isConsumed) {
            machine.onPointerCancel()
            return DestructiveHoldLoopAction.CANCELLED
        }
        when (machine.onPointerUp(uptimeMillis)) {
            HoldReleaseOutcome.Triggered -> onHoldConfirmed()
            HoldReleaseOutcome.ShortTap -> onShortTap()
            else -> Unit
        }
        return DestructiveHoldLoopAction.END_NORMALLY
    }
    if (isConsumed) {
        machine.onPointerCancel()
        return DestructiveHoldLoopAction.CANCELLED
    }
    return when (machine.onPointerMove(uptimeMillis, x, y)) {
        HoldTickOutcome.Triggered -> {
            onHoldConfirmed()
            DestructiveHoldLoopAction.CONTINUE
        }
        HoldTickOutcome.Cancelled -> {
            machine.onPointerCancel()
            DestructiveHoldLoopAction.CANCELLED
        }
        else -> DestructiveHoldLoopAction.CONTINUE
    }
}

internal enum class DestructiveUndoKind(val chipLabelRu: String) {
    OIL_MAINTENANCE("Отменить"),
    TRIP_RESET("Отменить"),
    SAVED_PLACE_DELETE("Отменить")
}

@Immutable
internal data class UndoEntry<T>(
    val id: Long,
    val kind: DestructiveUndoKind,
    val snapshot: T,
    val labelRu: String,
    val createdAtMs: Long,
    val expiresAtMs: Long
)

/**
 * Single-slot in-memory 6-second Undo controller (zero FBO, zero Material3 Snackbar, zero threads).
 * Recording a new destructive action overwrites any prior slot; consuming an unexpired entry pops
 * it atomically so double-taps can never restore twice.
 */
internal class DestructiveUndoController<T>(
    val timeoutMs: Long = DESTRUCTIVE_UNDO_TIMEOUT_MS
) {
    private val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
    private var nextId = 0L
    private var current: UndoEntry<T>? = null

    fun record(kind: DestructiveUndoKind, snapshot: T, labelRu: String, nowMs: Long): UndoEntry<T> {
        val entry = UndoEntry(
            id = ++nextId,
            kind = kind,
            snapshot = snapshot,
            labelRu = labelRu,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + effectiveTimeoutMs
        )
        current = entry
        return entry
    }

    fun activeEntry(nowMs: Long): UndoEntry<T>? {
        val e = current ?: return null
        if (nowMs < e.createdAtMs || nowMs >= e.expiresAtMs) {
            current = null
            return null
        }
        return e
    }

    fun remainingMs(nowMs: Long): Long {
        val e = activeEntry(nowMs) ?: return 0L
        return (e.expiresAtMs - nowMs).coerceAtLeast(0L)
    }

    fun consumeUndo(nowMs: Long): UndoEntry<T>? {
        val e = activeEntry(nowMs) ?: return null
        current = null
        return e
    }

    fun expireIfDue(nowMs: Long): Boolean {
        val e = current ?: return false
        if (nowMs < e.createdAtMs || nowMs >= e.expiresAtMs) {
            current = null
            return true
        }
        return false
    }

    fun clear() {
        current = null
    }
}

@Immutable
data class MaintenanceUndoSnapshot(
    val previousConfig: MaintenanceConfig,
    val kind: MaintenanceItemKind
)

@Immutable
data class TripResetUndoSnapshot(
    val leg: TripLegId,
    val previousTripA: PersistedTripState,
    val previousTripB: PersistedTripState,
    val previousActiveLeg: TripLegId,
    val previousSnapshot: TripSnapshot
)

@Immutable
data class SavedPlaceUndoSnapshot(
    val deletedPlace: SavedPlace
)

internal fun restoreMaintenanceFromUndo(
    controller: DestructiveUndoController<MaintenanceUndoSnapshot>,
    nowMs: Long,
    applyConfig: (MaintenanceConfig) -> Unit
): MaintenanceConfig? {
    val entry = controller.consumeUndo(nowMs) ?: return null
    val prior = entry.snapshot.previousConfig
    applyConfig(prior)
    return prior
}

internal fun restoreTripFromUndo(
    controller: DestructiveUndoController<TripResetUndoSnapshot>,
    nowMs: Long,
    applyRestore: (TripResetUndoSnapshot) -> Unit
): TripResetUndoSnapshot? {
    val entry = controller.consumeUndo(nowMs) ?: return null
    applyRestore(entry.snapshot)
    return entry.snapshot
}

internal fun restoreSavedPlaceFromUndo(
    controller: DestructiveUndoController<SavedPlaceUndoSnapshot>,
    nowMs: Long,
    currentPlaces: List<SavedPlace>
): List<SavedPlace>? {
    val entry = controller.consumeUndo(nowMs) ?: return null
    return SavedPlacesCatalog.upsert(currentPlaces, entry.snapshot.deletedPlace)
}

/**
 * Zero-FBO inline `'Отменить'` undo chip with WCAG AA+ contrast and ergonomic `CompactTouchHitbox`.
 */
@Composable
internal fun DestructiveUndoChip(
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "Отменить",
    minHeight: Dp = 28.dp,
    hitMinWidth: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    hitMinHeight: Dp = CockpitMetrics.COMPACT_TOUCH_MIN_DP,
    iconOnly: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    CompactTouchHitbox(
        shape = UNDO_CHIP_SHAPE,
        onClick = onUndo,
        modifier = modifier,
        minWidth = hitMinWidth,
        minHeight = hitMinHeight,
        role = Role.Button,
        contentDescription = label
    ) { indMod ->
        Row(
            modifier = Modifier
                .heightIn(min = minHeight)
                .background(palette.accentSoft, UNDO_CHIP_SHAPE)
                .border(1.5.dp, palette.accent, UNDO_CHIP_SHAPE)
                .then(indMod)
                .padding(horizontal = if (iconOnly) 6.dp else 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CockpitVectorIcon(icon = CockpitIcon.REFRESH, tint = palette.accentText, size = 11.dp, strokeWidth = 1.8.dp)
            if (!iconOnly) {
                LacettiText(
                    text = label,
                    color = palette.accentText,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1
                )
            }
        }
    }
}
