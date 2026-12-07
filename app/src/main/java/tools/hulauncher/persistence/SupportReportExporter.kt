package tools.hulauncher.persistence

import androidx.compose.runtime.Immutable
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.SubsystemHealthDiagnostics
import tools.hulauncher.automotive.SubsystemHealthItem
import tools.hulauncher.data.AtomicJsonFileStore
import tools.hulauncher.data.DataFileSecurity
import java.io.File
import java.nio.charset.StandardCharsets

@Immutable
data class SupportReportExportResult(
    val success: Boolean,
    val file: File?,
    val isExternalSd: Boolean,
    val redactedText: String,
    val items: List<SubsystemHealthItem>,
    val summaryRu: String
)

/**
 * Evaluates the 6 in-car subsystems and atomically exports a PII-redacted support report
 * (strict NOFOLLOW write, zero GPS exact coords / MACs / phones / tokens).
 */
class SupportReportExporter(
    private val candidateFilesProvider: () -> List<Pair<File, Boolean>>
) {
    private val ioLock = Any()

    fun evaluateSubsystems(input: HealthDiagnosticsInput): List<SubsystemHealthItem> =
        SubsystemHealthDiagnostics.evaluate(input)

    fun exportRedactedReport(
        appVersion: String,
        sdkInt: Int,
        deviceModel: String,
        input: HealthDiagnosticsInput,
        extraNotes: String = ""
    ): SupportReportExportResult = synchronized(ioLock) {
        val items = SubsystemHealthDiagnostics.evaluate(input)
        val redacted = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = appVersion,
            sdkInt = sdkInt,
            deviceModel = deviceModel,
            items = items,
            extraNotes = extraNotes
        )
        val bytes = redacted.toByteArray(StandardCharsets.UTF_8)
        for ((target, isSd) in candidateFilesProvider()) {
            if (writeAtomicNoFollow(target, bytes)) {
                val loc = if (isSd) "/sdcard/hulauncher/diag" else "память приложения"
                return SupportReportExportResult(
                    success = true,
                    file = target,
                    isExternalSd = isSd,
                    redactedText = redacted,
                    items = items,
                    summaryRu = "Отчёт сохранён ($loc, PII скрыты)"
                )
            }
        }
        SupportReportExportResult(
            success = false,
            file = null,
            isExternalSd = false,
            redactedText = redacted,
            items = items,
            summaryRu = "Не удалось записать отчёт диагностики"
        )
    }

    private fun writeAtomicNoFollow(target: File, bytes: ByteArray): Boolean {
        val parent = AtomicJsonFileStore.prepareSafeWriteParent(target) ?: return false
        DataFileSecurity.reapStaleTempFiles(parent, target.name)
        val tmp = DataFileSecurity.uniqueTempFile(parent, target.name)
        var created = false
        return try {
            AtomicJsonFileStore.writeTempFileFsynced(tmp, bytes, onCreated = { created = true })
            val committed = AtomicJsonFileStore.commitTempFileToTarget(parent, tmp, target)
            if (committed) created = false
            committed
        } catch (_: Exception) {
            false
        } finally {
            if (created) AtomicJsonFileStore.deleteRegularFileNoFollow(tmp)
        }
    }

    companion object {
        const val REPORT_FILENAME = "drivedeck-support-report.txt"
    }
}
