<#
.SYNOPSIS
    On-bench live diagnostic bundle collector, cold-start benchmark, and GalaRadio FM probe
    for Lacetti Drive OS 3.0 on YT5760B (Android 9 Pie core).
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag post-debloat -ColdStartBench
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag fm-check -RadioProbe -LogSeconds 10
#>
[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]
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

$DiagHardwareSettings = @(
    @{ Ns = "system"; Key = "Headlamp" },
    @{ Ns = "system"; Key = "Lamplet_state" },
    @{ Ns = "secure"; Key = "theme_mode" },
    @{ Ns = "system"; Key = "radio_area" },
    @{ Ns = "system"; Key = "DebugService" },
    @{ Ns = "system"; Key = "CURNAVIAPP" },
    @{ Ns = "system"; Key = "boot_xyapkstart" },
    @{ Ns = "system"; Key = "boot_xyapk_class" },
    @{ Ns = "system"; Key = "boot_xyapk" },
    @{ Ns = "system"; Key = "bt_pair_ssp_auto" },
    @{ Ns = "global"; Key = "xy_ext_bootstart0" },
    @{ Ns = "global"; Key = "xy_ext_bootstart1" },
    @{ Ns = "global"; Key = "xy_ext_bootstart2" },
    @{ Ns = "secure"; Key = "default_input_method" },
    @{ Ns = "secure"; Key = "enabled_notification_listeners" }
)

function Get-GalaRadioTeardownCommandList {
    # Matches RadioController.buildTerminateBroadcasts():
    # 1) Package-scoped MAINUI_UPDATE with String[] extras ["KillAppSync", "", "?com.acloud.stub.extradio?"]
    #    (single-quoted so POSIX sh never globs '?') -> RadioService.quitApp()
    # 2) Package-scoped xy.fmradio.quit -> closes stopped QtActivity
    return @(
        "am broadcast -p com.acloud.stub.extradio -a com.acloud.intent.android.MAINUI_UPDATE --esa extras 'KillAppSync,,?com.acloud.stub.extradio?'",
        "am broadcast -p com.acloud.stub.extradio -a xy.fmradio.quit"
    )
}

function Format-BenchStatsSummary {
    param(
        [Parameter(Mandatory = $true)][string]$Label,
        [Parameter(Mandatory = $true)][AllowEmptyCollection()][int[]]$Values
    )
    if ($null -eq $Values -or $Values.Count -eq 0) {
        throw "Format-BenchStatsSummary: Values must contain at least one numeric sample."
    }
    $inv = [System.Globalization.CultureInfo]::InvariantCulture
    $stats = $Values | Measure-Object -Minimum -Maximum -Average
    $avgStr = ([double]$stats.Average).ToString("F1", $inv)
    $minStr = ([int]$stats.Minimum).ToString($inv)
    $maxStr = ([int]$stats.Maximum).ToString($inv)
    return ("{0} stats (n={1}): min={2} ms, avg={3} ms, max={4} ms" -f $Label, $Values.Count, $minStr, $avgStr, $maxStr)
}

function Format-SafeDiagTag {
    param(
        [AllowEmptyString()][AllowNull()][string]$Tag
    )
    if ([string]::IsNullOrWhiteSpace($Tag)) {
        return "diag"
    }
    $s = $Tag.Trim() -replace '[^A-Za-z0-9_.-]', '_'
    $s = $s.Trim('.')
    $s = $s -replace '\.\.+', '_'
    $s = $s.Trim('.')
    if ($s.Length -gt 64) {
        $s = $s.Substring(0, 64).Trim('.')
    }
    if ([string]::IsNullOrWhiteSpace($s)) {
        return "diag"
    }
    return $s
}

