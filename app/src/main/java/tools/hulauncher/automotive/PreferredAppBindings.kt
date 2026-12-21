package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

@Immutable
data class PreferredAppsConfig(
    val navigationPackage: String? = null,
    val musicPackage: String? = null,
    val autostartPackage: String? = null
) {
    fun normalized(): PreferredAppsConfig = PreferredAppsConfig(
        navigationPackage = sanitizePackage(navigationPackage),
        musicPackage = sanitizePackage(musicPackage),
        autostartPackage = sanitizePackage(autostartPackage)
    )

    companion object {
        const val MAX_JSON_BYTES = 4 * 1024
        private val PKG_RE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

        fun sanitizePackage(raw: String?): String? {
            val t = raw?.trim() ?: return null
            return if (t.length in 3..128 && PKG_RE.matches(t)) t else null
        }

        fun encodeJson(cfg: PreferredAppsConfig): String {
            val n = cfg.normalized()
            return JSONObject()
                .apply {
                    if (n.navigationPackage != null) put("nav", n.navigationPackage)
                    if (n.musicPackage != null) put("music", n.musicPackage)
                    if (n.autostartPackage != null) put("autostart", n.autostartPackage)
                }
                .toString()
        }

        /** Encodes [cfg] only when UTF-8 payload stays within [maxBytes] (prevents oversized write wipes). */
        fun encodeJsonChecked(cfg: PreferredAppsConfig, maxBytes: Int = MAX_JSON_BYTES): String? {
            val encoded = encodeJson(cfg)
            return if (StrictJsonGuard.utf8ByteLengthExceeds(encoded, maxBytes)) null else encoded
        }

        fun isValidEncodedPayload(raw: String?, maxBytes: Int = MAX_JSON_BYTES): Boolean =
            StrictJsonGuard.hasSafeJsonStructure(
                raw = raw,
                maxDepth = StrictJsonGuard.DEFAULT_MAX_DEPTH,
                maxUtf8Bytes = maxBytes,
                rootKind = JsonRootKind.OBJECT
            )

        fun decodeJson(raw: String?): PreferredAppsConfig {
            if (!isValidEncodedPayload(raw, MAX_JSON_BYTES)) return PreferredAppsConfig()
            return try {
                val o = JSONObject(raw!!)
                PreferredAppsConfig(
                    navigationPackage = StrictJsonGuard.optStringOrNull(o, "nav")?.ifBlank { null },
                    musicPackage = StrictJsonGuard.optStringOrNull(o, "music")?.ifBlank { null },
                    autostartPackage = StrictJsonGuard.optStringOrNull(o, "autostart")?.ifBlank { null }
                ).normalized()
            } catch (_: Exception) {
                PreferredAppsConfig()
            }
        }
    }
}

@Immutable
data class VerifiedAppEntry(
    val packageName: String,
    val displayNameRu: String,
    val category: String
)

/**
 * Verified navigation & Russian audio app fallback catalog plus opt-in preferred-app resolution
 * and universal Audio Volume / Mute / Cold-Boot Safe Volume Cap policy.
 */
object PreferredAppBindings {
    /** Verified navigation packages in fallback priority order (2GIS + Yandex + OsmAnd). */
    val VERIFIED_NAV_APPS: List<VerifiedAppEntry> = listOf(
        VerifiedAppEntry("ru.yandex.yandexmaps", "Яндекс Карты", "nav"),
        VerifiedAppEntry("ru.yandex.yandexnavi", "Яндекс Навигатор", "nav"),
        VerifiedAppEntry("ru.dublgis.dgismobile", "2ГИС", "nav"),
        VerifiedAppEntry("net.osmand.plus", "OsmAnd+", "nav"),
        VerifiedAppEntry("net.osmand", "OsmAnd", "nav")
    )

    /**
     * Verified audio/music packages (strictly verified package IDs; omits unverified/404 IDs).
     */
    val VERIFIED_AUDIO_APPS: List<VerifiedAppEntry> = listOf(
        VerifiedAppEntry("ru.yandex.music", "Яндекс Музыка", "music"),
        VerifiedAppEntry("com.zvooq.openplay", "Звук", "music"),
        VerifiedAppEntry("com.aimp.player", "AIMP", "music"),
        VerifiedAppEntry("com.maxmpz.audioplayer", "Poweramp", "music"),
        VerifiedAppEntry("com.spotify.music", "Spotify", "music")
    )

    fun resolveNavigationPackage(
        preferred: PreferredAppsConfig,
        installedPackages: Set<String>
    ): String? {
        val overridePkg = preferred.normalized().navigationPackage
        if (overridePkg != null && overridePkg in installedPackages) return overridePkg
        return VERIFIED_NAV_APPS.firstOrNull { it.packageName in installedPackages }?.packageName
    }

    fun resolveMusicPackage(
        preferred: PreferredAppsConfig,
        installedPackages: Set<String>
    ): String? {
        val overridePkg = preferred.normalized().musicPackage
        if (overridePkg != null && overridePkg in installedPackages) return overridePkg
        return VERIFIED_AUDIO_APPS.firstOrNull { it.packageName in installedPackages }?.packageName
    }

