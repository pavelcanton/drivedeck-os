<#
.SYNOPSIS
    Clean reproducible build & verification script for DriveDeck OS 3.0.5 (Kotlin + Jetpack Compose).
    Auto-detects JDK 17, runs Node MBTiles unit tests + archive verification and JVM JUnit tests,
    builds R8-minified signed Release APK, verifies signature via shared bench-common apksigner
    BEFORE staging out/launcher.apk + out/apk-sha256.txt.
.PARAMETER SkipTests
    Skip Node MBTiles and JVM unit test execution and build only the signed Release APK (not recommended for release builds).
.PARAMETER RebuildTiles
    Rebuild bundled Siberia offline MBTiles archive before assembling the APK (requires DRIVEDECK_TILE_URL or local cache).
.PARAMETER FullVerify
    Run full CI-parity verification locally: all Node MBTiles tests + --doctor, Gradle Debug/Release unit tests + jacocoPureJvmBranchCheck + lintRelease, Pester bench test suite, PSScriptAnalyzer, and single-DEX 3.30 MB budget guard.
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\build.ps1
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -FullVerify
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -SkipTests
#>
[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]
param(
    [switch]$SkipTests,
    [switch]$RebuildTiles,
    [switch]$FullVerify
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$script:BuildCommonPath = Join-Path $PSScriptRoot "tools\bench\bench-common.ps1"
if (Test-Path -LiteralPath $script:BuildCommonPath -PathType Leaf) {
    . $script:BuildCommonPath
}

function Resolve-BuildProviderPath {
    param(
        [Parameter(Mandatory = $true)][string]$Path
    )
    return $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Path)
}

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

    try {
        $candidateForFull = if ($trimmed -match '^[A-Za-z]:[\\/]') {
            $trimmed
        } else {
            Resolve-BuildProviderPath -Path $trimmed
        }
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
    if (-not (Test-SafeBuildPath -Path $FilePath)) {
        return $null
    }
    try {
        $resolvedFile = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $FilePath.Trim().Trim('"')))
    } catch {
        return $null
    }
    if (-not (Test-Path -LiteralPath $resolvedFile -PathType Leaf)) {
        return $null
    }
    $strictUtf8 = New-Object System.Text.UTF8Encoding($false, $true)
    try {
        try {
            $rawText = [System.IO.File]::ReadAllText($resolvedFile, $strictUtf8)
        } catch [System.Text.DecoderFallbackException] {
            $cp1251 = [System.Text.Encoding]::GetEncoding(1251)
            $rawText = [System.IO.File]::ReadAllText($resolvedFile, $cp1251)
        }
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
    return (Get-DriveDeckExpectedCertSha256 -EnvOverride $EnvOverride -Root $Root)
}

function Find-ApkSignerJar {
    param(
        [Parameter(Mandatory = $true)][string]$Root
    )
    return (Find-DriveDeckApkSignerJar -Root $Root)
}

function Assert-ApkSignerCertPin {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$VerifyOutput,
        [AllowEmptyString()][AllowNull()][string]$ExpectedSha256 = ""
    )
    return (Assert-DriveDeckApkSignerCertPin -VerifyOutput $VerifyOutput -ExpectedSha256 $ExpectedSha256)
}

