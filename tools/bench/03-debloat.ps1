<#
.SYNOPSIS
    Strict allowlist / deny-guard reversible debloat script for YT5760B (AutoChips AC8259SV / Android 9 Pie core).
    Default mode is read-only Preview. ApplySafe writes a JSON rollback manifest BEFORE any modification.
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings
    powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback
#>
param(
    [string]$Serial = "",
    [ValidateSet("Preview", "ApplySafe", "Rollback")]
    [string]$Mode = "Preview",
    [switch]$ApplySafeSettings,
    [string]$RollbackFile = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "bench-common.ps1")

# ==============================================================================
# STRICT ALLOWLIST: EXACTLY 24 VERIFIED CATEGORY A PACKAGES
# ==============================================================================
$SafeAllowlistPackages = @(
    "com.google.android.googlequicksearchbox",
    "com.xyauto.theme",
    "com.android.calllogbackup",
    "com.xyauto.android.autotest",
    "com.example",
    "com.xyauto.screensaver",
    "com.xyauto.wallpaper",
    "com.xy.lockscreen",
    "com.android.bookmarkprovider",
    "com.android.providers.partnerbookmarks",
    "com.android.emergency",
    "com.android.sharedstoragebackup",
    "com.android.wallpaperbackup",
    "com.google.android.printservice.recommendation",
    "com.google.android.onetimeinitializer",
    "com.google.android.partnersetup",
    "com.google.android.feedback",
    "com.google.android.apps.restore",
    "com.google.android.backuptransport",
    "com.google.android.syncadapters.calendar",
    "com.google.android.syncadapters.contacts",
    "com.android.internal.display.cutout.emulation.corner",
    "com.android.internal.display.cutout.emulation.double",
    "com.android.internal.display.cutout.emulation.tall"
)

# ==============================================================================
# HARDCODED DENY-GUARD: ALL 82 VERIFIED CATEGORY C PACKAGES + 7 EXPLICIT GUARDS (89)
# Verified character-for-character against YT5760B packages-full.txt (143/143).
# ==============================================================================
$DenyGuardPackages = @(
    # 4 pre-disabled baseline stubs (preserve untouched)
    "com.google.android.apps.maps",
    "com.google.android.apps.work.oobconfig",
    "com.google.android.ims",
    "com.google.android.webview",
    # 1 hidden legacy stub
    "com.android.fmradio",
    # 22 XYAuto / AutoChips hardware, audio, CAN, NavBar, ZLink & fallback HOME
    "com.acloud.stub.extradio",
    "com.autochips.bluetooth",
    "com.android.bluetooth",
    "com.bumblebee.remindeasy",
    "com.xyauto.services",
    "com.xyauto.Settings",
    "com.xyauto.sysconfig",
    "com.xyauto.dspSetting",
    "com.xygala.pvcanset",
    "com.kyhero.car.myhost",
    "com.kyhero.car.myhost2",
    "com.example.tmedia",
    "com.autochips.dvrmipi2",
    "com.autochips.quickbootmanager",
    "com.zjinnova.zlink",
    "com.xy.zlinkactivationcode",
    "com.android.launcher",
    "com.acloud.stub.logoselector",
    "com.pve.naviguide",
    "com.pve.apsbridge",
    "com.pve.appsetting",
    "com.pve.installapk",
    # 55 Android core, WebView, Telephony core & MTK GNSS/BSP
    "android",
    "android.auto_generated_rro__",
    "android.ext.services",
    "android.ext.shared",
    "com.google.android.ext.services",
    "com.google.android.ext.shared",
    "com.android.systemui",
    "com.android.systemui.theme.dark",
    "com.android.settings",
    "com.android.providers.settings",
    "com.android.providers.downloads",
    "com.android.providers.downloads.ui",
    "com.android.providers.media",
    "com.android.providers.calendar",
    "com.android.providers.contacts",
    "com.android.providers.blockednumber",
    "com.android.providers.userdictionary",
    "com.android.providers.telephony",
    "com.android.shell",
    "com.google.android.packageinstaller",
    "com.android.defcontainer",
    "com.android.chrome",
    "com.android.inputmethod.latin",
    "com.android.inputdevices",
    "com.android.keychain",
    "com.android.certinstaller",
    "com.android.captiveportallogin",
    "com.android.companiondevicemanager",
    "com.android.htmlviewer",
    "com.android.pacprocessor",
    "com.android.proxyhandler",
    "com.android.se",
    "com.android.statementservice",
    "com.android.storagemanager",
    "com.android.vpndialogs",
    "com.android.wallpapercropper",
    "com.android.wallpaperpicker",
    "com.android.documentsui",
    "com.android.externalstorage",
    "com.android.location.fused",
    "com.android.phone",
    "com.android.server.telecom",
    "com.android.mms.service",
    "com.android.carrierconfig",
    "com.android.carrierdefaultapp",
    "com.mediatek.simprocessor",
    "com.mediatek",
    "com.mediatek.location.lppe.main",
    "com.mediatek.location.mtknlp",
    "com.mediatek.nlpservice",
    "com.mediatek.ygps",
    "com.mediatek.lbs.em2.ui",
    "com.mediatek.miravision.ui",
    "com.mediatek.engineermode",
    "com.mediatek.filemanager",
    # 7 explicit project & safety boundaries: user app, 360 AVM cameras, handbrake safety hook, SIM telephony/SMS & active launcher
    "ru.kinopoisk",
    "com.baony.avm360",
    "com.pve.xy360view",
    "com.xy.brakecheck",
    "com.android.dialer",
    "com.android.messaging",
    "tools.hulauncher"
)

