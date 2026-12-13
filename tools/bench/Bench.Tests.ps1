<#
.SYNOPSIS
    Offline (0 ADB) Pester 6.2.0 hard-oracle unit & end-to-end transcript test suite for tools/bench:
    POSIX.1-2017 single-quote injection fuzzer, MS CRT CommandLineToArgvW parser oracle,
    end-to-end mocked 03-debloat.ps1 (v1/v2/in_progress/idempotency/ApplySafe) & 02-install-and-smoke.ps1
    exception-finally restoration transcripts, Pie-verified settings, native crash detection,
    RadioProbe --esa 3-element split oracle, AST syntax, and zero-leak verification.
.EXAMPLE
    Invoke-Pester .\tools\bench\Bench.Tests.ps1 -Output Detailed
#>

BeforeAll {
    $script:BenchRootDir = $PSScriptRoot
    . (Join-Path $script:BenchRootDir "bench-common.ps1")
    . (Join-Path $script:BenchRootDir "01-backup.ps1")
    . (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1")
    . (Join-Path $script:BenchRootDir "03-debloat.ps1")
    . (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1")

    <#
    .SYNOPSIS
        Independent IEEE Std 1003.1 (POSIX.1-2017 Sec. 2.2.2) single-quoted shell word oracle.
        Verifies ZERO unquoted characters appear outside single quotes (except an explicitly
        backslash-escaped literal single quote \') and returns the exact unescaped word.
    #>
    function Expand-PosixSingleQuotedWord {
        param([Parameter(Mandatory = $true)][string]$QuotedWord)
        $sb = New-Object System.Text.StringBuilder
        $inSingle = $false
        $i = 0
        $len = $QuotedWord.Length
        if ($len -lt 2) {
            throw "POSIX word too short to be single-quoted: '$QuotedWord'"
        }
        while ($i -lt $len) {
            $ch = $QuotedWord[$i]
            if ($inSingle) {
                if ($ch -eq "'") {
                    $inSingle = $false
                } else {
                    [void]$sb.Append($ch)
                }
                $i++
            } else {
                if ($ch -eq "'") {
                    $inSingle = $true
                    $i++
                } elseif ($ch -eq '\' -and ($i + 1) -lt $len -and $QuotedWord[$i + 1] -eq "'") {
                    [void]$sb.Append("'")
                    $i += 2
                } else {
                    throw ("UNSAFE UNQUOTED POSIX CHARACTER '{0}' at index {1} in: {2}" -f $ch, $i, $QuotedWord)
                }
            }
        }
        if ($inSingle) {
            throw "UNTERMINATED POSIX SINGLE QUOTE in: $QuotedWord"
        }
        return $sb.ToString()
    }

    <#
    .SYNOPSIS
        Independent Microsoft C Runtime CommandLineToArgvW parser oracle.
        Splits a Windows command-line argument string into argv tokens using exact CRT rules:
        2n backslashes + '"' -> n backslashes + toggle quote; 2n+1 backslashes + '"' -> n backslashes + literal '"'.
    #>
    function ConvertFrom-WinArgCrt {
        param([Parameter(Mandatory = $true)][string]$CommandLine)
        $argv = New-Object System.Collections.Generic.List[string]
        $len = $CommandLine.Length
        $i = 0
        while ($i -lt $len) {
            while ($i -lt $len -and ($CommandLine[$i] -eq ' ' -or $CommandLine[$i] -eq "`t")) {
                $i++
            }
            if ($i -ge $len) { break }
            $sb = New-Object System.Text.StringBuilder
            $inQuotes = $false
            while ($i -lt $len) {
                $ch = $CommandLine[$i]
                if ((-not $inQuotes) -and ($ch -eq ' ' -or $ch -eq "`t")) {
                    break
                }
                if ($ch -eq '\') {
                    $bsCount = 0
                    while ($i -lt $len -and $CommandLine[$i] -eq '\') {
                        $bsCount++
                        $i++
                    }
                    if ($i -lt $len -and $CommandLine[$i] -eq '"') {
                        $half = [int][Math]::Floor($bsCount / 2)
                        if ($half -gt 0) { [void]$sb.Append('\', $half) }
                        if (($bsCount % 2) -eq 1) {
                            [void]$sb.Append('"')
                        } else {
                            $inQuotes = -not $inQuotes
                        }
                        $i++
                    } else {
                        [void]$sb.Append('\', $bsCount)
                    }
                } elseif ($ch -eq '"') {
                    if ($inQuotes -and ($i + 1) -lt $len -and $CommandLine[$i + 1] -eq '"') {
                        [void]$sb.Append('"')
                        $i += 2
                    } else {
                        $inQuotes = -not $inQuotes
                        $i++
                    }
                } else {
                    [void]$sb.Append($ch)
                    $i++
                }
            }
            $argv.Add($sb.ToString())
        }
        return , $argv.ToArray()
    }

    <#
    .SYNOPSIS
        Independent Android `am` --esa String-array splitter (splits on unescaped commas; `\,` -> literal `,`).
    #>
    function Split-AndroidAmStringArrayExtra {
        param([Parameter(Mandatory = $true)][string]$RawValue)
        $items = New-Object System.Collections.Generic.List[string]
        $sb = New-Object System.Text.StringBuilder
        $i = 0
        while ($i -lt $RawValue.Length) {
            $ch = $RawValue[$i]
            if ($ch -eq '\' -and ($i + 1) -lt $RawValue.Length -and $RawValue[$i + 1] -eq ',') {
                [void]$sb.Append(',')
                $i += 2
            } elseif ($ch -eq ',') {
                $items.Add($sb.ToString())
                $sb.Length = 0
                $i++
            } else {
                [void]$sb.Append($ch)
                $i++
            }
        }
        $items.Add($sb.ToString())
        return , $items.ToArray()
    }

    function Get-TestValidBackupDir {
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

    <#
    .SYNOPSIS
        Creates an isolated $TestDrive harness running an UNMODIFIED copy of a bench script
        against a mock bench-common.ps1 shim that dot-sources the real bench-common.ps1 first
        and logs every ADB command into an ordered transcript JSONL file.
    #>
    function Get-IsolatedBenchHarness {
        param(
            [Parameter(Mandatory = $true)][string]$HarnessRoot,
            [Parameter(Mandatory = $true)][string]$ScriptName,
            [Parameter(Mandatory = $true)][string]$DeviceSerial,
            [Parameter(Mandatory = $true)][string]$HandlerCode
        )
        if (Test-Path -LiteralPath $HarnessRoot) {
            Remove-Item -LiteralPath $HarnessRoot -Recurse -Force
        }
        $benchDir = Join-Path $HarnessRoot "tools\bench"
        $backupsDir = Join-Path $benchDir "backups"
        $logsDir = Join-Path $benchDir "logs"
        $outDir = Join-Path $HarnessRoot "out"
        New-Item -ItemType Directory -Force -Path $benchDir, $backupsDir, $logsDir, $outDir | Out-Null

        $srcScript = Join-Path $script:BenchRootDir $ScriptName
        $dstScript = Join-Path $benchDir $ScriptName
        Copy-Item -LiteralPath $srcScript -Destination $dstScript -Force

        $transcriptPath = Join-Path $HarnessRoot "transcript.jsonl"
        $realCommonPath = Join-Path $script:BenchRootDir "bench-common.ps1"

        $shim = @"
. '$($realCommonPath.Replace("'", "''"))'

`$script:HarnessTranscriptPath = '$($transcriptPath.Replace("'", "''"))'
`$script:HarnessBackupsRoot = '$($backupsDir.Replace("'", "''"))'
`$script:HarnessLogsRoot = '$($logsDir.Replace("'", "''"))'
`$script:HarnessOutDir = '$($outDir.Replace("'", "''"))'
`$script:HarnessSerial = '$($DeviceSerial.Replace("'", "''"))'

function Write-Host {
    param([Parameter(ValueFromRemainingArguments = `$true)][object[]]`$Ignored)
    `$null = `$Ignored
}

function Write-Warning {
    param([Parameter(ValueFromRemainingArguments = `$true)][object[]]`$Ignored)
    `$null = `$Ignored
}

function Get-BenchPathSet {
    param([string]`$BenchDir = `$PSScriptRoot)
    `$null = `$BenchDir
    return [PSCustomObject]@{
        BenchDir       = `$PSScriptRoot
        RepoRoot       = '$($HarnessRoot.Replace("'", "''"))'
        BackupsRoot    = `$script:HarnessBackupsRoot
        LogsRoot       = `$script:HarnessLogsRoot
        DefaultApkPath = Join-Path `$script:HarnessOutDir "launcher.apk"
        DefaultShaFile = Join-Path `$script:HarnessOutDir "apk-sha256.txt"
    }
}
Set-Alias -Name Get-BenchPaths -Value Get-BenchPathSet

function Find-AdbExecutable {
    param([string]`$BenchDir = `$PSScriptRoot)
    `$null = `$BenchDir
    return "mock-adb.exe"
}

function Resolve-AdbDevice {
    param([string]`$AdbPath, [string]`$Serial = "")
    `$null = `$AdbPath
    if (-not [string]::IsNullOrWhiteSpace(`$Serial)) { return `$Serial.Trim() }
    return `$script:HarnessSerial
}

function Show-PieSpoofBanner {
    param([string]`$AdbPath, [string]`$Serial, [string]`$OutputFile = "", [switch]`$SkipTargetAssert)
    `$null = `$AdbPath, `$OutputFile, `$SkipTargetAssert
    return [PSCustomObject]@{
        Serial        = `$Serial
        Model         = "YT5760B"
        BuildId       = "PPR1.180610.011"
        Release       = "10"
        PropSdk       = "29"
        VndkVersion   = "28"
        LowRam        = "true"
        PackageMgrSdk = "28"
        SpoofDetected = `$true
    }
}

function Add-HarnessTranscript {
    param([string]`$Kind, [string]`$Command)
    `$rec = [PSCustomObject]@{ kind = `$Kind; cmd = `$Command } | ConvertTo-Json -Compress
    [System.IO.File]::AppendAllText(`$script:HarnessTranscriptPath, (`$rec + "`n"), (New-Object System.Text.UTF8Encoding(`$false)))
}

$HandlerCode
"@
        Save-Utf8File -Path (Join-Path $benchDir "bench-common.ps1") -Content $shim
        return [PSCustomObject]@{
            Root           = $HarnessRoot
            BenchDir       = $benchDir
            BackupsDir     = $backupsDir
            LogsDir        = $logsDir
            OutDir         = $outDir
            ScriptPath     = $dstScript
            TranscriptPath = $transcriptPath
        }
    }

    function Read-HarnessTranscript {
        param([Parameter(Mandatory = $true)][string]$TranscriptPath)
        if (-not (Test-Path -LiteralPath $TranscriptPath -PathType Leaf)) {
            return @()
        }
        $rows = @(Get-Content -LiteralPath $TranscriptPath -Encoding UTF8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
        return @($rows | ForEach-Object { $_ | ConvertFrom-Json })
    }

    function Find-TranscriptIndex {
        param(
            [Parameter(Mandatory = $true)][object[]]$Entries,
            [Parameter(Mandatory = $true)][string]$Kind,
            [Parameter(Mandatory = $true)][string]$WildcardPattern
        )
        for ($idx = 0; $idx -lt $Entries.Count; $idx++) {
            if ($Entries[$idx].kind -eq $Kind -and $Entries[$idx].cmd -like $WildcardPattern) {
                return $idx
            }
        }
        return -1
    }
}

Describe "bench-common.ps1 pure helpers and POSIX/Windows quoting fuzzer oracles" {
    Context "Format-WinArg (exact MS CRT CommandLineToArgvW oracle)" {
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

        It "round-trips 25+ adversarial backslash, quote, whitespace, and Unicode vectors through independent CRT CommandLineToArgvW parser" {
            $vectors = @(
                "",
                "devices",
                "hello world",
                " leading",
                "trailing ",
                "tab`there",
                'a"b',
                '""',
                '"""',
                'a\"b',
                'a\\"b',
                'a\\\"b',
                '\',
                '\\',
                '\\\',
                'C:\Program Files\ADB\',
                'C:\Program Files\ADB\\',
                'trailing"quote',
                '"leading',
                'a\b\c',
                'a\b c\',
                'foo;bar|baz&qux',
                'a  b   c',
                '"a\"b\\"',
                (([string]([char[]]@(0x041A, 0x0438, 0x0440, 0x0438, 0x043B, 0x043B, 0x0438, 0x0446, 0x0430))) + ' "' + ([string]([char[]]@(0x0442, 0x0435, 0x0441, 0x0442))) + '" \'),
                "multi`nline"
            )
            foreach ($vec in $vectors) {
                $encoded = Format-WinArg $vec
                $parsed = ConvertFrom-WinArgCrt -CommandLine $encoded
                $parsed.Count | Should -Be 1 -Because ("Format-WinArg must emit exactly 1 argv token for vector '{0}' (got: {1})" -f $vec, $encoded)
                $parsed[0] | Should -BeExactly $vec -Because ("CRT decode mismatch for vector '{0}' (encoded: {1})" -f $vec, $encoded)
            }
        }
    }

    Context "Format-PosixSingleQuoted (POSIX.1-2017 injection fuzzer oracle)" {
        It "quotes empty and null values safely" {
            Format-PosixSingleQuoted "" | Should -Be "''"
            Format-PosixSingleQuoted $null | Should -Be "''"
        }

        It "wraps plain values and escapes embedded single quotes and shell metacharacters" {
            Format-PosixSingleQuoted "verifier_verify_adb_installs" | Should -Be "'verifier_verify_adb_installs'"
            Format-PosixSingleQuoted "it's" | Should -Be "'it'\''s'"
            Format-PosixSingleQuoted 'a;rm -rf /;$(id)' | Should -Be "'a;rm -rf /;`$(id)'"
        }

        It "fuzzes 25+ shell injection vectors verifying 0 unquoted metacharacters and exact literal round-trip under POSIX single-quote semantics" {
            $nastyVectors = @(
                "",
                "plain_key",
                "'",
                "''",
                "'''",
                "it's",
                "a'b'c'd",
                '"double-quoted"',
                '$(id)',
                '`uname -a`',
                'a;rm -rf /',
                'x|cat /etc/passwd',
                'x&&echo pwned',
                'x||true',
                "line1`nline2",
                "cr`rhere",
                "crlf`r`nend",
                '?com.acloud.stub.extradio?',
                '*.apk',
                '[a-z0-9]',
                "spaces   and`ttabs",
                '~root',
                '#comment',
                'back\slash\\end',
                'redir > /tmp/x < /dev/null',
                (([string]([char[]]@(0x041A, 0x0438, 0x0440, 0x0438, 0x043B, 0x043B, 0x0438, 0x0446, 0x0430, 0x0020, 0x0420, 0x0430, 0x0434, 0x0438, 0x043E))) + ' 102.3; $(reboot)')
            )
            foreach ($vec in $nastyVectors) {
                $quoted = Format-PosixSingleQuoted -Value $vec
                $decoded = Expand-PosixSingleQuotedWord -QuotedWord $quoted
                $decoded | Should -BeExactly $vec -Because ("POSIX single-quote round-trip failed for vector '{0}' (quoted: {1})" -f $vec, $quoted)
            }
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
                    "getprop *ro.build.id*"              { "PPR1.180610.011" }
                    "getprop *ro.build.version.release*" { "10" }
                    "getprop *ro.build.version.sdk*"     { "29" }
                    "getprop *ro.vndk.version*"          { "28" }
                    "getprop *ro.product.model*"         { "YT5760B" }
                    "getprop *ro.config.low_ram*"        { "true" }
                    "getprop *ro.board.platform*"        { "ac8259" }
                    "*dumpsys package | head -n 25*"     {
                        "Database versions:`n  Internal:`n    sdkVersion=28 databaseVersion=3`n"
                    }
                    default                              { "" }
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
            $parsed = Parse-PackageListLines -Lines $raw
            $parsed | Should -HaveCount 4
            $parsed[0] | Should -Be "com.Zeta.App"
            $parsed[1] | Should -Be "com.alpha.app"
            $parsed[2] | Should -Be "com.android.settings"
            $parsed[3] | Should -Be "tools.hulauncher"
        }

        It "returns an empty collection for null or empty input" {
            (Parse-PackageListLines -Lines @()).Count | Should -Be 0
            (Parse-PackageListLines -Lines $null).Count | Should -Be 0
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

Describe "02-install-and-smoke.ps1 crash detection and end-to-end exception-finally verifier restore" {
    Context "Find-LauncherCrashLines (Java, ANR, and all 5 native signals + 15-char comm truncation)" {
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

        It "detects ALL 5 native signals (SIGSEGV, SIGABRT, SIGBUS, SIGILL, SIGFPE) and isolates adjacent unrelated tombstones" {
            $signals = @(
                @{ Num = 11; Name = "SIGSEGV" },
                @{ Num = 6;  Name = "SIGABRT" },
                @{ Num = 7;  Name = "SIGBUS" },
                @{ Num = 4;  Name = "SIGILL" },
                @{ Num = 8;  Name = "SIGFPE" }
            )
            foreach ($sig in $signals) {
                $lines = @(
                    "11-28 12:00:01.000  412  412 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
                    "11-28 12:00:01.001  412  412 F DEBUG   : pid: 7777, tid: 7778, name: Other >>> com.unrelated.app <<<",
                    ("11-28 12:00:01.002  412  412 F DEBUG   : signal {0} ({1}), code 1, fault addr 0x0" -f $sig.Num, $sig.Name),
                    "11-28 12:00:02.000  412  412 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
                    "11-28 12:00:02.001  412  412 F DEBUG   : pid: 4444, tid: 4445, name: RenderThread >>> tools.hulauncher <<<",
                    ("11-28 12:00:02.002  412  412 F DEBUG   : signal {0} ({1}), code 1, fault addr 0x4" -f $sig.Num, $sig.Name)
                )
                $hits = @(Find-LauncherCrashLines -LogLines $lines -LauncherPids @())
                $hits | Should -HaveCount 1 -Because ("Signal {0} must match launcher tombstone once without contaminating unrelated tombstone" -f $sig.Name)
                $hits[0] | Should -Match ("\[L6\].*" + $sig.Name)
            }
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

    Context "Restore-VerifierAdbInstallSetting (unit mocked)" {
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

    Context "End-to-End 02-install-and-smoke.ps1 exception finally restoration oracle" {
        It "restores verifier_verify_adb_installs='1' in finally when adb install throws a fatal exception" {
            $handler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    $joined = $Arguments -join " "
    Add-HarnessTranscript -Kind "adb" -Command $joined
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") {
        throw "SIMULATED_USB_DISCONNECT_DURING_INSTALL"
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "1`n"; StdErr = ""; Combined = "1`n"; Lines = @("1") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
            $h = Get-IsolatedBenchHarness -HarnessRoot (Join-Path $TestDrive "e2e-install-prior1") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT5760B_E2E" -HandlerCode $handler
            $apk1 = Join-Path $h.OutDir "launcher.apk"
            Set-Content -LiteralPath $apk1 -Value "PKfakeapk" -Encoding ASCII
            Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apk1 -Algorithm SHA256).Hash.ToLowerInvariant())
            [void](Get-TestValidBackupDir -BackupsRoot $h.BackupsDir -FolderName "20261128-010000" -Serial "YT5760B_E2E")

            { & $h.ScriptPath -Serial "YT5760B_E2E" -ApkPath (Join-Path $h.OutDir "launcher.apk") } | Should -Throw "*SIMULATED_USB_DISCONNECT_DURING_INSTALL*"

            $tx = @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath)
            $cmds = @($tx | ForEach-Object { $_.cmd })
            $idxSetZero = [Array]::IndexOf($cmds, "settings put global 'verifier_verify_adb_installs' '0'")
            $idxInstall = Find-TranscriptIndex -Entries $tx -Kind "adb" -WildcardPattern "install*"
            $idxRestore = [Array]::IndexOf($cmds, "settings put global 'verifier_verify_adb_installs' '1'")
            $idxSetZero | Should -BeGreaterOrEqual 0
            $idxInstall | Should -BeGreaterThan $idxSetZero
            $idxRestore | Should -BeGreaterThan $idxInstall
        }

        It "deletes verifier_verify_adb_installs in finally when originally unset (null) and adb install throws" {
            $handler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    $joined = $Arguments -join " "
    Add-HarnessTranscript -Kind "adb" -Command $joined
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") {
        throw "SIMULATED_INSTALL_TIMEOUT"
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "null`n"; StdErr = ""; Combined = "null`n"; Lines = @("null") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
            $h = Get-IsolatedBenchHarness -HarnessRoot (Join-Path $TestDrive "e2e-install-prior-null") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT5760B_E2E" -HandlerCode $handler
            $apkNull = Join-Path $h.OutDir "launcher.apk"
            Set-Content -LiteralPath $apkNull -Value "PKfakeapk" -Encoding ASCII
            Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apkNull -Algorithm SHA256).Hash.ToLowerInvariant())
            [void](Get-TestValidBackupDir -BackupsRoot $h.BackupsDir -FolderName "20261128-010000" -Serial "YT5760B_E2E")

            { & $h.ScriptPath -Serial "YT5760B_E2E" -ApkPath (Join-Path $h.OutDir "launcher.apk") } | Should -Throw "*SIMULATED_INSTALL_TIMEOUT*"

            $tx = @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath)
            $cmds = @($tx | ForEach-Object { $_.cmd })
            $idxSetZero = [Array]::IndexOf($cmds, "settings put global 'verifier_verify_adb_installs' '0'")
            $idxInstall = Find-TranscriptIndex -Entries $tx -Kind "adb" -WildcardPattern "install*"
            $idxDelete = [Array]::IndexOf($cmds, "settings delete global 'verifier_verify_adb_installs'")
            $idxSetZero | Should -BeGreaterOrEqual 0
            $idxInstall | Should -BeGreaterThan $idxSetZero
            $idxDelete | Should -BeGreaterThan $idxInstall
        }

        It "issues zero verifier mutations before or in finally when verifier_verify_adb_installs is already '0'" {
            $handler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") {
        throw "SIMULATED_INSTALL_ABORT"
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
            $h = Get-IsolatedBenchHarness -HarnessRoot (Join-Path $TestDrive "e2e-install-prior0") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT5760B_E2E" -HandlerCode $handler
            $apk0 = Join-Path $h.OutDir "launcher.apk"
            Set-Content -LiteralPath $apk0 -Value "PKfakeapk" -Encoding ASCII
            Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apk0 -Algorithm SHA256).Hash.ToLowerInvariant())
            [void](Get-TestValidBackupDir -BackupsRoot $h.BackupsDir -FolderName "20261128-010000" -Serial "YT5760B_E2E")

            { & $h.ScriptPath -Serial "YT5760B_E2E" -ApkPath (Join-Path $h.OutDir "launcher.apk") } | Should -Throw "*SIMULATED_INSTALL_ABORT*"

            $cmds = @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            @($cmds | Where-Object { $_ -like "settings put *" -or $_ -like "settings delete *" }) | Should -HaveCount 0
        }
    }
}

Describe "03-debloat.ps1 safety invariants, Pie settings, background lockdown, and end-to-end rollback transcripts" {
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
        It "contains all 20 verified Pie reversible settings with exact target values (excluding permanent verifier_verify_adb_installs=0)" {
            $SafeSettingsSpec.Count | Should -Be 20
            $map = @{}
            foreach ($s in $SafeSettingsSpec) {
                $map[("{0}/{1}" -f $s.Namespace, $s.Key)] = $s.TargetValue
            }
            $map["global/xy_ext_bootstart0"] | Should -Be ""
            $map["system/CURNAVIAPP"] | Should -Be "ru.yandex.yandexmaps"
            $map.ContainsKey("global/verifier_verify_adb_installs") | Should -BeFalse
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
            $map["global/window_animation_scale"] | Should -Be "0.5"
            $map["global/transition_animation_scale"] | Should -Be "0.5"
        }

        It "never includes Android 10+/11+ no-ops or protected keys and tracks all 6 in ForbiddenSettingKeys" {
            $keys = @($SafeSettingsSpec | ForEach-Object { $_.Key })
            foreach ($forbidden in @("cached_apps_freezer", "device_config", "assisted_gps_enabled", "xy_ext_bootstart1", "xyauto_copycanbus_resume", "animator_duration_scale")) {
                $keys | Should -Not -Contain $forbidden
                $ForbiddenSettingKeys | Should -Contain $forbidden
            }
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
        It "never touches Yandex Maps, Yandex Music, ZLink, or tools.hulauncher and blocks arbitrary non-spec packages" {
            $lockdownPkgs = @($BackgroundLockdownSpec | ForEach-Object { $_.Package })
            foreach ($prot in @("ru.yandex.yandexmaps", "ru.yandex.music", "com.zjinnova.zlink", "tools.hulauncher")) {
                $lockdownPkgs | Should -Not -Contain $prot
                { Confirm-PackageSafeForBackgroundLockdown -PackageName $prot } | Should -Throw "*LOCKDOWN GUARD BLOCK*"
            }
            { Confirm-PackageSafeForBackgroundLockdown -PackageName "com.example.unlisted" } | Should -Throw "*LOCKDOWN ALLOWLIST BLOCK*"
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

    Context "End-to-End 03-debloat.ps1 mocked rollback & ApplySafe transcript oracles" {
        It "executes schema v2 rollback in strict safety order (COARSE_LOCATION last, whitelist after AppOps, Gboard before ime set, unchanged settings untouched)" {
            $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -like "pm enable --user 0 *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Package new state: enabled`n"; StdErr = ""; Combined = "Package new state: enabled`n"; Lines = @("Package new state: enabled") }
    }
    if ($Command -eq "pm list packages -e --user 0") {
        $out = "package:com.xyauto.theme`npackage:com.example`npackage:com.google.android.inputmethod.latin`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $out; StdErr = ""; Combined = $out; Lines = @($out.TrimEnd("`n") -split "`n") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
            $h = Get-IsolatedBenchHarness -HarnessRoot (Join-Path $TestDrive "e2e-rollback-v2") -ScriptName "03-debloat.ps1" -DeviceSerial "YT5760B_RB2" -HandlerCode $handler

            # Deliberately place COARSE_LOCATION FIRST in manifest JSON to prove rollback reorders it STRICTLY LAST!
            $manifest = [PSCustomObject]@{
                schemaVersion             = 2
                serial                    = "YT5760B_RB2"
                status                    = "completed"
                packagesDisabledByScript  = @("com.xyauto.theme", "com.google.android.apps.maps", "ru.yandex.yandexmaps", "com.example")
                applySafeSettings         = $true
                settingsChanges           = @(
                    [PSCustomObject]@{ namespace = "system"; key = "boot_xyapkstart"; originalValue = "1"; originalWasUnset = $false; targetValue = "0"; alreadyMatched = $false; applied = $true },
                    [PSCustomObject]@{ namespace = "global"; key = "ble_scan_always_enabled"; originalValue = $null; originalWasUnset = $true; targetValue = "0"; alreadyMatched = $false; applied = $true },
                    [PSCustomObject]@{ namespace = "global"; key = "wifi_wakeup_enabled"; originalValue = "0"; originalWasUnset = $false; targetValue = "0"; alreadyMatched = $true; applied = $false }
                )
                applyBackgroundLockdown   = $true
                backgroundLockdownChanges = @(
                    [PSCustomObject]@{
                        package                       = "ru.vk.store"
                        removeFromDeviceIdleWhitelist = $true
                        originalInWhitelist           = $true
                        originalWhitelistScope        = "user"
                        whitelistRemoved              = $true
                        originalStandbyBucket         = "active"
                        targetStandbyBucket           = "rare"
                        standbyBucketApplied          = $true
                        appOps                        = @(
                            [PSCustomObject]@{ op = "COARSE_LOCATION"; originalMode = "allow"; targetMode = "deny"; applied = $true },
                            [PSCustomObject]@{ op = "START_FOREGROUND"; originalMode = "default"; targetMode = "ignore"; applied = $true },
                            [PSCustomObject]@{ op = "RUN_IN_BACKGROUND"; originalMode = "allow"; targetMode = "ignore"; applied = $true },
                            [PSCustomObject]@{ op = "RUN_ANY_IN_BACKGROUND"; originalMode = "allow"; targetMode = "ignore"; applied = $true },
                            [PSCustomObject]@{ op = "WAKE_LOCK"; originalMode = "allow"; targetMode = "ignore"; applied = $true }
                        )
                    }
                )
                applySwitchToAospIme      = $true
                imeChange                 = [PSCustomObject]@{
                    targetIme                   = "com.android.inputmethod.latin/.LatinIME"
                    gboardPackage               = "com.google.android.inputmethod.latin"
                    gboardPreState              = "enabled"
                    gboardDisabledByScript      = $true
                    imeSwitched                 = $true
                    originalDefaultIme          = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
                    originalDefaultImeWasUnset  = $false
                    originalEnabledImes         = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME:com.android.inputmethod.latin/.LatinIME"
                    originalEnabledImesWasUnset = $false
                }
                applyOptimizeDailyApps    = $true
                dailyAppsCompiled         = @("tools.hulauncher", "ru.yandex.yandexmaps")
            }
            $manifestPath = Join-Path $h.BackupsDir "debloat-rollback-20261128-100000.json"
            Save-Utf8File -Path $manifestPath -Content (($manifest | ConvertTo-Json -Depth 10) + "`n")

            & $h.ScriptPath -Serial "YT5760B_RB2" -Mode Rollback -RollbackFile $manifestPath
            $LASTEXITCODE | Should -Be 1

            $cmds = @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })

            # 1. Baseline stub and non-allowlist packages MUST NEVER be re-enabled (and cause fail-closed exit 1)
            $cmds | Should -Contain "pm enable --user 0 'com.xyauto.theme'"
            $cmds | Should -Contain "pm enable --user 0 'com.example'"
            $cmds | Should -Not -Contain "pm enable --user 0 'com.google.android.apps.maps'"
            $cmds | Should -Not -Contain "pm enable --user 0 'ru.yandex.yandexmaps'"

            # 2. Settings: changed -> put, unset -> delete, unchanged -> NEVER written
            $cmds | Should -Contain "settings put system 'boot_xyapkstart' '1'"
            $cmds | Should -Contain "settings delete global 'ble_scan_always_enabled'"
            @($cmds | Where-Object { $_ -like "*wifi_wakeup_enabled*" }) | Should -HaveCount 0

            # 3. Lockdown order: AppOps (COARSE_LOCATION STRICTLY LAST!) -> deviceidle whitelist -> standby-bucket
            $appOpCmds = @($cmds | Where-Object { $_ -like "cmd appops set 'ru.vk.store' *" })
            $appOpCmds | Should -HaveCount 5
            $appOpCmds[$appOpCmds.Count - 1] | Should -Be "cmd appops set 'ru.vk.store' 'COARSE_LOCATION' 'allow'"

            $idxCoarse = [Array]::IndexOf($cmds, "cmd appops set 'ru.vk.store' 'COARSE_LOCATION' 'allow'")
            $idxWhitelist = [Array]::IndexOf($cmds, "dumpsys deviceidle whitelist '+ru.vk.store'")
            $idxBucket = [Array]::IndexOf($cmds, "am set-standby-bucket 'ru.vk.store' 'active'")
            $idxCoarse | Should -BeGreaterOrEqual 0
            $idxWhitelist | Should -BeGreaterThan $idxCoarse
            $idxBucket | Should -BeGreaterThan $idxWhitelist

            # 4. IME order: Gboard re-enabled STRICTLY BEFORE ime enable / ime set
            $idxGboard = [Array]::IndexOf($cmds, "pm enable --user 0 'com.google.android.inputmethod.latin'")
            $idxImeEnable = [Array]::IndexOf($cmds, "ime enable 'com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME'")
            $idxImeSet = [Array]::IndexOf($cmds, "ime set 'com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME'")
            $idxGboard | Should -BeGreaterOrEqual 0
            $idxImeEnable | Should -BeGreaterThan $idxGboard
            $idxImeSet | Should -BeGreaterThan $idxImeEnable

            # 5. ART dexopt reset
            $cmds | Should -Contain "cmd package compile --reset 'tools.hulauncher'"
            $cmds | Should -Contain "cmd package compile --reset 'ru.yandex.yandexmaps'"
        }

        It "executes legacy schema v1 rollback cleanly without v2 fields" {
            $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -like "pm enable --user 0 *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "new state: enabled`n"; StdErr = ""; Combined = "new state: enabled`n"; Lines = @("new state: enabled") }
    }
    if ($Command -eq "pm list packages -e --user 0") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:com.xyauto.theme`n"; StdErr = ""; Combined = "package:com.xyauto.theme`n"; Lines = @("package:com.xyauto.theme") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
            $h = Get-IsolatedBenchHarness -HarnessRoot (Join-Path $TestDrive "e2e-rollback-v1") -ScriptName "03-debloat.ps1" -DeviceSerial "YT5760B_RB1" -HandlerCode $handler

            $v1Manifest = [PSCustomObject]@{
                schemaVersion            = 1
                serial                   = "YT5760B_RB1"
                status                   = "completed"
                packagesDisabledByScript = @("com.xyauto.theme")
                settingsChanges          = @(
                    [PSCustomObject]@{ namespace = "system"; key = "bt_pair_ssp_auto"; originalValue = "1"; originalWasUnset = $false; targetValue = "0"; applied = $true }
                )
            }
            $manifestPath = Join-Path $h.BackupsDir "debloat-rollback-20261128-090000.json"
            Save-Utf8File -Path $manifestPath -Content (($v1Manifest | ConvertTo-Json -Depth 6) + "`n")

            & $h.ScriptPath -Serial "YT5760B_RB1" -Mode Rollback -RollbackFile $manifestPath
            $LASTEXITCODE | Should -Be 0

            $cmds = @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $cmds | Should -Contain "pm enable --user 0 'com.xyauto.theme'"
            $cmds | Should -Contain "settings put system 'bt_pair_ssp_auto' '1'"
        }

        It "recovers interrupted in_progress manifests completely and stays idempotent across repeated rollbacks" {
            $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -like "pm enable --user 0 *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "new state: enabled`n"; StdErr = ""; Combined = "new state: enabled`n"; Lines = @("new state: enabled") }
    }
    if ($Command -eq "pm list packages -e --user 0") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:com.xyauto.theme`n"; StdErr = ""; Combined = "package:com.xyauto.theme`n"; Lines = @("package:com.xyauto.theme") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
            $h = Get-IsolatedBenchHarness -HarnessRoot (Join-Path $TestDrive "e2e-rollback-inprog") -ScriptName "03-debloat.ps1" -DeviceSerial "YT5760B_INP" -HandlerCode $handler

            $inProgManifest = [PSCustomObject]@{
                schemaVersion              = 2
                serial                     = "YT5760B_INP"
                status                     = "in_progress"
                packagesPlannedToDisable   = @("com.xyauto.theme")
                packagesDisabledByScript   = @()
                applySafeSettings          = $true
                settingsChanges            = @(
                    [PSCustomObject]@{ namespace = "system"; key = "boot_xyapkstart"; originalValue = "1"; originalWasUnset = $false; targetValue = "0"; alreadyMatched = $false; applied = $false },
                    [PSCustomObject]@{ namespace = "global"; key = "wifi_wakeup_enabled"; originalValue = "0"; originalWasUnset = $false; targetValue = "0"; alreadyMatched = $true; applied = $false }
                )
                applyBackgroundLockdown    = $true
                backgroundLockdownChanges  = @(
                    [PSCustomObject]@{
                        package                       = "ru.vk.store"
                        removeFromDeviceIdleWhitelist = $true
                        originalInWhitelist           = $true
                        originalWhitelistScope        = "user"
                        whitelistRemoved              = $false
                        originalStandbyBucket         = "active"
                        targetStandbyBucket           = "rare"
                        standbyBucketApplied          = $false
                        appOps                        = @(
                            [PSCustomObject]@{ op = "COARSE_LOCATION"; originalMode = "allow"; targetMode = "deny"; applied = $false },
                            [PSCustomObject]@{ op = "WAKE_LOCK"; originalMode = "allow"; targetMode = "ignore"; applied = $false }
                        )
                    }
                )
                applySwitchToAospIme       = $true
                imeChange                  = [PSCustomObject]@{
                    gboardPackage              = "com.google.android.inputmethod.latin"
                    gboardPreState             = "enabled"
                    gboardDisabledByScript     = $false
                    imeSwitched                = $false
                    originalDefaultIme         = "com.google.android.inputmethod.latin/.LatinIME"
                    originalDefaultImeWasUnset = $false
                }
                applyOptimizeDailyApps     = $true
                dailyAppsPlannedToOptimize = @("tools.hulauncher")
                dailyAppsCompiled          = @()
            }
            $manifestPath = Join-Path $h.BackupsDir "debloat-rollback-20261128-110000.json"
            Save-Utf8File -Path $manifestPath -Content (($inProgManifest | ConvertTo-Json -Depth 10) + "`n")

            # Run 1
            & $h.ScriptPath -Serial "YT5760B_INP" -Mode Rollback -RollbackFile $manifestPath
            $LASTEXITCODE | Should -Be 0
            $run1Cmds = @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })

            $run1Cmds | Should -Contain "pm enable --user 0 'com.xyauto.theme'"
            $run1Cmds | Should -Contain "settings put system 'boot_xyapkstart' '1'"
            @($run1Cmds | Where-Object { $_ -like "*wifi_wakeup_enabled*" }) | Should -HaveCount 0
            $idxWake = [Array]::IndexOf($run1Cmds, "cmd appops set 'ru.vk.store' 'WAKE_LOCK' 'allow'")
            $idxCoarse = [Array]::IndexOf($run1Cmds, "cmd appops set 'ru.vk.store' 'COARSE_LOCATION' 'allow'")
            $idxWl = [Array]::IndexOf($run1Cmds, "dumpsys deviceidle whitelist '+ru.vk.store'")
            $idxGb = [Array]::IndexOf($run1Cmds, "pm enable --user 0 'com.google.android.inputmethod.latin'")
            $idxIme = [Array]::IndexOf($run1Cmds, "ime set 'com.google.android.inputmethod.latin/.LatinIME'")
            $idxCoarse | Should -BeGreaterThan $idxWake
            $idxWl | Should -BeGreaterThan $idxCoarse
            $idxIme | Should -BeGreaterThan $idxGb
            $run1Cmds | Should -Contain "cmd package compile --reset 'tools.hulauncher'"

            # Run 2 (idempotency check on identical manifest)
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            & $h.ScriptPath -Serial "YT5760B_INP" -Mode Rollback -RollbackFile $manifestPath
            $LASTEXITCODE | Should -Be 0
            $run2Cmds = @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            ($run2Cmds -join "`n") | Should -BeExactly ($run1Cmds -join "`n")
        }

        It "refuses cross-device rollback when manifest serial differs and executes zero mutating commands" {
            $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
            $h = Get-IsolatedBenchHarness -HarnessRoot (Join-Path $TestDrive "e2e-rollback-wrongserial") -ScriptName "03-debloat.ps1" -DeviceSerial "YT5760B_REAL" -HandlerCode $handler
            $manifestPath = Join-Path $h.BackupsDir "debloat-rollback-20261128-120000.json"
            Save-Utf8File -Path $manifestPath -Content '{"schemaVersion":2,"serial":"OTHER_UNIT","status":"completed","packagesDisabledByScript":["com.xyauto.theme"]}'

            { & $h.ScriptPath -Serial "YT5760B_REAL" -Mode Rollback -RollbackFile $manifestPath } | Should -Throw "*SAFETY BLOCK*"
            @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath) | Should -HaveCount 0
        }

        It "skips already-matching settings during ApplySafe and writes rollback manifest BEFORE first mutation" {
            $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -like "settings put *" -or $Command -like "pm disable-user *") {
        $manifests = @(Get-ChildItem -LiteralPath $script:HarnessBackupsRoot -Filter "debloat-rollback-*.json" -File -ErrorAction SilentlyContinue)
        if ($manifests.Count -eq 0) {
            throw "INVARIANT VIOLATION: mutating command executed before rollback manifest existed!"
        }
    }
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys meminfo") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K") }
    }
    if ($Command -eq "pm list packages -e --user 0") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:tools.hulauncher`n"; StdErr = ""; Combined = "package:tools.hulauncher`n"; Lines = @("package:tools.hulauncher") }
    }
    if ($Command -eq "pm list packages -d --user 0") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
    }
    if ($Command -eq "settings get system 'boot_xyapkstart'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "1`n"; StdErr = ""; Combined = "1`n"; Lines = @("1") }
    }
    if ($Command -eq "settings get global 'xy_ext_bootstart0'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "null`n"; StdErr = ""; Combined = "null`n"; Lines = @("null") }
    }
    if ($Command -eq "settings get system 'CURNAVIAPP'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "ru.yandex.yandexmaps`n"; StdErr = ""; Combined = "ru.yandex.yandexmaps`n"; Lines = @("ru.yandex.yandexmaps") }
    }
    if ($Command -eq "settings get system 'boot_xyapk_class'" -or $Command -eq "settings get system 'boot_xyapk'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "`n"; StdErr = ""; Combined = "`n"; Lines = @("") }
    }
    if ($Command -eq "settings get global 'window_animation_scale'" -or $Command -eq "settings get global 'transition_animation_scale'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "0.5`n"; StdErr = ""; Combined = "0.5`n"; Lines = @("0.5") }
    }
    if ($Command -like "settings get *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
            $h = Get-IsolatedBenchHarness -HarnessRoot (Join-Path $TestDrive "e2e-apply-skip") -ScriptName "03-debloat.ps1" -DeviceSerial "YT5760B_APP" -HandlerCode $handler
            [void](Get-TestValidBackupDir -BackupsRoot $h.BackupsDir -FolderName "20261128-010000" -Serial "YT5760B_APP")

            & $h.ScriptPath -Serial "YT5760B_APP" -Mode ApplySafe -ApplySafeSettings
            $LASTEXITCODE | Should -Be 0

            $cmds = @(Read-HarnessTranscript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $putCmds = @($cmds | Where-Object { $_ -like "settings put *" })
            $putCmds | Should -HaveCount 2
            $putCmds | Should -Contain "settings put system 'boot_xyapkstart' '0'"
            $putCmds | Should -Contain "settings put global 'xy_ext_bootstart0' ''"
        }
    }
}

