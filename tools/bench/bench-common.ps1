<#
.SYNOPSIS
    Shared PowerShell 5.1+ helpers for the DriveDeck OS 3.0.4 on-bench ADB toolkit
    targeting AutoChips AC8259SV / YT5760B (Android 9 Pie core spoofing Android 10 / SDK 29).
.EXAMPLE
    . (Join-Path $PSScriptRoot "bench-common.ps1")
#>

$script:BenchSourceDir = $PSScriptRoot

function Get-BenchPathSet {
    param(
        [string]$BenchDir = $PSScriptRoot
    )
    $locPath = (Get-Location).ProviderPath
    if ([string]::IsNullOrWhiteSpace($locPath)) {
        $locPath = (Get-Location).Path
    }
    $benchCandidate = if ([System.IO.Path]::IsPathRooted($BenchDir)) {
        $BenchDir
    } else {
        Join-Path $locPath $BenchDir
    }
    $resolvedBench = [System.IO.Path]::GetFullPath($benchCandidate)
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
Set-Alias -Name Get-BenchPaths -Value Get-BenchPathSet

function Get-BenchTimestamp {
    return (Get-Date).ToString("yyyyMMdd-HHmmss", [System.Globalization.CultureInfo]::InvariantCulture)
}

function Assert-SafeLocalFilePath {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$Path
    )
    if ([string]::IsNullOrWhiteSpace($Path)) {
        throw "Unsafe local file path: path cannot be empty."
    }
    if ($Path -match '[\x00-\x1F\x7F]') {
        throw "Unsafe local file path: control characters are not allowed."
    }
    $trimmed = $Path.Trim()
    while ($trimmed.Length -ge 2 -and $trimmed.StartsWith('"') -and $trimmed.EndsWith('"')) {
        $trimmed = $trimmed.Substring(1, $trimmed.Length - 2).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($trimmed)) {
        throw "Unsafe local file path: path cannot be empty."
    }
    if ($trimmed.IndexOf('"') -ge 0) {
        throw ("Unsafe local file path '{0}': embedded or unbalanced double quotes are not allowed." -f $Path)
    }
    if ($trimmed -match '^[\\/]{2}') {
        throw ("Unsafe local file path '{0}': UNC and device namespace paths are not allowed." -f $Path)
    }
    if ($trimmed -match '^[A-Za-z]:(?![\\/])') {
        throw ("Unsafe local file path '{0}': drive-relative paths are not allowed." -f $Path)
    }
    $afterDrive = if ($trimmed -match '^[A-Za-z]:') { $trimmed.Substring(2) } else { $trimmed }
    if ($afterDrive.IndexOf(':') -ge 0) {
        throw ("Unsafe local file path '{0}': alternate data streams or embedded colons are not allowed." -f $Path)
    }

    $assertNoReservedDeviceSegment = {
        param([string]$SegmentText)
        foreach ($rawSeg in ($SegmentText -split '[\\/]')) {
            if ([string]::IsNullOrEmpty($rawSeg)) { continue }
            $baseSeg = ($rawSeg -split '\.', 2)[0].TrimEnd(' ')
            if ($baseSeg -match '^(?i)(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])\z') {
                throw ("Unsafe local file path '{0}': reserved Windows DOS device name '{1}' is not allowed." -f $Path, $rawSeg)
            }
        }
    }
    & $assertNoReservedDeviceSegment $afterDrive

    $locPath = (Get-Location).ProviderPath
    if ([string]::IsNullOrWhiteSpace($locPath)) {
        $locPath = (Get-Location).Path
    }
    try {
        if ($trimmed -match '^[A-Za-z]:[\\/]') {
            $resolved = [System.IO.Path]::GetFullPath($trimmed)
        } elseif ($trimmed -match '^[\\/]') {
            $psRoot = [System.IO.Path]::GetPathRoot($locPath)
            $resolved = [System.IO.Path]::GetFullPath((Join-Path $psRoot $trimmed.TrimStart('\', '/')))
        } else {
            $resolved = [System.IO.Path]::GetFullPath((Join-Path $locPath $trimmed))
        }
    } catch {
        throw ("Unsafe local file path '{0}': failed to normalize path ({1})." -f $Path, $_.Exception.Message)
    }

    if ($resolved -match '^[\\/]{2}' -or $resolved -notmatch '^[A-Za-z]:\\') {
        throw ("Unsafe local file path '{0}': resolved path '{1}' is not a standard local drive path." -f $Path, $resolved)
    }

    $resolvedAfterRoot = $resolved.Substring(2)
    & $assertNoReservedDeviceSegment $resolvedAfterRoot

    $curCheck = $resolved
    while (-not [string]::IsNullOrWhiteSpace($curCheck)) {
        if ([System.IO.File]::Exists($curCheck) -or [System.IO.Directory]::Exists($curCheck)) {
            try {
                $attrs = [System.IO.File]::GetAttributes($curCheck)
            } catch {
                throw ("Unsafe local file path '{0}': unable to inspect attributes at '{1}' ({2})." -f $Path, $curCheck, $_.Exception.Message)
            }
            if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                throw ("Unsafe local file path '{0}': reparse points / symlinks are not allowed (detected at '{1}')." -f $Path, $curCheck)
            }
        }
        $parentCheck = [System.IO.Path]::GetDirectoryName($curCheck)
        if ([string]::IsNullOrWhiteSpace($parentCheck) -or ($parentCheck -eq $curCheck)) {
            break
        }
        $curCheck = $parentCheck
    }
    return $resolved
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
    $candidate = Join-Path $parentFull $BaseName
    $suffix = 1
    while (Test-Path -LiteralPath $candidate) {
        $candidate = Join-Path $parentFull ("{0}_{1:D2}" -f $BaseName, $suffix)
        $suffix++
    }
    $resolved = Assert-SafeLocalFilePath -Path $candidate
    if ($PSCmdlet.ShouldProcess($resolved, "Create unique bench directory")) {
        [System.IO.Directory]::CreateDirectory($resolved) | Out-Null
    }
    return $resolved
}

function Save-Utf8File {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [AllowEmptyString()][AllowNull()][string]$Content,
        [switch]$Atomic
    )
    $fullPath = Assert-SafeLocalFilePath -Path $Path
    $parent = Split-Path -Parent $fullPath
    if ($parent -and (-not (Test-Path -LiteralPath $parent))) {
        [System.IO.Directory]::CreateDirectory($parent) | Out-Null
    }
    $text = if ($null -eq $Content) { "" } else { $Content }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    if (-not $Atomic) {
        [System.IO.File]::WriteAllText($fullPath, $text, $utf8NoBom)
        return
    }
    $tmpPath = "{0}.{1}.{2}.tmp" -f $fullPath, $PID, ([guid]::NewGuid().ToString('N'))
    $bytes = $utf8NoBom.GetBytes($text)
    try {
        $fs = New-Object System.IO.FileStream($tmpPath, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
        try {
            if ($bytes.Length -gt 0) {
                $fs.Write($bytes, 0, $bytes.Length)
            }
            $fs.Flush($true)
        }
        finally {
            $fs.Dispose()
        }
        $maxAttempts = 3
        for ($attempt = 1; $attempt -le $maxAttempts; $attempt++) {
            try {
                if (Test-Path -LiteralPath $fullPath -PathType Leaf) {
                    [void](Assert-SafeLocalFilePath -Path $fullPath)
                    [System.IO.File]::Replace($tmpPath, $fullPath, [NullString]::Value)
                } else {
                    try {
                        [System.IO.File]::Move($tmpPath, $fullPath)
                    } catch [System.IO.IOException] {
                        if (Test-Path -LiteralPath $fullPath -PathType Leaf) {
                            [void](Assert-SafeLocalFilePath -Path $fullPath)
                            [System.IO.File]::Replace($tmpPath, $fullPath, [NullString]::Value)
                        } else {
                            throw
                        }
                    }
                }
                break
            } catch [System.IO.IOException], [System.UnauthorizedAccessException] {
                if ($attempt -ge $maxAttempts) {
                    throw
                }
                Start-Sleep -Milliseconds 100
            }
        }
    }
    catch {
        if (Test-Path -LiteralPath $tmpPath -PathType Leaf) {
            try {
                [System.IO.File]::Delete($tmpPath)
            } catch {
                Write-Verbose ("Failed to remove temp file '{0}': {1}" -f $tmpPath, $_.Exception.Message)
            }
        }
        throw
    }
}

function Format-WinArg {
    param(
        [AllowEmptyString()][AllowNull()][string]$Arg
    )
    if ($null -ne $Arg -and $Arg.IndexOf([char]0) -ge 0) {
        throw "Format-WinArg: argument contains embedded NUL character."
    }
    if ($null -eq $Arg -or $Arg.Length -eq 0) {
        return '""'
    }
    if ($Arg -notmatch '[\s"]') {
        return $Arg
    }
    $escaped = [System.Text.RegularExpressions.Regex]::Replace($Arg, '(\\*)"', '$1$1\"')
    $escaped = [System.Text.RegularExpressions.Regex]::Replace($escaped, '(\\+)\z', '$1$1')
    return '"' + $escaped + '"'
}

function Format-PosixSingleQuoted {
    param(
        [AllowEmptyString()][AllowNull()][string]$Value
    )
    if ($null -ne $Value -and $Value.IndexOf([char]0) -ge 0) {
        throw "Format-PosixSingleQuoted: value contains embedded NUL character."
    }
    if ($null -eq $Value -or $Value.Length -eq 0) {
        return "''"
    }
    return "'" + ($Value.Replace("'", "'\''")) + "'"
}

function Format-PsSingleQuoted {
    param(
        [AllowEmptyString()][AllowNull()][string]$Value
    )
    if ($null -ne $Value -and $Value.IndexOf([char]0) -ge 0) {
        throw "Format-PsSingleQuoted: value contains embedded NUL character."
    }
    if ($null -eq $Value -or $Value.Length -eq 0) {
        return "''"
    }
    $escaped = [System.Text.RegularExpressions.Regex]::Replace($Value, "['\u2018\u2019\u201A\u201B]", '$&$&')
    return "'" + $escaped + "'"
}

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

    $locPath = (Get-Location).ProviderPath
    if ([string]::IsNullOrWhiteSpace($locPath)) {
        $locPath = (Get-Location).Path
    }
    $resolvedBenchDir = if ([System.IO.Path]::IsPathRooted($BenchDir)) {
        Assert-SafeLocalFilePath -Path $BenchDir
    } else {
        Assert-SafeLocalFilePath -Path (Join-Path $locPath $BenchDir)
    }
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
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false, $false)
    $rawText = [System.IO.File]::ReadAllText($safePath, $utf8NoBom)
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
    $locPath = (Get-Location).ProviderPath
    if ([string]::IsNullOrWhiteSpace($locPath)) {
        $locPath = (Get-Location).Path
    }
    $resolvedBenchDir = if ([System.IO.Path]::IsPathRooted($BenchDir)) {
        Assert-SafeLocalFilePath -Path $BenchDir
    } else {
        Assert-SafeLocalFilePath -Path (Join-Path $locPath $BenchDir)
    }

    $candidates = New-Object System.Collections.Generic.List[string]
    $seen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)

    $addCandidate = {
        param([string]$CandidatePath)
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

    & $addCandidate (Join-Path $resolvedBenchDir "..\..\.android-sdk\platform-tools\adb.exe")
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
        & $addCandidate (Join-Path $env:ANDROID_HOME.Trim().Trim('"') "platform-tools\adb.exe")
    }
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) {
        & $addCandidate (Join-Path $env:ANDROID_SDK_ROOT.Trim().Trim('"') "platform-tools\adb.exe")
    }
    try {
        $repoRoot = [System.IO.Path]::GetFullPath((Join-Path $resolvedBenchDir "..\.."))
        $localPropsPath = Join-Path $repoRoot "local.properties"
        $unescapedSdk = Get-BenchJavaPropertiesValue -FilePath $localPropsPath -Key "sdk.dir"
        if (-not [string]::IsNullOrWhiteSpace($unescapedSdk)) {
            $cleanSdk = $unescapedSdk.Trim().Trim('"')
            if (-not [string]::IsNullOrWhiteSpace($cleanSdk)) {
                & $addCandidate (Join-Path $cleanSdk "platform-tools\adb.exe")
            }
        }
    } catch {
        Write-Verbose ("Skipping local.properties sdk.dir lookup: {0}" -f $_.Exception.Message)
    }
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        & $addCandidate (Join-Path $env:LOCALAPPDATA.Trim().Trim('"') "Android\Sdk\platform-tools\adb.exe")
    }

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

