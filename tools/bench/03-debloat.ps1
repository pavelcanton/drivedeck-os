<#
.SYNOPSIS
    Strict allowlist / deny-guard reversible debloat & OS optimization script for YT5760B
    (AutoChips AC8259SV / Android 9 Pie core).
    Default mode is read-only Preview. ApplySafe writes a JSON rollback manifest BEFORE any modification.
.PARAMETER Serial
    Optional explicit ADB device serial (USB or <IP>:5555). Parameterless runs auto-select only a single USB device.
.PARAMETER Mode
    Operation mode: Preview (read-only), ApplySafe (writes rollback manifest first), or Rollback.
.PARAMETER ApplySafeSettings
    Apply the safe Android system/global/secure settings profile during ApplySafe.
.PARAMETER ApplyBackgroundLockdown
    Apply deviceidle whitelist removal, standby-bucket tightening, and AppOps restrictions during ApplySafe.
.PARAMETER SwitchToAospIme
    Switch default IME to AOSP LatinIME and disable Gboard when AOSP IME is verified enabled.
.PARAMETER OptimizeDailyApps
    Compile daily apps with ART speed-profile during ApplySafe.
.PARAMETER RollbackFile
    Optional explicit path to a debloat-rollback-*.json manifest for -Mode Rollback.
.PARAMETER Force
    Bypass the pre-debloat backup requirement during ApplySafe (not recommended).
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -SwitchToAospIme -OptimizeDailyApps
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback
#>
[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]
param(
    [string]$Serial = "",
    [ValidateSet("Preview", "ApplySafe", "Rollback")]
    [ValidatePattern('^(?i:Preview|ApplySafe|Rollback)\z')]
    [string]$Mode = "Preview",
    [switch]$ApplySafeSettings,
    [switch]$ApplyBackgroundLockdown,
    [switch]$SwitchToAospIme,
    [switch]$OptimizeDailyApps,
    [string]$RollbackFile = "",
    [switch]$Force
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "bench-common.ps1")

$debloatModuleDir = if (Test-Path -LiteralPath (Join-Path $PSScriptRoot "debloat-catalog.ps1") -PathType Leaf) {
    $PSScriptRoot
} elseif ((Get-Variable -Name BenchSourceDir -Scope Script -ErrorAction SilentlyContinue) -and
    (Test-Path -LiteralPath (Join-Path $script:BenchSourceDir "debloat-catalog.ps1") -PathType Leaf)) {
    $script:BenchSourceDir
} else {
    throw "Missing required debloat helper module 'debloat-catalog.ps1' next to 03-debloat.ps1."
}
. (Join-Path $debloatModuleDir "debloat-catalog.ps1")
. (Join-Path $debloatModuleDir "debloat-rollback.ps1")

$script:DebloatRollbackFilePattern = '^debloat-rollback-\d{8}-\d{6}(?:_\d{2,})?\.json\z'

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$validatedSerial = Assert-ValidBenchCliSerial -Serial $Serial -ExplicitlyBound:$PSBoundParameters.ContainsKey("Serial")
if ($PSBoundParameters.ContainsKey("RollbackFile") -or (-not [string]::IsNullOrWhiteSpace($RollbackFile))) {
    if ([string]::IsNullOrWhiteSpace($RollbackFile)) {
        throw "Invalid -RollbackFile: path cannot be empty."
    }
    $preRbPath = Resolve-BenchFilePath -InputPath $RollbackFile -BenchDir $PSScriptRoot
    if (-not (Test-Path -LiteralPath $preRbPath -PathType Leaf)) {
        throw "Rollback manifest file not found: $preRbPath"
    }
    $preRbItem = Get-Item -LiteralPath $preRbPath -ErrorAction Stop
    if ($preRbItem.Length -le 0 -or $preRbItem.Length -gt (2 * 1024 * 1024)) {
        throw ("SAFETY BLOCK: Rollback manifest '{0}' is empty or exceeds maximum allowed size (2 MiB)." -f $preRbPath)
    }
    $preRbRaw = Get-Content -LiteralPath $preRbPath -Raw -Encoding UTF8
    if ([string]::IsNullOrWhiteSpace($preRbRaw)) {
        throw "Rollback manifest file is empty: $preRbPath"
    }
    $preRbObj = $preRbRaw | ConvertFrom-Json
    if ($null -eq $preRbObj -or (-not ($preRbObj -is [System.Management.Automation.PSCustomObject]))) {
        throw "Rollback manifest must contain a JSON object: $preRbPath"
    }
}
$targetDesc = if ([string]::IsNullOrWhiteSpace($validatedSerial)) { "YT5760B USB ADB device" } else { $validatedSerial }
$activeSwitches = New-Object System.Collections.Generic.List[string]
if ($ApplySafeSettings) { $activeSwitches.Add("ApplySafeSettings") }
if ($ApplyBackgroundLockdown) { $activeSwitches.Add("ApplyBackgroundLockdown") }
if ($SwitchToAospIme) { $activeSwitches.Add("SwitchToAospIme") }
if ($OptimizeDailyApps) { $activeSwitches.Add("OptimizeDailyApps") }
if ($Force) { $activeSwitches.Add("Force") }
if (-not [string]::IsNullOrWhiteSpace($RollbackFile)) { $activeSwitches.Add(("RollbackFile={0}" -f $RollbackFile)) }
$switchDetail = if ($activeSwitches.Count -gt 0) { "; Switches=" + ($activeSwitches -join ",") } else { "" }
if (-not $PSCmdlet.ShouldProcess($targetDesc, ("Execute reversible YT5760B debloat/optimization (Mode={0}{1})" -f $Mode, $switchDetail))) {
    return
}

$paths = Get-BenchPathSet -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $validatedSerial

Write-Host "[DEBLOAT] Mode   : $Mode" -ForegroundColor Cyan
Write-Host "[DEBLOAT] ADB    : $adb" -ForegroundColor Cyan
Write-Host "[DEBLOAT] Device : $deviceSerial" -ForegroundColor Cyan
Write-Host "[DEBLOAT] Guards : Allowlist=24 Cat A | DenyGuard=89 (82 Cat C + 7 explicit guards) | Overlap=0" -ForegroundColor Green

# FEAT-004: Warn explicitly when ApplySafe-only switches are passed under Preview or Rollback
if ($Mode -cne "ApplySafe") {
    $ignoredApplySwitches = New-Object System.Collections.Generic.List[string]
    if ($ApplySafeSettings) { $ignoredApplySwitches.Add("-ApplySafeSettings") }
    if ($ApplyBackgroundLockdown) { $ignoredApplySwitches.Add("-ApplyBackgroundLockdown") }
    if ($SwitchToAospIme) { $ignoredApplySwitches.Add("-SwitchToAospIme") }
    if ($OptimizeDailyApps) { $ignoredApplySwitches.Add("-OptimizeDailyApps") }
    if ($Force) { $ignoredApplySwitches.Add("-Force") }
    if ($ignoredApplySwitches.Count -gt 0) {
        Write-Warning ("[DEBLOAT] Switch(es) {0} have no effect under -Mode {1}; pass -Mode ApplySafe to apply mutations." -f ($ignoredApplySwitches -join ", "), $Mode)
    }
}

