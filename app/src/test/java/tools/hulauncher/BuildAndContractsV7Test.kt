package tools.hulauncher

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.service.LatestWinsSerialExecutor
import tools.hulauncher.service.PackageContextCache
import tools.hulauncher.service.TelemetryState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Crystal Clean v7 Phase 4.1a (C1a_BUILD_AND_NODE) contract tests covering:
 * SEC-010, SEC-011, SEC-020, SEC-021, TEST-001, TEST-002, ARCH-005, ARCH-006, UX-009, LEGAL-007.
 */
class BuildAndContractsV7Test {

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val PESTER_TREE_SHA256 = "4515142231686980ab9186964cff0cb4b2077ee1c26e07466a6e5eba052894cb"
        const val PSSA_TREE_SHA256 = "44297b9c7f363a27fc4ecb985ecfa79156f2db6d7e8b3b588824541ea1acf3c8"
        const val GRADLE_8143_SHA256 = "bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531"
    }

    private fun resolveRepoRoot(): File {
        val candidates = listOf(File("."), File(".."))
        return candidates.firstOrNull { File(it, "settings.gradle.kts").isFile && File(it, "app/build.gradle.kts").isFile }
            ?: error("Could not locate repository root from cwd=${File("").absolutePath}")
    }

    private fun parseXml(file: File) =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)

    private fun readPngDimensions(file: File): Pair<Int, Int> {
        val bytes = file.readBytes()
        assertTrue("PNG file too small: ${file.path}", bytes.size >= 24)
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (i in sig.indices) {
            assertEquals("Invalid PNG magic at byte $i in ${file.path}", sig[i], bytes[i])
        }
        val bb = ByteBuffer.wrap(bytes, 16, 8).order(ByteOrder.BIG_ENDIAN)
        return bb.int to bb.int
    }

    @Test
    fun sec010_and_test001_ciVerifiesFullPsModuleTreeNodeTestsMbtilesAndZeroSo() {
        val ciFile = File(resolveRepoRoot(), ".github/workflows/ci.yml")
        assertTrue("ci.yml must exist", ciFile.isFile)
        val ci = ciFile.readText(StandardCharsets.UTF_8)

        // SEC-010: Full executable module tree SHA-256 (.psd1, .psm1, .ps1, .ps1xml, .dll) for Pester 6.2.0 & PSScriptAnalyzer 1.25.0
        assertTrue("ci.yml must pin Pester 6.2.0 full tree SHA-256", ci.contains(PESTER_TREE_SHA256))
        assertTrue("ci.yml must pin PSScriptAnalyzer 1.25.0 full tree SHA-256", ci.contains(PSSA_TREE_SHA256))
        for (ext in listOf(".psd1", ".psm1", ".ps1", ".ps1xml", ".dll")) {
            assertTrue("ci.yml module tree check must include '$ext'", ci.contains(ext))
        }
        assertFalse(
            "ci.yml must NOT keep legacy .psd1-only Pester hash",
            ci.contains("ea8445218d46eeb69dd08827d38222f1d23c592966722ecfd0bdc419bf045543")
        )
        assertFalse(
            "ci.yml must NOT keep legacy .psd1-only PSScriptAnalyzer hash",
            ci.contains("2b219f688bcdd67101040f845e530b22907d39bbf49089b4b5b2afaba7996791")
        )

        // TEST-001: Pinned Node LTS setup, Node MBTiles test suites, shipped archive verify/doctor, and zero-.so check
        assertTrue(
            "ci.yml must pin actions/setup-node by full 40-char commit SHA",
            Regex("""uses:\s*actions/setup-node@[0-9a-f]{40}""").containsMatchIn(ci)
        )
        assertTrue(
            "ci.yml must configure Node 22 or 24 LTS",
            Regex("""node-version:\s*['"]?(22|24)['"]?""").containsMatchIn(ci)
        )
        assertTrue(
            "ci.yml must run both Node MBTiles test suites",
            ci.contains("node --test scripts/build_siberia_mbtiles.test.mjs scripts/build_siberia_mbtiles.v7.test.mjs")
        )
        assertTrue(
            "ci.yml must run --verify-only --allow-legacy-shipped on shipped siberia_base.mbtiles",
            ci.contains("node scripts/build_siberia_mbtiles.mjs --verify-only --allow-legacy-shipped --out app/src/main/assets/map/siberia_base.mbtiles")
        )
        assertTrue(
            "ci.yml must run --doctor --allow-legacy-shipped on shipped siberia_base.mbtiles",
            ci.contains("node scripts/build_siberia_mbtiles.mjs --doctor --allow-legacy-shipped --out app/src/main/assets/map/siberia_base.mbtiles")
        )
        assertTrue(
            "ci.yml must explicitly verify zero .so native libraries and R8 JNI stripping",
            ci.contains(".so") && ci.contains("PathIteratorPreApi34Impl")
        )
    }

    @Test
    fun sec011_gradleWrapper8143AndVerificationMetadataXmlPresent() {
        val root = resolveRepoRoot()
        val wrapperProps = File(root, "gradle/wrapper/gradle-wrapper.properties").readText(StandardCharsets.UTF_8)
        assertTrue(
            "gradle-wrapper.properties must upgrade to gradle-8.14.3-bin.zip",
            wrapperProps.contains("gradle-8.14.3-bin.zip")
        )
        assertTrue(
            "gradle-wrapper.properties must pin exact SHA-256 for gradle-8.14.3-bin.zip",
            wrapperProps.contains("distributionSha256Sum=$GRADLE_8143_SHA256")
        )

        val verFile = File(root, "gradle/verification-metadata.xml")
        assertTrue("gradle/verification-metadata.xml must exist", verFile.isFile)
        val doc = parseXml(verFile)
        assertEquals("verification-metadata", doc.documentElement.localName)
        val components = doc.getElementsByTagName("component")
        assertTrue(
            "verification-metadata.xml must contain verified component entries (found ${components.length})",
            components.length >= 20
        )
        val shaNodes = doc.getElementsByTagName("sha256")
        assertTrue(
            "verification-metadata.xml must contain sha256 checksums (found ${shaNodes.length})",
            shaNodes.length >= 20
        )
    }

    @Test
    fun sec020_orgJsonTestDependencyUpgradedPastCve202659171() {
        val buildGradle = File(resolveRepoRoot(), "app/build.gradle.kts").readText(StandardCharsets.UTF_8)
        assertFalse("Vulnerable org.json:json:20240303 must be removed", buildGradle.contains("org.json:json:20240303"))
        assertTrue(
            "app/build.gradle.kts must upgrade org.json:json to 20260814",
            buildGradle.contains("""testImplementation("org.json:json:20260814")""")
        )
    }

    @Test
    fun arch005_graphicsPathExcludedAndReleaseGateForbidsPathIteratorPreApi34Impl() {
        val root = resolveRepoRoot()
        val buildGradle = File(root, "app/build.gradle.kts").readText(StandardCharsets.UTF_8)
        val proguard = File(root, "app/proguard-rules.pro").readText(StandardCharsets.UTF_8)

        assertTrue(
            "app/build.gradle.kts must exclude unused androidx.graphics:graphics-path",
            buildGradle.contains("""exclude(group = "androidx.graphics", module = "graphics-path")""")
        )
        assertTrue(
            "app/proguard-rules.pro must suppress missing-class warning for excluded androidx.graphics.path",
            proguard.contains("-dontwarn androidx.graphics.path.**")
        )
        val verifyStart = buildGradle.indexOf("val verifyReleaseNoGraphicsPathJni by tasks.registering")
        assertTrue("verifyReleaseNoGraphicsPathJni task must exist", verifyStart >= 0)
        val verifyEnd = buildGradle.indexOf("tasks.matching", verifyStart)
        val verifyBody = buildGradle.substring(verifyStart, verifyEnd)
        assertFalse(
            "verifyReleaseNoGraphicsPathJni must NOT exempt PathIteratorPreApi34Impl as an unreachable stub",
            verifyBody.contains("isOnlyUnreachableStub")
        )
        assertTrue(
            "verifyReleaseNoGraphicsPathJni must explicitly scan DEX for PathIteratorPreApi34Impl",
            verifyBody.contains("PathIteratorPreApi34Impl") && verifyBody.contains("androidx.graphics.path")
        )

        // If release DEX has been built on disk, verify 0 orphaned graphics.path JNI references survive
        val dexDir = File(root, "app/build/intermediates/dex/release/minifyReleaseWithR8")
        if (dexDir.isDirectory) {
            val dexFiles = dexDir.walkTopDown().filter { it.isFile && it.extension == "dex" }.toList()
            for (dex in dexFiles) {
                val content = String(dex.readBytes(), StandardCharsets.ISO_8859_1)
                assertFalse("Release DEX ${dex.name} must NOT contain PathIteratorPreApi34Impl", content.contains("PathIteratorPreApi34Impl"))
                assertFalse("Release DEX ${dex.name} must NOT contain androidx/graphics/path", content.contains("androidx/graphics/path"))
                assertFalse("Release DEX ${dex.name} must NOT contain androidx.graphics.path", content.contains("androidx.graphics.path"))
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun test002_pureJvmJacocoIncludesCoversCoordinatorsStoresAndSiblingFacades() = runTest {
        val buildGradle = File(resolveRepoRoot(), "app/build.gradle.kts").readText(StandardCharsets.UTF_8)
        val start = buildGradle.indexOf("val pureJvmJacocoIncludes = listOf(")
        assertTrue("pureJvmJacocoIncludes must exist", start >= 0)
        val block = buildGradle.substring(start, buildGradle.indexOf(')', start))

        for (pattern in listOf(
            "tools/hulauncher/ColdBootAutoLaunchCoordinator*",
            "tools/hulauncher/CanLightEpochCoordinator*",
            "tools/hulauncher/WeatherRefreshPolicyGate*",
            "tools/hulauncher/ProcessAutoBrightnessRunner*",
            "tools/hulauncher/ObdPermissionPromptCoordinator*",
            "tools/hulauncher/ColdBootSyncGate*",
            "tools/hulauncher/DriveLockPolicy*",
            "tools/hulauncher/data/AtomicJsonFileStore*",
            "tools/hulauncher/data/TileMissGuard*",
            "tools/hulauncher/persistence/TripHistoryStore*",
            "tools/hulauncher/service/ObdLiveState*",
            "tools/hulauncher/service/TelemetryServiceLifecycle*",
            "tools/hulauncher/service/MediaPublishDedupeGate*",
            "tools/hulauncher/service/PackageContextCache*"
        )) {
            assertTrue("pureJvmJacocoIncludes missing '$pattern'", block.contains(pattern))
        }

        // Exercise pure-JVM coordinator branches cleanly so expanded JaCoCo check stays >=95.1% and >=80% per-class
        val cold = ColdBootAutoLaunchCoordinator()
        assertTrue(cold.isPending())
        assertEquals(QuickApp.YANDEX_MAPS, cold.peekTarget(AutoLaunchTarget.YANDEX_MAPS))
        assertEquals(QuickApp.YANDEX_MUSIC, cold.peekTarget(AutoLaunchTarget.YANDEX_MUSIC))
        assertEquals(QuickApp.ZLINK, cold.peekTarget(AutoLaunchTarget.ZLINK))
        assertNull(cold.peekTarget(AutoLaunchTarget.NONE))
        assertNull(cold.consumeIfReady(AutoLaunchTarget.YANDEX_MAPS, isForeground = false, hasBlockingUi = false))
        assertFalse(cold.isPending())
        assertNull(cold.peekTarget(AutoLaunchTarget.YANDEX_MAPS))
        val cold2 = ColdBootAutoLaunchCoordinator()
        assertNull(cold2.consumeIfReady(AutoLaunchTarget.ZLINK, isForeground = true, hasBlockingUi = true))
        val cold3 = ColdBootAutoLaunchCoordinator()
        assertEquals(QuickApp.ZLINK, cold3.consumeIfReady(AutoLaunchTarget.ZLINK, isForeground = true, hasBlockingUi = false))
        assertNull(cold3.consumeIfReady(AutoLaunchTarget.ZLINK, isForeground = true, hasBlockingUi = false))
        val cold4 = ColdBootAutoLaunchCoordinator()
        cold4.disarm()
        assertFalse(cold4.isPending())

        val applied = mutableListOf<Boolean?>()
        val canCoord = CanLightEpochCoordinator { applied.add(it) }
        val e0 = canCoord.currentEpoch()
        assertFalse(canCoord.applyLiveEvent(CanLightEvent.Ignore))
        assertFalse(canCoord.applyInitialReadIfCurrent(e0, CanLightEvent.Ignore))
        assertTrue(canCoord.applyInitialReadIfCurrent(e0, CanLightEvent.ReleaseOverride))
        assertTrue(canCoord.applyLiveEvent(CanLightEvent.SetNight(true)))
        assertFalse(canCoord.applyInitialReadIfCurrent(e0, CanLightEvent.SetNight(false)))
        assertTrue(canCoord.applyLiveEvent(CanLightEvent.ReleaseOverride))
        assertEquals(listOf(null, true, null), applied)

        val weatherGate = WeatherRefreshPolicyGate(coldBootReadyMonoMs = 1000L, triggerIntervalMs = 60_000L, triggerDisplacementM = 5_000.0)
        assertFalse(weatherGate.tryAcquireForLocationFix(55.35, 86.08, 999L))
        assertFalse(weatherGate.tryAcquireForLocationFix(Double.NaN, 86.08, 2000L))
        assertFalse(weatherGate.tryAcquireForLocationFix(55.35, Double.POSITIVE_INFINITY, 2000L))
        assertFalse(weatherGate.tryAcquireForExplicitRefresh(55.35, 86.08, 500L))
        assertTrue(weatherGate.tryAcquireForLocationFix(55.35, 86.08, 2000L))
        assertFalse(weatherGate.tryAcquireForLocationFix(55.35, 86.08, 3000L))
        assertTrue(weatherGate.tryAcquireForLocationFix(55.50, 86.08, 4000L)) // moved >5km
        assertTrue(weatherGate.tryAcquireForLocationFix(55.50, 86.08, 70_000L)) // interval elapsed
        assertTrue(weatherGate.tryAcquireForExplicitRefresh(55.35, 86.08, 75_000L))
        assertEquals(Triple(75_000L, 55.35, 86.08), weatherGate.lastTrackedSnapshot())

        val obdPrompt = ObdPermissionPromptCoordinator()
        assertFalse(obdPrompt.tryConsume(0))
        assertFalse(obdPrompt.tryConsume(-1))
        val t1 = obdPrompt.requestPrompt()
        assertTrue(obdPrompt.tryConsume(t1))
        assertFalse(obdPrompt.tryConsume(t1))
        val t2 = obdPrompt.requestPrompt()
        obdPrompt.markHandledUpToCurrent()
        assertFalse(obdPrompt.tryConsume(t2))
        obdPrompt.markHandledUpToCurrent() // idempotent when cur <= prev

        // Exercise ProcessAutoBrightnessRunner branches (disabled, invalid zone fallback, non-finite coords, canWrite=false, write=false/true, dedupe)
        var allowWrite = false
        var writeResult = false
        val writtenBrightness = mutableListOf<Int>()
        val runner = ProcessAutoBrightnessRunner(
            canWriteSettings = { allowWrite },
            writeSystemBrightness = { v -> writtenBrightness.add(v); writeResult }
        )
        val prefsFlow = MutableStateFlow(LauncherPrefs(autoBrightness = AutoBrightnessConfig(enabled = false)))
        val telemetryFlow = MutableStateFlow(TelemetryState(lat = Double.NaN, lon = Double.NaN, canHeadlightsOn = null))
        val clockFlow = MutableStateFlow(ClockTick(minuteEpoch = 29_000_000L, zoneId = "Invalid/Timezone"))
        val brightnessJob = runner.start(this, prefsFlow, telemetryFlow, clockFlow)
        advanceUntilIdle()
        assertTrue("Disabled autoBrightness must not write system brightness", writtenBrightness.isEmpty())

        prefsFlow.value = LauncherPrefs(
            themeOverride = ThemeOverrideMode.DAY,
            autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 80, nightPercent = 25)
        )
        advanceUntilIdle()
        assertTrue("canWriteSettings=false must skip writes", writtenBrightness.isEmpty())

        allowWrite = true
        writeResult = false
        clockFlow.value = ClockTick(minuteEpoch = 29_000_001L, zoneId = "Asia/Krasnoyarsk")
        advanceUntilIdle()
        assertEquals(1, writtenBrightness.size)

        writeResult = true
        clockFlow.value = ClockTick(minuteEpoch = 29_000_002L, zoneId = "Asia/Krasnoyarsk")
        advanceUntilIdle()
        assertEquals(2, writtenBrightness.size)

        // Duplicate sysVal is deduplicated once writeSystemBrightness returned true
        telemetryFlow.value = TelemetryState(lat = 55.35, lon = 86.08, canHeadlightsOn = false)
        advanceUntilIdle()
        assertEquals(2, writtenBrightness.size)

        prefsFlow.value = prefsFlow.value.copy(themeOverride = ThemeOverrideMode.NIGHT)
        advanceUntilIdle()
        assertEquals(3, writtenBrightness.size)
        runner.invalidateCache()
        brightnessJob.cancel()

        // Exercise PackageContextCache branches (hit, updateTime invalidation, null factory, LRU eviction, evict, clear)
        val pkgCache = PackageContextCache<String>(maxEntries = 2)
        assertEquals("v1", pkgCache.getOrCreate("a", 1L) { "v1" })
        assertEquals("v1", pkgCache.getOrCreate("a", 1L) { "unexpected" })
        assertEquals("v2", pkgCache.getOrCreate("a", 2L) { "v2" })
        assertNull(pkgCache.getOrCreate("nullPkg", 1L) { null })
        assertEquals("b1", pkgCache.getOrCreate("b", 1L) { "b1" })
        assertEquals("c1", pkgCache.getOrCreate("c", 1L) { "c1" })
        assertEquals(2, pkgCache.size())
        pkgCache.evict("b")
        assertEquals(1, pkgCache.size())
        pkgCache.clear()
        assertEquals(0, pkgCache.size())

        // Exercise LatestWinsSerialExecutor branches (unused shutdown, submitLatest after shutdown, burst supersede, reuse, clearPending)
        val unusedExec = LatestWinsSerialExecutor("TestUnused")
        unusedExec.shutdown()
        assertFalse(unusedExec.submitLatest { })

        val exec = LatestWinsSerialExecutor("TestBurst")
        try {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val ranFinal = CountDownLatch(1)
            val ranCount = AtomicInteger(0)
            assertTrue(exec.submitLatest {
                ranCount.incrementAndGet()
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
            })
            assertTrue(started.await(2, TimeUnit.SECONDS))
            // Burst while task 1 holds worker: middle tasks superseded by latest
            assertTrue(exec.submitLatest { ranCount.addAndGet(100) })
            assertTrue(exec.submitLatest {
                ranCount.incrementAndGet()
                ranFinal.countDown()
            })
            release.countDown()
            assertTrue(ranFinal.await(2, TimeUnit.SECONDS))
            assertEquals(2, ranCount.get())

            // Re-submit after idle (exercises existing executor reuse path)
            val secondDone = CountDownLatch(1)
            assertTrue(exec.submitLatest {
                ranCount.incrementAndGet()
                secondDone.countDown()
            })
            assertTrue(secondDone.await(2, TimeUnit.SECONDS))
            assertEquals(3, ranCount.get())
            exec.clearPending()
        } finally {
            exec.shutdown()
        }
        assertFalse(exec.submitLatest { })
    }

    @Test
    fun arch006_manifestDeclaresBluetoothAndLocationFeaturesRequiredFalse() {
        val manifestFile = File(resolveRepoRoot(), "app/src/main/AndroidManifest.xml")
        val doc = parseXml(manifestFile)
        val featureNodes = doc.getElementsByTagName("uses-feature")
        val features = mutableMapOf<String, String>()
        for (i in 0 until featureNodes.length) {
            val el = featureNodes.item(i) as Element
            val name = el.getAttributeNS(ANDROID_NS, "name")
            val req = el.getAttributeNS(ANDROID_NS, "required")
            features[name] = req
        }
        for (requiredFalse in listOf(
            "android.hardware.bluetooth",
            "android.hardware.bluetooth_le",
            "android.hardware.location",
            "android.hardware.location.gps"
        )) {
            assertEquals(
                "AndroidManifest.xml must declare <uses-feature android:name=\"$requiredFalse\" android:required=\"false\" />",
                "false",
                features[requiredFalse]
            )
        }
    }

    @Test
    fun ux009_adaptiveLauncherIconAndDensityFallbacksExist() {
        val root = resolveRepoRoot()
        val resDir = File(root, "app/src/main/res")

        // Manifest declares android:roundIcon
        val manifestDoc = parseXml(File(root, "app/src/main/AndroidManifest.xml"))
        val appEl = manifestDoc.getElementsByTagName("application").item(0) as Element
        assertEquals("@mipmap/ic_launcher", appEl.getAttributeNS(ANDROID_NS, "icon"))
        assertEquals("@mipmap/ic_launcher_round", appEl.getAttributeNS(ANDROID_NS, "roundIcon"))

        // Adaptive icon XMLs under mipmap-anydpi-v26
        for (name in listOf("ic_launcher.xml", "ic_launcher_round.xml")) {
            val f = File(resDir, "mipmap-anydpi-v26/$name")
            assertTrue("Missing adaptive icon XML: ${f.path}", f.isFile)
            val doc = parseXml(f)
            assertEquals("adaptive-icon", doc.documentElement.localName)
            val bg = doc.getElementsByTagName("background").item(0) as? Element
            val fg = doc.getElementsByTagName("foreground").item(0) as? Element
            assertNotNull("$name missing <background>", bg)
            assertNotNull("$name missing <foreground>", fg)
            assertEquals("@drawable/ic_launcher_background", bg!!.getAttributeNS(ANDROID_NS, "drawable"))
            assertEquals("@drawable/ic_launcher_foreground", fg!!.getAttributeNS(ANDROID_NS, "drawable"))
        }

        // Vector drawables on 108dp canvas
        for (name in listOf("ic_launcher_background.xml", "ic_launcher_foreground.xml")) {
            val f = File(resDir, "drawable/$name")
            assertTrue("Missing vector drawable: ${f.path}", f.isFile)
            val doc = parseXml(f)
            assertEquals("vector", doc.documentElement.localName)
            assertEquals("108dp", doc.documentElement.getAttributeNS(ANDROID_NS, "width"))
            assertEquals("108dp", doc.documentElement.getAttributeNS(ANDROID_NS, "height"))
            assertEquals("108", doc.documentElement.getAttributeNS(ANDROID_NS, "viewportWidth"))
            assertEquals("108", doc.documentElement.getAttributeNS(ANDROID_NS, "viewportHeight"))
        }

        // Fallback mipmap density PNGs
        val expectedSizes = mapOf(
            "mipmap-mdpi" to 48,
            "mipmap-hdpi" to 72,
            "mipmap-xhdpi" to 96,
            "mipmap-xxhdpi" to 144,
            "mipmap-xxxhdpi" to 192
        )
        for ((bucket, px) in expectedSizes) {
            for (iconFile in listOf("ic_launcher.png", "ic_launcher_round.png")) {
                val png = File(resDir, "$bucket/$iconFile")
                assertTrue("Missing fallback icon ${png.path}", png.isFile)
                val (w, h) = readPngDimensions(png)
                assertEquals("$bucket/$iconFile width", px, w)
                assertEquals("$bucket/$iconFile height", px, h)
            }
        }
    }

    @Test
    fun legal007_openSourceLicensesIncludesFixthemapBothRoutingHostsRateLimitAndNoFakeEmail() {
        val file = File(resolveRepoRoot(), "app/src/main/assets/legal/OPEN_SOURCE_LICENSES.txt")
        assertTrue("OPEN_SOURCE_LICENSES.txt must exist", file.isFile)
        val text = file.readText(StandardCharsets.UTF_8)

        assertTrue("Must include https://www.openstreetmap.org/fixthemap", text.contains("https://www.openstreetmap.org/fixthemap"))
        assertTrue("Must include https://opendatacommons.org/licenses/odbl/1-0/", text.contains("https://opendatacommons.org/licenses/odbl/1-0/"))
        assertTrue("Must include https://www.openstreetmap.org/copyright", text.contains("https://www.openstreetmap.org/copyright"))
        assertTrue("Must list FOSSGIS routing host", text.contains("https://routing.openstreetmap.de/routed-car/"))
        assertTrue("Must list OSRM demo routing host", text.contains("https://router.project-osrm.org/"))
        assertTrue("Must document 1 req/s rate limit", Regex("""1\s*req(?:uest)?\s*/\s*s""", RegexOption.IGNORE_CASE).containsMatchIn(text))
        assertTrue(
            "Must include non-production volunteer demo-server self-hosting caveat for downstream forks",
            Regex("""non-production|volunteer|demo""", RegexOption.IGNORE_CASE).containsMatchIn(text) &&
                Regex("""self-host""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        )
        assertFalse(
            "Must NOT fabricate any personal email address",
            Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""").containsMatchIn(text)
        )
    }

    @Test
    fun sec021_noHardcodedWindowsWorkstationPathsInTrackedMarkdownDocs() {
        val root = resolveRepoRoot()
        val drivePathRegex = Regex("""(?i)(?:^|[\s`"'(])([A-Z]:\\|[A-Z]:/(?:Users|AntigravityProjects)/)""")
        val violations = mutableListOf<String>()
        root.walkTopDown()
            .onEnter { dir -> dir.name != ".git" && dir.name != "build" && dir.name != ".gradle" }
            .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
            .forEach { md ->
                md.readLines(StandardCharsets.UTF_8).forEachIndexed { idx, line ->
                    if (drivePathRegex.containsMatchIn(line)) {
                        violations.add("${md.relativeTo(root).path}:${idx + 1}: ${line.trim()}")
                    }
                }
            }
        assertTrue("Hardcoded local Windows paths found in markdown docs:\n${violations.joinToString("\n")}", violations.isEmpty())
    }
}
