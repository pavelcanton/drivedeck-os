package tools.hulauncher.service

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.domain.MaintenanceConfig
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class TelemetryHubAndServiceInteractionsTest {

    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
    }

    private class FakeServiceHostContext(
        override val telemetryHub: TelemetryHub = TelemetryHub(),
        override val navMediaHub: NavMediaHub = NavMediaHub(),
        override val notifAppName: String = "DriveDeck OS",
        override val notifChannelName: String = "GPS",
        override val notifGpsText: String = "Active",
        override val notifSmallIconRes: Int = 1
    ) : ContextWrapper(null), ServiceHost {
        override fun getApplicationContext(): Context = this
        override fun onLocationFixedForPolicies(lat: Double, lon: Double, monotonicMs: Long) = Unit
    }

    private class PlainNonHostContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private class DelegatingChildContext(private val appCtx: Context) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = appCtx
    }

    // =========================================================================
    // Group 1: TelemetryHub.onLocationUpdate + [MEDIUM-1] aged cached fix (5 tests)
    // =========================================================================

    @Test
    fun onLocationUpdateNominalGpsFixUpdatesCoordinatesSpeedBearingZoomAndTrip() {
        val persistedLocations = mutableListOf<Pair<Double, Double>>()
        val hub = TelemetryHub(
            initialLat = KEM_LAT,
            initialLon = KEM_LON,
            onPersistLocation = { lat, lon -> persistedLocations += lat to lon }
        )

        hub.onLocationUpdate(
            lat = 55.3560,
            lon = 86.0885,
            speedMetersPerSec = 20.0f, // 72 km/h
            hasSpeed = true,
            bearingDegRaw = 90f,
            hasBearing = true,
            accuracyMeters = 6f,
            monotonicMs = 10_000L,
            epochMs = 1_700_000_010_000L,
            isGpsProvider = true
        )

        val st = hub.state.value
        assertEquals(55.3560, st.lat, 1e-6)
        assertEquals(86.0885, st.lon, 1e-6)
        assertEquals(72.0, st.speedKmh, 0.1)
        assertEquals(90.0, st.bearingDeg, 0.1)
        assertEquals(90.0, st.continuousBearingDeg, 0.1)
        assertEquals(6f, st.accuracyMeters, 1e-4f)
        assertTrue(st.hasFix)
        assertEquals(1_700_000_010_000L, st.lastFixEpochMs)
        assertEquals(listOf(55.3560 to 86.0885), persistedLocations)
    }

    @Test
    fun onLocationUpdateGpsVsNetworkPrecedenceExact15000MsBoundary() {
        val hub = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)
        hub.onLocationUpdate(55.3600, 86.0900, 25f, true, 45f, true, 5f, 10_000L, 1_700_000_010_000L, isGpsProvider = true)
        hub.onManualZoom(13, monotonicMs = 11_000L)

        // At 14,999ms (< GPS_PRECEDENCE_WINDOW_MS), NETWORK_PROVIDER must be ignored
        hub.onLocationUpdate(
            lat = 55.3800, lon = 86.1200, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 150f,
            monotonicMs = 10_000L + TelemetryHub.GPS_PRECEDENCE_WINDOW_MS - 1L,
            epochMs = 1_700_000_024_999L, isGpsProvider = false
        )
        assertEquals(55.3600, hub.state.value.lat, 1e-6)
        assertEquals(90.0, hub.state.value.speedKmh, 0.1)

        // At exact 15,000ms, NETWORK_PROVIDER takes over coords, zeroes speed, keeps manualZoomLocked
        hub.onLocationUpdate(
            lat = 55.3800, lon = 86.1200, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 150f,
            monotonicMs = 10_000L + TelemetryHub.GPS_PRECEDENCE_WINDOW_MS,
            epochMs = 1_700_000_025_000L, isGpsProvider = false
        )
        assertEquals(55.3800, hub.state.value.lat, 1e-6)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        assertTrue(hub.state.value.hasFix)
        assertTrue(hub.state.value.manualZoomLocked)
    }

    @Test
    fun onLocationUpdateAgedCachedFixTrueTimestampMedium1Regression() {
        // [MEDIUM-1]: TelemetryService passes a cached fix's true historical monotonicMs (not nowMs).
        // A 50s-old cached GPS fix (fixMono = 50_000L when now = 100_000L) must NOT hold
        // GPS_PRECEDENCE_WINDOW_MS for 15s from now or keep hasFix alive 12s past now (72s total)!
        val nowMs = 100_000L
        val agedFixMonoMs = nowMs - 50_000L
        val hubForNet = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)
        hubForNet.onLocationUpdate(
            lat = 55.3600, lon = 86.0900, speedMetersPerSec = 10f, hasSpeed = true,
            bearingDegRaw = 0f, hasBearing = true, accuracyMeters = 10f,
            monotonicMs = agedFixMonoMs, epochMs = 1_700_000_050_000L,
            isGpsProvider = true, isCached = true, isCachedFresh = true
        )
        // Live NETWORK_PROVIDER fix at nowMs has (nowMs - lastGpsFixMonoMs) = 50_000ms >= 15_000ms -> accepted immediately!
        hubForNet.onLocationUpdate(
            lat = 55.3750, lon = 86.1100, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 80f,
            monotonicMs = nowMs, epochMs = 1_700_000_100_000L,
            isGpsProvider = false
        )
        assertEquals("Aged cached GPS fix must NOT block live network fix", 55.3750, hubForNet.state.value.lat, 1e-6)

        // Freshness check at nowMs on the same 50s-old cached fix immediately drops hasFix (50s > 12s, never alive 72s!)
        val hubForFreshness = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)
        hubForFreshness.onLocationUpdate(
            lat = 55.3600, lon = 86.0900, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 10f,
            monotonicMs = agedFixMonoMs, epochMs = 1_700_000_050_000L,
            isGpsProvider = true, isCached = true, isCachedFresh = true
        )
        assertTrue(hubForFreshness.state.value.hasFix)
        hubForFreshness.checkSignalFreshness(monotonicMs = nowMs)
        assertFalse("50s-old cached fix must immediately fail 12s freshness at nowMs", hubForFreshness.state.value.hasFix)

        // Truly recent cached fix (5s old: fixMono = 95_000L) stays live at nowMs=100_000L and expires at 107_001L
        val hubRecent = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)
        hubRecent.onLocationUpdate(
            lat = 55.3600, lon = 86.0900, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 10f,
            monotonicMs = nowMs - 5_000L, epochMs = 1_700_000_095_000L,
            isGpsProvider = true, isCached = true, isCachedFresh = true
        )
        hubRecent.checkSignalFreshness(monotonicMs = nowMs)
        assertTrue(hubRecent.state.value.hasFix)
        hubRecent.checkSignalFreshness(monotonicMs = nowMs - 5_000L + TelemetryHub.SIGNAL_LOSS_TIMEOUT_MS + 1L)
        assertFalse(hubRecent.state.value.hasFix)

        // Stale cached fix (isCachedFresh = false) seeds coords only without hasFix or trip distortion
        val hubStale = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)
        hubStale.onLocationUpdate(
            lat = 55.0302, lon = 82.9204, speedMetersPerSec = 15f, hasSpeed = true,
            bearingDegRaw = 90f, hasBearing = true, accuracyMeters = 12f,
            monotonicMs = 1_000L, epochMs = 1_700_000_001_000L,
            isGpsProvider = true, isCached = true, isCachedFresh = false
        )
        assertEquals(55.0302, hubStale.state.value.lat, 1e-6)
        assertFalse(hubStale.state.value.hasFix)
        assertEquals(0.0, hubStale.state.value.trip.distanceKm, 1e-9)
    }

    @Test
    fun onLocationUpdateSanitizesHostileCoordinatesSpeedAccuracyAndBackwardTimestamps() {
        val hub = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)
        hub.onLocationUpdate(55.3550, 86.0875, 15f, true, 90f, true, 8f, 10_000L, 10_000L, isGpsProvider = true)

        // Invalid coordinates ignored completely
        for ((badLat, badLon) in listOf(
            Double.NaN to 86.0,
            55.0 to Double.POSITIVE_INFINITY,
            85.06 to 86.0,
            -85.06 to 86.0,
            55.0 to 180.1,
            55.0 to -180.1
        )) {
            hub.onLocationUpdate(badLat, badLon, 20f, true, 0f, true, 5f, 11_000L, 11_000L)
            assertEquals(55.3550, hub.state.value.lat, 1e-6)
            assertEquals(86.0875, hub.state.value.lon, 1e-6)
        }

        // Backward timestamp rejected without overwriting state
        hub.onLocationUpdate(55.4000, 86.2000, 20f, true, 0f, true, 5f, 9_999L, 9_999L)
        assertEquals(55.3550, hub.state.value.lat, 1e-6)

        // NaN / negative / hasSpeed=false speed -> 0.0; extreme speed -> 320.0; NaN accuracy preserves prior 8f
        hub.onLocationUpdate(55.3551, 86.0875, Float.NaN, true, 0f, false, Float.NaN, 12_000L, 12_000L)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        assertEquals(8f, hub.state.value.accuracyMeters, 1e-4f)

        hub.onLocationUpdate(55.3552, 86.0875, -10f, true, 0f, false, 7f, 13_000L, 13_000L)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)

        hub.onLocationUpdate(55.3553, 86.0875, 100f, true, 0f, false, 7f, 14_000L, 14_000L)
        assertEquals(320.0, hub.state.value.speedKmh, 1e-6)
    }

    @Test
    fun onLocationUpdateMultiFixDriveAccumulatesLifetimeAndTriggersPersist() {
        val persistedLocs = mutableListOf<Pair<Double, Double>>()
        val persistedCounters = mutableListOf<Pair<Double, Long>>()
        val hub = TelemetryHub(
            initialLat = KEM_LAT,
            initialLon = KEM_LON,
            initialLifetimeGpsKm = 100.0,
            initialLifetimeEngineSec = 1_000L,
            onPersistLocation = { lat, lon -> persistedLocs += lat to lon },
            onPersistLifetimeCounters = { km, sec -> persistedCounters += km to sec }
        )

        // 6 northward fixes spaced 10s apart (~111m per step -> ~555m total > 0.5 km LIFETIME_PERSIST_KM_STEP)
        for (step in 0..5) {
            val lat = 55.3550 + step * 0.0010
            val t = 10_000L + step * 10_000L
            hub.onLocationUpdate(lat, KEM_LON, 11.1f, true, 0f, true, 5f, t, t)
        }
        assertTrue("Expected > 0.5 km accumulated trip distance", hub.state.value.trip.distanceKm > 0.5)
        assertEquals(100.0 + hub.state.value.trip.distanceKm, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(1_050L, hub.state.value.lifetimeEngineSec)
        assertTrue("Expected location persist at least twice across 50s drive", persistedLocs.size >= 2)
        assertEquals("Expected 1 lifetime persist after crossing 0.5 km threshold", 1, persistedCounters.size)
    }

    // =========================================================================
    // Group 2: checkSignalFreshness & syncLifetimeCounters (5 tests)
    // =========================================================================

    @Test
    fun checkSignalFreshnessExact12000MsTimeoutAndZoomDecay() {
        val hub = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)
        // Settle highway zoom z14 at 108 km/h
        hub.onLocationUpdate(55.3550, 86.0874, 30f, true, 0f, true, 5f, 10_000L, 10_000L, isGpsProvider = true)
        hub.onLocationUpdate(55.3560, 86.0874, 30f, true, 0f, true, 5f, 14_000L, 14_000L, isGpsProvider = true)
        assertEquals(14, hub.state.value.autoZoom)

        // Exact 12,000ms boundary still fresh
        hub.checkSignalFreshness(14_000L + TelemetryHub.SIGNAL_LOSS_TIMEOUT_MS)
        assertTrue(hub.state.value.hasFix)
        assertEquals(108.0, hub.state.value.speedKmh, 0.2)

        // 12,001ms clears hasFix & speed, then decays autoZoom back to stationary z17
        hub.checkSignalFreshness(14_000L + TelemetryHub.SIGNAL_LOSS_TIMEOUT_MS + 1L)
        assertFalse(hub.state.value.hasFix)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        hub.checkSignalFreshness(14_000L + TelemetryHub.SIGNAL_LOSS_TIMEOUT_MS + 4_001L)
        assertEquals(17, hub.state.value.autoZoom)
    }

    @Test
    fun checkSignalFreshnessSmartMotoHoursTriStateAndRuntimeStepCap() {
        var engineState: Boolean? = true
        val hub = TelemetryHub(initialLifetimeEngineSec = 200L, engineRunningProvider = { engineState })

        // Baseline tick initializes clock
        hub.checkSignalFreshness(10_000L)
        assertEquals(200L, hub.state.value.lifetimeEngineSec)

        // Exact MAX_RUNTIME_STEP_MS (30,000ms) accepted
        hub.checkSignalFreshness(40_000L)
        assertEquals(230L, hub.state.value.lifetimeEngineSec)

        // Sleep gap > 30,000ms (30,001ms) ignored without inflating moto-hours
        hub.checkSignalFreshness(70_001L)
        assertEquals(230L, hub.state.value.lifetimeEngineSec)

        // Engine OFF pauses moto-hours
        engineState = false
        hub.checkSignalFreshness(85_001L)
        assertEquals(230L, hub.state.value.lifetimeEngineSec)

        // Unknown (null) falls back to ignition-on runtime with sub-second remainder accumulation
        engineState = null
        hub.checkSignalFreshness(85_601L)
        assertEquals(230L, hub.state.value.lifetimeEngineSec)
        hub.checkSignalFreshness(86_001L)
        assertEquals(231L, hub.state.value.lifetimeEngineSec)

        // Backward clock ignored without corrupting baseline
        hub.checkSignalFreshness(50_000L)
        assertEquals(231L, hub.state.value.lifetimeEngineSec)
        hub.checkSignalFreshness(96_001L)
        assertEquals(241L, hub.state.value.lifetimeEngineSec)
    }

    @Test
    fun syncLifetimeCountersPartialRestoreSanitizationAndNoOpFlush() {
        val persisted = mutableListOf<Pair<Double, Long>>()
        val hub = TelemetryHub(
            initialLifetimeGpsKm = 100.0,
            initialLifetimeEngineSec = 500L,
            onPersistLifetimeCounters = { km, sec -> persisted += km to sec }
        )

        // Clean flush is no-op
        hub.syncLifetimeCounters()
        assertTrue(persisted.isEmpty())

        // Partial restore updates only specified counter
        hub.syncLifetimeCounters(restoreGpsKm = 320.5)
        assertEquals(320.5, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(500L, hub.state.value.lifetimeEngineSec)

        hub.syncLifetimeCounters(restoreEngineSec = 9_000L)
        assertEquals(320.5, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(9_000L, hub.state.value.lifetimeEngineSec)

        // Non-finite / negative / excessive values sanitized cleanly
        hub.syncLifetimeCounters(restoreGpsKm = Double.NaN, restoreEngineSec = -50L)
        assertEquals(320.5, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(0L, hub.state.value.lifetimeEngineSec)

        hub.syncLifetimeCounters(restoreGpsKm = MaintenanceConfig.MAX_ODOMETER_KM + 5_000.0, restoreEngineSec = Long.MAX_VALUE)
        assertEquals(MaintenanceConfig.MAX_ODOMETER_KM, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, hub.state.value.lifetimeEngineSec)

        // Second clean flush is no-op
        val beforeFlush = persisted.size
        hub.syncLifetimeCounters()
        assertEquals(beforeFlush, persisted.size)
    }

    @Test
    fun syncLifetimeCountersConstructorInitSanitizationAndAutoPersistStep() {
        val persisted = mutableListOf<Pair<Double, Long>>()
        val dirtyHub = TelemetryHub(
            initialLifetimeGpsKm = Double.NaN,
            initialLifetimeEngineSec = -100L,
            onPersistLifetimeCounters = { km, sec -> persisted += km to sec }
        )
        assertEquals(0.0, dirtyHub.state.value.lifetimeGpsKm, 1e-9)
        assertEquals(0L, dirtyHub.state.value.lifetimeEngineSec)

        // Advance 60s across two 30s steps -> hits exact LIFETIME_PERSIST_SEC_STEP (60L)
        dirtyHub.checkSignalFreshness(10_000L)
        dirtyHub.checkSignalFreshness(40_000L)
        assertTrue(persisted.isEmpty())
        dirtyHub.checkSignalFreshness(70_000L)
        assertEquals(listOf(0.0 to 60L), persisted)
    }

    @Test
    fun syncLifetimeCountersPersistEpochRaceSerialization() {
        val persisted = Collections.synchronizedList(mutableListOf<Pair<Double, Long>>())
        val firstPersistEntered = CountDownLatch(1)
        val releaseFirstPersist = CountDownLatch(1)
        var holdFirst = true

        val hub = TelemetryHub(
            initialLifetimeGpsKm = 50.0,
            initialLifetimeEngineSec = 100L,
            onPersistLifetimeCounters = { km, sec ->
                if (holdFirst && km == 20.0) {
                    holdFirst = false
                    firstPersistEntered.countDown()
                    releaseFirstPersist.await(5, TimeUnit.SECONDS)
                }
                persisted += km to sec
            }
        )

        val t0 = Thread { hub.syncLifetimeCounters(restoreGpsKm = 20.0, restoreEngineSec = 200L) }
        t0.start()
        assertTrue(firstPersistEntered.await(5, TimeUnit.SECONDS))

        // Queue a stale GPS drive persist while t0 holds persistLock
        val t1 = Thread {
            hub.onLocationUpdate(55.3500, 86.0873, 20f, true, 0f, true, 5f, 10_000L, 10_000L)
            hub.onLocationUpdate(55.3570, 86.0873, 20f, true, 0f, true, 5f, 50_000L, 50_000L)
        }
        t1.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (hub.state.value.lifetimeGpsKm < 20.5 && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }

        // Newer backup restore advances persistEpoch -> t1's older persist must be dropped!
        val t2 = Thread { hub.syncLifetimeCounters(restoreGpsKm = 7_777.0, restoreEngineSec = 3_600L) }
        t2.start()
        val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (hub.state.value.lifetimeGpsKm != 7_777.0 && System.nanoTime() < deadline2) {
            Thread.sleep(5)
        }

        releaseFirstPersist.countDown()
        t0.join(5_000)
        t1.join(5_000)
        t2.join(5_000)

        assertEquals(2, persisted.size)
        assertEquals(20.0, persisted[0].first, 1e-6)
        assertEquals(7_777.0, persisted[1].first, 1e-6)
        assertEquals(3_600L, persisted[1].second)
    }

    // =========================================================================
    // Group 3: Aux controls (onGnssUpdate / onCanHeadlightsChanged / onManualZoom / resetTrip) (5 tests)
    // =========================================================================

    @Test
    fun onGnssUpdateNominalClampingAndNoOpIdempotency() {
        val hub = TelemetryHub()
        hub.onGnssUpdate(visible = 14, used = 9)
        assertEquals(14, hub.state.value.satellitesVisible)
        assertEquals(9, hub.state.value.satellitesUsed)

        // Identical repeat is safe no-op
        val snapBefore = hub.state.value
        hub.onGnssUpdate(visible = 14, used = 9)
        assertSame(snapBefore, hub.state.value)

        // Negative values clamp to 0; used > visible handled cleanly without crashing
        hub.onGnssUpdate(visible = -10, used = -3)
        assertEquals(0, hub.state.value.satellitesVisible)
        assertEquals(0, hub.state.value.satellitesUsed)

        hub.onGnssUpdate(visible = 4, used = 8)
        assertEquals(4, hub.state.value.satellitesVisible)
        assertEquals(8, hub.state.value.satellitesUsed)
    }

    @Test
    fun onCanHeadlightsChangedTriStateTransitionsAndFieldIsolation() {
        val hub = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON, initialLifetimeGpsKm = 42.0)
        assertNull(hub.state.value.canHeadlightsOn)

        hub.onCanHeadlightsChanged(true)
        assertEquals(true, hub.state.value.canHeadlightsOn)
        assertEquals(42.0, hub.state.value.lifetimeGpsKm, 1e-9)

        hub.onCanHeadlightsChanged(false)
        assertEquals(false, hub.state.value.canHeadlightsOn)

        hub.onCanHeadlightsChanged(null)
        assertNull(hub.state.value.canHeadlightsOn)
    }

    @Test
    fun onManualZoomLocksClampsAndExpiresViaFreshness() {
        val hub = TelemetryHub()
        val applied = hub.onManualZoom(13, monotonicMs = 10_000L)
        assertEquals(13, applied)
        assertEquals(13, hub.state.value.autoZoom)
        assertTrue(hub.state.value.manualZoomLocked)

        // Out-of-bounds manual zoom clamped within valid range [6, 18]
        val low = hub.onManualZoom(1, monotonicMs = 11_000L)
        assertTrue("Low zoom must clamp >= 6, got $low", low >= 6)
        val high = hub.onManualZoom(30, monotonicMs = 12_000L)
        assertTrue("High zoom must clamp <= 18, got $high", high <= 18)

        // Lock expires cleanly via checkSignalFreshness after 20s cooldown
        hub.checkSignalFreshness(monotonicMs = 31_999L)
        assertTrue(hub.state.value.manualZoomLocked)
        hub.checkSignalFreshness(monotonicMs = 32_000L)
        assertFalse(hub.state.value.manualZoomLocked)
    }

    @Test
    fun resetTripZerosTripSnapshotWhileStrictlyPreservingLifetimeCounters() {
        val hub = TelemetryHub(initialLifetimeGpsKm = 500.0, initialLifetimeEngineSec = 1_200L)
        hub.onLocationUpdate(55.3550, 86.0873, 15f, true, 0f, true, 5f, 10_000L, 10_000L)
        hub.onLocationUpdate(55.3565, 86.0873, 15f, true, 0f, true, 5f, 20_000L, 20_000L)
        val leg1Km = hub.state.value.trip.distanceKm
        assertTrue(leg1Km > 0.15)
        assertEquals(500.0 + leg1Km, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(1_210L, hub.state.value.lifetimeEngineSec)

        hub.resetTrip(monotonicMs = 25_000L)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-9)
        assertEquals(0L, hub.state.value.trip.movingMs)
        assertEquals(0.0, hub.state.value.trip.maxSpeedKmh, 1e-9)
        assertEquals(500.0 + leg1Km, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(1_210L, hub.state.value.lifetimeEngineSec)

        // Leg 2 adds cleanly on top of leg 1's lifetime distance without double-counting
        hub.onLocationUpdate(55.3565, 86.0873, 15f, true, 0f, true, 5f, 30_000L, 30_000L)
        hub.onLocationUpdate(55.3580, 86.0873, 15f, true, 0f, true, 5f, 40_000L, 40_000L)
        val leg2Km = hub.state.value.trip.distanceKm
        assertEquals(500.0 + leg1Km + leg2Km, hub.state.value.lifetimeGpsKm, 1e-6)
    }

    @Test
    fun auxControlsRepeatedCallsIdempotencyAndConcurrency() {
        val hub = TelemetryHub()
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val failure = AtomicReference<Throwable?>(null)

        try {
            repeat(4) { tid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(150) { i ->
                            when ((tid + i) % 4) {
                                0 -> hub.onGnssUpdate(i % 20 - 3, i % 15 - 2)
                                1 -> hub.onCanHeadlightsChanged(listOf(true, false, null)[i % 3])
                                2 -> hub.onManualZoom(10 + (i % 10), 1_000L + i * 100L)
                                else -> hub.resetTrip(1_000L + i * 100L)
                            }
                            val s = hub.state.value
                            assertTrue(s.satellitesVisible >= 0 && s.satellitesUsed >= 0)
                            assertTrue(s.autoZoom in 6..18)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertNull("Concurrent aux controls threw: ${failure.get()}", failure.get())
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // Group 4: TelemetryServiceLifecycle, shouldDispatchStart & ServiceHost.from (5 tests)
    // =========================================================================

    @Test
    fun telemetryServiceLifecycleColdStartDuplicateStartAndTeardownSequence() {
        val trace = mutableListOf<String>()
        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = { trace += "channel"; true },
            postForegroundNotification = { trace += "fg" },
            removeForegroundNotification = { trace += "rmFg" },
            hasFinePermission = { true },
            hasCoarsePermission = { true },
            registerLocationProviders = { fine, force ->
                trace += "reg($fine,$force)"
                ProviderSubscriptionResult(subscribedAny = true, subscribedGps = fine)
            },
            registerGnssCallback = { trace += "gnss"; true },
            stopSelfWithId = { id -> trace += "stop($id)" },
            startWatchdog = { trace += "wdStart" },
            stopWatchdog = { trace += "wdStop" },
            unregisterSensors = { trace += "unreg" },
            unregisterGnssCallback = { trace += "unregGnss" }
        )

        lifecycle.onCreate()
        assertEquals(listOf("channel", "fg", "reg(true,false)", "gnss", "wdStart"), trace)

        // Duplicate start while fully healthy posts foreground only (no redundant registration)
        trace.clear()
        assertTrue(lifecycle.onStartCommand(startId = 1))
        assertEquals(listOf("fg"), trace)

        // Provider enabled triggers forceRebind including GNSS callback re-registration (ACC wake recovery)
        trace.clear()
        lifecycle.onProviderEnabled()
        assertEquals(listOf("reg(true,true)", "unregGnss", "gnss"), trace)

        // Exact teardown sequence
        trace.clear()
        lifecycle.onDestroy()
        assertEquals(listOf("wdStop", "unreg", "rmFg"), trace)
        assertFalse(lifecycle.channelCreated || lifecycle.isListening || lifecycle.listeningWithFine || lifecycle.gnssRegistered)
    }

    @Test
    fun telemetryServiceLifecyclePermissionUpgradeAndGnssOnlyRetry() {
        val trace = mutableListOf<String>()
        var hasFine = false
        var hasCoarse = false
        var gpsReady = false
        var gnssReady = false

        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = { true },
            postForegroundNotification = { trace += "fg" },
            removeForegroundNotification = {},
            hasFinePermission = { hasFine },
            hasCoarsePermission = { hasCoarse },
            registerLocationProviders = { fine, force ->
                trace += "reg($fine,$force)"
                ProviderSubscriptionResult(subscribedAny = true, subscribedGps = fine && gpsReady)
            },
            registerGnssCallback = {
                trace += "gnss($gnssReady)"
                gnssReady
            },
            stopSelfWithId = { id -> trace += "stop($id)" },
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = {}
        )

        // No permissions -> posts foreground BEFORE stopSelf and returns false (START_NOT_STICKY)
        assertFalse(lifecycle.onStartCommand(startId = 3))
        assertEquals(listOf("fg", "stop(3)"), trace)

        // COARSE granted -> subscribes non-fine
        trace.clear()
        hasCoarse = true
        assertTrue(lifecycle.onStartCommand(startId = 4))
        assertEquals(listOf("fg", "reg(false,false)"), trace)
        assertTrue(lifecycle.isListening && !lifecycle.listeningWithFine)

        // Upgraded to FINE with GPS ready but GNSS failing -> forceRebind=true, gnssRegistered=false
        trace.clear()
        hasFine = true
        gpsReady = true
        assertTrue(lifecycle.onStartCommand(startId = 5))
        assertEquals(listOf("fg", "reg(true,true)", "gnss(false)"), trace)
        assertTrue(lifecycle.listeningWithFine && !lifecycle.gnssRegistered)

        // Next start retries ONLY GNSS without rebinding healthy GPS
        trace.clear()
        gnssReady = true
        assertTrue(lifecycle.onStartCommand(startId = 6))
        assertEquals(listOf("fg", "gnss(true)"), trace)
        assertTrue(lifecycle.gnssRegistered)
    }

    @Test
    fun telemetryServiceLifecycleChannelFailureRetryAndIdempotentDestroy() {
        val channelAttempts = AtomicInteger(0)
        var allowChannel = false
        val lifecycle = TelemetryServiceLifecycle(
            createNotificationChannel = {
                channelAttempts.incrementAndGet()
                allowChannel
            },
            postForegroundNotification = {},
            removeForegroundNotification = {},
            hasFinePermission = { true },
            hasCoarsePermission = { true },
            registerLocationProviders = { fine, _ -> ProviderSubscriptionResult(true, fine) },
            registerGnssCallback = { true },
            stopSelfWithId = {},
            startWatchdog = {},
            stopWatchdog = {},
            unregisterSensors = {}
        )

        lifecycle.onCreate()
        assertFalse(lifecycle.channelCreated)
        assertEquals(1, channelAttempts.get())

        allowChannel = true
        assertTrue(lifecycle.onStartCommand(1))
        assertTrue(lifecycle.channelCreated)
        assertEquals(2, channelAttempts.get())

        // Channel already created -> not recreated on subsequent starts
        assertTrue(lifecycle.onStartCommand(2))
        assertEquals(2, channelAttempts.get())

        // Repeated onDestroy is safe and leaves flags cleared; cold restart recreates channel cleanly
        lifecycle.onDestroy()
        lifecycle.onDestroy()
        assertFalse(lifecycle.channelCreated)
        lifecycle.onCreate()
        assertTrue(lifecycle.channelCreated)
        assertEquals(3, channelAttempts.get())
    }

    @Test
    fun telemetryServiceShouldDispatchStartBoundariesAndTruthTable() {
        // Fully healthy running service without force -> false
        assertFalse(
            TelemetryService.shouldDispatchStart(
                isRunning = true,
                force = false,
                hasFineNow = true,
                isListeningAny = true,
                isListeningWithFine = true,
                isGnssRegistered = true
            )
        )
        // Running COARSE-only healthy service when FINE is NOT granted -> false
        assertFalse(
            TelemetryService.shouldDispatchStart(
                isRunning = true,
                force = false,
                hasFineNow = false,
                isListeningAny = true,
                isListeningWithFine = false,
                isGnssRegistered = false
            )
        )
        // Missing any required condition flips to true
        assertTrue(TelemetryService.shouldDispatchStart(false, false, true, true, true, true))
        assertTrue(TelemetryService.shouldDispatchStart(true, true, true, true, true, true))
        assertTrue(TelemetryService.shouldDispatchStart(true, false, false, false, false, false))
        assertTrue(TelemetryService.shouldDispatchStart(true, false, true, true, false, true))
        assertTrue(TelemetryService.shouldDispatchStart(true, false, true, true, true, false))
    }

    @Test
    fun serviceHostFromResolvesHostContextAndReturnsNullForPlainOrNullAppContext() {
        val host = FakeServiceHostContext()
        val childOfHost = DelegatingChildContext(host)
        val plain = PlainNonHostContext()
        val childOfPlain = DelegatingChildContext(plain)
        val nullAppWrapper = ContextWrapper(null)

        assertSame(host, ServiceHost.from(host))
        assertSame(host, ServiceHost.from(childOfHost))
        assertNull(ServiceHost.from(plain))
        assertNull(ServiceHost.from(childOfPlain))
        assertNull(ServiceHost.from(nullAppWrapper))

        // Deterministic across repeated lookups
        assertSame(ServiceHost.from(host), ServiceHost.from(childOfHost))
    }

    // =========================================================================
    // Group 5: Stage 2 Concurrency & Hardening Regressions (P1-1, P1-7B, Null Island)
    // =========================================================================

    @Test
    fun sameEpochOutOfOrderLifetimePersistDropsStaleAndSyncLifetimeCountersActsAsFlushBarrier() {
        val persisted = Collections.synchronizedList(mutableListOf<Pair<Double, Long>>())
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        var holdNext = true

        val hub = TelemetryHub(
            initialLat = KEM_LAT,
            initialLon = KEM_LON,
            initialLifetimeGpsKm = 100.0,
            initialLifetimeEngineSec = 500L,
            onPersistLifetimeCounters = { km, sec ->
                if (holdNext) {
                    holdNext = false
                    firstEntered.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
                persisted += km to sec
            }
        )

        // Thread 0 triggers first GPS persist (> 0.5 km) and pauses inside persistLock
        val t0 = Thread {
            hub.onLocationUpdate(55.3500, 86.0873, 20f, true, 0f, true, 5f, 10_000L, 10_000L)
            hub.onLocationUpdate(55.3560, 86.0873, 20f, true, 0f, true, 5f, 40_000L, 40_000L)
        }
        t0.start()
        assertTrue("First persist must enter callback", firstEntered.await(5, TimeUnit.SECONDS))
        val kmAfterT0 = hub.state.value.lifetimeGpsKm

        // Thread 1 consumes a second normal persist (epoch+1) and blocks waiting for persistLock
        val t1 = Thread {
            hub.onLocationUpdate(55.3620, 86.0873, 20f, true, 0f, true, 5f, 70_000L, 70_000L)
        }
        t1.start()
        val d1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (hub.state.value.lifetimeGpsKm <= kmAfterT0 + 0.5 && System.nanoTime() < d1) {
            Thread.sleep(5)
        }
        val kmAfterT1 = hub.state.value.lifetimeGpsKm

        // Thread 2 consumes an even newer normal persist (epoch+2) while t0 still holds persistLock
        val t2 = Thread {
            hub.onLocationUpdate(55.3680, 86.0873, 20f, true, 0f, true, 5f, 100_000L, 100_000L)
        }
        t2.start()
        val d2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (hub.state.value.lifetimeGpsKm <= kmAfterT1 + 0.5 && System.nanoTime() < d2) {
            Thread.sleep(5)
        }
        val kmAfterT2 = hub.state.value.lifetimeGpsKm

        // Thread 3 invokes no-arg syncLifetimeCounters() (e.g. Backup EXPORT) while counters match lastPersisted
        // but persistEpoch != completedPersistEpoch -> MUST block until in-flight persists complete!
        val flushReturned = CountDownLatch(1)
        val tFlush = Thread {
            hub.syncLifetimeCounters()
            flushReturned.countDown()
        }
        tFlush.start()
        assertFalse("syncLifetimeCounters() must block while in-flight persist is running", flushReturned.await(80, TimeUnit.MILLISECONDS))

        releaseFirst.countDown()
        t0.join(5_000)
        t1.join(5_000)
        t2.join(5_000)
        assertTrue("syncLifetimeCounters() must unblock once in-flight persist finishes", flushReturned.await(5, TimeUnit.SECONDS))
        tFlush.join(5_000)

        // Final persisted value MUST equal kmAfterT2 (stale t1 epoch must NEVER overwrite t2!)
        assertTrue("Expected >= 2 persisted writes, got ${persisted.size}", persisted.size >= 2)
        assertEquals(kmAfterT2, persisted.last().first, 1e-6)
        for (i in 1 until persisted.size) {
            assertTrue(
                "Persisted odometer regressed: ${persisted[i - 1].first} -> ${persisted[i].first}",
                persisted[i].first >= persisted[i - 1].first - 1e-9
            )
        }

        // Subsequent clean flush is a strict no-op (zero extra writes)
        val countBeforeClean = persisted.size
        hub.syncLifetimeCounters()
        assertEquals(countBeforeClean, persisted.size)
    }

    @Test
    fun cachedFixMonotonicityNullIslandNegativeAccuracyAndConstructorCoordSanitization() {
        // Constructor sanitizes NaN, out-of-bounds, and (0.0, 0.0) Null Island back to Kemerovo defaults
        for ((badLat, badLon) in listOf(
            Double.NaN to 86.0,
            55.35 to Double.POSITIVE_INFINITY,
            90.0 to 86.0,
            -86.0 to 86.0,
            55.35 to 181.0,
            0.0 to 0.0
        )) {
            val h = TelemetryHub(initialLat = badLat, initialLon = badLon)
            assertEquals("Bad initialLat=$badLat must fallback", LauncherPrefs.DEFAULT_LAT_KEMEROVO, h.state.value.lat, 1e-6)
            assertEquals("Bad initialLon=$badLon must fallback", LauncherPrefs.DEFAULT_LON_KEMEROVO, h.state.value.lon, 1e-6)
        }

        val hub = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)
        // Live GPS fix at mono=50_000L
        hub.onLocationUpdate(55.3600, 86.0900, 15f, true, 90f, true, 6f, 50_000L, 1_700_000_050_000L, isGpsProvider = true)
        assertTrue(hub.state.value.hasFix)
        assertEquals(6f, hub.state.value.accuracyMeters, 1e-4f)

        // (0.0, 0.0) Null Island rejected on live GPS, live Network, and cached branches
        hub.onLocationUpdate(0.0, 0.0, 10f, true, 0f, true, 5f, 55_000L, 1_700_000_055_000L, isGpsProvider = true)
        hub.onLocationUpdate(0.0, 0.0, 0f, false, 0f, false, 5f, 70_000L, 1_700_000_070_000L, isGpsProvider = false)
        hub.onLocationUpdate(0.0, 0.0, 0f, false, 0f, false, 5f, 75_000L, 1_700_000_075_000L, isGpsProvider = true, isCached = true, isCachedFresh = true)
        assertEquals(55.3600, hub.state.value.lat, 1e-6)
        assertEquals(86.0900, hub.state.value.lon, 1e-6)

        // P1-7B: Stale cached fix & older fresh cached fix MUST NOT overwrite live fix or regress freshness baseline
        hub.onLocationUpdate(55.0100, 82.9100, 0f, false, 0f, false, 10f, 60_000L, 1_700_000_060_000L, isGpsProvider = true, isCached = true, isCachedFresh = false)
        assertEquals(55.3600, hub.state.value.lat, 1e-6)
        assertTrue("Stale cached fix must not clear live hasFix", hub.state.value.hasFix)

        hub.onLocationUpdate(55.0200, 82.9200, 0f, false, 0f, false, 10f, 30_000L, 1_700_000_030_000L, isGpsProvider = true, isCached = true, isCachedFresh = true)
        assertEquals(55.3600, hub.state.value.lat, 1e-6)
        // Freshness at 60_000L (10s after 50_000L live fix, NOT 30s after rejected 30_000L cached fix) stays live!
        hub.checkSignalFreshness(60_000L)
        assertTrue("Rejected older cached fix must not regress lastLiveFixMonoMs", hub.state.value.hasFix)

        // Negative accuracyMeters ignored across GPS, Network, and cached branches (preserving prior 6f)
        hub.onLocationUpdate(55.3610, 86.0910, 15f, true, 90f, true, -5f, 52_000L, 1_700_000_052_000L, isGpsProvider = true)
        assertEquals(6f, hub.state.value.accuracyMeters, 1e-4f)
        hub.onLocationUpdate(55.3620, 86.0920, 0f, false, 0f, false, -1f, 70_000L, 1_700_000_070_000L, isGpsProvider = false)
        assertEquals(6f, hub.state.value.accuracyMeters, 1e-4f)
        hub.onLocationUpdate(55.3630, 86.0930, 0f, false, 0f, false, -0.5f, 75_000L, 1_700_000_075_000L, isGpsProvider = true, isCached = true, isCachedFresh = true)
        assertEquals(6f, hub.state.value.accuracyMeters, 1e-4f)
    }
}
