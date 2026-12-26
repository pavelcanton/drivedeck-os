package tools.hulauncher.service

import android.content.Context
import android.os.Build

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
