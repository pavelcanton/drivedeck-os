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
$script:DefaultExpectedCertSha256 = "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"

function Get-EffectiveExpectedCertSha256 {
    param(
        [AllowEmptyString()][AllowNull()][string]$EnvOverride = $env:DRIVEDECK_EXPECTED_CERT_SHA256
    )
    if (-not [string]::IsNullOrWhiteSpace($EnvOverride)) {
        return $EnvOverride.Trim()
    }
    return $script:DefaultExpectedCertSha256
}

function Test-SafeBuildPath {
    param(
        [AllowEmptyString()][AllowNull()][string]$Path
    )
    if ([string]::IsNullOrWhiteSpace($Path)) { return $false }
    if ($Path -match '[\x00-\x1F\x7F]') { return $false }
    $trimmed = $Path.Trim().Trim('"')
    if ([string]::IsNullOrWhiteSpace($trimmed)) { return $false }
    if ($trimmed -match '^(?:\\\\|//)') { return $false }
    if ($trimmed -match '^[A-Za-z]:(?![\\/])') { return $false }
    $afterDrive = if ($trimmed -match '^[A-Za-z]:') { $trimmed.Substring(2) } else { $trimmed }
    if ($afterDrive.IndexOf(':') -ge 0) { return $false }
    try {
        $resolved = [System.IO.Path]::GetFullPath($trimmed)
    } catch {
        return $false
    }
    $cur = $resolved
    while (-not [string]::IsNullOrWhiteSpace($cur)) {
        if ([System.IO.File]::Exists($cur) -or [System.IO.Directory]::Exists($cur)) {
            $attrs = [System.IO.File]::GetAttributes($cur)
            if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                return $false
            }
        }
        $parent = [System.IO.Path]::GetDirectoryName($cur)
        if ([string]::IsNullOrWhiteSpace($parent) -or ($parent -eq $cur)) {
            break
        }
        $cur = $parent
    }
    return $true
}