function Invoke-Adb {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [string]$Serial = "",
        [Parameter(Mandatory = $true)][AllowEmptyString()][string[]]$Arguments,
        [ValidateRange(1, 3600)][int]$TimeoutSec = 120,
        [switch]$AllowNonZero
    )
    if ([string]::IsNullOrWhiteSpace($AdbPath) -or ($AdbPath -match '[\x00-\x1F\x7F]')) {
        throw "Invoke-Adb: AdbPath is empty or contains control characters."
    }
    if (($AdbPath.Trim() -replace '[\s.]+$', '') -match '(?i)\.(?:bat|cmd)\z') {
        throw ("HARD SAFETY BLOCK: Refusing to invoke batch shim '{0}' via Invoke-Adb (cmd.exe injection guard)." -f $AdbPath)
    }
    if ($null -ne $Serial -and $Serial.IndexOf([char]0) -ge 0) {
        throw "Invoke-Adb: Serial contains embedded NUL character."
    }
    if ($null -ne $Serial -and ($Serial -match '[\r\n]')) {
        throw "Invoke-Adb: Serial contains newline characters (CR/LF)."
    }
    foreach ($argItem in $Arguments) {
        if ($null -ne $argItem -and $argItem.IndexOf([char]0) -ge 0) {
            throw "Invoke-Adb: Arguments contain embedded NUL character."
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $trimmedSerial = $Serial.Trim()
        if (Test-ForbiddenAdbSerial -CandidateSerial $trimmedSerial) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB against forbidden target '{0}'." -f $trimmedSerial)
        }
    }

    # Inspect ADB global options (-s, -t, -e, -d, -H, -L, -P) and connect/pair targets before spawning any process
    $hasExplicitSerialArg = $false
    $explicitSerialArgCount = 0
    $subcommand = ""
    for ($argIdx = 0; $argIdx -lt $Arguments.Count; $argIdx++) {
        $tok = if ($null -eq $Arguments[$argIdx]) { "" } else { $Arguments[$argIdx].Trim() }
        if ($tok -eq "-s") {
            if (($argIdx + 1) -ge $Arguments.Count) {
                throw "HARD SAFETY BLOCK: Missing serial value after ADB global flag '-s'."
            }
            $targetArg = $Arguments[$argIdx + 1]
            if ([string]::IsNullOrWhiteSpace($targetArg)) {
                throw "HARD SAFETY BLOCK: Blank or whitespace serial value after ADB global flag '-s' is not allowed."
            }
            if (-not [string]::IsNullOrWhiteSpace($Serial)) {
                throw ("HARD SAFETY BLOCK: Conflicting serial targeting — cannot combine -Serial '{0}' with '-s {1}' in Arguments." -f $Serial.Trim(), $targetArg)
            }
            $explicitSerialArgCount++
            if ($explicitSerialArgCount -gt 1) {
                throw ("HARD SAFETY BLOCK: Duplicate '-s' serial flag in ADB Arguments ('{0}') is not allowed." -f $targetArg)
            }
            if (Test-ForbiddenAdbSerial -CandidateSerial $targetArg) {
                throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with forbidden -s target '{0}'." -f $targetArg)
            }
            $hasExplicitSerialArg = $true
            $argIdx++
            continue
        }
        if ($tok.Length -gt 2 -and $tok.StartsWith("-s", [System.StringComparison]::OrdinalIgnoreCase)) {
            $targetArg = $tok.Substring(2)
            if ([string]::IsNullOrWhiteSpace($targetArg)) {
                throw "HARD SAFETY BLOCK: Blank or whitespace serial value in ADB global flag '-s' is not allowed."
            }
            if (-not [string]::IsNullOrWhiteSpace($Serial)) {
                throw ("HARD SAFETY BLOCK: Conflicting serial targeting — cannot combine -Serial '{0}' with '{1}' in Arguments." -f $Serial.Trim(), $tok)
            }
            $explicitSerialArgCount++
            if ($explicitSerialArgCount -gt 1) {
                throw ("HARD SAFETY BLOCK: Duplicate '-s' serial flag in ADB Arguments ('{0}') is not allowed." -f $tok)
            }
            if (Test-ForbiddenAdbSerial -CandidateSerial $targetArg) {
                throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with forbidden -s target '{0}'." -f $targetArg)
            }
            $hasExplicitSerialArg = $true
            continue
        }
        if (($tok -eq "-t") -or ($tok.Length -gt 2 -and $tok.StartsWith("-t", [System.StringComparison]::OrdinalIgnoreCase))) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with global transport-id flag '{0}' (use explicit -Serial instead)." -f $tok)
        }
        if ($tok -eq "-e" -or $tok -eq "-d") {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with implicit-target global flag '{0}' (use explicit -Serial instead)." -f $tok)
        }
        if ($tok -ceq "-H" -or $tok -ceq "-L") {
            if (($argIdx + 1) -ge $Arguments.Count) {
                throw ("HARD SAFETY BLOCK: Missing value after ADB global flag '{0}'." -f $tok)
            }
            $hostArg = $Arguments[$argIdx + 1]
            if ([string]::IsNullOrWhiteSpace($hostArg)) {
                throw ("HARD SAFETY BLOCK: Blank value after ADB global flag '{0}'." -f $tok)
            }
            if (Test-ForbiddenAdbSerial -CandidateSerial $hostArg) {
                throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with forbidden {0} target '{1}'." -f $tok, $hostArg)
            }
            $argIdx++
            continue
        }
        if ($tok.Length -gt 2 -and ($tok.StartsWith("-H", [System.StringComparison]::Ordinal) -or $tok.StartsWith("-L", [System.StringComparison]::Ordinal))) {
            $flagName = $tok.Substring(0, 2)
            $hostArg = $tok.Substring(2)
            if ([string]::IsNullOrWhiteSpace($hostArg)) {
                throw ("HARD SAFETY BLOCK: Blank value in ADB global flag '{0}'." -f $flagName)
            }
            if (Test-ForbiddenAdbSerial -CandidateSerial $hostArg) {
                throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with forbidden {0} target '{1}'." -f $flagName, $hostArg)
            }
            continue
        }
        if ($tok -ceq "-P") {
            if (($argIdx + 1) -ge $Arguments.Count) {
                throw "HARD SAFETY BLOCK: Missing port value after ADB global flag '-P'."
            }
            $portArg = if ($null -eq $Arguments[$argIdx + 1]) { "" } else { $Arguments[$argIdx + 1].Trim() }
            [int]$parsedPort = 0
            if ((-not ($portArg -match '^\d+\z')) -or
                (-not [int]::TryParse($portArg, [System.Globalization.NumberStyles]::None, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$parsedPort)) -or
                $parsedPort -lt 1 -or $parsedPort -gt 65535) {
                throw ("HARD SAFETY BLOCK: Invalid port value '{0}' after ADB global flag '-P'." -f $portArg)
            }
            $argIdx++
            continue
        }
        if ($tok.Length -gt 2 -and $tok.StartsWith("-P", [System.StringComparison]::Ordinal)) {
            $portArg = $tok.Substring(2)
            [int]$parsedPort = 0
            if ((-not ($portArg -match '^\d+\z')) -or
                (-not [int]::TryParse($portArg, [System.Globalization.NumberStyles]::None, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$parsedPort)) -or
                $parsedPort -lt 1 -or $parsedPort -gt 65535) {
                throw ("HARD SAFETY BLOCK: Invalid port value '{0}' in ADB global flag '-P'." -f $portArg)
            }
            continue
        }
        if ($tok -ceq "-a") {
            continue
        }
        if ($tok.StartsWith("-")) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with unsupported or clustered global flag '{0}'." -f $tok)
        }
        $subcommand = $tok.ToLowerInvariant()
        if ($subcommand -eq "connect" -or $subcommand -eq "pair") {
            $nextIdx = $argIdx + 1
            if ($nextIdx -lt $Arguments.Count -and $Arguments[$nextIdx] -eq "--") {
                $nextIdx++
            }
            if ($nextIdx -lt $Arguments.Count) {
                $targetArg = $Arguments[$nextIdx]
                if (Test-ForbiddenAdbSerial -CandidateSerial $targetArg) {
                    throw ("HARD SAFETY BLOCK: Refusing to invoke 'adb {0}' against forbidden target '{1}'." -f $subcommand, $targetArg)
                }
            }
        }
        break
    }

    $hostOnlySubcommands = @("devices", "start-server", "kill-server", "version", "help", "connect", "pair", "disconnect", "mdns")
    if ([string]::IsNullOrWhiteSpace($Serial) -and (-not $hasExplicitSerialArg) -and ($subcommand -notin $hostOnlySubcommands)) {
        $envSerial = if ($null -eq $env:ANDROID_SERIAL) { "" } else { $env:ANDROID_SERIAL.Trim() }
        if ([string]::IsNullOrWhiteSpace($envSerial)) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB subcommand '{0}' without explicit -Serial, -s <serial>, or allowed ANDROID_SERIAL." -f $subcommand)
        }
        if (Test-ForbiddenAdbSerial -CandidateSerial $envSerial) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB while ANDROID_SERIAL targets forbidden device '{0}'." -f $envSerial)
        }
    }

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
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    $procStarted = $false
    $stdOutTask = $null
    $stdErrTask = $null
    $outSb = New-Object System.Text.StringBuilder
    $errSb = New-Object System.Text.StringBuilder
    $outBuf = New-Object char[] 4096
    $errBuf = New-Object char[] 4096
    $outEof = $false
    $errEof = $false
    $streamDrainTimedOut = $false
    $exitCode = -1
    $stdOut = ""
    $stdErr = ""

    try {
        [void]$proc.Start()
        $procStarted = $true
        try {
            $proc.StandardInput.Close()
        } catch {
            Write-Verbose ("Closing redirected ADB stdin failed: {0}" -f $_.Exception.Message)
        }

        $outReader = $proc.StandardOutput
        $errReader = $proc.StandardError
        $stdOutTask = $outReader.ReadAsync($outBuf, 0, $outBuf.Length)
        $stdErrTask = $errReader.ReadAsync($errBuf, 0, $errBuf.Length)

        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $timeoutMs = [long]$TimeoutSec * 1000L
        $postExitDrainMs = 2000L
        $exitedAtMs = -1L

        while ($true) {
            while ((-not $outEof) -and ($null -ne $stdOutTask) -and $stdOutTask.IsCompleted) {
                if ($stdOutTask.IsFaulted -or $stdOutTask.IsCanceled) {
                    $null = $stdOutTask.Exception
                    $outEof = $true
                    $stdOutTask = $null
                } else {
                    $nOut = $stdOutTask.Result
                    if ($nOut -gt 0) {
                        [void]$outSb.Append($outBuf, 0, $nOut)
                        $stdOutTask = $outReader.ReadAsync($outBuf, 0, $outBuf.Length)
                    } else {
                        $outEof = $true
                        $stdOutTask = $null
                    }
                }
            }
            while ((-not $errEof) -and ($null -ne $stdErrTask) -and $stdErrTask.IsCompleted) {
                if ($stdErrTask.IsFaulted -or $stdErrTask.IsCanceled) {
                    $null = $stdErrTask.Exception
                    $errEof = $true
                    $stdErrTask = $null
                } else {
                    $nErr = $stdErrTask.Result
                    if ($nErr -gt 0) {
                        [void]$errSb.Append($errBuf, 0, $nErr)
                        $stdErrTask = $errReader.ReadAsync($errBuf, 0, $errBuf.Length)
                    } else {
                        $errEof = $true
                        $stdErrTask = $null
                    }
                }
            }

            $hasExited = $proc.HasExited
            if ($hasExited -and $outEof -and $errEof) {
                break
            }

            $elapsed = $sw.ElapsedMilliseconds
            if (-not $hasExited) {
                if ($elapsed -ge $timeoutMs) {
                    try {
                        $proc.Kill()
                        [void]$proc.WaitForExit(2000)
                    } catch {
                        Write-Verbose ("Failed to kill/wait timed-out ADB process: {0}" -f $_.Exception.Message)
                    }
                    try { $outReader.Close() } catch { Write-Verbose ("Closing stdout on timeout: {0}" -f $_.Exception.Message) }
                    try { $errReader.Close() } catch { Write-Verbose ("Closing stderr on timeout: {0}" -f $_.Exception.Message) }
                    if ($null -ne $stdOutTask) {
                        try { [void]$stdOutTask.Wait(1000) } catch { Write-Verbose ("Observing stdout task after timeout: {0}" -f $_.Exception.Message) }
                        try { $null = $stdOutTask.Exception } catch { Write-Verbose ("Observing stdout task exception: {0}" -f $_.Exception.Message) }
                        $stdOutTask = $null
                    }
                    if ($null -ne $stdErrTask) {
                        try { [void]$stdErrTask.Wait(1000) } catch { Write-Verbose ("Observing stderr task after timeout: {0}" -f $_.Exception.Message) }
                        try { $null = $stdErrTask.Exception } catch { Write-Verbose ("Observing stderr task exception: {0}" -f $_.Exception.Message) }
                        $stdErrTask = $null
                    }
                    throw ("ADB command timed out after {0}s: {1} {2}" -f $TimeoutSec, $AdbPath, $quotedArgs)
                }
                $waitStep = [int][Math]::Min(50L, [Math]::Max(1L, $timeoutMs - $elapsed))
            } else {
                if ($exitedAtMs -lt 0L) {
                    $exitedAtMs = $elapsed
                }
                $drainElapsed = $elapsed - $exitedAtMs
                if ($drainElapsed -ge $postExitDrainMs) {
                    $streamDrainTimedOut = $true
                    Write-Warning ("ADB stream reader did not reach EOF within {0}ms after process exit (stdoutEof={1}, stderrEof={2}; preserving captured output): {3}" -f $postExitDrainMs, $outEof, $errEof, $quotedArgs)
                    break
                }
                $waitStep = [int][Math]::Min(50L, [Math]::Max(1L, $postExitDrainMs - $drainElapsed))
            }

            $pendingTasks = New-Object 'System.Collections.Generic.List[System.Threading.Tasks.Task]'
            if ((-not $outEof) -and ($null -ne $stdOutTask)) { $pendingTasks.Add($stdOutTask) }
            if ((-not $errEof) -and ($null -ne $stdErrTask)) { $pendingTasks.Add($stdErrTask) }
            if ($pendingTasks.Count -gt 0) {
                try {
                    [void][System.Threading.Tasks.Task]::WaitAny($pendingTasks.ToArray(), $waitStep)
                } catch {
                    Write-Verbose ("WaitAny on ADB stream tasks returned exception: {0}" -f $_.Exception.Message)
                }
            } else {
                [void]$proc.WaitForExit($waitStep)
            }
        }

        [void]$proc.WaitForExit(1000)
        $exitCode = $proc.ExitCode
        $stdOut = $outSb.ToString()
        $stdErr = $errSb.ToString()
    }
    finally {
        if ($procStarted) {
            try {
                if (-not $proc.HasExited) {
                    $proc.Kill()
                    [void]$proc.WaitForExit(2000)
                }
            } catch {
                Write-Verbose ("Cleanup kill of ADB process failed: {0}" -f $_.Exception.Message)
            }
            try { $proc.StandardOutput.Close() } catch { Write-Verbose ("Closing ADB stdout in finally: {0}" -f $_.Exception.Message) }
            try { $proc.StandardError.Close() } catch { Write-Verbose ("Closing ADB stderr in finally: {0}" -f $_.Exception.Message) }
        }
        try {
            $proc.Dispose()
        } catch {
            Write-Verbose ("Disposing ADB process failed: {0}" -f $_.Exception.Message)
        }
        if ($null -ne $stdOutTask) {
            try { [void]$stdOutTask.Wait(250) } catch { Write-Verbose ("Observing stdout task in finally: {0}" -f $_.Exception.Message) }
            try { $null = $stdOutTask.Exception } catch { Write-Verbose ("Observing stdout exception in finally: {0}" -f $_.Exception.Message) }
        }
        if ($null -ne $stdErrTask) {
            try { [void]$stdErrTask.Wait(250) } catch { Write-Verbose ("Observing stderr task in finally: {0}" -f $_.Exception.Message) }
            try { $null = $stdErrTask.Exception } catch { Write-Verbose ("Observing stderr exception in finally: {0}" -f $_.Exception.Message) }
        }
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
        ExitCode            = $exitCode
        StdOut              = $normOut
        StdErr              = $normErr
        Combined            = $combined
        Lines               = $lines
        CommandLine         = ("{0} {1}" -f $AdbPath, $quotedArgs)
        StreamDrainTimedOut = $streamDrainTimedOut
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
        [ValidateRange(1, 3600)][int]$TimeoutSec = 120,
        [switch]$AllowNonZero
    )
    return Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("shell", $Command) -TimeoutSec $TimeoutSec -AllowNonZero:$AllowNonZero
}

