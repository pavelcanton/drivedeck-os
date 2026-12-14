package tools.hulauncher.service

import android.content.Context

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

    /** Flushes pending persisted telemetry/preferences within a bounded timeout on service/app teardown. */
    fun flushPersistedState(timeoutMs: Long = 1_000L) = Unit

    companion object {
        internal fun from(context: Context): ServiceHost? =
            context.applicationContext as? ServiceHost
    }
}
