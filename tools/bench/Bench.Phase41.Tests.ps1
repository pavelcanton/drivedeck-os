<#
.SYNOPSIS
    Phase 4.1 contract, security, hardening, and map-builder offline Pester 6.2.0 test suite
    (BUG-004, SEC-003, SEC-004, BUG-008, BUG-009, BUG-010, BUG-011, SEC-005, BUG-037,
    BUG-038, BUG-041, HW-007, PROTO-021).
.EXAMPLE
    Invoke-Pester .\tools\bench\Bench.Phase41.Tests.ps1 -Output Detailed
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

    function Get-Phase41MockResult {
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

    function Get-Phase41Harness {
        param(
            [Parameter(Mandatory = $true)][string]$HarnessRoot,
            [Parameter(Mandatory = $true)][string]$ScriptName,
            [Parameter(Mandatory = $true)][string]$DeviceSerial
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
function Find-AdbExecutable { param([string]`$BenchDir = `$PSScriptRoot) `$null = `$BenchDir; Add-HarnessTranscript -Kind "find_adb" -Command "find"; return "mock-adb.exe" }
function Resolve-AdbDevice { param([string]`$AdbPath, [string]`$Serial = "") `$null = `$AdbPath; Add-HarnessTranscript -Kind "resolve" -Command `$Serial; if (-not [string]::IsNullOrWhiteSpace(`$Serial)) { return `$Serial.Trim() }; return `$script:HarnessSerial }
function Show-PieSpoofBanner { param([string]`$AdbPath, [string]`$Serial, [string]`$OutputFile = "", [switch]`$SkipTargetAssert) `$null = `$AdbPath, `$SkipTargetAssert; Add-HarnessTranscript -Kind "banner" -Command `$Serial; if (-not [string]::IsNullOrWhiteSpace(`$OutputFile)) { Save-Utf8File -Path `$OutputFile -Content "banner``n" }; return [PSCustomObject]@{ Serial = `$Serial; Model = "YT5760B"; BuildId = "PPR1"; Release = "10"; PropSdk = "29"; VndkVersion = "28"; LowRam = "true"; PackageMgrSdk = "28"; SpoofDetected = `$true } }
function Add-HarnessTranscript { param([string]`$Kind, [string]`$Command) `$rec = [PSCustomObject]@{ kind = `$Kind; cmd = `$Command } | ConvertTo-Json -Compress; [System.IO.File]::AppendAllText(`$script:HarnessTranscriptPath, (`$rec + "`n"), (New-Object System.Text.UTF8Encoding(`$false))) }
function Invoke-Adb { param([string]`$AdbPath, [string]`$Serial = "", [string[]]`$Arguments, [int]`$TimeoutSec = 120, [switch]`$AllowNonZero) `$null = `$AdbPath, `$Serial, `$TimeoutSec, `$AllowNonZero; Add-HarnessTranscript -Kind "adb" -Command (`$Arguments -join " "); return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
function Invoke-AdbShell { param([string]`$AdbPath, [string]`$Serial, [string]`$Command, [int]`$TimeoutSec = 120, [switch]`$AllowNonZero) `$null = `$AdbPath, `$Serial, `$TimeoutSec, `$AllowNonZero; Add-HarnessTranscript -Kind "shell" -Command `$Command; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @() } }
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

    function Get-FakeJdkDirectory {
        param(
            [Parameter(Mandatory = $true)][string]$JdkDir,
            [Parameter(Mandatory = $true)][string]$VersionLine
        )
        $binDir = Join-Path $JdkDir "bin"
        [System.IO.Directory]::CreateDirectory($binDir) | Out-Null
        $javaExe = Join-Path $binDir "java.exe"
        $javacExe = Join-Path $binDir "javac.exe"
        $escapedLine = $VersionLine.Replace('\', '\\').Replace('"', '\"')
        $typeName = "FakeJavaStub_" + [System.Guid]::NewGuid().ToString("N")
        $csCode = @"
using System;
public static class $typeName {
    public static int Main(string[] args) {
        Console.Error.WriteLine("$escapedLine");
        return 0;
    }
}
"@
        Add-Type -TypeDefinition $csCode -OutputType ConsoleApplication -OutputAssembly $javaExe
        Save-Utf8File -Path $javacExe -Content "stub-javac"
        return $JdkDir
    }
}

Describe "BUG-004: [CmdletBinding(SupportsShouldProcess)] on all 5 PowerShell CLI scripts" {
    It "declares CmdletBinding and SupportsShouldProcess on build.ps1 and 01..04 bench scripts, rejects typos, and honors -WhatIf" {
        $cliScripts = @(
            (Join-Path $script:RepoRootDir "build.ps1"),
            (Join-Path $script:BenchRootDir "01-backup.ps1"),
            (Join-Path $script:BenchRootDir "02-install-and-smoke.ps1"),
            (Join-Path $script:BenchRootDir "03-debloat.ps1"),
            (Join-Path $script:BenchRootDir "04-diag-and-hotfix.ps1")
        )
        foreach ($scriptPath in $cliScripts) {
            $cmdInfo = Get-Command -Name $scriptPath -ErrorAction Stop
            $meta = New-Object System.Management.Automation.CommandMetadata ($cmdInfo)
            $hasCmdletBinding = @($cmdInfo.ScriptBlock.Attributes | Where-Object { $_ -is [System.Management.Automation.CmdletBindingAttribute] }).Count -gt 0
            $hasCmdletBinding | Should -BeTrue -Because ("{0} must declare [CmdletBinding()]" -f (Split-Path -Leaf $scriptPath))
            $meta.SupportsShouldProcess | Should -BeTrue -Because ("{0} must declare SupportsShouldProcess" -f (Split-Path -Leaf $scriptPath))
            { & $scriptPath -UnknownBogusFlagXYZ } | Should -Throw "*UnknownBogusFlagXYZ*" -Because ("{0} must strictly reject unrecognized flags" -f (Split-Path -Leaf $scriptPath))
        }

        # Verify -WhatIf on build.ps1 performs 0 disk mutations
        $whatIfBuildDir = Join-Path $TestDrive "whatif-build"
        [System.IO.Directory]::CreateDirectory($whatIfBuildDir) | Out-Null
        $buildCopy = Join-Path $whatIfBuildDir "build.ps1"
        Copy-Item -LiteralPath (Join-Path $script:RepoRootDir "build.ps1") -Destination $buildCopy -Force
        & $buildCopy -WhatIf *>&1 | Out-Null
        Test-Path -LiteralPath (Join-Path $whatIfBuildDir "out") | Should -BeFalse

        # Verify -WhatIf on all 4 bench scripts performs 0 ADB calls and 0 disk writes, and POSIX --help / positional typos fail closed
        foreach ($benchName in @("01-backup.ps1", "02-install-and-smoke.ps1", "03-debloat.ps1", "04-diag-and-hotfix.ps1")) {
            $h = Get-Phase41Harness -HarnessRoot (Join-Path $TestDrive ("whatif-" + $benchName)) -ScriptName $benchName -DeviceSerial "YT_WHATIF"
            $bMeta = New-Object System.Management.Automation.CommandMetadata ((Get-Command -Name $h.ScriptPath -ErrorAction Stop))
            $bMeta.PositionalBinding | Should -BeFalse -Because ("{0} must set PositionalBinding = `$false so POSIX --help cannot bind to `$Serial/`$Tag" -f $benchName)

            { & $h.ScriptPath --help } | Should -Throw -ErrorId "*PositionalParameterNotFound*" -Because ("{0} --help must fail at parameter binding" -f $benchName)
            { & $h.ScriptPath -Serial "YT_WHATIF" --help } | Should -Throw -ErrorId "*PositionalParameterNotFound*" -Because ("{0} -Serial YT_WHATIF --help must fail at parameter binding" -f $benchName)
            Test-Path -LiteralPath $h.TranscriptPath | Should -BeFalse -Because ("{0} --help must not invoke ADB" -f $benchName)
            @(Get-ChildItem -LiteralPath $h.BackupsDir -ErrorAction SilentlyContinue) | Should -HaveCount 0
            @(Get-ChildItem -LiteralPath $h.LogsDir -ErrorAction SilentlyContinue) | Should -HaveCount 0

            if ($benchName -eq "03-debloat.ps1") {
                & $h.ScriptPath -Serial "YT_WHATIF" -Mode ApplySafe -ApplySafeSettings -WhatIf *>&1 | Out-Null
            } else {
                & $h.ScriptPath -Serial "YT_WHATIF" -WhatIf *>&1 | Out-Null
            }
            Test-Path -LiteralPath $h.TranscriptPath | Should -BeFalse -Because ("{0} -WhatIf must not invoke ADB" -f $benchName)
            @(Get-ChildItem -LiteralPath $h.BackupsDir -ErrorAction SilentlyContinue) | Should -HaveCount 0
            @(Get-ChildItem -LiteralPath $h.LogsDir -ErrorAction SilentlyContinue) | Should -HaveCount 0
        }
        $buildMeta = New-Object System.Management.Automation.CommandMetadata ((Get-Command -Name (Join-Path $script:RepoRootDir "build.ps1") -ErrorAction Stop))
        $buildMeta.PositionalBinding | Should -BeFalse -Because "build.ps1 must set PositionalBinding = `$false"
        { & (Join-Path $script:RepoRootDir "build.ps1") --help } | Should -Throw -ErrorId "*PositionalParameterNotFound*"
    }
}

Describe "SEC-003: Test-SafeBuildPath and Assert-SafeLocalFilePath mixed-slash/quoted/DOS-device hardening" {
    It "rejects mixed-slash UNC, inner-quoted-whitespace UNC, device namespaces, and DOS device names while allowing valid local paths" {
        $badPaths = @(
            '/\evil.invalid\share\jdk',
            '\/evil.invalid\share\jdk',
            ' " \\evil.invalid\share\jdk " ',
            ' " /\evil.invalid/share/jdk " ',
            'C:\temp\NUL',
            'C:\temp\CON.txt',
            'C:\temp\COM1.log',
            'C:\temp\LPT9',
            'C:\temp\aux .dat',
            '\\?\C:\Windows\System32',
            '/\.\NUL'
        )
        foreach ($bad in $badPaths) {
            Test-SafeBuildPath -Path $bad | Should -BeFalse -Because ("Test-SafeBuildPath must reject '{0}'" -f $bad)
            { Assert-SafeLocalFilePath -Path $bad } | Should -Throw "*Unsafe local file path*" -Because ("Assert-SafeLocalFilePath must reject '{0}'" -f $bad)
        }

        $validDir = Join-Path $TestDrive "sec003-valid-dir"
        [System.IO.Directory]::CreateDirectory($validDir) | Out-Null
        Test-SafeBuildPath -Path $validDir | Should -BeTrue
        Test-SafeBuildPath -Path ('"' + $validDir + '"') | Should -BeTrue
        Test-SafeBuildPath -Path ".\app\build.gradle.kts" | Should -BeTrue

        # Guard-before-IO regression: Get-BenchJavaPropertiesValue must reject DOS/UNC paths before Test-Path
        { Get-BenchJavaPropertiesValue -FilePath 'C:\temp\NUL' -Key 'sdk.dir' } | Should -Throw "*Unsafe local file path*"
        { Get-BenchJavaPropertiesValue -FilePath '\\evil.invalid\share\local.properties' -Key 'sdk.dir' } | Should -Throw "*Unsafe local file path*"
        { Get-BenchJavaPropertiesValue -FilePath '/\evil.invalid\share\local.properties' -Key 'sdk.dir' } | Should -Throw "*Unsafe local file path*"
        { Resolve-BenchFilePath -InputPath 'local.properties' -BenchDir '\\evil.invalid\share' } | Should -Throw "*Unsafe local file path*"
    }
}

Describe "SEC-004: Assert-ApkSignerCertPin strict V1+V2+V3 and single-signer enforcement" {
    It "requires Verified v1=true, v2=true, v3=true, Number of signers: 1, and exact pinned Signer #1 with zero additional signers" {
        $pinA = "a" * 64
        $pinB = "b" * 64
        $validOutput = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA)
        ) -join "`n"

        Assert-ApkSignerCertPin -VerifyOutput $validOutput -ExpectedSha256 $pinA | Should -Be $pinA

        $v1Only = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): false",
            "Verified using v3 scheme (APK Signature Scheme v3): false",
            "Number of signers: 1",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA)
        ) -join "`n"
        { Assert-ApkSignerCertPin -VerifyOutput $v1Only -ExpectedSha256 $pinA } | Should -Throw

        $missingV3 = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Number of signers: 1",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA)
        ) -join "`n"
        { Assert-ApkSignerCertPin -VerifyOutput $missingV3 -ExpectedSha256 $pinA } | Should -Throw

        $missingSignerCount = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA)
        ) -join "`n"
        { Assert-ApkSignerCertPin -VerifyOutput $missingSignerCount -ExpectedSha256 $pinA } | Should -Throw

        $twoSigners = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 2",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA),
            ("Signer #2 certificate SHA-256 digest: {0}" -f $pinB)
        ) -join "`n"
        { Assert-ApkSignerCertPin -VerifyOutput $twoSigners -ExpectedSha256 $pinA } | Should -Throw

        $sneakySecondSigner = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA),
            ("Signer #2 certificate SHA-256 digest: {0}" -f $pinB)
        ) -join "`n"
        { Assert-ApkSignerCertPin -VerifyOutput $sneakySecondSigner -ExpectedSha256 $pinA } | Should -Throw

        # X.509 certificate DN newline-spoof regression (V1-only APK spoofing v2/v3=true inside CN)
        $dnNewlineSpoof = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): false",
            "Verified using v3 scheme (APK Signature Scheme v3): false",
            "Number of signers: 1",
            "Signer #1 certificate DN: CN=Evil",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA)
        ) -join "`n"
        { Assert-ApkSignerCertPin -VerifyOutput $dnNewlineSpoof -ExpectedSha256 $pinA } | Should -Throw
        { Assert-ApkSignerCertPin -VerifyOutput $dnNewlineSpoof -ExpectedSha256 "" } | Should -Throw

        $doesNotVerifySpoof = @(
            "DOES NOT VERIFY",
            "ERROR: Missing META-INF/MANIFEST.MF",
            "Signer #1 certificate DN: CN=Evil",
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA)
        ) -join "`n"
        { Assert-ApkSignerCertPin -VerifyOutput $doesNotVerifySpoof -ExpectedSha256 $pinA } | Should -Throw

        # Pre-DN header cutoff regression (SAB-R1-09): no explicit 'DOES NOT VERIFY' or ': false' line;
        # attacker spoofs Verifies + v1/v2/v3 + Number of signers strictly inside multi-line Signer #1 DN before SHA-256 digest.
        $dnHeaderInjection = @(
            "Signer #1 certificate DN: CN=Evil",
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA)
        ) -join "`n"
        { Assert-ApkSignerCertPin -VerifyOutput $dnHeaderInjection -ExpectedSha256 $pinA } | Should -Throw "*pre-DN header*"
    }
}

