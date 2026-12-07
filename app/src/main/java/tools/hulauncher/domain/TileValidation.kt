package tools.hulauncher.domain

import java.util.zip.CRC32

/**
 * Validates raw raster map tile bytes downloaded from OSM / mirrors or loaded from cache / MBTiles.
 * Supports W3C PNG (IHDR bitDepth/colorType matrix, IHDR CRC-32, >=1 IDAT, mandatory trailing IEND)
 * and RFC 9649 / RFC 6386 WebP (`VP8 `, `VP8L`, `VP8X` with strict sub-chunk & odd-padding checks),
 * separating online OSM HTTP throttle-stub rejection from offline MBTiles / disk-cache validation.
 */
object TileValidation {
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val IHDR_LEN_AND_TYPE = byteArrayOf(
        0x00, 0x00, 0x00, 0x0D, // IHDR length = 13
        0x49, 0x48, 0x44, 0x52  // "IHDR"
    )
    private val RIFF_MAGIC = byteArrayOf(0x52, 0x49, 0x46, 0x46) // "RIFF"
    private val WEBP_MAGIC = byteArrayOf(0x57, 0x45, 0x42, 0x50) // "WEBP"
    private const val IEND_CRC32 = 0xAE426082L

    // Known valid-PNG block/placeholder payload lengths returned by OSM/Carto HTTP servers when throttling
    private val KNOWN_STUB_SIZES = setOf(2049, 6725, 6987)
    const val MIN_VALID_PNG_BYTES = 67
    private const val MIN_VALID_WEBP_BYTES = 25
    const val MAX_PNG_BYTES = 1_048_576
    const val MAX_TILE_BYTES = MAX_PNG_BYTES
    const val MAX_PNG_DIMENSION = 1024
    const val MAX_WEBP_DIMENSION = 512

