<#
.SYNOPSIS
    Pass-2 offline (0 ADB, 0 network) Pester 6.2.0 security, hardening, real-process,
    build.ps1, and MBTiles verification test suite (T-1..T-14).
.EXAMPLE
    Invoke-Pester .\tools\bench\Bench.Pass2.Tests.ps1 -Output Detailed
#>

BeforeAll {
    Set-StrictMode -Version Latest
    $script:BenchRootDir = $PSScriptRoot
    $script:RepoRootDir = [System.IO.Path]::GetFullPath((Join-Path $script:BenchRootDir "..\.."))

    . (Join-Path $script:BenchRootDir "bench-common.ps1")
    . (Join-Path $script:BenchRootDir "01-backup.ps1")
    . (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1")
    . (Join-Path $script:BenchRootDir "03-debloat.ps1")
    . (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1")
    . (Join-Path $script:RepoRootDir "build.ps1")

    function Get-BlockedTvIp {
        return "203.0.113.44"
    }

    function Get-MockResult {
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
            ExitCode            = $ExitCode
            StdOut              = $StdOut
            StdErr              = $StdErr
            Combined            = $combined
            Lines               = $lines
            CommandLine         = "mock-adb"
            StreamDrainTimedOut = $false
        }
    }

    function Get-Pass2Harness {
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
        [System.IO.Directory]::CreateDirectory($benchDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($backupsDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($logsDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($outDir) | Out-Null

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
function Show-PieSpoofBanner { param([string]`$AdbPath, [string]`$Serial, [string]`$OutputFile = "", [switch]`$SkipTargetAssert) `$null = `$AdbPath, `$SkipTargetAssert; if (-not [string]::IsNullOrWhiteSpace(`$OutputFile)) { Save-Utf8File -Path `$OutputFile -Content "banner`n" }; return [PSCustomObject]@{ Serial = `$Serial; Model = "YT5760B"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"; VndkVersion = "28"; LowRam = "true"; PackageMgrSdk = "28"; SpoofDetected = `$true } }
function Add-HarnessTranscript { param([string]`$Kind, [string]`$Command) `$rec = [PSCustomObject]@{ kind = `$Kind; cmd = `$Command } | ConvertTo-Json -Compress; [System.IO.File]::AppendAllText(`$script:HarnessTranscriptPath, (`$rec + "`n"), (New-Object System.Text.UTF8Encoding(`$false))) }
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

    function Read-Pass2Transcript {
        param([Parameter(Mandatory = $true)][string]$TranscriptPath)
        if (-not (Test-Path -LiteralPath $TranscriptPath -PathType Leaf)) { return @() }
        $rows = @(Get-Content -LiteralPath $TranscriptPath -Encoding UTF8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
        return @($rows | ForEach-Object { $_ | ConvertFrom-Json })
    }
}

Describe "T-1: Invoke-Adb global flags, implicit target, blank -s, and batch shim blocks (0 spawns)" {
    It "hard-blocks -t, -t1, -e, -d, -H/-L forbidden targets, blank -s, implicit no-serial, and .bat/.cmd shims" {
        $blocked = Get-BlockedTvIp
        $fakeExe = Join-Path $TestDrive "never-spawned-adb.exe"
        $fakeBat = Join-Path $TestDrive "evil-adb.bat"
        $fakeCmd = Join-Path $TestDrive "evil-adb.cmd"
        $origEnvSerial = $env:ANDROID_SERIAL
        $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
        try {
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $blocked
            $env:ANDROID_SERIAL = ""
            { Invoke-Adb -AdbPath $fakeExe -Serial "SAFE_USB" -Arguments @("-t", "1", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Serial "SAFE_USB" -Arguments @("-t1", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Serial "SAFE_USB" -Arguments @("-e", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Serial "SAFE_USB" -Arguments @("-d", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Serial "SAFE_USB" -Arguments @("-H", $blocked, "devices") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Serial "SAFE_USB" -Arguments @(("-H" + $blocked), "devices") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Serial "SAFE_USB" -Arguments @("-L", ("tcp:" + $blocked + ":5037"), "devices") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Serial "SAFE_USB" -Arguments @(("-Ltcp:" + $blocked + ":5037"), "devices") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Arguments @("shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeBat -Serial "SAFE_USB" -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeCmd -Serial "SAFE_USB" -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"

            $env:ANDROID_SERIAL = "SAFE_USB"
            { Invoke-Adb -AdbPath $fakeExe -Arguments @("-s", "   ", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
            { Invoke-Adb -AdbPath $fakeExe -Arguments @("-s", "", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
            $env:ANDROID_SERIAL = $blocked + ":5555"
            { Invoke-Adb -AdbPath $fakeExe -Arguments @("-s", "   ", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
        } finally {
            $env:ANDROID_SERIAL = $origEnvSerial
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked
        }
    }

    It "does not false-block post-subcommand -d in logcat -d or install -r -d" {
        $missingExe = Join-Path $TestDrive "nonexistent-adb-binary.exe"
        # Should pass all HARD SAFETY BLOCK guards and fail only at Process.Start (missing executable)
        foreach ($argSet in @(@("logcat", "-d"), @("install", "-r", "-d", "app.apk"))) {
            $errMsg = ""
            try {
                [void](Invoke-Adb -AdbPath $missingExe -Serial "SAFE_USB" -Arguments $argSet)
            } catch {
                $errMsg = $_.Exception.Message
            }
            $errMsg | Should -Not -BeNullOrEmpty
            $errMsg | Should -Not -Match "HARD SAFETY BLOCK"
        }
    }
}

Describe "T-2: Test-ForbiddenAdbSerial IPv6 zone/embedded/port/prefix and env blocklist" {
    It "blocks IPv6 zone-IDs, embedded octal/compatible/SIIT IPv6, empty/weird ports, repeated/spaced tcp/tls, trailing dots, and +int" {
        $ip = Get-BlockedTvIp
        $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
        try {
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $ip
            $octIp = "203.0.0161.054"
            $decPadIp = "203.00.113.44"
            $hexWord = "cb00:712c"
            $intIp = "3405803820"
            $vectors = @(
                ("[::ffff:" + $ip + "%eth0]:5555"),
                ("::ffff:" + $ip + "%eth0"),
                ("[::ffff:" + $hexWord + "%eth0]:5555"),
                ("[::ffff:" + $octIp + "]:5555"),
                ("[::ffff:" + $decPadIp + "]:5555"),
                ("[::" + $ip + "]:5555"),
                ("::ffff:0:" + $ip),
                ("[::ffff:0:" + $octIp + "]:5555"),
                ($ip + ":"),
                ($ip + ":+5555"),
                ($ip + ":adb"),
                ("tcp: " + $ip + ":5555"),
                ("tcp:tcp:" + $ip + ":5555"),
                ("tls:" + $ip + ":5555"),
                ($ip + "..:5555"),
                ("+" + $intIp)
            )
            foreach ($v in $vectors) {
                Test-ForbiddenAdbSerial -CandidateSerial $v | Should -BeTrue -Because ("Vector '{0}' must be blocked" -f $v)
            }
            Test-ForbiddenAdbSerial -CandidateSerial "203.0.113.440:5555" | Should -BeFalse
            Test-ForbiddenAdbSerial -CandidateSerial "[::ffff:203.0.113.440]:5555" | Should -BeFalse
        } finally {
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked
        }
    }

    It "blocks host:port, tcp:host:port, and canonical IPv6 variants via DRIVEDECK_BLOCKED_ADB_SERIALS" {
        $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
        try {
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = "tvbox.local:5555, tcp:myhost:5555, 2001:db8::1, [2001:db8::2]:5555"
            $mustBlock = @(
                "tvbox.local",
                "tvbox.local:5555",
                "tvbox.local:5556",
                "myhost",
                "myhost:5555",
                "myhost:9999",
                "2001:0db8::1",
                "[2001:db8:0::1]:5555",
                "2001:db8::1%eth0",
                "2001:db8::2",
                "[2001:db8::2]:5556"
            )
            foreach ($hit in $mustBlock) {
                Test-ForbiddenAdbSerial -CandidateSerial $hit | Should -BeTrue -Because ("Blocked env entry must block '{0}'" -f $hit)
            }
            Test-ForbiddenAdbSerial -CandidateSerial "2001:db8::3" | Should -BeFalse
            Test-ForbiddenAdbSerial -CandidateSerial "other.local:5555" | Should -BeFalse
        } finally {
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked
        }
    }
}

Describe "T-3: Wireless TCP detection, local path safety, [bracket] paths, and unique bench directories" {
    It "detects .local mDNS, tls:, and bare IPv6 in Test-TcpAdbSerial and refuses auto-selection in Resolve-AdbDevice" {
        $v6Mapped = "::ffff:" + (Get-BlockedTvIp)
        foreach ($ep in @("adb-1234-xyz._adb-tls-connect._tcp.local", "adb-1234-xyz._adb-tls-connect._tcp.local.", "tls:203.0.113.5:5555", "fe80::1", $v6Mapped)) {
            Test-TcpAdbSerial -CandidateSerial $ep | Should -BeTrue
            $script:TcpAutoDevLine = "List of devices attached`n$ep device product:tv`n"
            Mock Invoke-Adb { return (Get-MockResult -StdOut $script:TcpAutoDevLine) }
            { Resolve-AdbDevice -AdbPath "adb.exe" } | Should -Throw "*Refusing to auto-select TCP ADB device*"
        }
    }

    It "rejects UNC, device namespaces, ADS, drive-relative, and control chars while supporting [bracket] paths and PS-root resolution" {
        foreach ($bad in @("\\host\share\a.apk", "//host/share/a.apk", "\\?\C:\a.apk", "\\.\NUL", "C:rel.apk", "file.json:ads", ("bad" + "`n" + "path"))) {
            { Assert-SafeLocalFilePath -Path $bad } | Should -Throw "*Unsafe local file path*"
            { Resolve-BenchFilePath -InputPath $bad -BenchDir $TestDrive } | Should -Throw "*Unsafe local file path*"
            { Save-Utf8File -Path $bad -Content "x" } | Should -Throw "*Unsafe local file path*"
        }

        $bracketDir = Join-Path $TestDrive "dir[with]brackets"
        $bracketFile = Join-Path $bracketDir "data.json"
        Save-Utf8File -Path $bracketFile -Content '{"ok":true}' -Atomic
        Test-Path -LiteralPath $bracketFile -PathType Leaf | Should -BeTrue
        [System.IO.File]::ReadAllText($bracketFile, [System.Text.Encoding]::UTF8) | Should -BeExactly '{"ok":true}'

        $psRoot = [System.IO.Path]::GetPathRoot((Get-Location).ProviderPath)
        $rootRelResolved = Resolve-BenchFilePath -InputPath "\drivedeck-root-rel-check.tmp" -BenchDir $TestDrive
        $rootRelResolved | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $psRoot "drivedeck-root-rel-check.tmp")))
    }

    It "creates collision-free _01 and _02 directories in New-UniqueBenchDirectory" {
        $parent = Join-Path $TestDrive "uniq-dirs[1]"
        $d0 = New-UniqueBenchDirectory -ParentDir $parent -BaseName "20261129-120000"
        $d1 = New-UniqueBenchDirectory -ParentDir $parent -BaseName "20261129-120000"
        $d2 = New-UniqueBenchDirectory -ParentDir $parent -BaseName "20261129-120000"
        (Split-Path -Leaf $d0) | Should -Be "20261129-120000"
        (Split-Path -Leaf $d1) | Should -Be "20261129-120000_01"
        (Split-Path -Leaf $d2) | Should -Be "20261129-120000_02"
        Test-Path -LiteralPath $d0 -PathType Container | Should -BeTrue
        Test-Path -LiteralPath $d1 -PathType Container | Should -BeTrue
        Test-Path -LiteralPath $d2 -PathType Container | Should -BeTrue
    }
}

Describe "T-4: Real-process Invoke-Adb pipe engine via powershell.exe (0 ADB)" {
    It "handles 80 KB concurrent stdout+stderr, Cyrillic UTF-8 + CRLF->LF, non-zero exit, timeout kill, and inherited-handle grandchild" {
        $psExe = Join-Path $env:SystemRoot "System32\WindowsPowerShell\v1.0\powershell.exe"
        $origAndroidSerial = $env:ANDROID_SERIAL
        try {
            $env:ANDROID_SERIAL = "UNITTEST_PROC"

            # 1. 80 KB concurrent stdout + stderr (anti-deadlock)
            $floodCmd = '$o = ("O" * 1024); $e = ("E" * 1024); 1..80 | ForEach-Object { [Console]::Out.WriteLine($o); [Console]::Error.WriteLine($e) }'
            $rFlood = Invoke-Adb -AdbPath $psExe -Arguments @("& { $floodCmd }") -TimeoutSec 30
            $rFlood.ExitCode | Should -Be 0
            $rFlood.StreamDrainTimedOut | Should -BeFalse
            $rFlood.StdOut.Length | Should -BeGreaterOrEqual 81920
            $rFlood.StdErr.Length | Should -BeGreaterOrEqual 81920

            # 2. Cyrillic UTF-8 + CRLF -> LF normalization (pure 7-bit ASCII source constructing real UTF-8 Cyrillic)
            $expectedCyr = ([string]([char[]]@(0x041A, 0x0435, 0x043C, 0x0435, 0x0440, 0x043E, 0x0432, 0x043E))) + "`n" + ([string]([char[]]@(0x0420, 0x0430, 0x0434, 0x0438, 0x043E))) + " 102.3`n"
            $utf8Cmd = '[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false); $s = ([string]([char[]]@(0x041A,0x0435,0x043C,0x0435,0x0440,0x043E,0x0432,0x043E))) + "`r`n" + ([string]([char[]]@(0x0420,0x0430,0x0434,0x0438,0x043E))) + " 102.3`r`n"; [Console]::Out.Write($s)'
            $rUtf8 = Invoke-Adb -AdbPath $psExe -Arguments @("& { $utf8Cmd }") -TimeoutSec 20
            $rUtf8.StdOut | Should -BeExactly $expectedCyr
            $rUtf8.StdOut | Should -Not -Match "`r"

            # 3. Non-zero throw vs -AllowNonZero
            { Invoke-Adb -AdbPath $psExe -Arguments @("& { [Console]::Error.WriteLine('FAIL_CODE'); exit 7 }") -TimeoutSec 20 } | Should -Throw "*ADB failed (exit 7)*"
            $rNz = Invoke-Adb -AdbPath $psExe -Arguments @("& { [Console]::Error.WriteLine('FAIL_CODE'); exit 7 }") -TimeoutSec 20 -AllowNonZero
            $rNz.ExitCode | Should -Be 7
            $rNz.StdErr | Should -Match "FAIL_CODE"

            # 4. Timeout kill
            { Invoke-Adb -AdbPath $psExe -Arguments @("& { Start-Sleep -Seconds 20 }") -TimeoutSec 1 } | Should -Throw "*timed out after 1s*"

            # 5. Inherited-handle grandchild: parent exits immediately after writing stdout while grandchild holds pipe open for 3.5s
            $grandchildCmd = '[Console]::Out.WriteLine("PRE_EXIT_OUTPUT_OK"); [Console]::Out.Flush(); $p = New-Object System.Diagnostics.ProcessStartInfo; $p.FileName = "powershell.exe"; $p.Arguments = "-NoProfile -NonInteractive -Command Start-Sleep -Milliseconds 3500"; $p.UseShellExecute = $false; $p.CreateNoWindow = $true; [void][System.Diagnostics.Process]::Start($p); exit 0'
            $rInherit = Invoke-Adb -AdbPath $psExe -Arguments @("& { $grandchildCmd }") -TimeoutSec 20 -WarningAction SilentlyContinue
            $rInherit.ExitCode | Should -Be 0
            $rInherit.StreamDrainTimedOut | Should -BeTrue
            $rInherit.StdOut | Should -Match "PRE_EXIT_OUTPUT_OK"
        } finally {
            $env:ANDROID_SERIAL = $origAndroidSerial
        }
    }
}

Describe "T-5: Argument and error hardening across bench-common and 04-diag" {
    It "treats exit-0 Android settings errors as read failures and rejects unsafe setting keys" {
        { Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "U1" -Namespace "global" -Key "--user" } | Should -Throw "*invalid setting key*"
        { Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "U1" -Namespace "global" -Key " -x" } | Should -Throw "*invalid setting key*"
        { Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "U1" -Namespace "global" -Key ("k`ninj") } | Should -Throw "*invalid setting key*"

        Mock Invoke-AdbShell { return (Get-MockResult -ExitCode 0 -StdOut "Can't find service: settings`n") }
        Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "U1" -Namespace "global" -Key "Headlamp" | Should -BeNullOrEmpty
        { Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "U1" -Namespace "global" -Key "Headlamp" -ThrowOnError } | Should -Throw "*Failed to read Android setting*"

        Mock Invoke-AdbShell { return (Get-MockResult -ExitCode 0 -StdOut "" -StdErr "SecurityException: Permission Denial") }
        Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "U1" -Namespace "secure" -Key "default_input_method" | Should -BeNullOrEmpty
        { Get-AndroidSettingValue -AdbPath "adb.exe" -Serial "U1" -Namespace "secure" -Key "default_input_method" -ThrowOnError } | Should -Throw "*Failed to read Android setting*"
    }

    It "hardens Assert-SafeRemoteTempPath, Test-DeviceProcessAlive, and Invoke-GalaRadioServiceCmd" {
        foreach ($badTmp in @("/data/local/tmp/.", "/data/local/tmp/..", "/data/local/tmp/sub/x", "/data/local/tmp/-rf")) {
            { Assert-SafeRemoteTempPath -RemotePath $badTmp } | Should -Throw "*Invalid remote temp path*"
        }
        { Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "U1" -ProcessName " -x" } | Should -Throw "*invalid process name*"
        { Test-DeviceProcessAlive -AdbPath "adb.exe" -Serial "U1" -ProcessName "tools.hulauncher " } | Should -Throw "*invalid process name*"

        Mock Invoke-AdbShell { throw "MUST_NOT_INVOKE_RADIO_ADB" }
        foreach ($badArgs in @("-n pkg/.Svc; reboot", "-n pkg/.Svc | id", "-n pkg/.Svc && id", '-n pkg/.Svc $(id)', "-n pkg/.Svc`nreboot", "-n pkg/.Svc > /tmp/x")) {
            { Invoke-GalaRadioServiceCmd -AdbPath "adb.exe" -Serial "U1" -StepLabel "S1" -ServiceArgs $badArgs } | Should -Throw "*disallowed*"
        }
        Should -Invoke Invoke-AdbShell -Times 0 -Exactly
    }
}

Describe "T-6: Find-LauncherCrashLines adversarial false-positive and false-negative matrix" {
    It "produces 0 hits on benign I/D logs, foreign-PID AndroidRuntime, prefix lookalikes, and pre-start am start -S kills" {
        $benign = @(
            "11-29 10:00:00.100  676  700 I ActivityManager: Process tools.hulauncher (pid 500) has died: fore TOP",
            "11-29 10:00:00.200  676  700 I ActivityManager: Start proc 12345:tools.hulauncher/u0a88 for activity tools.hulauncher/.MainActivity",
            "11-29 10:00:00.300 12345 12345 I MainActivity: checked no fatal exception during boot",
            "11-29 10:00:00.310 12345 12345 D NativeBridge: registered SIGSEGV handler for telemetry",
            "11-29 10:00:00.320 8888 8888 E AndroidRuntime: Caused by: java.lang.SecurityException: Permission Denial for tools.hulauncher/.MainActivity",
            "11-29 10:00:00.330  676  700 E ActivityManager: ANR in com.foo.tools.hulauncher",
            "11-29 10:00:00.340 7777 7777 E SomeApp : OutOfMemoryError in com.foo.tools.hulauncher"
        )
        @(Find-LauncherCrashLines -LogLines $benign -LauncherPids @("12345")) | Should -HaveCount 0
    }

    It "catches smoke-window LMK/OOM death+respawn, OutOfMemoryError, and F art / F OpenGLRenderer aborts" {
        $respawnLogs = @(
            "11-29 10:00:01.000  676  700 I ActivityManager: Start proc 20001:tools.hulauncher/u0a88 for activity tools.hulauncher/.MainActivity",
            "11-29 10:00:02.000  676  700 I ActivityManager: Process tools.hulauncher (pid 20001) has died: fore TOP",
            "11-29 10:00:02.200  676  700 I ActivityManager: Start proc 20002:tools.hulauncher/u0a88 for activity tools.hulauncher/.MainActivity"
        )
        @(Find-LauncherCrashLines -LogLines $respawnLogs -LauncherPids @("20002")) | Should -HaveCount 1

        $oomLogs = @("11-29 10:00:03.000 20002 20010 E AndroidRuntime: java.lang.OutOfMemoryError: Failed to allocate")
        @(Find-LauncherCrashLines -LogLines $oomLogs -LauncherPids @("20002")) | Should -HaveCount 1

        $artLogs = @(
            "11-29 10:00:04.000 20002 20010 F art     : runtime.cc:566] Check failed: self != nullptr",
            "11-29 10:00:04.100 20002 20011 F OpenGLRenderer: Failed to create EGLSurface"
        )
        @(Find-LauncherCrashLines -LogLines $artLogs -LauncherPids @("20002")) | Should -HaveCount 2
    }
}

Describe "T-7: 01-backup.ps1 E2E integrity and Find-LatestBackupInfo validation" {
    It "completes 01-backup.ps1 happy path with -PullRomBinaries, valid PK prev-launcher.apk, SHA-256, and atomic manifest" {
        $handler = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -ge 3 -and $Arguments[0] -eq "pull") {
        Add-Type -AssemblyName System.IO.Compression -ErrorAction SilentlyContinue
        $fs = [System.IO.File]::Open($Arguments[2], [System.IO.FileMode]::Create)
        try {
            $zip = New-Object System.IO.Compression.ZipArchive($fs, [System.IO.Compression.ZipArchiveMode]::Create, $false)
            try {
                $e = $zip.CreateEntry("AndroidManifest.xml")
                $sw = New-Object System.IO.StreamWriter($e.Open(), (New-Object System.Text.UTF8Encoding($false)))
                try { $sw.Write("<manifest/>") } finally { $sw.Dispose() }
            } finally { $zip.Dispose() }
        } finally { $fs.Dispose() }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "1 file pulled`n"; StdErr = ""; Combined = "1 file pulled`n"; Lines = @("1 file pulled") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "pm path tools.hulauncher") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:/data/app/tools.hulauncher-1/base.apk`n"; StdErr = ""; Combined = "package:/data/app/tools.hulauncher-1/base.apk`n"; Lines = @("package:/data/app/tools.hulauncher-1/base.apk") } }
    if ($Command -like "pm path *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:/system/app/Oem/Oem.apk`n"; StdErr = ""; Combined = "package:/system/app/Oem/Oem.apk`n"; Lines = @("package:/system/app/Oem/Oem.apk") } }
    if ($Command -like "cmd package resolve-activity*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "priority=0`ncom.android.launcher/.Main`n"; StdErr = ""; Combined = "priority=0`ncom.android.launcher/.Main`n"; Lines = @("priority=0", "com.android.launcher/.Main") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-bk-ok") -ScriptName "01-backup.ps1" -DeviceSerial "YT_BK1" -HandlerCode $handler
        & $h.ScriptPath -Serial "YT_BK1" -PullRomBinaries
        $LASTEXITCODE | Should -Be 0

        $bkDirs = @(Get-ChildItem -LiteralPath $h.BackupsDir -Directory)
        $bkDirs | Should -HaveCount 1
        $manifestPath = Join-Path $bkDirs[0].FullName "backup-manifest.json"
        Test-Path -LiteralPath $manifestPath -PathType Leaf | Should -BeTrue
        Test-Path -LiteralPath (Join-Path $bkDirs[0].FullName "rom-binaries\manifest.txt") -PathType Leaf | Should -BeTrue
        $manifest = (Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8) | ConvertFrom-Json
        $manifest.prevLauncherInstalled | Should -BeTrue
        $manifest.prevLauncherPulled | Should -BeTrue
        $manifest.prevLauncherSha256 | Should -Match '^[0-9a-f]{64}\z'
    }

    It "exits 1 when prev-launcher.apk pull produces 0-byte or non-PK file and throws on pm path error" {
        $handlerZero = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments.Count -ge 3 -and $Arguments[0] -eq "pull") { [System.IO.File]::WriteAllBytes($Arguments[2], [byte[]]@()) }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:/data/app/tools.hulauncher-1/base.apk`n"; StdErr = ""; Combined = "package:/data/app/tools.hulauncher-1/base.apk`n"; Lines = @("package:/data/app/tools.hulauncher-1/base.apk") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $h0 = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-bk-zero") -ScriptName "01-backup.ps1" -DeviceSerial "YT_BK0" -HandlerCode $handlerZero
        & $h0.ScriptPath -Serial "YT_BK0"
        $LASTEXITCODE | Should -Be 1

        $handlerBadPk = $handlerZero.Replace('[byte[]]@()', '[byte[]]@(0x4E, 0x4F, 0x50, 0x4B)')
        $hPk = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-bk-badpk") -ScriptName "01-backup.ps1" -DeviceSerial "YT_BKPK" -HandlerCode $handlerBadPk
        & $hPk.ScriptPath -Serial "YT_BKPK"
        $LASTEXITCODE | Should -Be 1

        $handlerPmErr = @'
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Can't find service: package`n"; StdErr = ""; Combined = "Can't find service: package`n"; Lines = @("Can't find service: package") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $hPm = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-bk-pmerr") -ScriptName "01-backup.ps1" -DeviceSerial "YT_BKPM" -HandlerCode $handlerPmErr
        { & $hPm.ScriptPath -Serial "YT_BKPM" } | Should -Throw "*Failed to query 'pm path tools.hulauncher'*"
    }

    It "marks Find-LatestBackupInfo incomplete on blank-serial corrupt manifest, missing prevLauncherSha256, or stringified booleans" {
        $r1 = Join-Path $TestDrive "bk-corrupt-blank"
        $d1 = Join-Path $r1 "20261129-100000"
        [System.IO.Directory]::CreateDirectory($d1) | Out-Null
        Save-Utf8File -Path (Join-Path $d1 "backup-manifest.json") -Content "{corrupt"
        $info1 = Find-LatestBackupInfo -BackupsRoot $r1
        $info1.BackupComplete | Should -BeFalse

        $r2 = Join-Path $TestDrive "bk-nosha"
        $d2 = Join-Path $r2 "20261129-100000"
        [System.IO.Directory]::CreateDirectory($d2) | Out-Null
        Save-Utf8File -Path (Join-Path $d2 "prev-launcher.apk") -Content "PKfake"
        Save-Utf8File -Path (Join-Path $d2 "backup-manifest.json") -Content '{"serial":"U2","prevLauncherInstalled":true,"prevLauncherPulled":true,"prevLauncherSha256":""}'
        $info2 = Find-LatestBackupInfo -BackupsRoot $r2 -DeviceSerial "U2"
        $info2.BackupComplete | Should -BeFalse

        $r3 = Join-Path $TestDrive "bk-strbool"
        $d3 = Join-Path $r3 "20261129-100000"
        [System.IO.Directory]::CreateDirectory($d3) | Out-Null
        Save-Utf8File -Path (Join-Path $d3 "prev-launcher.apk") -Content "PKfake"
        $sha = (Get-FileHash -LiteralPath (Join-Path $d3 "prev-launcher.apk") -Algorithm SHA256).Hash.ToLowerInvariant()
        Save-Utf8File -Path (Join-Path $d3 "backup-manifest.json") -Content ('{"serial":"U3","prevLauncherInstalled":true,"prevLauncherPulled":"false","prevLauncherSha256":"' + $sha + '"}')
        $info3 = Find-LatestBackupInfo -BackupsRoot $r3 -DeviceSerial "U3"
        $info3.BackupComplete | Should -BeFalse
    }
}

Describe "T-8: 02-install-and-smoke.ps1 E2E Gate-0 logcat fail-closed, PASS+dexopt+HOME, sig-mismatch, and SHA filename" {
    It "fails Gate-0 closed when logcat -d exits non-zero and never sets HOME" {
        $handler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") } }
    if ($Arguments.Count -gt 1 -and $Arguments[0] -eq "logcat" -and $Arguments[1] -eq "-d") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "logd read failure`n"; Combined = "logd read failure`n"; Lines = @() } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    if ($Command -like "am start -W -S*") { $o = "Status: ok`n"; return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @("Status: ok") } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "4444`n"; StdErr = ""; Combined = "4444`n"; Lines = @("4444") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-inst-logfail") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_G0F" -HandlerCode $handler
        $apk = Join-Path $h.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PKfake"
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant())
        $bkDir = Join-Path $h.BackupsDir "20261129-010000"
        [System.IO.Directory]::CreateDirectory($bkDir) | Out-Null
        Save-Utf8File -Path (Join-Path $bkDir "backup-manifest.json") -Content '{"serial":"YT_G0F","prevLauncherInstalled":false}'

        & $h.ScriptPath -Serial "YT_G0F" -ApkPath $apk -SetDefaultHome
        $LASTEXITCODE | Should -Be 1
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.cmd -like "*set-home-activity*" }) | Should -HaveCount 0
        $summaryFiles = @(Get-ChildItem -LiteralPath $h.LogsDir -Recurse -Filter "gate0-crash-summary.txt" -File)
        $summaryFiles | Should -HaveCount 1
        (Get-Content -LiteralPath $summaryFiles[0].FullName -Raw -Encoding UTF8) | Should -Match "logcat -d OK\s*:\s*False"
    }

    It "runs Gate-0 PASS + ART speed-profile + -SetDefaultHome + finally verifier restore, and enforces SHA filename + AllowUninstall" {
        $handler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
$script:MockInstallCount = 0
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") {
        $script:MockInstallCount++
        if ($env:MOCK_SIG_MISMATCH -eq "1" -and $script:MockInstallCount -eq 1) {
            return [PSCustomObject]@{ ExitCode = 1; StdOut = "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]`n"; StdErr = ""; Combined = "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]`n"; Lines = @("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]") }
        }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") }
    }
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "uninstall") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "1`n"; StdErr = ""; Combined = "1`n"; Lines = @("1") } }
    if ($Command -like "am start -W -S*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Status: ok`n"; StdErr = ""; Combined = "Status: ok`n"; Lines = @("Status: ok") } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "5555`n"; StdErr = ""; Combined = "5555`n"; Lines = @("5555") } }
    if ($Command -like "cmd package resolve-activity*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "tools.hulauncher/.MainActivity`n"; StdErr = ""; Combined = "tools.hulauncher/.MainActivity`n"; Lines = @("tools.hulauncher/.MainActivity") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-inst-pass") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_G0P" -HandlerCode $handler
        $apk = Join-Path $h.OutDir "launcher.apk"
        $shaFile = Join-Path $h.OutDir "apk-sha256.txt"
        Save-Utf8File -Path $apk -Content "PKfakeapk"
        $apkHash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
        $bkDir = Join-Path $h.BackupsDir "20261129-020000"
        [System.IO.Directory]::CreateDirectory($bkDir) | Out-Null
        Save-Utf8File -Path (Join-Path $bkDir "backup-manifest.json") -Content '{"serial":"YT_G0P","prevLauncherInstalled":false}'

        # Filename mismatch in apk-sha256.txt must throw without -Force
        Save-Utf8File -Path $shaFile -Content ("{0}  other.apk`n" -f $apkHash)
        { & $h.ScriptPath -Serial "YT_G0P" -ApkPath $apk } | Should -Throw "*does not match target APK*"

        # Hash-only apk-sha256.txt must pass -> full Gate-0 PASS + dexopt + SetDefaultHome + finally restore
        Save-Utf8File -Path $shaFile -Content ("{0}`n" -f $apkHash)
        $origSigFlag = $env:MOCK_SIG_MISMATCH
        try {
            $env:MOCK_SIG_MISMATCH = "0"
            & $h.ScriptPath -Serial "YT_G0P" -ApkPath $apk -SetDefaultHome
            $LASTEXITCODE | Should -Be 0
            $cmds = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $cmds | Should -Contain "cmd package compile -m speed-profile -f tools.hulauncher"
            $cmds | Should -Contain "cmd package set-home-activity tools.hulauncher/.MainActivity"
            $cmds | Should -Contain "settings put global 'verifier_verify_adb_installs' '1'"

            # Signature mismatch WITHOUT -AllowUninstall: 0 uninstall calls + verifier restored + exit 1
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:MOCK_SIG_MISMATCH = "1"
            & $h.ScriptPath -Serial "YT_G0P" -ApkPath $apk
            $LASTEXITCODE | Should -Be 1
            $cmdsNoUn = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            @($cmdsNoUn | Where-Object { $_ -like "uninstall *" }) | Should -HaveCount 0
            $cmdsNoUn | Should -Contain "settings put global 'verifier_verify_adb_installs' '1'"

            # Signature mismatch WITH -AllowUninstall: runs uninstall + clean install + exits 0
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            & $h.ScriptPath -Serial "YT_G0P" -ApkPath $apk -AllowUninstall
            $LASTEXITCODE | Should -Be 0
            $cmdsUn = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $cmdsUn | Should -Contain "uninstall tools.hulauncher"
        } finally {
            $env:MOCK_SIG_MISMATCH = $origSigFlag
        }
    }
}

