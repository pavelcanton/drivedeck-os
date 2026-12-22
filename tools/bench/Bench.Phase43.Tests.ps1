<#
.SYNOPSIS
    Phase 4.3A architecture, Deslop LOC/dir guardrails, helper deduplication, and v3.0.4
    WebP/cert/ART/ColdStartBench offline Pester 5+ test suite (ARCH-003 + T-17).
.EXAMPLE
    Invoke-Pester .\tools\bench\Bench.Phase43.Tests.ps1 -Output Detailed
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

    function Get-Phase43MockResult {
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

    function Get-Phase43Harness {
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
function Show-PieSpoofBanner { param([string]`$AdbPath, [string]`$Serial, [string]`$OutputFile = "", [switch]`$SkipTargetAssert) `$null = `$AdbPath, `$SkipTargetAssert; if (-not [string]::IsNullOrWhiteSpace(`$OutputFile)) { Save-Utf8File -Path `$OutputFile -Content "banner``n" }; return [PSCustomObject]@{ Serial = `$Serial; Model = "YT5760B"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"; VndkVersion = "28"; LowRam = "true"; PackageMgrSdk = "28"; SpoofDetected = `$true } }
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

    function Read-Phase43Transcript {
        param([Parameter(Mandatory = $true)][string]$TranscriptPath)
        if (-not (Test-Path -LiteralPath $TranscriptPath -PathType Leaf)) { return @() }
        $rows = @(Get-Content -LiteralPath $TranscriptPath -Encoding UTF8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
        return @($rows | ForEach-Object { $_ | ConvertFrom-Json })
    }
}

Describe "ARCH-003: Deslop <=2,000 LOC & <=15 files guardrails, 03-debloat modularization, and helper deduplication" {
    It "enforces <=2,000 LOC across ALL tools/bench/*.ps1 and build.ps1, <=15 files in tools/bench, and 0 AST errors" {
        $benchFiles = @(Get-ChildItem -LiteralPath $script:BenchRootDir -Filter "*.ps1" -File | Sort-Object Name)
        $benchFiles.Count | Should -BeLessOrEqual 15 -Because ("tools/bench/ has {0} .ps1 files (Deslop wide-directory cap is 15)" -f $benchFiles.Count)

        $allPs = @($benchFiles | ForEach-Object { $_.FullName }) + @((Join-Path $script:RepoRootDir "build.ps1"))
        $locViolations = New-Object System.Collections.Generic.List[string]
        foreach ($fullPath in $allPs) {
            $lineCount = @(Get-Content -LiteralPath $fullPath -Encoding UTF8).Count
            if ($lineCount -gt 2000) {
                $locViolations.Add(("{0}: {1} LOC (> 2,000 ceiling)" -f (Split-Path -Leaf $fullPath), $lineCount))
            }
            $tokens = $null
            $parseErrors = $null
            $null = [System.Management.Automation.Language.Parser]::ParseFile($fullPath, [ref]$tokens, [ref]$parseErrors)
            @($parseErrors) | Should -HaveCount 0 -Because ("AST parse error in {0}" -f $fullPath)
        }
        $locViolations.Count | Should -Be 0 -Because ("PowerShell long-file violations: {0}" -f ($locViolations -join "; "))
    }

    It "decomposes 03-debloat.ps1 into cohesive debloat-catalog.ps1 + debloat-rollback.ps1 while preserving all 89 deny / 24 allowlist invariants" {
        $catalogPath = Join-Path $script:BenchRootDir "debloat-catalog.ps1"
        $rollbackPath = Join-Path $script:BenchRootDir "debloat-rollback.ps1"
        $entryPath = Join-Path $script:BenchRootDir "03-debloat.ps1"

        Test-Path -LiteralPath $catalogPath -PathType Leaf | Should -BeTrue -Because "debloat-catalog.ps1 must hold policy data & validators"
        Test-Path -LiteralPath $rollbackPath -PathType Leaf | Should -BeTrue -Because "debloat-rollback.ps1 must hold rollback engine"

        $entryLines = @(Get-Content -LiteralPath $entryPath -Encoding UTF8).Count
        $catalogLines = @(Get-Content -LiteralPath $catalogPath -Encoding UTF8).Count
        $rollbackLines = @(Get-Content -LiteralPath $rollbackPath -Encoding UTF8).Count
        $entryLines | Should -BeLessThan 1500 -Because ("03-debloat.ps1 must stay well under 1,500 LOC (was {0})" -f $entryLines)
        $catalogLines | Should -BeLessThan 1500 -Because ("debloat-catalog.ps1 must stay well under 1,500 LOC (was {0})" -f $catalogLines)
        $rollbackLines | Should -BeLessThan 1500 -Because ("debloat-rollback.ps1 must stay well under 1,500 LOC (was {0})" -f $rollbackLines)

        # YT5760B Deny-Guard safety invariants intact (24 allowlist / 89 deny / 0 overlap / tools.hulauncher protected)
        @($SafeAllowlistPackages).Count | Should -Be 24
        @($DenyGuardPackages).Count | Should -Be 89
        $allowSet.Count | Should -Be 24
        $denySet.Count | Should -Be 89
        $denySet.Contains("tools.hulauncher") | Should -BeTrue
        $allowSet.Contains("tools.hulauncher") | Should -BeFalse
        (Get-Command Invoke-DebloatRollback -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Get-DebloatRollbackManifestCandidate -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
    }

    It "deduplicates ADB shell mutation check and ProfileInstaller broadcast helper in bench-common.ps1" {
        (Get-Command Test-AdbShellMutationSucceeded -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        (Get-Command Invoke-LauncherProfileInstallBroadcast -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty

        # Verify shared Test-AdbShellMutationSucceeded catches exit!=0, StdErr, and exit-0 error strings
        Test-AdbShellMutationSucceeded -Result (Get-Phase43MockResult -ExitCode 0 -StdOut "Success`n") | Should -BeTrue
        Test-AdbShellMutationSucceeded -Result (Get-Phase43MockResult -ExitCode 1 -StdOut "Success`n") | Should -BeFalse
        Test-AdbShellMutationSucceeded -Result (Get-Phase43MockResult -ExitCode 0 -StdOut "" -StdErr "error`n") | Should -BeFalse
        Test-AdbShellMutationSucceeded -Result (Get-Phase43MockResult -ExitCode 0 -StdOut "Can't find service: package`n") | Should -BeFalse

        # 02-install-and-smoke.ps1 and 03-debloat.ps1 reuse shared helpers instead of duplicating INSTALL_PROFILE broadcast command
        $installSrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1") -Raw -Encoding UTF8
        $debloatSrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "03-debloat.ps1") -Raw -Encoding UTF8
        $installSrc | Should -Match 'Invoke-LauncherProfileInstallBroadcast'
        $debloatSrc | Should -Match 'Invoke-LauncherProfileInstallBroadcast'
        $installSrc | Should -Not -Match 'am broadcast -a androidx\.profileinstaller\.action\.INSTALL_PROFILE'
        $debloatSrc | Should -Not -Match 'am broadcast -a androidx\.profileinstaller\.action\.INSTALL_PROFILE'
    }
}

Describe "T-17: v3.0.4 WebP map builder, build.ps1 cert pin and dual tests, ART profile verify, and active-HOME ColdStartBench" {
    It "validates WebP/PNG tiles, fails closed on missing WebP encoder, encodes with injected encoder, and verifies shipped siberia_base.mbtiles" {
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
  b[20] = 0x30; b[21] = 0x00; b[22] = 0x00;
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

// 3. --verify-only --allow-legacy-shipped passes on shipped 1072-tile WebP siberia_base.mbtiles
const ver = await main(['--verify-only', '--allow-legacy-shipped', '--out', shippedDb]);
assert.equal(ver.valid, true);
assert.equal(ver.webpCount, 1072);
assert.equal(ver.pngCount, 0);
assert.equal(ver.missing, 0);
assert.equal(ver.invalid, 0);

// 4. Incremental update of existing WebP DB without encoder fails closed and leaves DB untouched
const webpDbPath = path.join(workDir, 'existing_webp.mbtiles');
const seed = new DatabaseSync(webpDbPath);
seed.exec("CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT); CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB); CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);");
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

        $fetcherPath = Join-Path $script:RepoRootDir "scripts\mbtiles\fetcher.mjs"
        $fetcherRaw = Get-Content -LiteralPath $fetcherPath -Raw -Encoding UTF8
        $fetcherRaw | Should -Match "DriveDeckOS/3\.0"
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
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE *") {
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "Broadcast completed: result=0`n")
            }
            if ($Command -like "ls -l /data/misc/profiles/*") {
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "-rw-r----- 1 u0_a88 u0_a88 0 2026-11-30 12:00 /data/misc/profiles/cur/0/tools.hulauncher/primary.prof`n")
            }
            if ($Command -eq "dumpsys package dexopt") {
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "  [tools.hulauncher]`n    arm: [status=speed-profile] [reason=cmdline]`n")
            }
            return (Get-Phase43MockResult -ExitCode 0 -StdOut "Success`n")
        }
        $artDir1 = Join-Path $TestDrive "art-empty-prof"
        [System.IO.Directory]::CreateDirectory($artDir1) | Out-Null
        $artWarn1 = $null
        $artEmptyRes = Invoke-LauncherArtProfileCompile -AdbPath "adb.exe" -Serial "YT_ART1" -LogDir $artDir1 -WarningVariable artWarn1 -WarningAction SilentlyContinue
        $artEmptyRes.ProfileVerifiedNonEmpty | Should -BeFalse
        $artEmptyRes.SpeedProfileAchieved | Should -BeFalse
        @($artWarn1).Count | Should -BeGreaterOrEqual 2

        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE *") {
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "Broadcast completed: result=0`n")
            }
            if ($Command -like "ls -l /data/misc/profiles/*") {
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "-rw-r----- 1 u0_a88 u0_a88 42100 2026-11-30 12:00 /data/misc/profiles/cur/0/tools.hulauncher/primary.prof`n")
            }
            if ($Command -eq "dumpsys package dexopt") {
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "  [tools.hulauncher]`n    arm: [status=speed-profile] [reason=cmdline]`n")
            }
            return (Get-Phase43MockResult -ExitCode 0 -StdOut "Success`n")
        }
        $artDir2 = Join-Path $TestDrive "art-nonempty-prof"
        [System.IO.Directory]::CreateDirectory($artDir2) | Out-Null
        $artOkRes = Invoke-LauncherArtProfileCompile -AdbPath "adb.exe" -Serial "YT_ART2" -LogDir $artDir2 -WarningAction SilentlyContinue
        $artOkRes.ProfileVerifiedNonEmpty | Should -BeTrue
        $artOkRes.SpeedProfileAchieved | Should -BeTrue
    }

    It "triggers INSTALL_PROFILE in 03-debloat -OptimizeDailyApps and skips force-stop loop in 04-diag -ColdStartBench when active HOME" {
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
        $hOpt = Get-Phase43Harness -HarnessRoot (Join-Path $TestDrive "e2e-deb-optprof") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_OPT" -HandlerCode $optHandler
        $bkOpt = Join-Path $hOpt.BackupsDir "20261129-000017"; [System.IO.Directory]::CreateDirectory($bkOpt) | Out-Null
        foreach ($cf in @("home-resolver.txt", "default-input-method.txt", "packages-f-u.txt", "packages-enabled.txt", "packages-disabled.txt", "settings-system.txt", "settings-global.txt", "settings-secure.txt")) {
            Save-Utf8File -Path (Join-Path $bkOpt $cf) -Content "ok`n"
        }
        Save-Utf8File -Path (Join-Path $bkOpt "backup-manifest.json") -Content '{"schemaVersion":1,"serial":"YT_OPT","prevLauncherInstalled":false,"backupComplete":true}'
        & $hOpt.ScriptPath -Serial "YT_OPT" -Mode ApplySafe -OptimizeDailyApps
        $LASTEXITCODE | Should -Be 0
        $optCmds = @(Read-Phase43Transcript -TranscriptPath $hOpt.TranscriptPath | ForEach-Object { $_.cmd })
        $idxBcast = [Array]::IndexOf($optCmds, "am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE -n tools.hulauncher/androidx.profileinstaller.ProfileInstallReceiver")
        $idxComp = [Array]::IndexOf($optCmds, "cmd package compile -m speed-profile -f 'tools.hulauncher'")
        $idxBcast | Should -BeGreaterOrEqual 0
        $idxComp | Should -BeGreaterThan $idxBcast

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
        $hHome = Get-Phase43Harness -HarnessRoot (Join-Path $TestDrive "e2e-diag-activehome") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_AH1" -HandlerCode $homeColdHandler
        & $hHome.ScriptPath -Serial "YT_AH1" -Tag "activehome" -ColdStartBench -LogSeconds 1
        $LASTEXITCODE | Should -Be 0
        $homeCmds = @(Read-Phase43Transcript -TranscriptPath $hHome.TranscriptPath | ForEach-Object { $_.cmd })
        @($homeCmds | Where-Object { $_ -eq "am force-stop tools.hulauncher" }) | Should -HaveCount 0
        @($homeCmds | Where-Object { $_ -eq "am start -W -S -n tools.hulauncher/.MainActivity" }) | Should -HaveCount 3
    }

    It "batches ADB settings and getprop reads in a single shell invocation with automatic fallback" {
        $script:BatchCalls = 0
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            $script:BatchCalls++
            if ($Command -like "*__DD_SET__*") {
                $out = "__DD_SET__system/a=1`n__DD_SET__global/b=null`n"
                return (Get-Phase43MockResult -ExitCode 0 -StdOut $out)
            }
            if ($Command -like "*__DD_PROP__*") {
                $out = "__DD_PROP__ro.build.id=PPR1`n__DD_PROP__ro.product.model=YT5760B`n"
                return (Get-Phase43MockResult -ExitCode 0 -StdOut $out)
            }
            return (Get-Phase43MockResult -ExitCode 0 -StdOut "fallback`n")
        }

        $specs = @(
            [PSCustomObject]@{ Namespace = "system"; Key = "a" },
            [PSCustomObject]@{ Namespace = "global"; Key = "b" }
        )
        $setMap = Get-AndroidSettingsBatch -AdbPath "adb.exe" -Serial "YT_B1" -Specs $specs
        $setMap["system/a"] | Should -Be "1"
        $setMap["global/b"] | Should -Be "null"
        $script:BatchCalls | Should -Be 1

        $propMap = Get-AndroidPropsBatch -AdbPath "adb.exe" -Serial "YT_B1" -PropNames @("ro.build.id", "ro.product.model")
        $propMap["ro.build.id"] | Should -Be "PPR1"
        $propMap["ro.product.model"] | Should -Be "YT5760B"
        $script:BatchCalls | Should -Be 2
    }

    It "passes --min-sdk-version 21 and enforces V1+V2+V3 in 02-install-and-smoke.ps1 apksigner verification (W6-SEC-001)" {
        $installPath = Join-Path $script:RepoRootDir "tools\bench\02-install-and-smoke.ps1"
        . $installPath
        $fnBody = (Get-Command Invoke-ApkSignatureVerification).ScriptBlock.ToString()
        $fnBody | Should -Match '"--min-sdk-version"\s*,\s*"21"'

        $pin = "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"
        $validV123 = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            "Signer #1 certificate DN: CN=DriveDeck",
            "Signer #1 certificate SHA-256 digest: $pin"
        ) -join "`n"
        (Assert-InstallApkSignerCertPin -VerifyOutput $validV123 -ExpectedSha256 $pin) | Should -Be $pin
        { Assert-InstallApkSignerCertPin -VerifyOutput ($validV123.Replace("v3 scheme (APK Signature Scheme v3): true", "v3 scheme (APK Signature Scheme v3): false")) -ExpectedSha256 $pin } | Should -Throw "*V1/V2/V3*"
        { Assert-InstallApkSignerCertPin -VerifyOutput ($validV123.Replace("Verified using v3 scheme (APK Signature Scheme v3): true`n", "")) -ExpectedSha256 $pin } | Should -Throw "*V3 signature scheme*"

        $realApk = Join-Path $script:RepoRootDir "out\launcher.apk"
        if (Test-Path -LiteralPath $realApk -PathType Leaf) {
            $verifiedSha = Invoke-ApkSignatureVerification -ApkPath $realApk -RepoRoot $script:RepoRootDir -ExpectedSha256 $pin
            $verifiedSha | Should -Be $pin
        }
    }
}

