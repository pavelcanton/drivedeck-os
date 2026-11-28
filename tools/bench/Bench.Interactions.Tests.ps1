<#
.SYNOPSIS
    Offline (0 ADB) Pester 5+/6+ interaction test suite covering previously untested and
    thin-tested functions across bench-common.ps1, 01-backup.ps1, 02-install-and-smoke.ps1,
    03-debloat.ps1, and 04-diag-and-hotfix.ps1 (6 interaction groups, 85 It blocks).
.EXAMPLE
    Invoke-Pester .\tools\bench\Bench.Interactions.Tests.ps1 -Output Detailed
#>

BeforeAll {
    $script:BenchRootDir = $PSScriptRoot
    . (Join-Path $script:BenchRootDir "bench-common.ps1")
    . (Join-Path $script:BenchRootDir "01-backup.ps1")
    . (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1")
    . (Join-Path $script:BenchRootDir "03-debloat.ps1")
    . (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1")

    function Get-MockAdbResult {
        param(
            [int]$ExitCode = 0,
            [AllowEmptyString()][string]$StdOut = "",
            [AllowEmptyString()][string]$StdErr = ""
        )
        $combined = if ([string]::IsNullOrEmpty($StdErr)) {
            $StdOut
        } elseif ([string]::IsNullOrEmpty($StdOut)) {
            $StdErr
        } else {
            $StdOut.TrimEnd("`n") + "`n" + $StdErr
        }
        [string[]]$lines = @()
        if (-not [string]::IsNullOrEmpty($StdOut)) {
            [string[]]$lines = @($StdOut.TrimEnd("`n") -split "`n")
        }
        return [PSCustomObject]@{
            ExitCode    = $ExitCode
            StdOut      = $StdOut
            StdErr      = $StdErr
            Combined    = $combined
            Lines       = $lines
            CommandLine = "mock-adb"
        }
    }

    function Get-ValidPngBuffer {
        param([int]$TotalLength = 80)
        $buf = New-Object byte[] $TotalLength
        $magic = [byte[]]@(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        [Array]::Copy($magic, 0, $buf, 0, $magic.Length)
        return , $buf
    }

    function Get-BlockedTvBoxIp {
        return "203.0.113.44"
    }
}

Describe "Group 1: bench-common.ps1 path, UTF-8 file, and timestamp interactions" {
    Context "Get-BenchPaths and Get-BenchTimestamp" {
        It "computes canonical BenchDir, RepoRoot, BackupsRoot, LogsRoot, and out APK paths" {
            $benchDir = Join-Path $TestDrive "repo\tools\bench"
            New-Item -ItemType Directory -Force -Path $benchDir | Out-Null
            $paths = Get-BenchPaths -BenchDir $benchDir
            $paths.BenchDir | Should -Be ([System.IO.Path]::GetFullPath($benchDir))
            $paths.RepoRoot | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $TestDrive "repo")))
            $paths.BackupsRoot | Should -Be (Join-Path $paths.BenchDir "backups")
            $paths.LogsRoot | Should -Be (Join-Path $paths.BenchDir "logs")
            $paths.DefaultApkPath | Should -Be (Join-Path $paths.RepoRoot "out\launcher.apk")
            $paths.DefaultShaFile | Should -Be (Join-Path $paths.RepoRoot "out\apk-sha256.txt")
        }

        It "collapses relative parent segments in BenchDir cleanly" {
            $nested = Join-Path $TestDrive "relrepo\tools\bench\sub\.."
            $paths = Get-BenchPaths -BenchDir $nested
            $paths.BenchDir | Should -Not -Match '\.\.'
            $paths.RepoRoot | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $TestDrive "relrepo")))
        }

        It "returns a valid yyyyMMdd-HHmmss timestamp string" {
            $ts = Get-BenchTimestamp
            $ts | Should -Match '^\d{8}-\d{6}$'
            $parsed = [datetime]::ParseExact($ts, "yyyyMMdd-HHmmss", [System.Globalization.CultureInfo]::InvariantCulture)
            $parsed.Year | Should -BeGreaterOrEqual 2020
        }
    }

    Context "Save-Utf8File" {
        It "auto-creates nested parent directories and writes UTF-8 without BOM" {
            $target = Join-Path $TestDrive "utf8-nobom\deep\nested\note.txt"
            Save-Utf8File -Path $target -Content "hello`n"
            Test-Path -LiteralPath $target -PathType Leaf | Should -BeTrue
            $bytes = [System.IO.File]::ReadAllBytes($target)
            $bytes.Length | Should -Be 6
            (($bytes[0] -eq 0xEF) -and ($bytes[1] -eq 0xBB) -and ($bytes[2] -eq 0xBF)) | Should -BeFalse
        }

        It "preserves Cyrillic UTF-8 text and exact LF line endings" {
            $target = Join-Path $TestDrive "utf8-cyrillic\status.txt"
            $text = "Кемерово 102.3`nРадио Маяк`n"
            Save-Utf8File -Path $target -Content $text
            $roundTrip = [System.IO.File]::ReadAllText($target, [System.Text.Encoding]::UTF8)
            $roundTrip | Should -BeExactly $text
        }

        It "handles null and empty string content by writing a 0-byte file" {
            $pNull = Join-Path $TestDrive "utf8-empty\null.txt"
            $pEmpty = Join-Path $TestDrive "utf8-empty\empty.txt"
            Save-Utf8File -Path $pNull -Content $null
            Save-Utf8File -Path $pEmpty -Content ""
            (Get-Item -LiteralPath $pNull).Length | Should -Be 0
            (Get-Item -LiteralPath $pEmpty).Length | Should -Be 0
        }

        It "truncates and replaces existing longer files cleanly" {
            $target = Join-Path $TestDrive "utf8-overwrite\data.txt"
            Save-Utf8File -Path $target -Content ("A" * 200)
            Save-Utf8File -Path $target -Content "short"
            [System.IO.File]::ReadAllText($target, [System.Text.Encoding]::UTF8) | Should -BeExactly "short"
        }
    }

    Context "Resolve-BenchFilePath" {
        It "returns normalized full path immediately for rooted input paths" {
            $rooted = Join-Path $TestDrive "rooted\..\rooted\file.apk"
            $resolved = Resolve-BenchFilePath -InputPath $rooted -BenchDir $TestDrive
            $resolved | Should -Be ([System.IO.Path]::GetFullPath($rooted))
        }

        It "prefers existing CWD file over BenchDir file when PreferBenchDir is false" {
            $cwdDir = Join-Path $TestDrive "res-cwd1"
            $benchDir = Join-Path $TestDrive "res-bench1"
            New-Item -ItemType Directory -Force -Path $cwdDir, $benchDir | Out-Null
            Save-Utf8File -Path (Join-Path $cwdDir "target.apk") -Content "cwd"
            Save-Utf8File -Path (Join-Path $benchDir "target.apk") -Content "bench"
            Push-Location $cwdDir
            try {
                $res = Resolve-BenchFilePath -InputPath "target.apk" -BenchDir $benchDir
                $res | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $cwdDir "target.apk")))
            } finally {
                Pop-Location
            }
        }

        It "prefers existing BenchDir file over CWD file when PreferBenchDir is true" {
            $cwdDir = Join-Path $TestDrive "res-cwd2"
            $benchDir = Join-Path $TestDrive "res-bench2"
            New-Item -ItemType Directory -Force -Path $cwdDir, $benchDir | Out-Null
            Save-Utf8File -Path (Join-Path $cwdDir "target.apk") -Content "cwd"
            Save-Utf8File -Path (Join-Path $benchDir "target.apk") -Content "bench"
            Push-Location $cwdDir
            try {
                $res = Resolve-BenchFilePath -InputPath "target.apk" -BenchDir $benchDir -PreferBenchDir
                $res | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $benchDir "target.apk")))
            } finally {
                Pop-Location
            }
        }

        It "falls back across CWD and BenchDir when file exists in only one location" {
            $cwdDir = Join-Path $TestDrive "res-cwd3"
            $benchDir = Join-Path $TestDrive "res-bench3"
            New-Item -ItemType Directory -Force -Path $cwdDir, $benchDir | Out-Null
            Save-Utf8File -Path (Join-Path $benchDir "only-bench.apk") -Content "b"
            Save-Utf8File -Path (Join-Path $cwdDir "only-cwd.apk") -Content "c"
            Push-Location $cwdDir
            try {
                Resolve-BenchFilePath -InputPath "only-bench.apk" -BenchDir $benchDir | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $benchDir "only-bench.apk")))
                Resolve-BenchFilePath -InputPath "only-cwd.apk" -BenchDir $benchDir -PreferBenchDir | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $cwdDir "only-cwd.apk")))
            } finally {
                Pop-Location
            }
        }

        It "returns CWD candidate by default and BenchDir candidate with PreferBenchDir when neither exists" {
            $cwdDir = Join-Path $TestDrive "res-cwd4"
            $benchDir = Join-Path $TestDrive "res-bench4"
            New-Item -ItemType Directory -Force -Path $cwdDir, $benchDir | Out-Null
            Push-Location $cwdDir
            try {
                Resolve-BenchFilePath -InputPath "missing.apk" -BenchDir $benchDir | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $cwdDir "missing.apk")))
                Resolve-BenchFilePath -InputPath "missing.apk" -BenchDir $benchDir -PreferBenchDir | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $benchDir "missing.apk")))
            } finally {
                Pop-Location
            }
        }
    }
}