Describe "T-9: 03-debloat.ps1 Rollback anti-tampering (AppOps, whitelist, stringified bools, scalar/type/size/shadowing)" {
    It "blocks unlisted AppOps, disallowed whitelist restore, stringified bools, non-scalar/oversize settings, and tampered imeChange" {
        $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-rb-tamper2") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_T9" -HandlerCode $handler

        # 1. Unlisted AppOps + unauthorized whitelistRemoved + stringified booleans + non-scalar/oversize originalValue + tampered gboardPackage/IME
        $tamperJson = @'
{
  "schemaVersion": 2,
  "serial": "YT_T9",
  "status": "completed",
  "applySafeSettings": true,
  "settingsChanges": [
    { "namespace": "system", "key": "boot_xyapkstart", "originalValue": "1", "originalWasUnset": "false", "applied": true },
    { "namespace": "global", "key": "wifi_wakeup_enabled", "originalValue": "1", "originalWasUnset": false, "applied": "false" },
    { "namespace": "global", "key": "ble_scan_always_enabled", "originalValue": ["null"], "originalWasUnset": false, "applied": true },
    { "namespace": "global", "key": "upload_apk_enable", "originalValue": {"a": 1}, "originalWasUnset": false, "applied": true }
  ],
  "applyBackgroundLockdown": true,
  "backgroundLockdownChanges": [
    {
      "package": "ru.vk.store",
      "whitelistRemoved": "false",
      "appOps": [
        { "op": "REQUEST_INSTALL_PACKAGES", "originalMode": "allow", "targetMode": "ignore", "applied": true },
        { "op": "SYSTEM_ALERT_WINDOW", "originalMode": "allow", "targetMode": "ignore", "applied": true }
      ]
    },
    {
      "package": "com.ovz.carscanner.rustore",
      "appOps": [
        { "op": "RUN_ANY_IN_BACKGROUND", "originalMode": "allow", "targetMode": "ignore", "applied": true }
      ]
    },
    {
      "package": "ru.kinopoisk",
      "whitelistRemoved": true,
      "appOps": []
    }
  ],
  "applySwitchToAospIme": true,
  "imeChange": {
    "aospAvailable": "false",
    "gboardPackage": "com.evil.pkg",
    "gboardDisabledByScript": true,
    "imeSwitched": true,
    "originalDefaultIme": "./.",
    "originalDefaultImeWasUnset": "false"
  }
}
'@
        $mPath = Join-Path $h.BackupsDir "debloat-rollback-20261129-100000.json"
        Save-Utf8File -Path $mPath -Content $tamperJson
        & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mPath
        $LASTEXITCODE | Should -Be 1
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath) | Should -HaveCount 0

        # 2. Non-object imeChange and invalid originalDefaultIme "./." (with valid bools)
        $mBadIme = Join-Path $h.BackupsDir "debloat-rollback-20261129-100001.json"
        Save-Utf8File -Path $mBadIme -Content '{"schemaVersion":2,"serial":"YT_T9","status":"completed","applySwitchToAospIme":true,"imeChange":"bad"}'
        & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mBadIme
        $LASTEXITCODE | Should -Be 1
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath) | Should -HaveCount 0

        $mDotIme = Join-Path $h.BackupsDir "debloat-rollback-20261129-100002.json"
        Save-Utf8File -Path $mDotIme -Content '{"schemaVersion":2,"serial":"YT_T9","status":"completed","applySwitchToAospIme":true,"imeChange":{"imeSwitched":true,"originalDefaultIme":"./.","originalDefaultImeWasUnset":false}}'
        & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mDotIme
        $LASTEXITCODE | Should -Be 1
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath) | Should -HaveCount 0

        # 2b. Oversize (>512 chars) originalValue rejected with 0 settings mutations
        $mLongVal = Join-Path $h.BackupsDir "debloat-rollback-20261129-100002b.json"
        Save-Utf8File -Path $mLongVal -Content ('{"schemaVersion":2,"serial":"YT_T9","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"system","key":"CURNAVIAPP","originalValue":"' + ("a" * 520) + '","originalWasUnset":false,"applied":true}]}')
        & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mLongVal
        $LASTEXITCODE | Should -Be 1
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath) | Should -HaveCount 0

        # 3. JSON scalar integer originalValue: 1 -> settings put '1'; JSON boolean true rejected on 0|1 toggle key
        $mIntVal = Join-Path $h.BackupsDir "debloat-rollback-20261129-100003.json"
        Save-Utf8File -Path $mIntVal -Content '{"schemaVersion":2,"serial":"YT_T9","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"system","key":"boot_xyapkstart","originalValue":1,"originalWasUnset":false,"applied":true}]}'
        & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mIntVal
        $LASTEXITCODE | Should -Be 0
        $intCmds = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
        $intCmds | Should -Contain "settings put system 'boot_xyapkstart' '1'"
        @($intCmds | Where-Object { $_ -like "settings delete *" }) | Should -HaveCount 0

        Remove-Item -LiteralPath $h.TranscriptPath -Force
        $mBoolVal = Join-Path $h.BackupsDir "debloat-rollback-20261129-100003b.json"
        Save-Utf8File -Path $mBoolVal -Content '{"schemaVersion":2,"serial":"YT_T9","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"system","key":"boot_xyapkstart","originalValue":true,"originalWasUnset":false,"applied":true}]}'
        & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mBoolVal
        $LASTEXITCODE | Should -Be 1
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath) | Should -HaveCount 0

        # 4. schemaVersion: [2], "+2", wrong-case serial, >2 MiB manifest, and zzz non-shadowing
        $mArrVer = Join-Path $h.BackupsDir "bad-arr.json"
        Save-Utf8File -Path $mArrVer -Content '{"schemaVersion":[2],"serial":"YT_T9","packagesDisabledByScript":[]}'
        { & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mArrVer } | Should -Throw "*not a valid debloat rollback manifest*"

        $mStrVer = Join-Path $h.BackupsDir "bad-str.json"
        Save-Utf8File -Path $mStrVer -Content '{"schemaVersion":"+2","serial":"YT_T9","packagesDisabledByScript":[]}'
        { & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mStrVer } | Should -Throw "*not a valid debloat rollback manifest*"

        $mCase = Join-Path $h.BackupsDir "bad-case.json"
        Save-Utf8File -Path $mCase -Content '{"schemaVersion":2,"serial":"yt_t9","packagesDisabledByScript":[]}'
        { & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mCase } | Should -Throw "*SAFETY BLOCK*"

        $mHuge = Join-Path $h.BackupsDir "huge.json"
        Save-Utf8File -Path $mHuge -Content ('{"schemaVersion":2,"serial":"YT_T9","pad":"' + ("x" * 2150000) + '"}')
        { & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mHuge } | Should -Throw "*exceeds maximum allowed size*"

        # Non-timestamped debloat-rollback-zzz.json must NOT shadow real timestamped manifest on auto-selection
        $hShadow = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-rb-shadow") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_SHD" -HandlerCode $handler
        Save-Utf8File -Path (Join-Path $hShadow.BackupsDir "debloat-rollback-zzz.json") -Content '{"schemaVersion":2,"serial":"YT_SHD","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"global","key":"upload_apk_enable","originalValue":"1","originalWasUnset":false,"applied":true}]}'
        Save-Utf8File -Path (Join-Path $hShadow.BackupsDir "debloat-rollback-20261129-110000.json") -Content '{"schemaVersion":2,"serial":"YT_SHD","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"system","key":"boot_xyapkstart","originalValue":"1","originalWasUnset":false,"applied":true}]}'
        & $hShadow.ScriptPath -Serial "YT_SHD" -Mode Rollback
        $LASTEXITCODE | Should -Be 0
        $shdCmds = @(Read-Pass2Transcript -TranscriptPath $hShadow.TranscriptPath | ForEach-Object { $_.cmd })
        $shdCmds | Should -Contain "settings put system 'boot_xyapkstart' '1'"
        @($shdCmds | Where-Object { $_ -like "*upload_apk_enable*" }) | Should -HaveCount 0
    }
}