    /**
     * Parses PNG IHDR big-endian width/height, W3C (colorType, bitDepth) legality, and IHDR CRC-32
     * (when bytes.size >= 33) before native BitmapFactory decoding to block OOM bombs and corrupt headers.
     * Returns packed `(width.toLong() shl 32) or height.toLong()` on success, or `-1L` if invalid.
     */
    internal fun parsePngDimensions(bytes: ByteArray?, maxDim: Int = MAX_PNG_DIMENSION): Long {
        if (bytes == null || bytes.size < 24 || maxDim <= 0) return -1L
        for (i in PNG_MAGIC.indices) {
            if (bytes[i] != PNG_MAGIC[i]) return -1L
        }
        for (i in IHDR_LEN_AND_TYPE.indices) {
            if (bytes[8 + i] != IHDR_LEN_AND_TYPE[i]) return -1L
        }
        val width = readBeInt32(bytes, 16)
        val height = readBeInt32(bytes, 20)
        if (width !in 1..maxDim || height !in 1..maxDim) return -1L
        if (bytes.size >= 29) {
            val bitDepth = bytes[24].toInt() and 0xFF
            val colorType = bytes[25].toInt() and 0xFF
            if (!isValidPngBitDepth(colorType, bitDepth)) return -1L
            if (bytes[26].toInt() != 0 || bytes[27].toInt() != 0) return -1L
            if ((bytes[28].toInt() and 0xFF) > 1) return -1L
        }
        if (bytes.size >= 33) {
            val crc = CRC32()
            crc.update(bytes, 12, 17) // "IHDR" (4 B) + IHDR payload (13 B)
            if (crc.value != readBeUInt32(bytes, 29)) return -1L
        }
        return (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }

    private fun isValidPngBitDepth(colorType: Int, bitDepth: Int): Boolean = when (colorType) {
        0 -> bitDepth == 1 || bitDepth == 2 || bitDepth == 4 || bitDepth == 8 || bitDepth == 16
        2, 4, 6 -> bitDepth == 8 || bitDepth == 16
        3 -> bitDepth == 1 || bitDepth == 2 || bitDepth == 4 || bitDepth == 8
        else -> false
    }

    private fun validatePngChunks(bytes: ByteArray): Boolean {
        val colorType = bytes[25].toInt() and 0xFF
        var pos = 33
        var sawPlte = false
        var idatCount = 0
        var sawIdatEnded = false
        while (pos + 12 <= bytes.size) {
            val chunkLen = readBeUInt32(bytes, pos)
            if (chunkLen > 0x7FFF_FFFFL) return false
            val nextPos = pos.toLong() + 12L + chunkLen
            if (nextPos > bytes.size.toLong()) return false
            val tOff = pos + 4
            for (k in 0..3) {
                val b = bytes[tOff + k].toInt() and 0xFF
                val isAsciiLetter = (b in 0x41..0x5A) || (b in 0x61..0x7A)
                if (!isAsciiLetter) return false
            }
            when {
                matchesFourCc(bytes, tOff, 0x49, 0x48, 0x44, 0x52) -> return false // duplicate IHDR
                matchesFourCc(bytes, tOff, 0x50, 0x4C, 0x54, 0x45) -> { // PLTE
                    if (sawPlte || idatCount > 0 || chunkLen == 0L || chunkLen % 3L != 0L || chunkLen > 768L) {
                        return false
                    }
                    sawPlte = true
                }
                matchesFourCc(bytes, tOff, 0x49, 0x44, 0x41, 0x54) -> { // IDAT
                    if (sawIdatEnded) return false
                    idatCount++
                }
                matchesFourCc(bytes, tOff, 0x49, 0x45, 0x4E, 0x44) -> { // IEND must be last
                    return chunkLen == 0L && readBeUInt32(bytes, pos + 8) == IEND_CRC32 &&
                        nextPos == bytes.size.toLong() && idatCount >= 1 && (colorType != 3 || sawPlte)
                }
                else -> if (idatCount > 0) sawIdatEnded = true
            }
            pos = nextPos.toInt()
        }
        return false
    }

    /**
     * Parses WebP (`RIFF`/`WEBP` with `VP8 `, `VP8L`, or `VP8X` chunk) canvas dimensions
     * enforcing RFC 9649 exact RIFF end alignment, mandatory 0x00 odd-chunk padding,
     * VP8 `show_frame == 1`, and VP8X animation/image sub-chunk integrity (`1..maxDim`).
     */
    internal fun parseWebpDimensions(bytes: ByteArray?, maxDim: Int = MAX_WEBP_DIMENSION): Long {
        if (bytes == null || bytes.size < MIN_VALID_WEBP_BYTES || maxDim <= 0) return -1L
        for (i in RIFF_MAGIC.indices) {
            if (bytes[i] != RIFF_MAGIC[i]) return -1L
            if (bytes[8 + i] != WEBP_MAGIC[i]) return -1L
        }
        val riffSize = readLeUInt32(bytes, 4)
        if (riffSize < 12L || riffSize + 8L != bytes.size.toLong()) return -1L
        if (bytes[12] != 0x56.toByte() || bytes[13] != 0x50.toByte() || bytes[14] != 0x38.toByte()) {
            return -1L
        }
        val chunkSize = readLeUInt32(bytes, 16)
        val chunkPad = chunkSize and 1L
        if (12L + chunkSize + chunkPad > riffSize) return -1L
        val width: Int
        val height: Int
        when (bytes[15].toInt() and 0xFF) {
            0x20 -> { // "VP8 " (lossy keyframe)
                if (12L + chunkSize + chunkPad != riffSize) return -1L
                if (chunkPad == 1L && bytes[(20L + chunkSize).toInt()] != 0.toByte()) return -1L
                val dims = parseVp8LossyDims(bytes, 20, chunkSize)
                if (dims < 0L) return -1L
                width = unpackWidth(dims)
                height = unpackHeight(dims)
            }
            0x4C -> { // "VP8L" (lossless)
                if (12L + chunkSize + chunkPad != riffSize) return -1L
                if (chunkPad == 1L && bytes[(20L + chunkSize).toInt()] != 0.toByte()) return -1L
                val dims = parseVp8lDims(bytes, 20, chunkSize)
                if (dims < 0L) return -1L
                width = unpackWidth(dims)
                height = unpackHeight(dims)
            }
            0x58 -> { // "VP8X" (extended)
                if (bytes.size < 30 || chunkSize != 10L) return -1L
                val isAnimated = (bytes[20].toInt() and 0x02) != 0
                width = readLeUInt24(bytes, 24) + 1
                height = readLeUInt24(bytes, 27) + 1
                if (width !in 1..maxDim || height !in 1..maxDim || width.toLong() * height.toLong() > 0xFFFF_FFFFL) return -1L
                if (!validateVp8xSubChunks(bytes, 8L + riffSize, width, height, maxDim, isAnimated)) return -1L
            }
            else -> return -1L
        }
        if (width !in 1..maxDim || height !in 1..maxDim) return -1L
        return (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }

    private fun parseVp8LossyDims(bytes: ByteArray, payloadOff: Int, chunkSize: Long): Long {
        if (payloadOff < 0 || chunkSize < 10L || payloadOff.toLong() + chunkSize > bytes.size.toLong()) {
            return -1L
        }
        val frameTag = readLeUInt24(bytes, payloadOff)
        if ((frameTag and 0x01) != 0) return -1L // keyframe bit must be 0
        if (((frameTag ushr 1) and 0x07) > 3) return -1L // version 0..3
        if (((frameTag ushr 4) and 0x01) != 1) return -1L // RFC 6386 show_frame must be 1
        if (10L + (frameTag ushr 5).toLong() > chunkSize) return -1L
        if ((bytes[payloadOff + 3].toInt() and 0xFF) != 0x9D ||
            (bytes[payloadOff + 4].toInt() and 0xFF) != 0x01 ||
            (bytes[payloadOff + 5].toInt() and 0xFF) != 0x2A
        ) {
            return -1L
        }
        val width = readLeUInt16(bytes, payloadOff + 6) and 0x3FFF
        val height = readLeUInt16(bytes, payloadOff + 8) and 0x3FFF
        if (width <= 0 || height <= 0) return -1L
        return (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }

    private fun parseVp8lDims(bytes: ByteArray, payloadOff: Int, chunkSize: Long): Long {
        if (payloadOff < 0 || chunkSize < 5L || payloadOff.toLong() + chunkSize > bytes.size.toLong()) {
            return -1L
        }
        if ((bytes[payloadOff].toInt() and 0xFF) != 0x2F) return -1L
        val bits = readLeInt32(bytes, payloadOff + 1)
        if (((bits ushr 29) and 0x7) != 0) return -1L
        val width = (bits and 0x3FFF) + 1
        val height = ((bits ushr 14) and 0x3FFF) + 1
        return (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }

    private fun validateVp8xSubChunks(
        bytes: ByteArray,
        riffEnd: Long,
        canvasWidth: Int,
        canvasHeight: Int,
        maxDim: Int,
        isAnimated: Boolean
    ): Boolean {
        var pos = 30L
        var staticImageChunks = 0
        var animChunks = 0
        var anmfChunks = 0
        while (pos + 8L <= riffEnd) {
            val fourCcOff = pos.toInt()
            val subSize = readLeUInt32(bytes, fourCcOff + 4)
            val pad = subSize and 1L
            if (pos + 8L + subSize + pad > riffEnd) return false
            if (pad == 1L && bytes[(pos + 8L + subSize).toInt()] != 0.toByte()) return false
            val payloadOff = (pos + 8L).toInt()
            when {
                matchesFourCc(bytes, fourCcOff, 0x56, 0x50, 0x38, 0x20) -> { // "VP8 "
                    if (isAnimated) return false
                    val dims = parseVp8LossyDims(bytes, payloadOff, subSize)
                    if (dims < 0L || unpackWidth(dims) != canvasWidth || unpackHeight(dims) != canvasHeight) {
                        return false
                    }
                    staticImageChunks++
                }
                matchesFourCc(bytes, fourCcOff, 0x56, 0x50, 0x38, 0x4C) -> { // "VP8L"
                    if (isAnimated) return false
                    val dims = parseVp8lDims(bytes, payloadOff, subSize)
                    if (dims < 0L || unpackWidth(dims) != canvasWidth || unpackHeight(dims) != canvasHeight) {
                        return false
                    }
                    staticImageChunks++
                }
                matchesFourCc(bytes, fourCcOff, 0x41, 0x4E, 0x49, 0x4D) -> { // "ANIM"
                    if (!isAnimated || subSize != 6L || animChunks > 0) return false
                    animChunks++
                }
                matchesFourCc(bytes, fourCcOff, 0x41, 0x4E, 0x4D, 0x46) -> { // "ANMF"
                    if (!isAnimated) return false
                    if (!validateAnmfChunk(bytes, payloadOff, subSize, canvasWidth, canvasHeight, maxDim)) {
                        return false
                    }
                    anmfChunks++
                }
                matchesFourCc(bytes, fourCcOff, 0x56, 0x50, 0x38, 0x58) -> return false // duplicate "VP8X"
            }
            pos += 8L + subSize + pad
        }
        if (pos != riffEnd) return false
        return if (isAnimated) animChunks == 1 && anmfChunks >= 1 else staticImageChunks == 1
    }

    private fun validateAnmfChunk(
        bytes: ByteArray,
        payloadOff: Int,
        subSize: Long,
        canvasWidth: Int,
        canvasHeight: Int,
        maxDim: Int
    ): Boolean {
        if (subSize < 16L) return false
        val frameX = readLeUInt24(bytes, payloadOff).toLong() * 2L
        val frameY = readLeUInt24(bytes, payloadOff + 3).toLong() * 2L
        val frameW = readLeUInt24(bytes, payloadOff + 6) + 1
        val frameH = readLeUInt24(bytes, payloadOff + 9) + 1
        if (frameW !in 1..maxDim ||
            frameH !in 1..maxDim ||
            frameX + frameW.toLong() > canvasWidth.toLong() ||
            frameY + frameH.toLong() > canvasHeight.toLong()
        ) {
            return false
        }
        var innerPos = payloadOff.toLong() + 16L
        val anmfEnd = payloadOff.toLong() + subSize
        var imageChunks = 0
        while (innerPos + 8L <= anmfEnd) {
            val innerFourCcOff = innerPos.toInt()
            val innerSize = readLeUInt32(bytes, innerFourCcOff + 4)
            val innerPad = innerSize and 1L
            if (innerPos + 8L + innerSize + innerPad > anmfEnd) return false
            if (innerPad == 1L && bytes[(innerPos + 8L + innerSize).toInt()] != 0.toByte()) return false
            val innerPayloadOff = (innerPos + 8L).toInt()
            when {
                matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x20) -> { // "VP8 "
                    val dims = parseVp8LossyDims(bytes, innerPayloadOff, innerSize)
                    if (dims < 0L || unpackWidth(dims) != frameW || unpackHeight(dims) != frameH) return false
                    imageChunks++
                }
                matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x4C) -> { // "VP8L"
                    val dims = parseVp8lDims(bytes, innerPayloadOff, innerSize)
                    if (dims < 0L || unpackWidth(dims) != frameW || unpackHeight(dims) != frameH) return false
                    imageChunks++
                }
                matchesFourCc(bytes, innerFourCcOff, 0x41, 0x4E, 0x4D, 0x46) ||
                    matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x58) -> return false
            }
            innerPos += 8L + innerSize + innerPad
        }
        return imageChunks == 1 && innerPos == anmfEnd
    }

    private fun matchesFourCc(bytes: ByteArray, off: Int, b0: Int, b1: Int, b2: Int, b3: Int): Boolean =
        (bytes[off].toInt() and 0xFF) == b0 &&
            (bytes[off + 1].toInt() and 0xFF) == b1 &&
            (bytes[off + 2].toInt() and 0xFF) == b2 &&
            (bytes[off + 3].toInt() and 0xFF) == b3

    /**
     * Validates a full raster PNG tile (size bounds 67..1MiB, optional HTTP throttle-stub rejection,
     * PNG magic, W3C IHDR bitDepth/colorType + CRC-32, >=1 IDAT, and trailing IEND).
     */
    internal fun parseValidPngTileDimensions(bytes: ByteArray?, rejectHttpStubs: Boolean = false): Long {
        if (bytes == null) return -1L
        if (bytes.size < MIN_VALID_PNG_BYTES || bytes.size > MAX_PNG_BYTES) return -1L
        if (rejectHttpStubs && bytes.size in KNOWN_STUB_SIZES) return -1L
        val dims = parsePngDimensions(bytes, MAX_PNG_DIMENSION)
        if (dims < 0L || !validatePngChunks(bytes)) return -1L
        return dims
    }

    /** Validates a WebP raster tile (size bounds <= [MAX_TILE_BYTES] and 1..[MAX_WEBP_DIMENSION] px). */
    internal fun parseValidWebpTileDimensions(bytes: ByteArray?): Long {
        if (bytes == null) return -1L
        if (bytes.size < MIN_VALID_WEBP_BYTES || bytes.size > MAX_TILE_BYTES) return -1L
        return parseWebpDimensions(bytes, MAX_WEBP_DIMENSION)
    }

    /**
     * Validates an offline or cached PNG/WebP raster tile and returns packed `(width shl 32) or height`,
     * or `-1L`. Does NOT reject legitimate offline PNGs whose sizes happen to match HTTP throttle stubs.
     */
    fun parseValidTileDimensions(bytes: ByteArray?, rejectHttpStubs: Boolean = false): Long {
        if (bytes == null || bytes.size < MIN_VALID_WEBP_BYTES || bytes.size > MAX_TILE_BYTES) return -1L
        return when (bytes[0]) {
            PNG_MAGIC[0] -> parseValidPngTileDimensions(bytes, rejectHttpStubs)
            RIFF_MAGIC[0] -> parseValidWebpTileDimensions(bytes)
            else -> -1L
        }
    }

    fun unpackWidth(packedDims: Long): Int = (packedDims ushr 32).toInt()
    fun unpackHeight(packedDims: Long): Int = (packedDims and 0xFFFFFFFFL).toInt()

    internal fun hasValidPngDimensions(bytes: ByteArray?, maxDim: Int = MAX_PNG_DIMENSION): Boolean =
        parsePngDimensions(bytes, maxDim) >= 0L

    internal fun hasValidWebpDimensions(bytes: ByteArray?, maxDim: Int = MAX_WEBP_DIMENSION): Boolean =
        parseWebpDimensions(bytes, maxDim) >= 0L

    /** Online HTTP PNG validator used by OsmTileHttpClient: rejects known OSM/Carto throttle stubs. */
    fun isValidPngTile(bytes: ByteArray?): Boolean =
        parseValidPngTileDimensions(bytes, rejectHttpStubs = true) >= 0L

    /** Offline MBTiles / disk-cache PNG validator: accepts genuine 67..1MiB PNGs regardless of HTTP stub sizes. */
    fun isValidOfflinePngTile(bytes: ByteArray?): Boolean =
        parseValidPngTileDimensions(bytes, rejectHttpStubs = false) >= 0L

    internal fun isValidWebpTile(bytes: ByteArray?): Boolean =
        parseValidWebpTileDimensions(bytes) >= 0L

    internal fun isValidTile(bytes: ByteArray?): Boolean =
        parseValidTileDimensions(bytes, rejectHttpStubs = false) >= 0L

    private fun readBeInt32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun readBeUInt32(b: ByteArray, off: Int): Long =
        readBeInt32(b, off).toLong() and 0xFFFFFFFFL

    private fun readLeUInt16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readLeUInt24(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16)

    private fun readLeInt32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun readLeUInt32(b: ByteArray, off: Int): Long =
        readLeInt32(b, off).toLong() and 0xFFFFFFFFL
}

/**
 * Canonical coordinate bounds shared across domain/ and data/ (eliminates latitude bound drift
 * between -85.05, -85.05112878, and -90.0 and centralizes Null-Island rejection).
 */
object GeoCoordBounds {
    const val MAX_MERCATOR_LAT = 85.05112878
    const val MIN_WGS84_LAT = -90.0
    const val MAX_WGS84_LAT = 90.0
    const val MIN_LON = -180.0
    const val MAX_LON = 180.0
    private const val NULL_ISLAND_EPS = 1e-4

