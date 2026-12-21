package tools.hulauncher.automotive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.ColdBootAutoLaunchCoordinator
import tools.hulauncher.ColdBootLaunchRequest
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.persistence.TripCsvExporter
import tools.hulauncher.persistence.TripHistoryStore
import java.io.File
import java.nio.file.Files

class L3c2BranchCoverageTest {

    @Test
    fun tripHistoryLedger_removeSummaryCsvAndSanitizerEdgeBranches() {
        // removeTripByIdOrEndEpoch: match by id, match by endedAtEpochMs fallback, miss, non-matching siblings
        val e1 = TripHistoryEntry(10L, 1_000L, 61_000L, 5.0, 60L, 50.0, 60.0, 8.0, "A")
        val e2 = TripHistoryEntry(20L, 2_000L, 122_000L, 10.0, 120L, 60.0, 80.0, null, "B")
        val snap = TripHistorySnapshot(trips = listOf(e1, e2))

        val removedById = TripHistoryLedger.removeTripByIdOrEndEpoch(snap, tripId = 10L)
        assertEquals(listOf(e2), removedById.trips)

        val removedByEnd = TripHistoryLedger.removeTripByIdOrEndEpoch(snap, tripId = 999L, endedAtEpochMs = 122_000L)
        assertEquals(listOf(e1), removedByEnd.trips)

        val missedEnd = TripHistoryLedger.removeTripByIdOrEndEpoch(snap, tripId = 999L, endedAtEpochMs = 777_777L)
        assertEquals(snap, missedEnd)

        val missedNoEnd = TripHistoryLedger.removeTripByIdOrEndEpoch(snap, tripId = 999L, endedAtEpochMs = 0L)
        assertEquals(snap, missedNoEnd)

        // computePeriodSummary: empty, invalid/NaN/out-of-range fallback & trip fuel, 0 duration, Long overflow, zero/NaN distance
        val emptySummary = TripHistoryLedger.computePeriodSummary(emptyList(), 8.0)
        assertEquals(0, emptySummary.tripCount)
        assertNull(emptySummary.estimatedFuelLiters)

        val degenerateTrips = listOf(
            TripHistoryEntry(1L, 0L, 0L, Double.NaN, 0L, 0.0, 0.0, Double.NaN, ""),
            TripHistoryEntry(2L, 0L, 0L, -5.0, 0L, 0.0, 0.0, 0.2, ""),
            TripHistoryEntry(3L, 0L, 0L, 0.0, 0L, 0.0, 0.0, 150.0, "")
        )
        for (badFallback in listOf(null, Double.NaN, Double.POSITIVE_INFINITY, 0.5, 120.0)) {
            val s = TripHistoryLedger.computePeriodSummary(degenerateTrips, badFallback)
            assertEquals(3, s.tripCount)
            assertEquals(0.0, s.totalDistanceKm, 0.001)
            assertEquals(0.0, s.weightedAvgSpeedKmh, 0.001)
            assertNull(s.estimatedFuelLiters)
        }
        val withFallback = TripHistoryLedger.computePeriodSummary(
            listOf(TripHistoryEntry(1L, 0L, 3_600_000L, 50.0, 3_600L, 50.0, 70.0, null, "Дом")),
            fallbackAvgFuelLPer100Km = 8.0
        )
        assertEquals(4.0, withFallback.estimatedFuelLiters ?: -1.0, 0.01)

        // Overflow guard on totalSec + valid duration with 0 km
        val zeroDistWithDur = TripHistoryLedger.computePeriodSummary(
            listOf(TripHistoryEntry(1L, 0L, 60_000L, 0.0, 60L, 0.0, 0.0, 8.0, "")),
            fallbackAvgFuelLPer100Km = 8.0
        )
        assertEquals(0.0, zeroDistWithDur.weightedAvgSpeedKmh, 0.001)
        assertNull(zeroDistWithDur.estimatedFuelLiters)

        // sanitizeCsvCell: plain safe, empty, leading whitespace before formula triggers, embedded CR/LF/NUL, quotes/commas
        assertEquals("Работа", TripHistoryLedger.sanitizeCsvCell("Работа"))
        assertEquals("", TripHistoryLedger.sanitizeCsvCell(""))
        assertEquals("'  =1+1", TripHistoryLedger.sanitizeCsvCell("  =1+1"))
        assertEquals("'  +1", TripHistoryLedger.sanitizeCsvCell("  +1"))
        assertEquals("'  -1", TripHistoryLedger.sanitizeCsvCell("  -1"))
        assertEquals("'  @SUM", TripHistoryLedger.sanitizeCsvCell("  @SUM"))
        assertEquals("a b c", TripHistoryLedger.sanitizeCsvCell("a\u0000b\nc"))
        assertEquals("\"a,b\"", TripHistoryLedger.sanitizeCsvCell("a,b"))
        assertEquals("\"a\"\"b\"", TripHistoryLedger.sanitizeCsvCell("a\"b"))

        // encodeTripsAndFillupsCsv: non-finite/out-of-range numbers on both trips and fillups + byte cap on fillups
        val mixedTrips = listOf(
            TripHistoryEntry(1L, 0L, -5L, Double.NaN, 10L, Double.NaN, Double.POSITIVE_INFINITY, Double.NaN, "ok"),
            TripHistoryEntry(2L, 0L, 60_000L, 12.5, 60L, 60.0, 80.0, 0.2, "lowFuel"),
            TripHistoryEntry(3L, 0L, 120_000L, 15.0, 60L, 60.0, 80.0, 120.0, "highFuel"),
            TripHistoryEntry(4L, 0L, 180_000L, 20.0, 60L, 60.0, 80.0, 8.5, "goodFuel")
        )
        val mixedFillups = listOf(
            FuelFillupRecord(1_700_000_000_000L, Double.NaN, Double.POSITIVE_INFINITY, Double.NaN),
            FuelFillupRecord(1_700_000_001_000L, 100_000.0, 40.0, 0.5),
            FuelFillupRecord(1_700_000_002_000L, 100_500.0, 45.0, 150.0),
            FuelFillupRecord(1_700_000_003_000L, 101_000.0, 42.0, 8.4),
            FuelFillupRecord(1_700_000_004_000L, 101_500.0, 43.0, null)
        )
        val fullCsv = TripHistoryLedger.encodeTripsAndFillupsCsv(mixedTrips, mixedFillups)
        assertTrue(fullCsv.contains("TRIP,1970-01-01T00:00:00Z,0.00,10,0.0,0.0,,,,ok"))
        assertTrue(fullCsv.contains("FILLUP,"))

        // Cap that lets trips fit but cuts fillups mid-loop
        val tripsOnlyCsv = TripHistoryLedger.encodeTripsAndFillupsCsv(mixedTrips.take(1), emptyList())
        val tightCap = tripsOnlyCsv.toByteArray().size + 10
        val cappedCsv = TripHistoryLedger.encodeTripsAndFillupsCsv(mixedTrips.take(1), mixedFillups, maxBytes = tightCap)
        assertTrue(cappedCsv.toByteArray().size <= tightCap)
    }

