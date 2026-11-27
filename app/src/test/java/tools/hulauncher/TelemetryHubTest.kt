package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.service.TelemetryHub
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @Test
    fun invalidCoordinatesAreIgnoredWithoutCorruptingState() {
        val hub = TelemetryHub(initialLat = 55.354968, initialLon = 86.087314)
        val invalidCoords = listOf(
            85.06 to 86.0,
            -85.06 to 86.0,
            55.0 to 180.01,
            55.0 to -180.01,
            Double.NaN to 86.0,
            55.0 to Double.POSITIVE_INFINITY
        )
        for ((idx, pair) in invalidCoords.withIndex()) {
            hub.onLocationUpdate(
                lat = pair.first,
                lon = pair.second,
                speedMetersPerSec = 20f,
                hasSpeed = true,
                bearingDegRaw = 45f,
                hasBearing = true,
                accuracyMeters = 5f,
                monotonicMs = 1_000L + idx * 1_000L,
                epochMs = 1_700_000_000_000L + idx * 1_000L
            )
        }
        assertEquals(55.354968, hub.state.value.lat, 1e-6)
        assertEquals(86.087314, hub.state.value.lon, 1e-6)
        assertFalse(hub.state.value.hasFix)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
    }

    @Test
    fun speedSanitizationHandlesNoSpeedNegativeNanAndMaxCap() {
        val hub = TelemetryHub()
        hub.onLocationUpdate(55.35, 86.08, speedMetersPerSec = 25f, hasSpeed = false, bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 5f, monotonicMs = 1_000L, epochMs = 1_000L)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)

        hub.onLocationUpdate(55.35, 86.08, speedMetersPerSec = -5f, hasSpeed = true, bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 5f, monotonicMs = 2_000L, epochMs = 2_000L)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)

        hub.onLocationUpdate(55.35, 86.08, speedMetersPerSec = Float.NaN, hasSpeed = true, bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 5f, monotonicMs = 3_000L, epochMs = 3_000L)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)

        hub.onLocationUpdate(55.35, 86.08, speedMetersPerSec = 100f, hasSpeed = true, bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 5f, monotonicMs = 4_000L, epochMs = 4_000L)
        assertEquals("Speed > 320 km/h must clamp to 320.0", 320.0, hub.state.value.speedKmh, 1e-6)
    }

    @Test
    fun gnssUpdateClampsNegativesAndDeduplicatesAndCanHeadlightsToggles() {
        val hub = TelemetryHub()
        hub.onGnssUpdate(visible = -5, used = -2)
        assertEquals(0, hub.state.value.satellitesVisible)
        assertEquals(0, hub.state.value.satellitesUsed)

        hub.onGnssUpdate(visible = 14, used = 9)
        assertEquals(14, hub.state.value.satellitesVisible)
        assertEquals(9, hub.state.value.satellitesUsed)
        // Idempotent duplicate update keeps state identical
        hub.onGnssUpdate(visible = 14, used = 9)
        assertEquals(14, hub.state.value.satellitesVisible)
        assertEquals(9, hub.state.value.satellitesUsed)

        assertNull(hub.state.value.canHeadlightsOn)
        hub.onCanHeadlightsChanged(true)
        assertEquals(true, hub.state.value.canHeadlightsOn)
        hub.onCanHeadlightsChanged(false)
        assertEquals(false, hub.state.value.canHeadlightsOn)
        hub.onCanHeadlightsChanged(null)
        assertNull(hub.state.value.canHeadlightsOn)
    }

    @Test
    fun syncLifetimeCountersHandlesCleanNoOpPartialRestoreNanAndPersistEpochRace() {
        val persisted = Collections.synchronizedList(mutableListOf<Pair<Double, Long>>())
        val firstPersistEntered = CountDownLatch(1)
        val releaseFirstPersist = CountDownLatch(1)
        var blockOnRestore10 = false

        val hub = TelemetryHub(
            initialLifetimeGpsKm = 100.0,
            initialLifetimeEngineSec = 500L,
            onPersistLifetimeCounters = { km, sec ->
                if (blockOnRestore10 && km == 10.0) {
                    blockOnRestore10 = false
                    firstPersistEntered.countDown()
                    releaseFirstPersist.await(5, TimeUnit.SECONDS)
                }
                persisted += km to sec
            }
        )

        // 1. Clean flush with zero dirty delta is a strict no-op
        hub.syncLifetimeCounters()
        assertTrue(persisted.isEmpty())

        // 2. Partial restore updates only specified counter; NaN restore preserves existing km
        hub.syncLifetimeCounters(restoreGpsKm = 250.0)
        assertEquals(250.0, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(500L, hub.state.value.lifetimeEngineSec)

        hub.syncLifetimeCounters(restoreEngineSec = 7200L)
        assertEquals(250.0, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(7200L, hub.state.value.lifetimeEngineSec)

        hub.syncLifetimeCounters(restoreGpsKm = Double.NaN)
        assertEquals("NaN restore must preserve existing lifetimeGpsKm", 250.0, hub.state.value.lifetimeGpsKm, 1e-6)

        // 3. Concurrent persistEpoch race: stale GPS tick queued behind persistLock must NEVER overwrite newer backup restore
        persisted.clear()
        blockOnRestore10 = true
        val t0 = Thread { hub.syncLifetimeCounters(restoreGpsKm = 10.0, restoreEngineSec = 100L) }
        t0.start()
        assertTrue(firstPersistEntered.await(5, TimeUnit.SECONDS))

        val t1 = Thread {
            hub.onLocationUpdate(55.3500, 86.0873, 20f, true, 0f, true, 5f, 10_000L, 10_000L)
            // ~0.78 km north over 40s (> LIFETIME_PERSIST_KM_STEP = 0.5 km) -> captures old persistEpoch and queues on persistLock
            hub.onLocationUpdate(55.3570, 86.0873, 20f, true, 0f, true, 5f, 50_000L, 50_000L)
        }
        t1.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (hub.state.value.lifetimeGpsKm < 10.5 && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertTrue(hub.state.value.lifetimeGpsKm > 10.5)

        val t2 = Thread { hub.syncLifetimeCounters(restoreGpsKm = 9_999.0, restoreEngineSec = 5_000L) }
        t2.start()
        val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (hub.state.value.lifetimeGpsKm != 9_999.0 && System.nanoTime() < deadline2) {
            Thread.sleep(5)
        }
        assertEquals(9_999.0, hub.state.value.lifetimeGpsKm, 1e-6)

        releaseFirstPersist.countDown()
        t0.join(5_000)
        t1.join(5_000)
        t2.join(5_000)

        assertEquals(2, persisted.size)
        assertEquals(10.0, persisted[0].first, 1e-6)
        assertEquals(9_999.0, persisted[1].first, 1e-6)
        assertEquals(5_000L, persisted[1].second)
    }

    @Test
    fun throwingEngineRunningProviderDegradesSafelyToCountingRuntime() {
        val hub = TelemetryHub(
            initialLifetimeEngineSec = 50L,
            engineRunningProvider = { throw IllegalStateException("obd error") }
        )
        hub.checkSignalFreshness(monotonicMs = 10_000L)
        hub.checkSignalFreshness(monotonicMs = 20_000L)
        assertEquals(60L, hub.state.value.lifetimeEngineSec)
    }

    @Test
    fun subSecondRuntimeRemainderAccumulatesCleanlyAcrossHalfSecondTicks() {
        val hub = TelemetryHub(initialLifetimeEngineSec = 0L)
        hub.checkSignalFreshness(monotonicMs = 1_000L)
        hub.checkSignalFreshness(monotonicMs = 1_500L)
        assertEquals(0L, hub.state.value.lifetimeEngineSec)
        hub.checkSignalFreshness(monotonicMs = 2_000L)
        assertEquals(1L, hub.state.value.lifetimeEngineSec)
        hub.checkSignalFreshness(monotonicMs = 2_400L)
        assertEquals(1L, hub.state.value.lifetimeEngineSec)
        hub.checkSignalFreshness(monotonicMs = 3_000L)
        assertEquals(2L, hub.state.value.lifetimeEngineSec)
    }

    @Test
    fun checkSignalFreshnessExact12000Vs12001MsBoundaryAndGpsSpeedStaleWithFreshNetwork() {
        val hub = TelemetryHub()
        hub.onLocationUpdate(55.35, 86.08, speedMetersPerSec = 20f, hasSpeed = true, bearingDegRaw = 0f, hasBearing = true, accuracyMeters = 5f, monotonicMs = 10_000L, epochMs = 10_000L, isGpsProvider = true)
        assertEquals(72.0, hub.state.value.speedKmh, 0.1)

        // Exact 12_000ms elapsed is NOT stale (> SIGNAL_LOSS_TIMEOUT_MS required)
        hub.checkSignalFreshness(monotonicMs = 22_000L)
        assertTrue(hub.state.value.hasFix)
        assertEquals(72.0, hub.state.value.speedKmh, 0.1)

        // Fresh cached network fix keeps lastLiveFixMonoMs fresh while GPS ages past 12_000ms -> gpsSpeedStale zeroes speed but keeps hasFix=true
        hub.onLocationUpdate(55.351, 86.081, speedMetersPerSec = 0f, hasSpeed = false, bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 50f, monotonicMs = 20_000L, epochMs = 20_000L, isGpsProvider = false, isCached = true, isCachedFresh = true)
        hub.checkSignalFreshness(monotonicMs = 22_001L)
        assertTrue("Fresh network fix must keep hasFix=true", hub.state.value.hasFix)
        assertEquals("Stale GPS speed (>12_000ms) must zero speedKmh even with fresh network fix", 0.0, hub.state.value.speedKmh, 1e-6)

        // 12_001ms after network fix -> full stale clears hasFix
        hub.checkSignalFreshness(monotonicMs = 32_001L)
        assertFalse(hub.state.value.hasFix)
    }
}
