<#
.SYNOPSIS
    Hardened Android ADB shell mutation validator (BUG-070) and framed single-quoted
    settings/properties batch readers (SEC-016 + BUG-069).
#>

$script:AndroidShellErrorRegex = '(?mi)(?:(?:java\.lang|android\.os|android\.util)\.[A-Za-z0-9_.]*Exception\b|\b(?:SecurityException|IllegalArgumentException|IllegalStateException|NullPointerException|RuntimeException|RemoteException|DeadObjectException|UnsupportedOperationException|BadParcelableException|TransactionTooLargeException|BinderProxy)\b|Exception occurred|Permission Denial|Operation not allowed|Can''t find service:|Unknown permission|Unknown (?:command|package)|No such package|^\s*(?:Error|Failure|Failed|Exception|Invalid|Bad|Usage:)\b|^\s*[A-Za-z0-9_.-]+:\s*(?:Error|Failure|Failed|Invalid|Bad|Unknown\s+(?:command|package|option|argument|user|operation|op)|Usage:)\b|(?:^|[\s:;])Error:)'

function Test-AdbShellErrorOutput {
    param(
        [AllowEmptyString()][AllowNull()][string]$Text
    )
    if ([string]::IsNullOrWhiteSpace($Text)) {
        return $false
    }
    return ($Text -match $script:AndroidShellErrorRegex)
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
    $stdOutProp = $Result.PSObject.Properties['StdOut']
    if ($null -ne $stdOutProp -and (Test-AdbShellErrorOutput -Text ([string]$stdOutProp.Value))) {
        return $false
    }
    $combinedProp = $Result.PSObject.Properties['Combined']
    if ($null -ne $combinedProp -and (Test-AdbShellErrorOutput -Text ([string]$combinedProp.Value))) {
        return $false
    }
    return $true
}
Set-Alias -Name Test-SettingsMutationSucceeded -Value Test-AdbShellMutationSucceeded -WhatIf:$false
Set-Alias -Name Test-InstallAdbCommandSucceeded -Value Test-AdbShellMutationSucceeded -WhatIf:$false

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
    $hasStdErr = -not [string]::IsNullOrWhiteSpace($res.StdErr)
    $hasErrorText = (Test-AdbShellErrorOutput -Text $res.StdOut) -or (Test-AdbShellErrorOutput -Text $res.Combined)
    if ($res.ExitCode -ne 0 -or $hasStdErr -or $hasErrorText) {
        if ($ThrowOnError) {
            throw ("Failed to read Android setting '{0}/{1}' (exit {2}): {3}" -f $Namespace, $Key, $res.ExitCode, $res.Combined.Trim())
        }
        return $null
    }
    return $res.StdOut.Trim()
}

