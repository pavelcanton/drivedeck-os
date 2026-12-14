<#
.SYNOPSIS
    Atomic local artifact staging and unique-temp-path binary-safe device capture
    helpers (screenshot & UI hierarchy dump) for CONCURRENCY-029.
#>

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

function Move-StagedBenchFileAtomic {
    param(
        [Parameter(Mandatory = $true)][string]$SourcePath,
        [Parameter(Mandatory = $true)][string]$DestinationPath
    )
    $safeSrc = Assert-SafeLocalFilePath -Path $SourcePath
    $safeDst = Assert-SafeLocalFilePath -Path $DestinationPath
    if (Test-Path -LiteralPath $safeDst -PathType Leaf) {
        [System.IO.File]::Replace($safeSrc, $safeDst, [NullString]::Value)
    } else {
        try {
            [System.IO.File]::Move($safeSrc, $safeDst)
        } catch [System.IO.IOException] {
            if (Test-Path -LiteralPath $safeDst -PathType Leaf) {
                [void](Assert-SafeLocalFilePath -Path $safeDst)
                [System.IO.File]::Replace($safeSrc, $safeDst, [NullString]::Value)
            } else {
                throw
            }
        }
    }
}

function Save-BinarySafeScreenshot {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$DestinationPath,
        [AllowEmptyString()][string]$RemoteTempPath = ""
    )
    $effectiveRemotePath = if ([string]::IsNullOrWhiteSpace($RemoteTempPath)) {
        "/data/local/tmp/bench_screen_{0}_{1}.png" -f $PID, ([guid]::NewGuid().ToString('N').Substring(0, 12))
    } else {
        $RemoteTempPath
    }
    Assert-SafeRemoteTempPath -RemotePath $effectiveRemotePath
    $destFullPath = Assert-SafeLocalFilePath -Path $DestinationPath
    $stagedLocalPath = "{0}.{1}.{2}.tmp" -f $destFullPath, $PID, ([guid]::NewGuid().ToString('N'))

    $ok = $false
    $errMsg = ""
    try {
        $parent = Split-Path -Parent $destFullPath
        if ($parent -and (-not (Test-Path -LiteralPath $parent))) {
            [System.IO.Directory]::CreateDirectory($parent) | Out-Null
        }
        [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("screencap -p {0}" -f (Format-PosixSingleQuoted $effectiveRemotePath)) -TimeoutSec 45)
        [void](Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("pull", $effectiveRemotePath, $stagedLocalPath) -TimeoutSec 60)
        if (Test-Path -LiteralPath $stagedLocalPath -PathType Leaf) {
            $fi = Get-Item -LiteralPath $stagedLocalPath
            if ($fi.Length -ge 64) {
                $hdr = New-Object byte[] 16
                $trailer = New-Object byte[] 12
                $readHdr = 0
                $readTail = 0
                $fs = [System.IO.File]::OpenRead($stagedLocalPath)
                try {
                    $readHdr = $fs.Read($hdr, 0, 16)
                    $fs.Seek($fi.Length - 12, [System.IO.SeekOrigin]::Begin) | Out-Null
                    $readTail = $fs.Read($trailer, 0, 12)
                }
                finally {
                    $fs.Dispose()
                }
                $isPngMagic = ($readHdr -eq 16 -and $hdr[0] -eq 0x89 -and $hdr[1] -eq 0x50 -and $hdr[2] -eq 0x4E -and $hdr[3] -eq 0x47 -and $hdr[4] -eq 0x0D -and $hdr[5] -eq 0x0A -and $hdr[6] -eq 0x1A -and $hdr[7] -eq 0x0A)
                $hasIhdr = ($readHdr -eq 16 -and $hdr[8] -eq 0x00 -and $hdr[9] -eq 0x00 -and $hdr[10] -eq 0x00 -and $hdr[11] -eq 0x0D -and $hdr[12] -eq 0x49 -and $hdr[13] -eq 0x48 -and $hdr[14] -eq 0x44 -and $hdr[15] -eq 0x52)
                $hasIend = ($readTail -eq 12 -and $trailer[0] -eq 0x00 -and $trailer[1] -eq 0x00 -and $trailer[2] -eq 0x00 -and $trailer[3] -eq 0x00 -and $trailer[4] -eq 0x49 -and $trailer[5] -eq 0x45 -and $trailer[6] -eq 0x4E -and $trailer[7] -eq 0x44 -and $trailer[8] -eq 0xAE -and $trailer[9] -eq 0x42 -and $trailer[10] -eq 0x60 -and $trailer[11] -eq 0x82)
                if (-not $isPngMagic) {
                    $errMsg = "Pulled screenshot failed PNG magic header validation."
                } elseif (-not $hasIhdr) {
                    $errMsg = "Pulled screenshot failed PNG IHDR chunk validation."
                } elseif (-not $hasIend) {
                    $errMsg = "Pulled screenshot failed PNG IEND trailer validation."
                } else {
                    Move-StagedBenchFileAtomic -SourcePath $stagedLocalPath -DestinationPath $destFullPath
                    $ok = $true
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
        if (Test-Path -LiteralPath $stagedLocalPath -PathType Leaf) {
            try {
                [System.IO.File]::Delete($stagedLocalPath)
            } catch {
                Write-Verbose ("Failed to clean staged screenshot '{0}': {1}" -f $stagedLocalPath, $_.Exception.Message)
            }
        }
        try {
            [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("rm -f {0}" -f (Format-PosixSingleQuoted $effectiveRemotePath)) -TimeoutSec 20 -AllowNonZero)
        } catch {
            Write-Verbose ("Failed to clean remote screenshot '{0}': {1}" -f $effectiveRemotePath, $_.Exception.Message)
        }
    }

    $sizeBytes = if ($ok -and (Test-Path -LiteralPath $destFullPath -PathType Leaf)) { (Get-Item -LiteralPath $destFullPath).Length } else { 0 }
    return [PSCustomObject]@{
        Success   = $ok
        Path      = $destFullPath
        SizeBytes = $sizeBytes
        Error     = $errMsg
    }
}

function Test-CompleteUiDumpXml {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$XmlText
    )
    if ([string]::IsNullOrWhiteSpace($XmlText)) { return $false }
    if (($XmlText -notmatch '<hierarchy\b') -or ($XmlText -notmatch '</hierarchy\s*>')) {
        return $false
    }
    try {
        $settings = New-Object System.Xml.XmlReaderSettings
        $settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
        $settings.XmlResolver = $null
        $sr = New-Object System.IO.StringReader($XmlText)
        try {
            $reader = [System.Xml.XmlReader]::Create($sr, $settings)
            try {
                while ($reader.Read()) { }
            } finally {
                $reader.Close()
            }
        } finally {
            $sr.Dispose()
        }
        return $true
    } catch {
        return $false
    }
}

function Save-UiDumpNonFatal {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$XmlDestinationPath,
        [Parameter(Mandatory = $true)][string]$ActivityTopFallbackPath,
        [AllowEmptyString()][string]$RemoteXmlPath = "",
        [AllowNull()][scriptblock]$TransformXml = $null,
        [AllowNull()][scriptblock]$TransformText = $null
    )
    $xmlFullPath = Assert-SafeLocalFilePath -Path $XmlDestinationPath
    $fallbackFullPath = Assert-SafeLocalFilePath -Path $ActivityTopFallbackPath
    if (-not [string]::IsNullOrWhiteSpace($RemoteXmlPath)) {
        Assert-SafeRemoteTempPath -RemotePath $RemoteXmlPath
    }

    $xmlOk = $false
    $lastErr = ""
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        $effectiveRemoteXml = if ([string]::IsNullOrWhiteSpace($RemoteXmlPath)) {
            "/data/local/tmp/bench_window_dump_{0}_{1}.xml" -f $PID, ([guid]::NewGuid().ToString('N').Substring(0, 12))
        } else {
            $RemoteXmlPath
        }
        Assert-SafeRemoteTempPath -RemotePath $effectiveRemoteXml
        $stagedXmlPath = "{0}.{1}.{2}.tmp" -f $xmlFullPath, $PID, ([guid]::NewGuid().ToString('N'))
        try {
            $xmlParent = Split-Path -Parent $xmlFullPath
            if ($xmlParent -and (-not (Test-Path -LiteralPath $xmlParent))) {
                [System.IO.Directory]::CreateDirectory($xmlParent) | Out-Null
            }
            $dumpRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("uiautomator dump {0}" -f (Format-PosixSingleQuoted $effectiveRemoteXml)) -TimeoutSec 30 -AllowNonZero
            if ($dumpRes.ExitCode -eq 0 -and ($dumpRes.Combined -notmatch 'ERROR:|null root node')) {
                $pullRes = Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("pull", $effectiveRemoteXml, $stagedXmlPath) -TimeoutSec 30 -AllowNonZero
                if ($pullRes.ExitCode -eq 0 -and (Test-Path -LiteralPath $stagedXmlPath -PathType Leaf) -and ((Get-Item -LiteralPath $stagedXmlPath).Length -gt 32)) {
                    $xmlText = [System.IO.File]::ReadAllText($stagedXmlPath, [System.Text.Encoding]::UTF8)
                    if (Test-CompleteUiDumpXml -XmlText $xmlText) {
                        if ($null -ne $TransformXml) {
                            # SEC-019: Redact in memory BEFORE writing final destination; temp plaintext is deleted in finally.
                            $transformedXml = [string](& $TransformXml $xmlText)
                            Save-Utf8File -Path $xmlFullPath -Content $transformedXml -Atomic
                        } else {
                            Move-StagedBenchFileAtomic -SourcePath $stagedXmlPath -DestinationPath $xmlFullPath
                        }
                        $xmlOk = $true
                        break
                    }
                    $lastErr = "adb pull failed: pulled XML is truncated or missing valid <hierarchy>...</hierarchy>."
                } else {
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
            if (Test-Path -LiteralPath $stagedXmlPath -PathType Leaf) {
                try {
                    [System.IO.File]::Delete($stagedXmlPath)
                } catch {
                    Write-Verbose ("Failed to clean staged UI dump XML '{0}': {1}" -f $stagedXmlPath, $_.Exception.Message)
                }
            }
            try {
                [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("rm -f {0}" -f (Format-PosixSingleQuoted $effectiveRemoteXml)) -TimeoutSec 15 -AllowNonZero)
            } catch {
                Write-Verbose ("Failed to clean remote UI dump '{0}': {1}" -f $effectiveRemoteXml, $_.Exception.Message)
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
        if ($null -ne $TransformText) {
            $topContent = [string](& $TransformText $topContent)
        }
        Save-Utf8File -Path $fallbackFullPath -Content $topContent -Atomic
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
