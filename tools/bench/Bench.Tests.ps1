<#
.SYNOPSIS
    Offline (0 ADB) Pester 6.2.0 unit test suite for tools/bench pure helpers, safety invariants,
    Pie-verified settings, crash detection, teardown commands, and AST syntax verification.
.EXAMPLE
    Invoke-Pester .\tools\bench\Bench.Tests.ps1 -Output Detailed
#>

BeforeAll {
    . (Join-Path $PSScriptRoot "bench-common.ps1")
    . (Join-Path $PSScriptRoot "01-backup.ps1")
    . (Join-Path $PSScriptRoot "02-install-and-smoke.ps1")
    . (Join-Path $PSScriptRoot "03-debloat.ps1")
    . (Join-Path $PSScriptRoot "04-diag-and-hotfix.ps1")
}

Describe "bench-common.ps1 pure helpers" {
    Context "Format-WinArg" {
        It "quotes empty and null arguments" {
            Format-WinArg "" | Should -Be '""'
            Format-WinArg $null | Should -Be '""'
        }

        It "leaves plain tokens unquoted" {
            Format-WinArg "devices" | Should -Be "devices"
            Format-WinArg "tools.hulauncher" | Should -Be "tools.hulauncher"
        }

        It "quotes arguments containing spaces, quotes, and trailing backslashes" {
            Format-WinArg "hello world" | Should -Be '"hello world"'
            Format-WinArg 'a"b' | Should -Be '"a\"b"'
            Format-WinArg 'C:\Program Files\ADB\' | Should -Be '"C:\Program Files\ADB\\"'
            Format-WinArg 'foo\"bar' | Should -Be '"foo\\\"bar"'
        }
    }

    Context "Format-PosixSingleQuoted" {
        It "quotes empty and null values safely" {
            Format-PosixSingleQuoted "" | Should -Be "''"
            Format-PosixSingleQuoted $null | Should -Be "''"
        }

        It "wraps plain values and escapes embedded single quotes and shell metacharacters" {
            Format-PosixSingleQuoted "verifier_verify_adb_installs" | Should -Be "'verifier_verify_adb_installs'"
            Format-PosixSingleQuoted "it's" | Should -Be "'it'\''s'"
            Format-PosixSingleQuoted 'a;rm -rf /;$(id)' | Should -Be "'a;rm -rf /;`$(id)'"
        }
    }

    Context "Find-AdbExecutable environment discovery" {
        It "resolves adb.exe from ANDROID_HOME and ANDROID_SDK_ROOT" {
            $origHome = $env:ANDROID_HOME
            $origRoot = $env:ANDROID_SDK_ROOT
            $fakeBench = Join-Path $TestDrive "repo\tools\bench"
            $fakeHomeSdk = Join-Path $TestDrive "sdk-home"
            $fakeRootSdk = Join-Path $TestDrive "sdk-root"
            New-Item -ItemType Directory -Force -Path $fakeBench | Out-Null
            New-Item -ItemType Directory -Force -Path (Join-Path $fakeHomeSdk "platform-tools") | Out-Null
            New-Item -ItemType Directory -Force -Path (Join-Path $fakeRootSdk "platform-tools") | Out-Null
            $homeAdb = Join-Path $fakeHomeSdk "platform-tools\adb.exe"
            $rootAdb = Join-Path $fakeRootSdk "platform-tools\adb.exe"
            Set-Content -LiteralPath $homeAdb -Value "" -Encoding ASCII
            Set-Content -LiteralPath $rootAdb -Value "" -Encoding ASCII

            try {
                $env:ANDROID_HOME = $fakeHomeSdk
                $env:ANDROID_SDK_ROOT = $fakeRootSdk
                Find-AdbExecutable -BenchDir $fakeBench | Should -Be ([System.IO.Path]::GetFullPath($homeAdb))

                $env:ANDROID_HOME = ""
                $env:ANDROID_SDK_ROOT = $fakeRootSdk
                Find-AdbExecutable -BenchDir $fakeBench | Should -Be ([System.IO.Path]::GetFullPath($rootAdb))
            }
            finally {
                $env:ANDROID_HOME = $origHome
                $env:ANDROID_SDK_ROOT = $origRoot
            }
        }
    }

    Context "Show-PieSpoofBanner bounded dumpsys package (offline mocked)" {
        It "queries bounded dumpsys package header and detects Pie-spoof" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch -Wildcard ($Command) {
                    "getprop ro.build.id"              { "PPR1.180610.011" }
                    "getprop ro.build.version.release" { "10" }
                    "getprop ro.build.version.sdk"     { "29" }
                    "getprop ro.vndk.version"          { "28" }
                    "getprop ro.product.model"         { "YT5760B" }
                    "getprop ro.config.low_ram"        { "true" }
                    "*dumpsys package | head -n 25*"   {
                        "Database versions:`n  Internal:`n    sdkVersion=28 databaseVersion=3`n"
                    }
                    default                            { "" }
                }
                $lines = if ([string]::IsNullOrEmpty($out)) { @() } else { @($out.TrimEnd("`n") -split "`n") }
                return [PSCustomObject]@{
                    ExitCode = 0
                    StdOut   = $out
                    StdErr   = ""
                    Combined = $out
                    Lines    = $lines
                }
            }
            Mock Write-Host {}

            $info = Show-PieSpoofBanner -AdbPath "adb.exe" -Serial "UNITTEST01" -SkipTargetAssert
            $info.PropSdk | Should -Be "29"
            $info.PackageMgrSdk | Should -Be "28"
            $info.SpoofDetected | Should -BeTrue

            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter {
                $Command -like "*dumpsys package | head -n 25*" -and $Command -like "*sed -n '1,25p;25q'*"
            }
            Should -Invoke Invoke-AdbShell -Times 0 -Exactly -ParameterFilter {
                $Command -eq "dumpsys package"
            }
        }
    }

    Context "Test-ForbiddenAdbSerial and Test-TcpAdbSerial" {
        It "blocks serials configured in DRIVEDECK_BLOCKED_ADB_SERIALS with or without port" {
            $prev = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = "203.0.113.44,BLOCKEDUSB01"
                Test-ForbiddenAdbSerial "203.0.113.44" | Should -BeTrue
                Test-ForbiddenAdbSerial "203.0.113.44:5555" | Should -BeTrue
                Test-ForbiddenAdbSerial " BLOCKEDUSB01 " | Should -BeTrue
            } finally {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $prev
            }
        }

        It "allows non-blocked serials and handles empty input" {
            $prev = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = "203.0.113.44"
                Test-ForbiddenAdbSerial "203.0.113.45:5555" | Should -BeFalse
                Test-ForbiddenAdbSerial "203.0.113.440:5555" | Should -BeFalse
                Test-ForbiddenAdbSerial "YT5760BUSB01" | Should -BeFalse
                Test-ForbiddenAdbSerial "" | Should -BeFalse
                Test-ForbiddenAdbSerial $null | Should -BeFalse
            } finally {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $prev
            }
        }

        It "identifies TCP IP:port ADB serials accurately" {
            Test-TcpAdbSerial "203.0.113.50:5555" | Should -BeTrue
            Test-TcpAdbSerial "10.0.0.2:4321" | Should -BeTrue
            Test-TcpAdbSerial "203.0.113.50" | Should -BeFalse
            Test-TcpAdbSerial "YT5760BUSB01" | Should -BeFalse
            Test-TcpAdbSerial "" | Should -BeFalse
            Test-TcpAdbSerial $null | Should -BeFalse
        }
    }

    Context "Parse-PackageListLines" {
        It "extracts, deduplicates, and ordinally sorts valid package lines while ignoring noise" {
            $raw = @(
                "package:tools.hulauncher",
                "  package:com.android.settings  ",
                "package:tools.hulauncher",
                "package:com.Zeta.App",
                "package:com.alpha.app",
                "not-a-package:foo",
                "package:bad;injection",
                "",
                $null
            )
            $parsed = @(Parse-PackageListLines -Lines $raw)
            $parsed | Should -HaveCount 4
            $parsed[0] | Should -Be "com.Zeta.App"
            $parsed[1] | Should -Be "com.alpha.app"
            $parsed[2] | Should -Be "com.android.settings"
            $parsed[3] | Should -Be "tools.hulauncher"
        }

        It "returns an empty collection for null or empty input" {
            @(Parse-PackageListLines -Lines @()) | Should -HaveCount 0
            @(Parse-PackageListLines -Lines $null) | Should -HaveCount 0
        }
    }

    Context "Get-AndroidSettingValue quoting (offline mocked)" {
        It "POSIX-single-quotes the key when invoking Invoke-AdbShell" {
            Mock Invoke-AdbShell {
                return [PSCustomObject]@{
                    ExitCode = 0
                    StdOut   = "1`n"
                    StdErr   = ""
                    Combined = "1`n"
                    Lines    = @("1")
                }
            }

            $val = Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "UNITTEST" -Namespace "global" -Key "foo'bar;id"
            $val | Should -Be "1"
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter {
                $Command -eq "settings get global 'foo'\''bar;id'"
            }
        }

        It "returns null on non-zero exit unless -ThrowOnError is set" {
            Mock Invoke-AdbShell {
                return [PSCustomObject]@{
                    ExitCode = 1
                    StdOut   = ""
                    StdErr   = "permission denied"
                    Combined = "permission denied"
                    Lines    = @()
                }
            }

            $val = Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "UNITTEST" -Namespace "system" -Key "Headlamp"
            $val | Should -BeNullOrEmpty
            { Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "UNITTEST" -Namespace "system" -Key "Headlamp" -ThrowOnError } | Should -Throw "*Failed to read Android setting*"
        }
    }
}

