<#
.SYNOPSIS
    Pre-flash full backup of the YT5760B head unit state, existing tools.hulauncher APK,
    HOME/IME/NotificationListener settings, package lists, and optional OEM ROM binaries.
.PARAMETER Serial
    Optional ADB device serial or TCP endpoint to target when multiple devices are attached.
.PARAMETER PullRomBinaries
    Also pull stock OEM system/priv-app APKs into the timestamped backup directory.
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1
    powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -PullRomBinaries
    powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -Serial 0123456789ABCDEF -PullRomBinaries
#>
[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]
param(
    [string]$Serial = "",
    [switch]$PullRomBinaries
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "bench-common.ps1")

$BackupSnapshotsSpec = @(
    @{ File = "home-resolver.txt";                  Cmd = "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME"; Timeout = 30 },
    @{ File = "enabled-notification-listeners.txt"; Cmd = "settings get secure enabled_notification_listeners"; Timeout = 20 },
    @{ File = "default-input-method.txt";           Cmd = "settings get secure default_input_method"; Timeout = 20 },
    @{ File = "dumpsys-display.txt";                Cmd = "dumpsys display"; Timeout = 45 },
    @{ File = "wm-size.txt";                        Cmd = "wm size"; Timeout = 20 },
    @{ File = "wm-density.txt";                     Cmd = "wm density"; Timeout = 20 },
    @{ File = "packages-f-u.txt";                   Cmd = "pm list packages -f -u"; Timeout = 60 },
    @{ File = "packages-enabled.txt";               Cmd = "pm list packages -e --user 0"; Timeout = 60 },
    @{ File = "packages-disabled.txt";              Cmd = "pm list packages -d --user 0"; Timeout = 60 },
    @{ File = "settings-system.txt";                Cmd = "settings list system"; Timeout = 30 },
    @{ File = "settings-global.txt";                Cmd = "settings list global"; Timeout = 30 },
    @{ File = "settings-secure.txt";                Cmd = "settings list secure"; Timeout = 30 },
    @{ File = "getprop.txt";                        Cmd = "getprop"; Timeout = 30 },
    @{ File = "dumpsys-meminfo.txt";                Cmd = "dumpsys meminfo"; Timeout = 60 },
    @{ File = "dumpsys-location.txt";               Cmd = "dumpsys location"; Timeout = 45 },
    @{ File = "dumpsys-activity-services.txt";      Cmd = "dumpsys activity services"; Timeout = 60 },
    @{ File = "dumpsys-bluetooth-manager.txt";      Cmd = "dumpsys bluetooth_manager"; Timeout = 45 },
    @{ File = "dumpsys-appops.txt";                 Cmd = "dumpsys appops"; Timeout = 45 },
    @{ File = "dumpsys-deviceidle.txt";             Cmd = "dumpsys deviceidle"; Timeout = 45 }
)

$BackupRomFixedTargets = @(
    "/system/framework/framework.jar",
    "/system/lib/libRadioInterface.so",
    "/system/app/XyautoServices/XyautoServices.apk",
    "/system/app/XyautoSettings/XyautoSettings.apk",
    "/system/app/PvCanset/PvCanset.apk",
    "/vendor/operator/app/CanBus1/CanBus1.apk",
    "/system/app/MtkBluetooth/MtkBluetooth.apk"
)

$BackupRomPackageTargets = @(
    @{ Package = "com.autochips.quickbootmanager"; LocalName = "QuickBootManager.apk" },
    @{ Package = "com.acloud.stub.extradio";       LocalName = "GalaRadio.apk" },
    @{ Package = "com.autochips.bluetooth";        LocalName = "BTSuite.apk" },
    @{ Package = "com.bumblebee.remindeasy";       LocalName = "EasyRemind.apk" }
)

$CriticalBackupSnapshotFiles = @(
    "home-resolver.txt",
    "default-input-method.txt",
    "packages-f-u.txt",
    "packages-enabled.txt",
    "packages-disabled.txt",
    "settings-system.txt",
    "settings-global.txt",
    "settings-secure.txt"
)

