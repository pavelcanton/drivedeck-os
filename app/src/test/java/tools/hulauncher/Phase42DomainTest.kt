package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.DriveLockGuard
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.EmergencyAudioGuard
import tools.hulauncher.domain.EngineEmergencyAlert
import tools.hulauncher.domain.FatigueRestTracker
import tools.hulauncher.ui.map.MapFrustumCuller
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.NoaaSolarCalculator
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.ThemeSource
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TileValidation
import tools.hulauncher.domain.TripComputer
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.domain.YandexNavParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.sql.DriverManager
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong

/**
 * Phase 4.2A mechanical Red->Green TDD regression & feature suite for lane42a_domain.
 * Covers all 34 assigned SPEC_IDs with zero mocks and zero Thread.sleep.
 */
class Phase42DomainTest {

    companion object {
        private const val KEM_LAT = 55.354968
        private const val KEM_LON = 86.087314
        private const val NSK_LAT = 55.008353
        private const val NSK_LON = 82.935733
        private const val EARTH_RADIUS_M = 6_371_000.0
    }

    private fun shiftNorth(lat: Double, meters: Double): Double =
        lat + Math.toDegrees(meters / EARTH_RADIUS_M)

    private fun writeBe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        writeBe32(out, data.size)
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        writeBe32(out, crc.value.toInt())
    }

    /** Builds a genuine W3C-compliant solid indexed (colorType=3) or RGB (colorType=2) PNG. */
    private fun buildValidW3cPng(
        width: Int = 256,
        height: Int = 256,
        colorType: Int = 3,
        bitDepth: Int = 1,
        targetTotalBytes: Int? = null
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream()
        writeBe32(ihdr, width)
        writeBe32(ihdr, height)
        ihdr.write(bitDepth)
        ihdr.write(colorType)
        ihdr.write(0) // deflate
        ihdr.write(0) // adaptive filter
        ihdr.write(0) // non-interlaced
        writePngChunk(baos, "IHDR", ihdr.toByteArray())
        if (colorType == 3) {
            writePngChunk(baos, "PLTE", byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60))
        }
        val rowBytes = when (colorType) {
            0 -> (width * bitDepth + 7) / 8
            2 -> width * 3 * (bitDepth / 8)
            3 -> (width * bitDepth + 7) / 8
            4 -> width * 2 * (bitDepth / 8)
            else -> width * 4 * (bitDepth / 8)
        }
        val rawScanlines = ByteArray(height * (1 + rowBytes))
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(rawScanlines)
        deflater.finish()
        val compOut = ByteArrayOutputStream()
        val tmp = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(tmp)
            if (n > 0) compOut.write(tmp, 0, n)
        }
        deflater.end()
        writePngChunk(baos, "IDAT", compOut.toByteArray())
        if (targetTotalBytes != null) {
            // Add a valid ancillary tEXt chunk to hit exact byte size (12 bytes overhead + data)
            val needed = targetTotalBytes - (baos.size() + 12)
            require(needed >= 12) { "Cannot pad PNG to $targetTotalBytes (already ${baos.size() + 12} B)" }
            val textPayload = ByteArray(needed - 12) { 'A'.code.toByte() }
            textPayload[0] = 'k'.code.toByte()
            textPayload[1] = 0
            writePngChunk(baos, "tEXt", textPayload)
        }
        writePngChunk(baos, "IEND", ByteArray(0))
        return baos.toByteArray()
    }

    private fun putLe16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putLe24(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
    }

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun buildVp8lChunk(w: Int, h: Int): ByteArray {
        val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14)
        return byteArrayOf(
            'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), 'L'.code.toByte(),
            7, 0, 0, 0,
            0x2F,
            (bits and 0xFF).toByte(), ((bits ushr 8) and 0xFF).toByte(),
            ((bits ushr 16) and 0xFF).toByte(), ((bits ushr 24) and 0xFF).toByte(),
            0x00, 0x00
        )
    }

    private fun buildRiffWebp(chunks: ByteArray, extraTrailing: ByteArray = ByteArray(0)): ByteArray {
        val riffSize = 4 + chunks.size
        val out = ByteArray(8 + riffSize + extraTrailing.size)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, riffSize)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        chunks.copyInto(out, 12)
        extraTrailing.copyInto(out, 12 + chunks.size)
        return out
    }

    private fun buildVp8xChunk(w: Int, h: Int, flags: Int = 0): ByteArray {
        val out = ByteArray(18)
        "VP8X".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, 10)
        out[8] = (flags and 0xFF).toByte()
        putLe24(out, 12, w - 1)
        putLe24(out, 15, h - 1)
        return out
    }

    private fun buildAnimChunk(): ByteArray {
        val out = ByteArray(14)
        "ANIM".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, 6)
        return out
    }

    private fun buildAnmfChunk(w: Int, h: Int, inner: ByteArray): ByteArray {
        val innerPad = if ((inner.size and 1) != 0) byteArrayOf(0) else ByteArray(0)
        val payloadLen = 16 + inner.size + innerPad.size
        val pad = payloadLen and 1
        val out = ByteArray(8 + payloadLen + pad)
        "ANMF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, payloadLen)
        putLe24(out, 8 + 6, w - 1)
        putLe24(out, 8 + 9, h - 1)
        inner.copyInto(out, 24)
        innerPad.copyInto(out, 24 + inner.size)
        return out
    }

    private fun encodePolyline5(coords: DoubleArray): String {
        val sb = StringBuilder()
        var prevLat = 0L
        var prevLon = 0L
        var i = 0
        while (i + 1 < coords.size) {
            val lat = (coords[i] * 1e5).roundToLong()
            val lon = (coords[i + 1] * 1e5).roundToLong()
            for (delta in longArrayOf(lat - prevLat, lon - prevLon)) {
                var v = if (delta < 0L) (delta shl 1).inv() else (delta shl 1)
                while (v >= 0x20L) {
                    sb.append(((0x20L or (v and 0x1FL)) + 63L).toInt().toChar())
                    v = v ushr 5
                }
                sb.append((v + 63L).toInt().toChar())
            }
            prevLat = lat
            prevLon = lon
            i += 2
        }
        return sb.toString()
    }

    private fun completeElmInit(machine: Elm327SessionMachine) {
        for (cmd in Elm327Protocol.INIT_COMMANDS) {
            assertEquals(cmd, machine.nextRequest().command)
            assertTrue(machine.onIncomingAscii("OK\r>") is Elm327SessionMachine.IncomingEvent.Completed)
        }
        assertTrue(machine.isInitialized)
    }

    private fun acquireKwp(machine: Elm327SessionMachine) {
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, machine.nextRequest().command)
        machine.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, machine.nextRequest().command)
        machine.onIncomingAscii("41 05 7B\r>")
    }

    // =========================================================================
    // 1. BUG-050: TripComputer invariant 0 <= movingMs <= elapsedMs never rewinds
    // =========================================================================

    @Test
    fun bug050_tripComputerNeverRewindsElapsedBelowMovingMsOrLastFix() {
        val trip = TripComputer()
        trip.onLocationFix(KEM_LAT, KEM_LON, 54.0, 5f, nowMs = 1_000L)
        val afterMove = trip.onLocationFix(shiftNorth(KEM_LAT, 150.0), KEM_LON, 54.0, 5f, nowMs = 11_000L)
        assertEquals(10_000L, afterMove.movingMs)
        assertEquals(10_000L, afterMove.elapsedMs)

        // Out-of-order older fix, rejected invalid coord, rejected coarse fix, and early snapshot
        val outOfOrder = trip.onLocationFix(shiftNorth(KEM_LAT, 160.0), KEM_LON, 54.0, 5f, nowMs = 5_000L)
        assertTrue("elapsedMs (${outOfOrder.elapsedMs}) must be >= movingMs (${outOfOrder.movingMs})", outOfOrder.elapsedMs >= outOfOrder.movingMs)
        assertEquals(10_000L, outOfOrder.elapsedMs)

        val badCoordEarly = trip.onLocationFix(Double.NaN, KEM_LON, 54.0, 5f, nowMs = 2_000L)
        assertEquals(10_000L, badCoordEarly.elapsedMs)

        val badAccEarly = trip.onLocationFix(KEM_LAT, KEM_LON, 54.0, 99f, nowMs = 3_000L)
        assertEquals(10_000L, badAccEarly.elapsedMs)

        val earlySnap = trip.snapshot(4_000L)
        assertTrue("snapshot elapsedMs (${earlySnap.elapsedMs}) must be >= movingMs (${earlySnap.movingMs})", earlySnap.elapsedMs >= earlySnap.movingMs)
        assertEquals(10_000L, earlySnap.elapsedMs)

        // Normal monotonic progression preserved
        assertEquals(20_000L, trip.snapshot(21_000L).elapsedMs)
    }

    // =========================================================================
    // 2. BUG-051: TripComputer stale outlierStartMs does not drop real distance/movingMs
    // =========================================================================

    @Test
    fun bug051_tripComputerClearsStaleOutlierChainOnPlausiblePostGapFix() {
        val trip = TripComputer()
        trip.onLocationFix(KEM_LAT, KEM_LON, 54.0, 5f, nowMs = 1_000L)
        // Transient +600m GPS spike at t=2s (600 m/s > 120 m/s -> rejected, sets outlierStartMs=2000)
        val afterSpike = trip.onLocationFix(shiftNorth(KEM_LAT, 600.0), KEM_LON, 54.0, 5f, nowMs = 2_000L)
        assertEquals(0.0, afterSpike.distanceKm, 1e-9)

        // 10s later (t=12s) car legitimately drove 200m north (200m / 11s = 18.2 m/s <= 120 m/s;
        // also 400m from spike in 10s = 40 m/s <= 120 m/s so consistentWithOutlier would be true!)
        val recovered = trip.onLocationFix(shiftNorth(KEM_LAT, 200.0), KEM_LON, 54.0, 5f, nowMs = 12_000L)
        assertEquals("Legitimate 200m drive after spike must accumulate", 0.200, recovered.distanceKm, 0.005)
        assertEquals("Legitimate 11s moving time must accumulate", 11_000L, recovered.movingMs)
    }

    // =========================================================================
    // 3. BUG-052: SavedPlacesCatalog lossless round-trip, decode dedup, consistent remove()
    // =========================================================================

    @Test
    fun bug052_savedPlacesCatalogLosslessEdgeCoordsDecodeDedupAndConsistentRemove() {
        val mercatorEdge = SavedPlace("edge_1", "Север", 85.05112878, 86.087314, SavedPlaceIcon.PIN)
        val southEdge = SavedPlace("edge_2", "Юг", -85.05112878, -180.0, SavedPlaceIcon.PIN)
        val nearZero = SavedPlace("zero_1", "Остров", 1e-7, 1e-7, SavedPlaceIcon.HOME)
        val sanitized = SavedPlacesCatalog.sanitizeList(listOf(mercatorEdge, southEdge, nearZero))
        assertEquals(3, sanitized.size)

        // encode -> decode must preserve all 3 losslessly
        val encoded = SavedPlacesCatalog.encode(sanitized)
        val decoded = SavedPlacesCatalog.decode(encoded)
        assertEquals("Mercator-edge and near-zero places must survive encode/decode", 3, decoded.size)
        assertEquals(85.05112878, decoded[0].lat, 1e-12)
        assertEquals(-85.05112878, decoded[1].lat, 1e-12)
        assertEquals(1e-7, decoded[2].lat, 1e-12)
        assertEquals(1e-7, decoded[2].lon, 1e-12)

        // toGeoUri -> YandexLinkParser.parseSharedText must survive for all 3
        for (p in sanitized) {
            val uri = SavedPlacesCatalog.toGeoUri(p)
            val parsed = YandexLinkParser.parseSharedText(uri)
            assertNotNull("toGeoUri failed round-trip for $p -> $uri", parsed)
            assertEquals(p.lat, parsed!!.destLat, 1e-8)
            assertEquals(p.lon, parsed.destLon, 1e-8)
        }

        // decode() deduplicates before applying MAX_PLACES=8 cap
        val dupRaw = (1..8).joinToString(";") { "dup_id|HOME|55.35|86.08|Дом" } + ";" +
            (2..8).joinToString(";") { i -> "id_$i|WORK|${55.1 + i * 0.01}|86.08|Точка $i" }
        val deduped = SavedPlacesCatalog.decode(dupRaw)
        assertEquals("decode must deduplicate before capping at MAX_PLACES", SavedPlacesCatalog.MAX_PLACES, deduped.size)

        // remove() normalizes dirty ID identically to upsert()
        val withDirtyId = SavedPlacesCatalog.upsert(emptyList(), SavedPlace("home 1!", "Дом", 55.35, 86.08))
        assertEquals(1, withDirtyId.size)
        assertTrue("remove('home 1!') must match sanitized id from upsert", SavedPlacesCatalog.remove(withDirtyId, "home 1!").isEmpty())
    }

    // =========================================================================
    // 4. SEC-007: YandexLinkParser rejects geo: embedded inside untrusted URLs
    // =========================================================================

    @Test
    fun sec007_yandexLinkParserIgnoresGeoEmbeddedInsideUntrustedUrlQueryOrFragment() {
        assertNull(YandexLinkParser.parseSharedText("https://evil.com/?q=geo:55.354968,86.087314"))
        assertNull(YandexLinkParser.parseSharedText("https://evil.com/path/geo:55.354968,86.087314"))
        assertNull(YandexLinkParser.parseSharedText("https://evil.com/#geo:55.354968,86.087314"))
        assertNull(YandexLinkParser.parseSharedText("https://evil.com/?a=1&b=geo:55.354968,86.087314"))

        // Standalone geo: on separate line/word still parsed
        val standalone = YandexLinkParser.parseSharedText("https://evil.com/page\ngeo:55.354968,86.087314")
        assertNotNull(standalone)
        assertEquals(KEM_LAT, standalone!!.destLat, 1e-6)
        assertEquals(KEM_LON, standalone.destLon, 1e-6)
    }

    // =========================================================================
    // 5. SEC-008: Unicode Cf (BMP + supplementary), U+2028/U+2029, invisible fillers
    // =========================================================================

    @Test
    fun sec008_stripsSupplementaryCfUnlistedCfLineSeparatorsAndRejectsInvisibleFillers() {
        // Supplementary Tag Cf U+E0001 (\uDB40\uDC01), BMP Cf U+2061, Line/Para separators U+2028/U+2029
        assertEquals(
            NavParseResult.RouteFinished,
            YandexNavParser.parse("ru.yandex.yandexmaps", "Вы \uDB40\uDC01приехали", "ул. Ленина")
        )
        assertEquals(
            NavParseResult.RouteFinished,
            YandexNavParser.parse("ru.yandex.yandexmaps", "Вы \u2061приехали", "ул. Ленина")
        )
        assertEquals(
            NavParseResult.RouteFinished,
            YandexNavParser.parse("ru.yandex.yandexmaps", "Вы \u2028приехали", "ул. Ленина")
        )
        assertEquals(
            NavParseResult.Ignored,
            YandexNavParser.parse("ru.yandex.yandexmaps", "Скид\uDB40\uDC01ка на заправку", "Ак\u2029ция")
        )

        // YandexLinkParser strips supplementary Cf / invisible fillers and collapses spaces BEFORE 64-char cap
        val padded = YandexLinkParser.parseSharedText(" ".repeat(70) + "Кафе   Сибирь\ngeo:55.354968,86.087314")
        assertNotNull(padded)
        assertEquals("Кафе Сибирь", padded!!.label)

        val invisibleFiller = YandexLinkParser.parseSharedText("\u2800\u3164\uFFA0\u115F\u1160\uDB40\uDC01\u2061\ngeo:55.354968,86.087314")
        assertNotNull(invisibleFiller)
        assertEquals("Invisible fillers must yield empty label", "", invisibleFiller!!.label)

        // Valid Cyrillic + emoji preserved
        val validEmoji = YandexLinkParser.parseSharedText("Дом \uD83C\uDFE0\ngeo:55.354968,86.087314")
        assertEquals("Дом \uD83C\uDFE0", validEmoji!!.label)
    }

    // =========================================================================
    // 6. BUG-053: # before ?, geo: no plain fallback, yandexnavi allowlist, + lookbehind, q= pin priority
    // =========================================================================

    @Test
    fun bug053_yandexLinkParserQueryBeforeFragmentAllowlistPlusLookbehindAndGeoPinPriority() {
        // 1. ?query inside #fragment must NOT be parsed
        assertNull(YandexLinkParser.parseSharedText("https://yandex.ru/maps/#foo?ll=86.087314,55.354968"))

        // 2. Rejected geo: must NOT fall back to plain coords in fragment/remainder
        assertNull(YandexLinkParser.parseSharedText("geo:0,0#55.354968,86.087314"))

        // 3. yandexnavi:// authority/action allowlist
        assertNull(YandexLinkParser.parseSharedText("yandexnavi://evil_action?lat_to=55.354968&lon_to=86.087314"))
        assertNotNull(YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.354968&lon_to=86.087314"))

        // 4. PLAIN_COORDS_REGEX lookbehind includes '+' so malformed '++55.35, 86.08' is rejected
        assertNull(YandexLinkParser.parseSharedText("++55.354968, 86.087314"))
        val validPlus = YandexLinkParser.parseSharedText("+55.354968, +86.087314")
        assertNotNull(validPlus)
        assertEquals(KEM_LAT, validPlus!!.destLat, 1e-6)

        // 5. parseGeoUri prefers q= pin coords over viewport coords
        val geoPin = YandexLinkParser.parseSharedText("geo:55.000000,86.000000?q=55.354968,86.087314(Pin)")
        assertNotNull(geoPin)
        assertEquals(KEM_LAT, geoPin!!.destLat, 1e-6)
        assertEquals(KEM_LON, geoPin.destLon, 1e-6)
        assertEquals("Pin", geoPin.label)
    }

    // =========================================================================
    // 7. BUG-054: YandexNavParser DURATION_BODY, STREET_PREFIX справа/слева, FINISH boundaries, ReDoS
    // =========================================================================

    @Test
    fun bug054_yandexNavParserDurationDaysMinutesHouseSuffixStreetDirectionsAndFinishWordBoundaries() {
        // 1. Optional hours + optional minutes: "1 д 15 мин" preserved intact
        val dayMin = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Прямо", "Трасса Р-255", "1 д 15 мин") as NavParseResult.Maneuver
        assertEquals("1 д 15 мин", dayMin.instruction.remainingTime)
        assertEquals("1 д 15 мин", dayMin.instruction.eta)

        // 2. Street house suffix "15 д" must NOT misparse as 15-day remainingTime
        val houseSuffix = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м • Направо", "ул. Ленина, 15 д") as NavParseResult.Maneuver
        assertEquals("", houseSuffix.instruction.remainingTime)
        assertEquals("", houseSuffix.instruction.eta)

        // 3. STREET_PREFIX_REGEX must NOT strip direction keywords "справа" / "слева"
        val dirRight = YandexNavParser.parse("ru.yandex.yandexmaps", "100 м", "пр. Ленина справа") as NavParseResult.Maneuver
        assertEquals("↱", dirRight.instruction.icon)
        val dirLeft = YandexNavParser.parse("ru.yandex.yandexmaps", "100 м", "ул. Кирова слева") as NavParseResult.Maneuver
        assertEquals("↰", dirLeft.instruction.icon)

        // 4. FINISH_KEYWORDS word boundaries: "Arrivederci" must NOT trigger RouteFinished
        val arrivederci = YandexNavParser.parse("com.google.android.apps.maps", "200 m • Turn right", "Arrivederci Cafe")
        assertTrue("Arrivederci must NOT be RouteFinished, got $arrivederci", arrivederci is NavParseResult.Maneuver)
        assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("com.google.android.apps.maps", "You have arrived!", "Main St"))

        // 5. ReDoS linear-time verification
        val hostile = "1 д " + "15 мин ".repeat(80) + "ул. " + "слово ".repeat(60)
        YandexNavParser.parse("ru.yandex.yandexmaps", hostile, hostile, hostile)
        val t0 = System.nanoTime()
        repeat(20) { YandexNavParser.parse("ru.yandex.yandexmaps", hostile, hostile, hostile) }
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue("ReDoS guard exceeded 50ms: ${ms}ms", ms < 50.0)
    }

    // =========================================================================
    // 8. BUG-055: TripComputer(maxAccuracyMeters = 0f) falls back to 50f
    // =========================================================================

    @Test
    fun bug055_tripComputerZeroMaxAccuracyFallsBackTo50fAndStillRejectsZeroFixAccuracy() {
        val trip = TripComputer(maxAccuracyMeters = 0f)
        trip.onLocationFix(KEM_LAT, KEM_LON, 40.0, 8f, nowMs = 1_000L)
        val moved = trip.onLocationFix(shiftNorth(KEM_LAT, 100.0), KEM_LON, 40.0, 8f, nowMs = 11_000L)
        assertEquals("maxAccuracyMeters=0f must fall back to 50f", 0.100, moved.distanceKm, 0.005)
        // Accuracy <= 0f and > 50f still rejected
        val badZero = trip.onLocationFix(shiftNorth(KEM_LAT, 200.0), KEM_LON, 40.0, 0f, nowMs = 21_000L)
        assertEquals(moved.distanceKm, badZero.distanceKm, 1e-9)
        val badCoarse = trip.onLocationFix(shiftNorth(KEM_LAT, 200.0), KEM_LON, 40.0, 51f, nowMs = 22_000L)
        assertEquals(moved.distanceKm, badCoarse.distanceKm, 1e-9)
    }

    // =========================================================================
    // 9. PROTO-001: WebP VP8X RFC 9649 §2.5-2.7 strict sub-chunk validation
    // =========================================================================

    @Test
    fun proto001_tileValidationRejectsImagelessDuplicateMismatchAndTrailingJunkVp8x() {
        val vp8l = buildVp8lChunk(256, 256)
        val vp8lPad = vp8l + byteArrayOf(0)

        // 1. Imageless VP8X container (0 image chunks) rejected
        val imageless = buildRiffWebp(buildVp8xChunk(256, 256, flags = 0))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(imageless))

        // 2. Duplicate static VP8L image chunks rejected
        val duplicateStatic = buildRiffWebp(buildVp8xChunk(256, 256, flags = 0) + vp8lPad + vp8lPad)
        assertEquals(-1L, TileValidation.parseValidTileDimensions(duplicateStatic))

        // 3. Anim-flag mismatch: non-animated VP8X with ANMF, and animated VP8X with static VP8L -> both rejected
        val nonAnimWithAnmf = buildRiffWebp(buildVp8xChunk(256, 256, flags = 0) + buildAnmfChunk(256, 256, vp8l))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(nonAnimWithAnmf))
        val animWithStatic = buildRiffWebp(buildVp8xChunk(256, 256, flags = 0x02) + buildAnimChunk() + vp8lPad)
        assertEquals(-1L, TileValidation.parseValidTileDimensions(animWithStatic))

        // 4. Trailing unconsumed bytes inside RIFF rejected
        val trailingJunk = buildRiffWebp(buildVp8xChunk(256, 256, flags = 0) + vp8lPad + byteArrayOf(1, 2, 3, 4))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(trailingJunk))

        // 5. Compliant static VP8X and animated VP8X+ANIM+ANMF accepted
        val validStatic = buildRiffWebp(buildVp8xChunk(256, 256, flags = 0) + vp8lPad)
        assertTrue(TileValidation.parseValidTileDimensions(validStatic) >= 0L)
        val validAnim = buildRiffWebp(buildVp8xChunk(256, 256, flags = 0x02) + buildAnimChunk() + buildAnmfChunk(256, 256, vp8l))
        assertTrue(TileValidation.parseValidTileDimensions(validAnim) >= 0L)
    }

    // =========================================================================
    // 10. BUG-056: decodePolyline5 rejects over-cap truncation & corrupt trailing bytes
    // =========================================================================

    @Test
    fun bug056_decodePolyline5RejectsSilentTruncationAndCorruptTrailingBytes() {
        val fivePts = doubleArrayOf(
            55.35, 86.08,
            55.36, 86.09,
            55.37, 86.10,
            55.38, 86.11,
            55.39, 86.12
        )
        val encoded5 = encodePolyline5(fivePts)
        // Never silently return a mid-route truncated polyline missing destination endpoint
        assertEquals(0, RouteGeometryMath.decodePolyline5(encoded5, maxPoints = 3).size)

        // Corrupt trailing bytes after valid prefix must fail closed
        val valid3 = encodePolyline5(fivePts.copyOf(6))
        assertEquals(0, RouteGeometryMath.decodePolyline5(valid3 + "!!!", maxPoints = 3).size)

        // Exact cap or under cap still decodes completely with destination preserved
        val exact5 = RouteGeometryMath.decodePolyline5(encoded5, maxPoints = 5)
        assertEquals(10, exact5.size)
        assertEquals(55.39, exact5[8], 1e-5)
        assertEquals(86.12, exact5[9], 1e-5)
    }

    // =========================================================================
    // 11. BUG-057: Offline PNG validation allows 156 B & 2049 B while online rejects HTTP stubs
    // =========================================================================

    @Test
    fun bug057_tileValidationSeparatesHttpStubRejectionFromOfflinePngValidation() {
        val offline156 = buildValidW3cPng(256, 256, colorType = 3, bitDepth = 1, targetTotalBytes = 156)
        val offline2049 = buildValidW3cPng(256, 256, colorType = 3, bitDepth = 1, targetTotalBytes = 2049)
        assertEquals(156, offline156.size)
        assertEquals(2049, offline2049.size)

        // Offline MBTiles / disk-cache path (parseValidTileDimensions) accepts both 156 B and 2049 B genuine PNGs
        val dims156 = TileValidation.parseValidTileDimensions(offline156)
        assertTrue("Offline 156B valid PNG must decode", dims156 >= 0L)
        assertEquals(256, TileValidation.unpackWidth(dims156))

        val dims2049 = TileValidation.parseValidTileDimensions(offline2049)
        assertTrue("Offline 2049B valid PNG must NOT be blocked by HTTP stub size", dims2049 >= 0L)
        assertEquals(256, TileValidation.unpackWidth(dims2049))

        // BUG-100: Online HTTP downloader path (isValidPngTile) uses exact SHA-256 stub matching,
        // never falsely rejecting genuine 2049 B PNGs by byte length alone
        assertTrue("Online path must accept genuine 2049 B PNG (BUG-100 exact SHA-256 stub check)", TileValidation.isValidPngTile(offline2049))
        assertTrue("Online path accepts genuine 156 B uniform PNG", TileValidation.isValidPngTile(offline156))
    }

    // =========================================================================
    // 12. PROTO-002: Elm327SessionMachine 0105 LV RESET + ATRV/0105 partial-reset timeouts
    // =========================================================================

    @Test
    fun proto002_elm327Preserves10sKwpTimeoutOn0105LvResetAndAtrv0105PartialResetTimeouts() {
        // 1. Co-occurring LV RESET + 41 05 in handleCoolantFrame must NOT clear pendingKwpReacquireTimeout
        val m1 = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        completeElmInit(m1)
        acquireKwp(m1)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, m1.nextRequest().command)
        m1.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, m1.nextRequest().command)
        val ev = m1.onIncomingAscii("LV RESET\r\n41 05 7B\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertNull("Co-occurring LV RESET must reject coolant reading", ev.outcome.coolantTempC)
        // Drive through any re-init steps to reach next 0105
        var nextReq = m1.nextRequest()
        while (nextReq.command != Elm327Protocol.CMD_COOLANT_TEMP) {
            m1.onIncomingAscii(if (nextReq.command == Elm327Protocol.CMD_BATTERY_VOLTS) "14.1V\r>" else "OK\r>")
            nextReq = m1.nextRequest()
        }
        assertEquals("Next 0105 after LV RESET must arm 10s KWP timeout", Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, nextReq.timeoutMs)

        // 2. ATRV timeout with partial BUS INIT / LV RESET in rxBuffer arms 10s KWP timeout on next 0105
        val m2 = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        completeElmInit(m2)
        acquireKwp(m2)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, m2.nextRequest().command)
        m2.onIncomingAscii("LV RESET")
        assertNotNull(m2.onCommandTimeout(Elm327Protocol.CMD_BATTERY_VOLTS))
        var r2 = m2.nextRequest()
        while (r2.command != Elm327Protocol.CMD_COOLANT_TEMP) {
            m2.onIncomingAscii(if (r2.command == Elm327Protocol.CMD_BATTERY_VOLTS) "14.1V\r>" else "OK\r>")
            r2 = m2.nextRequest()
        }
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, r2.timeoutMs)

        // 3. 0105 timeout with partial BUS INIT in rxBuffer arms 10s KWP timeout on next 0105
        val m3 = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        completeElmInit(m3)
        acquireKwp(m3)
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, m3.nextRequest().command)
        m3.onIncomingAscii("14.1V\r>")
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, m3.nextRequest().command)
        m3.onIncomingAscii("BUS INIT: ...")
        assertNotNull(m3.onCommandTimeout(Elm327Protocol.CMD_COOLANT_TEMP))
        assertEquals(Elm327Protocol.CMD_BATTERY_VOLTS, m3.nextRequest().command)
        m3.onIncomingAscii("14.1V\r>")
        val r3 = m3.nextRequest()
        assertEquals(Elm327Protocol.CMD_COOLANT_TEMP, r3.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, r3.timeoutMs)
    }

    // =========================================================================
    // 13. BUG-058: hasPolledOnce NOT latched before isProtocolResetFrame abort
    // =========================================================================

    @Test
    fun bug058_interruptedFirstSlowPidProbeRetainsImmediateEligibilityAfterKwpReacquire() {
        val m = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        completeElmInit(m)
        acquireKwp(m)

        // Advance acquiredCycleIndex to 4 (non-modulo slot for DIST_SINCE_DTC: 4 % 8 != 3)
        repeat(4) {
            assertEquals("ATRV", m.nextRequest().command); m.onIncomingAscii("14.1V\r>")
            assertEquals("0105", m.nextRequest().command); m.onIncomingAscii("41 05 7B\r>")
            assertEquals("010C", m.nextRequest().command); m.onIncomingAscii("41 0C 0B B8\r>")
        }
        // Dynamically add DIST_SINCE_DTC: immediate first-probe triggers
        m.setDemandedPids(setOf(ObdPid.ENGINE_RPM, ObdPid.DIST_SINCE_DTC))
        assertEquals("ATRV", m.nextRequest().command); m.onIncomingAscii("14.1V\r>")
        assertEquals("0105", m.nextRequest().command); m.onIncomingAscii("41 05 7B\r>")
        assertEquals("010C", m.nextRequest().command); m.onIncomingAscii("41 0C 0B B8\r>")
        assertEquals(ObdPid.DIST_SINCE_DTC.command, m.nextRequest().command)
        // Interrupted by protocol reset frame (BUS INIT error)
        m.onIncomingAscii("BUS INIT: ...ERROR\r>")

        // Re-acquire KWP (ATRV -> 0105)
        assertEquals("ATRV", m.nextRequest().command); m.onIncomingAscii("14.1V\r>")
        assertEquals("0105", m.nextRequest().command); m.onIncomingAscii("41 05 7B\r>")

        // Cycle 0 after re-acquire: INTAKE_TEMP isn't demanded, so slot 0 is open -> DIST_SINCE_DTC MUST probe immediately!
        val cycleCmds = mutableListOf<String>()
        while (true) {
            val req = m.nextRequest()
            cycleCmds += req.command
            val reply = when (req.command) {
                "ATRV" -> "14.1V\r>"
                "0105" -> "41 05 7B\r>"
                "010C" -> "41 0C 0B B8\r>"
                else -> "41 31 01 00\r>"
            }
            val ev = m.onIncomingAscii(reply) as Elm327SessionMachine.IncomingEvent.Completed
            if (ev.outcome.nextDelayMs != Elm327SessionMachine.INTER_PID_DELAY_MS) break
        }
        assertTrue(
            "DIST_SINCE_DTC must remain immediately eligible after reset-interrupted first probe: $cycleCmds",
            ObdPid.DIST_SINCE_DTC.command in cycleCmds
        )
    }

    // =========================================================================
    // 14. PROTO-003: appendAndExtractFrame sliding-window preserves 512+1 / 511+2 splits
    // =========================================================================

    @Test
    fun proto003_appendAndExtractFramePreservesValidResponseAcrossExact512BleSplit() {
        val tail = "\r41 05 7B\r"
        // 512 + 1 split
        val buf512 = StringBuilder("X".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS - tail.length) + tail)
        assertEquals(Elm327Protocol.MAX_RX_BUFFER_CHARS, buf512.length)
        val frame512 = Elm327Protocol.appendAndExtractFrame(buf512, ">")
        assertNotNull("512+1 BLE chunk split must NOT wipe buffered frame", frame512)
        assertEquals(83, Elm327Protocol.parseCoolantTempC(frame512!!))
        assertTrue(buf512.length <= Elm327Protocol.MAX_RX_BUFFER_CHARS)

        // 511 + 2 split
        val prefix511 = "X".repeat(Elm327Protocol.MAX_RX_BUFFER_CHARS - 1 - (tail.length - 2)) + "\r41 05 7"
        val buf511 = StringBuilder(prefix511)
        assertEquals(511, buf511.length)
        val frame511 = Elm327Protocol.appendAndExtractFrame(buf511, "B>")
        assertNotNull("511+2 BLE chunk split must decode trailing response", frame511)
        assertEquals(83, Elm327Protocol.parseCoolantTempC(frame511!!))
        assertTrue(buf511.length <= Elm327Protocol.MAX_RX_BUFFER_CHARS)
    }

    // =========================================================================
    // 15. BUG-059: EmergencyAudioGuard tracks de-escalation under dismissedAlert
    // =========================================================================

    @Test
    fun bug059_emergencyAudioGuardTracksDeescalationUnderDismissedAndChimesOnReescalation() {
        val guard = EmergencyAudioGuard()
        assertEquals(EngineEmergencyAlert.OVERHEAT, guard.onAlertState(EngineEmergencyAlert.OVERHEAT, null))
        // De-escalates into a dismissed priority tier (BATTERY_LOW <= dismissed ALTERNATOR_LOW)
        assertNull(guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, EngineEmergencyAlert.ALTERNATOR_LOW))
        // Unchanged dismissed alert never re-chimes
        assertNull(guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, EngineEmergencyAlert.ALTERNATOR_LOW))
        // Re-escalating above dismissedAlert (VOLTAGE_HIGH > ALTERNATOR_LOW) MUST chime!
        assertEquals(
            EngineEmergencyAlert.VOLTAGE_HIGH,
            guard.onAlertState(EngineEmergencyAlert.VOLTAGE_HIGH, EngineEmergencyAlert.ALTERNATOR_LOW)
        )
    }

    // =========================================================================
    // 16. BUG-060: DriveLockGuard sanitizes NaN / negative / zero / inverted thresholds
    // =========================================================================

    @Test
    fun bug060_driveLockGuardSanitizesInvalidAndInvertedThresholds() {
        val nanRelease = DriveLockGuard(engageSpeedKmh = 10f, releaseSpeedKmh = Float.NaN)
        assertTrue(nanRelease.onSpeedSample(12f, hasFix = true, enabled = true))
        assertFalse("NaN releaseSpeedKmh must NOT permanently latch Drive-Lock at 0 km/h", nanRelease.onSpeedSample(0f, hasFix = true, enabled = true))

        val inverted = DriveLockGuard(engageSpeedKmh = 8f, releaseSpeedKmh = 15f)
        assertTrue("Inverted release > engage must clamp release <= engage", inverted.onSpeedSample(9f, hasFix = true, enabled = true))
        assertFalse(inverted.onSpeedSample(7.9f, hasFix = true, enabled = true))

        val negZero = DriveLockGuard(engageSpeedKmh = -5f, releaseSpeedKmh = 0f)
        assertFalse(negZero.onSpeedSample(9.9f, hasFix = true, enabled = true))
        assertTrue(negZero.onSpeedSample(10f, hasFix = true, enabled = true))
        assertTrue(negZero.onSpeedSample(5f, hasFix = true, enabled = true))
        assertFalse(negZero.onSpeedSample(4.9f, hasFix = true, enabled = true))
    }

    // =========================================================================
    // 17. BUG-061: FatigueRestTracker always caps snoozedUntilMonoMs <= now + safeSnoozeMs
    // =========================================================================

    @Test
    fun bug061_fatigueRestTrackerClampsSnoozeBeforeFirstSampleAndWithoutBackwardLastSample() {
        val tracker = FatigueRestTracker()
        // Snooze stamped with future/pre-reboot monotonic timestamp BEFORE first sample
        tracker.snooze(nowMonoMs = 1_000_000_000L)
        var t = 10_000L
        // First sample at t=10_000 must clamp snoozedUntilMonoMs <= 10_000 + 30 min
        tracker.onDrivingSample(speedKmh = 80, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
        repeat(120) {
            t += 60_000L
            tracker.onDrivingSample(speedKmh = 80, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
        }
        val state = tracker.onDrivingSample(speedKmh = 80, hasFix = true, nowMonoMs = t + 60_000L, thresholdMinutes = 120)
        assertTrue("Stale future snooze must be capped and NOT suppress 120m fatigue reminder forever", state.shouldRemind)
    }

    // =========================================================================
    // 18. ARCH-004: Elm327Protocol dead clear* cleanup & <= 800 LOC headroom
    // =========================================================================

    @Test
    fun arch004_elm327FrameOutcomeRemovesDeadClearGettersAndKeepsFileUnder800Loc() {
        val frameMethods = Elm327SessionMachine.FrameOutcome::class.java.declaredMethods.map { it.name }.toSet()
        for (dead in listOf("getClearCoolantTemp", "getClearRpm", "getClearIntakeTemp", "getClearMilStatus")) {
            assertFalse("Dead legacy property '$dead' must be removed from FrameOutcome", dead in frameMethods)
        }
        val candidates = listOf(
            File("src/main/java/tools/hulauncher/domain/Elm327Protocol.kt"),
            File("app/src/main/java/tools/hulauncher/domain/Elm327Protocol.kt")
        )
        val protoFile = candidates.firstOrNull { it.isFile }
        assertNotNull("Elm327Protocol.kt must exist", protoFile)
        val loc = protoFile!!.readLines().size
        assertTrue("Elm327Protocol.kt must stay <= 800 LOC (actual: $loc)", loc <= 800)
    }

    // =========================================================================
    // 19. PROTO-005: RFC 5870 ;crs= parameter validation in parseGeoUri
    // =========================================================================

    @Test
    fun proto005_parseGeoUriRejectsNonWgs84CrsAndPreservesWgs84AndUncertainty() {
        for (bad in listOf(
            "geo:55.354968,86.087314;crs=moon-2000",
            "geo:55.354968,86.087314;crs=gcj02",
            "geo:55.354968,86.087314;CRS=EPSG-3857",
            "geo:55.354968,86.087314;crs=mars-2000",
            "geo:55.354968,86.087314;crs=",
            "geo:55.354968,86.087314;crs"
        )) {
            assertNull("Non-WGS84/malformed crs must be rejected: $bad", YandexLinkParser.parseSharedText(bad))
        }
        for (ok in listOf(
            "geo:55.354968,86.087314",
            "geo:55.354968,86.087314,150.5",
            "geo:55.354968,86.087314;u=35",
            "geo:55.354968,86.087314;crs=wgs84",
            "geo:55.354968,86.087314;CRS=WGS84;u=10"
        )) {
            val target = YandexLinkParser.parseSharedText(ok)
            assertNotNull("Valid WGS84 geo URI must be accepted: $ok", target)
            assertEquals(KEM_LAT, target!!.destLat, 1e-6)
            assertEquals(KEM_LON, target.destLon, 1e-6)
        }
    }

    // =========================================================================
    // 20. PROTO-006: Android geo: URIs with unencoded spaces inside parenthesized labels
    // =========================================================================

    @Test
    fun proto006_geoUriRegexSupportsUnencodedSpacesInParenthesizedLabels() {
        val redSq = YandexLinkParser.parseSharedText("geo:0,0?q=55.7539,37.6208(Red Square)")
        assertNotNull("geo: with unencoded space in parens must parse", redSq)
        assertEquals(55.7539, redSq!!.destLat, 1e-4)
        assertEquals(37.6208, redSq.destLon, 1e-4)
        assertEquals("Red Square", redSq.label)

        val lapland = YandexLinkParser.parseSharedText("geo:55.354968,86.087314?q=55.354968,86.087314(ТЦ Лапландия)")
        assertNotNull(lapland)
        assertEquals(KEM_LAT, lapland!!.destLat, 1e-6)
        assertEquals("ТЦ Лапландия", lapland.label)

        val multiLine = YandexLinkParser.parseSharedText("Маршрут:\ngeo:0,0?q=55.354968,86.087314(Парк Ангелов)")
        assertNotNull(multiLine)
        assertEquals("Парк Ангелов", multiLine!!.label)
    }

    // =========================================================================
    // 21. PROTO-007: yandexmaps://build_route_on_map lat_to/lon_to + show_point_on_map
    // =========================================================================

    @Test
    fun proto007_yandexMapsBuildRouteLatToAndShowPointOnMapDeepLinks() {
        val mapsRoute = YandexLinkParser.parseSharedText(
            "yandexmaps://build_route_on_map?lat_from=$KEM_LAT&lon_from=$KEM_LON&lat_to=$NSK_LAT&lon_to=$NSK_LON&text=Work"
        )
        assertNotNull("yandexmaps://build_route_on_map with lat_to/lon_to must parse", mapsRoute)
        assertEquals(NSK_LAT, mapsRoute!!.destLat, 1e-6)
        assertEquals(NSK_LON, mapsRoute.destLon, 1e-6)
        assertEquals(KEM_LAT, mapsRoute.originLat!!, 1e-6)
        assertEquals(KEM_LON, mapsRoute.originLon!!, 1e-6)
        assertEquals("Work", mapsRoute.label)

        val naviPoint = YandexLinkParser.parseSharedText(
            "yandexnavi://show_point_on_map?lat=$KEM_LAT&lon=$KEM_LON&desc=Home"
        )
        assertNotNull("yandexnavi://show_point_on_map must parse", naviPoint)
        assertEquals(KEM_LAT, naviPoint!!.destLat, 1e-6)
        assertEquals(KEM_LON, naviPoint.destLon, 1e-6)
        assertEquals("Home", naviPoint.label)

        val mapsPoint = YandexLinkParser.parseSharedText(
            "yandexmaps://show_point_on_map?lat=$KEM_LAT&lon=$KEM_LON&desc=Garage"
        )
        assertNotNull("yandexmaps://show_point_on_map must parse", mapsPoint)
        assertEquals(KEM_LAT, mapsPoint!!.destLat, 1e-6)
        assertEquals(KEM_LON, mapsPoint.destLon, 1e-6)
        assertEquals("Garage", mapsPoint.label)
    }

    // =========================================================================
    // 22. PROTO-008: Unsolicited & mid-init LV RESET resets init + arms 10s KWP timeout
    // =========================================================================

    @Test
    fun proto008_elm327DetectsUnsolicitedAndMidInitLvResetReappliesAtInitAndBoundsRetries() {
        // 1. Unsolicited LV RESET during inter-command idle gap (awaitingCommand == null)
        val m1 = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        completeElmInit(m1)
        acquireKwp(m1)
        val idleReset = m1.onIncomingAscii("LV RESET\r\nELM327 v1.5\r\n>")
        assertFalse("Unsolicited LV RESET must reset isInitialized", m1.isInitialized)
        assertTrue("Unsolicited LV RESET must not be silently ignored", idleReset is Elm327SessionMachine.IncomingEvent.Completed)
        val reinitCmds = mutableListOf<String>()
        for (expected in listOf("ATE0", "ATL0", "ATS0", "ATH0", "AT FE", "ATSP0")) {
            val req = m1.nextRequest()
            reinitCmds += req.command
            assertEquals(expected, req.command)
            m1.onIncomingAscii("OK\r>")
        }
        assertTrue(m1.isInitialized)
        assertEquals("ATRV", m1.nextRequest().command)
        m1.onIncomingAscii("14.1V\r>")
        val kwpReq = m1.nextRequest()
        assertEquals("0105", kwpReq.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, kwpReq.timeoutMs)

        // 2. Mid-init LV RESET during ATH0 resets back to ATE0 instead of advancing to ATSP0
        val m2 = Elm327SessionMachine()
        for (cmd in listOf("ATZ", "ATE0", "ATL0", "ATS0")) {
            assertEquals(cmd, m2.nextRequest().command)
            m2.onIncomingAscii("OK\r>")
        }
        assertEquals("ATH0", m2.nextRequest().command)
        m2.onIncomingAscii("LV RESET\r\nELM327 v1.5\r\n>")
        assertFalse(m2.isInitialized)
        assertEquals("Mid-init LV RESET during ATH0 must restart AT config from ATE0", "ATE0", m2.nextRequest().command)

        // 3. Repeated LV RESET banners respect bounded retry/backoff without infinite fast-looping
        var backoffSeen = false
        repeat(5) {
            val ev = m2.onIncomingAscii("LV RESET\r\nELM327 v1.5\r\n>") as Elm327SessionMachine.IncomingEvent.Completed
            if (ev.outcome.nextDelayMs >= Elm327SessionMachine.INIT_RETRY_DELAY_MS) backoffSeen = true
            m2.nextRequest()
        }
        assertTrue("Repeated LV RESET must apply bounded retry backoff", backoffSeen)
    }

    // =========================================================================
    // 23. PROTO-010: SAE J1850 PWM ATH1 3-byte headers (41 6B <ECU>)
    // =========================================================================

    @Test
    fun proto010_elm327ParsesSaeJ1850PwmAth1HeadersSpacedAndCompactWithoutCollision() {
        assertEquals(83, Elm327Protocol.parseCoolantTempC("41 6B 10 41 05 7B 11"))
        assertEquals(83, Elm327Protocol.parseCoolantTempC("416B1041057B11"))
        assertEquals(750, Elm327Protocol.parseEngineRpm("41 6B 10 41 0C 0B B8 22"))
        val mil = Elm327Protocol.parseMilStatus("41 6B 10 41 01 82 07 65 04 33")
        assertNotNull(mil)
        assertTrue(mil!!.milOn)
        assertEquals(2, mil.dtcCount)
        // Headerless Mode 41 with PID 0x6B must not misparse as coolant/RPM
        assertNull(Elm327Protocol.parseCoolantTempC("41 6B 10"))
    }

    // =========================================================================
    // 24. PROTO-014: W3C PNG (colorType, bitDepth), IHDR CRC, >=1 IDAT, trailing IEND
    // =========================================================================

    @Test
    fun proto014_tileValidationEnforcesW3cPngBitDepthColorTypeIhdrCrcIdatAndIend() {
        // 501-byte corrupt PNG with bitDepth=0, bad CRC, no IDAT, no IEND must be REJECTED
        val corrupt501 = ByteArray(501)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(corrupt501, 0)
        byteArrayOf(0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52).copyInto(corrupt501, 8)
        corrupt501[18] = 1; corrupt501[22] = 1 // 256x256, bitDepth=0
        assertFalse("Corrupt bitDepth=0 no-IDAT/IEND PNG must fail isValidPngTile", TileValidation.isValidPngTile(corrupt501))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(corrupt501))

        // Valid RGB 8-bit PNG passes; corrupting IHDR CRC byte fails
        val validRgb = buildValidW3cPng(256, 256, colorType = 2, bitDepth = 8)
        assertTrue(TileValidation.isValidPngTile(validRgb))
        val badCrc = validRgb.copyOf().apply { this[32] = (this[32].toInt() xor 0xFF).toByte() }
        assertFalse("Corrupt IHDR CRC must be rejected", TileValidation.isValidPngTile(badCrc))

        // Invalid (colorType=2, bitDepth=4) rejected even with valid CRC/IDAT/IEND
        val badCombo = buildValidW3cPng(256, 256, colorType = 2, bitDepth = 4)
        assertFalse("Illegal W3C PNG (colorType=2, bitDepth=4) must be rejected", TileValidation.isValidPngTile(badCombo))

        // Truncated before IEND rejected
        val missingIend = validRgb.copyOf(validRgb.size - 12)
        assertFalse("PNG missing trailing IEND must be rejected", TileValidation.isValidPngTile(missingIend))
    }

    // =========================================================================
    // 25. PROTO-015: WebP VP8 show_frame==1, odd-chunk 0x00 pad, & all 1,072 siberia_base tiles
    // =========================================================================

    @Test
    fun proto015_tileValidationEnforcesVp8ShowFrameOddPaddingAndPassesAll1072SiberiaTiles() {
        // VP8 with show_frame == 0 (bit 4 == 0) rejected
        val vp8ShowZero = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(vp8ShowZero, 0)
        putLe32(vp8ShowZero, 4, 22)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(vp8ShowZero, 8)
        "VP8 ".toByteArray(Charsets.US_ASCII).copyInto(vp8ShowZero, 12)
        putLe32(vp8ShowZero, 16, 10)
        vp8ShowZero[20] = 0x00 // keyframe=0, show_frame=0!
        vp8ShowZero[23] = 0x9D.toByte(); vp8ShowZero[24] = 0x01; vp8ShowZero[25] = 0x2A
        putLe16(vp8ShowZero, 26, 256); putLe16(vp8ShowZero, 28, 256)
        assertEquals("VP8 show_frame=0 must be rejected", -1L, TileValidation.parseValidTileDimensions(vp8ShowZero))

        // Odd VP8L chunk with missing padding byte or non-zero padding byte rejected
        val oddVp8lMissingPad = buildRiffWebp(buildVp8lChunk(256, 256))
        assertEquals("Odd VP8L missing RIFF 0x00 pad byte must be rejected", -1L, TileValidation.parseValidTileDimensions(oddVp8lMissingPad))
        val oddVp8lNonZeroPad = buildRiffWebp(buildVp8lChunk(256, 256) + byteArrayOf(0x01))
        assertEquals("Odd VP8L non-zero pad byte must be rejected", -1L, TileValidation.parseValidTileDimensions(oddVp8lNonZeroPad))
        val oddVp8lValidPad = buildRiffWebp(buildVp8lChunk(256, 256) + byteArrayOf(0x00))
        assertTrue("Odd VP8L with 0x00 pad byte must pass", TileValidation.parseValidTileDimensions(oddVp8lValidPad) >= 0L)

        // All 1,072 real WebP tiles in siberia_base.mbtiles MUST pass!
        val mbtiles = listOf(
            File("src/main/assets/map/siberia_base.mbtiles"),
            File("app/src/main/assets/map/siberia_base.mbtiles")
        ).firstOrNull { it.isFile }
        assertNotNull("siberia_base.mbtiles must exist", mbtiles)
        var count = 0
        DriverManager.getConnection("jdbc:sqlite:${mbtiles!!.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT tile_data FROM tiles").use { rs ->
                    while (rs.next()) {
                        val blob = rs.getBytes(1)
                        val dims = TileValidation.parseValidTileDimensions(blob)
                        assertTrue("Real tile #$count failed strict WebP validation", dims >= 0L)
                        assertEquals(256, TileValidation.unpackWidth(dims))
                        assertEquals(256, TileValidation.unpackHeight(dims))
                        count++
                    }
                }
            }
        }
        assertEquals(1_072, count)
    }

    // =========================================================================
    // 26. PROTO-016: MIN_VALID_PNG_BYTES = 67 accepts valid 103 B uniform 256x256 PNG
    // =========================================================================

    @Test
    fun proto016_validCompactUniform256x256PngUnder500BytesPassesTileValidation() {
        val compactPng = buildValidW3cPng(256, 256, colorType = 3, bitDepth = 1)
        assertTrue("Generated solid 256x256 PNG should be 67..200 B, was ${compactPng.size} B", compactPng.size in 67..200)
        assertTrue("Valid ${compactPng.size} B uniform PNG must pass isValidPngTile", TileValidation.isValidPngTile(compactPng))
        val dims = TileValidation.parseValidTileDimensions(compactPng)
        assertEquals(256, TileValidation.unpackWidth(dims))
        assertEquals(256, TileValidation.unpackHeight(dims))

        // Under 67 B still rejected
        assertFalse(TileValidation.isValidPngTile(compactPng.copyOf(66)))
    }

    // =========================================================================
    // 27. MATH-003: Post-multipath-spike 300s / 3 km tunnel drive arriving stopped credits full distance
    // =========================================================================

    @Test
    fun math003_tripComputerCredits3kmTunnelDriveArrivingStoppedAfterSingleSpike() {
        val trip = TripComputer()
        trip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 1_000L)
        // Single multipath spike at t=2s (+5 km)
        trip.onLocationFix(shiftNorth(KEM_LAT, 5_000.0), KEM_LON, speedKmh = 36.0, accuracyMeters = 5f, nowMs = 2_000L)
        // 300s later, car emerges from tunnel 3 km north and arrives stopped (speed = 0.0)
        val afterTunnel = trip.onLocationFix(shiftNorth(KEM_LAT, 3_000.0), KEM_LON, speedKmh = 0.0, accuracyMeters = 8f, nowMs = 302_000L)
        assertEquals("Full ~3.0 km legitimate distance must be credited", 3.0, afterTunnel.distanceKm, 0.08)
    }

    // =========================================================================
    // 28. MATH-004: FatigueRestTracker preserves sleep/parked gap on moving->stopped transition
    // =========================================================================

    @Test
    fun math004_fatigueRestTrackerPreservesSleepGapOnMovingToStoppedTransition() {
        val tracker = FatigueRestTracker()
        var t = 1_000L
        // 115 minutes continuous driving
        repeat(116) {
            tracker.onDrivingSample(speedKmh = 80, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
            if (it < 115) t += 60_000L
        }
        // 14 min sleep/parked gap followed by 2 min parked (16 min total >= 15 min stopResetMs)
        t += 14L * 60_000L
        val after14mGap = tracker.onDrivingSample(speedKmh = 0, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
        assertTrue("At 14 min rest (<15m), driving time not yet reset", after14mGap.continuousDrivingMs > 0L)
        t += 2L * 60_000L
        val after16mTotal = tracker.onDrivingSample(speedKmh = 0, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
        assertEquals("Combined 14m gap + 2m parked >= 15m must reset continuousDrivingMs to 0", 0L, after16mTotal.continuousDrivingMs)
        assertFalse(after16mTotal.shouldRemind)
    }

    // =========================================================================
    // 29. MATH-005: TripComputer rejects coarse GPS fix before latching hasStarted
    // =========================================================================

    @Test
    fun math005_tripComputerDoesNotStartTimerOnRejectedCoarseOrInvalidAccuracyFix() {
        val trip = TripComputer()
        val s1 = trip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 20.0, accuracyMeters = 99f, nowMs = 1_000L)
        assertFalse("Rejected coarse fix (99m) must leave hasStarted=false", trip.hasStarted)
        assertEquals(0L, s1.elapsedMs)
        assertEquals(0L, trip.snapshot(61_000L).elapsedMs)

        // Valid-accuracy first fix starts normally
        trip.onLocationFix(KEM_LAT, KEM_LON, speedKmh = 20.0, accuracyMeters = 8f, nowMs = 62_000L)
        assertTrue(trip.hasStarted)
        assertEquals(5_000L, trip.snapshot(67_000L).elapsedMs)
    }

    // =========================================================================
    // 30. MATH-006: MapFrustumCuller NaN sanitization, horizon clamp, camZ=0 tilt, bowtie SAT
    // =========================================================================

    @Test
    fun math006_mapFrustumCullerSanitizesNanBoundsHorizonHonorsCamZ0TiltAndRejectsBowtieFalsePositive() {
        // 1. Non-finite tiltDeg sanitized (no NaN propagation)
        val nanTilt = MapFrustumCuller.projectScreenCornersToMapPlane(640f, 480f, 320f, 240f, Float.NaN, 0f)
        assertTrue("Non-finite tiltDeg must produce finite coords", nanTilt.all { it.isFinite() })

        // 2. Horizon-crossing tilt bounded without ~1e6 blow-up
        val horizon = MapFrustumCuller.projectScreenCornersToMapPlane(1024f, 600f, 512f, 500f, 88f, 0f)
        assertTrue("Horizon-crossing projection must stay finite and bounded (< 50_000 px)", horizon.all { it.isFinite() && abs(it) < 50_000f })

        // 3. cameraLocationZ == 0 honors cos(tilt) rather than dropping tilt completely
        val camZ0Flat = MapFrustumCuller.projectScreenCornersToMapPlane(400f, 300f, 200f, 150f, 0f, 0f, cameraLocationZ = 0f)
        val camZ0Tilted = MapFrustumCuller.projectScreenCornersToMapPlane(400f, 300f, 200f, 150f, 45f, 0f, cameraLocationZ = 0f)
        assertTrue("camZ=0 at 45° tilt must stretch Y by 1/cos(45°)", abs(camZ0Tilted[1] - 150f) > abs(camZ0Flat[1] - 150f) * 1.3f)

        // 4. Bowtie quad must NOT false-positive on empty top notch, while intersecting actual wing
        val bowtie = floatArrayOf(0f, 0f, 100f, 100f, 100f, 0f, 0f, 100f)
        assertFalse("Bowtie empty top notch must NOT false-positive", MapFrustumCuller.tileIntersectsQuad(40f, 0f, 60f, 10f, bowtie))
        assertTrue("Tile inside bowtie wing must intersect", MapFrustumCuller.tileIntersectsQuad(5f, 45f, 15f, 55f, bowtie))
    }

    // =========================================================================
    // 31. MATH-007: NoaaSolarCalculator leap-day 366, pole clamp, Arctic precision, resolve utcHours
    // =========================================================================

    @Test
    fun math007_noaaSolarHandlesLeapDay366NoPoleOscillationAndResolveValidatesUtcHours() {
        val zDay1 = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, dayOfYear = 1, utcHours = 6.25)
        val zDay366 = NoaaSolarCalculator.solarZenithDegrees(KEM_LAT, KEM_LON, dayOfYear = 366, utcHours = 6.25)
        assertNotEquals("Leap day 366 must NOT alias identically onto day 1", zDay1, zDay366, 1e-6)

        // North Pole at fixed instant has zero longitude-driven oscillation (90.0 not clamped to 89.9)
        val poleLon0 = NoaaSolarCalculator.solarZenithDegrees(90.0, 0.0, dayOfYear = 172, utcHours = 0.0)
        val poleLon180 = NoaaSolarCalculator.solarZenithDegrees(90.0, 180.0, dayOfYear = 172, utcHours = 0.0)
        assertEquals("North Pole zenith must not oscillate with longitude", poleLon0, poleLon180, 1e-6)

        // Out-of-range utcHours in DayNightController.resolve must fall back to CLOCK
        val negUtc = DayNightController.resolve(ThemeOverrideMode.AUTO, false, KEM_LAT, KEM_LON, 172, -10.0, localHourOfDay = 12)
        assertEquals(ThemeSource.CLOCK, negUtc.source)
        val overUtc = DayNightController.resolve(ThemeOverrideMode.AUTO, false, KEM_LAT, KEM_LON, 172, 25.0, localHourOfDay = 22)
        assertEquals(ThemeSource.CLOCK, overUtc.source)
        assertTrue(overUtc.isNight)
    }

    // =========================================================================
    // 32. MATH-008: TileCoordMath overflow-safe haversine, y < 2^z, WGS-84 geodesic helper
    // =========================================================================

    @Test
    fun math008_tileCoordMathOverflowHaversineStrictTileYAndWgs84GeodesicPrecision() {
        // 1. Overflow finite longitude delta must NEVER return NaN
        val ovf = TileCoordMath.haversineMeters(0.0, -1e308, 0.0, 1e308)
        assertTrue("haversineMeters on finite overflow longitudes must be finite, got $ovf", ovf.isFinite() && ovf >= 0.0)

        // 2. South Mercator edge tile y must stay strictly < 2^z
        val out = DoubleArray(2)
        TileCoordMath.latLonToTileInto(-85.05112878, -180.0, 4.0, out)
        assertTrue("Tile y (${out[1]}) must be strictly < 2^4 (16.0)", out[1] < 16.0)

        // 3. WGS-84 ellipsoidal geodesic helper matches Vincenty (~204,426.1 m) for Kemerovo->Novosibirsk
        val wgsMethod = TileCoordMath::class.java.declaredMethods.firstOrNull {
            it.name == "geodesicMetersWgs84" && it.parameterCount == 4
        }
        assertNotNull("TileCoordMath must expose WGS-84 geodesicMetersWgs84 helper", wgsMethod)
        val wgsMeters = wgsMethod!!.invoke(TileCoordMath, KEM_LAT, KEM_LON, NSK_LAT, NSK_LON) as Double
        assertEquals("Kemerovo->Novosibirsk WGS-84 geodesic must match Vincenty 204,426.1m within 20m", 204_426.116, wgsMeters, 20.0)
    }

    // =========================================================================
    // 33. UX-011: V-LINK / ELM 327 / KW90 normalization, ObdDiagReason & Play-verified scanner allowlist
    // =========================================================================

    @Test
    fun ux011_elm327NormalizesHyphensSpacesAddsKw90TypedDiagReasonAndVerifiedScannerAllowlist() {
        assertEquals("V-LINK", Elm327Protocol.matchObdDeviceName("V-LINK"))
        assertEquals("ELM 327", Elm327Protocol.matchObdDeviceName("ELM 327"))
        assertEquals("KW902", Elm327Protocol.matchObdDeviceName("KW902"))
        assertEquals("KW903 BLE", Elm327Protocol.matchObdDeviceName("KW903 BLE"))
        assertNull(Elm327Protocol.matchObdDeviceName("Samsung Galaxy Buds"))

        // Typed ObdDiagReason enum in domain/
        val reasonCls = runCatching { Class.forName("tools.hulauncher.domain.ObdDiagReason") }.getOrNull()
        assertNotNull("ObdDiagReason enum must exist in tools.hulauncher.domain", reasonCls)
        val names = reasonCls!!.enumConstants!!.map { (it as Enum<*>).name }.toSet()
        assertTrue("ObdDiagReason must distinguish CLASSIC_ONLY_ADAPTER", "CLASSIC_ONLY_ADAPTER" in names)
        assertTrue("ObdDiagReason must include NO_PERMISSION", "NO_PERMISSION" in names)
        assertTrue("ObdDiagReason must include NO_BONDED_ADAPTER", "NO_BONDED_ADAPTER" in names)

        // Play-verified scanner yield allowlist (includes torquefree & obdcardoctor, excludes 404 IDs)
        val allowlistGetter = Elm327Protocol::class.java.declaredMethods.firstOrNull {
            it.name == "getVERIFIED_SCANNER_YIELD_PACKAGES"
        }
        assertNotNull("Elm327Protocol must expose VERIFIED_SCANNER_YIELD_PACKAGES", allowlistGetter)
        @Suppress("UNCHECKED_CAST")
        val pkgs = allowlistGetter!!.invoke(Elm327Protocol) as Set<String>
        assertTrue("org.prowl.torquefree" in pkgs)
        assertTrue("com.pnn.obdcardoctor" in pkgs)
        assertFalse("404 package com.scantool.obdlink must NOT be in allowlist", "com.scantool.obdlink" in pkgs)
        assertFalse("404 package ru.spb.OpenDiag must NOT be in allowlist", "ru.spb.OpenDiag" in pkgs)
    }

    // =========================================================================
    // 34. FEAT-002: Dual Trip A/B domain engine, 4h auto-reset boundary & persistence helpers
    // =========================================================================

    @Test
    fun feat002_dualTripComputerAutoResetsTripAAt4hPreservesTripBAndRoundTripsPersistence() {
        val dualCls = runCatching { Class.forName("tools.hulauncher.domain.DualTripComputer") }.getOrNull()
        val persistedCls = runCatching { Class.forName("tools.hulauncher.domain.PersistedTripState") }.getOrNull()
        val legEnumCls = runCatching { Class.forName("tools.hulauncher.domain.TripLegId") }.getOrNull()
        assertNotNull("DualTripComputer must exist in tools.hulauncher.domain", dualCls)
        assertNotNull("PersistedTripState must exist in tools.hulauncher.domain", persistedCls)
        assertNotNull("TripLegId must exist in tools.hulauncher.domain", legEnumCls)

        val dual = dualCls!!.getDeclaredConstructor().newInstance()
        val onFix = dualCls.methods.first { it.name == "onLocationFix" && it.parameterCount == 6 }
        val snapFn = dualCls.methods.first { it.name == "snapshot" && it.parameterCount == 1 }
        val exportFn = dualCls.methods.first { it.name == "exportPersisted" && it.parameterCount == 2 }
        val restoreFn = dualCls.methods.first { it.name == "restore" && it.parameterCount == 5 }
        val resetLegFn = dualCls.methods.first { it.name == "resetLeg" && it.parameterCount == 2 }

        val tripAEnum = legEnumCls!!.enumConstants!!.first { (it as Enum<*>).name == "TRIP_A" }
        val tripBEnum = legEnumCls.enumConstants!!.first { (it as Enum<*>).name == "TRIP_B" }

        val baseEpoch = 1_700_000_000_000L
        onFix.invoke(dual, KEM_LAT, KEM_LON, 54.0, 5f, 1_000L, baseEpoch)
        onFix.invoke(dual, shiftNorth(KEM_LAT, 500.0), KEM_LON, 54.0, 5f, 31_000L, baseEpoch + 30_000L)

        @Suppress("UNCHECKED_CAST")
        val exported = exportFn.invoke(dual, 31_000L, baseEpoch + 30_000L) as Pair<Any, Any>
        val companionField = persistedCls!!.getDeclaredField("Companion").get(null)
        val encodeFn = companionField.javaClass.methods.first { it.name == "encode" }
        val decodeFn = companionField.javaClass.methods.first { it.name == "decode" }

        val encA = encodeFn.invoke(companionField, exported.first) as String
        val encB = encodeFn.invoke(companionField, exported.second) as String
        val decA = decodeFn.invoke(companionField, encA)!!
        val decB = decodeFn.invoke(companionField, encB)!!

        // Gap = 3h 59m 59s (< 4h) -> BOTH Trip A and Trip B survive restore
        val restoredShortGap = dualCls.getDeclaredConstructor().newInstance()
        val almost4hEpoch = baseEpoch + 30_000L + (4L * 3_600_000L - 1_000L)
        restoreFn.invoke(restoredShortGap, decA, decB, 100_000L, almost4hEpoch, tripAEnum)
        val snapShort = snapFn.invoke(restoredShortGap, 100_000L)!!
        val tripAShort = snapShort.javaClass.getMethod("getTripA").invoke(snapShort) as tools.hulauncher.domain.TripSnapshot
        val tripBShort = snapShort.javaClass.getMethod("getTripB").invoke(snapShort) as tools.hulauncher.domain.TripSnapshot
        assertEquals(0.500, tripAShort.distanceKm, 0.01)
        assertEquals(0.500, tripBShort.distanceKm, 0.01)

        // Gap = exact 4h 00m 00s -> Trip A auto-resets to 0.0 km while Trip B stays 0.500 km!
        val restored4h = dualCls.getDeclaredConstructor().newInstance()
        val exact4hEpoch = baseEpoch + 30_000L + (4L * 3_600_000L)
        restoreFn.invoke(restored4h, decA, decB, 200_000L, exact4hEpoch, tripAEnum)
        val snap4h = snapFn.invoke(restored4h, 200_000L)!!
        val tripA4h = snap4h.javaClass.getMethod("getTripA").invoke(snap4h) as tools.hulauncher.domain.TripSnapshot
        val tripB4h = snap4h.javaClass.getMethod("getTripB").invoke(snap4h) as tools.hulauncher.domain.TripSnapshot
        assertEquals("Trip A must auto-reset at >=4h parked gap", 0.0, tripA4h.distanceKm, 1e-9)
        assertEquals("Trip B must survive >=4h parked gap (manual reset only)", 0.500, tripB4h.distanceKm, 0.01)

        // Explicit manual reset of Trip B clears Trip B independently
        resetLegFn.invoke(restored4h, tripBEnum, 205_000L)
        val snapAfterResetB = snapFn.invoke(restored4h, 205_000L)!!
        val tripBAfter = snapAfterResetB.javaClass.getMethod("getTripB").invoke(snapAfterResetB) as tools.hulauncher.domain.TripSnapshot
        assertEquals(0.0, tripBAfter.distanceKm, 1e-9)
    }
}