Describe "01-backup.ps1 snapshots, ROM binaries, and StdErr preservation" {
    It "includes required diagnostic dumpsys snapshots" {
        $cmds = @($BackupSnapshotsSpec | ForEach-Object { $_.Cmd })
        $cmds | Should -Contain "dumpsys activity services"
        $cmds | Should -Contain "dumpsys bluetooth_manager"
        $cmds | Should -Contain "dumpsys appops"
        $cmds | Should -Contain "dumpsys deviceidle"
    }

    It "includes QuickBootManager, GalaRadio, BTSuite, and EasyRemind in pm-path ROM binary targets" {
        $localNames = @($BackupRomPackageTargets | ForEach-Object { $_.LocalName })
        $pkgs = @($BackupRomPackageTargets | ForEach-Object { $_.Package })
        $localNames | Should -Contain "QuickBootManager.apk"
        $localNames | Should -Contain "GalaRadio.apk"
        $localNames | Should -Contain "BTSuite.apk"
        $localNames | Should -Contain "EasyRemind.apk"
        $pkgs | Should -Contain "com.autochips.quickbootmanager"
        $pkgs | Should -Contain "com.acloud.stub.extradio"
        $pkgs | Should -Contain "com.autochips.bluetooth"
        $pkgs | Should -Contain "com.bumblebee.remindeasy"
    }

    It "resolves base.apk cleanly from multi-entry pm path output" {
        $lines = @(
            "package:/data/app/com.example-1/split_config.arm.apk",
            "package:/data/app/com.example-1/base.apk"
        )
        Resolve-PmPathFromOutput -Lines $lines | Should -Be "/data/app/com.example-1/base.apk"
        Resolve-PmPathFromOutput -Lines @("package:/system/priv-app/QuickBootManager/QuickBootManager.apk") | Should -Be "/system/priv-app/QuickBootManager/QuickBootManager.apk"
        Resolve-PmPathFromOutput -Lines @() | Should -Be ""
    }

    It "preserves StdErr on non-zero snapshot exit instead of discarding it" {
        $okRes = [PSCustomObject]@{ ExitCode = 0; StdOut = "healthy`n"; StdErr = "" }
        Format-SnapshotFileContent -Result $okRes -Command "dumpsys appops" | Should -Be "healthy`n"

        $failRes = [PSCustomObject]@{ ExitCode = 1; StdOut = "partial`n"; StdErr = "Service not found`n" }
        $formatted = Format-SnapshotFileContent -Result $failRes -Command "dumpsys appops"
        $formatted | Should -Match "partial"
        $formatted | Should -Match "STDERR \(exit 1\)"
        $formatted | Should -Match "Service not found"
    }
}

