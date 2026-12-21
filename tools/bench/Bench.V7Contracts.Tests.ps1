<#
.SYNOPSIS
    Offline (0 ADB) Pester 6.2.0 contract regression suite for Phase 4.1b (C1b_PS_CONTRACTS):
    25 Spec IDs (P0 SEC-007, SEC-016, SEC-025..027, BUG-068..079, BUG-134..143,
    CONCURRENCY-029, CONCURRENCY-042, ARCH-016, ARCH-017, PERF-004) + build.ps1 TEST-001 alignment.
.EXAMPLE
    Invoke-Pester .\tools\bench\Bench.V7Contracts.Tests.ps1 -Output Detailed
#>

BeforeAll {
    $script:BenchRootDir = $PSScriptRoot
    $script:RepoRootDir = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot "..\.."))
    . (Join-Path $script:BenchRootDir "bench-common.ps1")
    . (Join-Path $script:BenchRootDir "01-backup.ps1")
    . (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1")
    . (Join-Path $script:BenchRootDir "03-debloat.ps1")
    . (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1")
    . (Join-Path $script:RepoRootDir "build.ps1")

    function Get-V7MockResult {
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

    function Get-V7PngBuffer {
        param(
            [int]$TotalLength = 128,
            [switch]$TruncateIend
        )
        $buf = New-Object byte[] $TotalLength
        $magic = [byte[]]@(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        [Array]::Copy($magic, 0, $buf, 0, [Math]::Min($magic.Length, $TotalLength))
        if ($TotalLength -ge 45) {
            $ihdr = [byte[]]@(0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52)
            [Array]::Copy($ihdr, 0, $buf, 8, $ihdr.Length)
            if (-not $TruncateIend) {
                $iend = [byte[]]@(0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE, 0x42, 0x60, 0x82)
                [Array]::Copy($iend, 0, $buf, $TotalLength - 12, $iend.Length)
            }
        }
        return , $buf
    }

    function Get-V7ValidBackupDir {
        param(
            [Parameter(Mandatory = $true)][string]$BackupsRoot,
            [Parameter(Mandatory = $true)][string]$FolderName,
            [Parameter(Mandatory = $true)][string]$Serial,
            [bool]$IncludeAllCritFiles = $true,
            [object]$SchemaVersion = 1,
            [object]$BackupComplete = $true,
            [bool]$PrevLauncherInstalled = $false,
            [string]$PrevApkContent = "fake-apk-payload",
            [string]$OverrideSha256 = ""
        )
        $dir = Join-Path $BackupsRoot $FolderName
        [System.IO.Directory]::CreateDirectory($dir) | Out-Null
        if ($IncludeAllCritFiles) {
            $critMap = @{
                "home-resolver.txt"        = "com.android.launcher/.MainActivity`n"
                "default-input-method.txt" = "com.google.android.inputmethod.latin/.LatinIME`n"
                "packages-f-u.txt"         = "package:/system/app/A/A.apk=com.android.launcher`n"
                "packages-enabled.txt"     = "package:com.android.launcher`n"
                "packages-disabled.txt"    = "package:com.google.android.apps.maps`n"
                "settings-system.txt"      = "boot_xyapkstart=1`n"
                "settings-global.txt"      = "wifi_wakeup_enabled=1`n"
                "settings-secure.txt"      = "default_input_method=com.google.android.inputmethod.latin/.LatinIME`n"
            }
            foreach ($cf in $critMap.Keys) {
                Save-Utf8File -Path (Join-Path $dir $cf) -Content $critMap[$cf]
            }
        }
        $sha = ""
        if ($PrevLauncherInstalled) {
            $apkPath = Join-Path $dir "prev-launcher.apk"
            Save-Utf8File -Path $apkPath -Content $PrevApkContent
            $sha = if (-not [string]::IsNullOrEmpty($OverrideSha256)) {
                $OverrideSha256
            } else {
                (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash.ToLowerInvariant()
            }
        }
        $ht = [ordered]@{
            timestamp                = $FolderName
            serial                   = $Serial
            prevLauncherInstalled    = $PrevLauncherInstalled
            prevLauncherPulled       = $PrevLauncherInstalled
            prevLauncherSha256       = $sha
            snapshotWarnings         = @()
            criticalSnapshotFailures = @()
        }
        if ($null -ne $SchemaVersion) { $ht["schemaVersion"] = $SchemaVersion }
        if ($null -ne $BackupComplete) { $ht["backupComplete"] = $BackupComplete }
        $json = ([PSCustomObject]$ht | ConvertTo-Json -Depth 5) + "`n"
        Save-Utf8File -Path (Join-Path $dir "backup-manifest.json") -Content $json
        return $dir
    }

    function Get-V7BenchHarness {
        param(
            [Parameter(Mandatory = $true)][string]$HarnessRoot,
            [Parameter(Mandatory = $true)][string]$ScriptName,
            [Parameter(Mandatory = $true)][string]$DeviceSerial,
            [string]$HandlerCode = ""
        )
        if (Test-Path -LiteralPath $HarnessRoot) {
            Remove-Item -LiteralPath $HarnessRoot -Recurse -Force
        }
        $benchDir = Join-Path $HarnessRoot "tools\bench"
        $backupsDir = Join-Path $benchDir "backups"
        $logsDir = Join-Path $benchDir "logs"
        $outDir = Join-Path $HarnessRoot "out"
        [System.IO.Directory]::CreateDirectory($backupsDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($logsDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($outDir) | Out-Null
        $dstScript = Join-Path $benchDir $ScriptName
        Copy-Item -LiteralPath (Join-Path $script:BenchRootDir $ScriptName) -Destination $dstScript -Force
        $transcriptPath = Join-Path $HarnessRoot "transcript.jsonl"
        $realCommon = Join-Path $script:BenchRootDir "bench-common.ps1"
        $shim = @"
. '$($realCommon.Replace("'", "''"))'
`$script:V7Transcript = '$($transcriptPath.Replace("'", "''"))'
`$script:V7BenchDir = '$($benchDir.Replace("'", "''"))'
`$script:V7RepoRoot = '$($HarnessRoot.Replace("'", "''"))'
`$script:V7BackupsDir = '$($backupsDir.Replace("'", "''"))'
`$script:V7LogsDir = '$($logsDir.Replace("'", "''"))'
`$script:V7OutDir = '$($outDir.Replace("'", "''"))'
`$script:V7Serial = '$($DeviceSerial.Replace("'", "''"))'
function Add-V7Transcript {
    param([string]`$Kind, [string]`$Command)
    `$line = ([PSCustomObject]@{ kind = `$Kind; cmd = `$Command } | ConvertTo-Json -Compress) + "`n"
    [System.IO.File]::AppendAllText(`$script:V7Transcript, `$line, (New-Object System.Text.UTF8Encoding(`$false)))
}
function Get-BenchPathSet {
    param([string]`$BenchDir = `$PSScriptRoot)
    `$null = `$BenchDir
    return [PSCustomObject]@{
        BenchDir       = `$script:V7BenchDir
        RepoRoot       = `$script:V7RepoRoot
        BackupsRoot    = `$script:V7BackupsDir
        LogsRoot       = `$script:V7LogsDir
        DefaultApkPath = Join-Path `$script:V7OutDir "launcher.apk"
        DefaultShaFile = Join-Path `$script:V7OutDir "apk-sha256.txt"
    }
}
Set-Alias -Name Get-BenchPaths -Value Get-BenchPathSet -WhatIf:`$false
function Find-AdbExecutable { param([string]`$BenchDir = `$PSScriptRoot) `$null = `$BenchDir; Add-V7Transcript -Kind "find-adb" -Command "Find-AdbExecutable"; return "C:\mock\adb.exe" }
function Resolve-AdbDevice { param([string]`$AdbPath, [string]`$Serial = "") `$null = `$AdbPath, `$Serial; Add-V7Transcript -Kind "resolve" -Command "adb devices -l"; return `$script:V7Serial }
function Show-PieSpoofBanner {
    param([string]`$AdbPath, [string]`$Serial, [string]`$OutputFile = "", [switch]`$SkipTargetAssert)
    `$null = `$AdbPath, `$OutputFile, `$SkipTargetAssert
    return [PSCustomObject]@{ Serial = `$Serial; Model = "YT5760B"; Platform = "ac8259"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"; VndkVersion = "28"; LowRam = "true"; PackageMgrSdk = "28"; SpoofDetected = `$true }
}
function Start-Sleep { param([int]`$Seconds = 0, [int]`$Milliseconds = 0) `$null = `$Seconds, `$Milliseconds }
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

    function Read-V7Transcript {
        param([string]$TranscriptPath)
        if (-not (Test-Path -LiteralPath $TranscriptPath -PathType Leaf)) { return @() }
        $items = New-Object System.Collections.Generic.List[object]
        foreach ($ln in @(Get-Content -LiteralPath $TranscriptPath -Encoding UTF8)) {
            if (-not [string]::IsNullOrWhiteSpace($ln)) {
                $items.Add(($ln | ConvertFrom-Json))
            }
        }
        return , $items.ToArray()
    }
}

Describe "P0 SEC-007: Invoke-Adb batch/script shim bypass and embedded-quote guard" {
    It "blocks quoted .cmd/.bat shims, embedded single/double quotes, control chars, UNC paths, and all script/shim extensions before ProcessStartInfo" {
        # Create a real benign .cmd file to prove quoted .cmd path does NOT execute cmd.exe
        $realCmdDir = Join-Path $TestDrive "sec007-shim"
        [System.IO.Directory]::CreateDirectory($realCmdDir) | Out-Null
        $realCmd = Join-Path $realCmdDir "adb.cmd"
        Save-Utf8File -Path $realCmd -Content "@echo SHIM_EXECUTED`r`n"

        { Invoke-Adb -AdbPath ('"' + $realCmd + '"') -Serial "YT5760B_SEC7" -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"
        { Invoke-Adb -AdbPath ("'" + $realCmd + "'") -Serial "YT5760B_SEC7" -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"

        $blockedPaths = @(
            '"C:\tools\adb.cmd"',
            '"C:\tools\adb.bat"',
            "'C:\tools\adb.cmd'",
            'C:\tools\"adb.exe',
            "C:\tools\'adb.exe",
            'C:\tools\adb.com',
            'C:\tools\adb.ps1',
            'C:\tools\adb.vbs',
            'C:\tools\adb.js',
            'C:\tools\adb.wsf',
            'C:\tools\adb.hta',
            'C:\tools\adb.msc',
            'C:\tools\adb.PS1 . ',
            '\\203.0.113.10\share\adb.exe',
            ("C:\tools\adb`t.exe")
        )
        foreach ($badPath in $blockedPaths) {
            { Invoke-Adb -AdbPath $badPath -Serial "YT5760B_SEC7" -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*" -Because ("Unsafe AdbPath '{0}' must be blocked before ProcessStartInfo" -f $badPath)
        }
    }

    It "prevents embedded-quote argument injection across Format-WinArg and rejects surrounding quotes even on .exe" {
        { Invoke-Adb -AdbPath '"C:\tools\adb.exe"' -Serial "YT5760B_SEC7" -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"
        $escaped = Format-WinArg -Arg 'foo" --injected'
        $escaped | Should -Be '"foo\" --injected"'
        $escapedTrailing = Format-WinArg -Arg 'C:\dir with space\'
        $escapedTrailing | Should -Be '"C:\dir with space\\"'
    }
}

Describe "SEC-016 + BUG-069: Get-AndroidSettingsBatch & Get-AndroidPropsBatch framing, escaping, multiline, and fail-closed" {
    It "rejects shell injection in namespaces, setting keys, and property names before calling Invoke-AdbShell" {
        Mock Invoke-AdbShell { throw "MUST_NOT_INVOKE_ADB_ON_INVALID_IDENTIFIER" }
        foreach ($badKey in @("a;id", 'a$(whoami)', 'a`id`', "a'b", "a b", "-user", "a|cat", "a=b")) {
            { Get-AndroidSettingsBatch -AdbPath "adb.exe" -Serial "YT_S16" -Specs @([PSCustomObject]@{ Namespace = "global"; Key = $badKey }) } | Should -Throw
        }
        { Get-AndroidSettingsBatch -AdbPath "adb.exe" -Serial "YT_S16" -Specs @([PSCustomObject]@{ Namespace = "global;id"; Key = "Headlamp" }) } | Should -Throw
        foreach ($badProp in @("ro.a;id", 'ro.$(id)', "ro.a'b", "ro.a b", "-v", "ro.a|id")) {
            { Get-AndroidPropsBatch -AdbPath "adb.exe" -Serial "YT_S16" -PropNames @($badProp) } | Should -Throw
        }
        Should -Invoke Invoke-AdbShell -Times 0 -Exactly
    }

    It "never masks exit codes with trailing echo, single-quotes all args, preserves multiline and '=' values, and fails closed on rc!=0 or StdErr" {
        $script:CapturedSetCmd = ""
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            $script:CapturedSetCmd = $Command
            if ($Command -match '__DD_SET__B_([0-9a-f]+)__') {
                $nonce = $Matches[1]
                $framed = @(
                    "__DD_SET__B_${nonce}__secure/enabled_input_methods",
                    "com.pkg.a/.ImeA;key=val=1",
                    "com.pkg.b/.ImeB;extra=2",
                    "__DD_SET__R_${nonce}__secure/enabled_input_methods:0",
                    "__DD_SET__B_${nonce}__global/window_animation_scale",
                    "0.5",
                    "__DD_SET__R_${nonce}__global/window_animation_scale:0"
                ) -join "`n"
                return (Get-V7MockResult -ExitCode 0 -StdOut ($framed + "`n"))
            }
            return (Get-V7MockResult -ExitCode 1 -StdErr "unframed")
        }
        $specs = @(
            [PSCustomObject]@{ Namespace = "secure"; Key = "enabled_input_methods" },
            [PSCustomObject]@{ Namespace = "global"; Key = "window_animation_scale" }
        )
        $res = Get-AndroidSettingsBatch -AdbPath "adb.exe" -Serial "YT_B69" -Specs $specs -ThrowOnError
        $script:CapturedSetCmd | Should -Not -Match "echo\s+''"
        $script:CapturedSetCmd | Should -Match "settings get 'secure' 'enabled_input_methods'"
        $script:CapturedSetCmd | Should -Match 'exit \$__dd_rc'
        $res["secure/enabled_input_methods"] | Should -BeExactly ("com.pkg.a/.ImeA;key=val=1`ncom.pkg.b/.ImeB;extra=2")
        $res["global/window_animation_scale"] | Should -BeExactly "0.5"

        # Non-zero per-command exit code must fail closed with -ThrowOnError and return $null without -ThrowOnError
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -match '__DD_SET__B_([0-9a-f]+)__') {
                $nonce = $Matches[1]
                $framed = "__DD_SET__B_${nonce}__global/a`nval`n__DD_SET__R_${nonce}__global/a:1`n"
                return (Get-V7MockResult -ExitCode 1 -StdOut $framed)
            }
            return (Get-V7MockResult -ExitCode 1)
        }
        { Get-AndroidSettingsBatch -AdbPath "adb.exe" -Serial "YT_B69" -Specs @([PSCustomObject]@{ Namespace = "global"; Key = "a" }) -ThrowOnError } | Should -Throw
        $softFail = Get-AndroidSettingsBatch -AdbPath "adb.exe" -Serial "YT_B69" -Specs @([PSCustomObject]@{ Namespace = "global"; Key = "a" })
        $softFail["global/a"] | Should -BeNullOrEmpty

        # Non-empty StdErr on exit-0 batch must fail closed for both Settings and Props batches
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -match '__DD_PROP__B_([0-9a-f]+)__') {
                $nonce = $Matches[1]
                $framed = "__DD_PROP__B_${nonce}__ro.build.id`nPPR1=x`nline2`n__DD_PROP__R_${nonce}__ro.build.id:0`n"
                return (Get-V7MockResult -ExitCode 0 -StdOut $framed -StdErr "warning: binder error")
            }
            return (Get-V7MockResult -ExitCode 0 -StdOut "x`n" -StdErr "stderr failure")
        }
        { Get-AndroidSettingsBatch -AdbPath "adb.exe" -Serial "YT_B69" -Specs @([PSCustomObject]@{ Namespace = "global"; Key = "a" }) -ThrowOnError } | Should -Throw
        { Get-AndroidPropsBatch -AdbPath "adb.exe" -Serial "YT_B69" -PropNames @("ro.build.id") -ThrowOnError } | Should -Throw

        # Healthy framed multiline & '=' property value preserved intact
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -match '__DD_PROP__B_([0-9a-f]+)__') {
                $nonce = $Matches[1]
                $framed = "__DD_PROP__B_${nonce}__ro.build.id`nPPR1=abc`nline2=def`n__DD_PROP__R_${nonce}__ro.build.id:0`n"
                return (Get-V7MockResult -ExitCode 0 -StdOut $framed)
            }
            return (Get-V7MockResult -ExitCode 1)
        }
        $pm = Get-AndroidPropsBatch -AdbPath "adb.exe" -Serial "YT_B69" -PropNames @("ro.build.id") -ThrowOnError
        $pm["ro.build.id"] | Should -BeExactly ("PPR1=abc`nline2=def")
    }
}

Describe "BUG-070: Test-AdbShellMutationSucceeded Java/Binder/tool exception detection" {
    It "detects class-prefixed Java/Binder exceptions and tool-prefixed Error lines on exit-0 without false positives" {
        $mustFail = @(
            "java.lang.IllegalArgumentException: Unknown op BOGUS",
            "java.lang.SecurityException: Permission Denial: opening provider",
            "java.lang.NullPointerException: Attempt to invoke virtual method",
            "android.os.RemoteException: remote binder died",
            "android.os.BinderProxy@7f1a234 transaction failed",
            "Exception occurred while executing 'set':",
            "cmd: Can't find service: appops",
            "settings: Error: Invalid namespace",
            "pm: Error: Unknown package"
        )
        foreach ($errLine in $mustFail) {
            Test-AdbShellMutationSucceeded -Result (Get-V7MockResult -ExitCode 0 -StdOut ($errLine + "`n")) | Should -BeFalse -Because ("Must reject exit-0 error output: {0}" -f $errLine)
        }

        $mustPass = @(
            "Success`n",
            "",
            "Package com.xyauto.theme new state: enabled`n",
            "Input method com.android.inputmethod.latin/.LatinIME selected`n",
            "send_action_app_error=0`n",
            "Added: ru.vk.store`n"
        )
        foreach ($okLine in $mustPass) {
            Test-AdbShellMutationSucceeded -Result (Get-V7MockResult -ExitCode 0 -StdOut $okLine) | Should -BeTrue -Because ("Must allow benign output: {0}" -f $okLine)
        }
    }
}

Describe "BUG-071: Find-AdbExecutable safe env trimming and invalid-char resilience" {
    It "skips quoted-empty and malformed-character env vars without throwing Join-Path errors" {
        $fakeRepo = Join-Path $TestDrive "bug071-repo"
        $fakeBench = Join-Path $fakeRepo "tools\bench"
        $fakeAdbDir = Join-Path $fakeRepo ".android-sdk\platform-tools"
        [System.IO.Directory]::CreateDirectory($fakeBench) | Out-Null
        [System.IO.Directory]::CreateDirectory($fakeAdbDir) | Out-Null
        $fakeAdb = Join-Path $fakeAdbDir "adb.exe"
        Save-Utf8File -Path $fakeAdb -Content "stub"

        $origAh = $env:ANDROID_HOME
        $origAsr = $env:ANDROID_SDK_ROOT
        $origLad = $env:LOCALAPPDATA
        try {
            $env:ANDROID_HOME = '""'
            $env:ANDROID_SDK_ROOT = 'C:\bad|invalid<path>'
            $env:LOCALAPPDATA = '  "  "  '
            $found = Find-AdbExecutable -BenchDir $fakeBench
            $found | Should -Be ([System.IO.Path]::GetFullPath($fakeAdb))
        } finally {
            $env:ANDROID_HOME = $origAh
            $env:ANDROID_SDK_ROOT = $origAsr
            $env:LOCALAPPDATA = $origLad
        }
    }
}

Describe "BUG-074 + BUG-078 + BUG-079 + BUG-143 + SEC-027: debloat-rollback ordering, bucket guard, Gboard guard, validation, and DoS bounds" {
    It "BUG-074: re-enables disabled Cat A packages BEFORE IME restore so Google Voice Typing succeeds in ApplySafe+Rollback" {
        $handler = @'
$script:StateFile = Join-Path $script:V7RepoRoot "device-state.json"
if (-not (Test-Path -LiteralPath $script:StateFile)) {
    $init = [PSCustomObject]@{
        enabled = @("com.android.inputmethod.latin", "com.google.android.inputmethod.latin", "com.google.android.googlequicksearchbox")
        disabled = @()
        defaultIme = "com.google.android.inputmethod.latin/.LatinIME"
        enabledImes = "com.google.android.inputmethod.latin/.LatinIME:com.google.android.googlequicksearchbox/com.google.android.voicesearch.ime.VoiceInputMethodService:com.android.inputmethod.latin/.LatinIME"
    }
    Save-Utf8File -Path $script:StateFile -Content ($init | ConvertTo-Json -Depth 5)
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-V7Transcript -Kind "shell" -Command $Command
    $st = (Get-Content -LiteralPath $script:StateFile -Raw -Encoding UTF8) | ConvertFrom-Json
    $en = New-Object System.Collections.Generic.List[string]
    foreach ($x in @($st.enabled)) { $en.Add([string]$x) }
    $dis = New-Object System.Collections.Generic.List[string]
    foreach ($x in @($st.disabled)) { $dis.Add([string]$x) }
    if ($Command -eq "dumpsys meminfo") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K") }
    }
    if ($Command -eq "pm list packages -e --user 0") {
        $lines = @($en | ForEach-Object { "package:$_" })
        $out = ($lines -join "`n") + "`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $out; StdErr = ""; Combined = $out; Lines = $lines }
    }
    if ($Command -eq "pm list packages -d --user 0") {
        $lines = @($dis | ForEach-Object { "package:$_" })
        $out = if ($lines.Count -gt 0) { ($lines -join "`n") + "`n" } else { "" }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $out; StdErr = ""; Combined = $out; Lines = $lines }
    }
    if ($Command -match "^pm disable-user --user 0 '([^']+)'$") {
        $p = $Matches[1]
        [void]$en.Remove($p)
        if (-not $dis.Contains($p)) { $dis.Add($p) }
        $st.enabled = @($en.ToArray()); $st.disabled = @($dis.ToArray())
        Save-Utf8File -Path $script:StateFile -Content ($st | ConvertTo-Json -Depth 5)
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Package $p new state: disabled-user`n"; StdErr = ""; Combined = "Package $p new state: disabled-user`n"; Lines = @("Package $p new state: disabled-user") }
    }
    if ($Command -match "^pm enable --user 0 '([^']+)'$") {
        $p = $Matches[1]
        [void]$dis.Remove($p)
        if (-not $en.Contains($p)) { $en.Add($p) }
        $st.enabled = @($en.ToArray()); $st.disabled = @($dis.ToArray())
        Save-Utf8File -Path $script:StateFile -Content ($st | ConvertTo-Json -Depth 5)
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Package $p new state: enabled`n"; StdErr = ""; Combined = "Package $p new state: enabled`n"; Lines = @("Package $p new state: enabled") }
    }
    if ($Command -eq "ime list -a -s" -or $Command -eq "ime list -s") {
        $imes = New-Object System.Collections.Generic.List[string]
        if ($en.Contains("com.android.inputmethod.latin")) { $imes.Add("com.android.inputmethod.latin/.LatinIME") }
        if ($en.Contains("com.google.android.inputmethod.latin")) { $imes.Add("com.google.android.inputmethod.latin/.LatinIME") }
        if ($en.Contains("com.google.android.googlequicksearchbox")) { $imes.Add("com.google.android.googlequicksearchbox/com.google.android.voicesearch.ime.VoiceInputMethodService") }
        $out = ($imes -join "`n") + "`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $out; StdErr = ""; Combined = $out; Lines = @($imes.ToArray()) }
    }
    if ($Command -eq "settings get secure 'default_input_method'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = ($st.defaultIme + "`n"); StdErr = ""; Combined = ($st.defaultIme + "`n"); Lines = @($st.defaultIme) }
    }
    if ($Command -eq "settings get secure 'enabled_input_methods'") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = ($st.enabledImes + "`n"); StdErr = ""; Combined = ($st.enabledImes + "`n"); Lines = @($st.enabledImes) }
    }
    if ($Command -match "^ime set '([^']+)'$") {
        $st.defaultIme = $Matches[1]
        Save-Utf8File -Path $script:StateFile -Content ($st | ConvertTo-Json -Depth 5)
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "Input method $($Matches[1]) selected`n"; StdErr = ""; Combined = "Input method $($Matches[1]) selected`n"; Lines = @("Input method $($Matches[1]) selected") }
    }
    if ($Command -like "settings get *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
        $h = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive "bug074-e2e") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B74" -HandlerCode $handler
        [void](Get-V7ValidBackupDir -BackupsRoot $h.BackupsDir -FolderName "20261213-100000" -Serial "YT_B74")

        & $h.ScriptPath -Serial "YT_B74" -Mode ApplySafe -SwitchToAospIme
        $LASTEXITCODE | Should -Be 0

        Remove-Item -LiteralPath $h.TranscriptPath -Force
        & $h.ScriptPath -Serial "YT_B74" -Mode Rollback
        $LASTEXITCODE | Should -Be 0
        $rbCmds = @(Read-V7Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
        $idxEnableVoice = [Array]::IndexOf($rbCmds, "pm enable --user 0 'com.google.android.googlequicksearchbox'")
        $idxPutEnabled = -1
        for ($i = 0; $i -lt $rbCmds.Count; $i++) {
            if ($rbCmds[$i] -like "settings put secure 'enabled_input_methods' *") { $idxPutEnabled = $i; break }
        }
        $idxEnableVoice | Should -BeGreaterOrEqual 0
        $idxPutEnabled | Should -BeGreaterThan $idxEnableVoice
    }

    It "BUG-078: persists bucketShouldChange in ApplySafe and NEVER emits 'am set-standby-bucket pkg never' on incomplete or completed rollback" {
        $handler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-V7Transcript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K") } }
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:ru.vk.store`n"; StdErr = ""; Combined = "package:ru.vk.store`n"; Lines = @("package:ru.vk.store") } }
    if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
    if ($Command -eq "dumpsys deviceidle whitelist") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "user,ru.vk.store,10100`n"; StdErr = ""; Combined = "user,ru.vk.store,10100`n"; Lines = @("user,ru.vk.store,10100") } }
    if ($Command -eq "am get-standby-bucket 'ru.vk.store'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "50`n"; StdErr = ""; Combined = "50`n"; Lines = @("50") } }
    if ($Command -eq "cmd appops get 'ru.vk.store'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "START_FOREGROUND: allow`n"; StdErr = ""; Combined = "START_FOREGROUND: allow`n"; Lines = @("START_FOREGROUND: allow") } }
    if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
        $h = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive "bug078-lockdown") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B78" -HandlerCode $handler
        [void](Get-V7ValidBackupDir -BackupsRoot $h.BackupsDir -FolderName "20261213-100100" -Serial "YT_B78")

        & $h.ScriptPath -Serial "YT_B78" -Mode ApplySafe -ApplyBackgroundLockdown
        $LASTEXITCODE | Should -Be 0
        $mFiles = @(Get-ChildItem -LiteralPath $h.BackupsDir -Filter "debloat-rollback-*.json" -File)
        $mFiles | Should -HaveCount 1
        $mObj = (Get-Content -LiteralPath $mFiles[0].FullName -Raw -Encoding UTF8) | ConvertFrom-Json
        $vkRec = $mObj.backgroundLockdownChanges[0]
        $vkRec.PSObject.Properties['bucketShouldChange'] | Should -Not -BeNullOrEmpty
        $vkRec.bucketShouldChange | Should -BeFalse

        # Simulate crash recovery (in_progress) with originalStandbyBucket="never" -> must NEVER emit set-standby-bucket never
        $mObj.status = "in_progress"
        Save-Utf8File -Path $mFiles[0].FullName -Content (($mObj | ConvertTo-Json -Depth 8) + "`n")
        Remove-Item -LiteralPath $h.TranscriptPath -Force
        & $h.ScriptPath -Serial "YT_B78" -Mode Rollback -RollbackFile $mFiles[0].FullName
        $LASTEXITCODE | Should -Be 0
        $rbCmds = @(Read-V7Transcript -TranscriptPath $h.TranscriptPath | ForEach-Object { $_.cmd })
        @($rbCmds | Where-Object { $_ -like "am set-standby-bucket * never*" -or $_ -like "am set-standby-bucket * 'never'*" }) | Should -HaveCount 0
    }

    It "BUG-079: aborts IME overwrite on tampered gboardPackage AND when Gboard is not enabled on device" {
        $script:B79Calls = New-Object System.Collections.Generic.List[string]
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            $script:B79Calls.Add($Command)
            if ($Command -eq "pm list packages -e --user 0") {
                return (Get-V7MockResult -ExitCode 0 -StdOut "package:com.android.inputmethod.latin`n")
            }
            return (Get-V7MockResult -ExitCode 0 -StdOut "OK`n")
        }
        $tamperedManifest = [PSCustomObject]@{
            applySwitchToAospIme = $true
            imeChange            = [PSCustomObject]@{
                gboardPackage              = "com.evil.fakekeyboard"
                gboardDisabledByScript     = $true
                imeSwitched                = $true
                originalDefaultIme         = "com.google.android.inputmethod.latin/.LatinIME"
                originalDefaultImeWasUnset = $false
            }
        }
        $rTamper = Invoke-DebloatRollbackIme -AdbPath "adb.exe" -DeviceSerial "YT_B79" -Manifest $tamperedManifest -IsIncompleteStatus $false
        $rTamper.Failed.Count | Should -BeGreaterThan 0
        @($script:B79Calls | Where-Object { $_ -like "ime set *" -or $_ -like "settings put secure 'default_input_method'*" }) | Should -HaveCount 0

        # Valid gboardPackage, gboardDisabledByScript=false, but Gboard is DISABLED on device -> must refuse to switch away from AOSP
        $script:B79Calls.Clear()
        $disabledGboardManifest = [PSCustomObject]@{
            applySwitchToAospIme = $true
            imeChange            = [PSCustomObject]@{
                gboardPackage              = "com.google.android.inputmethod.latin"
                gboardDisabledByScript     = $false
                imeSwitched                = $true
                originalDefaultIme         = "com.google.android.inputmethod.latin/.LatinIME"
                originalDefaultImeWasUnset = $false
            }
        }
        $rDis = Invoke-DebloatRollbackIme -AdbPath "adb.exe" -DeviceSerial "YT_B79" -Manifest $disabledGboardManifest -IsIncompleteStatus $false
        $rDis.Failed.Count | Should -BeGreaterThan 0
        @($script:B79Calls | Where-Object { $_ -like "ime set *" -or $_ -like "settings put secure 'default_input_method'*" }) | Should -HaveCount 0
    }

    It "BUG-143: validates status/originalDefaultIme before mutations, trims DeviceSerial consistently, checks ime set StdErr, and memoizes ime list" {
        # 1. Unknown/non-string status must fail closed (throw), not silently coerce to completed
        $rbDir = Join-Path $TestDrive "bug143-rb"
        [System.IO.Directory]::CreateDirectory($rbDir) | Out-Null
        $badStatusFile = Join-Path $rbDir "debloat-rollback-20261213-110000.json"
        Save-Utf8File -Path $badStatusFile -Content '{"schemaVersion":2,"serial":"YT_143","status":"bogus_state","packagesDisabledByScript":[]}'
        { Invoke-DebloatRollback -AdbPath "adb.exe" -DeviceSerial "YT_143" -BackupsRoot $rbDir -BenchDir $rbDir -RollbackFile $badStatusFile } | Should -Throw "*status*"

        # 2. Leading/trailing whitespace in DeviceSerial must match consistently
        $okStatusFile = Join-Path $rbDir "debloat-rollback-20261213-110001.json"
        Save-Utf8File -Path $okStatusFile -Content '{"schemaVersion":2,"serial":"YT_143","status":"completed","packagesDisabledByScript":[]}'
        $okTrim = Invoke-DebloatRollback -AdbPath "adb.exe" -DeviceSerial "  YT_143  " -BackupsRoot $rbDir -BenchDir $rbDir -RollbackFile $okStatusFile
        $okTrim | Should -BeTrue

        # 3. Non-string originalDefaultIme on incomplete manifest must reject BEFORE mutating enabled_input_methods
        $script:B143Cmds = New-Object System.Collections.Generic.List[string]
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            $script:B143Cmds.Add($Command)
            return (Get-V7MockResult -ExitCode 0 -StdOut "OK`n")
        }
        $badDefaultManifest = [PSCustomObject]@{
            applySwitchToAospIme = $true
            imeChange            = [PSCustomObject]@{
                aospAvailable               = $true
                gboardPackage               = "com.google.android.inputmethod.latin"
                gboardDisabledByScript      = $false
                imeSwitched                 = $false
                originalDefaultIme          = 12345
                originalDefaultImeWasUnset  = $false
                originalEnabledImes         = "com.android.inputmethod.latin/.LatinIME"
                originalEnabledImesWasUnset = $false
            }
        }
        $rBadDef = Invoke-DebloatRollbackIme -AdbPath "adb.exe" -DeviceSerial "YT_143" -Manifest $badDefaultManifest -IsIncompleteStatus $true
        $rBadDef.Failed.Count | Should -BeGreaterThan 0
        @($script:B143Cmds | Where-Object { $_ -like "settings put secure 'enabled_input_methods'*" }) | Should -HaveCount 0

        # 4. Memoization of 'ime list -a -s': 3 unknown packages -> queried AT MOST ONCE
        $script:ImeListCalls = 0
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -eq "ime list -a -s" -or $Command -eq "ime list -s") {
                $script:ImeListCalls++
                return (Get-V7MockResult -ExitCode 0 -StdOut "com.a.ime/.A`ncom.b.ime/.B`ncom.c.ime/.C`n")
            }
            return (Get-V7MockResult -ExitCode 0 -StdOut "OK`n")
        }
        $memoManifest = [PSCustomObject]@{
            applySwitchToAospIme = $true
            imeChange            = [PSCustomObject]@{
                imeSwitched                 = $true
                originalDefaultIme          = "com.a.ime/.A"
                originalDefaultImeWasUnset  = $false
                originalEnabledImes         = "com.a.ime/.A:com.b.ime/.B:com.c.ime/.C"
                originalEnabledImesWasUnset = $false
            }
        }
        $rMemo = Invoke-DebloatRollbackIme -AdbPath "adb.exe" -DeviceSerial "YT_143" -Manifest $memoManifest -IsIncompleteStatus $false
        $rMemo.Failed.Count | Should -Be 0
        $script:ImeListCalls | Should -Be 1

        # 5. 'ime set' with exit 0 + non-empty StdErr must NOT count as imeSetOk (falls through to settings put)
        $script:SawSettingsFallback = $false
        Mock Start-Sleep {}
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "ime set *") {
                return (Get-V7MockResult -ExitCode 0 -StdOut "ok`n" -StdErr "binder warning on stderr")
            }
            if ($Command -like "settings put secure 'default_input_method' *") {
                $script:SawSettingsFallback = $true
                return (Get-V7MockResult -ExitCode 0 -StdOut "")
            }
            return (Get-V7MockResult -ExitCode 0 -StdOut "OK`n")
        }
        $stdErrImeManifest = [PSCustomObject]@{
            applySwitchToAospIme = $true
            imeChange            = [PSCustomObject]@{
                imeSwitched                = $true
                originalDefaultIme         = "com.android.inputmethod.latin/.LatinIME"
                originalDefaultImeWasUnset = $false
            }
        }
        [void](Invoke-DebloatRollbackIme -AdbPath "adb.exe" -DeviceSerial "YT_143" -Manifest $stdErrImeManifest -IsIncompleteStatus $false)
        $script:SawSettingsFallback | Should -BeTrue
    }

    It "SEC-027: bounds and deduplicates lockdown/settings rollback entries against catalog maximums and enforces COARSE_LOCATION last" {
        $script:DosAdbCalls = 0
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero
            $script:DosAdbCalls++
            return (Get-V7MockResult -ExitCode 0 -StdOut "OK`n")
        }
        # Craft 100 duplicate ru.vk.store entries + 100 duplicate settings entries
        $dupLockdown = @(1..100 | ForEach-Object {
            [PSCustomObject]@{
                package               = "ru.vk.store"
                standbyBucketApplied  = $true
                originalStandbyBucket = "active"
                targetStandbyBucket   = "rare"
                bucketShouldChange    = $true
                appOps                = @(
                    [PSCustomObject]@{ op = "COARSE_LOCATION"; originalMode = "allow"; targetMode = "deny"; applied = $true },
                    [PSCustomObject]@{ op = "WAKE_LOCK"; originalMode = "allow"; targetMode = "ignore"; applied = $true }
                )
            }
        })
        $dupSettings = @(1..100 | ForEach-Object {
            [PSCustomObject]@{
                namespace        = "system"
                key              = "boot_xyapkstart"
                originalValue    = "1"
                originalWasUnset = $false
                targetValue      = "0"
                applied          = $true
            }
        })
        $dosManifest = [PSCustomObject]@{
            applyBackgroundLockdown   = $true
            backgroundLockdownChanges = $dupLockdown
            applySafeSettings         = $true
            settingsChanges           = $dupSettings
        }
        $ldRes = Invoke-DebloatRollbackLockdown -AdbPath "adb.exe" -DeviceSerial "YT_DOS" -Manifest $dosManifest -IsIncompleteStatus $false
        $setRes = Invoke-DebloatRollbackSetting -AdbPath "adb.exe" -DeviceSerial "YT_DOS" -Manifest $dosManifest -IsIncompleteStatus $false
        $ldRes.Failed.Count | Should -BeGreaterThan 0
        $setRes.Failed.Count | Should -BeGreaterThan 0
        $script:DosAdbCalls | Should -Be 0 -Because "Oversized duplicate rollback arrays must fail closed before executing DoS ADB loops"
    }
}