function Invoke-GalaRadioServiceCmd {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$StepLabel,
        [Parameter(Mandatory = $true)][string]$ServiceArgs,
        [AllowNull()][System.Collections.Generic.List[string]]$LogLines = $null
    )
    if ([string]::IsNullOrWhiteSpace($ServiceArgs) -or ($ServiceArgs -match '[\x00-\x1F\x7F]') -or ($ServiceArgs -match '[^-A-Za-z0-9_./:+,= ]')) {
        throw ("Invoke-GalaRadioServiceCmd: ServiceArgs contains disallowed control or shell metacharacters: '{0}'." -f $ServiceArgs)
    }
    $tokens = @($ServiceArgs.Trim() -split ' +' | Where-Object { -not [string]::IsNullOrEmpty($_) })
    if ($tokens.Count -eq 0) {
        throw "Invoke-GalaRadioServiceCmd: ServiceArgs produced no tokens."
    }
    $quotedArgs = ($tokens | ForEach-Object { Format-PosixSingleQuoted -Value $_ }) -join " "
    $radioFailPattern = 'Error:|IllegalStateException|SecurityException|Not allowed to start service|Background start not allowed|app is in background|Unknown command|Failure|Exception'
    $cmdFgs = "am start-foreground-service $quotedArgs"
    if ($null -ne $LogLines) { $LogLines.Add("${StepLabel} (start-foreground-service): $cmdFgs") }
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $cmdFgs -TimeoutSec 30 -AllowNonZero
    if ($null -ne $LogLines) {
        $LogLines.Add("ExitCode: $($res.ExitCode)")
        $LogLines.Add($res.Combined.TrimEnd())
    }
    if ($res.ExitCode -ne 0 -or ($res.Combined -match $radioFailPattern)) {
        $cmdWarm = "am startservice $quotedArgs"
        if ($null -ne $LogLines) { $LogLines.Add("${StepLabel} fallback (startservice): $cmdWarm") }
        $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $cmdWarm -TimeoutSec 30 -AllowNonZero
        if ($null -ne $LogLines) {
            $LogLines.Add("Fallback ExitCode: $($res.ExitCode)")
            $LogLines.Add($res.Combined.TrimEnd())
        }
    }
    if ($null -ne $LogLines) { $LogLines.Add("") }
    return $res
}

function Invoke-ColdStartBenchRun {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [int]$FirstStopDelayMs = 300,
        [int]$RetryStopDelayMs = 0,
        [switch]$ActiveHome
    )
    $null = $RetryStopDelayMs
    $preAlive = $false
    $prePids = @()
    if (-not $ActiveHome) {
        [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "am force-stop tools.hulauncher" -TimeoutSec 20 -AllowNonZero)
        if ($FirstStopDelayMs -gt 0) {
            Start-Sleep -Milliseconds $FirstStopDelayMs
        }
        $preCheck = Test-DeviceProcessAlive -AdbPath $AdbPath -Serial $Serial -ProcessName "tools.hulauncher"
        $preAlive = [bool]$preCheck.Alive
        $prePids = @($preCheck.Pids)
    }

    $startRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "am start -W -S -n tools.hulauncher/.MainActivity" -TimeoutSec 45 -AllowNonZero
    $tTotal = $null
    $tWait = $null
    $launchState = ""
    $invCulture = [System.Globalization.CultureInfo]::InvariantCulture
    $intStyle = [System.Globalization.NumberStyles]::None
    foreach ($ln in $startRes.Lines) {
        [int]$parsedMs = 0
        if ($ln -match 'TotalTime:\s*(\d+)' -and [int]::TryParse($Matches[1], $intStyle, $invCulture, [ref]$parsedMs)) { $tTotal = $parsedMs }
        if ($ln -match 'WaitTime:\s*(\d+)' -and [int]::TryParse($Matches[1], $intStyle, $invCulture, [ref]$parsedMs))  { $tWait = $parsedMs }
        if ($ln -match 'LaunchState:\s*([A-Za-z]+)') { $launchState = $Matches[1].Trim().ToUpperInvariant() }
    }

    $coldVerified = if ($launchState -eq "COLD") {
        $true
    } elseif ($launchState -eq "WARM" -or $launchState -eq "HOT") {
        $false
    } else {
        (-not $preAlive)
    }

    return [PSCustomObject]@{
        ColdVerified = $coldVerified
        LaunchState  = $launchState
        PreAlive     = $preAlive
        PrePids      = $prePids
        TotalTimeMs  = $tTotal
        WaitTimeMs   = $tWait
        StdOut       = $startRes.StdOut
    }
}

