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

    private fun resolveTestSrcRoot(): File {
        val candidates = listOf(
            File("src/test/java/tools/hulauncher"),
            File("app/src/test/java/tools/hulauncher")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate test source root from cwd=${File("").absolutePath}")
    }

    /**
     * String-literal-aware comment stripper so URLs (`"https://..."`) or string tokens never hide
     * violations later on the same line, while properly stripping `//` and `/* ... */` comments.
     */
    private fun stripComments(lines: List<String>, blankStringContents: Boolean = false): List<String> {
        var inBlock = false
        var inTripleQuote = false
        return lines.map { raw ->
            val sb = StringBuilder(raw.length)
            var i = 0
            var inString = false
            var inChar = false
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
                if (inTripleQuote) {
                    if (i + 2 < n && raw[i] == '"' && raw[i + 1] == '"' && raw[i + 2] == '"') {
                        inTripleQuote = false
                        sb.append("\"\"\"")
                        i += 3
                    } else {
                        if (!blankStringContents) sb.append(raw[i])
                        i++
                    }
                    continue
                }
                if (inString) {
                    val ch = raw[i]
                    if (ch == '\\' && i + 1 < n) {
                        if (!blankStringContents) {
                            sb.append(ch).append(raw[i + 1])
                        }
                        i += 2
                        continue
                    }
                    if (ch == '"') {
                        inString = false
                        sb.append(ch)
                    } else if (!blankStringContents) {
                        sb.append(ch)
                    }
                    i++
                    continue
                }
                if (inChar) {
                    val ch = raw[i]
                    if (ch == '\\' && i + 1 < n) {
                        if (!blankStringContents) {
                            sb.append(ch).append(raw[i + 1])
                        }
                        i += 2
                        continue
                    }
                    if (ch == '\'') {
                        inChar = false
                        sb.append(ch)
                    } else if (!blankStringContents) {
                        sb.append(ch)
                    }
                    i++
                    continue
                }
                if (i + 2 < n && raw[i] == '"' && raw[i + 1] == '"' && raw[i + 2] == '"') {
                    inTripleQuote = true
                    sb.append("\"\"\"")
                    i += 3
                    continue
                }
                if (raw[i] == '"') {
                    inString = true
                    sb.append('"')
                    i++
                    continue
                }
                if (raw[i] == '\'') {
                    inChar = true
                    sb.append('\'')
                    i++
                    continue
                }
                if (i + 1 < n && raw[i] == '/' && raw[i + 1] == '/') {
                    break
                }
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
            "\\bsaveLayerAlpha\\b" to "saveLayerAlpha triggers PowerVR FBO",
            "\\bRenderEffect\\b" to "RenderEffect triggers offscreen FBO",
            "\\.blur\\(" to "Modifier.blur() triggers offscreen FBO",
            "\\bLAYER_TYPE_HARDWARE\\b" to "LAYER_TYPE_HARDWARE triggers PowerVR FBO",
            "CompositingStrategy\\.Offscreen" to "CompositingStrategy.Offscreen triggers PowerVR FBO",
            "\\brememberInfiniteTransition\\b" to "rememberInfiniteTransition causes 60 FPS GPU burn on PowerVR",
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
    fun zeroDrawPhaseAllocationsZeroRawWeatherEmojiAndNoDuplicateWidgetsCta() {
        val root = resolveMainSrcRoot()
        val uiDir = File(root, "ui")
        val targetFiles = uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() +
            File(root, "LacettiRoot.kt")

        // 1) Zero Brush./Path(/Stroke( allocations inside onDrawBehind { ... } blocks
        val allocRegex = Regex("\\bBrush\\.|\\bPath\\(|\\bStroke\\(")
        val drawBehindStart = Regex("\\bonDrawBehind\\s*\\{")
        val allocViolations = mutableListOf<String>()
        for (file in targetFiles) {
            val codeLines = stripComments(file.readLines(), blankStringContents = true)
            var inDrawBehind = false
            var braceDepth = 0
            codeLines.forEachIndexed { idx, line ->
                if (!inDrawBehind) {
                    val m = drawBehindStart.find(line)
                    if (m != null) {
                        inDrawBehind = true
                        val tail = line.substring(m.range.first)
                        braceDepth = 0
                        for (ch in tail) {
                            if (ch == '{') braceDepth++ else if (ch == '}') braceDepth--
                        }
                        if (allocRegex.containsMatchIn(tail)) {
                            allocViolations.add("${file.name}:${idx + 1}: draw-phase alloc -> ${line.trim()}")
                        }
                        if (braceDepth <= 0) inDrawBehind = false
                    }
                } else {
                    if (allocRegex.containsMatchIn(line)) {
                        allocViolations.add("${file.name}:${idx + 1}: draw-phase alloc -> ${line.trim()}")
                    }
                    for (ch in line) {
                        if (ch == '{') braceDepth++ else if (ch == '}') braceDepth--
                    }
                    if (braceDepth <= 0) inDrawBehind = false
                }
            }
        }
        assertTrue("Draw-phase allocations found:\n${allocViolations.joinToString("\n")}", allocViolations.isEmpty())

        // 2) Zero raw weather.iconSymbol rendering in TelemetryAndUtilityWidgets.kt
        val teleWidgetLines = stripComments(File(root, "ui/components/TelemetryAndUtilityWidgets.kt").readLines())
        val rawEmojiHits = teleWidgetLines.filter { it.contains("weather.iconSymbol") }
        assertTrue("Raw weather.iconSymbol rendering must not exist in TelemetryAndUtilityWidgets.kt", rawEmojiHits.isEmpty())

        // 3) Zero duplicate "Виджеты" CTA across AmbientHorizonScreen header and BottomAutomotiveDock
        val ambientSrc = stripComments(File(root, "ui/screens/AmbientHorizonScreen.kt").readLines()).joinToString("\n")
        val dashSrc = stripComments(File(root, "ui/screens/DashboardModels.kt").readLines()).joinToString("\n")
        val dockIdx = dashSrc.indexOf("fun BottomAutomotiveDock(")
        assertTrue("BottomAutomotiveDock must exist in DashboardModels.kt", dockIdx >= 0)
        val dockSection = dashSrc.substring(dockIdx)
        assertTrue("AmbientHorizonScreen top-right chip owns 'Виджеты'", ambientSrc.contains("\"Виджеты\""))
        assertTrue(
            "BottomAutomotiveDock must not duplicate AmbientHorizonScreen's 'Виджеты' label",
            !dockSection.contains("\"Виджеты\"")
        )
        assertTrue("BottomAutomotiveDock edit toggle must use 'Правка'", dockSection.contains("\"Правка\""))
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

        // Test directories ceiling: <= 15 files/dir and < 2,000 LOC per file for owned test/ui & test/integration
        val testRoot = resolveTestSrcRoot()
        for (sub in listOf("ui", "integration")) {
            val dir = File(testRoot, sub)
            val ktFiles = dir.listFiles().orEmpty().filter { it.isFile && it.extension == "kt" }
            assertTrue("test/$sub has ${ktFiles.size} files (must be <= 15)", ktFiles.size <= 15)
            for (file in ktFiles) {
                val loc = file.readLines().size
                assertTrue("test/$sub/${file.name} has $loc LOC (must be < 2000)", loc < 2_000)
            }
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
