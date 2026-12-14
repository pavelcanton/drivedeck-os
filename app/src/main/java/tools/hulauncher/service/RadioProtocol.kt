package tools.hulauncher.service

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.Immutable
import tools.hulauncher.domain.FmRadioPresets
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.truncate

@Immutable
data class RadioState(
    val freqTenths: Int = 1023, // 102.3 MHz stored as integer tenths (zero floating drift)
    val isPlaying: Boolean = false,
    val presetsTenths: List<Int> = FmRadioPresets.DEFAULTS
) {
    val freqMhz: Double get() = freqTenths / 10.0
    val formattedMhz: String get() = FmRadioPresets.formatTenths(freqTenths)
}

/** Explicit XYAuto GalaRadio service command verified from GalaRadio.apk (`RadioService.parseIntent`). */
data class RadioServiceCommand(
    val action: String,
    val componentPackage: String = RADIO_PACKAGE,
    val componentClass: String = RADIO_SERVICE_CLASS,
    val method: String? = null,
    val paramFreqKhz: Int? = null,
    val isPlay: Int? = null
) {
    fun toIntent(): Intent = Intent(action).apply {
        component = ComponentName(componentPackage, componentClass)
        if (method != null) putExtra(EXTRA_METHOD, method)
        if (paramFreqKhz != null) putExtra(EXTRA_PARAM_FREQ, paramFreqKhz)
        if (isPlay != null) putExtra(EXTRA_IS_PLAY, isPlay)
    }

    companion object {
        const val RADIO_PACKAGE = "com.acloud.stub.extradio"
        const val RADIO_SERVICE_CLASS = "com.radio.service.RadioService"
        const val ACTION_CONTROL_RADIO = "com.android.xygala.ACTION_CONTROL_RADIO"
        const val ACTION_IS_PLAY = "xy.android.radio.isplay"
        /** Freeze-free saved-station steps (`Savelast`/`SaveNext`) — never enters `Tuner.mIsScaning` hang loop. */
        const val ACTION_FM_PREV = "xy.android.fmradio.rev"
        const val ACTION_FM_NEXT = "xy.android.fmradio.frd"
        const val EXTRA_METHOD = "method"
        const val EXTRA_PARAM_FREQ = "param_freq"
        const val EXTRA_IS_PLAY = "isplay"
        const val METHOD_SET_FREQ = "method_setFreq"
    }
}

/** Package-scoped UI-sync broadcast for GalaRadio's `QtActivity` (`xy.update.freq`, int extra `freq` in kHz). */
data class RadioSyncBroadcast(
    val action: String,
    val freqKhz: Int,
    val targetPackage: String = RadioServiceCommand.RADIO_PACKAGE
) {
    fun toIntent(): Intent = Intent(action).apply {
        setPackage(targetPackage)
        putExtra(EXTRA_FREQ, freqKhz)
        putExtra(EXTRA_ORIGIN, ORIGIN_LAUNCHER)
    }

    companion object {
        const val EXTRA_FREQ = "freq"
        const val EXTRA_ORIGIN = "lacetti_origin"
        const val ORIGIN_LAUNCHER = "tools.hulauncher"
    }
}

/** Package-scoped teardown broadcast (`KillAppSync` + `xy.fmradio.quit`) preventing zombie wake receivers. */
data class RadioTerminateBroadcast(
    val action: String,
    val targetPackage: String = RadioServiceCommand.RADIO_PACKAGE,
    val extrasKey: String? = null,
    val extrasValues: List<String>? = null
) {
    fun toIntent(): Intent = Intent(action).apply {
        setPackage(targetPackage)
        if (extrasKey != null && extrasValues != null) putExtra(extrasKey, extrasValues.toTypedArray())
    }
}

/**
 * Pure stateless XYAuto GalaRadio protocol layer (strictly acyclic lower layer).
 * Holds wire builders, broadcast parsers, CharSequence bounding, and FGS-first dispatch fallback.
 */
internal object RadioProtocol {
    const val MIN_TENTHS = FmRadioPresets.MIN_TENTHS   // 87.5 MHz
    const val MAX_TENTHS = FmRadioPresets.MAX_TENTHS   // 108.0 MHz
    const val MAX_RADIO_EXTRA_LEN = 32

