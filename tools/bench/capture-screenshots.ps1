<#
.SYNOPSIS
    Reproducible binary-safe DriveDeck OS screenshot capture & Zero-FBO verification script
    (FEAT-QW-01) for 1280x720 @ 213 dpi YT5760B head units or opt-in local AVD emulators.
    Reuses Save-BinarySafeScreenshot (/data/local/tmp + adb pull + PNG magic/IHDR/IEND check)
    to avoid Windows PowerShell 5.1 binary pipe corruption.
.PARAMETER Serial
    Optional ADB device serial or TCP endpoint to target when multiple devices are attached.
.PARAMETER OutDir
    Optional output directory for captured PNG and JSON verification summary.
.PARAMETER Tag
    Safe filename prefix for the captured screenshot (default: "drivedeck").
.PARAMETER VerifyZeroFbo
    Also inspect dumpsys gfxinfo tools.hulauncher (asserting Layers Total == 0 / 0.00 KB)
    and verify 0 fatal tools.hulauncher lines in logcat -d.
.PARAMETER AllowEmulator
    Explicit opt-in permitting read-only capture against an emulator-* AVD serial without
    weakening HARD SAFETY BLOCK guards on forbidden serials or 01..04 bench scripts.
.PARAMETER FreezeAnimations
    Temporarily set window_animation_scale, transition_animation_scale, and
    animator_duration_scale to 0 during capture and restore exact prior values in finally.
.PARAMETER MinStdDev
    Minimum grayscale luminance standard deviation required to pass non-blank validation (default: 2.0).
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\capture-screenshots.ps1 -Serial emulator-5554 -AllowEmulator -VerifyZeroFbo
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\capture-screenshots.ps1 -OutDir .\out\screens -VerifyZeroFbo -WhatIf
#>
[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]
param(
    [string]$Serial = "",
    [string]$OutDir = "",
    [string]$Tag = "drivedeck",
    [switch]$VerifyZeroFbo,
    [switch]$AllowEmulator,
    [switch]$FreezeAnimations,
    [double]$MinStdDev = 2.0
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "bench-common.ps1")

function Test-ScreenshotTagName {
    param(
        [AllowEmptyString()][AllowNull()][string]$Value
    )
    if ([string]::IsNullOrWhiteSpace($Value)) {
        return $false
    }
    $t = $Value.Trim()
    if ($t.Length -gt 64) {
        return $false
    }
    if ($t -notmatch '^[A-Za-z0-9][A-Za-z0-9._-]*\z') {
        return $false
    }
    $baseName = ($t -split '\.')[0]
    if ($baseName -match '^(?i:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])\z') {
        return $false
    }
    return $true
}

function Test-DisplayMetricsContract {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$WmSizeOutput,
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$WmDensityOutput,
        [int]$ExpectedWidth = 1280,
        [int]$ExpectedHeight = 720,
        [int]$ExpectedDensity = 213
    )
    $width = 0
    $height = 0
    $density = 0

    if ($WmSizeOutput -match '(?mi)Override\s+size\s*:\s*(\d+)\s*x\s*(\d+)') {
        $width = [int]$Matches[1]
        $height = [int]$Matches[2]
    } elseif ($WmSizeOutput -match '(?mi)Physical\s+size\s*:\s*(\d+)\s*x\s*(\d+)') {
        $width = [int]$Matches[1]
        $height = [int]$Matches[2]
    }

    if ($WmDensityOutput -match '(?mi)Override\s+density\s*:\s*(\d+)') {
        $density = [int]$Matches[1]
    } elseif ($WmDensityOutput -match '(?mi)Physical\s+density\s*:\s*(\d+)') {
        $density = [int]$Matches[1]
    }

    $sizeOk = ($width -eq $ExpectedWidth) -and ($height -eq $ExpectedHeight)
    $densityOk = ($density -eq $ExpectedDensity)
    $errParts = New-Object System.Collections.Generic.List[string]
    if (-not $sizeOk) {
        $errParts.Add(("expected wm size {0}x{1}, got {2}x{3}" -f $ExpectedWidth, $ExpectedHeight, $width, $height))
    }
    if (-not $densityOk) {
        $errParts.Add(("expected wm density {0}, got {1}" -f $ExpectedDensity, $density))
    }

    return [PSCustomObject]@{
        Valid           = ($sizeOk -and $densityOk)
        Width           = $width
        Height          = $height
        Density         = $density
        ExpectedWidth   = $ExpectedWidth
        ExpectedHeight  = $ExpectedHeight
        ExpectedDensity = $ExpectedDensity
        Error           = ($errParts -join "; ")
    }
}