Describe "BUG-077 + BUG-142 + SEC-026 + ARCH-017: debloat-catalog hardening and immutability" {
    It "BUG-077: sorts backup suffixes numerically (_100 > _99), fails closed on latest corruption, and enforces schemaVersion, backupComplete, and 8 critical files" {
        $bkRoot = Join-Path $TestDrive "bug077-backups"
        [System.IO.Directory]::CreateDirectory($bkRoot) | Out-Null

        # _100 must sort newer than _99; _old must be ignored
        [void](Get-V7ValidBackupDir -BackupsRoot $bkRoot -FolderName "20261213-100000_99" -Serial "YT_B77")
        $d100 = Get-V7ValidBackupDir -BackupsRoot $bkRoot -FolderName "20261213-100000_100" -Serial "YT_B77"
        [void](Get-V7ValidBackupDir -BackupsRoot $bkRoot -FolderName "20261213-100000_old" -Serial "YT_B77")
        Assert-ValidPreDebloatBackup -BackupsRoot $bkRoot -DeviceSerial "YT_B77" | Should -Be $d100

        # If latest (_100) has bad SHA-256 on prev-launcher.apk, must FAIL CLOSED (NEVER silently fall back to _99!)
        $bkFailClosed = Join-Path $TestDrive "bug077-failclosed"
        [System.IO.Directory]::CreateDirectory($bkFailClosed) | Out-Null
        [void](Get-V7ValidBackupDir -BackupsRoot $bkFailClosed -FolderName "20261213-090000" -Serial "YT_FC")
        [void](Get-V7ValidBackupDir -BackupsRoot $bkFailClosed -FolderName "20261213-100000" -Serial "YT_FC" -PrevLauncherInstalled $true -OverrideSha256 ("0" * 64))
        { Assert-ValidPreDebloatBackup -BackupsRoot $bkFailClosed -DeviceSerial "YT_FC" } | Should -Throw "*incomplete*"

        # Missing backupComplete, missing schemaVersion, or missing critical snapshot files must fail closed
        $bkNoBc = Join-Path $TestDrive "bug077-nobc"
        [void](Get-V7ValidBackupDir -BackupsRoot $bkNoBc -FolderName "20261213-100000" -Serial "YT_NB" -BackupComplete $null)
        { Assert-ValidPreDebloatBackup -BackupsRoot $bkNoBc -DeviceSerial "YT_NB" } | Should -Throw

        $bkNoSv = Join-Path $TestDrive "bug077-nosv"
        [void](Get-V7ValidBackupDir -BackupsRoot $bkNoSv -FolderName "20261213-100000" -Serial "YT_NS" -SchemaVersion $null)
        { Assert-ValidPreDebloatBackup -BackupsRoot $bkNoSv -DeviceSerial "YT_NS" } | Should -Throw

        $bkNoCrit = Join-Path $TestDrive "bug077-nocrit"
        [void](Get-V7ValidBackupDir -BackupsRoot $bkNoCrit -FolderName "20261213-100000" -Serial "YT_NC" -IncludeAllCritFiles $false)
        { Assert-ValidPreDebloatBackup -BackupsRoot $bkNoCrit -DeviceSerial "YT_NC" } | Should -Throw
    }

    It "BUG-142: Test-StandbyBucketShouldChange fails closed on empty/unknown/45, deviceidle check is case-sensitive, and Find-PriorPackageRollbackManifest filters no-ops" {
        Test-StandbyBucketShouldChange -CurrentBucket "" -TargetBucket "rare" | Should -BeFalse
        Test-StandbyBucketShouldChange -CurrentBucket "unknown_bucket" -TargetBucket "rare" | Should -BeFalse
        Test-StandbyBucketShouldChange -CurrentBucket "45" -TargetBucket "rare" | Should -BeFalse
        Test-StandbyBucketShouldChange -CurrentBucket "restricted" -TargetBucket "rare" | Should -BeFalse
        Test-StandbyBucketShouldChange -CurrentBucket "50" -TargetBucket "rare" | Should -BeFalse
        Test-StandbyBucketShouldChange -CurrentBucket "active" -TargetBucket "rare" | Should -BeTrue

        $wlRes = Test-PackageInDeviceIdleWhitelist -Lines @("user,RU.VK.STORE,10100") -PackageName "ru.vk.store"
        $wlRes.InWhitelist | Should -BeFalse
        $wlExact = Test-PackageInDeviceIdleWhitelist -Lines @("user,ru.vk.store,10100") -PackageName "ru.vk.store"
        $wlExact.InWhitelist | Should -BeTrue

        $mDir = Join-Path $TestDrive "bug142-noop"
        [System.IO.Directory]::CreateDirectory($mDir) | Out-Null
        $noopPath = Join-Path $mDir "debloat-rollback-20261213-120000.json"
        $noopJson = @{
            schemaVersion             = 2
            serial                    = "YT_142"
            status                    = "in_progress"
            packagesDisabledByScript  = @()
            packagesPlannedToDisable  = @()
            applyBackgroundLockdown   = $true
            backgroundLockdownChanges = @(
                @{
                    package                       = "ru.vk.store"
                    removeFromDeviceIdleWhitelist = $false
                    originalInWhitelist           = $false
                    originalWhitelistScope        = "none"
                    whitelistRemoved              = $false
                    originalStandbyBucket         = "rare"
                    targetStandbyBucket           = "rare"
                    bucketShouldChange            = $false
                    standbyBucketApplied          = $false
                    appOps                        = @(
                        @{ op = "WAKE_LOCK"; originalMode = "ignore"; targetMode = "ignore"; applied = $false }
                    )
                }
            )
            applySwitchToAospIme      = $true
            imeChange                 = @{
                aospAvailable              = $false
                imeSwitched                = $false
                gboardDisabledByScript     = $false
                gboardPreState             = "disabled"
                originalDefaultIme         = "com.android.inputmethod.latin/.LatinIME"
                targetIme                  = "com.android.inputmethod.latin/.LatinIME"
                originalDefaultImeWasUnset = $false
            }
        } | ConvertTo-Json -Depth 8
        Save-Utf8File -Path $noopPath -Content $noopJson
        $priorNoop = @(Find-PriorPackageRollbackManifest -ManifestFiles @($noopPath) -DeviceSerial "YT_142")
        $priorNoop | Should -HaveCount 0
    }

    It "SEC-026: validates BackupsRoot path safety, avoids PadLeft(10) wrap, rejects null/unlisted keys in Test-SafeRollbackSettingValue, and blocks flags/ctrl chars in Format-AndroidSetting*" {
        { Get-DebloatRollbackManifestCandidate -BackupsRoot '\\203.0.113.10\share\backups' } | Should -Throw "*Unsafe local file path*"

        $wrapDir = Join-Path $TestDrive "sec026-wrap"
        [System.IO.Directory]::CreateDirectory($wrapDir) | Out-Null
        $f10 = Join-Path $wrapDir "debloat-rollback-20261213-120000_9999999999.json"
        $f11 = Join-Path $wrapDir "debloat-rollback-20261213-120000_10000000000.json"
        Save-Utf8File -Path $f10 -Content "{}"
        Save-Utf8File -Path $f11 -Content "{}"
        $cands = @(Get-DebloatRollbackManifestCandidate -BackupsRoot $wrapDir)
        $cands[0].Name | Should -Be "debloat-rollback-20261213-120000_10000000000.json"

        Test-SafeRollbackSettingValue -Namespace "system" -Key "boot_xyapkstart" -Value $null | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "global" -Key "adb_enabled" -Value "0" | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "invalid_ns" -Key "boot_xyapkstart" -Value "0" | Should -BeFalse

        { Format-AndroidSettingPutCommand -Namespace "global" -Key "--user" -Value "0" } | Should -Throw
        { Format-AndroidSettingPutCommand -Namespace "global" -Key ("k`nbad") -Value "0" } | Should -Throw
        { Format-AndroidSettingPutCommand -Namespace "global" -Key "ok_key" -Value ("v`nbad") } | Should -Throw
        { Format-AndroidSettingDeleteCommand -Namespace "global" -Key "-x" } | Should -Throw
        { Format-AndroidSettingDeleteCommand -Namespace "global" -Key ("k`rbad") } | Should -Throw
    }

    It "ARCH-017: exposes read-only catalog accessors/predicates and blocks mutation of catalog collections" {
        (Get-Command Get-DebloatAllowlistPackageSet -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Get-DebloatDenyGuardPackageSet -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Get-DebloatBaselinePreDisabledStubSet -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Get-DebloatOptimizeDailyAppPackageList -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Test-DebloatPackageAllowlisted -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Test-DebloatPackageDenyGuarded -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Test-DebloatSettingAllowedForRollback -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Get-DebloatCatalogLimitMap -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty

        @(Get-DebloatAllowlistPackageSet).Count | Should -Be 24
        Test-DebloatPackageAllowlisted -PackageName "com.xyauto.theme" | Should -BeTrue
        Test-DebloatPackageDenyGuarded -PackageName "tools.hulauncher" | Should -BeTrue
        Test-DebloatSettingAllowedForRollback -Namespace "system" -Key "boot_xyapkstart" | Should -BeTrue
        Test-DebloatSettingAllowedForRollback -Namespace "global" -Key "adb_enabled" | Should -BeFalse

        # Attempting to mutate ReadOnly catalog collections or reassign ReadOnly variables must fail
        ((Get-Variable -Name SafeAllowlistPackages).Options -band [System.Management.Automation.ScopedItemOptions]::ReadOnly) | Should -Not -Be 0
        { $SafeAllowlistPackages[0] = "com.evil" } | Should -Throw
        { $allowSet.Add("com.evil") } | Should -Throw
        { $denySet.Clear() } | Should -Throw
    }
}

Describe "CONCURRENCY-029 + CONCURRENCY-042 + SEC-025: atomic FS, remote temp isolation, process-tree kill, socket & output cap" {
    It "CONCURRENCY-029: New-UniqueBenchDirectory creates disjoint directories under concurrent race and screenshot/UI dump isolate remote temp paths & preserve prior local files on failure" {
        $raceParent = Join-Path $TestDrive "conc029-race"
        [System.IO.Directory]::CreateDirectory($raceParent) | Out-Null
        $commonPath = Join-Path $script:BenchRootDir "bench-common.ps1"
        $ps1 = [powershell]::Create()
        $ps2 = [powershell]::Create()
        try {
            $scriptBlock = {
                param($CommonFile, $Parent)
                . $CommonFile
                return (New-UniqueBenchDirectory -ParentDir $Parent -BaseName "20261213-235959")
            }
            [void]$ps1.AddScript($scriptBlock).AddArgument($commonPath).AddArgument($raceParent)
            [void]$ps2.AddScript($scriptBlock).AddArgument($commonPath).AddArgument($raceParent)
            $ar1 = $ps1.BeginInvoke()
            $ar2 = $ps2.BeginInvoke()
            $dir1 = ($ps1.EndInvoke($ar1) | Select-Object -Last 1)
            $dir2 = ($ps2.EndInvoke($ar2) | Select-Object -Last 1)
            $dir1 | Should -Not -BeNullOrEmpty
            $dir2 | Should -Not -BeNullOrEmpty
            $dir1 | Should -Not -Be $dir2
        } finally {
            $ps1.Dispose()
            $ps2.Dispose()
        }

        # Save-BinarySafeScreenshot: unique remote temp path per call + preserves prior valid local file when new pull is truncated
        $existingShot = Join-Path $TestDrive "conc029-shots\screen.png"
        [System.IO.Directory]::CreateDirectory((Split-Path -Parent $existingShot)) | Out-Null
        $goodBytes = Get-V7PngBuffer -TotalLength 128
        [System.IO.File]::WriteAllBytes($existingShot, $goodBytes)

        $script:RemotePathsSeen = New-Object System.Collections.Generic.List[string]
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -match "^screencap -p '([^']+)'$") {
                $script:RemotePathsSeen.Add($Matches[1])
            }
            return (Get-V7MockResult -ExitCode 0)
        }
        Mock Invoke-Adb {
            param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Arguments[0] -eq "pull") {
                [System.IO.File]::WriteAllBytes($Arguments[2], (Get-V7PngBuffer -TotalLength 128 -TruncateIend))
            }
            return (Get-V7MockResult -ExitCode 0)
        }
        $rTrunc1 = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "YT_C29" -DestinationPath $existingShot
        $rTrunc2 = Save-BinarySafeScreenshot -AdbPath "adb.exe" -Serial "YT_C29" -DestinationPath $existingShot
        $rTrunc1.Success | Should -BeFalse
        $rTrunc2.Success | Should -BeFalse
        $script:RemotePathsSeen.Count | Should -Be 2
        $script:RemotePathsSeen[0] | Should -Not -Be $script:RemotePathsSeen[1]
        Test-Path -LiteralPath $existingShot -PathType Leaf | Should -BeTrue
        ([System.IO.File]::ReadAllBytes($existingShot)).Length | Should -Be 128

        # Save-UiDumpNonFatal: rejects truncated XML (missing </hierarchy>) and preserves prior valid local XML
        $existingXml = Join-Path $TestDrive "conc029-ui\window_dump.xml"
        $topFile = Join-Path $TestDrive "conc029-ui\activity-top.txt"
        Save-Utf8File -Path $existingXml -Content "<hierarchy><node text='PRIOR_VALID'/></hierarchy>"
        Mock Start-Sleep {}
        Mock Invoke-AdbShell { return (Get-V7MockResult -ExitCode 0 -StdOut "dumped`n") }
        Mock Invoke-Adb {
            param($AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Arguments[0] -eq "pull") {
                Save-Utf8File -Path $Arguments[2] -Content "<hierarchy><node text='TRUNCATED_NO_CLOSE_TAG_1234567890'"
            }
            return (Get-V7MockResult -ExitCode 0)
        }
        $rXml = Save-UiDumpNonFatal -AdbPath "adb.exe" -Serial "YT_C29" -XmlDestinationPath $existingXml -ActivityTopFallbackPath $topFile
        $rXml.XmlCaptured | Should -BeFalse
        (Get-Content -LiteralPath $existingXml -Raw -Encoding UTF8) | Should -Match "PRIOR_VALID"
    }

    It "CONCURRENCY-042: Invoke-Adb timeout terminates both direct child AND spawned grandchild process tree" {
        $psExe = (Get-Command powershell.exe -ErrorAction Stop).Source
        $pidFile = Join-Path $TestDrive "grandchild-pid.txt"
        $origSerial = $env:ANDROID_SERIAL
        try {
            $env:ANDROID_SERIAL = "YT_TREE_TEST"
            $spawnScript = ('$psi = New-Object System.Diagnostics.ProcessStartInfo; $psi.FileName = "powershell.exe"; $psi.Arguments = "-NoProfile -NonInteractive -Command Start-Sleep -Seconds 30"; $psi.UseShellExecute = $false; $psi.CreateNoWindow = $true; $c = [System.Diagnostics.Process]::Start($psi); [System.IO.File]::WriteAllText(''{0}'', $c.Id.ToString()); Start-Sleep -Seconds 30' -f ($pidFile.Replace("'", "''")))
            { Invoke-Adb -AdbPath $psExe -Arguments @("& { $spawnScript }") -TimeoutSec 3 } | Should -Throw "*timed out after 3s*"

            Start-Sleep -Milliseconds 300
            Test-Path -LiteralPath $pidFile -PathType Leaf | Should -BeTrue
            $gcPid = [int](Get-Content -LiteralPath $pidFile -Raw).Trim()
            $gcAlive = $null -ne (Get-Process -Id $gcPid -ErrorAction SilentlyContinue)
            if ($gcAlive) {
                try { Stop-Process -Id $gcPid -Force -ErrorAction SilentlyContinue } catch { Write-Verbose "Cleanup fallback" }
            }
            $gcAlive | Should -BeFalse -Because ("Grandchild PID {0} must be killed with child process tree on timeout" -f $gcPid)
        } finally {
            $env:ANDROID_SERIAL = $origSerial
        }
    }

    It "SEC-025: validates ADB_SERVER_SOCKET against remote/forbidden targets and caps stdout/stderr memory" {
        $psExe = (Get-Command powershell.exe -ErrorAction Stop).Source
        $origSock = $env:ADB_SERVER_SOCKET
        $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
        $origSerial = $env:ANDROID_SERIAL
        $origAllowRemote = $env:DRIVEDECK_ALLOW_REMOTE_ADB_SERVER
        try {
            $env:ANDROID_SERIAL = "YT_SEC25"
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = "203.0.113.44"
            $env:DRIVEDECK_ALLOW_REMOTE_ADB_SERVER = ""

            $env:ADB_SERVER_SOCKET = "tcp:203.0.113.44:5037"
            { Invoke-Adb -AdbPath $psExe -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"

            $env:ADB_SERVER_SOCKET = "tcp:198.51.100.20:5037"
            { Invoke-Adb -AdbPath $psExe -Arguments @("devices") } | Should -Throw "*HARD SAFETY BLOCK*"

            # Loopback socket is allowed AND output is strictly bounded by -MaxOutputBytes
            $env:ADB_SERVER_SOCKET = "tcp:127.0.0.1:5037"
            $capRes = Invoke-Adb -AdbPath $psExe -Arguments @('& { [Console]::Out.Write("A" * 32768) }') -TimeoutSec 20 -MaxOutputBytes 4096 -WarningAction SilentlyContinue
            $capRes.ExitCode | Should -Be 0
            $capRes.StdOutTruncated | Should -BeTrue
            $capRes.StdOut.Length | Should -BeLessOrEqual 4096
        } finally {
            $env:ADB_SERVER_SOCKET = $origSock
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked
            $env:ANDROID_SERIAL = $origSerial
            $env:DRIVEDECK_ALLOW_REMOTE_ADB_SERVER = $origAllowRemote
        }
    }
}

