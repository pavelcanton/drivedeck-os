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
