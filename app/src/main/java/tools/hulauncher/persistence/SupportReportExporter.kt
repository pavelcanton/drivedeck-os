package tools.hulauncher.persistence

import androidx.compose.runtime.Immutable
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.SubsystemHealthDiagnostics
import tools.hulauncher.automotive.SubsystemHealthItem
import tools.hulauncher.data.AtomicJsonFileStore
import tools.hulauncher.data.DataTextSanitizer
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
        val safeVersion = DataTextSanitizer.sanitizeDisplayText(appVersion, maxLen = 32, maxScanChars = 128).ifEmpty { "unknown" }
        val safeModel = DataTextSanitizer.sanitizeDisplayText(deviceModel, maxLen = 48, maxScanChars = 128).ifEmpty { "unknown" }
        val safeNotes = extraNotes.take(MAX_RAW_NOTES_CHARS)
        val rawRedacted = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = safeVersion,
            sdkInt = sdkInt,
            deviceModel = safeModel,
            items = items,
            extraNotes = safeNotes
        )
        val redacted = truncateUtf8Bounded(rawRedacted, MAX_REPORT_BYTES)
        val bytes = redacted.toByteArray(StandardCharsets.UTF_8)
        val candidates = try {
            candidateFilesProvider()
        } catch (_: Exception) {
            return SupportReportExportResult(
                success = false,
                file = null,
                isExternalSd = false,
                redactedText = redacted,
                items = items,
                summaryRu = "Не удалось записать отчёт диагностики"
            )
        }
        for ((target, isSd) in candidates) {
            val wrote = try {
                writeAtomicNoFollow(target, bytes)
            } catch (_: Exception) {
                false
            }
            if (wrote) {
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

    private fun writeAtomicNoFollow(target: File, bytes: ByteArray): Boolean =
        AtomicJsonFileStore.writeAtomicBytes(target, bytes)

    private fun truncateUtf8Bounded(text: String, maxBytes: Int): String {
        val rawBytes = text.toByteArray(StandardCharsets.UTF_8)
        if (rawBytes.size <= maxBytes) return text
        var end = maxBytes
        while (end > 0 && (rawBytes[end].toInt() and 0xC0) == 0x80) end--
        return String(rawBytes, 0, end, StandardCharsets.UTF_8)
    }

    companion object {
        const val REPORT_FILENAME = "drivedeck-support-report.txt"
        private const val MAX_REPORT_BYTES = 16 * 1024
        private const val MAX_RAW_NOTES_CHARS = 2_048
    }
}