    @Test
    fun preferredAppBindings_geoUriTargetsShortLabelsAndMusicChipBranches() {
        // buildGeoRouteUri: invalid coord, blank label, paren-stripping label
        assertEquals("", PreferredAppBindings.buildGeoRouteUri(Double.NaN, 86.0, "Дом"))
        assertEquals("", PreferredAppBindings.buildGeoRouteUri(95.0, 86.0, "Дом"))
        assertEquals("geo:55.350000,86.080000?q=55.350000,86.080000", PreferredAppBindings.buildGeoRouteUri(55.35, 86.08, "   "))
        assertTrue(PreferredAppBindings.buildGeoRouteUri(55.35, 86.08, "(Дом)").contains("(%D0%94%D0%BE%D0%BC)"))

        // orderRouteLaunchTargets: non-geo uri, null geo uri, non-geo pkg, null pkg
        val noGeo = PreferredAppBindings.orderRouteLaunchTargets("app.organicmaps", "yandexmaps://a", null, null, null)
        assertEquals(1, noGeo.size)
        val badScheme = PreferredAppBindings.orderRouteLaunchTargets("app.organicmaps", "yandexmaps://a", null, null, "https://evil")
        assertEquals(1, badScheme.size)
        val nonGeoPkg = PreferredAppBindings.orderRouteLaunchTargets("ru.yandex.yandexmaps", "yandexmaps://a", null, null, "geo:55.35,86.08")
        assertEquals(1, nonGeoPkg.size)
        val nullPkg = PreferredAppBindings.orderRouteLaunchTargets(null, "yandexmaps://a", "yandexnavi://b", "dgis://c", "geo:55.35,86.08")
        assertEquals(3, nullPkg.size)

        // resolveNavChipShortLabelRu: exhaustive switch coverage
        assertEquals("Я.Карты", PreferredAppBindings.resolveNavChipShortLabelRu(null))
        assertEquals("Я.Карты", PreferredAppBindings.resolveNavChipShortLabelRu("ru.yandex.yandexmaps"))
        assertEquals("Я.Нави", PreferredAppBindings.resolveNavChipShortLabelRu("ru.yandex.yandexnavi"))
        assertEquals("2ГИС", PreferredAppBindings.resolveNavChipShortLabelRu("ru.dublgis.dgismobile"))
        assertEquals("OsmAnd+", PreferredAppBindings.resolveNavChipShortLabelRu("net.osmand.plus"))
        assertEquals("OsmAnd", PreferredAppBindings.resolveNavChipShortLabelRu("net.osmand"))
        assertEquals("Organic", PreferredAppBindings.resolveNavChipShortLabelRu("app.organicmaps"))
        assertEquals("CoMaps", PreferredAppBindings.resolveNavChipShortLabelRu("app.comaps"))
        assertEquals("Magic E.", PreferredAppBindings.resolveNavChipShortLabelRu("com.generalmagic.magicearth"))
        assertEquals("Customnav", PreferredAppBindings.resolveNavChipShortLabelRu("org.example.customnav"))

        // resolveMusicChipLabelRu: null / yandex / custom in both narrow and wide
        assertEquals("Я.Музыка", PreferredAppBindings.resolveMusicChipLabelRu(null, narrow = false))
        assertEquals("Я.Муз", PreferredAppBindings.resolveMusicChipLabelRu(null, narrow = true))
        assertEquals("Я.Музыка", PreferredAppBindings.resolveMusicChipLabelRu("ru.yandex.music", narrow = false))
        assertEquals("Я.Муз", PreferredAppBindings.resolveMusicChipLabelRu("ru.yandex.music", narrow = true))
        assertEquals("Звук", PreferredAppBindings.resolveMusicChipLabelRu("com.zvooq.openplay", narrow = false))
        assertEquals("Poweramp", PreferredAppBindings.resolveMusicChipLabelRu("com.maxmpz.audioplayer", narrow = true))
    }