Describe "BUG-008: build.ps1 out/ staging Test-SafeBuildPath, TmpOutApk verify/hash, and partial-failure rollback" {
    It "validates out/ paths, verifies TmpOutApk directly, and rolls back launcher.apk when promoting apk-sha256.txt fails" {
        $buildRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "build.ps1") -Raw -Encoding UTF8
        $buildRaw | Should -Match 'Test-SafeBuildPath\s+-Path\s+\$OutDir'
        $buildRaw | Should -Match 'Test-SafeBuildPath\s+-Path\s+\$OutApk'
        $buildRaw | Should -Match 'Test-SafeBuildPath\s+-Path\s+\$HashFile'
        $buildRaw | Should -Match 'Invoke-ApkSignatureVerification[^\r\n]*\$TmpOutApk|Invoke-DriveDeckApkSignatureVerification[^\r\n]*\$TmpOutApk|apksigner.*\$TmpOutApk|--print-certs\s+\$TmpOutApk'

        $pubCmd = Get-Command Publish-StagedBuildArtifacts -ErrorAction SilentlyContinue
        $null -ne $pubCmd | Should -BeTrue -Because "build.ps1 must expose testable Publish-StagedBuildArtifacts staging helper"

        # 1. Happy path atomic publish
        $stageDir = Join-Path $TestDrive "bug008-stage"
        [System.IO.Directory]::CreateDirectory($stageDir) | Out-Null
        $outApk = Join-Path $stageDir "launcher.apk"
        $hashFile = Join-Path $stageDir "apk-sha256.txt"
        $tmpApk1 = Join-Path $stageDir "launcher.apk.1.tmp"
        $tmpHash1 = Join-Path $stageDir "apk-sha256.txt.1.tmp"
        Save-Utf8File -Path $tmpApk1 -Content "OLD_APK_BYTES_V1"
        Save-Utf8File -Path $tmpHash1 -Content "oldhash1  launcher.apk`n"
        Publish-StagedBuildArtifacts -OutDir $stageDir -TmpOutApk $tmpApk1 -OutApk $outApk -TmpHashFile $tmpHash1 -HashFile $hashFile
        [System.IO.File]::ReadAllText($outApk) | Should -BeExactly "OLD_APK_BYTES_V1"
        [System.IO.File]::ReadAllText($hashFile) | Should -BeExactly "oldhash1  launcher.apk`n"

        # 2. Real OS lock on apk-sha256.txt forces hash promotion IOException and restores prior launcher.apk byte-for-byte
        $tmpApk2 = Join-Path $stageDir "launcher.apk.2.tmp"
        $tmpHash2 = Join-Path $stageDir "apk-sha256.txt.2.tmp"
        Save-Utf8File -Path $tmpApk2 -Content "NEW_APK_BYTES_V2"
        Save-Utf8File -Path $tmpHash2 -Content "newhash2  launcher.apk`n"
        $lockStream = [System.IO.File]::Open($hashFile, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
        try {
            { Publish-StagedBuildArtifacts -OutDir $stageDir -TmpOutApk $tmpApk2 -OutApk $outApk -TmpHashFile $tmpHash2 -HashFile $hashFile } | Should -Throw
        } finally {
            $lockStream.Dispose()
        }
        [System.IO.File]::ReadAllText($outApk) | Should -BeExactly "OLD_APK_BYTES_V1"
        [System.IO.File]::ReadAllText($hashFile) | Should -BeExactly "oldhash1  launcher.apk`n"

        # 3. Partial failure with no prior launcher.apk removes newly promoted orphan APK
        $freshDir = Join-Path $TestDrive "bug008-fresh"
        [System.IO.Directory]::CreateDirectory($freshDir) | Out-Null
        $freshApk = Join-Path $freshDir "launcher.apk"
        $freshHash = Join-Path $freshDir "apk-sha256.txt"
        $tmpFreshApk = Join-Path $freshDir "launcher.apk.3.tmp"
        $tmpFreshHash = Join-Path $freshDir "apk-sha256.txt.3.tmp"
        Save-Utf8File -Path $freshHash -Content "stale-hash`n"
        Save-Utf8File -Path $tmpFreshApk -Content "ORPHAN_APK_V3"
        Save-Utf8File -Path $tmpFreshHash -Content "hash3  launcher.apk`n"
        $freshLock = [System.IO.File]::Open($freshHash, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
        try {
            { Publish-StagedBuildArtifacts -OutDir $freshDir -TmpOutApk $tmpFreshApk -OutApk $freshApk -TmpHashFile $tmpFreshHash -HashFile $freshHash } | Should -Throw
        } finally {
            $freshLock.Dispose()
        }
        Test-Path -LiteralPath $freshApk | Should -BeFalse
    }
}

Describe "BUG-009: DRIVEDECK_EXPECTED_CERT_SHA256 docs, local.properties support, and actionable mismatch error" {
    It "documents DRIVEDECK_EXPECTED_CERT_SHA256 + keytool, supports local.properties pin, and includes guidance on mismatch" {
        foreach ($docRel in @("README.md", "README.en.md", "local.properties.example")) {
            $docText = Get-Content -LiteralPath (Join-Path $script:RepoRootDir $docRel) -Raw -Encoding UTF8
            $docText | Should -Match 'DRIVEDECK_EXPECTED_CERT_SHA256' -Because ("{0} must document DRIVEDECK_EXPECTED_CERT_SHA256" -f $docRel)
            $docText | Should -Match 'keytool\s+-list' -Because ("{0} must include exact keytool command" -f $docRel)
        }

        $pinA = "a" * 64
        $pinB = "b" * 64
        $sampleOut = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            ("Signer #1 certificate SHA-256 digest: {0}" -f $pinA)
        ) -join "`n"
        $mismatchMsg = ""
        try {
            [void](Assert-ApkSignerCertPin -VerifyOutput $sampleOut -ExpectedSha256 $pinB)
        } catch {
            $mismatchMsg = $_.Exception.Message
        }
        $mismatchMsg | Should -Match 'DRIVEDECK_EXPECTED_CERT_SHA256'
        $mismatchMsg | Should -Match 'keytool\s+-list'

        $pinCmd = Get-Command Get-EffectiveExpectedCertSha256 -ErrorAction Stop
        $pinCmd.Parameters.ContainsKey("Root") | Should -BeTrue -Because "Get-EffectiveExpectedCertSha256 should support reading DRIVEDECK_EXPECTED_CERT_SHA256 from local.properties"
        $pinRepo = Join-Path $TestDrive "bug009-repo"
        [System.IO.Directory]::CreateDirectory($pinRepo) | Out-Null
        Save-Utf8File -Path (Join-Path $pinRepo "local.properties") -Content ("DRIVEDECK_EXPECTED_CERT_SHA256={0}`n" -f $pinB)
        Get-EffectiveExpectedCertSha256 -EnvOverride "" -Root $pinRepo | Should -Be $pinB
        Get-EffectiveExpectedCertSha256 -EnvOverride $pinA -Root $pinRepo | Should -Be $pinA
        Get-EffectiveExpectedCertSha256 -EnvOverride "" -Root (Join-Path $TestDrive "bug009-empty") | Should -Be "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"
    }
}

Describe "BUG-010: CI fail-closed empty-glob checks, .gitignore .jdk/, and doc/script reconciliation" {
    It "enforces non-empty CI globs, ignores .jdk/, and reconciles ARCHITECTURE/BENCH/map-builder drift" {
        $gitignore = Get-Content -LiteralPath (Join-Path $script:RepoRootDir ".gitignore") -Raw -Encoding UTF8
        $gitignore | Should -Match '(?m)^\.jdk/\s*$'

        $ciYml = Get-Content -LiteralPath (Join-Path $script:RepoRootDir ".github\workflows\ci.yml") -Raw -Encoding UTF8
        $ciYml | Should -Match 'tools\\bench\\\*\.ps1'
        $ciYml | Should -Match 'Bench\*\.Tests\.ps1'
        $ciYml | Should -Match '\$benchScripts\.Count\s*-eq\s*0|\$scriptPaths\.Count\s*-lt\s*2'
        $ciYml | Should -Match '\$testPaths\.Count\s*-eq\s*0'

        $archDoc = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "docs\ARCHITECTURE.md") -Raw -Encoding UTF8
        $archDoc | Should -Match 'QuickActionKind.*14'
        $archDoc | Should -Not -Match 'QuickActionKind.*12'
        $archDoc | Should -Not -Match '(?m)jacocoPureJvmBranchCheck\s+lintRelease.*build\.ps1'

        $benchDoc = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "docs\BENCH_AND_DEBLOAT.md") -Raw -Encoding UTF8
        $benchDoc | Should -Not -Match 'lacetti-drive-os'
        $benchDoc | Should -Match 'local\.properties'

        $mjsRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "scripts\build_siberia_mbtiles.mjs") -Raw -Encoding UTF8
        $mjsRaw | Should -Not -Match '\.\./launcher-apk'
        $mjsRaw | Should -Not -Match 'Lacetti Drive OS'
    }
}