Describe "T-10: 03-debloat.ps1 E2E Preview, ApplySafe full/IME guard/read-abort, idempotency, and Rollback serial filter" {
    It "executes 0 mutations in Preview and runs full ApplySafe with Gboard guard on ime set failure" {
        $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K") } }
    if ($Command -eq "pm list packages -e --user 0") {
        $o = "package:com.xyauto.theme`npackage:ru.vk.store`npackage:com.android.inputmethod.latin`npackage:com.google.android.inputmethod.latin`npackage:tools.hulauncher`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    if ($Command -eq "pm list packages -d --user 0") {
        $o = if ($env:MOCK_AFTER_DISABLE -eq "1") { "package:com.xyauto.theme`n" } else { "" }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @(if ($o) { $o.TrimEnd("`n") -split "`n" } else { @() }) }
    }
    if ($Command -eq "dumpsys deviceidle whitelist") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "user,ru.vk.store,10104`n"; StdErr = ""; Combined = "user,ru.vk.store,10104`n"; Lines = @("user,ru.vk.store,10104") } }
    if ($Command -like "am get-standby-bucket *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "10`n"; StdErr = ""; Combined = "10`n"; Lines = @("10") } }
    if ($Command -like "cmd appops get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "WAKE_LOCK: allow`n"; StdErr = ""; Combined = "WAKE_LOCK: allow`n"; Lines = @("WAKE_LOCK: allow") } }
    if ($Command -eq "settings get secure 'default_input_method'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "com.google.android.inputmethod.latin/.LatinIME`n"; StdErr = ""; Combined = "com.google.android.inputmethod.latin/.LatinIME`n"; Lines = @("com.google.android.inputmethod.latin/.LatinIME") } }
    if ($Command -eq "settings get secure 'enabled_input_methods'") {
        if ($env:MOCK_FAIL_EN_IMES -eq "1") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "binder error`n"; Combined = "binder error`n"; Lines = @() } }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "com.google.android.inputmethod.latin/.LatinIME:com.android.inputmethod.latin/.LatinIME`n"; StdErr = ""; Combined = "com.google.android.inputmethod.latin/.LatinIME:com.android.inputmethod.latin/.LatinIME`n"; Lines = @("com.google.android.inputmethod.latin/.LatinIME:com.android.inputmethod.latin/.LatinIME") }
    }
    if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    if ($Command -like "pm disable-user --user 0 'com.xyauto.theme'") {
        $env:MOCK_AFTER_DISABLE = "1"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "new state: disabled-user`n"; StdErr = ""; Combined = "new state: disabled-user`n"; Lines = @("new state: disabled-user") }
    }
    if ($Command -like "ime set *") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "Error: IME failed`n"; Combined = "Error: IME failed`n"; Lines = @() } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") }
}
'@
        $origAfter = $env:MOCK_AFTER_DISABLE
        $origFailImes = $env:MOCK_FAIL_EN_IMES
        try {
            $env:MOCK_AFTER_DISABLE = "0"
            $env:MOCK_FAIL_EN_IMES = "0"

            # Preview mode: 0 mutations
            $hPrev = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-deb-prev") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_PRV" -HandlerCode $handler
            & $hPrev.ScriptPath -Serial "YT_PRV" -Mode Preview
            $LASTEXITCODE | Should -Be 0
            $prevCmds = @(Read-Pass2Transcript -TranscriptPath $hPrev.TranscriptPath | ForEach-Object { $_.cmd })
            @($prevCmds | Where-Object { $_ -match '^(pm disable|settings put|settings delete|cmd appops set|am set-standby-bucket|ime set|cmd package compile)' }) | Should -HaveCount 0

            # enabled_input_methods read failure aborts ApplySafe cleanly before writing any manifest
            $env:MOCK_FAIL_EN_IMES = "1"
            $hAbort = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-deb-abort") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_ABT" -HandlerCode $handler
            $bkAbt = Join-Path $hAbort.BackupsDir "20261129-000001"; [System.IO.Directory]::CreateDirectory($bkAbt) | Out-Null
            Save-Utf8File -Path (Join-Path $bkAbt "backup-manifest.json") -Content '{"serial":"YT_ABT","prevLauncherInstalled":false,"backupComplete":true}'
            { & $hAbort.ScriptPath -Serial "YT_ABT" -Mode ApplySafe -SwitchToAospIme } | Should -Throw "*Failed to read Android setting*"
            @(Get-ChildItem -LiteralPath $hAbort.BackupsDir -Filter "*.json" -File -ErrorAction SilentlyContinue) | Should -HaveCount 0

            # Full ApplySafe: if ime set fails, Gboard MUST NOT be disabled
            $env:MOCK_FAIL_EN_IMES = "0"
            $env:MOCK_AFTER_DISABLE = "0"
            $hApp = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-deb-full") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_APP" -HandlerCode $handler
            $bkApp = Join-Path $hApp.BackupsDir "20261129-000002"; [System.IO.Directory]::CreateDirectory($bkApp) | Out-Null
            Save-Utf8File -Path (Join-Path $bkApp "backup-manifest.json") -Content '{"serial":"YT_APP","prevLauncherInstalled":false,"backupComplete":true}'
            & $hApp.ScriptPath -Serial "YT_APP" -Mode ApplySafe -ApplyBackgroundLockdown -SwitchToAospIme -OptimizeDailyApps
            $LASTEXITCODE | Should -Be 1
            $appCmds = @(Read-Pass2Transcript -TranscriptPath $hApp.TranscriptPath | ForEach-Object { $_.cmd })
            $appCmds | Should -Contain "dumpsys deviceidle whitelist '-ru.vk.store'"
            $appCmds | Should -Contain "am set-standby-bucket 'ru.vk.store' 'rare'"
            $appCmds | Should -Contain "cmd package compile -m speed-profile -f 'tools.hulauncher'"
            @($appCmds | Where-Object { $_ -like "*com.google.android.inputmethod.latin*" -and $_ -like "pm disable-user*" }) | Should -HaveCount 0
        } finally {
            $env:MOCK_AFTER_DISABLE = $origAfter
            $env:MOCK_FAIL_EN_IMES = $origFailImes
        }
    }

    It "writes 0 manifests on ApplySafe no-op idempotency and skips foreign-serial newer manifests on Rollback auto-select" {
        $noopHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K") } }
    if ($Command -like "pm list packages*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
    if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $hNoop = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-deb-noop") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_NOOP" -HandlerCode $noopHandler
        $bkNoop = Join-Path $hNoop.BackupsDir "20261129-000003"; [System.IO.Directory]::CreateDirectory($bkNoop) | Out-Null
        Save-Utf8File -Path (Join-Path $bkNoop "backup-manifest.json") -Content '{"serial":"YT_NOOP","prevLauncherInstalled":false,"backupComplete":true}'
        & $hNoop.ScriptPath -Serial "YT_NOOP" -Mode ApplySafe
        $LASTEXITCODE | Should -Be 0
        @(Get-ChildItem -LiteralPath $hNoop.BackupsDir -Filter "*.json" -File -ErrorAction SilentlyContinue) | Should -HaveCount 0

        $rbHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
        $hAuto = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-rb-serial") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_MINE" -HandlerCode $rbHandler
        Save-Utf8File -Path (Join-Path $hAuto.BackupsDir "debloat-rollback-20261129-150000.json") -Content '{"schemaVersion":2,"serial":"YT_OTHER","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"global","key":"upload_apk_enable","originalValue":"1","originalWasUnset":false,"applied":true}]}'
        Save-Utf8File -Path (Join-Path $hAuto.BackupsDir "debloat-rollback-20261129-140000.json") -Content '{"schemaVersion":2,"serial":"YT_MINE","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"system","key":"boot_xyapkstart","originalValue":"1","originalWasUnset":false,"applied":true}]}'
        & $hAuto.ScriptPath -Serial "YT_MINE" -Mode Rollback
        $LASTEXITCODE | Should -Be 0
        $autoCmds = @(Read-Pass2Transcript -TranscriptPath $hAuto.TranscriptPath | ForEach-Object { $_.cmd })
        $autoCmds | Should -Contain "settings put system 'boot_xyapkstart' '1'"
        @($autoCmds | Where-Object { $_ -like "*upload_apk_enable*" }) | Should -HaveCount 0
    }
}

