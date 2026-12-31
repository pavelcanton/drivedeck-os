<#
.SYNOPSIS
    Installs DriveDeck OS 3.0.5 APK on YT5760B, grants runtime permissions & NotificationListener,
    executes the mandatory Gate-0 Pie-spoof smoke test BEFORE touching HOME, runs ART speed-profile
    compilation after Gate-0 PASS, and optionally sets tools.hulauncher as default HOME.
.PARAMETER Serial
    Optional ADB device serial or TCP endpoint to target.
.PARAMETER ApkPath
    Path to the signed DriveDeck OS APK (defaults to ..\..\out\launcher.apk).
.PARAMETER SetDefaultHome
    Set tools.hulauncher/.MainActivity as the default HOME launcher after Gate-0 smoke passes.
.PARAMETER AllowUninstall
    Allow uninstall-and-reinstall fallback if signature mismatch occurs against an older dev build.
.PARAMETER Force
    Bypass interactive confirmation prompts and non-cryptographic backup/alternate-HOME gates where safe.
    Does NOT bypass APK SHA-256 or apksigner certificate-pin verification.
.PARAMETER SkipSignatureVerification
    UNSAFE OVERRIDE: Explicitly bypass APK SHA-256 and apksigner V1/V2/V3 signing-certificate pin verification.
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1
    powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -SetDefaultHome
    powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\out\launcher.apk -SetDefaultHome
#>
[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]
param(
    [string]$Serial = "",
    [string]$ApkPath = "..\..\out\launcher.apk",
    [switch]$SetDefaultHome,
    [switch]$AllowUninstall,
    [switch]$Force,
    [switch]$SkipSignatureVerification
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "bench-common.ps1")

# Shared single source of truth for apksigner / cert-pin verification lives in bench-common.ps1 (tools/bench/lib/ApkSignerVerify.ps1).
function Get-InstallExpectedCertSha256 {
    param(
        [Parameter(Mandatory = $true)][string]$RepoRoot,
        [AllowEmptyString()][AllowNull()][string]$EnvOverride = $env:DRIVEDECK_EXPECTED_CERT_SHA256
    )
    return (Get-DriveDeckExpectedCertSha256 -EnvOverride $EnvOverride -Root $RepoRoot)
}

function Assert-InstallApkSignerCertPin {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$VerifyOutput,
        [AllowEmptyString()][AllowNull()][string]$ExpectedSha256 = ""
    )
    return (Assert-DriveDeckApkSignerCertPin -VerifyOutput $VerifyOutput -ExpectedSha256 $ExpectedSha256)
}

function Find-InstallApkSignerJar {
    param(
        [Parameter(Mandatory = $true)][string]$RepoRoot
    )
    return (Find-DriveDeckApkSignerJar -Root $RepoRoot)
}

function Test-AlternateHomeLauncherPresent {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial
    )
    $altHomes = New-Object System.Collections.Generic.List[string]
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME" -TimeoutSec 20 -AllowNonZero
    if ($res.ExitCode -eq 0 -and $null -ne $res.Lines) {
        foreach ($ln in $res.Lines) {
            if ([string]::IsNullOrWhiteSpace($ln)) { continue }
            $t = $ln.Trim()
            if (($t -match '^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+\z') -and
                ($t -notmatch '^tools\.hulauncher/') -and
                ($t -notmatch '^android/com\.android\.internal\.app\.ResolverActivity\z')) {
                if (-not $altHomes.Contains($t)) {
                    $altHomes.Add($t)
                }
            }
        }
    }
    return [PSCustomObject]@{
        HasAlternate   = ($altHomes.Count -gt 0)
        AlternateHomes = @($altHomes.ToArray())
        QueryExitCode  = $res.ExitCode
    }
}

function Test-NotificationListenerActiveBound {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$Lines
    )
    return (Test-DriveDeckNotificationListenerBound -Lines $Lines)
}

function Test-LauncherForegroundVerified {
    param(
        [AllowEmptyString()][AllowNull()][string]$ActivityTopPath = "",
        [AllowEmptyString()][AllowNull()][string]$UiXmlPath = ""
    )
    $allowXmlFallback = $true
    if ((-not [string]::IsNullOrWhiteSpace($ActivityTopPath)) -and (Test-Path -LiteralPath $ActivityTopPath -PathType Leaf)) {
        try {
            $topRaw = Get-Content -LiteralPath $ActivityTopPath -Raw -Encoding UTF8 -ErrorAction Stop
            if (-not [string]::IsNullOrWhiteSpace($topRaw)) {
                $topLines = @($topRaw -split "`r?`n")
                $activities = New-Object System.Collections.Generic.List[object]
                $currentAct = $null
                $headerResumedIsLauncher = $false
                $headerResumedIsOther = $false
                foreach ($ln in $topLines) {
                    if ($ln -match '(?i)ResumedActivity[^\r\n]*?([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)') {
                        $resComp = $Matches[1]
                        if ($resComp -cmatch '^tools\.hulauncher/(?:tools\.hulauncher\.|\.)MainActivity\z') {
                            $headerResumedIsLauncher = $true
                        } else {
                            $headerResumedIsOther = $true
                        }
                        continue
                    }
                    if ($ln -match '^\s*ACTIVITY\s+([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)\b') {
                        $actComp = $Matches[1]
                        $isLauncher = ($actComp -cmatch '^tools\.hulauncher/(?:tools\.hulauncher\.|\.)MainActivity\z')
                        $currentAct = [PSCustomObject]@{ IsLauncher = $isLauncher; Resumed = "unknown" }
                        $activities.Add($currentAct)
                        continue
                    }
                    if ($null -ne $currentAct) {
                        if ($ln -match '\bmResumed\s*=\s*true\b') {
                            $currentAct.Resumed = "true"
                        } elseif ($ln -match '\bmResumed\s*=\s*false\b') {
                            $currentAct.Resumed = "false"
                        }
                    }
                }
                if ($headerResumedIsOther) {
                    return $false
                }
                if ($activities.Count -gt 0) {
                    $otherResumed = $false
                    $launcherExplicitNotResumed = $false
                    foreach ($a in $activities) {
                        if ((-not $a.IsLauncher) -and ($a.Resumed -eq "true")) {
                            $otherResumed = $true
                        }
                        if ($a.IsLauncher -and ($a.Resumed -eq "false")) {
                            $launcherExplicitNotResumed = $true
                        }
                    }
                    if ($otherResumed -or $launcherExplicitNotResumed) {
                        return $false
                    }
                    $topAct = $activities[$activities.Count - 1]
                    if (-not $topAct.IsLauncher) {
                        return $false
                    }
                    if ($topAct.Resumed -eq "true") {
                        return $true
                    }
                    if ($headerResumedIsLauncher) {
                        return $true
                    }
                    # Top ACTIVITY is launcher without explicit mResumed=; allow XML fallback to confirm
                } elseif ($headerResumedIsLauncher) {
                    return $true
                }
            }
        } catch {
            Write-Verbose ("Failed to inspect activity-top.txt: {0}" -f $_.Exception.Message)
        }
    }

    if ($allowXmlFallback -and (-not [string]::IsNullOrWhiteSpace($UiXmlPath)) -and (Test-Path -LiteralPath $UiXmlPath -PathType Leaf)) {
        try {
            $xmlRaw = Get-Content -LiteralPath $UiXmlPath -Raw -Encoding UTF8 -ErrorAction Stop
            if ((Test-CompleteUiDumpXml -XmlText $xmlRaw) -and ($xmlRaw -match 'package="tools\.hulauncher"')) {
                return $true
            }
        } catch {
            Write-Verbose ("Failed to inspect window_dump.xml: {0}" -f $_.Exception.Message)
        }
    }
    return $false
}

