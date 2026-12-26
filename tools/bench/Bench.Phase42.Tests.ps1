<#
.SYNOPSIS
    Phase 4.2A (lane42g_tools_scripts_docs) offline Pester 6.2.0 TDD suite covering:
    UX-001, MATH-001, UX-002, UX-012, BUG-005, BUG-032, BUG-033, BUG-034, BUG-036,
    BUG-040, BUG-042, HW-003, HW-004, HW-005, HW-006, HW-008, PROTO-022, FEAT-003.
.EXAMPLE
    Import-Module Pester -MinimumVersion 5.0 -Force
    Invoke-Pester .\tools\bench\Bench.Phase42.Tests.ps1 -Output Detailed
#>

BeforeAll {
    Set-StrictMode -Version Latest
    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem

    $script:BenchRootDir = $PSScriptRoot
    $script:RepoRootDir = [System.IO.Path]::GetFullPath((Join-Path $script:BenchRootDir "..\.."))

    . (Join-Path $script:BenchRootDir "bench-common.ps1")
    . (Join-Path $script:BenchRootDir "01-backup.ps1")
    . (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1")
    . (Join-Path $script:BenchRootDir "03-debloat.ps1")
    . (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1")
    . (Join-Path $script:RepoRootDir "build.ps1")

    function Get-P42MockResult {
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

    function Get-P42ZipApk {
        param(
            [Parameter(Mandatory = $true)][string]$Path,
            [switch]$OmitManifest
        )
        if (Test-Path -LiteralPath $Path) {
            Remove-Item -LiteralPath $Path -Force
        }
        $fs = [System.IO.File]::Open($Path, [System.IO.FileMode]::Create)
        try {
            $zip = New-Object System.IO.Compression.ZipArchive($fs, [System.IO.Compression.ZipArchiveMode]::Create, $false)
            try {
                $entryName = if ($OmitManifest) { "classes.dex" } else { "AndroidManifest.xml" }
                $entry = $zip.CreateEntry($entryName)
                $sw = New-Object System.IO.StreamWriter($entry.Open(), (New-Object System.Text.UTF8Encoding($false)))
                try {
                    $sw.Write("<manifest package='tools.hulauncher'/>")
                } finally {
                    $sw.Dispose()
                }
            } finally {
                $zip.Dispose()
            }
        } finally {
            $fs.Dispose()
        }
    }

    function Get-P42ValidBackupDir {
        param(
            [Parameter(Mandatory = $true)][string]$BackupsRoot,
            [Parameter(Mandatory = $true)][string]$Serial,
            [string]$Stamp = "20261206-100000"
        )
        $bkDir = Join-Path $BackupsRoot $Stamp
        [System.IO.Directory]::CreateDirectory($bkDir) | Out-Null
        $apkFile = Join-Path $bkDir "prev-launcher.apk"
        Get-P42ZipApk -Path $apkFile
        $sha = (Get-FileHash -LiteralPath $apkFile -Algorithm SHA256).Hash.ToLowerInvariant()
        Save-Utf8File -Path (Join-Path $bkDir "home-resolver.txt") -Content "com.android.launcher/.MainActivity`n"
        foreach ($cf in @("default-input-method.txt", "packages-f-u.txt", "packages-enabled.txt", "packages-disabled.txt", "settings-system.txt", "settings-global.txt", "settings-secure.txt")) {
            Save-Utf8File -Path (Join-Path $bkDir $cf) -Content "ok`n"
        }
        $manifest = [PSCustomObject]@{
            schemaVersion            = 1
            timestamp                = $Stamp
            serial                   = $Serial
            prevLauncherInstalled    = $true
            prevLauncherPulled       = $true
            prevLauncherSha256       = $sha
            backupComplete           = $true
            snapshotWarnings         = @()
            criticalSnapshotFailures = @()
        } | ConvertTo-Json -Depth 5
        Save-Utf8File -Path (Join-Path $bkDir "backup-manifest.json") -Content ($manifest + "`n")
        return $bkDir
    }

    function Get-P42Harness {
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
        [System.IO.Directory]::CreateDirectory($benchDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($backupsDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($logsDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($outDir) | Out-Null

        $dstScript = Join-Path $benchDir $ScriptName
        Copy-Item -LiteralPath (Join-Path $script:BenchRootDir $ScriptName) -Destination $dstScript -Force
        $transcriptPath = Join-Path $HarnessRoot "transcript.jsonl"
        $warningsPath = Join-Path $HarnessRoot "warnings.txt"
        $realCommon = Join-Path $script:BenchRootDir "bench-common.ps1"

        $shim = @"
. '$($realCommon.Replace("'", "''"))'
`$script:HarnessTranscriptPath = '$($transcriptPath.Replace("'", "''"))'
`$script:HarnessWarningsPath = '$($warningsPath.Replace("'", "''"))'
`$script:HarnessBackupsRoot = '$($backupsDir.Replace("'", "''"))'
`$script:HarnessLogsRoot = '$($logsDir.Replace("'", "''"))'
`$script:HarnessOutDir = '$($outDir.Replace("'", "''"))'
`$script:HarnessSerial = '$($DeviceSerial.Replace("'", "''"))'
function Write-Host { param([Parameter(ValueFromRemainingArguments = `$true)][object[]]`$Ignored) `$null = `$Ignored }
function Write-Warning {
    param([Parameter(Mandatory = `$true)][string]`$Message)
    [System.IO.File]::AppendAllText(`$script:HarnessWarningsPath, (`$Message + "`n"), (New-Object System.Text.UTF8Encoding(`$false)))
}
function Start-Sleep { param([int]`$Seconds = 0, [int]`$Milliseconds = 0) `$null = `$Seconds, `$Milliseconds }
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
function Add-HarnessTranscript {
    param([string]`$Kind, [string]`$Command)
    `$rec = [PSCustomObject]@{ kind = `$Kind; cmd = `$Command } | ConvertTo-Json -Compress
    [System.IO.File]::AppendAllText(`$script:HarnessTranscriptPath, (`$rec + "`n"), (New-Object System.Text.UTF8Encoding(`$false)))
}
function Find-AdbExecutable { param([string]`$BenchDir = `$PSScriptRoot) `$null = `$BenchDir; return "mock-adb.exe" }
function Resolve-AdbDevice {
    param([string]`$AdbPath, [string]`$Serial = "")
    `$null = `$AdbPath
    if (-not [string]::IsNullOrWhiteSpace(`$Serial)) { return `$Serial.Trim() }
    return `$script:HarnessSerial
}
function Show-PieSpoofBanner {
    param([string]`$AdbPath, [string]`$Serial, [string]`$OutputFile = "", [switch]`$SkipTargetAssert)
    `$null = `$AdbPath, `$SkipTargetAssert
    Add-HarnessTranscript -Kind "banner" -Command `$Serial
    if (-not [string]::IsNullOrWhiteSpace(`$OutputFile)) { Save-Utf8File -Path `$OutputFile -Content "Serial: `$Serial`n" }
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
function Save-BinarySafeScreenshot {
    param([string]`$AdbPath, [string]`$Serial, [string]`$DestinationPath)
    `$null = `$AdbPath, `$Serial
    Add-HarnessTranscript -Kind "screenshot" -Command `$DestinationPath
    [System.IO.File]::WriteAllBytes(`$DestinationPath, [byte[]]@(0x89, 0x50, 0x4E, 0x47))
    return [PSCustomObject]@{ Success = `$true; Path = `$DestinationPath; SizeBytes = 4; Error = "" }
}
function Save-UiDumpNonFatal {
    param([string]`$AdbPath, [string]`$Serial, [string]`$XmlDestinationPath, [string]`$ActivityTopFallbackPath, [scriptblock]`$TransformXml = `$null, [scriptblock]`$TransformText = `$null)
    `$null = `$AdbPath, `$Serial
    `$xmlC = "<hierarchy serial='`$Serial'/>`n"
    if (`$null -ne `$TransformXml) { `$xmlC = [string](& `$TransformXml `$xmlC) }
    `$topC = "  ACTIVITY tools.hulauncher/.MainActivity`n    mResumed=true`n"
    if (`$null -ne `$TransformText) { `$topC = [string](& `$TransformText `$topC) }
    Save-Utf8File -Path `$XmlDestinationPath -Content `$xmlC
    Save-Utf8File -Path `$ActivityTopFallbackPath -Content `$topC
    return [PSCustomObject]@{ XmlCaptured = `$true; XmlPath = `$XmlDestinationPath; Warning = "" }
}
function Invoke-Adb {
    param([string]`$AdbPath, [string]`$Serial = "", [string[]]`$Arguments, [int]`$TimeoutSec = 120, [switch]`$AllowNonZero)
    `$null = `$AdbPath, `$Serial, `$TimeoutSec, `$AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command (`$Arguments -join " ")
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]`$AdbPath, [string]`$Serial, [string]`$Command, [int]`$TimeoutSec = 120, [switch]`$AllowNonZero)
    `$null = `$AdbPath, `$Serial, `$TimeoutSec, `$AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command `$Command
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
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
            WarningsPath   = $warningsPath
        }
    }

    function Read-P42Transcript {
        param([Parameter(Mandatory = $true)][string]$Path)
        if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return @() }
        return @(Get-Content -LiteralPath $Path -Encoding UTF8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object { $_ | ConvertFrom-Json })
    }
}

Describe "UX-001: README Wi-Fi ADB Quick-Start explicit -Serial" {
    It "documents USB-only auto-selection and passes -Serial on Wi-Fi 01..04 scripts in README.md and README.en.md" {
        $ru = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "README.md") -Raw -Encoding UTF8
        $en = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "README.en.md") -Raw -Encoding UTF8
        foreach ($doc in @(@{ Name = "README.md"; Text = $ru }, @{ Name = "README.en.md"; Text = $en })) {
            $doc.Text | Should -Match '01-backup\.ps1[^\r\n]*-Serial\s+\S+:5555' -Because "$($doc.Name) Wi-Fi backup example must pass -Serial <IP>:5555"
            $doc.Text | Should -Match '02-install-and-smoke\.ps1[^\r\n]*-Serial\s+\S+:5555' -Because "$($doc.Name) Wi-Fi install example must pass -Serial <IP>:5555"
            $doc.Text | Should -Match '03-debloat\.ps1[^\r\n]*-Serial\s+\S+:5555' -Because "$($doc.Name) Wi-Fi debloat example must pass -Serial <IP>:5555"
            $doc.Text | Should -Match '04-diag-and-hotfix\.ps1[^\r\n]*-Serial\s+\S+:5555' -Because "$($doc.Name) Wi-Fi diag example must pass -Serial <IP>:5555"
        }
        $common = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "bench-common.ps1") -Raw -Encoding UTF8
        $common | Should -Match 'Refusing to auto-select TCP' -Because "USB-only safety guard in bench-common.ps1 must stay intact"
    }
}

Describe "MATH-001: Consistent APK/map units, viewport DP, and RAM GiB arithmetic in docs" {
    It "removes MiB/MB mixed -25% APK delta and fixes 540.85dp / 61.60dp / 479.25dp and RAM GiB math" {
        $ru = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "README.md") -Raw -Encoding UTF8
        $en = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "README.en.md") -Raw -Encoding UTF8
        $bench = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "docs\BENCH_AND_DEBLOAT.md") -Raw -Encoding UTF8
        $guide = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "docs\USER_GUIDE.md") -Raw -Encoding UTF8

        $ru | Should -Not -Match '25%'
        $en | Should -Not -Match '25%'
        $bench | Should -Not -Match '25%\s*APK'
        $ru | Should -Match '17\.9%|17\.91%|18\.1%|18\.13%|18\.14%'
        $en | Should -Match '17\.9%|17\.91%|18\.1%|18\.13%|18\.14%'
        $bench | Should -Match '17\.9%|17\.91%|18\.1%|18\.13%|18\.14%'

        $bench | Should -Match '540\.85'
        $bench | Should -Match '61\.60|61\.6'
        $bench | Should -Match '479\.25'
        $bench | Should -Not -Match '480\.75'
        $guide | Should -Match '540\.85'
        $guide | Should -Not -Match '480\.75'

        $bench | Should -Match '2\.81'
        $bench | Should -Match '2\.85'
        $bench | Should -Not -Match '~2\.76\s*GiB'
    }
}

Describe "UX-002: OSRM attribution and UI label alignment in docs" {
    It "adds OSRM attribution to README.md/README.en.md and fixes USER_GUIDE labels, top route panel, and Ambient header chips" {
        $ru = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "README.md") -Raw -Encoding UTF8
        $en = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "README.en.md") -Raw -Encoding UTF8
        $guide = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "docs\USER_GUIDE.md") -Raw -Encoding UTF8

        $ru | Should -Match 'OSRM'
        $en | Should -Match 'OSRM'
        $ru | Should -Match 'project-osrm\.org'
        $en | Should -Match 'project-osrm\.org'

        # Cyrillic escapes to keep this .ps1 strictly ASCII-safe under PS 5.1 CP1251
        $oldSettingsLabel = "$([char]0x041D)$([char]0x0430)$([char]0x0441)$([char]0x0442)$([char]0x0440)$([char]0x043E)$([char]0x0439)$([char]0x043A)$([char]0x0438) $([char]0x0413)$([char]0x0423)"
        $newSettingsLabel = "$([char]0x041D)$([char]0x0430)$([char]0x0441)$([char]0x0442)$([char]0x0440)\.\s*/\s*$([char]0x0422)$([char]0x0435)$([char]0x043C)$([char]0x0430)"
        $oldBottomPanel = "$([char]0x043D)$([char]0x0438)$([char]0x0436)$([char]0x043D)$([char]0x0435)$([char]0x0439) $([char]0x043F)$([char]0x0430)$([char]0x043D)$([char]0x0435)$([char]0x043B)$([char]0x044C)$([char]0x044E)"
        $newTopPanel = "$([char]0x0432)$([char]0x0435)$([char]0x0440)$([char]0x0445)$([char]0x043D)$([char]0x0435)$([char]0x0439) $([char]0x043F)$([char]0x0430)$([char]0x043D)$([char]0x0435)$([char]0x043B)$([char]0x044C)$([char]0x044E)"

        $guide | Should -Not -Match $oldSettingsLabel
        $guide | Should -Match $newSettingsLabel
        $guide | Should -Not -Match $oldBottomPanel
        $guide | Should -Match $newTopPanel
        $dspLabel = "DSP\s+$([char]0x0417)$([char]0x0432)$([char]0x0443)$([char]0x043A)"
        $guide | Should -Match $dspLabel
        $guide | Should -Match 'OBD'
    }
}

Describe "UX-012: Doc mismatches and 7-scenario Troubleshooting FAQ" {
    It "adds Section 9 FAQ with all 7 scenarios, Teyes rail clock long-press, 14 QuickActions, drivedeck-os, and README FAQ anchor links" {
        $ru = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "README.md") -Raw -Encoding UTF8
        $en = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "README.en.md") -Raw -Encoding UTF8
        $guide = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "docs\USER_GUIDE.md") -Raw -Encoding UTF8
        $arch = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "docs\ARCHITECTURE.md") -Raw -Encoding UTF8
        $bench = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "docs\BENCH_AND_DEBLOAT.md") -Raw -Encoding UTF8

        $arch | Should -Match 'QuickActionKind.*14'
        $bench | Should -Match 'drivedeck-os'
        $bench | Should -Not -Match 'lacetti-drive-os'

        # Section 9 heading & 7 scenarios in USER_GUIDE.md
        $guide | Should -Match '(?m)^##\s+9\.'
        $guide | Should -Match 'ro\.config\.low_ram'
        $guide | Should -Match 'siberia_auto\.mbtiles'
        $guide | Should -Match 'bt_pair_ssp_auto'
        $guide | Should -Match 'SPP'
        $guide | Should -Match 'Drive-Lock'
        $guide | Should -Match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'
        $guide | Should -Match 'backup\.json'
        $guide | Should -Match 'https://'

        # Teyes rail-clock long-press Day/Night documented in Section 5
        $teyesClockPattern = "Teyes[^\r\n]*$([char]0x0447)$([char]0x0430)$([char]0x0441)"
        $guide | Should -Match $teyesClockPattern

        # Anchor links in README.md and README.en.md pointing to USER_GUIDE.md#...
        $ru | Should -Match 'docs/USER_GUIDE\.md#[a-z0-9_-]*9'
        $en | Should -Match 'docs/USER_GUIDE\.md#[a-z0-9_-]*9'
    }
}

Describe "BUG-005: Defer dir creation past HARD SAFETY BLOCK, clean partial prev-launcher.apk, omit invalid PrevApk" {
    It "creates zero backup/log directories when Show-PieSpoofBanner throws HARD SAFETY BLOCK" {
        $blockHandler = @'
function Show-PieSpoofBanner {
    param([string]$AdbPath, [string]$Serial, [string]$OutputFile = "", [switch]$SkipTargetAssert)
    $null = $AdbPath, $Serial, $OutputFile, $SkipTargetAssert
    throw "HARD SAFETY BLOCK: non-YT5760B device"
}
'@
        $h1 = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug005-bk") -ScriptName "01-backup.ps1" -DeviceSerial "WRONG_DEV" -HandlerCode $blockHandler
        { & $h1.ScriptPath -Serial "WRONG_DEV" } | Should -Throw "*HARD SAFETY BLOCK*"
        @(Get-ChildItem -LiteralPath $h1.BackupsDir -Directory) | Should -HaveCount 0

        $h4 = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug005-diag") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "WRONG_DEV" -HandlerCode $blockHandler
        { & $h4.ScriptPath -Serial "WRONG_DEV" } | Should -Throw "*HARD SAFETY BLOCK*"
        @(Get-ChildItem -LiteralPath $h4.LogsDir -Directory) | Should -HaveCount 0
    }

    It "deletes truncated partial prev-launcher.apk on non-zero adb pull and omits PrevApk in Find-LatestBackupInfo when incomplete" {
        $pullFailHandler = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments.Count -ge 3 -and $Arguments[0] -eq "pull") {
        [System.IO.File]::WriteAllBytes($Arguments[2], [byte[]]@(0x50, 0x4B, 0x03, 0x04))
        return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "adb: error: failed to copy"; Combined = "adb: error: failed to copy"; Lines = @() }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:/data/app/tools.hulauncher-1/base.apk`n"; StdErr = ""; Combined = "package:/data/app/tools.hulauncher-1/base.apk`n"; Lines = @("package:/data/app/tools.hulauncher-1/base.apk") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug005-partial") -ScriptName "01-backup.ps1" -DeviceSerial "YT_P42" -HandlerCode $pullFailHandler
        & $h.ScriptPath -Serial "YT_P42"
        $LASTEXITCODE | Should -Be 1
        $bkDir = @(Get-ChildItem -LiteralPath $h.BackupsDir -Directory)[0].FullName
        Test-Path -LiteralPath (Join-Path $bkDir "prev-launcher.apk") | Should -BeFalse

        # Manually plant a hash-mismatched prev-launcher.apk: Find-LatestBackupInfo must omit PrevApk
        $badRoot = Join-Path $TestDrive "bug005-badhash"
        $badDir = Get-P42ValidBackupDir -BackupsRoot $badRoot -Serial "YT_HASH"
        [System.IO.File]::WriteAllBytes((Join-Path $badDir "prev-launcher.apk"), [byte[]]@(0x50, 0x4B, 0x99, 0x99))
        $info = Find-LatestBackupInfo -BackupsRoot $badRoot -DeviceSerial "YT_HASH"
        $info.BackupComplete | Should -BeFalse
        $info.PrevApk | Should -Be ""
    }
}

Describe "BUG-032: Invoke-ColdStartBenchRun strict verification, -ActiveHome, no RetryStopDelayMs, exclude non-cold stats" {
    It "removes dead RetryStopDelayMs param and requires ExitCode=0, Status:ok, no error, and COLD or verified pre-stop dead" {
        $cmdInfo = Get-Command Invoke-ColdStartBenchRun
        $cmdInfo.Parameters.ContainsKey("RetryStopDelayMs") | Should -BeFalse

        Mock Test-DeviceProcessAlive { return [PSCustomObject]@{ Alive = $false; Pids = @(); Via = "pidof" } }

        # Timeout (Status: timeout) must NOT be ColdVerified
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "am start*") {
                return (Get-P42MockResult -ExitCode 0 -StdOut "Status: timeout`nLaunchState: COLD`nTotalTime: 9000`nWaitTime: 9000`n")
            }
            return (Get-P42MockResult -ExitCode 0 -StdOut "")
        }
        $rTimeout = Invoke-ColdStartBenchRun -AdbPath "adb.exe" -Serial "YT_C1" -FirstStopDelayMs 0
        $rTimeout.ColdVerified | Should -BeFalse

        # Non-zero exit code must NOT be ColdVerified
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "am start*") {
                return (Get-P42MockResult -ExitCode 1 -StdOut "Status: ok`nLaunchState: COLD`nTotalTime: 500`n" -StdErr "err")
            }
            return (Get-P42MockResult -ExitCode 0 -StdOut "")
        }
        $rFail = Invoke-ColdStartBenchRun -AdbPath "adb.exe" -Serial "YT_C1" -FirstStopDelayMs 0
        $rFail.ColdVerified | Should -BeFalse

        # -ActiveHome with missing LaunchState must NOT assume ColdVerified=$true
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "am start*") {
                return (Get-P42MockResult -ExitCode 0 -StdOut "Status: ok`nTotalTime: 420`nWaitTime: 430`n")
            }
            return (Get-P42MockResult -ExitCode 0 -StdOut "")
        }
        $rActiveNoState = Invoke-ColdStartBenchRun -AdbPath "adb.exe" -Serial "YT_C1" -FirstStopDelayMs 0 -ActiveHome
        $rActiveNoState.ColdVerified | Should -BeFalse
    }

    It "excludes non-cold WARM runs from cold-start summary stats in 04-diag-and-hotfix.ps1" {
        # Non-cold WARM run excluded from cold-start summary stats in 04-diag-and-hotfix.ps1
        $benchHandler = @'
$script:BenchRunIdx = 0
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -like "am start -W -S*") {
        $script:BenchRunIdx++
        if ($script:BenchRunIdx -eq 2) {
            $o = "Status: ok`nLaunchState: WARM`nTotalTime: 100`nWaitTime: 100`n"
        } else {
            $o = "Status: ok`nLaunchState: COLD`nTotalTime: 600`nWaitTime: 620`n"
        }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    if ($Command -like "pidof *") {
        return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug032-stats") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_C2" -HandlerCode $benchHandler
        & $h.ScriptPath -Serial "YT_C2" -ColdStartBench -LogSeconds 1
        $LASTEXITCODE | Should -Be 0
        $logDir = @(Get-ChildItem -LiteralPath $h.LogsDir -Directory)[0].FullName
        $benchTxt = Get-Content -LiteralPath (Join-Path $logDir "cold-start-bench.txt") -Raw -Encoding UTF8
        $benchTxt | Should -Match 'TotalTime stats \(n=2\): min=600 ms, avg=600\.0 ms, max=600 ms'
    }
}

Describe "BUG-033: Exit-0 Android 9 Pie ADB errors fail closed in pm grant and cmd package compile; Get-Item null check" {
    It "detects exit-0 SecurityException / Can't find service / Permission Denial / Failed / StdErr in 02 and 03 scripts" {
        $instSrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1") -Raw -Encoding UTF8
        # Guarded Get-Item before .Length (no raw `(Get-Item ... -ErrorAction SilentlyContinue).Length`)
        $instSrc | Should -Not -Match '\(Get-Item\s+-LiteralPath\s+\$manifestPath\s+-ErrorAction\s+SilentlyContinue\)\.Length'

        # 02-install-and-smoke.ps1 pm grant warns on exit-0 SecurityException
        $permHandler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments[0] -eq "install") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -like "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    if ($Command -like "pm grant *") {
        $e = "Operation not allowed: java.lang.SecurityException: grantRuntimePermission"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $e; StdErr = ""; Combined = $e; Lines = @($e) }
    }
    if ($Command -like "am start -W -S*") {
        $o = "Status: ok`nLaunchState: COLD`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @("Status: ok", "LaunchState: COLD") }
    }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "1234`n"; StdErr = ""; Combined = "1234`n"; Lines = @("1234") } }
    if ($Command -eq "dumpsys activity top") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=1234`n    mResumed=true`n"; StdErr = ""; Combined = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=1234`n    mResumed=true`n"; Lines = @("  ACTIVITY tools.hulauncher/.MainActivity abc pid=1234", "    mResumed=true") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h2 = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug033-inst") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_P33" -HandlerCode $permHandler
        $apk = Join-Path $h2.OutDir "launcher.apk"
        Get-P42ZipApk -Path $apk
        $sha = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
        Save-Utf8File -Path (Join-Path $h2.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f $sha)
        [void](Get-P42ValidBackupDir -BackupsRoot $h2.BackupsDir -Serial "YT_P33")
        & $h2.ScriptPath -Serial "YT_P33" -Force
        $warns2 = if (Test-Path -LiteralPath $h2.WarningsPath) { Get-Content -LiteralPath $h2.WarningsPath -Raw -Encoding UTF8 } else { "" }
        $warns2 | Should -Match '\[PERM WARN\].*ACCESS_FINE_LOCATION'

        # 03-debloat.ps1 cmd package compile exit-0 "Can't find service: package" must fail (exit 1)
        $compHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm list packages -e --user 0") {
        $o = "package:tools.hulauncher`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @("package:tools.hulauncher") }
    }
    if ($Command -eq "pm list packages -d --user 0") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
    }
    if ($Command -like "cmd package compile *") {
        $e = "Can't find service: package"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $e; StdErr = ""; Combined = $e; Lines = @($e) }
    }
    if ($Command -like "settings get *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $h3 = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug033-deb") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_D33" -HandlerCode $compHandler
        [void](Get-P42ValidBackupDir -BackupsRoot $h3.BackupsDir -Serial "YT_D33")
        & $h3.ScriptPath -Serial "YT_D33" -Mode ApplySafe -OptimizeDailyApps
        $LASTEXITCODE | Should -Be 1
    }
}

Describe "BUG-034: 03-debloat Rollback preserves AOSP IME on pm enable fail and restores enabled_input_methods when default unchanged" {
    It "does not overwrite enabled_input_methods or default_input_method when Gboard pm enable fails" {
        $failEnableHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -like "pm enable --user 0 'com.google.android.inputmethod.latin'*") {
        return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "Error: unknown package"; Combined = "Error: unknown package"; Lines = @() }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug034-fail") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_IME1" -HandlerCode $failEnableHandler
        $mPath = Join-Path $h.BackupsDir "debloat-rollback-20261206-110000.json"
        $mObj = @{
            schemaVersion        = 2
            serial               = "YT_IME1"
            status               = "completed"
            applySwitchToAospIme = $true
            imeChange            = @{
                targetIme                   = "com.android.inputmethod.latin/.LatinIME"
                aospAvailable               = $true
                originalDefaultIme          = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
                originalDefaultImeWasUnset  = $false
                originalEnabledImes         = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
                originalEnabledImesWasUnset = $false
                gboardPackage               = "com.google.android.inputmethod.latin"
                gboardPreState              = "enabled"
                imeSwitched                 = $true
                gboardDisabledByScript      = $true
            }
        } | ConvertTo-Json -Depth 6
        Save-Utf8File -Path $mPath -Content $mObj
        & $h.ScriptPath -Serial "YT_IME1" -Mode Rollback -RollbackFile $mPath
        $LASTEXITCODE | Should -Be 1
        $cmds = @(Read-P42Transcript -Path $h.TranscriptPath | ForEach-Object { $_.cmd })
        @($cmds | Where-Object { $_ -like "*enabled_input_methods*" }) | Should -HaveCount 0
        @($cmds | Where-Object { $_ -like "*default_input_method*" -or $_ -like "ime set *" }) | Should -HaveCount 0
    }

    It "restores originalEnabledImes when gboardDisabledByScript=true succeeds even though default IME was already AOSP LatinIME" {
        $okEnableHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -like "pm enable --user 0 'com.google.android.inputmethod.latin'*") {
        $o = "Package com.google.android.inputmethod.latin new state: enabled`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.Trim()) }
    }
    if ($Command -eq "ime list -a -s") {
        $o = "com.android.inputmethod.latin/.LatinIME`ncom.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug034-same") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_IME2" -HandlerCode $okEnableHandler
        $mPath = Join-Path $h.BackupsDir "debloat-rollback-20261206-110001.json"
        $origEn = "com.android.inputmethod.latin/.LatinIME:com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
        $mObj = @{
            schemaVersion        = 2
            serial               = "YT_IME2"
            status               = "completed"
            applySwitchToAospIme = $true
            imeChange            = @{
                targetIme                   = "com.android.inputmethod.latin/.LatinIME"
                aospAvailable               = $true
                originalDefaultIme          = "com.android.inputmethod.latin/.LatinIME"
                originalDefaultImeWasUnset  = $false
                originalEnabledImes         = $origEn
                originalEnabledImesWasUnset = $false
                gboardPackage               = "com.google.android.inputmethod.latin"
                gboardPreState              = "enabled"
                imeSwitched                 = $false
                gboardDisabledByScript      = $true
            }
        } | ConvertTo-Json -Depth 6
        Save-Utf8File -Path $mPath -Content $mObj
        & $h.ScriptPath -Serial "YT_IME2" -Mode Rollback -RollbackFile $mPath
        $LASTEXITCODE | Should -Be 0
        $cmds = @(Read-P42Transcript -Path $h.TranscriptPath | ForEach-Object { $_.cmd })
        @($cmds | Where-Object { $_ -like "settings put secure 'enabled_input_methods' *" }) | Should -HaveCount 1
    }
}