    @Test
    fun coldBootCoordinator_peekAndConsumeRequestAllBranches() {
        val c1 = ColdBootAutoLaunchCoordinator()
        assertEquals(ColdBootLaunchRequest.Package("app.organicmaps"), c1.peekRequest(AutoLaunchTarget.NONE, "app.organicmaps"))
        assertEquals(ColdBootLaunchRequest.App(QuickApp.ZLINK), c1.peekRequest(AutoLaunchTarget.ZLINK, null))
        assertNull(c1.peekRequest(AutoLaunchTarget.NONE, null))
        c1.disarm()
        assertNull(c1.peekRequest(AutoLaunchTarget.YANDEX_MAPS, "app.organicmaps"))
        assertNull(c1.consumeRequestIfReady(AutoLaunchTarget.YANDEX_MAPS, "app.organicmaps", isForeground = true, hasBlockingUi = false))

        // Backgrounded or blocking UI disarms without launching
        val c2 = ColdBootAutoLaunchCoordinator()
        assertNull(c2.consumeRequestIfReady(AutoLaunchTarget.YANDEX_MAPS, "app.organicmaps", isForeground = false, hasBlockingUi = false))
        assertFalse(c2.isPending())

        val c3 = ColdBootAutoLaunchCoordinator()
        assertNull(c3.consumeRequestIfReady(AutoLaunchTarget.YANDEX_MAPS, "app.organicmaps", isForeground = true, hasBlockingUi = true))
        assertFalse(c3.isPending())

        val c4 = ColdBootAutoLaunchCoordinator()
        assertNull(c4.consumeRequestIfReady(AutoLaunchTarget.NONE, null, isForeground = true, hasBlockingUi = false))
        assertFalse(c4.isPending())
    }

    @Test
    fun tripCsvExporterAndTripHistoryStore_edgeBranches() {
        val dir = Files.createTempDirectory("l3c2-cov").toFile()
        try {
            // TripCsvExporter: primary SD success + all candidates blocked failure
            val sdTarget = File(dir, "sd/drivedeck-trips-fuel.csv")
            val okExporter = TripCsvExporter { listOf(sdTarget to true) }
            val okRes = okExporter.exportCsv(emptyList(), emptyList())
            assertTrue(okRes.success)
            assertNotNull(okRes.file)
            assertTrue(okRes.isExternalSd)
            assertTrue(okRes.summaryRu.contains("/sdcard/hulauncher/diag"))

            val throwingExporter = TripCsvExporter { throw SecurityException("scoped storage blocked") }
            val throwRes = throwingExporter.exportCsv(emptyList(), emptyList())
            assertFalse(throwRes.success)
            assertNull(throwRes.file)

            val blocked1 = File(dir, "b1/drivedeck-trips-fuel.csv").apply { mkdirs() }
            val blocked2 = File(dir, "b2/drivedeck-trips-fuel.csv").apply { mkdirs() }
            val failExporter = TripCsvExporter { listOf(blocked1 to true, blocked2 to false) }
            val failRes = failExporter.exportCsv(emptyList(), emptyList())
            assertFalse(failRes.success)
            assertNull(failRes.file)

            // TripHistoryStore removeTripEntry no-op when empty or missing
            val store = TripHistoryStore(dir, asyncScope = null)
            assertFalse(store.removeTripEntry(99L, 123_456L))
            val id = store.recordCompletedTripReturningId(1_000L, 61_000L, 2.0, 60L, 50.0, 8.0, "Тест")
            assertNotNull(id)
            assertFalse(store.removeTripEntry(id!! + 100L, 999_999L))
            assertTrue(store.removeTripEntry(id, 61_000L))
            store.close()
        } finally {
            dir.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        }
    }
}