Describe "BUG-011: build.ps1 Find-Jdk17 numeric version sort, 17-ea/17-internal, and last sdk.dir" {
    It "sorts JDK 17 versions numerically descending, accepts 17-ea/17-internal, and honors last sdk.dir in local.properties" {
        $fakeProg = Join-Path $TestDrive "bug011-progfiles"
        $adoptium = Join-Path $fakeProg "Eclipse Adoptium"
        $jdkOld = Get-FakeJdkDirectory -JdkDir (Join-Path $adoptium "jdk-17.0.9+9-hotspot") -VersionLine 'openjdk version "17.0.9" 2023-10-17'
        $jdkNew = Get-FakeJdkDirectory -JdkDir (Join-Path $adoptium "jdk-17.0.14+7-hotspot") -VersionLine 'openjdk version "17.0.14" 2025-01-21'
        $jdkEa = Get-FakeJdkDirectory -JdkDir (Join-Path $TestDrive "bug011-ea\jdk-17-ea") -VersionLine 'openjdk version "17-ea" 2021-09-14'
        $jdkInternal = Get-FakeJdkDirectory -JdkDir (Join-Path $TestDrive "bug011-int\jdk-17-internal") -VersionLine 'openjdk version "17-internal" 2021-09-14'
        $jdk170 = Get-FakeJdkDirectory -JdkDir (Join-Path $TestDrive "bug011-bad\jdk-170") -VersionLine 'openjdk version "170.0.1" 2099-01-01'

        Test-IsJdk17 -JdkDir $jdkEa | Should -BeTrue
        Test-IsJdk17 -JdkDir $jdkInternal | Should -BeTrue
        Test-IsJdk17 -JdkDir $jdk170 | Should -BeFalse

        $origDrivedeckJdk = $env:DRIVEDECK_JDK17_HOME
        $origJavaHome = $env:JAVA_HOME
        $origProgFiles = $env:ProgramFiles
        $origLocalApp = $env:LOCALAPPDATA
        try {
            $env:DRIVEDECK_JDK17_HOME = ""
            $env:JAVA_HOME = ""
            $env:ProgramFiles = $fakeProg
            $env:LOCALAPPDATA = Join-Path $TestDrive "bug011-empty-local"
            $emptyRoot = Join-Path $TestDrive "bug011-empty-repo"
            [System.IO.Directory]::CreateDirectory($emptyRoot) | Out-Null
            $pickedJdk = Find-Jdk17 -Root $emptyRoot
            $pickedJdk | Should -Be ([System.IO.Path]::GetFullPath($jdkNew))
            $pickedJdk | Should -Not -Be ([System.IO.Path]::GetFullPath($jdkOld))
        } finally {
            $env:DRIVEDECK_JDK17_HOME = $origDrivedeckJdk
            $env:JAVA_HOME = $origJavaHome
            $env:ProgramFiles = $origProgFiles
            $env:LOCALAPPDATA = $origLocalApp
        }

        # Duplicate sdk.dir in local.properties: last assignment wins (even if first has higher build-tools version)
        $dupRepo = Join-Path $TestDrive "bug011-dupsdk-repo"
        $sdkFirst = Join-Path $TestDrive "bug011-sdk-first"
        $sdkLast = Join-Path $TestDrive "bug011-sdk-last"
        $jarFirstDir = Join-Path $sdkFirst "build-tools\35.0.0\lib"
        $jarLastDir = Join-Path $sdkLast "build-tools\34.0.0\lib"
        [System.IO.Directory]::CreateDirectory($dupRepo) | Out-Null
        [System.IO.Directory]::CreateDirectory($jarFirstDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($jarLastDir) | Out-Null
        Save-Utf8File -Path (Join-Path $jarFirstDir "apksigner.jar") -Content "jar-first"
        Save-Utf8File -Path (Join-Path $jarLastDir "apksigner.jar") -Content "jar-last"
        $escFirst = $sdkFirst.Replace('\', '\\').Replace(':', '\:')
        $escLast = $sdkLast.Replace('\', '\\').Replace(':', '\:')
        Save-Utf8File -Path (Join-Path $dupRepo "local.properties") -Content ("sdk.dir={0}`nsdk.dir={1}`n" -f $escFirst, $escLast)

        $origAh = $env:ANDROID_HOME
        $origAsr = $env:ANDROID_SDK_ROOT
        $origLa = $env:LOCALAPPDATA
        try {
            $env:ANDROID_HOME = ""
            $env:ANDROID_SDK_ROOT = ""
            $env:LOCALAPPDATA = Join-Path $TestDrive "bug011-no-la"
            $pickedJar = Find-ApkSignerJar -Root $dupRepo
            $pickedJar | Should -Be ([System.IO.Path]::GetFullPath((Join-Path $jarLastDir "apksigner.jar")))
        } finally {
            $env:ANDROID_HOME = $origAh
            $env:ANDROID_SDK_ROOT = $origAsr
            $env:LOCALAPPDATA = $origLa
        }
    }
}

Describe "SEC-005: Format-PsSingleQuoted Unicode smart single-quote AST breakout defense" {
    It "doubles ASCII apostrophe and all 4 Unicode smart single-quotes U+2018..U+201B with single-command AST round-trip" {
        $quoteChars = @([char]0x0027, [char]0x2018, [char]0x2019, [char]0x201A, [char]0x201B)
        foreach ($qChar in $quoteChars) {
            $payload = "C:\dir\name" + $qChar + "; Write-Output INJECTED; #tail"
            $formatted = Format-PsSingleQuoted -Value $payload
            $scriptText = "Write-Output $formatted"
            $tokens = $null
            $parseErrors = $null
            $ast = [System.Management.Automation.Language.Parser]::ParseInput($scriptText, [ref]$tokens, [ref]$parseErrors)
            @($parseErrors) | Should -HaveCount 0 -Because ("ParseInput must succeed for U+{0:X4}" -f [int]$qChar)
            $cmdAsts = @($ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true))
            $cmdAsts | Should -HaveCount 1 -Because ("Command breakout detected for U+{0:X4}" -f [int]$qChar)
            $strAst = $cmdAsts[0].CommandElements[1]
            $strAst | Should -BeOfType [System.Management.Automation.Language.StringConstantExpressionAst]
            $strAst.Value | Should -BeExactly $payload
        }

        $cyrPath = "C:\Users\" + (-join [char[]]@(0x0418, 0x0432, 0x0430, 0x043D)) + "\backup.json"
        $cyrFormatted = Format-PsSingleQuoted -Value $cyrPath
        $tokensC = $null
        $errorsC = $null
        $astC = [System.Management.Automation.Language.Parser]::ParseInput("Write-Output $cyrFormatted", [ref]$tokensC, [ref]$errorsC)
        @($errorsC) | Should -HaveCount 0
        $cmdC = @($astC.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true))
        $cmdC | Should -HaveCount 1
        $cmdC[0].CommandElements[1].Value | Should -BeExactly $cyrPath

        { Format-PsSingleQuoted -Value ("bad" + [char]0 + "nul") } | Should -Throw "*embedded NUL*"
    }
}

Describe "BUG-037: build.ps1 -RebuildTiles --format webp, q88 quality, and TileValidation parity in build_siberia_mbtiles.mjs" {
    It "passes --format webp in build.ps1, encodes WebP q88, aligns PNG/WebP bounds, and mirrors TileValidation.kt PNG/VP8/VP8X checks" {
        $buildRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "build.ps1") -Raw -Encoding UTF8
        $buildRaw | Should -Match 'build_siberia_mbtiles\.mjs"\s+--format\s+webp'

        $mjsPath = Join-Path $script:RepoRootDir "scripts\build_siberia_mbtiles.mjs"
        $mjsRaw = Get-Content -LiteralPath $mjsPath -Raw -Encoding UTF8
        $mjsRaw | Should -Match "'-q',\s*'88'|WEBP_QUALITY\s*=\s*88"
        $mjsRaw | Should -Not -Match "'-q',\s*'82'"
        $mjsRaw | Should -Not -Match "'-quality',\s*'82'"

        $mjsUrl = ([System.Uri]$mjsPath).AbsoluteUri
        $shippedDb = Join-Path $script:RepoRootDir "app\src\main\assets\map\siberia_base.mbtiles"
        $workDir = Join-Path $TestDrive "bug037-node"
        [System.IO.Directory]::CreateDirectory($workDir) | Out-Null

        $nodeScript = @"
import assert from 'node:assert/strict';
import {
  isValidPngBuffer,
  isValidWebpBuffer,
  main
} from '$mjsUrl';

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
function makePng(w, h, bitDepth = 8, colorType = 6, totalLen = 96) {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdrData = Buffer.alloc(13, 0);
  ihdrData.writeUInt32BE(w, 0); ihdrData.writeUInt32BE(h, 4); ihdrData[8] = bitDepth; ihdrData[9] = colorType;
  const ihdr = makeChunk('IHDR', ihdrData);
  const plte = colorType === 3 ? makeChunk('PLTE', Buffer.from([0, 0, 0])) : Buffer.alloc(0);
  const iend = makeChunk('IEND', Buffer.alloc(0));
  const idatPayloadLen = Math.max(4, totalLen - (sig.length + ihdr.length + plte.length + 12 + iend.length));
  return Buffer.concat([sig, ihdr, plte, makeChunk('IDAT', Buffer.alloc(idatPayloadLen, 0x41)), iend]);
}

function makeVp8(w, h, firstPartSize = 0) {
  const b = Buffer.alloc(32, 0);
  b.write('RIFF', 0, 'ascii');
  b.writeUInt32LE(24, 4);
  b.write('WEBP', 8, 'ascii');
  b.write('VP8 ', 12, 'ascii');
  b.writeUInt32LE(12, 16);
  const frameTag = 0x10 | (firstPartSize << 5);
  b[20] = frameTag & 0xff;
  b[21] = (frameTag >>> 8) & 0xff;
  b[22] = (frameTag >>> 16) & 0xff;
  b[23] = 0x9d; b[24] = 0x01; b[25] = 0x2a;
  b.writeUInt16LE(w, 26);
  b.writeUInt16LE(h, 28);
  return b;
}

function makeVp8x(cw, ch, subChunks = []) {
  let payloadLen = 30;
  for (const sc of subChunks) {
    payloadLen += 8 + sc.data.length + (sc.data.length & 1);
  }
  const b = Buffer.alloc(payloadLen, 0);
  b.write('RIFF', 0, 'ascii');
  b.writeUInt32LE(payloadLen - 8, 4);
  b.write('WEBP', 8, 'ascii');
  b.write('VP8X', 12, 'ascii');
  b.writeUInt32LE(10, 16);
  const wm1 = cw - 1;
  const hm1 = ch - 1;
  b[24] = wm1 & 0xff; b[25] = (wm1 >>> 8) & 0xff; b[26] = (wm1 >>> 16) & 0xff;
  b[27] = hm1 & 0xff; b[28] = (hm1 >>> 8) & 0xff; b[29] = (hm1 >>> 16) & 0xff;
  let pos = 30;
  for (const sc of subChunks) {
    b.write(sc.fourCc, pos, 'ascii');
    b.writeUInt32LE(sc.data.length, pos + 4);
    sc.data.copy(b, pos + 8);
    pos += 8 + sc.data.length + (sc.data.length & 1);
  }
  return b;
}

// 1. PNG dimension alignment (<= 1024 = MAX_PNG_DIM) and WebP dimension alignment (<= 512 = MAX_WEBP_DIM) + RFC 2083 bitDepth validation
assert.equal(isValidPngBuffer(makePng(512, 512, 8, 6)), true, '512x512 RGBA8 PNG must be valid');
assert.equal(isValidPngBuffer(makePng(1024, 1024, 8, 6)), true, '1024x1024 RGBA8 PNG must be valid (aligned with MAX_PNG_DIM=1024)');
assert.equal(isValidPngBuffer(makePng(1025, 256, 8, 6)), false, '1025x256 PNG must be rejected (exceeds MAX_PNG_DIM=1024)');
assert.equal(isValidWebpBuffer(makeVp8(513, 256, 1)), false, '513x256 WebP must be rejected (exceeds MAX_WEBP_DIM=512)');
assert.equal(isValidPngBuffer(makePng(256, 256, 0, 6)), false, 'PNG bitDepth=0 must be rejected');
assert.equal(isValidPngBuffer(makePng(256, 256, 4, 6)), false, 'PNG RGBA bitDepth=4 must be rejected');
assert.equal(isValidPngBuffer(makePng(256, 256, 3, 3)), false, 'PNG indexed bitDepth=3 must be rejected');
assert.equal(isValidPngBuffer(makePng(256, 256, 4, 3)), true, 'PNG indexed bitDepth=4 must be valid');

// 2. VP8 lossy firstPartSize overrun check
assert.equal(isValidWebpBuffer(makeVp8(256, 256, 2)), true, 'VP8 with valid firstPartSize must pass');
assert.equal(isValidWebpBuffer(makeVp8(256, 256, 50)), false, 'VP8 with firstPartSize exceeding chunkSize must be rejected');

// 3. VP8X header-only and sub-chunk structural validation
assert.equal(isValidWebpBuffer(makeVp8x(256, 256, [])), false, '30-byte header-only VP8X without image chunk must be rejected');
const vp8Payload256 = makeVp8(256, 256, 1).subarray(20, 32);
const vp8Payload128 = makeVp8(128, 256, 1).subarray(20, 32);
assert.equal(isValidWebpBuffer(makeVp8x(256, 256, [{ fourCc: 'VP8 ', data: vp8Payload256 }])), true, 'Valid VP8X+VP8 matching canvas must pass');
assert.equal(isValidWebpBuffer(makeVp8x(256, 256, [{ fourCc: 'VP8 ', data: vp8Payload128 }])), false, 'VP8X with mismatched VP8 width must be rejected');
assert.equal(isValidWebpBuffer(makeVp8x(256, 256, [{ fourCc: 'VP8X', data: Buffer.alloc(10) }])), false, 'VP8X with duplicate VP8X chunk must be rejected');

// 4. All 1072 shipped baseline WebP tiles must remain valid (verified via --allow-legacy-shipped)
const ver = await main(['--verify-only', '--allow-legacy-shipped', '--out', $($shippedDb | ConvertTo-Json)]);
assert.equal(ver.valid, true, 'Shipped siberia_base.mbtiles must stay 100% valid');
assert.equal(ver.webpCount, 1072);
assert.equal(ver.invalid, 0);
console.log('BUG037_NODE_PASS');
"@
        $nodeScriptPath = Join-Path $workDir "test-bug037.mjs"
        Save-Utf8File -Path $nodeScriptPath -Content $nodeScript
        $prevEap = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            $nodeOut = (& node $nodeScriptPath 2>&1) -join "`n"
            $nodeExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        $nodeExit | Should -Be 0 -Because ("BUG-037 Node validation failed: {0}" -f $nodeOut)
        $nodeOut | Should -Match "BUG037_NODE_PASS"
    }
}