Describe "HW-003: IMMS settle polling via ime list -a -s after pm enable in IME rollback" {
    It "polls ime list -a -s before calling ime set when Gboard re-enable succeeds" {
        $pollHandler = @'
$script:ImePollCount = 0
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -like "pm enable --user 0 'com.google.android.inputmethod.latin'*") {
        $o = "Package com.google.android.inputmethod.latin new state: enabled`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.Trim()) }
    }
    if ($Command -eq "ime list -a -s") {
        $script:ImePollCount++
        if ($script:ImePollCount -lt 2) {
            $o = "com.android.inputmethod.latin/.LatinIME`n"
        } else {
            $o = "com.android.inputmethod.latin/.LatinIME`ncom.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME`n"
        }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "hw003-poll") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_HW3" -HandlerCode $pollHandler
        $mPath = Join-Path $h.BackupsDir "debloat-rollback-20261206-110002.json"
        $mObj = @{
            schemaVersion        = 2
            serial               = "YT_HW3"
            status               = "completed"
            applySwitchToAospIme = $true
            imeChange            = @{
                targetIme                   = "com.android.inputmethod.latin/.LatinIME"
                aospAvailable               = $true
                originalDefaultIme          = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
                originalDefaultImeWasUnset  = $false
                originalEnabledImes         = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
                originalEnabledImesWasUnset = $false
                gboardPackage               = "com.google.android.inputmethod.latin"
                gboardPreState              = "enabled"
                imeSwitched                 = $true
                gboardDisabledByScript      = $true
            }
        } | ConvertTo-Json -Depth 6
        Save-Utf8File -Path $mPath -Content $mObj
        & $h.ScriptPath -Serial "YT_HW3" -Mode Rollback -RollbackFile $mPath
        $LASTEXITCODE | Should -Be 0
        $cmds = @(Read-P42Transcript -Path $h.TranscriptPath | ForEach-Object { $_.cmd })
        $idxEnable = [Array]::IndexOf($cmds, "pm enable --user 0 'com.google.android.inputmethod.latin'")
        $idxPoll = [Array]::IndexOf($cmds, "ime list -a -s")
        $idxSet = -1
        for ($k = 0; $k -lt $cmds.Count; $k++) { if ($cmds[$k] -like "ime set *") { $idxSet = $k; break } }
        $idxPoll | Should -BeGreaterThan $idxEnable
        $idxSet | Should -BeGreaterThan $idxPoll
    }
}

