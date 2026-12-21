package tools.hulauncher.ui.theme

import android.os.SystemClock
import androidx.compose.runtime.Immutable
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.TripSnapshot
import kotlin.math.hypot

// =========================================================================
// True 1-Second Destructive Hold State Machine & Monotonic 6-Second Undo
// =========================================================================

internal const val DESTRUCTIVE_HOLD_DURATION_MS = 1_000L
internal const val DESTRUCTIVE_UNDO_TIMEOUT_MS = 6_000L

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
 * Pure-JVM pointer-step bridge driven directly by `Modifier.destructiveHoldClickable`.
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
 * Single-slot in-memory 6-second Undo controller driven by monotonic `SystemClock.elapsedRealtime()`
 * (with injectable test clock) so NTP/GPS/NITZ wall-clock adjustments never break the undo window.
 */
internal class DestructiveUndoController<T>(
    val timeoutMs: Long = DESTRUCTIVE_UNDO_TIMEOUT_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    constructor(timeoutMs: Long) : this(timeoutMs, { SystemClock.elapsedRealtime() })
    private val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
    private var nextId = 0L
    private var current: UndoEntry<T>? = null

    fun record(kind: DestructiveUndoKind, snapshot: T, labelRu: String): UndoEntry<T> =
        record(kind, snapshot, labelRu, clockMs())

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

    fun activeEntry(): UndoEntry<T>? = activeEntry(clockMs())

    fun activeEntry(nowMs: Long): UndoEntry<T>? {
        val e = current ?: return null
        if (nowMs < e.createdAtMs || nowMs >= e.expiresAtMs) {
            current = null
            return null
        }
        return e
    }

    fun remainingMs(): Long = remainingMs(clockMs())

    fun remainingMs(nowMs: Long): Long {
        val e = activeEntry(nowMs) ?: return 0L
        return (e.expiresAtMs - nowMs).coerceAtLeast(0L)
    }

    fun consumeUndo(): UndoEntry<T>? = consumeUndo(clockMs())

    fun consumeUndo(nowMs: Long): UndoEntry<T>? {
        val e = activeEntry(nowMs) ?: return null
        current = null
        return e
    }

    fun expireIfDue(): Boolean = expireIfDue(clockMs())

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

internal sealed interface SavedPlaceUndoRestoreOutcome {
    data class Restored(val updatedPlaces: List<SavedPlace>) : SavedPlaceUndoRestoreOutcome
    data class CapacityFull(val noticeRu: String) : SavedPlaceUndoRestoreOutcome
    data object Expired : SavedPlaceUndoRestoreOutcome
}

internal fun resolveSavedPlaceUndoRestore(
    controller: DestructiveUndoController<SavedPlaceUndoSnapshot>,
    nowMs: Long,
    currentPlaces: List<SavedPlace>
): SavedPlaceUndoRestoreOutcome {
    val entry = controller.consumeUndo(nowMs) ?: return SavedPlaceUndoRestoreOutcome.Expired
    val deleted = entry.snapshot.deletedPlace
    val alreadyPresent = currentPlaces.any { it.id == deleted.id }
    if (!alreadyPresent && currentPlaces.size >= SavedPlacesCatalog.MAX_PLACES) {
        return SavedPlaceUndoRestoreOutcome.CapacityFull(
            "Лимит ${SavedPlacesCatalog.MAX_PLACES} мест заполнен — «${deleted.label}» не восстановлено"
        )
    }
    return SavedPlaceUndoRestoreOutcome.Restored(SavedPlacesCatalog.upsert(currentPlaces, deleted))
}

internal fun restoreSavedPlaceFromUndo(
    controller: DestructiveUndoController<SavedPlaceUndoSnapshot>,
    nowMs: Long,
    currentPlaces: List<SavedPlace>
): List<SavedPlace>? = when (val outcome = resolveSavedPlaceUndoRestore(controller, nowMs, currentPlaces)) {
    is SavedPlaceUndoRestoreOutcome.Restored -> outcome.updatedPlaces
    else -> null
}