function Test-ValidApkZipArchive {
    param(
        [Parameter(Mandatory = $true)][string]$Path
    )
    try {
        if ([string]::IsNullOrWhiteSpace($Path)) {
            return $false
        }
        $resolvedPath = Assert-SafeLocalFilePath -Path $Path
        if (-not (Test-Path -LiteralPath $resolvedPath -PathType Leaf)) {
            return $false
        }
        $item = Get-Item -LiteralPath $resolvedPath -Force -ErrorAction SilentlyContinue
        if ($null -eq $item -or (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) {
            return $false
        }
        if ($item.Length -lt 22) {
            return $false
        }
        Add-Type -AssemblyName System.IO.Compression -ErrorAction SilentlyContinue
        Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
        $zip = [System.IO.Compression.ZipFile]::OpenRead($resolvedPath)
        try {
            $manifestEntry = $zip.GetEntry("AndroidManifest.xml")
            if ($null -eq $manifestEntry) {
                return $false
            }
            $entryStream = $manifestEntry.Open()
            try {
                $probe = New-Object byte[] 1
                $read = $entryStream.Read($probe, 0, 1)
                return ($read -ge 1)
            } finally {
                $entryStream.Dispose()
            }
        } finally {
            $zip.Dispose()
        }
    } catch {
        return $false
    }
}

function Invoke-PartialBackupFileCleanup {
    param(
        [Parameter(Mandatory = $true)][string]$Path
    )
    try {
        $resolvedPath = [System.IO.Path]::GetFullPath((Resolve-ProviderFilePath -Path $Path))
        if ([System.IO.File]::Exists($resolvedPath)) {
            $attrs = [System.IO.File]::GetAttributes($resolvedPath)
            if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -eq 0) {
                [System.IO.File]::Delete($resolvedPath)
            }
        }
    } catch {
        Write-Verbose ("Failed to remove partial/invalid backup file '{0}': {1}" -f $Path, $_.Exception.Message)
    }
}

function Format-BackupDeviceIdentityText {
    param(
        [Parameter(Mandatory = $true)][object]$Banner
    )
    $spoofLine = if ($Banner.SpoofDetected) {
        "SPOOF DETECTED (getprop SDK=$($Banner.PropSdk) vs PackageManager sdkVersion=$($Banner.PackageMgrSdk))"
    } else {
        "MATCH / UNKNOWN"
    }
    $lines = @(
        "================================================================",
        "  YT5760B / ANDROID PIE-SPOOF INSPECTION BANNER",
        "================================================================",
        ("  ADB Serial                 : {0}" -f $Banner.Serial),
        ("  ro.product.model           : {0}" -f $Banner.Model),
        ("  ro.build.id                : {0}" -f $Banner.BuildId),
        ("  ro.build.version.release   : {0}" -f $Banner.Release),
        ("  ro.build.version.sdk       : {0}" -f $Banner.PropSdk),
        ("  ro.vndk.version            : {0}" -f $Banner.VndkVersion),
        ("  ro.config.low_ram          : {0}" -f $Banner.LowRam),
        ("  dumpsys package sdkVersion : {0}" -f $Banner.PackageMgrSdk),
        ("  Pie-Spoof Status           : {0}" -f $spoofLine),
        "================================================================"
    )
    return (($lines -join "`n") + "`n")
}

function Resolve-PmPathFromOutput {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$Lines
    )
    if ($null -eq $Lines -or $Lines.Count -eq 0) {
        return ""
    }
    $pmPaths = New-Object System.Collections.Generic.List[string]
    foreach ($ln in $Lines) {
        if ($null -eq $ln) { continue }
        $t = $ln.Trim()
        if ($t -match '^package:(.+)$') {
            $candidate = $Matches[1].Trim()
            if ((-not [string]::IsNullOrWhiteSpace($candidate)) -and
                (-not $candidate.StartsWith("-")) -and
                ($candidate -notmatch '[\x00-\x1F\x7F]')) {
                $pmPaths.Add($candidate)
            }
        }
    }
    if ($pmPaths.Count -eq 0) {
        return ""
    }
    $baseMatch = $pmPaths | Where-Object { $_ -match '(^|/)base\.apk$' } | Select-Object -First 1
    if ($baseMatch) {
        return $baseMatch
    }
    return $pmPaths[0]
}

