<#
.SYNOPSIS
    Shared PowerShell 5.1+ helpers for the DriveDeck OS 3.0.5 on-bench ADB toolkit
    targeting AutoChips AC8259SV / YT5760B (Android 9 Pie core spoofing Android 10 / SDK 29).
.EXAMPLE
    . (Join-Path $PSScriptRoot "bench-common.ps1")
#>

$script:BenchSourceDir = $PSScriptRoot

. (Join-Path $PSScriptRoot "lib\BenchPrimitives.ps1")
. (Join-Path $PSScriptRoot "lib\AdbProcessTree.ps1")
. (Join-Path $PSScriptRoot "lib\ApkSignerVerify.ps1")
. (Join-Path $PSScriptRoot "lib\AndroidShellBatch.ps1")
. (Join-Path $PSScriptRoot "lib\BenchDeviceArtifacts.ps1")
. (Join-Path $PSScriptRoot "lib\NotificationListenerParser.ps1")
. (Join-Path $PSScriptRoot "lib\DiagPiiRedactor.ps1")

# Resolve-ProviderFilePath, Assert-SafeLocalFilePath, Test-ForbiddenAdbSerial, Test-TcpAdbSerial,
# Test-EmulatorAdbSerial live in acyclic Layer 0 lib\BenchPrimitives.ps1 (ARCH-002).
# Save-Utf8File, Invoke-Adb, Invoke-AdbShell live in acyclic Layer 1 lib\AdbProcessTree.ps1 (ARCH-002).

