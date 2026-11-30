package tools.hulauncher.integration

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.NightTileTinter
import tools.hulauncher.data.OsmTileBackoffGate
import tools.hulauncher.data.OsrmRouteParsed
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.TileDiskCache
import tools.hulauncher.data.TileMissGuard
import tools.hulauncher.data.TilePaletteGate
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.MapFrustumCuller
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.ThemeSource
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TileKey
import tools.hulauncher.domain.TileValidation
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.service.TelemetryHub
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MapTileAndRoutePipelineIntegrationTest {

    @Test
    fun tilePipeline_corruptEvictionAncestorCropPaletteFlipTinterStrideBackoffAndMissGuard() {
        val tempRoot = Files.createTempDirectory("tile-pipeline-test").toFile()
        try {
            val ctx = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
                override fun getCacheDir(): File = tempRoot
            }
            val diskCache = TileDiskCache(appContext = ctx, usableSpaceProvider = { 512L * 1024L * 1024L })
            diskCache.initForTesting(tempRoot, isExternal = false)

            // 1. Frustum cull around Kemerovo (z15) + corrupt PNG / OOM-bomb WebP rejection & eviction
            val kemLat = 55.3549
            val kemLon = 86.0873
            val z = 15
            val (cx, cy) = TileCoordMath.latLonToTileDouble(kemLat, kemLon, z.toDouble())
            val quad = MapFrustumCuller.projectScreenCornersToMapPlane(800f, 480f, 400f, 280f, 35f, 45f)
            val bounds = MapFrustumCuller.computeVisibleBounds(quad, 400f, 280f, cx, cy, 256f, z)
            assertTrue(bounds.minTx <= cx.toInt() && cx.toInt() <= bounds.maxTx)
            assertTrue(bounds.minTy <= cy.toInt() && cy.toInt() <= bounds.maxTy)

            val tx = cx.toInt(); val ty = cy.toInt()
            val corruptPng = ByteArray(600) { 0x42 }
            assertFalse("Corrupt PNG must be rejected", TileValidation.isValidTile(corruptPng))
            assertTrue(diskCache.writeAtomic(z, tx, ty, corruptPng))
            val readCorrupt = diskCache.read(z, tx, ty)
            assertNotNull(readCorrupt)
            assertFalse(TileValidation.isValidTile(readCorrupt))
            assertTrue("deleteCorrupt must evict corrupt tile", diskCache.deleteCorrupt(z, tx, ty))
            assertNull("Evicted corrupt tile must not remain on disk", diskCache.read(z, tx, ty))

            // OOM-bomb WebP (VP8L claiming 2048x2048 > MAX_WEBP_DIMENSION=512)
            val bombWebp = ByteArray(28)
            "RIFF".toByteArray().copyInto(bombWebp, 0)
            bombWebp[4] = 20
            "WEBP".toByteArray().copyInto(bombWebp, 8)
            "VP8L".toByteArray().copyInto(bombWebp, 12)
            bombWebp[16] = 8
            bombWebp[20] = 0x2F
            val bombBits = (2047 and 0x3FFF) or ((2047 and 0x3FFF) shl 14)
            bombWebp[21] = (bombBits and 0xFF).toByte()
            bombWebp[22] = ((bombBits ushr 8) and 0xFF).toByte()
            bombWebp[23] = ((bombBits ushr 16) and 0xFF).toByte()
            bombWebp[24] = ((bombBits ushr 24) and 0xFF).toByte()
            assertFalse("OOM-bomb WebP must fail TileValidation", TileValidation.isValidTile(bombWebp))

            // 2. Ancestor crop rect strictly contains child tile center pixel across z7..z18
            for (childZ in 7..18) {
                val tk = TileCoordMath.latLonToTile(kemLat, kemLon, childZ)
                val cX = tk.x
                val cY = tk.y
                val step = minOf(3, childZ - TileAncestorMath.MIN_ANCESTOR_ZOOM)
                val spec = TileAncestorMath.computeCropSpec(TileKey(childZ, cX, cY), step, 256, 256)
                assertNotNull("z$childZ crop spec null", spec)
                spec!!
                val scale = 1 shl step
                val childCenterInAncX = ((cX and (scale - 1)) + 0.5) * (256.0 / scale)
                val childCenterInAncY = ((cY and (scale - 1)) + 0.5) * (256.0 / scale)
                assertTrue("z$childZ crop X [${spec.left},${spec.right}) misses $childCenterInAncX", childCenterInAncX >= spec.left && childCenterInAncX <= spec.right)
                assertTrue("z$childZ crop Y [${spec.top},${spec.bottom}) misses $childCenterInAncY", childCenterInAncY >= spec.top && childCenterInAncY <= spec.bottom)
            }

            // 3. CAN headlight flip bumps TilePaletteGate & rejects stale Day commit; NightTileTinter stride exact
            val dayDecision = DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlightsOn = false, kemLat, kemLon, utcDayOfYear = 172, utcHours = 6.0, localHourOfDay = 13)
            assertFalse(dayDecision.isNight)
            val paletteGate = TilePaletteGate(initialNight = dayDecision.isNight)
            val dayGen = paletteGate.generation()
            val nightDecision = DayNightController.resolve(ThemeOverrideMode.AUTO, canHeadlightsOn = true, kemLat, kemLon, utcDayOfYear = 172, utcHours = 6.0, localHourOfDay = 13)
            assertTrue(nightDecision.isNight)
            assertEquals(ThemeSource.CAN_BUS, nightDecision.source)

            var cacheClearedOnFlip = false
            assertTrue(paletteGate.flipIfChanged(nightDecision.isNight) { cacheClearedOnFlip = true })
            assertTrue(cacheClearedOnFlip)
            assertFalse("Stale day decode must not commit after night flip", paletteGate.commitIfCurrent(dayGen) { error("Must not commit") })

            // Bit-exact verification of tintRgb565BufferWithStride (packed & padded) vs tintRgb565Pixel across all 65,536 values
            val packed = ShortArray(65_536) { it.toShort() }
            NightTileTinter.tintRgb565BufferWithStride(packed, width = 256, height = 256, rowShorts = 256)
            for (p in 0 until 65_536) {
                assertEquals("Packed pixel $p mismatch", NightTileTinter.tintRgb565Pixel(p), packed[p])
            }
            val w = 32; val h = 16; val stride = 40
            val sentinel = 0x5A5A.toShort()
            val padded = ShortArray(h * stride) { idx ->
                val col = idx % stride
                if (col < w) ((idx * 131) and 0xFFFF).toShort() else sentinel
            }
            val expectedPadded = padded.copyOf()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    expectedPadded[y * stride + x] = NightTileTinter.tintRgb565Pixel(expectedPadded[y * stride + x].toInt())
                }
            }
            NightTileTinter.tintRgb565BufferWithStride(padded, w, h, stride)
            assertTrue("Padded stride tint mismatch or padding corruption", expectedPadded.contentEquals(padded))

            // 4. Wi-Fi -> 4G handover clears client error backoff while preserving HTTP 429 Retry-After
            val gate = OsmTileBackoffGate()
            gate.setInitialOnline(true, networkToken = 100L)
            gate.recordClientError(nowMonoMs = 1_000L)
            gate.recordRateLimit(retryAfterHeader = "45", nowMonoMs = 1_000L)
            assertTrue(gate.isBackedOff(2_000L))
            val canFetchNow = gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 2_000L, networkToken = 200L)
            assertFalse("Active 429 Retry-After must block immediate fetch on Wi-Fi->4G switch", canFetchNow)
            assertTrue("Rate-limit window must survive network switch", gate.isRateLimitBackedOff(2_000L))
            assertFalse("After 429 window expires, client backoff is already cleared", gate.isBackedOff(50_000L))

            // 5. TileMissGuard blocks stale pre-epoch writes after onStorageEpochAdvanced
            val missGuard = TileMissGuard()
            val oldGen = missGuard.currentStorageGeneration()
            val oldNetEpoch = missGuard.currentReconnectEpoch()
            missGuard.onStorageEpochAdvanced()
            assertFalse(missGuard.recordOfflineMissIfCurrent(42L, externalReadyAtStart = true, storageGenAtStart = oldGen))
            assertFalse(missGuard.recordCooldownIfCurrent(42L, untilMonoMs = 99_999L, reconnectEpochAtStart = oldNetEpoch, nowMonoMs = 1_000L, storageGenAtStart = oldGen))
            assertFalse(missGuard.isOfflineMiss(42L))
            assertFalse(missGuard.isInCooldown(42L, 1_000L))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun liveAsyncRoutePipeline_offlineFallbackUpgradeOffRouteRerouteColdRestoreAndArrivalCleanup() = runBlocking {
        val tempDir = Files.createTempDirectory("route-pipeline-test").toFile()
        val routeFile = File(tempDir, "active_route.json")
        val monoClock = AtomicLong(100_000L)
        val epochClock = AtomicLong(1_700_000_000_000L)
        val osrmMode = AtomicInteger(0) // 0=fail (offline fallback), 1=online road route, 2=rerouted road route
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val originLat = 55.3549; val originLon = 86.0873
        val destLat = 55.3650; val destLon = 86.1100
        val hub = TelemetryHub(initialLat = originLat, initialLon = originLon)

        val repo = RouteRepository(
            filesDir = tempDir,
            scope = scope,
            nowMonoMs = { monoClock.get() },
            nowEpochMs = { epochClock.get() },
            osrmFetcher = { fromLat, fromLon, toLat, toLon ->
                when (osrmMode.get()) {
                    0 -> null
                    1 -> OsrmRouteParsed(
                        coordsLatLon = doubleArrayOf(fromLat, fromLon, 55.3600, 86.0980, toLat, toLon),
                        distanceMeters = 2_100.0,
                        durationSeconds = 240
                    )
                    else -> OsrmRouteParsed(
                        coordsLatLon = doubleArrayOf(fromLat, fromLon, 55.3635, 86.1050, toLat, toLon),
                        distanceMeters = 1_650.0,
                        durationSeconds = 190
                    )
                }
            }
        )
        try {
            repo.awaitInitialRestoreForTest()
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)

            // 1. Ingest Yandex shared route while OSRM fails -> offline great-circle fallback + atomic JSON
            val sharedUri = YandexLinkParser.buildYandexMapsRouteUri(originLat, originLon, destLat, destLon)
            assertTrue(repo.ingestSharedTarget(sharedUri, originLat, originLon))

            val offline = withTimeout(5_000L) {
                repo.activeRoute.first { it is ActiveRouteState.Active } as ActiveRouteState.Active
            }
            assertTrue("Expected offline fallback initially", offline.isOfflineFallback)
            awaitScopeChildren(scope)
            assertTrue("active_route.json must be written atomically", routeFile.exists() && routeFile.length() > 0L)

            // 2. TelemetryHub live GPS fix + OSRM comes online -> triggers real async OSRM upgrade
            osrmMode.set(1)
            monoClock.set(140_000L)
            epochClock.set(1_700_000_040_000L)
            hub.onLocationUpdate(55.3560, 86.0900, 12f, true, 45f, true, 6f, monoClock.get(), epochClock.get())
            repo.onLocationFix(hub.state.value.lat, hub.state.value.lon, monoClock.get())

            val upgraded = withTimeout(5_000L) {
                repo.activeRoute.first { it is ActiveRouteState.Active && !it.isOfflineFallback } as ActiveRouteState.Active
            }
            assertFalse("Offline route must upgrade to online OSRM", upgraded.isOfflineFallback)
            assertEquals(2_100.0, upgraded.totalDistMeters, 1.0)
            awaitScopeChildren(scope)

            // 3. >60m off-route GPS fix after cooldown triggers real async OSRM reroute
            osrmMode.set(2)
            monoClock.set(200_000L)
            epochClock.set(1_700_000_100_000L)
            // Shift ~500m north off the road polyline
            hub.onLocationUpdate(55.3645, 86.0980, 14f, true, 90f, true, 6f, monoClock.get(), epochClock.get())
            repo.onLocationFix(hub.state.value.lat, hub.state.value.lon, monoClock.get())

            val rerouted = withTimeout(5_000L) {
                repo.activeRoute.first {
                    it is ActiveRouteState.Active && !it.isOfflineFallback && it.totalDistMeters == 1_650.0
                } as ActiveRouteState.Active
            }
            assertEquals(190, rerouted.etaSeconds)
            assertFalse(rerouted.isOffRoute)
            awaitScopeChildren(scope)

            // 4. Cold-boot second RouteRepository restores the persisted route from active_route.json
            repo.close()
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val repo2 = RouteRepository(
                filesDir = tempDir,
                scope = scope2,
                nowMonoMs = { monoClock.get() },
                nowEpochMs = { epochClock.get() },
                osrmFetcher = { _, _, _, _ -> null }
            )
            try {
                repo2.awaitInitialRestoreForTest()
                val restored = repo2.activeRoute.value as? ActiveRouteState.Active
                assertNotNull("Cold-boot RouteRepository must restore persisted route", restored)
                assertEquals(1_650.0, restored!!.totalDistMeters, 1.0)

                // 5. Arrival within 45m radius clears route and deletes active_route.json
                monoClock.set(260_000L)
                epochClock.set(1_700_000_160_000L)
                hub.onLocationUpdate(destLat, destLon, 2f, true, 90f, true, 5f, monoClock.get(), epochClock.get())
                repo2.onLocationFix(hub.state.value.lat, hub.state.value.lon, monoClock.get())

                withTimeout(5_000L) {
                    repo2.activeRoute.first { it is ActiveRouteState.Idle }
                }
                awaitScopeChildren(scope2)
                assertFalse("active_route.json must be deleted on arrival", routeFile.exists())
            } finally {
                repo2.close()
                scope2.cancel()
            }
        } finally {
            repo.close()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    private suspend fun awaitScopeChildren(scope: CoroutineScope) {
        withTimeout(5_000L) {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
        }
    }
}
