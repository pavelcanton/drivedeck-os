<#
.SYNOPSIS
    On-bench live diagnostic bundle collector, cold-start benchmark, and GalaRadio FM probe
    for DriveDeck OS 3.0.4 on YT5760B (Android 9 Pie core).
.PARAMETER Serial
    Optional ADB device serial or TCP endpoint to target.
.PARAMETER Tag
    Short label appended to the diagnostic output directory name (default: diag).
.PARAMETER ColdStartBench
    Run multi-iteration cold-start timing measurements for tools.hulauncher.
.PARAMETER RadioProbe
    Capture GalaRadio/XYAuto FM radio service state and broadcast probes.
.PARAMETER Doctor
    Run offline/device readiness diagnostics summary without mutating device state.
.PARAMETER Redact
    Redact PII (MAC addresses, coordinates, SSIDs, serials) from exported diagnostic logs.
.PARAMETER LogSeconds
    Duration in seconds for bounded logcat capture (1..300, default: 8).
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
    [switch]$Doctor,
    [switch]$Redact,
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
        [switch]$ActiveHome
    )
    $preAlive = $false
    $preCheckRan = $false
    $prePids = @()
    if (-not $ActiveHome) {
        [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "am force-stop tools.hulauncher" -TimeoutSec 20 -AllowNonZero)
        if ($FirstStopDelayMs -gt 0) {
            Start-Sleep -Milliseconds $FirstStopDelayMs
        }
        $preCheck = Test-DeviceProcessAlive -AdbPath $AdbPath -Serial $Serial -ProcessName "tools.hulauncher"
        $preCheckRan = $true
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
    $launchSucceeded = ($startRes.ExitCode -eq 0) -and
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
        ((-not $ActiveHome) -and $preCheckRan -and (-not $preAlive))
    }

    return [PSCustomObject]@{
        ColdVerified    = $coldVerified
        LaunchSucceeded = $launchSucceeded
        LaunchState     = $launchState
        PreAlive        = $preAlive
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
    $obdPattern = '(?i)\b(?:OBD(?:II|2|LINK)?|ELM\s*327|VGATE|ICAR(?:\s*PRO)?|VLINKER|KONNWEI|CARISTA|VEEPEAK|BAFX|VIECAR|KW90[0-9]|THINKDIAG|MUCAR|AUTEL)\b'
    $macLinePattern = '^\s*([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\s*(?:\[([^\]]+)\])?\s*(.*)$'
    foreach ($raw in $Lines) {
        if ($null -eq $raw) { continue }
        $ln = [string]$raw
        if ((-not $seenEnabled) -and ($ln -match '(?i)^\s*enabled:\s*(true|false)\b')) {
            $seenEnabled = $true
            $enabled = ($Matches[1].ToLowerInvariant() -eq "true")
        }
        if ($ln -match '(?i)^\s*Bonded\s+devices\s*:') {
            $inBonded = $true
            continue
        }
        if ($inBonded) {
            if ($ln -match '^\S' -or $ln -match '(?i)^\s*(?:ScanMode|Discoverable|ConnectionState|Profile:|mCallbacks|Bluetooth\s+Manager)\b') {
                $inBonded = $false
                continue
            }
            if ($ln -match $macLinePattern) {
                $mac = $Matches[1]
                $transport = if ($Matches[2]) { "[$($Matches[2])] " } else { "" }
                $devName = $Matches[3].Trim()
                if ($devName -match $obdPattern) {
                    $obdList.Add(("{0} {1}{2}" -f $mac, $transport, $devName).Trim())
                } else {
                    $otherCount++
                }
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

function Protect-DiagTextPii {
    param(
        [AllowEmptyString()][AllowNull()][string]$Text,
        [AllowEmptyString()][AllowNull()][string]$Serial = ""
    )
    if ([string]::IsNullOrEmpty($Text)) {
        return ""
    }
    $out = $Text
    # 1. Explicit ADB serial (before generic IPv4/IPv6 transforms so serial:port matches cleanly)
    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $trimmedSerial = $Serial.Trim()
        $out = [regex]::Replace($out, [regex]::Escape($trimmedSerial), '<REDACTED_SERIAL>')
    }
    # 2. Media metadata titles / descriptions / artists / albums
    $out = [regex]::Replace($out, '(?mi)(android\.media\.metadata\.(?:TITLE|DISPLAY_TITLE|DISPLAY_SUBTITLE|ARTIST|ALBUM|ALBUM_ARTIST|AUTHOR|WRITER|COMPOSER)\s*[:=]\s*)([^\r\n]+)', '$1<REDACTED_MEDIA>')
    $out = [regex]::Replace($out, '(?mi)(\bdescription\s*=\s*)([^\r\n]+)', '$1<REDACTED_MEDIA>')
    # 3. GPS coordinates (keyed lat/lon and decimal coordinate pairs >= 3 fractional digits)
    $out = [regex]::Replace($out, '(?i)(\b(?:lat(?:itude)?|lon(?:gitude)?|lng)\s*[:=]\s*)[-+]?\d{1,3}\.\d+', '$1<REDACTED_GPS>')
    $out = [regex]::Replace($out, '(?<![\d.])[-+]?(?:[1-8]?\d\.\d{3,}|90\.0{3,})\s*,\s*[-+]?(?:180\.0{3,}|(?:1[0-7]\d|[1-9]?\d)\.\d{3,})(?![\d.])', '<REDACTED_GPS>')
    # 4. MAC / BSSID addresses (colon or hyphen separated)
    $out = [regex]::Replace($out, '\b[0-9A-Fa-f]{2}(?:[:-][0-9A-Fa-f]{2}){5}\b', '<REDACTED_MAC>')
    # 5. IPv6 addresses (compressed and full forms, optional zone index; strict boundaries keep C++/PowerShell '::' untouched)
    $ipv6Pattern = '(?i)(?<![A-Za-z0-9_\]\):])(?:(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,7}:|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,5}(?::[0-9A-Fa-f]{1,4}){1,2}|(?:[0-9A-Fa-f]{1,4}:){1,4}(?::[0-9A-Fa-f]{1,4}){1,3}|(?:[0-9A-Fa-f]{1,4}:){1,3}(?::[0-9A-Fa-f]{1,4}){1,4}|(?:[0-9A-Fa-f]{1,4}:){1,2}(?::[0-9A-Fa-f]{1,4}){1,5}|[0-9A-Fa-f]{1,4}:(?::[0-9A-Fa-f]{1,4}){1,6}|:(?::[0-9A-Fa-f]{1,4}){1,7}|::)(?:%[A-Za-z0-9_.-]+)?(?![A-Za-z0-9_:])'
    $out = [regex]::Replace($out, $ipv6Pattern, '<REDACTED_IPV6>')
    # 6. IPv4 addresses (4 octets 0..255)
    $ipv4Pattern = '(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\d.])'
    $out = [regex]::Replace($out, $ipv4Pattern, '<REDACTED_IP>')
    return $out
}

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
    $compPat = 'tools\.hulauncher/(?:tools\.hulauncher\.|\.)service\.MediaNotificationListener'
    foreach ($raw in ($NotificationDump -split "`r?`n")) {
        $ln = $raw.Trim()
        if ($ln -notmatch ('(?i)ManagedServiceInfo\[.*ComponentInfo\{' + $compPat + '\}')) {
            continue
        }
        if ($ln -notmatch '(?i)\b(?:connection=null|not\s+bound|unbound|disabled|disallowed)\b') {
            return $true
        }
    }
    return $false
}

function Invoke-DoctorCheckEvaluation {
    param(
        [Parameter(Mandatory = $true)][object]$Banner,
        [AllowEmptyString()][string]$PackageDump = "",
        [int]$PackageDumpExit = 0,
        [AllowEmptyString()][string]$WriteSettingsAppOp = "",
        [AllowEmptyString()][AllowNull()][string]$EnabledListeners = "",
        [AllowEmptyString()][string]$NotificationDump = "",
        [AllowEmptyString()][string]$ServicesDump = "",
        [AllowEmptyString()][string]$LocationDump = "",
        [int]$LocationDumpExit = 0,
        [AllowEmptyString()][AllowNull()][string]$Headlamp = "",
        [AllowEmptyString()][AllowNull()][string]$LampletState = "",
        [AllowEmptyString()][AllowNull()][string]$ThemeMode = "",
        [AllowEmptyString()][string]$MbtilesProbe = "",
        [int]$MbtilesProbeExit = 0,
        [AllowEmptyCollection()][AllowNull()][string[]]$BluetoothLines = @(),
        [int]$BluetoothExit = 0
    )
    $checks = New-Object System.Collections.Generic.List[object]
    $inv = [System.Globalization.CultureInfo]::InvariantCulture
    $isLowRam = ($null -ne $Banner.LowRam) -and ([string]$Banner.LowRam).Trim().ToLowerInvariant() -eq "true"

    # 1. ROM / low_ram identity
    if ([string]::IsNullOrWhiteSpace([string]$Banner.Model) -and [string]::IsNullOrWhiteSpace([string]$Banner.BuildId)) {
        $checks.Add([PSCustomObject]@{ Id = 1; Subsystem = "ROM / low_ram identity"; Status = "FAIL"; Summary = "Missing device identity props" })
    } elseif ($isLowRam -or [bool]$Banner.SpoofDetected) {
        $checks.Add([PSCustomObject]@{ Id = 1; Subsystem = "ROM / low_ram identity"; Status = "WARN"; Summary = ("model={0}, build={1}, sdk={2}/pm={3}, vndk={4}, low_ram={5}, spoof={6}" -f $Banner.Model, $Banner.BuildId, $Banner.PropSdk, $Banner.PackageMgrSdk, $Banner.VndkVersion, $Banner.LowRam, $Banner.SpoofDetected) })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 1; Subsystem = "ROM / low_ram identity"; Status = "PASS"; Summary = ("model={0}, build={1}, sdk={2}, vndk={3}, low_ram={4}" -f $Banner.Model, $Banner.BuildId, $Banner.PropSdk, $Banner.VndkVersion, $Banner.LowRam) })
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
    $wsAllowed = ($WriteSettingsAppOp -match '(?i)WRITE_SETTINGS:\s*allow\b')
    if ($PackageDumpExit -ne 0 -or $missingPerms.Count -gt 0) {
        $checks.Add([PSCustomObject]@{ Id = 2; Subsystem = "Runtime permissions + WRITE_SETTINGS"; Status = "FAIL"; Summary = ("missing=[{0}], WRITE_SETTINGS_allow={1}" -f ($missingPerms -join ","), $wsAllowed) })
    } elseif (-not $wsAllowed) {
        $checks.Add([PSCustomObject]@{ Id = 2; Subsystem = "Runtime permissions + WRITE_SETTINGS"; Status = "WARN"; Summary = "4/4 runtime perms granted; WRITE_SETTINGS not 'allow' (window brightness fallback active)" })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 2; Subsystem = "Runtime permissions + WRITE_SETTINGS"; Status = "PASS"; Summary = "4/4 runtime perms granted, WRITE_SETTINGS=allow" })
    }

    # 3. NotificationListener enabled-vs-bound + TelemetryService alive (strictly scoped per record)
    $compPat = 'tools\.hulauncher/(?:tools\.hulauncher\.|\.)service\.MediaNotificationListener'
    $nlEnabled = (-not [string]::IsNullOrWhiteSpace($EnabledListeners)) -and ($EnabledListeners -match $compPat)
    $nlBound = Test-DiagNotificationListenerBound -NotificationDump $NotificationDump
    $telemAlive = Test-TelemetryServiceRecordAlive -ServicesDump $ServicesDump
    if (-not $telemAlive) {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "FAIL"; Summary = ("TelemetryService not alive; listener enabled={0}, bound={1}" -f $nlEnabled, $nlBound) })
    } elseif ($nlEnabled -and $nlBound) {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "PASS"; Summary = "Listener enabled+bound, TelemetryService alive" })
    } elseif ($isLowRam) {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "WARN"; Summary = ("TelemetryService alive; listener enabled={0}, bound={1} (expected restriction on low_ram=true)" -f $nlEnabled, $nlBound) })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 3; Subsystem = "NotificationListener + TelemetryService"; Status = "FAIL"; Summary = ("TelemetryService alive; listener enabled={0}, bound={1}" -f $nlEnabled, $nlBound) })
    }

    # 4. GPS provider + fix
    $gpsEnabled = ($LocationDump -match '(?i)\bgps\b[^\r\n]*enabled\s*=\s*true') -or ($LocationDump -match '(?i)Enabled\s+Location\s+Providers:[^\r\n]*\bgps\b')
    $gpsHasFix = ($LocationDump -match '(?i)Location\[gps\s+[-+]?\d+\.\d+\s*,\s*[-+]?\d+\.\d+')
    if ($LocationDumpExit -ne 0 -or (-not $gpsEnabled)) {
        $checks.Add([PSCustomObject]@{ Id = 4; Subsystem = "GPS provider + fix"; Status = "FAIL"; Summary = ("gpsEnabled={0}, hasFix={1}, exit={2}" -f $gpsEnabled, $gpsHasFix, $LocationDumpExit) })
    } elseif ($gpsHasFix) {
        $checks.Add([PSCustomObject]@{ Id = 4; Subsystem = "GPS provider + fix"; Status = "PASS"; Summary = "gps provider enabled, last known fix present" })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 4; Subsystem = "GPS provider + fix"; Status = "WARN"; Summary = "gps provider enabled, no fix recorded yet" })
    }

    # 5. CAN-light Headlamp / Lamplet_state / theme_mode
    $canErr = ($null -eq $Headlamp -and $null -eq $LampletState -and $null -eq $ThemeMode)
    $isValidCan = {
        param($v)
        return ($null -ne $v) -and ($v -match '^(?:0|1|2)\z')
    }
    $anyCan = (& $isValidCan $Headlamp) -or (& $isValidCan $LampletState) -or (& $isValidCan $ThemeMode)
    $dispVal = { param($v) if ($null -eq $v) { "<err>" } elseif ([string]::IsNullOrWhiteSpace($v) -or $v -eq "null") { "<unset>" } else { $v } }
    $canSummary = ("Headlamp={0}, Lamplet_state={1}, theme_mode={2}" -f (& $dispVal $Headlamp), (& $dispVal $LampletState), (& $dispVal $ThemeMode))
    if ($canErr) {
        $checks.Add([PSCustomObject]@{ Id = 5; Subsystem = "CAN-light Headlamp/Lamplet_state/theme_mode"; Status = "FAIL"; Summary = $canSummary })
    } elseif ($anyCan) {
        $checks.Add([PSCustomObject]@{ Id = 5; Subsystem = "CAN-light Headlamp/Lamplet_state/theme_mode"; Status = "PASS"; Summary = $canSummary })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 5; Subsystem = "CAN-light Headlamp/Lamplet_state/theme_mode"; Status = "WARN"; Summary = ("{0} (NOAA solar fallback)" -f $canSummary) })
    }

    # 6. Embedded / external MBTiles presence, size <= 512 MiB, non-WAL, free MiB
    $maxExtBytes = 536870912L
    $extExists = ($MbtilesProbe -match 'EXT_EXISTS=1\b')
    $embExists = ($MbtilesProbe -match 'EMB_EXISTS=1\b')
    $extWal = ($MbtilesProbe -match 'EXT_WAL=1\b')
    [long]$extBytes = 0
    if ($MbtilesProbe -match 'EXT_BYTES=(\d+)') { [void][long]::TryParse($Matches[1], [ref]$extBytes) }
    [long]$freeKb = -1
    if ($MbtilesProbe -match 'FREE_KB=(\d+)') { [void][long]::TryParse($Matches[1], [ref]$freeKb) }
    $freeMibStr = if ($freeKb -ge 0) { ($freeKb / 1024.0).ToString("F1", $inv) } else { "unknown" }
    $extMibStr = ($extBytes / 1048576.0).ToString("F1", $inv)
    $freeLow = ($freeKb -ge 0) -and ($freeKb -lt (256L * 1024L))
    if ($MbtilesProbeExit -ne 0 -or ($extExists -and ($extBytes -gt $maxExtBytes -or $extWal)) -or ((-not $extExists) -and (-not $embExists))) {
        $checks.Add([PSCustomObject]@{ Id = 6; Subsystem = "Embedded/external MBTiles"; Status = "FAIL"; Summary = ("embedded={0}, external={1} ({2} MiB, wal={3}), free={4} MiB" -f $embExists, $extExists, $extMibStr, $extWal, $freeMibStr) })
    } elseif ($freeLow -or (-not $extExists)) {
        $checks.Add([PSCustomObject]@{ Id = 6; Subsystem = "Embedded/external MBTiles"; Status = "WARN"; Summary = ("embedded={0}, external={1} ({2} MiB, wal={3}), free={4} MiB" -f $embExists, $extExists, $extMibStr, $extWal, $freeMibStr) })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 6; Subsystem = "Embedded/external MBTiles"; Status = "PASS"; Summary = ("embedded={0}, external={1} ({2} MiB <= 512 MiB, non-WAL), free={3} MiB" -f $embExists, $extExists, $extMibStr, $freeMibStr) })
    }

    # 7. BT adapter + bonded OBD-name matches (filtering out personal phones)
    $btInfo = Select-BluetoothBondedObdDevice -Lines $BluetoothLines
    if ($BluetoothExit -ne 0 -or (-not $btInfo.Enabled)) {
        $checks.Add([PSCustomObject]@{ Id = 7; Subsystem = "BT adapter + bonded OBD"; Status = "FAIL"; Summary = ("enabled={0}, obdMatches={1}, filteredOther={2}" -f $btInfo.Enabled, $btInfo.ObdDevices.Count, $btInfo.FilteredOtherCount) })
    } elseif ($btInfo.ObdDevices.Count -gt 0) {
        $checks.Add([PSCustomObject]@{ Id = 7; Subsystem = "BT adapter + bonded OBD"; Status = "PASS"; Summary = ("enabled=true, obd=[{0}], filteredOther={1}" -f ($btInfo.ObdDevices -join "; "), $btInfo.FilteredOtherCount) })
    } else {
        $checks.Add([PSCustomObject]@{ Id = 7; Subsystem = "BT adapter + bonded OBD"; Status = "WARN"; Summary = ("enabled=true, obdMatches=0, filteredOther={0}" -f $btInfo.FilteredOtherCount) })
    }

    return $checks.ToArray()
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
    }
    $lines.Add("")
    $lines.Add(("Totals: PASS={0}, WARN={1}, FAIL={2}" -f $passC, $warnC, $failC))
    if ($Redacted) {
        $lines.Add("Notice: -Redact active; GPS/MAC/IP/Serial/Media PII sanitized; raw logcat-full.txt and screencap.png omitted.")
    }
    return (($lines -join "`n") + "`n")
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$validatedSerial = Assert-ValidBenchCliSerial -Serial $Serial -ExplicitlyBound:$PSBoundParameters.ContainsKey("Serial")
if ([string]::IsNullOrWhiteSpace($Tag) -or ($Tag -match '[\x00-\x1F\x7F\\/]') -or ($Tag -match '(?:^|\.)\.\.')) {
    throw ("Invalid -Tag '{0}': path traversal, slashes, or control characters are not allowed." -f $Tag)
}
$targetDesc = if ([string]::IsNullOrWhiteSpace($validatedSerial)) { "YT5760B USB ADB device" } else { $validatedSerial }
$diagAction = "Collect YT5760B diagnostic bundle (Tag={0}, ColdStartBench={1}, RadioProbe={2}, Doctor={3}, Redact={4}, LogSeconds={5})" -f $Tag, [bool]$ColdStartBench, [bool]$RadioProbe, [bool]$Doctor, [bool]$Redact, $LogSeconds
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