Describe "BUG-038: Get-DevicePackageList fail-closed on exit-0 pm errors and StdErr" {
    It "throws on exit-0 pm error patterns, non-empty StdErr, and non-zero ExitCode while parsing healthy package output" {
        $errorOutputs = @(
            @{ StdOut = "Can't find service: package`n"; StdErr = ""; ExitCode = 0 },
            @{ StdOut = "SecurityException: Permission Denial`n"; StdErr = ""; ExitCode = 0 },
            @{ StdOut = "Permission Denial: can't list packages`n"; StdErr = ""; ExitCode = 0 },
            @{ StdOut = "Error: Could not access the Package Manager`n"; StdErr = ""; ExitCode = 0 },
            @{ StdOut = "java.lang.IllegalStateException: pm dead`n"; StdErr = ""; ExitCode = 0 },
            @{ StdOut = ""; StdErr = "pm stderr failure`n"; ExitCode = 0 },
            @{ StdOut = "package:tools.hulauncher`n"; StdErr = ""; ExitCode = 1 }
        )
        foreach ($case in $errorOutputs) {
            $script:Bug038Case = $case
            Mock Invoke-AdbShell {
                return (Get-Phase41MockResult -ExitCode $script:Bug038Case.ExitCode -StdOut $script:Bug038Case.StdOut -StdErr $script:Bug038Case.StdErr)
            }
            { Get-DevicePackageList -AdbPath "adb.exe" -Serial "YT_SAFE" -Filter "enabled" } | Should -Throw -Because ("Get-DevicePackageList must fail closed on exit={0} stdout='{1}' stderr='{2}'" -f $case.ExitCode, $case.StdOut.Trim(), $case.StdErr.Trim())
        }

        Mock Invoke-AdbShell {
            return (Get-Phase41MockResult -ExitCode 0 -StdOut "package:tools.hulauncher`npackage:com.android.settings`n")
        }
        $pkgs = Get-DevicePackageList -AdbPath "adb.exe" -Serial "YT_SAFE" -Filter "enabled"
        $pkgs | Should -Be @("com.android.settings", "tools.hulauncher")

        Mock Invoke-AdbShell {
            return (Get-Phase41MockResult -ExitCode 0 -StdOut "")
        }
        (Get-DevicePackageList -AdbPath "adb.exe" -Serial "YT_SAFE" -Filter "disabled").Count | Should -Be 0
    }
}

