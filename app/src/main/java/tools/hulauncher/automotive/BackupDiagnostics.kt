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
    const val MAX_BACKUP_BYTES = 64 * 1024
    const val MAX_SUPPORTED_SCHEMA = 4
    const val MAX_JSON_DEPTH = StrictJsonGuard.DEFAULT_MAX_DEPTH

    /**
     * Non-recursive O(1)-stack RFC 8259 nesting & syntax validator guarding `org.json.JSONObject`
     * against `StackOverflowError` and AOSP single-quote/comment/unquoted-key differentials.
     */
    internal fun hasSafeJsonObjectNesting(raw: String, maxDepth: Int = MAX_JSON_DEPTH): Boolean =
        StrictJsonGuard.hasSafeJsonStructure(
            raw = raw,
            maxDepth = maxDepth,
            maxUtf8Bytes = Int.MAX_VALUE,
            rootKind = JsonRootKind.OBJECT,
            rejectDuplicateKeys = true
        )

    /**
     * Single-source-of-truth structural & schema-version validator shared by [BackupDiagnostics]
     * and `SettingsBackupCodec` (enforces exact UTF-8 byte ceiling, non-empty payload, strict
     * RFC 8259 JSON object syntax/depth, and exact integer `schemaVersion` typing).
     */
    fun validateBackupPayloadStructure(
        rawJson: String?,
        maxBytes: Int = MAX_BACKUP_BYTES,
        maxSupportedSchema: Int = MAX_SUPPORTED_SCHEMA
    ): BackupFailureReason {
        if (rawJson == null) return BackupFailureReason.FILE_NOT_FOUND
        if (StrictJsonGuard.utf8ByteLengthExceeds(rawJson, maxBytes)) return BackupFailureReason.OVERSIZE_REJECTED
        if (rawJson.isBlank()) return BackupFailureReason.CORRUPT_OR_INVALID_JSON
        if (!StrictJsonGuard.hasSafeJsonStructure(
                raw = rawJson,
                maxDepth = MAX_JSON_DEPTH,
                maxUtf8Bytes = maxBytes,
                rootKind = JsonRootKind.OBJECT,
                rejectDuplicateKeys = true
            )
        ) {
            return BackupFailureReason.CORRUPT_OR_INVALID_JSON
        }
        return try {
            val obj = org.json.JSONObject(rawJson)
            val version = StrictJsonGuard.optStrictInt(obj, "schemaVersion")
            when {
                version == null || version < 1 -> BackupFailureReason.CORRUPT_OR_INVALID_JSON
                version > maxSupportedSchema -> BackupFailureReason.UNSUPPORTED_SCHEMA_VERSION
                else -> BackupFailureReason.OK
            }
        } catch (_: Exception) {
            BackupFailureReason.CORRUPT_OR_INVALID_JSON
        }
    }

    fun isValidBackupPayload(
        rawJson: String?,
        maxBytes: Int = MAX_BACKUP_BYTES,
        maxSupportedSchema: Int = MAX_SUPPORTED_SCHEMA
    ): Boolean = validateBackupPayloadStructure(rawJson, maxBytes, maxSupportedSchema) == BackupFailureReason.OK

    fun classifyJsonPayload(
        rawJson: String?,
        maxBytes: Int = MAX_BACKUP_BYTES,
        maxSupportedSchema: Int = MAX_SUPPORTED_SCHEMA
    ): BackupFailureReason = validateBackupPayloadStructure(rawJson, maxBytes, maxSupportedSchema)

    fun isUndoAvailable(token: BackupUndoToken?, nowMonoMs: Long): Boolean {
        if (token == null || token.previousPrefsJson.isBlank()) return false
        val elapsed = nowMonoMs - token.capturedAtMonoMs
        return elapsed in 0L..UNDO_WINDOW_MS
    }
}