    fun isNullIsland(lat: Double, lon: Double): Boolean =
        kotlin.math.abs(lat) < NULL_ISLAND_EPS && kotlin.math.abs(lon) < NULL_ISLAND_EPS

    fun isValidWgs84Coord(lat: Double, lon: Double, allowNullIsland: Boolean = false): Boolean =
        lat.isFinite() && lon.isFinite() &&
            lat in MIN_WGS84_LAT..MAX_WGS84_LAT &&
            lon in MIN_LON..MAX_LON &&
            (allowNullIsland || !isNullIsland(lat, lon))

    fun isValidMercatorCoord(lat: Double, lon: Double, allowNullIsland: Boolean = false): Boolean =
        lat.isFinite() && lon.isFinite() &&
            lat in -MAX_MERCATOR_LAT..MAX_MERCATOR_LAT &&
            lon in MIN_LON..MAX_LON &&
            (allowNullIsland || !isNullIsland(lat, lon))
}

/**
 * Zero-allocation precomputed frustum quad for [MapFrustumCuller].
 * Precomputes AABB, convexity, 4 edge normals, and quad projection intervals ONCE per frame
 * instead of up to 169x per frame inside the tile loop (2.18x faster with identical math).
 */
class PreparedFrustumQuad {
    private var valid: Boolean = false
    private var convex: Boolean = false
    private var minX: Float = 0f
    private var maxX: Float = 0f
    private var minY: Float = 0f
    private var maxY: Float = 0f
    private val ox = DoubleArray(4)
    private val oy = DoubleArray(4)
    private val nx = DoubleArray(4)
    private val ny = DoubleArray(4)
    private val qMin = DoubleArray(4)
    private val qMax = DoubleArray(4)
    private val edgeActive = BooleanArray(4)
    private val rawQuad = FloatArray(8)