Describe "Group 2: bench-common.ps1 device safety, discovery, packages, and Pie-spoof banner" {
    Context "Assert-Yt5760bDevice" {
        It "passes when ro.product.model matches YT5760B" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch ($Command) {
                    "getprop ro.product.model"  { "YT5760B" }
                    "getprop ro.build.id"       { "PPR1.180610.011" }
                    "getprop ro.board.platform" { "generic" }
                    default                     { "" }
                }
                return (Get-MockAdbResult -StdOut $out)
            }
            { Assert-Yt5760bDevice -AdbPath "adb.exe" -Serial "UNITUSB001" } | Should -Not -Throw
        }

        It "passes when model is generic but ro.board.platform matches ac8259 or ac8257" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch ($Command) {
                    "getprop ro.product.model"  { "CarHeadUnit" }
                    "getprop ro.build.id"       { "PPR1" }
                    "getprop ro.board.platform" { "ac8259" }
                    default                     { "" }
                }
                return (Get-MockAdbResult -StdOut $out)
            }
            { Assert-Yt5760bDevice -AdbPath "adb.exe" -Serial "UNITUSB002" } | Should -Not -Throw
        }

        It "hard-blocks forbidden ADB target with or without port before calling ADB" {
            Mock Invoke-AdbShell { throw "MUST_NOT_CALL_ADB" }
            $blocked = Get-BlockedTvBoxIp
            $prev = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $blocked
                { Assert-Yt5760bDevice -AdbPath "adb.exe" -Serial $blocked } | Should -Throw "*HARD SAFETY BLOCK*"
                { Assert-Yt5760bDevice -AdbPath "adb.exe" -Serial ($blocked + ":5555") } | Should -Throw "*HARD SAFETY BLOCK*"
            } finally {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $prev
            }
            Should -Invoke Invoke-AdbShell -Times 0 -Exactly
        }

        It "throws HARD SAFETY BLOCK for unrelated phone or emulator models" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch ($Command) {
                    "getprop ro.product.model"  { "Pixel 8 Pro" }
                    "getprop ro.build.id"       { "UQ1A.240205" }
                    "getprop ro.board.platform" { "zuma" }
                    default                     { "" }
                }
                return (Get-MockAdbResult -StdOut $out)
            }
            { Assert-Yt5760bDevice -AdbPath "adb.exe" -Serial "PIXEL001" } | Should -Throw "*does not identify as YT5760B*"
        }

        It "uses pre-supplied Model and BuildId without querying those getprops again" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -eq "getprop ro.board.platform") { return (Get-MockAdbResult -StdOut "ac8257") }
                return (Get-MockAdbResult -StdOut "")
            }
            Assert-Yt5760bDevice -AdbPath "adb.exe" -Serial "UNITUSB003" -Model "AC8259SV" -BuildId "PPR1"
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "getprop ro.board.platform" }
        }
    }

    Context "Resolve-AdbDevice" {
        It "auto-selects a single online USB device while skipping daemon startup banner lines" {
            Mock Invoke-Adb {
                $out = "* daemon not running; starting now at tcp:5037`n* daemon started successfully`nList of devices attached`n`nYT5760BUSB01           device product:yt5760b model:YT5760B`n"
                return (Get-MockAdbResult -StdOut $out)
            }
            Resolve-AdbDevice -AdbPath "adb.exe" | Should -Be "YT5760BUSB01"
        }

        It "refuses auto-selection when multiple online USB devices are connected" {
            Mock Invoke-Adb {
                $out = "List of devices attached`nUSB_A device model:YT5760B`nUSB_B device model:Other`n"
                return (Get-MockAdbResult -StdOut $out)
            }
            { Resolve-AdbDevice -AdbPath "adb.exe" } | Should -Throw "*Multiple online USB ADB devices detected*"
        }

        It "refuses auto-selection when only RFC 5737 TCP ADB devices are online" {
            Mock Invoke-Adb {
                $out = "List of devices attached`n203.0.113.10:5555 device product:tv`n"
                return (Get-MockAdbResult -StdOut $out)
            }
            { Resolve-AdbDevice -AdbPath "adb.exe" } | Should -Throw "*Refusing to auto-select TCP ADB device*"
        }

        It "includes unauthorized or offline device states in error message when 0 online USB devices exist" {
            Mock Invoke-Adb {
                $out = "List of devices attached`nYT5760BUSB99 unauthorized usb:1-1`n"
                return (Get-MockAdbResult -StdOut $out)
            }
            { Resolve-AdbDevice -AdbPath "adb.exe" } | Should -Throw "*YT5760BUSB99 (unauthorized)*"
        }

        It "hard-blocks forbidden explicit Serial before running adb devices" {
            Mock Invoke-Adb { throw "MUST_NOT_RUN_ADB_DEVICES" }
            $baseBlocked = Get-BlockedTvBoxIp
            $blocked = $baseBlocked + ":5555"
            $prev = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $baseBlocked
                { Resolve-AdbDevice -AdbPath "adb.exe" -Serial $blocked } | Should -Throw "*HARD SAFETY BLOCK*"
            } finally {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $prev
            }
            Should -Invoke Invoke-Adb -Times 0 -Exactly
        }

        It "matches explicit online Serial and reports offline or missing Serial distinctly" {
            Mock Invoke-Adb {
                $out = "List of devices attached`n203.0.113.20:5555 device model:YT5760B`nOFFLINE_UNIT offline usb:1-2`n"
                return (Get-MockAdbResult -StdOut $out)
            }
            Resolve-AdbDevice -AdbPath "adb.exe" -Serial " 203.0.113.20:5555 " | Should -Be "203.0.113.20:5555"
            { Resolve-AdbDevice -AdbPath "adb.exe" -Serial "OFFLINE_UNIT" } | Should -Throw "*not online (state: 'offline')*"
            { Resolve-AdbDevice -AdbPath "adb.exe" -Serial "NO_SUCH_UNIT" } | Should -Throw "*was not found in 'adb devices'*"
        }
    }

    Context "Get-DevicePackages" {
        It "passes exact pm list packages flags for all, enabled, disabled, and uninstalled" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero
                return (Get-MockAdbResult -StdOut "package:tools.hulauncher`n")
            }
            @(Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "all") | Should -Be @("tools.hulauncher")
            @(Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "enabled") | Should -Be @("tools.hulauncher")
            @(Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "disabled") | Should -Be @("tools.hulauncher")
            @(Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "uninstalled") | Should -Be @("tools.hulauncher")

            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "pm list packages --user 0" }
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "pm list packages -e --user 0" }
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "pm list packages -d --user 0" }
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "pm list packages -u --user 0" }
        }

        It "deduplicates, filters noise, and ordinally sorts packages returned from ADB" {
            Mock Invoke-AdbShell {
                $out = "package:tools.hulauncher`nwarning: line`npackage:com.beta.app`npackage:com.Alpha.app`npackage:tools.hulauncher`n"
                return (Get-MockAdbResult -StdOut $out)
            }
            $pkgs = @(Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "enabled")
            $pkgs | Should -Be @("com.Alpha.app", "com.beta.app", "tools.hulauncher")
        }
    }

    Context "Show-PieSpoofBanner" {
        It "reports SpoofDetected=false when getprop SDK matches PackageManager sdkVersion" {
            Mock Write-Host {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch -Wildcard ($Command) {
                    "getprop ro.build.id"              { "PPR1" }
                    "getprop ro.build.version.release" { "9" }
                    "getprop ro.build.version.sdk"     { "28" }
                    "getprop ro.vndk.version"          { "28" }
                    "getprop ro.product.model"         { "YT5760B" }
                    "getprop ro.config.low_ram"        { "true" }
                    "*dumpsys package | head -n 25*"   { "Database versions:`n  Internal:`n    sdkVersion=28 databaseVersion=3`n" }
                    default                            { "" }
                }
                return (Get-MockAdbResult -StdOut $out)
            }
            $info = Show-PieSpoofBanner -AdbPath "adb.exe" -Serial "UNIT01" -SkipTargetAssert
            $info.SpoofDetected | Should -BeFalse
            $info.PropSdk | Should -Be "28"
            $info.PackageMgrSdk | Should -Be "28"
        }

        It "invokes Assert-Yt5760bDevice when SkipTargetAssert is not set and rejects non-YT5760B" {
            Mock Write-Host {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch ($Command) {
                    "getprop ro.product.model"  { "UnknownPhone" }
                    "getprop ro.board.platform" { "snapdragon" }
                    default                     { "29" }
                }
                return (Get-MockAdbResult -StdOut $out)
            }
            { Show-PieSpoofBanner -AdbPath "adb.exe" -Serial "PHONE01" } | Should -Throw "*HARD SAFETY BLOCK*"
        }

        It "falls back to full dumpsys package when bounded head/sed command yields 0 lines" {
            Mock Write-Host {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch -Wildcard ($Command) {
                    "getprop ro.build.version.sdk"   { "29" }
                    "getprop ro.product.model"       { "YT5760B" }
                    "*dumpsys package | head -n 25*" { "" }
                    "dumpsys package"                { "Database versions:`n  sdkVersion=28`n" }
                    default                          { "ok" }
                }
                return (Get-MockAdbResult -StdOut $out)
            }
            $info = Show-PieSpoofBanner -AdbPath "adb.exe" -Serial "UNIT01" -SkipTargetAssert
            $info.PackageMgrSdk | Should -Be "28"
            $info.SpoofDetected | Should -BeTrue
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "dumpsys package" }
        }

        It "parses standalone sdkVersion within first 80 lines and returns not-found when absent" {
            Mock Write-Host {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch -Wildcard ($Command) {
                    "getprop ro.build.version.sdk"   { "29" }
                    "getprop ro.product.model"       { "YT5760B" }
                    "*dumpsys package | head -n 25*" { "Header line 1`n  sdkVersion=28`n" }
                    default                          { "" }
                }
                return (Get-MockAdbResult -StdOut $out)
            }
            $info = Show-PieSpoofBanner -AdbPath "adb.exe" -Serial "UNIT01" -SkipTargetAssert
            $info.PackageMgrSdk | Should -Be "28"
            $info.SpoofDetected | Should -BeTrue

            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -eq "getprop ro.build.version.sdk") { return (Get-MockAdbResult -StdOut "29") }
                return (Get-MockAdbResult -StdOut "no sdk line here`n")
            }
            $info2 = Show-PieSpoofBanner -AdbPath "adb.exe" -Serial "UNIT01" -SkipTargetAssert
            $info2.PackageMgrSdk | Should -Be "<not found>"
            $info2.SpoofDetected | Should -BeFalse
        }

        It "persists banner and Database versions snippet to OutputFile when specified" {
            Mock Write-Host {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                $out = switch -Wildcard ($Command) {
                    "getprop ro.product.model"       { "YT5760B" }
                    "getprop ro.build.version.sdk"   { "29" }
                    "*dumpsys package | head -n 25*" { "Database versions:`n  sdkVersion=28`n" }
                    default                          { "val" }
                }
                return (Get-MockAdbResult -StdOut $out)
            }
            $outPath = Join-Path $TestDrive "banner\device-identity.txt"
            [void](Show-PieSpoofBanner -AdbPath "adb.exe" -Serial "UNIT01" -OutputFile $outPath -SkipTargetAssert)
            Test-Path -LiteralPath $outPath -PathType Leaf | Should -BeTrue
            $content = Get-Content -LiteralPath $outPath -Raw -Encoding UTF8
            $content | Should -Match "SPOOF DETECTED"
            $content | Should -Match "sdkVersion=28"
        }
    }
}