function Test-ForbiddenAdbSerial {
    param([AllowEmptyString()][AllowNull()][string]$CandidateSerial)
    if ([string]::IsNullOrWhiteSpace($CandidateSerial)) { return $false }
    $raw = $CandidateSerial.Trim()

    $extractHostAndIps = {
        param([string]$InputVal, [bool]$AllowIntegerIp)
        $work = $InputVal.Trim()
        $exactList = New-Object System.Collections.Generic.List[string]
        $ipv4List = New-Object System.Collections.Generic.List[string]
        $ipv6List = New-Object System.Collections.Generic.List[string]

        $addExact = {
            param([string]$v)
            if (-not [string]::IsNullOrWhiteSpace($v)) {
                $exactList.Add($v)
            }
        }
        $addIpv4FromQuad = {
            param([string]$quad)
            if ([string]::IsNullOrWhiteSpace($quad)) { return }
            if ($quad -match '^(\d+)\.(\d+)\.(\d+)\.(\d+)\z') {
                [int]$o1 = 0; [int]$o2 = 0; [int]$o3 = 0; [int]$o4 = 0
                $inv = [System.Globalization.CultureInfo]::InvariantCulture
                $style = [System.Globalization.NumberStyles]::None
                if ([int]::TryParse($Matches[1], $style, $inv, [ref]$o1) -and
                    [int]::TryParse($Matches[2], $style, $inv, [ref]$o2) -and
                    [int]::TryParse($Matches[3], $style, $inv, [ref]$o3) -and
                    [int]::TryParse($Matches[4], $style, $inv, [ref]$o4) -and
                    $o1 -ge 0 -and $o1 -le 255 -and
                    $o2 -ge 0 -and $o2 -le 255 -and
                    $o3 -ge 0 -and $o3 -le 255 -and
                    $o4 -ge 0 -and $o4 -le 255) {
                    $ipv4List.Add(("{0}.{1}.{2}.{3}" -f $o1, $o2, $o3, $o4))
                }
            }
            [System.Net.IPAddress]$qIp = $null
            if ([System.Net.IPAddress]::TryParse($quad, [ref]$qIp) -and
                $qIp.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork) {
                $ipv4List.Add($qIp.ToString())
            }
        }
        $recordIpv6AndEmbedded = {
            param([System.Net.IPAddress]$ip6)
            $bytes = $ip6.GetAddressBytes()
            $canon6 = (New-Object System.Net.IPAddress -ArgumentList (, $bytes)).ToString()
            $ipv6List.Add($canon6)
            if ($ip6.IsIPv4MappedToIPv6) {
                $ipv4List.Add($ip6.MapToIPv4().ToString())
            }
            if ($bytes.Length -eq 16) {
                $first10Zero = $true
                for ($bi = 0; $bi -lt 10; $bi++) {
                    if ($bytes[$bi] -ne 0) { $first10Zero = $false; break }
                }
                if ($first10Zero) {
                    if ($bytes[10] -eq 0xFF -and $bytes[11] -eq 0xFF) {
                        $ipv4List.Add(("{0}.{1}.{2}.{3}" -f $bytes[12], $bytes[13], $bytes[14], $bytes[15]))
                    } elseif ($bytes[10] -eq 0 -and $bytes[11] -eq 0) {
                        if (-not ($bytes[12] -eq 0 -and $bytes[13] -eq 0 -and $bytes[14] -eq 0 -and ($bytes[15] -eq 0 -or $bytes[15] -eq 1))) {
                            $ipv4List.Add(("{0}.{1}.{2}.{3}" -f $bytes[12], $bytes[13], $bytes[14], $bytes[15]))
                        }
                    }
                }
                $first8Zero = $true
                for ($bi = 0; $bi -lt 8; $bi++) {
                    if ($bytes[$bi] -ne 0) { $first8Zero = $false; break }
                }
                if ($first8Zero -and $bytes[8] -eq 0xFF -and $bytes[9] -eq 0xFF -and $bytes[10] -eq 0 -and $bytes[11] -eq 0) {
                    $ipv4List.Add(("{0}.{1}.{2}.{3}" -f $bytes[12], $bytes[13], $bytes[14], $bytes[15]))
                }
            }
        }

        & $addExact $work
        while ($work -match '^(?i)(?:tcp|tls):(.*)$') {
            $work = $Matches[1].Trim()
            & $addExact $work
        }

        $hostPart = $work
        if ($work -match '^\[([^\]]+)\](?::[^\s]*)?\z') {
            $hostPart = $Matches[1].Trim()
            & $addExact $hostPart
        } elseif ($work -match '^([^:]+):[^:\s]*\z') {
            $hostPart = $Matches[1].Trim()
            & $addExact $hostPart
        }

        if ($hostPart -match '^([^%]+)%[^%\]]*\z') {
            $hostPart = $Matches[1].Trim()
            & $addExact $hostPart
        }

        $trimmedDots = $hostPart.TrimEnd('.')
        if ($trimmedDots -ne $hostPart) {
            $hostPart = $trimmedDots
            & $addExact $hostPart
        }

        $numericCandidate = $hostPart
        if ($hostPart -match '^\+([0-9].*)\z') {
            $numericCandidate = $Matches[1]
            & $addExact $numericCandidate
        }

        if (-not [string]::IsNullOrWhiteSpace($numericCandidate)) {
            $tryParseAllowed = $AllowIntegerIp -or ($numericCandidate -match '[.:]') -or ($numericCandidate -match '^0[xX]')
            if ($tryParseAllowed) {
                [System.Net.IPAddress]$parsedIp = $null
                if ([System.Net.IPAddress]::TryParse($numericCandidate, [ref]$parsedIp)) {
                    if ($parsedIp.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetworkV6) {
                        & $recordIpv6AndEmbedded $parsedIp
                    } elseif ($parsedIp.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork) {
                        $ipv4List.Add($parsedIp.ToString())
                    }
                }
            }
            if ($numericCandidate -match '^\d+\.\d+\.\d+\.\d+\z') {
                & $addIpv4FromQuad $numericCandidate
            }

            if ($numericCandidate -match '^(.*:)(\d+\.\d+\.\d+\.\d+)\z') {
                $v6Prefix = $Matches[1]
                $embeddedQuad = $Matches[2]
                [System.Net.IPAddress]$probeV6 = $null
                if ([System.Net.IPAddress]::TryParse(($v6Prefix + "1.2.3.4"), [ref]$probeV6) -and
                    $probeV6.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetworkV6) {
                    $pb = $probeV6.GetAddressBytes()
                    $f10 = ($pb[0] -eq 0 -and $pb[1] -eq 0 -and $pb[2] -eq 0 -and $pb[3] -eq 0 -and $pb[4] -eq 0 -and $pb[5] -eq 0 -and $pb[6] -eq 0 -and $pb[7] -eq 0 -and $pb[8] -eq 0 -and $pb[9] -eq 0)
                    $f8 = ($pb[0] -eq 0 -and $pb[1] -eq 0 -and $pb[2] -eq 0 -and $pb[3] -eq 0 -and $pb[4] -eq 0 -and $pb[5] -eq 0 -and $pb[6] -eq 0 -and $pb[7] -eq 0)
                    $isMapped = $f10 -and ($pb[10] -eq 0xFF) -and ($pb[11] -eq 0xFF)
                    $isCompat = $f10 -and ($pb[10] -eq 0) -and ($pb[11] -eq 0)
                    $isSiit = $f8 -and ($pb[8] -eq 0xFF) -and ($pb[9] -eq 0xFF) -and ($pb[10] -eq 0) -and ($pb[11] -eq 0)
                    if ($isMapped -or $isCompat -or $isSiit) {
                        & $addIpv4FromQuad $embeddedQuad
                    }
                }
            }
        }
        return [PSCustomObject]@{ Exact = $exactList; Ipv4 = $ipv4List; Ipv6 = $ipv6List }
    }

    $blockedExact = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    $blockedIpv4 = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    $blockedIpv6 = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)

    if (-not [string]::IsNullOrWhiteSpace($env:DRIVEDECK_BLOCKED_ADB_SERIALS)) {
        foreach ($entry in ($env:DRIVEDECK_BLOCKED_ADB_SERIALS -split '[,;\s]+')) {
            $e = $entry.Trim()
            if ([string]::IsNullOrWhiteSpace($e)) { continue }
            $parsedEntry = & $extractHostAndIps $e $false
            foreach ($exItem in $parsedEntry.Exact) {
                [void]$blockedExact.Add($exItem)
            }
            foreach ($ip in $parsedEntry.Ipv4) {
                [void]$blockedIpv4.Add($ip)
            }
            foreach ($ip6 in $parsedEntry.Ipv6) {
                [void]$blockedIpv6.Add($ip6)
            }
        }
    }

    $cand = & $extractHostAndIps $raw $true
    foreach ($ex in $cand.Exact) {
        if ($blockedExact.Contains($ex)) {
            return $true
        }
    }
    foreach ($ip in $cand.Ipv4) {
        if ($blockedIpv4.Contains($ip)) {
            return $true
        }
    }
    foreach ($ip6 in $cand.Ipv6) {
        if ($blockedIpv6.Contains($ip6)) {
            return $true
        }
    }
    return $false
}