function Get-BenchPathSet {
    param(
        [string]$BenchDir = $PSScriptRoot
    )
    $effectiveBench = if ([string]::IsNullOrWhiteSpace($BenchDir)) { $PSScriptRoot } else { $BenchDir }
    $resolvedBench = [System.IO.Path]::GetFullPath((Resolve-ProviderFilePath -Path $effectiveBench))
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
Set-Alias -Name Get-BenchPaths -Value Get-BenchPathSet -WhatIf:$false

function Get-BenchTimestamp {
    return (Get-Date).ToString("yyyyMMdd-HHmmss", [System.Globalization.CultureInfo]::InvariantCulture)
}

function New-UniqueBenchDirectory {
    [CmdletBinding(SupportsShouldProcess = $true)]
    param(
        [Parameter(Mandatory = $true)][string]$ParentDir,
        [Parameter(Mandatory = $true)][string]$BaseName
    )
    $parentFull = Assert-SafeLocalFilePath -Path $ParentDir
    if ([string]::IsNullOrWhiteSpace($BaseName) -or ($BaseName -match '[\x00-\x1F\x7F\\/:"*?<>|]') -or $BaseName -eq "." -or $BaseName -eq "..") {
        throw ("Invalid bench directory base name '{0}'." -f $BaseName)
    }
    if (-not (Test-Path -LiteralPath $parentFull -PathType Container)) {
        if ($PSCmdlet.ShouldProcess($parentFull, "Create parent bench directory")) {
            [System.IO.Directory]::CreateDirectory($parentFull) | Out-Null
        }
    }
    $suffix = 0
    while ($true) {
        $candidateName = if ($suffix -eq 0) {
            $BaseName
        } elseif ($suffix -le 999) {
            "{0}_{1:D2}" -f $BaseName, $suffix
        } else {
            "{0}_{1}_{2}" -f $BaseName, $PID, ([guid]::NewGuid().ToString('N').Substring(0, 8))
        }
        $candidate = Join-Path $parentFull $candidateName
        $resolved = Assert-SafeLocalFilePath -Path $candidate
        if (-not $PSCmdlet.ShouldProcess($resolved, "Create unique bench directory")) {
            return $resolved
        }
        if ([DriveDeck.Win32BenchNative]::TryCreateDirectoryExclusive($resolved)) {
            return $resolved
        }
        $suffix++
        if ($suffix -gt 1020) {
            throw ("New-UniqueBenchDirectory: unable to atomically allocate unique directory under '{0}' for base '{1}'." -f $parentFull, $BaseName)
        }
    }
}

function New-UniqueUtf8File {
    [CmdletBinding(SupportsShouldProcess = $true)]
    param(
        [Parameter(Mandatory = $true)][string]$ParentDir,
        [Parameter(Mandatory = $true)][string]$BaseName,
        [Parameter(Mandatory = $true)][string]$Extension,
        [AllowEmptyString()][AllowNull()][string]$Content
    )
    $parentFull = Assert-SafeLocalFilePath -Path $ParentDir
    if ([string]::IsNullOrWhiteSpace($BaseName) -or ($BaseName -match '[\x00-\x1F\x7F\\/:"*?<>|]') -or $BaseName -eq "." -or $BaseName -eq "..") {
        throw ("Invalid bench file base name '{0}'." -f $BaseName)
    }
    if ([string]::IsNullOrWhiteSpace($Extension) -or (-not $Extension.StartsWith(".")) -or ($Extension -match '[\x00-\x1F\x7F\\/:"*?<>|]')) {
        throw ("Invalid bench file extension '{0}'." -f $Extension)
    }
    if (-not (Test-Path -LiteralPath $parentFull -PathType Container)) {
        if ($PSCmdlet.ShouldProcess($parentFull, "Create parent directory for unique file")) {
            [System.IO.Directory]::CreateDirectory($parentFull) | Out-Null
        }
    }
    $text = if ($null -eq $Content) { "" } else { $Content }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    $bytes = $utf8NoBom.GetBytes($text)
    $suffix = 0
    while ($true) {
        $fileName = if ($suffix -eq 0) {
            "{0}{1}" -f $BaseName, $Extension
        } else {
            "{0}_{1:D2}{2}" -f $BaseName, $suffix, $Extension
        }
        $candidate = Assert-SafeLocalFilePath -Path (Join-Path $parentFull $fileName)
        if (-not $PSCmdlet.ShouldProcess($candidate, "Create unique UTF-8 file atomically")) {
            return $candidate
        }
        try {
            $fs = New-Object System.IO.FileStream($candidate, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
            try {
                if ($bytes.Length -gt 0) {
                    $fs.Write($bytes, 0, $bytes.Length)
                }
                $fs.Flush($true)
            } finally {
                $fs.Dispose()
            }
            return $candidate
        } catch [System.IO.IOException] {
            if ([System.IO.File]::Exists($candidate) -or [System.IO.Directory]::Exists($candidate)) {
                $suffix++
                if ($suffix -gt 10000) {
                    throw ("New-UniqueUtf8File: unable to allocate unique file under '{0}' for base '{1}'." -f $parentFull, $BaseName)
                }
                continue
            }
            throw
        }
    }
}

# Format-WinArg, Format-PosixSingleQuoted, Format-PsSingleQuoted provided by acyclic leaf lib\BenchPrimitives.ps1 (ARCH-002).
# Save-Utf8File provided by Layer 1 lib\AdbProcessTree.ps1 (ARCH-002).

function Resolve-BenchFilePath {
    param(
        [Parameter(Mandatory = $true)][string]$InputPath,
        [string]$BenchDir = $PSScriptRoot,
        [switch]$PreferBenchDir
    )
    if ([string]::IsNullOrWhiteSpace($InputPath)) {
        throw "Unsafe local file path: path cannot be empty."
    }
    if ($InputPath -match '[\x00-\x1F\x7F]') {
        throw "Unsafe local file path: control characters are not allowed."
    }
    $trimmed = $InputPath.Trim()
    while ($trimmed.Length -ge 2 -and $trimmed.StartsWith('"') -and $trimmed.EndsWith('"')) {
        $trimmed = $trimmed.Substring(1, $trimmed.Length - 2).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($trimmed)) {
        throw "Unsafe local file path: path cannot be empty."
    }
    if ($trimmed.IndexOf('"') -ge 0) {
        throw ("Unsafe local file path '{0}': embedded or unbalanced double quotes are not allowed." -f $InputPath)
    }
    if ($trimmed -match '^[\\/]{2}') {
        throw ("Unsafe local file path '{0}': UNC and device namespace paths are not allowed." -f $InputPath)
    }
    if ($trimmed -match '^[A-Za-z]:(?![\\/])') {
        throw ("Unsafe local file path '{0}': drive-relative paths are not allowed." -f $InputPath)
    }
    $afterDrive = if ($trimmed -match '^[A-Za-z]:') { $trimmed.Substring(2) } else { $trimmed }
    if ($afterDrive.IndexOf(':') -ge 0) {
        throw ("Unsafe local file path '{0}': alternate data streams or embedded colons are not allowed." -f $InputPath)
    }

    if (($trimmed -match '^[A-Za-z]:[\\/]') -or ($trimmed -match '^[\\/]')) {
        return (Assert-SafeLocalFilePath -Path $trimmed)
    }

    $locPath = Resolve-ProviderFilePath -Path "."
    $resolvedBenchDir = Assert-SafeLocalFilePath -Path (Resolve-ProviderFilePath -Path $BenchDir)
    $benchCandidate = Assert-SafeLocalFilePath -Path (Join-Path $resolvedBenchDir $trimmed)
    $cwdCandidate = Assert-SafeLocalFilePath -Path (Join-Path $locPath $trimmed)
    $winner = if ($PreferBenchDir) {
        if (Test-Path -LiteralPath $benchCandidate) {
            $benchCandidate
        } elseif (Test-Path -LiteralPath $cwdCandidate) {
            $cwdCandidate
        } else {
            $benchCandidate
        }
    } else {
        if (Test-Path -LiteralPath $cwdCandidate) {
            $cwdCandidate
        } elseif (Test-Path -LiteralPath $benchCandidate) {
            $benchCandidate
        } else {
            $cwdCandidate
        }
    }
    return $winner
}

function Get-BenchJavaPropertiesValue {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $true)][string]$Key
    )
    $safePath = Assert-SafeLocalFilePath -Path $FilePath
    if (-not (Test-Path -LiteralPath $safePath -PathType Leaf)) {
        return $null
    }
    $strictUtf8 = New-Object System.Text.UTF8Encoding($false, $true)
    try {
        $rawText = [System.IO.File]::ReadAllText($safePath, $strictUtf8)
    } catch [System.Text.DecoderFallbackException] {
        $cp1251 = [System.Text.Encoding]::GetEncoding(1251)
        $rawText = [System.IO.File]::ReadAllText($safePath, $cp1251)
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
    return [System.Text.RegularExpressions.Regex]::Replace(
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
}

function Find-AdbExecutable {
    param(
        [string]$BenchDir = $PSScriptRoot
    )
    $resolvedBenchDir = Assert-SafeLocalFilePath -Path (Resolve-ProviderFilePath -Path $BenchDir)

    $candidates = New-Object System.Collections.Generic.List[string]
    $seen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)

    $addCandidate = {
        param([AllowNull()][string]$CandidatePath)
        if ([string]::IsNullOrWhiteSpace($CandidatePath)) { return }
        try {
            $full = Assert-SafeLocalFilePath -Path $CandidatePath.Trim()
            if ($seen.Add($full)) {
                $candidates.Add($full)
            }
        } catch {
            Write-Verbose ("Ignoring unsafe or malformed ADB candidate path '{0}': {1}" -f $CandidatePath, $_.Exception.Message)
        }
    }

    $addSdkCandidate = {
        param([AllowNull()][string]$RawBase, [string]$RelativeSuffix)
        if ([string]::IsNullOrWhiteSpace($RawBase)) { return }
        try {
            $base = $RawBase.Trim()
            while ($base.Length -ge 2 -and (
                ($base.StartsWith('"') -and $base.EndsWith('"')) -or
                ($base.StartsWith("'") -and $base.EndsWith("'"))
            )) {
                $base = $base.Substring(1, $base.Length - 2).Trim()
            }
            if ([string]::IsNullOrWhiteSpace($base)) { return }
            if ($base -match '[\x00-\x1F\x7F"''<>|*?]') { return }
            $joined = Join-Path $base $RelativeSuffix
            & $addCandidate $joined
        } catch {
            Write-Verbose ("Ignoring malformed ADB SDK environment candidate '{0}': {1}" -f $RawBase, $_.Exception.Message)
        }
    }

    & $addCandidate (Join-Path $resolvedBenchDir "..\..\.android-sdk\platform-tools\adb.exe")
    & $addSdkCandidate $env:ANDROID_HOME "platform-tools\adb.exe"
    & $addSdkCandidate $env:ANDROID_SDK_ROOT "platform-tools\adb.exe"
    try {
        $repoRoot = [System.IO.Path]::GetFullPath((Join-Path $resolvedBenchDir "..\.."))
        $localPropsPath = Join-Path $repoRoot "local.properties"
        $unescapedSdk = Get-BenchJavaPropertiesValue -FilePath $localPropsPath -Key "sdk.dir"
        & $addSdkCandidate $unescapedSdk "platform-tools\adb.exe"
    } catch {
        Write-Verbose ("Skipping local.properties sdk.dir lookup: {0}" -f $_.Exception.Message)
    }
    & $addSdkCandidate $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"

    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path -LiteralPath $candidate -PathType Leaf)) {
            return $candidate
        }
    }

    $onPath = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($onPath -and $onPath.Source) {
        try {
            $safeOnPath = Assert-SafeLocalFilePath -Path $onPath.Source
            if (Test-Path -LiteralPath $safeOnPath -PathType Leaf) {
                return $safeOnPath
            }
        } catch {
            Write-Verbose ("Ignoring unsafe PATH adb.exe '{0}': {1}" -f $onPath.Source, $_.Exception.Message)
        }
    }

    throw ("adb.exe not found. Checked:`n  - " + ($candidates -join "`n  - ") + "`n  - PATH (adb.exe)")
}


