package tools.hulauncher.persistence

import tools.hulauncher.automotive.BackupDiagnostics
import tools.hulauncher.automotive.BackupFailureReason
import tools.hulauncher.automotive.BackupOperationReport
import tools.hulauncher.automotive.BackupUndoToken
import tools.hulauncher.data.AtomicJsonFileStore
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.BackupOutcome
import tools.hulauncher.data.DataFileSecurity
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.SettingsBackupCodec
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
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
    private val ioLock = Any()
    private val lastUndoToken = AtomicReference<BackupUndoToken?>(null)

    fun hasExistingBackup(candidates: List<Pair<File, Boolean>>): Boolean =
        candidates.any { (f, _) -> AtomicJsonFileStore.existsOrRecoverable(f) }

    fun hasPreviousBackup(candidates: List<Pair<File, Boolean>>): Boolean =
        candidates.any { (f, _) ->
            val parent = f.parentFile ?: return@any false
            AtomicJsonFileStore.existsOrRecoverable(File(parent, BackupDiagnostics.PREV_BACKUP_FILENAME))
        }

    fun canUndoRestore(): Boolean = BackupDiagnostics.isUndoAvailable(lastUndoToken.get(), nowMonoMs())

    /**
     * Rotates any existing valid `backup.json` atomically to sibling `backup.prev.json` (NOFOLLOW)
     * before exporting the new backup snapshot via [PrefsStore.runBackup].
     */
    fun exportWithRotation(
        prefsStore: PrefsStore,
        candidates: List<Pair<File, Boolean>> = prefsStore.backupCandidateFiles()
    ): BackupOperationReport = synchronized(ioLock) {
        var rotated = false
        for ((file, _) in candidates) {
            if (rotateExistingBackupNoFollow(file)) {
                rotated = true
            }
        }
        when (val outcome = prefsStore.runBackup(BackupOp.EXPORT)) {
            is BackupOutcome.Exported -> {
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
                    rotatedPreviousBackup = rotated,
                    canUndoRestore = canUndoRestore(),
                    detailRu = "${reason.titleRu}: ${outcome.reasonRu}"
                )
            }
            is BackupOutcome.Imported -> BackupOperationReport(
                reason = BackupFailureReason.OK,
                rotatedPreviousBackup = rotated,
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
    ): BackupOperationReport = synchronized(ioLock) {
        val preSnapshotJson = SettingsBackupCodec.encode(prefsStore.buildBackupSnapshot())
        when (val outcome = prefsStore.runBackup(BackupOp.IMPORT)) {
            is BackupOutcome.Imported -> {
                lastUndoToken.set(BackupUndoToken(preSnapshotJson, nowMonoMs()))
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

    /** Restores the captured pre-import snapshot if still inside the 60-second Undo window. */
    fun undoLastRestore(prefsStore: PrefsStore): BackupOperationReport = synchronized(ioLock) {
        val token = lastUndoToken.get()
        if (!BackupDiagnostics.isUndoAvailable(token, nowMonoMs())) {
            lastUndoToken.set(null)
            return BackupOperationReport(
                reason = BackupFailureReason.FILE_NOT_FOUND,
                canUndoRestore = false,
                detailRu = "Время отмены истекло"
            )
        }
        val decoded = SettingsBackupCodec.decode(token!!.previousPrefsJson)
            ?: return BackupOperationReport(
                reason = BackupFailureReason.CORRUPT_OR_INVALID_JSON,
                canUndoRestore = false,
                detailRu = "Снимок отката повреждён"
            )
        prefsStore.applyBackupSnapshot(decoded)
        lastUndoToken.set(null)
        BackupOperationReport(
            reason = BackupFailureReason.OK,
            canUndoRestore = false,
            detailRu = "Восстановление отменено"
        )
    }

    private fun rotateExistingBackupNoFollow(sourceFile: File): Boolean {
        val parent = sourceFile.parentFile ?: return false
        if (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(sourceFile.toPath())) return false
        val bytes = AtomicJsonFileStore.readBoundedRegularBytes(
            sourceFile = sourceFile,
            maxBytes = SettingsBackupCodec.MAX_BACKUP_BYTES,
            validator = { candidate ->
                BackupDiagnostics.isValidBackupPayload(
                    rawJson = String(candidate, StandardCharsets.UTF_8),
                    maxBytes = SettingsBackupCodec.MAX_BACKUP_BYTES,
                    maxSupportedSchema = SettingsBackupCodec.SCHEMA_VERSION
                )
            }
        ) ?: return false
        val raw = String(bytes, StandardCharsets.UTF_8)
        if (SettingsBackupCodec.decode(raw) == null) return false
        val prevTarget = File(parent, BackupDiagnostics.PREV_BACKUP_FILENAME)
        val safeParent = AtomicJsonFileStore.prepareSafeWriteParent(prevTarget) ?: return false
        DataFileSecurity.reapStaleTempFiles(safeParent, prevTarget.name)
        val tmp = DataFileSecurity.uniqueTempFile(safeParent, prevTarget.name)
        var created = false
        return try {
            AtomicJsonFileStore.writeTempFileFsynced(tmp, bytes, onCreated = { created = true })
            val committed = AtomicJsonFileStore.commitTempFileToTarget(safeParent, tmp, prevTarget)
            if (committed) created = false
            committed
        } catch (_: Exception) {
            false
        } finally {
            if (created) AtomicJsonFileStore.deleteRegularFileNoFollow(tmp)
        }
    }

    private fun classifyExportFailure(candidates: List<Pair<File, Boolean>>): BackupFailureReason {
        for ((file, _) in candidates) {
            val parent = file.parentFile
            if (parent != null && (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(file.toPath()))) {
                return BackupFailureReason.SYMLINK_OR_IO_ERROR
            }
            if (parent != null && parent.exists() && !parent.canWrite()) {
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
                    if (parent != null && parent.exists() && !parent.canRead()) sawPermissionDenied = true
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
            val bytes = AtomicJsonFileStore.readBoundedRegularBytes(targetFile, SettingsBackupCodec.MAX_BACKUP_BYTES)
                ?: return BackupFailureReason.SYMLINK_OR_IO_ERROR
            val rawJson = try {
                StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                return BackupFailureReason.CORRUPT_OR_INVALID_JSON
            }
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
