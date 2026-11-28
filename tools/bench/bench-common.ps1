<#
.SYNOPSIS
    Shared PowerShell 5.1+ helpers for the DriveDeck OS 3.0 on-bench ADB toolkit
    targeting AutoChips AC8259SV / YT5760B (Android 9 Pie core spoofing Android 10 / SDK 29).
#>

function Get-BenchPaths {
    param(
        [string]$BenchDir = $PSScriptRoot
    )
    $resolvedBench = [System.IO.Path]::GetFullPath($BenchDir)
    $repoRoot = [System.IO.Path]::GetFullPath((Join-Path $resolvedBench "..\.."))
    $backupsRoot = Join-Path $resolvedBench "backups"
    $logsRoot = Join-Path $resolvedBench "logs"
    $outDir = Join-Path $repoRoot "out"
    return [PSCustomObject]@{
        BenchDir       = $resolvedBench
        RepoRoot       = $repoRoot
        BackupsRoot    = $backupsRoot
        LogsRoot       = $logsRoot
        DefaultApkPath = Join-Path $outDir "launcher.apk"
        DefaultShaFile = Join-Path $outDir "apk-sha256.txt"
    }
}

function Get-BenchTimestamp {
    return (Get-Date).ToString("yyyyMMdd-HHmmss")
}

function Save-Utf8File {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [AllowEmptyString()][AllowNull()][string]$Content
    )
    $parent = Split-Path -Parent $Path
    if ($parent -and (-not (Test-Path -LiteralPath $parent))) {
        New-Item -ItemType Directory -Force -Path $parent | Out-Null
    }
    $text = if ($null -eq $Content) { "" } else { $Content }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, $text, $utf8NoBom)
}

function Format-WinArg {
    param(
        [AllowEmptyString()][AllowNull()][string]$Arg
    )
    if ($null -eq $Arg -or $Arg.Length -eq 0) {
        return '""'
    }
    if ($Arg -notmatch '[\s"]') {
        return $Arg
    }
    $escaped = [System.Text.RegularExpressions.Regex]::Replace($Arg, '(\\*)"', '$1$1\"')
    $escaped = [System.Text.RegularExpressions.Regex]::Replace($escaped, '(\\+)$', '$1$1')
    return '"' + $escaped + '"'
}

function Format-PosixSingleQuoted {
    param(
        [AllowEmptyString()][AllowNull()][string]$Value
    )
    if ($null -eq $Value -or $Value.Length -eq 0) {
        return "''"
    }
    return "'" + ($Value.Replace("'", "'\''")) + "'"
}

function Resolve-BenchFilePath {
    param(
        [Parameter(Mandatory = $true)][string]$InputPath,
        [string]$BenchDir = $PSScriptRoot,
        [switch]$PreferBenchDir
    )
    if ([System.IO.Path]::IsPathRooted($InputPath)) {
        return [System.IO.Path]::GetFullPath($InputPath)
    }
    $benchCandidate = [System.IO.Path]::GetFullPath((Join-Path $BenchDir $InputPath))
    $cwdCandidate = [System.IO.Path]::GetFullPath((Join-Path (Get-Location).Path $InputPath))
    if ($PreferBenchDir) {
        if (Test-Path -LiteralPath $benchCandidate) {
            return $benchCandidate
        }
        if (Test-Path -LiteralPath $cwdCandidate) {
            return $cwdCandidate
        }
        return $benchCandidate
    }
    if (Test-Path -LiteralPath $cwdCandidate) {
        return $cwdCandidate
    }
    if (Test-Path -LiteralPath $benchCandidate) {
        return $benchCandidate
    }
    return $cwdCandidate
}

function Find-AdbExecutable {
    param(
        [string]$BenchDir = $PSScriptRoot
    )
    $candidates = New-Object System.Collections.Generic.List[string]
    $seen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)

    $addCandidate = {
        param([string]$CandidatePath)
        if ([string]::IsNullOrWhiteSpace($CandidatePath)) { return }
        try {
            $full = [System.IO.Path]::GetFullPath($CandidatePath.Trim())
            if ($seen.Add($full)) {
                $candidates.Add($full)
            }
        } catch {
            Write-Verbose ("Ignoring malformed ADB candidate path '{0}': {1}" -f $CandidatePath, $_.Exception.Message)
        }
    }

    & $addCandidate (Join-Path $BenchDir "..\..\.android-sdk\platform-tools\adb.exe")
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
        & $addCandidate (Join-Path $env:ANDROID_HOME.Trim() "platform-tools\adb.exe")
    }
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) {
        & $addCandidate (Join-Path $env:ANDROID_SDK_ROOT.Trim() "platform-tools\adb.exe")
    }

    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path -LiteralPath $candidate -PathType Leaf)) {
            return $candidate
        }
    }

    $onPath = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($onPath -and $onPath.Source -and (Test-Path -LiteralPath $onPath.Source -PathType Leaf)) {
        return $onPath.Source
    }

    throw ("adb.exe not found. Checked:`n  - " + ($candidates -join "`n  - ") + "`n  - PATH (adb.exe)")
}

