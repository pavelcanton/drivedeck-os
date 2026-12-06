package tools.hulauncher

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.BackgroundPrefsSnapshot
import tools.hulauncher.data.DataNetSecurity
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.NightTileTinter
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.WidgetLayoutEngine
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Phase 4.1 mechanical Red->Green TDD contract & regression suite covering:
 * BUG-001, BUG-007, BUG-044, BUG-068, ARCH-005, and LEGAL-004.
 */
class Phase41ContractsTest {

    private fun resolveAppDir(): File {
        val candidates = listOf(File("."), File("app"))
        return candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("Could not locate app module dir from cwd=${File("").absolutePath}")
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) updates[key] = null }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                if (clearAll) map.clear()
                for ((k, v) in updates) {
                    if (v == null) map.remove(k) else map[k] = v
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    private class FakeAppContext(
        private val sp: SharedPreferences,
        private val dir: File
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        override fun getFilesDir(): File = dir
    }

    // -------------------------------------------------------------------------
    // BUG-001: AndroidManifest.xml @string/route_share_label + full configChanges
    // -------------------------------------------------------------------------

    @Test
    fun bug001_manifestUsesRouteShareStringResourceAndFullMainActivityConfigChanges() {
        val appDir = resolveAppDir()
        val manifestFile = File(appDir, "src/main/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"

        val activities = doc.getElementsByTagName("activity")
        var mainActivityChanges: String? = null
        for (i in 0 until activities.length) {
            val el = activities.item(i) as org.w3c.dom.Element
            if (el.getAttributeNS(androidNs, "name") == ".MainActivity") {
                mainActivityChanges = el.getAttributeNS(androidNs, "configChanges")
            }
        }
        assertNotNull("MainActivity must declare android:configChanges", mainActivityChanges)
        val changeFlags = mainActivityChanges!!.split('|').map { it.trim() }.toSet()
        for (req in listOf(
            "orientation", "screenSize", "keyboardHidden", "keyboard", "navigation",
            "screenLayout", "smallestScreenSize", "uiMode", "density", "mcc", "mnc"
        )) {
            assertTrue("MainActivity android:configChanges missing '$req' (actual: $changeFlags)", req in changeFlags)
        }

        val aliases = doc.getElementsByTagName("activity-alias")
        var aliasEl: org.w3c.dom.Element? = null
        for (i in 0 until aliases.length) {
            val el = aliases.item(i) as org.w3c.dom.Element
            if (el.getAttributeNS(androidNs, "name") == ".RouteShareAlias") {
                aliasEl = el
            }
        }
        assertNotNull(".RouteShareAlias must exist in AndroidManifest.xml", aliasEl)
        assertEquals("@string/route_share_label", aliasEl!!.getAttributeNS(androidNs, "label"))
        assertEquals("true", aliasEl.getAttributeNS(androidNs, "exported"))
        assertEquals(".MainActivity", aliasEl.getAttributeNS(androidNs, "targetActivity"))

        // Preserve SEND (text/plain) and VIEW (geo:) intent filters
        val filters = aliasEl.getElementsByTagName("intent-filter")
        var hasSendTextPlain = false
        var hasViewGeo = false
        for (i in 0 until filters.length) {
            val f = filters.item(i) as org.w3c.dom.Element
            val actions = (0 until f.getElementsByTagName("action").length).map {
                (f.getElementsByTagName("action").item(it) as org.w3c.dom.Element).getAttributeNS(androidNs, "name")
            }
            val dataNodes = f.getElementsByTagName("data")
            for (d in 0 until dataNodes.length) {
                val dataEl = dataNodes.item(d) as org.w3c.dom.Element
                if ("android.intent.action.SEND" in actions && dataEl.getAttributeNS(androidNs, "mimeType") == "text/plain") {
                    hasSendTextPlain = true
                }
                if ("android.intent.action.VIEW" in actions && dataEl.getAttributeNS(androidNs, "scheme") == "geo") {
                    hasViewGeo = true
                }
            }
        }
        assertTrue("RouteShareAlias must preserve ACTION_SEND text/plain intent-filter", hasSendTextPlain)
        assertTrue("RouteShareAlias must preserve ACTION_VIEW geo: intent-filter", hasViewGeo)

        // Verify @string/route_share_label resource exists in values/strings.xml
        val stringsXml = File(appDir, "src/main/res/values/strings.xml").readText(StandardCharsets.UTF_8)
        assertTrue("strings.xml must define route_share_label", stringsXml.contains("""name="route_share_label""""))
    }

    // -------------------------------------------------------------------------
    // BUG-007: pureJvmJacocoIncludes expansion, NightTileTinter coverage & per-class floor
    // -------------------------------------------------------------------------

    @Test
    fun bug007_pureJvmJacocoIncludesAllSecurityCoreClassesAndEnforcesPerClassFloor() {
        val appDir = resolveAppDir()
        val gradleKts = File(appDir, "build.gradle.kts").readText(StandardCharsets.UTF_8)

        val includesStart = gradleKts.indexOf("val pureJvmJacocoIncludes = listOf(")
        assertTrue("pureJvmJacocoIncludes must exist in app/build.gradle.kts", includesStart >= 0)
        val includesBlock = gradleKts.substring(includesStart, gradleKts.indexOf(')', includesStart))
        for (requiredPattern in listOf(
            "tools/hulauncher/data/DataNetSecurity*",
            "tools/hulauncher/data/DataFileSecurity*",
            "tools/hulauncher/data/AtomicJsonFileStore*",
            "tools/hulauncher/data/TilePaletteGate*",
            "tools/hulauncher/service/TelemetryHub*"
        )) {
            assertTrue(
                "pureJvmJacocoIncludes missing required pure-JVM core pattern '$requiredPattern'",
                includesBlock.contains(requiredPattern)
            )
        }

        val checkStart = gradleKts.indexOf("val jacocoPureJvmBranchCheck by tasks.registering")
        assertTrue("jacocoPureJvmBranchCheck must exist", checkStart >= 0)
        val checkBlock = gradleKts.substring(checkStart, gradleKts.indexOf("configurations.configureEach", checkStart))
        assertTrue("Aggregate 95% branch threshold must remain intact", checkBlock.contains("""minimum = "0.95".toBigDecimal()"""))
        assertTrue(
            "jacocoPureJvmBranchCheck must enforce a per-class branch floor (element = \"CLASS\")",
            checkBlock.contains("""element = "CLASS"""")
        )

        // Verify NightTileTinter exposes pure-JVM pixel buffer helper so ARGB_8888 / RGB_565 branches execute without Android Bitmap
        val argbBufferFn = NightTileTinter::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("tintArgb8888Buffer")
        }
        assertNotNull("NightTileTinter must expose pure-JVM tintArgb8888Buffer helper for branch coverage", argbBufferFn)
        val sampleArgb = intArrayOf(0xFF_FF0000.toInt(), 0x80_00FF00.toInt(), 0x00_0000FF)
        val expectedArgb = sampleArgb.map { NightTileTinter.tintArgb8888Pixel(it) }.toIntArray()
        argbBufferFn!!.isAccessible = true
        argbBufferFn.invoke(NightTileTinter, sampleArgb, sampleArgb.size)
        for (i in sampleArgb.indices) {
            assertEquals("ARGB buffer pixel $i mismatch", expectedArgb[i], sampleArgb[i])
        }
    }

    // -------------------------------------------------------------------------
    // BUG-044: pendingAppWidgetId persistence & startup orphan reaping
    // -------------------------------------------------------------------------

    @Test
    fun bug044_pendingAppWidgetIdPersistsAcrossProcessDeathAndStartupReapsOrphans() {
        val tempDir = Files.createTempDirectory("phase41-bug044").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val ctx = FakeAppContext(sp, tempDir)
            val store1 = PrefsStore(ctx)

            val pendingField = BackgroundPrefsSnapshot::class.java.declaredFields.firstOrNull {
                it.name == "pendingAppWidgetId"
            }
            assertNotNull("BackgroundPrefsSnapshot must persist pendingAppWidgetId", pendingField)
            pendingField!!.isAccessible = true
            assertEquals(-1, pendingField.getInt(store1.background))

            val setPendingMethod = PrefsStore::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("setPendingAppWidgetId")
            }
            assertNotNull("PrefsStore must expose internal setPendingAppWidgetId(Int)", setPendingMethod)
            setPendingMethod!!.isAccessible = true
            setPendingMethod.invoke(store1, 77)
            PrefsStore.flushPendingBackgroundCommits()
            assertEquals(77, pendingField.getInt(store1.background))

            // Simulate process death with android:stateNotNeeded="true" (fresh PrefsStore reading SharedPreferences)
            val store2 = PrefsStore(ctx)
            assertEquals("pendingAppWidgetId must survive process death via PrefsStore", 77, pendingField.getInt(store2.background))

            // Clearing pendingAppWidgetId on commit/cancel persists -1 across restart
            setPendingMethod.invoke(store2, -1)
            PrefsStore.flushPendingBackgroundCommits()
            val store3 = PrefsStore(ctx)
            assertEquals(-1, pendingField.getInt(store3.background))

            // Startup orphan reaping preserves active + pending widget IDs and deletes all orphans
            val reapMethod = MainActivity.Companion::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("reapOrphanedAppWidgetIds")
            }
            assertNotNull("MainActivity.Companion must expose reapOrphanedAppWidgetIds helper", reapMethod)
            reapMethod!!.isAccessible = true
            val deletedWithPending = mutableListOf<Int>()
            val deleteCallback1: (Int) -> Unit = { id -> deletedWithPending.add(id) }
            reapMethod.invoke(MainActivity.Companion, intArrayOf(10, 20, 30, 40, 30), 10, 20, deleteCallback1)
            assertEquals("Only orphan IDs (not active=10 or pending=20) may be reaped", listOf(30, 40), deletedWithPending)

            val deletedAfterCancel = mutableListOf<Int>()
            val deleteCallback2: (Int) -> Unit = { id -> deletedAfterCancel.add(id) }
            reapMethod.invoke(MainActivity.Companion, intArrayOf(10, 20, 30), 10, -1, deleteCallback2)
            assertEquals("Active widget 10 must be preserved while 20 and 30 are reaped", listOf(20, 30), deletedAfterCancel)

            // Verify MainActivity wires PrefsStore persistence & host.appWidgetIds startup reaping
            val appDir = resolveAppDir()
            val mainActSrc = File(appDir, "src/main/java/tools/hulauncher/MainActivity.kt").readText(StandardCharsets.UTF_8)
            assertTrue("MainActivity must restore pendingAppWidgetId from prefsStore", mainActSrc.contains("pendingAppWidgetId") && mainActSrc.contains("setPendingAppWidgetId"))
            assertTrue("MainActivity must reap orphaned host.appWidgetIds on startup", mainActSrc.contains("reapOrphanedAppWidgetIds") && mainActSrc.contains("appWidgetIds"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-068: SettingsBackupCodec & applyBackupSnapshot hardening
    // -------------------------------------------------------------------------

    @Test
    fun bug068_settingsBackupCodecTextHueFallbackSurrogateLabelsCanonicalZeroFmKeysAndApplySanitization() {
        val sampleBase = SettingsBackupSnapshot(
            skin = LauncherSkin.AMBIENT_HORIZON,
            accentHue = Float.NaN,
            textTintMode = TextTintMode.CUSTOM_HUE,
            textHue = Float.NaN,
            themeOverride = ThemeOverrideMode.AUTO,
            wallpaperEnabled = true,
            slotsBySkin = LauncherSkin.entries.associateWith { WidgetLayoutEngine.defaultSlotsFor(it) },
            pinnedPackages = QuickApp.DEFAULT_PINNED_PACKAGES,
            radioPresetsTenths = FmRadioPresets.DEFAULTS,
            speedLimitPreset = SpeedLimitPreset.HIGHWAY_108,
            autoLaunchTarget = AutoLaunchTarget.NONE,
            obdLiveEnabled = false,
            tripCardMode = TripCardMode.TRIP,
            maintenanceConfig = MaintenanceConfig(),
            totalGpsDistanceKm = 12.5,
            totalEngineSeconds = 3600L,
            savedPlaces = listOf(
                SavedPlace(id = "eq1", label = "Экватор", lat = -0.0, lon = 86.087314, icon = SavedPlaceIcon.PIN)
            )
        )

        // 1. encode must use fallback=195f for textHue (not 205f) and canonicalize -0.0 lat/lon
        val encoded = SettingsBackupCodec.encode(sampleBase)
        val encodedObj = JSONObject(encoded)
        assertEquals(205.0, encodedObj.getDouble("accentHue"), 1e-4)
        assertEquals(195.0, encodedObj.getDouble("textHue"), 1e-4)
        val encPlace0 = encodedObj.getJSONArray("savedPlaces").getJSONObject(0)
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(encPlace0.getDouble("lat")))

        // 2. decode must preserve space-padded & surrogate-pair FM/SavedPlace labels, canonicalize -0.0, and reject non-canonical FM keys
        val paddedFmLabel = " ".repeat(30) + "Маяк"
        val surrogateFmLabel = " ".repeat(23) + "\uD83D\uDCFB"
        val paddedPlaceLabel = " ".repeat(70) + "Дом"
        val surrogatePlaceLabel = " ".repeat(63) + "\uD83C\uDFE0"

        val craftedJson = JSONObject(encoded).apply {
            put(
                "radioCustomLabels",
                JSONObject().apply {
                    put("1023", paddedFmLabel)
                    put("1053", surrogateFmLabel)
                    put("01023", "AliasedZero")
                    put("+1079", "AliasedPlus")
                    put(" 1018", "AliasedSpace")
                }
            )
            put(
                "savedPlaces",
                org.json.JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("id", "home_1")
                            put("label", paddedPlaceLabel)
                            put("lat", -0.0)
                            put("lon", 86.087314)
                            put("icon", "HOME")
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("id", "sur_2")
                            put("label", surrogatePlaceLabel)
                            put("lat", 55.354968)
                            put("lon", -0.0)
                            put("icon", "PIN")
                        }
                    )
                }
            )
        }.toString()

        val decoded = SettingsBackupCodec.decode(craftedJson)
        assertNotNull("Crafted valid v4 backup must decode", decoded)
        assertEquals("Маяк", decoded!!.radioCustomLabels[1023])
        assertEquals("\uD83D\uDCFB", decoded.radioCustomLabels[1053])
        assertNull("Non-canonical '+1079' FM key must be rejected", decoded.radioCustomLabels[1079])
        assertNull("Non-canonical ' 1018' FM key must be rejected", decoded.radioCustomLabels[1018])

        assertEquals(2, decoded.savedPlaces.size)
        assertEquals("Дом", decoded.savedPlaces[0].label)
        assertEquals("SavedPlace -0.0 lat must canonicalize to +0.0", 0L, java.lang.Double.doubleToRawLongBits(decoded.savedPlaces[0].lat))
        assertEquals("\uD83C\uDFE0", decoded.savedPlaces[1].label)
        assertEquals("SavedPlace -0.0 lon must canonicalize to +0.0", 0L, java.lang.Double.doubleToRawLongBits(decoded.savedPlaces[1].lon))

        // 3. applyBackupSnapshot must sanitize accentHue, textHue, and slotsBySkin
        val tempDir = Files.createTempDirectory("phase41-bug068").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val store = PrefsStore(FakeAppContext(sp, tempDir))
            val dirtySnap = sampleBase.copy(
                accentHue = Float.POSITIVE_INFINITY,
                textHue = Float.NEGATIVE_INFINITY,
                slotsBySkin = emptyMap()
            )
            val applyMethod = PrefsStore::class.java.declaredMethods.first { it.name.startsWith("applyBackupSnapshot") }
            applyMethod.isAccessible = true
            applyMethod.invoke(store, dirtySnap)
            PrefsStore.flushPendingBackgroundCommits()

            val applied = store.state.value
            assertEquals(205f, applied.accentHue, 1e-4f)
            assertEquals(195f, applied.textHue, 1e-4f)
            for (skin in LauncherSkin.entries) {
                assertEquals(
                    "applyBackupSnapshot must populate sanitized slots for $skin",
                    WidgetLayoutEngine.defaultSlotsFor(skin),
                    applied.slotsBySkin[skin]
                )
            }
        } finally {
            tempDir.deleteRecursively()
        }

        // 4. Backwards compatibility with valid v1..v4 backup JSON payloads
        for (v in 1..4) {
            val compat = SettingsBackupCodec.decode("""{"schemaVersion":$v,"skin":"NIGHT_DRIVE","accentHue":120,"textHue":180}""")
            assertNotNull("Valid schema v$v backup must remain decodable", compat)
            assertEquals(LauncherSkin.NIGHT_DRIVE, compat!!.skin)
            assertEquals(120f, compat.accentHue, 1e-4f)
            assertEquals(180f, compat.textHue, 1e-4f)
        }
    }

    // -------------------------------------------------------------------------
    // ARCH-005: Remove 4 stale shadow fields on LauncherPrefs, narrow dead APIs, align QuickApp
    // -------------------------------------------------------------------------

    @Test
    fun arch005_launcherPrefsRemovesStaleShadowFieldsPreservesBackgroundSnapshotAndAlignsQuickAppOverrides() {
        val launcherFieldNames = LauncherPrefs::class.java.declaredFields.map { it.name }.toSet()
        for (staleField in listOf("lastLat", "lastLon", "lastRadioFreqMhz", "cachedWeather")) {
            assertFalse(
                "LauncherPrefs must not retain permanently stale shadow field '$staleField'",
                staleField in launcherFieldNames
            )
        }

        val bgFieldNames = BackgroundPrefsSnapshot::class.java.declaredFields.map { it.name }.toSet()
        for (bgField in listOf("lastLat", "lastLon", "lastRadioFreqMhz", "cachedWeather", "radioPresetsTenths", "totalGpsDistanceKm", "totalEngineSeconds")) {
            assertTrue(
                "BackgroundPrefsSnapshot must remain sole source of truth for '$bgField'",
                bgField in bgFieldNames
            )
        }

        // Dead API verifyHostResolvesPublic removed from DataNetSecurity
        val dataNetMethods = DataNetSecurity::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("Dead wrapper verifyHostResolvesPublic should be removed", dataNetMethods.any { it.startsWith("verifyHostResolvesPublic") })

        // Non-reactive BackgroundPrefsSnapshot zero-recomposition guarantee preserved
        val tempDir = Files.createTempDirectory("phase41-arch005").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val store = PrefsStore(FakeAppContext(sp, tempDir))
            val stateBefore = store.state.value
            store.recordTelemetrySnapshot(lat = 55.41, lon = 86.15, gpsDistanceKm = 42.0, engineSeconds = 900L)
            store.recordRadioState(lastFreqMhz = 105.3)
            store.saveWeather(WeatherInfo(10, 9, 5, 12, 8, 0, "Ясно", "☀", 1_700_000_000_000L))
            assertEquals("Background writes must never emit to reactive LauncherPrefs state", stateBefore, store.state.value)
            assertEquals(55.41, store.background.lastLat, 1e-6)
            assertEquals(86.15, store.background.lastLon, 1e-6)
            assertEquals(105.3, store.background.lastRadioFreqMhz, 1e-6)
            assertEquals(10, store.background.cachedWeather?.tempC)
        } finally {
            tempDir.deleteRecursively()
        }

        // QuickApp friendly overrides aligned across all OEM radio/BT/DSP/Yandex candidates
        assertEquals("Радио FM", QuickApp.friendlyLabelOverride("com.android.fmradio"))
        assertEquals("BT Audio", QuickApp.friendlyLabelOverride("com.android.bluetooth"))
        assertEquals("DSP Звук", QuickApp.friendlyLabelOverride("com.xyauto.sound"))
        assertEquals("Я.Навигатор", QuickApp.friendlyFallbackLabel("ru.yandex.yandexnavi"))
    }

    // -------------------------------------------------------------------------
    // LEGAL-004: Complete Apache-2.0, NOTICE attributions, MIT, OSM ODbL, Open-Meteo CC BY 4.0 + Viewer
    // -------------------------------------------------------------------------

    @Test
    fun legal004_openSourceLicensesAssetBundlesApache2NoticeMitDataAttributionsAndInAppViewer() {
        val appDir = resolveAppDir()
        val licensesFile = File(appDir, "src/main/assets/legal/OPEN_SOURCE_LICENSES.txt")
        assertTrue("OPEN_SOURCE_LICENSES.txt must exist under app/src/main/assets/legal/", licensesFile.isFile)
        val text = licensesFile.readText(StandardCharsets.UTF_8)
        assertTrue("OPEN_SOURCE_LICENSES.txt must contain complete Apache-2.0 text (> 11 KB)", text.length >= 11_000)

        // Complete Apache License, Version 2.0 verbatim sections
        for (marker in listOf(
            "Apache License",
            "Version 2.0, January 2004",
            "http://www.apache.org/licenses/",
            "TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION",
            "4. Redistribution.",
            "9. Accepting Warranty or Additional Liability.",
            "END OF TERMS AND CONDITIONS"
        )) {
            assertTrue("OPEN_SOURCE_LICENSES.txt missing Apache-2.0 marker: $marker", text.contains(marker))
        }

        // Retained third-party NOTICE attributions (AndroidX, Jetpack Compose, Kotlin, Coroutines)
        for (noticeMarker in listOf(
            "AndroidX",
            "Jetpack Compose",
            "Kotlin",
            "kotlinx.coroutines"
        )) {
            assertTrue("OPEN_SOURCE_LICENSES.txt missing third-party NOTICE attribution: $noticeMarker", text.contains(noticeMarker))
        }

        // Project MIT license & data attributions (OSM ODbL, Open-Meteo CC BY 4.0)
        assertTrue("OPEN_SOURCE_LICENSES.txt missing MIT License", text.contains("MIT License") && text.contains("Copyright (c) 2026 pavelcanton"))
        assertTrue("OPEN_SOURCE_LICENSES.txt missing OpenStreetMap ODbL attribution", text.contains("OpenStreetMap") && text.contains("ODbL"))
        assertTrue("OPEN_SOURCE_LICENSES.txt missing Open-Meteo CC BY 4.0 attribution", text.contains("Open-Meteo") && text.contains("CC BY 4.0"))

        // In-app Licenses & Attributions viewer wired in CustomizerSystemTab
        val sysTabSrc = File(appDir, "src/main/java/tools/hulauncher/ui/screens/CustomizerSystemTab.kt").readText(StandardCharsets.UTF_8)
        assertTrue("CustomizerSystemTab must expose in-app Licenses viewer", sysTabSrc.contains("CustomizerLicensesCard"))

        val licensesCardFile = File(appDir, "src/main/java/tools/hulauncher/ui/screens/CustomizerLicensesCard.kt")
        assertTrue("CustomizerLicensesCard.kt must exist", licensesCardFile.isFile)
        val cardSrc = licensesCardFile.readText(StandardCharsets.UTF_8)
        assertTrue("CustomizerLicensesCard must reference legal/OPEN_SOURCE_LICENSES.txt", cardSrc.contains("legal/OPEN_SOURCE_LICENSES.txt"))

        // Verify pure-JVM asset loader helper works cleanly and handles IO failure safely
        val loaderClass = runCatching {
            Class.forName("tools.hulauncher.ui.screens.CustomizerLicensesCardKt")
        }.getOrNull()
        assertNotNull("CustomizerLicensesCardKt must compile with pure-JVM license loader", loaderClass)
        val loadMethod = loaderClass!!.declaredMethods.firstOrNull { it.name.startsWith("loadOpenSourceLicensesText") }
        assertNotNull("loadOpenSourceLicensesText helper must exist", loadMethod)
        loadMethod!!.isAccessible = true
        val okLoader: (String) -> InputStream = { ByteArrayInputStream("Apache License Test".toByteArray(StandardCharsets.UTF_8)) }
        assertEquals("Apache License Test", loadMethod.invoke(null, okLoader))
        val failLoader: (String) -> InputStream = { throw java.io.IOException("boom") }
        val fallback = loadMethod.invoke(null, failLoader) as String
        assertTrue("Fallback text must mention Apache 2.0 & OpenStreetMap", fallback.contains("Apache") && fallback.contains("OpenStreetMap"))
    }
}
