package tools.hulauncher.persistence

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.automotive.BackupDiagnostics
import tools.hulauncher.automotive.BackupFailureReason
import tools.hulauncher.automotive.BackupOperationReport
import tools.hulauncher.automotive.BackupUndoToken
import tools.hulauncher.data.AtomicJsonFileStore
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.BackupOutcome
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.SettingsBackupCodec
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates safe backup export with NOFOLLOW `backup.prev.json` rotation, typed 6-cause
 * import diagnostics, and 60-second pre-restore Undo rollback on top of [PrefsStore].
 */
class BackupRotationManager(
    private val nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    class UndoExpiryStateFlow internal constructor(
        private val delegate: StateFlow<Long>
    ) : StateFlow<Long> by delegate

    private val lastUndoToken = AtomicReference<BackupUndoToken?>(null)
    private val _undoExpiresAtMonoMs = MutableStateFlow(0L)
    val undoExpiresAtMonoMs: StateFlow<Long> = UndoExpiryStateFlow(_undoExpiresAtMonoMs)

    fun hasExistingBackup(candidates: List<Pair<File, Boolean>>): Boolean =
        candidates.any { (f, _) -> AtomicJsonFileStore.existsOrRecoverable(f) }

    fun hasPreviousBackup(candidates: List<Pair<File, Boolean>>): Boolean =
        candidates.any { (f, _) ->
            val parent = f.parentFile ?: return@any false
            AtomicJsonFileStore.existsOrRecoverable(File(parent, BackupDiagnostics.PREV_BACKUP_FILENAME))
        }

    fun remainingUndoMs(): Long {
        val token = lastUndoToken.get() ?: run {
            if (_undoExpiresAtMonoMs.value != 0L) _undoExpiresAtMonoMs.value = 0L
            return 0L
        }
        val now = nowMonoMs()
        if (!BackupDiagnostics.isUndoAvailable(token, now)) {
            if (lastUndoToken.compareAndSet(token, null)) {
                _undoExpiresAtMonoMs.value = 0L
            }
            return 0L
        }
        val expiresAt = token.capturedAtMonoMs + BackupDiagnostics.UNDO_WINDOW_MS
        if (_undoExpiresAtMonoMs.value != expiresAt) _undoExpiresAtMonoMs.value = expiresAt
        return (expiresAt - now).coerceAtLeast(0L)
    }

    fun canUndoRestore(): Boolean = remainingUndoMs() > 0L

    private fun armUndoToken(preSnapshotJson: String) {
        val captured = nowMonoMs()
        lastUndoToken.set(BackupUndoToken(preSnapshotJson, captured))
        _undoExpiresAtMonoMs.value = captured + BackupDiagnostics.UNDO_WINDOW_MS
    }

    private fun clearUndoToken() {
        lastUndoToken.set(null)
        _undoExpiresAtMonoMs.value = 0L
    }

    /**
     * Captures existing valid backups read-only, runs fail-closed export under [PrefsStore.backupIoLock],
     * and rotates ONLY the single winning target's prior backup into `backup.prev.json` after export succeeds.
     */
    fun exportWithRotation(
        prefsStore: PrefsStore,
        candidates: List<Pair<File, Boolean>> = prefsStore.backupCandidateFiles()
    ): BackupOperationReport = synchronized(prefsStore.backupIoLock) {
        val priorBytesByPath = LinkedHashMap<String, ByteArray>(candidates.size)
        for ((file, _) in candidates) {
            readValidBackupBytesReadOnly(file)?.let { priorBytesByPath[file.absolutePath] = it }
        }
        when (val outcome = prefsStore.runBackup(BackupOp.EXPORT)) {
            is BackupOutcome.Exported -> {
                val priorBytes = priorBytesByPath[outcome.file.absolutePath]
                val rotated = if (priorBytes != null) {
                    writeRotatedPrevNoFollow(outcome.file, priorBytes)
                } else {
                    false
                }
                val place = if (outcome.isExternalSd) "SD" else "память"
                val suffix = if (rotated) " (предыдущий -> backup.prev.json)" else ""
                BackupOperationReport(
                    reason = BackupFailureReason.OK,
                    rotatedPreviousBackup = rotated,
                    canUndoRestore = canUndoRestore(),
                    detailRu = "Сохранено в $place$suffix"
                )
            }
            is BackupOutcome.Failed -> {
                val reason = classifyExportFailure(candidates)
                BackupOperationReport(
                    reason = reason,
                    rotatedPreviousBackup = false,
                    canUndoRestore = canUndoRestore(),
                    detailRu = "${reason.titleRu}: ${outcome.reasonRu}"
                )
            }
            is BackupOutcome.Imported -> BackupOperationReport(
                reason = BackupFailureReason.OK,
                rotatedPreviousBackup = false,
                detailRu = "Сохранено"
            )
        }
    }

    /**
     * Captures a pre-restore Undo snapshot, runs fail-closed import via [PrefsStore], and returns
     * a typed [BackupOperationReport] distinguishing all 6 [BackupFailureReason] causes.
     */
    fun importWithDiagnosticsAndUndo(
        prefsStore: PrefsStore,
        candidates: List<Pair<File, Boolean>> = prefsStore.backupCandidateFiles()
    ): BackupOperationReport = synchronized(prefsStore.backupIoLock) {
        val preSnapshotJson = SettingsBackupCodec.encode(prefsStore.buildBackupSnapshot())
        when (val outcome = prefsStore.runBackup(BackupOp.IMPORT)) {
            is BackupOutcome.Imported -> {
                armUndoToken(preSnapshotJson)
                val place = if (outcome.isExternalSd) "SD" else "памяти"
                BackupOperationReport(
                    reason = BackupFailureReason.OK,
                    canUndoRestore = true,
                    detailRu = "Восстановлено с $place • можно отменить 60 с"
                )
            }
            is BackupOutcome.Failed -> {
                val reason = diagnoseImportFailure(candidates)
                BackupOperationReport(
                    reason = reason,
                    canUndoRestore = canUndoRestore(),
                    detailRu = "${reason.titleRu} — ${reason.hintRu}"
                )
            }
            is BackupOutcome.Exported -> BackupOperationReport(
                reason = BackupFailureReason.OK,
                detailRu = "Готово"
            )
        }
    }

    /** Restores the rotated sibling `backup.prev.json` with strict NOFOLLOW validation and 60s Undo rollback. */
    fun restorePreviousBackup(
        prefsStore: PrefsStore,
        candidates: List<Pair<File, Boolean>> = prefsStore.backupCandidateFiles()
    ): BackupOperationReport = synchronized(prefsStore.backupIoLock) {
        val prevCandidates = candidates.mapNotNull { (f, isSd) ->
            f.parentFile?.let { File(it, BackupDiagnostics.PREV_BACKUP_FILENAME) to isSd }
        }
        val preSnapshotJson = SettingsBackupCodec.encode(prefsStore.buildBackupSnapshot())
        for ((prevFile, isSd) in prevCandidates) {
            if (!AtomicJsonFileStore.existsOrRecoverable(prevFile)) continue
            val snapshot = SettingsBackupCodec.readBounded(prevFile)
            if (snapshot != null) {
                prefsStore.applyBackupSnapshot(snapshot)
                armUndoToken(preSnapshotJson)
                val place = if (isSd) "SD" else "памяти"
                return BackupOperationReport(
                    reason = BackupFailureReason.OK,
                    canUndoRestore = true,
                    detailRu = "Восстановлена пред. копия с $place • отмена 60 с"
                )
            }
            val reason = diagnoseImportFailure(listOf(prevFile to isSd))
            return BackupOperationReport(
                reason = reason,
                canUndoRestore = canUndoRestore(),
                detailRu = "${reason.titleRu} — ${reason.hintRu}"
            )
        }
        BackupOperationReport(
            reason = BackupFailureReason.FILE_NOT_FOUND,
            canUndoRestore = canUndoRestore(),
            detailRu = "Предыдущая копия (backup.prev.json) не найдена"
        )
    }

    /** Restores the captured pre-import snapshot if still inside the 60-second Undo window. */
    fun undoLastRestore(prefsStore: PrefsStore): BackupOperationReport = synchronized(prefsStore.backupIoLock) {
        val token = lastUndoToken.get()
        if (!BackupDiagnostics.isUndoAvailable(token, nowMonoMs())) {
            clearUndoToken()
            return BackupOperationReport(
                reason = BackupFailureReason.FILE_NOT_FOUND,
                canUndoRestore = false,
                detailRu = "Время отмены истекло"
            )
        }
        val decoded = SettingsBackupCodec.decode(token!!.previousPrefsJson)
        if (decoded == null) {
            clearUndoToken()
            return BackupOperationReport(
                reason = BackupFailureReason.CORRUPT_OR_INVALID_JSON,
                canUndoRestore = false,
                detailRu = "Снимок отката повреждён"
            )
        }
        prefsStore.applyBackupSnapshot(decoded)
        clearUndoToken()
        BackupOperationReport(
            reason = BackupFailureReason.OK,
            canUndoRestore = false,
            detailRu = "Восстановление отменено"
        )
    }

    private fun readValidBackupBytesReadOnly(sourceFile: File): ByteArray? {
        val parent = sourceFile.parentFile ?: return null
        if (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(sourceFile.toPath())) return null
        val bytes = AtomicJsonFileStore.readRegularBytesReadOnly(sourceFile, SettingsBackupCodec.MAX_BACKUP_BYTES)
            ?: return null
        val raw = SettingsBackupCodec.decodeUtf8BackupBytesStrict(bytes, SettingsBackupCodec.MAX_BACKUP_BYTES)
            ?: return null
        if (!BackupDiagnostics.isValidBackupPayload(raw, SettingsBackupCodec.MAX_BACKUP_BYTES, SettingsBackupCodec.SCHEMA_VERSION)) {
            return null
        }
        if (SettingsBackupCodec.decode(raw) == null) return null
        return bytes
    }

    private fun writeRotatedPrevNoFollow(sourceFile: File, bytes: ByteArray): Boolean {
        val parent = sourceFile.parentFile ?: return false
        if (Files.isSymbolicLink(parent.toPath())) return false
        val prevFile = File(parent, BackupDiagnostics.PREV_BACKUP_FILENAME)
        if (Files.isSymbolicLink(prevFile.toPath())) return false
        return AtomicJsonFileStore.writeAtomicBytes(prevFile, bytes)
    }

    private fun classifyExportFailure(candidates: List<Pair<File, Boolean>>): BackupFailureReason {
        for ((file, _) in candidates) {
            val parent = file.parentFile ?: continue
            if (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(file.toPath())) {
                return BackupFailureReason.SYMLINK_OR_IO_ERROR
            }
            var ancestor: File? = parent
            while (ancestor != null && !ancestor.exists()) {
                if (Files.isSymbolicLink(ancestor.toPath())) return BackupFailureReason.SYMLINK_OR_IO_ERROR
                ancestor = ancestor.parentFile
            }
            if (ancestor != null && Files.isSymbolicLink(ancestor.toPath())) {
                return BackupFailureReason.SYMLINK_OR_IO_ERROR
            }
            if (ancestor != null && !ancestor.canWrite()) {
                return BackupFailureReason.PERMISSION_DENIED
            }
        }
        return BackupFailureReason.SYMLINK_OR_IO_ERROR
    }

    private fun diagnoseImportFailure(candidates: List<Pair<File, Boolean>>): BackupFailureReason {
        var sawAnyCandidate = false
        var sawPermissionDenied = false
        for ((file, _) in candidates) {
            val parent = file.parentFile
            if (parent != null && Files.isSymbolicLink(parent.toPath())) {
                return BackupFailureReason.SYMLINK_OR_IO_ERROR
            }
            if (Files.isSymbolicLink(file.toPath())) {
                return BackupFailureReason.SYMLINK_OR_IO_ERROR
            }
            val targetFile = if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                file
            } else {
                val bak = parent?.let { File(it, "${file.name}.bak") }
                if (bak != null && Files.isSymbolicLink(bak.toPath())) {
                    return BackupFailureReason.SYMLINK_OR_IO_ERROR
                }
                if (bak != null && Files.exists(bak.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    bak
                } else {
                    var ancestor = parent
                    while (ancestor != null && !ancestor.exists()) ancestor = ancestor.parentFile
                    if (ancestor != null && !ancestor.canRead()) sawPermissionDenied = true
                    continue
                }
            }
            sawAnyCandidate = true
            val attrs = AtomicJsonFileStore.readAttributesNoFollow(targetFile)
            if (attrs == null || !AtomicJsonFileStore.isRegularNonSymlink(attrs)) {
                return BackupFailureReason.SYMLINK_OR_IO_ERROR
            }
            if (!targetFile.canRead()) {
                sawPermissionDenied = true
                continue
            }
            if (attrs.size() == 0L) {
                return BackupFailureReason.CORRUPT_OR_INVALID_JSON
            }
            if (attrs.size() > SettingsBackupCodec.MAX_BACKUP_BYTES.toLong()) {
                return BackupFailureReason.OVERSIZE_REJECTED
            }
            val bytes = AtomicJsonFileStore.readRegularBytesReadOnly(targetFile, SettingsBackupCodec.MAX_BACKUP_BYTES)
                ?: return BackupFailureReason.SYMLINK_OR_IO_ERROR
            val rawJson = SettingsBackupCodec.decodeUtf8BackupBytesStrict(bytes, SettingsBackupCodec.MAX_BACKUP_BYTES)
                ?: return BackupFailureReason.CORRUPT_OR_INVALID_JSON
            val classified = BackupDiagnostics.validateBackupPayloadStructure(
                rawJson = rawJson,
                maxBytes = SettingsBackupCodec.MAX_BACKUP_BYTES,
                maxSupportedSchema = SettingsBackupCodec.SCHEMA_VERSION
            )
            if (classified != BackupFailureReason.OK) return classified
        }
        return when {
            sawPermissionDenied -> BackupFailureReason.PERMISSION_DENIED
            !sawAnyCandidate -> BackupFailureReason.FILE_NOT_FOUND
            else -> BackupFailureReason.CORRUPT_OR_INVALID_JSON
        }
    }
}
