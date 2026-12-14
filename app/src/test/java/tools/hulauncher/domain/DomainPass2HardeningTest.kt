package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32

/**
 * Pass-2 domain hardening regression suite covering approved fixes DOM2-1..DOM2-7
 * and deep edge-case test groups T-1..T-15 (pure JVM, zero Android dependencies).
 */
class DomainPass2HardeningTest {

    // =========================================================================
    // Independent binary builders for PNG & WebP (VP8 / VP8L / VP8X / ANMF)
    // =========================================================================

    private fun putBe32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = ((v ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 3] = (v and 0xFF).toByte()
    }

    private fun putLe16(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putLe24(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
    }

    private fun putLe32(dst: ByteArray, off: Int, v: Long) {
        dst[off] = (v and 0xFFL).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFFL).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFFL).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFFL).toByte()
    }

    private fun buildPng(
        totalSize: Int,
        width: Int = 256,
        height: Int = 256,
        bitDepth: Int = 8,
        colorType: Int = 6,
        compression: Int = 0,
        filter: Int = 0,
        interlace: Int = 0
    ): ByteArray {
        val out = ByteArray(totalSize)
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        sig.copyInto(out, 0, 0, minOf(sig.size, totalSize))
        if (totalSize >= 24) {
            putBe32(out, 8, 13)
            out[12] = 'I'.code.toByte()
            out[13] = 'H'.code.toByte()
            out[14] = 'D'.code.toByte()
            out[15] = 'R'.code.toByte()
            putBe32(out, 16, width)
            putBe32(out, 20, height)
        }
        if (totalSize >= 29) {
            out[24] = (bitDepth and 0xFF).toByte()
            out[25] = (colorType and 0xFF).toByte()
            out[26] = (compression and 0xFF).toByte()
            out[27] = (filter and 0xFF).toByte()
            out[28] = (interlace and 0xFF).toByte()
        }
        if (totalSize >= 33) {
            val crc = CRC32()
            crc.update(out, 12, 17)
            putBe32(out, 29, crc.value.toInt())
        }
        return out
    }

    private fun buildVp8Payload(
        width: Int,
        height: Int,
        chunkSize: Int = 12,
        keyframe: Boolean = true,
        version: Int = 0,
        showFrame: Boolean = true,
        firstPartSize: Int = 2
    ): ByteArray {
        val out = ByteArray(chunkSize)
        val frameTag = (if (keyframe) 0 else 1) or
            ((version and 0x07) shl 1) or
            ((if (showFrame) 1 else 0) shl 4) or
            ((firstPartSize and 0x7FFFF) shl 5)
        putLe24(out, 0, frameTag)
        out[3] = 0x9D.toByte()
        out[4] = 0x01
        out[5] = 0x2A
        putLe16(out, 6, width and 0x3FFF)
        putLe16(out, 8, height and 0x3FFF)
        return out
    }

    private fun buildVp8lPayload(
        width: Int,
        height: Int,
        chunkSize: Int = 7,
        version: Int = 0
    ): ByteArray {
        val out = ByteArray(chunkSize)
        out[0] = 0x2F
        val bits = ((width - 1) and 0x3FFF) or
            (((height - 1) and 0x3FFF) shl 14) or
            ((version and 0x07) shl 29)
        putLe32(out, 1, bits.toLong() and 0xFFFFFFFFL)
        return out
    }

    private fun buildRiffChunk(
        fourCc: String,
        payload: ByteArray,
        declaredSize: Long = payload.size.toLong(),
        padOdd: Boolean = true
    ): ByteArray {
        require(fourCc.length == 4)
        val pad = if (padOdd && (payload.size and 1) == 1) 1 else 0
        val out = ByteArray(8 + payload.size + pad)
        fourCc.toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, declaredSize)
        payload.copyInto(out, 8)
        return out
    }

    private fun buildWebpContainer(vararg chunks: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(StandardCharsets.US_ASCII))
        for (chunk in chunks) {
            body.write(chunk)
        }
        val bodyBytes = body.toByteArray()
        val out = ByteArray(8 + bodyBytes.size)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, bodyBytes.size.toLong())
        bodyBytes.copyInto(out, 8)
        return out
    }

    private fun buildVp8xChunk(canvasW: Int, canvasH: Int, flags: Int = 0x10): ByteArray {
        val payload = ByteArray(10)
        payload[0] = (flags and 0xFF).toByte()
        putLe24(payload, 4, canvasW - 1)
        putLe24(payload, 7, canvasH - 1)
        return buildRiffChunk("VP8X", payload)
    }

    private fun buildAnmfChunk(
        frameXHalf: Int,
        frameYHalf: Int,
        frameW: Int,
        frameH: Int,
        vararg innerChunks: ByteArray
    ): ByteArray {
        val payload = ByteArrayOutputStream()
        val header = ByteArray(16)
        putLe24(header, 0, frameXHalf)
        putLe24(header, 3, frameYHalf)
        putLe24(header, 6, frameW - 1)
        putLe24(header, 9, frameH - 1)
        putLe24(header, 12, 100)
        header[15] = 0
        payload.write(header)
        for (inner in innerChunks) {
            payload.write(inner)
        }
        return buildRiffChunk("ANMF", payload.toByteArray())
    }

    private fun assertPositiveZero(value: Double, label: String) {
        assertEquals("$label must be bit-exact +0.0", 0L, java.lang.Double.doubleToRawLongBits(value))
    }

    private fun assertPositiveZero(value: Float, label: String) {
        assertEquals("$label must be bit-exact +0.0f", 0, java.lang.Float.floatToRawIntBits(value))
    }

    // =========================================================================
    // T-1 (DOM2-1): VP8X sub-chunk validation, ANMF frames & pixel-product cap
    // =========================================================================

    @Test
    fun t1_vp8xSubChunkValidationAnmfBoundsAndCanvasPixelProductCap() {
        // Valid VP8X with odd-size padded ALPH + matching VP8 / VP8L
        val validVp8xWithVp8 = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x10),
            buildRiffChunk("ALPH", ByteArray(5), padOdd = true),
            buildRiffChunk("VP8 ", buildVp8Payload(256, 256, chunkSize = 24, firstPartSize = 14))
        )
        val dimsVp8 = TileValidation.parseValidWebpTileDimensions(validVp8xWithVp8)
        assertEquals(256, TileValidation.unpackWidth(dimsVp8))
        assertEquals(256, TileValidation.unpackHeight(dimsVp8))

        // RFC 9649 §2.7.2 (PROTO-010): VP8L carries alpha natively (ALPH + VP8L is forbidden)
        val validVp8xWithVp8l = buildWebpContainer(
            buildVp8xChunk(256, 192, flags = 0x10),
            buildRiffChunk("VP8L", buildVp8lPayload(256, 192, chunkSize = 11))
        )
        val dimsVp8l = TileValidation.parseValidWebpTileDimensions(validVp8xWithVp8l)
        assertEquals(256, TileValidation.unpackWidth(dimsVp8l))
        assertEquals(192, TileValidation.unpackHeight(dimsVp8l))

        val invalidAlphWithVp8l = buildWebpContainer(
            buildVp8xChunk(256, 192, flags = 0x10),
            buildRiffChunk("ALPH", ByteArray(3), padOdd = true),
            buildRiffChunk("VP8L", buildVp8lPayload(256, 192, chunkSize = 11))
        )
        assertEquals(-1L, TileValidation.parseValidWebpTileDimensions(invalidAlphWithVp8l))

        // Oversized or mismatched VP8L / VP8 inside VP8X rejected
        val mismatchedVp8l = buildWebpContainer(
            buildVp8xChunk(256, 256),
            buildRiffChunk("VP8L", buildVp8lPayload(512, 256))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(mismatchedVp8l))

        val oomInnerVp8l = buildWebpContainer(
            buildVp8xChunk(256, 256),
            buildRiffChunk("VP8L", buildVp8lPayload(4096, 4096))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(oomInnerVp8l))

        val mismatchedVp8 = buildWebpContainer(
            buildVp8xChunk(256, 256),
            buildRiffChunk("VP8 ", buildVp8Payload(256, 257))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(mismatchedVp8))

        // Overflowing ALPH subSize=0xFFFFFFFF & truncated sub-chunk rejected
        val overflowAlph = buildWebpContainer(
            buildVp8xChunk(256, 256),
            buildRiffChunk("ALPH", ByteArray(4), declaredSize = 0xFFFF_FFFFL, padOdd = false)
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(overflowAlph))

        val truncatedAlph = buildWebpContainer(
            buildVp8xChunk(256, 256),
            buildRiffChunk("ALPH", ByteArray(4), declaredSize = 20L, padOdd = false)
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(truncatedAlph))

        // Valid ANMF frames (with mandatory RFC 9649 ANIM chunk + VP8L frame + odd-size ALPH + VP8 frame)
        val validAnmf = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x12),
            buildRiffChunk("ANIM", ByteArray(6)),
            buildAnmfChunk(
                frameXHalf = 16, // x = 32
                frameYHalf = 24, // y = 48
                frameW = 128,
                frameH = 96,
                buildRiffChunk("VP8L", buildVp8lPayload(128, 96, chunkSize = 9))
            ),
            buildAnmfChunk(
                frameXHalf = 64, // x = 128; 128 + 128 == 256 exact edge
                frameYHalf = 80, // y = 160; 160 + 96 == 256 exact edge
                frameW = 128,
                frameH = 96,
                buildRiffChunk("ALPH", ByteArray(3), padOdd = true),
                buildRiffChunk("VP8 ", buildVp8Payload(128, 96, chunkSize = 18, firstPartSize = 8))
            )
        )
        val anmfDims = TileValidation.parseValidWebpTileDimensions(validAnmf)
        assertEquals(256, TileValidation.unpackWidth(anmfDims))
        assertEquals(256, TileValidation.unpackHeight(anmfDims))

        // ANMF subSize < 16 rejected
        val shortAnmf = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x02),
            buildRiffChunk("ANMF", ByteArray(15))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(shortAnmf))

        // ANMF out-of-bounds frameX*2+frameW > width & frameY*2+frameH > height
        val anmfOutX = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x02),
            buildAnmfChunk(frameXHalf = 100, frameYHalf = 0, frameW = 57, frameH = 64)
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(anmfOutX))

        val anmfOutY = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x02),
            buildAnmfChunk(frameXHalf = 0, frameYHalf = 100, frameW = 64, frameH = 57)
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(anmfOutY))

        // ANMF frameW/H > maxDim rejected
        val anmfOverMaxW = buildWebpContainer(
            buildVp8xChunk(512, 512, flags = 0x02),
            buildAnmfChunk(frameXHalf = 0, frameYHalf = 0, frameW = 513, frameH = 64)
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(anmfOverMaxW))

        val anmfOverMaxH = buildWebpContainer(
            buildVp8xChunk(512, 512, flags = 0x02),
            buildAnmfChunk(frameXHalf = 0, frameYHalf = 0, frameW = 64, frameH = 513)
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(anmfOverMaxH))

        // ANMF mismatched inner VP8L / VP8, nested ANMF, nested VP8X
        val anmfBadInnerVp8l = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x02),
            buildAnmfChunk(0, 0, 128, 128, buildRiffChunk("VP8L", buildVp8lPayload(256, 128)))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(anmfBadInnerVp8l))

        val anmfBadInnerVp8 = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x02),
            buildAnmfChunk(0, 0, 128, 128, buildRiffChunk("VP8 ", buildVp8Payload(128, 127)))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(anmfBadInnerVp8))

        val nestedAnmf = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x02),
            buildAnmfChunk(0, 0, 128, 128, buildAnmfChunk(0, 0, 64, 64))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(nestedAnmf))

        val nestedVp8xInAnmf = buildWebpContainer(
            buildVp8xChunk(256, 256, flags = 0x02),
            buildAnmfChunk(0, 0, 128, 128, buildVp8xChunk(128, 128))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(nestedVp8xInAnmf))

        // Duplicate top-level VP8X inside VP8X rejected
        val duplicateVp8x = buildWebpContainer(
            buildVp8xChunk(256, 256),
            buildVp8xChunk(256, 256)
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(duplicateVp8x))

        // RFC 9649 §2.7 canvas pixel-product cap: width * height <= 2^32 - 1 even for custom maxDim
        val overProduct = buildWebpContainer(
            buildVp8xChunk(100_000, 100_000, flags = 0x02),
            buildRiffChunk("ANIM", ByteArray(6)),
            buildAnmfChunk(0, 0, 16, 16, buildRiffChunk("VP8L", buildVp8lPayload(16, 16)))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(overProduct, maxDim = 200_000))

        val exactOverProduct = buildWebpContainer(
            buildVp8xChunk(65_536, 65_536, flags = 0x02),
            buildRiffChunk("ANIM", ByteArray(6)),
            buildAnmfChunk(0, 0, 16, 16, buildRiffChunk("VP8L", buildVp8lPayload(16, 16)))
        )
        assertEquals(-1L, TileValidation.parseWebpDimensions(exactOverProduct, maxDim = 200_000))

        val withinProduct = buildWebpContainer(
            buildVp8xChunk(65_535, 65_535, flags = 0x02),
            buildRiffChunk("ANIM", ByteArray(6)),
            buildAnmfChunk(0, 0, 16, 16, buildRiffChunk("VP8L", buildVp8lPayload(16, 16)))
        )
        val withinDims = TileValidation.parseWebpDimensions(withinProduct, maxDim = 200_000)
        assertEquals(65_535, TileValidation.unpackWidth(withinDims))
        assertEquals(65_535, TileValidation.unpackHeight(withinDims))
    }

    // =========================================================================
    // T-2 (DOM2-2): VP8 RFC 6386 §9.1 profile version 0..3 & first_part_size
    // =========================================================================

    @Test
    fun t2_vp8FrameTagProfileVersionAndFirstPartSizeBounds() {
        // Profile versions 0..3 accepted (show_frame = false and true), versions 4..7 rejected
        for (version in 0..7) {
            for (showFrame in listOf(false, true)) {
                val vp8 = buildWebpContainer(
                    buildRiffChunk(
                        "VP8 ",
                        buildVp8Payload(256, 256, chunkSize = 32, version = version, showFrame = showFrame, firstPartSize = 22)
                    )
                )
                val vp8InVp8x = buildWebpContainer(
                    buildVp8xChunk(256, 256),
                    buildRiffChunk(
                        "VP8 ",
                        buildVp8Payload(256, 256, chunkSize = 32, version = version, showFrame = showFrame, firstPartSize = 22)
                    )
                )
                if (version <= 3 && showFrame) {
                    assertTrue("VP8 version=$version show=$showFrame must pass", TileValidation.isValidWebpTile(vp8))
                    assertTrue("VP8X/VP8 version=$version show=$showFrame must pass", TileValidation.isValidWebpTile(vp8InVp8x))
                } else {
                    assertFalse("VP8 version=$version show=$showFrame must fail", TileValidation.isValidWebpTile(vp8))
                    assertFalse("VP8X/VP8 version=$version show=$showFrame must fail", TileValidation.isValidWebpTile(vp8InVp8x))
                }
            }
        }

        // first_part_size exact boundary: 10 + firstPartSize == chunkSize passes; chunkSize + 1 & huge fail
        val chunkSize = 64
        val exactFit = buildWebpContainer(
            buildRiffChunk("VP8 ", buildVp8Payload(256, 256, chunkSize = chunkSize, firstPartSize = chunkSize - 10))
        )
        assertTrue(TileValidation.isValidWebpTile(exactFit))

        val oneOver = buildWebpContainer(
            buildRiffChunk("VP8 ", buildVp8Payload(256, 256, chunkSize = chunkSize, firstPartSize = chunkSize - 9))
        )
        assertFalse(TileValidation.isValidWebpTile(oneOver))

        val hugeFirstPart = buildWebpContainer(
            buildRiffChunk("VP8 ", buildVp8Payload(256, 256, chunkSize = chunkSize, firstPartSize = 0x7FFFF))
        )
        assertFalse(TileValidation.isValidWebpTile(hugeFirstPart))

        // Same first_part_size enforcement inside VP8X sub-chunk
        val oneOverInVp8x = buildWebpContainer(
            buildVp8xChunk(256, 256),
            buildRiffChunk("VP8 ", buildVp8Payload(256, 256, chunkSize = chunkSize, firstPartSize = chunkSize - 9))
        )
        assertFalse(TileValidation.isValidWebpTile(oneOverInVp8x))
    }

    // =========================================================================
    // T-3 (DOM2-3): PNG IHDR bytes 25..28 validation + 24-byte header compat
    // =========================================================================

    @Test
    fun t3_pngIhdrColorTypeCompressionFilterInterlaceAndHeaderOnlyCompat() {
        for (size in listOf(29, 600)) {
            for (validColor in intArrayOf(0, 2, 3, 4, 6)) {
                val png = buildPng(size, 256, 256, bitDepth = 8, colorType = validColor)
                assertTrue("PNG size=$size colorType=$validColor bitDepth=8 must pass", TileValidation.hasValidPngDimensions(png))
                val badDepthZero = buildPng(size, 256, 256, bitDepth = 0, colorType = validColor)
                assertFalse("PNG size=$size colorType=$validColor bitDepth=0 must fail (PROTO-014)", TileValidation.hasValidPngDimensions(badDepthZero))
            }
            for (badColor in intArrayOf(1, 5, 7, 8, 128, 255)) {
                val png = buildPng(size, 256, 256, colorType = badColor)
                assertFalse("PNG size=$size colorType=$badColor must fail", TileValidation.hasValidPngDimensions(png))
            }
            for (badComp in intArrayOf(1, 2, 128, 255)) {
                val png = buildPng(size, 256, 256, compression = badComp)
                assertFalse("PNG size=$size compression=$badComp must fail", TileValidation.hasValidPngDimensions(png))
            }
            for (badFilter in intArrayOf(1, 2, 128, 255)) {
                val png = buildPng(size, 256, 256, filter = badFilter)
                assertFalse("PNG size=$size filter=$badFilter must fail", TileValidation.hasValidPngDimensions(png))
            }
            for (validInterlace in intArrayOf(0, 1)) {
                val png = buildPng(size, 256, 256, interlace = validInterlace)
                assertTrue("PNG size=$size interlace=$validInterlace must pass", TileValidation.hasValidPngDimensions(png))
            }
            for (badInterlace in intArrayOf(2, 3, 128, 255)) {
                val png = buildPng(size, 256, 256, interlace = badInterlace)
                assertFalse("PNG size=$size interlace=$badInterlace must fail", TileValidation.hasValidPngDimensions(png))
            }
        }

        // 24-byte header-only PNG (bytes.size in 24..28) remains accepted by parsePngDimensions
        for (hdrSize in 24..28) {
            val headerOnly = buildPng(hdrSize, 256, 256)
            val dims = TileValidation.parsePngDimensions(headerOnly)
            assertEquals(256, TileValidation.unpackWidth(dims))
            assertEquals(256, TileValidation.unpackHeight(dims))
        }
    }

    // =========================================================================
    // T-4 (TB-6): PNG upper-byte & VP8X byte-2 OOM bombs + MAX_TILE_BYTES + 1
    // =========================================================================

    @Test
    fun t4_pngUpperByteAndVp8xByte2OomBombsAndMaxTileBytesPlusOneWebp() {
        val pngBombs = listOf(
            0x0001_0100 to 256, // 65,792 x 256
            256 to 0x0001_0100, // 256 x 65,792
            0x0100_0100 to 256, // 16,777,472 x 256
            256 to 0x0100_0100  // 256 x 16,777,472
        )
        for ((w, h) in pngBombs) {
            val png = buildPng(600, w, h)
            assertEquals("PNG OOM bomb ${w}x${h} must fail", -1L, TileValidation.parsePngDimensions(png))
            assertFalse("PNG OOM bomb ${w}x${h} must fail tile check", TileValidation.isValidPngTile(png))
            assertFalse("PNG OOM bomb ${w}x${h} must fail unified check", TileValidation.isValidTile(png))
        }

        val vp8xBombs = listOf(
            65_792 to 256,
            256 to 65_792
        )
        for ((w, h) in vp8xBombs) {
            val vp8x = buildWebpContainer(buildVp8xChunk(w, h))
            assertEquals("VP8X byte-2 OOM bomb ${w}x${h} must fail", -1L, TileValidation.parseWebpDimensions(vp8x))
            assertFalse(TileValidation.isValidWebpTile(vp8x))
            assertFalse(TileValidation.isValidTile(vp8x))
        }

        // Direct isValidWebpTile / parseValidWebpTileDimensions at MAX_TILE_BYTES vs MAX_TILE_BYTES + 1
        val exactMaxVp8l = buildWebpContainer(
            buildRiffChunk("VP8L", buildVp8lPayload(256, 256, chunkSize = TileValidation.MAX_TILE_BYTES - 20))
        )
        assertEquals(TileValidation.MAX_TILE_BYTES, exactMaxVp8l.size)
        assertTrue(TileValidation.isValidWebpTile(exactMaxVp8l))
        assertTrue(TileValidation.parseValidWebpTileDimensions(exactMaxVp8l) >= 0L)

        val overMaxVp8l = buildWebpContainer(
            buildRiffChunk("VP8L", buildVp8lPayload(256, 256, chunkSize = TileValidation.MAX_TILE_BYTES - 19), padOdd = false)
        )
        assertEquals(TileValidation.MAX_TILE_BYTES + 1, overMaxVp8l.size)
        assertFalse(TileValidation.isValidWebpTile(overMaxVp8l))
        assertEquals(-1L, TileValidation.parseValidWebpTileDimensions(overMaxVp8l))
    }

    // =========================================================================
    // T-5 (DOM2-4 + TB-9): KemerovoFmDirectory supplementary/nonchar/PUA/mark-only & band guard
    // =========================================================================

    @Test
    fun t5_kemerovoFmDirectorySupplementaryCfNoncharPuaMarkOnlyAndOutOfBandGuard() {
        val invisibleOrForbidden = listOf(
            "\uDB40\uDC01",             // U+E0001 LANGUAGE TAG (supplementary Cf)
            "\uDB40\uDC20",             // U+E0020 TAG SPACE (supplementary Cf)
            "\uD82F\uDCA0",             // U+1BCA0 SHORTHAND FORMAT (supplementary Cf)
            "\uD834\uDD73",             // U+1D173 MUSICAL SYMBOL BEGIN BEAM (supplementary Cf)
            "\uDB40\uDD00",             // U+E0100 Variation Selector Supplement
            "\uDB40\uDDEF",             // U+E01EF Variation Selector Supplement upper bound
            "\uDBFF\uDFFF",             // U+10FFFF noncharacter
            "\uDBFF\uDFFE",             // U+10FFFE noncharacter
            "\uFFFF",                   // BMP noncharacter
            "\uFFFE",                   // BMP noncharacter
            "\uFDD0",                   // BMP noncharacter range start
            "\uFDEF",                   // BMP noncharacter range end
            "\uE000",                   // BMP PUA
            "\uDB80\uDC00",             // U+F0000 Supplementary PUA-A
            "\uFE0F",                   // BMP Variation Selector-16 (Mn mark-only)
            "\u034F",                   // COMBINING GRAPHEME JOINER
            "\u0301",                   // COMBINING ACUTE ACCENT (mark-only)
            " \u0301 \uFE0F ",          // spaces + combining marks only
            "\u0301".repeat(12) + "A"   // post-truncation mark-only
        )
        for (bad in invisibleOrForbidden) {
            assertNull("Must reject '$bad'", KemerovoFmDirectory.sanitizeCustomLabel(bad))
            assertEquals("Европа+", KemerovoFmDirectory.resolveChipLabel(880, mapOf(880 to bad)))
            assertEquals("Европа Плюс", KemerovoFmDirectory.resolveHeaderLabel(880, mapOf(880 to bad)))
        }

        // Mixed invisible supplementary tags stripped while visible chars remain
        assertEquals("FM!", KemerovoFmDirectory.sanitizeCustomLabel("FM\uDB40\uDC01!"))
        assertEquals("Радио+", KemerovoFmDirectory.sanitizeCustomLabel("Радио\u034F\uFDD0\uE000+"))

        // NFD Cyrillic, radio emoji, and Unicode 13 pickup truck preserved + idempotent
        val preserved = listOf(
            "Маи\u0306ак",
            "\uD83D\uDCFB FM",
            "\uD83D\uDEFB"
        )
        for (valid in preserved) {
            val cleaned = KemerovoFmDirectory.sanitizeCustomLabel(valid)
            assertEquals("Must preserve '$valid'", valid, cleaned)
            assertEquals("Must be idempotent on '$valid'", cleaned, KemerovoFmDirectory.sanitizeCustomLabel(cleaned))
        }

        // Out-of-band guard on resolveChipLabel / resolveHeaderLabel even when customLabels has the key
        val outOfBandMap = mapOf(500 to "Custom500", 874 to "Custom874", 1081 to "Custom1081", 875 to "LowOK", 1080 to "HighOK")
        for (badFreq in intArrayOf(500, 874, 1081, -1, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertNull("resolveChipLabel($badFreq) must be null", KemerovoFmDirectory.resolveChipLabel(badFreq, outOfBandMap))
            assertNull("resolveHeaderLabel($badFreq) must be null", KemerovoFmDirectory.resolveHeaderLabel(badFreq, outOfBandMap))
        }
        assertEquals("LowOK", KemerovoFmDirectory.resolveChipLabel(875, outOfBandMap))
        assertEquals("HighOK", KemerovoFmDirectory.resolveHeaderLabel(1080, outOfBandMap))
    }

    // =========================================================================
    // T-6 (DOM2-5): DayNightController rejects non-primitive Number subclasses
    // =========================================================================

    @Test
    fun t6_dayNightControllerIgnoresNonPrimitiveNumberSubclasses() {
        val customOne = object : Number() {
            override fun toByte(): Byte = 1
            override fun toDouble(): Double = 1.0
            override fun toFloat(): Float = 1.0f
            override fun toInt(): Int = 1
            override fun toLong(): Long = 1L
            override fun toShort(): Short = 1
        }
        val nonPrimitiveNumbers: List<Number> = listOf(
            BigDecimal("-1e-400"),
            BigDecimal("1e-400"),
            BigDecimal("0.99999999999999999"),
            BigDecimal("1.00000000000000001"),
            BigDecimal("1"),
            BigInteger.ONE,
            customOne
        )
        for (num in nonPrimitiveNumbers) {
            assertEquals(
                "canbus.light must ignore $num",
                CanLightEvent.Ignore,
                DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = num)
            )
            assertEquals(
                "canbus.light must fall back to valid stateExtra when lightExtra=$num",
                CanLightEvent.SetNight(true),
                DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = num, stateExtra = 1)
            )
            assertEquals(
                "lamplet must ignore $num and fall back to settingsHeadlamp",
                CanLightEvent.SetNight(false),
                DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = num, settingsHeadlamp = 0)
            )
            assertEquals(
                "lamplet must ignore $num when settingsHeadlamp is null",
                CanLightEvent.Ignore,
                DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = num)
            )
            assertEquals(
                "update_theme isNightSnakeExtra=$num must fall back to settingsThemeMode=1 (Day)",
                CanLightEvent.SetNight(false),
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = num, settingsThemeMode = 1)
            )
            assertEquals(
                "update_theme isNightCamelExtra=$num must fall back to settingsThemeMode=2 (Night)",
                CanLightEvent.SetNight(true),
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightCamelExtra = num, settingsThemeMode = 2)
            )
            assertEquals(
                "update_theme themeIntExtra=$num must fall back to settingsThemeMode=1 (Day)",
                CanLightEvent.SetNight(false),
                DayNightController.parseCanLightSignal("xy.android.action.update_theme", themeIntExtra = num, settingsThemeMode = 1)
            )
        }
    }

    // =========================================================================
    // T-7 (TB-1): DayNightController.resolve coordinate edge cases
    // =========================================================================

    @Test
    fun t7_dayNightResolveSolarVsClockCoordinateBoundaries() {
        val validSolarCoords = listOf(
            0.0 to 30.0,     // Equator (non-zero lon)
            51.5 to 0.0,     // Prime Meridian (non-zero lat)
            90.0 to 0.0,     // Exact North Pole
            -90.0 to 0.0,    // Exact South Pole
            55.0 to 180.0,   // Antimeridian +180
            55.0 to -180.0   // Antimeridian -180
        )
        for ((lat, lon) in validSolarCoords) {
            val d = DayNightController.resolve(
                overrideMode = ThemeOverrideMode.AUTO,
                canHeadlightsOn = null,
                latDeg = lat,
                lonDeg = lon,
                utcDayOfYear = 172,
                utcHours = 12.0,
                localHourOfDay = 12
            )
            assertEquals("Expected SOLAR for ($lat, $lon)", ThemeSource.SOLAR, d.source)
        }

        val clockFallbackCoords = listOf(
            -0.0 to -0.0,
            0.0 to 0.0,
            90.0001 to 0.0,
            -90.0001 to 0.0,
            0.0 to 180.0001,
            0.0 to -180.0001
        )
        for ((lat, lon) in clockFallbackCoords) {
            val d = DayNightController.resolve(
                overrideMode = ThemeOverrideMode.AUTO,
                canHeadlightsOn = null,
                latDeg = lat,
                lonDeg = lon,
                utcDayOfYear = 172,
                utcHours = 12.0,
                localHourOfDay = 12
            )
            assertEquals("Expected CLOCK for ($lat, $lon)", ThemeSource.CLOCK, d.source)
            assertFalse(d.isNight)
        }
    }

    // =========================================================================
    // T-8 (TB-2): parseSignalBool else, zero-priority & 32-vs-33 char boundaries
    // =========================================================================

    @Test
    fun t8_parseCanLightSignalStringElseZeroPriorityAndExact32Vs33Len() {
        // parseSignalBool String else branch
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "2", settingsThemeMode = 1)
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "00", settingsThemeMode = 2)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "-1", settingsThemeMode = 2)
        )
        assertEquals(
            CanLightEvent.ReleaseOverride,
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = "-1")
        )

        // Zero primary extra wins over secondary/settings fallback
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 0, stateExtra = 1)
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 0, settingsHeadlamp = 1)
        )

        // Exact 32-char vs 33-char MAX_SIGNAL_EXTRA_LEN boundary
        val exact32Night = " ".repeat(27) + "night"
        val over33Night = " ".repeat(28) + "night"
        assertEquals(32, exact32Night.length)
        assertEquals(33, over33Night.length)
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = exact32Night, settingsThemeMode = 1)
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightSnakeExtra = over33Night, settingsThemeMode = 1)
        )

        val exact32One = " ".repeat(31) + "1"
        val over33One = " ".repeat(32) + "1"
        assertEquals(32, exact32One.length)
        assertEquals(33, over33One.length)
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = exact32One)
        )
        assertEquals(
            CanLightEvent.Ignore,
            DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = over33One)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightCamelExtra = exact32One, settingsThemeMode = 1)
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            DayNightController.parseCanLightSignal("xy.android.action.update_theme", isNightCamelExtra = over33One, settingsThemeMode = 1)
        )
    }

    // =========================================================================
    // T-9 (TB-3): DriverAssistRules finite & exact threshold boundary checks
    // =========================================================================

    @Test
    fun t9_driverAssistRulesNonFiniteCrossBranchAndExactThresholdBoundaries() {
        // Non-finite containerWidthPx and totalDx on drawer open
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(500f, Float.NaN, -120f, 0f, 48f, 40f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(500f, Float.POSITIVE_INFINITY, -120f, 0f, 48f, 40f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(500f, 1280f, Float.NEGATIVE_INFINITY, 0f, 48f, 40f, 80f, false))

        // Non-finite totalDx on drawer close
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(Float.POSITIVE_INFINITY, 0f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(120f, 0f, Float.NaN, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(120f, 0f, Float.POSITIVE_INFINITY, false))

        // Cross-branch non-finite unused threshold still rejected
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(500f, 1280f, -120f, 0f, 48f, Float.NaN, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(500f, 1280f, -120f, 0f, 48f, Float.POSITIVE_INFINITY, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1260f, 1280f, -60f, 0f, 48f, 40f, Float.NaN, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1260f, 1280f, -60f, 0f, 48f, 40f, Float.POSITIVE_INFINITY, false))

        // Exact absDx == bodyThresholdPx vs bodyThresholdPx - 0.1f
        assertTrue(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(500f, 1280f, -80f, 0f, 48f, 40f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(500f, 1280f, -79.9f, 0f, 48f, 40f, 80f, false))
        assertTrue(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(80f, 0f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(79.9f, 0f, 80f, false))
    }

    // =========================================================================
    // T-10 (TB-4): FmRadioPresets 5-token/trailing-comma parse & 874/875/1080/1081
    // =========================================================================

    @Test
    fun t10_fmRadioPresetsFiveTokenTrailingCommaAndExactBandBoundaries() {
        assertEquals(listOf(880, 884, 888, 892), FmRadioPresets.parse("880,884,888,892,999"))
        assertEquals(listOf(880, 884, 888, 892), FmRadioPresets.parse("880,884,888,892,"))
        assertEquals(listOf(880, 884, 888, 892), FmRadioPresets.parse("880|884|888|892|999"))
        assertEquals(listOf(880, 884, 888, 892), FmRadioPresets.parse("880|884|888|892|"))

        val expectedBoundary = listOf(FmRadioPresets.DEFAULTS[0], 875, 1080, FmRadioPresets.DEFAULTS[3])
        assertEquals(expectedBoundary, FmRadioPresets.normalize(listOf(874, 875, 1080, 1081)))
        assertEquals(expectedBoundary, FmRadioPresets.parse("874,875,1080,1081"))

        val mixedBand = listOf(874, 875, 1080, 1081)
        assertEquals(1080, FmRadioPresets.resolveNextPresetTenths(875, mixedBand, forward = true))
        assertEquals(1080, FmRadioPresets.resolveNextPresetTenths(875, mixedBand, forward = false))
        assertEquals(875, FmRadioPresets.resolveNextPresetTenths(1080, mixedBand, forward = true))
        assertEquals(875, FmRadioPresets.resolveNextPresetTenths(1080, mixedBand, forward = false))
        assertNull(FmRadioPresets.resolveNextPresetTenths(950, listOf(874, 1081), forward = true))
    }

    // =========================================================================
    // T-11 (DOM2-6): Bit-exact -0.0 canonicalization in MaintenanceTracker & ServiceSchedule
    // =========================================================================

    @Test
    fun t11_maintenanceAndServiceScheduleCanonicalizeNegativeZeroBitExact() {
        val allNegZero = MaintenanceConfig(
            odometerBaseKm = -0.0,
            serviceStartOdoKm = -0.0,
            grmStartOdoKm = -0.0,
            plugsStartOdoKm = -0.0,
            brakeFluidStartOdoKm = -0.0
        )

        val sanitized = MaintenanceTracker.sanitizeConfig(allNegZero)
        assertEquals(MaintenanceConfig(), sanitized)
        assertPositiveZero(sanitized.odometerBaseKm, "sanitized.odometerBaseKm")
        assertPositiveZero(sanitized.serviceStartOdoKm, "sanitized.serviceStartOdoKm")
        assertPositiveZero(sanitized.grmStartOdoKm, "sanitized.grmStartOdoKm")
        assertPositiveZero(sanitized.plugsStartOdoKm, "sanitized.plugsStartOdoKm")
        assertPositiveZero(sanitized.brakeFluidStartOdoKm, "sanitized.brakeFluidStartOdoKm")

        val status = MaintenanceTracker.computeStatus(allNegZero, gpsAccumulatedKm = -0.0, totalEngineSeconds = 0L)
        assertPositiveZero(status.totalOdometerKm, "status.totalOdometerKm")
        assertPositiveZero(status.serviceDoneKm, "status.serviceDoneKm")
        assertPositiveZero(status.serviceDoneHours, "status.serviceDoneHours")
        assertPositiveZero(status.progressFraction, "status.progressFraction")

        val items = ServiceSchedule.computeItems(allNegZero, gpsAccumulatedKm = -0.0, totalEngineSeconds = 0L)
        assertEquals(4, items.size)
        for (item in items) {
            assertPositiveZero(item.doneKm, "${item.kind}.doneKm")
            assertPositiveZero(item.progressFraction, "${item.kind}.progressFraction")
        }

        val afterDisplayOdo = MaintenanceTracker.withDisplayedOdometerKm(allNegZero, gpsAccumulatedKm = -0.0, desiredDisplayedOdoKm = -0.0)
        assertEquals(MaintenanceConfig(), afterDisplayOdo)
        assertPositiveZero(afterDisplayOdo.odometerBaseKm, "afterDisplayOdo.odometerBaseKm")
        assertPositiveZero(afterDisplayOdo.serviceStartOdoKm, "afterDisplayOdo.serviceStartOdoKm")
        assertPositiveZero(afterDisplayOdo.grmStartOdoKm, "afterDisplayOdo.grmStartOdoKm")
        assertPositiveZero(afterDisplayOdo.plugsStartOdoKm, "afterDisplayOdo.plugsStartOdoKm")
        assertPositiveZero(afterDisplayOdo.brakeFluidStartOdoKm, "afterDisplayOdo.brakeFluidStartOdoKm")

        val afterOilDone = MaintenanceTracker.withServiceDoneKm(allNegZero, gpsAccumulatedKm = -0.0, alreadyDrivenKm = -0.0)
        assertEquals(MaintenanceConfig(), afterOilDone)
        assertPositiveZero(afterOilDone.odometerBaseKm, "afterOilDone.odometerBaseKm")
        assertPositiveZero(afterOilDone.serviceStartOdoKm, "afterOilDone.serviceStartOdoKm")

        for (kind in MaintenanceItemKind.entries) {
            val afterItemDone = ServiceSchedule.withItemDoneKm(allNegZero, kind, gpsAccumulatedKm = -0.0, alreadyDrivenKm = -0.0)
            assertEquals("withItemDoneKm($kind) must equal canonical defaults", MaintenanceConfig(), afterItemDone)
            assertPositiveZero(afterItemDone.odometerBaseKm, "$kind.odometerBaseKm")
            assertPositiveZero(afterItemDone.serviceStartOdoKm, "$kind.serviceStartOdoKm")
            assertPositiveZero(afterItemDone.grmStartOdoKm, "$kind.grmStartOdoKm")
            assertPositiveZero(afterItemDone.plugsStartOdoKm, "$kind.plugsStartOdoKm")
            assertPositiveZero(afterItemDone.brakeFluidStartOdoKm, "$kind.brakeFluidStartOdoKm")
        }
    }

    // =========================================================================
    // T-12 (TB-5): Base-lift isolation, Unicode date digits, ±Inf no-op & warning thresholds
    // =========================================================================

    @Test
    fun t12_baseLiftIsolationUnicodeDateDigitsInfinityNoOpsAndWarningThresholds() {
        val gpsKm = 500.0
        val cfg = MaintenanceConfig(
            odometerBaseKm = 1_000.0,
            serviceStartOdoKm = 1_200.0,    // done = 300
            grmStartOdoKm = 1_100.0,        // done = 400
            plugsStartOdoKm = 1_300.0,      // done = 200
            brakeFluidStartOdoKm = 1_400.0  // done = 100
        )

        // Base-lift isolation for OIL (gpsAccumulatedKm = 500.0)
        val afterOilLift = MaintenanceTracker.withServiceDoneKm(cfg, gpsKm, alreadyDrivenKm = 4_000.0)
        val oilItems = ServiceSchedule.computeItems(afterOilLift, gpsKm, 0L).associateBy { it.kind }
        assertEquals(4_000.0, oilItems.getValue(MaintenanceItemKind.OIL).doneKm, 1e-6)
        assertEquals(400.0, oilItems.getValue(MaintenanceItemKind.GRM).doneKm, 1e-6)
        assertEquals(200.0, oilItems.getValue(MaintenanceItemKind.PLUGS_FILTERS).doneKm, 1e-6)
        assertEquals(100.0, oilItems.getValue(MaintenanceItemKind.BRAKE_FLUID).doneKm, 1e-6)

        // Base-lift isolation for GRM (gpsAccumulatedKm = 500.0)
        val afterGrmLift = ServiceSchedule.withItemDoneKm(cfg, MaintenanceItemKind.GRM, gpsKm, alreadyDrivenKm = 10_000.0)
        val grmItems = ServiceSchedule.computeItems(afterGrmLift, gpsKm, 0L).associateBy { it.kind }
        assertEquals(10_000.0, grmItems.getValue(MaintenanceItemKind.GRM).doneKm, 1e-6)
        assertEquals(300.0, grmItems.getValue(MaintenanceItemKind.OIL).doneKm, 1e-6)
        assertEquals(200.0, grmItems.getValue(MaintenanceItemKind.PLUGS_FILTERS).doneKm, 1e-6)
        assertEquals(100.0, grmItems.getValue(MaintenanceItemKind.BRAKE_FLUID).doneKm, 1e-6)

        // Non-ASCII Unicode digits rejected by parseDateDigitsToEpochDay
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("\u0661\u0665\u0660\u0666\u0662\u0660\u0662\u0666"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("\uFF11\uFF15\uFF10\uFF16\uFF12\uFF10\uFF12\uFF16"))
        assertNull(ServiceSchedule.parseDateDigitsToEpochDay("1506202\u0666"))
        assertNotNull(ServiceSchedule.parseDateDigitsToEpochDay("15062026"))

        // Non-finite ±Inf inputs are pure no-ops (returning sanitized config)
        val safeCfg = MaintenanceTracker.sanitizeConfig(cfg)
        assertEquals(safeCfg, MaintenanceTracker.withServiceDoneKm(cfg, gpsKm, Double.POSITIVE_INFINITY))
        assertEquals(safeCfg, MaintenanceTracker.withServiceDoneKm(cfg, gpsKm, Double.NEGATIVE_INFINITY))
        assertEquals(safeCfg, MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsKm, Double.NEGATIVE_INFINITY))
        assertEquals(safeCfg, MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsKm, Double.POSITIVE_INFINITY))
        assertEquals(safeCfg, ServiceSchedule.withItemDoneKm(cfg, MaintenanceItemKind.GRM, gpsKm, Double.POSITIVE_INFINITY))
        assertEquals(safeCfg, ServiceSchedule.withItemDoneKm(cfg, MaintenanceItemKind.GRM, gpsKm, Double.NEGATIVE_INFINITY))

        // Exact default warning thresholds: GRM (3000.0 vs 3000.1), PLUGS & BRAKE_FLUID (2000.0 vs 2000.1)
        val grmWarnCfg = MaintenanceConfig(odometerBaseKm = 57_000.0)
        val grmOkCfg = MaintenanceConfig(odometerBaseKm = 56_999.9)
        assertEquals(
            ServiceAlertLevel.WARNING,
            ServiceSchedule.computeItems(grmWarnCfg, 0.0, 0L).first { it.kind == MaintenanceItemKind.GRM }.alertLevel
        )
        assertEquals(
            ServiceAlertLevel.OK,
            ServiceSchedule.computeItems(grmOkCfg, 0.0, 0L).first { it.kind == MaintenanceItemKind.GRM }.alertLevel
        )

        val plugsWarnCfg = MaintenanceConfig(odometerBaseKm = 28_000.0)
        val plugsOkCfg = MaintenanceConfig(odometerBaseKm = 27_999.9)
        assertEquals(
            ServiceAlertLevel.WARNING,
            ServiceSchedule.computeItems(plugsWarnCfg, 0.0, 0L).first { it.kind == MaintenanceItemKind.PLUGS_FILTERS }.alertLevel
        )
        assertEquals(
            ServiceAlertLevel.OK,
            ServiceSchedule.computeItems(plugsOkCfg, 0.0, 0L).first { it.kind == MaintenanceItemKind.PLUGS_FILTERS }.alertLevel
        )

        val brakeWarnCfg = MaintenanceConfig(odometerBaseKm = 38_000.0)
        val brakeOkCfg = MaintenanceConfig(odometerBaseKm = 37_999.9)
        assertEquals(
            ServiceAlertLevel.WARNING,
            ServiceSchedule.computeItems(brakeWarnCfg, 0.0, 0L).first { it.kind == MaintenanceItemKind.BRAKE_FLUID }.alertLevel
        )
        assertEquals(
            ServiceAlertLevel.OK,
            ServiceSchedule.computeItems(brakeOkCfg, 0.0, 0L).first { it.kind == MaintenanceItemKind.BRAKE_FLUID }.alertLevel
        )
    }

    // =========================================================================
    // T-13 (DOM2-7): Bounded dedup encode/encodeList & trimmed decode
    // =========================================================================

    @Test
    fun t13_widgetEncodeAndEncodeListBoundedFirstWinsAndDecodeTrimsWhitespace() {
        val uniqueFirstTen = WidgetType.entries.reversed().mapIndexed { idx, type ->
            WidgetSlotConfig(type, visible = idx % 2 == 0, size = WidgetSize.L)
        }
        val floodedSlots = List(200) { i ->
            if (i < uniqueFirstTen.size) {
                uniqueFirstTen[i]
            } else {
                WidgetSlotConfig(WidgetType.entries[i % WidgetType.entries.size], visible = false, size = WidgetSize.S)
            }
        }
        val encodedSlots = WidgetLayoutEngine.encode(floodedSlots)
        assertTrue(
            "Encoded layout length ${encodedSlots.length} must be <= ${WidgetLayoutEngine.MAX_ENCODED_LEN}",
            encodedSlots.length <= WidgetLayoutEngine.MAX_ENCODED_LEN
        )
        assertEquals(uniqueFirstTen, WidgetLayoutEngine.decode(encodedSlots, LauncherSkin.AMBIENT_HORIZON))

        val firstFourMetrics = listOf(
            ObdMetricKind.OBD_SPEED,
            ObdMetricKind.THROTTLE_POS,
            ObdMetricKind.INTAKE_MAP,
            ObdMetricKind.TIMING_ADVANCE
        )
        val floodedMetrics = List(60) { i -> firstFourMetrics[i % firstFourMetrics.size] }
        val encodedList = WidgetMetricsEngine.encodeList(floodedMetrics)
        assertTrue("Encoded metrics length ${encodedList.length} must be <= 512", encodedList.length <= 512)
        assertEquals(
            firstFourMetrics,
            WidgetMetricsEngine.decodeList(
                encodedList,
                WidgetPrefs.OBD_GAUGE_SLOT_COUNT,
                WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
                ObdMetricKind.entries
            )
        )

        // Whitespace and newline padded layout string trims cleanly
        val decodedPadded = WidgetLayoutEngine.decode(" RADIO:1:L ; MEDIA: 1 :S\n", LauncherSkin.AMBIENT_HORIZON)
        assertEquals(WidgetSlotConfig(WidgetType.RADIO, visible = true, size = WidgetSize.L), decodedPadded[0])
        assertEquals(WidgetSlotConfig(WidgetType.MEDIA, visible = true, size = WidgetSize.S), decodedPadded[1])
        assertEquals(WidgetType.entries.size, decodedPadded.size)
        assertEquals(WidgetType.entries.toSet(), decodedPadded.map { it.type }.toSet())
    }

    // =========================================================================
    // T-14 (TB-7): WidgetLayoutEngine 64-token boundary & moveWithinGroup edge cases
    // =========================================================================

    @Test
    fun t14_widgetLayoutDecode64TokenBoundaryAndMoveWithinGroupEdgeCases() {
        // 64th token (index 63) is preserved; 65th token (index 64) is ignored
        val raw64th = "BAD;".repeat(63) + "RADIO:1:L;EXTRA"
        val decoded64th = WidgetLayoutEngine.decode(raw64th, LauncherSkin.AMBIENT_HORIZON)
        assertEquals(WidgetSlotConfig(WidgetType.RADIO, visible = true, size = WidgetSize.L), decoded64th[0])
        assertEquals(10, decoded64th.size)

        val raw65th = "BAD;".repeat(64) + "RADIO:1:L"
        val decoded65th = WidgetLayoutEngine.decode(raw65th, LauncherSkin.AMBIENT_HORIZON)
        assertEquals(WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON), decoded65th)

        // moveWithinGroup with neighborType absent from slots is a no-op
        val partialSlots = listOf(
            WidgetSlotConfig(WidgetType.MAP_3D, visible = true, size = WidgetSize.L),
            WidgetSlotConfig(WidgetType.MEDIA, visible = true, size = WidgetSize.M)
        )
        assertEquals(
            partialSlots,
            WidgetLayoutEngine.moveWithinGroup(
                slots = partialSlots,
                type = WidgetType.MAP_3D,
                groupTypes = listOf(WidgetType.MAP_3D, WidgetType.RADIO),
                delta = +1
            )
        )

        // moveWithinGroup with duplicate groupTypes [MAP_3D, MAP_3D] is a safe no-op
        val defaults = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        assertEquals(
            defaults,
            WidgetLayoutEngine.moveWithinGroup(
                slots = defaults,
                type = WidgetType.MAP_3D,
                groupTypes = listOf(WidgetType.MAP_3D, WidgetType.MAP_3D),
                delta = +1
            )
        )
    }

    // =========================================================================
    // T-15 (TB-8): Speedometer GPS + OBD_DIST_DTC PID demand & 16-token decodeList boundary
    // =========================================================================

    @Test
    fun t15_widgetMetricsSpeedometerGpsWithObdDistDtcSubMetricAnd16TokenBoundary() {
        val pids = WidgetMetricsEngine.computeRequestedObdPids(
            visibleWidgets = setOf(WidgetType.SPEEDOMETER),
            widgetPrefs = WidgetPrefs(
                speedSource = SpeedSource.GPS,
                speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC
            )
        )
        assertTrue("OBD_DIST_DTC sub-metric must demand DIST_SINCE_DTC", ObdPid.DIST_SINCE_DTC in pids)
        assertFalse("GPS speedSource must not demand VEHICLE_SPEED", ObdPid.VEHICLE_SPEED in pids)
        assertTrue(ObdPid.ENGINE_RPM in pids && ObdPid.MIL_STATUS in pids)

        // 16th token (index 15) is decoded at slot 0; 17th token (index 16) is dropped
        val raw16th = "BAD,".repeat(15) + "OBD_SPEED,EXTRA"
        val dec16th = WidgetMetricsEngine.decodeList(
            raw16th,
            WidgetPrefs.OBD_GAUGE_SLOT_COUNT,
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            ObdMetricKind.entries
        )
        assertEquals(ObdMetricKind.OBD_SPEED, dec16th[0])
        assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, dec16th.size)
        assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, dec16th.toSet().size)

        val raw17th = "BAD,".repeat(16) + "OBD_SPEED"
        val dec17th = WidgetMetricsEngine.decodeList(
            raw17th,
            WidgetPrefs.OBD_GAUGE_SLOT_COUNT,
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            ObdMetricKind.entries
        )
        assertEquals(WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, dec17th)
    }
}