Describe "BUG-036: 04-diag-and-hotfix writes STDERR diagnostic to logcat-filtered.txt and warns on logcat -d failure" {
    It "writes STDERR banner to logcat-filtered.txt and calls Write-Warning when adb logcat -d exits non-zero" {
        $logFailHandler = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments.Count -ge 2 -and $Arguments[0] -eq "logcat" -and $Arguments[1] -eq "-d") {
        return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "read: unexpected EOF!"; Combined = "read: unexpected EOF!"; Lines = @() }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "bug036") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_LOGF" -HandlerCode $logFailHandler
        & $h.ScriptPath -Serial "YT_LOGF" -LogSeconds 1
        $LASTEXITCODE | Should -Be 0
        $logDir = @(Get-ChildItem -LiteralPath $h.LogsDir -Directory)[0].FullName
        $filteredTxt = Get-Content -LiteralPath (Join-Path $logDir "logcat-filtered.txt") -Raw -Encoding UTF8
        $filteredTxt | Should -Match 'STDERR \(exit 1\)'
        $filteredTxt | Should -Match 'unexpected EOF'
        $warns = if (Test-Path -LiteralPath $h.WarningsPath) { Get-Content -LiteralPath $h.WarningsPath -Raw -Encoding UTF8 } else { "" }
        $warns | Should -Match 'logcat'
    }
}