Describe "Group 3: bench-common.ps1 process liveness, binary screenshot, and UI dump interactions" {
    Context "Test-DeviceProcessAlive" {
        It "returns multi-PID alive result via pidof with POSIX-quoted process name" {
            Mock Invoke-AdbShell {
                return (Get-MockAdbResult -StdOut "1420 1488`n")
            }
            $st = Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "UNIT01" -ProcessName "com.bumblebee.remindeasy:navBar"
            $st.Alive | Should -BeTrue
            $st.Via | Should -Be "pidof"
            $st.Pids | Should -Be @("1420", "1488")
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter {
                $Command -eq "pidof 'com.bumblebee.remindeasy:navBar'"
            }
        }

        It "ignores non-numeric pidof garbage and falls back to ps -A" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "pidof *") { return (Get-MockAdbResult -ExitCode 0 -StdOut "pidof: not found`n") }
                if ($Command -eq "ps -A") {
                    $out = "USER PID PPID VSZ RSS WCHAN ADDR S NAME`nu0_a88 4321 600 1000 500 0 0 S tools.hulauncher`n"
                    return (Get-MockAdbResult -StdOut $out)
                }
                return (Get-MockAdbResult -StdOut "")
            }
            $st = Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "UNIT01" -ProcessName "tools.hulauncher"
            $st.Alive | Should -BeTrue
            $st.Via | Should -Be "ps-A"
            $st.Pids | Should -Be @("4321")
        }

        It "matches exact last column in ps -A avoiding substring false-positives" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "pidof *") { return (Get-MockAdbResult -ExitCode 1 -StdOut "") }
                if ($Command -eq "ps -A") {
                    $out = "USER PID PPID NAME`nu0_a88 5001 600 tools.hulauncher.extra`nu0_a88 5002 600 tools.hulauncher:remote`n"
                    return (Get-MockAdbResult -StdOut $out)
                }
                return (Get-MockAdbResult -StdOut "")
            }
            $st = Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "UNIT01" -ProcessName "tools.hulauncher"
            $st.Alive | Should -BeFalse
            $st.Pids | Should -HaveCount 0
        }

        It "falls back from failing ps -A to legacy ps and extracts PID" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "pidof *") { return (Get-MockAdbResult -ExitCode 1 -StdOut "") }
                if ($Command -eq "ps -A") { return (Get-MockAdbResult -ExitCode 1 -StdErr "bad option -A") }
                if ($Command -eq "ps") {
                    return (Get-MockAdbResult -StdOut "USER PID NAME`nu0_a10 7777 com.acloud.stub.extradio`n")
                }
                return (Get-MockAdbResult -StdOut "")
            }
            $st = Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "UNIT01" -ProcessName "com.acloud.stub.extradio"
            $st.Alive | Should -BeTrue
            $st.Pids | Should -Be @("7777")
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "ps" }
        }

        It "returns Alive=false when process is dead across pidof, ps -A, and ps" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "pidof *") { return (Get-MockAdbResult -ExitCode 1) }
                return (Get-MockAdbResult -StdOut "USER PID NAME`nroot 1 init`n")
            }
            $st = Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "UNIT01" -ProcessName "com.dead.app"
            $st.Alive | Should -BeFalse
            $st.Pids | Should -HaveCount 0
        }
    }

    Context "Save-BinarySafeScreenshot" {
        It "validates PNG magic header on >=64B pulled file and deletes remote temp PNG in finally" {
            $dst = Join-Path $TestDrive "shots\ok\screen.png"
            Mock Invoke-AdbShell { return (Get-MockAdbResult) }
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") {
                    [System.IO.File]::WriteAllBytes($Arguments[2], (Get-ValidPngBuffer -TotalLength 128))
                }
                return (Get-MockAdbResult)
            }
            $res = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath $dst
            $res.Success | Should -BeTrue
            $res.SizeBytes | Should -Be 128
            $res.Error | Should -Be ""
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "rm -f '/data/local/tmp/bench_screen.png'" }
        }

        It "rejects pulled screenshot with corrupt non-PNG header bytes and still runs remote rm -f" {
            $dst = Join-Path $TestDrive "shots\corrupt.png"
            Mock Invoke-AdbShell { return (Get-MockAdbResult) }
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") {
                    $bad = New-Object byte[] 128
                    $bad[0] = 0xFF; $bad[1] = 0xD8
                    [System.IO.File]::WriteAllBytes($Arguments[2], $bad)
                }
                return (Get-MockAdbResult)
            }
            $res = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath $dst
            $res.Success | Should -BeFalse
            $res.Error | Should -Match "PNG magic header"
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -like "rm -f *" }
        }

        It "rejects tiny (<64 bytes) PNG files even when magic header is valid" {
            $dst = Join-Path $TestDrive "shots\tiny.png"
            Mock Invoke-AdbShell { return (Get-MockAdbResult) }
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") {
                    [System.IO.File]::WriteAllBytes($Arguments[2], (Get-ValidPngBuffer -TotalLength 32))
                }
                return (Get-MockAdbResult)
            }
            $res = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath $dst
            $res.Success | Should -BeFalse
            $res.Error | Should -Match "unexpectedly small"
        }

        It "reports missing file when adb pull leaves no local artifact" {
            $dst = Join-Path $TestDrive "shots\missing.png"
            Mock Invoke-AdbShell { return (Get-MockAdbResult) }
            Mock Invoke-Adb { return (Get-MockAdbResult) }
            $res = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath $dst
            $res.Success | Should -BeFalse
            $res.SizeBytes | Should -Be 0
            $res.Error | Should -Match "not found after adb pull"
        }

        It "catches screencap exceptions and still executes remote cleanup in finally" {
            $dst = Join-Path $TestDrive "shots\exc.png"
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "screencap *") { throw "ADB_SCREENCAP_CRASH" }
                return (Get-MockAdbResult)
            }
            $res = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath $dst
            $res.Success | Should -BeFalse
            $res.Error | Should -Match "ADB_SCREENCAP_CRASH"
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "rm -f '/data/local/tmp/bench_screen.png'" }
        }
    }

    Context "Save-UiDumpNonFatal" {
        It "captures valid XML on attempt 1, cleans remote file, and always saves activity-top fallback" {
            $xmlDst = Join-Path $TestDrive "uidump1\window_dump.xml"
            $topDst = Join-Path $TestDrive "uidump1\activity-top.txt"
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $xmlDst) | Out-Null
            Mock Start-Sleep {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -eq "dumpsys activity top") { return (Get-MockAdbResult -StdOut "ACTIVITY tools.hulauncher/.MainActivity`n") }
                return (Get-MockAdbResult -StdOut "UI hierchary dumped to: /data/local/tmp/bench_window_dump.xml`n")
            }
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") {
                    Save-Utf8File -Path $Arguments[2] -Content "<hierarchy rotation='0'><node text='DriveDeck'/></hierarchy>"
                }
                return (Get-MockAdbResult)
            }
            $res = Save-UiDumpNonFatal -AdbPath "adb.exe" -Serial "UNIT01" -XmlDestinationPath $xmlDst -ActivityTopFallbackPath $topDst
            $res.XmlCaptured | Should -BeTrue
            $res.Warning | Should -Be ""
            Test-Path -LiteralPath $topDst -PathType Leaf | Should -BeTrue
            Should -Invoke Start-Sleep -Times 0 -Exactly
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -like "rm -f *" }
        }

        It "retries once after attempt 1 ERROR and succeeds on attempt 2" {
            $xmlDst = Join-Path $TestDrive "uidump2\window_dump.xml"
            $topDst = Join-Path $TestDrive "uidump2\activity-top.txt"
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $xmlDst) | Out-Null
            $script:UiDumpAttemptCount = 0
            Mock Start-Sleep {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "uiautomator dump *") {
                    $script:UiDumpAttemptCount++
                    if ($script:UiDumpAttemptCount -eq 1) {
                        return (Get-MockAdbResult -ExitCode 0 -StdOut "ERROR: could not get idle state.")
                    }
                    return (Get-MockAdbResult -ExitCode 0 -StdOut "UI hierchary dumped")
                }
                if ($Command -eq "dumpsys activity top") { return (Get-MockAdbResult -StdOut "TOP OK`n") }
                return (Get-MockAdbResult)
            }
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") {
                    Save-Utf8File -Path $Arguments[2] -Content "<hierarchy><node text='Attempt2Success'/></hierarchy>"
                }
                return (Get-MockAdbResult)
            }
            $res = Save-UiDumpNonFatal -AdbPath "adb.exe" -Serial "UNIT01" -XmlDestinationPath $xmlDst -ActivityTopFallbackPath $topDst
            $res.XmlCaptured | Should -BeTrue
            $script:UiDumpAttemptCount | Should -Be 2
            Should -Invoke Start-Sleep -Times 1 -Exactly
        }

        It "stays non-fatal when both uiautomator attempts fail and saves activity-top fallback" {
            $xmlDst = Join-Path $TestDrive "uidump3\window_dump.xml"
            $topDst = Join-Path $TestDrive "uidump3\activity-top.txt"
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $xmlDst) | Out-Null
            Mock Start-Sleep {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "uiautomator dump *") { return (Get-MockAdbResult -ExitCode 0 -StdOut "ERROR: null root node returned by UiTestAutomationBridge.") }
                if ($Command -eq "dumpsys activity top") { return (Get-MockAdbResult -StdOut "FALLBACK_TOP_ACTIVITY`n") }
                return (Get-MockAdbResult)
            }
            $res = Save-UiDumpNonFatal -AdbPath "adb.exe" -Serial "UNIT01" -XmlDestinationPath $xmlDst -ActivityTopFallbackPath $topDst
            $res.XmlCaptured | Should -BeFalse
            $res.Warning | Should -Match "Attempt 2:.*null root node"
            (Get-Content -LiteralPath $topDst -Raw -Encoding UTF8) | Should -Match "FALLBACK_TOP_ACTIVITY"
            Should -Invoke Invoke-AdbShell -Times 2 -Exactly -ParameterFilter { $Command -like "rm -f *" }
        }

        It "rejects tiny <=32 byte XML pulls and records adb pull warning" {
            $xmlDst = Join-Path $TestDrive "uidump4\window_dump.xml"
            $topDst = Join-Path $TestDrive "uidump4\activity-top.txt"
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $xmlDst) | Out-Null
            Mock Start-Sleep {}
            Mock Invoke-AdbShell { return (Get-MockAdbResult -StdOut "dumped") }
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") { Save-Utf8File -Path $Arguments[2] -Content "<x/>" }
                return (Get-MockAdbResult -StdOut "1 file pulled")
            }
            $res = Save-UiDumpNonFatal -AdbPath "adb.exe" -Serial "UNIT01" -XmlDestinationPath $xmlDst -ActivityTopFallbackPath $topDst
            $res.XmlCaptured | Should -BeFalse
            $res.Warning | Should -Match "adb pull failed"
        }

        It "recovers cleanly when uiautomator dump throws an exception" {
            $xmlDst = Join-Path $TestDrive "uidump5\window_dump.xml"
            $topDst = Join-Path $TestDrive "uidump5\activity-top.txt"
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $xmlDst) | Out-Null
            Mock Start-Sleep {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "uiautomator dump *") { throw "ADB_TIMEOUT_DUMP" }
                if ($Command -eq "dumpsys activity top") { return (Get-MockAdbResult -StdOut "TOP_AFTER_EXC`n") }
                return (Get-MockAdbResult)
            }
            $res = Save-UiDumpNonFatal -AdbPath "adb.exe" -Serial "UNIT01" -XmlDestinationPath $xmlDst -ActivityTopFallbackPath $topDst
            $res.XmlCaptured | Should -BeFalse
            $res.Warning | Should -Match "ADB_TIMEOUT_DUMP"
            (Get-Content -LiteralPath $topDst -Raw -Encoding UTF8) | Should -Match "TOP_AFTER_EXC"
        }

        It "POSIX-single-quotes custom RemoteXmlPath containing spaces or single quotes" {
            $xmlDst = Join-Path $TestDrive "uidump6\window_dump.xml"
            $topDst = Join-Path $TestDrive "uidump6\activity-top.txt"
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $xmlDst) | Out-Null
            Mock Start-Sleep {}
            Mock Invoke-AdbShell { return (Get-MockAdbResult -StdOut "dumped") }
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") { Save-Utf8File -Path $Arguments[2] -Content "<hierarchy><node text='CustomPathOk'/></hierarchy>" }
                return (Get-MockAdbResult)
            }
            $res = Save-UiDumpNonFatal -AdbPath "adb.exe" -Serial "UNIT01" -XmlDestinationPath $xmlDst -ActivityTopFallbackPath $topDst -RemoteXmlPath "/data/local/tmp/o'b.xml"
            $res.XmlCaptured | Should -BeTrue
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "uiautomator dump '/data/local/tmp/o'\''b.xml'" }
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "rm -f '/data/local/tmp/o'\''b.xml'" }
        }
    }
}