function Test-TcpAdbSerial {
    param([AllowEmptyString()][AllowNull()][string]$CandidateSerial)
    if ([string]::IsNullOrWhiteSpace($CandidateSerial)) { return $false }
    $t = $CandidateSerial.Trim()
    if ($t -match '^(?i)(?:tcp|tls):') { return $true }
    if ($t -match '^\[[^\]]+\]:\d+\z') { return $true }
    if ($t -match '^[A-Za-z0-9._-]+:\d+\z') { return $true }
    if ($t -match '(?i)\._adb(?:-tls-(?:connect|pairing))?\._tcp(?:\.local)?\.?\z') { return $true }
    if ($t.Contains(":")) {
        $v6Cand = if ($t -match '^([^%]+)%[^%\]]*\z') { $Matches[1] } else { $t }
        [System.Net.IPAddress]$parsedIp = $null
        if ([System.Net.IPAddress]::TryParse($v6Cand, [ref]$parsedIp) -and
            $parsedIp.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetworkV6) {
            return $true
        }
    }
    return $false
}

function Test-EmulatorAdbSerial {
    param([AllowEmptyString()][AllowNull()][string]$CandidateSerial)
    if ([string]::IsNullOrWhiteSpace($CandidateSerial)) { return $false }
    return ($CandidateSerial.Trim() -match '(?i)^emulator-\d+\z')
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
    return $result.ToArray()
}
Set-Alias -Name Parse-PackageListLines -Value ConvertFrom-PackageListOutput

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
    return (ConvertFrom-PackageListOutput -Lines $res.Lines)
}
Set-Alias -Name Get-DevicePackages -Value Get-DevicePackageList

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