function Assert-Yt5760bDevice {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [string]$Model = "",
        [string]$BuildId = "",
        [string]$Platform = ""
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
    $effPlatform = if ([string]::IsNullOrWhiteSpace($Platform)) {
        (Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "getprop ro.board.platform" -TimeoutSec 20 -AllowNonZero).StdOut.Trim()
    } else { $Platform }

    $isYt5760b = ($effModel -match 'YT5760B|AC8257|AC8259') -or
        ($effPlatform -match 'ac8257|ac8259')
    if (-not $isYt5760b) {
        throw ("HARD SAFETY BLOCK: Device '{0}' does not identify as YT5760B/AC8259 (model='{1}', platform='{2}', buildId='{3}'). Refusing to proceed." -f `
            $Serial, $effModel, $effPlatform, $effBuildId)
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

    # Filter out blocked, TCP IP:port, and emulator-* entries during auto-selection so scripts never target LAN devices or local AVDs by accident
    $safeUsbOnline = @($onlineDevices | Where-Object {
        (-not (Test-ForbiddenAdbSerial -CandidateSerial $_.Serial)) -and
        (-not (Test-TcpAdbSerial -CandidateSerial $_.Serial)) -and
        (-not (Test-EmulatorAdbSerial -CandidateSerial $_.Serial))
    })

    if ($safeUsbOnline.Count -eq 1) {
        return $safeUsbOnline[0].Serial
    }

    if ($safeUsbOnline.Count -eq 0) {
        $blockedUsbOnline = @($onlineDevices | Where-Object {
            (Test-ForbiddenAdbSerial -CandidateSerial $_.Serial) -and
            (-not (Test-TcpAdbSerial -CandidateSerial $_.Serial))
        })
        if ($blockedUsbOnline.Count -gt 0) {
            $blockedStr = ($blockedUsbOnline | ForEach-Object { $_.Serial }) -join ", "
            throw ("HARD SAFETY BLOCK: Refusing to auto-select blocked USB ADB device(s) ({0}). Connect an allowed YT5760B head unit via USB and retry." -f $blockedStr)
        }
        $emulatorOnline = @($onlineDevices | Where-Object { Test-EmulatorAdbSerial -CandidateSerial $_.Serial })
        if ($emulatorOnline.Count -gt 0) {
            $emuStr = ($emulatorOnline | ForEach-Object { $_.Serial }) -join ", "
            throw ("Refusing to auto-select Android emulator ADB device(s) ({0}). Connect the physical YT5760B head unit via USB or pass -Serial explicitly." -f $emuStr)
        }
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

function ConvertFrom-PackageListOutput {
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
    return , $result.ToArray()
}
Set-Alias -Name Parse-PackageListLines -Value ConvertFrom-PackageListOutput -WhatIf:$false

function Get-DevicePackageList {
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
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $cmd -TimeoutSec 60 -AllowNonZero
    if ($res.ExitCode -ne 0) {
        throw ("Get-DevicePackageList failed (exit {0}) for '{1}': {2}" -f $res.ExitCode, $cmd, $res.Combined.Trim())
    }
    if (-not [string]::IsNullOrWhiteSpace($res.StdErr)) {
        throw ("Get-DevicePackageList failed with stderr for '{0}': {1}" -f $cmd, $res.StdErr.Trim())
    }
    $pmErrPattern = '(?i)(Can''t find service:|SecurityException|Permission Denial|\bError:|Exception\b|\bFailed\b|Unknown command|Usage:)'
    foreach ($rawLine in $res.Lines) {
        if ($null -eq $rawLine) { continue }
        $trimmedLine = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($trimmedLine)) { continue }
        if ($trimmedLine -match '^package:[A-Za-z0-9_.]+$') { continue }
        if ($trimmedLine -match $pmErrPattern) {
            throw ("Get-DevicePackageList received pm error output for '{0}': {1}" -f $cmd, $trimmedLine)
        }
    }
    $pkgArr = ConvertFrom-PackageListOutput -Lines $res.Lines
    return , $pkgArr
}
Set-Alias -Name Get-DevicePackages -Value Get-DevicePackageList -WhatIf:$false

function Test-LauncherProfileNonEmpty {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial
    )
    $probeCmd = "ls -l /data/misc/profiles/cur/0/tools.hulauncher/primary.prof /data/misc/profiles/ref/tools.hulauncher/primary.prof 2>/dev/null"
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $probeCmd -TimeoutSec 20 -AllowNonZero
    $maxBytes = -1L
    foreach ($ln in $res.Lines) {
        if ($ln -match '^\s*[-a-zA-Z]+\s+\d+\s+\S+\s+\S+\s+(\d+)\s+.*(?:primary|cur)\.prof\s*$') {
            [long]$sz = 0
            if ([long]::TryParse($Matches[1], [System.Globalization.NumberStyles]::None, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$sz)) {
                if ($sz -gt $maxBytes) { $maxBytes = $sz }
            }
        }
    }
    $status = if ($maxBytes -gt 0L) {
        "non_empty"
    } elseif ($maxBytes -eq 0L) {
        "empty_zero_bytes"
    } else {
        "unverified"
    }
    return [PSCustomObject]@{
        NonEmpty = ($maxBytes -gt 0L)
        MaxBytes = $maxBytes
        Status   = $status
        Raw      = $res.Combined.Trim()
    }
}

function Invoke-LauncherProfileInstallBroadcast {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial
    )
    $profileCmd = "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE -n tools.hulauncher/androidx.profileinstaller.ProfileInstallReceiver"
    $profileRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $profileCmd -TimeoutSec 30 -AllowNonZero
    $profileResultCode = -1
    if ($profileRes.Combined -match 'result=(-?\d+)') {
        $profileResultCode = [int]$Matches[1]
    }
    $broadcastSucceeded = ($profileRes.ExitCode -eq 0 -and ($profileResultCode -eq 1 -or $profileResultCode -eq 2))
    $profileFileCheck = $null
    if (-not $broadcastSucceeded) {
        $profileFileCheck = Test-LauncherProfileNonEmpty -AdbPath $AdbPath -Serial $Serial
    }
    $verifiedNonEmpty = $broadcastSucceeded -or ($null -ne $profileFileCheck -and $profileFileCheck.NonEmpty)
    return [PSCustomObject]@{
        BroadcastResult         = $profileRes
        ResultCode              = $profileResultCode
        BroadcastSucceeded      = $broadcastSucceeded
        ProfileFileCheck        = $profileFileCheck
        ProfileVerifiedNonEmpty = $verifiedNonEmpty
    }
}

function Test-DeviceProcessAlive {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$ProcessName
    )
    if ([string]::IsNullOrWhiteSpace($ProcessName) -or ($ProcessName -cne $ProcessName.Trim()) -or $ProcessName.StartsWith("-") -or ($ProcessName -match '[\x00-\x1F\x7F]')) {
        throw ("Test-DeviceProcessAlive: invalid process name '{0}'." -f $ProcessName)
    }
    $pidofRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("pidof {0}" -f (Format-PosixSingleQuoted $ProcessName)) -TimeoutSec 20 -AllowNonZero
    $pids = New-Object System.Collections.Generic.List[string]
    $pidofTrim = if ($null -ne $pidofRes.StdOut) { $pidofRes.StdOut.Trim() } else { "" }
    if ($pidofRes.ExitCode -eq 0 -and ($pidofTrim -match '^\d+(?:\s+\d+)*\z')) {
        foreach ($tok in ($pidofTrim -split '\s+')) {
            $pids.Add($tok)
        }
    }
    if ($pids.Count -gt 0) {
        return [PSCustomObject]@{
            Alive = $true
            Pids  = @($pids.ToArray())
            Via   = "pidof"
            Raw   = $pidofTrim
        }
    }

    # Fallback: ps -A (Android 8/9+) with exact case-sensitive last-column process match and numeric PID
    $via = "ps-A"
    $psRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "ps -A" -TimeoutSec 30 -AllowNonZero
    if ($psRes.ExitCode -ne 0 -or $psRes.Lines.Count -le 1) {
        $via = "ps"
        $psRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "ps" -TimeoutSec 30 -AllowNonZero
        if ($psRes.ExitCode -ne 0) {
            $via = "ps-failed"
        }
    }
    $matchedLines = New-Object System.Collections.Generic.List[string]
    if ($via -ne "ps-failed") {
        foreach ($line in $psRes.Lines) {
            $t = $line.Trim()
            if ([string]::IsNullOrWhiteSpace($t)) { continue }
            $cols = $t -split '\s+'
            if ($cols.Count -ge 2 -and ($cols[$cols.Count - 1] -ceq $ProcessName) -and ($cols[1] -match '^\d+\z')) {
                $pids.Add($cols[1])
                $matchedLines.Add($t)
            }
        }
    }
    return [PSCustomObject]@{
        Alive = ($matchedLines.Count -gt 0)
        Pids  = @($pids.ToArray())
        Via   = $via
        Raw   = ($matchedLines -join "`n")
    }
}

function Show-PieSpoofBanner {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [string]$OutputFile = "",
        [switch]$SkipTargetAssert
    )
    if (Test-ForbiddenAdbSerial -CandidateSerial $Serial) {
        throw ("HARD SAFETY BLOCK: Refusing to inspect forbidden ADB target '{0}'." -f $Serial)
    }

    $propMap = Get-AndroidPropsBatch -AdbPath $AdbPath -Serial $Serial -PropNames @(
        "ro.build.id", "ro.build.version.release", "ro.build.version.sdk",
        "ro.vndk.version", "ro.product.model", "ro.config.low_ram",
        "ro.board.platform"
    )
    $buildId = $propMap["ro.build.id"]
    $release = $propMap["ro.build.version.release"]
    $propSdk = $propMap["ro.build.version.sdk"]
    $vndkVer = $propMap["ro.vndk.version"]
    $model = $propMap["ro.product.model"]
    $lowRam = $propMap["ro.config.low_ram"]
    $platform = $propMap["ro.board.platform"]

    if (-not $SkipTargetAssert) {
        Assert-Yt5760bDevice -AdbPath $AdbPath -Serial $Serial -Model $model -BuildId $buildId -Platform $platform
    }

    $parsePmDump = {
        param([string[]]$DumpLines)
        $sdk = "<not found>"
        $dbLines = New-Object System.Collections.Generic.List[string]
        $inDb = $false
        $idx = 0
        if ($null -ne $DumpLines) {
            foreach ($ln in $DumpLines) {
                $idx++
                if ($ln -match 'Database versions:') {
                    $inDb = $true
                    $dbLines.Add($ln.Trim())
                    continue
                }
                if ($inDb) {
                    $dbLines.Add($ln.Trim())
                    if ($ln -match '\bsdkVersion=(\d+)') {
                        if ($sdk -eq "<not found>") {
                            $sdk = $Matches[1]
                        }
                    }
                    if ($dbLines.Count -ge 8) { break }
                } elseif ($idx -le 80) {
                    if ($ln -match '\bsdkVersion=(\d+)') {
                        $sdk = $Matches[1]
                        $dbLines.Add($ln.Trim())
                        break
                    }
                } elseif ($idx -gt 120) {
                    break
                }
            }
        }
        return [PSCustomObject]@{ Sdk = $sdk; DbLines = $dbLines }
    }

    # Extract PackageManager Database versions sdkVersion from bounded dumpsys package header
    # (avoids transferring the multi-MB full dumpsys package output on every script run).
    $boundedPmCmd = "if command -v head >/dev/null 2>&1; then dumpsys package | head -n 25; elif command -v sed >/dev/null 2>&1; then dumpsys package | sed -n '1,25p;25q'; else dumpsys package; fi"
    $pmDump = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $boundedPmCmd -TimeoutSec 30 -AllowNonZero
    $usedFullFallback = $false
    if ($null -eq $pmDump -or $pmDump.Lines.Count -eq 0) {
        $pmDump = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "dumpsys package" -TimeoutSec 45 -AllowNonZero
        $usedFullFallback = $true
    }
    $parsedPm = & $parsePmDump $(if ($null -ne $pmDump) { $pmDump.Lines } else { @() })
    if ((-not $usedFullFallback) -and $parsedPm.Sdk -eq "<not found>") {
        $pmDump = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "dumpsys package" -TimeoutSec 45 -AllowNonZero
        $parsedPm = & $parsePmDump $(if ($null -ne $pmDump) { $pmDump.Lines } else { @() })
    }
    $pmSdk = $parsedPm.Sdk
    $pmDbLines = $parsedPm.DbLines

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
        Platform      = $platform
        BuildId       = $buildId
        Release       = $release
        PropSdk       = $propSdk
        VndkVersion   = $vndkVer
        LowRam        = $lowRam
        PackageMgrSdk = $pmSdk
        SpoofDetected = $spoofDetected
    }
}
