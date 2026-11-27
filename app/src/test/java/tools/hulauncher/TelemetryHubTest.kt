package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.service.TelemetryHub

class TelemetryHubTest {
    @Test
    fun networkProviderDoesNotOverrideFreshGpsSpeedOrTriggerFalseBrakeUnlock() {
        val persisted = mutableListOf<Pair<Double, Double>>()
        val hub = TelemetryHub(
            initialLat = 55.354968,
            initialLon = 86.087314,
            onPersistLocation = { lat, lon -> persisted.add(lat to lon) }
        )

        // Active highway GPS fix at 95 km/h (26.389 m/s)
        hub.onLocationUpdate(
            lat = 55.3600,
            lon = 86.1000,
            speedMetersPerSec = 26.389f,
            hasSpeed = true,
            bearingDegRaw = 90f,
            hasBearing = true,
            accuracyMeters = 5f,
            monotonicMs = 10_000L,
            epochMs = 1_700_000_010_000L,
            isGpsProvider = true
        )
        assertEquals(95.0, hub.state.value.speedKmh, 0.2)
        assertTrue(hub.state.value.hasFix)

        // Driver locks manual zoom to z13
        hub.onManualZoom(13, monotonicMs = 11_000L)
        assertTrue(hub.state.value.manualZoomLocked)
        assertEquals(13, hub.state.value.autoZoom)

        // 3 seconds later, NETWORK_PROVIDER emits speed=0 at slightly different cell-tower coords
        hub.onLocationUpdate(
            lat = 55.3900,
            lon = 86.1500,
            speedMetersPerSec = 0f,
            hasSpeed = false,
            bearingDegRaw = 0f,
            hasBearing = false,
            accuracyMeters = 350f,
            monotonicMs = 14_000L,
            epochMs = 1_700_000_014_000L,
            isGpsProvider = false
        )

        // Fresh GPS (< 15s) MUST win: speed stays ~95 km/h, coords stay GPS, manual zoom stays locked!
        val afterNet = hub.state.value
        assertEquals(95.0, afterNet.speedKmh, 0.2)
        assertEquals(55.3600, afterNet.lat, 1e-6)
        assertEquals(86.1000, afterNet.lon, 1e-6)
        assertTrue("NETWORK_PROVIDER must not trigger false emergency-brake unlock", afterNet.manualZoomLocked)
        assertEquals(13, afterNet.autoZoom)

        // After > 15s without GPS, NETWORK_PROVIDER updates coarse coords and zeroes stale GPS speed
        // without triggering false emergency-brake unlock or corrupting trip distance
        hub.onLocationUpdate(
            lat = 55.3950,
            lon = 86.1600,
            speedMetersPerSec = 0f,
            hasSpeed = false,
            bearingDegRaw = 0f,
            hasBearing = false,
            accuracyMeters = 120f,
            monotonicMs = 26_000L,
            epochMs = 1_700_000_026_000L,
            isGpsProvider = false
        )
        assertEquals(55.3950, hub.state.value.lat, 1e-6)
        assertEquals(86.1600, hub.state.value.lon, 1e-6)
        assertEquals("Stale GPS speed must be zeroed when falling back to NETWORK_PROVIDER", 0.0, hub.state.value.speedKmh, 1e-6)
        assertTrue("Network fallback must not trigger false emergency-brake unlock", hub.state.value.manualZoomLocked)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-6)
        assertTrue(persisted.isNotEmpty())
    }

    @Test
    fun staleCachedFixSeedsCoordsWithoutMarkingHasFixTrue() {
        val hub = TelemetryHub()

        // Stale cached fix (e.g. yesterday's parking position)
        hub.onLocationUpdate(
            lat = 55.0302,
            lon = 82.9204,
            speedMetersPerSec = 15f,
            hasSpeed = true,
            bearingDegRaw = 180f,
            hasBearing = true,
            accuracyMeters = 12f,
            monotonicMs = 1_000L,
            epochMs = 1_700_000_001_000L,
            isGpsProvider = true,
            isCached = true,
            isCachedFresh = false
        )

        val state = hub.state.value
        assertEquals(55.0302, state.lat, 1e-6)
        assertEquals(82.9204, state.lon, 1e-6)
        assertFalse("Stale cached fix must NOT set hasFix=true", state.hasFix)
        assertEquals(0.0, state.speedKmh, 1e-6)
        assertEquals(0.0, state.trip.distanceKm, 1e-6)

        // Fresh cached fix (<= 60s) may mark hasFix=true without corrupting speed/trip
        hub.onLocationUpdate(
            lat = 55.3549,
            lon = 86.0873,
            speedMetersPerSec = 10f,
            hasSpeed = true,
            bearingDegRaw = 45f,
            hasBearing = true,
            accuracyMeters = 8f,
            monotonicMs = 2_000L,
            epochMs = 1_700_000_002_000L,
            isGpsProvider = true,
            isCached = true,
            isCachedFresh = true
        )
        assertTrue(hub.state.value.hasFix)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-6)
    }

    @Test
    fun signalLossTimeoutZeroesSpeedAndClearsHasFix() {
        val hub = TelemetryHub()
        hub.onLocationUpdate(
            lat = 55.354968,
            lon = 86.087314,
            speedMetersPerSec = 20f, // 72 km/h
            hasSpeed = true,
            bearingDegRaw = 0f,
            hasBearing = true,
            accuracyMeters = 6f,
            monotonicMs = 5_000L,
            epochMs = 1_700_000_005_000L,
            isGpsProvider = true
        )
        assertTrue(hub.state.value.hasFix)
        assertEquals(72.0, hub.state.value.speedKmh, 0.1)

        // 10s later (within 12s timeout): still active
        hub.checkSignalFreshness(monotonicMs = 15_000L)
        assertTrue(hub.state.value.hasFix)
        assertEquals(72.0, hub.state.value.speedKmh, 0.1)

        // 13s after last fix (> 12s SIGNAL_LOSS_TIMEOUT_MS): zero speed & clear hasFix
        hub.checkSignalFreshness(monotonicMs = 18_001L)
        assertFalse("Signal loss > 12s must clear hasFix", hub.state.value.hasFix)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
    }

    @Test
    fun gpsSpeedZeroedWhenNetworkProviderTakesOverAfterGpsLoss() {
        val hub = TelemetryHub()
        // Highway GPS fix at 108 km/h (30 m/s)
        hub.onLocationUpdate(
            lat = 55.354968,
            lon = 86.087314,
            speedMetersPerSec = 30f,
            hasSpeed = true,
            bearingDegRaw = 90f,
            hasBearing = true,
            accuracyMeters = 5f,
            monotonicMs = 10_000L,
            epochMs = 1_700_000_010_000L,
            isGpsProvider = true
        )
        assertEquals(108.0, hub.state.value.speedKmh, 0.2)

        // GPS disappears; cell-tower NETWORK_PROVIDER fires at 26s (after 15s precedence window)
        // and continues firing at 35s (within 12s live-fix window)
        hub.onLocationUpdate(
            lat = 55.360000,
            lon = 86.090000,
            speedMetersPerSec = 0f,
            hasSpeed = false,
            bearingDegRaw = 0f,
            hasBearing = false,
            accuracyMeters = 200f,
            monotonicMs = 26_000L,
            epochMs = 1_700_000_026_000L,
            isGpsProvider = false
        )
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)

        // Watchdog at 34s keeps speed at 0.0 even while network fix is < 12s old
        hub.checkSignalFreshness(monotonicMs = 34_000L)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        assertTrue(hub.state.value.hasFix)
    }

    @Test
    fun backwardMonotonicGpsFixDoesNotShiftSignalLossBaselineBackward() {
        val hub = TelemetryHub()
        hub.onLocationUpdate(
            lat = 55.3600, lon = 86.1000, speedMetersPerSec = 20f, hasSpeed = true,
            bearingDegRaw = 90f, hasBearing = true, accuracyMeters = 5f,
            monotonicMs = 50_000L, epochMs = 1_700_000_050_000L, isGpsProvider = true
        )
        assertTrue(hub.state.value.hasFix)
        assertEquals(72.0, hub.state.value.speedKmh, 0.1)

        // Out-of-order delayed fix with older monotonicMs (30s < 50s) must be ignored
        hub.onLocationUpdate(
            lat = 55.3000, lon = 86.0000, speedMetersPerSec = 0f, hasSpeed = true,
            bearingDegRaw = 0f, hasBearing = true, accuracyMeters = 5f,
            monotonicMs = 30_000L, epochMs = 1_700_000_030_000L, isGpsProvider = true
        )
        // Freshness check at 55s is only 5s after the real 50s fix (NOT 25s after stale 30s fix!)
        hub.checkSignalFreshness(monotonicMs = 55_000L)
        assertTrue("Out-of-order older fix must not cause false GPS signal loss", hub.state.value.hasFix)
        assertEquals(72.0, hub.state.value.speedKmh, 0.1)
        assertEquals(55.3600, hub.state.value.lat, 1e-6)
    }

    @Test
    fun tunnelLossDecaysAutoZoomAfterHysteresisAndExpiresManualZoomLock() {
        val persisted = mutableListOf<Pair<Double, Double>>()
        val hub = TelemetryHub(
            initialLat = 55.354968,
            initialLon = 86.087314,
            onPersistLocation = { lat, lon -> persisted.add(lat to lon) }
        )

        // 1. Settle highway zoom to z14 at 95 km/h (26.4 m/s) over 4s (> 3.5s hysteresis)
        hub.onLocationUpdate(
            lat = 55.3550, lon = 86.0874, speedMetersPerSec = 26.4f, hasSpeed = true,
            bearingDegRaw = 90f, hasBearing = true, accuracyMeters = 5f,
            monotonicMs = 1_000L, epochMs = 1_700_000_001_000L, isGpsProvider = true
        )
        hub.onLocationUpdate(
            lat = 55.3551, lon = 86.0875, speedMetersPerSec = 26.4f, hasSpeed = true,
            bearingDegRaw = 90f, hasBearing = true, accuracyMeters = 5f,
            monotonicMs = 5_000L, epochMs = 1_700_000_005_000L, isGpsProvider = true
        )
        assertEquals(14, hub.state.value.autoZoom)
        assertTrue("Stationary/tiny displacement < ~50m must not write flash", persisted.isEmpty())

        // 2. Enter tunnel (no fixes for > 12s): tick #1 clears fix & starts 3.5s hysteresis toward z17
        hub.checkSignalFreshness(monotonicMs = 18_000L)
        assertFalse(hub.state.value.hasFix)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        assertEquals(14, hub.state.value.autoZoom)

        // Tick #2 (+4s later while still stale & hasFix==false) MUST complete hysteresis to z17
        hub.checkSignalFreshness(monotonicMs = 22_000L)
        assertFalse(hub.state.value.hasFix)
        assertEquals("Tunnel signal loss must continue driving SpeedAdaptiveZoom to z17", 17, hub.state.value.autoZoom)

        // 3. Manual zoom lock expires cleanly via checkSignalFreshness after 20s cooldown
        hub.onManualZoom(13, monotonicMs = 25_000L)
        assertTrue(hub.state.value.manualZoomLocked)
        assertEquals(13, hub.state.value.autoZoom)

        hub.checkSignalFreshness(monotonicMs = 46_000L)
        assertFalse("Expired manual zoom lock must clear manualZoomLocked", hub.state.value.manualZoomLocked)
    }

    @Test
    fun networkFallbackDecaysAutoZoomAndFreshnessRefreshesTripDuration() {
        val hub = TelemetryHub()

        // 1. Highway GPS fixes establish z14 and start the trip
        hub.onLocationUpdate(
            lat = 55.3550, lon = 86.0874, speedMetersPerSec = 26.4f, hasSpeed = true,
            bearingDegRaw = 90f, hasBearing = true, accuracyMeters = 5f,
            monotonicMs = 1_000L, epochMs = 1_700_000_001_000L, isGpsProvider = true
        )
        hub.onLocationUpdate(
            lat = 55.3560, lon = 86.0874, speedMetersPerSec = 26.4f, hasSpeed = true,
            bearingDegRaw = 0f, hasBearing = true, accuracyMeters = 5f,
            monotonicMs = 5_000L, epochMs = 1_700_000_005_000L, isGpsProvider = true
        )
        assertEquals(14, hub.state.value.autoZoom)
        assertTrue(hub.state.value.trip.distanceKm > 0.05)

        // 2. GPS drops (>15s), NETWORK_PROVIDER arrives at 21s and again at 25s -> autoZoom decays back to z17
        hub.onLocationUpdate(
            lat = 55.3565, lon = 86.0878, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 150f,
            monotonicMs = 21_000L, epochMs = 1_700_000_021_000L, isGpsProvider = false
        )
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        assertEquals(14, hub.state.value.autoZoom)

        hub.onLocationUpdate(
            lat = 55.3566, lon = 86.0879, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 150f,
            monotonicMs = 25_000L, epochMs = 1_700_000_025_000L, isGpsProvider = false
        )
        assertEquals("NETWORK_PROVIDER fallback must decay autoZoom to z17 after 3.5s hysteresis", 17, hub.state.value.autoZoom)

        // 3. While stopped/idle, checkSignalFreshness keeps trip elapsed time advancing smoothly
        val elapsedBefore = hub.state.value.trip.elapsedMs
        hub.checkSignalFreshness(monotonicMs = 45_000L)
        assertTrue(
            "Trip elapsed time must advance during checkSignalFreshness when trip has started",
            hub.state.value.trip.elapsedMs > elapsedBefore
        )
    }
}
