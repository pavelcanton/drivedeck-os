import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.Properties
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import com.android.build.gradle.tasks.PackageApplication
import org.gradle.api.GradleException
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("jacoco")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

fun signingProp(name: String): String? =
    providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }
        ?: localProps.getProperty(name)?.takeIf { it.isNotBlank() }

android {
    namespace = "tools.hulauncher"
    compileSdk = 34
    buildToolsVersion = "34.0.0"

    defaultConfig {
        applicationId = "tools.hulauncher"
        minSdk = 26
        // targetSdk 28 preserves direct /sdcard/Maps & /sdcard/hulauncher access on Android 10 (YT5760B)
        @Suppress("ExpiredTargetSdkVersion")
        targetSdk = 28
        versionCode = 9
        versionName = "3.0.5"
        resourceConfigurations += listOf("ru", "en")
        ndk {
            // Target YT5760B (AutoChips AC8259) runs 32-bit ARMv7 userspace; omitting arm64-v8a cuts ~50% native .so size
            abiFilters += listOf("armeabi-v7a")
        }
    }

    val releaseStorePass = signingProp("LACETTI_KS_PASS")
    val releaseKeyPass = signingProp("LACETTI_KEY_PASS")
    val releaseKeyAlias = signingProp("LACETTI_KS_ALIAS") ?: "hulauncher"
    val ksFile = rootProject.file("keystore/launcher.keystore")

    signingConfigs {
        create("lacetti") {
            storeFile = ksFile
            storePassword = releaseStorePass
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPass
            // Keep V1 enabled for Android 9 Pie OEM package installer compatibility on YT5760B
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            signingConfig = signingConfigs.getByName("lacetti")
            isMinifyEnabled = true
            isShrinkResources = true
            // Omit META-INF/version-control-info.textproto so signed release APK hash is deterministic across doc commits
            vcsInfo {
                include = false
            }
            // Non-enum defaults from proguard-android-optimize.txt-8.7.3 are inlined in proguard-rules.pro
            // so R8 can strip values()/valueOf() from unpersisted internal enums (preserving persisted enums).
            proguardFiles("proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-Xno-receiver-assertions"
        )
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "DebugProbesKt.bin",
                "kotlin/**",
                "kotlin-tooling-metadata.json"
            )
        }
        jniLibs {
            // JADX proves PathIteratorPreApi34Impl / ConicConverter have 0 external DEX references
            excludes += setOf("**/libandroidx.graphics.path.so")
        }
        dex {
            // Uncompressed DEX allows direct mmap on Android 9 Pie (saves ~2.67 MiB dirty .vdex RAM on YT5760B)
            useLegacyPackaging = false
        }
    }

    // Omit Google Play encrypted dependency block (SDKP) so signed release APKs are 100% bit-for-bit reproducible across repackaging
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // Keep siberia_base.mbtiles uncompressed or fast-readable when copied on first launch
    androidResources {
        noCompress += listOf("mbtiles")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.extensions.configure(JacocoTaskExtension::class.java) {
                // PERF-008: attach JaCoCo bytecode instrumentation only to testDebugUnitTest
                // (consumed by jacocoPureJvmBranchReport / jacocoPureJvmBranchCheck); keep testReleaseUnitTest uninstrumented.
                isEnabled = (it.name == "testDebugUnitTest")
                isIncludeNoLocationClasses = true
                excludes = listOf("jdk.internal.*")
            }
        }
    }
}

