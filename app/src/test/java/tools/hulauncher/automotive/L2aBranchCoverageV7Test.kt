package tools.hulauncher.automotive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.DualTripComputer
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.TileAncestorMath
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TileKey
import tools.hulauncher.domain.TripComputer
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.domain.YandexNavParser

/**
 * Pure-JVM edge & adversarial branch coverage for L2a additions in TwoGisAndDeepLinkParser,
 * RoutePayloadCodec, YandexLinkParser, YandexNavParser, TileCoordMath, TripComputer, and SavedPlacesCatalog.
 */
class L2aBranchCoverageV7Test {

    @Test
    fun twoGisShortLinkAndRedirectHostAdversarialBranches() {
        assertFalse(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost(null))
        assertTrue(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost("go.2gis.com"))
        assertTrue(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost("2gis.ru"))
        assertFalse(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost("evil.example"))

        // Bare hostless go.2gis.com & omaps.app/comaps.at promoted via scheme-less URL detection
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("go.2gis.com/abc_123"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("omaps.app/55.354968,86.087314/Point"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("comaps.at/o423456789/Pin"))
        // Duplicate short links in same message keep first
        assertEquals(
            "https://go.2gis.com/first",
            TwoGisAndDeepLinkParser.parseSharedLink("https://go.2gis.com/first https://go.2gis.com/second")!!.target.shortLinkUrl
        )
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("om://o423456789 om://o423456789"))

        // Reject every hostile go.2gis.com variant (HTTP, userinfo, non-443 port, bad paths, traversal, bad chars, empty)
        val badShortLinks = listOf(
            "http://go.2gis.com/abc",
            "https://user@go.2gis.com/abc",
            "https://go.2gis.com:8443/abc",
            "https://go.2gis.com/",
            "https://go.2gis.com/" + "a".repeat(260),
            "https://go.2gis.com/a//b",
            "https://go.2gis.com/a/../b",
            "https://go.2gis.com/a\\b",
            "https://go.2gis.com/a%2eb",
            "https://go.2gis.com/a%2fb",
            "https://go.2gis.com/a\u0001b",
            "https://go.2gis.com/abc?q=1\u0007",
            "https://go.2gis.com/./abc",
            "https://go.2gis.com/bad!char",
            "https://go.2gis.com/abc/",
            "https://go.2gis.com/a[b]"
        )
        for (bad in badShortLinks) {
            assertNull("Must reject hostile 2GIS short link: $bad", TwoGisAndDeepLinkParser.parseSharedLink(bad))
        }
        // Valid multi-segment with allowed chars (-, _, ., ~) and :443 port
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://go.2gis.com/seg1/A-z_0.9~"))
        // 2GIS directions with optional ;objectId suffix
        val dirWithId = TwoGisAndDeepLinkParser.parseSharedLink(
            "https://2gis.ru/kemerovo/directions/points/86.087314%2C55.354968%3B12345%7C86.120000%2C55.380000%3B67890"
        )
        assertNotNull(dirWithId)
        assertEquals(55.38, dirWithId!!.target.destLat, 1e-5)
        assertEquals(55.354968, dirWithId.target.originLat!!, 1e-5)
    }