function Test-IsJdk17 {
    param(
        [AllowEmptyString()][AllowNull()][string]$JdkDir
    )
    if ([string]::IsNullOrWhiteSpace($JdkDir)) { return $false }
    $trimmed = $JdkDir.Trim().Trim('"')
    if (-not (Test-SafeBuildPath -Path $trimmed)) { return $false }
    $resolvedDir = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $trimmed))
    $javaExe = Join-Path $resolvedDir "bin\java.exe"
    $javacExe = Join-Path $resolvedDir "bin\javac.exe"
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
    $resolvedRoot = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $Root))
    $candidates = New-Object System.Collections.Generic.List[string]
    $seen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)

    $addCandidate = {
        param([AllowNull()][string]$CandidateDir)
        if ([string]::IsNullOrWhiteSpace($CandidateDir)) { return }
        try {
            $norm = $CandidateDir.Trim()
            while ($norm.Length -ge 2 -and (($norm.StartsWith('"') -and $norm.EndsWith('"')) -or ($norm.StartsWith("'") -and $norm.EndsWith("'")))) {
                $norm = $norm.Substring(1, $norm.Length - 2).Trim()
            }
            if ([string]::IsNullOrWhiteSpace($norm)) { return }
            if (-not (Test-SafeBuildPath -Path $norm)) { return }
            $fullNorm = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $norm))
            if ($seen.Add($fullNorm)) {
                $candidates.Add($fullNorm)
            }
        } catch {
            Write-Verbose ("Ignoring malformed JDK candidate '{0}': {1}" -f $CandidateDir, $_.Exception.Message)
        }
    }

    & $addCandidate $env:DRIVEDECK_JDK17_HOME
    & $addCandidate $env:JAVA_HOME
    & $addCandidate (Join-Path $resolvedRoot ".jdk")

    $progFiles = "C:\Program Files"
    if (-not [string]::IsNullOrWhiteSpace($env:ProgramFiles)) {
        $pfClean = $env:ProgramFiles.Trim().Trim('"').Trim("'")
        if (-not [string]::IsNullOrWhiteSpace($pfClean) -and (Test-SafeBuildPath -Path $pfClean)) {
            $progFiles = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $pfClean))
        }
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
        $ladClean = $env:LOCALAPPDATA.Trim().Trim('"').Trim("'")
        if (-not [string]::IsNullOrWhiteSpace($ladClean) -and ($ladClean -notmatch '[\x00-\x1F\x7F"''<>|*?]') -and (Test-SafeBuildPath -Path $ladClean)) {
            $scanSpecs += @{ Base = (Join-Path $ladClean "Programs\Eclipse Adoptium"); Pattern = "jdk-17*" }
        }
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

function Invoke-BuildFileFlush {
    param(
        [Parameter(Mandatory = $true)][string]$Path
    )
    if (-not (Test-SafeBuildPath -Path $Path)) {
        throw ("Unsafe file path rejected in Invoke-BuildFileFlush: '{0}'" -f $Path)
    }
    $resolved = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $Path))
    $fs = New-Object System.IO.FileStream($resolved, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Write, [System.IO.FileShare]::Read)
    try {
        $fs.Flush($true)
    } finally {
        $fs.Dispose()
    }
}

function Invoke-WithUtf8ConsoleEncoding {
    param(
        [Parameter(Mandatory = $true)][scriptblock]$Action
    )
    $prevOutEnc = $null
    $hasConsoleEnc = $false
    try {
        $prevOutEnc = [Console]::OutputEncoding
        [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
        $hasConsoleEnc = $true
    } catch {
        Write-Verbose ("Console OutputEncoding adjustment skipped: {0}" -f $_.Exception.Message)
    }
    $prevEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        $global:LASTEXITCODE = 0
        & $Action | Out-Host
        [int]$exitCode = if ($null -ne $global:LASTEXITCODE) { [int]$global:LASTEXITCODE } else { 0 }
        return [int]$exitCode
    } finally {
        $ErrorActionPreference = $prevEap
        if ($hasConsoleEnc -and $null -ne $prevOutEnc) {
            try {
                [Console]::OutputEncoding = $prevOutEnc
            } catch {
                Write-Verbose ("Restoring Console.OutputEncoding failed: {0}" -f $_.Exception.Message)
            }
        }
    }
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
    $srcFull = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $SourcePath))
    $dstFull = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $DestinationPath))
    $maxAttempts = 3
    for ($attempt = 1; $attempt -le $maxAttempts; $attempt++) {
        try {
            if (Test-Path -LiteralPath $dstFull -PathType Leaf) {
                [System.IO.File]::Replace($srcFull, $dstFull, [NullString]::Value)
            } else {
                try {
                    [System.IO.File]::Move($srcFull, $dstFull)
                } catch [System.IO.IOException] {
                    if (Test-Path -LiteralPath $dstFull -PathType Leaf) {
                        [System.IO.File]::Replace($srcFull, $dstFull, [NullString]::Value)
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
    $tmpApkFull = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $TmpOutApk))
    $outApkFull = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $OutApk))
    $tmpHashFull = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $TmpHashFile))
    $hashFull = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $HashFile))

    if (Test-Path -LiteralPath $tmpApkFull -PathType Leaf) { Invoke-BuildFileFlush -Path $tmpApkFull }
    if (Test-Path -LiteralPath $tmpHashFull -PathType Leaf) { Invoke-BuildFileFlush -Path $tmpHashFull }

    $backupApk = "{0}.{1}.{2}.bak" -f $outApkFull, $PID, ([guid]::NewGuid().ToString('N'))
    $hadPriorApk = Test-Path -LiteralPath $outApkFull -PathType Leaf
    $apkPromoted = $false
    try {
        if ($hadPriorApk) {
            [System.IO.File]::Copy($outApkFull, $backupApk, $true)
            Invoke-BuildFileFlush -Path $backupApk
        }
        Move-FileAtomicWithRetry -SourcePath $tmpApkFull -DestinationPath $outApkFull
        $apkPromoted = $true
        Move-FileAtomicWithRetry -SourcePath $tmpHashFull -DestinationPath $hashFull
    } catch {
        $primaryErr = $_.Exception.Message
        $rollbackErrors = New-Object System.Collections.Generic.List[string]
        if ($apkPromoted) {
            if ($hadPriorApk -and (Test-Path -LiteralPath $backupApk -PathType Leaf)) {
                try {
                    Move-FileAtomicWithRetry -SourcePath $backupApk -DestinationPath $outApkFull
                } catch {
                    $rollbackErrors.Add(("restore prior APK '{0}' failed: {1}" -f $backupApk, $_.Exception.Message))
                }
            } elseif ((-not $hadPriorApk) -and (Test-Path -LiteralPath $outApkFull -PathType Leaf)) {
                try {
                    [System.IO.File]::Delete($outApkFull)
                } catch {
                    $rollbackErrors.Add(("remove orphan APK '{0}' failed: {1}" -f $outApkFull, $_.Exception.Message))
                }
            }
        }
        if ($rollbackErrors.Count -gt 0) {
            throw ("Artifact promotion failed ({0}) AND rollback also failed ({1})." -f $primaryErr, ($rollbackErrors -join "; "))
        }
        throw
    } finally {
        if (Test-Path -LiteralPath $backupApk -PathType Leaf) {
            try {
                [System.IO.File]::Delete($backupApk)
            } catch {
                Write-Warning ("Failed to clean temporary backup APK '{0}': {1}" -f $backupApk, $_.Exception.Message)
            }
        }
    }
}
Set-Alias -Name Publish-StagedBuildArtifacts -Value Publish-StagedBuildArtifact -WhatIf:$false