# 1. Binary-safe screenshot (omitted when -Redact is passed)
if (-not $Redact) {
    $shotRes = Save-BinarySafeScreenshot -AdbPath $adb -Serial $deviceSerial -DestinationPath (Join-Path $logDir "screencap.png")
    if ($shotRes.Success) {
        Write-Host ("[DIAG] screencap.png saved ({0} bytes)" -f $shotRes.SizeBytes) -ForegroundColor Green
    } else {
        Write-Warning ("[DIAG] screencap.png warning: {0}" -f $shotRes.Error)
    }
}

# 2. Non-fatal UI hierarchy dump (retry once + dumpsys activity top fallback)
$uiXmlPath = Join-Path $logDir "window_dump.xml"
$uiTopPath = Join-Path $logDir "activity-top.txt"
$uiRes = Save-UiDumpNonFatal -AdbPath $adb -Serial $deviceSerial `
    -XmlDestinationPath $uiXmlPath `
    -ActivityTopFallbackPath $uiTopPath
if ($Redact) {
    foreach ($fp in @($uiXmlPath, $uiTopPath)) {
        if (Test-Path -LiteralPath $fp -PathType Leaf) {
            $rawUi = Get-Content -LiteralPath $fp -Raw -Encoding UTF8 -ErrorAction SilentlyContinue
            if ($null -ne $rawUi) { & $saveDiagText $fp $rawUi }
        }
    }
}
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

