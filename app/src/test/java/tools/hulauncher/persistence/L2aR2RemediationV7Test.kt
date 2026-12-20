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
}