function Invoke-Adb {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [string]$Serial = "",
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [int]$TimeoutSec = 120,
        [switch]$AllowNonZero
    )
    $fullArgs = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $fullArgs.Add("-s")
        $fullArgs.Add($Serial.Trim())
    }
    foreach ($a in $Arguments) {
        $fullArgs.Add($a)
    }

    $quotedArgs = ($fullArgs | ForEach-Object { Format-WinArg $_ }) -join " "
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $AdbPath
    $psi.Arguments = $quotedArgs
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    try {
        [void]$proc.Start()
        $stdOutTask = $proc.StandardOutput.ReadToEndAsync()
        $stdErrTask = $proc.StandardError.ReadToEndAsync()
        $exited = $proc.WaitForExit($TimeoutSec * 1000)
        if (-not $exited) {
            try { $proc.Kill() } catch {}
            throw ("ADB command timed out after {0}s: {1} {2}" -f $TimeoutSec, $AdbPath, $quotedArgs)
        }
        [void]$stdOutTask.Wait(5000)
        [void]$stdErrTask.Wait(5000)
        $stdOut = if ($stdOutTask.IsCompleted) { $stdOutTask.Result } else { "" }
        $stdErr = if ($stdErrTask.IsCompleted) { $stdErrTask.Result } else { "" }
        $exitCode = $proc.ExitCode
    }
    finally {
        $proc.Dispose()
    }

    $normOut = ($stdOut -replace "`r`n", "`n") -replace "`r", "`n"
    $normErr = ($stdErr -replace "`r`n", "`n") -replace "`r", "`n"
    $combined = if ([string]::IsNullOrEmpty($normErr)) {
        $normOut
    } elseif ([string]::IsNullOrEmpty($normOut)) {
        $normErr
    } else {
        $normOut.TrimEnd("`n") + "`n" + $normErr
    }

    $lines = @()
    if (-not [string]::IsNullOrEmpty($normOut)) {
        $lines = @($normOut.TrimEnd("`n") -split "`n")
    }

    $result = [PSCustomObject]@{
        ExitCode    = $exitCode
        StdOut      = $normOut
        StdErr      = $normErr
        Combined    = $combined
        Lines       = $lines
        CommandLine = ("{0} {1}" -f $AdbPath, $quotedArgs)
    }

    if ((-not $AllowNonZero) -and ($exitCode -ne 0)) {
        throw ("ADB failed (exit {0}): {1}`n{2}" -f $exitCode, $result.CommandLine, $combined.Trim())
    }
    return $result
}

function Invoke-AdbShell {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$Command,
        [int]$TimeoutSec = 120,
        [switch]$AllowNonZero
    )
    return Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("shell", $Command) -TimeoutSec $TimeoutSec -AllowNonZero:$AllowNonZero
}

function Test-ForbiddenAdbSerial {
    param([AllowEmptyString()][AllowNull()][string]$CandidateSerial)
    if ([string]::IsNullOrWhiteSpace($CandidateSerial)) { return $false }
    $rawBlocklist = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
    if ([string]::IsNullOrWhiteSpace($rawBlocklist)) { return $false }
    $trimmed = $CandidateSerial.Trim()
    foreach ($entry in ($rawBlocklist -split '[,;]')) {
        $b = $entry.Trim()
        if ([string]::IsNullOrWhiteSpace($b)) { continue }
        if ($trimmed -eq $b -or $trimmed.StartsWith($b + ":")) {
            return $true
        }
    }
    return $false
}

function Test-TcpAdbSerial {
    param([AllowEmptyString()][AllowNull()][string]$CandidateSerial)
    if ([string]::IsNullOrWhiteSpace($CandidateSerial)) { return $false }
    return ($CandidateSerial.Trim() -match '^\d{1,3}(\.\d{1,3}){3}:\d+$')
}

