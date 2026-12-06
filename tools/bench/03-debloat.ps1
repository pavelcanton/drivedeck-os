<#
.SYNOPSIS
    Strict allowlist / deny-guard reversible debloat & OS optimization script for YT5760B
    (AutoChips AC8259SV / Android 9 Pie core).
    Default mode is read-only Preview. ApplySafe writes a JSON rollback manifest BEFORE any modification.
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
# Verified character-for-character against YT5760B packages-full.txt (145/145).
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

# ==============================================================================
# PIE-VERIFIED (vndk=28) REVERSIBLE SAFE SETTINGS SPEC (20 SETTINGS)
# Note: global/verifier_verify_adb_installs is NOT permanently disabled here;
#       02-install-and-smoke.ps1 toggles it strictly temporarily inside try/finally.
# NEVER includes Android 10+/11+ no-ops (cached_apps_freezer, device_config),
# assisted_gps_enabled, xy_ext_bootstart1 (ZLink), xyauto_copycanbus_resume,
# or animator_duration_scale (Compose Animatable springs stay at 1.0).
# ==============================================================================
$ForbiddenSettingKeys = @(
    "cached_apps_freezer",
    "device_config",
    "assisted_gps_enabled",
    "xy_ext_bootstart1",
    "xyauto_copycanbus_resume",
    "animator_duration_scale"
)

$SafeSettingsSpec = @(
    [PSCustomObject]@{ Namespace = "global"; Key = "xy_ext_bootstart0";                        TargetValue = "";                     Description = "Disable CarScanner auto-boot (~131.5 MiB Cached + BLE GATT)" },
    [PSCustomObject]@{ Namespace = "system"; Key = "CURNAVIAPP";                               TargetValue = "ru.yandex.yandexmaps"; Description = "Bind hardware NAVI key to Yandex Maps (only if installed & enabled)" },
    [PSCustomObject]@{ Namespace = "system"; Key = "bt_pair_ssp_auto";                         TargetValue = "0";                    Description = "Stop 15s BTSuite Bluetooth restart storm" },
    [PSCustomObject]@{ Namespace = "system"; Key = "boot_xyapkstart";                          TargetValue = "0";                    Description = "Disable OEM FM auto-start on boot/resume (frees ~48.5 MiB GalaRadio)" },
    [PSCustomObject]@{ Namespace = "system"; Key = "boot_xyapk_class";                         TargetValue = "";                     Description = "Clear persisted OEM auto-start activity class" },
    [PSCustomObject]@{ Namespace = "system"; Key = "boot_xyapk";                               TargetValue = "";                     Description = "Clear persisted OEM auto-start package" },
    [PSCustomObject]@{ Namespace = "global"; Key = "wifi_wakeup_enabled";                      TargetValue = "0";                    Description = "Disable background Wi-Fi auto-wakeup scans" },
    [PSCustomObject]@{ Namespace = "global"; Key = "wifi_networks_available_notification_on";  TargetValue = "0";                    Description = "Disable open Wi-Fi notification scans" },
    [PSCustomObject]@{ Namespace = "global"; Key = "ble_scan_always_enabled";                  TargetValue = "0";                    Description = "Stop continuous background BLE scanning (foreground OBD intact)" },
    [PSCustomObject]@{ Namespace = "global"; Key = "network_recommendations_enabled";          TargetValue = "0";                    Description = "Stop GMS Wi-Fi scorer background probes" },
    [PSCustomObject]@{ Namespace = "global"; Key = "network_scoring_ui_enabled";               TargetValue = "0";                    Description = "Disable network scoring UI" },
    [PSCustomObject]@{ Namespace = "global"; Key = "upload_apk_enable";                        TargetValue = "0";                    Description = "Stop Play Protect background APK uploads" },
    [PSCustomObject]@{ Namespace = "global"; Key = "send_action_app_error";                    TargetValue = "0";                    Description = "Disable global app error report prompt" },
    [PSCustomObject]@{ Namespace = "secure"; Key = "send_action_app_error";                    TargetValue = "0";                    Description = "Disable secure app error report prompt" },
    [PSCustomObject]@{ Namespace = "secure"; Key = "screensaver_enabled";                      TargetValue = "0";                    Description = "Disable Android Daydream screensaver" },
    [PSCustomObject]@{ Namespace = "secure"; Key = "screensaver_activate_on_dock";             TargetValue = "0";                    Description = "Disable dock-triggered screensaver" },
    [PSCustomObject]@{ Namespace = "global"; Key = "network_watchlist_enabled";                TargetValue = "0";                    Description = "Disable NetworkWatchlistService daily reports" },
    [PSCustomObject]@{ Namespace = "secure"; Key = "spell_checker_enabled";                    TargetValue = "0";                    Description = "Disable spell-checker binder service on IME focus" },
    [PSCustomObject]@{ Namespace = "global"; Key = "window_animation_scale";                   TargetValue = "0.5";                  Description = "Halve WM window open/close transition duration on PowerVR GE8320" },
    [PSCustomObject]@{ Namespace = "global"; Key = "transition_animation_scale";               TargetValue = "0.5";                  Description = "Halve Activity switch transition duration (~350ms -> ~175ms; Compose Animatable untouched)" }
)

# ==============================================================================
# OPTIONAL REVERSIBLE BACKGROUND LOCKDOWN SPEC (-ApplyBackgroundLockdown)
# NEVER restricts ru.yandex.yandexmaps, ru.yandex.music, com.zjinnova.zlink, or tools.hulauncher.
# Note: COARSE_LOCATION is placed last in ru.vk.store AppOps because Pie switched-op rules
#       propagate COARSE_LOCATION across fine/GPS/monitor location ops.
# ==============================================================================
$BackgroundLockdownProtectedPackages = @(
    "ru.yandex.yandexmaps",
    "ru.yandex.music",
    "com.zjinnova.zlink",
    "tools.hulauncher"
)

$BackgroundLockdownSpec = @(
    [PSCustomObject]@{
        Package                       = "ru.vk.store"
        RemoveFromDeviceIdleWhitelist = $true
        StandbyBucket                 = "rare"
        AppOps                        = @(
            [PSCustomObject]@{ Op = "START_FOREGROUND";      Mode = "ignore" },
            [PSCustomObject]@{ Op = "RUN_IN_BACKGROUND";     Mode = "ignore" },
            [PSCustomObject]@{ Op = "RUN_ANY_IN_BACKGROUND"; Mode = "ignore" },
            [PSCustomObject]@{ Op = "WAKE_LOCK";             Mode = "ignore" },
            [PSCustomObject]@{ Op = "COARSE_LOCATION";       Mode = "deny" }
        )
        Description                   = "Stop RuStore background B Services (~40-50 MiB) and 2s GPS loop"
    },
    [PSCustomObject]@{
        Package                       = "ru.kinopoisk"
        RemoveFromDeviceIdleWhitelist = $false
        StandbyBucket                 = "rare"
        AppOps                        = @(
            [PSCustomObject]@{ Op = "RUN_ANY_IN_BACKGROUND"; Mode = "ignore" }
        )
        Description                   = "Prevent idle Kinopoisk passport/AppMetrica spawn (~35.6 MiB); foreground playback intact"
    },
    [PSCustomObject]@{
        Package                       = "com.vk.vkvideo"
        RemoveFromDeviceIdleWhitelist = $false
        StandbyBucket                 = "rare"
        AppOps                        = @(
            [PSCustomObject]@{ Op = "RUN_ANY_IN_BACKGROUND"; Mode = "ignore" }
        )
        Description                   = "Prevent idle VK Video background processes; foreground playback intact"
    },
    [PSCustomObject]@{
        Package                       = "com.ovz.carscanner.rustore"
        RemoveFromDeviceIdleWhitelist = $false
        StandbyBucket                 = "rare"
        AppOps                        = @()
        Description                   = "Standby-bucket rare only (AppOps untouched so active OBD BLE never breaks)"
    }
)

# ==============================================================================
# OPTIONAL REVERSIBLE AOSP IME SWITCH (-SwitchToAospIme)
# ==============================================================================
$AospImePackage = "com.android.inputmethod.latin"
$AospImeId = "com.android.inputmethod.latin/.LatinIME"
$GboardPackage = "com.google.android.inputmethod.latin"

# ==============================================================================
# OPTIONAL REVERSIBLE ART SPEED-PROFILE COMPILATION (-OptimizeDailyApps)
# Reversible via: cmd package compile --reset <pkg>
# ==============================================================================
$OptimizeDailyAppsPackages = @(
    "tools.hulauncher",
    "ru.yandex.yandexmaps",
    "ru.yandex.music",
    "com.zjinnova.zlink",
    "com.ovz.carscanner.rustore",
    "ru.kinopoisk",
    "com.android.inputmethod.latin",
    "com.bumblebee.remindeasy",
    "com.acloud.stub.extradio",
    "com.android.bluetooth"
)

# ==============================================================================
# STARTUP SAFETY INVARIANTS (ALWAYS RUN BEFORE TOUCHING ADB)
# ==============================================================================
$allowSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
foreach ($p in $SafeAllowlistPackages) {
    if (-not $allowSet.Add($p)) {
        throw "SAFETY VIOLATION: duplicate package in SafeAllowlistPackages: $p"
    }
}
$denySet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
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

$forbiddenSettingSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
foreach ($fk in $ForbiddenSettingKeys) { [void]$forbiddenSettingSet.Add($fk) }
$seenSettingSpecs = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
$safeSettingPairs = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
foreach ($spec in $SafeSettingsSpec) {
    if ($forbiddenSettingSet.Contains($spec.Key)) {
        throw ("SAFETY VIOLATION: forbidden/non-Pie setting key in SafeSettingsSpec: {0}/{1}" -f $spec.Namespace, $spec.Key)
    }
    $pairKey = "{0}/{1}" -f $spec.Namespace, $spec.Key
    if (-not $seenSettingSpecs.Add($pairKey)) {
        throw ("SAFETY VIOLATION: duplicate setting in SafeSettingsSpec: {0}" -f $pairKey)
    }
    [void]$safeSettingPairs.Add($pairKey)
}
# Legacy v1/v2 manifests recorded before removing permanent verifier_verify_adb_installs=0 may still roll back safely.
$rollbackAllowedSettingPairs = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
foreach ($pk in $safeSettingPairs) { [void]$rollbackAllowedSettingPairs.Add($pk) }
[void]$rollbackAllowedSettingPairs.Add("global/verifier_verify_adb_installs")

$lockdownProtectedSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
foreach ($p in $BackgroundLockdownProtectedPackages) { [void]$lockdownProtectedSet.Add($p) }
$allowedLockdownPkgSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
$allowedLockdownWhitelistPkgs = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
$allowedLockdownAppOpsByPkg = @{}
foreach ($lspec in $BackgroundLockdownSpec) {
    if ($lockdownProtectedSet.Contains($lspec.Package)) {
        throw ("SAFETY VIOLATION: protected app '{0}' must NEVER appear in BackgroundLockdownSpec." -f $lspec.Package)
    }
    [void]$allowedLockdownPkgSet.Add($lspec.Package)
    if ($lspec.RemoveFromDeviceIdleWhitelist) {
        [void]$allowedLockdownWhitelistPkgs.Add($lspec.Package)
    }
    $opSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($opEntry in @($lspec.AppOps)) {
        [void]$opSet.Add($opEntry.Op)
    }
    $allowedLockdownAppOpsByPkg[$lspec.Package] = $opSet
}

function Read-StrictJsonBool {
    param(
        [Parameter(Mandatory = $true)][object]$Object,
        [Parameter(Mandatory = $true)][string]$PropertyName,
        [bool]$DefaultValue = $false
    )
    $prop = $Object.PSObject.Properties[$PropertyName]
    if ($null -eq $prop) {
        return [PSCustomObject]@{ Present = $false; Valid = $true; Value = $DefaultValue }
    }
    if ($prop.Value -is [bool]) {
        return [PSCustomObject]@{ Present = $true; Valid = $true; Value = [bool]$prop.Value }
    }
    return [PSCustomObject]@{ Present = $true; Valid = $false; Value = $false }
}

function Assert-PackageSafeToDisable {
    param(
        [Parameter(Mandatory = $true)][string]$PackageName,
        [Parameter(Mandatory = $true)][System.Collections.Generic.HashSet[string]]$AllowSet,
        [Parameter(Mandatory = $true)][System.Collections.Generic.HashSet[string]]$DenySet
    )
    if ($PackageName -ieq "tools.hulauncher") {
        throw "DENY-GUARD BLOCK: refusing to disable active launcher 'tools.hulauncher'."
    }
    if ($DenySet.Contains($PackageName)) {
        throw "DENY-GUARD BLOCK: package '$PackageName' is protected by hardcoded Deny-Guard."
    }
    if (-not $AllowSet.Contains($PackageName)) {
        throw "ALLOWLIST BLOCK: package '$PackageName' is NOT in the 24-package Category A allowlist."
    }
}