function Test-AdbShellMutationSucceeded {
    param(
        [Parameter(Mandatory = $true)][object]$Result
    )
    if ($Result.ExitCode -ne 0) {
        return $false
    }
    $stdErrProp = $Result.PSObject.Properties['StdErr']
    if ($null -ne $stdErrProp -and (-not [string]::IsNullOrWhiteSpace([string]$stdErrProp.Value))) {
        return $false
    }
    if ($Result.Combined -match '(?mi)(SecurityException|Permission Denial|Operation not allowed|Can''t find service:|Unknown permission|Unknown (?:command|package)|No such package|^\s*(?:Error|Failure|Failed|Exception|Invalid|Bad|Usage:)\b)') {
        return $false
    }
    return $true
}
Set-Alias -Name Test-SettingsMutationSucceeded -Value Test-AdbShellMutationSucceeded
Set-Alias -Name Test-InstallAdbCommandSucceeded -Value Test-AdbShellMutationSucceeded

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

function Get-AndroidSettingValue {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][ValidateSet("system", "global", "secure")][string]$Namespace,
        [Parameter(Mandatory = $true)][string]$Key,
        [switch]$ThrowOnError
    )
    if ([string]::IsNullOrWhiteSpace($Key) -or $Key.TrimStart().StartsWith("-") -or ($Key -match '[\x00-\x1F\x7F]')) {
        throw ("Get-AndroidSettingValue: invalid setting key '{0}'." -f $Key)
    }
    $quotedKey = Format-PosixSingleQuoted -Value $Key
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("settings get {0} {1}" -f $Namespace, $quotedKey) -TimeoutSec 30 -AllowNonZero
    $errPattern = '(?mi)(Can''t find service:|SecurityException|Permission Denial|^\s*Error:|Exception|^\s*Invalid\b|^\s*Bad\b|^\s*Usage:|Unknown (?:command|package)|No such package|^\s*Failed\b)'
    $hasStdErr = -not [string]::IsNullOrWhiteSpace($res.StdErr)
    $hasErrorText = ($res.Combined -match $errPattern)
    if ($res.ExitCode -ne 0 -or $hasStdErr -or $hasErrorText) {
        if ($ThrowOnError) {
            throw ("Failed to read Android setting '{0}/{1}' (exit {2}): {3}" -f $Namespace, $Key, $res.ExitCode, $res.Combined.Trim())
        }
        return $null
    }
    return $res.StdOut.Trim()
}

