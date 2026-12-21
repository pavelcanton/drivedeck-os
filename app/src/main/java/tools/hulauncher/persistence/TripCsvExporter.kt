package tools.hulauncher.persistence

import androidx.compose.runtime.Immutable
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.TripHistoryEntry
import tools.hulauncher.automotive.TripHistoryLedger
import tools.hulauncher.data.AtomicJsonFileStore
import java.io.File
import java.nio.charset.StandardCharsets

@Immutable
data class TripCsvExportResult(
    val success: Boolean,
    val file: File?,
    val isExternalSd: Boolean,
    val summaryRu: String
)

/**
 * Atomic, NOFOLLOW RFC-4180 UTF-8 (no BOM) formula-safe CSV exporter for trips and fuel fill-ups
 * writing to `/sdcard/hulauncher/diag/drivedeck-trips-fuel.csv` with internal app-dir fallback.
 */
class TripCsvExporter(
    private val candidateFilesProvider: () -> List<Pair<File, Boolean>>
) {
    private val ioLock = Any()

    fun exportCsv(
        trips: List<TripHistoryEntry>,
        fillups: List<FuelFillupRecord>
    ): TripCsvExportResult = synchronized(ioLock) {
        val csv = TripHistoryLedger.encodeTripsAndFillupsCsv(trips, fillups, TripHistoryLedger.MAX_CSV_BYTES)
        val bytes = csv.toByteArray(StandardCharsets.UTF_8)
        val candidates = try {
            candidateFilesProvider()
        } catch (_: Exception) {
            return TripCsvExportResult(
                success = false,
                file = null,
                isExternalSd = false,
                summaryRu = "Не удалось экспортировать CSV поездок"
            )
        }
        for ((target, isSd) in candidates) {
            val wrote = try {
                AtomicJsonFileStore.writeAtomicBytes(target, bytes)
            } catch (_: Exception) {
                false
            }
            if (wrote) {
                val loc = if (isSd) "/sdcard/hulauncher/diag" else "память приложения"
                return TripCsvExportResult(
                    success = true,
                    file = target,
                    isExternalSd = isSd,
                    summaryRu = "CSV сохранён ($loc/$CSV_FILENAME)"
                )
            }
        }
        TripCsvExportResult(
            success = false,
            file = null,
            isExternalSd = false,
            summaryRu = "Не удалось экспортировать CSV поездок"
        )
    }

    companion object {
        const val CSV_FILENAME = "drivedeck-trips-fuel.csv"
    }
}