function Assert-Yt5760bDevice {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [string]$Model = "",
        [string]$BuildId = ""
    )
    if (Test-ForbiddenAdbSerial -CandidateSerial $Serial) {
        throw "HARD SAFETY BLOCK: Refusing to touch blocked ADB target '$Serial' (DRIVEDECK_BLOCKED_ADB_SERIALS)."
    }
    $effModel = if ([string]::IsNullOrWhiteSpace($Model)) {
        (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.product.model" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()
    } else { $Model }
    $effBuildId = if ([string]::IsNullOrWhiteSpace($BuildId)) {
        (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.build.id" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()
    } else { $BuildId }
    $platform = (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.board.platform" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()

    $isYt5760b = ($effModel -match 'YT5760B|AC8257|AC8259') -or
        ($platform -match 'ac8257|ac8259')
    if (-not $isYt5760b) {
        throw ("HARD SAFETY BLOCK: Device '{0}' does not identify as YT5760B/AC8259 (model='{1}', platform='{2}', buildId='{3}'). Refusing to proceed." -f `
            $Serial, $effModel, $platform, $effBuildId)
    }
}

function Resolve-AdbDevice {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [string]$Serial = ""
    )
    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $wantedCheck = $Serial.Trim()
        if (Test-ForbiddenAdbSerial -CandidateSerial $wantedCheck) {
            throw "HARD SAFETY BLOCK: Refusing to target blocked ADB address '$wantedCheck' (DRIVEDECK_BLOCKED_ADB_SERIALS)."
        }
    }

    $res = Invoke-Adb -AdbPath $AdbPath -Arguments @("devices", "-l") -TimeoutSec 30
    $onlineDevices = New-Object System.Collections.Generic.List[object]
    $otherDevices = New-Object System.Collections.Generic.List[object]

    foreach ($rawLine in $res.Lines) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($line)) { continue }
        if ($line -match '^List of devices attached') { continue }
        if ($line -match '^\*') { continue }
        if ($line -match '^(\S+)\s+(\S+)(?:\s+(.*))?$') {
            $entry = [PSCustomObject]@{
                Serial = $Matches[1]
                State  = $Matches[2]
                Detail = if ($Matches[3]) { $Matches[3].Trim() } else { "" }
            }
            if ($entry.State -eq "device") {
                $onlineDevices.Add($entry)
            } else {
                $otherDevices.Add($entry)
            }
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $wanted = $Serial.Trim()
        $matchOnline = $onlineDevices | Where-Object { $_.Serial -eq $wanted } | Select-Object -First 1
        if ($null -ne $matchOnline) {
            return $matchOnline.Serial
        }
        $matchOther = $otherDevices | Where-Object { $_.Serial -eq $wanted } | Select-Object -First 1
        if ($null -ne $matchOther) {
            throw ("Requested device '{0}' is not online (state: '{1}'). Unlock/accept USB debugging prompt or reconnect USB." -f $wanted, $matchOther.State)
        }
        $avail = ($onlineDevices | ForEach-Object { $_.Serial }) -join ", "
        if ([string]::IsNullOrEmpty($avail)) { $avail = "<none>" }
        throw ("Requested device '{0}' was not found in 'adb devices'. Online devices: {1}" -f $wanted, $avail)
    }

    # Filter out blocked & TCP IP:port entries during auto-selection so scripts never target LAN devices by accident
    $safeUsbOnline = @($onlineDevices | Where-Object {
        (-not (Test-ForbiddenAdbSerial -CandidateSerial $_.Serial)) -and
        (-not (Test-TcpAdbSerial -CandidateSerial $_.Serial))
    })

    if ($safeUsbOnline.Count -eq 1) {
        return $safeUsbOnline[0].Serial
    }

    if ($safeUsbOnline.Count -eq 0) {
        $tcpOnline = @($onlineDevices | Where-Object { Test-TcpAdbSerial -CandidateSerial $_.Serial })
        if ($tcpOnline.Count -gt 0) {
            $tcpStr = ($tcpOnline | ForEach-Object { $_.Serial }) -join ", "
            throw ("Refusing to auto-select TCP ADB device(s) ({0}). Connect the YT5760B head unit via USB or pass -Serial explicitly." -f $tcpStr)
        }
        $hint = ""
        if ($otherDevices.Count -gt 0) {
            $nonOnlineDesc = ($otherDevices | ForEach-Object { "{0} ({1})" -f $_.Serial, $_.State }) -join ", "
            $hint = " Detected non-online devices: $nonOnlineDesc."
        }
        throw ("No online USB ADB device found (0 devices in 'device' state).$hint Connect the YT5760B head unit via USB ADB and retry.")
    }

    $listStr = ($safeUsbOnline | ForEach-Object { "{0} [{1}]" -f $_.Serial, $_.Detail }) -join "`n  - "
    throw ("Multiple online USB ADB devices detected ({0}). Refusing to guess; pass -Serial <id> explicitly:`n  - {1}" -f $safeUsbOnline.Count, $listStr)
}

function Parse-PackageListLines {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$Lines
    )
    $set = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    if ($null -ne $Lines) {
        foreach ($raw in $Lines) {
            if ($null -eq $raw) { continue }
            $trimmed = $raw.Trim()
            if ($trimmed -match '^package:([A-Za-z0-9_.]+)$') {
                [void]$set.Add($Matches[1])
            }
        }
    }
    $result = New-Object 'System.Collections.Generic.List[string]'
    foreach ($pkg in $set) {
        $result.Add($pkg)
    }
    $result.Sort([System.StringComparer]::Ordinal)
    return $result.ToArray()
}

function Get-DevicePackages {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [ValidateSet("all", "enabled", "disabled", "uninstalled")]
        [string]$Filter = "all"
    )
    $flag = switch ($Filter) {
        "enabled"     { "-e" }
        "disabled"    { "-d" }
        "uninstalled" { "-u" }
        default       { "" }
    }
    $cmd = if ([string]::IsNullOrEmpty($flag)) {
        "pm list packages --user 0"
    } else {
        "pm list packages $flag --user 0"
    }
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $cmd -TimeoutSec 60
    return (Parse-PackageListLines -Lines $res.Lines)
}

function Get-AndroidSettingValue {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][ValidateSet("system", "global", "secure")][string]$Namespace,
        [Parameter(Mandatory = $true)][string]$Key,
        [switch]$ThrowOnError
    )
    $quotedKey = Format-PosixSingleQuoted -Value $Key
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("settings get {0} {1}" -f $Namespace, $quotedKey) -TimeoutSec 30 -AllowNonZero
    if ($res.ExitCode -ne 0) {
        if ($ThrowOnError) {
            throw ("Failed to read Android setting '{0}/{1}' (exit {2}): {3}" -f $Namespace, $Key, $res.ExitCode, $res.Combined.Trim())
        }
        return $null
    }
    return $res.StdOut.Trim()
}