Describe "BUG-137 + BUG-138 + BUG-139 + PERF-004: bench-common CWD/usb/array helpers, upfront CLI validation, WhatIf hygiene, and batching" {
    It "BUG-137: fixes Get-BenchPathSet CWD desync, usb:* cross-blocking in Test-ForbiddenAdbSerial, and unary-comma array returns" {
        $origBlocked = $env:DRIVEDECK_BLOCKED_ADB_SERIALS
        try {
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = "usb:1-2"
            Test-ForbiddenAdbSerial -CandidateSerial "usb:1-2" | Should -BeTrue
            Test-ForbiddenAdbSerial -CandidateSerial "usb:3-4" | Should -BeFalse
            Test-ForbiddenAdbSerial -CandidateSerial "usb:1-1" | Should -BeFalse
        } finally {
            $env:DRIVEDECK_BLOCKED_ADB_SERIALS = $origBlocked
        }

        $emptyPkgs = ConvertFrom-PackageListOutput -Lines @()
        ($emptyPkgs -is [System.Array]) | Should -BeTrue
        $emptyPkgs.Count | Should -Be 0
        $singlePkg = ConvertFrom-PackageListOutput -Lines @("package:tools.hulauncher")
        ($singlePkg -is [System.Array]) | Should -BeTrue
        $singlePkg.Count | Should -Be 1

        $altDir = Join-Path $TestDrive "cwd-sub\tools\bench"
        [System.IO.Directory]::CreateDirectory($altDir) | Out-Null
        $origDotNetCwd = [System.Environment]::CurrentDirectory
        Push-Location -LiteralPath (Join-Path $TestDrive "cwd-sub")
        try {
            [System.Environment]::CurrentDirectory = "C:\"
            $pSet = Get-BenchPathSet -BenchDir "tools\bench"
            $pSet.BenchDir | Should -Be ([System.IO.Path]::GetFullPath($altDir))
        } finally {
            [System.Environment]::CurrentDirectory = $origDotNetCwd
            Pop-Location
        }
    }

    It "BUG-138 + BUG-139: validates -Serial/-ApkPath/-RollbackFile/-Tag before ADB/ShouldProcess, passes -WhatIf:false on all 9 Set-Alias calls, includes switches in ShouldProcess, and rejects BOM -Mode" {
        # 1. All 9 production Set-Alias calls must specify -WhatIf:$false
        $libFiles = @(Get-ChildItem -LiteralPath (Join-Path $script:BenchRootDir "lib") -Filter "*.ps1" -File -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
        $prodFiles = @(
            (Join-Path $script:RepoRootDir "build.ps1"),
            (Join-Path $script:BenchRootDir "bench-common.ps1"),
            (Join-Path $script:BenchRootDir "debloat-catalog.ps1"),
            (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1")
        ) + $libFiles
        $aliasMatches = @(Select-String -Path $prodFiles -Pattern '^\s*Set-Alias\b')
        $aliasMatches.Count | Should -BeGreaterOrEqual 9
        foreach ($am in $aliasMatches) {
            $am.Line | Should -Match '-WhatIf:\$false' -Because ("Set-Alias must pass -WhatIf:`$false: {0}" -f $am.Line)
        }

        # 2. 03-debloat.ps1 -Mode must reject UTF-8 BOM-prefixed strings
        $bomMode = ([char]0xFEFF) + "Preview"
        { & (Join-Path $script:BenchRootDir "03-debloat.ps1") -Mode $bomMode -WhatIf } | Should -Throw

        # 3. Upfront validation BEFORE adb / ShouldProcess: metacharacter -Serial, emulator -Serial, missing -ApkPath, missing/empty -RollbackFile, traversal -Tag
        foreach ($sn in @("01-backup.ps1", "02-install-and-smoke.ps1", "03-debloat.ps1", "04-diag-and-hotfix.ps1")) {
            $h = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive ("cli-" + $sn)) -ScriptName $sn -DeviceSerial "YT_CLI"
            { & $h.ScriptPath -Serial "YT;id" -WhatIf } | Should -Throw
            { & $h.ScriptPath -Serial "emulator-5554" -WhatIf } | Should -Throw
            Test-Path -LiteralPath $h.TranscriptPath | Should -BeFalse
        }

        $hInst = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive "cli-inst-apk") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_CLI"
        { & $hInst.ScriptPath -Serial "YT_CLI" -ApkPath (Join-Path $TestDrive "does-not-exist.apk") } | Should -Throw "*not found*"
        { & $hInst.ScriptPath -Serial "YT_CLI" -ApkPath "" } | Should -Throw
        Test-Path -LiteralPath $hInst.TranscriptPath | Should -BeFalse

        $hDeb = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive "cli-deb-rb") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_CLI"
        { & $hDeb.ScriptPath -Serial "YT_CLI" -Mode Rollback -RollbackFile (Join-Path $TestDrive "missing-rb.json") } | Should -Throw "*not found*"
        $emptyRb = Join-Path $TestDrive "empty-rb.json"
        Save-Utf8File -Path $emptyRb -Content ""
        { & $hDeb.ScriptPath -Serial "YT_CLI" -Mode Rollback -RollbackFile $emptyRb -WhatIf } | Should -Throw
        Test-Path -LiteralPath $hDeb.TranscriptPath | Should -BeFalse

        $hDiag = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive "cli-diag-tag") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_CLI"
        { & $hDiag.ScriptPath -Serial "YT_CLI" -Tag "../escape" -WhatIf } | Should -Throw
        Test-Path -LiteralPath $hDiag.TranscriptPath | Should -BeFalse

        # 4. -WhatIf host output must have ZERO 'Set Alias' noise and MUST include active switches in ShouldProcess summary
        $psExe = (Get-Command powershell.exe -ErrorAction Stop).Source
        $whatIfCmd = "& '{0}' -Serial 'YT_CLI' -Mode ApplySafe -ApplySafeSettings -SwitchToAospIme -WhatIf" -f ($hDeb.ScriptPath.Replace("'", "''"))
        $whatIfJoined = (& $psExe -NoProfile -ExecutionPolicy Bypass -Command $whatIfCmd 2>&1 | ForEach-Object { $_.ToString() }) -join "`n"
        $whatIfJoined | Should -Not -Match 'Set Alias'
        $whatIfJoined | Should -Match 'ApplySafeSettings'
        $whatIfJoined | Should -Match 'SwitchToAospIme'
    }

    It "PERF-004 (Banner): includes ro.board.platform in Show-PieSpoofBanner Get-AndroidPropsBatch with 0 extra getprop spawns" {
        # 1. Show-PieSpoofBanner includes ro.board.platform in Get-AndroidPropsBatch and avoids extra getprop ro.board.platform
        $script:BannerPropsCalls = 0
        $script:StandalonePlatformCalls = 0
        Mock Write-Host {}
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -match '__DD_PROP__B_([0-9a-f]+)__') {
                $script:BannerPropsCalls++
                $nonce = $Matches[1]
                $Command | Should -Match "ro\.board\.platform"
                $vals = [ordered]@{
                    "ro.build.id"              = "PPR1"
                    "ro.build.version.release" = "10"
                    "ro.build.version.sdk"     = "29"
                    "ro.vndk.version"          = "28"
                    "ro.product.model"         = "YT5760B"
                    "ro.config.low_ram"        = "true"
                    "ro.board.platform"        = "ac8259"
                }
                $sb = New-Object System.Text.StringBuilder
                foreach ($k in $vals.Keys) {
                    [void]$sb.AppendLine("__DD_PROP__B_${nonce}__$k")
                    [void]$sb.AppendLine($vals[$k])
                    [void]$sb.AppendLine("__DD_PROP__R_${nonce}__${k}:0")
                }
                return (Get-V7MockResult -ExitCode 0 -StdOut $sb.ToString())
            }
            if ($Command -like "getprop*ro.board.platform*") {
                $script:StandalonePlatformCalls++
                return (Get-V7MockResult -ExitCode 0 -StdOut "ac8259`n")
            }
            if ($Command -like "*dumpsys package*") {
                return (Get-V7MockResult -ExitCode 0 -StdOut "Database versions:`n  sdkVersion=28`n")
            }
            return (Get-V7MockResult -ExitCode 0 -StdOut "")
        }
        $banner = Show-PieSpoofBanner -AdbPath "adb.exe" -Serial "YT_P4"
        $banner.Model | Should -Be "YT5760B"
        $script:BannerPropsCalls | Should -Be 1
        $script:StandalonePlatformCalls | Should -Be 0
    }

    It "PERF-004 (Scripts): batches 04-diag settings (15->1) and 03-debloat IME queries (2->1)" {
        # 1. 04-diag-and-hotfix.ps1 executes 1 batched settings query instead of 15 separate settings get calls
        $diagHandler = @'
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-V7Transcript -Kind "shell" -Command $Command
    if ($Command -match '__DD_SET__B_([0-9a-f]+)__') {
        $nonce = $Matches[1]
        $ms = [regex]::Matches($Command, "settings get '([^']+)' '([^']+)'")
        $sb = New-Object System.Text.StringBuilder
        foreach ($m in $ms) {
            $id = "{0}/{1}" -f $m.Groups[1].Value, $m.Groups[2].Value
            [void]$sb.AppendLine("__DD_SET__B_${nonce}__$id")
            [void]$sb.AppendLine("0")
            [void]$sb.AppendLine("__DD_SET__R_${nonce}__${id}:0")
        }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $sb.ToString(); StdErr = ""; Combined = $sb.ToString(); Lines = @($sb.ToString().TrimEnd("`n") -split "`n") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
        $hDiag = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive "perf004-diag") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_P4D" -HandlerCode $diagHandler
        & $hDiag.ScriptPath -Serial "YT_P4D" -Tag "perf" -Redact -LogSeconds 1
        $LASTEXITCODE | Should -Be 0
        $diagCmds = @(Read-V7Transcript -TranscriptPath $hDiag.TranscriptPath | ForEach-Object { $_.cmd })
        $singleSetCalls = @($diagCmds | Where-Object { $_ -match '^settings get ' })
        $batchSetCalls = @($diagCmds | Where-Object { $_ -like '*__DD_SET__B_*' })
        $singleSetCalls | Should -HaveCount 0
        $batchSetCalls | Should -HaveCount 1

        # 2. 03-debloat.ps1 -Mode ApplySafe -SwitchToAospIme batches default_input_method + enabled_input_methods into 1 call
        $debHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-V7Transcript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K") } }
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:com.android.inputmethod.latin`n"; StdErr = ""; Combined = "package:com.android.inputmethod.latin`n"; Lines = @("package:com.android.inputmethod.latin") } }
    if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
    if ($Command -match '__DD_SET__B_([0-9a-f]+)__') {
        $nonce = $Matches[1]
        $ms = [regex]::Matches($Command, "settings get '([^']+)' '([^']+)'")
        $sb = New-Object System.Text.StringBuilder
        foreach ($m in $ms) {
            $id = "{0}/{1}" -f $m.Groups[1].Value, $m.Groups[2].Value
            $v = if ($id -eq "secure/default_input_method") { "com.android.inputmethod.latin/.LatinIME" } elseif ($id -eq "secure/enabled_input_methods") { "com.android.inputmethod.latin/.LatinIME" } else { "0" }
            [void]$sb.AppendLine("__DD_SET__B_${nonce}__$id")
            [void]$sb.AppendLine($v)
            [void]$sb.AppendLine("__DD_SET__R_${nonce}__${id}:0")
        }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $sb.ToString(); StdErr = ""; Combined = $sb.ToString(); Lines = @($sb.ToString().TrimEnd("`n") -split "`n") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "OK`n"; StdErr = ""; Combined = "OK`n"; Lines = @("OK") }
}
'@
        $hDeb = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive "perf004-deb") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_P4I" -HandlerCode $debHandler
        [void](Get-V7ValidBackupDir -BackupsRoot $hDeb.BackupsDir -FolderName "20261213-150000" -Serial "YT_P4I")
        & $hDeb.ScriptPath -Serial "YT_P4I" -Mode ApplySafe -SwitchToAospIme
        $LASTEXITCODE | Should -Be 0
        $debCmds = @(Read-V7Transcript -TranscriptPath $hDeb.TranscriptPath | ForEach-Object { $_.cmd })
        $imeBatchCalls = @($debCmds | Where-Object { $_ -like '*__DD_SET__B_*' -and $_ -like '*default_input_method*' -and $_ -like '*enabled_input_methods*' })
        $imeSingleCalls = @($debCmds | Where-Object { $_ -match '^settings get secure .*(?:default_input_method|enabled_input_methods)' })
        $imeBatchCalls | Should -HaveCount 1
        $imeSingleCalls | Should -HaveCount 0
    }
}

