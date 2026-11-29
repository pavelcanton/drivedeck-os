<#
.SYNOPSIS
    Clean reproducible build & verification script for DriveDeck OS 3.0 (Kotlin + Jetpack Compose).
    Auto-detects JDK 17, runs real JVM JUnit tests, builds R8-minified signed Release APK,
    verifies signature via apksigner.jar BEFORE staging out/launcher.apk + out/apk-sha256.txt.
#>
param(
    [switch]$SkipTests,
    [switch]$RebuildTiles
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Test-IsJdk17 {
    param(
        [AllowEmptyString()][AllowNull()][string]$JdkDir
    )
    if ([string]::IsNullOrWhiteSpace($JdkDir)) { return $false }
    $trimmed = $JdkDir.Trim()
    $javaExe = Join-Path $trimmed "bin\java.exe"
    $javacExe = Join-Path $trimmed "bin\javac.exe"
    if ((-not (Test-Path -LiteralPath $javaExe -PathType Leaf)) -or
        (-not (Test-Path -LiteralPath $javacExe -PathType Leaf))) {
        return $false
    }
    $prevPref = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        $verOut = (& $javaExe -version 2>&1) -join "`n"
        if ($LASTEXITCODE -ne 0) {
            return $false
        }
        return ($verOut -match 'version "17(\.|")')
    } catch {
        return $false
    } finally {
        $ErrorActionPreference = $prevPref
    }
}

function Find-Jdk17 {
    param(
        [Parameter(Mandatory = $true)][string]$Root
    )
    $candidates = New-Object System.Collections.Generic.List[string]
    $seen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)

    $addCandidate = {
        param([string]$CandidateDir)
        if ([string]::IsNullOrWhiteSpace($CandidateDir)) { return }
        $norm = $CandidateDir.Trim()
        if ($seen.Add($norm)) {
            $candidates.Add($norm)
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($env:DRIVEDECK_JDK17_HOME)) {
        & $addCandidate $env:DRIVEDECK_JDK17_HOME
    }
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        & $addCandidate $env:JAVA_HOME
    }
    & $addCandidate (Join-Path $Root ".jdk")

    $scanSpecs = @(
        @{ Base = "C:\Program Files\Eclipse Adoptium"; Pattern = "jdk-17*" },
        @{ Base = "C:\Program Files\Java";             Pattern = "jdk-17*" },
        @{ Base = "C:\Program Files\Microsoft";        Pattern = "jdk-17*" },
        @{ Base = "C:\Program Files\Zulu";             Pattern = "zulu-17*" },
        @{ Base = "C:\Program Files\Amazon Corretto";  Pattern = "jdk17*" },
        @{ Base = "C:\Program Files\BellSoft";         Pattern = "*17*" }
    )
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        $scanSpecs += @{ Base = (Join-Path $env:LOCALAPPDATA.Trim() "Programs\Eclipse Adoptium"); Pattern = "jdk-17*" }
    }
    foreach ($spec in $scanSpecs) {
        if (Test-Path -LiteralPath $spec.Base -PathType Container) {
            try {
                foreach ($dir in [System.IO.Directory]::GetDirectories($spec.Base, $spec.Pattern)) {
                    & $addCandidate $dir
                }
            } catch {
                Write-Verbose ("Ignoring inaccessible JDK directory '{0}': {1}" -f $spec.Base, $_.Exception.Message)
            }
        }
    }

    $studioJbr = "C:\Program Files\Android\Android Studio\jbr"
    if (Test-Path -LiteralPath $studioJbr -PathType Container) {
        & $addCandidate $studioJbr
    }

    $whereJava = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($whereJava -and $whereJava.Source) {
        $parentBin = Split-Path -Parent $whereJava.Source
        $parentHome = Split-Path -Parent $parentBin
        if ($parentHome) { & $addCandidate $parentHome }
    }

    foreach ($cand in $candidates) {
        if (Test-IsJdk17 -JdkDir $cand) {
            return $cand
        }
    }
    return $null
}