Describe "04-diag-and-hotfix.ps1 teardown, --esa 3-element split oracle, formatting, and diagnostics" {
    It "emits package-scoped KillAppSync and xy.fmradio.quit teardown broadcasts with POSIX-quoted --esa splitting to exact 3 elements" {
        $cmds = @(Get-GalaRadioTeardownCommandList)
        $cmds | Should -HaveCount 2
        $cmds[0] | Should -Match '-p com\.acloud\.stub\.extradio'
        $cmds[0] | Should -Match 'com\.acloud\.intent\.android\.MAINUI_UPDATE'
        $cmds[0] | Should -Match "--esa extras 'KillAppSync,,\?com\.acloud\.stub\.extradio\?'"
        $cmds[1] | Should -Match '-p com\.acloud\.stub\.extradio'
        $cmds[1] | Should -Match 'xy\.fmradio\.quit'

        # Independent POSIX unquoting + Android `am` --esa comma-split oracle
        $cmds[0] -match '--esa extras (''[^'']*'')' | Should -BeTrue
        $posixDecoded = Expand-PosixSingleQuotedWord -QuotedWord $Matches[1]
        $elements = Split-AndroidAmStringArrayExtra -RawValue $posixDecoded
        $elements | Should -HaveCount 3
        $elements[0] | Should -BeExactly "KillAppSync"
        $elements[1] | Should -BeExactly ""
        $elements[2] | Should -BeExactly "?com.acloud.stub.extradio?"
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
            $fullPath = Join-Path $script:BenchRootDir $name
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
            $fullPath = Join-Path $script:BenchRootDir $name
            $rawText = Get-Content -LiteralPath $fullPath -Raw -Encoding UTF8
            foreach ($pat in $leakPatterns) {
                $rawText | Should -Not -Match ([regex]::Escape($pat))
            }
        }
    }
}