// SEC-005 / FEAT-QW-02:
// Keep minifyReleaseWithR8 outputs 100% immutable (preserving Gradle incremental/cache integrity),
// then in packageRelease.doLast strip AGP-injected unsigned META-INF/com/android/build/gradle/app-metadata.properties
// and verified-dead (0 ServiceLoader/FastServiceLoader refs in DEX) META-INF/services/* entries,
// preserve exact STORED/DEFLATED compression + 4-byte zipalign, re-sign V1+V2+V3 via build-tools apksigner.jar,
// and atomically move into place via Files.move(..., REPLACE_EXISTING).
afterEvaluate {
    tasks.withType(PackageApplication::class.java).matching { it.name == "packageRelease" }.configureEach {
        doLast {
            val apkFile = layout.buildDirectory.file("outputs/apk/release/app-release.apk").get().asFile
            if (!apkFile.isFile) return@doLast
            val r8DexDir = layout.buildDirectory.dir("intermediates/dex/release/minifyReleaseWithR8").get().asFile
            val canStripDeadServices = if (r8DexDir.isDirectory) {
                val dexFiles = r8DexDir.walkTopDown().filter { it.isFile && it.extension == "dex" }.toList()
                dexFiles.isNotEmpty() && dexFiles.none { dex ->
                    val text = String(dex.readBytes(), StandardCharsets.ISO_8859_1)
                    text.contains("FastServiceLoader") || text.contains("java/util/ServiceLoader")
                }
            } else {
                false
            }
            val needsCleanResign = ZipFile(apkFile).use { zf ->
                zf.entries().asSequence().any { e ->
                    e.name == "META-INF/com/android/build/gradle/app-metadata.properties" ||
                        (canStripDeadServices && e.name.startsWith("META-INF/services/"))
                }
            }
            if (!needsCleanResign) return@doLast

            val ksPass = signingProp("LACETTI_KS_PASS")
                ?: throw GradleException("Missing LACETTI_KS_PASS for release APK re-signing.")
            val keyPass = signingProp("LACETTI_KEY_PASS")
                ?: throw GradleException("Missing LACETTI_KEY_PASS for release APK re-signing.")
            val keyAlias = signingProp("LACETTI_KS_ALIAS") ?: "hulauncher"
            val ksFileLocal = rootProject.file("keystore/launcher.keystore")
            val btDir = File(android.sdkDirectory, "build-tools/${android.buildToolsVersion}")
            val zipAlignExe = File(btDir, if (System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")) "zipalign.exe" else "zipalign")
            val apkSignerJar = File(btDir, "lib/apksigner.jar")
            val javaBin = File(System.getProperty("java.home"), if (System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")) "bin/java.exe" else "bin/java")
            if (!zipAlignExe.isFile || !apkSignerJar.isFile || !javaBin.isFile) {
                throw GradleException("Missing zipalign/apksigner.jar/java in build-tools (${btDir.absolutePath}).")
            }

            val strippedApk = File(apkFile.parentFile, "app-release.stripped.tmp.apk")
            val alignedApk = File(apkFile.parentFile, "app-release.aligned.tmp.apk")
            val signedApk = File(apkFile.parentFile, "app-release.signed.tmp.apk")
            var strippedServices = 0
            try {
                ZipFile(apkFile).use { zf ->
                    val kept = mutableListOf<Triple<String, Int, ByteArray>>()
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (e.isDirectory) continue
                        val name = e.name
                        if (canStripDeadServices && name.startsWith("META-INF/services/")) {
                            strippedServices++
                            continue
                        }
                        if (name == "META-INF/com/android/build/gradle/app-metadata.properties" ||
                            name == "META-INF/MANIFEST.MF" ||
                            name.startsWith("META-INF/CERT.") ||
                            (name.startsWith("META-INF/") && (
                                name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC")
                            ))
                        ) continue
                        kept.add(Triple(name, e.method, zf.getInputStream(e).readBytes()))
                    }
                    ZipOutputStream(strippedApk.outputStream()).use { zos ->
                        kept.sortedBy { it.first }.forEach { (name, method, bytes) ->
                            val ze = ZipEntry(name)
                            ze.time = 0L
                            if (method == ZipEntry.STORED) {
                                ze.method = ZipEntry.STORED
                                ze.size = bytes.size.toLong()
                                ze.compressedSize = bytes.size.toLong()
                                val crc = CRC32()
                                crc.update(bytes)
                                ze.crc = crc.value
                            } else {
                                ze.method = ZipEntry.DEFLATED
                            }
                            zos.putNextEntry(ze)
                            zos.write(bytes)
                            zos.closeEntry()
                        }
                    }
                }

                val alignProc = ProcessBuilder(
                    zipAlignExe.absolutePath, "-f", "4", strippedApk.absolutePath, alignedApk.absolutePath
                ).redirectErrorStream(true).start()
                val alignOut = alignProc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
                if (alignProc.waitFor() != 0 || !alignedApk.isFile) {
                    throw GradleException("zipalign failed: $alignOut")
                }

                val signPb = ProcessBuilder(
                    javaBin.absolutePath,
                    "-jar", apkSignerJar.absolutePath,
                    "sign",
                    "--ks", ksFileLocal.absolutePath,
                    "--ks-key-alias", keyAlias,
                    "--ks-pass", "env:DD_APKSIGNER_KS_PASS",
                    "--key-pass", "env:DD_APKSIGNER_KEY_PASS",
                    "--v1-signing-enabled", "true",
                    "--v2-signing-enabled", "true",
                    "--v3-signing-enabled", "true",
                    "--v4-signing-enabled", "false",
                    "--min-sdk-version", "21",
                    "--out", signedApk.absolutePath,
                    alignedApk.absolutePath
                ).redirectErrorStream(true)
                signPb.environment()["DD_APKSIGNER_KS_PASS"] = ksPass
                signPb.environment()["DD_APKSIGNER_KEY_PASS"] = keyPass
                val signProc = signPb.start()
                val signOut = signProc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
                if (signProc.waitFor() != 0 || !signedApk.isFile) {
                    throw GradleException("apksigner sign failed: $signOut")
                }

                Files.move(signedApk.toPath(), apkFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                logger.lifecycle("SEC-005/FEAT-QW-02: stripped app-metadata.properties + $strippedServices dead R8 META-INF/services/*, zipaligned (4B), and atomically re-signed V1+V2+V3.")
            } finally {
                strippedApk.delete()
                alignedApk.delete()
                signedApk.delete()
            }
        }
    }
}

composeCompiler {
    includeSourceInformation.set(false)
    includeTraceMarkers.set(false)
}

val releaseSigningTaskNames = setOf(
    "assembleRelease",
    "bundleRelease",
    "packageRelease",
    "signReleaseBundle",
    "validateSigningRelease"
)

gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any { it.name in releaseSigningTaskNames }
    if (buildingRelease) {
        val ksPass = signingProp("LACETTI_KS_PASS")
        val keyPass = signingProp("LACETTI_KEY_PASS")
        if (ksPass.isNullOrBlank() || keyPass.isNullOrBlank()) {
            throw GradleException(
                "Missing release signing credentials (LACETTI_KS_PASS / LACETTI_KEY_PASS). " +
                    "Configure them in gitignored local.properties or environment variables."
            )
        }
    }
}

val verifyReleaseNoGraphicsPathJni by tasks.registering {
    group = "verification"
    description = "Verifies release R8 mapping/DEX have zero reachable androidx.graphics.path JNI instantiations/callers and APK omits libandroidx.graphics.path.so."
    val mappingFile = layout.buildDirectory.file("outputs/mapping/release/mapping.txt")
    val r8DexDir = layout.buildDirectory.dir("intermediates/dex/release/minifyReleaseWithR8")
    val releaseApkFile = layout.buildDirectory.file("outputs/apk/release/app-release.apk")
    doLast {
        val mapping = mappingFile.get().asFile
        if (!mapping.isFile) {
            throw GradleException(
                "verifyReleaseNoGraphicsPathJni fail-closed: expected R8 mapping file missing at '${mapping.absolutePath}'."
            )
        }
        var currentClass = ""
        var mappedClassCount = 0
        mapping.useLines(StandardCharsets.UTF_8) { lines ->
            lines.forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
                if (!line.startsWith(" ") && line.endsWith(":")) {
                    mappedClassCount++
                    val parts = trimmed.removeSuffix(":").split(" -> ")
                    currentClass = parts[0]
                    val mappedName = parts.getOrNull(1) ?: ""
                    if (currentClass.startsWith("androidx.graphics.path.") &&
                        !mappedName.startsWith("R8\$\$REMOVED\$\$CLASS\$\$")
                    ) {
                        throw GradleException(
                            "Release R8 retained androidx.graphics.path class '$currentClass -> $mappedName'; androidx.graphics:graphics-path must be completely stripped."
                        )
                    }
                } else if (!currentClass.startsWith("androidx.graphics.path.") && trimmed.contains("androidx.graphics.path.")) {
                    throw GradleException(
                        "Release class '$currentClass' references androidx.graphics.path in '$trimmed'; do not exclude libandroidx.graphics.path.so."
                    )
                }
            }
        }
        if (mappedClassCount < 10) {
            throw GradleException(
                "verifyReleaseNoGraphicsPathJni fail-closed: R8 mapping.txt unexpectedly has only $mappedClassCount classes."
            )
        }
        val dexDir = r8DexDir.get().asFile
        if (!dexDir.isDirectory) {
            throw GradleException(
                "verifyReleaseNoGraphicsPathJni fail-closed: expected R8 DEX directory missing at '${dexDir.absolutePath}'."
            )
        }
        val dexFiles = dexDir.walkTopDown().filter { it.isFile && it.extension == "dex" }.toList()
        if (dexFiles.isEmpty()) {
            throw GradleException(
                "verifyReleaseNoGraphicsPathJni fail-closed: found 0 .dex files under '${dexDir.absolutePath}'."
            )
        }
        val forbiddenNeedles = listOf(
            "Landroidx/graphics/path/",
            "androidx.graphics.path",
            "PathIteratorPreApi34Impl",
            "ConicConverter",
            "Landroidx/graphics/path/PathIterator;",
            "Landroidx/graphics/path/PathIteratorImpl;",
            "Landroidx/graphics/path/PathSegment;",
            "AndroidPathIterator",
            "PathIteratorApi34Impl",
            "loadLibrary",
            "FastServiceLoader",
            "java/util/ServiceLoader"
        )
        var totalDexBytes = 0L
        dexFiles.forEach { dex ->
            totalDexBytes += dex.length()
            val text = String(dex.readBytes(), StandardCharsets.ISO_8859_1)
            forbiddenNeedles.forEach { needle ->
                if (text.contains(needle)) {
                    throw GradleException(
                        "Release DEX '${dex.name}' contains forbidden reference '$needle'."
                    )
                }
            }
        }
        // FEAT-QW-02: Single-DEX 3.30 MB (3,300,000 B) headroom guard
        val maxSingleDexBudgetBytes = 3_300_000L
        val warnHeadroomBytes = 32_768L
        val allowOverBudget =
            providers.gradleProperty("allowDexOverBudget").orNull.equals("true", ignoreCase = true) ||
                providers.environmentVariable("DRIVEDECK_ALLOW_DEX_OVER_BUDGET").orNull?.trim() == "1"
        val headroomBytes = maxSingleDexBudgetBytes - totalDexBytes
        logger.lifecycle(
            String.format(
                Locale.ROOT,
                "Release classes.dex budget check: %d B / %d B (headroom: %d B, %.1f KiB; dexFiles=%d)",
                totalDexBytes, maxSingleDexBudgetBytes, headroomBytes, headroomBytes / 1024.0, dexFiles.size
            )
        )
        if (dexFiles.size > 1 && !allowOverBudget) {
            throw GradleException(
                "Single-DEX invariant violated: expected 1 classes.dex file, found ${dexFiles.size}."
            )
        }
        if (totalDexBytes > maxSingleDexBudgetBytes && !allowOverBudget) {
            throw GradleException(
                "Release classes.dex ($totalDexBytes B) exceeded Single-DEX headroom guard ($maxSingleDexBudgetBytes B) by ${-headroomBytes} B."
            )
        }
        if (headroomBytes in 0 until warnHeadroomBytes) {
            logger.warn(
                String.format(
                    Locale.ROOT,
                    "WARNING: Release classes.dex headroom is low (%d B / %.1f KiB < 32 KiB below 3,300,000 B).",
                    headroomBytes, headroomBytes / 1024.0
                )
            )
        }
        val apk = releaseApkFile.get().asFile
        if (apk.isFile) {
            ZipFile(apk).use { zf ->
                val badEntry = zf.entries().asSequence().firstOrNull {
                    it.name.endsWith(".so")
                }
                if (badEntry != null) {
                    throw GradleException("Release APK unexpectedly packaged native JNI library '${badEntry.name}'.")
                }
            }
        }
    }
}

tasks.matching { it.name == "minifyReleaseWithR8" }.configureEach {
    finalizedBy(verifyReleaseNoGraphicsPathJni)
}
tasks.matching { it.name == "packageRelease" }.configureEach {
    finalizedBy(verifyReleaseNoGraphicsPathJni)
}

jacoco {
    toolVersion = "0.8.12"
}

val pureJvmJacocoIncludes = listOf(
    "tools/hulauncher/domain/**",
    "tools/hulauncher/automotive/**",
    "tools/hulauncher/ui/map/MapFrustumCuller*",
    "tools/hulauncher/ui/map/PreparedFrustumQuad*",
    "tools/hulauncher/ui/map/VisibleTileBounds*",
    "tools/hulauncher/ColdBootAutoLaunchCoordinator*",
    "tools/hulauncher/CanLightEpochCoordinator*",
    "tools/hulauncher/WeatherRefreshPolicyGate*",
    "tools/hulauncher/ProcessAutoBrightnessRunner*",
    "tools/hulauncher/ObdPermissionPromptCoordinator*",
    "tools/hulauncher/ColdBootSyncGate*",
    "tools/hulauncher/DriveLockPolicy*",
    "tools/hulauncher/LacettiAppCoordinatorsKt*",
    "tools/hulauncher/data/DataNetSecurity*",
    "tools/hulauncher/data/DataFileSecurity*",
    "tools/hulauncher/data/AtomicJsonFileStore*",
    "tools/hulauncher/data/AtomicJsonFileStoreKt*",
    "tools/hulauncher/data/DataSecurityGuardsKt*",
    "tools/hulauncher/data/TilePaletteGate*",
    "tools/hulauncher/data/TileMissGuard*",
    "tools/hulauncher/data/LauncherPrefs*",
    "tools/hulauncher/data/QuickApp*",
    "tools/hulauncher/data/WeatherInfo*",
    "tools/hulauncher/data/DataJsonSecurity*",
    "tools/hulauncher/data/DataTextSanitizer*",
    "tools/hulauncher/data/DataTileGuards*",
    "tools/hulauncher/data/SettingsBackupCodec*",
    "tools/hulauncher/data/SettingsBackupCodecKt*",
    "tools/hulauncher/data/NightTileTinter*",
    "tools/hulauncher/data/NightTileTinterKt*",
    "tools/hulauncher/data/OsmTileBackoffGate*",
    "tools/hulauncher/persistence/TripHistoryStore*",
    "tools/hulauncher/service/TelemetryHub*",
    "tools/hulauncher/service/TelemetryHubKt*",
    "tools/hulauncher/service/TelemetryState*",
    "tools/hulauncher/service/TelemetryServiceLifecycle*",
    "tools/hulauncher/service/RadioProtocol*",
    "tools/hulauncher/service/RadioProtocolKt*",
    "tools/hulauncher/service/AvrcpMediaParser*",
    "tools/hulauncher/service/AvrcpMediaParserKt*",
    "tools/hulauncher/service/SafetyCoPilotRuntime*",
    "tools/hulauncher/service/SafetyCoPilotRuntimeKt*",
    "tools/hulauncher/service/SafetyUiState*",
    "tools/hulauncher/service/ObdLiveState*",
    "tools/hulauncher/service/MediaPublishDedupeGate*",
    "tools/hulauncher/service/PackageContextCache*"
)

val jacocoCommonExcludes = listOf(
    "**/R.class",
    "**/R$*.class",
    "**/BuildConfig.*",
    "**/Manifest*.*",
    "**/*Test*.*"
)

fun Project.debugClassTrees(includes: List<String>) = files(
    fileTree(layout.buildDirectory.dir("tmp/kotlin-classes/debug")) {
        include(includes)
        exclude(jacocoCommonExcludes)
    },
    fileTree(layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")) {
        include(includes)
        exclude(jacocoCommonExcludes)
    }
)

val jacocoPureJvmBranchReport by tasks.registering(JacocoReport::class) {
    group = "verification"
    description = "Generates JaCoCo XML/HTML branch coverage report for pure-JVM core classes."
    dependsOn("testDebugUnitTest")
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
    sourceDirectories.setFrom(files("src/main/java"))
    classDirectories.setFrom(project.debugClassTrees(pureJvmJacocoIncludes))
    executionData.setFrom(files(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec")))
    doLast {
        val xmlFile = reports.xml.outputLocation.get().asFile
        if (xmlFile.isFile) {
            val xml = xmlFile.readText(StandardCharsets.UTF_8)
            val m = Regex("""<counter type="BRANCH" missed="(\d+)" covered="(\d+)"/>""").findAll(xml).lastOrNull()
            if (m != null) {
                val missed = m.groupValues[1].toLong()
                val covered = m.groupValues[2].toLong()
                val total = missed + covered
                val pct = if (total > 0L) (covered * 100.0) / total else 0.0
                logger.lifecycle(String.format(Locale.ROOT, "JaCoCo pure-JVM BRANCH coverage: %.2f%% (%d/%d covered, %d missed)", pct, covered, total, missed))
            }
        }
    }
}

val jacocoFullJvmReport by tasks.registering(JacocoReport::class) {
    group = "verification"
    description = "Generates JaCoCo XML/HTML coverage report across all app JVM classes."
    dependsOn("testDebugUnitTest")
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
    sourceDirectories.setFrom(files("src/main/java"))
    classDirectories.setFrom(project.debugClassTrees(listOf("tools/hulauncher/**")))
    executionData.setFrom(files(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec")))
}

val jacocoPureJvmBranchCheck by tasks.registering(JacocoCoverageVerification::class) {
    group = "verification"
    description = "Enforces >= 95.0% JaCoCo BRANCH coverage on pure-JVM core classes."
    dependsOn(jacocoPureJvmBranchReport)
    classDirectories.setFrom(project.debugClassTrees(pureJvmJacocoIncludes))
    executionData.setFrom(files(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec")))
    violationRules {
        rule {
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = "0.95".toBigDecimal()
            }
        }
        rule {
            element = "CLASS"
            excludes = listOf(
                "*.1",
                "*.2",
                "*.3"
            )
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = "0.80".toBigDecimal()
            }
        }
    }
}

configurations.configureEach {
    // ProcessLifecycleInitializer & EmojiCompatInitializer are unused; excluding startup-runtime
    // lets R8 strip all 36 dead emoji2/ProcessLifecycle classes while LacettiApp triggers
    // ProfileInstaller.writeProfile() asynchronously post-Frame-1 (ProfileInstallReceiver kept).
    exclude(group = "androidx.lifecycle", module = "lifecycle-process")
    exclude(group = "androidx.startup", module = "startup-runtime")
    // Compose ui-graphics PathIterator JNI bridge has 0 callers in app; excluding graphics-path
    // prevents R8 from keeping PathIteratorPreApi34Impl.<clinit>() -> System.loadLibrary when APK ships 0 .so files.
    exclude(group = "androidx.graphics", module = "graphics-path")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20260814")
    testImplementation("org.xerial:sqlite-jdbc:3.49.1.0")
}