function Find-LatestBackupInfo {
    param(
        [string]$BackupsRoot,
        [string]$DeviceSerial = ""
    )
    if ([string]::IsNullOrWhiteSpace($BackupsRoot)) {
        return $null
    }
    $safeBackupsRoot = Assert-SafeLocalFilePath -Path $BackupsRoot
    if (-not (Test-Path -LiteralPath $safeBackupsRoot -PathType Container)) {
        return $null
    }
    $maxManifestBytes = 2097152L
    $stampedDirs = New-Object System.Collections.Generic.List[object]
    foreach ($d in @(Get-ChildItem -LiteralPath $safeBackupsRoot -Directory -ErrorAction SilentlyContinue)) {
        if (($d.Name -cmatch '^(\d{8}-\d{6})(?:_(\d+))?\z') -and
            (Test-Path -LiteralPath (Join-Path $d.FullName "backup-manifest.json") -PathType Leaf)) {
            $sufDigits = if ($Matches[2]) { $Matches[2].TrimStart('0') } else { "" }
            $stampedDirs.Add([PSCustomObject]@{
                Dir          = $d
                Timestamp    = $Matches[1]
                SuffixLen    = $sufDigits.Length
                SuffixDigits = $sufDigits
            })
        }
    }
    $dirs = @(
        $stampedDirs |
            Sort-Object -Property @{ Expression = { $_.Timestamp }; Descending = $true },
                @{ Expression = { $_.SuffixLen }; Descending = $true },
                @{ Expression = { $_.SuffixDigits }; Descending = $true } |
            ForEach-Object { $_.Dir }
    )
    if ($dirs.Count -eq 0) {
        return $null
    }

    $selectedDir = $null
    $selectedManifestObj = $null
    $selectedManifestErr = ""
    foreach ($dir in $dirs) {
        $manifestPath = Join-Path $dir.FullName "backup-manifest.json"
        try {
            [void](Assert-SafeLocalFilePath -Path $dir.FullName)
            [void](Assert-SafeLocalFilePath -Path $manifestPath)
        } catch {
            Write-Verbose ("Skipping unsafe backup path '{0}': {1}" -f $dir.FullName, $_.Exception.Message)
            continue
        }
        $manifestItem = Get-Item -LiteralPath $manifestPath -ErrorAction SilentlyContinue
        if ($null -eq $manifestItem) {
            Write-Verbose ("Skipping disappeared backup manifest '{0}'" -f $manifestPath)
            continue
        }
        $manifestLen = $manifestItem.Length
        if ($manifestLen -gt $maxManifestBytes) {
            if ([string]::IsNullOrWhiteSpace($DeviceSerial)) {
                $selectedDir = $dir
                $selectedManifestObj = $null
                $selectedManifestErr = ("backup-manifest.json exceeds 2 MiB size limit ({0} bytes)" -f $manifestLen)
                break
            }
            Write-Verbose ("Skipping oversized backup manifest '{0}' ({1} bytes)" -f $manifestPath, $manifestLen)
            continue
        }
        if ([string]::IsNullOrWhiteSpace($DeviceSerial)) {
            $selectedDir = $dir
            try {
                $raw = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 -ErrorAction Stop
                $selectedManifestObj = $raw | ConvertFrom-Json
            } catch {
                Write-Verbose ("Ignoring unreadable backup manifest '{0}': {1}" -f $manifestPath, $_.Exception.Message)
            }
            break
        }
        try {
            $raw = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 -ErrorAction Stop
            $obj = $raw | ConvertFrom-Json
            if ($null -ne $obj -and
                $null -ne $obj.PSObject.Properties['serial'] -and
                ($obj.serial -is [string]) -and
                ($obj.serial.Trim() -ceq $DeviceSerial.Trim())) {
                $selectedDir = $dir
                $selectedManifestObj = $obj
                break
            }
        } catch {
            Write-Verbose ("Ignoring unreadable backup manifest '{0}': {1}" -f $manifestPath, $_.Exception.Message)
        }
    }
    if ($null -eq $selectedDir) {
        return $null
    }

    $latestDir = $selectedDir.FullName
    $prevApk = Join-Path $latestDir "prev-launcher.apk"
    $prevApkExists = Test-Path -LiteralPath $prevApk -PathType Leaf
    $prevApkSafe = $true
    if ($prevApkExists) {
        try {
            [void](Assert-SafeLocalFilePath -Path $prevApk)
        } catch {
            $prevApkSafe = $false
            $prevApkExists = $false
        }
    }
    $homeFile = Join-Path $latestDir "home-resolver.txt"
    $savedHome = ""
    $homeFileOversized = $false
    $maxHomeResolverBytes = 65536L
    if (Test-Path -LiteralPath $homeFile -PathType Leaf) {
        $homeFileSafe = $true
        try {
            [void](Assert-SafeLocalFilePath -Path $homeFile)
        } catch {
            $homeFileSafe = $false
        }
        if ($homeFileSafe) {
            $homeItem = Get-Item -LiteralPath $homeFile -ErrorAction SilentlyContinue
            if ($null -ne $homeItem -and $homeItem.Length -gt $maxHomeResolverBytes) {
                $homeFileOversized = $true
            } else {
                $homeLines = @(Get-Content -LiteralPath $homeFile -Encoding UTF8 -ErrorAction SilentlyContinue | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
                if ($homeLines.Count -gt 0) {
                    $candidateHome = $homeLines[$homeLines.Count - 1].Trim()
                    # Reject invalid component syntax, self-pointing tools.hulauncher/, or Android ResolverActivity
                    if (($candidateHome -match '^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$') -and
                        ($candidateHome -notmatch '^tools\.hulauncher/') -and
                        ($candidateHome -notmatch '^android/com\.android\.internal\.app\.ResolverActivity\z')) {
                        $savedHome = $candidateHome
                    }
                }
            }
        }
    }

    $backupComplete = $true
    $incompleteReason = ""
    if (-not $prevApkSafe) {
        $backupComplete = $false
        $incompleteReason = "prev-launcher.apk failed safe local path check (reparse point or unsafe path)"
    } elseif ($homeFileOversized) {
        $backupComplete = $false
        $incompleteReason = "home-resolver.txt exceeds 64 KiB size limit"
    } elseif (-not [string]::IsNullOrEmpty($selectedManifestErr)) {
        $backupComplete = $false
        $incompleteReason = $selectedManifestErr
    } elseif ($null -eq $selectedManifestObj -or (-not ($selectedManifestObj -is [System.Management.Automation.PSCustomObject]))) {
        $backupComplete = $false
        $incompleteReason = "backup-manifest.json is corrupt or unreadable JSON"
    } else {
        $svProp = $selectedManifestObj.PSObject.Properties['schemaVersion']
        $svValid = ($null -ne $svProp) -and ($null -ne $svProp.Value) -and
            (($svProp.Value -is [int]) -or ($svProp.Value -is [long])) -and ([long]$svProp.Value -eq 1L)
        if (-not $svValid) {
            $backupComplete = $false
            $incompleteReason = "backup manifest has missing or unsupported schemaVersion (expected integer 1)"
        }
        $installedProp = $selectedManifestObj.PSObject.Properties['prevLauncherInstalled']
        if (-not $backupComplete) {
            $null = $installedProp
        } elseif ($null -eq $installedProp) {
            $backupComplete = $false
            $incompleteReason = "backup manifest is missing required boolean field 'prevLauncherInstalled'"
        } elseif (-not ($installedProp.Value -is [bool])) {
            $backupComplete = $false
            $incompleteReason = "backup manifest field 'prevLauncherInstalled' is not a JSON boolean"
        } elseif ([bool]$installedProp.Value -eq $true) {
            $pulledProp = $selectedManifestObj.PSObject.Properties['prevLauncherPulled']
            $pulledOk = ($null -ne $pulledProp) -and ($pulledProp.Value -is [bool]) -and ([bool]$pulledProp.Value -eq $true)
            if (-not $pulledOk) {
                $backupComplete = $false
                $incompleteReason = "backup manifest indicates prevLauncherInstalled=true, but prevLauncherPulled is not boolean true"
            } elseif (-not $prevApkExists) {
                $backupComplete = $false
                $incompleteReason = "backup manifest indicates prevLauncherInstalled=true, but prev-launcher.apk is missing"
            } else {
                $prevApkItem = Get-Item -LiteralPath $prevApk -ErrorAction SilentlyContinue
                if ($null -eq $prevApkItem -or $prevApkItem.Length -le 0) {
                    $backupComplete = $false
                    $incompleteReason = "prev-launcher.apk in backup is empty (0 bytes) or unreadable"
                } else {
                    $shaProp = $selectedManifestObj.PSObject.Properties['prevLauncherSha256']
                    $expectedPrevSha = if ($null -ne $shaProp -and ($shaProp.Value -is [string])) {
                        $shaProp.Value.Trim().ToLowerInvariant()
                    } else { "" }
                    if ($expectedPrevSha -notmatch '^[0-9a-f]{64}\z') {
                        $backupComplete = $false
                        $incompleteReason = "backup manifest indicates prevLauncherInstalled=true, but prevLauncherSha256 is missing or not a valid 64-hex digest"
                    } else {
                        $actualPrevSha = (Get-FileHash -LiteralPath $prevApk -Algorithm SHA256).Hash.ToLowerInvariant()
                        if ($actualPrevSha -ne $expectedPrevSha) {
                            $backupComplete = $false
                            $incompleteReason = ("prev-launcher.apk SHA-256 mismatch (expected {0}, got {1})" -f $expectedPrevSha, $actualPrevSha)
                        }
                    }
                }
            }
        }
        if ($backupComplete) {
            $bcProp = $selectedManifestObj.PSObject.Properties['backupComplete']
            if ($null -ne $bcProp) {
                if ((-not ($bcProp.Value -is [bool])) -or (-not [bool]$bcProp.Value)) {
                    $backupComplete = $false
                    $incompleteReason = "backup manifest reports backupComplete is false or non-boolean"
                }
            }
        }
        if ($backupComplete) {
            $csfProp = $selectedManifestObj.PSObject.Properties['criticalSnapshotFailures']
            if ($null -ne $csfProp -and $null -ne $csfProp.Value) {
                $csfArr = @($csfProp.Value)
                if ($csfArr.Count -gt 0) {
                    $backupComplete = $false
                    $incompleteReason = ("backup manifest has {0} critical snapshot failure(s): {1}" -f $csfArr.Count, ($csfArr -join ", "))
                }
            }
        }
        if ($backupComplete) {
            $swProp = $selectedManifestObj.PSObject.Properties['snapshotWarnings']
            if ($null -ne $swProp -and $null -ne $swProp.Value) {
                $critFiles = @(
                    "home-resolver.txt", "default-input-method.txt",
                    "packages-f-u.txt", "packages-enabled.txt", "packages-disabled.txt",
                    "settings-system.txt", "settings-global.txt", "settings-secure.txt"
                )
                $badCrit = New-Object System.Collections.Generic.List[string]
                foreach ($w in @($swProp.Value)) {
                    if ($null -ne $w -and $null -ne $w.PSObject.Properties['file'] -and ($critFiles -icontains [string]$w.file)) {
                        $badCrit.Add([string]$w.file)
                    }
                }
                if ($badCrit.Count -gt 0) {
                    $backupComplete = $false
                    $incompleteReason = ("backup manifest snapshotWarnings include critical snapshot failure(s): {0}" -f ($badCrit -join ", "))
                }
            }
        }
    }

    return [PSCustomObject]@{
        Directory              = $latestDir
        PrevApk                = if ($backupComplete -and $prevApkExists) { $prevApk } else { "" }
        SavedHome              = $savedHome
        BackupComplete         = $backupComplete
        BackupIncompleteReason = $incompleteReason
    }
}

function Find-LauncherCrashEntry {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$LogLines,
        [AllowEmptyCollection()][AllowNull()][string[]]$LauncherPids
    )
    $hits = New-Object System.Collections.Generic.List[string]
    if ($null -eq $LogLines -or $LogLines.Count -eq 0) {
        return @()
    }
    $pidSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    if ($null -ne $LauncherPids) {
        foreach ($p in $LauncherPids) {
            if ($null -ne $p -and ($p -cmatch '^\d+\z')) { [void]$pidSet.Add($p) }
        }
    }

    $launcherExactPattern = '(?<![A-Za-z0-9_.])tools\.hulauncher(?![A-Za-z0-9_.])'
    $launcherTruncPattern = '\bpid\s+\d+\s+\((?:tools\.hulauncher|ools\.hulauncher|tools\.hulaunche)\)'

    # First pass: collect PIDs explicitly associated with tools.hulauncher (Java + AMS + native tombstones/libc)
    # Note: Linux comm is 15-char truncated, so "tools.hulauncher" (16 chars) appears as "(ools.hulauncher)" or "(tools.hulaunche)".
    foreach ($ln in $LogLines) {
        if ([string]::IsNullOrWhiteSpace($ln)) { continue }
        if ($ln -cmatch 'Process:\s*tools\.hulauncher(?:[:\s,]|$).*?PID:\s*(\d+)') {
            [void]$pidSet.Add($Matches[1])
        }
        if ($ln -cmatch 'Start proc\s+(\d+):tools\.hulauncher(?:[:/\s,]|$)') {
            [void]$pidSet.Add($Matches[1])
        }
        if ($ln -cmatch 'Process\s+tools\.hulauncher(?:[:\s]|$).*?\(pid\s+(\d+)\)') {
            [void]$pidSet.Add($Matches[1])
        }
        if ($ln -cmatch 'pid:\s*(\d+)\b.*>>>\s*tools\.hulauncher(?:[:\s]|<<<)') {
            [void]$pidSet.Add($Matches[1])
        }
        if ($ln -cmatch 'Fatal signal\s+\d+.*\bpid\s+(\d+)\s+\((?:tools\.hulauncher|ools\.hulauncher|tools\.hulaunche)\)') {
            [void]$pidSet.Add($Matches[1])
        }
    }

    $nativeSignalPattern = 'Fatal signal|SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS'
    $exceptionClassPattern = 'NoClassDefFoundError|NoSuchMethodError|VerifyError|UnsatisfiedLinkError|OutOfMemoryError'
    $anrPattern = 'ANR in\s+tools\.hulauncher(?![A-Za-z0-9_.])'
    $strictCrashPattern = 'FATAL EXCEPTION|\b[EF][\s/]+AndroidRuntime\b|' + $exceptionClassPattern + '|' + $anrPattern + '|' + $nativeSignalPattern

    $isLogcatNonDebug = {
        param([string]$Txt)
        if ($Txt -cmatch '^\S+\s+\S+\s+\d+\s+\d+\s+[VDIWEFA]\s+([^\s:]+)') {
            return ($Matches[1] -cne "DEBUG")
        }
        if ($Txt -cmatch '^[VDIWEFA]/([^\s(:]+)') {
            return ($Matches[1] -cne "DEBUG")
        }
        return $false
    }

    $startedLauncherPids = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    $count = $LogLines.Count
    for ($i = 0; $i -lt $count; $i++) {
        $line = $LogLines[$i]
        if ([string]::IsNullOrWhiteSpace($line)) { continue }

        # Track smoke-window Start proc PIDs in chronological order (avoids pre-start am start -S kills)
        if ($line -cmatch 'Start proc\s+(\d+):tools\.hulauncher(?:[:/\s,]|$)') {
            [void]$startedLauncherPids.Add($Matches[1])
            continue
        }

        # Detect smoke-window death/respawn (e.g. LMK/OOM SIGKILL) for PIDs started during this smoke window
        if ($startedLauncherPids.Count -gt 0 -and
            ($line -cmatch 'Process\s+tools\.hulauncher(?:[:\s]|$).*?\(pid\s+(\d+)\)\s+has\s+died') -and
            $startedLauncherPids.Contains($Matches[1])) {
            $hits.Add(("[L{0}] {1}" -f ($i + 1), $line))
            continue
        }

        # Parse logcat header (threadtime or brief) for severity & tag gating
        $hasHeader = $false
        $linePid = ""
        $lineLevel = ""
        $lineTag = ""
        if ($line -cmatch '^\S+\s+\S+\s+(\d+)\s+\d+\s+([VDIWEFA])\s+([^\s:]+)') {
            $hasHeader = $true
            $linePid = $Matches[1]
            $lineLevel = $Matches[2]
            $lineTag = $Matches[3]
        } elseif ($line -cmatch '^([VDIWEFA])/([^\s(:]+)(?:\(\s*(\d+)\))?') {
            $hasHeader = $true
            $lineLevel = $Matches[1]
            $lineTag = $Matches[2]
            $linePid = if ($Matches[3]) { $Matches[3] } else { "" }
        }

        $isCandidate = $false
        if ($hasHeader) {
            if ($lineLevel -ceq "E" -or $lineLevel -ceq "F" -or $lineLevel -ceq "A") {
                if (($line -cmatch $strictCrashPattern) -or
                    ($lineLevel -ceq "F" -and ($lineTag -cmatch '^(?:art|OpenGLRenderer|libc)\z'))) {
                    $isCandidate = $true
                }
            } elseif ($lineLevel -ceq "W") {
                if (($lineTag -cmatch '^(?:art|System\.err|ActivityManager)\z') -and
                    (($line -cmatch $exceptionClassPattern) -or ($line -cmatch $anrPattern))) {
                    $isCandidate = $true
                }
            }
        } else {
            if ($line -cmatch $strictCrashPattern) {
                $isCandidate = $true
            }
        }

        if (-not $isCandidate) { continue }

        $belongsToLauncher = $false
        $isAndroidRuntime = ($lineTag -ceq "AndroidRuntime")

        if ($isAndroidRuntime) {
            if ($line -cmatch 'Process:\s*tools\.hulauncher(?:[:\s,]|$)') {
                $belongsToLauncher = $true
            } elseif ($pidSet.Count -gt 0 -and (-not [string]::IsNullOrEmpty($linePid)) -and $pidSet.Contains($linePid)) {
                $belongsToLauncher = $true
            }
        } else {
            if (($line -cmatch $launcherExactPattern) -or ($line -cmatch $launcherTruncPattern)) {
                $belongsToLauncher = $true
            }
            if ((-not $belongsToLauncher) -and $pidSet.Count -gt 0 -and (-not [string]::IsNullOrEmpty($linePid)) -and $pidSet.Contains($linePid)) {
                $belongsToLauncher = $true
            }
            if ((-not $belongsToLauncher) -and $pidSet.Count -gt 0 -and ($line -cmatch '\bpid[:\s]+(\d+)\b')) {
                if ($pidSet.Contains($Matches[1])) {
                    $belongsToLauncher = $true
                }
            }
        }

        if ((-not $belongsToLauncher) -and ($line -cmatch 'FATAL EXCEPTION')) {
            $extractCtxPid = {
                param([string]$Txt)
                if ($Txt -cmatch '^\S+\s+\S+\s+(\d+)\s+\d+\s+[VDIWEFA]\s+') {
                    return $Matches[1]
                }
                if ($Txt -cmatch '^[VDIWEFA]/[^\s(:]+\(\s*(\d+)\)') {
                    return $Matches[1]
                }
                return ""
            }
            $fatalLinePid = $linePid
            $endIdx = [Math]::Min($count - 1, $i + 25)
            for ($j = $i + 1; $j -le $endIdx; $j++) {
                $ctxLine = $LogLines[$j]
                if ($ctxLine -cmatch 'FATAL EXCEPTION') {
                    break
                }
                if ($ctxLine -cmatch 'Process:\s*([A-Za-z0-9_.:-]+)') {
                    $ctxPid = & $extractCtxPid $ctxLine
                    if ([string]::IsNullOrEmpty($fatalLinePid) -or [string]::IsNullOrEmpty($ctxPid) -or ($ctxPid -ceq $fatalLinePid)) {
                        if ($ctxLine -cmatch 'Process:\s*tools\.hulauncher(?:[:\s,]|$)') {
                            $belongsToLauncher = $true
                        }
                        break
                    }
                    continue
                }
                if ($ctxLine -cmatch '\b[EF][\s/]+AndroidRuntime\b') {
                    $ctxPid = & $extractCtxPid $ctxLine
                    if ([string]::IsNullOrEmpty($fatalLinePid) -or [string]::IsNullOrEmpty($ctxPid) -or ($ctxPid -ceq $fatalLinePid)) {
                        if ($pidSet.Count -gt 0 -and (-not [string]::IsNullOrEmpty($ctxPid)) -and $pidSet.Contains($ctxPid)) {
                            $belongsToLauncher = $true
                            break
                        }
                    }
                }
            }
        }

        # For debuggerd/tombstone native signal lines, look around within the same tombstone block
        # ignoring interleaved non-DEBUG logcat lines (scan up to 15 DEBUG lines / 60 raw lines).
        if ((-not $belongsToLauncher) -and ($line -cmatch $nativeSignalPattern)) {
            $debugSeen = 0
            $rawScanned = 0
            for ($j = $i - 1; $j -ge 0 -and $rawScanned -lt 60 -and $debugSeen -lt 15; $j--) {
                $rawScanned++
                $ctxLine = $LogLines[$j]
                if (& $isLogcatNonDebug $ctxLine) { continue }
                $debugSeen++
                if ($ctxLine -cmatch '>>>\s*tools\.hulauncher(?:[:\s]|<<<)') {
                    $belongsToLauncher = $true
                    break
                }
                if ($pidSet.Count -gt 0 -and ($ctxLine -cmatch '\bpid:\s*(\d+)\b') -and $pidSet.Contains($Matches[1])) {
                    $belongsToLauncher = $true
                    break
                }
                if ($ctxLine -cmatch '\*\*\* \*\*\* \*\*\*|>>>\s*[A-Za-z0-9_.]+') {
                    break
                }
            }
            if (-not $belongsToLauncher) {
                $debugSeen = 0
                $rawScanned = 0
                for ($j = $i + 1; $j -lt $count -and $rawScanned -lt 60 -and $debugSeen -lt 15; $j++) {
                    $rawScanned++
                    $ctxLine = $LogLines[$j]
                    if (& $isLogcatNonDebug $ctxLine) { continue }
                    $debugSeen++
                    if ($ctxLine -cmatch '\*\*\* \*\*\* \*\*\*') {
                        break
                    }
                    if ($ctxLine -cmatch '>>>\s*tools\.hulauncher(?:[:\s]|<<<)') {
                        $belongsToLauncher = $true
                        break
                    }
                    if ($pidSet.Count -gt 0 -and ($ctxLine -cmatch '\bpid:\s*(\d+)\b') -and $pidSet.Contains($Matches[1])) {
                        $belongsToLauncher = $true
                        break
                    }
                    if ($ctxLine -cmatch '>>>\s*[A-Za-z0-9_.]+') {
                        break
                    }
                }
            }
        }

        if ($belongsToLauncher) {
            $hits.Add(("[L{0}] {1}" -f ($i + 1), $line))
        }
    }
    return $hits.ToArray()
}
Set-Alias -Name Find-LauncherCrashLines -Value Find-LauncherCrashEntry -WhatIf:$false

