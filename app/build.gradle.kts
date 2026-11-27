import java.util.Properties
import org.gradle.api.GradleException

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

fun signingProp(name: String): String? =
    project.findProperty(name)?.toString()?.takeIf { it.isNotBlank() }
        ?: System.getenv(name)?.takeIf { it.isNotBlank() }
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
        versionCode = 4
        versionName = "3.0.0-compose"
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
            "-Xno-param-assertions",
            "-Xno-call-assertions",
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
    }
}

composeCompiler {
    includeSourceInformation.set(false)
    includeTraceMarkers.set(false)
}

gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any {
        it.name.contains("Release", ignoreCase = true) &&
            (it.name.startsWith("assemble") || it.name.startsWith("bundle") || it.name.startsWith("package"))
    }
    if (buildingRelease) {
        val ksPass = signingProp("LACETTI_KS_PASS")
        val keyPass = signingProp("LACETTI_KEY_PASS")
        if (ksPass.isNullOrBlank() || keyPass.isNullOrBlank()) {
            throw GradleException(
                "Missing release signing credentials (LACETTI_KS_PASS / LACETTI_KEY_PASS). " +
                    "Configure them in gitignored local.properties, Gradle -P properties, or environment variables."
            )
        }
    }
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
}
