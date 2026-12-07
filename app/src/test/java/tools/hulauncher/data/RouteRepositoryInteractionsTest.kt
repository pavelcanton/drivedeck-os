package tools.hulauncher.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.RouteGeometryMath
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM interaction suite covering [RouteRepository] OSRM parsing, atomic JSON persistence,
 * strict HTTPS redirect allowlisting, live GPS snapping/arrival/off-route tracking, and lifecycle APIs.
 */
class RouteRepositoryInteractionsTest {

    // Offline-safe pre-cancelled scope so synchronous ingest/reroute state transitions never open real sockets
    private fun noIoScope(): CoroutineScope = CoroutineScope(Job().apply { cancel() })

    private fun restoredOfflineRepo(
        dir: File,
        nowMonoMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
        nowEpochMs: () -> Long = { System.currentTimeMillis() }
    ): RouteRepository {
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return RouteRepository(dir, s, nowMonoMs, nowEpochMs).also {
            runBlocking { withTimeout(5_000L) { it.awaitInitialRestoreForTest() } }
            s.cancel()
        }
    }

    private fun buildKemerovoEastWestRoute(
        label: String = "Кемерово Центр",
        isOffline: Boolean = false,
        etaSeconds: Int = 120
    ): ActiveRouteState.Active {
        // ~1.01 km straight east-west corridor at lat 55.3550 from lon 86.0800 -> 86.0880 -> 86.0960
        val coords = doubleArrayOf(
            55.3550, 86.0800,
            55.3550, 86.0880,
            55.3550, 86.0960
        )
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
        val total = cum.last().toDouble()
        return ActiveRouteState.Active(
            label = label,
            destLat = 55.3550,
            destLon = 86.0960,
            coordsLatLon = coords,
            cumDistMeters = cum,
            totalDistMeters = total,
            remainingDistMeters = total,
            etaSeconds = etaSeconds,
            remainingEtaSeconds = etaSeconds,
            progressSegmentIndex = 0,
            isOfflineFallback = isOffline,
            isOffRoute = false,
            updatedAtMs = 1_700_000_000_000L
        )
    }

    private fun writePersistedRoute(dir: File, state: ActiveRouteState.Active): File =
        File(dir, "active_route.json").apply {
            writeText(RouteRepository.encodeRouteJson(state))
        }

    // Standard Google Polyline5 vector: (38.5, -120.2), (40.7, -120.95), (43.252, -126.453)
    private val samplePolyline5 = "_p~iF~ps|U_ulLnnqC_mqNvxq`@"

    // -------------------------------------------------------------------------
    // 1. parseOsrmRouteJson (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun parseOsrmRouteJson_parsesValidDrivingRoutePolylineDistanceAndDuration() {
        val json = JSONObject().apply {
            put("code", "Ok")
            put(
                "routes",
                JSONArray().put(
                    JSONObject().apply {
                        put("geometry", samplePolyline5)
                        put("distance", 12_450.5)
                        put("duration", 920.6)
                    }
                )
            )
        }.toString()

        val parsed = RouteRepository.parseOsrmRouteJson(json)
        assertNotNull(parsed)
        assertEquals(6, parsed!!.coordsLatLon.size)
        assertEquals(38.5, parsed.coordsLatLon[0], 1e-5)
        assertEquals(-120.2, parsed.coordsLatLon[1], 1e-5)
        assertEquals(43.252, parsed.coordsLatLon[4], 1e-5)
        assertEquals(-126.453, parsed.coordsLatLon[5], 1e-5)
        assertEquals(12_450.5, parsed.distanceMeters, 1e-6)
        assertEquals(921, parsed.durationSeconds)

