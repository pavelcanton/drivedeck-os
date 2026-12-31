package tools.hulauncher.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.SpeedAdaptiveZoom
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TripComputer
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.domain.YandexNavParser
import kotlin.math.pow

/**
 * Pass-2 adversarial domain tests (`T-1`..`T-5`) covering:
 * - `GEO2-1`: `snapToRoute` opposite-hemisphere antimeridian unwrapping, polar cosLat, WGS84 cumDist bounds
 * - `GEO2-2`: `latLonToTileInto` pole/zoom bounds & short buffer, `osmYToTmsY` overflow clamping
 * - `GEO2-3`: `TripComputer` pre-reset stale fixes, near-`Long.MAX_VALUE` ULP intervals, ctor sanitization, alternating multipath
 * - `GEO2-4`: `SpeedAdaptiveZoom` clock rollback during manual override
 * - `GEO2-5` & `GEO2-6`: `YandexLinkParser` host allowlist/short-link/BiDi/`geo:`/`PLAIN_COORDS` & `YandexNavParser` thousands/days/clocks/ReDoS
 */
class GeoDomainPass2AdversarialTest {

    companion object {
        private const val EARTH_RADIUS_M = 6_371_000.0
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
    }

    private fun shiftNorth(lat: Double, meters: Double): Double =
        lat + Math.toDegrees(meters / EARTH_RADIUS_M)

    // =========================================================================
    // T-1: RouteGeometryMath opposite-hemisphere wrap, poles & WGS84 bounds
    // =========================================================================

    @Test
    fun t1_snapToRouteOppositeHemispherePolarAndOutOfRangeCumDist() {
        // 1. Opposite-hemisphere wrap: (0, 0) -> (0, 179.9999), queried 22.2 m east at (0, -179.9999)
        val eastWrapRoute = doubleArrayOf(0.0, 0.0, 0.0, 179.9999)
        val eastWrapCum = RouteGeometryMath.buildCumulativeDistancesMeters(eastWrapRoute)
        val snapEast = RouteGeometryMath.snapToRoute(eastWrapRoute, eastWrapCum, 0.0, -179.9999)
        assertNotNull(snapEast)
        assertEquals("Expected ~22.24 m to endpoint B, not 20,000 km", 22.24, snapEast!!.distanceToRouteMeters, 0.5)
        assertFalse("Must stay on-route at 22.2 m from endpoint", snapEast.isOffRoute)
        assertEquals("Remaining distance at endpoint B must be 0 m", 0.0, snapEast.remainingMeters, 1e-3)
        assertEquals(0.0, snapEast.snappedLat, 1e-6)
        assertEquals(179.9999, snapEast.snappedLon, 1e-6)

        // Symmetric westward opposite-hemisphere wrap: (0, 0) -> (0, -179.9999), queried at (0, 179.9999)
        val westWrapRoute = doubleArrayOf(0.0, 0.0, 0.0, -179.9999)
        val westWrapCum = RouteGeometryMath.buildCumulativeDistancesMeters(westWrapRoute)
        val snapWest = RouteGeometryMath.snapToRoute(westWrapRoute, westWrapCum, 0.0, 179.9999)
        assertNotNull(snapWest)
        assertEquals(22.24, snapWest!!.distanceToRouteMeters, 0.5)
        assertFalse(snapWest.isOffRoute)
        assertEquals(0.0, snapWest.remainingMeters, 1e-3)

        // 2. Polar coordinates: (90, 0) -> (89.9, 180) queried at North Pole (90, 180) is exact 0 m!
        val northPolar = doubleArrayOf(90.0, 0.0, 89.9, 180.0)
        val northPolarCum = RouteGeometryMath.buildCumulativeDistancesMeters(northPolar)
        val snapNorth = RouteGeometryMath.snapToRoute(northPolar, northPolarCum, 90.0, 180.0)
        assertNotNull(snapNorth)
        assertEquals("North Pole longitude delta must be 0 m, not inflated", 0.0, snapNorth!!.distanceToRouteMeters, 1e-3)
        assertFalse(snapNorth.isOffRoute)
        assertEquals(90.0, snapNorth.snappedLat, 1e-6)

        val southPolar = doubleArrayOf(-90.0, 0.0, -89.9, 180.0)
        val southPolarCum = RouteGeometryMath.buildCumulativeDistancesMeters(southPolar)
        val snapSouth = RouteGeometryMath.snapToRoute(southPolar, southPolarCum, -90.0, 180.0)
        assertNotNull(snapSouth)
        assertEquals(0.0, snapSouth!!.distanceToRouteMeters, 1e-3)
        assertFalse(snapSouth.isOffRoute)

        // 3. buildCumulativeDistancesMeters ignores out-of-WGS84 vertices (95, 86) & (55, 185)
        val mixedBounds = doubleArrayOf(
            55.350, 86.080,
            55.360, 86.080,
            95.0, 86.080,
            55.370, 86.080,
            55.370, 185.0,
            55.380, 86.080
        )
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(mixedBounds)
        assertEquals(6, cum.size)
        assertEquals(0f, cum[0], 0f)
        assertTrue("Valid leg 0->1 must accumulate ~1.1 km", cum[1] in 1_050f..1_150f)
        // Legs touching invalid vertices (1->2, 2->3, 3->4, 4->5) must contribute 0 m
        assertEquals(cum[1], cum[2], 0f)
        assertEquals(cum[1], cum[3], 0f)
        assertEquals(cum[1], cum[4], 0f)
        assertEquals(cum[1], cum[5], 0f)
    }