function Find-ApkSignerJar {
    param(
        [Parameter(Mandatory = $true)][string]$Root
    )
    $sdkRoots = New-Object System.Collections.Generic.List[string]
    $seenRoots = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)

    $addSdkRoot = {
        param([string]$SdkPath)
        if ([string]::IsNullOrWhiteSpace($SdkPath)) { return }
        $trimmed = $SdkPath.Trim()
        if ($seenRoots.Add($trimmed)) {
            $sdkRoots.Add($trimmed)
        }
    }

    & $addSdkRoot (Join-Path $Root ".android-sdk")
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
        & $addSdkRoot $env:ANDROID_HOME
    }
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) {
        & $addSdkRoot $env:ANDROID_SDK_ROOT
    }

    $found = New-Object System.Collections.Generic.List[object]
    foreach ($sdk in $sdkRoots) {
        $btRoot = Join-Path $sdk "build-tools"
        if (-not (Test-Path -LiteralPath $btRoot -PathType Container)) { continue }
        $verDirs = @(Get-ChildItem -LiteralPath $btRoot -Directory -ErrorAction SilentlyContinue)
        foreach ($vd in $verDirs) {
            $jarPath = Join-Path $vd.FullName "lib\apksigner.jar"
            if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) { continue }
            $verToken = ($vd.Name -split '-')[0]
            [System.Version]$parsedVer = $null
            if (-not [System.Version]::TryParse($verToken, [ref]$parsedVer)) {
                $parsedVer = New-Object System.Version(0, 0, 0, 0)
            }
            $isStable = ($vd.Name -notmatch '-')
            $found.Add([PSCustomObject]@{
                Version  = $parsedVer
                IsStable = $isStable
                JarPath  = [System.IO.Path]::GetFullPath($jarPath)
            })
        }
    }

    if ($found.Count -eq 0) {
        return $null
    }
    $best = $found | Sort-Object -Property @{ Expression = { $_.Version }; Descending = $true }, @{ Expression = { $_.IsStable }; Descending = $true } | Select-Object -First 1
    return $best.JarPath
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$ProjectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$origJavaHome = $env:JAVA_HOME
$origPath = $env:Path
$origErrorActionPref = $ErrorActionPreference

