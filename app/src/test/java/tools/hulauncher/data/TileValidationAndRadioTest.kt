package tools.hulauncher.data

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.MbtilesReader
import tools.hulauncher.data.MbtilesStorage
import tools.hulauncher.data.NightTileTinter
import tools.hulauncher.data.NoMediaEnsureResult
import tools.hulauncher.data.OsmTileBackoffGate
import tools.hulauncher.data.OsmTileHttpClient
import tools.hulauncher.data.TileDiskCache
import tools.hulauncher.data.TilePaletteGate
import tools.hulauncher.data.TileRepository
import tools.hulauncher.data.WeatherRepository
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.TileValidation
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.RadioServiceCommand
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.RadioSyncBroadcast
import tools.hulauncher.service.RadioTerminateBroadcast
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.PriorityQueue
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

class TileValidationAndRadioTest {

    // =========================================================================
    // Independent ISO 15948 (PNG) & RFC 6386 / RIFF (WebP VP8/VP8L/VP8X) builders
    // =========================================================================

    private fun writeBe32(dst: ByteArray, off: Int, value: Int) {
        dst[off] = ((value ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((value ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((value ushr 8) and 0xFF).toByte()
        dst[off + 3] = (value and 0xFF).toByte()
    }

    private fun writeLe16(dst: ByteArray, off: Int, value: Int) {
        dst[off] = (value and 0xFF).toByte()
        dst[off + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeLe24(dst: ByteArray, off: Int, value: Int) {
        dst[off] = (value and 0xFF).toByte()
        dst[off + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((value ushr 16) and 0xFF).toByte()
    }

    private fun writeLe32(dst: ByteArray, off: Int, value: Int) {
        dst[off] = (value and 0xFF).toByte()
        dst[off + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    /** Independent ISO 15948 PNG header + IHDR builder. */
    private fun buildIsoPng(totalSize: Int, width: Int = 256, height: Int = 256): ByteArray {
        val out = ByteArray(totalSize)
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        sig.copyInto(out, 0, 0, minOf(sig.size, totalSize))
        if (totalSize >= 24) {
            writeBe32(out, 8, 13) // IHDR data length = 13 bytes
            out[12] = 'I'.code.toByte()
            out[13] = 'H'.code.toByte()
            out[14] = 'D'.code.toByte()
            out[15] = 'R'.code.toByte()
            writeBe32(out, 16, width)
            writeBe32(out, 20, height)
        }
        if (totalSize >= 29) {
            out[24] = 8; out[25] = 6; out[26] = 0; out[27] = 0; out[28] = 0
        }
        if (totalSize >= 33) {
            val ihdrCrc = java.util.zip.CRC32().apply { update(out, 12, 17) }.value.toInt()
            writeBe32(out, 29, ihdrCrc)
        }
        if (totalSize >= 57) {
            val idatLen = totalSize - 57
            writeBe32(out, 33, idatLen)
            out[37] = 'I'.code.toByte(); out[38] = 'D'.code.toByte(); out[39] = 'A'.code.toByte(); out[40] = 'T'.code.toByte()
            val idatCrc = java.util.zip.CRC32().apply { update(out, 37, 4 + idatLen) }.value.toInt()
            writeBe32(out, 41 + idatLen, idatCrc)
            val iendOff = totalSize - 12
            writeBe32(out, iendOff, 0)
            out[iendOff + 4] = 'I'.code.toByte(); out[iendOff + 5] = 'E'.code.toByte(); out[iendOff + 6] = 'N'.code.toByte(); out[iendOff + 7] = 'D'.code.toByte()
            writeBe32(out, iendOff + 8, 0xAE426082.toInt())
        }
        return out
    }

    /** Independent RFC 6386 WebP VP8 (lossy keyframe) bitstream container builder. */
    private fun buildWebpVp8(
        totalSize: Int,
        width: Int = 256,
        height: Int = 256,
        keyframe: Boolean = true,
        horizScale: Int = 0,
        vertScale: Int = 0
    ): ByteArray {
        val out = ByteArray(totalSize)
        val riff = "RIFF".toByteArray(StandardCharsets.US_ASCII)
        val webp = "WEBP".toByteArray(StandardCharsets.US_ASCII)
        val vp8 = "VP8 ".toByteArray(StandardCharsets.US_ASCII)
        if (totalSize >= 4) riff.copyInto(out, 0)
        if (totalSize >= 8) writeLe32(out, 4, (totalSize - 8).coerceAtLeast(0))
        if (totalSize >= 12) webp.copyInto(out, 8)
        if (totalSize >= 16) vp8.copyInto(out, 12)
        if (totalSize >= 20) {
            val rawChunk = (totalSize - 20).coerceAtLeast(0)
            writeLe32(out, 16, rawChunk - (rawChunk and 1))
        }
        if (totalSize >= 30) {
            // 3-byte uncompressed data chunk frame tag: bit 0 = 0 for keyframe, bit 4 = show_frame, bits 5..23 = first_part_size (1)
            out[20] = if (keyframe) 0x30.toByte() else 0x31.toByte()
            out[21] = 0x00
            out[22] = 0x00
            // RFC 6386 §9.1 keyframe 3-byte start code 0x9D 0x01 0x2A
            out[23] = 0x9D.toByte()
            out[24] = 0x01
            out[25] = 0x2A
            // 16-bit LE: lower 14 bits = dimension, upper 2 bits = scale
            writeLe16(out, 26, (width and 0x3FFF) or ((horizScale and 0x03) shl 14))
            writeLe16(out, 28, (height and 0x3FFF) or ((vertScale and 0x03) shl 14))
        }
        return out
    }

    /** Independent WebP VP8L (lossless) container builder per Google WebP Lossless Bitstream Spec. */
    private fun buildWebpVp8l(
        totalSize: Int,
        width: Int = 256,
        height: Int = 256,
        alphaUsed: Boolean = false,
        version: Int = 0
    ): ByteArray {
        val out = ByteArray(totalSize)
        if (totalSize >= 4) "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
        if (totalSize >= 8) writeLe32(out, 4, (totalSize - 8).coerceAtLeast(0))
        if (totalSize >= 12) "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 8)
        if (totalSize >= 16) "VP8L".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 12)
        if (totalSize >= 20) {
            val rawChunk = (totalSize - 20).coerceAtLeast(0)
            writeLe32(out, 16, rawChunk - (rawChunk and 1))
        }
        if (totalSize >= 25) {
            out[20] = 0x2F // VP8L signature byte
            val packed = ((width - 1) and 0x3FFF) or
                (((height - 1) and 0x3FFF) shl 14) or
                ((if (alphaUsed) 1 else 0) shl 28) or
                ((version and 0x07) shl 29)
            writeLe32(out, 21, packed)
        }
        return out
    }

    /** Independent WebP VP8X (extended canvas) container builder per Google WebP Container Spec. */
    private fun buildWebpVp8x(
        totalSize: Int,
        width: Int = 256,
        height: Int = 256,
        flags: Int = 0x10
    ): ByteArray {
        val out = ByteArray(totalSize)
        if (totalSize >= 4) "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
        if (totalSize >= 8) writeLe32(out, 4, (totalSize - 8).coerceAtLeast(0))
        if (totalSize >= 12) "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 8)
        if (totalSize >= 16) "VP8X".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 12)
        if (totalSize >= 20) writeLe32(out, 16, 10) // VP8X chunk payload is strictly 10 bytes
        if (totalSize >= 30) {
            out[20] = (flags and 0xFF).toByte()
            writeLe24(out, 24, width - 1)
            writeLe24(out, 27, height - 1)
        }
        if (totalSize >= 46 && (flags and 0x02) == 0) {
            val rawSub = totalSize - 38
            val pad = rawSub and 1
            "VP8L".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 30)
            writeLe32(out, 34, rawSub - pad)
            out[38] = 0x2F
            val packed = ((width - 1) and 0x3FFF) or (((height - 1) and 0x3FFF) shl 14)
            writeLe32(out, 39, packed)
        }
        return out
    }

    // =========================================================================
    // Independent Pure-JVM SQLite3 Binary Format Reader (SQLite File Format §1-2)
    // Used as an independent binary oracle against real assets/map/siberia_base.mbtiles
    // =========================================================================

    private class IndependentSqlite3Reader(private val data: ByteArray) {
        val pageSize: Int
        val pageCount: Int
        val usableSize: Int
        val encoding: Int
        val schemaFormat: Int
        val freelistTrunkPage: Int

        init {
            require(data.size >= 100) { "SQLite3 file shorter than 100-byte header" }
            val magic = String(data, 0, 16, StandardCharsets.US_ASCII)
            require(magic == "SQLite format 3\u0000") { "Invalid SQLite3 header magic: $magic" }
            val rawPgSize = u16(16)
            pageSize = if (rawPgSize == 1) 65_536 else rawPgSize
            require(pageSize in 512..65_536 && (pageSize and (pageSize - 1)) == 0) { "Invalid pageSize=$pageSize" }
            val reserved = data[20].toInt() and 0xFF
            usableSize = pageSize - reserved
            require(usableSize >= 480) { "Invalid usableSize=$usableSize" }
            pageCount = u32(28).toInt()
            require(pageCount > 0 && pageCount.toLong() * pageSize.toLong() == data.size.toLong()) {
                "Page count ($pageCount) * pageSize ($pageSize) != file length (${data.size})"
            }
            freelistTrunkPage = u32(32).toInt()
            schemaFormat = u32(44).toInt()
            require(schemaFormat in 1..4) { "Invalid schemaFormat=$schemaFormat" }
            encoding = u32(56).toInt()
            require(encoding == 1) { "Expected UTF-8 encoding (1), got $encoding" }
        }

        private fun u16(off: Int): Int =
            ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

        private fun u32(off: Int): Long =
            ((data[off].toLong() and 0xFF) shl 24) or
                ((data[off + 1].toLong() and 0xFF) shl 16) or
                ((data[off + 2].toLong() and 0xFF) shl 8) or
                (data[off + 3].toLong() and 0xFF)

        private fun readVarint(buf: ByteArray, start: Int): Pair<Long, Int> {
            var value = 0L
            for (i in 0 until 8) {
                val b = buf[start + i].toInt() and 0xFF
                value = (value shl 7) or (b and 0x7F).toLong()
                if ((b and 0x80) == 0) return value to (start + i + 1)
            }
            val last = buf[start + 8].toInt() and 0xFF
            value = (value shl 8) or last.toLong()
            return value to (start + 9)
        }

        /** Traverses a table B-tree rooted at [rootPage], asserting structural B-tree integrity & monotonic rowids. */
        fun scanTable(rootPage: Int, onRow: (rowid: Long, cols: List<Any?>) -> Unit) {
            val visitedPages = HashSet<Int>()
            var lastRowId = Long.MIN_VALUE
            var hasSeenRow = false

            fun visitPage(pageNo: Int) {
                require(pageNo in 1..pageCount) { "B-tree page out of bounds: $pageNo" }
                require(visitedPages.add(pageNo)) { "Cycle detected in B-tree at page $pageNo" }
                val pageBase = (pageNo - 1) * pageSize
                val hdrOff = pageBase + if (pageNo == 1) 100 else 0
                val pageType = data[hdrOff].toInt() and 0xFF
                val cellCount = u16(hdrOff + 3)

                when (pageType) {
                    0x05 -> { // Interior table B-tree page
                        val rightMostChild = u32(hdrOff + 8).toInt()
                        val ptrArrayStart = hdrOff + 12
                        for (i in 0 until cellCount) {
                            val cellRel = u16(ptrArrayStart + i * 2)
                            require(cellRel in (hdrOff - pageBase + 12) until usableSize) {
                                "Interior cell offset out of bounds: page=$pageNo cell=$i rel=$cellRel"
                            }
                            val leftChild = u32(pageBase + cellRel).toInt()
                            visitPage(leftChild)
                        }
                        visitPage(rightMostChild)
                    }
                    0x0D -> { // Leaf table B-tree page
                        val ptrArrayStart = hdrOff + 8
                        for (i in 0 until cellCount) {
                            val cellRel = u16(ptrArrayStart + i * 2)
                            require(cellRel in (hdrOff - pageBase + 8) until usableSize) {
                                "Leaf cell offset out of bounds: page=$pageNo cell=$i rel=$cellRel"
                            }
                            val pos = pageBase + cellRel
                            val (payloadLenLong, p1) = readVarint(data, pos)
                            val payloadLen = payloadLenLong.toInt()
                            require(payloadLen >= 0) { "Negative payload length $payloadLen" }
                            val (rowid, p2) = readVarint(data, p1)
                            if (hasSeenRow) {
                                require(rowid > lastRowId) { "Non-monotonic rowid: $rowid <= $lastRowId" }
                            }
                            lastRowId = rowid
                            hasSeenRow = true

                            val payload = readCellPayload(p2, payloadLen)
                            val cols = parseRecord(payload)
                            onRow(rowid, cols)
                        }
                    }
                    else -> error("Unexpected table B-tree page type 0x${pageType.toString(16)} at page $pageNo")
                }
            }

            visitPage(rootPage)
        }

        private fun readCellPayload(localStart: Int, payloadLen: Int): ByteArray {
            val u = usableSize
            val x = u - 35
            if (payloadLen <= x) {
                return data.copyOfRange(localStart, localStart + payloadLen)
            }
            val m = ((u - 12) * 32 / 255) - 23
            val k = m + ((payloadLen - m) % (u - 4))
            val localBytes = if (k <= x) k else m
            val out = ByteArray(payloadLen)
            data.copyInto(out, 0, localStart, localStart + localBytes)
            var written = localBytes
            var overflowPage = u32(localStart + localBytes).toInt()
            val visitedOverflow = HashSet<Int>()
            while (written < payloadLen) {
                require(overflowPage in 1..pageCount) { "Invalid overflow page $overflowPage" }
                require(visitedOverflow.add(overflowPage)) { "Cycle in overflow chain at page $overflowPage" }
                val ovBase = (overflowPage - 1) * pageSize
                val nextOv = u32(ovBase).toInt()
                val chunk = minOf(payloadLen - written, u - 4)
                data.copyInto(out, written, ovBase + 4, ovBase + 4 + chunk)
                written += chunk
                overflowPage = nextOv
            }
            require(overflowPage == 0) { "Trailing overflow page pointer $overflowPage after full payload read" }
            return out
        }

        private fun parseRecord(payload: ByteArray): List<Any?> {
            val (headerSizeLong, p0) = readVarint(payload, 0)
            val headerSize = headerSizeLong.toInt()
            require(headerSize in 1..payload.size) { "Invalid record headerSize=$headerSize" }
            val serialTypes = ArrayList<Long>()
            var hPos = p0
            while (hPos < headerSize) {
                val (st, next) = readVarint(payload, hPos)
                serialTypes += st
                hPos = next
            }
            require(hPos == headerSize) { "Record header overrun: $hPos != $headerSize" }

            val cols = ArrayList<Any?>(serialTypes.size)
            var bPos = headerSize
            for (st in serialTypes) {
                when {
                    st == 0L -> cols += null
                    st == 1L -> {
                        cols += payload[bPos].toLong()
                        bPos += 1
                    }
                    st == 2L -> {
                        val v = ((payload[bPos].toInt() shl 8) or (payload[bPos + 1].toInt() and 0xFF)).toLong()
                        cols += v
                        bPos += 2
                    }
                    st == 3L -> {
                        val v = ((payload[bPos].toInt() shl 16) or
                            ((payload[bPos + 1].toInt() and 0xFF) shl 8) or
                            (payload[bPos + 2].toInt() and 0xFF)).toLong()
                        cols += v
                        bPos += 3
                    }
                    st == 4L -> {
                        val v = ((payload[bPos].toInt() shl 24) or
                            ((payload[bPos + 1].toInt() and 0xFF) shl 16) or
                            ((payload[bPos + 2].toInt() and 0xFF) shl 8) or
                            (payload[bPos + 3].toInt() and 0xFF)).toLong()
                        cols += v
                        bPos += 4
                    }
                    st == 5L -> {
                        var v = payload[bPos].toLong()
                        for (j in 1 until 6) v = (v shl 8) or (payload[bPos + j].toLong() and 0xFF)
                        cols += v
                        bPos += 6
                    }
                    st == 6L -> {
                        var v = 0L
                        for (j in 0 until 8) v = (v shl 8) or (payload[bPos + j].toLong() and 0xFF)
                        cols += v
                        bPos += 8
                    }
                    st == 7L -> {
                        var bits = 0L
                        for (j in 0 until 8) bits = (bits shl 8) or (payload[bPos + j].toLong() and 0xFF)
                        cols += java.lang.Double.longBitsToDouble(bits)
                        bPos += 8
                    }
                    st == 8L -> cols += 0L
                    st == 9L -> cols += 1L
                    st >= 12L && (st and 1L) == 0L -> {
                        val len = ((st - 12L) / 2L).toInt()
                        cols += payload.copyOfRange(bPos, bPos + len)
                        bPos += len
                    }
                    st >= 13L && (st and 1L) == 1L -> {
                        val len = ((st - 13L) / 2L).toInt()
                        cols += String(payload, bPos, len, StandardCharsets.UTF_8)
                        bPos += len
                    }
                    else -> error("Reserved SQLite serial type: $st")
                }
            }
            require(bPos == payload.size) { "Record body overrun: $bPos != ${payload.size}" }
            return cols
        }
    }

    private class FakeCacheContext(private val cacheRoot: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = cacheRoot
        override fun getFilesDir(): File = cacheRoot
    }

    // =========================================================================
    // 1. TileValidation: Independent Binary Format & OOM-Bomb Fuzzer
    // =========================================================================

    @Test
    fun tileValidationBinaryBoundariesTruncationAtEveryByteAndOomBombRejection() {
        // 1a. PNG exact dimension & size boundaries (1..1024 px, 501..1,048,576 B)
        for ((w, h) in listOf(1 to 1, 256 to 256, 512 to 512, 1024 to 1, 1 to 1024, 1024 to 1024)) {
            val png = buildIsoPng(1_024, w, h)
            val packed = TileValidation.parseValidTileDimensions(png)
            assertTrue("PNG ${w}x${h} must pass", packed >= 0L)
            assertEquals(w, TileValidation.unpackWidth(packed))
            assertEquals(h, TileValidation.unpackHeight(packed))
            assertTrue(TileValidation.isValidPngTile(png))
            assertTrue(TileValidation.isValidTile(png))
            assertFalse("PNG must never pass WebP-only check", TileValidation.isValidWebpTile(png))
        }
        // PNG size exact boundaries (67..1MiB) & online OSM throttle stubs (offline isValidTile allows valid PNGs)
        assertFalse(TileValidation.isValidPngTile(null))
        assertFalse(TileValidation.isValidPngTile(buildIsoPng(TileValidation.MIN_VALID_PNG_BYTES - 1)))
        assertTrue(TileValidation.isValidPngTile(buildIsoPng(TileValidation.MIN_VALID_PNG_BYTES)))
        assertTrue(TileValidation.isValidPngTile(buildIsoPng(501)))
        assertTrue(TileValidation.isValidPngTile(buildIsoPng(TileValidation.MAX_TILE_BYTES)))
        assertFalse(TileValidation.isValidPngTile(buildIsoPng(TileValidation.MAX_TILE_BYTES + 1)))
        // BUG-100: Legitimate PNGs of sizes 2049/6725/6987 must NOT be falsely rejected by byte length alone
        for (stubSize in listOf(2049, 6725, 6987)) {
            assertTrue("Genuine PNG of $stubSize B must pass online (BUG-100 SHA-256 stub match)", TileValidation.isValidPngTile(buildIsoPng(stubSize)))
            assertTrue("Offline validator must accept valid PNG of $stubSize B", TileValidation.isValidTile(buildIsoPng(stubSize)))
        }
        // PNG OOM bombs & invalid dimensions
        for ((w, h) in listOf(0 to 256, 256 to 0, -1 to 256, 256 to -1, Int.MIN_VALUE to 256, 1025 to 256, 256 to 1025, 16384 to 16384)) {
            assertEquals(-1L, TileValidation.parsePngDimensions(buildIsoPng(1_024, w, h)))
            assertFalse(TileValidation.isValidTile(buildIsoPng(1_024, w, h)))
        }
        assertTrue(TileValidation.hasValidPngDimensions(buildIsoPng(1_024, 256, 256), maxDim = 256))
        assertFalse(TileValidation.hasValidPngDimensions(buildIsoPng(1_024, 257, 256), maxDim = 256))
        assertFalse(TileValidation.hasValidPngDimensions(buildIsoPng(1_024, 256, 257), maxDim = 256))

        // 1b. WebP VP8, VP8L, VP8X exact boundaries (1..512 px, 25/30..1,048,576 B)
        for ((w, h) in listOf(1 to 1, 256 to 256, 512 to 1, 1 to 512, 512 to 512)) {
            val samples = listOf(
                buildWebpVp8(512, w, h, horizScale = 2, vertScale = 3),
                buildWebpVp8l(512, w, h, alphaUsed = true, version = 0),
                buildWebpVp8l(26, w, h, alphaUsed = false, version = 0), // exact RFC 9649 odd-padded VP8L min=26
                buildWebpVp8x(512, w, h)
            )
            for (webp in samples) {
                val packed = TileValidation.parseValidTileDimensions(webp)
                assertTrue("WebP ${w}x${h} (len=${webp.size}) must pass", packed >= 0L)
                assertEquals(w, TileValidation.unpackWidth(packed))
                assertEquals(h, TileValidation.unpackHeight(packed))
                assertTrue(TileValidation.isValidWebpTile(webp))
                assertTrue(TileValidation.hasValidWebpDimensions(webp))
                assertFalse("WebP must never pass PNG-only check", TileValidation.isValidPngTile(webp))
            }
        }
        // WebP exact MAX_TILE_BYTES boundary & non-rejection of OSM PNG stub sizes
        assertTrue(TileValidation.isValidTile(buildWebpVp8(TileValidation.MAX_TILE_BYTES, 256, 256)))
        assertFalse(TileValidation.isValidTile(buildWebpVp8(TileValidation.MAX_TILE_BYTES + 1, 256, 256)))
        // RFC 9649 WebP containers with even total byte sizes are accepted (odd unpadded RIFF chunks are strictly rejected)
        for (stubSize in listOf(2049, 6725, 6987)) {
            assertFalse("Unpadded odd RIFF WebP of $stubSize B rejected per RFC 9649", TileValidation.isValidTile(buildWebpVp8(stubSize, 256, 256)))
            assertTrue("Even WebP near PNG stub ($stubSize+1) must pass", TileValidation.isValidTile(buildWebpVp8(stubSize + 1, 256, 256)))
            assertTrue(TileValidation.isValidTile(buildWebpVp8l(stubSize + 1, 256, 256)))
            assertTrue(TileValidation.isValidTile(buildWebpVp8x(stubSize + 1, 256, 256)))
        }
        // WebP OOM bombs (> 512 px) & 0 dimensions across ALL 3 WebP sub-formats
        for ((w, h) in listOf(513 to 256, 256 to 513, 1024 to 1024, 16384 to 16384)) {
            assertEquals(-1L, TileValidation.parseValidTileDimensions(buildWebpVp8(1_024, w, h)))
            assertEquals(-1L, TileValidation.parseValidTileDimensions(buildWebpVp8l(1_024, w, h)))
            assertEquals(-1L, TileValidation.parseValidTileDimensions(buildWebpVp8x(1_024, w, h)))
        }
        assertEquals(-1L, TileValidation.parseValidTileDimensions(buildWebpVp8(1_024, 0, 256)))
        assertEquals(-1L, TileValidation.parseValidTileDimensions(buildWebpVp8(1_024, 256, 0)))

        // 1c. Truncation at EVERY byte offset 0..32 for PNG, VP8, VP8L, VP8X
        val fullPng = buildIsoPng(1_024, 256, 256)
        val fullVp8 = buildWebpVp8(1_024, 256, 256)
        val fullVp8l = buildWebpVp8l(1_024, 256, 256)
        val fullVp8x = buildWebpVp8x(1_024, 256, 256)
        for (cut in 0..32) {
            // Truncating a 1024B container to 0..32B ALWAYS mismatches RIFF size (WebP) or MIN_VALID_PNG_BYTES (PNG)
            assertFalse("Truncated PNG at $cut B must fail isValidTile", TileValidation.isValidTile(fullPng.copyOf(cut)))
            assertFalse("Truncated VP8 at $cut B must fail isValidTile", TileValidation.isValidTile(fullVp8.copyOf(cut)))
            assertFalse("Truncated VP8L at $cut B must fail isValidTile", TileValidation.isValidTile(fullVp8l.copyOf(cut)))
            assertFalse("Truncated VP8X at $cut B must fail isValidTile", TileValidation.isValidTile(fullVp8x.copyOf(cut)))
            if (cut < 24) {
                assertEquals("PNG header cut at $cut must fail parsePngDimensions", -1L, TileValidation.parsePngDimensions(fullPng.copyOf(cut)))
            }
            if (cut < 30) {
                assertEquals("VP8 cut at $cut must fail parseWebpDimensions", -1L, TileValidation.parseWebpDimensions(buildWebpVp8(cut)))
                assertEquals("VP8X cut at $cut must fail parseWebpDimensions", -1L, TileValidation.parseWebpDimensions(buildWebpVp8x(cut)))
            }
            if (cut < 25) {
                assertEquals("VP8L cut at $cut must fail parseWebpDimensions", -1L, TileValidation.parseWebpDimensions(buildWebpVp8l(cut)))
            }
        }

        // 1d. Single-byte corruption across every PNG magic/IHDR byte (0..15) and WebP header invariants
        for (idx in 0..15) {
            val badPng = buildIsoPng(1_024, 256, 256)
            badPng[idx] = (badPng[idx].toInt() xor 0xFF).toByte()
            assertFalse("Corrupted PNG byte $idx must fail", TileValidation.isValidTile(badPng))
        }
        // Corrupt RIFF/WEBP/VP8 magic, wrong RIFF/chunk sizes, interframe VP8, bad start code, nonzero VP8L version, bad VP8X len
        for (idx in listOf(0, 1, 2, 3, 8, 9, 10, 11, 12, 13, 14, 15)) {
            val badVp8 = buildWebpVp8(1_024, 256, 256)
            badVp8[idx] = (badVp8[idx].toInt() xor 0xFF).toByte()
            assertFalse("Corrupted VP8 header byte $idx must fail", TileValidation.isValidWebpTile(badVp8))
        }
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8(1_024, 256, 256, keyframe = false)))
        for (idx in 23..25) {
            val badCode = buildWebpVp8(1_024, 256, 256)
            badCode[idx] = (badCode[idx].toInt() xor 0x01).toByte()
            assertFalse("Corrupted VP8 keyframe start code byte $idx must fail", TileValidation.isValidWebpTile(badCode))
        }
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8l(1_024, 256, 256).apply { this[20] = 0x2E }))
        for (ver in 1..7) {
            assertFalse("VP8L nonzero version=$ver must fail", TileValidation.isValidWebpTile(buildWebpVp8l(1_024, 256, 256, version = ver)))
        }
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8x(1_024, 256, 256).apply { writeLe32(this, 16, 9) }))
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8x(1_024, 256, 256).apply { writeLe32(this, 16, 11) }))
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8(1_024, 256, 256).apply { writeLe32(this, 4, 11) })) // riffSize < 12
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8(1_024, 256, 256).apply { writeLe32(this, 4, 1_017) })) // riffSize + 8 > 1024
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8(1_024, 256, 256).apply { writeLe32(this, 16, 9) })) // VP8 chunkSize < 10
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8(1_024, 256, 256).apply { writeLe32(this, 16, 1_005) })) // 20 + chunkSize > 1024
        assertFalse(TileValidation.isValidWebpTile(buildWebpVp8l(1_024, 256, 256).apply { writeLe32(this, 16, 4) })) // VP8L chunkSize < 5
        assertFalse(TileValidation.isValidTile("<html>Blocked</html>".toByteArray(StandardCharsets.UTF_8)))

        // 1e. Deterministic randomized binary fuzzer (Random(20261128)): 200 valid + 200 garbage/mutated tiles
        val rng = Random(20261128L)
        repeat(200) { i ->
            val fmt = i % 4
            val maxDim = if (fmt == 0) TileValidation.MAX_PNG_DIMENSION else TileValidation.MAX_WEBP_DIMENSION
            val w = 1 + rng.nextInt(maxDim)
            val h = 1 + rng.nextInt(maxDim)
            val payload = when (fmt) {
                0 -> {
                    var sz = 501 + rng.nextInt(8_000)
                    if (sz in setOf(2049, 6725, 6987)) sz++
                    buildIsoPng(sz, w, h)
                }
                1 -> buildWebpVp8(30 + (rng.nextInt(2_048) * 2), w, h, horizScale = rng.nextInt(4), vertScale = rng.nextInt(4))
                2 -> buildWebpVp8l(26 + (rng.nextInt(2_048) * 2), w, h, alphaUsed = rng.nextBoolean(), version = 0)
                else -> buildWebpVp8x(46 + (rng.nextInt(2_048) * 2), w, h, flags = rng.nextInt(256) and 0x02.inv())
            }
            val dims = TileValidation.parseValidTileDimensions(payload)
            assertEquals("Fuzz iter $i fmt=$fmt width mismatch", w, TileValidation.unpackWidth(dims))
            assertEquals("Fuzz iter $i fmt=$fmt height mismatch", h, TileValidation.unpackHeight(dims))
        }
        repeat(200) { i ->
            val junk = ByteArray(rng.nextInt(1_500))
            rng.nextBytes(junk)
            // Pure random bytes have probability < 2^-96 of passing magic+header; assert no exception thrown
            val dims = TileValidation.parseValidTileDimensions(junk)
            assertEquals("Random junk iter $i must not parse as valid tile", -1L, dims)
        }
    }

    @Test
    fun bundledSiberiaBaseMbtilesPassesIndependentSqlite3IntegrityAndAll1072Webp256Validation() {
        val candidates = listOf(
            File("src/main/assets/map/siberia_base.mbtiles"),
            File("app/src/main/assets/map/siberia_base.mbtiles")
        )
        val mbtilesFile = candidates.firstOrNull { it.isFile }
        assertNotNull(
            "Bundled siberia_base.mbtiles must exist at src/main/assets/map/siberia_base.mbtiles",
            mbtilesFile
        )

        val reader = IndependentSqlite3Reader(mbtilesFile!!.readBytes())
        assertEquals("Expected 4096-byte SQLite page size", 4096, reader.pageSize)
        assertEquals("Expected zero freelist pages in vacuumed asset", 0, reader.freelistTrunkPage)

        // 1. Read sqlite_master (page 1) and verify schema DDL
        var metadataRoot = -1
        var tilesRoot = -1
        var tilesSql: String? = null
        reader.scanTable(1) { _, cols ->
            val type = cols[0] as? String
            val name = cols[1] as? String
            val rootPage = (cols[3] as? Long)?.toInt() ?: -1
            val sql = cols[4] as? String
            if (type == "table" && name == "metadata") metadataRoot = rootPage
            if (type == "table" && name == "tiles") {
                tilesRoot = rootPage
                tilesSql = sql
            }
        }
        assertTrue("metadata table must exist in sqlite_master", metadataRoot in 2..reader.pageCount)
        assertTrue("tiles table must exist in sqlite_master", tilesRoot in 2..reader.pageCount)
        assertTrue("Real tiles DDL must pass MbtilesReader external SQL check", MbtilesReader.isValidExternalTilesTableSql(tilesSql))
        // Independently extract column names from CREATE TABLE tiles (...)
        val ddlCols = Regex("""\((.*)\)""").find(tilesSql!!)!!.groupValues[1]
            .split(",")
            .map { it.trim().substringBefore(" ") }
        assertTrue("Real tiles DDL must contain all 4 MBTiles columns", MbtilesReader.hasRequiredTilesColumns(ddlCols))

        // 2. Verify metadata table: format='webp', tile_count='1072'
        val metadata = LinkedHashMap<String, String>()
        reader.scanTable(metadataRoot) { _, cols ->
            val k = cols[0] as? String
            val v = cols[1] as? String
            if (k != null && v != null) metadata[k] = v
        }
        assertEquals("webp", metadata["format"])
        assertEquals("1072", metadata["tile_count"])

        // 3. Traverse ALL 1,072 tile rows in tiles B-tree + overflow chains and verify every blob is 256x256 WebP
        val seenCoords = HashSet<Long>(1_200)
        var tileCount = 0
        reader.scanTable(tilesRoot) { _, cols ->
            val z = (cols[0] as Long).toInt()
            val x = (cols[1] as Long).toInt()
            val tmsY = (cols[2] as Long).toInt()
            val blob = cols[3] as ByteArray
            assertTrue("Tile coord z=$z x=$x tmsY=$tmsY out of bounds", TileRepository.isValidTileCoord(z, x, tmsY))
            val key = TileRepository.packTileKey(z, x, tmsY)
            assertTrue("Duplicate tile key ($z/$x/$tmsY) in siberia_base.mbtiles", seenCoords.add(key))

            val dims = TileValidation.parseValidTileDimensions(blob)
            assertTrue("Tile #$tileCount ($z/$x/$tmsY, ${blob.size} B) failed TileValidation", dims >= 0L)
            assertEquals("Tile #$tileCount width must be 256", 256, TileValidation.unpackWidth(dims))
            assertEquals("Tile #$tileCount height must be 256", 256, TileValidation.unpackHeight(dims))
            assertTrue("Tile #$tileCount must validate as WebP", TileValidation.isValidWebpTile(blob))
            assertFalse("Tile #$tileCount must not falsely validate as PNG", TileValidation.isValidPngTile(blob))
            tileCount++
        }
        assertEquals("siberia_base.mbtiles must contain exactly 1,072 tiles", 1_072, tileCount)
    }

    // =========================================================================
    // 2. NightTileTinter: Exhaustive 65,536 RGB565 + 256 ARGB8888 + 8-Thread Stress
    // =========================================================================

    @Test
    fun nightTileTinterExhaustive65536Rgb565And256Argb8888IndependentFloatOracle() {
        // Independent 2-stage Double ColorMatrix oracle:
        //   Stage 1 (invert bright OSM): R1 = -0.84*R + 224, G1 = -0.82*G + 228, B1 = -0.74*B + 236
        //   Stage 2 (cool slate-navy):   R2 =  0.82*R1 + 6,  G2 =  0.90*G1 + 12, B2 =  1.08*B1 + 24
        fun oracleChannelR(r: Double): Double = (0.82 * (-0.84 * r + 224.0) + 6.0).coerceIn(0.0, 255.0)
        fun oracleChannelG(g: Double): Double = (0.90 * (-0.82 * g + 228.0) + 12.0).coerceIn(0.0, 255.0)
        fun oracleChannelB(b: Double): Double = (1.08 * (-0.74 * b + 236.0) + 24.0).coerceIn(0.0, 255.0)

        fun luma(r: Int, g: Int, b: Int): Double = 0.2126 * r + 0.7152 * g + 0.0722 * b

        // 2a. Exhaustive sweep over ALL 65,536 RGB_565 16-bit pixel values
        var maxErrR5 = 0
        var maxErrG6 = 0
        var maxErrB5 = 0
        for (px in 0 until 65_536) {
            val r5 = (px ushr 11) and 0x1F
            val g6 = (px ushr 5) and 0x3F
            val b5 = px and 0x1F

            // Independent continuous 5/6/5 -> 8-bit expansion via floating-point scaling
            val rIn = (r5 * 255.0 / 31.0).roundToInt().toDouble()
            val gIn = (g6 * 255.0 / 63.0).roundToInt().toDouble()
            val bIn = (b5 * 255.0 / 31.0).roundToInt().toDouble()

            val expR8 = oracleChannelR(rIn).roundToInt()
            val expG8 = oracleChannelG(gIn).roundToInt()
            val expB8 = oracleChannelB(bIn).roundToInt()
            val expR5 = expR8 ushr 3
            val expG6 = expG8 ushr 2
            val expB5 = expB8 ushr 3

            val actual = NightTileTinter.tintRgb565Pixel(px).toInt() and 0xFFFF
            val actR5 = (actual ushr 11) and 0x1F
            val actG6 = (actual ushr 5) and 0x3F
            val actB5 = actual and 0x1F

            val eR = abs(actR5 - expR5)
            val eG = abs(actG6 - expG6)
            val eB = abs(actB5 - expB5)
            if (eR > maxErrR5) maxErrR5 = eR
            if (eG > maxErrG6) maxErrG6 = eG
            if (eB > maxErrB5) maxErrB5 = eB
            assertTrue("RGB565 px=0x${px.toString(16)} R5 err=$eR > 1", eR <= 1)
            assertTrue("RGB565 px=0x${px.toString(16)} G6 err=$eG > 1", eG <= 1)
            assertTrue("RGB565 px=0x${px.toString(16)} B5 err=$eB > 1", eB <= 1)
        }
        assertTrue("Max 5/6/5 quantization error must be <= 1 LSB (got R=$maxErrR5 G=$maxErrG6 B=$maxErrB5)", maxErrR5 <= 1 && maxErrG6 <= 1 && maxErrB5 <= 1)

        // Luminance inversion & cool slate-navy chromaticity check on white, black, and neutral gray ramp
        val whiteTinted = NightTileTinter.tintRgb565Pixel(0xFFFF).toInt() and 0xFFFF
        val wr8 = (((whiteTinted ushr 11) and 0x1F) * 255.0 / 31.0).roundToInt()
        val wg8 = (((whiteTinted ushr 5) and 0x3F) * 255.0 / 63.0).roundToInt()
        val wb8 = ((whiteTinted and 0x1F) * 255.0 / 31.0).roundToInt()
        assertTrue("White OSM background must invert to dark night (<50 luma), got ${luma(wr8, wg8, wb8)}", luma(wr8, wg8, wb8) < 50.0)
        assertTrue("White OSM background must have cool navy tint B > G > R, got ($wr8,$wg8,$wb8)", wb8 > wg8 && wg8 > wr8)

        val blackTinted = NightTileTinter.tintRgb565Pixel(0x0000).toInt() and 0xFFFF
        val br8 = (((blackTinted ushr 11) and 0x1F) * 255.0 / 31.0).roundToInt()
        val bg8 = (((blackTinted ushr 5) and 0x3F) * 255.0 / 63.0).roundToInt()
        val bb8 = ((blackTinted and 0x1F) * 255.0 / 31.0).roundToInt()
        assertTrue("Black OSM text must invert to bright legible (>180 luma), got ${luma(br8, bg8, bb8)}", luma(br8, bg8, bb8) > 180.0)

        // Strict non-increasing inversion monotonicity across R, G, B primary ramps
        var prevR = 31
        for (r5 in 0..31) {
            val nr = (NightTileTinter.tintRgb565Pixel(r5 shl 11).toInt() ushr 11) and 0x1F
            assertTrue("R ramp non-monotonic at $r5: $nr > $prevR", nr <= prevR)
            prevR = nr
        }
        var prevG = 63
        for (g6 in 0..63) {
            val ng = (NightTileTinter.tintRgb565Pixel(g6 shl 5).toInt() ushr 5) and 0x3F
            assertTrue("G ramp non-monotonic at $g6: $ng > $prevG", ng <= prevG)
            prevG = ng
        }
        var prevB = 31
        for (b5 in 0..31) {
            val nb = NightTileTinter.tintRgb565Pixel(b5).toInt() and 0x1F
            assertTrue("B ramp non-monotonic at $b5: $nb > $prevB", nb <= prevB)
            prevB = nb
        }

        // 2b. Exhaustive 256-level ARGB_8888 LUT parity (<= 1 LSB) AND all 256 alpha values preserved verbatim
        for (v in 0..255) {
            val gIn = 255 - v
            val bIn = (v * 7) and 0xFF
            val argb = (v shl 24) or (v shl 16) or (gIn shl 8) or bIn
            val tinted = NightTileTinter.tintArgb8888Pixel(argb)
            assertEquals("Alpha byte $v must be preserved verbatim", v, (tinted ushr 24) and 0xFF)
            val actR = (tinted ushr 16) and 0xFF
            val actG = (tinted ushr 8) and 0xFF
            val actB = tinted and 0xFF
            assertTrue("ARGB R err > 1 at v=$v", abs(actR - oracleChannelR(v.toDouble()).roundToInt()) <= 1)
            assertTrue("ARGB G err > 1 at g=$gIn", abs(actG - oracleChannelG(gIn.toDouble()).roundToInt()) <= 1)
            assertTrue("ARGB B err > 1 at b=$bIn", abs(actB - oracleChannelB(bIn.toDouble()).roundToInt()) <= 1)

            // Cool tint chromaticity on every neutral gray level (v, v, v)
            val grayTinted = NightTileTinter.tintArgb8888Pixel((0xFF shl 24) or (v shl 16) or (v shl 8) or v)
            val gr = (grayTinted ushr 16) and 0xFF
            val gg = (grayTinted ushr 8) and 0xFF
            val gb = grayTinted and 0xFF
            assertTrue("Gray $v must maintain cool navy B > G > R, got ($gr,$gg,$gb)", gb > gg && gg > gr)
        }
    }

    @Test
    fun nightTileTinterScratchPoolsZeroAliasingUnder8Thread200IterStressAndBoundedEviction() {
        NightTileTinter.clearScratchPools()
        assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())

        // Exact reuse, oversized rejection, undersized-pooled replacement, and 3-slot cap
        val s1 = NightTileTinter.acquireShortScratch(65_536)
        NightTileTinter.releaseShortScratch(s1)
        assertEquals(1 to 0, NightTileTinter.scratchPoolSizes())
        assertSame(s1, NightTileTinter.acquireShortScratch(65_536))
        // Small pooled buffer must NOT satisfy a larger request
        NightTileTinter.releaseShortScratch(ShortArray(64))
        assertEquals(65_536, NightTileTinter.acquireShortScratch(65_536).size)
        repeat(6) { NightTileTinter.releaseShortScratch(ShortArray(65_536)) }
        assertEquals(3 to 0, NightTileTinter.scratchPoolSizes())
        NightTileTinter.clearScratchPools()
        NightTileTinter.releaseShortScratch(ShortArray(512 * 512))
        assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())

        val i1 = NightTileTinter.acquireIntScratch(65_536)
        NightTileTinter.releaseIntScratch(i1)
        assertSame(i1, NightTileTinter.acquireIntScratch(65_536))
        repeat(6) { NightTileTinter.releaseIntScratch(IntArray(65_536)) }
        assertEquals(0 to 3, NightTileTinter.scratchPoolSizes())
        NightTileTinter.clearScratchPools()
        NightTileTinter.releaseIntScratch(IntArray(512 * 512))
        assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())

        // 8-thread x 200-iteration concurrent aliasing & bound stress test
        val threadCount = 8
        val iterations = 200
        val pool = Executors.newFixedThreadPool(threadCount)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val failure = AtomicReference<Throwable?>(null)
        val activeShortArrays = ConcurrentHashMap<ShortArray, Int>()
        val activeIntArrays = ConcurrentHashMap<IntArray, Int>()

        try {
            repeat(threadCount) { tid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        for (iter in 0 until iterations) {
                            val (sSize, iSize) = NightTileTinter.scratchPoolSizes()
                            if (sSize > 3 || iSize > 3) {
                                error("Pool exceeded 3-slot cap: short=$sSize int=$iSize")
                            }

                            // Test ShortArray pool isolation + tint correctness
                            val sBuf = NightTileTinter.acquireShortScratch(1_024)
                            try {
                                val prevOwner = activeShortArrays.putIfAbsent(sBuf, tid)
                                if (prevOwner != null) {
                                    error("ShortArray buffer aliasing between thread $prevOwner and $tid!")
                                }
                                val seed = ((tid shl 12) or (iter and 0xFFF))
                                for (k in 0 until 1_024) {
                                    sBuf[k] = NightTileTinter.tintRgb565Pixel((seed + k) and 0xFFFF)
                                }
                                if ((iter and 7) == 0) Thread.yield()
                                for (k in 0 until 1_024) {
                                    val expected = NightTileTinter.tintRgb565Pixel((seed + k) and 0xFFFF)
                                    if (sBuf[k] != expected) {
                                        error("ShortArray corruption on tid=$tid iter=$iter idx=$k")
                                    }
                                }
                            } finally {
                                activeShortArrays.remove(sBuf)
                                NightTileTinter.releaseShortScratch(sBuf)
                            }

                            // Test IntArray pool isolation + tint correctness
                            val iBuf = NightTileTinter.acquireIntScratch(1_024)
                            try {
                                val prevOwner = activeIntArrays.putIfAbsent(iBuf, tid)
                                if (prevOwner != null) {
                                    error("IntArray buffer aliasing between thread $prevOwner and $tid!")
                                }
                                val baseArgb = ((0x80 + tid) shl 24) or ((iter and 0xFF) shl 16) or 0x004080
                                for (k in 0 until 1_024) {
                                    iBuf[k] = NightTileTinter.tintArgb8888Pixel(baseArgb xor k)
                                }
                                if ((iter and 7) == 1) Thread.yield()
                                for (k in 0 until 1_024) {
                                    val expected = NightTileTinter.tintArgb8888Pixel(baseArgb xor k)
                                    if (iBuf[k] != expected) {
                                        error("IntArray corruption on tid=$tid iter=$iter idx=$k")
                                    }
                                }
                            } finally {
                                activeIntArrays.remove(iBuf)
                                NightTileTinter.releaseIntScratch(iBuf)
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("NightTileTinter stress test timed out", done.await(15, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertNull("Unexpected failure during concurrent NightTileTinter stress: ${failure.get()}", failure.get())
        val (finalS, finalI) = NightTileTinter.scratchPoolSizes()
        assertTrue("Final pool sizes must remain bounded <= 3, got short=$finalS int=$finalI", finalS in 0..3 && finalI in 0..3)
        NightTileTinter.clearScratchPools()
        assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())
    }

    // =========================================================================
    // 3. MbtilesReader, MbtilesStorage, TileDiskCache, OsmTileBackoffGate, TilePaletteGate
    // =========================================================================

    @Test
    fun mbtilesReaderSchemaValidationClosedLatchAndStorageNofollowSymlinkHardening() {
        // External DDL validation: regular tables accepted; VIRTUAL TABLE, VIEW, TRIGGER, blank, null rejected
        assertTrue(MbtilesReader.isValidExternalTilesTableSql("CREATE TABLE tiles (zoom_level int, tile_column int, tile_row int, tile_data blob)"))
        assertTrue(MbtilesReader.isValidExternalTilesTableSql("  create\t\ntable IF NOT EXISTS tiles (a int)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE VIRTUAL TABLE tiles USING fts5(content)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("create\n  virtual\t\ttable tiles USING rtree(id, x0, x1)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE VIEW tiles AS SELECT 1"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE TEMPORARY TABLE tiles (a int)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql(""))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("   \t\n  "))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql(null))

        // Required 4 MBTiles columns check (case-insensitive, duplicate-resistant)
        assertTrue(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "tile_column", "tile_row", "tile_data")))
        assertTrue(MbtilesReader.hasRequiredTilesColumns(listOf(" ZOOM_LEVEL ", "Tile_Column", "tile_row", "TILE_DATA", "extra_col")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "tile_column", "tile_row")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "tile_column", "tile_data")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "zoom_level", "tile_column", "tile_row")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(emptyList()))

        val tempDir = Files.createTempDirectory("lacetti-mbtiles-adv").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-mbtiles-out").toFile()
        try {
            // MbtilesStorage NOFOLLOW_LINKS candidate + parent symlink rejection
            val realMaps = File(tempDir, "Maps").apply { mkdirs() }
            val realDb = File(realMaps, "siberia_auto.mbtiles").apply { writeBytes(ByteArray(128)) }
            assertTrue(MbtilesStorage.isSafeExternalCandidate(realDb))
            assertFalse(MbtilesStorage.isSafeExternalCandidate(File(realMaps, "nonexistent.mbtiles")))
            assertFalse(MbtilesStorage.isSafeExternalCandidate(realMaps))

            val secretFile = File(outsideDir, "secret.mbtiles").apply { writeBytes(ByteArray(128)) }
            val symFile = File(realMaps, "sym.mbtiles")
            if (runCatching { Files.createSymbolicLink(symFile.toPath(), secretFile.toPath()); true }.getOrDefault(false)) {
                assertFalse("Symlinked MBTiles file must be rejected via NOFOLLOW_LINKS", MbtilesStorage.isSafeExternalCandidate(symFile))
            }
            val symParent = File(tempDir, "sym_maps")
            if (runCatching { Files.createSymbolicLink(symParent.toPath(), outsideDir.toPath()); true }.getOrDefault(false)) {
                assertFalse(
                    "MBTiles inside symlinked parent dir must be rejected via NOFOLLOW_LINKS",
                    MbtilesStorage.isSafeExternalCandidate(File(symParent, "secret.mbtiles"))
                )
            }

            // Missing-file MbtilesReader reports unavailable; closed reader latches permanently under contention
            val missingReader = MbtilesReader(File(realMaps, "absent.mbtiles"), isExternal = true)
            assertFalse(missingReader.isAvailable)
            assertNull(missingReader.getTile(10, 500, 300))
            assertEquals(0, missingReader.getTileCount())

            // On pure JVM, SQLiteDatabase.openDatabase returns null/stub; opening a real-path file with missing schema latches cleanly
            val reader = MbtilesReader(realDb, isExternal = true)
            assertTrue(reader.isAvailable)
            reader.close()
            assertFalse(reader.isAvailable)
            reader.resetFailure()
            assertFalse("resetFailure must NEVER resurrect closed MbtilesReader", reader.isAvailable)
            assertNull(reader.getTile(10, 500, 300))
            assertEquals(0, reader.getTileCount())

            val pool = Executors.newFixedThreadPool(4)
            val start = CountDownLatch(1)
            val done = CountDownLatch(4)
            val resurrected = AtomicBoolean(false)
            try {
                repeat(4) {
                    pool.execute {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            repeat(250) {
                                reader.resetFailure()
                                if (reader.isAvailable) resurrected.set(true)
                            }
                        } finally {
                            done.countDown()
                        }
                    }
                }
                start.countDown()
                assertTrue(done.await(10, TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }
            assertFalse("Closed MbtilesReader must never resurrect under concurrent resetFailure()", resurrected.get())
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun tileDiskCacheEndToEndWriteReadLruQuotaSymlinkSkipAndNoMediaEscaping() {
        val tempDir = Files.createTempDirectory("lacetti-diskcache-adv").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-diskcache-out").toFile()
        try {
            // 1. Live TileDiskCache instance writeAtomic + read + .nomedia creation
            val cache = TileDiskCache(FakeCacheContext(tempDir))
            cache.init()
            val tileBytes = buildIsoPng(2_048, 256, 256)
            assertTrue(cache.writeAtomic(15, 24_220, 10_336, tileBytes))
            val readBack = cache.read(15, 24_220, 10_336)
            assertNotNull(readBack)
            assertArrayEquals(tileBytes, readBack)
            assertNull("Missing tile returns null", cache.read(15, 24_220, 10_337))
            assertTrue("Cache dir must auto-create .nomedia", File(tempDir, "map_tiles/.nomedia").isFile)

            // Oversized (> MAX_PNG_BYTES) and 0-byte files at valid z=15 coords (< 32768) must be rejected by read()
            val oversizedFile = File(tempDir, "map_tiles/15/24220/10338.png").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(TileValidation.MAX_PNG_BYTES + 1))
            }
            val emptyFile = File(tempDir, "map_tiles/15/24220/10339.png").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(0))
            }
            cache.rescanZoomIndex()
            assertTrue(oversizedFile.isFile)
            assertTrue(emptyFile.isFile)
            assertNull("Oversized cached tile must return null", cache.read(15, 24_220, 10_338))
            assertNull("0-byte cached tile must return null", cache.read(15, 24_220, 10_339))

            // 2. LRU quota eviction to 85% target + empty dir cleanup + depth-4 guard + single-syscall symlink skip
            val lruRoot = File(tempDir, "lru").apply { mkdirs() }
            val files = (0 until 6).map { idx ->
                File(lruRoot, "14/${100 + idx / 2}/$idx.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(1_000) { idx.toByte() })
                    setLastModified(1_000L + idx * 1_000L)
                }
            }
            val deepFile = File(lruRoot, "14/100/nested/deep.png").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(4_096))
                setLastModified(100L)
            }
            val nonPng = File(lruRoot, "15/200/notes.txt").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(8_192))
                setLastModified(100L)
            }
            val outsideTarget = File(outsideDir, "precious.png").apply {
                writeBytes(ByteArray(4_096))
                setLastModified(50L)
            }
            val outsideSub = File(outsideDir, "sub").apply { mkdirs() }
            val outsideSubPng = File(outsideSub, "keep.png").apply {
                writeBytes(ByteArray(4_096))
                setLastModified(50L)
            }
            val symPng = File(lruRoot, "14/100/link.png")
            val symDir = File(lruRoot, "18")
            val hasFileSym = runCatching { Files.createSymbolicLink(symPng.toPath(), outsideTarget.toPath()); true }.getOrDefault(false)
            val hasDirSym = runCatching { Files.createSymbolicLink(symDir.toPath(), outsideSub.toPath()); true }.getOrDefault(false)

            // Total = 6,000 B, maxBytes = 4,000 B -> target 85% = 3,400 B -> must evict 3 oldest (leaving 3,000 <= 3,400)
            val evicted = TileDiskCache.pruneDirectory(lruRoot, maxBytes = 4_000L, maxScanFiles = 100)
            assertEquals("Expected exact 3 oldest tiles evicted to reach 85% target", 3, evicted)
            for (i in 0..2) assertFalse("Old tile $i should be evicted", files[i].exists())
            for (i in 3..5) assertTrue("Newer tile $i should survive", files[i].exists())
            assertTrue("Depth-4 file must not be touched", deepFile.exists())
            assertTrue("Non-PNG file must not be touched", nonPng.exists())
            assertTrue("Outside symlink target must never be deleted", outsideTarget.exists())
            assertTrue("Outside symlinked dir child must never be deleted", outsideSubPng.exists())
            if (hasFileSym) assertTrue(Files.isSymbolicLink(symPng.toPath()))
            if (hasDirSym) assertTrue(Files.isSymbolicLink(symDir.toPath()))

            // Under-quota is a no-op; edge args (maxScanFiles <= 0, file root) return 0
            assertEquals(0, TileDiskCache.pruneDirectory(lruRoot, maxBytes = 10_000L, maxScanFiles = 100))
            assertEquals(0, TileDiskCache.pruneDirectory(lruRoot, maxBytes = 0L, maxScanFiles = 0))
            assertEquals(0, TileDiskCache.pruneDirectory(lruRoot, maxBytes = 0L, maxScanFiles = -1))
            assertEquals(0, TileDiskCache.pruneDirectory(nonPng, maxBytes = 0L, maxScanFiles = 10))

            // 3. .nomedia marker & MediaStore descendant LIKE escaping
            val nmDir = File(tempDir, "nm_check")
            assertEquals(NoMediaEnsureResult.CREATED_NOW, TileDiskCache.ensureNoMediaMarker(nmDir))
            assertEquals(NoMediaEnsureResult.ALREADY_PRESENT, TileDiskCache.ensureNoMediaMarker(nmDir))
            val blocked = File(tempDir, "nm_blocked").apply { File(this, ".nomedia").mkdirs() }
            assertEquals(NoMediaEnsureResult.FAILED, TileDiskCache.ensureNoMediaMarker(blocked))

            assertEquals("/sdcard/map\\_100\\%/cache/%", TileDiskCache.buildMediaStoreDescendantLikePattern("/sdcard/map_100%/cache/"))
            assertEquals("C:\\\\a\\_b\\%/%", TileDiskCache.buildMediaStoreDescendantLikePattern("C:\\a_b%\\\\/"))
            assertNull(TileDiskCache.buildMediaStoreDescendantLikePattern("///\\\\"))
            assertNull(TileDiskCache.buildMediaStoreDescendantLikePattern(""))
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun osmTileBackoffGateAndTilePaletteGate8Thread500FlipZeroTornGenerationsStress() {
        // 1. OsmTileHttpClient Retry-After overflow & exponential backoff bounds
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs(Long.MAX_VALUE.toString(), streak = 0))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs("9223372036854776", streak = 0))
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("5", streak = 4))
        assertEquals(120_000L, OsmTileHttpClient.computeRateLimitBackoffMs(" 120 ", streak = 0))
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L),
            (0..5).map { OsmTileHttpClient.computeRateLimitBackoffMs(null, it) })
        assertEquals(listOf(15_000L, 30_000L, 60_000L, 60_000L),
            (0..3).map { OsmTileHttpClient.computeClientErrorBackoffMs(it) })

        // 2. OsmTileBackoffGate dual-window timing & reconnect transitions
        val gate = OsmTileBackoffGate()
        gate.setInitialOnline(true)
        assertEquals(120_000L, gate.recordRateLimit("120", nowMonoMs = 1_000L))
        assertTrue(gate.isBackedOff(120_999L))
        assertTrue(gate.isRateLimitBackedOff(120_999L))
        assertFalse(gate.isBackedOff(121_000L))

        // Capability flap while still online never wipes 429 or triggers reconnect storm
        gate.recordRateLimit("60", nowMonoMs = 200_000L)
        gate.onNetworkLost(stillOnline = true)
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 210_000L))
        assertTrue(gate.isRateLimitBackedOff(210_000L))

        // Offline -> online while 429 active preserves 429 window
        gate.onNetworkLost(stillOnline = false)
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 220_000L))
        assertTrue(gate.isRateLimitBackedOff(220_000L))

        // Client errors escalate 15s -> 30s -> 60s and clear immediately on genuine offline -> online
        gate.clearAllBackoffs()
        assertEquals(15_000L, gate.recordClientError(300_000L))
        assertTrue(gate.isBackedOff(314_999L))
        assertFalse(gate.isBackedOff(315_000L))
        assertEquals(30_000L, gate.recordClientError(320_000L))
        assertEquals(60_000L, gate.recordClientError(360_000L))
        gate.onNetworkLost(stillOnline = false)
        assertTrue(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 365_000L))
        assertFalse(gate.isBackedOff(365_000L))

        // 3. TilePaletteGate deterministic TOCTOU barrier + 8-thread x 500-flip zero-torn-generation stress
        val paletteGate = TilePaletteGate(initialNight = true)
        val cache = ConcurrentHashMap<Long, Boolean>()

        val decodeStarted = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val staleCommitted = AtomicBoolean(true)
        val barrierThread = Thread {
            val tok = paletteGate.snapshotPacked()
            val gen = TilePaletteGate.unpackGeneration(tok)
            val night = TilePaletteGate.unpackIsNight(tok)
            decodeStarted.countDown()
            assertTrue(allowCommit.await(5, TimeUnit.SECONDS))
            staleCommitted.set(paletteGate.commitIfCurrent(gen) { cache[1L] = night })
        }
        barrierThread.start()
        assertTrue(decodeStarted.await(5, TimeUnit.SECONDS))
        assertTrue(paletteGate.flipIfChanged(isNight = false) { cache.clear() })
        allowCommit.countDown()
        barrierThread.join(5_000)
        assertFalse("Stale Night tile must NEVER commit after Day flip", staleCommitted.get())
        assertTrue(cache.isEmpty())

        // 8 threads total: 4 flippers x 500 flips + 4 concurrent readers/committers checking parity invariant
        // Parity invariant: initialNight=true -> even generation is ALWAYS night, odd generation is ALWAYS day!
        val stressGate = TilePaletteGate(initialNight = true)
        val stressCache = ConcurrentHashMap<Long, Boolean>()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val tornGeneration = AtomicBoolean(false)
        val wrongPaletteInCache = AtomicBoolean(false)
        val totalFlips = AtomicInteger(0)
        val totalCommits = AtomicInteger(0)

        try {
            // 4 flippers: each performs 500 flips (alternating Day/Night)
            repeat(4) { fid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        for (i in 0 until 500) {
                            val targetNight = ((i + fid) and 1) == 0
                            stressGate.flipIfChanged(targetNight) {
                                val prevNight = !targetNight
                                if (stressCache.values.any { it != prevNight }) {
                                    wrongPaletteInCache.set(true)
                                }
                                stressCache.clear()
                                totalFlips.incrementAndGet()
                            }
                            if ((i and 7) == 0) Thread.yield()
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            // 4 readers/committers: verify snapshotPacked (gen, isNight) parity NEVER tears
            repeat(4) { rid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        var prevGen = 0
                        for (i in 0 until 2_000) {
                            val tok = stressGate.snapshotPacked()
                            val gen = TilePaletteGate.unpackGeneration(tok)
                            val isNight = TilePaletteGate.unpackIsNight(tok)
                            val expectedNight = (gen and 1) == 0
                            if (isNight != expectedNight || gen < prevGen) {
                                tornGeneration.set(true)
                            }
                            prevGen = gen
                            val key = ((rid shl 6) or (i and 63)).toLong()
                            if (stressGate.commitIfCurrent(gen) { stressCache[key] = isNight }) {
                                totalCommits.incrementAndGet()
                            }
                            if ((i and 7) == 0) Thread.yield()
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("TilePaletteGate 8-thread stress timed out", done.await(15, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertFalse("Zero torn (generation, isNight) snapshots permitted across 8 threads", tornGeneration.get())
        assertFalse("Zero wrong-palette tiles permitted in cache across flips", wrongPaletteInCache.get())
        val endTok = stressGate.snapshotPacked()
        val endNight = TilePaletteGate.unpackIsNight(endTok)
        assertTrue("Final cache must be homogeneous for current palette", stressCache.values.all { it == endNight })
        assertTrue("Stress test must execute real flips and commits", totalFlips.get() > 0 && totalCommits.get() > 0)

        // 4. TileRepository key packing, coordinate bounds, pool quarantine, offline-miss guard, inFlight monotonicity
        for ((z, x, y) in listOf(
            Triple(0, 0, 0),
            Triple(6, 47, 20),
            Triple(16, 65_535, 65_535),
            Triple(22, (1 shl 22) - 1, (1 shl 22) - 1)
        )) {
            assertTrue(TileRepository.isValidTileCoord(z, x, y))
            val packed = TileRepository.packTileKey(z, x, y)
            assertEquals(z, TileRepository.unpackZ(packed))
            assertEquals(x, TileRepository.unpackX(packed))
            assertEquals(y, TileRepository.unpackY(packed))
        }
        assertFalse(TileRepository.isValidTileCoord(-1, 0, 0))
        assertFalse(TileRepository.isValidTileCoord(23, 0, 0))
        assertFalse(TileRepository.isValidTileCoord(0, 1, 0))
        assertFalse(TileRepository.isValidTileCoord(16, 1 shl 16, 0))
        assertFalse(TileRepository.isValidTileCoord(16, 0, -1))
        assertFalse(TileRepository.isPoolEntryReady(TileRepository.MIN_POOL_BEFORE_REUSE - 1, 1_000L, 5_000L))
        assertFalse(TileRepository.isPoolEntryReady(TileRepository.MIN_POOL_BEFORE_REUSE, 1_000L, 1_000L + TileRepository.POOL_REUSE_QUARANTINE_MS - 1L))
        assertTrue(TileRepository.isPoolEntryReady(TileRepository.MIN_POOL_BEFORE_REUSE, 1_000L, 1_000L + TileRepository.POOL_REUSE_QUARANTINE_MS))
        assertFalse(TileRepository.shouldRecordOfflineMiss(false, 0, 0))
        assertFalse(TileRepository.shouldRecordOfflineMiss(true, 1, 2))
        assertTrue(TileRepository.shouldRecordOfflineMiss(true, 2, 2))

        val inFlight = ConcurrentHashMap<Long, Int>()
        val k = TileRepository.packTileKey(15, 1000, 2000)
        assertTrue(TileRepository.acquireInFlightSlot(inFlight, k, 1))
        assertFalse(TileRepository.acquireInFlightSlot(inFlight, k, 1))
        assertFalse(TileRepository.acquireInFlightSlot(inFlight, k, 0))
        assertTrue(TileRepository.acquireInFlightSlot(inFlight, k, 2))
        assertEquals(2, inFlight[k])
    }

    // =========================================================================
    // 4. RadioController: 500-Step Randomized State-Machine & Race Fuzzer
    //    + Deterministic Zombie-Teardown / Cold-Boot / Rapid-Mute-Play / Parsing Oracles
    // =========================================================================

    private data class ScheduledTimer(
        val runAtMs: Long,
        val id: Long,
        val task: () -> Unit
    ) : Comparable<ScheduledTimer> {
        override fun compareTo(other: ScheduledTimer): Int {
            val cmp = runAtMs.compareTo(other.runAtMs)
            return if (cmp != 0) cmp else id.compareTo(other.id)
        }
    }

    @Test
    fun radioController500StepRandomizedStateMachineAndRaceFuzzer() {
        val rng = Random(20261128L)
        val expectedTerminate = RadioController.buildTerminateBroadcasts()
        assertEquals(2, expectedTerminate.size)
        assertEquals(RadioController.ACTION_MAINUI_UPDATE, expectedTerminate[0].action)
        assertEquals(RadioServiceCommand.RADIO_PACKAGE, expectedTerminate[0].targetPackage)
        assertEquals(
            listOf(RadioController.CMD_KILL_APP_SYNC, "", RadioController.KILL_APP_TARGET_EXTRADIO),
            expectedTerminate[0].extrasValues
        )
        assertEquals(RadioController.ACTION_FM_QUIT, expectedTerminate[1].action)
        assertEquals(RadioServiceCommand.RADIO_PACKAGE, expectedTerminate[1].targetPackage)

        var nowMs = 10_000L
        var nextTimerId = 1L
        val timerQueue = PriorityQueue<ScheduledTimer>()
        val allCommands = mutableListOf<RadioServiceCommand>()
        val allSyncs = mutableListOf<RadioSyncBroadcast>()
        val allTerminates = mutableListOf<RadioTerminateBroadcast>()
        val stepCommands = mutableListOf<RadioServiceCommand>()
        val stepSyncs = mutableListOf<RadioSyncBroadcast>()
        val stepTerminates = mutableListOf<RadioTerminateBroadcast>()
        val startedCalls = AtomicInteger(0)

        val controller = RadioController(
            initialFreqTenths = 1023,
            initialPresetsTenths = FmRadioPresets.DEFAULTS,
            onSaveLastFreqMhz = {},
            onSavePresetsTenths = {},
            onDispatchCommand = { cmd ->
                allCommands += cmd
                stepCommands += cmd
            },
            onSendBroadcast = { b ->
                allSyncs += b
                stepSyncs += b
            },
            onStartedPlaying = { startedCalls.incrementAndGet() },
            scheduler = { delayMs, task ->
                assertTrue("Scheduled delay must be non-negative, got $delayMs", delayMs >= 0L)
                timerQueue.add(ScheduledTimer(nowMs + delayMs, nextTimerId++, task))
            },
            clockMs = { nowMs },
            onTerminateBroadcast = { t ->
                allTerminates += t
                stepTerminates += t
            }
        )

        // Independent behavioral contract tracker (NOT copying internal private fields)
        var expectOemAlive = true // cold-boot boot_xyapkstart=1 starts true
        var lastTerminateMs = Long.MIN_VALUE
        var lastUserPlayMs = Long.MIN_VALUE
        var expectPendingSync: Int? = null
        var expectRadioOpenedAtMs = Long.MIN_VALUE
        var expectReassertsLeft = 0
        var expectSyncGen = 0
        var expectOpenWindowGen = -1
        var hasDeferredPlayPending = false

        fun verifyCommandAndBroadcastInvariants(step: Int) {
            val st = controller.state.value
            assertTrue("Step $step: freq out of FM band: ${st.freqTenths}", st.freqTenths in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS)
            assertEquals("Step $step: presets count must stay 4", 4, st.presetsTenths.size)
            assertTrue("Step $step: all presets in FM band", st.presetsTenths.all { it in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS })

            for (cmd in stepCommands) {
                assertEquals("Step $step: command package must be extradio", RadioServiceCommand.RADIO_PACKAGE, cmd.componentPackage)
                assertEquals("Step $step: command service class must be RadioService", RadioServiceCommand.RADIO_SERVICE_CLASS, cmd.componentClass)
                assertFalse("Step $step: RadioController must NEVER dispatch isplay=0!", cmd.isPlay == 0)
                assertFalse("Step $step: RadioController must NEVER dispatch headless seekUp/seekDown!", cmd.method == "method_seekUp" || cmd.method == "method_seekDown")
                cmd.paramFreqKhz?.let { khz ->
                    assertTrue("Step $step: paramFreqKhz out of band: $khz", khz in 87_500..108_000 && khz % 100 == 0)
                }
            }
            for (sync in stepSyncs) {
                assertEquals("Step $step: xy.update.freq must be package-scoped", RadioServiceCommand.RADIO_PACKAGE, sync.targetPackage)
                assertEquals(RadioController.ACTION_UPDATE_FREQ, sync.action)
                assertTrue("Step $step: sync freqKhz out of band: ${sync.freqKhz}", sync.freqKhz in 87_500..108_000 && sync.freqKhz % 100 == 0)
            }
            if (stepTerminates.isNotEmpty()) {
                assertEquals("Step $step: terminate must always emit exact KillAppSync + xy.fmradio.quit pair", expectedTerminate, stepTerminates)
            }
        }

        fun advanceClockAndFireDue(deltaMs: Long, step: Int) {
            val targetMs = nowMs + deltaMs
            while (timerQueue.isNotEmpty() && timerQueue.peek()!!.runAtMs <= targetMs) {
                val due = timerQueue.poll()!!
                nowMs = due.runAtMs
                stepCommands.clear()
                stepSyncs.clear()
                stepTerminates.clear()
                val startedBefore = startedCalls.get()
                due.task.invoke()
                val startedAfter = startedCalls.get()
                // Only saved-station 450ms fallback triggers setFrequencyTenths (and thus increments startedCalls).
                // Deferred Play/Tune/Seek timers dispatch commands without re-firing startedCalls and clear deferred state.
                // Cold-open reassert timers dispatch setFreq+sync without touching lastUserPlayMs or syncGeneration.
                if (startedAfter > startedBefore) {
                    lastUserPlayMs = nowMs
                    expectOemAlive = true
                    expectPendingSync = controller.state.value.freqTenths
                    expectReassertsLeft = 3
                    expectSyncGen++
                    hasDeferredPlayPending = false
                } else if (stepCommands.isNotEmpty()) {
                    if (hasDeferredPlayPending) lastUserPlayMs = nowMs
                    hasDeferredPlayPending = false
                    expectOemAlive = true
                }
                if (expectRadioOpenedAtMs != Long.MIN_VALUE &&
                    nowMs - expectRadioOpenedAtMs >= RadioController.OEM_OPEN_WINDOW_MS &&
                    expectOpenWindowGen == expectSyncGen
                ) {
                    expectPendingSync = null
                    expectReassertsLeft = 0
                }
                verifyCommandAndBroadcastInvariants(step)
            }
            nowMs = targetMs
        }

        val clockSteps = longArrayOf(50L, 150L, 350L, 500L, 5_000L)
        var muteSteps = 0
        var rapidDeferredPlaySteps = 0
        var externalFocusTeardowns = 0
        var guardedGpsEchoes = 0

        for (step in 0 until 500) {
            stepCommands.clear()
            stepSyncs.clear()
            stepTerminates.clear()

            val op = rng.nextInt(15)
            val prevState = controller.state.value
            val settleRem = if (lastTerminateMs != Long.MIN_VALUE && (nowMs - lastTerminateMs) in 0L until RadioController.TERMINATE_SETTLE_MS) {
                RadioController.TERMINATE_SETTLE_MS - (nowMs - lastTerminateMs)
            } else {
                0L
            }

            when (op) {
                0, 1 -> { // togglePlayMute()
                    controller.togglePlayMute()
                    expectSyncGen++
                    if (prevState.isPlaying) {
                        muteSteps++
                        assertFalse("Step $step: Mute must flip isPlaying=false", controller.state.value.isPlaying)
                        assertTrue("Step $step: Mute must NEVER send service commands (no isplay=0)", stepCommands.isEmpty())
                        assertEquals("Step $step: Mute must send KillAppSync + xy.fmradio.quit", expectedTerminate, stepTerminates)
                        expectOemAlive = false
                        expectPendingSync = null
                        expectReassertsLeft = 0
                        hasDeferredPlayPending = false
                        lastTerminateMs = nowMs
                    } else {
                        assertTrue("Step $step: Play must flip isPlaying=true", controller.state.value.isPlaying)
                        assertTrue("Step $step: Play must send 0 terminate broadcasts", stepTerminates.isEmpty())
                        expectOemAlive = true
                        lastUserPlayMs = nowMs
                        if (settleRem > 0L) {
                            rapidDeferredPlaySteps++
                            assertTrue("Step $step: Rapid Play within <350ms must defer isplay=1", stepCommands.isEmpty())
                            hasDeferredPlayPending = true
                        } else {
                            assertEquals(1, stepCommands.size)
                            assertEquals(RadioServiceCommand.ACTION_IS_PLAY, stepCommands[0].action)
                            assertEquals(1, stepCommands[0].isPlay)
                            hasDeferredPlayPending = false
                        }
                    }
                }
                2, 3 -> { // setFrequencyTenths() (including occasional out-of-band inputs)
                    val raw = when (rng.nextInt(6)) {
                        0 -> 700 // below min
                        1 -> 1250 // above max
                        else -> FmRadioPresets.MIN_TENTHS + rng.nextInt(FmRadioPresets.MAX_TENTHS - FmRadioPresets.MIN_TENTHS + 1)
                    }
                    val clamped = FmRadioPresets.clampTenths(raw)
                    val wasEffPlaying = prevState.isPlaying && !hasDeferredPlayPending
                    controller.setFrequencyTenths(raw)
                    expectSyncGen++
                    assertEquals("Step $step: freq must clamp to $clamped", clamped, controller.state.value.freqTenths)
                    assertTrue("Step $step: tune must set isPlaying=true", controller.state.value.isPlaying)
                    expectOemAlive = true
                    lastUserPlayMs = nowMs
                    expectPendingSync = clamped
                    expectReassertsLeft = 3
                    if (settleRem > 0L) {
                        assertTrue("Step $step: Rapid tune within <350ms must defer dispatch", stepCommands.isEmpty())
                        assertTrue("Step $step: Rapid tune within <350ms must defer sync broadcast", stepSyncs.isEmpty())
                        hasDeferredPlayPending = true
                    } else {
                        if (wasEffPlaying) {
                            assertEquals(1, stepCommands.size)
                            assertEquals(RadioServiceCommand.METHOD_SET_FREQ, stepCommands[0].method)
                        } else {
                            assertEquals(2, stepCommands.size)
                            assertEquals(RadioServiceCommand.ACTION_IS_PLAY, stepCommands[0].action)
                            assertEquals(1, stepCommands[0].isPlay)
                            assertEquals(RadioServiceCommand.METHOD_SET_FREQ, stepCommands[1].method)
                        }
                        assertEquals(clamped * 100, stepCommands.last().paramFreqKhz)
                        assertEquals(1, stepSyncs.size)
                        assertEquals(clamped * 100, stepSyncs[0].freqKhz)
                        hasDeferredPlayPending = false
                    }
                }
                4 -> { // stepFrequency(+1 or -1)
                    val delta = if (rng.nextBoolean()) +1 else -1
                    val expectedNext = when {
                        prevState.freqTenths + delta > FmRadioPresets.MAX_TENTHS -> FmRadioPresets.MIN_TENTHS
                        prevState.freqTenths + delta < FmRadioPresets.MIN_TENTHS -> FmRadioPresets.MAX_TENTHS
                        else -> prevState.freqTenths + delta
                    }
                    controller.stepFrequency(delta)
                    expectSyncGen++
                    assertEquals(expectedNext, controller.state.value.freqTenths)
                    assertTrue(controller.state.value.isPlaying)
                    expectOemAlive = true
                    lastUserPlayMs = nowMs
                    expectPendingSync = expectedNext
                    expectReassertsLeft = 3
                    hasDeferredPlayPending = settleRem > 0L
                }
                5 -> { // seekUp() / seekDown()
                    val up = rng.nextBoolean()
                    val wasEffPlaying = prevState.isPlaying && !hasDeferredPlayPending
                    if (up) controller.seekUp() else controller.seekDown()
                    expectSyncGen++
                    assertTrue(controller.state.value.isPlaying)
                    expectOemAlive = true
                    lastUserPlayMs = nowMs
                    expectPendingSync = null
                    expectReassertsLeft = 0
                    if (settleRem > 0L) {
                        assertTrue("Step $step: Rapid seek within <350ms must defer", stepCommands.isEmpty())
                        hasDeferredPlayPending = true
                    } else {
                        val expectedAction = if (up) RadioServiceCommand.ACTION_FM_NEXT else RadioServiceCommand.ACTION_FM_PREV
                        if (wasEffPlaying) {
                            assertEquals(1, stepCommands.size)
                            assertEquals(expectedAction, stepCommands[0].action)
                        } else {
                            assertEquals(2, stepCommands.size)
                            assertEquals(RadioServiceCommand.ACTION_IS_PLAY, stepCommands[0].action)
                            assertEquals(1, stepCommands[0].isPlay)
                            assertEquals(expectedAction, stepCommands[1].action)
                        }
                        lastUserPlayMs = nowMs
                        hasDeferredPlayPending = false
                    }
                }
                6 -> { // onRadioAppOpened()
                    controller.onRadioAppOpened()
                    expectRadioOpenedAtMs = nowMs
                    expectOemAlive = true
                    if (expectPendingSync != null) expectOpenWindowGen = expectSyncGen
                }
                7 -> { // ACTION_FREQ_VALUE (FM valid or AM garbage)
                    if (rng.nextInt(4) == 0) {
                        controller.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "AM", freqStr = "999 kHz", freqAny = 999)
                        assertEquals("AM broadcast must be ignored", prevState.freqTenths, controller.state.value.freqTenths)
                    } else {
                        val oemTenths = 875 + rng.nextInt(206)
                        controller.onRadioBroadcast(
                            RadioController.ACTION_FREQ_VALUE,
                            fmOrAm = "FM1",
                            freqStr = "${oemTenths / 10}.${oemTenths % 10} MHz"
                        )
                        expectOemAlive = true
                        val inOpenWin = expectRadioOpenedAtMs != Long.MIN_VALUE && (nowMs - expectRadioOpenedAtMs) in 0L..RadioController.OEM_OPEN_WINDOW_MS
                        if (hasDeferredPlayPending && expectPendingSync != null) {
                            // CONCURRENCY-008: Stale pre-dispatch OEM echo from dying GalaRadio must be ignored
                            // while deferred tune is awaiting TERMINATE_SETTLE_MS dispatch.
                            assertEquals(
                                "CONCURRENCY-008: stale pre-dispatch OEM echo must not overwrite deferred tune",
                                expectPendingSync,
                                controller.state.value.freqTenths
                            )
                        } else if (expectPendingSync != null) {
                            if (oemTenths == expectPendingSync) {
                                expectPendingSync = null
                                expectReassertsLeft = 0
                                assertEquals(oemTenths, controller.state.value.freqTenths)
                            } else if (inOpenWin && expectReassertsLeft > 0) {
                                expectReassertsLeft--
                                assertEquals("Stale cold-open echo must not overwrite pending freq", expectPendingSync, controller.state.value.freqTenths)
                                assertTrue(stepCommands.any { it.paramFreqKhz == expectPendingSync!! * 100 })
                            } else {
                                expectPendingSync = null
                                expectReassertsLeft = 0
                                assertEquals(oemTenths, controller.state.value.freqTenths)
                            }
                        } else {
                            assertEquals(oemTenths, controller.state.value.freqTenths)
                        }
                    }
                }
                8 -> { // ACTION_UPDATE_FREQ (mix valid kHz/Double vs AM "999"/NaN/Inf/overlong/own echo)
                    when (rng.nextInt(6)) {
                        0 -> {
                            controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = "999")
                            assertEquals(prevState.freqTenths, controller.state.value.freqTenths)
                        }
                        1 -> {
                            controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = Double.NaN)
                            assertEquals(prevState.freqTenths, controller.state.value.freqTenths)
                        }
                        2 -> {
                            controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = Double.POSITIVE_INFINITY)
                            assertEquals(prevState.freqTenths, controller.state.value.freqTenths)
                        }
                        3 -> {
                            controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = "102.3" + " ".repeat(35))
                            assertEquals(prevState.freqTenths, controller.state.value.freqTenths)
                        }
                        4 -> {
                            controller.onRadioBroadcast(
                                RadioController.ACTION_UPDATE_FREQ,
                                freqAny = 95_600,
                                origin = RadioSyncBroadcast.ORIGIN_LAUNCHER
                            )
                            assertEquals("Own launcher echo must be ignored", prevState.freqTenths, controller.state.value.freqTenths)
                        }
                        else -> {
                            val khz = (875 + rng.nextInt(206)) * 100
                            controller.onRadioBroadcast(RadioController.ACTION_UPDATE_FREQ, freqAny = khz)
                            expectOemAlive = true
                            val inOpenWin = expectRadioOpenedAtMs != Long.MIN_VALUE && (nowMs - expectRadioOpenedAtMs) in 0L..RadioController.OEM_OPEN_WINDOW_MS
                            val tenths = khz / 100
                            if (hasDeferredPlayPending && expectPendingSync != null) {
                                assertEquals(
                                    "CONCURRENCY-008: stale pre-dispatch UPDATE_FREQ echo must not overwrite deferred tune",
                                    expectPendingSync,
                                    controller.state.value.freqTenths
                                )
                            } else if (expectPendingSync != null) {
                                if (tenths == expectPendingSync) {
                                    expectPendingSync = null
                                    expectReassertsLeft = 0
                                } else if (inOpenWin && expectReassertsLeft > 0) {
                                    expectReassertsLeft--
                                } else {
                                    expectPendingSync = null
                                    expectReassertsLeft = 0
                                }
                            }
                        }
                    }
                }
                9 -> { // ACTION_IS_PLAY
                    val playVal = rng.nextInt(3) // 0, 1, or invalid 2
                    controller.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = playVal)
                    if (playVal == 0) {
                        expectOemAlive = true
                        val guarded = lastUserPlayMs != Long.MIN_VALUE && (nowMs - lastUserPlayMs) in 0L until RadioController.PLAY_GPS_GUARD_MS
                        if (guarded) {
                            assertEquals(prevState.isPlaying, controller.state.value.isPlaying)
                        } else {
                            assertFalse(controller.state.value.isPlaying)
                        }
                    } else if (playVal == 1) {
                        if (!prevState.isPlaying && settleRem > 0L) {
                            assertFalse("PROTO-018: stale ACTION_IS_PLAY(1) inside settle window must be suppressed", controller.state.value.isPlaying)
                        } else {
                            expectOemAlive = true
                            assertTrue(controller.state.value.isPlaying)
                        }
                    } else {
                        assertEquals(prevState.isPlaying, controller.state.value.isPlaying)
                    }
                }
                10 -> { // ACTION_SET_AUDIO_TO_GPS
                    controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
                    expectOemAlive = true
                    val guarded = lastUserPlayMs != Long.MIN_VALUE && (nowMs - lastUserPlayMs) in 0L until RadioController.PLAY_GPS_GUARD_MS
                    if (guarded) {
                        guardedGpsEchoes++
                        assertEquals("Stale setaudiotogps within <400ms of explicit Play must NOT clobber isPlaying", prevState.isPlaying, controller.state.value.isPlaying)
                    } else {
                        assertFalse("setaudiotogps outside guard must flip isPlaying=false", controller.state.value.isPlaying)
                    }
                }
                11 -> { // ACTION_SET_AUDIO_TO_RADIO
                    controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_RADIO)
                    if (!prevState.isPlaying && settleRem > 0L) {
                        assertFalse("PROTO-018: stale ACTION_SET_AUDIO_TO_RADIO inside settle window must be suppressed", controller.state.value.isPlaying)
                    } else {
                        expectOemAlive = true
                        assertTrue(controller.state.value.isPlaying)
                    }
                }
                12 -> { // onExternalAudioTookFocus()
                    val shouldTerm = prevState.isPlaying || expectPendingSync != null || expectOemAlive
                    controller.onExternalAudioTookFocus()
                    expectSyncGen++
                    assertFalse("onExternalAudioTookFocus must leave isPlaying=false", controller.state.value.isPlaying)
                    if (shouldTerm) {
                        externalFocusTeardowns++
                        assertEquals("Step $step: Focus loss while alive/playing MUST teardown", expectedTerminate, stepTerminates)
                        expectOemAlive = false
                        lastTerminateMs = nowMs
                    } else {
                        assertTrue("Step $step: Focus loss while already torn down must NOT spam", stepTerminates.isEmpty())
                    }
                    expectPendingSync = null
                    expectReassertsLeft = 0
                    hasDeferredPlayPending = false
                }
                else -> { // Simulated clock advance (+50 / +150 / +350 / +500 / +5000 ms)
                    val dt = clockSteps[rng.nextInt(clockSteps.size)]
                    advanceClockAndFireDue(dt, step)
                }
            }
            verifyCommandAndBroadcastInvariants(step)
        }

        // Verify fuzzer actually exercised every critical race path
        assertTrue("Fuzzer must exercise mute paths ($muteSteps)", muteSteps > 10)
        assertTrue("Fuzzer must exercise rapid deferred plays ($rapidDeferredPlaySteps)", rapidDeferredPlaySteps > 0)
        assertTrue("Fuzzer must exercise external focus teardowns ($externalFocusTeardowns)", externalFocusTeardowns > 10)
        assertTrue("Fuzzer must exercise <400ms GPS guard ($guardedGpsEchoes)", guardedGpsEchoes > 0)
        assertTrue("Fuzzer must exercise real commands & broadcasts", allCommands.isNotEmpty() && allSyncs.isNotEmpty() && allTerminates.isNotEmpty())
    }

    @Test
    fun radioControllerDeterministicZombieTeardownColdBootRapidMutePlayCancelAndParsers() {
        val expectedTerminate = RadioController.buildTerminateBroadcasts()

        // 1. Cold-boot boot_xyapkstart=1: first focus loss tears down ONCE, second does NOT spam
        var nowMs = 5_000L
        val coldTerms = mutableListOf<RadioTerminateBroadcast>()
        val coldCtrl = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = {},
            clockMs = { nowMs },
            onTerminateBroadcast = { coldTerms += it }
        )
        coldCtrl.onExternalAudioTookFocus()
        assertEquals(expectedTerminate, coldTerms)
        coldTerms.clear()
        coldCtrl.onExternalAudioTookFocus()
        assertTrue("Second consecutive cold-boot focus loss must NOT spam", coldTerms.isEmpty())

        // 2. Normal FM -> freq echo -> ACTION_SET_AUDIO_TO_GPS -> onExternalAudioTookFocus() MUST dispatch teardown
        val cmds = mutableListOf<RadioServiceCommand>()
        val syncs = mutableListOf<RadioSyncBroadcast>()
        val terms = mutableListOf<RadioTerminateBroadcast>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val ctrl = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { cmds += it },
            onSendBroadcast = { syncs += it },
            scheduler = { d, task -> scheduled += d to task },
            clockMs = { nowMs },
            onTerminateBroadcast = { terms += it }
        )
        ctrl.setFrequencyTenths(1043)
        assertEquals(RadioServiceCommand.RADIO_PACKAGE, syncs.single().targetPackage)
        ctrl.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "104.3 MHz")
        nowMs += RadioController.PLAY_GPS_GUARD_MS
        ctrl.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(ctrl.state.value.isPlaying)
        terms.clear()
        ctrl.onExternalAudioTookFocus()
        assertEquals(expectedTerminate, terms)
        terms.clear()
        ctrl.onExternalAudioTookFocus()
        assertTrue(terms.isEmpty())

        // 3. Rapid Mute -> Play within 100ms defers isplay=1 by 250ms, AND muting again before timer fires cancels it!
        nowMs += RadioController.TERMINATE_SETTLE_MS
        ctrl.togglePlayMute() // Play
        assertTrue(ctrl.state.value.isPlaying)
        nowMs += 500L
        cmds.clear()
        terms.clear()
        scheduled.clear()
        ctrl.togglePlayMute() // Mute (NEVER isplay=0; sends teardown)
        assertFalse(ctrl.state.value.isPlaying)
        assertTrue(cmds.isEmpty())
        assertEquals(expectedTerminate, terms)

        nowMs += 100L
        ctrl.togglePlayMute() // Rapid Play -> deferred 250ms
        assertTrue(ctrl.state.value.isPlaying)
        assertTrue(cmds.isEmpty())
        assertEquals(1, scheduled.size)
        assertEquals(250L, scheduled[0].first)

        // Stale ACTION_SET_AUDIO_TO_GPS within <400ms must NOT clobber isPlaying=true
        nowMs += 80L
        ctrl.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertTrue("Stale setaudiotogps <400ms after Play must not flip isPlaying=false", ctrl.state.value.isPlaying)

        // Mute AGAIN before 250ms deferred timer fires -> cancels deferred Play completely!
        nowMs += 50L
        terms.clear()
        ctrl.togglePlayMute()
        assertFalse(ctrl.state.value.isPlaying)
        assertEquals(expectedTerminate, terms)
        cmds.clear()
        scheduled[0].second.invoke()
        assertTrue("Cancelled deferred Play timer must dispatch ZERO commands", cmds.isEmpty())
        assertFalse(ctrl.state.value.isPlaying)

        // 4. Cold-open 3x MAX_REASSERTS then 4th mismatch adopts OEM; seek fallback & cancel
        nowMs += RadioController.TERMINATE_SETTLE_MS
        ctrl.setFrequencyTenths(1058)
        scheduled.clear()
        ctrl.onRadioAppOpened()
        assertEquals(3, scheduled.size)
        nowMs += 200L
        repeat(3) {
            cmds.clear()
            ctrl.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "101.8 MHz")
            assertEquals(1058, ctrl.state.value.freqTenths)
            assertTrue(cmds.any { it.paramFreqKhz == 105800 })
        }
        cmds.clear()
        ctrl.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "101.8 MHz")
        assertEquals(1018, ctrl.state.value.freqTenths)
        assertTrue(cmds.isEmpty())

        // 5. RadioController parsers, FGS-first dispatch & JVM Error propagation, FmRadioPresets & Weather WMO
        assertNull(RadioController.parseAnyFreqToTenths(Any()))
        assertNull(RadioController.parseAnyFreqToTenths(Double.NaN))
        assertNull(RadioController.parseAnyFreqToTenths(Float.POSITIVE_INFINITY))
        assertNull(RadioController.parseAnyFreqToTenths(Int.MAX_VALUE.toLong() + 1L))
        assertNull(RadioController.parseBroadcastFreqUpdate("AM", "999 kHz", 999, null))
        assertNull(RadioController.parseBroadcastFreqUpdate(null, "999 кГц", null, null))
        assertNull(RadioController.parseBroadcastFreqUpdate(null, "AM1 999", null, null))
        assertNull(RadioController.parseFreqToTenths("P9 8.5", -1))
        assertEquals(1023, RadioController.parseFreqToTenths("Ch 88 102.3", -1))
        assertEquals(1043, RadioController.parseFreqToTenths("104,3 MHz", -1))
        assertEquals(1024, RadioController.parseFreqToTenths(null, 102350))
        assertEquals(1023, RadioController.parseFreqToTenths(null, 102340))
        assertNull(RadioController.parseIsPlayValue("1" + " ".repeat(40)))
        assertNull(RadioController.parseIsPlayValue(Double.NaN))
        assertNull(RadioController.parseIsPlayValue(2))
        assertEquals(true, RadioController.parseIsPlayValue("true"))
        assertEquals(false, RadioController.parseIsPlayValue("FALSE"))
        assertEquals(104.3, RadioState(freqTenths = 1043).freqMhz, 1e-9)

        // FGS-first on API >= 26, fallback on ISE/SecurityException only, null component failure, Error propagation
        var fgs = 0
        var svc = 0
        assertTrue(RadioController.dispatchServiceIntentWithFallback({ svc++; "ok" }, { fgs++; "ok" }, sdkInt = 26))
        assertEquals(1 to 0, fgs to svc)
        assertTrue(RadioController.dispatchServiceIntentWithFallback({ svc++; "ok" }, { fgs++; throw SecurityException("denied") }, sdkInt = 28))
        assertEquals(2 to 1, fgs to svc)
        assertFalse(RadioController.dispatchServiceIntentWithFallback({ svc++; "ok" }, { fgs++; throw IllegalArgumentException("bad") }, sdkInt = 28))
        assertEquals(3 to 1, fgs to svc)
        assertFalse(RadioController.dispatchServiceIntentWithFallback({ svc++; "ok" }, { null }, sdkInt = 28))
        assertEquals(3 to 1, fgs to svc)
        assertTrue(RadioController.dispatchServiceIntentWithFallback({ svc++; "ok" }, { fgs++; "unused" }, sdkInt = 25))
        assertEquals(3 to 2, fgs to svc)
        var errorPropagated = false
        try {
            RadioController.dispatchServiceIntentWithFallback({ "ok" }, { throw AssertionError("fatal") }, sdkInt = 28)
        } catch (_: AssertionError) {
            errorPropagated = true
        }
        assertTrue("JVM Error must propagate cleanly", errorPropagated)

        // FmRadioPresets & WeatherRepository WMO sanity
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse(",".repeat(10_000)))
        assertEquals(listOf(910, 956, 1005, 1038), FmRadioPresets.parse("910|956|1005|1038"))
        assertEquals(1043, FmRadioPresets.resolveNextPresetTenths(1023, FmRadioPresets.DEFAULTS, forward = true))
        assertEquals(1058, FmRadioPresets.resolveNextPresetTenths(1018, FmRadioPresets.DEFAULTS, forward = false))
        assertNull(FmRadioPresets.resolveNextPresetTenths(1023, listOf(1023, 1023, 1023, 1023), forward = true))
        assertEquals("Ясно", WeatherRepository.mapWmoCode(0).first)
        assertEquals("Дождь", WeatherRepository.mapWmoCode(63).first)
        assertEquals("Снег", WeatherRepository.mapWmoCode(73).first)
        assertEquals("Гроза", WeatherRepository.mapWmoCode(95).first)
    }
}
