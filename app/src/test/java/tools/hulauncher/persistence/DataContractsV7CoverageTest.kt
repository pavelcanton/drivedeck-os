package tools.hulauncher.persistence

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.automotive.RoutePayloadCodec
import tools.hulauncher.automotive.RoutePersistenceRecord
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Pure-JVM branch coverage suite for C3 additions:
 * - [TripHistoryStore] async single-writer lifecycle, hydration, rollback, close, and future-schema protection
 * - [RoutePayloadCodec] OSRM JSON, persistence JSON, Polyline5 encoder, and allowlisted redirect validation
 */
class DataContractsV7CoverageTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // =========================================================================
    // TripHistoryStore async single-writer coverage
    // =========================================================================

    @Test
    fun tripHistoryStore_asyncLifecycleHydratesMutatesClearsAndPersists() {
        val dir = tmp.newFolder("async_trips_ok")
        // Seed initial state synchronously
        val seed = TripHistoryStore(dir)
        assertTrue(seed.recordCompletedTrip(1_000L, 601_000L, 12.5, 600L, 84.0, endLabel = "SeedTrip"))
        assertTrue(seed.recordParkedPin(55.3549, 86.0873, 700_000L, "SeedPark"))
        assertTrue(seed.addManualFillup(100_000.0, 35.0, 800_000L))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = TripHistoryStore(dir, scope)
        try {
            assertTrue(store.awaitPendingIoForTest())
            assertEquals(1, store.history.value.trips.size)
            assertNotNull(store.history.value.parkedPin)
            assertEquals(1, store.fillups.value.size)

            // No-op / invalid mutations return false
            assertFalse(store.recordCompletedTrip(1_000L, 601_000L, Double.NaN, 600L, 80.0))
            assertFalse(store.addManualFillup(Double.NaN, 10.0, 900_000L))

            // Valid async mutations across all 6 methods
            assertTrue(store.recordCompletedTrip(2_000_000L, 2_900_000L, 25.0, 900L, 95.0, endLabel = "Trip2"))
            assertTrue(store.recordParkedPin(55.3600, 86.0900, 3_000_000L, "Park2"))
            assertTrue(store.clearParkedPin())
            assertFalse(store.clearParkedPin()) // already cleared
            assertTrue(store.clearTripEntries())
            assertFalse(store.clearTripEntries()) // already empty
            assertTrue(store.addManualFillup(100_400.0, 36.0, 3_100_000L))
            assertTrue(store.clearManualFillups())
            assertFalse(store.clearManualFillups()) // already empty
            assertTrue(store.awaitPendingIoForTest())
        } finally {
            store.close()
            // Mutations after close() must return false cleanly
            assertFalse(store.recordCompletedTrip(5_000_000L, 5_600_000L, 5.0, 600L, 60.0))
            assertFalse(store.addManualFillup(101_000.0, 20.0, 5_700_000L))
            assertFalse(store.clearManualFillups())
            scope.cancel()
        }
    }

    @Test
    fun tripHistoryStore_asyncFutureSchemaRollbackUnwritableDiskAndCancelledScopeFallback() {
        // 1. Future schema file must latch futureSchemaReadOnly on async hydration
        val futureDir = tmp.newFolder("async_future_schema")
        File(futureDir, TripHistoryStore.HISTORY_FILENAME)
            .writeText("""{"schemaVersion":99,"trips":[]}""", StandardCharsets.UTF_8)
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val futureStore = TripHistoryStore(futureDir, scope1)
        assertTrue(futureStore.awaitPendingIoForTest())
        assertFalse(futureStore.recordCompletedTrip(1_000L, 601_000L, 8.0, 600L, 70.0))
        futureStore.close()
        scope1.cancel()

        // 2. Unwritable target (directory obstruction) rolls back optimistic RAM updates in async mode
        val blockedDir = tmp.newFolder("async_blocked_disk")
        File(blockedDir, TripHistoryStore.HISTORY_FILENAME).mkdirs()
        File(blockedDir, TripHistoryStore.FILLUPS_FILENAME).mkdirs()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val blockedStore = TripHistoryStore(blockedDir, scope2)
        assertTrue(blockedStore.awaitPendingIoForTest())
        assertTrue(blockedStore.recordCompletedTrip(1_000L, 601_000L, 10.0, 600L, 80.0, endLabel = "Rollback"))
        assertTrue(blockedStore.addManualFillup(100_000.0, 40.0, 1_000_000L))
        assertTrue(blockedStore.awaitPendingIoForTest())
        assertTrue("Failed history write must roll back RAM snapshot", blockedStore.history.value.trips.isEmpty())
        assertTrue("Failed fillups write must roll back RAM list", blockedStore.fillups.value.isEmpty())
        blockedStore.close()
        scope2.cancel()

        // 3. Cancelled scope falls back synchronously without losing writes or hanging
        val cancelledDir = tmp.newFolder("async_cancelled_scope")
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cancelledScope.cancel()
        val fallbackStore = TripHistoryStore(cancelledDir, cancelledScope)
        assertTrue(fallbackStore.recordCompletedTrip(1_000L, 601_000L, 9.0, 600L, 75.0, endLabel = "SyncFallback"))
        assertTrue(fallbackStore.addManualFillup(100_100.0, 30.0, 2_000_000L))
        assertTrue(fallbackStore.clearManualFillups())
        assertTrue(File(cancelledDir, TripHistoryStore.HISTORY_FILENAME).exists())
        fallbackStore.close()
        // Closed + cancelled scope returns false cleanly on both history & fillups
        assertFalse(fallbackStore.recordCompletedTrip(2_000L, 602_000L, 5.0, 600L, 60.0))
        assertFalse(fallbackStore.addManualFillup(100_500.0, 20.0, 3_000_000L))

        // 4. Pre-hydration clear actions, invalid inputs, future-schema, and unwritable replay rollback
        val seedDir = tmp.newFolder("pre_hydrate_clears")
        val s = TripHistoryStore(seedDir)
        assertTrue(s.recordCompletedTrip(1_000L, 601_000L, 10.0, 600L, 80.0, endLabel = "T1"))
        assertTrue(s.recordParkedPin(55.35, 86.08, 700_000L, "P1"))
        assertTrue(s.addManualFillup(100_000.0, 35.0, 800_000L))
        val scClear = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clearStore = TripHistoryStore(seedDir, scClear)
            clearStore.recordCompletedTrip(1_000L, 601_000L, Double.NaN, 600L, 80.0)
            clearStore.addManualFillup(Double.NaN, 10.0, 900_000L)
            assertTrue(clearStore.clearParkedPin())
            assertTrue(clearStore.clearTripEntries())
            assertTrue(clearStore.clearManualFillups())
            assertTrue(clearStore.awaitPendingIoForTest())
            assertTrue(clearStore.history.value.trips.isEmpty())
            assertNull(clearStore.history.value.parkedPin)
            assertTrue(clearStore.fillups.value.isEmpty())
            clearStore.close()

            // Unwritable disk during pre-hydration replay triggers rollback on both history & fillups
            val unwritableDir = tmp.newFolder("pre_hydrate_unwritable")
            File(unwritableDir, TripHistoryStore.HISTORY_FILENAME).mkdirs()
            File(unwritableDir, TripHistoryStore.FILLUPS_FILENAME).mkdirs()
            val scBlocked = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val preBlocked = TripHistoryStore(unwritableDir, scBlocked)
            preBlocked.recordCompletedTrip(1_000L, 601_000L, 12.0, 600L, 80.0, endLabel = "Fail")
            preBlocked.addManualFillup(100_000.0, 35.0, 800_000L)
            assertTrue(preBlocked.awaitPendingIoForTest())
            assertTrue(preBlocked.history.value.trips.isEmpty())
            assertTrue(preBlocked.fillups.value.isEmpty())
            preBlocked.close()
            scBlocked.cancel()

            // Pre-hydration clear on empty fillups (no-op) + future-schema pre-hydration mutation discard
            val emptyDir = tmp.newFolder("pre_hydrate_empty")
            val scEmpty = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val emptyStore = TripHistoryStore(emptyDir, scEmpty)
            emptyStore.clearManualFillups()
            emptyStore.clearTripEntries()
            assertTrue(emptyStore.awaitPendingIoForTest())
            emptyStore.close()
            scEmpty.cancel()

            val scFut = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val fut2 = TripHistoryStore(futureDir, scFut)
            fut2.recordParkedPin(55.35, 86.08, 900_000L, "IgnoredFuture")
            assertTrue(fut2.awaitPendingIoForTest())
            assertNull(fut2.history.value.parkedPin)
            fut2.close()
            scFut.cancel()
        } finally {
            scClear.cancel()
        }
    }

    // =========================================================================
    // RoutePayloadCodec pure-JVM branch coverage
    // =========================================================================

    @Test
    fun routePayloadCodec_coversOsrmPersistenceRedirectAndPolylineEdgeCases() {
        // 1. hasControlChars
        assertFalse(RoutePayloadCodec.hasControlChars("https://yandex.ru/maps"))
        assertTrue(RoutePayloadCodec.hasControlChars("bad\nurl"))
        assertTrue(RoutePayloadCodec.hasControlChars("bad\u007Furl"))
        assertTrue(RoutePayloadCodec.hasControlChars("bad\u0085url"))

        // 2. encodePolyline5 edge cases (empty, odd length, negative & large deltas)
        assertEquals("", RoutePayloadCodec.encodePolyline5(DoubleArray(0)))
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.35)))
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.35, 86.08, 55.36)))
        val poly = RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.3500, 86.0800, 55.3400, 86.0700, 55.4000, 86.1500))
        assertTrue(poly.isNotEmpty())

        // 3. parseOsrmJson edge cases
        assertNull(RoutePayloadCodec.parseOsrmJson(""))
        assertNull(RoutePayloadCodec.parseOsrmJson("x".repeat(128 * 1024 + 5)))
        assertNull(RoutePayloadCodec.parseOsrmJson("not-json"))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"NoRoute","routes":[]}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[]}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok"}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{}]}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"$poly","distance":0,"duration":10}]}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"$poly","distance":999999999,"duration":10}]}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"$poly","distance":1000,"duration":-1}]}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"$poly","distance":1000,"duration":99999999}]}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"$poly","distance":"bad","duration":10}]}"""))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"$poly","distance":1000,"duration":"bad"}]}"""))
        val okOsrm = RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"$poly","distance":1234.5,"duration":120.4}]}""")
        assertNotNull(okOsrm)
        assertEquals(120, okOsrm!!.durationSeconds)

        // 4. decodeRouteJson edge cases
        val satInt: (JSONObject, String, Int) -> Int = { o, k, d -> o.optInt(k, d) }
        val satLong: (JSONObject, String, Long) -> Long = { o, k, d -> o.optLong(k, d) }
        val sanLabel: (String?) -> String = { it?.trim().orEmpty().ifEmpty { "Маршрут" } }

        assertNull(RoutePayloadCodec.decodeRouteJson("", sanLabel, satInt, satLong))
        assertNull(RoutePayloadCodec.decodeRouteJson("x".repeat(128 * 1024 + 5), sanLabel, satInt, satLong))
        assertNull(RoutePayloadCodec.decodeRouteJson("[]", sanLabel, satInt, satLong))
        assertNull(RoutePayloadCodec.decodeRouteJson("""{"schemaVersion":2}""", sanLabel, satInt, satLong))
        assertNull(RoutePayloadCodec.decodeRouteJson("""{"schemaVersion":1,"destLat":999,"destLon":86}""", sanLabel, satInt, satLong))
        assertNull(RoutePayloadCodec.decodeRouteJson("""{"schemaVersion":1,"destLat":55.35,"destLon":86.08,"polyline":""}""", sanLabel, satInt, satLong))

        // Valid minimal + fallback totalDist / negative remDist / negative eta / null label / huge eta
        val fallbackJson = """
            {"schemaVersion":1,"destLat":55.35,"destLon":86.08,"polyline":"$poly",
             "totalDistMeters":-5,"remainingDistMeters":-1,"etaSeconds":-10,"remainingEtaSeconds":-5,"label":null}
        """.trimIndent()
        val decFallback = RoutePayloadCodec.decodeRouteJson(fallbackJson, sanLabel, satInt, satLong)
        assertNotNull(decFallback)
        assertEquals("Маршрут", decFallback!!.label)
        assertEquals(0, decFallback.etaSeconds)
        assertEquals(0, decFallback.remainingEtaSeconds)

        val overMaxJson = """
            {"schemaVersion":1,"destLat":55.35,"destLon":86.08,"polyline":"$poly",
             "totalDistMeters":999999999,"remainingDistMeters":"bad","etaSeconds":"bad","remainingEtaSeconds":"bad","label":"Дом"}
        """.trimIndent()
        val decOver = RoutePayloadCodec.decodeRouteJson(overMaxJson, sanLabel, satInt, satLong)
        assertNotNull(decOver)
        assertEquals("Дом", decOver!!.label)

        // Round-trip encode -> decode
        val encoded = RoutePayloadCodec.encodeRouteJson(decOver, sanLabel)
        val roundTripped = RoutePayloadCodec.decodeRouteJson(encoded, sanLabel, satInt, satLong)
        assertNotNull(roundTripped)
        assertEquals("Дом", roundTripped!!.label)

        // 5. resolveAllowedRedirect edge cases
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("", "https://yandex.ru/maps"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", null))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", "  "))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/\nmaps", "https://yandex.ru/maps"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", "https://yandex.ru/\rmaps"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/" + "a".repeat(2100), "/maps"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", "/" + "a".repeat(2100)))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("http://yandex.ru/maps", "/maps/1"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://user@yandex.ru/maps", "/maps/1"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru:8443/maps", "/maps/1"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://evil.example/maps", "/maps/1"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", "http://yandex.ru/maps"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", "https://user@yandex.ru/maps"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", "https://yandex.ru:8443/maps"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", "https://evil.example/steal"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru/maps", "://bad uri"))
        assertEquals(
            "https://yandex.ru:443/maps/target",
            RoutePayloadCodec.resolveAllowedRedirect("https://yandex.ru:443/maps/start", "/maps/target")
        )
        // Base (1200) + relative Location (1200) -> resolved > 2048 chars must be rejected
        assertNull(
            RoutePayloadCodec.resolveAllowedRedirect(
                "https://yandex.ru/" + "a".repeat(1_200) + "/x",
                "b".repeat(1_200)
            )
        )
        // Additional decodeRouteJson branches: missing label, valid remainingDist > totalDist, remEta > eta, valid 1-point polyline
        val onePtPoly = RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.35, 86.08))
        assertNull(RoutePayloadCodec.decodeRouteJson("""{"schemaVersion":1,"destLat":55.35,"destLon":86.08,"polyline":"$onePtPoly"}""", sanLabel, satInt, satLong))
        assertNull(RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[null]}"""))
        val clampCheckJson = """
            {"schemaVersion":1,"destLat":55.35,"destLon":86.08,"polyline":"$poly",
             "totalDistMeters":5000.0,"remainingDistMeters":99999.0,"etaSeconds":300,"remainingEtaSeconds":999}
        """.trimIndent()
        val decClamped = RoutePayloadCodec.decodeRouteJson(clampCheckJson, sanLabel, satInt, satLong)
        assertNotNull(decClamped)
        assertEquals(decClamped!!.totalDistMeters, decClamped.remainingDistMeters, 1e-6)
        assertEquals(300, decClamped.remainingEtaSeconds)
    }

    @Test
    fun settingsBackupCodecAndDataSecurityGuards_coverStrictUtf8BomAndAtomicEdgeCases() {
        // 1. SettingsBackupCodec.decodeUtf8BackupBytesStrict edge cases
        assertNull(tools.hulauncher.data.SettingsBackupCodec.decodeUtf8BackupBytesStrict(ByteArray(0)))
        assertNull(tools.hulauncher.data.SettingsBackupCodec.decodeUtf8BackupBytesStrict(ByteArray(100), maxBytes = 10))
        assertEquals("ab", tools.hulauncher.data.SettingsBackupCodec.decodeUtf8BackupBytesStrict("ab".toByteArray(StandardCharsets.UTF_8)))
        assertNull(tools.hulauncher.data.SettingsBackupCodec.decodeUtf8BackupBytesStrict(byteArrayOf(0xEF.toByte(), 0x00, 0x00)))
        assertNull(tools.hulauncher.data.SettingsBackupCodec.decodeUtf8BackupBytesStrict(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0x00)))
        assertNull(tools.hulauncher.data.SettingsBackupCodec.decodeUtf8BackupBytesStrict(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())))
        assertEquals(
            "{}",
            tools.hulauncher.data.SettingsBackupCodec.decodeUtf8BackupBytesStrict(
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), '{'.code.toByte(), '}'.code.toByte())
            )
        )

        // 2. SettingsBackupCodec.decode maintenance null / non-finite / valid numeric fields
        val maintJson = """
            {
              "schemaVersion": 4,
              "maintenance": {
                "oilStartOdoKm": null,
                "gearboxStartOdoKm": "not-a-number",
                "plugsStartOdoKm": 125000.5,
                "brakeFluidStartOdoKm": 120000
              }
            }
        """.trimIndent()
        val decodedMaint = tools.hulauncher.data.SettingsBackupCodec.decode(maintJson)
        assertNotNull(decodedMaint)
        assertEquals(125_000.5, decodedMaint!!.maintenanceConfig.plugsStartOdoKm, 1e-6)

        // 3. DataNetSecurity.parseRetryAfterMs HTTP-date, overflow, zero, invalid bounds + buildUserAgent
        val ua = tools.hulauncher.data.DataNetSecurity.buildUserAgent("3.0.4")
        assertTrue(ua.contains("DriveDeckOS/3.0.4") && ua.contains("github.com/pavelcanton/drivedeck-os"))
        assertTrue(tools.hulauncher.data.DataNetSecurity.buildUserAgent("   ").contains("DriveDeckOS/"))
        assertNull(tools.hulauncher.data.DataNetSecurity.parseRetryAfterMs("0", 1_000L, 1_000L, 5_000L))
        assertNull(tools.hulauncher.data.DataNetSecurity.parseRetryAfterMs("", 1_000L, 1_000L, 5_000L))
        assertNull(tools.hulauncher.data.DataNetSecurity.parseRetryAfterMs("x".repeat(100), 1_000L, 1_000L, 5_000L))
        assertNull(tools.hulauncher.data.DataNetSecurity.parseRetryAfterMs("not-a-date", 1_000L, 1_000L, 5_000L))
        val rfcFmt = java.time.format.DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", java.util.Locale.US)
            .withZone(java.time.ZoneOffset.UTC)
        val pastHttpDate = rfcFmt.format(java.time.Instant.ofEpochMilli(1_600_000_000_000L))
        val futureHttpDate = rfcFmt.format(java.time.Instant.ofEpochMilli(1_900_000_000_000L))
        assertEquals(
            1_000L,
            tools.hulauncher.data.DataNetSecurity.parseRetryAfterMs(pastHttpDate, 1_700_000_000_000L, 1_000L, 5_000L)
        )
        assertEquals(
            5_000L,
            tools.hulauncher.data.DataNetSecurity.parseRetryAfterMs(futureHttpDate, 1_700_000_000_000L, 1_000L, 5_000L)
        )

        // 4. DataJsonSecurity.isSafeJsonPayload + AtomicJsonFileStore.existsOrRecoverable non-existent parent + DataNetSecurity IPv4/IPv6 edge cases
        assertTrue(tools.hulauncher.data.DataJsonSecurity.isSafeJsonPayload("""[1,2,3]""", maxUtf8Bytes = 64))
        assertFalse(tools.hulauncher.data.DataJsonSecurity.isSafeJsonPayload("""123""", maxUtf8Bytes = 64))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(ByteArray(3)))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv6(ByteArray(15)))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(192.toByte(), 0, 0, 1)))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(192.toByte(), 0, 2, 1)))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(192.toByte(), 88, 99, 1)))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(198.toByte(), 18, 0, 1)))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(198.toByte(), 51, 100, 1)))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(203.toByte(), 0, 113, 1)))
        assertFalse(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(100, 64, 0, 1)))
        assertTrue(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(100, 128.toByte(), 0, 1)))
        assertTrue(tools.hulauncher.data.DataNetSecurity.isPublicIpv4(byteArrayOf(192.toByte(), 1, 1, 1)))
        val missingDir = File(tmp.root, "no_such_parent_dir_c3")
        assertFalse(tools.hulauncher.data.AtomicJsonFileStore.existsOrRecoverable(File(missingDir, "a.json")))
        val regParent = File(tmp.root, "reg_parent_c3").apply { writeText("file") }
        assertFalse(tools.hulauncher.data.AtomicJsonFileStore.existsOrRecoverable(File(regParent, "a.json")))
        assertNull(tools.hulauncher.data.AtomicJsonFileStore.readAtomicBytes(File(missingDir, "a.json"), 128))
    }

    @Test
    fun twoGisParserAndDataNetSecurity_coverWrapperTokensDirectionsAndHttpsValidation() {
        // 1. TwoGisAndDeepLinkParser wrappers, prose fallback, directions without origin, port/userinfo rejection
        val wrappedGeo = tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink(
            "   \n\u0007\nhttps://evil.test/x%3a1\nКемерово\n(geo:55.3549,86.0873?q=55.3549,86.0873(Парк (центр)))!"
        )
        assertNotNull(wrappedGeo)
        assertEquals(55.3549, wrappedGeo!!.target.destLat, 1e-4)

        val geoBreak = tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink(
            "<geo:55.3549,86.0873?q=55.3549,86.0873(Точка)> trailing"
        )
        assertNotNull(geoBreak)
        val geoGlued = tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink(
            "<geo:55.3549,86.0873?q=55.3549,86.0873(Точка)>glued"
        )
        assertNotNull(geoGlued)
        assertEquals(55.3549, geoGlued!!.target.destLat, 1e-4)

        val bracketed2gis = tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink(
            "\n\nКафе Сибирь\n[https://2gis.ru/kemerovo/directions/points/%7C86.087314%2C55.354968]."
        )
        assertNotNull(bracketed2gis)
        assertNull(bracketed2gis!!.target.originLat)

        val http2gis = tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink(
            "http://2gis.ru/kemerovo/directions/points/86.0800%2C55.3500%7C86.087314%2C55.354968"
        )
        assertNotNull(http2gis)
        assertNotNull(http2gis!!.target.originLat)

        assertNull(tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru:8443/routeSearch/rsType/car/to/86.08,55.35"))
        assertNull(tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink("dgis://user@2gis.ru/routeSearch/rsType/car/to/86.08,55.35"))
        assertNull(tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink("https://evil.test/p%2fq 55.35, 86.08"))
        assertNull(tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink("https://yandex.ru:8443/maps/?pt=86.08,55.35"))
        assertNull(tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink("https://user@yandex.ru/maps/?pt=86.08,55.35"))
        assertNull(tools.hulauncher.automotive.TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/from/86.08,55.35/to/bad,bad"))

        // 2. DataNetSecurity URL & host validation edge branches
        fun assertThrowsIo(block: () -> Unit) {
            var threw = false
            try { block() } catch (_: java.io.IOException) { threw = true }
            assertTrue("Expected IOException", threw)
        }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.resolvePublicAddresses("   ") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.resolvePublicAddresses("[]") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.resolvePublicAddresses("a%b") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("", 1000, 1000, "UA", "*/*") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("https://a.test/\u2028", 1000, 1000, "UA", "*/*") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("https://a.test/\u2029", 1000, 1000, "UA", "*/*") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("https://a.test/ path", 1000, 1000, "UA", "*/*") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("http://8.8.8.8/", 1000, 1000, "UA", "*/*") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("https://u@8.8.8.8/", 1000, 1000, "UA", "*/*") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8:8443/", 1000, 1000, "UA", "*/*") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("https:///path", 1000, 1000, "UA", "*/*") }
        assertThrowsIo { tools.hulauncher.data.DataNetSecurity.openVerifiedHttpsConnection("https://8.8.8.8%2f/", 1000, 1000, "UA", "*/*") }
    }
}
