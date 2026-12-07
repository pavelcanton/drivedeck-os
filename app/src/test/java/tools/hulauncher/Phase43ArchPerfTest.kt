package tools.hulauncher

import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.MbtilesStorage
import tools.hulauncher.data.OsmTileBackoffGate
import tools.hulauncher.data.OsmTileHttpClient
import tools.hulauncher.service.TelemetryState
import java.io.File
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Phase 4.3A TDD contract tests for ARCH-001, PERF-002, and ARCH-006.
 */
class Phase43ArchPerfTest {

    private fun resolveMainSrcRoot(): File {
        val candidates = listOf(
            File("src/main/java/tools/hulauncher"),
            File("app/src/main/java/tools/hulauncher")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from cwd=${File("").absolutePath}")
    }

    private fun stripComments(lines: List<String>): List<String> {
        var inBlock = false
        return lines.map { raw ->
            val sb = StringBuilder(raw.length)
            var i = 0
            var inStr = false
            val n = raw.length
            while (i < n) {
                if (inBlock) {
                    if (i + 1 < n && raw[i] == '*' && raw[i + 1] == '/') {
                        inBlock = false
                        i += 2
                    } else {
                        i++
                    }
                    continue
                }
                if (inStr) {
                    val ch = raw[i]
                    if (ch == '\\' && i + 1 < n) {
                        sb.append(ch).append(raw[i + 1])
                        i += 2
                        continue
                    }
                    sb.append(ch)
                    if (ch == '"') inStr = false
                    i++
                    continue
                }
                if (raw[i] == '"') {
                    inStr = true
                    sb.append('"')
                    i++
                    continue
                }
                if (i + 1 < n && raw[i] == '/' && raw[i + 1] == '/') break
                if (i + 1 < n && raw[i] == '/' && raw[i + 1] == '*') {
                    inBlock = true
                    i += 2
                    continue
                }
                sb.append(raw[i])
                i++
            }
            sb.toString()
        }
    }

    private fun findKotlinMethod(cls: Class<*>, prefix: String, paramCount: Int): Method? =
        cls.declaredMethods.firstOrNull { m ->
            !m.isSynthetic &&
                (m.name == prefix || m.name.startsWith("$prefix\$")) &&
                m.parameterCount == paramCount
        }?.apply { isAccessible = true }

    private fun readProp(instance: Any, name: String): Any? {
        val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
        val m = instance.javaClass.methods.firstOrNull { it.name == getter && it.parameterCount == 0 }
        if (m != null) return m.invoke(instance)
        val f = instance.javaClass.getDeclaredField(name).apply { isAccessible = true }
        return f.get(instance)
    }

    // -------------------------------------------------------------------------
    // ARCH-001: NightHighwayClockLeaf collects LocalClockTickFlow without
    // gating on LocalDashboardActive, while main dashboard clocks keep gating.
    // -------------------------------------------------------------------------

    @Test
    fun arch001_nightHighwayClockDoesNotGateOnDashboardActiveWhileDashboardClocksPreserveGating() {
        val modelsKt = Class.forName("tools.hulauncher.ui.screens.DashboardModelsKt")
        val resolveActive = findKotlinMethod(modelsKt, "resolveClockTickCollectionActive", 2)
        assertNotNull(
            "DashboardModelsKt.resolveClockTickCollectionActive(gateOnDashboardActive, dashboardActive) must exist",
            resolveActive
        )

        // NightHighwayOverlay: gateOnDashboardActive=false MUST remain active even when dashboardActive=false
        assertEquals(true, resolveActive!!.invoke(null, false, false))
        assertEquals(true, resolveActive.invoke(null, false, true))

        // Main dashboard screens: gateOnDashboardActive=true MUST pause when dashboardActive=false
        assertEquals(false, resolveActive.invoke(null, true, false))
        assertEquals(true, resolveActive.invoke(null, true, true))

        val root = resolveMainSrcRoot()
        val dashSrc = stripComments(File(root, "ui/screens/DashboardModels.kt").readLines()).joinToString("\n")
        assertTrue(
            "rememberClockSnapshot must declare gateOnDashboardActive: Boolean = true",
            Regex("""fun\s+rememberClockSnapshot\([\s\S]{0,200}gateOnDashboardActive\s*:\s*Boolean\s*=\s*true""").containsMatchIn(dashSrc)
        )
        assertTrue(
            "collectClockTick must apply resolveClockTickCollectionActive(gateOnDashboardActive, LocalDashboardActive.current)",
            dashSrc.contains("resolveClockTickCollectionActive(gateOnDashboardActive, LocalDashboardActive.current)")
        )

        val nightOverlaySrc = stripComments(File(root, "ui/screens/NightHighwayOverlay.kt").readLines()).joinToString("\n")
        val clockLeafIdx = nightOverlaySrc.indexOf("fun NightHighwayClockLeaf(")
        assertTrue("NightHighwayClockLeaf must exist", clockLeafIdx >= 0)
        val nextComposableIdx = nightOverlaySrc.indexOf("@Composable", clockLeafIdx + 1)
        val clockLeafBody = nightOverlaySrc.substring(
            clockLeafIdx,
            if (nextComposableIdx > clockLeafIdx) nextComposableIdx else nightOverlaySrc.length
        )
        assertTrue(
            "NightHighwayClockLeaf must invoke rememberClockSnapshot(..., gateOnDashboardActive = false)",
            Regex("""rememberClockSnapshot\([^)]*gateOnDashboardActive\s*=\s*false""").containsMatchIn(clockLeafBody)
        )

        // Negative criteria: main dashboard skins MUST preserve dashboardActive gating on clocks when overlaid
        for (skinFile in listOf(
            "ui/screens/AmbientHorizonScreen.kt",
            "ui/screens/NightDriveScreen.kt",
            "ui/screens/TeyesCockpitScreen.kt"
        )) {
            val src = stripComments(File(root, skinFile).readLines()).joinToString("\n")
            assertTrue("$skinFile must call rememberClockSnapshot", src.contains("rememberClockSnapshot("))
            assertFalse(
                "$skinFile must preserve dashboardActive gating (must not pass gateOnDashboardActive = false)",
                Regex("""gateOnDashboardActive\s*=\s*false""").containsMatchIn(src)
            )
        }
    }

    // -------------------------------------------------------------------------
    // PERF-002: SavedPlacesOverlay separates Boolean hasValidFix slice,
    // quantizes display slice (~10m) for rows, and saves exact live GPS coords.
    // -------------------------------------------------------------------------

    @Test
    fun perf002_savedPlacesSeparatesBooleanFixQuantizesDisplayAndSavesExactCoords() {
        val overlayKt = Class.forName("tools.hulauncher.ui.screens.SavedPlacesOverlayKt")
        val toHasValidFix = findKotlinMethod(overlayKt, "toHasValidFixSlice", 1)
        val toDisplayFix = findKotlinMethod(overlayKt, "toPlacesDisplayFixSlice", 1)
        val resolveLiveSave = findKotlinMethod(overlayKt, "resolveLiveSaveCoords", 1)

        assertNotNull("SavedPlacesOverlayKt.toHasValidFixSlice must exist", toHasValidFix)
        assertNotNull("SavedPlacesOverlayKt.toPlacesDisplayFixSlice must exist", toDisplayFix)
        assertNotNull("SavedPlacesOverlayKt.resolveLiveSaveCoords must exist", resolveLiveSave)

        // 1. Boolean capture-bar slice reflects only fix validity
        assertEquals(false, toHasValidFix!!.invoke(null, TelemetryState(hasFix = false, lat = 55.354968, lon = 86.087314)))
        assertEquals(false, toHasValidFix.invoke(null, TelemetryState(hasFix = true, lat = 0.0, lon = 0.0)))
        assertEquals(false, toHasValidFix.invoke(null, TelemetryState(hasFix = true, lat = Double.NaN, lon = 86.087314)))
        assertEquals(false, toHasValidFix.invoke(null, TelemetryState(hasFix = true, lat = 89.5, lon = 86.087314)))
        assertEquals(true, toHasValidFix.invoke(null, TelemetryState(hasFix = true, lat = 55.354968, lon = 86.087314)))

        // 2. Quantized display slice suppresses sub-10m stationary GPS jitter (0 downstream emissions)
        val base = TelemetryState(hasFix = true, lat = 55.354968, lon = 86.087314)
        val jitterSamples = listOf(
            TelemetryState(hasFix = true, lat = 55.354969, lon = 86.087315),
            TelemetryState(hasFix = true, lat = 55.354966, lon = 86.087312),
            TelemetryState(hasFix = true, lat = 55.354975, lon = 86.087320),
            TelemetryState(hasFix = true, lat = 55.354960, lon = 86.087305)
        )
        val baseSlice = toDisplayFix!!.invoke(null, base)!!
        assertEquals(true, readProp(baseSlice, "hasFix"))
        for (sample in jitterSamples) {
            assertEquals(
                "Sub-10m parked jitter ($sample) must map to identical quantized PlacesDisplayFixSlice",
                baseSlice,
                toDisplayFix.invoke(null, sample)
            )
        }
        val movedFar = TelemetryState(hasFix = true, lat = 55.355300, lon = 86.087314)
        val movedSlice = toDisplayFix.invoke(null, movedFar)!!
        assertNotEquals("Movement > 20m must emit a new quantized display slice", baseSlice, movedSlice)

        // End-to-end StateFlow + distinctUntilChanged check: 5 parked ticks -> 1 initial emission, then 1 on move
        val emitted = runBlocking {
            withTimeout(5_000L) {
                val flow = MutableStateFlow(base)
                val collected = mutableListOf<Any>()
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    flow.map { toDisplayFix.invoke(null, it)!! }
                        .distinctUntilChanged()
                        .take(2)
                        .toList(collected)
                }
                for (sample in jitterSamples) {
                    flow.value = sample
                    yield()
                }
                flow.value = movedFar
                job.join()
                collected
            }
        }
        assertEquals(2, emitted.size)
        assertEquals(baseSlice, emitted[0])
        assertEquals(movedSlice, emitted[1])

        // No-fix / invalid coords collapse cleanly to (hasFix=false, 0.0, 0.0)
        val noFixA = toDisplayFix.invoke(null, TelemetryState(hasFix = false, lat = 55.1, lon = 86.1))!!
        val noFixB = toDisplayFix.invoke(null, TelemetryState(hasFix = false, lat = 55.9, lon = 86.9))!!
        assertEquals(false, readProp(noFixA, "hasFix"))
        assertEquals(noFixA, noFixB)

        // 3. Save Here preserves EXACT full-precision GPS coordinates (negative criteria!)
        val exactLat = 55.354968123456
        val exactLon = 86.087314987654
        val livePair = resolveLiveSave!!.invoke(null, TelemetryState(hasFix = true, lat = exactLat, lon = exactLon)) as? Pair<*, *>
        assertNotNull("Valid live fix must resolve exact coordinates", livePair)
        assertEquals(exactLat, livePair!!.first as Double, 0.0)
        assertEquals(exactLon, livePair.second as Double, 0.0)
        assertNull(resolveLiveSave.invoke(null, TelemetryState(hasFix = false, lat = exactLat, lon = exactLon)))
        assertNull(resolveLiveSave.invoke(null, TelemetryState(hasFix = true, lat = 0.0, lon = 0.0)))

        // 4. Static wiring check in SavedPlacesOverlay.kt: root collects Boolean only, list leaf isolates quantized slice
        val root = resolveMainSrcRoot()
        val src = stripComments(File(root, "ui/screens/SavedPlacesOverlay.kt").readLines()).joinToString("\n")
        val rootStart = src.indexOf("fun SavedPlacesOverlay(")
        val headerStart = src.indexOf("private fun SavedPlacesHeader(")
        assertTrue("SavedPlacesOverlay and SavedPlacesHeader must exist", rootStart >= 0 && headerStart > rootStart)
        val rootBody = src.substring(rootStart, headerStart)
        assertTrue("SavedPlacesOverlay root must collect toHasValidFixSlice", rootBody.contains("toHasValidFixSlice"))
        assertFalse(
            "SavedPlacesOverlay root must NOT collect display coordinates (prevents BasicTextField 1 Hz recomposition)",
            rootBody.contains("toPlacesDisplayFixSlice") || rootBody.contains("PlacesFixSlice")
        )
        assertTrue(
            "onSaveHere must read exact live coordinates at click time via readInitialState(telemetryFlow) + resolveLiveSaveCoords",
            rootBody.contains("readInitialState(telemetryFlow)") && rootBody.contains("resolveLiveSaveCoords")
        )
        assertTrue("SavedPlacesListLeaf must isolate quantized toPlacesDisplayFixSlice", src.contains("private fun SavedPlacesListLeaf("))
    }