# 6. Filtered logcat snapshot (clear stale history BEFORE waiting $LogSeconds)
$logFilterRegex = 'tools\.hulauncher|ools\.hulauncher|tools\.hulaunche|RadioService|Tuner|Avrcp|BtMusic|BluetoothMediaBrowser|Canbus|XyautoService|AndroidRuntime|FATAL|ANR in|SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS|Fatal signal'
[void](Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-b", "crash", "-b", "main", "-b", "system", "-c") -TimeoutSec 20 -AllowNonZero)
Write-Host ("[DIAG] Cleared stale logcat; observing live window for {0}s ..." -f $LogSeconds) -ForegroundColor Cyan
Start-Sleep -Seconds $LogSeconds
$logcatRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-d", "-b", "crash", "-b", "main", "-b", "system", "-v", "threadtime") -TimeoutSec 60 -AllowNonZero
if (-not $Redact) {
    Save-Utf8File -Path (Join-Path $logDir "logcat-full.txt") -Content (& $formatDiagOutput $logcatRes "adb logcat -d")
}
$filteredLogLines = @($logcatRes.Lines | Where-Object { $_ -match $logFilterRegex })
if ($logcatRes.ExitCode -eq 0) {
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
            Write-Warning ("  [BENCH] Run {0}: ColdVerified=False (LaunchState={1}, preAlive={2}, PIDs={3}); excluded from cold-start summary stats." -f $run, $launchStateDisp, $runRes.PreAlive, ($runRes.PrePids -join ","))
        } else {
            if ($null -ne $tTotal) { $totalTimes.Add($tTotal) }
            if ($null -ne $tWait)  { $waitTimes.Add($tWait) }
        }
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
    & $saveDiagText (Join-Path $logDir "cold-start-bench.txt") (($benchLines -join "`n") + "`n")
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
        & $saveDiagText (Join-Path $logDir "radio-probe-logcat.txt") $radioLogContent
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
                & $saveDiagText (Join-Path $logDir "radio-probe.txt") (($radioLines -join "`n") + "`n")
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

# 9. Optional 7-Subsystem Doctor Healthcheck Matrix (-Doctor)
if ($Doctor) {
    Write-Host ""
    Write-Host "[DOCTOR] Running 7-subsystem healthcheck matrix ..." -ForegroundColor Cyan
    $docPkgRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys package tools.hulauncher" -TimeoutSec 45 -AllowNonZero
    $docWsRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "cmd appops get tools.hulauncher WRITE_SETTINGS" -TimeoutSec 20 -AllowNonZero
    $docNotifRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys notification" -TimeoutSec 45 -AllowNonZero
    $docSvcRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys activity services tools.hulauncher" -TimeoutSec 30 -AllowNonZero
    $mbtilesCmd = "EXT=''; for p in /sdcard/Maps/siberia_auto.mbtiles /sdcard/hulauncher/siberia_auto.mbtiles; do if [ -f ""`$p"" ]; then EXT=""`$p""; break; fi; done; if [ -n ""`$EXT"" ]; then SZ=`$(wc -c < ""`$EXT"" 2>/dev/null || echo 0); WAL=0; if [ -f ""`${EXT}-wal"" ] || [ -f ""`${EXT}-shm"" ]; then WAL=1; fi; echo -n ""EXT_EXISTS=1 EXT_BYTES=`$SZ EXT_WAL=`$WAL ""; else echo -n ""EXT_EXISTS=0 EXT_BYTES=0 EXT_WAL=0 ""; fi; FK=`$(df -k /data 2>/dev/null | tail -n 1 | awk '{print `$4}'); echo -n ""FREE_KB=`${FK:-0} ""; if pm path tools.hulauncher >/dev/null 2>&1; then echo ""EMB_EXISTS=1""; else echo ""EMB_EXISTS=0""; fi"
    $docMbRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $mbtilesCmd -TimeoutSec 25 -AllowNonZero

    $doctorChecks = Invoke-DoctorCheckEvaluation `
        -Banner $banner `
        -PackageDump $docPkgRes.StdOut `
        -PackageDumpExit $docPkgRes.ExitCode `
        -WriteSettingsAppOp $docWsRes.StdOut `
        -EnabledListeners $hwValues["secure/enabled_notification_listeners"] `
        -NotificationDump $docNotifRes.StdOut `
        -ServicesDump $docSvcRes.StdOut `
        -LocationDump $locationRes.StdOut `
        -LocationDumpExit $locationRes.ExitCode `
        -Headlamp $hwValues["system/Headlamp"] `
        -LampletState $hwValues["system/Lamplet_state"] `
        -ThemeMode $hwValues["secure/theme_mode"] `
        -MbtilesProbe $docMbRes.StdOut `
        -MbtilesProbeExit $docMbRes.ExitCode `
        -BluetoothLines $btMgrRes.Lines `
        -BluetoothExit $btMgrRes.ExitCode

    $reportText = Format-DoctorReport -Checks $doctorChecks -Serial $deviceSerial -Redacted:$Redact
    & $saveDiagText (Join-Path $logDir "doctor-report.txt") $reportText
    foreach ($dc in $doctorChecks) {
        $col = if ($dc.Status -eq "PASS") { "Green" } elseif ($dc.Status -eq "WARN") { "Yellow" } else { "Red" }
        Write-Host ("  [{0}] {1}. {2}" -f $dc.Status, $dc.Id, $dc.Subsystem) -ForegroundColor $col
    }
    Write-Host "[DOCTOR] doctor-report.txt saved." -ForegroundColor Green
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