Describe "02-install-and-smoke.ps1 crash detection and verifier restore" {
    Context "Find-LauncherCrashLines (Java, ANR, and native SIGSEGV/SIGABRT/Fatal signal)" {
        It "detects Java FATAL EXCEPTION and NoClassDefFoundError for tools.hulauncher" {
            $lines = @(
                "11-28 12:00:01.000 1000 1000 E AndroidRuntime: FATAL EXCEPTION: main",
                "11-28 12:00:01.001 1000 1000 E AndroidRuntime: Process: tools.hulauncher, PID: 1000",
                "11-28 12:00:01.002 1000 1000 E AndroidRuntime: java.lang.NoClassDefFoundError: Failed resolution"
            )
            $hits = @(Find-LauncherCrashLines -LogLines $lines -LauncherPids @("1000"))
            $hits.Count | Should -BeGreaterThan 0
            ($hits -join "`n") | Should -Match "FATAL EXCEPTION"
            ($hits -join "`n") | Should -Match "NoClassDefFoundError"
        }

        It "detects native Fatal signal / SIGSEGV with 15-char truncated comm even after AMS restarts HOME" {
            $lines = @(
                "11-28 12:00:01.100  676  700 I ActivityManager: Start proc 12345:tools.hulauncher/u0a88 for activity tools.hulauncher/.MainActivity",
                "11-28 12:00:01.500 12345 12360 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 12360 (RenderThread), pid 12345 (ools.hulauncher)",
                "11-28 12:00:01.600  676  700 I ActivityManager: Start proc 12999:tools.hulauncher/u0a88 for activity tools.hulauncher/.MainActivity"
            )
            # Only the restarted PID 12999 is currently alive
            $hits = @(Find-LauncherCrashLines -LogLines $lines -LauncherPids @("12999"))
            $hits.Count | Should -Be 1
            $hits[0] | Should -Match "Fatal signal 11 \(SIGSEGV\)"
        }

        It "detects debuggerd SIGABRT tombstone lines belonging to tools.hulauncher" {
            $lines = @(
                "11-28 12:00:02.100  412  412 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
                "11-28 12:00:02.101  412  412 F DEBUG   : pid: 22334, tid: 22350, name: GLThread  >>> tools.hulauncher <<<",
                "11-28 12:00:02.102  412  412 F DEBUG   : signal 6 (SIGABRT), code -6 (SI_TKILL), fault addr --------"
            )
            $hits = @(Find-LauncherCrashLines -LogLines $lines -LauncherPids @("29999"))
            $hits.Count | Should -Be 1
            $hits[0] | Should -Match "SIGABRT"
        }

        It "detects libc Fatal signal even when only truncated ools.hulauncher appears without Start proc" {
            $lines = @(
                "11-28 12:00:02.500 31000 31010 F libc    : Fatal signal 6 (SIGABRT), code -6 (SI_TKILL), fault addr -------- in tid 31010 (RenderThread), pid 31000 (ools.hulauncher)"
            )
            $hits = @(Find-LauncherCrashLines -LogLines $lines -LauncherPids @())
            $hits.Count | Should -Be 1
            $hits[0] | Should -Match "SIGABRT"
        }

        It "ignores native SIGSEGV/SIGABRT tombstones from unrelated packages" {
            $lines = @(
                "11-28 12:00:03.100  412  412 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
                "11-28 12:00:03.101  412  412 F DEBUG   : pid: 8888, tid: 8890, name: Worker  >>> com.other.app <<<",
                "11-28 12:00:03.102  412  412 F DEBUG   : signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0",
                "11-28 12:00:03.200 8888 8890 F libc    : Fatal signal 6 (SIGABRT), pid 8888 (com.other.app)"
            )
            $hits = @(Find-LauncherCrashLines -LogLines $lines -LauncherPids @("12345"))
            $hits | Should -HaveCount 0
        }
    }

    Context "Restore-VerifierAdbInstallSetting (offline mocked)" {
        It "deletes verifier_verify_adb_installs when originally unset (null)" {
            Mock Invoke-AdbShell {
                return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
            }

            $res = Restore-VerifierAdbInstallSetting -AdbPath "adb.exe" -Serial "UNITTEST" -PriorValue "null" -WasMutated $true
            $res.Success | Should -BeTrue
            $res.Action | Should -Be "delete"
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter {
                $Command -eq "settings delete global 'verifier_verify_adb_installs'"
            }
        }

        It "restores prior value via settings put when originally set" {
            Mock Invoke-AdbShell {
                return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
            }

            $res = Restore-VerifierAdbInstallSetting -AdbPath "adb.exe" -Serial "UNITTEST" -PriorValue "1" -WasMutated $true
            $res.Success | Should -BeTrue
            $res.Action | Should -Be "put"
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter {
                $Command -eq "settings put global 'verifier_verify_adb_installs' '1'"
            }
        }

        It "does not invoke ADB when setting was not mutated" {
            Mock Invoke-AdbShell {
                return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
            }

            $res = Restore-VerifierAdbInstallSetting -AdbPath "adb.exe" -Serial "UNITTEST" -PriorValue "0" -WasMutated $false
            $res.Success | Should -BeTrue
            $res.Action | Should -Be "skipped_unchanged"
            Should -Invoke Invoke-AdbShell -Times 0 -Exactly
        }
    }
}

