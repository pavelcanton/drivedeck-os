package tools.hulauncher.domain

import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * Single-source-of-truth SQLite3 / PNG / WebP header magic and tile-size ceiling constants
 * shared across `domain/` ([TileValidation]) and `data/` (`MbtilesReader`).
 */
object TileHeaderConstants {
    const val SQLITE_HEADER_BYTES = 100
    const val SQLITE_HEADER_MAGIC_ASCII = "SQLite format 3\u0000"
    const val MIN_VALID_PNG_BYTES = 67
    const val MIN_VALID_WEBP_BYTES = 26
    const val MAX_TILE_BYTES = 1_048_576
    const val MAX_PNG_DIMENSION = 1024
    const val MAX_WEBP_DIMENSION = 512
    const val MAX_ANMF_FRAMES = 256
    const val PNG_FIRST_BYTE: Byte = 0x89.toByte()
    const val RIFF_FIRST_BYTE: Byte = 0x52

    private val SQLITE_MAGIC_BYTES: ByteArray = byteArrayOf(
        0x53, 0x51, 0x4C, 0x69, 0x74, 0x65, 0x20, 0x66,
        0x6F, 0x72, 0x6D, 0x61, 0x74, 0x20, 0x33, 0x00
    )
    private val PNG_MAGIC_BYTES: ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val RIFF_MAGIC_BYTES: ByteArray = byteArrayOf(0x52, 0x49, 0x46, 0x46)
    private val WEBP_MAGIC_BYTES: ByteArray = byteArrayOf(0x57, 0x45, 0x42, 0x50)

    fun hasSqliteHeaderMagic(bytes: ByteArray): Boolean = matchesPrefix(bytes, 0, SQLITE_MAGIC_BYTES)
    fun hasPngMagic(bytes: ByteArray): Boolean = matchesPrefix(bytes, 0, PNG_MAGIC_BYTES)
    fun hasRiffWebpMagic(bytes: ByteArray): Boolean =
        matchesPrefix(bytes, 0, RIFF_MAGIC_BYTES) && matchesPrefix(bytes, 8, WEBP_MAGIC_BYTES)

    private fun matchesPrefix(bytes: ByteArray, offset: Int, magic: ByteArray): Boolean {
        if (bytes.size < offset + magic.size) return false
        for (i in magic.indices) {
            if (bytes[offset + i] != magic[i]) return false
        }
        return true
    }
}

/**
 * Validates raw raster map tile bytes downloaded from OSM / mirrors or loaded from cache / MBTiles.
 * Enforces full ISO/IEC 15948 PNG parity (CRC-32 on ALL critical chunks, non-empty IDAT >= 6 B,
 * PLTE colorType & entry limits, unknown critical chunk and reserved 3rd-byte rejection), full
 * RFC 9649 / RFC 6386 WebP parity (`VP8 ` first_part_size > 0, `VP8L` chunkSize > 5, `VP8X`/`ALPH`/
 * `ANIM`/`ANMF` ordering & frame bounds), and exact SHA-256 online throttle-stub rejection.
 */
object TileValidation {
    private val IHDR_LEN_AND_TYPE = byteArrayOf(
        0x00, 0x00, 0x00, 0x0D, // IHDR length = 13
        0x49, 0x48, 0x44, 0x52  // "IHDR"
    )
    private const val IEND_CRC32 = 0xAE426082L
    private const val MIN_IDAT_ZLIB_BYTES = 6L
    private val HEX_LOWER = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    /**
     * Default set of verified lowercase SHA-256 digests for HTTP 200 throttle/policy-blocked PNG stubs.
     * Intentionally empty: OSMF Fastly enforces tile usage policy via HTTP 403/429 status codes
     * (rejected at the HTTP layer by `OsmTileHttpClient`) and does not publish a static canonical
     * SHA-256 stub corpus, so no synthetic digests are fabricated here.
     * Callers/operators with verified observed throttle-stub digests may pass them via
     * `isValidPngTile(bytes, blockedStubSha256 = ...)`; byte-size-only filtering is prohibited so
     * legitimate 2049/6725/6987-byte PNG map tiles are NEVER falsely rejected online or offline.
     */
    val KNOWN_HTTP_STUB_SHA256: Set<String> = emptySet()

