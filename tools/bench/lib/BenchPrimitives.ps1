<#
.SYNOPSIS
    Acyclic leaf primitives for DriveDeck OS PowerShell bench toolkit (ARCH-002):
    Windows/POSIX/PowerShell argument quoting, safe local path resolution/validation,
    and encoding-safe Java .properties reading. Has ZERO upward references to higher
    orchestration or sibling lib/* modules so ApkSignerVerify.ps1 works standalone.
#>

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

function Resolve-DriveDeckPsFullPath {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$Path
    )
    if ([string]::IsNullOrWhiteSpace($Path)) {
        throw "Unsafe local file path: path cannot be empty."
    }
    $trimmed = $Path.Trim()
    while ($trimmed.Length -ge 2 -and $trimmed.StartsWith('"') -and $trimmed.EndsWith('"')) {
        $trimmed = $trimmed.Substring(1, $trimmed.Length - 2).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($trimmed)) {
        throw "Unsafe local file path: path cannot be empty."
    }
    $locPath = (Get-Location).ProviderPath
    if ([string]::IsNullOrWhiteSpace($locPath)) {
        $locPath = (Get-Location).Path
    }
    if ($trimmed -match '^[A-Za-z]:[\\/]') {
        return [System.IO.Path]::GetFullPath($trimmed)
    }
    if ($trimmed -match '^[\\/]') {
        $psRoot = [System.IO.Path]::GetPathRoot($locPath)
        return [System.IO.Path]::GetFullPath((Join-Path $psRoot $trimmed.TrimStart('\', '/')))
    }
    return [System.IO.Path]::GetFullPath((Join-Path $locPath $trimmed))
}

function Test-DriveDeckSafeLocalPath {
    param(
        [AllowEmptyString()][AllowNull()][string]$Path
    )
    if ([string]::IsNullOrWhiteSpace($Path)) { return $false }
    if ($Path -match '[\x00-\x1F\x7F]') { return $false }
    $trimmed = $Path.Trim()
    while ($trimmed.Length -ge 2 -and $trimmed.StartsWith('"') -and $trimmed.EndsWith('"')) {
        $trimmed = $trimmed.Substring(1, $trimmed.Length - 2).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($trimmed)) { return $false }
    if ($trimmed.IndexOf('"') -ge 0) { return $false }
    if ($trimmed -match '^[\\/]{2}') { return $false }
    if ($trimmed -match '^[A-Za-z]:(?![\\/])') { return $false }
    $afterDrive = if ($trimmed -match '^[A-Za-z]:') { $trimmed.Substring(2) } else { $trimmed }
    if ($afterDrive.IndexOf(':') -ge 0) { return $false }

    foreach ($seg in ($afterDrive -split '[\\/]')) {
        if ([string]::IsNullOrEmpty($seg)) { continue }
        $dotIdx = $seg.IndexOf('.')
        $baseName = if ($dotIdx -ge 0) { $seg.Substring(0, $dotIdx) } else { $seg }
        if ($baseName.TrimEnd(' ') -match '^(?i:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])\z') {
            return $false
        }
    }

    try {
        $resolved = Resolve-DriveDeckPsFullPath -Path $trimmed
    } catch {
        return $false
    }
    if ($resolved -match '^[\\/]{2}') { return $false }
    if ($resolved -notmatch '^[A-Za-z]:\\') { return $false }
    foreach ($seg in ($resolved.Substring(3) -split '[\\/]')) {
        if ([string]::IsNullOrEmpty($seg)) { continue }
        $dotIdx = $seg.IndexOf('.')
        $baseName = if ($dotIdx -ge 0) { $seg.Substring(0, $dotIdx) } else { $seg }
        if ($baseName.TrimEnd(' ') -match '^(?i:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])\z') {
            return $false
        }
    }

    $cur = $resolved
    while (-not [string]::IsNullOrWhiteSpace($cur)) {
        if ([System.IO.File]::Exists($cur) -or [System.IO.Directory]::Exists($cur)) {
            try {
                $attrs = [System.IO.File]::GetAttributes($cur)
            } catch {
                return $false
            }
            if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                return $false
            }
        }
        $parent = [System.IO.Path]::GetDirectoryName($cur)
        if ([string]::IsNullOrWhiteSpace($parent) -or ($parent -eq $cur)) {
            break
        }
        $cur = $parent
    }
    return $true
}

function Read-JavaPropertiesFileValue {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $true)][string]$Key,
        [switch]$ThrowOnUnsafePath
    )
    if (-not (Test-DriveDeckSafeLocalPath -Path $FilePath)) {
        if ($ThrowOnUnsafePath) {
            throw ("Unsafe local file path '{0}'." -f $FilePath)
        }
        return $null
    }
    $resolvedPath = Resolve-DriveDeckPsFullPath -Path $FilePath
    if (-not (Test-Path -LiteralPath $resolvedPath -PathType Leaf)) {
        return $null
    }
    try {
        $rawBytes = [System.IO.File]::ReadAllBytes($resolvedPath)
    } catch {
        return $null
    }
    $offset = 0
    if ($rawBytes.Length -ge 3 -and $rawBytes[0] -eq 0xEF -and $rawBytes[1] -eq 0xBB -and $rawBytes[2] -eq 0xBF) {
        $offset = 3
    }
    $strictUtf8 = New-Object System.Text.UTF8Encoding($false, $true)
    try {
        $rawText = $strictUtf8.GetString($rawBytes, $offset, $rawBytes.Length - $offset)
    } catch [System.Text.DecoderFallbackException] {
        $cp1251 = [System.Text.Encoding]::GetEncoding(1251)
        $rawText = $cp1251.GetString($rawBytes, $offset, $rawBytes.Length - $offset)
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

function Resolve-ProviderFilePath {
    param(
        [Parameter(Mandatory = $true)][string]$Path
    )
    return $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Path)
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

    try {
        if ($trimmed -match '^[A-Za-z]:[\\/]') {
            $resolved = [System.IO.Path]::GetFullPath($trimmed)
        } else {
            $providerResolved = Resolve-ProviderFilePath -Path $trimmed
            $resolved = [System.IO.Path]::GetFullPath($providerResolved)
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
        } elseif ($work -match '^([^:]+):(?:\+?\d*|adb)\z' -and ($Matches[1].Trim() -notmatch '^(?i)(?:usb|local|localabstract|localreserved|localfilesystem|dev|vsock)\z')) {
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