function Test-IsJdk17 {
    param(
        [AllowEmptyString()][AllowNull()][string]$JdkDir
    )
    if ([string]::IsNullOrWhiteSpace($JdkDir)) { return $false }
    $trimmed = $JdkDir.Trim().Trim('"')
    if (-not (Test-SafeBuildPath -Path $trimmed)) { return $false }
    $javaExe = Join-Path $trimmed "bin\java.exe"
    $javacExe = Join-Path $trimmed "bin\javac.exe"
    if ((-not (Test-Path -LiteralPath $javaExe -PathType Leaf)) -or
        (-not (Test-Path -LiteralPath $javacExe -PathType Leaf))) {
        return $false
    }
    if ((-not (Test-SafeBuildPath -Path $javaExe)) -or (-not (Test-SafeBuildPath -Path $javacExe))) {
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
        $norm = $CandidateDir.Trim().Trim('"')
        if (-not (Test-SafeBuildPath -Path $norm)) { return }
        $fullNorm = [System.IO.Path]::GetFullPath($norm)
        if ($seen.Add($fullNorm)) {
            $candidates.Add($fullNorm)
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($env:DRIVEDECK_JDK17_HOME)) {
        & $addCandidate $env:DRIVEDECK_JDK17_HOME
    }
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        & $addCandidate $env:JAVA_HOME
    }
    & $addCandidate (Join-Path $Root ".jdk")

    $progFiles = if (-not [string]::IsNullOrWhiteSpace($env:ProgramFiles)) {
        $env:ProgramFiles.Trim().Trim('"')
    } else {
        "C:\Program Files"
    }

    $scanSpecs = @(
        @{ Base = (Join-Path $progFiles "Eclipse Adoptium"); Pattern = "jdk-17*" },
        @{ Base = (Join-Path $progFiles "Java");             Pattern = "jdk-17*" },
        @{ Base = (Join-Path $progFiles "Microsoft");        Pattern = "jdk-17*" },
        @{ Base = (Join-Path $progFiles "Zulu");             Pattern = "zulu-17*" },
        @{ Base = (Join-Path $progFiles "Amazon Corretto");  Pattern = "jdk17*" },
        @{ Base = (Join-Path $progFiles "BellSoft");         Pattern = "*17*" }
    )
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        $scanSpecs += @{ Base = (Join-Path $env:LOCALAPPDATA.Trim().Trim('"') "Programs\Eclipse Adoptium"); Pattern = "jdk-17*" }
    }
    foreach ($spec in $scanSpecs) {
        if ((Test-SafeBuildPath -Path $spec.Base) -and (Test-Path -LiteralPath $spec.Base -PathType Container)) {
            try {
                $dirs = @([System.IO.Directory]::GetDirectories($spec.Base, $spec.Pattern) | Sort-Object -Descending)
                foreach ($dir in $dirs) {
                    & $addCandidate $dir
                }
            } catch {
                Write-Verbose ("Ignoring inaccessible JDK directory '{0}': {1}" -f $spec.Base, $_.Exception.Message)
            }
        }
    }

    $studioJbr = Join-Path $progFiles "Android\Android Studio\jbr"
    if ((Test-SafeBuildPath -Path $studioJbr) -and (Test-Path -LiteralPath $studioJbr -PathType Container)) {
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
        $trimmed = $SdkPath.Trim().Trim('"')
        if (-not (Test-SafeBuildPath -Path $trimmed)) { return }
        $fullRoot = [System.IO.Path]::GetFullPath($trimmed)
        if ($seenRoots.Add($fullRoot)) {
            $sdkRoots.Add($fullRoot)
        }
    }

    & $addSdkRoot (Join-Path $Root ".android-sdk")
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
        & $addSdkRoot $env:ANDROID_HOME
    }
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) {
        & $addSdkRoot $env:ANDROID_SDK_ROOT
    }
    $localPropsPath = Join-Path $Root "local.properties"
    if ((Test-SafeBuildPath -Path $localPropsPath) -and (Test-Path -LiteralPath $localPropsPath -PathType Leaf)) {
        foreach ($propLine in (Get-Content -LiteralPath $localPropsPath -ErrorAction SilentlyContinue)) {
            if ($propLine -match '^\s*sdk\.dir\s*[=:]\s*(.+?)\s*$') {
                $unescapedSdk = [System.Text.RegularExpressions.Regex]::Replace($Matches[1], '\\(.)', '$1')
                & $addSdkRoot $unescapedSdk
                break
            }
        }
    }
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        & $addSdkRoot (Join-Path $env:LOCALAPPDATA.Trim().Trim('"') "Android\Sdk")
    }

    $found = New-Object System.Collections.Generic.List[object]
    $sdkRootIdx = 0
    foreach ($sdk in $sdkRoots) {
        $btRoot = Join-Path $sdk "build-tools"
        if ((-not (Test-SafeBuildPath -Path $btRoot)) -or (-not (Test-Path -LiteralPath $btRoot -PathType Container))) {
            $sdkRootIdx++
            continue
        }
        $verDirs = @(Get-ChildItem -LiteralPath $btRoot -Directory -ErrorAction SilentlyContinue)
        foreach ($vd in $verDirs) {
            $jarPath = Join-Path $vd.FullName "lib\apksigner.jar"
            if ((-not (Test-SafeBuildPath -Path $jarPath)) -or (-not (Test-Path -LiteralPath $jarPath -PathType Leaf))) { continue }
            $verToken = ($vd.Name -split '-')[0]
            [System.Version]$parsedVer = $null
            if (-not [System.Version]::TryParse($verToken, [ref]$parsedVer)) {
                $parsedVer = New-Object System.Version(0, 0, 0, 0)
            }
            $isStable = ($vd.Name -notmatch '-')
            $found.Add([PSCustomObject]@{
                Version   = $parsedVer
                IsStable  = $isStable
                RootIndex = $sdkRootIdx
                JarPath   = [System.IO.Path]::GetFullPath($jarPath)
            })
        }
        $sdkRootIdx++
    }

    if ($found.Count -eq 0) {
        return $null
    }
    $best = $found | Sort-Object -Property @{ Expression = { $_.IsStable }; Descending = $true }, @{ Expression = { $_.Version }; Descending = $true }, @{ Expression = { $_.RootIndex }; Ascending = $true } | Select-Object -First 1
    return $best.JarPath
}

function Assert-ApkSignerCertPin {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$VerifyOutput,
        [AllowEmptyString()][AllowNull()][string]$ExpectedSha256 = ""
    )
    $parsedSha = ""
    if ($VerifyOutput -match '(?mi)Signer\s+#1\s+certificate\s+SHA-256\s+digest:\s*([0-9a-fA-F]{64})\b') {
        $parsedSha = $Matches[1].ToLowerInvariant()
    }
    if (-not [string]::IsNullOrWhiteSpace($ExpectedSha256)) {
        $expectedClean = $ExpectedSha256.Trim().ToLowerInvariant() -replace ':', ''
        if ($expectedClean -notmatch '^[0-9a-f]{64}\z') {
            throw ("DRIVEDECK_EXPECTED_CERT_SHA256 is not a valid 64-hex SHA-256 fingerprint: '{0}'" -f $ExpectedSha256)
        }
        if ([string]::IsNullOrEmpty($parsedSha)) {
            throw "apksigner output did not include 'Signer #1 certificate SHA-256 digest'; cannot enforce DRIVEDECK_EXPECTED_CERT_SHA256."
        }
        if ($parsedSha -cne $expectedClean) {
            throw ("Signing certificate SHA-256 pin mismatch! Expected '{0}', got '{1}'." -f $expectedClean, $parsedSha)
        }
    }
    return $parsedSha
}

