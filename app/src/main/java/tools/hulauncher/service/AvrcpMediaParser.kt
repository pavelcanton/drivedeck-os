package tools.hulauncher.service

import java.util.Locale
import kotlin.math.truncate

/**
 * Normalized metadata / play-state payload parsed from legacy OEM Bluetooth Audio,
 * AutoChips AVRCP, or AOSP music broadcasts.
 */
data class LegacyMediaUpdate(
    val title: String? = null,
    val artist: String? = null,
    val sourcePackage: String? = null,
    val isPlaying: Boolean? = null
)

/**
 * Pure stateless protocol parser and placeholder sanitizer for AutoChips AVRCP / XYAuto / AOSP
 * media broadcasts and AOSP `BluetoothMediaBrowserService` metadata strings.
 *
 * Strictly acyclic lower protocol layer (zero references to [NavMediaHub]) shared by
 * [NavMediaHub] and [MediaNotificationListener].
 */
internal object AvrcpMediaParser {
    const val BT_PACKAGE = "com.autochips.bluetooth"
    const val AOSP_BT_PACKAGE = "com.android.bluetooth"
    const val ACTION_BT_PLAY_STATUS = "com.acloud.intent.play_status"
    const val ACTION_AVRCP_ELEMENT_ATTRIBUTES =
        "com.autochips.bluetooth.avrcpct.profile.action.GET_ELEMENT_ATTRIBUTES"
    const val ACTION_AVRCP_PLAYER_STATUS =
        "com.autochips.bluetooth.avrcpct.profile.action.GET_PLAYER_STATUS"
    const val EXTRA_AVRCP_PREFIX = "com.autochips.bluetooth.avrcpct.profile.extra."
    const val EXTRA_AVRCP_COUNT = "${EXTRA_AVRCP_PREFIX}COUNT"
    const val EXTRA_AVRCP_PLAY_STATUS = "${EXTRA_AVRCP_PREFIX}PLAY_STATUS"
    const val ACTION_AOSP_METACHANGED = "com.android.music.metachanged"
    const val ACTION_AOSP_PLAYSTATECHANGED = "com.android.music.playstatechanged"
    const val MAX_MEDIA_TEXT_LEN = 256
    const val MAX_AVRCP_ATTR_COUNT = 16

    private const val AVRCP_ATTR_TITLE = 1
    private const val AVRCP_ATTR_ARTIST = 2
    private const val AOSP_NOT_PROVIDED = "not provided"
    private const val ANDROID_UNKNOWN_SENTINEL = "<unknown>"

    private fun isIgnorableMediaChar(c: Char): Boolean = when (c) {
        in '\u0000'..'\u001F',
        '\u007F',
        in '\u0080'..'\u009F',
        '\uFEFF',
        '\u200B',
        '\u200E',
        '\u200F',
        '\u061C',
        in '\u202A'..'\u202E',
        in '\u2066'..'\u2069' -> true
        else -> false
    }

    private fun isPlaceholderSentinel(value: String): Boolean =
        value.equals(AOSP_NOT_PROVIDED, ignoreCase = true) ||
            value.equals(ANDROID_UNKNOWN_SENTINEL, ignoreCase = true)

    /**
     * Extracts a bounded slice from a Binder [CharSequence] while filtering leading whitespace and
     * embedded ignorable control/BiDi/BOM chars within [maxRawScan] inside `runCatching`, without
     * splitting UTF-16 surrogate pairs or allocating huge intermediate strings.
     */
    fun boundRawCharSequence(
        raw: CharSequence?,
        maxRawScan: Int = MAX_MEDIA_TEXT_LEN * 4
    ): String? {
        if (raw == null || maxRawScan <= 0) return null
        return runCatching {
            val len = raw.length
            if (len == 0) return@runCatching null
            val scanLimit = minOf(len, maxRawScan)
            val outCap = MAX_MEDIA_TEXT_LEN + 16
            val sb = StringBuilder(minOf(scanLimit, outCap))
            var i = 0
            while (i < scanLimit && sb.length < outCap) {
                val c = raw[i]
                if (!isIgnorableMediaChar(c) && (sb.isNotEmpty() || !c.isWhitespace())) {
                    sb.append(c)
                }
                i++
            }
            if (sb.isNotEmpty() && sb[sb.length - 1].isHighSurrogate()) {
                sb.setLength(sb.length - 1)
            }
            if (sb.isEmpty()) null else sb.toString()
        }.getOrNull()
    }