    // =========================================================================
    // T-2: TileCoordMath pole/zoom clamping, short buffer & osmYToTmsY bounds
    // =========================================================================

    @Test
    fun t2_tileCoordMathPoleBoundsExtremeZoomShortBufferAndTmsOverflow() {
        // Preserve exact clampLat(90.0) == 85.05112878 contract
        assertEquals(85.05112878, TileCoordMath.clampLat(90.0), 1e-12)
        assertEquals(-85.05112878, TileCoordMath.clampLat(-90.0), 1e-12)

        // Exact [0.0, 2^z] bounds at ±90° and ±85.05112878° across all zooms z=0..30
        val scratch = DoubleArray(2)
        val poleLats = doubleArrayOf(90.0, -90.0, 85.05112878, -85.05112878)
        val edgeLons = doubleArrayOf(-180.0, 0.0, 180.0)
        for (z in 0..30) {
            val n = 2.0.pow(z.toDouble())
            for (lat in poleLats) {
                for (lon in edgeLons) {
                    TileCoordMath.latLonToTileInto(lat, lon, z.toDouble(), scratch)
                    assertTrue("x out of [0, $n] at z=$z lat=$lat lon=$lon: ${scratch[0]}", scratch[0].isFinite() && scratch[0] in 0.0..n)
                    assertTrue("y out of [0, $n] at z=$z lat=$lat lon=$lon: ${scratch[1]}", scratch[1].isFinite() && scratch[1] in 0.0..n)
                    val pair = TileCoordMath.latLonToTileDouble(lat, lon, z.toDouble())
                    assertEquals(scratch[0], pair.first, 0.0)
                    assertEquals(scratch[1], pair.second, 0.0)
                }
            }
        }

        // Non-finite & extreme zoom values safely clamped to [0.0, 30.0]
        for (badZoom in doubleArrayOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -5.0)) {
            val (tx, ty) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, badZoom)
            assertTrue("Expected z0 bounds for badZoom=$badZoom, got ($tx,$ty)", tx.isFinite() && ty.isFinite() && tx in 0.0..1.0 && ty in 0.0..1.0)
        }
        val (tx100, ty100) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, 100.0)
        val (tx30, ty30) = TileCoordMath.latLonToTileDouble(KEM_LAT, KEM_LON, 30.0)
        assertEquals(tx30, tx100, 0.0)
        assertEquals(ty30, ty100, 0.0)

        // Short outXy buffers must return safely without IndexOutOfBoundsException
        TileCoordMath.latLonToTileInto(KEM_LAT, KEM_LON, 15.0, DoubleArray(0))
        val single = doubleArrayOf(42.0)
        TileCoordMath.latLonToTileInto(KEM_LAT, KEM_LON, 15.0, single)
        assertEquals(42.0, single[0], 0.0)

        // osmYToTmsY overflow & out-of-range clamping
        for (z in intArrayOf(-1, 0, 1, 16, 30, 31)) {
            val safeZ = z.coerceIn(0, 30)
            val maxIdx = (1 shl safeZ) - 1
            assertEquals("z=$z Int.MIN_VALUE", maxIdx, TileCoordMath.osmYToTmsY(z, Int.MIN_VALUE))
            assertEquals("z=$z -1", maxIdx, TileCoordMath.osmYToTmsY(z, -1))
            assertEquals("z=$z Int.MAX_VALUE", 0, TileCoordMath.osmYToTmsY(z, Int.MAX_VALUE))
        }
    }

    // =========================================================================
    // T-3: TripComputer pre-reset stale fixes, Long.MAX_VALUE ULP, ctor & bounce
    // =========================================================================

    @Test
    fun t3_tripComputerPreResetLongMaxUlpCtorSanitizationAndAlternatingBounce() {
        // 1. Pre-reset stale fixes must never leak distance or violate movingMs <= elapsedMs
        val resetTrip = TripComputer()
        resetTrip.reset(nowMs = 100_000L)
        val stale1 = resetTrip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 72.0, accuracyMeters = 5f, nowMs = 50_000L)
        val stale2 = resetTrip.onLocationFix(shiftNorth(KEM_LAT, 200.0), KEM_LON, speedKmh = 72.0, accuracyMeters = 5f, nowMs = 60_000L)
        assertEquals(0.0, stale1.distanceKm, 0.0)
        assertEquals(0.0, stale2.distanceKm, 0.0)
        assertEquals(0L, stale2.movingMs)
        assertEquals(0L, stale2.elapsedMs)
        assertTrue(stale2.movingMs <= stale2.elapsedMs)
        assertEquals(0.0, stale2.maxSpeedKmh, 0.0)
        // Post-reset tracking works normally
        resetTrip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 101_000L)
        val postReset = resetTrip.onLocationFix(shiftNorth(KEM_LAT, 100.0), KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 111_000L)
        assertEquals(0.100, postReset.distanceKm, 0.003)
        assertEquals(10_000L, postReset.movingMs)
        assertTrue(postReset.movingMs <= postReset.elapsedMs)

        // 2. Near-Long.MAX_VALUE 300ms valid fix & 500ms teleport rejection (defeating Long.toDouble ULP collapse!)
        val highValid = TripComputer()
        highValid.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 72.0, accuracyMeters = 5f, nowMs = Long.MAX_VALUE - 400L)
        // 6 m in 300 ms = 20 m/s <= 120 m/s -> MUST be accepted
        val after300ms = highValid.onLocationFix(shiftNorth(KEM_LAT, 6.0), KEM_LON, speedKmh = 72.0, accuracyMeters = 5f, nowMs = Long.MAX_VALUE - 100L)
        assertTrue("Valid 300ms step near Long.MAX_VALUE must accumulate, got ${after300ms.distanceKm}", after300ms.distanceKm > 0.005)
        assertEquals(300L, after300ms.movingMs)

        val highTeleport = TripComputer()
        highTeleport.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 72.0, accuracyMeters = 5f, nowMs = Long.MAX_VALUE - 600L)
        // 100 m in 500 ms = 200 m/s > 120 m/s -> MUST be rejected (toDouble diff = 1024ms would falsely accept!)
        val after500msTeleport = highTeleport.onLocationFix(shiftNorth(KEM_LAT, 100.0), KEM_LON, speedKmh = 72.0, accuracyMeters = 5f, nowMs = Long.MAX_VALUE - 100L)
        assertEquals("200 m/s teleport in 500ms near Long.MAX_VALUE must be rejected", 0.0, after500msTeleport.distanceKm, 1e-9)

        // 3. NaN / negative constructor arguments fall back safely to defaults
        val badCtor = TripComputer(
            minStepMeters = Double.NaN,
            maxPlausibleSpeedMs = -50.0,
            maxAccuracyMeters = Float.NaN,
            movingThresholdKmh = Double.NEGATIVE_INFINITY,
            outlierRecoveryFixes = 0
        )
        badCtor.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 1_000L)
        // Poor accuracy (> 50m default) rejected
        assertEquals(0.0, badCtor.onLocationFix(shiftNorth(KEM_LAT, 50.0), KEM_LON, speedKmh = 36.0, accuracyMeters = 60f, nowMs = 6_000L).distanceKm, 1e-9)
        // Valid 50m step in 5s accepted
        val okStep = badCtor.onLocationFix(shiftNorth(KEM_LAT, 50.0), KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 6_000L)
        assertEquals(0.050, okStep.distanceKm, 0.003)
        assertEquals(5_000L, okStep.movingMs)

        // 4. Parked alternating +350m / -350m multipath bounce adds 0m, while legitimate return to P0 succeeds
        val bounceTrip = TripComputer(outlierRecoveryFixes = 3)
        bounceTrip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 10_000L)
        val north350 = shiftNorth(KEM_LAT, 350.0)
        val south350 = shiftNorth(KEM_LAT, -350.0)
        assertEquals(0.0, bounceTrip.onLocationFix(north350, KEM_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 11_000L).distanceKm, 1e-9)
        assertEquals(0.0, bounceTrip.onLocationFix(south350, KEM_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 14_000L).distanceKm, 1e-9)
        assertEquals(0.0, bounceTrip.onLocationFix(north350, KEM_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 17_000L).distanceKm, 1e-9)
        assertEquals(0.0, bounceTrip.onLocationFix(south350, KEM_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 20_000L).distanceKm, 1e-9)
        // Legitimate return to P0 accepted cleanly and resumes normal tracking on departure
        val backAtP0 = bounceTrip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 21_000L)
        assertEquals(0.0, backAtP0.distanceKm, 1e-9)
        val departed = bounceTrip.onLocationFix(shiftNorth(KEM_LAT, 15.0), KEM_LON, speedKmh = 54.0, accuracyMeters = 5f, nowMs = 22_000L)
        assertEquals(0.015, departed.distanceKm, 0.002)
    }

    // =========================================================================
    // T-4: SpeedAdaptiveZoom clock rollback during active manual override
    // =========================================================================

    @Test
    fun t4_speedAdaptiveZoomClockRollbackDuringManualOverrideReanchorsCooldown() {
        val ctrl = SpeedAdaptiveZoom(
            initialZoom = 16,
            hysteresisMs = 3_500L,
            manualCooldownMs = 20_000L,
            emergencyDeltaKmh = 30.0
        )
        assertEquals(14, ctrl.onManualZoom(14, currentSpeedKmh = 50.0, nowMs = 500_000L))
        assertTrue(ctrl.isManualOverrideActive(500_000L))

        // Clock rolls back from 500_000L to 10_000L -> re-anchors manual lock to [10_000L, 30_000L)
        assertEquals(14, ctrl.update(50.0, nowMs = 10_000L))
        assertTrue("Should stay locked during re-anchored cooldown", ctrl.isManualOverrideActive(29_999L))
        assertEquals(14, ctrl.update(50.0, nowMs = 29_999L))

        // At exact 30_000L lock expires (NOT trapped until 520_000L!)
        assertFalse("Should unlock at 30_000L after rollback re-anchor", ctrl.isManualOverrideActive(30_000L))
        assertEquals(14, ctrl.update(50.0, nowMs = 30_000L)) // starts dwell toward z16
        assertEquals(14, ctrl.update(50.0, nowMs = 33_499L))
        assertEquals(16, ctrl.update(50.0, nowMs = 33_500L))
    }

    // =========================================================================
    // T-5: YandexLinkParser & YandexNavParser security, BiDi, geo, RU formats
    // =========================================================================

    @Test
    fun t5_yandexLinkParserHostSecurityShortLinksBiDiGeoAndPlainCoords() {
        // 1. Google/Apple ll=LAT,LON & untrusted hosts must be REJECTED (never swapped to Arctic Ocean!)
        val blockedUrls = listOf(
            "https://maps.google.com/?ll=55.354968,86.087314",
            "https://maps.apple.com/?ll=55.354968,86.087314",
            "http://127.0.0.1/?ll=86.087314,55.354968",
            "https://evil.com/?rtext=~55.354968,86.087314",
            "https://user:pass@yandex.ru/maps/?ll=86.087314,55.354968",
            "yandexnavi://user:pass@build_route_on_map?lat_to=55.354968&lon_to=86.087314",
            "yandexmaps://user:pass@build_route_on_map?rtext=~55.354968,86.087314",
            "yandexmaps://evil_host/?rtext=~55.354968,86.087314",
            "yandexmaps://evil.com/?rtext=~55.354968,86.087314"
        )
        for (url in blockedUrls) {
            assertNull("Must reject untrusted/foreign URL: $url", YandexLinkParser.parseSharedText(url))
        }
        // Trusted Yandex mobile/www/deep-link hosts & unencoded query chars (R2-A-1) accepted; redirect allowlist aligned with ALLOWED_MAPS_LINK_HOSTS + ya.cc
        assertNotNull(YandexLinkParser.parseSharedText("https://m.maps.yandex.ru/?ll=86.087314,55.354968"))
        assertNotNull(YandexLinkParser.parseSharedText("https://www.yandex.ru/maps/?ll=86.087314,55.354968"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?rtext=~55.354968,86.087314"))
        val unencPct = YandexLinkParser.parseSharedText("https://yandex.ru/maps/?ll=86.087314,55.354968&text=100%")
        assertNotNull(unencPct)
        assertEquals(KEM_LAT, unencPct!!.destLat, 1e-6)
        assertEquals("100%", unencPct.label)
        val unencPipe = YandexLinkParser.parseSharedText("https://yandex.ru/maps/?ll=86.087314,55.354968&text=A|B")
        assertNotNull(unencPipe)
        assertEquals("A|B", unencPipe!!.label)
        val unencNavi = YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.354968&lon_to=86.087314&text=100%")
        assertNotNull(unencNavi)
        assertEquals(KEM_LAT, unencNavi!!.destLat, 1e-6)
        assertEquals("100%", unencNavi.label)
        assertTrue(YandexLinkParser.isAllowedRedirectHost("m.maps.yandex.ru"))
        assertTrue(YandexLinkParser.isAllowedRedirectHost("www.yandex.ru"))
        assertFalse(YandexLinkParser.isAllowedRedirectHost("evil.yandex.ru"))
        assertFalse(YandexLinkParser.isAllowedRedirectHost("maps.google.com"))

        // 2. Short-link percent-encoded backslash, CRLF, NUL, space, /./, trailing slash rejected
        val blockedShortLinks = listOf(
            "https://ya.cc/%5cevil.com",
            "https://ya.cc/a%0d%0aX-Test:1",
            "https://yandex.ru/maps/-/a%00b",
            "https://yandex.ru/maps/-/%20",
            "https://ya.cc/./a",
            "https://yandex.ru/maps/-/./a",
            "https://yandex.ru/maps/-/CHaBc123?q=a%0d%0ab",
            "https://yandex.ru/maps/-/CHaBc123?q=a%5cb",
            "https://yandex.ru/maps/-/a/"
        )
        for (url in blockedShortLinks) {
            assertNull("Must reject short link: $url", YandexLinkParser.parseSharedText(url))
        }

        // 3. Invisible/BiDi text= falls back to whatshere[name] / fallbackLabel; BiDi & C1 stripped
        val zwspText = YandexLinkParser.parseSharedText(
            "Дом\nhttps://yandex.ru/maps/?ll=86.087314,55.354968&text=%E2%80%8B&whatshere%5Bname%5D=%D0%9A%D0%B0%D1%84%D0%B5"
        )
        assertNotNull(zwspText)
        assertEquals("Кафе", zwspText!!.label)

        val bidiFallback = YandexLinkParser.parseSharedText(
            "\u202EДом\u0000\u0085\u2066\u2069\nhttps://yandex.ru/maps/?ll=86.087314,55.354968&text=%E2%80%AE&whatshere%5Bname%5D=%E2%80%8F"
        )
        assertNotNull(bidiFallback)
        assertEquals("Дом", bidiFallback!!.label)

        // 4. geo: parenthesized token, non-coord q= with parens, empty parens, multi-geo, balanced URL parens, NBSP plain coords
        val parenGeo = YandexLinkParser.parseSharedText("Точка (geo:55.354968,86.087314)")
        assertNotNull(parenGeo)
        assertEquals(KEM_LAT, parenGeo!!.destLat, 1e-6)
        assertEquals(KEM_LON, parenGeo.destLon, 1e-6)

        val cafeNorth = YandexLinkParser.parseSharedText("geo:55.354968,86.087314?q=Cafe+(North)")
        assertNotNull(cafeNorth)
        assertEquals("Cafe (North)", cafeNorth!!.label)

        val emptyParens = YandexLinkParser.parseSharedText("Дом\ngeo:55.354968,86.087314?q=55.354968,86.087314()")
        assertNotNull(emptyParens)
        assertEquals("Дом", emptyParens!!.label)

        val multiGeo = YandexLinkParser.parseSharedText("geo:0,0 skip then geo:55.354968,86.087314")
        assertNotNull(multiGeo)
        assertEquals(KEM_LAT, multiGeo!!.destLat, 1e-6)

        val balancedUrl = YandexLinkParser.parseSharedText(
            "(https://yandex.ru/maps/?ll=86.087314,55.354968&text=Cafe_(Center))"
        )
        assertNotNull(balancedUrl)
        assertEquals("Cafe_(Center)", balancedUrl!!.label)

        val nbspPlain = YandexLinkParser.parseSharedText("55.354968,\u00A086.087314")
        assertNotNull(nbspPlain)
        assertEquals(KEM_LAT, nbspPlain!!.destLat, 1e-6)
        assertEquals(KEM_LON, nbspPlain.destLon, 1e-6)
        val nnbspPlain = YandexLinkParser.parseSharedText("55.354968\u202F86.087314")
        assertNotNull(nnbspPlain)
        assertEquals(KEM_LAT, nnbspPlain!!.destLat, 1e-6)
    }

    @Test
    fun t5_yandexNavParserBiDiControlsThousandsMultiDayClockAndRedos() {
        // 1. BiDi marks & NUL/C1 controls in distance, finish, spam, street
        val bidiDist = YandexNavParser.parse("ru.yandex.yandexmaps", "250\u200E м • Направо", "ул. Ленина") as NavParseResult.Maneuver
        assertEquals("250 м", bidiDist.instruction.distance)
        assertEquals("↱", bidiDist.instruction.icon)

        assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("ru.yandex.yandexmaps", "Вы \u200Eприехали", "ул. Ленина"))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "\u202EСкидка на заправку", "Акция"))

        val ctrlClean = YandexNavParser.parse(
            "ru.yandex.yandexmaps",
            "\u0000\u0085\u2066300\u2069 м • Налево\u00AD",
            "\u001Bул. Ленина\u009F"
        ) as NavParseResult.Maneuver
        assertEquals("300 м", ctrlClean.instruction.distance)
        assertEquals("↰", ctrlClean.instruction.icon)
        assertEquals("ул. Ленина", ctrlClean.instruction.streetOrAction)

        // 2. Grouped thousands (including decimals, R2-A-2) on km without false-merging "Полоса 2 300 м"
        val groupedKm = YandexNavParser.parse("ru.yandex.yandexmaps", "1\u00A0200\u00A0км • Прямо", "Трасса Р-255") as NavParseResult.Maneuver
        assertEquals("1 200 км", groupedKm.instruction.distance)

        val groupedDecimalKm = YandexNavParser.parse("ru.yandex.yandexmaps", "1\u00A0200,5\u00A0км • Прямо", "Трасса Р-255") as NavParseResult.Maneuver
        assertEquals("1 200,5 км", groupedDecimalKm.instruction.distance)

        val laneMeters = YandexNavParser.parse("ru.yandex.yandexmaps", "Полоса 2 300 м • Направо", "ул. Ленина") as NavParseResult.Maneuver
        assertEquals("300 м", laneMeters.instruction.distance)

        // 3. Multi-day Russian & English durations
        val ruDayHour = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "Р-255", "1 д 20 ч") as NavParseResult.Maneuver
        assertEquals("1 д 20 ч", ruDayHour.instruction.remainingTime)
        assertEquals("1 д 20 ч", ruDayHour.instruction.eta)

        val ruDayHourMin = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "Р-255", "1 д 20 ч 5 мин") as NavParseResult.Maneuver
        assertEquals("1 д 20 ч 5 мин", ruDayHourMin.instruction.remainingTime)

        val ruDays = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "Р-255", "2 д") as NavParseResult.Maneuver
        assertEquals("2 д", ruDays.instruction.remainingTime)
        assertEquals("2 д", ruDays.instruction.eta)

        val enDayHour = YandexNavParser.parse("com.google.android.apps.maps", "300 m • Continue", "I-90", "1 d 5 h") as NavParseResult.Maneuver
        assertEquals("1 d 5 h", enDayHour.instruction.remainingTime)
        assertEquals("1 d 5 h", enDayHour.instruction.eta)

        val enDays = YandexNavParser.parse("com.google.android.apps.maps", "300 m • Continue", "I-90", "3 d") as NavParseResult.Maneuver
        assertEquals("3 d", enDays.instruction.remainingTime)

        // 4. Reject HH:MM:SS / invalid prefix clocks while preserving "Прибытие:18:45"
        val badClock1 = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "ул. Ленина", "99:12:34") as NavParseResult.Maneuver
        assertEquals("", badClock1.instruction.arrivalTime)
        assertEquals("", badClock1.instruction.eta)

        val badClock2 = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "ул. Ленина", "12:34:56") as NavParseResult.Maneuver
        assertEquals("", badClock2.instruction.arrivalTime)
        assertEquals("", badClock2.instruction.eta)

        val labeledClock = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "ул. Ленина", "Прибытие:18:45") as NavParseResult.Maneuver
        assertEquals("18:45", labeledClock.instruction.arrivalTime)
        assertEquals("18:45", labeledClock.instruction.eta)

        // 5. ReDoS < 50 ms benchmark on updated thousands, multi-day & clock regexes (trailing " !м" prevents hasDigitAndAnyUnit short-circuit)
        val thousandsFlood = "1" + " 234".repeat(120) + " !м"
        val dayFlood = "1 д " + "20 ч ".repeat(90) + "999!"
        val clockFlood = "12:".repeat(170) + "99"
        YandexNavParser.parse("ru.yandex.yandexmaps", thousandsFlood, dayFlood, clockFlood)
        val t0 = System.nanoTime()
        repeat(20) {
            YandexNavParser.parse("ru.yandex.yandexmaps", thousandsFlood, dayFlood, clockFlood)
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue("Updated nav regex ReDoS exceeded 50 ms: ${elapsedMs}ms", elapsedMs < 50.0)
    }
}