Describe "BUG-040: Find-LauncherCrashEntry parses brief-format PIDs in FATAL EXCEPTION lookahead" {
    It "does not attribute a foreign-PID brief-format FATAL EXCEPTION to tools.hulauncher" {
        $lines = @(
            "E/AndroidRuntime( 2000): FATAL EXCEPTION: main",
            "I/ActivityManager(  800): Process: tools.hulauncher, PID: 1000",
            "E/AndroidRuntime( 2000): Process: com.thirdparty.app, PID: 2000",
            "E/AndroidRuntime( 2000): java.lang.NullPointerException: boom"
        )
        $hits = @(Find-LauncherCrashEntry -LogLines $lines -LauncherPids @("1000"))
        $hits | Should -HaveCount 0

        # Still catches genuine brief-format tools.hulauncher crash
        $realLines = @(
            "E/AndroidRuntime( 1000): FATAL EXCEPTION: main",
            "E/AndroidRuntime( 1000): Process: tools.hulauncher, PID: 1000",
            "E/AndroidRuntime( 1000): java.lang.IllegalStateException: crash"
        )
        $realHits = @(Find-LauncherCrashEntry -LogLines $realLines -LauncherPids @("1000"))
        $realHits.Count | Should -BeGreaterThan 0
    }
}

Describe "BUG-042: Animation scale numeric validation [0,10], Find-PriorPackageRollbackManifest safety & -cne, _100 regex" {
    It "validates animation scales numerically in [0,10], accepts 0 on xy_ext_bootstart0, enforces safe path & -cne, and matches _100" {
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value ".5" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value "0.250" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "transition_animation_scale" -Value "10" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "transition_animation_scale" -Value "10.0" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value "10.99" | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value "10.01" | Should -BeFalse
        Test-SafeRollbackSettingValue -Namespace "global" -Key "xy_ext_bootstart0" -Value "0" | Should -BeTrue

        # Case-sensitive -cne serial match in Find-PriorPackageRollbackManifest
        $dir = Join-Path $TestDrive "bug042-rb"
        [System.IO.Directory]::CreateDirectory($dir) | Out-Null
        $fUpper = Join-Path $dir "debloat-rollback-20261206-120000_100.json"
        Save-Utf8File -Path $fUpper -Content '{"serial":"UNIT_ABC","status":"completed","packagesDisabledByScript":["com.xyauto.theme"]}'
        @(Find-PriorPackageRollbackManifest -ManifestFiles @($fUpper) -DeviceSerial "unit_abc") | Should -HaveCount 0
        @(Find-PriorPackageRollbackManifest -ManifestFiles @($fUpper) -DeviceSerial "UNIT_ABC") | Should -HaveCount 1

        # Junctioned manifest skipped via Assert-SafeLocalFilePath
        $realTarget = Join-Path $TestDrive "bug042-real"
        [System.IO.Directory]::CreateDirectory($realTarget) | Out-Null
        $realFile = Join-Path $realTarget "debloat-rollback-20261206-120001.json"
        Save-Utf8File -Path $realFile -Content '{"serial":"UNIT_ABC","status":"completed","packagesDisabledByScript":["com.xyauto.theme"]}'
        $juncDir = Join-Path $TestDrive "bug042-junc"
        $null = New-Item -ItemType Junction -Path $juncDir -Target $realTarget
        try {
            $viaJunc = Join-Path $juncDir "debloat-rollback-20261206-120001.json"
            @(Find-PriorPackageRollbackManifest -ManifestFiles @($viaJunc) -DeviceSerial "UNIT_ABC") | Should -HaveCount 0
        } finally {
            if (Test-Path -LiteralPath $juncDir) { [System.IO.Directory]::Delete($juncDir, $false) }
        }

        # Multi-digit _100 collision suffix regex in 03-debloat.ps1
        $debSrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "03-debloat.ps1") -Raw -Encoding UTF8
        $debSrc | Should -Not -Match '\(\?:_\\d\{2\}\)\?'
        $debSrc | Should -Match '\(\?:_\\d\{2,\}\)\?'
    }
}