Describe "BUG-041: Find-AdbExecutable Java \uXXXX unescaping and Get-BenchPathSet relative -BenchDir anchoring" {
    It "decodes Java \uXXXX Cyrillic escapes in local.properties and anchors relative -BenchDir to PowerShell Get-Location" {
        $cyrName = -join [char[]]@(0x0418, 0x0432, 0x0430, 0x043D)
        $repoDir = Join-Path $TestDrive "bug041-repo"
        $benchDir = Join-Path $repoDir "tools\bench"
        $sdkDir = Join-Path (Join-Path $TestDrive $cyrName) "AndroidSdk"
        $ptDir = Join-Path $sdkDir "platform-tools"
        [System.IO.Directory]::CreateDirectory($benchDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($ptDir) | Out-Null
        $fakeAdb = Join-Path $ptDir "adb.exe"
        Save-Utf8File -Path $fakeAdb -Content "stub-adb"

        $escapedSdk = $sdkDir.Replace('\', '\\').Replace(':', '\:').Replace($cyrName, '\u0418\u0432\u0430\u043d')
        Save-Utf8File -Path (Join-Path $repoDir "local.properties") -Content ("sdk.dir={0}`n" -f $escapedSdk)

        $origAh = $env:ANDROID_HOME
        $origAsr = $env:ANDROID_SDK_ROOT
        $origLa = $env:LOCALAPPDATA
        try {
            $env:ANDROID_HOME = ""
            $env:ANDROID_SDK_ROOT = ""
            $env:LOCALAPPDATA = Join-Path $TestDrive "bug041-empty-la"
            $foundAdb = Find-AdbExecutable -BenchDir $benchDir
            $foundAdb | Should -Be ([System.IO.Path]::GetFullPath($fakeAdb))
        } finally {
            $env:ANDROID_HOME = $origAh
            $env:ANDROID_SDK_ROOT = $origAsr
            $env:LOCALAPPDATA = $origLa
        }

        # Anchor relative -BenchDir to PowerShell (Get-Location).ProviderPath rather than stale .NET CurrentDirectory
        $anchorRoot = Join-Path $TestDrive "bug041-anchor-cwd"
        $subBench = Join-Path $anchorRoot "tools\bench"
        [System.IO.Directory]::CreateDirectory($subBench) | Out-Null
        Push-Location -LiteralPath $anchorRoot
        try {
            $resolvedSet = Get-BenchPathSet -BenchDir ".\tools\bench"
            $resolvedSet.BenchDir | Should -Be ([System.IO.Path]::GetFullPath($subBench))
            $resolvedSet.RepoRoot | Should -Be ([System.IO.Path]::GetFullPath($anchorRoot))
        } finally {
            Pop-Location
        }
    }
}

Describe "HW-007: Invoke-Adb conflicting -Serial/-s block and Resolve-AdbDevice emulator exclusion" {
    It "hard-blocks conflicting -Serial + -s and duplicate -s flags, and excludes emulator-* from auto-selection" {
        $missingExe = Join-Path $TestDrive "hw007-never-spawned-adb.exe"
        { Invoke-Adb -AdbPath $missingExe -Serial "YT5760B_SAFE" -Arguments @("-s", "WRONG_DEVICE_999", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
        { Invoke-Adb -AdbPath $missingExe -Serial "YT5760B_SAFE" -Arguments @("-sWRONG_DEVICE_999", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
        { Invoke-Adb -AdbPath $missingExe -Arguments @("-s", "DEV1", "-s", "DEV2", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"
        { Invoke-Adb -AdbPath $missingExe -Arguments @("-sDEV1", "-sDEV2", "shell", "id") } | Should -Throw "*HARD SAFETY BLOCK*"

        Mock Invoke-Adb {
            return (Get-Phase41MockResult -ExitCode 0 -StdOut "List of devices attached`nemulator-5554 device product:sdk_gphone`n")
        }
        { Resolve-AdbDevice -AdbPath "adb.exe" } | Should -Throw "*emulator*"

        # When both emulator-5554 and one physical USB YT5760B exist, auto-select chooses the physical USB serial
        Mock Invoke-Adb {
            return (Get-Phase41MockResult -ExitCode 0 -StdOut "List of devices attached`nemulator-5554 device product:sdk_gphone`nYT5760B_USB_01 device product:ac8259`n")
        }
        Resolve-AdbDevice -AdbPath "adb.exe" | Should -Be "YT5760B_USB_01"

        # Explicit -Serial targeting for valid YT5760B serial remains intact
        Resolve-AdbDevice -AdbPath "adb.exe" -Serial "YT5760B_USB_01" | Should -Be "YT5760B_USB_01"
    }
}

Describe "PROTO-021: UTF-8 (no-BOM and BOM) and Java \uXXXX local.properties parsing in build.ps1 and bench-common.ps1" {
    It "parses UTF-8-no-BOM, UTF-8-BOM, Java \uXXXX Cyrillic, and ASCII escaped sdk.dir cleanly in both Find-ApkSignerJar and Find-AdbExecutable" {
        $cyrUser = -join [char[]]@(0x0418, 0x0432, 0x0430, 0x043D)
        $sdkCyr = Join-Path (Join-Path $TestDrive ("proto021-" + $cyrUser)) "Sdk"
        $jarDir = Join-Path $sdkCyr "build-tools\34.0.0\lib"
        $ptDir = Join-Path $sdkCyr "platform-tools"
        [System.IO.Directory]::CreateDirectory($jarDir) | Out-Null
        [System.IO.Directory]::CreateDirectory($ptDir) | Out-Null
        $expectedJar = [System.IO.Path]::GetFullPath((Join-Path $jarDir "apksigner.jar"))
        $expectedAdb = [System.IO.Path]::GetFullPath((Join-Path $ptDir "adb.exe"))
        Save-Utf8File -Path $expectedJar -Content "jar-cyr"
        Save-Utf8File -Path $expectedAdb -Content "adb-cyr"

        $escRawCyr = $sdkCyr.Replace('\', '\\').Replace(':', '\:')
        $escUnicode = $escRawCyr.Replace($cyrUser, '\u0418\u0432\u0430\u043d')

        $cases = @(
            @{ Name = "utf8-nobom"; Content = ("sdk.dir={0}`n" -f $escRawCyr); Encoding = (New-Object System.Text.UTF8Encoding($false)) },
            @{ Name = "utf8-bom";   Content = ("sdk.dir={0}`n" -f $escRawCyr); Encoding = (New-Object System.Text.UTF8Encoding($true)) },
            @{ Name = "java-uesc";  Content = ("sdk.dir={0}`n" -f $escUnicode); Encoding = (New-Object System.Text.UTF8Encoding($false)) }
        )

        $origAh = $env:ANDROID_HOME
        $origAsr = $env:ANDROID_SDK_ROOT
        $origLa = $env:LOCALAPPDATA
        try {
            $env:ANDROID_HOME = ""
            $env:ANDROID_SDK_ROOT = ""
            $env:LOCALAPPDATA = Join-Path $TestDrive "proto021-empty-la"
            foreach ($c in $cases) {
                $rDir = Join-Path $TestDrive ("proto021-repo-" + $c.Name)
                $bDir = Join-Path $rDir "tools\bench"
                [System.IO.Directory]::CreateDirectory($bDir) | Out-Null
                [System.IO.File]::WriteAllText((Join-Path $rDir "local.properties"), $c.Content, $c.Encoding)

                Find-ApkSignerJar -Root $rDir | Should -Be $expectedJar -Because ("Find-ApkSignerJar failed on {0}" -f $c.Name)
                Find-AdbExecutable -BenchDir $bDir | Should -Be $expectedAdb -Because ("Find-AdbExecutable failed on {0}" -f $c.Name)
            }

            # Standard ASCII escaped sdk.dir preserved
            $sdkAscii = Join-Path $TestDrive "proto021-ascii-sdk"
            $jarDirA = Join-Path $sdkAscii "build-tools\34.0.0\lib"
            $ptDirA = Join-Path $sdkAscii "platform-tools"
            [System.IO.Directory]::CreateDirectory($jarDirA) | Out-Null
            [System.IO.Directory]::CreateDirectory($ptDirA) | Out-Null
            $expectedJarA = [System.IO.Path]::GetFullPath((Join-Path $jarDirA "apksigner.jar"))
            $expectedAdbA = [System.IO.Path]::GetFullPath((Join-Path $ptDirA "adb.exe"))
            Save-Utf8File -Path $expectedJarA -Content "jar-ascii"
            Save-Utf8File -Path $expectedAdbA -Content "adb-ascii"
            $rDirA = Join-Path $TestDrive "proto021-repo-ascii"
            $bDirA = Join-Path $rDirA "tools\bench"
            [System.IO.Directory]::CreateDirectory($bDirA) | Out-Null
            $escAscii = $sdkAscii.Replace('\', '\\').Replace(':', '\:')
            [System.IO.File]::WriteAllText((Join-Path $rDirA "local.properties"), ("sdk.dir={0}`n" -f $escAscii), (New-Object System.Text.UTF8Encoding($false)))
            Find-ApkSignerJar -Root $rDirA | Should -Be $expectedJarA
            Find-AdbExecutable -BenchDir $bDirA | Should -Be $expectedAdbA
        } finally {
            $env:ANDROID_HOME = $origAh
            $env:ANDROID_SDK_ROOT = $origAsr
            $env:LOCALAPPDATA = $origLa
        }
    }
}

Describe "CC7 Phase 4.1: BUG-001 (P0), SEC-002, PERF-011, SEC-005, ARCH-002" {
    It "BUG-001: Invoke-Adb preserves auto-started adb server daemon across clean exits while timeout/abort still terminates job tree" {
        # Self-contained stub .exe (works on CI runners without Android SDK / adb.exe):
        # spawns a detached background sleeper grandchild (like 'adb fork-server') with its own redirected pipes,
        # writes the grandchild PID to args[1], and either exits cleanly (0) or hangs 30s if args[2] == "hang".
        $stubDir = Join-Path $TestDrive "bug001-stub"
        [void][System.IO.Directory]::CreateDirectory($stubDir)
        $stubExe = Join-Path $stubDir "fake-adb-daemon.exe"
        $stubSrc = @'
using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;

public static class FakeAdbDaemon {
    private const uint CREATE_NO_WINDOW = 0x08000000;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct STARTUPINFOW {
        public int cb;
        public string lpReserved;
        public string lpDesktop;
        public string lpTitle;
        public int dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute, dwFlags;
        public short wShowWindow, cbReserved2;
        public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_INFORMATION {
        public IntPtr hProcess;
        public IntPtr hThread;
        public int dwProcessId;
        public int dwThreadId;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CreateProcessW(
        string lpApplicationName,
        string lpCommandLine,
        IntPtr lpProcessAttributes,
        IntPtr lpThreadAttributes,
        bool bInheritHandles,
        uint dwCreationFlags,
        IntPtr lpEnvironment,
        string lpCurrentDirectory,
        ref STARTUPINFOW lpStartupInfo,
        out PROCESS_INFORMATION lpProcessInformation);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr hObject);

    public static int Main(string[] args) {
        if (args.Length < 2) {
            return 2;
        }
        var pidFile = args[1];
        var hang = args.Length >= 3 && string.Equals(args[2], "hang", StringComparison.OrdinalIgnoreCase);
        // Yield briefly so Invoke-Adb finishes AssignProcessToJobObject before the grandchild spawns
        Thread.Sleep(200);
        var si = new STARTUPINFOW { cb = Marshal.SizeOf(typeof(STARTUPINFOW)) };
        PROCESS_INFORMATION pi;
        if (!CreateProcessW(null, "powershell.exe -NoProfile -Command Start-Sleep -Seconds 30",
                IntPtr.Zero, IntPtr.Zero, false, CREATE_NO_WINDOW, IntPtr.Zero, null, ref si, out pi)) {
            return 3;
        }
        try {
            File.WriteAllText(pidFile, pi.dwProcessId.ToString());
        } finally {
            CloseHandle(pi.hThread);
            CloseHandle(pi.hProcess);
        }
        if (hang) {
            Thread.Sleep(30000);
        }
        return 0;
    }
}
'@
        Add-Type -TypeDefinition $stubSrc -OutputAssembly $stubExe -OutputType ConsoleApplication

        $cleanPidFile = Join-Path $stubDir "clean-daemon.pid"
        $cleanDaemonPid = 0
        try {
            $rClean = Invoke-Adb -AdbPath $stubExe -Arguments @("devices", $cleanPidFile) -TimeoutSec 20
            $rClean.ExitCode | Should -Be 0
            Test-Path -LiteralPath $cleanPidFile -PathType Leaf | Should -BeTrue
            $cleanDaemonPid = [int](Get-Content -LiteralPath $cleanPidFile -Raw).Trim()
            $cleanDaemonPid | Should -BeGreaterThan 0
            $surviving = Get-Process -Id $cleanDaemonPid -ErrorAction SilentlyContinue
            $surviving | Should -Not -BeNullOrEmpty -Because "DetachAndCloseJob must preserve background daemon child across clean exit of Invoke-Adb"
            $surviving.HasExited | Should -BeFalse
        } finally {
            if ($cleanDaemonPid -gt 0) {
                try { Stop-Process -Id $cleanDaemonPid -Force -ErrorAction SilentlyContinue } catch { Write-Verbose "cleanup clean daemon" }
            }
        }

        $hangPidFile = Join-Path $stubDir "hang-daemon.pid"
        $hangDaemonPid = 0
        try {
            { Invoke-Adb -AdbPath $stubExe -Arguments @("devices", $hangPidFile, "hang") -TimeoutSec 2 } | Should -Throw "*timed out*"
            Test-Path -LiteralPath $hangPidFile -PathType Leaf | Should -BeTrue
            $hangDaemonPid = [int](Get-Content -LiteralPath $hangPidFile -Raw).Trim()
            $hangDaemonPid | Should -BeGreaterThan 0
            $stillAlive = Get-Process -Id $hangDaemonPid -ErrorAction SilentlyContinue
            if ($null -ne $stillAlive) {
                $stillAlive.WaitForExit(3000) | Should -BeTrue -Because "Timeout in Invoke-Adb must terminate entire Job Object tree including background grandchild"
            }
        } finally {
            if ($hangDaemonPid -gt 0) {
                try { Stop-Process -Id $hangDaemonPid -Force -ErrorAction SilentlyContinue } catch { Write-Verbose "cleanup hang daemon" }
            }
        }

        # When real adb.exe is installed on the host, also verify live adb server daemon survival on an ephemeral port
        $adbPath = $null
        try { $adbPath = Find-AdbExecutable -BenchDir $script:BenchRootDir } catch { $adbPath = $null }
        if ($null -ne $adbPath) {
            $listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, 0)
            $listener.Start()
            $freePort = ([System.Net.IPEndPoint]$listener.LocalEndpoint).Port
            $listener.Stop()

            $killRes = $null
            try {
                $r1 = Invoke-Adb -AdbPath $adbPath -Arguments @("-P", "$freePort", "devices") -TimeoutSec 25
                $r1.ExitCode | Should -Be 0
                $r2 = Invoke-Adb -AdbPath $adbPath -Arguments @("-P", "$freePort", "devices") -TimeoutSec 25
                $r2.ExitCode | Should -Be 0
                $r2.StdErr.Trim() | Should -Be "" -Because "Auto-started adb server daemon must survive clean exit of Call 1 (no restart banner on Call 2)"
                $killRes = Invoke-Adb -AdbPath $adbPath -Arguments @("-P", "$freePort", "kill-server") -TimeoutSec 15
                $killRes.ExitCode | Should -Be 0
            } finally {
                if ($null -eq $killRes) {
                    try {
                        [void](Invoke-Adb -AdbPath $adbPath -Arguments @("-P", "$freePort", "kill-server") -TimeoutSec 10 -AllowNonZero)
                    } catch {
                        Write-Verbose "Cleanup kill-server ignored: $($_.Exception.Message)"
                    }
                }
            }
        }

        # Verify TerminateAndCloseJob still kills an active assigned process immediately
        $job = [DriveDeck.Win32BenchNative]::CreateKillOnCloseJob()
        $job | Should -Not -Be ([IntPtr]::Zero)
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = (Get-Command powershell.exe).Source
        $psi.Arguments = "-NoProfile -Command Start-Sleep -Seconds 30"
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $p = [System.Diagnostics.Process]::Start($psi)
        try {
            [void][DriveDeck.Win32BenchNative]::AssignProcess($job, $p.Handle)
            [DriveDeck.Win32BenchNative]::TerminateAndCloseJob($job)
            $job = [IntPtr]::Zero
            $p.WaitForExit(3000) | Should -BeTrue -Because "TerminateAndCloseJob must kill runaway process trees on timeout/abort"
        } finally {
            if ($job -ne [IntPtr]::Zero) { [DriveDeck.Win32BenchNative]::TerminateAndCloseJob($job) }
            try { if (-not $p.HasExited) { $p.Kill() } } catch { Write-Verbose "cleanup kill" }
            $p.Dispose()
        }
    }

    It "SEC-002: Protect-DiagTextPii and Protect-DiagXmlPii redact non-Bearer Authorization, full multi-cookie headers, X-Api-Key, and 8-XXX phones preserving XML" {
        $raw = @(
            'Authorization: Digest username="alice", realm="api", response="9f86d081884c7d659a2feaa0c55ad015"',
            "Authorization: Digest username='alice', response='DeadBeef999'",
            'Authorization: Bearer "quotedSecret888"',
            'Authorization: ApiKey sk-live-secret999',
            'Authorization: Custom "topsecret_quoted_arg" extra=leak999',
            'Authorization: rawtoken1234567890',
            'Cookie: sid=abc123; session=supersecret999; auth_tok=xyz789',
            'Cookie: a="1"; session=quotedCookieLeak777; pref=dark',
            "Cookie: sid='abc123'; auth=SuperSecretCookie99",
            'Set-Cookie: sid="abc123"; auth=topsecret888; Path=/; HttpOnly',
            'X-Api-Key: sk-secret-123456',
            'X-Api-Key: ApiKey sk-live-secret-555',
            'X_Api_Key=underscoreKey444',
            'jwt_dash=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyMTIzIn0.AbCdEfGh-',
            'phoneA=8-913-123-45-67 call 8 913 123 45 67'
        ) -join "`n"
        $clean = Protect-DiagTextPii -Text $raw -Serial "YT_SEC002"
        foreach ($leaked in @(
            '9f86d081884c7d659a2feaa0c55ad015', 'DeadBeef999', 'quotedSecret888',
            'sk-live-secret999', 'topsecret_quoted_arg', 'leak999', 'rawtoken1234567890',
            'supersecret999', 'xyz789', 'quotedCookieLeak777', 'SuperSecretCookie99',
            'topsecret888', 'sk-secret-123456', 'sk-live-secret-555', 'underscoreKey444',
            'AbCdEfGh-', '8-913-123-45-67', '8 913 123 45 67'
        )) {
            $clean | Should -Not -Match ([regex]::Escape($leaked)) -Because ("SEC-002: sensitive value '{0}' leaked" -f $leaked)
        }

        $xmlIn = '<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0"><node password="false" text="Authorization: ApiKey xmlSecret123" content-desc="Cookie: a=1; b=xmlCookieSecret456" x-api-key="xmlKey789" custom="Call 8-913-123-45-67" /></hierarchy>'
        $xmlOut = Protect-DiagXmlPii -XmlText $xmlIn -Serial "YT_SEC002"
        foreach ($leaked in @('xmlSecret123', 'xmlCookieSecret456', 'xmlKey789', '8-913-123-45-67')) {
            $xmlOut | Should -Not -Match ([regex]::Escape($leaked))
        }
        $xmlOut | Should -Match 'password="false"' -Because "uiautomator boolean password attribute must be preserved"
        { [xml]$xmlOut } | Should -Not -Throw

        # Base64 '==' padding, trailing ';', and JSON outer closing quote must NEVER swallow adjacent attributes/fields,
        # and Digest/Cookie escaped quotes, unclosed logcat-truncated quotes, and underscore-prefixed phones must redact idempotently.
        $xmlRawBase64 = '<node text="Authorization: Basic dXNlcjpwYXNz==" password="false" enabled="true" />'
        $xmlRawBase64Out = Protect-DiagTextPii -Text $xmlRawBase64
        $xmlRawBase64Out | Should -Not -Match 'dXNlcjpwYXNz'
        $xmlRawBase64Out | Should -Match 'password="false"' -Because "Base64 '=' padding before closing quote must not swallow password=`"false`""
        $xmlRawBase64Out | Should -Match 'enabled="true"'
        Protect-DiagTextPii -Text $xmlRawBase64Out | Should -BeExactly $xmlRawBase64Out

        $xmlRawCookieSemi = '<node text="Cookie: a=1; b=secretTrail;" password="false" enabled="true" />'
        $xmlRawCookieSemiOut = Protect-DiagTextPii -Text $xmlRawCookieSemi
        $xmlRawCookieSemiOut | Should -Not -Match 'secretTrail'
        $xmlRawCookieSemiOut | Should -Match 'password="false"'
        Protect-DiagTextPii -Text $xmlRawCookieSemiOut | Should -BeExactly $xmlRawCookieSemiOut

        $jsonBase64 = '{"auth":"Authorization: Basic dXNlcjpwYXNz=","k":"v"}'
        $jsonBase64Out = Protect-DiagTextPii -Text $jsonBase64
        $jsonBase64Out | Should -Not -Match 'dXNlcjpwYXNz'
        $jsonBase64Out | Should -Match '"k":"v"'

        $edgeLines = @(
            'Authorization: Digest username="a\"b", response="DeadBeefSecret99"',
            'Authorization: Digest realm=",a", response="digestResp555"',
            'Authorization: Digest realm="env=prod", response="XML_DIGEST_LEAK"',
            'Authorization: Bearer "AbCdEf123456=="',
            'Authorization: Basic "dXNlcjpwYXNz="',
            'Authorization: "user=alice&pass=AUTHSECRET111"',
            'Authorization: "k=directSecret777"',
            'Cookie: sid="dXNlcjpwYXNz=="; auth=COOKIE_AFTER_B64_LEAK',
            'Cookie: a="x=1"; b=supersecret999; c=tailSecret888',
            'Cookie: "sid=SUPERSECRET123"',
            'Cookie: prefs="theme=dark"; session=SUPERSECRET456',
            'Set-Cookie: tok="YmVhcmVyX3NlY3JldA=="; Path=/; HttpOnly',
            'Set-Cookie: prefs="uid=secret888; role=admin"; HttpOnly',
            'Cookie: a="x\"y"; auth=CookieEscSecret88',
            'Authorization: Digest username="alice", response="unclosedDigestLEAK5',
            'Authorization: Bearer "unclosedBearerLEAK4',
            'Cookie: sid=1; val="unclosedCookieLEAK2',
            'Set-Cookie: sid="unclosedSetCookieLEAK3; HttpOnly',
            'Connected to ::ffff:198.51.100.42. Failed.',
            'resource-id="com.app:id/call_8-913-123-45-67"'
        ) -join "`n"
        $edgeOut = Protect-DiagTextPii -Text $edgeLines
        foreach ($leaked in @(
            'DeadBeefSecret99', 'digestResp555', 'XML_DIGEST_LEAK', 'AbCdEf123456', 'dXNlcjpwYXNz',
            'AUTHSECRET111', 'directSecret777', 'COOKIE_AFTER_B64_LEAK', 'supersecret999', 'tailSecret888',
            'SUPERSECRET123', 'SUPERSECRET456', 'YmVhcmVyX3NlY3JldA', 'secret888', 'CookieEscSecret88',
            'unclosedDigestLEAK5', 'unclosedBearerLEAK4', 'unclosedCookieLEAK2', 'unclosedSetCookieLEAK3',
            '51.100.42', '8-913-123-45-67'
        )) {
            $edgeOut | Should -Not -Match ([regex]::Escape($leaked)) -Because ("SEC-002 edge secret '{0}' leaked" -f $leaked)
        }
        Protect-DiagTextPii -Text $edgeOut | Should -BeExactly $edgeOut

        # DOM-decoded XML attribute with &quot; key=val and &lt;/&gt; inside Cookie must redact all trailing cookies while keeping password="false"
        $xmlCookieQuoted = '<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0"><node text="Cookie: a=&quot;x=1&quot;; tag=&lt;foo&gt;; b=xmlTailSecret444" password="false" /></hierarchy>'
        $xmlCookieQuotedOut = Protect-DiagXmlPii -XmlText $xmlCookieQuoted -Serial "YT_SEC002"
        $xmlCookieQuotedOut | Should -Not -Match 'xmlTailSecret444'
        $xmlCookieQuotedOut | Should -Match 'password="false"'
        { [xml]$xmlCookieQuotedOut } | Should -Not -Throw

        # Raw XML with trailing backslash in Windows path (C:\Users\) must NOT flip quote parity or clobber password="false"
        $rawWinPathXml = '<node path="C:\Users\" text="Cookie: a=1; b=rawWinTailSecret555" password="false" />'
        $rawWinPathOut = Protect-DiagTextPii -Text $rawWinPathXml
        $rawWinPathOut | Should -Not -Match 'rawWinTailSecret555'
        $rawWinPathOut | Should -Match 'password="false"'

        # Plain logcat with stray earlier quote or '<'/'>' inside header, plus single-quoted dict headers
        $sec002R4Lines = @(
            'W/Net: user="unclosed Authorization: Digest response="logcatUnclosedSecret666"',
            'I/Http: Cookie: tag=<foo>; tok=logcatAngleSecret777',
            "{'Cookie': 'sid=1; tok=dictCookieSecret888', 'Authorization': 'Digest resp=dictAuthSecret999'}"
        ) -join "`n"
        $sec002R4Out = Protect-DiagTextPii -Text $sec002R4Lines
        foreach ($leaked in @('logcatUnclosedSecret666', 'logcatAngleSecret777', 'dictCookieSecret888', 'dictAuthSecret999')) {
            $sec002R4Out | Should -Not -Match ([regex]::Escape($leaked)) -Because ("SEC-002 R4 regression '{0}' leaked" -f $leaked)
        }
        Protect-DiagTextPii -Text $sec002R4Out | Should -BeExactly $sec002R4Out

        # ReDoS linearity check: 4000-char unquoted Authorization line must finish in <250ms
        $longAuth = "Authorization: " + ("a=" * 2000)
        $swAuth = [System.Diagnostics.Stopwatch]::StartNew()
        $null = Protect-DiagTextPii -Text $longAuth
        $swAuth.Stop()
        $swAuth.ElapsedMilliseconds | Should -BeLessThan 250 -Because ("Authorization regex must be O(N) linear, took {0}ms" -f $swAuth.ElapsedMilliseconds)
    }

    It "PERF-011: Protect-DiagXmlPii fast-skips structural UIAutomator attributes while redacting text/content-desc/resource-id/class/package/unknown attributes rapidly" {
        $sb = New-Object System.Text.StringBuilder
        [void]$sb.Append('<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0">')
        for ($i = 0; $i -lt 500; $i++) {
            $txt = if ($i -eq 250) { "email=perf@example.org 55.354968,86.087314" } else { "Widget $i" }
            [void]$sb.Append(('<node index="{0}" text="{1}" resource-id="tools.hulauncher:id/n{0}" class="android.view.View" package="tools.hulauncher" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][1280,720]" />' -f $i, $txt))
        }
        [void]$sb.Append('</hierarchy>')
        $xmlPayload = $sb.ToString()

        # Warmup + measure
        $null = Protect-DiagXmlPii -XmlText $xmlPayload -Serial "YT_PERF11"
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $redacted = Protect-DiagXmlPii -XmlText $xmlPayload -Serial "YT_PERF11"
        $sw.Stop()
        $redacted | Should -Not -Match 'perf@example\.org|55\.354968|86\.087314'
        $redacted | Should -Match 'bounds="\[0,0\]\[1280,720\]"'
        $redacted | Should -Match 'password="false"'
        { [xml]$redacted } | Should -Not -Throw
        # Deterministic fast-path check + generous load-safe ceiling (500-node UIAutomator XML)
        $script:DiagXmlBoolAttrs.Contains('clickable') | Should -BeTrue
        $script:DiagXmlBoolAttrs.Contains('resource-id') | Should -BeFalse
        $script:DiagXmlBoundsRx.IsMatch('[0,0][1280,720]') | Should -BeTrue
        $sw.ElapsedMilliseconds | Should -BeLessThan 5000 -Because ("PERF-011: 500-node UIAutomator XML redaction must complete cleanly (<5000ms under load, got {0}ms)" -f $sw.ElapsedMilliseconds)

        # PERF-011 negative criteria: resource-id, class, package, and non-structural bounds/clickable MUST still be redacted
        $spoofXml = '<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0"><node resource-id="com.app:id/mac_aa-bb-cc-dd-ee-ff" class="com.node.198.51.100.42" package="com.pkg.203.0.113.10" bounds="email=spoof@example.org" clickable="8-913-123-45-67" /></hierarchy>'
        $spoofOut = Protect-DiagXmlPii -XmlText $spoofXml -Serial "YT_PERF11"
        foreach ($leaked in @('aa-bb-cc-dd-ee-ff', '198.51.100.42', '203.0.113.10', 'spoof@example.org', '8-913-123-45-67')) {
            $spoofOut | Should -Not -Match ([regex]::Escape($leaked)) -Because ("PERF-011 must never skip PII in resource-id/class/package/non-structural attr: '{0}'" -f $leaked)
        }
    }

    It "SEC-005: Assert-DriveDeckApkSignerCertPin rejects any unexpected apksigner WARNING line" {
        $goodOutput = @(
            "Verifies",
            "Verified using v1 scheme (JAR signing): true",
            "Verified using v2 scheme (APK Signature Scheme v2): true",
            "Verified using v3 scheme (APK Signature Scheme v3): true",
            "Number of signers: 1",
            "Signer #1 certificate DN: CN=DriveDeck",
            "Signer #1 certificate SHA-256 digest: cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"
        ) -join "`n"
        Assert-DriveDeckApkSignerCertPin -VerifyOutput $goodOutput -ExpectedSha256 "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da" |
            Should -Be "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"

        $warnOutput = $goodOutput + "`nWARNING: META-INF/com/android/build/gradle/app-metadata.properties not protected by signature."
        { Assert-DriveDeckApkSignerCertPin -VerifyOutput $warnOutput -ExpectedSha256 "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da" } |
            Should -Throw "*unexpected warning*"
        $otherWarn = $goodOutput + "`nWARNING: JAR signer weak digest algorithm"
        { Assert-DriveDeckApkSignerCertPin -VerifyOutput $otherWarn -ExpectedSha256 "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da" } |
            Should -Throw "*unexpected warning*"
    }

    It "ARCH-002: ApkSignerVerify.ps1 works standalone and all lib/*.ps1 modules have 0 upward calls to bench-common.ps1" {
        $primPath = Join-Path $script:BenchRootDir "lib\BenchPrimitives.ps1"
        (Test-Path -LiteralPath $primPath -PathType Leaf) | Should -BeTrue -Because "ARCH-002 requires acyclic leaf BenchPrimitives.ps1"

        $apkVerifyPath = Join-Path $script:BenchRootDir "lib\ApkSignerVerify.ps1"
        $cmd = ". '{0}'; Format-WinArg -Arg ('a ' + [char]34 + 'b' + [char]34 + ' c')" -f $apkVerifyPath.Replace("'", "''")
        $psExe = (Get-Command powershell.exe).Source
        $out = & $psExe -NoProfile -NonInteractive -ExecutionPolicy Bypass -Command $cmd 2>&1
        $LASTEXITCODE | Should -Be 0 -Because ("Standalone dot-source of ApkSignerVerify.ps1 must provide Format-WinArg without bench-common.ps1; output: {0}" -f ($out -join "`n"))
        ($out -join "").Trim() | Should -Be '"a \"b\" c"'

        # Verify 0 upward calls from ANY lib/*.ps1 into functions defined in bench-common.ps1
        $bcText = Get-Content -LiteralPath (Join-Path $script:BenchRootDir "bench-common.ps1") -Raw -Encoding UTF8
        $bcFuncs = @([regex]::Matches($bcText, '(?m)^function\s+([A-Za-z0-9_-]+)') | ForEach-Object { $_.Groups[1].Value })
        $upward = @()
        foreach ($libFile in @(Get-ChildItem -LiteralPath (Join-Path $script:BenchRootDir "lib") -Filter "*.ps1")) {
            $libRaw = Get-Content -LiteralPath $libFile.FullName -Raw -Encoding UTF8
            foreach ($fn in $bcFuncs) {
                if ($libRaw -match ('\b' + [regex]::Escape($fn) + '\b')) {
                    $upward += ("{0}->{1}" -f $libFile.Name, $fn)
                }
            }
        }
        $upward.Count | Should -Be 0 -Because ("Zero upward calls from lib/*.ps1 into bench-common.ps1 allowed; found: {0}" -f ($upward -join ", "))
    }

    It "BUG-021: 01-backup.ps1 accepts valid 0-byte packages-disabled.txt while still failing on stderr/nonzero or 0-byte in other 7 critical snapshots" {
        $zeroDisabledHandler = @'
function Invoke-Adb { param([string]$AdbPath, [string]$Serial = "", [string[]]$Arguments, [int]$TimeoutSec = 120, [switch]$AllowNonZero) $null = $AdbPath, $Serial, $Arguments, $TimeoutSec, $AllowNonZero; return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false } }
function Invoke-AdbShell {
    param([string]$AdbPath, [string]$Serial, [string]$Command, [int]$TimeoutSec = 120, [switch]$AllowNonZero)
    $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
    if ($Command -eq "pm path tools.hulauncher") { return [PSCustomObject]@{ ExitCode = 1; StdOut = ""; StdErr = "Package tools.hulauncher not found`n"; Combined = "Package tools.hulauncher not found`n"; Lines = @(); StreamDrainTimedOut = $false } }
    if ($Command -eq "pm list packages -d --user 0") {
        if ($env:B21_FAIL_DISABLED -eq "stderr") { return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = "Can't find service: package`n"; Combined = "Can't find service: package`n"; Lines = @(); StreamDrainTimedOut = $false } }
        return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
    }
    if ($env:B21_EMPTY_ENABLED -eq "1" -and $Command -eq "pm list packages -e --user 0") {
        return [PSCustomObject]@{ ExitCode = 0; StdOut = ""; StdErr = ""; Combined = ""; Lines = @(); StreamDrainTimedOut = $false }
    }
    return [PSCustomObject]@{ ExitCode = 0; StdOut = "ok`n"; StdErr = ""; Combined = "ok`n"; Lines = @("ok"); StreamDrainTimedOut = $false }
}
'@
        $origFail = $env:B21_FAIL_DISABLED
        $origEmptyEn = $env:B21_EMPTY_ENABLED
        try {
            $env:B21_FAIL_DISABLED = ""
            $env:B21_EMPTY_ENABLED = ""
            $hOk = Get-Phase41Harness -HarnessRoot (Join-Path $TestDrive "bug021-ok") -ScriptName "01-backup.ps1" -DeviceSerial "YT_B21_OK"
            Add-Content -LiteralPath (Join-Path $hOk.BenchDir "bench-common.ps1") -Value ("`n" + $zeroDisabledHandler) -Encoding UTF8
            & $hOk.ScriptPath -Serial "YT_B21_OK"
            $LASTEXITCODE | Should -Be 0
            $bkDir = @(Get-ChildItem -LiteralPath $hOk.BackupsDir -Directory)[0].FullName
            (Get-Item -LiteralPath (Join-Path $bkDir "packages-disabled.txt")).Length | Should -Be 0
            $mfOk = (Get-Content -LiteralPath (Join-Path $bkDir "backup-manifest.json") -Raw -Encoding UTF8) | ConvertFrom-Json
            $mfOk.backupComplete | Should -BeTrue
            @($mfOk.criticalSnapshotFailures).Count | Should -Be 0

            # StdErr on pm list packages -d MUST still fail backupComplete
            $env:B21_FAIL_DISABLED = "stderr"
            $hErr = Get-Phase41Harness -HarnessRoot (Join-Path $TestDrive "bug021-stderr") -ScriptName "01-backup.ps1" -DeviceSerial "YT_B21_ERR"
            Add-Content -LiteralPath (Join-Path $hErr.BenchDir "bench-common.ps1") -Value ("`n" + $zeroDisabledHandler) -Encoding UTF8
            & $hErr.ScriptPath -Serial "YT_B21_ERR"
            $LASTEXITCODE | Should -Be 1
            $bkErr = @(Get-ChildItem -LiteralPath $hErr.BackupsDir -Directory)[0].FullName
            $mfErr = (Get-Content -LiteralPath (Join-Path $bkErr "backup-manifest.json") -Raw -Encoding UTF8) | ConvertFrom-Json
            $mfErr.backupComplete | Should -BeFalse
            @($mfErr.criticalSnapshotFailures) | Should -Contain "packages-disabled.txt"

            # 0-byte packages-enabled.txt MUST still fail backupComplete
            $env:B21_FAIL_DISABLED = ""
            $env:B21_EMPTY_ENABLED = "1"
            $hEn = Get-Phase41Harness -HarnessRoot (Join-Path $TestDrive "bug021-empty-en") -ScriptName "01-backup.ps1" -DeviceSerial "YT_B21_EN"
            Add-Content -LiteralPath (Join-Path $hEn.BenchDir "bench-common.ps1") -Value ("`n" + $zeroDisabledHandler) -Encoding UTF8
            & $hEn.ScriptPath -Serial "YT_B21_EN"
            $LASTEXITCODE | Should -Be 1
            $bkEn = @(Get-ChildItem -LiteralPath $hEn.BackupsDir -Directory)[0].FullName
            $mfEn = (Get-Content -LiteralPath (Join-Path $bkEn "backup-manifest.json") -Raw -Encoding UTF8) | ConvertFrom-Json
            $mfEn.backupComplete | Should -BeFalse
            @($mfEn.criticalSnapshotFailures) | Should -Contain "packages-enabled.txt"
        } finally {
            $env:B21_FAIL_DISABLED = $origFail
            $env:B21_EMPTY_ENABLED = $origEmptyEn
        }
    }

    It "FEAT-QW-01: capture-screenshots.ps1 supports -WhatIf/-Serial/-OutDir/-VerifyZeroFbo, validates 1280x720@213dpi, std_dev>=2.0, Zero-FBO, and restores animation scales" {
        $capScript = Join-Path $script:BenchRootDir "capture-screenshots.ps1"
        Test-Path -LiteralPath $capScript -PathType Leaf | Should -BeTrue
        $cmdInfo = Get-Command -Name $capScript -ErrorAction Stop
        $meta = New-Object System.Management.Automation.CommandMetadata ($cmdInfo)
        $meta.SupportsShouldProcess | Should -BeTrue
        $meta.PositionalBinding | Should -BeFalse
        foreach ($paramName in @("Serial", "OutDir", "VerifyZeroFbo", "AllowEmulator", "FreezeAnimations")) {
            $cmdInfo.Parameters.ContainsKey($paramName) | Should -BeTrue -Because ("capture-screenshots.ps1 must expose -{0}" -f $paramName)
        }
        $capRaw = Get-Content -LiteralPath $capScript -Raw -Encoding UTF8
        $capRaw | Should -Match 'Save-BinarySafeScreenshot'
        $capRaw | Should -Not -Match 'exec-out\s+screencap'

        # -WhatIf performs 0 ADB calls and creates no output directory
        $whatIfOut = Join-Path $TestDrive "qw01-whatif-out"
        & $capScript -Serial "YT_WHATIF" -OutDir $whatIfOut -VerifyZeroFbo -WhatIf *>&1 | Out-Null
        Test-Path -LiteralPath $whatIfOut | Should -BeFalse

        # Dot-source and unit test all pure verification helpers
        . $capScript
        (Test-DisplayMetricsContract -WmSizeOutput "Physical size: 1280x720`n" -WmDensityOutput "Physical density: 213`n").Valid | Should -BeTrue
        (Test-DisplayMetricsContract -WmSizeOutput "Physical size: 1080x1920`nOverride size: 1280x720`n" -WmDensityOutput "Physical density: 420`nOverride density: 213`n").Valid | Should -BeTrue
        (Test-DisplayMetricsContract -WmSizeOutput "Physical size: 1024x600`n" -WmDensityOutput "Physical density: 213`n").Valid | Should -BeFalse
        (Test-DisplayMetricsContract -WmSizeOutput "Physical size: 1280x720`n" -WmDensityOutput "Physical density: 160`n").Valid | Should -BeFalse

        (Test-GfxInfoZeroFbo -GfxInfoOutput "Total ViewRootImpl: 1`nLayers Total : 0 (0.00 KB)`n").Passed | Should -BeTrue
        (Test-GfxInfoZeroFbo -GfxInfoOutput "Other Caches:`n  Layers Total           0.00 KB (numLayers = 0)`n").Passed | Should -BeTrue
        (Test-GfxInfoZeroFbo -GfxInfoOutput "Other Caches:`n  Layers total          0 (numLayers = 0)`n").Passed | Should -BeTrue
        (Test-GfxInfoZeroFbo -GfxInfoOutput "Other Caches:`n  Layers Total           128.00 KB (numLayers = 1)`n").Passed | Should -BeFalse
        (Test-GfxInfoZeroFbo -GfxInfoOutput "Total ViewRootImpl: 1`nLayers Total : 2 (1440.00 KB)`n").Passed | Should -BeFalse
        (Test-GfxInfoZeroFbo -GfxInfoOutput "No layers line here`n").Passed | Should -BeFalse
        # Explicit -AllowEmulator opt-in passes Assert-ValidBenchCliSerial while default remains blocked
        (Assert-ValidBenchCliSerial -Serial "emulator-5554" -ExplicitlyBound -AllowEmulator) | Should -Be "emulator-5554"
        { Assert-ValidBenchCliSerial -Serial "emulator-5554" -ExplicitlyBound } | Should -Throw "*HARD SAFETY BLOCK*"

        (Test-ScreenshotLogcatFatalFree -LogLines @("I ActivityManager: Start proc tools.hulauncher")).Passed | Should -BeTrue
        (Test-ScreenshotLogcatFatalFree -LogLines @("E AndroidRuntime: FATAL EXCEPTION: main", "E AndroidRuntime: Process: tools.hulauncher, PID: 1234")).Passed | Should -BeFalse

        # Measure-PngLuminanceStdDev distinguishes blank PNG (<2.0) vs rich non-blank PNG (>=2.0)
        Add-Type -AssemblyName System.Drawing
        $blankPng = Join-Path $TestDrive "qw01-blank.png"
        $richPng = Join-Path $TestDrive "qw01-rich.png"
        $b1 = New-Object System.Drawing.Bitmap(64, 64)
        try {
            $g1 = [System.Drawing.Graphics]::FromImage($b1)
            try { $g1.Clear([System.Drawing.Color]::FromArgb(255, 16, 16, 16)) } finally { $g1.Dispose() }
            $b1.Save($blankPng, [System.Drawing.Imaging.ImageFormat]::Png)
        } finally { $b1.Dispose() }
        $b2 = New-Object System.Drawing.Bitmap(64, 64)
        try {
            $g2 = [System.Drawing.Graphics]::FromImage($b2)
            try {
                $g2.Clear([System.Drawing.Color]::Black)
                $br = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::White)
                try { $g2.FillRectangle($br, 0, 0, 32, 64) } finally { $br.Dispose() }
            } finally { $g2.Dispose() }
            $b2.Save($richPng, [System.Drawing.Imaging.ImageFormat]::Png)
        } finally { $b2.Dispose() }
        (Measure-PngLuminanceStdDev -Path $blankPng -MinimumStdDev 2.0).IsNonBlank | Should -BeFalse
        (Measure-PngLuminanceStdDev -Path $richPng -MinimumStdDev 2.0).IsNonBlank | Should -BeTrue

        # Invoke-WithFrozenAnimation always restores prior animation scales in finally even on throw
        $script:AnimRestores = New-Object System.Collections.Generic.List[string]
        Mock Get-AndroidSettingsBatch {
            return @{
                "global/window_animation_scale"     = "0.5"
                "global/transition_animation_scale" = "1.0"
                "global/animator_duration_scale"    = "null"
            }
        }
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            $script:AnimRestores.Add($Command)
            return (Get-Phase41MockResult -ExitCode 0 -StdOut "")
        }
        { Invoke-WithFrozenAnimation -AdbPath "adb.exe" -Serial "YT_ANIM" -Action { throw "SIMULATED_CAPTURE_FAIL" } } | Should -Throw "*SIMULATED_CAPTURE_FAIL*"
        $script:AnimRestores | Should -Contain "settings put global 'window_animation_scale' '0.5'"
        $script:AnimRestores | Should -Contain "settings put global 'transition_animation_scale' '1.0'"
        $script:AnimRestores | Should -Contain "settings delete global 'animator_duration_scale'"
    }

    It "FEAT-QW-02 + BUG-022: build.ps1 enforces 3.30 MB single-DEX headroom guard, exposes -FullVerify, and cites Gradle 8.14.3" {
        $buildPath = Join-Path $script:RepoRootDir "build.ps1"
        $buildRaw = Get-Content -LiteralPath $buildPath -Raw -Encoding UTF8
        $buildRaw | Should -Match 'Gradle 8\.14\.3'
        $buildRaw | Should -Not -Match 'Gradle 8\.11\.1'
        $buildRaw | Should -Match 'jacocoPureJvmBranchCheck'
        $buildRaw | Should -Match 'lintRelease'

        $buildCmd = Get-Command -Name $buildPath -ErrorAction Stop
        $buildCmd.Parameters.ContainsKey("FullVerify") | Should -BeTrue
        { & $buildPath -FullVerify -SkipTests -WhatIf } | Should -Throw "*cannot be combined*"

        # Measure-ApkSingleDexBudget tests: healthy, <32 KiB warning, >3.30 MB fail, and multi-DEX fail
        Add-Type -AssemblyName System.IO.Compression
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $makeDexApk = {
            param([string]$ApkOut, [hashtable]$DexMap)
            if (Test-Path -LiteralPath $ApkOut) { Remove-Item -LiteralPath $ApkOut -Force }
            $fs = [System.IO.File]::Open($ApkOut, [System.IO.FileMode]::Create)
            try {
                $zip = New-Object System.IO.Compression.ZipArchive($fs, [System.IO.Compression.ZipArchiveMode]::Create, $false)
                try {
                    foreach ($entryName in $DexMap.Keys) {
                        $e = $zip.CreateEntry($entryName, [System.IO.Compression.CompressionLevel]::Fastest)
                        $s = $e.Open()
                        try {
                            $buf = New-Object byte[] ([int]$DexMap[$entryName])
                            $s.Write($buf, 0, $buf.Length)
                        } finally { $s.Dispose() }
                    }
                } finally { $zip.Dispose() }
            } finally { $fs.Dispose() }
        }

        $apkOk = Join-Path $TestDrive "qw02-ok.apk"
        & $makeDexApk $apkOk @{ "classes.dex" = 100000 }
        $rOk = Measure-ApkSingleDexBudget -ApkPath $apkOk -MaxDexBytes 200000 -WarnHeadroomBytes 32768
        $rOk.DexBytes | Should -Be 100000
        $rOk.HeadroomBytes | Should -Be 100000
        $rOk.IsWarning | Should -BeFalse
        $rOk.IsOverBudget | Should -BeFalse

        $apkWarn = Join-Path $TestDrive "qw02-warn.apk"
        & $makeDexApk $apkWarn @{ "classes.dex" = 180000 }
        $rWarn = Measure-ApkSingleDexBudget -ApkPath $apkWarn -MaxDexBytes 200000 -WarnHeadroomBytes 32768
        $rWarn.IsWarning | Should -BeTrue
        $rWarn.IsOverBudget | Should -BeFalse

        $apkOver = Join-Path $TestDrive "qw02-over.apk"
        & $makeDexApk $apkOver @{ "classes.dex" = 200001 }
        { Measure-ApkSingleDexBudget -ApkPath $apkOver -MaxDexBytes 200000 -WarnHeadroomBytes 32768 } | Should -Throw "*Single-DEX budget exceeded*"

        $apkMulti = Join-Path $TestDrive "qw02-multi.apk"
        & $makeDexApk $apkMulti @{ "classes.dex" = 1000; "classes2.dex" = 1000 }
        { Measure-ApkSingleDexBudget -ApkPath $apkMulti } | Should -Throw "*expected exactly 1 classes.dex*"
    }
}

Describe "Swarm Fix Wave Regressions (#10.1-#10.10): build.ps1, CI supply-chain, capture-screenshots, ApkSignerVerify, DiagPiiRedactor, 04-diag" {
    It "#10.1 + #10.8 + #10.9 + #10.10: build.ps1 checks all scripts via manifest (including [bracket] paths), runs -FullVerify before Publish-StagedBuildArtifact, and forwards DRIVEDECK_ALLOW_DEX_OVER_BUDGET" {
        $buildPath = Join-Path $script:RepoRootDir "build.ps1"
        $buildRaw = Get-Content -LiteralPath $buildPath -Raw -Encoding UTF8
        $buildRaw | Should -Match '-PallowDexOverBudget=true'
        $buildRaw | Should -Match '-ManifestPath'
        $buildRaw | Should -Not -Match '-File\s+\$psaTmp\s+-Paths'
        $idxFullVerify = $buildRaw.IndexOf('if ($FullVerify) {')
        $idxPester = $buildRaw.IndexOf('Invoke-Pester')
        $idxPsa = $buildRaw.IndexOf('Invoke-BuildPsaChildVerification -AllPaths')
        $idxPublish = $buildRaw.IndexOf('Publish-StagedBuildArtifact -OutDir')
        $idxFullVerify | Should -BeGreaterThan 0
        $idxPester | Should -BeLessThan $idxPublish
        $idxPsa | Should -BeLessThan $idxPublish

        $gradleRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir "app\build.gradle.kts") -Raw -Encoding UTF8
        $gradleRaw | Should -Match 'DRIVEDECK_ALLOW_DEX_OVER_BUDGET'

        $ciRaw = Get-Content -LiteralPath (Join-Path $script:RepoRootDir ".github\workflows\ci.yml") -Raw -Encoding UTF8
        $ciRaw | Should -Match '\.ps1xml'
        $ciRaw | Should -Match 'assert merged_jni\.is_dir\(\)'
        $ciRaw | Should -Match 'Windows MBTiles test parity'
        $ciRaw | Should -Match '-LiteralPath ''\.\\tools\\bench'''

        # Invoke-BuildPsaChildVerification must inspect file #2+ AND handle [bracket] paths cleanly
        $psaDir = Join-Path $TestDrive "psa_[bracket]_dir"
        [void][System.IO.Directory]::CreateDirectory($psaDir)
        $clean1 = Join-Path $psaDir "01-clean.ps1"
        $bad2 = Join-Path $psaDir "02-bad.ps1"
        Save-Utf8File -Path $clean1 -Content "`$val = 1`nWrite-Output `$val`n"
        Save-Utf8File -Path $bad2 -Content "gci C:\`n"
        $okRes = Invoke-BuildPsaChildVerification -AllPaths @($clean1) -TestPaths @($clean1)
        $okRes.AllFilesChecked | Should -Be 1
        { Invoke-BuildPsaChildVerification -AllPaths @($clean1, $bad2) } | Should -Throw "*PSScriptAnalyzer child verification failed*"
    }

    It "#10.3 + #10.4: capture-screenshots catches native truncated/tombstone/interleaved crashes and fails loudly on animation restore errors" {
        . (Join-Path $script:BenchRootDir "capture-screenshots.ps1")

        $nativeTrunc = @("04-17 12:00:01.100  4321  4340 F libc    : Fatal signal 11 (SIGSEGV), code 1, pid 4321 (ools.hulauncher)")
        (Test-ScreenshotLogcatFatalFree -LogLines $nativeTrunc).Passed | Should -BeFalse

        $tombstone = @(
            "04-17 12:00:01.200  4399  4399 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
            "04-17 12:00:01.201  4399  4399 F DEBUG   : pid: 4321, tid: 4340, name: RenderThread  >>> tools.hulauncher <<<",
            "04-17 12:00:01.202  4399  4399 F DEBUG   : signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0"
        )
        (Test-ScreenshotLogcatFatalFree -LogLines $tombstone).Passed | Should -BeFalse

        $interleaved = @(
            "04-17 12:00:02.000  4321  4321 E AndroidRuntime: FATAL EXCEPTION: main",
            "04-17 12:00:02.001   999  1000 I ActivityManager: Displayed unrelated",
            "04-17 12:00:02.002  4321  4321 E AndroidRuntime: Process: tools.hulauncher, PID: 4321"
        )
        (Test-ScreenshotLogcatFatalFree -LogLines $interleaved).Passed | Should -BeFalse

        # Unrelated process crash must still pass
        $otherCrash = @(
            "04-17 12:00:03.000  8888  8888 E AndroidRuntime: FATAL EXCEPTION: main",
            "04-17 12:00:03.001  8888  8888 E AndroidRuntime: Process: com.other.app, PID: 8888"
        )
        (Test-ScreenshotLogcatFatalFree -LogLines $otherCrash).Passed | Should -BeTrue

        # Non-zero restore failure must throw loudly (never silently leave animator_duration_scale=0)
        Mock Get-AndroidSettingsBatch {
            return @{
                "global/window_animation_scale"     = "0.5"
                "global/transition_animation_scale" = "0.5"
                "global/animator_duration_scale"    = "1"
            }
        }
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -match "animator_duration_scale' '1'") {
                return (Get-Phase41MockResult -ExitCode 1 -StdErr "error: device offline")
            }
            return (Get-Phase41MockResult -ExitCode 0 -StdOut "")
        }
        { Invoke-WithFrozenAnimation -AdbPath "adb.exe" -Serial "YT_ANIM" -Action { "OK" } -WarningAction SilentlyContinue } | Should -Throw "*Failed to restore animation scale*"

        # Mid-mutation timeout on animator_duration_scale must still attempt restore of animator_duration_scale
        $script:MidAnimCalls = New-Object System.Collections.Generic.List[string]
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            $script:MidAnimCalls.Add($Command)
            if ($Command -match "animator_duration_scale' '0'") {
                throw "ADB command timed out after 20s"
            }
            return (Get-Phase41MockResult -ExitCode 0 -StdOut "")
        }
        { Invoke-WithFrozenAnimation -AdbPath "adb.exe" -Serial "YT_ANIM" -Action { "OK" } } | Should -Throw "*timed out*"
        $script:MidAnimCalls | Should -Contain "settings put global 'animator_duration_scale' '1'"
    }

    It "#10.5: Invoke-ApkSignatureVerification fails closed when apksigner stdout/stderr exceeds MaxOutputBytes" {
        $stubDir = Join-Path $TestDrive "apk-trunc-stub"
        [void][System.IO.Directory]::CreateDirectory($stubDir)
        $fakeJava = Join-Path $stubDir "fake-java.exe"
        $fakeJar = Join-Path $stubDir "apksigner.jar"
        $fakeApk = Join-Path $stubDir "sample.apk"
        Save-Utf8File -Path $fakeJar -Content "jar"
        Save-Utf8File -Path $fakeApk -Content "apk"
        $pin = "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da"
        $tName = "FakeApkSignerTrunc_" + [Guid]::NewGuid().ToString("N")
        $src = @"
using System;
public static class $tName {
    public static int Main(string[] args) {
        Console.WriteLine("Verifies");
        Console.WriteLine("Verified using v1 scheme (JAR signing): true");
        Console.WriteLine("Verified using v2 scheme (APK Signature Scheme v2): true");
        Console.WriteLine("Verified using v3 scheme (APK Signature Scheme v3): true");
        Console.WriteLine("Number of signers: 1");
        Console.WriteLine("Signer #1 certificate DN: CN=DriveDeck");
        Console.WriteLine("Signer #1 certificate SHA-256 digest: $pin");
        Console.WriteLine(new string('X', 8192));
        Console.WriteLine("WARNING: trailing unsigned entry");
        return 0;
    }
}
"@
        Add-Type -TypeDefinition $src -OutputType ConsoleApplication -OutputAssembly $fakeJava
        { Invoke-ApkSignatureVerification -ApkPath $fakeApk -RepoRoot $stubDir -ExpectedSha256 $pin -JavaExe $fakeJava -ApkSignerJar $fakeJar -MaxOutputBytes 4096 -WarningAction SilentlyContinue } | Should -Throw "*exceeded MaxOutputBytes*"
    }

    It "#10.6: DiagPiiRedactor redacts Proxy-Authorization, X-*-Token/X-Session-Id, and URL userinfo credentials idempotently" {
        $raw = @(
            'Proxy-Authorization: Basic QWxhZGRpbjpvcGVuIHNlc2FtZQ==',
            'X-Auth-Token: authSecretHeader999',
            'X-Access-Token: accessSecretHeader888',
            'X-CSRF-Token: csrfSecretHeader777',
            'X-Session-Id: sessSecretHeader666',
            'https://alice:UrlPass99@198.51.100.50:8080/tiles',
            'http://bob:ProxyPass88@proxy:8080/tiles',
            '{"proxy-authorization": "Basic dXNlcjpwYXNz", "x-auth-token": "jsonAuth555", "x-session-id": "jsonSess444"}'
        ) -join "`n"
        $out = Protect-DiagTextPii -Text $raw
        foreach ($secret in @('QWxhZGRpbjpvcGVuIHNlc2FtZQ==', 'authSecretHeader999', 'accessSecretHeader888', 'csrfSecretHeader777', 'sessSecretHeader666', 'alice', 'UrlPass99', 'bob', 'ProxyPass88', 'dXNlcjpwYXNz', 'jsonAuth555', 'jsonSess444')) {
            $out | Should -Not -Match ([regex]::Escape($secret)) -Because ("Secret '{0}' must be redacted" -f $secret)
        }
        Protect-DiagTextPii -Text $out | Should -BeExactly $out

        $xmlIn = '<?xml version="1.0" encoding="UTF-8"?><hierarchy><node proxy-authorization="Basic X123" x-auth-token="T456" text="https://u:XmlPass77@198.51.100.50:8080/a" password="false" /></hierarchy>'
        $xmlOut = Protect-DiagXmlPii -XmlText $xmlIn
        foreach ($secret in @('X123', 'T456', 'XmlPass77')) {
            $xmlOut | Should -Not -Match ([regex]::Escape($secret))
        }
        $xmlOut | Should -Match 'password="false"'
        { [xml]$xmlOut } | Should -Not -Throw
    }

    It "#10.10: 04-diag uses device clock for -Doctor -T and never clears logcat with -c under -Doctor -RadioProbe" {
        Mock Invoke-AdbShell {
            param($AdbPath, $Serial, $Command, $TimeoutSec, $AllowNonZero)
            $null = $AdbPath, $Serial, $TimeoutSec, $AllowNonZero
            if ($Command -like "date *") {
                return (Get-Phase41MockResult -ExitCode 0 -StdOut "2026-04-17 10:20:30`n")
            }
            return (Get-Phase41MockResult -ExitCode 0 -StdOut "")
        }
        Get-DeviceLogcatSinceTimestamp -AdbPath "adb.exe" -Serial "YT_CLK" -OffsetSeconds 10 | Should -Be "04-17 10:20:20.000"

        $hDocRadio = Get-Phase41Harness -HarnessRoot (Join-Path $TestDrive "doc-radio-noc") -ScriptName "04-diag-and-hotfix.ps1" -DeviceSerial "YT_DR"
        & $hDocRadio.ScriptPath -Serial "YT_DR" -Doctor -RadioProbe -LogSeconds 1
        $adbLines = @(Get-Content -LiteralPath $hDocRadio.TranscriptPath -Encoding UTF8 | ForEach-Object { ($_ | ConvertFrom-Json) } | Where-Object { $_.kind -eq "adb" } | ForEach-Object { $_.cmd })
        @($adbLines | Where-Object { $_ -like "*logcat*-c*" }) | Should -HaveCount 0
    }
}