[void](Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial)

if ($Mode -eq "Preview") {
    $enabledPkgs = Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "enabled"
    $disabledPkgs = Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "disabled"
    $enabledSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $enabledPkgs) { [void]$enabledSet.Add($p) }
    $disabledSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $disabledPkgs) { [void]$disabledSet.Add($p) }

    $memInfo = Get-MeminfoRamSummary -AdbPath $adb -Serial $deviceSerial
    $pssByPkg = Get-LivePssByPackage -MeminfoLines $memInfo.RawLines

    Write-Host ""
    Write-Host "=== CATEGORY A ALLOWLIST PREVIEW (24 PACKAGES - READ-ONLY) ===" -ForegroundColor Cyan
    $wouldDisableCount = 0
    $alreadyDisabledCount = 0
    $notInstalledCount = 0
    $livePssTotalKb = [long]0
    $inv = [System.Globalization.CultureInfo]::InvariantCulture

    foreach ($pkg in $SafeAllowlistPackages) {
        $pssNote = ""
        if ($pssByPkg.ContainsKey($pkg)) {
            $kb = $pssByPkg[$pkg]
            $livePssTotalKb += $kb
            $mibStr = ($kb / 1024.0).ToString("F1", $inv)
            $pssNote = ("  [live PSS: {0} MiB]" -f $mibStr)
        }
        if ($enabledSet.Contains($pkg)) {
            $wouldDisableCount++
            Write-Host ("  [WOULD DISABLE]    {0}{1}" -f $pkg, $pssNote) -ForegroundColor Yellow
        } elseif ($disabledSet.Contains($pkg)) {
            $alreadyDisabledCount++
            Write-Host ("  [ALREADY DISABLED] {0}" -f $pkg) -ForegroundColor DarkGray
        } else {
            $notInstalledCount++
            Write-Host ("  [NOT INSTALLED]    {0}" -f $pkg) -ForegroundColor DarkGray
        }
    }

    Write-Host ""
    $totalMibStr = ($livePssTotalKb / 1024.0).ToString("F1", $inv)
    Write-Host ("Summary: {0} would disable | {1} already disabled | {2} not installed | Live PSS among allowlist: {3} MiB" -f `
        $wouldDisableCount, $alreadyDisabledCount, $notInstalledCount, $totalMibStr) -ForegroundColor Cyan

    Write-Host ""
    Write-Host ("=== SAFE SETTINGS PREVIEW ({0} settings; applied only with -Mode ApplySafe -ApplySafeSettings) ===" -f $SafeSettingsSpec.Count) -ForegroundColor Cyan
    $previewQuerySpecs = @($SafeSettingsSpec | Where-Object { -not ($_.Namespace -ceq "system" -and $_.Key -ceq "CURNAVIAPP" -and (-not $enabledSet.Contains("ru.yandex.yandexmaps"))) })
    $previewSettingsMap = Get-AndroidSettingsBatch -AdbPath $adb -Serial $deviceSerial -Specs $previewQuerySpecs
    foreach ($spec in $SafeSettingsSpec) {
        if ($spec.Namespace -ceq "system" -and $spec.Key -ceq "CURNAVIAPP" -and (-not $enabledSet.Contains("ru.yandex.yandexmaps"))) {
            Write-Host "  [SKIP NO APP ] system/CURNAVIAPP: skipped because 'ru.yandex.yandexmaps' is not installed/enabled" -ForegroundColor DarkGray
            continue
        }
        $sKey = "{0}/{1}" -f $spec.Namespace, $spec.Key
        $hasVal = $previewSettingsMap.ContainsKey($sKey) -and ($null -ne $previewSettingsMap[$sKey])
        if (-not $hasVal) {
            Write-Warning ("  [QUERY ERROR ] {0}: ADB settings query failed (cannot preview target '{1}')" -f $sKey, $spec.TargetValue)
            Write-Host ("  [QUERY ERROR ] {0}: current='<query error>' -> target='{1}' ({2})" -f $sKey, $spec.TargetValue, $spec.Description) -ForegroundColor Red
            continue
        }
        $cur = $previewSettingsMap[$sKey]
        $wasUnset = ($cur -eq "null")
        $alreadySet = Test-SettingMatchesTarget -OriginalValue $cur -OriginalWasUnset $wasUnset -TargetValue $spec.TargetValue
        $curDisp = if ($wasUnset) { "<unset>" } elseif ($cur.Length -eq 0) { "<empty>" } else { $cur }
        $tgtDisp = if ($spec.TargetValue.Length -eq 0) { "<empty>" } else { $spec.TargetValue }
        $tag = if ($alreadySet) { "OK/UNCHANGED" } else { "WOULD SET   " }
        $color = if ($alreadySet) { "DarkGray" } else { "Yellow" }
        Write-Host ("  [{0}] {1}/{2}: current='{3}' -> target='{4}' ({5})" -f $tag, $spec.Namespace, $spec.Key, $curDisp, $tgtDisp, $spec.Description) -ForegroundColor $color
    }

    Write-Host ""
    Write-Host "=== BACKGROUND LOCKDOWN PREVIEW (applied only with -Mode ApplySafe -ApplyBackgroundLockdown) ===" -ForegroundColor Cyan
    $wlRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys deviceidle whitelist" -TimeoutSec 20 -AllowNonZero
    $wlQueryOk = Test-AdbShellMutationSucceeded -Result $wlRes
    if (-not $wlQueryOk) {
        Write-Warning ("  [QUERY ERROR] dumpsys deviceidle whitelist failed (exit={0}): {1}" -f $wlRes.ExitCode, $wlRes.Combined.Trim())
    }
    foreach ($lspec in $BackgroundLockdownSpec) {
        $pkg = $lspec.Package
        if (-not $enabledSet.Contains($pkg)) {
            Write-Host ("  [NOT INSTALLED/DISABLED] {0}" -f $pkg) -ForegroundColor DarkGray
            continue
        }
        $quotedPkg = Format-PosixSingleQuoted -Value $pkg
        $wlInfo = if ($wlQueryOk) { Test-PackageInDeviceIdleWhitelist -Lines $wlRes.Lines -PackageName $pkg } else { $null }
        $bktRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("am get-standby-bucket {0}" -f $quotedPkg) -TimeoutSec 20 -AllowNonZero
        $bktQueryOk = Test-AdbShellMutationSucceeded -Result $bktRes
        $curBkt = if ($bktQueryOk) { ConvertTo-StandbyBucketName -RawValue $bktRes.StdOut } else { "" }
        $bktText = if (-not $bktQueryOk) {
            Write-Warning ("  [QUERY ERROR] am get-standby-bucket {0} failed (exit={1}): {2}" -f $pkg, $bktRes.ExitCode, $bktRes.Combined.Trim())
            "bucket=<query error>"
        } elseif ([string]::IsNullOrEmpty($curBkt)) {
            "bucket=<unparsed:$($bktRes.StdOut.Trim())>"
        } elseif (Test-StandbyBucketShouldChange -CurrentBucket $curBkt -TargetBucket $lspec.StandbyBucket) {
            "bucket=${curBkt}->$($lspec.StandbyBucket)"
        } else {
            "bucket=${curBkt}(unchanged)"
        }
        $opsSummary = New-Object System.Collections.Generic.List[string]
        if ($lspec.AppOps.Count -gt 0) {
            $aoRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("cmd appops get {0}" -f $quotedPkg) -TimeoutSec 20 -AllowNonZero
            if (Test-AdbShellMutationSucceeded -Result $aoRes) {
                foreach ($opSpec in $lspec.AppOps) {
                    $curMode = ConvertFrom-AppOpsGetOutput -Lines $aoRes.Lines -OpName $opSpec.Op
                    if ($curMode -ceq $opSpec.Mode) {
                        $opsSummary.Add(("{0}:{1}(unchanged)" -f $opSpec.Op, $curMode))
                    } else {
                        $opsSummary.Add(("{0}:{1}->{2}" -f $opSpec.Op, $curMode, $opSpec.Mode))
                    }
                }
            } else {
                Write-Warning ("  [QUERY ERROR] cmd appops get {0} failed (exit={1}): {2}" -f $pkg, $aoRes.ExitCode, $aoRes.Combined.Trim())
                $opsSummary.Add("appops=<query error>")
            }
        }
        $wlText = if (-not $wlQueryOk) {
            "whitelist=<query error>"
        } elseif (Test-LockdownWhitelistShouldRemove -RemoveRequested ([bool]$lspec.RemoveFromDeviceIdleWhitelist) -InWhitelist ([bool]$wlInfo.InWhitelist) -Scope $wlInfo.Scope) {
            "whitelist=user->remove"
        } elseif ($lspec.RemoveFromDeviceIdleWhitelist) {
            "whitelist=$($wlInfo.Scope)(unchanged)"
        } else {
            "whitelist=untouched"
        }
        $opsText = if ($opsSummary.Count -gt 0) { ($opsSummary -join ", ") } else { "appops=untouched" }
        Write-Host ("  [{0}] {1} | {2} | {3}" -f $pkg, $wlText, $bktText, $opsText) -ForegroundColor Gray
    }

    Write-Host ""
    Write-Host "=== AOSP IME SWITCH PREVIEW (applied only with -Mode ApplySafe -SwitchToAospIme) ===" -ForegroundColor Cyan
    $curIme = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace "secure" -Key "default_input_method"
    $curImeDisp = if ($null -eq $curIme) {
        Write-Warning "  [QUERY ERROR] Failed to read secure/default_input_method during Preview."
        "<query error>"
    } else {
        $curIme
    }
    $aospAvail = $enabledSet.Contains($AospImePackage)
    $gboardState = if ($enabledSet.Contains($GboardPackage)) { "enabled" } elseif ($disabledSet.Contains($GboardPackage)) { "disabled" } else { "not_installed" }
    Write-Host ("  default_input_method='{0}' -> target='{1}' | AOSP IME enabled={2} | Gboard={3}" -f $curImeDisp, $AospImeId, $aospAvail, $gboardState) -ForegroundColor Gray

    Write-Host ""
    Write-Host "=== ART SPEED-PROFILE PREVIEW (applied only with -Mode ApplySafe -OptimizeDailyApps) ===" -ForegroundColor Cyan
    foreach ($optPkg in $OptimizeDailyAppsPackages) {
        if ($enabledSet.Contains($optPkg)) {
            Write-Host ("  [WOULD COMPILE speed-profile] {0}" -f $optPkg) -ForegroundColor Gray
        } else {
            Write-Host ("  [SKIP NOT ENABLED]            {0}" -f $optPkg) -ForegroundColor DarkGray
        }
    }

    Write-Host ""
    Write-Host "=== CURRENT RAM SUMMARY (dumpsys meminfo) ===" -ForegroundColor Cyan
    foreach ($ml in $memInfo.SummaryLines) { Write-Host ("  {0}" -f $ml) -ForegroundColor Gray }
    Write-Host ""
    Write-Host "Preview finished (0 changes made). Example ApplySafe:" -ForegroundColor Green
    Write-Host "  .\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown" -ForegroundColor Green
    exit 0
}

if ($Mode -eq "ApplySafe") {
    # Require a valid serial-matched pre-debloat backup from 01-backup.ps1 unless -Force is explicitly supplied
    try {
        $verifiedBackupDir = Assert-ValidPreDebloatBackup -BackupsRoot $paths.BackupsRoot -DeviceSerial $deviceSerial
        Write-Host ("[DEBLOAT] Verified pre-debloat backup: {0}" -f $verifiedBackupDir) -ForegroundColor Green
    } catch {
        if (-not $Force) {
            throw
        }
        Write-Warning ("[DEBLOAT] Backup gate bypassed because -Force was passed: {0}" -f $_.Exception.Message)
    }

    $memBefore = Get-MeminfoRamSummary -AdbPath $adb -Serial $deviceSerial
    $enabledPkgs = Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "enabled"
    $disabledPkgs = Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "disabled"
    $enabledSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $enabledPkgs) { [void]$enabledSet.Add($p) }
    $disabledSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $disabledPkgs) { [void]$disabledSet.Add($p) }

    # 1. Plan Category A package disables
    $preStatePackages = New-Object System.Collections.Generic.List[object]
    $plannedToDisable = New-Object System.Collections.Generic.List[string]
    foreach ($pkg in $SafeAllowlistPackages) {
        Assert-PackageSafeToDisable -PackageName $pkg -AllowSet $allowSet -DenySet $denySet
        $state = if ($enabledSet.Contains($pkg)) {
            $plannedToDisable.Add($pkg)
            "enabled"
        } elseif ($disabledSet.Contains($pkg)) {
            "disabled"
        } else {
            "not_installed"
        }
        $preStatePackages.Add([PSCustomObject]@{
            package  = $pkg
            preState = $state
        })
    }

    # 2. Plan Safe Settings changes (skipping already-matching settings!)
    $settingsRecords = New-Object System.Collections.Generic.List[object]
    $settingsNeedChange = $false
    $applyQuerySpecs = @($SafeSettingsSpec | Where-Object { -not ($_.Namespace -ceq "system" -and $_.Key -ceq "CURNAVIAPP" -and (-not $enabledSet.Contains("ru.yandex.yandexmaps"))) })
    $applySettingsMap = Get-AndroidSettingsBatch -AdbPath $adb -Serial $deviceSerial -Specs $applyQuerySpecs -ThrowOnError
    foreach ($spec in $SafeSettingsSpec) {
        if ($spec.Namespace -ceq "system" -and $spec.Key -ceq "CURNAVIAPP" -and (-not $enabledSet.Contains("ru.yandex.yandexmaps"))) {
            if ($ApplySafeSettings) {
                Write-Warning "[DEBLOAT] Skipping system/CURNAVIAPP binding: 'ru.yandex.yandexmaps' is not installed/enabled on device."
            }
            continue
        }
        $sKey = "{0}/{1}" -f $spec.Namespace, $spec.Key
        if ((-not $applySettingsMap.ContainsKey($sKey)) -or ($null -eq $applySettingsMap[$sKey])) {
            throw ("ApplySafe aborted: batch settings query returned missing/null entry for '{0}'." -f $sKey)
        }
        $cur = $applySettingsMap[$sKey]
        $wasUnset = ($cur -eq "null")
        $origVal = if ($wasUnset) { $null } else { $cur }
        $alreadyTarget = Test-SettingMatchesTarget -OriginalValue $origVal -OriginalWasUnset $wasUnset -TargetValue $spec.TargetValue
        if ($ApplySafeSettings -and (-not $alreadyTarget)) {
            if ((-not $wasUnset) -and (-not (Test-SafeRollbackSettingValue -Namespace $spec.Namespace -Key $spec.Key -Value $origVal))) {
                throw ("ApplySafe aborted: captured original setting '{0}' value '{1}' failed rollback validator (refusing to create an un-rollbackable manifest)." -f $sKey, $origVal)
            }
            $settingsNeedChange = $true
        }
        $settingsRecords.Add([PSCustomObject]@{
            namespace        = $spec.Namespace
            key              = $spec.Key
            originalValue    = $origVal
            originalWasUnset = $wasUnset
            targetValue      = $spec.TargetValue
            alreadyMatched   = $alreadyTarget
            applied          = $false
        })
    }

    # 3. Plan optional Background Lockdown changes
    $lockdownRecords = New-Object System.Collections.Generic.List[object]
    $lockdownNeedsChange = $false
    if ($ApplyBackgroundLockdown) {
        $wlPreRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "dumpsys deviceidle whitelist" -TimeoutSec 20 -AllowNonZero
        if (-not (Test-AdbShellMutationSucceeded -Result $wlPreRes)) {
            throw ("Failed to query deviceidle whitelist during ApplySafe planning (exit {0}): {1}" -f $wlPreRes.ExitCode, $wlPreRes.Combined.Trim())
        }
        foreach ($lspec in $BackgroundLockdownSpec) {
            Confirm-PackageSafeForBackgroundLockdown -PackageName $lspec.Package
            if (-not $enabledSet.Contains($lspec.Package)) {
                continue
            }
            $quotedPkg = Format-PosixSingleQuoted -Value $lspec.Package
            $wlInfo = Test-PackageInDeviceIdleWhitelist -Lines $wlPreRes.Lines -PackageName $lspec.Package
            $bktRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("am get-standby-bucket {0}" -f $quotedPkg) -TimeoutSec 20 -AllowNonZero
            if (-not (Test-AdbShellMutationSucceeded -Result $bktRes)) {
                throw ("Failed to query standby-bucket for '{0}' during ApplySafe planning (exit {1}): {2}" -f $lspec.Package, $bktRes.ExitCode, $bktRes.Combined.Trim())
            }
            $origBucketRaw = $bktRes.StdOut.Trim()
            $origBucket = ConvertTo-StandbyBucketName -RawValue $origBucketRaw
            if ([string]::IsNullOrEmpty($origBucket)) {
                throw ("Failed to parse standby-bucket '{0}' for '{1}' during ApplySafe planning." -f $origBucketRaw, $lspec.Package)
            }

            $appOpRecs = New-Object System.Collections.Generic.List[object]
            $needAnyOp = $false
            if ($lspec.AppOps.Count -gt 0) {
                $aoRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("cmd appops get {0}" -f $quotedPkg) -TimeoutSec 20 -AllowNonZero
                if (-not (Test-AdbShellMutationSucceeded -Result $aoRes)) {
                    throw ("Failed to query appops for '{0}' during ApplySafe planning (exit {1}): {2}" -f $lspec.Package, $aoRes.ExitCode, $aoRes.Combined.Trim())
                }
                foreach ($opSpec in $lspec.AppOps) {
                    $origMode = ConvertFrom-AppOpsGetOutput -Lines $aoRes.Lines -OpName $opSpec.Op
                    $opAlreadySet = ($origMode -eq $opSpec.Mode)
                    if (-not $opAlreadySet) { $needAnyOp = $true }
                    $appOpRecs.Add([PSCustomObject]@{
                        op           = $opSpec.Op
                        originalMode = $origMode
                        targetMode   = $opSpec.Mode
                        applied      = $false
                    })
                }
            }

            $needWhitelistRemove = Test-LockdownWhitelistShouldRemove -RemoveRequested ([bool]$lspec.RemoveFromDeviceIdleWhitelist) -InWhitelist ([bool]$wlInfo.InWhitelist) -Scope $wlInfo.Scope
            $needBucketChange = Test-StandbyBucketShouldChange -CurrentBucket $origBucket -TargetBucket $lspec.StandbyBucket
            if ($needWhitelistRemove -or $needBucketChange -or $needAnyOp) {
                $lockdownNeedsChange = $true
            }

            $lockdownRecords.Add([PSCustomObject]@{
                package                       = $lspec.Package
                removeFromDeviceIdleWhitelist = [bool]$lspec.RemoveFromDeviceIdleWhitelist
                originalInWhitelist           = [bool]$wlInfo.InWhitelist
                originalWhitelistScope        = $wlInfo.Scope
                whitelistRemoved              = $false
                originalStandbyBucket         = $origBucket
                originalStandbyBucketRaw      = $origBucketRaw
                targetStandbyBucket           = $lspec.StandbyBucket
                bucketShouldChange            = [bool]$needBucketChange
                standbyBucketApplied          = $false
                appOps                        = @($appOpRecs.ToArray())
            })
        }
    }

    # 4. Plan optional AOSP IME switch (batched 2->1 settings query for PERF-004)
    $imeRecord = $null
    $imeNeedsChange = $false
    if ($SwitchToAospIme) {
        $imeCfg = Get-DebloatImeCatalogConfig
        $aospAvailable = $enabledSet.Contains($imeCfg.AospImePackage)
        $imeSettingSpecs = @(
            [PSCustomObject]@{ Namespace = "secure"; Key = "default_input_method" },
            [PSCustomObject]@{ Namespace = "secure"; Key = "enabled_input_methods" }
        )
        $imeSettingsMap = Get-AndroidSettingsBatch -AdbPath $adb -Serial $deviceSerial -Specs $imeSettingSpecs -ThrowOnError
        if ((-not $imeSettingsMap.ContainsKey("secure/default_input_method")) -or ($null -eq $imeSettingsMap["secure/default_input_method"]) -or
            (-not $imeSettingsMap.ContainsKey("secure/enabled_input_methods")) -or ($null -eq $imeSettingsMap["secure/enabled_input_methods"])) {
            throw "ApplySafe aborted: batch IME settings query returned missing/null entry for default_input_method or enabled_input_methods."
        }
        $origDefaultIme = $imeSettingsMap["secure/default_input_method"]
        $origDefaultImeUnset = ($origDefaultIme -eq "null")
        $origEnabledImes = $imeSettingsMap["secure/enabled_input_methods"]
        $origEnabledImesUnset = ($origEnabledImes -eq "null")
        $gboardPreState = if ($enabledSet.Contains($imeCfg.GboardPackage)) { "enabled" } elseif ($disabledSet.Contains($imeCfg.GboardPackage)) { "disabled" } else { "not_installed" }
        $needImeSet = $aospAvailable -and ($origDefaultImeUnset -or ($origDefaultIme -cne $imeCfg.AospImeId))
        $needGboardDisable = $aospAvailable -and ($gboardPreState -ceq "enabled")
        if ($aospAvailable -and ($needImeSet -or $needGboardDisable)) {
            if ((-not $origDefaultImeUnset) -and (-not (Test-SafeRollbackImeId -Value $origDefaultIme))) {
                throw ("ApplySafe aborted: captured original secure/default_input_method '{0}' failed rollback validator." -f $origDefaultIme)
            }
            if ((-not $origEnabledImesUnset) -and (-not (Test-SafeRollbackEnabledImeList -Value $origEnabledImes))) {
                throw ("ApplySafe aborted: captured original secure/enabled_input_methods '{0}' failed rollback validator." -f $origEnabledImes)
            }
        }
        if (-not $aospAvailable) {
            Write-Warning ("[DEBLOAT] -SwitchToAospIme skipped: '{0}' is not installed/enabled on device." -f $imeCfg.AospImePackage)
        } elseif ($needImeSet -or $needGboardDisable) {
            $imeNeedsChange = $true
        }
        $imeRecord = [PSCustomObject]@{
            targetIme                   = $imeCfg.AospImeId
            aospPackage                 = $imeCfg.AospImePackage
            aospAvailable               = $aospAvailable
            originalDefaultIme          = if ($origDefaultImeUnset) { $null } else { $origDefaultIme }
            originalDefaultImeWasUnset  = $origDefaultImeUnset
            originalEnabledImes         = if ($origEnabledImesUnset) { $null } else { $origEnabledImes }
            originalEnabledImesWasUnset = $origEnabledImesUnset
            gboardPackage               = $imeCfg.GboardPackage
            gboardPreState              = $gboardPreState
            imeSwitched                 = $false
            gboardDisabledByScript      = $false
        }
    }

    # 5. Plan optional ART speed-profile optimization
    $plannedToOptimize = New-Object System.Collections.Generic.List[string]
    if ($OptimizeDailyApps) {
        foreach ($optPkg in $OptimizeDailyAppsPackages) {
            if ($enabledSet.Contains($optPkg)) {
                $plannedToOptimize.Add($optPkg)
            }
        }
    }

    if ($plannedToDisable.Count -eq 0 -and (-not $settingsNeedChange) -and (-not $lockdownNeedsChange) -and (-not $imeNeedsChange) -and ($plannedToOptimize.Count -eq 0)) {
        Write-Host "[DEBLOAT] Nothing to change (0 enabled Category A packages, selected settings/tweaks already match target)." -ForegroundColor Green
        Write-Host "[DEBLOAT] Skipping new rollback manifest so existing rollback manifests remain intact." -ForegroundColor Gray
        exit 0
    }

    # Capture any existing rollback manifests BEFORE creating the new manifest
    $priorManifests = @(Get-DebloatRollbackManifestCandidate -BackupsRoot $paths.BackupsRoot -FileNamePattern $script:DebloatRollbackFilePattern)

    # CRITICAL: Atomically allocate & persist rollback manifest via FileMode.CreateNew BEFORE executing any mutating ADB command!
    $ts = Get-BenchTimestamp
    $manifestObj = [PSCustomObject]@{
        schemaVersion              = 2
        timestamp                  = $ts
        createdAtUtc               = (Get-Date).ToUniversalTime().ToString("o")
        serial                     = $deviceSerial
        status                     = "in_progress"
        packagesPlannedToDisable   = @($plannedToDisable.ToArray())
        packagesDisabledByScript   = @()
        preStatePackages           = @($preStatePackages.ToArray())
        applySafeSettings          = [bool]$ApplySafeSettings
        settingsChanges            = @($settingsRecords.ToArray())
        applyBackgroundLockdown    = [bool]$ApplyBackgroundLockdown
        backgroundLockdownChanges  = @($lockdownRecords.ToArray())
        applySwitchToAospIme       = [bool]$SwitchToAospIme
        imeChange                  = $imeRecord
        applyOptimizeDailyApps     = [bool]$OptimizeDailyApps
        dailyAppsPlannedToOptimize = @($plannedToOptimize.ToArray())
        dailyAppsCompiled          = @()
        meminfoBefore              = $memBefore.SummaryLines
        meminfoAfter               = @()
    }
    $manifestPath = New-UniqueUtf8File -ParentDir $paths.BackupsRoot -BaseName ("debloat-rollback-{0}" -f $ts) -Extension ".json" -Content (($manifestObj | ConvertTo-Json -Depth 8) + "`n")
    Write-Host "[DEBLOAT] Rollback manifest written BEFORE changes: $manifestPath" -ForegroundColor Green

    $disabledByScript = New-Object System.Collections.Generic.List[string]
    $failedDisables = New-Object System.Collections.Generic.List[string]
    $failedSettings = New-Object System.Collections.Generic.List[string]
    $failedLockdown = New-Object System.Collections.Generic.List[string]
    $failedIme = New-Object System.Collections.Generic.List[string]
    $dailyAppsCompiled = New-Object System.Collections.Generic.List[string]
    $failedOptimizes = New-Object System.Collections.Generic.List[string]
    $verifyMissing = New-Object System.Collections.Generic.List[string]
    $applyHasErrors = $false
    $applyCompletedNormally = $false
    $memAfter = [PSCustomObject]@{ SummaryLines = @(); RawLines = @() }

    try {
        # Execute 1: Category A package disables
        foreach ($pkg in $plannedToDisable) {
            Assert-PackageSafeToDisable -PackageName $pkg -AllowSet $allowSet -DenySet $denySet
            $disRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("pm disable-user --user 0 {0}" -f (Format-PosixSingleQuoted -Value $pkg)) -TimeoutSec 30 -AllowNonZero
            if ($disRes.ExitCode -eq 0 -and ($disRes.Combined -match 'disabled-user|new state:\s*disabled')) {
                $disabledByScript.Add($pkg)
                Write-Host ("  [DISABLED] {0}" -f $pkg) -ForegroundColor Green
            } else {
                $failedDisables.Add($pkg)
                Write-Warning ("  [FAILED]   {0} (exit={1}): {2}" -f $pkg, $disRes.ExitCode, $disRes.Combined.Trim())
            }
        }

        # Execute 2: Pie-verified Safe Settings
        if ($ApplySafeSettings) {
            Write-Host "[DEBLOAT] Applying Pie-verified reversible safe settings..." -ForegroundColor Cyan
            foreach ($rec in $settingsRecords) {
                if (Test-SettingMatchesTarget -OriginalValue $rec.originalValue -OriginalWasUnset ([bool]$rec.originalWasUnset) -TargetValue $rec.targetValue) {
                    $rec.applied = $false
                    Write-Host ("  [SETTING SKIP] {0}/{1} already '{2}'" -f $rec.namespace, $rec.key, $rec.targetValue) -ForegroundColor DarkGray
                    continue
                }
                $cmd = Format-AndroidSettingPutCommand -Namespace $rec.namespace -Key $rec.key -Value $rec.targetValue
                $setRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $cmd -TimeoutSec 20 -AllowNonZero
                if (Test-AdbShellMutationSucceeded -Result $setRes) {
                    $rec.applied = $true
                    Write-Host ("  [SETTING OK]   {0}/{1} = '{2}'" -f $rec.namespace, $rec.key, $rec.targetValue) -ForegroundColor Green
                } else {
                    $failedSettings.Add(("{0}/{1}" -f $rec.namespace, $rec.key))
                    Write-Warning ("  [SETTING FAIL] {0}/{1} (exit={2}): {3}" -f $rec.namespace, $rec.key, $setRes.ExitCode, $setRes.Combined.Trim())
                }
            }
        } else {
            Write-Host "[DEBLOAT] -ApplySafeSettings not passed; settings left untouched." -ForegroundColor DarkGray
        }

        # Execute 3: Optional Background Lockdown (deviceidle whitelist, standby-bucket, AppOps)
        if ($ApplyBackgroundLockdown) {
            Write-Host "[DEBLOAT] Applying reversible background lockdown..." -ForegroundColor Cyan
            foreach ($lrec in $lockdownRecords) {
                Confirm-PackageSafeForBackgroundLockdown -PackageName $lrec.package
                $quotedPkg = Format-PosixSingleQuoted -Value $lrec.package

                if (Test-LockdownWhitelistShouldRemove -RemoveRequested ([bool]$lrec.removeFromDeviceIdleWhitelist) -InWhitelist ([bool]$lrec.originalInWhitelist) -Scope $lrec.originalWhitelistScope) {
                    $wlCmd = "dumpsys deviceidle whitelist {0}" -f (Format-PosixSingleQuoted -Value ("-" + $lrec.package))
                    $wlRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $wlCmd -TimeoutSec 20 -AllowNonZero
                    if (Test-AdbShellMutationSucceeded -Result $wlRes) {
                        $lrec.whitelistRemoved = $true
                        Write-Host ("  [LOCKDOWN OK]   {0}: removed from deviceidle whitelist" -f $lrec.package) -ForegroundColor Green
                    } else {
                        $failedLockdown.Add(("{0}:deviceidle" -f $lrec.package))
                        Write-Warning ("  [LOCKDOWN FAIL] {0} deviceidle whitelist remove: {1}" -f $lrec.package, $wlRes.Combined.Trim())
                    }
                }

                if ($lrec.bucketShouldChange -and (Test-StandbyBucketShouldChange -CurrentBucket $lrec.originalStandbyBucket -TargetBucket $lrec.targetStandbyBucket)) {
                    $bktCmd = "am set-standby-bucket {0} {1}" -f $quotedPkg, (Format-PosixSingleQuoted -Value $lrec.targetStandbyBucket)
                    $bktRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $bktCmd -TimeoutSec 20 -AllowNonZero
                    if (Test-AdbShellMutationSucceeded -Result $bktRes) {
                        $lrec.standbyBucketApplied = $true
                        Write-Host ("  [LOCKDOWN OK]   {0}: standby-bucket -> {1} (was {2})" -f $lrec.package, $lrec.targetStandbyBucket, $lrec.originalStandbyBucket) -ForegroundColor Green
                    } else {
                        $failedLockdown.Add(("{0}:standby-bucket" -f $lrec.package))
                        Write-Warning ("  [LOCKDOWN FAIL] {0} set-standby-bucket: {1}" -f $lrec.package, $bktRes.Combined.Trim())
                    }
                }

                foreach ($opRec in @($lrec.appOps)) {
                    if ($opRec.originalMode -eq $opRec.targetMode) {
                        $opRec.applied = $false
                        Write-Host ("  [LOCKDOWN SKIP] {0} {1} already '{2}'" -f $lrec.package, $opRec.op, $opRec.targetMode) -ForegroundColor DarkGray
                        continue
                    }
                    $opCmd = "cmd appops set {0} {1} {2}" -f $quotedPkg, (Format-PosixSingleQuoted -Value $opRec.op), (Format-PosixSingleQuoted -Value $opRec.targetMode)
                    $opRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $opCmd -TimeoutSec 20 -AllowNonZero
                    if (Test-AdbShellMutationSucceeded -Result $opRes) {
                        $opRec.applied = $true
                        Write-Host ("  [LOCKDOWN OK]   {0}: appops {1} = {2} (was {3})" -f $lrec.package, $opRec.op, $opRec.targetMode, $opRec.originalMode) -ForegroundColor Green
                    } else {
                        $failedLockdown.Add(("{0}:{1}" -f $lrec.package, $opRec.op))
                        Write-Warning ("  [LOCKDOWN FAIL] {0} appops {1}: {2}" -f $lrec.package, $opRec.op, $opRes.Combined.Trim())
                    }
                }
            }
        }

        # Execute 4: Optional AOSP IME Switch (only if AOSP LatinIME is installed & verified enabled in IMMS!)
        if ($SwitchToAospIme -and $null -ne $imeRecord -and $imeRecord.aospAvailable) {
            Write-Host "[DEBLOAT] Switching default IME to AOSP LatinIME (reversible)..." -ForegroundColor Cyan
            $quotedAospIme = Format-PosixSingleQuoted -Value $imeRecord.targetIme
            $aospActive = (-not $imeRecord.originalDefaultImeWasUnset) -and ($imeRecord.originalDefaultIme -ceq $imeRecord.targetIme)

            $testAospEnabledInImms = {
                param([string]$TargetId)
                $listRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "ime list -s" -TimeoutSec 20 -AllowNonZero
                if (-not (Test-AdbShellMutationSucceeded -Result $listRes)) {
                    return $false
                }
                foreach ($ln in @($listRes.Lines)) {
                    if ($null -ne $ln -and ($ln.Trim() -ceq $TargetId)) {
                        return $true
                    }
                }
                return $false
            }

            if (-not $aospActive) {
                $imeEnRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("ime enable {0}" -f $quotedAospIme) -TimeoutSec 20 -AllowNonZero
                $imeSetRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("ime set {0}" -f $quotedAospIme) -TimeoutSec 20 -AllowNonZero
                $verifyIme = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace "secure" -Key "default_input_method"
                if ((Test-AdbShellMutationSucceeded -Result $imeSetRes) -and ($verifyIme -ceq $imeRecord.targetIme)) {
                    $imeRecord.imeSwitched = $true
                    $aospActive = $true
                    Write-Host ("  [IME OK]   default_input_method = {0}" -f $imeRecord.targetIme) -ForegroundColor Green
                } else {
                    $failedIme.Add("ime_set_aosp")
                    Write-Warning ("  [IME FAIL] Could not switch to {0} (enable exit={1}, set exit={2}, live='{3}'): {4}" -f `
                        $imeRecord.targetIme, $imeEnRes.ExitCode, $imeSetRes.ExitCode, $verifyIme, $imeSetRes.Combined.Trim())
                }
            } else {
                Write-Host ("  [IME SKIP] default_input_method already '{0}'" -f $imeRecord.targetIme) -ForegroundColor DarkGray
            }

            if ($aospActive -and ($imeRecord.gboardPreState -ceq "enabled")) {
                $aospEnabledInImms = & $testAospEnabledInImms $imeRecord.targetIme
                if (-not $aospEnabledInImms) {
                    [void](Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("ime enable {0}" -f $quotedAospIme) -TimeoutSec 20 -AllowNonZero)
                    $aospEnabledInImms = & $testAospEnabledInImms $imeRecord.targetIme
                }
                if (-not $aospEnabledInImms) {
                    $failedIme.Add("aosp_ime_not_enabled_in_imms")
                    Write-Warning ("  [IME FAIL] Refusing to disable {0}: AOSP IME '{1}' is NOT listed as enabled in 'ime list -s'." -f $imeRecord.gboardPackage, $imeRecord.targetIme)
                } else {
                    if (($imeRecord.gboardPackage -cne $GboardPackage) -or $denySet.Contains($imeRecord.gboardPackage)) {
                        throw ("DENY-GUARD BLOCK: refusing to disable unexpected or protected IME package '{0}'." -f $imeRecord.gboardPackage)
                    }
                    $gbRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("pm disable-user --user 0 {0}" -f (Format-PosixSingleQuoted -Value $imeRecord.gboardPackage)) -TimeoutSec 30 -AllowNonZero
                    if ($gbRes.ExitCode -eq 0 -and ($gbRes.Combined -match 'disabled-user|new state:\s*disabled')) {
                        $imeRecord.gboardDisabledByScript = $true
                        Write-Host ("  [IME OK]   Disabled {0} (frees ~40-93 MiB Perceptible RAM)" -f $imeRecord.gboardPackage) -ForegroundColor Green
                    } else {
                        $failedIme.Add("disable_gboard")
                        Write-Warning ("  [IME FAIL] Failed to disable {0}: {1}" -f $imeRecord.gboardPackage, $gbRes.Combined.Trim())
                    }
                }
            }
        }

        # Execute 5: Optional ART speed-profile optimization for daily apps
        if ($OptimizeDailyApps -and $plannedToOptimize.Count -gt 0) {
            Write-Host ("[DEBLOAT] Running ART speed-profile compilation on {0} installed daily/OEM app(s)..." -f $plannedToOptimize.Count) -ForegroundColor Cyan
            foreach ($optPkg in $plannedToOptimize) {
                if ($optPkg -ceq "tools.hulauncher") {
                    $profInfo = Invoke-LauncherProfileInstallBroadcast -AdbPath $adb -Serial $deviceSerial
                    if ($profInfo.BroadcastSucceeded) {
                        Write-Host ("  [PROFILE OK]   tools.hulauncher INSTALL_PROFILE result={0}" -f $profInfo.ResultCode) -ForegroundColor Green
                    } else {
                        Write-Warning ("  [PROFILE WARN] tools.hulauncher INSTALL_PROFILE unexpected exit={0} result={1}: {2}" -f $profInfo.BroadcastResult.ExitCode, $profInfo.ResultCode, $profInfo.BroadcastResult.Combined.Trim())
                        if ($null -ne $profInfo.ProfileFileCheck -and (-not $profInfo.ProfileFileCheck.NonEmpty)) {
                            Write-Warning ("  [PROFILE WARN] Could not verify non-empty primary.prof/cur.prof (status={0}, bytes={1})." -f $profInfo.ProfileFileCheck.Status, $profInfo.ProfileFileCheck.MaxBytes)
                        }
                    }
                }
                $quotedOptPkg = Format-PosixSingleQuoted -Value $optPkg
                $compRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("cmd package compile -m speed-profile -f {0}" -f $quotedOptPkg) -TimeoutSec 180 -AllowNonZero
                if (Test-AdbShellMutationSucceeded -Result $compRes) {
                    $dailyAppsCompiled.Add($optPkg)
                    Write-Host ("  [DEXOPT OK]   {0}" -f $optPkg) -ForegroundColor Green
                } else {
                    $failedOptimizes.Add($optPkg)
                    Write-Warning ("  [DEXOPT FAIL] {0} (exit={1}): {2}" -f $optPkg, $compRes.ExitCode, $compRes.Combined.Trim())
                }
            }
        }

        # Verify disabled state via live pm list packages -d --user 0
        $disabledAfter = Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "disabled"
        $disabledAfterSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
        foreach ($p in $disabledAfter) { [void]$disabledAfterSet.Add($p) }

        foreach ($pkg in $disabledByScript) {
            if (-not $disabledAfterSet.Contains($pkg)) {
                $verifyMissing.Add($pkg)
            }
        }
        if ($null -ne $imeRecord -and $imeRecord.gboardDisabledByScript -and (-not $disabledAfterSet.Contains($imeRecord.gboardPackage))) {
            $verifyMissing.Add($imeRecord.gboardPackage)
        }

        $applyHasErrors = ($failedDisables.Count -gt 0) -or ($failedSettings.Count -gt 0) -or ($failedLockdown.Count -gt 0) -or ($failedIme.Count -gt 0) -or ($failedOptimizes.Count -gt 0) -or ($verifyMissing.Count -gt 0)
        $memAfter = Get-MeminfoRamSummary -AdbPath $adb -Serial $deviceSerial
        $manifestObj.status = if ($applyHasErrors) { "completed_with_errors" } else { "completed" }
        $manifestObj.meminfoAfter = $memAfter.SummaryLines
        $applyCompletedNormally = $true
    }
    finally {
        # Atomically persist final or partial progress (keeping status="in_progress" on mid-apply exception)
        $manifestObj.packagesDisabledByScript = @($disabledByScript.ToArray())
        $manifestObj.settingsChanges = @($settingsRecords.ToArray())
        $manifestObj.backgroundLockdownChanges = @($lockdownRecords.ToArray())
        $manifestObj.imeChange = $imeRecord
        $manifestObj.dailyAppsCompiled = @($dailyAppsCompiled.ToArray())
        if (-not $applyCompletedNormally) {
            $manifestObj.status = "in_progress"
        }
        Save-Utf8File -Path $manifestPath -Content (($manifestObj | ConvertTo-Json -Depth 8) + "`n") -Atomic
    }

    Write-Host ""
    Write-Host "=== VERIFICATION (pm list packages -d --user 0) ===" -ForegroundColor Cyan
    Write-Host ("  Disabled by script : {0} / {1} planned" -f $disabledByScript.Count, $plannedToDisable.Count) -ForegroundColor $(if ($failedDisables.Count -eq 0) { "Green" } else { "Yellow" })
    if ($OptimizeDailyApps) {
        Write-Host ("  ART speed-profile  : {0} / {1} compiled" -f $dailyAppsCompiled.Count, $plannedToOptimize.Count) -ForegroundColor $(if ($failedOptimizes.Count -eq 0) { "Green" } else { "Yellow" })
    }
    if ($failedDisables.Count -gt 0) {
        Write-Warning ("  Failed pm disable-user ({0}): {1}" -f $failedDisables.Count, ($failedDisables -join ", "))
    }
    if ($failedSettings.Count -gt 0) {
        Write-Warning ("  Failed settings put ({0}): {1}" -f $failedSettings.Count, ($failedSettings -join ", "))
    }
    if ($failedLockdown.Count -gt 0) {
        Write-Warning ("  Failed background lockdown ({0}): {1}" -f $failedLockdown.Count, ($failedLockdown -join ", "))
    }
    if ($failedIme.Count -gt 0) {
        Write-Warning ("  Failed IME switch ({0}): {1}" -f $failedIme.Count, ($failedIme -join ", "))
    }
    if ($failedOptimizes.Count -gt 0) {
        Write-Warning ("  Failed ART compile ({0}): {1}" -f $failedOptimizes.Count, ($failedOptimizes -join ", "))
    }
    if ($verifyMissing.Count -gt 0) {
        Write-Warning ("  Not shown in pm list packages -d: {0}" -f ($verifyMissing -join ", "))
    } elseif ($failedDisables.Count -eq 0) {
        Write-Host "  Live disabled check: PASS (all disabled packages confirmed)" -ForegroundColor Green
    }

    Write-Host ""
    Write-Host "=== RAM SUMMARY BEFORE vs AFTER (dumpsys meminfo) ===" -ForegroundColor Cyan
    Write-Host "  [BEFORE]" -ForegroundColor Yellow
    foreach ($ml in $memBefore.SummaryLines) { Write-Host ("    {0}" -f $ml) -ForegroundColor Gray }
    Write-Host "  [AFTER]" -ForegroundColor Green
    foreach ($ml in $memAfter.SummaryLines) { Write-Host ("    {0}" -f $ml) -ForegroundColor Gray }

    if ($priorManifests.Count -gt 0) {
        $priorPackageManifests = @(Find-PriorPackageRollbackManifest -ManifestFiles $priorManifests -DeviceSerial $deviceSerial)
        if ($priorPackageManifests.Count -gt 0) {
            $refPriorPath = $priorPackageManifests[0]
            Write-Host ""
            Write-Warning ("Earlier rollback manifest(s) exist for device '{0}' and are now shadowed by this newer manifest (current run disabled {1} package(s)). Running '-Mode Rollback' without -RollbackFile will ONLY restore this latest manifest." -f $deviceSerial, $disabledByScript.Count)
            Write-Host ("  Earlier rollback manifest : {0}" -f $refPriorPath) -ForegroundColor Yellow
            Write-Host ("  Rollback earlier packages : powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback -RollbackFile {0}" -f (Format-PsSingleQuoted -Value $refPriorPath)) -ForegroundColor Yellow
            if ($priorPackageManifests.Count -gt 1) {
                foreach ($extraPath in ($priorPackageManifests | Select-Object -Skip 1)) {
                    Write-Host ("  Additional earlier manifest: {0}" -f $extraPath) -ForegroundColor Yellow
                }
            }
        }
    }

    Write-Host ""
    Write-Host ("Rollback command: powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback -RollbackFile {0}" -f (Format-PsSingleQuoted -Value $manifestPath)) -ForegroundColor Yellow

    if ($applyHasErrors) {
        Write-Host ""
        Write-Host "================================================================" -ForegroundColor Red
        Write-Host ("  APPLYSAFE FINISHED WITH ERRORS (disables={0}, settings={1}, lockdown={2}, ime={3}, dexopt={4}, verify={5})" -f `
            $failedDisables.Count, $failedSettings.Count, $failedLockdown.Count, $failedIme.Count, $failedOptimizes.Count, $verifyMissing.Count) -ForegroundColor Red
        Write-Host "================================================================" -ForegroundColor Red
        exit 1
    }
    exit 0
}

if ($Mode -eq "Rollback") {
    $ok = Invoke-DebloatRollback `
        -AdbPath $adb `
        -DeviceSerial $deviceSerial `
        -BackupsRoot $paths.BackupsRoot `
        -BenchDir $PSScriptRoot `
        -RollbackFile $RollbackFile `
        -FileNamePattern $script:DebloatRollbackFilePattern
    if ($ok) { exit 0 } else { exit 1 }
}