function Move-FileAtomicWithRetry {
    param(
        [Parameter(Mandatory = $true)][string]$SourcePath,
        [Parameter(Mandatory = $true)][string]$DestinationPath
    )
    $maxAttempts = 3
    for ($attempt = 1; $attempt -le $maxAttempts; $attempt++) {
        try {
            if (Test-Path -LiteralPath $DestinationPath -PathType Leaf) {
                [System.IO.File]::Replace($SourcePath, $DestinationPath, [NullString]::Value)
            } else {
                try {
                    [System.IO.File]::Move($SourcePath, $DestinationPath)
                } catch [System.IO.IOException] {
                    if (Test-Path -LiteralPath $DestinationPath -PathType Leaf) {
                        [System.IO.File]::Replace($SourcePath, $DestinationPath, [NullString]::Value)
                    } else {
                        throw
                    }
                }
            }
            return
        } catch [System.IO.IOException], [System.UnauthorizedAccessException] {
            if ($attempt -ge $maxAttempts) {
                throw
            }
            Start-Sleep -Milliseconds 100
        }
    }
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
        $gradleTasks += "testReleaseUnitTest"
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
    # Note: --min-sdk-version 21 enforces V1 (JAR) + V2 + V3 signature verification required by YT5760B Android 9 Pie OEM installer.
    $ApkSignerJar = Find-ApkSignerJar -Root $ProjectRoot
    if (-not $ApkSignerJar) {
        throw "apksigner.jar not found in .android-sdk, ANDROID_HOME, ANDROID_SDK_ROOT, local.properties, or LOCALAPPDATA build-tools; cannot verify APK signature."
    }
    Write-Host "[SIGN] Verifying release APK signature via $ApkSignerJar ..." -ForegroundColor Cyan
    $prevEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        $verifyRaw = & $javaExe -jar $ApkSignerJar verify --min-sdk-version 21 --verbose --print-certs $ReleaseApk 2>&1
        $verifyExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    $verifyText = ($verifyRaw | ForEach-Object { $_.ToString() }) -join "`n"
    if (-not [string]::IsNullOrWhiteSpace($verifyText)) {
        Write-Host $verifyText
    }
    if ($verifyExit -ne 0) {
        throw "apksigner verify failed with exit code $verifyExit! Existing out\launcher.apk was NOT modified."
    }
    $expectedCertPin = Get-EffectiveExpectedCertSha256 -EnvOverride $env:DRIVEDECK_EXPECTED_CERT_SHA256
    $certSha256 = Assert-ApkSignerCertPin -VerifyOutput $verifyText -ExpectedSha256 $expectedCertPin
    if (-not [string]::IsNullOrEmpty($certSha256)) {
        Write-Host "[SIGN] Verified Signer #1 cert SHA-256: $certSha256" -ForegroundColor Green
    }

    # Atomically stage BOTH out\launcher.apk and out\apk-sha256.txt before replacing either target
    $OutDir = Join-Path $ProjectRoot "out"
    [System.IO.Directory]::CreateDirectory($OutDir) | Out-Null
    $OutApk = Join-Path $OutDir "launcher.apk"
    $HashFile = Join-Path $OutDir "apk-sha256.txt"
    $TmpOutApk = "{0}.{1}.{2}.tmp" -f $OutApk, $PID, ([guid]::NewGuid().ToString('N'))
    $TmpHashFile = "{0}.{1}.{2}.tmp" -f $HashFile, $PID, ([guid]::NewGuid().ToString('N'))
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    try {
        [System.IO.File]::Copy($ReleaseApk, $TmpOutApk, $true)
        $HashObj = Get-FileHash -LiteralPath $TmpOutApk -Algorithm SHA256
        $HashLower = $HashObj.Hash.ToLowerInvariant()
        $SizeBytes = (Get-Item -LiteralPath $TmpOutApk).Length
        $SizeMiB = [Math]::Round($SizeBytes / 1MB, 2)
        [System.IO.File]::WriteAllText($TmpHashFile, ("{0}  launcher.apk`n" -f $HashLower), $utf8NoBom)

        Move-FileAtomicWithRetry -SourcePath $TmpOutApk -DestinationPath $OutApk
        Move-FileAtomicWithRetry -SourcePath $TmpHashFile -DestinationPath $HashFile
    } catch {
        foreach ($tmpFile in @($TmpOutApk, $TmpHashFile)) {
            if (Test-Path -LiteralPath $tmpFile -PathType Leaf) {
                try { [System.IO.File]::Delete($tmpFile) } catch { Write-Verbose ("Failed to clean temp file '{0}': {1}" -f $tmpFile, $_.Exception.Message) }
            }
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