function Restore-VerifierAdbInstallSetting {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [AllowNull()][AllowEmptyString()][string]$PriorValue,
        [bool]$WasMutated
    )
    if (-not $WasMutated) {
        return [PSCustomObject]@{
            Restored = $false
            Action   = "skipped_unchanged"
            Success  = $true
            Command  = ""
            Combined = ""
        }
    }

    $priorTrimmed = if ($null -eq $PriorValue) { $null } else { $PriorValue.Trim() }
    $quotedKey = Format-PosixSingleQuoted -Value "verifier_verify_adb_installs"
    if ($null -eq $priorTrimmed -or $priorTrimmed -eq "null") {
        $cmd = "settings delete global {0}" -f $quotedKey
        $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $cmd -TimeoutSec 20 -AllowNonZero
        $ok = Test-AdbShellMutationSucceeded -Result $res
        return [PSCustomObject]@{
            Restored = $ok
            Action   = "delete"
            Success  = $ok
            Command  = $cmd
            Combined = $res.Combined.Trim()
        }
    }

    $quotedVal = Format-PosixSingleQuoted -Value $priorTrimmed
    $cmd = "settings put global {0} {1}" -f $quotedKey, $quotedVal
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $cmd -TimeoutSec 20 -AllowNonZero
    $ok = Test-AdbShellMutationSucceeded -Result $res
    return [PSCustomObject]@{
        Restored = $ok
        Action   = "put"
        Success  = $ok
        Command  = $cmd
        Combined = $res.Combined.Trim()
    }
}