function Get-AndroidSettingsBatch {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][object[]]$Specs,
        [switch]$ThrowOnError
    )
    $results = @{}
    if ($null -eq $Specs -or $Specs.Count -eq 0) { return $results }
    $parts = New-Object System.Collections.Generic.List[string]
    $expectedKeys = New-Object System.Collections.Generic.List[string]
    foreach ($sp in $Specs) {
        $ns = [string]$sp.Namespace
        $ky = [string]$sp.Key
        if ($ns -notin @("system", "global", "secure")) {
            throw ("Get-AndroidSettingsBatch: invalid namespace '{0}'." -f $ns)
        }
        if ([string]::IsNullOrWhiteSpace($ky) -or $ky.TrimStart().StartsWith("-") -or ($ky -match '[\x00-\x1F\x7F]')) {
            throw ("Get-AndroidSettingsBatch: invalid setting key '{0}'." -f $ky)
        }
        $id = "{0}/{1}" -f $ns, $ky
        $expectedKeys.Add($id)
        $qKey = Format-PosixSingleQuoted -Value $ky
        $parts.Add(("printf '__DD_SET__%s=' '{0}'; settings get {1} {2}; echo ''" -f $id, $ns, $qKey))
    }
    $batchCmd = $parts -join "; "
    $batchRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $batchCmd -TimeoutSec 45 -AllowNonZero
    $errPattern = '(?mi)(Can''t find service:|SecurityException|Permission Denial|^\s*Error:|Exception|^\s*Invalid\b|^\s*Bad\b|^\s*Usage:|Unknown (?:command|package)|No such package|^\s*Failed\b)'
    $parsedCount = 0
    if ($null -ne $batchRes -and $batchRes.ExitCode -eq 0 -and [string]::IsNullOrWhiteSpace($batchRes.StdErr) -and (-not ($batchRes.Combined -match $errPattern))) {
        foreach ($line in @($batchRes.Lines)) {
            if ($null -ne $line -and $line -match '^__DD_SET__([^=]+)=(.*)$') {
                $results[$Matches[1]] = $Matches[2].Trim()
                $parsedCount++
            }
        }
    }
    if ($parsedCount -eq $expectedKeys.Count) {
        return $results
    }
    # Safe fallback to individual settings get calls (preserves compatibility with single-call harnesses/devices)
    $results.Clear()
    foreach ($sp in $Specs) {
        $id = "{0}/{1}" -f $sp.Namespace, $sp.Key
        $results[$id] = Get-AndroidSettingValue -AdbPath $AdbPath -Serial $Serial -Namespace $sp.Namespace -Key $sp.Key -ThrowOnError:$ThrowOnError
    }
    return $results
}