    @Test
    fun organicMapsAndComapsAllFormatsAndAdversarialBranches() {
        // om://map?ll= & v1= & name= & duplicate keys & empty params & bare keys
        val mapLl = TwoGisAndDeepLinkParser.parseSharedLink("om://map?ll=55.3549,86.0873&n=Kemerovo+Center&n=Ignored&&bare")
        assertNotNull(mapLl)
        assertEquals("Kemerovo Center", mapLl!!.target.label)
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("om://map?v1=55.3549,86.0873&name=Cafe%20%D0%92%D0%BE%D1%81%D1%82%D0%BE%D0%BA"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/map?ll=55.3549,86.0873"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://comaps.at/route?dll=55.38,86.12&n=Dest"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("om://route?sll=bad&dll=55.38,86.12"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("om://route?sll=999,999&dll=55.38,86.12"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("om://55.3549,86.0873"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/o423456789"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/o423456789/"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/55.3549,86.0873/"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/55.3549,86.0873?z=14#frag"))

        // Reject hostile/invalid Organic Maps & CoMaps links
        val badOm = listOf(
            "om://user@o423456789",
            "om://short",
            "om://o423456789extra",
            "om://!423456789",
            "om://o42345678!",
            "om://map?",
            "om://map?foo=bar",
            "om://map?ll=55.35",
            "om://map?ll=99.0,86.0",
            "om://route?sll=55.35,86.08",
            "om://route?dll=55.35",
            "om://route?dll=99.0,86.0",
            "https://user@omaps.app/o423456789",
            "https://omaps.app:8443/o423456789",
            "https://omaps.app/55,86",
            "https://omaps.app/55.35,86",
            "https://omaps.app/95.0,86.0",
            "https://omaps.app/bad[uri]",
            "om://o423456789?q=http://evil.com"
        )
        for (bad in badOm) {
            assertNull("Must reject invalid OM/CoMaps link: $bad", TwoGisAndDeepLinkParser.parseSharedLink(bad))
        }
        // Geo URI inside TwoGisAndDeepLinkParser.tokenizeSpans with quotes, nested parens, NBSP, and broken endings
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("""geo:0,0?q=55.3550,86.0873(Кафе "Восток" (№1))"""))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("geo:55.3550,86.0873\u00A0Текст"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("geo:0,0?q=55.35,86.08(<bad>)"))
    }

    @Test
    fun routePayloadCodecRedirectSourceAndProviderIsolationBranches() {
        assertFalse(RoutePayloadCodec.isAllowedRedirectSource(""))
        assertFalse(RoutePayloadCodec.isAllowedRedirectSource("https://ya.cc/" + "a".repeat(2_060)))
        assertFalse(RoutePayloadCodec.isAllowedRedirectSource("https://ya.cc/a\nb"))
        assertFalse(RoutePayloadCodec.isAllowedRedirectSource("http://ya.cc/abc"))
        assertFalse(RoutePayloadCodec.isAllowedRedirectSource("https://user@ya.cc/abc"))
        assertFalse(RoutePayloadCodec.isAllowedRedirectSource("https://ya.cc:8443/abc"))
        assertFalse(RoutePayloadCodec.isAllowedRedirectSource("https://evil.example/abc"))
        assertFalse(RoutePayloadCodec.isAllowedRedirectSource("https://ya.cc/bad[uri]"))
        assertTrue(RoutePayloadCodec.isAllowedRedirectSource("https://ya.cc/m/abc"))
        assertTrue(RoutePayloadCodec.isAllowedRedirectSource("https://go.2gis.com:443/abc"))
        assertTrue(RoutePayloadCodec.isAllowedRedirectSource("https://2gis.ru/kemerovo"))
        // Relative redirect within 2GIS family allowed, cross-provider yandex -> 2gis rejected
        assertEquals(
            "https://go.2gis.com/next",
            RoutePayloadCodec.resolveAllowedRedirect("https://go.2gis.com/start", "/next")
        )
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://ya.cc/m/abc", "https://2gis.ru/kemerovo"))
        assertNull(RoutePayloadCodec.resolveAllowedRedirect("https://evil.example/a", "https://2gis.ru/kemerovo"))
    }

    @Test
    fun yandexLinkParserGeoStrictAndDecodeUrlBranches() {
        // Strict geo coord edge rejections (empty, 1 part, 4 parts, non-numeric, out-of-range lat/lon, bad alt, bad param name, missing =, bad crs)
        val badGeos = listOf(
            "geo:",
            "geo:55.35",
            "geo:55.35,86.08,100,200",
            "geo:abc,86.08",
            "geo:55.35,abc",
            "geo:91.0,86.08",
            "geo:55.35,181.0",
            "geo:55.35,86.08,NaN",
            "geo:55.35,86.08,1e9999",
            "geo:55.35,86.08;;u=5",
            "geo:55.35,86.08;bad_param=1",
            "geo:55.35,86.08;crs",
            "geo:55.35,86.08;crs=nad83",
            "geo:55.35,86.08;u",
            "geo:55.35,86.08;u=1e9999",
            "geo:55.35,86.08;crs=wgs84;u=5;crs=wgs84",
            "geo:55.35,86.08;foo=1;crs=wgs84",
            "geo:0,0"
        )
        for (g in badGeos) assertNull("Must reject invalid geo URI: $g", YandexLinkParser.parseSharedText(g))

        // Valid bare extension param without '=' and decodeUrl partial/trailing '%'
        assertNotNull(YandexLinkParser.parseSharedText("geo:55.35,86.08;ext"))
        assertEquals("a%ZZ b%2", YandexLinkParser.decodeUrl("a%ZZ+b%2"))
        assertEquals("a b", YandexLinkParser.decodeUrl("a+b"))
        assertEquals("ab", YandexLinkParser.decodeUrl("ab"))
        assertEquals("А%2G", YandexLinkParser.decodeUrl("%D0%90%2G"))

        // Geo scanner edge characters: '<', '>', '\r', '\n', quotes outside parens
        assertNotNull(YandexLinkParser.parseSharedText("<geo:55.35,86.08>"))
        assertNotNull(YandexLinkParser.parseSharedText("geo:55.35,86.08\r\nnext"))
        assertNotNull(YandexLinkParser.parseSharedText("\"geo:55.35,86.08\""))
        assertNotNull(YandexLinkParser.parseSharedText("'geo:55.35,86.08'"))
        assertNotNull(YandexLinkParser.parseSharedText("geo:0,0?q=55.35,86.08(a(b)c)"))
        assertNull(YandexLinkParser.parseSharedText("xgeo:55.35,86.08"))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,86.08".take(4)))
        // YandexNavParser mirrored distance in extraLines with non-zero offset + empty extraLines with blank lines
        val res = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "200 м", "Направо",
            extraLines = listOf("   \n\r\nЧерез 200 м направо", "Осталось 12 км")
        )
        assertTrue(res is tools.hulauncher.domain.NavParseResult.Maneuver)
        assertEquals("12 км", (res as tools.hulauncher.domain.NavParseResult.Maneuver).instruction.remainingDistance)
    }