Describe "HW-004: 02-install-and-smoke APK signature cert pin and fail-closed missing apk-sha256.txt" {
    It "fails closed when apk-sha256.txt is missing for both default and custom -ApkPath without -Force" {
        $hDef = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "hw004-def") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_H4D"
        Get-P42ZipApk -Path (Join-Path $hDef.OutDir "launcher.apk")
        [void](Get-P42ValidBackupDir -BackupsRoot $hDef.BackupsDir -Serial "YT_H4D")
        { & $hDef.ScriptPath -Serial "YT_H4D" } | Should -Throw "*apk-sha256.txt*"

        $customDir = Join-Path $TestDrive "hw004-custom"
        [System.IO.Directory]::CreateDirectory($customDir) | Out-Null
        $customApk = Join-Path $customDir "custom.apk"
        Get-P42ZipApk -Path $customApk
        { & $hDef.ScriptPath -Serial "YT_H4D" -ApkPath $customApk } | Should -Throw "*apk-sha256.txt*"
    }

    It "enforces apksigner certificate pin (single signer, v1+v2=true) in 02-install-and-smoke.ps1 and build.ps1 via shared lib\ApkSignerVerify.ps1" {
        $instSrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1") -Raw -Encoding UTF8
        $instSrc | Should -Match 'Invoke-ApkSignatureVerification|Invoke-DriveDeckApkSignatureVerification'
        $apkVerifySrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "lib\ApkSignerVerify.ps1") -Raw -Encoding UTF8
        $apkVerifySrc | Should -Match 'apksigner'
        $apkVerifySrc | Should -Match 'cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da'

        (Get-Command Assert-InstallApkSignerCertPin -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        $pin = "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"
        $goodOut = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            "Signer #1 certificate DN: CN=DriveDeck",
            "Signer #1 certificate SHA-256 digest: $pin"
        ) -join "`n"
        (Assert-InstallApkSignerCertPin -VerifyOutput $goodOut -ExpectedSha256 $pin) | Should -Be $pin

        $bad2Signer = $goodOut.Replace("Number of signers: 1", "Number of signers: 2")
        { Assert-InstallApkSignerCertPin -VerifyOutput $bad2Signer -ExpectedSha256 $pin } | Should -Throw "*Number of signers*"
        { Assert-ApkSignerCertPin -VerifyOutput $bad2Signer -ExpectedSha256 $pin } | Should -Throw "*Number of signers*"

        $badV1 = $goodOut.Replace("v1 scheme (JAR signing): true", "v1 scheme (JAR signing): false")
        { Assert-InstallApkSignerCertPin -VerifyOutput $badV1 -ExpectedSha256 $pin } | Should -Throw
        { Assert-ApkSignerCertPin -VerifyOutput $badV1 -ExpectedSha256 $pin } | Should -Throw

        $badPin = $goodOut.Replace($pin, ("a" * 64))
        { Assert-InstallApkSignerCertPin -VerifyOutput $badPin -ExpectedSha256 $pin } | Should -Throw "*mismatch*"
    }
}

