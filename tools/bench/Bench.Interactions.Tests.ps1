<#
.SYNOPSIS
    Offline (0 ADB) Pester 5+/6+ interaction test suite covering previously untested and
    thin-tested functions across bench-common.ps1, 01-backup.ps1, 02-install-and-smoke.ps1,
    03-debloat.ps1, and 04-diag-and-hotfix.ps1 (8 interaction groups, 111 It blocks).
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
        [Array]::Copy($magic, 0, $buf, 0, [Math]::Min($magic.Length, $TotalLength))
        if ($TotalLength -ge 45) {
            $ihdr = [byte[]]@(0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52)
            $iend = [byte[]]@(0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE, 0x42, 0x60, 0x82)
            [Array]::Copy($ihdr, 0, $buf, 8, $ihdr.Length)
            [Array]::Copy($iend, 0, $buf, $TotalLength - 12, $iend.Length)
        }
        return , $buf
    }

    function Get-BlockedTvBoxIp {
        return "203.0.113.44"
    }

    function ConvertFrom-WinArgCrtOracle {
        param([Parameter(Mandatory = $true)][string]$CommandLine)
        $argv = New-Object System.Collections.Generic.List[string]
        $len = $CommandLine.Length; $i = 0
        while ($i -lt $len) {
            while ($i -lt $len -and ($CommandLine[$i] -eq ' ' -or $CommandLine[$i] -eq "`t")) { $i++ }
            if ($i -ge $len) { break }
            $sb = New-Object System.Text.StringBuilder; $inQ = $false
            while ($i -lt $len) {
                $ch = $CommandLine[$i]
                if ((-not $inQ) -and ($ch -eq ' ' -or $ch -eq "`t")) { break }
                if ($ch -eq '\') {
                    $bs = 0; while ($i -lt $len -and $CommandLine[$i] -eq '\') { $bs++; $i++ }
                    if ($i -lt $len -and $CommandLine[$i] -eq '"') {
                        $half = [int][Math]::Floor($bs / 2); if ($half -gt 0) { [void]$sb.Append('\', $half) }
                        if (($bs % 2) -eq 1) { [void]$sb.Append('"') } else { $inQ = -not $inQ }; $i++
                    } else { [void]$sb.Append('\', $bs) }
                } elseif ($ch -eq '"') {
                    if ($inQ -and ($i + 1) -lt $len -and $CommandLine[$i + 1] -eq '"') { [void]$sb.Append('"'); $i += 2 }
                    else { $inQ = -not $inQ; $i++ }
                } else { [void]$sb.Append($ch); $i++ }
            }
            $argv.Add($sb.ToString())
        }
        return , $argv.ToArray()
    }

    function Get-InteractionValidBackupDir {
        param(
            [Parameter(Mandatory = $true)][string]$BackupsRoot,
            [Parameter(Mandatory = $true)][string]$FolderName,
            [Parameter(Mandatory = $true)][string]$Serial
        )
        $dir = Join-Path $BackupsRoot $FolderName
        [System.IO.Directory]::CreateDirectory($dir) | Out-Null
        foreach ($cf in @("home-resolver.txt", "default-input-method.txt", "packages-f-u.txt", "packages-enabled.txt", "packages-disabled.txt", "settings-system.txt", "settings-global.txt", "settings-secure.txt")) {
            Save-Utf8File -Path (Join-Path $dir $cf) -Content "ok`n"
        }
        Save-Utf8File -Path (Join-Path $dir "backup-manifest.json") -Content ('{"schemaVersion":1,"serial":"' + $Serial + '","prevLauncherInstalled":false,"backupComplete":true}')
        return $dir
    }

    function Get-InteractionHarness {
        param([Parameter(Mandatory = $true)][string]$HarnessRoot, [Parameter(Mandatory = $true)][string]$ScriptName, [Parameter(Mandatory = $true)][string]$DeviceSerial, [Parameter(Mandatory = $true)][string]$HandlerCode)
        if (Test-Path -LiteralPath $HarnessRoot) { Remove-Item -LiteralPath $HarnessRoot -Recurse -Force }
        $benchDir = Join-Path $HarnessRoot "tools\bench"; $backupsDir = Join-Path $benchDir "backups"; $logsDir = Join-Path $benchDir "logs"; $outDir = Join-Path $HarnessRoot "out"
        New-Item -ItemType Directory -Force -Path $benchDir, $backupsDir, $logsDir, $outDir | Out-Null
        $dstScript = Join-Path $benchDir $ScriptName
        Copy-Item -LiteralPath (Join-Path $script:BenchRootDir $ScriptName) -Destination $dstScript -Force
        $transcriptPath = Join-Path $HarnessRoot "transcript.jsonl"
        $realCommon = Join-Path $script:BenchRootDir "bench-common.ps1"
        $shim = @"
. '$($realCommon.Replace("'", "''"))'
`$script:HarnessTranscriptPath = '$($transcriptPath.Replace("'", "''"))'
`$script:HarnessBackupsRoot = '$($backupsDir.Replace("'", "''"))'
`$script:HarnessLogsRoot = '$($logsDir.Replace("'", "''"))'
`$script:HarnessOutDir = '$($outDir.Replace("'", "''"))'
`$script:HarnessSerial = '$($DeviceSerial.Replace("'", "''"))'
function Write-Host { param([Parameter(ValueFromRemainingArguments = `$true)][object[]]`$Ignored) `$null = `$Ignored }
function Write-Warning { param([Parameter(ValueFromRemainingArguments = `$true)][object[]]`$Ignored) `$null = `$Ignored }
function Start-Sleep { param([int]`$Seconds = 0, [int]`$Milliseconds = 0) `$null = `$Seconds, `$Milliseconds }
function Get-BenchPathSet { param([string]`$BenchDir = `$PSScriptRoot) `$null = `$BenchDir; return [PSCustomObject]@{ BenchDir = `$PSScriptRoot; RepoRoot = '$($HarnessRoot.Replace("'", "''"))'; BackupsRoot = `$script:HarnessBackupsRoot; LogsRoot = `$script:HarnessLogsRoot; DefaultApkPath = Join-Path `$script:HarnessOutDir "launcher.apk"; DefaultShaFile = Join-Path `$script:HarnessOutDir "apk-sha256.txt" } }
Set-Alias -Name Get-BenchPaths -Value Get-BenchPathSet
function Find-AdbExecutable { param([string]`$BenchDir = `$PSScriptRoot) `$null = `$BenchDir; return "mock-adb.exe" }
function Resolve-AdbDevice { param([string]`$AdbPath, [string]`$Serial = "") `$null = `$AdbPath; if (-not [string]::IsNullOrWhiteSpace(`$Serial)) { return `$Serial.Trim() }; return `$script:HarnessSerial }
function Show-PieSpoofBanner { param([string]`$AdbPath, [string]`$Serial, [string]`$OutputFile = "", [switch]`$SkipTargetAssert) `$null = `$AdbPath, `$OutputFile, `$SkipTargetAssert; return [PSCustomObject]@{ Serial = `$Serial; Model = "YT5760B"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"; VndkVersion = "28"; LowRam = "true"; PackageMgrSdk = "28"; SpoofDetected = `$true } }
function Add-HarnessTranscript { param([string]`$Kind, [string]`$Command) `$rec = [PSCustomObject]@{ kind = `$Kind; cmd = `$Command } | ConvertTo-Json -Compress; [System.IO.File]::AppendAllText(`$script:HarnessTranscriptPath, (`$rec + "`n"), (New-Object System.Text.UTF8Encoding(`$false))) }
$HandlerCode
"@
        Save-Utf8File -Path (Join-Path $benchDir "bench-common.ps1") -Content $shim
        return [PSCustomObject]@{ Root = $HarnessRoot; BenchDir = $benchDir; BackupsDir = $backupsDir; LogsDir = $logsDir; OutDir = $outDir; ScriptPath = $dstScript; TranscriptPath = $transcriptPath }
    }

    function Read-InteractionTranscript {
        param([Parameter(Mandatory = $true)][string]$TranscriptPath)
        if (-not (Test-Path -LiteralPath $TranscriptPath -PathType Leaf)) { return @() }
        $rows = @(Get-Content -LiteralPath $TranscriptPath -Encoding UTF8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
        return @($rows | ForEach-Object { $_ | ConvertFrom-Json })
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
            $cyrCity = [string]([char[]]@(0x041A, 0x0435, 0x043C, 0x0435, 0x0440, 0x043E, 0x0432, 0x043E))
            $cyrRadio = [string]([char[]]@(0x0420, 0x0430, 0x0434, 0x0438, 0x043E, 0x0020, 0x041C, 0x0430, 0x044F, 0x043A))
            $text = ("{0} 102.3`n{1}`n" -f $cyrCity, $cyrRadio)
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
            (Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "all") | Should -Be @("tools.hulauncher")
            (Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "enabled") | Should -Be @("tools.hulauncher")
            (Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "disabled") | Should -Be @("tools.hulauncher")
            (Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "uninstalled") | Should -Be @("tools.hulauncher")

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
            $pkgs = Get-DevicePackages -AdbPath "adb.exe" -Serial "UNIT01" -Filter "enabled"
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
                    "getprop *ro.build.id*"              { "PPR1" }
                    "getprop *ro.build.version.release*" { "9" }
                    "getprop *ro.build.version.sdk*"     { "28" }
                    "getprop *ro.vndk.version*"          { "28" }
                    "getprop *ro.product.model*"         { "YT5760B" }
                    "getprop *ro.config.low_ram*"        { "true" }
                    "getprop *ro.board.platform*"        { "ac8259" }
                    "*dumpsys package | head -n 25*"     { "Database versions:`n  Internal:`n    sdkVersion=28 databaseVersion=3`n" }
                    default                              { "" }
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
                    "getprop *ro.build.version.sdk*" { "29" }
                    "getprop *ro.product.model*"     { "YT5760B" }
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
                    "getprop *ro.build.version.sdk*" { "29" }
                    "getprop *ro.product.model*"     { "YT5760B" }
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
                if ($Command -like "getprop *ro.build.version.sdk*") { return (Get-MockAdbResult -StdOut "29") }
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
                    "getprop *ro.product.model*"     { "YT5760B" }
                    "getprop *ro.build.version.sdk*" { "29" }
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
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -like "rm -f '/data/local/tmp/bench_screen_*.png'" }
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
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -like "rm -f '/data/local/tmp/bench_screen_*.png'" }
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
            $prevFile = Join-Path $d1 "prev-launcher.apk"
            Save-Utf8File -Path $prevFile -Content "PK"
            $prevHash = (Get-FileHash -LiteralPath $prevFile -Algorithm SHA256).Hash.ToLowerInvariant()
            Save-Utf8File -Path (Join-Path $d1 "backup-manifest.json") -Content ('{"schemaVersion":1,"serial":"U1","prevLauncherInstalled":true,"prevLauncherPulled":true,"prevLauncherSha256":"' + $prevHash + '","backupComplete":true}')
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

        It "contains zero personal paths, LAN IPs, serials, MAC addresses, or sibling repo leaks across all 7 scripts" {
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

Describe "Group 7: Wave 2 safety blocks, IP normalization, quoting, atomic IO, StrictMode, and parsers" {
    Context "Theme 1: Direct Invoke-Adb and Show-PieSpoofBanner hard block (0 process spawns)" {
        It "hard-blocks forbidden target in Invoke-Adb via -Serial, -s, connect, pair, and ANDROID_SERIAL without spawning" {
            $blocked = Get-BlockedTvBoxIp; $fakeExe = Join-Path $TestDrive "never-spawned-adb.exe"
            $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS; $origAndroidSerial = $env:ANDROID_SERIAL
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $blocked
                { Invoke-Adb -AdbPath $fakeExe -Serial $blocked -Arguments @("shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
                { Invoke-Adb -AdbPath $fakeExe -Serial ($blocked + ":5555") -Arguments @("shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
                { Invoke-Adb -AdbPath $fakeExe -Arguments @("-s", ($blocked + ":5555"), "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
                { Invoke-Adb -AdbPath $fakeExe -Arguments @(("-s" + $blocked), "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
                { Invoke-Adb -AdbPath $fakeExe -Arguments @("connect", ($blocked + ":5555")) } | Should -Throw "*HARD SAFETY BLOCK*"
                { Invoke-Adb -AdbPath $fakeExe -Arguments @("pair", ($blocked + ":37123"), "123456") } | Should -Throw "*HARD SAFETY BLOCK*"
                $env:ANDROID_SERIAL = $blocked + ":5555"
                { Invoke-Adb -AdbPath $fakeExe -Arguments @("shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
            } finally {
                $env:ANDROID_SERIAL = $origAndroidSerial
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked
            }
        }

        It "hard-blocks forbidden target in Show-PieSpoofBanner even with -SkipTargetAssert before any getprop" {
            Mock Invoke-AdbShell { throw "MUST_NOT_CALL_ADB" }
            $blocked = Get-BlockedTvBoxIp
            $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $blocked
                { Show-PieSpoofBanner -AdbPath "adb.exe" -Serial $blocked -SkipTargetAssert } | Should -Throw "*HARD SAFETY BLOCK*"
                { Show-PieSpoofBanner -AdbPath "adb.exe" -Serial ($blocked + ":5555") -SkipTargetAssert } | Should -Throw "*HARD SAFETY BLOCK*"
            } finally {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked
            }
            Should -Invoke Invoke-AdbShell -Times 0 -Exactly
        }
    }

    Context "Theme 2: DRIVEDECK_BLOCKED_ADB_SERIALS multi-entry union and 10 normalized IP variants" {
        It "applies DRIVEDECK_BLOCKED_ADB_SERIALS multi-entry list case-insensitively and returns false when empty" {
            $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS; $tvIp = Get-BlockedTvBoxIp
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = "SERIAL_X, 203.0.113.9; $tvIp"
                foreach ($hit in @("SERIAL_X", "serial_x", "SERIAL_X:5555", "203.0.113.9", "203.0.113.9:5555", "[::ffff:203.0.113.9]:5555", $tvIp, ($tvIp + ":5555"))) {
                    Test-ForbiddenAdbSerial $hit | Should -BeTrue
                }
                Test-ForbiddenAdbSerial "203.0.113.10:5555" | Should -BeFalse
                Test-ForbiddenAdbSerial "YT5760BUSB01" | Should -BeFalse
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = ""
                Test-ForbiddenAdbSerial $tvIp | Should -BeFalse
            } finally { $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked }
        }

        It "blocks all 10 normalized IPv4/IPv6/octal/decimal/hex/int/tcp/trailing-dot variants while keeping .440 false" {
            $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS; $tvIp = Get-BlockedTvBoxIp
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $tvIp
                $variants = @("203.00.113.44:5555", "203.0.0161.054:5555", "203.0.28972:5555", "3405803820:5555", "0xcb00712c:5555", ("[::ffff:" + $tvIp + "]:5555"), "[::ffff:cb00:712c]:5555", ("::ffff:" + $tvIp), ("tcp:" + $tvIp + ":5555"), ($tvIp + ".:5555"))
                foreach ($v in $variants) { Test-ForbiddenAdbSerial $v | Should -BeTrue -Because ("Variant '{0}' resolves to blocked target" -f $v) }
                Test-ForbiddenAdbSerial "203.0.113.440:5555" | Should -BeFalse
            } finally { $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked }
        }
    }

    Context "Theme 3: Test-TcpAdbSerial and Resolve-AdbDevice IPv6/hostname/tcp/mDNS and blocked USB" {
        It "detects IPv6, hostname:port, tcp: prefix, and mDNS endpoints while leaving bare IPv4 false" {
            foreach ($net in @("[::1]:5555", "tv.local:5555", "tcp:203.0.113.5:5555", "adb-1234-xyz._adb-tls-connect._tcp", "adb-1234-xyz._adb-tls-pairing._tcp.", "unit._adb._tcp")) {
                Test-TcpAdbSerial $net | Should -BeTrue
            }
            Test-TcpAdbSerial "198.51.100.5" | Should -BeFalse
            Test-TcpAdbSerial "YT5760BUSB01" | Should -BeFalse
        }

        It "refuses auto-selection for IPv6, hostname, tcp:, and mDNS devices and names blocked-only USB serials" {
            foreach ($netDev in @("[::1]:5555", "tv.local:5555", "tcp:203.0.113.5:5555", "adb-1234-xyz._adb-tls-connect._tcp")) {
                $script:NetDevLine = "List of devices attached`n$netDev device product:tv`n"
                Mock Invoke-Adb { return (Get-MockAdbResult -StdOut $script:NetDevLine) }
                { Resolve-AdbDevice -AdbPath "adb.exe" } | Should -Throw "*Refusing to auto-select TCP ADB device*"
            }
            $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
            try {
                $env:DRIVEDECK_BLOCKED_ADB_SERIALS = "BLOCKED_USB_ONLY"
                Mock Invoke-Adb { return (Get-MockAdbResult -StdOut "List of devices attached`nBLOCKED_USB_ONLY device usb:1-1`n") }
                { Resolve-AdbDevice -AdbPath "adb.exe" } | Should -Throw "*HARD SAFETY BLOCK*BLOCKED_USB_ONLY*"
            } finally { $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked }
        }
    }

    Context "Theme 4: Format-WinArg backslash-before-LF and NUL rejection" {
        It "round-trips backslash-before-LF and CRLF vectors accurately through MS CRT CommandLineToArgvW oracle" {
            foreach ($vec in @("a\`n", "a\\`n", "a\`r`n", "a\`n\")) {
                $parsed = ConvertFrom-WinArgCrtOracle -CommandLine (Format-WinArg $vec)
                $parsed.Count | Should -Be 1; $parsed[0] | Should -BeExactly $vec
            }
        }

        It "rejects embedded NUL ([char]0) in Format-WinArg, Format-PosixSingleQuoted, Format-PsSingleQuoted, and Invoke-Adb" {
            $withNul = "abc" + [char]0 + "def"
            { Format-WinArg $withNul } | Should -Throw "*NUL*"
            { Format-PosixSingleQuoted $withNul } | Should -Throw "*NUL*"
            { Format-PsSingleQuoted $withNul } | Should -Throw "*NUL*"
            { Invoke-Adb -AdbPath "adb.exe" -Serial $withNul -Arguments @("devices") } | Should -Throw "*NUL*"
            { Invoke-Adb -AdbPath "adb.exe" -Arguments @("shell", $withNul) } | Should -Throw "*NUL*"
        }
    }

    Context "Theme 5: Atomic Save-Utf8File, screenshot PNG/path validation, and non-fatal UI dump recovery" {
        It "overwrites existing files atomically with Save-Utf8File -Atomic leaving zero .tmp residue" {
            $dir = Join-Path $TestDrive "atomic-utf8"; $path = Join-Path $dir "manifest.json"
            Save-Utf8File -Path $path -Content '{"v":1}' -Atomic
            Save-Utf8File -Path $path -Content '{"v":2,"ok":true}' -Atomic
            [System.IO.File]::ReadAllText($path, [System.Text.Encoding]::UTF8) | Should -BeExactly '{"v":2,"ok":true}'
            @(Get-ChildItem -LiteralPath $dir -Filter "*.tmp" -File) | Should -HaveCount 0
        }

        It "preserves prior local PNG on failed pull (CONCURRENCY-029 atomic staging) and rejects missing IHDR or IEND chunks" {
            $dstStale = Join-Path $TestDrive "shots2\stale.png"
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dstStale) | Out-Null
            $origBytes = Get-ValidPngBuffer -TotalLength 128
            [System.IO.File]::WriteAllBytes($dstStale, $origBytes)
            Mock Invoke-AdbShell { return (Get-MockAdbResult) }
            Mock Invoke-Adb { return (Get-MockAdbResult) }
            (Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath $dstStale).Success | Should -BeFalse
            Test-Path -LiteralPath $dstStale -PathType Leaf | Should -BeTrue
            ([System.IO.File]::ReadAllBytes($dstStale).Length) | Should -Be 128

            $dstNoIhdr = Join-Path $TestDrive "shots2\no-ihdr.png"
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") { $b = Get-ValidPngBuffer -TotalLength 128; $b[12] = 0; $b[13] = 0; $b[14] = 0; $b[15] = 0; [System.IO.File]::WriteAllBytes($Arguments[2], $b) }
                return (Get-MockAdbResult)
            }
            $rIhdr = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath $dstNoIhdr
            $rIhdr.Success | Should -BeFalse; $rIhdr.Error | Should -Match "IHDR"
            Test-Path -LiteralPath $dstNoIhdr -PathType Leaf | Should -BeFalse

            $dstNoIend = Join-Path $TestDrive "shots2\no-iend.png"
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") { $b = Get-ValidPngBuffer -TotalLength 128; $b[$b.Length - 1] = 0; [System.IO.File]::WriteAllBytes($Arguments[2], $b) }
                return (Get-MockAdbResult)
            }
            $rIend = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath $dstNoIend
            $rIend.Success | Should -BeFalse; $rIend.Error | Should -Match "IEND"
            Test-Path -LiteralPath $dstNoIend -PathType Leaf | Should -BeFalse
        }

        It "rejects dangerous remote temp paths (/system/build.prop, -rf) with zero ADB calls" {
            Mock Invoke-AdbShell { throw "MUST_NOT_TOUCH_DEVICE" }
            { Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath (Join-Path $TestDrive "shots2\x.png") -RemoteTempPath "/system/build.prop" } | Should -Throw "*Invalid remote temp path*"
            { Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "UNIT01" -DestinationPath (Join-Path $TestDrive "shots2\y.png") -RemoteTempPath "-rf" } | Should -Throw "*Invalid remote temp path*"
            Should -Invoke Invoke-AdbShell -Times 0 -Exactly
        }

        It "recovers non-fatally when dumpsys activity top throws and auto-creates nested missing XML parent dir" {
            $xmlDst = Join-Path $TestDrive "uidump-nested\deep\dir\window_dump.xml"
            $topDst = Join-Path $TestDrive "uidump-nested\deep\dir\activity-top.txt"
            Mock Start-Sleep {}
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -eq "dumpsys activity top") { throw "TOP_SERVICE_CRASH" }
                return (Get-MockAdbResult -StdOut "UI hierchary dumped")
            }
            Mock Invoke-Adb {
                param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Arguments[0] -eq "pull") { Save-Utf8File -Path $Arguments[2] -Content "<hierarchy rotation='0'><node text='NestedOk'/></hierarchy>" }
                return (Get-MockAdbResult)
            }
            $res = Save-UiDumpNonFatal -AdbPath "adb.exe" -Serial "UNIT01" -XmlDestinationPath $xmlDst -ActivityTopFallbackPath $topDst
            $res.XmlCaptured | Should -BeTrue
            Test-Path -LiteralPath $xmlDst -PathType Leaf | Should -BeTrue
            $res.Warning | Should -Match "TOP_SERVICE_CRASH"
        }
    }

    Context "Theme 6: StrictMode .Count on all 5 array helpers and Test-DeviceProcessAlive edge cases" {
        It "returns clean 0-item and 1-item collections under StrictMode with @(...) across all 5 helpers" {
            $rbDir = Join-Path $TestDrive "strict-rb"; New-Item -ItemType Directory -Force -Path $rbDir | Out-Null
            Save-Utf8File -Path (Join-Path $rbDir "one.json") -Content '{"serial":"U1","status":"completed_with_errors","packagesPlannedToDisable":["com.example"]}'
            $rbFiles = @(Get-ChildItem -LiteralPath $rbDir -File)
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero
                return (Get-MockAdbResult -StdOut $script:StrictPkgOut)
            }
            & {
                Set-StrictMode -Version Latest
                (Parse-PackageListLines -Lines @()).Count | Should -Be 0
                (Parse-PackageListLines -Lines @("package:tools.hulauncher")).Count | Should -Be 1
                $script:StrictPkgOut = ""; (Get-DevicePackages -AdbPath "adb.exe" -Serial "U1").Count | Should -Be 0
                $script:StrictPkgOut = "package:tools.hulauncher`n"; (Get-DevicePackages -AdbPath "adb.exe" -Serial "U1").Count | Should -Be 1
                @(Find-LauncherCrashLines -LogLines @() -LauncherPids @()).Count | Should -Be 0
                @(Find-LauncherCrashLines -LogLines @("11-28 12:00:01.000 100 100 F libc: Fatal signal 11 (SIGSEGV), pid 100 (tools.hulauncher)") -LauncherPids @()).Count | Should -Be 1
                @(Find-PriorPackageRollbackManifests -ManifestFiles @() -DeviceSerial "U1").Count | Should -Be 0
                @(Find-PriorPackageRollbackManifests -ManifestFiles $rbFiles -DeviceSerial "U1").Count | Should -Be 1
                @(Select-BluetoothManagerEnableLog -Lines @()).Count | Should -Be 0
                @(Select-BluetoothManagerEnableLog -Lines @("Bluetooth Status")).Count | Should -Be 1
            }
        }

        It "reports Via=ps on legacy ps fallback, rejects stray-digit pidof, enforces -ceq/numeric PID, and blocks leading dash" {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "pidof *") { return (Get-MockAdbResult -ExitCode 0 -StdOut "error 123: not found`n") }
                if ($Command -eq "ps -A") { return (Get-MockAdbResult -ExitCode 1 -StdErr "bad -A") }
                if ($Command -eq "ps") { return (Get-MockAdbResult -StdOut "USER PID NAME`nu0_a1 8888 TOOLS.HULAUNCHER`nu0_a1 9999 tools.hulauncher`n") }
                return (Get-MockAdbResult)
            }
            $alive = Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "U1" -ProcessName "tools.hulauncher"
            $alive.Alive | Should -BeTrue; $alive.Via | Should -Be "ps"; $alive.Pids | Should -Be @("9999")
            (Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "U1" -ProcessName "NAME").Alive | Should -BeFalse
            (Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "U1" -ProcessName "Tools.Hulauncher").Alive | Should -BeFalse
            { Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "U1" -ProcessName "-x" } | Should -Throw "*invalid process name*"
        }
    }

    Context "Theme 7: Find-LauncherCrashLines adversarial attribution and false-positive matrix" {
        It "attributes F DEBUG pid via LauncherPids, head-truncated tools.hulaunche, and SIGTRAP/SIGSYS across interleaved logs" {
            @(Find-LauncherCrashLines -LogLines @("11-28 12:00:01.000  412  412 F DEBUG   : Fatal signal 11 (SIGSEGV), code 1 in pid 12345 (RenderThread)") -LauncherPids @("12345")) | Should -HaveCount 1
            @(Find-LauncherCrashLines -LogLines @("11-28 12:00:01.100 22222 22230 F libc    : Fatal signal 6 (SIGABRT), pid 22222 (tools.hulaunche)") -LauncherPids @()) | Should -HaveCount 1
            $noise = 1..20 | ForEach-Object { "11-28 12:00:02.00$_  676  700 I AudioFlinger: noise $_" }
            $trapLines = @("11-28 12:00:02.000  412  412 F DEBUG   : *** *** *** ***", "11-28 12:00:02.001  412  412 F DEBUG   : pid: 5555, tid: 5556, name: main >>> tools.hulauncher <<<") + $noise + @("11-28 12:00:02.050  412  412 F DEBUG   : signal 5 (SIGTRAP), code 1, fault addr 0x0")
            @(Find-LauncherCrashLines -LogLines $trapLines -LauncherPids @()) | Should -HaveCount 1
            $sysLines = @("11-28 12:00:03.000  412  412 F DEBUG   : pid: 5557, tid: 5558, name: main >>> tools.hulauncher <<<", "11-28 12:00:03.001  412  412 F DEBUG   : signal 31 (SIGSYS), code 1, fault addr 0x0")
            @(Find-LauncherCrashLines -LogLines $sysLines -LauncherPids @()) | Should -HaveCount 1
        }

        It "produces 0 hits on interleaved foreign FATAL EXCEPTION, benign D AndroidRuntime, and lookalike package names" {
            $benignAndForeign = @(
                "11-28 12:00:01.000 8888 8888 E AndroidRuntime: FATAL EXCEPTION: main",
                "11-28 12:00:01.001  676  700 I ActivityManager: Displayed tools.hulauncher/.MainActivity: +120ms",
                "11-28 12:00:01.002 8888 8888 E AndroidRuntime: Process: com.foreign.app, PID: 8888",
                "11-28 12:00:01.003 1000 1000 D AndroidRuntime: Shutting down VM",
                "11-28 12:00:01.004 9999 9999 E AndroidRuntime: FATAL EXCEPTION: main",
                "11-28 12:00:01.005 9999 9999 E AndroidRuntime: Process: tools.hulauncher.other, PID: 9999",
                "11-28 12:00:01.006  676  700 E ActivityManager: ANR in tools.hulauncher.other"
            )
            @(Find-LauncherCrashLines -LogLines $benignAndForeign -LauncherPids @("1000")) | Should -HaveCount 0
        }
    }

    Context "Theme 9 and Theme 14: PSS NNBSP/overflow, settings errors, AppOps precedence, diag tags, and BT MaxLines=0" {
        It "handles NNBSP grouping, headerless OOM cutoff, int64 overflow, and null input in Get-LivePssByPackage" {
            $nnbsp = [char]0x202F
            $pss = Get-LivePssByPackage -MeminfoLines @(("   12" + $nnbsp + "500K: com.example.nnbsp (pid 501)"), "   99999999999999999999999K: com.example.overflow (pid 502)", "Total PSS by OOM adjustment:", "   50,000K: com.example.nnbsp (pid 503)")
            $pss["com.example.nnbsp"] | Should -Be 12500
            $pss.ContainsKey("com.example.overflow") | Should -BeFalse
            (Get-LivePssByPackage -MeminfoLines $null).Count | Should -Be 0
        }

        It "rejects exit-0 Android service/package errors in Test-SettingsMutationSucceeded and prefers package-level AppOps" {
            foreach ($msg in @("Can't find service: settings", "Unknown command: set", "Unknown package: foo", "No such package: foo", "Failed to apply")) {
                Test-SettingsMutationSucceeded -Result ([PSCustomObject]@{ ExitCode = 0; Combined = $msg }) | Should -BeFalse
            }
            ConvertFrom-AppOpsGetOutput -Lines @("Uid mode: COARSE_LOCATION: allow", "COARSE_LOCATION: deny; time=+2m ago") -OpName "COARSE_LOCATION" | Should -Be "deny"
        }

        It "sanitizes Format-SafeDiagTag trailing dots and 64-char cap and returns 0 items for Select-BluetoothManagerEnableLog -MaxLines 0" {
            Format-SafeDiagTag -Tag "." | Should -Be "diag"
            Format-SafeDiagTag -Tag ".." | Should -Be "diag"
            Format-SafeDiagTag -Tag "foo." | Should -Be "foo"
            Format-SafeDiagTag -Tag "../evil/path" | Should -Not -Match '\.\.|/'
            Format-SafeDiagTag -Tag (("a" * 63) + ".b") | Should -Be ("a" * 63)
            (Format-SafeDiagTag -Tag ("x" * 90)).Length | Should -Be 64
            & { Set-StrictMode -Version Latest; @(Select-BluetoothManagerEnableLog -Lines @("L1", "L2") -MaxLines 0).Count | Should -Be 0 }
        }
    }
}

Describe "Group 8: Wave 2 E2E script hardening (02-install, 03-debloat, 04-diag)" {
    Context "Theme 8: 02-install-and-smoke.ps1 Gate-0 timeout, corrupt SHA file, and incomplete backup" {
        It "fails Gate-0 on am start Status: timeout without calling set-home-activity" {
            $handler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero; Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " "); if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") } }; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
function Invoke-AdbShell { param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero; Add-HarnessTranscript -Kind "shell" -Command $Command; if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }; if ($Command -like "am start -W -S*") { $out = "Starting: Intent`nStatus: timeout`n"; return [PSCustomObject]@{ ExitCode = 0; StdOut = $out; StdErr = ""; Combined = $out; Lines = @($out.TrimEnd("`n") -split "`n") } }; if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "4444`n"; StdErr = ""; Combined = "4444`n"; Lines = @("4444") } }; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
'@
            $h = Get-InteractionHarness -HarnessRoot (Join-Path $TestDrive "e2e-w2-timeout") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_T8" -HandlerCode $handler
            $apkT8 = Join-Path $h.OutDir "launcher.apk"
            Set-Content -LiteralPath $apkT8 -Value "PKfake" -Encoding ASCII
            Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apkT8 -Algorithm SHA256).Hash.ToLowerInvariant())
            [void](Get-InteractionValidBackupDir -BackupsRoot $h.BackupsDir -FolderName "20261128-010000" -Serial "YT_T8")
            & $h.ScriptPath -Serial "YT_T8" -ApkPath (Join-Path $h.OutDir "launcher.apk") -SetDefaultHome
            $LASTEXITCODE | Should -Be 1
            @(Read-InteractionTranscript -TranscriptPath $h.TranscriptPath | Where-Object { $_.cmd -like "*set-home-activity*" }) | Should -HaveCount 0
        }

        It "fails closed on empty/corrupt apk-sha256.txt and incomplete backup manifest without -Force" {
            $handler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
function Invoke-AdbShell { param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
'@
            $h = Get-InteractionHarness -HarnessRoot (Join-Path $TestDrive "e2e-w2-sha") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_SHA" -HandlerCode $handler
            $apk = Join-Path $h.OutDir "launcher.apk"; $sha = Join-Path $h.OutDir "apk-sha256.txt"
            Set-Content -LiteralPath $apk -Value "PKfake" -Encoding ASCII
            $validApkHash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
            $bkDir = Join-Path $h.BackupsDir "20261128-020000"; New-Item -ItemType Directory -Force -Path $bkDir | Out-Null
            Save-Utf8File -Path (Join-Path $bkDir "backup-manifest.json") -Content '{"serial":"YT_SHA","prevLauncherInstalled":true,"prevLauncherPulled":false}'
            Save-Utf8File -Path $sha -Content ""; { & $h.ScriptPath -Serial "YT_SHA" -ApkPath $apk } | Should -Throw "*empty*"
            Save-Utf8File -Path $sha -Content "not-a-valid-sha256"; { & $h.ScriptPath -Serial "YT_SHA" -ApkPath $apk } | Should -Throw "*valid 64-hex*"
            Remove-Item -LiteralPath $sha -Force; { & $h.ScriptPath -Serial "YT_SHA" -ApkPath $apk } | Should -Throw "*apk-sha256.txt*"
            Save-Utf8File -Path $sha -Content ("{0}  launcher.apk`n" -f $validApkHash); { & $h.ScriptPath -Serial "YT_SHA" -ApkPath $apk } | Should -Throw "*incomplete*"
        }
    }

    Context "Theme 10 and Theme 11: 03-debloat.ps1 tampered rollback, v1/guard edges, and reverse order" {
        It "rejects tampered Rollback settings, lockdown targets, malformed appOps, and invalid IME with 0 forbidden mutations" {
            $handler = @'
function Invoke-AdbShell { param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero; Add-HarnessTranscript -Kind "shell" -Command $Command; return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") } }
'@
            $h = Get-InteractionHarness -HarnessRoot (Join-Path $TestDrive "e2e-w2-tamper") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_TMP" -HandlerCode $handler
            $tampered = [PSCustomObject]@{
                schemaVersion = 2; serial = "YT_TMP"; status = "completed"; applySafeSettings = $true
                settingsChanges = @(
                    [PSCustomObject]@{ namespace = "global"; key = "adb_enabled"; originalValue = "0"; originalWasUnset = $false; applied = $true },
                    [PSCustomObject]@{ namespace = "global"; key = "xy_ext_bootstart1"; originalValue = ""; originalWasUnset = $false; applied = $true }
                )
                applyBackgroundLockdown = $true
                backgroundLockdownChanges = @(
                    [PSCustomObject]@{ package = "com.android.systemui"; standbyBucketApplied = $true; originalStandbyBucket = "active"; appOps = @() },
                    [PSCustomObject]@{ package = "TOOLS.HULAUNCHER"; standbyBucketApplied = $true; originalStandbyBucket = "active"; appOps = @() },
                    [PSCustomObject]@{ package = "ru.vk.store"; appOps = @($null, [PSCustomObject]@{ applied = $true; originalMode = "allow" }) }
                )
                applySwitchToAospIme = $true
                imeChange = [PSCustomObject]@{ imeSwitched = $true; originalDefaultIme = "--user"; originalDefaultImeWasUnset = $false }
            }
            $mPath = Join-Path $h.BackupsDir "debloat-rollback-20261128-130000.json"
            Save-Utf8File -Path $mPath -Content (($tampered | ConvertTo-Json -Depth 8) + "`n")
            & $h.ScriptPath -Serial "YT_TMP" -Mode Rollback -RollbackFile $mPath
            $LASTEXITCODE | Should -Be 1
            @(Read-InteractionTranscript -TranscriptPath $h.TranscriptPath) | Should -HaveCount 0
        }

        It "recovers v1 completed_with_errors, honors aospAvailable/whitelist guards, rejects backup-manifest.json, and runs 5->1->4->3->2 order" {
            $handler = @'
function Invoke-AdbShell { param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero; Add-HarnessTranscript -Kind "shell" -Command $Command; if ($Command -like "pm enable --user 0 *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "new state: enabled`n"; StdErr = ""; Combined = "new state: enabled`n"; Lines = @("new state: enabled") } }; if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:com.xyauto.theme`npackage:com.google.android.inputmethod.latin`n"; StdErr = ""; Combined = "package:com.xyauto.theme`npackage:com.google.android.inputmethod.latin`n"; Lines = @("package:com.xyauto.theme", "package:com.google.android.inputmethod.latin") } }; return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") } }
'@
            $h = Get-InteractionHarness -HarnessRoot (Join-Path $TestDrive "e2e-w2-rb-edges") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_EDG" -HandlerCode $handler
            $m1 = [PSCustomObject]@{
                schemaVersion = 1; serial = "YT_EDG"; status = "completed_with_errors"; packagesDisabledByScript = @("com.xyauto.theme"); applyBackgroundLockdown = $true
                backgroundLockdownChanges = @([PSCustomObject]@{ package = "ru.kinopoisk"; removeFromDeviceIdleWhitelist = $false; originalInWhitelist = $true; originalWhitelistScope = "user"; whitelistRemoved = $false; appOps = @() })
                applySwitchToAospIme = $true; imeChange = [PSCustomObject]@{ aospAvailable = $false; gboardPreState = "enabled"; gboardDisabledByScript = $false; imeSwitched = $false; originalDefaultIme = "com.google.android.inputmethod.latin/.LatinIME" }
            }
            $p1 = Join-Path $h.BackupsDir "debloat-rollback-v1err.json"; Save-Utf8File -Path $p1 -Content (($m1 | ConvertTo-Json -Depth 8) + "`n")
            & $h.ScriptPath -Serial "YT_EDG" -Mode Rollback -RollbackFile $p1; $LASTEXITCODE | Should -Be 0
            $c1 = @(Read-InteractionTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $c1 | Should -Contain "pm enable --user 0 'com.xyauto.theme'"
            @($c1 | Where-Object { $_ -like "*deviceidle*" -or $_ -like "ime *" -or $_ -like "*inputmethod*" }) | Should -HaveCount 0

            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $pBk = Join-Path $h.BackupsDir "backup-manifest.json"; Save-Utf8File -Path $pBk -Content '{"schemaVersion":1,"serial":"YT_EDG","homeActivity":"com.android.launcher/.Main"}'
            { & $h.ScriptPath -Serial "YT_EDG" -Mode Rollback -RollbackFile $pBk } | Should -Throw "*not a valid debloat rollback manifest*"
            @(Read-InteractionTranscript -TranscriptPath $h.TranscriptPath) | Should -HaveCount 0

            $mOrd = [PSCustomObject]@{
                schemaVersion = 2; serial = "YT_EDG"; status = "completed"; packagesDisabledByScript = @("com.xyauto.theme"); applySafeSettings = $true
                settingsChanges = @([PSCustomObject]@{ namespace = "system"; key = "boot_xyapkstart"; originalValue = "1"; originalWasUnset = $false; applied = $true })
                applyBackgroundLockdown = $true; backgroundLockdownChanges = @([PSCustomObject]@{ package = "ru.vk.store"; standbyBucketApplied = $true; originalStandbyBucket = "active"; appOps = @() })
                applySwitchToAospIme = $true; imeChange = [PSCustomObject]@{ imeSwitched = $true; gboardDisabledByScript = $false; originalDefaultIme = "com.google.android.inputmethod.latin/.LatinIME"; originalDefaultImeWasUnset = $false }
                applyOptimizeDailyApps = $true; dailyAppsCompiled = @("tools.hulauncher")
            }
            $pOrd = Join-Path $h.BackupsDir "debloat-rollback-order.json"; Save-Utf8File -Path $pOrd -Content (($mOrd | ConvertTo-Json -Depth 8) + "`n")
            & $h.ScriptPath -Serial "YT_EDG" -Mode Rollback -RollbackFile $pOrd; $LASTEXITCODE | Should -Be 0
            $cOrd = @(Read-InteractionTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $i5 = [Array]::IndexOf($cOrd, "cmd package compile --reset 'tools.hulauncher'")
            $i1 = [Array]::IndexOf($cOrd, "pm enable --user 0 'com.xyauto.theme'")
            $i4 = [Array]::IndexOf($cOrd, "ime set 'com.google.android.inputmethod.latin/.LatinIME'")
            $i3 = [Array]::IndexOf($cOrd, "am set-standby-bucket 'ru.vk.store' 'active'")
            $i2 = [Array]::IndexOf($cOrd, "settings put system 'boot_xyapkstart' '1'")
            $i5 | Should -BeGreaterOrEqual 0; $i1 | Should -BeGreaterThan $i5; $i4 | Should -BeGreaterThan $i1; $i3 | Should -BeGreaterThan $i4; $i2 | Should -BeGreaterThan $i3
        }
    }

    Context "Theme 12: 03-debloat.ps1 mid-apply exception atomic manifest persistence" {
        It "atomically persists partial progress with status=in_progress and zero .tmp residue on mid-apply exception" {
            $handler = @'
function Invoke-AdbShell { param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero; if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K") } }; if ($Command -eq "pm list packages -e --user 0") { $out = "package:com.xyauto.theme`npackage:com.example`n"; return [PSCustomObject]@{ ExitCode = 0; StdOut = $out; StdErr = ""; Combined = $out; Lines = @($out.TrimEnd("`n") -split "`n") } }; if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }; if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }; if ($Command -eq "pm disable-user --user 0 'com.xyauto.theme'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "new state: disabled-user`n"; StdErr = ""; Combined = "new state: disabled-user`n"; Lines = @("new state: disabled-user") } }; if ($Command -eq "pm disable-user --user 0 'com.example'") { throw "SIMULATED_MID_APPLY_DROP" }; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
'@
            $h = Get-InteractionHarness -HarnessRoot (Join-Path $TestDrive "e2e-w2-midapply") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_MID" -HandlerCode $handler
            [void](Get-InteractionValidBackupDir -BackupsRoot $h.BackupsDir -FolderName "20261128-000012" -Serial "YT_MID")
            { & $h.ScriptPath -Serial "YT_MID" -Mode ApplySafe } | Should -Throw "*SIMULATED_MID_APPLY_DROP*"
            $manifests = @(Get-ChildItem -LiteralPath $h.BackupsDir -Filter "debloat-rollback-*.json" -File)
            $manifests | Should -HaveCount 1
            @(Get-ChildItem -LiteralPath $h.BackupsDir -Filter "*.tmp" -File) | Should -HaveCount 0
            $parsed = (Get-Content -LiteralPath $manifests[0].FullName -Raw -Encoding UTF8) | ConvertFrom-Json
            $parsed.status | Should -Be "in_progress"
            @($parsed.packagesDisabledByScript) | Should -Contain "com.xyauto.theme"
            @($parsed.packagesPlannedToDisable) | Should -Contain "com.example"
        }
    }

    Context "Theme 13: 04-diag-and-hotfix.ps1 RadioProbe finally teardown and Invoke-GalaRadioServiceCmd unit tests" {
        It "executes KillAppSync and xy.fmradio.quit teardown and saves radio-probe.txt even on mid-probe exception" {
            $handler = @'
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero; Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " "); return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
function Invoke-AdbShell { param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero; Add-HarnessTranscript -Kind "shell" -Command $Command; if ($Command -like "*method_setFreq*") { throw "SIMULATED_RADIO_USB_DROP" }; return [PSCustomObject]@{ ExitCode = 0; StdOut = "Starting service: OK`n"; StdErr = ""; Combined = "Starting service: OK`n"; Lines = @("Starting service: OK") } }
'@
            $h = Get-InteractionHarness -HarnessRoot (Join-Path $TestDrive "e2e-w2-radio") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_RAD" -HandlerCode $handler
            { & $h.ScriptPath -Serial "YT_RAD" -Tag "fm-drop" -RadioProbe -LogSeconds 1 } | Should -Throw "*SIMULATED_RADIO_USB_DROP*"
            $cmds = @(Read-InteractionTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $tdCmds = @(Get-GalaRadioTeardownCommandList)
            $cmds | Should -Contain $tdCmds[0]; $cmds | Should -Contain $tdCmds[1]
            $probeFiles = @(Get-ChildItem -LiteralPath $h.LogsDir -Recurse -Filter "radio-probe.txt" -File)
            $probeFiles | Should -HaveCount 1
            (Get-Content -LiteralPath $probeFiles[0].FullName -Raw -Encoding UTF8) | Should -Match "CLEAN TEARDOWN"
        }

        It "runs FGS-first cleanly without fallback and falls back to startservice on IllegalStateException or non-zero exit" {
            Mock Invoke-AdbShell { return (Get-MockAdbResult -ExitCode 0 -StdOut "Starting service: ComponentInfo") }
            $log1 = New-Object System.Collections.Generic.List[string]
            (Invoke-GalaRadioServiceCmd -AdbPath "adb.exe" -Serial "U1" -StepLabel "S1" -ServiceArgs "-n pkg/.Svc" -LogLines $log1).ExitCode | Should -Be 0
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "am start-foreground-service '-n' 'pkg/.Svc'" }
            Should -Invoke Invoke-AdbShell -Times 0 -Exactly -ParameterFilter { $Command -like "am startservice *" }

            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "am start-foreground-service *") { return (Get-MockAdbResult -ExitCode 0 -StdErr "java.lang.IllegalStateException: Not allowed") }
                return (Get-MockAdbResult -ExitCode 0 -StdOut "Starting service: warm-ok")
            }
            $log2 = New-Object System.Collections.Generic.List[string]
            (Invoke-GalaRadioServiceCmd -AdbPath "adb.exe" -Serial "U1" -StepLabel "S2" -ServiceArgs "-n pkg/.Svc" -LogLines $log2).StdOut | Should -Match "warm-ok"
            Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter { $Command -eq "am startservice '-n' 'pkg/.Svc'" }
            ($log2 -join "`n") | Should -Match "fallback \(startservice\)"
        }
    }
}