Describe "Group 4: 01-backup.ps1 and 02-install-and-smoke.ps1 helper interactions" {
    Context "Resolve-PmPathFromOutput" {
        It "prioritizes base.apk regardless of split-APK order" {
            $lines = @(
                "package:/data/app/tools.hulauncher-1/split_config.armeabi_v7a.apk",
                "package:/data/app/tools.hulauncher-1/base.apk",
                "package:/data/app/tools.hulauncher-1/split_config.ru.apk"
            )
            Resolve-PmPathFromOutput -Lines $lines | Should -Be "/data/app/tools.hulauncher-1/base.apk"
        }

        It "returns first non-base APK path for single-APK OEM system apps" {
            $lines = @("package:/system/priv-app/QuickBootManager/QuickBootManager.apk")
            Resolve-PmPathFromOutput -Lines $lines | Should -Be "/system/priv-app/QuickBootManager/QuickBootManager.apk"
        }

        It "ignores blank lines, null items, warning noise, and empty package prefixes" {
            $lines = @($null, "", "   ", "WARNING: linker", "package:", "package:   ", "  package:/vendor/app/Radio/Radio.apk  ")
            Resolve-PmPathFromOutput -Lines $lines | Should -Be "/vendor/app/Radio/Radio.apk"
        }

        It "returns empty string for null, empty collection, or noise-only output" {
            Resolve-PmPathFromOutput -Lines $null | Should -Be ""
            Resolve-PmPathFromOutput -Lines @() | Should -Be ""
            Resolve-PmPathFromOutput -Lines @("Error: unknown package", "package:   ") | Should -Be ""
        }

        It "handles exact leaf base.apk without leading slash cleanly" {
            Resolve-PmPathFromOutput -Lines @("package:split.apk", "package:base.apk") | Should -Be "base.apk"
        }
    }

    Context "Format-SnapshotFileContent" {
        It "returns raw StdOut verbatim when ExitCode is 0" {
            $res = [PSCustomObject]@{ ExitCode = 0; StdOut = "line1`nline2`n"; StdErr = "ignored warning" }
            Format-SnapshotFileContent -Result $res -Command "getprop" | Should -BeExactly "line1`nline2`n"
        }

        It "inserts newline before STDERR footer when non-zero StdOut lacks trailing LF" {
            $res = [PSCustomObject]@{ ExitCode = 2; StdOut = "partial"; StdErr = "boom`n" }
            $txt = Format-SnapshotFileContent -Result $res -Command "dumpsys meminfo"
            $txt | Should -BeExactly "partial`n--- STDERR (exit 2) ---`nboom`n"
        }

        It "avoids double newline when non-zero StdOut already ends with LF" {
            $res = [PSCustomObject]@{ ExitCode = 1; StdOut = "partial`n"; StdErr = "err`n" }
            $txt = Format-SnapshotFileContent -Result $res -Command "dumpsys appops"
            $txt | Should -BeExactly "partial`n--- STDERR (exit 1) ---`nerr`n"
        }

        It "formats stderr-only failure cleanly when StdOut is null or empty" {
            $res = [PSCustomObject]@{ ExitCode = 127; StdOut = $null; StdErr = "not found`n" }
            $txt = Format-SnapshotFileContent -Result $res -Command "badcmd"
            $txt | Should -BeExactly "--- STDERR (exit 127) ---`nnot found`n"
        }

        It "emits diagnostic comment when non-zero exit produces neither stdout nor stderr" {
            $res = [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "" }
            $txt = Format-SnapshotFileContent -Result $res -Command "dumpsys location"
            $txt | Should -BeExactly "# Command 'dumpsys location' exited with code 1 and produced no output.`n"
        }
    }

    Context "Find-LatestBackupInfo" {
        It "returns null when BackupsRoot is missing or contains no valid backup directories" {
            Find-LatestBackupInfo -BackupsRoot (Join-Path $TestDrive "no-such-backups") | Should -BeNullOrEmpty
            $emptyRoot = Join-Path $TestDrive "empty-backups"
            New-Item -ItemType Directory -Force -Path $emptyRoot | Out-Null
            Find-LatestBackupInfo -BackupsRoot $emptyRoot | Should -BeNullOrEmpty
        }

        It "picks newest yyyyMMdd-HHmmss directory while ignoring non-timestamped and manifest-less dirs" {
            $root = Join-Path $TestDrive "bk-sort"
            $old = Join-Path $root "20261120-080000"
            $newest = Join-Path $root "20261128-140000"
            $noManifest = Join-Path $root "20261129-235959"
            $junk = Join-Path $root "notes-dir"
            New-Item -ItemType Directory -Force -Path $old, $newest, $noManifest, $junk | Out-Null
            Save-Utf8File -Path (Join-Path $old "backup-manifest.json") -Content '{"serial":"UNIT_A"}'
            Save-Utf8File -Path (Join-Path $newest "backup-manifest.json") -Content '{"serial":"UNIT_A"}'

            $info = Find-LatestBackupInfo -BackupsRoot $root
            $info.Directory | Should -Be $newest
        }

        It "filters by DeviceSerial while safely skipping corrupt manifest JSON" {
            $root = Join-Path $TestDrive "bk-serial"
            $bCorrupt = Join-Path $root "20261128-150000"
            $bOther = Join-Path $root "20261128-140000"
            $bMatch = Join-Path $root "20261128-130000"
            New-Item -ItemType Directory -Force -Path $bCorrupt, $bOther, $bMatch | Out-Null
            Save-Utf8File -Path (Join-Path $bCorrupt "backup-manifest.json") -Content '{corrupt json'
            Save-Utf8File -Path (Join-Path $bOther "backup-manifest.json") -Content '{"serial":"OTHER_UNIT"}'
            Save-Utf8File -Path (Join-Path $bMatch "backup-manifest.json") -Content '{"serial":"TARGET_UNIT"}'

            $info = Find-LatestBackupInfo -BackupsRoot $root -DeviceSerial " TARGET_UNIT "
            $info | Should -Not -BeNullOrEmpty
            $info.Directory | Should -Be $bMatch
            Find-LatestBackupInfo -BackupsRoot $root -DeviceSerial "ABSENT_UNIT" | Should -BeNullOrEmpty
        }

        It "resolves valid third-party SavedHome and PrevApk while rejecting self-pointing tools.hulauncher" {
            $root1 = Join-Path $TestDrive "bk-home-ok"
            $d1 = Join-Path $root1 "20261128-100000"
            New-Item -ItemType Directory -Force -Path $d1 | Out-Null
            Save-Utf8File -Path (Join-Path $d1 "backup-manifest.json") -Content '{"serial":"U1"}'
            Save-Utf8File -Path (Join-Path $d1 "prev-launcher.apk") -Content "PK"
            Save-Utf8File -Path (Join-Path $d1 "home-resolver.txt") -Content "priority=0 preferredOrder=0`ncom.android.launcher/com.xyauto.common.activity.MainActivity`n"
            $ok = Find-LatestBackupInfo -BackupsRoot $root1 -DeviceSerial "U1"
            $ok.PrevApk | Should -Be (Join-Path $d1 "prev-launcher.apk")
            $ok.SavedHome | Should -Be "com.android.launcher/com.xyauto.common.activity.MainActivity"

            $root2 = Join-Path $TestDrive "bk-home-self"
            $d2 = Join-Path $root2 "20261128-100000"
            New-Item -ItemType Directory -Force -Path $d2 | Out-Null
            Save-Utf8File -Path (Join-Path $d2 "backup-manifest.json") -Content '{"serial":"U1"}'
            Save-Utf8File -Path (Join-Path $d2 "home-resolver.txt") -Content "tools.hulauncher/.MainActivity`n"
            $self = Find-LatestBackupInfo -BackupsRoot $root2 -DeviceSerial "U1"
            $self.PrevApk | Should -Be ""
            $self.SavedHome | Should -Be ""
        }
    }
}