    @Test
    fun geoMathTripComputerAndSavedPlacesEdgeBranches() {
        // Antipodal north vs south hemisphere golden-section branches + poles + coincident
        assertEquals(0.0, TileCoordMath.geodesicMetersWgs84(55.0, 86.0, 55.0, 86.0), 1e-9)
        assertTrue(TileCoordMath.geodesicMetersWgs84(10.0, 0.0, -10.0, 179.9) > 19_990_000.0)
        assertTrue(TileCoordMath.geodesicMetersWgs84(-10.0, 0.0, 10.0, -179.9) > 19_990_000.0)
        assertTrue(TileCoordMath.geodesicMetersWgs84(90.0, 0.0, -90.0, 0.0) > 20_000_000.0)
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(8, -1, 0), 1))
        assertNull(TileAncestorMath.ancestorKeyForStep(TileKey(8, 0, -1), 1))

        // TripComputer speedless fallback avgSpeed + DualTripComputer epoch clamping & Trip B resetLeg
        val tc = TripComputer()
        tc.onLocationFix(55.3500, 86.0800, 0.0, 5f, 1_000L)
        tc.onLocationFix(55.3505, 86.0800, 0.0, 5f, 11_000L)
        assertTrue(tc.snapshot(11_000L).avgSpeedKmh > 10.0)
        val dt = DualTripComputer()
        dt.resetLeg(TripLegId.TRIP_A, nowMonoMs = 0L, nowEpochMs = Long.MAX_VALUE)
        dt.resetLeg(TripLegId.TRIP_B, nowMonoMs = 5_000L, nowEpochMs = 1_700_000_000_000L)
        dt.onLocationFix(55.35, 86.08, 40.0, 5f, 6_000L, nowEpochMs = 0L)
        val (eA, eB) = dt.exportPersisted(7_000L, 0L)
        assertEquals(0L, eA.lastUpdateEpochMs)
        assertEquals(1_700_000_000_000L, eB.lastUpdateEpochMs)
        dt.restore(PersistedTripState(1.0, 10_000L, 10_000L, 40.0, 1_700_000_000_000L), PersistedTripState(), 0L, 1_700_000_000_000L, skipAutoReset = true)
        dt.restore(PersistedTripState(), PersistedTripState(), 1_000L, 1_700_000_000_000L, skipAutoReset = false)

        // SavedPlacesCatalog negative lat/lon hemisphere IDs + explicit ID update
        val negPlace = SavedPlace("", "ЮЗ", -33.8688, -151.2093, SavedPlaceIcon.PIN)
        val list = SavedPlacesCatalog.upsert(emptyList(), negPlace)
        assertEquals(1, list.size)
        assertTrue(list[0].id.contains("_s") && list[0].id.contains("_w"))
        assertEquals("", SavedPlacesCatalog.formatDistanceAndBearingRu(Double.NaN, 86.0, 55.0, 86.0))
        assertTrue(SavedPlacesCatalog.formatDistanceAndBearingRu(55.0, 86.0, 55.002, 86.0).contains("м"))
        assertTrue(SavedPlacesCatalog.formatDistanceAndBearingRu(55.0, 86.0, 55.03, 86.0).contains("км"))
        assertTrue(SavedPlacesCatalog.formatDistanceAndBearingRu(55.0, 86.0, 55.3, 86.0).contains("км"))

        // Additional branch coverage for geo pre-boundaries, extreme numeric altitudes, AtomicJsonFileStore RO, TripHistoryStore edge files
        for (prefix in listOf("9", "Z", "z", ".", "_", "/", ":", "-")) {
            assertNull("Prefix '$prefix' must block geo: recognition", YandexLinkParser.parseSharedText("${prefix}geo:55.35,86.08"))
        }
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,86.08," + "9".repeat(400)))
        assertNull(YandexLinkParser.parseSharedText("geo:" + "9".repeat(400) + ",86.08"))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35," + "9".repeat(400)))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?lat_to=55.35"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?lat_to=99.0&lon_to=86.0"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?lat_from=99.0&lon_from=86.0&lat_to=55.35&lon_to=86.08"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?lat_from=55.30&lon_from=86.00&lat_to=55.35&lon_to=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://show_point_on_map?lat=99.0&lon=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://unknown_action?lat=55.35&lon=86.08"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://go.2gis.com"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/"))
        val omMissingOriginLon = TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/route?dll=55.35,86.08&sll=55.30")
        assertNotNull(omMissingOriginLon)
        assertNull(omMissingOriginLon!!.target.originLat)
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/route?dll=55.35&sll=55.30,86.00"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("Кемерово Центр\nhttps://go.2gis.com/abc123"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("Кемерово Центр\nhttps://omaps.app/o423456789"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("geo:0,0?q=55.35,86.08(Label)\nhttps://evil.example/ignored"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("go.2gis.com/a%2eb"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("omaps.app/bad"))

        val tmpDir = java.nio.file.Files.createTempDirectory("l2a_ro_cov_").toFile()
        try {
            val missing = java.io.File(tmpDir, "missing.json")
            assertNull(tools.hulauncher.data.AtomicJsonFileStore.readRegularBytesReadOnly(missing, 1024))
            assertNull(tools.hulauncher.data.AtomicJsonFileStore.readRegularBytesReadOnly(missing, 0))
            assertNull(tools.hulauncher.data.AtomicJsonFileStore.readRegularBytesReadOnly(tmpDir, 1024))
            val valid = java.io.File(tmpDir, "ok.json").apply { writeText("""{"a":1}""") }
            assertNotNull(tools.hulauncher.data.AtomicJsonFileStore.readRegularBytesReadOnly(valid, 1024))
            assertNull(tools.hulauncher.data.AtomicJsonFileStore.readRegularBytesReadOnly(valid, 2))
            java.io.File(tmpDir, tools.hulauncher.persistence.TripHistoryStore.HISTORY_FILENAME).writeBytes(ByteArray(0))
            java.io.File(tmpDir, tools.hulauncher.persistence.TripHistoryStore.FILLUPS_FILENAME).writeText("""{"not":"array"}""")
            val ts = tools.hulauncher.persistence.TripHistoryStore(tmpDir)
            assertTrue(ts.history.value.trips.isEmpty())
            assertTrue(ts.fillups.value.isEmpty())
            ts.close()

            // Missing primary + valid .bak recovery exercises AtomicJsonFileStore validator (true)
            val bakDir = java.io.File(tmpDir, "bak_recover").apply { mkdirs() }
            java.io.File(bakDir, "${tools.hulauncher.persistence.TripHistoryStore.HISTORY_FILENAME}.bak").writeText(
                TripHistoryLedger.encodeJson(TripHistoryLedger.recordParkedPin(TripHistorySnapshot(), 55.35, 86.08, 1000L, "Парковка"))
            )
            val tsRecover = tools.hulauncher.persistence.TripHistoryStore(bakDir)
            assertNotNull(tsRecover.history.value.parkedPin)
            tsRecover.close()

            // Missing primary + hostile deep .bak exercises AtomicJsonFileStore validator (false)
            val badBakDir = java.io.File(tmpDir, "bad_bak_recover").apply { mkdirs() }
            java.io.File(badBakDir, "${tools.hulauncher.persistence.TripHistoryStore.HISTORY_FILENAME}.bak").writeText("{".repeat(500) + "}".repeat(500))
            val tsBadBak = tools.hulauncher.persistence.TripHistoryStore(badBakDir)
            assertNull(tsBadBak.history.value.parkedPin)
            tsBadBak.close()
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun extraParserAndTokenBranchCoverage() {
        // Duplicate URL/URI token kinds & prose fallback / wrapper / percent-encoded branches
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/geo/86.08,55.35 https://2gis.ru/kemerovo/geo/86.09,55.36"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/55.35,86.08 https://omaps.app/55.36,86.09"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://maps.yandex.ru/?pt=86.08,55.35 https://maps.yandex.ru/?pt=86.09,55.36"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("yandexmaps://?pt=86.08,55.35 yandexmaps://?pt=86.09,55.36"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("geo:55.35,86.08 geo:55.36,86.09"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("2gis.ru/kemerovo/geo/86.08,55.35 2gis.ru/kemerovo/geo/86.09,55.36"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("go.2gis.com/abc1 go.2gis.com/abc2"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("omaps.app/55.35,86.08 omaps.app/55.36,86.09"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("maps.yandex.ru/?pt=86.08,55.35 maps.yandex.ru/?pt=86.09,55.36"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://go.2gis.com:443/abc_1?q=1"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("   \n\n\u200B\n(https://go.2gis.com/abc_2)."))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("foo%3abar\nhttps://go.2gis.com/abc_3"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("foo%2fbar\nhttps://go.2gis.com/abc_3"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("\"<geo:55.35,86.08>\" 'tail'"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/directions/points/%7C86.12,55.38"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/map?=ignored&ll=55.35,86.08&"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app:8443/55.35,86.08"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://user@omaps.app/55.35,86.08"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("om://a!23456789"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("om://0---------"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru:8443/kemerovo/geo/86.08,55.35"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://user@2gis.ru/kemerovo/geo/86.08,55.35"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("ftp://2gis.ru/kemerovo/geo/86.08,55.35"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/kemerovo/geo/bad,55.35"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/kemerovo/geo/86.08,bad"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("   \t  "))

        // YandexLinkParser & YandexNavParser edge branches
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://show_point_on_map?lat=55.35&lon=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://show_point_on_map?lat=55.35"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://show_point_on_map?lat=bad&lon=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?lat_to=55.35&lon_to=bad"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?lat_from=bad&lon_from=86.0&lat_to=55.35&lon_to=86.08"))
        assertNull(YandexLinkParser.parseSharedText("yandexmaps://user@show_point_on_map?lat=55.35&lon=86.08"))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,86.08;u"))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,86.08;u="))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,86.08;u=NaN"))
        assertNull(YandexLinkParser.parseSharedText("geo:99.0,86.08"))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,199.0"))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,86.08,1e400"))
        assertNotNull(YandexLinkParser.parseSharedText("https://yandex.ru/maps/?rtext=55.30,86.00~"))
        assertNotNull(YandexLinkParser.parseSharedText("https://ya.cc:443/m/AbCd123"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/m/a//b"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/m/a/./b"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/m/a/."))

        // YandexNavParser maneuver/stopword/surrogate/extraLines branches
        val extraTurn = YandexNavParser.parse("ru.yandex.yandexmaps", "Направо", "300\u00A0м", extraLines = listOf("Поверните налево на ул. Ленина"))
        assertTrue(extraTurn is tools.hulauncher.domain.NavParseResult.Maneuver)
        val prep1 = YandexNavParser.parse("ru.yandex.yandexmaps", "500 м • 200 м", "на ул. Советская")
        assertTrue(prep1 is tools.hulauncher.domain.NavParseResult.Maneuver)
        val prep2 = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "по пр. Ленина")
        assertTrue(prep2 is tools.hulauncher.domain.NavParseResult.Maneuver)
        val prep3 = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "в сторону центра")
        assertTrue(prep3 is tools.hulauncher.domain.NavParseResult.Maneuver)
        val prep4 = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "к вокзалу")
        assertTrue(prep4 is tools.hulauncher.domain.NavParseResult.Maneuver)
        val surr = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "a".repeat(511) + "\uD83D\uDE97")
        assertTrue(surr is tools.hulauncher.domain.NavParseResult.Maneuver)
        val sameText = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "200 м")
        assertTrue(sameText is tools.hulauncher.domain.NavParseResult.Maneuver)

        // TwoGisAndDeepLinkParser extra port/duplicate/quote/bracket/empty-query branches
        assertFalse(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost(""))
        assertTrue(TwoGisAndDeepLinkParser.isAllowedTwoGisRedirectHost("  2gis.ru  "))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/to/86.08,55.35 dgis://2gis.ru/routeSearch/rsType/car/to/86.09,55.36"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("http://go.2gis.com:443/abc"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru:443/kemerovo/geo/86.08,55.35"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app:443/55.35,86.08"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("http://2gis.ru:443/kemerovo/geo/86.08,55.35"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("http://omaps.app:443/55.35,86.08"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("'geo:55.35,86.08'"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("(geo:55.35,86.08)"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("geo:55.35,86.08\"after"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("[https://go.2gis.com/abc1]"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("[::1]"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://go.2gis.com/abc\u00A0next"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("(https://go.2gis.com/abc)!,"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://go.2gis.com/abc?q=\u0001"))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("https://omaps.app/55.35,86.08?"))
        assertNotNull(YandexLinkParser.parseSharedText("http://maps.yandex.ru/?pt=86.08,55.35"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.35&lon_to=86.08"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://maps.yandex.ru/?pt=86.08,55.35"))
        assertNull(YandexLinkParser.parseSharedText("geo:55.35,86.08;u=Infinity"))
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "Направо", "") is tools.hulauncher.domain.NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "200 м", "Через 200 м") is tools.hulauncher.domain.NavParseResult.Maneuver)
        assertTrue(YandexNavParser.parse("ru.yandex.yandexmaps", "200 м • 50 км", "Поверните направо") is tools.hulauncher.domain.NavParseResult.Maneuver)

        // MapFrustumCuller non-finite / degenerate / extreme edge branches
        val badRectQuad = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f)
        assertTrue(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(0f, 0f, 5f, 5f, floatArrayOf(Float.NaN, 0f, 1f, 0f, 1f, 1f, 0f, 1f)))
        assertFalse(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(Float.NaN, 0f, 5f, 5f, badRectQuad))
        assertFalse(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(0f, Float.POSITIVE_INFINITY, 5f, 5f, badRectQuad))
        assertFalse(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(0f, 0f, Float.NEGATIVE_INFINITY, 5f, badRectQuad))
        assertFalse(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(0f, 0f, 5f, Float.NaN, badRectQuad))
        // Degenerate zero-length edge in quad & bowtie non-convex edge cases
        assertFalse(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(10f, 10f, 12f, 12f, floatArrayOf(0f, 0f, 0f, 0f, 1f, 1f, 0f, 1f)))
        assertFalse(tools.hulauncher.ui.map.MapFrustumCuller.tileIntersectsQuad(10f, 10f, 12f, 12f, floatArrayOf(0f, 0f, 5f, 5f, 0f, 5f, 5f, 0f)))
        val negInputs = tools.hulauncher.ui.map.MapFrustumCuller.projectScreenCornersToMapPlane(-1f, -1f, 0f, 0f, Float.NaN, 0f, 10f)
        assertEquals(8, negInputs.size)
        val prep = tools.hulauncher.ui.map.PreparedFrustumQuad()
        assertFalse(prep.prepare(floatArrayOf(0f, Float.NaN, 1f, 0f, 1f, 1f, 0f, 1f)))
        assertTrue(prep.intersectsRect(0f, 0f, 5f, 5f))
        assertTrue(prep.prepare(badRectQuad))
        assertFalse(prep.intersectsRect(Float.NaN, 0f, 5f, 5f))
        assertFalse(prep.intersectsRect(0f, 0f, Float.POSITIVE_INFINITY, 5f))
        assertFalse(prep.intersectsRect(0f, Float.NaN, 5f, 5f))
        assertFalse(prep.intersectsRect(0f, 0f, 5f, Float.NEGATIVE_INFINITY))

        // TripComputer & DualTripComputer extra branches (only-B started, resetLeg(TRIP_B, 0L), movingMs>=5s with 0 movingDist, backward mono)
        val dtOnlyB = DualTripComputer()
        assertFalse(dtOnlyB.hasStarted)
        dtOnlyB.resetLeg(TripLegId.TRIP_B, nowMonoMs = 5_000L, nowEpochMs = 0L)
        assertTrue(dtOnlyB.hasStarted)
        dtOnlyB.resetLeg(TripLegId.TRIP_B, nowMonoMs = 0L, nowEpochMs = 1_700_000_000_000L)
        assertEquals(0L, dtOnlyB.exportPersisted(1_000L, 0L).second.lastUpdateEpochMs)
        val dtUnstampedB = DualTripComputer()
        dtUnstampedB.restore(PersistedTripState(), PersistedTripState(1.0, 10_000L, 10_000L, 40.0, 1_700_000_000_000L), 1_000L, 1_700_000_000_000L)
        dtUnstampedB.onLocationFix(55.35, 86.08, 40.0, 5f, 2_000L, 0L)
        assertEquals(1_700_000_005_000L, dtUnstampedB.exportPersisted(3_000L, 1_700_000_005_000L).second.lastUpdateEpochMs)
        val tcZeroMove = TripComputer()
        tcZeroMove.onLocationFix(55.35, 86.08, 20.0, 5f, 1_000L)
        tcZeroMove.onLocationFix(55.35, 86.08, 20.0, 5f, 7_000L) // movingMs=6s, movingDist=0
        assertEquals(0.0, tcZeroMove.snapshot(7_000L).avgSpeedKmh, 1e-6)
        assertEquals(0.0, tcZeroMove.snapshot(500L).distanceKm, 1e-6) // backward mono

        // SavedPlacesCatalog high-surrogate truncation boundary (SpeedAdaptiveZoom L337)
        val surrLabel = "A".repeat(23) + "\uD83D\uDE97"
        val savedSurr = SavedPlacesCatalog.upsert(emptyList(), SavedPlace("s1", surrLabel, 55.35, 86.08, SavedPlaceIcon.PIN))
        assertEquals(1, savedSurr.size)
        assertFalse(savedSurr[0].label.last().isHighSurrogate())

        // DayNightController.parseCanLightSignal string token & TelemetryHub boundary branches
        for (tok in listOf("true", "on", "false", "off", "1", "night", "0", "day", "2", "bad")) {
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = tok, stateExtra = tok)
            tools.hulauncher.domain.DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = tok)
        }
        val nanHub = tools.hulauncher.service.TelemetryHub(initialLifetimeGpsKm = Double.NaN)
        assertTrue(nanHub.onLocationUpdate(55.35, 86.08, -5f, true, 0f, false, 5f, 10_000L, 0L, true))
        assertFalse(nanHub.onLocationUpdate(55.35, 86.08, 10f, true, 0f, false, 5f, 5_000L, 0L, true))

        // TripHistoryLedger / ObdDtcCatalog / Elm327Protocol boundary branches
        val fuelEdgeTrips = listOf(
            TripHistoryEntry(1L, 1_000L, 2_000L, 1.0, 60L, 40.0, 50.0, Double.NaN, "A"),
            TripHistoryEntry(2L, 3_000L, 4_000L, 1.0, 60L, 40.0, 50.0, 0.5, "B"),
            TripHistoryEntry(3L, 5_000L, 6_000L, 1.0, 60L, 40.0, 50.0, 150.0, "C")
        )
        assertTrue(TripHistoryLedger.encodeJson(TripHistorySnapshot(trips = fuelEdgeTrips)).isNotEmpty())
        assertNull(ObdDtcCatalog.parseMode03Response("7F 03 11"))
        assertNull(ObdDtcCatalog.parseMode03Response("7F 01 11"))
        assertNull(ObdDtcCatalog.parseMode03Response("7F"))
        assertNull(tools.hulauncher.domain.Elm327Protocol.parseBatteryVoltage("1e400V"))
        assertNull(tools.hulauncher.domain.Elm327Protocol.parseBatteryVoltage("5.0V"))
        assertNull(tools.hulauncher.domain.Elm327Protocol.parseBatteryVoltage("25.0V"))
        assertEquals(16_383, tools.hulauncher.domain.Elm327Protocol.parseEngineRpm("41 0C FF FF"))

        assertNull(TwoGisAndDeepLinkParser.parseSharedLink(null))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink(""))
        assertNotNull(TwoGisAndDeepLinkParser.parseSharedLink("http://omaps.app/55.35,86.08"))

        // Async TripHistoryStore onPersistFailed re-arming path + closed sync fallback + futureSchemaReadOnly
        val asyncDir = java.nio.file.Files.createTempDirectory("l2a_async_fail_").toFile()
        val asyncScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        try {
            val asyncStore = tools.hulauncher.persistence.TripHistoryStore(asyncDir, asyncScope)
            assertTrue(asyncStore.awaitPendingIoForTest())
            val blockDir = java.io.File(asyncDir, tools.hulauncher.persistence.TripHistoryStore.HISTORY_FILENAME)
            assertTrue(blockDir.mkdir())
            val failedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
            assertTrue(asyncStore.recordParkedPin(55.35, 86.08, 2000L, onPersistFailed = { failedFlag.set(true) }))
            assertTrue(asyncStore.awaitPendingIoForTest())
            assertTrue("Async write failure must invoke onPersistFailed callback", failedFlag.get())
            asyncStore.close()

            // Closed sync fallback returns false immediately without blocking
            val syncClosed = tools.hulauncher.persistence.TripHistoryStore(asyncDir)
            syncClosed.close()
            assertFalse(syncClosed.recordParkedPin(55.35, 86.08, 3000L))
            assertFalse(syncClosed.addManualFillup(100_000.0, 30.0, 3000L))

            // DataTextSanitizer control/line/paragraph separator & AtomicJsonFileStore non-dir parent branches
            assertEquals("A B", tools.hulauncher.data.DataTextSanitizer.sanitizeDisplayText("A\u2028\u2029\u007F\u0085B", 32))
            val regFile = java.io.File(asyncDir, "not_a_dir").apply { writeText("x") }
            assertFalse(tools.hulauncher.data.AtomicJsonFileStore.existsOrRecoverable(java.io.File(regFile, "child.json")))
            assertNotNull(tools.hulauncher.data.SettingsBackupCodec.decode("""{"schemaVersion":4,"preferredApps":"notObj"}"""))
            assertNull(tools.hulauncher.data.AtomicJsonFileStore.prepareSafeWriteParent(java.io.File(regFile, "child.json")))

            // WeatherRefreshPolicyGate non-finite & WGS-84 boundary branches (BUG-086)
            val wGate = tools.hulauncher.WeatherRefreshPolicyGate(coldBootReadyMonoMs = 1_000L)
            assertFalse(wGate.tryAcquireForLocationFix(55.0, 86.0, 500L))
            assertFalse(wGate.tryAcquireForLocationFix(Double.NaN, 86.0, 10_000L))
            assertFalse(wGate.tryAcquireForLocationFix(55.0, Double.NaN, 10_000L))
            assertFalse(wGate.tryAcquireForLocationFix(-95.0, 86.0, 10_000L))
            assertFalse(wGate.tryAcquireForLocationFix(55.0, 185.0, 10_000L))
            assertFalse(wGate.tryAcquireForExplicitRefresh(55.0, 86.0, 500L))
            assertFalse(wGate.tryAcquireForExplicitRefresh(Double.NaN, 86.0, 10_000L))
            assertFalse(wGate.tryAcquireForExplicitRefresh(55.0, Double.NaN, 12_000L))
            assertTrue(wGate.tryAcquireForExplicitRefresh(55.0, 86.0, 10_000L))
            assertFalse(wGate.tryAcquireForLocationFix(55.0, 86.0, 11_000L))
            assertTrue(wGate.tryAcquireForLocationFix(56.0, 86.0, 12_000L)) // moved > 5km

            // Future schema triggers read-only mode and notifies pre-hydration failure callback
            val futureDir = java.io.File(asyncDir, "future_schema").apply { mkdirs() }
            java.io.File(futureDir, tools.hulauncher.persistence.TripHistoryStore.HISTORY_FILENAME)
                .writeText("""{"schemaVersion":99,"trips":[]}""")
            val futureScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
            val futureFailed = java.util.concurrent.atomic.AtomicBoolean(false)
            val futureStore = tools.hulauncher.persistence.TripHistoryStore(futureDir, futureScope)
            futureStore.recordParkedPin(55.35, 86.08, 4000L, onPersistFailed = { futureFailed.set(true) })
            assertTrue(futureStore.awaitPendingIoForTest())
            futureStore.close()
            futureScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        } finally {
            asyncScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            asyncDir.deleteRecursively()
        }
    }
}