Describe "T-11: 04-diag-and-hotfix.ps1 E2E ColdStartBench, StdErr preservation, crash-filter sync, and empty stats guard" {
    It "runs -ColdStartBench, preserves StdErr in hardware-state.txt, syncs crash log filter, and rejects empty stats" {
        { Format-BenchStatsSummary -Label "TotalTime" -Values @() } | Should -Throw "*at least one numeric sample*"

        $handler = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 1 -and $Arguments[0] -eq "logcat" -and $Arguments[1] -eq "-d") {
        $l = "11-29 10:00:01.000 100 100 F libc: signal 7 (SIGBUS) pid 100 (ools.hulauncher)`n11-29 10:00:02.000 676 700 E ActivityManager: ANR in tools.hulauncher`n11-29 10:00:03.000 100 100 I Noise: skip me`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $l; StdErr = ""; Combined = $l; Lines = @($l.TrimEnd("`n") -split "`n") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys deviceidle whitelist") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "deviceidle denied`n"; Combined = "deviceidle denied`n"; Lines = @() } }
    if ($Command -eq "dumpsys location") { return [PSCustomObject]@{ ExitCode = 2; StdOut = "partial-loc`n"; StdErr = "loc stderr`n"; Combined = "partial-loc`nloc stderr`n"; Lines = @("partial-loc") } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
    if ($Command -eq "ps -A" -or $Command -eq "ps") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "USER PID NAME`nroot 1 init`n"; StdErr = ""; Combined = "USER PID NAME`nroot 1 init`n"; Lines = @("USER PID NAME", "root 1 init") } }
    if ($Command -eq "am start -W -S -n tools.hulauncher/.MainActivity") {
        $o = "Status: ok`nLaunchState: COLD`nTotalTime: 650`nWaitTime: 670`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-diag-cold") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_DG1" -HandlerCode $handler
        & $h.ScriptPath -Serial "YT_DG1" -Tag "bench" -ColdStartBench -LogSeconds 1
        $LASTEXITCODE | Should -Be 0

        $cmds = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
        @($cmds | Where-Object { $_ -eq "am force-stop tools.hulauncher" }) | Should -HaveCount 3
        @($cmds | Where-Object { $_ -eq "am start -W -S -n tools.hulauncher/.MainActivity" }) | Should -HaveCount 3

        $logSub = @(Get-ChildItem -LiteralPath $h.LogsDir -Directory)[0].FullName
        $benchTxt = Get-Content -LiteralPath (Join-Path $logSub "cold-start-bench.txt") -Raw -Encoding UTF8
        $benchTxt | Should -Match "TotalTime stats \(n=3\): min=650 ms, avg=650\.0 ms, max=650 ms"
        $hwTxt = Get-Content -LiteralPath (Join-Path $logSub "hardware-state.txt") -Raw -Encoding UTF8
        $hwTxt | Should -Match "STDERR \(exit 1\)"
        $hwTxt | Should -Match "deviceidle denied"
        $hwTxt | Should -Match "loc stderr"
        $filtTxt = Get-Content -LiteralPath (Join-Path $logSub "logcat-filtered.txt") -Raw -Encoding UTF8
        $filtTxt | Should -Match "SIGBUS"
        $filtTxt | Should -Match "ANR in"
        $filtTxt | Should -Not -Match "skip me"
    }
}

Describe "T-12: build.ps1 AST, static security contract, Find-ApkSignerJar, and Test-IsJdk17" {
    It "enforces StrictMode, zero sibling-repo leaks, -LiteralPath, no apksigner.bat, verify-before-copy, and finally restore" {
        $buildPath = Join-Path $script:RepoRootDir "build.ps1"
        $raw = Get-Content -LiteralPath $buildPath -Raw -Encoding UTF8
        $raw | Should -Match 'Set-StrictMode\s+-Version\s+Latest'
        $raw | Should -Not -Match ([regex]::Escape(("intelligent" + "-bell")))
        $raw | Should -Not -Match 'apksigner\.bat'
        $raw | Should -Not -Match '\b(?:Test-Path|Copy-Item|Get-FileHash|Get-Item|Out-File)\s+(?:-[A-Za-z]+\s+)*-Path\b'

        $idxVerify = $raw.IndexOf("verify --min-sdk-version")
        $idxStage = $raw.IndexOf("launcher.apk")
        $idxVerify | Should -BeGreaterThan 0
        $idxCopyRelease = $raw.IndexOf('[System.IO.File]::Copy($ReleaseApk')
        $idxPublish = $raw.IndexOf('Publish-StagedBuildArtifact -OutDir')
        $idxCopyRelease | Should -BeGreaterThan 0
        $idxCopyRelease | Should -BeLessThan $idxVerify
        $idxPublish | Should -BeGreaterThan $idxVerify
        $idxStage | Should -BeGreaterThan 0
        $raw | Should -Match 'finally\s*\{[\s\S]*\$env:JAVA_HOME\s*=\s*\$origJavaHome[\s\S]*\$env:Path\s*=\s*\$origPath[\s\S]*Pop-Location'
    }

    It "selects newest versioned apksigner.jar in Find-ApkSignerJar and rejects JRE-only dirs in Test-IsJdk17 without leaking ErrorActionPreference" {
        $fakeSdkRoot = Join-Path $TestDrive "fake-repo-sdk"
        $bt34 = Join-Path $fakeSdkRoot ".android-sdk\build-tools\34.0.0\lib"
        $bt35Rc = Join-Path $fakeSdkRoot ".android-sdk\build-tools\35.0.0-rc1\lib"
        $bt35 = Join-Path $fakeSdkRoot ".android-sdk\build-tools\35.0.1\lib"
        [System.IO.Directory]::CreateDirectory($bt34) | Out-Null
        [System.IO.Directory]::CreateDirectory($bt35Rc) | Out-Null
        [System.IO.Directory]::CreateDirectory($bt35) | Out-Null
        Save-Utf8File -Path (Join-Path $bt34 "apksigner.jar") -Content "jar34"
        Save-Utf8File -Path (Join-Path $bt35Rc "apksigner.jar") -Content "jar35rc"
        Save-Utf8File -Path (Join-Path $bt35 "apksigner.jar") -Content "jar351"

        $origAh = $env:ANDROID_HOME
        $origAsr = $env:ANDROID_SDK_ROOT
        try {
            $env:ANDROID_HOME = ""
            $env:ANDROID_SDK_ROOT = ""
            $picked = Find-ApkSignerJar -Root $fakeSdkRoot
            $picked | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $bt35 "apksigner.jar")))
        } finally {
            $env:ANDROID_HOME = $origAh
            $env:ANDROID_SDK_ROOT = $origAsr
        }

        # JRE-only dir (has java.exe, lacks javac.exe) must return $false and leave ErrorActionPreference intact
        $jreDir = Join-Path $TestDrive "jre-only\bin"
        [System.IO.Directory]::CreateDirectory($jreDir) | Out-Null
        Save-Utf8File -Path (Join-Path $jreDir "java.exe") -Content "stub"
        $beforePref = $ErrorActionPreference
        $ErrorActionPreference = "Stop"
        try {
            Test-IsJdk17 -JdkDir (Join-Path $TestDrive "jre-only") | Should -BeFalse
            $ErrorActionPreference | Should -Be "Stop"
        } finally {
            $ErrorActionPreference = $beforePref
        }
    }
}

Describe "T-13: Offline Node tests for scripts/build_siberia_mbtiles.mjs (0 network)" {
    It "verifies tile math, PNG validation, 1072-tile plan, CLI flag parsing, corrupt DB cleanup, and failed-build preservation" {
        $mjsPath = Join-Path $script:RepoRootDir "scripts\build_siberia_mbtiles.mjs"
        $mjsUrl = ([System.Uri]$mjsPath).AbsoluteUri
        $workDir = Join-Path $TestDrive "mbtiles-node-test"
        [System.IO.Directory]::CreateDirectory($workDir) | Out-Null

        $nodeTestScript = @"
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import {
  latLonToTile,
  osmYToTmsY,
  isValidPngBuffer,
  buildTilePlan,
  parseCliArgs,
  main
} from '$mjsUrl';

const workDir = $($workDir | ConvertTo-Json);

// 1. latLonToTile clamping and bounds
const nw = latLonToTile(90, -180, 10);
assert.deepEqual(nw, { x: 0, y: 0 });
const se = latLonToTile(-90, 180, 10);
assert.deepEqual(se, { x: 1023, y: 1023 });
assert.throws(() => latLonToTile(55, 86, 23), RangeError);

// 2. osmYToTmsY high-zoom safety
assert.equal(osmYToTmsY(0, 22), (2 ** 22) - 1);
assert.throws(() => osmYToTmsY(0, 23), RangeError);

// 3. isValidPngBuffer (8B sig + CRC-verified IHDR + IDAT + 12B IEND + stub rejection)
function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
  }
  return (c ^ 0xffffffff) >>> 0;
}
function makeChunk(type, data) {
  const out = Buffer.alloc(12 + data.length);
  out.writeUInt32BE(data.length, 0);
  out.write(type, 4, 'ascii');
  data.copy(out, 8);
  out.writeUInt32BE(crc32(out.subarray(4, 8 + data.length)), 8 + data.length);
  return out;
}
function makePng(totalLen) {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdrData = Buffer.alloc(13, 0);
  ihdrData.writeUInt32BE(256, 0); ihdrData.writeUInt32BE(256, 4); ihdrData[8] = 8; ihdrData[9] = 6;
  const ihdr = makeChunk('IHDR', ihdrData);
  const iend = makeChunk('IEND', Buffer.alloc(0));
  if (totalLen < 67) return Buffer.concat([sig, ihdr, iend]).subarray(0, totalLen);
  const idatPayloadLen = Math.max(0, totalLen - (sig.length + ihdr.length + 12 + iend.length));
  return Buffer.concat([sig, ihdr, makeChunk('IDAT', Buffer.alloc(idatPayloadLen, 0x41)), iend]);
}
assert.equal(isValidPngBuffer(makePng(80)), true);
assert.equal(isValidPngBuffer(makePng(66)), false);
assert.equal(isValidPngBuffer(makePng(6987)), false);
assert.equal(isValidPngBuffer(makePng(6725)), false);
assert.equal(isValidPngBuffer(makePng(2049)), false);
const trunc4 = Buffer.alloc(604, 0x41);
Buffer.from([0x89, 0x50, 0x4e, 0x47]).copy(trunc4, 0);
assert.equal(isValidPngBuffer(trunc4), false);

// 4. buildTilePlan exact 1072 tiles
const plan = buildTilePlan();
assert.equal(plan.length, 1072);

// 5. parseCliArgs strictness
assert.throws(() => parseCliArgs(['--out', '--dry-run']));
assert.throws(() => parseCliArgs(['--out']));
assert.throws(() => parseCliArgs(['--dryrun']));
const okCli = parseCliArgs(['--dry-run', '--allow-partial', '--out', path.join(workDir, 'x.mbtiles'), '--cache', path.join(workDir, 'c')]);
assert.equal(okCli.dryRun, true);
assert.equal(okCli.allowPartial, true);

