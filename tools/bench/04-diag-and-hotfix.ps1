<#
.SYNOPSIS
    On-bench live diagnostic bundle collector, cold-start benchmark, and GalaRadio FM probe
    for DriveDeck OS 3.0.5 on YT5760B (Android 9 Pie core).
.PARAMETER Serial
    Optional ADB device serial or TCP endpoint to target.
.PARAMETER Tag
    Short label appended to the diagnostic output directory name (default: diag).
.PARAMETER ColdStartBench
    Run multi-iteration cold-start timing measurements for tools.hulauncher.
.PARAMETER RadioProbe
    Capture GalaRadio/XYAuto FM radio service state and broadcast probes.
.PARAMETER Doctor
    Run offline/device readiness diagnostics summary without clearing device logcat.
.PARAMETER DoctorOnly
    Run fast read-only Doctor healthcheck + TelemetryService dump ONLY (0 logcat -c, 0 screencap, 0 uiautomator).
.PARAMETER Json
    Also write structured doctor-report.json alongside doctor-report.txt when -Doctor or -DoctorOnly is active.
.PARAMETER Redact
    Redact PII (MAC addresses, coordinates, SSIDs, emails, phones, tokens, serials) from exported diagnostic logs before writing.
.PARAMETER LogSeconds
    Duration in seconds for bounded logcat capture (pure integer 1..300, default: 8).
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -DoctorOnly -Json
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag post-debloat -ColdStartBench
    powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag fm-check -RadioProbe -LogSeconds 10
