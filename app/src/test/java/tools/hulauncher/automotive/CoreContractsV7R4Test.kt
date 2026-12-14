package tools.hulauncher.automotive

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.persistence.BackupRotationManager
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * Law-3 Red->Green regression suite for C2-r4 closing SEC-001 (unquoted scheme + quoted value,
 * explicit '+' coordinates), SEC-009 (first-principles whitelist token isolation for scheme-less
 * URLs, IPv6/Unicode/underscore/single-label/path-relative/key=value wrappers, fragment rejection,
 * exact lon/lat ordering), and BUG-010 (non-UTF-8 binary garbage backup classification).
 */
class CoreContractsV7R4Test {

    @get:Rule
    val tmp = TemporaryFolder()

    // =========================================================================
    // 1. SEC-001 (P0): Unquoted scheme + quoted credential & '+' coordinates
    // =========================================================================

    @Test
    fun sec001_redactsUnquotedSchemeWithQuotedSecretsAndExplicitPlusCoordinates() {
        val secretSamples = listOf(
            """token=Basic "dXNlcjpzZWNyZXRwYXNz"""" to "dXNlcjpzZWNyZXRwYXNz",
            """token=Token "mySuperSecret99"""" to "mySuperSecret99",
            """api_key: Basic 'dXNlcjpwYXNzMTIz'""" to "dXNlcjpwYXNzMTIz",
            """token=Bearer "eyJhbGciOiJIUzI1NiJ9.quotedBody.sig44"""" to "quotedBody",
            """secret=Digest "nonceSecretValue77"""" to "nonceSecretValue77",
            """access_token = ApiKey 'myApiKeySecret88'""" to "myApiKeySecret88",
            """password=Basic "pass with spaces and \"quotes\""""" to "pass with spaces",
            """Bearer "standaloneQuotedJwt.payload.sig99"""" to "standaloneQuotedJwt",
            """Bearer 'standaloneSingleQuotedJwt.sig11'""" to "standaloneSingleQuotedJwt",
            """token=Basic , ok=true""" to "Basic"
        )
        for ((raw, forbidden) in secretSamples) {
            val redacted = SubsystemHealthDiagnostics.redactPii(raw)
            assertFalse("Secret [$forbidden] leaked from [$raw] -> [$redacted]", redacted.contains(forbidden))
            assertTrue("Expected [SECRET_REDACTED] in [$redacted]", redacted.contains("[SECRET_REDACTED]"))
            assertEquals("Idempotency failed for [$raw]", redacted, SubsystemHealthDiagnostics.redactPii(redacted))
        }

        // Preserve non-secret sibling values after unquoted-scheme + quoted-secret
        val siblingCheck = SubsystemHealthDiagnostics.redactPii("""token=Basic "dXNlcjpzZWNyZXRwYXNz", status=ok""")
        assertFalse(siblingCheck.contains("dXNlcjpzZWNyZXRwYXNz"))
        assertTrue("Sibling non-secret field must be preserved: $siblingCheck", siblingCheck.contains("status=ok"))

        // Explicit '+' prefixed keyed and plain coordinates
        val plusCoordSamples = listOf(
            "lat=+55.354968 lon=+86.087314",
            "lon=+86.087314 lat=+55.354968",
            "latitude: +55.354968, longitude: +86.087314",
            """{"lat": "+55.354968", "lon": "+86.087314"}""",
            "+55.354968, +86.087314",
            "pos +55.354968,+86.087314",
            "geo:+55.354968,+86.087314"
        )
        for (sample in plusCoordSamples) {
            val redacted = SubsystemHealthDiagnostics.redactPii(sample)
            assertFalse("Exact +lat leaked from [$sample] -> [$redacted]", redacted.contains("55.354968"))
            assertFalse("Exact +lon leaked from [$sample] -> [$redacted]", redacted.contains("86.087314"))
            assertTrue("Expected [COORD_APPROX_55.4,86.1] for [$sample] -> [$redacted]", redacted.contains("[COORD_APPROX_55.4,86.1]"))
        }

        // Signed-zero canonicalization with explicit '+'
        val plusZero = SubsystemHealthDiagnostics.redactPii("lat=+0.0001 lon=-0.0001")
        assertTrue("Expected [COORD_APPROX_0.0,0.0], got: $plusZero", plusZero.contains("[COORD_APPROX_0.0,0.0]"))

        // End-to-end support report redaction for these vectors
        val report = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 28,
            deviceModel = "YT5760B",
            items = listOf(
                SubsystemHealthItem(
                    id = "sec",
                    titleRu = """token=Basic "titleBasicSecret11"""",
                    status = HealthStatus.WARN,
                    detailRu = "lat=+55.354968 lon=+86.087314"
                )
            ),
            extraNotes = """api_key: Basic 'notesBasicSecret22' +55.354968, +86.087314"""
        )
        assertFalse(report.contains("titleBasicSecret11"))
        assertFalse(report.contains("notesBasicSecret22"))
        assertFalse(report.contains("55.354968"))
        assertFalse(report.contains("86.087314"))
        assertTrue(report.contains("[COORD_APPROX_55.4,86.1]"))
    }

    // =========================================================================
    // 2. SEC-009 (P1): Strict Whitelist Token Isolation (no plain-coord leak)
    // =========================================================================

    @Test
    fun sec009_strictWhitelistRejectsFragmentMalformedAndAllNonAllowlistedWrappers() {
        val mustRejectPayloads = listOf(
            // Allowlisted scheme-less URLs with fragments, fragment-before-query, arbitrary query, or malformed ?m=
            "2gis.ru/kemerovo#55.3549,86.0873",
            "2gis.ru/kemerovo#?m=55.3549,86.0873",
            "2gis.ru/kemerovo#frag=55.3549,86.0873",
            "2gis.ru/kemerovo?m=55.3549,86.0873;evil",
            "2gis.ru/kemerovo?evil=55.3549,86.0873",
            "yandex.ru/maps#55.3549,86.0873",
            "yandex.ru/maps#?ll=55.3549,86.0873",
            "yandex.ru/maps/#?pt=55.3549,86.0873",
            "yandex.ru/maps/?evil=55.3549,86.0873",
            // IPv6 literals (with and without outer brackets or ports)
            "[::1]/redir?coords=55.3549,86.0873",
            "[::1]/redir?next=geo:55.3549,86.0873",
            "[2001:db8::1]/redir?next=geo:55.3549,86.0873",
            "[::1]:8080/redir?coords=55.3549,86.0873",
            "[[::1]/redir?coords=55.3549,86.0873]",
            // Unicode/IDN, underscore, single-label, path-relative, key=value, backslash, embedded geo:
            "evil.рф/redir?next=geo:55.3549,86.0873",
            "evil.рф/redir?coords=55.3549,86.0873",
            "evil_host.com/redir?next=geo:55.3549,86.0873",
            "intranet/redir?coords=55.3549,86.0873",
            "intranet/redir?next=geo:55.3549,86.0873",
            "/redir?next=geo:55.3549,86.0873",
            "/redir?coords=55.3549,86.0873",
            "foo=geo:55.3549,86.0873",
            "coords=55.3549,86.0873",
            "foo(geo:55.3549,86.0873)",
            "prefix,geo:55.3549,86.0873",
            "2gis.ru\\kemerovo?m=86.0873,55.3549",
            "2gis.ru:443/kemerovo?m=86.0873,55.3549",
            "https://yandex.ru:8443/maps/?pt=86.0873,55.3549",
            "https://evil.example/phish?m=86.0873,55.3549",
            "https://example.com/page 55.3549, 86.0873",
            "2gis.ru/kemerovo 55.3549, 86.0873",
            "geo:0,0#55.3549,86.0873",
            "geo:55.3549,86.0873;crs=evil",
            "geo:55.3549,86.0873(unclosed https://evil.example/x"
        )
        for (payload in mustRejectPayloads) {
            assertNull(
                "Adversarial/malformed deep-link payload MUST be rejected: $payload",
                TwoGisAndDeepLinkParser.parseSharedLink(payload)
            )
        }
    }

    @Test
    fun sec009_allowlistedSchemelessUrlsPreserveExactLonLatOrderAndProviderWithoutPlainFallback() {
        // Allowlisted scheme-less 2GIS URLs parse strictly via 2GIS (lon,lat -> destLat, destLon, TWO_GIS)
        val moscow2Gis = TwoGisAndDeepLinkParser.parseSharedLink("2gis.ru/moscow?m=37.6173,55.7558")
        assertNotNull("Valid allowlisted scheme-less 2GIS URL must parse strictly", moscow2Gis)
        assertEquals(NavDeepLinkProvider.TWO_GIS, moscow2Gis!!.provider)
        assertEquals("Moscow lat must be 55.7558 (not swapped lon 37.6173)", 55.7558, moscow2Gis.target.destLat, 1e-6)
        assertEquals("Moscow lon must be 37.6173", 37.6173, moscow2Gis.target.destLon, 1e-6)

        val kemerovo2Gis = TwoGisAndDeepLinkParser.parseSharedLink("2gis.ru/kemerovo?m=86.0873,55.3549")
        assertNotNull(kemerovo2Gis)
        assertEquals(NavDeepLinkProvider.TWO_GIS, kemerovo2Gis!!.provider)
        assertEquals("Kemerovo lat must be 55.3549 (never Arctic 86.0873)", 55.3549, kemerovo2Gis.target.destLat, 1e-6)
        assertEquals(86.0873, kemerovo2Gis.target.destLon, 1e-6)

        // Allowlisted scheme-less Yandex URL parses strictly via Yandex (lon,lat -> destLat, destLon, YANDEX)
        val moscowYandex = TwoGisAndDeepLinkParser.parseSharedLink("yandex.ru/maps/?pt=37.6173,55.7558")
        assertNotNull("Valid allowlisted scheme-less Yandex URL must parse strictly", moscowYandex)
        assertEquals(NavDeepLinkProvider.YANDEX, moscowYandex!!.provider)
        assertEquals("Moscow lat must be 55.7558 (not swapped lon 37.6173)", 55.7558, moscowYandex.target.destLat, 1e-6)
        assertEquals("Moscow lon must be 37.6173", 37.6173, moscowYandex.target.destLon, 1e-6)

        // Benign colon inside query text parameter (e.g. '&text=Cafe:Open') must NOT be falsely rejected
        val benignColon = TwoGisAndDeepLinkParser.parseSharedLink("https://yandex.ru/maps/?pt=86.12,55.38&text=Cafe:Open")
        assertNotNull("Benign '&text=Cafe:Open' query value must remain accepted", benignColon)
        assertEquals(NavDeepLinkProvider.YANDEX, benignColon!!.provider)
        assertEquals(55.38, benignColon.target.destLat, 1e-6)

        // Plain prose with house fraction and clock time still parses plain coordinates cleanly
        val proseCoords = TwoGisAndDeepLinkParser.parseSharedLink("ул. Ленина 15/2 встреча в 12:30 55.3549, 86.0873")
        assertNotNull("Plain coordinates alongside house fraction and clock time must parse", proseCoords)
        assertEquals(55.3549, proseCoords!!.target.destLat, 1e-6)
        assertEquals(86.0873, proseCoords.target.destLon, 1e-6)

        // Bracket-wrapped valid URL still parses cleanly
        val bracketWrapped = TwoGisAndDeepLinkParser.parseSharedLink("[https://2gis.ru/kemerovo?m=86.0912,55.3567]")
        assertNotNull(bracketWrapped)
        assertEquals(NavDeepLinkProvider.TWO_GIS, bracketWrapped!!.provider)
        assertEquals(55.3567, bracketWrapped.target.destLat, 1e-6)

        // Surrounding prose line fallback label preserved on isolated geo:/Yandex URL
        val prosePlusGeo = TwoGisAndDeepLinkParser.parseSharedLink("Парковка\ngeo:55.3550,86.0873")
        assertNotNull(prosePlusGeo)
        assertEquals(NavDeepLinkProvider.GEO_URI, prosePlusGeo!!.provider)
        assertEquals("Парковка", prosePlusGeo.target.label)
    }

    // =========================================================================
    // 3. BUG-010 Nit: 50KB non-UTF-8 binary garbage -> CORRUPT_OR_INVALID_JSON
    // =========================================================================

    @Test
    fun bug010_binaryNonUtf8BackupUnder64KiBClassifiesAsCorruptNotOversize() {
        val filesDir = tmp.newFolder("bug010_r4_prefs")
        val sdDir = tmp.newFolder("bug010_r4_sd")
        val backupFile = File(sdDir, "backup.json")
        // 50,000 raw 0xFF bytes (< 65,536 bytes on disk, would expand to 150,000 bytes if decoded with lossy U+FFFD)
        backupFile.writeBytes(ByteArray(50_000) { 0xFF.toByte() })

        val candidates = listOf(backupFile to true)
        val prefsStore = PrefsStore(createFakeContext(filesDir, createInMemorySharedPrefs())) { candidates }
        val mgr = BackupRotationManager { 50_000L }
        val report = mgr.importWithDiagnosticsAndUndo(prefsStore, candidates)
        assertEquals(
            "50KB non-UTF-8 binary file under 64KiB must classify as CORRUPT_OR_INVALID_JSON (not OVERSIZE_REJECTED)",
            BackupFailureReason.CORRUPT_OR_INVALID_JSON,
            report.reason
        )
    }

    private fun createInMemorySharedPrefs(): SharedPreferences {
        val store = ConcurrentHashMap<String, Any?>()
        val editorProxy: SharedPreferences.Editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean" -> {
                    val k = args[0] as String
                    val v = args[1]
                    if (v == null) store.remove(k) else store[k] = v
                    proxy
                }
                "remove" -> { store.remove(args[0] as String); proxy }
                "clear" -> { store.clear(); proxy }
                "commit" -> true
                "apply" -> Unit
                else -> proxy
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getString" -> (store[args[0] as String] as? String) ?: args[1]
                "getInt" -> (store[args[0] as String] as? Int) ?: args[1]
                "getLong" -> (store[args[0] as String] as? Long) ?: args[1]
                "getFloat" -> (store[args[0] as String] as? Float) ?: args[1]
                "getBoolean" -> (store[args[0] as String] as? Boolean) ?: args[1]
                "contains" -> store.containsKey(args[0] as String)
                "getAll" -> HashMap(store)
                "edit" -> editorProxy
                else -> null
            }
        } as SharedPreferences
    }

    private fun createFakeContext(filesDir: File, sp: SharedPreferences): Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
            override fun getSystemService(name: String): Any? = null
        }
}