function Format-SnapshotFileContent {
    param(
        [Parameter(Mandatory = $true)][object]$Result,
        [Parameter(Mandatory = $true)][string]$Command
    )
    if ($Result.ExitCode -eq 0) {
        return $Result.StdOut
    }
    $body = if ($null -eq $Result.StdOut) { "" } else { [string]$Result.StdOut }
    $errText = if ($null -eq $Result.StdErr) { "" } else { [string]$Result.StdErr }
    if (-not [string]::IsNullOrWhiteSpace($errText)) {
        if ((-not [string]::IsNullOrEmpty($body)) -and (-not $body.EndsWith("`n"))) {
            $body += "`n"
        }
        $body += ("--- STDERR (exit {0}) ---`n{1}" -f $Result.ExitCode, $errText)
    } elseif ([string]::IsNullOrEmpty($body)) {
        $body = ("# Command '{0}' exited with code {1} and produced no output.`n" -f $Command, $Result.ExitCode)
    }
    return $body
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$validatedSerial = Assert-ValidBenchCliSerial -Serial $Serial -ExplicitlyBound:$PSBoundParameters.ContainsKey("Serial")
$targetDesc = if ([string]::IsNullOrWhiteSpace($validatedSerial)) { "YT5760B USB ADB device" } else { $validatedSerial }
$actionDesc = "Capture full YT5760B head-unit backup snapshot (PullRomBinaries={0})" -f [bool]$PullRomBinaries
if (-not $PSCmdlet.ShouldProcess($targetDesc, $actionDesc)) {
    return
}

$paths = Get-BenchPathSet -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $Serial

Write-Host "[BACKUP] ADB    : $adb" -ForegroundColor Cyan
Write-Host "[BACKUP] Device : $deviceSerial" -ForegroundColor Cyan

# Verify YT5760B device identity BEFORE creating any backup directory (avoids orphaned dirs on HARD SAFETY BLOCK)
$banner = Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial

$ts = Get-BenchTimestamp
$backupDir = New-UniqueBenchDirectory -ParentDir $paths.BackupsRoot -BaseName $ts
Write-Host "[BACKUP] Target : $backupDir" -ForegroundColor Cyan
Save-Utf8File -Path (Join-Path $backupDir "device-identity.txt") -Content (Format-BackupDeviceIdentityText -Banner $banner)

# 1. Backup currently installed tools.hulauncher APK + metadata + best-effort prefs check
$prevApkPath = Join-Path $backupDir "prev-launcher.apk"
$prevRemotePath = ""
$prevApkPulled = $false
$prevApkPullFailed = $false
$prevApkSha256 = ""
$homeActivity = ""
$notifListeners = ""
$defaultIme = ""
$snapshotWarnings = New-Object System.Collections.Generic.List[object]
$criticalSnapshotFailures = New-Object System.Collections.Generic.List[string]
$romPullResults = New-Object System.Collections.Generic.List[object]
$activePullLocalPath = ""
$manifestWritten = $false
$fatalBackupError = ""

$writeBackupManifest = {
    param([bool]$Complete, [string]$FatalErr)
    $manifestObj = [PSCustomObject]@{
        schemaVersion                = 1
        timestamp                    = $ts
        createdAtUtc                 = (Get-Date).ToUniversalTime().ToString("o")
        serial                       = $deviceSerial
        deviceIdentity               = $banner
        backupComplete               = $Complete
        fatalError                   = $FatalErr
        prevLauncherInstalled        = (-not [string]::IsNullOrWhiteSpace($prevRemotePath))
        prevLauncherRemotePath       = $prevRemotePath
        prevLauncherPulled           = $prevApkPulled
        prevLauncherSha256           = $prevApkSha256
        homeActivity                 = $homeActivity
        enabledNotificationListeners = $notifListeners
        defaultInputMethod           = $defaultIme
        snapshotWarnings             = @($snapshotWarnings.ToArray())
        criticalSnapshotFailures     = @($criticalSnapshotFailures.ToArray())
        pullRomBinariesRequested     = [bool]$PullRomBinaries
        romBinaries                  = @($romPullResults.ToArray())
    }
    $manifestJson = $manifestObj | ConvertTo-Json -Depth 6
    Save-Utf8File -Path (Join-Path $backupDir "backup-manifest.json") -Content ($manifestJson + "`n") -Atomic
}

try {
    $pmPathRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "pm path tools.hulauncher" -TimeoutSec 30 -AllowNonZero
    Save-Utf8File -Path (Join-Path $backupDir "hulauncher-pm-path.txt") -Content $pmPathRes.Combined
    $pmPathDrainTimedOut = ($null -ne $pmPathRes.PSObject.Properties['StreamDrainTimedOut']) -and [bool]$pmPathRes.StreamDrainTimedOut
    $isPkgNotFoundMsg = ($pmPathRes.Combined.Trim() -match '(?i)^Package\s+tools\.hulauncher\s+not\s+found\b')
    $pmPathErrPattern = '(?mi)(Can''t find service:|SecurityException|Permission Denial|^\s*Error:|Exception|^\s*Failure\b|^\s*Failed\b|^\s*Invalid\b|^\s*Bad\b|^\s*Usage:|device not found|command not found|inaccessible or not found|sh:[^\r\n]*not found|device offline)'
    if ($pmPathDrainTimedOut -or ((-not $isPkgNotFoundMsg) -and ((-not [string]::IsNullOrWhiteSpace($pmPathRes.StdErr)) -or ($pmPathRes.Combined -match $pmPathErrPattern)))) {
        throw ("Failed to query 'pm path tools.hulauncher' (exit {0}): {1}" -f $pmPathRes.ExitCode, $pmPathRes.Combined.Trim())
    }
    $prevRemotePath = Resolve-PmPathFromOutput -Lines $pmPathRes.Lines
    if ([string]::IsNullOrWhiteSpace($prevRemotePath) -and ($pmPathRes.ExitCode -ne 0) -and (-not [string]::IsNullOrWhiteSpace($pmPathRes.Combined)) -and (-not $isPkgNotFoundMsg)) {
        throw ("Unexpected error from 'pm path tools.hulauncher' (exit {0}): {1}" -f $pmPathRes.ExitCode, $pmPathRes.Combined.Trim())
    }

    if (-not [string]::IsNullOrWhiteSpace($prevRemotePath)) {
        Write-Host "[BACKUP] Pulling existing tools.hulauncher from $prevRemotePath ..." -ForegroundColor Cyan
        $activePullLocalPath = $prevApkPath
        try {
            $pullPrev = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("pull", $prevRemotePath, $prevApkPath) -TimeoutSec 120 -AllowNonZero
            $pullPrevTimedOut = ($null -ne $pullPrev.PSObject.Properties['StreamDrainTimedOut']) -and [bool]$pullPrev.StreamDrainTimedOut
            if ($pullPrev.ExitCode -eq 0 -and (-not $pullPrevTimedOut) -and (Test-Path -LiteralPath $prevApkPath -PathType Leaf)) {
                $prevItem = Get-Item -LiteralPath $prevApkPath -ErrorAction SilentlyContinue
                $prevSize = if ($null -ne $prevItem) { $prevItem.Length } else { 0 }
                $isValidApkZip = ($prevSize -gt 0) -and (Test-ValidApkZipArchive -Path $prevApkPath)
                if ($isValidApkZip) {
                    $prevApkPulled = $true
                    $activePullLocalPath = ""
                    $prevApkSha256 = (Get-FileHash -LiteralPath $prevApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
                    Save-Utf8File -Path (Join-Path $backupDir "prev-launcher.apk.sha256") -Content ("{0}  prev-launcher.apk`n" -f $prevApkSha256)
                    Write-Host ("[BACKUP] Saved prev-launcher.apk ({0} bytes, SHA-256: {1})" -f $prevSize, $prevApkSha256) -ForegroundColor Green
                } else {
                    $prevApkPullFailed = $true
                    Invoke-PartialBackupFileCleanup -Path $prevApkPath
                    $activePullLocalPath = ""
                    Write-Warning ("Pulled prev-launcher.apk from {0} failed complete APK ZIP / AndroidManifest.xml integrity check (size={1} bytes)." -f $prevRemotePath, $prevSize)
                }
            } else {
                $prevApkPullFailed = $true
                Invoke-PartialBackupFileCleanup -Path $prevApkPath
                $activePullLocalPath = ""
                Write-Warning ("Could not pull existing tools.hulauncher APK from {0}: {1}" -f $prevRemotePath, $pullPrev.Combined.Trim())
            }
        } catch {
            $prevApkPullFailed = $true
            Invoke-PartialBackupFileCleanup -Path $prevApkPath
            $activePullLocalPath = ""
            throw
        }

        $dumpPkgRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys package tools.hulauncher" -TimeoutSec 45 -AllowNonZero
        Save-Utf8File -Path (Join-Path $backupDir "dumpsys-package-hulauncher.txt") -Content (Format-SnapshotFileContent -Result $dumpPkgRes -Command "dumpsys package tools.hulauncher")

        # Best-effort non-fatal run-as check (expected to be denied on release non-debuggable APK)
        $runAsRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "run-as tools.hulauncher ls -la shared_prefs" -TimeoutSec 20 -AllowNonZero
        $prefsNote = "Command: run-as tools.hulauncher ls -la shared_prefs`nExitCode: $($runAsRes.ExitCode)`n$($runAsRes.Combined)"
        Save-Utf8File -Path (Join-Path $backupDir "hulauncher-prefs-check.txt") -Content $prefsNote
        if ($runAsRes.ExitCode -eq 0) {
            Write-Host "[BACKUP] run-as tools.hulauncher shared_prefs listing saved." -ForegroundColor Green
        } else {
            Write-Host "[BACKUP] run-as tools.hulauncher unavailable (normal for release APK; non-fatal)." -ForegroundColor DarkGray
        }
    } else {
        Write-Host "[BACKUP] tools.hulauncher is not currently installed on device (skipping prev-launcher.apk pull)." -ForegroundColor Yellow
    }

    # 2. Save core system state snapshots (strictly validating critical snapshots via Test-AdbShellMutationSucceeded, non-zero size, zero StreamDrainTimedOut, clean StdErr)
    $criticalSnapSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    foreach ($cf in $CriticalBackupSnapshotFiles) { [void]$criticalSnapSet.Add($cf) }

    foreach ($snap in $BackupSnapshotsSpec) {
        $outPath = Join-Path $backupDir $snap.File
        $res = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $snap.Cmd -TimeoutSec $snap.Timeout -AllowNonZero
        $fileContent = Format-SnapshotFileContent -Result $res -Command $snap.Cmd
        Save-Utf8File -Path $outPath -Content $fileContent

        $isCriticalSnap = $criticalSnapSet.Contains($snap.File)
        $allowEmptyCriticalSnap = ($snap.File -ieq "packages-disabled.txt")
        $trimmedOut = if ($null -eq $res.StdOut) { "" } else { $res.StdOut.Trim() }
        $snapDrainTimedOut = ($null -ne $res.PSObject.Properties['StreamDrainTimedOut']) -and [bool]$res.StreamDrainTimedOut
        $snapMutOk = Test-AdbShellMutationSucceeded -Result $res
        $snapNoActivity = ($trimmedOut -match '(?mi)\bNo activity found\b')
        $savedItem = Get-Item -LiteralPath $outPath -ErrorAction SilentlyContinue
        $savedBytes = if ($null -ne $savedItem) { $savedItem.Length } else { 0L }
        $snapEmpty = ($savedBytes -le 0L) -or [string]::IsNullOrWhiteSpace($res.StdOut)

        $snapHealthy = if ($isCriticalSnap) {
            $snapMutOk -and (-not $snapDrainTimedOut) -and (-not $snapNoActivity) -and ($allowEmptyCriticalSnap -or (-not $snapEmpty))
        } else {
            ($res.ExitCode -eq 0) -and (-not $snapDrainTimedOut)
        }

        if ($snapHealthy) {
            if ($snap.File -eq "home-resolver.txt") {
                $lastHomeLine = ($res.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Last 1)
                $homeActivity = if ($null -ne $lastHomeLine) { $lastHomeLine.Trim() } else { "" }
            } elseif ($snap.File -eq "enabled-notification-listeners.txt") {
                $notifListeners = $res.StdOut.Trim()
            } elseif ($snap.File -eq "default-input-method.txt") {
                $defaultIme = $res.StdOut.Trim()
            }
            Write-Host ("  [OK] {0}" -f $snap.File) -ForegroundColor Gray
            if (-not [string]::IsNullOrWhiteSpace($res.StdErr)) {
                $errLine = ($res.StdErr -replace "`n", " ").Trim()
                Write-Warning ("  [STDERR] {0}: {1}" -f $snap.File, $errLine)
            }
        } else {
            $errReasons = New-Object System.Collections.Generic.List[string]
            if ($snapDrainTimedOut) { $errReasons.Add("StreamDrainTimedOut=True") }
            if (-not [string]::IsNullOrWhiteSpace($res.StdErr)) { $errReasons.Add(("stderr={0}" -f ($res.StdErr -replace "`n", " ").Trim())) }
            if ($snapNoActivity) { $errReasons.Add("No activity found") }
            if ($isCriticalSnap -and (-not $snapMutOk) -and (-not [string]::IsNullOrWhiteSpace($trimmedOut))) { $errReasons.Add(($trimmedOut -replace "`n", " ").Trim()) }
            if ($isCriticalSnap -and (-not $allowEmptyCriticalSnap) -and $snapEmpty) { $errReasons.Add("empty 0-byte snapshot") }
            $errLine = if ($errReasons.Count -gt 0) { $errReasons -join "; " } else { "non-zero exit with no stderr" }

            $snapshotWarnings.Add([PSCustomObject]@{
                file     = $snap.File
                command  = $snap.Cmd
                exitCode = $res.ExitCode
                stdErr   = $errLine
            })
            if ($isCriticalSnap) {
                $criticalSnapshotFailures.Add($snap.File)
            }
            Write-Warning ("  [WARN(exit {0})] {1}: {2}" -f $res.ExitCode, $snap.File, $errLine)
        }
    }

    # 3. Optional OEM ROM binaries pull for offline reverse engineering
    if ($PullRomBinaries) {
        $romDir = Join-Path $backupDir "rom-binaries"
        [System.IO.Directory]::CreateDirectory($romDir) | Out-Null
        Write-Host "[BACKUP] Pulling OEM ROM binaries into $romDir (best-effort) ..." -ForegroundColor Cyan

        $romManifestLines = New-Object System.Collections.Generic.List[string]
        $pullOneBinary = {
            param([string]$RemotePath, [string]$LeafName)
            $localPath = Join-Path $romDir $LeafName
            $script:activePullLocalPath = $localPath
            try {
                $pullRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("pull", $RemotePath, $localPath) -TimeoutSec 120 -AllowNonZero
                $pullTimedOut = ($null -ne $pullRes.PSObject.Properties['StreamDrainTimedOut']) -and [bool]$pullRes.StreamDrainTimedOut
                $pulledItem = if (Test-Path -LiteralPath $localPath -PathType Leaf) { Get-Item -LiteralPath $localPath -ErrorAction SilentlyContinue } else { $null }
                if ($pullRes.ExitCode -eq 0 -and (-not $pullTimedOut) -and ($null -ne $pulledItem) -and ($pulledItem.Length -gt 0)) {
                    $sha = (Get-FileHash -LiteralPath $localPath -Algorithm SHA256).Hash.ToLowerInvariant()
                    $len = $pulledItem.Length
                    $script:activePullLocalPath = ""
                    $romPullResults.Add([PSCustomObject]@{ Remote = $RemotePath; Local = $LeafName; Status = "OK"; SizeBytes = $len; Sha256 = $sha })
                    $romManifestLines.Add(("OK   {0,10}  {1}  {2}  ({3})" -f $len, $sha, $RemotePath, $LeafName))
                    Write-Host ("  [ROM OK]   {0} -> {1} ({2} bytes)" -f $RemotePath, $LeafName, $len) -ForegroundColor Green
                } else {
                    Invoke-PartialBackupFileCleanup -Path $localPath
                    $script:activePullLocalPath = ""
                    $errText = ($pullRes.Combined -replace "`n", " ").Trim()
                    if ([string]::IsNullOrWhiteSpace($errText)) { $errText = "empty or timed-out pull" }
                    $romPullResults.Add([PSCustomObject]@{ Remote = $RemotePath; Local = $LeafName; Status = "MISSING_OR_DENIED"; SizeBytes = 0; Sha256 = "" })
                    $romManifestLines.Add(("FAIL {0,10}  {1}  {2}  # {3}" -f 0, ("-" * 64), $RemotePath, $errText))
                    Write-Warning ("  [ROM MISS] {0} -> {1}" -f $RemotePath, $errText)
                }
            } catch {
                Invoke-PartialBackupFileCleanup -Path $localPath
                $script:activePullLocalPath = ""
                throw
            }
        }

        foreach ($remotePath in $BackupRomFixedTargets) {
            $leafName = Split-Path -Leaf $remotePath
            & $pullOneBinary $remotePath $leafName
        }

        foreach ($pkgTarget in $BackupRomPackageTargets) {
            $quotedPkg = Format-PosixSingleQuoted -Value $pkgTarget.Package
            $pkgPathRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("pm path {0}" -f $quotedPkg) -TimeoutSec 30 -AllowNonZero
            $resolvedRemote = Resolve-PmPathFromOutput -Lines $pkgPathRes.Lines
            if (-not [string]::IsNullOrWhiteSpace($resolvedRemote)) {
                & $pullOneBinary $resolvedRemote $pkgTarget.LocalName
            } else {
                $errText = ($pkgPathRes.Combined -replace "`n", " ").Trim()
                if ([string]::IsNullOrWhiteSpace($errText)) { $errText = "pm path returned empty" }
                $romPullResults.Add([PSCustomObject]@{ Remote = ("pm:{0}" -f $pkgTarget.Package); Local = $pkgTarget.LocalName; Status = "MISSING_OR_DENIED"; SizeBytes = 0; Sha256 = "" })
                $romManifestLines.Add(("FAIL {0,10}  {1}  pm:{2}  # {3}" -f 0, ("-" * 64), $pkgTarget.Package, $errText))
                Write-Warning ("  [ROM MISS] {0} ({1}) -> {2}" -f $pkgTarget.LocalName, $pkgTarget.Package, $errText)
            }
        }

        Save-Utf8File -Path (Join-Path $romDir "manifest.txt") -Content (($romManifestLines -join "`n") + "`n")
    }

    # 4. Write machine-readable backup manifest
    $isBackupComplete = (-not $prevApkPullFailed) -and ($criticalSnapshotFailures.Count -eq 0)
    & $writeBackupManifest $isBackupComplete ""
    $manifestWritten = $true
} catch {
    $fatalBackupError = $_.Exception.Message
    throw
} finally {
    if (-not [string]::IsNullOrWhiteSpace($activePullLocalPath)) {
        Invoke-PartialBackupFileCleanup -Path $activePullLocalPath
    }
    if (-not $manifestWritten) {
        try {
            $errMsg = if ([string]::IsNullOrWhiteSpace($fatalBackupError)) { "Backup aborted before completion." } else { $fatalBackupError }
            & $writeBackupManifest $false $errMsg
        } catch {
            Write-Warning ("Failed to write incomplete backup-manifest.json: {0}" -f $_.Exception.Message)
        }
    }
}

if (-not $isBackupComplete) {
    Write-Host ""
    Write-Host "================================================================" -ForegroundColor Red
    Write-Host "  BACKUP INCOMPLETE: $backupDir" -ForegroundColor Red
    if ($prevApkPullFailed) {
        Write-Host "  tools.hulauncher is installed, but prev-launcher.apk pull failed or failed ZIP/AndroidManifest.xml validation." -ForegroundColor Red
    }
    if ($criticalSnapshotFailures.Count -gt 0) {
        Write-Host ("  Critical system snapshot(s) failed ({0}): {1}" -f $criticalSnapshotFailures.Count, ($criticalSnapshotFailures -join ", ")) -ForegroundColor Red
    }
    Write-Host "================================================================" -ForegroundColor Red
    exit 1
}

Write-Host ""
Write-Host "================================================================" -ForegroundColor Green
Write-Host "  BACKUP COMPLETE: $backupDir" -ForegroundColor Green
Write-Host ("  HOME Activity : {0}" -f $homeActivity) -ForegroundColor Green
Write-Host ("  Prev Launcher : {0}" -f $(if ($prevApkPulled) { "prev-launcher.apk ($prevApkSha256)" } else { "not pulled" })) -ForegroundColor Green
if ($snapshotWarnings.Count -gt 0) {
    Write-Host ("  Snapshot Warn : {0} command(s) returned non-zero (stderr preserved)" -f $snapshotWarnings.Count) -ForegroundColor Yellow
}
Write-Host "================================================================" -ForegroundColor Green
exit 0
