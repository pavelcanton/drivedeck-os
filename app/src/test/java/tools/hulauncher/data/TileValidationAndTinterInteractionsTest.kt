package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.TileValidation
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure JVM interaction suite covering [TileValidation] PNG/WebP header & tile verification
 * and [NightTileTinter] pixel LUT math + thread-safe scratch buffer pooling.
 */
class TileValidationAndTinterInteractionsTest {

    // -------------------------------------------------------------------------
    // Binary header builders
    // -------------------------------------------------------------------------

    private fun buildPng(width: Int, height: Int, totalBytes: Int = 600): ByteArray {
        val out = ByteArray(maxOf(totalBytes, 24))
        val magic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdr = byteArrayOf(0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52)
        System.arraycopy(magic, 0, out, 0, magic.size)
        System.arraycopy(ihdr, 0, out, 8, ihdr.size)
        putBe32(out, 16, width)
        putBe32(out, 20, height)
        if (out.size >= 29) {
            out[24] = 8; out[25] = 6; out[26] = 0; out[27] = 0; out[28] = 0
        }
        if (out.size >= 33) {
            val ihdrCrc = java.util.zip.CRC32().apply { update(out, 12, 17) }.value.toInt()
            putBe32(out, 29, ihdrCrc)
        }
        if (out.size >= 57) {
            val idatLen = out.size - 57
            putBe32(out, 33, idatLen)
            out[37] = 'I'.code.toByte(); out[38] = 'D'.code.toByte(); out[39] = 'A'.code.toByte(); out[40] = 'T'.code.toByte()
            val idatCrc = java.util.zip.CRC32().apply { update(out, 37, 4 + idatLen) }.value.toInt()
            putBe32(out, 41 + idatLen, idatCrc)
            val iendOff = out.size - 12
            putBe32(out, iendOff, 0)
            out[iendOff + 4] = 'I'.code.toByte(); out[iendOff + 5] = 'E'.code.toByte(); out[iendOff + 6] = 'N'.code.toByte(); out[iendOff + 7] = 'D'.code.toByte()
            putBe32(out, iendOff + 8, 0xAE426082.toInt())
        }
        return out
    }

    private fun buildVp8Lossy(width: Int, height: Int, totalBytes: Int = 64): ByteArray {
        val size = maxOf(totalBytes, 32)
        val out = ByteArray(size)
        val rawChunk = size - 20
        val pad = rawChunk and 1
        writeRiffWebpHeader(out, size - 8, "VP8 ", rawChunk - pad)
        out[20] = 0x30 // keyframe bit 0 == 0, show_frame bit 4 == 1, first_part_size == 1 (RFC 6386)
        out[23] = 0x9D.toByte()
        out[24] = 0x01
        out[25] = 0x2A
        putLe16(out, 26, width)
        putLe16(out, 28, height)
        return out
    }

    private fun buildVp8lLossless(width: Int, height: Int, totalBytes: Int = 26): ByteArray {
        val size = maxOf(totalBytes, 26)
        val out = ByteArray(size)
        val rawChunk = size - 20
        val pad = rawChunk and 1
        writeRiffWebpHeader(out, size - 8, "VP8L", rawChunk - pad)
        out[20] = 0x2F
        val bits = ((width - 1) and 0x3FFF) or (((height - 1) and 0x3FFF) shl 14)
        putLe32(out, 21, bits)
        return out
    }

    private fun buildVp8xExtended(width: Int, height: Int, totalBytes: Int = 46): ByteArray {
        val size = maxOf(totalBytes, 46)
        val out = ByteArray(size)
        writeRiffWebpHeader(out, size - 8, "VP8X", 10)
        putLe24(out, 24, width - 1)
        putLe24(out, 27, height - 1)
        // Embed RFC 9649 VP8L image bitstream sub-chunk matching canvas dimensions
        val rawSub = size - 38
        val pad = rawSub and 1
        out[30] = 'V'.code.toByte(); out[31] = 'P'.code.toByte(); out[32] = '8'.code.toByte(); out[33] = 'L'.code.toByte()
        putLe32(out, 34, rawSub - pad)
        out[38] = 0x2F
        val bits = ((width - 1) and 0x3FFF) or (((height - 1) and 0x3FFF) shl 14)
        putLe32(out, 39, bits)
        return out
    }

    private fun writeRiffWebpHeader(out: ByteArray, riffSize: Int, fourCc: String, chunkSize: Int) {
        out[0] = 'R'.code.toByte(); out[1] = 'I'.code.toByte(); out[2] = 'F'.code.toByte(); out[3] = 'F'.code.toByte()
        putLe32(out, 4, riffSize)
        out[8] = 'W'.code.toByte(); out[9] = 'E'.code.toByte(); out[10] = 'B'.code.toByte(); out[11] = 'P'.code.toByte()
        for (i in 0..3) out[12 + i] = fourCc[i].code.toByte()
        putLe32(out, 16, chunkSize)
    }

    private fun putBe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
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