Describe "HW-005: Complete ZIP AndroidManifest.xml check, critical snapshot fail-closed, and 03-debloat ApplySafe backup gate" {
    It "rejects 2-byte PK stub and ZIP without AndroidManifest.xml, accepts real APK ZIP, and exits 1 on critical snapshot failure" {
        $pk2Handler = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments.Count -ge 3 -and $Arguments[0] -eq "pull") {
        [System.IO.File]::WriteAllBytes($Arguments[2], [byte[]]@(0x50, 0x4B))
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:/data/app/tools.hulauncher-1/base.apk`n"; StdErr = ""; Combined = "package:/data/app/tools.hulauncher-1/base.apk`n"; Lines = @("package:/data/app/tools.hulauncher-1/base.apk") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $hPk = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "hw005-pk2") -ScriptName "01-backup.ps1" -DeviceSerial "YT_H5A" -HandlerCode $pk2Handler
        & $hPk.ScriptPath -Serial "YT_H5A"
        $LASTEXITCODE | Should -Be 1

        $noManApk = Join-Path $TestDrive "no-manifest.apk"
        Get-P42ZipApk -Path $noManApk -OmitManifest
        $okApk = Join-Path $TestDrive "with-manifest.apk"
        Get-P42ZipApk -Path $okApk
        (Get-Command Test-ValidApkZipArchive -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Test-ValidApkZipArchive -Path $noManApk) | Should -BeFalse
        (Test-ValidApkZipArchive -Path $okApk) | Should -BeTrue

        # All snapshots failing MUST exit 1 and mark backup incomplete in Find-LatestBackupInfo
        $snapFailHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
    }
    return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "device disconnected"; Combined = "device disconnected"; Lines = @() }
}
'@
        $hSnap = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "hw005-snap") -ScriptName "01-backup.ps1" -DeviceSerial "YT_H5B" -HandlerCode $snapFailHandler
        & $hSnap.ScriptPath -Serial "YT_H5B"
        $LASTEXITCODE | Should -Be 1
        $bkInfo = Find-LatestBackupInfo -BackupsRoot $hSnap.BackupsDir -DeviceSerial "YT_H5B"
        $bkInfo.BackupComplete | Should -BeFalse
    }

    It "requires serial-matched 01-backup.ps1 backup for 03-debloat -Mode ApplySafe unless -Force, while Preview/Rollback remain open" {
        $debHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
    if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "hw005-gate") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_H5C" -HandlerCode $debHandler
        # Preview works without backup
        & $h.ScriptPath -Serial "YT_H5C" -Mode Preview
        $LASTEXITCODE | Should -Be 0

        # ApplySafe without backup throws
        { & $h.ScriptPath -Serial "YT_H5C" -Mode ApplySafe } | Should -Throw "*backup*"

        # ApplySafe with -Force succeeds
        & $h.ScriptPath -Serial "YT_H5C" -Mode ApplySafe -Force
        $LASTEXITCODE | Should -Be 0
    }
}

Describe "HW-006: SafeSettingsSpec removes verifier_verify_adb_installs, guards CURNAVIAPP, widens rollback validator & multi-run manifest check" {
    It "accepts valid float scales and OEM values, detects settings/lockdown/IME prior manifests, removes verifier_verify_adb_installs, and guards CURNAVIAPP" {
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value ".5" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "window_animation_scale" -Value "1.000" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "global" -Key "transition_animation_scale" -Value "0.500" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "system" -Key "CURNAVIAPP" -Value "com.my-oem.navi" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "system" -Key "bt_pair_ssp_auto" -Value "2" | Should -BeTrue
        Test-SafeRollbackSettingValue -Namespace "system" -Key "bt_pair_ssp_auto" -Value "" | Should -BeTrue
        # Still rejects injection
        Test-SafeRollbackSettingValue -Namespace "system" -Key "CURNAVIAPP" -Value "com.bad;rm -rf /" | Should -BeFalse

        # SafeSettingsSpec must NOT contain permanent verifier_verify_adb_installs
        $keys = @($SafeSettingsSpec | ForEach-Object { $_.Key })
        $keys | Should -Not -Contain "verifier_verify_adb_installs"

        # Multi-run rollback manifest detection catches settings / lockdown / IME manifests
        $dir = Join-Path $TestDrive "hw006-multi"
        [System.IO.Directory]::CreateDirectory($dir) | Out-Null
        $fSet = Join-Path $dir "debloat-rollback-20261206-090001.json"
        $fLock = Join-Path $dir "debloat-rollback-20261206-090002.json"
        $fIme = Join-Path $dir "debloat-rollback-20261206-090003.json"
        Save-Utf8File -Path $fSet -Content '{"serial":"YT_M","status":"completed","packagesDisabledByScript":[],"settingsChanges":[{"namespace":"system","key":"bt_pair_ssp_auto","applied":true}]}'
        Save-Utf8File -Path $fLock -Content '{"serial":"YT_M","status":"completed","packagesDisabledByScript":[],"backgroundLockdownChanges":[{"package":"ru.vk.store","standbyBucketApplied":true,"appOps":[]}]}'
        Save-Utf8File -Path $fIme -Content '{"serial":"YT_M","status":"completed","packagesDisabledByScript":[],"imeChange":{"imeSwitched":true,"gboardDisabledByScript":false}}'
        $found = @(Find-PriorPackageRollbackManifest -ManifestFiles @($fSet, $fLock, $fIme) -DeviceSerial "YT_M")
        $found | Should -HaveCount 3

        # CURNAVIAPP skipped when ru.yandex.yandexmaps is NOT installed/enabled
        $naviHandler = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "pm list packages -e --user 0") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:tools.hulauncher`n"; StdErr = ""; Combined = "package:tools.hulauncher`n"; Lines = @("package:tools.hulauncher") }
    }
    if ($Command -eq "pm list packages -d --user 0") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
    }
    if ($Command -like "settings get *") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "1`n"; StdErr = ""; Combined = "1`n"; Lines = @("1") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "hw006-navi") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_NV" -HandlerCode $naviHandler
        [void](Get-P42ValidBackupDir -BackupsRoot $h.BackupsDir -Serial "YT_NV")
        & $h.ScriptPath -Serial "YT_NV" -Mode ApplySafe -ApplySafeSettings
        $LASTEXITCODE | Should -Be 0
        $cmds = @(Read-P42Transcript -Path $h.TranscriptPath | ForEach-Object { $_.cmd })
        @($cmds | Where-Object { $_ -like "settings put system 'CURNAVIAPP'*" }) | Should -HaveCount 0
    }
}

