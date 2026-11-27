<#
.SYNOPSIS
    Pre-flash full backup of the YT5760B head unit state, existing tools.hulauncher APK,
    HOME/IME/NotificationListener settings, package lists, and optional OEM ROM binaries.
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1
    powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -PullRomBinaries
    powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -Serial 0123456789ABCDEF -PullRomBinaries
#>
param(
    [string]$Serial = "",
    [switch]$PullRomBinaries
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "bench-common.ps1")

$paths = Get-BenchPaths -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $Serial

$ts = Get-BenchTimestamp
$backupDir = Join-Path $paths.BackupsRoot $ts
New-Item -ItemType Directory -Force -Path $backupDir | Out-Null

Write-Host "[BACKUP] ADB    : $adb" -ForegroundColor Cyan
Write-Host "[BACKUP] Device : $deviceSerial" -ForegroundColor Cyan
Write-Host "[BACKUP] Target : $backupDir" -ForegroundColor Cyan

$banner = Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial -OutputFile (Join-Path $backupDir "device-identity.txt")

# 1. Backup currently installed tools.hulauncher APK + metadata + best-effort prefs check
$prevApkPath = Join-Path $backupDir "prev-launcher.apk"
$prevApkPulled = $false
$prevApkSha256 = ""
$prevRemotePath = ""

$pmPathRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "pm path tools.hulauncher" -TimeoutSec 30 -AllowNonZero
Save-Utf8File -Path (Join-Path $backupDir "hulauncher-pm-path.txt") -Content $pmPathRes.Combined

$pmPaths = New-Object System.Collections.Generic.List[string]
foreach ($ln in $pmPathRes.Lines) {
    $t = $ln.Trim()
    if ($t -match '^package:(.+)$') {
        $pmPaths.Add($Matches[1].Trim())
    }
}
if ($pmPaths.Count -gt 0) {
    $baseMatch = $pmPaths | Where-Object { $_ -match '(^|/)base\.apk$' } | Select-Object -First 1
    $prevRemotePath = if ($baseMatch) { $baseMatch } else { $pmPaths[0] }
}

