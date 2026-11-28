package tools.hulauncher.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Automated static guardrail enforcing PowerVR GE8320 Zero-FBO, Deslop 6/6 (`<= 800` LOC,
 * `<= 15` files/dir, zero `StateFlow.value` in `@Composable` across owned UI files, zero
 * `Material3`, zero `Log.v|d|i`, zero `android.*` in `domain/`), and a11y/localization hygiene.
 */
class UiZeroFboAndDeslopGuardrailTest {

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
            var s = raw
            if (inBlock) {
                val endIdx = s.indexOf("*/")
                if (endIdx >= 0) {
                    s = s.substring(endIdx + 2)
                    inBlock = false
                } else {
                    return@map ""
                }
            }
            while (true) {
                val startIdx = s.indexOf("/*")
                if (startIdx < 0) break
                val endIdx = s.indexOf("*/", startIdx + 2)
                if (endIdx >= 0) {
                    s = s.removeRange(startIdx, endIdx + 2)
                } else {
                    s = s.substring(0, startIdx)
                    inBlock = true
                    break
                }
            }
            val lineComment = s.indexOf("//")
            if (lineComment >= 0) s.substring(0, lineComment) else s
        }
    }

    @Test
    fun zeroFboZeroMaterial3ZeroVerboseLogsAcrossAllUiAndRootFiles() {
        val root = resolveMainSrcRoot()
        val uiDir = File(root, "ui")
        val targetFiles = uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() +
            File(root, "LacettiRoot.kt")
        assertTrue("Expected >= 25 UI Kotlin files, found ${targetFiles.size}", targetFiles.size >= 25)

        val forbiddenPatterns = listOf(
            "\\.clip\\(" to "Compose .clip() triggers PowerVR FBO Scratch RenderTarget",
            "\\bclip\\s*=\\s*true\\b" to "graphicsLayer(clip = true) triggers PowerVR FBO",
            "\\.shadow\\(" to "Modifier.shadow() triggers PowerVR FBO",
            "\\bsaveLayer\\b" to "saveLayer triggers PowerVR FBO",
            "\\bRenderEffect\\b" to "RenderEffect triggers offscreen FBO",
            "\\bLAYER_TYPE_HARDWARE\\b" to "LAYER_TYPE_HARDWARE triggers PowerVR FBO",
            "CompositingStrategy\\.Offscreen" to "CompositingStrategy.Offscreen triggers PowerVR FBO",
            "material3|Material3" to "Material3 is forbidden in DriveDeck OS",
            "\\bLog\\.[vdi]\\(" to "Verbose/Debug/Info logs are forbidden in production UI"
        ).map { (regex, reason) -> Regex(regex) to reason }

        val violations = mutableListOf<String>()
        for (file in targetFiles) {
            val codeLines = stripComments(file.readLines())
            codeLines.forEachIndexed { idx, line ->
                for ((regex, reason) in forbiddenPatterns) {
                    if (regex.containsMatchIn(line)) {
                        violations.add("${file.name}:${idx + 1}: $reason -> ${line.trim()}")
                    }
                }
            }
        }
        assertTrue("Zero-FBO / Deslop violations:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun zeroStateFlowValueReadsInsideOwnedUiFiles() {
        val root = resolveMainSrcRoot()
        val ownedFiles = listOf(
            File(root, "LacettiRoot.kt")
        ) + File(root, "ui/theme").listFiles().orEmpty().filter { it.extension == "kt" } +
            File(root, "ui/components").listFiles().orEmpty().filter { it.extension == "kt" } +
            File(root, "ui/screens").listFiles().orEmpty().filter { it.extension == "kt" }

        val flowValueRegex = Regex(
            "\\b[a-zA-Z0-9_]*(Flow|state|apps|iconRevision|clockTickFlow|obd|telemetry|media|radio|weather|nav|status)\\??\\.value\\b"
        )
        val violations = mutableListOf<String>()
        for (file in ownedFiles) {
            val codeLines = stripComments(file.readLines())
            codeLines.forEachIndexed { idx, line ->
                if (file.name == "CommonChrome.kt" &&
                    (line.contains("fun <T> readInitialState(") || line.contains("fun <T, R> readInitialSlice("))
                ) {
                    return@forEachIndexed
                }
                if (flowValueRegex.containsMatchIn(line)) {
                    violations.add("${file.name}:${idx + 1}: direct StateFlow.value read -> ${line.trim()}")
                }
            }
        }
        assertTrue("Direct StateFlow.value reads found:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun deslopFileCountLocCapDomainPurityAndA11yHygiene() {
        val root = resolveMainSrcRoot()
        val allMainKt = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val locViolations = mutableListOf<String>()
        for (file in allMainKt) {
            val loc = file.readLines().size
            if (loc > 800) {
                locViolations.add("${file.name}: $loc LOC (> 800 ceiling)")
            }
        }
        assertTrue("LOC cap violations:\n${locViolations.joinToString("\n")}", locViolations.isEmpty())

        for (sub in listOf("ui/theme", "ui/components", "ui/screens", "ui/map")) {
            val dir = File(root, sub)
            val count = dir.listFiles().orEmpty().count { it.isFile && it.extension == "kt" }
            assertTrue("$sub has $count files (must be <= 15)", count <= 15)
        }

        // Pure domain/ boundary: 0 android.* imports
        val domainViolations = mutableListOf<String>()
        File(root, "domain").listFiles().orEmpty().filter { it.extension == "kt" }.forEach { file ->
            file.readLines().forEachIndexed { idx, line ->
                if (line.trimStart().startsWith("import android.")) {
                    domainViolations.add("${file.name}:${idx + 1}: ${line.trim()}")
                }
            }
        }
        assertTrue("domain/ android.* imports:\n${domainViolations.joinToString("\n")}", domainViolations.isEmpty())

        // shapeClickable must expose Role, contentDescription, and selected semantics
        val chromeSrc = File(root, "ui/components/CommonChrome.kt").readText()
        assertTrue("shapeClickable must support role: Role?", chromeSrc.contains("role: Role?"))
        assertTrue("shapeClickable must support contentDescription: String?", chromeSrc.contains("contentDescription: String?"))
        assertTrue("shapeClickable must support selected: Boolean?", chromeSrc.contains("selected: Boolean?"))

        // NAVBAR_SAFE_BOTTOM_DP = 52.dp must remain untouched
        val themeSrc = File(root, "ui/theme/LacettiTheme.kt").readText()
        assertTrue("NAVBAR_SAFE_BOTTOM_DP must stay 52.dp", themeSrc.contains("val NAVBAR_SAFE_BOTTOM_DP = 52.dp"))

        // Zero hardcoded English "Cover" contentDescription in UI
        val englishViolations = mutableListOf<String>()
        File(root, "ui").walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            file.readLines().forEachIndexed { idx, line ->
                if (line.contains("contentDescription = \"Cover\"")) {
                    englishViolations.add("${file.name}:${idx + 1}: hardcoded English 'Cover'")
                }
            }
        }
        assertTrue("English contentDescription found:\n${englishViolations.joinToString("\n")}", englishViolations.isEmpty())
    }
}