function Get-AndroidPropsBatch {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string[]]$PropNames
    )
    $results = @{}
    if ($null -eq $PropNames -or $PropNames.Count -eq 0) { return $results }
    $parts = New-Object System.Collections.Generic.List[string]
    foreach ($pn in $PropNames) {
        if ([string]::IsNullOrWhiteSpace($pn) -or $pn.TrimStart().StartsWith("-") -or ($pn -match '[\x00-\x1F\x7F]')) {
            throw ("Get-AndroidPropsBatch: invalid property name '{0}'." -f $pn)
        }
        $qProp = Format-PosixSingleQuoted -Value $pn
        $parts.Add(("printf '__DD_PROP__%s=' '{0}'; getprop {1}" -f $pn, $qProp))
    }
    $batchRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ($parts -join "; ") -TimeoutSec 25 -AllowNonZero
    $parsedCount = 0
    if ($null -ne $batchRes -and $batchRes.ExitCode -eq 0) {
        foreach ($line in @($batchRes.Lines)) {
            if ($null -ne $line -and $line -match '^__DD_PROP__([^=]+)=(.*)$') {
                $results[$Matches[1]] = $Matches[2].Trim()
                $parsedCount++
            }
        }
    }
    if ($parsedCount -eq $PropNames.Count) {
        return $results
    }
    $results.Clear()
    foreach ($pn in $PropNames) {
        $single = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("getprop {0}" -f $pn) -TimeoutSec 20 -AllowNonZero
        $results[$pn] = if ($null -ne $single -and $null -ne $single.StdOut) { $single.StdOut.Trim() } else { "" }
    }
    return $results
}