#>
[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]
param(
    [string]$Serial = "",
    [string]$Tag = "diag",
    [switch]$ColdStartBench,
    [switch]$RadioProbe,
    [switch]$Doctor,
    [switch]$DoctorOnly,
    [switch]$Json,
    [switch]$Redact,
    [object]$LogSeconds = 8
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

function Resolve-DiagLogDuration {
    param(
        [AllowNull()][object]$Value
    )
    if ($null -eq $Value) {
        throw "Invalid -LogSeconds: value cannot be null (expected integer 1..300)."
    }
    if ($Value -is [int] -or $Value -is [long] -or $Value -is [int16] -or $Value -is [byte]) {
        $n = [long]$Value
        if ($n -lt 1 -or $n -gt 300) {
            throw ("Invalid -LogSeconds '{0}': must be an integer in range 1..300." -f $Value)
        }
        return [int]$n
    }
    if ($Value -is [string]) {
        $trimmed = $Value.Trim()
        [int]$parsed = 0
        if (($trimmed -notmatch '^\d+\z') -or
            (-not [int]::TryParse($trimmed, [System.Globalization.NumberStyles]::None, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$parsed)) -or
            $parsed -lt 1 -or $parsed -gt 300) {
            throw ("Invalid -LogSeconds '{0}': must be a pure integer (digits 0-9 only, no commas/decimals) in range 1..300." -f $Value)
        }
        return $parsed
    }
    throw ("Invalid -LogSeconds '{0}' (type {1}): must be a pure integer in range 1..300." -f $Value, $Value.GetType().FullName)
}

function Format-SafeDiagTag {
    param(
        [AllowEmptyString()][AllowNull()][string]$Tag
    )
    if ([string]::IsNullOrWhiteSpace($Tag)) {
        return "diag"
    }
    $s = $Tag.Trim() -replace '[^A-Za-z0-9_.-]', '_'
    $s = $s -replace '_+', '_'
    $s = $s.Trim('.', '_')
    $s = $s -replace '\.\.+', '_'
    $s = $s -replace '_+', '_'
    $s = $s.Trim('.', '_')
    if ($s.Length -gt 64) {
        $s = $s.Substring(0, 64).Trim('.', '_')
    }
    if ([string]::IsNullOrWhiteSpace($s) -or ($s -notmatch '[A-Za-z0-9]')) {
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
        [switch]$ActiveHome
    )
    $preAlive = $false
    $preCheckRan = $false
    $preCheckVia = ""
    $preCheckFailed = $false
    $prePids = @()
    if (-not $ActiveHome) {
        [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "am force-stop tools.hulauncher" -TimeoutSec 20 -AllowNonZero)
        if ($FirstStopDelayMs -gt 0) {
            Start-Sleep -Milliseconds $FirstStopDelayMs
        }
        $preCheck = Test-DeviceProcessAlive -AdbPath $AdbPath -Serial $Serial -ProcessName "tools.hulauncher"
        $preCheckRan = $true
        $preCheckVia = if ($null -ne $preCheck.PSObject.Properties['Via']) { [string]$preCheck.Via } else { "" }
        $preCheckFailed = ($preCheckVia -ceq "ps-failed")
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

    $startErrPat = '(?mi)(^\s*(?:Error|Failed|Failure)\b|Exception|Permission Denial|SecurityException|Status:\s*timeout|Warning:\s*Activity not started|Can''t find service:)'
    $startDrainTimedOut = ($null -ne $startRes.PSObject.Properties['StreamDrainTimedOut']) -and [bool]$startRes.StreamDrainTimedOut
    $launchSucceeded = ($startRes.ExitCode -eq 0) -and
        (-not $startDrainTimedOut) -and
        ([string]::IsNullOrWhiteSpace($startRes.StdErr)) -and
        ($startRes.Combined -match '(?mi)^Status:\s*ok\s*$') -and
        ($startRes.Combined -notmatch $startErrPat)

    $coldVerified = if (-not $launchSucceeded) {
        $false
    } elseif ($launchState -eq "COLD") {
        $true
    } elseif ($launchState -eq "WARM" -or $launchState -eq "HOT") {
        $false
    } else {
        ((-not $ActiveHome) -and $preCheckRan -and (-not $preCheckFailed) -and (-not $preAlive))
    }

    return [PSCustomObject]@{
        ColdVerified    = $coldVerified
        LaunchSucceeded = $launchSucceeded
        LaunchState     = $launchState
        ExitCode        = $startRes.ExitCode
        StdErr          = $startRes.StdErr
        PreAlive        = $preAlive
        PreCheckVia     = $preCheckVia
        PreCheckFailed  = $preCheckFailed
        PrePids         = $prePids
        TotalTimeMs     = $tTotal
        WaitTimeMs      = $tWait
        StdOut          = $startRes.StdOut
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

function Select-BluetoothBondedObdDevice {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$Lines
    )
    $enabled = $false
    $seenEnabled = $false
    $obdList = New-Object System.Collections.Generic.List[string]
    $otherCount = 0
    if ($null -eq $Lines -or $Lines.Count -eq 0) {
        return [PSCustomObject]@{ Enabled = $false; SeenEnabled = $false; ObdDevices = @(); FilteredOtherCount = 0 }
    }
    $inBonded = $false
    $bondedIndent = -1
    # Aligned with Elm327Protocol.kt OBD_NAME_TOKENS after stripping '-', '_', and whitespace
    $obdNormPattern = '(?i)(?:OBD|ELM327|VGATE|ICAR|VLINK|VIECAR|KONNWEI|KW90|CARISTA|VEEPEAK|BAFX|THINKDIAG|MUCAR|AUTEL)'
    $macLinePattern = '^\s*([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\s*(?:\[([^\]]+)\])?\s*(.*)$'
    foreach ($raw in $Lines) {
        if ($null -eq $raw) { continue }
        $ln = [string]$raw
        if ((-not $seenEnabled) -and ($ln -match '(?i)^\s*enabled:\s*(true|false)\b')) {
            $seenEnabled = $true
            $enabled = ($Matches[1].ToLowerInvariant() -eq "true")
        }
        if ($ln -match '(?i)^(\s*)Bonded\s+devices\s*:') {
            $inBonded = $true
            $bondedIndent = $Matches[1].Length
            continue
        }
        if ($inBonded) {
            if ([string]::IsNullOrWhiteSpace($ln)) {
                $inBonded = $false
                continue
            }
            $curIndent = ($ln -replace '^(\s*).*$', '$1').Length
            if ($curIndent -le $bondedIndent) {
                $inBonded = $false
                continue
            }
            if ($ln -match '^\S' -or $ln -match '(?i)^\s*(?:ScanMode|Discoverable|ConnectionState|Profile:|mCallbacks|Bluetooth\s+Manager)\b') {
                $inBonded = $false
                continue
            }
            if ($ln -match $macLinePattern) {
                $mac = $Matches[1]
                $transport = if ($Matches[2]) { "[$($Matches[2])] " } else { "" }
                $devName = $Matches[3].Trim()
                $normalizedName = ($devName -replace '[-_\s]+', '')
                if ($normalizedName -match $obdNormPattern) {
                    $obdList.Add(("{0} {1}{2}" -f $mac, $transport, $devName).Trim())
                } else {
                    $otherCount++
                }
            } elseif ($ln -match '^\s*[A-Za-z][A-Za-z0-9_ ]*:\s*') {
                $inBonded = $false
            }
        }
    }
    return [PSCustomObject]@{
        Enabled            = $enabled
        SeenEnabled        = $seenEnabled
        ObdDevices         = $obdList.ToArray()
        FilteredOtherCount = $otherCount
    }
}

# Shared XML-safe Protect-DiagTextPii & Protect-DiagXmlPii live in tools/bench/lib/DiagPiiRedactor.ps1 (loaded via bench-common.ps1).

function Format-DiagDeviceIdentityText {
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

function Test-TelemetryServiceRecordAlive {
    param(
        [AllowEmptyString()][AllowNull()][string]$ServicesDump = ""
    )
    if ([string]::IsNullOrWhiteSpace($ServicesDump)) {
        return $false
    }
    $telemHeaderPat = 'ServiceRecord\{[^\}]*tools\.hulauncher/(?:tools\.hulauncher\.|\.)service\.TelemetryService'
    $inTelemetryBlock = $false
    foreach ($raw in ($ServicesDump -split "`r?`n")) {
        if ($raw -match '^\s*\*?\s*ServiceRecord\{') {
            $inTelemetryBlock = ($raw -match $telemHeaderPat)
            continue
        }
        if ($inTelemetryBlock) {
            if ($raw -match '^\s*(?:ACTIVITY\s+MANAGER|Connection\s+bindings|Restarting\s+services)\b') {
                $inTelemetryBlock = $false
                continue
            }
            if ($raw -match '\bapp=ProcessRecord\{') {
                return $true
            }
        }
    }
    return $false
}

function Test-DiagNotificationListenerBound {
    param(
        [AllowEmptyString()][AllowNull()][string]$NotificationDump = ""
    )
    if ([string]::IsNullOrWhiteSpace($NotificationDump)) {
        return $false
    }
    return (Test-DriveDeckNotificationListenerBound -Lines @($NotificationDump -split "`r?`n"))
}

function Invoke-DoctorCheckEvaluation {
    param(
        [Parameter(Mandatory = $true)][object]$Banner,
        [AllowEmptyString()][string]$PackageDump = "",
        [int]$PackageDumpExit = 0,
        [AllowEmptyString()][string]$WriteSettingsAppOp = "",
        [int]$WriteSettingsExit = 0,
        [AllowEmptyString()][AllowNull()][string]$EnabledListeners = "",
        [AllowEmptyString()][string]$NotificationDump = "",
        [int]$NotificationDumpExit = 0,
        [AllowEmptyString()][string]$ServicesDump = "",
        [int]$ServicesDumpExit = 0,
        [AllowEmptyString()][string]$LocationDump = "",
        [int]$LocationDumpExit = 0,
        [AllowNull()][object]$Headlamp = "",
        [AllowNull()][object]$LampletState = "",
        [AllowNull()][object]$ThemeMode = "",
        [AllowEmptyString()][string]$MbtilesProbe = "",
        [int]$MbtilesProbeExit = 0,
        [AllowEmptyCollection()][AllowNull()][string[]]$BluetoothLines = @(),
        [int]$BluetoothExit = 0,
        [AllowNull()][object]$BtPairSspAuto = "",
        [AllowNull()][object]$BootXyapkStart = "",
        [AllowEmptyString()][string]$HomeResolver = "",
        [AllowEmptyString()][string]$DexoptDump = ""
    )
    $checks = New-Object System.Collections.Generic.List[object]
    $inv = [System.Globalization.CultureInfo]::InvariantCulture
    $isLowRam = ($null -ne $Banner.LowRam) -and ([string]$Banner.LowRam).Trim().ToLowerInvariant() -eq "true"

    # 1. ROM / low_ram identity + YT5760B boot_xyapkstart / HOME / ART speed-profile regression checks
    $romExtras = New-Object System.Collections.Generic.List[string]
    $romFixes = New-Object System.Collections.Generic.List[string]
    $bootXyVal = if ($null -eq $BootXyapkStart) { "" } else { ([string]$BootXyapkStart).Trim() }
    if ($bootXyVal -ceq "1") {
        $romExtras.Add("boot_xyapkstart=1")
        $romFixes.Add("adb shell settings put system boot_xyapkstart 0")
    }
    $homeTrim = if ([string]::IsNullOrWhiteSpace($HomeResolver)) { "" } else { $HomeResolver.Trim() }
    if (($homeTrim -match '^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+\z') -and ($homeTrim -notmatch '^tools\.hulauncher/')) {
        $romExtras.Add("home=$homeTrim")
        $romFixes.Add("adb shell cmd package set-home-activity tools.hulauncher/.MainActivity")
    }
    $launcherDexoptLines = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($DexoptDump)) {
        $inLauncherDexopt = $false
        foreach ($dln in ($DexoptDump -split "`r?`n")) {
            if ($dln -match '^\s*\[tools\.hulauncher\]\s*$') {
                $inLauncherDexopt = $true
                $launcherDexoptLines.Add($dln)
                continue
            }
            if ($inLauncherDexopt) {
                if ($dln -match '^\s*\[[^\]]+\]' -or $dln -match '^\S') { break }
                $launcherDexoptLines.Add($dln)
            }
        }
    }
    $launcherDexoptBlock = $launcherDexoptLines -join "`n"
    if (($launcherDexoptLines.Count -gt 0) -and ($launcherDexoptBlock -notmatch 'status=speed-profile\b')) {
        $romExtras.Add("art!=speed-profile")
        $romFixes.Add("adb shell cmd package compile -m speed-profile -f tools.hulauncher")
    }
    $romExtraStr = if ($romExtras.Count -gt 0) { "; " + ($romExtras -join ", ") } else { "" }
    $romFixStr = if ($romFixes.Count -gt 0) { $romFixes -join " ; " } else { "" }

    if ([string]::IsNullOrWhiteSpace([string]$Banner.Model) -and [string]::IsNullOrWhiteSpace([string]$Banner.BuildId)) {
        $checks.Add([PSCustomObject]@{ Id = 1; Subsystem = "ROM / low_ram identity"; Status = "FAIL"; Summary = "Missing device identity props"; FixHint = "Reconnect USB ADB and verify 'adb shell getprop ro.product.model'" })
    } elseif ($isLowRam -or [bool]$Banner.SpoofDetected -or $romExtras.Count -gt 0) {
        $hint1 = if (-not [string]::IsNullOrEmpty($romFixStr)) { $romFixStr } else { "Pie-spoof/low_ram ROM detected (expected on YT5760B); keep NotificationListener fallback enabled" }
        $checks.Add([PSCustomObject]@{ Id = 1; Subsystem = "ROM / low_ram identity"; Status = "WARN"; Summary = ("model={0}, build={1}, sdk={2}/pm={3}, vndk={4}, low_ram={5}, spoof={6}{7}" -f $Banner.Model, $Banner.BuildId, $Banner.PropSdk, $Banner.PackageMgrSdk, $Banner.VndkVersion, $Banner.LowRam, $Banner.SpoofDetected, $romExtraStr); FixHint = $hint1 })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 1; Subsystem = "ROM / low_ram identity"; Status = "PASS"; Summary = ("model={0}, build={1}, sdk={2}, vndk={3}, low_ram={4}" -f $Banner.Model, $Banner.BuildId, $Banner.PropSdk, $Banner.VndkVersion, $Banner.LowRam); FixHint = "" })
    }

    # 2. Runtime permissions + WRITE_SETTINGS appop
    $reqPerms = @(
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE"
    )
    $missingPerms = New-Object System.Collections.Generic.List[string]
    foreach ($rp in $reqPerms) {
        if ($PackageDump -notmatch ([regex]::Escape($rp) + ':\s*granted=true')) {
            $missingPerms.Add(($rp -replace '^android\.permission\.', ''))
        }
    }
    $wsAllowed = ($WriteSettingsExit -eq 0) -and ($WriteSettingsAppOp -match '(?i)WRITE_SETTINGS:\s*allow\b')
    if ($PackageDumpExit -ne 0 -or $missingPerms.Count -gt 0) {
        $checks.Add([PSCustomObject]@{ Id = 2; Subsystem = "Runtime permissions + WRITE_SETTINGS"; Status = "FAIL"; Summary = ("missing=[{0}], WRITE_SETTINGS_allow={1}" -f ($missingPerms -join ","), $wsAllowed); FixHint = "Re-run .\tools\bench\02-install-and-smoke.ps1 or grant missing permissions via 'adb shell pm grant tools.hulauncher ...'" })
    } elseif (-not $wsAllowed) {
        $checks.Add([PSCustomObject]@{ Id = 2; Subsystem = "Runtime permissions + WRITE_SETTINGS"; Status = "WARN"; Summary = "4/4 runtime perms granted; WRITE_SETTINGS not 'allow' (window brightness fallback active)"; FixHint = "adb shell cmd appops set tools.hulauncher WRITE_SETTINGS allow" })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 2; Subsystem = "Runtime permissions + WRITE_SETTINGS"; Status = "PASS"; Summary = "4/4 runtime perms granted, WRITE_SETTINGS=allow"; FixHint = "" })
    }

    # 3. NotificationListener enabled-vs-bound + TelemetryService alive (strictly scoped per record)
    $compPat = 'tools\.hulauncher/(?:tools\.hulauncher\.|\.)service\.MediaNotificationListener'
    $nlEnabled = (-not [string]::IsNullOrWhiteSpace($EnabledListeners)) -and ($EnabledListeners -match $compPat)
    $nlBound = ($NotificationDumpExit -eq 0) -and (Test-DiagNotificationListenerBound -NotificationDump $NotificationDump)
    $telemAlive = ($ServicesDumpExit -eq 0) -and (Test-TelemetryServiceRecordAlive -ServicesDump $ServicesDump)
    if ($ServicesDumpExit -ne 0 -or $NotificationDumpExit -ne 0) {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "FAIL"; Summary = ("ADB query error (servicesExit={0}, notifExit={1}); alive={2}, bound={3}" -f $ServicesDumpExit, $NotificationDumpExit, $telemAlive, $nlBound); FixHint = "Check ADB transport and run 'adb shell dumpsys activity services tools.hulauncher'" })
    } elseif (-not $telemAlive) {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "FAIL"; Summary = ("TelemetryService not alive; listener enabled={0}, bound={1}" -f $nlEnabled, $nlBound); FixHint = "adb shell am start -n tools.hulauncher/.MainActivity" })
    } elseif ($nlEnabled -and $nlBound) {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "PASS"; Summary = "Listener enabled+bound, TelemetryService alive"; FixHint = "" })
    } elseif ($isLowRam) {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "WARN"; Summary = ("TelemetryService alive; listener enabled={0}, bound={1} (expected restriction on low_ram=true)" -f $nlEnabled, $nlBound); FixHint = "Expected on ro.config.low_ram=true; metadata uses broadcast/OEM fallback" })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "FAIL"; Summary = ("TelemetryService alive; listener enabled={0}, bound={1}" -f $nlEnabled, $nlBound); FixHint = "adb shell cmd notification allow_listener tools.hulauncher/tools.hulauncher.service.MediaNotificationListener" })
    }

    # 4. GPS provider + fix (accepts both '.' and ru_RU ',' decimal separators)
    $gpsEnabled = ($LocationDump -match '(?i)\bgps\b[^\r\n]*enabled\s*=\s*true') -or ($LocationDump -match '(?i)Enabled\s+Location\s+Providers:[^\r\n]*\bgps\b')
    $gpsHasFix = ($LocationDump -match '(?i)Location\[gps\s+[-+]?\d+[.,]\d+\s*,\s*[-+]?\d+[.,]\d+')
    if ($LocationDumpExit -ne 0 -or (-not $gpsEnabled)) {
        $checks.Add([PSCustomObject]@{ Id = 4; Subsystem = "GPS provider + fix"; Status = "FAIL"; Summary = ("gpsEnabled={0}, hasFix={1}, exit={2}" -f $gpsEnabled, $gpsHasFix, $LocationDumpExit); FixHint = "Enable GPS in Android Location settings (adb shell settings put secure location_mode 3)" })
    } elseif ($gpsHasFix) {
        $checks.Add([PSCustomObject]@{ Id = 4; Subsystem = "GPS provider + fix"; Status = "PASS"; Summary = "gps provider enabled, last known fix present"; FixHint = "" })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 4; Subsystem = "GPS provider + fix"; Status = "WARN"; Summary = "gps provider enabled, no fix recorded yet"; FixHint = "Move head unit under clear sky / connect GPS antenna to acquire first fix" })
    }

    # 5. CAN-light Headlamp / Lamplet_state / theme_mode (object params preserve $null -> FAIL/<err>)
    $canErr = ($null -eq $Headlamp -and $null -eq $LampletState -and $null -eq $ThemeMode)
    $isValidCan = {
        param($v)
        return ($null -ne $v) -and (([string]$v).Trim() -match '^(?:0|1|2)\z')
    }
    $anyCan = (& $isValidCan $Headlamp) -or (& $isValidCan $LampletState) -or (& $isValidCan $ThemeMode)
    $dispVal = {
        param($v)
        if ($null -eq $v) { "<err>" }
        elseif ([string]::IsNullOrWhiteSpace([string]$v) -or ([string]$v).Trim() -eq "null") { "<unset>" }
        else { ([string]$v).Trim() }
    }
    $canSummary = ("Headlamp={0}, Lamplet_state={1}, theme_mode={2}" -f (& $dispVal $Headlamp), (& $dispVal $LampletState), (& $dispVal $ThemeMode))
    if ($canErr) {
        $checks.Add([PSCustomObject]@{ Id = 5; Subsystem = "CAN-light Headlamp/Lamplet_state/theme_mode"; Status = "FAIL"; Summary = $canSummary; FixHint = "Verify ADB settings service: adb shell settings get system Headlamp" })
    } elseif ($anyCan) {
        $checks.Add([PSCustomObject]@{ Id = 5; Subsystem = "CAN-light Headlamp/Lamplet_state/theme_mode"; Status = "PASS"; Summary = $canSummary; FixHint = "" })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 5; Subsystem = "CAN-light Headlamp/Lamplet_state/theme_mode"; Status = "WARN"; Summary = ("{0} (NOAA solar fallback)" -f $canSummary); FixHint = "Expected without CAN-bus illumination wire; NOAA solar dusk/dawn fallback is active" })
    }

    # 6. Embedded / external MBTiles presence, non-symlink, 0 < size <= 512 MiB, non-WAL (sidecar + SQLite header bytes 18..19), freeBytes >= extBytes + 256 MiB
    $maxExtBytes = 536870912L
    $stagingHeadroomBytes = 268435456L
    $extExists = ($MbtilesProbe -match 'EXT_EXISTS=1\b')
    $extSymlink = ($MbtilesProbe -match 'EXT_SYMLINK=1\b')
    $embExists = ($MbtilesProbe -match 'EMB_EXISTS=1\b')
    $extWal = ($MbtilesProbe -match 'EXT_WAL=1\b')
    if ((-not $extWal) -and ($MbtilesProbe -match 'EXT_HDR_HEX=([0-9A-Fa-f]{4})\b')) {
        $hdrHex = $Matches[1].ToLowerInvariant()
        if (($hdrHex.Substring(0, 2) -eq "02") -or ($hdrHex.Substring(2, 2) -eq "02")) {
            $extWal = $true
        }
    }
    [long]$extBytes = 0
    if ($MbtilesProbe -match 'EXT_BYTES=\s*(\d+)') { [void][long]::TryParse($Matches[1], [System.Globalization.NumberStyles]::None, $inv, [ref]$extBytes) }
    [long]$freeKb = -1
    if ($MbtilesProbe -match 'FREE_KB=(\d+)') {
        [void][long]::TryParse($Matches[1], [System.Globalization.NumberStyles]::None, $inv, [ref]$freeKb)
    } elseif ($MbtilesProbe -match '(?m)^DF_LINE=(.+)$') {
        $dfTokens = @($Matches[1].Trim() -split '\s+' | Where-Object { -not [string]::IsNullOrEmpty($_) })
        if ($dfTokens.Count -ge 4) {
            [void][long]::TryParse($dfTokens[3], [System.Globalization.NumberStyles]::None, $inv, [ref]$freeKb)
        }
    }
    $freeBytes = if ($freeKb -ge 0) { $freeKb * 1024L } else { -1L }
    $extBudgetBytes = if ($extExists) { $extBytes } else { 0L }
    $requiredFreeBytes = $extBudgetBytes + $stagingHeadroomBytes
    $freeMibStr = if ($freeKb -ge 0) { ($freeKb / 1024.0).ToString("F1", $inv) } else { "unknown" }
    $extMibStr = ($extBytes / 1048576.0).ToString("F1", $inv)
    $reqMibStr = ($requiredFreeBytes / 1048576.0).ToString("F1", $inv)
    $freeLow = ($freeBytes -ge 0L) -and ($freeBytes -lt $requiredFreeBytes)
    $extInvalidSize = $extExists -and (($extBytes -le 0L) -or ($extBytes -gt $maxExtBytes))
    if ($MbtilesProbeExit -ne 0 -or $extSymlink -or $extInvalidSize -or ($extExists -and $extWal) -or ((-not $extExists) -and (-not $embExists))) {
        $fix6 = if ($extSymlink) {
            "Replace symlink with a regular .mbtiles file under /sdcard/Maps/siberia_auto.mbtiles"
        } elseif ($extWal) {
            "Convert MBTiles to rollback journal mode: sqlite3 siberia_auto.mbtiles 'PRAGMA journal_mode=DELETE;' and remove -wal/-shm sidecars"
        } elseif ($extInvalidSize) {
            "Re-push a non-empty <= 512 MiB siberia_auto.mbtiles file to /sdcard/Maps/"
        } else {
            "Re-install APK with embedded siberia_base.mbtiles or push /sdcard/Maps/siberia_auto.mbtiles"
        }
        $checks.Add([PSCustomObject]@{ Id = 6; Subsystem = "Embedded/external MBTiles"; Status = "FAIL"; Summary = ("embedded={0}, external={1} ({2} MiB, wal={3}, symlink={4}), free={5} MiB (need {6} MiB)" -f $embExists, $extExists, $extMibStr, $extWal, $extSymlink, $freeMibStr, $reqMibStr); FixHint = $fix6 })
    } elseif ($freeLow -or (-not $extExists)) {
        $fix6w = if ($freeLow) {
            "Free up internal /data storage so at least ${reqMibStr} MiB (extBytes + 256 MiB) is available"
        } else {
            "Optional: push detailed regional /sdcard/Maps/siberia_auto.mbtiles (embedded base map active)"
        }
        $checks.Add([PSCustomObject]@{ Id = 6; Subsystem = "Embedded/external MBTiles"; Status = "WARN"; Summary = ("embedded={0}, external={1} ({2} MiB, wal={3}), free={4} MiB (need {5} MiB)" -f $embExists, $extExists, $extMibStr, $extWal, $freeMibStr, $reqMibStr); FixHint = $fix6w })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 6; Subsystem = "Embedded/external MBTiles"; Status = "PASS"; Summary = ("embedded={0}, external={1} ({2} MiB <= 512 MiB, non-WAL), free={3} MiB" -f $embExists, $extExists, $extMibStr, $freeMibStr); FixHint = "" })
    }

    # 7. BT adapter + bonded OBD-name matches + bt_pair_ssp_auto hijack guard
    $btInfo = Select-BluetoothBondedObdDevice -Lines $BluetoothLines
    $sspVal = if ($null -eq $BtPairSspAuto) { "" } else { ([string]$BtPairSspAuto).Trim() }
    $sspHijackRisk = ($sspVal -ceq "1")
    if ($BluetoothExit -ne 0 -or (-not $btInfo.Enabled)) {
        $checks.Add([PSCustomObject]@{ Id = 7; Subsystem = "BT adapter + bonded OBD"; Status = "FAIL"; Summary = ("enabled={0}, obdMatches={1}, filteredOther={2}" -f $btInfo.Enabled, $btInfo.ObdDevices.Count, $btInfo.FilteredOtherCount); FixHint = "Enable Bluetooth on YT5760B and pair BLE ELM327 adapter (e.g., Vgate iCar Pro BLE)" })
    } elseif ($sspHijackRisk) {
        $checks.Add([PSCustomObject]@{ Id = 7; Subsystem = "BT adapter + bonded OBD"; Status = "WARN"; Summary = ("enabled=true, obdMatches={0}, bt_pair_ssp_auto=1 (OEM auto-pair hijack risk)" -f $btInfo.ObdDevices.Count); FixHint = "adb shell settings put system bt_pair_ssp_auto 0" })
    } elseif ($btInfo.ObdDevices.Count -gt 0) {
        $checks.Add([PSCustomObject]@{ Id = 7; Subsystem = "BT adapter + bonded OBD"; Status = "PASS"; Summary = ("enabled=true, obd=[{0}], filteredOther={1}" -f ($btInfo.ObdDevices -join "; "), $btInfo.FilteredOtherCount); FixHint = "" })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 7; Subsystem = "BT adapter + bonded OBD"; Status = "WARN"; Summary = ("enabled=true, obdMatches=0, filteredOther={0}" -f $btInfo.FilteredOtherCount); FixHint = "Pair BLE ELM327 adapter in Bluetooth settings (supported: Vgate/iCar/V-LINK/OBDII/ELM327/Konnwei)" })
    }

    return $checks.ToArray()
}

