package tools.hulauncher.domain

import kotlin.math.abs

/**
 * Pure FM broadcast band bounds, preset normalization/serialization codec, and
 * saved-station fallback stepping rules (zero Android dependencies, 100% JVM-testable).
 */
object FmRadioPresets {
    const val MIN_TENTHS = 875   // 87.5 MHz
    const val MAX_TENTHS = 1080  // 108.0 MHz
    const val MIN_MHZ = 87.5
    const val MAX_MHZ = 108.0
    const val PRESET_COUNT = 4

    /** Hard cap on serialized SharedPreferences length to prevent OOM/ANR on corrupt strings. */
    const val MAX_ENCODED_LEN = 128

    val DEFAULTS: List<Int> = listOf(1018, 1023, 1043, 1058)

    fun formatTenths(tenths: Int): String {
        val v = tenths.toLong()
        val sign = if (v < 0L) "-" else ""
        val mag = abs(v)
        return "$sign${mag / 10L}.${mag % 10L}"
    }

    fun clampTenths(tenths: Int): Int = tenths.coerceIn(MIN_TENTHS, MAX_TENTHS)

    fun clampMhz(mhz: Double): Double =
        if (mhz.isNaN()) MIN_MHZ else mhz.coerceIn(MIN_MHZ, MAX_MHZ)

    fun normalize(presetsTenths: List<Int>): List<Int> =
        List(PRESET_COUNT) { index ->
            val value = presetsTenths.getOrNull(index)
            if (value != null && value in MIN_TENTHS..MAX_TENTHS) value else DEFAULTS[index]
        }

    fun withSlot(presetsTenths: List<Int>, slotIndex: Int, freqTenths: Int): List<Int> {
        val normalized = normalize(presetsTenths)
        if (slotIndex !in 0 until PRESET_COUNT) return normalized
        val clamped = clampTenths(freqTenths)
        if (normalized[slotIndex] == clamped) return normalized
        return List(PRESET_COUNT) { i -> if (i == slotIndex) clamped else normalized[i] }
    }

    fun parse(raw: String?): List<Int> {
        if (raw == null || raw.length > MAX_ENCODED_LEN || raw.isBlank()) return DEFAULTS
        val tokens = raw.split(',', '|', limit = PRESET_COUNT + 1)
        return List(PRESET_COUNT) { index ->
            val parsed = tokens.getOrNull(index)?.trim()?.toIntOrNull()
            if (parsed != null && parsed in MIN_TENTHS..MAX_TENTHS) parsed else DEFAULTS[index]
        }
    }

    internal fun encodeNormalized(normalized: List<Int>): String =
        normalized.joinToString(",")

    internal fun encode(presetsTenths: List<Int>): String =
        encodeNormalized(normalize(presetsTenths))

    /**
     * Picks the next/previous station from the launcher's preset list when GalaRadio has no
     * scanned stations to cycle. Follows slot order when currently tuned to a preset, or jumps
     * to the nearest directional preset (wrapping cleanly) when tuned between presets.
     */
    fun resolveNextPresetTenths(
        currentTenths: Int,
        presetsTenths: List<Int>,
        forward: Boolean
    ): Int? {
        val distinct = presetsTenths.filter { it in MIN_TENTHS..MAX_TENTHS }.distinct()
        if (distinct.isEmpty()) return null
        if (distinct.size == 1) return distinct[0].takeIf { it != currentTenths }
        val currentIdx = distinct.indexOf(currentTenths)
        if (currentIdx >= 0) {
            val targetIdx = if (forward) {
                (currentIdx + 1) % distinct.size
            } else {
                (currentIdx - 1 + distinct.size) % distinct.size
            }
            return distinct[targetIdx]
        }
        val sorted = distinct.sorted()
        return if (forward) {
            sorted.firstOrNull { it > currentTenths } ?: sorted.first()
        } else {
            sorted.lastOrNull { it < currentTenths } ?: sorted.last()
        }
    }
}
