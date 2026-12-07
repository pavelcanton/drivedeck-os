<#
.SYNOPSIS
    Clean reproducible build & verification script for DriveDeck OS 3.0.4 (Kotlin + Jetpack Compose).
    Auto-detects JDK 17, runs real JVM JUnit tests, builds R8-minified signed Release APK,
    verifies signature via apksigner.jar BEFORE staging out/launcher.apk + out/apk-sha256.txt.
.PARAMETER SkipTests
    Skip JVM unit test execution and build only the signed Release APK (not recommended for release builds).
.PARAMETER RebuildTiles
    Rebuild bundled Siberia offline MBTiles archive before assembling the APK (requires DRIVEDECK_TILE_URL or local cache).
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\build.ps1
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -SkipTests
#>
[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]
param(
    [switch]$SkipTests,
    [switch]$RebuildTiles
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
$script:DefaultExpectedCertSha256 = "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"

function Test-SafeBuildPath {
    param(
        [AllowEmptyString()][AllowNull()][string]$Path
    )
    if ([string]::IsNullOrWhiteSpace($Path)) { return $false }
    if ($Path -match '[\x00-\x1F\x7F]') { return $false }
    $trimmed = $Path.Trim()
    while ($trimmed.Length -ge 2 -and $trimmed.StartsWith('"') -and $trimmed.EndsWith('"')) {
        $trimmed = $trimmed.Substring(1, $trimmed.Length - 2).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($trimmed)) { return $false }
    if ($trimmed.IndexOf('"') -ge 0) { return $false }
    if ($trimmed -match '^[\\/]{2}') { return $false }
    if ($trimmed -match '^[A-Za-z]:(?![\\/])') { return $false }
    $afterDrive = if ($trimmed -match '^[A-Za-z]:') { $trimmed.Substring(2) } else { $trimmed }
    if ($afterDrive.IndexOf(':') -ge 0) { return $false }

    foreach ($seg in ($afterDrive -split '[\\/]')) {
        if ([string]::IsNullOrEmpty($seg)) { continue }
        $dotIdx = $seg.IndexOf('.')
        $baseName = if ($dotIdx -ge 0) { $seg.Substring(0, $dotIdx) } else { $seg }
        if ($baseName.TrimEnd(' ') -match '^(?i:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])\z') {
            return $false
        }
    }

    $candidateForFull = if ([System.IO.Path]::IsPathRooted($trimmed)) {
        $trimmed
    } else {
        Join-Path (Get-Location).ProviderPath $trimmed
    }
    try {
        $resolved = [System.IO.Path]::GetFullPath($candidateForFull)
    } catch {
        return $false
    }
    if ($resolved -match '^[\\/]{2}') { return $false }
    if ($resolved -notmatch '^[A-Za-z]:\\') { return $false }
    foreach ($seg in ($resolved.Substring(3) -split '[\\/]')) {
        if ([string]::IsNullOrEmpty($seg)) { continue }
        $dotIdx = $seg.IndexOf('.')
        $baseName = if ($dotIdx -ge 0) { $seg.Substring(0, $dotIdx) } else { $seg }
        if ($baseName.TrimEnd(' ') -match '^(?i:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])\z') {
            return $false
        }
    }

    $cur = $resolved
    while (-not [string]::IsNullOrWhiteSpace($cur)) {
        if ([System.IO.File]::Exists($cur) -or [System.IO.Directory]::Exists($cur)) {
            try {
                $attrs = [System.IO.File]::GetAttributes($cur)
            } catch {
                return $false
            }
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

function Get-JavaPropertiesValue {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $true)][string]$Key
    )
    if ((-not (Test-SafeBuildPath -Path $FilePath)) -or (-not (Test-Path -LiteralPath $FilePath -PathType Leaf))) {
        return $null
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false, $false)
    try {
        $rawText = [System.IO.File]::ReadAllText($FilePath, $utf8NoBom)
    } catch {
        return $null
    }
    if ($rawText.Length -gt 0 -and $rawText[0] -eq [char]0xFEFF) {
        $rawText = $rawText.Substring(1)
    }
    $escapedKey = [System.Text.RegularExpressions.Regex]::Escape($Key)
    $pattern = '^\s*' + $escapedKey + '\s*[=:]\s*(.*)$'
    $lastRawVal = $null
    foreach ($line in ($rawText -split '\r?\n')) {
        if ($line -match '^\s*[#!]') { continue }
        if ($line -match $pattern) {
            $lastRawVal = $Matches[1].Trim()
        }
    }
    if ($null -eq $lastRawVal) {
        return $null
    }
    $unescaped = [System.Text.RegularExpressions.Regex]::Replace(
        $lastRawVal,
        '\\(?:u([0-9a-fA-F]{4})|([tnrf])|(.))',
        {
            param($m)
            if ($m.Groups[1].Success) {
                return [string][char][Convert]::ToInt32($m.Groups[1].Value, 16)
            }
            if ($m.Groups[2].Success) {
                switch ($m.Groups[2].Value) {
                    't' { return "`t" }
                    'n' { return "`n" }
                    'r' { return "`r" }
                    'f' { return "`f" }
                }
            }
            return $m.Groups[3].Value
        }
    )
    return $unescaped
}

function Get-EffectiveExpectedCertSha256 {
    param(
        [AllowEmptyString()][AllowNull()][string]$EnvOverride = $env:DRIVEDECK_EXPECTED_CERT_SHA256,
        [AllowEmptyString()][AllowNull()][string]$Root = ""
    )
    if (-not [string]::IsNullOrWhiteSpace($EnvOverride)) {
        return $EnvOverride.Trim()
    }
    if (-not [string]::IsNullOrWhiteSpace($Root)) {
        $localPropsPath = Join-Path $Root "local.properties"
        $propPin = Get-JavaPropertiesValue -FilePath $localPropsPath -Key "DRIVEDECK_EXPECTED_CERT_SHA256"
        if (-not [string]::IsNullOrWhiteSpace($propPin)) {
            return $propPin.Trim()
        }
    }
    return $script:DefaultExpectedCertSha256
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
        return ($verOut -match 'version "17(?:[.\-+_]|")')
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
                $dirs = @(
                    [System.IO.Directory]::GetDirectories($spec.Base, $spec.Pattern) |
                        Sort-Object -Property @{
                            Expression = {
                                $leaf = Split-Path -Leaf $_
                                [System.Text.RegularExpressions.Regex]::Replace($leaf, '\d+', { param($m) $m.Value.PadLeft(10, '0') })
                            }
                            Descending = $true
                        }
                )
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
    $propSdkDir = Get-JavaPropertiesValue -FilePath $localPropsPath -Key "sdk.dir"
    if (-not [string]::IsNullOrWhiteSpace($propSdkDir)) {
        & $addSdkRoot $propSdkDir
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
    $lines = $VerifyOutput -split '\r?\n'
    $preDnLines = New-Object System.Collections.Generic.List[string]
    $inDn = $false
    foreach ($ln in $lines) {
        if ($ln -match '^\s*DOES\s+NOT\s+VERIFY\b') {
            throw "apksigner output reported 'DOES NOT VERIFY'; refusing to trust APK signature."
        }
        if ($ln -match '^\s*Verified\s+using\s+v[123]\s+scheme\b[^:]*:\s*(.*?)\s*$') {
            if ($Matches[1] -notmatch '^(?i)true$') {
                throw "apksigner output reported a non-true V1/V2/V3 signature scheme line; refusing to trust APK signature."
            }
        }
        if (-not $inDn -and $ln -match '^\s*Signer\s+#\d+\s+certificate\s+DN:') {
            $inDn = $true
        }
        if (-not $inDn) {
            $preDnLines.Add($ln)
        }
    }
    $preDnHeader = ($preDnLines.ToArray()) -join "`n"

    if ([System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?m)^\s*Verifies\s*$').Count -ne 1) {
        throw "apksigner pre-DN header did not confirm exactly one 'Verifies' line; refusing to trust APK signature."
    }
    if ([System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?mi)^\s*Verified using v1 scheme \(JAR signing\):\s*true\s*$').Count -ne 1) {
        throw "apksigner pre-DN header did not confirm V1 (JAR) signature scheme = true (required by YT5760B Android 9 Pie)."
    }
    if ([System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?mi)^\s*Verified using v2 scheme \(APK Signature Scheme v2\):\s*true\s*$').Count -ne 1) {
        throw "apksigner pre-DN header did not confirm V2 signature scheme = true."
    }
    if ([System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?mi)^\s*Verified using v3 scheme \(APK Signature Scheme v3\):\s*true\s*$').Count -ne 1) {
        throw "apksigner pre-DN header did not confirm V3 signature scheme = true."
    }
    $signerCountMatches = [System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?mi)^\s*Number of signers:\s*(\d+)\s*$')
    if ($signerCountMatches.Count -ne 1 -or $signerCountMatches[0].Groups[1].Value -ne '1') {
        throw "apksigner pre-DN header must confirm exactly 'Number of signers: 1'; refusing multi-signer or ambiguous APK."
    }
    if ($VerifyOutput -match '(?mi)^\s*Signer\s+#(?!1\b)\d+\b') {
        throw "apksigner output reported unexpected additional signer (#2+); refusing multi-signer APK."
    }
    $digestMatches = [System.Text.RegularExpressions.Regex]::Matches(
        $VerifyOutput,
        '(?mi)^\s*Signer\s+#(\d+)\s+certificate\s+SHA-256\s+digest:\s*([0-9a-fA-F]{64})\s*$'
    )
    if ($digestMatches.Count -ne 1 -or $digestMatches[0].Groups[1].Value -ne '1') {
        throw "apksigner output must include exactly one 'Signer #1 certificate SHA-256 digest'; cannot enforce DRIVEDECK_EXPECTED_CERT_SHA256."
    }
    $parsedSha = $digestMatches[0].Groups[2].Value.ToLowerInvariant()

    if (-not [string]::IsNullOrWhiteSpace($ExpectedSha256)) {
        $expectedClean = $ExpectedSha256.Trim().ToLowerInvariant() -replace ':', ''
        if ($expectedClean -notmatch '^[0-9a-f]{64}\z') {
            throw ("DRIVEDECK_EXPECTED_CERT_SHA256 is not a valid 64-hex SHA-256 fingerprint: '{0}'" -f $ExpectedSha256)
        }
        if ($parsedSha -cne $expectedClean) {
            throw (
                "Signing certificate SHA-256 pin mismatch! Expected '{0}', got '{1}'. " +
                "For custom keystores, set DRIVEDECK_EXPECTED_CERT_SHA256 in the environment or local.properties " +
                "(get your fingerprint via: keytool -list -v -keystore keystore/launcher.keystore -alias hulauncher)."
            ) -f $expectedClean, $parsedSha
        }
    }
    return $parsedSha
}

function Move-FileAtomicWithRetry {
    param(
        [Parameter(Mandatory = $true)][string]$SourcePath,
        [Parameter(Mandatory = $true)][string]$DestinationPath
    )
    if (-not (Test-SafeBuildPath -Path $SourcePath)) {
        throw ("Unsafe source path rejected in Move-FileAtomicWithRetry: '{0}'" -f $SourcePath)
    }
    if (-not (Test-SafeBuildPath -Path $DestinationPath)) {
        throw ("Unsafe destination path rejected in Move-FileAtomicWithRetry: '{0}'" -f $DestinationPath)
    }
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

function Publish-StagedBuildArtifact {
    param(
        [Parameter(Mandatory = $true)][string]$OutDir,
        [Parameter(Mandatory = $true)][string]$TmpOutApk,
        [Parameter(Mandatory = $true)][string]$OutApk,
        [Parameter(Mandatory = $true)][string]$TmpHashFile,
        [Parameter(Mandatory = $true)][string]$HashFile
    )
    foreach ($p in @($OutDir, $TmpOutApk, $OutApk, $TmpHashFile, $HashFile)) {
        if (-not (Test-SafeBuildPath -Path $p)) {
            throw ("Unsafe build output path rejected: '{0}'" -f $p)
        }
    }
    $backupApk = "{0}.{1}.{2}.bak" -f $OutApk, $PID, ([guid]::NewGuid().ToString('N'))
    $hadPriorApk = Test-Path -LiteralPath $OutApk -PathType Leaf
    $apkPromoted = $false
    try {
        if ($hadPriorApk) {
            [System.IO.File]::Copy($OutApk, $backupApk, $true)
        }
        Move-FileAtomicWithRetry -SourcePath $TmpOutApk -DestinationPath $OutApk
        $apkPromoted = $true
        Move-FileAtomicWithRetry -SourcePath $TmpHashFile -DestinationPath $HashFile
    } catch {
        if ($apkPromoted) {
            if ($hadPriorApk -and (Test-Path -LiteralPath $backupApk -PathType Leaf)) {
                try {
                    Move-FileAtomicWithRetry -SourcePath $backupApk -DestinationPath $OutApk
                } catch {
                    Write-Verbose ("Failed to restore prior APK '{0}': {1}" -f $backupApk, $_.Exception.Message)
                }
            } elseif ((-not $hadPriorApk) -and (Test-Path -LiteralPath $OutApk -PathType Leaf)) {
                try {
                    [System.IO.File]::Delete($OutApk)
                } catch {
                    Write-Verbose ("Failed to remove orphan APK '{0}': {1}" -f $OutApk, $_.Exception.Message)
                }
            }
        }
        throw
    } finally {
        if (Test-Path -LiteralPath $backupApk -PathType Leaf) {
            try {
                [System.IO.File]::Delete($backupApk)
            } catch {
                Write-Verbose ("Failed to clean backup APK '{0}': {1}" -f $backupApk, $_.Exception.Message)
            }
        }
    }
}
Set-Alias -Name Publish-StagedBuildArtifacts -Value Publish-StagedBuildArtifact

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$ProjectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not $PSCmdlet.ShouldProcess($ProjectRoot, "Build, verify, and stage DriveDeck OS release APK")) {
    return
}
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
            & node "scripts/build_siberia_mbtiles.mjs" --format webp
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

    # Validate out/ paths BEFORE staging, copy release APK to TmpOutApk, then verify + hash TmpOutApk directly
    # (eliminates TOCTOU between apksigner verify and out\launcher.apk promotion).
    $ApkSignerJar = Find-ApkSignerJar -Root $ProjectRoot
    if (-not $ApkSignerJar) {
        throw "apksigner.jar not found in .android-sdk, ANDROID_HOME, ANDROID_SDK_ROOT, local.properties, or LOCALAPPDATA build-tools; cannot verify APK signature."
    }

    $OutDir = Join-Path $ProjectRoot "out"
    $OutApk = Join-Path $OutDir "launcher.apk"
    $HashFile = Join-Path $OutDir "apk-sha256.txt"
    if (-not (Test-SafeBuildPath -Path $OutDir)) {
        throw ("Unsafe output directory rejected: '{0}'" -f $OutDir)
    }
    if (-not (Test-SafeBuildPath -Path $OutApk)) {
        throw ("Unsafe output APK path rejected: '{0}'" -f $OutApk)
    }
    if (-not (Test-SafeBuildPath -Path $HashFile)) {
        throw ("Unsafe output hash path rejected: '{0}'" -f $HashFile)
    }
    [System.IO.Directory]::CreateDirectory($OutDir) | Out-Null

    $TmpOutApk = "{0}.{1}.{2}.tmp" -f $OutApk, $PID, ([guid]::NewGuid().ToString('N'))
    $TmpHashFile = "{0}.{1}.{2}.tmp" -f $HashFile, $PID, ([guid]::NewGuid().ToString('N'))
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    try {
        [System.IO.File]::Copy($ReleaseApk, $TmpOutApk, $true)

        # Note: --min-sdk-version 21 enforces V1 (JAR) + V2 + V3 signature verification required by YT5760B Android 9 Pie OEM installer.
        Write-Host "[SIGN] Verifying staged APK signature via $ApkSignerJar ..." -ForegroundColor Cyan
        $prevEap = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            $verifyRaw = & $javaExe -jar $ApkSignerJar verify --min-sdk-version 21 --verbose --print-certs $TmpOutApk 2>&1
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
        $expectedCertPin = Get-EffectiveExpectedCertSha256 -EnvOverride $env:DRIVEDECK_EXPECTED_CERT_SHA256 -Root $ProjectRoot
        $certSha256 = Assert-ApkSignerCertPin -VerifyOutput $verifyText -ExpectedSha256 $expectedCertPin
        if (-not [string]::IsNullOrEmpty($certSha256)) {
            Write-Host "[SIGN] Verified Signer #1 cert SHA-256: $certSha256" -ForegroundColor Green
        }

        $HashObj = Get-FileHash -LiteralPath $TmpOutApk -Algorithm SHA256
        $HashLower = $HashObj.Hash.ToLowerInvariant()
        $SizeBytes = (Get-Item -LiteralPath $TmpOutApk).Length
        $SizeMiB = [Math]::Round($SizeBytes / 1MB, 2)
        [System.IO.File]::WriteAllText($TmpHashFile, ("{0}  launcher.apk`n" -f $HashLower), $utf8NoBom)

        Publish-StagedBuildArtifact -OutDir $OutDir -TmpOutApk $TmpOutApk -OutApk $OutApk -TmpHashFile $TmpHashFile -HashFile $HashFile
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
    Write-Host "  DRIVEDECK OS 3.0.4 BUILD SUCCEEDED" -ForegroundColor Green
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