    const val MIN_VALID_PNG_BYTES = TileHeaderConstants.MIN_VALID_PNG_BYTES
    const val MIN_VALID_WEBP_BYTES = TileHeaderConstants.MIN_VALID_WEBP_BYTES
    const val MAX_PNG_BYTES = TileHeaderConstants.MAX_TILE_BYTES
    const val MAX_TILE_BYTES = TileHeaderConstants.MAX_TILE_BYTES
    const val MAX_PNG_DIMENSION = TileHeaderConstants.MAX_PNG_DIMENSION
    const val MAX_WEBP_DIMENSION = TileHeaderConstants.MAX_WEBP_DIMENSION
    const val MAX_ANMF_FRAMES = TileHeaderConstants.MAX_ANMF_FRAMES

    /** Computes lowercase hex SHA-256 digest of [bytes]. */
    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_LOWER[v ushr 4]
            out[i * 2 + 1] = HEX_LOWER[v and 0x0F]
        }
        return String(out)
    }

    internal fun isKnownHttpThrottleStub(
        bytes: ByteArray,
        stubSha256Digests: Set<String> = KNOWN_HTTP_STUB_SHA256
    ): Boolean = stubSha256Digests.isNotEmpty() && sha256Hex(bytes) in stubSha256Digests

    /**
     * Parses PNG IHDR big-endian width/height, W3C (colorType, bitDepth) legality, and IHDR CRC-32
     * (when bytes.size >= 33) before native BitmapFactory decoding to block OOM bombs and corrupt headers.
     * Returns packed `(width.toLong() shl 32) or height.toLong()` on success, or `-1L` if invalid.
     */
    internal fun parsePngDimensions(bytes: ByteArray?, maxDim: Int = MAX_PNG_DIMENSION): Long {
        if (bytes == null || bytes.size < 24 || maxDim <= 0) return -1L
        if (!TileHeaderConstants.hasPngMagic(bytes)) return -1L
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
        if (bytes.size >= 33 && !verifyChunkCrc32(bytes, 12, 17, 29)) return -1L
        return (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }

    private fun verifyChunkCrc32(bytes: ByteArray, typeOff: Int, lengthWithType: Int, crcOff: Int): Boolean {
        val crc = CRC32()
        crc.update(bytes, typeOff, lengthWithType)
        return crc.value == readBeUInt32(bytes, crcOff)
    }

    private fun isValidPngBitDepth(colorType: Int, bitDepth: Int): Boolean = when (colorType) {
        0 -> bitDepth == 1 || bitDepth == 2 || bitDepth == 4 || bitDepth == 8 || bitDepth == 16
        2, 4, 6 -> bitDepth == 8 || bitDepth == 16
        3 -> bitDepth == 1 || bitDepth == 2 || bitDepth == 4 || bitDepth == 8
        else -> false
    }

    private fun validatePngChunks(bytes: ByteArray): Boolean {
        val bitDepth = bytes[24].toInt() and 0xFF
        val colorType = bytes[25].toInt() and 0xFF
        val maxPlteBytesForIndexed = 3L * minOf(256, 1 shl bitDepth).toLong()
        var pos = 33
        var sawPlte = false
        var idatCount = 0
        var totalIdatBytes = 0L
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
            // ISO/IEC 15948 §5.4: 3rd byte reserved bit MUST be 0 (uppercase ASCII letter)
            val b2 = bytes[tOff + 2].toInt() and 0xFF
            if (b2 !in 0x41..0x5A) return false
            val isCritical = (bytes[tOff].toInt() and 0xFF) in 0x41..0x5A
            val crcOff = (pos.toLong() + 8L + chunkLen).toInt()
            val lenWithType = (4L + chunkLen).toInt()

            when {
                matchesFourCc(bytes, tOff, 0x49, 0x48, 0x44, 0x52) -> return false // duplicate IHDR
                matchesFourCc(bytes, tOff, 0x50, 0x4C, 0x54, 0x45) -> { // PLTE
                    if (colorType == 0 || colorType == 4) return false
                    if (sawPlte || idatCount > 0 || chunkLen == 0L || chunkLen % 3L != 0L || chunkLen > 768L) {
                        return false
                    }
                    if (colorType == 3 && chunkLen > maxPlteBytesForIndexed) return false
                    if (!verifyChunkCrc32(bytes, tOff, lenWithType, crcOff)) return false
                    sawPlte = true
                }
                matchesFourCc(bytes, tOff, 0x49, 0x44, 0x41, 0x54) -> { // IDAT
                    if (sawIdatEnded) return false
                    if (!verifyChunkCrc32(bytes, tOff, lenWithType, crcOff)) return false
                    idatCount++
                    totalIdatBytes += chunkLen
                }
                matchesFourCc(bytes, tOff, 0x49, 0x45, 0x4E, 0x44) -> { // IEND must be last
                    return chunkLen == 0L && readBeUInt32(bytes, pos + 8) == IEND_CRC32 &&
                        nextPos == bytes.size.toLong() && idatCount >= 1 &&
                        totalIdatBytes >= MIN_IDAT_ZLIB_BYTES && (colorType != 3 || sawPlte)
                }
                else -> {
                    if (isCritical) return false // Unknown critical chunk (e.g. CgBI, XXXX)
                    if (idatCount > 0) sawIdatEnded = true
                }
            }
            pos = nextPos.toInt()
        }
        return false
    }

    /**
     * Parses WebP (`RIFF`/`WEBP` with `VP8 `, `VP8L`, or `VP8X` chunk) canvas dimensions
     * enforcing RFC 9649 exact RIFF end alignment, mandatory 0x00 odd-chunk padding,
     * VP8 `show_frame == 1` & `first_part_size > 0`, VP8L `chunkSize > 5`, and strict VP8X/ALPH/ANIM/ANMF rules.
     */
    internal fun parseWebpDimensions(bytes: ByteArray?, maxDim: Int = MAX_WEBP_DIMENSION): Long {
        if (bytes == null || bytes.size < MIN_VALID_WEBP_BYTES || maxDim <= 0) return -1L
        if (!TileHeaderConstants.hasRiffWebpMagic(bytes)) return -1L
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
                val flags = bytes[20].toInt() and 0xFF
                val isAnimated = (flags and 0x02) != 0
                val hasAlphaFlag = (flags and 0x10) != 0
                width = readLeUInt24(bytes, 24) + 1
                height = readLeUInt24(bytes, 27) + 1
                if (width !in 1..maxDim || height !in 1..maxDim || width.toLong() * height.toLong() > 0xFFFF_FFFFL) return -1L
                if (!validateVp8xSubChunks(bytes, 8L + riffSize, width, height, maxDim, isAnimated, hasAlphaFlag)) return -1L
            }
            else -> return -1L
        }
        if (width > maxDim || height > maxDim) return -1L
        return (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }

    private fun parseVp8LossyDims(bytes: ByteArray, payloadOff: Int, chunkSize: Long): Long {
        if (chunkSize <= 10L || payloadOff.toLong() + chunkSize > bytes.size.toLong()) {
            return -1L
        }
        val frameTag = readLeUInt24(bytes, payloadOff)
        if ((frameTag and 0x01) != 0) return -1L // keyframe bit must be 0
        if (((frameTag ushr 1) and 0x07) > 3) return -1L // version 0..3
        if (((frameTag ushr 4) and 0x01) != 1) return -1L // RFC 6386 show_frame must be 1
        val firstPartSize = (frameTag ushr 5).toLong()
        if (firstPartSize <= 0L || 10L + firstPartSize > chunkSize) return -1L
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
        if (chunkSize <= 5L || payloadOff.toLong() + chunkSize > bytes.size.toLong()) {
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
        isAnimated: Boolean,
        hasAlphaFlag: Boolean
    ): Boolean {
        var pos = 30L
        var staticImageChunks = 0
        var animChunks = 0
        var anmfChunks = 0
        var alphChunks = 0
        while (pos + 8L <= riffEnd) {
            val fourCcOff = pos.toInt()
            val subSize = readLeUInt32(bytes, fourCcOff + 4)
            val pad = subSize and 1L
            if (pos + 8L + subSize + pad > riffEnd) return false
            if (pad == 1L && bytes[(pos + 8L + subSize).toInt()] != 0.toByte()) return false
            val payloadOff = (pos + 8L).toInt()
            when {
                matchesFourCc(bytes, fourCcOff, 0x41, 0x4C, 0x50, 0x48) -> { // "ALPH"
                    if (isAnimated || !hasAlphaFlag || subSize < 1L || alphChunks > 0 || staticImageChunks > 0) return false
                    alphChunks++
                }
                matchesFourCc(bytes, fourCcOff, 0x56, 0x50, 0x38, 0x20) -> { // "VP8 "
                    if (isAnimated) return false
                    val dims = parseVp8LossyDims(bytes, payloadOff, subSize)
                    if (dims < 0L || unpackWidth(dims) != canvasWidth || unpackHeight(dims) != canvasHeight) {
                        return false
                    }
                    staticImageChunks++
                }
                matchesFourCc(bytes, fourCcOff, 0x56, 0x50, 0x38, 0x4C) -> { // "VP8L"
                    if (isAnimated || alphChunks > 0) return false
                    val dims = parseVp8lDims(bytes, payloadOff, subSize)
                    if (dims < 0L || unpackWidth(dims) != canvasWidth || unpackHeight(dims) != canvasHeight) {
                        return false
                    }
                    staticImageChunks++
                }
                matchesFourCc(bytes, fourCcOff, 0x41, 0x4E, 0x49, 0x4D) -> { // "ANIM"
                    if (!isAnimated || subSize != 6L || animChunks > 0 || anmfChunks > 0) return false
                    animChunks++
                }
                matchesFourCc(bytes, fourCcOff, 0x41, 0x4E, 0x4D, 0x46) -> { // "ANMF"
                    if (!isAnimated || animChunks != 1 || anmfChunks >= MAX_ANMF_FRAMES) return false
                    if (!validateAnmfChunk(bytes, payloadOff, subSize, canvasWidth, canvasHeight, maxDim, hasAlphaFlag)) {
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
        maxDim: Int,
        hasAlphaFlag: Boolean
    ): Boolean {
        if (subSize < 16L) return false
        val frameX = readLeUInt24(bytes, payloadOff).toLong() * 2L
        val frameY = readLeUInt24(bytes, payloadOff + 3).toLong() * 2L
        val frameW = readLeUInt24(bytes, payloadOff + 6) + 1
        val frameH = readLeUInt24(bytes, payloadOff + 9) + 1
        if (frameW > maxDim ||
            frameH > maxDim ||
            frameX + frameW.toLong() > canvasWidth.toLong() ||
            frameY + frameH.toLong() > canvasHeight.toLong()
        ) {
            return false
        }
        var innerPos = payloadOff.toLong() + 16L
        val anmfEnd = payloadOff.toLong() + subSize
        var imageChunks = 0
        var alphChunks = 0
        while (innerPos + 8L <= anmfEnd) {
            val innerFourCcOff = innerPos.toInt()
            val innerSize = readLeUInt32(bytes, innerFourCcOff + 4)
            val innerPad = innerSize and 1L
            if (innerPos + 8L + innerSize + innerPad > anmfEnd) return false
            if (innerPad == 1L && bytes[(innerPos + 8L + innerSize).toInt()] != 0.toByte()) return false
            val innerPayloadOff = (innerPos + 8L).toInt()
            when {
                matchesFourCc(bytes, innerFourCcOff, 0x41, 0x4C, 0x50, 0x48) -> { // "ALPH"
                    if (!hasAlphaFlag || innerSize < 1L || alphChunks > 0 || imageChunks > 0) return false
                    alphChunks++
                }
                matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x20) -> { // "VP8 "
                    val dims = parseVp8LossyDims(bytes, innerPayloadOff, innerSize)
                    if (dims < 0L || unpackWidth(dims) != frameW || unpackHeight(dims) != frameH) return false
                    imageChunks++
                }
                matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x4C) -> { // "VP8L"
                    if (alphChunks > 0) return false
                    val dims = parseVp8lDims(bytes, innerPayloadOff, innerSize)
                    if (dims < 0L || unpackWidth(dims) != frameW || unpackHeight(dims) != frameH) return false
                    imageChunks++
                }
                matchesFourCc(bytes, innerFourCcOff, 0x41, 0x4E, 0x49, 0x4D) || // nested "ANIM"
                    matchesFourCc(bytes, innerFourCcOff, 0x41, 0x4E, 0x4D, 0x46) || // nested "ANMF"
                    matchesFourCc(bytes, innerFourCcOff, 0x56, 0x50, 0x38, 0x58) -> return false // nested "VP8X"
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
     * Validates a full raster PNG tile (size bounds 67..1MiB, optional exact SHA-256 HTTP throttle-stub
     * rejection, PNG magic, W3C IHDR bitDepth/colorType + CRC-32, >=6 B CRC-verified IDAT, and trailing IEND).
     */
    @JvmOverloads
    internal fun parseValidPngTileDimensions(
        bytes: ByteArray?,
        rejectHttpStubs: Boolean = false,
        stubSha256Digests: Set<String> = KNOWN_HTTP_STUB_SHA256
    ): Long {
        if (bytes == null) return -1L
        if (bytes.size < MIN_VALID_PNG_BYTES || bytes.size > MAX_PNG_BYTES) return -1L
        val dims = parsePngDimensions(bytes, MAX_PNG_DIMENSION)
        if (dims < 0L || !validatePngChunks(bytes)) return -1L
        if (rejectHttpStubs && isKnownHttpThrottleStub(bytes, stubSha256Digests)) return -1L
        return dims
    }

    /** Validates a WebP raster tile (size bounds 26..[MAX_TILE_BYTES] and 1..[MAX_WEBP_DIMENSION] px). */
    internal fun parseValidWebpTileDimensions(bytes: ByteArray?): Long {
        if (bytes == null) return -1L
        if (bytes.size < MIN_VALID_WEBP_BYTES || bytes.size > MAX_TILE_BYTES) return -1L
        return parseWebpDimensions(bytes, MAX_WEBP_DIMENSION)
    }

    /**
     * Validates an offline or cached PNG/WebP raster tile and returns packed `(width shl 32) or height`,
     * or `-1L`.
     */
    fun parseValidTileDimensions(bytes: ByteArray?, rejectHttpStubs: Boolean = false): Long {
        if (bytes == null || bytes.size < MIN_VALID_WEBP_BYTES || bytes.size > MAX_TILE_BYTES) return -1L
        return when (bytes[0]) {
            TileHeaderConstants.PNG_FIRST_BYTE -> parseValidPngTileDimensions(bytes, rejectHttpStubs)
            TileHeaderConstants.RIFF_FIRST_BYTE -> parseValidWebpTileDimensions(bytes)
            else -> -1L
        }
    }

    fun unpackWidth(packedDims: Long): Int = (packedDims ushr 32).toInt()
    fun unpackHeight(packedDims: Long): Int = (packedDims and 0xFFFFFFFFL).toInt()

    internal fun hasValidPngDimensions(bytes: ByteArray?, maxDim: Int = MAX_PNG_DIMENSION): Boolean =
        parsePngDimensions(bytes, maxDim) >= 0L

    internal fun hasValidWebpDimensions(bytes: ByteArray?, maxDim: Int = MAX_WEBP_DIMENSION): Boolean =
        parseWebpDimensions(bytes, maxDim) >= 0L

    /**
     * Online HTTP PNG validator used by OsmTileHttpClient: validates PNG structure and rejects
     * any tile whose exact lowercase SHA-256 matches [blockedStubSha256] (when non-empty).
     */
    @JvmOverloads
    fun isValidPngTile(
        bytes: ByteArray?,
        blockedStubSha256: Set<String> = KNOWN_HTTP_STUB_SHA256
    ): Boolean =
        parseValidPngTileDimensions(
            bytes = bytes,
            rejectHttpStubs = true,
            stubSha256Digests = blockedStubSha256
        ) >= 0L

    /** Offline MBTiles / disk-cache PNG validator: accepts genuine 67..1MiB PNGs without stub hash filtering. */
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