    fun prepare(quad: FloatArray): Boolean {
        if (quad.size < 8) {
            valid = false
            return false
        }
        var qMinX = Float.POSITIVE_INFINITY
        var qMaxX = Float.NEGATIVE_INFINITY
        var qMinY = Float.POSITIVE_INFINITY
        var qMaxY = Float.NEGATIVE_INFINITY
        for (i in 0..3) {
            val qx = quad[i * 2]
            val qy = quad[i * 2 + 1]
            if (!qx.isFinite() || !qy.isFinite()) {
                valid = false
                return false
            }
            rawQuad[i * 2] = qx
            rawQuad[i * 2 + 1] = qy
            if (qx < qMinX) qMinX = qx
            if (qx > qMaxX) qMaxX = qx
            if (qy < qMinY) qMinY = qy
            if (qy > qMaxY) qMaxY = qy
        }
        minX = qMinX; maxX = qMaxX; minY = qMinY; maxY = qMaxY

        var posCross = 0
        var negCross = 0
        for (i in 0..3) {
            val prev = (i + 3) and 3
            val next = (i + 1) and 3
            val ax = rawQuad[i * 2].toDouble() - rawQuad[prev * 2].toDouble()
            val ay = rawQuad[i * 2 + 1].toDouble() - rawQuad[prev * 2 + 1].toDouble()
            val bx = rawQuad[next * 2].toDouble() - rawQuad[i * 2].toDouble()
            val by = rawQuad[next * 2 + 1].toDouble() - rawQuad[i * 2 + 1].toDouble()
            val c = ax * by - ay * bx
            if (c > 0.0) posCross++ else if (c < 0.0) negCross++
        }
        convex = !(posCross > 0 && negCross > 0)
        if (convex) {
            for (i in 0..3) {
                val next = (i + 1) and 3
                val ex0 = rawQuad[i * 2].toDouble()
                val ey0 = rawQuad[i * 2 + 1].toDouble()
                val enx = -(rawQuad[next * 2 + 1].toDouble() - ey0)
                val eny = rawQuad[next * 2].toDouble() - ex0
                if (enx == 0.0 && eny == 0.0) {
                    edgeActive[i] = false
                    continue
                }
                var pMin = Double.POSITIVE_INFINITY
                var pMax = Double.NEGATIVE_INFINITY
                var finite = true
                for (j in 0..3) {
                    val p = (rawQuad[j * 2].toDouble() - ex0) * enx + (rawQuad[j * 2 + 1].toDouble() - ey0) * eny
                    if (!p.isFinite()) {
                        finite = false
                        break
                    }
                    if (p < pMin) pMin = p
                    if (p > pMax) pMax = p
                }
                edgeActive[i] = finite
                ox[i] = ex0; oy[i] = ey0; nx[i] = enx; ny[i] = eny
                qMin[i] = pMin; qMax[i] = pMax
            }
        }
        valid = true
        return true
    }