function Measure-PngLuminanceStdDev {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [double]$MinimumStdDev = 2.0
    )
    $safePath = Assert-SafeLocalFilePath -Path $Path
    if (-not (Test-Path -LiteralPath $safePath -PathType Leaf)) {
        throw ("Screenshot file not found: '{0}'" -f $safePath)
    }
    Add-Type -AssemblyName System.Drawing -ErrorAction Stop
    $bmp = [System.Drawing.Bitmap]::new($safePath)
    try {
        $w = [int]$bmp.Width
        $h = [int]$bmp.Height
        if ($w -le 0 -or $h -le 0) {
            throw ("Invalid PNG dimensions ({0}x{1}) for '{2}'" -f $w, $h, $safePath)
        }
        $stepX = [Math]::Max(1, [int][Math]::Floor($w / 160))
        $stepY = [Math]::Max(1, [int][Math]::Floor($h / 90))
        [long]$n = 0
        [double]$mean = 0.0
        [double]$m2 = 0.0
        for ($y = 0; $y -lt $h; $y += $stepY) {
            for ($x = 0; $x -lt $w; $x += $stepX) {
                $px = $bmp.GetPixel($x, $y)
                $lum = (0.2126 * [double]$px.R) + (0.7152 * [double]$px.G) + (0.0722 * [double]$px.B)
                $n++
                $delta = $lum - $mean
                $mean += ($delta / [double]$n)
                $m2 += ($delta * ($lum - $mean))
            }
        }
        $stdDev = if ($n -gt 1) { [Math]::Sqrt($m2 / [double]$n) } else { 0.0 }
        $roundedStdDev = [Math]::Round($stdDev, 4)
        return [PSCustomObject]@{
            Width         = $w
            Height        = $h
            SampleCount   = $n
            StdDev        = $roundedStdDev
            MinimumStdDev = $MinimumStdDev
            IsNonBlank    = ($stdDev -ge $MinimumStdDev)
        }
    } finally {
        $bmp.Dispose()
    }
}

function Test-GfxInfoZeroFbo {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$GfxInfoOutput
    )
    if ([string]::IsNullOrWhiteSpace($GfxInfoOutput)) {
        return [PSCustomObject]@{
            Passed      = $false
            LayersCount = -1
            LayersKb    = -1.0
            Error       = "dumpsys gfxinfo output is empty"
        }
    }
    if ($GfxInfoOutput -match '(?mi)^\s*Layers\s+Total\s+([0-9]+(?:\.[0-9]+)?)(?:\s*KB)?\s*\(\s*numLayers\s*=\s*(\d+)\s*\)') {
        $kb = [double]::Parse($Matches[1], [System.Globalization.CultureInfo]::InvariantCulture)
        $count = [int]$Matches[2]
        $passed = ($count -eq 0) -and ($kb -eq 0.0)
        return [PSCustomObject]@{
            Passed      = $passed
            LayersCount = $count
            LayersKb    = $kb
            Error       = if ($passed) { "" } else { ("Zero-FBO violated: Layers Total={0} ({1:F2} KB)" -f $count, $kb) }
        }
    }
    if ($GfxInfoOutput -match '(?mi)^\s*Layers\s+Total\s*:\s*(\d+)(?:\s*\(\s*([0-9]+(?:\.[0-9]+)?)\s*KB\s*\))?') {
        $count = [int]$Matches[1]
        $kb = if ($Matches.Count -ge 3 -and (-not [string]::IsNullOrWhiteSpace($Matches[2]))) {
            [double]::Parse($Matches[2], [System.Globalization.CultureInfo]::InvariantCulture)
        } else {
            0.0
        }
        $passed = ($count -eq 0) -and ($kb -eq 0.0)
        return [PSCustomObject]@{
            Passed      = $passed
            LayersCount = $count
            LayersKb    = $kb
            Error       = if ($passed) { "" } else { ("Zero-FBO violated: Layers Total={0} ({1:F2} KB)" -f $count, $kb) }
        }
    }
    return [PSCustomObject]@{
        Passed      = $false
        LayersCount = -1
        LayersKb    = -1.0
        Error       = "dumpsys gfxinfo output missing 'Layers Total' line"
    }
}