function Test-DeviceProcessAlive {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$ProcessName
    )
    $pidofRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("pidof {0}" -f (Format-PosixSingleQuoted $ProcessName)) -TimeoutSec 20 -AllowNonZero
    $pids = New-Object System.Collections.Generic.List[string]
    if ($pidofRes.ExitCode -eq 0 -and (-not [string]::IsNullOrWhiteSpace($pidofRes.StdOut))) {
        foreach ($tok in ($pidofRes.StdOut.Trim() -split '\s+')) {
            if ($tok -match '^\d+$') {
                $pids.Add($tok)
            }
        }
    }
    if ($pids.Count -gt 0) {
        return [PSCustomObject]@{
            Alive = $true
            Pids  = @($pids.ToArray())
            Via   = "pidof"
            Raw   = $pidofRes.StdOut.Trim()
        }
    }

    # Fallback: ps -A (Android 8/9+) with exact last-column process match
    $psRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "ps -A" -TimeoutSec 30 -AllowNonZero
    if ($psRes.ExitCode -ne 0 -or $psRes.Lines.Count -le 1) {
        $psRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "ps" -TimeoutSec 30 -AllowNonZero
    }
    $matchedLines = New-Object System.Collections.Generic.List[string]
    foreach ($line in $psRes.Lines) {
        $t = $line.Trim()
        if ([string]::IsNullOrWhiteSpace($t)) { continue }
        $cols = $t -split '\s+'
        if ($cols.Count -ge 2 -and $cols[$cols.Count - 1] -eq $ProcessName) {
            if ($cols[1] -match '^\d+$') {
                $pids.Add($cols[1])
            }
            $matchedLines.Add($t)
        }
    }
    return [PSCustomObject]@{
        Alive = ($matchedLines.Count -gt 0)
        Pids  = @($pids.ToArray())
        Via   = "ps-A"
        Raw   = ($matchedLines -join "`n")
    }
}