// 6. Corrupt existing DB handle cleanup (no Windows EBUSY) + metadata PRIMARY KEY
const corruptOut = path.join(workDir, 'corrupt.mbtiles');
const badDb = new DatabaseSync(corruptOut);
badDb.exec('CREATE TABLE not_tiles (id INTEGER);');
badDb.close();
const goodPng = makePng(96);
const rOk = await main(['--out', corruptOut, '--cache', path.join(workDir, 'cache1')], {
  plan: [{ z: 6, x: 0, y: 0 }],
  downloadTile: async () => goodPng,
  delayMs: 0,
  failDelayMs: 0
});
assert.equal(rOk.replaced, true);
assert.equal(rOk.downloaded, 1);
const verifyDb = new DatabaseSync(corruptOut, { readOnly: true });
const metaSql = verifyDb.prepare("SELECT sql FROM sqlite_master WHERE type='table' AND name='metadata'").get();
assert.match(metaSql.sql, /PRIMARY KEY/i);
verifyDb.close();

// 7. Failed build preserves existing OUTPUT_MBTILES intact and cleans .tmp
const beforeBytes = fs.readFileSync(corruptOut);
process.exitCode = 0;
const rFail = await main(['--out', corruptOut, '--cache', path.join(workDir, 'cache-empty')], {
  plan: [{ z: 6, x: 0, y: 0 }, { z: 6, x: 0, y: 1 }],
  downloadTile: async () => { throw new Error('OFFLINE_SIMULATED'); },
  delayMs: 0,
  failDelayMs: 0
});
assert.equal(rFail.replaced, false);
assert.equal(rFail.failed, 1);
assert.equal(process.exitCode, 1);
assert.equal(Buffer.compare(fs.readFileSync(corruptOut), beforeBytes), 0);
const leftoverTmp = fs.readdirSync(workDir).filter((f) => f.endsWith('.tmp'));
assert.equal(leftoverTmp.length, 0);
console.log('NODE_MBTILES_ALL_PASS');
"@
        $nodeScriptPath = Join-Path $workDir "run-mbtiles-tests.mjs"
        Save-Utf8File -Path $nodeScriptPath -Content $nodeTestScript

        $prevEap = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            $nodeOut = (& node $nodeScriptPath 2>&1) -join "`n"
            $nodeExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        $nodeOut | Should -Match "NODE_MBTILES_ALL_PASS"
        $nodeExit | Should -Be 1 -Because "Final failed-build check intentionally sets process.exitCode = 1 after all assertions pass"
    }
}