    /**
     * Strips control/BiDi/BOM characters and unpaired UTF-16 surrogates, trims, length-bounds
     * (without splitting valid surrogate pairs), and strips AOSP AVRCP / MediaStore placeholder
     * sentinels (`"Not Provided"`, `"<unknown>"`).
     */
    fun sanitizeMediaText(raw: String?, maxLen: Int = MAX_MEDIA_TEXT_LEN): String? {
        if (raw == null || maxLen <= 0) return null
        val scanLimit = minOf(raw.length.toLong(), maxLen.toLong() * 4L + 64L).toInt()
        val outCap = minOf(Int.MAX_VALUE.toLong(), maxLen.toLong() + 32L).toInt()
        val cleaned = buildString(minOf(scanLimit, outCap)) {
            var i = 0
            while (i < scanLimit && length < outCap) {
                val c = raw[i]
                when {
                    isIgnorableMediaChar(c) || c.isLowSurrogate() -> i++
                    c.isHighSurrogate() -> {
                        if (i + 1 < scanLimit && raw[i + 1].isLowSurrogate() && length + 2 <= outCap) {
                            append(c)
                            append(raw[i + 1])
                            i += 2
                        } else {
                            i++
                        }
                    }
                    isNotEmpty() || !c.isWhitespace() -> {
                        append(c)
                        i++
                    }
                    else -> i++
                }
            }
        }.trim()
        if (cleaned.isEmpty() || isPlaceholderSentinel(cleaned)) return null
        val bounded = if (cleaned.length > maxLen) {
            var cut = maxLen
            if (cut > 0 && cleaned[cut - 1].isHighSurrogate()) {
                cut--
            }
            cleaned.substring(0, cut).trim()
        } else {
            cleaned
        }
        if (bounded.isEmpty() || isPlaceholderSentinel(bounded)) return null
        return bounded
    }

    /**
     * Resolves the first meaningful (non-blank, non-placeholder) text across ordered metadata
     * candidates (e.g. `TITLE`, `DISPLAY_TITLE` or `ARTIST`, `ALBUM_ARTIST`, `ALBUM`) so a
     * `"Not Provided"` or empty primary key never shadows a valid fallback key.
     */
    fun firstMeaningfulText(vararg candidates: String?, maxLen: Int = MAX_MEDIA_TEXT_LEN): String? {
        for (candidate in candidates) {
            val clean = sanitizeMediaText(candidate, maxLen)
            if (clean != null) return clean
        }
        return null
    }

    /**
     * Single source of truth for identifying an idle AOSP `com.android.bluetooth` stub carrying
     * neither meaningful title nor meaningful artist while not playing — symmetric with
     * [MediaNotificationListener.isViableController].
     */
    fun isEmptyAospBtStub(
        sourcePackage: String?,
        normTitle: String?,
        normArtist: String?,
        isPlaying: Boolean
    ): Boolean = sourcePackage.equals(AOSP_BT_PACKAGE, ignoreCase = true) &&
        normTitle == null &&
        normArtist == null &&
        !isPlaying