function Select-BluetoothManagerEnableLog {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$Lines,
        [int]$MaxLines = 80
    )
    $selected = New-Object System.Collections.Generic.List[string]
    if ($MaxLines -le 0 -or $null -eq $Lines -or $Lines.Count -eq 0) {
        return @()
    }
    foreach ($ln in $Lines) {
        if ($ln -match '^\s*AdapterProperties\b') {
            break
        }
        $selected.Add($ln)
        if ($selected.Count -ge $MaxLines) {
            break
        }
    }
    return $selected.ToArray()
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

if (-not [string]::IsNullOrWhiteSpace($Serial) -and (Test-ForbiddenAdbSerial -CandidateSerial $Serial.Trim())) {
    throw ("HARD SAFETY BLOCK: Refusing to target blocked ADB address '{0}' (DRIVEDECK_BLOCKED_ADB_SERIALS)." -f $Serial.Trim())
}
$targetDesc = if ([string]::IsNullOrWhiteSpace($Serial)) { "YT5760B USB ADB device" } else { $Serial.Trim() }
if (-not $PSCmdlet.ShouldProcess($targetDesc, ("Collect YT5760B diagnostic bundle (Tag={0})" -f $Tag))) {
    return
}

$paths = Get-BenchPathSet -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $Serial

$safeTag = Format-SafeDiagTag -Tag $Tag

$ts = Get-BenchTimestamp
$logDir = New-UniqueBenchDirectory -ParentDir $paths.LogsRoot -BaseName ("{0}-{1}" -f $ts, $safeTag)

$formatDiagOutput = {
    param([object]$Res, [string]$CmdLabel)
    if ($Res.ExitCode -eq 0) {
        return $Res.StdOut
    }
    $body = if ($null -eq $Res.StdOut) { "" } else { [string]$Res.StdOut }
    $errText = if ($null -eq $Res.StdErr) { "" } else { [string]$Res.StdErr }
    if (-not [string]::IsNullOrWhiteSpace($errText)) {
        if ((-not [string]::IsNullOrEmpty($body)) -and (-not $body.EndsWith("`n"))) {
            $body += "`n"
        }
        return ($body + ("--- STDERR (exit {0}) ---`n{1}" -f $Res.ExitCode, $errText))
    }
    if ([string]::IsNullOrEmpty($body)) {
        return ("# Command '{0}' exited with code {1} and produced no output.`n" -f $CmdLabel, $Res.ExitCode)
    }
    return $body
}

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
Save-Utf8File -Path (Join-Path $logDir "meminfo-launcher.txt") -Content (& $formatDiagOutput $memLauncherRes "dumpsys meminfo tools.hulauncher")

$memFullRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys meminfo" -TimeoutSec 60 -AllowNonZero
Save-Utf8File -Path (Join-Path $logDir "meminfo-summary.txt") -Content (& $formatDiagOutput $memFullRes "dumpsys meminfo")
Write-Host "[DIAG] meminfo-launcher.txt + meminfo-summary.txt saved." -ForegroundColor Green

# 4. GFX framestats
$gfxRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys gfxinfo tools.hulauncher framestats" -TimeoutSec 45 -AllowNonZero
Save-Utf8File -Path (Join-Path $logDir "gfxinfo.txt") -Content (& $formatDiagOutput $gfxRes "dumpsys gfxinfo tools.hulauncher framestats")
Write-Host "[DIAG] gfxinfo.txt saved." -ForegroundColor Green

# 5. Hardware & ROM state snapshot
$hwLines = New-Object System.Collections.Generic.List[string]
$hwLines.Add("=== YT5760B HARDWARE & ROM SETTINGS ===")
foreach ($item in $DiagHardwareSettings) {
    $val = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace $item.Ns -Key $item.Key
    $hwLines.Add(("{0}/{1} = {2}" -f $item.Ns, $item.Key, $(if ($null -eq $val) { "<error>" } else { $val })))
}
$persistLogRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "getprop persist.log.tag" -TimeoutSec 15 -AllowNonZero
$persistLogTag = if ($persistLogRes.ExitCode -eq 0) { $persistLogRes.StdOut.Trim() } else { "" }
$persistLogDisp = if ($persistLogRes.ExitCode -eq 0) {
    if ([string]::IsNullOrEmpty($persistLogTag)) { "<unset>" } else { $persistLogTag }
} else {
    (& $formatDiagOutput $persistLogRes "getprop persist.log.tag").TrimEnd()
}
$hwLines.Add(("prop/persist.log.tag = {0}" -f $persistLogDisp))

$btMgrRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys bluetooth_manager" -TimeoutSec 45 -AllowNonZero
$btEnableLines = @(Select-BluetoothManagerEnableLog -Lines $btMgrRes.Lines)
$hwLines.Add("")
$hwLines.Add("=== dumpsys bluetooth_manager (Status & Enable log) ===")
if ($btMgrRes.ExitCode -eq 0) {
    foreach ($ln in $btEnableLines) { $hwLines.Add($ln) }
} else {
    $hwLines.Add((& $formatDiagOutput $btMgrRes "dumpsys bluetooth_manager").TrimEnd())
}

$wlRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys deviceidle whitelist" -TimeoutSec 30 -AllowNonZero
$hwLines.Add("")
$hwLines.Add("=== dumpsys deviceidle whitelist ===")
$hwLines.Add((& $formatDiagOutput $wlRes "dumpsys deviceidle whitelist").TrimEnd())

$mediaSessionRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys media_session" -TimeoutSec 45 -AllowNonZero
$locationRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys location" -TimeoutSec 45 -AllowNonZero
$hwLines.Add("")
$hwLines.Add("=== dumpsys media_session ===")
$hwLines.Add((& $formatDiagOutput $mediaSessionRes "dumpsys media_session").TrimEnd())
$hwLines.Add("")
$hwLines.Add("=== dumpsys location ===")
$hwLines.Add((& $formatDiagOutput $locationRes "dumpsys location").TrimEnd())
Save-Utf8File -Path (Join-Path $logDir "hardware-state.txt") -Content (($hwLines -join "`n") + "`n")
Write-Host "[DIAG] hardware-state.txt saved." -ForegroundColor Green