Describe "HW-008: Enable-LauncherNotificationListener verifies active binding via dumpsys notification on fallback" {
    It "reports ActiveBound=false and low_ram warning when settings put succeeds but dumpsys notification shows unbound" {
        $script:MockNL = "com.other/.Listener"
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "cmd notification allow_listener *") {
                return (Get-P42MockResult -ExitCode 1 -StdErr "low_ram restricted")
            }
            if ($Command -like "settings put secure 'enabled_notification_listeners' *") {
                $script:MockNL = "com.other/.Listener:tools.hulauncher/tools.hulauncher.service.MediaNotificationListener"
                return (Get-P42MockResult -ExitCode 0 -StdOut "")
            }
            if ($Command -eq "dumpsys notification") {
                $o = "  Notification listeners (0 live):`n    enabled=tools.hulauncher/tools.hulauncher.service.MediaNotificationListener`n"
                return (Get-P42MockResult -ExitCode 0 -StdOut $o)
            }
            if ($Command -eq "getprop ro.config.low_ram") {
                return (Get-P42MockResult -ExitCode 0 -StdOut "true`n")
            }
            return (Get-P42MockResult -ExitCode 0 -StdOut "")
        }
        Mock Get-AndroidSettingValue { return $script:MockNL }
        $warns = $null
        $resUnbound = Enable-LauncherNotificationListener -AdbPath "adb.exe" -Serial "YT_LOWRAM" -WarningVariable warns -WarningAction SilentlyContinue
        $resUnbound.UsedFallback | Should -BeTrue
        $resUnbound.PSObject.Properties['ActiveBound'] | Should -Not -BeNullOrEmpty
        $resUnbound.ActiveBound | Should -BeFalse
        $resUnbound.Verified | Should -BeFalse
        (($warns | ForEach-Object { $_.ToString() }) -join "`n") | Should -Match 'low_ram'

        # Now return actively bound ManagedServiceInfo in dumpsys notification
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "cmd notification allow_listener *") {
                return (Get-P42MockResult -ExitCode 1 -StdErr "Unknown command")
            }
            if ($Command -eq "dumpsys notification") {
                $o = "  Notification listeners (1 enabled):`n    Live listeners (1):`n      ManagedServiceInfo[component=ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener},userid=0,isSystem=false,targetSdkVersion=34,connection=<connection>,service=android.service.notification.INotificationListener`$Stub`$Proxy@1234]`n"
                return (Get-P42MockResult -ExitCode 0 -StdOut $o)
            }
            return (Get-P42MockResult -ExitCode 0 -StdOut "")
        }
        $resBound = Enable-LauncherNotificationListener -AdbPath "adb.exe" -Serial "YT_BOUND" -WarningAction SilentlyContinue
        $resBound.ActiveBound | Should -BeTrue
        $resBound.Verified | Should -BeTrue
    }
}

Describe "PROTO-022: 02-install-and-smoke reads BOM-less UTF-8 apk-sha256.txt and home-resolver.txt with -Encoding UTF8" {
    It "matches Cyrillic APK filename in BOM-less UTF-8 apk-sha256.txt without CP1251 mojibake" {
        $instSrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1") -Raw -Encoding UTF8
        $instSrc | Should -Match 'Get-Content\s+-LiteralPath\s+\$siblingShaFile[^\r\n]*-Encoding\s+UTF8'
        $instSrc | Should -Match 'Get-Content\s+-LiteralPath\s+\$homeFile[^\r\n]*-Encoding\s+UTF8'

        $cyrName = "$([char]0x0418)$([char]0x0432)$([char]0x0430)$([char]0x043D).apk"
        $dir = Join-Path $TestDrive "proto022"
        [System.IO.Directory]::CreateDirectory($dir) | Out-Null
        $apkPath = Join-Path $dir $cyrName
        Get-P42ZipApk -Path $apkPath
        $sha = (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash.ToLowerInvariant()
        $shaFile = Join-Path $dir "apk-sha256.txt"
        [System.IO.File]::WriteAllText($shaFile, ("{0}  {1}`n" -f $sha, $cyrName), (New-Object System.Text.UTF8Encoding($false)))

        $handler = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments[0] -eq "install") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -like "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    if ($Command -like "am start -W -S*") { $o = "Status: ok`nLaunchState: COLD`n"; return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @("Status: ok", "LaunchState: COLD") } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "5555`n"; StdErr = ""; Combined = "5555`n"; Lines = @("5555") } }
    if ($Command -eq "dumpsys activity top") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=5555`n    mResumed=true`n"; StdErr = ""; Combined = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=5555`n    mResumed=true`n"; Lines = @("  ACTIVITY tools.hulauncher/.MainActivity abc pid=5555", "    mResumed=true") } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "proto022-h") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_UTF8" -HandlerCode $handler
        [void](Get-P42ValidBackupDir -BackupsRoot $h.BackupsDir -Serial "YT_UTF8")
        & $h.ScriptPath -Serial "YT_UTF8" -ApkPath $apkPath
        $LASTEXITCODE | Should -Be 0
    }
}

