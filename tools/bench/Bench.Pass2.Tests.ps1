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
function Get-BenchPaths { param([string]`$BenchDir = `$PSScriptRoot) `$null = `$BenchDir; return [PSCustomObject]@{ BenchDir = `$PSScriptRoot; RepoRoot = '$($HarnessRoot.Replace("'", "''"))'; BackupsRoot = `$script:HarnessBackupsRoot; LogsRoot = `$script:HarnessLogsRoot; DefaultApkPath = Join-Path `$script:HarnessOutDir "launcher.apk"; DefaultShaFile = Join-Path `$script:HarnessOutDir "apk-sha256.txt" } }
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
            $env:ANDROID_SERIAL = ""
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $blocked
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
            $rFlood = Invoke-Adb -AdbPath $psExe -Arguments @("-NoProfile", "-NonInteractive", "-Command", $floodCmd) -TimeoutSec 30
            $rFlood.ExitCode | Should -Be 0
            $rFlood.StreamDrainTimedOut | Should -BeFalse
            $rFlood.StdOut.Length | Should -BeGreaterOrEqual 81920
            $rFlood.StdErr.Length | Should -BeGreaterOrEqual 81920

            # 2. Cyrillic UTF-8 + CRLF -> LF normalization
            $utf8Cmd = '[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false); [Console]::Out.Write("Кемерово`r`nРадио 102.3`r`n")'
            $rUtf8 = Invoke-Adb -AdbPath $psExe -Arguments @("-NoProfile", "-NonInteractive", "-Command", $utf8Cmd) -TimeoutSec 20
            $rUtf8.StdOut | Should -BeExactly "Кемерово`nРадио 102.3`n"
            $rUtf8.StdOut | Should -Not -Match "`r"

            # 3. Non-zero throw vs -AllowNonZero
            { Invoke-Adb -AdbPath $psExe -Arguments @("-NoProfile", "-NonInteractive", "-Command", "[Console]::Error.WriteLine('FAIL_CODE'); exit 7") -TimeoutSec 20 } | Should -Throw "*ADB failed (exit 7)*"
            $rNz = Invoke-Adb -AdbPath $psExe -Arguments @("-NoProfile", "-NonInteractive", "-Command", "[Console]::Error.WriteLine('FAIL_CODE'); exit 7") -TimeoutSec 20 -AllowNonZero
            $rNz.ExitCode | Should -Be 7
            $rNz.StdErr | Should -Match "FAIL_CODE"

            # 4. Timeout kill
            { Invoke-Adb -AdbPath $psExe -Arguments @("-NoProfile", "-NonInteractive", "-Command", "Start-Sleep -Seconds 20") -TimeoutSec 1 } | Should -Throw "*timed out after 1s*"

            # 5. Inherited-handle grandchild: parent exits immediately after writing stdout while grandchild holds pipe open for 3.5s
            $grandchildCmd = '[Console]::Out.WriteLine("PRE_EXIT_OUTPUT_OK"); [Console]::Out.Flush(); $p = New-Object System.Diagnostics.ProcessStartInfo; $p.FileName = "powershell.exe"; $p.Arguments = "-NoProfile -NonInteractive -Command Start-Sleep -Milliseconds 3500"; $p.UseShellExecute = $false; $p.CreateNoWindow = $true; [void][System.Diagnostics.Process]::Start($p); exit 0'
            $rInherit = Invoke-Adb -AdbPath $psExe -Arguments @("-NoProfile", "-NonInteractive", "-Command", $grandchildCmd) -TimeoutSec 20 -WarningAction SilentlyContinue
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
        $bytes = [byte[]]@(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        [System.IO.File]::WriteAllBytes($Arguments[2], $bytes)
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
        $bkDir = Join-Path $h.BackupsDir "20261129-010000"
        [System.IO.Directory]::CreateDirectory($bkDir) | Out-Null
        Save-Utf8File -Path (Join-Path $bkDir "backup-manifest.json") -Content '{"serial":"YT_G0F"}'

        & $h.ScriptPath -Serial "YT_G0F" -ApkPath $apk -SetDefaultHome
        $LASTEXITCODE | Should -Be 1
        @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.cmd -like "*set-home-activity*" }) | Should -HaveCount 0
        $summaryFiles = @(Get-ChildItem -LiteralPath $h.LogsDir -Recurse -Filter "gate0-crash-summary.txt" -File)
        $summaryFiles | Should -HaveCount 1
        (Get-Content -LiteralPath $summaryFiles[0].FullName -Raw -Encoding UTF8) | Should -Match "logcat -d OK\s*:\s*False"
    }

    It "runs Gate-0 PASS + ART speed-profile + -SetDefaultHome + finally verifier restore, and enforces SHA filename + AllowUninstall" {
        $handler = @'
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
        Save-Utf8File -Path (Join-Path $bkDir "backup-manifest.json") -Content '{"serial":"YT_G0P"}'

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

        # 3. JSON boolean originalValue: true -> settings put 'true' (NEVER settings delete!)
        $mBoolVal = Join-Path $h.BackupsDir "debloat-rollback-20261129-100003.json"
        Save-Utf8File -Path $mBoolVal -Content '{"schemaVersion":2,"serial":"YT_T9","status":"completed","applySafeSettings":true,"settingsChanges":[{"namespace":"system","key":"boot_xyapkstart","originalValue":true,"originalWasUnset":false,"applied":true}]}'
        & $h.ScriptPath -Serial "YT_T9" -Mode Rollback -RollbackFile $mBoolVal
        $LASTEXITCODE | Should -Be 0
        $boolCmds = @(Read-Pass2Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
        $boolCmds | Should -Contain "settings put system 'boot_xyapkstart' 'true'"
        @($boolCmds | Where-Object { $_ -like "settings delete *" }) | Should -HaveCount 0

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
            { & $hAbort.ScriptPath -Serial "YT_ABT" -Mode ApplySafe -SwitchToAospIme } | Should -Throw "*Failed to read Android setting*"
            @(Get-ChildItem -LiteralPath $hAbort.BackupsDir -Filter "*.json" -File -ErrorAction SilentlyContinue) | Should -HaveCount 0

            # Full ApplySafe: if ime set fails, Gboard MUST NOT be disabled
            $env:MOCK_FAIL_EN_IMES = "0"
            $env:MOCK_AFTER_DISABLE = "0"
            $hApp = Get-Pass2Harness -HarnessRoot (Join-Path $TestDrive "e2e-deb-full") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_APP" -HandlerCode $handler
            & $hApp.ScriptPath -Serial "YT_APP" -Mode ApplySafe -ApplyBackgroundLockdown -SwitchToAospIme -OptimizeDailyApps
            $LASTEXITCODE | Should -Be 1
            $appCmds = @(Read-Pass2Transcript -TranscriptPath $hApp.TranscriptPath | ForEach-Object { $_.cmd })
            $appCmds | Should -Contain "dumpsys deviceidle whitelist -ru.vk.store"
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
    if ($Command -eq "am start -W -n tools.hulauncher/.MainActivity") {
        $o = "Status: ok`nTotalTime: 650`nWaitTime: 670`n"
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
        @($cmds | Where-Object { $_ -eq "am start -W -n tools.hulauncher/.MainActivity" }) | Should -HaveCount 3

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
        $idxCopyRelease | Should -BeGreaterThan $idxVerify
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

// 3. isValidPngBuffer (8B sig + IHDR + 12B IEND + stub rejection)
function makePng(totalLen) {
  const b = Buffer.alloc(totalLen, 0x41);
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]).copy(b, 0);
  Buffer.from([0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52]).copy(b, 8);
  Buffer.from([0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82]).copy(b, totalLen - 12);
  return b;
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
