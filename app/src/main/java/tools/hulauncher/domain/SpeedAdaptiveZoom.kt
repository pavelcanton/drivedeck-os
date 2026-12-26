package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.math.BigDecimal
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Speed-adaptive map zoom controller with hysteresis confirmation,
 * manual override cooldown, and emergency-braking immediate unlock.
 */
class SpeedAdaptiveZoom(
    initialZoom: Int = 16,
    minZoom: Int = 6,
    maxZoom: Int = 18,
    hysteresisMs: Long = 3_500L,
    manualCooldownMs: Long = 20_000L,
    emergencyDeltaKmh: Double = 30.0
) {
    private val safeMinZoom: Int = minOf(minZoom, maxZoom).coerceIn(0, 30)
    private val safeMaxZoom: Int = maxOf(minZoom, maxZoom).coerceIn(0, 30)
    private val safeHysteresisMs: Long = hysteresisMs.coerceAtLeast(0L)
    private val safeCooldownMs: Long = manualCooldownMs.coerceAtLeast(0L)
    private val safeEmergencyDeltaKmh: Double =
        if (emergencyDeltaKmh.isFinite() && emergencyDeltaKmh > 0.0) emergencyDeltaKmh else 30.0

    var currentZoom: Int = initialZoom.coerceIn(safeMinZoom, safeMaxZoom)
        private set

    private var candidateZoom: Int? = null
    private var candidateSinceMs: Long = 0L

    private var manualOverrideActive: Boolean = false
    private var manualOverrideSinceMs: Long = Long.MIN_VALUE
    private var manualOverrideUntilMs: Long = Long.MIN_VALUE
    private var speedAtManualOverrideKmh: Double = 0.0

    fun isManualOverrideActive(nowMs: Long): Boolean =
        manualOverrideActive && (nowMs < manualOverrideUntilMs || manualOverrideUntilMs == Long.MAX_VALUE)

    /**
     * Applies a manual zoom change (buttons or pinch) and locks auto-zoom for [manualCooldownMs].
     */
    fun onManualZoom(newZoom: Int, currentSpeedKmh: Double, nowMs: Long): Int {
        currentZoom = newZoom.coerceIn(safeMinZoom, safeMaxZoom)
        if (safeCooldownMs > 0L) {
            manualOverrideActive = true
            manualOverrideSinceMs = nowMs
            manualOverrideUntilMs = if (nowMs > Long.MAX_VALUE - safeCooldownMs) {
                Long.MAX_VALUE
            } else {
                nowMs + safeCooldownMs
            }
        } else {
            manualOverrideActive = false
            manualOverrideSinceMs = Long.MIN_VALUE
            manualOverrideUntilMs = Long.MIN_VALUE
        }
        speedAtManualOverrideKmh = if (currentSpeedKmh.isFinite() && currentSpeedKmh >= 0.0) currentSpeedKmh else 0.0
        candidateZoom = null
        return currentZoom
    }

    /**
     * Updates auto-zoom from current vehicle speed in km/h and monotonic timestamp [nowMs].
     * Set [allowEmergencyUnlock] = false for non-GPS fallback / signal-loss ticks so cell-tower
     * fallback (speed=0) does not falsely trigger emergency-brake unlock while manual zoom is locked.
     */
    fun update(speedKmh: Double, nowMs: Long, allowEmergencyUnlock: Boolean = true): Int {
        if (!speedKmh.isFinite()) return currentZoom
        val clampedSpeed = if (speedKmh < 0.0) 0.0 else speedKmh

        if (manualOverrideActive && nowMs < manualOverrideSinceMs) {
            manualOverrideSinceMs = nowMs
            manualOverrideUntilMs = if (nowMs > Long.MAX_VALUE - safeCooldownMs) {
                Long.MAX_VALUE
            } else {
                nowMs + safeCooldownMs
            }
        }

        if (isManualOverrideActive(nowMs)) {
            val speedDelta = abs(clampedSpeed - speedAtManualOverrideKmh)
            if (allowEmergencyUnlock && speedDelta >= safeEmergencyDeltaKmh) {
                // Emergency braking / abrupt acceleration unlocks auto-zoom immediately
                manualOverrideActive = false
                manualOverrideSinceMs = Long.MIN_VALUE
                manualOverrideUntilMs = Long.MIN_VALUE
                candidateZoom = null
            } else {
                return currentZoom
            }
        } else if (manualOverrideActive) {
            manualOverrideActive = false
            manualOverrideSinceMs = Long.MIN_VALUE
            manualOverrideUntilMs = Long.MIN_VALUE
        }

        val target = targetZoomForSpeed(clampedSpeed).coerceIn(safeMinZoom, safeMaxZoom)
        if (target == currentZoom) {
            candidateZoom = null
            return currentZoom
        }

        if (candidateZoom != target) {
            candidateZoom = target
            candidateSinceMs = nowMs
            if (safeHysteresisMs > 0L) return currentZoom
        }

        if (nowMs < candidateSinceMs) {
            candidateSinceMs = nowMs
            return currentZoom
        }

        val rawElapsed = nowMs - candidateSinceMs
        val dwellElapsed = if (rawElapsed < 0L) Long.MAX_VALUE else rawElapsed
        if (dwellElapsed >= safeHysteresisMs) {
            currentZoom = target
            candidateZoom = null
        }
        return currentZoom
    }

    companion object {
        /**
         * Four-band highway/city driving curve:
         * - < 30 km/h (or NaN): 17 (parking / intersections)
         * - 30..69.99 km/h: 16 (city driving)
         * - 70..89.99 km/h: 15 (suburban avenues)
         * - >= 90 km/h: 14 (R-255 Siberia highway)
         */
        fun targetZoomForSpeed(speedKmh: Double): Int = when {
            speedKmh.isNaN() || speedKmh < 30.0 -> 17
            speedKmh < 70.0 -> 16
            speedKmh < 90.0 -> 15
            else -> 14
        }
    }
}

