package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import org.json.JSONObject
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
        private val PKG_RE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

        fun sanitizePackage(raw: String?): String? {
            val t = raw?.trim().orEmpty()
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

        fun decodeJson(raw: String?): PreferredAppsConfig {
            if (raw.isNullOrBlank() || raw.length > 4 * 1024) return PreferredAppsConfig()
            return try {
                val o = JSONObject(raw)
                PreferredAppsConfig(
                    navigationPackage = o.optString("nav", "").ifBlank { null },
                    musicPackage = o.optString("music", "").ifBlank { null },
                    autostartPackage = o.optString("autostart", "").ifBlank { null }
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

    fun resolveDisplayLabelRu(packageName: String?): String {
        if (packageName.isNullOrBlank()) return "Аудио"
        VERIFIED_AUDIO_APPS.firstOrNull { it.packageName == packageName }?.let { return it.displayNameRu }
        VERIFIED_NAV_APPS.firstOrNull { it.packageName == packageName }?.let { return it.displayNameRu }
        return when {
            packageName.contains("bluetooth", ignoreCase = true) || packageName.contains("bt", ignoreCase = true) -> "BT Аудио"
            packageName.contains("radio", ignoreCase = true) -> "FM Радио"
            else -> packageName.substringAfterLast('.').replaceFirstChar { it.uppercaseChar() }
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
        get() = if (maxIndex <= 0) 0 else ((currentIndex * 100.0) / maxIndex).roundToInt().coerceIn(0, 100)
}

/** Pure-JVM universal mute, volume stepper, and opt-in safe cold-boot volume cap calculator. */
object AudioVolumePolicy {
    const val MIN_CAP_PCT = 10
    const val MAX_CAP_PCT = 100

    fun clampCapPct(pct: Int): Int = if (pct <= 0) 0 else pct.coerceIn(MIN_CAP_PCT, MAX_CAP_PCT)

    fun stepVolume(state: AudioVolumeState, deltaSteps: Int): AudioVolumeState {
        val safeMax = state.maxIndex.coerceAtLeast(1)
        val base = if (state.isMuted && deltaSteps > 0) state.savedPreMuteIndex.coerceIn(0, safeMax) else state.currentIndex
        val next = (base + deltaSteps).coerceIn(0, safeMax)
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
        val maxAllowedIndex = ((safeMax * clampedCap) / 100.0).roundToInt().coerceIn(1, safeMax)
        return minOf(safeCur, maxAllowedIndex)
    }
}
