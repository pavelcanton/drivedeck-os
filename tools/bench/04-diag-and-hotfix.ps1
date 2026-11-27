<#
.SYNOPSIS
    On-bench live diagnostic bundle collector, cold-start benchmark, and GalaRadio FM probe
    for Lacetti Drive OS 3.0 on YT5760B (Android 9 Pie core).
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag post-debloat -ColdStartBench
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag fm-check -RadioProbe -LogSeconds 10
#>
param(
    [string]$Serial = "",
    [string]$Tag = "diag",
    [switch]$ColdStartBench,
    [switch]$RadioProbe,
    [ValidateRange(1, 300)]
    [int]$LogSeconds = 8
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "bench-common.ps1")

$paths = Get-BenchPaths -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $Serial

$safeTag = ($Tag.Trim() -replace '[^A-Za-z0-9_.-]', '_')
if ([string]::IsNullOrWhiteSpace($safeTag)) { $safeTag = "diag" }

$ts = Get-BenchTimestamp
$logDir = Join-Path $paths.LogsRoot ("{0}-{1}" -f $ts, $safeTag)
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

Write-Host "[DIAG] ADB    : $adb" -ForegroundColor Cyan
Write-Host "[DIAG] Device : $deviceSerial" -ForegroundColor Cyan
Write-Host "[DIAG] Output : $logDir" -ForegroundColor Cyan

[void](Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial -OutputFile (Join-Path $logDir "device-identity.txt"))

# 1. Binary-safe screenshot
$shotRes = Save-BinarySafeScreenshot -AdbPath $adb -Serial $deviceSerial -DestinationPath (Join-Path $logDir "screencap.png")
if ($shotRes.Success) {
    Write-Host ("[DIAG] screencap.png saved ({0} bytes)" -f $shotRes.SizeBytes) -ForegroundColor Green
} else {
    Write-Warning ("[DIAG] screencap.png warning: {0}" -f $shotRes.Error)
}

# 2. Non-fatal UI hierarchy dump (retry once + dumpsys activity top fallback)
$uiRes = Save-UiDumpNonFatal -AdbPath $adb -Serial $deviceSerial `
    -XmlDestinationPath (Join-Path $logDir "window_dump.xml") `
    -ActivityTopFallbackPath (Join-Path $logDir "activity-top.txt")
if ($uiRes.XmlCaptured) {
    Write-Host "[DIAG] window_dump.xml + activity-top.txt saved." -ForegroundColor Green
} else {
    Write-Warning ("[DIAG] window_dump.xml non-fatal warning (fallback activity-top.txt saved): {0}" -f $uiRes.Warning)
}

# 3. Launcher meminfo + system meminfo dump (plain dumpsys meminfo avoids slow global -s per-process IPC on Pie)
$memLauncherRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys meminfo tools.hulauncher" -TimeoutSec 45 -AllowNonZero
Save-Utf8File -Path (Join-Path $logDir "meminfo-launcher.txt") -Content $memLauncherRes.StdOut

$memFullRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys meminfo" -TimeoutSec 60 -AllowNonZero
Save-Utf8File -Path (Join-Path $logDir "meminfo-summary.txt") -Content $memFullRes.StdOut
Write-Host "[DIAG] meminfo-launcher.txt + meminfo-summary.txt saved." -ForegroundColor Green

# 4. GFX framestats
$gfxRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys gfxinfo tools.hulauncher framestats" -TimeoutSec 45 -AllowNonZero
Save-Utf8File -Path (Join-Path $logDir "gfxinfo.txt") -Content $gfxRes.StdOut
Write-Host "[DIAG] gfxinfo.txt saved." -ForegroundColor Green

# 5. Hardware & ROM state snapshot
$hwLines = New-Object System.Collections.Generic.List[string]
$hwLines.Add("=== YT5760B HARDWARE & ROM SETTINGS ===")
$hwSettings = @(
    @{ Ns = "system"; Key = "Headlamp" },
    @{ Ns = "system"; Key = "Lamplet_state" },
    @{ Ns = "secure"; Key = "theme_mode" },
    @{ Ns = "system"; Key = "radio_area" },
    @{ Ns = "system"; Key = "DebugService" },
    @{ Ns = "system"; Key = "CURNAVIAPP" },
    @{ Ns = "secure"; Key = "enabled_notification_listeners" }
)
foreach ($item in $hwSettings) {
    $val = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace $item.Ns -Key $item.Key
    $hwLines.Add(("{0}/{1} = {2}" -f $item.Ns, $item.Key, $(if ($null -eq $val) { "<error>" } else { $val })))
}

$mediaSessionRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys media_session" -TimeoutSec 45 -AllowNonZero
$locationRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys location" -TimeoutSec 45 -AllowNonZero
$hwLines.Add("")
$hwLines.Add("=== dumpsys media_session ===")
$hwLines.Add($mediaSessionRes.StdOut.TrimEnd())
$hwLines.Add("")
$hwLines.Add("=== dumpsys location ===")
$hwLines.Add($locationRes.StdOut.TrimEnd())
Save-Utf8File -Path (Join-Path $logDir "hardware-state.txt") -Content (($hwLines -join "`n") + "`n")
Write-Host "[DIAG] hardware-state.txt saved." -ForegroundColor Green

# 6. Filtered logcat snapshot (waits $LogSeconds to observe live events)
$logFilterRegex = 'tools\.hulauncher|RadioService|Tuner|Avrcp|BtMusic|BluetoothMediaBrowser|Canbus|XyautoService|AndroidRuntime|FATAL'
Write-Host ("[DIAG] Observing logcat window for {0}s ..." -f $LogSeconds) -ForegroundColor Cyan
Start-Sleep -Seconds $LogSeconds
$logcatRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-d", "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime") -TimeoutSec 60 -AllowNonZero
Save-Utf8File -Path (Join-Path $logDir "logcat-full.txt") -Content $logcatRes.StdOut
$filteredLogLines = @($logcatRes.Lines | Where-Object { $_ -match $logFilterRegex })
Save-Utf8File -Path (Join-Path $logDir "logcat-filtered.txt") -Content (($filteredLogLines -join "`n") + "`n")
Write-Host ("[DIAG] logcat-filtered.txt saved ({0} matching lines out of {1} total)." -f $filteredLogLines.Count, $logcatRes.Lines.Count) -ForegroundColor Green

# 7. Optional Cold-Start Benchmark (3x force-stop + am start -W)
if ($ColdStartBench) {
    Write-Host ""
    Write-Host "[BENCH] Running 3x cold-start benchmark for tools.hulauncher/.MainActivity ..." -ForegroundColor Cyan
    $benchLines = New-Object System.Collections.Generic.List[string]
    $benchLines.Add("=== COLD-START BENCHMARK (3x am force-stop + am start -W) ===")
    $totalTimes = New-Object System.Collections.Generic.List[int]
    $waitTimes = New-Object System.Collections.Generic.List[int]

    for ($run = 1; $run -le 3; $run++) {
        [void](Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "am force-stop tools.hulauncher" -TimeoutSec 20 -AllowNonZero)
        Start-Sleep -Seconds 2
        $startRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "am start -W -n tools.hulauncher/.MainActivity" -TimeoutSec 45 -AllowNonZero
        $tTotal = $null
        $tWait = $null
        foreach ($ln in $startRes.Lines) {
            if ($ln -match 'TotalTime:\s*(\d+)') { $tTotal = [int]$Matches[1] }
            if ($ln -match 'WaitTime:\s*(\d+)')  { $tWait = [int]$Matches[1] }
        }
        if ($null -ne $tTotal) { $totalTimes.Add($tTotal) }
        if ($null -ne $tWait)  { $waitTimes.Add($tWait) }
        $row = ("Run {0}: TotalTime={1} ms, WaitTime={2} ms" -f $run, $(if ($null -ne $tTotal) { $tTotal } else { "N/A" }), $(if ($null -ne $tWait) { $tWait } else { "N/A" }))
        $benchLines.Add($row)
        $benchLines.Add($startRes.StdOut.TrimEnd())
        $benchLines.Add("")
        Write-Host ("  {0}" -f $row) -ForegroundColor Green
        Start-Sleep -Seconds 2
    }

    if ($totalTimes.Count -gt 0) {
        $totalStats = $totalTimes | Measure-Object -Minimum -Maximum -Average
        $summaryTotal = ("TotalTime stats (n={0}): min={1} ms, avg={2} ms, max={3} ms" -f $totalTimes.Count, $totalStats.Minimum, [Math]::Round($totalStats.Average, 1), $totalStats.Maximum)
        $benchLines.Add($summaryTotal)
        Write-Host ("  [SUMMARY] {0}" -f $summaryTotal) -ForegroundColor Cyan
    }
    if ($waitTimes.Count -gt 0) {
        $waitStats = $waitTimes | Measure-Object -Minimum -Maximum -Average
        $summaryWait = ("WaitTime  stats (n={0}): min={1} ms, avg={2} ms, max={3} ms" -f $waitTimes.Count, $waitStats.Minimum, [Math]::Round($waitStats.Average, 1), $waitStats.Maximum)
        $benchLines.Add($summaryWait)
        Write-Host ("  [SUMMARY] {0}" -f $summaryWait) -ForegroundColor Cyan
    }
    Save-Utf8File -Path (Join-Path $logDir "cold-start-bench.txt") -Content (($benchLines -join "`n") + "`n")
}