function Measure-ApkSingleDexBudget {
    param(
        [Parameter(Mandatory = $true)][string]$ApkPath,
        [long]$MaxDexBytes = 3300000L,
        [long]$WarnHeadroomBytes = 32768L,
        [switch]$AllowOverBudget
    )
    if (-not (Test-SafeBuildPath -Path $ApkPath)) {
        throw ("Unsafe APK path rejected in Measure-ApkSingleDexBudget: '{0}'" -f $ApkPath)
    }
    $resolvedApk = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $ApkPath))
    if (-not (Test-Path -LiteralPath $resolvedApk -PathType Leaf)) {
        throw ("APK not found for single-DEX budget check: '{0}'" -f $resolvedApk)
    }
    Add-Type -AssemblyName System.IO.Compression -ErrorAction Stop
    Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction Stop
    $zip = [System.IO.Compression.ZipFile]::OpenRead($resolvedApk)
    try {
        $dexEntries = @($zip.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex\z' } | Sort-Object FullName)
        if ($dexEntries.Count -eq 0) {
            throw ("Single-DEX budget check failed: no classes.dex entry found in '{0}'." -f $resolvedApk)
        }
        if ($dexEntries.Count -ne 1 -or ($dexEntries[0].FullName -cne "classes.dex")) {
            $names = ($dexEntries | ForEach-Object { $_.FullName }) -join ", "
            throw ("Single-DEX budget check failed: expected exactly 1 classes.dex entry, found {0} ({1})." -f $dexEntries.Count, $names)
        }
        [long]$dexBytes = [long]$dexEntries[0].Length
        [long]$headroomBytes = $MaxDexBytes - $dexBytes
        $isOverBudget = ($dexBytes -gt $MaxDexBytes)
        $isWarning = (-not $isOverBudget) -and ($headroomBytes -lt $WarnHeadroomBytes)
        $effectiveAllow = [bool]$AllowOverBudget -or ($env:DRIVEDECK_ALLOW_DEX_OVER_BUDGET -eq "1")
        if ($isOverBudget -and (-not $effectiveAllow)) {
            throw ("Single-DEX budget exceeded: classes.dex is {0} B (limit {1} B, over by {2} B). Set DRIVEDECK_ALLOW_DEX_OVER_BUDGET=1 to override." -f `
                $dexBytes, $MaxDexBytes, ($dexBytes - $MaxDexBytes))
        }
        return [PSCustomObject]@{
            DexEntryCount     = $dexEntries.Count
            DexBytes          = $dexBytes
            MaxDexBytes       = $MaxDexBytes
            HeadroomBytes     = $headroomBytes
            WarnHeadroomBytes = $WarnHeadroomBytes
            IsWarning         = $isWarning
            IsOverBudget      = $isOverBudget
        }
    } finally {
        $zip.Dispose()
    }
}

function Invoke-BuildPreflightCheck {
    param(
        [Parameter(Mandatory = $true)][string]$ProjectRoot,
        [switch]$RebuildTiles,
        [switch]$SkipTests,
        [switch]$CheckSigningSecrets
    )
    $resolvedRoot = [System.IO.Path]::GetFullPath((Resolve-BuildProviderPath -Path $ProjectRoot))
    if (-not (Test-SafeBuildPath -Path $resolvedRoot)) {
        throw ("Preflight failed: unsafe project root path '{0}'." -f $resolvedRoot)
    }

    $keystorePath = Join-Path $resolvedRoot "keystore\launcher.keystore"
    if ((-not (Test-SafeBuildPath -Path $keystorePath)) -or (-not (Test-Path -LiteralPath $keystorePath -PathType Leaf))) {
        throw ("Preflight failed: release signing keystore not found at '{0}'. Place launcher.keystore under keystore\ and set LACETTI_KS_PASS / LACETTI_KEY_PASS in local.properties or environment before running .\build.ps1." -f $keystorePath)
    }

    if ($CheckSigningSecrets) {
        $localPropsPath = Join-Path $resolvedRoot "local.properties"
        $hasKsPass = (-not [string]::IsNullOrWhiteSpace($env:LACETTI_KS_PASS)) -or
            (-not [string]::IsNullOrWhiteSpace((Get-JavaPropertiesValue -FilePath $localPropsPath -Key "LACETTI_KS_PASS")))
        $hasKeyPass = (-not [string]::IsNullOrWhiteSpace($env:LACETTI_KEY_PASS)) -or
            (-not [string]::IsNullOrWhiteSpace((Get-JavaPropertiesValue -FilePath $localPropsPath -Key "LACETTI_KEY_PASS")))
        $missingSecrets = New-Object System.Collections.Generic.List[string]
        if (-not $hasKsPass) { $missingSecrets.Add("LACETTI_KS_PASS") }
        if (-not $hasKeyPass) { $missingSecrets.Add("LACETTI_KEY_PASS") }
        if ($missingSecrets.Count -gt 0) {
            throw ("Preflight failed: missing release signing credential(s) ({0}) in environment or local.properties." -f ($missingSecrets -join ", "))
        }
    }

    $apkSignerJar = Find-ApkSignerJar -Root $resolvedRoot
    if ([string]::IsNullOrWhiteSpace($apkSignerJar)) {
        throw "Preflight failed: apksigner.jar not found in .android-sdk, ANDROID_HOME, ANDROID_SDK_ROOT, local.properties, or LOCALAPPDATA build-tools. Install Android SDK build-tools (e.g., 34.0.0) before running .\build.ps1."
    }

    $needNodeReason = if ($RebuildTiles) {
        "-RebuildTiles"
    } elseif (-not $SkipTests) {
        "Node MBTiles unit tests and siberia_base.mbtiles verification"
    } else {
        "siberia_base.mbtiles --verify-only verification"
    }
    $nodeCmd = Get-Command node -ErrorAction SilentlyContinue
    if ($null -eq $nodeCmd -or [string]::IsNullOrWhiteSpace($nodeCmd.Source)) {
        throw ("Preflight failed: 'node' executable not found on PATH (required for {0}). Install Node.js 24+ (with node:sqlite) and add node to PATH." -f $needNodeReason)
    }
    $prevNodeEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        $null = & $nodeCmd.Source -e "import('node:sqlite').then(() => process.exit(0)).catch(() => process.exit(1))" 2>&1
        $sqliteProbeExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevNodeEap
    }
    if ($sqliteProbeExit -ne 0) {
        throw ("Preflight failed: Node runtime at '{0}' does not support built-in 'node:sqlite' (Node.js 24+ required for {1})." -f $nodeCmd.Source, $needNodeReason)
    }

    return [PSCustomObject]@{
        KeystorePath = $keystorePath
        ApkSignerJar = $apkSignerJar
        NodePath     = $nodeCmd.Source
    }
}

function Invoke-BuildPsaChildVerification {
    param(
        [Parameter(Mandatory = $true)][string[]]$AllPaths,
        [AllowEmptyCollection()][string[]]$TestPaths = @()
    )
    if ($null -eq $AllPaths -or $AllPaths.Count -eq 0) {
        throw "Invoke-BuildPsaChildVerification failed closed: AllPaths is empty."
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    # Run PSScriptAnalyzer in an isolated -NoProfile PowerShell child process so backwards-compat
    # session aliases dot-sourced by build.ps1 / Pester never pollute PSAvoidUsingCmdletAliases.
    # Pass paths via a JSON manifest (never '-File -Paths $arr', which only binds element 0 in PS 5.1).
    $psaScript = @'
param(
    [Parameter(Mandatory = $true)][string]$ManifestPath
)
$ErrorActionPreference = 'Stop'
Import-Module PSScriptAnalyzer -Force -ErrorAction Stop
$manifest = (Get-Content -LiteralPath $ManifestPath -Raw -Encoding UTF8) | ConvertFrom-Json
$allPaths = @($manifest.AllPaths)
$testPaths = @($manifest.TestPaths)
if ($allPaths.Count -eq 0) {
    Write-Error "PSScriptAnalyzer manifest contained 0 script paths; failing closed."
    exit 1
}
$errs = New-Object System.Collections.Generic.List[object]
$warns = New-Object System.Collections.Generic.List[object]
foreach ($p in $allPaths) {
    $escPath = [System.Management.Automation.WildcardPattern]::Escape([string]$p)
    foreach ($e in @(Invoke-ScriptAnalyzer -Path $escPath -Severity Error)) { $errs.Add($e) }
    foreach ($w in @(Invoke-ScriptAnalyzer -Path $escPath -Severity Warning | Where-Object { $_.RuleName -ne 'PSAvoidUsingWriteHost' })) { $warns.Add($w) }
}
if ($errs.Count -gt 0) {
    $errs | Format-Table -AutoSize | Out-Host
    Write-Error ("PSScriptAnalyzer reported {0} error(s)." -f $errs.Count)
    exit 1
}
if ($warns.Count -gt 0) {
    $warns | Format-Table -AutoSize | Out-Host
    Write-Error ("PSScriptAnalyzer reported {0} non-WriteHost warning(s)." -f $warns.Count)
    exit 1
}
if ($testPaths.Count -gt 0) {
    $testFindings = New-Object System.Collections.Generic.List[object]
    foreach ($tp in $testPaths) {
        $escTp = [System.Management.Automation.WildcardPattern]::Escape([string]$tp)
        foreach ($tf in @(Invoke-ScriptAnalyzer -Path $escTp)) { $testFindings.Add($tf) }
    }
    if ($testFindings.Count -gt 0) {
        $testFindings | Format-Table -AutoSize | Out-Host
        Write-Error ("PSScriptAnalyzer reported {0} finding(s) in Bench test suites." -f $testFindings.Count)
        exit 1
    }
}
exit 0
'@
    $runId = [Guid]::NewGuid().ToString("N")
    $psaTmp = Join-Path ([System.IO.Path]::GetTempPath()) ("dd-psa-{0}.ps1" -f $runId)
    $psaManifestTmp = Join-Path ([System.IO.Path]::GetTempPath()) ("dd-psa-manifest-{0}.json" -f $runId)
    try {
        $manifestJson = ([PSCustomObject]@{
            AllPaths  = @($AllPaths)
            TestPaths = @($TestPaths)
        } | ConvertTo-Json -Depth 4)
        [System.IO.File]::WriteAllBytes($psaTmp, $utf8NoBom.GetBytes($psaScript))
        [System.IO.File]::WriteAllBytes($psaManifestTmp, $utf8NoBom.GetBytes($manifestJson))
        $psExe = Join-Path $PSHOME "powershell.exe"
        if (-not (Test-Path -LiteralPath $psExe -PathType Leaf)) { $psExe = "powershell.exe" }
        & $psExe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $psaTmp -ManifestPath $psaManifestTmp
        if ($LASTEXITCODE -ne 0) {
            throw ("PSScriptAnalyzer child verification failed with exit code {0}." -f $LASTEXITCODE)
        }
    } finally {
        foreach ($tmpItem in @($psaTmp, $psaManifestTmp)) {
            if (Test-Path -LiteralPath $tmpItem -PathType Leaf) {
                Remove-Item -LiteralPath $tmpItem -Force -ErrorAction SilentlyContinue
            }
        }
    }
    return [PSCustomObject]@{
        AllFilesChecked  = $AllPaths.Count
        TestFilesChecked = $TestPaths.Count
    }
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$ProjectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not (Test-SafeBuildPath -Path $ProjectRoot)) {
    throw ("Unsafe project root path rejected: '{0}'" -f $ProjectRoot)
}
if ($FullVerify -and $SkipTests) {
    throw "Invalid flags: -FullVerify cannot be combined with -SkipTests."
}
$actionSummary = "Build, verify, and stage DriveDeck OS release APK (SkipTests={0}, RebuildTiles={1}, FullVerify={2})" -f [bool]$SkipTests, [bool]$RebuildTiles, [bool]$FullVerify
if (-not $PSCmdlet.ShouldProcess($ProjectRoot, $actionSummary)) {
    return
}
if (-not (Get-Command Invoke-ApkSignatureVerification -ErrorAction SilentlyContinue)) {
    throw ("Missing required shared helper module '{0}'." -f $script:BuildCommonPath)
}

$origJavaHome = $env:JAVA_HOME
$origPath = $env:Path
$origErrorActionPref = $ErrorActionPreference

Push-Location -LiteralPath $ProjectRoot
try {
    $Jdk17 = Find-Jdk17 -Root $ProjectRoot
    if (-not $Jdk17) {
        throw "JDK 17 is required by Gradle 8.14.3 / AGP 8.7.3, but no JDK 17 installation was found. Install Temurin JDK 17 or set DRIVEDECK_JDK17_HOME / JAVA_HOME."
    }
    $env:JAVA_HOME = $Jdk17
    $env:Path = "$Jdk17\bin;$origPath"
    $javaExe = Join-Path $Jdk17 "bin\java.exe"
    Write-Host "[JDK] Using JAVA_HOME=$env:JAVA_HOME" -ForegroundColor Cyan

    # FEAT-004 + FEAT-QW-02: Fail-fast preflight check (keystore, signing secrets, apksigner.jar, Node 24+ node:sqlite) BEFORE running slow Gradle builds
    $preflight = Invoke-BuildPreflightCheck -ProjectRoot $ProjectRoot -RebuildTiles:$RebuildTiles -SkipTests:$SkipTests -CheckSigningSecrets
    $ApkSignerJar = $preflight.ApkSignerJar
    Write-Host ("[PREFLIGHT] OK: keystore, signing creds, apksigner ({0}), node ({1})" -f (Split-Path -Leaf $ApkSignerJar), $preflight.NodePath) -ForegroundColor Green

    if (-not $SkipTests) {
        Write-Host "[MAPS] Running Node MBTiles unit tests..." -ForegroundColor Cyan
        $nodeTestFiles = @(
            "scripts/build_siberia_mbtiles.test.mjs",
            "scripts/build_siberia_mbtiles.v7.test.mjs"
        )
        if ($FullVerify) {
            foreach ($extraTest in @("scripts/build_siberia_mbtiles.perf005.test.mjs", "scripts/build_siberia_mbtiles.cc7_41.test.mjs")) {
                if (Test-Path -LiteralPath (Join-Path $ProjectRoot $extraTest) -PathType Leaf) {
                    $nodeTestFiles += $extraTest
                }
            }
        }
        $nodeTestExit = Invoke-WithUtf8ConsoleEncoding {
            & node --test @nodeTestFiles
        }
        if ($nodeTestExit -ne 0) {
            throw "Node MBTiles unit tests failed with exit code $nodeTestExit"
        }
    }

    if ($RebuildTiles) {
        Write-Host "[MAPS] Rebuilding assets/map/siberia_base.mbtiles..." -ForegroundColor Cyan
        $nodeExit = Invoke-WithUtf8ConsoleEncoding {
            & node "scripts/build_siberia_mbtiles.mjs" --format webp
        }
        if ($nodeExit -ne 0) {
            throw "build_siberia_mbtiles.mjs failed with exit code $nodeExit"
        }
    }

    $mbtilesPath = Join-Path $ProjectRoot "app\src\main\assets\map\siberia_base.mbtiles"
    if (-not (Test-SafeBuildPath -Path $mbtilesPath)) {
        throw ("Unsafe MBTiles path rejected: '{0}'" -f $mbtilesPath)
    }
    if (-not (Test-Path -LiteralPath $mbtilesPath -PathType Leaf)) {
        throw "Missing app\src\main\assets\map\siberia_base.mbtiles. Run with -RebuildTiles."
    }
    Write-Host "[MAPS] Verifying shipped/rebuilt siberia_base.mbtiles..." -ForegroundColor Cyan
    $verifyMapExit = Invoke-WithUtf8ConsoleEncoding {
        & node "scripts/build_siberia_mbtiles.mjs" --verify-only --allow-legacy-shipped --out $mbtilesPath
    }
    if ($verifyMapExit -ne 0) {
        throw "MBTiles verification failed with exit code $verifyMapExit"
    }
    if ($FullVerify) {
        Write-Host "[MAPS] Running MBTiles --doctor health check..." -ForegroundColor Cyan
        $doctorMapExit = Invoke-WithUtf8ConsoleEncoding {
            & node "scripts/build_siberia_mbtiles.mjs" --doctor --allow-legacy-shipped --out $mbtilesPath
        }
        if ($doctorMapExit -ne 0) {
            throw "MBTiles --doctor failed with exit code $doctorMapExit"
        }
    }

    $gradleTasks = @()
    if (-not $SkipTests) {
        $gradleTasks += "testDebugUnitTest"
        $gradleTasks += "testReleaseUnitTest"
    }
    if ($FullVerify) {
        $gradleTasks += "jacocoPureJvmBranchCheck"
        $gradleTasks += "lintRelease"
    }
    $gradleTasks += "assembleRelease"

    Write-Host "[GRADLE] Running: .\gradlew.bat $($gradleTasks -join ' ')" -ForegroundColor Cyan
    $gradlewPath = Join-Path $ProjectRoot "gradlew.bat"
    if (-not (Test-SafeBuildPath -Path $gradlewPath)) {
        throw ("Unsafe Gradle wrapper path rejected: '{0}'" -f $gradlewPath)
    }
    $gradleArgs = @($gradleTasks)
    if ($env:DRIVEDECK_ALLOW_DEX_OVER_BUDGET -eq "1") {
        $gradleArgs += "-PallowDexOverBudget=true"
    }
    $gradleArgs += "--console=plain"
    $prevEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        & $gradlewPath @gradleArgs
        $gradleExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($gradleExit -ne 0) {
        throw "Gradle build failed with exit code $gradleExit"
    }

    $ReleaseApk = Join-Path $ProjectRoot "app\build\outputs\apk\release\app-release.apk"
    if (-not (Test-SafeBuildPath -Path $ReleaseApk)) {
        throw ("Unsafe release APK path rejected: '{0}'" -f $ReleaseApk)
    }
    if (-not (Test-Path -LiteralPath $ReleaseApk -PathType Leaf)) {
        throw "Expected release APK not found at $ReleaseApk"
    }

    # Validate out/ paths BEFORE staging, copy release APK to TmpOutApk, then verify + hash TmpOutApk directly
    # (eliminates TOCTOU between apksigner verify and out\launcher.apk promotion).
    if ([string]::IsNullOrWhiteSpace($ApkSignerJar)) {
        $ApkSignerJar = Find-ApkSignerJar -Root $ProjectRoot
    }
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
        Invoke-BuildFileFlush -Path $TmpOutApk

        # Shared apksigner verify --min-sdk-version 21 --verbose --print-certs (V1+V2+V3 + cert pin) via bench-common.ps1
        Write-Host "[SIGN] Verifying staged APK signature via $ApkSignerJar ..." -ForegroundColor Cyan
        $expectedCertPin = Get-EffectiveExpectedCertSha256 -EnvOverride $env:DRIVEDECK_EXPECTED_CERT_SHA256 -Root $ProjectRoot
        $certSha256 = Invoke-ApkSignatureVerification -ApkPath $TmpOutApk -RepoRoot $ProjectRoot -ExpectedSha256 $expectedCertPin -JavaExe $javaExe -ApkSignerJar $ApkSignerJar -EmitOutput
        if (-not [string]::IsNullOrEmpty($certSha256)) {
            Write-Host "[SIGN] Verified Signer #1 cert SHA-256: $certSha256" -ForegroundColor Green
        }

        $dexBudget = Measure-ApkSingleDexBudget -ApkPath $TmpOutApk
        if ($dexBudget.IsWarning) {
            Write-Warning ("[DEX] Low single-DEX headroom: classes.dex is {0} B ({1} B remaining below {2} B limit)." -f `
                $dexBudget.DexBytes, $dexBudget.HeadroomBytes, $dexBudget.MaxDexBytes)
        } else {
            Write-Host ("[DEX] Single-DEX OK: classes.dex = {0} B ({1} B headroom below {2} B)" -f `
                $dexBudget.DexBytes, $dexBudget.HeadroomBytes, $dexBudget.MaxDexBytes) -ForegroundColor Green
        }

        $HashObj = Get-FileHash -LiteralPath $TmpOutApk -Algorithm SHA256
        $HashLower = $HashObj.Hash.ToLowerInvariant()
        $SizeBytes = (Get-Item -LiteralPath $TmpOutApk).Length
        $SizeMiB = [Math]::Round($SizeBytes / 1MB, 2)
        $hashBytes = $utf8NoBom.GetBytes(("{0}  launcher.apk`n" -f $HashLower))
        $hashFs = New-Object System.IO.FileStream($TmpHashFile, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
        try {
            $hashFs.Write($hashBytes, 0, $hashBytes.Length)
            $hashFs.Flush($true)
        } finally {
            $hashFs.Dispose()
        }

        if ($FullVerify) {
            Write-Host "[VERIFY] Running Pester bench test suite (before artifact promotion)..." -ForegroundColor Cyan
            Import-Module Pester -MinimumVersion 5.0 -Force -ErrorAction Stop
            $benchDir = Join-Path $ProjectRoot "tools\bench"
            $escapedBenchDir = [System.Management.Automation.WildcardPattern]::Escape($benchDir)
            $pesterResult = Invoke-Pester -Path $escapedBenchDir -PassThru
            if ($null -eq $pesterResult -or $pesterResult.TotalCount -le 0 -or $pesterResult.FailedCount -gt 0) {
                throw ("FullVerify Pester suite failed (Total={0}, Failed={1})." -f `
                    $(if ($null -ne $pesterResult) { $pesterResult.TotalCount } else { 0 }), `
                    $(if ($null -ne $pesterResult) { $pesterResult.FailedCount } else { -1 }))
            }
            Write-Host ("[VERIFY] Pester OK: {0}/{1} passed" -f $pesterResult.PassedCount, $pesterResult.TotalCount) -ForegroundColor Green

            Write-Host "[VERIFY] Running PSScriptAnalyzer in clean child session..." -ForegroundColor Cyan
            $benchScripts = @(Get-ChildItem -LiteralPath $benchDir -Filter "*.ps1" -File | Select-Object -ExpandProperty FullName)
            if ($benchScripts.Count -eq 0) {
                throw ("PSScriptAnalyzer discovery matched 0 files under '{0}'; failing closed." -f $benchDir)
            }
            $benchLibDir = Join-Path $benchDir "lib"
            $benchLibScripts = @(Get-ChildItem -LiteralPath $benchLibDir -Filter "*.ps1" -File | Select-Object -ExpandProperty FullName)
            if ($benchLibScripts.Count -eq 0) {
                throw ("PSScriptAnalyzer discovery matched 0 files under '{0}'; failing closed." -f $benchLibDir)
            }
            $benchTestScripts = @(Get-ChildItem -LiteralPath $benchDir -Filter "Bench*.Tests.ps1" -File | Select-Object -ExpandProperty FullName)
            if ($benchTestScripts.Count -eq 0) {
                throw ("PSScriptAnalyzer discovery matched 0 Bench*.Tests.ps1 files under '{0}'; failing closed." -f $benchDir)
            }
            $allPsPaths = $benchScripts + $benchLibScripts + @((Join-Path $ProjectRoot "build.ps1"))
            $psaSummary = Invoke-BuildPsaChildVerification -AllPaths $allPsPaths -TestPaths $benchTestScripts
            Write-Host ("[VERIFY] PSScriptAnalyzer OK ({0} files checked, {1} test suites strict-checked)" -f $psaSummary.AllFilesChecked, $psaSummary.TestFilesChecked) -ForegroundColor Green
        }

        Publish-StagedBuildArtifact -OutDir $OutDir -TmpOutApk $TmpOutApk -OutApk $OutApk -TmpHashFile $TmpHashFile -HashFile $HashFile
    } finally {
        foreach ($tmpFile in @($TmpOutApk, $TmpHashFile)) {
            if (Test-Path -LiteralPath $tmpFile -PathType Leaf) {
                try { [System.IO.File]::Delete($tmpFile) } catch { Write-Warning ("Failed to clean temp file '{0}': {1}" -f $tmpFile, $_.Exception.Message) }
            }
        }
    }

    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Green
    Write-Host "  DRIVEDECK OS 3.0.5 BUILD SUCCEEDED" -ForegroundColor Green
    Write-Host "  APK  : $OutApk" -ForegroundColor Green
    Write-Host "  Size : $SizeBytes bytes ($SizeMiB MiB)" -ForegroundColor Green
    Write-Host ("  DEX  : {0} bytes ({1} B headroom below {2} B)" -f $dexBudget.DexBytes, $dexBudget.HeadroomBytes, $dexBudget.MaxDexBytes) -ForegroundColor Green
    Write-Host "  SHA256: $HashLower" -ForegroundColor Green
    Write-Host "============================================================" -ForegroundColor Green
}
finally {
    $env:JAVA_HOME = $origJavaHome
    $env:Path = $origPath
    $ErrorActionPreference = $origErrorActionPref
    Pop-Location
}