function Enable-LauncherNotificationListener {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial
    )
    $listenerComp = "tools.hulauncher/tools.hulauncher.service.MediaNotificationListener"
    $listenerShort = "tools.hulauncher/.service.MediaNotificationListener"
    Write-Host "[INSTALL] Allowing NotificationListener: $listenerComp" -ForegroundColor Cyan
    $allowListenerRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("cmd notification allow_listener {0}" -f $listenerComp) -TimeoutSec 20 -AllowNonZero
    if ($allowListenerRes.ExitCode -ne 0) {
        Write-Warning ("cmd notification allow_listener returned exit {0}: {1}" -f $allowListenerRes.ExitCode, $allowListenerRes.Combined.Trim())
    }

    $parseEntries = {
        param([string]$RawValue)
        $list = New-Object System.Collections.Generic.List[string]
        if (-not [string]::IsNullOrWhiteSpace($RawValue) -and $RawValue.Trim() -ne "null") {
            foreach ($part in ($RawValue -split ':')) {
                $t = $part.Trim()
                if (-not [string]::IsNullOrWhiteSpace($t)) {
                    $list.Add($t)
                }
            }
        }
        return , $list
    }

    $enabledListeners = Get-AndroidSettingValue -AdbPath $AdbPath -Serial $Serial -Namespace "secure" -Key "enabled_notification_listeners"
    $readFailed = ($null -eq $enabledListeners)
    $listenerEntries = & $parseEntries $enabledListeners
    $listenerVerified = (-not $readFailed) -and (($listenerEntries -contains $listenerComp) -or ($listenerEntries -contains $listenerShort))
    $usedFallback = $false

    if (($allowListenerRes.ExitCode -ne 0) -or (-not $listenerVerified)) {
        if ($readFailed) {
            Write-Warning "Skipping settings put fallback for secure/enabled_notification_listeners because reading the current value failed (preventing overwrite of existing listeners)."
        } else {
            $usedFallback = $true
            $merged = New-Object System.Collections.Generic.List[string]
            foreach ($entry in $listenerEntries) {
                if (-not $merged.Contains($entry)) {
                    $merged.Add($entry)
                }
            }
            if ((-not $merged.Contains($listenerComp)) -and (-not $merged.Contains($listenerShort))) {
                $merged.Add($listenerComp)
            }
            $mergedValue = $merged -join ":"
            $putCmd = "settings put secure {0} {1}" -f (Format-PosixSingleQuoted -Value "enabled_notification_listeners"), (Format-PosixSingleQuoted -Value $mergedValue)
            Write-Host ("[INSTALL] Falling back to settings put secure enabled_notification_listeners ...") -ForegroundColor Yellow
            $putRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $putCmd -TimeoutSec 20 -AllowNonZero
            if ($putRes.ExitCode -ne 0) {
                Write-Warning ("settings put secure enabled_notification_listeners returned exit {0}: {1}" -f $putRes.ExitCode, $putRes.Combined.Trim())
            }
            $enabledListeners = Get-AndroidSettingValue -AdbPath $AdbPath -Serial $Serial -Namespace "secure" -Key "enabled_notification_listeners"
            $listenerEntries = & $parseEntries $enabledListeners
            $listenerVerified = ($null -ne $enabledListeners) -and (($listenerEntries -contains $listenerComp) -or ($listenerEntries -contains $listenerShort))
        }
    }

    $activeBound = $false
    $warnedUnbound = $false
    if ($listenerVerified) {
        # PROTO-017 / BUG-072: Always verify live bound status via dumpsys notification (with bounded retry)
        # on BOTH primary allow_listener and settings put fallback paths; never blindly claim ActiveBound=True.
        for ($bindAttempt = 1; $bindAttempt -le 3; $bindAttempt++) {
            $notifDumpRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "dumpsys notification" -TimeoutSec 30 -AllowNonZero
            $activeBound = ($notifDumpRes.ExitCode -eq 0) -and (Test-NotificationListenerActiveBound -Lines $notifDumpRes.Lines)
            if ($activeBound) {
                break
            }
            if ($bindAttempt -lt 3) {
                Start-Sleep -Milliseconds 500
            }
        }
        if (-not $activeBound) {
            $lowRamRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.config.low_ram" -TimeoutSec 15 -AllowNonZero
            $lowRamVal = if ($null -ne $lowRamRes -and $lowRamRes.ExitCode -eq 0) { $lowRamRes.StdOut.Trim() } else { "" }
            $listenerVerified = $false
            $warnedUnbound = $true
            $pathLabel = if ($usedFallback) { "settings put fallback" } else { "allow_listener primary path" }
            Write-Warning ("enabled_notification_listeners contains MediaNotificationListener ({0}), but dumpsys notification shows ActiveBound=false (ro.config.low_ram='{1}'). Android 9 Pie devices with ro.config.low_ram=true block NotificationListenerService binding (API 27+)." -f $pathLabel, $lowRamVal)
        }
    }

    if ($listenerVerified) {
        Write-Host ("[INSTALL] enabled_notification_listeners verified (ActiveBound={0}): {1}" -f $activeBound, $enabledListeners) -ForegroundColor Green
    } elseif (-not $warnedUnbound) {
        Write-Warning ("NotificationListener not found in enabled_notification_listeners ('{0}'). Note: Android 9 Pie devices with ro.config.low_ram=true may restrict NotificationListenerService binding unless granted/whitelisted in Settings." -f $enabledListeners)
    }

    return [PSCustomObject]@{
        Verified         = $listenerVerified
        ActiveBound      = $activeBound
        UsedFallback     = $usedFallback
        EnabledListeners = $enabledListeners
    }
}

