package tools.hulauncher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
            "\\.alpha\\(" to "Modifier.alpha() triggers PowerVR offscreen FBO layer",
            "\\bshadowElevation\\s*=" to "graphicsLayer(shadowElevation=...) triggers PowerVR FBO",
            "\\brenderEffect\\s*=" to "graphicsLayer(renderEffect=...) triggers PowerVR FBO",
            "\\bsaveLayer\\b" to "saveLayer triggers PowerVR FBO",
            "\\bsaveLayerAlpha\\b" to "saveLayerAlpha triggers PowerVR FBO",
            "\\bRenderEffect\\b" to "RenderEffect triggers offscreen FBO",
            "\\.blur\\(" to "Modifier.blur() triggers offscreen FBO",
            "\\bLAYER_TYPE_HARDWARE\\b" to "LAYER_TYPE_HARDWARE triggers PowerVR FBO",
            "\\bLAYER_TYPE_SOFTWARE\\b" to "LAYER_TYPE_SOFTWARE triggers CPU bitmap FBO",
            "\\bPorterDuffXfermode\\b" to "PorterDuffXfermode forces offscreen FBO compositing",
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

        // 1) Zero Brush./Path(/Stroke( or cos(/sin( allocations/trig inside onDrawBehind { ... } blocks
        val allocRegex = Regex("\\bBrush\\.|\\bPath\\(|\\bStroke\\(|\\bcos\\(|\\bsin\\(")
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

        // 3) v3.0.4 Cockpit UX contract: 6-btn 13.5sp dock, NightDrive + Ambient Drive-Lock chips,
        //    zero raw coffee/glyph emojis in banners/pickers, >= overspeed copy, and SafetyCoPilot wiring
        val ambientSrc = stripComments(File(root, "ui/screens/AmbientHorizonScreen.kt").readLines()).joinToString("\n")
        val nightSrc = stripComments(File(root, "ui/screens/NightDriveScreen.kt").readLines()).joinToString("\n")
        val teyesSrc = stripComments(File(root, "ui/screens/TeyesCockpitScreen.kt").readLines()).joinToString("\n")
        val dashSrc = stripComments(File(root, "ui/screens/DashboardModels.kt").readLines()).joinToString("\n")
        val dockIdx = dashSrc.indexOf("fun BottomAutomotiveDock(")
        assertTrue("BottomAutomotiveDock must exist in DashboardModels.kt", dockIdx >= 0)
        val dockSection = dashSrc.substring(dockIdx)
        assertTrue("AmbientHorizonScreen must have 'Виджеты' chip gated by Drive-Lock", ambientSrc.contains("\"Виджеты\"") && ambientSrc.contains("rememberDriveLockActive"))
        assertTrue("NightDriveScreen must have 'Виджеты' chip gated by Drive-Lock", nightSrc.contains("\"Виджеты\"") && nightSrc.contains("rememberDriveLockActive"))
        assertTrue("TeyesCockpitScreen must swap rail tile via rememberDriveLockActive", teyesSrc.contains("resolveTeyesRailEditSlot") && teyesSrc.contains("rememberDriveLockActive"))
        assertTrue("BottomAutomotiveDock must use 13.5.sp typography", dockSection.contains("13.5.sp"))
        assertTrue("BottomAutomotiveDock must delegate to resolveBottomDockItems", dockSection.contains("resolveBottomDockItems"))
        assertTrue("BottomAutomotiveDock must not carry duplicate BT Audio button", !dashSrc.substring(dashSrc.indexOf("fun resolveBottomDockItems(")).contains("\"BT Audio\""))

        val bannerSrc = stripComments(File(root, "ui/components/EngineAlertBanner.kt").readLines()).joinToString("\n")
        assertTrue("EngineAlertBanner must not contain raw coffee emoji", !bannerSrc.contains("\u2615"))
        assertTrue("EngineAlertBanner must use CockpitIcon.COFFEE_CUP", bannerSrc.contains("CockpitIcon.COFFEE_CUP"))
        for (forbiddenGuard in listOf("EngineWarmupTracker(", "EmergencyAudioGuard(", "OverspeedAudioGuard(", "FatigueRestTracker(")) {
            assertTrue("EngineAlertBanner must not instantiate local $forbiddenGuard", !bannerSrc.contains(forbiddenGuard))
        }
        val leafStart = bannerSrc.indexOf("fun EngineAlertBannerLeaf(")
        val nextFn = bannerSrc.indexOf("@Composable", leafStart + 1)
        val leafLines = bannerSrc.substring(leafStart, if (nextFn > leafStart) nextFn else bannerSrc.length).lines().size
        assertTrue("EngineAlertBannerLeaf must stay < 180L (was $leafLines)", leafLines < 180)

        val pinPickerSrc = stripComments(File(root, "ui/screens/PinAppPickerOverlay.kt").readLines()).joinToString("\n")
        assertTrue("PinAppPickerOverlay must replace raw check/close/star glyphs with vector icons", !pinPickerSrc.contains("✓") && !pinPickerSrc.contains("✕") && !pinPickerSrc.contains("★"))

        val safetyCardSrc = stripComments(File(root, "ui/screens/CustomizerSafetyCard.kt").readLines()).joinToString("\n")
        assertTrue("CustomizerSafetyCard must show >= overspeed copy", safetyCardSrc.contains("при ≥"))
        assertTrue("CustomizerSafetyCard must not show inverted badgeRu overspeed copy", !safetyCardSrc.contains("при \${speedLimitPreset.badgeRu}") && !safetyCardSrc.contains("при ≤"))
        assertTrue("CustomizerSafetyCard must bind hideEditControlsWhileDriving toggle", safetyCardSrc.contains("hideEditControlsWhileDriving"))

        // 4) >=44dp compact hit-boxes, SavedPlacesOverlay IME/decorationBox, and Map ★ long-press Home
        for (rel in listOf(
            "ui/components/MediaAndRadioCards.kt",
            "ui/components/RadioCardWidget.kt",
            "ui/components/TripComputerWidget.kt",
            "ui/components/TripComputerBodies.kt",
            "ui/components/ObdGaugesWidget.kt",
            "ui/components/UtilityWidgets.kt",
            "ui/components/EditableWidgetFrame.kt",
            "ui/map/MapOverlayControls.kt"
        )) {
            val src = stripComments(File(root, rel).readLines()).joinToString("\n")
            assertTrue("$rel must use CompactTouchHitbox for >=44dp compact targets", src.contains("CompactTouchHitbox"))
        }
        val drawerSrc = stripComments(File(root, "ui/screens/AppDrawerOverlay.kt").readLines()).joinToString("\n")
        assertTrue("AppDrawerOverlay page dots must enforce >=44dp width", drawerSrc.contains("COMPACT_TOUCH_MIN_DP"))
        val savedPlacesSrc = stripComments(File(root, "ui/screens/SavedPlacesOverlay.kt").readLines()).joinToString("\n")
        assertTrue("SavedPlacesOverlay must use decorationBox", savedPlacesSrc.contains("decorationBox"))
        assertTrue("SavedPlacesOverlay must clearFocus + hide keyboard on dispose", savedPlacesSrc.contains("DisposableEffect") && savedPlacesSrc.contains("keyboardController?.hide()"))
        assertTrue("SavedPlacesOverlay must pad list end=6.dp for scrollbar", savedPlacesSrc.contains("padding(end = 6.dp)"))
        val mapCtrlSrc = stripComments(File(root, "ui/map/MapOverlayControls.kt").readLines()).joinToString("\n")
        assertTrue("MapOverlayControls must wire onRouteToHomePlace long-press", mapCtrlSrc.contains("onRouteToHomePlace"))
        assertTrue("MapOverlayControls must align bottom margin to 10.dp", mapCtrlSrc.contains("bottom = 10.dp"))
    }

    @Test
    fun zeroStateFlowValueReadsInsideOwnedUiFiles() {
        val root = resolveMainSrcRoot()
        val ownedFiles = listOf(
            File(root, "LacettiRoot.kt"),
            File(root, "LacettiRootOverlays.kt")
        ) + File(root, "ui/theme").listFiles().orEmpty().filter { it.extension == "kt" } +
            File(root, "ui/components").listFiles().orEmpty().filter { it.extension == "kt" } +
            File(root, "ui/screens").listFiles().orEmpty().filter { it.extension == "kt" } +
            File(root, "ui/sheets").listFiles().orEmpty().filter { it.extension == "kt" }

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

        for (sub in listOf("ui/theme", "ui/components", "ui/screens", "ui/sheets", "ui/map")) {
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

        // CommonChrome.kt must expose <= 7 public top-level functions (Deslop hygiene)
        val chromeLines = stripComments(File(root, "ui/components/CommonChrome.kt").readLines(), blankStringContents = true)
        var depth = 0
        var publicTopLevelFns = 0
        val pubFunRegex = Regex("^fun\\s+")
        for (line in chromeLines) {
            val trimmed = line.trim()
            if (depth == 0 && pubFunRegex.containsMatchIn(trimmed)) {
                publicTopLevelFns++
            }
            for (ch in line) {
                if (ch == '{') depth++ else if (ch == '}') depth--
            }
        }
        assertTrue("CommonChrome.kt has $publicTopLevelFns public top-level functions (must be <= 7)", publicTopLevelFns <= 7)

        // Zero raw target emoji "🎯" anywhere in ui/
        val targetEmojiViolations = mutableListOf<String>()
        File(root, "ui").walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            stripComments(file.readLines()).forEachIndexed { idx, line ->
                if (line.contains("\uD83C\uDFAF")) {
                    targetEmojiViolations.add("${file.name}:${idx + 1}: raw target emoji")
                }
            }
        }
        assertTrue("Raw target emoji found:\n${targetEmojiViolations.joinToString("\n")}", targetEmojiViolations.isEmpty())
        assertFalse(
            "CustomizerSafetyCard.kt must not render raw gear glyph U+2699 under EmojiSupportMatch.None",
            stripComments(File(root, "ui/screens/CustomizerSafetyCard.kt").readLines()).any { it.contains('\u2699') }
        )

        // Zero cos(/sin( trig calls inside drawCockpitIcon in CockpitIcons.kt
        val iconsSrc = stripComments(File(root, "ui/components/CockpitIcons.kt").readLines(), blankStringContents = true).joinToString("\n")
        val drawIconIdx = iconsSrc.indexOf("fun DrawScope.drawCockpitIcon(")
        assertTrue("drawCockpitIcon must exist in CockpitIcons.kt", drawIconIdx >= 0)
        val drawIconBody = iconsSrc.substring(drawIconIdx)
        val trigRegex = Regex("\\b(cos|sin)\\(")
        assertTrue("CockpitIcons drawCockpitIcon must not call cos()/sin() at draw time", !trigRegex.containsMatchIn(drawIconBody))
    }

    @Test
    fun extendedDrawAllocMapFlowClickableA11yAndCockpitIconExhaustivenessGuardrails() {
        val root = resolveMainSrcRoot()
        val uiDir = File(root, "ui")
        val allUiFiles = uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() +
            File(root, "LacettiRoot.kt")

        // 1. Extended draw-phase allocation scan across onDrawBehind, onDrawWithContent, drawBehind,
        //    drawWithContent, Canvas(...) lambdas, MapRouteOverlayRenderer.draw(...), and MapCanvasEngine.kt draw helpers
        val extAllocRegex = Regex(
            "\\bBrush\\.|\\bPath\\(|\\bStroke\\(|\\bcos\\(|\\bsin\\(|\\bPaint\\(|\\bRectF\\(|\\bRect\\(|" +
                "\\bMatrix\\(|\\bLinearGradient\\(|\\bRadialGradient\\(|\\bFloatArray\\(|\\bIntArray\\(|" +
                "\\bDoubleArray\\(|\\bBitmap\\.createBitmap\\("
        )
        val drawBlockStart = Regex("\\b(onDrawBehind|onDrawWithContent|drawBehind|drawWithContent)\\s*\\{")
        val canvasCallStart = Regex("\\bCanvas\\s*\\(")
        val mapCanvasDrawFn = Regex("\\bfun\\s+(?:draw[A-Z]|prepareClipPath|applyCameraAndCull)\\w*\\s*\\(")
        val allocViolations = mutableListOf<String>()

        for (file in allUiFiles) {
            val codeLines = stripComments(file.readLines(), blankStringContents = true)
            var inDraw = false
            var awaitingCanvasBrace = false
            var parenDepth = 0
            var braceDepth = 0
            codeLines.forEachIndexed { idx, line ->
                if (!inDraw) {
                    val m = drawBlockStart.find(line)
                    val isDrawHelperFn = (file.name == "MapRouteOverlayRenderer.kt" &&
                        Regex("\\bfun\\s+draw\\s*\\(").containsMatchIn(line)) ||
                        (file.name == "MapCanvasEngine.kt" && mapCanvasDrawFn.containsMatchIn(line))
                    if (m != null) {
                        inDraw = true
                        val tail = line.substring(m.range.first)
                        braceDepth = tail.count { it == '{' } - tail.count { it == '}' }
                        if (extAllocRegex.containsMatchIn(tail)) {
                            allocViolations.add("${file.name}:${idx + 1}: ext draw-alloc -> ${line.trim()}")
                        }
                        if (braceDepth <= 0) inDraw = false
                    } else if (isDrawHelperFn || awaitingCanvasBrace || canvasCallStart.containsMatchIn(line)) {
                        if (!awaitingCanvasBrace) {
                            val startPos = if (isDrawHelperFn) line.indexOf("fun ") else canvasCallStart.find(line)!!.range.first
                            val tail = line.substring(startPos)
                            parenDepth = tail.count { it == '(' } - tail.count { it == ')' }
                            val bracePos = if (parenDepth <= 0) tail.indexOf('{') else -1
                            if (bracePos >= 0) {
                                val afterBrace = tail.substring(bracePos)
                                inDraw = true
                                braceDepth = afterBrace.count { it == '{' } - afterBrace.count { it == '}' }
                                if (extAllocRegex.containsMatchIn(afterBrace)) {
                                    allocViolations.add("${file.name}:${idx + 1}: canvas/draw alloc -> ${line.trim()}")
                                }
                                if (braceDepth <= 0) inDraw = false
                            } else {
                                awaitingCanvasBrace = true
                            }
                        } else {
                            parenDepth += line.count { it == '(' } - line.count { it == ')' }
                            if (parenDepth <= 0) {
                                val bracePos = line.indexOf('{')
                                if (bracePos >= 0) {
                                    awaitingCanvasBrace = false
                                    val afterBrace = line.substring(bracePos)
                                    inDraw = true
                                    braceDepth = afterBrace.count { it == '{' } - afterBrace.count { it == '}' }
                                    if (extAllocRegex.containsMatchIn(afterBrace)) {
                                        allocViolations.add("${file.name}:${idx + 1}: canvas/draw alloc -> ${line.trim()}")
                                    }
                                    if (braceDepth <= 0) inDraw = false
                                }
                            }
                        }
                    }
                } else {
                    if (extAllocRegex.containsMatchIn(line)) {
                        val isCachedHorizonShader = file.name == "MapCanvasEngine.kt" &&
                            line.contains("horizonPaint.shader = LinearGradient(") &&
                            idx >= 3 &&
                            codeLines.subList(idx - 3, idx).any { it.contains("horizonCache[") }
                        if (!isCachedHorizonShader) {
                            allocViolations.add("${file.name}:${idx + 1}: ext draw-alloc -> ${line.trim()}")
                        }
                    }
                    braceDepth += line.count { it == '{' } - line.count { it == '}' }
                    if (braceDepth <= 0) inDraw = false
                }
            }
        }
        assertTrue("Extended draw-phase allocations found:\n${allocViolations.joinToString("\n")}", allocViolations.isEmpty())

        // 2. ui/map/*.kt strict *Flow?.value ban (preserving Compose State .value draw reads)
        val mapFlowValueRegex = Regex("\\b[a-zA-Z0-9_]+Flow\\??\\.value\\b")
        val mapFlowViolations = mutableListOf<String>()
        File(root, "ui/map").listFiles().orEmpty().filter { it.extension == "kt" }.forEach { file ->
            stripComments(file.readLines()).forEachIndexed { idx, line ->
                if (mapFlowValueRegex.containsMatchIn(line)) {
                    mapFlowViolations.add("${file.name}:${idx + 1}: StateFlow.value in ui/map -> ${line.trim()}")
                }
            }
        }
        assertTrue("Direct *Flow.value reads in ui/map/:\n${mapFlowViolations.joinToString("\n")}", mapFlowViolations.isEmpty())

        // 3. Raw .clickable( / .combinedClickable( outside CommonChrome.kt MUST explicitly pass indication = null
        val rawClickableViolations = mutableListOf<String>()
        val rawClickableRegex = Regex("\\.(?:combined)?[Cc]lickable\\s*\\(")
        for (file in allUiFiles) {
            if (file.name == "CommonChrome.kt") continue
            val lines = stripComments(file.readLines())
            lines.forEachIndexed { idx, line ->
                if (rawClickableRegex.containsMatchIn(line)) {
                    val window = lines.subList(idx, minOf(lines.size, idx + 7)).joinToString(" ")
                    if (!Regex("\\bindication\\s*=\\s*null\\b").containsMatchIn(window)) {
                        rawClickableViolations.add("${file.name}:${idx + 1}: raw .clickable() without indication = null -> ${line.trim()}")
                    }
                }
            }
        }
        assertTrue("Raw .clickable() violations:\n${rawClickableViolations.joinToString("\n")}", rawClickableViolations.isEmpty())

        // 4. Zero hardcoded English contentDescription labels in ui/
        val englishCdRegex = Regex("contentDescription\\s*=\\s*\"(Back|Close|Play|Next|Previous|Settings|Cover)\"")
        val englishCdViolations = mutableListOf<String>()
        for (file in allUiFiles) {
            stripComments(file.readLines()).forEachIndexed { idx, line ->
                if (englishCdRegex.containsMatchIn(line)) {
                    englishCdViolations.add("${file.name}:${idx + 1}: English contentDescription -> ${line.trim()}")
                }
            }
        }
        assertTrue("English contentDescriptions found:\n${englishCdViolations.joinToString("\n")}", englishCdViolations.isEmpty())

        // 5. Every CockpitIcon enum entry must be handled explicitly in drawCockpitIcon
        val iconsSrc = stripComments(File(root, "ui/components/CockpitIcons.kt").readLines(), blankStringContents = true).joinToString("\n")
        val drawBody = iconsSrc.substring(iconsSrc.indexOf("fun DrawScope.drawCockpitIcon("))
        val missingIcons = tools.hulauncher.ui.components.CockpitIcon.entries
            .filterNot { Regex("\\bCockpitIcon\\.${it.name}\\b").containsMatchIn(drawBody) }
        assertTrue("CockpitIcon entries missing from drawCockpitIcon: $missingIcons", missingIcons.isEmpty())
    }

    @Test
    fun arch002_noLacettiAppMainActivityCycleNoDeadRouteToHomePrivateSubsystemsAndStrictDirCaps() {
        val root = resolveMainSrcRoot()

        // 1. Zero LacettiApp -> MainActivity bidirectional cycle
        val appCode = stripComments(File(root, "LacettiApp.kt").readLines(), blankStringContents = true).joinToString("\n")
        assertFalse(
            "LacettiApp.kt must have ZERO references to MainActivity (bidirectional cycle forbidden)",
            Regex("\\bMainActivity\\b").containsMatchIn(appCode)
        )

        // 2. Pure domain ObdBluetoothPermissionPolicy is the single source of truth (zero android.* imports)
        val policyCls = runCatching { Class.forName("tools.hulauncher.domain.ObdBluetoothPermissionPolicy") }.getOrNull()
        assertNotNull("tools.hulauncher.domain.ObdBluetoothPermissionPolicy must exist in domain/", policyCls)
        val policyInst = policyCls!!.getDeclaredField("INSTANCE").get(null)!!
        val hasPerm = policyCls.getMethod("hasBluetoothConnectPermission", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val shouldReq = policyCls.getMethod("shouldRequestBluetoothConnect", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val isDenied = policyCls.getMethod("isBluetoothPermissionDenied", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val buildPerms = policyCls.getMethod("buildBluetoothConnectRequestPermissions", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val reconcile = policyCls.getMethod("resolveRuntimeReconcileAction", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val resultAct = policyCls.getMethod("resolvePermissionResultAction", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)

        assertTrue("API 28 Pie does not require BLUETOOTH_CONNECT", hasPerm.invoke(policyInst, 28, false) as Boolean)
        assertTrue("API 30 R does not require BLUETOOTH_CONNECT", hasPerm.invoke(policyInst, 30, false) as Boolean)
        assertFalse("API 31 S without grant must return false", hasPerm.invoke(policyInst, 31, false) as Boolean)
        assertTrue("API 31 S with grant must return true", hasPerm.invoke(policyInst, 31, true) as Boolean)

        assertFalse(shouldReq.invoke(policyInst, 28, true, false) as Boolean)
        assertTrue(shouldReq.invoke(policyInst, 31, true, false) as Boolean)
        assertFalse(shouldReq.invoke(policyInst, 31, false, false) as Boolean)
        assertFalse(shouldReq.invoke(policyInst, 34, true, true) as Boolean)

        assertTrue(isDenied.invoke(policyInst, 31, true, false) as Boolean)
        assertFalse(isDenied.invoke(policyInst, 28, true, false) as Boolean)
        assertFalse(isDenied.invoke(policyInst, 31, false, false) as Boolean)
        assertFalse(isDenied.invoke(policyInst, 31, true, true) as Boolean)

        @Suppress("UNCHECKED_CAST")
        val reqList = buildPerms.invoke(policyInst, 31, true, false) as List<String>
        assertTrue("Must request only android.permission.BLUETOOTH_CONNECT", reqList == listOf("android.permission.BLUETOOTH_CONNECT"))
        @Suppress("UNCHECKED_CAST")
        assertTrue((buildPerms.invoke(policyInst, 28, true, false) as List<String>).isEmpty())
        @Suppress("UNCHECKED_CAST")
        assertTrue((buildPerms.invoke(policyInst, 31, true, true) as List<String>).isEmpty())

        val rec31Denied = reconcile.invoke(policyInst, 31, true, false)!!
        assertTrue(rec31Denied.javaClass.getMethod("getShouldSyncDemand").invoke(rec31Denied) as Boolean)
        assertFalse(rec31Denied.javaClass.getMethod("getShouldEnableObd").invoke(rec31Denied) as Boolean)
        assertFalse(rec31Denied.javaClass.getMethod("getShouldResumeObd").invoke(rec31Denied) as Boolean)
        val rec28 = reconcile.invoke(policyInst, 28, true, false)!!
        assertTrue(rec28.javaClass.getMethod("getShouldEnableObd").invoke(rec28) as Boolean)
        assertTrue(rec28.javaClass.getMethod("getShouldResumeObd").invoke(rec28) as Boolean)

        val resDenied = resultAct.invoke(policyInst, 31, false, true)!!
        assertFalse(resDenied.javaClass.getMethod("getShouldEnableObd").invoke(resDenied) as Boolean)
        val deniedNotice = resDenied.javaClass.getMethod("getDeniedNoticeRu").invoke(resDenied) as? String
        assertTrue("Denied result must include Russian Bluetooth rationale", !deniedNotice.isNullOrBlank() && deniedNotice.contains("Bluetooth"))
        val resGranted = resultAct.invoke(policyInst, 31, true, true)!!
        assertTrue(resGranted.javaClass.getMethod("getShouldEnableObd").invoke(resGranted) as Boolean)
        assertTrue(resGranted.javaClass.getMethod("getDeniedNoticeRu").invoke(resGranted) == null)

        // 3. Dead DashboardAction.RouteToHome removed; RouteToHomePlace intact; every DashboardAction subtype has >=1 producer
        val dashCode = stripComments(File(root, "ui/screens/DashboardModels.kt").readLines(), blankStringContents = true).joinToString("\n")
        val actionStart = dashCode.indexOf("sealed interface DashboardAction")
        val actionEnd = dashCode.indexOf("data class ClockSnapshot", actionStart)
        assertTrue("DashboardAction block must exist", actionStart >= 0 && actionEnd > actionStart)
        val actionBlock = dashCode.substring(actionStart, actionEnd)
        assertFalse(
            "Dead duplicate DashboardAction.RouteToHome must be removed",
            Regex("\\bdata\\s+object\\s+RouteToHome\\b").containsMatchIn(actionBlock)
        )
        assertTrue(
            "Canonical DashboardAction.RouteToHomePlace must remain intact",
            Regex("\\bdata\\s+object\\s+RouteToHomePlace\\b").containsMatchIn(actionBlock)
        )
        val subtypes = Regex("\\bdata\\s+(?:object|class)\\s+(\\w+)\\b").findAll(actionBlock).map { it.groupValues[1] }.toList()
        assertTrue("Expected >= 35 DashboardAction subtypes", subtypes.size >= 35)
        val producerSources = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "LacettiRoot.kt" }
            .map { stripComments(it.readLines(), blankStringContents = true).joinToString("\n") }
            .toList()
        val deadSubtypes = subtypes.filter { sub ->
            val rx = Regex("\\bDashboardAction\\.$sub\\b")
            producerSources.none { rx.containsMatchIn(it) }
        }
        assertTrue("Dead DashboardAction subtypes with 0 producers: $deadSubtypes", deadSubtypes.isEmpty())

        // 4. softChimePlayer and internal subsystems encapsulated as private in LacettiApp (narrow boundary)
        assertTrue(
            "softChimePlayer must be declared private in LacettiApp.kt",
            Regex("\\bprivate\\s+lateinit\\s+var\\s+softChimePlayer\\b").containsMatchIn(appCode)
        )
        val lacettiAppMethods = tools.hulauncher.LacettiApp::class.java.methods.map { it.name }.toSet()
        for (encapsulated in listOf(
            "getSoftChimePlayer",
            "getRadioController",
            "getWeatherRepository",
            "getRouteRepository",
            "getSafetyCoPilot",
            "getObdBleManager"
        )) {
            assertFalse("LacettiApp must NOT publicly expose $encapsulated", encapsulated in lacettiAppMethods)
        }

        // 5. ALL main directories <= 15 .kt files AND ALL main .kt files <= 800 LOC
        val wideDirViolations = mutableListOf<String>()
        root.walkTopDown().filter { it.isDirectory }.forEach { dir ->
            val ktCount = dir.listFiles().orEmpty().count { it.isFile && it.extension == "kt" }
            if (ktCount > 15) {
                wideDirViolations.add("${dir.relativeTo(root).path}: $ktCount .kt files (> 15)")
            }
        }
        assertTrue("Wide-directory violations:\n${wideDirViolations.joinToString("\n")}", wideDirViolations.isEmpty())
    }
}