# 4 pre-disabled baseline stubs that Rollback must NEVER re-enable
$BaselinePreDisabledStubs = @(
    "com.google.android.apps.maps",
    "com.google.android.apps.work.oobconfig",
    "com.google.android.ims",
    "com.google.android.webview"
)

$SafeSettingsSpec = @(
    [PSCustomObject]@{ Namespace = "global"; Key = "xy_ext_bootstart0";            TargetValue = "";                       Description = "Disable CarScanner auto-boot (~131.5 MiB Cached + BLE GATT)" },
    [PSCustomObject]@{ Namespace = "system"; Key = "CURNAVIAPP";                   TargetValue = "ru.yandex.yandexmaps";   Description = "Bind hardware NAVI key to Yandex Maps" },
    [PSCustomObject]@{ Namespace = "global"; Key = "verifier_verify_adb_installs"; TargetValue = "0";                      Description = "Avoid Play Protect ADB install hangs" }
)

# ==============================================================================
# STARTUP SAFETY INVARIANT (ALWAYS RUNS BEFORE TOUCHING ADB)
# ==============================================================================
$allowSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
foreach ($p in $SafeAllowlistPackages) {
    if (-not $allowSet.Add($p)) {
        throw "SAFETY VIOLATION: duplicate package in SafeAllowlistPackages: $p"
    }
}
$denySet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
foreach ($p in $DenyGuardPackages) {
    if (-not $denySet.Add($p)) {
        throw "SAFETY VIOLATION: duplicate package in DenyGuardPackages: $p"
    }
}
if ($allowSet.Count -ne 24) {
    throw "SAFETY VIOLATION: SafeAllowlistPackages must contain exactly 24 Category A packages (found $($allowSet.Count))."
}
if ($denySet.Count -ne 89) {
    throw "SAFETY VIOLATION: DenyGuardPackages must contain exactly 89 packages (82 Cat C + 7 explicit guards; found $($denySet.Count))."
}
$overlap = New-Object System.Collections.Generic.List[string]
foreach ($p in $allowSet) {
    if ($denySet.Contains($p)) {
        $overlap.Add($p)
    }
}
if ($overlap.Count -gt 0) {
    throw ("SAFETY VIOLATION: allowlist intersects deny-guard: {0}" -f ($overlap -join ", "))
}
if ($allowSet.Contains("tools.hulauncher")) {
    throw "SAFETY VIOLATION: tools.hulauncher must NEVER appear in SafeAllowlistPackages."
}

function Assert-PackageSafeToDisable {
    param(
        [Parameter(Mandatory = $true)][string]$PackageName,
        [Parameter(Mandatory = $true)][System.Collections.Generic.HashSet[string]]$AllowSet,
        [Parameter(Mandatory = $true)][System.Collections.Generic.HashSet[string]]$DenySet
    )
    if ($PackageName -eq "tools.hulauncher") {
        throw "DENY-GUARD BLOCK: refusing to disable active launcher 'tools.hulauncher'."
    }
    if ($DenySet.Contains($PackageName)) {
        throw "DENY-GUARD BLOCK: package '$PackageName' is protected by hardcoded Deny-Guard."
    }
    if (-not $AllowSet.Contains($PackageName)) {
        throw "ALLOWLIST BLOCK: package '$PackageName' is NOT in the 24-package Category A allowlist."
    }
}

function Get-MeminfoRamSummaryLines {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial
    )
    $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "dumpsys meminfo" -TimeoutSec 60 -AllowNonZero
    $summary = New-Object System.Collections.Generic.List[string]
    if ($res.ExitCode -eq 0 -and $res.Lines.Count -gt 0) {
        foreach ($ln in $res.Lines) {
            if ($ln -match '^\s*(Total RAM:|Free RAM:|Used RAM:|Lost RAM:|ZRAM:)') {
                $summary.Add($ln.Trim())
            }
        }
    }
    return [PSCustomObject]@{
        SummaryLines = @($summary.ToArray())
        RawLines     = $res.Lines
    }
}