Describe "Group 5: 03-debloat.ps1 meminfo, rollback discovery, lockdown, settings, whitelist, and PSS" {
    Context "Get-MeminfoRamSummaryLines" {
        It "extracts trimmed Total/Free/Used/Lost/ZRAM summary lines while preserving RawLines" {
            Mock Invoke-AdbShell {
                $out = "Applications Memory Usage (in Kilobytes):`n  Total RAM: 1,980,000K`n  Free RAM: 512,000K`n  Used RAM: 1,200,000K`n  Lost RAM: 268,000K`n  ZRAM: 120,000K`n"
                return (Get-MockAdbResult -StdOut $out)
            }
            $res = Get-MeminfoRamSummaryLines -AdbPath "adb.exe" -Serial "UNIT01"
            $res.SummaryLines | Should -HaveCount 5
            $res.SummaryLines[0] | Should -Be "Total RAM: 1,980,000K"
            $res.SummaryLines[4] | Should -Be "ZRAM: 120,000K"
            $res.RawLines.Count | Should -Be 6
        }

        It "returns empty SummaryLines when dumpsys meminfo fails or returns empty" {
            Mock Invoke-AdbShell { return (Get-MockAdbResult -ExitCode 1 -StdErr "denied") }
            $res = Get-MeminfoRamSummaryLines -AdbPath "adb.exe" -Serial "UNIT01"
            $res.SummaryLines | Should -HaveCount 0
        }
    }

    Context "Find-PriorPackageRollbackManifests" {
        It "returns completed manifests with disabled packages and in_progress manifests with planned packages" {
            $dir = Join-Path $TestDrive "rb-find1"
            New-Item -ItemType Directory -Force -Path $dir | Out-Null
            $f1 = Join-Path $dir "debloat-rollback-1.json"
            $f2 = Join-Path $dir "debloat-rollback-2.json"
            $f3 = Join-Path $dir "debloat-rollback-3.json"
            Save-Utf8File -Path $f1 -Content '{"serial":"UNIT_X","status":"completed","packagesDisabledByScript":["com.xyauto.theme"]}'
            Save-Utf8File -Path $f2 -Content '{"serial":"UNIT_X","status":"in_progress","packagesDisabledByScript":[],"packagesPlannedToDisable":["com.example"]}'
            Save-Utf8File -Path $f3 -Content '{"serial":"UNIT_X","status":"completed","packagesDisabledByScript":[],"packagesPlannedToDisable":["com.example"]}'

            $files = @(Get-ChildItem -LiteralPath $dir -File | Sort-Object Name)
            $found = @(Find-PriorPackageRollbackManifests -ManifestFiles $files -DeviceSerial "UNIT_X")
            $found | Should -HaveCount 2
            $found | Should -Contain $f1
            $found | Should -Contain $f2
            $found | Should -Not -Contain $f3
        }

        It "filters strictly by DeviceSerial and returns matches across all serials when DeviceSerial is blank" {
            $dir = Join-Path $TestDrive "rb-find2"
            New-Item -ItemType Directory -Force -Path $dir | Out-Null
            $fa = Join-Path $dir "a.json"
            $fb = Join-Path $dir "b.json"
            Save-Utf8File -Path $fa -Content '{"serial":"UNIT_A","status":"completed","packagesDisabledByScript":["com.xyauto.theme"]}'
            Save-Utf8File -Path $fb -Content '{"serial":"UNIT_B","status":"completed","packagesDisabledByScript":["com.xyauto.theme"]}'
            $files = @(Get-ChildItem -LiteralPath $dir -File)

            @(Find-PriorPackageRollbackManifests -ManifestFiles $files -DeviceSerial "UNIT_A") | Should -Be @($fa)
            @(Find-PriorPackageRollbackManifests -ManifestFiles $files) | Should -HaveCount 2
        }

        It "skips corrupt JSON, empty files, non-object JSON arrays, and handles null input cleanly" {
            $dir = Join-Path $TestDrive "rb-find3"
            New-Item -ItemType Directory -Force -Path $dir | Out-Null
            Save-Utf8File -Path (Join-Path $dir "bad.json") -Content "{broken"
            Save-Utf8File -Path (Join-Path $dir "empty.json") -Content ""
            Save-Utf8File -Path (Join-Path $dir "arr.json") -Content '["not-an-object"]'
            $files = @(Get-ChildItem -LiteralPath $dir -File)

            @(Find-PriorPackageRollbackManifests -ManifestFiles $files -DeviceSerial "U1") | Should -HaveCount 0
            @(Find-PriorPackageRollbackManifests -ManifestFiles $null -DeviceSerial "U1") | Should -HaveCount 0
        }
    }

    Context "Confirm-PackageSafeForBackgroundLockdown" {
        It "permits every package explicitly listed in BackgroundLockdownSpec" {
            foreach ($entry in $BackgroundLockdownSpec) {
                { Confirm-PackageSafeForBackgroundLockdown -PackageName $entry.Package } | Should -Not -Throw
            }
        }

        It "blocks protected apps with LOCKDOWN GUARD BLOCK and unlisted/case-mismatched apps with ALLOWLIST BLOCK" {
            { Confirm-PackageSafeForBackgroundLockdown -PackageName "ru.yandex.yandexmaps" } | Should -Throw "*LOCKDOWN GUARD BLOCK*"
            { Confirm-PackageSafeForBackgroundLockdown -PackageName "tools.hulauncher" } | Should -Throw "*LOCKDOWN GUARD BLOCK*"
            { Confirm-PackageSafeForBackgroundLockdown -PackageName "RU.VK.STORE" } | Should -Throw "*LOCKDOWN ALLOWLIST BLOCK*"
            { Confirm-PackageSafeForBackgroundLockdown -PackageName "com.unknown.pkg" } | Should -Throw "*LOCKDOWN ALLOWLIST BLOCK*"
        }
    }

    Context "Format-AndroidSettingPutCommand and Format-AndroidSettingDeleteCommand" {
        It "quotes keys and values safely across system, global, and secure namespaces" {
            Format-AndroidSettingPutCommand -Namespace "system" -Key "CURNAVIAPP" -Value "ru.yandex.yandexmaps" | Should -Be "settings put system 'CURNAVIAPP' 'ru.yandex.yandexmaps'"
            Format-AndroidSettingPutCommand -Namespace "global" -Key "xy_ext_bootstart0" -Value "" | Should -Be "settings put global 'xy_ext_bootstart0' ''"
            Format-AndroidSettingPutCommand -Namespace "secure" -Key "a'b;`$()" -Value "v'1|2" | Should -Be "settings put secure 'a'\''b;`$()' 'v'\''1|2'"
            Format-AndroidSettingDeleteCommand -Namespace "system" -Key "k'1" | Should -Be "settings delete system 'k'\''1'"
            Format-AndroidSettingDeleteCommand -Namespace "secure" -Key "spell_checker_enabled" | Should -Be "settings delete secure 'spell_checker_enabled'"
        }

        It "rejects invalid namespaces via ValidateSet" {
            { Format-AndroidSettingPutCommand -Namespace "invalid" -Key "k" -Value "v" } | Should -Throw
            { Format-AndroidSettingDeleteCommand -Namespace "vendor" -Key "k" } | Should -Throw
        }
    }

    Context "Test-PackageInDeviceIdleWhitelist" {
        It "recognizes user, system, and system-excidle whitelist scopes" {
            $lines = @(
                "system,com.google.android.gms,10007",
                "system-excidle,com.android.shell,2000",
                "user,ru.vk.store,10104"
            )
            (Test-PackageInDeviceIdleWhitelist -Lines $lines -PackageName "com.google.android.gms").Scope | Should -Be "system"
            (Test-PackageInDeviceIdleWhitelist -Lines $lines -PackageName "com.android.shell").Scope | Should -Be "system-excidle"
            $u = Test-PackageInDeviceIdleWhitelist -Lines $lines -PackageName "ru.vk.store"
            $u.InWhitelist | Should -BeTrue
            $u.Scope | Should -Be "user"
        }

        It "avoids prefix-substring false positives and handles null or empty input" {
            $lines = @("user,ru.vk.store.beta,10105", "", "   ")
            $miss = Test-PackageInDeviceIdleWhitelist -Lines $lines -PackageName "ru.vk.store"
            $miss.InWhitelist | Should -BeFalse
            $miss.Scope | Should -Be "none"
            (Test-PackageInDeviceIdleWhitelist -Lines $null -PackageName "ru.vk.store").InWhitelist | Should -BeFalse
            (Test-PackageInDeviceIdleWhitelist -Lines @() -PackageName "ru.vk.store").InWhitelist | Should -BeFalse
        }
    }

    Context "Get-LivePssByPackage" {
        It "aggregates multi-process suffixes with comma, space, and NBSP thousands separators" {
            $nbsp = [char]0x00A0
            $lines = @(
                "Total PSS by process:",
                "   12,500K: com.example.app:bg (pid 201)",
                ("   37" + $nbsp + "500K: com.example.app:ui (pid 202)"),
                "   5 000K: com.other.svc (pid 203)"
            )
            $pss = Get-LivePssByPackage -MeminfoLines $lines
            $pss["com.example.app"] | Should -Be 50000
            $pss["com.other.svc"] | Should -Be 5000
        }

        It "deduplicates identical PIDs appearing twice in the process list" {
            $lines = @(
                "Total PSS by process:",
                "   15,000K: com.xyauto.theme (pid 301)",
                "   15,000K: com.xyauto.theme (pid 301)"
            )
            $pss = Get-LivePssByPackage -MeminfoLines $lines
            $pss["com.xyauto.theme"] | Should -Be 15000
        }

        It "stops aggregation at OOM adjustment, category, and Total RAM boundaries" {
            $lines = @(
                "Total PSS by process:",
                "   10,000K: com.xyauto.theme (pid 401)",
                "Total PSS by category:",
                "   90,000K: com.xyauto.theme (pid 402)",
                "Total RAM: 2,000,000K"
            )
            $pss = Get-LivePssByPackage -MeminfoLines $lines
            $pss["com.xyauto.theme"] | Should -Be 10000
        }

        It "returns an empty hashtable for empty or unrelated meminfo input" {
            $pss = Get-LivePssByPackage -MeminfoLines @()
            $pss.Count | Should -Be 0
            (Get-LivePssByPackage -MeminfoLines @("No process data")).Count | Should -Be 0
        }
    }
}