Describe "FEAT-003: 04-diag-and-hotfix -Doctor 7-subsystem matrix and -Redact PII sanitizer" {
    It "exposes -Doctor and -Redact switches, masks PII in Protect-DiagTextPii, and filters personal BT phones from OBD matches" {
        $diagCmd = Get-Command (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1")
        $diagCmd.Parameters.ContainsKey("Doctor") | Should -BeTrue
        $diagCmd.Parameters.ContainsKey("Redact") | Should -BeTrue

        (Get-Command Protect-DiagTextPii -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        $rawPii = @(
            "ADB Serial: YT5760B_SECRET_99",
            "last location=Location[gps 55.354968,86.087314 hAcc=5]",
            "lat=55.3549 lon=-86.0873",
            "BSSID=AA:BB:CC:DD:EE:FF mac=11-22-33-44-55-66",
            "addr=10.20.30.40 peer=fe80::1234:5678:abcd:ef01",
            "description=My Secret Podcast Episode, Artist Name, Album Name",
            "android.media.metadata.TITLE=Private Call Audio"
        ) -join "`n"
        $clean = Protect-DiagTextPii -Text $rawPii -Serial "YT5760B_SECRET_99"
        $clean | Should -Not -Match 'YT5760B_SECRET_99'
        $clean | Should -Not -Match '55\.354968'
        $clean | Should -Not -Match '86\.087314'
        $clean | Should -Not -Match 'AA:BB:CC:DD:EE:FF'
        $clean | Should -Not -Match '11-22-33-44-55-66'
        $clean | Should -Not -Match '10\.20\.30\.40'
        $clean | Should -Not -Match 'fe80::1234:5678:abcd:ef01'
        $clean | Should -Not -Match 'My Secret Podcast Episode'
        $clean | Should -Not -Match 'Private Call Audio'

        # Bonded OBD extractor runs across AdapterProperties and filters out personal phones
        (Get-Command Select-BluetoothBondedObdDevice -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        $btLines = @(
            "Bluetooth Status",
            "  enabled: true",
            "AdapterProperties",
            "  Bonded devices:",
            "    AA:BB:CC:DD:EE:01 [LE] Vgate iCar Pro BLE",
            "    AA:BB:CC:DD:EE:02 [CLASSIC] Ivan iPhone 15 Pro",
            "    AA:BB:CC:DD:EE:03 [DUAL] OBDII ELM327",
            "    AA:BB:CC:DD:EE:04 [CLASSIC] Galaxy S24"
        )
        $btInfo = Select-BluetoothBondedObdDevice -Lines $btLines
        $btInfo.Enabled | Should -BeTrue
        $btInfo.ObdDevices.Count | Should -Be 2
        ($btInfo.ObdDevices -join " ") | Should -Not -Match 'iPhone|Galaxy'
    }

    It "produces 7-check doctor-report.txt with -Doctor and omits logcat-full.txt & screencap.png with -Redact" {
        $docHandler = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments.Count -ge 2 -and $Arguments[0] -eq "logcat" -and $Arguments[1] -eq "-d") {
        $o = "12-06 10:00:00.000  1000  1000 I tools.hulauncher: gps=55.354968,86.087314 ip=10.44.55.66`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.Trim()) }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "dumpsys package tools.hulauncher") {
        $o = "      android.permission.ACCESS_FINE_LOCATION: granted=true`n      android.permission.ACCESS_COARSE_LOCATION: granted=true`n      android.permission.READ_EXTERNAL_STORAGE: granted=true`n      android.permission.WRITE_EXTERNAL_STORAGE: granted=true`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    if ($Command -like "cmd appops get tools.hulauncher WRITE_SETTINGS*") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "WRITE_SETTINGS: allow`n"; StdErr = ""; Combined = "WRITE_SETTINGS: allow`n"; Lines = @("WRITE_SETTINGS: allow") }
    }
    if ($Command -eq "dumpsys notification") {
        $o = "  Live listeners (1):`n    ManagedServiceInfo[component=ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener},connection=<conn>]`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    if ($Command -eq "dumpsys activity services tools.hulauncher") {
        $o = "  * ServiceRecord{abc u0 tools.hulauncher/.service.TelemetryService}`n    app=ProcessRecord{123 1000:tools.hulauncher}`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    if ($Command -eq "dumpsys location") {
        $o = "  gps provider: enabled=true`n  Last Known Locations:`n    gps: Location[gps 55.354968,86.087314 hAcc=4]`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    if ($Command -eq "dumpsys bluetooth_manager") {
        $o = "  enabled: true`nAdapterProperties`n  Bonded devices:`n    AA:BB:CC:DD:EE:FF [LE] Vgate iCar Pro`n    11:22:33:44:55:66 [CLASSIC] Personal iPhone`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.TrimEnd("`n") -split "`n") }
    }
    if ($Command -eq "dumpsys media_session") {
        $o = "    metadata: size=3, description=Secret Track Title, Secret Artist, Secret Album`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.Trim()) }
    }
    if ($Command -like "settings get secure 'enabled_notification_listeners'") {
        $o = "tools.hulauncher/tools.hulauncher.service.MediaNotificationListener`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.Trim()) }
    }
    if ($Command -like "settings get system 'Headlamp'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "1`n"; StdErr = ""; Combined = "1`n"; Lines = @("1") } }
    if ($Command -like "settings get system 'Lamplet_state'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "1`n"; StdErr = ""; Combined = "1`n"; Lines = @("1") } }
    if ($Command -like "settings get secure 'theme_mode'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0") } }
    if ($Command -like "*siberia_auto.mbtiles*") {
        $o = "EXT_EXISTS=1 EXT_BYTES=104857600 EXT_WAL=0 FREE_KB=2097152 EMB_EXISTS=1`n"
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = ""; Combined = $o; Lines = @($o.Trim()) }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok") }
}
'@
        $h = Get-P42Harness -HarnessRoot (Join-Path $TestDrive "feat003-e2e") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_SENSITIVE_SERIAL" -HandlerCode $docHandler
        & $h.ScriptPath -Serial "YT_SENSITIVE_SERIAL" -Doctor -Redact -LogSeconds 1
        $LASTEXITCODE | Should -Be 0
        $logDir = @(Get-ChildItem -LiteralPath $h.LogsDir -Directory)[0].FullName

        # Omitted raw PII files + explicit redaction notice
        Test-Path -LiteralPath (Join-Path $logDir "logcat-full.txt") | Should -BeFalse
        Test-Path -LiteralPath (Join-Path $logDir "screencap.png") | Should -BeFalse
        Test-Path -LiteralPath (Join-Path $logDir "redaction-notice.txt") | Should -BeTrue

        # doctor-report.txt contains all 7 structured checks
        $reportPath = Join-Path $logDir "doctor-report.txt"
        Test-Path -LiteralPath $reportPath | Should -BeTrue
        $report = Get-Content -LiteralPath $reportPath -Raw -Encoding UTF8
        $checkLines = @($report -split "`r?`n" | Where-Object { $_ -match '^\[(?:PASS|WARN|FAIL)\]\s+\d+\.' })
        $checkLines | Should -HaveCount 7
        $report | Should -Not -Match 'Personal iPhone'
        $report | Should -Not -Match 'YT_SENSITIVE_SERIAL'

        # Text dumps are redacted
        $hwTxt = Get-Content -LiteralPath (Join-Path $logDir "hardware-state.txt") -Raw -Encoding UTF8
        $hwTxt | Should -Not -Match '55\.354968'
        $hwTxt | Should -Not -Match 'AA:BB:CC:DD:EE:FF'
        $hwTxt | Should -Not -Match 'Secret Track Title'
        $logFilt = Get-Content -LiteralPath (Join-Path $logDir "logcat-filtered.txt") -Raw -Encoding UTF8
        $logFilt | Should -Not -Match '55\.354968'
        $logFilt | Should -Not -Match '10\.44\.55\.66'
    }

    It "scopes Doctor check 3 per ServiceRecord and per NotificationListener record, and preserves C++/PowerShell :: in Protect-DiagTextPii" {
        $banner = [PSCustomObject]@{
            Serial = "YT_R1"; Model = "YT5760B"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"
            VndkVersion = "28"; LowRam = "false"; PackageMgrSdk = "28"; SpoofDetected = $false
        }

        # 1. TelemetryService app=null while sibling MediaNotificationListener has app=ProcessRecord{...} MUST FAIL (no false PASS!)
        $deadTelemDump = @(
            "  * ServiceRecord{111 u0 tools.hulauncher/.service.TelemetryService}",
            "    intent={cmp=tools.hulauncher/.service.TelemetryService}",
            "    app=null",
            "  * ServiceRecord{222 u0 tools.hulauncher/.service.MediaNotificationListener}",
            "    app=ProcessRecord{999 1000:tools.hulauncher/u0a50}"
        ) -join "`n"
        $boundNotifDump = @(
            "  Live listeners (2):",
            "    ManagedServiceInfo[component=ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener},userid=0,connection=<conn>]",
            "    ManagedServiceInfo[component=ComponentInfo{com.other.app/.DeadListener},userid=0,connection=null]"
        ) -join "`n"
        $checksDead = Invoke-DoctorCheckEvaluation -Banner $banner -ServicesDump $deadTelemDump -NotificationDump $boundNotifDump -EnabledListeners "tools.hulauncher/tools.hulauncher.service.MediaNotificationListener"
        $c3Dead = $checksDead | Where-Object { $_.Id -eq 3 }
        $c3Dead.Status | Should -Be "FAIL"
        $c3Dead.Summary | Should -Match 'TelemetryService not alive'

        # 2. Alive TelemetryService + bound launcher listener alongside unrelated connection=null listener MUST PASS (no false FAIL!)
        $aliveTelemDump = @(
            "  * ServiceRecord{222 u0 tools.hulauncher/.service.MediaNotificationListener}",
            "    app=null",
            "  * ServiceRecord{111 u0 tools.hulauncher/.service.TelemetryService}",
            "    app=ProcessRecord{888 1000:tools.hulauncher/u0a50}"
        ) -join "`n"
        $checksAlive = Invoke-DoctorCheckEvaluation -Banner $banner -ServicesDump $aliveTelemDump -NotificationDump $boundNotifDump -EnabledListeners "tools.hulauncher/tools.hulauncher.service.MediaNotificationListener"
        $c3Alive = $checksAlive | Where-Object { $_.Id -eq 3 }
        $c3Alive.Status | Should -Be "PASS"

        # 3. Launcher listener itself having connection=null MUST NOT be reported as bound
        $unboundOwnDump = @(
            "  Live listeners (1):",
            "    ManagedServiceInfo[component=ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener},userid=0,connection=null]"
        ) -join "`n"
        $checksUnbound = Invoke-DoctorCheckEvaluation -Banner $banner -ServicesDump $aliveTelemDump -NotificationDump $unboundOwnDump -EnabledListeners "tools.hulauncher/tools.hulauncher.service.MediaNotificationListener"
        $c3Unbound = $checksUnbound | Where-Object { $_.Id -eq 3 }
        $c3Unbound.Status | Should -Be "FAIL"
        $c3Unbound.Summary | Should -Match 'bound=False'

        # 4. Protect-DiagTextPii preserves C++ and PowerShell :: scope operators while still redacting real IPv6
        $codeAndIp = "I/BufferQueue: gui::BufferQueueConsumer std::vector<int> [System.IO.Path]::Combine [System.IO.Path]::Cafe peer=fe80::1234:5678:abcd:ef01 lo=[::1] any=::"
        $redacted = Protect-DiagTextPii -Text $codeAndIp -Serial "YT_R1"
        $redacted | Should -Match 'gui::BufferQueueConsumer'
        $redacted | Should -Match 'std::vector<int>'
        $redacted | Should -Match '\[System\.IO\.Path\]::Combine'
        $redacted | Should -Match '\[System\.IO\.Path\]::Cafe'
        $redacted | Should -Not -Match 'fe80::1234:5678:abcd:ef01'
        $redacted | Should -Not -Match '\[::1\]'
        $redacted | Should -Match 'any=\[REDACTED_IPV6\]'
    }
}
