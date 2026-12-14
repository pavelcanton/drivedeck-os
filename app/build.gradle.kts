import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipFile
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
        versionCode = 8
        versionName = "3.0.4"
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
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
                isIncludeNoLocationClasses = true
                excludes = listOf("jdk.internal.*")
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
            "loadLibrary"
        )
        dexFiles.forEach { dex ->
            val text = String(dex.readBytes(), StandardCharsets.ISO_8859_1)
            forbiddenNeedles.forEach { needle ->
                if (text.contains(needle)) {
                    throw GradleException(
                        "Release DEX '${dex.name}' contains reachable graphics.path JNI reference '$needle'."
                    )
                }
            }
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
