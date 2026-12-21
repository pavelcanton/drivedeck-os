package tools.hulauncher.automotive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Pre-RC QA lintRelease contract regression test:
 * - TelemetryService.seedBestCachedLocationOnWorker must catch SecurityException explicitly
 *   around getLastKnownLocation() so Android Lint MissingPermission passes with 0 errors.
 * - Tier2SheetHost HEALTH_DIAGNOSTICS async backup probe must use LaunchedEffect + mutableStateOf
 *   on Dispatchers.IO so Compose Lint ProduceStateDoesNotAssignValue passes with 0 errors.
 */
class PreRcLintContractV7Test {

    private fun locateRepoRoot(): File {
        val candidates = listOf(File("."), File(".."))
        return candidates.firstOrNull { File(it, "app/src/main/java").isDirectory }
            ?: error("Could not locate repo root from ${File(".").absolutePath}")
    }

    @Test
    fun preRcLint_telemetryGetLastKnownLocationCatchesSecurityExceptionExplicitly() {
        val src = File(locateRepoRoot(), "app/src/main/java/tools/hulauncher/service/TelemetryService.kt")
            .readText(StandardCharsets.UTF_8)
        val idx = src.indexOf("private fun seedBestCachedLocationOnWorker(")
        assertTrue(idx > 0)
        val fnBody = src.substring(idx, src.indexOf("private fun unregisterGnssCallbackSafe(", idx))
        assertFalse(
            "getLastKnownLocation must not hide SecurityException inside runCatching (triggers Android Lint MissingPermission)",
            fnBody.contains("runCatching { lm.getLastKnownLocation")
        )
        assertTrue(
            "seedBestCachedLocationOnWorker must explicitly catch SecurityException around getLastKnownLocation",
            fnBody.contains("catch (_: SecurityException)")
        )
    }

    @Test
    fun preRcLint_tier2SheetHostBackupProbeAvoidsProduceStateLintError() {
        val src = File(locateRepoRoot(), "app/src/main/java/tools/hulauncher/ui/sheets/Tier2SheetHost.kt")
            .readText(StandardCharsets.UTF_8)
        val start = src.indexOf("Tier2SheetKind.HEALTH_DIAGNOSTICS ->")
        val end = src.indexOf("Tier2SheetKind.AUDIO_AND_APPS ->", start)
        assertTrue(start > 0 && end > start)
        val branch = src.substring(start, end)
        assertFalse(
            "HEALTH_DIAGNOSTICS must avoid produceState(key1=...,key2=...,key3=...) triggering ProduceStateDoesNotAssignValue",
            branch.contains("produceState(")
        )
        assertTrue(
            "HEALTH_DIAGNOSTICS must probe backup asynchronously via LaunchedEffect + Dispatchers.IO",
            branch.contains("LaunchedEffect(") && branch.contains("Dispatchers.IO")
        )
    }
}