# 6. Filtered logcat snapshot (clear stale history BEFORE waiting $LogSeconds)
$logFilterRegex = 'tools\.hulauncher|ools\.hulauncher|tools\.hulaunche|RadioService|Tuner|Avrcp|BtMusic|BluetoothMediaBrowser|Canbus|XyautoService|AndroidRuntime|FATAL|ANR in|SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS|Fatal signal'
[void](Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-b", "crash", "-b", "main", "-b", "system", "-c") -TimeoutSec 20 -AllowNonZero)
Write-Host ("[DIAG] Cleared stale logcat; observing live window for {0}s ..." -f $LogSeconds) -ForegroundColor Cyan
Start-Sleep -Seconds $LogSeconds
$logcatRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-d", "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime") -TimeoutSec 60 -AllowNonZero
Save-Utf8File -Path (Join-Path $logDir "logcat-full.txt") -Content (& $formatDiagOutput $logcatRes "adb logcat -d")
$filteredLogLines = @($logcatRes.Lines | Where-Object { $_ -match $logFilterRegex })
Save-Utf8File -Path (Join-Path $logDir "logcat-filtered.txt") -Content (($filteredLogLines -join "`n") + "`n")
Write-Host ("[DIAG] logcat-filtered.txt saved ({0} matching lines out of {1} total)." -f $filteredLogLines.Count, $logcatRes.Lines.Count) -ForegroundColor Green
if ($filteredLogLines.Count -eq 0 -and $persistLogTag -eq "FATAL") {
    Write-Host "[DIAG] Note: persist.log.tag=FATAL suppresses non-fatal Java/native logs on this ROM (expected)." -ForegroundColor DarkGray
}

# 7. Optional Cold-Start Benchmark (3x am start -W -S + LaunchState verify; skips redundant force-stop respawn loop when active HOME)
if ($ColdStartBench) {
    Write-Host ""
    Write-Host "[BENCH] Running 3x cold-start benchmark for tools.hulauncher/.MainActivity ..." -ForegroundColor Cyan
    $homeRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME" -TimeoutSec 20 -AllowNonZero
    $lastHomeLine = ($homeRes.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Last 1)
    $isActiveHome = ($null -ne $lastHomeLine) -and ($lastHomeLine.Trim() -match '^tools\.hulauncher/')
    $benchLines = New-Object System.Collections.Generic.List[string]
    $benchLines.Add(("=== COLD-START BENCHMARK (3x am start -W -S + LaunchState; activeHome={0}) ===" -f $isActiveHome))
    $totalTimes = New-Object System.Collections.Generic.List[int]
    $waitTimes = New-Object System.Collections.Generic.List[int]

    for ($run = 1; $run -le 3; $run++) {
        $runRes = Invoke-ColdStartBenchRun -AdbPath $adb -Serial $deviceSerial -ActiveHome:$isActiveHome
        $coldVerified = [bool]$runRes.ColdVerified
        $tTotal = $runRes.TotalTimeMs
        $tWait = $runRes.WaitTimeMs
        $launchStateDisp = if ([string]::IsNullOrEmpty($runRes.LaunchState)) { "UNKNOWN" } else { $runRes.LaunchState }
        if (-not $coldVerified) {
            Write-Warning ("  [BENCH] Run {0}: ColdVerified=False (LaunchState={1}, preAlive={2}, PIDs={3}); timing may be warm/hot." -f $run, $launchStateDisp, $runRes.PreAlive, ($runRes.PrePids -join ","))
        }
        if ($null -ne $tTotal) { $totalTimes.Add($tTotal) }
        if ($null -ne $tWait)  { $waitTimes.Add($tWait) }
        $row = ("Run {0}: ColdVerified={1}, LaunchState={2}, TotalTime={3} ms, WaitTime={4} ms" -f `
            $run, $coldVerified, $launchStateDisp, $(if ($null -ne $tTotal) { $tTotal } else { "N/A" }), $(if ($null -ne $tWait) { $tWait } else { "N/A" }))
        $benchLines.Add($row)
        if (-not $coldVerified) {
            $benchLines.Add(("WARNING: non-cold start (LaunchState={0}, preAlive={1}, PIDs={2})" -f $launchStateDisp, $runRes.PreAlive, ($runRes.PrePids -join ",")))
        }
        $benchLines.Add($runRes.StdOut.TrimEnd())
        $benchLines.Add("")
        Write-Host ("  {0}" -f $row) -ForegroundColor Green
        Start-Sleep -Seconds 2
    }

    if ($totalTimes.Count -gt 0) {
        $summaryTotal = Format-BenchStatsSummary -Label "TotalTime" -Values $totalTimes.ToArray()
        $benchLines.Add($summaryTotal)
        Write-Host ("  [SUMMARY] {0}" -f $summaryTotal) -ForegroundColor Cyan
    }
    if ($waitTimes.Count -gt 0) {
        $summaryWait = Format-BenchStatsSummary -Label "WaitTime " -Values $waitTimes.ToArray()
        $benchLines.Add($summaryWait)
        Write-Host ("  [SUMMARY] {0}" -f $summaryWait) -ForegroundColor Cyan
    }
    Save-Utf8File -Path (Join-Path $logDir "cold-start-bench.txt") -Content (($benchLines -join "`n") + "`n")
}

# 8. Optional GalaRadio Headless Probe (FGS-first start-foreground-service -> startservice fallback + clean teardown)
if ($RadioProbe) {
    Write-Host ""
    Write-Host "[RADIO] Running GalaRadio headless probe (FGS-first -> startservice fallback: isplay=1 + method_setFreq=102300) ..." -ForegroundColor Cyan
    $radioLines = New-Object System.Collections.Generic.List[string]
    $radioLines.Add("=== GALARADIO HEADLESS PROBE ===")

    [void](Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-b", "crash", "-b", "main", "-b", "system", "-c") -TimeoutSec 20 -AllowNonZero)

    # Verified live on YT5760B: RadioService.onCreate() calls startForeground(1, notif), holds GAIN audio focus,
    # switches DSP mux to radio, and tunes cleanly. Call start-foreground-service FIRST, falling back to startservice
    # only on IllegalStateException / SecurityException / error.
    $probeStarted = $false
    $radioPidVal = ""
    $radioSvcFiltered = @()
    $radioAudioFiltered = @()
    $radioLogFiltered = @()

    try {
        $probeStarted = $true
        $resPlay = Invoke-GalaRadioServiceCmd -AdbPath $adb -Serial $deviceSerial -StepLabel "Command 1" `
            -ServiceArgs "-n com.acloud.stub.extradio/com.radio.service.RadioService -a xy.android.radio.isplay --ei isplay 1" -LogLines $radioLines
        Write-Host ("  [Step 1] isplay=1 exit={0}: {1}" -f $resPlay.ExitCode, ($resPlay.Combined -replace "`n", " ").Trim()) -ForegroundColor Gray

        Start-Sleep -Seconds 2

        $resFreq = Invoke-GalaRadioServiceCmd -AdbPath $adb -Serial $deviceSerial -StepLabel "Command 2" `
            -ServiceArgs "-n com.acloud.stub.extradio/com.radio.service.RadioService -a com.android.xygala.ACTION_CONTROL_RADIO --es method method_setFreq --ei param_freq 102300" -LogLines $radioLines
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
        $radioLogFiltered = @($radioLogRes.Lines | Where-Object { $_ -match 'RadioService|Tuner|extradio|GalaRadio|tools\.hulauncher|ools\.hulauncher|tools\.hulaunche|ActivityManager|AndroidRuntime|FATAL|ANR in|SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS|Fatal signal' })
        $radioLogContent = if ($radioLogRes.ExitCode -eq 0) {
            ($radioLogFiltered -join "`n") + "`n"
        } else {
            (& $formatDiagOutput $radioLogRes "adb logcat -d (radio probe)").TrimEnd() + "`n"
        }
        Save-Utf8File -Path (Join-Path $logDir "radio-probe-logcat.txt") -Content $radioLogContent
    }
    finally {
        if ($probeStarted) {
            # Clean teardown: send package-scoped MAINUI_UPDATE (KillAppSync / ?com.acloud.stub.extradio?) + xy.fmradio.quit
            # so probing does NOT leave zombie RadioService armed in memory (48.5 MiB + mIsRadioExtGetFocus=true).
            $radioLines.Add("")
            $radioLines.Add("=== CLEAN TEARDOWN (KillAppSync + xy.fmradio.quit) ===")
            $teardownCmds = Get-GalaRadioTeardownCommandList
            foreach ($tdCmd in $teardownCmds) {
                try {
                    $tdRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $tdCmd -TimeoutSec 20 -AllowNonZero
                    $radioLines.Add("Command : $tdCmd")
                    $radioLines.Add("ExitCode: $($tdRes.ExitCode)")
                    $radioLines.Add($tdRes.Combined.TrimEnd())
                } catch {
                    $radioLines.Add("Command : $tdCmd")
                    $radioLines.Add("Exception: $($_.Exception.Message)")
                    Write-Warning ("[RADIO] Teardown command failed ({0}): {1}" -f $tdCmd, $_.Exception.Message)
                }
            }
            try {
                Start-Sleep -Seconds 1
                $radioAfterTeardown = Test-DeviceProcessAlive -AdbPath $adb -Serial $deviceSerial -ProcessName "com.acloud.stub.extradio"
                $afterPidVal = if ($radioAfterTeardown.Alive -and $radioAfterTeardown.Pids.Count -gt 0) { ($radioAfterTeardown.Pids -join " ") } else { "<stopped>" }
                $radioLines.Add("Post-teardown pidof com.acloud.stub.extradio = $afterPidVal")
                Write-Host ("[RADIO] Clean teardown sent (KillAppSync + xy.fmradio.quit); post-teardown PID={0}" -f $afterPidVal) -ForegroundColor $(if (-not $radioAfterTeardown.Alive) { "Green" } else { "Yellow" })
            } catch {
                $radioLines.Add("Post-teardown check exception: $($_.Exception.Message)")
                Write-Warning ("[RADIO] Post-teardown check failed: {0}" -f $_.Exception.Message)
            }
            try {
                Save-Utf8File -Path (Join-Path $logDir "radio-probe.txt") -Content (($radioLines -join "`n") + "`n")
            } catch {
                Write-Warning ("[RADIO] Failed to save radio-probe.txt: {0}" -f $_.Exception.Message)
            }
        }
    }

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
exit 0