/**
 * Icon categories for offline GPS Saved Places (Russian automotive presets).
 * Kept in ProGuard/R8 via `app/proguard-rules.pro`.
 */
enum class SavedPlaceIcon(val labelRu: String) {
    HOME("Дом"),
    WORK("Работа"),
    GARAGE("Гараж"),
    DACHA("Дача"),
    FUEL("АЗС"),
    SERVICE("СТО"),
    PIN("Точка")
}

@Immutable
data class SavedPlace(
    val id: String,
    val label: String,
    val lat: Double,
    val lon: Double,
    val icon: SavedPlaceIcon = SavedPlaceIcon.PIN
)

/**
 * Pure 7-method catalog for offline Saved Places (max 8 slots, Mercator-bounded,
 * BiDi/control/delimiter stripped, `Locale.US` `geo:` URI compatible with `YandexLinkParser`).
 */
object SavedPlacesCatalog {
    const val MAX_PLACES = 8
    const val MAX_LABEL_LEN = 18
    private const val MAX_ID_LEN = 32
    private const val MAX_ENCODED_LEN = 2_048
    private const val MAX_MERCATOR_LAT = 85.05112878
    private const val MAX_LON = 180.0

    fun sanitizeList(raw: List<SavedPlace>): List<SavedPlace> {
        if (raw.isEmpty()) return emptyList()
        val seenIds = HashSet<String>(minOf(raw.size, MAX_PLACES) * 2)
        val out = ArrayList<SavedPlace>(minOf(raw.size, MAX_PLACES))
        for ((idx, item) in raw.withIndex()) {
            if (out.size >= MAX_PLACES) break
            val clean = sanitizePlace(item, idx) ?: continue
            if (seenIds.add(clean.id)) {
                out.add(clean)
            }
        }
        return out
    }

    fun upsert(existing: List<SavedPlace>, place: SavedPlace): List<SavedPlace> {
        val base = sanitizeList(existing)
        val hasExplicitId = normalizeExplicitId(place.id).isNotEmpty()
        val clean = if (hasExplicitId) {
            sanitizePlace(place, base.size) ?: return base
        } else {
            val existingIds = base.mapTo(HashSet(base.size * 2)) { it.id }
            var idxCandidate = base.size
            var generated = sanitizePlace(place, idxCandidate) ?: return base
            while (generated.id in existingIds) {
                idxCandidate++
                generated = sanitizePlace(place, idxCandidate) ?: return base
            }
            generated
        }
        val idx = base.indexOfFirst { it.id == clean.id }
        if (idx >= 0) {
            return base.toMutableList().apply { set(idx, clean) }
        }
        if (base.size >= MAX_PLACES) return base
        return base + clean
    }