Describe "L1_PS_BENCH_SCRIPTS: v7 hardening and FEAT-004 behavioral contracts (25 Spec IDs)" {
    BeforeAll {
        function Get-L1Harness {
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
function Add-HarnessTranscript {
    param([string]`$Kind, [string]`$Command)
    `$rec = [PSCustomObject]@{ kind = `$Kind; cmd = `$Command } | ConvertTo-Json -Compress
    [System.IO.File]::AppendAllText(`$script:HarnessTranscriptPath, (`$rec + "`n"), (New-Object System.Text.UTF8Encoding(`$false)))
}
function Write-Host {
    param([Parameter(ValueFromRemainingArguments = `$true)][object[]]`$MsgParts)
    `$txt = if (`$null -ne `$MsgParts) { (`$MsgParts | Where-Object { `$null -ne `$_ -and `$_ -notmatch '^(?:ForegroundColor|BackgroundColor|NoNewline|Separator|Object)$' } | ForEach-Object { [string]`$_ }) -join ' ' } else { '' }
    Add-HarnessTranscript -Kind "host" -Command `$txt
}
function Write-Warning {
    param([Parameter(ValueFromRemainingArguments = `$true)][object[]]`$MsgParts)
    `$txt = if (`$null -ne `$MsgParts) { (`$MsgParts | ForEach-Object { [string]`$_ }) -join ' ' } else { '' }
    Add-HarnessTranscript -Kind "warning" -Command `$txt
}
function Start-Sleep { param([int]`$Seconds = 0, [int]`$Milliseconds = 0) `$null = `$Seconds, `$Milliseconds }
function Get-BenchPathSet { param([string]`$BenchDir = `$PSScriptRoot) `$null = `$BenchDir; return [PSCustomObject]@{ BenchDir = `$PSScriptRoot; RepoRoot = '$($HarnessRoot.Replace("'", "''"))'; BackupsRoot = `$script:HarnessBackupsRoot; LogsRoot = `$script:HarnessLogsRoot; DefaultApkPath = Join-Path `$script:HarnessOutDir "launcher.apk"; DefaultShaFile = Join-Path `$script:HarnessOutDir "apk-sha256.txt" } }
Set-Alias -Name Get-BenchPaths -Value Get-BenchPathSet
function Find-AdbExecutable { param([string]`$BenchDir = `$PSScriptRoot) `$null = `$BenchDir; return "mock-adb.exe" }
function Resolve-AdbDevice { param([string]`$AdbPath, [string]`$Serial = "") `$null = `$AdbPath; if (-not [string]::IsNullOrWhiteSpace(`$Serial)) { return `$Serial.Trim() }; return `$script:HarnessSerial }
function Show-PieSpoofBanner { param([string]`$AdbPath, [string]`$Serial, [string]`$OutputFile = "", [switch]`$SkipTargetAssert) `$null = `$AdbPath, `$SkipTargetAssert; if (-not [string]::IsNullOrWhiteSpace(`$OutputFile)) { Save-Utf8File -Path `$OutputFile -Content "banner``n" }; return [PSCustomObject]@{ Serial = `$Serial; Model = "YT5760B"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"; VndkVersion = "28"; LowRam = "true"; PackageMgrSdk = "28"; SpoofDetected = `$true } }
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

        function Get-L1ValidBackup {
            param(
                [Parameter(Mandatory = $true)][string]$BackupsDir,
                [Parameter(Mandatory = $true)][string]$Serial,
                [string]$DirName = "20261214-010000"
            )
            $d = Join-Path $BackupsDir $DirName
            [System.IO.Directory]::CreateDirectory($d) | Out-Null
            foreach ($cf in @("home-resolver.txt", "default-input-method.txt", "packages-f-u.txt", "packages-enabled.txt", "packages-disabled.txt", "settings-system.txt", "settings-global.txt", "settings-secure.txt")) {
                Save-Utf8File -Path (Join-Path $d $cf) -Content "ok`n"
            }
            Save-Utf8File -Path (Join-Path $d "home-resolver.txt") -Content "com.android.launcher/.MainActivity`n"
            Save-Utf8File -Path (Join-Path $d "backup-manifest.json") -Content ('{"schemaVersion":1,"serial":"' + $Serial + '","prevLauncherInstalled":false,"backupComplete":true}')
            return $d
        }
    }

    It "BUG-066: 01-backup fails backupComplete on exit-0 StdErr, Java exceptions, No activity found, StreamDrainTimedOut, or 0-byte critical snapshot" {
        $cases = @(
            @{ Name = "stderr";   Cmd = "settings list system"; Out = "k=1`n"; Err = "binder error`n"; TimedOut = $false },
            @{ Name = "noact";    Cmd = "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME"; Out = "No activity found`n"; Err = ""; TimedOut = $false },
            @{ Name = "javaex";   Cmd = "settings list global"; Out = "java.lang.IllegalStateException: dead`n"; Err = ""; TimedOut = $false },
            @{ Name = "drainto";  Cmd = "pm list packages -e --user 0"; Out = "package:com.android.settings`n"; Err = ""; TimedOut = $true },
            @{ Name = "zerobyte"; Cmd = "settings list secure"; Out = ""; Err = ""; TimedOut = $false }
        )
        foreach ($c in $cases) {
            $env:L1_B66_CMD = $c.Cmd
            $env:L1_B66_OUT = $c.Out
            $env:L1_B66_ERR = $c.Err
            $env:L1_B66_TO = if ($c.TimedOut) { "1" } else { "0" }
            try {
                $hCode = @'
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
    if ($Command -eq $env:L1_B66_CMD) {
        $o = $env:L1_B66_OUT
        $e = $env:L1_B66_ERR
        $comb = if ([string]::IsNullOrEmpty($e)) { $o } elseif ([string]::IsNullOrEmpty($o)) { $e } else { $o + $e }
        $lns = if ([string]::IsNullOrEmpty($o)) { @() } else { @($o.TrimEnd("`n") -split "`n") }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $o; StdErr = $e; Combined = $comb; Lines = $lns; StreamDrainTimedOut = ($env:L1_B66_TO -eq "1") }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok"); StreamDrainTimedOut = $false }
}
'@
                $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive ("l1-b66-" + $c.Name)) -ScriptName "01-backup.ps1" -DeviceSerial "YT_B66" -HandlerCode $hCode
                & $h.ScriptPath -Serial "YT_B66"
                $LASTEXITCODE | Should -Be 1 -Because ("BUG-066 case '{0}' must mark backup incomplete and exit 1" -f $c.Name)
                $bkDir = @(Get-ChildItem -LiteralPath $h.BackupsDir -Directory)[0].FullName
                $mf = (Get-Content -LiteralPath (Join-Path $bkDir "backup-manifest.json") -Raw -Encoding UTF8) | ConvertFrom-Json
                $mf.backupComplete | Should -BeFalse -Because ("BUG-066 case '{0}' must set backupComplete=false" -f $c.Name)
                @($mf.criticalSnapshotFailures).Count | Should -BeGreaterThan 0
            } finally {
                Remove-Item Env:\L1_B66_CMD, Env:\L1_B66_OUT, Env:\L1_B66_ERR, Env:\L1_B66_TO -ErrorAction SilentlyContinue
            }
        }
    }

    It "BUG-067: 01-backup writes explicit incomplete backup-manifest.json and cleans partial rom-binaries pull on Invoke-Adb timeout" {
        $hCode = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments.Count -ge 3 -and $Arguments[0] -eq "pull") {
        [System.IO.File]::WriteAllText($Arguments[2], "PARTIAL_TRUNCATED_ROM_DATA")
        throw "ADB command timed out after 120s: pull"
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok"); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b67") -ScriptName "01-backup.ps1" -DeviceSerial "YT_B67" -HandlerCode $hCode
        $threw = $false
        try {
            & $h.ScriptPath -Serial "YT_B67" -PullRomBinaries
        } catch {
            $threw = $true
        }
        ($threw -or ($LASTEXITCODE -ne 0)) | Should -BeTrue
        $bkDir = @(Get-ChildItem -LiteralPath $h.BackupsDir -Directory)[0].FullName
        $mfPath = Join-Path $bkDir "backup-manifest.json"
        Test-Path -LiteralPath $mfPath -PathType Leaf | Should -BeTrue -Because "incomplete backup-manifest.json must be written on timeout"
        $mf = (Get-Content -LiteralPath $mfPath -Raw -Encoding UTF8) | ConvertFrom-Json
        $mf.backupComplete | Should -BeFalse
        $romDir = Join-Path $bkDir "rom-binaries"
        $partialFiles = @(Get-ChildItem -LiteralPath $romDir -File -ErrorAction SilentlyContinue | Where-Object { $_.Name -ne "manifest.txt" })
        $partialFiles | Should -HaveCount 0 -Because "partial pulled ROM binary must be cleaned up on timeout"
    }

    It "BUG-135: 01-backup tolerates 'Package tools.hulauncher not found' reported on StdErr during clean-install backup" {
        $hCode = @'
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") {
        $e = "Package tools.hulauncher not found`n"
        return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = $e; Combined = $e; Lines = @(); StreamDrainTimedOut = $false }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok"); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b135") -ScriptName "01-backup.ps1" -DeviceSerial "YT_B135" -HandlerCode $hCode
        & $h.ScriptPath -Serial "YT_B135"
        $LASTEXITCODE | Should -Be 0
        $bkDir = @(Get-ChildItem -LiteralPath $h.BackupsDir -Directory)[0].FullName
        $mf = (Get-Content -LiteralPath (Join-Path $bkDir "backup-manifest.json") -Raw -Encoding UTF8) | ConvertFrom-Json
        $mf.backupComplete | Should -BeTrue
        $mf.prevLauncherInstalled | Should -BeFalse
    }

    It "SEC-017: 02-install-and-smoke keeps apksigner cert-pin and SHA-256 mandatory under -Force and requires explicit -SkipSignatureVerification" {
        $hCode = @'
function Invoke-ApkSignatureVerification {
    param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256)
    $null = $ApkPath, $RepoRoot, $ExpectedSha256
    throw "CERT_PIN_MISMATCH_SIMULATED"
}
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success"); StreamDrainTimedOut = $false } }
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0"); StreamDrainTimedOut = $false } }
    if ($Command -like "am start -W -S*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Status: ok`n"; StdErr = ""; Combined = "Status: ok`n"; Lines = @("Status: ok"); StreamDrainTimedOut = $false } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "3333`n"; StdErr = ""; Combined = "3333`n"; Lines = @("3333"); StreamDrainTimedOut = $false } }
    if ($Command -eq "dumpsys activity top") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=3333`n    mResumed=true`n"; StdErr = ""; Combined = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=3333`n    mResumed=true`n"; Lines = @("  ACTIVITY tools.hulauncher/.MainActivity abc pid=3333", "    mResumed=true"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-sec017") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_S17" -HandlerCode $hCode
        $apk = Join-Path $h.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PKfake-sec17"
        $goodSha = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("0" * 64 + "  launcher.apk`n")
        # -Force alone MUST still reject SHA-256 mismatch
        { & $h.ScriptPath -Serial "YT_S17" -ApkPath $apk -Force } | Should -Throw "*SHA-256 mismatch*"
        # With valid SHA-256, -Force alone MUST still reject apksigner cert-pin failure
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f $goodSha)
        { & $h.ScriptPath -Serial "YT_S17" -ApkPath $apk -Force } | Should -Throw "*CERT_PIN_MISMATCH_SIMULATED*"
        # Explicit -SkipSignatureVerification must exist on 02-install-and-smoke.ps1 and emit loud warning
        $cmdMeta = Get-Command $h.ScriptPath
        $cmdMeta.Parameters.ContainsKey("SkipSignatureVerification") | Should -BeTrue
        & $h.ScriptPath -Serial "YT_S17" -ApkPath $apk -Force -SkipSignatureVerification
        $LASTEXITCODE | Should -Be 0
        $warns = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "warning" } | ForEach-Object { $_.cmd })
        ($warns -join "`n") | Should -Match "SkipSignatureVerification"
    }

    It "SEC-018: Invoke-ApkSignatureVerification enforces Assert-SafeLocalFilePath, bounded drain, and process-tree kill on timeout" {
        $work = Join-Path $TestDrive "l1-sec018"
        [System.IO.Directory]::CreateDirectory($work) | Out-Null
        $fakeApk = Join-Path $work "app.apk"
        $fakeJar = Join-Path $work "apksigner.jar"
        $grandPidFile = Join-Path $work "grandchild.pid"
        Save-Utf8File -Path $fakeApk -Content "PK"
        Save-Utf8File -Path $fakeJar -Content "JAR"

        $stubExe = Join-Path $work "stub_apksigner_java.exe"
        $csSrc = @'
using System;
using System.Diagnostics;
using System.IO;
using System.Threading;
public static class Program {
    public static int Main(string[] args) {
        string mode = Environment.GetEnvironmentVariable("L1_S18_MODE") ?? "";
        string pidFile = Environment.GetEnvironmentVariable("L1_S18_PIDFILE") ?? "";
        if (mode == "hang_tree") {
            var psi = new ProcessStartInfo("cmd.exe", "/c ping -n 20 127.0.0.1 >nul");
            psi.UseShellExecute = false;
            psi.CreateNoWindow = true;
            var child = Process.Start(psi);
            if (child != null && !string.IsNullOrEmpty(pidFile)) {
                File.WriteAllText(pidFile, child.Id.ToString());
            }
            Thread.Sleep(20000);
            return 0;
        }
        return 0;
    }
}
'@
        $cscPath = Join-Path ([System.Runtime.InteropServices.RuntimeEnvironment]::GetRuntimeDirectory()) "csc.exe"
        $csFile = Join-Path $work "stub.cs"
        Save-Utf8File -Path $csFile -Content $csSrc
        & $cscPath /nologo /target:exe /out:$stubExe $csFile | Out-Null
        Test-Path -LiteralPath $stubExe -PathType Leaf | Should -BeTrue

        $cmdInfo = Get-Command Invoke-ApkSignatureVerification
        $cmdInfo.Parameters.ContainsKey("TimeoutSec") | Should -BeTrue -Because "Invoke-ApkSignatureVerification must expose bounded TimeoutSec"
        $cmdInfo.Parameters.ContainsKey("MaxOutputBytes") | Should -BeTrue -Because "Invoke-ApkSignatureVerification must expose MaxOutputBytes output cap"

        $env:L1_S18_MODE = "hang_tree"
        $env:L1_S18_PIDFILE = $grandPidFile
        $grandPid = 0
        try {
            { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $work -ExpectedSha256 ("a" * 64) -JavaExe $stubExe -ApkSignerJar $fakeJar -TimeoutSec 2 } | Should -Throw "*timed out*"
            Test-Path -LiteralPath $grandPidFile -PathType Leaf | Should -BeTrue
            $grandPid = [int](Get-Content -LiteralPath $grandPidFile -Raw).Trim()
            Start-Sleep -Milliseconds 300
            $alive = Get-Process -Id $grandPid -ErrorAction SilentlyContinue
            $alive | Should -BeNullOrEmpty -Because "timed-out apksigner grandchild process tree must be terminated via Job Object / tree kill"
        } finally {
            Remove-Item Env:\L1_S18_MODE, Env:\L1_S18_PIDFILE -ErrorAction SilentlyContinue
            if ($grandPid -gt 0) {
                $still = Get-Process -Id $grandPid -ErrorAction SilentlyContinue
                if ($null -ne $still) {
                    & taskkill /T /F /PID $grandPid 2>$null | Out-Null
                }
            }
        }
    }

    It "PROTO-017: Test-NotificationListenerActiveBound parses verbatim AOSP Android 9 Live notification listeners and rejects null/0/All sections" {
        $aospPieLive = @(
            "  All notification listeners (1):",
            "    ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener}",
            "  Live notification listeners (1):",
            "    ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener} (user 0): android.service.notification.INotificationListener`$Stub`$Proxy@8a12b34"
        )
        Test-NotificationListenerActiveBound -Lines $aospPieLive | Should -BeTrue

        $aospPieNull = @(
            "  Live notification listeners (1):",
            "    ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener} (user 0): null"
        )
        Test-NotificationListenerActiveBound -Lines $aospPieNull | Should -BeFalse

        $aospPieZero = @(
            "  Live notification listeners (0):",
            "    ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener} (user 0): android.service.notification.INotificationListener`$Stub`$Proxy@dead"
        )
        Test-NotificationListenerActiveBound -Lines $aospPieZero | Should -BeFalse

        $aospPieAllOnly = @(
            "  All notification listeners (1):",
            "    ComponentInfo{tools.hulauncher/tools.hulauncher.service.MediaNotificationListener}",
            "  Live notification listeners (0):"
        )
        Test-NotificationListenerActiveBound -Lines $aospPieAllOnly | Should -BeFalse

        # Primary allow_listener path MUST still query dumpsys notification (never blindly report ActiveBound=True on low_ram=true!)
        $script:L1P17DumpQueried = $false
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "cmd notification allow_listener*") { return (Get-Phase43MockResult -ExitCode 0 -StdOut "") }
            if ($Command -like "settings get secure *enabled_notification_listeners*") { return (Get-Phase43MockResult -ExitCode 0 -StdOut "tools.hulauncher/tools.hulauncher.service.MediaNotificationListener`n") }
            if ($Command -eq "dumpsys notification") {
                $script:L1P17DumpQueried = $true
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "  Live notification listeners (0):`n")
            }
            if ($Command -eq "getprop ro.config.low_ram") { return (Get-Phase43MockResult -ExitCode 0 -StdOut "true`n") }
            return (Get-Phase43MockResult -ExitCode 0 -StdOut "")
        }
        Mock Start-Sleep { }
        $enRes = Enable-LauncherNotificationListener -AdbPath "adb.exe" -Serial "YT_P17"
        $script:L1P17DumpQueried | Should -BeTrue -Because "primary allow_listener path must query dumpsys notification to verify live binding"
        $enRes.ActiveBound | Should -BeFalse -Because "low_ram=true unbound listener must report ActiveBound=False"
    }

    It "BUG-072: Enable-LauncherNotificationListener verifies live binding via dumpsys on repeat runs and 02-install reports ART compile failure" {
        $hCode = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success"); StreamDrainTimedOut = $false } }; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0"); StreamDrainTimedOut = $false } }
    if ($Command -like "am start -W -S*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Status: ok`n"; StdErr = ""; Combined = "Status: ok`n"; Lines = @("Status: ok"); StreamDrainTimedOut = $false } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "7777`n"; StdErr = ""; Combined = "7777`n"; Lines = @("7777"); StreamDrainTimedOut = $false } }
    if ($Command -eq "dumpsys activity top") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=7777`n    mResumed=true`n"; StdErr = ""; Combined = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=7777`n    mResumed=true`n"; Lines = @("  ACTIVITY tools.hulauncher/.MainActivity abc pid=7777", "    mResumed=true"); StreamDrainTimedOut = $false } }
    if ($Command -like "cmd package compile -m speed-profile*") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "Failure: dex2oat error`n"; Combined = "Failure: dex2oat error`n"; Lines = @(); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b72-art") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_B72A" -HandlerCode $hCode
        $apk = Join-Path $h.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PKart"
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant())
        [void](Get-L1ValidBackup -BackupsDir $h.BackupsDir -Serial "YT_B72A")
        & $h.ScriptPath -Serial "YT_B72A" -ApkPath $apk
        $allOut = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -in @("host", "warning") } | ForEach-Object { $_.cmd }) -join "`n"
        $allOut | Should -Match "ART speed-profile.*FAILED|CompileExitCode=1|compile failed \(exit=1\)"

        $env:L1_B72_ATTEMPTS = "0"
        try {
            Mock Invoke-AdbShell {
                param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
                $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
                if ($Command -like "cmd notification allow_listener*") { return (Get-Phase43MockResult -ExitCode 0 -StdOut "") }
                if ($Command -like "settings get secure *enabled_notification_listeners*") { return (Get-Phase43MockResult -ExitCode 0 -StdOut "tools.hulauncher/.service.MediaNotificationListener`n") }
                if ($Command -eq "dumpsys notification") {
                    $n = [int]$env:L1_B72_ATTEMPTS + 1
                    $env:L1_B72_ATTEMPTS = [string]$n
                    if ($n -ge 2) {
                        return (Get-Phase43MockResult -ExitCode 0 -StdOut "  Live notification listeners (1):`n    ComponentInfo{tools.hulauncher/.service.MediaNotificationListener} (user 0): android.service.notification.INotificationListener`$Stub`$Proxy@1234`n")
                    }
                    return (Get-Phase43MockResult -ExitCode 0 -StdOut "  Live notification listeners (0):`n")
                }
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "")
            }
            Mock Start-Sleep { }
            $res = Enable-LauncherNotificationListener -AdbPath "adb.exe" -Serial "YT_B72"
            $res.ActiveBound | Should -BeTrue -Because "bounded retry must detect AOSP Pie listener binding on attempt 2"
            ([int]$env:L1_B72_ATTEMPTS) | Should -BeGreaterOrEqual 2
        } finally {
            Remove-Item Env:\L1_B72_ATTEMPTS -ErrorAction SilentlyContinue
        }
    }

    It "BUG-073: Gate-0 fails on logcat StreamDrainTimedOut, verifier/set-home use Test-AdbShellMutationSucceeded, and verifier restore failure exits 1" {
        # 1. StreamDrainTimedOut on logcat -d fails Gate-0 and never touches HOME (run BEFORE Mock Invoke-AdbShell)
        $hCode = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success"); StreamDrainTimedOut = $false } }
    if ($Arguments.Count -gt 1 -and $Arguments[0] -eq "logcat" -and $Arguments[1] -eq "-d") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $true } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0"); StreamDrainTimedOut = $false } }
    if ($Command -like "am start -W -S*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Status: ok`n"; StdErr = ""; Combined = "Status: ok`n"; Lines = @("Status: ok"); StreamDrainTimedOut = $false } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "6666`n"; StdErr = ""; Combined = "6666`n"; Lines = @("6666"); StreamDrainTimedOut = $false } }
    if ($Command -eq "dumpsys activity top") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=6666`n    mResumed=true`n"; StdErr = ""; Combined = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=6666`n    mResumed=true`n"; Lines = @("  ACTIVITY tools.hulauncher/.MainActivity abc pid=6666", "    mResumed=true"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b73-drain") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_B73D" -HandlerCode $hCode
        $apk = Join-Path $h.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PKb73"
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant())
        [void](Get-L1ValidBackup -BackupsDir $h.BackupsDir -Serial "YT_B73D")
        & $h.ScriptPath -Serial "YT_B73D" -ApkPath $apk -SetDefaultHome
        $LASTEXITCODE | Should -Be 1
        @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "shell" -and $_.cmd -like "*set-home-activity*" }) | Should -HaveCount 0

        # 2. Restore-VerifierAdbInstallSetting rejects exit-0 with StdErr (via Test-AdbShellMutationSucceeded)
        Mock Invoke-AdbShell { return (Get-Phase43MockResult -ExitCode 0 -StdOut "" -StdErr "binder warning failure") }
        $rVer = Restore-VerifierAdbInstallSetting -AdbPath "adb.exe" -Serial "YT_B73" -PriorValue "1" -WasMutated $true
        $rVer.Success | Should -BeFalse
    }

    It "HW-002: Gate-0 fails closed when activity-top/window_dump does not confirm tools.hulauncher/.MainActivity foreground resumed" {
        $hCode = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0"); StreamDrainTimedOut = $false } }
    if ($Command -like "am start -W -S*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Status: ok`n"; StdErr = ""; Combined = "Status: ok`n"; Lines = @("Status: ok"); StreamDrainTimedOut = $false } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "8888`n"; StdErr = ""; Combined = "8888`n"; Lines = @("8888"); StreamDrainTimedOut = $false } }
    if ($Command -eq "dumpsys activity top") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "  ACTIVITY com.android.launcher/.FallbackHome abc pid=999`n    mResumed=true`n"; StdErr = ""; Combined = "  ACTIVITY com.android.launcher/.FallbackHome abc pid=999`n    mResumed=true`n"; Lines = @("  ACTIVITY com.android.launcher/.FallbackHome abc pid=999", "    mResumed=true"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-hw002") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_HW2" -HandlerCode $hCode
        $apk = Join-Path $h.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PKhw2"
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant())
        [void](Get-L1ValidBackup -BackupsDir $h.BackupsDir -Serial "YT_HW2")
        & $h.ScriptPath -Serial "YT_HW2" -ApkPath $apk -SetDefaultHome
        $LASTEXITCODE | Should -Be 1 -Because "Gate-0 must fail when MainActivity is not the resumed foreground activity"
        @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "shell" -and $_.cmd -like "*set-home-activity*" }) | Should -HaveCount 0
    }

    It "HW-003: 02-install restores verifier_verify_adb_installs immediately after install (before Gate-0/ART) and exits 1 with manual ADB command on restore failure" {
        # 1. Order test: restore happens BEFORE am start / Gate-0 and BEFORE cmd package compile
        $hCodeOk = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    if ($Arguments.Count -gt 0 -and $Arguments[0] -eq "install") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Success`n"; StdErr = ""; Combined = "Success`n"; Lines = @("Success"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "settings get global 'verifier_verify_adb_installs'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "1`n"; StdErr = ""; Combined = "1`n"; Lines = @("1"); StreamDrainTimedOut = $false } }
    if ($env:L1_HW3_FAIL_RESTORE -eq "1" -and $Command -eq "settings put global 'verifier_verify_adb_installs' '1'") {
        return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "device disconnected`n"; Combined = "device disconnected`n"; Lines = @(); StreamDrainTimedOut = $false }
    }
    if ($Command -like "am start -W -S*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Status: ok`n"; StdErr = ""; Combined = "Status: ok`n"; Lines = @("Status: ok"); StreamDrainTimedOut = $false } }
    if ($Command -like "pidof *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "9001`n"; StdErr = ""; Combined = "9001`n"; Lines = @("9001"); StreamDrainTimedOut = $false } }
    if ($Command -eq "dumpsys activity top") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=9001`n    mResumed=true`n"; StdErr = ""; Combined = "  ACTIVITY tools.hulauncher/.MainActivity abc pid=9001`n    mResumed=true`n"; Lines = @("  ACTIVITY tools.hulauncher/.MainActivity abc pid=9001", "    mResumed=true"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-hw003") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_HW3" -HandlerCode $hCodeOk
        $apk = Join-Path $h.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PKhw3"
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n" -f (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant())
        [void](Get-L1ValidBackup -BackupsDir $h.BackupsDir -Serial "YT_HW3")

        $env:L1_HW3_FAIL_RESTORE = "0"
        try {
            & $h.ScriptPath -Serial "YT_HW3" -ApkPath $apk
            $LASTEXITCODE | Should -Be 0
            $shellCmds = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "shell" } | ForEach-Object { $_.cmd })
            $idxRestore = [Array]::IndexOf($shellCmds, "settings put global 'verifier_verify_adb_installs' '1'")
            $idxAmStart = [Array]::IndexOf($shellCmds, "am start -W -S -n tools.hulauncher/.MainActivity")
            $idxRestore | Should -BeGreaterOrEqual 0
            $idxAmStart | Should -BeGreaterThan $idxRestore -Because "verifier_verify_adb_installs must be restored BEFORE Gate-0 and ART compile"

            # 2. Restore failure MUST exit 1 and print manual copy-paste ADB restore command
            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:L1_HW3_FAIL_RESTORE = "1"
            & $h.ScriptPath -Serial "YT_HW3" -ApkPath $apk
            $LASTEXITCODE | Should -Be 1
            $textOut = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -in @("host", "warning") } | ForEach-Object { $_.cmd }) -join "`n"
            $textOut | Should -Match "verifier_verify_adb_installs"
            $textOut | Should -Match "adb.*-s.*YT_HW3.*shell.*settings put global"
        } finally {
            Remove-Item Env:\L1_HW3_FAIL_RESTORE -ErrorAction SilentlyContinue
        }
    }

    It "BUG-140: 02-install rejects oversized apk-sha256.txt / home-resolver.txt and quoted/invalid filename tokens without ArgumentException" {
        # 1. Oversized home-resolver.txt (> 64 KiB) marked incomplete by Find-LatestBackupInfo
        $bkRoot = Join-Path $TestDrive "l1-b140-bk"
        $bkDir = Get-L1ValidBackup -BackupsDir $bkRoot -Serial "YT_140"
        Save-Utf8File -Path (Join-Path $bkDir "home-resolver.txt") -Content ("A" * 70000)
        $bkInfo = Find-LatestBackupInfo -BackupsRoot $bkRoot -DeviceSerial "YT_140"
        $bkInfo.BackupComplete | Should -BeFalse -Because "oversized home-resolver.txt must be rejected before reading"

        # 2. Quoted / invalid-char filename and oversized apk-sha256.txt produce controlled validation errors (not System.ArgumentException)
        $hCode = @'
function Invoke-ApkSignatureVerification { param([string]$ApkPath, [string]$RepoRoot, [string]$ExpectedSha256) $null = $ApkPath, $RepoRoot; return $ExpectedSha256 }
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
function Invoke-AdbShell { param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b140-sha") -ScriptName "02-install-and-smoke.ps1" -DeviceSerial "YT_140S" -HandlerCode $hCode
        $apk = Join-Path $h.OutDir "launcher.apk"
        Save-Utf8File -Path $apk -Content "PK140"
        $sha = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ('{0}  "launcher.apk"' -f $sha)
        $caughtErr = $null
        try { & $h.ScriptPath -Serial "YT_140S" -ApkPath $apk } catch { $caughtErr = $_ }
        $caughtErr | Should -Not -BeNullOrEmpty
        $caughtErr.Exception.GetType().FullName | Should -Not -Be "System.ArgumentException"
        $caughtErr.Exception.Message | Should -Match "invalid filename"

        Save-Utf8File -Path (Join-Path $h.OutDir "apk-sha256.txt") -Content ("{0}  launcher.apk`n{1}" -f $sha, ("#" * 70000))
        { & $h.ScriptPath -Serial "YT_140S" -ApkPath $apk } | Should -Throw "*size limit*"
    }

    It "BUG-075: 03-debloat ApplySafe pre-validates rollback reversibility of original settings/IME and fails closed on missing/null batch settings" {
        $hCode = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:com.android.inputmethod.latin`npackage:com.google.android.inputmethod.latin`n"; StdErr = ""; Combined = "package:com.android.inputmethod.latin`npackage:com.google.android.inputmethod.latin`n"; Lines = @("package:com.android.inputmethod.latin", "package:com.google.android.inputmethod.latin"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
    if ($Command -like "settings get system 'boot_xyapkstart'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "999_UNROLLBACKABLE`n"; StdErr = ""; Combined = "999_UNROLLBACKABLE`n"; Lines = @("999_UNROLLBACKABLE"); StreamDrainTimedOut = $false } }
    if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b75") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B75" -HandlerCode $hCode
        [void](Get-L1ValidBackup -BackupsDir $h.BackupsDir -Serial "YT_B75")
        { & $h.ScriptPath -Serial "YT_B75" -Mode ApplySafe -ApplySafeSettings } | Should -Throw "*rollback validator*"
        @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.cmd -like "settings put *" -or $_.cmd -like "pm disable-user *" }) | Should -HaveCount 0
    }

    It "BUG-076: 03-debloat -SwitchToAospIme uses case-sensitive ComponentName check, verifies ime list -s before disabling Gboard, and verifies Gboard in post-apply disabled list" {
        $hCode = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:com.android.inputmethod.latin`npackage:com.google.android.inputmethod.latin`n"; StdErr = ""; Combined = "package:com.android.inputmethod.latin`npackage:com.google.android.inputmethod.latin`n"; Lines = @("package:com.android.inputmethod.latin", "package:com.google.android.inputmethod.latin"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
    if ($Command -like "settings get secure 'default_input_method'") {
        $v = if ($env:L1_B76_MODE -eq "lowercase") { "com.android.inputmethod.latin/.latinime`n" } else { "com.android.inputmethod.latin/.LatinIME`n" }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = $v; StdErr = ""; Combined = $v; Lines = @($v.Trim()); StreamDrainTimedOut = $false }
    }
    if ($Command -like "settings get secure 'enabled_input_methods'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "com.android.inputmethod.latin/.LatinIME`n"; StdErr = ""; Combined = "com.android.inputmethod.latin/.LatinIME`n"; Lines = @("com.android.inputmethod.latin/.LatinIME"); StreamDrainTimedOut = $false } }
    if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0"); StreamDrainTimedOut = $false } }
    if ($Command -eq "ime list -s") {
        if ($env:L1_B76_MODE -eq "verify_gboard") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "com.android.inputmethod.latin/.LatinIME`n"; StdErr = ""; Combined = "com.android.inputmethod.latin/.LatinIME`n"; Lines = @("com.android.inputmethod.latin/.LatinIME"); StreamDrainTimedOut = $false } }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME`n"; StdErr = ""; Combined = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME`n"; Lines = @("com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"); StreamDrainTimedOut = $false }
    }
    if ($Command -like "pm disable-user --user 0 'com.google.android.inputmethod.latin'") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "new state: disabled-user`n"; StdErr = ""; Combined = "new state: disabled-user`n"; Lines = @("new state: disabled-user"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b76") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B76" -HandlerCode $hCode
        [void](Get-L1ValidBackup -BackupsDir $h.BackupsDir -Serial "YT_B76")
        try {
            $env:L1_B76_MODE = "lowercase"
            & $h.ScriptPath -Serial "YT_B76" -Mode ApplySafe -SwitchToAospIme
            $LASTEXITCODE | Should -Be 1
            $cmdsA = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "shell" } | ForEach-Object { $_.cmd })
            @($cmdsA | Where-Object { $_ -like "*com.google.android.inputmethod.latin*" -and $_ -like "pm disable-user*" }) | Should -HaveCount 0

            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:L1_B76_MODE = "imms_missing"
            & $h.ScriptPath -Serial "YT_B76" -Mode ApplySafe -SwitchToAospIme
            $LASTEXITCODE | Should -Be 1
            $cmdsB = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "shell" } | ForEach-Object { $_.cmd })
            $cmdsB | Should -Contain "ime list -s"
            @($cmdsB | Where-Object { $_ -like "*com.google.android.inputmethod.latin*" -and $_ -like "pm disable-user*" }) | Should -HaveCount 0

            Remove-Item -LiteralPath $h.TranscriptPath -Force
            $env:L1_B76_MODE = "verify_gboard"
            & $h.ScriptPath -Serial "YT_B76" -Mode ApplySafe -SwitchToAospIme
            $LASTEXITCODE | Should -Be 1
            $warnsC = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "warning" } | ForEach-Object { $_.cmd }) -join "`n"
            $warnsC | Should -Match "com\.google\.android\.inputmethod\.latin"
        } finally {
            Remove-Item Env:\L1_B76_MODE -ErrorAction SilentlyContinue
        }
    }

    It "BUG-141: 03-debloat Preview shares ApplySafe whitelist/bucket predicates and surfaces ADB query failures" {
        $hCode = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:ru.vk.store`n"; StdErr = ""; Combined = "package:ru.vk.store`n"; Lines = @("package:ru.vk.store"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
    if ($Command -eq "dumpsys deviceidle whitelist") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "system,ru.vk.store,10050`n"; StdErr = ""; Combined = "system,ru.vk.store,10050`n"; Lines = @("system,ru.vk.store,10050"); StreamDrainTimedOut = $false } }
    if ($Command -like "am get-standby-bucket*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "45`n"; StdErr = ""; Combined = "45`n"; Lines = @("45"); StreamDrainTimedOut = $false } }
    if ($Command -like "cmd appops get*") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "appops error`n"; Combined = "appops error`n"; Lines = @(); StreamDrainTimedOut = $false } }
    if ($Command -like "*settings get*" -or $Command -like "*__DD_SET__*") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "settings error`n"; Combined = "settings error`n"; Lines = @(); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b141") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B141" -HandlerCode $hCode
        & $h.ScriptPath -Serial "YT_B141" -Mode Preview
        $LASTEXITCODE | Should -Be 0
        $hostOut = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -in @("host", "warning") } | ForEach-Object { $_.cmd }) -join "`n"
        $hostOut | Should -Match "QUERY ERROR|<query error>" -Because "Preview must surface ADB query failures instead of masking them as unset/default"
        $hostOut | Should -Match "whitelist=system\(unchanged\)" -Because "Preview must emit whitelist=system(unchanged) and NEVER whitelist=user->remove for system-scoped whitelist entries (W5-8-F01)"
        $hostOut | Should -Not -Match "whitelist=(?:system|user)->remove" -Because "system-scoped whitelist entries must not be flagged for removal by ApplySafe"
        $hostOut | Should -Not -Match "bucket=restricted->rare" -Because "restricted (45) is already stricter than rare (40)"

        # Direct predicate unit assertions for Test-LockdownWhitelistShouldRemove (kills MUT-PS-05: $Scope -ceq 'user' -> -cne 'none')
        Test-LockdownWhitelistShouldRemove -RemoveRequested $true -InWhitelist $true -Scope "user" | Should -BeTrue
        Test-LockdownWhitelistShouldRemove -RemoveRequested $true -InWhitelist $true -Scope "system" | Should -BeFalse
        Test-LockdownWhitelistShouldRemove -RemoveRequested $true -InWhitelist $true -Scope "system-excidle" | Should -BeFalse
        Test-LockdownWhitelistShouldRemove -RemoveRequested $true -InWhitelist $true -Scope "USER" | Should -BeFalse
        Test-LockdownWhitelistShouldRemove -RemoveRequested $true -InWhitelist $true -Scope "none" | Should -BeFalse
        Test-LockdownWhitelistShouldRemove -RemoveRequested $true -InWhitelist $true -Scope "" | Should -BeFalse
        Test-LockdownWhitelistShouldRemove -RemoveRequested $false -InWhitelist $true -Scope "user" | Should -BeFalse
        Test-LockdownWhitelistShouldRemove -RemoveRequested $true -InWhitelist $false -Scope "user" | Should -BeFalse

        # Negative ApplySafe -ApplyBackgroundLockdown execution guard: system-scoped whitelist entry must NEVER trigger `dumpsys deviceidle whitelist -<pkg>`
        $hApplyCode = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:ru.vk.store`n"; StdErr = ""; Combined = "package:ru.vk.store`n"; Lines = @("package:ru.vk.store"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
    if ($Command -eq "dumpsys deviceidle whitelist") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "system,ru.vk.store,10050`n"; StdErr = ""; Combined = "system,ru.vk.store,10050`n"; Lines = @("system,ru.vk.store,10050"); StreamDrainTimedOut = $false } }
    if ($Command -like "am get-standby-bucket*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "45`n"; StdErr = ""; Combined = "45`n"; Lines = @("45"); StreamDrainTimedOut = $false } }
    if ($Command -like "cmd appops get*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "RUN_IN_BACKGROUND: ignore`n"; StdErr = ""; Combined = "RUN_IN_BACKGROUND: ignore`n"; Lines = @("RUN_IN_BACKGROUND: ignore"); StreamDrainTimedOut = $false } }
    if ($Command -like "*__DD_SET__*") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "__DD_SET__global/window_animation_scale=0`n"; StdErr = ""; Combined = "__DD_SET__global/window_animation_scale=0`n"; Lines = @("__DD_SET__global/window_animation_scale=0"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0"); StreamDrainTimedOut = $false }
}
'@
        $hApply = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b141-apply") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_B141A" -HandlerCode $hApplyCode
        [void](Get-L1ValidBackup -BackupsDir $hApply.BackupsDir -Serial "YT_B141A")
        & $hApply.ScriptPath -Serial "YT_B141A" -Mode ApplySafe -ApplyBackgroundLockdown
        $LASTEXITCODE | Should -Be 0
        $applyCmds = @(Read-Phase43Transcript -TranscriptPath $hApply.TranscriptPath | Where-Object { $_.kind -eq "shell" } | ForEach-Object { $_.cmd })
        @($applyCmds | Where-Object { $_ -like "*dumpsys deviceidle whitelist -*" }) | Should -HaveCount 0
    }

    It "UX-021: 03-debloat ApplySafe emits earlier rollback-manifest shadowing warning even when current run disables >= 1 package" {
        $hCode = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -e --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:com.xyauto.theme`n"; StdErr = ""; Combined = "package:com.xyauto.theme`n"; Lines = @("package:com.xyauto.theme"); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -d --user 0") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "package:com.xyauto.theme`n"; StdErr = ""; Combined = "package:com.xyauto.theme`n"; Lines = @("package:com.xyauto.theme"); StreamDrainTimedOut = $false } }
    if ($Command -like "pm disable-user --user 0 *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "new state: disabled-user`n"; StdErr = ""; Combined = "new state: disabled-user`n"; Lines = @("new state: disabled-user"); StreamDrainTimedOut = $false } }
    if ($Command -like "settings get *") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "0`n"; StdErr = ""; Combined = "0`n"; Lines = @("0"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-ux021") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_U21" -HandlerCode $hCode
        [void](Get-L1ValidBackup -BackupsDir $h.BackupsDir -Serial "YT_U21")
        $priorPath = Join-Path $h.BackupsDir "debloat-rollback-20261201-010000.json"
        Save-Utf8File -Path $priorPath -Content '{"schemaVersion":2,"serial":"YT_U21","status":"completed","packagesDisabledByScript":["com.google.android.videos"]}'
        & $h.ScriptPath -Serial "YT_U21" -Mode ApplySafe
        $LASTEXITCODE | Should -Be 0
        $warns = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "warning" } | ForEach-Object { $_.cmd }) -join "`n"
        $warns | Should -Match "earlier rollback manifest|shadow|ONLY restore this latest manifest"
    }

    It "SEC-019: Protect-DiagTextPii redacts SSIDs, IPv4-mapped IPv6, mLatitude/mLongitude/ru_RU/JSON GPS, phone/email/tokens, case-variant serials, and stages window_dump/activity-top before writing under -Redact" {
        $raw = @(
            "ro.serialno=yt5760b_secret_99",
            "RO.BOOT.SERIALNO=YT5760B_OTHER_42",
            'SSID: "HomeWifi_5G" mWifiSsid=MyCarHotspot',
            'peer=::ffff:203.0.113.12',
            'mLatitude=55.354968 mLongitude=86.087314',
            'Location[gps 55,354968,86,087314 hAcc=4]',
            '{"lat": 55.354968, "lon": 86.087314, "ssid": "GarageAP"}',
            'queueTitle=My Private Driving Mix',
            'Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc1234567890',
            'standalone_jwt_only eyJhbGciOiJIUzI1NiJ9.eyJ1c2VyIjoiZHJpdmVyX2JhcmUifQ.xyz9876543210',
            'email=driver.ivan@example.org phone=+7 (913) 555-01-99 api_key=sk_live_secret_999'
        ) -join "`n"
        $clean = Protect-DiagTextPii -Text $raw -Serial "YT5760B_SECRET_99"
        $clean | Should -Not -Match '(?i)yt5760b_secret_99|YT5760B_OTHER_42'
        $clean | Should -Not -Match 'HomeWifi_5G|MyCarHotspot|GarageAP'
        $clean | Should -Not -Match '203\.0\.113\.12'
        $clean | Should -Not -Match '55[.,]354968|86[.,]087314'
        $clean | Should -Not -Match 'My Private Driving Mix'
        $clean | Should -Not -Match 'eyJhbGciOiJIUzI1NiJ9|sk_live_secret_999|xyz9876543210'
        $clean | Should -Match 'standalone_jwt_only \[REDACTED_TOKEN\]'
        $clean | Should -Not -Match 'driver\.ivan@example\.org|555-01-99'

        # Staging test: under -Redact, Save-UiDumpNonFatal receives transform and NEVER writes raw PII to window_dump.xml or activity-top.txt
        $hCode = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Arguments.Count -ge 3 -and $Arguments[0] -eq "pull") {
        Save-Utf8File -Path $Arguments[2] -Content '<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0"><node text="SSID: HomeNet_Secret 55.354968,86.087314" content-desc="driver@example.org" /></hierarchy>'
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "1 file pulled`n"; StdErr = ""; Combined = "1 file pulled`n"; Lines = @("1 file pulled"); StreamDrainTimedOut = $false }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "dumpsys activity top") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "SSID=TopSecretWifi email=top@example.org`n"; StdErr = ""; Combined = "SSID=TopSecretWifi email=top@example.org`n"; Lines = @("SSID=TopSecretWifi email=top@example.org"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok"); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-sec019") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_S19" -HandlerCode $hCode
        & $h.ScriptPath -Serial "YT_S19" -Redact -LogSeconds 1
        $LASTEXITCODE | Should -Be 0
        $outDir = @(Get-ChildItem -LiteralPath $h.LogsDir -Directory)[0].FullName
        $xmlOut = Get-Content -LiteralPath (Join-Path $outDir "window_dump.xml") -Raw -Encoding UTF8
        $topOut = Get-Content -LiteralPath (Join-Path $outDir "activity-top.txt") -Raw -Encoding UTF8
        $xmlOut | Should -Not -Match 'HomeNet_Secret|55\.354968|86\.087314|driver@example\.org'
        $topOut | Should -Not -Match 'TopSecretWifi|top@example\.org'
        # Verify Save-UiDumpNonFatal exposes in-memory transform params so plaintext is never flushed to final path
        (Get-Command Save-UiDumpNonFatal).Parameters.ContainsKey("TransformXml") | Should -BeTrue
        (Get-Command Save-UiDumpNonFatal).Parameters.ContainsKey("TransformText") | Should -BeTrue
    }

    It "BUG-080: Invoke-DoctorCheckEvaluation preserves null CAN-light values so Check 5 reaches FAIL and err sentinel" {
        $banner = [PSCustomObject]@{ Serial = "YT_80"; Model = "YT5760B"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"; VndkVersion = "28"; LowRam = "false"; PackageMgrSdk = "28"; SpoofDetected = $false }
        $checks = Invoke-DoctorCheckEvaluation -Banner $banner -Headlamp $null -LampletState $null -ThemeMode $null
        $c5 = $checks | Where-Object { $_.Id -eq 5 }
        $c5.Status | Should -Be "FAIL"
        $c5.Summary | Should -Match '<err>'
    }

    It "BUG-081: Protect-DiagTextPii uses XML-safe [REDACTED_*] tokens and preserves well-formed single-line window_dump.xml" {
        $xmlInput = '<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0"><node description="Secret Track" text="lat=55.354968 ip=10.20.30.40 mac=AA:BB:CC:DD:EE:FF" package="tools.hulauncher" /></hierarchy>'
        $redacted = Protect-DiagTextPii -Text $xmlInput -Serial "YT_81"
        $redacted | Should -Not -Match '<REDACTED_'
        $redacted | Should -Match 'package="tools\.hulauncher"'
        { [xml]$redacted } | Should -Not -Throw -Because "redacted window_dump.xml must remain valid well-formed XML"
    }

    It "BUG-082 and PROTO-016: Doctor Check 6 drops awk, checks symlink and SQLite header WAL bytes 18..19, rejects 0-byte MBTiles, enforces extBytes+256MiB free space, and Check 4 parses ru_RU comma GPS" {
        $diagRaw = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1") -Raw -Encoding UTF8
        $diagRaw | Should -Not -Match "\bawk\b" -Because "Android 9 Pie stock Toybox has no awk applet"
        $diagRaw | Should -Match '\[\s*-L\b' -Because "MBTiles shell probe must reject symlinks matching MbtilesStorage.kt"

        $banner = [PSCustomObject]@{ Serial = "YT_82"; Model = "YT5760B"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"; VndkVersion = "28"; LowRam = "false"; PackageMgrSdk = "28"; SpoofDetected = $false }

        # 1. ru_RU comma-decimal Location[gps 55,354968,86,087314] MUST PASS Check 4
        $ruLoc = "  gps provider: enabled=true`n  Last Known Locations:`n    gps: Location[gps 55,354968,86,087314 hAcc=5]`n"
        $cRu = (Invoke-DoctorCheckEvaluation -Banner $banner -LocationDump $ruLoc -LocationDumpExit 0) | Where-Object { $_.Id -eq 4 }
        $cRu.Status | Should -Be "PASS"

        # 2. 0-byte external MBTiles MUST FAIL Check 6
        $cZero = (Invoke-DoctorCheckEvaluation -Banner $banner -MbtilesProbe "EXT_EXISTS=1 EXT_BYTES=0 EXT_WAL=0 FREE_KB=2097152 EMB_EXISTS=1") | Where-Object { $_.Id -eq 6 }
        $cZero.Status | Should -Be "FAIL"

        # 3. Symlink external MBTiles MUST FAIL Check 6
        $cSym = (Invoke-DoctorCheckEvaluation -Banner $banner -MbtilesProbe "EXT_EXISTS=1 EXT_SYMLINK=1 EXT_BYTES=104857600 EXT_WAL=0 FREE_KB=2097152 EMB_EXISTS=1") | Where-Object { $_.Id -eq 6 }
        $cSym.Status | Should -Be "FAIL"

        # 4. SQLite header bytes 18..19 = 02 02 (WAL) MUST FAIL Check 6 even if -wal sidecar absent
        $cHdrWal = (Invoke-DoctorCheckEvaluation -Banner $banner -MbtilesProbe "EXT_EXISTS=1 EXT_BYTES=104857600 EXT_WAL=0 EXT_HDR_HEX=0202 FREE_KB=2097152 EMB_EXISTS=1") | Where-Object { $_.Id -eq 6 }
        $cHdrWal.Status | Should -Be "FAIL"

        # 5. Free space = 300 MiB with 100 MiB external MBTiles (< extBytes + 256 MiB = 356 MiB) MUST WARN (not PASS)
        $cMargin = (Invoke-DoctorCheckEvaluation -Banner $banner -MbtilesProbe "EXT_EXISTS=1 EXT_BYTES=104857600 EXT_WAL=0 FREE_KB=307200 EMB_EXISTS=1") | Where-Object { $_.Id -eq 6 }
        $cMargin.Status | Should -Be "WARN"
    }

    It "BUG-083: Select-BluetoothBondedObdDevice matches V-LINK and underscore/digit OBD names and resets inBonded across subsections" {
        $btLines = @(
            "Bluetooth Status",
            "  enabled: true",
            "AdapterProperties",
            "  Bonded devices:",
            "    AA:BB:CC:DD:EE:01 [LE] V-LINK",
            "    AA:BB:CC:DD:EE:02 [LE] OBD_II_2",
            "    AA:BB:CC:DD:EE:03 [CLASSIC] KW903_BLE",
            "  RecentDevices:",
            "    11:22:33:44:55:66 [LE] OBDII_UNBONDED_STALE"
        )
        $info = Select-BluetoothBondedObdDevice -Lines $btLines
        $info.ObdDevices.Count | Should -Be 3 -Because "V-LINK, OBD_II_2, and KW903_BLE must match while RecentDevices must NOT leak into Bonded devices"
        ($info.ObdDevices -join " ") | Should -Not -Match "OBDII_UNBONDED_STALE"
    }

    It "BUG-084: ColdStartBench treats Via=ps-failed as indeterminate (never ColdVerified=True) and Test-DiagNotificationListenerBound accepts AOSP Pie Live notification listeners" {
        $aospPieLive = "  Live notification listeners (1):`n    ComponentInfo{tools.hulauncher/.service.MediaNotificationListener} (user 0): android.service.notification.INotificationListener`$Stub`$Proxy@beef`n"
        Test-DiagNotificationListenerBound -NotificationDump $aospPieLive | Should -BeTrue

        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -eq "am start -W -S -n tools.hulauncher/.MainActivity") {
                return (Get-Phase43MockResult -ExitCode 0 -StdOut "Status: ok`nTotalTime: 500`nWaitTime: 510`n")
            }
            return (Get-Phase43MockResult -ExitCode 1 -StdOut "" -StdErr "ps failed")
        }
        Mock Start-Sleep { }
        $csRes = Invoke-ColdStartBenchRun -AdbPath "adb.exe" -Serial "YT_84" -FirstStopDelayMs 0
        $csRes.ColdVerified | Should -BeFalse -Because "when Test-DeviceProcessAlive returns Via=ps-failed and LaunchState is absent, ColdVerified must be False"
    }

    It "BUG-144: 04-diag -Doctor never executes logcat -c and -ColdStartBench reports failed launch rather than non-cold start" {
        $hCode = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "am start -W -S -n tools.hulauncher/.MainActivity") {
        return [PSCustomObject]@{ ExitCode = 1; StdOut = "Error: Activity class does not exist`n"; StdErr = "am error`n"; Combined = "Error: Activity class does not exist`nam error`n"; Lines = @("Error: Activity class does not exist"); StreamDrainTimedOut = $false }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok"); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-b144") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_144" -HandlerCode $hCode
        & $h.ScriptPath -Serial "YT_144" -Doctor -ColdStartBench -LogSeconds 1
        $adbCmds = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "adb" } | ForEach-Object { $_.cmd })
        @($adbCmds | Where-Object { $_ -like "*logcat*-c*" }) | Should -HaveCount 0 -Because "-Doctor must never mutate device state with logcat -c"
        $outDir = @(Get-ChildItem -LiteralPath $h.LogsDir -Directory)[0].FullName
        $benchTxt = Get-Content -LiteralPath (Join-Path $outDir "cold-start-bench.txt") -Raw -Encoding UTF8
        $benchTxt | Should -Match "launch FAILED|LaunchSucceeded=False"
    }

    It "UX-022: Format-SafeDiagTag falls back to 'diag' on pure Cyrillic/non-ASCII tags and 04-diag rejects ru_RU comma decimal -LogSeconds '1,5'" {
        $cyrTag = -join [char[]]@(0x0442, 0x0435, 0x0441, 0x0442)
        Format-SafeDiagTag -Tag $cyrTag | Should -Be "diag"
        Format-SafeDiagTag -Tag "a___b   c" | Should -Be "a_b_c"
        $diagScript = Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1"
        { & $diagScript -LogSeconds "1,5" -WhatIf } | Should -Throw "*LogSeconds*"
    }

    It "FEAT-004: 04-diag -DoctorOnly/-Json/exit-2/TelemetryService.dump/Fix-hints, build.ps1 preflight fail-fast, and 03-debloat Preview ignored-flag warning" {
        # 1. 04-diag -DoctorOnly + -Json: 0 logcat -c, 0 screencap, 0 uiautomator, captures TelemetryService dump, exits 2 on FAIL, writes doctor-report.json + Fix hints
        $hCode = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "adb" -Command ($Arguments -join " ")
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    Add-HarnessTranscript -Kind "shell" -Command $Command
    if ($Command -eq "dumpsys activity service tools.hulauncher/.service.TelemetryService") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = "TelemetryService dump ok`n"; StdErr = ""; Combined = "TelemetryService dump ok`n"; Lines = @("TelemetryService dump ok"); StreamDrainTimedOut = $false }
    }
    if ($Command -eq "dumpsys package tools.hulauncher") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
    if ($Command -eq "dumpsys bluetooth_manager") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "  enabled: false`n"; StdErr = ""; Combined = "  enabled: false`n"; Lines = @("  enabled: false"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $h = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-feat004-doc") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_F4" -HandlerCode $hCode
        & $h.ScriptPath -Serial "YT_F4" -DoctorOnly -Json
        $LASTEXITCODE | Should -Be 2 -Because "-DoctorOnly must exit 2 when any check is FAIL"
        $allCmds = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -in @("adb", "shell") } | ForEach-Object { $_.cmd })
        @($allCmds | Where-Object { $_ -like "*logcat*-c*" -or $_ -like "*screencap*" -or $_ -like "*uiautomator*" }) | Should -HaveCount 0
        $allCmds | Should -Contain "dumpsys activity service tools.hulauncher/.service.TelemetryService"
        $outDir = @(Get-ChildItem -LiteralPath $h.LogsDir -Directory)[0].FullName
        Test-Path -LiteralPath (Join-Path $outDir "doctor-report.json") -PathType Leaf | Should -BeTrue
        Test-Path -LiteralPath (Join-Path $outDir "telemetry-service-dump.txt") -PathType Leaf | Should -BeTrue
        $docTxt = Get-Content -LiteralPath (Join-Path $outDir "doctor-report.txt") -Raw -Encoding UTF8
        $docTxt | Should -Match "Fix:"
        $hostLines = @(Read-Phase43Transcript -TranscriptPath $h.TranscriptPath | Where-Object { $_.kind -eq "host" } | ForEach-Object { $_.cmd }) -join "`n"
        $hostLines | Should -Match "Fix:"

        # 2. build.ps1 preflight fail-fast BEFORE gradlew.bat
        (Get-Command Invoke-BuildPreflightCheck -ErrorAction SilentlyContinue) | Should -Not -BeNullOrEmpty
        $fakeRepo = Join-Path $TestDrive "l1-feat004-build"
        [System.IO.Directory]::CreateDirectory($fakeRepo) | Out-Null
        { Invoke-BuildPreflightCheck -ProjectRoot $fakeRepo } | Should -Throw "*keystore*"

        # 3. 03-debloat.ps1 emits non-fatal Write-Warning when ApplySafe switches passed under -Mode Preview
        $debCode = @'
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "dumpsys meminfo") { return [PSCustomObject]@{ ExitCode = 0; StdOut = "Total RAM: 2,000,000K`n"; StdErr = ""; Combined = "Total RAM: 2,000,000K`n"; Lines = @("Total RAM: 2,000,000K"); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $hDeb = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-feat004-deb") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_F4D" -HandlerCode $debCode
        & $hDeb.ScriptPath -Serial "YT_F4D" -Mode Preview -ApplySafeSettings -SwitchToAospIme
        $LASTEXITCODE | Should -Be 0
        $debWarns = @(Read-Phase43Transcript -TranscriptPath $hDeb.TranscriptPath | Where-Object { $_.kind -eq "warning" } | ForEach-Object { $_.cmd }) -join "`n"
        $debWarns | Should -Match "ApplySafeSettings"
        $debWarns | Should -Match "ApplySafe"

        # 4. 03-debloat.ps1 case-insensitive -Mode applysafe executes past line 110 WITHOUT emitting false ignored-switch warning
        $hDebLower = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1-feat004-deb-lower") -ScriptName "03-debloat.ps1" -DeviceSerial "YT_F4DL" -HandlerCode $debCode
        & $hDebLower.ScriptPath -Serial "YT_F4DL" -Mode applysafe -ApplySafeSettings -Force
        $debLowerWarns = @(Read-Phase43Transcript -TranscriptPath $hDebLower.TranscriptPath | Where-Object { $_.kind -eq "warning" } | ForEach-Object { $_.cmd }) -join "`n"
        $debLowerWarns | Should -Not -Match "have no effect under -Mode"
    }

    It "L1-r2 SEC-019 & BUG-081: multi-word WifiInfo SSID, JSON bare token, NAT64/port IPv4-embedded IPv6, UTF-8 XML XmlDocument.Load, and valid redacted doctor-report.json" {
        $rawText = 'mWifiInfo SSID: Ivan Home 5G, BSSID: aa:bb:cc:dd:ee:ff | SSID: Ivan''s iPhone, BSSID: 11:22:33:44:55:66 | SSID: HomeNet 55,354968,86,087314 | lat="55.354968" lon="86.087314" mLatitude=''55,354968'' mLongitude=''86,087314'' | {"token": "tok_secret_987654", "apikey": "ak_999"} | 64:ff9b::203.0.113.33 | 2001:db8::ffff:198.51.100.128 | ::ffff:203.0.113.12:5555 | <node password="false" text="secret=abc" />'
        $clean = Protect-DiagTextPii -Text $rawText -Serial "YT_S19"
        $clean | Should -Not -Match "Ivan|Home 5G|iPhone|HomeNet|55\.354968|86\.087314|55,354968|86,087314|354968|087314|tok_secret_987654|ak_999|203\.0\.113|198\.51\.100|aa:bb:cc:dd:ee:ff|11:22:33:44:55:66"
        $clean | Should -Match 'SSID:\s*\[REDACTED_SSID\]'
        $clean | Should -Match 'lat="\[REDACTED_GPS\]"\s+lon="\[REDACTED_GPS\]"'
        $clean | Should -Match "mLatitude='\[REDACTED_GPS\]'\s+mLongitude='\[REDACTED_GPS\]'"
        $clean | Should -Match '"token":\s*"\[REDACTED_TOKEN\]"'
        $clean | Should -Match '"apikey":\s*"\[REDACTED_TOKEN\]"'
        $clean | Should -Match '\[REDACTED_IPV6\]:5555'
        $clean | Should -Match 'password="false"'

        # L1-r4 SEC-019 & BUG-081: positive-signed GPS before phone, wifi_ssid KV/quoted, Protect-DiagXmlPii attribute-name dispatch, and raw XML quote preservation
        $posGpsAndWifi = 'Location[gps +55.354968,86.087314 hAcc=5] | +55.354968,86.087314 | wifi_ssid=MyHomeNet_5G | wifi_ssid="QuotedHome_5G"'
        $posClean = Protect-DiagTextPii -Text $posGpsAndWifi -Serial "YT_POS"
        $posClean | Should -Not -Match '55\.354968|86\.087314|MyHomeNet_5G|QuotedHome_5G|REDACTED_PHONE'
        $posClean | Should -Match 'Location\[gps \[REDACTED_GPS\] hAcc=5\]'
        $posClean | Should -Match 'wifi_ssid=\[REDACTED_SSID\]'
        $posClean | Should -Match 'wifi_ssid="\[REDACTED_SSID\]"'

        $rawXmlAttrAttack = '<hierarchy><node ro.serialno="SER_RAW_9" phone="+7-913-555-01-99" description="Secret Track" queueTitle="Secret Mix" lat="55.354968" lon="86.087314" ssid="HomeNet_5G" token="sk_secret_123" password="false" /></hierarchy>'
        $textRedactedXml = Protect-DiagTextPii -Text $rawXmlAttrAttack -Serial "YT_RAW"
        $textRedactedXml | Should -Not -Match 'SER_RAW_9|555-01-99|Secret Track|Secret Mix|55\.354968|86\.087314|HomeNet_5G|sk_secret_123'
        { [void]([xml]$textRedactedXml) } | Should -Not -Throw

        $xmlAttrOut = Protect-DiagXmlPii -XmlText ('<?xml version="1.0" encoding="UTF-8"?>' + $rawXmlAttrAttack) -Serial "YT_RAW"
        $xmlAttrOut | Should -Not -Match 'SER_RAW_9|555-01-99|Secret Track|Secret Mix|55\.354968|86\.087314|HomeNet_5G|sk_secret_123'
        $xmlAttrDoc = [xml]$xmlAttrOut
        $xmlAttrDoc.DocumentElement.FirstChild.GetAttribute("password") | Should -Be "false"
        $xmlAttrDoc.DocumentElement.FirstChild.GetAttribute("ssid") | Should -Be "[REDACTED_SSID]"
        $xmlAttrDoc.DocumentElement.FirstChild.GetAttribute("description") | Should -Be "[REDACTED_MEDIA]"
        $xmlAttrDoc.DocumentElement.FirstChild.GetAttribute("token") | Should -Be "[REDACTED_TOKEN]"
        $xmlAttrDoc.DocumentElement.FirstChild.GetAttribute("lat") | Should -Be "[REDACTED_GPS]"
        $xmlAttrDoc.DocumentElement.FirstChild.GetAttribute("phone") | Should -Be "[REDACTED_PHONE]"
        $xmlAttrDoc.DocumentElement.FirstChild.GetAttribute("ro.serialno") | Should -Be "[REDACTED_SERIAL]"

        # Protect-DiagXmlPii writes UTF-8 declaration matching Save-Utf8File bytes so XmlDocument.Load succeeds on disk
        $xmlIn = '<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0"><node text="SSID: Keenetic Home 5G, BSSID: 11:22:33:44:55:66" password="false" /></hierarchy>'
        $xmlOut = Protect-DiagXmlPii -XmlText $xmlIn -Serial "YT_XML"
        $xmlOut | Should -Match 'encoding="utf-8"'
        $xmlOut | Should -Not -Match 'encoding="utf-16"'
        $xmlOut | Should -Not -Match 'Keenetic|Home 5G|11:22:33'
        $xmlOut | Should -Match 'password="false"'
        $xmlPath = Join-Path $TestDrive "l1r2-redacted.xml"
        Save-Utf8File -Path $xmlPath -Content $xmlOut
        $loadedDoc = New-Object System.Xml.XmlDocument
        { $loadedDoc.Load($xmlPath) } | Should -Not -Throw
        $loadedDoc.DocumentElement.FirstChild.GetAttribute("password") | Should -Be "false"

        # -DoctorOnly -Json -Redact redacts string fields BEFORE ConvertTo-Json so doctor-report.json parses cleanly
        $hCodeJson = @'
function Invoke-Adb {
    param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "getprop ro.product.model") { return [PSCustomObject]@{ ExitCode = 0; StdOut = 'YT5760B ssid="MyNet Home"' + "`n"; StdErr = ""; Combined = ""; Lines = @('YT5760B ssid="MyNet Home"'); StreamDrainTimedOut = $false } }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
}
'@
        $hJson = Get-L1Harness -HarnessRoot (Join-Path $TestDrive "l1r2-json") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_JSON99" -HandlerCode $hCodeJson
        & $hJson.ScriptPath -Serial "YT_JSON99" -DoctorOnly -Json -Redact
        $jsonDir = @(Get-ChildItem -LiteralPath $hJson.LogsDir -Directory)[0].FullName
        $jsonRaw = Get-Content -LiteralPath (Join-Path $jsonDir "doctor-report.json") -Raw -Encoding UTF8
        $jsonRaw | Should -Not -Match "MyNet|YT_JSON99"
        $parsedJson = $jsonRaw | ConvertFrom-Json
        $parsedJson.schemaVersion | Should -Be 1
        $parsedJson.redacted | Should -BeTrue
    }

    It "L1-r2 FEAT-004, HW-002, BUG-075, SEC-018 & PROTO-016: dexopt stanza isolation, YT5760B regression checks, mResumed=false no-fallback, 512-char IME cap, UNC JAVA_HOME, symlink-safe MBTiles probe" {
        # 1. FEAT-004 multi-package dexopt isolation + boot_xyapkstart=1 + bt_pair_ssp_auto=1 + non-launcher HOME
        $banner = [PSCustomObject]@{ Model = "YT5760B"; BuildId = "B1"; PropSdk = "29"; PackageMgrSdk = "28"; VndkVersion = "28"; LowRam = "false"; SpoofDetected = $false }
        $multiDexopt = "[com.android.settings]`n  arm64: [status=speed-profile] [reason=install]`n[tools.hulauncher]`n  arm64: [status=quicken] [reason=first-boot]`n[com.android.systemui]`n  arm64: [status=speed-profile] [reason=boot]"
        $resDoc = Invoke-DoctorCheckEvaluation -Banner $banner -PackageDump "" -WriteSettingsAppOp "" -EnabledListeners "" -NotificationDump "" -ServicesDump "" -LocationDump "" -MbtilesProbe "EXT_EXISTS=1 EXT_SYMLINK=0 EXT_BYTES=   1048576 EXT_WAL=0 EXT_HDR_HEX=0101 FREE_KB=524288 EMB_EXISTS=1" -BluetoothLines @("  enabled: true", "  Bonded devices:", "    AA:BB:CC:DD:EE:FF Vgate iCar Pro BLE") -BtPairSspAuto "1" -BootXyapkStart "1" -HomeResolver "com.xyauto.launcher/.Main" -DexoptDump $multiDexopt
        $c1 = $resDoc | Where-Object { $_.Id -eq 1 }
        $c1.Status | Should -Be "WARN"
        $c1.Summary | Should -Match "art!=speed-profile"
        $c1.Summary | Should -Match "boot_xyapkstart=1"
        $c1.Summary | Should -Match "home=com\.xyauto\.launcher/\.Main"
        $c1.FixHint | Should -Match "compile -m speed-profile"
        $c1.FixHint | Should -Match "boot_xyapkstart 0"
        $c1.FixHint | Should -Match "set-home-activity"
        $c6 = $resDoc | Where-Object { $_.Id -eq 6 }
        $c6.Status | Should -Be "PASS" -Because "whitespace-padded EXT_BYTES=   1048576 must parse cleanly as 1 MiB"
        $c7 = $resDoc | Where-Object { $_.Id -eq 7 }
        $c7.Status | Should -Be "WARN"
        $c7.Summary | Should -Match "bt_pair_ssp_auto=1"
        $c7.FixHint | Should -Match "bt_pair_ssp_auto 0"

        # 2. HW-002: MainActivity mResumed=false followed by another resumed activity must fail closed (NO XML fallback)
        $fgDir = Join-Path $TestDrive "l1r2-hw002"
        [System.IO.Directory]::CreateDirectory($fgDir) | Out-Null
        $xmlFile = Join-Path $fgDir "window_dump.xml"
        Save-Utf8File -Path $xmlFile -Content '<hierarchy><node package="tools.hulauncher" /></hierarchy>'
        $topCrash = Join-Path $fgDir "top-crash.txt"
        Save-Utf8File -Path $topCrash -Content "TASK tools.hulauncher id=1`n  ACTIVITY tools.hulauncher/.MainActivity 111 pid=100`n    mResumed=false`n  ACTIVITY com.android.systemui/.CrashDialog 222 pid=200`n    mResumed=true`n"
        (Test-LauncherForegroundVerified -ActivityTopPath $topCrash -UiXmlPath $xmlFile) | Should -BeFalse
        $topPausedOnly = Join-Path $fgDir "top-paused.txt"
        Save-Utf8File -Path $topPausedOnly -Content "  ACTIVITY tools.hulauncher/.MainActivity 111 pid=100`n    mResumed=false`n"
        (Test-LauncherForegroundVerified -ActivityTopPath $topPausedOnly -UiXmlPath $xmlFile) | Should -BeFalse
        $topOkStack = Join-Path $fgDir "top-ok.txt"
        Save-Utf8File -Path $topOkStack -Content "  ACTIVITY com.android.launcher/.FallbackHome 111 pid=50`n    mResumed=false`n  ACTIVITY tools.hulauncher/.MainActivity 222 pid=100`n    mResumed=true`n"
        (Test-LauncherForegroundVerified -ActivityTopPath $topOkStack -UiXmlPath $xmlFile) | Should -BeTrue

        # 3. BUG-075: Test-SafeRollbackEnabledImeList enforces 512-char cap matching debloat-rollback.ps1
        $longImes = (@(1..20 | ForEach-Object { "com.example.ime$_/.LatinIME" }) -join ":")
        $longImes.Length | Should -BeGreaterThan 512
        (Test-SafeRollbackEnabledImeList -Value $longImes) | Should -BeFalse

        # 4. SEC-018: JAVA_HOME UNC path is validated BEFORE Test-Path in ApkSignerVerify.ps1
        $apkVerifySrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "lib\ApkSignerVerify.ps1") -Raw -Encoding UTF8
        $apkVerifySrc | Should -Match '\$validatedCandJava\s*=\s*&\s*\$validateStrictLocalPath\s+\$candJava[\s\S]{0,120}Test-Path\s+-LiteralPath\s+\$validatedCandJava'

        # 5. PROTO-016 / BUG-082: 04-diag MBTiles probe skips wc/dd when SYM=1 and strips wc -c whitespace
        $diagSrc = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1") -Raw -Encoding UTF8
        $diagSrc | Should -Match 'if \[ ""`\$SYM"" = ""1"" \]; then echo -n ""EXT_EXISTS=1 EXT_SYMLINK=1'
        $diagSrc | Should -Match 'wc -c < ""`\$EXT"" 2>/dev/null \| tr -d '' \\t\\r\\n'''
    }
}