function Save-BinarySafeScreenshot {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$DestinationPath,
        [string]$RemoteTempPath = "/data/local/tmp/bench_screen.png"
    )
    $parent = Split-Path -Parent $DestinationPath
    if ($parent -and (-not (Test-Path -LiteralPath $parent))) {
        New-Item -ItemType Directory -Force -Path $parent | Out-Null
    }

    $ok = $false
    $errMsg = ""
    try {
        # Always write to /data/local/tmp on device and pull binary file via adb pull
        # (avoids PowerShell 5.1 exec-out text/CRLF corruption of PNG bytes).
        [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("screencap -p {0}" -f (Format-PosixSingleQuoted $RemoteTempPath)) -TimeoutSec 45)
        [void](Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("pull", $RemoteTempPath, $DestinationPath) -TimeoutSec 60)
        if (Test-Path -LiteralPath $DestinationPath -PathType Leaf) {
            $fi = Get-Item -LiteralPath $DestinationPath
            if ($fi.Length -ge 64) {
                $fs = [System.IO.File]::OpenRead($DestinationPath)
                try {
                    $hdr = New-Object byte[] 8
                    $read = $fs.Read($hdr, 0, 8)
                    $isPng = ($read -eq 8 -and $hdr[0] -eq 0x89 -and $hdr[1] -eq 0x50 -and $hdr[2] -eq 0x4E -and $hdr[3] -eq 0x47 -and $hdr[4] -eq 0x0D -and $hdr[5] -eq 0x0A -and $hdr[6] -eq 0x1A -and $hdr[7] -eq 0x0A)
                    if ($isPng) {
                        $ok = $true
                    } else {
                        $errMsg = "Pulled screenshot failed PNG magic header validation."
                    }
                }
                finally {
                    $fs.Dispose()
                }
            } else {
                $errMsg = "Pulled screenshot file is unexpectedly small ($($fi.Length) bytes)."
            }
        } else {
            $errMsg = "Screenshot file not found after adb pull."
        }
    }
    catch {
        $errMsg = $_.Exception.Message
    }
    finally {
        try {
            [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("rm -f {0}" -f (Format-PosixSingleQuoted $RemoteTempPath)) -TimeoutSec 20 -AllowNonZero)
        } catch {}
    }

    $sizeBytes = if (Test-Path -LiteralPath $DestinationPath -PathType Leaf) { (Get-Item -LiteralPath $DestinationPath).Length } else { 0 }
    return [PSCustomObject]@{
        Success   = $ok
        Path      = $DestinationPath
        SizeBytes = $sizeBytes
        Error     = $errMsg
    }
}

function Save-UiDumpNonFatal {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$XmlDestinationPath,
        [Parameter(Mandatory = $true)][string]$ActivityTopFallbackPath,
        [string]$RemoteXmlPath = "/data/local/tmp/bench_window_dump.xml"
    )
    $xmlOk = $false
    $lastErr = ""
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        try {
            $dumpRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("uiautomator dump {0}" -f (Format-PosixSingleQuoted $RemoteXmlPath)) -TimeoutSec 30 -AllowNonZero
            if ($dumpRes.ExitCode -eq 0 -and ($dumpRes.Combined -notmatch 'ERROR:|null root node')) {
                $pullRes = Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("pull", $RemoteXmlPath, $XmlDestinationPath) -TimeoutSec 30 -AllowNonZero
                if ($pullRes.ExitCode -eq 0 -and (Test-Path -LiteralPath $XmlDestinationPath -PathType Leaf) -and ((Get-Item -LiteralPath $XmlDestinationPath).Length -gt 32)) {
                    $xmlOk = $true
                    break
                }
                $lastErr = "adb pull failed: $($pullRes.Combined.Trim())"
            } else {
                $lastErr = "Attempt ${attempt}: $($dumpRes.Combined.Trim())"
            }
        }
        catch {
            $lastErr = "Attempt ${attempt}: $($_.Exception.Message)"
        }
        finally {
            try {
                [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("rm -f {0}" -f (Format-PosixSingleQuoted $RemoteXmlPath)) -TimeoutSec 15 -AllowNonZero)
            } catch {}
        }
        if ($attempt -lt 2) {
            Start-Sleep -Seconds 1
        }
    }

    # Always capture dumpsys activity top as a reliable fallback/companion
    $topRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "dumpsys activity top" -TimeoutSec 30 -AllowNonZero
    Save-Utf8File -Path $ActivityTopFallbackPath -Content $topRes.StdOut

    return [PSCustomObject]@{
        XmlCaptured  = $xmlOk
        XmlPath      = $XmlDestinationPath
        FallbackPath = $ActivityTopFallbackPath
        Warning      = if ($xmlOk) { "" } else { $lastErr }
    }
}