function Get-LivePssByPackage {
    param([AllowEmptyCollection()][string[]]$MeminfoLines)
    $pssMap = @{}
    $seenPids = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    $sawProcessHeader = $false
    foreach ($ln in $MeminfoLines) {
        if ($ln -match '^\s*Total PSS by process:') {
            $sawProcessHeader = $true
            continue
        }
        # Stop before "Total PSS by OOM adjustment:" / "Total PSS by category:" to avoid 2x double-counting
        if ($sawProcessHeader -and ($ln -match '^\s*(Total PSS by OOM adjustment:|Total PSS by category:|Total RAM:)')) {
            break
        }
        # Matches Android Pie dumpsys meminfo process PSS rows (comma or locale space/NBSP grouping):
        # e.g. "   75,803K: com.google.android.googlequicksearchbox:interactor (pid 24843)"
        if ($ln -match '^\s*(\d[\d,\x20\xA0]*)K:\s*([A-Za-z0-9_.]+)(?::[^\s(]+)?\s+\(pid\s+(\d+)') {
            $pidStr = $Matches[3]
            if (-not $seenPids.Add($pidStr)) {
                continue
            }
            $kb = [long]($Matches[1] -replace '[,\s]+', '')
            $basePkg = $Matches[2]
            if ($pssMap.ContainsKey($basePkg)) {
                $pssMap[$basePkg] = $pssMap[$basePkg] + $kb
            } else {
                $pssMap[$basePkg] = $kb
            }
        }
    }
    return $pssMap
}

function Test-SettingsMutationSucceeded {
    param([Parameter(Mandatory = $true)][object]$Result)
    if ($Result.ExitCode -ne 0) {
        return $false
    }
    if ($Result.Combined -match '(?mi)(^\s*Error:|Exception|Permission Denial|SecurityException|^\s*Invalid\b|^\s*Bad\b|^\s*Usage:)') {
        return $false
    }
    return $true
}

function Find-PriorPackageRollbackManifests {
    param(
        [AllowEmptyCollection()][object[]]$ManifestFiles,
        [string]$DeviceSerial = ""
    )
    $found = New-Object System.Collections.Generic.List[string]
    if ($null -eq $ManifestFiles) {
        return @()
    }
    $targetSerial = $DeviceSerial.Trim()
    foreach ($pm in $ManifestFiles) {
        try {
            $pmRaw = Get-Content -LiteralPath $pm.FullName -Raw -Encoding UTF8 -ErrorAction Stop
            if (-not [string]::IsNullOrWhiteSpace($pmRaw)) {
                $pmObj = $pmRaw | ConvertFrom-Json
                if ($null -eq $pmObj -or (-not ($pmObj -is [System.Management.Automation.PSCustomObject]))) { continue }
                if (-not [string]::IsNullOrWhiteSpace($targetSerial)) {
                    $pmSerial = if ($null -ne $pmObj.PSObject.Properties['serial'] -and $null -ne $pmObj.serial) { ([string]$pmObj.serial).Trim() } else { "" }
                    if ($pmSerial -ne $targetSerial) { continue }
                }
                $pmPkgs = @(if ($null -ne $pmObj.PSObject.Properties['packagesDisabledByScript'] -and $null -ne $pmObj.packagesDisabledByScript) { $pmObj.packagesDisabledByScript })
                $pmPlanned = @(if ($null -ne $pmObj.PSObject.Properties['packagesPlannedToDisable'] -and $null -ne $pmObj.packagesPlannedToDisable) { $pmObj.packagesPlannedToDisable })
                $pmStatus = if ($null -ne $pmObj.PSObject.Properties['status'] -and $null -ne $pmObj.status) { [string]$pmObj.status } else { "" }
                if ($pmPkgs.Count -gt 0 -or ($pmStatus -eq "in_progress" -and $pmPlanned.Count -gt 0)) {
                    $found.Add($pm.FullName)
                }
            }
        } catch {}
    }
    return $found.ToArray()
}

if ($MyInvocation.InvocationName -eq '.') {
    return
}

$paths = Get-BenchPaths -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $Serial

Write-Host "[DEBLOAT] Mode   : $Mode" -ForegroundColor Cyan
Write-Host "[DEBLOAT] ADB    : $adb" -ForegroundColor Cyan
Write-Host "[DEBLOAT] Device : $deviceSerial" -ForegroundColor Cyan
Write-Host "[DEBLOAT] Guards : Allowlist=24 Cat A | DenyGuard=89 (82 Cat C + 7 explicit guards) | Overlap=0" -ForegroundColor Green

[void](Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial)

