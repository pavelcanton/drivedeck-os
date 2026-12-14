package tools.hulauncher.automotive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.GeoCoordBounds
import tools.hulauncher.ui.map.MapFrustumCuller
import tools.hulauncher.ui.map.PreparedFrustumQuad
import tools.hulauncher.domain.SpeedAdaptiveZoom
import java.time.LocalDate

class Tier2AutomotiveEnginesTest {

    @Test
    fun step2_speedAdaptiveZoomSaturationGeoBoundsAndPreparedFrustumQuadEquivalence() {
        // 1. SpeedAdaptiveZoom Long.MAX_VALUE saturation fix (#12)
        val zoom = SpeedAdaptiveZoom(initialZoom = 16, manualCooldownMs = 20_000L)
        zoom.onManualZoom(14, currentSpeedKmh = 60.0, nowMs = Long.MAX_VALUE)
        assertTrue(
            "Manual override at nowMs == Long.MAX_VALUE must stay active (saturated)",
            zoom.isManualOverrideActive(Long.MAX_VALUE)
        )
        assertEquals(14, zoom.update(speedKmh = 60.0, nowMs = Long.MAX_VALUE))

        // 2. GeoCoordBounds canonical Mercator vs WGS84 & Null-Island checks (#19)
        assertTrue(GeoCoordBounds.isNullIsland(0.0, 0.0))
        assertFalse(GeoCoordBounds.isNullIsland(55.35, 86.08))
        assertTrue(GeoCoordBounds.isValidWgs84Coord(90.0, 0.0))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(90.0, 0.0))
        assertTrue(GeoCoordBounds.isValidMercatorCoord(55.354968, 86.087314))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(0.0, 0.0))
        assertTrue(GeoCoordBounds.isValidMercatorCoord(0.0, 0.0, allowNullIsland = true))
        assertFalse(GeoCoordBounds.isValidWgs84Coord(Double.NaN, 86.0))
        assertFalse(GeoCoordBounds.isValidWgs84Coord(55.0, 181.0))

        // 3. PreparedFrustumQuad exact equivalence vs MapFrustumCuller across convex, rotated, bowtie, degenerate & invalid quads (#21)
        val prepared = PreparedFrustumQuad()
        assertFalse(prepared.prepare(floatArrayOf(0f, 0f)))
        assertTrue("Unprepared quad fails open conservatively", prepared.intersectsRect(0f, 0f, 10f, 10f))
        assertFalse(prepared.prepare(floatArrayOf(Float.NaN, 0f, 10f, 0f, 10f, 10f, 0f, 10f)))

        val quads = listOf(
            // Convex 3D perspective trapezoid
            floatArrayOf(180f, 40f, 1100f, 40f, 1280f, 720f, 0f, 720f),
            // Rotated diamond
            floatArrayOf(640f, 50f, 1150f, 360f, 640f, 680f, 130f, 360f),
            // Non-convex dart
            floatArrayOf(100f, 100f, 500f, 100f, 220f, 220f, 100f, 500f),
            // Degenerate zero-length edge
            floatArrayOf(100f, 100f, 100f, 100f, 400f, 400f, 100f, 400f)
        )
        for (q in quads) {
            assertTrue(prepared.prepare(q))
            for (y in -200..900 step 110) {
                for (x in -200..1400 step 130) {
                    val expected = MapFrustumCuller.tileIntersectsQuad(x.toFloat(), y.toFloat(), x + 128f, y + 128f, q)
                    val actual = prepared.intersectsRect(x.toFloat(), y.toFloat(), x + 128f, y + 128f)
                    assertEquals("Mismatch at ($x,$y)", expected, actual)
                }
            }
            assertFalse(prepared.intersectsRect(Float.NaN, 0f, 10f, 10f))
        }
    }

    @Test
    fun obdDtcCatalog_decodesSaeJ2012SingleMultiFrameKwpErrorsAndLookup() {
        // Pair decoding: P0300, C0035, B0001, U0100, and 0000 padding
        assertEquals("P0300", ObdDtcCatalog.decodeDtcPair(0x03, 0x00))
        assertEquals("C0035", ObdDtcCatalog.decodeDtcPair(0x40, 0x35))
        assertEquals("B0001", ObdDtcCatalog.decodeDtcPair(0x80, 0x01))
        assertEquals("U0100", ObdDtcCatalog.decodeDtcPair(0xC1, 0x00))
        assertNull(ObdDtcCatalog.decodeDtcPair(0x00, 0x00))

        // Lookup known + unknown across P/C/B/U/invalid
        val p0300 = ObdDtcCatalog.lookup("p0300")
        assertTrue(p0300.isKnownCatalogCode)
        assertEquals(DtcSeverity.CRITICAL, p0300.severity)
        val unknownP = ObdDtcCatalog.lookup("P1234")
        assertFalse(unknownP.isKnownCatalogCode)
        assertEquals(DtcSeverity.INFO, unknownP.severity)
        val unknownU = ObdDtcCatalog.lookup("U1999")
        assertEquals(DtcSeverity.WARN, unknownU.severity)
        assertTrue(ObdDtcCatalog.lookup("C9999").titleRu.contains("Шасси"))
        assertTrue(ObdDtcCatalog.lookup("B9999").titleRu.contains("Кузовная"))
        assertTrue(ObdDtcCatalog.lookup("X0001").titleRu.contains("Неизвестная"))

        // Error responses & blank return null (including multi-ECU positive+negative & 4-byte 7F 03 xx 43 frames — MUT-008)
        assertNull(ObdDtcCatalog.parseMode03Response(null))
        assertNull(ObdDtcCatalog.parseMode03Response("   "))
        assertNull(ObdDtcCatalog.parseMode03Response("NO DATA\r>"))
        assertNull(ObdDtcCatalog.parseMode03Response("7F 03 11\r>"))
        assertNull(ObdDtcCatalog.parseMode03Response("43 01 03 00\r\n7F 03 11\r>"))
        assertNull(ObdDtcCatalog.parseMode03Response("7F 03 11 43\r>"))
        assertNull(ObdDtcCatalog.parseMode03Response("41 0C 0B B8"))

        // Zero stored DTCs -> empty list
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("43 00\r>"))
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("43 00 00 00 00\r>"))

        // Single-frame CAN with count byte: 2 codes (P0420 INFO + P0300 CRITICAL -> sorted CRITICAL first)
        val single = ObdDtcCatalog.parseMode03Response("43 02 04 20 03 00\r>")!!
        assertEquals(listOf("P0300", "P0420"), single.map { it.code })

        // ISO-TP multi-frame (`00A` length + `0:` + `1:`) with duplicates + padding 00 00
        val multiIsoTp = """
            00A
            0: 43 04 01 71 03 00
            1: 01 71 C1 00 00 00
            >
        """.trimIndent()
        val parsedMulti = ObdDtcCatalog.parseMode03Response(multiIsoTp)!!
        assertEquals(listOf("P0300", "U0100", "P0171"), parsedMulti.map { it.code })

        // KWP2000 3-byte header + CAN PCI frame
        val kwp = ObdDtcCatalog.parseMode03Response("48 6B 10 43 01 15 00 00")!!
        assertEquals(listOf("P0115"), kwp.map { it.code })
        val pci = ObdDtcCatalog.parseMode03Response("06 43 02 05 62 01 28")!!
        assertEquals(listOf("P0562", "P0128"), pci.map { it.code })
    }

    @Test
    fun fuelEconomyEstimator_calculatesMafSpeedDensityAndManualFillups() {
        val cal = FuelCalibration(1.6, 82.0, 14.7, 745.0).normalized()
        assertEquals(1.6, FuelCalibration(Double.NaN, Double.NaN, Double.NaN, Double.NaN).normalized().displacementLiters, 1e-6)

        // MAF at highway 90 km/h (maf ~ 20 g/s -> ~6.57 L/h -> ~7.3 L/100km)
        val mafHighway = FuelEconomyEstimator.fromMaf(20.0, 90.0, cal)!!
        assertEquals(FuelSource.OBD_MAF, mafHighway.source)
        assertTrue(mafHighway.litersPerHour in 6.0..7.2)
        assertNotNull(mafHighway.litersPer100Km)
        assertTrue(mafHighway.litersPer100Km!! in 6.5..8.0)
        assertTrue(mafHighway.formatPrimaryRu().endsWith("л/100"))

        // MAF at idle & creeping (< 5.0 km/h) -> litersPer100Km == null (kills MUT-10!), formats as L/h
        val mafIdle = FuelEconomyEstimator.fromMaf(2.4, 0.0, cal)!!
        assertNull(mafIdle.litersPer100Km)
        assertTrue(mafIdle.formatPrimaryRu().endsWith("л/ч"))
        assertNull("Creeping speed 2.5 km/h (< 5 km/h) must omit L/100km", FuelEconomyEstimator.fromMaf(3.0, 2.5, cal)!!.litersPer100Km)
        assertNotNull("Speed 5.0 km/h must compute L/100km", FuelEconomyEstimator.fromMaf(3.0, 5.0, cal)!!.litersPer100Km)
        assertNull(FuelEconomyEstimator.fromMaf(-1.0, 60.0))
        assertNull(FuelEconomyEstimator.fromMaf(Double.NaN, 60.0))

        // Speed-Density for Lacetti 1.6 @ 2500 RPM, 48 kPa MAP, 20 C IAT, 80 km/h
        val sd = FuelEconomyEstimator.fromSpeedDensity(2500, 48, 20, 80.0, cal)!!
        assertEquals(FuelSource.OBD_SPEED_DENSITY, sd.source)
        assertTrue(sd.litersPerHour in 2.5..9.0)
        assertNotNull(sd.litersPer100Km)
        assertNull(FuelEconomyEstimator.fromSpeedDensity(0, 48, 20, 80.0))
        assertNull(FuelEconomyEstimator.fromSpeedDensity(2500, 2, 20, 80.0))
        assertNull(FuelEconomyEstimator.fromSpeedDensity(2500, 48, 200, 80.0))

        // Manual fill-ups: 100_000 km -> 100_500 km (+40 L => 8.0 L/100) -> 101_000 km (+45 L => 9.0 L/100; avg 8.5)
        assertNull(FuelEconomyEstimator.addFillup(emptyList(), -1.0, 40.0, 1L))
        assertNull(FuelEconomyEstimator.addFillup(emptyList(), 100_000.0, 0.0, 1L))
        var fillups = FuelEconomyEstimator.addFillup(emptyList(), 100_000.0, 42.0, 1_000L)!!
        assertNull(fillups.last().computedLPer100Km)
        assertNull(FuelEconomyEstimator.averageManualLPer100Km(fillups))
        fillups = FuelEconomyEstimator.addFillup(fillups, 100_500.0, 40.0, 2_000L)!!
        assertEquals(8.0, fillups.last().computedLPer100Km!!, 1e-6)
        fillups = FuelEconomyEstimator.addFillup(fillups, 101_000.0, 45.0, 3_000L)!!
        assertEquals(8.5, FuelEconomyEstimator.averageManualLPer100Km(fillups)!!, 1e-6)

        // JSON round-trip + cap at MAX_FILLUPS
        var many = fillups
        for (i in 1..25) {
            many = FuelEconomyEstimator.addFillup(many, 101_000.0 + i * 400.0, 32.0, 4_000L + i)!!
        }
        assertEquals(FuelEconomyEstimator.MAX_FILLUPS, many.size)
        val decoded = FuelEconomyEstimator.decodeFillupsJson(FuelEconomyEstimator.encodeFillupsJson(many))
        assertEquals(many.size, decoded.size)
        assertEquals(emptyList<FuelFillupRecord>(), FuelEconomyEstimator.decodeFillupsJson("{bad"))
        assertEquals(emptyList<FuelFillupRecord>(), FuelEconomyEstimator.decodeFillupsJson(""))
    }

    @Test
    fun tripHistoryLedger_records30TripsParkedPinBearingAgeAndRoundTripJson() {
        var snap = TripHistorySnapshot()
        // Ignore micro-movements
        snap = TripHistoryLedger.recordTrip(snap, 1000L, 2000L, distanceKm = 0.05, durationSec = 10L, maxSpeedKmh = 20.0)
        assertTrue(snap.trips.isEmpty())

        // Record 35 trips -> retains newest 30
        for (i in 1..35) {
            snap = TripHistoryLedger.recordTrip(
                snap,
                startedAtEpochMs = i * 10_000L,
                endedAtEpochMs = i * 10_000L + 600_000L,
                distanceKm = 5.0 + i * 0.5,
                durationSec = 600L,
                maxSpeedKmh = 78.0,
                avgFuelLPer100Km = 8.4,
                endLabel = "Поездка $i"
            )
        }
        assertEquals(TripHistoryLedger.MAX_TRIPS, snap.trips.size)
        assertEquals("Поездка 35", snap.trips.first().endLabel)

        // Parked pin rejects Null Island, accepts valid Kemerovo coord, formats bearing & age
        snap = TripHistoryLedger.recordParkedPin(snap, 0.0, 0.0, 100_000L)
        assertNull(snap.parkedPin)
        snap = TripHistoryLedger.recordParkedPin(snap, 55.3550, 86.0873, 100_000L, "ТЦ Я")
        assertNotNull(snap.parkedPin)
        val distShort = TripHistoryLedger.formatDistanceAndBearingToPinRu(snap.parkedPin!!, 55.3520, 86.0873)!!
        assertTrue("Northward short walk must include м and С, got $distShort", distShort.contains("м") && distShort.contains("С"))
        val distLong = TripHistoryLedger.formatDistanceAndBearingToPinRu(snap.parkedPin!!, 55.3550, 86.0400)!!
        assertTrue("Eastward >1km must include км and В, got $distLong", distLong.contains("км") && distLong.contains("В"))
        assertNull(TripHistoryLedger.formatDistanceAndBearingToPinRu(snap.parkedPin!!, Double.NaN, 86.0))

        assertEquals("только что", TripHistoryLedger.formatParkedAgeRu(100_000L, 120_000L))
        assertEquals("5 мин назад", TripHistoryLedger.formatParkedAgeRu(100_000L, 400_000L))
        assertEquals("2 ч назад", TripHistoryLedger.formatParkedAgeRu(100_000L, 7_300_000L))
        assertEquals("2 дн назад", TripHistoryLedger.formatParkedAgeRu(0L, 172_800_000L))

        val roundTrip = TripHistoryLedger.decodeJson(TripHistoryLedger.encodeJson(snap))
        assertEquals(30, roundTrip.trips.size)
        assertEquals("ТЦ Я", roundTrip.parkedPin?.label)
        assertNull(TripHistoryLedger.clearParkedPin(roundTrip).parkedPin)
        assertEquals(TripHistorySnapshot(), TripHistoryLedger.decodeJson("{bad"))
        assertEquals(TripHistorySnapshot(), TripHistoryLedger.decodeJson("""{"schemaVersion":99}"""))
    }

    @Test
    fun weatherForecastModel_parses5DayOpenMeteoBlackIceAndCacheAgeBuckets() {
        assertEquals(WeatherCacheAgeBucket.OFFLINE, WeatherForecastModel.resolveCacheAgeBucket(0L, 1_000L, false))
        assertEquals(WeatherCacheAgeBucket.FRESH, WeatherForecastModel.resolveCacheAgeBucket(100_000L, 160_000L, false))
        assertEquals(WeatherCacheAgeBucket.RECENT, WeatherForecastModel.resolveCacheAgeBucket(0L + 1L, 5 * 60_000L, false))
        assertEquals(WeatherCacheAgeBucket.WARM, WeatherForecastModel.resolveCacheAgeBucket(1L, 30 * 60_000L, false))
        assertEquals(WeatherCacheAgeBucket.STALE, WeatherForecastModel.resolveCacheAgeBucket(1L, 120 * 60_000L, false))
        assertEquals(WeatherCacheAgeBucket.EXPIRED, WeatherForecastModel.resolveCacheAgeBucket(1L, 400 * 60_000L, true))
        assertEquals("Обновл…", WeatherForecastModel.formatWidgetStatusBadgeRu(100_000L, 120_000L, true))
        assertEquals("Оффлайн", WeatherForecastModel.formatWidgetStatusBadgeRu(0L, 120_000L, false))

        val json = JSONObject().put(
            "daily",
            JSONObject()
                .put("time", JSONArray(listOf("2026-12-07", "2026-12-08", "2026-12-09", "2026-12-10", "2026-12-11")))
                .put("temperature_2m_min", JSONArray(listOf(-8.2, -3.4, -14.0, -1.0, 5.0)))
                .put("temperature_2m_max", JSONArray(listOf(-2.0, 2.1, -9.0, 0.0, 10.0)))
                .put("weather_code", JSONArray(listOf(3, 61, 71, 45, 0)))
                .put("precipitation_probability_max", JSONArray(listOf(10, 75, 40, 20, 5)))
                .put("wind_speed_10m_max", JSONArray(listOf(12.0, 24.4, 15.0, 8.0, 6.0)))
        )
        val dec7 = LocalDate.of(2026, 12, 7)
        val days = WeatherForecastModel.parseOpenMeteoDaily(json, today = dec7)
        assertEquals(5, days.size)
        assertEquals("Сегодня", days[0].dayLabelRu)
        assertEquals("Завтра", days[1].dayLabelRu)
        assertEquals(BlackIceRisk.HIGH, days[1].blackIceRisk)

        val outlookHigh = WeatherForecastModel.computeNextDayIceOutlook(days, today = dec7)
        assertEquals(BlackIceRisk.HIGH, outlookHigh.risk)
        assertTrue(outlookHigh.summaryRu.contains("гололёд"))

        val outlookNone = WeatherForecastModel.computeNextDayIceOutlook(listOf(days[4]), today = LocalDate.of(2026, 12, 10))
        assertEquals(BlackIceRisk.NONE, outlookNone.risk)
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.computeNextDayIceOutlook(emptyList(), today = dec7).risk)

        // MUT-012: Dry WMO (code=3 overcast, not rain) freeze-thaw (tMin<=0, tMax>=1, prob>=35) MUST escalate to HIGH
        val dryFreezeThawJson = JSONObject().put(
            "daily",
            JSONObject()
                .put("time", JSONArray(listOf("2026-12-07", "2026-12-08")))
                .put("temperature_2m_min", JSONArray(listOf(-2.0, -2.0)))
                .put("temperature_2m_max", JSONArray(listOf(2.0, 2.0)))
                .put("weather_code", JSONArray(listOf(3, 3)))
                .put("precipitation_probability_max", JSONArray(listOf(35, 34)))
                .put("wind_speed_10m_max", JSONArray(listOf(10.0, 10.0)))
        )
        val dryFreezeThawDays = WeatherForecastModel.parseOpenMeteoDaily(dryFreezeThawJson)
        assertEquals(2, dryFreezeThawDays.size)
        assertEquals("Dry WMO freeze-thaw with prob=35 must escalate to HIGH", BlackIceRisk.HIGH, dryFreezeThawDays[0].blackIceRisk)
        assertEquals("Dry WMO freeze-thaw with prob=34 must remain CAUTION", BlackIceRisk.CAUTION, dryFreezeThawDays[1].blackIceRisk)

        val decoded = WeatherForecastModel.decodeForecastJson(WeatherForecastModel.encodeForecastJson(days))
        assertEquals(5, decoded.size)
        assertEquals(days[1].blackIceRisk, decoded[1].blackIceRisk)
        assertEquals(emptyList<DailyWeatherForecast>(), WeatherForecastModel.decodeForecastJson("corrupt"))
    }

    @Test
    fun twoGisPreferredAppsAudioHealthAndBackupDiagnosticsAllWorkCleanly() {
        // 1. 2GIS & fixed Yandex build_route_on_map parsing + outbound URI builders (#48)
        val dgisTo = TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/to/86.087314,55.354968")!!
        assertEquals(NavDeepLinkProvider.TWO_GIS, dgisTo.provider)
        assertEquals(55.354968, dgisTo.target.destLat, 1e-6)
        assertEquals(86.087314, dgisTo.target.destLon, 1e-6)

        val dgisFromTo = TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/from/86.08,55.35/to/86.12,55.38")!!
        assertEquals(55.35, dgisFromTo.target.originLat!!, 1e-6)
        assertEquals(86.12, dgisFromTo.target.destLon, 1e-6)

        val web2GisDir = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/directions/points/86.08,55.35%7C86.14,55.39")!!
        assertEquals(55.39, web2GisDir.target.destLat, 1e-6)
        val web2GisFirm = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/firm/7000000102/86.0912,55.3567?m=86.09,55.35/16")!!
        assertEquals(55.3567, web2GisFirm.target.destLat, 1e-6)
        val web2GisQuery = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo?m=86.0912%2C55.3567")!!
        assertEquals(55.3567, web2GisQuery.target.destLat, 1e-6)

        val ynBuild = TwoGisAndDeepLinkParser.parseSharedLink(
            "yandexnavi://build_route_on_map?lat_to=55.3800&lon_to=86.1200&lat_from=55.3500&lon_from=86.0800&label=%D0%94%D0%BE%D0%BC"
        )!!
        assertEquals(NavDeepLinkProvider.YANDEX, ynBuild.provider)
        assertEquals("Дом", ynBuild.target.label)
        assertEquals(55.35, ynBuild.target.originLat!!, 1e-6)

        val geoFallback = TwoGisAndDeepLinkParser.parseSharedLink("geo:55.3550,86.0873?q=55.3550,86.0873(Вокзал)")!!
        assertEquals(NavDeepLinkProvider.GEO_URI, geoFallback.provider)
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("   "))

        assertEquals(
            "dgis://2gis.ru/routeSearch/rsType/car/to/86.087314,55.354968",
            TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(55.354968, 86.087314)
        )
        assertTrue(TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(55.38, 86.12, 55.35, 86.08).contains("/from/86.080000,55.350000/to/"))
        assertEquals("", TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(0.0, 0.0))
        assertTrue(TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(55.38, 86.12, 55.35, 86.08).contains("lat_from=55.350000"))
        assertEquals("", TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(95.0, 86.0))

        // 2. PreferredAppBindings & AudioVolumePolicy (#40, #41, #49)
        val prefsCfg = PreferredAppsConfig("ru.dublgis.dgismobile", "com.zvooq.openplay", "bad pkg").normalized()
        assertNull(prefsCfg.autostartPackage)
        val roundPrefs = PreferredAppsConfig.decodeJson(PreferredAppsConfig.encodeJson(prefsCfg))
        assertEquals("ru.dublgis.dgismobile", roundPrefs.navigationPackage)
        assertEquals(
            "ru.dublgis.dgismobile",
            PreferredAppBindings.resolveNavigationPackage(prefsCfg, setOf("ru.yandex.yandexmaps", "ru.dublgis.dgismobile"))
        )
        assertEquals(
            "ru.yandex.yandexmaps",
            PreferredAppBindings.resolveNavigationPackage(PreferredAppsConfig(), setOf("ru.yandex.yandexmaps"))
        )
        assertEquals(
            "com.zvooq.openplay",
            PreferredAppBindings.resolveMusicPackage(prefsCfg, setOf("com.zvooq.openplay"))
        )
        assertEquals("2ГИС", PreferredAppBindings.resolveDisplayLabelRu("ru.dublgis.dgismobile"))
        assertEquals("Звук", PreferredAppBindings.resolveDisplayLabelRu("com.zvooq.openplay"))
        assertEquals("BT Аудио", PreferredAppBindings.resolveDisplayLabelRu("com.autochips.bluetooth"))
        assertEquals("Аудио", PreferredAppBindings.resolveDisplayLabelRu(null))

        val vol0 = AudioVolumeState(currentIndex = 12, maxIndex = 15, isMuted = false, savedPreMuteIndex = 12, coldBootCapPct = 40)
        assertEquals(80, vol0.volumePct)
        val muted = AudioVolumePolicy.toggleMute(vol0)
        assertTrue(muted.isMuted && muted.currentIndex == 0 && muted.savedPreMuteIndex == 12)
        val unmuted = AudioVolumePolicy.toggleMute(muted)
        assertFalse(unmuted.isMuted)
        assertEquals(12, unmuted.currentIndex)
        val stepped = AudioVolumePolicy.stepVolume(muted, +1)
        assertEquals(13, stepped.currentIndex)
        assertEquals(6, AudioVolumePolicy.applyColdBootCap(12, 15, 40))
        assertEquals(4, AudioVolumePolicy.applyColdBootCap(4, 15, 40))
        assertEquals(12, AudioVolumePolicy.applyColdBootCap(12, 15, 0))

        // 3. SubsystemHealthDiagnostics & PII Redaction (#33, #37, #50)
        val healthItems = SubsystemHealthDiagnostics.evaluate(
            HealthDiagnosticsInput(
                hasGpsFix = true, satellitesUsed = 9, hasLocationPermission = true,
                obdEnabled = true, obdConnected = false, obdPermissionDenied = true,
                mbtilesCode = MbtilesDiagnosticCode.CORRUPT_SQLITE, externalMbtilesTileCount = 0,
                notifListenerBound = false, isLowRamDevice = true,
                fmRadioAvailable = true, audioMuted = true, canLightActive = true,
                prefsHealthy = true, backupExists = false
            )
        )
        assertEquals(6, healthItems.size)
        assertEquals(HealthStatus.OK, healthItems[0].status)
        assertEquals(HealthStatus.WARN, healthItems[1].status)
        assertEquals(HealthStatus.WARN, healthItems[2].status)
        assertEquals(HealthStatus.RESTRICTED, healthItems[3].status)
        assertEquals(HealthStatus.WARN, healthItems[4].status)
        val report = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4", sdkInt = 28, deviceModel = "YT5760B", items = healthItems,
            extraNotes = "MAC AA:BB:CC:11:22:33 email test@example.com phone +7 (999) 123-45-67 pos 55.354968, 86.087314 token=secret123"
        )
        assertFalse(report.contains("AA:BB:CC:11:22:33"))
        assertFalse(report.contains("test@example.com"))
        assertFalse(report.contains("123-45-67"))
        assertFalse(report.contains("55.354968"))
        assertFalse(report.contains("secret123"))
        assertTrue(report.contains("[MAC_REDACTED]"))
        assertTrue(report.contains("[EMAIL_REDACTED]"))
        assertTrue(report.contains("[PHONE_REDACTED]"))
        assertTrue(report.contains("[COORD_APPROX_55.4,86.1]"))
        assertTrue(report.contains("token=[SECRET_REDACTED]"))

        // 4. BackupDiagnostics (#36)
        assertEquals(BackupFailureReason.FILE_NOT_FOUND, BackupDiagnostics.classifyJsonPayload(null))
        assertEquals(BackupFailureReason.OVERSIZE_REJECTED, BackupDiagnostics.classifyJsonPayload("x".repeat(65_537)))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("{bad"))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":0}"""))
        assertEquals(BackupFailureReason.UNSUPPORTED_SCHEMA_VERSION, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":99}"""))
        assertEquals(BackupFailureReason.OK, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":4}"""))
        val token = BackupUndoToken("""{"schemaVersion":4}""", capturedAtMonoMs = 10_000L)
        assertTrue(BackupDiagnostics.isUndoAvailable(token, 69_999L))
        assertTrue(BackupDiagnostics.isUndoAvailable(token, 70_000L))
        assertFalse(BackupDiagnostics.isUndoAvailable(token, 70_001L))
        assertFalse(BackupDiagnostics.isUndoAvailable(null, 10_000L))
    }

    @Test
    fun tier2Engines_exhaustiveEdgeAndBranchCoverageAcrossAllModules() {
        // GeoCoordBounds exhaustive branches
        assertFalse(GeoCoordBounds.isNullIsland(0.0, 1.0))
        assertFalse(GeoCoordBounds.isNullIsland(1.0, 0.0))
        assertFalse(GeoCoordBounds.isValidWgs84Coord(55.0, Double.NaN))
        assertFalse(GeoCoordBounds.isValidWgs84Coord(-91.0, 86.0))
        assertFalse(GeoCoordBounds.isValidWgs84Coord(91.0, 86.0))
        assertFalse(GeoCoordBounds.isValidWgs84Coord(55.0, -181.0))
        assertFalse(GeoCoordBounds.isValidWgs84Coord(0.0, 0.0, allowNullIsland = false))
        assertTrue(GeoCoordBounds.isValidWgs84Coord(0.0, 0.0, allowNullIsland = true))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(Double.NaN, 86.0))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(55.0, Double.POSITIVE_INFINITY))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(-86.0, 86.0))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(55.0, -181.0))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(55.0, 181.0))

        // PreparedFrustumQuad exhaustive branches (non-finite y, CCW, non-finite rect edges, overflow dot products)
        val pfq = PreparedFrustumQuad()
        assertFalse(pfq.prepare(floatArrayOf(0f, Float.NaN, 10f, 0f, 10f, 10f, 0f, 10f)))
        assertFalse(pfq.prepare(floatArrayOf(0f, 0f, Float.POSITIVE_INFINITY, 0f, 10f, 10f, 0f, 10f)))
        // CCW convex quad
        assertTrue(pfq.prepare(floatArrayOf(0f, 0f, 0f, 100f, 100f, 100f, 100f, 0f)))
        assertFalse(pfq.intersectsRect(0f, Float.NaN, 10f, 10f))
        assertFalse(pfq.intersectsRect(0f, 0f, Float.POSITIVE_INFINITY, 10f))
        assertFalse(pfq.intersectsRect(0f, 0f, 10f, Float.NEGATIVE_INFINITY))
        assertTrue(pfq.intersectsRect(50f, 50f, 10f, 10f)) // inverted coords normalized
        assertFalse(pfq.intersectsRect(-50f, 10f, -10f, 20f))
        assertFalse(pfq.intersectsRect(150f, 10f, 180f, 20f))
        assertFalse(pfq.intersectsRect(10f, -50f, 20f, -10f))
        assertFalse(pfq.intersectsRect(10f, 150f, 20f, 180f))
        // Extreme coordinates causing non-finite double projections inside prepare & intersectsRect
        assertTrue(pfq.prepare(floatArrayOf(0f, 0f, 1e38f, 0f, 1e38f, 1e38f, 0f, 1e38f)))
        assertTrue(pfq.intersectsRect(0f, 0f, 1e38f, 1e38f))

        // BackupDiagnostics + BackupOperationReport + non-recursive DoS depth guard (W5-4-SEC-001)
        assertTrue(BackupOperationReport(BackupFailureReason.OK).isSuccess)
        assertFalse(BackupOperationReport(BackupFailureReason.PERMISSION_DENIED).isSuccess)
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("   "))
        assertEquals(BackupFailureReason.OK, BackupDiagnostics.classifyJsonPayload("   {\"schemaVersion\":4}  "))
        assertFalse(BackupDiagnostics.hasSafeJsonObjectNesting("   "))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("[1,2,3]"))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":4}}"""))
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload("""{"schemaVersion":4,"s":"unterminated"""))
        // Deeply nested untrusted payload (depth 2000, < 64 KB) must NEVER throw StackOverflowError
        val deepNest = """{"a":""" .repeat(2_000) + "1" + "}".repeat(2_000)
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload(deepNest))
        // Depth 33 array nesting WITH valid schemaVersion=4 exceeds MAX_JSON_DEPTH=32 (kills MUT-13!)
        val deepArr = """{"schemaVersion":4,"a":""" + "[".repeat(32) + "1" + "]".repeat(32) + "}"
        assertEquals(BackupFailureReason.CORRUPT_OR_INVALID_JSON, BackupDiagnostics.classifyJsonPayload(deepArr))
        // Braces & escaped quotes/backslashes inside strings do not count toward nesting depth
        val quotedBraces = """{"schemaVersion":4,"note":"{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{{\"escaped\"\\"}"""
        assertEquals(BackupFailureReason.OK, BackupDiagnostics.classifyJsonPayload(quotedBraces))
        assertFalse(BackupDiagnostics.isUndoAvailable(BackupUndoToken("   ", 10_000L), 10_500L))
        assertFalse(BackupDiagnostics.isUndoAvailable(BackupUndoToken("{}", 10_000L), 9_000L))

        // WeatherForecastModel exhaustive branches
        assertEquals(WeatherCacheAgeBucket.FRESH, WeatherForecastModel.resolveCacheAgeBucket(100_000L, 100_500L, isRefreshing = true))
        assertEquals(WeatherCacheAgeBucket.EXPIRED, WeatherForecastModel.resolveCacheAgeBucket(1L, 500 * 60_000L, isRefreshing = false))
        assertEquals(emptyList<DailyWeatherForecast>(), WeatherForecastModel.parseOpenMeteoDaily(JSONObject()))
        assertEquals(emptyList<DailyWeatherForecast>(), WeatherForecastModel.parseOpenMeteoDaily(JSONObject().put("daily", JSONObject())))
        assertEquals(emptyList<DailyWeatherForecast>(), WeatherForecastModel.parseOpenMeteoDaily(JSONObject().put("daily", JSONObject().put("time", JSONArray()))))
        assertEquals(
            emptyList<DailyWeatherForecast>(),
            WeatherForecastModel.parseOpenMeteoDaily(
                JSONObject().put("daily", JSONObject().put("time", JSONArray()).put("temperature_2m_min", JSONArray()))
            )
        )
        assertEquals(
            emptyList<DailyWeatherForecast>(),
            WeatherForecastModel.parseOpenMeteoDaily(
                JSONObject().put(
                    "daily",
                    JSONObject().put("time", JSONArray()).put("temperature_2m_min", JSONArray()).put("temperature_2m_max", JSONArray())
                )
            )
        )
        // Legacy "weathercode" key, no probs/winds arrays, invalid rows skipped, CAUTION risk + all 7 weekdays + bad date
        val legacyDaily = JSONObject().put(
            "daily",
            JSONObject()
                .put("time", JSONArray(listOf("", "2026-12-08", "2026-12-09", "2026-12-10", "2026-12-11")))
                .put("temperature_2m_min", JSONArray(listOf(-1.0, -1.0, JSONObject.NULL, 2.0, 2.0)))
                .put("temperature_2m_max", JSONArray(listOf(2.0, 1.0, 3.0, JSONObject.NULL, 5.0)))
                .put("weathercode", JSONArray(listOf(3, 3, 3, 3, -1)))
        )
        val parsedLegacy = WeatherForecastModel.parseOpenMeteoDaily(legacyDaily, today = LocalDate.of(2026, 12, 7))
        assertEquals(1, parsedLegacy.size)
        assertEquals(BlackIceRisk.CAUTION, WeatherForecastModel.computeNextDayIceOutlook(parsedLegacy, today = LocalDate.of(2026, 12, 7)).risk)
        // Cover all 7 days of week + malformed ISO date via decodeForecastJson
        val allDaysJson = JSONArray()
            .put("not-an-obj")
            .put(JSONObject().put("date", "").put("min", 0).put("max", 1).put("wmo", 0))
            .put(JSONObject().put("date", "2026-12-07").put("min", 0).put("max", 1).put("wmo", -1))
            .put(JSONObject().put("date", "2026-12-07").put("max", 1).put("wmo", 0))
            .put(JSONObject().put("date", "2026-12-07").put("min", 0).put("wmo", 0))
        assertEquals(emptyList<DailyWeatherForecast>(), WeatherForecastModel.decodeForecastJson(null))
        assertEquals(emptyList<DailyWeatherForecast>(), WeatherForecastModel.decodeForecastJson("x".repeat(16 * 1024 + 1)))
        assertEquals(emptyList<DailyWeatherForecast>(), WeatherForecastModel.decodeForecastJson(allDaysJson.toString()))
        // Decode 5 days covering Tue..Sat + Sun + Mon + malformed date across two calls
        val weekBatch1 = listOf("2026-12-07", "2026-12-08", "2026-12-09", "2026-12-10", "2026-12-11")
        val weekBatch2 = listOf("2026-12-12", "2026-12-13", "2026-12-14", "2026-12-15", "bad-date")
        for (batch in listOf(weekBatch1, weekBatch2)) {
            val arr = JSONArray()
            batch.forEach { d ->
                arr.put(JSONObject().put("date", d).put("min", -2).put("max", 3).put("wmo", 1).put("ice", "INVALID_ENUM"))
            }
            val decodedBatch = WeatherForecastModel.decodeForecastJson(arr.toString())
            assertEquals(5, decodedBatch.size)
        }
        val sunBatch = listOf("2026-12-10", "2026-12-11", "2026-12-12", "2026-12-13", "2026-12-14")
        val sunArr = JSONArray()
        sunBatch.forEach { d -> sunArr.put(JSONObject().put("date", d).put("min", 0).put("max", 4).put("wmo", 0)) }
        val decodedSun = WeatherForecastModel.decodeForecastJson(sunArr.toString(), today = LocalDate.of(2026, 12, 10))
        assertEquals(listOf("Сегодня", "Завтра", "Сб", "Вс", "Пн"), decodedSun.map { it.dayLabelRu })
        val dailyWithNullOpt = JSONObject().put(
            "daily",
            JSONObject()
                .put("time", JSONArray(listOf("2026-12-07", "2026-12-08")))
                .put("temperature_2m_min", JSONArray(listOf(1.0, -2.0)))
                .put("temperature_2m_max", JSONArray(listOf(5.0, 2.0)))
                .put("weather_code", JSONArray(listOf(0, 0)))
                .put("precipitation_probability_max", JSONArray(listOf(JSONObject.NULL, 10.0)))
                .put("wind_speed_10m_max", JSONArray(listOf(JSONObject.NULL, 5.0)))
        )
        assertEquals(2, WeatherForecastModel.parseOpenMeteoDaily(dailyWithNullOpt).size)

        // SubsystemHealthDiagnostics exhaustive branches
        val allBad = SubsystemHealthDiagnostics.evaluate(
            HealthDiagnosticsInput(
                hasGpsFix = false, satellitesUsed = 0, hasLocationPermission = false,
                obdEnabled = false, obdConnected = false, obdPermissionDenied = false,
                mbtilesCode = MbtilesDiagnosticCode.MISSING_FILE, externalMbtilesTileCount = 0,
                notifListenerBound = false, isLowRamDevice = false,
                fmRadioAvailable = false, audioMuted = false, canLightActive = false,
                prefsHealthy = false, backupExists = true
            )
        )
        assertEquals(HealthStatus.WARN, allBad[0].status)
        assertEquals(HealthStatus.OFFLINE, allBad[1].status)
        assertEquals(HealthStatus.OK, allBad[2].status)
        assertEquals(HealthStatus.WARN, allBad[3].status)
        assertEquals(HealthStatus.OK, allBad[4].status)
        assertEquals(HealthStatus.WARN, allBad[5].status)

        val allOk = SubsystemHealthDiagnostics.evaluate(
            HealthDiagnosticsInput(
                hasGpsFix = false, satellitesUsed = 3, hasLocationPermission = true,
                obdEnabled = true, obdConnected = true, obdPermissionDenied = false,
                mbtilesCode = MbtilesDiagnosticCode.OK, externalMbtilesTileCount = 1234,
                notifListenerBound = true, isLowRamDevice = false,
                fmRadioAvailable = true, audioMuted = false, canLightActive = false,
                prefsHealthy = true, backupExists = true
            )
        )
        assertEquals(HealthStatus.OFFLINE, allOk[0].status)
        assertEquals(HealthStatus.OK, allOk[1].status)
        assertEquals(HealthStatus.OK, allOk[2].status)
        assertEquals(HealthStatus.OK, allOk[3].status)
        assertEquals(HealthStatus.OK, allOk[5].status)

        val okEmbeddedOnly = SubsystemHealthDiagnostics.evaluate(
            HealthDiagnosticsInput(
                hasGpsFix = true, satellitesUsed = 7, hasLocationPermission = true,
                obdEnabled = true, obdConnected = false, obdPermissionDenied = false,
                mbtilesCode = MbtilesDiagnosticCode.OK, externalMbtilesTileCount = 0,
                notifListenerBound = true, isLowRamDevice = false,
                fmRadioAvailable = true, audioMuted = false, canLightActive = false,
                prefsHealthy = true, backupExists = true
            )
        )
        assertTrue(okEmbeddedOnly[2].detailRu.contains("Встроенная"))
        assertEquals(HealthStatus.OFFLINE, okEmbeddedOnly[1].status)
        assertEquals("999.1234, 999.1234", SubsystemHealthDiagnostics.redactPii("999.1234, 999.1234"))
        assertEquals("55.1234, 999.1234", SubsystemHealthDiagnostics.redactPii("55.1234, 999.1234"))
        assertEquals("pos [COORD_APPROX_-33.9,151.2]", SubsystemHealthDiagnostics.redactPii("pos -33.8688, 151.2093"))
        val plainReport = SubsystemHealthDiagnostics.formatRedactedSupportReport("3.0.4", 28, "YT5760B", okEmbeddedOnly, extraNotes = "")
        assertFalse(plainReport.contains("Notes:"))

        // ObdDtcCatalog exhaustive branches
        assertEquals("P0001", ObdDtcCatalog.decodeDtcPair(0x00, 0x01))
        assertEquals("P0100", ObdDtcCatalog.decodeDtcPair(0x01, 0x00))
        assertTrue(ObdDtcCatalog.lookup("").titleRu.contains("Неизвестная"))
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("43\r>"))
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("0: 43\r>"))
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("G: 43 00\r\n43 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("7F 01 11"))
        assertNull(ObdDtcCatalog.parseMode03Response("08 43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("48 6B 10 41 00 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("43 0")) // odd hex length
        assertNull(ObdDtcCatalog.parseMode03Response("43 ZZ")) // bad hi nibble
        assertNull(ObdDtcCatalog.parseMode03Response("43 0Z")) // bad lo nibble
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("0A\n43 01 03 00")!!.map { it.code })
        // Count byte > 32 treated as payload instead of count byte
        assertNotNull(ObdDtcCatalog.parseMode03Response("43 33 03 00"))
        assertNotNull(ObdDtcCatalog.parseMode03Response("43 99 03 00 01"))
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("43 01"))
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("A\r\n0:\r\n00 43 01 03 00\r\n02 41 05 7A\r\n43 00\r\n0A"))
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("0: 43 01 03 00")!!.map { it.code })

        // PreferredAppBindings & AudioVolumePolicy exhaustive branches
        assertNull(PreferredAppsConfig.sanitizePackage("a"))
        assertNull(PreferredAppsConfig.sanitizePackage("a." + "b".repeat(130)))
        assertEquals(PreferredAppsConfig(), PreferredAppsConfig.decodeJson(null))
        assertEquals(PreferredAppsConfig(), PreferredAppsConfig.decodeJson("x".repeat(4097)))
        assertEquals(PreferredAppsConfig(), PreferredAppsConfig.decodeJson("{bad"))
        val fullPrefs = PreferredAppsConfig("ru.dublgis.dgismobile", "com.aimp.player", "ru.yandex.yandexmaps")
        assertEquals(fullPrefs, PreferredAppsConfig.decodeJson(PreferredAppsConfig.encodeJson(fullPrefs)))
        assertEquals(PreferredAppsConfig(), PreferredAppsConfig.decodeJson(PreferredAppsConfig.encodeJson(PreferredAppsConfig())))
        assertNull(PreferredAppBindings.resolveNavigationPackage(fullPrefs, emptySet()))
        assertEquals("ru.yandex.yandexmaps", PreferredAppBindings.resolveNavigationPackage(fullPrefs, setOf("ru.yandex.yandexmaps")))
        assertNull(PreferredAppBindings.resolveMusicPackage(fullPrefs, emptySet()))
        assertEquals("com.aimp.player", PreferredAppBindings.resolveMusicPackage(PreferredAppsConfig(), setOf("com.aimp.player")))
        assertEquals("BT Аудио", PreferredAppBindings.resolveDisplayLabelRu("com.oem.btservice"))
        assertEquals("FM Радио", PreferredAppBindings.resolveDisplayLabelRu("com.acloud.stub.extradio"))
        assertEquals("Foo", PreferredAppBindings.resolveDisplayLabelRu("com.example.foo"))
        assertEquals(0, AudioVolumeState(5, 0, false, 5, 0).volumePct)
        val mutedZero = AudioVolumeState(0, 15, true, 8, 50)
        assertEquals(0, AudioVolumePolicy.stepVolume(mutedZero, -1).currentIndex)
        val unmutedZero = AudioVolumeState(0, 15, false, 7, 50)
        assertEquals(7, AudioVolumePolicy.toggleMute(unmutedZero).currentIndex)
        assertEquals(10, AudioVolumePolicy.clampCapPct(5))
        assertEquals(100, AudioVolumePolicy.clampCapPct(150))

        // TwoGisAndDeepLinkParser exhaustive branches
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink(null))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("just random text"))
        val yandexFallback = TwoGisAndDeepLinkParser.parseSharedLink("https://yandex.ru/maps/?pt=86.0873,55.3549")
        assertEquals(NavDeepLinkProvider.YANDEX, yandexFallback?.provider)
        assertTrue(TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(55.35, 86.08, 0.0, 0.0).contains("/to/"))
        assertFalse(TwoGisAndDeepLinkParser.buildTwoGisCarRouteUri(55.35, 86.08, 55.35, null).contains("/from/"))
        assertFalse(TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(55.35, 86.08).contains("lat_from"))
        assertFalse(TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(55.35, 86.08, 0.0, 0.0).contains("lat_from"))
        assertFalse(TwoGisAndDeepLinkParser.buildYandexNaviRouteUri(55.35, 86.08, 55.35, null).contains("lat_from"))
        // yandexnavi://build_route_on_map edge cases
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("yandexnavi://build_route_on_map?lon_to=86.0"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("yandexnavi://build_route_on_map?lat_to=55.3"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("yandexnavi://build_route_on_map?lat_to=0.0&lon_to=0.0"))
        val ynNoOrigin = TwoGisAndDeepLinkParser.parseSharedLink(
            "yandexnavi://build_route_on_map?badpair&lat_to=55.38&lon_to=86.12&lat_from=0.0&lon_from=0.0&label=%ZZ"
        )!!
        assertNull(ynNoOrigin.target.originLat)
        assertEquals("%ZZ", ynNoOrigin.target.label)
        val ynBlankLabel = TwoGisAndDeepLinkParser.parseSharedLink(
            "yandexnavi://build_route_on_map?lat_to=55.38&lon_to=86.12&label=+"
        )!!
        assertEquals("", ynBlankLabel.target.label)
        // W6-SEC-002 regression vectors V1..V7 (SEC-007 embedded-link isolation, strict host allowlist, userinfo rejection, V6 text= & SEC-008 Cf sanitization)
        assertNull("V1 untrusted host with ref=2gis.ru&m=", TwoGisAndDeepLinkParser.parseSharedLink("https://evil.example/phish?ref=2gis.ru&m=86.0873,55.3549"))
        assertNull("V2 dgis untrusted host with ?ref=2gis.ru&m=", TwoGisAndDeepLinkParser.parseSharedLink("dgis://evil.example/?ref=2gis.ru&m=86.0873,55.3549"))
        assertNull("V3 dgis untrusted host with /routeSearch/", TwoGisAndDeepLinkParser.parseSharedLink("dgis://evil.example/routeSearch/rsType/car/to/86.0873,55.3549"))
        assertNull("V4 embedded yandexnavi:// inside untrusted URL", TwoGisAndDeepLinkParser.parseSharedLink("https://evil.example/?next=yandexnavi://build_route_on_map?lat_to=55.3549&lon_to=86.0873"))
        assertNull("V5 embedded 2gis.ru inside untrusted URL", TwoGisAndDeepLinkParser.parseSharedLink("https://evil.example/?next=https://2gis.ru/kemerovo/geo/86.0873,55.3549"))
        assertNull("V7 userinfo spoof 2gis.ru@evil.example", TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru@evil.example/?m=86.0873,55.3549"))
        assertNull("dgis with ?m= query only must be rejected", TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/?m=86.0873,55.3549"))
        assertNull("2gis non-standard port must be rejected", TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru:8443/kemerovo?m=86.0873,55.3549"))
        val v6 = TwoGisAndDeepLinkParser.parseSharedLink("yandexnavi://build_route_on_map?lat_to=55.38&lon_to=86.12&text=Work\u202ELabel")!!
        assertEquals("V6 text= preserved and SEC-008 Cf stripped", "WorkLabel", v6.target.label)
        assertNotNull("Trailing punct trimmed cleanly", TwoGisAndDeepLinkParser.parseSharedLink("(http://2gis.ru/kemerovo?m=86.0912,55.3567)."))
        assertNull("Malformed URI rejected cleanly", TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/bad[path"))
        assertNull("Hostless URI rejected cleanly", TwoGisAndDeepLinkParser.parseSharedLink("https:///kemerovo"))
        assertNull("2gis URL without coords or m= rejected", TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo?foo=bar"))
        assertNull("2gis URL without query rejected", TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo"))
        assertNull("dgis userinfo rejected", TwoGisAndDeepLinkParser.parseSharedLink("dgis://user@2gis.ru/routeSearch/rsType/car/to/86.08,55.35"))
        assertNull("dgis hostless authority rejected", TwoGisAndDeepLinkParser.parseSharedLink("dgis://:80/routeSearch/rsType/car/to/86.08,55.35"))
        assertNull("Non-finite overflow coord rejected", TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo?m=86.08," + "9".repeat(400)))
        assertEquals(
            listOf(BlackIceRisk.HIGH, BlackIceRisk.CAUTION, BlackIceRisk.NONE),
            WeatherForecastModel.decodeForecastJson(
                """[{"date":"2026-12-07","min":-2,"max":3,"wmo":0,"ice":"HIGH"},{"date":"2026-12-08","min":-1,"max":1,"wmo":0,"ice":"CAUTION"},{"date":"2026-12-09","min":2,"max":5,"wmo":0,"ice":"NONE"}]"""
            ).map { it.blackIceRisk }
        )
        // 2GIS invalid origin/dest branches
        val dgisBadFrom = TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/from/0.0,0.0/to/86.12,55.38")!!
        assertNull(dgisBadFrom.target.originLat)
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/from/86.08,55.35/to/0.0,0.0"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/rsType/car/to/0.0,0.0"))
        val dirBadFrom = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/directions/points/0.0,0.0|86.14,55.39")!!
        assertNull(dirBadFrom.target.originLat)
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/directions/points/86.08,55.35|0.0,0.0"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/kemerovo/firm/123/0.0,0.0?m=0.0,0.0"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://example.com/?m=86.0912,55.3567"))

        // TripHistoryLedger exhaustive branches
        val emptySnap = TripHistorySnapshot()
        assertTrue(TripHistoryLedger.recordTrip(emptySnap, 0L, 100L, Double.NaN, 100L, 50.0).trips.isEmpty())
        assertTrue(TripHistoryLedger.recordTrip(emptySnap, 0L, 100L, 5.0, 10L, 50.0).trips.isEmpty())
        val weirdTrip = TripHistoryLedger.recordTrip(emptySnap, 100L, 50L, 10.0, 600L, Double.NaN, avgFuelLPer100Km = Double.NaN)
        assertNull(weirdTrip.trips.first().avgFuelLPer100Km)
        val outRangeFuelTrip = TripHistoryLedger.recordTrip(emptySnap, 100L, 500L, 10.0, 600L, 80.0, avgFuelLPer100Km = 200.0)
        assertNull(outRangeFuelTrip.trips.first().avgFuelLPer100Km)
        val blankPinLabel = TripHistoryLedger.recordParkedPin(emptySnap, 55.3550, 86.0873, 1_000L, "   ")
        assertEquals("Парковка", blankPinLabel.parkedPin?.label)
        assertEquals(0, TripHistoryLedger.decodeJson(null).trips.size)
        assertEquals(0, TripHistoryLedger.decodeJson("x".repeat(65_537)).trips.size)
        assertEquals(0, TripHistoryLedger.decodeJson("""{"schemaVersion":1}""").trips.size)
        val trickyTripJson = JSONObject()
            .put("schemaVersion", 1)
            .put(
                "trips",
                JSONArray()
                    .put("not-obj")
                    .put(JSONObject().put("distKm", "bad").put("durSec", 100))
                    .put(JSONObject().put("distKm", 0.05).put("durSec", 100))
                    .put(JSONObject().put("distKm", 2.0).put("durSec", 5))
                    .put(
                        JSONObject().put("distKm", 5.0).put("durSec", 300)
                            .put("avgKmh", "bad").put("maxKmh", "bad").put("fuelL100", 500.0)
                    )
            )
            .put("parkedPin", JSONObject().put("lat", 0.0).put("lon", 0.0).put("label", "   "))
        val decodedTricky = TripHistoryLedger.decodeJson(trickyTripJson.toString())
        assertEquals(1, decodedTricky.trips.size)
        assertNull(decodedTricky.trips[0].avgFuelLPer100Km)
        assertNull(decodedTricky.parkedPin)
        val encodedNoPin = TripHistoryLedger.encodeJson(weirdTrip)
        assertNull(TripHistoryLedger.decodeJson(encodedNoPin).parkedPin)
        val pinBlankJson = JSONObject()
            .put("schemaVersion", 1)
            .put("parkedPin", JSONObject().put("lat", 55.3550).put("lon", 86.0873).put("label", "  "))
        assertEquals("Парковка", TripHistoryLedger.decodeJson(pinBlankJson.toString()).parkedPin?.label)

        // FuelEconomyEstimator exhaustive branches
        assertNull(FuelEconomyEstimator.fromMaf(501.0, 60.0))
        assertNull(FuelEconomyEstimator.fromMaf(10.0, Double.NaN)!!.litersPer100Km)
        assertNull(FuelEconomyEstimator.fromSpeedDensity(13_000, 50, 20, 60.0))
        assertNull(FuelEconomyEstimator.fromSpeedDensity(2000, 301, 20, 60.0))
        assertNull(FuelEconomyEstimator.fromSpeedDensity(2000, 50, -51, 60.0))
        assertNull(FuelEconomyEstimator.addFillup(emptyList(), Double.NaN, 30.0, 1L))
        assertNull(FuelEconomyEstimator.addFillup(emptyList(), 10_000_000.0, 30.0, 1L))
        assertNull(FuelEconomyEstimator.addFillup(emptyList(), 1000.0, Double.NaN, 1L))
        assertNull(FuelEconomyEstimator.addFillup(emptyList(), 1000.0, 251.0, 1L))
        val f1 = FuelEconomyEstimator.addFillup(emptyList(), 1000.0, 30.0, 1L)!!
        val f2TooClose = FuelEconomyEstimator.addFillup(f1, 1000.5, 30.0, 2L)!!
        assertNull(f2TooClose.last().computedLPer100Km)
        val f3TooFar = FuelEconomyEstimator.addFillup(f1, 7000.0, 30.0, 3L)!!
        assertNull(f3TooFar.last().computedLPer100Km)
        assertNull(FuelEconomyEstimator.averageManualLPer100Km(f2TooClose))
        assertNull(FuelEconomyEstimator.averageManualLPer100Km(f3TooFar))
        assertNull(
            FuelEconomyEstimator.averageManualLPer100Km(
                listOf(FuelFillupRecord(1L, 1000.0, 30.0), FuelFillupRecord(2L, 1200.0, 0.0))
            )
        )
        assertEquals(emptyList<FuelFillupRecord>(), FuelEconomyEstimator.decodeFillupsJson(null))
        assertEquals(emptyList<FuelFillupRecord>(), FuelEconomyEstimator.decodeFillupsJson("x".repeat(32 * 1024 + 1)))
        val trickyFillups = JSONArray()
            .put("not-obj")
            .put(JSONObject().put("odo", -1.0).put("liters", 20.0))
            .put(JSONObject().put("odo", "bad").put("liters", 20.0))
            .put(JSONObject().put("odo", 100.0).put("liters", "bad"))
            .put(JSONObject().put("odo", 100.0).put("liters", 0.05))
            .put(JSONObject().put("odo", 100.0).put("liters", 20.0).put("l100", 500.0))
            .put(JSONObject().put("odo", 200.0).put("liters", 20.0).put("l100", 0.1))
            .put(JSONObject().put("odo", 300.0).put("liters", 20.0).put("l100", "bad"))
        val decodedTrickyFillups = FuelEconomyEstimator.decodeFillupsJson(trickyFillups.toString())
        assertEquals(3, decodedTrickyFillups.size)
        assertNull(decodedTrickyFillups[0].computedLPer100Km)
        val over20 = JSONArray()
        for (i in 1..25) over20.put(JSONObject().put("odo", i * 100.0).put("liters", 10.0))
        assertEquals(FuelEconomyEstimator.MAX_FILLUPS, FuelEconomyEstimator.decodeFillupsJson(over20.toString()).size)
        assertTrue(FuelEconomyEstimator.encodeFillupsJson(f1).contains("\"odo\""))

        // Additional Infinity & Tuesday branches for >=95% JaCoCo pure-JVM branch coverage
        assertFalse(GeoCoordBounds.isValidWgs84Coord(Double.POSITIVE_INFINITY, 86.0))
        assertFalse(GeoCoordBounds.isValidWgs84Coord(55.0, Double.POSITIVE_INFINITY))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(Double.POSITIVE_INFINITY, 86.0))
        assertFalse(GeoCoordBounds.isValidMercatorCoord(55.0, Double.NaN))
        assertEquals(1.6, FuelCalibration(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).normalized().displacementLiters, 1e-6)
        assertNull(FuelEconomyEstimator.fromMaf(Double.POSITIVE_INFINITY, 60.0))
        assertNull(FuelEconomyEstimator.fromMaf(10.0, Double.POSITIVE_INFINITY)!!.litersPer100Km)
        assertNull(FuelEconomyEstimator.addFillup(emptyList(), Double.POSITIVE_INFINITY, 30.0, 1L))
        assertNull(FuelEconomyEstimator.addFillup(emptyList(), 1000.0, Double.POSITIVE_INFINITY, 1L))
        assertTrue(TripHistoryLedger.recordTrip(emptySnap, 0L, 100L, Double.POSITIVE_INFINITY, 100L, 50.0).trips.isEmpty())
        assertEquals(0.0, TripHistoryLedger.recordTrip(emptySnap, 0L, 100L, 1.0, 100L, Double.POSITIVE_INFINITY, avgFuelLPer100Km = 0.5).trips.first().avgFuelLPer100Km ?: 0.0, 1e-6)
        val tueArr = JSONArray()
        listOf("2026-12-06", "2026-12-07", "2026-12-08").forEach { d ->
            tueArr.put(JSONObject().put("date", d).put("min", 0).put("max", 2).put("wmo", 0))
        }
        assertEquals("Вт", WeatherForecastModel.decodeForecastJson(tueArr.toString(), today = LocalDate.of(2026, 12, 6))[2].dayLabelRu)
        assertEquals("", PreferredAppBindings.resolveDisplayLabelRu("com.example.").take(0))
        assertEquals("Аудио", PreferredAppBindings.resolveDisplayLabelRu("   "))
        assertEquals(PreferredAppsConfig(), PreferredAppsConfig.decodeJson("   "))
        assertEquals(0, TripHistoryLedger.decodeJson("   ").trips.size)
        assertEquals(emptyList<DailyWeatherForecast>(), WeatherForecastModel.decodeForecastJson("   "))
    }
}
