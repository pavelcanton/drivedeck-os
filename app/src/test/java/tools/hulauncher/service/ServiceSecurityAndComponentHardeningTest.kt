package tools.hulauncher.service

import android.content.Intent
import android.os.BadParcelableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import tools.hulauncher.LacettiApp
import tools.hulauncher.MainActivity
import tools.hulauncher.domain.YandexNavParser
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ServiceSecurityAndComponentHardeningTest {

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }

    private fun locateAppDir(): File {
        val manifest = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).firstOrNull { it.isFile }
            ?: error("Unable to locate app/src/main/AndroidManifest.xml from ${File("").absolutePath}")
        return manifest.canonicalFile.parentFile?.parentFile?.parentFile
            ?: error("Unable to resolve app directory from ${manifest.canonicalPath}")
    }

    // =========================================================================
    // 1. MainActivity.extractSanitizedRouteShareText (P0 BadParcelable & P1 SSRF/DoS)
    // =========================================================================

    @Test
    fun extractSanitizedRouteShareTextSurvivesBadParcelableAndHistoryFlag() {
        val fromBadExtras = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_SEND,
            flags = 0,
            mimeType = "text/plain",
            dataScheme = null,
            dataUriString = null,
            textProvider = { throw BadParcelableException("hostile custom Parcelable") },
            subjectProvider = { throw BadParcelableException("hostile subject Parcelable") }
        )
        assertNull("BadParcelableException must be swallowed cleanly", fromBadExtras)

        // Subject throwing does not block valid text extra
        val partialBadSubject = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_SEND,
            flags = 0,
            mimeType = "text/plain",
            dataScheme = null,
            dataUriString = null,
            textProvider = { "https://yandex.ru/maps/?rtext=~55.35,86.08" },
            subjectProvider = { throw BadParcelableException("bad subject") }
        )
        assertEquals("https://yandex.ru/maps/?rtext=~55.35,86.08", partialBadSubject)

        // FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY rejected for both ACTION_SEND and ACTION_VIEW
        val historySend = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_SEND,
            flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_ACTIVITY_NEW_TASK,
            mimeType = "text/plain",
            dataScheme = null,
            dataUriString = null,
            textProvider = { "https://yandex.ru/maps/?rtext=~55.35,86.08" },
            subjectProvider = { "Home" }
        )
        assertNull(historySend)

        val historyGeo = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_VIEW,
            flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
            mimeType = null,
            dataScheme = "geo",
            dataUriString = "geo:55.35,86.08?q=Home",
            textProvider = { null },
            subjectProvider = { null }
        )
        assertNull(historyGeo)
    }

    @Test
    fun extractSanitizedRouteShareTextBlocksBrowsableGeoSsrfBadMimeAndControlChars() {
        val rejectedGeoUris = listOf(
            "geo:0,0?q=https://ya.cc/evil",
            "geo:0,0?q=http://169.254.169.254/latest",
            "geo:0,0?q=yandexnavi://build_route_on_map?lat_to=1&lon_to=2",
            "geo:55.35,86.08\r\nX-Header: 1",
            "geo:55.35,86.08\u0000?q=Home",
            "geo:55.35,86.08\u007F",
            "   ",
            ""
        )
        for (badGeo in rejectedGeoUris) {
            assertNull(
                "Hostile geo URI must be rejected: $badGeo",
                MainActivity.extractSanitizedRouteShareText(
                    action = Intent.ACTION_VIEW,
                    flags = 0,
                    mimeType = null,
                    dataScheme = "geo",
                    dataUriString = badGeo,
                    textProvider = { null },
                    subjectProvider = { null }
                )
            )
        }

        // Non-geo schemes rejected on ACTION_VIEW
        for (scheme in listOf(null, "https", "http", "intent", "content", "file")) {
            assertNull(
                MainActivity.extractSanitizedRouteShareText(
                    action = Intent.ACTION_VIEW,
                    flags = 0,
                    mimeType = null,
                    dataScheme = scheme,
                    dataUriString = "geo:55.35,86.08?q=Home",
                    textProvider = { null },
                    subjectProvider = { null }
                )
            )
        }

        // Non-text MIME types rejected on ACTION_SEND
        for (badMime in listOf("image/png", "application/octet-stream", "video/mp4", "audio/mpeg", "")) {
            assertNull(
                "Non-text MIME '$badMime' must be rejected",
                MainActivity.extractSanitizedRouteShareText(
                    action = Intent.ACTION_SEND,
                    flags = 0,
                    mimeType = badMime,
                    dataScheme = null,
                    dataUriString = null,
                    textProvider = { "https://yandex.ru/maps/?rtext=~55.35,86.08" },
                    subjectProvider = { null }
                )
            )
        }

        // Unrelated actions rejected
        assertNull(
            MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_MAIN,
                flags = 0,
                mimeType = "text/plain",
                dataScheme = "geo",
                dataUriString = "geo:55.35,86.08",
                textProvider = { "geo:55.35,86.08" },
                subjectProvider = { null }
            )
        )
    }

    @Test
    fun extractSanitizedRouteShareTextCaps100KbPayloadsBeforeToStringAndAcceptsValidShares() {
        // Custom CharSequence that throws if full .toString() is called without subSequence capping first
        class BoundedOnlyCharSequence(private val backing: String) : CharSequence {
            override val length: Int get() = backing.length
            override fun get(index: Int): Char = backing[index]
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                backing.substring(startIndex, endIndex)

            override fun toString(): String =
                error("Full unbounded toString() MUST NOT be called on 100 KB Binder CharSequence")
        }

        val hugeText = BoundedOnlyCharSequence("T".repeat(100_000))
        val hugeSubject = BoundedOnlyCharSequence("S".repeat(100_000))
        val cappedSend = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_SEND,
            flags = 0,
            mimeType = "text/plain",
            dataScheme = null,
            dataUriString = null,
            textProvider = { hugeText },
            subjectProvider = { hugeSubject }
        )
        assertNotNull(cappedSend)
        val lines = cappedSend!!.split('\n')
        assertEquals(2, lines.size)
        assertEquals(256, lines[0].length)
        assertEquals(2_048, lines[1].length)

        // 100 KB geo: URI capped cleanly to 512 chars
        val hugeGeo = "geo:55.35,86.08?q=" + "A".repeat(100_000)
        val cappedGeo = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_VIEW,
            flags = 0,
            mimeType = null,
            dataScheme = "GEO",
            dataUriString = hugeGeo,
            textProvider = { null },
            subjectProvider = { null }
        )
        assertNotNull(cappedGeo)
        assertEquals(512, cappedGeo!!.length)
        assertTrue(cappedGeo.startsWith("geo:55.35,86.08?q="))

        // Valid Yandex share and geo: URI accepted cleanly across allowed MIME types
        for (mime in listOf(null, "text/plain", "TEXT/PLAIN", "*/*")) {
            val validSend = MainActivity.extractSanitizedRouteShareText(
                action = Intent.ACTION_SEND,
                flags = 0,
                mimeType = mime,
                dataScheme = null,
                dataUriString = null,
                textProvider = { "https://yandex.ru/maps/?rtext=~55.35,86.08" },
                subjectProvider = { "Вокзал Кемерово" }
            )
            assertEquals("Вокзал Кемерово\nhttps://yandex.ru/maps/?rtext=~55.35,86.08", validSend)
        }
        val validGeo = MainActivity.extractSanitizedRouteShareText(
            action = Intent.ACTION_VIEW,
            flags = 0,
            mimeType = null,
            dataScheme = "geo",
            dataUriString = "geo:55.35,86.08?q=Home",
            textProvider = { null },
            subjectProvider = { null }
        )
        assertEquals("geo:55.35,86.08?q=Home", validGeo)
    }

    // =========================================================================
    // 2. LacettiApp deep-link package pinning & PendingIntent creatorPackage allowlist
    // =========================================================================

    @Test
    fun lacettiAppDeepLinkAllowlistAndTrustedNavCreatorPackages() {
        val mapsUri = "yandexmaps://maps.yandex.ru/?rtext=55.35,86.08~55.40,86.10&rtt=auto"
        assertEquals(mapsUri to "ru.yandex.yandexmaps", LacettiApp.resolveYandexViewTarget(mapsUri))
        val upperMapsUri = "YANDEXMAPS://maps.yandex.ru/?rtext=~55.40,86.10"
        assertEquals(upperMapsUri to "ru.yandex.yandexmaps", LacettiApp.resolveYandexViewTarget(upperMapsUri))

        val naviUri = "yandexnavi://build_route_on_map?lat_to=55.40&lon_to=86.10"
        assertEquals(naviUri to "ru.yandex.yandexnavi", LacettiApp.resolveYandexViewTarget(naviUri))
        val mixedNaviUri = "YandexNavi://build_route_on_map?lat_to=55.40&lon_to=86.10"
        assertEquals(mixedNaviUri to "ru.yandex.yandexnavi", LacettiApp.resolveYandexViewTarget(mixedNaviUri))

        val rejectedUris = listOf(
            null,
            "",
            "   ",
            "https://yandex.ru/maps/?rtext=~55.40,86.10",
            "http://yandex.ru/maps",
            "intent://maps.yandex.ru/#Intent;scheme=yandexmaps;end",
            "file:///data/data/tools.hulauncher/shared_prefs/lacetti.xml",
            "javascript:alert(1)",
            "geo:55.35,86.08",
            "yandexmaps://ok\r\n",
            "yandexnavi://ok\u0000",
            "yandexmaps://ok\u007F",
            "yandexmaps://" + "a".repeat(2_040)
        )
        for (bad in rejectedUris) {
            assertNull("Outbound URI must be rejected: $bad", LacettiApp.resolveYandexViewTarget(bad))
        }

        // Trusted PendingIntent creatorPackage allowlist matches YandexNavParser.NAV_PACKAGES
        for (trusted in YandexNavParser.NAV_PACKAGES) {
            assertTrue("Expected trusted nav creator $trusted", LacettiApp.isTrustedNavCreatorPackage(trusted))
        }
        for (untrusted in listOf(null, "", "com.evil.spoof", "tools.hulauncher", "ru.yandex.music", "RU.YANDEX.YANDEXMAPS")) {
            assertFalse("Expected untrusted nav creator $untrusted", LacettiApp.isTrustedNavCreatorPackage(untrusted))
        }
    }

    // =========================================================================
    // 3. TelemetryService.shouldForwardLocationToPolicies gate
    // =========================================================================

    @Test
    fun telemetryServiceShouldForwardLocationToPoliciesRejectsStaleNullIslandAndInvalidCoords() {
        // Live valid & fresh cached valid accepted (including single-zero prime meridian / equator & Mercator edges)
        assertTrue(TelemetryService.shouldForwardLocationToPolicies(55.3549, 86.0873, isCached = false, isCachedFresh = false))
        assertTrue(TelemetryService.shouldForwardLocationToPolicies(55.3549, 86.0873, isCached = true, isCachedFresh = true))
        assertTrue(TelemetryService.shouldForwardLocationToPolicies(-85.05, -180.0, isCached = false, isCachedFresh = false))
        assertTrue(TelemetryService.shouldForwardLocationToPolicies(85.05, 180.0, isCached = false, isCachedFresh = false))
        assertTrue(TelemetryService.shouldForwardLocationToPolicies(0.0, 86.0, isCached = false, isCachedFresh = false))
        assertTrue(TelemetryService.shouldForwardLocationToPolicies(55.35, 0.0, isCached = false, isCachedFresh = false))

        // Stale cached rejected even with valid coordinates
        assertFalse(TelemetryService.shouldForwardLocationToPolicies(55.3549, 86.0873, isCached = true, isCachedFresh = false))

        // Null Island, non-finite, and out-of-bounds rejected for both live and fresh cached
        val badCoords = listOf(
            0.0 to 0.0,
            Double.NaN to 86.0,
            55.35 to Double.NaN,
            Double.POSITIVE_INFINITY to 86.0,
            55.35 to Double.NEGATIVE_INFINITY,
            85.06 to 86.0,
            -85.06 to 86.0,
            55.35 to 180.01,
            55.35 to -180.01
        )
        for ((lat, lon) in badCoords) {
            assertFalse("Live bad ($lat,$lon)", TelemetryService.shouldForwardLocationToPolicies(lat, lon, isCached = false, isCachedFresh = false))
            assertFalse("Fresh cached bad ($lat,$lon)", TelemetryService.shouldForwardLocationToPolicies(lat, lon, isCached = true, isCachedFresh = true))
        }
    }

    // =========================================================================
    // 4. AndroidManifest + network_security_config + ProGuard/R8 ABI Contract
    // =========================================================================

    @Test
    fun manifestNetworkSecurityAndProguardR8AbiContract() {
        val appDir = locateAppDir()
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }

        // 4a. AndroidManifest.xml security & component contracts
        val manifestDoc = dbf.newDocumentBuilder().parse(File(appDir, "src/main/AndroidManifest.xml"))
        val appEl = manifestDoc.getElementsByTagName("application").item(0) as Element
        assertEquals("false", appEl.getAttributeNS(ANDROID_NS, "allowBackup"))
        assertEquals("false", appEl.getAttributeNS(ANDROID_NS, "usesCleartextTraffic"))
        assertEquals("@xml/network_security_config", appEl.getAttributeNS(ANDROID_NS, "networkSecurityConfig"))
        assertEquals(".LacettiApp", appEl.getAttributeNS(ANDROID_NS, "name"))

        val permNodes = manifestDoc.getElementsByTagName("uses-permission")
        val permissions = (0 until permNodes.length).map { (permNodes.item(it) as Element).getAttributeNS(ANDROID_NS, "name") }.toSet()
        assertTrue("FOREGROUND_SERVICE permission required on Pie API 28", "android.permission.FOREGROUND_SERVICE" in permissions)

        val svcNodes = manifestDoc.getElementsByTagName("service")
        val servicesByName = (0 until svcNodes.length)
            .map { svcNodes.item(it) as Element }
            .associateBy { it.getAttributeNS(ANDROID_NS, "name") }
        val telemetrySvc = servicesByName[".service.TelemetryService"]
        assertNotNull(telemetrySvc)
        assertEquals("false", telemetrySvc!!.getAttributeNS(ANDROID_NS, "exported"))

        val mediaSvc = servicesByName[".service.MediaNotificationListener"]
        assertNotNull(mediaSvc)
        assertEquals(
            "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
            mediaSvc!!.getAttributeNS(ANDROID_NS, "permission")
        )

        val aliasNodes = manifestDoc.getElementsByTagName("activity-alias")
        val aliasesByName = (0 until aliasNodes.length)
            .map { aliasNodes.item(it) as Element }
            .associateBy { it.getAttributeNS(ANDROID_NS, "name") }
        val shareAlias = aliasesByName[".RouteShareAlias"]
        assertNotNull(shareAlias)
        assertEquals(".MainActivity", shareAlias!!.getAttributeNS(ANDROID_NS, "targetActivity"))

        // 4b. network_security_config.xml cleartext disabled & system CAs only
        val nscDoc = dbf.newDocumentBuilder().parse(File(appDir, "src/main/res/xml/network_security_config.xml"))
        val baseConfig = nscDoc.getElementsByTagName("base-config").item(0) as Element
        assertEquals("false", baseConfig.getAttribute("cleartextTrafficPermitted"))
        val certNodes = nscDoc.getElementsByTagName("certificates")
        val certSources = (0 until certNodes.length).map { (certNodes.item(it) as Element).getAttribute("src") }
        assertEquals(listOf("system"), certSources)

        // 4c. proguard-rules.pro 4/4 component rules + 16/16 persisted enums (exact 98 constants)
        val proguardLines = File(appDir, "proguard-rules.pro").readLines(Charsets.UTF_8)
        val expectedComponents = listOf(
            "tools.hulauncher.MainActivity",
            "tools.hulauncher.LacettiApp",
            "tools.hulauncher.service.TelemetryService",
            "tools.hulauncher.service.MediaNotificationListener"
        )
        val classLoader = javaClass.classLoader!!
        for (fqn in expectedComponents) {
            val expectedRule = "-keep public class $fqn { public <init>(); }"
            assertTrue("Missing self-contained ProGuard rule: $expectedRule", proguardLines.any { it.trim() == expectedRule })
            val loaded = Class.forName(fqn, false, classLoader)
            assertEquals(fqn, loaded.name)
        }

        val enumRuleRegex = Regex("""^-keep\s+enum\s+([A-Za-z0-9_.]+)\s*\{.*values\(\).*valueOf\(java\.lang\.String\).*\}$""")
        val keptEnums = proguardLines.mapNotNull { line -> enumRuleRegex.matchEntire(line.trim())?.groupValues?.get(1) }
        assertEquals("Expected exact 16 persisted domain enums in proguard-rules.pro", 16, keptEnums.size)
        assertEquals("Duplicate enum rules in proguard-rules.pro", 16, keptEnums.toSet().size)

        var totalConstants = 0
        for (enumFqn in keptEnums) {
            val enumCls = Class.forName(enumFqn, false, classLoader)
            assertTrue("Kept entry must be an enum: $enumFqn", enumCls.isEnum)
            val constants = enumCls.enumConstants
            assertNotNull("Enum constants missing for $enumFqn", constants)
            assertTrue("Enum must be non-empty: $enumFqn", constants!!.isNotEmpty())
            totalConstants += constants.size
        }
        assertEquals("Persisted domain enum constant count ABI drift detected", 98, totalConstants)
    }
}