Describe "03-debloat.ps1 safety invariants, Pie settings, background lockdown, and helpers" {
    Context "Allowlist(24) and DenyGuard(89) disjointness" {
        It "enforces exact counts (24 allowlist, 89 deny-guard) with zero duplicates" {
            $SafeAllowlistPackages.Count | Should -Be 24
            $DenyGuardPackages.Count | Should -Be 89
            $allowSet.Count | Should -Be 24
            $denySet.Count | Should -Be 89
        }

        It "guarantees Allowlist(24) intersection DenyGuard(89) is empty" {
            $intersections = @($SafeAllowlistPackages | Where-Object { $denySet.Contains($_) })
            $intersections | Should -HaveCount 0
        }

        It "protects tools.hulauncher, FLAG_PERSISTENT OEM apps, and critical packages in DenyGuard" {
            $allowSet.Contains("tools.hulauncher") | Should -BeFalse
            $denySet.Contains("tools.hulauncher") | Should -BeTrue
            $denySet.Contains("com.acloud.stub.extradio") | Should -BeTrue
            $denySet.Contains("com.autochips.bluetooth") | Should -BeTrue
            $denySet.Contains("com.autochips.quickbootmanager") | Should -BeTrue
            $denySet.Contains("com.android.systemui") | Should -BeTrue
            $denySet.Contains("com.android.dialer") | Should -BeTrue
            $denySet.Contains("com.bumblebee.remindeasy") | Should -BeTrue
            $denySet.Contains("com.android.launcher") | Should -BeTrue
            $allowSet.Contains("com.acloud.xy.search") | Should -BeFalse
        }
    }

    Context "Assert-PackageSafeToDisable" {
        It "permits every package in the 24-package Category A allowlist" {
            foreach ($pkg in $SafeAllowlistPackages) {
                { Assert-PackageSafeToDisable -PackageName $pkg -AllowSet $allowSet -DenySet $denySet } | Should -Not -Throw
            }
        }

        It "blocks tools.hulauncher, deny-guard packages, and non-allowlist packages" {
            { Assert-PackageSafeToDisable -PackageName "tools.hulauncher" -AllowSet $allowSet -DenySet $denySet } | Should -Throw "*DENY-GUARD BLOCK*"
            { Assert-PackageSafeToDisable -PackageName "com.acloud.stub.extradio" -AllowSet $allowSet -DenySet $denySet } | Should -Throw "*DENY-GUARD BLOCK*"
            { Assert-PackageSafeToDisable -PackageName "com.bumblebee.remindeasy" -AllowSet $allowSet -DenySet $denySet } | Should -Throw "*DENY-GUARD BLOCK*"
            { Assert-PackageSafeToDisable -PackageName "ru.yandex.yandexmaps" -AllowSet $allowSet -DenySet $denySet } | Should -Throw "*ALLOWLIST BLOCK*"
        }
    }

    Context "SafeSettingsSpec Pie-verified coverage and forbidden-key guard" {
        It "contains all 19 verified Pie reversible settings with exact target values" {
            $SafeSettingsSpec.Count | Should -Be 19
            $map = @{}
            foreach ($s in $SafeSettingsSpec) {
                $map[("{0}/{1}" -f $s.Namespace, $s.Key)] = $s.TargetValue
            }
            $map["global/xy_ext_bootstart0"] | Should -Be ""
            $map["system/CURNAVIAPP"] | Should -Be "ru.yandex.yandexmaps"
            $map["global/verifier_verify_adb_installs"] | Should -Be "0"
            $map["system/bt_pair_ssp_auto"] | Should -Be "0"
            $map["system/boot_xyapkstart"] | Should -Be "0"
            $map["system/boot_xyapk_class"] | Should -Be ""
            $map["system/boot_xyapk"] | Should -Be ""
            $map["global/wifi_wakeup_enabled"] | Should -Be "0"
            $map["global/wifi_networks_available_notification_on"] | Should -Be "0"
            $map["global/ble_scan_always_enabled"] | Should -Be "0"
            $map["global/network_recommendations_enabled"] | Should -Be "0"
            $map["global/network_scoring_ui_enabled"] | Should -Be "0"
            $map["global/upload_apk_enable"] | Should -Be "0"
            $map["global/send_action_app_error"] | Should -Be "0"
            $map["secure/send_action_app_error"] | Should -Be "0"
            $map["secure/screensaver_enabled"] | Should -Be "0"
            $map["secure/screensaver_activate_on_dock"] | Should -Be "0"
            $map["global/network_watchlist_enabled"] | Should -Be "0"
            $map["secure/spell_checker_enabled"] | Should -Be "0"
        }

        It "never includes Android 10+/11+ no-ops or protected keys (cached_apps_freezer, assisted_gps_enabled, xy_ext_bootstart1, xyauto_copycanbus_resume)" {
            $keys = @($SafeSettingsSpec | ForEach-Object { $_.Key })
            $keys | Should -Not -Contain "cached_apps_freezer"
            $keys | Should -Not -Contain "device_config"
            $keys | Should -Not -Contain "assisted_gps_enabled"
            $keys | Should -Not -Contain "xy_ext_bootstart1"
            $keys | Should -Not -Contain "xyauto_copycanbus_resume"
        }
    }

    Context "Unchanged-setting skip and POSIX key quoting" {
        It "skips writing when original value already matches target, but treats unset null as different from empty string" {
            Test-SettingMatchesTarget -OriginalValue "0" -OriginalWasUnset $false -TargetValue "0" | Should -BeTrue
            Test-SettingMatchesTarget -OriginalValue "" -OriginalWasUnset $false -TargetValue "" | Should -BeTrue
            Test-SettingMatchesTarget -OriginalValue "1" -OriginalWasUnset $false -TargetValue "0" | Should -BeFalse
            Test-SettingMatchesTarget -OriginalValue $null -OriginalWasUnset $true -TargetValue "" | Should -BeFalse
            Test-SettingMatchesTarget -OriginalValue "null" -OriginalWasUnset $true -TargetValue "0" | Should -BeFalse
        }

        It "POSIX-single-quotes keys and values on settings put and delete commands" {
            Format-AndroidSettingPutCommand -Namespace "system" -Key "bt_pair_ssp_auto" -Value "0" | Should -Be "settings put system 'bt_pair_ssp_auto' '0'"
            Format-AndroidSettingPutCommand -Namespace "system" -Key "boot_xyapk_class" -Value "" | Should -Be "settings put system 'boot_xyapk_class' ''"
            Format-AndroidSettingPutCommand -Namespace "global" -Key "weird'key;id" -Value "a'b" | Should -Be "settings put global 'weird'\''key;id' 'a'\''b'"
            Format-AndroidSettingDeleteCommand -Namespace "global" -Key "ble_scan_always_enabled" | Should -Be "settings delete global 'ble_scan_always_enabled'"
            Format-AndroidSettingDeleteCommand -Namespace "secure" -Key "bad'key" | Should -Be "settings delete secure 'bad'\''key'"
        }
    }

    Context "Background lockdown invariants and Pie parsers" {
        It "never touches Yandex Maps, Yandex Music, ZLink, or tools.hulauncher" {
            $lockdownPkgs = @($BackgroundLockdownSpec | ForEach-Object { $_.Package })
            $lockdownPkgs | Should -Not -Contain "ru.yandex.yandexmaps"
            $lockdownPkgs | Should -Not -Contain "ru.yandex.music"
            $lockdownPkgs | Should -Not -Contain "com.zjinnova.zlink"
            $lockdownPkgs | Should -Not -Contain "tools.hulauncher"

            { Confirm-PackageSafeForBackgroundLockdown -PackageName "ru.yandex.yandexmaps" } | Should -Throw "*LOCKDOWN GUARD BLOCK*"
            { Confirm-PackageSafeForBackgroundLockdown -PackageName "ru.yandex.music" } | Should -Throw "*LOCKDOWN GUARD BLOCK*"
            { Confirm-PackageSafeForBackgroundLockdown -PackageName "com.zjinnova.zlink" } | Should -Throw "*LOCKDOWN GUARD BLOCK*"
            { Confirm-PackageSafeForBackgroundLockdown -PackageName "tools.hulauncher" } | Should -Throw "*LOCKDOWN GUARD BLOCK*"
        }

        It "configures ru.vk.store, ru.kinopoisk, com.vk.vkvideo, and com.ovz.carscanner.rustore safely" {
            $byPkg = @{}
            foreach ($entry in $BackgroundLockdownSpec) { $byPkg[$entry.Package] = $entry }

            $byPkg.ContainsKey("ru.vk.store") | Should -BeTrue
            $byPkg["ru.vk.store"].RemoveFromDeviceIdleWhitelist | Should -BeTrue
            $byPkg["ru.vk.store"].StandbyBucket | Should -Be "rare"
            $vkOps = @($byPkg["ru.vk.store"].AppOps | ForEach-Object { $_.Op })
            $vkOps | Should -HaveCount 5
            $vkOps[$vkOps.Count - 1] | Should -Be "COARSE_LOCATION"

            $byPkg["ru.kinopoisk"].StandbyBucket | Should -Be "rare"
            @($byPkg["ru.kinopoisk"].AppOps | ForEach-Object { $_.Op }) | Should -Be @("RUN_ANY_IN_BACKGROUND")

            $byPkg["com.vk.vkvideo"].StandbyBucket | Should -Be "rare"
            @($byPkg["com.vk.vkvideo"].AppOps | ForEach-Object { $_.Op }) | Should -Be @("RUN_ANY_IN_BACKGROUND")

            $byPkg["com.ovz.carscanner.rustore"].StandbyBucket | Should -Be "rare"
            @($byPkg["com.ovz.carscanner.rustore"].AppOps) | Should -HaveCount 0
        }

        It "parses deviceidle whitelist, numeric Pie standby-buckets, and appops get output" {
            $wlLines = @(
                "system,com.google.android.gms,10007",
                "user,ru.vk.store,10104"
            )
            $r1 = Test-PackageInDeviceIdleWhitelist -Lines $wlLines -PackageName "ru.vk.store"
            $r1.InWhitelist | Should -BeTrue
            $r1.Scope | Should -Be "user"
            $r2 = Test-PackageInDeviceIdleWhitelist -Lines $wlLines -PackageName "ru.kinopoisk"
            $r2.InWhitelist | Should -BeFalse

            ConvertTo-StandbyBucketName "10" | Should -Be "active"
            ConvertTo-StandbyBucketName "20" | Should -Be "working_set"
            ConvertTo-StandbyBucketName "30" | Should -Be "frequent"
            ConvertTo-StandbyBucketName "40" | Should -Be "rare"
            ConvertTo-StandbyBucketName "rare" | Should -Be "rare"

            $aoLines = @(
                "Uid mode: COARSE_LOCATION: deny",
                "RUN_ANY_IN_BACKGROUND: ignore; time=+10m ago",
                "WAKE_LOCK: allow"
            )
            ConvertFrom-AppOpsGetOutput -Lines $aoLines -OpName "COARSE_LOCATION" | Should -Be "deny"
            ConvertFrom-AppOpsGetOutput -Lines $aoLines -OpName "RUN_ANY_IN_BACKGROUND" | Should -Be "ignore"
            ConvertFrom-AppOpsGetOutput -Lines $aoLines -OpName "START_FOREGROUND" | Should -Be "default"
            ConvertFrom-AppOpsGetOutput -Lines @("No operations.") -OpName "WAKE_LOCK" | Should -Be "default"
        }

        It "defines AOSP IME switch and 10-package OptimizeDailyApps targets cleanly" {
            $AospImePackage | Should -Be "com.android.inputmethod.latin"
            $AospImeId | Should -Be "com.android.inputmethod.latin/.LatinIME"
            $GboardPackage | Should -Be "com.google.android.inputmethod.latin"
            $OptimizeDailyAppsPackages | Should -HaveCount 10
            $OptimizeDailyAppsPackages | Should -Contain "tools.hulauncher"
            $OptimizeDailyAppsPackages | Should -Contain "ru.yandex.yandexmaps"
            $OptimizeDailyAppsPackages | Should -Contain "com.acloud.stub.extradio"
            $OptimizeDailyAppsPackages | Should -Contain "com.android.bluetooth"
        }
    }

    Context "Get-LivePssByPackage and Test-SettingsMutationSucceeded" {
        It "aggregates process PSS per base package without double-counting OOM section" {
            $memLines = @(
                "Total PSS by process:",
                "   75,000K: com.google.android.googlequicksearchbox:interactor (pid 101)",
                "   25,000K: com.google.android.googlequicksearchbox:search (pid 102)",
                "   10,000K: com.xyauto.theme (pid 103)",
                "Total PSS by OOM adjustment:",
                "   75,000K: com.google.android.googlequicksearchbox:interactor (pid 101)",
                "   99,000K: com.xyauto.theme (pid 999)"
            )
            $pss = Get-LivePssByPackage -MeminfoLines $memLines
            $pss["com.google.android.googlequicksearchbox"] | Should -Be 100000
            $pss["com.xyauto.theme"] | Should -Be 10000
        }

        It "validates settings mutation exit code and error output" {
            Test-SettingsMutationSucceeded -Result ([PSCustomObject]@{ ExitCode = 0; Combined = "" }) | Should -BeTrue
            Test-SettingsMutationSucceeded -Result ([PSCustomObject]@{ ExitCode = 1; Combined = "" }) | Should -BeFalse
            Test-SettingsMutationSucceeded -Result ([PSCustomObject]@{ ExitCode = 0; Combined = "SecurityException: denied" }) | Should -BeFalse
            Test-SettingsMutationSucceeded -Result ([PSCustomObject]@{ ExitCode = 0; Combined = "Error: bad namespace" }) | Should -BeFalse
        }
    }
}

