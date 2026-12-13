<#
.SYNOPSIS
    YT5760B reversible debloat policy manifests, immutable read-only catalog accessors
    (ARCH-017), startup safety invariants, and pure parsing/validation helpers shared
    by 03-debloat.ps1 and debloat-rollback.ps1.
#>

if (-not ('DriveDeck.ReadOnlyStringSet' -as [type])) {
    $setTypeCode = @'
using System;
using System.Collections;
using System.Collections.Generic;

namespace DriveDeck
{
    public sealed class ReadOnlyStringSet : IReadOnlyCollection<string>
    {
        private readonly HashSet<string> _inner;

        public ReadOnlyStringSet(IEnumerable<string> items, StringComparer comparer)
        {
            _inner = new HashSet<string>(items, comparer);
        }

        public int Count { get { return _inner.Count; } }

        public bool Contains(string item)
        {
            return item != null && _inner.Contains(item);
        }

        public IEnumerator<string> GetEnumerator()
        {
            return _inner.GetEnumerator();
        }

        IEnumerator IEnumerable.GetEnumerator()
        {
            return _inner.GetEnumerator();
        }
    }
}
'@
    Add-Type -TypeDefinition $setTypeCode -Language CSharp -ErrorAction Stop
}

# ==============================================================================
# AUTHORITATIVE IMMUTABLE POLICY DEFINITIONS & STARTUP SAFETY INVARIANTS
# ==============================================================================
$rawSafeAllowlistPackages = [string[]]@(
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

$rawDenyGuardPackages = [string[]]@(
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
    # 7 explicit project & safety boundaries
    "ru.kinopoisk",
    "com.baony.avm360",
    "com.pve.xy360view",
    "com.xy.brakecheck",
    "com.android.dialer",
    "com.android.messaging",
    "tools.hulauncher"
)

$rawBaselineStubs = [string[]]@(
    "com.google.android.apps.maps",
    "com.google.android.apps.work.oobconfig",
    "com.google.android.ims",
    "com.google.android.webview"
)

$rawForbiddenSettingKeys = [string[]]@(
    "cached_apps_freezer",
    "device_config",
    "assisted_gps_enabled",
    "xy_ext_bootstart1",
    "xyauto_copycanbus_resume",
    "animator_duration_scale"
)

$rawSafeSettingsSpec = [object[]]@(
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

$rawLockdownProtectedPackages = [string[]]@(
    "ru.yandex.yandexmaps",
    "ru.yandex.music",
    "com.zjinnova.zlink",
    "tools.hulauncher"
)

$rawBackgroundLockdownSpec = [object[]]@(
    [PSCustomObject]@{
        Package                       = "ru.vk.store"
        RemoveFromDeviceIdleWhitelist = $true
        StandbyBucket                 = "rare"
        AppOps                        = [object[]]@(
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
        AppOps                        = [object[]]@(
            [PSCustomObject]@{ Op = "RUN_ANY_IN_BACKGROUND"; Mode = "ignore" }
        )
        Description                   = "Prevent idle Kinopoisk passport/AppMetrica spawn (~35.6 MiB); foreground playback intact"
    },
    [PSCustomObject]@{
        Package                       = "com.vk.vkvideo"
        RemoveFromDeviceIdleWhitelist = $false
        StandbyBucket                 = "rare"
        AppOps                        = [object[]]@(
            [PSCustomObject]@{ Op = "RUN_ANY_IN_BACKGROUND"; Mode = "ignore" }
        )
        Description                   = "Prevent idle VK Video background processes; foreground playback intact"
    },
    [PSCustomObject]@{
        Package                       = "com.ovz.carscanner.rustore"
        RemoveFromDeviceIdleWhitelist = $false
        StandbyBucket                 = "rare"
        AppOps                        = [object[]]@()
        Description                   = "Standby-bucket rare only (AppOps untouched so active OBD BLE never breaks)"
    }
)

$rawAospImePackage = "com.android.inputmethod.latin"
$rawAospImeId = "com.android.inputmethod.latin/.LatinIME"
$rawGboardPackage = "com.google.android.inputmethod.latin"

$rawOptimizeDailyAppsPackages = [string[]]@(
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

# Startup invariants verified strictly before constructing read-only catalog state
$tmpAllowCheck = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
foreach ($p in $rawSafeAllowlistPackages) {
    if (-not $tmpAllowCheck.Add($p)) { throw "SAFETY VIOLATION: duplicate package in SafeAllowlistPackages: $p" }
}
$tmpDenyCheck = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
foreach ($p in $rawDenyGuardPackages) {
    if (-not $tmpDenyCheck.Add($p)) { throw "SAFETY VIOLATION: duplicate package in DenyGuardPackages: $p" }
}
if ($tmpAllowCheck.Count -ne 24) { throw "SAFETY VIOLATION: SafeAllowlistPackages must contain exactly 24 Category A packages (found $($tmpAllowCheck.Count))." }
if ($tmpDenyCheck.Count -ne 89) { throw "SAFETY VIOLATION: DenyGuardPackages must contain exactly 89 packages (82 Cat C + 7 explicit guards; found $($tmpDenyCheck.Count))." }
$tmpOverlap = New-Object System.Collections.Generic.List[string]
foreach ($p in $tmpAllowCheck) {
    if ($tmpDenyCheck.Contains($p)) { $tmpOverlap.Add($p) }
}
if ($tmpOverlap.Count -gt 0) { throw ("SAFETY VIOLATION: allowlist intersects deny-guard: {0}" -f ($tmpOverlap -join ", ")) }
if ($tmpAllowCheck.Contains("tools.hulauncher")) { throw "SAFETY VIOLATION: tools.hulauncher must NEVER appear in SafeAllowlistPackages." }

$tmpForbSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
foreach ($fk in $rawForbiddenSettingKeys) { [void]$tmpForbSet.Add($fk) }
$tmpSeenSpecs = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
$tmpRollbackPairs = New-Object System.Collections.Generic.List[string]
foreach ($spec in $rawSafeSettingsSpec) {
    if ($tmpForbSet.Contains($spec.Key)) { throw ("SAFETY VIOLATION: forbidden/non-Pie setting key in SafeSettingsSpec: {0}/{1}" -f $spec.Namespace, $spec.Key) }
    $pairKey = "{0}/{1}" -f $spec.Namespace, $spec.Key
    if (-not $tmpSeenSpecs.Add($pairKey)) { throw ("SAFETY VIOLATION: duplicate setting in SafeSettingsSpec: {0}" -f $pairKey) }
    $tmpRollbackPairs.Add($pairKey)
}
# Legacy v1/v2 manifests recorded before removing permanent verifier_verify_adb_installs=0 may still roll back safely.
$tmpRollbackPairs.Add("global/verifier_verify_adb_installs")

$tmpLockProt = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
foreach ($p in $rawLockdownProtectedPackages) { [void]$tmpLockProt.Add($p) }
$tmpLockPkgs = New-Object System.Collections.Generic.List[string]
$tmpLockWlPkgs = New-Object System.Collections.Generic.List[string]
$tmpLockOpsByPkg = @{}
$tmpLockSpecByPkg = @{}
$maxAppOpsPerPkg = 0
foreach ($lspec in $rawBackgroundLockdownSpec) {
    if ($tmpLockProt.Contains($lspec.Package)) { throw ("SAFETY VIOLATION: protected app '{0}' must NEVER appear in BackgroundLockdownSpec." -f $lspec.Package) }
    $tmpLockPkgs.Add($lspec.Package)
    if ($lspec.RemoveFromDeviceIdleWhitelist) { $tmpLockWlPkgs.Add($lspec.Package) }
    $opNames = New-Object System.Collections.Generic.List[string]
    foreach ($opEntry in @($lspec.AppOps)) { $opNames.Add([string]$opEntry.Op) }
    if ($opNames.Count -gt $maxAppOpsPerPkg) { $maxAppOpsPerPkg = $opNames.Count }
    $tmpLockOpsByPkg[$lspec.Package] = New-Object DriveDeck.ReadOnlyStringSet($opNames, [System.StringComparer]::Ordinal)
    $tmpLockSpecByPkg[$lspec.Package] = $lspec
}

foreach ($stubPkg in $rawBaselineStubs) {
    if ($tmpAllowCheck.Contains($stubPkg)) { throw "SAFETY VIOLATION: pre-disabled baseline stub '$stubPkg' must NEVER appear in SafeAllowlistPackages." }
}
if ([string]::IsNullOrWhiteSpace($rawAospImePackage) -or [string]::IsNullOrWhiteSpace($rawAospImeId) -or [string]::IsNullOrWhiteSpace($rawGboardPackage)) {
    throw "SAFETY VIOLATION: IME switch catalog constants must be non-empty."
}
if ($tmpAllowCheck.Contains($rawAospImePackage) -or (-not $tmpDenyCheck.Contains($rawAospImePackage))) {
    throw "SAFETY VIOLATION: AOSP IME package '$rawAospImePackage' must remain protected by DenyGuardPackages."
}
foreach ($optPkg in $rawOptimizeDailyAppsPackages) {
    if ($tmpAllowCheck.Contains($optPkg)) { throw "SAFETY VIOLATION: daily ART optimization package '$optPkg' must NEVER appear in SafeAllowlistPackages." }
}

# Build immutable read-only collections and internal catalog state (ARCH-017)
$roAllowlist = [System.Array]::AsReadOnly($rawSafeAllowlistPackages)
$roDenyGuard = [System.Array]::AsReadOnly($rawDenyGuardPackages)
$roBaselineStubs = [System.Array]::AsReadOnly($rawBaselineStubs)
$roForbiddenKeys = [System.Array]::AsReadOnly($rawForbiddenSettingKeys)
$roSafeSettingsSpec = [System.Array]::AsReadOnly($rawSafeSettingsSpec)
$roLockdownProtected = [System.Array]::AsReadOnly($rawLockdownProtectedPackages)
$roBackgroundLockdownSpec = [System.Array]::AsReadOnly($rawBackgroundLockdownSpec)
$roOptimizeDaily = [System.Array]::AsReadOnly($rawOptimizeDailyAppsPackages)

$roAllowSet = New-Object DriveDeck.ReadOnlyStringSet($rawSafeAllowlistPackages, [System.StringComparer]::Ordinal)
$roDenySet = New-Object DriveDeck.ReadOnlyStringSet($rawDenyGuardPackages, [System.StringComparer]::OrdinalIgnoreCase)
$roBaselineStubSet = New-Object DriveDeck.ReadOnlyStringSet($rawBaselineStubs, [System.StringComparer]::Ordinal)
$roForbiddenSettingSet = New-Object DriveDeck.ReadOnlyStringSet($rawForbiddenSettingKeys, [System.StringComparer]::OrdinalIgnoreCase)
$roRollbackSettingPairs = New-Object DriveDeck.ReadOnlyStringSet($tmpRollbackPairs, [System.StringComparer]::Ordinal)
$roLockdownProtectedSet = New-Object DriveDeck.ReadOnlyStringSet($rawLockdownProtectedPackages, [System.StringComparer]::OrdinalIgnoreCase)
$roLockdownPkgSet = New-Object DriveDeck.ReadOnlyStringSet($tmpLockPkgs, [System.StringComparer]::Ordinal)
$roLockdownWlSet = New-Object DriveDeck.ReadOnlyStringSet($tmpLockWlPkgs, [System.StringComparer]::Ordinal)
$roOptimizeDailySet = New-Object DriveDeck.ReadOnlyStringSet($rawOptimizeDailyAppsPackages, [System.StringComparer]::Ordinal)

$catalogStateObj = [PSCustomObject]@{
    AllowlistPackages           = $roAllowlist
    DenyGuardPackages           = $roDenyGuard
    BaselinePreDisabledStubs    = $roBaselineStubs
    ForbiddenSettingKeys        = $roForbiddenKeys
    SafeSettingsSpec            = $roSafeSettingsSpec
    LockdownProtectedPackages   = $roLockdownProtected
    BackgroundLockdownSpec      = $roBackgroundLockdownSpec
    OptimizeDailyAppsPackages   = $roOptimizeDaily
    AllowSet                    = $roAllowSet
    DenySet                     = $roDenySet
    BaselineStubSet             = $roBaselineStubSet
    ForbiddenSettingSet         = $roForbiddenSettingSet
    RollbackAllowedSettingPairs = $roRollbackSettingPairs
    LockdownProtectedSet        = $roLockdownProtectedSet
    LockdownPkgSet              = $roLockdownPkgSet
    LockdownWhitelistSet        = $roLockdownWlSet
    LockdownAppOpsByPkg         = $tmpLockOpsByPkg
    LockdownSpecByPkg           = $tmpLockSpecByPkg
    OptimizeDailySet            = $roOptimizeDailySet
    AospImePackage              = $rawAospImePackage
    AospImeId                   = $rawAospImeId
    GboardPackage               = $rawGboardPackage
    Limits                      = [PSCustomObject]@{
        MaxAllowlistPackages        = $roAllowlist.Count
        MaxSafeSettings             = $roSafeSettingsSpec.Count
        MaxRollbackSettings         = $roRollbackSettingPairs.Count
        MaxLockdownPackages         = $roBackgroundLockdownSpec.Count
        MaxLockdownAppOpsPerPackage = $maxAppOpsPerPkg
        MaxOptimizeDailyApps        = $roOptimizeDaily.Count
    }
}
Set-Variable -Name DebloatCatalogState -Scope Script -Value $catalogStateObj -Option ReadOnly -Force -WhatIf:$false

# Backward-compatible ReadOnly views for existing callers/tests (cannot be reassigned or mutated)
Set-Variable -Name SafeAllowlistPackages -Value $roAllowlist -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name DenyGuardPackages -Value $roDenyGuard -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name BaselinePreDisabledStubs -Value $roBaselineStubs -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name ForbiddenSettingKeys -Value $roForbiddenKeys -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name SafeSettingsSpec -Value $roSafeSettingsSpec -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name BackgroundLockdownProtectedPackages -Value $roLockdownProtected -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name BackgroundLockdownSpec -Value $roBackgroundLockdownSpec -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name AospImePackage -Value $rawAospImePackage -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name AospImeId -Value $rawAospImeId -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name GboardPackage -Value $rawGboardPackage -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name OptimizeDailyAppsPackages -Value $roOptimizeDaily -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name allowSet -Value $roAllowSet -Option ReadOnly -Force -WhatIf:$false
Set-Variable -Name denySet -Value $roDenySet -Option ReadOnly -Force -WhatIf:$false

# ==============================================================================
# READ-ONLY CATALOG ACCESSORS & PREDICATES (ARCH-017)
# ==============================================================================
function Get-DebloatAllowlistPackageSet { return $script:DebloatCatalogState.AllowlistPackages }
function Get-DebloatDenyGuardPackageSet { return $script:DebloatCatalogState.DenyGuardPackages }
function Get-DebloatBaselinePreDisabledStubSet { return $script:DebloatCatalogState.BaselinePreDisabledStubs }
function Get-DebloatSafeSettingsSpec { return $script:DebloatCatalogState.SafeSettingsSpec }
function Get-DebloatBackgroundLockdownSpec { return $script:DebloatCatalogState.BackgroundLockdownSpec }
function Get-DebloatOptimizeDailyAppPackageList { return $script:DebloatCatalogState.OptimizeDailyAppsPackages }
function Get-DebloatCatalogLimitMap { return $script:DebloatCatalogState.Limits }
function Get-DebloatImeCatalogConfig {
    return [PSCustomObject]@{
        AospImePackage = $script:DebloatCatalogState.AospImePackage
        AospImeId      = $script:DebloatCatalogState.AospImeId
        GboardPackage  = $script:DebloatCatalogState.GboardPackage
    }
}
function Get-DebloatBackgroundLockdownSpecForPackage {
    param([Parameter(Mandatory = $true)][string]$PackageName)
    if ($script:DebloatCatalogState.LockdownSpecByPkg.ContainsKey($PackageName)) {
        return $script:DebloatCatalogState.LockdownSpecByPkg[$PackageName]
    }
    return $null
}
function Test-DebloatPackageAllowlisted {
    param([AllowEmptyString()][AllowNull()][string]$PackageName)
    return $script:DebloatCatalogState.AllowSet.Contains($PackageName)
}
function Test-DebloatPackageDenyGuarded {
    param([AllowEmptyString()][AllowNull()][string]$PackageName)
    return $script:DebloatCatalogState.DenySet.Contains($PackageName)
}
function Test-DebloatBaselinePreDisabledStub {
    param([AllowEmptyString()][AllowNull()][string]$PackageName)
    return $script:DebloatCatalogState.BaselineStubSet.Contains($PackageName)
}
function Test-DebloatSettingForbidden {
    param([AllowEmptyString()][AllowNull()][string]$Key)
    return $script:DebloatCatalogState.ForbiddenSettingSet.Contains($Key)
}
function Test-DebloatSettingAllowedForRollback {
    param(
        [AllowEmptyString()][AllowNull()][string]$Namespace,
        [AllowEmptyString()][AllowNull()][string]$Key
    )
    if ([string]::IsNullOrEmpty($Namespace) -or [string]::IsNullOrEmpty($Key)) { return $false }
    if (@("system", "global", "secure") -cnotcontains $Namespace) { return $false }
    if ($script:DebloatCatalogState.ForbiddenSettingSet.Contains($Key)) { return $false }
    $pair = "{0}/{1}" -f $Namespace, $Key
    return $script:DebloatCatalogState.RollbackAllowedSettingPairs.Contains($pair)
}
function Test-DebloatLockdownPackageProtected {
    param([AllowEmptyString()][AllowNull()][string]$PackageName)
    return $script:DebloatCatalogState.LockdownProtectedSet.Contains($PackageName)
}
function Test-DebloatLockdownPackageAllowed {
    param([AllowEmptyString()][AllowNull()][string]$PackageName)
    return $script:DebloatCatalogState.LockdownPkgSet.Contains($PackageName)
}
function Test-DebloatLockdownWhitelistRestoreAllowed {
    param([AllowEmptyString()][AllowNull()][string]$PackageName)
    return $script:DebloatCatalogState.LockdownWhitelistSet.Contains($PackageName)
}
function Test-DebloatLockdownAppOpAllowed {
    param(
        [AllowEmptyString()][AllowNull()][string]$PackageName,
        [AllowEmptyString()][AllowNull()][string]$OpName
    )
    if ([string]::IsNullOrEmpty($PackageName) -or [string]::IsNullOrEmpty($OpName)) { return $false }
    if (-not $script:DebloatCatalogState.LockdownAppOpsByPkg.ContainsKey($PackageName)) { return $false }
    return $script:DebloatCatalogState.LockdownAppOpsByPkg[$PackageName].Contains($OpName)
}
function Test-DebloatDailyOptimizePackageAllowed {
    param([AllowEmptyString()][AllowNull()][string]$PackageName)
    return $script:DebloatCatalogState.OptimizeDailySet.Contains($PackageName)
}

function Get-TimestampedNumericSortKey {
    param(
        [Parameter(Mandatory = $true)][string]$TimestampPart,
        [AllowEmptyString()][AllowNull()][string]$SuffixDigits = ""
    )
    $cleanDigits = if ([string]::IsNullOrEmpty($SuffixDigits)) { "" } else { $SuffixDigits.TrimStart('0') }
    return [PSCustomObject]@{
        Timestamp    = $TimestampPart
        SuffixLen    = $cleanDigits.Length
        SuffixDigits = $cleanDigits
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
        [AllowNull()][object]$AllowSet = $null,
        [AllowNull()][object]$DenySet = $null
    )
    $effAllow = $script:DebloatCatalogState.AllowSet
    if ($null -ne $AllowSet) { $effAllow = $AllowSet }
    $effDeny = $script:DebloatCatalogState.DenySet
    if ($null -ne $DenySet) { $effDeny = $DenySet }
    if ($PackageName -ieq "tools.hulauncher") {
        throw "DENY-GUARD BLOCK: refusing to disable active launcher 'tools.hulauncher'."
    }
    if ($effDeny.Contains($PackageName)) {
        throw "DENY-GUARD BLOCK: package '$PackageName' is protected by hardcoded Deny-Guard."
    }
    if (-not $effAllow.Contains($PackageName)) {
        throw "ALLOWLIST BLOCK: package '$PackageName' is NOT in the 24-package Category A allowlist."
    }
}

function Confirm-PackageSafeForBackgroundLockdown {
    param(
        [Parameter(Mandatory = $true)][string]$PackageName
    )
    if (Test-DebloatLockdownPackageProtected -PackageName $PackageName) {
        throw ("LOCKDOWN GUARD BLOCK: refusing to restrict background execution on protected package '{0}'." -f $PackageName)
    }
    if (-not (Test-DebloatLockdownPackageAllowed -PackageName $PackageName)) {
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
    if (@("system", "global", "secure") -cnotcontains $Namespace) {
        throw ("Format-AndroidSettingPutCommand: invalid namespace '{0}'." -f $Namespace)
    }
    if ([string]::IsNullOrWhiteSpace($Key) -or $Key.TrimStart().StartsWith("-") -or ($Key -match '[\x00-\x1F\x7F]')) {
        throw ("Format-AndroidSettingPutCommand: invalid setting key '{0}'." -f $Key)
    }
    if ($null -ne $Value -and ($Value -match '[\x00-\x1F\x7F]')) {
        throw "Format-AndroidSettingPutCommand: setting value contains control characters."
    }
    $quotedKey = Format-PosixSingleQuoted -Value $Key
    $quotedVal = Format-PosixSingleQuoted -Value $Value
    return ("settings put {0} {1} {2}" -f $Namespace, $quotedKey, $quotedVal)
}

function Format-AndroidSettingDeleteCommand {
    param(
        [Parameter(Mandatory = $true)][ValidateSet("system", "global", "secure")][string]$Namespace,
        [Parameter(Mandatory = $true)][string]$Key
    )
    if (@("system", "global", "secure") -cnotcontains $Namespace) {
        throw ("Format-AndroidSettingDeleteCommand: invalid namespace '{0}'." -f $Namespace)
    }
    if ([string]::IsNullOrWhiteSpace($Key) -or $Key.TrimStart().StartsWith("-") -or ($Key -match '[\x00-\x1F\x7F]')) {
        throw ("Format-AndroidSettingDeleteCommand: invalid setting key '{0}'." -f $Key)
    }
    $quotedKey = Format-PosixSingleQuoted -Value $Key
    return ("settings delete {0} {1}" -f $Namespace, $quotedKey)
}

function Test-SafeRollbackSettingValue {
    param(
        [Parameter(Mandatory = $true)][string]$Namespace,
        [Parameter(Mandatory = $true)][string]$Key,
        [AllowNull()][AllowEmptyString()][object]$Value
    )
    if ($null -eq $Value -or (-not ($Value -is [string]))) {
        return $false
    }
    if (-not (Test-DebloatSettingAllowedForRollback -Namespace $Namespace -Key $Key)) {
        return $false
    }
    $strVal = [string]$Value
    if ($strVal.Length -gt 512) {
        return $false
    }
    if ($strVal -match '[\x00-\x1F\x7F]') {
        return $false
    }
    $pair = "{0}/{1}" -f $Namespace, $Key
    if ($strVal.Length -eq 0) {
        return $true
    }
    if ($pair -ceq "global/network_recommendations_enabled") {
        # Android 9 Pie AOSP GlobalSettingsValidators permits -1 (forced off), 0, or 1
        return ($strVal -cmatch '^(?:-1|0|1)\z')
    }
    if ($strVal.StartsWith("-")) {
        return $false
    }
    $pkgClassPairs = @(
        "global/xy_ext_bootstart0",
        "system/CURNAVIAPP",
        "system/boot_xyapk",
        "system/boot_xyapk_class"
    )
    if ($pkgClassPairs -ccontains $pair) {
        return ($strVal -cmatch '^(?:[A-Za-z0-9_][A-Za-z0-9_-]*(?:\.[A-Za-z0-9_$-]+)*(?:/\.?[A-Za-z_$][A-Za-z0-9_$.-]*)?|\.[A-Za-z_$][A-Za-z0-9_$.-]*)\z')
    }
    $scalePairs = @(
        "global/window_animation_scale",
        "global/transition_animation_scale"
    )
    if ($scalePairs -ccontains $pair) {
        if ($strVal -cnotmatch '^(?:\d+(?:\.\d+)?|\.\d+)\z') {
            return $false
        }
        [double]$parsedScale = 0.0
        $okScale = [double]::TryParse(
            $strVal,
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
        return ($strVal -cmatch '^(?:0|1|2)\z')
    }
    return ($strVal -cmatch '^(?:0|1)\z')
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
        if ($t -cmatch ("^(user|system|system-excidle),{0}(?:,|\z)" -f $escaped)) {
            $foundScope = $Matches[1]
            if ($foundScope -ceq "user") {
                return [PSCustomObject]@{ InWhitelist = $true; Scope = "user" }
            }
            if ($bestScope -ceq "none") {
                $bestScope = $foundScope
            }
        }
    }
    if ($bestScope -cne "none") {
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
        "45"          { return "restricted" }
        "50"          { return "never" }
        "active"      { return "active" }
        "working_set" { return "working_set" }
        "frequent"    { return "frequent" }
        "rare"        { return "rare" }
        "restricted"  { return "restricted" }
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
        "restricted"  { return 45 }
        "never"       { return 50 }
        default       { return 0 }
    }
}

function Test-StandbyBucketShouldChange {
    param(
        [AllowNull()][AllowEmptyString()][string]$CurrentBucket,
        [AllowNull()][AllowEmptyString()][string]$TargetBucket
    )
    if ([string]::IsNullOrWhiteSpace($CurrentBucket) -or [string]::IsNullOrWhiteSpace($TargetBucket)) {
        return $false
    }
    $curNorm = ConvertTo-StandbyBucketName -RawValue $CurrentBucket
    $tgtNorm = ConvertTo-StandbyBucketName -RawValue $TargetBucket
    if ([string]::IsNullOrWhiteSpace($curNorm) -or [string]::IsNullOrWhiteSpace($tgtNorm)) {
        return $false
    }
    if ($curNorm -ceq $tgtNorm) {
        return $false
    }
    $curRank = Get-StandbyBucketRank -BucketName $curNorm
    $tgtRank = Get-StandbyBucketRank -BucketName $tgtNorm
    if ($curRank -le 0 -or $tgtRank -le 0 -or $curRank -ge $tgtRank) {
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
Set-Alias -Name Get-MeminfoRamSummaryLines -Value Get-MeminfoRamSummary -WhatIf:$false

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
        if ($ln -match '^\s*(Total PSS by OOM adjustment:|Total PSS by category:|Total RAM:)') {
            break
        }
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
    $stampedDirs = New-Object System.Collections.Generic.List[object]
    foreach ($d in @(Get-ChildItem -LiteralPath $safeRoot -Directory -ErrorAction SilentlyContinue)) {
        if (($d.Name -cmatch '^(\d{8}-\d{6})(?:_(\d+))?\z') -and
            (Test-Path -LiteralPath (Join-Path $d.FullName "backup-manifest.json") -PathType Leaf)) {
            $sk = Get-TimestampedNumericSortKey -TimestampPart $Matches[1] -SuffixDigits $Matches[2]
            $stampedDirs.Add([PSCustomObject]@{
                Dir          = $d
                Timestamp    = $sk.Timestamp
                SuffixLen    = $sk.SuffixLen
                SuffixDigits = $sk.SuffixDigits
            })
        }
    }
    $dirs = @(
        $stampedDirs |
            Sort-Object -Property @{ Expression = { $_.Timestamp }; Descending = $true },
                @{ Expression = { $_.SuffixLen }; Descending = $true },
                @{ Expression = { $_.SuffixDigits }; Descending = $true } |
            ForEach-Object { $_.Dir }
    )
    $targetSerial = $DeviceSerial.Trim()
    $critFiles = @(
        "home-resolver.txt", "default-input-method.txt",
        "packages-f-u.txt", "packages-enabled.txt", "packages-disabled.txt",
        "settings-system.txt", "settings-global.txt", "settings-secure.txt"
    )
    $lastReason = ""
    foreach ($dir in $dirs) {
        $mp = Join-Path $dir.FullName "backup-manifest.json"
        $obj = $null
        try {
            [void](Assert-SafeLocalFilePath -Path $dir.FullName)
            [void](Assert-SafeLocalFilePath -Path $mp)
            $item = Get-Item -LiteralPath $mp -ErrorAction Stop
            if ($item.Length -gt 2097152L) { continue }
            $obj = (Get-Content -LiteralPath $mp -Raw -Encoding UTF8 -ErrorAction Stop) | ConvertFrom-Json
        } catch {
            Write-Verbose ("Skipping unreadable backup candidate '{0}': {1}" -f $dir.FullName, $_.Exception.Message)
            continue
        }
        if ($null -eq $obj -or (-not ($obj -is [System.Management.Automation.PSCustomObject]))) { continue }
        if ($null -eq $obj.PSObject.Properties['serial'] -or (-not ($obj.serial -is [string])) -or ($obj.serial.Trim() -cne $targetSerial)) {
            continue
        }

        # Once the newest serial-matched backup is found, EVERY check below MUST fail closed (never silently fall back to a stale backup!)
        $svProp = $obj.PSObject.Properties['schemaVersion']
        $svValid = ($null -ne $svProp) -and ($null -ne $svProp.Value) -and
            (($svProp.Value -is [int]) -or ($svProp.Value -is [long])) -and ([long]$svProp.Value -eq 1L)
        if (-not $svValid) {
            $lastReason = "backup '$($dir.Name)' has missing or unsupported schemaVersion"
            break
        }
        $bcProp = $obj.PSObject.Properties['backupComplete']
        if ($null -eq $bcProp -or (-not ($bcProp.Value -is [bool])) -or (-not [bool]$bcProp.Value)) {
            $lastReason = "backup '$($dir.Name)' has missing or false backupComplete"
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
        $missingCrit = New-Object System.Collections.Generic.List[string]
        foreach ($cf in $critFiles) {
            $cfPath = Join-Path $dir.FullName $cf
            if (-not (Test-Path -LiteralPath $cfPath -PathType Leaf)) {
                $missingCrit.Add($cf)
                continue
            }
            try {
                [void](Assert-SafeLocalFilePath -Path $cfPath)
            } catch {
                $missingCrit.Add(("{0} (unsafe path)" -f $cf))
            }
        }
        if ($missingCrit.Count -gt 0) {
            $lastReason = ("backup '{0}' missing/unsafe critical snapshot file(s): {1}" -f $dir.Name, ($missingCrit -join ", "))
            break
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
            try {
                [void](Assert-SafeLocalFilePath -Path $apkPath)
            } catch {
                $lastReason = ("backup '{0}' prev-launcher.apk failed safe path check: {1}" -f $dir.Name, $_.Exception.Message)
                break
            }
            $expSha = if ($null -ne $shaProp -and ($shaProp.Value -is [string])) { $shaProp.Value.Trim().ToLowerInvariant() } else { "" }
            if ($expSha -notmatch '^[0-9a-f]{64}\z') {
                $lastReason = "backup '$($dir.Name)' invalid prevLauncherSha256"
                break
            }
            try {
                $actSha = (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256 -ErrorAction Stop).Hash.ToLowerInvariant()
            } catch {
                $lastReason = ("backup '{0}' failed hashing prev-launcher.apk: {1}" -f $dir.Name, $_.Exception.Message)
                break
            }
            if ($actSha -cne $expSha) {
                $lastReason = "backup '$($dir.Name)' prev-launcher.apk SHA-256 mismatch"
                break
            }
        }
        return $dir.FullName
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
    $safeRoot = Assert-SafeLocalFilePath -Path $BackupsRoot
    if (-not (Test-Path -LiteralPath $safeRoot -PathType Container)) {
        return @()
    }
    $entries = New-Object System.Collections.Generic.List[object]
    foreach ($f in @(Get-ChildItem -LiteralPath $safeRoot -Filter "debloat-rollback-*.json" -File -ErrorAction SilentlyContinue)) {
        if ($f.Name -cnotmatch $FileNamePattern) { continue }
        if ($f.Name -cmatch '^debloat-rollback-(\d{8}-\d{6})(?:_(\d+))?\.json\z') {
            $sk = Get-TimestampedNumericSortKey -TimestampPart $Matches[1] -SuffixDigits $Matches[2]
            $entries.Add([PSCustomObject]@{
                File         = $f
                Timestamp    = $sk.Timestamp
                SuffixLen    = $sk.SuffixLen
                SuffixDigits = $sk.SuffixDigits
                FallbackName = $f.Name
            })
        } else {
            $entries.Add([PSCustomObject]@{
                File         = $f
                Timestamp    = ""
                SuffixLen    = 0
                SuffixDigits = ""
                FallbackName = $f.Name
            })
        }
    }
    $items = @(
        $entries |
            Sort-Object -Property @{ Expression = { $_.Timestamp }; Descending = $true },
                @{ Expression = { $_.SuffixLen }; Descending = $true },
                @{ Expression = { $_.SuffixDigits }; Descending = $true },
                @{ Expression = { $_.FallbackName }; Descending = $true } |
            ForEach-Object { $_.File }
    )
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
                $isInc = ($pmStatus -ceq "in_progress" -or $pmStatus -ceq "completed_with_errors")

                $hasMutation = $false
                $pmPkgs = @(if ($null -ne $pmObj.PSObject.Properties['packagesDisabledByScript'] -and $null -ne $pmObj.packagesDisabledByScript) {
                    @($pmObj.packagesDisabledByScript) | Where-Object { $_ -is [string] -and (-not [string]::IsNullOrWhiteSpace($_)) }
                })
                $pmPlanned = @(if ($null -ne $pmObj.PSObject.Properties['packagesPlannedToDisable'] -and $null -ne $pmObj.packagesPlannedToDisable) {
                    @($pmObj.packagesPlannedToDisable) | Where-Object { $_ -is [string] -and (-not [string]::IsNullOrWhiteSpace($_)) }
                })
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
                        if ($wlRem -or $bktApp) { $hasMutation = $true; break }
                        if ($isInc -and $applyLd) {
                            $rmWl = ($null -ne $lr.PSObject.Properties['removeFromDeviceIdleWhitelist'] -and ($lr.removeFromDeviceIdleWhitelist -is [bool]) -and [bool]$lr.removeFromDeviceIdleWhitelist)
                            $inWl = ($null -ne $lr.PSObject.Properties['originalInWhitelist'] -and ($lr.originalInWhitelist -is [bool]) -and [bool]$lr.originalInWhitelist)
                            $wlSc = if ($null -ne $lr.PSObject.Properties['originalWhitelistScope'] -and ($lr.originalWhitelistScope -is [string])) { [string]$lr.originalWhitelistScope } else { "" }
                            if ($rmWl -and $inWl -and ($wlSc -ceq "user")) { $hasMutation = $true; break }

                            $origBkt = if ($null -ne $lr.PSObject.Properties['originalStandbyBucket'] -and ($lr.originalStandbyBucket -is [string])) { [string]$lr.originalStandbyBucket } else { "" }
                            $tgtBkt = if ($null -ne $lr.PSObject.Properties['targetStandbyBucket'] -and ($lr.targetStandbyBucket -is [string])) { [string]$lr.targetStandbyBucket } else { "rare" }
                            $bktShouldB = Read-StrictJsonBool -Object $lr -PropertyName "bucketShouldChange" -DefaultValue $true
                            if ($bktShouldB.Valid -and $bktShouldB.Value -and (Test-StandbyBucketShouldChange -CurrentBucket $origBkt -TargetBucket $tgtBkt)) {
                                $hasMutation = $true; break
                            }
                        }
                        if ($null -ne $lr.PSObject.Properties['appOps'] -and $null -ne $lr.appOps) {
                            foreach ($op in @($lr.appOps)) {
                                if ($null -eq $op -or (-not ($op -is [System.Management.Automation.PSCustomObject]))) { continue }
                                $opApp = ($null -ne $op.PSObject.Properties['applied'] -and ($op.applied -is [bool]) -and [bool]$op.applied)
                                $opOrig = if ($null -ne $op.PSObject.Properties['originalMode'] -and ($op.originalMode -is [string])) { [string]$op.originalMode } else { "" }
                                $opTgt = if ($null -ne $op.PSObject.Properties['targetMode'] -and ($op.targetMode -is [string])) { [string]$op.targetMode } else { "" }
                                if ($opApp -or ($isInc -and $applyLd -and ($opOrig -cne $opTgt))) {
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
                    if ($imeSw -or $gbDis) {
                        $hasMutation = $true
                    } elseif ($isInc -and $applyIme) {
                        $aospAv = ($null -eq $ic.PSObject.Properties['aospAvailable']) -or (($ic.aospAvailable -is [bool]) -and [bool]$ic.aospAvailable)
                        $gbPre = if ($null -ne $ic.PSObject.Properties['gboardPreState'] -and ($ic.gboardPreState -is [string])) { [string]$ic.gboardPreState } else { "" }
                        $origDefUnset = ($null -ne $ic.PSObject.Properties['originalDefaultImeWasUnset'] -and ($ic.originalDefaultImeWasUnset -is [bool]) -and [bool]$ic.originalDefaultImeWasUnset)
                        $origDef = if ($null -ne $ic.PSObject.Properties['originalDefaultIme'] -and ($ic.originalDefaultIme -is [string])) { [string]$ic.originalDefaultIme } else { "" }
                        $tgtIme = if ($null -ne $ic.PSObject.Properties['targetIme'] -and ($ic.targetIme -is [string])) { [string]$ic.targetIme } else { $script:DebloatCatalogState.AospImeId }
                        $imeDelta = $origDefUnset -or ($origDef -cne $tgtIme) -or ($gbPre -ceq "enabled")
                        if ($aospAv -and $imeDelta) { $hasMutation = $true }
                    }
                }

                if (-not $hasMutation -and $null -ne $pmObj.PSObject.Properties['dailyAppsCompiled'] -and $null -ne $pmObj.dailyAppsCompiled) {
                    $compiledArr = @(@($pmObj.dailyAppsCompiled) | Where-Object { $_ -is [string] -and (-not [string]::IsNullOrWhiteSpace($_)) })
                    if ($compiledArr.Count -gt 0) { $hasMutation = $true }
                }
                if (-not $hasMutation -and $isInc -and $null -ne $pmObj.PSObject.Properties['dailyAppsPlannedToOptimize'] -and $null -ne $pmObj.dailyAppsPlannedToOptimize) {
                    $applyOpt = ($null -ne $pmObj.PSObject.Properties['applyOptimizeDailyApps'] -and ($pmObj.applyOptimizeDailyApps -is [bool]) -and [bool]$pmObj.applyOptimizeDailyApps)
                    $plannedOptArr = @(@($pmObj.dailyAppsPlannedToOptimize) | Where-Object { $_ -is [string] -and (-not [string]::IsNullOrWhiteSpace($_)) })
                    if ($applyOpt -and $plannedOptArr.Count -gt 0) { $hasMutation = $true }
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
Set-Alias -Name Find-PriorPackageRollbackManifests -Value Find-PriorPackageRollbackManifest -WhatIf:$false
