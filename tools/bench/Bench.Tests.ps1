<#
.SYNOPSIS
    Offline (0 ADB) Pester 6.2.0 unit test suite for tools/bench pure helpers and debloat safety invariants.
.EXAMPLE
    Invoke-Pester .\tools\bench\Bench.Tests.ps1 -Output Detailed
#>

BeforeAll {
    . (Join-Path $PSScriptRoot "bench-common.ps1")
    . (Join-Path $PSScriptRoot "03-debloat.ps1")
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

Describe "03-debloat.ps1 safety invariants and pure helpers" {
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

        It "protects tools.hulauncher and critical OEM/hardware packages in DenyGuard" {
            $allowSet.Contains("tools.hulauncher") | Should -BeFalse
            $denySet.Contains("tools.hulauncher") | Should -BeTrue
            $denySet.Contains("com.acloud.stub.extradio") | Should -BeTrue
            $denySet.Contains("com.autochips.bluetooth") | Should -BeTrue
            $denySet.Contains("com.bumblebee.remindeasy") | Should -BeTrue
            $denySet.Contains("com.android.launcher") | Should -BeTrue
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