Describe "04-diag-and-hotfix.ps1 teardown, formatting, and diagnostics" {
    It "emits package-scoped KillAppSync and xy.fmradio.quit teardown broadcasts with POSIX-quoted extras" {
        $cmds = @(Get-GalaRadioTeardownCommandList)
        $cmds | Should -HaveCount 2
        $cmds[0] | Should -Match '-p com\.acloud\.stub\.extradio'
        $cmds[0] | Should -Match 'com\.acloud\.intent\.android\.MAINUI_UPDATE'
        $cmds[0] | Should -Match "--esa extras 'KillAppSync,,\?com\.acloud\.stub\.extradio\?'"
        $cmds[1] | Should -Match '-p com\.acloud\.stub\.extradio'
        $cmds[1] | Should -Match 'xy\.fmradio\.quit'
    }

    It "formats cold-start benchmark averages using InvariantCulture decimal dot" {
        $summary = Format-BenchStatsSummary -Label "TotalTime" -Values @(680, 685, 691)
        $summary | Should -Be "TotalTime stats (n=3): min=680 ms, avg=685.3 ms, max=691 ms"
        $summary | Should -Not -Match '\d,\d'
    }

    It "includes required YT5760B settings in hardware-state diagnostics" {
        $diagKeys = @($DiagHardwareSettings | ForEach-Object { "{0}/{1}" -f $_.Ns, $_.Key })
        $diagKeys | Should -Contain "system/boot_xyapkstart"
        $diagKeys | Should -Contain "system/boot_xyapk_class"
        $diagKeys | Should -Contain "system/bt_pair_ssp_auto"
        $diagKeys | Should -Contain "global/xy_ext_bootstart0"
        $diagKeys | Should -Contain "global/xy_ext_bootstart1"
        $diagKeys | Should -Contain "global/xy_ext_bootstart2"
        $diagKeys | Should -Contain "secure/default_input_method"
    }

    It "extracts bluetooth_manager status and Enable log up to AdapterProperties" {
        $btSample = @(
            "Bluetooth Status",
            "  enabled: true",
            "Enable log:",
            "  11-25 15:39:46 Disabled due to APPLICATION_REQUEST by com.autochips.bluetooth",
            "AdapterProperties",
            "  Name: CarBT"
        )
        $sliced = @(Select-BluetoothManagerEnableLog -Lines $btSample)
        $sliced | Should -HaveCount 4
        ($sliced -join "`n") | Should -Match "Enable log:"
        ($sliced -join "`n") | Should -Not -Match "AdapterProperties"
    }
}