    fun remove(existing: List<SavedPlace>, id: String): List<SavedPlace> {
        val base = sanitizeList(existing)
        val normalizedId = normalizeExplicitId(id)
        if (normalizedId.isEmpty()) return base
        return base.filterNot { it.id == normalizedId }
    }

    fun toGeoUri(place: SavedPlace): String {
        val clean = sanitizePlace(place, 0) ?: return ""
        val encodedLabel = URLEncoder.encode(clean.label, StandardCharsets.UTF_8.name())
        val latStr = formatCoord(clean.lat)
        val lonStr = formatCoord(clean.lon)
        return "geo:$latStr,$lonStr?q=$latStr,$lonStr($encodedLabel)"
    }

    fun encode(places: List<SavedPlace>): String {
        val clean = sanitizeList(places)
        if (clean.isEmpty()) return ""
        return clean.joinToString(";") { p ->
            "${p.id}|${p.icon.name}|${formatCoord(p.lat)}|${formatCoord(p.lon)}|${p.label}"
        }
    }

    fun decode(raw: String?): List<SavedPlace> {
        if (raw.isNullOrBlank() || raw.length > MAX_ENCODED_LEN) return emptyList()
        val records = raw.split(';')
        val seenIds = HashSet<String>(MAX_PLACES * 2)
        val out = ArrayList<SavedPlace>(minOf(records.size, MAX_PLACES))
        for ((idx, rec) in records.withIndex()) {
            if (out.size >= MAX_PLACES) break
            if (rec.isBlank()) continue
            val parts = rec.split('|')
            if (parts.size < 5) continue
            val icon = SavedPlaceIcon.entries.firstOrNull { it.name == parts[1].trim() } ?: SavedPlaceIcon.PIN
            val lat = parts[2].trim().toDoubleOrNull() ?: continue
            val lon = parts[3].trim().toDoubleOrNull() ?: continue
            val label = parts.subList(4, parts.size).joinToString(" ")
            val clean = sanitizePlace(SavedPlace(id = parts[0], label = label, lat = lat, lon = lon, icon = icon), idx) ?: continue
            if (seenIds.add(clean.id)) {
                out.add(clean)
            }
        }
        return out
    }