if ($Mode -eq "Preview") {
    $enabledPkgs = @(Get-DevicePackages -AdbPath $adb -Serial $deviceSerial -Filter "enabled")
    $disabledPkgs = @(Get-DevicePackages -AdbPath $adb -Serial $deviceSerial -Filter "disabled")
    $enabledSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $enabledPkgs) { [void]$enabledSet.Add($p) }
    $disabledSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $disabledPkgs) { [void]$disabledSet.Add($p) }

    $memInfo = Get-MeminfoRamSummaryLines -AdbPath $adb -Serial $deviceSerial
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
    Write-Host "=== SAFE SETTINGS PREVIEW (applied only with -Mode ApplySafe -ApplySafeSettings) ===" -ForegroundColor Cyan
    foreach ($spec in $SafeSettingsSpec) {
        $cur = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace $spec.Namespace -Key $spec.Key
        $curDisp = if ($null -eq $cur -or $cur -eq "null") { "<unset>" } elseif ($cur.Length -eq 0) { "<empty>" } else { $cur }
        $tgtDisp = if ($spec.TargetValue.Length -eq 0) { "<empty>" } else { $spec.TargetValue }
        Write-Host ("  [{0}/{1}] current='{2}' -> target='{3}' ({4})" -f $spec.Namespace, $spec.Key, $curDisp, $tgtDisp, $spec.Description) -ForegroundColor Gray
    }

    Write-Host ""
    Write-Host "=== CURRENT RAM SUMMARY (dumpsys meminfo) ===" -ForegroundColor Cyan
    foreach ($ml in $memInfo.SummaryLines) { Write-Host ("  {0}" -f $ml) -ForegroundColor Gray }
    Write-Host ""
    Write-Host "Preview finished (0 changes made). To apply: .\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings" -ForegroundColor Green
    exit 0
}

