<#
.SYNOPSIS
    YT5760B reversible debloat policy manifests, startup safety invariants, and pure
    parsing/validation helpers shared by 03-debloat.ps1 and debloat-rollback.ps1.
#>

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

foreach ($stubPkg in $BaselinePreDisabledStubs) {
    if ($allowSet.Contains($stubPkg)) {
        throw "SAFETY VIOLATION: pre-disabled baseline stub '$stubPkg' must NEVER appear in SafeAllowlistPackages."
    }
}
if ([string]::IsNullOrWhiteSpace($AospImePackage) -or [string]::IsNullOrWhiteSpace($AospImeId) -or [string]::IsNullOrWhiteSpace($GboardPackage)) {
    throw "SAFETY VIOLATION: IME switch catalog constants must be non-empty."
}
if ($allowSet.Contains($AospImePackage) -or (-not $denySet.Contains($AospImePackage))) {
    throw "SAFETY VIOLATION: AOSP IME package '$AospImePackage' must remain protected by DenyGuardPackages."
}
foreach ($optPkg in $OptimizeDailyAppsPackages) {
    if ($allowSet.Contains($optPkg)) {
        throw "SAFETY VIOLATION: daily ART optimization package '$optPkg' must NEVER appear in SafeAllowlistPackages."
    }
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

function Get-DebloatRollbackManifestCandidate {
    param(
        [Parameter(Mandatory = $true)][string]$BackupsRoot,
        [string]$FileNamePattern = '^debloat-rollback-\d{8}-\d{6}(?:_\d{2,})?\.json\z'
    )
    if (-not (Test-Path -LiteralPath $BackupsRoot -PathType Container)) {
        return @()
    }
    $items = @(Get-ChildItem -LiteralPath $BackupsRoot -Filter "debloat-rollback-*.json" -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -cmatch $FileNamePattern } |
        Sort-Object -Property @{
            Expression = {
                if ($_.Name -cmatch '^debloat-rollback-(\d{8}-\d{6})(?:_(\d+))?\.json\z') {
                    $suf = if ($Matches[2]) { $Matches[2].PadLeft(10, '0') } else { '0000000000' }
                    "{0}_{1}" -f $Matches[1], $suf
                } else { $_.Name }
            }
            Descending = $true
        })
    return $items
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