    const val ACTION_FREQ_VALUE = "com.android.radio.widget.freq_volue"
    const val ACTION_UPDATE_FREQ = "xy.update.freq"
    const val ACTION_IS_PLAY = RadioServiceCommand.ACTION_IS_PLAY
    const val ACTION_SET_AUDIO_TO_GPS = "xy.android.galaxradio.setaudiotogps"
    const val ACTION_SET_AUDIO_TO_RADIO = "xy.android.galaxradio.setaudiotoradio"
    const val ACTION_MAINUI_UPDATE = "com.acloud.intent.android.MAINUI_UPDATE"
    const val ACTION_FM_QUIT = "xy.fmradio.quit"
    const val EXTRA_MAINUI_EXTRAS = "extras"
    const val CMD_KILL_APP_SYNC = "KillAppSync"
    const val KILL_APP_TARGET_EXTRADIO = "?com.acloud.stub.extradio?"

    /** GalaRadio's int `freq` extras are raw kHz; FM band in kHz. */
    const val FM_KHZ_MIN = 87_500L
    const val FM_KHZ_MAX = 108_000L

    private val NUMERIC_SPAN_REGEX = Regex("""[+-]?\d+(?:[.,]+\d+)*""")
    private val NON_FM_BAND_TOKEN_REGEX = Regex("""\b(?:AM|MW|LW|SW)\d*\b""", RegexOption.IGNORE_CASE)
    private val KHZ_CYRILLIC_REGEX = Regex("""[Кк][Гг][Цц]""")
    private val FM_BAND_TOKEN_REGEX = Regex(
        """\bFM\d*\b|(?:(?:\b|(?<=\d))(?:MHZ\b|[Мм][Гг][Цц](?![А-Яа-яЁёA-Za-z0-9])))""",
        RegexOption.IGNORE_CASE
    )

    /** Bounds a Binder [CharSequence] via [CharSequence.subSequence] before calling [Any.toString]. */
    fun boundExtraCharSequence(raw: CharSequence?, maxLen: Int = MAX_RADIO_EXTRA_LEN): String? {
        if (raw == null || maxLen <= 0) return null
        val len = raw.length
        if (len == 0) return ""
        return runCatching { raw.subSequence(0, minOf(len, maxLen)).toString() }.getOrNull()
    }

    /** FGS-first dispatch on API >= 26 (`startService` fallback on ISE/SecurityException); null result fails. */
    fun dispatchServiceIntentWithFallback(
        startService: () -> Any?,
        startForegroundService: () -> Any?,
        sdkInt: Int = Build.VERSION.SDK_INT,
        onFailure: (String, Exception) -> Unit = { _, _ -> }
    ): Boolean {
        if (sdkInt >= Build.VERSION_CODES.O) {
            return try {
                resolvedOrFail(startForegroundService(), "startForegroundService", onFailure)
            } catch (e: Exception) {
                if (e is IllegalStateException || e is SecurityException) {
                    try {
                        resolvedOrFail(startService(), "startService fallback", onFailure)
                    } catch (fallbackErr: Exception) {
                        onFailure("startForegroundService (${e.javaClass.simpleName}) and startService fallback failed", fallbackErr)
                        false
                    }
                } else {
                    onFailure("startForegroundService failed without fallback", e)
                    false
                }
            }
        }
        return try {
            resolvedOrFail(startService(), "startService", onFailure)
        } catch (e: Exception) {
            onFailure("startService failed on API < 26", e)
            false
        }
    }

    private fun resolvedOrFail(result: Any?, label: String, onFailure: (String, Exception) -> Unit): Boolean {
        if (result != null) return true
        onFailure("$label returned null (service not found)", IllegalStateException("service not found"))
        return false
    }

    fun buildSetFreqCommand(tenths: Int): RadioServiceCommand = RadioServiceCommand(
        action = RadioServiceCommand.ACTION_CONTROL_RADIO,
        method = RadioServiceCommand.METHOD_SET_FREQ,
        paramFreqKhz = tenths.coerceIn(MIN_TENTHS, MAX_TENTHS) * 100
    )

    fun buildSavedStationStepCommand(next: Boolean): RadioServiceCommand =
        RadioServiceCommand(action = if (next) RadioServiceCommand.ACTION_FM_NEXT else RadioServiceCommand.ACTION_FM_PREV)

