<#
.SYNOPSIS
    Clean reproducible build & verification script for DriveDeck OS 3.0 (Kotlin + Jetpack Compose).
    Auto-detects JDK 17, runs real JVM JUnit tests, builds R8-minified signed Release APK,
    verifies signature via apksigner, and exports out/launcher.apk + out/apk-sha256.txt.
#>
param(
    [switch]$SkipTests,
    [switch]$RebuildTiles
)

$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
Push-Location $ProjectRoot

function Test-IsJdk17([string]$JdkDir) {
    if (-not $JdkDir) { return $false }
    $javaExe = Join-Path $JdkDir "bin\java.exe"
    if (-not (Test-Path $javaExe)) { return $false }
    try {
        $prevPref = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $verOut = (& $javaExe -version 2>&1) -join "`n"
        $ErrorActionPreference = $prevPref
        return ($verOut -match 'version "17(\.|")')
    } catch {
        return $false
    }
}

function Find-Jdk17([string]$Root) {
    $candidates = New-Object System.Collections.Generic.List[string]
    if ($env:JAVA_HOME) { $candidates.Add($env:JAVA_HOME) }
    $candidates.Add((Join-Path $Root ".jdk"))

    $globRoots = @(
        "C:\Program Files\Eclipse Adoptium\jdk-17*",
        "C:\Program Files\Java\jdk-17*",
        "C:\Program Files\Microsoft\jdk-17*",
        "C:\Program Files\Zulu\zulu-17*",
        "C:\Program Files\BellSoft\*17*",
        "C:\Program Files\Android\Android Studio\jbr",
        "$env:LOCALAPPDATA\Programs\Eclipse Adoptium\jdk-17*"
    )
    foreach ($pattern in $globRoots) {
        if ($pattern) {
            Get-Item -Path $pattern -ErrorAction SilentlyContinue | ForEach-Object {
                $candidates.Add($_.FullName)
            }
        }
    }

    $whereJava = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($whereJava -and $whereJava.Source) {
        $parentBin = Split-Path -Parent $whereJava.Source
        $parentHome = Split-Path -Parent $parentBin
        if ($parentHome) { $candidates.Add($parentHome) }
    }

    foreach ($cand in ($candidates | Select-Object -Unique)) {
        if (Test-IsJdk17 $cand) {
            return $cand
        }
    }
    return $null
}

try {
    $Jdk17 = Find-Jdk17 $ProjectRoot
    if (-not $Jdk17) {
        throw "JDK 17 is required by Gradle 8.11.1 / AGP 8.7.3, but no JDK 17 installation was found. Install Temurin JDK 17 or set JAVA_HOME."
    }
    $env:JAVA_HOME = $Jdk17
    $env:Path = "$Jdk17\bin;$env:Path"
    Write-Host "[JDK] Using JAVA_HOME=$env:JAVA_HOME" -ForegroundColor Cyan

    if ($RebuildTiles) {
        Write-Host "[MAPS] Rebuilding assets/map/siberia_base.mbtiles..." -ForegroundColor Cyan
        node scripts/build_siberia_mbtiles.mjs
        if ($LASTEXITCODE -ne 0) { throw "build_siberia_mbtiles.mjs failed" }
    }

    if (-not (Test-Path "app\src\main\assets\map\siberia_base.mbtiles")) {
        throw "Missing app\src\main\assets\map\siberia_base.mbtiles. Run with -RebuildTiles."
    }

    $gradleTasks = @()
    if (-not $SkipTests) {
        $gradleTasks += "testDebugUnitTest"
    }
    $gradleTasks += "assembleRelease"

    Write-Host "[GRADLE] Running: .\gradlew.bat $($gradleTasks -join ' ')" -ForegroundColor Cyan
    & .\gradlew.bat @gradleTasks --console=plain
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle build failed with exit code $LASTEXITCODE"
    }

    $ReleaseApk = Join-Path $ProjectRoot "app\build\outputs\apk\release\app-release.apk"
    if (-not (Test-Path $ReleaseApk)) {
        throw "Expected release APK not found at $ReleaseApk"
    }

    $OutDir = Join-Path $ProjectRoot "out"
    New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
    $OutApk = Join-Path $OutDir "launcher.apk"
    Copy-Item -Path $ReleaseApk -Destination $OutApk -Force

    # Verify APK signature with apksigner (search local .android-sdk, ANDROID_HOME, ANDROID_SDK_ROOT)
    $apksignerCandidates = @(
        (Join-Path $ProjectRoot ".android-sdk\build-tools\34.0.0\apksigner.bat"),
        $(if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME "build-tools\34.0.0\apksigner.bat" }),
        $(if ($env:ANDROID_SDK_ROOT) { Join-Path $env:ANDROID_SDK_ROOT "build-tools\34.0.0\apksigner.bat" })
    ) | Where-Object { $_ -and (Test-Path $_) }
    $ApkSigner = $apksignerCandidates | Select-Object -First 1
    if (-not $ApkSigner) {
        throw "apksigner.bat not found in .android-sdk or ANDROID_HOME; cannot verify APK signature."
    }
    Write-Host "[SIGN] Verifying APK signature..." -ForegroundColor Cyan
    & $ApkSigner verify --min-sdk-version 21 --verbose --print-certs $OutApk
    if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed!" }

    $HashObj = Get-FileHash -Path $OutApk -Algorithm SHA256
    $HashLower = $HashObj.Hash.ToLowerInvariant()
    $SizeBytes = (Get-Item $OutApk).Length
    $SizeMiB = [Math]::Round($SizeBytes / 1MB, 2)

    $HashFile = Join-Path $OutDir "apk-sha256.txt"
    "$HashLower  launcher.apk" | Out-File -FilePath $HashFile -Encoding ascii -NoNewline

    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Green
    Write-Host "  DRIVEDECK OS 3.0 BUILD SUCCEEDED" -ForegroundColor Green
    Write-Host "  APK  : $OutApk" -ForegroundColor Green
    Write-Host "  Size : $SizeBytes bytes ($SizeMiB MiB)" -ForegroundColor Green
    Write-Host "  SHA256: $HashLower" -ForegroundColor Green
    Write-Host "============================================================" -ForegroundColor Green
}
finally {
    Pop-Location
}