    fun formatDistanceAndBearingRu(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double
    ): String {
        if (!isValidMercatorCoord(fromLat, fromLon) || !isValidMercatorCoord(toLat, toLon)) return ""
        val distM = TileCoordMath.haversineMeters(fromLat, fromLon, toLat, toLon)
        if (!distM.isFinite() || distM < 0.0) return ""
        val roundedMeters = distM.roundToInt()
        val distStr = if (roundedMeters < 1_000) {
            "$roundedMeters м"
        } else {
            val roundedTenthsKm = (distM / 100.0).roundToInt()
            if (roundedTenthsKm < 100) {
                String.format(Locale.US, "%.1f км", roundedTenthsKm / 10.0)
            } else {
                "${(distM / 1_000.0).roundToInt()} км"
            }
        }
        if (distM < 10.0) return distStr
        val lat1 = Math.toRadians(fromLat)
        val lat2 = Math.toRadians(toLat)
        val dLon = Math.toRadians(toLon - fromLon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        val bearingDeg = Math.toDegrees(atan2(y, x))
        val compass = TileCoordMath.headingToRussianCompass(bearingDeg)
        return "$distStr • $compass"
    }

    internal fun isValidMercatorCoord(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() &&
            lat in -MAX_MERCATOR_LAT..MAX_MERCATOR_LAT &&
            lon in -MAX_LON..MAX_LON &&
            !(lat == 0.0 && lon == 0.0)

    internal fun sanitizeLabel(raw: String?, fallbackIcon: SavedPlaceIcon = SavedPlaceIcon.PIN): String {
        if (raw.isNullOrBlank()) return fallbackIcon.labelRu
        val sb = StringBuilder(minOf(raw.length, MAX_LABEL_LEN))
        var i = 0
        while (i < raw.length && sb.length < MAX_LABEL_LEN) {
            val ch = raw[i]
            when {
                ch.isHighSurrogate() -> {
                    if (i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                        val cp = Character.toCodePoint(ch, raw[i + 1])
                        val type = Character.getType(cp)
                        val skip = isUnicodeNoncharacter(cp) ||
                            type == Character.FORMAT.toInt() ||
                            type == Character.PRIVATE_USE.toInt()
                        if (!skip) {
                            if (sb.length + 2 > MAX_LABEL_LEN) break
                            sb.append(ch).append(raw[i + 1])
                        }
                        i += 2
                    } else {
                        i++
                    }
                }
                ch.isLowSurrogate() || Character.isISOControl(ch) || isStrippedChar(ch) -> i++
                ch == ' ' || ch.category == CharCategory.SPACE_SEPARATOR -> {
                    if (sb.isNotEmpty() && sb[sb.length - 1] != ' ') sb.append(' ')
                    i++
                }
                else -> {
                    sb.append(ch)
                    i++
                }
            }
        }
        val trimmed = sb.toString().trim()
        var end = minOf(trimmed.length, MAX_LABEL_LEN)
        if (end > 0 && end < trimmed.length && trimmed[end - 1].isHighSurrogate()) end--
        val candidate = trimmed.substring(0, end).trim()
        if (candidate.isEmpty() || !hasVisibleCodePoint(candidate)) return fallbackIcon.labelRu
        return candidate
    }

    private fun sanitizePlace(item: SavedPlace, fallbackIdx: Int): SavedPlace? {
        if (!isValidMercatorCoord(item.lat, item.lon)) return null
        val lat = if (item.lat == 0.0) 0.0 else item.lat
        val lon = if (item.lon == 0.0) 0.0 else item.lon
        val id = sanitizeId(item.id, lat, lon, fallbackIdx)
        val label = sanitizeLabel(item.label, item.icon)
        return SavedPlace(id = id, label = label, lat = lat, lon = lon, icon = item.icon)
    }

    private fun formatCoord(value: Double): String {
        val canonical = if (value == 0.0) 0.0 else value
        val s6 = String.format(Locale.ROOT, "%.6f", canonical)
        if (s6.toDoubleOrNull() == canonical) return s6
        if (abs(canonical) >= 1e-8) {
            val s8 = String.format(Locale.ROOT, "%.8f", canonical)
            if (s8.toDoubleOrNull() == canonical) return s8
        }
        return BigDecimal.valueOf(canonical).stripTrailingZeros().toPlainString()
    }

    private fun normalizeExplicitId(raw: String): String {
        val sb = StringBuilder(minOf(raw.length, MAX_ID_LEN))
        for (ch in raw) {
            if (sb.length >= MAX_ID_LEN) break
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun sanitizeId(raw: String, lat: Double, lon: Double, fallbackIdx: Int): String {
        val explicit = normalizeExplicitId(raw)
        if (explicit.isNotEmpty()) return explicit
        val ns = if (lat >= 0.0) 'n' else 's'
        val ew = if (lon >= 0.0) 'e' else 'w'
        val latCode = abs((lat * 1_000_000.0).toLong())
        val lonCode = abs((lon * 1_000_000.0).toLong())
        return "p_${fallbackIdx}_${ns}${latCode}_${ew}${lonCode}".take(MAX_ID_LEN)
    }

    private fun isStrippedChar(ch: Char): Boolean =
        ch == '|' || ch == ';' || ch == '\u00AD' || ch == '\u034F' ||
            isUnicodeNoncharacter(ch.code) ||
            ch.category == CharCategory.FORMAT ||
            ch.category == CharCategory.LINE_SEPARATOR ||
            ch.category == CharCategory.PARAGRAPH_SEPARATOR ||
            ch.category == CharCategory.PRIVATE_USE

    private fun isUnicodeNoncharacter(cp: Int): Boolean =
        cp in 0xFDD0..0xFDEF || (cp and 0xFFFF) >= 0xFFFE

    private fun hasVisibleCodePoint(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val type = Character.getType(cp)
            if (cp != 0x2800 &&
                cp != 0x3164 &&
                cp != 0xFFA0 &&
                cp != 0x115F &&
                cp != 0x1160 &&
                type != Character.SPACE_SEPARATOR.toInt() &&
                type != Character.NON_SPACING_MARK.toInt() &&
                type != Character.ENCLOSING_MARK.toInt() &&
                type != Character.COMBINING_SPACING_MARK.toInt()
            ) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }
}
