package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Mechanical TDD & release R8 mapping verification for Phase 4.3B ART Baseline Profile items:
 * - PERF-001: Kotlin `internal` $app_debug/$app_release mangling (NightTileTinter.tintRgb565BufferWithStride*)
 *             and Frame-1 HSPL Startup (S) flag preservation.
 * - PERF-010: Zero dead R8 rules in app/src/main/baseline-prof.txt against release mapping.txt,
 *             Startup (S) rules for first-frame tools.hulauncher.* classes, and APK/profile budget invariants.
 */
class Phase43BBaselineProfTest {

    private data class ProfileRule(
        val lineNumber: Int,
        val raw: String,
        val flags: String,
        val classDotPattern: String,
        val methodPattern: String?
    )

    private data class R8Mapping(
        val directMethodsByOrigClass: Map<String, Set<String>>,
        val obfToOrigClass: Map<String, String>,
        val origToObfClass: Map<String, String>,
        val obfMethodToOrigNames: Map<Pair<String, String>, Set<String>>
    )

    private fun locateAppDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(cwd, File(cwd, "app"), cwd.parentFile?.let { File(it, "app") })
        return candidates.filterNotNull().firstOrNull { File(it, "src/main/baseline-prof.txt").isFile }
            ?: error("Could not locate app/ directory from user.dir=$cwd")
    }

    private fun resolveFreshFinalR8Profile(appDir: File, mappingFile: File): File? {
        val compiled = File(
            appDir,
            "build/intermediates/combined_art_profile/release/compileReleaseArtProfile/baseline-prof.txt"
        )
        val r8Minified = File(
            appDir,
            "build/intermediates/r8_art_profile/release/minifyReleaseWithR8/baseline-prof.txt"
        )
        val mappingMtime = mappingFile.lastModified()
        return when {
            compiled.isFile && (!r8Minified.isFile || compiled.lastModified() >= mappingMtime) -> compiled
            r8Minified.isFile -> r8Minified
            compiled.isFile -> compiled
            else -> null
        }
    }

    private fun parseProfileRules(profileFile: File): List<ProfileRule> {
        val regex = Regex("""^([HSP]*)L([^;]+);(?:->([^(]+)\(([^)]*)\)(.*))?$""")
        val out = mutableListOf<ProfileRule>()
        profileFile.readLines(Charsets.UTF_8).forEachIndexed { idx, rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
            val m = regex.matchEntire(trimmed)
                ?: error("Malformed baseline-prof.txt rule at line ${idx + 1}: $trimmed")
            val flags = m.groupValues[1]
            val clsDot = m.groupValues[2].replace('/', '.')
            val methodPat = m.groupValues[3].ifEmpty { null }
            out.add(ProfileRule(idx + 1, trimmed, flags, clsDot, methodPat))
        }
        return out
    }

    private fun wildcardToRegex(pattern: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < pattern.length) {
            if (i + 1 < pattern.length && pattern[i] == '*' && pattern[i + 1] == '*') {
                sb.append(".*")
                i += 2
            } else if (pattern[i] == '*') {
                sb.append("[^/;]*")
                i += 1
            } else {
                sb.append(Regex.escape(pattern[i].toString()))
                i += 1
            }
        }
        sb.append("$")
        return Regex(sb.toString())
    }

    private fun parseR8Mapping(mappingFile: File): R8Mapping {
        val directMethods = LinkedHashMap<String, MutableSet<String>>()
        val obfToOrig = HashMap<String, String>()
        val origToObf = HashMap<String, String>()
        val obfMethodToOrig = HashMap<Pair<String, String>, MutableSet<String>>()
        val linePrefixRegex = Regex("""^\d+:\d+:""")
        val methodNameRegex = Regex("""\s([A-Za-z0-9_$.<>-]+)\(""")

        var curOrig: String? = null
        var curObf: String? = null
        var curSimple: String? = null

        mappingFile.forEachLine(Charsets.UTF_8) { raw ->
            if (raw.isEmpty() || raw.startsWith("#")) return@forEachLine
            if (!raw.startsWith(" ") && raw.endsWith(":")) {
                val sep = raw.indexOf(" -> ")
                if (sep <= 0) {
                    curOrig = null
                    curObf = null
                    curSimple = null
                    return@forEachLine
                }
                val orig = raw.substring(0, sep).trim()
                val obf = raw.substring(sep + 4, raw.length - 1).trim()
                if (!obf.startsWith("R8\$\$REMOVED\$\$CLASS\$\$")) {
                    curOrig = orig
                    curObf = obf
                    curSimple = orig.substringAfterLast('.')
                    directMethods.getOrPut(orig) { LinkedHashSet() }
                    obfToOrig[obf] = orig
                    origToObf[orig] = obf
                } else {
                    curOrig = null
                    curObf = null
                    curSimple = null
                }
            } else if (curOrig != null && curObf != null) {
                val line = raw.trim()
                val sep = line.indexOf(" -> ")
                if (sep > 0 && '(' in line) {
                    val lhs = linePrefixRegex.replaceFirst(line.substring(0, sep), "").trim()
                    val obfMethodName = line.substring(sep + 4).trim()
                    val m = methodNameRegex.find(lhs) ?: return@forEachLine
                    val mname = m.groupValues[1]
                    val directShortName = if ('.' !in mname) {
                        mname
                    } else {
                        val owner = mname.substringBeforeLast('.')
                        val shortM = mname.substringAfterLast('.')
                        if (owner.substringAfterLast('.') == curSimple) shortM else null
                    }
                    if (directShortName != null) {
                        directMethods[curOrig!!]!!.add(directShortName)
                        obfMethodToOrig.getOrPut(curObf!! to obfMethodName) { LinkedHashSet() }.add(directShortName)
                    }
                }
            }
        }
        return R8Mapping(directMethods, obfToOrig, origToObf, obfMethodToOrig)
    }

    // -------------------------------------------------------------------------
    // PERF-001: Kotlin internal $app_release mangling & Frame-1 HSPL S flags
    // -------------------------------------------------------------------------

    @Test
    fun perf001_baselineProfMatchesKotlinInternalManglingAndPreservesFrame1StartupFlags() {
        val appDir = locateAppDir()
        val profileFile = File(appDir, "src/main/baseline-prof.txt")
        assertTrue("baseline-prof.txt must exist", profileFile.isFile)
        val rules = parseProfileRules(profileFile)
        val classLoader = javaClass.classLoader!!

        // 1. Every exact (non-wildcard) named method rule MUST match an actual JVM declared method name
        //    strictly WITHOUT pretending unmangled names match Kotlin internal $app_debug/$app_release!
        val unmangledOrDeadExactMethods = mutableListOf<String>()
        for (rule in rules) {
            if ('*' in rule.classDotPattern) continue
            val methodPat = rule.methodPattern ?: continue
            if (methodPat == "**" || methodPat == "*" || methodPat == "<clinit>") continue
            val cls = runCatching { Class.forName(rule.classDotPattern, false, classLoader) }.getOrNull()
            if (cls == null) {
                unmangledOrDeadExactMethods.add("L${rule.lineNumber}: missing class ${rule.classDotPattern}")
                continue
            }
            val matched = if (methodPat == "<init>") {
                cls.declaredConstructors.isNotEmpty()
            } else if ('*' in methodPat) {
                val mre = wildcardToRegex(methodPat)
                cls.declaredMethods.any { mre.matches(it.name) }
            } else {
                cls.declaredMethods.any { it.name == methodPat }
            }
            if (!matched) {
                unmangledOrDeadExactMethods.add("L${rule.lineNumber}: exact JVM method miss -> ${rule.raw}")
            }
        }
        assertTrue(
            "baseline-prof.txt has exact method rules that fail to match compiled JVM bytecode " +
                "(e.g. unmangled Kotlin internal methods missing wildcard):\n" +
                unmangledOrDeadExactMethods.joinToString("\n"),
            unmangledOrDeadExactMethods.isEmpty()
        )

        // 2. NightTileTinter.tintRgb565BufferWithStride$app_* MUST be matched by an HSPL Startup (S) rule
        val tinterClass = Class.forName("tools.hulauncher.data.NightTileTinter", false, classLoader)
        val actualStrideMethods = tinterClass.declaredMethods
            .map { it.name }
            .filter { it.startsWith("tintRgb565BufferWithStride") }
        assertTrue(
            "Expected compiled NightTileTinter.tintRgb565BufferWithStride* method in bytecode",
            actualStrideMethods.isNotEmpty()
        )
        for (jvmMethodName in actualStrideMethods) {
            val matchedByStartupRule = rules.any { rule ->
                'S' in rule.flags &&
                    wildcardToRegex(rule.classDotPattern).matches("tools.hulauncher.data.NightTileTinter") &&
                    rule.methodPattern != null &&
                    wildcardToRegex(rule.methodPattern).matches(jvmMethodName)
            }
            assertTrue(
                "NightTileTinter.$jvmMethodName must be matched by an HSPL Startup (S) rule in baseline-prof.txt",
                matchedByStartupRule
            )
        }

        // 3. When release wildcard expansion exists, confirm S flag survives expansion for tintRgb565BufferWithStride$app_release
        val expandedProfile = File(
            appDir,
            "build/intermediates/r8_art_profile/release/expandReleaseArtProfileWildcards/baseline-prof.txt"
        )
        if (expandedProfile.isFile) {
            val expandedStrideRules = expandedProfile.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { "Ltools/hulauncher/data/NightTileTinter;->tintRgb565BufferWithStride" in it }
            assertTrue(
                "expandReleaseArtProfileWildcards must include NightTileTinter.tintRgb565BufferWithStride* with S flag, got=$expandedStrideRules",
                expandedStrideRules.any { it.substringBefore('L').contains('S') }
            )
        }

        // 4. When final R8 ART profile + mapping.txt exist, confirm tintRgb565BufferWithStride$app_release keeps S flag post-R8
        val mappingFile = File(appDir, "build/outputs/mapping/release/mapping.txt")
        val compiledProfile = if (mappingFile.isFile) resolveFreshFinalR8Profile(appDir, mappingFile) else null
        if (mappingFile.isFile && compiledProfile != null) {
            val mapping = parseR8Mapping(mappingFile)
            val tinterObf = mapping.origToObfClass["tools.hulauncher.data.NightTileTinter"]
            assertTrue("NightTileTinter must exist in release mapping.txt", tinterObf != null)
            val tinterDesc = "L${tinterObf!!.replace('.', '/')};"
            val compiledLineRegex = Regex("""^([HSP]*)(L[^;]+;)->([^(]+)\(.*$""")
            var foundStrideWithS = false
            compiledProfile.forEachLine(Charsets.UTF_8) { raw ->
                val m = compiledLineRegex.matchEntire(raw.trim()) ?: return@forEachLine
                if (m.groupValues[2] != tinterDesc) return@forEachLine
                val flags = m.groupValues[1]
                val obfMethod = m.groupValues[3]
                val origNames = mapping.obfMethodToOrigNames[tinterObf to obfMethod].orEmpty()
                if (origNames.any { it.startsWith("tintRgb565BufferWithStride") } && 'S' in flags) {
                    foundStrideWithS = true
                }
            }
            assertTrue(
                "Final R8 compileReleaseArtProfile/baseline-prof.txt must retain Startup (S) flag on NightTileTinter.tintRgb565BufferWithStride*",
                foundStrideWithS
            )
        }
    }

    // -------------------------------------------------------------------------
    // PERF-010: Zero dead R8 rules & Frame-1 Startup (S) coverage + APK budget
    // -------------------------------------------------------------------------

    @Test
    fun perf010_baselineProfHasZeroDeadR8RulesAndCoversFirstFrameStartupClasses() {
        val appDir = locateAppDir()
        val profileFile = File(appDir, "src/main/baseline-prof.txt")
        assertTrue("baseline-prof.txt must exist", profileFile.isFile)
        val rules = parseProfileRules(profileFile)

        // 1. Static check: known R8-removed / R8-inlined / empty-$* dead rules must NOT reappear
        val forbiddenDeadRules = setOf(
            "Ltools/hulauncher/LacettiRootKt;",
            "HSPLtools/hulauncher/LacettiRootKt;->LacettiRoot(**)**",
            "HSPLtools/hulauncher/LacettiRootKt;->DashboardSkinHost(**)**",
            "HPLtools/hulauncher/LacettiRootKt;->**(**)**",
            "HSPLtools/hulauncher/data/TileRepository;->getTileOrSchedule(**)**",
            "HSPLtools/hulauncher/data/TileRepository;->findAncestorTile(**)**",
            "HSPLtools/hulauncher/data/MbtilesStorage;->getEmbeddedTile(**)**",
            "HSPLtools/hulauncher/data/NightTileTinter;->tintInPlace(**)**",
            "HSPLtools/hulauncher/data/NightTileTinter;->tintRgb565BufferWithStride(**)**",
            "HSPLtools/hulauncher/ui/map/MapDrawScratch;->drawMapFrame(**)**",
            "HPLtools/hulauncher/ui/map/MapRouteOverlayRenderer\$*;->**(**)**",
            "HPLtools/hulauncher/ui/screens/TeyesCockpitScreenKt\$*;->**(**)**",
            "HPLtools/hulauncher/ui/screens/NightDriveScreenKt\$*;->**(**)**",
            "Ltools/hulauncher/ui/components/CockpitIconsKt;",
            "HSPLtools/hulauncher/ui/components/CockpitIconsKt;->CockpitVectorIcon*(**)**",
            "HPLtools/hulauncher/ui/components/CockpitIconsKt;->**(**)**",
            "HPLtools/hulauncher/ui/components/WidgetMetricFormattersKt;->**(**)**"
        )
        val foundForbidden = rules.filter { it.raw in forbiddenDeadRules }
        assertTrue(
            "Known dead R8 rules still present in baseline-prof.txt:\n" +
                foundForbidden.joinToString("\n") { "L${it.lineNumber}: ${it.raw}" },
            foundForbidden.isEmpty()
        )

        // 2. First-frame tools.hulauncher.* startup classes must all have HSPL Startup (S) method rules
        val firstFrameStartupClasses = listOf(
            "tools.hulauncher.LacettiApp",
            "tools.hulauncher.MainActivity",
            "tools.hulauncher.LacettiRootOverlaysKt",
            "tools.hulauncher.DayNightInput",
            "tools.hulauncher.CockpitSessionFacade",
            "tools.hulauncher.WeatherRefreshPolicyGate",
            "tools.hulauncher.RightEdgeDrawerGestureMachine",
            "tools.hulauncher.persistence.DriveDeckTier2Runtime",
            "tools.hulauncher.persistence.TripHistoryStore",
            "tools.hulauncher.persistence.AudioVolumeController",
            "tools.hulauncher.persistence.BackupRotationManager",
            "tools.hulauncher.persistence.CockpitNotice",
            "tools.hulauncher.persistence.SupportReportExportResult",
            "tools.hulauncher.automotive.TripHistoryLedger",
            "tools.hulauncher.automotive.PreferredAppBindings",
            "tools.hulauncher.data.PrefsStore",
            "tools.hulauncher.data.TileRepository",
            "tools.hulauncher.data.MbtilesStorage",
            "tools.hulauncher.data.MbtilesReader",
            "tools.hulauncher.data.NightTileTinter",
            "tools.hulauncher.data.TileDiskCache",
            "tools.hulauncher.ui.map.NativeMapViewKt",
            "tools.hulauncher.ui.map.MapDrawScratch",
            "tools.hulauncher.ui.map.MapRouteOverlayRenderer",
            "tools.hulauncher.ui.screens.AmbientHorizonScreenKt",
            "tools.hulauncher.ui.screens.TeyesCockpitScreenKt",
            "tools.hulauncher.ui.screens.NightDriveScreenKt",
            "tools.hulauncher.ui.components.CommonChromeKt",
            "tools.hulauncher.service.TelemetryHub",
            "tools.hulauncher.service.TelemetryService"
        )
        assertTrue(
            "ColdBootSyncGate startup class entry must be present in baseline-prof.txt",
            rules.any { it.raw == "Ltools/hulauncher/ColdBootSyncGate;" }
        )
        val missingStartupRules = firstFrameStartupClasses.filter { cls ->
            rules.none { rule ->
                'S' in rule.flags &&
                    rule.methodPattern == "**" &&
                    wildcardToRegex(rule.classDotPattern).matches(cls)
            }
        }
        assertTrue(
            "First-frame startup classes missing HSPL class-wide Startup (S) method rules in baseline-prof.txt:\n" +
                missingStartupRules.joinToString("\n"),
            missingStartupRules.isEmpty()
        )

        // 3. Authoritative R8 release mapping.txt check: ZERO (0) dead rules permitted across the entire file
        val mappingFile = File(appDir, "build/outputs/mapping/release/mapping.txt")
        if (mappingFile.isFile) {
            val mapping = parseR8Mapping(mappingFile)
            val directMethods = mapping.directMethodsByOrigClass
            val deadR8Rules = mutableListOf<String>()
            for (rule in rules) {
                val clsPat = rule.classDotPattern
                val methPat = rule.methodPattern
                if ('*' in clsPat) {
                    val cre = wildcardToRegex(clsPat)
                    val matchedClasses = directMethods.keys.filter { cre.matches(it) }
                    if (matchedClasses.isEmpty()) {
                        deadR8Rules.add("L${rule.lineNumber} WILDCARD_NO_LIVE_CLASS: ${rule.raw}")
                    } else if (methPat == "**" || methPat == "*") {
                        if (matchedClasses.none { directMethods[it].orEmpty().isNotEmpty() }) {
                            deadR8Rules.add("L${rule.lineNumber} WILDCARD_ZERO_DIRECT_METHODS: ${rule.raw}")
                        }
                    } else if (methPat != null) {
                        val mre = wildcardToRegex(methPat)
                        if (matchedClasses.none { c -> directMethods[c].orEmpty().any { mre.matches(it) } }) {
                            deadR8Rules.add("L${rule.lineNumber} WILDCARD_METHOD_NOT_IN_MAPPING: ${rule.raw}")
                        }
                    }
                } else {
                    val methods = directMethods[clsPat]
                    if (methods == null) {
                        deadR8Rules.add("L${rule.lineNumber} CLASS_NOT_IN_MAPPING: ${rule.raw}")
                    } else if (methPat == "**" || methPat == "*") {
                        if (methods.isEmpty()) {
                            deadR8Rules.add("L${rule.lineNumber} CLASS_ZERO_DIRECT_METHODS: ${rule.raw}")
                        }
                    } else if (methPat != null) {
                        val mre = wildcardToRegex(methPat)
                        if (methods.none { mre.matches(it) }) {
                            deadR8Rules.add("L${rule.lineNumber} METHOD_NOT_IN_MAPPING: ${rule.raw}")
                        }
                    }
                }
            }
            assertTrue(
                "Found ${deadR8Rules.size} dead rule(s) in baseline-prof.txt against release mapping.txt:\n" +
                    deadR8Rules.joinToString("\n"),
                deadR8Rules.isEmpty()
            )

            // 4. Verify deobfuscated final R8 ART profile has Startup (S) methods on all first-frame classes
            val compiledProfile = resolveFreshFinalR8Profile(appDir, mappingFile)
            if (compiledProfile != null) {
                val lineRe = Regex("""^([HSP]*)(L[^;]+;)(->.*)?$""")
                val startupMethodsByBase = HashMap<String, Int>()
                var totalHulaStartupMethods = 0
                compiledProfile.forEachLine(Charsets.UTF_8) { raw ->
                    val m = lineRe.matchEntire(raw.trim()) ?: return@forEachLine
                    val flags = m.groupValues[1]
                    val clsDot = m.groupValues[2].let { it.substring(1, it.length - 1).replace('/', '.') }
                    val hasMethod = m.groupValues[3].isNotEmpty()
                    val orig = mapping.obfToOrigClass[clsDot] ?: clsDot
                    if (orig.startsWith("tools.hulauncher.") && hasMethod && 'S' in flags) {
                        totalHulaStartupMethods++
                        val base = orig.substringBefore('$')
                        startupMethodsByBase[base] = (startupMethodsByBase[base] ?: 0) + 1
                    }
                }
                assertTrue(
                    "Expected >= 300 Startup (S) methods for tools.hulauncher.* in final R8 profile, got $totalHulaStartupMethods",
                    totalHulaStartupMethods >= 300
                )
                val weakStartupClasses = firstFrameStartupClasses.filter { cls ->
                    val obfCls = mapping.origToObfClass[cls]
                    val residualCount = if (obfCls != null) {
                        mapping.obfMethodToOrigNames.keys.count { it.first == obfCls }
                    } else {
                        directMethods[cls].orEmpty().size
                    }
                    val minRequired = minOf(4, residualCount)
                    (startupMethodsByBase[cls] ?: 0) < minRequired
                }
                assertTrue(
                    "First-frame startup classes with insufficient Startup (S) methods in final R8 profile: " +
                        weakStartupClasses.joinToString { "$it=${startupMethodsByBase[it] ?: 0}" },
                    weakStartupClasses.isEmpty()
                )
            }
        }

        // 5. Verify release APK deterministic / single-DEX / size budget invariants when APK is built
        val releaseApk = File(appDir, "build/outputs/apk/release/app-release.apk")
        if (releaseApk.isFile) {
            val apkSize = releaseApk.length()
            assertTrue("APK size $apkSize must stay <= 18,027,170 bytes", apkSize <= 18_027_170L)
            ZipFile(releaseApk).use { zf ->
                val dexEntries = zf.entries().toList().filter { it.name.endsWith(".dex") }
                assertEquals("Must remain single-DEX", 1, dexEntries.size)
                assertEquals("classes.dex must be uncompressed (STORED)", ZipEntry.STORED, dexEntries[0].method)
                val soEntries = zf.entries().toList().filter { it.name.endsWith(".so") }
                assertTrue("Must contain 0 native .so libraries, got $soEntries", soEntries.isEmpty())
                val profEntry = zf.getEntry("assets/dexopt/baseline.prof")
                assertTrue("APK must contain assets/dexopt/baseline.prof", profEntry != null && profEntry.size > 0)
                assertTrue(
                    "baseline.prof must stay lean (<= 32,768 B), got ${profEntry!!.size} B",
                    profEntry.size <= 32_768L
                )
            }
        }
    }
}