Describe "T-14: Full AST (0 errors), zero-leak across ALL PowerShell scripts, and Node syntax check" {
    It "parses all 8 tools/bench/*.ps1 files and build.ps1 with 0 AST errors and 0 personal/sibling leaks" {
        $psFiles = @(
            (Join-Path $script:BenchRootDir "bench-common.ps1"),
            (Join-Path $script:BenchRootDir "01-backup.ps1"),
            (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1"),
            (Join-Path $script:BenchRootDir "03-debloat.ps1"),
            (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1"),
            (Join-Path $script:BenchRootDir "Bench.Tests.ps1"),
            (Join-Path $script:BenchRootDir "Bench.Interactions.Tests.ps1"),
            (Join-Path $script:BenchRootDir "Bench.Pass2.Tests.ps1"),
            (Join-Path $script:RepoRootDir "build.ps1")
        )
        $leakPatterns = @(
            ("8PSSNF" + "WKTWQOWCY5"),
            ("66:1E:11:" + "10:D4:43"),
            ("192." + "168."),
            ("Users" + "\" + "Will"),
            ("intelligent" + "-bell")
        )
        foreach ($fullPath in $psFiles) {
            Test-Path -LiteralPath $fullPath -PathType Leaf | Should -BeTrue
            $tokens = $null
            $parseErrors = $null
            $null = [System.Management.Automation.Language.Parser]::ParseFile($fullPath, [ref]$tokens, [ref]$parseErrors)
            @($parseErrors) | Should -HaveCount 0 -Because ("AST error in {0}" -f $fullPath)
            $rawText = Get-Content -LiteralPath $fullPath -Raw -Encoding UTF8
            foreach ($pat in $leakPatterns) {
                $rawText | Should -Not -Match ([regex]::Escape($pat)) -Because ("Leak pattern found in {0}" -f $fullPath)
            }
        }
    }

    It "passes node --check on scripts/build_siberia_mbtiles.mjs" {
        $mjsPath = Join-Path $script:RepoRootDir "scripts\build_siberia_mbtiles.mjs"
        $prevEap = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            $null = & node --check $mjsPath 2>&1
            $checkExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        $checkExit | Should -Be 0
    }
}

Describe "T-15: Audit regression tests for BENCH-1 through BENCH-8" {
    It "BENCH-1 & BENCH-3: blocks clustered ADB flags, bad -P, CR/LF serial, and trailing dot/space batch shims; resolves local.properties adb" {
        foreach ($badFlag in @("-as", "-ad", "-ae", "-at", "-aH", "-aL", "--version", "-x")) {
            { Invoke-Adb -AdbPath "adb.exe" -Serial "U1" -Arguments @($badFlag, "devices") } | Should -Throw "*HARD SAFETY BLOCK*"
        }
        foreach ($badPortArgs in @(
            @("-P"),
            @("-P", "0", "devices"),
            @("-P", "70000", "devices"),
            @("-Pabc", "devices")
        )) {
            { Invoke-Adb -AdbPath "adb.exe" -Serial "U1" -Arguments $badPortArgs } | Should -Throw "*HARD SAFETY BLOCK*"
        }
        { Invoke-Adb -AdbPath "adb.exe" -Serial ("U1`nFAKE") -Arguments @("devices") } | Should -Throw "*newline*"
        { Invoke-Adb -AdbPath "adb.exe" -Serial ("U1`rFAKE") -Arguments @("devices") } | Should -Throw "*newline*"
        { Invoke-Adb -AdbPath "C:\tools\adb.bat ." -Serial "U1" -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"
        { Invoke-Adb -AdbPath "C:\tools\adb.cmd. . " -Serial "U1" -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"

        $fakeRepo = Join-Path $TestDrive "bench3-repo"
        $fakeBench = Join-Path $fakeRepo "tools\bench"
        $fakeSdk = Join-Path $TestDrive "bench3-sdk"
        $fakePt = Join-Path $fakeSdk "platform-tools"
        [System.IO.Directory]::CreateDirectory($fakeBench) | Out-Null
        [System.IO.Directory]::CreateDirectory($fakePt) | Out-Null
        $fakeAdb = Join-Path $fakePt "adb.exe"
        Save-Utf8File -Path $fakeAdb -Content "MZ"
        $escapedSdk = $fakeSdk.Replace('\', '\\').Replace(':', '\:')
        Save-Utf8File -Path (Join-Path $fakeRepo "local.properties") -Content ("sdk.dir={0}`n" -f $escapedSdk)

        $origAh = $env:ANDROID_HOME
        $origAsr = $env:ANDROID_SDK_ROOT
        $origLa = $env:LOCALAPPDATA
        try {
            $env:ANDROID_HOME = "\\attacker\share\sdk"
            $env:ANDROID_SDK_ROOT = ""
            $env:LOCALAPPDATA = Join-Path $TestDrive "empty-localappdata"
            $foundAdb = Find-AdbExecutable -BenchDir $fakeBench
            $foundAdb | Should -Be ([System.IO.Path]::GetFullPath($fakeAdb))
        } finally {
            $env:ANDROID_HOME = $origAh
            $env:ANDROID_SDK_ROOT = $origAsr
            $env:LOCALAPPDATA = $origLa
        }
    }

    It "BENCH-2 & BENCH-4: rejects ancestor junctions and DOS device names, and writes atomically with zero .tmp residue" {
        foreach ($dosPath in @(
            (Join-Path $TestDrive "CON"),
            (Join-Path $TestDrive "NUL.json"),
            (Join-Path $TestDrive "sub\PRN.txt"),
            (Join-Path $TestDrive "COM1\file.txt"),
            (Join-Path $TestDrive "LPT9.log"),
            (Join-Path $TestDrive "AUX")
        )) {
            { Assert-SafeLocalFilePath -Path $dosPath } | Should -Throw "*DOS device*"
        }
        $safeNormal = Join-Path $TestDrive "console.txt"
        Assert-SafeLocalFilePath -Path $safeNormal | Should -Be ([System.IO.Path]::GetFullPath($safeNormal))

        $jTarget = Join-Path $TestDrive "junc-target"
        $jLink = Join-Path $TestDrive "junc-link"
        [System.IO.Directory]::CreateDirectory($jTarget) | Out-Null
        $null = & cmd.exe /c ("mklink /J `"{0}`" `"{1}`"" -f $jLink, $jTarget) 2>&1
        try {
            { Assert-SafeLocalFilePath -Path (Join-Path $jLink "nested\child.json") } | Should -Throw "*reparse*"
        } finally {
            if (Test-Path -LiteralPath $jLink) {
                $null = & cmd.exe /c ("rmdir `"{0}`"" -f $jLink) 2>&1
            }
        }

        $atomFile = Join-Path $TestDrive "bench4-atomic.txt"
        Save-Utf8File -Path $atomFile -Content "v1" -Atomic
        Save-Utf8File -Path $atomFile -Content "v2" -Atomic
        (Get-Content -LiteralPath $atomFile -Raw -Encoding UTF8) | Should -BeExactly "v2"
        @(Get-ChildItem -LiteralPath $TestDrive -Filter "bench4-atomic.txt.*.tmp" -File -ErrorAction SilentlyContinue) | Should -HaveCount 0
    }

    It "BENCH-5: treats 'Package tools.hulauncher not found' as not-installed in 01-backup while aborting on sh/command not found" {
        $handler = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") {
        if ($env:MOCK_PM_MODE -eq "pkg_not_found") {
            return [PSCustomObject]@{ ExitCode = 1; StdOut = "Package tools.hulauncher not found`n"; StdErr = ""; Combined = "Package tools.hulauncher not found`n"; Lines = @("Package tools.hulauncher not found") }
        }
        return [PSCustomObject]@{ ExitCode = 127; StdOut = "sh: pm: inaccessible or not found`n"; StdErr = ""; Combined = "sh: pm: inaccessible or not found`n"; Lines = @("sh: pm: inaccessible or not found") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $origMode = $env:MOCK_PM_MODE
        try {
            $env:MOCK_PM_MODE = "pkg_not_found"
            $hOk = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-b5-ok") -ScriptName "01-backup.ps1" -DeviceSerial "YT_B5" -HandlerCode $handler
            & $hOk.ScriptPath -Serial "YT_B5"
            $LASTEXITCODE | Should -Be 0

            $env:MOCK_PM_MODE = "sh_not_found"
            $hErr = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-b5-err") -ScriptName "01-backup.ps1" -DeviceSerial "YT_B5" -HandlerCode $handler
            { & $hErr.ScriptPath -Serial "YT_B5" } | Should -Throw "*Failed to query 'pm path tools.hulauncher'*"
        } finally {
            $env:MOCK_PM_MODE = $origMode
        }
    }

    It "BENCH-6, BENCH-7 & BENCH-8: enforces fail-closed Find-LatestBackupInfo, NotificationListener settings fallback, and ProfileInstaller broadcast order" {
        $bkRoot = Join-Path $TestDrive "bench6-backups"
        $bk1 = Join-Path $bkRoot "20261129-100000"
        [System.IO.Directory]::CreateDirectory($bk1) | Out-Null
        Save-Utf8File -Path (Join-Path $bk1 "backup-manifest.json") -Content '{"serial":"YT_B6"}'
        Save-Utf8File -Path (Join-Path $bk1 "home-resolver.txt") -Content "priority=0`nandroid/com.android.internal.app.ResolverActivity`n"
        $infoMissing = Find-LatestBackupInfo -BackupsRoot $bkRoot -DeviceSerial "YT_B6"
        $infoMissing | Should -Not -BeNullOrEmpty
        $infoMissing.BackupComplete | Should -BeFalse
        $infoMissing.BackupIncompleteReason | Should -Match "prevLauncherInstalled"
        $infoMissing.SavedHome | Should -Be ""
        Find-LatestBackupInfo -BackupsRoot $bkRoot -DeviceSerial "yt_b6" | Should -BeNullOrEmpty

        # BENCH-7: allow_listener fails -> settings put fallback merges existing listener + verifies
        $script:MockListenersVal = "com.other/.Listener"
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "cmd notification allow_listener *") {
                return (Get-MockResult -ExitCode 1 -StdErr "Unknown command")
            }
            if ($Command -like "settings put secure 'enabled_notification_listeners' *") {
                $script:MockListenersVal = "com.other/.Listener:tools.hulauncher/tools.hulauncher.service.MediaNotificationListener"
                return (Get-MockResult -ExitCode 0 -StdOut "")
            }
            if ($Command -eq "dumpsys notification") {
                return (Get-MockResult -ExitCode 0 -StdOut "  Live listeners (1):`n    ManagedServiceInfo[component=ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener},connection=<conn>]`n")
            }
            return (Get-MockResult -ExitCode 0 -StdOut "")
        }
        Mock Get-AndroidSettingValue { return $script:MockListenersVal }
        $nlRes = Enable-LauncherNotificationListener -AdbPath "adb.exe" -Serial "YT_B7" -WarningAction SilentlyContinue
        $nlRes.UsedFallback | Should -BeTrue
        $nlRes.Verified | Should -BeTrue
        Should -Invoke Invoke-AdbShell -Times 1 -Exactly -ParameterFilter {
            $Command -eq "settings put secure 'enabled_notification_listeners' 'com.other/.Listener:tools.hulauncher/tools.hulauncher.service.MediaNotificationListener'"
        }

        # BENCH-7 unverified fallback emits low_ram=true note
        Mock Get-AndroidSettingValue { return "com.other/.Listener" }
        $nlWarns = $null
        $nlFail = Enable-LauncherNotificationListener -AdbPath "adb.exe" -Serial "YT_B7" -WarningVariable nlWarns -WarningAction SilentlyContinue
        $nlFail.Verified | Should -BeFalse
        (($nlWarns | ForEach-Object { $_.ToString() }) -join "`n") | Should -Match "low_ram=true"

        # BENCH-7 read failure ($null, distinct from unset "null") MUST skip settings put to avoid wiping existing listeners
        Mock Get-AndroidSettingValue { return $null }
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "settings put *") { throw "MUST_NOT_CLOBBER_LISTENERS_ON_NULL_READ" }
            return (Get-MockResult -ExitCode 1 -StdErr "transient failure")
        }
        $nlNullWarns = $null
        $nlNullRes = Enable-LauncherNotificationListener -AdbPath "adb.exe" -Serial "YT_B7_NULL" -WarningVariable nlNullWarns -WarningAction SilentlyContinue
        $nlNullRes.UsedFallback | Should -BeFalse
        $nlNullRes.Verified | Should -BeFalse
        Should -Invoke Invoke-AdbShell -Times 0 -Exactly -ParameterFilter { $Serial -eq "YT_B7_NULL" -and $Command -like "settings put *" }
        (($nlNullWarns | ForEach-Object { $_.ToString() }) -join "`n") | Should -Match "preventing overwrite"

        # BENCH-8: ProfileInstaller broadcast MUST execute strictly before cmd package compile
        $script:B8Seq = New-Object System.Collections.Generic.List[string]
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            $script:B8Seq.Add($Command)
            if ($Command -like "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE *") {
                return (Get-MockResult -ExitCode 0 -StdOut "Broadcast completed: result=1`n")
            }
            if ($Command -eq "dumpsys package dexopt") {
                return (Get-MockResult -ExitCode 0 -StdOut "  [tools.hulauncher]`n    arm: [status=speed-profile] [reason=cmdline]`n")
            }
            return (Get-MockResult -ExitCode 0 -StdOut "Success`n")
        }
        $b8Dir = Join-Path $TestDrive "bench8-logs"
        [System.IO.Directory]::CreateDirectory($b8Dir) | Out-Null
        $artRes = Invoke-LauncherArtProfileCompile -AdbPath "adb.exe" -Serial "YT_B8" -LogDir $b8Dir
        $artRes.ProfileResultCode | Should -Be 1
        $artRes.SpeedProfileAchieved | Should -BeTrue
        $idxProf = $script:B8Seq.IndexOf("am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE -n tools.hulauncher/androidx.profileinstaller.ProfileInstallReceiver")
        $idxComp = $script:B8Seq.IndexOf("cmd package compile -m speed-profile -f tools.hulauncher")
        $idxProf | Should -Be 0
        $idxComp | Should -BeGreaterThan $idxProf
    }
}

Describe "T-16: Audit regression tests for BENCH-9 through BENCH-14" {
    It "BENCH-9: maps standby bucket 50/never, refuses downgrading never->rare, and restores never on rollback" {
        ConvertTo-StandbyBucketName -RawValue "50" | Should -Be "never"
        ConvertTo-StandbyBucketName -RawValue "never" | Should -Be "never"
        Get-StandbyBucketRank -BucketName "never" | Should -BeGreaterThan (Get-StandbyBucketRank -BucketName "rare")
        Test-StandbyBucketShouldChange -CurrentBucket "never" -TargetBucket "rare" | Should -BeFalse
        Test-StandbyBucketShouldChange -CurrentBucket "rare" -TargetBucket "rare" | Should -BeFalse
        Test-StandbyBucketShouldChange -CurrentBucket "active" -TargetBucket "rare" | Should -BeTrue
        Test-StandbyBucketShouldChange -CurrentBucket "frequent" -TargetBucket "rare" | Should -BeTrue

        $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-b9-never") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B9" -HandlerCode $handler
        $mPath = Join-Path $h.BackupsDir "debloat-rollback-20261129-160000.json"
        Save-Utf8File -Path $mPath -Content '{"schemaVersion":2,"serial":"YT_B9","status":"completed","applyBackgroundLockdown":true,"backgroundLockdownChanges":[{"package":"ru.kinopoisk","standbyBucketApplied":true,"originalStandbyBucket":"never","targetStandbyBucket":"rare","appOps":[]}]}'
        & $h.ScriptPath -Serial "YT_B9" -Mode Rollback -RollbackFile $mPath
        $LASTEXITCODE | Should -Be 0
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd }) | Should -Contain "am set-standby-bucket 'ru.kinopoisk' 'never'"
    }

    It "BENCH-10 & BENCH-11: rejects unknown IME, enforces enabled_input_methods before ime set, validates settings keys, skips junction rollback, fails closed on tampered packages, and prefers user whitelist" {
        # Whitelist preference: user beats system when both appear
        $wlInfo = Test-PackageInDeviceIdleWhitelist -Lines @("system,ru.vk.store,10104", "user,ru.vk.store,10104") -PackageName "ru.vk.store"
        $wlInfo.InWhitelist | Should -BeTrue
        $wlInfo.Scope | Should -Be "user"

        # Case-insensitive deny-guard check
        { Assert-PackageSafeToDisable -PackageName "TOOLS.HULAUNCHER" -AllowSet $allowSet -DenySet $denySet } | Should -Throw "*DENY-GUARD BLOCK*"
        { Assert-PackageSafeToDisable -PackageName "COM.ANDROID.SYSTEMUI" -AllowSet $allowSet -DenySet $denySet } | Should -Throw "*DENY-GUARD BLOCK*"

        # Per-key rollback setting value validation
        Test-SafeRollbackSettingValue -Namespace "system" -Key "boot_xyapkstart" -Value "0" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "system" -Key "boot_xyapkstart" -Value "1" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "system" -Key "boot_xyapkstart" -Value "2" | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "system" -Key "boot_xyapkstart" -Value "--user" | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "system" -Key "CURNAVIAPP" -Value "" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "system" -Key "CURNAVIAPP" -Value "ru.yandex.yandexmaps" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "system" -Key "CURNAVIAPP" -Value "--user 0" | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "global" -Key "network_recommendations_enabled" -Value "-1" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "network_recommendations_enabled" -Value "0" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "network_recommendations_enabled" -Value "1" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "network_recommendations_enabled" -Value "-2" | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "global" -Key "network_recommendations_enabled" -Value "--user" | Should -BeFalse

        $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "ime list -a -s") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "com.android.inputmethod.latin/.LatinIME`n"; StdErr = ""; Combined = "com.android.inputmethod.latin/.LatinIME`n"; Lines = @("com.android.inputmethod.latin/.LatinIME") }
    }
    if ($Command -like "pm enable --user 0 *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "new state: enabled`n"; StdErr = ""; Combined = "new state: enabled`n"; Lines = @("new state: enabled") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-b10-11") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B10" -HandlerCode $handler

        # Tampered unknown IME package + --user setting value + tampered baseline stub -> exit 1 & 0 forbidden mutations
        $mBad = Join-Path $h.BackupsDir "debloat-rollback-20261129-170000.json"
        Save-Utf8File -Path $mBad -Content '{"schemaVersion":2,"serial":"YT_B10","status":"completed","packagesDisabledByScript":["com.google.android.apps.maps"],"applySafeSettings":true,"settingsChanges":[{"namespace":"system","key":"CURNAVIAPP","originalValue":"--user","originalWasUnset":false,"applied":true}],"applySwitchToAospIme":true,"imeChange":{"imeSwitched":true,"originalDefaultIme":"com.evil.ime/.HackIme","originalDefaultImeWasUnset":false,"originalEnabledImes":"com.evil.ime/.HackIme","originalEnabledImesWasUnset":false}}'
        & $h.ScriptPath -Serial "YT_B10" -Mode Rollback -RollbackFile $mBad
        $LASTEXITCODE | Should -Be 1
        $badCmds = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
        @($badCmds | Where-Object { $_ -like "*evil*" -or $_ -like "*--user*" -or $_ -like "*apps.maps*" }) | Should -HaveCount 0

        # Valid Pie -1 rollback for global/network_recommendations_enabled succeeds cleanly
        Remove-Item -LiteralPath $h.TranscriptPath -Force
        $mNetRec = Join-Path $h.BackupsDir "debloat-rollback-20261129-170050.json"
        Save-Utf8File -Path $mNetRec -Content '{"schemaVersion":2,"serial":"YT_B10","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"global","key":"network_recommendations_enabled","originalValue":"-1","originalWasUnset":false,"applied":true}]}'
        & $h.ScriptPath -Serial "YT_B10" -Mode Rollback -RollbackFile $mNetRec
        $LASTEXITCODE | Should -Be 0
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd }) | Should -Contain "settings put global 'network_recommendations_enabled' '-1'"

        # Valid IME rollback restores enabled_input_methods STRICTLY BEFORE ime enable / ime set
        Remove-Item -LiteralPath $h.TranscriptPath -Force
        $mOrder = Join-Path $h.BackupsDir "debloat-rollback-20261129-170100.json"
        Save-Utf8File -Path $mOrder -Content '{"schemaVersion":2,"serial":"YT_B10","status":"completed","applySwitchToAospIme":true,"imeChange":{"gboardPackage":"com.google.android.inputmethod.latin","gboardDisabledByScript":true,"imeSwitched":true,"originalDefaultIme":"com.google.android.inputmethod.latin/.LatinIME","originalDefaultImeWasUnset":false,"originalEnabledImes":"com.google.android.inputmethod.latin/.LatinIME:com.android.inputmethod.latin/.LatinIME","originalEnabledImesWasUnset":false}}'
        & $h.ScriptPath -Serial "YT_B10" -Mode Rollback -RollbackFile $mOrder
        $LASTEXITCODE | Should -Be 0
        $ordCmds = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
        $idxGb = [Array]::IndexOf($ordCmds, "pm enable --user 0 'com.google.android.inputmethod.latin'")
        $idxEnImes = [Array]::IndexOf($ordCmds, "settings put secure 'enabled_input_methods' 'com.google.android.inputmethod.latin/.LatinIME:com.android.inputmethod.latin/.LatinIME'")
        $idxImeEn = [Array]::IndexOf($ordCmds, "ime enable 'com.google.android.inputmethod.latin/.LatinIME'")
        $idxImeSet = [Array]::IndexOf($ordCmds, "ime set 'com.google.android.inputmethod.latin/.LatinIME'")
        $idxGb | Should -BeGreaterOrEqual 0
        $idxEnImes | Should -BeGreaterThan $idxGb
        $idxImeEn | Should -BeGreaterThan $idxEnImes
        $idxImeSet | Should -BeGreaterThan $idxImeEn

        # Auto-discovery rejects junction BackupsRoot (fail-closed)
        $hJunc = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-b11-junc") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B11J" -HandlerCode $handler
        $realBkTarget = Join-Path $TestDrive "e2e-b11-real-target"
        [System.IO.Directory]::CreateDirectory($realBkTarget) | Out-Null
        Save-Utf8File -Path (Join-Path $realBkTarget "debloat-rollback-20261129-180000.json") -Content '{"schemaVersion":2,"serial":"YT_B11J","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"system","key":"boot_xyapkstart","originalValue":"1","originalWasUnset":false,"applied":true}]}'
        Remove-Item -LiteralPath $hJunc.BackupsDir -Recurse -Force
        $null = & cmd.exe /c ("mklink /J `"{0}`" `"{1}`"" -f $hJunc.BackupsDir, $realBkTarget) 2>&1
        try {
            { & $hJunc.ScriptPath -Serial "YT_B11J" -Mode Rollback } | Should -Throw "*reparse*"
        } finally {
            if (Test-Path -LiteralPath $hJunc.BackupsDir) {
                $null = & cmd.exe /c ("rmdir `"{0}`"" -f $hJunc.BackupsDir) 2>&1
            }
        }
    }

    It "BENCH-12 & BENCH-13: blocks #/'/*/~/! in Invoke-GalaRadioServiceCmd and verifies am start -W -S LaunchState in ColdStartBench" {
        Mock Invoke-AdbShell { throw "MUST_NOT_RUN_BAD_RADIO" }
        foreach ($badRadio in @(
            "-n pkg/.Svc #comment",
            "-n pkg/.Svc 'arg'",
            '-n pkg/.Svc "arg"',
            "-n pkg/.Svc *",
            "-n pkg/.Svc ~root",
            "-n pkg/.Svc ?x",
            "-n pkg/.Svc [a]",
            "-n pkg/.Svc {a,b}",
            "-n pkg/.Svc !0",
            "-n pkg/.Svc \x"
        )) {
            { Invoke-GalaRadioServiceCmd -AdbPath "adb.exe" -Serial "U1" -StepLabel "S" -ServiceArgs $badRadio } | Should -Throw "*disallowed*"
        }
        Should -Invoke Invoke-AdbShell -Times 0 -Exactly

        # ColdStartBench: LaunchState COLD marks ColdVerified=$true even if pre-stop HOME respawned; WARM marks $false
        Mock Test-DeviceProcessAlive { return [PSCustomObject]@{ Alive = $true; Pids = @("999"); Via = "pidof" } }
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -eq "am start -W -S -n tools.hulauncher/.MainActivity") {
                return (Get-MockResult -ExitCode 0 -StdOut "Status: ok`nLaunchState: COLD`nTotalTime: 512`nWaitTime: 520`n")
            }
            return (Get-MockResult -ExitCode 0 -StdOut "")
        }
        $coldRun = Invoke-ColdStartBenchRun -AdbPath "adb.exe" -Serial "YT_B13" -FirstStopDelayMs 0
        $coldRun.ColdVerified | Should -BeTrue
        $coldRun.LaunchState | Should -Be "COLD"
        $coldRun.TotalTimeMs | Should -Be 512

        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -eq "am start -W -S -n tools.hulauncher/.MainActivity") {
                return (Get-MockResult -ExitCode 0 -StdOut "Status: ok`nLaunchState: WARM`nTotalTime: 180`nWaitTime: 190`n")
            }
            return (Get-MockResult -ExitCode 0 -StdOut "")
        }
        $warmRun = Invoke-ColdStartBenchRun -AdbPath "adb.exe" -Serial "YT_B13" -FirstStopDelayMs 0
        $warmRun.ColdVerified | Should -BeFalse
        $warmRun.LaunchState | Should -Be "WARM"
    }

    It "BENCH-14: prefers stable build-tools over RC, reads local.properties sdk.dir, strips quotes in Find-Jdk17, and enforces cert SHA-256 pin" {
        $repoB14 = Join-Path $TestDrive "bench14-repo"
        $sdkB14 = Join-Path $TestDrive "bench14-sdk"
        $bt34 = Join-Path $sdkB14 "build-tools\34.0.0\lib"
        $bt35Rc = Join-Path $sdkB14 "build-tools\35.0.0-rc1\lib"
        [System.IO.Directory]::CreateDirectory($repoB14) | Out-Null
        [System.IO.Directory]::CreateDirectory($bt34) | Out-Null
        [System.IO.Directory]::CreateDirectory($bt35Rc) | Out-Null
        Save-Utf8File -Path (Join-Path $bt34 "apksigner.jar") -Content "jar34"
        Save-Utf8File -Path (Join-Path $bt35Rc "apksigner.jar") -Content "jar35rc"
        $escSdk14 = $sdkB14.Replace('\', '\\').Replace(':', '\:')
        Save-Utf8File -Path (Join-Path $repoB14 "local.properties") -Content ("sdk.dir={0}`n" -f $escSdk14)

        $origAh = $env:ANDROID_HOME
        $origAsr = $env:ANDROID_SDK_ROOT
        $origLa = $env:LOCALAPPDATA
        try {
            $env:ANDROID_HOME = "\\evil\share\sdk"
            $env:ANDROID_SDK_ROOT = ""
            $env:LOCALAPPDATA = Join-Path $TestDrive "bench14-no-localappdata"
            $pickedStable = Find-ApkSignerJar -Root $repoB14
            $pickedStable | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $bt34 "apksigner.jar")))
        } finally {
            $env:ANDROID_HOME = $origAh
            $env:ANDROID_SDK_ROOT = $origAsr
            $env:LOCALAPPDATA = $origLa
        }

        # Find-Jdk17 strips surrounding quotes from env var and rejects UNC paths
        $origJdkEnv = $env:DRIVEDECK_JDK17_HOME
        try {
            $realJdk = Find-Jdk17 -Root $script:RepoRootDir
            if ($realJdk) {
                $env:DRIVEDECK_JDK17_HOME = ('"' + $realJdk + '"')
                Find-Jdk17 -Root $repoB14 | Should -Be ([System.IO.Path]::GetFullPath($realJdk))
            }
            Test-IsJdk17 -JdkDir "\\attacker\share\jdk17" | Should -BeFalse
        } finally {
            $env:DRIVEDECK_JDK17_HOME = $origJdkEnv
        }

        # Cert SHA-256 pin verification
        $sampleVerify = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            "Signer #1 certificate SHA-256 digest: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        ) -join "`n"
        Assert-ApkSignerCertPin -VerifyOutput $sampleVerify -ExpectedSha256 ("a" * 64) | Should -Be ("a" * 64)
        { Assert-ApkSignerCertPin -VerifyOutput $sampleVerify -ExpectedSha256 ("b" * 64) } | Should -Throw "*pin mismatch*"
        { Assert-ApkSignerCertPin -VerifyOutput $sampleVerify -ExpectedSha256 "not-hex" } | Should -Throw "*not a valid 64-hex*"
    }

    It "PERF-11: applies and rolls back window_animation_scale=0.5 and transition_animation_scale=0.5 cleanly while leaving animator_duration_scale untouched" {
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value "1.0" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "transition_animation_scale" -Value "1" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value "0.5" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value "-1.0" | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "global" -Key "transition_animation_scale" -Value "1.0;id" | Should -BeFalse

        $scaleHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K") } }
    if ($Command -like "pm list packages*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
    if ($Command -eq "settings get global 'window_animation_scale'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "1.0`n"; StdErr = ""; Combined = "1.0`n"; Lines = @("1.0") } }
    if ($Command -eq "settings get global 'transition_animation_scale'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "null`n"; StdErr = ""; Combined = "null`n"; Lines = @("null") } }
    if ($Command -eq "settings get system 'CURNAVIAPP'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "ru.yandex.yandexmaps`n"; StdErr = ""; Combined = "ru.yandex.yandexmaps`n"; Lines = @("ru.yandex.yandexmaps") } }
    if ($Command -eq "settings get global 'xy_ext_bootstart0'" -or $Command -eq "settings get system 'boot_xyapk_class'" -or $Command -eq "settings get system 'boot_xyapk'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "`n"; StdErr = ""; Combined = "`n"; Lines = @("") } }
    if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $hScale = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-perf11-scale") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_P11" -HandlerCode $scaleHandler
        $bkP11 = Join-Path $hScale.BackupsDir "20261129-000011"; [System.IO.Directory]::CreateDirectory($bkP11) | Out-Null
        Save-Utf8File -Path (Join-Path $bkP11 "backup-manifest.json") -Content '{"serial":"YT_P11","prevLauncherInstalled":false,"backupComplete":true}'
        & $hScale.ScriptPath -Serial "YT_P11" -Mode ApplySafe -ApplySafeSettings
        $LASTEXITCODE | Should -Be 0
        $applyCmds = @(Read-Pass2Transcript -TranscriptPath $hScale.TranscriptPath | ForEach-Object { $_.cmd })
        $applyCmds | Should -Contain "settings put global 'window_animation_scale' '0.5'"
        $applyCmds | Should -Contain "settings put global 'transition_animation_scale' '0.5'"
        @($applyCmds | Where-Object { $_ -like "*animator_duration_scale*" }) | Should -HaveCount 0

        # Rollback must restore window_animation_scale -> 1.0 and delete originally unset transition_animation_scale
        Remove-Item -LiteralPath $hScale.TranscriptPath -Force
        & $hScale.ScriptPath -Serial "YT_P11" -Mode Rollback
        $LASTEXITCODE | Should -Be 0
        $rbCmds = @(Read-Pass2Transcript -TranscriptPath $hScale.TranscriptPath | ForEach-Object { $_.cmd })
        $rbCmds | Should -Contain "settings put global 'window_animation_scale' '1.0'"
        $rbCmds | Should -Contain "settings delete global 'transition_animation_scale'"
        @($rbCmds | Where-Object { $_ -like "*animator_duration_scale*" }) | Should -HaveCount 0
    }

    It "PIE-1: Find-LauncherCrashLines isolates foreign-PID FATAL, brief F/libc and W/art vs W/OtherTag, and 20-line tombstone gaps" {
        $interleavedFatal = @(
            "11-29 10:01:00.001 9001 9001 E AndroidRuntime: FATAL EXCEPTION: main",
            "11-29 10:01:00.002 7777 7777 E AndroidRuntime: Process: tools.hulauncher, PID: 7777",
            "11-29 10:01:00.003 9001 9001 E AndroidRuntime: Process: com.other.app, PID: 9001"
        )
        $interleavedHits = @(Find-LauncherCrashLines -LogLines $interleavedFatal -LauncherPids @("7777"))
        $interleavedHits | Should -HaveCount 1
        $interleavedHits[0] | Should -Match 'PID: 7777'

        # Inverse case with empty LauncherPids: PID 7777 FATAL followed by interleaved foreign PID 9001 Process line, then PID 7777 Process line -> BOTH [L1] and [L3] match
        $inverseInterleaved = @(
            "11-29 10:01:01.001 7777 7777 E AndroidRuntime: FATAL EXCEPTION: main",
            "11-29 10:01:01.002 9001 9001 E AndroidRuntime: Process: com.other.app, PID: 9001",
            "11-29 10:01:01.003 7777 7777 E AndroidRuntime: Process: tools.hulauncher, PID: 7777"
        )
        $inverseHits = @(Find-LauncherCrashLines -LogLines $inverseInterleaved -LauncherPids @())
        $inverseHits | Should -HaveCount 2
        $inverseHits[0] | Should -Match '^\[L1\]'
        $inverseHits[1] | Should -Match '^\[L3\]'

        $briefLogs = @(
            "F/libc( 7777): Fatal signal 11 (SIGSEGV), code 1 in tid 7777",
            "W/art( 7777): java.lang.VerifyError: bad class",
            "W/OtherTag( 7777): java.lang.VerifyError: benign warning in other tag"
        )
        @(Find-LauncherCrashLines -LogLines $briefLogs -LauncherPids @("7777")) | Should -HaveCount 2

        $tombstoneLines = New-Object System.Collections.Generic.List[string]
        $tombstoneLines.Add("11-29 10:02:00.000  500  500 F DEBUG   : *** *** *** *** *** *** *** ***")
        $tombstoneLines.Add("11-29 10:02:00.001  500  500 F DEBUG   : pid: 7777, tid: 7777, name: main  >>> tools.hulauncher <<<")
        for ($n = 1; $n -le 20; $n++) {
            $tombstoneLines.Add(("11-29 10:02:00.{0:D3}  676  700 I ActivityManager: unrelated chatter line {1}" -f (10 + $n), $n))
        }
        $tombstoneLines.Add("11-29 10:02:00.100  500  500 F DEBUG   : signal 11 (SIGSEGV), code 1 (SEGV_MAPERR)")
        $tombstoneLines.Add("11-29 10:02:00.200  500  500 F DEBUG   : *** *** *** *** *** *** *** ***")
        $tombstoneLines.Add("11-29 10:02:00.201  500  500 F DEBUG   : pid: 9999, tid: 9999, name: other >>> com.foreign.app <<<")
        $tombstoneLines.Add("11-29 10:02:00.202  500  500 F DEBUG   : signal 11 (SIGSEGV), code 1 (SEGV_MAPERR)")
        $tombHits = @(Find-LauncherCrashLines -LogLines $tombstoneLines.ToArray() -LauncherPids @("7777"))
        $tombHits | Should -HaveCount 1
        $tombHits[0] | Should -Match '10:02:00\.100'
    }

    It "PIE-2: 02-install-and-smoke handles OEM HOME snap-back, exit-0 Error:, INCONSISTENT_CERTIFICATES, and failing uninstall verifier restore" {
        $handler = @'
$script:PieInstallCalls = 0
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") {
        $script:PieInstallCalls++
        if ($env:MOCK_PIE_MODE -eq "inconsistent_no_un" -or ($env:MOCK_PIE_MODE -eq "inconsistent_ok" -and $script:PieInstallCalls -eq 1) -or $env:MOCK_PIE_MODE -eq "inconsistent_unfail") {
            return [PSCustomObject]@{ ExitCode = 1; StdOut = "Failure [INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES]`n"; StdErr = ""; Combined = "Failure [INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES]`n"; Lines = @("Failure [INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES]") }
        }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") }
    }
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "uninstall") {
        if ($env:MOCK_PIE_MODE -eq "inconsistent_unfail") {
            return [PSCustomObject]@{ ExitCode = 1; StdOut = "Failure [DELETE_FAILED_INTERNAL_ERROR]`n"; StdErr = ""; Combined = "Failure [DELETE_FAILED_INTERNAL_ERROR]`n"; Lines = @("Failure [DELETE_FAILED_INTERNAL_ERROR]") }
        }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "1`n"; StdErr = ""; Combined = "1`n"; Lines = @("1") } }
    if ($Command -like "am start -W -S*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Status: ok`n"; StdErr = ""; Combined = "Status: ok`n"; Lines = @("Status: ok") } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "6123`n"; StdErr = ""; Combined = "6123`n"; Lines = @("6123") } }
    if ($Command -like "cmd package set-home-activity*") {
        if ($env:MOCK_PIE_MODE -eq "home_exit0_err") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Error: unknown home activity`n"; StdErr = ""; Combined = "Error: unknown home activity`n"; Lines = @("Error: unknown home activity") } }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") }
    }
    if ($Command -like "cmd package resolve-activity*") {
        if ($env:MOCK_PIE_MODE -eq "home_snapback") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "com.android.launcher/.OemHome`n"; StdErr = ""; Combined = "com.android.launcher/.OemHome`n"; Lines = @("com.android.launcher/.OemHome") } }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "tools.hulauncher/.MainActivity`n"; StdErr = ""; Combined = "tools.hulauncher/.MainActivity`n"; Lines = @("tools.hulauncher/.MainActivity") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $handler = $handler + "`nfunction Invoke-ApkSignatureVerification { param([string]`$ApkPath, [string]`$RepoRoot, [string]`$ExpectedSha256) `$null = `$ApkPath, `$RepoRoot; return `$ExpectedSha256 }`n"
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-pie2-inst") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_P2" -HandlerCode $handler
        $apk = Join-Path $h.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PKfakeapk"
        $apkHash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}`n" -f $apkHash)
        $bkDir = Join-Path $h.BackupsDir "20261129-090000"
        [System.IO.Directory]::CreateDirectory($bkDir) | Out-Null
        Save-Utf8File -Path (Join-Path $bkDir "backup-manifest.json") -Content '{"serial":"YT_P2","prevLauncherInstalled":false}'

        $origMode = $env:MOCK_PIE_MODE
        try {
            # 1. OEM snap-back on -SetDefaultHome -> exit 1 + verifier restored in finally
            $env:MOCK_PIE_MODE = "home_snapback"
            & $h.ScriptPath -Serial "YT_P2" -ApkPath $apk -SetDefaultHome
            $LASTEXITCODE | Should -Be 1
            @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd }) | Should -Contain "settings put global 'verifier_verify_adb_installs' '1'"

            # 2. Exit-0 Error: from set-home-activity -> exit 1 + verifier restored
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:MOCK_PIE_MODE = "home_exit0_err"
            & $h.ScriptPath -Serial "YT_P2" -ApkPath $apk -SetDefaultHome
            $LASTEXITCODE | Should -Be 1
            @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd }) | Should -Contain "settings put global 'verifier_verify_adb_installs' '1'"

            # 3. INCONSISTENT_CERTIFICATES without -AllowUninstall -> exit 1, 0 uninstalls, verifier restored
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:MOCK_PIE_MODE = "inconsistent_no_un"
            & $h.ScriptPath -Serial "YT_P2" -ApkPath $apk
            $LASTEXITCODE | Should -Be 1
            $cmdsNoUn = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            @($cmdsNoUn | Where-Object { $_ -like "uninstall *" }) | Should -HaveCount 0
            $cmdsNoUn | Should -Contain "settings put global 'verifier_verify_adb_installs' '1'"

            # 4. INCONSISTENT_CERTIFICATES with -AllowUninstall -> uninstall + install + verifier restored -> exit 0
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:MOCK_PIE_MODE = "inconsistent_ok"
            & $h.ScriptPath -Serial "YT_P2" -ApkPath $apk -AllowUninstall
            $LASTEXITCODE | Should -Be 0
            $cmdsOk = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $cmdsOk | Should -Contain "uninstall tools.hulauncher"
            $cmdsOk | Should -Contain "settings put global 'verifier_verify_adb_installs' '1'"

            # 5. Failing adb uninstall throws + verifier restored in finally
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:MOCK_PIE_MODE = "inconsistent_unfail"
            { & $h.ScriptPath -Serial "YT_P2" -ApkPath $apk -AllowUninstall } | Should -Throw "*Failed to uninstall*"
            @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd }) | Should -Contain "settings put global 'verifier_verify_adb_installs' '1'"
        } finally {
            $env:MOCK_PIE_MODE = $origMode
        }
    }

    It "PIE-3: 03-debloat rolls back 3rd-party Yandex IME, deletes unset enabled_input_methods before ime set, and falls back to settings put" {
        $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "ime list -a -s") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "com.android.inputmethod.latin/.LatinIME`ncom.yandex.keyboard/.YandexIme`n"; StdErr = ""; Combined = "com.android.inputmethod.latin/.LatinIME`ncom.yandex.keyboard/.YandexIme`n"; Lines = @("com.android.inputmethod.latin/.LatinIME", "com.yandex.keyboard/.YandexIme") }
    }
    if ($Command -like "ime set *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Error: Unknown id: com.yandex.keyboard/.YandexIme`n"; StdErr = ""; Combined = "Error: Unknown id: com.yandex.keyboard/.YandexIme`n"; Lines = @("Error: Unknown id: com.yandex.keyboard/.YandexIme") }
    }
    if ($Command -eq "settings put secure 'default_input_method' 'com.yandex.keyboard/.YandexIme'" -and $env:MOCK_PIE_PUT_FAIL -eq "1") {
        return [PSCustomObject]@{ ExitCode = 1; StdOut = "Error: settings put failed`n"; StdErr = ""; Combined = "Error: settings put failed`n"; Lines = @("Error: settings put failed") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-pie3-ime") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_P3" -HandlerCode $handler
        $manifestFile = Join-Path $h.BackupsDir "debloat-rollback-20261129-190000.json"
        Save-Utf8File -Path $manifestFile -Content '{"schemaVersion":2,"serial":"YT_P3","status":"completed","applySwitchToAospIme":true,"imeChange":{"imeSwitched":true,"originalDefaultIme":"com.yandex.keyboard/.YandexIme","originalDefaultImeWasUnset":false,"originalEnabledImes":null,"originalEnabledImesWasUnset":true}}'

        $origPutFail = $env:MOCK_PIE_PUT_FAIL
        try {
            # 1. 3rd-party Yandex IME allowed via ime list -a -s; settings delete strictly before ime enable/set; 3x exit-0 Error: -> settings put fallback -> exit 0
            $env:MOCK_PIE_PUT_FAIL = "0"
            & $h.ScriptPath -Serial "YT_P3" -Mode Rollback -RollbackFile $manifestFile
            $LASTEXITCODE | Should -Be 0
            $cmds = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
            $idxDel = [Array]::IndexOf($cmds, "settings delete secure 'enabled_input_methods'")
            $idxEn = [Array]::IndexOf($cmds, "ime enable 'com.yandex.keyboard/.YandexIme'")
            $idxSet = [Array]::IndexOf($cmds, "ime set 'com.yandex.keyboard/.YandexIme'")
            $idxPut = [Array]::IndexOf($cmds, "settings put secure 'default_input_method' 'com.yandex.keyboard/.YandexIme'")
            $idxDel | Should -BeGreaterOrEqual 0
            $idxEn | Should -BeGreaterThan $idxDel
            $idxSet | Should -BeGreaterThan $idxEn
            $idxPut | Should -BeGreaterThan $idxSet
            @($cmds | Where-Object { $_ -eq "ime set 'com.yandex.keyboard/.YandexIme'" }) | Should -HaveCount 3

            # 2. When fallback settings put also fails -> exit 1
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:MOCK_PIE_PUT_FAIL = "1"
            & $h.ScriptPath -Serial "YT_P3" -Mode Rollback -RollbackFile $manifestFile
            $LASTEXITCODE | Should -Be 1
        } finally {
            $env:MOCK_PIE_PUT_FAIL = $origPutFail
        }
    }
}

Describe "T-17: v3.0.4 WebP map builder, build.ps1 cert pin and dual tests, ART profile verify, and active-HOME ColdStartBench" {
    It "verifies build_siberia_mbtiles.mjs WebP buffer validation, --verify-only on shipped DB, encoder fail-closed, and --allow-mixed" {
        $mjsPath = Join-Path $script:RepoRootDir "scripts\build_siberia_mbtiles.mjs"
        $mjsUrl = ([System.Uri]$mjsPath).AbsoluteUri
        $shippedDb = Join-Path $script:RepoRootDir "app\src\main\assets\map\siberia_base.mbtiles"
        $workDir = Join-Path $TestDrive "mbtiles-webp-test"
        [System.IO.Directory]::CreateDirectory($workDir) | Out-Null

        $nodeScript = @"
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import {
  isValidWebpBuffer,
  isValidTileBuffer,
  detectTileFormat,
  parseCliArgs,
  main
} from '$mjsUrl';

const workDir = $($workDir | ConvertTo-Json);
const shippedDb = $($shippedDb | ConvertTo-Json);

// 1. CLI flags validation
const cliParsed = parseCliArgs(['--verify-only', '--format', 'webp', '--allow-mixed']);
assert.equal(cliParsed.verifyOnly, true);
assert.equal(cliParsed.format, 'webp');
assert.equal(cliParsed.allowMixed, true);
assert.throws(() => parseCliArgs(['--format', 'jpeg']));

// 2. WebP VP8/VP8L/VP8X validation & rejection of corrupt buffers
function makeVp8Webp(w, h) {
  const b = Buffer.alloc(32, 0);
  b.write('RIFF', 0, 'ascii');
  b.writeUInt32LE(24, 4);
  b.write('WEBP', 8, 'ascii');
  b.write('VP8 ', 12, 'ascii');
  b.writeUInt32LE(12, 16);
  b[20] = 0x10; b[21] = 0x00; b[22] = 0x00;
  b[23] = 0x9d; b[24] = 0x01; b[25] = 0x2a;
  b.writeUInt16LE(w, 26);
  b.writeUInt16LE(h, 28);
  return b;
}
function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
  }
  return (c ^ 0xffffffff) >>> 0;
}
function makeChunk(type, data) {
  const out = Buffer.alloc(12 + data.length);
  out.writeUInt32BE(data.length, 0);
  out.write(type, 4, 'ascii');
  data.copy(out, 8);
  out.writeUInt32BE(crc32(out.subarray(4, 8 + data.length)), 8 + data.length);
  return out;
}
function makePng(totalLen) {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdrData = Buffer.alloc(13, 0);
  ihdrData.writeUInt32BE(256, 0); ihdrData.writeUInt32BE(256, 4); ihdrData[8] = 8; ihdrData[9] = 6;
  const ihdr = makeChunk('IHDR', ihdrData);
  const iend = makeChunk('IEND', Buffer.alloc(0));
  const idatPayloadLen = Math.max(0, totalLen - (sig.length + ihdr.length + 12 + iend.length));
  return Buffer.concat([sig, ihdr, makeChunk('IDAT', Buffer.alloc(idatPayloadLen, 0x41)), iend]);
}
const validWebp = makeVp8Webp(256, 256);
assert.equal(isValidWebpBuffer(validWebp), true);
assert.equal(isValidTileBuffer(validWebp), true);
assert.equal(detectTileFormat(validWebp), 'webp');
assert.equal(isValidWebpBuffer(makeVp8Webp(0, 256)), false);
assert.equal(isValidWebpBuffer(Buffer.from('NOT_WEBP_AT_ALL_0000000000')), false);

// 3. --verify-only passes on shipped 1072-tile WebP siberia_base.mbtiles
const ver = await main(['--verify-only', '--out', shippedDb]);
assert.equal(ver.valid, true);
assert.equal(ver.webpCount, 1072);
assert.equal(ver.pngCount, 0);
assert.equal(ver.missing, 0);
assert.equal(ver.invalid, 0);

// 4. Incremental update of existing WebP DB without encoder fails closed and leaves DB untouched
const webpDbPath = path.join(workDir, 'existing_webp.mbtiles');
const seed = new DatabaseSync(webpDbPath);
seed.exec("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT); CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);");
seed.prepare("INSERT INTO metadata VALUES ('format', 'webp')").run();
seed.prepare("INSERT INTO tiles VALUES (6, 0, 63, ?)").run(validWebp);
seed.close();
const origBytes = fs.readFileSync(webpDbPath);
const goodPng = makePng(96);

let threwMissingEnc = false;
try {
  await main(['--out', webpDbPath, '--cache', path.join(workDir, 'c1')], {
    plan: [{ z: 6, x: 0, y: 0 }, { z: 6, x: 0, y: 1 }],
    downloadTile: async () => goodPng,
    detectWebpEncoder: () => null,
    delayMs: 0,
    failDelayMs: 0
  });
} catch (err) {
  threwMissingEnc = /cwebp.*ffmpeg/i.test(err.message);
}
assert.equal(threwMissingEnc, true, 'Missing encoder on WebP incremental update must fail closed');
assert.equal(Buffer.compare(fs.readFileSync(webpDbPath), origBytes), 0, 'Original WebP archive must stay intact');

// 5. With injected WebP encoder, incremental update preserves WebP tile and encodes new PNG tile to WebP
const rEnc = await main(['--out', webpDbPath, '--cache', path.join(workDir, 'c2')], {
  plan: [{ z: 6, x: 0, y: 0 }, { z: 6, x: 0, y: 1 }],
  downloadTile: async () => goodPng,
  detectWebpEncoder: () => 'cwebp',
  encodePngToWebp: () => validWebp,
  delayMs: 0,
  failDelayMs: 0
});
assert.equal(rEnc.replaced, true);
assert.equal(rEnc.format, 'webp');
assert.equal(rEnc.reused, 1);
assert.equal(rEnc.downloaded, 1);
assert.equal(rEnc.webpCount, 2);

// 6. --allow-mixed permits adding PNG without encoder while preserving existing WebP tiles
const rMix = await main(['--out', webpDbPath, '--cache', path.join(workDir, 'c3'), '--allow-mixed'], {
  plan: [{ z: 6, x: 0, y: 0 }, { z: 6, x: 0, y: 2 }],
  downloadTile: async () => goodPng,
  detectWebpEncoder: () => null,
  delayMs: 0,
  failDelayMs: 0
});
assert.equal(rMix.replaced, true);
assert.equal(rMix.format, 'webp');
assert.equal(rMix.webpCount, 1);
assert.equal(rMix.pngCount, 1);
console.log('NODE_WEBP_ALL_PASS');
"@
        $nodeScriptPath = Join-Path $workDir "run-webp-tests.mjs"
        Save-Utf8File -Path $nodeScriptPath -Content $nodeScript
        $prevEap = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            $nodeOut = (& node $nodeScriptPath 2>&1) -join "`n"
            $nodeExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        $nodeExit | Should -Be 0 -Because ("Node WebP test failed: {0}" -f $nodeOut)
        $nodeOut | Should -Match "NODE_WEBP_ALL_PASS"

        $mjsRaw = Get-Content -LiteralPath $mjsPath -Raw -Encoding UTF8
        $mjsRaw | Should -Match "DriveDeckOS/3\.0"
    }

    It "defaults build.ps1 cert SHA-256 pin to project release cert (overridable) and runs both Debug and Release unit tests" {
        $expectedDefault = "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"
        Get-EffectiveExpectedCertSha256 -EnvOverride "" | Should -Be $expectedDefault
        Get-EffectiveExpectedCertSha256 -EnvOverride $null | Should -Be $expectedDefault
        Get-EffectiveExpectedCertSha256 -EnvOverride ("b" * 64) | Should -Be ("b" * 64)

        $buildRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "build.ps1") -Raw -Encoding UTF8
        $buildRaw | Should -Match 'testDebugUnitTest'
        $buildRaw | Should -Match 'testReleaseUnitTest'
    }

    It "warns and verifies primary.prof on unexpected INSTALL_PROFILE broadcast results" {
        # 1. Unexpected broadcast result=0 + 0-byte primary.prof -> SpeedProfileAchieved=$false + warnings
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE *") {
                return (Get-MockResult -ExitCode 0 -StdOut "Broadcast completed: result=0`n")
            }
            if ($Command -like "ls -l /data/misc/profiles/*") {
                return (Get-MockResult -ExitCode 0 -StdOut "-rw-r----- 1 u0_a88 u0_a88 0 2026-11-30 12:00 /data/misc/profiles/cur/0/tools.hulauncher/primary.prof`n")
            }
            if ($Command -eq "dumpsys package dexopt") {
                return (Get-MockResult -ExitCode 0 -StdOut "  [tools.hulauncher]`n    arm: [status=speed-profile] [reason=cmdline]`n")
            }
            return (Get-MockResult -ExitCode 0 -StdOut "Success`n")
        }
        $artDir1 = Join-Path $TestDrive "art-empty-prof"
        [System.IO.Directory]::CreateDirectory($artDir1) | Out-Null
        $artWarn1 = $null
        $artEmptyRes = Invoke-LauncherArtProfileCompile -AdbPath "adb.exe" -Serial "YT_ART1" -LogDir $artDir1 -WarningVariable artWarn1 -WarningAction SilentlyContinue
        $artEmptyRes.ProfileVerifiedNonEmpty | Should -BeFalse
        $artEmptyRes.SpeedProfileAchieved | Should -BeFalse
        @($artWarn1).Count | Should -BeGreaterOrEqual 2

        # 2. Unexpected broadcast result=0 + non-empty primary.prof (42100 B) -> ProfileVerifiedNonEmpty=$true, SpeedProfileAchieved=$true
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE *") {
                return (Get-MockResult -ExitCode 0 -StdOut "Broadcast completed: result=0`n")
            }
            if ($Command -like "ls -l /data/misc/profiles/*") {
                return (Get-MockResult -ExitCode 0 -StdOut "-rw-r----- 1 u0_a88 u0_a88 42100 2026-11-30 12:00 /data/misc/profiles/cur/0/tools.hulauncher/primary.prof`n")
            }
            if ($Command -eq "dumpsys package dexopt") {
                return (Get-MockResult -ExitCode 0 -StdOut "  [tools.hulauncher]`n    arm: [status=speed-profile] [reason=cmdline]`n")
            }
            return (Get-MockResult -ExitCode 0 -StdOut "Success`n")
        }
        $artDir2 = Join-Path $TestDrive "art-nonempty-prof"
        [System.IO.Directory]::CreateDirectory($artDir2) | Out-Null
        $artOkRes = Invoke-LauncherArtProfileCompile -AdbPath "adb.exe" -Serial "YT_ART2" -LogDir $artDir2 -WarningAction SilentlyContinue
        $artOkRes.ProfileVerifiedNonEmpty | Should -BeTrue
        $artOkRes.SpeedProfileAchieved | Should -BeTrue
    }

    It "triggers INSTALL_PROFILE in 03-debloat -OptimizeDailyApps and skips force-stop loop in 04-diag -ColdStartBench when active HOME" {
        # 3. 03-debloat -OptimizeDailyApps triggers INSTALL_PROFILE strictly before compile for tools.hulauncher
        $optHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:tools.hulauncher`n"; StdErr = ""; Combined = "package:tools.hulauncher`n"; Lines = @("package:tools.hulauncher") } }
    if ($Command -like "pm list packages*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
    if ($Command -like "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Broadcast completed: result=1`n"; StdErr = ""; Combined = "Broadcast completed: result=1`n"; Lines = @("Broadcast completed: result=1") } }
    if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") }
}
'@
        $hOpt = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-deb-optprof") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_OPT" -HandlerCode $optHandler
        $bkOpt = Join-Path $hOpt.BackupsDir "20261129-000017"; [System.IO.Directory]::CreateDirectory($bkOpt) | Out-Null
        Save-Utf8File -Path (Join-Path $bkOpt "backup-manifest.json") -Content '{"serial":"YT_OPT","prevLauncherInstalled":false,"backupComplete":true}'
        & $hOpt.ScriptPath -Serial "YT_OPT" -Mode ApplySafe -OptimizeDailyApps
        $LASTEXITCODE | Should -Be 0
        $optCmds = @(Read-Pass2Transcript -TranscriptPath $hOpt.TranscriptPath | ForEach-Object { $_.cmd })
        $idxBcast = [Array]::IndexOf($optCmds, "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE -n tools.hulauncher/androidx.profileinstaller.ProfileInstallReceiver")
        $idxComp = [Array]::IndexOf($optCmds, "cmd package compile -m speed-profile -f 'tools.hulauncher'")
        $idxBcast | Should -BeGreaterOrEqual 0
        $idxComp | Should -BeGreaterThan $idxBcast

        # 4. 04-diag -ColdStartBench skips redundant am force-stop loop when tools.hulauncher is active HOME
        $homeColdHandler = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -like "cmd package resolve-activity*") {
        $hOut = "priority=0`ntools.hulauncher/.MainActivity`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $hOut; StdErr = ""; Combined = $hOut; Lines = @("priority=0", "tools.hulauncher/.MainActivity") }
    }
    if ($Command -eq "am start -W -S -n tools.hulauncher/.MainActivity") {
        $o = "Status: ok`nLaunchState: COLD`nTotalTime: 480`nWaitTime: 495`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $hHome = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-diag-activehome") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_AH1" -HandlerCode $homeColdHandler
        & $hHome.ScriptPath -Serial "YT_AH1" -Tag "activehome" -ColdStartBench -LogSeconds 1
        $LASTEXITCODE | Should -Be 0
        $homeCmds = @(Read-Pass2Transcript -TranscriptPath $hHome.TranscriptPath | ForEach-Object { $_.cmd })
        @($homeCmds | Where-Object { $_ -eq "am force-stop tools.hulauncher" }) | Should -HaveCount 0
        @($homeCmds | Where-Object { $_ -eq "am start -W -S -n tools.hulauncher/.MainActivity" }) | Should -HaveCount 3
    }
}
