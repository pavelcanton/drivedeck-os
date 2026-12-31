package tools.hulauncher.service

import android.content.Context
import android.os.Build
import java.util.Locale

/**
 * Narrow host port implemented by the Application container so Android services in
 * `tools.hulauncher.service` never import `tools.hulauncher.LacettiApp` or `tools.hulauncher.R`
 * (eliminating upward layer inversion).
 */
interface ServiceHost {
    val telemetryHub: TelemetryHub
    val navMediaHub: NavMediaHub
    val notifAppName: String
    val notifChannelName: String
    val notifGpsText: String
    val notifSmallIconRes: Int

    /** Called on GNSS/network fixes so app-level policies (e.g. weather refresh) stay out of TelemetryService. */
    fun onLocationFixedForPolicies(lat: Double, lon: Double, monotonicMs: Long)

    /**
     * Provider-, freshness-, and velocity-aware policy hook (BUG-006). Default delegates to the
     * 3-arg hook so existing test fakes stay source-compatible while [tools.hulauncher.LacettiApp]
     * restricts automatic Last-Parked Pin capture to live non-cached GPS fixes with valid speed/accuracy.
     */
    fun onLocationFixedForPolicies(
        lat: Double,
        lon: Double,
        monotonicMs: Long,
        isGpsProvider: Boolean,
        isCached: Boolean,
        hasSpeed: Boolean,
        accuracyMeters: Float
    ) = onLocationFixedForPolicies(lat, lon, monotonicMs)

    /** Flushes pending persisted telemetry/preferences within a bounded timeout on service/app teardown. */
    fun flushPersistedState(timeoutMs: Long = 1_000L) = Unit

    /** PII-free OBD connection diagnostic summary for `dumpsys activity service`. */
    fun obdDumpSummary(): String = "unavailable"

    companion object {
        internal const val MAX_AUTO_PARKED_PIN_ACCURACY_M = 50f

        internal fun from(context: Context): ServiceHost? =
            context.applicationContext as? ServiceHost

        /**
         * BUG-006: Automatic Last-Parked Pin capture requires a live (non-cached) GPS_PROVIDER fix
         * with authentic velocity (`hasSpeed == true`) and finite accuracy within [MAX_AUTO_PARKED_PIN_ACCURACY_M].
         */
        internal fun isEligibleForAutoParkedPin(
            isGpsProvider: Boolean,
            isCached: Boolean,
            hasSpeed: Boolean,
            accuracyMeters: Float
        ): Boolean = isGpsProvider &&
            !isCached &&
            hasSpeed &&
            accuracyMeters.isFinite() &&
            accuracyMeters in 0f..MAX_AUTO_PARKED_PIN_ACCURACY_M

        /**
         * BUG-014: On API 30+ (Android 11+), starting a `location` foreground service from a
         * background ACTION_SCREEN_ON broadcast requires either foreground activity state or
         * granted `ACCESS_BACKGROUND_LOCATION` to avoid SecurityException / FGS denial.
         */
        internal fun canStartLocationFgsFromWake(
            sdkInt: Int,
            hasBackgroundLocation: Boolean,
            isAppInForeground: Boolean = false
        ): Boolean = sdkInt < Build.VERSION_CODES.R || isAppInForeground || hasBackgroundLocation
    }
}

/**
 * Pure JVM-testable, PII-redacted diagnostic snapshot formatted by [TelemetryService.dump]
 * for `adb shell dumpsys activity service tools.hulauncher/.service.TelemetryService`.
 */
internal data class TelemetryDumpSnapshot(
    val isRunning: Boolean,
    val isListeningAny: Boolean,
    val isListeningWithFine: Boolean,
    val isGnssRegistered: Boolean,
    val destroyed: Boolean,
    val hasWorkerThread: Boolean,
    val uptimeMs: Long,
    val state: TelemetryState?,
    val obdSummary: String
)

internal fun formatTelemetryServiceDump(snapshot: TelemetryDumpSnapshot): String {
    val s = snapshot.state
    val safeUptime = snapshot.uptimeMs.coerceAtLeast(0L)
    val safeObd = snapshot.obdSummary.replace('\n', ' ').replace('\r', ' ').trim().ifEmpty { "unknown" }.take(160)
    return buildString(256) {
        appendLine("DriveDeck TelemetryService:")
        appendLine(
            "  lifecycle: running=${snapshot.isRunning} listeningAny=${snapshot.isListeningAny} " +
                "fine=${snapshot.isListeningWithFine} gnss=${snapshot.isGnssRegistered} " +
                "destroyed=${snapshot.destroyed} worker=${snapshot.hasWorkerThread} uptimeMs=$safeUptime"
        )
        if (s != null) {
            val speedStr = if (s.speedKmh.isFinite()) String.format(Locale.US, "%.1f", s.speedKmh) else "n/a"
            val accStr = if (s.accuracyMeters.isFinite()) String.format(Locale.US, "%.1f", s.accuracyMeters) else "inf"
            val canStr = s.canHeadlightsOn?.toString() ?: "unknown"
            appendLine(
                "  fix: hasFix=${s.hasFix} sats=${s.satellitesUsed}/${s.satellitesVisible} " +
                    "speedKmh=$speedStr accM=$accStr autoZoom=${s.autoZoom} " +
                    "manualZoomLock=${s.manualZoomLocked} leg=${s.activeTripLeg} canHeadlights=$canStr"
            )
            appendLine("  coords: redacted")
        } else {
            appendLine("  fix: unavailable (host/hub not attached)")
        }
        append("  obd: ").append(safeObd)
    }
}