Push-Location -LiteralPath $ProjectRoot
try {
    $Jdk17 = Find-Jdk17 -Root $ProjectRoot
    if (-not $Jdk17) {
        throw "JDK 17 is required by Gradle 8.11.1 / AGP 8.7.3, but no JDK 17 installation was found. Install Temurin JDK 17 or set DRIVEDECK_JDK17_HOME / JAVA_HOME."
    }
    $env:JAVA_HOME = $Jdk17
    $env:Path = "$Jdk17\bin;$origPath"
    $javaExe = Join-Path $Jdk17 "bin\java.exe"
    Write-Host "[JDK] Using JAVA_HOME=$env:JAVA_HOME" -ForegroundColor Cyan

    if ($RebuildTiles) {
        Write-Host "[MAPS] Rebuilding assets/map/siberia_base.mbtiles..." -ForegroundColor Cyan
        $prevEap = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            & node "scripts/build_siberia_mbtiles.mjs"
            $nodeExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        if ($nodeExit -ne 0) {
            throw "build_siberia_mbtiles.mjs failed with exit code $nodeExit"
        }
    }

    $mbtilesPath = Join-Path $ProjectRoot "app\src\main\assets\map\siberia_base.mbtiles"
    if (-not (Test-Path -LiteralPath $mbtilesPath -PathType Leaf)) {
        throw "Missing app\src\main\assets\map\siberia_base.mbtiles. Run with -RebuildTiles."
    }

    $gradleTasks = @()
    if (-not $SkipTests) {
        $gradleTasks += "testDebugUnitTest"
    }
    $gradleTasks += "assembleRelease"

    Write-Host "[GRADLE] Running: .\gradlew.bat $($gradleTasks -join ' ')" -ForegroundColor Cyan
    $gradlewPath = Join-Path $ProjectRoot "gradlew.bat"
    $prevEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        & $gradlewPath @gradleTasks --console=plain
        $gradleExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($gradleExit -ne 0) {
        throw "Gradle build failed with exit code $gradleExit"
    }

    $ReleaseApk = Join-Path $ProjectRoot "app\build\outputs\apk\release\app-release.apk"
    if (-not (Test-Path -LiteralPath $ReleaseApk -PathType Leaf)) {
        throw "Expected release APK not found at $ReleaseApk"
    }

    # Verify Release APK signature BEFORE touching out\launcher.apk or out\apk-sha256.txt
    $ApkSignerJar = Find-ApkSignerJar -Root $ProjectRoot
    if (-not $ApkSignerJar) {
        throw "apksigner.jar not found in .android-sdk, ANDROID_HOME, or ANDROID_SDK_ROOT build-tools; cannot verify APK signature."
    }
    Write-Host "[SIGN] Verifying release APK signature via $ApkSignerJar ..." -ForegroundColor Cyan
    $prevEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        & $javaExe -jar $ApkSignerJar verify --min-sdk-version 21 --verbose --print-certs $ReleaseApk
        $verifyExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($verifyExit -ne 0) {
        throw "apksigner verify failed with exit code $verifyExit! Existing out\launcher.apk was NOT modified."
    }

    # Atomically stage & replace out\launcher.apk and UTF-8 no-BOM out\apk-sha256.txt
    $OutDir = Join-Path $ProjectRoot "out"
    [System.IO.Directory]::CreateDirectory($OutDir) | Out-Null
    $OutApk = Join-Path $OutDir "launcher.apk"
    $TmpOutApk = "{0}.{1}.{2}.tmp" -f $OutApk, $PID, ([guid]::NewGuid().ToString('N'))
    try {
        [System.IO.File]::Copy($ReleaseApk, $TmpOutApk, $true)
        if (Test-Path -LiteralPath $OutApk -PathType Leaf) {
            [System.IO.File]::Replace($TmpOutApk, $OutApk, [NullString]::Value)
        } else {
            [System.IO.File]::Move($TmpOutApk, $OutApk)
        }
    } catch {
        if (Test-Path -LiteralPath $TmpOutApk -PathType Leaf) {
            try { [System.IO.File]::Delete($TmpOutApk) } catch { Write-Verbose ("Failed to clean temp APK: {0}" -f $_.Exception.Message) }
        }
        throw
    }

    $HashObj = Get-FileHash -LiteralPath $OutApk -Algorithm SHA256
    $HashLower = $HashObj.Hash.ToLowerInvariant()
    $SizeBytes = (Get-Item -LiteralPath $OutApk).Length
    $SizeMiB = [Math]::Round($SizeBytes / 1MB, 2)

    $HashFile = Join-Path $OutDir "apk-sha256.txt"
    $TmpHashFile = "{0}.{1}.{2}.tmp" -f $HashFile, $PID, ([guid]::NewGuid().ToString('N'))
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    try {
        [System.IO.File]::WriteAllText($TmpHashFile, ("{0}  launcher.apk`n" -f $HashLower), $utf8NoBom)
        if (Test-Path -LiteralPath $HashFile -PathType Leaf) {
            [System.IO.File]::Replace($TmpHashFile, $HashFile, [NullString]::Value)
        } else {
            [System.IO.File]::Move($TmpHashFile, $HashFile)
        }
    } catch {
        if (Test-Path -LiteralPath $TmpHashFile -PathType Leaf) {
            try { [System.IO.File]::Delete($TmpHashFile) } catch { Write-Verbose ("Failed to clean temp SHA file: {0}" -f $_.Exception.Message) }
        }
        throw
    }

    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Green
    Write-Host "  DRIVEDECK OS 3.0 BUILD SUCCEEDED" -ForegroundColor Green
    Write-Host "  APK  : $OutApk" -ForegroundColor Green
    Write-Host "  Size : $SizeBytes bytes ($SizeMiB MiB)" -ForegroundColor Green
    Write-Host "  SHA256: $HashLower" -ForegroundColor Green
    Write-Host "============================================================" -ForegroundColor Green
}
finally {
    $env:JAVA_HOME = $origJavaHome
    $env:Path = $origPath
    $ErrorActionPreference = $origErrorActionPref
    Pop-Location
}