    // -------------------------------------------------------------------------
    // ARCH-006: Break OsmTileHttpClient <-> OsmTileBackoffGate cycle,
    // remove unused excluding parameter on isNetworkConnected, and keep
    // MbtilesStorage.writeStampAtomically warning + zero orphan .tmp clean.
    // -------------------------------------------------------------------------

    @Test
    fun arch006_backoffGateBreaksCycleWithHttpClientRemovesUnusedExcludingAndLogsStampFailure() {
        val root = resolveMainSrcRoot()
        val httpSrc = stripComments(File(root, "data/OsmTileHttpClient.kt").readLines()).joinToString("\n")
        val gateIdx = httpSrc.indexOf("internal class OsmTileBackoffGate")
        assertTrue("OsmTileBackoffGate must exist in OsmTileHttpClient.kt", gateIdx >= 0)
        val gateBody = httpSrc.substring(gateIdx)
        assertFalse(
            "OsmTileBackoffGate must have ZERO references back to OsmTileHttpClient (cycle broken)",
            Regex("""\bOsmTileHttpClient\b""").containsMatchIn(gateBody)
        )

        // Constants and backoff math live directly on OsmTileBackoffGate
        assertEquals(30L, OsmTileBackoffGate::class.java.getDeclaredField("MIN_RATE_LIMIT_BACKOFF_SEC").apply { isAccessible = true }.getLong(null))
        assertEquals(300L, OsmTileBackoffGate::class.java.getDeclaredField("MAX_RATE_LIMIT_BACKOFF_SEC").apply { isAccessible = true }.getLong(null))
        assertEquals(15_000L, OsmTileBackoffGate::class.java.getDeclaredField("BASE_CLIENT_ERROR_BACKOFF_MS").apply { isAccessible = true }.getLong(null))
        assertEquals(60_000L, OsmTileBackoffGate::class.java.getDeclaredField("MAX_CLIENT_ERROR_BACKOFF_MS").apply { isAccessible = true }.getLong(null))

        val companionField = OsmTileBackoffGate::class.java.getDeclaredField("Companion").apply { isAccessible = true }
        val gateCompanion = companionField.get(null)!!
        val computeRate = findKotlinMethod(gateCompanion.javaClass, "computeRateLimitBackoffMs", 3)
        val computeClient = findKotlinMethod(gateCompanion.javaClass, "computeClientErrorBackoffMs", 1)
        assertNotNull("OsmTileBackoffGate.Companion.computeRateLimitBackoffMs(3) must exist", computeRate)
        assertNotNull("OsmTileBackoffGate.Companion.computeClientErrorBackoffMs(1) must exist", computeClient)

        val fixedNowMs = 1_796_544_000_000L
        val fmt = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
        val plus90s = fmt.format(Instant.ofEpochMilli(fixedNowMs + 90_000L))
        val pastDate = fmt.format(Instant.ofEpochMilli(fixedNowMs - 60_000L))

        // Exact exponential backoff & RFC 9110 Retry-After semantics
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L), (0..5).map {
            computeRate!!.invoke(gateCompanion, null, it, fixedNowMs) as Long
        })
        assertEquals(45_000L, computeRate!!.invoke(gateCompanion, " 45 ", 0, fixedNowMs))
        assertEquals(30_000L, computeRate.invoke(gateCompanion, "5", 3, fixedNowMs))
        assertEquals(300_000L, computeRate.invoke(gateCompanion, "999", 0, fixedNowMs))
        assertEquals(60_000L, computeRate.invoke(gateCompanion, "+60", 1, fixedNowMs))
        assertEquals(90_000L, computeRate.invoke(gateCompanion, plus90s, 0, fixedNowMs))
        assertEquals(30_000L, computeRate.invoke(gateCompanion, pastDate, 3, fixedNowMs))

        assertEquals(listOf(15_000L, 15_000L, 30_000L, 60_000L, 60_000L), listOf(-1, 0, 1, 2, 5).map {
            computeClient!!.invoke(gateCompanion, it) as Long
        })

        // Live gate state transitions preserve deadlines without shrinking
        val gate = OsmTileBackoffGate()
        assertEquals(90_000L, gate.recordRateLimit("90", nowMonoMs = 10_000L))
        assertTrue(gate.isBackedOff(99_999L))
        assertFalse(gate.isBackedOff(100_000L))
        assertEquals(15_000L, gate.recordClientError(nowMonoMs = 100_000L))
        assertEquals(30_000L, gate.recordClientError(nowMonoMs = 101_000L))
        assertEquals(60_000L, gate.recordClientError(nowMonoMs = 102_000L))
        assertTrue(gate.isBackedOff(161_999L))
        assertFalse(gate.isBackedOff(162_000L))

        // Unused `excluding` parameter removed from OsmTileHttpClient.isNetworkConnected()
        val isNetMethods = OsmTileHttpClient::class.java.declaredMethods.filter {
            !it.isSynthetic && it.name == "isNetworkConnected"
        }
        assertEquals("isNetworkConnected must have exactly one 0-arg overload", 1, isNetMethods.size)
        assertEquals("isNetworkConnected must not expose unused excluding parameter", 0, isNetMethods.single().parameterCount)

        // MbtilesStorage.writeStampAtomically logs warnings (no silent catch) and leaves zero orphan .tmp files
        val storageSrc = stripComments(File(root, "data/MbtilesStorage.kt").readLines()).joinToString("\n")
        val stampFnIdx = storageSrc.indexOf("private fun writeStampAtomically(")
        assertTrue("writeStampAtomically must exist in MbtilesStorage.kt", stampFnIdx >= 0)
        val stampFnEnd = storageSrc.indexOf("private fun cleanupObsoleteDbFiles(", stampFnIdx)
        val stampFnBody = storageSrc.substring(stampFnIdx, stampFnEnd)
        assertTrue("writeStampAtomically must log warnings on failure", stampFnBody.contains("DataNetSecurity.warn("))
        assertFalse("writeStampAtomically must not have an empty catch block", Regex("""catch\s*\([^)]*\)\s*\{\s*\}""").containsMatchIn(stampFnBody))

        val tmpDir = Files.createTempDirectory("arch006-stamp-fail").toFile()
        try {
            val blockingDir = File(tmpDir, "siberia_base_v3.stamp").apply { mkdirs() }
            File(blockingDir, "keep").writeText("occupied", StandardCharsets.UTF_8)
            val storage = MbtilesStorage(ContextWrapper(null))
            val writeStamp = MbtilesStorage::class.java.getDeclaredMethod("writeStampAtomically", File::class.java, String::class.java)
                .apply { isAccessible = true }
            val ok = writeStamp.invoke(storage, blockingDir, "v3:12345") as Boolean
            assertFalse("writeStampAtomically must return false when target is a directory", ok)
            val leftoverTmps = tmpDir.listFiles().orEmpty().filter { it.name.contains(".tmp") }
            assertTrue("writeStampAtomically must leave 0 orphan .tmp files (found: $leftoverTmps)", leftoverTmps.isEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