function Test-ScreenshotLogcatFatalFree {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$LogLines,
        [string]$PackageName = "tools.hulauncher"
    )
    $hits = New-Object System.Collections.Generic.List[string]
    if ($null -eq $LogLines -or $LogLines.Count -eq 0) {
        return [PSCustomObject]@{ Passed = $true; FatalLines = @() }
    }
    $escPkg = [regex]::Escape($PackageName)
    $commNames = New-Object System.Collections.Generic.List[string]
    $commNames.Add($escPkg)
    if ($PackageName.Length -gt 15) {
        $commNames.Add([regex]::Escape($PackageName.Substring($PackageName.Length - 15)))
        $commNames.Add([regex]::Escape($PackageName.Substring(0, 15)))
    }
    $commPattern = '(?:' + ($commNames.ToArray() -join '|') + ')'
    $pkgExactPat = '(?<![A-Za-z0-9_.])' + $escPkg + '(?![A-Za-z0-9_.])'
    $pkgTruncPat = '\bpid\s+\d+\s+\(' + $commPattern + '\)'

    $pidSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($ln in $LogLines) {
        if ([string]::IsNullOrWhiteSpace($ln)) { continue }
        if ($ln -cmatch ('Process:\s*' + $escPkg + '(?:[:\s,]|$).*?PID:\s*(\d+)')) { [void]$pidSet.Add($Matches[1]) }
        if ($ln -cmatch ('Start proc\s+(\d+):' + $escPkg + '(?:[:/\s,]|$)')) { [void]$pidSet.Add($Matches[1]) }
        if ($ln -cmatch ('Process\s+' + $escPkg + '(?:[:\s]|$).*?\(pid\s+(\d+)\)')) { [void]$pidSet.Add($Matches[1]) }
        if ($ln -cmatch ('pid:\s*(\d+)\b.*>>>\s*' + $escPkg + '(?:[:\s]|<<<)')) { [void]$pidSet.Add($Matches[1]) }
        if ($ln -cmatch ('Fatal signal\s+\d+.*\bpid\s+(\d+)\s+\(' + $commPattern + '\)')) { [void]$pidSet.Add($Matches[1]) }
    }

    $nativeSignalPattern = 'Fatal signal|signal\s+\d+\s+\(SIG|SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS'
    $exceptionClassPattern = 'NoClassDefFoundError|NoSuchMethodError|VerifyError|UnsatisfiedLinkError|OutOfMemoryError'
    $anrPattern = 'ANR in\s+' + $escPkg + '(?![A-Za-z0-9_.])'
    $fatalCandidatePattern = 'FATAL EXCEPTION|Check failed|' + $exceptionClassPattern + '|' + $anrPattern + '|' + $nativeSignalPattern

    $extractLogPid = {
        param([string]$Txt)
        if ($Txt -cmatch '^\S+\s+\S+\s+(\d+)\s+\d+\s+[VDIWEFA]\s+') { return $Matches[1] }
        if ($Txt -cmatch '^[VDIWEFA]/[^\s(:]+\(\s*(\d+)\)') { return $Matches[1] }
        return ""
    }
    $isLogcatNonDebug = {
        param([string]$Txt)
        if ($Txt -cmatch '^\S+\s+\S+\s+\d+\s+\d+\s+[VDIWEFA]\s+([^\s:]+)') { return ($Matches[1] -cne "DEBUG") }
        if ($Txt -cmatch '^[VDIWEFA]/([^\s(:]+)') { return ($Matches[1] -cne "DEBUG") }
        return $false
    }

    $count = $LogLines.Count
    for ($i = 0; $i -lt $count; $i++) {
        $ln = $LogLines[$i]
        if ([string]::IsNullOrWhiteSpace($ln)) { continue }
        if ($ln -notmatch $fatalCandidatePattern) { continue }

        $linePid = & $extractLogPid $ln
        $belongs = ($ln -cmatch $pkgExactPat) -or ($ln -cmatch $pkgTruncPat)
        if ((-not $belongs) -and $pidSet.Count -gt 0 -and (-not [string]::IsNullOrEmpty($linePid)) -and $pidSet.Contains($linePid)) {
            $belongs = $true
        }
        if ((-not $belongs) -and $pidSet.Count -gt 0 -and ($ln -cmatch '\bpid[:\s]+(\d+)\b') -and $pidSet.Contains($Matches[1])) {
            $belongs = $true
        }

        if ((-not $belongs) -and ($ln -cmatch 'FATAL EXCEPTION')) {
            $endIdx = [Math]::Min($count - 1, $i + 25)
            for ($j = $i + 1; $j -le $endIdx; $j++) {
                $ctxLine = $LogLines[$j]
                if ($ctxLine -cmatch 'FATAL EXCEPTION') { break }
                if ($ctxLine -cmatch 'Process:\s*([A-Za-z0-9_.:-]+)') {
                    $ctxPid = & $extractLogPid $ctxLine
                    if ([string]::IsNullOrEmpty($linePid) -or [string]::IsNullOrEmpty($ctxPid) -or ($ctxPid -ceq $linePid)) {
                        if ($ctxLine -cmatch ('Process:\s*' + $escPkg + '(?:[:\s,]|$)')) {
                            $belongs = $true
                        }
                        break
                    }
                }
            }
        }

        if ((-not $belongs) -and ($ln -cmatch $nativeSignalPattern)) {
            $debugSeen = 0
            $rawScanned = 0
            for ($j = $i - 1; $j -ge 0 -and $rawScanned -lt 60 -and $debugSeen -lt 15; $j--) {
                $rawScanned++
                $ctxLine = $LogLines[$j]
                if (& $isLogcatNonDebug $ctxLine) { continue }
                $debugSeen++
                if ($ctxLine -cmatch ('>>>\s*' + $escPkg + '(?:[:\s]|<<<)')) { $belongs = $true; break }
                if ($pidSet.Count -gt 0 -and ($ctxLine -cmatch '\bpid:\s*(\d+)\b') -and $pidSet.Contains($Matches[1])) { $belongs = $true; break }
                if ($ctxLine -cmatch '\*\*\* \*\*\* \*\*\*|>>>\s*[A-Za-z0-9_.]+') { break }
            }
            if (-not $belongs) {
                $debugSeen = 0
                $rawScanned = 0
                for ($j = $i + 1; $j -lt $count -and $rawScanned -lt 60 -and $debugSeen -lt 15; $j++) {
                    $rawScanned++
                    $ctxLine = $LogLines[$j]
                    if (& $isLogcatNonDebug $ctxLine) { continue }
                    $debugSeen++
                    if ($ctxLine -cmatch '\*\*\* \*\*\* \*\*\*') { break }
                    if ($ctxLine -cmatch ('>>>\s*' + $escPkg + '(?:[:\s]|<<<)')) { $belongs = $true; break }
                    if ($pidSet.Count -gt 0 -and ($ctxLine -cmatch '\bpid:\s*(\d+)\b') -and $pidSet.Contains($Matches[1])) { $belongs = $true; break }
                    if ($ctxLine -cmatch '>>>\s*[A-Za-z0-9_.]+') { break }
                }
            }
        }

        if ($belongs) {
            $hits.Add(("[L{0}] {1}" -f ($i + 1), $ln.Trim()))
        }
    }
    return [PSCustomObject]@{
        Passed     = ($hits.Count -eq 0)
        FatalLines = @($hits.ToArray())
    }
}

