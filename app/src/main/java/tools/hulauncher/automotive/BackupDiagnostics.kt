package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable

enum class BackupFailureReason(
    val titleRu: String,
    val hintRu: String,
    val isError: Boolean
) {
    OK("Готово", "Операция выполнена успешно.", isError = false),
    FILE_NOT_FOUND("Файл бэкапа не найден", "Сначала выполните экспорт в /sdcard/hulauncher/backup.json.", isError = true),
    PERMISSION_DENIED("Нет доступа к памяти", "Проверьте разрешение на запись во внутреннее хранилище.", isError = true),
    OVERSIZE_REJECTED("Файл слишком большой", "Размер backup.json превышает лимит 64 КБ.", isError = true),
    CORRUPT_OR_INVALID_JSON("Повреждённый JSON", "Файл повреждён или обрезан; попробуйте backup.prev.json.", isError = true),
    UNSUPPORTED_SCHEMA_VERSION("Неподдерживаемая версия", "Бэкап создан более новой версией DriveDeck OS.", isError = true),
    SYMLINK_OR_IO_ERROR("Ошибка ввода-вывода / symlink", "Проверьте свободное место и отсутствие symlink в /sdcard/hulauncher.", isError = true)
}

@Immutable
data class BackupOperationReport(
    val reason: BackupFailureReason,
    val rotatedPreviousBackup: Boolean = false,
    val canUndoRestore: Boolean = false,
    val detailRu: String = reason.titleRu
) {
    val isSuccess: Boolean get() = reason == BackupFailureReason.OK
}

@Immutable
data class BackupUndoToken(
    val previousPrefsJson: String,
    val capturedAtMonoMs: Long
)

/**
 * Pure-JVM backup failure classifier, overwrite/rotation policy (`backup.prev.json`),
 * and pre-restore Undo token lifecycle manager.
 */
object BackupDiagnostics {
    const val BACKUP_FILENAME = "backup.json"
    const val PREV_BACKUP_FILENAME = "backup.prev.json"
    const val UNDO_WINDOW_MS = 60_000L
    const val MAX_JSON_DEPTH = 32

    /**
     * Non-recursive O(1)-stack nesting validator guarding `org.json.JSONObject` against
     * `StackOverflowError` on maliciously nested untrusted `/sdcard` backup JSON payloads.
     */
    internal fun hasSafeJsonObjectNesting(raw: String, maxDepth: Int = MAX_JSON_DEPTH): Boolean {
        var i = 0
        val len = raw.length
        while (i < len && raw[i].isWhitespace()) i++
        if (i >= len || raw[i] != '{') return false
        var depth = 0
        var inString = false
        var escaped = false
        while (i < len) {
            val ch = raw[i++]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{', '[' -> {
                        depth++
                        if (depth > maxDepth) return false
                    }
                    '}', ']' -> {
                        depth--
                        if (depth < 0) return false
                    }
                }
            }
        }
        return !inString && depth == 0
    }

    fun classifyJsonPayload(
        rawJson: String?,
        maxBytes: Int = 64 * 1024,
        maxSupportedSchema: Int = 4
    ): BackupFailureReason {
        if (rawJson == null) return BackupFailureReason.FILE_NOT_FOUND
        if (rawJson.length > maxBytes) return BackupFailureReason.OVERSIZE_REJECTED
        if (rawJson.isBlank()) return BackupFailureReason.CORRUPT_OR_INVALID_JSON
        if (!hasSafeJsonObjectNesting(rawJson)) return BackupFailureReason.CORRUPT_OR_INVALID_JSON
        return try {
            val obj = org.json.JSONObject(rawJson)
            val version = obj.optInt("schemaVersion", -1)
            when {
                version < 1 -> BackupFailureReason.CORRUPT_OR_INVALID_JSON
                version > maxSupportedSchema -> BackupFailureReason.UNSUPPORTED_SCHEMA_VERSION
                else -> BackupFailureReason.OK
            }
        } catch (_: Exception) {
            BackupFailureReason.CORRUPT_OR_INVALID_JSON
        }
    }

    fun isUndoAvailable(token: BackupUndoToken?, nowMonoMs: Long): Boolean {
        if (token == null || token.previousPrefsJson.isBlank()) return false
        val elapsed = nowMonoMs - token.capturedAtMonoMs
        return elapsed in 0L..UNDO_WINDOW_MS
    }
}