# 8. Optional GalaRadio Headless Probe (FGS-first start-foreground-service -> startservice fallback: isplay=1 + method_setFreq=102300)
if ($RadioProbe) {
    Write-Host ""
    Write-Host "[RADIO] Running GalaRadio headless probe (FGS-first -> startservice fallback: isplay=1 + method_setFreq=102300) ..." -ForegroundColor Cyan
    $radioLines = New-Object System.Collections.Generic.List[string]
    $radioLines.Add("=== GALARADIO HEADLESS PROBE ===")

    [void](Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-b", "crash", "-b", "main", "-b", "system", "-c") -TimeoutSec 20 -AllowNonZero)

    # Verified live on YT5760B: RadioService.onCreate() calls startForeground(1, notif), holds GAIN audio focus,
    # switches DSP mux to radio, and tunes cleanly. Call start-foreground-service FIRST, falling back to startservice
    # only on IllegalStateException / SecurityException / error.
    $radioFailPattern = 'Error:|IllegalStateException|SecurityException|Not allowed to start service|Background start not allowed|app is in background'
    function Invoke-GalaRadioServiceCmd {
        param(
            [Parameter(Mandatory = $true)][string]$StepLabel,
            [Parameter(Mandatory = $true)][string]$ServiceArgs
        )
        $cmdFgs = "am start-foreground-service $ServiceArgs"
        $radioLines.Add("${StepLabel} (start-foreground-service): $cmdFgs")
        $res = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $cmdFgs -TimeoutSec 30 -AllowNonZero
        $radioLines.Add("ExitCode: $($res.ExitCode)")
        $radioLines.Add($res.Combined.TrimEnd())
        if ($res.ExitCode -ne 0 -or ($res.Combined -match $radioFailPattern)) {
            $cmdWarm = "am startservice $ServiceArgs"
            $radioLines.Add("${StepLabel} fallback (startservice): $cmdWarm")
            $res = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $cmdWarm -TimeoutSec 30 -AllowNonZero
            $radioLines.Add("Fallback ExitCode: $($res.ExitCode)")
            $radioLines.Add($res.Combined.TrimEnd())
        }
        $radioLines.Add("")
        return $res
    }

    $resPlay = Invoke-GalaRadioServiceCmd -StepLabel "Command 1" -ServiceArgs "-n com.acloud.stub.extradio/com.radio.service.RadioService -a xy.android.radio.isplay --ei isplay 1"
    Write-Host ("  [Step 1] isplay=1 exit={0}: {1}" -f $resPlay.ExitCode, ($resPlay.Combined -replace "`n", " ").Trim()) -ForegroundColor Gray

    Start-Sleep -Seconds 2

    $resFreq = Invoke-GalaRadioServiceCmd -StepLabel "Command 2" -ServiceArgs "-n com.acloud.stub.extradio/com.radio.service.RadioService -a com.android.xygala.ACTION_CONTROL_RADIO --es method method_setFreq --ei param_freq 102300"
    Write-Host ("  [Step 2] method_setFreq=102300 exit={0}: {1}" -f $resFreq.ExitCode, ($resFreq.Combined -replace "`n", " ").Trim()) -ForegroundColor Gray

    Write-Host ("[RADIO] Capturing RadioService/Tuner/ActivityManager logs & live state for {0}s ..." -f $LogSeconds) -ForegroundColor Cyan
    Start-Sleep -Seconds $LogSeconds

    $radioProc = Test-DeviceProcessAlive -AdbPath $adb -Serial $deviceSerial -ProcessName "com.acloud.stub.extradio"
    $radioPidVal = if ($radioProc.Alive -and $radioProc.Pids.Count -gt 0) { ($radioProc.Pids -join " ") } else { "" }
    $radioSvcRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys activity services com.acloud.stub.extradio" -TimeoutSec 20 -AllowNonZero
    $radioSvcFiltered = @($radioSvcRes.Lines | Where-Object { $_ -match 'ServiceRecord|isForeground|foregroundId|createdFromFg|createTime|startingBgTimeout|app=' })
    $radioAudioRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys audio" -TimeoutSec 20 -AllowNonZero
    $radioAudioFiltered = @($radioAudioRes.Lines | Where-Object { $_ -match 'Audio Focus stack|com\.acloud\.stub\.extradio' })

    $radioLines.Add("")
    $radioLines.Add("=== LIVE VERIFICATION AFTER ${LogSeconds}s (reliable even when persist.log.tag=FATAL) ===")
    $radioLines.Add("pidof com.acloud.stub.extradio = $(if ($radioPidVal) { $radioPidVal } else { '<not running>' }) (via $($radioProc.Via))")
    $radioLines.Add("--- dumpsys activity services com.acloud.stub.extradio ---")
    foreach ($ln in $radioSvcFiltered) { $radioLines.Add($ln) }
    $radioLines.Add("--- dumpsys audio (focus & extradio) ---")
    foreach ($ln in $radioAudioFiltered) { $radioLines.Add($ln) }

    $radioLogRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-d", "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime") -TimeoutSec 45 -AllowNonZero
    $radioLogFiltered = @($radioLogRes.Lines | Where-Object { $_ -match 'RadioService|Tuner|extradio|GalaRadio|tools\.hulauncher|ActivityManager|AndroidRuntime|FATAL' })
    Save-Utf8File -Path (Join-Path $logDir "radio-probe.txt") -Content (($radioLines -join "`n") + "`n")
    Save-Utf8File -Path (Join-Path $logDir "radio-probe-logcat.txt") -Content (($radioLogFiltered -join "`n") + "`n")
    $hasFg = ($radioSvcFiltered -join "`n") -match 'isForeground=true'
    $hasGain = ($radioAudioFiltered -join "`n") -match 'pack:\s*com\.acloud\.stub\.extradio.*gain:\s*GAIN\b'
    $radioSummaryColor = if ($hasFg -and $hasGain) { "Green" } elseif ($hasFg -or $hasGain) { "Yellow" } else { "Red" }
    Write-Host ("[RADIO] Live check after {0}s: PID={1}, isForeground={2}, AudioFocusGAIN={3}, logcat={4} lines." -f $LogSeconds, $(if ($radioPidVal) { $radioPidVal } else { "NONE" }), $hasFg, $hasGain, $radioLogFiltered.Count) -ForegroundColor $radioSummaryColor
}

# Print quick launcher PSS line if available
$totalPssLine = ($memLauncherRes.Lines | Where-Object { $_ -match '^\s*TOTAL:?\s+\d+' } | Select-Object -First 1)
Write-Host ""
Write-Host "================================================================" -ForegroundColor Green
Write-Host "  DIAGNOSTIC BUNDLE SAVED: $logDir" -ForegroundColor Green
if ($totalPssLine) {
    Write-Host ("  Launcher meminfo : {0}" -f $totalPssLine.Trim()) -ForegroundColor Green
}
Write-Host ("  Filtered logcat  : {0} lines" -f $filteredLogLines.Count) -ForegroundColor Green
Write-Host "================================================================" -ForegroundColor Green