function Invoke-WithFrozenAnimation {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][scriptblock]$Action
    )
    $animKeys = @("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
    $specs = @($animKeys | ForEach-Object { [PSCustomObject]@{ Namespace = "global"; Key = $_ } })
    $priorMap = Get-AndroidSettingsBatch -AdbPath $AdbPath -Serial $Serial -Specs $specs -ThrowOnError
    $changedKeys = New-Object System.Collections.Generic.List[string]
    $actionSucceeded = $false
    $actionResult = $null
    $restoreFailures = New-Object System.Collections.Generic.List[string]
    try {
        foreach ($k in $animKeys) {
            # Record key BEFORE mutating so even a mid-command timeout/disconnect triggers restore in finally.
            $changedKeys.Add($k)
            $putRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command ("settings put global '{0}' '0'" -f $k) -TimeoutSec 20 -AllowNonZero
            if (-not (Test-AdbShellMutationSucceeded -Result $putRes)) {
                throw ("Failed to set global/{0}=0: {1}" -f $k, $putRes.Combined.Trim())
            }
        }
        $actionResult = & $Action
        $actionSucceeded = $true
    } finally {
        foreach ($k in $changedKeys) {
            $priorVal = $priorMap[("global/{0}" -f $k)]
            $restoreCmd = if ([string]::IsNullOrWhiteSpace($priorVal) -or $priorVal.Trim() -ieq "null") {
                "settings delete global '{0}'" -f $k
            } else {
                "settings put global '{0}' {1}" -f $k, (Format-PosixSingleQuoted -Value $priorVal.Trim())
            }
            try {
                $restoreRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command $restoreCmd -TimeoutSec 20 -AllowNonZero
                if (-not (Test-AdbShellMutationSucceeded -Result $restoreRes)) {
                    $detail = ("global/{0} (exit={1}: {2})" -f $k, $restoreRes.ExitCode, $restoreRes.Combined.Trim())
                    $restoreFailures.Add($detail)
                    Write-Warning ("Failed to restore animation scale {0}; manual recovery: adb -s {1} shell {2}" -f $detail, $Serial, $restoreCmd)
                }
            } catch {
                $detail = ("global/{0} ({1})" -f $k, $_.Exception.Message)
                $restoreFailures.Add($detail)
                Write-Warning ("Failed to restore animation scale {0}; manual recovery: adb -s {1} shell {2}" -f $detail, $Serial, $restoreCmd)
            }
        }
    }
    if ($actionSucceeded -and $restoreFailures.Count -gt 0) {
        throw ("Failed to restore animation scale(s) after screenshot capture (device may be left with animator_duration_scale=0): {0}" -f ($restoreFailures -join "; "))
    }
    return $actionResult
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$validatedSerial = Assert-ValidBenchCliSerial -Serial $Serial -ExplicitlyBound:$PSBoundParameters.ContainsKey("Serial") -AllowEmulator:$AllowEmulator
if (-not (Test-ScreenshotTagName -Value $Tag)) {
    throw ("Invalid -Tag '{0}': must be a safe ASCII filename prefix (1..64 chars, no path separators or reserved device names)." -f $Tag)
}
if (-not [string]::IsNullOrWhiteSpace($OutDir)) {
    [void](Assert-SafeLocalFilePath -Path $OutDir)
}
if ($MinStdDev -lt 0.0 -or [double]::IsNaN($MinStdDev) -or [double]::IsInfinity($MinStdDev)) {
    throw ("Invalid -MinStdDev '{0}': must be a finite number >= 0." -f $MinStdDev)
}

$targetDesc = if ([string]::IsNullOrWhiteSpace($validatedSerial)) { "YT5760B USB ADB device" } else { $validatedSerial }
$actionDesc = "Capture binary-safe 1280x720@213dpi DriveDeck screenshot (Tag={0}, VerifyZeroFbo={1}, AllowEmulator={2}, FreezeAnimations={3})" -f $Tag, [bool]$VerifyZeroFbo, [bool]$AllowEmulator, [bool]$FreezeAnimations
if (-not $PSCmdlet.ShouldProcess($targetDesc, $actionDesc)) {
    return
}

$paths = Get-BenchPathSet -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $validatedSerial
if (Test-ForbiddenAdbSerial -CandidateSerial $deviceSerial) {
    throw ("HARD SAFETY BLOCK: Refusing to capture from forbidden ADB serial '{0}'." -f $deviceSerial)
}
$isEmulator = Test-EmulatorAdbSerial -CandidateSerial $deviceSerial
if ($isEmulator -and (-not $AllowEmulator)) {
    throw ("HARD SAFETY BLOCK: Target '{0}' is an emulator; pass -AllowEmulator explicitly for read-only AVD screenshot capture." -f $deviceSerial)
}

$banner = Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial -SkipTargetAssert:($isEmulator -and $AllowEmulator)

$wmSizeRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "wm size" -TimeoutSec 20
$wmDensityRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "wm density" -TimeoutSec 20
$displayCheck = Test-DisplayMetricsContract -WmSizeOutput $wmSizeRes.StdOut -WmDensityOutput $wmDensityRes.StdOut
if (-not $displayCheck.Valid) {
    throw ("Display contract verification failed on '{0}': {1}" -f $deviceSerial, $displayCheck.Error)
}

$ts = Get-BenchTimestamp
$targetOutDir = if ([string]::IsNullOrWhiteSpace($OutDir)) {
    New-UniqueBenchDirectory -ParentDir $paths.LogsRoot -BaseName ("screenshots-" + $ts)
} else {
    $safeOut = Assert-SafeLocalFilePath -Path $OutDir
    if (-not (Test-Path -LiteralPath $safeOut -PathType Container)) {
        [System.IO.Directory]::CreateDirectory($safeOut) | Out-Null
    }
    $safeOut
}

$pngPath = Assert-SafeLocalFilePath -Path (Join-Path $targetOutDir ("{0}-{1}.png" -f $Tag.Trim(), $ts))

$captureAction = {
    $cap = Save-BinarySafeScreenshot -AdbPath $adb -Serial $deviceSerial -DestinationPath $pngPath
    if (-not $cap.Success) {
        throw ("Binary-safe screenshot capture failed: {0}" -f $cap.Error)
    }
    return $cap
}

$captureResult = if ($FreezeAnimations) {
    Invoke-WithFrozenAnimation -AdbPath $adb -Serial $deviceSerial -Action $captureAction
} else {
    & $captureAction
}

$lumaCheck = Measure-PngLuminanceStdDev -Path $captureResult.Path -MinimumStdDev $MinStdDev
if (-not $lumaCheck.IsNonBlank) {
    throw ("Captured screenshot '{0}' failed non-blank check: std_dev={1} < {2}" -f $captureResult.Path, $lumaCheck.StdDev, $MinStdDev)
}

$gfxCheck = $null
$logcatCheck = $null
if ($VerifyZeroFbo) {
    $gfxRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys gfxinfo tools.hulauncher" -TimeoutSec 30
    $gfxCheck = Test-GfxInfoZeroFbo -GfxInfoOutput $gfxRes.StdOut
    if (-not $gfxCheck.Passed) {
        throw ("Zero-FBO verification failed: {0}" -f $gfxCheck.Error)
    }
    $logRes = Invoke-Adb -AdbPath $adb -Serial $deviceSerial -Arguments @("logcat", "-d", "-v", "threadtime") -TimeoutSec 30 -AllowNonZero
    if ($logRes.ExitCode -ne 0) {
        throw ("logcat -d failed during screenshot verification (exit {0}): {1}" -f $logRes.ExitCode, $logRes.Combined.Trim())
    }
    $logcatCheck = Test-ScreenshotLogcatFatalFree -LogLines $logRes.Lines
    if (-not $logcatCheck.Passed) {
        throw ("Fatal tools.hulauncher logcat entries detected ({0}): {1}" -f $logcatCheck.FatalLines.Count, ($logcatCheck.FatalLines -join " | "))
    }
}

$report = [PSCustomObject]@{
    schemaVersion = 1
    capturedAtUtc = (Get-Date).ToUniversalTime().ToString("o")
    serial        = $deviceSerial
    isEmulator    = $isEmulator
    model         = $banner.Model
    pngPath       = $captureResult.Path
    sizeBytes     = $captureResult.SizeBytes
    display       = $displayCheck
    luminance     = $lumaCheck
    verifyZeroFbo = [bool]$VerifyZeroFbo
    gfxZeroFbo    = $gfxCheck
    logcatFatalOk = if ($null -ne $logcatCheck) { $logcatCheck.Passed } else { $null }
}
$reportPath = Join-Path $targetOutDir ("{0}-{1}-report.json" -f $Tag.Trim(), $ts)
Save-Utf8File -Path $reportPath -Content (($report | ConvertTo-Json -Depth 6) + "`n") -Atomic

Write-Host ("[SCREENSHOT] OK: {0} ({1} B, {2}x{3} @ {4} dpi, std_dev={5})" -f `
    $captureResult.Path, $captureResult.SizeBytes, $lumaCheck.Width, $lumaCheck.Height, $displayCheck.Density, $lumaCheck.StdDev) -ForegroundColor Green
if ($VerifyZeroFbo) {
    Write-Host ("[SCREENSHOT] Zero-FBO PASS: Layers Total={0} ({1:F2} KB), 0 fatal logcat lines" -f $gfxCheck.LayersCount, $gfxCheck.LayersKb) -ForegroundColor Green
}
exit 0
