package tools.hulauncher.domain

/**
 * Validates raw raster map tile bytes downloaded from OSM / mirrors or loaded from cache / MBTiles.
 * Supports PNG (OSM / disk cache / external MBTiles) and WebP (`VP8`, `VP8L`, `VP8X` for embedded/external MBTiles),
 * rejecting truncated payloads, oversized payloads (> 1 MiB), header OOM bombs, and known OSM/Carto throttle stubs.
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

    // Known valid-PNG block/placeholder payload lengths returned by OSM/Carto when throttling
    private val KNOWN_STUB_SIZES = setOf(2049, 6725, 6987)
    private const val MIN_VALID_PNG_BYTES = 501
    private const val MIN_VALID_WEBP_BYTES = 25
    const val MAX_PNG_BYTES = 1_048_576
    const val MAX_TILE_BYTES = MAX_PNG_BYTES
    const val MAX_PNG_DIMENSION = 1024
    const val MAX_WEBP_DIMENSION = 512

    /**
     * Parses PNG IHDR big-endian width (bytes 16..19) and height (bytes 20..23) before native
     * BitmapFactory decoding to block decompression OOM bombs.
     * Returns packed `(width.toLong() shl 32) or height.toLong()` on success, or `-1L` if invalid.
     */
    internal fun parsePngDimensions(bytes: ByteArray?, maxDim: Int = MAX_PNG_DIMENSION): Long {
        if (bytes == null || bytes.size < 24) return -1L
        for (i in PNG_MAGIC.indices) {
            if (bytes[i] != PNG_MAGIC[i]) return -1L
        }
        for (i in IHDR_LEN_AND_TYPE.indices) {
            if (bytes[8 + i] != IHDR_LEN_AND_TYPE[i]) return -1L
        }
        val width = ((bytes[16].toInt() and 0xFF) shl 24) or
            ((bytes[17].toInt() and 0xFF) shl 16) or
            ((bytes[18].toInt() and 0xFF) shl 8) or
            (bytes[19].toInt() and 0xFF)
        val height = ((bytes[20].toInt() and 0xFF) shl 24) or
            ((bytes[21].toInt() and 0xFF) shl 16) or
            ((bytes[22].toInt() and 0xFF) shl 8) or
            (bytes[23].toInt() and 0xFF)
        if (width !in 1..maxDim || height !in 1..maxDim) return -1L
        if (bytes.size >= 29) {
            val colorType = bytes[25].toInt() and 0xFF
            if (colorType != 0 && colorType != 2 && colorType != 3 && colorType != 4 && colorType != 6) {
                return -1L
            }
            if (bytes[26].toInt() != 0 || bytes[27].toInt() != 0) return -1L
            if ((bytes[28].toInt() and 0xFF) > 1) return -1L
        }
        return (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }

    /**
     * Parses WebP (`RIFF`/`WEBP` with `VP8 `, `VP8L`, or `VP8X` chunk) canvas dimensions
     * before native BitmapFactory decoding to block OOM bombs (`1..maxDim`).
     * Returns packed `(width.toLong() shl 32) or height.toLong()` on success, or `-1L` if invalid.
     */
    internal fun parseWebpDimensions(bytes: ByteArray?, maxDim: Int = MAX_WEBP_DIMENSION): Long {
        if (bytes == null || bytes.size < MIN_VALID_WEBP_BYTES) return -1L
        for (i in RIFF_MAGIC.indices) {
            if (bytes[i] != RIFF_MAGIC[i]) return -1L
            if (bytes[8 + i] != WEBP_MAGIC[i]) return -1L
        }
        val riffSize = readLeUInt32(bytes, 4)
        if (riffSize < 12L || riffSize + 8L > bytes.size.toLong()) return -1L
        if (bytes[12] != 0x56.toByte() || bytes[13] != 0x50.toByte() || bytes[14] != 0x38.toByte()) {
            return -1L
        }
        val chunkSize = readLeUInt32(bytes, 16)
        if (12L + chunkSize > riffSize) return -1L
        val width: Int
        val height: Int
        when (bytes[15].toInt() and 0xFF) {
            0x20 -> { // "VP8 " (lossy keyframe)
                val dims = parseVp8LossyDims(bytes, 20, chunkSize)
                if (dims < 0L) return -1L
                width = unpackWidth(dims)
                height = unpackHeight(dims)
            }
            0x4C -> { // "VP8L" (lossless)
                val dims = parseVp8lDims(bytes, 20, chunkSize)
                if (dims < 0L) return -1L
                width = unpackWidth(dims)
                height = unpackHeight(dims)
            }
            0x58 -> { // "VP8X" (extended)
                if (bytes.size < 30 || chunkSize != 10L) return -1L
                width = readLeUInt24(bytes, 24) + 1
                height = readLeUInt24(bytes, 27) + 1
                if (width !in 1..maxDim || height !in 1..maxDim) return -1L
                if (width.toLong() * height.toLong() > 0xFFFF_FFFFL) return -1L
                if (!validateVp8xSubChunks(bytes, 8L + riffSize, width, height, maxDim)) return -1L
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
        if ((frameTag and 0x01) != 0) return -1L
        if (((frameTag ushr 1) and 0x07) > 3) return -1L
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
        maxDim: Int
    ): Boolean {
        var pos = 30L
        while (pos + 8L <= riffEnd) {
            val fourCcOff = pos.toInt()
            val subSize = readLeUInt32(bytes, fourCcOff + 4)
            if (pos + 8L + subSize > riffEnd) return false
            val payloadOff = (pos + 8L).toInt()
            when {
                matchesFourCc(bytes, fourCcOff, 0x56, 0x50, 0x38, 0x20) -> { // "VP8 "
                    val dims = parseVp8LossyDims(bytes, payloadOff, subSize)
                    if (dims < 0L || unpackWidth(dims) != canvasWidth || unpackHeight(dims) != canvasHeight) {
                        return false
                    }
                }
                matchesFourCc(bytes, fourCcOff, 0x56, 0x50, 0x38, 0x4C) -> { // "VP8L"
                    val dims = parseVp8lDims(bytes, payloadOff, subSize)
                    if (dims < 0L || unpackWidth(dims) != canvasWidth || unpackHeight(dims) != canvasHeight) {
                        return false
                    }
                }
                matchesFourCc(bytes, fourCcOff, 0x41, 0x4E, 0x4D, 0x46) -> { // "ANMF"
                    if (!validateAnmfChunk(bytes, payloadOff, subSize, canvasWidth, canvasHeight, maxDim)) {
                        return false
                    }
                }
                matchesFourCc(bytes, fourCcOff, 0x56, 0x50, 0x38, 0x58) -> { // "VP8X"
                    return false
                }
            }
            pos += 8L + subSize + (subSize and 1L)
        }
        return true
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
            if (innerPos + 8L + innerSize > anmfEnd) return false
            val innerPayloadOff = (innerPos + 8L).toInt()
            when {
                matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x20) -> { // "VP8 "
                    val dims = parseVp8LossyDims(bytes, innerPayloadOff, innerSize)
                    if (dims < 0L || unpackWidth(dims) != frameW || unpackHeight(dims) != frameH) {
                        return false
                    }
                    imageChunks++
                }
                matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x4C) -> { // "VP8L"
                    val dims = parseVp8lDims(bytes, innerPayloadOff, innerSize)
                    if (dims < 0L || unpackWidth(dims) != frameW || unpackHeight(dims) != frameH) {
                        return false
                    }
                    imageChunks++
                }
                matchesFourCc(bytes, innerFourCcOff, 0x41, 0x4E, 0x4D, 0x46) ||
                    matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x58) -> {
                    return false
                }
            }
            innerPos += 8L + innerSize + (innerSize and 1L)
        }
        return imageChunks == 1 && innerPos >= anmfEnd
    }

    private fun matchesFourCc(bytes: ByteArray, off: Int, b0: Int, b1: Int, b2: Int, b3: Int): Boolean =
        (bytes[off].toInt() and 0xFF) == b0 &&
            (bytes[off + 1].toInt() and 0xFF) == b1 &&
            (bytes[off + 2].toInt() and 0xFF) == b2 &&
            (bytes[off + 3].toInt() and 0xFF) == b3

    /**
     * Validates a full raster PNG tile (size bounds, known throttle stubs, PNG magic & IHDR dims)
     * and returns packed `(width shl 32) or height`, or `-1L` if invalid.
     * Avoids a second native `BitmapFactory.Options.inJustDecodeBounds` JNI pass on every tile.
     */
    internal fun parseValidPngTileDimensions(bytes: ByteArray?): Long {
        if (bytes == null) return -1L
        if (bytes.size < MIN_VALID_PNG_BYTES || bytes.size > MAX_PNG_BYTES) return -1L
        if (bytes.size in KNOWN_STUB_SIZES) return -1L
        return parsePngDimensions(bytes, MAX_PNG_DIMENSION)
    }

    /** Validates a WebP raster tile (size bounds <= [MAX_TILE_BYTES] and 1..[MAX_WEBP_DIMENSION] px). */
    internal fun parseValidWebpTileDimensions(bytes: ByteArray?): Long {
        if (bytes == null) return -1L
        if (bytes.size < MIN_VALID_WEBP_BYTES || bytes.size > MAX_TILE_BYTES) return -1L
        return parseWebpDimensions(bytes, MAX_WEBP_DIMENSION)
    }

    /** Validates either a PNG or WebP raster tile and returns packed `(width shl 32) or height`, or `-1L`. */
    fun parseValidTileDimensions(bytes: ByteArray?): Long {
        if (bytes == null || bytes.size < MIN_VALID_WEBP_BYTES || bytes.size > MAX_TILE_BYTES) return -1L
        return when (bytes[0]) {
            PNG_MAGIC[0] -> parseValidPngTileDimensions(bytes)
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

    fun isValidPngTile(bytes: ByteArray?): Boolean =
        parseValidPngTileDimensions(bytes) >= 0L

    internal fun isValidWebpTile(bytes: ByteArray?): Boolean =
        parseValidWebpTileDimensions(bytes) >= 0L

    internal fun isValidTile(bytes: ByteArray?): Boolean =
        parseValidTileDimensions(bytes) >= 0L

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