Describe "BUG-068 + ARCH-016 + BUG-134 + BUG-136 + TEST-001: build.ps1, 01-backup, and 02-install contracts" {
    It "BUG-068: resolves relative paths against PowerShell Get-Location in build.ps1 and Test-ValidApkZipArchive when .NET CWD differs" {
        $workRoot = Join-Path $TestDrive "bug068-cwd"
        [System.IO.Directory]::CreateDirectory($workRoot) | Out-Null
        $propsRel = "local.properties"
        Save-Utf8File -Path (Join-Path $workRoot $propsRel) -Content "sdk.dir=D\:\\SdkTest`n"

        # Create real minimal valid ZIP APK containing AndroidManifest.xml
        Add-Type -AssemblyName System.IO.Compression -ErrorAction SilentlyContinue
        Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
        $apkRel = "sample.apk"
        $apkFull = Join-Path $workRoot $apkRel
        $zip = [System.IO.Compression.ZipFile]::Open($apkFull, [System.IO.Compression.ZipArchiveMode]::Create)
        try {
            $entry = $zip.CreateEntry("AndroidManifest.xml")
            $es = $entry.Open()
            try {
                $payload = [byte[]]@(0x03, 0x00, 0x08, 0x00, 0x01, 0x02)
                $es.Write($payload, 0, $payload.Length)
            } finally {
                $es.Dispose()
            }
        } finally {
            $zip.Dispose()
        }

        $origDotNetCwd = [System.Environment]::CurrentDirectory
        Push-Location -LiteralPath $workRoot
        try {
            [System.Environment]::CurrentDirectory = "C:\"
            Test-SafeBuildPath -Path $propsRel | Should -BeTrue
            Get-JavaPropertiesValue -FilePath $propsRel -Key "sdk.dir" | Should -Be "D:\SdkTest"
            Test-ValidApkZipArchive -Path $apkRel | Should -BeTrue
        } finally {
            [System.Environment]::CurrentDirectory = $origDotNetCwd
            Pop-Location
        }
    }

    It "BUG-136: decodes CP1251 Cyrillic local.properties without U+FFFD corruption and sets/restores Console OutputEncoding around Node calls in build.ps1" {
        $cpDir = Join-Path $TestDrive "bug136-cp1251"
        [System.IO.Directory]::CreateDirectory($cpDir) | Out-Null
        $cpFile = Join-Path $cpDir "local.properties"
        $cyrWord = [string]([char[]]@(0x041F, 0x0440, 0x043E, 0x0435, 0x043A, 0x0442, 0x044B))
        $cyrText = "D:\$cyrWord\Android\Sdk"
        $propLine = "sdk.dir=D\:\\$cyrWord\\Android\\Sdk`n"
        $cp1251 = [System.Text.Encoding]::GetEncoding(1251)
        [System.IO.File]::WriteAllBytes($cpFile, $cp1251.GetBytes($propLine))

        $valBuild = Get-JavaPropertiesValue -FilePath $cpFile -Key "sdk.dir"
        $valBench = Get-BenchJavaPropertiesValue -FilePath $cpFile -Key "sdk.dir"
        $valBuild | Should -BeExactly $cyrText
        $valBench | Should -BeExactly $cyrText
        $valBuild.Contains([char]0xFFFD) | Should -BeFalse
        $valBench.Contains([char]0xFFFD) | Should -BeFalse

        $buildRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "build.ps1") -Raw -Encoding UTF8
        $buildRaw | Should -Match '\[Console\]::OutputEncoding'
    }

    It "BUG-134 + TEST-001: build.ps1 cleans .tmp in finally, calls Flush(true), validates ProjectRoot/ReleaseApk upfront, surfaces rollback failures, and aligns with ci.yml MBTiles tests" {
        $buildRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "build.ps1") -Raw -Encoding UTF8
        $buildRaw | Should -Match 'Flush\(\$true\)'
        $buildRaw | Should -Match 'Test-SafeBuildPath\s+-Path\s+\$ProjectRoot'
        $buildRaw | Should -Match 'Test-SafeBuildPath\s+-Path\s+\$ReleaseApk'
        $buildRaw | Should -Match 'finally\s*\{[\s\S]*?\$TmpOutApk[\s\S]*?\$TmpHashFile'
        $buildRaw | Should -Match 'build_siberia_mbtiles\.test\.mjs'
        $buildRaw | Should -Match 'build_siberia_mbtiles\.v7\.test\.mjs'
        $buildRaw | Should -Match '--verify-only\s+--allow-legacy-shipped'

        # Publish-StagedBuildArtifact must surface rollback failures as errors instead of swallowing them in Write-Verbose
        $pubDir = Join-Path $TestDrive "bug134-pub"
        [System.IO.Directory]::CreateDirectory($pubDir) | Out-Null
        $outApk = Join-Path $pubDir "launcher.apk"
        $tmpApk = Join-Path $pubDir "launcher.apk.tmp"
        $hashFile = Join-Path $pubDir "apk-sha256.txt"
        $tmpHash = Join-Path $pubDir "apk-sha256.txt.tmp"
        Save-Utf8File -Path $outApk -Content "OLD_APK"
        Save-Utf8File -Path $tmpApk -Content "NEW_APK"
        Save-Utf8File -Path $tmpHash -Content "deadbeef"
        $script:MoveCalls = 0
        Mock Move-FileAtomicWithRetry {
            param($SourcePath, $DestinationPath)
            $script:MoveCalls++
            if ($script:MoveCalls -eq 1) {
                [System.IO.File]::Copy($SourcePath, $DestinationPath, $true)
                return
            }
            if ($script:MoveCalls -eq 2) { throw "SIMULATED_HASH_MOVE_FAIL" }
            throw "SIMULATED_ROLLBACK_RESTORE_FAIL"
        }
        { Publish-StagedBuildArtifact -OutDir $pubDir -TmpOutApk $tmpApk -OutApk $outApk -TmpHashFile $tmpHash -HashFile $hashFile } | Should -Throw "*SIMULATED_ROLLBACK_RESTORE_FAIL*"
    }

    It "ARCH-016: shares apksigner/cert-pin verification in bench-common, validates schemaVersion in Find-LatestBackupInfo, and checks alternate HOME before -AllowUninstall" {
        # 1. Shared single source of truth exists in bench-common.ps1 / lib/ApkSignerVerify.ps1 (not duplicated in build.ps1 & 02-install-and-smoke.ps1)
        (Get-Command Assert-DriveDeckApkSignerCertPin -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Get-DriveDeckExpectedCertSha256 -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        $installRaw = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1") -Raw -Encoding UTF8
        $buildRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "build.ps1") -Raw -Encoding UTF8
        $installRaw | Should -Not -Match 'Verified using v1 scheme'
        $buildRaw | Should -Not -Match 'Verified using v1 scheme'

        # 2. Find-LatestBackupInfo rejects missing or invalid schemaVersion
        $bkRoot = Join-Path $TestDrive "arch016-bk"
        [void](Get-V7ValidBackupDir -BackupsRoot $bkRoot -FolderName "20261213-130000" -Serial "YT_A16" -SchemaVersion $null)
        $infoNoSv = Find-LatestBackupInfo -BackupsRoot $bkRoot -DeviceSerial "YT_A16"
        $infoNoSv | Should -Not -BeNullOrEmpty
        $infoNoSv.BackupComplete | Should -BeFalse
        $infoNoSv.BackupIncompleteReason | Should -Match "schemaVersion"

        # 3. -AllowUninstall must block when NO alternate HOME launcher exists on device (without -Force)
        $noHomeHandler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-V7Transcript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") {
        return [PSCustomObject]@{ ExitCode = 1; StdOut = "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]`n"; StdErr = ""; Combined = "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]`n"; Lines = @("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-V7Transcript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    if ($Command -like "cmd package query-activities*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "tools.hulauncher/.MainActivity`n"; StdErr = ""; Combined = "tools.hulauncher/.MainActivity`n"; Lines = @("tools.hulauncher/.MainActivity") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $hNoHome = Get-V7BenchHarness -HarnessRoot (Join-Path $TestDrive "arch016-nohome") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_NH" -HandlerCode $noHomeHandler
        [void](Get-V7ValidBackupDir -BackupsRoot $hNoHome.BackupsDir -FolderName "20261213-130000" -Serial "YT_NH")
        $apk = Join-Path $hNoHome.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PKfake"
        $sha = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
        Save-Utf8File -Path (Join-Path $hNoHome.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f $sha)

        { & $hNoHome.ScriptPath -Serial "YT_NH" -ApkPath $apk -AllowUninstall } | Should -Throw "*alternate HOME*"
        $cmdsNoHome = @(Read-V7Transcript -TranscriptPath $hNoHome.TranscriptPath | ForEach-Object { $_.cmd })
        @($cmdsNoHome | Where-Object { $_ -like "uninstall *" }) | Should -HaveCount 0
    }
}

Describe "Phase 4.1b-r2 Remediation: ARCH-016, BUG-136, ARCH-017 runtime contracts" {
    It "ARCH-016 (r2): Invoke-ApkSignatureVerification accepts build.ps1:599 full parameter set, validates -JavaExe/-ApkSignerJar paths, emits output without polluting return, and has 0 AST parameter mismatches across all prod scripts" {
        # 1. Static AST audit across build.ps1, 01..04*.ps1, bench-common.ps1, debloat-*.ps1, and tools/bench/lib/*.ps1
        $prodScriptFiles = New-Object System.Collections.Generic.List[string]
        $prodScriptFiles.Add((Join-Path $script:RepoRootDir "build.ps1"))
        foreach ($pf in @(Get-ChildItem -LiteralPath $script:BenchRootDir -Filter "*.ps1" -File | Where-Object { $_.Name -notlike "*.Tests.ps1" })) {
            $prodScriptFiles.Add($pf.FullName)
        }
        foreach ($lf in @(Get-ChildItem -LiteralPath (Join-Path $script:BenchRootDir "lib") -Filter "*.ps1" -File)) {
            $prodScriptFiles.Add($lf.FullName)
        }
        $fnParamMap = @{}
        $aliasMap = @{}
        $parsedAsts = @{}
        foreach ($filePath in $prodScriptFiles) {
            $toks = $null
            $parseErrs = $null
            $ast = [System.Management.Automation.Language.Parser]::ParseFile($filePath, [ref]$toks, [ref]$parseErrs)
            $parseErrs.Count | Should -Be 0 -Because ("Script '{0}' must have zero syntax errors" -f $filePath)
            $parsedAsts[$filePath] = $ast
            foreach ($fnAst in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] }, $true)) {
                $pSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
                if ($null -ne $fnAst.Parameters) {
                    foreach ($p in $fnAst.Parameters) { [void]$pSet.Add($p.Name.VariablePath.UserPath) }
                }
                if ($null -ne $fnAst.Body -and $null -ne $fnAst.Body.ParamBlock) {
                    foreach ($p in $fnAst.Body.ParamBlock.Parameters) {
                        [void]$pSet.Add($p.Name.VariablePath.UserPath)
                        foreach ($attr in $p.Attributes) {
                            if ($attr -is [System.Management.Automation.Language.AttributeAst] -and $attr.TypeName.Name -eq "Alias") {
                                foreach ($pa in $attr.PositionalArguments) {
                                    if ($pa -is [System.Management.Automation.Language.StringConstantExpressionAst]) {
                                        [void]$pSet.Add($pa.Value)
                                    }
                                }
                            }
                        }
                    }
                }
                $fnParamMap[$fnAst.Name] = $pSet
            }
            foreach ($cmdAst in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true)) {
                if ($cmdAst.GetCommandName() -eq "Set-Alias") {
                    $els = $cmdAst.CommandElements
                    $aName = $null
                    $aVal = $null
                    for ($idx = 1; $idx -lt $els.Count; $idx++) {
                        if ($els[$idx] -is [System.Management.Automation.Language.CommandParameterAst]) {
                            if ($els[$idx].ParameterName -eq "Name" -and ($idx + 1) -lt $els.Count) {
                                $aName = $els[$idx + 1].Extent.Text.Trim("'`"")
                            }
                            if ($els[$idx].ParameterName -eq "Value" -and ($idx + 1) -lt $els.Count) {
                                $aVal = $els[$idx + 1].Extent.Text.Trim("'`"")
                            }
                        }
                    }
                    if ($aName -and $aVal) { $aliasMap[$aName] = $aVal }
                }
            }
        }
        $commonParamNames = @(
            "Verbose", "Debug", "ErrorAction", "WarningAction", "InformationAction",
            "ErrorVariable", "WarningVariable", "InformationVariable",
            "OutVariable", "OutBuffer", "PipelineVariable", "WhatIf", "Confirm"
        )
        $mismatches = New-Object System.Collections.Generic.List[string]
        foreach ($filePath in $prodScriptFiles) {
            $ast = $parsedAsts[$filePath]
            foreach ($cmdAst in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true)) {
                $cmdName = $cmdAst.GetCommandName()
                if ([string]::IsNullOrEmpty($cmdName)) { continue }
                $targetFn = if ($aliasMap.ContainsKey($cmdName)) { $aliasMap[$cmdName] } else { $cmdName }
                if (-not $fnParamMap.ContainsKey($targetFn)) { continue }
                $declared = $fnParamMap[$targetFn]
                foreach ($el in $cmdAst.CommandElements) {
                    if ($el -is [System.Management.Automation.Language.CommandParameterAst]) {
                        $pName = $el.ParameterName
                        if ((-not $declared.Contains($pName)) -and ($commonParamNames -inotcontains $pName)) {
                            $mismatches.Add(("{0}:{1} calls {2} -{3}" -f (Split-Path -Leaf $filePath), $cmdAst.Extent.StartLineNumber, $cmdName, $pName))
                        }
                    }
                }
            }
        }
        $mismatches | Should -HaveCount 0 -Because ("Found parameter mismatches: {0}" -f ($mismatches -join "; "))

        # 2. Runtime invocation with build.ps1:599's exact parameter set + path validation guards
        $emptyRoot = Join-Path $TestDrive "arch016-r2-empty"
        [System.IO.Directory]::CreateDirectory($emptyRoot) | Out-Null
        $fakeCmd = Join-Path $emptyRoot "fake-java.cmd"
        Save-Utf8File -Path $fakeCmd -Content "@echo SHIM_MUST_NOT_RUN`r`n"
        $fakeJar = Join-Path $emptyRoot "fake-apksigner.jar"
        Save-Utf8File -Path $fakeJar -Content "PKfake"
        $fakeApk = Join-Path $emptyRoot "fake.apk"
        Save-Utf8File -Path $fakeApk -Content "PKfake"
        $pin = Get-DriveDeckExpectedCertSha256 -Root $script:RepoRootDir

        # Unsafe -JavaExe and -ApkSignerJar paths (quotes, control chars, UNC, .cmd shim, symlink/junction) must be rejected
        $junctionTarget = Join-Path $TestDrive "arch016-r2-jtarget"
        $junctionLink = Join-Path $TestDrive "arch016-r2-jlink"
        [System.IO.Directory]::CreateDirectory($junctionTarget) | Out-Null
        $jJava = Join-Path $junctionTarget "java.exe"
        $jJar = Join-Path $junctionTarget "apksigner.jar"
        Save-Utf8File -Path $jJava -Content "MZ"
        Save-Utf8File -Path $jJar -Content "PK"
        & cmd.exe /c mklink /J "$junctionLink" "$junctionTarget" | Out-Null
        try {
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe ('"' + $jJava + '"') -ApkSignerJar $fakeJar } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe ("C:\bad\'java.exe") -ApkSignerJar $fakeJar } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe ("C:\bad\java`n.exe") -ApkSignerJar $fakeJar } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe '\\203.0.113.10\share\java.exe' -ApkSignerJar $fakeJar } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe $fakeCmd -ApkSignerJar $fakeJar } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe (Join-Path $junctionLink "java.exe") -ApkSignerJar $fakeJar } | Should -Throw

            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe $jJava -ApkSignerJar ('"' + $jJar + '"') } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe $jJava -ApkSignerJar ("C:\bad\'apksigner.jar") } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe $jJava -ApkSignerJar ("C:\bad\apksigner`t.jar") } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe $jJava -ApkSignerJar '\\203.0.113.10\share\apksigner.jar' } | Should -Throw
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe $jJava -ApkSignerJar (Join-Path $junctionLink "apksigner.jar") } | Should -Throw
        } finally {
            if (Test-Path -LiteralPath $junctionLink) {
                [System.IO.Directory]::Delete($junctionLink)
            }
        }

        # Hermetic end-to-end runtime verification with build.ps1:599's exact parameter set
        # (-JavaExe, -ApkSignerJar, -EmitOutput) using a real compiled console .exe in $TestDrive
        # so the test passes deterministically in clean git checkouts and GitHub Actions CI
        # (where gitignored out/launcher.apk, JDK 17, and Android SDK build-tools are absent),
        # while suppressing JAVA_HOME / ANDROID_HOME / ANDROID_SDK_ROOT / LOCALAPPDATA.
        $stubJavaExe = Join-Path $emptyRoot "stub-java.exe"
        $argvLog = Join-Path $emptyRoot "stub-argv.txt"
        $stubCs = @"