Describe "Group 6: 04-diag-and-hotfix.ps1 helpers, AST contract, and zero-leak verification" {
    Context "Get-GalaRadioTeardownCommandList" {
        It "returns exact 2 package-scoped teardown commands targeting com.acloud.stub.extradio" {
            $cmds = @(Get-GalaRadioTeardownCommandList)
            $cmds | Should -HaveCount 2
            $cmds[0] | Should -Be "am broadcast -p com.acloud.stub.extradio -a com.acloud.intent.android.MAINUI_UPDATE --esa extras 'KillAppSync,,?com.acloud.stub.extradio?'"
            $cmds[1] | Should -Be "am broadcast -p com.acloud.stub.extradio -a xy.fmradio.quit"
        }

        It "keeps question-mark globs inside POSIX single quotes" {
            $cmds = @(Get-GalaRadioTeardownCommandList)
            $cmds[0] | Should -Match "'KillAppSync,,\?com\.acloud\.stub\.extradio\?'"
        }
    }

    Context "Format-BenchStatsSummary" {
        It "formats single-value arrays cleanly with InvariantCulture dot decimal" {
            Format-BenchStatsSummary -Label "TotalTime" -Values @(712) | Should -Be "TotalTime stats (n=1): min=712 ms, avg=712.0 ms, max=712 ms"
        }

        It "formats fractional multi-sample averages with dot decimal and preserves label padding" {
            $s = Format-BenchStatsSummary -Label "WaitTime " -Values @(600, 601, 601)
            $s | Should -Be "WaitTime  stats (n=3): min=600 ms, avg=600.7 ms, max=601 ms"
            $s | Should -Not -Match '\d,\d'
        }

        It "handles zero and large millisecond samples accurately" {
            Format-BenchStatsSummary -Label "Cold" -Values @(0, 10000) | Should -Be "Cold stats (n=2): min=0 ms, avg=5000.0 ms, max=10000 ms"
        }
    }

    Context "Select-BluetoothManagerEnableLog" {
        It "returns empty array for null or empty input" {
            @(Select-BluetoothManagerEnableLog -Lines $null) | Should -HaveCount 0
            @(Select-BluetoothManagerEnableLog -Lines @()) | Should -HaveCount 0
        }

        It "stops cleanly before AdapterProperties including indented headers" {
            $lines = @("Bluetooth Status", "  enabled: true", "  AdapterProperties", "  Name: CarBT")
            $sel = @(Select-BluetoothManagerEnableLog -Lines $lines)
            $sel | Should -Be @("Bluetooth Status", "  enabled: true")
        }

        It "enforces MaxLines cap strictly and preserves full list when under cap" {
            $lines = @("L1", "L2", "L3", "L4", "L5")
            @(Select-BluetoothManagerEnableLog -Lines $lines -MaxLines 3) | Should -Be @("L1", "L2", "L3")
            @(Select-BluetoothManagerEnableLog -Lines $lines -MaxLines 10) | Should -Be $lines
        }
    }

    Context "Full-suite AST integrity and zero-leak check across all 7 bench scripts" {
        It "parses all 7 tools/bench/*.ps1 files with 0 AST errors and verifies Invoke-GalaRadioServiceCmd FGS-first contract" {
            $allScripts = @(
                "bench-common.ps1",
                "01-backup.ps1",
                "02-install-and-smoke.ps1",
                "03-debloat.ps1",
                "04-diag-and-hotfix.ps1",
                "Bench.Tests.ps1",
                "Bench.Interactions.Tests.ps1"
            )
            foreach ($name in $allScripts) {
                $full = Join-Path $script:BenchRootDir $name
                Test-Path -LiteralPath $full -PathType Leaf | Should -BeTrue
                $tokens = $null
                $errors = $null
                $ast = [System.Management.Automation.Language.Parser]::ParseFile($full, [ref]$tokens, [ref]$errors)
                @($errors) | Should -HaveCount 0 -Because ("AST parse error in {0}" -f $name)
                if ($name -eq "04-diag-and-hotfix.ps1") {
                    $fnAst = $ast.Find({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq "Invoke-GalaRadioServiceCmd" }, $true)
                    $fnAst | Should -Not -BeNullOrEmpty
                    $fnText = $fnAst.Extent.Text
                    $fnText | Should -Match "am start-foreground-service"
                    $fnText | Should -Match "am startservice"
                }
            }
        }

        It "contains zero personal paths, serials, MAC addresses, or sibling repo leaks across all 7 scripts" {
            $allScripts = @(
                "bench-common.ps1",
                "01-backup.ps1",
                "02-install-and-smoke.ps1",
                "03-debloat.ps1",
                "04-diag-and-hotfix.ps1",
                "Bench.Tests.ps1",
                "Bench.Interactions.Tests.ps1"
            )
            $leakPatterns = @(
                ("8PSSNF" + "WKTWQOWCY5"),
                ("66:1E:11:" + "10:D4:43"),
                ("192." + "168."),
                ("Users" + "\" + "Will"),
                ("intelligent" + "-bell")
            )
            foreach ($name in $allScripts) {
                $full = Join-Path $script:BenchRootDir $name
                $rawText = Get-Content -LiteralPath $full -Raw -Encoding UTF8
                foreach ($pat in $leakPatterns) {
                    $rawText | Should -Not -Match ([regex]::Escape($pat)) -Because ("Leak pattern matched in {0}" -f $name)
                }
            }
        }
    }
}
