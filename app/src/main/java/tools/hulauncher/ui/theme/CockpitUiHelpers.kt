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