    /**
     * Parses AutoChips AVRCP `GET_ELEMENT_ATTRIBUTES` broadcast extras.
     * Verified against stock Launcher.apk `AvrcpCtPlayerUtility.handleGetElementAttributesCnf`:
     * canonical keys carry the `com.autochips.bluetooth.avrcpct.profile.extra.` prefix
     * (`COUNT`, `ATTRIBUTE_ID_%x`, `VALUE_%x`), with short-key fallback for compatibility.
     */
    fun parseAvrcpElementAttributes(
        countRaw: Any?,
        attrIdProvider: (String) -> Any?,
        valueProvider: (String) -> String?
    ): LegacyMediaUpdate? {
        val rawCount = parseIntAny(countRaw) ?: return null
        val count = rawCount.coerceIn(0, MAX_AVRCP_ATTR_COUNT)
        if (count == 0) return null

        var title: String? = null
        var artist: String? = null
        for (i in 0 until count) {
            val hexLower = String.format(Locale.ROOT, "%x", i)
            val hexUpper = if (i >= 10) String.format(Locale.ROOT, "%X", i) else null
            val attrIdRaw = attrIdProvider("${EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_$hexLower")
                ?: attrIdProvider("ATTRIBUTE_ID_$hexLower")
                ?: hexUpper?.let { u ->
                    attrIdProvider("${EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_$u") ?: attrIdProvider("ATTRIBUTE_ID_$u")
                }
            val attrId = parseIntAny(attrIdRaw) ?: continue
            val rawValue = valueProvider("${EXTRA_AVRCP_PREFIX}VALUE_$hexLower")
                ?: valueProvider("VALUE_$hexLower")
                ?: hexUpper?.let { u ->
                    valueProvider("${EXTRA_AVRCP_PREFIX}VALUE_$u") ?: valueProvider("VALUE_$u")
                }
            val value = sanitizeMediaText(rawValue) ?: continue
            when (attrId) {
                AVRCP_ATTR_TITLE -> title = value
                AVRCP_ATTR_ARTIST -> artist = value
            }
        }
        if (title == null && artist == null) return null
        return LegacyMediaUpdate(
            title = title,
            artist = artist,
            sourcePackage = BT_PACKAGE,
            isPlaying = null
        )
    }

    fun parseLegacyMediaBroadcast(
        action: String,
        playStatusAny: Any? = null,
        playingAny: Any? = null,
        track: String? = null,
        artist: String? = null
    ): LegacyMediaUpdate? {
        val normTrack = sanitizeMediaText(track)
        val normArtist = sanitizeMediaText(artist)
        return when (action) {
            ACTION_BT_PLAY_STATUS -> {
                val statusInt = parseIntAny(playStatusAny) ?: return null
                // Verified from stock Launcher.apk BluetoothGroup.setPlayStatus(B): bit 0 ((status & 1) == 1) indicates playing
                LegacyMediaUpdate(
                    title = normTrack,
                    artist = normArtist,
                    sourcePackage = BT_PACKAGE,
                    isPlaying = (statusInt and 1) == 1
                )
            }
            ACTION_AVRCP_PLAYER_STATUS -> {
                // AutoChips AVRCP PLAY_STATUS byte: 1=PLAYING, 2=PAUSED, 0=STOPPED
                val statusInt = parseIntAny(playStatusAny) ?: return null
                val playing = when (statusInt) {
                    1 -> true
                    0, 2 -> false
                    else -> return null
                }
                LegacyMediaUpdate(
                    title = normTrack,
                    artist = normArtist,
                    sourcePackage = BT_PACKAGE,
                    isPlaying = playing
                )
            }
            ACTION_AOSP_METACHANGED, ACTION_AOSP_PLAYSTATECHANGED -> {
                val isPlaying = when (parseIntAny(playingAny)) {
                    1 -> true
                    0 -> false
                    else -> null
                }
                if (isPlaying == null && normTrack == null && normArtist == null) {
                    null
                } else {
                    LegacyMediaUpdate(
                        title = normTrack,
                        artist = normArtist,
                        isPlaying = isPlaying
                    )
                }
            }
            else -> null
        }
    }

    private fun parseIntAny(raw: Any?): Int? = when (raw) {
        is Byte -> raw.toInt()
        is Short -> raw.toInt()
        is Int -> raw
        is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
        is Float -> if (raw.isFinite()) {
            val d = raw.toDouble()
            if (d == truncate(d) && d in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) d.toInt() else null
        } else null
        is Double -> if (raw.isFinite() && raw == truncate(raw) &&
            raw in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()
        ) raw.toInt() else null
        is Boolean -> if (raw) 1 else 0
        is String -> if (raw.length <= 32) raw.trim().toIntOrNull() else null
        else -> null
    }
}
