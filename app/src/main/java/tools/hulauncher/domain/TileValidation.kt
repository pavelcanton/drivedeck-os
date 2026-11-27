package tools.hulauncher.domain

/**
 * Validates raw raster map tile bytes downloaded from OSM / mirrors or loaded from cache / MBTiles.
 * Rejects truncated payloads, oversized payloads (> 1 MiB), non-PNG payloads, PNG IHDR OOM bombs
 * (> 1024px in width or height), and known OSM / Carto rate-limit block stubs.
 */
object TileValidation {
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val IHDR_LEN_AND_TYPE = byteArrayOf(
        0x00, 0x00, 0x00, 0x0D, // IHDR length = 13
        0x49, 0x48, 0x44, 0x52  // "IHDR"
    )

    // Known valid-PNG block/placeholder payload lengths returned by OSM/Carto when throttling
    private val KNOWN_STUB_SIZES = setOf(2049, 6725, 6987)
    private const val MIN_VALID_PNG_BYTES = 501
    const val MAX_PNG_BYTES = 1_048_576
    const val MAX_PNG_DIMENSION = 1024

    /**
     * Parses PNG IHDR big-endian width (bytes 16..19) and height (bytes 20..23) before native
     * BitmapFactory decoding to block decompression OOM bombs.
     * Returns packed `(width.toLong() shl 32) or height.toLong()` on success, or `-1L` if invalid.
     */
    fun parsePngDimensions(bytes: ByteArray?, maxDim: Int = MAX_PNG_DIMENSION): Long {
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
        return (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }

    /**
     * Validates a full raster PNG tile (size bounds, known throttle stubs, PNG magic & IHDR dims)
     * and returns packed `(width shl 32) or height`, or `-1L` if invalid.
     * Avoids a second native `BitmapFactory.Options.inJustDecodeBounds` JNI pass on every tile.
     */
    fun parseValidPngTileDimensions(bytes: ByteArray?): Long {
        if (bytes == null) return -1L
        if (bytes.size < MIN_VALID_PNG_BYTES || bytes.size > MAX_PNG_BYTES) return -1L
        if (bytes.size in KNOWN_STUB_SIZES) return -1L
        return parsePngDimensions(bytes, MAX_PNG_DIMENSION)
    }

    fun unpackWidth(packedDims: Long): Int = (packedDims ushr 32).toInt()
    fun unpackHeight(packedDims: Long): Int = (packedDims and 0xFFFFFFFFL).toInt()

    fun hasValidPngDimensions(bytes: ByteArray?, maxDim: Int = MAX_PNG_DIMENSION): Boolean =
        parsePngDimensions(bytes, maxDim) >= 0L

    fun isValidPngTile(bytes: ByteArray?): Boolean =
        parseValidPngTileDimensions(bytes) >= 0L
}