function Assert-SafeRemoteTempPath {
    param(
        [AllowEmptyString()][AllowNull()][string]$RemotePath
    )
    if ([string]::IsNullOrWhiteSpace($RemotePath)) {
        throw "Invalid remote temp path: path cannot be empty."
    }
    if ($RemotePath -match '[\x00-\x1F\x7F]') {
        throw "Invalid remote temp path: control characters are not allowed."
    }
    if (-not $RemotePath.StartsWith("/data/local/tmp/", [System.StringComparison]::Ordinal)) {
        throw ("Invalid remote temp path '{0}': must start with '/data/local/tmp/'." -f $RemotePath)
    }
    $rel = $RemotePath.Substring("/data/local/tmp/".Length)
    if ([string]::IsNullOrWhiteSpace($rel) -or
        $rel.Contains("/") -or
        $rel.Contains("\") -or
        $rel -eq "." -or
        $rel -eq ".." -or
        $rel.StartsWith("-")) {
        throw ("Invalid remote temp path '{0}': must be a flat single-segment filename under '/data/local/tmp/'." -f $RemotePath)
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

function Save-BinarySafeScreenshot {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$DestinationPath,
        [string]$RemoteTempPath = "/data/local/tmp/bench_screen.png"
    )
    Assert-SafeRemoteTempPath -RemotePath $RemoteTempPath
    $destFullPath = Assert-SafeLocalFilePath -Path $DestinationPath

    $ok = $false
    $errMsg = ""
    try {
        $parent = Split-Path -Parent $destFullPath
        if ($parent -and (-not (Test-Path -LiteralPath $parent))) {
            [System.IO.Directory]::CreateDirectory($parent) | Out-Null
        }
        if (Test-Path -LiteralPath $destFullPath -PathType Leaf) {
            [System.IO.File]::Delete($destFullPath)
        }
        # Always write to /data/local/tmp on device and pull binary file via adb pull
        # (avoids PowerShell 5.1 exec-out text/CRLF corruption of PNG bytes).
        [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("screencap -p {0}" -f (Format-PosixSingleQuoted $RemoteTempPath)) -TimeoutSec 45)
        [void](Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("pull", $RemoteTempPath, $destFullPath) -TimeoutSec 60)
        if (Test-Path -LiteralPath $destFullPath -PathType Leaf) {
            $fi = Get-Item -LiteralPath $destFullPath
            if ($fi.Length -ge 64) {
                $hdr = New-Object byte[] 16
                $trailer = New-Object byte[] 12
                $readHdr = 0
                $readTail = 0
                $fs = [System.IO.File]::OpenRead($destFullPath)
                try {
                    $readHdr = $fs.Read($hdr, 0, 16)
                    $fs.Seek($fi.Length - 12, [System.IO.SeekOrigin]::Begin) | Out-Null
                    $readTail = $fs.Read($trailer, 0, 12)
                }
                finally {
                    $fs.Dispose()
                }
                $isPngMagic = ($readHdr -eq 16 -and $hdr[0] -eq 0x89 -and $hdr[1] -eq 0x50 -and $hdr[2] -eq 0x4E -and $hdr[3] -eq 0x47 -and $hdr[4] -eq 0x0D -and $hdr[5] -eq 0x0A -and $hdr[6] -eq 0x1A -and $hdr[7] -eq 0x0A)
                $hasIhdr = ($readHdr -eq 16 -and $hdr[12] -eq 0x49 -and $hdr[13] -eq 0x48 -and $hdr[14] -eq 0x44 -and $hdr[15] -eq 0x52)
                $hasIend = ($readTail -eq 12 -and $trailer[0] -eq 0x00 -and $trailer[1] -eq 0x00 -and $trailer[2] -eq 0x00 -and $trailer[3] -eq 0x00 -and $trailer[4] -eq 0x49 -and $trailer[5] -eq 0x45 -and $trailer[6] -eq 0x4E -and $trailer[7] -eq 0x44 -and $trailer[8] -eq 0xAE -and $trailer[9] -eq 0x42 -and $trailer[10] -eq 0x60 -and $trailer[11] -eq 0x82)
                if (-not $isPngMagic) {
                    $errMsg = "Pulled screenshot failed PNG magic header validation."
                } elseif (-not $hasIhdr) {
                    $errMsg = "Pulled screenshot failed PNG IHDR chunk validation."
                } elseif (-not $hasIend) {
                    $errMsg = "Pulled screenshot failed PNG IEND trailer validation."
                } else {
                    $ok = $true
                }
                if (-not $ok) {
                    try {
                        [System.IO.File]::Delete($destFullPath)
                    } catch {
                        Write-Verbose ("Failed to delete invalid pulled screenshot '{0}': {1}" -f $destFullPath, $_.Exception.Message)
                    }
                }
            } else {
                $errMsg = "Pulled screenshot file is unexpectedly small ($($fi.Length) bytes)."
                try {
                    [System.IO.File]::Delete($destFullPath)
                } catch {
                    Write-Verbose ("Failed to delete tiny pulled screenshot '{0}': {1}" -f $destFullPath, $_.Exception.Message)
                }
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
        } catch {
            Write-Verbose ("Failed to clean remote screenshot '{0}': {1}" -f $RemoteTempPath, $_.Exception.Message)
        }
    }

    $sizeBytes = if (Test-Path -LiteralPath $destFullPath -PathType Leaf) { (Get-Item -LiteralPath $destFullPath).Length } else { 0 }
    return [PSCustomObject]@{
        Success   = $ok
        Path      = $destFullPath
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
    Assert-SafeRemoteTempPath -RemotePath $RemoteXmlPath
    $xmlFullPath = Assert-SafeLocalFilePath -Path $XmlDestinationPath
    $fallbackFullPath = Assert-SafeLocalFilePath -Path $ActivityTopFallbackPath

    $xmlOk = $false
    $lastErr = ""
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        try {
            $xmlParent = Split-Path -Parent $xmlFullPath
            if ($xmlParent -and (-not (Test-Path -LiteralPath $xmlParent))) {
                [System.IO.Directory]::CreateDirectory($xmlParent) | Out-Null
            }
            if (Test-Path -LiteralPath $xmlFullPath -PathType Leaf) {
                [System.IO.File]::Delete($xmlFullPath)
            }
            $dumpRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("uiautomator dump {0}" -f (Format-PosixSingleQuoted $RemoteXmlPath)) -TimeoutSec 30 -AllowNonZero
            if ($dumpRes.ExitCode -eq 0 -and ($dumpRes.Combined -notmatch 'ERROR:|null root node')) {
                $pullRes = Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("pull", $RemoteXmlPath, $xmlFullPath) -TimeoutSec 30 -AllowNonZero
                if ($pullRes.ExitCode -eq 0 -and (Test-Path -LiteralPath $xmlFullPath -PathType Leaf) -and ((Get-Item -LiteralPath $xmlFullPath).Length -gt 32)) {
                    $xmlText = [System.IO.File]::ReadAllText($xmlFullPath, [System.Text.Encoding]::UTF8)
                    if ($xmlText -match '<hierarchy\b') {
                        $xmlOk = $true
                        break
                    }
                    try {
                        [System.IO.File]::Delete($xmlFullPath)
                    } catch {
                        Write-Verbose ("Failed to delete invalid UI dump XML '{0}': {1}" -f $xmlFullPath, $_.Exception.Message)
                    }
                    $lastErr = "adb pull failed: pulled XML is missing <hierarchy element."
                } else {
                    if (Test-Path -LiteralPath $xmlFullPath -PathType Leaf) {
                        try {
                            [System.IO.File]::Delete($xmlFullPath)
                        } catch {
                            Write-Verbose ("Failed to delete incomplete UI dump XML '{0}': {1}" -f $xmlFullPath, $_.Exception.Message)
                        }
                    }
                    $lastErr = "adb pull failed: $($pullRes.Combined.Trim())"
                }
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
            } catch {
                Write-Verbose ("Failed to clean remote UI dump '{0}': {1}" -f $RemoteXmlPath, $_.Exception.Message)
            }
        }
        if ($attempt -lt 2) {
            Start-Sleep -Seconds 1
        }
    }

    # Always capture dumpsys activity top as a reliable fallback/companion (non-fatal if ADB fails)
    $fallbackErr = ""
    try {
        $topRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "dumpsys activity top" -TimeoutSec 30 -AllowNonZero
        $topContent = if ($topRes.ExitCode -eq 0) {
            $topRes.StdOut
        } else {
            $body = if ($null -eq $topRes.StdOut) { "" } else { [string]$topRes.StdOut }
            $errText = if ($null -eq $topRes.StdErr) { "" } else { [string]$topRes.StdErr }
            if (-not [string]::IsNullOrWhiteSpace($errText)) {
                if ((-not [string]::IsNullOrEmpty($body)) -and (-not $body.EndsWith("`n"))) { $body += "`n" }
                $body + ("--- STDERR (exit {0}) ---`n{1}" -f $topRes.ExitCode, $errText)
            } else {
                $body
            }
        }
        Save-Utf8File -Path $fallbackFullPath -Content $topContent
    }
    catch {
        $fallbackErr = "dumpsys activity top fallback failed: $($_.Exception.Message)"
    }

    $warnParts = New-Object System.Collections.Generic.List[string]
    if ((-not $xmlOk) -and (-not [string]::IsNullOrWhiteSpace($lastErr))) {
        $warnParts.Add($lastErr)
    }
    if (-not [string]::IsNullOrWhiteSpace($fallbackErr)) {
        $warnParts.Add($fallbackErr)
    }

    return [PSCustomObject]@{
        XmlCaptured  = $xmlOk
        XmlPath      = $xmlFullPath
        FallbackPath = $fallbackFullPath
        Warning      = ($warnParts -join "; ")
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
        "ro.vndk.version", "ro.product.model", "ro.config.low_ram"
    )
    $buildId = $propMap["ro.build.id"]
    $release = $propMap["ro.build.version.release"]
    $propSdk = $propMap["ro.build.version.sdk"]
    $vndkVer = $propMap["ro.vndk.version"]
    $model = $propMap["ro.product.model"]
    $lowRam = $propMap["ro.config.low_ram"]

    if (-not $SkipTargetAssert) {
        Assert-Yt5760bDevice -AdbPath $AdbPath -Serial $Serial -Model $model -BuildId $buildId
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
        BuildId       = $buildId
        Release       = $release
        PropSdk       = $propSdk
        VndkVersion   = $vndkVer
        LowRam        = $lowRam
        PackageMgrSdk = $pmSdk
        SpoofDetected = $spoofDetected
    }
}