function Confirm-PackageSafeForBackgroundLockdown {
    param(
        [Parameter(Mandatory = $true)][string]$PackageName
    )
    if ($lockdownProtectedSet.Contains($PackageName)) {
        throw ("LOCKDOWN GUARD BLOCK: refusing to restrict background execution on protected package '{0}'." -f $PackageName)
    }
    $allowedLockdownPkgs = @($BackgroundLockdownSpec | ForEach-Object { $_.Package })
    if ($allowedLockdownPkgs -cnotcontains $PackageName) {
        throw ("LOCKDOWN ALLOWLIST BLOCK: package '{0}' is not in BackgroundLockdownSpec." -f $PackageName)
    }
}

function Test-SettingMatchesTarget {
    param(
        [AllowNull()][AllowEmptyString()][object]$OriginalValue,
        [bool]$OriginalWasUnset,
        [AllowEmptyString()][string]$TargetValue
    )
    if ($OriginalWasUnset -or $null -eq $OriginalValue) {
        return $false
    }
    return ([string]$OriginalValue -ceq [string]$TargetValue)
}

function Format-AndroidSettingPutCommand {
    param(
        [Parameter(Mandatory = $true)][ValidateSet("system", "global", "secure")][string]$Namespace,
        [Parameter(Mandatory = $true)][string]$Key,
        [AllowEmptyString()][string]$Value
    )
    $quotedKey = Format-PosixSingleQuoted -Value $Key
    $quotedVal = Format-PosixSingleQuoted -Value $Value
    return ("settings put {0} {1} {2}" -f $Namespace, $quotedKey, $quotedVal)
}

function Format-AndroidSettingDeleteCommand {
    param(
        [Parameter(Mandatory = $true)][ValidateSet("system", "global", "secure")][string]$Namespace,
        [Parameter(Mandatory = $true)][string]$Key
    )
    $quotedKey = Format-PosixSingleQuoted -Value $Key
    return ("settings delete {0} {1}" -f $Namespace, $quotedKey)
}

function Test-SafeRollbackSettingValue {
    param(
        [Parameter(Mandatory = $true)][string]$Namespace,
        [Parameter(Mandatory = $true)][string]$Key,
        [AllowEmptyString()][string]$Value
    )
    if ($null -eq $Value) {
        return $false
    }
    if ($Value.Length -gt 512) {
        return $false
    }
    if ($Value -match '[\x00-\x1F\x7F]') {
        return $false
    }
    $pair = "{0}/{1}" -f $Namespace, $Key
    if ($Value.Length -eq 0) {
        return $true
    }
    if ($pair -ceq "global/network_recommendations_enabled") {
        # Android 9 Pie AOSP GlobalSettingsValidators permits -1 (forced off), 0, or 1
        return ($Value -cmatch '^(?:-1|0|1)\z')
    }
    if ($Value.StartsWith("-")) {
        return $false
    }
    $pkgClassPairs = @(
        "global/xy_ext_bootstart0",
        "system/CURNAVIAPP",
        "system/boot_xyapk",
        "system/boot_xyapk_class"
    )
    if ($pkgClassPairs -ccontains $pair) {
        return ($Value -cmatch '^(?:[A-Za-z0-9_][A-Za-z0-9_-]*(?:\.[A-Za-z0-9_$-]+)*(?:/\.?[A-Za-z_$][A-Za-z0-9_$.-]*)?|\.[A-Za-z_$][A-Za-z0-9_$.-]*)\z')
    }
    $scalePairs = @(
        "global/window_animation_scale",
        "global/transition_animation_scale"
    )
    if ($scalePairs -ccontains $pair) {
        if ($Value -cnotmatch '^(?:\d+(?:\.\d+)?|\.\d+)\z') {
            return $false
        }
        [double]$parsedScale = 0.0
        $okScale = [double]::TryParse(
            $Value,
            [System.Globalization.NumberStyles]::AllowDecimalPoint,
            [System.Globalization.CultureInfo]::InvariantCulture,
            [ref]$parsedScale
        )
        return ($okScale -and ($parsedScale -ge 0.0) -and ($parsedScale -le 10.0))
    }
    $oemTriStatePairs = @(
        "system/bt_pair_ssp_auto",
        "global/wifi_networks_available_notification_on"
    )
    if ($oemTriStatePairs -ccontains $pair) {
        return ($Value -cmatch '^(?:0|1|2)\z')
    }
    return ($Value -cmatch '^(?:0|1)\z')
}

function Test-PackageInDeviceIdleWhitelist {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$Lines,
        [Parameter(Mandatory = $true)][string]$PackageName
    )
    if ($null -eq $Lines -or $Lines.Count -eq 0) {
        return [PSCustomObject]@{ InWhitelist = $false; Scope = "none" }
    }
    $escaped = [regex]::Escape($PackageName)
    $bestScope = "none"
    foreach ($raw in $Lines) {
        if ([string]::IsNullOrWhiteSpace($raw)) { continue }
        $t = $raw.Trim()
        if ($t -match ("^(user|system|system-excidle),{0}(?:,|$)" -f $escaped)) {
            $foundScope = $Matches[1]
            if ($foundScope -eq "user") {
                return [PSCustomObject]@{ InWhitelist = $true; Scope = "user" }
            }
            if ($bestScope -eq "none") {
                $bestScope = $foundScope
            }
        }
    }
    if ($bestScope -ne "none") {
        return [PSCustomObject]@{ InWhitelist = $true; Scope = $bestScope }
    }
    return [PSCustomObject]@{ InWhitelist = $false; Scope = "none" }
}

function ConvertTo-StandbyBucketName {
    param(
        [AllowNull()][AllowEmptyString()][string]$RawValue
    )
    if ([string]::IsNullOrWhiteSpace($RawValue)) {
        return ""
    }
    $tok = $RawValue.Trim().ToLowerInvariant()
    switch ($tok) {
        "5"           { return "active" }
        "10"          { return "active" }
        "20"          { return "working_set" }
        "30"          { return "frequent" }
        "40"          { return "rare" }
        "50"          { return "never" }
        "active"      { return "active" }
        "working_set" { return "working_set" }
        "frequent"    { return "frequent" }
        "rare"        { return "rare" }
        "never"       { return "never" }
        default       { return "" }
    }
}

function Get-StandbyBucketRank {
    param(
        [AllowNull()][AllowEmptyString()][string]$BucketName
    )
    if ([string]::IsNullOrWhiteSpace($BucketName)) {
        return 0
    }
    switch ($BucketName.Trim().ToLowerInvariant()) {
        "active"      { return 10 }
        "working_set" { return 20 }
        "frequent"    { return 30 }
        "rare"        { return 40 }
        "never"       { return 50 }
        default       { return 0 }
    }
}

function Test-StandbyBucketShouldChange {
    param(
        [AllowNull()][AllowEmptyString()][string]$CurrentBucket,
        [AllowNull()][AllowEmptyString()][string]$TargetBucket
    )
    if ([string]::IsNullOrWhiteSpace($TargetBucket)) {
        return $false
    }
    $curNorm = ConvertTo-StandbyBucketName -RawValue $CurrentBucket
    $tgtNorm = ConvertTo-StandbyBucketName -RawValue $TargetBucket
    if ([string]::IsNullOrWhiteSpace($tgtNorm)) {
        return $false
    }
    if ($curNorm -eq $tgtNorm) {
        return $false
    }
    $curRank = Get-StandbyBucketRank -BucketName $curNorm
    $tgtRank = Get-StandbyBucketRank -BucketName $tgtNorm
    if ($curRank -gt 0 -and $tgtRank -gt 0 -and $curRank -ge $tgtRank) {
        return $false
    }
    return $true
}

function ConvertFrom-AppOpsGetOutput {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$Lines,
        [Parameter(Mandatory = $true)][string]$OpName
    )
    if ($null -eq $Lines -or $Lines.Count -eq 0) {
        return "default"
    }
    $escapedOp = [regex]::Escape($OpName)
    $uidModeFallback = ""
    foreach ($raw in $Lines) {
        if ([string]::IsNullOrWhiteSpace($raw)) { continue }
        $t = $raw.Trim()
        if ($t -match ("(?i)^Uid mode:\s*{0}:\s*(allow|ignore|deny|default)\b" -f $escapedOp)) {
            if ([string]::IsNullOrEmpty($uidModeFallback)) {
                $uidModeFallback = $Matches[1].ToLowerInvariant()
            }
            continue
        }
        if ($t -match ("(?i)(?:^|\s){0}:\s*(allow|ignore|deny|default)\b" -f $escapedOp)) {
            return $Matches[1].ToLowerInvariant()
        }
    }
    if (-not [string]::IsNullOrEmpty($uidModeFallback)) {
        return $uidModeFallback
    }
    return "default"
}