function Show-PieSpoofBanner {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [string]$OutputFile = "",
        [switch]$SkipTargetAssert
    )
    $buildId = (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.build.id" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()
    $release = (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.build.version.release" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()
    $propSdk = (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.build.version.sdk" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()
    $vndkVer = (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.vndk.version" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()
    $model = (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.product.model" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()
    $lowRam = (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.config.low_ram" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()

    if (-not $SkipTargetAssert) {
        Assert-Yt5760bDevice -AdbPath $AdbPath -Serial $Serial -Model $model -BuildId $buildId
    }

    # Extract PackageManager Database versions sdkVersion from bounded dumpsys package header
    # (avoids transferring the multi-MB full dumpsys package output on every script run).
    $boundedPmCmd = "if command -v head >/dev/null 2>&1; then dumpsys package | head -n 25; elif command -v sed >/dev/null 2>&1; then dumpsys package | sed -n '1,25p;25q'; else dumpsys package; fi"
    $pmDump = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $boundedPmCmd -TimeoutSec 30 -AllowNonZero
    if ($null -eq $pmDump -or $pmDump.Lines.Count -eq 0) {
        $pmDump = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "dumpsys package" -TimeoutSec 45 -AllowNonZero
    }
    $pmSdk = "<not found>"
    $pmDbLines = New-Object System.Collections.Generic.List[string]
    $inDbSection = $false
    $lineIdx = 0
    foreach ($ln in $pmDump.Lines) {
        $lineIdx++
        if ($ln -match 'Database versions:') {
            $inDbSection = $true
            $pmDbLines.Add($ln.Trim())
            continue
        }
        if ($inDbSection) {
            $pmDbLines.Add($ln.Trim())
            if ($ln -match '\bsdkVersion=(\d+)') {
                if ($pmSdk -eq "<not found>") {
                    $pmSdk = $Matches[1]
                }
            }
            if ($pmDbLines.Count -ge 8) { break }
        } elseif ($lineIdx -le 80) {
            if ($ln -match '\bsdkVersion=(\d+)') {
                $pmSdk = $Matches[1]
                $pmDbLines.Add($ln.Trim())
                break
            }
        } elseif ($lineIdx -gt 120) {
            break
        }
    }

    $spoofDetected = ($propSdk -match '^\d+$' -and $pmSdk -match '^\d+$' -and ($propSdk -ne $pmSdk))
    $bannerLines = @(
        "================================================================",
        "  YT5760B / ANDROID PIE-SPOOF INSPECTION BANNER",
        "================================================================",
        ("  ADB Serial                 : {0}" -f $Serial),
        ("  ro.product.model           : {0}" -f $model),
        ("  ro.build.id                : {0}" -f $buildId),
        ("  ro.build.version.release   : {0}" -f $release),
        ("  ro.build.version.sdk       : {0}" -f $propSdk),
        ("  ro.vndk.version            : {0}" -f $vndkVer),
        ("  ro.config.low_ram          : {0}" -f $lowRam),
        ("  dumpsys package sdkVersion : {0}" -f $pmSdk),
        ("  Pie-Spoof Status           : {0}" -f $(if ($spoofDetected) { "SPOOF DETECTED (getprop SDK=$propSdk vs PackageManager sdkVersion=$pmSdk)" } else { "MATCH / UNKNOWN" })),
        "================================================================"
    )
    $bannerText = $bannerLines -join "`n"
    Write-Host $bannerText -ForegroundColor $(if ($spoofDetected) { "Yellow" } else { "Cyan" })

    if (-not [string]::IsNullOrWhiteSpace($OutputFile)) {
        $fullText = $bannerText + "`n`nPackageManager Database versions snippet:`n" + ($pmDbLines -join "`n") + "`n"
        Save-Utf8File -Path $OutputFile -Content $fullText
    }

    return [PSCustomObject]@{
        Serial        = $Serial
        Model         = $model
        BuildId       = $buildId
        Release       = $release
        PropSdk       = $propSdk
        VndkVersion   = $vndkVer
        LowRam        = $lowRam
        PackageMgrSdk = $pmSdk
        SpoofDetected = $spoofDetected
    }
}
