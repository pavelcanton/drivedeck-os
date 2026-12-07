package tools.hulauncher

import android.app.PendingIntent
import android.content.ComponentCallbacks2
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.media.session.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.TileDiskCache
import tools.hulauncher.domain.MapFrustumCuller
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.RouteSnapResult
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.service.MediaNotificationListener
import tools.hulauncher.service.MediaPublishDedupeGate
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SafetyCoPilotRuntime
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.map.MapRouteOverlayRenderer
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos

/**
 * Wave 4 Phase 4.3B mechanical RED->GREEN regression suite covering:
 * PERF-003, PERF-004, PERF-005, PERF-006, PERF-007, PERF-008.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Phase43BPerfRuntimeTest {

    private class FakeCacheContext(private val baseDir: File) : ContextWrapper(null) {
        override fun getCacheDir(): File = File(baseDir, "app_cache").apply { mkdirs() }
        override fun getApplicationContext() = this
    }

    private fun resolveAppDir(): File {
        val candidates = listOf(File("app"), File("."))
        return candidates.firstOrNull { File(it, "src/main/java/tools/hulauncher").isDirectory }
            ?: error("Could not resolve app directory from cwd=${File("").absolutePath}")
    }

    private fun allocateStubBitmap(): Bitmap {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val alloc = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private fun allocateStubPendingIntent(): PendingIntent {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val alloc = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, PendingIntent::class.java) as PendingIntent
    }

    private fun buildCurvedRoute(pointCount: Int, startLat: Double = 55.354968, startLon: Double = 86.087314): DoubleArray {
        val coords = DoubleArray(pointCount * 2)
        for (i in 0 until pointCount) {
            val t = i.toDouble() / (pointCount - 1).coerceAtLeast(1)
            coords[i * 2] = startLat - t * 0.35 + kotlin.math.sin(t * 24.0) * 0.012
            coords[i * 2 + 1] = startLon - t * 3.15 + kotlin.math.cos(t * 18.0) * 0.015
        }
        return coords
    }

    // -------------------------------------------------------------------------
    // PERF-003: MediaNotificationListener memory trim, takeoverGen recovery,
    //           package lastUpdateTime navIconCache key, TYPE_BITMAP tick
    //           preservation, and bounded latest-wins icon decode worker
    // -------------------------------------------------------------------------

    @Test
    fun perf003_mediaListenerTrimMemoryTakeoverGenNavKeyPreserveBitmapAndBoundedWorker() {
        // 1. MediaNotificationListener MUST override onTrimMemory(Int) and onLowMemory(); LacettiApp overrides onLowMemory()
        val listenerTrimMethod = MediaNotificationListener::class.java.declaredMethods.firstOrNull {
            it.name == "onTrimMemory" && it.parameterCount == 1
        }
        val listenerLowMemMethod = MediaNotificationListener::class.java.declaredMethods.firstOrNull {
            it.name == "onLowMemory" && it.parameterCount == 0
        }
        val appLowMemMethod = LacettiApp::class.java.declaredMethods.firstOrNull {
            it.name == "onLowMemory" && it.parameterCount == 0
        }
        assertNotNull("MediaNotificationListener must override onTrimMemory(Int)", listenerTrimMethod)
        assertNotNull("MediaNotificationListener must override onLowMemory()", listenerLowMemMethod)
        assertNotNull("LacettiApp must override onLowMemory()", appLowMemMethod)

        val shouldEvictMethod = MediaNotificationListener.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("shouldEvictCachesOnTrimMemory") && it.parameterCount == 1
        }
        assertNotNull("MediaNotificationListener.Companion must expose shouldEvictCachesOnTrimMemory(Int)", shouldEvictMethod)
        shouldEvictMethod!!.isAccessible = true
        assertFalse(shouldEvictMethod.invoke(MediaNotificationListener.Companion, ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) as Boolean)
        assertTrue(shouldEvictMethod.invoke(MediaNotificationListener.Companion, ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) as Boolean)
        assertTrue(shouldEvictMethod.invoke(MediaNotificationListener.Companion, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) as Boolean)
        assertTrue(shouldEvictMethod.invoke(MediaNotificationListener.Companion, ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) as Boolean)
        assertTrue(shouldEvictMethod.invoke(MediaNotificationListener.Companion, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) as Boolean)
        assertTrue(shouldEvictMethod.invoke(MediaNotificationListener.Companion, ComponentCallbacks2.TRIM_MEMORY_COMPLETE) as Boolean)

        // Negative criterion: NEVER recycle bitmaps still referenced by Compose UI frames
        val listenerSrc = File(resolveAppDir(), "src/main/java/tools/hulauncher/service/MediaNotificationListener.kt")
            .readText(StandardCharsets.UTF_8)
        assertFalse("Must never recycle cachedScaledArt", listenerSrc.contains("cachedScaledArt?.recycle()"))
        assertFalse("Must never recycle navIconCache entries", listenerSrc.contains("navIconCache") && listenerSrc.contains("entryRemoved") && listenerSrc.contains(".recycle()"))

        // 2. NavMediaHub.trimBitmaps() MUST bump sessionTakeoverGen and support resume artwork resync
        val hub = NavMediaHub()
        val artBmp = allocateStubBitmap()
        val gate = MediaPublishDedupeGate<String>()
        val ctrl = "ru.yandex.music#session"
        val genBefore = hub.currentTakeoverGeneration()
        val accepted = hub.updateMediaSessionInternalAccepted(
            transport = null,
            hasSession = true,
            title = "Ночная трасса",
            artist = "Сибирь",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = artBmp
        )
        assertTrue(accepted)
        gate.onPublishResult(ctrl, PlaybackState.STATE_PLAYING, genBefore, accepted)
        assertTrue(hub.media.value.artwork === artBmp)
        assertTrue("Before trim, dedupe gate skips unchanged state", gate.shouldSkip(ctrl, PlaybackState.STATE_PLAYING, hub.currentTakeoverGeneration()))

        hub.trimBitmaps()
        assertNull("trimBitmaps must clear artwork", hub.media.value.artwork)
        val genAfter = hub.currentTakeoverGeneration()
        assertTrue("trimBitmaps must bump sessionTakeoverGen so album art recovers (before=$genBefore, after=$genAfter)", genAfter > genBefore)
        assertFalse("After trimBitmaps, dedupe gate must allow immediate republish", gate.shouldSkip(ctrl, PlaybackState.STATE_PLAYING, genAfter))

        val setResyncCb = NavMediaHub::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("setMediaResyncCallback") && it.parameterCount == 1
        }
        val reqResync = NavMediaHub::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("requestMediaResyncIfArtworkMissing") && it.parameterCount == 0
        }
        assertNotNull("NavMediaHub must expose setMediaResyncCallback", setResyncCb)
        assertNotNull("NavMediaHub must expose requestMediaResyncIfArtworkMissing", reqResync)
        setResyncCb!!.isAccessible = true
        reqResync!!.isAccessible = true
        val resyncCalls = AtomicInteger(0)
        setResyncCb.invoke(hub, { resyncCalls.incrementAndGet(); Unit })
        reqResync.invoke(hub)
        assertEquals("Missing artwork on active session must trigger resume resync", 1, resyncCalls.get())
        // Once artwork is restored, resume resync must be a no-op
        hub.updateMediaSessionInternalAccepted(
            transport = null, hasSession = true, title = "Ночная трасса", artist = "Сибирь",
            sourcePackage = "ru.yandex.music", isPlaying = true, artwork = artBmp
        )
        reqResync.invoke(hub)
        assertEquals("Present artwork must not trigger redundant resync", 1, resyncCalls.get())

        // 3. navIconCache key MUST include PackageInfo.lastUpdateTime
        val buildKeyMethod = MediaNotificationListener.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("buildNavResourceCacheKey") && it.parameterCount == 4
        }
        assertNotNull("MediaNotificationListener.Companion must expose buildNavResourceCacheKey(resPkg, fallbackPkg, resId, lastUpdateTime)", buildKeyMethod)
        buildKeyMethod!!.isAccessible = true
        val k1 = buildKeyMethod.invoke(MediaNotificationListener.Companion, "ru.yandex.yandexmaps", "ru.yandex.yandexmaps", 0x7f080011, 1000L) as? String
        val k2 = buildKeyMethod.invoke(MediaNotificationListener.Companion, "ru.yandex.yandexmaps", "ru.yandex.yandexmaps", 0x7f080011, 2000L) as? String
        assertNotNull(k1)
        assertNotNull(k2)
        assertNotEquals("Different lastUpdateTime must produce distinct navIconCache keys", k1, k2)
        assertTrue("Cache key must embed lastUpdateTime", k1!!.contains("1000") && k2!!.contains("2000"))
        assertNull("resId == 0 must return null key", buildKeyMethod.invoke(MediaNotificationListener.Companion, "ru.yandex.yandexmaps", "ru.yandex.yandexmaps", 0, 1000L))

        // 4. Preserve active maneuver bitmap during same-maneuver distance ticks (TYPE_BITMAP), clear on maneuver change
        val shouldPreserve = MediaNotificationListener.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("shouldPreserveNavBitmapOnTick") && it.parameterCount == 4
        }
        assertNotNull("MediaNotificationListener.Companion must expose shouldPreserveNavBitmapOnTick", shouldPreserve)
        shouldPreserve!!.isAccessible = true
        val instr200 = NavInstruction("↱", "200 м", "ул. Кирова", "5 мин")
        val instr150 = NavInstruction("↱", "150 м", "ул. Кирова", "5 мин")
        val instrLeft = NavInstruction("↰", "50 м", "ул. Кирова", "4 мин")
        val instrOtherStreet = NavInstruction("↱", "150 м", "пр. Ленина", "5 мин")
        assertTrue(shouldPreserve.invoke(MediaNotificationListener.Companion, "k1", "k1", instr200, instr150) as Boolean)
        assertFalse(shouldPreserve.invoke(MediaNotificationListener.Companion, "k1", "k1", instr200, instrLeft) as Boolean)
        assertFalse(shouldPreserve.invoke(MediaNotificationListener.Companion, "k1", "k1", instr200, instrOtherStreet) as Boolean)
        assertFalse(shouldPreserve.invoke(MediaNotificationListener.Companion, "k1", "k2", instr200, instr150) as Boolean)
        assertFalse(shouldPreserve.invoke(MediaNotificationListener.Companion, null, "k1", instr200, instr150) as Boolean)

        val updatePreserving = NavMediaHub::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("updateNavPreservingBitmapWithEpoch") && it.parameterCount == 2
        }
        assertNotNull("NavMediaHub must expose updateNavPreservingBitmapWithEpoch(instruction, intent)", updatePreserving)
        updatePreserving!!.isAccessible = true
        val navBmp = allocateStubBitmap()
        val navIntent = allocateStubPendingIntent()
        val ep1 = hub.updateNavWithEpoch(instr200, navBmp, navIntent)
        assertTrue(hub.navManeuverBitmap.value === navBmp)
        val ep2 = updatePreserving.invoke(hub, instr150, navIntent) as Long
        assertTrue("Epoch must advance strictly on preserving tick", ep2 > ep1)
        assertEquals(instr150, hub.nav.value)
        assertTrue("Active maneuver bitmap must NOT blank to null on same-maneuver distance tick", hub.navManeuverBitmap.value === navBmp)

        // 5. Bounded latest-wins icon decode worker (drops superseded bursts without unbounded queue growth)
        val workerCls = runCatching { Class.forName("tools.hulauncher.service.LatestWinsSerialExecutor") }.getOrNull()
        assertNotNull("Bounded LatestWinsSerialExecutor must exist in tools.hulauncher.service", workerCls)
        val worker = workerCls!!.getDeclaredConstructor(String::class.java).apply { isAccessible = true }.newInstance("TestNotifIcon")
        val submitLatest = workerCls.getDeclaredMethod("submitLatest", Runnable::class.java).apply { isAccessible = true }
        val shutdown = workerCls.getDeclaredMethod("shutdown").apply { isAccessible = true }
        val executed = CopyOnWriteArrayList<Int>()
        val task1Started = CountDownLatch(1)
        val releaseTask1 = CountDownLatch(1)
        val lastDone = CountDownLatch(1)
        try {
            submitLatest.invoke(worker, Runnable {
                executed.add(1)
                task1Started.countDown()
                releaseTask1.await(5, TimeUnit.SECONDS)
            })
            assertTrue("Task 1 must start promptly", task1Started.await(5, TimeUnit.SECONDS))
            for (i in 2..50) {
                submitLatest.invoke(worker, Runnable { executed.add(i) })
            }
            submitLatest.invoke(worker, Runnable {
                executed.add(51)
                lastDone.countDown()
            })
            releaseTask1.countDown()
            assertTrue("Latest task 51 must complete promptly", lastDone.await(5, TimeUnit.SECONDS))
            assertEquals("Latest-wins worker must run task #1 and latest #51 only (drop superseded burst 2..50)", listOf(1, 51), executed.toList())
        } finally {
            releaseTask1.countDown()
            shutdown.invoke(worker)
        }
    }

    // -------------------------------------------------------------------------
    // PERF-004: TileDiskCache amortized byte budget + single-flight off-critical-path prune
    // -------------------------------------------------------------------------

    @Test
    fun perf004_tileDiskCacheSkipsFullDirWalkWhenSafelyBelow256MbCapAndEnforcesCap() {
        val tempDir = Files.createTempDirectory("perf004-disk-budget").toFile()
        try {
            val root = File(tempDir, "cache").apply { mkdirs() }
            val payload = ByteArray(1024) { (it and 0xFF).toByte() }
            // Seed 120 tiles (~120 KiB << 256 MiB cap)
            for (i in 0 until 120) {
                File(root, "12/${i / 20}/${i % 20}.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(payload)
                }
            }
            val cache = TileDiskCache(
                appContext = FakeCacheContext(tempDir),
                usableSpaceProvider = { 512L * 1024L * 1024L }
            )
            cache.initForTesting(root, isExternal = false)
            cache.pruneIfNeeded() // calibrate byte budget (~120 KiB << 256 MiB)

            // Plant a stale .tmp sentinel in an unrelated zoom dir AFTER calibration.
            // If write #50 still triggers a full-directory pruneDirectory() walk under cap, this file disappears!
            val staleSentinel = File(root, "10/1/walk_detector.tmp").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3))
                setLastModified(System.currentTimeMillis() - 300_000L)
            }
            assertTrue(staleSentinel.isFile)

            for (i in 0 until 60) {
                assertTrue("writeAtomic #$i must succeed", cache.writeAtomic(14, 100 + i, 200, payload))
            }
            assertTrue(
                "writeAtomic #50 must skip full O(N) directory walk when ~180 KiB << 256 MiB cap",
                staleSentinel.isFile
            )
            // Explicit pruneIfNeeded() still performs full walk & reaps stale .tmp
            cache.pruneIfNeeded()
            assertFalse("Explicit pruneIfNeeded must still reap stale .tmp files", staleSentinel.exists())

            // Verify single-flight off-critical-path prune + strict byte cap enforcement using small 16 KiB cap
            val cappedRoot = File(tempDir, "capped_cache").apply { mkdirs() }
            val scheduledPrunes = CopyOnWriteArrayList<Runnable>()
            val budgetCtor = TileDiskCache::class.java.declaredConstructors.firstOrNull {
                it.parameterCount == 7 && !it.isSynthetic
            }
            assertNotNull("TileDiskCache must support configurable maxCacheBytes & off-critical-path prune executor", budgetCtor)
            budgetCtor!!.isAccessible = true
            val cappedCache = budgetCtor.newInstance(
                FakeCacheContext(tempDir),
                { System.nanoTime() / 1_000_000L },
                { _: File -> 512L * 1024L * 1024L },
                32L * 1024L * 1024L,
                TileDiskCache.MAX_PRUNE_SCAN_FILES,
                16_384L, // 16 KiB test cap
                { r: Runnable -> scheduledPrunes.add(r); Unit }
            ) as TileDiskCache
            cappedCache.initForTesting(cappedRoot, isExternal = false)

            // Write 17 x 1 KiB tiles (just over 16 KiB cap, below hard overflow) -> triggers single-flight async prune
            for (i in 0 until 17) {
                assertTrue(cappedCache.writeAtomic(14, 1, i, payload))
            }
            assertEquals("Single-flight guard must schedule at most 1 concurrent off-critical-path prune", 1, scheduledPrunes.size)
            scheduledPrunes[0].run()
            val bytesAfterAsyncPrune = cappedRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".png") }.sumOf { it.length() }
            assertTrue("Async single-flight prune must enforce cap (got $bytesAfterAsyncPrune > 16384)", bytesAfterAsyncPrune <= 16_384L)

            // Sustained flood without draining async queue must STILL never grow unbounded past cap
            scheduledPrunes.clear()
            for (i in 100 until 140) {
                assertTrue(cappedCache.writeAtomic(14, 2, i, payload))
            }
            val bytesUnderFlood = cappedRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".png") }.sumOf { it.length() }
            assertTrue("Hard cap safety backstop must prevent unbounded growth (got $bytesUnderFlood)", bytesUnderFlood <= 24_576L)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // PERF-005: TileDiskCache O(1) in-memory cached-key index/filter
    // -------------------------------------------------------------------------

    @Test
    fun perf005_tileDiskCacheInMemoryKeyIndexEliminatesMissSyscallsAndInvalidatesOnDeleteAndPrune() {
        val tempDir = Files.createTempDirectory("perf005-key-index").toFile()
        try {
            val root = File(tempDir, "cache").apply { mkdirs() }
            val cache = TileDiskCache(
                appContext = FakeCacheContext(tempDir),
                usableSpaceProvider = { 512L * 1024L * 1024L }
            )
            cache.initForTesting(root, isExternal = false)

            val cachedBytes = byteArrayOf(11, 22, 33, 44, 55)
            assertTrue(cache.writeAtomic(14, 10, 10, cachedBytes))
            assertArrayEquals("Cached tile must still hit with exact bytes", cachedBytes, cache.read(14, 10, 10))

            // Create an out-of-band file at the SAME zoom z=14 (where zoom bit 14 IS set!).
            // Without an in-memory key index, read(14, 99, 99) hits /sdcard with 5 NOFOLLOW_LINKS syscalls and returns it.
            // With O(1) in-memory key index, read(14, 99, 99) short-circuits in O(1) memory with 0 syscalls -> null!
            val outOfBand = File(root, "14/99/99.png").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(77, 88, 99))
            }
            assertNull("Unindexed sibling at active zoom z=14 must short-circuit in O(1) memory without disk stat", cache.read(14, 99, 99))

            // Rescan syncs the index so pre-existing / newly discovered tiles read cleanly
            cache.rescanZoomIndex()
            assertArrayEquals("After rescanZoomIndex, disk tile must read cleanly", byteArrayOf(77, 88, 99), cache.read(14, 99, 99))
            // After zoom 14 is lazily indexed, another unindexed sibling STILL skips disk in O(1)
            File(root, "14/99/101.png").apply { writeBytes(byteArrayOf(1, 2)) }
            assertNull("Sibling added out-of-band after lazy zoom scan must skip disk in O(1)", cache.read(14, 99, 101))

            // deleteCorrupt must invalidate the in-memory key index entry
            assertTrue(cache.deleteCorrupt(14, 10, 10))
            assertNull(cache.read(14, 10, 10))
            File(root, "14/10/10.png").writeBytes(cachedBytes)
            assertNull("deleteCorrupt must invalidate in-memory key index so unindexed recreate short-circuits", cache.read(14, 10, 10))

            // pruneIfNeeded must refresh/invalidate removed keys
            outOfBand.delete()
            cache.pruneIfNeeded()
            outOfBand.writeBytes(byteArrayOf(77, 88, 99))
            assertNull("pruneIfNeeded must invalidate removed keys in memory index", cache.read(14, 99, 99))

            // Fresh init on pre-populated directory preserves disk-cache override precedence on first read
            val restartDir = File(tempDir, "restart_cache").apply { mkdirs() }
            val persistedBytes = byteArrayOf(5, 4, 3, 2, 1)
            File(restartDir, "13/50/60.png").apply { parentFile?.mkdirs(); writeBytes(persistedBytes) }
            cache.initForTesting(restartDir, isExternal = true)
            assertArrayEquals("Pre-existing disk cache tile must override embedded tiles after restart", persistedBytes, cache.read(13, 50, 60))
            assertNull("Miss at pre-populated zoom must still return null", cache.read(13, 50, 61))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // PERF-006: MapRouteOverlayRenderer 64-vertex zoom-0 block AABB culling
    //           + single wrapTileDeltaX + bit-identical clipped segments
    // -------------------------------------------------------------------------

    @Test
    fun perf006_mapRouteOverlayRendererPrecomputes64VertexBlockAabbsAndMatchesFullScanBitForBit() {
        val renderer = MapRouteOverlayRenderer(density = 1.33f)
        val blockAabbsField = MapRouteOverlayRenderer::class.java.declaredFields.firstOrNull {
            it.name == "cachedBlockAabbs"
        }
        assertNotNull("MapRouteOverlayRenderer must precompute cachedBlockAabbs in ensureZoom0Cache()", blockAabbsField)
        blockAabbsField!!.isAccessible = true

        val collectMethod = MapRouteOverlayRenderer::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("collectClippedPolylineSegmentsForTest")
        }
        assertNotNull("MapRouteOverlayRenderer must expose collectClippedPolylineSegmentsForTest for bit-identical parity verification", collectMethod)
        collectMethod!!.isAccessible = true

        fun runParityScenario(
            label: String,
            coords: DoubleArray,
            zoom: Int,
            centerLat: Double,
            centerLon: Double,
            quad: FloatArray,
            requireHighCullRate: Boolean
        ) {
            val anchorX = 640f
            val anchorY = 468f
            val tilePx = 340f
            val centerXy = DoubleArray(2)
            TileCoordMath.latLonToTileInto(centerLat, centerLon, zoom.toDouble(), centerXy)

            val fullSegs = collectMethod.invoke(
                renderer, coords, 0, coords.size / 2 - 1, zoom, centerXy[0], centerXy[1],
                anchorX, anchorY, tilePx, quad, 16f * renderer.strokeDensity, false
            ) as FloatArray
            val culledSegs = collectMethod.invoke(
                renderer, coords, 0, coords.size / 2 - 1, zoom, centerXy[0], centerXy[1],
                anchorX, anchorY, tilePx, quad, 16f * renderer.strokeDensity, true
            ) as FloatArray

            val blockAabbs = blockAabbsField.get(renderer) as DoubleArray
            val expectedBlocks = ((coords.size / 2 - 2) / 64) + 1
            assertEquals("$label: expected $expectedBlocks 64-vertex block AABBs", expectedBlocks * 4, blockAabbs.size)
            assertTrue("$label: scenario must produce visible clipped segments", fullSegs.size >= 4)
            assertEquals("$label: culled vs full segment count mismatch", fullSegs.size, culledSegs.size)
            for (i in fullSegs.indices) {
                assertEquals(
                    "$label: float bit mismatch at index $i (full=${fullSegs[i]}, culled=${culledSegs[i]})",
                    fullSegs[i].toRawBits(),
                    culledSegs[i].toRawBits()
                )
            }
            if (requireHighCullRate) {
                val statsMethod = MapRouteOverlayRenderer::class.java.declaredMethods.firstOrNull {
                    it.name.startsWith("lastCulledBlockCountForTest")
                }
                assertNotNull("MapRouteOverlayRenderer must expose lastCulledBlockCountForTest", statsMethod)
                statsMethod!!.isAccessible = true
                val culledBlocks = statsMethod.invoke(renderer) as Int
                assertTrue(
                    "$label: expected >= 75% of $expectedBlocks blocks culled, got $culledBlocks",
                    culledBlocks * 4 >= expectedBlocks * 3
                )
            }
        }

        // Scenario A: Normal 2D Kemerovo->Novosibirsk 250 km route (N=2,000) at zoom 15
        val highwayCoords = buildCurvedRoute(2_000)
        val midIdx = 1_000
        val quad2d = floatArrayOf(0f, 0f, 1280f, 0f, 1280f, 720f, 0f, 720f)
        runParityScenario("Normal 2D", highwayCoords, 15, highwayCoords[midIdx * 2], highwayCoords[midIdx * 2 + 1], quad2d, requireHighCullRate = true)

        // Scenario B: 44-degree 3D tilted & rotated viewport (bearing 137 deg)
        val quad3d = MapFrustumCuller.projectScreenCornersToMapPlane(1280f, 720f, 640f, 468f, tiltDeg = 44f, bearingDeg = 137f)
        runParityScenario("44-deg 3D tilted", highwayCoords, 15, highwayCoords[midIdx * 2], highwayCoords[midIdx * 2 + 1], quad3d, requireHighCullRate = true)

        // Scenario C: +/-180-deg antimeridian crossing route (55.0, +179.4 -> -179.4, N=512)
        val antiCoords = DoubleArray(512 * 2)
        for (i in 0 until 512) {
            val f = i.toDouble() / 511.0
            antiCoords[i * 2] = 55.0 + kotlin.math.sin(f * 6.0) * 0.02
            antiCoords[i * 2 + 1] = TileCoordMath.wrapLon(179.4 + f * 1.2)
        }
        runParityScenario("Antimeridian +179.95", antiCoords, 12, 55.0, 179.95, quad2d, requireHighCullRate = false)
        runParityScenario("Antimeridian -179.95", antiCoords, 12, 55.0, -179.95, quad3d, requireHighCullRate = false)

        // clearCache resets cachedBlockAabbs too
        renderer.clearCache()
        assertEquals(0, (blockAabbsField.get(renderer) as DoubleArray).size)
    }

    // -------------------------------------------------------------------------
    // PERF-007: RouteRepository stationary 1 Hz no-op + local-window snapToRoute parity
    // -------------------------------------------------------------------------

    @Test
    fun perf007_routeRepositorySkipsStationaryStateFlowEmissionsAndSnapToRouteLocalWindowParity() = runTest {
        val tempDir = Files.createTempDirectory("perf007-route").toFile()
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val monoClock = AtomicLong(1_000L)
        val epochClock = AtomicLong(1_700_000_000_000L)
        try {
            val coords = buildCurvedRoute(120)
            val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
            val initial = ActiveRouteState.Active(
                label = "Трасса Р-255",
                destLat = coords[coords.size - 2],
                destLon = coords[coords.size - 1],
                coordsLatLon = coords,
                cumDistMeters = cum,
                totalDistMeters = cum.last().toDouble(),
                remainingDistMeters = cum.last().toDouble(),
                etaSeconds = 3600,
                remainingEtaSeconds = 3600,
                progressSegmentIndex = 0,
                isOfflineFallback = false,
                isOffRoute = false,
                updatedAtMs = epochClock.get()
            )
            File(tempDir, "active_route.json").writeText(RouteRepository.encodeRouteJson(initial), StandardCharsets.UTF_8)

            val repo = RouteRepository(
                filesDir = tempDir,
                scope = ioScope,
                nowMonoMs = { monoClock.get() },
                nowEpochMs = { epochClock.get() }
            )
            try {
                runBlocking { repo.awaitInitialRestoreForTest() }
                assertTrue(repo.activeRoute.value is ActiveRouteState.Active)

                // Settle first fix on vertex 10
                val fixLat = coords[10 * 2]
                val fixLon = coords[10 * 2 + 1]
                epochClock.addAndGet(1_000L)
                repo.onLocationFix(fixLat, fixLon, monoMs = 2_000L)
                val settled = repo.activeRoute.value as ActiveRouteState.Active
                val settledUpdatedAt = settled.updatedAtMs

                val emissions = CopyOnWriteArrayList<ActiveRouteState>()
                val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
                    repo.activeRoute.drop(1).collect { emissions.add(it) }
                }

                // Feed 60 stationary 1 Hz GPS fixes at the same coordinate while epoch clock ticks every second
                for (sec in 1..60) {
                    epochClock.addAndGet(1_000L)
                    repo.onLocationFix(fixLat, fixLon, monoMs = 2_000L + sec * 1_000L)
                }
                assertEquals(
                    "60 stationary 1 Hz GPS fixes MUST produce 0 redundant ActiveRouteState emissions",
                    0,
                    emissions.size
                )
                assertEquals(
                    "updatedAtMs must stay unchanged when no geometric/ETA/off-route state changed",
                    settledUpdatedAt,
                    (repo.activeRoute.value as ActiveRouteState.Active).updatedAtMs
                )

                // Moving forward along route emits immediately
                epochClock.addAndGet(1_000L)
                repo.onLocationFix(coords[25 * 2], coords[25 * 2 + 1], monoMs = 70_000L)
                assertEquals("Geometric progress must emit immediately", 1, emissions.size)
                val moved = repo.activeRoute.value as ActiveRouteState.Active
                assertTrue(moved.progressSegmentIndex > settled.progressSegmentIndex)
                assertTrue(moved.remainingDistMeters < settled.remainingDistMeters)

                // Off-route excursion (150 m north) emits immediately
                epochClock.addAndGet(1_000L)
                repo.onLocationFix(coords[25 * 2] + 0.002, coords[25 * 2 + 1], monoMs = 71_000L)
                assertEquals("Off-route transition must emit immediately", 2, emissions.size)
                assertTrue((repo.activeRoute.value as ActiveRouteState.Active).isOffRoute)

                collectJob.cancel()
            } finally {
                repo.close()
            }
        } finally {
            ioScope.cancel()
            tempDir.deleteRecursively()
        }

        // Part B: RouteGeometryMath.snapToRoute 5-arg local-window overload bit-identical parity
        val snapHintMethod = RouteGeometryMath::class.java.declaredMethods.firstOrNull {
            it.name == "snapToRoute" && it.parameterCount == 5
        }
        assertNotNull("RouteGeometryMath must expose 5-arg snapToRoute(..., hintSegmentIndex)", snapHintMethod)
        snapHintMethod!!.isAccessible = true

        fun assertSnapBitIdentical(label: String, coords: DoubleArray, cum: FloatArray, lat: Double, lon: Double, hint: Int) {
            val expected = RouteGeometryMath.snapToRoute(coords, cum, lat, lon)
            val actual = snapHintMethod.invoke(RouteGeometryMath, coords, cum, lat, lon, hint) as? RouteSnapResult
            assertEquals("$label: nullability mismatch", expected == null, actual == null)
            if (expected != null && actual != null) {
                assertEquals("$label: segmentIndex mismatch", expected.segmentIndex, actual.segmentIndex)
                assertEquals("$label: snappedLat bits mismatch", expected.snappedLat.toRawBits(), actual.snappedLat.toRawBits())
                assertEquals("$label: snappedLon bits mismatch", expected.snappedLon.toRawBits(), actual.snappedLon.toRawBits())
                assertEquals("$label: dist bits mismatch", expected.distanceToRouteMeters.toRawBits(), actual.distanceToRouteMeters.toRawBits())
                assertEquals("$label: rem bits mismatch", expected.remainingMeters.toRawBits(), actual.remainingMeters.toRawBits())
                assertEquals("$label: isOffRoute mismatch", expected.isOffRoute, actual.isOffRoute)
            }
        }

        // 1) N=1,000 curved highway route: progressive hints, off-route jumps, invalid hints
        val highway = buildCurvedRoute(1_000)
        val highwayCum = RouteGeometryMath.buildCumulativeDistancesMeters(highway)
        var prevHint = 0
        for (idx in 0 until 999 step 17) {
            val qLat = (highway[idx * 2] + highway[(idx + 1) * 2]) * 0.5 + 0.00005
            val qLon = (highway[idx * 2 + 1] + highway[(idx + 1) * 2 + 1]) * 0.5 - 0.00004
            assertSnapBitIdentical("highway prog idx=$idx", highway, highwayCum, qLat, qLon, prevHint)
            prevHint = idx
        }
        // Jump far away from hint (off-route & across route) + negative/OOB hints
        assertSnapBitIdentical("highway jump fwd", highway, highwayCum, highway[850 * 2], highway[850 * 2 + 1], 10)
        assertSnapBitIdentical("highway jump back", highway, highwayCum, highway[5 * 2], highway[5 * 2 + 1], 900)
        assertSnapBitIdentical("highway far off-route", highway, highwayCum, highway[500 * 2] + 0.05, highway[500 * 2 + 1] + 0.05, 500)
        assertSnapBitIdentical("highway hint -1", highway, highwayCum, highway[300 * 2], highway[300 * 2 + 1], -1)
        assertSnapBitIdentical("highway hint OOB", highway, highwayCum, highway[300 * 2], highway[300 * 2 + 1], 50_000)

        // 2) Self-intersecting out-and-back / figure-8 loop where outside-window segment is closer than local window
        val loop = DoubleArray(400 * 2)
        for (i in 0 until 200) {
            loop[i * 2] = 55.35 + i * 0.0002
            loop[i * 2 + 1] = 86.08
        }
        for (i in 0 until 200) {
            loop[(200 + i) * 2] = 55.35 + (199 - i) * 0.0002
            loop[(200 + i) * 2 + 1] = 86.08 + 0.00015 // ~10 m east parallel return leg
        }
        val loopCum = RouteGeometryMath.buildCumulativeDistancesMeters(loop)
        // Car is right on return leg segment 350 (~10 m from outbound segment 49); hint is 49!
        assertSnapBitIdentical("self-intersect return closer", loop, loopCum, loop[350 * 2], loop[350 * 2 + 1], 49)
        // Exact tie between outbound and return legs (midpoint between 86.08 and 86.08015) -> lower index must win
        assertSnapBitIdentical("exact tie lower index", loop, loopCum, loop[50 * 2], 86.08 + 0.000075, 349)

        // 3) +/-180-deg antimeridian route & NaN vertices inside/outside local window
        val anti = RouteGeometryMath.buildGreatCircleFallback(55.0, 179.0, 55.0, -179.0, segments = 120)
        val antiCum = RouteGeometryMath.buildCumulativeDistancesMeters(anti)
        for (i in 0 until 120 step 9) {
            assertSnapBitIdentical("antimeridian i=$i", anti, antiCum, anti[i * 2], anti[i * 2 + 1], (i - 3).coerceAtLeast(0))
        }
        val nanRoute = highway.copyOf()
        nanRoute[20 * 2] = Double.NaN
        nanRoute[600 * 2] = Double.NaN
        assertSnapBitIdentical("nan route", nanRoute, highwayCum, highway[22 * 2], highway[22 * 2 + 1], 20)
    }

    // -------------------------------------------------------------------------
    // PERF-008: TelemetryHub 60s quantized idle moto-hours + SafetyCoPilotRuntime input dedup
    // -------------------------------------------------------------------------

    @Test
    fun perf008_telemetryHubQuantizesIdleMotoHoursTo60sAndSafetyCoPilotDeduplicatesInputs() = runTest {
        val persisted = Collections.synchronizedList(mutableListOf<Pair<Double, Long>>())
        val hub = TelemetryHub(
            initialLat = 55.354968,
            initialLon = 86.087314,
            initialLifetimeGpsKm = 100.0,
            initialLifetimeEngineSec = 0L,
            onPersistLifetimeCounters = { km, sec -> persisted += km to sec }
        )

        val emissions = CopyOnWriteArrayList<TelemetryState>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.state.drop(1).collect { emissions.add(it) }
        }

        // Baseline watchdog tick initializes monotonic clock
        var mono = 1_000L
        hub.checkSignalFreshness(mono)
        emissions.clear()

        // 120 idle 3-second watchdog ticks (6 full minutes = 360 s) with default OBD disabled (null -> counts ignition runtime)
        for (tick in 1..120) {
            mono += 3_000L
            hub.checkSignalFreshness(mono)
        }
        assertEquals(
            "6 idle minutes (120 x 3s ticks) must quantize broadcasts to 6 whole-minute emissions (95% reduction)",
            6,
            emissions.size
        )
        assertEquals(
            listOf(60L, 120L, 180L, 240L, 300L, 360L),
            emissions.map { it.lifetimeEngineSec }
        )
        assertEquals("Persistence must record exact 360s", 360L, persisted.last().second)

        // 5 more 3-second idle ticks (+15 s -> 375 s internal): 0 StateFlow emissions, exact 375 s persisted on sync!
        emissions.clear()
        for (tick in 1..5) {
            mono += 3_000L
            hub.checkSignalFreshness(mono)
        }
        assertEquals("Sub-60s idle ticks must emit 0 broadcasts", 0, emissions.size)
        hub.syncLifetimeCounters()
        assertEquals("syncLifetimeCounters must persist 1-second-exact 375s across restart", 375L, persisted.last().second)

        // Negative criterion: GPS signal-loss & speed-stale transitions MUST emit IMMEDIATELY without waiting for 60s boundary
        hub.onLocationUpdate(55.36, 86.09, 25f, true, 0f, true, 5f, mono + 1_000L, 1_700_000_000_000L, isGpsProvider = true)
        assertTrue(hub.state.value.hasFix)
        assertTrue(hub.state.value.speedKmh > 80.0)
        emissions.clear()
        hub.checkSignalFreshness(mono + 1_000L + TelemetryHub.SIGNAL_LOSS_TIMEOUT_MS + 1L)
        assertEquals("GPS signal loss must emit immediately even mid-minute", 1, emissions.size)
        assertFalse(hub.state.value.hasFix)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        collectJob.cancel()

        // Part B: SafetyCoPilotRuntime deduplicates inputs to only the fields it actually evaluates
        val evalCount = AtomicInteger(0)
        val runtime = SafetyCoPilotRuntime(
            onPlayChime = {},
            clock = {
                evalCount.incrementAndGet()
                10_000L
            }
        )
        val telemetryFlow = MutableStateFlow(TelemetryState(speedKmh = 0.0, hasFix = true))
        val obdFlow = MutableStateFlow(
            ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 85, batteryVolts = 14.0, rpm = 900)
        )
        val prefsFlow = MutableStateFlow(
            LauncherPrefs(safetyAlerts = SafetyAlertsConfig(fatigueIntervalMinutes = 0, hideEditControlsWhileDriving = true))
        )
        val rtJob = runtime.startCollecting(this, telemetryFlow, obdFlow, prefsFlow)
        runCurrent()
        val baseEvals = evalCount.get()
        assertTrue("Initial collection must evaluate once", baseEvals >= 1)

        // Emit 20 telemetry updates changing ONLY fields SafetyCoPilotRuntime does NOT evaluate
        for (i in 1..20) {
            telemetryFlow.value = telemetryFlow.value.copy(
                lat = 55.35 + i * 0.0001,
                lon = 86.08 + i * 0.0001,
                bearingDeg = (i * 15.0) % 360.0,
                continuousBearingDeg = i * 15.0,
                satellitesVisible = i,
                satellitesUsed = i,
                autoZoom = 14 + (i % 4),
                lifetimeGpsKm = 100.0 + i,
                lifetimeEngineSec = i * 60L,
                canHeadlightsOn = (i % 2 == 0)
            )
            runCurrent()
        }
        // Also emit unrelated prefs & OBD changes
        prefsFlow.value = prefsFlow.value.copy(themeOverride = ThemeOverrideMode.NIGHT)
        runCurrent()
        obdFlow.value = obdFlow.value.copy(engineLoadPct = 55)
        runCurrent()
        assertEquals(
            "SafetyCoPilotRuntime must ignore irrelevant telemetry/prefs/OBD field updates",
            baseEvals,
            evalCount.get()
        )

        // Changing speedKmh MUST immediately evaluate and engage Drive-Lock
        telemetryFlow.value = telemetryFlow.value.copy(speedKmh = 45.0)
        runCurrent()
        assertEquals("speedKmh change must immediately evaluate", baseEvals + 1, evalCount.get())
        assertTrue(runtime.state.value.driveLockActive)

        // Changing hasFix MUST immediately evaluate and release Drive-Lock
        telemetryFlow.value = telemetryFlow.value.copy(hasFix = false)
        runCurrent()
        assertEquals("hasFix change must immediately evaluate", baseEvals + 2, evalCount.get())
        assertFalse(runtime.state.value.driveLockActive)
        rtJob.cancel()
    }
}