if ($Mode -eq "ApplySafe") {
    $memBefore = Get-MeminfoRamSummaryLines -AdbPath $adb -Serial $deviceSerial
    $enabledPkgs = @(Get-DevicePackages -AdbPath $adb -Serial $deviceSerial -Filter "enabled")
    $disabledPkgs = @(Get-DevicePackages -AdbPath $adb -Serial $deviceSerial -Filter "disabled")
    $enabledSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $enabledPkgs) { [void]$enabledSet.Add($p) }
    $disabledSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $disabledPkgs) { [void]$disabledSet.Add($p) }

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

    $settingsRecords = New-Object System.Collections.Generic.List[object]
    $settingsNeedChange = $false
    foreach ($spec in $SafeSettingsSpec) {
        $cur = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace $spec.Namespace -Key $spec.Key -ThrowOnError
        $wasUnset = ($cur -eq "null")
        if ($ApplySafeSettings -and ($wasUnset -or ($cur -ne $spec.TargetValue))) {
            $settingsNeedChange = $true
        }
        $settingsRecords.Add([PSCustomObject]@{
            namespace        = $spec.Namespace
            key              = $spec.Key
            originalValue    = if ($wasUnset) { $null } else { $cur }
            originalWasUnset = $wasUnset
            targetValue      = $spec.TargetValue
            applied          = $false
        })
    }

    if ($plannedToDisable.Count -eq 0 -and (-not $settingsNeedChange)) {
        Write-Host "[DEBLOAT] Nothing to change (0 enabled Category A packages, settings already match target)." -ForegroundColor Green
        Write-Host "[DEBLOAT] Skipping new rollback manifest so existing rollback manifests remain intact." -ForegroundColor Gray
        exit 0
    }

    # Capture any existing rollback manifests BEFORE creating the new manifest
    $priorManifests = @()
    if (Test-Path -LiteralPath $paths.BackupsRoot -PathType Container) {
        $priorManifests = @(Get-ChildItem -LiteralPath $paths.BackupsRoot -Filter "debloat-rollback-*.json" -File -ErrorAction SilentlyContinue | Sort-Object Name -Descending)
    }

    # CRITICAL: Persist rollback manifest BEFORE executing any mutating ADB command!
    $ts = Get-BenchTimestamp
    New-Item -ItemType Directory -Force -Path $paths.BackupsRoot | Out-Null
    $manifestPath = Join-Path $paths.BackupsRoot ("debloat-rollback-{0}.json" -f $ts)
    $collisionIdx = 1
    while (Test-Path -LiteralPath $manifestPath) {
        # Underscore suffix sorts newer than ".json" in both ordinal ASCII and Windows culture Sort-Object.
        $manifestPath = Join-Path $paths.BackupsRoot ("debloat-rollback-{0}_{1:D2}.json" -f $ts, $collisionIdx)
        $collisionIdx++
    }

    $manifestObj = [PSCustomObject]@{
        schemaVersion            = 1
        timestamp                = $ts
        createdAtUtc             = (Get-Date).ToUniversalTime().ToString("o")
        serial                   = $deviceSerial
        status                   = "in_progress"
        packagesPlannedToDisable = @($plannedToDisable.ToArray())
        packagesDisabledByScript = @()
        preStatePackages         = @($preStatePackages.ToArray())
        applySafeSettings        = [bool]$ApplySafeSettings
        settingsChanges          = @($settingsRecords.ToArray())
        meminfoBefore            = $memBefore.SummaryLines
        meminfoAfter             = @()
    }
    Save-Utf8File -Path $manifestPath -Content (($manifestObj | ConvertTo-Json -Depth 6) + "`n")
    Write-Host "[DEBLOAT] Rollback manifest written BEFORE changes: $manifestPath" -ForegroundColor Green

    $disabledByScript = New-Object System.Collections.Generic.List[string]
    $failedDisables = New-Object System.Collections.Generic.List[string]
    foreach ($pkg in $plannedToDisable) {
        Assert-PackageSafeToDisable -PackageName $pkg -AllowSet $allowSet -DenySet $denySet
        $disRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("pm disable-user --user 0 {0}" -f $pkg) -TimeoutSec 30 -AllowNonZero
        if ($disRes.ExitCode -eq 0 -and ($disRes.Combined -match 'disabled-user|new state:\s*disabled')) {
            $disabledByScript.Add($pkg)
            Write-Host ("  [DISABLED] {0}" -f $pkg) -ForegroundColor Green
        } else {
            $failedDisables.Add($pkg)
            Write-Warning ("  [FAILED]   {0} (exit={1}): {2}" -f $pkg, $disRes.ExitCode, $disRes.Combined.Trim())
        }
    }

    $failedSettings = New-Object System.Collections.Generic.List[string]
    if ($ApplySafeSettings) {
        Write-Host "[DEBLOAT] Applying zero-risk safe settings..." -ForegroundColor Cyan
        foreach ($rec in $settingsRecords) {
            $quotedVal = Format-PosixSingleQuoted -Value $rec.targetValue
            $cmd = "settings put {0} {1} {2}" -f $rec.namespace, $rec.key, $quotedVal
            $setRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $cmd -TimeoutSec 20 -AllowNonZero
            if (Test-SettingsMutationSucceeded -Result $setRes) {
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

    # Verify disabled state via live pm list packages -d --user 0
    $disabledAfter = @(Get-DevicePackages -AdbPath $adb -Serial $deviceSerial -Filter "disabled")
    $disabledAfterSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($p in $disabledAfter) { [void]$disabledAfterSet.Add($p) }

    $verifyMissing = New-Object System.Collections.Generic.List[string]
    foreach ($pkg in $disabledByScript) {
        if (-not $disabledAfterSet.Contains($pkg)) {
            $verifyMissing.Add($pkg)
        }
    }

    $applyHasErrors = ($failedDisables.Count -gt 0) -or ($failedSettings.Count -gt 0) -or ($verifyMissing.Count -gt 0)
    $memAfter = Get-MeminfoRamSummaryLines -AdbPath $adb -Serial $deviceSerial

    # Update manifest with final verified state
    $manifestObj.status = if ($applyHasErrors) { "completed_with_errors" } else { "completed" }
    $manifestObj.packagesDisabledByScript = @($disabledByScript.ToArray())
    $manifestObj.settingsChanges = @($settingsRecords.ToArray())
    $manifestObj.meminfoAfter = $memAfter.SummaryLines
    Save-Utf8File -Path $manifestPath -Content (($manifestObj | ConvertTo-Json -Depth 6) + "`n")

    Write-Host ""
    Write-Host "=== VERIFICATION (pm list packages -d --user 0) ===" -ForegroundColor Cyan
    Write-Host ("  Disabled by script : {0} / {1} planned" -f $disabledByScript.Count, $plannedToDisable.Count) -ForegroundColor $(if ($failedDisables.Count -eq 0) { "Green" } else { "Yellow" })
    if ($failedDisables.Count -gt 0) {
        Write-Warning ("  Failed pm disable-user ({0}): {1}" -f $failedDisables.Count, ($failedDisables -join ", "))
    }
    if ($failedSettings.Count -gt 0) {
        Write-Warning ("  Failed settings put ({0}): {1}" -f $failedSettings.Count, ($failedSettings -join ", "))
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

    if ($disabledByScript.Count -eq 0 -and $ApplySafeSettings -and $settingsNeedChange -and $priorManifests.Count -gt 0) {
        $priorPackageManifests = @(Find-PriorPackageRollbackManifests -ManifestFiles $priorManifests -DeviceSerial $deviceSerial)
        if ($priorPackageManifests.Count -gt 0) {
            $refPriorPath = $priorPackageManifests[0]
            Write-Host ""
            Write-Warning "This manifest recorded 0 newly disabled packages (settings-only run). Running '-Mode Rollback' without -RollbackFile will ONLY restore this latest manifest."
            Write-Host ("  Earlier rollback manifest : {0}" -f $refPriorPath) -ForegroundColor Yellow
            Write-Host ("  Rollback earlier packages : powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback -RollbackFile `"{0}`"" -f $refPriorPath) -ForegroundColor Yellow
            if ($priorPackageManifests.Count -gt 1) {
                foreach ($extraPath in ($priorPackageManifests | Select-Object -Skip 1)) {
                    Write-Host ("  Additional earlier manifest: {0}" -f $extraPath) -ForegroundColor Yellow
                }
            }
        }
    }

    Write-Host ""
    Write-Host ("Rollback command: powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback -RollbackFile `"{0}`"" -f $manifestPath) -ForegroundColor Yellow

    if ($applyHasErrors) {
        Write-Host ""
        Write-Host "================================================================" -ForegroundColor Red
        Write-Host ("  APPLYSAFE FINISHED WITH ERRORS (failed disables={0}, failed settings={1}, live verify missing={2})" -f $failedDisables.Count, $failedSettings.Count, $verifyMissing.Count) -ForegroundColor Red
        Write-Host "================================================================" -ForegroundColor Red
        exit 1
    }
    exit 0
}

if ($Mode -eq "Rollback") {
    $resolvedManifest = ""
    $autoSelectedCandidates = @()
    if (-not [string]::IsNullOrWhiteSpace($RollbackFile)) {
        $resolvedManifest = Resolve-BenchFilePath -InputPath $RollbackFile -BenchDir $PSScriptRoot
        if (-not (Test-Path -LiteralPath $resolvedManifest -PathType Leaf)) {
            throw "Rollback manifest file not found: $resolvedManifest"
        }
    } else {
        if (-not (Test-Path -LiteralPath $paths.BackupsRoot -PathType Container)) {
            throw "No backups directory found at '$($paths.BackupsRoot)'. Pass -RollbackFile explicitly."
        }
        $allCandidates = @(Get-ChildItem -LiteralPath $paths.BackupsRoot -Filter "debloat-rollback-*.json" -File -ErrorAction SilentlyContinue | Sort-Object Name -Descending)
        if ($allCandidates.Count -eq 0) {
            throw "No debloat-rollback-*.json manifests found in '$($paths.BackupsRoot)'."
        }
        $deviceCandidates = New-Object System.Collections.Generic.List[object]
        $targetSerial = $deviceSerial.Trim()
        foreach ($cand in $allCandidates) {
            try {
                $candRaw = Get-Content -LiteralPath $cand.FullName -Raw -Encoding UTF8 -ErrorAction Stop
                if ([string]::IsNullOrWhiteSpace($candRaw)) { continue }
                $candObj = $candRaw | ConvertFrom-Json
                if ($null -ne $candObj -and ($candObj -is [System.Management.Automation.PSCustomObject]) -and
                    $null -ne $candObj.PSObject.Properties['serial'] -and $null -ne $candObj.serial -and
                    ([string]$candObj.serial).Trim() -eq $targetSerial) {
                    $deviceCandidates.Add($cand)
                }
            } catch {}
        }
        if ($deviceCandidates.Count -eq 0) {
            throw ("No debloat-rollback-*.json manifests found for device '{0}' in '{1}' (checked {2} manifest(s)). Pass -RollbackFile explicitly if needed." -f $deviceSerial, $paths.BackupsRoot, $allCandidates.Count)
        }
        $autoSelectedCandidates = @($deviceCandidates.ToArray())
        $resolvedManifest = $autoSelectedCandidates[0].FullName
    }

    Write-Host "[ROLLBACK] Loading manifest: $resolvedManifest" -ForegroundColor Cyan
    $rawJson = Get-Content -LiteralPath $resolvedManifest -Raw -Encoding UTF8
    if ([string]::IsNullOrWhiteSpace($rawJson)) {
        throw "Rollback manifest file is empty: $resolvedManifest"
    }
    $manifest = $rawJson | ConvertFrom-Json
    if ($null -eq $manifest -or (-not ($manifest -is [System.Management.Automation.PSCustomObject]))) {
        throw "Rollback manifest must contain a JSON object: $resolvedManifest"
    }

    # Verify target serial matches manifest serial to prevent cross-device rollback (also reject missing serial)
    $manifestSerial = if ($null -ne $manifest.PSObject.Properties['serial'] -and $null -ne $manifest.serial) { ([string]$manifest.serial).Trim() } else { "" }
    if ([string]::IsNullOrWhiteSpace($manifestSerial) -or ($manifestSerial -ne $deviceSerial)) {
        throw ("SAFETY BLOCK: Rollback manifest serial '{0}' does not match connected device '{1}'. Refusing cross-device or unverified rollback." -f $manifestSerial, $deviceSerial)
    }

    # Select ONLY packages disabled by our script (if interrupted or completed_with_errors, fall back to planned list)
    $manifestStatus = if ($null -ne $manifest.PSObject.Properties['status'] -and $null -ne $manifest.status) { [string]$manifest.status } else { "" }
    $isIncompleteStatus = ($manifestStatus -eq "in_progress" -or $manifestStatus -eq "completed_with_errors")
    $packagesToEnable = @()
    if ($isIncompleteStatus) {
        Write-Warning ("[ROLLBACK] Manifest status is '{0}'; restoring full packagesPlannedToDisable list to guarantee clean recovery." -f $manifestStatus)
        if ($null -ne $manifest.PSObject.Properties['packagesPlannedToDisable'] -and $null -ne $manifest.packagesPlannedToDisable) {
            $packagesToEnable = @($manifest.packagesPlannedToDisable)
        }
    } else {
        if ($null -ne $manifest.PSObject.Properties['packagesDisabledByScript'] -and $null -ne $manifest.packagesDisabledByScript) {
            $packagesToEnable = @($manifest.packagesDisabledByScript)
        }
    }

    if ($autoSelectedCandidates.Count -gt 1 -and $packagesToEnable.Count -eq 0) {
        $earlierPkgManifests = @(Find-PriorPackageRollbackManifests -ManifestFiles ($autoSelectedCandidates | Select-Object -Skip 1))
        if ($earlierPkgManifests.Count -gt 0) {
            Write-Warning "Auto-selected latest manifest has 0 disabled packages, while an earlier manifest recorded disabled packages."
            Write-Host ("  Earlier rollback manifest : {0}" -f $earlierPkgManifests[0]) -ForegroundColor Yellow
            Write-Host ("  Rollback earlier packages : powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback -RollbackFile `"{0}`"" -f $earlierPkgManifests[0]) -ForegroundColor Yellow
            if ($earlierPkgManifests.Count -gt 1) {
                foreach ($extraPath in ($earlierPkgManifests | Select-Object -Skip 1)) {
                    Write-Host ("  Additional earlier manifest: {0}" -f $extraPath) -ForegroundColor Yellow
                }
            }
        }
    }

    $baselineStubSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($s in $BaselinePreDisabledStubs) { [void]$baselineStubSet.Add($s) }

    $reEnabledCount = 0
    $reEnabledPkgs = New-Object System.Collections.Generic.List[string]
    $failedEnables = New-Object System.Collections.Generic.List[string]
    foreach ($pkg in $packagesToEnable) {
        if ([string]::IsNullOrWhiteSpace($pkg)) { continue }
        if ($baselineStubSet.Contains($pkg)) {
            Write-Warning ("  [SKIP BASELINE STUB] Refusing to touch pre-disabled baseline stub: {0}" -f $pkg)
            continue
        }
        if (-not $allowSet.Contains($pkg)) {
            Write-Warning ("  [SKIP NON-ALLOWLIST] Manifest entry '{0}' is outside Category A allowlist; skipping." -f $pkg)
            continue
        }
        $enRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("pm enable --user 0 {0}" -f $pkg) -TimeoutSec 30 -AllowNonZero
        if ($enRes.ExitCode -eq 0 -and ($enRes.Combined -match 'new state:\s*enabled')) {
            $reEnabledCount++
            $reEnabledPkgs.Add($pkg)
            Write-Host ("  [ENABLED] {0}" -f $pkg) -ForegroundColor Green
        } else {
            $failedEnables.Add($pkg)
            Write-Warning ("  [FAILED]  {0} (exit={1}): {2}" -f $pkg, $enRes.ExitCode, $enRes.Combined.Trim())
        }
    }

    # Verify enabled state live via pm list packages -e --user 0
    $stillNotEnabled = New-Object System.Collections.Generic.List[string]
    if ($reEnabledPkgs.Count -gt 0) {
        $enabledAfter = @(Get-DevicePackages -AdbPath $adb -Serial $deviceSerial -Filter "enabled")
        $enabledAfterSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
        foreach ($p in $enabledAfter) { [void]$enabledAfterSet.Add($p) }
        foreach ($p in $reEnabledPkgs) {
            if (-not $enabledAfterSet.Contains($p)) {
                $stillNotEnabled.Add($p)
            }
        }
        if ($stillNotEnabled.Count -gt 0) {
            Write-Warning ("  [VERIFY] Not shown in pm list packages -e: {0}" -f ($stillNotEnabled -join ", "))
        } elseif ($failedEnables.Count -eq 0) {
            Write-Host "  [VERIFY] Live enabled check: PASS (all re-enabled packages confirmed)" -ForegroundColor Green
        }
    }

    # Restore settings modified by ApplySafe
    $restoredSettings = 0
    $failedSettings = New-Object System.Collections.Generic.List[string]
    $allowedNamespaces = @("system", "global", "secure")
    $hasSettingsChanges = ($null -ne $manifest.PSObject.Properties['settingsChanges']) -and ($null -ne $manifest.settingsChanges)
    if ($hasSettingsChanges) {
        foreach ($rec in @($manifest.settingsChanges)) {
            $nsVal = if ($null -ne $rec -and $null -ne $rec.PSObject.Properties['namespace'] -and $null -ne $rec.namespace) { [string]$rec.namespace } else { "" }
            $keyVal = if ($null -ne $rec -and $null -ne $rec.PSObject.Properties['key'] -and $null -ne $rec.key) { [string]$rec.key } else { "" }
            if (($nsVal -cnotin $allowedNamespaces) -or ($keyVal -notmatch '^[A-Za-z0-9_][A-Za-z0-9_.-]*\z')) {
                $failedSettings.Add(("{0}/{1} (invalid namespace/key)" -f $nsVal, $keyVal))
                Write-Warning ("  [SETTING REJECTED] Invalid namespace/key in rollback manifest: namespace='{0}', key='{1}'" -f $nsVal, $keyVal)
                continue
            }

            $recApplied = ($null -ne $rec.PSObject.Properties['applied']) -and [bool]$rec.applied
            $manifestApplySafeSettings = ($null -ne $manifest.PSObject.Properties['applySafeSettings']) -and [bool]$manifest.applySafeSettings
            $shouldRestore = $recApplied -or ($isIncompleteStatus -and $manifestApplySafeSettings)
            if (-not $shouldRestore) { continue }

            $origWasUnset = ($null -ne $rec.PSObject.Properties['originalWasUnset']) -and [bool]$rec.originalWasUnset
            $origVal = if ($null -ne $rec.PSObject.Properties['originalValue']) { $rec.originalValue } else { $null }
            if ($origWasUnset -or $null -eq $origVal -or $origVal -eq "null") {
                $cmd = "settings delete {0} {1}" -f $nsVal, $keyVal
                $res = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $cmd -TimeoutSec 20 -AllowNonZero
                if (Test-SettingsMutationSucceeded -Result $res) {
                    $restoredSettings++
                    Write-Host ("  [SETTING DELETED]  {0}/{1} (restored unset state)" -f $nsVal, $keyVal) -ForegroundColor Green
                } else {
                    $failedSettings.Add(("{0}/{1}" -f $nsVal, $keyVal))
                    Write-Warning ("  [SETTING FAIL]     {0}/{1} (exit={2}): {3}" -f $nsVal, $keyVal, $res.ExitCode, $res.Combined.Trim())
                }
            } else {
                $quotedOrig = Format-PosixSingleQuoted -Value ([string]$origVal)
                $cmd = "settings put {0} {1} {2}" -f $nsVal, $keyVal, $quotedOrig
                $res = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $cmd -TimeoutSec 20 -AllowNonZero
                if (Test-SettingsMutationSucceeded -Result $res) {
                    $restoredSettings++
                    Write-Host ("  [SETTING RESTORED] {0}/{1} = '{2}'" -f $nsVal, $keyVal, $origVal) -ForegroundColor Green
                } else {
                    $failedSettings.Add(("{0}/{1}" -f $nsVal, $keyVal))
                    Write-Warning ("  [SETTING FAIL]     {0}/{1} (exit={2}): {3}" -f $nsVal, $keyVal, $res.ExitCode, $res.Combined.Trim())
                }
            }
        }
    }

    $rollbackHasErrors = ($failedEnables.Count -gt 0) -or ($stillNotEnabled.Count -gt 0) -or ($failedSettings.Count -gt 0)
    if ($rollbackHasErrors) {
        Write-Host ""
        Write-Host "================================================================" -ForegroundColor Red
        Write-Host ("  ROLLBACK FINISHED WITH ERRORS: {0} packages re-enabled, {1} settings restored." -f $reEnabledCount, $restoredSettings) -ForegroundColor Red
        if ($failedEnables.Count -gt 0) {
            Write-Host ("  Failed pm enable ({0})          : {1}" -f $failedEnables.Count, ($failedEnables -join ", ")) -ForegroundColor Red
        }
        if ($stillNotEnabled.Count -gt 0) {
            Write-Host ("  Live verify missing ({0})       : {1}" -f $stillNotEnabled.Count, ($stillNotEnabled -join ", ")) -ForegroundColor Red
        }
        if ($failedSettings.Count -gt 0) {
            Write-Host ("  Failed/rejected settings ({0})  : {1}" -f $failedSettings.Count, ($failedSettings -join ", ")) -ForegroundColor Red
        }
        Write-Host "================================================================" -ForegroundColor Red
        exit 1
    }

    Write-Host ""
    Write-Host ("================================================================") -ForegroundColor Green
    Write-Host ("  ROLLBACK COMPLETE: {0} packages re-enabled, {1} settings restored." -f $reEnabledCount, $restoredSettings) -ForegroundColor Green
    Write-Host ("  (4 pre-disabled baseline stubs were never touched.)") -ForegroundColor Green
    Write-Host ("================================================================") -ForegroundColor Green
    exit 0
}