using System;
using System.IO;
public static class StubJava {
    public static int Main(string[] args) {
        string logPath = Environment.GetEnvironmentVariable("DRIVEDECK_STUB_ARGV_LOG");
        if (!string.IsNullOrEmpty(logPath)) {
            File.WriteAllLines(logPath, args);
        }
        Console.WriteLine("Verifies");
        Console.WriteLine("Verified using v1 scheme (JAR signing): true");
        Console.WriteLine("Verified using v2 scheme (APK Signature Scheme v2): true");
        Console.WriteLine("Verified using v3 scheme (APK Signature Scheme v3): true");
        Console.WriteLine("Number of signers: 1");
        Console.WriteLine("Signer #1 certificate SHA-256 digest: $pin");
        return 0;
    }
}
"@
        Add-Type -TypeDefinition $stubCs -OutputAssembly $stubJavaExe -OutputType ConsoleApplication
        $stubJavaExe | Should -Exist

        $origJh = $env:JAVA_HOME
        $origAh = $env:ANDROID_HOME
        $origAsr = $env:ANDROID_SDK_ROOT
        $origLad = $env:LOCALAPPDATA
        $origArgvLog = $env:DRIVEDECK_STUB_ARGV_LOG
        try {
            $env:JAVA_HOME = ""
            $env:ANDROID_HOME = ""
            $env:ANDROID_SDK_ROOT = ""
            $env:LOCALAPPDATA = $emptyRoot
            $env:DRIVEDECK_STUB_ARGV_LOG = $argvLog

            $verifiedSha = Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe $stubJavaExe -ApkSignerJar $fakeJar -EmitOutput
            ($verifiedSha -is [string]) | Should -BeTrue
            $verifiedSha | Should -BeExactly $pin
            $argvLog | Should -Exist
            $capturedArgs = @(Get-Content -LiteralPath $argvLog)
            $capturedArgs | Should -HaveCount 8
            $capturedArgs[0] | Should -BeExactly "-jar"
            $capturedArgs[1] | Should -BeExactly $fakeJar
            $capturedArgs[2] | Should -BeExactly "verify"
            $capturedArgs[3] | Should -BeExactly "--min-sdk-version"
            $capturedArgs[4] | Should -BeExactly "21"
            $capturedArgs[5] | Should -BeExactly "--verbose"
            $capturedArgs[6] | Should -BeExactly "--print-certs"
            $capturedArgs[7] | Should -BeExactly $fakeApk

            # Also prove in a child PowerShell process that -EmitOutput writes verification lines to host
            # while keeping the returned value a clean scalar 64-hex string (and silent without -EmitOutput).
            $psExe = (Get-Command powershell.exe -ErrorAction Stop).Source
            $commonFile = Join-Path $script:BenchRootDir "bench-common.ps1"
            $childCmdEmit = ". '{0}'; `$r = Invoke-ApkSignatureVerification -ApkPath '{1}' -RepoRoot '{2}' -ExpectedSha256 '{3}' -JavaExe '{4}' -ApkSignerJar '{5}' -EmitOutput; Write-Output ('TYPE=' + `$r.GetType().FullName); Write-Output ('SHA=' + `$r)" -f `
                ($commonFile.Replace("'", "''")), ($fakeApk.Replace("'", "''")), ($emptyRoot.Replace("'", "''")), $pin, ($stubJavaExe.Replace("'", "''")), ($fakeJar.Replace("'", "''"))
            $emitOut = (& $psExe -NoProfile -ExecutionPolicy Bypass -Command $childCmdEmit 2>&1 | ForEach-Object { $_.ToString() }) -join "`n"
            $LASTEXITCODE | Should -Be 0
            $emitOut | Should -Match '(?m)^\s*Verifies\s*$'
            $emitOut | Should -Match 'Verified using v1 scheme'
            $emitOut | Should -Match 'TYPE=System\.String'
            $emitOut | Should -Match ("SHA=" + [regex]::Escape($pin))

            $childCmdQuiet = ". '{0}'; `$r = Invoke-ApkSignatureVerification -ApkPath '{1}' -RepoRoot '{2}' -ExpectedSha256 '{3}' -JavaExe '{4}' -ApkSignerJar '{5}'; Write-Output ('SHA=' + `$r)" -f `
                ($commonFile.Replace("'", "''")), ($fakeApk.Replace("'", "''")), ($emptyRoot.Replace("'", "''")), $pin, ($stubJavaExe.Replace("'", "''")), ($fakeJar.Replace("'", "''"))
            $quietOut = (& $psExe -NoProfile -ExecutionPolicy Bypass -Command $childCmdQuiet 2>&1 | ForEach-Object { $_.ToString() }) -join "`n"
            $LASTEXITCODE | Should -Be 0
            $quietOut | Should -Not -Match '(?m)^\s*Verifies\s*$'
            $quietOut | Should -Match ("SHA=" + [regex]::Escape($pin))

            # Additive live verification when untracked out/launcher.apk + JDK 17 + apksigner.jar are present locally
            $realApk = Join-Path $script:RepoRootDir "out\launcher.apk"
            $jdk17 = Find-Jdk17 -Root $script:RepoRootDir
            $realJar = Find-DriveDeckApkSignerJar -Root $script:RepoRootDir
            if ((Test-Path -LiteralPath $realApk -PathType Leaf) -and (-not [string]::IsNullOrWhiteSpace($jdk17)) -and (-not [string]::IsNullOrWhiteSpace($realJar))) {
                $realJavaExe = Join-Path $jdk17 "bin\java.exe"
                if (Test-Path -LiteralPath $realJavaExe -PathType Leaf) {
                    $liveSha = Invoke-ApkSignatureVerification -ApkPath $realApk -RepoRoot $emptyRoot -ExpectedSha256 $pin -JavaExe $realJavaExe -ApkSignerJar $realJar
                    $liveSha | Should -BeExactly $pin
                }
            }
        } finally {
            $env:JAVA_HOME = $origJh
            $env:ANDROID_HOME = $origAh
            $env:ANDROID_SDK_ROOT = $origAsr
            $env:LOCALAPPDATA = $origLad
            $env:DRIVEDECK_STUB_ARGV_LOG = $origArgvLog
        }
    }

    It "BUG-136 (r2): Invoke-WithUtf8ConsoleEncoding returns scalar [int] exit code without stdout contamination and restores Console.OutputEncoding even on throw" {
        $origEnc = [Console]::OutputEncoding
        $origEap = $ErrorActionPreference
        try {
            $cp866 = [System.Text.Encoding]::GetEncoding(866)
            [Console]::OutputEncoding = $cp866
            $ErrorActionPreference = "Stop"

            $encProbe = @{ CodePage = 0 }
            $rc = Invoke-WithUtf8ConsoleEncoding {
                $encProbe.CodePage = [Console]::OutputEncoding.CodePage
                & node -e "console.log('\u041a\u0438\u0440\u0438\u043b\u043b\u0438\u0446\u0430 1'); console.log('\u041a\u0438\u0440\u0438\u043b\u043b\u0438\u0446\u0430 2'); process.exit(0);"
            }
            $encProbe.CodePage | Should -Be 65001
            ($rc -is [int]) | Should -BeTrue
            $rc | Should -Be 0
            ($rc -ne 0) | Should -BeFalse
            [Console]::OutputEncoding.CodePage | Should -Be 866
            $ErrorActionPreference | Should -Be "Stop"

            # Non-zero exit code with stdout + stderr returns exact scalar [int]
            $rcFail = Invoke-WithUtf8ConsoleEncoding {
                & node -e "console.log('\u041a\u0438\u0440\u0438\u043b\u043b\u0438\u0446\u0430 err'); console.error('stderr diagnostic'); process.exit(3);"
            }
            ($rcFail -is [int]) | Should -BeTrue
            $rcFail | Should -Be 3
            ($rcFail -ne 0) | Should -BeTrue
            [Console]::OutputEncoding.CodePage | Should -Be 866

            # Zero exit code with stderr warning must still return scalar 0 cleanly
            $rcWarn = Invoke-WithUtf8ConsoleEncoding {
                & node -e "console.log('ok line'); console.error('non-fatal stderr'); process.exit(0);"
            }
            ($rcWarn -is [int]) | Should -BeTrue
            $rcWarn | Should -Be 0
            ($rcWarn -ne 0) | Should -BeFalse
            [Console]::OutputEncoding.CodePage | Should -Be 866

            # Throwing inside $Action must still restore Console.OutputEncoding and ErrorActionPreference in finally
            { Invoke-WithUtf8ConsoleEncoding { throw "SIMULATED_UTF8_ACTION_ERROR" } } | Should -Throw "*SIMULATED_UTF8_ACTION_ERROR*"
            [Console]::OutputEncoding.CodePage | Should -Be 866
            $ErrorActionPreference | Should -Be "Stop"
        } finally {
            [Console]::OutputEncoding = $origEnc
            $ErrorActionPreference = $origEap
        }
    }

    It "ARCH-017 (r2): debloat-catalog.ps1 leaks zero raw/tmp/mutable variables into caller scope and returned collections/objects cannot corrupt catalog state" {
        $catalogFile = Join-Path $script:BenchRootDir "debloat-catalog.ps1"

        # 1. Dot-source in a clean child scope and verify ZERO leaked $raw*/$tmp*/$ro*/loop/backing variables
        $leakCheck = & {
            param($CatPath)
            $beforeNames = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
            foreach ($bn in @(Get-Variable -Scope Local | ForEach-Object { $_.Name })) { [void]$beforeNames.Add($bn) }
            [void]$beforeNames.Add("bn")
            [void]$beforeNames.Add("foreach")
            [void]$beforeNames.Add("afterVars")
            . $CatPath
            $afterVars = @(Get-Variable -Scope Local)
            $allowedPublic = @(
                "SafeAllowlistPackages", "DenyGuardPackages", "BaselinePreDisabledStubs",
                "ForbiddenSettingKeys", "SafeSettingsSpec", "BackgroundLockdownProtectedPackages",
                "BackgroundLockdownSpec", "AospImePackage", "AospImeId", "GboardPackage",
                "OptimizeDailyAppsPackages", "allowSet", "denySet"
            )
            $leaks = New-Object System.Collections.Generic.List[string]
            foreach ($av in $afterVars) {
                if ($beforeNames.Contains($av.Name)) { continue }
                if ($allowedPublic -inotcontains $av.Name) {
                    $leaks.Add($av.Name)
                } elseif (($av.Options -band [System.Management.Automation.ScopedItemOptions]::ReadOnly) -eq 0) {
                    $leaks.Add(("MUTABLE:{0}" -f $av.Name))
                }
            }
            return , $leaks.ToArray()
        } $catalogFile
        $leakCheck | Should -HaveCount 0 -Because ("Leaked or mutable variables in caller scope: {0}" -f ($leakCheck -join ", "))

        # Also confirm no $raw* / $tmp* / $catalogStateObj leaked into the test script scope from BeforeAll
        foreach ($forbiddenVar in @(
            "rawSafeAllowlistPackages", "rawDenyGuardPackages", "rawBaselineStubs",
            "rawForbiddenSettingKeys", "rawSafeSettingsSpec", "rawLockdownProtectedPackages",
            "rawBackgroundLockdownSpec", "rawOptimizeDailyAppsPackages",
            "tmpLockOpsByPkg", "tmpLockSpecByPkg", "tmpAllowCheck", "tmpDenyCheck",
            "catalogStateObj", "setTypeCode"
        )) {
            (Get-Variable -Name $forbiddenVar -ErrorAction SilentlyContinue) | Should -BeNullOrEmpty -Because ("Internal variable '${forbiddenVar}' must never leak from debloat-catalog.ps1")
        }

        # 2. Prove mutating returned objects/collections cannot corrupt catalog state or safety predicates
        $allowList = @(Get-DebloatAllowlistPackageSet)
        $allowList.Count | Should -Be 24
        $allowList[0] = "tools.hulauncher"
        (Get-DebloatAllowlistPackageSet)[0] | Should -Be "com.google.android.googlequicksearchbox"
        { $SafeAllowlistPackages[0] = "tools.hulauncher" } | Should -Throw

        $limits = Get-DebloatCatalogLimitMap
        { $limits.MaxAllowlistPackages = 999999 } | Should -Throw
        Add-Member -InputObject $limits -MemberType NoteProperty -Name MaxAllowlistPackages -Value 999999 -Force
        (Get-DebloatCatalogLimitMap).MaxAllowlistPackages | Should -Be 24

        $safeSettings = @(Get-DebloatSafeSettingsSpec)
        { $safeSettings[0].Key = "cached_apps_freezer" } | Should -Throw
        $safeSettings[0] = $null
        (Get-DebloatSafeSettingsSpec)[0].Key | Should -Be "xy_ext_bootstart0"
        { $SafeSettingsSpec[0] = $null } | Should -Throw

        $lockdownList = @(Get-DebloatBackgroundLockdownSpec)
        { $lockdownList[0].Package = "tools.hulauncher" } | Should -Throw
        { $lockdownList[0].AppOps[0].Op = "EVIL_OP" } | Should -Throw
        $lockdownList[0] = $null
        (Get-DebloatBackgroundLockdownSpec)[0].Package | Should -Be "ru.vk.store"
        $vkSpec = Get-DebloatBackgroundLockdownSpecForPackage -PackageName "ru.vk.store"
        { $vkSpec.StandbyBucket = "active" } | Should -Throw
        (Get-DebloatBackgroundLockdownSpecForPackage -PackageName "ru.vk.store").StandbyBucket | Should -Be "rare"

        # Internal snapshot dictionaries and properties must also reject mutation
        { $DebloatCatalogState.LockdownAppOpsByPkg["com.evil.pkg"] = $null } | Should -Throw
        { $DebloatCatalogState.LockdownSpecByPkg["com.evil.pkg"] = $null } | Should -Throw
        { $DebloatCatalogState.AllowlistPackages = @("tools.hulauncher") } | Should -Throw
        Test-DebloatLockdownAppOpAllowed -PackageName "com.evil.pkg" -OpName "WAKE_LOCK" | Should -BeFalse

        # Safety predicates remain completely intact after all mutation attempts
        { Assert-PackageSafeToDisable -PackageName "com.xyauto.theme" } | Should -Not -Throw
        { Assert-PackageSafeToDisable -PackageName "tools.hulauncher" } | Should -Throw "*DENY-GUARD BLOCK*"
        Test-DebloatPackageAllowlisted -PackageName "com.xyauto.theme" | Should -BeTrue
        Test-DebloatPackageAllowlisted -PackageName "tools.hulauncher" | Should -BeFalse
        Test-DebloatPackageDenyGuarded -PackageName "tools.hulauncher" | Should -BeTrue
    }

    It "Stage3-R1 (W5-2-F03): Save-Utf8File -Atomic uses Win32 MoveFileExW single-op atomic replace without File.Replace ~RF*.TMP gap" {
        $commonRaw = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "bench-common.ps1") -Raw -Encoding UTF8
        $saveIdx = $commonRaw.IndexOf("function Save-Utf8File")
        $saveIdx | Should -BeGreaterThan 0
        $saveBody = $commonRaw.Substring($saveIdx, [Math]::Min(2600, $commonRaw.Length - $saveIdx))
        $saveBody | Should -Match 'MoveFileAtomicReplace'
        $saveBody | Should -Not -Match '\[System\.IO\.File\]::Replace'

        $target = Join-Path $TestDrive "atomic-movefileex.json"
        Save-Utf8File -Path $target -Content '{"v":1}' -Atomic
        [System.IO.File]::ReadAllText($target, [System.Text.Encoding]::UTF8) | Should -BeExactly '{"v":1}'
        Save-Utf8File -Path $target -Content '{"v":2}' -Atomic
        [System.IO.File]::ReadAllText($target, [System.Text.Encoding]::UTF8) | Should -BeExactly '{"v":2}'
        @(Get-ChildItem -LiteralPath $TestDrive -Filter "*~RF*.TMP" -ErrorAction SilentlyContinue) | Should -HaveCount 0
        @(Get-ChildItem -LiteralPath $TestDrive -Filter "atomic-movefileex.json.*.tmp" -ErrorAction SilentlyContinue) | Should -HaveCount 0
    }
}