function Get-DeviceLogcatSinceTimestamp {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [int]$OffsetSeconds = 0
    )
    $inv = [System.Globalization.CultureInfo]::InvariantCulture
    try {
        $dateRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "date '+%Y-%m-%d %H:%M:%S'" -TimeoutSec 10 -AllowNonZero
        if ($null -ne $dateRes -and $dateRes.ExitCode -eq 0 -and (-not [string]::IsNullOrWhiteSpace($dateRes.StdOut))) {
            $rawDate = $dateRes.StdOut.Trim()
            [DateTime]$devDt = [DateTime]::MinValue
            if ([DateTime]::TryParseExact($rawDate, "yyyy-MM-dd HH:mm:ss", $inv, [System.Globalization.DateTimeStyles]::None, [ref]$devDt)) {
                return $devDt.AddSeconds(-$OffsetSeconds).ToString("MM-dd HH:mm:ss.000", $inv)
            }
        }
    } catch {
        Write-Verbose ("Device clock query failed, falling back to host clock: {0}" -f $_.Exception.Message)
    }
    return (Get-Date).AddSeconds(-$OffsetSeconds).ToString("MM-dd HH:mm:ss.000", $inv)
}

function Format-DoctorReport {
    param(
        [Parameter(Mandatory = $true)][object[]]$Checks,
        [Parameter(Mandatory = $true)][string]$Serial,
        [switch]$Redacted
    )
    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add("=== DRIVEDECK OS DOCTOR 7-SUBSYSTEM HEALTHCHECK ===")
    $lines.Add(("Device   : {0}" -f $Serial))
    $lines.Add(("Redacted : {0}" -f ([bool]$Redacted)))
    $lines.Add("")
    $passC = 0; $warnC = 0; $failC = 0
    foreach ($c in $Checks) {
        if ($c.Status -eq "PASS") { $passC++ } elseif ($c.Status -eq "WARN") { $warnC++ } else { $failC++ }
        $lines.Add(("[{0}] {1}. {2} -- {3}" -f $c.Status, $c.Id, $c.Subsystem, $c.Summary))
        $hasFix = ($null -ne $c.PSObject.Properties['FixHint']) -and (-not [string]::IsNullOrWhiteSpace([string]$c.FixHint))
        if ($hasFix) {
            $lines.Add(("       Fix: {0}" -f $c.FixHint))
        }
    }
    $lines.Add("")
    $lines.Add(("Totals: PASS={0}, WARN={1}, FAIL={2}" -f $passC, $warnC, $failC))
    if ($Redacted) {
        $lines.Add("Notice: -Redact active; GPS/MAC/IP/SSID/Email/Phone/Token/Serial/Media PII sanitized; raw logcat-full.txt and screencap.png omitted.")
    }
    return (($lines -join "`n") + "`n")
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$validatedSerial = Assert-ValidBenchCliSerial -Serial $Serial -ExplicitlyBound:$PSBoundParameters.ContainsKey("Serial")
$resolvedLogSeconds = Resolve-DiagLogDuration -Value $LogSeconds
$effectiveDoctor = [bool]$Doctor -or [bool]$DoctorOnly
if ([string]::IsNullOrWhiteSpace($Tag) -or ($Tag -match '[\x00-\x1F\x7F\\/]') -or ($Tag -match '(?:^|\.)\.\.')) {
    throw ("Invalid -Tag '{0}': path traversal, slashes, or control characters are not allowed." -f $Tag)
}
$targetDesc = if ([string]::IsNullOrWhiteSpace($validatedSerial)) { "YT5760B USB ADB device" } else { $validatedSerial }
$diagAction = "Collect YT5760B diagnostic bundle (Tag={0}, ColdStartBench={1}, RadioProbe={2}, Doctor={3}, DoctorOnly={4}, Json={5}, Redact={6}, LogSeconds={7})" -f $Tag, [bool]$ColdStartBench, [bool]$RadioProbe, $effectiveDoctor, [bool]$DoctorOnly, [bool]$Json, [bool]$Redact, $resolvedLogSeconds
if (-not $PSCmdlet.ShouldProcess($targetDesc, $diagAction)) {
    return
}

$paths = Get-BenchPathSet -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $validatedSerial

$safeTag = Format-SafeDiagTag -Tag $Tag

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

$saveDiagText = {
    param([string]$Path, [string]$Content)
    $final = if ($Redact) { Protect-DiagTextPii -Text $Content -Serial $deviceSerial } else { $Content }
    Save-Utf8File -Path $Path -Content $final
}

Write-Host "[DIAG] ADB    : $adb" -ForegroundColor Cyan
Write-Host "[DIAG] Device : $deviceSerial" -ForegroundColor Cyan

# Verify YT5760B device identity BEFORE creating any log directory (avoids orphaned dirs on HARD SAFETY BLOCK)
$banner = Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial

$ts = Get-BenchTimestamp
$logDir = New-UniqueBenchDirectory -ParentDir $paths.LogsRoot -BaseName ("{0}-{1}" -f $ts, $safeTag)
Write-Host "[DIAG] Output : $logDir" -ForegroundColor Cyan
& $saveDiagText (Join-Path $logDir "device-identity.txt") (Format-DiagDeviceIdentityText -Banner $banner)

if ($Redact) {
    $notice = @(
        "=== REDACTION NOTICE (-Redact enabled) ===",
        "The following raw artifacts were intentionally omitted to avoid leaking PII:",
        "  - screencap.png (may contain map home location, media titles, or notifications)",
        "  - logcat-full.txt (unfiltered system/app logs)",
        "All saved text dumps were sanitized via Protect-DiagTextPii (ADB serial, GPS lat/lon, MAC/BSSID, IPv4/IPv6, media titles)."
    ) -join "`n"
    Save-Utf8File -Path (Join-Path $logDir "redaction-notice.txt") -Content ($notice + "`n")
    Write-Host "[DIAG] -Redact enabled: omitting screencap.png & logcat-full.txt; sanitizing text dumps." -ForegroundColor Yellow
}

$memLauncherRes = [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
$filteredLogLines = @()

if (-not $DoctorOnly) {
    # 1. Binary-safe screenshot (omitted when -Redact is passed)
    if (-not $Redact) {
        $shotRes = Save-BinarySafeScreenshot -AdbPath $adb -Serial $deviceSerial -DestinationPath (Join-Path $logDir "screencap.png")
        if ($shotRes.Success) {
            Write-Host ("[DIAG] screencap.png saved ({0} bytes)" -f $shotRes.SizeBytes) -ForegroundColor Green
        } else {
            Write-Warning ("[DIAG] screencap.png warning: {0}" -f $shotRes.Error)
        }
    }

    # 2. Non-fatal UI hierarchy dump (SEC-019: redact in memory BEFORE writing final files under -Redact)
    $uiXmlPath = Join-Path $logDir "window_dump.xml"
    $uiTopPath = Join-Path $logDir "activity-top.txt"
    $uiTransformXml = if ($Redact) { { param($x) Protect-DiagXmlPii -XmlText $x -Serial $deviceSerial } } else { $null }
    $uiTransformTxt = if ($Redact) { { param($t) Protect-DiagTextPii -Text $t -Serial $deviceSerial } } else { $null }
    $uiRes = Save-UiDumpNonFatal -AdbPath $adb -Serial $deviceSerial `
        -XmlDestinationPath $uiXmlPath `
        -ActivityTopFallbackPath $uiTopPath `
        -TransformXml $uiTransformXml `
        -TransformText $uiTransformTxt
    if ($uiRes.XmlCaptured) {
        Write-Host "[DIAG] window_dump.xml + activity-top.txt saved." -ForegroundColor Green
    } else {
        Write-Warning ("[DIAG] window_dump.xml non-fatal warning (fallback activity-top.txt saved): {0}" -f $uiRes.Warning)
    }

    # 3. Launcher meminfo + system meminfo dump (plain dumpsys meminfo avoids slow global -s per-process IPC on Pie)
    $memLauncherRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys meminfo tools.hulauncher" -TimeoutSec 45 -AllowNonZero
    & $saveDiagText (Join-Path $logDir "meminfo-launcher.txt") (& $formatDiagOutput $memLauncherRes "dumpsys meminfo tools.hulauncher")

    $memFullRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys meminfo" -TimeoutSec 60 -AllowNonZero
    & $saveDiagText (Join-Path $logDir "meminfo-summary.txt") (& $formatDiagOutput $memFullRes "dumpsys meminfo")
    Write-Host "[DIAG] meminfo-launcher.txt + meminfo-summary.txt saved." -ForegroundColor Green

    # 4. GFX framestats
    $gfxRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys gfxinfo tools.hulauncher framestats" -TimeoutSec 45 -AllowNonZero
    & $saveDiagText (Join-Path $logDir "gfxinfo.txt") (& $formatDiagOutput $gfxRes "dumpsys gfxinfo tools.hulauncher framestats")
    Write-Host "[DIAG] gfxinfo.txt saved." -ForegroundColor Green
}

# 4b. FEAT-004: Capture TelemetryService.dump() (works under persist.log.tag=FATAL in both full diag and -DoctorOnly)
$telemDumpRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys activity service tools.hulauncher/.service.TelemetryService" -TimeoutSec 25 -AllowNonZero
& $saveDiagText (Join-Path $logDir "telemetry-service-dump.txt") (& $formatDiagOutput $telemDumpRes "dumpsys activity service tools.hulauncher/.service.TelemetryService")
Write-Host "[DIAG] telemetry-service-dump.txt saved." -ForegroundColor Green

# 5. Hardware & ROM state snapshot (PERF-004: batched 15 settings -> 1 ADB shell call)
$hwValues = @{}
$hwLines = New-Object System.Collections.Generic.List[string]
$hwLines.Add("=== YT5760B HARDWARE & ROM SETTINGS ===")
$hwBatchSpecs = @($DiagHardwareSettings | ForEach-Object { [PSCustomObject]@{ Namespace = $_.Ns; Key = $_.Key } })
$hwBatchMap = Get-AndroidSettingsBatch -AdbPath $adb -Serial $deviceSerial -Specs $hwBatchSpecs
foreach ($item in $DiagHardwareSettings) {
    $hwKey = "{0}/{1}" -f $item.Ns, $item.Key
    $val = if ($hwBatchMap.ContainsKey($hwKey)) { $hwBatchMap[$hwKey] } else { $null }
    $hwValues[$hwKey] = $val
    $hwLines.Add(("{0} = {1}" -f $hwKey, $(if ($null -eq $val) { "<error>" } else { $val })))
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
& $saveDiagText (Join-Path $logDir "hardware-state.txt") (($hwLines -join "`n") + "`n")
Write-Host "[DIAG] hardware-state.txt saved." -ForegroundColor Green

# 6. Filtered logcat snapshot (BUG-144 / FEAT-004: NEVER clear logcat with -c under -Doctor / -DoctorOnly!)
if (-not $DoctorOnly) {
    $logFilterRegex = 'tools\.hulauncher|ools\.hulauncher|tools\.hulaunche|RadioService|Tuner|Avrcp|BtMusic|BluetoothMediaBrowser|Canbus|XyautoService|AndroidRuntime|FATAL|ANR in|SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS|Fatal signal'
    if ($effectiveDoctor) {
        $sinceTs = Get-DeviceLogcatSinceTimestamp -AdbPath $adb -Serial $deviceSerial -OffsetSeconds $resolvedLogSeconds
        Write-Host ("[DIAG] -Doctor read-only logcat capture (0 logcat -c mutations; window since {0}) ..." -f $sinceTs) -ForegroundColor Cyan
        $logcatRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-d", "-T", $sinceTs, "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime") -TimeoutSec 60 -AllowNonZero
    } else {
        [void](Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-b", "crash", "-b", "main", "-b", "system", "-c") -TimeoutSec 20 -AllowNonZero)
        Write-Host ("[DIAG] Cleared stale logcat; observing live window for {0}s ..." -f $resolvedLogSeconds) -ForegroundColor Cyan
        Start-Sleep -Seconds $resolvedLogSeconds
        $logcatRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-d", "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime") -TimeoutSec 60 -AllowNonZero
    }
    if (-not $Redact) {
        Save-Utf8File -Path (Join-Path $logDir "logcat-full.txt") -Content (& $formatDiagOutput $logcatRes "adb logcat -d")
    }
    $filteredLogLines = @($logcatRes.Lines | Where-Object { $_ -match $logFilterRegex })
    if ($logcatRes.ExitCode -eq 0 -and [string]::IsNullOrWhiteSpace($logcatRes.StdErr)) {
        & $saveDiagText (Join-Path $logDir "logcat-filtered.txt") (($filteredLogLines -join "`n") + "`n")
        Write-Host ("[DIAG] logcat-filtered.txt saved ({0} matching lines out of {1} total)." -f $filteredLogLines.Count, $logcatRes.Lines.Count) -ForegroundColor Green
        if ($filteredLogLines.Count -eq 0 -and $persistLogTag -eq "FATAL") {
            Write-Host "[DIAG] Note: persist.log.tag=FATAL suppresses non-fatal Java/native logs on this ROM (expected)." -ForegroundColor DarkGray
        }
    } else {
        $diagErrText = (& $formatDiagOutput $logcatRes "adb logcat -d").TrimEnd() + "`n"
        & $saveDiagText (Join-Path $logDir "logcat-filtered.txt") $diagErrText
        Write-Warning ("[DIAG] adb logcat -d failed (exit {0}); STDERR diagnostic written to logcat-filtered.txt." -f $logcatRes.ExitCode)
    }
}

# 7. Optional Cold-Start Benchmark (3x am start -W -S + LaunchState verify; skips redundant force-stop respawn loop when active HOME)
if ($ColdStartBench -and (-not $DoctorOnly)) {
    Write-Host ""
    Write-Host "[BENCH] Running 3x cold-start benchmark for tools.hulauncher/.MainActivity ..." -ForegroundColor Cyan
    $homeRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME" -TimeoutSec 20 -AllowNonZero
    if (-not (Test-AdbShellMutationSucceeded -Result $homeRes)) {
        Write-Warning ("[BENCH] Failed to query HOME resolver (exit={0}): {1}" -f $homeRes.ExitCode, $homeRes.Combined.Trim())
    }
    $lastHomeLine = ($homeRes.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Last 1)
    $isActiveHome = ($homeRes.ExitCode -eq 0) -and ($null -ne $lastHomeLine) -and ($lastHomeLine.Trim() -match '^tools\.hulauncher/')
    $benchLines = New-Object System.Collections.Generic.List[string]
    $benchLines.Add(("=== COLD-START BENCHMARK (3x am start -W -S + LaunchState; activeHome={0}) ===" -f $isActiveHome))
    $totalTimes = New-Object System.Collections.Generic.List[int]
    $waitTimes = New-Object System.Collections.Generic.List[int]

    for ($run = 1; $run -le 3; $run++) {
        $runRes = Invoke-ColdStartBenchRun -AdbPath $adb -Serial $deviceSerial -ActiveHome:$isActiveHome
        $coldVerified = [bool]$runRes.ColdVerified
        $launchOk = [bool]$runRes.LaunchSucceeded
        $tTotal = $runRes.TotalTimeMs
        $tWait = $runRes.WaitTimeMs
        $launchStateDisp = if ([string]::IsNullOrEmpty($runRes.LaunchState)) { "UNKNOWN" } else { $runRes.LaunchState }
        if (-not $launchOk) {
            Write-Warning ("  [BENCH] Run {0}: launch FAILED (LaunchSucceeded=False, exit={1}, stderr='{2}')" -f $run, $runRes.ExitCode, ([string]$runRes.StdErr).Trim())
        } elseif (-not $coldVerified) {
            Write-Warning ("  [BENCH] Run {0}: ColdVerified=False (LaunchState={1}, preAlive={2}, preCheckVia={3}, PIDs={4}); excluded from cold-start summary stats." -f $run, $launchStateDisp, $runRes.PreAlive, $runRes.PreCheckVia, ($runRes.PrePids -join ","))
        } else {
            if ($null -ne $tTotal) { $totalTimes.Add($tTotal) }
            if ($null -ne $tWait)  { $waitTimes.Add($tWait) }
        }
        $row = ("Run {0}: LaunchSucceeded={1}, ColdVerified={2}, LaunchState={3}, TotalTime={4} ms, WaitTime={5} ms" -f `
            $run, $launchOk, $coldVerified, $launchStateDisp, $(if ($null -ne $tTotal) { $tTotal } else { "N/A" }), $(if ($null -ne $tWait) { $tWait } else { "N/A" }))
        $benchLines.Add($row)
        if (-not $launchOk) {
            $benchLines.Add(("ERROR: launch FAILED (LaunchSucceeded=False, exit={0}, stderr={1})" -f $runRes.ExitCode, ([string]$runRes.StdErr).Trim()))
        } elseif (-not $coldVerified) {
            $benchLines.Add(("WARNING: non-cold start (LaunchState={0}, preAlive={1}, preCheckVia={2}, PIDs={3})" -f $launchStateDisp, $runRes.PreAlive, $runRes.PreCheckVia, ($runRes.PrePids -join ",")))
        }
        $benchLines.Add($runRes.StdOut.TrimEnd())
        $benchLines.Add("")
        Write-Host ("  {0}" -f $row) -ForegroundColor $(if ($launchOk -and $coldVerified) { "Green" } else { "Yellow" })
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
    & $saveDiagText (Join-Path $logDir "cold-start-bench.txt") (($benchLines -join "`n") + "`n")
}

# 8. Optional GalaRadio Headless Probe (FGS-first start-foreground-service -> startservice fallback + clean teardown)
if ($RadioProbe -and (-not $DoctorOnly)) {
    Write-Host ""
    Write-Host "[RADIO] Running GalaRadio headless probe (FGS-first -> startservice fallback: isplay=1 + method_setFreq=102300) ..." -ForegroundColor Cyan
    $radioLines = New-Object System.Collections.Generic.List[string]
    $radioLines.Add("=== GALARADIO HEADLESS PROBE ===")

    $radioSinceTs = ""
    if ($effectiveDoctor) {
        $radioSinceTs = Get-DeviceLogcatSinceTimestamp -AdbPath $adb -Serial $deviceSerial -OffsetSeconds 0
        Write-Host ("[RADIO] -Doctor active: skipping logcat -c; capturing radio probe logs since {0}." -f $radioSinceTs) -ForegroundColor Cyan
    } else {
        [void](Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-b", "crash", "-b", "main", "-b", "system", "-c") -TimeoutSec 20 -AllowNonZero)
    }

    $probeStarted = $false
    $radioPidVal = ""
    $radioProcVia = ""
    $radioSvcFiltered = @()
    $radioAudioFiltered = @()
    $radioLogFiltered = @()

    try {
        $probeStarted = $true
        $resPlay = Invoke-GalaRadioServiceCmd -AdbPath $adb -Serial $deviceSerial -StepLabel "Command 1" `
            -ServiceArgs "-n com.acloud.stub.extradio/com.radio.service.RadioService -a xy.android.radio.isplay --ei isplay 1" -LogLines $radioLines
        if (-not (Test-AdbShellMutationSucceeded -Result $resPlay)) {
            Write-Warning ("  [Step 1 WARN] isplay=1 failed (exit={0}): {1}" -f $resPlay.ExitCode, ($resPlay.Combined -replace "`n", " ").Trim())
        }
        Write-Host ("  [Step 1] isplay=1 exit={0}: {1}" -f $resPlay.ExitCode, ($resPlay.Combined -replace "`n", " ").Trim()) -ForegroundColor Gray

        Start-Sleep -Seconds 2

        $resFreq = Invoke-GalaRadioServiceCmd -AdbPath $adb -Serial $deviceSerial -StepLabel "Command 2" `
            -ServiceArgs "-n com.acloud.stub.extradio/com.radio.service.RadioService -a com.android.xygala.ACTION_CONTROL_RADIO --es method method_setFreq --ei param_freq 102300" -LogLines $radioLines
        if (-not (Test-AdbShellMutationSucceeded -Result $resFreq)) {
            Write-Warning ("  [Step 2 WARN] method_setFreq=102300 failed (exit={0}): {1}" -f $resFreq.ExitCode, ($resFreq.Combined -replace "`n", " ").Trim())
        }
        Write-Host ("  [Step 2] method_setFreq=102300 exit={0}: {1}" -f $resFreq.ExitCode, ($resFreq.Combined -replace "`n", " ").Trim()) -ForegroundColor Gray

        Write-Host ("[RADIO] Capturing RadioService/Tuner/ActivityManager logs & live state for {0}s ..." -f $resolvedLogSeconds) -ForegroundColor Cyan
        Start-Sleep -Seconds $resolvedLogSeconds

        $radioProc = Test-DeviceProcessAlive -AdbPath $adb -Serial $deviceSerial -ProcessName "com.acloud.stub.extradio"
        $radioProcVia = [string]$radioProc.Via
        $radioPidVal = if ($radioProcVia -ceq "ps-failed") { "<ps-failed (unknown)>" } elseif ($radioProc.Alive -and $radioProc.Pids.Count -gt 0) { ($radioProc.Pids -join " ") } else { "" }
        if ($radioProcVia -ceq "ps-failed") {
            Write-Warning "[RADIO] Process liveness check returned Via='ps-failed'; state of com.acloud.stub.extradio is indeterminate."
        }
        $radioSvcRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys activity services com.acloud.stub.extradio" -TimeoutSec 20 -AllowNonZero
        if ($radioSvcRes.ExitCode -ne 0 -or (-not [string]::IsNullOrWhiteSpace($radioSvcRes.StdErr))) {
            Write-Warning ("[RADIO] dumpsys activity services failed (exit={0}): {1}" -f $radioSvcRes.ExitCode, $radioSvcRes.Combined.Trim())
        }
        $radioSvcFiltered = @($radioSvcRes.Lines | Where-Object { $_ -match 'ServiceRecord|isForeground|foregroundId|createdFromFg|createTime|startingBgTimeout|app=' })
        $radioAudioRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys audio" -TimeoutSec 20 -AllowNonZero
        if ($radioAudioRes.ExitCode -ne 0 -or (-not [string]::IsNullOrWhiteSpace($radioAudioRes.StdErr))) {
            Write-Warning ("[RADIO] dumpsys audio failed (exit={0}): {1}" -f $radioAudioRes.ExitCode, $radioAudioRes.Combined.Trim())
        }
        $radioAudioFiltered = @($radioAudioRes.Lines | Where-Object { $_ -match 'Audio Focus stack|com\.acloud\.stub\.extradio' })

        $radioLines.Add("")
        $radioLines.Add("=== LIVE VERIFICATION AFTER ${resolvedLogSeconds}s (reliable even when persist.log.tag=FATAL) ===")
        $radioLines.Add("pidof com.acloud.stub.extradio = $(if ($radioPidVal) { $radioPidVal } else { '<not running>' }) (via $radioProcVia)")
        $radioLines.Add("--- dumpsys activity services com.acloud.stub.extradio ---")
        foreach ($ln in $radioSvcFiltered) { $radioLines.Add($ln) }
        $radioLines.Add("--- dumpsys audio (focus & extradio) ---")
        foreach ($ln in $radioAudioFiltered) { $radioLines.Add($ln) }

        $radioLogArgs = if (-not [string]::IsNullOrEmpty($radioSinceTs)) {
            @("logcat", "-d", "-T", $radioSinceTs, "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime")
        } else {
            @("logcat", "-d", "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime")
        }
        $radioLogRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments $radioLogArgs -TimeoutSec 45 -AllowNonZero
        $radioLogFiltered = @($radioLogRes.Lines | Where-Object { $_ -match 'RadioService|Tuner|extradio|GalaRadio|tools\.hulauncher|ools\.hulauncher|tools\.hulaunche|ActivityManager|AndroidRuntime|FATAL|ANR in|SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS|Fatal signal' })
        $radioLogContent = if ($radioLogRes.ExitCode -eq 0 -and [string]::IsNullOrWhiteSpace($radioLogRes.StdErr)) {
            ($radioLogFiltered -join "`n") + "`n"
        } else {
            Write-Warning ("[RADIO] radio probe logcat -d failed (exit={0})" -f $radioLogRes.ExitCode)
            (& $formatDiagOutput $radioLogRes "adb logcat -d (radio probe)").TrimEnd() + "`n"
        }
        & $saveDiagText (Join-Path $logDir "radio-probe-logcat.txt") $radioLogContent
    }
    finally {
        if ($probeStarted) {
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
                $teardownPsFailed = ($radioAfterTeardown.Via -ceq "ps-failed")
                $afterPidVal = if ($teardownPsFailed) {
                    "<ps-failed (unknown)>"
                } elseif ($radioAfterTeardown.Alive -and $radioAfterTeardown.Pids.Count -gt 0) {
                    ($radioAfterTeardown.Pids -join " ")
                } else {
                    "<stopped>"
                }
                $radioLines.Add("Post-teardown pidof com.acloud.stub.extradio = $afterPidVal (via $($radioAfterTeardown.Via))")
                if ($teardownPsFailed) {
                    Write-Warning "[RADIO] Post-teardown process check failed (Via='ps-failed'); cannot confirm com.acloud.stub.extradio stopped."
                }
                $tdColor = if ($teardownPsFailed -or $radioAfterTeardown.Alive) { "Yellow" } else { "Green" }
                Write-Host ("[RADIO] Clean teardown sent (KillAppSync + xy.fmradio.quit); post-teardown PID={0}" -f $afterPidVal) -ForegroundColor $tdColor
            } catch {
                $radioLines.Add("Post-teardown check exception: $($_.Exception.Message)")
                Write-Warning ("[RADIO] Post-teardown check failed: {0}" -f $_.Exception.Message)
            }
            try {
                & $saveDiagText (Join-Path $logDir "radio-probe.txt") (($radioLines -join "`n") + "`n")
            } catch {
                Write-Warning ("[RADIO] Failed to save radio-probe.txt: {0}" -f $_.Exception.Message)
            }
        }
    }

    $hasFg = ($radioSvcFiltered -join "`n") -match 'isForeground=true'
    $hasGain = ($radioAudioFiltered -join "`n") -match 'pack:\s*com\.acloud\.stub\.extradio.*gain:\s*GAIN\b'
    $radioSummaryColor = if ($hasFg -and $hasGain) { "Green" } elseif ($hasFg -or $hasGain) { "Yellow" } else { "Red" }
    Write-Host ("[RADIO] Live check after {0}s: PID={1}, isForeground={2}, AudioFocusGAIN={3}, logcat={4} lines." -f $resolvedLogSeconds, $(if ($radioPidVal) { $radioPidVal } else { "NONE" }), $hasFg, $hasGain, $radioLogFiltered.Count) -ForegroundColor $radioSummaryColor
}

# 9. Optional 7-Subsystem Doctor Healthcheck Matrix (-Doctor / -DoctorOnly)
$doctorExitCode = 0
if ($effectiveDoctor) {
    Write-Host ""
    Write-Host "[DOCTOR] Running 7-subsystem healthcheck matrix ..." -ForegroundColor Cyan
    $docPkgRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys package tools.hulauncher" -TimeoutSec 45 -AllowNonZero
    $docWsRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "cmd appops get tools.hulauncher WRITE_SETTINGS" -TimeoutSec 20 -AllowNonZero
    $docNotifRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys notification" -TimeoutSec 45 -AllowNonZero
    $docSvcRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys activity services tools.hulauncher" -TimeoutSec 30 -AllowNonZero
    $docHomeRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME" -TimeoutSec 20 -AllowNonZero
    $docDexoptRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys package dexopt" -TimeoutSec 30 -AllowNonZero
    # Pure POSIX/Toybox shell probe (no external text-processing applets): checks [ -L ] symlink first WITHOUT following (no wc/dd on symlinks), strips wc -c whitespace, SQLite header bytes 18..19 WAL, df -k /data via read
    $mbtilesCmd = "EXT=''; SYM=0; for p in /sdcard/Maps/siberia_auto.mbtiles /sdcard/hulauncher/siberia_auto.mbtiles; do if [ -L ""`$p"" ]; then EXT=""`$p""; SYM=1; break; fi; if [ -f ""`$p"" ]; then EXT=""`$p""; break; fi; done; if [ ""`$SYM"" = ""1"" ]; then echo -n ""EXT_EXISTS=1 EXT_SYMLINK=1 EXT_BYTES=0 EXT_WAL=0 EXT_HDR_HEX=0000 ""; elif [ -n ""`$EXT"" ]; then SZ=`$(wc -c < ""`$EXT"" 2>/dev/null | tr -d ' \t\r\n'); WAL=0; if [ -f ""`${EXT}-wal"" ] || [ -f ""`${EXT}-shm"" ]; then WAL=1; fi; HDR=`$(dd if=""`$EXT"" bs=1 skip=18 count=2 2>/dev/null | od -An -tx1 2>/dev/null | tr -d ' \t\r\n'); echo -n ""EXT_EXISTS=1 EXT_SYMLINK=0 EXT_BYTES=`${SZ:-0} EXT_WAL=`$WAL EXT_HDR_HEX=`${HDR:-0000} ""; else echo -n ""EXT_EXISTS=0 EXT_SYMLINK=0 EXT_BYTES=0 EXT_WAL=0 EXT_HDR_HEX=0000 ""; fi; FK=''; df -k /data 2>/dev/null | { read _hdr; while read _fs _tot _used _avail _rest; do if [ -n ""`$_avail"" ]; then FK=""`$_avail""; fi; done; echo -n ""FREE_KB=`${FK:-0} ""; }; if pm path tools.hulauncher >/dev/null 2>&1; then echo ""EMB_EXISTS=1""; else echo ""EMB_EXISTS=0""; fi"
    $docMbRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $mbtilesCmd -TimeoutSec 25 -AllowNonZero

    $effectiveExit = {
        param([object]$Res)
        if ($null -eq $Res) { return 1 }
        if ($Res.ExitCode -ne 0) { return $Res.ExitCode }
        if (-not [string]::IsNullOrWhiteSpace([string]$Res.StdErr)) { return 1 }
        return 0
    }
    $homeLastLine = if ($docHomeRes.ExitCode -eq 0 -and $null -ne $docHomeRes.Lines) {
        $l = $docHomeRes.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Last 1
        if ($null -ne $l) { $l.Trim() } else { "" }
    } else { "" }

    $doctorChecks = Invoke-DoctorCheckEvaluation `
        -Banner $banner `
        -PackageDump $docPkgRes.StdOut `
        -PackageDumpExit (& $effectiveExit $docPkgRes) `
        -WriteSettingsAppOp $docWsRes.StdOut `
        -WriteSettingsExit (& $effectiveExit $docWsRes) `
        -EnabledListeners $hwValues["secure/enabled_notification_listeners"] `
        -NotificationDump $docNotifRes.StdOut `
        -NotificationDumpExit (& $effectiveExit $docNotifRes) `
        -ServicesDump $docSvcRes.StdOut `
        -ServicesDumpExit (& $effectiveExit $docSvcRes) `
        -LocationDump $locationRes.StdOut `
        -LocationDumpExit (& $effectiveExit $locationRes) `
        -Headlamp $hwValues["system/Headlamp"] `
        -LampletState $hwValues["system/Lamplet_state"] `
        -ThemeMode $hwValues["secure/theme_mode"] `
        -MbtilesProbe $docMbRes.StdOut `
        -MbtilesProbeExit (& $effectiveExit $docMbRes) `
        -BluetoothLines $btMgrRes.Lines `
        -BluetoothExit (& $effectiveExit $btMgrRes) `
        -BtPairSspAuto $hwValues["system/bt_pair_ssp_auto"] `
        -BootXyapkStart $hwValues["system/boot_xyapkstart"] `
        -HomeResolver $homeLastLine `
        -DexoptDump $docDexoptRes.StdOut

    $reportText = Format-DoctorReport -Checks $doctorChecks -Serial $deviceSerial -Redacted:$Redact
    & $saveDiagText (Join-Path $logDir "doctor-report.txt") $reportText

    $passCnt = @($doctorChecks | Where-Object { $_.Status -eq "PASS" }).Count
    $warnCnt = @($doctorChecks | Where-Object { $_.Status -eq "WARN" }).Count
    $failCnt = @($doctorChecks | Where-Object { $_.Status -eq "FAIL" }).Count
    if ($Json) {
        $redactField = {
            param([string]$Val)
            if ($Redact) { return (Protect-DiagTextPii -Text $Val -Serial $deviceSerial) }
            return $Val
        }
        $jsonObj = [PSCustomObject]@{
            schemaVersion = 1
            device        = if ($Redact) { "[REDACTED_SERIAL]" } else { $deviceSerial }
            redacted      = [bool]$Redact
            doctorOnly    = [bool]$DoctorOnly
            totals        = [PSCustomObject]@{ pass = $passCnt; warn = $warnCnt; fail = $failCnt }
            checks        = @($doctorChecks | ForEach-Object {
                [PSCustomObject]@{
                    id        = $_.Id
                    subsystem = (& $redactField ([string]$_.Subsystem))
                    status    = [string]$_.Status
                    summary   = (& $redactField ([string]$_.Summary))
                    fixHint   = (& $redactField ([string]$_.FixHint))
                }
            })
        }
        $jsonRaw = ($jsonObj | ConvertTo-Json -Depth 6) + "`n"
        Save-Utf8File -Path (Join-Path $logDir "doctor-report.json") -Content $jsonRaw
    }

    foreach ($dc in $doctorChecks) {
        $col = if ($dc.Status -eq "PASS") { "Green" } elseif ($dc.Status -eq "WARN") { "Yellow" } else { "Red" }
        Write-Host ("  [{0}] {1}. {2} -- {3}" -f $dc.Status, $dc.Id, $dc.Subsystem, $dc.Summary) -ForegroundColor $col
        if (-not [string]::IsNullOrWhiteSpace([string]$dc.FixHint)) {
            Write-Host ("        Fix: {0}" -f $dc.FixHint) -ForegroundColor DarkYellow
        }
    }
    Write-Host "[DOCTOR] doctor-report.txt saved." -ForegroundColor Green
    if ($failCnt -gt 0) {
        $doctorExitCode = 2
    }
}

# Print quick launcher PSS line if available
$totalPssLine = ($memLauncherRes.Lines | Where-Object { $_ -match '^\s*TOTAL:?\s+\d+' } | Select-Object -First 1)
Write-Host ""
Write-Host "================================================================" -ForegroundColor $(if ($doctorExitCode -eq 0) { "Green" } else { "Red" })
Write-Host "  DIAGNOSTIC BUNDLE SAVED: $logDir" -ForegroundColor $(if ($doctorExitCode -eq 0) { "Green" } else { "Red" })
if ($totalPssLine) {
    Write-Host ("  Launcher meminfo : {0}" -f $totalPssLine.Trim()) -ForegroundColor Green
}
if (-not $DoctorOnly) {
    Write-Host ("  Filtered logcat  : {0} lines" -f $filteredLogLines.Count) -ForegroundColor Green
}
Write-Host "================================================================" -ForegroundColor $(if ($doctorExitCode -eq 0) { "Green" } else { "Red" })
exit $doctorExitCode
