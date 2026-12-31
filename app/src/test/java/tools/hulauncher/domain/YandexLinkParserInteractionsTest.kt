package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class YandexLinkParserInteractionsTest {

    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
        private const val NSK_LAT = 55.008353
        private const val NSK_LON = 82.935733
    }

    // -------------------------------------------------------------------------
    // Group 1: parseSharedText coordinate URLs (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun parseSharedText_rtextLatLonVsLonLatParamsGeoUriYandexNaviAndPlainCoords() {
        // 1. rtext uses strict LAT,LON order with optional origin~dest
        val rtext = YandexLinkParser.parseSharedText(
            "https://yandex.ru/maps/?rtext=$KEM_LAT,$KEM_LON~$NSK_LAT,$NSK_LON&rtt=auto"
        )
        assertNotNull(rtext)
        assertEquals(NSK_LAT, rtext!!.destLat, 1e-6)
        assertEquals(NSK_LON, rtext.destLon, 1e-6)
        assertEquals(KEM_LAT, rtext.originLat!!, 1e-6)
        assertEquals(KEM_LON, rtext.originLon!!, 1e-6)
        assertNull(rtext.shortLinkUrl)

        // 2. whatshere[point], pt, and ll use strict LON,LAT order!
        val whatshere = YandexLinkParser.parseSharedText(
            "https://yandex.ru/maps/64/kemerovo/?ll=86.080000%2C55.350000&whatshere%5Bpoint%5D=86.087314%2C55.354968&whatshere%5Bname%5D=%D0%9F%D0%BB%D0%BE%D1%89%D0%B0%D0%B4%D1%8C+%D0%A1%D0%BE%D0%B2%D0%B5%D1%82%D0%BE%D0%B2"
        )
        assertNotNull(whatshere)
        assertEquals(KEM_LAT, whatshere!!.destLat, 1e-6)
        assertEquals(KEM_LON, whatshere.destLon, 1e-6)
        assertEquals("Площадь Советов", whatshere.label)

        val pt = YandexLinkParser.parseSharedText("https://yandex.ru/maps/?pt=86.08,55.35~82.935733,55.008353")
        assertEquals(NSK_LAT, pt!!.destLat, 1e-6)
        assertEquals(NSK_LON, pt.destLon, 1e-6)

        val ll = YandexLinkParser.parseSharedText("https://yandex.ru/maps/?ll=86.087314,55.354968&z=16")
        assertEquals(KEM_LAT, ll!!.destLat, 1e-6)
        assertEquals(KEM_LON, ll.destLon, 1e-6)

        // 3. geo: URI with parenthesized label
        val geo = YandexLinkParser.parseSharedText("geo:55.354968,86.087314?q=55.354968,86.087314(%D0%9A%D0%B5%D0%BC%D0%B5%D1%80%D0%BE%D0%B2%D0%BE)")
        assertNotNull(geo)
        assertEquals(KEM_LAT, geo!!.destLat, 1e-6)
        assertEquals(KEM_LON, geo.destLon, 1e-6)
        assertEquals("Кемерово", geo.label)

        // 4. yandexnavi://build_route_on_map
        val navi = YandexLinkParser.parseSharedText(
            "yandexnavi://build_route_on_map?lat_from=$KEM_LAT&lon_from=$KEM_LON&lat_to=$NSK_LAT&lon_to=$NSK_LON"
        )
        assertNotNull(navi)
        assertEquals(NSK_LAT, navi!!.destLat, 1e-6)
        assertEquals(NSK_LON, navi.destLon, 1e-6)
        assertEquals(KEM_LAT, navi.originLat!!, 1e-6)
        assertEquals(KEM_LON, navi.originLon!!, 1e-6)

        // 5. Plain lat, lon text
        val plain = YandexLinkParser.parseSharedText("55.354968, 86.087314")
        assertNotNull(plain)
        assertEquals(KEM_LAT, plain!!.destLat, 1e-6)
        assertEquals(KEM_LON, plain.destLon, 1e-6)
    }

    @Test
    fun parseSharedText_multiWaypointRtextZeroOriginGeoFallbackAndLabel64CharCap() {
        // Multi-waypoint rtext picks first as origin and last as destination
        val multi = YandexLinkParser.parseSharedText(
            "https://yandex.ru/maps/?rtext=55.35,86.08~56.48,84.94~55.01,82.93"
        )
        assertNotNull(multi)
        assertEquals(55.35, multi!!.originLat!!, 1e-6)
        assertEquals(86.08, multi.originLon!!, 1e-6)
        assertEquals(55.01, multi.destLat, 1e-6)
        assertEquals(82.93, multi.destLon, 1e-6)

        // rtext with empty origin (~dest) leaves origin null
        val destOnly = YandexLinkParser.parseSharedText("yandexmaps://maps.yandex.ru/?rtext=~55.008353,82.935733&rtt=auto")
        assertNull(destOnly!!.originLat)
        assertNull(destOnly.originLon)
        assertEquals(NSK_LAT, destOnly.destLat, 1e-6)

        // geo:0,0?q=lat,lon(Label) falls back cleanly to q= coordinates
        val geoZero = YandexLinkParser.parseSharedText("geo:0,0?q=55.354968,86.087314(Автосервис)")
        assertNotNull(geoZero)
        assertEquals(KEM_LAT, geoZero!!.destLat, 1e-6)
        assertEquals(KEM_LON, geoZero.destLon, 1e-6)
        assertEquals("Автосервис", geoZero.label)

        // Label strictly capped at 64 chars
        val longTitle = "А".repeat(100)
        val capped = YandexLinkParser.parseSharedText("$longTitle\n55.354968, 86.087314")
        assertNotNull(capped)
        assertEquals(64, capped!!.label.length)
    }

    @Test
    fun parseSharedText_rejectsZeroZeroOutOfRangeBlankGarbageAndSsrfUrls() {
        assertNull(YandexLinkParser.parseSharedText(null))
        assertNull(YandexLinkParser.parseSharedText(""))
        assertNull(YandexLinkParser.parseSharedText("   \t\n  "))
        assertNull(YandexLinkParser.parseSharedText("Просто сообщение без координат"))

        // Reject (0, 0) Null Island across all formats
        assertNull(YandexLinkParser.parseSharedText("0.0, 0.0"))
        assertNull(YandexLinkParser.parseSharedText("geo:0,0"))
        assertNull(YandexLinkParser.parseSharedText("https://yandex.ru/maps/?ll=0,0"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=0&lon_to=0"))

        // Out-of-range latitude/longitude rejected
        assertNull(YandexLinkParser.parseSharedText("91.5, 86.0"))
        assertNull(YandexLinkParser.parseSharedText("55.35, 181.2"))
        assertNull(YandexLinkParser.parseSharedText("https://yandex.ru/maps/?rtext=~-95.0,86.0"))
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.0&lon_to=-185.0"))

        // SSRF / arbitrary internal URLs without coord params are rejected (and do NOT fall back to plain coords)
        assertNull(YandexLinkParser.parseSharedText("http://127.0.0.1:8080/internal 55.35, 86.08"))
        assertNull(YandexLinkParser.parseSharedText("http://169.254.169.254/latest/meta-data/"))
        assertNull(YandexLinkParser.parseSharedText("https://evil.example.com/maps/-/abc123"))
    }

    @Test
    fun parseSharedText_priorityOrderBetweenUrlShortLinkGeoAndPlainCoordsInMixedShare() {
        // Explicit coordinate URL wins over plain coords in the same message
        val mixedUrlAndPlain = YandexLinkParser.parseSharedText(
            "Старая точка 50.0, 50.0\nhttps://yandex.ru/maps/?ll=86.087314,55.354968"
        )
        assertNotNull(mixedUrlAndPlain)
        assertEquals(KEM_LAT, mixedUrlAndPlain!!.destLat, 1e-6)
        assertEquals(KEM_LON, mixedUrlAndPlain.destLon, 1e-6)

        // When URL has no coords and is not a Yandex short link, geo: URI still succeeds if present
        val infoUrlPlusGeo = YandexLinkParser.parseSharedText(
            "https://example.org/place\ngeo:55.008353,82.935733?q=Вокзал"
        )
        assertNotNull(infoUrlPlusGeo)
        assertEquals(NSK_LAT, infoUrlPlusGeo!!.destLat, 1e-6)
        assertEquals(NSK_LON, infoUrlPlusGeo.destLon, 1e-6)
        assertEquals("Вокзал", infoUrlPlusGeo.label)
    }

    @Test
    fun parseSharedText_urlEncodedCyrillicLabelsAndDeterministicRepeatParsing() {
        val raw = "https://yandex.ru/maps/?whatshere%5Bpoint%5D=86.087314%2C55.354968&text=%D0%9A%D0%B5%D0%BC%D0%B5%D1%80%D0%BE%D0%B2%D0%BE%20%D0%A6%D0%B5%D0%BD%D1%82%D1%80#frag"
        val first = YandexLinkParser.parseSharedText(raw)
        assertNotNull(first)
        assertEquals("Кемерово Центр", first!!.label)
        assertEquals(KEM_LAT, first.destLat, 1e-6)
        assertEquals(KEM_LON, first.destLon, 1e-6)
        repeat(10) {
            assertEquals(first, YandexLinkParser.parseSharedText(raw))
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: Short-link detection (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun shortLinks_detectsAllAllowedYandexDomainsAndYaCcPaths() {
        val validShortUrls = listOf(
            "https://yandex.ru/maps/-/CHaBc123",
            "https://maps.yandex.ru/-/CHxYz999",
            "https://yandex.com/maps/-/CDu7K2mP",
            "https://maps.yandex.com/-/CDu7K2mP",
            "https://ya.cc/t/AbCdEf123"
        )
        for (url in validShortUrls) {
            val parsed = YandexLinkParser.parseSharedText(url)
            assertNotNull("Expected short link target for $url", parsed)
            assertEquals(url, parsed!!.shortLinkUrl)
            assertTrue(parsed.destLat.isNaN())
            assertTrue(parsed.destLon.isNaN())
        }
    }

    @Test
    fun shortLinks_trailingPunctuationTrimmedAndMinimalPathBoundaries() {
        val punctuated = YandexLinkParser.parseSharedText("Едем сюда: https://yandex.ru/maps/-/CHaBc123!?)")
        assertNotNull(punctuated)
        assertEquals("https://yandex.ru/maps/-/CHaBc123", punctuated!!.shortLinkUrl)

        // Minimal ya.cc path: "/" alone (length 1) rejected, "/a" (length 2) accepted
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc/"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc"))
        val minYaCc = YandexLinkParser.parseSharedText("https://ya.cc/a")
        assertNotNull(minYaCc)
        assertEquals("https://ya.cc/a", minYaCc!!.shortLinkUrl)
    }

    @Test
    fun shortLinks_rejectsHttpUserinfoNonShortPathsAndSpoofedDomains() {
        val rejected = listOf(
            "http://yandex.ru/maps/-/CHaBc123",            // plain HTTP rejected (HTTPS-only)
            "http://ya.cc/t/AbCd",                          // plain HTTP rejected
            "https://yandex.ru@evil.com/maps/-/CHaBc123",   // userinfo spoof
            "https://user:pass@yandex.ru/maps/-/CHaBc123",  // userinfo present
            "https://yandex.ru/maps/64/kemerovo/",          // non-short path without coords
            "https://yandex.ru/search/?text=maps",          // non-short path
            "https://maps.yandex.ru.evil.com/-/CHaBc123",   // spoofed host
            "https://sub.ya.cc/t/AbCd"                      // unauthorized subdomain
        )
        for (url in rejected) {
            assertNull("Must reject '$url'", YandexLinkParser.parseSharedText(url))
        }
    }

    @Test
    fun shortLinks_mixedCyrillicShareProseExtractsCleanLabelAndShortUrl() {
        val shareText = """
            ТЦ Лапландия
            Октябрьский проспект, 34, Кемерово
            https://yandex.ru/maps/-/CHu99Kmr.
        """.trimIndent()
        val parsed = YandexLinkParser.parseSharedText(shareText)
        assertNotNull(parsed)
        assertEquals("ТЦ Лапландия", parsed!!.label)
        assertEquals("https://yandex.ru/maps/-/CHu99Kmr", parsed.shortLinkUrl)
        assertTrue(parsed.destLat.isNaN() && parsed.destLon.isNaN())
    }

    @Test
    fun shortLinks_explicitCoordUrlWinsOverShortLinkAndDeterministic() {
        val text = "https://yandex.ru/maps/-/CHu99Kmr\nhttps://yandex.ru/maps/?ll=86.087314,55.354968"
        val first = YandexLinkParser.parseSharedText(text)
        assertNotNull(first)
        // Loop checks every URL token and immediately returns on the coordinate URL
        assertNull(first!!.shortLinkUrl)
        assertEquals(KEM_LAT, first.destLat, 1e-6)
        assertEquals(KEM_LON, first.destLon, 1e-6)
        assertEquals(first, YandexLinkParser.parseSharedText(text))
    }

    // -------------------------------------------------------------------------
    // Group 3: isAllowedRedirectHost (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun isAllowedRedirectHost_acceptsAllFiveExactAllowlistedHosts() {
        val allowed = listOf(
            "yandex.ru",
            "maps.yandex.ru",
            "m.maps.yandex.ru",
            "www.yandex.ru",
            "yandex.com",
            "maps.yandex.com",
            "m.maps.yandex.com",
            "www.yandex.com",
            "ya.cc"
        )
        for (host in allowed) {
            assertTrue("Expected allowlisted host '$host'", YandexLinkParser.isAllowedRedirectHost(host))
        }
    }

    @Test
    fun isAllowedRedirectHost_caseInsensitiveAndWhitespaceTrimBoundaries() {
        assertTrue(YandexLinkParser.isAllowedRedirectHost("YANDEX.RU"))
        assertTrue(YandexLinkParser.isAllowedRedirectHost("Maps.Yandex.Ru"))
        assertTrue(YandexLinkParser.isAllowedRedirectHost("  ya.cc  "))
        assertTrue(YandexLinkParser.isAllowedRedirectHost("\tMAPS.YANDEX.COM\n"))
        // Trailing dot FQDN is NOT in exact allowlist
        assertFalse(YandexLinkParser.isAllowedRedirectHost("yandex.ru."))
    }

    @Test
    fun isAllowedRedirectHost_rejectsSubdomainsSpoofedSuffixesIpLiteralsPortsAndUserinfo() {
        val blocked = listOf(
            "evil.yandex.ru",
            "api.maps.yandex.ru",
            "sub.ya.cc",
            "yandex.ru.evil.com",
            "evilyandex.ru",
            "evil-ya.cc",
            "127.0.0.1",
            "169.254.169.254",
            "192.168.1.1",
            "[::1]",
            "localhost",
            "https://yandex.ru",
            "http://yandex.ru",
            "yandex.ru:443",
            "yandex.ru@evil.com",
            "evil.com@yandex.ru",
            "yandex.ru/maps"
        )
        for (host in blocked) {
            assertFalse("Host '$host' must be rejected", YandexLinkParser.isAllowedRedirectHost(host))
        }
    }

    @Test
    fun isAllowedRedirectHost_simulatesMultiHopRedirectChainAcceptAndAbortOnEscape() {
        val safeChain = listOf("ya.cc", "yandex.ru", "maps.yandex.ru")
        assertTrue(safeChain.all { YandexLinkParser.isAllowedRedirectHost(it) })

        val hijackedChain = listOf("ya.cc", "yandex.ru", "maps.yandex.ru.attacker.test")
        assertFalse(hijackedChain.all { YandexLinkParser.isAllowedRedirectHost(it) })
        assertEquals(2, hijackedChain.indexOfFirst { !YandexLinkParser.isAllowedRedirectHost(it) })
    }

    @Test
    fun isAllowedRedirectHost_nullBlankControlCharsAndDeterministicPurity() {
        assertFalse(YandexLinkParser.isAllowedRedirectHost(null))
        assertFalse(YandexLinkParser.isAllowedRedirectHost(""))
        assertFalse(YandexLinkParser.isAllowedRedirectHost("   "))
        assertFalse(YandexLinkParser.isAllowedRedirectHost("yandex\u0000.ru"))
        repeat(10) {
            assertTrue(YandexLinkParser.isAllowedRedirectHost("maps.yandex.ru"))
            assertFalse(YandexLinkParser.isAllowedRedirectHost("maps.google.com"))
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: buildYandexMapsRouteUri & buildYandexNaviRouteUri (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun buildRouteUris_nominalWithAndWithoutOriginForMapsAndNavi() {
        assertEquals(
            "yandexmaps://maps.yandex.ru/?rtext=55.354968,86.087314~55.008353,82.935733&rtt=auto",
            YandexLinkParser.buildYandexMapsRouteUri(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        )
        assertEquals(
            "yandexmaps://maps.yandex.ru/?rtext=~55.008353,82.935733&rtt=auto",
            YandexLinkParser.buildYandexMapsRouteUri(null, null, NSK_LAT, NSK_LON)
        )
        assertEquals(
            "yandexnavi://build_route_on_map?lat_from=55.354968&lon_from=86.087314&lat_to=55.008353&lon_to=82.935733",
            YandexLinkParser.buildYandexNaviRouteUri(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        )
        assertEquals(
            "yandexnavi://build_route_on_map?lat_to=55.008353&lon_to=82.935733",
            YandexLinkParser.buildYandexNaviRouteUri(null, null, NSK_LAT, NSK_LON)
        )
    }

    @Test
    fun buildRouteUris_localeUsDotDecimalSafetyUnderRussianLocaleAndExact6Decimals() {
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ru-RU"))
            val mapsUri = YandexLinkParser.buildYandexMapsRouteUri(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
            val naviUri = YandexLinkParser.buildYandexNaviRouteUri(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
            assertTrue("Maps URI must use US dot decimals under ru-RU locale", mapsUri.contains("55.354968,86.087314~55.008353,82.935733"))
            assertTrue("Navi URI must use US dot decimals under ru-RU locale", naviUri.contains("lat_from=55.354968&lon_from=86.087314"))
            assertFalse("Navi URI must never emit decimal commas", naviUri.contains(','))
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun buildRouteUris_invalidDestReturnsEmptyAndNonFiniteOrZeroOriginFallsBackToDestOnly() {
        // Invalid destinations return empty string
        assertEquals("", YandexLinkParser.buildYandexMapsRouteUri(KEM_LAT, KEM_LON, Double.NaN, NSK_LON))
        assertEquals("", YandexLinkParser.buildYandexMapsRouteUri(KEM_LAT, KEM_LON, 0.0, 0.0))
        assertEquals("", YandexLinkParser.buildYandexMapsRouteUri(KEM_LAT, KEM_LON, 91.0, NSK_LON))
        assertEquals("", YandexLinkParser.buildYandexNaviRouteUri(KEM_LAT, KEM_LON, NSK_LAT, Double.POSITIVE_INFINITY))
        assertEquals("", YandexLinkParser.buildYandexNaviRouteUri(KEM_LAT, KEM_LON, 0.0, 0.0))
        assertEquals("", YandexLinkParser.buildYandexNaviRouteUri(KEM_LAT, KEM_LON, NSK_LAT, -181.0))

        // Invalid / non-finite / partial / (0,0) origins cleanly fall back to destination-only URI
        val expectedMapsDestOnly = "yandexmaps://maps.yandex.ru/?rtext=~55.008353,82.935733&rtt=auto"
        val expectedNaviDestOnly = "yandexnavi://build_route_on_map?lat_to=55.008353&lon_to=82.935733"
        val badOrigins = listOf(
            Double.NaN to KEM_LON,
            KEM_LAT to Double.NEGATIVE_INFINITY,
            0.0 to 0.0,
            95.0 to KEM_LON,
            KEM_LAT to null,
            null to KEM_LON
        )
        for ((oLat, oLon) in badOrigins) {
            assertEquals(expectedMapsDestOnly, YandexLinkParser.buildYandexMapsRouteUri(oLat, oLon, NSK_LAT, NSK_LON))
            assertEquals(expectedNaviDestOnly, YandexLinkParser.buildYandexNaviRouteUri(oLat, oLon, NSK_LAT, NSK_LON))
        }
    }

    @Test
    fun buildRouteUris_fullRoundTripThroughParseSharedTextPreservesOriginAndDestination() {
        // With origin
        val mapsWithOrigin = YandexLinkParser.buildYandexMapsRouteUri(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        val parsedMaps = YandexLinkParser.parseSharedText(mapsWithOrigin)
        assertNotNull(parsedMaps)
        assertEquals(KEM_LAT, parsedMaps!!.originLat!!, 1e-6)
        assertEquals(KEM_LON, parsedMaps.originLon!!, 1e-6)
        assertEquals(NSK_LAT, parsedMaps.destLat, 1e-6)
        assertEquals(NSK_LON, parsedMaps.destLon, 1e-6)

        val naviWithOrigin = YandexLinkParser.buildYandexNaviRouteUri(KEM_LAT, KEM_LON, NSK_LAT, NSK_LON)
        val parsedNavi = YandexLinkParser.parseSharedText(naviWithOrigin)
        assertNotNull(parsedNavi)
        assertEquals(KEM_LAT, parsedNavi!!.originLat!!, 1e-6)
        assertEquals(KEM_LON, parsedNavi.originLon!!, 1e-6)
        assertEquals(NSK_LAT, parsedNavi.destLat, 1e-6)
        assertEquals(NSK_LON, parsedNavi.destLon, 1e-6)

        // Without origin
        val mapsDestOnly = YandexLinkParser.buildYandexMapsRouteUri(null, null, NSK_LAT, NSK_LON)
        val parsedMapsDest = YandexLinkParser.parseSharedText(mapsDestOnly)!!
        assertNull(parsedMapsDest.originLat)
        assertNull(parsedMapsDest.originLon)
        assertEquals(NSK_LAT, parsedMapsDest.destLat, 1e-6)
        assertEquals(NSK_LON, parsedMapsDest.destLon, 1e-6)

        val naviDestOnly = YandexLinkParser.buildYandexNaviRouteUri(null, null, NSK_LAT, NSK_LON)
        val parsedNaviDest = YandexLinkParser.parseSharedText(naviDestOnly)!!
        assertNull(parsedNaviDest.originLat)
        assertNull(parsedNaviDest.originLon)
        assertEquals(NSK_LAT, parsedNaviDest.destLat, 1e-6)
        assertEquals(NSK_LON, parsedNaviDest.destLon, 1e-6)
    }

    @Test
    fun buildRouteUris_negativeHemisphereCoordinatesAndDeterministicOutput() {
        val m1 = YandexLinkParser.buildYandexMapsRouteUri(-33.868820, 151.209290, -34.603722, -58.381592)
        val m2 = YandexLinkParser.buildYandexMapsRouteUri(-33.868820, 151.209290, -34.603722, -58.381592)
        assertEquals(m1, m2)
        val roundTripped = YandexLinkParser.parseSharedText(m1)!!
        assertEquals(-33.868820, roundTripped.originLat!!, 1e-6)
        assertEquals(151.209290, roundTripped.originLon!!, 1e-6)
        assertEquals(-34.603722, roundTripped.destLat, 1e-6)
        assertEquals(-58.381592, roundTripped.destLon, 1e-6)

        val n1 = YandexLinkParser.buildYandexNaviRouteUri(-33.868820, 151.209290, -34.603722, -58.381592)
        assertEquals(n1, YandexLinkParser.buildYandexNaviRouteUri(-33.868820, 151.209290, -34.603722, -58.381592))
        val rtNavi = YandexLinkParser.parseSharedText(n1)!!
        assertEquals(-34.603722, rtNavi.destLat, 1e-6)
        assertEquals(-58.381592, rtNavi.destLon, 1e-6)
    }

    @Test
    fun adversarialShortLinkPortsTraversalGeoInUrlTrailingTildeBlankLabelAndRedosGuard() {
        // Non-443 ports rejected; explicit :443 allowed
        assertNull(YandexLinkParser.parseSharedText("https://yandex.ru:8443/maps/-/CHaBc123"))
        assertNull(YandexLinkParser.parseSharedText("https://yandex.ru:8080/maps/-/CHaBc123"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc:1337/abc"))
        assertNull(YandexLinkParser.parseSharedText("https://ya.cc:8443/t/abc"))
        val port443Yandex = YandexLinkParser.parseSharedText("https://yandex.ru:443/maps/-/CHaBc123")
        assertNotNull(port443Yandex)
        assertEquals("https://yandex.ru:443/maps/-/CHaBc123", port443Yandex!!.shortLinkUrl)
        val port443YaCc = YandexLinkParser.parseSharedText("https://ya.cc:443/t/abc")
        assertNotNull(port443YaCc)
        assertEquals("https://ya.cc:443/t/abc", port443YaCc!!.shortLinkUrl)

        // Path traversal, encoded dots/slashes, double-slash, and empty short codes rejected
        val badShortLinks = listOf(
            "https://yandex.ru/maps/-/../../internal",
            "https://yandex.ru/maps/-/%2e%2e/internal",
            "https://yandex.ru/maps/-/%2E%2E/internal",
            "https://yandex.ru/maps/-/%2f/internal",
            "https://ya.cc//evil.com",
            "https://yandex.ru/maps/-/",
            "https://yandex.ru/-/",
            "https://maps.yandex.ru/maps/-/."
        )
        for (url in badShortLinks) {
            assertNull("Must reject malformed short link '$url'", YandexLinkParser.parseSharedText(url))
        }

        // geo: embedded inside a rejected URL path must NOT be extracted
        assertNull(YandexLinkParser.parseSharedText("http://127.0.0.1:8080/geo:55.35,86.08"))
        assertNull(YandexLinkParser.parseSharedText("https://evil.example.com/path/geo:55.35,86.08"))

        // Trailing-tilde rtext=lat,lon~ sets dest only without duplicating origin
        val trailingTilde = YandexLinkParser.parseSharedText("https://yandex.ru/maps/?rtext=55.35,86.08~")
        assertNotNull(trailingTilde)
        assertEquals(55.35, trailingTilde!!.destLat, 1e-6)
        assertEquals(86.08, trailingTilde.destLon, 1e-6)
        assertNull(trailingTilde.originLat)
        assertNull(trailingTilde.originLon)

        // Blank text= falls through to whatshere[name] / q / fallbackLabel
        val emptyTextFallsToName = YandexLinkParser.parseSharedText(
            "Кафе\nhttps://yandex.ru/maps/?ll=86.08,55.35&text=&whatshere%5Bname%5D=%D0%9F%D0%BB%D0%BE%D1%89%D0%B0%D0%B4%D1%8C"
        )
        assertNotNull(emptyTextFallsToName)
        assertEquals("Площадь", emptyTextFallsToName!!.label)
        val emptyBothFallsToLine = YandexLinkParser.parseSharedText(
            "Кафе\nhttps://yandex.ru/maps/?ll=86.08,55.35&text=&whatshere%5Bname%5D="
        )
        assertNotNull(emptyBothFallsToLine)
        assertEquals("Кафе", emptyBothFallsToLine!!.label)
        val emptyNaviTextFallsToQ = YandexLinkParser.parseSharedText(
            "Дом\nyandexnavi://build_route_on_map?lat_to=55.35&lon_to=86.08&text=&q=%D0%A0%D0%B0%D0%B1%D0%BE%D1%82%D0%B0"
        )
        assertNotNull(emptyNaviTextFallsToQ)
        assertEquals("Работа", emptyNaviTextFallsToQ!!.label)

        // Trailing-period plain coordinates accepted; Russian addresses, times, and IPs rejected
        val trailingPeriod = YandexLinkParser.parseSharedText("Едем на 55.354968, 86.087314.")
        assertNotNull(trailingPeriod)
        assertEquals(KEM_LAT, trailingPeriod!!.destLat, 1e-6)
        assertEquals(KEM_LON, trailingPeriod.destLon, 1e-6)
        assertNull(YandexLinkParser.parseSharedText("Октябрьский проспект, 34, 12"))
        assertNull(YandexLinkParser.parseSharedText("14 30"))
        assertNull(YandexLinkParser.parseSharedText("192.168.1.1"))

        // PLAIN_COORDS_REGEX ReDoS guard (< 50 ms on 2048-char whitespace floods)
        YandexLinkParser.parseSharedText("55.354968, 86.087314")
        val flood1 = "12" + " ".repeat(2040) + "!"
        val flood2 = "12.34" + " ".repeat(2040) + "!"
        val t0 = System.nanoTime()
        assertNull(YandexLinkParser.parseSharedText(flood1))
        assertNull(YandexLinkParser.parseSharedText(flood2))
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue("PLAIN_COORDS_REGEX ReDoS exceeded 50 ms budget: ${elapsedMs}ms", elapsedMs < 50.0)
    }
}
