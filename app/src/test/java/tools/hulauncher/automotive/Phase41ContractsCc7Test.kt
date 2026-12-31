package tools.hulauncher.automotive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.RouteGeometryMath
import java.io.File

/**
 * Crystal Clean v7 Phase 4.1 (CONTRACT_FILES) Red->Green TDD regression suite:
 * SEC-001 (P0), BUG-010, BUG-033, SEC-005, PERF-008, SEC-010, PROTO-011, UX-009, UX-QW-05.
 */
class Phase41ContractsCc7Test {

    private fun repoRoot(): File {
        val base = File(System.getProperty("user.dir") ?: ".").canonicalFile
        var cur = base
        repeat(4) {
            if (File(cur, "app/build.gradle.kts").isFile) return cur
            cur = cur.parentFile ?: return@repeat
        }
        return base
    }

    @Test
    fun sec001_redactPii_scrubsMixedIpv6ZoneEncodedAndStandaloneCoordsAndSecretsIdempotently() {
        // 1. RFC 4291/6052 IPv4-embedded / NAT64 / mixed IPv6 + %zone suffixes
        val ipCases = listOf(
            "peer=::ffff:192.168.1.42" to "168.1.42",
            "Connected to ::ffff:192.168.1.42. Failed." to "168.1.42",
            "nat64=64:ff9b::192.0.2.33." to "0.2.33",
            "peer=::ffff:192.168.1.42_v1" to "168.1.42",
            "Connected to 192.168.1.42. Failed." to "168.1.42",
            "nat64=64:ff9b::192.0.2.33" to "0.2.33",
            "compat=::10.20.30.40" to "20.30.40",
            "six=2001:db8:0:0:0:ffff:192.0.2.1" to "0.2.1",
            "mapped0=::ffff:0:198.51.100.7" to "51.100.7",
            "zone=fe80::1%wlan0" to "wlan0",
            "zoneSentence=fe80::1%eth0. Next" to "eth0",
            "zonePort=fe80::1%eth0:8080" to "eth0",
            "zoneMixed=::ffff:192.168.1.42%eth0" to "eth0"
        )
        for ((input, leaked) in ipCases) {
            val out = SubsystemHealthDiagnostics.redactPii(input)
            assertFalse("IP/zone [$leaked] leaked in [$input] -> [$out]", out.contains(leaked))
            assertFalse("Partial zone leak h0 in [$input] -> [$out]", out.contains("h0:8080"))
            assertTrue("Expected [IP_REDACTED] for [$input] -> [$out]", out.contains("[IP_REDACTED]"))
            assertEquals("Idempotency failed for [$input]", out, SubsystemHealthDiagnostics.redactPii(out))
        }

        // 2. URL-encoded %2C/%2c pairs, yandexnavi lat_to/lon_to/lat_from/lon_from, mLatitude/mLongitude, non-adjacent & standalone keyed
        val coordCases = listOf(
            "https://maps.example/?ll=55.354968%2C86.087314" to listOf("55.354968", "86.087314"),
            "https://maps.example/?pt=55.354968%2c86.087314" to listOf("55.354968", "86.087314"),
            "https://maps.example/?ll=55.354968%2C%2086.087314" to listOf("55.354968", "86.087314"),
            "lat=55.354968,86.087314" to listOf("55.354968", "86.087314"),
            "lat=55.354968%2C86.087314" to listOf("55.354968", "86.087314"),
            "yandexnavi://build_route_on_map?lat_from=55.354968&lon_from=86.087314&lat_to=55.412345&lon_to=86.198765" to listOf("55.354968", "86.087314", "55.412345", "86.198765"),
            "mLatitude=55.354968 mLongitude=86.087314" to listOf("55.354968", "86.087314"),
            "lat=55.354968, alt=140.2, lon=86.087314" to listOf("55.354968", "86.087314"),
            """{"lat":55.354968,"speed":60,"lon":86.087314}""" to listOf("55.354968", "86.087314"),
            "lat=55.354968" to listOf("55.354968"),
            "lon=86.087314" to listOf("86.087314"),
            "lat_to=55.354968" to listOf("55.354968"),
            "mLongitude=86.087314" to listOf("86.087314")
        )
        for ((input, leakedParts) in coordCases) {
            val out = SubsystemHealthDiagnostics.redactPii(input)
            for (part in leakedParts) {
                assertFalse("Exact coord [$part] leaked in [$input] -> [$out]", out.contains(part))
            }
            assertTrue("Expected [COORD_APPROX_...] for [$input] -> [$out]", out.contains("[COORD_APPROX_"))
            assertEquals("Idempotency failed for [$input]", out, SubsystemHealthDiagnostics.redactPii(out))
        }

        // Preserve out-of-range non-coordinate telemetry (invalid in both lat,lon and lon,lat orders)
        val nonCoord = SubsystemHealthDiagnostics.redactPii("sensor=95.1234,96.0873")
        assertTrue("Out-of-range sensor pair must remain intact: $nonCoord", nonCoord.contains("95.1234,96.0873"))
        assertTrue(SubsystemHealthDiagnostics.redactPii("lat=95.1234").contains("95.1234"))
        assertTrue(SubsystemHealthDiagnostics.redactPii("lon=190.1234").contains("190.1234"))

        // 3. Cookie/Set-Cookie full header, X-Api-Key, client_secret/id_token/auth_token/session_id/passwd, raw 3-segment JWT
        val secretCases = listOf(
            "Cookie: sid=abc123; session=supersecret999; pref=dark" to listOf("abc123", "supersecret999", "pref=dark"),
            "Set-Cookie: sid=abc123; auth=topsecret888; Path=/; HttpOnly" to listOf("abc123", "topsecret888"),
            "X-Api-Key: sk-secret-123456" to listOf("sk-secret-123456"),
            "client_secret=super_secret_val123" to listOf("super_secret_val123"),
            "id_token=tok_id_999 auth_token=tok_auth_888 session_id=sess_777 passwd=mypw" to listOf("tok_id_999", "tok_auth_888", "sess_777", "mypw"),
            "jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyMTIzIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c" to listOf("eyJzdWIiOiJ1c2VyMTIzIn0", "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"),
            "bare eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyOTk5In0.AbCdEfGhIjKlMnOpQrStUvWxYz012345" to listOf("eyJzdWIiOiJ1c2VyOTk5In0", "AbCdEfGhIjKlMnOpQrStUvWxYz012345"),
            "bareDash eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyMTIzIn0.AbCdEfGh-" to listOf("eyJzdWIiOiJ1c2VyMTIzIn0", "AbCdEfGh-")
        )
        for ((input, leakedParts) in secretCases) {
            val out = SubsystemHealthDiagnostics.redactPii(input)
            for (part in leakedParts) {
                assertFalse("Secret [$part] leaked in [$input] -> [$out]", out.contains(part))
            }
            assertTrue("Expected [SECRET_REDACTED] for [$input] -> [$out]", out.contains("[SECRET_REDACTED]"))
            assertEquals("Idempotency failed for [$input]", out, SubsystemHealthDiagnostics.redactPii(out))
        }

        // Support report end-to-end redaction + ReDoS linearity bound on 100 KB input
        val report = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 28,
            deviceModel = "YT5760B",
            items = emptyList(),
            extraNotes = "peer=::ffff:192.168.1.42%wlan0 Cookie: a=1; b=secret99 lat=55.354968, alt=140, lon=86.087314"
        )
        assertFalse(report.contains("168.1.42"))
        assertFalse(report.contains("wlan0"))
        assertFalse(report.contains("secret99"))
        assertFalse(report.contains("55.354968"))