function Invoke-LauncherArtProfileCompile {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$LogDir
    )
    Write-Host "[DEXOPT] Triggering ProfileInstaller broadcast before speed-profile compile ..." -ForegroundColor Cyan
    $profInfo = Invoke-LauncherProfileInstallBroadcast -AdbPath $AdbPath -Serial $Serial
    $profileRes = $profInfo.BroadcastResult
    $profileResultCode = $profInfo.ResultCode
    $profileInstalledOk = $profInfo.BroadcastSucceeded
    $profileFileCheck = $profInfo.ProfileFileCheck
    if ($profileInstalledOk) {
        $resultMeaning = if ($profileResultCode -eq 1) { "RESULT_INSTALL_SUCCESS" } else { "RESULT_ALREADY_INSTALLED" }
        Write-Host ("  [PROFILE] INSTALL_PROFILE broadcast result={0} ({1})" -f $profileResultCode, $resultMeaning) -ForegroundColor Green
    } else {
        Write-Warning ("  [PROFILE] Unexpected INSTALL_PROFILE broadcast response (exit={0} result={1}): {2}" -f $profileRes.ExitCode, $profileResultCode, $profileRes.Combined.Trim())
        if ($profileFileCheck.NonEmpty) {
            Write-Host ("  [PROFILE] Verified non-empty profile on device ({0} bytes)." -f $profileFileCheck.MaxBytes) -ForegroundColor Yellow
        } else {
            Write-Warning ("  [PROFILE] Could not verify non-empty primary.prof/cur.prof (status={0}, bytes={1}); ART speed-profile may compile an empty profile." -f $profileFileCheck.Status, $profileFileCheck.MaxBytes)
        }
    }

    Write-Host "[DEXOPT] Running: cmd package compile -m speed-profile -f tools.hulauncher" -ForegroundColor Cyan
    $compileRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "cmd package compile -m speed-profile -f tools.hulauncher" -TimeoutSec 120 -AllowNonZero
    $compileSucceeded = Test-AdbShellMutationSucceeded -Result $compileRes
    if ($compileSucceeded) {
        Write-Host ("  compile exit={0}: {1}" -f $compileRes.ExitCode, $compileRes.Combined.Trim()) -ForegroundColor Gray
    } else {
        Write-Warning ("  [DEXOPT] cmd package compile failed (exit={0}): {1}" -f $compileRes.ExitCode, $compileRes.Combined.Trim())
    }

    $dexoptRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "dumpsys package dexopt" -TimeoutSec 45 -AllowNonZero
    $dexoptSnippet = New-Object System.Collections.Generic.List[string]
    $capture = $false
    foreach ($ln in $dexoptRes.Lines) {
        if ($ln -match '^\s*\[tools\.hulauncher\]') {
            $capture = $true
            $dexoptSnippet.Add($ln)
            continue
        }
        if ($capture) {
            if ($ln -match '^\s*\[' -or $ln -match '^\S') { break }
            if (-not [string]::IsNullOrWhiteSpace($ln)) {
                $dexoptSnippet.Add($ln)
            }
        }
    }
    $snippetJoined = $dexoptSnippet -join "`n"
    $profileVerifiedNonEmpty = $profileInstalledOk -or ($null -ne $profileFileCheck -and $profileFileCheck.NonEmpty)
    $dexoptShowsSpeedProfile = ($snippetJoined -match 'status=speed-profile\b')
    $speedProfileAchieved = $compileSucceeded -and $dexoptShowsSpeedProfile -and $profileVerifiedNonEmpty
    $profileStatusNote = if ($profileInstalledOk) { "broadcast_ok" } elseif ($null -ne $profileFileCheck) { $profileFileCheck.Status } else { "unverified" }
    $dexoptText = "profile broadcast exit=$($profileRes.ExitCode) result=$profileResultCode profileCheck=$profileStatusNote`n$($profileRes.Combined)`ncompile command exit=$($compileRes.ExitCode)`n$($compileRes.Combined)`nspeedProfileAchieved=$speedProfileAchieved`n--- dumpsys package dexopt [tools.hulauncher] ---`n" + $snippetJoined + "`n"
    Save-Utf8File -Path (Join-Path $LogDir "dexopt-status.txt") -Content $dexoptText
    if ($dexoptSnippet.Count -gt 0) {
        if ($speedProfileAchieved) {
            Write-Host "[DEXOPT] Verified status=speed-profile with populated ART profile in dumpsys package dexopt:" -ForegroundColor Green
        } elseif ($dexoptShowsSpeedProfile -and (-not $profileVerifiedNonEmpty)) {
            Write-Warning "[DEXOPT] dumpsys reports status=speed-profile, but INSTALL_PROFILE broadcast failed and non-empty primary.prof/cur.prof was NOT verified:"
        } else {
            Write-Warning "[DEXOPT] status=speed-profile NOT observed in dumpsys package dexopt for tools.hulauncher:"
        }
        $dexoptSnippet | ForEach-Object { Write-Host "  $_" -ForegroundColor Gray }
    } else {
        Write-Warning "[DEXOPT] [tools.hulauncher] section not found in dumpsys package dexopt (status=speed-profile not verified); full log saved to dexopt-status.txt."
    }

    return [PSCustomObject]@{
        ProfileBroadcastExit    = $profileRes.ExitCode
        ProfileResultCode       = $profileResultCode
        ProfileVerifiedNonEmpty = $profileVerifiedNonEmpty
        CompileExitCode         = $compileRes.ExitCode
        CompileSucceeded        = $compileSucceeded
        SpeedProfileAchieved    = $speedProfileAchieved
    }
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$validatedSerial = Assert-ValidBenchCliSerial -Serial $Serial -ExplicitlyBound:$PSBoundParameters.ContainsKey("Serial")
$useDefaultApkPath = -not $PSBoundParameters.ContainsKey("ApkPath")
$preResolvedApk = ""
if (-not $useDefaultApkPath) {
    if ([string]::IsNullOrWhiteSpace($ApkPath)) {
        throw "Invalid -ApkPath: path cannot be empty."
    }
    $preResolvedApk = Resolve-BenchFilePath -InputPath $ApkPath -BenchDir $PSScriptRoot -PreferBenchDir:$false
    if (-not (Test-Path -LiteralPath $preResolvedApk -PathType Leaf)) {
        throw "APK file not found: $preResolvedApk (input: $ApkPath). Run .\build.ps1 first."
    }
}
$targetDesc = if ([string]::IsNullOrWhiteSpace($validatedSerial)) { "YT5760B USB ADB device" } else { $validatedSerial }
$actionDesc = "Install DriveDeck OS APK and run Gate-0 smoke test (SetDefaultHome={0}, AllowUninstall={1}, Force={2}, ApkPath={3})" -f [bool]$SetDefaultHome, [bool]$AllowUninstall, [bool]$Force, $ApkPath
if (-not $PSCmdlet.ShouldProcess($targetDesc, $actionDesc)) {
    return
}

$paths = Get-BenchPathSet -BenchDir $PSScriptRoot
$resolvedApk = if (-not [string]::IsNullOrEmpty($preResolvedApk)) {
    $preResolvedApk
} else {
    Resolve-BenchFilePath -InputPath $ApkPath -BenchDir $PSScriptRoot -PreferBenchDir:$true
}
if (-not (Test-Path -LiteralPath $resolvedApk -PathType Leaf)) {
    throw "APK file not found: $resolvedApk (input: $ApkPath). Run .\build.ps1 first."
}
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $validatedSerial

Write-Host "[INSTALL] ADB    : $adb" -ForegroundColor Cyan
Write-Host "[INSTALL] Device : $deviceSerial" -ForegroundColor Cyan