    /**
     * Orders candidate navigation deep-link URIs honoring user-selected [preferredNavPkg] first
     * while preserving deterministic fallback URIs if the preferred app is absent or rejects the URI.
     */
    fun orderRouteLaunchUris(
        preferredNavPkg: String?,
        mapsUri: String?,
        naviUri: String?,
        dgisUri: String?
    ): List<String> {
        val ordered = when (PreferredAppsConfig.sanitizePackage(preferredNavPkg)) {
            "ru.dublgis.dgismobile" -> listOfNotNull(dgisUri, mapsUri, naviUri)
            "ru.yandex.yandexnavi" -> listOfNotNull(naviUri, mapsUri, dgisUri)
            else -> listOfNotNull(mapsUri, naviUri, dgisUri)
        }
        return ordered.asSequence().filter { it.isNotBlank() }.distinct().toList()
    }

    private val BT_AUDIO_EXACT_PACKAGES: Set<String> = setOf(
        "com.autochips.bluetooth", "com.android.bluetooth", "com.oem.btservice",
        "com.xyauto.btmusic", "com.ts.bt", "com.syu.bt"
    )
    private val BT_AUDIO_SEGMENTS: Set<String> = setOf(
        "bluetooth", "bt", "btaudio", "btmusic", "btservice", "btplayer", "btphone", "a2dp"
    )

    private fun isBluetoothAudioPackage(pkgLower: String, segments: List<String>): Boolean {
        if (pkgLower in BT_AUDIO_EXACT_PACKAGES) return true
        return segments.any { seg ->
            seg in BT_AUDIO_SEGMENTS || seg.contains("bluetooth") || seg.startsWith("bt_") || seg.endsWith("_bt")
        }
    }

    fun resolveDisplayLabelRu(packageName: String?): String {
        if (packageName.isNullOrBlank()) return "Аудио"
        val clean = StrictJsonGuard.sanitizeDisplayText(packageName, 128)
        if (clean.isEmpty()) return "Аудио"
        VERIFIED_AUDIO_APPS.firstOrNull { it.packageName == clean }?.let { return it.displayNameRu }
        VERIFIED_NAV_APPS.firstOrNull { it.packageName == clean }?.let { return it.displayNameRu }
        val lower = clean.lowercase(Locale.ROOT)
        val segments = lower.split('.').filter { it.isNotBlank() }
        return when {
            isBluetoothAudioPackage(lower, segments) -> "BT Аудио"
            lower.contains("radio") -> "FM Радио"
            else -> {
                val tail = clean.split('.').lastOrNull { it.isNotBlank() } ?: return "Аудио"
                tail.replaceFirstChar { it.uppercaseChar() }
            }
        }
    }
}

@Immutable
data class AudioVolumeState(
    val currentIndex: Int,
    val maxIndex: Int,
    val isMuted: Boolean,
    val savedPreMuteIndex: Int,
    val coldBootCapPct: Int // 0 = disabled, 10..100 = cap % on cold boot
) {
    val volumePct: Int
        get() = if (maxIndex <= 0) 0 else ((currentIndex.toLong() * 100.0) / maxIndex.toDouble()).roundToInt().coerceIn(0, 100)
}

/** Pure-JVM universal mute, volume stepper, and opt-in safe cold-boot volume cap calculator. */
object AudioVolumePolicy {
    const val MIN_CAP_PCT = 10
    const val MAX_CAP_PCT = 100

    fun clampCapPct(pct: Int): Int = if (pct <= 0) 0 else pct.coerceIn(MIN_CAP_PCT, MAX_CAP_PCT)

    fun stepVolume(state: AudioVolumeState, deltaSteps: Int): AudioVolumeState {
        val safeMax = state.maxIndex.coerceAtLeast(1)
        val base = if (state.isMuted && deltaSteps > 0) state.savedPreMuteIndex.coerceIn(0, safeMax) else state.currentIndex
        val next = (base.toLong() + deltaSteps.toLong()).coerceIn(0L, safeMax.toLong()).toInt()
        return state.copy(
            currentIndex = next,
            maxIndex = safeMax,
            isMuted = next == 0,
            savedPreMuteIndex = if (next > 0) next else state.savedPreMuteIndex
        )
    }

    fun toggleMute(state: AudioVolumeState): AudioVolumeState {
        val safeMax = state.maxIndex.coerceAtLeast(1)
        return if (state.isMuted || state.currentIndex == 0) {
            val restored = state.savedPreMuteIndex.coerceIn(1, safeMax)
            state.copy(currentIndex = restored, maxIndex = safeMax, isMuted = false)
        } else {
            state.copy(
                currentIndex = 0,
                maxIndex = safeMax,
                isMuted = true,
                savedPreMuteIndex = state.currentIndex.coerceIn(1, safeMax)
            )
        }
    }

    /** Applies opt-in cold-boot safe volume cap (never raises volume; only lowers if above cap). */
    fun applyColdBootCap(currentIndex: Int, maxIndex: Int, capPct: Int): Int {
        val safeMax = maxIndex.coerceAtLeast(1)
        val safeCur = currentIndex.coerceIn(0, safeMax)
        val clampedCap = clampCapPct(capPct)
        if (clampedCap == 0) return safeCur
        val maxAllowedIndex = ((safeMax.toLong() * clampedCap.toLong() + 50L) / 100L)
            .coerceIn(1L, safeMax.toLong())
            .toInt()
        return minOf(safeCur, maxAllowedIndex)
    }
}
