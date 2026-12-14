package tools.hulauncher.persistence

import android.content.Context
import android.os.Environment
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tools.hulauncher.domain.GeoCoordBounds
import java.io.File
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class CockpitNotice(
    val id: Long,
    val messageRu: String,
    val isError: Boolean = false
)

/**
 * Cohesive runtime facade owning Tier-2 persistence & cockpit subsystems:
 * [AudioVolumeController], [TripHistoryStore], [BackupRotationManager], [SupportReportExporter],
 * auto-expiring [CockpitNotice] feedback pill, and automatic Last-Parked GPS pin capture.
 */
class DriveDeckTier2Runtime internal constructor(
    val audioVolume: AudioVolumeController,
    val tripHistory: TripHistoryStore,
    val backupManager: BackupRotationManager,
    val supportExporter: SupportReportExporter,
    private val scope: CoroutineScope
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        initialColdBootCapPct: Int = 0
    ) : this(
        audioVolume = AudioVolumeController(context, initialColdBootCapPct),
        tripHistory = TripHistoryStore(context.applicationContext.filesDir, scope),
        backupManager = BackupRotationManager(),
        supportExporter = SupportReportExporter {
            buildSupportReportCandidates(context.applicationContext.filesDir)
        },
        scope = scope
    )

    private val noticeLock = Any()
    private val noticeSeq = AtomicLong(0L)
    private var noticeClearJob: Job? = null
    private val _notice = MutableStateFlow<CockpitNotice?>(null)
    val notice: StateFlow<CockpitNotice?> = _notice.asStateFlow()

    private val parkedLock = Any()
    private var wasDriving = false

    fun postNotice(messageRu: String, isError: Boolean = false, durationMs: Long = DEFAULT_NOTICE_DURATION_MS) {
        val clean = messageRu.trim().take(120)
        if (clean.isEmpty()) return
        val id = noticeSeq.incrementAndGet()
        synchronized(noticeLock) {
            noticeClearJob?.cancel()
            _notice.value = CockpitNotice(id = id, messageRu = clean, isError = isError)
            noticeClearJob = scope.launch {
                delay(durationMs.coerceIn(1_000L, 10_000L))
                synchronized(noticeLock) {
                    if (_notice.value?.id == id) _notice.value = null
                }
            }
        }
    }

    fun clearNotice() {
        synchronized(noticeLock) {
            noticeClearJob?.cancel()
            noticeClearJob = null
            _notice.value = null
        }
    }

    /**
     * Automatically drops a Last-Parked GPS pin when the vehicle comes to a stop (`<= 1.5 km/h`)
     * after driving (`>= 15 km/h`) with a valid Mercator coordinate.
     */
    fun onTelemetrySample(lat: Double, lon: Double, speedKmh: Double, hasFix: Boolean, epochMs: Long): Boolean {
        if (!hasFix || !speedKmh.isFinite() || !GeoCoordBounds.isValidMercatorCoord(lat, lon)) return false
        val shouldRecord = synchronized(parkedLock) {
            when {
                speedKmh >= DRIVING_THRESHOLD_KMH -> {
                    wasDriving = true
                    false
                }
                wasDriving && speedKmh <= PARKED_THRESHOLD_KMH -> {
                    wasDriving = false
                    true
                }
                else -> false
            }
        }
        return if (shouldRecord) {
            tripHistory.recordParkedPin(lat = lat, lon = lon, parkedAtEpochMs = epochMs)
        } else {
            false
        }
    }

    companion object {
        const val DEFAULT_NOTICE_DURATION_MS = 3_500L
        private const val DRIVING_THRESHOLD_KMH = 15.0
        private const val PARKED_THRESHOLD_KMH = 1.5

        @Suppress("DEPRECATION")
        private fun buildSupportReportCandidates(filesDir: File): List<Pair<File, Boolean>> = buildList {
            runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { sd ->
                add(File(File(File(sd, "hulauncher"), "diag"), SupportReportExporter.REPORT_FILENAME) to true)
            }
            add(File(File(filesDir, "diag"), SupportReportExporter.REPORT_FILENAME) to false)
        }
    }
}