    fun buildPlayToggleCommand(playing: Boolean): RadioServiceCommand =
        RadioServiceCommand(action = RadioServiceCommand.ACTION_IS_PLAY, isPlay = if (playing) 1 else 0)

    fun buildTerminateBroadcasts(): List<RadioTerminateBroadcast> = listOf(
        RadioTerminateBroadcast(
            action = ACTION_MAINUI_UPDATE,
            targetPackage = RadioServiceCommand.RADIO_PACKAGE,
            extrasKey = EXTRA_MAINUI_EXTRAS,
            extrasValues = listOf(CMD_KILL_APP_SYNC, "", KILL_APP_TARGET_EXTRADIO)
        ),
        RadioTerminateBroadcast(action = ACTION_FM_QUIT, targetPackage = RadioServiceCommand.RADIO_PACKAGE)
    )

    /** Prepends `isplay=1` when tuning from muted/inactive so GalaRadio routes DSP audio to FM. */
    fun buildTuneCommands(tenths: Int, wasPlaying: Boolean): List<RadioServiceCommand> =
        if (wasPlaying) listOf(buildSetFreqCommand(tenths)) else listOf(buildPlayToggleCommand(true), buildSetFreqCommand(tenths))

    fun parseIsPlayValue(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is Long -> when (raw) { 1L -> true; 0L -> false; else -> null }
        is Float -> if (raw.isFinite() && raw == truncate(raw)) when (raw) { 1f -> true; 0f -> false; else -> null } else null
        is Double -> if (raw.isFinite() && raw == truncate(raw)) when (raw) { 1.0 -> true; 0.0 -> false; else -> null } else null
        is Byte, is Short, is Int -> when (raw.toInt()) { 1 -> true; 0 -> false; else -> null }
        is String -> if (raw.length > MAX_RADIO_EXTRA_LEN) null else when (raw.trim().lowercase(Locale.ROOT)) {
            "1", "true" -> true; "0", "false" -> false; else -> null
        }
        else -> null
    }

    private fun hasRejectedNonFmTag(s: String): Boolean =
        s.contains("KHZ", ignoreCase = true) ||
            KHZ_CYRILLIC_REGEX.containsMatchIn(s) ||
            NON_FM_BAND_TOKEN_REGEX.containsMatchIn(s)

    fun parseBroadcastFreqUpdate(fmOrAm: String?, freqStrExtra: String?, freqExtraAny: Any?, valueExtraAny: Any?): Int? {
        if ((fmOrAm != null && fmOrAm.length > MAX_RADIO_EXTRA_LEN) ||
            (freqStrExtra != null && freqStrExtra.length > MAX_RADIO_EXTRA_LEN) ||
            (freqExtraAny is String && freqExtraAny.length > MAX_RADIO_EXTRA_LEN) ||
            (valueExtraAny is String && valueExtraAny.length > MAX_RADIO_EXTRA_LEN)
        ) {
            return null
        }
        if (fmOrAm != null && NON_FM_BAND_TOKEN_REGEX.containsMatchIn(fmOrAm)) return null
        if (!freqStrExtra.isNullOrBlank() && hasRejectedNonFmTag(freqStrExtra)) return null
        if (freqExtraAny is String && freqExtraAny.isNotBlank() && hasRejectedNonFmTag(freqExtraAny)) return null
        if (valueExtraAny is String && valueExtraAny.isNotBlank() && hasRejectedNonFmTag(valueExtraAny)) return null
        val rejectBareTenths = !(
            (fmOrAm != null && FM_BAND_TOKEN_REGEX.containsMatchIn(fmOrAm)) ||
                (freqStrExtra != null && FM_BAND_TOKEN_REGEX.containsMatchIn(freqStrExtra))
            )
        if (!freqStrExtra.isNullOrBlank()) {
            parseGuardedFreq(freqStrExtra, rejectBareTenths)?.let { return it }
        }
        return parseGuardedFreq(freqExtraAny, rejectBareTenths)
            ?: parseGuardedFreq(valueExtraAny, rejectBareTenths)
    }

    private fun parseGuardedFreq(raw: Any?, rejectBareTenths: Boolean): Int? =
        if (rejectBareTenths && isAmbiguousBareTenths(raw)) null else parseAnyFreqToTenths(raw)

