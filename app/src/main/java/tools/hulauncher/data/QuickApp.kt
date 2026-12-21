package tools.hulauncher.data

import tools.hulauncher.domain.Elm327Protocol
import java.util.Locale

/**
 * Well-known head-unit apps with ordered candidate package names.
 *
 * Each entry lists packages from most-preferred to fallback.
 * [AppCatalogRepository.launch] tries them in order until one resolves.
 */
enum class QuickApp(val candidates: List<String>) {

    YANDEX_MAPS(
        listOf(
            "ru.yandex.yandexmaps",
            "ru.yandex.yandexnavi",
            "ru.dublgis.dgismobile",
            "net.osmand.plus",
            "net.osmand",
            "app.organicmaps",
            "app.comaps",
            "com.generalmagic.magicearth",
            "com.google.android.apps.maps"
        )
    ),

    YANDEX_MUSIC(
        listOf(
            "ru.yandex.music",
            "com.zvooq.openplay",
            "com.aimp.player",
            "com.maxmpz.audioplayer",
            "com.spotify.music",
            "com.vkontakte.android"
        )
    ),

    BLUETOOTH_AUDIO(
        listOf(
            "com.xyauto.btmusic",
            "com.autochips.bluetooth",
            "com.xyauto.bt"
        )
    ),

    ZLINK(
        listOf(
            "com.zjinnova.zlink",
            "com.zjinnova.zlink5",
            "com.carlink.e",
            "com.carletter.car",
            "cn.manstep.phonemirrorBox",
            "com.suding.speedplay",
            "net.easyconn"
        )
    ),

    RADIO(
        listOf(
            "com.acloud.stub.extradio",
            "com.xyauto.radio",
            "com.android.fmradio"
        )
    ),

    CAR_SCANNER(
        listOf("com.ovz.carscanner.rustore") + Elm327Protocol.VERIFIED_SCANNER_YIELD_PACKAGES
    ),

    DSP(
        listOf(
            "com.xyauto.dspSetting",
            "com.xyauto.eq",
            "com.xyauto.sound"
        )
    ),

    SETTINGS(
        listOf(
            "com.xyauto.Settings",
            "com.android.settings"
        )
    );

    companion object {
        val DEFAULT_PINNED_PACKAGES: List<String> = listOf(
            "ru.yandex.yandexmaps",
            "ru.yandex.music",
            "com.zjinnova.zlink",
            "com.ovz.carscanner.rustore",
            "com.autochips.bluetooth",
            "com.acloud.stub.extradio"
        )

        private val packageIndex: Map<String, QuickApp> by lazy {
            val map = LinkedHashMap<String, QuickApp>()
            for (app in entries) {
                for (pkg in app.candidates) {
                    map.putIfAbsent(pkg, app)
                }
            }
            // Extra aliases not in any candidate list
            map.putIfAbsent("com.android.bluetooth", BLUETOOTH_AUDIO)
            map
        }

        /** Returns the [QuickApp] whose [candidates] include [packageName], or null. */
        fun forPackage(packageName: String): QuickApp? = packageIndex[packageName]

        /**
         * Returns a clean Russian/branded display label for cryptic OEM package labels
         * (e.g. `com.acloud.stub.extradio` manifests as raw `"extradio"`, `com.zjinnova.zlink` as `"X-Car"`).
         */
        fun friendlyLabelOverride(packageName: String): String? = when (packageName) {
            "com.acloud.stub.extradio", "com.xyauto.radio", "com.android.fmradio" -> "Радио FM"
            "com.zjinnova.zlink", "com.zjinnova.zlink5", "com.carlink.e" -> "ZLink"
            "com.carletter.car" -> "CarLink"
            "cn.manstep.phonemirrorBox" -> "AutoKit"
            "com.suding.speedplay" -> "SpeedPlay"
            "net.easyconn" -> "CarbitLink"
            "com.autochips.bluetooth", "com.android.bluetooth", "com.xyauto.btmusic", "com.xyauto.bt" -> "BT Audio"
            "com.ovz.carscanner.rustore", "com.ovz.carscanner" -> "Car Scanner"
            "com.xyauto.dspSetting", "com.xyauto.eq", "com.xyauto.sound" -> "DSP Звук"
            "com.zvooq.openplay" -> "Звук"
            "com.aimp.player" -> "AIMP"
            "com.maxmpz.audioplayer" -> "Poweramp"
            else -> null
        }

        fun friendlyFallbackLabel(packageName: String): String = when (packageName) {
            "ru.yandex.yandexmaps" -> "Я.Карты"
            "ru.yandex.yandexnavi" -> "Я.Навигатор"
            "ru.yandex.music" -> "Я.Музыка"
            else -> friendlyLabelOverride(packageName) ?: run {
                val segment = packageName.substringAfterLast('.')
                val clean = DataTextSanitizer.sanitizeDisplayText(
                    raw = segment,
                    maxLen = DataTextSanitizer.MAX_APP_LABEL_LEN,
                    maxScanChars = 512
                )
                val titled = clean.replaceFirstChar { it.uppercase(Locale.ROOT) }
                if (titled.length <= DataTextSanitizer.MAX_APP_LABEL_LEN) titled
                else DataTextSanitizer.sanitizeDisplayText(titled, DataTextSanitizer.MAX_APP_LABEL_LEN)
            }
        }
    }
}