# 1. Verify APK and cross-check out/apk-sha256.txt if present
$apkSize = (Get-Item -LiteralPath $resolvedApk).Length
$apkSha256 = (Get-FileHash -LiteralPath $resolvedApk -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Host ("[INSTALL] APK    : {0} ({1} bytes)" -f $resolvedApk, $apkSize) -ForegroundColor Cyan
Write-Host ("[INSTALL] SHA256 : {0}" -f $apkSha256) -ForegroundColor Cyan

$siblingShaFile = Join-Path (Split-Path -Parent $resolvedApk) "apk-sha256.txt"
$maxShaFileBytes = 65536L
if (Test-Path -LiteralPath $siblingShaFile -PathType Leaf) {
    $siblingShaFile = Assert-SafeLocalFilePath -Path $siblingShaFile
    $shaFileItem = Get-Item -LiteralPath $siblingShaFile -ErrorAction Stop
    if ($shaFileItem.Length -gt $maxShaFileBytes) {
        $msg = "apk-sha256.txt at '$siblingShaFile' exceeds 64 KiB size limit ($($shaFileItem.Length) bytes)."
        if (-not $SkipSignatureVerification) {
            throw "$msg Re-run .\build.ps1 or pass -SkipSignatureVerification for an explicit unsafe override."
        }
        Write-Warning "UNSAFE OVERRIDE (-SkipSignatureVerification): $msg"
    } else {
        $rawHash = Get-Content -LiteralPath $siblingShaFile -Raw -Encoding UTF8 -ErrorAction SilentlyContinue
        if (-not [string]::IsNullOrWhiteSpace($rawHash)) {
            $shaFileText = $rawHash.Trim()
            $apkLeafName = Split-Path -Leaf $resolvedApk
            $expectedSha = ""
            $listedLeafName = ""
            $invalidFilenameErr = ""
            if ($shaFileText -match '(?m)^\s*([0-9a-fA-F]{64})(?:\s+\*?([^\r\n]+?))?\s*$') {
                $expectedSha = $Matches[1].ToLowerInvariant()
                if ($Matches.ContainsKey(2) -and (-not [string]::IsNullOrWhiteSpace($Matches[2]))) {
                    $listedRaw = $Matches[2].Trim()
                    $invalidPathChars = [System.IO.Path]::GetInvalidPathChars()
                    $hasBadPathChar = ($listedRaw.IndexOfAny($invalidPathChars) -ge 0) -or ($listedRaw.IndexOf('"') -ge 0) -or ($listedRaw.IndexOf("'") -ge 0) -or ($listedRaw -match '[\x00-\x1F\x7F]') -or ($listedRaw -match '(?:^|[\\/])\.\.(?:[\\/]|\z)')
                    if ($hasBadPathChar) {
                        $invalidFilenameErr = "apk-sha256.txt at '$siblingShaFile' contains an invalid filename token '$listedRaw'."
                    } else {
                        $listedLeafName = [System.IO.Path]::GetFileName(($listedRaw -replace '\\', '/'))
                    }
                }
            } elseif ($shaFileText -match '(?<![0-9a-fA-F])([0-9a-fA-F]{64})(?![0-9a-fA-F])') {
                $expectedSha = $Matches[1].ToLowerInvariant()
            }

            if (-not [string]::IsNullOrEmpty($invalidFilenameErr)) {
                if (-not $SkipSignatureVerification) {
                    throw "$invalidFilenameErr Re-run .\build.ps1 or pass -SkipSignatureVerification for an explicit unsafe override."
                }
                Write-Warning "UNSAFE OVERRIDE (-SkipSignatureVerification): $invalidFilenameErr"
            } elseif (-not [string]::IsNullOrEmpty($expectedSha)) {
                if ((-not [string]::IsNullOrWhiteSpace($listedLeafName)) -and ($listedLeafName -ine $apkLeafName)) {
                    $msg = "apk-sha256.txt at '$siblingShaFile' lists filename '$listedLeafName', which does not match target APK '$apkLeafName'."
                    if (-not $SkipSignatureVerification) {
                        throw "$msg Re-run .\build.ps1 or pass -SkipSignatureVerification for an explicit unsafe override."
                    }
                    Write-Warning "UNSAFE OVERRIDE (-SkipSignatureVerification): $msg"
                } elseif ($expectedSha -eq $apkSha256) {
                    Write-Host "[INSTALL] SHA-256 cross-check against apk-sha256.txt: PASS" -ForegroundColor Green
                } else {
                    $msg = "APK SHA-256 mismatch vs $siblingShaFile (expected $expectedSha, got $apkSha256)."
                    if (-not $SkipSignatureVerification) {
                        throw "$msg Re-run .\build.ps1 or pass -SkipSignatureVerification for an explicit unsafe override."
                    }
                    Write-Warning "UNSAFE OVERRIDE (-SkipSignatureVerification): $msg"
                }
            } else {
                $msg = "apk-sha256.txt at '$siblingShaFile' does not contain a valid 64-hex SHA-256 digest."
                if (-not $SkipSignatureVerification) {
                    throw "$msg Re-run .\build.ps1 or pass -SkipSignatureVerification for an explicit unsafe override."
                }
                Write-Warning "UNSAFE OVERRIDE (-SkipSignatureVerification): $msg"
            }
        } else {
            $msg = "apk-sha256.txt at '$siblingShaFile' is empty."
            if (-not $SkipSignatureVerification) {
                throw "$msg Re-run .\build.ps1 or pass -SkipSignatureVerification for an explicit unsafe override."
            }
            Write-Warning "UNSAFE OVERRIDE (-SkipSignatureVerification): $msg"
        }
    }
} else {
    $missingShaMsg = "Expected sibling SHA-256 file '$siblingShaFile' is missing next to APK '$resolvedApk'."
    if (-not $SkipSignatureVerification) {
        throw "$missingShaMsg Generate apk-sha256.txt via .\build.ps1 or pass -SkipSignatureVerification for an explicit unsafe override."
    }
    Write-Warning "UNSAFE OVERRIDE (-SkipSignatureVerification): $missingShaMsg"
}

# 1b. Verify APK signing certificate pin via apksigner (mandatory under -Force; only -SkipSignatureVerification overrides)
$expectedCertPin = Get-InstallExpectedCertSha256 -RepoRoot $paths.RepoRoot
try {
    $verifiedCertSha = Invoke-ApkSignatureVerification -ApkPath $resolvedApk -RepoRoot $paths.RepoRoot -ExpectedSha256 $expectedCertPin
    Write-Host ("[INSTALL] apksigner cert pin check: PASS ({0})" -f $verifiedCertSha) -ForegroundColor Green
} catch {
    if (-not $SkipSignatureVerification) {
        throw
    }
    Write-Warning ("[INSTALL] UNSAFE OVERRIDE (-SkipSignatureVerification): apksigner cert pin check bypassed: {0}" -f $_.Exception.Message)
}

# 2. Require complete pre-flash backup matching this device serial unless -Force is passed
$latestBackup = Find-LatestBackupInfo -BackupsRoot $paths.BackupsRoot -DeviceSerial $deviceSerial
if ($null -eq $latestBackup) {
    if (-not $Force) {
        throw "No pre-flash backup for serial '$deviceSerial' found in '$($paths.BackupsRoot)'. Run .\tools\bench\01-backup.ps1 -Serial $deviceSerial first (or pass -Force to bypass)."
    }
    Write-Warning "No pre-flash backup for serial '$deviceSerial' found in '$($paths.BackupsRoot)'. Continuing ONLY because -Force was passed."
} else {
    if (-not $latestBackup.BackupComplete) {
        $incMsg = "Pre-flash backup at '$($latestBackup.Directory)' is incomplete: $($latestBackup.BackupIncompleteReason)."
        if (-not $Force) {
            throw "$incMsg Re-run .\tools\bench\01-backup.ps1 -Serial $deviceSerial (or pass -Force to bypass)."
        }
        Write-Warning "$incMsg Continuing ONLY because -Force was passed."
    }
    Write-Host ("[INSTALL] Latest backup: {0}" -f $latestBackup.Directory) -ForegroundColor Green
}

[void](Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial)

# 3. Snapshot prior Play Protect ADB verifier setting, temporarily set to 0 ONLY around APK installation,
#    and ALWAYS restore original value (or delete if originally unset) inside finally BEFORE Gate-0 & ART compile!
$priorVerifierSetting = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace "global" -Key "verifier_verify_adb_installs" -ThrowOnError
$verifierMutated = $false
$verifierRestoreFailed = $false
$scriptExitCode = 0

try {
    if ($priorVerifierSetting -ne "0") {
        $priorDisp = if ($priorVerifierSetting -eq "null") { "<unset>" } else { $priorVerifierSetting }
        Write-Host ("[INSTALL] Temporarily setting global/verifier_verify_adb_installs = 0 (prior: '{0}'; will restore immediately after install) ..." -f $priorDisp) -ForegroundColor Cyan
        $verifierKeyQuoted = Format-PosixSingleQuoted -Value "verifier_verify_adb_installs"
        $verifierMutated = $true
        $putVerifierRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("settings put global {0} '0'" -f $verifierKeyQuoted) -TimeoutSec 20
        if (-not (Test-AdbShellMutationSucceeded -Result $putVerifierRes)) {
            throw ("Failed to temporarily set global/verifier_verify_adb_installs='0': {0}" -f $putVerifierRes.Combined.Trim())
        }
    } else {
        Write-Host "[INSTALL] global/verifier_verify_adb_installs is already '0' (no temporary mutation needed)." -ForegroundColor DarkGray
    }

    # 4. Install APK (adb install -r -d), aborting cleanly on signature mismatch unless -AllowUninstall
    Write-Host "[INSTALL] Running: adb install -r -d $resolvedApk" -ForegroundColor Cyan
    $installRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("install", "-r", "-d", $resolvedApk) -TimeoutSec 180 -AllowNonZero
    $installOut = $installRes.Combined.Trim()
    Write-Host $installOut

    $sigMismatch = ($installOut -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE|INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES')
    if ($installRes.ExitCode -ne 0 -or ($installOut -notmatch '(?m)^Success\s*$')) {
        if ($sigMismatch) {
            if (-not $AllowUninstall) {
                Write-Host ""
                Write-Host "[ABORT] INSTALL_FAILED_UPDATE_INCOMPATIBLE (signing certificate mismatch)." -ForegroundColor Red
                Write-Host "        Refusing to uninstall existing tools.hulauncher automatically (that would wipe SharedPreferences)." -ForegroundColor Red
                Write-Host "        Verify keystore/launcher.keystore or re-run explicitly with -AllowUninstall if a clean reinstall is intended." -ForegroundColor Yellow
                $scriptExitCode = 1
            } else {
                $altHomeCheck = Test-AlternateHomeLauncherPresent -AdbPath $adb -Serial $deviceSerial
                if (-not $altHomeCheck.HasAlternate) {
                    if (-not $Force) {
                        throw "HARD SAFETY BLOCK: Refusing -AllowUninstall because no alternate HOME launcher was verified on device (risk of leaving head unit without any HOME app). Ensure stock OEM launcher (e.g. com.android.launcher) is enabled or pass -Force to override."
                    }
                    Write-Warning "[INSTALL] No alternate HOME launcher detected; proceeding with -AllowUninstall ONLY because -Force was passed."
                } else {
                    Write-Host ("[INSTALL] Verified alternate HOME fallback before uninstall: {0}" -f ($altHomeCheck.AlternateHomes -join ", ")) -ForegroundColor Green
                }
                Write-Warning "-AllowUninstall specified: uninstalling existing tools.hulauncher before clean install..."
                $uninstRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("uninstall", "tools.hulauncher") -TimeoutSec 60 -AllowNonZero
                $uninstOut = $uninstRes.Combined.Trim()
                if ($uninstRes.ExitCode -ne 0 -or ($uninstOut -notmatch '(?m)^Success\s*$')) {
                    throw ("Failed to uninstall existing tools.hulauncher before clean install (exit {0}): {1}" -f $uninstRes.ExitCode, $uninstOut)
                }
                $installRes2 = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("install", "-r", "-d", $resolvedApk) -TimeoutSec 180 -AllowNonZero
                Write-Host $installRes2.Combined.Trim()
                if ($installRes2.ExitCode -ne 0 -or ($installRes2.Combined -notmatch '(?m)^Success\s*$')) {
                    $rbHints = New-Object System.Collections.Generic.List[string]
                    if ($null -ne $latestBackup -and (-not [string]::IsNullOrWhiteSpace($latestBackup.PrevApk))) {
                        $rbHints.Add(("Reinstall backed-up APK: adb -s {0} install -r -d {1}" -f $deviceSerial, (Format-PsSingleQuoted -Value $latestBackup.PrevApk)))
                    }
                    if ($altHomeCheck.HasAlternate) {
                        $rbHints.Add(("Restore fallback HOME: adb -s {0} shell cmd package set-home-activity {1}" -f $deviceSerial, $altHomeCheck.AlternateHomes[0]))
                    }
                    $hintSuffix = if ($rbHints.Count -gt 0) { " Rollback steps: " + ($rbHints -join " ; ") } else { "" }
                    throw ("Clean install after uninstall failed (exit {0}): {1}.{2}" -f $installRes2.ExitCode, $installRes2.Combined.Trim(), $hintSuffix)
                }
            }
        } else {
            throw ("APK installation failed (exit {0}): {1}" -f $installRes.ExitCode, $installOut)
        }
    }
}
finally {
    if ($verifierMutated) {
        $manualShellCmd = if ($null -eq $priorVerifierSetting -or $priorVerifierSetting.Trim() -eq "null") {
            "settings delete global 'verifier_verify_adb_installs'"
        } else {
            "settings put global 'verifier_verify_adb_installs' {0}" -f (Format-PosixSingleQuoted -Value $priorVerifierSetting.Trim())
        }
        $manualRecoveryCmd = "& {0} -s {1} shell {2}" -f (Format-PsSingleQuoted -Value $adb), (Format-PsSingleQuoted -Value $deviceSerial), (Format-PsSingleQuoted -Value $manualShellCmd)
        try {
            $restoreRes = Restore-VerifierAdbInstallSetting -AdbPath $adb -Serial $deviceSerial -PriorValue $priorVerifierSetting -WasMutated $verifierMutated
            if ($restoreRes.Success) {
                Write-Host ("[INSTALL] Restored global/verifier_verify_adb_installs ({0}: prior='{1}')." -f $restoreRes.Action, $priorVerifierSetting) -ForegroundColor Cyan
            } else {
                $verifierRestoreFailed = $true
                $scriptExitCode = 1
                Write-Host "================================================================" -ForegroundColor Red
                Write-Host ("  ERROR: Failed to restore global/verifier_verify_adb_installs ({0}): {1}" -f $restoreRes.Command, $restoreRes.Combined) -ForegroundColor Red
                Write-Host ("  Manual recovery: {0}" -f $manualRecoveryCmd) -ForegroundColor Yellow
                Write-Host "================================================================" -ForegroundColor Red
                Write-Warning ("[INSTALL] Failed to restore global/verifier_verify_adb_installs ({0}): {1}" -f $restoreRes.Command, $restoreRes.Combined)
            }
        } catch {
            $verifierRestoreFailed = $true
            $scriptExitCode = 1
            Write-Host "================================================================" -ForegroundColor Red
            Write-Host ("  ERROR: Exception while restoring global/verifier_verify_adb_installs: {0}" -f $_.Exception.Message) -ForegroundColor Red
            Write-Host ("  Manual recovery: {0}" -f $manualRecoveryCmd) -ForegroundColor Yellow
            Write-Host "================================================================" -ForegroundColor Red
            Write-Warning ("[INSTALL] Exception while restoring global/verifier_verify_adb_installs: {0}" -f $_.Exception.Message)
        }
    }
}

if ($scriptExitCode -eq 0 -and (-not $verifierRestoreFailed)) {
    Write-Host "[INSTALL] APK installed successfully." -ForegroundColor Green

    # 5. Grant runtime permissions and NotificationListener
    $requiredPerms = @(
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE"
    )
    foreach ($perm in $requiredPerms) {
        $grantRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("pm grant tools.hulauncher {0}" -f $perm) -TimeoutSec 20 -AllowNonZero
        if (Test-AdbShellMutationSucceeded -Result $grantRes) {
            Write-Host "  [PERM OK]   $perm" -ForegroundColor Green
        } else {
            Write-Warning ("  [PERM WARN] {0}: {1}" -f $perm, $grantRes.Combined.Trim())
        }
    }

    [void](Enable-LauncherNotificationListener -AdbPath $adb -Serial $deviceSerial)

    # 6. MANDATORY GATE-0 SMOKE TEST (BEFORE ANY HOME SWITCH)
    $gateTs = Get-BenchTimestamp
    $gateLogDir = New-UniqueBenchDirectory -ParentDir $paths.LogsRoot -BaseName ("{0}-gate0" -f $gateTs)
    Save-Utf8File -Path (Join-Path $gateLogDir "verifier-prior.txt") -Content ("global/verifier_verify_adb_installs prior={0} mutated={1}`n" -f $priorVerifierSetting, $verifierMutated)

    Write-Host ""
    Write-Host "================================================================" -ForegroundColor Cyan
    Write-Host "  GATE-0 SMOKE TEST (HOME NOT TOUCHED YET)" -ForegroundColor Cyan
    Write-Host "  Log dir: $gateLogDir" -ForegroundColor Cyan
    Write-Host "================================================================" -ForegroundColor Cyan

    $logClearRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-b", "crash", "-b", "main", "-b", "system", "-c") -TimeoutSec 20 -AllowNonZero
    if ($logClearRes.ExitCode -ne 0) {
        Write-Warning ("[GATE-0] logcat -c returned exit {0}: {1}" -f $logClearRes.ExitCode, $logClearRes.Combined.Trim())
    }
    $amStartRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "am start -W -S -n tools.hulauncher/.MainActivity" -TimeoutSec 45 -AllowNonZero
    Save-Utf8File -Path (Join-Path $gateLogDir "am-start.txt") -Content $amStartRes.Combined
    Write-Host $amStartRes.StdOut.Trim()

    Write-Host "[GATE-0] Waiting 4 seconds for Compose first frame & Pie-spoof runtime stability..." -ForegroundColor Cyan
    Start-Sleep -Seconds 4

    $procState = Test-DeviceProcessAlive -AdbPath $adb -Serial $deviceSerial -ProcessName "tools.hulauncher"
    $logcatRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-d", "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime") -TimeoutSec 45 -AllowNonZero
    $logcatDrainTimedOut = ($null -ne $logcatRes.PSObject.Properties['StreamDrainTimedOut']) -and [bool]$logcatRes.StreamDrainTimedOut
    $logcatOk = ($logcatRes.ExitCode -eq 0) -and (-not $logcatDrainTimedOut)
    $logcatContent = if ($logcatOk) { $logcatRes.StdOut } else { $logcatRes.Combined }
    Save-Utf8File -Path (Join-Path $gateLogDir "gate0-logcat.txt") -Content $logcatContent

    $crashHits = @(Find-LauncherCrashEntry -LogLines $logcatRes.Lines -LauncherPids $procState.Pids)

    $shotPath = Join-Path $gateLogDir "gate0.png"
    $shotRes = Save-BinarySafeScreenshot -AdbPath $adb -Serial $deviceSerial -DestinationPath $shotPath
    if ($shotRes.Success) {
        Write-Host ("[GATE-0] Screenshot saved: {0} ({1} bytes)" -f $shotRes.Path, $shotRes.SizeBytes) -ForegroundColor Green
    } else {
        Write-Warning ("[GATE-0] Screenshot capture warning: {0}" -f $shotRes.Error)
    }

    $gateXmlPath = Join-Path $gateLogDir "window_dump.xml"
    $gateTopPath = Join-Path $gateLogDir "activity-top.txt"
    $uiDumpRes = Save-UiDumpNonFatal -AdbPath $adb -Serial $deviceSerial `
        -XmlDestinationPath $gateXmlPath `
        -ActivityTopFallbackPath $gateTopPath
    if ($uiDumpRes.XmlCaptured) {
        Write-Host ("[GATE-0] UI hierarchy saved: {0}" -f $uiDumpRes.XmlPath) -ForegroundColor Green
    } else {
        Write-Warning ("[GATE-0] uiautomator dump non-fatal warning (fallback saved to activity-top.txt): {0}" -f $uiDumpRes.Warning)
    }

    $foregroundVerified = Test-LauncherForegroundVerified -ActivityTopPath $gateTopPath -UiXmlPath $gateXmlPath
    $amStartOk = ($amStartRes.ExitCode -eq 0) -and ($amStartRes.Combined -match '(?mi)^Status:\s*ok\s*$') -and ($amStartRes.Combined -notmatch '(?mi)(^\s*(?:Error|Failed|Failure)\b|Exception|Permission Denial|SecurityException)')
    $gate0Pass = $amStartOk -and $procState.Alive -and $logcatOk -and (-not $logcatDrainTimedOut) -and ($crashHits.Count -eq 0) -and $foregroundVerified

    if (-not $gate0Pass) {
        $summaryLines = @(
            "GATE-0 SMOKE TEST: FAIL",
            ("Timestamp           : {0}" -f $gateTs),
            ("am start OK         : {0}" -f $amStartOk),
            ("Process Alive       : {0} (via {1}, PIDs: {2})" -f $procState.Alive, $procState.Via, ($procState.Pids -join ",")),
            ("Foreground Verified : {0}" -f $foregroundVerified),
            ("logcat -d OK        : {0} (exit {1}, drainTimedOut={2})" -f $logcatOk, $logcatRes.ExitCode, $logcatDrainTimedOut),
            ("Crash Hit Count     : {0}" -f $crashHits.Count),
            "",
            "--- Matching Crash Lines ---"
        ) + $crashHits
        Save-Utf8File -Path (Join-Path $gateLogDir "gate0-crash-summary.txt") -Content (($summaryLines -join "`n") + "`n")

        Write-Host ""
        Write-Host "================================================================" -ForegroundColor Red
        Write-Host "  GATE-0 SMOKE TEST FAILED! HOME WAS NOT MODIFIED." -ForegroundColor Red
        Write-Host ("  am start OK   : {0}" -f $amStartOk) -ForegroundColor Red
        Write-Host ("  Process alive : {0} (PIDs: {1})" -f $procState.Alive, ($procState.Pids -join ",")) -ForegroundColor Red
        Write-Host ("  Foreground OK : {0}" -f $foregroundVerified) -ForegroundColor Red
        Write-Host ("  logcat -d OK  : {0} (exit {1}, drainTimedOut={2})" -f $logcatOk, $logcatRes.ExitCode, $logcatDrainTimedOut) -ForegroundColor Red
        Write-Host ("  Crash hits    : {0}" -f $crashHits.Count) -ForegroundColor Red
        Write-Host ("  Full logcat   : {0}" -f (Join-Path $gateLogDir "gate0-logcat.txt")) -ForegroundColor Red
        Write-Host "================================================================" -ForegroundColor Red
        if ($crashHits.Count -gt 0) {
            Write-Host "First matching crash lines:" -ForegroundColor Yellow
            $crashHits | Select-Object -First 15 | ForEach-Object { Write-Host "  $_" -ForegroundColor Yellow }
        }
        Write-Host ""
        Write-Host "EXACT ROLLBACK COMMANDS:" -ForegroundColor Yellow
        $psAdb = Format-PsSingleQuoted -Value $adb
        $psSerial = Format-PsSingleQuoted -Value $deviceSerial
        if ($null -ne $latestBackup -and (-not [string]::IsNullOrWhiteSpace($latestBackup.PrevApk))) {
            $psPrevApk = Format-PsSingleQuoted -Value $latestBackup.PrevApk
            Write-Host ("  & {0} -s {1} install -r -d {2}" -f $psAdb, $psSerial, $psPrevApk) -ForegroundColor White
        } else {
            Write-Host ("  & {0} -s {1} install -r -d '<path-to-prev-launcher.apk>'" -f $psAdb, $psSerial) -ForegroundColor White
        }
        $fallbackHome = if ($null -ne $latestBackup -and (-not [string]::IsNullOrWhiteSpace($latestBackup.SavedHome))) {
            $latestBackup.SavedHome
        } else {
            "com.android.launcher/com.xyauto.common.activity.MainActivity"
        }
        $psHomeShellCmd = Format-PsSingleQuoted -Value ("cmd package set-home-activity {0}" -f (Format-PosixSingleQuoted -Value $fallbackHome))
        Write-Host ("  & {0} -s {1} shell {2}" -f $psAdb, $psSerial, $psHomeShellCmd) -ForegroundColor White
        $scriptExitCode = 1
    } else {
        Write-Host ""
        Write-Host ("[GATE-0] PASS! Process alive (PIDs: {0}, via {1}), MainActivity foreground verified, 0 crashes in logcat." -f ($procState.Pids -join ","), $procState.Via) -ForegroundColor Green

        # 7. ALWAYS trigger ProfileInstaller and compile ART speed-profile from embedded baseline.prof after Gate-0 PASS
        #    (adb install -r resets dexopt even when -SetDefaultHome is not passed).
        $artCompileRes = Invoke-LauncherArtProfileCompile -AdbPath $adb -Serial $deviceSerial -LogDir $gateLogDir
        if (-not $artCompileRes.CompileSucceeded) {
            Write-Warning ("[DEXOPT] ART speed-profile compile FAILED (CompileExitCode={0}); launcher still usable but cold-start optimization did not complete." -f $artCompileRes.CompileExitCode)
        }

        # 8. ONLY if Gate-0 PASS + -SetDefaultHome: switch HOME via cmd package set-home-activity (NEVER cmd role!)
        if ($SetDefaultHome) {
            Write-Host "[HOME] Setting default HOME via 'cmd package set-home-activity tools.hulauncher/.MainActivity' ..." -ForegroundColor Cyan
            $setHomeRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "cmd package set-home-activity tools.hulauncher/.MainActivity" -TimeoutSec 30 -AllowNonZero
            Write-Host ("  {0}" -f $setHomeRes.Combined.Trim()) -ForegroundColor Gray

            $resolveHomeRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME" -TimeoutSec 20
            $lastHome = ($resolveHomeRes.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Last 1)
            $resolvedHomeLine = if ($null -ne $lastHome) { $lastHome.Trim() } else { "" }
            Save-Utf8File -Path (Join-Path $gateLogDir "home-resolve-after.txt") -Content $resolveHomeRes.StdOut
            if ((Test-AdbShellMutationSucceeded -Result $setHomeRes) -and ($resolvedHomeLine -match '^tools\.hulauncher/')) {
                Write-Host ("[HOME] Verified HOME resolver: {0}" -f $resolvedHomeLine) -ForegroundColor Green
            } else {
                Write-Host ("[HOME] ERROR: Failed to switch default HOME to tools.hulauncher (set-home exit={0}, resolver='{1}')." -f $setHomeRes.ExitCode, $resolvedHomeLine) -ForegroundColor Red
                $scriptExitCode = 1
            }

            if ($scriptExitCode -eq 0) {
                # Verify EasyRemind bottom navbar process is still alive
                $navMain = Test-DeviceProcessAlive -AdbPath $adb -Serial $deviceSerial -ProcessName "com.bumblebee.remindeasy"
                $navBar = Test-DeviceProcessAlive -AdbPath $adb -Serial $deviceSerial -ProcessName "com.bumblebee.remindeasy:navBar"
                if ($navMain.Alive -or $navBar.Alive) {
                    $navPids = @(@($navMain.Pids + $navBar.Pids) | Select-Object -Unique)
                    Write-Host ("[HOME] EasyRemind bottom navbar alive (PIDs: {0})." -f ($navPids -join ",")) -ForegroundColor Green
                } else {
                    Write-Warning "[HOME] com.bumblebee.remindeasy process not detected! Verify bottom navbar on screen."
                }
            }
        } else {
            Write-Host "[HOME] -SetDefaultHome was NOT passed; default HOME was intentionally left unchanged." -ForegroundColor Yellow
            Write-Host "       Inspect gate0.png in '$gateLogDir' and re-run with -SetDefaultHome to make Lacetti Drive OS default HOME." -ForegroundColor Yellow
        }

        if ($scriptExitCode -eq 0) {
            Write-Host ""
            Write-Host "================================================================" -ForegroundColor Green
            Write-Host "  INSTALL & GATE-0 SMOKE TEST COMPLETE" -ForegroundColor Green
            Write-Host ("  ART speed-profile : CompileSucceeded={0}, Achieved={1} (exit={2})" -f $artCompileRes.CompileSucceeded, $artCompileRes.SpeedProfileAchieved, $artCompileRes.CompileExitCode) -ForegroundColor $(if ($artCompileRes.CompileSucceeded) { "Green" } else { "Yellow" })
            Write-Host "  Logs & Screenshot : $gateLogDir" -ForegroundColor Green
            Write-Host "================================================================" -ForegroundColor Green
        }
    }
}

if ($scriptExitCode -ne 0) {
    exit $scriptExitCode
}
exit 0