Describe "PowerShell AST syntax and sanitization across all 6 bench scripts" {
    It "parses all 6 tools/bench/*.ps1 files with 0 PowerShell AST syntax errors" {
        $scriptNames = @(
            "bench-common.ps1",
            "01-backup.ps1",
            "02-install-and-smoke.ps1",
            "03-debloat.ps1",
            "04-diag-and-hotfix.ps1",
            "Bench.Tests.ps1"
        )
        foreach ($name in $scriptNames) {
            $fullPath = Join-Path $PSScriptRoot $name
            Test-Path -LiteralPath $fullPath -PathType Leaf | Should -BeTrue
            $tokens = $null
            $parseErrors = $null
            $null = [System.Management.Automation.Language.Parser]::ParseFile($fullPath, [ref]$tokens, [ref]$parseErrors)
            @($parseErrors) | Should -HaveCount 0
        }
    }

    It "contains zero personal paths, LAN IPs, sibling repo leaks, or personal device identifiers in bench scripts" {
        $scriptNames = @(
            "bench-common.ps1",
            "01-backup.ps1",
            "02-install-and-smoke.ps1",
            "03-debloat.ps1",
            "04-diag-and-hotfix.ps1",
            "Bench.Tests.ps1"
        )
        $leakPatterns = @(
            ("8PSSNF" + "WKTWQOWCY5"),
            ("66:1E:11:" + "10:D4:43"),
            ("192." + "168."),
            ("Users" + "\\" + "Will"),
            ("intelligent" + "-bell")
        )
        foreach ($name in $scriptNames) {
            $fullPath = Join-Path $PSScriptRoot $name
            $rawText = Get-Content -LiteralPath $fullPath -Raw -Encoding UTF8
            foreach ($pat in $leakPatterns) {
                $rawText | Should -Not -Match ([regex]::Escape($pat))
            }
        }
    }
}