    private fun isAmbiguousBareTenths(raw: Any?): Boolean = when (raw) {
        is Int, is Short, is Long -> (raw as Number).toLong() in MIN_TENTHS.toLong()..MAX_TENTHS.toLong()
        is Float -> raw.isFinite() && raw.toDouble() in 875.0..1080.0
        is Double -> raw.isFinite() && raw in 875.0..1080.0
        is String -> !FM_BAND_TOKEN_REGEX.containsMatchIn(raw.take(MAX_RADIO_EXTRA_LEN)) &&
            (extractSelectedFreqDouble(raw)?.let { it in 875.0..1080.0 } == true)
        else -> false
    }

    fun parseAnyFreqToTenths(raw: Any?): Int? = when (raw) {
        null, is Byte -> null
        is String -> parseFreqToTenths(raw, -1)
        is Int -> parseFreqToTenths(null, raw)
        is Long -> if (raw in 0..Int.MAX_VALUE) parseFreqToTenths(null, raw.toInt()) else null
        is Short -> parseFreqToTenths(null, raw.toInt())
        is Float -> if (raw.isFinite()) parseDoubleToTenths(raw.toDouble()) else null
        is Double -> if (raw.isFinite()) parseDoubleToTenths(raw) else null
        else -> null
    }

    private fun parseDoubleToTenths(d: Double): Int? = when {
        d in 87.5..108.0 -> (d * 10.0).roundToInt()
        d in 875.0..1080.0 -> d.roundToInt()
        d in 8750.0..10800.0 -> (d / 10.0).roundToInt()
        d in 87500.0..108000.0 -> (d / 100.0).roundToInt()
        else -> null
    }

    private fun isValidUpdateFreqDouble(d: Double): Boolean =
        d.isFinite() && (d in 87.5..108.0 || d in FM_KHZ_MIN.toDouble()..FM_KHZ_MAX.toDouble())

    fun isValidUpdateFreqExtra(raw: Any): Boolean = when (raw) {
        is Double -> isValidUpdateFreqDouble(raw)
        is Float -> raw.isFinite() && isValidUpdateFreqDouble(raw.toDouble())
        is Int, is Long -> raw.toLong() in FM_KHZ_MIN..FM_KHZ_MAX
        is String -> if (raw.length > MAX_RADIO_EXTRA_LEN) false else {
            val t = raw.trim()
            if (t.contains('.') || t.contains(',')) {
                t.replace(',', '.').toDoubleOrNull()?.let(::isValidUpdateFreqDouble) == true
            } else {
                t.toLongOrNull() in FM_KHZ_MIN..FM_KHZ_MAX
            }
        }
        else -> false
    }

    private fun extractSelectedFreqDouble(rawStr: String): Double? {
        val bounded = rawStr.take(MAX_RADIO_EXTRA_LEN)
        // Prefer single-decimal MHz tokens ("Ch 88 102.3" -> 102.3) before bare integer tokens ("102300")
        var firstIntegerFallback: Double? = null
        for (match in NUMERIC_SPAN_REGEX.findAll(bounded)) {
            val rawTok = match.value
            val start = match.range.first
            val prevChar = if (start > 0) bounded[start - 1] else '\u0000'
            if (rawTok.startsWith('-') || prevChar == '-' || prevChar == '\u2212' || prevChar == '.' || prevChar == ',') continue
            var sepCount = 0
            for (ch in rawTok) {
                if (ch == '.' || ch == ',') sepCount++
            }
            if (sepCount > 1) continue
            val d = rawTok.replace(',', '.').toDoubleOrNull() ?: continue
            if (!d.isFinite() || parseDoubleToTenths(d) == null) continue
            if (sepCount == 1) return d
            if (firstIntegerFallback == null) firstIntegerFallback = d
        }
        return firstIntegerFallback
    }

    fun parseFreqToTenths(rawStr: String?, rawInt: Int = -1): Int? {
        if (!rawStr.isNullOrBlank()) {
            extractSelectedFreqDouble(rawStr)?.let { return parseDoubleToTenths(it) }
        }
        return if (rawInt > 0) when (rawInt) {
            in 875..1080 -> rawInt
            in 8750..10800 -> ((rawInt + 5) / 10).coerceIn(MIN_TENTHS, MAX_TENTHS)
            in 87500..108000 -> ((rawInt + 50) / 100).coerceIn(MIN_TENTHS, MAX_TENTHS)
            else -> null
        } else null
    }
}