function ConvertFrom-FramedBatchOutput {
    param(
        [AllowEmptyString()][AllowNull()][string]$StdOut,
        [Parameter(Mandatory = $true)][string]$BeginPrefix,
        [Parameter(Mandatory = $true)][string]$RcPrefix,
        [Parameter(Mandatory = $true)][string[]]$ExpectedIds
    )
    $values = @{}
    $failedIds = New-Object System.Collections.Generic.List[string]
    $hasFraming = (-not [string]::IsNullOrEmpty($StdOut)) -and ($StdOut.Contains($BeginPrefix) -or $StdOut.Contains($RcPrefix))
    if (-not $hasFraming) {
        return [PSCustomObject]@{
            HasFraming = $false
            Complete   = $false
            FailedIds  = $failedIds
            Values     = $values
        }
    }
    $norm = ($StdOut -replace "`r`n", "`n") -replace "`r", "`n"
    $pos = 0
    $parsedAll = $true
    foreach ($id in $ExpectedIds) {
        $beginMarker = "{0}{1}`n" -f $BeginPrefix, $id
        $rcMarkerPrefix = "{0}{1}:" -f $RcPrefix, $id
        $startIdx = $norm.IndexOf($beginMarker, $pos, [System.StringComparison]::Ordinal)
        if ($startIdx -lt 0) {
            $parsedAll = $false
            $failedIds.Add($id)
            break
        }
        $valStart = $startIdx + $beginMarker.Length
        $endIdx = $norm.IndexOf($rcMarkerPrefix, $valStart, [System.StringComparison]::Ordinal)
        if ($endIdx -lt 0) {
            $parsedAll = $false
            $failedIds.Add($id)
            break
        }
        $rcStart = $endIdx + $rcMarkerPrefix.Length
        $rcNewline = $norm.IndexOf("`n", $rcStart)
        $rcStr = if ($rcNewline -ge 0) { $norm.Substring($rcStart, $rcNewline - $rcStart).Trim() } else { $norm.Substring($rcStart).Trim() }
        [int]$itemRc = -1
        if ((-not [int]::TryParse($rcStr, [System.Globalization.NumberStyles]::None, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$itemRc)) -or ($itemRc -ne 0)) {
            $parsedAll = $false
            $failedIds.Add($id)
        } else {
            $rawVal = $norm.Substring($valStart, $endIdx - $valStart)
            if ($rawVal.EndsWith("`n")) {
                $rawVal = $rawVal.Substring(0, $rawVal.Length - 1)
            }
            if (Test-AdbShellErrorOutput -Text $rawVal) {
                $parsedAll = $false
                $failedIds.Add($id)
            } else {
                $values[$id] = $rawVal
            }
        }
        $pos = if ($rcNewline -ge 0) { $rcNewline + 1 } else { $norm.Length }
    }
    return [PSCustomObject]@{
        HasFraming = $true
        Complete   = ($parsedAll -and ($failedIds.Count -eq 0) -and ($values.Count -eq $ExpectedIds.Count))
        FailedIds  = $failedIds
        Values     = $values
    }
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

    $validNsRegex = '^(?:system|global|secure)\z'
    $validKeyRegex = '^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}\z'
    $nonce = [guid]::NewGuid().ToString('N').Substring(0, 12)
    $beginPrefix = "__DD_SET__B_{0}__" -f $nonce
    $rcPrefix = "__DD_SET__R_{0}__" -f $nonce
    $fmtBegin = Format-PosixSingleQuoted -Value '%s\n'
    $fmtEnd = Format-PosixSingleQuoted -Value '%s:%d\n'

    $parts = New-Object System.Collections.Generic.List[string]
    $expectedKeys = New-Object System.Collections.Generic.List[string]
    foreach ($sp in $Specs) {
        $ns = if ($null -ne $sp -and $null -ne $sp.Namespace) { [string]$sp.Namespace } else { "" }
        $ky = if ($null -ne $sp -and $null -ne $sp.Key) { [string]$sp.Key } else { "" }
        if ($ns -cnotmatch $validNsRegex) {
            throw ("Get-AndroidSettingsBatch: invalid namespace '{0}'." -f $ns)
        }
        if ($ky -cnotmatch $validKeyRegex) {
            throw ("Get-AndroidSettingsBatch: invalid setting key '{0}'." -f $ky)
        }
        $id = "{0}/{1}" -f $ns, $ky
        $expectedKeys.Add($id)
        $qBegin = Format-PosixSingleQuoted -Value ("{0}{1}" -f $beginPrefix, $id)
        $qEnd = Format-PosixSingleQuoted -Value ("{0}{1}" -f $rcPrefix, $id)
        $qNs = Format-PosixSingleQuoted -Value $ns
        $qKey = Format-PosixSingleQuoted -Value $ky
        $parts.Add(('printf {0} {1}; settings get {2} {3}; __dd_r=$?; printf {4} {5} "$__dd_r"; if [ "$__dd_r" -ne 0 ]; then __dd_rc=$__dd_r; fi' -f $fmtBegin, $qBegin, $qNs, $qKey, $fmtEnd, $qEnd))
    }

    $batchCmd = '__dd_rc=0; ' + ($parts -join '; ') + '; exit $__dd_rc'
    $batchRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $batchCmd -TimeoutSec 45 -AllowNonZero

    $hasStdErr = ($null -ne $batchRes) -and (-not [string]::IsNullOrWhiteSpace($batchRes.StdErr))
    $nonZero = ($null -eq $batchRes) -or ($batchRes.ExitCode -ne 0)
    $hasErrText = ($null -ne $batchRes) -and ((Test-AdbShellErrorOutput -Text $batchRes.StdOut) -or (Test-AdbShellErrorOutput -Text $batchRes.Combined))

    if ($nonZero -or $hasStdErr -or $hasErrText) {
        if ($ThrowOnError) {
            $detail = if ($null -ne $batchRes) { $batchRes.Combined.Trim() } else { "null result" }
            $rcVal = if ($null -ne $batchRes) { $batchRes.ExitCode } else { -1 }
            throw ("Get-AndroidSettingsBatch failed (exit {0}): {1}" -f $rcVal, $detail)
        }
        foreach ($ek in $expectedKeys) { $results[$ek] = $null }
        return $results
    }

    $framed = ConvertFrom-FramedBatchOutput -StdOut $batchRes.StdOut -BeginPrefix $beginPrefix -RcPrefix $rcPrefix -ExpectedIds $expectedKeys.ToArray()
    if ($framed.HasFraming) {
        if ($framed.Complete) {
            return $framed.Values
        }
        if ($ThrowOnError) {
            throw ("Get-AndroidSettingsBatch failed closed on incomplete/non-zero framed entries: {0}" -f ($framed.FailedIds -join ", "))
        }
        foreach ($ek in $expectedKeys) {
            $results[$ek] = if ($framed.Values.ContainsKey($ek)) { $framed.Values[$ek] } else { $null }
        }
        return $results
    }

    # Compatibility path for single-line legacy mock fixtures (ExitCode=0, StdErr empty, exact match on every key)
    $legacyMap = @{}
    $legacyOk = $true
    $nonEmptyLines = @($batchRes.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    if ($nonEmptyLines.Count -eq $expectedKeys.Count) {
        foreach ($line in $nonEmptyLines) {
            if ($line -match '^__DD_SET__((?:system|global|secure)/[A-Za-z0-9_][A-Za-z0-9_.-]*)=(.*)$') {
                $legacyMap[$Matches[1]] = $Matches[2].Trim()
            } else {
                $legacyOk = $false
                break
            }
        }
        if ($legacyOk -and $legacyMap.Count -eq $expectedKeys.Count) {
            $allPresent = $true
            foreach ($ek in $expectedKeys) {
                if (-not $legacyMap.ContainsKey($ek)) { $allPresent = $false; break }
            }
            if ($allPresent) {
                return $legacyMap
            }
        }
    }

    # Safe fallback to individual settings get calls (for single-command mock harnesses that return empty output for printf batches)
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
        [Parameter(Mandatory = $true)][string[]]$PropNames,
        [switch]$ThrowOnError
    )
    $results = @{}
    if ($null -eq $PropNames -or $PropNames.Count -eq 0) { return $results }

    $validPropRegex = '^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}\z'
    $nonce = [guid]::NewGuid().ToString('N').Substring(0, 12)
    $beginPrefix = "__DD_PROP__B_{0}__" -f $nonce
    $rcPrefix = "__DD_PROP__R_{0}__" -f $nonce
    $fmtBegin = Format-PosixSingleQuoted -Value '%s\n'
    $fmtEnd = Format-PosixSingleQuoted -Value '%s:%d\n'

    $parts = New-Object System.Collections.Generic.List[string]
    $expectedProps = New-Object System.Collections.Generic.List[string]
    foreach ($pn in $PropNames) {
        $pStr = if ($null -ne $pn) { [string]$pn } else { "" }
        if ($pStr -cnotmatch $validPropRegex) {
            throw ("Get-AndroidPropsBatch: invalid property name '{0}'." -f $pStr)
        }
        $expectedProps.Add($pStr)
        $qBegin = Format-PosixSingleQuoted -Value ("{0}{1}" -f $beginPrefix, $pStr)
        $qEnd = Format-PosixSingleQuoted -Value ("{0}{1}" -f $rcPrefix, $pStr)
        $qProp = Format-PosixSingleQuoted -Value $pStr
        $parts.Add(('printf {0} {1}; getprop {2}; __dd_r=$?; printf {3} {4} "$__dd_r"; if [ "$__dd_r" -ne 0 ]; then __dd_rc=$__dd_r; fi' -f $fmtBegin, $qBegin, $qProp, $fmtEnd, $qEnd))
    }

    $batchCmd = '__dd_rc=0; ' + ($parts -join '; ') + '; exit $__dd_rc'
    $batchRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $batchCmd -TimeoutSec 25 -AllowNonZero

    $hasStdErr = ($null -ne $batchRes) -and (-not [string]::IsNullOrWhiteSpace($batchRes.StdErr))
    $nonZero = ($null -eq $batchRes) -or ($batchRes.ExitCode -ne 0)
    $hasErrText = ($null -ne $batchRes) -and ((Test-AdbShellErrorOutput -Text $batchRes.StdOut) -or (Test-AdbShellErrorOutput -Text $batchRes.Combined))

    if ($nonZero -or $hasStdErr -or $hasErrText) {
        if ($ThrowOnError) {
            $detail = if ($null -ne $batchRes) { $batchRes.Combined.Trim() } else { "null result" }
            $rcVal = if ($null -ne $batchRes) { $batchRes.ExitCode } else { -1 }
            throw ("Get-AndroidPropsBatch failed (exit {0}): {1}" -f $rcVal, $detail)
        }
        foreach ($ep in $expectedProps) { $results[$ep] = "" }
        return $results
    }

    $framed = ConvertFrom-FramedBatchOutput -StdOut $batchRes.StdOut -BeginPrefix $beginPrefix -RcPrefix $rcPrefix -ExpectedIds $expectedProps.ToArray()
    if ($framed.HasFraming) {
        if ($framed.Complete) {
            return $framed.Values
        }
        if ($ThrowOnError) {
            throw ("Get-AndroidPropsBatch failed closed on incomplete/non-zero framed entries: {0}" -f ($framed.FailedIds -join ", "))
        }
        foreach ($ep in $expectedProps) {
            $results[$ep] = if ($framed.Values.ContainsKey($ep)) { $framed.Values[$ep] } else { "" }
        }
        return $results
    }

    # Compatibility path for legacy flat mock lines
    $legacyMap = @{}
    $legacyOk = $true
    $nonEmptyLines = @($batchRes.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    if ($nonEmptyLines.Count -eq $expectedProps.Count) {
        foreach ($line in $nonEmptyLines) {
            if ($line -match '^__DD_PROP__([A-Za-z0-9_][A-Za-z0-9_.-]*)=(.*)$') {
                $legacyMap[$Matches[1]] = $Matches[2].Trim()
            } else {
                $legacyOk = $false
                break
            }
        }
        if ($legacyOk -and $legacyMap.Count -eq $expectedProps.Count) {
            $allPresent = $true
            foreach ($ep in $expectedProps) {
                if (-not $legacyMap.ContainsKey($ep)) { $allPresent = $false; break }
            }
            if ($allPresent) {
                return $legacyMap
            }
        }
    }

    $results.Clear()
    foreach ($pn in $expectedProps) {
        $qProp = Format-PosixSingleQuoted -Value $pn
        $single = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("getprop {0}" -f $qProp) -TimeoutSec 20 -AllowNonZero
        $singleHasErr = ($null -eq $single) -or ($single.ExitCode -ne 0) -or (-not [string]::IsNullOrWhiteSpace($single.StdErr)) -or (Test-AdbShellErrorOutput -Text $single.Combined)
        if ($singleHasErr) {
            if ($ThrowOnError) {
                $detail = if ($null -ne $single) { $single.Combined.Trim() } else { "null result" }
                throw ("Failed to read Android prop '{0}': {1}" -f $pn, $detail)
            }
            $results[$pn] = ""
        } else {
            $results[$pn] = if ($null -ne $single.StdOut) { $single.StdOut.Trim() } else { "" }
        }
    }
    return $results
}
