package tools.hulauncher.ui.theme

/** Identifies which save button in SavedPlacesOverlay triggered the brief saved confirmation flash. */
enum class SavedFlashSource {
    NONE,
    HERE,
    FINISH
}

/**
 * State-aware empty copy for SavedPlacesOverlay that differentiates active GPS acquisition from
 * absent GPS fix and always explains the indoor Share -> "Сохранить финиш" workflow.
 */
fun resolveSavedPlacesEmptyCopy(hasValidFix: Boolean, satellitesVisible: Int): String = when {
    hasValidFix ->
        "Сохранённых мест пока нет. Нажмите «Сохранить здесь» или отправьте точку из Яндекс.Карт (Поделиться → «Сохранить финиш»)."
    satellitesVisible > 0 ->
        "Поиск GPS ($satellitesVisible спутн.). Пока нет фикса, отправьте точку из Яндекс.Карт (Поделиться → «Сохранить финиш»)."
    else ->
        "Нет GPS — можно отправить точку из Яндекс.Карт (Поделиться → «Сохранить финиш»)."
}

fun resolveSaveHereLabel(
    hasValidFix: Boolean,
    satellitesVisible: Int,
    driveLockActive: Boolean,
    flashedHere: Boolean
): String = when {
    flashedHere -> "Сохранено ✓"
    driveLockActive -> "На стоянке"
    hasValidFix -> "Сохранить здесь"
    satellitesVisible > 0 -> "Поиск GPS…"
    else -> "Нет GPS"
}

fun resolveUltraNarrowResetHintRu(isService: Boolean): String =
    if (isService) "Удерживайте 1 с для сброса замены масла" else "Удерживайте 1 с для сброса поездки"

internal const val DRIVE_LOCK_UI_NOTICE_RU: String =
    "Только на стоянке • Редактирование недоступно в движении"

/**
 * Resolves the wall-clock reference timestamp for weather cache-age evaluation from a minute-floored
 * [minuteEpoch] tick without sub-minute lag behind [updatedAtMs] (BUG-003), while strictly preserving
 * backward wall-clock skew protection when [updatedAtMs] lies in a future minute (`>= 60_000 ms` ahead).
 */
internal fun resolveWeatherCacheNowEpochMs(
    minuteEpoch: Long,
    updatedAtMs: Long,
    wallNowMs: Long = System.currentTimeMillis()
): Long {
    val minuteStartMs = minuteEpoch * 60_000L
    val baseNowMs = if (wallNowMs in minuteStartMs until (minuteStartMs + 120_000L)) {
        wallNowMs
    } else {
        minuteStartMs
    }
    return if (updatedAtMs > baseNowMs && (updatedAtMs - minuteStartMs) in 0L until 60_000L) {
        updatedAtMs
    } else {
        baseNowMs
    }
}

/**
 * Aligns a minute-floored [nowEpochMs] passed into a weather sheet when [updatedAtMs] falls within
 * the exact same minute (`0..59,999 ms`), while keeping genuinely future-minute timestamps as stale.
 */
internal fun alignWeatherSheetNowEpochMs(nowEpochMs: Long, updatedAtMs: Long): Long =
    if (updatedAtMs > nowEpochMs && nowEpochMs % 60_000L == 0L && (updatedAtMs - nowEpochMs) < 60_000L) {
        updatedAtMs
    } else {
        nowEpochMs
    }