    // -------------------------------------------------------------------------
    // 1. PNG validation (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun pngValidation_acceptsValid256x256PngAndUnpacksExactDimensions() {
        val png = buildPng(256, 256, 600)
        val dims = TileValidation.parsePngDimensions(png)
        assertTrue(dims >= 0L)
        assertEquals(256, TileValidation.unpackWidth(dims))
        assertEquals(256, TileValidation.unpackHeight(dims))
        assertEquals(dims, TileValidation.parseValidPngTileDimensions(png))
        assertTrue(TileValidation.hasValidPngDimensions(png))
        assertTrue(TileValidation.isValidPngTile(png))
    }

    @Test
    fun pngValidation_enforcesExactByteSizeDimensionAndThrottleStubBoundaries() {
        // Min/max byte size boundaries (66 rejected, 67 accepted, 1MiB accepted, 1MiB+1 rejected)
        assertFalse(TileValidation.isValidPngTile(buildPng(256, 256, TileValidation.MIN_VALID_PNG_BYTES - 1)))
        assertTrue(TileValidation.isValidPngTile(buildPng(256, 256, TileValidation.MIN_VALID_PNG_BYTES)))
        assertTrue(TileValidation.isValidPngTile(buildPng(256, 256, 501)))
        assertTrue(TileValidation.isValidPngTile(buildPng(256, 256, TileValidation.MAX_PNG_BYTES)))
        assertFalse(TileValidation.isValidPngTile(buildPng(256, 256, TileValidation.MAX_PNG_BYTES + 1)))

        // BUG-100: Genuine PNGs of legacy OSM stub byte lengths pass online & offline; exact SHA-256 stubs are rejected
        for (stub in listOf(2049, 6725, 6987)) {
            assertTrue("Genuine PNG of size $stub must pass online (BUG-100)", TileValidation.isValidPngTile(buildPng(256, 256, stub)))
            assertTrue("Size ${stub - 1} must pass", TileValidation.isValidPngTile(buildPng(256, 256, stub - 1)))
            assertTrue("Size ${stub + 1} must pass", TileValidation.isValidPngTile(buildPng(256, 256, stub + 1)))
        }

        // Exact 1..1024 dimension bounds
        assertTrue(TileValidation.isValidPngTile(buildPng(1, 1, 512)))
        assertTrue(TileValidation.isValidPngTile(buildPng(1024, 1024, 512)))
        assertFalse(TileValidation.isValidPngTile(buildPng(1025, 256, 512)))
        assertFalse(TileValidation.isValidPngTile(buildPng(256, 1025, 512)))
    }

    @Test
    fun pngValidation_rejectsNullTruncatedBadMagicCorruptIhdrZeroAndOomBombs() {
        assertEquals(-1L, TileValidation.parsePngDimensions(null))
        assertEquals(-1L, TileValidation.parseValidPngTileDimensions(null))
        assertEquals(-1L, TileValidation.parsePngDimensions(buildPng(256, 256, 24).copyOf(23)))

        val badMagic = buildPng(256, 256, 600).apply { this[0] = 0x00 }
        assertFalse(TileValidation.hasValidPngDimensions(badMagic))

        val badIhdrLen = buildPng(256, 256, 600).apply { this[11] = 0x0C }
        assertFalse(TileValidation.hasValidPngDimensions(badIhdrLen))

        val badIhdrType = buildPng(256, 256, 600).apply { this[12] = 'X'.code.toByte() }
        assertFalse(TileValidation.hasValidPngDimensions(badIhdrType))

        assertFalse(TileValidation.hasValidPngDimensions(buildPng(0, 256, 600)))
        assertFalse(TileValidation.hasValidPngDimensions(buildPng(256, 0, 600)))
        assertFalse(TileValidation.hasValidPngDimensions(buildPng(65536, 65536, 600)))
        assertFalse(TileValidation.hasValidPngDimensions(buildPng(-1, 256, 600)))
    }

    @Test
    fun pngValidation_supportsCustomMaxDimOverrideAcrossHeaderVsFullTileChecks() {
        val headerOnly512 = buildPng(512, 512, 24)
        assertTrue(TileValidation.hasValidPngDimensions(headerOnly512, maxDim = 512))
        assertFalse(TileValidation.hasValidPngDimensions(headerOnly512, maxDim = 256))
        // 24-byte header passes header check but fails full tile check (< 501 B)
        assertFalse(TileValidation.isValidPngTile(headerOnly512))

        val full512 = buildPng(512, 512, 600)
        assertTrue(TileValidation.isValidPngTile(full512))
        assertEquals(-1L, TileValidation.parsePngDimensions(full512, maxDim = 511))
    }

    @Test
    fun pngValidation_unpackRoundTripIsLosslessAndPureAcrossRepeatedCalls() {
        val pairs = listOf(1 to 1024, 1024 to 1, 512 to 256, 777 to 333, 256 to 256)
        for ((w, h) in pairs) {
            val png = buildPng(w, h, 550)
            repeat(3) {
                val packed = TileValidation.parseValidPngTileDimensions(png)
                assertEquals(w, TileValidation.unpackWidth(packed))
                assertEquals(h, TileValidation.unpackHeight(packed))
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. WebP validation & unified dispatch (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun webpValidation_acceptsValidVp8LossyVp8lLosslessAndVp8xExtendedTiles() {
        val samples = listOf(
            buildVp8Lossy(256, 256, 64),
            buildVp8lLossless(256, 256, 40),
            buildVp8xExtended(256, 256, 48)
        )
        for (sample in samples) {
            val packed = TileValidation.parseWebpDimensions(sample)
            assertTrue(packed >= 0L)
            assertEquals(256, TileValidation.unpackWidth(packed))
            assertEquals(256, TileValidation.unpackHeight(packed))
            assertEquals(packed, TileValidation.parseValidWebpTileDimensions(sample))
            assertTrue(TileValidation.hasValidWebpDimensions(sample))
            assertTrue(TileValidation.isValidWebpTile(sample))
        }
    }

    @Test
    fun webpValidation_enforcesExactRiffChunkSizeMin25BytesAndMax512DimBoundaries() {
        // Exact 26-byte padded odd-chunk VP8L accepted, 24-byte rejected (RFC 9649 odd-chunk 0x00 pad)
        val minVp8l = buildVp8lLossless(1, 1, 26)
        assertTrue(TileValidation.isValidWebpTile(minVp8l))
        assertFalse(TileValidation.isValidWebpTile(minVp8l.copyOf(24)))

        // RIFF size exact match passes; RIFF size claiming 1 byte past buffer fails
        val overRiff = buildVp8lLossless(256, 256, 32).apply { putLe32(this, 4, 25) }
        assertFalse(TileValidation.hasValidWebpDimensions(overRiff))

        // RIFF size < 12 fails
        val underRiff = buildVp8lLossless(256, 256, 32).apply { putLe32(this, 4, 11) }
        assertFalse(TileValidation.hasValidWebpDimensions(underRiff))

        // VP8X requires chunkSize == 10 strictly
        val badVp8xChunk = buildVp8xExtended(256, 256, 40).apply { putLe32(this, 16, 11) }
        assertFalse(TileValidation.hasValidWebpDimensions(badVp8xChunk))

        // Max WebP dim 512 passes, 513 rejected by tile validator, allowed by custom maxDim=1024
        assertTrue(TileValidation.isValidWebpTile(buildVp8xExtended(512, 512, 32)))
        val bigWebp = buildVp8xExtended(513, 256, 32)
        assertFalse(TileValidation.isValidWebpTile(bigWebp))
        assertTrue(TileValidation.hasValidWebpDimensions(bigWebp, maxDim = 1024))
    }

    @Test
    fun webpValidation_rejectsTruncationCorruptFourCcBadMagicAndOomBombs() {
        assertEquals(-1L, TileValidation.parseWebpDimensions(null))
        assertEquals(-1L, TileValidation.parseValidWebpTileDimensions(null))

        val vp8 = buildVp8Lossy(256, 256, 32)
        for (len in 0 until 32) {
            assertFalse("VP8 truncated to $len must fail", TileValidation.hasValidWebpDimensions(vp8.copyOf(len)))
        }
        val nonKeyframe = buildVp8Lossy(256, 256, 36).apply { this[20] = 0x01 }
        assertFalse(TileValidation.hasValidWebpDimensions(nonKeyframe))

        val badStartCode = buildVp8Lossy(256, 256, 36).apply { this[25] = 0x2B }
        assertFalse(TileValidation.hasValidWebpDimensions(badStartCode))

        val badVp8lSig = buildVp8lLossless(256, 256, 32).apply { this[20] = 0x2E }
        assertFalse(TileValidation.hasValidWebpDimensions(badVp8lSig))

        val badVp8lVer = buildVp8lLossless(256, 256, 32).apply {
            val bits = (255) or (255 shl 14) or (1 shl 29)
            putLe32(this, 21, bits)
        }
        assertFalse(TileValidation.hasValidWebpDimensions(badVp8lVer))

        val unknownFourCc = buildVp8xExtended(256, 256, 36).apply { this[15] = 'A'.code.toByte() }
        assertFalse(TileValidation.hasValidWebpDimensions(unknownFourCc))

        val oomBomb = buildVp8xExtended(16384, 16384, 36)
        assertFalse(TileValidation.hasValidWebpDimensions(oomBomb))
    }

    @Test
    fun unifiedTileDispatch_routesPngAndWebpAndRejectsJpegHtmlStubsAndOversize() {
        val png = buildPng(256, 256, 512)
        val webp = buildVp8lLossless(256, 256, 32)
        assertTrue(TileValidation.isValidTile(png))
        assertTrue(TileValidation.isValidTile(webp))
        assertEquals(256, TileValidation.unpackWidth(TileValidation.parseValidTileDimensions(png)))
        assertEquals(256, TileValidation.unpackHeight(TileValidation.parseValidTileDimensions(webp)))

        // BUG-100: Genuine 2049 B PNG passes both online and offline validators (stub rejection is SHA-256 exact)
        assertTrue(TileValidation.isValidPngTile(buildPng(256, 256, 2049)))
        assertTrue(TileValidation.isValidTile(buildPng(256, 256, 2049)))
        val jpeg = ByteArray(600).apply { this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte() }
        assertFalse(TileValidation.isValidTile(jpeg))
        assertFalse(TileValidation.isValidTile("<html><body>429 Too Many Requests</body></html>".toByteArray()))
        assertFalse(TileValidation.isValidTile(ByteArray(0)))
        assertFalse(TileValidation.isValidTile(null))
        assertFalse(TileValidation.isValidTile(buildVp8lLossless(256, 256, TileValidation.MAX_TILE_BYTES + 1)))
    }

    @Test
    fun webpValidation_bitPackedDimsRoundTripAccuratelyAcrossAllThreeVariants() {
        val cases = listOf(1 to 512, 512 to 1, 317 to 199, 128 to 256)
        for ((w, h) in cases) {
            val variants = listOf(buildVp8Lossy(w, h, 40), buildVp8lLossless(w, h, 32), buildVp8xExtended(w, h, 36))
            for (v in variants) {
                val packed = TileValidation.parseValidTileDimensions(v)
                assertEquals(w, TileValidation.unpackWidth(packed))
                assertEquals(h, TileValidation.unpackHeight(packed))
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. NightTileTinter pixel math (5 @Test)
    // -------------------------------------------------------------------------

    private fun expectedNightChannel(scale: Float, bias: Float, c: Int): Int =
        (scale * c + bias).roundToInt().coerceIn(0, 255)

    @Test
    fun tintArgb8888Pixel_invertsBrightWhiteToDeepSlateNavyAndMapsPrimaryColors() {
        // Pure white (255,255,255) -> deep slate-navy (14, 29, 75)
        val whiteTinted = NightTileTinter.tintArgb8888Pixel(0xFFFFFFFF.toInt())
        assertEquals(0xFF, (whiteTinted ushr 24) and 0xFF)
        assertEquals(14, (whiteTinted ushr 16) and 0xFF)
        assertEquals(29, (whiteTinted ushr 8) and 0xFF)
        assertEquals(75, whiteTinted and 0xFF)

        // Pure black (0,0,0) -> (190, 217, 255)
        val blackTinted = NightTileTinter.tintArgb8888Pixel(0xFF000000.toInt())
        assertEquals(190, (blackTinted ushr 16) and 0xFF)
        assertEquals(217, (blackTinted ushr 8) and 0xFF)
        assertEquals(255, blackTinted and 0xFF)

        // Pure red (255,0,0)
        val redTinted = NightTileTinter.tintArgb8888Pixel(0xFFFF0000.toInt())
        assertEquals(expectedNightChannel(-0.6888f, 189.68f, 255), (redTinted ushr 16) and 0xFF)
        assertEquals(expectedNightChannel(-0.7380f, 217.20f, 0), (redTinted ushr 8) and 0xFF)
        assertEquals(expectedNightChannel(-0.7992f, 278.88f, 0), redTinted and 0xFF)
    }

    @Test
    fun tintArgb8888Pixel_clampsBlueChannelSaturationAndPreservesAllAlphaValues() {
        // B=0..30 saturate to 255; B=31 drops to 254
        for (b in 0..30) {
            val out = NightTileTinter.tintArgb8888Pixel(0xFF808000.toInt() or b)
            assertEquals("Expected blue saturation at B=$b", 255, out and 0xFF)
        }
        assertEquals(254, NightTileTinter.tintArgb8888Pixel(0xFF80801F.toInt()) and 0xFF)

        // Alpha channel untouched across 0x00, 0x01, 0x80, 0xFE, 0xFF
        val rgb = 0x004488CC
        val baseRgb = NightTileTinter.tintArgb8888Pixel(rgb) and 0x00FFFFFF
        for (alpha in listOf(0x00, 0x01, 0x80, 0xFE, 0xFF)) {
            val tinted = NightTileTinter.tintArgb8888Pixel((alpha shl 24) or rgb)
            assertEquals(alpha, (tinted ushr 24) and 0xFF)
            assertEquals(baseRgb, tinted and 0x00FFFFFF)
        }
    }

    @Test
    fun tintRgb565Pixel_masksUpperBitsAndMatchesReferenceAtExtremes() {
        val black565 = NightTileTinter.tintRgb565Pixel(0x0000).toInt() and 0xFFFF
        val white565 = NightTileTinter.tintRgb565Pixel(0xFFFF).toInt() and 0xFFFF

        // White (0xFFFF) maps darker than black (0x0000) in every RGB565 component
        assertTrue(((white565 ushr 11) and 0x1F) < ((black565 ushr 11) and 0x1F))
        assertTrue(((white565 ushr 5) and 0x3F) < ((black565 ushr 5) and 0x3F))
        assertTrue((white565 and 0x1F) < (black565 and 0x1F))

        // Upper 16 bits above 0xFFFF must be ignored cleanly
        assertEquals(NightTileTinter.tintRgb565Pixel(0x1234), NightTileTinter.tintRgb565Pixel(0xABCD1234.toInt()))
        assertEquals(NightTileTinter.tintRgb565Pixel(0xFFFF), NightTileTinter.tintRgb565Pixel(-1))
    }

    @Test
    fun nightTileTinter_preservesMonotonicInversionAndCrossFormatAgreement() {
        var prevR = 256
        var prevG = 256
        var prevB = 256
        for (level5 in 0..31) {
            val g6 = (level5 shl 1) or (level5 ushr 4)
            val p565 = (level5 shl 11) or (g6 shl 5) or level5
            val r8 = (level5 shl 3) or (level5 ushr 2)
            val g8 = (g6 shl 2) or (g6 ushr 4)
            val b8 = r8

            val argbOut = NightTileTinter.tintArgb8888Pixel(0xFF000000.toInt() or (r8 shl 16) or (g8 shl 8) or b8)
            val ar = (argbOut ushr 16) and 0xFF
            val ag = (argbOut ushr 8) and 0xFF
            val ab = argbOut and 0xFF
            assertTrue("R must decrease monotonically", ar <= prevR)
            assertTrue("G must decrease monotonically", ag <= prevG)
            assertTrue("B must decrease monotonically", ab <= prevB)
            prevR = ar; prevG = ag; prevB = ab

            val s565 = NightTileTinter.tintRgb565Pixel(p565).toInt() and 0xFFFF
            val sr = ((s565 ushr 11) and 0x1F) shl 3
            val sg = ((s565 ushr 5) and 0x3F) shl 2
            val sb = (s565 and 0x1F) shl 3
            assertTrue("R cross-format drift too high: $sr vs $ar", abs(sr - ar) <= 8)
            assertTrue("G cross-format drift too high: $sg vs $ag", abs(sg - ag) <= 4)
            assertTrue("B cross-format drift too high: $sb vs $ab", abs(sb - ab) <= 8)
        }
    }

    @Test
    fun nightTileTinter_pixelTransformsArePureAndDeterministic() {
        for (i in 0 until 256) {
            val rgb565 = (i * 257) and 0xFFFF
            val argb = (i shl 24) or (i shl 16) or ((255 - i) shl 8) or ((i * 3) and 0xFF)
            val s1 = NightTileTinter.tintRgb565Pixel(rgb565)
            val s2 = NightTileTinter.tintRgb565Pixel(rgb565)
            val a1 = NightTileTinter.tintArgb8888Pixel(argb)
            val a2 = NightTileTinter.tintArgb8888Pixel(argb)
            assertEquals(s1, s2)
            assertEquals(a1, a2)
        }
    }

    // -------------------------------------------------------------------------
    // 4. NightTileTinter scratch pools & multi-thread safety (5 @Test)
    // -------------------------------------------------------------------------

    @Test
    fun scratchPools_reacquireExactReleasedInstancesForShortAndIntArrays() {
        NightTileTinter.clearScratchPools()
        try {
            val sBuf = NightTileTinter.acquireShortScratch(256 * 256)
            val iBuf = NightTileTinter.acquireIntScratch(256 * 256)
            NightTileTinter.releaseShortScratch(sBuf)
            NightTileTinter.releaseIntScratch(iBuf)
            assertEquals(1 to 1, NightTileTinter.scratchPoolSizes())

            assertSame(sBuf, NightTileTinter.acquireShortScratch(256 * 256))
            assertSame(iBuf, NightTileTinter.acquireIntScratch(256 * 256))
            assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())
        } finally {
            NightTileTinter.clearScratchPools()
        }
    }

    @Test
    fun scratchPools_enforceMaxCapacity3AndMaxPooledPixels65536Boundary() {
        NightTileTinter.clearScratchPools()
        try {
            // Exact 65,536 accepted; 65,537 ignored
            NightTileTinter.releaseShortScratch(ShortArray(65_537))
            NightTileTinter.releaseIntScratch(IntArray(65_537))
            assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())

            repeat(5) {
                NightTileTinter.releaseShortScratch(ShortArray(65_536))
                NightTileTinter.releaseIntScratch(IntArray(65_536))
            }
            assertEquals(3 to 3, NightTileTinter.scratchPoolSizes())
        } finally {
            NightTileTinter.clearScratchPools()
        }
    }

    @Test
    fun scratchPools_replacesUndersizedPooledBufferAndHandlesZeroLengthSafely() {
        NightTileTinter.clearScratchPools()
        try {
            val tinyShort = ShortArray(16)
            val tinyInt = IntArray(16)
            NightTileTinter.releaseShortScratch(tinyShort)
            NightTileTinter.releaseIntScratch(tinyInt)

            val largerShort = NightTileTinter.acquireShortScratch(256)
            val largerInt = NightTileTinter.acquireIntScratch(256)
            assertNotSame(tinyShort, largerShort)
            assertNotSame(tinyInt, largerInt)
            assertEquals(256, largerShort.size)
            assertEquals(256, largerInt.size)

            val zeroShort = NightTileTinter.acquireShortScratch(0)
            val zeroInt = NightTileTinter.acquireIntScratch(0)
            assertEquals(0, zeroShort.size)
            assertEquals(0, zeroInt.size)
            NightTileTinter.releaseShortScratch(zeroShort)
            NightTileTinter.releaseIntScratch(zeroInt)
            assertEquals(1 to 1, NightTileTinter.scratchPoolSizes())
        } finally {
            NightTileTinter.clearScratchPools()
        }
    }

    @Test
    fun scratchPools_clearScratchPoolsResetsIndependentShortAndIntCounts() {
        NightTileTinter.clearScratchPools()
        try {
            val s1 = ShortArray(1024)
            NightTileTinter.releaseShortScratch(s1)
            NightTileTinter.releaseShortScratch(ShortArray(1024))
            NightTileTinter.releaseIntScratch(IntArray(1024))
            assertEquals(2 to 1, NightTileTinter.scratchPoolSizes())

            NightTileTinter.clearScratchPools()
            assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())
            assertNotSame(s1, NightTileTinter.acquireShortScratch(1024))
        } finally {
            NightTileTinter.clearScratchPools()
        }
    }

    @Test
    fun scratchPools_concurrentMultiThreadAcquireReleaseHasZeroAliasing() {
        NightTileTinter.clearScratchPools()
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val aliasingDetected = AtomicBoolean(false)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        try {
            repeat(threads) { tid ->
                pool.submit {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    try {
                        repeat(150) {
                            val sb = NightTileTinter.acquireShortScratch(256)
                            val ib = NightTileTinter.acquireIntScratch(256)
                            val shortMarker = (tid + 1).toShort()
                            val intMarker = (tid + 1) * 1000
                            sb.fill(shortMarker)
                            ib.fill(intMarker)
                            Thread.yield()
                            if (sb.any { it != shortMarker } || ib.any { it != intMarker }) {
                                aliasingDetected.set(true)
                            }
                            NightTileTinter.releaseShortScratch(sb)
                            NightTileTinter.releaseIntScratch(ib)
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertFalse("Scratch buffer aliasing detected across threads", aliasingDetected.get())
            val (shortCount, intCount) = NightTileTinter.scratchPoolSizes()
            assertTrue(shortCount in 0..3)
            assertTrue(intCount in 0..3)
        } finally {
            pool.shutdownNow()
            NightTileTinter.clearScratchPools()
        }
    }

    @Test
    fun scratchPools_oversizedRequestsPreservePooled256x256BuffersAndNegativeCountIsSafe() {
        NightTileTinter.clearScratchPools()
        try {
            val s256 = ShortArray(256 * 256)
            val i256 = IntArray(256 * 256)
            NightTileTinter.releaseShortScratch(s256)
            NightTileTinter.releaseIntScratch(i256)
            assertEquals(1 to 1, NightTileTinter.scratchPoolSizes())

            // Oversized (> MAX_POOLED_PIXELS) requests bypass pool without popping/discarding pooled 256x256 buffers
            val bigShort = NightTileTinter.acquireShortScratch(512 * 512)
            val bigInt = NightTileTinter.acquireIntScratch(512 * 512)
            assertEquals(512 * 512, bigShort.size)
            assertEquals(512 * 512, bigInt.size)
            assertEquals(1 to 1, NightTileTinter.scratchPoolSizes())

            // Negative pixel counts return empty arrays safely without touching pools or throwing
            assertEquals(0, NightTileTinter.acquireShortScratch(-1).size)
            assertEquals(0, NightTileTinter.acquireShortScratch(Int.MIN_VALUE).size)
            assertEquals(0, NightTileTinter.acquireIntScratch(-1).size)
            assertEquals(0, NightTileTinter.acquireIntScratch(Int.MIN_VALUE).size)
            assertEquals(1 to 1, NightTileTinter.scratchPoolSizes())

            // Original 256x256 buffers are still intact and reusable
            assertSame(s256, NightTileTinter.acquireShortScratch(256 * 256))
            assertSame(i256, NightTileTinter.acquireIntScratch(256 * 256))
            assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())
        } finally {
            NightTileTinter.clearScratchPools()
        }
    }

    @Test
    fun perf01_nightTileTinter_separableLutBitExactAll65536AndMicrobench() {
        // Exhaustive 0..0xFFFF packed + strided equivalence against reference tintRgb565Pixel
        val allPixels = ShortArray(65_536) { it.toShort() }
        NightTileTinter.tintRgb565BufferWithStride(allPixels, 256, 256, 256)
        for (px in 0..0xFFFF) {
            assertEquals("Mismatch at RGB_565=0x${px.toString(16)}", NightTileTinter.tintRgb565Pixel(px), allPixels[px])
        }

        // Strided buffer preserves padding shorts untouched and matches pixel-for-pixel
        val strided = ShortArray(16 * 20) { i -> (i * 197).toShort() }
        val sentinel = 0x5A5A.toShort()
        for (y in 0 until 16) {
            for (x in 16 until 20) strided[y * 20 + x] = sentinel
        }
        val origCopy = strided.copyOf()
        NightTileTinter.tintRgb565BufferWithStride(strided, 16, 16, 20)
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                assertEquals(NightTileTinter.tintRgb565Pixel(origCopy[y * 20 + x].toInt() and 0xFFFF), strided[y * 20 + x])
            }
            for (x in 16 until 20) assertEquals(sentinel, strided[y * 20 + x])
        }

        // 256x256 buffer tint microbenchmark (50 warmup + 400 timed tiles)
        val tile = ShortArray(256 * 256) { ((it * 131) and 0xFFFF).toShort() }
        repeat(50) { NightTileTinter.tintRgb565BufferWithStride(tile, 256, 256, 256) }
        val t0 = System.nanoTime()
        val iters = 400
        repeat(iters) { NightTileTinter.tintRgb565BufferWithStride(tile, 256, 256, 256) }
        val nsPerTile = (System.nanoTime() - t0) / iters
        println("PERF-01 NightTileTinter 256x256 separable 512B LUT: ${nsPerTile} ns/tile (${nsPerTile / 1_000.0} us/tile)")
        assertTrue("Expected fast tinting (<50 ms/tile), got $nsPerTile ns", nsPerTile < 50_000_000L)
    }

    @Test
    fun perf04_tileRepository_webpInBitmapPieGuardAndScratchPoolTrimClose() {
        val png256 = buildPng(256, 256, 600)
        val webp256 = buildVp8Lossy(256, 256, 64)
        val webpLossless = buildVp8lLossless(256, 256, 40)

        // PNG 256x256 allowed on all SDK levels (26, 28 Pie, 29 spoofed, 30+)
        assertTrue(TileRepository.shouldUseInBitmapForPayload(png256, 256, 256, 26))
        assertTrue(TileRepository.shouldUseInBitmapForPayload(png256, 256, 256, 28))
        assertTrue(TileRepository.shouldUseInBitmapForPayload(png256, 256, 256, 29))
        assertTrue(TileRepository.shouldUseInBitmapForPayload(png256, 256, 256, 30))

        // RIFF/WebP blocked on SDK <= 29 (Pie 28 + YT5760B spoofed 29), enabled on API 30+
        assertFalse(TileRepository.shouldUseInBitmapForPayload(webp256, 256, 256, 28))
        assertFalse(TileRepository.shouldUseInBitmapForPayload(webp256, 256, 256, 29))
        assertFalse(TileRepository.shouldUseInBitmapForPayload(webpLossless, 256, 256, 29))
        assertTrue(TileRepository.shouldUseInBitmapForPayload(webp256, 256, 256, 30))
        assertTrue(TileRepository.shouldUseInBitmapForPayload(webpLossless, 256, 256, 34))

        // Non-256x256 always rejected
        assertFalse(TileRepository.shouldUseInBitmapForPayload(png256, 512, 256, 30))
        assertFalse(TileRepository.shouldUseInBitmapForPayload(webp256, 256, 128, 34))

        // Bounded scratch pools replace ThreadLocal and clear on onTrimMemory() & close()
        val tmp = Files.createTempDirectory("lacetti-tile-pool").toFile()
        val fakeCtx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = tmp
            override fun getFilesDir(): File = tmp
            override fun getSystemService(name: String): Any? = null
        }
        val repo = TileRepository(fakeCtx)
        try {
            val opts = List(5) { repo.acquireDecodeOptions() }
            val crops = List(5) { repo.acquireCropBounds() }
            opts.forEach { repo.releaseDecodeOptions(it) }
            crops.forEach { repo.releaseCropBounds(it) }
            assertEquals("Scratch pools must cap at 3 slots", 3 to 3, repo.scratchPoolSizes())

            repo.onTrimMemory(0.5f)
            assertEquals("onTrimMemory must clear scratch pools", 0 to 0, repo.scratchPoolSizes())

            val reusedOpt = repo.acquireDecodeOptions()
            val reusedCrop = repo.acquireCropBounds()
            repo.releaseDecodeOptions(reusedOpt)
            repo.releaseCropBounds(reusedCrop)
            assertSame(reusedOpt, repo.acquireDecodeOptions())
            assertSame(reusedCrop, repo.acquireCropBounds())
            repo.releaseDecodeOptions(reusedOpt)
            repo.releaseCropBounds(reusedCrop)
            assertEquals(1 to 1, repo.scratchPoolSizes())
        } finally {
            repo.close()
            tmp.deleteRecursively()
        }
        assertEquals("close() must clear scratch pools", 0 to 0, repo.scratchPoolSizes())
        repo.releaseDecodeOptions(repo.acquireDecodeOptions())
        repo.releaseCropBounds(repo.acquireCropBounds())
        assertEquals("Closed repo must refuse re-pooling", 0 to 0, repo.scratchPoolSizes())
    }

    @Test
    fun task8_tileRepositoryReusePoolStaysEmptyOfflineOnPieWebpAndActivatesOnPngOrApi30() {
        val png256 = buildPng(256, 256, 600)
        val webp256 = buildVp8Lossy(256, 256, 64)
        val stubBmp = android.graphics.Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val tmp = Files.createTempDirectory("lacetti-pie-reuse-pool").toFile()
        val fakeCtx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = tmp
            override fun getFilesDir(): File = tmp
            override fun getSystemService(name: String): Any? = null
        }
        val repo = TileRepository(fakeCtx, initialNight = true)
        try {
            // Pure helper gate: SDK <= 29 without PNG demand stays OFF; API 30+ or PNG demand turns ON
            assertFalse(TileRepository.shouldOfferToReusePool(28, hasNonWebpDemand = false))
            assertFalse(TileRepository.shouldOfferToReusePool(29, hasNonWebpDemand = false))
            assertTrue(TileRepository.shouldOfferToReusePool(29, hasNonWebpDemand = true))
            assertTrue(TileRepository.shouldOfferToReusePool(30, hasNonWebpDemand = false))

            // Offline YT5760B (SDK 29) decoding 100% WebP tiles keeps reusePool strictly at 0 bitmaps (-1.28 MiB PSS)
            repeat(8) { idx ->
                assertFalse(repo.recordDecodedPayloadForPoolDemand(webp256, 256, 256, sdkInt = 29))
                assertFalse(repo.offerToReusePoolIfAllowed(stubBmp, evictedMonoMs = 1_000L + idx, sdkInt = 29))
            }
            assertEquals("Offline WebP on SDK 29 must hold 0 pooled bitmaps", 0, repo.reusePoolSizeForTest())

            // On API 30+, WebP tiles can reuse bitmaps immediately
            assertTrue(repo.offerToReusePoolIfAllowed(stubBmp, evictedMonoMs = 2_000L, sdkInt = 30))
            assertEquals(1, repo.reusePoolSizeForTest())
            repo.onTrimMemory(0.5f)
            assertEquals(0, repo.reusePoolSizeForTest())

            // First PNG decode on SDK 29 flips hasNonWebpInBitmapDemand -> reusePool activates seamlessly
            assertTrue(repo.recordDecodedPayloadForPoolDemand(png256, 256, 256, sdkInt = 29))
            assertTrue(repo.offerToReusePoolIfAllowed(stubBmp, evictedMonoMs = 3_000L, sdkInt = 29))
            assertEquals(1, repo.reusePoolSizeForTest())

            // Night <-> Day flip flushes reusePool and bumps palette generation atomically
            val genBefore = repo.currentPaletteGenerationForTest()
            assertTrue(repo.isNightModeForTest())
            repo.setNightMode(false)
            assertFalse(repo.isNightModeForTest())
            assertEquals(genBefore + 1, repo.currentPaletteGenerationForTest())
            assertEquals("setNightMode flip must clear reusePool", 0, repo.reusePoolSizeForTest())
        } finally {
            repo.close()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun branchCoverage_tileValidationVp8xSubChunksAnmfAndNightTileTinterGuards() {
        // VP8X truncated < 30, height > maxDim, VP8/VP8L chunkSize too small & overrun
        assertFalse(TileValidation.hasValidWebpDimensions(buildVp8xExtended(256, 256, 30).copyOf(29)))
        assertFalse(TileValidation.isValidWebpTile(buildVp8xExtended(256, 513, 32)))
        assertFalse(TileValidation.isValidWebpTile(buildVp8Lossy(256, 513, 40)))
        assertFalse(TileValidation.isValidWebpTile(buildVp8Lossy(513, 256, 40)))
        assertFalse(TileValidation.hasValidWebpDimensions(buildVp8Lossy(256, 256, 40).apply { putLe32(this, 16, 9) }))
        assertFalse(TileValidation.hasValidWebpDimensions(buildVp8lLossless(256, 256, 32).apply { putLe32(this, 16, 4) }))

        // Helper to wrap a sub-chunk after 30-byte VP8X header
        fun vp8xWithSub(cw: Int, ch: Int, fourCc: String, subPayload: ByteArray): ByteArray {
            val pad = subPayload.size and 1
            val total = 30 + 8 + subPayload.size + pad
            val out = ByteArray(total)
            writeRiffWebpHeader(out, total - 8, "VP8X", 10)
            putLe24(out, 24, cw - 1); putLe24(out, 27, ch - 1)
            for (i in 0..3) out[30 + i] = fourCc[i].code.toByte()
            putLe32(out, 34, subPayload.size)
            System.arraycopy(subPayload, 0, out, 38, subPayload.size)
            return out
        }
        val vp8Payload256x128 = buildVp8Lossy(256, 128, 30).copyOfRange(20, 30)
        val vp8lPayload256x128 = buildVp8lLossless(256, 128, 25).copyOfRange(20, 25)
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "VP8 ", vp8Payload256x128)))
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "VP8L", vp8lPayload256x128)))
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "VP8L", ByteArray(4))))

        // ANMF sub-chunk: frameW/H > maxDim, inner VP8 height mismatch, invalid inner VP8
        fun anmfPayload(fx: Int, fy: Int, fw: Int, fh: Int, innerCc: String, innerData: ByteArray): ByteArray {
            val pad = innerData.size and 1
            val buf = ByteArray(16 + 8 + innerData.size + pad)
            putLe24(buf, 0, fx / 2); putLe24(buf, 3, fy / 2); putLe24(buf, 6, fw - 1); putLe24(buf, 9, fh - 1)
            for (i in 0..3) buf[16 + i] = innerCc[i].code.toByte()
            putLe32(buf, 20, innerData.size)
            System.arraycopy(innerData, 0, buf, 24, innerData.size)
            return buf
        }
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "ANMF", anmfPayload(0, 0, 600, 128, "VP8 ", vp8Payload256x128))))
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "ANMF", anmfPayload(0, 0, 256, 600, "VP8 ", vp8Payload256x128))))
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "ANMF", anmfPayload(0, 0, 256, 256, "VP8 ", vp8Payload256x128))))
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "ANMF", anmfPayload(0, 0, 256, 128, "VP8 ", ByteArray(4)))))

        // NightTileTinter.tintRgb565BufferWithStride guard branches + tintInPlace immutable stub early return
        val buf = ShortArray(4) { 0x1234.toShort() }
        NightTileTinter.tintRgb565BufferWithStride(buf, 0, 2, 2)
        NightTileTinter.tintRgb565BufferWithStride(buf, 2, 0, 2)
        NightTileTinter.tintRgb565BufferWithStride(buf, 3, 1, 2)
        NightTileTinter.tintRgb565BufferWithStride(buf, 2, 3, 2)
        assertEquals(0x1234.toShort(), buf[0])
        val stubBmp = android.graphics.Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        NightTileTinter.tintInPlace(stubBmp)
    }

    @Test
    fun branchCoverage_tileValidationVp8xShortAndWidthMismatchSubChunks() {
        val shortVp8x = ByteArray(29).apply { writeRiffWebpHeader(this, 21, "VP8X", 9) }
        assertFalse(TileValidation.hasValidWebpDimensions(shortVp8x))
        fun vp8xWithSub(cw: Int, ch: Int, fourCc: String, subPayload: ByteArray): ByteArray {
            val pad = subPayload.size and 1
            val out = ByteArray(30 + 8 + subPayload.size + pad)
            writeRiffWebpHeader(out, out.size - 8, "VP8X", 10)
            putLe24(out, 24, cw - 1); putLe24(out, 27, ch - 1)
            for (i in 0..3) out[30 + i] = fourCc[i].code.toByte()
            putLe32(out, 34, subPayload.size)
            System.arraycopy(subPayload, 0, out, 38, subPayload.size)
            return out
        }
        val vp8W128 = buildVp8Lossy(128, 256, 30).copyOfRange(20, 30)
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "VP8 ", vp8W128)))
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "VP8 ", ByteArray(4))))
        val anmfW = ByteArray(16 + 8 + vp8W128.size).apply {
            putLe24(this, 6, 255); putLe24(this, 9, 255)
            "VP8 ".forEachIndexed { i, c -> this[16 + i] = c.code.toByte() }
            putLe32(this, 20, vp8W128.size); System.arraycopy(vp8W128, 0, this, 24, vp8W128.size)
        }
        assertFalse(TileValidation.hasValidWebpDimensions(vp8xWithSub(256, 256, "ANMF", anmfW)))
    }

    @Test
    fun branchCoverage_nightTileTinterSelectTintPlanAndArgb8888Buffer() {
        // SKIP guard conditions
        assertEquals(NightTileTinter.TintBufferPlan.SKIP, NightTileTinter.selectTintPlan(true, true, 256, 256, true, false, 512, 131072))
        assertEquals(NightTileTinter.TintBufferPlan.SKIP, NightTileTinter.selectTintPlan(false, false, 256, 256, true, false, 512, 131072))
        assertEquals(NightTileTinter.TintBufferPlan.SKIP, NightTileTinter.selectTintPlan(false, true, 0, 256, true, false, 512, 131072))
        assertEquals(NightTileTinter.TintBufferPlan.SKIP, NightTileTinter.selectTintPlan(false, true, 256, 0, true, false, 512, 131072))
        assertEquals(NightTileTinter.TintBufferPlan.SKIP, NightTileTinter.selectTintPlan(false, true, 2048, 2048, true, false, 4096, 8388608))
        assertEquals(NightTileTinter.TintBufferPlan.SKIP, NightTileTinter.selectTintPlan(false, true, 256, 256, false, false, 512, 131072))

        // RGB565 packed, strided, and fallback branches
        assertEquals(NightTileTinter.TintBufferPlan.RGB565_PACKED, NightTileTinter.selectTintPlan(false, true, 256, 256, true, false, 512, 131072))
        assertEquals(NightTileTinter.TintBufferPlan.RGB565_STRIDED, NightTileTinter.selectTintPlan(false, true, 16, 4, true, false, 36, 144))
        assertEquals(NightTileTinter.TintBufferPlan.ARGB8888_FALLBACK, NightTileTinter.selectTintPlan(false, true, 16, 4, true, false, 30, 120))
        assertEquals(NightTileTinter.TintBufferPlan.ARGB8888_FALLBACK, NightTileTinter.selectTintPlan(false, true, 16, 4, true, false, 35, 140))
        assertEquals(NightTileTinter.TintBufferPlan.ARGB8888_FALLBACK, NightTileTinter.selectTintPlan(false, true, 16, 4, true, false, 36, 140))
        assertEquals(NightTileTinter.TintBufferPlan.ARGB8888_FALLBACK, NightTileTinter.selectTintPlan(false, true, 1024, 1024, true, false, 2050, 2050 * 1024))
        assertEquals(NightTileTinter.TintBufferPlan.ARGB8888_FALLBACK, NightTileTinter.selectTintPlan(false, true, 256, 256, true, false, 512, 131000))

        // ARGB8888 direct path
        assertEquals(NightTileTinter.TintBufferPlan.ARGB8888_FALLBACK, NightTileTinter.selectTintPlan(false, true, 256, 256, false, true, 1024, 262144))

        // tintArgb8888Buffer guard + exact LUT parity
        val guardBuf = intArrayOf(0x11223344, 0x55667788)
        NightTileTinter.tintArgb8888Buffer(guardBuf, 0)
        NightTileTinter.tintArgb8888Buffer(guardBuf, -1)
        NightTileTinter.tintArgb8888Buffer(guardBuf, 5)
        assertEquals(0x11223344, guardBuf[0])
        assertEquals(0x55667788, guardBuf[1])

        val pixels = intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0x80123456.toInt(), 0x00ABCDEF)
        val expected = pixels.map { NightTileTinter.tintArgb8888Pixel(it) }.toIntArray()
        NightTileTinter.tintArgb8888Buffer(pixels, pixels.size)
        for (i in pixels.indices) {
            assertEquals(expected[i], pixels[i])
        }
    }

    @Test
    fun perf016_nightTileTinterClearsScratchPoolsOnOom() {
        NightTileTinter.clearScratchPools()
        try {
            NightTileTinter.releaseShortScratch(ShortArray(256 * 256))
            NightTileTinter.releaseIntScratch(IntArray(256 * 256))
            assertEquals(1 to 1, NightTileTinter.scratchPoolSizes())

            val res = NightTileTinter.executeTintPlan(
                plan = NightTileTinter.TintBufferPlan.RGB565_PACKED,
                runPacked = { throw OutOfMemoryError("simulated OOM") },
                runStrided = {},
                runArgb = {}
            )
            assertEquals(NightTileTinter.TintResult.OOM, res)
            assertEquals(
                "executeTintPlan must clear static scratch pools on OutOfMemoryError",
                0 to 0,
                NightTileTinter.scratchPoolSizes()
            )
        } finally {
            NightTileTinter.clearScratchPools()
        }
    }
}
