package tools.hulauncher.service

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.service.TelemetryHub
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

class TelemetryHubTest {
    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
    }

    @Test
    fun highContentionEightThreadStressTestHasZeroExceptionsZeroNanAndValidInvariants() {
        val persistedLocs = AtomicInteger(0)
        val persistedCounters = AtomicInteger(0)
        val hub = TelemetryHub(
            initialLat = KEM_LAT,
            initialLon = KEM_LON,
            initialLifetimeGpsKm = 100.0,
            initialLifetimeEngineSec = 500L,
            onPersistLocation = { _, _ -> persistedLocs.incrementAndGet() },
            onPersistLifetimeCounters = { _, _ -> persistedCounters.incrementAndGet() }
        )

        val threadCount = 8
        val opsPerThread = 2_000
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threadCount)
        val failure = AtomicReference<Throwable?>(null)
        val sharedMonoClock = AtomicLong(10_000L)
        val pool = Executors.newFixedThreadPool(threadCount)

        try {
            // 6 concurrent writer threads + 2 continuous reader threads = 8 threads × 2,000 ops
            for (tid in 0 until threadCount) {
                pool.submit {
                    val rng = Random(20261128 + tid * 997)
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        if (tid < 6) {
                            var localLat = KEM_LAT
                            var localLon = KEM_LON
                            for (op in 0 until opsPerThread) {
                                val mono = sharedMonoClock.addAndGet(rng.nextLong(50L, 400L))
                                val epoch = 1_700_000_000_000L + mono
                                when (op % 10) {
                                    0, 1, 2 -> {
                                        // Normal moving GPS fix
                                        localLat = (localLat + rng.nextDouble(-0.0001, 0.0002)).coerceIn(-84.0, 84.0)
                                        localLon = (localLon + rng.nextDouble(-0.0001, 0.0002)).coerceIn(-179.0, 179.0)
                                        hub.onLocationUpdate(
                                            lat = localLat,
                                            lon = localLon,
                                            speedMetersPerSec = rng.nextDouble(0.0, 40.0).toFloat(),
                                            hasSpeed = true,
                                            bearingDegRaw = rng.nextDouble(-360.0, 720.0).toFloat(),
                                            hasBearing = true,
                                            accuracyMeters = rng.nextDouble(3.0, 30.0).toFloat(),
                                            monotonicMs = mono,
                                            epochMs = epoch,
                                            isGpsProvider = true
                                        )
                                    }
                                    3 -> {
                                        // Adversarial NaN / Inf / out-of-bounds / negative inputs
                                        hub.onLocationUpdate(
                                            lat = if (op % 20 == 3) Double.NaN else 95.0,
                                            lon = Double.POSITIVE_INFINITY,
                                            speedMetersPerSec = Float.NaN,
                                            hasSpeed = true,
                                            bearingDegRaw = Float.NEGATIVE_INFINITY,
                                            hasBearing = true,
                                            accuracyMeters = Float.NaN,
                                            monotonicMs = mono - 5_000L, // out-of-order
                                            epochMs = epoch,
                                            isGpsProvider = true
                                        )
                                    }
                                    4 -> {
                                        // Network provider update (sometimes stale/out-of-order)
                                        hub.onLocationUpdate(
                                            lat = localLat + 0.001,
                                            lon = localLon + 0.001,
                                            speedMetersPerSec = 0f,
                                            hasSpeed = false,
                                            bearingDegRaw = 0f,
                                            hasBearing = false,
                                            accuracyMeters = 150f,
                                            monotonicMs = mono,
                                            epochMs = epoch,
                                            isGpsProvider = false
                                        )
                                    }
                                    5 -> hub.checkSignalFreshness(mono)
                                    6 -> hub.onGnssUpdate(rng.nextInt(-5, 25), rng.nextInt(-3, 20))
                                    7 -> hub.onManualZoom(rng.nextInt(1, 24), mono)
                                    8 -> hub.onCanHeadlightsChanged(listOf(true, false, null)[op % 3])
                                    9 -> {
                                        if (op % 100 == 99) {
                                            hub.resetTrip(mono)
                                        } else {
                                            hub.syncLifetimeCounters()
                                        }
                                    }
                                }
                            }
                        } else {
                            // Continuous reader threads verifying zero NaN/Inf leakage & invariant safety
                            for (op in 0 until opsPerThread) {
                                val s = hub.state.value
                                assertTrue("lat finite & in Mercator bounds: ${s.lat}", s.lat.isFinite() && s.lat in -85.05..85.05)
                                assertTrue("lon finite & in WGS84 bounds: ${s.lon}", s.lon.isFinite() && s.lon in -180.0..180.0)
                                assertTrue("speedKmh finite & in [0,320]: ${s.speedKmh}", s.speedKmh.isFinite() && s.speedKmh in 0.0..320.0)
                                assertTrue("bearingDeg finite: ${s.bearingDeg}", s.bearingDeg.isFinite())
                                assertTrue("continuousBearingDeg finite: ${s.continuousBearingDeg}", s.continuousBearingDeg.isFinite())
                                assertTrue("accuracyMeters finite: ${s.accuracyMeters}", s.accuracyMeters.isFinite())
                                assertTrue("autoZoom in [6,18]: ${s.autoZoom}", s.autoZoom in 6..18)
                                assertTrue("satellites non-negative", s.satellitesVisible >= 0 && s.satellitesUsed >= 0)
                                assertTrue("trip distance finite >= 0", s.trip.distanceKm.isFinite() && s.trip.distanceKm >= 0.0)
                                assertTrue("trip maxSpeed finite >= 0", s.trip.maxSpeedKmh.isFinite() && s.trip.maxSpeedKmh >= 0.0)
                                assertTrue("trip avgSpeed finite in [0,320]", s.trip.avgSpeedKmh.isFinite() && s.trip.avgSpeedKmh in 0.0..320.0)
                                assertTrue(
                                    "lifetimeGpsKm finite in [0,MAX]: ${s.lifetimeGpsKm}",
                                    s.lifetimeGpsKm.isFinite() && s.lifetimeGpsKm in 0.0..MaintenanceConfig.MAX_ODOMETER_KM
                                )
                                assertTrue(
                                    "lifetimeEngineSec in [0,MAX]: ${s.lifetimeEngineSec}",
                                    s.lifetimeEngineSec in 0L..MaintenanceConfig.MAX_ENGINE_SECONDS
                                )
                                if (op % 50 == 0) Thread.yield()
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue("8-thread stress test timed out", doneGate.await(15, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Concurrent stress failure", it) }
            assertTrue("Expected persistence callbacks to stay non-negative", persistedLocs.get() >= 0 && persistedCounters.get() >= 0)
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun concurrentMonotonicWritersNeverRegressLifetimeCountersOrLastFixEpoch() {
        val hub = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON, initialLifetimeGpsKm = 50.0, initialLifetimeEngineSec = 100L)
        val threadCount = 8
        val opsPerThread = 2_000
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threadCount)
        val failure = AtomicReference<Throwable?>(null)
        val monoSeq = AtomicLong(1_000L)
        val pool = Executors.newFixedThreadPool(threadCount)

        try {
            for (tid in 0 until threadCount) {
                pool.submit {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        if (tid < 4) {
                            repeat(opsPerThread) {
                                val t = monoSeq.addAndGet(1_000L)
                                val lat = KEM_LAT + (t / 1_000L) * 0.0001 // steady northward ~11m/s
                                hub.onLocationUpdate(
                                    lat = lat,
                                    lon = KEM_LON,
                                    speedMetersPerSec = 11.0f,
                                    hasSpeed = true,
                                    bearingDegRaw = 0f,
                                    hasBearing = true,
                                    accuracyMeters = 5f,
                                    monotonicMs = t,
                                    epochMs = 1_700_000_000_000L + t,
                                    isGpsProvider = true
                                )
                            }
                        } else {
                            var maxObservedKm = 50.0
                            var maxObservedSec = 100L
                            for (i in 0 until opsPerThread) {
                                val s = hub.state.value
                                assertTrue(
                                    "lifetimeGpsKm regressed from $maxObservedKm to ${s.lifetimeGpsKm}",
                                    s.lifetimeGpsKm + 1e-9 >= maxObservedKm
                                )
                                assertTrue(
                                    "lifetimeEngineSec regressed from $maxObservedSec to ${s.lifetimeEngineSec}",
                                    s.lifetimeEngineSec >= maxObservedSec
                                )
                                if (s.lifetimeGpsKm > maxObservedKm) maxObservedKm = s.lifetimeGpsKm
                                if (s.lifetimeEngineSec > maxObservedSec) maxObservedSec = s.lifetimeEngineSec
                                if (i % 64 == 0) Thread.yield()
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue("Monotonic stress test timed out", doneGate.await(15, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Monotonic invariant failure", it) }
            assertTrue("Expected lifetimeGpsKm to advance during northward drive", hub.state.value.lifetimeGpsKm > 50.0)
            assertTrue("Expected lifetimeEngineSec to advance during drive", hub.state.value.lifetimeEngineSec > 100L)
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun speedSourceArbitrationBetweenGpsNetworkAndObdAutoFallback() {
        val hub = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)

        // 1. Live GPS highway speed = 95 km/h (26.389 m/s)
        hub.onLocationUpdate(
            lat = 55.3600, lon = 86.1000, speedMetersPerSec = 26.389f, hasSpeed = true,
            bearingDegRaw = 90f, hasBearing = true, accuracyMeters = 5f,
            monotonicMs = 10_000L, epochMs = 1_700_000_010_000L, isGpsProvider = true
        )
        assertEquals(95.0, hub.state.value.speedKmh, 0.2)

        // SpeedSource.GPS ignores live OBD speed; SpeedSource.OBD_WITH_GPS_FALLBACK prefers live valid OBD (0..255)
        assertEquals(95 to false, WidgetMetricsEngine.resolveDisplaySpeed(hub.state.value.speedKmh, obdSpeedKmh = 98, obdHasLive = true, source = SpeedSource.GPS))
        assertEquals(98 to true, WidgetMetricsEngine.resolveDisplaySpeed(hub.state.value.speedKmh, obdSpeedKmh = 98, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(0 to true, WidgetMetricsEngine.resolveDisplaySpeed(hub.state.value.speedKmh, obdSpeedKmh = 0, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(255 to true, WidgetMetricsEngine.resolveDisplaySpeed(hub.state.value.speedKmh, obdSpeedKmh = 255, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))

        // When OBD drops (obdHasLive=false), returns null, or out-of-range (-1 / 256), seamlessly falls back to live GPS
        assertEquals(95 to false, WidgetMetricsEngine.resolveDisplaySpeed(hub.state.value.speedKmh, obdSpeedKmh = 98, obdHasLive = false, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(95 to false, WidgetMetricsEngine.resolveDisplaySpeed(hub.state.value.speedKmh, obdSpeedKmh = null, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(95 to false, WidgetMetricsEngine.resolveDisplaySpeed(hub.state.value.speedKmh, obdSpeedKmh = -1, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(95 to false, WidgetMetricsEngine.resolveDisplaySpeed(hub.state.value.speedKmh, obdSpeedKmh = 256, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(0 to false, WidgetMetricsEngine.resolveDisplaySpeed(Double.NaN, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(300 to false, WidgetMetricsEngine.resolveDisplaySpeed(320.0, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.GPS))

        // 2. GPS vs NETWORK_PROVIDER precedence boundary (14_999ms GPS wins vs 15_000ms Network takes over)
        hub.onManualZoom(13, monotonicMs = 11_000L)
        hub.onLocationUpdate(
            lat = 55.3900, lon = 86.1500, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 250f,
            monotonicMs = 24_999L, epochMs = 1_700_000_024_999L, isGpsProvider = false
        )
        assertEquals("At 14_999ms (< 15_000ms) GPS must retain precedence", 55.3600, hub.state.value.lat, 1e-6)
        assertEquals(95.0, hub.state.value.speedKmh, 0.2)
        assertTrue(hub.state.value.manualZoomLocked)

        // Exact 15_000ms without GPS -> NETWORK updates coarse coords & zeroes stale speed without false brake unlock
        hub.onLocationUpdate(
            lat = 55.3950, lon = 86.1600, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 120f,
            monotonicMs = 25_000L, epochMs = 1_700_000_025_000L, isGpsProvider = false
        )
        assertEquals(55.3950, hub.state.value.lat, 1e-6)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        assertTrue("Network fallback must not trigger false emergency-brake unlock", hub.state.value.manualZoomLocked)
    }

    @Test
    fun signalFreshnessExactTimeoutBoundariesTunnelDecayAndBackwardTimestampGuard() {
        val hub = TelemetryHub(initialLat = KEM_LAT, initialLon = KEM_LON)

        // 1. Settle highway zoom to z14 at 108 km/h (30 m/s) over 4s
        hub.onLocationUpdate(55.3550, 86.0874, 30f, true, 90f, true, 5f, 10_000L, 1_700_000_010_000L, isGpsProvider = true)
        hub.onLocationUpdate(55.3560, 86.0874, 30f, true, 0f, true, 5f, 14_000L, 1_700_000_014_000L, isGpsProvider = true)
        assertEquals(14, hub.state.value.autoZoom)
        assertEquals(108.0, hub.state.value.speedKmh, 0.2)

        // Backward monotonic fix must be ignored and never shift freshness baseline backward
        hub.onLocationUpdate(55.3000, 86.0000, 0f, true, 0f, true, 5f, 11_000L, 1_700_000_011_000L, isGpsProvider = true)
        assertEquals(55.3560, hub.state.value.lat, 1e-6)

        // Exact 12_000ms boundary is still fresh
        hub.checkSignalFreshness(monotonicMs = 26_000L)
        assertTrue(hub.state.value.hasFix)
        assertEquals(108.0, hub.state.value.speedKmh, 0.2)

        // Cached network fix within 15_000ms GPS_PRECEDENCE_WINDOW_MS is rejected (BUG-086);
        // at exact 15_000ms boundary (29_000L) it keeps lastLiveFixMonoMs fresh while GPS ages past 12_000ms -> speed zeroed, hasFix stays true
        assertFalse(hub.onLocationUpdate(55.3565, 86.0878, 0f, false, 0f, false, 80f, 25_000L, 1_700_000_025_000L, isGpsProvider = false, isCached = true, isCachedFresh = true))
        assertTrue(hub.onLocationUpdate(55.3565, 86.0878, 0f, false, 0f, false, 80f, 29_000L, 1_700_000_029_000L, isGpsProvider = false, isCached = true, isCachedFresh = true))
        hub.checkSignalFreshness(monotonicMs = 29_001L)
        assertTrue("Fresh network fix keeps hasFix=true", hub.state.value.hasFix)
        assertEquals("Stale GPS speed (>12s) must zero speedKmh", 0.0, hub.state.value.speedKmh, 1e-6)

        // Tunnel loss: > 12_000ms past network fix clears hasFix and decays autoZoom after 3.5s hysteresis to z17
        hub.checkSignalFreshness(monotonicMs = 41_001L)
        assertFalse(hub.state.value.hasFix)
        hub.checkSignalFreshness(monotonicMs = 45_001L)
        assertEquals(17, hub.state.value.autoZoom)

        // Manual lock expires cleanly via checkSignalFreshness after 20s cooldown
        hub.onManualZoom(13, monotonicMs = 46_000L)
        assertTrue(hub.state.value.manualZoomLocked)
        hub.checkSignalFreshness(monotonicMs = 66_000L)
        assertFalse(hub.state.value.manualZoomLocked)

        // Stale cached fix seeds coords without marking hasFix=true or corrupting trip
        val coldHub = TelemetryHub()
        coldHub.onLocationUpdate(55.0302, 82.9204, 15f, true, 180f, true, 12f, 1_000L, 1_700_000_001_000L, isGpsProvider = true, isCached = true, isCachedFresh = false)
        assertEquals(55.0302, coldHub.state.value.lat, 1e-6)
        assertFalse(coldHub.state.value.hasFix)
        assertEquals(0.0, coldHub.state.value.speedKmh, 1e-6)
        assertEquals(0.0, coldHub.state.value.trip.distanceKm, 1e-6)
    }

    @Test
    fun tripResetPreservesLifetimeOdometerAndEngineRunningProviderControlsMotoHours() {
        var engineRunning: Boolean? = true
        val hub = TelemetryHub(
            initialLat = KEM_LAT,
            initialLon = KEM_LON,
            initialLifetimeGpsKm = 1_000.0,
            initialLifetimeEngineSec = 500L,
            engineRunningProvider = { engineRunning }
        )

        // Drive leg 1: ~111 m north over 10s with engine running -> +0.111 km, +10s
        hub.onLocationUpdate(55.3550, 86.0873, 11.1f, true, 0f, true, 5f, 10_000L, 10_000L)
        hub.onLocationUpdate(55.3560, 86.0873, 11.1f, true, 0f, true, 5f, 20_000L, 20_000L)
        val leg1Km = hub.state.value.trip.distanceKm
        assertTrue(leg1Km in 0.10..0.12)
        assertEquals(1_000.0 + leg1Km, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(510L, hub.state.value.lifetimeEngineSec)

        // Engine OFF (OBD RPM=0): 10s tick must NOT advance moto-hours
        engineRunning = false
        hub.checkSignalFreshness(monotonicMs = 30_000L)
        assertEquals(510L, hub.state.value.lifetimeEngineSec)

        // Suspend/sleep gap > MAX_RUNTIME_STEP_MS (30_001 ms) even when engine ON must NOT inflate moto-hours
        engineRunning = true
        hub.checkSignalFreshness(monotonicMs = 60_001L)
        assertEquals(510L, hub.state.value.lifetimeEngineSec)

        // Exact MAX_RUNTIME_STEP_MS (30_000 ms) accepted; sub-second remainders accumulate cleanly (60s broadcast quantization)
        hub.checkSignalFreshness(monotonicMs = 90_001L)
        assertEquals(540L, hub.state.value.lifetimeEngineSec)
        assertEquals(540L, hub.currentLifetimeEngineSec())
        hub.checkSignalFreshness(monotonicMs = 90_601L)
        assertEquals(540L, hub.currentLifetimeEngineSec())
        hub.checkSignalFreshness(monotonicMs = 91_001L)
        assertEquals(541L, hub.currentLifetimeEngineSec())
        assertEquals(541L, hub.state.value.lifetimeEngineSec)

        // Reset trip clears Trip A without losing lifetimeGpsKm; leg 2 adds cleanly on top
        hub.resetTrip(monotonicMs = 92_000L)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-9)
        assertEquals(0L, hub.state.value.trip.movingMs)
        assertEquals(1_000.0 + leg1Km, hub.state.value.lifetimeGpsKm, 1e-6)

        hub.onLocationUpdate(55.3560, 86.0873, 11.1f, true, 0f, true, 5f, 95_000L, 95_000L)
        hub.onLocationUpdate(55.3570, 86.0873, 11.1f, true, 0f, true, 5f, 105_000L, 105_000L)
        val leg2Km = hub.state.value.trip.distanceKm
        assertTrue(leg2Km in 0.10..0.12)
        assertEquals(1_000.0 + leg1Km + leg2Km, hub.state.value.lifetimeGpsKm, 1e-6)

        // Throwing engineRunningProvider degrades safely to counting ignition runtime
        val fallbackHub = TelemetryHub(initialLifetimeEngineSec = 50L, engineRunningProvider = { throw IllegalStateException("obd fail") })
        fallbackHub.checkSignalFreshness(10_000L)
        fallbackHub.checkSignalFreshness(20_000L)
        assertEquals(60L, fallbackHub.state.value.lifetimeEngineSec)
    }

    @Test
    fun syncLifetimeCountersHandlesPartialRestoreNanSanitizationAndPersistEpochRace() {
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

        // Clean flush is no-op; partial restore preserves unspecified counter; NaN restore is ignored
        hub.syncLifetimeCounters()
        assertTrue(persisted.isEmpty())
        hub.syncLifetimeCounters(restoreGpsKm = 250.0)
        assertEquals(250.0, hub.state.value.lifetimeGpsKm, 1e-6)
        assertEquals(500L, hub.state.value.lifetimeEngineSec)
        hub.syncLifetimeCounters(restoreEngineSec = 7_200L)
        assertEquals(7_200L, hub.state.value.lifetimeEngineSec)
        hub.syncLifetimeCounters(restoreGpsKm = Double.NaN)
        assertEquals(250.0, hub.state.value.lifetimeGpsKm, 1e-6)

        // Concurrent persistEpoch race: queued stale GPS persist MUST NOT overwrite newer backup restore
        persisted.clear()
        blockOnRestore10 = true
        val t0 = Thread { hub.syncLifetimeCounters(restoreGpsKm = 10.0, restoreEngineSec = 100L) }
        t0.start()
        assertTrue(firstPersistEntered.await(5, TimeUnit.SECONDS))

        val t1 = Thread {
            hub.onLocationUpdate(55.3500, 86.0873, 20f, true, 0f, true, 5f, 10_000L, 10_000L)
            hub.onLocationUpdate(55.3570, 86.0873, 20f, true, 0f, true, 5f, 50_000L, 50_000L)
        }
        t1.start()
        runBlocking { withTimeout(5_000L) { hub.state.first { it.lifetimeGpsKm >= 10.5 } } }
        assertTrue(hub.state.value.lifetimeGpsKm > 10.5)

        val t2 = Thread { hub.syncLifetimeCounters(restoreGpsKm = 9_999.0, restoreEngineSec = 5_000L) }
        t2.start()
        runBlocking { withTimeout(5_000L) { hub.state.first { it.lifetimeGpsKm == 9_999.0 } } }
        assertEquals(9_999.0, hub.state.value.lifetimeGpsKm, 1e-6)

        releaseFirstPersist.countDown()
        t0.join(5_000)
        t1.join(5_000)
        t2.join(5_000)

        assertEquals(2, persisted.size)
        assertEquals(10.0, persisted[0].first, 1e-6)
        assertEquals(9_999.0, persisted[1].first, 1e-6)
        assertEquals(5_000L, persisted[1].second)

        // Speed/GNSS/CAN edge sanitization
        hub.onLocationUpdate(55.35, 86.08, 25f, false, 0f, false, 5f, 60_000L, 60_000L)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        hub.onLocationUpdate(55.35, 86.08, 100f, true, 0f, false, 5f, 61_000L, 61_000L)
        assertEquals(320.0, hub.state.value.speedKmh, 1e-6)
        hub.onGnssUpdate(-5, -2)
        assertEquals(0, hub.state.value.satellitesVisible)
        assertEquals(0, hub.state.value.satellitesUsed)
        hub.onCanHeadlightsChanged(true)
        assertEquals(true, hub.state.value.canHeadlightsOn)
        hub.onCanHeadlightsChanged(null)
        assertNull(hub.state.value.canHeadlightsOn)

        // Additional branch coverage for non-finite init/restore, backward network/GPS ordering, and stale sat-only reset
        val nanHub = TelemetryHub(initialLifetimeGpsKm = Double.NaN)
        assertEquals(0.0, nanHub.state.value.lifetimeGpsKm, 1e-6)
        assertTrue(nanHub.onLocationUpdate(55.35, 86.08, Float.NaN, true, 0f, false, 5f, 10_000L, 10_000L, isGpsProvider = true))
        assertEquals(0.0, nanHub.state.value.speedKmh, 1e-6)
        // Same-ms dt==0 and large dt > MAX_RUNTIME_STEP_MS
        assertTrue(nanHub.onLocationUpdate(55.35, 86.08, -2f, true, 0f, false, 5f, 10_000L, 10_000L, isGpsProvider = true))
        assertFalse(nanHub.onLocationUpdate(55.36, 86.09, 0f, false, 0f, false, 20f, 9_000L, 9_000L, isGpsProvider = false))
        // Stale satellite-used-only (visible=0, used=3) cleared on total signal loss even when hasFix already false
        nanHub.checkSignalFreshness(25_000L)
        assertFalse(nanHub.state.value.hasFix)
        nanHub.onGnssUpdate(0, 3)
        nanHub.checkSignalFreshness(26_000L)
        assertEquals(0, nanHub.state.value.satellitesUsed)
        // Stale satellites cleared when network keeps hasFix=true and GPS timed out
        assertTrue(nanHub.onLocationUpdate(55.36, 86.09, 0f, false, 0f, false, 20f, 30_000L, 30_000L, isGpsProvider = false))
        assertFalse(nanHub.onLocationUpdate(55.35, 86.08, 5f, true, 0f, false, 5f, 20_000L, 20_000L, isGpsProvider = true))
        nanHub.onGnssUpdate(5, 0)
        nanHub.checkSignalFreshness(30_500L)
        assertEquals(0, nanHub.state.value.satellitesVisible)
        nanHub.syncLifetimeCounters(restoreGpsKm = Double.NaN, restoreEngineSec = null)
        assertEquals(0.0, nanHub.state.value.lifetimeGpsKm, 1e-6)
    }
}