function Get-MeminfoRamSummary {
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
Set-Alias -Name Get-MeminfoRamSummaryLines -Value Get-MeminfoRamSummary

function Get-LivePssByPackage {
    param([AllowEmptyCollection()][AllowNull()][string[]]$MeminfoLines)
    $pssMap = @{}
    if ($null -eq $MeminfoLines -or $MeminfoLines.Count -eq 0) {
        return $pssMap
    }
    $seenPids = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    $inv = [System.Globalization.CultureInfo]::InvariantCulture
    $numStyle = [System.Globalization.NumberStyles]::Integer
    foreach ($ln in $MeminfoLines) {
        if ($null -eq $ln) { continue }
        if ($ln -match '^\s*Total PSS by process:') {
            continue
        }
        # Stop unconditionally before "Total PSS by OOM adjustment:" / "Total PSS by category:" / "Total RAM:"
        if ($ln -match '^\s*(Total PSS by OOM adjustment:|Total PSS by category:|Total RAM:)') {
            break
        }
        # Matches Android Pie dumpsys meminfo process PSS rows (comma, space, NBSP, or NNBSP grouping):
        # e.g. "   75,803K: com.google.android.googlequicksearchbox:interactor (pid 24843)"
        if ($ln -match '^\s*(\d[\d,\x20\u00A0\u202F]*)K:\s*([A-Za-z0-9_.]+)(?::[^\s(]+)?\s+\(pid\s+(\d+)') {
            $pidStr = $Matches[3]
            if (-not $seenPids.Add($pidStr)) {
                continue
            }
            $digits = $Matches[1] -replace '[^\d]+', ''
            [long]$kb = 0
            if (-not [long]::TryParse($digits, $numStyle, $inv, [ref]$kb)) {
                continue
            }
            $basePkg = $Matches[2]
            if ($pssMap.ContainsKey($basePkg)) {
                if ($kb -le ([long]::MaxValue - $pssMap[$basePkg])) {
                    $pssMap[$basePkg] = $pssMap[$basePkg] + $kb
                }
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
    $stdErrProp = $Result.PSObject.Properties['StdErr']
    if ($null -ne $stdErrProp -and (-not [string]::IsNullOrWhiteSpace([string]$stdErrProp.Value))) {
        return $false
    }
    if ($Result.Combined -match '(?mi)(SecurityException|Permission Denial|Operation not allowed|Can''t find service:|Unknown permission|Unknown (?:command|package)|No such package|^\s*(?:Error|Failure|Failed|Exception|Invalid|Bad|Usage:)\b)') {
        return $false
    }
    return $true
}

function Assert-ValidPreDebloatBackup {
    param(
        [Parameter(Mandatory = $true)][string]$BackupsRoot,
        [Parameter(Mandatory = $true)][string]$DeviceSerial
    )
    $safeRoot = Assert-SafeLocalFilePath -Path $BackupsRoot
    if (-not (Test-Path -LiteralPath $safeRoot -PathType Container)) {
        throw ("No pre-debloat backup directory found at '{0}'. Run .\tools\bench\01-backup.ps1 -Serial {1} first (or pass -Force to bypass)." -f $BackupsRoot, $DeviceSerial)
    }
    $dirs = @(Get-ChildItem -LiteralPath $safeRoot -Directory -ErrorAction SilentlyContinue |
        Where-Object {
            ($_.Name -match '^\d{8}-\d{6}') -and
            (Test-Path -LiteralPath (Join-Path $_.FullName "backup-manifest.json") -PathType Leaf)
        } |
        Sort-Object Name -Descending)
    $targetSerial = $DeviceSerial.Trim()
    $critFiles = @(
        "home-resolver.txt", "default-input-method.txt",
        "packages-f-u.txt", "packages-enabled.txt", "packages-disabled.txt",
        "settings-system.txt", "settings-global.txt", "settings-secure.txt"
    )
    $lastReason = ""
    foreach ($dir in $dirs) {
        $mp = Join-Path $dir.FullName "backup-manifest.json"
        try {
            [void](Assert-SafeLocalFilePath -Path $dir.FullName)
            [void](Assert-SafeLocalFilePath -Path $mp)
            $item = Get-Item -LiteralPath $mp -ErrorAction Stop
            if ($item.Length -gt 2097152L) { continue }
            $obj = (Get-Content -LiteralPath $mp -Raw -Encoding UTF8 -ErrorAction Stop) | ConvertFrom-Json
            if ($null -eq $obj -or (-not ($obj -is [System.Management.Automation.PSCustomObject]))) { continue }
            if ($null -eq $obj.PSObject.Properties['serial'] -or (-not ($obj.serial -is [string])) -or ($obj.serial.Trim() -cne $targetSerial)) {
                continue
            }
            $bcProp = $obj.PSObject.Properties['backupComplete']
            if ($null -ne $bcProp -and ((-not ($bcProp.Value -is [bool])) -or (-not [bool]$bcProp.Value))) {
                $lastReason = "backup '$($dir.Name)' has backupComplete=false"
                break
            }
            $csfProp = $obj.PSObject.Properties['criticalSnapshotFailures']
            if ($null -ne $csfProp -and $null -ne $csfProp.Value -and @($csfProp.Value).Count -gt 0) {
                $lastReason = "backup '$($dir.Name)' has criticalSnapshotFailures"
                break
            }
            $swProp = $obj.PSObject.Properties['snapshotWarnings']
            if ($null -ne $swProp -and $null -ne $swProp.Value) {
                $badCrit = @($swProp.Value | Where-Object { $null -ne $_ -and $null -ne $_.PSObject.Properties['file'] -and ($critFiles -icontains [string]$_.file) })
                if ($badCrit.Count -gt 0) {
                    $lastReason = "backup '$($dir.Name)' has critical snapshot warnings"
                    break
                }
            }
            $instProp = $obj.PSObject.Properties['prevLauncherInstalled']
            if ($null -eq $instProp -or (-not ($instProp.Value -is [bool]))) {
                $lastReason = "backup '$($dir.Name)' missing boolean prevLauncherInstalled"
                break
            }
            if ([bool]$instProp.Value) {
                $pulledProp = $obj.PSObject.Properties['prevLauncherPulled']
                $shaProp = $obj.PSObject.Properties['prevLauncherSha256']
                $apkPath = Join-Path $dir.FullName "prev-launcher.apk"
                if ($null -eq $pulledProp -or (-not ($pulledProp.Value -is [bool])) -or (-not [bool]$pulledProp.Value)) {
                    $lastReason = "backup '$($dir.Name)' prevLauncherPulled is not true"
                    break
                }
                if (-not (Test-Path -LiteralPath $apkPath -PathType Leaf)) {
                    $lastReason = "backup '$($dir.Name)' missing prev-launcher.apk"
                    break
                }
                [void](Assert-SafeLocalFilePath -Path $apkPath)
                $expSha = if ($null -ne $shaProp -and ($shaProp.Value -is [string])) { $shaProp.Value.Trim().ToLowerInvariant() } else { "" }
                if ($expSha -notmatch '^[0-9a-f]{64}\z') {
                    $lastReason = "backup '$($dir.Name)' invalid prevLauncherSha256"
                    break
                }
                $actSha = (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash.ToLowerInvariant()
                if ($actSha -cne $expSha) {
                    $lastReason = "backup '$($dir.Name)' prev-launcher.apk SHA-256 mismatch"
                    break
                }
            }
            return $dir.FullName
        } catch {
            Write-Verbose ("Skipping unreadable backup candidate '{0}': {1}" -f $dir.FullName, $_.Exception.Message)
        }
    }
    if (-not [string]::IsNullOrEmpty($lastReason)) {
        throw ("Latest pre-debloat backup for serial '{0}' is incomplete ({1}). Re-run .\tools\bench\01-backup.ps1 -Serial {0} first (or pass -Force to bypass)." -f $DeviceSerial, $lastReason)
    }
    throw ("No valid pre-debloat backup for serial '{0}' found in '{1}'. Run .\tools\bench\01-backup.ps1 -Serial {0} first (or pass -Force to bypass)." -f $DeviceSerial, $BackupsRoot)
}

function Wait-ImePackageRegistered {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$PackageName,
        [int]$MaxAttempts = 5,
        [int]$DelayMs = 300
    )
    $prefixPat = '^{0}/' -f [regex]::Escape($PackageName)
    for ($attempt = 1; $attempt -le $MaxAttempts; $attempt++) {
        $listRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $Serial -Command "ime list -a -s" -TimeoutSec 20 -AllowNonZero
        if ($listRes.ExitCode -eq 0 -and $null -ne $listRes.Lines) {
            foreach ($ln in $listRes.Lines) {
                if ($null -ne $ln -and ($ln.Trim() -cmatch $prefixPat)) {
                    return $true
                }
            }
        }
        if ($attempt -lt $MaxAttempts -and $DelayMs -gt 0) {
            Start-Sleep -Milliseconds $DelayMs
        }
    }
    return $false
}

function Find-PriorPackageRollbackManifest {
    param(
        [AllowEmptyCollection()][AllowNull()][object[]]$ManifestFiles,
        [string]$DeviceSerial = ""
    )
    $found = New-Object System.Collections.Generic.List[string]
    if ($null -eq $ManifestFiles) {
        return @()
    }
    $targetSerial = $DeviceSerial.Trim()
    foreach ($pm in $ManifestFiles) {
        if ($null -eq $pm) { continue }
        try {
            $pmPath = if ($pm -is [string]) { $pm } elseif ($null -ne $pm.PSObject.Properties['FullName']) { [string]$pm.FullName } else { "" }
            if ([string]::IsNullOrWhiteSpace($pmPath)) { continue }
            $safePmPath = Assert-SafeLocalFilePath -Path $pmPath
            $pmItem = Get-Item -LiteralPath $safePmPath -ErrorAction Stop
            if ($pmItem.Length -gt 2097152L) { continue }
            $pmRaw = Get-Content -LiteralPath $safePmPath -Raw -Encoding UTF8 -ErrorAction Stop
            if (-not [string]::IsNullOrWhiteSpace($pmRaw)) {
                $pmObj = $pmRaw | ConvertFrom-Json
                if ($null -eq $pmObj -or (-not ($pmObj -is [System.Management.Automation.PSCustomObject]))) { continue }
                if (-not [string]::IsNullOrWhiteSpace($targetSerial)) {
                    $pmSerial = if ($null -ne $pmObj.PSObject.Properties['serial'] -and ($pmObj.serial -is [string])) { ([string]$pmObj.serial).Trim() } else { "" }
                    if ($pmSerial -cne $targetSerial) { continue }
                }
                $pmStatus = if ($null -ne $pmObj.PSObject.Properties['status'] -and ($pmObj.status -is [string])) { [string]$pmObj.status } else { "" }
                $isInc = ($pmStatus -eq "in_progress" -or $pmStatus -eq "completed_with_errors")

                $hasMutation = $false
                $pmPkgs = @(if ($null -ne $pmObj.PSObject.Properties['packagesDisabledByScript'] -and $null -ne $pmObj.packagesDisabledByScript) { $pmObj.packagesDisabledByScript })
                $pmPlanned = @(if ($null -ne $pmObj.PSObject.Properties['packagesPlannedToDisable'] -and $null -ne $pmObj.packagesPlannedToDisable) { $pmObj.packagesPlannedToDisable })
                if ($pmPkgs.Count -gt 0 -or ($isInc -and $pmPlanned.Count -gt 0)) { $hasMutation = $true }

                if (-not $hasMutation -and $null -ne $pmObj.PSObject.Properties['settingsChanges'] -and $null -ne $pmObj.settingsChanges) {
                    $applySet = ($null -ne $pmObj.PSObject.Properties['applySafeSettings'] -and ($pmObj.applySafeSettings -is [bool]) -and [bool]$pmObj.applySafeSettings)
                    foreach ($sr in @($pmObj.settingsChanges)) {
                        if ($null -eq $sr -or (-not ($sr -is [System.Management.Automation.PSCustomObject]))) { continue }
                        $srApp = ($null -ne $sr.PSObject.Properties['applied'] -and ($sr.applied -is [bool]) -and [bool]$sr.applied)
                        $srAlready = ($null -ne $sr.PSObject.Properties['alreadyMatched'] -and ($sr.alreadyMatched -is [bool]) -and [bool]$sr.alreadyMatched)
                        if ($srApp -or ($isInc -and $applySet -and (-not $srAlready))) { $hasMutation = $true; break }
                    }
                }

                if (-not $hasMutation -and $null -ne $pmObj.PSObject.Properties['backgroundLockdownChanges'] -and $null -ne $pmObj.backgroundLockdownChanges) {
                    $applyLd = ($null -ne $pmObj.PSObject.Properties['applyBackgroundLockdown'] -and ($pmObj.applyBackgroundLockdown -is [bool]) -and [bool]$pmObj.applyBackgroundLockdown)
                    foreach ($lr in @($pmObj.backgroundLockdownChanges)) {
                        if ($null -eq $lr -or (-not ($lr -is [System.Management.Automation.PSCustomObject]))) { continue }
                        $wlRem = ($null -ne $lr.PSObject.Properties['whitelistRemoved'] -and ($lr.whitelistRemoved -is [bool]) -and [bool]$lr.whitelistRemoved)
                        $bktApp = ($null -ne $lr.PSObject.Properties['standbyBucketApplied'] -and ($lr.standbyBucketApplied -is [bool]) -and [bool]$lr.standbyBucketApplied)
                        if ($wlRem -or $bktApp -or ($isInc -and $applyLd)) { $hasMutation = $true; break }
                        if ($null -ne $lr.PSObject.Properties['appOps'] -and $null -ne $lr.appOps) {
                            foreach ($op in @($lr.appOps)) {
                                if ($null -ne $op -and $null -ne $op.PSObject.Properties['applied'] -and ($op.applied -is [bool]) -and [bool]$op.applied) {
                                    $hasMutation = $true; break
                                }
                            }
                            if ($hasMutation) { break }
                        }
                    }
                }

                if (-not $hasMutation -and $null -ne $pmObj.PSObject.Properties['imeChange'] -and ($pmObj.imeChange -is [System.Management.Automation.PSCustomObject])) {
                    $ic = $pmObj.imeChange
                    $imeSw = ($null -ne $ic.PSObject.Properties['imeSwitched'] -and ($ic.imeSwitched -is [bool]) -and [bool]$ic.imeSwitched)
                    $gbDis = ($null -ne $ic.PSObject.Properties['gboardDisabledByScript'] -and ($ic.gboardDisabledByScript -is [bool]) -and [bool]$ic.gboardDisabledByScript)
                    $applyIme = ($null -ne $pmObj.PSObject.Properties['applySwitchToAospIme'] -and ($pmObj.applySwitchToAospIme -is [bool]) -and [bool]$pmObj.applySwitchToAospIme)
                    if ($imeSw -or $gbDis -or ($isInc -and $applyIme)) { $hasMutation = $true }
                }

                if (-not $hasMutation -and $null -ne $pmObj.PSObject.Properties['dailyAppsCompiled'] -and $null -ne $pmObj.dailyAppsCompiled) {
                    if (@($pmObj.dailyAppsCompiled).Count -gt 0) { $hasMutation = $true }
                }
                if (-not $hasMutation -and $isInc -and $null -ne $pmObj.PSObject.Properties['dailyAppsPlannedToOptimize'] -and $null -ne $pmObj.dailyAppsPlannedToOptimize) {
                    $applyOpt = ($null -ne $pmObj.PSObject.Properties['applyOptimizeDailyApps'] -and ($pmObj.applyOptimizeDailyApps -is [bool]) -and [bool]$pmObj.applyOptimizeDailyApps)
                    if ($applyOpt -and @($pmObj.dailyAppsPlannedToOptimize).Count -gt 0) { $hasMutation = $true }
                }

                if ($hasMutation) {
                    $found.Add($safePmPath)
                }
            }
        } catch {
            Write-Verbose ("Skipping unreadable rollback manifest: {0}" -f $_.Exception.Message)
        }
    }
    return $found.ToArray()
}
Set-Alias -Name Find-PriorPackageRollbackManifests -Value Find-PriorPackageRollbackManifest

if ($MyInvocation.InvocationName -eq '.') {
    return
}

if (-not [string]::IsNullOrWhiteSpace($Serial) -and (Test-ForbiddenAdbSerial -CandidateSerial $Serial.Trim())) {
    throw ("HARD SAFETY BLOCK: Refusing to target blocked ADB address '{0}' (DRIVEDECK_BLOCKED_ADB_SERIALS)." -f $Serial.Trim())
}
$targetDesc = if ([string]::IsNullOrWhiteSpace($Serial)) { "YT5760B USB ADB device" } else { $Serial.Trim() }
if (-not $PSCmdlet.ShouldProcess($targetDesc, ("Execute reversible YT5760B debloat/optimization (Mode={0})" -f $Mode))) {
    return
}

$paths = Get-BenchPathSet -BenchDir $PSScriptRoot
$adb = Find-AdbExecutable -BenchDir $PSScriptRoot
$deviceSerial = Resolve-AdbDevice -AdbPath $adb -Serial $Serial

Write-Host "[DEBLOAT] Mode   : $Mode" -ForegroundColor Cyan
Write-Host "[DEBLOAT] ADB    : $adb" -ForegroundColor Cyan
Write-Host "[DEBLOAT] Device : $deviceSerial" -ForegroundColor Cyan
Write-Host "[DEBLOAT] Guards : Allowlist=24 Cat A | DenyGuard=89 (82 Cat C + 7 explicit guards) | Overlap=0" -ForegroundColor Green

[void](Show-PieSpoofBanner -AdbPath $adb -Serial $deviceSerial)

if ($Mode -eq "Preview") {
    $enabledPkgs = @(Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "enabled")
    $disabledPkgs = @(Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "disabled")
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
    foreach ($spec in $SafeSettingsSpec) {
        if ($spec.Namespace -ceq "system" -and $spec.Key -ceq "CURNAVIAPP" -and (-not $enabledSet.Contains("ru.yandex.yandexmaps"))) {
            Write-Host "  [SKIP NO APP ] system/CURNAVIAPP: skipped because 'ru.yandex.yandexmaps' is not installed/enabled" -ForegroundColor DarkGray
            continue
        }
        $cur = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace $spec.Namespace -Key $spec.Key
        $wasUnset = ($null -eq $cur -or $cur -eq "null")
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
    foreach ($lspec in $BackgroundLockdownSpec) {
        $pkg = $lspec.Package
        if (-not $enabledSet.Contains($pkg)) {
            Write-Host ("  [NOT INSTALLED/DISABLED] {0}" -f $pkg) -ForegroundColor DarkGray
            continue
        }
        $quotedPkg = Format-PosixSingleQuoted -Value $pkg
        $wlInfo = Test-PackageInDeviceIdleWhitelist -Lines $wlRes.Lines -PackageName $pkg
        $bktRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("am get-standby-bucket {0}" -f $quotedPkg) -TimeoutSec 20 -AllowNonZero
        $curBkt = ConvertTo-StandbyBucketName -RawValue $bktRes.StdOut
        $bktDisp = if ([string]::IsNullOrEmpty($curBkt)) { $bktRes.StdOut.Trim() } else { $curBkt }
        $opsSummary = New-Object System.Collections.Generic.List[string]
        if ($lspec.AppOps.Count -gt 0) {
            $aoRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("cmd appops get {0}" -f $quotedPkg) -TimeoutSec 20 -AllowNonZero
            foreach ($opSpec in $lspec.AppOps) {
                $curMode = ConvertFrom-AppOpsGetOutput -Lines $aoRes.Lines -OpName $opSpec.Op
                $opsSummary.Add(("{0}:{1}->{2}" -f $opSpec.Op, $curMode, $opSpec.Mode))
            }
        }
        $wlText = if ($lspec.RemoveFromDeviceIdleWhitelist) { "whitelist=$($wlInfo.Scope)->remove" } else { "whitelist=untouched" }
        $opsText = if ($opsSummary.Count -gt 0) { ($opsSummary -join ", ") } else { "appops=untouched" }
        Write-Host ("  [{0}] {1} | bucket={2}->{3} | {4}" -f $pkg, $wlText, $bktDisp, $lspec.StandbyBucket, $opsText) -ForegroundColor Gray
    }

    Write-Host ""
    Write-Host "=== AOSP IME SWITCH PREVIEW (applied only with -Mode ApplySafe -SwitchToAospIme) ===" -ForegroundColor Cyan
    $curIme = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace "secure" -Key "default_input_method"
    $aospAvail = $enabledSet.Contains($AospImePackage)
    $gboardState = if ($enabledSet.Contains($GboardPackage)) { "enabled" } elseif ($disabledSet.Contains($GboardPackage)) { "disabled" } else { "not_installed" }
    Write-Host ("  default_input_method='{0}' -> target='{1}' | AOSP IME enabled={2} | Gboard={3}" -f $curIme, $AospImeId, $aospAvail, $gboardState) -ForegroundColor Gray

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
    $enabledPkgs = @(Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "enabled")
    $disabledPkgs = @(Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "disabled")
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
    foreach ($spec in $SafeSettingsSpec) {
        if ($spec.Namespace -ceq "system" -and $spec.Key -ceq "CURNAVIAPP" -and (-not $enabledSet.Contains("ru.yandex.yandexmaps"))) {
            if ($ApplySafeSettings) {
                Write-Warning "[DEBLOAT] Skipping system/CURNAVIAPP binding: 'ru.yandex.yandexmaps' is not installed/enabled on device."
            }
            continue
        }
        $cur = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace $spec.Namespace -Key $spec.Key -ThrowOnError
        $wasUnset = ($cur -eq "null")
        $origVal = if ($wasUnset) { $null } else { $cur }
        $alreadyTarget = Test-SettingMatchesTarget -OriginalValue $origVal -OriginalWasUnset $wasUnset -TargetValue $spec.TargetValue
        if ($ApplySafeSettings -and (-not $alreadyTarget)) {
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
        if (-not (Test-SettingsMutationSucceeded -Result $wlPreRes)) {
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
            if (-not (Test-SettingsMutationSucceeded -Result $bktRes)) {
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
                if (-not (Test-SettingsMutationSucceeded -Result $aoRes)) {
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

            $needWhitelistRemove = ($lspec.RemoveFromDeviceIdleWhitelist -and $wlInfo.InWhitelist -and ($wlInfo.Scope -eq "user"))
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
                standbyBucketApplied          = $false
                appOps                        = @($appOpRecs.ToArray())
            })
        }
    }

    # 4. Plan optional AOSP IME switch
    $imeRecord = $null
    $imeNeedsChange = $false
    if ($SwitchToAospIme) {
        $aospAvailable = $enabledSet.Contains($AospImePackage)
        $origDefaultIme = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace "secure" -Key "default_input_method" -ThrowOnError
        $origDefaultImeUnset = ($origDefaultIme -eq "null")
        $origEnabledImes = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace "secure" -Key "enabled_input_methods" -ThrowOnError
        $origEnabledImesUnset = ($null -eq $origEnabledImes -or $origEnabledImes -eq "null")
        $gboardPreState = if ($enabledSet.Contains($GboardPackage)) { "enabled" } elseif ($disabledSet.Contains($GboardPackage)) { "disabled" } else { "not_installed" }
        $needImeSet = $aospAvailable -and ($origDefaultImeUnset -or ($origDefaultIme -ne $AospImeId))
        $needGboardDisable = $aospAvailable -and ($gboardPreState -eq "enabled")
        if (-not $aospAvailable) {
            Write-Warning ("[DEBLOAT] -SwitchToAospIme skipped: '{0}' is not installed/enabled on device." -f $AospImePackage)
        } elseif ($needImeSet -or $needGboardDisable) {
            $imeNeedsChange = $true
        }
        $imeRecord = [PSCustomObject]@{
            targetIme                   = $AospImeId
            aospPackage                 = $AospImePackage
            aospAvailable               = $aospAvailable
            originalDefaultIme          = if ($origDefaultImeUnset) { $null } else { $origDefaultIme }
            originalDefaultImeWasUnset  = $origDefaultImeUnset
            originalEnabledImes         = if ($origEnabledImesUnset) { $null } else { $origEnabledImes }
            originalEnabledImesWasUnset = $origEnabledImesUnset
            gboardPackage               = $GboardPackage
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
    $priorManifests = @()
    if (Test-Path -LiteralPath $paths.BackupsRoot -PathType Container) {
        $priorManifests = @(Get-ChildItem -LiteralPath $paths.BackupsRoot -Filter "debloat-rollback-*.json" -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -cmatch '^debloat-rollback-\d{8}-\d{6}(?:_\d{2,})?\.json\z' } |
            Sort-Object -Property @{
                Expression = {
                    if ($_.Name -cmatch '^debloat-rollback-(\d{8}-\d{6})(?:_(\d+))?\.json\z') {
                        $suf = if ($Matches[2]) { $Matches[2].PadLeft(10, '0') } else { '0000000000' }
                        "{0}_{1}" -f $Matches[1], $suf
                    } else { $_.Name }
                }
                Descending = $true
            })
    }

    # CRITICAL: Persist rollback manifest BEFORE executing any mutating ADB command!
    $ts = Get-BenchTimestamp
    [System.IO.Directory]::CreateDirectory($paths.BackupsRoot) | Out-Null
    $manifestPath = Join-Path $paths.BackupsRoot ("debloat-rollback-{0}.json" -f $ts)
    $collisionIdx = 1
    while (Test-Path -LiteralPath $manifestPath) {
        # Underscore suffix sorts newer than ".json" in both ordinal ASCII and Windows culture Sort-Object.
        $manifestPath = Join-Path $paths.BackupsRoot ("debloat-rollback-{0}_{1:D2}.json" -f $ts, $collisionIdx)
        $collisionIdx++
    }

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
    Save-Utf8File -Path $manifestPath -Content (($manifestObj | ConvertTo-Json -Depth 8) + "`n") -Atomic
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

        # Execute 2: Pie-verified Safe Settings (skipping unchanged settings + POSIX-quoting keys)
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

        # Execute 3: Optional Background Lockdown (deviceidle whitelist, standby-bucket, AppOps)
        if ($ApplyBackgroundLockdown) {
            Write-Host "[DEBLOAT] Applying reversible background lockdown..." -ForegroundColor Cyan
            foreach ($lrec in $lockdownRecords) {
                Confirm-PackageSafeForBackgroundLockdown -PackageName $lrec.package
                $quotedPkg = Format-PosixSingleQuoted -Value $lrec.package

                if ($lrec.removeFromDeviceIdleWhitelist -and $lrec.originalInWhitelist -and ($lrec.originalWhitelistScope -eq "user")) {
                    $wlCmd = "dumpsys deviceidle whitelist {0}" -f (Format-PosixSingleQuoted -Value ("-" + $lrec.package))
                    $wlRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $wlCmd -TimeoutSec 20 -AllowNonZero
                    if (Test-SettingsMutationSucceeded -Result $wlRes) {
                        $lrec.whitelistRemoved = $true
                        Write-Host ("  [LOCKDOWN OK]   {0}: removed from deviceidle whitelist" -f $lrec.package) -ForegroundColor Green
                    } else {
                        $failedLockdown.Add(("{0}:deviceidle" -f $lrec.package))
                        Write-Warning ("  [LOCKDOWN FAIL] {0} deviceidle whitelist remove: {1}" -f $lrec.package, $wlRes.Combined.Trim())
                    }
                }

                if (Test-StandbyBucketShouldChange -CurrentBucket $lrec.originalStandbyBucket -TargetBucket $lrec.targetStandbyBucket) {
                    $bktCmd = "am set-standby-bucket {0} {1}" -f $quotedPkg, (Format-PosixSingleQuoted -Value $lrec.targetStandbyBucket)
                    $bktRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $bktCmd -TimeoutSec 20 -AllowNonZero
                    if (Test-SettingsMutationSucceeded -Result $bktRes) {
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
                    if (Test-SettingsMutationSucceeded -Result $opRes) {
                        $opRec.applied = $true
                        Write-Host ("  [LOCKDOWN OK]   {0}: appops {1} = {2} (was {3})" -f $lrec.package, $opRec.op, $opRec.targetMode, $opRec.originalMode) -ForegroundColor Green
                    } else {
                        $failedLockdown.Add(("{0}:{1}" -f $lrec.package, $opRec.op))
                        Write-Warning ("  [LOCKDOWN FAIL] {0} appops {1}: {2}" -f $lrec.package, $opRec.op, $opRes.Combined.Trim())
                    }
                }
            }
        }

        # Execute 4: Optional AOSP IME Switch (only if AOSP LatinIME is installed & enabled!)
        if ($SwitchToAospIme -and $null -ne $imeRecord -and $imeRecord.aospAvailable) {
            Write-Host "[DEBLOAT] Switching default IME to AOSP LatinIME (reversible)..." -ForegroundColor Cyan
            $quotedAospIme = Format-PosixSingleQuoted -Value $imeRecord.targetIme
            $aospActive = (-not $imeRecord.originalDefaultImeWasUnset) -and ($imeRecord.originalDefaultIme -eq $imeRecord.targetIme)

            if (-not $aospActive) {
                $imeEnRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("ime enable {0}" -f $quotedAospIme) -TimeoutSec 20 -AllowNonZero
                $imeSetRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("ime set {0}" -f $quotedAospIme) -TimeoutSec 20 -AllowNonZero
                $verifyIme = Get-AndroidSettingValue -AdbPath $adb -Serial $deviceSerial -Namespace "secure" -Key "default_input_method"
                if ($imeSetRes.ExitCode -eq 0 -and $verifyIme -eq $imeRecord.targetIme) {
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

            if ($aospActive -and $imeRecord.gboardPreState -eq "enabled") {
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

        # Execute 5: Optional ART speed-profile optimization for daily apps
        if ($OptimizeDailyApps -and $plannedToOptimize.Count -gt 0) {
            Write-Host ("[DEBLOAT] Running ART speed-profile compilation on {0} installed daily/OEM app(s)..." -f $plannedToOptimize.Count) -ForegroundColor Cyan
            foreach ($optPkg in $plannedToOptimize) {
                if ($optPkg -ceq "tools.hulauncher") {
                    $profCmd = "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE -n tools.hulauncher/androidx.profileinstaller.ProfileInstallReceiver"
                    $profRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $profCmd -TimeoutSec 30 -AllowNonZero
                    $profCode = -1
                    if ($profRes.Combined -match 'result=(-?\d+)') { $profCode = [int]$Matches[1] }
                    if ($profRes.ExitCode -eq 0 -and ($profCode -eq 1 -or $profCode -eq 2)) {
                        Write-Host ("  [PROFILE OK]   tools.hulauncher INSTALL_PROFILE result={0}" -f $profCode) -ForegroundColor Green
                    } else {
                        Write-Warning ("  [PROFILE WARN] tools.hulauncher INSTALL_PROFILE unexpected exit={0} result={1}: {2}" -f $profRes.ExitCode, $profCode, $profRes.Combined.Trim())
                        $profCheck = Test-LauncherProfileNonEmpty -AdbPath $adb -Serial $deviceSerial
                        if (-not $profCheck.NonEmpty) {
                            Write-Warning ("  [PROFILE WARN] Could not verify non-empty primary.prof/cur.prof (status={0}, bytes={1})." -f $profCheck.Status, $profCheck.MaxBytes)
                        }
                    }
                }
                $quotedOptPkg = Format-PosixSingleQuoted -Value $optPkg
                $compRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("cmd package compile -m speed-profile -f {0}" -f $quotedOptPkg) -TimeoutSec 180 -AllowNonZero
                if (Test-SettingsMutationSucceeded -Result $compRes) {
                    $dailyAppsCompiled.Add($optPkg)
                    Write-Host ("  [DEXOPT OK]   {0}" -f $optPkg) -ForegroundColor Green
                } else {
                    $failedOptimizes.Add($optPkg)
                    Write-Warning ("  [DEXOPT FAIL] {0} (exit={1}): {2}" -f $optPkg, $compRes.ExitCode, $compRes.Combined.Trim())
                }
            }
        }

        # Verify disabled state via live pm list packages -d --user 0
        $disabledAfter = @(Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "disabled")
        $disabledAfterSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
        foreach ($p in $disabledAfter) { [void]$disabledAfterSet.Add($p) }

        foreach ($pkg in $disabledByScript) {
            if (-not $disabledAfterSet.Contains($pkg)) {
                $verifyMissing.Add($pkg)
            }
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

    $hadNonPackageChanges = $settingsNeedChange -or $lockdownNeedsChange -or $imeNeedsChange -or ($plannedToOptimize.Count -gt 0)
    if ($disabledByScript.Count -eq 0 -and $hadNonPackageChanges -and $priorManifests.Count -gt 0) {
        $priorPackageManifests = @(Find-PriorPackageRollbackManifest -ManifestFiles $priorManifests -DeviceSerial $deviceSerial)
        if ($priorPackageManifests.Count -gt 0) {
            $refPriorPath = $priorPackageManifests[0]
            Write-Host ""
            Write-Warning "This manifest recorded 0 newly disabled packages (tweaks-only run). Running '-Mode Rollback' without -RollbackFile will ONLY restore this latest manifest."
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
    $maxManifestBytes = 2 * 1024 * 1024
    $resolvedManifest = ""
    $autoSelectedCandidates = @()
    if (-not [string]::IsNullOrWhiteSpace($RollbackFile)) {
        $resolvedManifest = Resolve-BenchFilePath -InputPath $RollbackFile -BenchDir $PSScriptRoot
        if (-not (Test-Path -LiteralPath $resolvedManifest -PathType Leaf)) {
            throw "Rollback manifest file not found: $resolvedManifest"
        }
    } else {
        $safeBackupsRoot = Assert-SafeLocalFilePath -Path $paths.BackupsRoot
        if (-not (Test-Path -LiteralPath $safeBackupsRoot -PathType Container)) {
            throw "No backups directory found at '$($paths.BackupsRoot)'. Pass -RollbackFile explicitly."
        }
        $allCandidates = @(Get-ChildItem -LiteralPath $safeBackupsRoot -Filter "debloat-rollback-*.json" -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -cmatch '^debloat-rollback-\d{8}-\d{6}(?:_\d{2,})?\.json\z' } |
            Sort-Object -Property @{
                Expression = {
                    if ($_.Name -cmatch '^debloat-rollback-(\d{8}-\d{6})(?:_(\d+))?\.json\z') {
                        $suf = if ($Matches[2]) { $Matches[2].PadLeft(10, '0') } else { '0000000000' }
                        "{0}_{1}" -f $Matches[1], $suf
                    } else { $_.Name }
                }
                Descending = $true
            })
        if ($allCandidates.Count -eq 0) {
            throw "No debloat-rollback-*.json manifests found in '$($paths.BackupsRoot)'."
        }
        $deviceCandidates = New-Object System.Collections.Generic.List[object]
        $targetSerial = $deviceSerial.Trim()
        foreach ($cand in $allCandidates) {
            try {
                [void](Assert-SafeLocalFilePath -Path $cand.FullName)
                if ($cand.Length -gt $maxManifestBytes) { continue }
                $candRaw = Get-Content -LiteralPath $cand.FullName -Raw -Encoding UTF8 -ErrorAction Stop
                if ([string]::IsNullOrWhiteSpace($candRaw)) { continue }
                $candObj = $candRaw | ConvertFrom-Json
                if ($null -ne $candObj -and ($candObj -is [System.Management.Automation.PSCustomObject]) -and
                    $null -ne $candObj.PSObject.Properties['serial'] -and ($candObj.serial -is [string]) -and
                    $candObj.serial.Trim() -ceq $targetSerial) {
                    $deviceCandidates.Add($cand)
                }
            } catch {
                Write-Verbose ("Skipping unreadable or unsafe rollback candidate '{0}': {1}" -f $cand.FullName, $_.Exception.Message)
            }
        }
        if ($deviceCandidates.Count -eq 0) {
            throw ("No debloat-rollback-*.json manifests found for device '{0}' in '{1}' (checked {2} manifest(s)). Pass -RollbackFile explicitly if needed." -f $deviceSerial, $paths.BackupsRoot, $allCandidates.Count)
        }
        $autoSelectedCandidates = @($deviceCandidates.ToArray())
        $resolvedManifest = Assert-SafeLocalFilePath -Path $autoSelectedCandidates[0].FullName
    }

    if ((Get-Item -LiteralPath $resolvedManifest).Length -gt $maxManifestBytes) {
        throw ("SAFETY BLOCK: Rollback manifest '{0}' exceeds maximum allowed size (2 MiB)." -f $resolvedManifest)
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

    # Validate rollback schema version (strict integer 1 or 2) and presence of at least one rollback schema key
    $schemaVerProp = $manifest.PSObject.Properties['schemaVersion']
    $schemaVerVal = $null
    if ($null -ne $schemaVerProp) { $schemaVerVal = $schemaVerProp.Value }
    $validSchemaVer = ($null -ne $schemaVerVal) -and
        (($schemaVerVal -is [int]) -or ($schemaVerVal -is [long])) -and
        (([long]$schemaVerVal -eq 1L) -or ([long]$schemaVerVal -eq 2L))
    $rollbackSchemaKeys = @("packagesDisabledByScript", "packagesPlannedToDisable", "settingsChanges", "backgroundLockdownChanges", "imeChange", "dailyAppsCompiled", "dailyAppsPlannedToOptimize")
    $hasRollbackKey = $false
    foreach ($rk in $rollbackSchemaKeys) {
        if ($null -ne $manifest.PSObject.Properties[$rk]) {
            $hasRollbackKey = $true
            break
        }
    }
    if ((-not $validSchemaVer) -or (-not $hasRollbackKey)) {
        throw ("SAFETY BLOCK: File '{0}' is not a valid debloat rollback manifest (schemaVersion='{1}', rollbackKeysFound={2})." -f $resolvedManifest, $schemaVerVal, $hasRollbackKey)
    }

    # Verify target serial matches manifest serial strictly (string + case-sensitive) to prevent cross-device rollback
    $manifestSerialProp = $manifest.PSObject.Properties['serial']
    $manifestSerialRaw = $null
    if ($null -ne $manifestSerialProp) { $manifestSerialRaw = $manifestSerialProp.Value }
    $manifestSerial = if ($manifestSerialRaw -is [string]) { $manifestSerialRaw.Trim() } else { "" }
    if ([string]::IsNullOrWhiteSpace($manifestSerial) -or ($manifestSerial -cne $deviceSerial)) {
        throw ("SAFETY BLOCK: Rollback manifest serial '{0}' does not match connected device '{1}'. Refusing cross-device or unverified rollback." -f $manifestSerial, $deviceSerial)
    }

    # Select ONLY packages disabled by our script (for incomplete status, ordered deduplicated union of disabled U planned)
    $manifestStatus = if ($null -ne $manifest.PSObject.Properties['status'] -and ($manifest.status -is [string])) { [string]$manifest.status } else { "" }
    $isIncompleteStatus = ($manifestStatus -eq "in_progress" -or $manifestStatus -eq "completed_with_errors")
    $pkgUnionList = New-Object System.Collections.Generic.List[string]
    $pkgUnionSeen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    if ($null -ne $manifest.PSObject.Properties['packagesDisabledByScript'] -and $null -ne $manifest.packagesDisabledByScript) {
        foreach ($item in @($manifest.packagesDisabledByScript)) {
            if ($null -ne $item -and $pkgUnionSeen.Add([string]$item)) { $pkgUnionList.Add([string]$item) }
        }
    }
    if ($isIncompleteStatus) {
        Write-Warning ("[ROLLBACK] Manifest status is '{0}'; restoring recorded and planned mutations to guarantee clean recovery." -f $manifestStatus)
        if ($null -ne $manifest.PSObject.Properties['packagesPlannedToDisable'] -and $null -ne $manifest.packagesPlannedToDisable) {
            foreach ($item in @($manifest.packagesPlannedToDisable)) {
                if ($null -ne $item -and $pkgUnionSeen.Add([string]$item)) { $pkgUnionList.Add([string]$item) }
            }
        }
    }
    $packagesToEnable = @($pkgUnionList.ToArray())

    if ($autoSelectedCandidates.Count -gt 1 -and $packagesToEnable.Count -eq 0) {
        $earlierPkgManifests = @(Find-PriorPackageRollbackManifest -ManifestFiles ($autoSelectedCandidates | Select-Object -Skip 1))
        if ($earlierPkgManifests.Count -gt 0) {
            Write-Warning "Auto-selected latest manifest has 0 disabled packages, while an earlier manifest recorded disabled packages."
            Write-Host ("  Earlier rollback manifest : {0}" -f $earlierPkgManifests[0]) -ForegroundColor Yellow
            Write-Host ("  Rollback earlier packages : powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback -RollbackFile {0}" -f (Format-PsSingleQuoted -Value $earlierPkgManifests[0])) -ForegroundColor Yellow
            if ($earlierPkgManifests.Count -gt 1) {
                foreach ($extraPath in ($earlierPkgManifests | Select-Object -Skip 1)) {
                    Write-Host ("  Additional earlier manifest: {0}" -f $extraPath) -ForegroundColor Yellow
                }
            }
        }
    }

    # Exact reverse order of ApplySafe: 5 (dexopt) -> 4 (IME) -> 3 (lockdown) -> 2 (settings) -> 1 (packages + verify)

    # Rollback 5: ART speed-profile compile reset
    $resetDexoptCount = 0
    $failedDexoptReset = New-Object System.Collections.Generic.List[string]
    $applyOptBool = Read-StrictJsonBool -Object $manifest -PropertyName "applyOptimizeDailyApps" -DefaultValue $false
    if (-not $applyOptBool.Valid) {
        $failedDexoptReset.Add("applyOptimizeDailyApps (non-boolean)")
        Write-Warning "  [DEXOPT REJECTED] Field 'applyOptimizeDailyApps' in rollback manifest is not a JSON boolean."
    }
    $manifestApplyOptimize = $applyOptBool.Valid -and $applyOptBool.Value
    $dexoptList = New-Object System.Collections.Generic.List[string]
    $dexoptSeen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    if ($applyOptBool.Valid) {
        if ($null -ne $manifest.PSObject.Properties['dailyAppsCompiled'] -and $null -ne $manifest.dailyAppsCompiled) {
            foreach ($item in @($manifest.dailyAppsCompiled)) {
                if ($null -ne $item -and $dexoptSeen.Add([string]$item)) { $dexoptList.Add([string]$item) }
            }
        }
        if ($isIncompleteStatus -and $manifestApplyOptimize -and $null -ne $manifest.PSObject.Properties['dailyAppsPlannedToOptimize'] -and $null -ne $manifest.dailyAppsPlannedToOptimize) {
            foreach ($item in @($manifest.dailyAppsPlannedToOptimize)) {
                if ($null -ne $item -and $dexoptSeen.Add([string]$item)) { $dexoptList.Add([string]$item) }
            }
        }
    }
    foreach ($optPkg in $dexoptList) {
        if ([string]::IsNullOrWhiteSpace($optPkg)) { continue }
        if (($optPkg -notmatch '^[A-Za-z0-9_.]+\z') -or ($OptimizeDailyAppsPackages -cnotcontains $optPkg)) {
            $failedDexoptReset.Add(("{0} (rejected)" -f $optPkg))
            continue
        }
        $rstRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("cmd package compile --reset {0}" -f (Format-PosixSingleQuoted -Value $optPkg)) -TimeoutSec 120 -AllowNonZero
        if (Test-SettingsMutationSucceeded -Result $rstRes) {
            $resetDexoptCount++
            Write-Host ("  [DEXOPT RESET] {0}" -f $optPkg) -ForegroundColor Green
        } else {
            $failedDexoptReset.Add($optPkg)
            Write-Warning ("  [DEXOPT FAIL]  {0} compile --reset: {1}" -f $optPkg, $rstRes.Combined.Trim())
        }
    }

    # Rollback 4: AOSP IME switch & Gboard re-enable
    $restoredIme = 0
    $failedImeRollback = New-Object System.Collections.Generic.List[string]
    $applyImeBool = Read-StrictJsonBool -Object $manifest -PropertyName "applySwitchToAospIme" -DefaultValue $false
    if (-not $applyImeBool.Valid) {
        $failedImeRollback.Add("applySwitchToAospIme (non-boolean)")
        Write-Warning "  [IME REJECTED] Field 'applySwitchToAospIme' in rollback manifest is not a JSON boolean."
    }
    $manifestApplyIme = $applyImeBool.Valid -and $applyImeBool.Value
    $imeComponentPattern = '[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+/(?:\.?[A-Za-z_$][A-Za-z0-9_$]*(?:\.[A-Za-z_$][A-Za-z0-9_$]*)*)'
    $imeSingleRegex = ('^{0}\z' -f $imeComponentPattern)
    $imeEnabledListRegex = ('^{0}(?:;-?\d+)*(?::{0}(?:;-?\d+)*)*\z' -f $imeComponentPattern)
    $imeProp = $manifest.PSObject.Properties['imeChange']
    if ($null -ne $imeProp -and $null -ne $imeProp.Value) {
        if (-not ($imeProp.Value -is [System.Management.Automation.PSCustomObject])) {
            $failedImeRollback.Add("invalid_imeChange (not a JSON object)")
            Write-Warning "  [IME REJECTED] imeChange in rollback manifest must be a JSON object."
        } elseif ($applyImeBool.Valid) {
            $imeRec = $imeProp.Value
            $aospAvailB = Read-StrictJsonBool -Object $imeRec -PropertyName "aospAvailable" -DefaultValue $true
            $gbDisB = Read-StrictJsonBool -Object $imeRec -PropertyName "gboardDisabledByScript" -DefaultValue $false
            $imeSwB = Read-StrictJsonBool -Object $imeRec -PropertyName "imeSwitched" -DefaultValue $false
            $origDefUnsetB = Read-StrictJsonBool -Object $imeRec -PropertyName "originalDefaultImeWasUnset" -DefaultValue $false
            $origEnUnsetB = Read-StrictJsonBool -Object $imeRec -PropertyName "originalEnabledImesWasUnset" -DefaultValue $false
            $imeBoolErrors = $false
            foreach ($bCheck in @(
                @{ Name = "aospAvailable"; Res = $aospAvailB },
                @{ Name = "gboardDisabledByScript"; Res = $gbDisB },
                @{ Name = "imeSwitched"; Res = $imeSwB },
                @{ Name = "originalDefaultImeWasUnset"; Res = $origDefUnsetB },
                @{ Name = "originalEnabledImesWasUnset"; Res = $origEnUnsetB }
            )) {
                if (-not $bCheck.Res.Valid) {
                    $failedImeRollback.Add(("{0} (non-boolean)" -f $bCheck.Name))
                    Write-Warning ("  [IME REJECTED] Field '{0}' in imeChange is not a JSON boolean." -f $bCheck.Name)
                    $imeBoolErrors = $true
                }
            }

            $gbProp = $imeRec.PSObject.Properties['gboardPackage']
            $gbPkgValid = $true
            $gbPkg = $GboardPackage
            if ($null -ne $gbProp) {
                if ((-not ($gbProp.Value -is [string])) -or ($gbProp.Value -cne $GboardPackage)) {
                    $gbPkgValid = $false
                    $failedImeRollback.Add(("invalid_gboardPackage ({0})" -f $gbProp.Value))
                    Write-Warning ("  [IME REJECTED] Tampered gboardPackage in rollback manifest: '{0}'" -f $gbProp.Value)
                } else {
                    $gbPkg = [string]$gbProp.Value
                }
            }

            if (-not $imeBoolErrors) {
                $aospAvail = $aospAvailB.Value
                $targetImeVal = if ($null -ne $imeRec.PSObject.Properties['targetIme'] -and ($imeRec.targetIme -is [string])) { [string]$imeRec.targetIme } else { $AospImeId }
                $gbDisabled = $gbDisB.Value
                $gbPreState = if ($null -ne $imeRec.PSObject.Properties['gboardPreState'] -and ($imeRec.gboardPreState -is [string])) { [string]$imeRec.gboardPreState } else { "" }
                $gboardEnableSucceeded = $false
                $gboardEnableFailed = $false
                if ($gbPkgValid -and ($gbDisabled -or ($isIncompleteStatus -and $manifestApplyIme -and $aospAvail -and $gbPreState -eq "enabled"))) {
                    $gbEnRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("pm enable --user 0 {0}" -f (Format-PosixSingleQuoted -Value $gbPkg)) -TimeoutSec 30 -AllowNonZero
                    if ($gbEnRes.ExitCode -eq 0 -and ($gbEnRes.Combined -match 'new state:\s*enabled')) {
                        $gboardEnableSucceeded = $true
                        $restoredIme++
                        Write-Host ("  [IME RESTORED] Re-enabled {0}" -f $gbPkg) -ForegroundColor Green
                        $immsReady = Wait-ImePackageRegistered -AdbPath $adb -Serial $deviceSerial -PackageName $gbPkg -MaxAttempts 5 -DelayMs 300
                        if (-not $immsReady) {
                            Write-Warning ("  [IME WARN]     IMMS did not list '{0}' in 'ime list -a -s' after settle poll; proceeding with restore attempts." -f $gbPkg)
                        }
                    } else {
                        $gboardEnableFailed = $true
                        $failedImeRollback.Add("enable_gboard")
                        Write-Warning ("  [IME FAIL]     Failed to re-enable {0}; aborting enabled_input_methods/default_input_method overwrite so AOSP LatinIME remains active: {1}" -f $gbPkg, $gbEnRes.Combined.Trim())
                    }
                }

                $imeSwitched = $imeSwB.Value
                $origImeProp = $imeRec.PSObject.Properties['originalDefaultIme']
                $origIme = $null
                if ($null -ne $origImeProp) { $origIme = $origImeProp.Value }
                $origImeUnset = $origDefUnsetB.Value
                $imeHadDelta = $origImeUnset -or ($null -eq $origIme) -or (($origIme -is [string]) -and ($origIme -cne $targetImeVal))
                $shouldRestoreDefaultIme = $imeSwitched -or ($isIncompleteStatus -and $manifestApplyIme -and $aospAvail -and $imeHadDelta)
                $shouldRestoreEnabledImes = $shouldRestoreDefaultIme -or $gboardEnableSucceeded
                if ((-not $gboardEnableFailed) -and ($shouldRestoreEnabledImes -or $shouldRestoreDefaultIme)) {
                    # Lazy helper: built-in AOSP/Gboard are always allowed; query 'ime list -a -s' ONLY if a
                    # syntactically valid third-party IME package appears in the rollback manifest.
                    $allowedImePackages = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
                    [void]$allowedImePackages.Add($AospImePackage)
                    [void]$allowedImePackages.Add($GboardPackage)
                    $imeListQueried = $false
                    $testAllowedImePkg = {
                        param([string]$PkgName)
                        if ([string]::IsNullOrEmpty($PkgName)) { return $false }
                        if ($allowedImePackages.Contains($PkgName)) { return $true }
                        if (-not $imeListQueried) {
                            $imeListQueried = $true
                            $imeListRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command "ime list -a -s" -TimeoutSec 20 -AllowNonZero
                            if ($imeListRes.ExitCode -eq 0 -and $null -ne $imeListRes.Lines) {
                                foreach ($imeLine in $imeListRes.Lines) {
                                    $trimmedIme = if ($null -eq $imeLine) { "" } else { $imeLine.Trim() }
                                    if ($trimmedIme -cmatch $imeSingleRegex) {
                                        $slashIdx = $trimmedIme.IndexOf('/')
                                        if ($slashIdx -gt 0) {
                                            [void]$allowedImePackages.Add($trimmedIme.Substring(0, $slashIdx))
                                        }
                                    }
                                }
                            }
                        }
                        return $allowedImePackages.Contains($PkgName)
                    }

                    # Restore secure/enabled_input_methods FIRST so IMMS on Pie low_ram=true accepts default_input_method
                    # (also restored whenever Gboard was re-enabled after disable, even if default IME was unchanged).
                    if ($shouldRestoreEnabledImes) {
                        $origEnImesProp = $imeRec.PSObject.Properties['originalEnabledImes']
                        $origEnImes = $null
                        if ($null -ne $origEnImesProp) { $origEnImes = $origEnImesProp.Value }
                        if ($origEnUnsetB.Present -and $origEnUnsetB.Value) {
                            $enDelCmd = Format-AndroidSettingDeleteCommand -Namespace "secure" -Key "enabled_input_methods"
                            $enDelRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $enDelCmd -TimeoutSec 20 -AllowNonZero
                            if (Test-SettingsMutationSucceeded -Result $enDelRes) {
                                $restoredIme++
                                Write-Host "  [IME RESTORED] Deleted secure/enabled_input_methods (restored unset state)" -ForegroundColor Green
                            } else {
                                $failedImeRollback.Add("delete_enabled_imes")
                                Write-Warning ("  [IME FAIL]     Could not delete enabled_input_methods: {0}" -f $enDelRes.Combined.Trim())
                            }
                        } elseif ((-not $origEnUnsetB.Value) -and ($null -ne $origEnImes)) {
                            if (-not ($origEnImes -is [string])) {
                                $failedImeRollback.Add("invalid_enabled_imes (non-string)")
                                Write-Warning "  [IME REJECTED] originalEnabledImes in rollback manifest must be a string."
                            } elseif ((-not [string]::IsNullOrWhiteSpace($origEnImes)) -and ($origEnImes -ne "null")) {
                                $origEnImesStr = [string]$origEnImes
                                if ($origEnImesStr.Length -gt 512) {
                                    $failedImeRollback.Add("invalid_enabled_imes (exceeds 512 chars)")
                                    Write-Warning "  [IME REJECTED] originalEnabledImes in rollback manifest exceeds 512 characters."
                                } elseif ($origEnImesStr -cnotmatch $imeEnabledListRegex) {
                                    $failedImeRollback.Add("invalid_enabled_imes")
                                    Write-Warning ("  [IME REJECTED] Invalid originalEnabledImes in rollback manifest: '{0}'" -f $origEnImesStr)
                                } else {
                                    $allEnPkgsAllowed = $true
                                    foreach ($enEntry in ($origEnImesStr -split ':')) {
                                        $enComp = ($enEntry -split ';', 2)[0]
                                        $enSlash = $enComp.IndexOf('/')
                                        $enPkg = if ($enSlash -gt 0) { $enComp.Substring(0, $enSlash) } else { "" }
                                        if (-not (& $testAllowedImePkg $enPkg)) {
                                            $allEnPkgsAllowed = $false
                                            $failedImeRollback.Add(("invalid_enabled_imes (unknown package '{0}')" -f $enPkg))
                                            Write-Warning ("  [IME REJECTED] Unknown or unregistered IME package in originalEnabledImes: '{0}'" -f $enPkg)
                                            break
                                        }
                                    }
                                    if ($allEnPkgsAllowed) {
                                        $enPutCmd = Format-AndroidSettingPutCommand -Namespace "secure" -Key "enabled_input_methods" -Value $origEnImesStr
                                        $enPutRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $enPutCmd -TimeoutSec 20 -AllowNonZero
                                        if (Test-SettingsMutationSucceeded -Result $enPutRes) {
                                            $restoredIme++
                                            Write-Host "  [IME RESTORED] secure/enabled_input_methods restored" -ForegroundColor Green
                                        } else {
                                            $failedImeRollback.Add("restore_enabled_imes")
                                            Write-Warning ("  [IME FAIL]     Could not restore enabled_input_methods: {0}" -f $enPutRes.Combined.Trim())
                                        }
                                    }
                                }
                            }
                        }
                    }

                    # Restore default_input_method AFTER enabled_input_methods, retrying ime enable/set up to 3x
                    if ($shouldRestoreDefaultIme) {
                        if ($origImeUnset -or $null -eq $origIme -or (($origIme -is [string]) -and ([string]::IsNullOrWhiteSpace($origIme) -or $origIme -eq "null"))) {
                            $delCmd = Format-AndroidSettingDeleteCommand -Namespace "secure" -Key "default_input_method"
                            $delRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $delCmd -TimeoutSec 20 -AllowNonZero
                            if (Test-SettingsMutationSucceeded -Result $delRes) {
                                $restoredIme++
                                Write-Host "  [IME RESTORED] Deleted secure/default_input_method (restored unset state)" -ForegroundColor Green
                            } else {
                                $failedImeRollback.Add("delete_default_ime")
                                Write-Warning ("  [IME FAIL]     Could not delete default_input_method: {0}" -f $delRes.Combined.Trim())
                            }
                        } elseif (-not ($origIme -is [string])) {
                            $failedImeRollback.Add("invalid_default_ime (non-string)")
                            Write-Warning "  [IME REJECTED] originalDefaultIme in rollback manifest must be a string."
                        } else {
                            $origImeStr = [string]$origIme
                            if ($origImeStr.Length -gt 512) {
                                $failedImeRollback.Add("invalid_default_ime (exceeds 512 chars)")
                                Write-Warning "  [IME REJECTED] originalDefaultIme in rollback manifest exceeds 512 characters."
                            } elseif ($origImeStr -cnotmatch $imeSingleRegex) {
                                $failedImeRollback.Add(("invalid_default_ime ({0})" -f $origImeStr))
                                Write-Warning ("  [IME REJECTED] Invalid originalDefaultIme in rollback manifest: '{0}'" -f $origImeStr)
                            } else {
                                $origImePkg = $origImeStr.Substring(0, $origImeStr.IndexOf('/'))
                                if (-not (& $testAllowedImePkg $origImePkg)) {
                                    $failedImeRollback.Add(("invalid_default_ime (unknown package '{0}')" -f $origImePkg))
                                    Write-Warning ("  [IME REJECTED] Unknown or unregistered IME package in originalDefaultIme: '{0}'" -f $origImePkg)
                                } else {
                                    $quotedOrigIme = Format-PosixSingleQuoted -Value $origImeStr
                                    $imeErrPat = '(?mi)(Error|Unknown id|Exception|cannot be selected|not enabled|Failed|Invalid|Bad|Usage:|SecurityException|Permission Denial)'
                                    $imeSetOk = $false
                                    for ($imeAttempt = 1; $imeAttempt -le 3; $imeAttempt++) {
                                        [void](Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("ime enable {0}" -f $quotedOrigIme) -TimeoutSec 20 -AllowNonZero)
                                        $setOrigRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("ime set {0}" -f $quotedOrigIme) -TimeoutSec 20 -AllowNonZero
                                        if ($setOrigRes.ExitCode -eq 0 -and ($setOrigRes.Combined -notmatch $imeErrPat)) {
                                            $imeSetOk = $true
                                            break
                                        }
                                        if ($imeAttempt -lt 3) {
                                            Start-Sleep -Milliseconds 500
                                        }
                                    }
                                    if ($imeSetOk) {
                                        $restoredIme++
                                        Write-Host ("  [IME RESTORED] default_input_method = {0}" -f $origImeStr) -ForegroundColor Green
                                    } else {
                                        $putCmd = Format-AndroidSettingPutCommand -Namespace "secure" -Key "default_input_method" -Value $origImeStr
                                        $putRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $putCmd -TimeoutSec 20 -AllowNonZero
                                        if (Test-SettingsMutationSucceeded -Result $putRes) {
                                            $restoredIme++
                                            Write-Host ("  [IME RESTORED] default_input_method = {0} (via settings put)" -f $origImeStr) -ForegroundColor Green
                                        } else {
                                            $failedImeRollback.Add("restore_default_ime")
                                            Write-Warning ("  [IME FAIL]     Could not restore default_input_method='{0}': {1}" -f $origImeStr, $putRes.Combined.Trim())
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    # Rollback 3: Background Lockdown (AppOps with COARSE_LOCATION last -> deviceidle whitelist -> standby-bucket)
    $restoredLockdown = 0
    $failedLockdownRollback = New-Object System.Collections.Generic.List[string]
    $allowedBuckets = @("active", "working_set", "frequent", "rare", "never")
    $allowedModes = @("allow", "ignore", "deny", "default")
    $applyLockdownBool = Read-StrictJsonBool -Object $manifest -PropertyName "applyBackgroundLockdown" -DefaultValue $false
    if (-not $applyLockdownBool.Valid) {
        $failedLockdownRollback.Add("applyBackgroundLockdown (non-boolean)")
        Write-Warning "  [LOCKDOWN REJECTED] Field 'applyBackgroundLockdown' in rollback manifest is not a JSON boolean."
    }
    $manifestApplyLockdown = $applyLockdownBool.Valid -and $applyLockdownBool.Value
    $hasLockdown = $applyLockdownBool.Valid -and ($null -ne $manifest.PSObject.Properties['backgroundLockdownChanges']) -and ($null -ne $manifest.backgroundLockdownChanges)
    if ($hasLockdown) {
        foreach ($lrec in @($manifest.backgroundLockdownChanges)) {
            if ($null -eq $lrec -or (-not ($lrec -is [System.Management.Automation.PSCustomObject]))) {
                $failedLockdownRollback.Add("<invalid> (non-object lockdown entry)")
                Write-Warning "  [LOCKDOWN REJECTED] Non-object entry in backgroundLockdownChanges."
                continue
            }
            $pkg = if ($null -ne $lrec.PSObject.Properties['package'] -and ($lrec.package -is [string])) { [string]$lrec.package } else { "" }
            if (($pkg -notmatch '^[A-Za-z0-9_.]+\z') -or $lockdownProtectedSet.Contains($pkg) -or (-not $allowedLockdownPkgSet.Contains($pkg))) {
                $failedLockdownRollback.Add(("{0} (rejected package)" -f $pkg))
                Write-Warning ("  [LOCKDOWN REJECTED] Invalid, protected, or non-allowlisted package in manifest: '{0}'" -f $pkg)
                continue
            }
            $quotedPkg = Format-PosixSingleQuoted -Value $pkg
            $pkgAllowedOps = $allowedLockdownAppOpsByPkg[$pkg]

            # Restore AppOps first (keeping COARSE_LOCATION last so Pie switched ops don't clobber it)
            if ($null -ne $lrec.PSObject.Properties['appOps'] -and $null -ne $lrec.appOps) {
                $nonLocationOps = New-Object System.Collections.Generic.List[object]
                $locationOps = New-Object System.Collections.Generic.List[object]
                foreach ($rawOp in @($lrec.appOps)) {
                    if ($null -eq $rawOp -or (-not ($rawOp -is [System.Management.Automation.PSCustomObject])) -or
                        $null -eq $rawOp.PSObject.Properties['op'] -or (-not ($rawOp.op -is [string])) -or [string]::IsNullOrWhiteSpace([string]$rawOp.op)) {
                        $failedLockdownRollback.Add(("{0}:<missing-op> (malformed appOps entry)" -f $pkg))
                        Write-Warning ("  [LOCKDOWN REJECTED] Malformed or null appOps entry for '{0}'" -f $pkg)
                        continue
                    }
                    if ([string]$rawOp.op -ceq "COARSE_LOCATION") {
                        $locationOps.Add($rawOp)
                    } else {
                        $nonLocationOps.Add($rawOp)
                    }
                }
                $orderedOps = New-Object System.Collections.Generic.List[object]
                foreach ($o in $nonLocationOps) { $orderedOps.Add($o) }
                foreach ($o in $locationOps) { $orderedOps.Add($o) }
                foreach ($opRec in $orderedOps) {
                    $opName = [string]$opRec.op
                    $opAppliedB = Read-StrictJsonBool -Object $opRec -PropertyName "applied" -DefaultValue $false
                    if (-not $opAppliedB.Valid) {
                        $failedLockdownRollback.Add(("{0}:{1} (non-boolean applied)" -f $pkg, $opName))
                        Write-Warning ("  [LOCKDOWN REJECTED] Non-boolean 'applied' on appOp '{0}:{1}'." -f $pkg, $opName)
                        continue
                    }
                    if (($opName -cnotmatch '^[A-Z0-9_]+\z') -or ($null -eq $pkgAllowedOps) -or (-not $pkgAllowedOps.Contains($opName))) {
                        $failedLockdownRollback.Add(("{0}:{1} (disallowed op)" -f $pkg, $opName))
                        Write-Warning ("  [LOCKDOWN REJECTED] Disallowed AppOp '{1}' for package '{0}'" -f $pkg, $opName)
                        continue
                    }
                    $origMode = if ($null -ne $opRec.PSObject.Properties['originalMode'] -and ($opRec.originalMode -is [string])) { $opRec.originalMode.ToLowerInvariant() } else { "" }
                    $opTarget = if ($null -ne $opRec.PSObject.Properties['targetMode'] -and ($opRec.targetMode -is [string])) { $opRec.targetMode.ToLowerInvariant() } else { "" }
                    $shouldRestoreOp = $opAppliedB.Value -or ($isIncompleteStatus -and $manifestApplyLockdown -and ($origMode -ne $opTarget))
                    if (-not $shouldRestoreOp) { continue }
                    if ($origMode -cnotin $allowedModes) {
                        $failedLockdownRollback.Add(("{0}:{1} (invalid mode)" -f $pkg, $opName))
                        continue
                    }
                    $opCmd = "cmd appops set {0} {1} {2}" -f $quotedPkg, (Format-PosixSingleQuoted -Value $opName), (Format-PosixSingleQuoted -Value $origMode)
                    $opRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $opCmd -TimeoutSec 20 -AllowNonZero
                    if (Test-SettingsMutationSucceeded -Result $opRes) {
                        $restoredLockdown++
                        Write-Host ("  [LOCKDOWN RESTORED] {0}: appops {1} = {2}" -f $pkg, $opName, $origMode) -ForegroundColor Green
                    } else {
                        $failedLockdownRollback.Add(("{0}:{1}" -f $pkg, $opName))
                        Write-Warning ("  [LOCKDOWN FAIL]     {0} appops {1}: {2}" -f $pkg, $opName, $opRes.Combined.Trim())
                    }
                }
            }

            # Restore deviceidle whitelist
            $wlRemovedB = Read-StrictJsonBool -Object $lrec -PropertyName "whitelistRemoved" -DefaultValue $false
            $removeFromWlB = Read-StrictJsonBool -Object $lrec -PropertyName "removeFromDeviceIdleWhitelist" -DefaultValue $false
            $origInWlB = Read-StrictJsonBool -Object $lrec -PropertyName "originalInWhitelist" -DefaultValue $false
            if ((-not $wlRemovedB.Valid) -or (-not $removeFromWlB.Valid) -or (-not $origInWlB.Valid)) {
                $failedLockdownRollback.Add(("{0}:deviceidle (non-boolean whitelist field)" -f $pkg))
                Write-Warning ("  [LOCKDOWN REJECTED] Non-boolean whitelist flag on '{0}'." -f $pkg)
            } else {
                $origWlScope = if ($null -ne $lrec.PSObject.Properties['originalWhitelistScope'] -and ($lrec.originalWhitelistScope -is [string])) { [string]$lrec.originalWhitelistScope } else { "" }
                $shouldRestoreWl = $wlRemovedB.Value -or ($isIncompleteStatus -and $manifestApplyLockdown -and $removeFromWlB.Value -and $origInWlB.Value -and ($origWlScope -eq "user"))
                if ($shouldRestoreWl) {
                    if (-not $allowedLockdownWhitelistPkgs.Contains($pkg)) {
                        $failedLockdownRollback.Add(("{0}:deviceidle (whitelist restore disallowed)" -f $pkg))
                        Write-Warning ("  [LOCKDOWN REJECTED] Disallowed deviceidle whitelist restore for '{0}'." -f $pkg)
                    } else {
                        $wlCmd = "dumpsys deviceidle whitelist {0}" -f (Format-PosixSingleQuoted -Value ("+" + $pkg))
                        $wlRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $wlCmd -TimeoutSec 20 -AllowNonZero
                        if (Test-SettingsMutationSucceeded -Result $wlRes) {
                            $restoredLockdown++
                            Write-Host ("  [LOCKDOWN RESTORED] {0}: added back to deviceidle whitelist" -f $pkg) -ForegroundColor Green
                        } else {
                            $failedLockdownRollback.Add(("{0}:deviceidle" -f $pkg))
                            Write-Warning ("  [LOCKDOWN FAIL]     {0} deviceidle whitelist restore: {1}" -f $pkg, $wlRes.Combined.Trim())
                        }
                    }
                }
            }

            # Restore standby bucket
            $bktAppliedB = Read-StrictJsonBool -Object $lrec -PropertyName "standbyBucketApplied" -DefaultValue $false
            if (-not $bktAppliedB.Valid) {
                $failedLockdownRollback.Add(("{0}:standby-bucket (non-boolean standbyBucketApplied)" -f $pkg))
                Write-Warning ("  [LOCKDOWN REJECTED] Non-boolean standbyBucketApplied on '{0}'." -f $pkg)
            } else {
                $origBkt = if ($null -ne $lrec.PSObject.Properties['originalStandbyBucket'] -and ($lrec.originalStandbyBucket -is [string])) { $lrec.originalStandbyBucket.ToLowerInvariant() } else { "" }
                $tgtBkt = if ($null -ne $lrec.PSObject.Properties['targetStandbyBucket'] -and ($lrec.targetStandbyBucket -is [string])) { $lrec.targetStandbyBucket.ToLowerInvariant() } else { "" }
                $shouldRestoreBkt = $bktAppliedB.Value -or ($isIncompleteStatus -and $manifestApplyLockdown -and (-not [string]::IsNullOrEmpty($origBkt)) -and ($origBkt -ne $tgtBkt))
                if ($shouldRestoreBkt) {
                    if ($origBkt -cnotin $allowedBuckets) {
                        $failedLockdownRollback.Add(("{0}:standby-bucket (invalid bucket '{1}')" -f $pkg, $origBkt))
                    } else {
                        $bktCmd = "am set-standby-bucket {0} {1}" -f $quotedPkg, (Format-PosixSingleQuoted -Value $origBkt)
                        $bktRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $bktCmd -TimeoutSec 20 -AllowNonZero
                        if (Test-SettingsMutationSucceeded -Result $bktRes) {
                            $restoredLockdown++
                            Write-Host ("  [LOCKDOWN RESTORED] {0}: standby-bucket = {1}" -f $pkg, $origBkt) -ForegroundColor Green
                        } else {
                            $failedLockdownRollback.Add(("{0}:standby-bucket" -f $pkg))
                            Write-Warning ("  [LOCKDOWN FAIL]     {0} standby-bucket restore: {1}" -f $pkg, $bktRes.Combined.Trim())
                        }
                    }
                }
            }
        }
    }

    # Rollback 2: Settings modified by ApplySafe (strict SafeSettingsSpec allowlist + POSIX-quoted keys!)
    $restoredSettings = 0
    $failedSettings = New-Object System.Collections.Generic.List[string]
    $allowedNamespaces = @("system", "global", "secure")
    $applySettingsBool = Read-StrictJsonBool -Object $manifest -PropertyName "applySafeSettings" -DefaultValue $false
    if (-not $applySettingsBool.Valid) {
        $failedSettings.Add("applySafeSettings (non-boolean)")
        Write-Warning "  [SETTING REJECTED] Field 'applySafeSettings' in rollback manifest is not a JSON boolean."
    }
    $manifestApplySafeSettings = $applySettingsBool.Valid -and $applySettingsBool.Value
    $hasSettingsChanges = $applySettingsBool.Valid -and ($null -ne $manifest.PSObject.Properties['settingsChanges']) -and ($null -ne $manifest.settingsChanges)
    if ($hasSettingsChanges) {
        foreach ($rec in @($manifest.settingsChanges)) {
            if ($null -eq $rec -or (-not ($rec -is [System.Management.Automation.PSCustomObject]))) {
                $failedSettings.Add("<invalid> (non-object setting entry)")
                Write-Warning "  [SETTING REJECTED] Non-object entry in settingsChanges."
                continue
            }
            $nsVal = if ($null -ne $rec.PSObject.Properties['namespace'] -and ($rec.namespace -is [string])) { [string]$rec.namespace } else { "" }
            $keyVal = if ($null -ne $rec.PSObject.Properties['key'] -and ($rec.key -is [string])) { [string]$rec.key } else { "" }
            $pairKey = "{0}/{1}" -f $nsVal, $keyVal
            if (($nsVal -cnotin $allowedNamespaces) -or ($keyVal -notmatch '^[A-Za-z0-9_][A-Za-z0-9_.-]*\z') -or
                $forbiddenSettingSet.Contains($keyVal) -or (-not $rollbackAllowedSettingPairs.Contains($pairKey))) {
                $failedSettings.Add(("{0} (rejected setting)" -f $pairKey))
                Write-Warning ("  [SETTING REJECTED] Invalid or disallowed setting in rollback manifest: '{0}'" -f $pairKey)
                continue
            }

            $origWasUnsetB = Read-StrictJsonBool -Object $rec -PropertyName "originalWasUnset" -DefaultValue $false
            $recAlreadyB = Read-StrictJsonBool -Object $rec -PropertyName "alreadyMatched" -DefaultValue $false
            $recAppliedB = Read-StrictJsonBool -Object $rec -PropertyName "applied" -DefaultValue $false
            if ((-not $origWasUnsetB.Valid) -or (-not $recAlreadyB.Valid) -or (-not $recAppliedB.Valid)) {
                $failedSettings.Add(("{0} (non-boolean field)" -f $pairKey))
                Write-Warning ("  [SETTING REJECTED] Non-boolean flag on setting '{0}'." -f $pairKey)
                continue
            }

            $origWasUnset = $origWasUnsetB.Value
            $origValProp = $rec.PSObject.Properties['originalValue']
            $origVal = $null
            if ($null -ne $origValProp) { $origVal = $origValProp.Value }
            if ($null -ne $origVal) {
                $isScalarOrig = ($origVal -is [string]) -or ($origVal -is [bool]) -or
                    ($origVal -is [int]) -or ($origVal -is [long]) -or ($origVal -is [double]) -or ($origVal -is [decimal])
                if (-not $isScalarOrig) {
                    $failedSettings.Add(("{0} (non-scalar originalValue)" -f $pairKey))
                    Write-Warning ("  [SETTING REJECTED] Non-scalar originalValue for '{0}'." -f $pairKey)
                    continue
                }
            }

            $targetVal = if ($null -ne $rec.PSObject.Properties['targetValue'] -and ($rec.targetValue -is [string])) { [string]$rec.targetValue } else { "" }
            $recAlreadyMatched = $recAlreadyB.Value
            if (-not $recAlreadyMatched) {
                $recAlreadyMatched = Test-SettingMatchesTarget -OriginalValue $origVal -OriginalWasUnset $origWasUnset -TargetValue $targetVal
            }

            $shouldRestore = $recAppliedB.Value -or ($isIncompleteStatus -and $manifestApplySafeSettings -and (-not $recAlreadyMatched))
            if (-not $shouldRestore) { continue }

            if ($origWasUnset -or $null -eq $origVal -or (($origVal -is [string]) -and ($origVal -eq "null"))) {
                $cmd = Format-AndroidSettingDeleteCommand -Namespace $nsVal -Key $keyVal
                $res = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $cmd -TimeoutSec 20 -AllowNonZero
                if (Test-SettingsMutationSucceeded -Result $res) {
                    $restoredSettings++
                    Write-Host ("  [SETTING DELETED]  {0}/{1} (restored unset state)" -f $nsVal, $keyVal) -ForegroundColor Green
                } else {
                    $failedSettings.Add(("{0}/{1}" -f $nsVal, $keyVal))
                    Write-Warning ("  [SETTING FAIL]     {0}/{1} (exit={2}): {3}" -f $nsVal, $keyVal, $res.ExitCode, $res.Combined.Trim())
                }
            } else {
                $origValStr = if ($origVal -is [bool]) {
                    if ($origVal) { "true" } else { "false" }
                } elseif ($origVal -is [string]) {
                    $origVal
                } else {
                    [System.Convert]::ToString($origVal, [System.Globalization.CultureInfo]::InvariantCulture)
                }
                if (-not (Test-SafeRollbackSettingValue -Namespace $nsVal -Key $keyVal -Value $origValStr)) {
                    $failedSettings.Add(("{0} (disallowed originalValue '{1}')" -f $pairKey, $origValStr))
                    Write-Warning ("  [SETTING REJECTED] Disallowed originalValue '{1}' for '{0}'" -f $pairKey, $origValStr)
                    continue
                }
                $cmd = Format-AndroidSettingPutCommand -Namespace $nsVal -Key $keyVal -Value $origValStr
                $res = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command $cmd -TimeoutSec 20 -AllowNonZero
                if (Test-SettingsMutationSucceeded -Result $res) {
                    $restoredSettings++
                    Write-Host ("  [SETTING RESTORED] {0}/{1} = '{2}'" -f $nsVal, $keyVal, $origValStr) -ForegroundColor Green
                } else {
                    $failedSettings.Add(("{0}/{1}" -f $nsVal, $keyVal))
                    Write-Warning ("  [SETTING FAIL]     {0}/{1} (exit={2}): {3}" -f $nsVal, $keyVal, $res.ExitCode, $res.Combined.Trim())
                }
            }
        }
    }

    # Rollback 1: Category A packages + live verify
    $baselineStubSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($s in $BaselinePreDisabledStubs) { [void]$baselineStubSet.Add($s) }

    $reEnabledCount = 0
    $reEnabledPkgs = New-Object System.Collections.Generic.List[string]
    $failedEnables = New-Object System.Collections.Generic.List[string]
    foreach ($pkg in $packagesToEnable) {
        if ([string]::IsNullOrWhiteSpace($pkg)) { continue }
        if ($baselineStubSet.Contains($pkg)) {
            $failedEnables.Add(("{0} (rejected baseline stub)" -f $pkg))
            Write-Warning ("  [SKIP BASELINE STUB] Refusing to touch pre-disabled baseline stub: {0}" -f $pkg)
            continue
        }
        if (-not $allowSet.Contains($pkg)) {
            $failedEnables.Add(("{0} (rejected non-allowlist)" -f $pkg))
            Write-Warning ("  [SKIP NON-ALLOWLIST] Manifest entry '{0}' is outside Category A allowlist; skipping." -f $pkg)
            continue
        }
        $enRes = Invoke-AdbShell -AdbPath $adb -Serial $deviceSerial -Command ("pm enable --user 0 {0}" -f (Format-PosixSingleQuoted -Value $pkg)) -TimeoutSec 30 -AllowNonZero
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
        $enabledAfter = @(Get-DevicePackageList -AdbPath $adb -Serial $deviceSerial -Filter "enabled")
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

    $rollbackHasErrors = ($failedEnables.Count -gt 0) -or ($stillNotEnabled.Count -gt 0) -or ($failedSettings.Count -gt 0) -or ($failedLockdownRollback.Count -gt 0) -or ($failedImeRollback.Count -gt 0) -or ($failedDexoptReset.Count -gt 0)
    if ($rollbackHasErrors) {
        Write-Host ""
        Write-Host "================================================================" -ForegroundColor Red
        Write-Host ("  ROLLBACK FINISHED WITH ERRORS: {0} pkgs, {1} settings, {2} lockdown, {3} ime, {4} dexopt reset." -f `
            $reEnabledCount, $restoredSettings, $restoredLockdown, $restoredIme, $resetDexoptCount) -ForegroundColor Red
        if ($failedEnables.Count -gt 0) {
            Write-Host ("  Failed pm enable ({0})          : {1}" -f $failedEnables.Count, ($failedEnables -join ", ")) -ForegroundColor Red
        }
        if ($stillNotEnabled.Count -gt 0) {
            Write-Host ("  Live verify missing ({0})       : {1}" -f $stillNotEnabled.Count, ($stillNotEnabled -join ", ")) -ForegroundColor Red
        }
        if ($failedSettings.Count -gt 0) {
            Write-Host ("  Failed/rejected settings ({0})  : {1}" -f $failedSettings.Count, ($failedSettings -join ", ")) -ForegroundColor Red
        }
        if ($failedLockdownRollback.Count -gt 0) {
            Write-Host ("  Failed lockdown restores ({0})  : {1}" -f $failedLockdownRollback.Count, ($failedLockdownRollback -join ", ")) -ForegroundColor Red
        }
        if ($failedImeRollback.Count -gt 0) {
            Write-Host ("  Failed IME restores ({0})       : {1}" -f $failedImeRollback.Count, ($failedImeRollback -join ", ")) -ForegroundColor Red
        }
        if ($failedDexoptReset.Count -gt 0) {
            Write-Host ("  Failed dexopt resets ({0})      : {1}" -f $failedDexoptReset.Count, ($failedDexoptReset -join ", ")) -ForegroundColor Red
        }
        Write-Host "================================================================" -ForegroundColor Red
        exit 1
    }

    Write-Host ""
    Write-Host "================================================================" -ForegroundColor Green
    Write-Host ("  ROLLBACK COMPLETE: {0} pkgs, {1} settings, {2} lockdown, {3} ime, {4} dexopt reset." -f `
        $reEnabledCount, $restoredSettings, $restoredLockdown, $restoredIme, $resetDexoptCount) -ForegroundColor Green
    Write-Host "  (4 pre-disabled baseline stubs were never touched.)" -ForegroundColor Green
    Write-Host "================================================================" -ForegroundColor Green
    exit 0
}