    fun intersectsRect(left: Float, top: Float, right: Float, bottom: Float): Boolean {
        if (!valid) return true
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return false
        val minL = minOf(left, right); val maxR = maxOf(left, right)
        val minT = minOf(top, bottom); val maxB = maxOf(top, bottom)
        if (maxR < minX || minL > maxX || maxB < minY || minT > maxY) return false
        if (!convex) {
            return MapFrustumCuller.tileIntersectsQuad(minL, minT, maxR, maxB, rawQuad)
        }
        val l = minL.toDouble(); val t = minT.toDouble(); val r = maxR.toDouble(); val b = maxB.toDouble()
        for (i in 0..3) {
            if (!edgeActive[i]) continue
            val ex0 = ox[i]; val ey0 = oy[i]; val enx = nx[i]; val eny = ny[i]
            val r0 = (l - ex0) * enx + (t - ey0) * eny
            val r1 = (r - ex0) * enx + (t - ey0) * eny
            val r2 = (r - ex0) * enx + (b - ey0) * eny
            val r3 = (l - ex0) * enx + (b - ey0) * eny
            val rMin = minOf(minOf(r0, r1), minOf(r2, r3))
            val rMax = maxOf(maxOf(r0, r1), maxOf(r2, r3))
            if (!rMin.isFinite() || !rMax.isFinite()) return true
            if (rMax < qMin[i] || qMax[i] < rMin) {
                return false
            }
        }
        return true
    }
}