        val big = ("a".repeat(500) + " lat=" + "1".repeat(50) + " Cookie: " + "x".repeat(100) + "\n").repeat(160)
        val t0 = System.nanoTime()
        SubsystemHealthDiagnostics.redactPii(big)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("100KB redactPii must stay linear-time (<1000ms), took ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    @Test
    fun bug010_routePayloadCodec_rejectsCoercedNonStringGeometryAndStringNumbers() {
        // Non-string geometry `[[]]` previously coerced by JSONObject.optString into "[[]]" -> Null Island Polyline5!
        assertNull(
            "Array geometry [[]] must be rejected",
            RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":[[]],"distance":1500.0,"duration":120.0}]}""")
        )
        assertNull(
            "String-typed numeric distance must be rejected",
            RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"_p~iF~ps|U_ulLnnqC","distance":"1500.0","duration":120.0}]}""")
        )
        assertNull(
            "String-typed numeric duration must be rejected",
            RoutePayloadCodec.parseOsrmJson("""{"code":"Ok","routes":[{"geometry":"_p~iF~ps|U_ulLnnqC","distance":1500.0,"duration":"120.0"}]}""")
        )
        assertNull(
            "Non-string code must be rejected",
            RoutePayloadCodec.parseOsrmJson("""{"code":["Ok"],"routes":[{"geometry":"_p~iF~ps|U_ulLnnqC","distance":1500.0,"duration":120.0}]}""")
        )

        val validPoly = RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.3549, 86.0873, 55.3650, 86.0980))
        val sanLabel: (String?) -> String = { it.orEmpty() }
        val satInt: (JSONObject, String, Int) -> Int = { o, k, d -> StrictJsonGuard.optStrictInt(o, k) ?: d }
        val satLong: (JSONObject, String, Long) -> Long = { o, k, d -> StrictJsonGuard.optStrictLong(o, k) ?: d }

        assertNull(
            "Array polyline [[]] must be rejected in decodeRouteJson",
            RoutePayloadCodec.decodeRouteJson(
                """{"schemaVersion":1,"destLat":55.365,"destLon":86.098,"polyline":[[]]}""",
                sanLabel, satInt, satLong
            )
        )
        assertNull(
            "String-typed destLat must be rejected in decodeRouteJson",
            RoutePayloadCodec.decodeRouteJson(
                """{"schemaVersion":1,"destLat":"55.365","destLon":86.098,"polyline":"$validPoly"}""",
                sanLabel, satInt, satLong
            )
        )
        val strTotal = RoutePayloadCodec.decodeRouteJson(
            """{"schemaVersion":1,"destLat":55.365,"destLon":86.098,"polyline":"$validPoly","totalDistMeters":"500000","etaSeconds":"300"}""",
            sanLabel, satInt, satLong
        )
        assertNotNull(strTotal)
        assertTrue(
            "String-typed totalDistMeters must not coerce to 500000.0 (was ${strTotal!!.totalDistMeters})",
            strTotal.totalDistMeters < 10_000.0
        )
        assertEquals(
            "String-typed etaSeconds must not coerce to 300",
            0,
            strTotal.etaSeconds
        )

        // Valid OSRM and persisted payloads still decode cleanly
        val okOsrm = RoutePayloadCodec.parseOsrmJson(
            """{"code":"Ok","routes":[{"geometry":"$validPoly","distance":1600.5,"duration":145.2}]}"""
        )
        assertNotNull(okOsrm)
        assertEquals(1600.5, okOsrm!!.distanceMeters, 1e-6)
        assertEquals(145, okOsrm.durationSeconds)
        val okDec = RoutePayloadCodec.decodeRouteJson(
            """{"schemaVersion":1,"label":"Кемерово","destLat":55.365,"destLon":86.098,"polyline":"$validPoly","totalDistMeters":1600.5,"remainingDistMeters":800.0,"etaSeconds":145,"remainingEtaSeconds":72}""",
            sanLabel, satInt, satLong
        )
        assertNotNull(okDec)
        assertEquals("Кемерово", okDec!!.label)
    }

    @Test
    fun bug033_encodePolyline5_rejectsNonFiniteAndOutOfBoundsCoordinatesCleanly() {
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(Double.NaN, 86.0873, 55.36, 86.09)))
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.35, Double.POSITIVE_INFINITY, 55.36, 86.09)))
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(Double.NEGATIVE_INFINITY, 86.0873, 55.36, 86.09)))
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(91.0, 86.0873, 55.36, 86.09)))
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(-90.1, 86.0873, 55.36, 86.09)))
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.35, 180.5, 55.36, 86.09)))
        assertEquals("", RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.35, -181.0, 55.36, 86.09)))

        val valid = RoutePayloadCodec.encodePolyline5(doubleArrayOf(55.3549, 86.0873, 55.3650, 86.0980))
        assertTrue("Valid polyline must be non-empty", valid.isNotEmpty())
        assertTrue("All Polyline5 chars must be >= ASCII 63", valid.all { it.code >= 63 })
        val decoded = RouteGeometryMath.decodePolyline5(valid)
        assertEquals(4, decoded.size)
    }

    @Test
    fun sec005_perf008_featQw02_gradleContract_excludesMetadataReleaseServicesAndDebugOnlyJacocoAndDexGuard() {
        val gradleText = File(repoRoot(), "app/build.gradle.kts").readText(Charsets.UTF_8)
        assertTrue(
            "PERF-008: JacocoTaskExtension must only enable on testDebugUnitTest",
            gradleText.contains("""isEnabled = (it.name == "testDebugUnitTest")""")
        )
        assertTrue(
            "SEC-005/FEAT-QW-02: must strip unsigned AGP app-metadata.properties and dead META-INF/services in packageRelease.doLast with atomic Files.move",
            gradleText.contains("META-INF/com/android/build/gradle/app-metadata.properties") &&
                gradleText.contains("apksigner.jar") &&
                gradleText.contains("zipalign") &&
                gradleText.contains("Files.move")
        )
        assertTrue(
            "SEC-005: must strip dead R8-inlined META-INF/services/ strictly in packageRelease after confirming 0 ServiceLoader refs",
            gradleText.contains("packageRelease") && gradleText.contains("META-INF/services/")
        )
        assertTrue(
            "SEC-005: release DEX guard must verify 0 ServiceLoader references when META-INF/services/** excluded",
            gradleText.contains("FastServiceLoader") && gradleText.contains("ServiceLoader")
        )
        assertTrue(
            "FEAT-QW-02: must enforce 3,300,000 B Single-DEX headroom guard",
            gradleText.contains("3_300_000") || gradleText.contains("3300000")
        )
    }

    @Test
    fun sec010_verificationMetadata_enforcesStrictModeAnd100PercentSha256PinningZeroWildcardTrust() {
        val gradleProps = File(repoRoot(), "gradle.properties").readText(Charsets.UTF_8)
        assertTrue(
            "SEC-010: gradle.properties must enforce org.gradle.dependency.verification=strict so offline builds never silently degrade",
            gradleProps.lines().any { it.trim() == "org.gradle.dependency.verification=strict" }
        )
        val metaFile = File(repoRoot(), "gradle/verification-metadata.xml")
        assertTrue(metaFile.isFile)
        val xml = metaFile.readText(Charsets.UTF_8)
        assertTrue("verify-metadata must be true", xml.contains("<verify-metadata>true</verify-metadata>"))
        assertFalse("Must not use wildcard <trust> bypasses", xml.contains("<trust "))
        assertFalse("Must not ignore keys", xml.contains("<ignored-keys>"))
        val artifactCount = Regex("<artifact\\s+name=").findAll(xml).count()
        val sha256Count = Regex("<sha256\\s+value=\"[0-9a-f]{64}\"").findAll(xml).count()
        assertTrue("Must pin >= 300 artifacts with SHA-256 (found $artifactCount)", artifactCount >= 300)
        assertEquals("Every artifact must have a 64-hex SHA-256 checksum", artifactCount, sha256Count)
    }

    @Test
    fun proto011_manifestDeclaresAndroid14ForegroundLocationAndPostNotificationsKeepingTargetSdk28() {
        val manifest = File(repoRoot(), "app/src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(
            "PROTO-011: AndroidManifest must declare FOREGROUND_SERVICE_LOCATION",
            manifest.contains("android.permission.FOREGROUND_SERVICE_LOCATION")
        )
        assertTrue(
            "PROTO-011: AndroidManifest must declare POST_NOTIFICATIONS",
            manifest.contains("android.permission.POST_NOTIFICATIONS")
        )
        val gradle = File(repoRoot(), "app/build.gradle.kts").readText(Charsets.UTF_8)
        assertTrue("targetSdk must remain 28 for YT5760B", gradle.contains("targetSdk = 28"))
    }

    @Test
    fun ux009_uxQw05_healthDiagnosticsCopyAlignedAndZeroDevScriptLeak() {
        assertFalse(
            "UX-009: UNVALIDATED hint must use 'Обновить SD', not 'Пересканировать SD'",
            MbtilesDiagnosticCode.UNVALIDATED.hintRu.contains("Пересканировать SD")
        )
        assertTrue(MbtilesDiagnosticCode.UNVALIDATED.hintRu.contains("Обновить SD"))
        assertFalse(
            "UX-009: MISSING_FILE hint must use 'Обновить SD', not 'Пересканировать SD'",
            MbtilesDiagnosticCode.MISSING_FILE.hintRu.contains("Пересканировать SD")
        )
        assertTrue(MbtilesDiagnosticCode.MISSING_FILE.hintRu.contains("Обновить SD"))

        val items = SubsystemHealthDiagnostics.evaluate(
            HealthDiagnosticsInput(
                hasGpsFix = true,
                satellitesUsed = 8,
                hasLocationPermission = true,
                obdEnabled = false,
                obdConnected = false,
                obdPermissionDenied = false,
                mbtilesCode = MbtilesDiagnosticCode.OK,
                externalMbtilesTileCount = 0,
                notifListenerBound = false,
                isLowRamDevice = true,
                fmRadioAvailable = false,
                audioMuted = false,
                canLightActive = false,
                prefsHealthy = true,
                backupExists = true
            )
        )
        val media = items.first { it.id == "media" }
        assertEquals(HealthStatus.RESTRICTED, media.status)
        assertFalse(
            "UX-QW-05: must never leak internal script filename 02-install-and-smoke.ps1 in UI copy",
            (media.actionHintRu ?: "").contains("02-install-and-smoke.ps1")
        )
        assertTrue(
            "UX-QW-05: low_ram media hint must mention user-facing BT/AVRCP guidance",
            (media.actionHintRu ?: "").contains("BT/AVRCP")
        )
    }
}