if (-not [string]::IsNullOrWhiteSpace($prevRemotePath)) {
    Write-Host "[BACKUP] Pulling existing tools.hulauncher from $prevRemotePath ..." -ForegroundColor Cyan
    $pullPrev = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("pull", $prevRemotePath, $prevApkPath) -TimeoutSec 120 -AllowNonZero
    if ($pullPrev.ExitCode -eq 0 -and (Test-Path -LiteralPath $prevApkPath -PathType Leaf)) {
        $prevApkPulled = $true
        $prevApkSha256 = (Get-FileHash -LiteralPath $prevApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
        $prevSize = (Get-Item -LiteralPath $prevApkPath).Length
        Save-Utf8File -Path (Join-Path $backupDir "prev-launcher.apk.sha256") -Content ("{0}  prev-launcher.apk`n" -f $prevApkSha256)
        Write-Host ("[BACKUP] Saved prev-launcher.apk ({0} bytes, SHA-256: {1})" -f $prevSize, $prevApkSha256) -ForegroundColor Green
    } else {
        Write-Warning ("Could not pull existing tools.hulauncher APK from {0}: {1}" -f $prevRemotePath, $pullPrev.Combined.Trim())
    }

    $dumpPkgRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys package tools.hulauncher" -TimeoutSec 45 -AllowNonZero
    Save-Utf8File -Path (Join-Path $backupDir "dumpsys-package-hulauncher.txt") -Content $dumpPkgRes.StdOut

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

# 2. Save core system state snapshots
$snapshots = @(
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
    @{ File = "dumpsys-location.txt";               Cmd = "dumpsys location"; Timeout = 45 }
)

$homeActivity = ""
$notifListeners = ""
$defaultIme = ""

foreach ($snap in $snapshots) {
    $outPath = Join-Path $backupDir $snap.File
    $res = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $snap.Cmd -TimeoutSec $snap.Timeout -AllowNonZero
    Save-Utf8File -Path $outPath -Content $res.StdOut
    if ($snap.File -eq "home-resolver.txt") {
        $lastHomeLine = ($res.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Last 1)
        $homeActivity = if ($null -ne $lastHomeLine) { $lastHomeLine.Trim() } else { "" }
    } elseif ($snap.File -eq "enabled-notification-listeners.txt") {
        $notifListeners = $res.StdOut.Trim()
    } elseif ($snap.File -eq "default-input-method.txt") {
        $defaultIme = $res.StdOut.Trim()
    }
    $statusLabel = if ($res.ExitCode -eq 0) { "OK" } else { "WARN(exit $($res.ExitCode))" }
    Write-Host ("  [{0}] {1}" -f $statusLabel, $snap.File) -ForegroundColor $(if ($res.ExitCode -eq 0) { "Gray" } else { "Yellow" })
}

# 3. Optional OEM ROM binaries pull for offline reverse engineering
$romPullResults = New-Object System.Collections.Generic.List[object]
if ($PullRomBinaries) {
    $romDir = Join-Path $backupDir "rom-binaries"
    New-Item -ItemType Directory -Force -Path $romDir | Out-Null
    Write-Host "[BACKUP] Pulling OEM ROM binaries into $romDir (best-effort) ..." -ForegroundColor Cyan

    $romTargets = @(
        "/system/framework/framework.jar",
        "/system/lib/libRadioInterface.so",
        "/system/app/XyautoServices/XyautoServices.apk",
        "/system/app/XyautoSettings/XyautoSettings.apk",
        "/system/app/PvCanset/PvCanset.apk",
        "/vendor/operator/app/CanBus1/CanBus1.apk",
        "/system/app/MtkBluetooth/MtkBluetooth.apk"
    )

    $romManifestLines = New-Object System.Collections.Generic.List[string]
    foreach ($remotePath in $romTargets) {
        $leafName = Split-Path -Leaf $remotePath
        $localPath = Join-Path $romDir $leafName
        $pullRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("pull", $remotePath, $localPath) -TimeoutSec 120 -AllowNonZero
        if ($pullRes.ExitCode -eq 0 -and (Test-Path -LiteralPath $localPath -PathType Leaf)) {
            $sha = (Get-FileHash -LiteralPath $localPath -Algorithm SHA256).Hash.ToLowerInvariant()
            $len = (Get-Item -LiteralPath $localPath).Length
            $romPullResults.Add([PSCustomObject]@{ Remote = $remotePath; Local = $leafName; Status = "OK"; SizeBytes = $len; Sha256 = $sha })
            $romManifestLines.Add(("OK   {0,10}  {1}  {2}" -f $len, $sha, $remotePath))
            Write-Host ("  [ROM OK]   {0} ({1} bytes)" -f $remotePath, $len) -ForegroundColor Green
        } else {
            $errText = ($pullRes.Combined -replace "`n", " ").Trim()
            $romPullResults.Add([PSCustomObject]@{ Remote = $remotePath; Local = $leafName; Status = "MISSING_OR_DENIED"; SizeBytes = 0; Sha256 = "" })
            $romManifestLines.Add(("FAIL {0,10}  {1}  {2}  # {3}" -f 0, ("-" * 64), $remotePath, $errText))
            Write-Warning ("  [ROM MISS] {0} -> {1}" -f $remotePath, $errText)
        }
    }
    Save-Utf8File -Path (Join-Path $romDir "manifest.txt") -Content (($romManifestLines -join "`n") + "`n")
}

# 4. Write machine-readable backup manifest
$manifestObj = [PSCustomObject]@{
    schemaVersion                = 1
    timestamp                    = $ts
    createdAtUtc                 = (Get-Date).ToUniversalTime().ToString("o")
    serial                       = $deviceSerial
    deviceIdentity               = $banner
    prevLauncherInstalled        = (-not [string]::IsNullOrWhiteSpace($prevRemotePath))
    prevLauncherRemotePath       = $prevRemotePath
    prevLauncherPulled           = $prevApkPulled
    prevLauncherSha256           = $prevApkSha256
    homeActivity                 = $homeActivity
    enabledNotificationListeners = $notifListeners
    defaultInputMethod           = $defaultIme
    pullRomBinariesRequested     = [bool]$PullRomBinaries
    romBinaries                  = @($romPullResults.ToArray())
}
$manifestJson = $manifestObj | ConvertTo-Json -Depth 6
Save-Utf8File -Path (Join-Path $backupDir "backup-manifest.json") -Content ($manifestJson + "`n")

Write-Host ""
Write-Host "================================================================" -ForegroundColor Green
Write-Host "  BACKUP COMPLETE: $backupDir" -ForegroundColor Green
Write-Host ("  HOME Activity : {0}" -f $homeActivity) -ForegroundColor Green
Write-Host ("  Prev Launcher : {0}" -f $(if ($prevApkPulled) { "prev-launcher.apk ($prevApkSha256)" } else { "not pulled" })) -ForegroundColor Green
Write-Host "================================================================" -ForegroundColor Green
