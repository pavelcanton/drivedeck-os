package tools.hulauncher.persistence

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.automotive.TwoGisAndDeepLinkParser
import tools.hulauncher.data.RouteRepository
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * L2a-r2 remediation suite:
 * - Proves zero AB-BA deadlock between TripHistoryStore.ioLock and DriveDeckTier2Runtime.parkedLock
 *   under concurrent async persist failure + scope cancellation + parked-pin hammering (CONCURRENCY-008).
 * - Verifies exact Organic Maps ge0 golden coordinates (Kemerovo & Kyiv) and explicit :443 HTTPS parity.
 */
class L2aR2RemediationV7Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newRuntime(store: TripHistoryStore, scope: CoroutineScope): DriveDeckTier2Runtime =
        DriveDeckTier2Runtime(
            audioVolume = AudioVolumeController(object : AudioVolumeBackend {
                override fun getCurrentMusicVolume(): Int = 8
                override fun getMaxMusicVolume(): Int = 15
                override fun setMusicVolume(index: Int, showUi: Boolean) = Unit
            }, 0),
            tripHistory = store,
            backupManager = BackupRotationManager(),
            supportExporter = SupportReportExporter { emptyList() },
            scope = scope
        )

    private fun findDeadlockedThreadsOrNull(): LongArray? {
        val mf = Class.forName("java.lang.management.ManagementFactory")
        val iface = Class.forName("java.lang.management.ThreadMXBean")
        val bean = mf.getMethod("getThreadMXBean").invoke(null)
        return iface.getMethod("findDeadlockedThreads").invoke(bean) as? LongArray
    }

    @Test
    fun concurrency008_asyncPersistFailureAndScopeCancelNeverDeadlocksIoLockAndParkedLock() {
        // Deterministic lock-order stress across 40 rounds: async write fails (trip_history.json is a directory)
        // triggering onPersistFailed while scope cancels and a concurrent caller hammers parkedLock -> recordParkedPin.
        for (round in 0 until 40) {
            val dir = tmp.newFolder("deadlock_r_$round")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val store = TripHistoryStore(dir, scope)
            assertTrue("Initial hydration must complete", store.awaitPendingIoForTest(3_000L))
            // Block history persistence so async write fails and invokes onPersistFailed
            val blockDir = File(dir, TripHistoryStore.HISTORY_FILENAME)
            assertTrue(blockDir.mkdir())
            val runtime = newRuntime(store, scope)

            val stopHammer = AtomicBoolean(false)
            val startGate = CountDownLatch(1)
            val hammerDone = CountDownLatch(1)
            val hammer = Thread({
                try {
                    startGate.await(2, TimeUnit.SECONDS)
                    var step = 0L
                    while (!stopHammer.get()) {
                        runtime.recordParkedPin(55.35, 86.08, 10_000L + step++)
                    }
                } finally {
                    hammerDone.countDown()
                }
            }, "l2a-r2-parked-hammer-$round").apply { isDaemon = true }
            hammer.start()

            // Arm wasDriving, start hammer, trigger async failing parked-pin write, immediately cancel scope
            assertFalse(runtime.onTelemetrySample(55.35, 86.08, speedKmh = 45.0, hasFix = true, epochMs = 1_000L))
            startGate.countDown()
            runtime.onTelemetrySample(55.36, 86.09, speedKmh = 0.2, hasFix = true, epochMs = 2_000L)
            scope.cancel()

            // Wait briefly for in-flight IO and hammer to finish while checking ThreadMXBean for monitor deadlocks
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var deadlockedIds: LongArray? = null
            var ioDone = false
            while (System.nanoTime() < deadlineNs) {
                deadlockedIds = findDeadlockedThreadsOrNull()
                if (deadlockedIds != null) break
                if (store.awaitPendingIoForTest(25L)) {
                    ioDone = true
                    break
                }
            }
            stopHammer.set(true)
            val hammerExited = hammerDone.await(1, TimeUnit.SECONDS)
            if (deadlockedIds == null) deadlockedIds = findDeadlockedThreadsOrNull()

            assertNull(
                "AB-BA monitor deadlock detected on round $round (ids=${deadlockedIds?.joinToString()})",
                deadlockedIds
            )
            assertTrue("Pending IO must finish without deadlock on round $round", ioDone)
            assertTrue("Concurrent parked-pin caller must exit without deadlock on round $round", hammerExited)
            runtime.close()
        }
    }

    @Test
    fun concurrency008_asyncPersistFailureRearmsWasDrivingAndRetriesCleanlyOnHealthyDisk() {
        val dir = tmp.newFolder("async_rearm")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = TripHistoryStore(dir, scope)
            assertTrue(store.awaitPendingIoForTest(3_000L))
            val runtime = newRuntime(store, scope)
            val blockDir = File(dir, TripHistoryStore.HISTORY_FILENAME)
            assertTrue(blockDir.mkdir())

            assertFalse(runtime.onTelemetrySample(55.35, 86.08, speedKmh = 40.0, hasFix = true, epochMs = 1_000L))
            assertTrue(runtime.onTelemetrySample(55.36, 86.09, speedKmh = 0.0, hasFix = true, epochMs = 2_000L))
            assertTrue(store.awaitPendingIoForTest(3_000L))
            assertNull("Failed async persist must roll back parked pin", runtime.tripHistoryState.value.parkedPin)

            assertTrue(blockDir.delete())
            assertTrue(
                "Next parked sample must retry because async failure re-armed wasDriving",
                runtime.onTelemetrySample(55.36, 86.09, speedKmh = 0.0, hasFix = true, epochMs = 3_000L)
            )
            assertTrue(store.awaitPendingIoForTest(3_000L))
            assertNotNull("Retried parked pin must persist cleanly", runtime.tripHistoryState.value.parkedPin)
            runtime.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun feat002_ge0GoldenVectorsAndHttps443RedirectParserParity() {
        // Independent upstream Organic Maps ge0 golden vectors
        val kemerovo = TwoGisAndDeepLinkParser.parseSharedLink("om://o5fmPnU0V6/Kemerovo")
        assertNotNull(kemerovo)
        assertEquals(55.354968, kemerovo!!.target.destLat, 1e-4)
        assertEquals(86.087314, kemerovo.target.destLon, 1e-4)
        assertEquals("Kemerovo", kemerovo.target.label)

        val kyiv = TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/44TvlEGXf-/Kyiv")
        assertNotNull(kyiv)
        assertEquals(50.450034, kyiv!!.target.destLat, 1e-4)
        assertEquals(30.524135, kyiv.target.destLon, 1e-4)
        assertEquals("Kyiv", kyiv.target.label)

        // Explicit HTTPS :443 redirect parity between RouteRepository and TwoGisAndDeepLinkParser
        val redirected = RouteRepository.resolveAllowedRedirect(
            "https://go.2gis.com/abc1",
            "https://2gis.ru:443/kemerovo/geo/86.087314,55.354968"
        )
        assertNotNull(redirected)
        val parsed2gis443 = TwoGisAndDeepLinkParser.parseSharedLink(redirected!!)
        assertNotNull("https://2gis.ru:443 returned by resolveAllowedRedirect must parse cleanly", parsed2gis443)
        assertEquals(55.354968, parsed2gis443!!.target.destLat, 1e-5)

        val parsedOm443 = TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app:443/55.354968,86.087314/Point")
        assertNotNull("https://omaps.app:443 must parse cleanly", parsedOm443)
        assertNull("Non-443 port must remain rejected", TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru:8443/kemerovo/geo/86.087314,55.354968"))
        assertNull("HTTP :443 must remain rejected", TwoGisAndDeepLinkParser.parseSharedLink("http://2gis.ru:443/kemerovo/geo/86.087314,55.354968"))
    }

    @Test
    fun concurrency008_syncFallbackPreHydrationReplayNeverHoldsIoLockDuringOnPersistFailed() {
        val ioLockField = TripHistoryStore::class.java.getDeclaredField("ioLock").apply { isAccessible = true }
        val hitSyncFallback = AtomicInteger(0)
        val hitIoLockHeld = AtomicInteger(0)
        val callerThread = Thread.currentThread()

        for (round in 0 until 80) {
            if (hitSyncFallback.get() >= 3) break
            val dir = tmp.newFolder("sync_replay_lock_$round")
            val blockDir = File(dir, TripHistoryStore.HISTORY_FILENAME)
            assertTrue(blockDir.mkdir())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val store = TripHistoryStore(dir, scope)
            val ioLock = ioLockField.get(store)!!
            try {
                // Queue a pre-hydration parked-pin write with failure callback, then cancel scope so
                // the subsequent mutation enters sync fallback and triggers pre-hydration replay.
                store.recordParkedPin(55.35, 86.08, 10_000L + round) {
                    if (Thread.currentThread() === callerThread) {
                        hitSyncFallback.incrementAndGet()
                    }
                    if (Thread.holdsLock(ioLock)) {
                        hitIoLockHeld.incrementAndGet()
                    }
                }
                scope.cancel()
                store.addManualFillup(1000.0 + round, 25.0, 20_000L + round)
                store.awaitPendingIoForTest(2_000L)
            } finally {
                store.close()
                scope.cancel()
            }
        }

        assertTrue(
            "Expected sync-fallback pre-hydration replay to execute on caller thread at least once",
            hitSyncFallback.get() > 0
        )
        assertEquals(
            "onPersistFailed callback must NEVER execute while holding TripHistoryStore.ioLock",
            0,
            hitIoLockHeld.get()
        )
    }

    @Test
    fun concurrency007_syncFallbackBumpsMutationGenSoStaleAsyncWriteCannotClobberHistoryOrFillups() {
        val dir = tmp.newFolder("sync_gen_monotone")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = TripHistoryStore(dir, scope)
        val ioLock = TripHistoryStore::class.java.getDeclaredField("ioLock")
            .apply { isAccessible = true }.get(store)!!
        try {
            assertTrue("Initial hydration must complete", store.awaitPendingIoForTest(3_000L))

            synchronized(ioLock) {
                // 1) Launch async mutations (gen = G) whose CoroutineStart.ATOMIC workers block on ioLock
                assertTrue(
                    store.recordCompletedTrip(
                        startedAtEpochMs = 1_000L, endedAtEpochMs = 61_000L,
                        distanceKm = 10.0, durationSec = 60L, maxSpeedKmh = 60.0
                    )
                )
                assertTrue(store.addManualFillup(odometerKm = 10_000.0, liters = 20.0, timestampEpochMs = 1_000L))
                Thread.sleep(40L)

                // 2) Cancel scope so next mutations take sync-fallback path while holding ioLock ahead of stale workers
                scope.cancel()
                assertTrue(
                    store.recordCompletedTrip(
                        startedAtEpochMs = 100_000L, endedAtEpochMs = 220_000L,
                        distanceKm = 50.0, durationSec = 120L, maxSpeedKmh = 80.0
                    )
                )
                assertTrue(store.addManualFillup(odometerKm = 10_500.0, liters = 35.0, timestampEpochMs = 2_000L))
            }

            // 3) Let the previously blocked stale async workers acquire ioLock and finish
            assertTrue("Stale async workers must drain cleanly", store.awaitPendingIoForTest(3_000L))
            assertEquals("RAM history must retain both trips", 2, store.history.value.trips.size)
            assertEquals("RAM fillups must retain both fillups", 2, store.fillups.value.size)

            // 4) Reload fresh store from disk to prove stale async workers did NOT clobber disk files
            val reloaded = TripHistoryStore(dir, asyncScope = null)
            try {
                assertEquals("Disk history must retain both trips", 2, reloaded.history.value.trips.size)
                assertEquals(setOf(10.0, 50.0), reloaded.history.value.trips.map { it.distanceKm }.toSet())
                assertEquals("Disk fillups must retain both fillups", 2, reloaded.fillups.value.size)
                assertEquals(setOf(10_000.0, 10_500.0), reloaded.fillups.value.map { it.odometerKm }.toSet())
            } finally {
                reloaded.close()
            }
        } finally {
            store.close()
            scope.cancel()
        }
    }
}