        // Case-insensitive "ok" accepted
        val lowerOk = RouteRepository.parseOsrmRouteJson(json.replace("\"Ok\"", "\"ok\""))
        assertEquals(parsed, lowerOk)
    }

    @Test
    fun parseOsrmRouteJson_enforcesDistancePositiveAndZeroDurationBoundaries() {
        fun makeJson(dist: Double, dur: Double): String = JSONObject().apply {
            put("code", "Ok")
            put(
                "routes",
                JSONArray().put(
                    JSONObject().apply {
                        put("geometry", samplePolyline5)
                        put("distance", dist)
                        put("duration", dur)
                    }
                )
            )
        }.toString()

        // Zero duration valid, rounds properly
        val zeroDur = RouteRepository.parseOsrmRouteJson(makeJson(15.0, 0.0))
        assertNotNull(zeroDur)
        assertEquals(0, zeroDur!!.durationSeconds)
        assertEquals(0, RouteRepository.parseOsrmRouteJson(makeJson(15.0, 0.4))!!.durationSeconds)
        assertEquals(1, RouteRepository.parseOsrmRouteJson(makeJson(15.0, 0.6))!!.durationSeconds)

        // Zero/negative distance or negative duration rejected
        assertNull(RouteRepository.parseOsrmRouteJson(makeJson(0.0, 10.0)))
        assertNull(RouteRepository.parseOsrmRouteJson(makeJson(-1.0, 10.0)))
        assertNull(RouteRepository.parseOsrmRouteJson(makeJson(100.0, -0.1)))
    }

    @Test
    fun parseOsrmRouteJson_rejectsMalformedNonOkEmptyCorruptPolylineAndOversize() {
        assertNull(RouteRepository.parseOsrmRouteJson(""))
        assertNull(RouteRepository.parseOsrmRouteJson("   "))
        assertNull(RouteRepository.parseOsrmRouteJson("{malformed"))
        assertNull(RouteRepository.parseOsrmRouteJson("""{"code":"NoRoute","routes":[]}"""))
        assertNull(RouteRepository.parseOsrmRouteJson("""{"code":"Ok","routes":[]}"""))
        assertNull(RouteRepository.parseOsrmRouteJson("""{"code":"Ok"}"""))

        // Single-point polyline (< 4 doubles) rejected
        val onePoint = """{"code":"Ok","routes":[{"geometry":"_p~iF~ps|U","distance":100.0,"duration":10.0}]}"""
        assertNull(RouteRepository.parseOsrmRouteJson(onePoint))

        // Corrupt non-polyline ASCII char (< 63) rejected
        val badPoly = """{"code":"Ok","routes":[{"geometry":"!!!bad","distance":100.0,"duration":10.0}]}"""
        assertNull(RouteRepository.parseOsrmRouteJson(badPoly))

        // Oversized > 128 KiB payload rejected
        val huge = " ".repeat(128 * 1024 + 1)
        assertNull(RouteRepository.parseOsrmRouteJson(huge))
    }

    @Test
    fun parseOsrmRouteJson_selectsPrimaryRouteFromMultiLegAndMultiRoutePayload() {
        val json = JSONObject().apply {
            put("code", "Ok")
            put(
                "routes",
                JSONArray()
                    .put(
                        JSONObject().apply {
                            put("geometry", samplePolyline5)
                            put("distance", 8_500.0)
                            put("duration", 600.0)
                            put(
                                "legs",
                                JSONArray()
                                    .put(JSONObject().put("distance", 4_000.0).put("duration", 280.0))
                                    .put(JSONObject().put("distance", 4_500.0).put("duration", 320.0))
                            )
                        }
                    )
                    .put(
                        JSONObject().apply {
                            put("geometry", samplePolyline5)
                            put("distance", 15_000.0)
                            put("duration", 1_100.0)
                        }
                    )
            )
        }.toString()

        val parsed = RouteRepository.parseOsrmRouteJson(json)!!
        assertEquals(8_500.0, parsed.distanceMeters, 1e-6)
        assertEquals(600, parsed.durationSeconds)
    }

    @Test
    fun parseOsrmRouteJson_isDeterministicWithConsistentEqualsAndHashCode() {
        val json = JSONObject().apply {
            put("code", "Ok")
            put(
                "routes",
                JSONArray().put(
                    JSONObject()
                        .put("geometry", samplePolyline5)
                        .put("distance", 3_210.0)
                        .put("duration", 240.0)
                )
            )
        }.toString()

        val p1 = RouteRepository.parseOsrmRouteJson(json)!!
        val p2 = RouteRepository.parseOsrmRouteJson(json)!!
        assertEquals(p1, p2)
        assertEquals(p1.hashCode(), p2.hashCode())
        assertNotEquals(p1, p1.copy(durationSeconds = 241))
    }

    // -------------------------------------------------------------------------
    // 2. encodeRouteJson & decodeRouteJson + atomic file persistence (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun routeJsonCodec_roundTripsActiveRoutePreservingCoordsCumDistFlagsAndLabel() {
        val route = buildKemerovoEastWestRoute(label = "Вокзал Кемерово", isOffline = true, etaSeconds = 420)
            .copy(remainingDistMeters = 510.0, remainingEtaSeconds = 210, progressSegmentIndex = 1, isOffRoute = true)

        val encoded = RouteRepository.encodeRouteJson(route)
        val decoded = RouteRepository.decodeRouteJson(encoded)
        assertNotNull(decoded)
        assertEquals(route.label, decoded!!.label)
        assertEquals(route.destLat, decoded.destLat, 1e-6)
        assertEquals(route.destLon, decoded.destLon, 1e-6)
        assertEquals(route.coordsLatLon.size, decoded.coordsLatLon.size)
        for (i in route.coordsLatLon.indices) {
            assertEquals(route.coordsLatLon[i], decoded.coordsLatLon[i], 1e-5)
        }
        assertEquals(route.cumDistMeters.size, decoded.cumDistMeters.size)
        assertEquals(route.totalDistMeters, decoded.totalDistMeters, 1e-3)
        assertEquals(510.0, decoded.remainingDistMeters, 1e-3)
        assertEquals(420, decoded.etaSeconds)
        assertEquals(210, decoded.remainingEtaSeconds)
        assertEquals(1, decoded.progressSegmentIndex)
        assertTrue(decoded.isOfflineFallback)
        assertTrue(decoded.isOffRoute)
        assertEquals(route.updatedAtMs, decoded.updatedAtMs)

        // Verify Active.equals & hashCode array semantics
        val secondDecode = RouteRepository.decodeRouteJson(encoded)!!
        assertEquals(decoded, secondDecode)
        assertEquals(decoded.hashCode(), secondDecode.hashCode())
    }

    @Test
    fun routeJsonCodec_clampsOutOfRangeDecodedFieldsAndDefaultsBlankLabel() {
        val baseJson = JSONObject(RouteRepository.encodeRouteJson(buildKemerovoEastWestRoute())).apply {
            put("label", "   ")
            put("remainingDistMeters", 999_999.0)
            put("etaSeconds", 100)
            put("remainingEtaSeconds", 500)
            put("progressSegmentIndex", 99)
            put("updatedAtMs", -500L)
        }.toString()

        val decoded = RouteRepository.decodeRouteJson(baseJson)!!
        assertEquals("Маршрут", decoded.label)
        assertEquals(decoded.totalDistMeters, decoded.remainingDistMeters, 1e-6)
        assertEquals(100, decoded.remainingEtaSeconds)
        assertEquals(1, decoded.progressSegmentIndex) // maxSeg = 3 points - 2 = 1
        assertEquals(0L, decoded.updatedAtMs)
    }

    @Test
    fun routeJsonCodec_rejectsCorruptTruncatedWrongSchemaInvalidDestAndSinglePoint() {
        assertNull(RouteRepository.decodeRouteJson(""))
        assertNull(RouteRepository.decodeRouteJson("{truncated"))
        assertNull(RouteRepository.decodeRouteJson(" ".repeat(128 * 1024 + 1)))

        val valid = JSONObject(RouteRepository.encodeRouteJson(buildKemerovoEastWestRoute()))
        assertNull(RouteRepository.decodeRouteJson(JSONObject(valid.toString()).put("schemaVersion", 2).toString()))
        assertNull(RouteRepository.decodeRouteJson(JSONObject(valid.toString()).put("destLat", 95.0).toString()))
        assertNull(RouteRepository.decodeRouteJson(JSONObject(valid.toString()).put("destLat", 0.0).put("destLon", 0.0).toString()))
        assertNull(RouteRepository.decodeRouteJson(JSONObject(valid.toString()).put("polyline", "_p~iF~ps|U").toString()))
    }

    @Test
    fun routePersistence_reloadsPersistedRouteOnRestartAndRejectsOversizeOrSymlinkFile() {
        val tempDir = Files.createTempDirectory("lacetti-route-persist").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-route-out").toFile()
        try {
            val route = buildKemerovoEastWestRoute(label = "Сохранённый")
            writePersistedRoute(tempDir, route)

            val repo = restoredOfflineRepo(tempDir)
            val state = repo.activeRoute.value as? ActiveRouteState.Active
            assertNotNull(state)
            assertEquals("Сохранённый", state!!.label)
            repo.close()

            // Oversized > 128 KiB file rejected -> boots Idle
            val oversizedDir = Files.createTempDirectory("lacetti-route-big").toFile()
            try {
                File(oversizedDir, "active_route.json").writeText(" ".repeat(128 * 1024 + 10))
                val bigRepo = restoredOfflineRepo(oversizedDir)
                assertEquals(ActiveRouteState.Idle, bigRepo.activeRoute.value)
                bigRepo.close()
            } finally {
                oversizedDir.deleteRecursively()
            }

            // Symlinked active_route.json rejected -> boots Idle
            val symDir = Files.createTempDirectory("lacetti-route-sym").toFile()
            try {
                val realFile = writePersistedRoute(outsideDir, route)
                val linkFile = File(symDir, "active_route.json")
                if (runCatching { Files.createSymbolicLink(linkFile.toPath(), realFile.toPath()); true }.getOrDefault(false)) {
                    val symRepo = restoredOfflineRepo(symDir)
                    assertEquals(ActiveRouteState.Idle, symRepo.activeRoute.value)
                    symRepo.close()
                }
            } finally {
                symDir.deleteRecursively()
            }
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun routePersistence_clearRouteDeletesPersistedFileAndIsIdempotent() {
        val tempDir = Files.createTempDirectory("lacetti-route-clear").toFile()
        try {
            val file = writePersistedRoute(tempDir, buildKemerovoEastWestRoute())
            assertTrue(file.isFile)

            val repo = restoredOfflineRepo(tempDir)
            assertTrue(repo.activeRoute.value is ActiveRouteState.Active)

            repo.clearRoute()
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            assertFalse("clearRoute must delete active_route.json", file.exists())

            // Second clearRoute when file already deleted stays safe
            repo.clearRoute()
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            repo.close()

            // Restart after clear boots Idle
            val restarted = restoredOfflineRepo(tempDir)
            assertEquals(ActiveRouteState.Idle, restarted.activeRoute.value)
            restarted.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 3. resolveAllowedRedirect (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun resolveAllowedRedirect_acceptsValidRelativeAndAbsoluteYandexAndYaCcRedirects() {
        assertEquals(
            "https://yandex.ru/maps/?rtext=~55.35,86.08",
            RouteRepository.resolveAllowedRedirect(
                "https://ya.cc/t/abc123",
                "https://yandex.ru/maps/?rtext=~55.35,86.08"
            )
        )
        assertEquals(
            "https://yandex.ru/maps/?ll=86.08,55.35",
            RouteRepository.resolveAllowedRedirect(
                "https://yandex.ru/maps/-/CCUaX",
                "/maps/?ll=86.08,55.35"
            )
        )
        assertEquals(
            "https://maps.yandex.ru:443/?pt=86.08,55.35",
            RouteRepository.resolveAllowedRedirect(
                "https://ya.cc/t/x",
                "https://maps.yandex.ru:443/?pt=86.08,55.35"
            )
        )
        assertEquals(
            "https://maps.yandex.com/maps/?ll=86.08,55.35",
            RouteRepository.resolveAllowedRedirect(
                "https://yandex.com/maps/-/x",
                "https://maps.yandex.com/maps/?ll=86.08,55.35"
            )
        )
    }

    @Test
    fun resolveAllowedRedirect_rejectsHttpDowngradeNon443PortAndUserInfoSmuggling() {
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/a", "http://yandex.ru/maps/?rtext=~55,86"))
        assertNull(RouteRepository.resolveAllowedRedirect("http://ya.cc/t/a", "https://yandex.ru/maps/?rtext=~55,86"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/a", "https://yandex.ru:8443/maps/"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/a", "https://user:pass@yandex.ru/maps/"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/a", "https://evil.com@yandex.ru/maps/"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://user@ya.cc/t/a", "https://yandex.ru/maps/"))
    }

    @Test
    fun resolveAllowedRedirect_blocksExternalSsrfLoopbackMetadataAndLookalikeHosts() {
        val hostileTargets = listOf(
            "https://evil.com/maps",
            "https://127.0.0.1/admin",
            "https://169.254.169.254/latest/meta-data/",
            "https://[::1]/",
            "https://yandex.ru.evil.com/maps",
            "https://notyandex.ru/maps",
            "https://evil.maps.yandex.ru/maps",
            "javascript:alert(1)"
        )
        for (target in hostileTargets) {
            assertNull("Hostile redirect $target must be blocked", RouteRepository.resolveAllowedRedirect("https://ya.cc/t/x", target))
        }
        assertNull(RouteRepository.resolveAllowedRedirect("https://evil.com/a", "https://yandex.ru/maps/"))
    }

    @Test
    fun resolveAllowedRedirect_rejectsNullBlankControlCharsMalformedAndOver2048Chars() {
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/x", null))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/x", ""))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/x", "   "))
        assertNull(RouteRepository.resolveAllowedRedirect("", "https://yandex.ru/maps/"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/x", "https://yandex.ru/maps\r\nX-Hdr: 1"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/x", "https://yandex.ru/[bad uri]"))

        val tooLong = "https://yandex.ru/maps/?" + "a".repeat(2_050)
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/t/x", tooLong))
    }

    @Test
    fun resolveAllowedRedirect_supportsRepeatedHopChainAndStopsOnUntrustedHop() {
        val hop1 = RouteRepository.resolveAllowedRedirect("https://ya.cc/t/start", "https://yandex.ru/maps/-/step1")
        assertNotNull(hop1)
        val hop2 = RouteRepository.resolveAllowedRedirect(hop1!!, "/maps/?rtext=~55.355,86.096")
        assertEquals("https://yandex.ru/maps/?rtext=~55.355,86.096", hop2)
        val hop3 = RouteRepository.resolveAllowedRedirect(hop2!!, "https://maps.yandex.ru/?rtext=~55.355,86.096")
        assertEquals("https://maps.yandex.ru/?rtext=~55.355,86.096", hop3)
        // Untrusted final hop returns null cleanly
        assertNull(RouteRepository.resolveAllowedRedirect(hop3!!, "https://tracker.evil.com/bounce"))
    }

    // -------------------------------------------------------------------------
    // 4. RouteRepository.onLocationFix (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun onLocationFix_snapsLiveProgressAndDecreasesRemainingDistAndEtaMonotonically() {
        val tempDir = Files.createTempDirectory("lacetti-route-snap").toFile()
        try {
            val route = buildKemerovoEastWestRoute(etaSeconds = 120)
            writePersistedRoute(tempDir, route)
            val epoch = AtomicLong(1_700_000_010_000L)
            val repo = restoredOfflineRepo(tempDir, nowMonoMs = { 10_000L }, nowEpochMs = { epoch.getAndAdd(1_000L) })

            val waypoints = listOf(86.0820, 86.0860, 86.0900, 86.0940)
            var prevDist = route.totalDistMeters
            var prevEta = route.etaSeconds
            for ((idx, lon) in waypoints.withIndex()) {
                repo.onLocationFix(55.3550, lon, monoMs = 10_000L + idx * 1_000L)
                val cur = repo.activeRoute.value as ActiveRouteState.Active
                assertFalse("On-corridor fix must not be off-route", cur.isOffRoute)
                assertTrue("Remaining dist must decrease at lon=$lon", cur.remainingDistMeters < prevDist)
                assertTrue("Remaining ETA must not increase at lon=$lon", cur.remainingEtaSeconds <= prevEta)
                prevDist = cur.remainingDistMeters
                prevEta = cur.remainingEtaSeconds
            }
            val finalState = repo.activeRoute.value as ActiveRouteState.Active
            assertEquals(1, finalState.progressSegmentIndex)
            assertTrue(finalState.remainingEtaSeconds < route.etaSeconds)
            repo.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun onLocationFix_autoClearsToIdleAndDeletesFileWithin45mArrivalRadius() {
        val tempDir = Files.createTempDirectory("lacetti-route-arrive").toFile()
        try {
            val file = writePersistedRoute(tempDir, buildKemerovoEastWestRoute())
            val repo = restoredOfflineRepo(tempDir, nowMonoMs = { 10_000L })

            // ~100m west of destination (0.0016 deg lon at 55.355N ~ 101m) -> still Active
            repo.onLocationFix(55.3550, 86.0944, monoMs = 11_000L)
            assertTrue(repo.activeRoute.value is ActiveRouteState.Active)
            assertTrue(file.exists())

            // ~22m north of destination (0.0002 deg lat ~ 22.2m <= 45m) -> auto-clear to Idle
            repo.onLocationFix(55.3552, 86.0960, monoMs = 12_000L)
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            assertFalse(file.exists())
            repo.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun onLocationFix_flagsOffRouteBeyond60mRecoversOnReturnAndRespectsCooldown() {
        val tempDir = Files.createTempDirectory("lacetti-route-off").toFile()
        try {
            writePersistedRoute(tempDir, buildKemerovoEastWestRoute())
            val repo = restoredOfflineRepo(tempDir, nowMonoMs = { 50_000L })

            // ~22m lateral offset (0.0002 deg lat <= 60m) -> still on route
            repo.onLocationFix(55.3552, 86.0880, monoMs = 50_000L)
            assertFalse((repo.activeRoute.value as ActiveRouteState.Active).isOffRoute)

            // ~89m lateral offset (0.0008 deg lat > 60m) -> off-route true
            repo.onLocationFix(55.3558, 86.0880, monoMs = 55_000L)
            assertTrue((repo.activeRoute.value as ActiveRouteState.Active).isOffRoute)

            // Repeated off-route fix inside 15s cooldown keeps off-route true safely
            repo.onLocationFix(55.3559, 86.0885, monoMs = 60_000L)
            assertTrue((repo.activeRoute.value as ActiveRouteState.Active).isOffRoute)

            // Returning within corridor clears isOffRoute back to false
            repo.onLocationFix(55.3550, 86.0890, monoMs = 65_000L)
            assertFalse((repo.activeRoute.value as ActiveRouteState.Active).isOffRoute)
            repo.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun onLocationFix_ignoresNaNOutOfRangeAndNullIslandFixesWithoutMutatingState() {
        val tempDir = Files.createTempDirectory("lacetti-route-badgps").toFile()
        try {
            writePersistedRoute(tempDir, buildKemerovoEastWestRoute())
            val repo = restoredOfflineRepo(tempDir)
            val before = repo.activeRoute.value

            repo.onLocationFix(Double.NaN, 86.088, monoMs = 1_000L)
            repo.onLocationFix(55.355, Double.POSITIVE_INFINITY, monoMs = 2_000L)
            repo.onLocationFix(91.0, 86.088, monoMs = 3_000L)
            repo.onLocationFix(55.355, -181.0, monoMs = 4_000L)
            repo.onLocationFix(0.0, 0.0, monoMs = 5_000L)

            assertEquals(before, repo.activeRoute.value)
            repo.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun onLocationFix_isNoOpInIdleAndLoadingStates() {
        val tempDir = Files.createTempDirectory("lacetti-route-idlefix").toFile()
        try {
            val repo = RouteRepository(tempDir, noIoScope())
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            repo.onLocationFix(55.355, 86.088, monoMs = 1_000L)
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)

            assertTrue(repo.ingestSharedTarget("geo:55.355,86.096?q=55.355,86.096(Офис)", 55.355, 86.080))
            assertEquals(ActiveRouteState.Loading("Офис"), repo.activeRoute.value)
            repo.onLocationFix(55.355, 86.096, monoMs = 2_000L)
            assertEquals(ActiveRouteState.Loading("Офис"), repo.activeRoute.value)
            repo.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 5. ingestSharedTarget, clearRoute, outbound URIs, close (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun ingestSharedTarget_acceptsRtextGeoPlainAndShortLinksAndRejectsInvalidText() {
        val tempDir = Files.createTempDirectory("lacetti-route-ingest").toFile()
        try {
            val repo = RouteRepository(tempDir, noIoScope())

            // Invalid / blank / external non-coord short URLs rejected without leaving Idle
            assertFalse(repo.ingestSharedTarget(null, 55.35, 86.08))
            assertFalse(repo.ingestSharedTarget("   ", 55.35, 86.08))
            assertFalse(repo.ingestSharedTarget("Привет, едем на дачу", 55.35, 86.08))
            assertFalse(repo.ingestSharedTarget("https://evil.com/t/AbCdEf", 55.35, 86.08))
            assertFalse(repo.ingestSharedTarget("geo:999.0,999.0", 55.35, 86.08))
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)

            // Valid rtext URL -> Loading with default label
            assertTrue(repo.ingestSharedTarget("https://yandex.ru/maps/?rtext=~55.355,86.096", 55.35, 86.08))
            assertEquals(ActiveRouteState.Loading("Маршрут"), repo.activeRoute.value)

            // Valid geo URI with label
            assertTrue(repo.ingestSharedTarget("geo:55.355,86.096?q=55.355,86.096(Дом)", 55.35, 86.08))
            assertEquals(ActiveRouteState.Loading("Дом"), repo.activeRoute.value)

            // Valid plain coordinates with title line
            assertTrue(repo.ingestSharedTarget("Гараж\n55.355, 86.096", 55.35, 86.08))
            assertEquals(ActiveRouteState.Loading("Гараж"), repo.activeRoute.value)

            // Valid Yandex short link
            assertTrue(repo.ingestSharedTarget("Кафе\nhttps://ya.cc/t/AbCdEf", 55.35, 86.08))
            assertEquals(ActiveRouteState.Loading("Кафе"), repo.activeRoute.value)
            repo.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun outboundUris_formatYandexMapsAndYandexNaviWithAndWithoutCurrentGps() {
        val tempDir = Files.createTempDirectory("lacetti-route-uris").toFile()
        try {
            writePersistedRoute(tempDir, buildKemerovoEastWestRoute())
            val repo = restoredOfflineRepo(tempDir)

            assertEquals(
                "yandexmaps://maps.yandex.ru/?rtext=55.350000,86.080000~55.355000,86.096000&rtt=auto",
                repo.buildYandexMapsUri(55.35, 86.08)
            )
            assertEquals(
                "yandexmaps://maps.yandex.ru/?rtext=~55.355000,86.096000&rtt=auto",
                repo.buildYandexMapsUri(null, null)
            )
            assertEquals(
                "yandexmaps://maps.yandex.ru/?rtext=~55.355000,86.096000&rtt=auto",
                repo.buildYandexMapsUri(Double.NaN, 86.08)
            )

            assertEquals(
                "yandexnavi://build_route_on_map?lat_from=55.350000&lon_from=86.080000&lat_to=55.355000&lon_to=86.096000",
                repo.buildYandexNaviUri(55.35, 86.08)
            )
            assertEquals(
                "yandexnavi://build_route_on_map?lat_to=55.355000&lon_to=86.096000",
                repo.buildYandexNaviUri(null, null)
            )
            repo.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun clearRoute_transitionsLoadingAndActiveToIdle() {
        val tempDir = Files.createTempDirectory("lacetti-route-clear2").toFile()
        try {
            val repo = RouteRepository(tempDir, noIoScope())
            assertTrue(repo.ingestSharedTarget("geo:55.355,86.096?q=55.355,86.096(АЗС)", 55.35, 86.08))
            assertEquals(ActiveRouteState.Loading("АЗС"), repo.activeRoute.value)

            repo.clearRoute()
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            repo.close()

            writePersistedRoute(tempDir, buildKemerovoEastWestRoute())
            val repo2 = restoredOfflineRepo(tempDir)
            assertTrue(repo2.activeRoute.value is ActiveRouteState.Active)
            repo2.clearRoute()
            assertEquals(ActiveRouteState.Idle, repo2.activeRoute.value)
            repo2.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun outboundUris_returnNullWhenIdleOrLoading() {
        val tempDir = Files.createTempDirectory("lacetti-route-nulluri").toFile()
        try {
            val repo = RouteRepository(tempDir, noIoScope())
            assertNull(repo.buildYandexMapsUri(55.35, 86.08))
            assertNull(repo.buildYandexNaviUri(55.35, 86.08))

            assertTrue(repo.ingestSharedTarget("geo:55.355,86.096", 55.35, 86.08))
            assertTrue(repo.activeRoute.value is ActiveRouteState.Loading)
            assertNull(repo.buildYandexMapsUri(55.35, 86.08))
            assertNull(repo.buildYandexNaviUri(55.35, 86.08))
            repo.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun close_isIdempotentRejectsSubsequentIngestAndIgnoresLocationFixes() {
        val tempDir = Files.createTempDirectory("lacetti-route-close").toFile()
        try {
            writePersistedRoute(tempDir, buildKemerovoEastWestRoute())
            val repo = restoredOfflineRepo(tempDir)
            val beforeClose = repo.activeRoute.value

            repo.close()
            repo.close() // idempotent

            assertFalse(repo.ingestSharedTarget("geo:55.355,86.096", 55.35, 86.08))
            // Location fix even right on destination must be ignored after close()
            repo.onLocationFix(55.3550, 86.0960, monoMs = 10_000L)
            assertEquals(beforeClose, repo.activeRoute.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 6. Stage-2 Hardening & Real-Coroutine Concurrency Tests (AT4, BT4)
    // -------------------------------------------------------------------------

    private fun awaitScopeIdle(rootJob: Job, timeoutMs: Long = 5_000L) = runBlocking {
        withTimeout(timeoutMs) {
            while (true) {
                val pending = rootJob.children.toList()
                if (pending.isEmpty()) break
                pending.forEach { it.join() }
            }
        }
    }

    @Test
    fun routeCodec_rejectsExtremeOsrmBoundsClampsDecodedExtremesAndSanitizesNullAndControlLabels() {
        // AT4: extreme distance/duration in parseOsrmRouteJson
        fun osrmJson(dist: Double, dur: Double): String = JSONObject().apply {
            put("code", "Ok")
            put(
                "routes",
                JSONArray().put(
                    JSONObject()
                        .put("geometry", samplePolyline5)
                        .put("distance", dist)
                        .put("duration", dur)
                )
            )
        }.toString()

        assertNull(RouteRepository.parseOsrmRouteJson(osrmJson(1e300, 120.0)))
        assertNull(RouteRepository.parseOsrmRouteJson(osrmJson(RouteRepository.MAX_ROUTE_DISTANCE_METERS + 1.0, 120.0)))
        assertNull(RouteRepository.parseOsrmRouteJson(osrmJson(1_000.0, 1e30)))
        assertNull(RouteRepository.parseOsrmRouteJson(osrmJson(1_000.0, RouteRepository.MAX_ROUTE_DURATION_SECONDS + 1.0)))

        val atMax = RouteRepository.parseOsrmRouteJson(
            osrmJson(RouteRepository.MAX_ROUTE_DISTANCE_METERS, RouteRepository.MAX_ROUTE_DURATION_SECONDS.toDouble())
        )
        assertNotNull(atMax)
        assertEquals(RouteRepository.MAX_ROUTE_DISTANCE_METERS, atMax!!.distanceMeters, 1e-6)
        assertEquals(RouteRepository.MAX_ROUTE_DURATION_SECONDS, atMax.durationSeconds)

        // AT4: decodeRouteJson extreme clamping, JSONObject.NULL label, and control-char stripping
        val base = buildKemerovoEastWestRoute()
        val hostile = JSONObject(RouteRepository.encodeRouteJson(base)).apply {
            put("totalDistMeters", 1e300)
            put("remainingDistMeters", 1e300)
            put("etaSeconds", 1e30)
            put("remainingEtaSeconds", 1e30)
            put("label", JSONObject.NULL)
        }.toString()
        val decodedNullLabel = RouteRepository.decodeRouteJson(hostile)!!
        assertEquals("Маршрут", decodedNullLabel.label)
        assertTrue(decodedNullLabel.totalDistMeters <= RouteRepository.MAX_ROUTE_DISTANCE_METERS)
        assertEquals(decodedNullLabel.totalDistMeters, decodedNullLabel.remainingDistMeters, 1e-6)
        assertEquals(RouteRepository.MAX_ROUTE_DURATION_SECONDS, decodedNullLabel.etaSeconds)
        assertEquals(RouteRepository.MAX_ROUTE_DURATION_SECONDS, decodedNullLabel.remainingEtaSeconds)

        val ctrlLabelJson = JSONObject(RouteRepository.encodeRouteJson(base)).apply {
            put("label", "Офис\r\n\u0000\u007F 42")
        }.toString()
        val decodedCtrl = RouteRepository.decodeRouteJson(ctrlLabelJson)!!
        assertEquals("Офис 42", decodedCtrl.label)
        assertFalse(decodedCtrl.label.any { it < ' ' || it == '\u007F' || it.isISOControl() })
    }

    @Test
    fun routePersistence_concurrentCommitVsClearRouteNeverResurrectsClearedFileOrMovesDirTarget() {
        // AT4: multi-thread commit vs clearRoute zero-resurrection disk stress + directory collision guard
        val tempDir = Files.createTempDirectory("lacetti-route-race").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val osrmCoords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.0880, 55.3550, 86.0960)
            val repo = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 10_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ -> OsrmRouteParsed(osrmCoords, 1_010.0, 120) }
            )
            val err = AtomicBoolean(false)
            val done = CountDownLatch(4)
            repeat(2) { tid ->
                pool.submit {
                    try {
                        repeat(40) { step ->
                            val lon = 86.090 + (tid * 0.005) + (step * 0.0001)
                            repo.ingestSharedTarget("geo:55.3550,$lon?q=55.3550,$lon(Цель%20$tid-$step)", 55.3550, 86.0800)
                            Thread.yield()
                        }
                    } catch (_: Throwable) {
                        err.set(true)
                    } finally {
                        done.countDown()
                    }
                }
            }
            repeat(2) {
                pool.submit {
                    try {
                        repeat(40) {
                            repo.clearRoute()
                            Thread.yield()
                        }
                    } catch (_: Throwable) {
                        err.set(true)
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertFalse("Concurrent ingest/clear threw", err.get())

            // Final clearRoute must leave Idle AND zero active_route.json on disk (no zombie resurrection)
            repo.clearRoute()
            awaitScopeIdle(rootJob)
            assertTrue(repo.awaitPendingDeleteForTest())
            val routeFile = File(tempDir, "active_route.json")
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            assertFalse("Cleared route must never resurrect on disk", routeFile.exists())
            repo.close()

            val restarted = restoredOfflineRepo(tempDir)
            assertEquals(ActiveRouteState.Idle, restarted.activeRoute.value)
            restarted.close()

            // Directory at active_route.json must NOT be moved to .bak
            val dirTemp = Files.createTempDirectory("lacetti-route-dircol").toFile()
            try {
                val dirTarget = File(dirTemp, "active_route.json").apply { mkdirs() }
                val keepChild = File(dirTarget, "keep.txt").apply { writeText("keep") }
                val repoDir = RouteRepository(
                    filesDir = dirTemp,
                    scope = scope,
                    nowMonoMs = { 10_000L },
                    nowEpochMs = { 1_700_000_000_000L },
                    osrmFetcher = { _, _, _, _ -> OsrmRouteParsed(osrmCoords, 1_010.0, 120) }
                )
                assertTrue(repoDir.ingestSharedTarget("geo:55.3550,86.0960", 55.3550, 86.0800))
                awaitScopeIdle(rootJob)
                assertTrue(repoDir.activeRoute.value is ActiveRouteState.Active)
                assertTrue(dirTarget.isDirectory && keepChild.isFile)
                assertFalse(File(dirTemp, "active_route.json.bak").exists())
                // Empty directory at active_route.json must NOT be deleted by clearRoute()
                assertTrue(keepChild.delete())
                repoDir.clearRoute()
                assertTrue(repoDir.awaitPendingDeleteForTest())
                assertTrue("Empty directory at active_route.json must survive clearRoute()", dirTarget.isDirectory)
                repoDir.close()
            } finally {
                dirTemp.deleteRecursively()
            }
        } finally {
            scope.cancel()
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun routeConcurrency_realCoroutineStateMachineArrivalRerouteMonotonicFixAndNullReset() {
        // BT4: real-coroutine concurrency across arrival race, reroute single-flight, backwards monoMs, and null reset
        val tempDir = Files.createTempDirectory("lacetti-route-bt4").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val initialCoords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.0880, 55.3550, 86.0960)
            val reroutedCoords = doubleArrayOf(55.3558, 86.0880, 55.3554, 86.0920, 55.3550, 86.0960)
            val routeBCoords = doubleArrayOf(55.3550, 86.0800, 55.3800, 86.1200, 55.4000, 86.1600)

            val rerouteCalls = AtomicInteger(0)
            val rerouteEntered = CountDownLatch(1)
            val allowRerouteFinish = CountDownLatch(1)
            val monoClock = AtomicLong(10_000L)

            val repo = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { monoClock.get() },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { fromLat, _, destLat, _ ->
                    when {
                        destLat > 55.39 -> OsrmRouteParsed(routeBCoords, 8_000.0, 600)
                        fromLat > 55.3555 -> {
                            rerouteCalls.incrementAndGet()
                            rerouteEntered.countDown()
                            assertTrue(allowRerouteFinish.await(5, TimeUnit.SECONDS))
                            OsrmRouteParsed(reroutedCoords, 600.0, 55)
                        }
                        else -> OsrmRouteParsed(initialCoords, 1_010.0, 120)
                    }
                }
            )

            // 1. Ingest Route A and verify Active
            assertTrue(repo.ingestSharedTarget("geo:55.3550,86.0960?q=55.3550,86.0960(Пункт%20А)", 55.3550, 86.0800))
            awaitScopeIdle(rootJob)
            assertTrue(repo.activeRoute.value is ActiveRouteState.Active)
            val routeA = repo.activeRoute.value as ActiveRouteState.Active
            assertEquals("Пункт А", routeA.label)

            // 2. Concurrent off-route fixes past 15s cooldown MUST launch strictly ONE rerouteJob
            monoClock.set(30_000L)
            repo.onLocationFix(55.3558, 86.0880, monoMs = 30_000L)
            assertTrue("Reroute coroutine must start", rerouteEntered.await(5, TimeUnit.SECONDS))
            // Second & third off-route fixes while reroute is in flight (even past another 15s!) must NOT spawn duplicate
            repo.onLocationFix(55.3559, 86.0881, monoMs = 50_000L)
            repo.onLocationFix(55.3560, 86.0882, monoMs = 70_000L)
            assertEquals("Concurrent off-route fixes must launch strictly 1 rerouteJob", 1, rerouteCalls.get())

            // Backwards monoMs (< 70_000L) must be ignored without mutating state
            val beforeBackwards = repo.activeRoute.value as ActiveRouteState.Active
            repo.onLocationFix(55.3550, 86.0810, monoMs = 40_000L)
            assertEquals(beforeBackwards, repo.activeRoute.value)

            // Allow reroute to finish -> polyline switches cleanly to reroutedCoords with isOffRoute=false
            allowRerouteFinish.countDown()
            awaitScopeIdle(rootJob)
            val afterReroute = repo.activeRoute.value as ActiveRouteState.Active
            assertTrue(afterReroute.coordsLatLon.contentEquals(reroutedCoords))
            assertFalse(afterReroute.isOffRoute)
            assertEquals(0, afterReroute.progressSegmentIndex)

            // 3. Switching to Route B while an old-dest-A arrival fix fires must NOT destroy Route B
            assertTrue(repo.ingestSharedTarget("geo:55.4000,86.1600?q=55.4000,86.1600(Пункт%20Б)", 55.3550, 86.0800))
            repo.onLocationFix(55.3550, 86.0960, monoMs = 80_000L) // arrival at old dest A
            awaitScopeIdle(rootJob)
            val curAfterB = repo.activeRoute.value as? ActiveRouteState.Active
            assertTrue(curAfterB != null && curAfterB.label == "Пункт Б")
            repo.onLocationFix(55.3550, 86.0960, monoMs = 81_000L) // arrival at old dest A while Route B active
            val curB = repo.activeRoute.value as? ActiveRouteState.Active
            assertNotNull("Route B must survive old-dest A arrival fix", curB)
            assertEquals("Пункт Б", curB!!.label)
            repo.close()

            // 4. Null computeRouteState (origin == dest with no OSRM) MUST reset Loading -> Idle
            val nullTemp = Files.createTempDirectory("lacetti-route-null").toFile()
            try {
                val nullRepo = RouteRepository(
                    filesDir = nullTemp,
                    scope = scope,
                    nowMonoMs = { 10_000L },
                    nowEpochMs = { 1_700_000_000_000L },
                    osrmFetcher = { _, _, _, _ -> null }
                )
                assertTrue(nullRepo.ingestSharedTarget("geo:55.3550,86.0800?q=55.3550,86.0800(Здесь)", 55.3550, 86.0800))
                awaitScopeIdle(rootJob)
                assertEquals("Null route computation must reset Loading back to Idle", ActiveRouteState.Idle, nullRepo.activeRoute.value)
                nullRepo.close()
            } finally {
                nullTemp.deleteRecursively()
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun perf05_asyncRestoreRaceGuardShareWinsAndActiveEqualsReferenceFastPath() {
        val tempDir = Files.createTempDirectory("lacetti-route-perf05").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            // 1. ActiveRouteState.Active.equals() preserves exact semantics with === reference fast-path
            val base = buildKemerovoEastWestRoute(label = "Дом")
            val sameArrayCopy = base.copy()
            val clonedArrayCopy = base.copy(
                coordsLatLon = base.coordsLatLon.copyOf(),
                cumDistMeters = base.cumDistMeters.copyOf()
            )
            val diffCoords = base.copy(coordsLatLon = base.coordsLatLon.copyOf().also { it[0] += 0.001 })
            val diffCum = base.copy(cumDistMeters = base.cumDistMeters.copyOf().also { it[1] += 1f })
            assertEquals(base, sameArrayCopy)
            assertEquals(base, clonedArrayCopy)
            assertEquals(base.hashCode(), clonedArrayCopy.hashCode())
            assertNotEquals(base, diffCoords)
            assertNotEquals(base, diffCum)

            // 2. Async restore does not block constructor & loads persisted route on Dispatchers.IO
            val persisted = buildKemerovoEastWestRoute(label = "Старый маршрут")
            writePersistedRoute(tempDir, persisted)
            val asyncRepo = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 1_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ -> null }
            )
            runBlocking { withTimeout(5_000L) { asyncRepo.awaitInitialRestoreForTest() } }
            val restored = asyncRepo.activeRoute.value as? ActiveRouteState.Active
            assertNotNull("Persisted route must restore asynchronously on IO", restored)
            assertEquals("Старый маршрут", restored!!.label)
            asyncRepo.close()

            // 3. Share intent immediately after construction bumps requestGeneration -> wins over persisted restore
            val newCoords = doubleArrayOf(55.3550, 86.0800, 55.4100, 86.1700)
            val raceRepo = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 2_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ -> OsrmRouteParsed(newCoords, 8_200.0, 600) }
            )
            assertTrue(raceRepo.ingestSharedTarget("geo:55.4100,86.1700?q=55.4100,86.1700(Новый)", 55.3550, 86.0800))
            runBlocking { withTimeout(5_000L) { raceRepo.awaitInitialRestoreForTest() } }
            awaitScopeIdle(rootJob)
            val winner = raceRepo.activeRoute.value as? ActiveRouteState.Active
            assertNotNull(winner)
            assertEquals("Share intent must beat async persisted restore", "Новый", winner!!.label)
            raceRepo.close()
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun task9_clearRouteDispatchesDeleteAsyncAndGenerationGuardProtectsRapidStartRoute() {
        val tempDir = Files.createTempDirectory("lacetti-route-async-clear").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val coordsA = doubleArrayOf(55.3550, 86.0800, 55.3800, 86.1100)
            val coordsB = doubleArrayOf(55.3550, 86.0800, 55.4200, 86.1800)
            val routeFile = File(tempDir, "active_route.json")
            val repo = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 10_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, destLat, _ ->
                    if (destLat > 55.40) OsrmRouteParsed(coordsB, 9_500.0, 720)
                    else OsrmRouteParsed(coordsA, 4_100.0, 320)
                }
            )
            try {
                // Seed active route A and wait until persisted on disk
                assertTrue(repo.ingestSharedTarget("geo:55.3800,86.1100?q=55.3800,86.1100(МаршрутА)", 55.3550, 86.0800))
                awaitScopeIdle(rootJob)
                assertTrue(repo.activeRoute.value is ActiveRouteState.Active && routeFile.isFile)

                // Rapid clearRoute() -> immediate ingestSharedTarget(B): clear transitions Idle synchronously,
                // queued async delete MUST NOT delete the newer route B's persisted file!
                repo.clearRoute()
                assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
                assertTrue(repo.ingestSharedTarget("geo:55.4200,86.1800?q=55.4200,86.1800(МаршрутБ)", 55.3550, 86.0800))
                assertTrue(repo.awaitPendingDeleteForTest())
                awaitScopeIdle(rootJob)
                val cur = repo.activeRoute.value as? ActiveRouteState.Active
                assertTrue(
                    cur != null && cur.label == "МаршрутБ" && routeFile.isFile &&
                        RouteRepository.decodeRouteJson(routeFile.readText())?.label == "МаршрутБ"
                )
                assertEquals("МаршрутБ", RouteRepository.decodeRouteJson(routeFile.readText())?.label)

                // Standalone clearRoute() deletes file asynchronously without blocking caller
                repo.clearRoute()
                assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
                assertTrue(repo.awaitPendingDeleteForTest())
                assertFalse("Async clearRoute delete must remove active_route.json", routeFile.exists())
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun task16_rapidClearVsStartGenerationRaceAndCloseDrainWaitForPendingDelete() {
        val tempDir = Files.createTempDirectory("lacetti-route-race-drain").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        try {
            val coordsA = doubleArrayOf(55.3550, 86.0800, 55.3800, 86.1100)
            val coordsFinal = doubleArrayOf(55.3550, 86.0800, 55.4300, 86.1900)
            val routeFile = File(tempDir, "active_route.json")
            val repo = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { 10_000L },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, destLat, _ ->
                    if (destLat > 55.42) OsrmRouteParsed(coordsFinal, 11_000.0, 840)
                    else OsrmRouteParsed(coordsA, 4_100.0, 320)
                }
            )
            try {
                // Burst alternating start -> clear -> start -> clear -> final start; final route MUST survive all queued deletes
                repeat(12) { i ->
                    assertTrue(repo.ingestSharedTarget("geo:55.3800,86.1100?q=55.3800,86.1100(Временный%20$i)", 55.3550, 86.0800))
                    repo.clearRoute()
                }
                val finalLabel = "Финальный"
                assertTrue(repo.ingestSharedTarget("geo:55.4300,86.1900?q=55.4300,86.1900($finalLabel)", 55.3550, 86.0800))
                awaitScopeIdle(rootJob)
                assertTrue("Pending deletes from storm must finish cleanly", repo.awaitPendingDeleteForTest())
                val committed = repo.activeRoute.value as? ActiveRouteState.Active
                assertNotNull("Final route must commit after rapid clear/start storm", committed)
                assertEquals(finalLabel, committed!!.label)
                assertTrue("Final route must persist to disk and survive all queued storm deletes", routeFile.isFile)
                assertEquals(finalLabel, RouteRepository.decodeRouteJson(routeFile.readText())?.label)

                // Drain via standalone clearRoute() + immediate close() (close() must await pending delete latch!)
                repo.clearRoute()
                repo.close()
                assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
                assertFalse("close() must drain pending async delete before returning", routeFile.exists())
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun routeRepository_offRouteRerouteEnforces15sCooldownAfterCompletedReroute() {
        val tempDir = Files.createTempDirectory("lacetti-route-cooldown").toFile()
        val rootJob = SupervisorJob()
        val scope = CoroutineScope(rootJob + Dispatchers.IO)
        val monoClock = java.util.concurrent.atomic.AtomicLong(100_000L)
        val fetchCount = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            val baseCoords = doubleArrayOf(55.3550, 86.0800, 55.3550, 86.1000, 55.3550, 86.1200)
            val repo = RouteRepository(
                filesDir = tempDir,
                scope = scope,
                nowMonoMs = { monoClock.get() },
                nowEpochMs = { 1_700_000_000_000L },
                osrmFetcher = { _, _, _, _ ->
                    fetchCount.incrementAndGet()
                    OsrmRouteParsed(baseCoords, 3_000.0, 240)
                }
            )
            try {
                // 1. Establish active online route (fetch #1)
                assertTrue(repo.ingestSharedTarget("geo:55.3550,86.1200?q=55.3550,86.1200(Тест)", 55.3550, 86.0800))
                awaitScopeIdle(rootJob)
                assertEquals(1, fetchCount.get())
                val active0 = repo.activeRoute.value as? ActiveRouteState.Active
                assertNotNull(active0)
                assertFalse(active0!!.isOfflineFallback)

                // 2. First off-route fix after initial 15s commit cooldown (~500m north of east-west route) triggers reroute (fetch #2)
                monoClock.set(120_000L)
                repo.onLocationFix(lat = 55.3600, lon = 86.0900, monoMs = 120_000L)
                awaitScopeIdle(rootJob)
                assertEquals("First off-route fix must trigger reroute", 2, fetchCount.get())

                // 3. Second off-route fix 14,999ms after completed reroute MUST be throttled by 15s cooldown
                //    (rerouteBusy is already false and rateLimitBackoffUntilMonoMs is 0)
                monoClock.set(134_999L)
                repo.onLocationFix(lat = 55.3605, lon = 86.0910, monoMs = 134_999L)
                awaitScopeIdle(rootJob)
                assertEquals(
                    "Off-route fix at elapsed=14,999ms (< 15,000ms cooldown) must be throttled after completed reroute",
                    2,
                    fetchCount.get()
                )

                // 4. Off-route fix at exactly elapsed=15,000ms MUST trigger next reroute (fetch #3)
                monoClock.set(135_000L)
                repo.onLocationFix(lat = 55.3608, lon = 86.0920, monoMs = 135_000L)
                awaitScopeIdle(rootJob)
                assertEquals(
                    "Off-route fix at elapsed=15,000ms (>= 15,000ms cooldown) must schedule reroute",
                    3,
                    fetchCount.get()
                )
            } finally {
                repo.close()
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
